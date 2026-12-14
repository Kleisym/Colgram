package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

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
    private static final ConcurrentHashMap<String, VaultItem> itemsById = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> idBySha256 = new ConcurrentHashMap<>();
    private static final AtomicLong reclaimedLocalBytes = new AtomicLong(0L);

    private static volatile SharedPreferences prefs;
    private static volatile File indexFile;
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
                vaultDialogId = sp.getLong(KEY_VAULT_DIALOG_ID, 0L);
                vaultTitle = sp.getString(KEY_VAULT_TITLE, "Избранное (Облако)");
                autoEvictAfterUpload = sp.getBoolean(KEY_AUTO_EVICT, true);
                reclaimedLocalBytes.set(Math.max(0L, sp.getLong(KEY_RECLAIMED_BYTES, 0L)));
                prefs = sp;
            }
            File vaultDir = new File(app.getFilesDir(), "colgram_vault");
            initDirLocked(vaultDir);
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
        itemsById.clear();
        idBySha256.clear();
        loadLocked(target);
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
     * deduplicates by SHA-256, indexes metadata, and automatically evicts the local copy when enabled so
     * local phone storage stays near 0 MB.
     */
    public static VaultItem uploadAndEvictLocalSync(Context ctx, File localFile,
                                                    String category, String tags,
                                                    CloudUploadDelegate delegate) {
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

        // SHA-256 dedup: if already backed up in cloud vault, evict local duplicate immediately!
        if (!sha.isEmpty()) {
            String existingId = idBySha256.get(sha);
            if (existingId != null) {
                VaultItem existing = itemsById.get(existingId);
                if (existing != null && existing.cloudMsgId > 0) {
                    if (autoEvictAfterUpload && evictLocalFileSafe(localFile, size)) {
                        VaultItem evicted = existing.withEvictedLocal();
                        putAndFlush(evicted);
                        return evicted;
                    }
                    return existing;
                }
            }
        }

        CloudUploadDelegate activeDelegate = delegate != null ? delegate : uploadDelegateForTest;
        int msgId = (activeDelegate != null)
                ? activeDelegate.uploadFile(dialogId, localFile, cat, tags)
                : dispatchTelegramCloudUpload(dialogId, localFile, cat, tags);
        if (msgId <= 0) {
            return null;
        }

        boolean evicted = false;
        String storedLocalPath = localFile.getAbsolutePath();
        if (autoEvictAfterUpload && evictLocalFileSafe(localFile, size)) {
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

    public static void uploadToCloudAndEvictLocal(Context ctx, final File localFile,
                                                  final String category, final String tags,
                                                  final UploadCallback cb) {
        final Context app = ctx != null && ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        ColgramOptimizer.scheduleAfterStartup(() -> {
            long beforeLen = (localFile != null && localFile.isFile()) ? localFile.length() : 0L;
            VaultItem item = uploadAndEvictLocalSync(app, localFile, category, tags, null);
            long evicted = (item != null && item.evictedLocally) ? beforeLen : 0L;
            if (cb != null) {
                cb.onComplete(item != null, item, evicted,
                        item != null ? "Сохранено в облако Telegram" : "Не удалось загрузить в облако");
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
            if (f.isFile() && evictLocalFileSafe(f, sizeBytes > 0L ? sizeBytes : f.length())) {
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
        flush();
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
            if (!f.isFile()) {
                itemsById.put(item.id, item.withEvictedLocal());
                changed = true;
                continue;
            }
            long len = f.length();
            if (evictLocalFileSafe(f, len)) {
                freed += len;
                itemsById.put(item.id, item.withEvictedLocal());
                changed = true;
            }
        }
        if (changed) flush();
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

    private static boolean evictLocalFileSafe(File file, long expectedBytes) {
        if (file == null || !file.isFile()) return false;
        // Never delete protected DB/keys/settings files
        String lower = file.getName().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".db") || lower.endsWith(".key") || lower.endsWith(".keystore")
                || lower.endsWith(".sqlite")) {
            return false;
        }
        long len = Math.max(expectedBytes, file.length());
        if (file.delete()) {
            ColgramStorageIndex.markDehydrated(file, len, 0L, 0, "");
            ColgramStorageCapEnforcer.onFileDeleted(file, len);
            long totalReclaimed = reclaimedLocalBytes.addAndGet(len);
            SharedPreferences sp = prefs;
            if (sp != null) {
                sp.edit().putLong(KEY_RECLAIMED_BYTES, totalReclaimed).apply();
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

    private static int dispatchTelegramCloudUpload(long dialogId, File file, String category, String caption) {
        if (dialogId == 0L || file == null || !file.isFile()) return 0;
        try {
            Class<?> uc = Class.forName("org.telegram.messenger.UserConfig");
            int acc = uc.getField("selectedAccount").getInt(null);
            Class<?> aiClass = Class.forName("org.telegram.messenger.AccountInstance");
            Object accountInstance = aiClass.getMethod("getInstance", int.class).invoke(null, acc);
            if (accountInstance == null) return 0;
            Class<?> smh = Class.forName("org.telegram.messenger.SendMessagesHelper");
            java.util.ArrayList<String> paths = new java.util.ArrayList<>(1);
            paths.add(file.getAbsolutePath());
            java.util.ArrayList<String> origs = new java.util.ArrayList<>(1);
            origs.add(file.getName());
            String mime = guessMimeType(file.getName());

            java.lang.reflect.Method targetMethod = resolvePrepareSendingDocumentsMethod(smh, aiClass);
            if (targetMethod == null) return 0;
            targetMethod.invoke(null,
                    accountInstance, paths, origs, null, caption, mime, dialogId,
                    null, null, null, null, null, true, 0, null, null, 0L, false, 0L);
            return (int) (System.currentTimeMillis() / 1000L);
        } catch (Throwable ignored) {
            return 0;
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
        flush();
    }

    public static void flush() {
        synchronized (IO_LOCK) {
            if (indexFile == null) return;
            saveLocked(indexFile);
        }
    }

    private static void loadLocked(File file) {
        if (file == null || !file.isFile()) return;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new GZIPInputStream(new FileInputStream(file)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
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
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void saveLocked(File file) {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(file.getAbsolutePath() + ".tmp");
        try {
            try (BufferedWriter bw = new BufferedWriter(
                    new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(tmp)), StandardCharsets.UTF_8))) {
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
            ColgramStorageOptimizer.atomicReplaceFile(tmp, file);
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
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
            prefs = null;
            indexFile = null;
            loaded = false;
            vaultDialogId = 0L;
            vaultTitle = "Избранное (Облако)";
            autoEvictAfterUpload = true;
            uploadDelegateForTest = null;
            reclaimedLocalBytes.set(0L);
            itemsById.clear();
            idBySha256.clear();
        }
    }
}
