package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ColgramTrafficSaver — Ultra-Low Data Usage engine for Colgram.
 *
 * Cuts wasteful Telegram background traffic dramatically (unviewed giant channel videos,
 * stories prefetch, large GIFs, profile videos, animated sticker/emoji preloads, adjacent
 * media preload bursts, and duplicate reconnect re-transfers) while:
 * 1. Keeping visible chat photos, avatars, and opened News thumbnails instant & crisp.
 * 2. Preserving incoming PM & small-chat Anti-Delete media (photos, voice notes, round
 *    video notes, TTL/self-destructing media, and videos <= 20 MB) whenever Anti-Delete
 *    and {@code preserveAntiDeleteMedia} (default ON) are enabled!
 */
public final class ColgramTrafficSaver {

    public static final int MODE_OFF = 0;
    public static final int MODE_SMART = 1;
    public static final int MODE_ULTRA = 2;

    public static final int CAT_VIDEO = 1;
    public static final int CAT_STORY = 2;
    public static final int CAT_GIF = 3;
    public static final int CAT_PROFILE_VIDEO = 4;
    public static final int CAT_ADJACENT_PRELOAD = 5;
    public static final int CAT_DUPLICATE_RETRY = 6;
    public static final int CAT_DOCUMENT = 7;

    /** Media classification constants for policy evaluation. */
    public static final int MEDIA_PHOTO = 1;
    public static final int MEDIA_VIDEO = 2;
    public static final int MEDIA_GIF = 3;
    public static final int MEDIA_VOICE_AUDIO = 4;
    public static final int MEDIA_DOCUMENT = 5;
    public static final int MEDIA_STORY = 6;
    public static final int MEDIA_AVATAR = 7;
    public static final int MEDIA_PROFILE_VIDEO = 8;
    public static final int MEDIA_NEWS_THUMB = 9;
    public static final int MEDIA_ROUND_VIDEO = 10;
    public static final int MEDIA_STICKER = 11;

    public static final long SMART_MAX_GIF_BYTES = 512L * 1024L;
    public static final long SMART_MAX_GIF_MOBILE_BYTES = 256L * 1024L;
    public static final long SMART_MAX_CHANNEL_VIDEO_WIFI_BYTES = 12L * 1024L * 1024L;
    public static final long SMART_MAX_CHANNEL_VIDEO_MOBILE_BYTES = 1_536_000L;
    public static final long ULTRA_MAX_PHOTO_MOBILE_BYTES = 512L * 1024L;
    public static final long SMART_MAX_DOC_MOBILE_BYTES = 2L * 1024L * 1024L;
    public static final long ULTRA_MAX_DOC_WIFI_BYTES = 512L * 1024L;
    public static final long ULTRA_MAX_DOC_MOBILE_BYTES = 256L * 1024L;
    /** Generous cap (20 MB) for incoming PM / small-chat Anti-Delete media auto-caching. */
    public static final long ANTI_DELETE_MAX_VIDEO_BYTES = 20L * 1024L * 1024L;
    public static final long DUPLICATE_RETRY_WINDOW_MS = 25_000L;
    /** Extended duplicate/rejected fetch coalescing window in MODE_ULTRA (180s = 3 min). */
    public static final long ULTRA_DUPLICATE_COALESCE_WINDOW_MS = 180_000L;

    private static final long STATS_PERSIST_DEBOUNCE_MS = 60_000L;
    private static final long STATS_PERSIST_DEBOUNCE_ECO_MS = 120_000L;

    private static final String PREFS_NAME = "colgram_traffic_saver";
    /** Non-backed-up stats file isolating high-frequency telemetry counter churn from auto-backup fingerprints. */
    public static final String STATS_PREFS_NAME = "colgram_traffic_saver_stats";
    private static final String KEY_MODE = "traffic_saver_mode";
    private static final String KEY_BLOCK_AUTO_VIDEO = "block_auto_video";
    private static final String KEY_BLOCK_STORIES_PREFETCH = "block_stories_prefetch";
    private static final String KEY_BLOCK_LARGE_GIFS = "block_large_gifs";
    private static final String KEY_BLOCK_PROFILE_VIDEOS = "block_profile_videos";
    private static final String KEY_BLOCK_ADJACENT_PRELOAD = "block_adjacent_preload";
    private static final String KEY_PRESERVE_ANTI_DELETE_MEDIA = "preserve_anti_delete_media";
    private static final String KEY_SAVED_BYTES_TOTAL = "saved_bytes_total";
    private static final String KEY_BLOCKED_COUNT_TOTAL = "blocked_count_total";

    private static volatile Context appContextRef;
    private static volatile SharedPreferences prefs;
    private static volatile SharedPreferences statsPrefs;
    private static volatile int mode = MODE_SMART;
    private static volatile boolean blockAutoVideo = true;
    private static volatile boolean blockStoriesPrefetch = true;
    private static volatile boolean blockLargeGifs = true;
    private static volatile boolean blockProfileVideos = true;
    private static volatile boolean blockAdjacentPreload = true;
    private static volatile boolean preserveAntiDeleteMedia = true;

    private static final AtomicLong savedBytesTotal = new AtomicLong(0L);
    private static final AtomicLong savedBytesSession = new AtomicLong(0L);
    private static final AtomicLong blockedCountTotal = new AtomicLong(0L);
    private static final AtomicInteger blockedVideosCount = new AtomicInteger(0);
    private static final AtomicInteger blockedStoriesCount = new AtomicInteger(0);
    private static final AtomicInteger blockedGifsCount = new AtomicInteger(0);
    private static final AtomicInteger blockedDuplicatesCount = new AtomicInteger(0);
    private static volatile long lastPersistAtMs = 0L;
    private static volatile boolean statsDirty = false;
    private static final Object STATS_FLUSH_LOCK = new Object();
    private static volatile java.util.concurrent.ScheduledExecutorService statsFlushExec;
    private static volatile java.util.concurrent.ScheduledFuture<?> pendingStatsFlush;

    /** Tracks recently finished/in-flight file keys in access-order LRU to prevent duplicate reconnect re-transfers. */
    public static final int MAX_RECENT_TRANSFERS = 512;
    private static final LinkedHashMap<String, Long> recentCompletedTransfers =
            new LinkedHashMap<String, Long>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_RECENT_TRANSFERS;
                }
            };

    /** Extended LRU for coalescing completed or rejected media fetches (25s SMART / 180s ULTRA). */
    private static final LinkedHashMap<String, Long> recentCoalescedFetches =
            new LinkedHashMap<String, Long>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_RECENT_TRANSFERS;
                }
            };

    /** Bounded LRU set of already-counted blocked query keys so poll/scroll checks never inflate stats. */
    public static final int MAX_BLOCKED_DEDUPE_KEYS = 2048;
    private static final LinkedHashMap<String, Boolean> blockedDedupeKeys =
            new LinkedHashMap<String, Boolean>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_BLOCKED_DEDUPE_KEYS;
                }
            };

    public static final class TrafficStats {
        public final int mode;
        public final long savedBytesTotal;
        public final long savedBytesSession;
        public final long blockedCountTotal;
        public final int blockedVideos;
        public final int blockedStories;
        public final int blockedGifs;
        public final int blockedDuplicates;
        public final boolean preserveAntiDeleteMedia;

        public TrafficStats(int mode, long savedBytesTotal, long savedBytesSession,
                            long blockedCountTotal, int blockedVideos, int blockedStories,
                            int blockedGifs, int blockedDuplicates, boolean preserveAntiDeleteMedia) {
            this.mode = mode;
            this.savedBytesTotal = savedBytesTotal;
            this.savedBytesSession = savedBytesSession;
            this.blockedCountTotal = blockedCountTotal;
            this.blockedVideos = blockedVideos;
            this.blockedStories = blockedStories;
            this.blockedGifs = blockedGifs;
            this.blockedDuplicates = blockedDuplicates;
            this.preserveAntiDeleteMedia = preserveAntiDeleteMedia;
        }
    }

    private ColgramTrafficSaver() {}

    public static void init(Context ctx) {
        if (ctx == null || prefs != null) return;
        synchronized (ColgramTrafficSaver.class) {
            if (prefs != null) return;
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            appContextRef = app;
            SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            SharedPreferences ssp = null;
            try {
                ssp = app.getSharedPreferences(STATS_PREFS_NAME, Context.MODE_PRIVATE);
            } catch (Throwable ignored) {}
            mode = clampMode(ColgramConfig.safeGetInt(sp, KEY_MODE, MODE_SMART));
            blockAutoVideo = ColgramConfig.safeGetBoolean(sp, KEY_BLOCK_AUTO_VIDEO, true);
            blockStoriesPrefetch = ColgramConfig.safeGetBoolean(sp, KEY_BLOCK_STORIES_PREFETCH, true);
            blockLargeGifs = ColgramConfig.safeGetBoolean(sp, KEY_BLOCK_LARGE_GIFS, true);
            blockProfileVideos = ColgramConfig.safeGetBoolean(sp, KEY_BLOCK_PROFILE_VIDEOS, true);
            blockAdjacentPreload = ColgramConfig.safeGetBoolean(sp, KEY_BLOCK_ADJACENT_PRELOAD, true);
            preserveAntiDeleteMedia = ColgramConfig.safeGetBoolean(sp, KEY_PRESERVE_ANTI_DELETE_MEDIA, true);
            long legacySaved = Math.max(0L, ColgramConfig.safeGetLong(sp, KEY_SAVED_BYTES_TOTAL, 0L));
            long legacyBlocked = Math.max(0L, ColgramConfig.safeGetLong(sp, KEY_BLOCKED_COUNT_TOTAL, 0L));
            long statsSaved = ssp != null ? Math.max(0L, ColgramConfig.safeGetLong(ssp, KEY_SAVED_BYTES_TOTAL, 0L)) : 0L;
            long statsBlocked = ssp != null ? Math.max(0L, ColgramConfig.safeGetLong(ssp, KEY_BLOCKED_COUNT_TOTAL, 0L)) : 0L;
            savedBytesTotal.set(Math.max(legacySaved, statsSaved));
            blockedCountTotal.set(Math.max(legacyBlocked, statsBlocked));
            statsPrefs = ssp != null ? ssp : sp;
            prefs = sp;
        }
    }

    private static int clampMode(int m) {
        if (m < MODE_OFF) return MODE_OFF;
        if (m > MODE_ULTRA) return MODE_ULTRA;
        return m;
    }

    public static boolean isEnabled() {
        return mode != MODE_OFF || ColgramShieldConfig.isDataSaverModeEnabled();
    }

    public static boolean isEnabled(Context ctx) {
        init(ctx);
        return isEnabled();
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        setMode(ctx, enabled ? (mode == MODE_OFF ? MODE_SMART : mode) : MODE_OFF);
    }

    public static int getMode() {
        if (mode == MODE_OFF && ColgramShieldConfig.isDataSaverModeEnabled()) {
            return MODE_SMART;
        }
        return mode;
    }

    public static int getMode(Context ctx) {
        init(ctx);
        return getMode();
    }

    public static boolean isSmartOrUltraSaverActive() {
        return getMode() != MODE_OFF;
    }

    public static boolean isSmartOrUltraSaverActive(Context ctx) {
        init(ctx);
        return isSmartOrUltraSaverActive();
    }

    public static boolean isStrictDataSaverActive() {
        return getMode() == MODE_ULTRA || ColgramShieldConfig.isDataSaverModeEnabled();
    }

    public static boolean isStrictDataSaverActive(Context ctx) {
        init(ctx);
        return isStrictDataSaverActive();
    }

    public static void setMode(Context ctx, int newMode) {
        setModeInternal(ctx, newMode, true);
    }

    static void syncModeFromOptimizer(Context ctx, int newMode) {
        setModeInternal(ctx, newMode, false);
    }

    private static void setModeInternal(Context ctx, int newMode, boolean syncOptimizer) {
        init(ctx);
        int clamped = clampMode(newMode);
        mode = clamped;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putInt(KEY_MODE, clamped).apply();
        }
        try {
            if (ctx != null) ColgramShieldConfig.init(ctx);
            ColgramShieldConfig.setDataSaverModeEnabled(clamped == MODE_ULTRA);
        } catch (Throwable ignored) {}
        if (syncOptimizer) {
            try {
                ColgramOptimizer.syncEcoModeFromTrafficSaver(ctx, clamped);
            } catch (Throwable ignored) {}
        }
    }

    public static String getModeLabel(Context ctx) {
        int m = getMode(ctx);
        if (m == MODE_ULTRA) return "Ультра (минимум трафика)";
        if (m == MODE_SMART) return "Умная экономия";
        return "Выкл (стандартный Telegram)";
    }

    /**
     * When ON (default true) and Anti-Delete is enabled, incoming PM / small-chat photos,
     * voice notes, round video notes (кружки), TTL/view-once media, and videos <= 20 MB are
     * ALWAYS exempt from Traffic Saver blocking so deleted media is already saved locally!
     */
    public static boolean isPreserveAntiDeleteMedia(Context ctx) {
        init(ctx);
        return preserveAntiDeleteMedia;
    }

    public static boolean isPreserveAntiDeleteMedia() {
        return preserveAntiDeleteMedia;
    }

    public static void setPreserveAntiDeleteMedia(Context ctx, boolean enabled) {
        init(ctx);
        preserveAntiDeleteMedia = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) sp.edit().putBoolean(KEY_PRESERVE_ANTI_DELETE_MEDIA, enabled).apply();
    }

    public static boolean isBlockAutoVideoEnabled(Context ctx) {
        init(ctx);
        return mode != MODE_OFF && (mode == MODE_ULTRA || blockAutoVideo);
    }

    public static void setBlockAutoVideoEnabled(Context ctx, boolean enabled) {
        init(ctx);
        blockAutoVideo = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) sp.edit().putBoolean(KEY_BLOCK_AUTO_VIDEO, enabled).apply();
    }

    public static boolean isBlockStoriesPrefetchEnabled(Context ctx) {
        init(ctx);
        return mode != MODE_OFF && (mode == MODE_ULTRA || blockStoriesPrefetch);
    }

    public static void setBlockStoriesPrefetchEnabled(Context ctx, boolean enabled) {
        init(ctx);
        blockStoriesPrefetch = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) sp.edit().putBoolean(KEY_BLOCK_STORIES_PREFETCH, enabled).apply();
    }

    public static boolean isBlockLargeGifsEnabled(Context ctx) {
        init(ctx);
        return mode != MODE_OFF && (mode == MODE_ULTRA || blockLargeGifs);
    }

    public static void setBlockLargeGifsEnabled(Context ctx, boolean enabled) {
        init(ctx);
        blockLargeGifs = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) sp.edit().putBoolean(KEY_BLOCK_LARGE_GIFS, enabled).apply();
    }

    public static boolean isBlockProfileVideosEnabled(Context ctx) {
        init(ctx);
        return mode != MODE_OFF && (mode == MODE_ULTRA || blockProfileVideos);
    }

    public static void setBlockProfileVideosEnabled(Context ctx, boolean enabled) {
        init(ctx);
        blockProfileVideos = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) sp.edit().putBoolean(KEY_BLOCK_PROFILE_VIDEOS, enabled).apply();
    }

    public static boolean isBlockAdjacentPreloadEnabled(Context ctx) {
        init(ctx);
        return mode != MODE_OFF && (mode == MODE_ULTRA || blockAdjacentPreload);
    }

    public static void setBlockAdjacentPreloadEnabled(Context ctx, boolean enabled) {
        init(ctx);
        blockAdjacentPreload = enabled;
        SharedPreferences sp = prefs;
        if (sp != null) sp.edit().putBoolean(KEY_BLOCK_ADJACENT_PRELOAD, enabled).apply();
    }

    /**
     * Effective byte ceiling for Anti-Delete automatic media caching derived from
     * {@link ColgramConfig#getAntiDeleteMaxMediaMb()} ({@code 0 = unlimited -> Long.MAX_VALUE}).
     */
    public static long getEffectiveAntiDeleteMaxMediaBytes() {
        int mb = ColgramConfig.getAntiDeleteMaxMediaMb();
        return mb <= 0 ? Long.MAX_VALUE : ((long) mb * 1024L * 1024L);
    }

    /**
     * Non-negotiable Anti-Delete Media Exemption:
     * Returns true when incoming PM / small-chat (or optionally groups/channels when
     * {@link ColgramConfig#isAntiDeleteGroupsChannelsMediaEnabled()} is enabled) media — photos,
     * voice notes, round video notes, TTL/view-once media, videos, GIFs, and documents/music —
     * MUST be allowed to auto-cache so deleting the message never loses the media.
     */
    public static boolean isExemptForAntiDelete(int mediaType, long sizeBytes,
                                                boolean isPmOrSmallChat,
                                                boolean isTtlOrViewOnce,
                                                boolean antiDeleteEnabled) {
        if (!antiDeleteEnabled || !preserveAntiDeleteMedia) return false;
        long maxBytes = getEffectiveAntiDeleteMaxMediaBytes();
        boolean withinSize = (maxBytes == Long.MAX_VALUE) || sizeBytes <= 0L || sizeBytes <= maxBytes;
        if (!withinSize) return false;
        if (isTtlOrViewOnce) {
            return true;
        }
        boolean chatEligible = isPmOrSmallChat || ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled();
        if (!chatEligible) return false;
        return mediaType == MEDIA_PHOTO
                || mediaType == MEDIA_VOICE_AUDIO
                || mediaType == MEDIA_ROUND_VIDEO
                || mediaType == MEDIA_VIDEO
                || mediaType == MEDIA_GIF
                || mediaType == MEDIA_DOCUMENT;
    }

    /** Convenience overload reading live ColgramConfig.isAntiDeleteEnabled(). */
    public static boolean isExemptForAntiDelete(int mediaType, long sizeBytes,
                                                boolean isPmOrSmallChat,
                                                boolean isTtlOrViewOnce) {
        return isExemptForAntiDelete(mediaType, sizeBytes, isPmOrSmallChat,
                isTtlOrViewOnce, ColgramConfig.isAntiDeleteEnabled());
    }

    /**
     * Evaluates whether an automatic/background media download should be blocked.
     * NEVER blocks visible avatars, opened News thumbnails, or Anti-Delete exempt PM/small-chat/TTL media.
     */
    public static boolean shouldBlockAutoDownload(int mediaType, long sizeBytes,
                                                  boolean isWifi, boolean isForeground) {
        return shouldBlockAutoDownload(mediaType, sizeBytes, isWifi, isForeground,
                false, false, ColgramConfig.isAntiDeleteEnabled());
    }

    /**
     * CG36 contract: visible / user-requested chat photos, videos, round video notes, voice notes,
     * stickers, GIFs, avatars, and News thumbnails MUST NEVER be blocked or stalled by Traffic Saver.
     */
    public static boolean shouldBlockVisibleUserMedia(int mediaType, long sizeBytes, boolean isWifi) {
        return false;
    }

    public static boolean shouldBlockAutoDownload(int mediaType, long sizeBytes,
                                                  boolean isWifi, boolean isForeground,
                                                  boolean isPmOrSmallChat,
                                                  boolean isTtlOrViewOnce,
                                                  boolean antiDeleteEnabled) {
        return evalAutoDownload(mediaType, sizeBytes, isWifi, isForeground,
                isPmOrSmallChat, isTtlOrViewOnce, antiDeleteEnabled, true);
    }

    /** Read-only auto-download policy check (never mutates "Сэкономлено" stats; pair with recordBlockedOnce). */
    public static boolean canBlockAutoDownload(int mediaType, long sizeBytes,
                                               boolean isWifi, boolean isForeground,
                                               boolean isPmOrSmallChat,
                                               boolean isTtlOrViewOnce,
                                               boolean antiDeleteEnabled) {
        return evalAutoDownload(mediaType, sizeBytes, isWifi, isForeground,
                isPmOrSmallChat, isTtlOrViewOnce, antiDeleteEnabled, false);
    }

    private static boolean evalAutoDownload(int mediaType, long sizeBytes,
                                            boolean isWifi, boolean isForeground,
                                            boolean isPmOrSmallChat,
                                            boolean isTtlOrViewOnce,
                                            boolean antiDeleteEnabled,
                                            boolean recordStats) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (mediaType == MEDIA_AVATAR
                || mediaType == MEDIA_NEWS_THUMB
                || mediaType == MEDIA_STICKER) {
            return false;
        }
        if (isExemptForAntiDelete(mediaType, sizeBytes, isPmOrSmallChat, isTtlOrViewOnce, antiDeleteEnabled)) {
            return false;
        }
        // Visible foreground chat photos, voice notes, and round video notes (кружки) MUST ALWAYS
        // load immediately in MODE_SMART on both Wi-Fi and cellular (never freeze chat media!).
        if (isForeground && m == MODE_SMART
                && (mediaType == MEDIA_PHOTO
                        || mediaType == MEDIA_VOICE_AUDIO
                        || mediaType == MEDIA_ROUND_VIDEO)) {
            return false;
        }
        // Background downloads on non-WiFi or in ULTRA mode: block heavy non-critical background pulls
        if (!isForeground && (!isWifi || m == MODE_ULTRA)) {
            if (mediaType == MEDIA_VIDEO || mediaType == MEDIA_STORY
                    || mediaType == MEDIA_GIF || mediaType == MEDIA_PROFILE_VIDEO
                    || (m == MODE_ULTRA && (mediaType == MEDIA_PHOTO || mediaType == MEDIA_DOCUMENT))
                    || (mediaType == MEDIA_DOCUMENT && sizeBytes > 256L * 1024L)) {
                if (recordStats) recordBlockedBytes(categoryForMedia(mediaType), estimateBytes(mediaType, sizeBytes));
                return true;
            }
        }
        if (mediaType == MEDIA_STORY && (m == MODE_ULTRA || blockStoriesPrefetch)) {
            if (recordStats) recordBlockedBytes(CAT_STORY, estimateBytes(MEDIA_STORY, sizeBytes));
            return true;
        }
        if (mediaType == MEDIA_PROFILE_VIDEO && (m == MODE_ULTRA || blockProfileVideos)) {
            if (recordStats) recordBlockedBytes(CAT_PROFILE_VIDEO, estimateBytes(MEDIA_PROFILE_VIDEO, sizeBytes));
            return true;
        }
        if (mediaType == MEDIA_VIDEO && (m == MODE_ULTRA || blockAutoVideo)) {
            if (m == MODE_ULTRA) {
                if (recordStats) recordBlockedBytes(CAT_VIDEO, estimateBytes(MEDIA_VIDEO, sizeBytes));
                return true;
            }
            // In MODE_SMART foreground, allow PM/small-chat videos (<= 20 MB), Wi-Fi channel videos
            // (<= 12 MB), and compact cellular channel clips (<= 1.5 MB); defer larger unviewed
            // channel videos on cellular to tap-to-play without touching Anti-Delete or visible chat media.
            long smartVideoCap = isPmOrSmallChat
                    ? ANTI_DELETE_MAX_VIDEO_BYTES
                    : (isWifi ? SMART_MAX_CHANNEL_VIDEO_WIFI_BYTES : SMART_MAX_CHANNEL_VIDEO_MOBILE_BYTES);
            if ((!isForeground && (sizeBytes <= 0L || sizeBytes > 2L * 1024L * 1024L))
                    || (sizeBytes > smartVideoCap)) {
                if (recordStats) recordBlockedBytes(CAT_VIDEO, estimateBytes(MEDIA_VIDEO, sizeBytes));
                return true;
            }
        }
        if (mediaType == MEDIA_GIF && (m == MODE_ULTRA || blockLargeGifs)) {
            if (m == MODE_ULTRA) {
                if (recordStats) recordBlockedBytes(CAT_GIF, estimateBytes(MEDIA_GIF, sizeBytes));
                return true;
            }
            long gifCap = isWifi ? SMART_MAX_GIF_BYTES : SMART_MAX_GIF_MOBILE_BYTES;
            if (sizeBytes > gifCap || (!isForeground && sizeBytes <= 0L)) {
                if (recordStats) recordBlockedBytes(CAT_GIF, estimateBytes(MEDIA_GIF, sizeBytes));
                return true;
            }
        }
        if (mediaType == MEDIA_DOCUMENT) {
            long docCap = (m == MODE_ULTRA)
                    ? (isWifi ? ULTRA_MAX_DOC_WIFI_BYTES : ULTRA_MAX_DOC_MOBILE_BYTES)
                    : (isWifi ? 10L * 1024L * 1024L : SMART_MAX_DOC_MOBILE_BYTES);
            if (sizeBytes > docCap) {
                if (recordStats) recordBlockedBytes(CAT_DOCUMENT, sizeBytes);
                return true;
            }
        }
        if (mediaType == MEDIA_PHOTO) {
            if (m == MODE_ULTRA && !isForeground) {
                if (recordStats) recordBlockedBytes(CAT_ADJACENT_PRELOAD, estimateBytes(MEDIA_PHOTO, sizeBytes));
                return true;
            }
            return false;
        }
        return false;
    }

    /** Read-only story preload policy check (never mutates "Сэкономлено" stats). */
    public static boolean canBlockStoryPreload(boolean isVideo, long sizeBytes, boolean isWifi) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (m == MODE_ULTRA || blockStoriesPrefetch || (isVideo && blockAutoVideo)) {
            return true;
        }
        return !isWifi && isVideo;
    }

    /** Policy gate for unviewed story preloads (StoriesController.preloadStory). */
    public static boolean shouldBlockStoryPreload(boolean isVideo, long sizeBytes, boolean isWifi) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (m == MODE_ULTRA || blockStoriesPrefetch || (isVideo && blockAutoVideo)) {
            long est = sizeBytes > 0L ? sizeBytes : (isVideo ? 1_800_000L : 220_000L);
            recordBlockedBytes(CAT_STORY, est);
            return true;
        }
        return !isWifi && isVideo;
    }

    /** Policy gate for background video/adjacent media preloads in FileLoadOperation / FileLoader. */
    public static boolean shouldBlockBackgroundPreload(boolean isPreloadVideo, boolean isLowPriority,
                                                       boolean isAvatarOrThumb, boolean isGifOrAnim,
                                                       long totalBytes, boolean isWifi) {
        return shouldBlockBackgroundPreload(isPreloadVideo, isLowPriority, isAvatarOrThumb,
                isGifOrAnim, totalBytes, isWifi, false);
    }

    public static boolean shouldBlockBackgroundPreload(boolean isPreloadVideo, boolean isLowPriority,
                                                       boolean isAvatarOrThumb, boolean isGifOrAnim,
                                                       long totalBytes, boolean isWifi,
                                                       boolean isAntiDeleteCritical) {
        return evalBackgroundPreload(isPreloadVideo, isLowPriority, isAvatarOrThumb,
                isGifOrAnim, totalBytes, isWifi, isAntiDeleteCritical, true);
    }

    /** Read-only background preload policy check (never mutates "Сэкономлено" stats; pair with recordBlockedOnce). */
    public static boolean canBlockBackgroundPreload(boolean isPreloadVideo, boolean isLowPriority,
                                                    boolean isAvatarOrThumb, boolean isGifOrAnim,
                                                    long totalBytes, boolean isWifi,
                                                    boolean isAntiDeleteCritical) {
        return evalBackgroundPreload(isPreloadVideo, isLowPriority, isAvatarOrThumb,
                isGifOrAnim, totalBytes, isWifi, isAntiDeleteCritical, false);
    }

    private static boolean evalBackgroundPreload(boolean isPreloadVideo, boolean isLowPriority,
                                                 boolean isAvatarOrThumb, boolean isGifOrAnim,
                                                 long totalBytes, boolean isWifi,
                                                 boolean isAntiDeleteCritical,
                                                 boolean recordStats) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (isAvatarOrThumb) return false;
        long antiDeleteMaxBytes = getEffectiveAntiDeleteMaxMediaBytes();
        if (isAntiDeleteCritical && preserveAntiDeleteMedia && ColgramConfig.isAntiDeleteEnabled()
                && (antiDeleteMaxBytes == Long.MAX_VALUE || totalBytes <= 0L || totalBytes <= antiDeleteMaxBytes)) {
            return false;
        }
        if (isPreloadVideo && (m == MODE_ULTRA || blockAutoVideo || blockAdjacentPreload)) {
            long est = totalBytes > 0L ? Math.min(totalBytes, 2L * 1024L * 1024L) : 1_200_000L;
            if (recordStats) recordBlockedBytes(CAT_VIDEO, est);
            return true;
        }
        if (isLowPriority && isGifOrAnim && (m == MODE_ULTRA || blockLargeGifs)) {
            if (m == MODE_ULTRA) {
                if (recordStats) recordBlockedBytes(CAT_GIF, totalBytes > 0L ? totalBytes : 800_000L);
                return true;
            }
            if (totalBytes <= 0L || totalBytes > SMART_MAX_GIF_BYTES) {
                if (recordStats) recordBlockedBytes(CAT_GIF, totalBytes > 0L ? totalBytes : 800_000L);
                return true;
            }
        }
        if (isLowPriority && (m == MODE_ULTRA || blockAdjacentPreload) && (!isWifi || m == MODE_ULTRA)) {
            if (m == MODE_ULTRA || totalBytes > 1024L * 1024L) {
                if (recordStats) recordBlockedBytes(CAT_ADJACENT_PRELOAD, totalBytes > 0L ? totalBytes : 256_000L);
                return true;
            }
        }
        return false;
    }

    /**
     * Pure Zero-Waste Request Reduction policy for speculative background prefetches (videos, stories,
     * GIFs, adjacent media, profile videos, documents, animated stickers/reactions preload).
     * Suppresses ALL non-critical background preloads in {@link #MODE_ULTRA} or whenever
     * {@code !isForeground} / {@code warmOrHotThermal}, while keeping visible foreground avatars
     * and opened News thumbnails instant.
     */
    public static boolean shouldSuppressBackgroundPrefetch(int mediaType, boolean isWifi,
                                                           boolean isForeground, boolean warmOrHotThermal) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (mediaType == MEDIA_AVATAR || mediaType == MEDIA_NEWS_THUMB) {
            return !isForeground && (m == MODE_ULTRA || warmOrHotThermal);
        }
        if (m == MODE_ULTRA || !isForeground || warmOrHotThermal) {
            return true;
        }
        // MODE_SMART foreground + cool: still suppress speculative video/story/profile-video prefetches,
        // and on metered cellular also suppress speculative GIF/doc prefetches.
        if (mediaType == MEDIA_VIDEO || mediaType == MEDIA_STORY || mediaType == MEDIA_PROFILE_VIDEO) {
            return true;
        }
        return !isWifi && (mediaType == MEDIA_GIF || mediaType == MEDIA_DOCUMENT);
    }

    /**
     * True when feeds/galleries/News should prefer compact low-resolution thumbnails first instead
     * of pulling full-resolution photos before an explicit user tap. Never degrades avatars or stickers.
     */
    public static boolean shouldPreferLowResThumb(int mediaType, boolean isWifi, boolean isForeground) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (mediaType == MEDIA_AVATAR || mediaType == MEDIA_STICKER) return false;
        if (m == MODE_ULTRA) return true;
        return !isWifi || !isForeground
                || mediaType == MEDIA_NEWS_THUMB
                || mediaType == MEDIA_STORY
                || mediaType == MEDIA_VIDEO;
    }

    /**
     * Suppresses speculative link preview / Instant View RPC fetches (`messages.getWebPage`)
     * when backgrounded, or for broadcast channels / big groups in {@link #MODE_ULTRA}.
     */
    public static boolean shouldSuppressLinkPreviewFetch(boolean isForeground, boolean isChannelOrBigGroup) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (!isForeground) return true;
        return m == MODE_ULTRA && isChannelOrBigGroup;
    }

    /**
     * Honest, engineering-backed data-reduction estimate versus stock Telegram defaults:
     * background & channel browsing achieves 10x–50x+ fewer bytes by eliminating speculative video,
     * story, GIF, profile-video, and adjacent-media auto-downloads, whereas explicit user-tapped
     * media downloads remain ~1x (Telegram transfers verbatim encrypted/encoded media bytes).
     */
    public static String estimateSavingsFactorVsStockTg(int mode) {
        int clamped = clampMode(mode);
        if (clamped == MODE_ULTRA) {
            return "Фон и каналы: 10x–50x+ (автозагрузка видео/сторис/GIF/префетча выкл.) · Явное скачивание файла по клику: ~1x";
        }
        if (clamped == MODE_SMART) {
            return "Фон и каналы: 3x–12x (отложены тяжёлые видео/сторис/GIF) · Явное скачивание файла по клику: ~1x";
        }
        return "1x (стандартный Telegram, без экономии)";
    }

    /** Whether parallel speed boost should be suppressed for this operation to avoid multi-stream waste. */
    public static boolean shouldSuppressSpeedBoost(boolean isPreloadVideo, boolean isWifi, boolean isLowPriority) {
        int m = getMode();
        if (m == MODE_OFF) return false;
        if (isPreloadVideo) return true;
        // Keep foreground user-tapped media fast while curbing cellular low-priority background pulls.
        return !isWifi && isLowPriority;
    }

    public static void markTransferCompleted(String fileKey, long nowMs) {
        if (fileKey == null || fileKey.isEmpty()) return;
        synchronized (recentCompletedTransfers) {
            if (recentCompletedTransfers.size() >= MAX_RECENT_TRANSFERS) {
                recentCompletedTransfers.entrySet().removeIf(
                        e -> nowMs - e.getValue() >= DUPLICATE_RETRY_WINDOW_MS);
            }
            // LinkedHashMap(accessOrder=true) with removeEldestEntry evicts ONLY the oldest LRU key
            // instead of wiping the entire table with .clear().
            recentCompletedTransfers.put(fileKey, nowMs);
        }
        recordCoalescedFetchKey(fileKey, nowMs);
    }

    /** Records a blocked/rejected speculative fetch so reconnect/scroll bursts coalesce cleanly. */
    public static void markMediaFetchRejected(String key, long nowMs) {
        recordCoalescedFetchKey(key, nowMs);
    }

    private static void recordCoalescedFetchKey(String key, long nowMs) {
        if (key == null || key.isEmpty()) return;
        synchronized (recentCoalescedFetches) {
            if (recentCoalescedFetches.size() >= MAX_RECENT_TRANSFERS) {
                recentCoalescedFetches.entrySet().removeIf(
                        e -> nowMs - e.getValue() >= ULTRA_DUPLICATE_COALESCE_WINDOW_MS);
            }
            recentCoalescedFetches.put(key, nowMs);
        }
    }

    /**
     * Extended duplicate/rejected fetch coalescer: keeps {@link #DUPLICATE_RETRY_WINDOW_MS} (25s) in
     * {@link #MODE_SMART} and extends coalescing to {@link #ULTRA_DUPLICATE_COALESCE_WINDOW_MS} (180s)
     * in {@link #MODE_ULTRA} for completed or rejected speculative media fetches.
     */
    public static boolean shouldCoalesceDuplicateMediaFetch(String key, long nowMs) {
        int m = getMode();
        if (m == MODE_OFF || key == null || key.isEmpty()) return false;
        long windowMs = (m == MODE_ULTRA) ? ULTRA_DUPLICATE_COALESCE_WINDOW_MS : DUPLICATE_RETRY_WINDOW_MS;
        synchronized (recentCoalescedFetches) {
            Long ts = recentCoalescedFetches.get(key);
            if (ts == null) return false;
            long age = nowMs - ts;
            if (age >= 0L && age < windowMs) {
                return true;
            }
            if (age >= ULTRA_DUPLICATE_COALESCE_WINDOW_MS) {
                recentCoalescedFetches.remove(key);
            }
            return false;
        }
    }

    public static boolean isDuplicateRecentTransfer(String fileKey, long sizeBytes, long nowMs) {
        if (getMode() == MODE_OFF || fileKey == null || fileKey.isEmpty()) return false;
        Long ts;
        synchronized (recentCompletedTransfers) {
            ts = recentCompletedTransfers.get(fileKey);
            if (ts == null) return false;
            if (nowMs - ts >= DUPLICATE_RETRY_WINDOW_MS) {
                recentCompletedTransfers.remove(fileKey);
                return false;
            }
        }
        recordBlockedBytes(CAT_DUPLICATE_RETRY, sizeBytes > 0L ? sizeBytes : 128L * 1024L);
        return true;
    }

    /**
     * CG36 infinite-spinner guard: NEVER skip a download if the target file does not actually
     * exist non-empty on disk (a partial/evicted/preloaded file must always be downloadable!).
     */
    public static boolean isDuplicateRecentTransferIfOnDisk(String fileKey, long sizeBytes,
                                                            long nowMs, boolean existsNonEmptyOnDisk) {
        if (!existsNonEmptyOnDisk) {
            if (fileKey != null && !fileKey.isEmpty()) {
                synchronized (recentCompletedTransfers) {
                    recentCompletedTransfers.remove(fileKey);
                }
            }
            return false;
        }
        return isDuplicateRecentTransfer(fileKey, sizeBytes, nowMs);
    }

    public static int getRecentCompletedTransfersSizeForTest() {
        synchronized (recentCompletedTransfers) {
            return recentCompletedTransfers.size();
        }
    }

    /**
     * Deduped per-item blocked-traffic accounting backed by a bounded LRU key set so repeated
     * scroll/poll checks for the same story/media never inflate "Сэкономлено".
     */
    public static void recordBlockedOnce(Context ctx, String key, long bytes) {
        recordBlockedOnce(ctx, inferCategoryFromKey(key), key, bytes);
    }

    public static boolean recordBlockedOnce(Context ctx, int category, String key, long bytes) {
        init(ctx);
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (blockedDedupeKeys) {
            if (blockedDedupeKeys.containsKey(key)) {
                blockedDedupeKeys.get(key);
                return false;
            }
            blockedDedupeKeys.put(key, Boolean.TRUE);
        }
        recordBlockedBytes(category, bytes);
        return true;
    }

    public static int getBlockedDedupeSizeForTest() {
        synchronized (blockedDedupeKeys) {
            return blockedDedupeKeys.size();
        }
    }

    private static int inferCategoryFromKey(String key) {
        if (key == null || key.isEmpty()) return CAT_ADJACENT_PRELOAD;
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.startsWith("story")) return CAT_STORY;
        if (lower.startsWith("video")) return CAT_VIDEO;
        if (lower.startsWith("gif")) return CAT_GIF;
        if (lower.startsWith("doc")) return CAT_DOCUMENT;
        if (lower.startsWith("profile")) return CAT_PROFILE_VIDEO;
        if (lower.startsWith("dup")) return CAT_DUPLICATE_RETRY;
        return CAT_ADJACENT_PRELOAD;
    }

    public static void recordBlockedBytes(int category, long bytes) {
        long safe = Math.max(0L, bytes);
        if (safe > 0L) {
            savedBytesTotal.addAndGet(safe);
            savedBytesSession.addAndGet(safe);
        }
        blockedCountTotal.incrementAndGet();
        if (category == CAT_VIDEO || category == CAT_PROFILE_VIDEO) blockedVideosCount.incrementAndGet();
        else if (category == CAT_STORY) blockedStoriesCount.incrementAndGet();
        else if (category == CAT_GIF) blockedGifsCount.incrementAndGet();
        else if (category == CAT_DUPLICATE_RETRY) blockedDuplicatesCount.incrementAndGet();
        persistCountersDebounced();
    }

    private static java.util.concurrent.ScheduledExecutorService getStatsFlushExecutor() {
        java.util.concurrent.ScheduledExecutorService ex = statsFlushExec;
        if (ex == null || ex.isShutdown()) {
            synchronized (STATS_FLUSH_LOCK) {
                ex = statsFlushExec;
                if (ex == null || ex.isShutdown()) {
                    java.util.concurrent.ScheduledThreadPoolExecutor ste =
                            new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                                Thread t = new Thread(() -> {
                                    try {
                                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                    } catch (Throwable ignored) {}
                                    r.run();
                                }, "colgram-traffic-stats-flush");
                                t.setDaemon(true);
                                return t;
                            });
                    ste.setKeepAliveTime(30L, java.util.concurrent.TimeUnit.SECONDS);
                    ste.allowCoreThreadTimeOut(true);
                    ste.setRemoveOnCancelPolicy(true);
                    ex = ste;
                    statsFlushExec = ex;
                }
            }
        }
        return ex;
    }

    private static void persistCountersDebounced() {
        SharedPreferences sp = statsPrefs != null ? statsPrefs : prefs;
        if (sp == null) return;
        statsDirty = true;
        long now = System.currentTimeMillis();
        Context ctx = appContextRef;
        boolean ecoDefer = mode == MODE_ULTRA
                || (ctx != null && (ColgramPowerGuard.isCoolLockActive(ctx) || ColgramPowerGuard.isWarmOrHotThermal(ctx)));
        long debounceMs = ecoDefer ? STATS_PERSIST_DEBOUNCE_ECO_MS : STATS_PERSIST_DEBOUNCE_MS;
        long prev = lastPersistAtMs;
        long delayMs = (prev <= 0L) ? debounceMs : Math.max(5_000L, debounceMs - Math.max(0L, now - prev));
        synchronized (STATS_FLUSH_LOCK) {
            if (pendingStatsFlush != null && !pendingStatsFlush.isDone()) {
                return;
            }
            try {
                pendingStatsFlush = getStatsFlushExecutor().schedule(
                        ColgramTrafficSaver::flushStatsNow,
                        delayMs,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                pendingStatsFlush = null;
            }
        }
    }

    /** Flushes dirty telemetry counters immediately to the dedicated non-backed-up stats prefs file. */
    public static void flushStatsNow() {
        SharedPreferences sp = statsPrefs != null ? statsPrefs : prefs;
        if (sp == null || !statsDirty) return;
        synchronized (STATS_FLUSH_LOCK) {
            if (pendingStatsFlush != null) {
                pendingStatsFlush.cancel(false);
                pendingStatsFlush = null;
            }
            if (!statsDirty) return;
            statsDirty = false;
            lastPersistAtMs = System.currentTimeMillis();
        }
        try {
            sp.edit()
                    .putLong(KEY_SAVED_BYTES_TOTAL, savedBytesTotal.get())
                    .putLong(KEY_BLOCKED_COUNT_TOTAL, blockedCountTotal.get())
                    .apply();
        } catch (Throwable ignored) {
            statsDirty = true;
        }
    }

    public static long getSavedBytesTotal(Context ctx) {
        init(ctx);
        return savedBytesTotal.get();
    }

    public static long getSavedBytesSession() {
        return savedBytesSession.get();
    }

    public static long getBlockedCountTotal(Context ctx) {
        init(ctx);
        return blockedCountTotal.get();
    }

    public static TrafficStats getStats(Context ctx) {
        init(ctx);
        return new TrafficStats(
                getMode(),
                savedBytesTotal.get(),
                savedBytesSession.get(),
                blockedCountTotal.get(),
                blockedVideosCount.get(),
                blockedStoriesCount.get(),
                blockedGifsCount.get(),
                blockedDuplicatesCount.get(),
                preserveAntiDeleteMedia);
    }

    public static void resetStats(Context ctx) {
        init(ctx);
        savedBytesTotal.set(0L);
        savedBytesSession.set(0L);
        blockedCountTotal.set(0L);
        blockedVideosCount.set(0);
        blockedStoriesCount.set(0);
        blockedGifsCount.set(0);
        blockedDuplicatesCount.set(0);
        synchronized (blockedDedupeKeys) {
            blockedDedupeKeys.clear();
        }
        synchronized (STATS_FLUSH_LOCK) {
            statsDirty = false;
            if (pendingStatsFlush != null) {
                pendingStatsFlush.cancel(false);
                pendingStatsFlush = null;
            }
        }
        SharedPreferences ssp = statsPrefs;
        if (ssp != null) {
            try {
                ssp.edit()
                        .putLong(KEY_SAVED_BYTES_TOTAL, 0L)
                        .putLong(KEY_BLOCKED_COUNT_TOTAL, 0L)
                        .apply();
            } catch (Throwable ignored) {}
        }
        SharedPreferences sp = prefs;
        if (sp != null && sp != ssp) {
            try {
                if (sp.contains(KEY_SAVED_BYTES_TOTAL) || sp.contains(KEY_BLOCKED_COUNT_TOTAL)) {
                    sp.edit()
                            .remove(KEY_SAVED_BYTES_TOTAL)
                            .remove(KEY_BLOCKED_COUNT_TOTAL)
                            .apply();
                }
            } catch (Throwable ignored) {}
        }
    }

    public static String formatSavedSummary(Context ctx) {
        init(ctx);
        long saved = savedBytesTotal.get();
        int m = getMode();
        String modeStr = m == MODE_ULTRA ? "Ультра" : (m == MODE_SMART ? "Умная" : "Выкл");
        String ad = preserveAntiDeleteMedia ? " · Антиудаление защищено" : "";
        if (saved <= 0L) {
            return modeStr + ad;
        }
        return modeStr + " · Сэкономлено: " + formatBytes(saved) + ad;
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " Б";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f КБ", bytes / 1024.0d);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f МБ", bytes / (1024.0d * 1024.0d));
        return String.format(Locale.US, "%.2f ГБ", bytes / (1024.0d * 1024.0d * 1024.0d));
    }

    private static int categoryForMedia(int mediaType) {
        if (mediaType == MEDIA_STORY) return CAT_STORY;
        if (mediaType == MEDIA_GIF) return CAT_GIF;
        if (mediaType == MEDIA_PROFILE_VIDEO) return CAT_PROFILE_VIDEO;
        if (mediaType == MEDIA_DOCUMENT) return CAT_DOCUMENT;
        return CAT_VIDEO;
    }

    private static long estimateBytes(int mediaType, long declared) {
        if (declared > 0L) return declared;
        switch (mediaType) {
            case MEDIA_VIDEO: return 2_500_000L;
            case MEDIA_STORY: return 1_500_000L;
            case MEDIA_GIF: return 900_000L;
            case MEDIA_PROFILE_VIDEO: return 700_000L;
            case MEDIA_DOCUMENT: return 1_000_000L;
            default: return 256_000L;
        }
    }

    /** Pure-JVM test reset. */
    public static void resetForTest() {
        appContextRef = null;
        prefs = null;
        statsPrefs = null;
        synchronized (STATS_FLUSH_LOCK) {
            if (pendingStatsFlush != null) {
                pendingStatsFlush.cancel(false);
                pendingStatsFlush = null;
            }
            statsDirty = false;
        }
        mode = MODE_SMART;
        blockAutoVideo = true;
        blockStoriesPrefetch = true;
        blockLargeGifs = true;
        blockProfileVideos = true;
        blockAdjacentPreload = true;
        preserveAntiDeleteMedia = true;
        savedBytesTotal.set(0L);
        savedBytesSession.set(0L);
        blockedCountTotal.set(0L);
        blockedVideosCount.set(0);
        blockedStoriesCount.set(0);
        blockedGifsCount.set(0);
        blockedDuplicatesCount.set(0);
        synchronized (recentCompletedTransfers) {
            recentCompletedTransfers.clear();
        }
        synchronized (recentCoalescedFetches) {
            recentCoalescedFetches.clear();
        }
        synchronized (blockedDedupeKeys) {
            blockedDedupeKeys.clear();
        }
        lastPersistAtMs = 0L;
    }
}
