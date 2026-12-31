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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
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
    public static final long ACACHE_PHASE_A_MAX_BYTES = 64L * MB;
    public static final long ACACHE_PHASE_A_MAX_AGE_MS = 7L * 24L * 3600_000L;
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
    public static final int MESSAGES_LOG_ROTATE_SLOTS = 3;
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
    public static final long[] ZERO_RECLAIM_BACKOFF_STEPS_MS = new long[]{
            2L * 60L * 1000L,
            5L * 60L * 1000L,
            15L * 60L * 1000L,
            30L * 60L * 1000L
    };
    public static final long ZERO_RECLAIM_GROWTH_RESET_MIN_BYTES = 16L * MB;
    public static final double ZERO_RECLAIM_GROWTH_RESET_RATIO = 0.10d;
    public static final double EMERGENCY_OVERCAP_MULTIPLIER = 1.50d;
    public static final long BG_FULL_SCAN_MAX_INTERVAL_MS = 6L * 3600L * 1000L;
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
    private static final long UI_WEBM_STICKER_CACHE_MAX_BYTES = 256L * 1024L;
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

        public long getTotalFreedBytes() {
            return Math.max(0L, phaseAReclaimedBytes)
                    + Math.max(0L, phaseBCompressedSavedBytes)
                    + Math.max(0L, phaseCEvictedBytes)
                    + Math.max(0L, shadowPreviewsEvictedBytes);
        }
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
        final String normPath;
        final long size;
        final long lruTimestamp;
        final boolean isHog;
        final boolean isUiAsset;

        EvictCandidate(File file, String normPath, long size, long lruTimestamp, boolean isUiAsset) {
            this.file = file;
            this.normPath = normPath;
            this.size = size;
            this.lruTimestamp = lruTimestamp;
            this.isHog = size >= CACHE_HOG_THRESHOLD_BYTES;
            this.isUiAsset = isUiAsset;
        }
    }

    private static final class FileMeta {
        final File file;
        final String normPath;
        long length;
        final long lastModified;
        final String lowerName;

        FileMeta(File file, String normPath, long length, long lastModified, String lowerName) {
            this.file = file;
            this.normPath = normPath;
            this.length = length;
            this.lastModified = lastModified;
            this.lowerName = lowerName;
        }
    }

    private static final class PhaseATargets {
        final String filesLogsKey;
        final String kolitiTtsKey;
        final String botCacheKey;
        final String malformedDbKey;
        final String aiModelsKey;
        final String mediaHistoryKey;
        final boolean collectAiPartials;

        PhaseATargets(File filesDir, boolean collectMediaHistory, boolean aiDownloadRunning, RootScanResult scan) {
            if (filesDir == null) {
                filesLogsKey = "";
                kolitiTtsKey = "";
                botCacheKey = "";
                malformedDbKey = "";
                aiModelsKey = "";
                mediaHistoryKey = "";
                collectAiPartials = false;
                scan.scannedFilesLogs = true;
                scan.scannedKolitiTts = true;
                scan.scannedBotCache = true;
                scan.scannedMalformedDb = true;
                scan.scannedAiModels = true;
                scan.scannedMediaHistory = true;
                return;
            }
            filesLogsKey = existingDirKey(new File(filesDir, "logs"));
            if (filesLogsKey.isEmpty()) scan.scannedFilesLogs = true;

            kolitiTtsKey = existingDirKey(new File(filesDir, "koliti_tts"));
            if (kolitiTtsKey.isEmpty()) scan.scannedKolitiTts = true;

            botCacheKey = existingDirKey(new File(filesDir, "colgram_bot_cache"));
            if (botCacheKey.isEmpty()) scan.scannedBotCache = true;

            malformedDbKey = existingDirKey(new File(filesDir, "malformed_database"));
            if (malformedDbKey.isEmpty()) scan.scannedMalformedDb = true;

            collectAiPartials = !aiDownloadRunning;
            aiModelsKey = collectAiPartials ? existingDirKey(new File(filesDir, "colgram_ai_models")) : "";
            if (aiModelsKey.isEmpty()) scan.scannedAiModels = true;

            mediaHistoryKey = collectMediaHistory ? existingDirKey(new File(filesDir, "media_history")) : "";
            if (mediaHistoryKey.isEmpty()) scan.scannedMediaHistory = true;
        }

        private static String existingDirKey(File dir) {
            return (dir != null && dir.isDirectory()) ? canonicalKey(dir) : "";
        }
    }

    private static final class RootScanResult {
        long totalBytes;
        long skippedYoungBytes;
        final Set<String> seenFiles = new HashSet<>();
        final List<FileMeta> acacheFiles = new ArrayList<>();
        final List<FileMeta> logsFiles = new ArrayList<>();
        final List<FileMeta> kolitiTtsFiles = new ArrayList<>();
        final List<FileMeta> botCacheFiles = new ArrayList<>();
        final List<FileMeta> malformedDbFiles = new ArrayList<>();
        final List<FileMeta> aiModelPartialFiles = new ArrayList<>();
        final List<FileMeta> mediaHistoryFiles = new ArrayList<>();
        boolean scannedFilesLogs;
        boolean scannedKolitiTts;
        boolean scannedBotCache;
        boolean scannedMalformedDb;
        boolean scannedAiModels;
        boolean scannedMediaHistory;
        final Set<String> seenCasKeys = new HashSet<>();
        final List<File> casDirs = new ArrayList<>();
        final List<FileMeta> staleTempFiles = new ArrayList<>();
        final List<File> downloadApks = new ArrayList<>();
        final List<FileMeta> phaseBCandidates = new ArrayList<>();
        final List<EvictCandidate> evictCandidates = new ArrayList<>();

        long subtractIfCounted(File f, long deletedBytes) {
            if (f == null || deletedBytes <= 0L) return 0L;
            return subtractIfCountedNormalized(ColgramStorageIndex.normalizePath(f), deletedBytes);
        }

        long subtractIfCountedNormalized(String norm, long deletedBytes) {
            if (norm == null || norm.isEmpty() || deletedBytes <= 0L) return 0L;
            if (seenFiles.remove(norm)) {
                totalBytes = Math.max(0L, totalBytes - deletedBytes);
                return deletedBytes;
            }
            return 0L;
        }
    }

    private static final Object BACKOFF_LOCK = new Object();
    private static final AtomicLong trackedCacheBytes = new AtomicLong(-1L);
    private static final AtomicBoolean enforceRunning = new AtomicBoolean(false);
    private static final AtomicBoolean dirtySinceLastScan = new AtomicBoolean(false);
    private static final AtomicBoolean postGraceRecheckScheduled = new AtomicBoolean(false);
    private static volatile long lastEnforceAtMs = 0L;
    private static volatile long lastFullDiskScanAtMs = 0L;
    private static volatile long lastBgEnforceAtMs = 0L;
    private static volatile int consecutiveZeroReclaimScans = 0;
    private static volatile long nextEligibleZeroReclaimAtMs = 0L;
    private static volatile long zeroReclaimBaselineBytes = -1L;
    private static volatile long zeroReclaimBaselineCapBytes = -1L;
    private static volatile long lastFullScanCapBytes = -1L;
    private static volatile ScheduledExecutorService executor;

    private ColgramStorageCapEnforcer() {
    }

    private static ScheduledExecutorService getExecutor() {
        ScheduledExecutorService ex = executor;
        if (ex == null || ex.isShutdown()) {
            synchronized (ColgramStorageCapEnforcer.class) {
                ex = executor;
                if (ex == null || ex.isShutdown()) {
                    ScheduledThreadPoolExecutor ste = new ScheduledThreadPoolExecutor(1, r -> {
                        Thread t = new Thread(r, "colgram-cap-enforcer");
                        t.setDaemon(true);
                        return t;
                    });
                    ste.setKeepAliveTime(45L, TimeUnit.SECONDS);
                    ste.allowCoreThreadTimeOut(true);
                    ste.setRemoveOnCancelPolicy(true);
                    ex = ste;
                    executor = ex;
                }
            }
        }
        return ex;
    }

    /** Exponential zero-reclaim backoff schedule: 2m -> 5m -> 15m -> 30m (capped at 30m). */
    public static long computeZeroReclaimBackoffMs(int consecutiveCount) {
        if (consecutiveCount <= 0) return 0L;
        int idx = Math.min(consecutiveCount - 1, ZERO_RECLAIM_BACKOFF_STEPS_MS.length - 1);
        return ZERO_RECLAIM_BACKOFF_STEPS_MS[idx];
    }

    static boolean hasSignificantGrowthSinceZeroReclaim(long currentBytes, long baselineBytes, long capBytes) {
        if (currentBytes < 0L || baselineBytes < 0L || currentBytes <= baselineBytes) {
            return false;
        }
        long growth = currentBytes - baselineBytes;
        if (growth >= ZERO_RECLAIM_GROWTH_RESET_MIN_BYTES) {
            return true;
        }
        long ref = baselineBytes > 0L ? baselineBytes : capBytes;
        if (ref > 0L) {
            long pctThreshold = Math.max(1L, (long) (ref * ZERO_RECLAIM_GROWTH_RESET_RATIO));
            return growth >= pctThreshold;
        }
        return false;
    }

    static boolean isHardEmergencyOvercap(long trackedBytes, long capBytes) {
        return capBytes > 0L && trackedBytes >= (long) (capBytes * EMERGENCY_OVERCAP_MULTIPLIER);
    }

    static boolean shouldDeferForThermalOrCoolLock(long trackedBytes, long capBytes,
                                                   boolean thermalSevere, boolean warmOrHot,
                                                   boolean coolLock) {
        if (!thermalSevere && !warmOrHot && !coolLock) {
            return false;
        }
        // Honor Cool-Lock and thermal guards on non-critical / soft-overcap scans;
        // still enforce hard emergency (>= 1.5x cap) safely with zero-reclaim backoff.
        return !isHardEmergencyOvercap(trackedBytes, capBytes);
    }

    static void resetZeroReclaimBackoff() {
        synchronized (BACKOFF_LOCK) {
            consecutiveZeroReclaimScans = 0;
            nextEligibleZeroReclaimAtMs = 0L;
            zeroReclaimBaselineBytes = -1L;
            zeroReclaimBaselineCapBytes = -1L;
        }
    }

    static boolean maybeResetZeroReclaimBackoff(long currentBytes, long capBytes) {
        if (consecutiveZeroReclaimScans <= 0 && nextEligibleZeroReclaimAtMs <= 0L) {
            return false;
        }
        synchronized (BACKOFF_LOCK) {
            if (consecutiveZeroReclaimScans <= 0 && nextEligibleZeroReclaimAtMs <= 0L) {
                return false;
            }
            boolean capShrank = capBytes > 0L && zeroReclaimBaselineCapBytes > 0L
                    && capBytes < zeroReclaimBaselineCapBytes;
            boolean significantGrowth = hasSignificantGrowthSinceZeroReclaim(
                    currentBytes, zeroReclaimBaselineBytes, capBytes);
            boolean droppedBelowWatermark = capBytes > 0L && currentBytes >= 0L
                    && currentBytes < (long) (capBytes * 0.85d);
            if (capShrank || significantGrowth || droppedBelowWatermark) {
                consecutiveZeroReclaimScans = 0;
                nextEligibleZeroReclaimAtMs = 0L;
                zeroReclaimBaselineBytes = -1L;
                zeroReclaimBaselineCapBytes = -1L;
                return true;
            }
            return false;
        }
    }

    static boolean isZeroReclaimBackoffActive(long nowMs) {
        long nextAt = nextEligibleZeroReclaimAtMs;
        if (nextAt <= 0L || nowMs <= 0L || nowMs >= nextAt) {
            return false;
        }
        long maxBackoff = ZERO_RECLAIM_BACKOFF_STEPS_MS[ZERO_RECLAIM_BACKOFF_STEPS_MS.length - 1];
        if ((nextAt - nowMs) > maxBackoff) {
            resetZeroReclaimBackoff();
            return false;
        }
        return true;
    }

    static long recordScanOutcomeForBackoff(boolean capEnabled, long capBytes, boolean manualOrForce,
                                            long bytesBefore, long bytesAfter, long totalFreedBytes,
                                            long nowMs) {
        synchronized (BACKOFF_LOCK) {
            lastFullScanCapBytes = (capEnabled && capBytes > 0L) ? capBytes : 0L;
            boolean reclaimedSpace = totalFreedBytes > 0L || bytesAfter < bytesBefore;
            long watermark = capBytes > 0L ? (long) (capBytes * 0.85d) : Long.MAX_VALUE;
            if (manualOrForce || reclaimedSpace || !capEnabled || capBytes <= 0L || bytesAfter < watermark) {
                consecutiveZeroReclaimScans = 0;
                nextEligibleZeroReclaimAtMs = 0L;
                zeroReclaimBaselineBytes = -1L;
                zeroReclaimBaselineCapBytes = -1L;
                return 0L;
            }
            boolean capShrank = zeroReclaimBaselineCapBytes > 0L && capBytes < zeroReclaimBaselineCapBytes;
            boolean grewSignificantly = hasSignificantGrowthSinceZeroReclaim(
                    bytesAfter, zeroReclaimBaselineBytes, capBytes);
            int nextCount = (capShrank || grewSignificantly)
                    ? 1
                    : Math.min(consecutiveZeroReclaimScans + 1, ZERO_RECLAIM_BACKOFF_STEPS_MS.length);
            long backoffMs = computeZeroReclaimBackoffMs(nextCount);
            consecutiveZeroReclaimScans = nextCount;
            nextEligibleZeroReclaimAtMs = nowMs + backoffMs;
            zeroReclaimBaselineBytes = bytesAfter;
            zeroReclaimBaselineCapBytes = capBytes;
            return backoffMs;
        }
    }

    static boolean shouldTriggerOnFileWritten(long updatedBytes, long capBytes,
                                              long lastEnforceMs, long lastFullScanMs, long lastScanCap,
                                              long nowMs, boolean thermalSevere, boolean coolLock,
                                              boolean zeroReclaimBackoffActive) {
        if (capBytes <= 0L) return false;
        if (zeroReclaimBackoffActive) return false;
        boolean hardOver = updatedBytes >= capBytes;
        boolean capShrank = lastScanCap > 0L && capBytes < lastScanCap;
        long minWait = hardOver ? OVERCAP_DEBOUNCE_MS : MIN_ENFORCE_COOLDOWN_MS;
        if (!capShrank && lastEnforceMs > 0L && nowMs >= lastEnforceMs && (nowMs - lastEnforceMs) < minWait) {
            return false;
        }
        boolean stale = lastFullScanMs <= 0L
                || (nowMs >= lastFullScanMs && (nowMs - lastFullScanMs) >= STALE_SCAN_REFRESH_MS);
        boolean nearCap = updatedBytes < 0L || updatedBytes >= (long) (capBytes * 0.85d);
        if (!hardOver && !nearCap && !stale && !capShrank) {
            return false;
        }
        return !shouldDeferForThermalOrCoolLock(updatedBytes, capBytes, thermalSevere, false, coolLock);
    }

    static boolean shouldRunBackgroundScan(long trackedBytes, long capBytes,
                                           boolean capEnabled, boolean dirty,
                                           boolean postGracePending,
                                           long lastFullScanAtMs, long lastScanCap,
                                           long lastBgAtMs, long nowMs,
                                           boolean thermalSevere, boolean warmOrHot, boolean coolLock,
                                           boolean zeroReclaimBackoffActive) {
        boolean capActive = capEnabled && capBytes > 0L;
        if (warmOrHot || coolLock || thermalSevere) {
            if (!capActive || trackedBytes < capBytes) {
                return false;
            }
            if (shouldDeferForThermalOrCoolLock(trackedBytes, capBytes, thermalSevere, warmOrHot, coolLock)) {
                return false;
            }
        }

        long effectiveCap = capActive ? capBytes : 0L;
        boolean capChanged = lastScanCap >= 0L && lastScanCap != effectiveCap;
        boolean overCap = capActive && (trackedBytes < 0L || trackedBytes >= capBytes);
        boolean nearCap = capActive && trackedBytes >= (long) (capBytes * 0.85d);
        boolean staleSixHours = lastFullScanAtMs <= 0L
                || (nowMs >= lastFullScanAtMs && (nowMs - lastFullScanAtMs) >= BG_FULL_SCAN_MAX_INTERVAL_MS);

        if (capActive) {
            if (trackedBytes >= 0L && !nearCap && !staleSixHours && !capChanged) {
                return false;
            }
            boolean needsWork = overCap || nearCap || postGracePending || capChanged || staleSixHours;
            if (!needsWork) {
                return false;
            }
        } else {
            if (!capChanged && (!dirty || !staleSixHours)) {
                return false;
            }
        }

        if (zeroReclaimBackoffActive) {
            return false;
        }

        boolean capShrank = capActive && lastScanCap > 0L && capBytes < lastScanCap;
        long minBgInterval = overCap ? OVERCAP_DEBOUNCE_MS : BG_ENFORCE_DEBOUNCE_MS;
        if (!capShrank && lastBgAtMs > 0L && nowMs >= lastBgAtMs && (nowMs - lastBgAtMs) < minBgInterval) {
            return false;
        }
        return true;
    }

    static int getConsecutiveZeroReclaimScansForTest() {
        return consecutiveZeroReclaimScans;
    }

    static long getNextEligibleZeroReclaimAtMsForTest() {
        return nextEligibleZeroReclaimAtMs;
    }

    public static void resetForTest() {
        trackedCacheBytes.set(-1L);
        enforceRunning.set(false);
        dirtySinceLastScan.set(false);
        postGraceRecheckScheduled.set(false);
        lastEnforceAtMs = 0L;
        lastFullDiskScanAtMs = 0L;
        lastBgEnforceAtMs = 0L;
        lastFullScanCapBytes = -1L;
        resetZeroReclaimBackoff();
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
        lastFullScanCapBytes = -1L;
        resetZeroReclaimBackoff();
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
                maybeResetZeroReclaimBackoff(updated, cap);
                if (isZeroReclaimBackoffActive(now)) {
                    return;
                }
                boolean hardOver = updated >= cap;
                boolean capShrank = lastFullScanCapBytes > 0L && cap < lastFullScanCapBytes;
                long minWait = hardOver ? OVERCAP_DEBOUNCE_MS : MIN_ENFORCE_COOLDOWN_MS;
                if (!capShrank && lastEnforceAtMs > 0L && now >= lastEnforceAtMs && (now - lastEnforceAtMs) < minWait) {
                    return;
                }
                boolean stale = lastFullDiskScanAtMs <= 0L
                        || (now >= lastFullDiskScanAtMs && (now - lastFullDiskScanAtMs) >= STALE_SCAN_REFRESH_MS);
                boolean nearCap = updated < 0L || updated >= (long) (cap * 0.85d);
                if (!hardOver && !nearCap && !stale && !capShrank) {
                    return;
                }
                boolean thermalSevere = isThermalSevere(context);
                boolean coolLock = ColgramPowerGuard.isCoolLockActive(context);
                if (shouldTriggerOnFileWritten(updated, cap, lastEnforceAtMs, lastFullDiskScanAtMs,
                        lastFullScanCapBytes, now, thermalSevere, coolLock, false)) {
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
            long after = trackedCacheBytes.updateAndGet(cur -> cur < 0L ? -1L : Math.max(0L, cur - sizeBytes));
            if (after >= 0L && ColgramShieldConfig.isStorageCapEnabled()) {
                maybeResetZeroReclaimBackoff(after, ColgramShieldConfig.getStorageHardCapBytes());
            }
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
        boolean capEnabled = ColgramShieldConfig.isStorageCapEnabled();
        long cap = capEnabled ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        long tracked = trackedCacheBytes.get();
        long now = System.currentTimeMillis();
        if (capEnabled && cap > 0L) {
            maybeResetZeroReclaimBackoff(tracked, cap);
        }
        boolean thermalSevere = isThermalSevere(appCtx);
        boolean warmOrHot = ColgramPowerGuard.isWarmOrHotThermal(appCtx);
        boolean coolLock = ColgramPowerGuard.isCoolLockActive(appCtx);
        boolean backoffActive = isZeroReclaimBackoffActive(now);
        if (!shouldRunBackgroundScan(
                tracked, cap, capEnabled, dirtySinceLastScan.get(), postGraceRecheckScheduled.get(),
                lastFullDiskScanAtMs, lastFullScanCapBytes, lastBgEnforceAtMs, now,
                thermalSevere, warmOrHot, coolLock, backoffActive)) {
            return;
        }
        final boolean overCap = capEnabled && cap > 0L && (tracked < 0L || tracked >= cap);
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
                lastFullScanCapBytes = ColgramShieldConfig.isStorageCapEnabled()
                        ? Math.max(0L, ColgramShieldConfig.getStorageHardCapBytes())
                        : 0L;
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

        if (force) {
            resetZeroReclaimBackoff();
        } else if (capEnabled && capBytes > 0L) {
            maybeResetZeroReclaimBackoff(tracked, capBytes);
        }

        boolean thermalThrottled = isThermalSevere(appCtx);
        boolean warmOrHot = !force && ColgramPowerGuard.isWarmOrHotThermal(appCtx);
        boolean coolLock = !force && ColgramPowerGuard.isCoolLockActive(appCtx);
        if (!force && (!capEnabled || capBytes <= 0L)) {
            if (thermalThrottled || warmOrHot || coolLock) {
                return false;
            }
            boolean due = lastEnforceAtMs == 0L
                    || (dirtySinceLastScan.get() && (nowMs - lastEnforceAtMs) >= MIN_ENFORCE_COOLDOWN_MS);
            if (!due) {
                return false;
            }
        } else if (!force && capEnabled && capBytes > 0L) {
            boolean hardOver = tracked >= capBytes;
            if (shouldDeferForThermalOrCoolLock(tracked, capBytes, thermalThrottled, warmOrHot, coolLock)) {
                return false;
            }
            if (isZeroReclaimBackoffActive(nowMs)) {
                return false;
            }
            boolean capChanged = lastFullScanCapBytes >= 0L && lastFullScanCapBytes != capBytes;
            boolean capShrank = lastFullScanCapBytes > 0L && capBytes < lastFullScanCapBytes;
            long minWait = hardOver ? OVERCAP_DEBOUNCE_MS : MIN_ENFORCE_COOLDOWN_MS;
            if (!capShrank && lastEnforceAtMs > 0L && nowMs > lastEnforceAtMs && (nowMs - lastEnforceAtMs) < minWait) {
                return false;
            }
            boolean staleSixHours = lastFullDiskScanAtMs <= 0L
                    || (nowMs >= lastFullDiskScanAtMs && (nowMs - lastFullDiskScanAtMs) >= BG_FULL_SCAN_MAX_INTERVAL_MS);
            boolean needsDiskScan = tracked < 0L
                    || tracked >= (long) (capBytes * 0.85d)
                    || lastEnforceAtMs == 0L
                    || capChanged
                    || staleSixHours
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
            long totalFreed = rep.getTotalFreedBytes();
            long backoffMs = recordScanOutcomeForBackoff(
                    capEnabled, capBytes, force, rep.bytesBefore, rep.bytesAfter, totalFreed, nowMs);
            if (capEnabled && capBytes > 0L && rep.bytesAfter > capBytes && rep.skippedYoungBytes > 0L) {
                long recheckDelay = Math.max(
                        Math.max(POST_GRACE_RECHECK_DELAY_MS, effectiveGrace + 15_000L),
                        backoffMs);
                schedulePostGraceRecheckIfNeeded(appCtx, recheckDelay);
            }
            if (charging && !thermalThrottled && !ColgramPowerGuard.isScreenInteractive(appCtx)) {
                try {
                    ColgramDatabase db = ColgramDatabase.getInstance(appCtx);
                    if (db != null) db.compactOwnDatabase();
                } catch (Throwable ignored) {}
            }
            return rep.triggered || rep.phaseAReclaimedBytes > 0L
                    || rep.phaseBCompressedSavedBytes > 0L || rep.mediaHistoryPrunedBytes > 0L;
        } finally {
            enforceRunning.set(false);
        }
    }

    private static void schedulePostGraceRecheckIfNeeded(final Context appCtx, long delayMs) {
        if (appCtx == null) return;
        if (!postGraceRecheckScheduled.compareAndSet(false, true)) {
            return;
        }
        long safeDelay = Math.max(POST_GRACE_RECHECK_DELAY_MS, delayMs);
        try {
            getExecutor().schedule(() -> {
                postGraceRecheckScheduled.set(false);
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                enforceIfNeeded(appCtx, false);
            }, safeDelay, TimeUnit.MILLISECONDS);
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
            resetZeroReclaimBackoff();
            ColgramConfig.init(appCtx);
            ColgramShieldConfig.init(appCtx);
            ColgramStorageIndex.init(appCtx.getFilesDir());
            long nowMs = System.currentTimeMillis();
            lastEnforceAtMs = nowMs;
            boolean uncapped = ColgramShieldConfig.isExplicitlyUncapped();
            long configuredCap = uncapped ? 0L : ColgramShieldConfig.getStorageHardCapBytes();
            long targetCapBytes = configuredCap > 0L ? configuredCap : 0L;
            boolean allowEvict = targetCapBytes > 0L;
            List<File> roots = collectAllManagedRoots(appCtx);
            File shadowDir = ColgramStorageSandbox.getShadowPreviewsDir(appCtx);
            File extInbox = appCtx.getExternalFilesDir("colgram_inbox");
            Set<String> activePaths = ColgramStorageOptimizer.getActiveTelegramFilePaths();
            ColgramStorageOptimizer.ImageTranscoder transcoder = allowEvict
                    ? ColgramUnlimitedMemory.createWebpTranscoder(78, 1920)
                    : null;
            EnforcementReport rep = enforceCapSyncInternal(
                    roots, appCtx.getFilesDir(), extInbox, shadowDir, targetCapBytes, activePaths,
                    transcoder, isDeviceCharging(appCtx), isThermalSevere(appCtx),
                    allowEvict, nowMs, allowEvict, SINGULAR_VACUUM_YOUNG_GRACE_MS, 0.70d, appCtx);
            lastFullDiskScanAtMs = nowMs;
            lastFullScanCapBytes = targetCapBytes;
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
        long effectiveCap = capBytes > 0L ? capBytes : 0L;
        boolean allowEvict = effectiveCap > 0L;
        return enforceCapSyncInternal(
                dedupRoots(roots), filesDir, externalInboxDir, shadowPreviewsDir, effectiveCap,
                activePaths, null, false, false, allowEvict, nowMs, allowEvict,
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
            resetZeroReclaimBackoff();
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
            lastFullScanCapBytes = capEnabled && capBytes > 0L ? capBytes : 0L;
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
            addRootIfValid(result, seen, new File(filesDir, "colgram_ai_models"));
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
        long effectiveTempGrace = youngGraceMs > 0L ? youngGraceMs : YOUNG_FILE_GRACE_MS;

        // Single-pass scan over all managed roots: computes physical size AND collects Phase A/B/C lists in 1 walk!
        RootScanResult scan = scanManagedRootsOnce(
                safeRoots, filesDir, safeActive, nowMs, youngGraceMs, effectiveTempGrace,
                !thermalThrottled, evictEnabled && capBytes > 0L, appCtx == null, capBytes > 0L);
        report.bytesBefore = scan.totalBytes + shadowBytes;
        report.skippedYoungBytes = scan.skippedYoungBytes;

        long highWatermark = capBytes > 0L ? (long) (capBytes * 0.85d) : Long.MAX_VALUE;
        long targetBytes = capBytes > 0L ? (long) (capBytes * targetRatio) : Long.MAX_VALUE;
        boolean overWatermark = evictEnabled && capBytes > 0L && report.bytesBefore >= highWatermark;

        // Phase A: prune stale OTA APKs, >3h inbox, acache >64MB/>7d, stale .temp/.preload/.cgtmp,
        // logs >8MB, tts >16MB, bot_cache >32MB, abandoned AI partials, orphan CAS, and rotate
        // messages_log.jsonl across 3 slots (1..3). media_history 64 MB cap is enforced ONLY when
        // capBytes > 0 (honoring explicit uncapped/unlimited mode while always skipping Anti-Delete pins).
        report.phaseAReclaimedBytes += runPhaseA(
                scan, filesDir, externalInboxDir, capBytes, safeActive, nowMs, effectiveTempGrace, appCtx, report);

        long afterA = scan.totalBytes + shadowBytes;
        boolean shadowOverHard = capBytes > 0L && shadowPreviewsDir != null && shadowPreviewsDir.isDirectory()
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

        // Phase B (Tier 1): Skip gzip/walk on battery (!isCharging) unless over 100% cap or manual!
        boolean overHardCap = evictEnabled && capBytes > 0L && afterA > capBytes;
        boolean allowPhaseBWork = !thermalThrottled
                && (isCharging || runCompressionEvenUnderCap || overHardCap);
        long shadowDelta = 0L;
        if (allowPhaseBWork || shadowOverHard) {
            shadowDelta = runPhaseB(
                    scan, shadowPreviewsDir, shadowBytes, capBytes, safeActive, imageTranscoder,
                    isCharging, runCompressionEvenUnderCap, allowPhaseBWork, nowMs, appCtx, report);
        }

        // Phase C (Tier 0 + 2): Smart dehydration stub catalog + age-weighted LRU eviction down to targetRatio
        long afterAB = Math.max(0L, scan.totalBytes + Math.max(0L, shadowBytes + shadowDelta));
        long phaseCFreed = 0L;
        if (evictEnabled && capBytes > 0L && afterAB > targetBytes) {
            phaseCFreed = runPhaseCEviction(scan, afterAB - targetBytes, afterAB, capBytes,
                    safeActive, nowMs, report);
            report.phaseCEvictedBytes += phaseCFreed;
        }

        ColgramStorageIndex.flush();
        report.bytesAfter = Math.max(0L, scan.totalBytes + Math.max(0L, shadowBytes + shadowDelta));
        notifyStorageCleanupIfNeeded(appCtx, report);
        return report;
    }

    private static RootScanResult scanManagedRootsOnce(List<File> roots, File filesDir,
                                                       Set<String> activePaths, long nowMs,
                                                       long youngGraceMs, long tempGraceMs,
                                                       boolean collectPhaseB, boolean collectPhaseC,
                                                       boolean collectDownloadApks,
                                                       boolean collectMediaHistory) {
        RootScanResult scan = new RootScanResult();
        PhaseATargets targets = new PhaseATargets(filesDir, collectMediaHistory, isAiModelDownloadRunning(), scan);
        long effectiveEvictGrace = youngGraceMs >= 0L ? youngGraceMs : YOUNG_FILE_GRACE_MS;
        for (File root : roots) {
            if (root == null || !root.isDirectory()) continue;
            String rootName = root.getName().toLowerCase(Locale.ROOT);
            boolean isAcacheRoot = "acache".equals(rootName);
            boolean isLogsRoot = "logs".equals(rootName);
            boolean isDownloadRoot = collectDownloadApks && "download".equals(rootName);
            scanDirRecursiveOnce(root, 0, activePaths, nowMs, effectiveEvictGrace, tempGraceMs,
                    isAcacheRoot, isLogsRoot, isDownloadRoot, -1, -1, -1,
                    collectPhaseB, collectPhaseC, targets, scan);
        }
        if (filesDir != null) {
            File log = new File(filesDir, "messages_log.jsonl");
            if (log.isFile()) {
                String norm = ColgramStorageIndex.normalizePath(log);
                if (scan.seenFiles.add(norm)) {
                    scan.totalBytes += Math.max(0L, log.length());
                }
            }
            for (int slot = 1; slot <= MESSAGES_LOG_ROTATE_SLOTS; slot++) {
                File logGz = new File(filesDir, "messages_log." + slot + ".jsonl.gz");
                if (logGz.isFile()) {
                    String norm = ColgramStorageIndex.normalizePath(logGz);
                    if (scan.seenFiles.add(norm)) {
                        scan.totalBytes += Math.max(0L, logGz.length());
                    }
                }
            }
        }
        return scan;
    }

    private static void scanDirRecursiveOnce(File dir, int depth, Set<String> activePaths,
                                             long nowMs, long youngGraceMs, long tempGraceMs,
                                             boolean inAcache, boolean inLogs, boolean inDownloadRoot,
                                             int ttsDepth, int botCacheDepth, int malformedDbDepth,
                                             boolean collectPhaseB, boolean collectPhaseC,
                                             PhaseATargets targets, RootScanResult scan) {
        if (dir == null || !dir.isDirectory() || depth > 10) return;
        String dirName = dir.getName();
        if (".colgram_cas".equalsIgnoreCase(dirName)) {
            String ck = canonicalKey(dir);
            if (scan.seenCasKeys.add(ck)) {
                scan.casDirs.add(dir);
            }
            return;
        }
        // Collect protected Phase A folders in the same walk WITHOUT adding them to managed bytes or Phase B/C.
        if (!scan.scannedMediaHistory && "media_history".equalsIgnoreCase(dirName)
                && !targets.mediaHistoryKey.isEmpty() && targets.mediaHistoryKey.equals(canonicalKey(dir))) {
            scan.scannedMediaHistory = true;
            collectFileMetasRecursive(dir, 0, 2, scan.mediaHistoryFiles);
            return;
        }
        if (!scan.scannedAiModels && "colgram_ai_models".equalsIgnoreCase(dirName)
                && !targets.aiModelsKey.isEmpty() && targets.aiModelsKey.equals(canonicalKey(dir))) {
            scan.scannedAiModels = true;
            if (targets.collectAiPartials) {
                collectAiPartialFileMetasRecursive(dir, 0, 3, scan.aiModelPartialFiles);
            }
            return;
        }
        if (isProtectedDirectoryName(dirName)) {
            return;
        }

        boolean curInLogs = inLogs || "logs".equalsIgnoreCase(dirName);
        if (!scan.scannedFilesLogs && "logs".equalsIgnoreCase(dirName)
                && !targets.filesLogsKey.isEmpty() && targets.filesLogsKey.equals(canonicalKey(dir))) {
            scan.scannedFilesLogs = true;
        }
        int curTtsDepth = ttsDepth;
        if (curTtsDepth < 0 && !scan.scannedKolitiTts && "koliti_tts".equalsIgnoreCase(dirName)
                && !targets.kolitiTtsKey.isEmpty() && targets.kolitiTtsKey.equals(canonicalKey(dir))) {
            scan.scannedKolitiTts = true;
            curTtsDepth = 0;
        }
        int curBotCacheDepth = botCacheDepth;
        if (curBotCacheDepth < 0 && !scan.scannedBotCache && "colgram_bot_cache".equalsIgnoreCase(dirName)
                && !targets.botCacheKey.isEmpty() && targets.botCacheKey.equals(canonicalKey(dir))) {
            scan.scannedBotCache = true;
            curBotCacheDepth = 0;
        }
        int curMalformedDbDepth = malformedDbDepth;
        if (curMalformedDbDepth < 0 && !scan.scannedMalformedDb && "malformed_database".equalsIgnoreCase(dirName)
                && !targets.malformedDbKey.isEmpty() && targets.malformedDbKey.equals(canonicalKey(dir))) {
            scan.scannedMalformedDb = true;
            curMalformedDbDepth = 0;
        }

        File[] children = dir.listFiles();
        if (children == null) return;
        int nextTtsDepth = curTtsDepth >= 0 ? curTtsDepth + 1 : -1;
        int nextBotCacheDepth = curBotCacheDepth >= 0 ? curBotCacheDepth + 1 : -1;
        int nextMalformedDbDepth = curMalformedDbDepth >= 0 ? curMalformedDbDepth + 1 : -1;

        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                String childName = child.getName();
                boolean nextAcache = inAcache || "acache".equalsIgnoreCase(childName);
                boolean nextLogs = curInLogs || "logs".equalsIgnoreCase(childName);
                scanDirRecursiveOnce(child, depth + 1, activePaths, nowMs, youngGraceMs, tempGraceMs,
                        nextAcache, nextLogs, false, nextTtsDepth, nextBotCacheDepth, nextMalformedDbDepth,
                        collectPhaseB, collectPhaseC, targets, scan);
            } else {
                String norm = ColgramStorageIndex.normalizePath(child);
                if (!scan.seenFiles.add(norm)) continue;
                long len = Math.max(0L, child.length());
                scan.totalBytes += len;

                String name = child.getName();
                String lowerName = name.toLowerCase(Locale.ROOT);
                long mtime = child.lastModified();
                long age = (nowMs > 0L && mtime > 0L) ? (nowMs - mtime) : Long.MAX_VALUE;

                if (inDownloadRoot && name.startsWith("Colgram-Update")
                        && (name.endsWith(".apk") || name.endsWith(".apk.tmp"))) {
                    scan.downloadApks.add(child);
                }
                if (inAcache) {
                    if (depth <= 10) {
                        scan.acacheFiles.add(new FileMeta(child, norm, len, mtime, lowerName));
                    }
                    continue;
                }
                boolean trackLogs = curInLogs;
                boolean trackTts = curTtsDepth >= 0 && curTtsDepth <= 2;
                boolean trackBot = curBotCacheDepth >= 0 && curBotCacheDepth <= 3;
                boolean trackMalformed = curMalformedDbDepth >= 0 && curMalformedDbDepth <= 2;
                if (trackLogs || trackTts || trackBot || trackMalformed) {
                    FileMeta meta = new FileMeta(child, norm, len, mtime, lowerName);
                    if (trackLogs) scan.logsFiles.add(meta);
                    if (trackTts) scan.kolitiTtsFiles.add(meta);
                    if (trackBot) scan.botCacheFiles.add(meta);
                    if (trackMalformed) scan.malformedDbFiles.add(meta);
                }

                boolean isTemp = lowerName.endsWith(".temp") || lowerName.endsWith(".preload")
                        || lowerName.endsWith(".cgtmp") || lowerName.endsWith(".cglink");
                boolean isPartialTransfer = lowerName.endsWith(".temp") || lowerName.endsWith(".preload");
                long fileTempGrace = isPartialTransfer
                        ? Math.max(tempGraceMs, 5L * 60L * 1000L)
                        : tempGraceMs;
                if (isTemp && age >= fileTempGrace && !isPathActiveNormalized(child, norm, activePaths)) {
                    scan.staleTempFiles.add(new FileMeta(child, norm, len, mtime, lowerName));
                    continue;
                }

                if (!collectPhaseB && !collectPhaseC) continue;
                if (len <= 0L) continue;
                String normLower = norm.toLowerCase(Locale.ROOT);
                if (isProtectedFileNormalized(child, norm, normLower, lowerName, activePaths, nowMs, mtime, false)) {
                    continue;
                }

                if (collectPhaseB && age >= PHASE_B_SETTLE_MS
                        && ((isImageName(lowerName) && len >= IMAGE_COMPRESS_MIN_BYTES)
                                || (isCompressibleLogFileNormalized(lowerName, normLower) && len >= TEXT_COMPRESS_MIN_BYTES))) {
                    scan.phaseBCandidates.add(new FileMeta(child, norm, len, mtime, lowerName));
                }

                if (collectPhaseC) {
                    if (youngGraceMs > 0L && nowMs > 0L && mtime > 0L && (nowMs - mtime) < youngGraceMs) {
                        scan.skippedYoungBytes += len;
                        continue;
                    }
                    boolean isUiAsset = isUiEssentialCacheAssetNormalized(lowerName, normLower, len);
                    ColgramStorageIndex.Entry entry = ColgramStorageIndex.getEntry(norm);
                    long indexedTime = entry != null ? entry.updatedAtMs : 0L;
                    long lru = Math.max(indexedTime, mtime);
                    scan.evictCandidates.add(new EvictCandidate(child, norm, len, lru, isUiAsset));
                }
            }
        }
    }

    private static void notifyStorageCleanupIfNeeded(Context appCtx, EnforcementReport report) {
        if (appCtx == null || report == null) return;
        long totalFreed = report.getTotalFreedBytes();
        if (totalFreed <= 0L) return;
        try {
            ColgramNotificationCenter.notifyStorageEvent(
                    "Очистка хранилища Colgram",
                    "Освобождено " + formatSize(totalFreed) + " · На диске: " + formatSize(report.bytesAfter));
        } catch (Throwable ignored) {}
    }

    private static long runPhaseA(RootScanResult scan, File filesDir, File externalInboxDir,
                                  long capBytes, Set<String> activePaths, long nowMs, long tempGraceMs,
                                  Context appCtx, EnforcementReport report) {
        long reclaimed = 0L;
        Set<String> casCleaned = new HashSet<>();
        long effectiveTempGrace = tempGraceMs > 0L ? tempGraceMs : YOUNG_FILE_GRACE_MS;

        if (appCtx != null) {
            long apkGrace = effectiveTempGrace < YOUNG_FILE_GRACE_MS ? effectiveTempGrace : UPDATE_APK_MAX_AGE_MS;
            reclaimed += ColgramUpdater.cleanupStaleUpdateApks(appCtx, apkGrace);
        } else if (!scan.downloadApks.isEmpty() && !ColgramUpdater.isDownloadActive()) {
            for (File f : scan.downloadApks) {
                if (f == null || !f.isFile()) continue;
                long age = (nowMs > 0L && f.lastModified() > 0L) ? (nowMs - f.lastModified()) : Long.MAX_VALUE;
                if (age >= UPDATE_APK_MAX_AGE_MS) {
                    long len = f.length();
                    if (f.delete()) {
                        reclaimed += len;
                        scan.subtractIfCounted(f, len);
                    }
                }
            }
        }

        if (!scan.acacheFiles.isEmpty()) {
            reclaimed += pruneFileMetaListByAgeAndLruCap(
                    scan.acacheFiles, activePaths, nowMs, ACACHE_PHASE_A_MAX_AGE_MS, ACACHE_PHASE_A_MAX_BYTES,
                    false, null, scan);
        }
        if (!scan.logsFiles.isEmpty()) {
            reclaimed += pruneFileMetaListByAgeAndLruCap(
                    scan.logsFiles, activePaths, nowMs, LOGS_MAX_AGE_MS, LOGS_PHASE_A_MAX_BYTES,
                    false, null, scan);
        }
        if (!scan.kolitiTtsFiles.isEmpty()) {
            reclaimed += pruneFileMetaListByAgeAndLruCap(
                    scan.kolitiTtsFiles, activePaths, nowMs, KOLITI_TTS_MAX_AGE_MS, KOLITI_TTS_MAX_BYTES,
                    false, null, scan);
        }
        if (!scan.botCacheFiles.isEmpty()) {
            reclaimed += pruneFileMetaListByAgeAndLruCap(
                    scan.botCacheFiles, activePaths, nowMs, 0L, BOT_CACHE_MAX_BYTES,
                    false, null, scan);
        }
        if (!scan.malformedDbFiles.isEmpty()) {
            reclaimed += pruneFileMetaListByAgeAndLruCap(
                    scan.malformedDbFiles, activePaths, nowMs, MALFORMED_DB_MAX_AGE_MS, 16L * MB,
                    false, null, scan);
        }
        for (FileMeta meta : scan.staleTempFiles) {
            File f = meta.file;
            if (f == null || !f.isFile()) continue;
            if (isPathActiveNormalized(f, meta.normPath, activePaths)) continue;
            long len = meta.length;
            if (f.delete()) {
                reclaimed += len;
                scan.subtractIfCountedNormalized(meta.normPath, len);
                ColgramStorageIndex.removeEntry(meta.normPath);
            }
        }
        for (File cas : scan.casDirs) {
            if (cas != null && cas.isDirectory() && casCleaned.add(canonicalKey(cas))) {
                reclaimed += ColgramStorageOptimizer.pruneOrphanCasBlobs(cas);
            }
        }

        if (filesDir != null) {
            File inbox = new File(filesDir, "colgram_inbox");
            reclaimed += pruneAbandonedInbox(inbox, activePaths, nowMs, effectiveTempGrace);
            if (!scan.scannedFilesLogs) {
                reclaimed += pruneDirByAgeAndLruCap(
                        new File(filesDir, "logs"), activePaths, nowMs, LOGS_MAX_AGE_MS, LOGS_PHASE_A_MAX_BYTES,
                        2, false, null, scan);
            }
            if (!scan.scannedKolitiTts) {
                reclaimed += pruneDirByAgeAndLruCap(
                        new File(filesDir, "koliti_tts"), activePaths, nowMs, KOLITI_TTS_MAX_AGE_MS, KOLITI_TTS_MAX_BYTES,
                        2, false, null, scan);
            }
            if (!scan.scannedBotCache) {
                reclaimed += pruneDirByAgeAndLruCap(
                        new File(filesDir, "colgram_bot_cache"), activePaths, nowMs, 0L, BOT_CACHE_MAX_BYTES,
                        3, false, null, scan);
            }
            if (!scan.scannedMalformedDb) {
                reclaimed += pruneDirByAgeAndLruCap(
                        new File(filesDir, "malformed_database"), activePaths, nowMs, MALFORMED_DB_MAX_AGE_MS, 16L * MB,
                        2, false, null, scan);
            }
            if (scan.scannedAiModels) {
                reclaimed += pruneAiPartialFileMetaList(scan.aiModelPartialFiles, nowMs);
            } else {
                reclaimed += pruneAbandonedAiModelPartials(new File(filesDir, "colgram_ai_models"), nowMs);
            }
            if (appCtx == null) {
                reclaimed += pruneUpdateApksInDir(new File(filesDir, "cache"), nowMs, UPDATE_APK_MAX_AGE_MS, scan);
            }

            // Skip media_history cap pruning in explicit uncapped mode (capBytes <= 0), and always
            // skip Anti-Delete pinned files inside media_history so pinned media is NEVER silently wiped!
            if (capBytes > 0L) {
                List<String> prunedMediaPaths = new ArrayList<>();
                long mediaPruned;
                if (scan.scannedMediaHistory) {
                    mediaPruned = scan.mediaHistoryFiles.isEmpty() ? 0L
                            : pruneFileMetaListByAgeAndLruCap(
                                    scan.mediaHistoryFiles, activePaths, nowMs, 0L, MEDIA_HISTORY_MAX_BYTES,
                                    true, prunedMediaPaths, scan);
                } else {
                    mediaPruned = pruneDirByAgeAndLruCap(
                            new File(filesDir, "media_history"), activePaths, nowMs, 0L, MEDIA_HISTORY_MAX_BYTES,
                            2, true, prunedMediaPaths, scan);
                }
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
            }

            File rootCas = new File(filesDir, ".colgram_cas");
            if (rootCas.isDirectory() && casCleaned.add(canonicalKey(rootCas))) {
                reclaimed += ColgramStorageOptimizer.pruneOrphanCasBlobs(rootCas);
            }
            long rotFilesDir = rotateMessagesLogIfNeeded(filesDir);
            if (rotFilesDir > 0L) {
                scan.totalBytes = Math.max(0L, scan.totalBytes - rotFilesDir);
            }
            long rotColgramDir = rotateMessagesLogIfNeeded(new File(filesDir, "Colgram"));
            if (rotColgramDir > 0L) {
                scan.totalBytes = Math.max(0L, scan.totalBytes - rotColgramDir);
            }
            long rotated = rotFilesDir + rotColgramDir;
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

    private static long pruneUpdateApksInDir(File dir, long nowMs, long maxAgeMs, RootScanResult scan) {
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
                    if (scan != null) scan.subtractIfCounted(f, len);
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
        List<FileMeta> partials = new ArrayList<>();
        collectAiPartialFileMetasRecursive(modelsRoot, 0, 3, partials);
        return pruneAiPartialFileMetaList(partials, nowMs);
    }

    private static void collectAiPartialFileMetasRecursive(File dir, int depth, int maxDepth, List<FileMeta> out) {
        if (dir == null || !dir.isDirectory() || depth > maxDepth) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f == null) continue;
            if (f.isDirectory()) {
                collectAiPartialFileMetasRecursive(f, depth + 1, maxDepth, out);
            } else {
                String lower = f.getName().toLowerCase(Locale.ROOT);
                if (lower.endsWith(".part") || lower.endsWith(".unpack") || lower.endsWith(".copy")) {
                    out.add(new FileMeta(f, "", Math.max(0L, f.length()), f.lastModified(), lower));
                }
            }
        }
    }

    private static long pruneAiPartialFileMetaList(List<FileMeta> partials, long nowMs) {
        if (partials == null || partials.isEmpty() || isAiModelDownloadRunning()) return 0L;
        long reclaimed = 0L;
        for (FileMeta meta : partials) {
            File f = meta.file;
            if (f == null || !f.isFile()) continue;
            long age = (nowMs > 0L && meta.lastModified > 0L) ? (nowMs - meta.lastModified) : 0L;
            if (age >= AI_PARTIAL_MAX_AGE_MS) {
                long len = meta.length;
                if (f.delete()) {
                    reclaimed += len;
                }
            }
        }
        return reclaimed;
    }

    /** Prunes expired files (>= maxAgeMs if >0) and trims oldest LRU survivors down to maxBytes (if >0). */
    private static long pruneDirByAgeAndLruCap(File dir, Set<String> activePaths, long nowMs,
                                              long maxAgeMs, long maxBytes, int maxDepth,
                                              boolean skipPinned, List<String> deletedPathsOut,
                                              RootScanResult scan) {
        if (dir == null || !dir.isDirectory()) return 0L;
        List<FileMeta> collected = new ArrayList<>();
        collectFileMetasRecursive(dir, 0, maxDepth, collected);
        if (collected.isEmpty()) return 0L;
        return pruneFileMetaListByAgeAndLruCap(collected, activePaths, nowMs, maxAgeMs, maxBytes,
                skipPinned, deletedPathsOut, scan);
    }

    private static long pruneFileMetaListByAgeAndLruCap(List<FileMeta> collected, Set<String> activePaths, long nowMs,
                                                        long maxAgeMs, long maxBytes, boolean skipPinned,
                                                        List<String> deletedPathsOut, RootScanResult scan) {
        if (collected == null || collected.isEmpty()) return 0L;
        long reclaimed = 0L;
        List<FileMeta> surviving = new ArrayList<>(collected.size());
        long survivingBytes = 0L;
        for (FileMeta meta : collected) {
            if (meta == null || meta.file == null) continue;
            File f = meta.file;
            String name = f.getName();
            if (".nomedia".equals(name) || "colgram_storage_index_v1.tsv.gz".equals(name)) continue;
            long len = meta.length;
            if (isPathActiveNormalized(f, meta.normPath, activePaths)
                    || (skipPinned && ColgramInfiniteStorage.isAntiDeletePinned(meta.normPath))) {
                survivingBytes += len;
                continue;
            }
            long age = (nowMs > 0L && meta.lastModified > 0L) ? (nowMs - meta.lastModified) : 0L;
            if (maxAgeMs > 0L && age >= maxAgeMs) {
                if (f.delete()) {
                    reclaimed += len;
                    if (scan != null) scan.subtractIfCountedNormalized(meta.normPath, len);
                    ColgramStorageIndex.removeEntry(meta.normPath);
                    if (deletedPathsOut != null) deletedPathsOut.add(f.getAbsolutePath());
                } else {
                    surviving.add(meta);
                    survivingBytes += len;
                }
            } else {
                surviving.add(meta);
                survivingBytes += len;
            }
        }
        if (maxBytes > 0L && survivingBytes > maxBytes && !surviving.isEmpty()) {
            surviving.sort((a, b) -> Long.compare(a.lastModified, b.lastModified));
            for (FileMeta meta : surviving) {
                if (survivingBytes <= maxBytes) break;
                File f = meta.file;
                if (!f.isFile()) continue;
                if (skipPinned && ColgramInfiniteStorage.isAntiDeletePinned(meta.normPath)) continue;
                long len = meta.length;
                if (f.delete()) {
                    survivingBytes -= len;
                    reclaimed += len;
                    if (scan != null) scan.subtractIfCountedNormalized(meta.normPath, len);
                    ColgramStorageIndex.removeEntry(meta.normPath);
                    if (deletedPathsOut != null) deletedPathsOut.add(f.getAbsolutePath());
                }
            }
        }
        return reclaimed;
    }

    private static void collectFileMetasRecursive(File dir, int depth, int maxDepth, List<FileMeta> out) {
        if (dir == null || !dir.isDirectory() || depth > maxDepth) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null) continue;
            if (child.isDirectory()) {
                collectFileMetasRecursive(child, depth + 1, maxDepth, out);
            } else {
                String name = child.getName();
                if (".nomedia".equals(name) || "colgram_storage_index_v1.tsv.gz".equals(name)) continue;
                long len = Math.max(0L, child.length());
                long mtime = child.lastModified();
                String norm = ColgramStorageIndex.normalizePath(child);
                out.add(new FileMeta(child, norm, len, mtime, name.toLowerCase(Locale.ROOT)));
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

    /** Rotates files/messages_log.jsonl across 3 compressed archive slots (messages_log.1..3.jsonl.gz) when >= 8 MB. */
    public static long rotateMessagesLogIfNeeded(File filesDir) {
        if (filesDir == null || !filesDir.isDirectory()) return 0L;
        File logFile = new File(filesDir, "messages_log.jsonl");
        if (!logFile.isFile()) return 0L;
        long origLen = logFile.length();
        if (origLen < MESSAGES_LOG_ROTATE_BYTES) return 0L;
        File gzSlot1 = new File(filesDir, "messages_log.1.jsonl.gz");
        File gzTmp = new File(filesDir, "messages_log.1.jsonl.gz.cgtmp");
        try (FileInputStream in = new FileInputStream(logFile);
             GZIPOutputStream gzos = new GZIPOutputStream(new FileOutputStream(gzTmp)) {
                 {
                     def.setLevel(Deflater.BEST_SPEED);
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
            gzTmp.delete();
            return 0L;
        }
        long gzLen = gzTmp.isFile() ? gzTmp.length() : origLen;
        // Shift older archive slots right (slot 2 -> slot 3, slot 1 -> slot 2) before replacing slot 1.
        for (int slot = MESSAGES_LOG_ROTATE_SLOTS; slot >= 2; slot--) {
            File prevSlot = new File(filesDir, "messages_log." + (slot - 1) + ".jsonl.gz");
            File curSlot = new File(filesDir, "messages_log." + slot + ".jsonl.gz");
            if (prevSlot.isFile()) {
                if (curSlot.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    curSlot.delete();
                }
                if (!prevSlot.renameTo(curSlot)) {
                    ColgramStorageOptimizer.atomicReplaceFile(prevSlot, curSlot);
                }
            }
        }
        if (!ColgramStorageOptimizer.atomicReplaceFile(gzTmp, gzSlot1)) {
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

    private static boolean isRotatedMessagesLogName(String lowerName) {
        if (lowerName == null) return false;
        for (int slot = 1; slot <= MESSAGES_LOG_ROTATE_SLOTS; slot++) {
            if (("messages_log." + slot + ".jsonl.gz").equals(lowerName)) {
                return true;
            }
        }
        return false;
    }

    private static long resolveShadowSoftCap(long capBytes) {
        return capBytes > 0L
                ? Math.min(SHADOW_PREVIEW_SOFT_CAP_BYTES, Math.max(8L * MB, (long) (capBytes * 0.06d)))
                : Long.MAX_VALUE;
    }

    private static long resolveShadowHardCap(long capBytes) {
        return capBytes > 0L
                ? Math.min(SHADOW_PREVIEW_HARD_CAP_BYTES, Math.max(12L * MB, (long) (capBytes * 0.10d)))
                : Long.MAX_VALUE;
    }

    private static long runPhaseB(RootScanResult scan,
                                  File shadowPreviewsDir,
                                  long initialShadowBytes,
                                  long capBytes,
                                  Set<String> activePaths,
                                  ColgramStorageOptimizer.ImageTranscoder imageTranscoder,
                                  boolean isCharging,
                                  boolean manualCompression,
                                  boolean allowFilePhaseB,
                                  long nowMs,
                                  Context appCtx,
                                  EnforcementReport report) {
        // Never perform lossy in-place JPEG re-encoding in explicit uncapped/unlimited mode (capBytes <= 0).
        boolean allowBitmapTranscode = capBytes > 0L && (isCharging || manualCompression);
        int maxFiles = isCharging ? CHARGER_PHASE_B_MAX_FILES : BATTERY_PHASE_B_MAX_FILES;
        long yieldMs = isCharging ? 0L : BATTERY_PHASE_B_YIELD_MS;
        int processed = 0;

        // 1. Incremental image compression (>120 KB, strictly when charging or manual) + gzip logs (>32 KB)
        // Completely skipped on battery (!isCharging) unless over 100% cap or manual!
        if (allowFilePhaseB && !scan.phaseBCandidates.isEmpty()) {
            Collections.sort(scan.phaseBCandidates, (a, b) -> Long.compare(b.length, a.length));

            for (FileMeta meta : scan.phaseBCandidates) {
                if (processed >= maxFiles) break;
                File f = meta.file;
                if (f == null || !f.isFile() || isPathActiveNormalized(f, meta.normPath, activePaths)) continue;
                String lower = meta.lowerName;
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
                                    long saved = Math.max(0L, origLen - finalLen);
                                    scan.totalBytes = Math.max(0L, scan.totalBytes - saved);
                                    ColgramStorageIndex.recordEntry(f, origLen, finalLen, "",
                                            ColgramStorageIndex.STATE_COMPRESSED);
                                    report.compressedFilesCount++;
                                    report.phaseBCompressedSavedBytes += saved;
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
                    long saved = compressTextFileWithGzip(f, report);
                    if (saved > 0L) {
                        scan.totalBytes = Math.max(0L, scan.totalBytes - saved);
                        processed++;
                        sleepYield(yieldMs);
                    }
                }
            }
        }

        // 2. Progressive Shadow Micro-Vault compaction (skip Anti-Delete pins!; bitmap compaction only while charging/manual)
        long shadowDelta = 0L;
        if (shadowPreviewsDir != null && shadowPreviewsDir.isDirectory()) {
            shadowDelta = compactShadowPreviews(
                    shadowPreviewsDir,
                    initialShadowBytes,
                    resolveShadowSoftCap(capBytes),
                    resolveShadowHardCap(capBytes),
                    allowBitmapTranscode ? imageTranscoder : null,
                    appCtx,
                    report);
        }
        return shadowDelta;
    }

    static long[] parseShadowPreviewKey(String filename) {
        long[] full = parseShadowPreviewKeyWithAccount(filename);
        return full != null ? new long[]{full[1], full[2]} : null;
    }

    static long[] parseShadowPreviewKeyWithAccount(String filename) {
        if (filename == null || filename.isEmpty()) return null;
        int dot = filename.lastIndexOf('.');
        String base = dot > 0 ? filename.substring(0, dot) : filename;
        int account = 0;
        if (base.length() > 3 && base.charAt(0) == 'a') {
            int firstSep = base.indexOf('_');
            if (firstSep > 1 && firstSep < base.length() - 1) {
                try {
                    int parsedAcc = Integer.parseInt(base.substring(1, firstSep));
                    if (parsedAcc >= 0) {
                        account = parsedAcc;
                        base = base.substring(firstSep + 1);
                    }
                } catch (NumberFormatException ignored) {
                    // Not an a<acc>_ prefix; fall through to standard parsing.
                }
            }
        }
        int sep = base.lastIndexOf('_');
        if (sep <= 0 || sep >= base.length() - 1) return null;
        try {
            long dialogId = Long.parseLong(base.substring(0, sep));
            int messageId = Integer.parseInt(base.substring(sep + 1));
            if (dialogId == 0L || messageId == 0
                    || (messageId < 0 && !ColgramHookHandler.isEncryptedDialogId(dialogId))) return null;
            return new long[]{account, dialogId, messageId};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long compactShadowPreviews(File shadowDir,
                                              long initialBytes,
                                              long softCapBytes,
                                              long hardCapBytes,
                                              ColgramStorageOptimizer.ImageTranscoder transcoder,
                                              Context appCtx,
                                              EnforcementReport report) {
        long current = initialBytes >= 0L ? initialBytes : computeDirBytes(shadowDir);
        if (current <= softCapBytes) return 0L;
        long startBytes = current;

        File[] files = shadowDir.listFiles();
        if (files == null || files.length == 0) return 0L;
        List<FileMeta> previews = new ArrayList<>(files.length);
        for (File f : files) {
            if (f != null && f.isFile() && !".nomedia".equals(f.getName())) {
                previews.add(new FileMeta(f, ColgramStorageIndex.normalizePath(f),
                        Math.max(0L, f.length()), f.lastModified(), ""));
            }
        }

        // Pass 1: Compact larger micro-previews (>22 KB) to smaller density when over softCap (skip pinned!)
        if (transcoder != null) {
            previews.sort((a, b) -> Long.compare(b.length, a.length));
            int tier1Budget = 64;
            for (FileMeta meta : previews) {
                if (current <= softCapBytes || tier1Budget <= 0) break;
                File f = meta.file;
                if (ColgramInfiniteStorage.isAntiDeletePinned(meta.normPath)) continue;
                long orig = meta.length;
                if (orig <= 22L * 1024L) continue;
                File tmp = new File(f.getAbsolutePath() + ".cgtmp");
                try {
                    boolean ok = transcoder.transcode(f, tmp, ColgramStorageOptimizer.PRESET_MAX);
                    long newLen = (ok && tmp.isFile()) ? tmp.length() : 0L;
                    if (ok && newLen > 512L && newLen < (orig * 85L) / 100L) {
                        if (ColgramStorageOptimizer.atomicReplaceFile(tmp, f)) {
                            long finalLen = f.length();
                            meta.length = finalLen;
                            long saved = Math.max(0L, orig - finalLen);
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

        // Pass 2: Hard LRU eviction of oldest micro-previews ONLY if still above hardCapBytes (skip pinned!)
        if (current > hardCapBytes) {
            previews.sort((a, b) -> Long.compare(a.lastModified, b.lastModified));
            ColgramDatabase db = null;
            if (appCtx != null) {
                try {
                    db = ColgramDatabase.getInstance(appCtx);
                } catch (Throwable ignored) {}
            }
            List<long[]> evictedShadowTriples = db != null ? new ArrayList<>() : null;
            for (FileMeta meta : previews) {
                if (current <= hardCapBytes) break;
                File f = meta.file;
                if (!f.isFile() || ColgramInfiniteStorage.isAntiDeletePinned(meta.normPath)) continue;
                long len = meta.length;
                String fileName = f.getName();
                if (f.delete()) {
                    current -= len;
                    report.shadowPreviewsEvictedBytes += len;
                    if (evictedShadowTriples != null) {
                        long[] parsed = parseShadowPreviewKeyWithAccount(fileName);
                        if (parsed != null) {
                            evictedShadowTriples.add(parsed);
                        }
                    }
                }
            }
            if (db != null && evictedShadowTriples != null && !evictedShadowTriples.isEmpty()) {
                try {
                    db.clearShadowPreviewPathsBatch(evictedShadowTriples);
                } catch (Throwable ignored) {}
            }
        }
        return current - startBytes;
    }

    private static long compressTextFileWithGzip(File file, EnforcementReport report) {
        if (file == null || !file.isFile()) return 0L;
        if (file.getName().toLowerCase(Locale.ROOT).endsWith(".gz")) return 0L;
        long origLen = file.length();
        if (origLen < TEXT_COMPRESS_MIN_BYTES || isGzipFile(file)) return 0L;

        File targetGz = new File(file.getAbsolutePath() + ".gz");
        if (targetGz.exists()) return 0L;
        File tmpGz = new File(file.getAbsolutePath() + ".gz.cgtmp");
        try (FileInputStream in = new FileInputStream(file);
             GZIPOutputStream gzos = new GZIPOutputStream(new FileOutputStream(tmpGz)) {
                 {
                     def.setLevel(Deflater.BEST_SPEED);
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
            return 0L;
        }
        long gzLen = tmpGz.isFile() ? tmpGz.length() : origLen;
        if (gzLen <= 0L || gzLen > (origLen * 85L) / 100L) {
            //noinspection ResultOfMethodCallIgnored
            tmpGz.delete();
            return 0L;
        }
        if (!ColgramStorageOptimizer.atomicReplaceFile(tmpGz, targetGz)) {
            //noinspection ResultOfMethodCallIgnored
            tmpGz.delete();
            return 0L;
        }
        long mtime = file.lastModified();
        if (mtime > 0L) {
            //noinspection ResultOfMethodCallIgnored
            targetGz.setLastModified(mtime);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        long saved = Math.max(0L, origLen - gzLen);
        ColgramStorageIndex.recordEntry(targetGz, origLen, gzLen, "", ColgramStorageIndex.STATE_COMPRESSED);
        report.compressedFilesCount++;
        report.phaseBCompressedSavedBytes += saved;
        return saved;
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

    private static double evictionScore(EvictCandidate c, long nowMs) {
        long ageMs = (nowMs > 0L && c.lruTimestamp > 0L)
                ? Math.max(1L, nowMs - c.lruTimestamp)
                : 1L;
        // Age-weighted LRU: months-old 9 MB files evict far before recently viewed >=10 MB clips,
        // while same-age or 18 MB 1h-old hogs still evict ahead of tiny 80 KB 2h-old thumbnails.
        return (double) ageMs * (double) Math.max(1L, c.size);
    }

    private static long runPhaseCEviction(RootScanResult scan,
                                          long bytesToFree,
                                          long currentTotalBytes,
                                          long capBytes,
                                          Set<String> activePaths,
                                          long nowMs,
                                          EnforcementReport report) {
        if (bytesToFree <= 0L) return 0L;
        long emergencyCeilingBytes = capBytes > 0L
                ? (long) (capBytes * PHASE_C_EMERGENCY_CAP_MULTIPLIER)
                : Long.MAX_VALUE;
        boolean allowEmergencyUiEviction = capBytes > 0L && currentTotalBytes > emergencyCeilingBytes;
        List<EvictCandidate> candidates = scan.evictCandidates;
        // Always evict non-UI cache files first (age-weighted LRU), preserving small
        // avatars/custom emojis/stickers unless hard emergency ceiling (>115% cap) remains breached.
        Collections.sort(candidates, new Comparator<EvictCandidate>() {
            @Override
            public int compare(EvictCandidate a, EvictCandidate b) {
                if (a.isUiAsset != b.isUiAsset) {
                    return a.isUiAsset ? 1 : -1;
                }
                int scoreCmp = Double.compare(evictionScore(b, nowMs), evictionScore(a, nowMs));
                if (scoreCmp != 0) return scoreCmp;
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
            if (!c.file.isFile() || isPathActiveNormalized(c.file, c.normPath, activePaths)
                    || ColgramInfiniteStorage.isAntiDeletePinned(c.normPath)) continue;
            long len = c.file.length();
            if (len <= 0L) continue;
            ColgramStorageIndex.Entry existing = ColgramStorageIndex.getEntry(c.normPath);
            long virtualOrigSize = existing != null ? Math.max(existing.origSize, len) : len;
            long prevDialogId = existing != null ? existing.dialogId : 0L;
            int prevMsgId = existing != null ? existing.msgId : 0;
            String prevPreviewPath = existing != null ? existing.previewPath : "";
            if (c.file.delete()) {
                ColgramStorageIndex.markDehydrated(c.file, virtualOrigSize, prevDialogId, prevMsgId, prevPreviewPath);
                scan.subtractIfCountedNormalized(c.normPath, len);
                freed += len;
                report.dehydratedStubsRecorded++;
            }
        }
        return freed;
    }

    private static boolean isPathActiveNormalized(File file, String normPath, Set<String> activePaths) {
        if (file == null || activePaths == null || activePaths.isEmpty()) return false;
        if (normPath != null && !normPath.isEmpty() && activePaths.contains(normPath)) {
            return true;
        }
        if (activePaths.contains(file.getPath()) || activePaths.contains(file.getAbsolutePath())) {
            return true;
        }
        return (normPath == null || normPath.isEmpty()) && ColgramStorageOptimizer.isPathActive(file, activePaths);
    }

    /** Protects small custom emojis/stickers (.tgs/.webp <= 128 KB, .webm <= 256 KB in cache/stickers/documents) and Cache avatars/thumbs (.jpg <= 64 KB) from churn. */
    public static boolean isUiEssentialCacheAsset(File file) {
        if (file == null || !file.isFile()) return false;
        long len = file.length();
        if (len <= 0L) return false;
        String lowerName = file.getName().toLowerCase(Locale.ROOT);
        if ((lowerName.endsWith(".tgs") || lowerName.endsWith(".webp")) && len <= UI_CACHE_ASSET_MAX_BYTES) {
            return true;
        }
        if (lowerName.endsWith(".webm") && len <= UI_WEBM_STICKER_CACHE_MAX_BYTES) {
            String normLower = ColgramStorageIndex.normalizePath(file).toLowerCase(Locale.ROOT);
            return isWebmStickerCachePath(normLower);
        }
        if ((lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) && len <= UI_AVATAR_CACHE_MAX_BYTES) {
            String normLower = ColgramStorageIndex.normalizePath(file).toLowerCase(Locale.ROOT);
            return normLower.contains("/cache/");
        }
        return false;
    }

    private static boolean isUiEssentialCacheAssetNormalized(String lowerName, String normLower, long len) {
        if (len <= 0L || lowerName == null) return false;
        if ((lowerName.endsWith(".tgs") || lowerName.endsWith(".webp")) && len <= UI_CACHE_ASSET_MAX_BYTES) {
            return true;
        }
        if (lowerName.endsWith(".webm") && len <= UI_WEBM_STICKER_CACHE_MAX_BYTES) {
            return isWebmStickerCachePath(normLower);
        }
        if ((lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) && len <= UI_AVATAR_CACHE_MAX_BYTES) {
            return normLower != null && normLower.contains("/cache/");
        }
        return false;
    }

    private static boolean isWebmStickerCachePath(String normLower) {
        return normLower != null
                && (normLower.contains("/cache/")
                        || normLower.contains("/stickers/")
                        || normLower.contains("/documents/"));
    }

    /** Strictly protects user vaults, models, DBs, keys, wallpapers, active files, and <5 min files. */
    public static boolean isProtectedFile(File file, Set<String> activePaths, long nowMs, boolean checkYoungGrace) {
        if (file == null || !file.isFile()) return true;
        String norm = ColgramStorageIndex.normalizePath(file);
        String normLower = norm.toLowerCase(Locale.ROOT);
        String lowerName = file.getName().toLowerCase(Locale.ROOT);
        if (isProtectedFileNormalized(file, norm, normLower, lowerName, activePaths, nowMs, 0L, false)) {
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

    private static boolean isProtectedFileNormalized(File file, String norm, String normLower, String lowerName,
                                                     Set<String> activePaths, long nowMs, long mtime,
                                                     boolean checkYoungGrace) {
        if (file == null || lowerName == null) return true;
        if (".nomedia".equals(lowerName)
                || "colgram_storage_index_v1.tsv.gz".equals(lowerName)
                || "messages_log.jsonl".equals(lowerName)
                || isRotatedMessagesLogName(lowerName)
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
        if (normLower != null && (normLower.contains("/plugins/")
                || normLower.contains("/colgram_inbox/")
                || normLower.contains("/colgram_private_backup/")
                || normLower.contains("/shadow_previews/")
                || normLower.contains("/colgram_vault/")
                || normLower.contains("/colgram_wallpapers/")
                || normLower.contains("/media_history/")
                || normLower.contains("/colgram_preserved/")
                || normLower.contains("/exports/")
                || normLower.contains("/koliti_models/")
                || normLower.contains("/colgram_ai_models/")
                || normLower.contains("/models/")
                || normLower.contains("/shared_prefs/"))) {
            return true;
        }
        if (normLower != null && normLower.contains("/colgram_ota/")) {
            return true;
        }
        if ((lowerName.endsWith(".apk") || lowerName.endsWith(".apk.part") || lowerName.endsWith(".apk.tmp"))
                && ColgramUpdater.isDownloadActive()) {
            return true;
        }
        if (normLower != null && normLower.contains("/koliti_media/")
                && (lowerName.endsWith(".bin") || lowerName.endsWith(".pt"))) {
            return true;
        }
        if (ColgramInfiniteStorage.isAntiDeletePinned(norm)) {
            return true;
        }
        if (isPathActiveNormalized(file, norm, activePaths)) {
            return true;
        }
        if (checkYoungGrace && nowMs > 0L && mtime > 0L && (nowMs - mtime) < YOUNG_FILE_GRACE_MS) {
            return true;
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
                || "exports".equals(lower)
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
        if (!isCompressibleLogName(lower)) return false;
        String normLower = ColgramStorageIndex.normalizePath(file).toLowerCase(Locale.ROOT);
        return isCompressibleLogPath(normLower);
    }

    private static boolean isCompressibleLogName(String lowerName) {
        if (lowerName == null) return false;
        if (lowerName.startsWith("colgram_") || lowerName.startsWith("messages_log")) return false;
        return lowerName.endsWith(".log");
    }

    private static boolean isCompressibleLogPath(String normLower) {
        if (normLower == null) return false;
        return normLower.contains("/logs/")
                || normLower.contains("/cache/")
                || normLower.contains("/.colgram_cache/");
    }

    private static boolean isCompressibleLogFileNormalized(String lowerName, String normLower) {
        return isCompressibleLogName(lowerName) && isCompressibleLogPath(normLower);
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
            for (int slot = 1; slot <= MESSAGES_LOG_ROTATE_SLOTS; slot++) {
                File logGz = new File(filesDir, "messages_log." + slot + ".jsonl.gz");
                if (logGz.isFile() && seen.add(ColgramStorageIndex.normalizePath(logGz))) {
                    total += logGz.length();
                }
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
        lastFullScanCapBytes = stats.capBytes;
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
                        boolean isManagedLog = "messages_log.jsonl".equals(rl) || isRotatedMessagesLogName(rl);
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
        resetZeroReclaimBackoff();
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
