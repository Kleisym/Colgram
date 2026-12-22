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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Deflater;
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

    public static final int[] CAP_PRESETS_MB = new int[]{128, 256, 512, 1024, 1536, 2048, 0};
    public static final long AUTO_PIN_MAX_AGE_MS = 7L * 24L * 3600_000L;
    public static final long AUTO_PIN_MAX_BUDGET_BYTES = 256L * 1024L * 1024L;
    public static final long AUTO_PIN_LOW_DISK_FLOOR_BYTES = 512L * 1024L * 1024L;
    public static final long PIN_FLUSH_DEBOUNCE_MS = 30_000L;
    public static final long LOW_DISK_CACHE_TTL_MS = 30_000L;

    private static final String PINS_FILE_NAME = "colgram_antidelete_pins_v1.tsv.gz";

    public static final class AntiDeletePin {
        public final int account;
        public final String normalizedPath;
        public final long dialogId;
        public final int messageId;
        public final long pinnedAtMs;
        public final boolean permanent;
        public final long sizeBytes;

        public AntiDeletePin(String normalizedPath, long dialogId, int messageId, long pinnedAtMs) {
            this(0, normalizedPath, dialogId, messageId, pinnedAtMs, false, 0L);
        }

        public AntiDeletePin(String normalizedPath, long dialogId, int messageId, long pinnedAtMs,
                             boolean permanent, long sizeBytes) {
            this(0, normalizedPath, dialogId, messageId, pinnedAtMs, permanent, sizeBytes);
        }

        public AntiDeletePin(int account, String normalizedPath, long dialogId, int messageId, long pinnedAtMs,
                             boolean permanent, long sizeBytes) {
            this.account = normAccount(account);
            this.normalizedPath = normalizedPath;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.pinnedAtMs = pinnedAtMs;
            this.permanent = permanent;
            this.sizeBytes = Math.max(0L, sizeBytes);
        }

        public AntiDeletePin asPermanent(long knownSizeBytes) {
            long sz = knownSizeBytes > 0L ? knownSizeBytes : this.sizeBytes;
            return new AntiDeletePin(account, normalizedPath, dialogId, messageId, pinnedAtMs, true, sz);
        }
    }

    public interface CleanCallback {
        void onComplete(long freedBytes, long remainingLocalBytes, String summary);
    }

    private static final Object PIN_LOCK = new Object();
    private static final ConcurrentHashMap<String, AntiDeletePin> pinnedByPath = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Set<String>> pinnedPathsByDialogBucket = new ConcurrentHashMap<>();
    private static final AtomicBoolean pinsDirty = new AtomicBoolean(false);
    private static final AtomicBoolean pinFlushScheduled = new AtomicBoolean(false);
    private static volatile ScheduledFuture<?> pendingPinFlushFuture;
    private static volatile ScheduledExecutorService pinFlushExecutor;
    private static volatile File pinsFile;
    private static volatile boolean pinsLoaded = false;
    private static volatile long testAvailableDiskBytesOverride = -1L;
    private static volatile boolean cachedLowDiskBreached = false;
    private static volatile long cachedLowDiskCheckedAtMs = 0L;

    /** Canonical dialog bucket key so Bot-API (-100...), negative channelId, and +channelId share one bucket. */
    private static long canonicalDialogBucketKey(long dialogId) {
        if (dialogId == 0L) return 0L;
        if (ColgramHookHandler.isEncryptedDialogId(dialogId)) {
            return dialogId;
        }
        long norm = normalizeChannelDialogId(dialogId);
        if (norm == Long.MIN_VALUE) return norm;
        return Math.abs(norm);
    }

    private static void indexPinPath(AntiDeletePin pin) {
        if (pin == null || pin.dialogId == 0L || pin.normalizedPath == null || pin.normalizedPath.isEmpty()) return;
        long bucket = canonicalDialogBucketKey(pin.dialogId);
        pinnedPathsByDialogBucket
                .computeIfAbsent(bucket, k -> ConcurrentHashMap.newKeySet())
                .add(pin.normalizedPath);
    }

    private static void unindexPinPath(AntiDeletePin pin) {
        if (pin == null || pin.dialogId == 0L || pin.normalizedPath == null || pin.normalizedPath.isEmpty()) return;
        long bucket = canonicalDialogBucketKey(pin.dialogId);
        Set<String> set = pinnedPathsByDialogBucket.get(bucket);
        if (set != null) {
            set.remove(pin.normalizedPath);
            if (set.isEmpty()) {
                pinnedPathsByDialogBucket.remove(bucket, set);
            }
        }
    }

    private static void putPinWithIndex(String norm, AntiDeletePin next) {
        AntiDeletePin prev = pinnedByPath.put(norm, next);
        if (prev != null && canonicalDialogBucketKey(prev.dialogId) != canonicalDialogBucketKey(next.dialogId)) {
            unindexPinPath(prev);
        }
        indexPinPath(next);
    }

    private static boolean removePinWithIndex(String norm, AntiDeletePin expected) {
        boolean removed = pinnedByPath.remove(norm, expected);
        if (removed) {
            unindexPinPath(expected);
        }
        return removed;
    }

    private static int normAccount(int account) {
        return account >= 0 && account < 16 ? account : 0;
    }

    private static boolean sameAccount(int pinAccount, int filterAccount) {
        return filterAccount < 0 || pinAccount == normAccount(filterAccount);
    }

    /** Pure-JVM test helper to simulate available disk space for the StatFs safety floor. */
    public static void setAvailableDiskBytesForTest(long availableBytes) {
        testAvailableDiskBytesOverride = availableBytes;
        cachedLowDiskCheckedAtMs = 0L;
    }

    /** Returns true when available flash space has dropped below {@link #AUTO_PIN_LOW_DISK_FLOOR_BYTES} (30s TTL cache). */
    public static boolean isLowDiskFloorBreached() {
        long override = testAvailableDiskBytesOverride;
        if (override >= 0L) {
            return override < AUTO_PIN_LOW_DISK_FLOOR_BYTES;
        }
        long now = System.currentTimeMillis();
        long checkedAt = cachedLowDiskCheckedAtMs;
        if (checkedAt > 0L && now >= checkedAt && (now - checkedAt) < LOW_DISK_CACHE_TTL_MS) {
            return cachedLowDiskBreached;
        }
        File pf = pinsFile;
        File probe = (pf != null && pf.getParentFile() != null) ? pf.getParentFile() : pf;
        if (probe == null || !probe.exists()) {
            cachedLowDiskBreached = false;
            cachedLowDiskCheckedAtMs = now;
            return false;
        }
        boolean breached = false;
        try {
            android.os.StatFs stat = new android.os.StatFs(probe.getAbsolutePath());
            long avail = stat.getAvailableBytes();
            breached = avail > 0L && avail < AUTO_PIN_LOW_DISK_FLOOR_BYTES;
        } catch (Throwable ignored) {
            breached = false;
        }
        cachedLowDiskBreached = breached;
        cachedLowDiskCheckedAtMs = now;
        return breached;
    }

    private static ScheduledExecutorService getPinFlushExecutor() {
        ScheduledExecutorService ex = pinFlushExecutor;
        if (ex == null || ex.isShutdown()) {
            synchronized (PIN_LOCK) {
                ex = pinFlushExecutor;
                if (ex == null || ex.isShutdown()) {
                    ScheduledThreadPoolExecutor ste = new ScheduledThreadPoolExecutor(1, r -> {
                        Thread t = new Thread(() -> {
                            try {
                                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                            } catch (Throwable ignored) {}
                            r.run();
                        }, "colgram-pin-flush");
                        t.setDaemon(true);
                        return t;
                    });
                    ste.setKeepAliveTime(30L, TimeUnit.SECONDS);
                    ste.allowCoreThreadTimeOut(true);
                    ste.setRemoveOnCancelPolicy(true);
                    ex = ste;
                    pinFlushExecutor = ex;
                }
            }
        }
        return ex;
    }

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
            pinnedPathsByDialogBucket.clear();
            cachedLowDiskCheckedAtMs = 0L;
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
        pinAntiDeleteMedia(ctx, 0, dialogId, messageId, mediaFile);
    }

    public static void pinAntiDeleteMedia(Context ctx, int account, long dialogId, int messageId, File mediaFile) {
        if (mediaFile == null) return;
        pinAntiDeleteMedia(ctx, account, dialogId, messageId, mediaFile.getAbsolutePath(), false, safeFileLength(mediaFile));
    }

    public static void pinAntiDeleteMedia(Context ctx, long dialogId, int messageId, String path) {
        pinAntiDeleteMedia(ctx, 0, dialogId, messageId, path, false, 0L);
    }

    public static void pinAntiDeleteMedia(Context ctx, int account, long dialogId, int messageId, String path) {
        pinAntiDeleteMedia(ctx, account, dialogId, messageId, path, false, 0L);
    }

    public static void pinAntiDeleteMedia(String path, boolean permanent) {
        pinAntiDeleteMedia(null, 0, 0L, 0, path, permanent, 0L);
    }

    public static void pinAntiDeleteMedia(Context ctx, long dialogId, int messageId, String path, boolean permanent) {
        pinAntiDeleteMedia(ctx, 0, dialogId, messageId, path, permanent, 0L);
    }

    public static void pinAntiDeleteMedia(Context ctx, int account, long dialogId, int messageId, String path, boolean permanent) {
        pinAntiDeleteMedia(ctx, account, dialogId, messageId, path, permanent, 0L);
    }

    private static void pinAntiDeleteMedia(Context ctx, int account, long dialogId, int messageId, String path,
                                             boolean permanent, long knownSizeBytes) {
        if (ctx != null) initPins(ctx);
        String norm = ColgramStorageIndex.normalizePath(path);
        if (norm.isEmpty()) return;
        AntiDeletePin existing = pinnedByPath.get(norm);
        int finalAcc = account >= 0 ? normAccount(account) : (existing != null ? existing.account : 0);
        boolean finalPermanent = permanent || (existing != null && existing.permanent);
        long finalDid = dialogId != 0L ? dialogId : (existing != null ? existing.dialogId : 0L);
        int finalMid = messageId != 0 ? messageId : (existing != null ? existing.messageId : 0);
        long finalSize = knownSizeBytes > 0L ? knownSizeBytes : (existing != null ? existing.sizeBytes : 0L);
        putPinWithIndex(norm, new AntiDeletePin(
                finalAcc, norm, finalDid, finalMid, System.currentTimeMillis(), finalPermanent, finalSize));
        schedulePinFlush();
    }

    /** Promotes actually-deleted media (including groups/channels) into a permanent pin exempt from 7d/256 MB auto-pin pruning. */
    public static void promoteDeletedMediaToPermanentPin(String path) {
        promoteDeletedMediaToPermanentPin(null, 0, 0L, 0, path);
    }

    public static void promoteDeletedMediaToPermanentPin(Context ctx, long dialogId, int messageId, String path) {
        promoteDeletedMediaToPermanentPin(ctx, 0, dialogId, messageId, path);
    }

    public static void promoteDeletedMediaToPermanentPin(Context ctx, int account, long dialogId, int messageId, String path) {
        if (ctx != null) initPins(ctx);
        String norm = ColgramStorageIndex.normalizePath(path);
        if (norm.isEmpty()) return;
        AntiDeletePin existing = pinnedByPath.get(norm);
        int finalAcc = account >= 0 ? normAccount(account) : (existing != null ? existing.account : 0);
        long size = existing != null ? existing.sizeBytes : 0L;
        if (size <= 0L) {
            size = safeFileLength(new File(norm));
        }
        if (existing != null) {
            if (existing.permanent && existing.account == finalAcc
                    && (dialogId == 0L || existing.dialogId == dialogId)
                    && (messageId == 0 || existing.messageId == messageId)) {
                return;
            }
            long finalDid = dialogId != 0L ? dialogId : existing.dialogId;
            int finalMid = messageId != 0 ? messageId : existing.messageId;
            putPinWithIndex(norm, new AntiDeletePin(finalAcc, norm, finalDid, finalMid, existing.pinnedAtMs, true, size));
        } else {
            putPinWithIndex(norm, new AntiDeletePin(finalAcc, norm, dialogId, messageId, System.currentTimeMillis(), true, size));
        }
        schedulePinFlush();
    }

    /**
     * Upgrades all existing non-permanent auto-pins matching {@code (dialogId, messageId)} to
     * permanent pins (safe across restarts or after {@code LIVE_MEDIA_SNAPSHOTS} eviction).
     */
    public static int promotePinnedMessageToPermanent(Context ctx, long dialogId, int messageId) {
        return promotePinnedMessageToPermanent(ctx, -1, dialogId, messageId);
    }

    public static int promotePinnedMessageToPermanent(Context ctx, int account, long dialogId, int messageId) {
        if (ctx != null) initPins(ctx);
        if (dialogId == 0L || messageId == 0
                || (messageId < 0 && !ColgramHookHandler.isEncryptedDialogId(dialogId))
                || pinnedByPath.isEmpty()) return 0;
        Set<String> bucketPaths = pinnedPathsByDialogBucket.get(canonicalDialogBucketKey(dialogId));
        if (bucketPaths == null || bucketPaths.isEmpty()) return 0;
        int promoted = 0;
        for (String path : bucketPaths) {
            AntiDeletePin pin = pinnedByPath.get(path);
            if (pin == null || pin.permanent) continue;
            if (!sameAccount(pin.account, account) || !sameDialogId(pin.dialogId, dialogId) || pin.messageId != messageId) continue;
            long sz = pin.sizeBytes > 0L ? pin.sizeBytes : safeFileLength(new File(pin.normalizedPath));
            if (pinnedByPath.replace(pin.normalizedPath, pin, pin.asPermanent(sz))) {
                promoted++;
            }
        }
        if (promoted > 0) {
            schedulePinFlush();
        }
        return promoted;
    }

    /**
     * Batch-upgrades existing non-permanent auto-pins matching {@code dialogId} and any id in
     * {@code messageIds} in O(dialog pins) via the secondary dialog index.
     */
    public static int promotePinnedMessagesToPermanent(Context ctx, long dialogId, Collection<Integer> messageIds) {
        return promotePinnedMessagesToPermanent(ctx, -1, dialogId, messageIds);
    }

    public static int promotePinnedMessagesToPermanent(Context ctx, int account, long dialogId, Collection<Integer> messageIds) {
        if (ctx != null) initPins(ctx);
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty() || pinnedByPath.isEmpty()) return 0;
        Set<String> bucketPaths = pinnedPathsByDialogBucket.get(canonicalDialogBucketKey(dialogId));
        if (bucketPaths == null || bucketPaths.isEmpty()) return 0;
        Set<Integer> filterIds = (messageIds instanceof Set) ? (Set<Integer>) messageIds : new HashSet<>(messageIds);
        int promoted = 0;
        for (String path : bucketPaths) {
            AntiDeletePin pin = pinnedByPath.get(path);
            if (pin == null || pin.permanent) continue;
            if (!sameAccount(pin.account, account) || !sameDialogId(pin.dialogId, dialogId) || !filterIds.contains(pin.messageId)) continue;
            long sz = pin.sizeBytes > 0L ? pin.sizeBytes : safeFileLength(new File(pin.normalizedPath));
            if (pinnedByPath.replace(pin.normalizedPath, pin, pin.asPermanent(sz))) {
                promoted++;
            }
        }
        if (promoted > 0) {
            schedulePinFlush();
        }
        return promoted;
    }

    /** Upgrades all existing non-permanent auto-pins belonging to {@code dialogId} to permanent pins. */
    public static int promotePinnedDialogToPermanent(Context ctx, long dialogId) {
        return promotePinnedDialogToPermanent(ctx, -1, dialogId);
    }

    public static int promotePinnedDialogToPermanent(Context ctx, int account, long dialogId) {
        if (ctx != null) initPins(ctx);
        if (dialogId == 0L || pinnedByPath.isEmpty()) return 0;
        Set<String> bucketPaths = pinnedPathsByDialogBucket.get(canonicalDialogBucketKey(dialogId));
        if (bucketPaths == null || bucketPaths.isEmpty()) return 0;
        int promoted = 0;
        for (String path : bucketPaths) {
            AntiDeletePin pin = pinnedByPath.get(path);
            if (pin == null || pin.permanent) continue;
            if (!sameAccount(pin.account, account) || !sameDialogId(pin.dialogId, dialogId)) continue;
            long sz = pin.sizeBytes > 0L ? pin.sizeBytes : safeFileLength(new File(pin.normalizedPath));
            if (pinnedByPath.replace(pin.normalizedPath, pin, pin.asPermanent(sz))) {
                promoted++;
            }
        }
        if (promoted > 0) {
            schedulePinFlush();
        }
        return promoted;
    }

    public static boolean isPermanentAntiDeletePin(String path) {
        if (path == null || path.isEmpty() || pinnedByPath.isEmpty()) return false;
        String norm = ColgramStorageIndex.normalizePath(path);
        AntiDeletePin pin = !norm.isEmpty() ? pinnedByPath.get(norm) : null;
        return pin != null && pin.permanent;
    }

    public static boolean isAntiDeletePinned(File file) {
        if (file == null) return false;
        return isAntiDeletePinned(file.getAbsolutePath());
    }

    public static boolean isAntiDeletePinned(String path) {
        if (path == null || path.isEmpty() || pinnedByPath.isEmpty()) return false;
        String norm = ColgramStorageIndex.normalizePath(path);
        if (norm.isEmpty()) return false;
        AntiDeletePin pin = pinnedByPath.get(norm);
        if (pin == null) return false;
        if (pin.permanent) {
            return true;
        }
        if (!ColgramConfig.isAutoPinNeverExpire() || isLowDiskFloorBreached()) {
            if (pin.pinnedAtMs > 0L && (System.currentTimeMillis() - pin.pinnedAtMs) > AUTO_PIN_MAX_AGE_MS) {
                return false;
            }
        }
        return true;
    }

    /**
     * Prunes non-permanent auto-pinned PM media older than {@link #AUTO_PIN_MAX_AGE_MS} (7d) or
     * exceeding {@link #AUTO_PIN_MAX_BUDGET_BYTES} (256 MB) oldest-first when auto-pin expiry is
     * enabled ({@code !ColgramConfig.isAutoPinNeverExpire()}) or when available flash space falls
     * below {@link #AUTO_PIN_LOW_DISK_FLOOR_BYTES}. Permanent deleted/replaced pins are NEVER pruned.
     */
    public static int pruneExpiredAutoPins(long nowMs) {
        if (pinnedByPath.isEmpty()) return 0;
        if (ColgramConfig.isAutoPinNeverExpire() && !isLowDiskFloorBreached()) {
            return 0;
        }
        int removed = 0;
        List<AntiDeletePin> autoPins = new ArrayList<>();
        long totalAutoBytes = 0L;
        for (AntiDeletePin pin : pinnedByPath.values()) {
            if (pin == null || pin.permanent) continue;
            if (nowMs > 0L && pin.pinnedAtMs > 0L && (nowMs - pin.pinnedAtMs) > AUTO_PIN_MAX_AGE_MS) {
                if (removePinWithIndex(pin.normalizedPath, pin)) {
                    removed++;
                }
                continue;
            }
            long sz = pin.sizeBytes > 0L ? pin.sizeBytes : safeFileLength(new File(pin.normalizedPath));
            if (sz != pin.sizeBytes) {
                AntiDeletePin updated = new AntiDeletePin(
                        pin.account, pin.normalizedPath, pin.dialogId, pin.messageId, pin.pinnedAtMs, false, sz);
                pinnedByPath.replace(pin.normalizedPath, pin, updated);
                pin = updated;
            }
            totalAutoBytes += sz;
            autoPins.add(pin);
        }
        if (totalAutoBytes > AUTO_PIN_MAX_BUDGET_BYTES && !autoPins.isEmpty()) {
            autoPins.sort((a, b) -> {
                int cmp = Long.compare(a.pinnedAtMs, b.pinnedAtMs);
                return cmp != 0 ? cmp : a.normalizedPath.compareTo(b.normalizedPath);
            });
            for (AntiDeletePin pin : autoPins) {
                if (totalAutoBytes <= AUTO_PIN_MAX_BUDGET_BYTES) break;
                if (removePinWithIndex(pin.normalizedPath, pin)) {
                    totalAutoBytes = Math.max(0L, totalAutoBytes - pin.sizeBytes);
                    removed++;
                }
            }
        }
        if (removed > 0) {
            pinsDirty.set(true);
        }
        return removed;
    }

    private static long safeFileLength(File f) {
        try {
            return (f != null && f.isFile()) ? Math.max(0L, f.length()) : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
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
        return getPinnedAntiDeletePathsForDialog(ctx, -1, dialogId);
    }

    public static List<String> getPinnedAntiDeletePathsForDialog(Context ctx, int account, long dialogId) {
        if (ctx != null) initPins(ctx);
        List<String> out = new ArrayList<>();
        if (dialogId == 0L) return out;
        Set<String> bucketPaths = pinnedPathsByDialogBucket.get(canonicalDialogBucketKey(dialogId));
        if (bucketPaths == null || bucketPaths.isEmpty()) return out;
        for (String path : bucketPaths) {
            AntiDeletePin pin = pinnedByPath.get(path);
            if (pin != null && sameAccount(pin.account, account) && sameDialogId(pin.dialogId, dialogId)) {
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
        return unpinAntiDeleteMessages(ctx, -1, dialogId, null);
    }

    public static int unpinAntiDeleteDialog(Context ctx, int account, long dialogId) {
        return unpinAntiDeleteMessages(ctx, account, dialogId, null);
    }

    /**
     * Releases Anti-Delete media pins for specific {@code messageIds} (or all messages in
     * {@code dialogId} when {@code messageIds == null}) and cleans dedicated anti-delete archive copies.
     *
     * @return number of anti-delete media pins released
     */
    public static int unpinAntiDeleteMessages(Context ctx, long dialogId, Collection<Integer> messageIds) {
        return unpinAntiDeleteMessages(ctx, -1, dialogId, messageIds);
    }

    public static int unpinAntiDeleteMessages(Context ctx, int account, long dialogId, Collection<Integer> messageIds) {
        if (ctx != null) initPins(ctx);
        if (dialogId == 0L) return 0;
        Set<String> bucketPaths = pinnedPathsByDialogBucket.get(canonicalDialogBucketKey(dialogId));
        if (bucketPaths == null || bucketPaths.isEmpty()) return 0;
        Set<Integer> filterIds = (messageIds != null && !messageIds.isEmpty())
                ? new HashSet<>(messageIds) : null;
        List<AntiDeletePin> toRemove = new ArrayList<>();
        for (String path : bucketPaths) {
            AntiDeletePin pin = pinnedByPath.get(path);
            if (pin == null || !sameAccount(pin.account, account) || !sameDialogId(pin.dialogId, dialogId)) continue;
            if (filterIds != null && !filterIds.contains(pin.messageId)) continue;
            toRemove.add(pin);
        }
        if (toRemove.isEmpty()) {
            return 0;
        }
        List<String> clearedMediaPaths = new ArrayList<>();
        for (AntiDeletePin pin : toRemove) {
            removePinWithIndex(pin.normalizedPath, pin);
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
        flushPinsNow();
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
        for (AntiDeletePin pin : pinnedByPath.values()) {
            if (pin == null) continue;
            File f = new File(pin.normalizedPath);
            if (!f.isFile() || f.length() <= 0L) continue;
            String tag = "antidelete dialog:" + pin.dialogId + " msg:" + pin.messageId;
            ColgramCloudVault.VaultItem uploaded = ColgramCloudVault.uploadAndEvictLocalSync(
                    ctx, f, null, tag, delegate, false);
            if (uploaded != null) backedUp++;
        }
        return backedUp;
    }

    private static boolean sameDialogId(long a, long b) {
        if (a == b) return true;
        if (a == 0L || b == 0L) return false;
        if (ColgramHookHandler.isEncryptedDialogId(a) || ColgramHookHandler.isEncryptedDialogId(b)) {
            return false;
        }
        // Handle Bot-API (-1000000000000L - channelId) and Android (-channelId vs +channelId) forms
        long normA = normalizeChannelDialogId(a);
        long normB = normalizeChannelDialogId(b);
        if (normA != 0L && normA == normB) {
            return true;
        }
        if ((a < 0L || b < 0L) && normA != Long.MIN_VALUE && normB != Long.MIN_VALUE) {
            return Math.abs(normA) == Math.abs(normB);
        }
        return false;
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

    private static void schedulePinFlush() {
        pinsDirty.set(true);
        if (!pinFlushScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            pendingPinFlushFuture = getPinFlushExecutor().schedule(() -> {
                pinFlushScheduled.set(false);
                if (pinsDirty.get()) {
                    flushPinsNow();
                }
            }, PIN_FLUSH_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            pinFlushScheduled.set(false);
        }
    }

    /** Flushes pending pin changes only when dirty (for background/backup durability drains). */
    public static void flushPinsIfDirty() {
        if (!pinsDirty.get()) return;
        flushPinsNow();
    }

    public static void flushPinsNow() {
        pruneExpiredAutoPins(System.currentTimeMillis());
        synchronized (PIN_LOCK) {
            if (pinsFile == null) return;
            pinsDirty.set(false);
            File tmp = new File(pinsFile.getAbsolutePath() + ".tmp");
            try {
                File parent = pinsFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (BufferedWriter bw = new BufferedWriter(
                        new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(tmp)) {
                            {
                                def.setLevel(Deflater.BEST_SPEED);
                            }
                        }, StandardCharsets.UTF_8))) {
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
                        bw.write('\t');
                        bw.write(pin.permanent ? "1" : "0");
                        bw.write('\t');
                        bw.write(Long.toString(pin.sizeBytes));
                        bw.write('\t');
                        bw.write(Integer.toString(pin.account));
                        bw.write('\n');
                    }
                    bw.flush();
                }
                ColgramStorageOptimizer.atomicReplaceFile(tmp, pinsFile);
            } catch (Throwable ignored) {
                pinsDirty.set(true);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void flushPins() {
        schedulePinFlush();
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
                    boolean perm = p.length >= 5 && "1".equals(p[4].trim());
                    long sz = p.length >= 6 ? Math.max(0L, Long.parseLong(p[5].trim())) : 0L;
                    int acc = p.length >= 7 ? normAccount(Integer.parseInt(p[6].trim())) : 0;
                    putPinWithIndex(path, new AntiDeletePin(acc, path, did, mid, ts, perm, sz));
                } catch (NumberFormatException ignored) {
                    // Skip malformed pin line without discarding remaining valid pins.
                }
            }
            pruneExpiredAutoPins(System.currentTimeMillis());
        } catch (Throwable ignored) {}
    }

    public static void resetForTest() {
        ScheduledFuture<?> fut = pendingPinFlushFuture;
        if (fut != null) {
            fut.cancel(false);
            pendingPinFlushFuture = null;
        }
        pinFlushScheduled.set(false);
        pinsDirty.set(false);
        synchronized (PIN_LOCK) {
            pinnedByPath.clear();
            pinnedPathsByDialogBucket.clear();
            pinsFile = null;
            pinsLoaded = false;
            testAvailableDiskBytesOverride = -1L;
            cachedLowDiskBreached = false;
            cachedLowDiskCheckedAtMs = 0L;
        }
    }
}
