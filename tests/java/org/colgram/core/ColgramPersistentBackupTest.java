package org.colgram.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java JVM unit tests for ColgramPersistentBackup:
 * - Lossless gzip snapshot encode/decode across prefs, tgnet auth keys, vault DB, and vaulted accounts
 * - AES-256-GCM envelope round-trip for both device-key and user-passphrase modes
 * - Tamper detection on header/flags/salt/ciphertext and wrong-passphrase rejection
 * - Path traversal rejection on snapshot relative paths
 */
public final class ColgramPersistentBackupTest {

    public static void main(String[] args) throws Exception {
        testSnapshotAndEnvelopeRoundTrip();
        testPassphraseProtectionAndWrongPasswordRejected();
        testEnvelopeTamperRejected();
        testPathTraversalWhitelistRejected();
        testAutoBackupDirtyFingerprintSkip();
        testScheduleAutoBackupNeverBlocksOnBackupLock();
        testVaultDbFastGzipCacheSkipsUnchangedAndInvalidates();
        testChunkedByteCollectorMultiSlabAndOverflow();
        testDeferredBackupReschedulesAndRespectsPrefsChanges();
        System.out.println("ColgramPersistentBackupTest PASSED");
    }

    private static void testAutoBackupDirtyFingerprintSkip() throws Exception {
        File tmpRoot = Files.createTempDirectory("cg_backup_fp_test_").toFile();
        try {
            File prefsDir = new File(tmpRoot, "shared_prefs");
            File filesDir = new File(tmpRoot, "files");
            File dbFile = new File(tmpRoot, "databases/colgram_vault.db");
            File walFile = new File(tmpRoot, "databases/colgram_vault.db-wal");
            prefsDir.mkdirs();
            filesDir.mkdirs();
            dbFile.getParentFile().mkdirs();

            File secPrefs = new File(prefsDir, "colgram_secure_config.xml");
            try (FileOutputStream fos = new FileOutputStream(secPrefs)) {
                fos.write("<map><boolean name=\"a\" value=\"true\"/></map>".getBytes(StandardCharsets.UTF_8));
            }
            File tgnet = new File(filesDir, "tgnet.dat");
            try (FileOutputStream fos = new FileOutputStream(tgnet)) {
                fos.write(new byte[]{1, 2, 3, 4});
            }
            try (FileOutputStream fos = new FileOutputStream(dbFile)) {
                fos.write(new byte[]{5, 6, 7, 8});
            }
            File backupFile = new File(tmpRoot, "colgram_full_vault.cgb");

            String fp1 = ColgramPersistentBackup.computeMetadataFingerprint(prefsDir, filesDir, dbFile);
            assertTrue(fp1 != null && !fp1.isEmpty(), "fingerprint must be non-empty");
            assertTrue(!ColgramPersistentBackup.shouldSkipAutoBackup(fp1, fp1, backupFile),
                    "missing backup file must not skip auto-backup");

            try (FileOutputStream fos = new FileOutputStream(backupFile)) {
                fos.write(new byte[ColgramBackupCodec.HEADER_LEN + 16]);
            }
            assertTrue(ColgramPersistentBackup.shouldSkipAutoBackup(fp1, fp1, backupFile),
                    "unchanged fingerprint with existing backup file must skip redundant GZIP+AES write");

            // Mutate WAL journal -> fingerprint must change so auto-backup runs
            try (FileOutputStream fos = new FileOutputStream(walFile)) {
                fos.write(new byte[]{9, 10, 11, 12, 13});
            }
            String fp2 = ColgramPersistentBackup.computeMetadataFingerprint(prefsDir, filesDir, dbFile);
            assertTrue(!fp1.equals(fp2), "WAL mutation must dirty fingerprint");
            assertTrue(!ColgramPersistentBackup.shouldSkipAutoBackup(fp1, fp2, backupFile),
                    "dirty fingerprint must trigger auto-backup");
        } finally {
            deleteRec(tmpRoot);
        }
    }

    private static void testScheduleAutoBackupNeverBlocksOnBackupLock() throws Exception {
        Field lockField = ColgramPersistentBackup.class.getDeclaredField("BACKUP_LOCK");
        lockField.setAccessible(true);
        Object backupLock = lockField.get(null);

        CountDownLatch lockAcquired = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (backupLock) {
                lockAcquired.countDown();
                try {
                    releaseLock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
            }
        }, "test-backup-lock-holder");
        holder.setDaemon(true);
        holder.start();
        assertTrue(lockAcquired.await(2, TimeUnit.SECONDS), "lock holder must acquire BACKUP_LOCK");

        ScheduledFuture<?> f1 = null;
        ScheduledFuture<?> f2 = null;
        ScheduledFuture<?> f3 = null;
        try {
            ColgramPersistentBackup.scheduleAutoBackup(null);

            long t0 = System.nanoTime();
            CountDownLatch taskRan = new CountDownLatch(1);
            f1 = ColgramPersistentBackup.scheduleAutoBackupTask(taskRan::countDown, 30L);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(f1 != null, "scheduled future must not be null");
            assertTrue(elapsedMs < 200L,
                    "scheduleAutoBackupTask must return immediately while BACKUP_LOCK is held, took " + elapsedMs + "ms");
            assertTrue(taskRan.await(2, TimeUnit.SECONDS),
                    "scheduled task must run without waiting on BACKUP_LOCK");

            // Coalesce check during min-interval cooldown window
            long now = 1_000_000_000L;
            assertTrue(ColgramPersistentBackup.computeAutoBackupDelayMs(now, 0L) == 20_000L,
                    "first auto-backup must use debounce delay");
            assertTrue(ColgramPersistentBackup.computeAutoBackupDelayMs(now, now - 60_000L) == 14L * 60_000L,
                    "cooldown auto-backup must wait remaining min interval");
            assertTrue(ColgramPersistentBackup.computeAutoBackupDelayMs(now, now - 16L * 60_000L) == 20_000L,
                    "expired cooldown must use debounce delay");
            assertTrue(ColgramPersistentBackup.computeAutoBackupDelayMs(now, now + 60_000L) == 20_000L,
                    "backward clock jump must fall back to debounce delay");

            f2 = ColgramPersistentBackup.scheduleAutoBackupTask(() -> {}, 60_000L);
            f3 = ColgramPersistentBackup.scheduleAutoBackupTask(() -> {}, 60_000L);
            assertTrue(f2 == f3, "rapid cooldown triggers must coalesce onto existing ScheduledFuture");
        } finally {
            if (f1 != null) f1.cancel(false);
            if (f2 != null) f2.cancel(false);
            if (f3 != null) f3.cancel(false);
            releaseLock.countDown();
            holder.join(2000L);
        }
    }

    private static void testVaultDbFastGzipCacheSkipsUnchangedAndInvalidates() throws Exception {
        File tmpRoot = Files.createTempDirectory("cg_backup_dbcache_test_").toFile();
        ColgramPersistentBackup.clearVaultDbGzCacheForTest();
        try {
            File dbFile = new File(tmpRoot, "colgram_vault.db");
            long targetBytes = 33L * 1024L * 1024L;
            byte[] page = new byte[65536];
            for (int i = 0; i < page.length; i++) {
                page[i] = (byte) ((i % 64) + 32);
            }
            try (FileOutputStream fos = new FileOutputStream(dbFile)) {
                long written = 0L;
                while (written < targetBytes) {
                    int n = (int) Math.min(page.length, targetBytes - written);
                    fos.write(page, 0, n);
                    written += n;
                }
            }

            Map<String, byte[]> e1 = new LinkedHashMap<>();
            ColgramPersistentBackup.collectVaultDbEntries(dbFile, e1);
            assertTrue(ColgramPersistentBackup.getVaultDbGzipCountForTest() == 1,
                    "first >32MB DB backup must gzip once");
            byte[] gz1 = e1.get("databases/colgram_vault.db.gz");
            assertTrue(gz1 != null && gz1.length > 0, "first backup must emit colgram_vault.db.gz");

            // Unchanged DB -> cache hit, ZERO re-gzip!
            Map<String, byte[]> e2 = new LinkedHashMap<>();
            ColgramPersistentBackup.collectVaultDbEntries(dbFile, e2);
            assertTrue(ColgramPersistentBackup.getVaultDbGzipCountForTest() == 1,
                    "unchanged >32MB DB must reuse cached gzip bytes without re-compressing");
            assertTrue(Arrays.equals(gz1, e2.get("databases/colgram_vault.db.gz")),
                    "cached gzip bytes must match exactly");

            // Same-length mid-file mutation (catches coarse mtime granularity!) -> must invalidate and re-gzip
            long midOffset = (targetBytes - 4096L) / 2L;
            try (RandomAccessFile raf = new RandomAccessFile(dbFile, "rw")) {
                raf.seek(midOffset);
                raf.write(new byte[]{'Z', 'X', '9', '8', '7', '6', '5', '4'});
            }
            Map<String, byte[]> e3 = new LinkedHashMap<>();
            ColgramPersistentBackup.collectVaultDbEntries(dbFile, e3);
            assertTrue(ColgramPersistentBackup.getVaultDbGzipCountForTest() == 2,
                    "mutated >32MB DB must invalidate cache and re-compress");

            File restoreDir = new File(tmpRoot, "restored");
            assertTrue(ColgramPersistentBackup.restoreVaultDbEntries(e3, restoreDir),
                    "restored mutated DB must succeed");
            File restoredDb = new File(restoreDir, "colgram_vault.db");
            assertTrue(restoredDb.length() == targetBytes, "restored DB length mismatch");
            byte[] check = new byte[8];
            try (RandomAccessFile raf = new RandomAccessFile(restoredDb, "r")) {
                raf.seek(midOffset);
                raf.readFully(check);
            }
            assertTrue(Arrays.equals(check, new byte[]{'Z', 'X', '9', '8', '7', '6', '5', '4'}),
                    "restored DB must contain exact mutated bytes");
        } finally {
            ColgramPersistentBackup.clearVaultDbGzCacheForTest();
            deleteRec(tmpRoot);
        }
    }

    private static void testChunkedByteCollectorMultiSlabAndOverflow() {
        ColgramPersistentBackup.ChunkedByteCollector c = new ColgramPersistentBackup.ChunkedByteCollector(10, 25);
        byte[] part1 = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
        byte[] part2 = new byte[]{12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22};
        c.write(part1, 0, part1.length);
        c.write(23);
        c.write(part2, 0, part2.length);
        // 12 + 1 + 11 = 24 bytes across 3 slabs of 10 bytes.
        assertTrue(c.size() == 24, "collector size must be 24, got " + c.size());
        byte[] exact = c.toExactByteArray();
        assertTrue(exact.length == 24 && exact[0] == 0 && exact[11] == 11 && exact[12] == 23 && exact[23] == 22,
                "collector multi-slab exact bytes mismatch");
        byte[] slice = new byte[7];
        c.copyRange(8, 7, slice);
        assertTrue(Arrays.equals(slice, new byte[]{8, 9, 10, 11, 23, 12, 13}),
                "collector cross-slab copyRange mismatch");
        boolean threwOverflow = false;
        try {
            c.write(new byte[]{1, 2}, 0, 2);
        } catch (IllegalStateException expected) {
            threwOverflow = true;
        }
        assertTrue(threwOverflow, "collector must reject writes past maxBytes");
    }

    private static void testDeferredBackupReschedulesAndRespectsPrefsChanges() throws Exception {
        // (1) Deferred power/thermal result must NOT bump lastAutoBackupAtMs and MUST schedule a retry future.
        Field lastField = ColgramPersistentBackup.class.getDeclaredField("lastAutoBackupAtMs");
        lastField.setAccessible(true);
        long prevLast = lastField.getLong(null);
        ScheduledFuture<?> retryFuture = null;
        try {
            lastField.setLong(null, 0L);
            ColgramPersistentBackup.BackupResult deferred = new ColgramPersistentBackup.BackupResult(
                    false, 0, 0, "/tmp/x.cgb", "deferred_power_thermal");
            assertTrue(ColgramPersistentBackup.nextAutoBackupRetryDelayMs(deferred) == 10L * 60_000L,
                    "deferred power/thermal backup must schedule 10-minute retry");
            retryFuture = ColgramPersistentBackup.handleScheduledBackupOutcome(deferred, () -> {});
            assertTrue(retryFuture != null && !retryFuture.isDone() && !retryFuture.isCancelled(),
                    "deferred backup must schedule a live retry ScheduledFuture");
            long delayMs = retryFuture.getDelay(TimeUnit.MILLISECONDS);
            assertTrue(delayMs > 9L * 60_000L && delayMs <= 10L * 60_000L,
                    "retry delay must be ~10m, got " + delayMs + "ms");
            assertTrue(lastField.getLong(null) == 0L,
                    "deferred backup must not bump lastAutoBackupAtMs");

            // Non-deferred failure must NOT spin-retry.
            ColgramPersistentBackup.BackupResult failed = new ColgramPersistentBackup.BackupResult(
                    false, 0, 0, "", "io error");
            assertTrue(ColgramPersistentBackup.handleScheduledBackupOutcome(failed, () -> {}) == null,
                    "ordinary failure must not auto-retry");

            // (2) Power/thermal defer must NEVER skip when prefs/accounts changed or no backup exists yet.
            assertTrue(!ColgramPersistentBackup.shouldDeferAutoBackup(false, false, true, "p1", "p1"),
                    "missing backup must never be deferred");
            assertTrue(!ColgramPersistentBackup.shouldDeferAutoBackup(true, true, false, "p1", "p1"),
                    "interactive cool device must never defer");
            assertTrue(!ColgramPersistentBackup.shouldDeferAutoBackup(true, false, true, "p1", "p2"),
                    "prefs/account change must bypass screen-off/thermal defer");
            assertTrue(!ColgramPersistentBackup.shouldDeferAutoBackup(true, false, false, "", "p1"),
                    "unknown previous prefs fingerprint must not defer");
            assertTrue(ColgramPersistentBackup.shouldDeferAutoBackup(true, false, false, "p1", "p1"),
                    "unchanged prefs while screen off may defer vault-DB/manifest backup");
            assertTrue(ColgramPersistentBackup.shouldDeferAutoBackup(true, true, true, "p1", "p1"),
                    "unchanged prefs while thermal throttled may defer vault-DB/manifest backup");
        } finally {
            if (retryFuture != null) retryFuture.cancel(false);
            lastField.setLong(null, prevLast);
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) {
            for (File c : ch) deleteRec(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void testSnapshotAndEnvelopeRoundTrip() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("shared_prefs/userconfing.xml", "<map><string name=\"user\">TEST_USER</string></map>".getBytes(StandardCharsets.UTF_8));
        files.put("shared_prefs/colgram_secure_config.xml", "<map><boolean name=\"pm_mute\" value=\"true\"/></map>".getBytes(StandardCharsets.UTF_8));
        files.put("files/tgnet.dat", new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
        files.put("files/account1/tgnet.dat", new byte[]{11, 22, 33, 44, 55});
        files.put("databases/colgram_vault.db", "SQLite format 3\0mock".getBytes(StandardCharsets.US_ASCII));
        files.put("vault_raw/uid_777.bin", new byte[]{0x7f, 0x01, 0x02, 0x03});

        byte[] snap = ColgramBackupCodec.encodeSnapshot(files, 1795599999000L);
        char[] devKey = "Xiaomi|Xiaomi|mondrian|23013PC75G|qcom|kalama|mondrian|colgram_persistent_vault_v1".toCharArray();
        byte[] env = ColgramBackupCodec.encryptEnvelope(snap, devKey, false);

        assertTrue(!ColgramBackupCodec.isPassphraseProtected(env),
                "device-key backup must not report passphrase-protected");

        byte[] decrypted = ColgramBackupCodec.decryptEnvelope(env, devKey);
        Map<String, byte[]> restored = ColgramBackupCodec.decodeSnapshot(decrypted);
        assertTrue(restored.size() == files.size(),
                "restored entry count mismatch: " + restored.size() + " vs " + files.size());
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            assertTrue(Arrays.equals(e.getValue(), restored.get(e.getKey())),
                    "payload mismatch for " + e.getKey());
        }
    }

    private static void testPassphraseProtectionAndWrongPasswordRejected() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("shared_prefs/userconfing.xml", "<map><string name=\"user\">SECRET</string></map>".getBytes(StandardCharsets.UTF_8));
        byte[] snap = ColgramBackupCodec.encodeSnapshot(files, 1795599999000L);
        byte[] env = ColgramBackupCodec.encryptEnvelope(snap, "CorrectHorseBattery".toCharArray(), true);

        assertTrue(ColgramBackupCodec.isPassphraseProtected(env),
                "passphrase backup must report isPassphraseProtected=true");

        boolean rejected = false;
        try {
            ColgramBackupCodec.decryptEnvelope(env, "WrongPassword".toCharArray());
        } catch (GeneralSecurityException expected) {
            rejected = true;
        }
        assertTrue(rejected, "wrong passphrase must throw GeneralSecurityException");

        byte[] ok = ColgramBackupCodec.decryptEnvelope(env, "CorrectHorseBattery".toCharArray());
        Map<String, byte[]> decoded = ColgramBackupCodec.decodeSnapshot(ok);
        assertTrue(decoded.containsKey("shared_prefs/userconfing.xml"), "valid passphrase must decrypt snapshot");
    }

    private static void testEnvelopeTamperRejected() throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("files/tgnet.dat", new byte[]{9, 8, 7, 6, 5});
        byte[] snap = ColgramBackupCodec.encodeSnapshot(files, 1795599999000L);
        char[] key = "test-device-key".toCharArray();
        byte[] env = ColgramBackupCodec.encryptEnvelope(snap, key, false);

        // Flip flag byte (authenticated via AAD) -> must reject!
        byte[] tamperedFlag = Arrays.copyOf(env, env.length);
        tamperedFlag[4] ^= 0x01;
        boolean flagRejected = false;
        try {
            ColgramBackupCodec.decryptEnvelope(tamperedFlag, key);
        } catch (GeneralSecurityException expected) {
            flagRejected = true;
        }
        assertTrue(flagRejected, "flag bit flip must be rejected by GCM AAD");

        // Flip last ciphertext/tag byte -> must reject!
        byte[] tamperedTag = Arrays.copyOf(env, env.length);
        tamperedTag[tamperedTag.length - 1] ^= 0x55;
        boolean tagRejected = false;
        try {
            ColgramBackupCodec.decryptEnvelope(tamperedTag, key);
        } catch (GeneralSecurityException expected) {
            tagRejected = true;
        }
        assertTrue(tagRejected, "ciphertext/tag bit flip must be rejected");
    }

    private static void testPathTraversalWhitelistRejected() {
        assertTrue(ColgramBackupCodec.isAllowedRelativePath("shared_prefs/userconfing.xml"), "valid pref path");
        assertTrue(ColgramBackupCodec.isAllowedRelativePath("files/account1/tgnet.dat"), "valid account dat path");
        assertTrue(ColgramBackupCodec.isAllowedRelativePath("databases/colgram_vault.db"), "valid db path");
        assertTrue(ColgramBackupCodec.isAllowedRelativePath("vault_raw/uid_1.bin"), "valid vault path");

        assertTrue(!ColgramBackupCodec.isAllowedRelativePath("../shared_prefs/userconfing.xml"), "reject ..");
        assertTrue(!ColgramBackupCodec.isAllowedRelativePath("files/../../etc/passwd"), "reject nested ..");
        assertTrue(!ColgramBackupCodec.isAllowedRelativePath("/data/data/evil"), "reject leading /");
        assertTrue(!ColgramBackupCodec.isAllowedRelativePath("files\\tgnet.dat"), "reject backslash");
        assertTrue(!ColgramBackupCodec.isAllowedRelativePath("lib/libevil.so"), "reject non-whitelisted dir");
        assertTrue(!ColgramBackupCodec.isAllowedRelativePath(""), "reject empty");
    }

    private static void assertTrue(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }
}
