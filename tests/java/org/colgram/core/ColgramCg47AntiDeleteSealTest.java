package org.colgram.core;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Set;

/**
 * CG47 Anti-Delete & Edit-History Seal regression tests (pure JVM):
 *  - Background LTE + SMART/ULTRA Traffic Saver + Data Saver exemptions for PM/small-chat/TTL
 *    photos, voice notes, round videos, and videos <= 20 MB (and 0-byte blocking for channels,
 *    big groups, stories, > 20 MB videos, dangerous extensions, and when preserveAntiDeleteMedia=false).
 *  - ColgramFileSafetyPolicy 20 MB Anti-Delete ceiling vs malware/double-ext/bidi spoof blocking.
 *  - ColgramInfiniteStorage promoteDeletedMediaToPermanentPin + promotePinnedMessage(s)/DialogToPermanent
 *    persisted across flush/restart and surviving past 7d AUTO_PIN_MAX_AGE_MS and 256 MB auto-pin budget.
 *  - ColgramHookHandler delete/batch/dialog-delete promotion for PM, group, and channel media
 *    (both LIVE_MEDIA_SNAPSHOTS and pre-existing auto-pins), allow-delete bypass, force-purge skip,
 *    multi-account (0..4) snapshot isolation, and mediaCopyExecutor overflow queue counter.
 */
public final class ColgramCg47AntiDeleteSealTest {

    private static final long MB = 1024L * 1024L;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg47AntiDeleteSealTest FAILED: " + msg);
        }
    }

    private static File writeSized(File f, int sizeBytes, byte seed) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            //noinspection ResultOfMethodCallIgnored
            p.mkdirs();
        }
        byte[] buf = new byte[sizeBytes];
        for (int i = 0; i < sizeBytes; i++) {
            buf[i] = (byte) ((i * 31 + seed) & 0xFF);
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(buf);
        }
        return f;
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRec(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void testBackgroundLteSmartAndUltraExemptions() {
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramConfig.resetForTest();
        try {
            ColgramConfig.setAntiDeleteEnabled(true);
            ColgramTrafficSaver.setPreserveAntiDeleteMedia(null, true);

            for (int mode : new int[]{ColgramTrafficSaver.MODE_SMART, ColgramTrafficSaver.MODE_ULTRA}) {
                ColgramTrafficSaver.setMode(null, mode);
                ColgramShieldConfig.setDataSaverModeEnabled(mode == ColgramTrafficSaver.MODE_ULTRA);

                // Background LTE (isWifi=false, isForeground=false) MUST allow PM/small-chat/TTL media <= 20 MB
                check(ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_PHOTO, 400_000L, true, false, true),
                        "mode=" + mode + " PM photo exempt");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_PHOTO, 400_000L, false, false, true, false, true),
                        "mode=" + mode + " bg LTE PM photo MUST NOT be blocked");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_PHOTO, 2L * MB, false, false, true, false, true),
                        "mode=" + mode + " bg LTE 2MB PM photo MUST NOT be blocked even in ULTRA");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VOICE_AUDIO, 600_000L, false, false, true, false, true),
                        "mode=" + mode + " bg LTE PM voice MUST NOT be blocked");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_ROUND_VIDEO, 5L * MB, false, false, true, false, true),
                        "mode=" + mode + " bg LTE PM round video MUST NOT be blocked");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VIDEO, 20L * MB, false, false, true, false, true),
                        "mode=" + mode + " bg LTE PM 20MB video MUST NOT be blocked");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_PHOTO, 1L * MB, false, false, false, true, true),
                        "mode=" + mode + " bg LTE TTL/view-once photo MUST NOT be blocked");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VIDEO, 18L * MB, false, false, false, true, true),
                        "mode=" + mode + " bg LTE TTL/view-once 18MB video MUST NOT be blocked");

                // Channels / big groups / non-exempt > 50 MB default / stories MUST stay blocked on bg LTE
                check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_VIDEO, 5L * MB, false, false, true),
                        "mode=" + mode + " channel video NOT exempt by default");
                check(ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VIDEO, 5L * MB, false, false, false, false, true),
                        "mode=" + mode + " bg LTE channel video MUST stay blocked by default");
                check(ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_STORY, 2L * MB, false, false, false, false, true),
                        "mode=" + mode + " bg LTE story MUST stay blocked");
                // Default Anti-Delete media cap is 50 MB (configurable via ColgramConfig.setAntiDeleteMaxMediaMb) and covers docs/GIFs
                check(ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_DOCUMENT, 5L * MB, true, false, true),
                        "mode=" + mode + " 5MB PM document exempt under 50MB default cap");
                check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_DOCUMENT, 5L * MB, false, false, true, false, true),
                        "mode=" + mode + " bg LTE 5MB PM doc MUST NOT be blocked");
                check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_VIDEO, 50L * MB + 1L, true, false, true),
                        "mode=" + mode + " >50MB PM video NOT exempt under default 50MB cap");
                check(ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VIDEO, 50L * MB + 1L, false, false, true, false, true),
                        "mode=" + mode + " bg LTE >50MB PM video MUST stay blocked");
                // Explicit 20 MB cap enforces the stricter ceiling dynamically
                ColgramConfig.setAntiDeleteMaxMediaMb(20);
                check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_VIDEO, 20L * MB + 1L, true, false, true),
                        "mode=" + mode + " >20MB PM video NOT exempt when cap set to 20MB");
                check(ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VIDEO, 20L * MB + 1L, false, false, true, false, true),
                        "mode=" + mode + " bg LTE >20MB PM video blocked when cap set to 20MB");
                ColgramConfig.setAntiDeleteMaxMediaMb(ColgramConfig.DEFAULT_ANTI_DELETE_MAX_MEDIA_MB);
            }

            // Disabling preserveAntiDeleteMedia or Anti-Delete restores blocking on background LTE
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
            ColgramTrafficSaver.setPreserveAntiDeleteMedia(null, false);
            check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_PHOTO, 200_000L, true, false, true),
                    "preserveAntiDeleteMedia=false must disable exemption");
            check(ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_PHOTO, 1L * MB, false, false, true, false, true),
                    "ULTRA bg LTE large photo blocked when preserveAntiDeleteMedia=false");
            ColgramTrafficSaver.setPreserveAntiDeleteMedia(null, true);
            check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_PHOTO, 200_000L, true, false, false),
                    "antiDeleteEnabled=false must disable exemption");

            // ColgramFileSafetyPolicy 20 MB Anti-Delete ceiling still blocks malware, double-ext, bidi spoof, and >20 MB
            long capBytes = 1536L * MB;
            check(!ColgramFileSafetyPolicy.assess("video.mp4", "video/mp4", 20L * MB, false, 20, 20, capBytes, true).autoDownloadBlocked,
                    "20 MB PM video allowed under 20 MB Anti-Delete ceiling");
            check(ColgramFileSafetyPolicy.assess("video.mp4", "video/mp4", 20L * MB + 1L, false, 20, 20, capBytes, true).autoDownloadBlocked,
                    ">20 MB PM video blocked even with Anti-Delete exemption");
            check(ColgramFileSafetyPolicy.assess("payload.apk", "application/vnd.android.package-archive", 500_000L, false, 20, 20, capBytes, true).autoDownloadBlocked,
                    "APK MUST remain blocked even in Anti-Delete exempt PM");
            check(ColgramFileSafetyPolicy.assess("photo.jpg.apk", "image/jpeg", 200_000L, false, 20, 20, capBytes, true).autoDownloadBlocked,
                    "Double-extension photo.jpg.apk MUST remain blocked");
            check(ColgramFileSafetyPolicy.assess("pic\u202Egpj.exe", "image/jpeg", 200_000L, false, 20, 20, capBytes, true).autoDownloadBlocked,
                    "Unicode RLO spoof MUST remain blocked");
        } finally {
            ColgramTrafficSaver.resetForTest();
            ColgramShieldConfig.resetForTest();
            ColgramConfig.resetForTest();
        }
    }

    private static void testHookPromotionAndSevenDaySurvival() throws Exception {
        File tmp = Files.createTempDirectory("cg47_ad_seal_").toFile();
        try {
            ColgramInfiniteStorage.resetForTest();
            ColgramHookHandler.clearLiveCachesForTest();
            ColgramConfig.resetForTest();
            ColgramConfig.setAntiDeleteEnabled(true);
            ColgramConfig.setEditHistoryEnabled(true);
            ColgramInfiniteStorage.initPinsForDirectory(tmp);

            File pmLive = writeSized(new File(tmp, "pm_live.jpg"), 2048, (byte) 1);
            File pmAutoPin = writeSized(new File(tmp, "pm_autopin.ogg"), 4096, (byte) 2);
            File pmUnDeleted = writeSized(new File(tmp, "pm_normal.jpg"), 1024, (byte) 3);
            File grpLive = writeSized(new File(tmp, "grp_cached.mp4"), 8192, (byte) 4);
            File chBatchPin = writeSized(new File(tmp, "ch_post.jpg"), 3072, (byte) 5);
            File dlgPin = writeSized(new File(tmp, "dlg_old.jpg"), 2048, (byte) 6);
            File bypassPin = writeSized(new File(tmp, "bypass.jpg"), 1536, (byte) 7);

            long pmDid = 424242L;
            long grpDid = -555666L;
            long chDid = -1001234567890L;
            long dlgDid = 777888L;
            long bypassDid = 999000L;

            // Normal un-deleted message stays non-permanent
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, pmDid, 10, pmUnDeleted.getAbsolutePath());
            ColgramHookHandler.recordLiveMediaSnapshot(0, pmDid, 10, 1, pmUnDeleted.getAbsolutePath(), "pm_normal.jpg", 1024L, "image/jpeg", 10010L, null);
            check(ColgramInfiniteStorage.isAntiDeletePinned(pmUnDeleted.getAbsolutePath()), "Normal auto-pin active");
            check(!ColgramInfiniteStorage.isPermanentAntiDeletePin(pmUnDeleted.getAbsolutePath()),
                    "Normal un-deleted PM media MUST stay non-permanent");

            // 1. Single PM delete promotes BOTH LIVE_MEDIA_SNAPSHOTS file and pre-existing auto-pin (no live snapshot!)
            ColgramHookHandler.recordLiveMediaSnapshot(0, pmDid, 11, 1, pmLive.getAbsolutePath(), "pm_live.jpg", 2048L, "image/jpeg", 10011L, null);
            check(ColgramHookHandler.hookShouldPreventDelete(0, pmDid, 11, false), "PM delete #11 prevented");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(pmLive.getAbsolutePath()),
                    "PM deleted LIVE_MEDIA_SNAPSHOTS file MUST be promoted to permanent");

            ColgramInfiniteStorage.pinAntiDeleteMedia(null, pmDid, 12, pmAutoPin.getAbsolutePath());
            check(!ColgramInfiniteStorage.isPermanentAntiDeletePin(pmAutoPin.getAbsolutePath()), "Starts non-permanent");
            check(ColgramHookHandler.hookShouldPreventDelete(0, pmDid, 12, false, false, "Friend"),
                    "PM delete #12 (6-arg) prevented");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(pmAutoPin.getAbsolutePath()),
                    "Pre-existing auto-pin MUST be promoted to permanent on delete even without live snapshot");

            // 2. Group & Channel batch deletes promote both live cached media and auto-pins
            ColgramHookHandler.recordLiveMediaSnapshot(0, grpDid, 21, 2, grpLive.getAbsolutePath(), "grp_cached.mp4", 8192L, "video/mp4", 20021L, null);
            Set<Integer> grpPrev = ColgramHookHandler.hookShouldPreventDeleteBatch(0, grpDid, Arrays.asList(21, -5, 0), false);
            check(grpPrev.size() == 1 && grpPrev.contains(21), "Group batch preserves only positive mid 21");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(grpLive.getAbsolutePath()),
                    "Deleted group media MUST be promoted to permanent pin");

            ColgramInfiniteStorage.pinAntiDeleteMedia(null, chDid, 31, chBatchPin.getAbsolutePath());
            ColgramHookHandler.markForcePurged(0, chDid, 32);
            Set<Integer> chPrev = ColgramHookHandler.hookShouldPreventDeleteBatch(0, chDid, Arrays.asList(31, 32), false);
            check(chPrev.size() == 1 && chPrev.contains(31), "Channel batch preserves 31 and skips force-purged 32");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(chBatchPin.getAbsolutePath()),
                    "Deleted channel post pin MUST be promoted to permanent pin");

            // 3. Dialog delete promotes all pins for that dialog
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, dlgDid, 41, dlgPin.getAbsolutePath());
            check(ColgramHookHandler.hookShouldPreventDialogDelete(0, dlgDid, "Archived Chat", false),
                    "Dialog delete prevented");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(dlgPin.getAbsolutePath()),
                    "Dialog delete MUST promote all auto-pins in that dialog to permanent");

            // 4. Allow-delete bypass for dialog skips preservation & promotion
            ColgramConfig.setAllowDeleteForDialog(bypassDid, true);
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, bypassDid, 51, bypassPin.getAbsolutePath());
            check(!ColgramHookHandler.hookShouldPreventDelete(0, bypassDid, 51, false),
                    "allowDeleteForDialog must allow deletion");
            check(!ColgramInfiniteStorage.isPermanentAntiDeletePin(bypassPin.getAbsolutePath()),
                    "allowDeleteForDialog must NOT promote skipped pin");

            // 5. Persist across flush/restart and verify survival past 7d AUTO_PIN_MAX_AGE_MS
            ColgramInfiniteStorage.flushPinsNow();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);
            long eightDaysLater = System.currentTimeMillis() + ColgramInfiniteStorage.AUTO_PIN_MAX_AGE_MS + 60_000L;
            // With autoPinNeverExpire=true (default), auto-pins survive >7d unless disk floor is breached
            check(ColgramInfiniteStorage.pruneExpiredAutoPins(eightDaysLater) == 0,
                    "Default autoPinNeverExpire=true keeps auto-pins past 7d when disk space is healthy");
            // Turning autoPinNeverExpire=false restores 7d auto-pin expiry while permanent pins always survive
            ColgramConfig.setAutoPinNeverExpire(false);
            int pruned = ColgramInfiniteStorage.pruneExpiredAutoPins(eightDaysLater);
            check(pruned == 2, "Only un-deleted pm_normal + bypassed pin expire after 7d (got " + pruned + ")");
            check(!ColgramInfiniteStorage.isAntiDeletePinned(pmUnDeleted.getAbsolutePath()), "Un-deleted auto-pin expired");
            check(!ColgramInfiniteStorage.isAntiDeletePinned(bypassPin.getAbsolutePath()), "Bypassed auto-pin expired");
            check(ColgramInfiniteStorage.isAntiDeletePinned(pmLive.getAbsolutePath()), "Promoted PM live media survived 7d");
            check(ColgramInfiniteStorage.isAntiDeletePinned(pmAutoPin.getAbsolutePath()), "Promoted PM auto-pin survived 7d");
            check(ColgramInfiniteStorage.isAntiDeletePinned(grpLive.getAbsolutePath()), "Promoted group media survived 7d");
            check(ColgramInfiniteStorage.isAntiDeletePinned(chBatchPin.getAbsolutePath()), "Promoted channel media survived 7d");
            check(ColgramInfiniteStorage.isAntiDeletePinned(dlgPin.getAbsolutePath()), "Promoted dialog media survived 7d");
        } finally {
            ColgramHookHandler.clearLiveCachesForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramConfig.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testMultiAccountSnapshotsAndExecutors() {
        ColgramHookHandler.clearLiveCachesForTest();
        try {
            long sharedDid = 111222333L;
            int sharedMid = 77;
            for (int acc = 0; acc < 5; acc++) {
                ColgramHookHandler.recordLiveMessageSnapshot(acc, sharedDid, sharedMid, "v1-acc-" + acc, "[{\"type\":\"bold\"}]");
                ColgramHookHandler.recordLiveMediaSnapshot(acc, sharedDid, sharedMid, 1, "/tmp/a" + acc + ".jpg", "a" + acc + ".jpg", 100L + acc, "image/jpeg", 9000L + acc, null);
            }
            for (int acc = 0; acc < 5; acc++) {
                check(ColgramHookHandler.hasLiveMessageSnapshot(acc, sharedDid, sharedMid), "Text snapshot present for acc=" + acc);
                check(ColgramHookHandler.hasLiveMediaSnapshot(acc, sharedDid, sharedMid), "Media snapshot present for acc=" + acc);
                check(("/tmp/a" + acc + ".jpg").equals(ColgramHookHandler.getLiveMediaPath(acc, sharedDid, sharedMid)),
                        "Media snapshot isolated per account for acc=" + acc);
            }
            check(ColgramHookHandler.getDroppedEditTasksCountForTest() == 0L, "Zero dropped edit tasks");
            check(ColgramHookHandler.getDroppedMediaCopyTasksCountForTest() == 0L, "Zero dropped media copy tasks");
        } finally {
            ColgramHookHandler.clearLiveCachesForTest();
        }
    }

    public static void main(String[] args) throws Exception {
        testBackgroundLteSmartAndUltraExemptions();
        testHookPromotionAndSevenDaySurvival();
        testMultiAccountSnapshotsAndExecutors();
        System.out.println("ColgramCg47AntiDeleteSealTest: PASS");
    }
}
