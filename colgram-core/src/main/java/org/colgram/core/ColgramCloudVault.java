package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * ColgramCloudVault — Unlimited Telegram Cloud Vault («Бесконечное облако»).
 *
 * Manages a private Telegram cloud channel or Saved Messages vault with:
 * - Streaming SHA-256 deduplication so identical files are never uploaded twice
 * - Instant search & category filtering (photo/video/audio/file) over a compact GZIP TSV index
 * - Automatic local-copy eviction right after verified cloud upload so phone storage stays near 0 MB
 * - Transparent on-demand re-fetch from Telegram cloud when tapped
 *
 * Strictly pure-Java index (never opens Telegram's SQLite databases).
 */
public final class ColgramCloudVault {

    public static final String CAT_ALL = "all";
    public static final String CAT_PHOTO = "photo";
    public static final String CAT_VIDEO = "video";
    public static final String CAT_AUDIO = "audio";
    public static final String CAT_FILE = "file";

    private static final String PREFS_NAME = "colgram_cloud_vault";
    private static final String KEY_VAULT_DIALOG_ID = "vault_dialog_id";
    private static final String KEY_VAULT_TITLE = "vault_title";
    private static final String KEY_AUTO_EVICT = "auto_evict_after_upload";
    private static final String KEY_RECLAIMED_BYTES = "reclaimed_local_bytes";
    private static final String INDEX_FILE_NAME = "colgram_cloud_vault_v1.tsv.gz";
    private static final String PENDING_FILE_NAME = "colgram_cloud_vault_pending_v1.tsv.gz";
    private static final String VAULT_KEYSTORE_ALIAS = "colgram_cloud_vault_index_v1";
    private static final byte[] VAULT_MAGIC_V1 = new byte[]{'C', 'G', 'V', '1'};
    private static final int MAX_VAULT_FILE_BYTES = 32 * 1024 * 1024;
    private static final int GCM_TAG_BITS = 128;

    public static final class VaultItem {
        public final String id;
        public final String fileName;
        public final String mimeType;
        public final String category;
        public final long sizeBytes;
        public final String sha256;
        public final long cloudDialogId;
        public final int cloudMsgId;
        public final long uploadedAtMs;
        public final String localPath;
        public final String tags;
        public final boolean evictedLocally;

        public VaultItem(String id, String fileName, String mimeType, String category,
                         long sizeBytes, String sha256, long cloudDialogId, int cloudMsgId,
                         long uploadedAtMs, String localPath, String tags, boolean evictedLocally) {
            this.id = id != null ? id : "";
            this.fileName = fileName != null ? fileName : "";
            this.mimeType = mimeType != null ? mimeType : "application/octet-stream";
            this.category = normalizeCategory(category, this.fileName, this.mimeType);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.sha256 = sha256 != null ? sha256 : "";
            this.cloudDialogId = cloudDialogId;
            this.cloudMsgId = cloudMsgId;
            this.uploadedAtMs = uploadedAtMs;
            this.localPath = localPath != null ? ColgramStorageIndex.normalizePath(localPath) : "";
            this.tags = tags != null ? tags : "";
            this.evictedLocally = evictedLocally;
        }

        public VaultItem withEvictedLocal() {
            return new VaultItem(id, fileName, mimeType, category, sizeBytes, sha256,
                    cloudDialogId, cloudMsgId, uploadedAtMs, "", tags, true);
        }

        public VaultItem withRestoredLocal(String restoredPath) {
            return new VaultItem(id, fileName, mimeType, category, sizeBytes, sha256,
                    cloudDialogId, cloudMsgId, uploadedAtMs, restoredPath, tags, false);
        }
    }

    public static final class VaultStats {
        public final int itemCount;
        public final long totalCloudBytes;
        public final long localFootprintBytes;
        public final long reclaimedLocalBytes;
        public final long vaultDialogId;
        public final String vaultTitle;
        public final boolean autoEvictEnabled;

        public VaultStats(int itemCount, long totalCloudBytes, long localFootprintBytes,
                          long reclaimedLocalBytes, long vaultDialogId, String vaultTitle,
                          boolean autoEvictEnabled) {
            this.itemCount = itemCount;
            this.totalCloudBytes = totalCloudBytes;
            this.localFootprintBytes = localFootprintBytes;
            this.reclaimedLocalBytes = reclaimedLocalBytes;
            this.vaultDialogId = vaultDialogId;
            this.vaultTitle = vaultTitle;
            this.autoEvictEnabled = autoEvictEnabled;
        }
    }

    public static final class PendingUpload {
        public final String id;
        public final String localPath;
        public final String fileName;
        public final String mimeType;
        public final String category;
        public final long sizeBytes;
        public final String sha256;
        public final long cloudDialogId;
        public final String tags;
        public final long requestedAtMs;
        public final boolean autoEvict;

        public PendingUpload(String id, String localPath, String fileName, String mimeType,
                             String category, long sizeBytes, String sha256, long cloudDialogId,
                             String tags, long requestedAtMs, boolean autoEvict) {
            this.id = id != null ? id : "";
            this.localPath = localPath != null ? ColgramStorageIndex.normalizePath(localPath) : "";
            this.fileName = fileName != null ? fileName : "";
            this.mimeType = mimeType != null ? mimeType : "application/octet-stream";
            this.category = normalizeCategory(category, this.fileName, this.mimeType);
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.sha256 = sha256 != null ? sha256 : "";
            this.cloudDialogId = cloudDialogId;
            this.tags = tags != null ? tags : "";
            this.requestedAtMs = requestedAtMs;
            this.autoEvict = autoEvict;
        }
    }

    public interface CloudUploadDelegate {
        /** Uploads localFile to targetDialogId and returns >0 cloud message ID on success, <=0 on failure. */
        int uploadFile(long targetDialogId, File localFile, String category, String caption);
    }

    public interface UploadCallback {
        void onComplete(boolean success, VaultItem item, long evictedBytes, String message);
    }

    public interface DownloadCallback {
        void onComplete(boolean success, File localFile, String message);
    }

    private static final Object IO_LOCK = new Object();
    public static final int MAX_PENDING_UPLOADS = 4096;
    static final long INDEX_FLUSH_DEBOUNCE_MS = 1_500L;
    private static final ConcurrentHashMap<String, VaultItem> itemsById = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> idBySha256 = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, PendingUpload> pendingByPath = new ConcurrentHashMap<>();
    private static final AtomicLong reclaimedLocalBytes = new AtomicLong(0L);
    private static final AtomicBoolean indexFlushDirty = new AtomicBoolean(false);
    private static final AtomicBoolean pendingFlushDirty = new AtomicBoolean(false);
    private static final AtomicBoolean reclaimedPrefsDirty = new AtomicBoolean(false);
    private static volatile ScheduledFuture<?> scheduledFlushFuture;
    private static final AtomicBoolean cryoFlushHookRegistered = new AtomicBoolean(false);

    private static volatile SharedPreferences prefs;
    private static volatile File indexFile;
    private static volatile File pendingFile;
    private static volatile boolean loaded = false;
    private static volatile long vaultDialogId = 0L; // 0 = Saved Messages (self)
    private static volatile String vaultTitle = "Избранное (Облако)";
    private static volatile boolean autoEvictAfterUpload = true;
    private static volatile CloudUploadDelegate uploadDelegateForTest;

    private ColgramCloudVault() {}

    public static void init(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        synchronized (IO_LOCK) {
            if (prefs == null) {
                SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                vaultDialogId = ColgramConfig.safeGetLong(sp, KEY_VAULT_DIALOG_ID, 0L);
                vaultTitle = ColgramConfig.safeGetString(sp, KEY_VAULT_TITLE, "Избранное (Облако)");
                autoEvictAfterUpload = ColgramConfig.safeGetBoolean(sp, KEY_AUTO_EVICT, true);
                reclaimedLocalBytes.set(Math.max(0L, ColgramConfig.safeGetLong(sp, KEY_RECLAIMED_BYTES, 0L)));
                prefs = sp;
            }
            File vaultDir = new File(app.getFilesDir(), "colgram_vault");
            initDirLocked(vaultDir);
        }
        ensureCryoFlushHookRegistered(app);
    }

    private static void ensureCryoFlushHookRegistered(Context app) {
        if (app != null) {
            ColgramCryoPulse.ensureInitialized(app);
        }
        if (cryoFlushHookRegistered.compareAndSet(false, true)) {
            ColgramCryoPulse.addTierListener((prev, next) -> {
                if (prev != null && next != null && prev.appForeground && !next.appForeground) {
                    flushPendingAsync();
                }
            });
        }
    }

    /** Pure-Java initializer for deterministic JVM tests. */
    public static void initForDirectory(File vaultDir) {
        if (vaultDir == null) return;
        synchronized (IO_LOCK) {
            initDirLocked(vaultDir);
        }
    }

    private static void initDirLocked(File vaultDir) {
        File target = new File(vaultDir, INDEX_FILE_NAME);
        if (loaded && indexFile != null && indexFile.equals(target)) {
            return;
        }
        if (!vaultDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            vaultDir.mkdirs();
        }
        indexFile = target;
        pendingFile = new File(vaultDir, PENDING_FILE_NAME);
        itemsById.clear();
        idBySha256.clear();
        pendingByPath.clear();
        loadLocked(target);
        loadPendingLocked(pendingFile);
        loaded = true;
    }

    public static long getVaultDialogId(Context ctx) {
        init(ctx);
        return vaultDialogId;
    }

    public static String getVaultTitle(Context ctx) {
        init(ctx);
        return vaultTitle != null && !vaultTitle.isEmpty() ? vaultTitle : "Избранное (Облако)";
    }

    public static void setVaultChannel(Context ctx, long dialogId, String title) {
        init(ctx);
        vaultDialogId = dialogId;
        vaultTitle = (title != null && !title.trim().isEmpty())
                ? title.trim()
                : (dialogId == 0L ? "Избранное (Облако)" : "Облачный канал");
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit()
                    .putLong(KEY_VAULT_DIALOG_ID, vaultDialogId)
                    .putString(KEY_VAULT_TITLE, vaultTitle)
                    .apply();
        }
    }

    public static boolean isAutoEvictAfterUpload(Context ctx) {
        init(ctx);
        return autoEvictAfterUpload;
    }

    public static void setAutoEvictAfterUpload(Context ctx, boolean enabled) {
        init(ctx);
        autoEvictAfterUpload = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_AUTO_EVICT, enabled).apply();
        }
    }

    /**
     * Uploads a local file into the user's private Telegram Cloud Vault (Saved Messages or vault channel),
     * deduplicates by SHA-256, indexes metadata, and automatically evicts the local copy when enabled
     * and the upload has received a confirmed server message ID (> 0).
     */
    public static VaultItem uploadAndEvictLocalSync(Context ctx, File localFile,
                                                    String category, String tags,
                                                    CloudUploadDelegate delegate) {
        init(ctx);
        return uploadAndEvictLocalSync(ctx, localFile, category, tags, delegate, autoEvictAfterUpload);
    }

    /**
     * Same as {@link #uploadAndEvictLocalSync(Context, File, String, String, CloudUploadDelegate)},
     * with an explicit per-call {@code autoEvict} flag (never mutates global {@code autoEvictAfterUpload}).
     *
     * When using the asynchronous Telegram uploader ({@code delegate == null}), this queues the upload
     * and records {@link PendingUpload} metadata WITHOUT deleting the local copy or fabricating a fake
     * timestamp message ID. Local eviction happens strictly inside
     * {@link #confirmCloudUploadComplete(Context, String, int, boolean)} once Telegram ACKs a real msgId > 0.
     */
    public static VaultItem uploadAndEvictLocalSync(Context ctx, File localFile,
                                                    String category, String tags,
                                                    CloudUploadDelegate delegate,
                                                    boolean autoEvict) {
        init(ctx);
        if (localFile == null || !localFile.isFile() || localFile.length() <= 0L) {
            return null;
        }
        long size = localFile.length();
        String name = localFile.getName();
        String mime = guessMimeType(name);
        String cat = normalizeCategory(category, name, mime);
        String sha = ColgramStorageOptimizer.computeSha256(localFile);
        long dialogId = resolveEffectiveVaultDialogId(ctx);

        // SHA-256 dedup: if already confirmed in cloud vault, evict local duplicate only if autoEvict requested!
        if (!sha.isEmpty()) {
            String existingId = idBySha256.get(sha);
            if (existingId != null) {
                VaultItem existing = itemsById.get(existingId);
                if (existing != null && existing.cloudMsgId > 0) {
                    if (autoEvict && evictLocalFileSafe(localFile, size, existing.cloudDialogId, existing.cloudMsgId)) {
                        VaultItem evicted = existing.withEvictedLocal();
                        putAndFlush(evicted);
                        return evicted;
                    }
                    return existing;
                }
            }
        }

        CloudUploadDelegate activeDelegate = delegate != null ? delegate : uploadDelegateForTest;
        if (activeDelegate != null) {
            int msgId = activeDelegate.uploadFile(dialogId, localFile, cat, tags);
            if (msgId <= 0) {
                return null;
            }
            boolean evicted = false;
            String storedLocalPath = localFile.getAbsolutePath();
            if (autoEvict && evictLocalFileSafe(localFile, size, dialogId, msgId)) {
                evicted = true;
                storedLocalPath = "";
            }
            String id = UUID.randomUUID().toString();
            VaultItem item = new VaultItem(
                    id, name, mime, cat, size, sha, dialogId, msgId,
                    System.currentTimeMillis(), storedLocalPath, tags, evicted);
            putAndFlush(item);
            return item;
        }

        // Async Telegram upload: record pending metadata and NEVER delete local file before real server ACK!
        queueCloudUploadInternal(dialogId, localFile, name, mime, cat, size, sha, tags, autoEvict);
        return null;
    }

    /** Queues an async Telegram Cloud Vault upload without deleting the local copy prior to server ACK. */
    public static PendingUpload queueCloudUpload(Context ctx, File localFile,
                                                 String category, String tags,
                                                 boolean autoEvict) {
        init(ctx);
        if (localFile == null || !localFile.isFile() || localFile.length() <= 0L) {
            return null;
        }
        long size = localFile.length();
        String name = localFile.getName();
        String mime = guessMimeType(name);
        String cat = normalizeCategory(category, name, mime);
        String sha = ColgramStorageOptimizer.computeSha256(localFile);
        long dialogId = resolveEffectiveVaultDialogId(ctx);
        return queueCloudUploadInternal(dialogId, localFile, name, mime, cat, size, sha, tags, autoEvict);
    }

    private static PendingUpload queueCloudUploadInternal(long dialogId, File localFile, String name,
                                                          String mime, String cat, long size,
                                                          String sha, String tags, boolean autoEvict) {
        String normPath = ColgramStorageIndex.normalizePath(localFile);
        if (normPath.isEmpty()) return null;
        PendingUpload pending = new PendingUpload(
                UUID.randomUUID().toString(), normPath, name, mime, cat,
                size, sha, dialogId, tags, System.currentTimeMillis(), autoEvict);
        if (!dispatchTelegramCloudUpload(dialogId, localFile, cat, tags)) {
            return null;
        }
        recordPendingUpload(pending);
        return pending;
    }

    private static void recordPendingUpload(PendingUpload pending) {
        if (pending == null || pending.localPath.isEmpty()) return;
        if (pendingByPath.size() >= MAX_PENDING_UPLOADS) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<String, PendingUpload> e : pendingByPath.entrySet()) {
                PendingUpload p = e.getValue();
                if (p != null && p.requestedAtMs < oldestTs) {
                    oldestTs = p.requestedAtMs;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != null) {
                pendingByPath.remove(oldestKey);
            }
        }
        pendingByPath.put(pending.localPath, pending);
        scheduleOrFlushPending();
    }

    /** Records a pending upload directly into the persistent pending manifest (for queue persistence & tests). */
    public static PendingUpload recordPendingUploadForPersistence(Context ctx, File localFile,
                                                                  String category, String tags,
                                                                  long cloudDialogId, boolean autoEvict) {
        init(ctx);
        if (localFile == null || !localFile.isFile() || localFile.length() <= 0L) return null;
        String normPath = ColgramStorageIndex.normalizePath(localFile);
        if (normPath.isEmpty()) return null;
        String name = localFile.getName();
        String mime = guessMimeType(name);
        String cat = normalizeCategory(category, name, mime);
        String sha = ColgramStorageOptimizer.computeSha256(localFile);
        long resolvedDid = cloudDialogId != 0L ? cloudDialogId : resolveEffectiveVaultDialogId(ctx);
        PendingUpload pending = new PendingUpload(
                UUID.randomUUID().toString(), normPath, name, mime, cat,
                localFile.length(), sha, resolvedDid, tags, System.currentTimeMillis(), autoEvict);
        recordPendingUpload(pending);
        return pending;
    }

    public static List<PendingUpload> listPendingUploads(Context ctx) {
        init(ctx);
        List<PendingUpload> out = new ArrayList<>(pendingByPath.values());
        out.sort((a, b) -> Long.compare(a.requestedAtMs, b.requestedAtMs));
        return out;
    }

    public static boolean removePendingUpload(Context ctx, String localPath) {
        init(ctx);
        if (localPath == null || localPath.isEmpty()) return false;
        PendingUpload removed = pendingByPath.remove(ColgramStorageIndex.normalizePath(localPath));
        if (removed != null) {
            scheduleOrFlushPending();
            return true;
        }
        return false;
    }

    public static void flushPending() {
        synchronized (IO_LOCK) {
            pendingFlushDirty.set(false);
            if (pendingFile == null) return;
            savePendingLocked(pendingFile);
        }
    }

    private static boolean shouldBatchFlushAsync() {
        // On real Android with initialized SharedPreferences (production), coalesce rapid bursts into a 1.5s
        // GZIP batch write; on headless JVM unit tests (initForDirectory with prefs == null), flush synchronously
        // so immediate resetForTest() + reload assertions remain 100% deterministic.
        return prefs != null;
    }

    private static void scheduleDebouncedFlush() {
        synchronized (IO_LOCK) {
            ScheduledFuture<?> existing = scheduledFlushFuture;
            if (existing != null && !existing.isDone()) {
                return;
            }
            scheduledFlushFuture = ColgramCryoPulse.scheduleHousekeeping(
                    ColgramCloudVault::flushAllDirtySync, INDEX_FLUSH_DEBOUNCE_MS);
        }
    }

    private static void scheduleOrFlushIndex() {
        if (shouldBatchFlushAsync()) {
            indexFlushDirty.set(true);
            scheduleDebouncedFlush();
        } else {
            flush();
        }
    }

    private static void scheduleOrFlushPending() {
        if (shouldBatchFlushAsync()) {
            pendingFlushDirty.set(true);
            scheduleDebouncedFlush();
        } else {
            flushPending();
        }
    }

    /** Immediately flushes any debounced index/pending GZIP & reclaimed-bytes updates off the caller thread. */
    public static void flushPendingAsync() {
        if (!indexFlushDirty.get() && !pendingFlushDirty.get() && !reclaimedPrefsDirty.get()) {
            return;
        }
        ColgramCryoPulse.executeHousekeeping(ColgramCloudVault::flushAllDirtySync);
    }

    /** Synchronous flush of any debounced index, pending manifest, and reclaimed-bytes counter. */
    public static void flushAllDirtySync() {
        synchronized (IO_LOCK) {
            ScheduledFuture<?> existing = scheduledFlushFuture;
            if (existing != null) {
                existing.cancel(false);
                scheduledFlushFuture = null;
            }
            if (indexFlushDirty.compareAndSet(true, false) && indexFile != null) {
                saveLocked(indexFile);
            }
            if (pendingFlushDirty.compareAndSet(true, false) && pendingFile != null) {
                savePendingLocked(pendingFile);
            }
            if (reclaimedPrefsDirty.compareAndSet(true, false)) {
                SharedPreferences sp = prefs;
                if (sp != null) {
                    sp.edit().putLong(KEY_RECLAIMED_BYTES, reclaimedLocalBytes.get()).apply();
                }
            }
        }
    }

    /**
     * Completes a pending Cloud Vault upload strictly AFTER Telegram delivers a real server ACK
     * ({@code realMsgId > 0}). Local eviction occurs ONLY here and only when {@code autoEvict} is true.
     */
    public static VaultItem confirmCloudUploadComplete(Context ctx, String localPath,
                                                       int realMsgId, boolean autoEvict) {
        if (realMsgId <= 0 || localPath == null || localPath.isEmpty()) {
            return null;
        }
        init(ctx);
        String normPath = ColgramStorageIndex.normalizePath(localPath);
        PendingUpload pending = pendingByPath.remove(normPath);
        if (pending != null) {
            scheduleOrFlushPending();
        }
        File f = new File(localPath);

        String id;
        String name;
        String mime;
        String cat;
        long size;
        String sha;
        long dialogId;
        String tags;
        if (pending != null) {
            id = pending.id.isEmpty() ? UUID.randomUUID().toString() : pending.id;
            name = pending.fileName;
            mime = pending.mimeType;
            cat = pending.category;
            size = pending.sizeBytes > 0L ? pending.sizeBytes : (f.isFile() ? f.length() : 0L);
            sha = pending.sha256;
            dialogId = pending.cloudDialogId != 0L ? pending.cloudDialogId : resolveEffectiveVaultDialogId(ctx);
            tags = pending.tags;
        } else {
            if (!f.isFile()) {
                return null;
            }
            id = UUID.randomUUID().toString();
            name = f.getName();
            mime = guessMimeType(name);
            cat = normalizeCategory(null, name, mime);
            size = f.length();
            sha = ColgramStorageOptimizer.computeSha256(f);
            dialogId = resolveEffectiveVaultDialogId(ctx);
            tags = "";
        }

        // Reuse existing confirmed vault entry on SHA-256 match while optionally evicting local copy.
        if (!sha.isEmpty()) {
            String existingId = idBySha256.get(sha);
            if (existingId != null) {
                VaultItem existing = itemsById.get(existingId);
                if (existing != null && existing.cloudMsgId > 0) {
                    if (autoEvict && f.isFile() && evictLocalFileSafe(f, size, existing.cloudDialogId, existing.cloudMsgId)) {
                        VaultItem evicted = existing.withEvictedLocal();
                        putAndFlush(evicted);
                        return evicted;
                    }
                    return existing;
                }
            }
        }

        boolean evicted = false;
        String storedLocalPath = f.getAbsolutePath();
        if (autoEvict && f.isFile() && evictLocalFileSafe(f, size, dialogId, realMsgId)) {
            evicted = true;
            storedLocalPath = "";
        }
        VaultItem item = new VaultItem(
                id, name, mime, cat, size, sha, dialogId, realMsgId,
                System.currentTimeMillis(), storedLocalPath, tags, evicted);
        putAndFlush(item);
        return item;
    }

    public static PendingUpload getPendingUpload(String localPath) {
        if (localPath == null || localPath.isEmpty()) return null;
        return pendingByPath.get(ColgramStorageIndex.normalizePath(localPath));
    }

    public static int getPendingUploadCount() {
        return pendingByPath.size();
    }

    public static void uploadToCloudAndEvictLocal(Context ctx, final File localFile,
                                                  final String category, final String tags,
                                                  final UploadCallback cb) {
        init(ctx);
        uploadToCloudAndEvictLocal(ctx, localFile, category, tags, autoEvictAfterUpload, cb);
    }

    public static void uploadToCloudAndEvictLocal(Context ctx, final File localFile,
                                                  final String category, final String tags,
                                                  final boolean autoEvict,
                                                  final UploadCallback cb) {
        final Context app = ctx != null && ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        ColgramOptimizer.scheduleAfterStartup(() -> {
            long beforeLen = (localFile != null && localFile.isFile()) ? localFile.length() : 0L;
            CloudUploadDelegate testDel = uploadDelegateForTest;
            if (testDel != null) {
                VaultItem item = uploadAndEvictLocalSync(app, localFile, category, tags, testDel, autoEvict);
                long evicted = (item != null && item.evictedLocally) ? beforeLen : 0L;
                if (cb != null) {
                    cb.onComplete(item != null, item, evicted,
                            item != null ? "Сохранено в облако Telegram" : "Не удалось загрузить в облако");
                }
                return;
            }
            PendingUpload pending = queueCloudUpload(app, localFile, category, tags, autoEvict);
            if (cb != null) {
                cb.onComplete(pending != null, null, 0L,
                        pending != null
                                ? "Отправка в облако Telegram запущена (локальный файл сохранён до подтверждения)"
                                : "Не удалось запустить загрузку в облако");
            }
        });
    }

    /** Records an already-uploaded cloud vault message and optionally evicts its local copy. */
    public static VaultItem indexCloudMessage(Context ctx, long dialogId, int msgId,
                                              String fileName, String mimeType, String category,
                                              long sizeBytes, String sha256, String localPath,
                                              String tags, boolean evictLocalIfSafe) {
        init(ctx);
        if (msgId <= 0) return null;
        boolean evicted = (localPath == null || localPath.isEmpty());
        String finalLocal = localPath != null ? localPath : "";
        if (evictLocalIfSafe && autoEvictAfterUpload && !finalLocal.isEmpty()) {
            File f = new File(finalLocal);
            if (f.isFile() && evictLocalFileSafe(f, sizeBytes > 0L ? sizeBytes : f.length(), dialogId, msgId)) {
                evicted = true;
                finalLocal = "";
            }
        }
        String id = UUID.randomUUID().toString();
        VaultItem item = new VaultItem(
                id, fileName, mimeType, category, sizeBytes, sha256,
                dialogId, msgId, System.currentTimeMillis(), finalLocal, tags, evicted);
        putAndFlush(item);
        return item;
    }

    /** Instant case-insensitive search across fileName, tags, mimeType, and category (newest first). */
    public static List<VaultItem> search(Context ctx, String query, String categoryFilter) {
        init(ctx);
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        String cat = categoryFilter != null ? categoryFilter.trim().toLowerCase(Locale.ROOT) : CAT_ALL;
        List<VaultItem> out = new ArrayList<>();
        for (VaultItem item : itemsById.values()) {
            if (item == null) continue;
            if (!cat.isEmpty() && !CAT_ALL.equals(cat) && !cat.equals(item.category)) continue;
            if (!q.isEmpty()) {
                boolean match = item.fileName.toLowerCase(Locale.ROOT).contains(q)
                        || item.tags.toLowerCase(Locale.ROOT).contains(q)
                        || item.mimeType.toLowerCase(Locale.ROOT).contains(q)
                        || item.category.contains(q);
                if (!match) continue;
            }
            out.add(item);
        }
        Collections.sort(out, new Comparator<VaultItem>() {
            @Override
            public int compare(VaultItem a, VaultItem b) {
                return Long.compare(b.uploadedAtMs, a.uploadedAtMs);
            }
        });
        return out;
    }

    public static List<VaultItem> listItems(Context ctx, String categoryFilter, int limit) {
        List<VaultItem> all = search(ctx, "", categoryFilter);
        if (limit > 0 && all.size() > limit) {
            return new ArrayList<>(all.subList(0, limit));
        }
        return all;
    }

    public static VaultItem getItem(Context ctx, String id) {
        init(ctx);
        if (id == null || id.isEmpty()) return null;
        return itemsById.get(id);
    }

    public static boolean removeItem(Context ctx, String id) {
        init(ctx);
        if (id == null || id.isEmpty()) return false;
        VaultItem removed = itemsById.remove(id);
        if (removed == null) return false;
        if (!removed.sha256.isEmpty()) {
            idBySha256.remove(removed.sha256, id);
        }
        scheduleOrFlushIndex();
        return true;
    }

    /** Immediately evicts local copies of every item already safely uploaded to the Telegram cloud vault. */
    public static long evictAllUploadedLocalCopies(Context ctx) {
        init(ctx);
        long freed = 0L;
        boolean changed = false;
        for (Map.Entry<String, VaultItem> entry : itemsById.entrySet()) {
            VaultItem item = entry.getValue();
            if (item == null || item.cloudMsgId <= 0 || item.localPath.isEmpty()) continue;
            File f = new File(item.localPath);
            if (ColgramInfiniteStorage.isAntiDeletePinned(f)) continue;
            if (!f.isFile()) {
                itemsById.put(item.id, item.withEvictedLocal());
                changed = true;
                continue;
            }
            long len = f.length();
            if (evictLocalFileSafe(f, len, item.cloudDialogId, item.cloudMsgId)) {
                freed += len;
                itemsById.put(item.id, item.withEvictedLocal());
                changed = true;
            }
        }
        if (changed) scheduleOrFlushIndex();
        return freed;
    }

    public static VaultStats getStats(Context ctx) {
        init(ctx);
        int count = 0;
        long cloudBytes = 0L;
        long localBytes = 0L;
        for (VaultItem item : itemsById.values()) {
            if (item == null) continue;
            count++;
            cloudBytes += item.sizeBytes;
            if (!item.localPath.isEmpty()) {
                File f = new File(item.localPath);
                if (f.isFile()) localBytes += f.length();
            }
        }
        return new VaultStats(
                count, cloudBytes, localBytes, reclaimedLocalBytes.get(),
                vaultDialogId, getVaultTitle(ctx), autoEvictAfterUpload);
    }

    public static String formatSummary(Context ctx) {
        VaultStats s = getStats(ctx);
        if (s.itemCount <= 0) {
            return "Облако: ∞ · 0 файлов в сейфе (локально 0 МБ)";
        }
        return "В облаке: " + s.itemCount + " (" + ColgramStorageCapEnforcer.formatSize(s.totalCloudBytes)
                + ") · Локально: " + ColgramStorageCapEnforcer.formatSize(s.localFootprintBytes);
    }

    private static boolean evictLocalFileSafe(File file, long expectedBytes, long cloudDialogId, int cloudMsgId) {
        if (file == null || !file.isFile()) return false;
        // Never delete protected DB/keys/settings files
        String lower = file.getName().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".db") || lower.endsWith(".key") || lower.endsWith(".keystore")
                || lower.endsWith(".sqlite")) {
            return false;
        }
        long len = Math.max(expectedBytes, file.length());
        if (file.delete()) {
            ColgramStorageIndex.markDehydrated(file, len, cloudDialogId, cloudMsgId, "");
            ColgramStorageCapEnforcer.onFileDeleted(file, len);
            long totalReclaimed = reclaimedLocalBytes.addAndGet(len);
            SharedPreferences sp = prefs;
            if (sp != null) {
                reclaimedPrefsDirty.set(true);
                scheduleDebouncedFlush();
            }
            return true;
        }
        return false;
    }

    private static long resolveEffectiveVaultDialogId(Context ctx) {
        if (vaultDialogId != 0L) return vaultDialogId;
        try {
            Class<?> uc = Class.forName("org.telegram.messenger.UserConfig");
            int acc = uc.getField("selectedAccount").getInt(null);
            Object inst = uc.getMethod("getInstance", int.class).invoke(null, acc);
            Object uid = uc.getMethod("getClientUserId").invoke(inst);
            if (uid instanceof Long && ((Long) uid) > 0L) {
                return (Long) uid;
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private static boolean dispatchTelegramCloudUpload(long dialogId, File file, String category, String caption) {
        if (dialogId == 0L || file == null || !file.isFile()) return false;
        try {
            Class<?> uc = Class.forName("org.telegram.messenger.UserConfig");
            int acc = uc.getField("selectedAccount").getInt(null);
            Class<?> aiClass = Class.forName("org.telegram.messenger.AccountInstance");
            Object accountInstance = aiClass.getMethod("getInstance", int.class).invoke(null, acc);
            if (accountInstance == null) return false;
            Class<?> smh = Class.forName("org.telegram.messenger.SendMessagesHelper");
            java.util.ArrayList<String> paths = new java.util.ArrayList<>(1);
            paths.add(file.getAbsolutePath());
            java.util.ArrayList<String> origs = new java.util.ArrayList<>(1);
            origs.add(file.getName());
            String mime = guessMimeType(file.getName());

            java.lang.reflect.Method targetMethod = resolvePrepareSendingDocumentsMethod(smh, aiClass);
            if (targetMethod == null) return false;
            targetMethod.invoke(null,
                    accountInstance, paths, origs, null, caption, mime, dialogId,
                    null, null, null, null, null, true, 0, null, null, 0L, false, 0L);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static java.lang.reflect.Method resolvePrepareSendingDocumentsMethod(Class<?> smhClass, Class<?> accountInstanceClass) {
        if (smhClass == null || accountInstanceClass == null) return null;
        java.lang.reflect.Method charSeqFallback = null;
        for (java.lang.reflect.Method m : smhClass.getMethods()) {
            if (!"prepareSendingDocuments".equals(m.getName())) continue;
            if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 19) continue;
            if (!p[0].isAssignableFrom(accountInstanceClass)) continue;
            if (p[1] != java.util.ArrayList.class || p[2] != java.util.ArrayList.class || p[3] != java.util.ArrayList.class) {
                continue;
            }
            if (p[5] != String.class || p[6] != long.class) continue;
            if (p[12] != boolean.class || p[13] != int.class) continue;
            if (p[16] != long.class || p[17] != boolean.class || p[18] != long.class) continue;
            if (p[4] == String.class) {
                return m;
            }
            if (p[4] == CharSequence.class) {
                charSeqFallback = m;
            }
        }
        return charSeqFallback;
    }

    private static void putAndFlush(VaultItem item) {
        if (item == null || item.id.isEmpty()) return;
        itemsById.put(item.id, item);
        if (!item.sha256.isEmpty()) {
            idBySha256.put(item.sha256, item.id);
        }
        scheduleOrFlushIndex();
    }

    public static void flush() {
        synchronized (IO_LOCK) {
            indexFlushDirty.set(false);
            if (indexFile == null) return;
            saveLocked(indexFile);
            if (reclaimedPrefsDirty.compareAndSet(true, false)) {
                SharedPreferences sp = prefs;
                if (sp != null) {
                    sp.edit().putLong(KEY_RECLAIMED_BYTES, reclaimedLocalBytes.get()).apply();
                }
            }
        }
    }

    private static boolean hasVaultMagic(byte[] raw) {
        return raw != null && raw.length >= 5
                && raw[0] == VAULT_MAGIC_V1[0]
                && raw[1] == VAULT_MAGIC_V1[1]
                && raw[2] == VAULT_MAGIC_V1[2]
                && raw[3] == VAULT_MAGIC_V1[3];
    }

    private static boolean hasGzipMagic(byte[] raw) {
        return raw != null && raw.length >= 2
                && (raw[0] & 0xFF) == 0x1F
                && (raw[1] & 0xFF) == 0x8B;
    }

    private static SecretKey getOrCreateVaultKey() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(VAULT_KEYSTORE_ALIAS)) {
                Key existing = ks.getKey(VAULT_KEYSTORE_ALIAS, null);
                if (existing instanceof SecretKey) {
                    return (SecretKey) existing;
                }
            }
            if (Build.VERSION.SDK_INT >= 23) {
                KeyGenerator kg = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                kg.init(new KeyGenParameterSpec.Builder(
                        VAULT_KEYSTORE_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build());
                return kg.generateKey();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static byte[] encryptWithKey(byte[] plain, SecretKey key) {
        if (plain == null || key == null) return null;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = c.getIV();
            if (iv == null || iv.length < 12 || iv.length > 16) {
                return null;
            }
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[VAULT_MAGIC_V1.length + 1 + iv.length + ct.length];
            System.arraycopy(VAULT_MAGIC_V1, 0, out, 0, VAULT_MAGIC_V1.length);
            out[VAULT_MAGIC_V1.length] = (byte) iv.length;
            System.arraycopy(iv, 0, out, VAULT_MAGIC_V1.length + 1, iv.length);
            System.arraycopy(ct, 0, out, VAULT_MAGIC_V1.length + 1 + iv.length, ct.length);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static byte[] decryptWithKey(byte[] blob, SecretKey key) {
        if (!hasVaultMagic(blob) || key == null) return null;
        try {
            int ivLen = blob[VAULT_MAGIC_V1.length] & 0xFF;
            int headerLen = VAULT_MAGIC_V1.length + 1;
            if (ivLen < 12 || ivLen > 16 || headerLen + ivLen >= blob.length) {
                return null;
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, blob, headerLen, ivLen));
            return c.doFinal(blob, headerLen + ivLen, blob.length - headerLen - ivLen);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readFileBytesBounded(File file) {
        if (file == null || !file.isFile()) return null;
        long len = file.length();
        if (len <= 0L || len > MAX_VAULT_FILE_BYTES) return null;
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(len, 65536L))) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = fis.read(buf)) != -1) {
                total += n;
                if (total > MAX_VAULT_FILE_BYTES) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] decodeVaultGzipLocked(File file, boolean[] legacyPlaintextOut) {
        legacyPlaintextOut[0] = false;
        byte[] raw = readFileBytesBounded(file);
        if (raw == null || raw.length == 0) return null;
        if (hasVaultMagic(raw)) {
            SecretKey key = getOrCreateVaultKey();
            if (key == null) return null;
            return decryptWithKey(raw, key);
        }
        if (hasGzipMagic(raw)) {
            legacyPlaintextOut[0] = true;
            return raw;
        }
        return null;
    }

    private static void writeVaultGzipLocked(File file, byte[] gzipBytes) {
        if (file == null || gzipBytes == null) return;
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        SecretKey key = getOrCreateVaultKey();
        byte[] payload;
        if (key != null) {
            payload = encryptWithKey(gzipBytes, key);
            if (payload == null) {
                // Never downgrade to plaintext when AndroidKeyStore key is available.
                return;
            }
        } else {
            // Pure-JVM fallback only when AndroidKeyStore is unavailable.
            payload = gzipBytes;
        }
        File tmp = new File(file.getAbsolutePath() + ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(payload);
                fos.flush();
            }
            ColgramStorageOptimizer.atomicReplaceFile(tmp, file);
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void loadLocked(File file) {
        if (file == null || !file.isFile()) return;
        boolean[] legacyPlaintext = new boolean[]{false};
        byte[] gzipBytes = decodeVaultGzipLocked(file, legacyPlaintext);
        if (gzipBytes == null) return;
        boolean sawValidHeader = false;
        boolean loadedAny = false;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new GZIPInputStream(new ByteArrayInputStream(gzipBytes)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (line.charAt(0) == '#') {
                    if (line.startsWith("#colgram_cloud_vault_v1")) sawValidHeader = true;
                    continue;
                }
                String[] parts = line.split("\t", -1);
                if (parts.length < 12) continue;
                VaultItem item = new VaultItem(
                        parts[0], parts[1], parts[2], parts[3],
                        parseLongSafe(parts[4], 0L), parts[5],
                        parseLongSafe(parts[6], 0L), (int) parseLongSafe(parts[7], 0L),
                        parseLongSafe(parts[8], 0L), parts[9], parts[10], "1".equals(parts[11]));
                if (!item.id.isEmpty()) {
                    itemsById.put(item.id, item);
                    if (!item.sha256.isEmpty()) idBySha256.put(item.sha256, item.id);
                    loadedAny = true;
                }
            }
        } catch (Throwable ignored) {
            return;
        }
        // Transparently migrate legacy plaintext GZIP index to AES-256-GCM at rest when KeyStore is available.
        if (legacyPlaintext[0] && (sawValidHeader || loadedAny) && getOrCreateVaultKey() != null) {
            saveLocked(file);
        }
    }

    private static void saveLocked(File file) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (BufferedWriter bw = new BufferedWriter(
                    new OutputStreamWriter(new GZIPOutputStream(bos), StandardCharsets.UTF_8))) {
                bw.write("#colgram_cloud_vault_v1\n");
                for (VaultItem it : itemsById.values()) {
                    if (it == null || it.id.isEmpty()) continue;
                    bw.write(cleanField(it.id)); bw.write('\t');
                    bw.write(cleanField(it.fileName)); bw.write('\t');
                    bw.write(cleanField(it.mimeType)); bw.write('\t');
                    bw.write(cleanField(it.category)); bw.write('\t');
                    bw.write(Long.toString(it.sizeBytes)); bw.write('\t');
                    bw.write(cleanField(it.sha256)); bw.write('\t');
                    bw.write(Long.toString(it.cloudDialogId)); bw.write('\t');
                    bw.write(Integer.toString(it.cloudMsgId)); bw.write('\t');
                    bw.write(Long.toString(it.uploadedAtMs)); bw.write('\t');
                    bw.write(cleanField(it.localPath)); bw.write('\t');
                    bw.write(cleanField(it.tags)); bw.write('\t');
                    bw.write(it.evictedLocally ? "1" : "0");
                    bw.write('\n');
                }
                bw.flush();
            }
            writeVaultGzipLocked(file, bos.toByteArray());
        } catch (Throwable ignored) {}
    }

    private static void loadPendingLocked(File file) {
        if (file == null || !file.isFile()) return;
        boolean[] legacyPlaintext = new boolean[]{false};
        byte[] gzipBytes = decodeVaultGzipLocked(file, legacyPlaintext);
        if (gzipBytes == null) return;
        boolean sawValidHeader = false;
        boolean loadedAny = false;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new GZIPInputStream(new ByteArrayInputStream(gzipBytes)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (line.charAt(0) == '#') {
                    if (line.startsWith("#colgram_cloud_vault_pending_v1")) sawValidHeader = true;
                    continue;
                }
                String[] p = line.split("\t", -1);
                if (p.length < 11) continue;
                PendingUpload pu = new PendingUpload(
                        p[0], p[1], p[2], p[3], p[4],
                        parseLongSafe(p[5], 0L), p[6],
                        parseLongSafe(p[7], 0L), p[8],
                        parseLongSafe(p[9], 0L), "1".equals(p[10]));
                if (!pu.localPath.isEmpty()) {
                    pendingByPath.put(pu.localPath, pu);
                    loadedAny = true;
                }
            }
        } catch (Throwable ignored) {
            return;
        }
        if (legacyPlaintext[0] && (sawValidHeader || loadedAny) && getOrCreateVaultKey() != null) {
            savePendingLocked(file);
        }
    }

    private static void savePendingLocked(File file) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (BufferedWriter bw = new BufferedWriter(
                    new OutputStreamWriter(new GZIPOutputStream(bos), StandardCharsets.UTF_8))) {
                bw.write("#colgram_cloud_vault_pending_v1\n");
                for (PendingUpload pu : pendingByPath.values()) {
                    if (pu == null || pu.localPath.isEmpty()) continue;
                    bw.write(cleanField(pu.id)); bw.write('\t');
                    bw.write(cleanField(pu.localPath)); bw.write('\t');
                    bw.write(cleanField(pu.fileName)); bw.write('\t');
                    bw.write(cleanField(pu.mimeType)); bw.write('\t');
                    bw.write(cleanField(pu.category)); bw.write('\t');
                    bw.write(Long.toString(pu.sizeBytes)); bw.write('\t');
                    bw.write(cleanField(pu.sha256)); bw.write('\t');
                    bw.write(Long.toString(pu.cloudDialogId)); bw.write('\t');
                    bw.write(cleanField(pu.tags)); bw.write('\t');
                    bw.write(Long.toString(pu.requestedAtMs)); bw.write('\t');
                    bw.write(pu.autoEvict ? "1" : "0");
                    bw.write('\n');
                }
                bw.flush();
            }
            writeVaultGzipLocked(file, bos.toByteArray());
        } catch (Throwable ignored) {}
    }

    private static String cleanField(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private static long parseLongSafe(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static String normalizeCategory(String category, String fileName, String mime) {
        if (category != null) {
            String c = category.trim().toLowerCase(Locale.ROOT);
            if (CAT_PHOTO.equals(c) || CAT_VIDEO.equals(c) || CAT_AUDIO.equals(c) || CAT_FILE.equals(c)) {
                return c;
            }
        }
        String m = mime != null ? mime.toLowerCase(Locale.ROOT) : "";
        String n = fileName != null ? fileName.toLowerCase(Locale.ROOT) : "";
        if (m.startsWith("image/") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".png") || n.endsWith(".webp")) return CAT_PHOTO;
        if (m.startsWith("video/") || n.endsWith(".mp4") || n.endsWith(".mkv")
                || n.endsWith(".mov") || n.endsWith(".webm")) return CAT_VIDEO;
        if (m.startsWith("audio/") || n.endsWith(".mp3") || n.endsWith(".ogg")
                || n.endsWith(".opus") || n.endsWith(".m4a") || n.endsWith(".wav")) return CAT_AUDIO;
        return CAT_FILE;
    }

    private static String guessMimeType(String fileName) {
        if (fileName == null) return "application/octet-stream";
        String n = fileName.toLowerCase(Locale.ROOT);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".ogg") || n.endsWith(".opus")) return "audio/ogg";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    static void setUploadDelegateForTest(CloudUploadDelegate delegate) {
        uploadDelegateForTest = delegate;
    }

    public static void resetForTest() {
        synchronized (IO_LOCK) {
            ScheduledFuture<?> existing = scheduledFlushFuture;
            if (existing != null) {
                existing.cancel(false);
                scheduledFlushFuture = null;
            }
            if (indexFlushDirty.compareAndSet(true, false) && indexFile != null) {
                saveLocked(indexFile);
            }
            if (pendingFlushDirty.compareAndSet(true, false) && pendingFile != null) {
                savePendingLocked(pendingFile);
            }
            reclaimedPrefsDirty.set(false);
            prefs = null;
            indexFile = null;
            pendingFile = null;
            loaded = false;
            vaultDialogId = 0L;
            vaultTitle = "Избранное (Облако)";
            autoEvictAfterUpload = true;
            uploadDelegateForTest = null;
            reclaimedLocalBytes.set(0L);
            itemsById.clear();
            idBySha256.clear();
            pendingByPath.clear();
        }
    }
}
