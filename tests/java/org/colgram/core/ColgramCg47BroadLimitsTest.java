package org.colgram.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CG47 broad-limits, secret-chat anti-delete, uncapped storage, cloud vault durability,
 * profile-history, spool, backup (128 MB + manifests), and uncompressed HTML export tests.
 */
public final class ColgramCg47BroadLimitsTest {

    private static final long MB = 1024L * 1024L;
    private static final long SECRET_DIALOG_ID = 0x400000000000002AL;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg47BroadLimitsTest FAILED: " + msg);
        }
    }

    private static File writeSized(File f, int sizeBytes, byte seed, long mtimeMs) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            //noinspection ResultOfMethodCallIgnored
            p.mkdirs();
        }
        byte[] buf = new byte[sizeBytes];
        for (int i = 0; i < sizeBytes; i++) {
            buf[i] = (byte) ((i * 29 + seed) & 0xFF);
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(buf);
        }
        if (mtimeMs > 0L) {
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(mtimeMs);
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

    private static void testSecretChatNegativeIdsAndSharedHookApis() throws Exception {
        File tmp = Files.createTempDirectory("cg47_broad_secret_").toFile();
        boolean prevBypassNf = ColgramPremiumConfig.isBypassNoForwardsEnabled();
        try {
            ColgramConfig.resetForTest();
            ColgramPremiumConfig.setBypassNoForwardsEnabled(false);
            ColgramHookHandler.clearLiveCachesForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);

            // 1. Exact DialogObject.isEncryptedDialog(long) bitmask
            check(ColgramHookHandler.isEncryptedDialogId(SECRET_DIALOG_ID), "Secret chat ID must match bit 62");
            check(ColgramHookHandler.isEncryptedDialogId(0x4000000000000000L), "Min secret dialog ID must match");
            check(ColgramHookHandler.isEncryptedDialogId(0x7FFFFFFFFFFFFFFFL), "Max positive secret dialog ID must match");
            check(!ColgramHookHandler.isEncryptedDialogId(0L), "0 is not encrypted");
            check(!ColgramHookHandler.isEncryptedDialogId(123456789L), "Normal user ID is not encrypted");
            check(!ColgramHookHandler.isEncryptedDialogId(-1001234567890L), "Channel ID is not encrypted");
            check(!ColgramHookHandler.isEncryptedDialogId(0x2000000000000001L), "Folder dialog ID is not encrypted");
            check(!ColgramHookHandler.isEncryptedDialogId(Long.MIN_VALUE), "Negative bit-63 ID is not encrypted");
            check(!ColgramHookHandler.isEncryptedDialogId(-0x4000000000000001L), "Negative bit-62+63 ID is not encrypted");

            // 2. Negative messageId accepted ONLY for Secret Chats across HookHandler & ColgramDatabase
            check(ColgramHookHandler.isValidMessageIdForDialog(SECRET_DIALOG_ID, -210001),
                    "Secret chat negative temp messageId must be valid in HookHandler");
            check(ColgramDatabase.isValidMessageIdForDialog(SECRET_DIALOG_ID, -210001),
                    "Secret chat negative temp messageId must be valid in ColgramDatabase");
            check(!ColgramHookHandler.isValidMessageIdForDialog(SECRET_DIALOG_ID, 0),
                    "messageId=0 must stay invalid even for Secret Chats");
            check(!ColgramHookHandler.isValidMessageIdForDialog(12345L, -5),
                    "Normal PM negative messageId must stay rejected");
            check(!ColgramDatabase.isValidMessageIdForDialog(-100999L, -5),
                    "Channel negative messageId must stay rejected");

            // 3. Secret Chat outgoing tracking + single/batch anti-delete + >100 bulk promotion (cap removed!)
            ColgramConfig.setAntiDeleteEnabled(true);
            ColgramHookHandler.recordLiveOutgoingMessage(0, SECRET_DIALOG_ID, -210001, true);
            check(ColgramHookHandler.isRecordedOutgoingMessage(0, SECRET_DIALOG_ID, -210001),
                    "Secret chat negative messageId must be tracked as outgoing");
            File secretFile = writeSized(new File(tmp, "secret_img.jpg"), 2048, (byte) 1, 0L);
            ColgramHookHandler.recordLiveMediaSnapshot(0, SECRET_DIALOG_ID, -210001, 1,
                    secretFile.getAbsolutePath(), "secret_img.jpg", 2048L, "image/jpeg", 91001L, null);
            check(ColgramHookHandler.hookShouldPreventDelete(0, SECRET_DIALOG_ID, -210001, false),
                    "Secret chat negative messageId delete must be prevented");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(secretFile.getAbsolutePath()),
                    "Deleted secret chat media must be promoted to permanent pin");

            List<Integer> bulkSecretIds = new ArrayList<>(130);
            List<File> bulkFiles = new ArrayList<>(130);
            for (int i = 0; i < 130; i++) {
                int mid = -220000 - i;
                bulkSecretIds.add(mid);
                File bf = writeSized(new File(tmp, "bulk_s_" + i + ".jpg"), 512, (byte) i, 0L);
                bulkFiles.add(bf);
                ColgramHookHandler.recordLiveMediaSnapshot(0, SECRET_DIALOG_ID, mid, 1,
                        bf.getAbsolutePath(), bf.getName(), 512L, "image/jpeg", 95000L + i, null);
            }
            Set<Integer> prevented = ColgramHookHandler.hookShouldPreventDeleteBatch(0, SECRET_DIALOG_ID, bulkSecretIds, false);
            check(prevented.size() == 130, "All 130 negative Secret Chat IDs must be preserved in batch, got " + prevented.size());
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(bulkFiles.get(0).getAbsolutePath())
                            && ColgramInfiniteStorage.isPermanentAntiDeletePin(bulkFiles.get(129).getAbsolutePath()),
                    "Bulk delete promotion cap (<=100) must be lifted so all 130 files promote to permanent pin");

            // 4. Unified shouldBypassNoForwards()
            ColgramPremiumConfig.setBypassNoForwardsEnabled(false);
            ColgramConfig.setSaveOneTimeMediaEnabled(false);
            check(!ColgramHookHandler.shouldBypassNoForwards(), "shouldBypassNoForwards false when both toggles off");
            ColgramPremiumConfig.setBypassNoForwardsEnabled(true);
            check(ColgramHookHandler.shouldBypassNoForwards(), "shouldBypassNoForwards true when bypassNoForwards ON");
            ColgramPremiumConfig.setBypassNoForwardsEnabled(false);
            ColgramConfig.setSaveOneTimeMediaEnabled(true);
            check(ColgramHookHandler.shouldBypassNoForwards(), "shouldBypassNoForwards true when unlockOneTimeMedia ON");

            // 5. recordPeerProfileSnapshot: unchanged no-op, partial null inheritance, diff capture, account isolation
            ColgramHookHandler.recordPeerProfileSnapshot(0, 777001L, "Alice", "alice_u", "bio1", 101L);
            ColgramDatabase.ProfileHistoryEntry p1 = ColgramHookHandler.peekLiveProfileSnapshot(0, 777001L);
            check(p1 != null && "Alice".equals(p1.name) && "alice_u".equals(p1.username)
                            && "bio1".equals(p1.about) && p1.photoId == 101L,
                    "Initial profile snapshot stored");
            // Unchanged repeat must keep exact same object reference (no-op!)
            ColgramHookHandler.recordPeerProfileSnapshot(0, 777001L, "Alice", "alice_u", "bio1", 101L);
            check(ColgramHookHandler.peekLiveProfileSnapshot(0, 777001L) == p1,
                    "Identical profile snapshot must be an O(1) no-op");
            // Partial update with null username/about inherits previous values
            ColgramHookHandler.recordPeerProfileSnapshot(0, 777001L, "Alice New", null, null, -1L);
            ColgramDatabase.ProfileHistoryEntry p2 = ColgramHookHandler.peekLiveProfileSnapshot(0, 777001L);
            check(p2 != null && p2 != p1 && "Alice New".equals(p2.name)
                            && "alice_u".equals(p2.username) && "bio1".equals(p2.about) && p2.photoId == 101L,
                    "Partial profile update must inherit unchanged fields");
            check(ColgramHookHandler.peekLiveProfileSnapshot(1, 777001L) == null,
                    "Profile snapshot cache must be account-scoped");
        } finally {
            ColgramHookHandler.clearLiveCachesForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramConfig.resetForTest();
            ColgramPremiumConfig.setBypassNoForwardsEnabled(prevBypassNf);
            deleteRec(tmp);
        }
    }

    private static void testConfigAndFileSafetyPolicyBroadLimits() {
        ColgramConfig.resetForTest();
        try {
            check(ColgramConfig.getAntiDeleteMaxMediaMb() == 50, "Default antiDeleteMaxMediaMb must be 50");
            check(ColgramConfig.getAntiDeleteMaxMediaBytes() == 50L * MB, "Default antiDeleteMaxMediaBytes must be 50 MB");
            check(ColgramConfig.isAutoPinNeverExpire(), "Default autoPinNeverExpire must be true");
            check(!ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled(),
                    "Default antiDeleteGroupsChannelsMediaEnabled must be false");

            ColgramConfig.setAntiDeleteMaxMediaMb(0);
            check(ColgramConfig.getAntiDeleteMaxMediaMb() == 0 && ColgramConfig.getAntiDeleteMaxMediaBytes() == 0L,
                    "0 MB must mean unlimited");
            ColgramConfig.setAntiDeleteMaxMediaMb(-10);
            check(ColgramConfig.getAntiDeleteMaxMediaMb() == 0, "Negative MB clamps to 0");
            ColgramConfig.setAntiDeleteMaxMediaMb(99999);
            check(ColgramConfig.getAntiDeleteMaxMediaMb() == 2048, "Upper MB clamps to 2048");
            ColgramConfig.setAutoPinNeverExpire(false);
            check(!ColgramConfig.isAutoPinNeverExpire(), "autoPinNeverExpire setter false");
            ColgramConfig.setAntiDeleteGroupsChannelsMediaEnabled(true);
            check(ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled(), "groups/channels media setter true");

            // FileSafetyPolicy with antiDeleteExempt=true & maxAntiDeleteMediaMb=0 (unlimited)
            long tinyCap = 64L * MB; // cap/4 = 16 MB; normally clips >16 MB
            check(ColgramFileSafetyPolicy.effectiveAutoDownloadCapBytes(false, 10, 20, tinyCap, true, 0) == Long.MAX_VALUE,
                    "antiDeleteExempt=true with max=0 must report Long.MAX_VALUE cap");
            ColgramFileSafetyPolicy.SafetyAssessment unlim = ColgramFileSafetyPolicy.assess(
                    "friend_movie.mp4", "video/mp4", 500L * MB, false, 10, 20, tinyCap, true, true, 0);
            check(!unlim.autoDownloadBlocked && !unlim.isDangerousType,
                    "antiDeleteExempt=true with max=0 must bypass HARD_CEILING_* and storageCap/4");

            // Finite antiDelete cap (80 MB) bypasses cellular 50MB HARD_CEILING & cap/4 up to 80 MB
            check(!ColgramFileSafetyPolicy.assess(
                    "clip.mp4", "video/mp4", 80L * MB, false, 10, 20, tinyCap, true, true, 80).autoDownloadBlocked,
                    "80 MB clip allowed under explicit 80 MB antiDelete cap");
            check(ColgramFileSafetyPolicy.assess(
                    "clip.mp4", "video/mp4", 80L * MB + 1L, false, 10, 20, tinyCap, true, true, 80).autoDownloadBlocked,
                    ">80 MB clip blocked under explicit 80 MB antiDelete cap");

            // Malware MUST remain blocked even when antiDeleteExempt=true & max=0 (unlimited)
            check(ColgramFileSafetyPolicy.assess(
                    "trojan.apk", "application/vnd.android.package-archive", 100_000L, false, 20, 50, tinyCap, true, true, 0).autoDownloadBlocked,
                    "APK blocked even in unlimited antiDelete mode");
            check(ColgramFileSafetyPolicy.assess(
                    "photo.jpg.exe", "image/jpeg", 100_000L, false, 20, 50, tinyCap, true, true, 0).autoDownloadBlocked,
                    "Double-extension blocked even in unlimited antiDelete mode");
            check(ColgramFileSafetyPolicy.assess(
                    "doc\u202Efdp.apk", "application/pdf", 100_000L, false, 20, 50, tinyCap, true, true, 0).autoDownloadBlocked,
                    "Bidi RLO spoof blocked even in unlimited antiDelete mode");

            // Legacy 8-arg overload still enforces storageCap/4 and network hard ceilings
            check(ColgramFileSafetyPolicy.assess(
                    "clip.mp4", "video/mp4", 25L * MB, false, 50, 50, tinyCap, true).autoDownloadBlocked,
                    "Legacy 8-arg assess still enforces storageCap/4");
        } finally {
            ColgramConfig.resetForTest();
        }
    }

    private static void testInfiniteStorageAccountScopedPinsChannelNormAndDiskFloor() throws Exception {
        File tmp = Files.createTempDirectory("cg47_broad_pins_").toFile();
        try {
            ColgramConfig.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);

            check(Arrays.equals(ColgramInfiniteStorage.getCapPresetsMb(), new int[]{128, 256, 512, 1024, 1536, 2048, 0}),
                    "CAP_PRESETS_MB must end with 0 (unlimited)");
            check("Без лимита".equals(ColgramInfiniteStorage.formatCapLabel(0)),
                    "formatCapLabel(0) must be 'Без лимита'");

            // Account-scoped pins + Android -channelId / +channelId / Bot-API -100... normalization
            File acc0File = writeSized(new File(tmp, "acc0_ch.jpg"), 2048, (byte) 1, 0L);
            File acc1File = writeSized(new File(tmp, "acc1_ch.jpg"), 2048, (byte) 2, 0L);
            File secretAuto = writeSized(new File(tmp, "sec_auto.jpg"), 2048, (byte) 3, 0L);

            long rawChannelId = 123456789L;
            long androidChannelDid = -rawChannelId;
            long botApiChannelDid = -1000000000000L - rawChannelId;

            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 0, androidChannelDid, 42, acc0File.getAbsolutePath(), false);
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 1, androidChannelDid, 42, acc1File.getAbsolutePath(), false);
            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 0, SECRET_DIALOG_ID, -777, secretAuto.getAbsolutePath(), false);

            // Promote acc 0 using Bot-API channelId form -> matches acc 0 ONLY, leaves acc 1 non-permanent!
            int promoted = ColgramInfiniteStorage.promotePinnedMessageToPermanent(null, 0, botApiChannelDid, 42);
            check(promoted == 1, "Bot-API channelId must match Android -channelId pin for account 0");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(acc0File.getAbsolutePath()), "Account 0 pin promoted");
            check(!ColgramInfiniteStorage.isPermanentAntiDeletePin(acc1File.getAbsolutePath()),
                    "Account 1 pin must remain isolated and non-permanent");

            // Promote secret chat negative messageId
            check(ColgramInfiniteStorage.promotePinnedMessageToPermanent(null, 0, SECRET_DIALOG_ID, -777) == 1,
                    "Secret chat negative messageId pin must promote to permanent");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(secretAuto.getAbsolutePath()),
                    "Secret chat pin is permanent");

            // 7-column TSV round-trip persists account field
            ColgramInfiniteStorage.flushPinsNow();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);
            String normAcc0 = ColgramStorageIndex.normalizePath(acc0File);
            String normAcc1 = ColgramStorageIndex.normalizePath(acc1File);
            check(ColgramInfiniteStorage.getPinnedAntiDeletePathsForDialog(null, 0, rawChannelId).contains(normAcc0),
                    "Account 0 persisted & matched via +channelId");
            check(!ColgramInfiniteStorage.getPinnedAntiDeletePathsForDialog(null, 0, rawChannelId).contains(normAcc1),
                    "Account 1 pin must NOT leak into Account 0 query after restart");
            check(ColgramInfiniteStorage.getPinnedAntiDeletePathsForDialog(null, 1, androidChannelDid).contains(normAcc1),
                    "Account 1 persisted cleanly");

            // autoPinNeverExpire=true keeps acc1File past 7d when disk space is healthy,
            // but low-disk StatFs floor breach prunes non-permanent acc1File while keeping permanent acc0File!
            long farFuture = System.currentTimeMillis() + ColgramInfiniteStorage.AUTO_PIN_MAX_AGE_MS + 3_600_000L;
            ColgramInfiniteStorage.setAvailableDiskBytesForTest(4L * 1024L * MB);
            check(ColgramInfiniteStorage.pruneExpiredAutoPins(farFuture) == 0,
                    "Healthy disk + autoPinNeverExpire=true must keep non-permanent auto-pin past 7d");
            check(ColgramInfiniteStorage.isAntiDeletePinned(acc1File.getAbsolutePath()), "acc1File still pinned");

            ColgramInfiniteStorage.setAvailableDiskBytesForTest(100L * MB); // below 512 MB floor
            int floorPruned = ColgramInfiniteStorage.pruneExpiredAutoPins(farFuture);
            check(floorPruned == 1, "Low-disk floor breach must prune expired non-permanent auto-pin, got " + floorPruned);
            check(!ColgramInfiniteStorage.isAntiDeletePinned(acc1File.getAbsolutePath()), "Non-permanent pin pruned on low disk");
            check(ColgramInfiniteStorage.isAntiDeletePinned(acc0File.getAbsolutePath())
                            && ColgramInfiniteStorage.isAntiDeletePinned(secretAuto.getAbsolutePath()),
                    "Permanent pins MUST survive even when low-disk floor is breached");
        } finally {
            ColgramInfiniteStorage.resetForTest();
            ColgramConfig.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testUncappedStorageEnforcerExportsAndStorageIndex() throws Exception {
        File tmp = Files.createTempDirectory("cg47_broad_storage_").toFile();
        try {
            ColgramConfig.resetForTest();
            ColgramShieldConfig.resetForTest();
            ColgramStorageIndex.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramStorageIndex.init(tmp);
            ColgramInfiniteStorage.initPinsForDirectory(new File(tmp, "colgram_vault"));

            // 1. ShieldConfig + UnlimitedMemory uncapped sync (no split-brain)
            ColgramUnlimitedMemory.applyStorageCap(null, 0);
            check(ColgramShieldConfig.getStorageHardCapMb() == 0
                            && !ColgramShieldConfig.isStorageCapEnabled()
                            && ColgramShieldConfig.isExplicitlyUncapped(),
                    "applyStorageCap(0) must cleanly set explicit uncapped mode without split-brain");

            // 2. exports/ is protected & secret-chat negative shadow key parses
            check(ColgramStorageCapEnforcer.isProtectedDirectoryName("exports"),
                    "exports must be in isProtectedDirectoryName");
            long[] secKey = ColgramStorageCapEnforcer.parseShadowPreviewKeyWithAccount(
                    "a1_" + SECRET_DIALOG_ID + "_-405.webp");
            check(secKey != null && secKey[0] == 1L && secKey[1] == SECRET_DIALOG_ID && secKey[2] == -405L,
                    "Shadow preview key parser must allow negative secret-chat messageId");

            // 3. Uncapped enforcer (capBytes == 0L) skips media_history pruning, shadow pruning, JPEG transcode, Phase C
            long now = System.currentTimeMillis();
            long old = now - 90L * 86_400_000L;
            File colgramRoot = new File(tmp, "Colgram");
            File mediaHist = new File(tmp, "media_history");
            File shadowDir = new File(tmp, "shadow_previews");
            File exportsDir = new File(colgramRoot, "exports");

            File bigHist1 = writeSized(new File(mediaHist, "h1.mp4"), (int) (36L * MB), (byte) 1, old);
            File bigHist2 = writeSized(new File(mediaHist, "h2.mp4"), (int) (36L * MB), (byte) 2, old + 1000L);
            File bigShadow1 = writeSized(new File(shadowDir, "100_1.webp"), (int) (20L * MB), (byte) 3, old);
            File bigShadow2 = writeSized(new File(shadowDir, "100_2.webp"), (int) (20L * MB), (byte) 4, old + 1000L);
            File bigPhoto = writeSized(new File(colgramRoot, "Images/orig.jpg"), 400_000, (byte) 5, old);
            File exportHtml = writeSized(new File(exportsDir, "chat_1.html"), 500_000, (byte) 6, old);

            AtomicInteger transcodeCalls = new AtomicInteger(0);
            ColgramStorageOptimizer.ImageTranscoder spyTranscoder = (src, dst, preset) -> {
                transcodeCalls.incrementAndGet();
                return false;
            };
            ColgramStorageCapEnforcer.EnforcementReport rep = ColgramStorageCapEnforcer.enforceCapSync(
                    Collections.singletonList(colgramRoot),
                    tmp,
                    shadowDir,
                    0L, // EXPLICIT UNCAPPED
                    Collections.emptySet(),
                    spyTranscoder,
                    true,
                    false,
                    true,
                    now);
            check(bigHist1.exists() && bigHist2.exists(), "Uncapped mode must NOT prune media_history > 64 MB");
            check(bigShadow1.exists() && bigShadow2.exists(), "Uncapped mode must NOT prune shadow_previews > 32 MB");
            check(transcodeCalls.get() == 0 && bigPhoto.length() == 400_000L,
                    "Uncapped mode must NOT run lossy JPEG transcoder in Phase B");
            check(exportHtml.exists(), "exports/ file preserved in uncapped mode");
            check(rep.phaseCEvictedBytes == 0L, "Uncapped mode must NOT run Phase C eviction");

            // Even under tight finite cap, Colgram/exports/*.html MUST remain protected!
            File tightHog = writeSized(new File(colgramRoot, "Video/hog.mp4"), (int) (18L * MB), (byte) 7, old);
            ColgramStorageCapEnforcer.enforceCapSync(
                    Collections.singletonList(colgramRoot),
                    tmp,
                    null,
                    10L * MB,
                    Collections.emptySet(),
                    null,
                    false,
                    false,
                    true,
                    now);
            check(!tightHog.exists() && exportHtml.exists(),
                    "Tight finite cap must evict video hog while strictly protecting Colgram/exports/");

            // 4. ColgramStorageIndex: MAX_INDEX_ENTRIES == 100_000 + STATE_COMPRESSED/DEDUP_* exempt
            check(ColgramStorageIndex.MAX_INDEX_ENTRIES == 100_000,
                    "MAX_INDEX_ENTRIES must be 100_000");
            check(ColgramStorageIndex.isEvictionExemptState(ColgramStorageIndex.STATE_COMPRESSED)
                            && ColgramStorageIndex.isEvictionExemptState(ColgramStorageIndex.STATE_DEDUP_LINK)
                            && ColgramStorageIndex.isEvictionExemptState(ColgramStorageIndex.STATE_DEDUP_CAS)
                            && !ColgramStorageIndex.isEvictionExemptState(ColgramStorageIndex.STATE_SKIPPED_OPTIMAL)
                            && !ColgramStorageIndex.isEvictionExemptState(ColgramStorageIndex.STATE_DEHYDRATED),
                    "Eviction exemption classification mismatch");
            ColgramStorageIndex.resetForTest();
            ColgramStorageIndex.recordEntry("/c/dedup_link.jpg", 4000, 4000, 1L, "h1", ColgramStorageIndex.STATE_DEDUP_LINK);
            ColgramStorageIndex.recordEntry("/c/dedup_cas.jpg", 4000, 4000, 2L, "h2", ColgramStorageIndex.STATE_DEDUP_CAS);
            for (int i = 0; i < ColgramStorageIndex.MAX_INDEX_ENTRIES + 3; i++) {
                ColgramStorageIndex.recordEntry("/s/skip_" + i + ".jpg", 1000, 1000, 10L + i, "", ColgramStorageIndex.STATE_SKIPPED_OPTIMAL);
            }
            check(ColgramStorageIndex.getEntry("/c/dedup_link.jpg") != null
                            && ColgramStorageIndex.getEntry("/c/dedup_cas.jpg") != null,
                    "STATE_DEDUP_LINK and STATE_DEDUP_CAS must never be evicted");
            check(ColgramStorageIndex.getEntry("/s/skip_0.jpg") == null,
                    "Oldest STATE_SKIPPED_OPTIMAL must evict cleanly");
        } finally {
            ColgramStorageIndex.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramShieldConfig.resetForTest();
            ColgramConfig.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testCloudVaultRealDehydrationAndPendingPersistence() throws Exception {
        File tmp = Files.createTempDirectory("cg47_broad_cv_").toFile();
        try {
            ColgramStorageIndex.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramCloudVault.resetForTest();
            ColgramStorageIndex.init(tmp);
            ColgramInfiniteStorage.initPinsForDirectory(tmp);
            ColgramCloudVault.initForDirectory(tmp);

            check(ColgramCloudVault.MAX_PENDING_UPLOADS == 4096, "MAX_PENDING_UPLOADS must be 4096");

            File f1 = writeSized(new File(tmp, "vault_pending.mp4"), 4096, (byte) 1, 0L);
            File f2 = writeSized(new File(tmp, "vault_batch.mp4"), 8192, (byte) 2, 0L);
            long vaultDid = 987654321L;

            ColgramCloudVault.PendingUpload pu = ColgramCloudVault.recordPendingUploadForPersistence(
                    null, f1, ColgramCloudVault.CAT_VIDEO, "vacation", vaultDid, true);
            check(pu != null && ColgramCloudVault.listPendingUploads(null).size() == 1,
                    "Pending upload recorded");

            // Simulate process kill & reload from colgram_cloud_vault_pending_v1.tsv.gz
            ColgramCloudVault.resetForTest();
            ColgramCloudVault.initForDirectory(tmp);
            List<ColgramCloudVault.PendingUpload> reloaded = ColgramCloudVault.listPendingUploads(null);
            check(reloaded.size() == 1 && reloaded.get(0).cloudDialogId == vaultDid
                            && "vacation".equals(reloaded.get(0).tags),
                    "Pending upload must survive process kill via TSV manifest");

            // Confirm upload with real msgId=4321 -> removes from pending + dehydrates with real (vaultDid, 4321)!
            ColgramCloudVault.VaultItem done = ColgramCloudVault.confirmCloudUploadComplete(
                    null, f1.getAbsolutePath(), 4321, true);
            check(done != null && done.evictedLocally && !f1.exists(), "Confirmed upload evicted locally");
            check(ColgramCloudVault.listPendingUploads(null).isEmpty(), "Pending manifest cleared after ACK");
            ColgramStorageIndex.Entry deh1 = ColgramStorageIndex.getDehydratedEntry(f1.getAbsolutePath());
            check(deh1 != null && deh1.dialogId == vaultDid && deh1.msgId == 4321,
                    "evictLocalFileSafe must store real (cloudDialogId, cloudMsgId) in ColgramStorageIndex, got "
                            + (deh1 == null ? "null" : (deh1.dialogId + "/" + deh1.msgId)));

            // evictAllUploadedLocalCopies also preserves real (cloudDialogId, cloudMsgId)
            ColgramCloudVault.setVaultChannel(null, vaultDid, "Cloud");
            ColgramCloudVault.VaultItem keep = ColgramCloudVault.confirmCloudUploadComplete(
                    null, f2.getAbsolutePath(), 5432, false);
            check(keep != null && f2.exists(), "Second upload kept locally before bulk evict");
            long freed = ColgramCloudVault.evictAllUploadedLocalCopies(null);
            check(freed == 8192L && !f2.exists(), "evictAllUploadedLocalCopies freed 8192B");
            ColgramStorageIndex.Entry deh2 = ColgramStorageIndex.getDehydratedEntry(f2.getAbsolutePath());
            check(deh2 != null && deh2.dialogId == vaultDid && deh2.msgId == 5432,
                    "evictAllUploadedLocalCopies must preserve real (cloudDialogId, cloudMsgId)");
        } finally {
            ColgramCloudVault.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramStorageIndex.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testTrafficSaverBroadExemptionAndLruTransfers() {
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramConfig.resetForTest();
        try {
            ColgramConfig.setAntiDeleteEnabled(true);
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
            ColgramTrafficSaver.setPreserveAntiDeleteMedia(null, true);

            // GIF & Document exempted in PM up to configurable cap
            check(ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_GIF, 12L * MB, true, false, true),
                    "12 MB PM GIF must be exempt");
            check(ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_DOCUMENT, 45L * MB, true, false, true),
                    "45 MB PM Document must be exempt under 50 MB default cap");

            // 0 = unlimited allows 200 MB PM video
            ColgramConfig.setAntiDeleteMaxMediaMb(0);
            check(ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_VIDEO, 200L * MB, true, false, true),
                    "maxMediaMb=0 (unlimited) must exempt 200 MB PM video");
            check(!ColgramTrafficSaver.canBlockAutoDownload(ColgramTrafficSaver.MEDIA_VIDEO, 200L * MB, false, false, true, false, true),
                    "maxMediaMb=0 must not block 200 MB PM video even on bg LTE ULTRA");

            // Opt-in groups/channels Anti-Delete media toggle
            ColgramConfig.setAntiDeleteMaxMediaMb(50);
            check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_VIDEO, 10L * MB, false, false, true),
                    "Groups/channels off by default");
            ColgramConfig.setAntiDeleteGroupsChannelsMediaEnabled(true);
            check(ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_VIDEO, 10L * MB, false, false, true),
                    "Groups/channels media exempt when opt-in toggle enabled");
            check(!ColgramTrafficSaver.isExemptForAntiDelete(ColgramTrafficSaver.MEDIA_STORY, 2L * MB, false, false, true),
                    "Stories remain non-exempt even when groups/channels toggle enabled");

            // LRU eviction on recentCompletedTransfers (NEVER .clear()!)
            long t0 = 1_000_000L;
            for (int i = 0; i < 512; i++) {
                ColgramTrafficSaver.markTransferCompleted("k_" + i, t0 + i);
            }
            check(ColgramTrafficSaver.getRecentCompletedTransfersSizeForTest() == 512,
                    "recentCompletedTransfers holds 512 entries");
            // Touch k_0 so k_1 becomes eldest!
            check(ColgramTrafficSaver.isDuplicateRecentTransfer("k_0", 100_000L, t0 + 1000L),
                    "k_0 is still recent & gets LRU-refreshed");
            ColgramTrafficSaver.markTransferCompleted("k_512", t0 + 1001L);
            check(ColgramTrafficSaver.getRecentCompletedTransfersSizeForTest() == 512,
                    "Adding 513th entry must evict 1 eldest (size stays 512), NOT wipe map via .clear()");
            check(ColgramTrafficSaver.isDuplicateRecentTransfer("k_0", 100_000L, t0 + 1002L),
                    "Recently touched k_0 must survive 513th insert");
            check(!ColgramTrafficSaver.isDuplicateRecentTransfer("k_1", 100_000L, t0 + 1002L),
                    "Untouched eldest k_1 must be the single evicted entry");
            check(ColgramTrafficSaver.isDuplicateRecentTransfer("k_512", 100_000L, t0 + 1002L),
                    "Newest k_512 must be present");
        } finally {
            ColgramTrafficSaver.resetForTest();
            ColgramShieldConfig.resetForTest();
            ColgramConfig.resetForTest();
        }
    }

    private static void testHookHandlerSnapshotsMediaTlSpoolAndCopyAsync() throws Exception {
        File tmp = Files.createTempDirectory("cg47_broad_spool_").toFile();
        try {
            ColgramConfig.resetForTest();
            ColgramHookHandler.clearLiveCachesForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);

            check(ColgramHookHandler.LIVE_SNAPSHOT_CAP == 10_000, "LIVE_SNAPSHOT_CAP must be 10_000");

            // mediaTlB64 preservation in hookOnMediaChangedWithNew
            ColgramHookHandler.recordLiveMediaSnapshot(0, 555L, 10, 1, "/tmp/old.jpg", "old.jpg", 1024L, "image/jpeg", 7001L, "TL_OLD_B64");
            // Same remoteId without new TL preserves existing mediaTlB64
            ColgramHookHandler.hookOnMediaChangedWithNew(0, 555L, 10, 1, "/tmp/old_v2.jpg", "old.jpg", 1024L, "image/jpeg", 7001L, 1700000000L);
            check("TL_OLD_B64".equals(ColgramHookHandler.getLiveMediaTlB64ForTest(0, 555L, 10)),
                    "Same remoteId update must preserve mediaTlB64");
            // 11-arg replacement stores new mediaTlB64
            ColgramHookHandler.hookOnMediaChangedWithNew(0, 555L, 10, 2, "/tmp/new.mp4", "new.mp4", 4096L, "video/mp4", 7002L, "TL_NEW_B64", 1700000005L);
            check("TL_NEW_B64".equals(ColgramHookHandler.getLiveMediaTlB64ForTest(0, 555L, 10)),
                    "11-arg replacement must store new mediaTlB64");

            // copyRevisionFileAsync runs off-thread & invokes callback
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<String> workerName = new AtomicReference<>();
            ColgramHookHandler.copyRevisionFileAsync("/nonexistent/src.jpg", "src.jpg", res -> {
                workerName.set(Thread.currentThread().getName());
                latch.countDown();
            });
            check(latch.await(5L, TimeUnit.SECONDS), "copyRevisionFileAsync callback must complete");
            check(workerName.get() != null && workerName.get().contains("colgram-media-copy"),
                    "copyRevisionFileAsync must run on colgram-media-copy executor, got " + workerName.get());

            // Persistent spool file round-trip across simulated restart
            ColgramHookHandler.setSpoolDirForTest(tmp);
            File spooledMedia = writeSized(new File(tmp, "spooled_rev.jpg"), 1024, (byte) 9, 0L);
            check(ColgramHookHandler.spoolEditTaskForTest(0, 888L, 11, "prev\tline\n2", "", 1700000010L),
                    "spoolEditTaskForTest succeeds");
            check(ColgramHookHandler.spoolMediaTaskForTest(0, 888L, 12, 1, spooledMedia.getAbsolutePath(),
                    "spooled_rev.jpg", 1024L, "image/jpeg", 8001L, 1700000020L, "TL_SPOOL"),
                    "spoolMediaTaskForTest succeeds");
            check(ColgramHookHandler.getPendingSpoolLineCountForTest() == 2, "2 spool lines persisted on disk");

            int replayed = ColgramHookHandler.drainPersistentSpoolSync(null, tmp);
            check(replayed == 2, "drainPersistentSpoolSync must replay 2 lines, got " + replayed);
            check(ColgramHookHandler.getPendingSpoolLineCountForTest() == 0, "Spool file emptied after drain");
            check(!new File(tmp, "colgram_pending_tasks_v1.spool.draining").exists(), ".draining cleaned up");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(spooledMedia.getAbsolutePath()),
                    "Spooled media replay must promote pin to permanent");
        } finally {
            ColgramHookHandler.clearLiveCachesForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramConfig.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testDatabaseRetryBackoffAndContracts() throws Exception {
        check(Arrays.equals(ColgramDatabase.DB_RETRY_BACKOFF_MS, new long[]{15L, 40L, 100L, 250L}),
                "DB_RETRY_BACKOFF_MS must be {15, 40, 100, 250}");
        check("profile_history".equals(ColgramDatabase.TABLE_PROFILE_HISTORY),
                "TABLE_PROFILE_HISTORY constant must be profile_history");

        // Retry helper succeeds on 4th attempt after 3 SQLite-locked errors
        AtomicInteger attempts = new AtomicInteger(0);
        String res = ColgramDatabase.executeWithBackoffForTest(new long[]{1L, 1L, 1L, 1L}, () -> {
            if (attempts.incrementAndGet() < 4) {
                throw new IllegalStateException("database is locked (code 5)");
            }
            return "OK_4TH";
        });
        check("OK_4TH".equals(res) && attempts.get() == 4, "Retry helper must retry 3 locked errors and succeed on 4th");

        // Non-retryable exception fails immediately on 1st attempt
        AtomicInteger nonRetryAttempts = new AtomicInteger(0);
        boolean threw = false;
        try {
            ColgramDatabase.executeWithBackoffForTest(new long[]{1L, 1L, 1L, 1L}, () -> {
                nonRetryAttempts.incrementAndGet();
                throw new IllegalArgumentException("bad sql syntax");
            });
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw && nonRetryAttempts.get() == 1, "Non-retryable error must NOT retry");

        // Source contract verification for SQLite-dependent paths
        File dbSrc = new File("colgram-core/src/main/java/org/colgram/core/ColgramDatabase.java");
        String src = new String(Files.readAllBytes(dbSrc.toPath()), StandardCharsets.UTF_8);
        check(src.contains("\"db_clear_media_rev_paths\""), "Error tag fixed to db_clear_media_rev_paths");
        check(src.contains("WHERE NOT EXISTS (") && src.contains("SELECT 1 FROM \" + TABLE_DELETED + \" d"),
                "pruneShadowOverflow must skip TABLE_DELETED rows");
        check(src.contains("ColgramInfiniteStorage.isAntiDeletePinned"),
                "pruneShadowOverflow must skip anti-delete pinned shadow previews");
        check(src.contains("lookupShadowPreviewFromSqlite"),
                "shadowPreviewCache miss must fall back to SQLite");
        check(src.contains("previousText == null"),
                "saveMessageEdit must allow blank previousText (\"\")");
    }

    private static void testPersistentBackup128MbManifestsAndUncompressedExport() throws Exception {
        File tmp = Files.createTempDirectory("cg47_broad_bkp_").toFile();
        try {
            check(ColgramPersistentBackup.MAX_VAULT_DB_BYTES == 128 * 1024 * 1024,
                    "MAX_VAULT_DB_BYTES must be 128 MB");

            // Check SNAPSHOT_PREF_FILES includes traffic_saver & cloud_vault prefs
            java.lang.reflect.Field prefField = ColgramPersistentBackup.class.getDeclaredField("SNAPSHOT_PREF_FILES");
            prefField.setAccessible(true);
            List<String> prefList = Arrays.asList((String[]) prefField.get(null));
            check(prefList.contains("colgram_traffic_saver.xml"), "SNAPSHOT_PREF_FILES must include colgram_traffic_saver.xml");
            check(prefList.contains("colgram_cloud_vault.xml"), "SNAPSHOT_PREF_FILES must include colgram_cloud_vault.xml");

            // Check collectVaultManifestEntries includes all vault/index TSV manifests
            File filesDir = new File(tmp, "files");
            writeSized(new File(filesDir, "colgram_vault/colgram_antidelete_pins_v1.tsv.gz"), 256, (byte) 1, 0L);
            writeSized(new File(filesDir, "colgram_vault/colgram_cloud_vault_v1.tsv.gz"), 256, (byte) 2, 0L);
            writeSized(new File(filesDir, "colgram_vault/colgram_cloud_vault_pending_v1.tsv.gz"), 256, (byte) 3, 0L);
            writeSized(new File(filesDir, "colgram_storage_index_v1.tsv.gz"), 256, (byte) 4, 0L);
            Map<String, byte[]> manifestEntries = new LinkedHashMap<>();
            ColgramPersistentBackup.collectVaultManifestEntries(filesDir, manifestEntries);
            check(manifestEntries.containsKey("files/colgram_vault/colgram_antidelete_pins_v1.tsv.gz")
                            && manifestEntries.containsKey("files/colgram_vault/colgram_cloud_vault_v1.tsv.gz")
                            && manifestEntries.containsKey("files/colgram_vault/colgram_cloud_vault_pending_v1.tsv.gz")
                            && manifestEntries.containsKey("files/colgram_storage_index_v1.tsv.gz"),
                    "All vault & storage index manifests must be collected into backup snapshot");

            // 36 MB compressible colgram_vault.db (> old 16 MB & > 32 MB entry limit) compresses, encodes, & restores exact bytes!
            File db36 = new File(tmp, "colgram_vault.db");
            byte[] page = new byte[65536];
            for (int i = 0; i < page.length; i++) {
                page[i] = (byte) ((i % 64) + 32);
            }
            int pages = (int) ((36L * MB) / page.length);
            try (FileOutputStream fos = new FileOutputStream(db36)) {
                for (int p = 0; p < pages; p++) {
                    fos.write(page);
                }
            }
            Map<String, byte[]> dbEntries = new LinkedHashMap<>();
            ColgramPersistentBackup.collectVaultDbEntries(db36, dbEntries);
            check(dbEntries.containsKey("databases/colgram_vault.db.gz"),
                    "36 MB DB must be stored compressed as databases/colgram_vault.db.gz");
            byte[] encoded = ColgramPersistentBackup.encodeSnapshot(dbEntries, System.currentTimeMillis());
            Map<String, byte[]> decoded = ColgramPersistentBackup.decodeSnapshot(encoded);
            File restoreDir = new File(tmp, "restored_dbs");
            check(ColgramPersistentBackup.restoreVaultDbEntries(decoded, restoreDir),
                    "restoreVaultDbEntries must restore compressed 36 MB DB");
            File restoredDb = new File(restoreDir, "colgram_vault.db");
            check(restoredDb.isFile() && restoredDb.length() == 36L * MB,
                    "Restored DB length must equal exact 36 MB, got " + restoredDb.length());

            // > 128 MB DB MUST throw explicit IllegalStateException (NEVER silent skip!)
            File dbTooBig = new File(tmp, "too_big.db");
            try (RandomAccessFile raf = new RandomAccessFile(dbTooBig, "rw")) {
                raf.setLength(129L * MB);
            }
            boolean threwTooBig = false;
            try {
                ColgramPersistentBackup.collectVaultDbEntries(dbTooBig, new LinkedHashMap<>());
            } catch (IllegalStateException expected) {
                threwTooBig = expected.getMessage() != null && expected.getMessage().contains("128");
            }
            check(threwTooBig, ">128 MB DB must throw explicit IllegalStateException instead of silently skipping");

            // ColgramChatExport keeps >= 256 KB HTML uncompressed (.html, NOT .html.gz)
            File expDir = new File(tmp, "exports");
            StringBuilder bigHtml = new StringBuilder(420_000);
            bigHtml.append("<!DOCTYPE html><html><body>");
            for (int i = 0; i < 8000; i++) {
                bigHtml.append("<div class=\"m\">Message #").append(i).append(" plain uncompressed HTML</div>");
            }
            bigHtml.append("</body></html>");
            File exported = ColgramChatExport.writeExportHtml(expDir, -100123456L, bigHtml.toString());
            check(exported != null && exported.isFile() && exported.getName().endsWith(".html")
                            && !exported.getName().endsWith(".html.gz"),
                    "Export >= 256 KB must remain uncompressed .html, got " + exported);
            check(exported.length() > 300_000L, "Exported HTML must hold full uncompressed bytes");
            String readBack = new String(Files.readAllBytes(exported.toPath()), StandardCharsets.UTF_8);
            check(readBack.contains("Message #7999"), "Exported HTML content intact");
        } finally {
            deleteRec(tmp);
        }
    }

    public static void main(String[] args) throws Exception {
        testSecretChatNegativeIdsAndSharedHookApis();
        testConfigAndFileSafetyPolicyBroadLimits();
        testInfiniteStorageAccountScopedPinsChannelNormAndDiskFloor();
        testUncappedStorageEnforcerExportsAndStorageIndex();
        testCloudVaultRealDehydrationAndPendingPersistence();
        testTrafficSaverBroadExemptionAndLruTransfers();
        testHookHandlerSnapshotsMediaTlSpoolAndCopyAsync();
        testDatabaseRetryBackoffAndContracts();
        testPersistentBackup128MbManifestsAndUncompressedExport();
        System.out.println("ColgramCg47BroadLimitsTest: PASS");
    }
}
