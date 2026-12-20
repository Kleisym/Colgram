package org.colgram.core;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CG47 regression tests covering Cloud Vault ACK-gated eviction, Infinite Storage presets/pins/async flush,
 * single-pass StorageCapEnforcer (media_history & shadow preview pin protection, age-weighted LRU,
 * multi-account shadow preview key parsing, 3-slot messages_log rotation, dehydrated metadata preservation),
 * deterministic LRU ColgramStorageIndex cap + no filename-collision fallback, and deduped TrafficSaver stats.
 */
public final class ColgramCg47StorageTrafficTest {

    private static final long MB = 1024L * 1024L;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg47StorageTrafficTest FAILED: " + msg);
        }
    }

    private static File writeBytes(File f, byte[] data, long mtimeMs) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.exists()) {
            //noinspection ResultOfMethodCallIgnored
            p.mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        }
        if (mtimeMs > 0L) {
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(mtimeMs);
        }
        return f;
    }

    private static File writeSized(File f, int sizeBytes, byte seed, long mtimeMs) throws Exception {
        byte[] buf = new byte[sizeBytes];
        for (int i = 0; i < sizeBytes; i++) {
            buf[i] = (byte) ((i * 17 + seed) & 0xFF);
        }
        return writeBytes(f, buf, mtimeMs);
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

    private static void testCloudVaultAckGatedEviction() throws Exception {
        File tmp = Files.createTempDirectory("cg47_vault_").toFile();
        try {
            ColgramCloudVault.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramCloudVault.initForDirectory(tmp);
            ColgramInfiniteStorage.initPinsForDirectory(tmp);

            File f1 = writeSized(new File(tmp, "doc_pending.pdf"), 4096, (byte) 1, 0L);
            // Without delegate and without real Telegram runtime, uploadAndEvictLocalSync must NEVER delete local file or store fake msgId.
            ColgramCloudVault.VaultItem noAck = ColgramCloudVault.uploadAndEvictLocalSync(
                    null, f1, ColgramCloudVault.CAT_FILE, "pending", null, true);
            check(noAck == null && f1.exists(), "Local file MUST remain intact when no real server ACK exists");
            check(ColgramCloudVault.getStats(null).itemCount == 0, "No fake timestamp cloudMsgId may be indexed");

            // confirmCloudUploadComplete rejects <= 0 msgId and leaves file intact
            check(ColgramCloudVault.confirmCloudUploadComplete(null, f1.getAbsolutePath(), 0, true) == null && f1.exists(),
                    "Zero msgId must never evict local file");
            check(ColgramCloudVault.confirmCloudUploadComplete(null, f1.getAbsolutePath(), -5, true) == null && f1.exists(),
                    "Negative msgId must never evict local file");

            // autoEvict=false keeps local file even after real ACK
            ColgramCloudVault.VaultItem keepLocal = ColgramCloudVault.confirmCloudUploadComplete(
                    null, f1.getAbsolutePath(), 777, false);
            check(keepLocal != null && keepLocal.cloudMsgId == 777 && !keepLocal.evictedLocally && f1.exists(),
                    "Real ACK with autoEvict=false must preserve local file and record real msgId");

            // Pinned anti-delete file must not be evicted by evictAllUploadedLocalCopies
            ColgramInfiniteStorage.pinAntiDeleteMedia(f1.getAbsolutePath(), true);
            long freedPinned = ColgramCloudVault.evictAllUploadedLocalCopies(null);
            check(freedPinned == 0L && f1.exists(), "evictAllUploadedLocalCopies must skip anti-delete pinned files");

            // Separate file with real ACK and autoEvict=true IS evicted cleanly
            File f2 = writeSized(new File(tmp, "clip_ack.mp4"), 8192, (byte) 2, 0L);
            ColgramCloudVault.VaultItem ackEvict = ColgramCloudVault.confirmCloudUploadComplete(
                    null, f2.getAbsolutePath(), 888, true);
            check(ackEvict != null && ackEvict.cloudMsgId == 888 && ackEvict.evictedLocally && !f2.exists(),
                    "Real ACK with autoEvict=true must evict local copy after confirmation");

            // backupPinnedAntiDeleteToCloudVault passes autoEvict=false per call without mutating global flag
            check(ColgramCloudVault.isAutoEvictAfterUpload(null), "Global autoEvict starts true");
            AtomicInteger calls = new AtomicInteger(0);
            int backed = ColgramInfiniteStorage.backupPinnedAntiDeleteToCloudVault(
                    null, (did, file, cat, cap) -> 5000 + calls.incrementAndGet());
            check(backed == 1 && f1.exists() && ColgramCloudVault.isAutoEvictAfterUpload(null),
                    "backupPinnedAntiDeleteToCloudVault must preserve local file and leave global autoEvict untouched");
        } finally {
            ColgramInfiniteStorage.resetForTest();
            ColgramCloudVault.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testInfiniteStoragePresetsAndPinBudget() throws Exception {
        File tmp = Files.createTempDirectory("cg47_pins_").toFile();
        try {
            check(Arrays.equals(ColgramInfiniteStorage.getCapPresetsMb(), new int[]{128, 256, 512, 1024, 1536, 2048, 0}),
                    "CAP_PRESETS_MB must include 1536, 2048, and 0 (unlimited)");

            ColgramConfig.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);
            File autoOld = writeSized(new File(tmp, "auto_old.jpg"), 2048, (byte) 3, 0L);
            File permDel = writeSized(new File(tmp, "deleted_grp.mp4"), 4096, (byte) 4, 0L);

            ColgramInfiniteStorage.pinAntiDeleteMedia(null, 100L, 1, autoOld.getAbsolutePath());
            ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(null, -100123L, 55, permDel.getAbsolutePath());
            check(!ColgramInfiniteStorage.isPermanentAntiDeletePin(autoOld.getAbsolutePath()),
                    "Auto-pinned PM media starts non-permanent");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(permDel.getAbsolutePath()),
                    "Promoted deleted media must be permanent");

            // Flushing persists permanent flag across restart without blocking caller on every pin
            ColgramInfiniteStorage.flushPinsNow();
            ColgramInfiniteStorage.resetForTest();
            ColgramInfiniteStorage.initPinsForDirectory(tmp);
            check(ColgramInfiniteStorage.isAntiDeletePinned(autoOld.getAbsolutePath()), "Auto pin persisted");
            check(ColgramInfiniteStorage.isPermanentAntiDeletePin(permDel.getAbsolutePath()), "Permanent pin persisted");

            // Default autoPinNeverExpire=true keeps auto-pins past 7d; turning it off prunes non-permanent after 7d
            long eightDaysLater = System.currentTimeMillis() + ColgramInfiniteStorage.AUTO_PIN_MAX_AGE_MS + 60_000L;
            check(ColgramInfiniteStorage.pruneExpiredAutoPins(eightDaysLater) == 0,
                    "Default autoPinNeverExpire=true keeps auto pin past 7d");
            ColgramConfig.setAutoPinNeverExpire(false);
            int pruned = ColgramInfiniteStorage.pruneExpiredAutoPins(eightDaysLater);
            check(pruned == 1, "Expired non-permanent auto pin must be pruned after 7d when autoPinNeverExpire=false");
            check(!ColgramInfiniteStorage.isAntiDeletePinned(autoOld.getAbsolutePath()), "Old auto pin released");
            check(ColgramInfiniteStorage.isAntiDeletePinned(permDel.getAbsolutePath()), "Permanent pin never pruned");
        } finally {
            ColgramConfig.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testCapEnforcerFixes() throws Exception {
        File tmp = Files.createTempDirectory("cg47_enforcer_").toFile();
        try {
            ColgramStorageIndex.resetForTest();
            ColgramInfiniteStorage.resetForTest();
            ColgramStorageIndex.init(tmp);
            ColgramInfiniteStorage.initPinsForDirectory(new File(tmp, "colgram_vault"));

            // 1. Multi-account shadow preview key parsing
            long[] acc0 = ColgramStorageCapEnforcer.parseShadowPreviewKeyWithAccount("-1001234567890_42.webp");
            long[] acc2 = ColgramStorageCapEnforcer.parseShadowPreviewKeyWithAccount("a2_-1001234567890_99.webp");
            long[] legacyAcc2 = ColgramStorageCapEnforcer.parseShadowPreviewKey("a2_-1001234567890_99.webp");
            check(acc0 != null && acc0[0] == 0L && acc0[1] == -1001234567890L && acc0[2] == 42L,
                    "Account 0 shadow key parse mismatch");
            check(acc2 != null && acc2[0] == 2L && acc2[1] == -1001234567890L && acc2[2] == 99L,
                    "Account 2 a2_ shadow key parse mismatch");
            check(legacyAcc2 != null && legacyAcc2[0] == -1001234567890L && legacyAcc2[1] == 99L,
                    "Legacy 2-element parseShadowPreviewKey must also support a<acc>_ prefix");

            // 2. ACACHE relaxation (7d / 64 MB)
            check(ColgramStorageCapEnforcer.ACACHE_PHASE_A_MAX_BYTES == 64L * MB
                    && ColgramStorageCapEnforcer.ACACHE_PHASE_A_MAX_AGE_MS == 7L * 24L * 3600_000L,
                    "acache cap/TTL must be 64 MB / 7d");

            // 3. 3-slot messages_log rotation
            File logDir = new File(tmp, "logrot");
            byte[] eightMb = new byte[(int) (8L * MB + 1024L)];
            Arrays.fill(eightMb, (byte) 'L');
            for (int i = 0; i < 4; i++) {
                writeBytes(new File(logDir, "messages_log.jsonl"), eightMb, System.currentTimeMillis());
                ColgramStorageCapEnforcer.rotateMessagesLogIfNeeded(logDir);
            }
            check(new File(logDir, "messages_log.1.jsonl.gz").isFile()
                    && new File(logDir, "messages_log.2.jsonl.gz").isFile()
                    && new File(logDir, "messages_log.3.jsonl.gz").isFile(),
                    "messages_log rotation must maintain 3 compressed archive slots (1..3)");

            // 4. Phase A media_history & shadow_previews MUST skip anti-delete pinned files
            File mediaHistory = new File(tmp, "media_history");
            File shadowDir = new File(tmp, "shadow_previews");
            File pinnedHist = writeSized(new File(mediaHistory, "pinned_rev.mp4"), (int) (36L * MB), (byte) 5, System.currentTimeMillis() - 90L * 86_400_000L);
            File oldUnpinnedHist = writeSized(new File(mediaHistory, "old_rev.mp4"), (int) (36L * MB), (byte) 6, System.currentTimeMillis() - 80L * 86_400_000L);
            File pinnedShadow = writeSized(new File(shadowDir, "a1_-1005_7.webp"), (int) (20L * MB), (byte) 7, System.currentTimeMillis() - 90L * 86_400_000L);
            File oldShadow = writeSized(new File(shadowDir, "-1005_8.webp"), (int) (20L * MB), (byte) 8, System.currentTimeMillis() - 80L * 86_400_000L);
            ColgramInfiniteStorage.pinAntiDeleteMedia(pinnedHist.getAbsolutePath(), true);
            ColgramInfiniteStorage.pinAntiDeleteMedia(pinnedShadow.getAbsolutePath(), true);

            long now = System.currentTimeMillis();
            // Run 1: verify Phase A media_history + compactShadowPreviews skip pinned files while pruning unpinned
            ColgramStorageCapEnforcer.enforceCapSync(
                    Collections.singletonList(new File(tmp, "Colgram")),
                    tmp,
                    shadowDir,
                    20L * MB,
                    Collections.emptySet(),
                    null,
                    false,
                    false,
                    true,
                    now);
            check(pinnedHist.exists(), "Phase A media_history must NEVER delete anti-delete pinned file");
            check(!oldUnpinnedHist.exists(), "Phase A media_history still prunes oldest unpinned file over 64 MB");
            check(pinnedShadow.exists(), "compactShadowPreviews must NEVER delete anti-delete pinned preview");
            check(!oldShadow.exists(), "compactShadowPreviews still prunes oldest unpinned preview over hard cap");

            // Run 2: separate clean directory to test Phase C age-weighted LRU (old 9 MB vs fresh 12 MB)
            File lruRoot = new File(tmp, "lru_root");
            File mediaRoot = new File(lruRoot, "Colgram/Video");
            File old9Mb = writeSized(new File(mediaRoot, "old_9mb.mp4"), (int) (9L * MB), (byte) 9, now - 60L * 86_400_000L);
            File fresh12Mb = writeSized(new File(mediaRoot, "recent_12mb.mp4"), (int) (12L * MB), (byte) 10, now - 6L * 60_000L);
            ColgramStorageCapEnforcer.EnforcementReport rep = ColgramStorageCapEnforcer.enforceCapSync(
                    Collections.singletonList(new File(lruRoot, "Colgram")),
                    lruRoot,
                    null,
                    20L * MB,
                    Collections.emptySet(),
                    null,
                    false,
                    false,
                    true,
                    now);
            check(!old9Mb.exists() && fresh12Mb.exists(),
                    "Age-weighted LRU must evict 60d-old 9 MB file BEFORE 6m-old 12 MB clip");
            check(rep.phaseCEvictedBytes >= 9L * MB, "Phase C reclaimed >= 9 MB");

            // Confirm dehydrated metadata preservation via markDehydrated + Phase C
            File metaClip = writeSized(new File(mediaRoot, "meta_clip.mp4"), (int) (8L * MB), (byte) 11, now - 90L * 86_400_000L);
            ColgramStorageIndex.recordEntry(
                    metaClip.getAbsolutePath(), 8L * MB, 8L * MB, metaClip.lastModified(),
                    "sha_meta", ColgramStorageIndex.STATE_COMPRESSED, -100777L, 555, "/sdcard/p.webp");
            ColgramStorageCapEnforcer.enforceCapSync(
                    Collections.singletonList(new File(lruRoot, "Colgram")),
                    lruRoot,
                    null,
                    10L * MB,
                    Collections.emptySet(),
                    null,
                    false,
                    false,
                    true,
                    now + 86_400_000L);
            ColgramStorageIndex.Entry deh = ColgramStorageIndex.getDehydratedEntry(metaClip.getAbsolutePath());
            check(deh != null && deh.dialogId == -100777L && deh.msgId == 555 && "/sdcard/p.webp".equals(deh.previewPath),
                    "Phase C markDehydrated MUST preserve dialogId, msgId, and previewPath");
        } finally {
            ColgramInfiniteStorage.resetForTest();
            ColgramStorageIndex.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testStorageIndexNoFilenameCollisionAndDeterministicLru() throws Exception {
        File tmp = Files.createTempDirectory("cg47_idx_").toFile();
        try {
            ColgramStorageIndex.resetForTest();
            ColgramStorageIndex.init(tmp);

            File a = writeSized(new File(tmp, "dirA/same.jpg"), 1024, (byte) 1, 0L);
            File b = writeSized(new File(tmp, "dirB/same.jpg"), 1024, (byte) 2, 0L);
            ColgramStorageIndex.recordEntry(a, 2048, 1024, "sha_a", ColgramStorageIndex.STATE_COMPRESSED);
            check(ColgramStorageIndex.isManagedModifiedFile(a), "Exact path match must return true");
            check(!ColgramStorageIndex.isManagedModifiedFile(b),
                    "Different path with same filename MUST NOT collide in isManagedModifiedFile");

            // Fill past MAX_INDEX_ENTRIES with STATE_SKIPPED_OPTIMAL -> oldest must evict deterministically;
            // STATE_COMPRESSED & STATE_DEDUP_* are exempt from eviction so already-compressed/deduped media isn't re-processed.
            ColgramStorageIndex.resetForTest();
            ColgramStorageIndex.recordEntry("/v/keep_compressed.jpg", 2000, 900, 500L, "sha_c", ColgramStorageIndex.STATE_COMPRESSED);
            for (int i = 0; i < ColgramStorageIndex.MAX_INDEX_ENTRIES + 5; i++) {
                ColgramStorageIndex.recordEntry("/v/file_" + i + ".jpg", 1000, 500, 1000L + i, "", ColgramStorageIndex.STATE_SKIPPED_OPTIMAL);
            }
            check(ColgramStorageIndex.getIndexEntryCountForTest() == ColgramStorageIndex.MAX_INDEX_ENTRIES,
                    "Index count must stay capped at MAX_INDEX_ENTRIES");
            check(ColgramStorageIndex.getEntry("/v/keep_compressed.jpg") != null,
                    "STATE_COMPRESSED entry must be exempt from eviction");
            check(ColgramStorageIndex.getEntry("/v/file_0.jpg") == null
                    && ColgramStorageIndex.getEntry("/v/file_5.jpg") == null,
                    "Oldest 6 evictable entries must be evicted deterministically");
            check(ColgramStorageIndex.getEntry("/v/file_6.jpg") != null
                    && ColgramStorageIndex.getEntry("/v/file_" + (ColgramStorageIndex.MAX_INDEX_ENTRIES + 4) + ".jpg") != null,
                    "Newer entries must remain in index");
        } finally {
            ColgramStorageIndex.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void testTrafficSaverHelpersAndDedupe() {
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
        check(!ColgramTrafficSaver.isSmartOrUltraSaverActive(null), "OFF mode => false");
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
        check(ColgramTrafficSaver.isSmartOrUltraSaverActive(null), "SMART mode => true");
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
        check(ColgramTrafficSaver.isSmartOrUltraSaverActive(null), "ULTRA mode => true");

        // Read-only check never inflates stats
        ColgramTrafficSaver.resetStats(null);
        check(ColgramTrafficSaver.canBlockStoryPreload(true, 0L, false), "canBlockStoryPreload blocks video story");
        check(ColgramTrafficSaver.getSavedBytesTotal(null) == 0L, "Read-only canBlockStoryPreload must add 0 bytes");

        // recordBlockedOnce counts each unique key exactly once
        ColgramTrafficSaver.recordBlockedOnce(null, "story:12345", 1_800_000L);
        ColgramTrafficSaver.recordBlockedOnce(null, "story:12345", 1_800_000L);
        ColgramTrafficSaver.recordBlockedOnce(null, "story:12345", 1_800_000L);
        check(ColgramTrafficSaver.getSavedBytesTotal(null) == 1_800_000L
                && ColgramTrafficSaver.getBlockedCountTotal(null) == 1L,
                "Repeated poll key must only be counted once in saved bytes");

        ColgramTrafficSaver.recordBlockedOnce(null, "video:99", 2_000_000L);
        check(ColgramTrafficSaver.getSavedBytesTotal(null) == 3_800_000L
                && ColgramTrafficSaver.getBlockedCountTotal(null) == 2L,
                "Distinct key increments saved bytes");
        ColgramTrafficSaver.resetForTest();
    }

    public static void main(String[] args) throws Exception {
        testCloudVaultAckGatedEviction();
        testInfiniteStoragePresetsAndPinBudget();
        testCapEnforcerFixes();
        testStorageIndexNoFilenameCollisionAndDeterministicLru();
        testTrafficSaverHelpersAndDedupe();
        System.out.println("ColgramCg47StorageTrafficTest: PASS");
    }
}
