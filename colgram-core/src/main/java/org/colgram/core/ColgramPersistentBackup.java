package org.colgram.core;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.SequenceInputStream;
import java.lang.ref.SoftReference;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Vector;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * ColgramPersistentBackup — AES-256-GCM Encrypted Account & Data Persistence.
 *
 * Preserves all active native accounts (slots 0..4), encrypted vaulted accounts, bot tokens,
 * Colgram settings (Colemailer / PM Mute / Proxy / Defender), and Anti-Delete/Edit vault DB
 * across app updates, flavor switches, and full uninstall + reinstall using documented Android
 * APIs (MediaStore Documents/ColgramBackup + SAF ACTION_OPEN_DOCUMENT + BackupAgent).
 *
 * Pure-Java binary snapshot codec & AES-256-GCM envelope methods are intentionally free of
 * Android framework dependencies so they run directly in host JVM unit tests.
 */
public final class ColgramPersistentBackup {

    private static final String TAG = "ColgramPersistentBackup";

    public static final int REQ_RESTORE_PERSISTENT_BACKUP = 9473;
    public static final int REQ_EXPORT_PERSISTENT_BACKUP = 9474;

    public static final String BACKUP_SUBDIR = "ColgramBackup";
    public static final String BACKUP_FILENAME = "colgram_full_vault.cgb";

    private static final int HEADER_LEN = ColgramBackupCodec.HEADER_LEN;
    private static final int MAX_ENTRY_BYTES = ColgramBackupCodec.MAX_ENTRY_BYTES;
    private static final int MAX_TOTAL_BYTES = ColgramBackupCodec.MAX_TOTAL_BYTES;
    public static final int MAX_VAULT_DB_BYTES = 128 * 1024 * 1024;
    private static final int VAULT_DB_CHUNK_BYTES = 4 * 1024 * 1024;
    private static final String VAULT_DB_ENTRY = "databases/colgram_vault.db";
    private static final String VAULT_DB_GZ_ENTRY = "databases/colgram_vault.db.gz";
    private static final String VAULT_DB_GZ_PART_PREFIX = "databases/colgram_vault.db.gz.part";
    private static final String PRIVATE_VAULT_DB_BACKUP_FILENAME = "colgram_vault_db.cgb";
    private static final int MAX_ACCOUNT_SLOTS = 5;

    private static final String[] SNAPSHOT_VAULT_MANIFEST_REL_PATHS = {
            "colgram_vault/colgram_antidelete_pins_v1.tsv.gz",
            "colgram_vault/colgram_cloud_vault_v1.tsv.gz",
            "colgram_vault/colgram_cloud_vault_pending_v1.tsv.gz",
            "colgram_storage_index_v1.tsv.gz",
            "colgram_vault/colgram_storage_index_v1.tsv.gz"
    };

    private static final long AUTO_BACKUP_DEBOUNCE_MS = 20_000L;
    private static final long AUTO_BACKUP_MAX_WAIT_MS = 60_000L;
    private static final long AUTO_BACKUP_MIN_INTERVAL_MS = 15L * 60L * 1000L;
    private static final long AUTO_BACKUP_VAULT_MIN_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    private static final long AUTO_BACKUP_DEFER_RETRY_MS = 10L * 60L * 1000L;
    private static final int VAULT_BACKUP_MAX_TEMP_TENTHS_C = 360;
    private static final int VAULT_BACKUP_MIN_BATTERY_PERCENT = 25;
    private static final String ERROR_DEFERRED_POWER_THERMAL = "deferred_power_thermal";
    private static final int MAX_CACHED_VAULT_DB_GZ_BYTES = 512 * 1024;
    private static final int VAULT_DB_GZIP_BUFFER_BYTES = 65536;
    private static final int VAULT_DB_SLAB_BYTES = 64 * 1024;
    private static final int VAULT_DB_SAMPLE_BYTES = 4096;

    // Independent locks — NEVER nest SCHEDULE_LOCK and BACKUP_LOCK.
    // SCHEDULE_LOCK guards only pendingAutoBackup/pendingAutoBackupDueMs for nanoseconds.
    private static final Object SCHEDULE_LOCK = new Object();
    private static final Object BACKUP_LOCK = new Object();
    private static final ScheduledExecutorService EXECUTOR = createIdleExpiringBackupExecutor();

    private static ScheduledExecutorService createIdleExpiringBackupExecutor() {
        java.util.concurrent.ScheduledThreadPoolExecutor exec =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-persistent-backup");
                    t.setDaemon(true);
                    return t;
                });
        exec.setKeepAliveTime(30, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static final class CachedVaultDbGz {
        final String fingerprint;
        final byte[] compressedBytes;

        CachedVaultDbGz(String fingerprint, byte[] compressedBytes) {
            this.fingerprint = fingerprint;
            this.compressedBytes = compressedBytes;
        }
    }

    private static ScheduledFuture<?> pendingAutoBackup = null;
    private static long pendingAutoBackupDueMs = 0L;
    private static long pendingAutoBackupFirstRequestedMs = 0L;
    private static volatile long lastAutoBackupAtMs = 0L;
    private static volatile long lastAutoBackupVaultAtMs = 0L;
    private static volatile String lastAutoBackupFingerprint = "";
    private static volatile String lastAutoBackupPrefsFingerprint = "";
    private static volatile String lastAutoBackupVaultDbFingerprint = "";
    private static volatile boolean persistedAutoBackupMetaLoaded = false;
    private static volatile SoftReference<CachedVaultDbGz> cachedVaultDbGzRef = null;
    private static final AtomicInteger VAULT_DB_GZIP_COUNT = new AtomicInteger(0);
    private static final AtomicInteger consecutiveDeferredAutoBackups = new AtomicInteger(0);
    private static volatile boolean startupRestoreAttempted = false;

    private static final String[] SNAPSHOT_PREF_FILES = {
            "userconfing.xml",
            "userconfig1.xml", "userconfig2.xml", "userconfig3.xml", "userconfig4.xml",
            "colgram_secure_config.xml",
            "colgram_design_studio.xml",
            "colgram_prefs.xml",
            "colgram_premium_config.xml",
            "colgram_notification_prefs.xml",
            "colgram_shield_config.xml",
            "colgram_ai_prefs.xml",
            "colgram_plugins_prefs.xml",
            "colgram_post_buttons_prefs.xml",
            "colgram_tempmail.xml",
            "colgram_folder_meta.xml",
            "colgram_subscription.xml",
            "mainconfig.xml",
            "colgram_proxies.xml",
            "colgram_account_vault.xml",
            "colgram_local_profile.xml",
            "colgram_warp_masque.xml",
            "colgram_traffic_saver.xml",
            "colgram_cloud_vault.xml",
            "colgram_bot_tokens_global.xml",
            "colgram_bot_account_0.xml", "colgram_bot_account_1.xml",
            "colgram_bot_account_2.xml", "colgram_bot_account_3.xml",
            "colgram_bot_account_4.xml"
    };

    private ColgramPersistentBackup() {}

    public static final class BackupResult {
        public final boolean success;
        public final int fileCount;
        public final int accountCount;
        public final String location;
        public final String error;

        public BackupResult(boolean success, int fileCount, int accountCount, String location, String error) {
            this.success = success;
            this.fileCount = fileCount;
            this.accountCount = accountCount;
            this.location = location != null ? location : "";
            this.error = error != null ? error : "";
        }
    }

    public static final class RestoreResult {
        public final boolean success;
        public final int restoredFiles;
        public final int restoredVaultAccounts;
        public final String error;

        public RestoreResult(boolean success, int restoredFiles, int restoredVaultAccounts, String error) {
            this.success = success;
            this.restoredFiles = restoredFiles;
            this.restoredVaultAccounts = restoredVaultAccounts;
            this.error = error != null ? error : "";
        }
    }

    // =========================================================================================
    // Delegated Pure-Java Snapshot Codec & AES-256-GCM Envelope
    // =========================================================================================

    static boolean isAllowedRelativePath(String path) {
        return ColgramBackupCodec.isAllowedRelativePath(path);
    }

    public static byte[] encodeSnapshot(Map<String, byte[]> entries, long createdAtMs) throws Exception {
        return ColgramBackupCodec.encodeSnapshot(entries, createdAtMs);
    }

    public static Map<String, byte[]> decodeSnapshot(byte[] gzipped) throws Exception {
        return ColgramBackupCodec.decodeSnapshot(gzipped);
    }

    public static boolean isPassphraseProtected(byte[] envelope) {
        return ColgramBackupCodec.isPassphraseProtected(envelope);
    }

    public static byte[] encryptEnvelope(byte[] snapshotPlain, char[] keyMaterial, boolean userPassphrase)
            throws GeneralSecurityException {
        return ColgramBackupCodec.encryptEnvelope(snapshotPlain, keyMaterial, userPassphrase);
    }

    public static byte[] decryptEnvelope(byte[] envelope, char[] keyMaterial)
            throws GeneralSecurityException {
        return ColgramBackupCodec.decryptEnvelope(envelope, keyMaterial);
    }

    private static final String PREFS_LOCAL_BACKUP = "colgram_local_backup_meta";
    private static final String KEY_LOCAL_WRAPPED = "local_wrapped_key_b64";
    private static final String KEY_LOCAL_IV = "local_wrapped_iv_b64";
    private static final String KEY_LAST_AUTO_FP = "last_auto_backup_fp";
    private static final String KEY_LAST_AUTO_PREFS_FP = "last_auto_backup_prefs_fp";
    private static final String KEY_LAST_AUTO_AT_MS = "last_auto_backup_at_ms";
    private static final String KEY_LAST_AUTO_VAULT_AT_MS = "last_auto_backup_vault_at_ms";
    private static final String KEY_LAST_AUTO_VAULT_FP = "last_auto_backup_vault_fp";
    private static final String KEYSTORE_LOCAL_ALIAS = "colgram_persistent_backup_v1";
    private static final String PRIVATE_BACKUP_DIR = "colgram_private_backup";

    /**
     * Generates a random 256-bit local key wrapped inside AndroidKeyStore for app-private
     * automatic snapshots. Never derives encryption keys from public Build.* fields.
     */
    private static byte[] getOrCreateLocalKeystoreSecret(Context context, boolean createIfMissing) {
        if (context == null || Build.VERSION.SDK_INT < 23) {
            return null;
        }
        try {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            javax.crypto.SecretKey ksKey = null;
            if (ks.containsAlias(KEYSTORE_LOCAL_ALIAS)) {
                java.security.KeyStore.Entry entry = ks.getEntry(KEYSTORE_LOCAL_ALIAS, null);
                if (entry instanceof java.security.KeyStore.SecretKeyEntry) {
                    ksKey = ((java.security.KeyStore.SecretKeyEntry) entry).getSecretKey();
                }
            } else if (createIfMissing) {
                javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore");
                kg.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                        KEYSTORE_LOCAL_ALIAS,
                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                                | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build());
                ksKey = kg.generateKey();
            }
            if (ksKey == null) {
                return null;
            }
            android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS_LOCAL_BACKUP, Context.MODE_PRIVATE);
            String wrappedB64 = prefs.getString(KEY_LOCAL_WRAPPED, null);
            String ivB64 = prefs.getString(KEY_LOCAL_IV, null);
            if (wrappedB64 != null && ivB64 != null) {
                try {
                    byte[] iv = android.util.Base64.decode(ivB64, android.util.Base64.NO_WRAP);
                    byte[] wrapped = android.util.Base64.decode(wrappedB64, android.util.Base64.NO_WRAP);
                    javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(javax.crypto.Cipher.DECRYPT_MODE, ksKey, new javax.crypto.spec.GCMParameterSpec(128, iv));
                    return c.doFinal(wrapped);
                } catch (javax.crypto.BadPaddingException
                        | java.security.InvalidKeyException | IllegalArgumentException staleErr) {
                    Log.w(TAG, "Stale local backup keystore wrapper detected: " + staleErr.getMessage());
                    if (!createIfMissing) {
                        return null;
                    }
                    prefs.edit().remove(KEY_LOCAL_WRAPPED).remove(KEY_LOCAL_IV).apply();
                    // If the KeyStore key itself was invalidated, recreate the alias cleanly.
                    try {
                        ks.deleteEntry(KEYSTORE_LOCAL_ALIAS);
                        javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore");
                        kg.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                                KEYSTORE_LOCAL_ALIAS,
                                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                                        | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                                .setKeySize(256)
                                .build());
                        ksKey = kg.generateKey();
                    } catch (Throwable ignored) {}
                }
            }
            if (!createIfMissing) {
                return null;
            }
            byte[] secret = new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, ksKey);
            byte[] wrapped = c.doFinal(secret);
            prefs.edit()
                    .putString(KEY_LOCAL_WRAPPED, android.util.Base64.encodeToString(wrapped, android.util.Base64.NO_WRAP))
                    .putString(KEY_LOCAL_IV, android.util.Base64.encodeToString(c.getIV(), android.util.Base64.NO_WRAP))
                    .apply();
            return secret;
        } catch (Throwable t) {
            Log.w(TAG, "Keystore local backup key unavailable: " + t.getMessage());
            return null;
        }
    }

    private static char[] bytesToHexChars(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return hex;
    }

    /**
     * Never blocks ApplicationLoader.onCreate() UI thread or trusts un-passphrased files on shared storage.
     * On first launch when no local account exists, dispatches an app-private Keystore-protected check off UI thread.
     */
    public static boolean restoreIfFreshInstallSync(Context context) {
        if (context == null || startupRestoreAttempted) return false;
        startupRestoreAttempted = true;
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            // Confirm fresh install via two cheap File.exists() checks; never block normal boots.
            android.content.pm.ApplicationInfo ai = app.getApplicationInfo();
            File spDir = (ai != null && ai.dataDir != null) ? new File(ai.dataDir, "shared_prefs") : null;
            boolean freshInstall = spDir != null
                    && !new File(spDir, "colgram_secure_config.xml").exists()
                    && !new File(spDir, "userconfing.xml").exists();
            if (freshInstall) {
                try {
                    java.util.concurrent.Future<Boolean> f = EXECUTOR.submit(() -> restorePrivateBackupIfFreshInstall(app));
                    return f.get(3_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    return false;
                }
            }
            EXECUTOR.execute(() -> restorePrivateBackupIfFreshInstall(app));
            return false;
        }
        return restorePrivateBackupIfFreshInstall(app);
    }

    private static boolean restorePrivateBackupIfFreshInstall(Context app) {
        try {
            if (hasAnyLocalAccount(app)) {
                return false;
            }
            File privDir = new File(app.getFilesDir(), PRIVATE_BACKUP_DIR);
            File privFile = new File(privDir, BACKUP_FILENAME);
            File vaultPrivFile = new File(privDir, PRIVATE_VAULT_DB_BACKUP_FILENAME);
            boolean hasMain = privFile.isFile() && privFile.canRead() && privFile.length() > HEADER_LEN;
            boolean hasVault = vaultPrivFile.isFile() && vaultPrivFile.canRead()
                    && vaultPrivFile.length() > ColgramBackupCodec.STREAM_HEADER_LEN;
            if (!hasMain && !hasVault) {
                return false;
            }
            byte[] secret = getOrCreateLocalKeystoreSecret(app, false);
            if (secret == null || secret.length == 0) {
                return false;
            }
            char[] keyChars = bytesToHexChars(secret);
            try {
                boolean anyRestored = false;
                int restoredFiles = 0;
                int restoredVaultAccounts = 0;
                if (hasMain) {
                    byte[] blob = readFileBytes(privFile);
                    RestoreResult res = restoreFromBytesInternal(app, blob, keyChars, true);
                    if (res.success) {
                        anyRestored = true;
                        restoredFiles += res.restoredFiles;
                        restoredVaultAccounts += res.restoredVaultAccounts;
                    }
                }
                if (hasVault) {
                    File dbDir = new File(app.getApplicationInfo().dataDir, "databases");
                    synchronized (BACKUP_LOCK) {
                        if (restorePrivateVaultDbFromStreamFile(vaultPrivFile, dbDir, keyChars)) {
                            anyRestored = true;
                            restoredFiles++;
                        }
                    }
                }
                if (anyRestored) {
                    Log.i(TAG, "AUTO_RESTORE_PRIVATE_OK files=" + restoredFiles
                            + " vaultAccounts=" + restoredVaultAccounts);
                    return true;
                }
            } finally {
                Arrays.fill(secret, (byte) 0);
                Arrays.fill(keyChars, '\0');
            }
        } catch (Throwable t) {
            Log.w(TAG, "restorePrivateBackupIfFreshInstall skipped: " + t.getMessage());
        }
        return false;
    }

    static long computeAutoBackupDelayMs(long nowMs, long lastBackupAtMs) {
        long elapsed = nowMs - lastBackupAtMs;
        return (lastBackupAtMs > 0L && elapsed >= 0L && elapsed < AUTO_BACKUP_MIN_INTERVAL_MS)
                ? Math.max(AUTO_BACKUP_DEBOUNCE_MS, AUTO_BACKUP_MIN_INTERVAL_MS - elapsed)
                : AUTO_BACKUP_DEBOUNCE_MS;
    }

    /**
     * Schedules {@code backupTask} strictly under {@link #SCHEDULE_LOCK} (nanoseconds only).
     * Never acquires {@link #BACKUP_LOCK} or performs disk, Keystore, or compression work on caller thread.
     */
    static ScheduledFuture<?> scheduleAutoBackupTask(Runnable backupTask, long delayMs) {
        if (backupTask == null) return null;
        long safeDelay = Math.max(0L, delayMs);
        long nowMs = System.currentTimeMillis();
        long dueMs = nowMs + safeDelay;
        synchronized (SCHEDULE_LOCK) {
            boolean hasLivePending = pendingAutoBackup != null
                    && !pendingAutoBackup.isDone()
                    && !pendingAutoBackup.isCancelled();
            if (hasLivePending) {
                boolean cooldownCoalesce = safeDelay > AUTO_BACKUP_DEBOUNCE_MS
                        && pendingAutoBackupDueMs > nowMs
                        && pendingAutoBackupDueMs <= dueMs + 1_000L;
                boolean maxWaitReached = safeDelay <= AUTO_BACKUP_DEBOUNCE_MS
                        && pendingAutoBackupFirstRequestedMs > 0L
                        && nowMs - pendingAutoBackupFirstRequestedMs >= AUTO_BACKUP_MAX_WAIT_MS
                        && pendingAutoBackupDueMs > nowMs
                        && pendingAutoBackupDueMs <= dueMs + 1_000L;
                if (cooldownCoalesce || maxWaitReached) {
                    return pendingAutoBackup;
                }
                pendingAutoBackup.cancel(false);
            }
            if (!hasLivePending || safeDelay > AUTO_BACKUP_DEBOUNCE_MS || pendingAutoBackupFirstRequestedMs <= 0L) {
                pendingAutoBackupFirstRequestedMs = nowMs;
            }
            pendingAutoBackupDueMs = dueMs;
            pendingAutoBackup = EXECUTOR.schedule(backupTask, safeDelay, TimeUnit.MILLISECONDS);
            return pendingAutoBackup;
        }
    }

    /** Debounced off-UI-thread backup to app-private Keystore-protected snapshot (never shared storage without passphrase). */
    public static void scheduleAutoBackup(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        consecutiveDeferredAutoBackups.set(0);
        long delay = computeAutoBackupDelayMs(System.currentTimeMillis(), lastAutoBackupAtMs);
        scheduleAutoBackupTask(() -> runScheduledAutoBackup(app), delay);
    }

    static long nextAutoBackupRetryDelayMs(BackupResult result) {
        return (result != null && ERROR_DEFERRED_POWER_THERMAL.equals(result.error))
                ? AUTO_BACKUP_DEFER_RETRY_MS
                : 0L;
    }

    static ScheduledFuture<?> handleScheduledBackupOutcome(BackupResult result, Runnable retryAction) {
        if (result != null && result.success) {
            lastAutoBackupAtMs = System.currentTimeMillis();
            return null;
        }
        long retryDelay = nextAutoBackupRetryDelayMs(result);
        if (retryDelay > 0L && retryAction != null) {
            return scheduleAutoBackupTask(retryAction, retryDelay);
        }
        return null;
    }

    private static void ensurePersistedAutoBackupMetaLoaded(Context app) {
        if (persistedAutoBackupMetaLoaded || app == null) return;
        try {
            android.content.SharedPreferences meta = app.getSharedPreferences(PREFS_LOCAL_BACKUP, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long storedLastAt = meta.getLong(KEY_LAST_AUTO_AT_MS, 0L);
            long storedVaultAt = meta.getLong(KEY_LAST_AUTO_VAULT_AT_MS, 0L);
            String storedFp = meta.getString(KEY_LAST_AUTO_FP, "");
            String storedPrefsFp = meta.getString(KEY_LAST_AUTO_PREFS_FP, "");
            String storedVaultFp = meta.getString(KEY_LAST_AUTO_VAULT_FP, "");
            if (lastAutoBackupAtMs <= 0L && storedLastAt > 0L && storedLastAt <= now + 60_000L) {
                lastAutoBackupAtMs = storedLastAt;
            }
            if (lastAutoBackupVaultAtMs <= 0L && storedVaultAt > 0L && storedVaultAt <= now + 60_000L) {
                lastAutoBackupVaultAtMs = storedVaultAt;
            }
            if (lastAutoBackupFingerprint.isEmpty() && storedFp != null && !storedFp.isEmpty()) {
                lastAutoBackupFingerprint = storedFp;
            }
            if (lastAutoBackupPrefsFingerprint.isEmpty() && storedPrefsFp != null && !storedPrefsFp.isEmpty()) {
                lastAutoBackupPrefsFingerprint = storedPrefsFp;
            }
            if (lastAutoBackupVaultDbFingerprint.isEmpty() && storedVaultFp != null && !storedVaultFp.isEmpty()) {
                lastAutoBackupVaultDbFingerprint = storedVaultFp;
            }
            persistedAutoBackupMetaLoaded = true;
        } catch (Throwable ignored) {}
    }

    private static void runScheduledAutoBackup(Context app) {
        ensurePersistedAutoBackupMetaLoaded(app);
        long now = System.currentTimeMillis();
        long last = lastAutoBackupAtMs;
        long elapsed = now - last;
        if (last > 0L && elapsed >= 0L && elapsed < AUTO_BACKUP_MIN_INTERVAL_MS) {
            scheduleAutoBackupTask(() -> runScheduledAutoBackup(app), AUTO_BACKUP_MIN_INTERVAL_MS - elapsed);
            return;
        }
        try {
            BackupResult r = backupPrivateSnapshot(app);
            if (r != null && r.success) {
                consecutiveDeferredAutoBackups.set(0);
                handleScheduledBackupOutcome(r, () -> runScheduledAutoBackup(app));
            } else if (r != null && ERROR_DEFERRED_POWER_THERMAL.equals(r.error)) {
                int streak = consecutiveDeferredAutoBackups.incrementAndGet();
                if (streak <= 1) {
                    handleScheduledBackupOutcome(r, () -> runScheduledAutoBackup(app));
                } else {
                    long backoffMs = Math.min(60L * 60_000L, AUTO_BACKUP_DEFER_RETRY_MS * (1L << Math.min(3, streak - 1)));
                    scheduleAutoBackupTask(() -> runScheduledAutoBackup(app), backoffMs);
                }
            } else {
                handleScheduledBackupOutcome(r, () -> runScheduledAutoBackup(app));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Auto-backup error: " + t.getMessage());
        }
    }

    static boolean shouldDeferAutoBackup(
            boolean hasExistingBackup,
            boolean screenInteractive,
            boolean thermalThrottled,
            String previousPrefsFp,
            String currentPrefsFp) {
        if (!hasExistingBackup) return false;
        if (screenInteractive && !thermalThrottled) return false;
        return previousPrefsFp != null
                && !previousPrefsFp.isEmpty()
                && previousPrefsFp.equals(currentPrefsFp);
    }

    /**
     * Pure policy gate for heavy {@code colgram_vault.db} auto-backup power & thermal safety.
     * Allowed ONLY when device is cool ({@code !warmOrHotThermal && temp < 36.0 C}),
     * battery is healthy while unplugged ({@code charging || (battery >= 25% && !powerSaveMode)}),
     * AND device is either charging OR screen-off idle ({@code charging || !screenInteractive}).
     */
    static boolean isPowerThermalAllowedForVaultAutoBackup(
            boolean charging,
            boolean screenInteractive,
            boolean warmOrHotThermal,
            int batteryTempTenthsC,
            int batteryPercent,
            boolean powerSaveMode) {
        if (warmOrHotThermal || batteryTempTenthsC >= VAULT_BACKUP_MAX_TEMP_TENTHS_C) {
            return false;
        }
        if (!charging && (batteryPercent < VAULT_BACKUP_MIN_BATTERY_PERCENT || powerSaveMode)) {
            return false;
        }
        return charging || !screenInteractive;
    }

    static boolean isVaultAutoBackupIntervalElapsed(long nowMs, long lastVaultBackupAtMs) {
        if (lastVaultBackupAtMs <= 0L) return true;
        long elapsed = nowMs - lastVaultBackupAtMs;
        return elapsed < 0L || elapsed >= AUTO_BACKUP_VAULT_MIN_INTERVAL_MS;
    }

    static boolean shouldIncludeVaultDbInAutoBackup(
            boolean hasVaultDb,
            boolean hasExistingVaultBackup,
            String previousVaultFp,
            String currentVaultFp,
            long nowMs,
            long lastVaultBackupAtMs,
            boolean charging,
            boolean screenInteractive,
            boolean warmOrHotThermal,
            int batteryTempTenthsC,
            int batteryPercent,
            boolean powerSaveMode) {
        if (!hasVaultDb) return false;
        boolean vaultChanged = !hasExistingVaultBackup
                || previousVaultFp == null
                || previousVaultFp.isEmpty()
                || !previousVaultFp.equals(currentVaultFp);
        if (!vaultChanged) return false;
        if (!isVaultAutoBackupIntervalElapsed(nowMs, lastVaultBackupAtMs)) return false;
        return isPowerThermalAllowedForVaultAutoBackup(
                charging, screenInteractive, warmOrHotThermal, batteryTempTenthsC, batteryPercent, powerSaveMode);
    }

    static String computePrefsAndAccountsFingerprint(File prefsDir, File filesDir) {
        StringBuilder sb = new StringBuilder(512);
        appendPrefsAndAccountsStats(sb, prefsDir, filesDir);
        return hashFingerprint(sb.toString());
    }

    static String computeMetadataFingerprint(File prefsDir, File filesDir, File dbFile) {
        StringBuilder sb = new StringBuilder(512);
        appendPrefsAndAccountsStats(sb, prefsDir, filesDir);
        if (filesDir != null) {
            for (String rel : SNAPSHOT_VAULT_MANIFEST_REL_PATHS) {
                appendFileStat(sb, "m/" + rel, new File(filesDir, rel));
            }
        }
        if (dbFile != null) {
            appendFileStat(sb, "d/db", dbFile);
            appendFileStat(sb, "d/wal", new File(dbFile.getAbsolutePath() + "-wal"));
        }
        return hashFingerprint(sb.toString());
    }

    private static void appendPrefsAndAccountsStats(StringBuilder sb, File prefsDir, File filesDir) {
        if (prefsDir != null) {
            for (String name : SNAPSHOT_PREF_FILES) {
                appendFileStat(sb, "p/" + name, new File(prefsDir, name));
            }
        }
        if (filesDir != null) {
            appendDatDirStats(sb, filesDir, "f/");
            for (int a = 1; a < MAX_ACCOUNT_SLOTS; a++) {
                appendDatDirStats(sb, new File(filesDir, "account" + a), "f/a" + a + "/");
            }
        }
    }

    private static String hashFingerprint(String raw) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return new String(bytesToHexChars(md.digest(raw.getBytes(StandardCharsets.UTF_8))));
        } catch (Throwable ignored) {
            return raw;
        }
    }

    private static void appendDatDirStats(StringBuilder sb, File dir, String prefix) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        Arrays.sort(files, (a, b) -> {
            String na = a != null ? a.getName() : "";
            String nb = b != null ? b.getName() : "";
            return na.compareTo(nb);
        });
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String n = f.getName();
            if ((n.startsWith("tgnet") || n.startsWith("dc")) && n.endsWith(".dat")) {
                appendFileStat(sb, prefix + n, f);
            }
        }
    }

    private static void appendFileStat(StringBuilder sb, String tag, File f) {
        if (f == null || !f.isFile()) return;
        sb.append(tag).append(':').append(f.length()).append(':').append(f.lastModified()).append(';');
    }

    static boolean shouldSkipAutoBackup(String previousFingerprint, String currentFingerprint, File existingBackupFile) {
        return existingBackupFile != null
                && existingBackupFile.isFile()
                && existingBackupFile.length() > HEADER_LEN
                && previousFingerprint != null
                && !previousFingerprint.isEmpty()
                && previousFingerprint.equals(currentFingerprint);
    }

    private static BackupResult backupPrivateSnapshot(Context app) {
        synchronized (BACKUP_LOCK) {
            ensurePersistedAutoBackupMetaLoaded(app);
            File dataDir = new File(app.getApplicationInfo().dataDir);
            File prefsDir = new File(dataDir, "shared_prefs");
            File filesDir = app.getFilesDir();
            File dbFile = app.getDatabasePath("colgram_vault.db");
            File outDir = new File(filesDir, PRIVATE_BACKUP_DIR);
            File outFile = new File(outDir, BACKUP_FILENAME);
            File vaultOutFile = new File(outDir, PRIVATE_VAULT_DB_BACKUP_FILENAME);

            long nowMs = System.currentTimeMillis();
            String currentPrefsFp = computePrefsAndAccountsFingerprint(prefsDir, filesDir);
            String currentVaultFp = computeVaultDbMetadataFingerprint(dbFile);
            String prevPrefsFp = lastAutoBackupPrefsFingerprint;
            String prevVaultFp = lastAutoBackupVaultDbFingerprint;

            boolean prefsDirty = !shouldSkipAutoBackup(prevPrefsFp, currentPrefsFp, outFile);
            boolean hasVaultDb = dbFile != null && dbFile.isFile() && dbFile.length() > 0L;
            boolean hasVaultBackup = vaultOutFile.isFile()
                    && vaultOutFile.length() > ColgramBackupCodec.STREAM_HEADER_LEN;
            boolean vaultChanged = hasVaultDb
                    && (!hasVaultBackup || prevVaultFp.isEmpty() || !prevVaultFp.equals(currentVaultFp));
            boolean vaultIntervalReady = isVaultAutoBackupIntervalElapsed(nowMs, lastAutoBackupVaultAtMs);

            boolean vaultEligible = false;
            boolean vaultDeferredByPowerThermal = false;
            if (vaultChanged && vaultIntervalReady) {
                boolean charging = ColgramPowerGuard.isCharging(app);
                boolean screenInteractive = ColgramPowerGuard.isScreenInteractive(app);
                boolean warmOrHot = ColgramPowerGuard.isWarmOrHotThermal(app);
                int tempTenthsC = ColgramPowerGuard.getBatteryTempTenthsC(app);
                int batteryPct = ColgramPowerGuard.getBatteryPercent(app);
                boolean powerSave = ColgramPowerGuard.isPowerSaveMode(app);
                vaultEligible = isPowerThermalAllowedForVaultAutoBackup(
                        charging, screenInteractive, warmOrHot, tempTenthsC, batteryPct, powerSave);
                vaultDeferredByPowerThermal = !vaultEligible && dbFile.length() <= MAX_VAULT_DB_BYTES;
            }

            if (!prefsDirty && !vaultEligible) {
                if (vaultDeferredByPowerThermal) {
                    return new BackupResult(false, 0, 0, outFile.getAbsolutePath(), ERROR_DEFERRED_POWER_THERMAL);
                }
                // Update in-memory timestamp only; skip redundant SharedPreferences XML rewrite + fsync on no-op.
                lastAutoBackupAtMs = nowMs;
                return new BackupResult(true, 0, 0, outFile.getAbsolutePath(), "");
            }

            byte[] secret = getOrCreateLocalKeystoreSecret(app, true);
            if (secret == null || secret.length == 0) {
                return new BackupResult(false, 0, 0, "", "KeyStore unavailable for private backup");
            }
            char[] keyMat = bytesToHexChars(secret);
            Arrays.fill(secret, (byte) 0);
            try {
                int activeAccounts = countLocalActiveAccounts(app);
                Map<String, byte[]> decryptedVault = (prefsDirty || activeAccounts == 0)
                        ? ColgramAccountManager.exportDecryptedVaultBundles(app)
                        : null;
                int totalAccounts = activeAccounts + (decryptedVault != null ? decryptedVault.size() : 0);
                if (totalAccounts == 0) {
                    return new BackupResult(false, 0, 0, "", "Нет активных аккаунтов для сохранения");
                }

                int backedUpFiles = 0;
                boolean prefsBackedUp = false;
                boolean vaultBackedUp = false;
                String vaultError = "";

                if (prefsDirty) {
                    Map<String, byte[]> entries = collectSnapshotEntries(app, decryptedVault, true);
                    if (!entries.isEmpty()) {
                        byte[] plain = encodeSnapshot(entries, System.currentTimeMillis());
                        byte[] encrypted;
                        try {
                            encrypted = encryptEnvelope(plain, keyMat, false);
                        } finally {
                            ColgramCryptoVault.zeroize(plain);
                        }
                        writeAtomic(outFile, encrypted);
                        notifySystemBackupAgent();
                        backedUpFiles += entries.size();
                        prefsBackedUp = true;
                    }
                }

                if (vaultEligible && dbFile != null && dbFile.isFile() && dbFile.length() > 0L) {
                    try {
                        // Drain coalesced vault writes before checkpointing & streaming colgram_vault.db.
                        try {
                            ColgramCryoWriteCoalescer.drainForBackupSync(app);
                        } catch (Throwable ignored) {}
                        if (dbFile.length() <= MAX_VAULT_DB_BYTES) {
                            File walFile = new File(dbFile.getAbsolutePath() + "-wal");
                            boolean walNonEmpty = walFile.isFile() && walFile.length() > 0L;
                            if (walNonEmpty || !currentVaultFp.equals(prevVaultFp)) {
                                try {
                                    ColgramDatabase.getInstance(app).compactOwnDatabase();
                                } catch (Throwable ignored) {}
                            }
                            if (dbFile.isFile() && dbFile.length() > 0L && dbFile.length() <= MAX_VAULT_DB_BYTES) {
                                backupPrivateVaultDbStreaming(dbFile, vaultOutFile, keyMat);
                                cachedVaultDbGzRef = null;
                                backedUpFiles++;
                                vaultBackedUp = true;
                            }
                        } else {
                            vaultError = "colgram_vault.db exceeds MAX_VAULT_DB_BYTES";
                        }
                    } catch (Throwable vt) {
                        Log.w(TAG, "Private streaming vault DB backup failed: " + vt.getMessage());
                        vaultError = vt.getMessage() != null ? vt.getMessage() : "vault_db_backup_failed";
                    }
                }

                if (!prefsBackedUp && !vaultBackedUp) {
                    return new BackupResult(false, 0, 0, "",
                            !vaultError.isEmpty() ? vaultError : "Нет данных для копирования");
                }

                long doneMs = System.currentTimeMillis();
                lastAutoBackupAtMs = doneMs;
                String postFp = computeMetadataFingerprint(prefsDir, filesDir, dbFile);
                lastAutoBackupFingerprint = postFp;
                android.content.SharedPreferences.Editor ed =
                        app.getSharedPreferences(PREFS_LOCAL_BACKUP, Context.MODE_PRIVATE).edit();
                ed.putLong(KEY_LAST_AUTO_AT_MS, doneMs);
                ed.putString(KEY_LAST_AUTO_FP, postFp);
                if (prefsBackedUp) {
                    String postPrefsFp = computePrefsAndAccountsFingerprint(prefsDir, filesDir);
                    lastAutoBackupPrefsFingerprint = postPrefsFp;
                    ed.putString(KEY_LAST_AUTO_PREFS_FP, postPrefsFp);
                }
                if (vaultBackedUp) {
                    String postVaultFp = computeVaultDbMetadataFingerprint(dbFile);
                    lastAutoBackupVaultAtMs = doneMs;
                    lastAutoBackupVaultDbFingerprint = postVaultFp;
                    ed.putLong(KEY_LAST_AUTO_VAULT_AT_MS, doneMs);
                    ed.putString(KEY_LAST_AUTO_VAULT_FP, postVaultFp);
                }
                try {
                    ed.apply();
                } catch (Throwable ignored) {}
                return new BackupResult(true, backedUpFiles, totalAccounts, outFile.getAbsolutePath(), "");
            } catch (Throwable t) {
                Log.w(TAG, "backupPrivateSnapshot failed: " + t.getMessage());
                return new BackupResult(false, 0, 0, "", t.getMessage());
            } finally {
                Arrays.fill(keyMat, '\0');
            }
        }
    }

    /** Creates an encrypted full snapshot with an explicit passphrase and writes it to Documents/ColgramBackup. */
    public static BackupResult backupNow(Context context, char[] optionalPassphrase) {
        if (context == null) {
            return new BackupResult(false, 0, 0, "", "No context");
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (optionalPassphrase == null || optionalPassphrase.length == 0) {
            return new BackupResult(false, 0, 0, "",
                    "Для экспорта в Documents/" + BACKUP_SUBDIR + " требуется указать мастер-пароль");
        }
        synchronized (BACKUP_LOCK) {
            try {
                int activeAccounts = countLocalActiveAccounts(app);
                Map<String, byte[]> decryptedVault = ColgramAccountManager.exportDecryptedVaultBundles(app);
                int totalAccounts = activeAccounts + decryptedVault.size();
                if (totalAccounts == 0) {
                    // Safety guard: never overwrite an existing good backup with an empty install!
                    return new BackupResult(false, 0, 0, "", "Нет активных аккаунтов для сохранения");
                }

                Map<String, byte[]> entries = collectSnapshotEntries(app, decryptedVault, false);
                if (entries.isEmpty()) {
                    return new BackupResult(false, 0, 0, "", "Нет данных для копирования");
                }
                byte[] plain = encodeSnapshot(entries, System.currentTimeMillis());
                char[] keyMat = Arrays.copyOf(optionalPassphrase, optionalPassphrase.length);
                byte[] encrypted;
                try {
                    encrypted = encryptEnvelope(plain, keyMat, true);
                } finally {
                    ColgramCryptoVault.zeroize(plain);
                    Arrays.fill(keyMat, '\0');
                }

                String savedLocation = writeLocalExternalBackup(app, encrypted);
                notifySystemBackupAgent();
                lastAutoBackupAtMs = System.currentTimeMillis();
                Log.i(TAG, "PERSISTENT_BACKUP_OK accounts=" + totalAccounts
                        + " files=" + entries.size() + " bytes=" + encrypted.length
                        + " path=" + savedLocation);
                return new BackupResult(true, entries.size(), totalAccounts, savedLocation, "");
            } catch (Throwable t) {
                Log.w(TAG, "backupNow failed: " + t.getMessage());
                return new BackupResult(false, 0, 0, "", t.getMessage());
            }
        }
    }

    /** Builds encrypted backup bytes for manual SAF ACTION_CREATE_DOCUMENT export (requires passphrase). */
    public static byte[] buildEncryptedBackupBytes(Context context, char[] optionalPassphrase) throws Exception {
        if (optionalPassphrase == null || optionalPassphrase.length == 0) {
            throw new IllegalArgumentException("Для экспорта резервной копии требуется пароль");
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        synchronized (BACKUP_LOCK) {
            Map<String, byte[]> decryptedVault = ColgramAccountManager.exportDecryptedVaultBundles(app);
            Map<String, byte[]> entries = collectSnapshotEntries(app, decryptedVault, false);
            if (entries.isEmpty()) {
                throw new IllegalStateException("Нет данных для резервной копии");
            }
            byte[] plain = encodeSnapshot(entries, System.currentTimeMillis());
            char[] keyMat = Arrays.copyOf(optionalPassphrase, optionalPassphrase.length);
            try {
                return encryptEnvelope(plain, keyMat, true);
            } finally {
                ColgramCryptoVault.zeroize(plain);
                Arrays.fill(keyMat, '\0');
            }
        }
    }

    /** Restores accounts, vaulted accounts, bots, settings, and Anti-Delete DB from a SAF document URI. */
    public static RestoreResult restoreFromUri(Context context, Uri uri, char[] optionalPassphrase) {
        if (context == null || uri == null) {
            return new RestoreResult(false, 0, 0, "Не выбран файл копии");
        }
        try {
            byte[] blob = readUriBytes(context, uri);
            return restoreFromBytes(context, blob, optionalPassphrase);
        } catch (Throwable t) {
            return new RestoreResult(false, 0, 0, "Ошибка чтения файла: " + t.getMessage());
        }
    }

    public static byte[] readUriBytes(Context context, Uri uri) throws Exception {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IllegalStateException("Не удалось открыть файл");
            ChunkedByteCollector collector = new ChunkedByteCollector(VAULT_DB_SLAB_BYTES, MAX_TOTAL_BYTES);
            byte[] buf = new byte[VAULT_DB_GZIP_BUFFER_BYTES];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) collector.write(buf, 0, n);
            }
            return collector.toExactByteArray();
        } catch (IllegalStateException overflow) {
            throw new SecurityException("Файл копии слишком большой");
        }
    }

    public static RestoreResult restoreFromBytes(Context context, byte[] encryptedBlob, char[] optionalPassphrase) {
        return restoreFromBytesInternal(context, encryptedBlob, optionalPassphrase, false);
    }

    private static RestoreResult restoreFromBytesInternal(Context context, byte[] encryptedBlob,
                                                          char[] optionalPassphrase, boolean allowPrivateKey) {
        if (context == null || encryptedBlob == null || encryptedBlob.length <= HEADER_LEN) {
            return new RestoreResult(false, 0, 0, "Повреждённый или пустой файл копии");
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        synchronized (BACKUP_LOCK) {
            boolean needsPass = isPassphraseProtected(encryptedBlob);
            if (optionalPassphrase == null || optionalPassphrase.length == 0) {
                return new RestoreResult(false, 0, 0,
                        allowPrivateKey
                                ? "Недоступен ключ расшифровки резервной копии"
                                : "Для расшифровки резервной копии требуется мастер-пароль");
            }
            char[] keyMat = Arrays.copyOf(optionalPassphrase, optionalPassphrase.length);
            byte[] plain = null;
            try {
                plain = decryptEnvelope(encryptedBlob, keyMat);
                Map<String, byte[]> entries = decodeSnapshot(plain);
                if (entries.isEmpty()) {
                    return new RestoreResult(false, 0, 0, "Резервная копия не содержит данных");
                }
                File dataDir = new File(app.getApplicationInfo().dataDir);
                File filesDir = app.getFilesDir();
                File prefsDir = new File(dataDir, "shared_prefs");
                File dbDir = new File(dataDir, "databases");
                if (!prefsDir.exists()) prefsDir.mkdirs();
                if (!filesDir.exists()) filesDir.mkdirs();
                if (!dbDir.exists()) dbDir.mkdirs();
                String filesCanon = filesDir.getCanonicalPath();
                String filesPrefix = filesCanon.endsWith(File.separator) ? filesCanon : filesCanon + File.separator;

                int restoredFiles = 0;
                Map<String, byte[]> rawVaultBundles = new LinkedHashMap<>();
                boolean hasCompressedVaultDb = entries.containsKey(VAULT_DB_GZ_ENTRY)
                        || hasChunkedVaultDbEntries(entries);

                for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                    String rel = e.getKey();
                    byte[] data = e.getValue();
                    if (rel.startsWith("vault_raw/")) {
                        String vk = rel.substring("vault_raw/".length());
                        if (vk.endsWith(".bin")) vk = vk.substring(0, vk.length() - 4);
                        if (!vk.isEmpty() && data != null && data.length > 0) {
                            rawVaultBundles.put(vk, data);
                        }
                        continue;
                    }
                    if (VAULT_DB_GZ_ENTRY.equals(rel) || rel.startsWith(VAULT_DB_GZ_PART_PREFIX)) {
                        continue; // Restored together via restoreVaultDbEntries() below.
                    }
                    File target;
                    if (rel.startsWith("shared_prefs/")) {
                        String name = rel.substring("shared_prefs/".length());
                        if (name.contains("/") || name.contains("\\") || "..".equals(name)) continue;
                        // Never overwrite device-bound AndroidKeyStore keys in colgram_account_vault.xml:
                        // restore only non-KeyStore pin preferences through SharedPreferences.Editor so
                        // live SharedPreferencesImpl and local KeyStore master key remain valid for
                        // importDecryptedVaultBundles().
                        if ("colgram_account_vault.xml".equals(name)) {
                            restoreSafeAccountVaultPrefs(app, data);
                            restoredFiles++;
                            continue;
                        }
                        target = new File(prefsDir, name);
                    } else if (rel.startsWith("files/")) {
                        String sub = rel.substring("files/".length());
                        target = new File(filesDir, sub);
                        if (!target.getCanonicalPath().startsWith(filesPrefix)) continue;
                    } else if (rel.startsWith("databases/")) {
                        String name = rel.substring("databases/".length());
                        if (name.contains("/") || name.contains("\\") || "..".equals(name)) continue;
                        if ("colgram_vault.db".equals(name)) {
                            replaceVaultDbFileAtomically(dbDir, data);
                            restoredFiles++;
                            continue;
                        }
                        target = new File(dbDir, name);
                        // Remove stale WAL/SHM journals before replacing SQLite database file.
                        new File(dbDir, name + "-wal").delete();
                        new File(dbDir, name + "-shm").delete();
                    } else {
                        continue;
                    }
                    writeAtomic(target, data);
                    restoredFiles++;
                }

                if (hasCompressedVaultDb) {
                    if (restoreVaultDbEntries(entries, dbDir)) {
                        restoredFiles++;
                    }
                }

                int restoredVault = 0;
                if (!rawVaultBundles.isEmpty()) {
                    restoredVault = ColgramAccountManager.importDecryptedVaultBundles(app, rawVaultBundles);
                }
                return new RestoreResult(restoredFiles > 0 || restoredVault > 0, restoredFiles, restoredVault, "");
            } catch (GeneralSecurityException secErr) {
                String msg = needsPass
                        ? "Неверный пароль или файл повреждён"
                        : "Не удалось расшифровать копию (требуется пароль или файл повреждён)";
                return new RestoreResult(false, 0, 0, msg);
            } catch (Throwable t) {
                Log.w(TAG, "restoreFromBytes failed", t);
                return new RestoreResult(false, 0, 0, "Ошибка восстановления: " + t.getMessage());
            } finally {
                ColgramCryptoVault.zeroize(plain);
                Arrays.fill(keyMat, '\0');
            }
        }
    }

    /** True if an auto-readable backup currently exists in Documents/ColgramBackup. */
    public static boolean hasReadableBackup(Context context) {
        if (context == null) return false;
        try {
            byte[] b = readLocalExternalBackup(context.getApplicationContext());
            return b != null && b.length > HEADER_LEN;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Standard Android SAF picker intent pre-opened to Documents/ColgramBackup. */
    public static Intent buildOpenBackupIntent() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Uri initial = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments%2F" + BACKUP_SUBDIR);
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
            } catch (Throwable ignored) {}
        }
        return intent;
    }

    /** Standard Android SAF save intent for cross-device encrypted backup export. */
    public static Intent buildCreateBackupIntent() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, BACKUP_FILENAME);
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                Uri initial = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments%2F" + BACKUP_SUBDIR);
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
            } catch (Throwable ignored) {}
        }
        return intent;
    }

    // =========================================================================================
    // Internal Collection & Storage Helpers
    // =========================================================================================

    private static boolean hasAnyLocalAccount(Context app) {
        return countLocalActiveAccounts(app) > 0;
    }

    private static final java.util.regex.Pattern EMPTY_USER_XML_RE =
            java.util.regex.Pattern.compile("name=\"user\"[^>]*/\\s*>|name=\"user\"[^>]*>\\s*</string>");

    private static int countLocalActiveAccounts(Context app) {
        int count = 0;
        File prefsDir = new File(app.getApplicationInfo().dataDir, "shared_prefs");
        for (int a = 0; a < MAX_ACCOUNT_SLOTS; a++) {
            String prefName = a == 0 ? "userconfing" : ("userconfig" + a);
            File f = new File(prefsDir, prefName + ".xml");
            if (f.isFile() && f.length() > 64) {
                try {
                    String text = new String(readFileBytes(f), StandardCharsets.UTF_8);
                    if (text.contains("name=\"user\"") && !EMPTY_USER_XML_RE.matcher(text).find()) {
                        count++;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return count;
    }

    private static Map<String, byte[]> collectSnapshotEntries(Context app, Map<String, byte[]> decryptedVault, boolean isAutoBackup) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        File dataDir = new File(app.getApplicationInfo().dataDir);
        File prefsDir = new File(dataDir, "shared_prefs");
        File filesDir = app.getFilesDir();

        // 1. Account configs, bot tokens, Colgram secure config, proxies, vault pin metadata, traffic/cloud vault prefs
        for (String name : SNAPSHOT_PREF_FILES) {
            File prefFile = new File(prefsDir, name);
            if ("colgram_account_vault.xml".equals(name)) {
                if (prefFile.isFile() && prefFile.length() > 0L && prefFile.length() <= MAX_ENTRY_BYTES) {
                    try {
                        byte[] sanitized = stripKeyStoreVaultKeysFromXml(readFileBytes(prefFile));
                        if (sanitized != null && sanitized.length > 0) {
                            entries.put("shared_prefs/" + name, sanitized);
                        }
                    } catch (Throwable ignored) {}
                }
            } else {
                addFileIfPresent(entries, "shared_prefs/" + name, prefFile, MAX_ENTRY_BYTES);
            }
        }

        // 2. Native MTProto session auth keys & DC configs (slots 0..4) + Vault/Index TSV manifests
        collectDatFiles(entries, filesDir, "files/");
        for (int a = 1; a < MAX_ACCOUNT_SLOTS; a++) {
            File accDir = new File(filesDir, "account" + a);
            if (accDir.isDirectory()) {
                collectDatFiles(entries, accDir, "files/account" + a + "/");
            }
        }
        collectVaultManifestEntries(filesDir, entries);

        // 3. Decrypted vaulted accounts (re-encrypted inside our reinstall-stable envelope)
        if (decryptedVault != null) {
            for (Map.Entry<String, byte[]> v : decryptedVault.entrySet()) {
                String safeKey = v.getKey().replaceAll("[^a-zA-Z0-9_-]", "_");
                if (!safeKey.isEmpty() && v.getValue() != null && v.getValue().length > 0) {
                    entries.put("vault_raw/" + safeKey + ".bin", v.getValue());
                }
            }
        }

        // 4. Colgram Anti-Delete / Edit History SQLite vault:
        //    - Manual exports (isAutoBackup == false): ALWAYS include full colgram_vault.db immediately.
        //    - Auto-backup (isAutoBackup == true): handled separately by the >= 6h charging/cool+idle
        //      streaming CGB2 companion backup so prefs/account snapshots stay < 100 KB with zero LOS churn.
        if (!isAutoBackup) {
            try {
                ColgramCryoWriteCoalescer.drainForBackupSync(app);
            } catch (Throwable ignored) {}
            File dbFile = app.getDatabasePath("colgram_vault.db");
            if (dbFile != null && dbFile.isFile() && dbFile.length() > 0L) {
                try {
                    ColgramDatabase.getInstance(app).compactOwnDatabase();
                } catch (Throwable ignored) {}
                collectVaultDbEntries(dbFile, entries);
            }
        }

        return entries;
    }

    /** Includes Anti-Delete pins, Cloud Vault index/pending queue, and Storage Index TSV manifests. */
    static void collectVaultManifestEntries(File filesDir, Map<String, byte[]> entries) {
        if (filesDir == null || entries == null) return;
        for (String rel : SNAPSHOT_VAULT_MANIFEST_REL_PATHS) {
            File f = new File(filesDir, rel);
            addFileIfPresent(entries, "files/" + rel, f, MAX_ENTRY_BYTES);
        }
    }

    private static String computeVaultDbMetadataFingerprint(File dbFile) {
        if (dbFile == null || !dbFile.isFile()) return "";
        StringBuilder sb = new StringBuilder(128);
        appendFileStat(sb, "db", dbFile);
        appendFileStat(sb, "wal", new File(dbFile.getAbsolutePath() + "-wal"));
        return sb.toString();
    }

    static String computeVaultDbFingerprint(File dbFile) {
        if (dbFile == null || !dbFile.isFile()) return "";
        long len = dbFile.length();
        StringBuilder sb = new StringBuilder(256);
        try {
            sb.append(dbFile.getCanonicalPath());
        } catch (Throwable ignored) {
            sb.append(dbFile.getAbsolutePath());
        }
        sb.append(':').append(len).append(':').append(dbFile.lastModified()).append(';');
        appendFileStat(sb, "wal", new File(dbFile.getAbsolutePath() + "-wal"));
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(sb.toString().getBytes(StandardCharsets.UTF_8));
            if (len > 0L) {
                byte[] sample = new byte[(int) Math.min(len, VAULT_DB_SAMPLE_BYTES)];
                try (RandomAccessFile raf = new RandomAccessFile(dbFile, "r")) {
                    long[] offsets = len <= VAULT_DB_SAMPLE_BYTES
                            ? new long[]{0L}
                            : new long[]{0L, (len - VAULT_DB_SAMPLE_BYTES) / 2L, len - VAULT_DB_SAMPLE_BYTES};
                    for (long off : offsets) {
                        raf.seek(off);
                        int read = 0;
                        while (read < sample.length) {
                            int r = raf.read(sample, read, sample.length - read);
                            if (r <= 0) break;
                            read += r;
                        }
                        if (read > 0) {
                            md.update(sample, 0, read);
                        }
                    }
                }
            }
            return new String(bytesToHexChars(md.digest()));
        } catch (Throwable ignored) {
            return sb.toString();
        }
    }

    static int getVaultDbGzipCountForTest() {
        return VAULT_DB_GZIP_COUNT.get();
    }

    static void clearVaultDbGzCacheForTest() {
        cachedVaultDbGzRef = null;
        VAULT_DB_GZIP_COUNT.set(0);
    }

    /**
     * Fixed-slab output buffer eliminating {@link ByteArrayOutputStream} doubling copies
     * and giant contiguous intermediate allocations during large DB GZIP compression.
     */
    static final class ChunkedByteCollector extends OutputStream {
        private final int slabSize;
        private final int maxBytes;
        private final java.util.ArrayList<byte[]> slabs = new java.util.ArrayList<>();
        private final byte[] singleByte = new byte[1];
        private int slabPos = 0;
        private int totalBytes = 0;

        ChunkedByteCollector(int slabSize, int maxBytes) {
            this.slabSize = slabSize;
            this.maxBytes = maxBytes;
        }

        @Override
        public void write(int b) {
            singleByte[0] = (byte) b;
            write(singleByte, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (b == null || len <= 0) return;
            if (len > maxBytes - totalBytes) {
                throw new IllegalStateException(
                        "Сжатая база colgram_vault.db превышает лимит контейнера резервной копии");
            }
            int remaining = len;
            int srcPos = off;
            while (remaining > 0) {
                if (slabs.isEmpty() || slabPos == slabSize) {
                    slabs.add(new byte[slabSize]);
                    slabPos = 0;
                }
                byte[] slab = slabs.get(slabs.size() - 1);
                int n = Math.min(remaining, slabSize - slabPos);
                System.arraycopy(b, srcPos, slab, slabPos, n);
                slabPos += n;
                srcPos += n;
                remaining -= n;
                totalBytes += n;
            }
        }

        int size() {
            return totalBytes;
        }

        byte[] toExactByteArray() {
            byte[] out = new byte[totalBytes];
            copyRange(0, totalBytes, out);
            return out;
        }

        void copyRange(int start, int length, byte[] dst) {
            int remaining = length;
            int dstPos = 0;
            int slabIdx = start / slabSize;
            int slabOff = start % slabSize;
            while (remaining > 0) {
                byte[] slab = slabs.get(slabIdx);
                int n = Math.min(remaining, slab.length - slabOff);
                System.arraycopy(slab, slabOff, dst, dstPos, n);
                dstPos += n;
                remaining -= n;
                slabIdx++;
                slabOff = 0;
            }
        }
    }

    private static GZIPOutputStream newFastGzipOutputStream(OutputStream out) throws java.io.IOException {
        return new GZIPOutputStream(out, VAULT_DB_GZIP_BUFFER_BYTES) {
            {
                def.setLevel(Deflater.BEST_SPEED);
            }
        };
    }

    /**
     * Collects {@code colgram_vault.db} up to {@link #MAX_VAULT_DB_BYTES} (128 MB):
     * - {@code <= 32 MB}: stored directly as {@code databases/colgram_vault.db}.
     * - {@code 32..128 MB}: GZIP-compressed at {@link Deflater#BEST_SPEED} (and split into 4 MB chunks if needed)
     *   with a {@link SoftReference} cache capped at {@link #MAX_CACHED_VAULT_DB_GZ_BYTES} (512 KB) so multi-MB
     *   blobs are never pinned in heap while small compressible DBs avoid redundant re-compression.
     * - {@code > 128 MB}: throws an explicit {@link IllegalStateException} (NEVER silent skip!).
     */
    static void collectVaultDbEntries(File dbFile, Map<String, byte[]> entries) throws Exception {
        if (dbFile == null || !dbFile.isFile() || entries == null) return;
        long len = dbFile.length();
        if (len <= 0L) return;
        if (len > MAX_VAULT_DB_BYTES) {
            long mb = Math.max(1L, (len + (1024L * 1024L) - 1L) / (1024L * 1024L));
            long maxMb = MAX_VAULT_DB_BYTES / (1024L * 1024L);
            throw new IllegalStateException(
                    "База Anti-Delete colgram_vault.db (" + mb + " МБ) превышает лимит резервной копии " + maxMb + " МБ");
        }
        if (len <= MAX_ENTRY_BYTES) {
            cachedVaultDbGzRef = null;
            entries.put(VAULT_DB_ENTRY, readFileBytes(dbFile));
            return;
        }
        String dbFp = computeVaultDbFingerprint(dbFile);
        SoftReference<CachedVaultDbGz> ref = cachedVaultDbGzRef;
        CachedVaultDbGz cached = ref != null ? ref.get() : null;
        if (cached != null && !dbFp.isEmpty() && dbFp.equals(cached.fingerprint)) {
            entries.put(VAULT_DB_GZ_ENTRY, cached.compressedBytes);
            return;
        }
        // Stream-compress large DB (32..128 MB) with BEST_SPEED (level 1) into fixed 64 KB slabs
        // to avoid deflate_slow CPU/battery spikes and ByteArrayOutputStream doubling GC churn.
        VAULT_DB_GZIP_COUNT.incrementAndGet();
        ChunkedByteCollector collector = new ChunkedByteCollector(
                VAULT_DB_SLAB_BYTES, MAX_TOTAL_BYTES - (4 * 1024 * 1024));
        try (FileInputStream in = new FileInputStream(dbFile);
             GZIPOutputStream gz = newFastGzipOutputStream(collector)) {
            byte[] buf = new byte[VAULT_DB_GZIP_BUFFER_BYTES];
            int n;
            while ((n = in.read(buf)) > 0) {
                gz.write(buf, 0, n);
            }
            gz.finish();
        } catch (IllegalStateException overflow) {
            cachedVaultDbGzRef = null;
            throw overflow;
        }
        int totalCompressed = collector.size();
        if (totalCompressed <= MAX_ENTRY_BYTES) {
            byte[] compressed = collector.toExactByteArray();
            if (compressed.length <= MAX_CACHED_VAULT_DB_GZ_BYTES && !dbFp.isEmpty()) {
                cachedVaultDbGzRef = new SoftReference<>(new CachedVaultDbGz(dbFp, compressed));
            } else {
                cachedVaultDbGzRef = null;
            }
            entries.put(VAULT_DB_GZ_ENTRY, compressed);
            return;
        }
        cachedVaultDbGzRef = null;
        int partIdx = 0;
        for (int off = 0; off < totalCompressed; off += VAULT_DB_CHUNK_BYTES) {
            int partLen = Math.min(VAULT_DB_CHUNK_BYTES, totalCompressed - off);
            byte[] part = new byte[partLen];
            collector.copyRange(off, partLen, part);
            entries.put(VAULT_DB_GZ_PART_PREFIX + partIdx, part);
            partIdx++;
        }
    }

    private static boolean hasChunkedVaultDbEntries(Map<String, byte[]> entries) {
        if (entries == null) return false;
        for (String key : entries.keySet()) {
            if (key != null && key.startsWith(VAULT_DB_GZ_PART_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Single-pass streaming GZIP (BEST_SPEED, 64 KB) + chunked AES-256-GCM (256 KB blocks)
     * backup of {@code colgram_vault.db} directly to disk (~640 KB peak heap, zero LOS churn).
     */
    static void backupPrivateVaultDbStreaming(File dbFile, File targetFile, char[] keyMat) throws Exception {
        if (dbFile == null || !dbFile.isFile() || dbFile.length() <= 0L) {
            throw new IllegalArgumentException("Missing colgram_vault.db");
        }
        if (dbFile.length() > MAX_VAULT_DB_BYTES) {
            long mb = Math.max(1L, (dbFile.length() + (1024L * 1024L) - 1L) / (1024L * 1024L));
            long maxMb = MAX_VAULT_DB_BYTES / (1024L * 1024L);
            throw new IllegalStateException(
                    "База Anti-Delete colgram_vault.db (" + mb + " МБ) превышает лимит резервной копии " + maxMb + " МБ");
        }
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, targetFile.getName() + ".cgtmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            ColgramBackupCodec.encryptGzipFileToStream(dbFile, fos, keyMat, false, MAX_VAULT_DB_BYTES);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {}
        } catch (Throwable err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
        if (!tmp.renameTo(targetFile)) {
            if (!ColgramStorageOptimizer.atomicReplaceFile(tmp, targetFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new java.io.IOException("Failed to install private vault DB stream backup");
            }
        }
    }

    /** Restores a streaming {@code CGB2} encrypted {@code colgram_vault.db} backup atomically into {@code dbDir}. */
    static boolean restorePrivateVaultDbFromStreamFile(File streamFile, File dbDir, char[] keyMat) throws Exception {
        if (streamFile == null || !streamFile.isFile() || dbDir == null || keyMat == null || keyMat.length == 0) {
            return false;
        }
        if (!dbDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dbDir.mkdirs();
        }
        File target = new File(dbDir, "colgram_vault.db");
        File tmp = new File(dbDir, "colgram_vault.db.cgtmp");
        long written;
        try (FileInputStream fis = new FileInputStream(streamFile)) {
            written = ColgramBackupCodec.decryptGzipStreamToFile(fis, tmp, keyMat, MAX_VAULT_DB_BYTES);
        } catch (Throwable err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
        if (written <= 0L) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        installStagedVaultDbUnderLock(dbDir, tmp, target);
        return true;
    }

    /** Restores plain, GZIP-compressed, or chunked-GZIP {@code colgram_vault.db} safely into {@code dbDir}. */
    static boolean restoreVaultDbEntries(Map<String, byte[]> entries, File dbDir) throws Exception {
        if (entries == null || dbDir == null) return false;
        InputStream gzStream = null;
        byte[] gzData = entries.get(VAULT_DB_GZ_ENTRY);
        if (gzData != null && gzData.length > 0) {
            gzStream = new ByteArrayInputStream(gzData);
        } else {
            java.util.TreeMap<Integer, byte[]> parts = new java.util.TreeMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                String k = e.getKey();
                if (k != null && k.startsWith(VAULT_DB_GZ_PART_PREFIX) && e.getValue() != null) {
                    try {
                        int idx = Integer.parseInt(k.substring(VAULT_DB_GZ_PART_PREFIX.length()));
                        if (idx >= 0) parts.put(idx, e.getValue());
                    } catch (NumberFormatException ignored) {}
                }
            }
            if (!parts.isEmpty()) {
                Vector<InputStream> streams = new Vector<>(parts.size());
                for (byte[] chunk : parts.values()) {
                    if (chunk.length > 0) {
                        streams.add(new ByteArrayInputStream(chunk));
                    }
                }
                if (!streams.isEmpty()) {
                    gzStream = new SequenceInputStream(streams.elements());
                }
            }
        }
        if (gzStream == null) {
            return false;
        }
        if (!dbDir.exists()) dbDir.mkdirs();
        File target = new File(dbDir, "colgram_vault.db");
        File tmp = new File(dbDir, "colgram_vault.db.cgtmp");
        try (GZIPInputStream gis = new GZIPInputStream(gzStream, VAULT_DB_GZIP_BUFFER_BYTES);
             FileOutputStream fos = new FileOutputStream(tmp)) {
            byte[] buf = new byte[VAULT_DB_GZIP_BUFFER_BYTES];
            long total = 0L;
            int n;
            while ((n = gis.read(buf)) > 0) {
                total += n;
                if (total > MAX_VAULT_DB_BYTES) {
                    throw new SecurityException("Decompressed colgram_vault.db exceeded MAX_VAULT_DB_BYTES");
                }
                fos.write(buf, 0, n);
            }
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {}
        } catch (Throwable err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
        installStagedVaultDbUnderLock(dbDir, tmp, target);
        return true;
    }

    private static void replaceVaultDbFileAtomically(File dbDir, byte[] data) throws Exception {
        if (!dbDir.exists()) dbDir.mkdirs();
        File target = new File(dbDir, "colgram_vault.db");
        File tmp = new File(dbDir, "colgram_vault.db.cgtmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {}
        } catch (Throwable err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
        installStagedVaultDbUnderLock(dbDir, tmp, target);
    }

    private static void installStagedVaultDbUnderLock(File dbDir, File tmp, File target) throws java.io.IOException {
        synchronized (ColgramDatabase.LIFECYCLE_LOCK) {
            closeAndResetColgramDatabase();
            //noinspection ResultOfMethodCallIgnored
            new File(dbDir, "colgram_vault.db-wal").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(dbDir, "colgram_vault.db-shm").delete();
            if (!ColgramStorageOptimizer.atomicReplaceFile(tmp, target)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new java.io.IOException("Failed to install restored colgram_vault.db");
            }
        }
    }

    /** Exposes snapshot pref file list for pure-JVM contract tests. */
    static String[] getSnapshotPrefFilesForTest() {
        return SNAPSHOT_PREF_FILES.clone();
    }

    private static void collectDatFiles(Map<String, byte[]> entries, File dir, String prefix) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if ((n.startsWith("tgnet") || n.startsWith("dc")) && n.endsWith(".dat")) {
                addFileIfPresent(entries, prefix + n, f, 2 * 1024 * 1024);
            }
        }
    }

    private static final java.util.regex.Pattern KEYSTORE_VAULT_XML_ELEMENT =
            java.util.regex.Pattern.compile(
                    "(?s)<[a-zA-Z0-9_-]+\\s+[^>]*name\\s*=\\s*[\"'](?:wrapped_master_v1|wrapped_iv_v1|fallback_salt_v1|vault_index_v1)[\"'][^>]*(?:/>|>.*?</[a-zA-Z0-9_-]+>)\\s*");

    private static final java.util.regex.Pattern PREF_PRIMITIVE_ELEMENT =
            java.util.regex.Pattern.compile(
                    "<(int|long|boolean)\\s+name\\s*=\\s*[\"']([^\"']+)[\"']\\s+value\\s*=\\s*[\"']([^\"']+)[\"']\\s*/?>");

    private static final java.util.regex.Pattern PREF_STRING_ELEMENT =
            java.util.regex.Pattern.compile(
                    "(?s)<string\\s+name\\s*=\\s*[\"']([^\"']+)[\"']\\s*>(.*?)</string>");

    static boolean isKeyStoreBoundVaultPrefKey(String key) {
        return "wrapped_master_v1".equals(key)
                || "wrapped_iv_v1".equals(key)
                || "fallback_salt_v1".equals(key)
                || "vault_index_v1".equals(key);
    }

    /** Strips device-bound AndroidKeyStore/vault keys from colgram_account_vault.xml safely. */
    static byte[] stripKeyStoreVaultKeysFromXml(byte[] xmlBytes) {
        if (xmlBytes == null || xmlBytes.length == 0) return xmlBytes;
        String xml = new String(xmlBytes, StandardCharsets.UTF_8);
        String cleaned = KEYSTORE_VAULT_XML_ELEMENT.matcher(xml).replaceAll("");
        return cleaned.getBytes(StandardCharsets.UTF_8);
    }

    static String unescapeXmlEntities(String s) {
        if (s == null || s.indexOf('&') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        int len = s.length();
        int i = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '&') {
                int semi = s.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 12) {
                    String decoded = decodeXmlEntity(s.substring(i + 1, semi));
                    if (decoded != null) {
                        sb.append(decoded);
                        i = semi + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static String decodeXmlEntity(String ent) {
        if ("amp".equals(ent)) return "&";
        if ("lt".equals(ent)) return "<";
        if ("gt".equals(ent)) return ">";
        if ("quot".equals(ent)) return "\"";
        if ("apos".equals(ent)) return "'";
        if (ent.length() >= 2 && ent.charAt(0) == '#') {
            try {
                int codePoint = (ent.charAt(1) == 'x' || ent.charAt(1) == 'X')
                        ? Integer.parseInt(ent.substring(2), 16)
                        : Integer.parseInt(ent.substring(1), 10);
                if (Character.isValidCodePoint(codePoint) && codePoint > 0) {
                    return new String(Character.toChars(codePoint));
                }
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static void restoreSafeAccountVaultPrefs(Context app, byte[] xmlBytes) {
        if (app == null || xmlBytes == null || xmlBytes.length == 0) return;
        try {
            byte[] sanitized = stripKeyStoreVaultKeysFromXml(xmlBytes);
            String xml = new String(sanitized, StandardCharsets.UTF_8);
            android.content.SharedPreferences prefs = app.getSharedPreferences("colgram_account_vault", Context.MODE_PRIVATE);
            android.content.SharedPreferences.Editor ed = prefs.edit();
            boolean any = false;
            java.util.regex.Matcher pm = PREF_PRIMITIVE_ELEMENT.matcher(xml);
            while (pm.find()) {
                String type = pm.group(1);
                String key = unescapeXmlEntities(pm.group(2));
                String val = pm.group(3);
                if (key == null || isKeyStoreBoundVaultPrefKey(key)) continue;
                try {
                    if ("int".equals(type)) {
                        ed.putInt(key, Integer.parseInt(val));
                        any = true;
                    } else if ("long".equals(type)) {
                        ed.putLong(key, Long.parseLong(val));
                        any = true;
                    } else if ("boolean".equals(type)) {
                        ed.putBoolean(key, Boolean.parseBoolean(val));
                        any = true;
                    }
                } catch (Throwable ignored) {}
            }
            java.util.regex.Matcher sm = PREF_STRING_ELEMENT.matcher(xml);
            while (sm.find()) {
                String key = unescapeXmlEntities(sm.group(1));
                String val = unescapeXmlEntities(sm.group(2));
                if (key == null || isKeyStoreBoundVaultPrefKey(key)) continue;
                ed.putString(key, val != null ? val : "");
                any = true;
            }
            if (any) {
                ed.commit();
            }
        } catch (Throwable t) {
            Log.w(TAG, "restoreSafeAccountVaultPrefs failed: " + t.getMessage());
        }
    }

    private static void closeAndResetColgramDatabase() {
        try {
            ColgramDatabase.closeAndResetInstanceForReplace();
        } catch (Throwable t) {
            Log.w(TAG, "closeAndResetColgramDatabase failed: " + t.getMessage());
        }
    }

    private static void addFileIfPresent(Map<String, byte[]> entries, String key, File file, int maxBytes) {
        if (file == null || !file.isFile()) return;
        long len = file.length();
        if (len <= 0L || len > maxBytes) return;
        try {
            entries.put(key, readFileBytes(file));
        } catch (Throwable ignored) {}
    }

    private static String writeLocalExternalBackup(Context app, byte[] data) throws Exception {
        String writtenPath = "";
        // Android 10+ (API 29+): MediaStore Documents/ColgramBackup requires ZERO runtime permissions.
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentResolver cr = app.getContentResolver();
                Uri collection = MediaStore.Files.getContentUri("external");
                String relPath = Environment.DIRECTORY_DOCUMENTS + "/" + BACKUP_SUBDIR + "/";
                Uri existing = findMediaStoreBackupUri(cr, collection);
                if (existing != null) {
                    try (OutputStream os = cr.openOutputStream(existing, "wt")) {
                        if (os != null) {
                            os.write(data);
                            os.flush();
                            writtenPath = "Documents/" + BACKUP_SUBDIR + "/" + BACKUP_FILENAME;
                        } else {
                            try { cr.delete(existing, null, null); } catch (Throwable ignored) {}
                            existing = null;
                        }
                    } catch (Throwable overwriteErr) {
                        try { cr.delete(existing, null, null); } catch (Throwable ignored) {}
                        existing = null;
                    }
                }
                if (existing == null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, BACKUP_FILENAME);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
                    Uri inserted = cr.insert(collection, values);
                    if (inserted != null) {
                        try (OutputStream os = cr.openOutputStream(inserted, "w")) {
                            if (os != null) {
                                os.write(data);
                                os.flush();
                                writtenPath = "Documents/" + BACKUP_SUBDIR + "/" + BACKUP_FILENAME;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "MediaStore backup write fallback: " + t.getMessage());
            }
        }

        // Legacy / direct Documents/ColgramBackup path only when MediaStore didn't already persist it
        if (writtenPath.isEmpty()) {
            try {
                File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
                if (docs != null) {
                    File dir = new File(docs, BACKUP_SUBDIR);
                    if (dir.exists() || dir.mkdirs()) {
                        File out = new File(dir, BACKUP_FILENAME);
                        writeAtomic(out, data);
                        writtenPath = out.getAbsolutePath();
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (writtenPath.isEmpty()) {
            throw new IllegalStateException("Не удалось записать копию в Documents/" + BACKUP_SUBDIR);
        }
        return writtenPath;
    }

    private static byte[] readLocalExternalBackup(Context app) {
        // 1. Direct Documents/ColgramBackup file (fast path on Android <=10 or granted storage)
        try {
            File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            if (docs != null) {
                File f = new File(new File(docs, BACKUP_SUBDIR), BACKUP_FILENAME);
                if (f.isFile() && f.canRead() && f.length() > HEADER_LEN) {
                    return readFileBytes(f);
                }
            }
        } catch (Throwable ignored) {}

        // 2. MediaStore query on Android 10+
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentResolver cr = app.getContentResolver();
                Uri collection = MediaStore.Files.getContentUri("external");
                Uri uri = findMediaStoreBackupUri(cr, collection);
                if (uri != null) {
                    return readUriBytes(app, uri);
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Uri findMediaStoreBackupUri(ContentResolver cr, Uri collection) {
        if (Build.VERSION.SDK_INT < 29) return null;
        String[] proj = new String[]{MediaStore.MediaColumns._ID};
        String relWithSlash = Environment.DIRECTORY_DOCUMENTS + "/" + BACKUP_SUBDIR + "/";
        String relNoSlash = Environment.DIRECTORY_DOCUMENTS + "/" + BACKUP_SUBDIR;
        String sel = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND ("
                + MediaStore.MediaColumns.RELATIVE_PATH + "=? OR "
                + MediaStore.MediaColumns.RELATIVE_PATH + "=?)";
        String[] args = new String[]{BACKUP_FILENAME, relWithSlash, relNoSlash};
        try (Cursor c = cr.query(collection, proj, sel, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                return ContentUris.withAppendedId(collection, id);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void notifySystemBackupAgent() {
        try {
            Class<?> agent = Class.forName("org.telegram.messenger.BackupAgent");
            agent.getMethod("requestBackup").invoke(null);
        } catch (Throwable ignored) {}
    }

    private static byte[] readFileBytes(File f) throws Exception {
        long declared = f.length();
        if (declared > MAX_TOTAL_BYTES) {
            throw new SecurityException("Файл копии слишком большой: " + declared);
        }
        if (declared == 0L) {
            return new byte[0];
        }
        try (FileInputStream in = new FileInputStream(f)) {
            if (declared > 0L) {
                int expected = (int) declared;
                byte[] exact = new byte[expected];
                int offset = 0;
                while (offset < expected) {
                    int n = in.read(exact, offset, expected - offset);
                    if (n <= 0) break;
                    offset += n;
                }
                int extra = in.read();
                if (extra < 0) {
                    return offset == expected ? exact : Arrays.copyOf(exact, offset);
                }
                ChunkedByteCollector tail = new ChunkedByteCollector(VAULT_DB_SLAB_BYTES, MAX_TOTAL_BYTES);
                tail.write(exact, 0, offset);
                tail.write(extra);
                byte[] buf = new byte[VAULT_DB_GZIP_BUFFER_BYTES];
                int n;
                while ((n = in.read(buf)) > 0) {
                    tail.write(buf, 0, n);
                }
                return tail.toExactByteArray();
            }
            ChunkedByteCollector collector = new ChunkedByteCollector(VAULT_DB_SLAB_BYTES, MAX_TOTAL_BYTES);
            byte[] buf = new byte[VAULT_DB_GZIP_BUFFER_BYTES];
            int n;
            while ((n = in.read(buf)) > 0) {
                collector.write(buf, 0, n);
            }
            return collector.toExactByteArray();
        } catch (IllegalStateException overflow) {
            throw new SecurityException("Файл копии превышает допустимый лимит");
        }
    }

    private static void writeAtomic(File target, byte[] data) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, target.getName() + ".cgtmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
        } catch (Throwable err) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw err;
        }
        if (!ColgramStorageOptimizer.atomicReplaceFile(tmp, target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("Failed to replace " + target.getName());
        }
    }
}
