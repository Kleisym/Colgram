package org.colgram.core;

import android.content.Context;
import android.os.Build;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

/**
 * 3-Tier Virtual Infinite Storage & Hard Cache Cap Enforcer.
 *
 * Unifies disk accounting across ALL app, internal, cache, and Android/media roots,
 * keeping physical storage inside the configured hard cap (default 1 GB) while preserving
 * compressed catalog metadata (Tier 0) and progressive shadow micro-previews (Tier 1).
 *
 * Event-driven with zero idle background polling: triggered on startup and real-time file writes
 * once tracked bytes cross 85% of the configured cap, rate-limited to >=5 min (unless >=100% full).
 */
public final class ColgramStorageCapEnforcer {

    public static final long MB = 1024L * 1024L;
    public static final long ACACHE_PHASE_A_MAX_BYTES = 32L * MB;
    public static final long ACACHE_PHASE_A_MAX_AGE_MS = 24L * 3600_000L;
    public static final long UPDATE_APK_MAX_AGE_MS = 30L * 60_000L;
    public static final long LOGS_PHASE_A_MAX_BYTES = 8L * MB;
    public static final long LOGS_MAX_AGE_MS = 24L * 3600_000L;
    public static final long KOLITI_TTS_MAX_BYTES = 16L * MB;
    public static final long KOLITI_TTS_MAX_AGE_MS = 24L * 3600_000L;
    public static final long BOT_CACHE_MAX_BYTES = 32L * MB;
    public static final long MEDIA_HISTORY_MAX_BYTES = 64L * MB;
    public static final long MALFORMED_DB_MAX_AGE_MS = 24L * 3600_000L;
    public static final long AI_PARTIAL_MAX_AGE_MS = 24L * 3600_000L;
    public static final long MESSAGES_LOG_ROTATE_BYTES = 8L * MB;
    public static final long IMAGE_COMPRESS_MIN_BYTES = 120L * 1024L;
    public static final long TEXT_COMPRESS_MIN_BYTES = 32L * 1024L;
    public static final long CACHE_HOG_THRESHOLD_BYTES = 10L * MB;
    public static final long YOUNG_FILE_GRACE_MS = 5L * 60L * 1000L;
    /** Extended cellular grace window (30 min) prevents LTE cache-thrash re-downloads of recently viewed media. */
    public static final long CELLULAR_YOUNG_FILE_GRACE_MS = 30L * 60L * 1000L;
    public static final long BG_OVERCAP_YOUNG_GRACE_MS = 15L * 1000L;

    public static long effectiveYoungFileGraceMs(boolean cellular) {
        return cellular ? CELLULAR_YOUNG_FILE_GRACE_MS : YOUNG_FILE_GRACE_MS;
    }
    public static final long SINGULAR_VACUUM_YOUNG_GRACE_MS = 30L * 1000L;
    public static final long PHASE_B_SETTLE_MS = 30L * 1000L;
    public static final long MIN_ENFORCE_COOLDOWN_MS = 5L * 60L * 1000L;
    public static final long OVERCAP_DEBOUNCE_MS = 20L * 1000L;
    public static final long STALE_SCAN_REFRESH_MS = 30L * 60L * 1000L;
    public static final long BG_ENFORCE_DEBOUNCE_MS = 10L * 60L * 1000L;
    public static final long POST_GRACE_RECHECK_DELAY_MS = YOUNG_FILE_GRACE_MS + 15_000L;
    public static final long SHADOW_PREVIEW_SOFT_CAP_BYTES = 24L * MB;
    public static final long SHADOW_PREVIEW_HARD_CAP_BYTES = 36L * MB;
    public static final int BATTERY_PHASE_B_MAX_FILES = 8;
    public static final int CHARGER_PHASE_B_MAX_FILES = 80;
    public static final long BATTERY_PHASE_B_YIELD_MS = 25L;
    public static final long UI_CACHE_ASSET_MAX_BYTES = 128L * 1024L;
    public static final long UI_AVATAR_CACHE_MAX_BYTES = 64L * 1024L;
    public static final double PHASE_C_EMERGENCY_CAP_MULTIPLIER = 1.15d;

    public static final class EnforcementReport {
        public long bytesBefore;
        public long bytesAfter;
        public long phaseAReclaimedBytes;
        public long phaseBCompressedSavedBytes;
        public int compressedFilesCount;
        public long phaseCEvictedBytes;
        public int dehydratedStubsRecorded;
        public long logRotatedSavedBytes;
        public int shadowPreviewsCompacted;
        public long shadowPreviewsEvictedBytes;
        public long mediaHistoryPrunedBytes;
        public long skippedYoungBytes;
        public boolean triggered;
    }

    public static final class VirtualStorageStats {
        public long physicalBytes;
        public long capBytes;
        public long virtualCatalogBytes;
        public long savedByCompressionBytes;
        public long dehydratedBytes;
        public int dehydratedFilesCount;
        public long shadowVaultBytes;
        public int shadowVaultFilesCount;
    }

    public static final class DiskBreakdown {
        public long videoBytes;
        public long photoBytes;
        public long documentsAndInboxBytes;
        public long voiceAudioBytes;
        public long cacheStickersStoriesBytes;
        public long archiveVaultDbBytes;
        public long aiModelsBytes;
        public long totalAppFilesBytes;
        public long managedCacheBytes;
    }

    public static final class StorageSnapshot {
        public final VirtualStorageStats virtualStats;
        public final DiskBreakdown diskBreakdown;

        public StorageSnapshot(VirtualStorageStats virtualStats, DiskBreakdown diskBreakdown) {
            this.virtualStats = virtualStats;
            this.diskBreakdown = diskBreakdown;
        }
    }

    private static final class EvictCandidate {
        final File file;
        final long size;
        final long lruTimestamp;
        final boolean isHog;
        final boolean isUiAsset;

        EvictCandidate(File file, long size, long lruTimestamp) {
            this.file = file;
            this.size = size;
            this.lruTimestamp = lruTimestamp;
            this.isHog = size >= CACHE_HOG_THRESHOLD_BYTES;
            this.isUiAsset = isUiEssentialCacheAsset(file);
        }
    }

    private static final AtomicLong trackedCacheBytes = new AtomicLong(-1L);
    private static final AtomicBoolean enforceRunning = new AtomicBoolean(false);
    private static final AtomicBoolean dirtySinceLastScan = new AtomicBoolean(false);
    private static final AtomicBoolean postGraceRecheckScheduled = new AtomicBoolean(false);
    private static volatile long lastEnforceAtMs = 0L;
    private static volatile long lastFullDiskScanAtMs = 0L;
    private static volatile long lastBgEnforceAtMs = 0L;
    private static volatile ScheduledExecutorService executor;

    private ColgramStorageCapEnforcer() {
    }

    private static ScheduledExecutorService getExecutor() {
        ScheduledExecutorService ex = executor;
        if (ex == null || ex.isShutdown()) {
            synchronized (ColgramStorageCapEnforcer.class) {
                ex = executor;
                if (ex == null || ex.isShutdown()) {
                    ex = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "colgram-cap-enforcer");
                        t.setDaemon(true);
                        return t;
                    });
                    executor = ex;
                }
            }
        }
        return ex;
    }

    public static long getTrackedCacheBytes() {
        return trackedCacheBytes.get();
    }

    public static void markDiskDirty() {
        dirtySinceLastScan.set(true);
    }

    public static void onManualCacheCleared(Context context) {
        trackedCacheBytes.set(-1L);
        lastEnforceAtMs = 0L;
        lastFullDiskScanAtMs = 0L;
        dirtySinceLastScan.set(true);
        if (context == null) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            getExecutor().execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                runAccountingAndMaybeEnforce(appCtx);
            });
        } catch (Throwable ignored) {}
    }

    public static void scheduleInboxFileCleanup(Context context, final String path) {
        if (context == null || path == null || path.isEmpty()) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            getExecutor().schedule(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                ColgramFileImport.cleanupCompletedStagedFile(appCtx, path);
            }, 90L, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    /** Called immediately when FileLoader finishes writing/downloading/preloading a cached file. */
    public static void onFileWritten(Context context, File file, long bytesWritten) {
        if (file == null) return;
        dirtySinceLastScan.set(true);
        try {
            ColgramStorageIndex.markHydrated(file);
        } catch (Throwable ignored) {}
        long delta = bytesWritten > 0L ? bytesWritten : (file.isFile() ? file.length() : 0L);
        long cur = trackedCacheBytes.get();
        long updated = cur;
        if (delta > 0L && cur >= 0L) {
            updated = trackedCacheBytes.addAndGet(delta);
        }
        if (context != null && ColgramShieldConfig.isStorageCapEnabled()) {
            long cap = ColgramShieldConfig.getStorageHardCapBytes();
            if (cap > 0L) {
                long now = System.currentTimeMillis();
                boolean stale = lastFullDiskScanAtMs <= 0L || (now - lastFullDiskScanAtMs) >= STALE_SCAN_REFRESH_MS;
                if (updated < 0L || updated >= (long) (cap * 0.85d) || stale) {
                    enforceIfNeededAsync(context, false);
                }
            }
        }
    }

    /** Called when Telegram or Colgram deletes a cache/media file. */
    public static void onFileDeleted(File file, long sizeBytes) {
        dirtySinceLastScan.set(true);
        if (file != null) {
            try {
                ColgramStorageIndex.Entry e = ColgramStorageIndex.getEntry(file);
                if (e != null && !e.isDehydrated()) {
                    ColgramStorageIndex.removeEntry(file.getAbsolutePath());
                }
            } catch (Throwable ignored) {}
        }
        if (sizeBytes > 0L) {
            trackedCacheBytes.updateAndGet(cur -> cur < 0L ? -1L : Math.max(0L, cur - sizeBytes));
        }
    }

    /** Runs one background measurement + enforcement pass shortly after startup (no idle polling). */
    public static void scheduleInitialAccountingAndEnforce(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            getExecutor().schedule(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                runAccountingAndMaybeEnforce(appCtx);
            }, 4, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }

    /** Runs an immediate one-shot Singular vacuum after v5 rescue migration from legacy unlimited opt-in. */
    public static void scheduleInitialSingularVacuum(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            getExecutor().schedule(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                runSingularVacuumNow(appCtx);
            }, 1500L, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    /** Debounced background cleanup trigger when the app moves out of foreground with dirty/over-cap state. */
    public static void onAppBackgrounded(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        ColgramShieldConfig.init(appCtx);
        long cap = ColgramShieldConfig.isStorageCapEnabled() ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        long tracked = trackedCacheBytes.get();
        final boolean overCap = cap > 0L && (tracked < 0L || tracked >= cap);
        boolean needsWork = dirtySinceLastScan.get()
                || postGraceRecheckScheduled.get()
                || overCap
                || (cap > 0L && tracked >= (long) (cap * 0.85d));
        if (!needsWork) {
            return;
        }
        long now = System.currentTimeMillis();
        long minBgInterval = overCap ? OVERCAP_DEBOUNCE_MS : BG_ENFORCE_DEBOUNCE_MS;
        if (lastBgEnforceAtMs > 0L && now >= lastBgEnforceAtMs && (now - lastBgEnforceAtMs) < minBgInterval) {
            return;
        }
        lastBgEnforceAtMs = now;
        final boolean cellularNow = ColgramDpiBypass.isCellularNetwork();
        final long youngGraceOverride = overCap
                ? (cellularNow ? YOUNG_FILE_GRACE_MS : BG_OVERCAP_YOUNG_GRACE_MS)
                : effectiveYoungFileGraceMs(cellularNow);
        try {
            getExecutor().execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                enforceIfNeeded(appCtx, false, youngGraceOverride);
            });
        } catch (Throwable ignored) {}
    }

    public static void enforceIfNeededAsync(Context context, boolean force) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            getExecutor().execute(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                enforceIfNeeded(appCtx, force);
            });
        } catch (Throwable ignored) {}
    }

    private static void runAccountingAndMaybeEnforce(Context appCtx) {
        try {
            ColgramConfig.init(appCtx);
            ColgramShieldConfig.init(appCtx);
            ColgramStorageIndex.init(appCtx.getFilesDir());
            // Single pass: enforceIfNeeded computes managed bytes, runs Phase A waste sweep,
            // updates trackedCacheBytes/lastFullDiskScanAtMs, and runs Phase B/C only if over cap.
            enforceIfNeeded(appCtx, false);
            if (trackedCacheBytes.get() < 0L) {
                long nowMs = System.currentTimeMillis();
                List<File> roots = collectAllManagedRoots(appCtx);
                File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(appCtx);
                Set<String> active = ColgramStorageOptimizer.getActiveTelegramFilePaths();
                long bytes = computeManagedBytes(roots, appCtx.getFilesDir(), active) + computeDirBytes(shadowDir);
                trackedCacheBytes.set(bytes);
                lastFullDiskScanAtMs = nowMs;
                dirtySinceLastScan.set(false);
            }
        } catch (Throwable ignored) {}
    }

    public static boolean enforceIfNeeded(Context context, boolean force) {
        return enforceIfNeeded(context, force, effectiveYoungFileGraceMs(ColgramDpiBypass.isCellularNetwork()));
    }

    private static boolean enforceIfNeeded(Context context, boolean force, long youngGraceMs) {
        if (context == null) return false;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        ColgramConfig.init(appCtx);
        ColgramShieldConfig.init(appCtx);
        boolean capEnabled = ColgramShieldConfig.isStorageCapEnabled();
        long capBytes = capEnabled ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        long nowMs = System.currentTimeMillis();
        long tracked = trackedCacheBytes.get();

        if (!force && (!capEnabled || capBytes <= 0L)) {
            boolean due = lastEnforceAtMs == 0L
                    || (dirtySinceLastScan.get() && (nowMs - lastEnforceAtMs) >= MIN_ENFORCE_COOLDOWN_MS);
            if (!due) {
                return false;
            }
        } else if (!force && capEnabled && capBytes > 0L) {
            boolean hardOver = tracked >= capBytes;
            long minWait = hardOver ? OVERCAP_DEBOUNCE_MS : MIN_ENFORCE_COOLDOWN_MS;
            if (lastEnforceAtMs > 0L && nowMs > lastEnforceAtMs && (nowMs - lastEnforceAtMs) < minWait) {
                return false;
            }
            boolean needsDiskScan = tracked < 0L
                    || tracked >= (long) (capBytes * 0.85d)
                    || lastEnforceAtMs == 0L
                    || (dirtySinceLastScan.get() && (lastFullDiskScanAtMs <= 0L || (nowMs - lastFullDiskScanAtMs) >= STALE_SCAN_REFRESH_MS));
            if (!needsDiskScan) {
                return false;
            }
        }

        if (!enforceRunning.compareAndSet(false, true)) {
            return false;
        }
        try {
            lastEnforceAtMs = nowMs;
            ColgramStorageIndex.init(appCtx.getFilesDir());
            List<File> roots = collectAllManagedRoots(appCtx);
            File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(appCtx);
            Set<String> activePaths = ColgramStorageOptimizer.getActiveTelegramFilePaths();
            boolean charging = isDeviceCharging(appCtx);
            boolean thermalThrottled = isThermalSevere(appCtx);
            ColgramStorageOptimizer.ImageTranscoder transcoder =
                    ColgramUnlimitedMemory.createWebpTranscoder(78, 1920);
            long effectiveGrace = youngGraceMs >= 0L ? youngGraceMs : YOUNG_FILE_GRACE_MS;
            EnforcementReport rep = enforceCapSyncInternal(
                    roots, appCtx.getFilesDir(), appCtx.getExternalFilesDir("colgram_inbox"),
                    shadowDir, capBytes, activePaths, transcoder, charging, thermalThrottled,
                    capEnabled && capBytes > 0L, nowMs, force, effectiveGrace, 0.75d, appCtx);
            lastFullDiskScanAtMs = nowMs;
            dirtySinceLastScan.set(false);
            trackedCacheBytes.set(rep.bytesAfter);
            if (capEnabled && capBytes > 0L && rep.bytesAfter > capBytes && rep.skippedYoungBytes > 0L) {
                schedulePostGraceRecheckIfNeeded(appCtx);
            }
            try {
                ColgramDatabase db = ColgramDatabase.getInstance(appCtx);
                if (db != null) db.compactOwnDatabase();
            } catch (Throwable ignored) {}
            return rep.triggered || rep.phaseAReclaimedBytes > 0L
                    || rep.phaseBCompressedSavedBytes > 0L || rep.mediaHistoryPrunedBytes > 0L;
        } finally {
            enforceRunning.set(false);
        }
    }

    private static void schedulePostGraceRecheckIfNeeded(final Context appCtx) {
        if (appCtx == null) return;
        if (!postGraceRecheckScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            getExecutor().schedule(() -> {
                postGraceRecheckScheduled.set(false);
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                enforceIfNeeded(appCtx, false);
            }, POST_GRACE_RECHECK_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            postGraceRecheckScheduled.set(false);
        }
    }

    /** Runs an immediate 1-tap Singular Cache vacuum (30s young grace, <=70% target, full Phase A + DB compact). */
    public static EnforcementReport runSingularVacuumNow(Context context) {
        EnforcementReport empty = new EnforcementReport();
        if (context == null) return empty;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!enforceRunning.compareAndSet(false, true)) {
            return empty;
        }
        try {
            ColgramConfig.init(appCtx);
            ColgramShieldConfig.init(appCtx);
            ColgramStorageIndex.init(appCtx.getFilesDir());
            long nowMs = System.currentTimeMillis();
            lastEnforceAtMs = nowMs;
            long configuredCap = ColgramShieldConfig.getStorageHardCapBytes();
            long targetCapBytes = configuredCap > 0L
                    ? configuredCap
                    : (long) ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB * MB;
            List<File> roots = collectAllManagedRoots(appCtx);
            File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(appCtx);
            File extInbox = appCtx.getExternalFilesDir("colgram_inbox");
            Set<String> activePaths = ColgramStorageOptimizer.getActiveTelegramFilePaths();
            ColgramStorageOptimizer.ImageTranscoder transcoder =
                    ColgramUnlimitedMemory.createWebpTranscoder(78, 1920);
            EnforcementReport rep = enforceCapSyncInternal(
                    roots, appCtx.getFilesDir(), extInbox, shadowDir, targetCapBytes, activePaths,
                    transcoder, isDeviceCharging(appCtx), isThermalSevere(appCtx),
                    true, nowMs, true, SINGULAR_VACUUM_YOUNG_GRACE_MS, 0.70d, appCtx);
            lastFullDiskScanAtMs = nowMs;
            dirtySinceLastScan.set(false);
            trackedCacheBytes.set(rep.bytesAfter);
            try {
                ColgramDatabase db = ColgramDatabase.getInstance(appCtx);
                if (db != null) db.compactOwnDatabase();
            } catch (Throwable ignored) {}
            return rep;
        } finally {
            enforceRunning.set(false);
        }
    }

    /** Pure-Java Singular vacuum entrypoint for deterministic JVM regression tests. */
    public static EnforcementReport runSingularVacuumSync(Collection<File> roots,
                                                          File filesDir,
                                                          File externalInboxDir,
                                                          File shadowPreviewsDir,
                                                          long capBytes,
                                                          Set<String> activePaths,
                                                          long nowMs) {
        long effectiveCap = capBytes > 0L ? capBytes : (long) ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB * MB;
        return enforceCapSyncInternal(
                dedupRoots(roots), filesDir, externalInboxDir, shadowPreviewsDir, effectiveCap,
                activePaths, null, false, false, true, nowMs, true,
                SINGULAR_VACUUM_YOUNG_GRACE_MS, 0.70d, null);
    }

    /** Runs a forced synchronous maintenance/eviction cycle for UI "Сжать и виртуализировать сейчас". */
    public static EnforcementReport runManualOptimizationNow(Context context) {
        EnforcementReport empty = new EnforcementReport();
        if (context == null) return empty;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        if (!enforceRunning.compareAndSet(false, true)) {
            return empty;
        }
        try {
            ColgramConfig.init(appCtx);
            ColgramShieldConfig.init(appCtx);
            ColgramStorageIndex.init(appCtx.getFilesDir());
            long nowMs = System.currentTimeMillis();
            lastEnforceAtMs = nowMs;
            boolean capEnabled = ColgramShieldConfig.isStorageCapEnabled();
            long capBytes = capEnabled ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            List<File> roots = collectAllManagedRoots(appCtx);
            File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(appCtx);
            File extInbox = appCtx.getExternalFilesDir("colgram_inbox");
            Set<String> activePaths = ColgramStorageOptimizer.getActiveTelegramFilePaths();
            ColgramStorageOptimizer.ImageTranscoder transcoder =
                    ColgramUnlimitedMemory.createWebpTranscoder(78, 1920);
            EnforcementReport rep = enforceCapSyncInternal(
                    roots, appCtx.getFilesDir(), extInbox, shadowDir, capBytes, activePaths,
                    transcoder, true, isThermalSevere(appCtx), capEnabled, nowMs, true,
                    YOUNG_FILE_GRACE_MS, 0.75d, appCtx);
            lastFullDiskScanAtMs = nowMs;
            dirtySinceLastScan.set(false);
            trackedCacheBytes.set(rep.bytesAfter);
            try {
                ColgramDatabase db = ColgramDatabase.getInstance(appCtx);
                if (db != null) db.compactOwnDatabase();
            } catch (Throwable ignored) {}
            return rep;
        } finally {
            enforceRunning.set(false);
        }
    }

    /** Collects ALL unified app/internal/external/Android-media cache & media roots (deduped by canonical path). */
    public static List<File> collectAllManagedRoots(Context context) {
        List<File> result = new ArrayList<>();
        if (context == null) return result;
        Set<String> seen = new HashSet<>();

        addRootIfValid(result, seen, ColgramStorageSandbox.getSandboxRootDir(context));
        addRootIfValid(result, seen, ColgramStorageSandbox.getCacheRootDir(context));

        String customDir = "";
        try {
            customDir = ColgramConfig.getCustomStorageDir();
            customDir = customDir != null ? customDir.trim() : "";
        } catch (Throwable ignored) {}
        boolean hasCustomDir = !customDir.isEmpty() && !".".equals(customDir) && !"Colgram".equals(customDir);

        File filesDir = context.getFilesDir();
        if (filesDir != null) {
            addRootIfValid(result, seen, new File(filesDir, "Colgram"));
            addRootIfValid(result, seen, new File(filesDir, "Telegram"));
            addRootIfValid(result, seen, new File(filesDir, "media_history"));
            addRootIfValid(result, seen, new File(filesDir, "koliti_media"));
            addRootIfValid(result, seen, new File(filesDir, "colgram_bot_cache"));
            addRootIfValid(result, seen, new File(filesDir, "koliti_tts"));
            addRootIfValid(result, seen, new File(filesDir, "rasterized/wallpaper"));
            addRootIfValid(result, seen, new File(filesDir, "malformed_database"));
            addRootIfValid(result, seen, new File(filesDir, "cache"));
            addRootIfValid(result, seen, new File(filesDir, "logs"));
            addRootIfValid(result, seen, new File(filesDir, "webview_database"));
            if (hasCustomDir) {
                addRootIfValid(result, seen, new File(filesDir, customDir));
            }
            File appDataRoot = filesDir.getParentFile();
            if (appDataRoot != null) {
                addRootIfValid(result, seen, new File(appDataRoot, "app_webview/Cache"));
                addRootIfValid(result, seen, new File(appDataRoot, "app_webview/Default/Cache"));
                addRootIfValid(result, seen, new File(appDataRoot, "app_webview/Default/Code Cache"));
                addRootIfValid(result, seen, new File(appDataRoot, "code_cache"));
            }
        }

        addRootIfValid(result, seen, context.getCacheDir());
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                addRootIfValid(result, seen, context.getCodeCacheDir());
            } catch (Throwable ignored) {}
        }
        addRootIfValid(result, seen, context.getExternalCacheDir());
        if (Build.VERSION.SDK_INT >= 19) {
            try {
                File[] extCaches = context.getExternalCacheDirs();
                if (extCaches != null) {
                    for (File f : extCaches) addRootIfValid(result, seen, f);
                }
            } catch (Throwable ignored) {}
            try {
                File[] extFiles = context.getExternalFilesDirs(null);
                if (extFiles != null) {
                    for (File ef : extFiles) {
                        if (ef == null) continue;
                        addExternalMediaTreeRoots(result, seen, ef, hasCustomDir ? customDir : null);
                    }
                }
            } catch (Throwable ignored) {}
        } else {
            File ext = context.getExternalFilesDir(null);
            if (ext != null) {
                addExternalMediaTreeRoots(result, seen, ext, hasCustomDir ? customDir : null);
            }
        }

        try {
            addRootIfValid(result, seen, context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS));
        } catch (Throwable ignored) {}
        addRootIfValid(result, seen, resolveTelegramLogsDir());

        if (Build.VERSION.SDK_INT >= 21) {
            try {
                File[] mediaDirs = context.getExternalMediaDirs();
                if (mediaDirs != null) {
                    for (File md : mediaDirs) {
                        if (md == null) continue;
                        addRootIfValid(result, seen, md);
                        addRootIfValid(result, seen, new File(md, "Telegram"));
                        addRootIfValid(result, seen, new File(md, "Colgram"));
                    }
                }
            } catch (Throwable ignored) {}
        }
        return dedupRoots(result);
    }

    private static void addExternalMediaTreeRoots(List<File> result, Set<String> seen, File baseExtDir, String customDir) {
        if (baseExtDir == null) return;
        addRootIfValid(result, seen, new File(baseExtDir, "Telegram"));
        addRootIfValid(result, seen, new File(baseExtDir, "Colgram"));
        for (String sub : new String[]{"Images", "Video", "Audio", "Documents"}) {
            addRootIfValid(result, seen, new File(baseExtDir, sub));
            addRootIfValid(result, seen, new File(baseExtDir, "Telegram/Telegram " + sub));
            addRootIfValid(result, seen, new File(baseExtDir, "Colgram/Colgram " + sub));
        }
        addRootIfValid(result, seen, new File(baseExtDir, "logs"));
        addRootIfValid(result, seen, new File(baseExtDir, Environment.DIRECTORY_DOWNLOADS));
        if (customDir != null && !customDir.isEmpty()) {
            addRootIfValid(result, seen, new File(baseExtDir, customDir));
        }
    }

    private static File resolveTelegramLogsDir() {
        try {
            Class<?> au = Class.forName("org.telegram.messenger.AndroidUtilities");
            Object res = au.getMethod("getLogsDir").invoke(null);
            return (res instanceof File) ? (File) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void addRootIfValid(List<File> out, Set<String> seen, File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        String key;
        try {
            key = ColgramStorageIndex.normalizePath(dir.getCanonicalPath());
        } catch (Throwable ignored) {
            key = ColgramStorageIndex.normalizePath(dir.getAbsolutePath());
        }
        if (key.isEmpty() || !seen.add(key)) return;
        out.add(dir);
    }

    public static EnforcementReport enforceCapSync(Collection<File> roots,
                                                   File filesDir,
                                                   File shadowPreviewsDir,
                                                   long capBytes,
                                                   Set<String> activePaths,
                                                   ColgramStorageOptimizer.ImageTranscoder imageTranscoder,
                                                   boolean isCharging,
                                                   boolean thermalThrottled,
                                                   boolean evictEnabled,
                                                   long nowMs) {
        return enforceCapSync(roots, filesDir, shadowPreviewsDir, capBytes, activePaths,
                imageTranscoder, isCharging, thermalThrottled, evictEnabled, nowMs, false);
    }

    public static EnforcementReport enforceCapSync(Collection<File> roots,
                                                   File filesDir,
                                                   File shadowPreviewsDir,
                                                   long capBytes,
                                                   Set<String> activePaths,
                                                   ColgramStorageOptimizer.ImageTranscoder imageTranscoder,
                                                   boolean isCharging,
                                                   boolean thermalThrottled,
                                                   boolean evictEnabled,
                                                   long nowMs,
                                                   boolean runCompressionEvenUnderCap) {
        return enforceCapSyncInternal(roots, filesDir, null, shadowPreviewsDir, capBytes, activePaths,
                imageTranscoder, isCharging, thermalThrottled, evictEnabled, nowMs,
                runCompressionEvenUnderCap, YOUNG_FILE_GRACE_MS, 0.75d, null);
    }

    private static EnforcementReport enforceCapSyncInternal(Collection<File> roots,
                                                            File filesDir,
                                                            File externalInboxDir,
                                                            File shadowPreviewsDir,
                                                            long capBytes,
                                                            Set<String> activePaths,
                                                            ColgramStorageOptimizer.ImageTranscoder imageTranscoder,
                                                            boolean isCharging,
                                                            boolean thermalThrottled,
                                                            boolean evictEnabled,
                                                            long nowMs,
                                                            boolean runCompressionEvenUnderCap,
                                                            long youngGraceMs,
                                                            double targetRatio,
                                                            Context appCtx) {
        EnforcementReport report = new EnforcementReport();
        List<File> safeRoots = dedupRoots(roots);
        Set<String> safeActive = activePaths == null ? Collections.emptySet() : activePaths;
        long shadowBytes = computeDirBytes(shadowPreviewsDir);
        report.bytesBefore = computeManagedBytes(safeRoots, filesDir, safeActive) + shadowBytes;

        long highWatermark = capBytes > 0L ? (long) (capBytes * 0.85d) : Long.MAX_VALUE;
        long targetBytes = capBytes > 0L ? (long) (capBytes * targetRatio) : Long.MAX_VALUE;
        boolean overWatermark = evictEnabled && capBytes > 0L && report.bytesBefore >= highWatermark;

        // Phase A (<20ms, unconditional even in uncapped mode): prune stale OTA APKs, >3h inbox,
        // acache >32MB/>24h, stale .temp/.preload/.cgtmp, logs >8MB, tts >16MB, bot_cache >32MB,
        // media_history >64MB, abandoned AI .part/.unpack/.copy, orphan CAS, and rotate messages_log.jsonl.
        report.phaseAReclaimedBytes += runPhaseA(
                safeRoots, filesDir, externalInboxDir, safeActive, nowMs, youngGraceMs, appCtx, report);

        long afterA = report.phaseAReclaimedBytes > 0L
                ? (computeManagedBytes(safeRoots, filesDir, safeActive) + shadowBytes)
                : report.bytesBefore;
        boolean shadowOverHard = shadowPreviewsDir != null && shadowPreviewsDir.isDirectory()
                && shadowBytes > resolveShadowHardCap(capBytes);

        if (!overWatermark && !runCompressionEvenUnderCap && !shadowOverHard) {
            if (report.phaseAReclaimedBytes > 0L || report.mediaHistoryPrunedBytes > 0L) {
                report.triggered = true;
            }
            ColgramStorageIndex.flush();
            report.bytesAfter = afterA;
            notifyStorageCleanupIfNeeded(appCtx, report);
            return report;
        }
        report.triggered = true;

        // Phase B (Tier 1): Battery-safe compression (Bitmap transcode ONLY while charging or manual!) + Shadow cap
        boolean phaseBModified = false;
        if (!thermalThrottled && (overWatermark || runCompressionEvenUnderCap || shadowOverHard)) {
            long prevSaved = report.phaseBCompressedSavedBytes;
            int prevCompacted = report.shadowPreviewsCompacted;
            long prevShadowEvicted = report.shadowPreviewsEvictedBytes;
            runPhaseB(safeRoots, shadowPreviewsDir, capBytes, safeActive, imageTranscoder,
                    isCharging, runCompressionEvenUnderCap, nowMs, appCtx, report);
            phaseBModified = report.phaseBCompressedSavedBytes != prevSaved
                    || report.shadowPreviewsCompacted != prevCompacted
                    || report.shadowPreviewsEvictedBytes != prevShadowEvicted;
        }

        // Phase C (Tier 0 + 2): Smart dehydration stub catalog + Hard LRU eviction down to targetRatio
        long afterAB = phaseBModified
                ? (computeManagedBytes(safeRoots, filesDir, safeActive) + computeDirBytes(shadowPreviewsDir))
                : afterA;
        long phaseCFreed = 0L;
        if (evictEnabled && capBytes > 0L && afterAB > targetBytes) {
            long[] skippedYoung = new long[]{0L};
            phaseCFreed = runPhaseCEviction(safeRoots, afterAB - targetBytes, afterAB, capBytes,
                    safeActive, nowMs, youngGraceMs, report, skippedYoung);
            report.phaseCEvictedBytes += phaseCFreed;
            report.skippedYoungBytes = skippedYoung[0];
        }

        ColgramStorageIndex.flush();
        report.bytesAfter = phaseCFreed > 0L
                ? (computeManagedBytes(safeRoots, filesDir, safeActive) + computeDirBytes(shadowPreviewsDir))
                : afterAB;
        notifyStorageCleanupIfNeeded(appCtx, report);
        return report;
    }

    private static void notifyStorageCleanupIfNeeded(Context appCtx, EnforcementReport report) {
        if (appCtx == null || report == null) return;
        long totalFreed = Math.max(0L, report.phaseAReclaimedBytes)
                + Math.max(0L, report.phaseBCompressedSavedBytes)
                + Math.max(0L, report.phaseCEvictedBytes)
                + Math.max(0L, report.shadowPreviewsEvictedBytes);
        if (totalFreed <= 0L) return;
        try {
            ColgramNotificationCenter.notifyStorageEvent(
                    "Очистка хранилища Colgram",
                    "Освобождено " + formatSize(totalFreed) + " · На диске: " + formatSize(report.bytesAfter));
        } catch (Throwable ignored) {}
    }

    private static long runPhaseA(List<File> roots, File filesDir, File externalInboxDir,
                                  Set<String> activePaths, long nowMs, long tempGraceMs,
                                  Context appCtx, EnforcementReport report) {
        long reclaimed = 0L;
        Set<File> casCleaned = new HashSet<>();
        Set<String> logsCleaned = new HashSet<>();
        Set<String> acacheCleaned = new HashSet<>();
        long effectiveTempGrace = tempGraceMs > 0L ? tempGraceMs : YOUNG_FILE_GRACE_MS;

        if (appCtx != null) {
            long apkGrace = effectiveTempGrace < YOUNG_FILE_GRACE_MS ? effectiveTempGrace : UPDATE_APK_MAX_AGE_MS;
            reclaimed += ColgramUpdater.cleanupStaleUpdateApks(appCtx, apkGrace);
        }

        for (File root : roots) {
            if (root == null || !root.isDirectory()) continue;
            String rootName = root.getName().toLowerCase(Locale.ROOT);
            if ("acache".equals(rootName)) {
                String ak = canonicalKey(root);
                if (acacheCleaned.add(ak)) {
                    reclaimed += pruneDirByAgeAndLruCap(
                            root, activePaths, nowMs, ACACHE_PHASE_A_MAX_AGE_MS, ACACHE_PHASE_A_MAX_BYTES, 3, null);
                }
            } else {
                File acache = new File(root, "acache");
                if (acache.isDirectory()) {
                    String ak = canonicalKey(acache);
                    if (acacheCleaned.add(ak)) {
                        reclaimed += pruneDirByAgeAndLruCap(
                                acache, activePaths, nowMs, ACACHE_PHASE_A_MAX_AGE_MS, ACACHE_PHASE_A_MAX_BYTES, 3, null);
                    }
                }
            }
            if ("logs".equals(rootName)) {
                String k = ColgramStorageIndex.normalizePath(root);
                if (logsCleaned.add(k)) {
                    reclaimed += pruneDirByAgeAndLruCap(
                            root, activePaths, nowMs, LOGS_MAX_AGE_MS, LOGS_PHASE_A_MAX_BYTES, 2, null);
                }
            } else if ("download".equals(rootName) && appCtx == null) {
                reclaimed += pruneUpdateApksInDir(root, nowMs, UPDATE_APK_MAX_AGE_MS);
            }
            reclaimed += pruneStaleTempRecursive(root, 0, activePaths, nowMs, effectiveTempGrace, acacheCleaned);
            File cas = new File(root, ".colgram_cas");
            if (cas.isDirectory() && casCleaned.add(cas)) {
                reclaimed += ColgramStorageOptimizer.pruneOrphanCasBlobs(cas);
            }
        }

        if (filesDir != null) {
            File inbox = new File(filesDir, "colgram_inbox");
            reclaimed += pruneAbandonedInbox(inbox, activePaths, nowMs, effectiveTempGrace);
            reclaimed += pruneDirByAgeAndLruCap(
                    new File(filesDir, "logs"), activePaths, nowMs, LOGS_MAX_AGE_MS, LOGS_PHASE_A_MAX_BYTES, 2, null);
            reclaimed += pruneDirByAgeAndLruCap(
                    new File(filesDir, "koliti_tts"), activePaths, nowMs, KOLITI_TTS_MAX_AGE_MS, KOLITI_TTS_MAX_BYTES, 2, null);
            reclaimed += pruneDirByAgeAndLruCap(
                    new File(filesDir, "colgram_bot_cache"), activePaths, nowMs, 0L, BOT_CACHE_MAX_BYTES, 3, null);
            reclaimed += pruneDirByAgeAndLruCap(
                    new File(filesDir, "malformed_database"), activePaths, nowMs, MALFORMED_DB_MAX_AGE_MS, 16L * MB, 2, null);
            reclaimed += pruneAbandonedAiModelPartials(new File(filesDir, "colgram_ai_models"), nowMs);
            if (appCtx == null) {
                reclaimed += pruneUpdateApksInDir(new File(filesDir, "cache"), nowMs, UPDATE_APK_MAX_AGE_MS);
            }

            List<String> prunedMediaPaths = new ArrayList<>();
            long mediaPruned = pruneDirByAgeAndLruCap(
                    new File(filesDir, "media_history"), activePaths, nowMs, 0L, MEDIA_HISTORY_MAX_BYTES, 2, prunedMediaPaths);
            if (mediaPruned > 0L) {
                reclaimed += mediaPruned;
                if (report != null) {
                    report.mediaHistoryPrunedBytes += mediaPruned;
                }
                if (appCtx != null && !prunedMediaPaths.isEmpty()) {
                    try {
                        ColgramDatabase db = ColgramDatabase.getInstance(appCtx);
                        if (db != null) db.clearMediaRevisionLocalPaths(prunedMediaPaths);
                    } catch (Throwable ignored) {}
                }
            }

            File rootCas = new File(filesDir, ".colgram_cas");
            if (rootCas.isDirectory() && casCleaned.add(rootCas)) {
                reclaimed += ColgramStorageOptimizer.pruneOrphanCasBlobs(rootCas);
            }
            long rotated = rotateMessagesLogIfNeeded(filesDir) + rotateMessagesLogIfNeeded(new File(filesDir, "Colgram"));
            reclaimed += rotated;
            if (report != null) {
                report.logRotatedSavedBytes += rotated;
            }
        }
        if (externalInboxDir != null) {
            reclaimed += pruneAbandonedInbox(externalInboxDir, activePaths, nowMs, effectiveTempGrace);
        }
        return reclaimed;
    }

    private static long pruneUpdateApksInDir(File dir, long nowMs, long maxAgeMs) {
        if (dir == null || !dir.isDirectory() || ColgramUpdater.isDownloadActive()) return 0L;
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long reclaimed = 0L;
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String n = f.getName();
            if (!n.startsWith("Colgram-Update") || !(n.endsWith(".apk") || n.endsWith(".apk.tmp"))) continue;
            long age = (nowMs > 0L && f.lastModified() > 0L) ? (nowMs - f.lastModified()) : Long.MAX_VALUE;
            if (age >= maxAgeMs) {
                long len = f.length();
                if (f.delete()) {
                    reclaimed += len;
                }
            }
        }
        return reclaimed;
    }

    private static boolean isAiModelDownloadRunning() {
        try {
            Class<?> cls = Class.forName("org.colgram.core.ColgramAiModelManager");
            Object res = cls.getMethod("isDownloading").invoke(null);
            return (res instanceof Boolean) && (Boolean) res;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long pruneAbandonedAiModelPartials(File modelsRoot, long nowMs) {
        if (modelsRoot == null || !modelsRoot.isDirectory() || isAiModelDownloadRunning()) return 0L;
        return pruneAiPartialsRecursive(modelsRoot, 0, nowMs);
    }

    private static long pruneAiPartialsRecursive(File dir, int depth, long nowMs) {
        if (dir == null || !dir.isDirectory() || depth > 3) return 0L;
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long reclaimed = 0L;
        for (File f : files) {
            if (f == null) continue;
            if (f.isDirectory()) {
                reclaimed += pruneAiPartialsRecursive(f, depth + 1, nowMs);
            } else {
                String lower = f.getName().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".part") || lower.endsWith(".unpack") || lower.endsWith(".copy")) {
                    long age = (nowMs > 0L && f.lastModified() > 0L) ? (nowMs - f.lastModified()) : 0L;
                    if (age >= AI_PARTIAL_MAX_AGE_MS) {
                        long len = f.length();
                        if (f.delete()) {
                            reclaimed += len;
                        }
                    }
                }
            }
        }
        return reclaimed;
    }

    /** Prunes expired files (>= maxAgeMs if >0) and trims oldest LRU survivors down to maxBytes (if >0). */
    private static long pruneDirByAgeAndLruCap(File dir, Set<String> activePaths, long nowMs,
                                              long maxAgeMs, long maxBytes, int maxDepth,
                                              List<String> deletedPathsOut) {
        if (dir == null || !dir.isDirectory()) return 0L;
        List<File> collected = new ArrayList<>();
        collectFilesRecursive(dir, 0, maxDepth, collected);
        if (collected.isEmpty()) return 0L;

        long reclaimed = 0L;
        List<File> surviving = new ArrayList<>();
        long survivingBytes = 0L;
        for (File f : collected) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (".nomedia".equals(name) || "colgram_storage_index_v1.tsv.gz".equals(name)) continue;
            if (ColgramStorageOptimizer.isPathActive(f, activePaths)) {
                survivingBytes += f.length();
                continue;
            }
            long len = f.length();
            long age = (nowMs > 0L && f.lastModified() > 0L) ? (nowMs - f.lastModified()) : 0L;
            if (maxAgeMs > 0L && age >= maxAgeMs) {
                if (f.delete()) {
                    reclaimed += len;
                    ColgramStorageIndex.removeEntry(f.getAbsolutePath());
                    if (deletedPathsOut != null) deletedPathsOut.add(f.getAbsolutePath());
                } else {
                    surviving.add(f);
                    survivingBytes += len;
                }
            } else {
                surviving.add(f);
                survivingBytes += len;
            }
        }
        if (maxBytes > 0L && survivingBytes > maxBytes && !surviving.isEmpty()) {
            surviving.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : surviving) {
                if (survivingBytes <= maxBytes) break;
                if (!f.isFile()) continue;
                long len = f.length();
                if (f.delete()) {
                    survivingBytes -= len;
                    reclaimed += len;
                    ColgramStorageIndex.removeEntry(f.getAbsolutePath());
                    if (deletedPathsOut != null) deletedPathsOut.add(f.getAbsolutePath());
                }
            }
        }
        return reclaimed;
    }

    private static void collectFilesRecursive(File dir, int depth, int maxDepth, List<File> out) {
        if (dir == null || !dir.isDirectory() || depth > maxDepth) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                collectFilesRecursive(child, depth + 1, maxDepth, out);
            } else {
                out.add(child);
            }
        }
    }

    private static final long INBOX_ABANDONED_AGE_MS = 3L * 3600_000L;

    private static long pruneAbandonedInbox(File inbox, Set<String> activePaths, long nowMs, long tempGraceMs) {
        if (inbox == null || !inbox.isDirectory()) return 0L;
        long reclaimed = ColgramStorageOptimizer.pruneRegenerableWaste(
                Collections.emptyList(), inbox, activePaths, nowMs);
        File[] files = inbox.listFiles();
        if (files == null) return reclaimed;
        for (File f : files) {
            if (f == null || !f.isFile() || ".nomedia".equals(f.getName())) continue;
            if (ColgramStorageOptimizer.isPathActive(f, activePaths)) continue;
            String n = f.getName();
            long age = (nowMs > 0L && f.lastModified() > 0L) ? (nowMs - f.lastModified()) : 0L;
            boolean staleTemp = (n.endsWith(".cgtmp") || n.startsWith(".cgtmp_")) && age >= tempGraceMs;
            if (staleTemp || age >= INBOX_ABANDONED_AGE_MS) {
                long len = f.length();
                if (f.delete()) {
                    reclaimed += len;
                    ColgramStorageIndex.removeEntry(f.getAbsolutePath());
                }
            }
        }
        return reclaimed;
    }

    /** Rotates files/messages_log.jsonl into compressed messages_log.1.jsonl.gz when >= 8 MB. */
    public static long rotateMessagesLogIfNeeded(File filesDir) {
        if (filesDir == null || !filesDir.isDirectory()) return 0L;
        File logFile = new File(filesDir, "messages_log.jsonl");
        if (!logFile.isFile()) return 0L;
        long origLen = logFile.length();
        if (origLen < MESSAGES_LOG_ROTATE_BYTES) return 0L;
        File gzTarget = new File(filesDir, "messages_log.1.jsonl.gz");
        File gzTmp = new File(filesDir, "messages_log.1.jsonl.gz.cgtmp");
        try (FileInputStream in = new FileInputStream(logFile);
             GZIPOutputStream gzos = new GZIPOutputStream(new FileOutputStream(gzTmp))) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                gzos.write(buf, 0, n);
            }
            gzos.finish();
            gzos.flush();
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            gzTmp.delete();
            return 0L;
        }
        long gzLen = gzTmp.isFile() ? gzTmp.length() : origLen;
        if (!ColgramStorageOptimizer.atomicReplaceFile(gzTmp, gzTarget)) {
            //noinspection ResultOfMethodCallIgnored
            gzTmp.delete();
            return 0L;
        }
        // Truncate active messages_log.jsonl cleanly
        try (FileOutputStream trunc = new FileOutputStream(logFile, false)) {
            trunc.flush();
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            logFile.delete();
        }
        return Math.max(0L, origLen - gzLen);
    }

    private static long pruneStaleTempRecursive(File dir, int depth, Set<String> activePaths,
                                                long nowMs, long tempGraceMs, Set<String> acacheCleaned) {
        if (dir == null || !dir.isDirectory() || depth > 10) return 0L;
        if (isProtectedDirectoryName(dir.getName())) {
            return 0L;
        }
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long reclaimed = 0L;
        for (File f : children) {
            if (f == null) continue;
            if (f.isDirectory()) {
                if ("acache".equalsIgnoreCase(f.getName())) {
                    String ak = canonicalKey(f);
                    if (acacheCleaned == null || acacheCleaned.add(ak)) {
                        reclaimed += pruneDirByAgeAndLruCap(
                                f, activePaths, nowMs, ACACHE_PHASE_A_MAX_AGE_MS, ACACHE_PHASE_A_MAX_BYTES, 3, null);
                    }
                } else {
                    reclaimed += pruneStaleTempRecursive(f, depth + 1, activePaths, nowMs, tempGraceMs, acacheCleaned);
                }
            } else {
                String lower = f.getName().toLowerCase(Locale.ROOT);
                boolean isTemp = lower.endsWith(".temp") || lower.endsWith(".preload")
                        || lower.endsWith(".cgtmp") || lower.endsWith(".cglink");
                if (!isTemp) continue;
                if (ColgramStorageOptimizer.isPathActive(f, activePaths)) continue;
                long age = (nowMs > 0L && f.lastModified() > 0L) ? (nowMs - f.lastModified()) : Long.MAX_VALUE;
                if (age >= tempGraceMs) {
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

    private static long resolveShadowSoftCap(long capBytes) {
        return capBytes > 0L
                ? Math.min(SHADOW_PREVIEW_SOFT_CAP_BYTES, Math.max(8L * MB, (long) (capBytes * 0.06d)))
                : SHADOW_PREVIEW_SOFT_CAP_BYTES;
    }

    private static long resolveShadowHardCap(long capBytes) {
        return capBytes > 0L
                ? Math.min(SHADOW_PREVIEW_HARD_CAP_BYTES, Math.max(12L * MB, (long) (capBytes * 0.10d)))
                : SHADOW_PREVIEW_HARD_CAP_BYTES;
    }

    private static void runPhaseB(List<File> roots,
                                  File shadowPreviewsDir,
                                  long capBytes,
                                  Set<String> activePaths,
                                  ColgramStorageOptimizer.ImageTranscoder imageTranscoder,
                                  boolean isCharging,
                                  boolean manualCompression,
                                  long nowMs,
                                  Context appCtx,
                                  EnforcementReport report) {
        boolean allowBitmapTranscode = isCharging || manualCompression;
        int maxFiles = isCharging ? CHARGER_PHASE_B_MAX_FILES : BATTERY_PHASE_B_MAX_FILES;
        long yieldMs = isCharging ? 0L : BATTERY_PHASE_B_YIELD_MS;
        int processed = 0;

        // 1. Incremental image compression (>120 KB, strictly when charging or manual) + gzip logs (>32 KB)
        List<File> candidates = new ArrayList<>();
        for (File root : roots) {
            collectPhaseBCandidates(root, 0, activePaths, nowMs, candidates);
        }
        Collections.sort(candidates, (a, b) -> Long.compare(b.length(), a.length()));

        for (File f : candidates) {
            if (processed >= maxFiles) break;
            if (ColgramStorageOptimizer.isPathActive(f, activePaths)) continue;
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if (allowBitmapTranscode && isImageName(lower) && imageTranscoder != null && f.length() >= IMAGE_COMPRESS_MIN_BYTES) {
                if (!ColgramStorageIndex.isAlreadyProcessed(f)) {
                    long origLen = f.length();
                    long mtime = f.lastModified();
                    File tmp = new File(f.getAbsolutePath() + ".cgtmp");
                    try {
                        boolean ok = imageTranscoder.transcode(f, tmp, ColgramStorageOptimizer.PRESET_BALANCED);
                        long newLen = (ok && tmp.isFile()) ? tmp.length() : 0L;
                        if (ok && newLen > 4096L && newLen <= (origLen * 88L) / 100L) {
                            if (ColgramStorageOptimizer.atomicReplaceFile(tmp, f)) {
                                if (mtime > 0L) {
                                    //noinspection ResultOfMethodCallIgnored
                                    f.setLastModified(mtime);
                                }
                                long finalLen = f.length();
                                ColgramStorageIndex.recordEntry(f, origLen, finalLen, "",
                                        ColgramStorageIndex.STATE_COMPRESSED);
                                report.compressedFilesCount++;
                                report.phaseBCompressedSavedBytes += Math.max(0L, origLen - finalLen);
                            } else {
                                ColgramStorageIndex.recordEntry(f, origLen, origLen, "",
                                        ColgramStorageIndex.STATE_SKIPPED_OPTIMAL);
                            }
                        } else {
                            ColgramStorageIndex.recordEntry(f, origLen, origLen, "",
                                    ColgramStorageIndex.STATE_SKIPPED_OPTIMAL);
                        }
                    } catch (Throwable ignored) {
                        ColgramStorageIndex.recordEntry(f, origLen, origLen, "",
                                ColgramStorageIndex.STATE_SKIPPED_OPTIMAL);
                    } finally {
                        if (tmp.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                        }
                    }
                    processed++;
                    sleepYield(yieldMs);
                }
            } else if (isCompressibleLogFile(f) && f.length() >= TEXT_COMPRESS_MIN_BYTES) {
                if (compressTextFileWithGzip(f, report)) {
                    processed++;
                    sleepYield(yieldMs);
                }
            }
        }

        // 2. Progressive Shadow Micro-Vault compaction (bitmap compaction only while charging/manual; hard LRU cap always enforced)
        if (shadowPreviewsDir != null && shadowPreviewsDir.isDirectory()) {
            compactShadowPreviews(
                    shadowPreviewsDir,
                    resolveShadowSoftCap(capBytes),
                    resolveShadowHardCap(capBytes),
                    allowBitmapTranscode ? imageTranscoder : null,
                    appCtx,
                    report);
        }
    }

    static long[] parseShadowPreviewKey(String filename) {
        if (filename == null || filename.isEmpty()) return null;
        int dot = filename.lastIndexOf('.');
        String base = dot > 0 ? filename.substring(0, dot) : filename;
        int sep = base.lastIndexOf('_');
        if (sep <= 0 || sep >= base.length() - 1) return null;
        try {
            long dialogId = Long.parseLong(base.substring(0, sep));
            int messageId = Integer.parseInt(base.substring(sep + 1));
            if (dialogId == 0L || messageId <= 0) return null;
            return new long[]{dialogId, messageId};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void compactShadowPreviews(File shadowDir,
                                              long softCapBytes,
                                              long hardCapBytes,
                                              ColgramStorageOptimizer.ImageTranscoder transcoder,
                                              Context appCtx,
                                              EnforcementReport report) {
        long current = computeDirBytes(shadowDir);
        if (current <= softCapBytes) return;

        File[] files = shadowDir.listFiles();
        if (files == null || files.length == 0) return;
        List<File> previews = new ArrayList<>();
        for (File f : files) {
            if (f != null && f.isFile() && !".nomedia".equals(f.getName())) {
                previews.add(f);
            }
        }

        // Pass 1: Compact larger micro-previews (>22 KB) to smaller density when over softCap
        if (transcoder != null) {
            previews.sort((a, b) -> Long.compare(b.length(), a.length()));
            int tier1Budget = 64;
            for (File f : previews) {
                if (current <= softCapBytes || tier1Budget <= 0) break;
                long orig = f.length();
                if (orig <= 22L * 1024L) continue;
                File tmp = new File(f.getAbsolutePath() + ".cgtmp");
                try {
                    boolean ok = transcoder.transcode(f, tmp, ColgramStorageOptimizer.PRESET_MAX);
                    long newLen = (ok && tmp.isFile()) ? tmp.length() : 0L;
                    if (ok && newLen > 512L && newLen < (orig * 85L) / 100L) {
                        if (ColgramStorageOptimizer.atomicReplaceFile(tmp, f)) {
                            long saved = Math.max(0L, orig - f.length());
                            current -= saved;
                            report.shadowPreviewsCompacted++;
                            report.phaseBCompressedSavedBytes += saved;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (tmp.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    }
                }
                tier1Budget--;
            }
        }

        // Pass 2: Hard LRU eviction of oldest micro-previews ONLY if still above hardCapBytes
        if (current > hardCapBytes) {
            previews.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            ColgramDatabase db = null;
            if (appCtx != null) {
                try {
                    db = ColgramDatabase.getInstance(appCtx);
                } catch (Throwable ignored) {}
            }
            for (File f : previews) {
                if (current <= hardCapBytes) break;
                if (!f.isFile()) continue;
                long len = f.length();
                String fileName = f.getName();
                if (f.delete()) {
                    current -= len;
                    report.shadowPreviewsEvictedBytes += len;
                    if (db != null) {
                        long[] parsed = parseShadowPreviewKey(fileName);
                        if (parsed != null) {
                            try {
                                db.clearShadowPreviewPath(parsed[0], (int) parsed[1]);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        }
    }

    private static boolean compressTextFileWithGzip(File file, EnforcementReport report) {
        if (file == null || !file.isFile()) return false;
        if (file.getName().toLowerCase(Locale.ROOT).endsWith(".gz")) return false;
        long origLen = file.length();
        if (origLen < TEXT_COMPRESS_MIN_BYTES || isGzipFile(file)) return false;

        File targetGz = new File(file.getAbsolutePath() + ".gz");
        if (targetGz.exists()) return false;
        File tmpGz = new File(file.getAbsolutePath() + ".gz.cgtmp");
        try (FileInputStream in = new FileInputStream(file);
             GZIPOutputStream gzos = new GZIPOutputStream(new FileOutputStream(tmpGz)) {
                 {
                     def.setLevel(Deflater.BEST_COMPRESSION);
                 }
             }) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                gzos.write(buf, 0, n);
            }
            gzos.finish();
            gzos.flush();
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmpGz.delete();
            return false;
        }
        long gzLen = tmpGz.isFile() ? tmpGz.length() : origLen;
        if (gzLen <= 0L || gzLen > (origLen * 85L) / 100L) {
            //noinspection ResultOfMethodCallIgnored
            tmpGz.delete();
            return false;
        }
        if (!ColgramStorageOptimizer.atomicReplaceFile(tmpGz, targetGz)) {
            //noinspection ResultOfMethodCallIgnored
            tmpGz.delete();
            return false;
        }
        long mtime = file.lastModified();
        if (mtime > 0L) {
            //noinspection ResultOfMethodCallIgnored
            targetGz.setLastModified(mtime);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        ColgramStorageIndex.recordEntry(targetGz, origLen, gzLen, "", ColgramStorageIndex.STATE_COMPRESSED);
        report.compressedFilesCount++;
        report.phaseBCompressedSavedBytes += Math.max(0L, origLen - gzLen);
        return true;
    }

    private static boolean isGzipFile(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            return in.read() == 0x1f && in.read() == 0x8b;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void sleepYield(long yieldMs) {
        if (yieldMs <= 0L) return;
        try {
            Thread.sleep(yieldMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void collectPhaseBCandidates(File dir, int depth, Set<String> activePaths,
                                                long nowMs, List<File> out) {
        if (dir == null || !dir.isDirectory() || depth > 10) return;
        if (isProtectedDirectory(dir, depth)) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                collectPhaseBCandidates(child, depth + 1, activePaths, nowMs, out);
            } else {
                if (isProtectedFile(child, activePaths, nowMs, false)) continue;
                long age = (nowMs > 0L && child.lastModified() > 0L) ? (nowMs - child.lastModified()) : Long.MAX_VALUE;
                if (age < PHASE_B_SETTLE_MS) continue;
                String lower = child.getName().toLowerCase(Locale.ROOT);
                if ((isImageName(lower) && child.length() >= IMAGE_COMPRESS_MIN_BYTES)
                        || (isCompressibleLogFile(child) && child.length() >= TEXT_COMPRESS_MIN_BYTES)) {
                    out.add(child);
                }
            }
        }
    }

    private static long runPhaseCEviction(List<File> roots,
                                          long bytesToFree,
                                          long currentTotalBytes,
                                          long capBytes,
                                          Set<String> activePaths,
                                          long nowMs,
                                          long youngGraceMs,
                                          EnforcementReport report,
                                          long[] skippedYoungBytesOut) {
        if (bytesToFree <= 0L) return 0L;
        long emergencyCeilingBytes = capBytes > 0L
                ? (long) (capBytes * PHASE_C_EMERGENCY_CAP_MULTIPLIER)
                : Long.MAX_VALUE;
        boolean allowEmergencyUiEviction = capBytes > 0L && currentTotalBytes > emergencyCeilingBytes;
        List<EvictCandidate> candidates = new ArrayList<>();
        Set<String> seenPaths = new HashSet<>();
        for (File root : roots) {
            collectEvictCandidates(root, 0, activePaths, nowMs, youngGraceMs,
                    allowEmergencyUiEviction, seenPaths, candidates, skippedYoungBytesOut);
        }
        // Always evict non-UI cache files first (large >10 MB hogs, then LRU), preserving small
        // avatars/custom emojis/stickers unless hard emergency ceiling (>115% cap) remains breached.
        Collections.sort(candidates, new Comparator<EvictCandidate>() {
            @Override
            public int compare(EvictCandidate a, EvictCandidate b) {
                if (a.isUiAsset != b.isUiAsset) {
                    return a.isUiAsset ? 1 : -1;
                }
                if (a.isHog != b.isHog) {
                    return a.isHog ? -1 : 1;
                }
                int cmp = Long.compare(a.lruTimestamp, b.lruTimestamp);
                if (cmp != 0) return cmp;
                return Long.compare(b.size, a.size);
            }
        });

        long freed = 0L;
        boolean enteredEmergencyUiPass = false;
        for (EvictCandidate c : candidates) {
            if (freed >= bytesToFree) break;
            if (c.isUiAsset) {
                if (!allowEmergencyUiEviction) continue;
                long remaining = currentTotalBytes - freed;
                if (!enteredEmergencyUiPass) {
                    if (remaining <= emergencyCeilingBytes) break;
                    enteredEmergencyUiPass = true;
                } else if (remaining <= capBytes) {
                    break;
                }
            }
            if (!c.file.isFile() || ColgramStorageOptimizer.isPathActive(c.file, activePaths)) continue;
            long len = c.file.length();
            if (len <= 0L) continue;
            ColgramStorageIndex.Entry existing = ColgramStorageIndex.getEntry(c.file);
            long virtualOrigSize = existing != null ? Math.max(existing.origSize, len) : len;
            if (c.file.delete()) {
                ColgramStorageIndex.markDehydrated(c.file, virtualOrigSize, 0L, 0, "");
                freed += len;
                report.dehydratedStubsRecorded++;
            }
        }
        return freed;
    }

    private static void collectEvictCandidates(File dir, int depth, Set<String> activePaths,
                                               long nowMs, long youngGraceMs,
                                               boolean allowEmergencyUiEviction,
                                               Set<String> seenPaths, List<EvictCandidate> out,
                                               long[] skippedYoungBytesOut) {
        if (dir == null || !dir.isDirectory() || depth > 10) return;
        if (isProtectedDirectory(dir, depth)) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        long effectiveGrace = youngGraceMs >= 0L ? youngGraceMs : YOUNG_FILE_GRACE_MS;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                collectEvictCandidates(child, depth + 1, activePaths, nowMs, effectiveGrace,
                        allowEmergencyUiEviction, seenPaths, out, skippedYoungBytesOut);
            } else {
                if (isProtectedFile(child, activePaths, nowMs, false)) continue;
                if (effectiveGrace > 0L && nowMs > 0L) {
                    long mtime = child.lastModified();
                    if (mtime > 0L && (nowMs - mtime) < effectiveGrace) {
                        if (skippedYoungBytesOut != null && skippedYoungBytesOut.length > 0) {
                            skippedYoungBytesOut[0] += Math.max(0L, child.length());
                        }
                        continue;
                    }
                }
                if (!allowEmergencyUiEviction && isUiEssentialCacheAsset(child)) continue;
                String norm = ColgramStorageIndex.normalizePath(child);
                if (!seenPaths.add(norm)) continue;
                long len = child.length();
                if (len <= 0L) continue;
                ColgramStorageIndex.Entry entry = ColgramStorageIndex.getEntry(norm);
                long indexedTime = entry != null ? entry.updatedAtMs : 0L;
                long lru = Math.max(indexedTime, child.lastModified());
                out.add(new EvictCandidate(child, len, lru));
            }
        }
    }

    /** Protects small custom emojis/stickers (.tgs/.webp <= 128 KB) and Cache avatars/thumbs (.jpg <= 64 KB) from churn. */
    public static boolean isUiEssentialCacheAsset(File file) {
        if (file == null || !file.isFile()) return false;
        long len = file.length();
        if (len <= 0L) return false;
        String lowerName = file.getName().toLowerCase(Locale.ROOT);
        if ((lowerName.endsWith(".tgs") || lowerName.endsWith(".webp")) && len <= UI_CACHE_ASSET_MAX_BYTES) {
            return true;
        }
        if ((lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) && len <= UI_AVATAR_CACHE_MAX_BYTES) {
            String normLower = ColgramStorageIndex.normalizePath(file).toLowerCase(Locale.ROOT);
            return normLower.contains("/cache/");
        }
        return false;
    }

    /** Strictly protects user vaults, models, DBs, keys, wallpapers, active files, and <5 min files. */
    public static boolean isProtectedFile(File file, Set<String> activePaths, long nowMs, boolean checkYoungGrace) {
        if (file == null || !file.isFile()) return true;
        String name = file.getName();
        String lowerName = name.toLowerCase(Locale.ROOT);
        if (".nomedia".equals(lowerName)
                || "colgram_storage_index_v1.tsv.gz".equals(lowerName)
                || "messages_log.jsonl".equals(lowerName)
                || "messages_log.1.jsonl.gz".equals(lowerName)
                || "colgram_config.xml".equals(lowerName)) {
            return true;
        }
        if (lowerName.endsWith(".db")
                || lowerName.endsWith(".db-wal")
                || lowerName.endsWith(".db-shm")
                || lowerName.endsWith(".db-journal")
                || lowerName.endsWith(".sqlite")
                || lowerName.endsWith(".sqlite3")
                || lowerName.endsWith(".enc")
                || lowerName.endsWith(".key")
                || lowerName.endsWith(".keystore")
                || lowerName.endsWith(".gguf")
                || lowerName.endsWith(".onnx")
                || lowerName.endsWith(".tflite")
                || lowerName.endsWith(".py")
                || lowerName.endsWith(".pyc")
                || lowerName.endsWith(".cgb")
                || lowerName.endsWith(".cgorig")) {
            return true;
        }
        String normLower = ColgramStorageIndex.normalizePath(file).toLowerCase(Locale.ROOT);
        if (normLower.contains("/plugins/")
                || normLower.contains("/colgram_inbox/")
                || normLower.contains("/colgram_private_backup/")
                || normLower.contains("/shadow_previews/")
                || normLower.contains("/colgram_vault/")
                || normLower.contains("/colgram_wallpapers/")
                || normLower.contains("/media_history/")
                || normLower.contains("/colgram_preserved/")
                || normLower.contains("/koliti_models/")
                || normLower.contains("/colgram_ai_models/")
                || normLower.contains("/models/")
                || normLower.contains("/shared_prefs/")) {
            return true;
        }
        if (normLower.contains("/colgram_ota/")) {
            return true;
        }
        if ((lowerName.endsWith(".apk") || lowerName.endsWith(".apk.part") || lowerName.endsWith(".apk.tmp"))
                && ColgramUpdater.isDownloadActive()) {
            return true;
        }
        if (normLower.contains("/koliti_media/") && (lowerName.endsWith(".bin") || lowerName.endsWith(".pt"))) {
            return true;
        }
        if (ColgramInfiniteStorage.isAntiDeletePinned(file)) {
            return true;
        }
        if (ColgramStorageOptimizer.isPathActive(file, activePaths)) {
            return true;
        }
        if (checkYoungGrace && nowMs > 0L) {
            long mtime = file.lastModified();
            if (mtime > 0L && (nowMs - mtime) < YOUNG_FILE_GRACE_MS) {
                return true;
            }
        }
        return false;
    }

    public static boolean isProtectedDirectoryName(String dirName) {
        if (dirName == null || dirName.isEmpty()) return false;
        String lower = dirName.toLowerCase(Locale.ROOT);
        return "plugins".equals(lower)
                || "colgram_inbox".equals(lower)
                || "colgram_private_backup".equals(lower)
                || "shadow_previews".equals(lower)
                || "colgram_vault".equals(lower)
                || "colgram_wallpapers".equals(lower)
                || "media_history".equals(lower)
                || "colgram_preserved".equals(lower)
                || "koliti_models".equals(lower)
                || "colgram_ai_models".equals(lower)
                || "models".equals(lower)
                || "shared_prefs".equals(lower)
                || "databases".equals(lower)
                || ".colgram_cas".equals(lower);
    }

    private static boolean isProtectedDirectory(File dir, int depth) {
        if (dir == null) return true;
        return isProtectedDirectoryName(dir.getName());
    }

    private static boolean isImageName(String lower) {
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg");
    }

    private static boolean isCompressibleLogFile(File file) {
        if (file == null) return false;
        String lower = file.getName().toLowerCase(Locale.ROOT);
        if (lower.startsWith("colgram_") || lower.startsWith("messages_log")) return false;
        if (!lower.endsWith(".log")) return false;
        String normLower = ColgramStorageIndex.normalizePath(file).toLowerCase(Locale.ROOT);
        return normLower.contains("/logs/")
                || normLower.contains("/cache/")
                || normLower.contains("/.colgram_cache/");
    }

    public static long computeManagedBytes(Collection<File> roots, File filesDir, Set<String> activePaths) {
        long total = 0L;
        Set<String> seen = new HashSet<>();
        if (roots != null) {
            for (File root : roots) {
                total += accumulateBytesDedup(root, 0, seen);
            }
        }
        if (filesDir != null) {
            File log = new File(filesDir, "messages_log.jsonl");
            if (log.isFile() && seen.add(ColgramStorageIndex.normalizePath(log))) {
                total += log.length();
            }
            File logGz = new File(filesDir, "messages_log.1.jsonl.gz");
            if (logGz.isFile() && seen.add(ColgramStorageIndex.normalizePath(logGz))) {
                total += logGz.length();
            }
        }
        return total;
    }

    private static long accumulateBytesDedup(File dir, int depth, Set<String> seenFiles) {
        if (dir == null || !dir.isDirectory() || depth > 10) return 0L;
        if (isProtectedDirectoryName(dir.getName())) {
            return 0L;
        }
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long total = 0L;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                total += accumulateBytesDedup(child, depth + 1, seenFiles);
            } else {
                String norm = ColgramStorageIndex.normalizePath(child);
                if (seenFiles.add(norm)) {
                    total += Math.max(0L, child.length());
                }
            }
        }
        return total;
    }

    public static long computeDirBytes(File dir) {
        if (dir == null || !dir.isDirectory()) return 0L;
        long[] stats = ColgramStorageSandbox.computeDirStats(dir);
        return stats.length > 1 ? stats[1] : 0L;
    }

    public static VirtualStorageStats getVirtualStorageStats(Context context) {
        VirtualStorageStats stats = new VirtualStorageStats();
        if (context == null) return stats;
        ColgramShieldConfig.init(context);
        ColgramStorageIndex.init(context.getFilesDir());

        List<File> roots = collectAllManagedRoots(context);
        File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(context);
        long managed = computeManagedBytes(roots, context.getFilesDir(), Collections.emptySet());
        long[] shadowStats = shadowDir != null ? ColgramStorageSandbox.computeDirStats(shadowDir) : new long[]{0L, 0L};

        stats.shadowVaultFilesCount = (int) shadowStats[0];
        stats.shadowVaultBytes = shadowStats[1];
        stats.physicalBytes = managed + stats.shadowVaultBytes;
        trackedCacheBytes.set(stats.physicalBytes);

        stats.capBytes = ColgramShieldConfig.isStorageCapEnabled() ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        stats.savedByCompressionBytes = ColgramStorageIndex.getTotalCompressionSavedBytes();
        stats.dehydratedBytes = ColgramStorageIndex.getTotalDehydratedBytes();
        stats.dehydratedFilesCount = ColgramStorageIndex.getDehydratedCount();
        stats.virtualCatalogBytes = Math.max(stats.physicalBytes,
                stats.physicalBytes + stats.savedByCompressionBytes + stats.dehydratedBytes);
        return stats;
    }

    public static String getVirtualStorageStatsSummary(Context context) {
        VirtualStorageStats s = getVirtualStorageStats(context);
        StringBuilder sb = new StringBuilder();
        sb.append("Физически: ").append(formatSize(s.physicalBytes));
        if (s.capBytes > 0L) {
            sb.append(" / ").append(formatSize(s.capBytes));
        } else {
            sb.append(" / Безлимит");
        }
        sb.append(" · Виртуально: ").append(formatSize(s.virtualCatalogBytes));
        if (s.savedByCompressionBytes > 0L) {
            sb.append(" · Сжато: ").append(formatSize(s.savedByCompressionBytes));
        }
        if (s.shadowVaultFilesCount > 0) {
            sb.append(" · Shadow превью: ").append(s.shadowVaultFilesCount)
              .append(" (").append(formatSize(s.shadowVaultBytes)).append(")");
        }
        return sb.toString();
    }

    /** Captures both VirtualStorageStats and DiskBreakdown in a single deduplicated disk walk. */
    public static StorageSnapshot captureStorageSnapshot(Context context) {
        VirtualStorageStats stats = new VirtualStorageStats();
        DiskBreakdown bd = new DiskBreakdown();
        if (context == null) {
            return new StorageSnapshot(stats, bd);
        }
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        ColgramConfig.init(appCtx);
        ColgramShieldConfig.init(appCtx);
        ColgramStorageIndex.init(appCtx.getFilesDir());

        List<File> roots = collectAllManagedRoots(appCtx);
        File filesDir = appCtx.getFilesDir();
        File extInbox = appCtx.getExternalFilesDir("colgram_inbox");
        File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(appCtx);
        long[] shadowStats = new long[]{0L, 0L};
        bd = computeDiskBreakdownInternal(roots, filesDir, extInbox, shadowDir, shadowStats);

        stats.shadowVaultFilesCount = (int) shadowStats[0];
        stats.shadowVaultBytes = shadowStats[1];
        stats.physicalBytes = bd.managedCacheBytes;
        trackedCacheBytes.set(bd.managedCacheBytes);
        lastFullDiskScanAtMs = System.currentTimeMillis();

        stats.capBytes = ColgramShieldConfig.isStorageCapEnabled() ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        stats.savedByCompressionBytes = ColgramStorageIndex.getTotalCompressionSavedBytes();
        stats.dehydratedBytes = ColgramStorageIndex.getTotalDehydratedBytes();
        stats.dehydratedFilesCount = ColgramStorageIndex.getDehydratedCount();
        stats.virtualCatalogBytes = Math.max(stats.physicalBytes,
                stats.physicalBytes + stats.savedByCompressionBytes + stats.dehydratedBytes);
        return new StorageSnapshot(stats, bd);
    }

    public static DiskBreakdown computeDiskBreakdown(Context context) {
        return captureStorageSnapshot(context).diskBreakdown;
    }

    /** Pure-Java live breakdown scanner across all managed & vault/DB/model directories (single walk). */
    public static DiskBreakdown computeDiskBreakdown(Collection<File> roots, File filesDir,
                                                     File externalInboxDir, File shadowPreviewsDir) {
        return computeDiskBreakdownInternal(roots, filesDir, externalInboxDir, shadowPreviewsDir, new long[]{0L, 0L});
    }

    private static DiskBreakdown computeDiskBreakdownInternal(Collection<File> roots, File filesDir,
                                                              File externalInboxDir, File shadowPreviewsDir,
                                                              long[] shadowStatsOut) {
        DiskBreakdown bd = new DiskBreakdown();
        Set<String> seen = new HashSet<>();
        List<File> safeRoots = dedupRoots(roots);
        String shadowCanon = (shadowPreviewsDir != null && shadowPreviewsDir.isDirectory())
                ? canonicalKey(shadowPreviewsDir).toLowerCase(Locale.ROOT)
                : "";
        String extInboxCanon = (externalInboxDir != null && externalInboxDir.isDirectory())
                ? canonicalKey(externalInboxDir).toLowerCase(Locale.ROOT)
                : "";

        for (File managedRoot : safeRoots) {
            accumulateBreakdownRecursive(managedRoot, 0, seen, bd, true, false,
                    shadowCanon, extInboxCanon, shadowStatsOut);
        }

        List<File> extraDirs = new ArrayList<>();
        if (filesDir != null) {
            for (String sub : new String[]{
                    "colgram_vault", "media_history", "colgram_wallpapers",
                    "colgram_private_backup", "colgram_inbox", "colgram_ai_models",
                    "koliti_models", "koliti_tts_engine", "koliti_asr_engine",
                    "colgram_bot_cache", "koliti_tts", "logs",
                    "malformed_database", "rasterized/wallpaper", "cache"
            }) {
                File d = new File(filesDir, sub);
                if (d.isDirectory()) extraDirs.add(d);
            }
            File parentDir = filesDir.getParentFile();
            if (parentDir != null) {
                File dbDir = new File(parentDir, "databases");
                if (dbDir.isDirectory()) extraDirs.add(dbDir);
            }
            File[] rootFiles = filesDir.listFiles();
            if (rootFiles != null) {
                for (File rf : rootFiles) {
                    if (rf == null || !rf.isFile()) continue;
                    String rl = rf.getName().toLowerCase(Locale.ROOT);
                    if (rl.contains(".db") || rl.endsWith(".sqlite") || rl.endsWith(".sqlite3")
                            || rl.startsWith("messages_log") || rl.endsWith(".log")) {
                        boolean isManagedLog = "messages_log.jsonl".equals(rl) || "messages_log.1.jsonl.gz".equals(rl);
                        classifyFileIntoBreakdown(rf, seen, bd, isManagedLog, shadowCanon, extInboxCanon, shadowStatsOut);
                    }
                }
            }
        }
        if (externalInboxDir != null && externalInboxDir.isDirectory()) {
            extraDirs.add(externalInboxDir);
        }
        if (shadowPreviewsDir != null && shadowPreviewsDir.isDirectory()) {
            extraDirs.add(shadowPreviewsDir);
        }
        for (File dir : dedupRoots(extraDirs)) {
            accumulateBreakdownRecursive(dir, 0, seen, bd, false, false,
                    shadowCanon, extInboxCanon, shadowStatsOut);
        }
        bd.totalAppFilesBytes = bd.videoBytes + bd.photoBytes + bd.documentsAndInboxBytes
                + bd.voiceAudioBytes + bd.cacheStickersStoriesBytes
                + bd.archiveVaultDbBytes + bd.aiModelsBytes;
        return bd;
    }

    private static void accumulateBreakdownRecursive(File dir, int depth, Set<String> seen, DiskBreakdown bd,
                                                     boolean inManagedRoot, boolean inProtectedDir,
                                                     String shadowCanon, String extInboxCanon,
                                                     long[] shadowStatsOut) {
        if (dir == null || !dir.isDirectory() || depth > 10) return;
        boolean nextProtected = inProtectedDir || isProtectedDirectoryName(dir.getName());
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                accumulateBreakdownRecursive(child, depth + 1, seen, bd,
                        inManagedRoot, nextProtected, shadowCanon, extInboxCanon, shadowStatsOut);
            } else {
                classifyFileIntoBreakdown(child, seen, bd, inManagedRoot && !nextProtected,
                        shadowCanon, extInboxCanon, shadowStatsOut);
            }
        }
    }

    private static void classifyFileIntoBreakdown(File file, Set<String> seen, DiskBreakdown bd,
                                                  boolean countAsManagedCache,
                                                  String shadowCanon, String extInboxCanon,
                                                  long[] shadowStatsOut) {
        if (file == null || !file.isFile()) return;
        String name = file.getName();
        if (".nomedia".equals(name)) return;
        String norm = ColgramStorageIndex.normalizePath(file);
        if (!seen.add(norm)) return;
        long len = Math.max(0L, file.length());
        if (len <= 0L) return;

        String pathLower = norm.toLowerCase(Locale.ROOT);
        String nameLower = name.toLowerCase(Locale.ROOT);
        boolean inShadow = !shadowCanon.isEmpty() && pathLower.startsWith(shadowCanon + "/");
        if (inShadow) {
            if (shadowStatsOut != null && shadowStatsOut.length >= 2) {
                shadowStatsOut[0] += 1L;
                shadowStatsOut[1] += len;
            }
            bd.managedCacheBytes += len;
        } else if (countAsManagedCache) {
            bd.managedCacheBytes += len;
        }

        if (pathLower.contains("/colgram_ai_models/")
                || pathLower.contains("/koliti_models/")
                || pathLower.contains("/koliti_tts_engine/")
                || pathLower.contains("/koliti_asr_engine/")
                || pathLower.contains("/koliti_vision_tmp/")
                || pathLower.contains("/koliti_tts_espeak/")
                || pathLower.contains("/koliti_tts_fallback/")
                || pathLower.contains("/koliti_asr_fallback/")
                || pathLower.contains("/models/")
                || nameLower.endsWith(".gguf")
                || nameLower.endsWith(".onnx")
                || nameLower.endsWith(".tflite")) {
            bd.aiModelsBytes += len;
        } else if (pathLower.contains("/colgram_vault/")
                || pathLower.contains("/shadow_previews/")
                || pathLower.contains("/media_history/")
                || pathLower.contains("/colgram_private_backup/")
                || pathLower.contains("/colgram_wallpapers/")
                || pathLower.contains("/.colgram_cas/")
                || pathLower.contains("/databases/")
                || nameLower.endsWith(".db")
                || nameLower.endsWith(".db-wal")
                || nameLower.endsWith(".db-shm")
                || nameLower.endsWith(".db-journal")
                || nameLower.endsWith(".sqlite")
                || nameLower.endsWith(".sqlite3")
                || nameLower.endsWith(".cgb")
                || nameLower.endsWith(".enc")
                || nameLower.endsWith(".key")) {
            bd.archiveVaultDbBytes += len;
        } else if (pathLower.contains("/colgram_inbox/")
                || (!extInboxCanon.isEmpty() && pathLower.startsWith(extInboxCanon + "/"))
                || pathLower.contains("/documents/")
                || pathLower.contains("/download/")
                || nameLower.endsWith(".apk")
                || nameLower.endsWith(".apk.tmp")
                || nameLower.endsWith(".pdf")
                || nameLower.endsWith(".zip")
                || nameLower.endsWith(".rar")
                || nameLower.endsWith(".7z")) {
            bd.documentsAndInboxBytes += len;
        } else if (pathLower.contains("/video/")
                || nameLower.endsWith(".mp4")
                || nameLower.endsWith(".mkv")
                || nameLower.endsWith(".webm")
                || nameLower.endsWith(".mov")
                || nameLower.endsWith(".avi")) {
            bd.videoBytes += len;
        } else if (pathLower.contains("/images/")
                || nameLower.endsWith(".jpg")
                || nameLower.endsWith(".jpeg")
                || nameLower.endsWith(".png")) {
            bd.photoBytes += len;
        } else if (pathLower.contains("/audio/")
                || pathLower.contains("/koliti_tts/")
                || nameLower.endsWith(".ogg")
                || nameLower.endsWith(".opus")
                || nameLower.endsWith(".mp3")
                || nameLower.endsWith(".m4a")
                || nameLower.endsWith(".wav")
                || nameLower.endsWith(".aac")) {
            bd.voiceAudioBytes += len;
        } else if (pathLower.contains("/cache/")
                || pathLower.contains("/acache/")
                || pathLower.contains("/logs/")
                || pathLower.contains("/colgram_bot_cache/")
                || pathLower.contains("/malformed_database/")
                || nameLower.endsWith(".tgs")
                || nameLower.endsWith(".webp")
                || nameLower.endsWith(".pcache2")
                || nameLower.endsWith(".temp")
                || nameLower.endsWith(".preload")
                || nameLower.endsWith(".log")
                || nameLower.endsWith(".gz")) {
            bd.cacheStickersStoriesBytes += len;
        } else if (pathLower.contains("/telegram files/")
                || pathLower.contains("/colgram/files/")) {
            bd.documentsAndInboxBytes += len;
        } else {
            bd.cacheStickersStoriesBytes += len;
        }
    }

    /** Returns true when Singular Infinite Cloud Storage (Cloud ∞ + finite local cache cap) is active. */
    public static boolean isSingularInfiniteModeEnabled() {
        return ColgramShieldConfig.isStorageCapEnabled()
                && !ColgramConfig.isUnlimitedMemoryEnabled()
                && ColgramShieldConfig.getStorageHardCapBytes() > 0L
                && ColgramShieldConfig.isInfiniteVirtualStorageEnabled();
    }

    /** Toggles Singular Infinite Cloud Storage synchronously across ShieldConfig, UnlimitedMemory, and mainconfig. */
    public static void setSingularInfiniteModeEnabled(Context context, boolean enabled) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        ColgramConfig.init(appCtx);
        ColgramShieldConfig.init(appCtx);
        ColgramShieldConfig.setInfiniteVirtualStorageEnabled(enabled);
        if (enabled) {
            int capMb = ColgramShieldConfig.getStorageHardCapMb();
            if (capMb <= 0) capMb = ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB;
            ColgramUnlimitedMemory.applyStorageCap(appCtx, capMb);
        } else {
            ColgramUnlimitedMemory.applyStorageCap(appCtx, 0);
        }
    }

    /** UI-thread-safe subtitle for Settings storage cap row (reads only cached state, zero disk I/O). */
    public static String formatSingularSettingsSubtitle(Context context) {
        if (context != null) {
            ColgramConfig.init(context);
            ColgramShieldConfig.init(context);
        }
        long capBytes = ColgramShieldConfig.getStorageHardCapBytes();
        long tracked = trackedCacheBytes.get();
        if (capBytes > 0L) {
            int mb = ColgramShieldConfig.getStorageHardCapMb();
            String capLabel = (mb >= 1024 && (mb % 1024) == 0)
                    ? ((mb / 1024) + " ГБ")
                    : (mb + " МБ");
            if (tracked >= 0L) {
                return "Локально: " + formatSize(tracked) + " / " + capLabel + " · Облако: ∞";
            }
            return capLabel + " на диске · Облако Telegram: ∞";
        }
        if (tracked >= 0L) {
            return "Локально: " + formatSize(tracked) + " / Без лимита · Облако: ∞";
        }
        return "Без локальной квоты · Облако: ∞";
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < MB) return String.format(Locale.US, "%.1f KB", bytes / 1024.0d);
        if (bytes < 1024L * MB) return String.format(Locale.US, "%.1f MB", bytes / (double) MB);
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0d * MB));
    }

    private static String canonicalKey(File dir) {
        if (dir == null) return "";
        String key;
        try {
            key = ColgramStorageIndex.normalizePath(dir.getCanonicalPath());
        } catch (Throwable ignored) {
            key = ColgramStorageIndex.normalizePath(dir.getAbsolutePath());
        }
        while (key.length() > 1 && key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        return key;
    }

    /** Deduplicates exact canonical paths AND prunes nested child roots covered by an ancestor root. */
    public static List<File> dedupRoots(Collection<File> roots) {
        List<File> out = new ArrayList<>();
        if (roots == null) return out;
        List<String> keys = new ArrayList<>();
        List<File> dirs = new ArrayList<>();
        Set<String> seenExact = new LinkedHashSet<>();
        for (File r : roots) {
            if (r == null || !r.isDirectory()) continue;
            String key = canonicalKey(r);
            if (!key.isEmpty() && seenExact.add(key)) {
                keys.add(key);
                dirs.add(r);
            }
        }
        List<Integer> order = new ArrayList<>(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            order.add(i);
        }
        order.sort((a, b) -> Integer.compare(keys.get(a).length(), keys.get(b).length()));
        List<String> keptKeys = new ArrayList<>();
        for (int idx : order) {
            String key = keys.get(idx);
            boolean covered = false;
            for (String parent : keptKeys) {
                if (key.equals(parent) || ("/".equals(parent) ? key.startsWith("/") : key.startsWith(parent + "/"))) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                keptKeys.add(key);
                out.add(dirs.get(idx));
            }
        }
        return out;
    }

    private static boolean isDeviceCharging(Context ctx) {
        return ColgramPowerGuard.isCharging(ctx);
    }

    private static boolean isThermalSevere(Context ctx) {
        return ColgramPowerGuard.isThermalThrottled(ctx);
    }
}
