package org.colgram.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * ColgramInfiniteStorage — Unified facade for «Бесконечное хранилище»:
 *
 * 1. Smart Zero-Bloat Local Cache: configurable tight ceilings (128 / 256 / 512 MB / 1 GB),
 *    automatic .tmp/.temp/.preload partial purge, LRU auto-trim with instant transparent
 *    cloud re-fetch stubs (ColgramStorageIndex + ColgramStorageCapEnforcer).
 * 2. Anti-Delete Pin / Eviction Lock: every media file pinned for an anti-deleted / view-once /
 *    TTL message is permanently exempt from LRU cache trimming, eligible for automatic Cloud Vault
 *    backup, and cleanly releasable per-dialog via {@link #unpinAntiDeleteDialog(Context, long)}
 *    or {@link #unpinAntiDeleteMessages(Context, long, Collection)}.
 * 3. Unlimited Telegram Cloud Vault ({@link ColgramCloudVault}): unlimited Saved Messages / private
 *    cloud channel storage with automatic local-copy eviction after cloud upload.
 */
public final class ColgramInfiniteStorage {

    public static final int[] CAP_PRESETS_MB = new int[]{128, 256, 512, 1024};

    private static final String PINS_FILE_NAME = "colgram_antidelete_pins_v1.tsv.gz";

    public static final class AntiDeletePin {
        public final String normalizedPath;
        public final long dialogId;
        public final int messageId;
        public final long pinnedAtMs;

        public AntiDeletePin(String normalizedPath, long dialogId, int messageId, long pinnedAtMs) {
            this.normalizedPath = normalizedPath;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.pinnedAtMs = pinnedAtMs;
        }
    }

    public interface CleanCallback {
        void onComplete(long freedBytes, long remainingLocalBytes, String summary);
    }

    private static final Object PIN_LOCK = new Object();
    private static final ConcurrentHashMap<String, AntiDeletePin> pinnedByPath = new ConcurrentHashMap<>();
    private static volatile File pinsFile;
    private static volatile boolean pinsLoaded = false;

    private ColgramInfiniteStorage() {}

    public static void initPins(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        initPinsForDirectory(new File(app.getFilesDir(), "colgram_vault"));
    }

    /** Pure-Java initializer for deterministic JVM unit tests. */
    public static void initPinsForDirectory(File dir) {
        if (dir == null) return;
        synchronized (PIN_LOCK) {
            File target = new File(dir, PINS_FILE_NAME);
            if (pinsLoaded && pinsFile != null && pinsFile.equals(target)) {
                return;
            }
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            pinsFile = target;
            pinnedByPath.clear();
            loadPinsLocked(target);
            pinsLoaded = true;
        }
    }

    public static boolean isEnabled(Context ctx) {
        if (ctx != null) {
            ColgramConfig.init(ctx);
            ColgramShieldConfig.init(ctx);
        }
        return ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled();
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        ColgramStorageCapEnforcer.setSingularInfiniteModeEnabled(ctx, enabled);
    }

    public static int[] getCapPresetsMb() {
        return CAP_PRESETS_MB.clone();
    }

    public static int getLocalCacheCapMb(Context ctx) {
        if (ctx != null) ColgramShieldConfig.init(ctx);
        return ColgramShieldConfig.getStorageHardCapMb();
    }

    public static void setLocalCacheCapMb(Context ctx, int capMb) {
        if (ctx == null) return;
        int safeMb = capMb <= 0 ? 0 : Math.max(64, capMb);
        ColgramUnlimitedMemory.applyStorageCap(ctx, safeMb);
    }

    public static String formatCapLabel(int capMb) {
        if (capMb <= 0) return "Без лимита";
        if (capMb >= 1024 && (capMb % 1024) == 0) return (capMb / 1024) + " ГБ";
        return capMb + " МБ";
    }

    public static long getLocalCacheUsedBytes(Context ctx) {
        long tracked = ColgramStorageCapEnforcer.getTrackedCacheBytes();
        if (tracked >= 0L) return tracked;
        if (ctx == null) return 0L;
        return ColgramStorageCapEnforcer.getVirtualStorageStats(ctx).physicalBytes;
    }

    public static long getCloudDehydratedBytes(Context ctx) {
        if (ctx != null) {
            try { ColgramStorageIndex.init(ctx.getFilesDir()); } catch (Throwable ignored) {}
        }
        long dehydrated = ColgramStorageIndex.getTotalDehydratedBytes();
        long vault = ColgramCloudVault.getStats(ctx).totalCloudBytes;
        return dehydrated + vault;
    }

    // ---- Anti-Delete Pin / Eviction Lock + Bulk Dialog Unpin ----

    public static void pinAntiDeleteMedia(Context ctx, long dialogId, int messageId, File mediaFile) {
        if (mediaFile == null) return;
        pinAntiDeleteMedia(ctx, dialogId, messageId, mediaFile.getAbsolutePath());
    }

    public static void pinAntiDeleteMedia(Context ctx, long dialogId, int messageId, String path) {
        if (ctx != null) initPins(ctx);
        String norm = ColgramStorageIndex.normalizePath(path);
        if (norm.isEmpty()) return;
        pinnedByPath.put(norm, new AntiDeletePin(norm, dialogId, messageId, System.currentTimeMillis()));
        flushPins();
    }

    public static boolean isAntiDeletePinned(File file) {
        if (file == null) return false;
        return isAntiDeletePinned(file.getAbsolutePath());
    }

    public static boolean isAntiDeletePinned(String path) {
        if (path == null || path.isEmpty() || pinnedByPath.isEmpty()) return false;
        String norm = ColgramStorageIndex.normalizePath(path);
        return !norm.isEmpty() && pinnedByPath.containsKey(norm);
    }

    public static int getPinnedAntiDeleteCount(Context ctx) {
        if (ctx != null) initPins(ctx);
        return pinnedByPath.size();
    }

    public static long getPinnedAntiDeleteBytes(Context ctx) {
        if (ctx != null) initPins(ctx);
        long total = 0L;
        for (String path : pinnedByPath.keySet()) {
            File f = new File(path);
            if (f.isFile()) total += f.length();
        }
        return total;
    }

    public static List<String> getPinnedAntiDeletePathsForDialog(Context ctx, long dialogId) {
        if (ctx != null) initPins(ctx);
        List<String> out = new ArrayList<>();
        if (dialogId == 0L) return out;
        for (AntiDeletePin pin : pinnedByPath.values()) {
            if (pin != null && sameDialogId(pin.dialogId, dialogId)) {
                out.add(pin.normalizedPath);
            }
        }
        return out;
    }

    /**
     * Releases all Anti-Delete media pins belonging to {@code dialogId} and safely deletes any
     * dedicated anti-delete media archive copies (media_history / colgram_preserved / shadow_previews)
     * for that dialog without touching real non-deleted messages or other dialogs.
     *
     * @return number of anti-delete media pins released for {@code dialogId}
     */
    public static int unpinAntiDeleteDialog(Context ctx, long dialogId) {
        return unpinAntiDeleteMessages(ctx, dialogId, null);
    }

    /**
     * Releases Anti-Delete media pins for specific {@code messageIds} (or all messages in
     * {@code dialogId} when {@code messageIds == null}) and cleans dedicated anti-delete archive copies.
     *
     * @return number of anti-delete media pins released
     */
    public static int unpinAntiDeleteMessages(Context ctx, long dialogId, Collection<Integer> messageIds) {
        if (ctx != null) initPins(ctx);
        if (dialogId == 0L) return 0;
        Set<Integer> filterIds = (messageIds != null && !messageIds.isEmpty())
                ? new HashSet<>(messageIds) : null;
        List<AntiDeletePin> toRemove = new ArrayList<>();
        for (AntiDeletePin pin : pinnedByPath.values()) {
            if (pin == null || !sameDialogId(pin.dialogId, dialogId)) continue;
            if (filterIds != null && !filterIds.contains(pin.messageId)) continue;
            toRemove.add(pin);
        }
        if (toRemove.isEmpty()) {
            return 0;
        }
        List<String> clearedMediaPaths = new ArrayList<>();
        for (AntiDeletePin pin : toRemove) {
            pinnedByPath.remove(pin.normalizedPath, pin);
            File f = new File(pin.normalizedPath);
            String lower = pin.normalizedPath.toLowerCase(Locale.ROOT);
            boolean dedicatedArchiveCopy = lower.contains("/media_history/")
                    || lower.contains("/colgram_preserved/")
                    || lower.contains("/shadow_previews/");
            if (dedicatedArchiveCopy && f.isFile()) {
                long len = f.length();
                if (f.delete()) {
                    ColgramStorageCapEnforcer.onFileDeleted(f, len);
                    clearedMediaPaths.add(pin.normalizedPath);
                }
            }
            ColgramStorageIndex.removeEntry(pin.normalizedPath);
        }
        flushPins();
        if (ctx != null && !clearedMediaPaths.isEmpty()) {
            try {
                ColgramDatabase db = ColgramDatabase.getInstance(ctx);
                if (db != null) db.clearMediaRevisionLocalPaths(clearedMediaPaths);
            } catch (Throwable ignored) {}
        }
        return toRemove.size();
    }

    /**
     * Backs up pinned Anti-Delete media into the private Cloud Vault so even if the user later
     * switches phones or clears storage, anti-deleted media remains safely archived in the cloud.
     * Local pinned copies are NEVER deleted by this backup pass unless explicitly unpinned.
     */
    public static int backupPinnedAntiDeleteToCloudVault(Context ctx, ColgramCloudVault.CloudUploadDelegate delegate) {
        if (ctx != null) {
            initPins(ctx);
            ColgramCloudVault.init(ctx);
        }
        int backedUp = 0;
        boolean prevAutoEvict = ColgramCloudVault.isAutoEvictAfterUpload(ctx);
        try {
            if (ctx != null) ColgramCloudVault.setAutoEvictAfterUpload(ctx, false);
            for (AntiDeletePin pin : pinnedByPath.values()) {
                if (pin == null) continue;
                File f = new File(pin.normalizedPath);
                if (!f.isFile() || f.length() <= 0L) continue;
                String tag = "antidelete dialog:" + pin.dialogId + " msg:" + pin.messageId;
                ColgramCloudVault.VaultItem uploaded = ColgramCloudVault.uploadAndEvictLocalSync(
                        ctx, f, null, tag, delegate);
                if (uploaded != null) backedUp++;
            }
        } finally {
            if (ctx != null) ColgramCloudVault.setAutoEvictAfterUpload(ctx, prevAutoEvict);
        }
        return backedUp;
    }

    private static boolean sameDialogId(long a, long b) {
        if (a == b) return true;
        // Handle channelId vs negative -1000000000000L - channelId Telegram dialog_id normalization
        long normA = normalizeChannelDialogId(a);
        long normB = normalizeChannelDialogId(b);
        return normA != 0L && normA == normB;
    }

    private static long normalizeChannelDialogId(long dialogId) {
        if (dialogId <= -1_000_000_000_000L) {
            return -(dialogId + 1_000_000_000_000L);
        }
        return dialogId;
    }

    /** Immediately purges .tmp/.temp/.preload partials + runs LRU trim down to the configured cap. */
    public static ColgramStorageCapEnforcer.EnforcementReport purgeTempAndTrimNow(Context ctx) {
        if (ctx == null) return new ColgramStorageCapEnforcer.EnforcementReport();
        initPins(ctx);
        ColgramCloudVault.evictAllUploadedLocalCopies(ctx);
        return ColgramStorageCapEnforcer.runSingularVacuumNow(ctx);
    }

    public static void purgeTempAndTrimNowAsync(Context ctx, final CleanCallback cb) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        ColgramOptimizer.scheduleAfterStartup(() -> {
            initPins(app);
            long vaultEvicted = ColgramCloudVault.evictAllUploadedLocalCopies(app);
            ColgramStorageCapEnforcer.EnforcementReport rep = ColgramStorageCapEnforcer.runSingularVacuumNow(app);
            long freed = vaultEvicted
                    + Math.max(0L, rep.phaseAReclaimedBytes)
                    + Math.max(0L, rep.phaseBCompressedSavedBytes)
                    + Math.max(0L, rep.phaseCEvictedBytes)
                    + Math.max(0L, rep.shadowPreviewsEvictedBytes);
            final long remaining = Math.max(0L, rep.bytesAfter);
            final String summary = formatSettingsSubtitle(app);
            if (cb != null) {
                try {
                    new Handler(Looper.getMainLooper()).post(() -> cb.onComplete(freed, remaining, summary));
                } catch (Throwable ignored) {
                    cb.onComplete(freed, remaining, summary);
                }
            }
        });
    }

    /** Purges stray .tmp / .temp / .preload / .cgtmp files directly inside given roots (pure-Java). */
    public static long purgePartialTempFiles(List<File> roots) {
        if (roots == null || roots.isEmpty()) return 0L;
        long reclaimed = 0L;
        for (File root : roots) {
            reclaimed += purgeTempRecursive(root, 0);
        }
        return reclaimed;
    }

    private static long purgeTempRecursive(File dir, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 8) return 0L;
        if (ColgramStorageCapEnforcer.isProtectedDirectoryName(dir.getName())) return 0L;
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long reclaimed = 0L;
        for (File f : children) {
            if (f == null) continue;
            if (f.isDirectory()) {
                reclaimed += purgeTempRecursive(f, depth + 1);
            } else {
                if (isAntiDeletePinned(f)) continue;
                String lower = f.getName().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".tmp") || lower.endsWith(".temp")
                        || lower.endsWith(".preload") || lower.endsWith(".cgtmp")
                        || lower.endsWith(".cglink")) {
                    long len = f.length();
                    if (f.delete()) {
                        reclaimed += len;
                        ColgramStorageIndex.removeEntry(f.getAbsolutePath());
                    }
                }
            }
        }
        return reclaimed;
    }

    public static String formatSettingsSubtitle(Context ctx) {
        return ColgramStorageCapEnforcer.formatSingularSettingsSubtitle(ctx);
    }

    public static String formatCloudVaultSubtitle(Context ctx) {
        return ColgramCloudVault.formatSummary(ctx);
    }

    private static void flushPins() {
        synchronized (PIN_LOCK) {
            if (pinsFile == null) return;
            File tmp = new File(pinsFile.getAbsolutePath() + ".tmp");
            try {
                File parent = pinsFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (BufferedWriter bw = new BufferedWriter(
                        new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(tmp)), StandardCharsets.UTF_8))) {
                    bw.write("#colgram_antidelete_pins_v1\n");
                    for (Map.Entry<String, AntiDeletePin> e : pinnedByPath.entrySet()) {
                        AntiDeletePin pin = e.getValue();
                        if (pin == null || pin.normalizedPath.isEmpty()) continue;
                        bw.write(pin.normalizedPath.replace('\t', ' ').replace('\n', ' ').replace('\r', ' '));
                        bw.write('\t');
                        bw.write(Long.toString(pin.dialogId));
                        bw.write('\t');
                        bw.write(Integer.toString(pin.messageId));
                        bw.write('\t');
                        bw.write(Long.toString(pin.pinnedAtMs));
                        bw.write('\n');
                    }
                    bw.flush();
                }
                ColgramStorageOptimizer.atomicReplaceFile(tmp, pinsFile);
            } catch (Throwable ignored) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void loadPinsLocked(File file) {
        if (file == null || !file.isFile()) return;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new GZIPInputStream(new FileInputStream(file)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] p = line.split("\t", -1);
                if (p.length < 4) continue;
                String path = ColgramStorageIndex.normalizePath(p[0]);
                if (path.isEmpty()) continue;
                try {
                    long did = Long.parseLong(p[1].trim());
                    int mid = Integer.parseInt(p[2].trim());
                    long ts = Long.parseLong(p[3].trim());
                    pinnedByPath.put(path, new AntiDeletePin(path, did, mid, ts));
                } catch (NumberFormatException ignored) {
                    // Skip malformed pin line without discarding remaining valid pins.
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void resetForTest() {
        synchronized (PIN_LOCK) {
            pinnedByPath.clear();
            pinsFile = null;
            pinsLoaded = false;
        }
    }
}
