package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/**
 * Policy, toggle persistence, format classification, dimension/duration sanitization,
 * and bounded cache hygiene for sending Telegram Premium stickers for free on non-Premium
 * accounts without triggering MTProto {@code 400 PREMIUM_ACCOUNT_REQUIRED}.
 *
 * <p>Pure Android/Java core module with zero Telegram client imports so this class compiles
 * cleanly inside {@code colgram-core} and runs deterministically in pure-JVM unit tests.
 */
public final class ColgramFreePremiumStickers {

    public static final String PREFS_NAME = "colgram_free_premium_stickers";
    public static final String KEY_ENABLED = "free_premium_stickers_enabled";

    public static final int FORMAT_UNKNOWN = 0;
    public static final int FORMAT_WEBP = 1;
    public static final int FORMAT_WEBM = 2;
    public static final int FORMAT_TGS = 3;

    public static final int MAX_STICKER_SIDE = 512;
    public static final long MAX_WEBP_BYTES = 512L * 1024L;
    public static final long MAX_WEBM_BYTES = 255L * 1024L;
    public static final double MIN_VIDEO_DURATION_SEC = 0.1d;
    public static final double MAX_VIDEO_DURATION_SEC = 3.0d;
    public static final long MAX_VIDEO_DURATION_MS = 2_950L;
    public static final double DEFAULT_VIDEO_DURATION_SEC = 2.0d;
    public static final long DOWNLOAD_WAIT_TIMEOUT_MS = 15_000L;
    public static final long UPLOAD_WAIT_TIMEOUT_MS = 30_000L;
    public static final long UPLOADED_DOC_CACHE_TTL_MS = 20L * 60L * 1000L;
    public static final int UPLOADED_DOC_CACHE_MAX_ENTRIES = 64;

    public static final String CACHE_FILE_PREFIX = "colgram_free_sticker_";
    public static final String CACHE_FILE_PREFIX_V3 = "colgram_free_sticker_v3_";
    public static final String CACHE_FILE_PREFIX_V4 = "colgram_free_sticker_v4_";
    public static final long CACHE_MAX_AGE_MS = 30L * 60L * 1000L;
    public static final int CACHE_MAX_FILES = 96;
    public static final int MAX_ALT_LENGTH = 16;
    public static final String DEFAULT_STICKER_ALT = "\u2B50";

    private static final int COPY_BUFFER_BYTES = 8192;

    private static volatile SharedPreferences prefs;
    private static volatile boolean enabled = true;
    private static volatile boolean loaded = false;

    private ColgramFreePremiumStickers() {}

    /**
     * Returns whether free Premium sticker sending is enabled (defaults to {@code true}).
     * Safe to call with {@code null} context or inside pure-JVM tests.
     */
    public static boolean isEnabled(Context ctx) {
        if (!loaded && ctx != null) {
            synchronized (ColgramFreePremiumStickers.class) {
                if (!loaded) {
                    try {
                        Context app = ctx.getApplicationContext();
                        Context target = app != null ? app : ctx;
                        SharedPreferences sp = target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                        if (sp != null) {
                            prefs = sp;
                            enabled = sp.getBoolean(KEY_ENABLED, true);
                        }
                    } catch (Throwable ignored) {
                        // Keep safe volatile default true on uninitialized/mock contexts.
                    } finally {
                        loaded = true;
                    }
                }
            }
        }
        return enabled;
    }

    /** Returns the cached toggle value (defaults to {@code true}). */
    public static boolean isEnabled() {
        return enabled;
    }

    /** Persists the toggle value and updates the in-memory cache immediately. */
    public static void setEnabled(Context ctx, boolean value) {
        synchronized (ColgramFreePremiumStickers.class) {
            enabled = value;
            loaded = true;
            SharedPreferences sp = prefs;
            if (sp == null && ctx != null) {
                try {
                    Context app = ctx.getApplicationContext();
                    Context target = app != null ? app : ctx;
                    sp = target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    prefs = sp;
                } catch (Throwable ignored) {}
            }
            if (sp != null) {
                try {
                    sp.edit().putBoolean(KEY_ENABLED, value).apply();
                } catch (Throwable ignored) {}
            }
        }
    }

    public static void initForTest(SharedPreferences sp) {
        if (sp == null) {
            return;
        }
        synchronized (ColgramFreePremiumStickers.class) {
            prefs = sp;
            enabled = sp.getBoolean(KEY_ENABLED, true);
            loaded = true;
        }
    }

    public static void resetForTests() {
        synchronized (ColgramFreePremiumStickers.class) {
            prefs = null;
            enabled = true;
            loaded = false;
        }
    }

    /**
     * Returns {@code true} when a non-Premium user should bypass the Telegram Premium sticker
     * paywall/lock UI. Stock behavior is untouched whenever {@code accountIsPremium} is {@code true}
     * or the sticker is not a Premium sticker.
     */
    public static boolean shouldBypassPremiumLock(
            boolean accountIsPremium, boolean featureEnabled, boolean isPremiumSticker) {
        return !accountIsPremium && featureEnabled && isPremiumSticker;
    }

    /**
     * Returns {@code true} when {@code SendMessagesHelper} must intercept and upload a sanitized
     * free sticker instead of sending a {@code TL_inputMediaDocument} pointing to a Premium
     * sticker document ID (which Telegram servers reject with {@code PREMIUM_ACCOUNT_REQUIRED}).
     */
    public static boolean shouldInterceptSend(
            boolean accountIsPremium,
            boolean featureEnabled,
            boolean isPremiumSticker,
            boolean isGifDocument) {
        return !accountIsPremium && featureEnabled && isPremiumSticker && !isGifDocument;
    }

    /** Classifies the sticker source format from its MIME type and optional local file path. */
    public static int classifyStickerFormat(String mimeType, String filePath) {
        if (mimeType != null) {
            String m = mimeType.trim().toLowerCase(Locale.US);
            if ("image/webp".equals(m)) {
                return FORMAT_WEBP;
            }
            if ("video/webm".equals(m)) {
                return FORMAT_WEBM;
            }
            if ("application/x-tgsticker".equals(m) || "application/x-tgsdice".equals(m)) {
                return FORMAT_TGS;
            }
        }
        if (filePath != null) {
            String p = filePath.trim().toLowerCase(Locale.US);
            if (p.endsWith(".webp")) {
                return FORMAT_WEBP;
            }
            if (p.endsWith(".webm")) {
                return FORMAT_WEBM;
            }
            if (p.endsWith(".tgs") || p.endsWith(".json")) {
                return FORMAT_TGS;
            }
        }
        return FORMAT_UNKNOWN;
    }

    /** Target upload MIME type accepted by Telegram servers for free borderless stickers. */
    public static String targetUploadMimeType(int sourceFormat) {
        return (sourceFormat == FORMAT_WEBM || sourceFormat == FORMAT_TGS) ? "video/webm" : "image/webp";
    }

    /** Target filename attribute matching {@link #targetUploadMimeType(int)}. */
    public static String targetUploadFileName(int sourceFormat) {
        return (sourceFormat == FORMAT_WEBM || sourceFormat == FORMAT_TGS) ? "sticker.webm" : "sticker.webp";
    }

    /** Target cache file extension matching {@link #targetUploadMimeType(int)}. */
    public static String targetUploadExtension(int sourceFormat) {
        return (sourceFormat == FORMAT_WEBM || sourceFormat == FORMAT_TGS) ? "webm" : "webp";
    }

    /**
     * Computes valid Telegram sticker dimensions fitting inside 512x512 while preserving aspect ratio.
     * Invalid or non-positive inputs default to {@code [512, 512]}.
     */
    public static int[] computeStickerDimensions(int srcWidth, int srcHeight) {
        if (srcWidth <= 0 || srcHeight <= 0) {
            return new int[]{MAX_STICKER_SIDE, MAX_STICKER_SIDE};
        }
        if (srcWidth == srcHeight) {
            return new int[]{MAX_STICKER_SIDE, MAX_STICKER_SIDE};
        }
        int outW;
        int outH;
        if (srcWidth > srcHeight) {
            outW = MAX_STICKER_SIDE;
            outH = Math.max(1, Math.min(MAX_STICKER_SIDE, (int) Math.round((double) srcHeight * MAX_STICKER_SIDE / srcWidth)));
        } else {
            outH = MAX_STICKER_SIDE;
            outW = Math.max(1, Math.min(MAX_STICKER_SIDE, (int) Math.round((double) srcWidth * MAX_STICKER_SIDE / srcHeight)));
        }
        return new int[]{outW, outH};
    }

    /** Returns {@code true} if an existing WebP file can be uploaded verbatim after byte-copying. */
    public static boolean canReuseWebpBytesDirectly(int width, int height, long fileBytes) {
        return width > 0
                && height > 0
                && width <= MAX_STICKER_SIDE
                && height <= MAX_STICKER_SIDE
                && fileBytes > 0L
                && fileBytes <= MAX_WEBP_BYTES;
    }

    /**
     * Returns {@code true} when an existing VP9 WEBM sticker satisfies Telegram's strict
     * non-Premium video sticker constraints (one side 512, other <= 512, <= 3.0s, <= 255 KB).
     */
    public static boolean canReuseWebmBytesDirectly(int width, int height, double durationSec, long fileBytes) {
        return width > 0
                && height > 0
                && width <= MAX_STICKER_SIDE
                && height <= MAX_STICKER_SIDE
                && (width == MAX_STICKER_SIDE || height == MAX_STICKER_SIDE)
                && !Double.isNaN(durationSec)
                && !Double.isInfinite(durationSec)
                && durationSec > 0.0d
                && durationSec <= MAX_VIDEO_DURATION_SEC
                && fileBytes > 0L
                && fileBytes <= MAX_WEBM_BYTES;
    }

    /**
     * Returns {@code {targetFps, targetBitrateBps}} for adaptive VP9+alpha sticker encoding
     * attempts {@code 0..5}, starting crisp at 30fps / 360 kbps and stepping down smoothly
     * to stay strictly within 255 KB.
     */
    public static int[] selectWebmEncodePass(int attempt, int srcFps) {
        int clampedSrc = Math.max(15, Math.min(30, srcFps > 0 ? srcFps : 30));
        int targetFps;
        int targetBitrate;
        switch (attempt) {
            case 0:
                targetFps = 30;
                targetBitrate = 360_000;
                break;
            case 1:
                targetFps = 24;
                targetBitrate = 250_000;
                break;
            case 2:
                targetFps = 20;
                targetBitrate = 170_000;
                break;
            case 3:
                targetFps = 15;
                targetBitrate = 115_000;
                break;
            default:
                targetFps = 12;
                targetBitrate = 80_000;
                break;
        }
        return new int[]{attempt >= 4 ? Math.min(targetFps, clampedSrc) : Math.min(targetFps, clampedSrc), targetBitrate};
    }

    /**
     * Closed-loop proportional bitrate scaling when a previous VP9 encode overshot {@code maxBytes}.
     */
    public static long computeAdaptiveNextBitrate(long prevBitrate, long actualBytes, long maxBytes, int nextAttempt) {
        int[] plan = selectWebmEncodePass(nextAttempt, 30);
        long passDefault = plan[1];
        if (actualBytes <= maxBytes || prevBitrate <= 0L || maxBytes <= 0L) {
            return passDefault;
        }
        long scaled = (long) (prevBitrate * ((maxBytes * 0.90d) / Math.max(1L, actualBytes)));
        long upper = Math.max(65_000L, prevBitrate - 25_000L);
        long clamped = Math.max(65_000L, Math.min(upper, scaled));
        return Math.min(passDefault, clamped);
    }

    /**
     * Ensures static {@code image/webp} fallbacks NEVER poison the server document cache
     * for animated ({@code TGS}/{@code WEBM}) Premium stickers.
     */
    public static boolean shouldCacheUploadedFreeSticker(int sourceFormat, String uploadedMime) {
        String m = uploadedMime == null ? "" : uploadedMime.trim().toLowerCase(Locale.US);
        if (sourceFormat == FORMAT_TGS || sourceFormat == FORMAT_WEBM) {
            return "video/webm".equals(m);
        }
        if (sourceFormat == FORMAT_WEBP) {
            return "image/webp".equals(m) || "video/webm".equals(m);
        }
        return false;
    }

    /** Verifies a WEBM/MKV file exists, fits Telegram's 255 KB cap, and starts with EBML magic. */
    public static boolean hasValidWebmHeader(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        long len = file.length();
        if (len <= 16L || len > MAX_WEBM_BYTES) {
            return false;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] magic = new byte[4];
            int n = in.read(magic);
            return n == 4
                    && (magic[0] & 0xFF) == 0x1A
                    && (magic[1] & 0xFF) == 0x45
                    && (magic[2] & 0xFF) == 0xDF
                    && (magic[3] & 0xFF) == 0xA3;
        } catch (IOException ignored) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {}
            }
        }
    }

    /** Builds a deterministic cache filename so repeat sends skip re-encoding. */
    public static String buildDeterministicCacheFileName(long docId, String ext) {
        long safeId = docId == Long.MIN_VALUE ? 0L : Math.abs(docId);
        String safeExt = "webm".equalsIgnoreCase(ext) ? "webm" : "webp";
        return CACHE_FILE_PREFIX_V3 + safeId + "." + safeExt;
    }

    /** Builds a V4 deterministic cache filename isolated from legacy V3 caches. */
    public static String buildDeterministicCacheFileNameV4(long docId, String ext) {
        long safeId = docId == Long.MIN_VALUE ? 0L : Math.abs(docId);
        String safeExt = "webm".equalsIgnoreCase(ext) ? "webm" : "webp";
        return CACHE_FILE_PREFIX_V4 + safeId + "." + safeExt;
    }

    /** Builds a unique temporary upload staging path so parallel uploads never share an InputFile. */
    public static String buildUploadStagingFileName(long docId, long nonce, String ext) {
        long safeId = docId == Long.MIN_VALUE ? 0L : Math.abs(docId);
        long safeNonce = nonce == Long.MIN_VALUE ? 0L : Math.abs(nonce);
        String safeExt = "webm".equalsIgnoreCase(ext) ? "webm" : "webp";
        return CACHE_FILE_PREFIX + "up_" + safeId + "_" + safeNonce + "." + safeExt;
    }

    /** Clamps WEBM video sticker duration into Telegram's accepted range {@code [0.1, 3.0]}. */
    public static double clampVideoDuration(double durationSec) {
        if (Double.isNaN(durationSec) || Double.isInfinite(durationSec) || durationSec <= 0.0d) {
            return DEFAULT_VIDEO_DURATION_SEC;
        }
        if (durationSec < MIN_VIDEO_DURATION_SEC) {
            return MIN_VIDEO_DURATION_SEC;
        }
        if (durationSec > MAX_VIDEO_DURATION_SEC) {
            return MAX_VIDEO_DURATION_SEC;
        }
        return durationSec;
    }

    /** Sanitizes sticker alt emoji metadata so {@code TL_documentAttributeSticker.alt} is never null. */
    public static String normalizeStickerAlt(String rawAlt) {
        if (rawAlt == null) {
            return DEFAULT_STICKER_ALT;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < rawAlt.length() && sb.length() < MAX_ALT_LENGTH; i++) {
            char c = rawAlt.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        String trimmed = sb.toString().trim();
        return trimmed.isEmpty() ? DEFAULT_STICKER_ALT : trimmed;
    }

    /**
     * Returns prioritized, deduplicated, in-bounds frame indices to probe when rasterizing an
     * animated TGS sticker into a single crisp static WebP frame (avoids blank fade-in frame 0).
     */
    public static int[] candidateFrameIndices(int frameCount) {
        if (frameCount <= 1) {
            return new int[]{0};
        }
        int last = frameCount - 1;
        int[] raw = new int[]{
                Math.min(last, Math.max(0, frameCount / 3)),
                Math.min(last, Math.max(0, frameCount / 2)),
                Math.min(last, Math.max(0, (frameCount * 2) / 3)),
                Math.min(last, Math.max(0, frameCount / 6)),
                0
        };
        int[] unique = new int[raw.length];
        int count = 0;
        for (int idx : raw) {
            boolean seen = false;
            for (int j = 0; j < count; j++) {
                if (unique[j] == idx) {
                    seen = true;
                    break;
                }
            }
            if (!seen) {
                unique[count++] = idx;
            }
        }
        return Arrays.copyOf(unique, count);
    }

    /** Builds a safe, collision-free cache filename inside {@code MEDIA_DIR_CACHE}. */
    public static String buildSanitizedCacheFileName(long docId, String ext, long nowMs) {
        long safeId = docId == Long.MIN_VALUE ? 0L : Math.abs(docId);
        long safeNow = Math.max(0L, nowMs);
        String safeExt = "webm".equalsIgnoreCase(ext) ? "webm" : "webp";
        return CACHE_FILE_PREFIX + safeId + "_" + safeNow + "." + safeExt;
    }

    /**
     * Prunes stale sanitized sticker files created by this feature from {@code cacheDir},
     * never touching unrelated Telegram cache entries.
     */
    public static int pruneStaleCacheFiles(File cacheDir, long nowMs) {
        if (cacheDir == null || !cacheDir.isDirectory()) {
            return 0;
        }
        File[] matches = cacheDir.listFiles((dir, name) ->
                name != null && name.startsWith(CACHE_FILE_PREFIX)
                        && (name.endsWith(".webp") || name.endsWith(".webm")));
        if (matches == null || matches.length == 0) {
            return 0;
        }
        Arrays.sort(matches, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        int deleted = 0;
        for (int i = 0; i < matches.length; i++) {
            File f = matches[i];
            if (f == null || !f.isFile()) {
                continue;
            }
            long ageMs = nowMs - f.lastModified();
            boolean expired = nowMs > 0L && ageMs > CACHE_MAX_AGE_MS;
            boolean overflow = i >= CACHE_MAX_FILES;
            if ((expired || overflow) && f.delete()) {
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * Copies {@code src} into {@code dst} using a bounded buffer and cleans up partial outputs on error.
     */
    public static boolean copyFileClean(File src, File dst) {
        if (src == null || dst == null || !src.isFile() || src.length() <= 0L) {
            return false;
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[COPY_BUFFER_BYTES];
            long total = 0L;
            int read;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
                total += read;
            }
            out.flush();
            return total > 0L;
        } catch (IOException e) {
            try {
                if (dst.exists()) {
                    dst.delete();
                }
            } catch (Throwable ignored) {}
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {}
            }
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {}
            }
        }
    }
}
