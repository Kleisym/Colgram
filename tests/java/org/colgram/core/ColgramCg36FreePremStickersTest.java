package org.colgram.core;

import android.content.SharedPreferences;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM verification suite for CG36 Polish B: Free Telegram Premium Stickers.
 * Covers toggle persistence (default true), account/feature/format policy gates,
 * dimension & duration sanitization, TGS multi-frame selection, safe cache naming,
 * atomic file copy, and bounded cache pruning.
 */
public final class ColgramCg36FreePremStickersTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg36FreePremStickersTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg36FreePremStickersTest FAILED: " + msg
                    + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) { Object v = data.get(key); return v instanceof String ? (String) v : defValue; }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String key, Set<String> defValues) { Object v = data.get(key); return v instanceof Set ? (Set<String>) v : defValues; }
        @Override public int getInt(String key, int defValue) { Object v = data.get(key); return v instanceof Integer ? (Integer) v : defValue; }
        @Override public long getLong(String key, long defValue) { Object v = data.get(key); return v instanceof Long ? (Long) v : defValue; }
        @Override public float getFloat(String key, float defValue) { Object v = data.get(key); return v instanceof Float ? (Float) v : defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { Object v = data.get(key); return v instanceof Boolean ? (Boolean) v : defValue; }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private final Set<String> removals = new HashSet<>();
                private boolean clearAll = false;
                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); return this; }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                @Override public Editor remove(String k) { removals.add(k); return this; }
                @Override public Editor clear() { clearAll = true; return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (clearAll) data.clear();
                    for (String k : removals) data.remove(k);
                    data.putAll(staged);
                }
            };
        }
    }

    private static void testToggleDefaultsAndPersistence() {
        ColgramFreePremiumStickers.resetForTests();
        check(ColgramFreePremiumStickers.isEnabled(), "default toggle must be true");
        check(ColgramFreePremiumStickers.isEnabled(null), "isEnabled(null) must safely return true");

        InMemoryPrefs sp = new InMemoryPrefs();
        ColgramFreePremiumStickers.initForTest(sp);
        check(ColgramFreePremiumStickers.isEnabled(null), "fresh prefs must default to true");

        ColgramFreePremiumStickers.setEnabled(null, false);
        check(!ColgramFreePremiumStickers.isEnabled(), "setEnabled(false) must update cache");
        check(!sp.getBoolean(ColgramFreePremiumStickers.KEY_ENABLED, true), "setEnabled(false) must persist");

        // Re-init from same SharedPreferences verifies persisted false survives reload
        ColgramFreePremiumStickers.resetForTests();
        ColgramFreePremiumStickers.initForTest(sp);
        check(!ColgramFreePremiumStickers.isEnabled(null), "persisted false must survive reload");

        ColgramFreePremiumStickers.setEnabled(null, true);
        check(ColgramFreePremiumStickers.isEnabled(null), "setEnabled(true) must re-enable");
        check(sp.getBoolean(ColgramFreePremiumStickers.KEY_ENABLED, false), "setEnabled(true) must persist");

        ColgramFreePremiumStickers.resetForTests();
    }

    private static void testPolicyGates() {
        // Non-Premium account + enabled + Premium sticker -> bypass & intercept
        check(ColgramFreePremiumStickers.shouldBypassPremiumLock(false, true, true),
                "free user with feature enabled must bypass Premium sticker lock");
        check(ColgramFreePremiumStickers.shouldInterceptSend(false, true, true, false),
                "free user with feature enabled must intercept Premium sticker send");

        // Stock Premium account -> ALWAYS untouched (keeps full-screen premium overlay animations)
        check(!ColgramFreePremiumStickers.shouldBypassPremiumLock(true, true, true),
                "real Premium account must keep stock native Telegram behavior");
        check(!ColgramFreePremiumStickers.shouldInterceptSend(true, true, true, false),
                "real Premium account must NEVER intercept/convert sticker sends");

        // Feature disabled -> never bypass or intercept
        check(!ColgramFreePremiumStickers.shouldBypassPremiumLock(false, false, true),
                "disabled toggle must not bypass lock");
        check(!ColgramFreePremiumStickers.shouldInterceptSend(false, false, true, false),
                "disabled toggle must not intercept send");

        // Regular non-premium sticker -> untouched
        check(!ColgramFreePremiumStickers.shouldBypassPremiumLock(false, true, false),
                "non-premium sticker must not trigger bypass");
        check(!ColgramFreePremiumStickers.shouldInterceptSend(false, true, false, false),
                "non-premium sticker must not be intercepted");

        // GIF document -> never intercepted as sticker
        check(!ColgramFreePremiumStickers.shouldInterceptSend(false, true, true, true),
                "GIF documents must never be intercepted by free sticker pipeline");
    }

    private static void testFormatClassificationAndTargets() {
        checkEq(ColgramFreePremiumStickers.FORMAT_WEBP,
                ColgramFreePremiumStickers.classifyStickerFormat("image/webp", null), "mime image/webp");
        checkEq(ColgramFreePremiumStickers.FORMAT_WEBP,
                ColgramFreePremiumStickers.classifyStickerFormat(" IMAGE/WEBP ", null), "mime uppercase image/webp");
        checkEq(ColgramFreePremiumStickers.FORMAT_WEBM,
                ColgramFreePremiumStickers.classifyStickerFormat("video/webm", null), "mime video/webm");
        checkEq(ColgramFreePremiumStickers.FORMAT_TGS,
                ColgramFreePremiumStickers.classifyStickerFormat("application/x-tgsticker", null), "mime tgs");
        checkEq(ColgramFreePremiumStickers.FORMAT_TGS,
                ColgramFreePremiumStickers.classifyStickerFormat("application/x-tgsdice", null), "mime tgsdice");

        // Extension fallbacks
        checkEq(ColgramFreePremiumStickers.FORMAT_WEBP,
                ColgramFreePremiumStickers.classifyStickerFormat(null, "/cache/12345.webp"), "ext .webp");
        checkEq(ColgramFreePremiumStickers.FORMAT_WEBM,
                ColgramFreePremiumStickers.classifyStickerFormat("", "/cache/12345.WEBM"), "ext .webm");
        checkEq(ColgramFreePremiumStickers.FORMAT_TGS,
                ColgramFreePremiumStickers.classifyStickerFormat(null, "/cache/12345.tgs"), "ext .tgs");
        checkEq(ColgramFreePremiumStickers.FORMAT_UNKNOWN,
                ColgramFreePremiumStickers.classifyStickerFormat("application/octet-stream", "/cache/raw.bin"), "unknown");

        // Upload targets (TGS -> real animated VP9 .webm!)
        checkEq("image/webp", ColgramFreePremiumStickers.targetUploadMimeType(ColgramFreePremiumStickers.FORMAT_WEBP), "webp target mime");
        checkEq("video/webm", ColgramFreePremiumStickers.targetUploadMimeType(ColgramFreePremiumStickers.FORMAT_TGS), "tgs -> webm mime");
        checkEq("video/webm", ColgramFreePremiumStickers.targetUploadMimeType(ColgramFreePremiumStickers.FORMAT_WEBM), "webm target mime");
        checkEq("sticker.webm", ColgramFreePremiumStickers.targetUploadFileName(ColgramFreePremiumStickers.FORMAT_TGS), "tgs target filename");
        checkEq("sticker.webm", ColgramFreePremiumStickers.targetUploadFileName(ColgramFreePremiumStickers.FORMAT_WEBM), "webm target filename");
        checkEq("webm", ColgramFreePremiumStickers.targetUploadExtension(ColgramFreePremiumStickers.FORMAT_TGS), "tgs target ext");
        checkEq("webm", ColgramFreePremiumStickers.targetUploadExtension(ColgramFreePremiumStickers.FORMAT_WEBM), "webm target ext");
        checkEq(255L * 1024L, ColgramFreePremiumStickers.MAX_WEBM_BYTES, "strict 255 KB WEBM sticker cap");
        check(ColgramFreePremiumStickers.canReuseWebmBytesDirectly(512, 320, 2.5d, 200_000L), "valid WEBM sticker reusable");
        check(!ColgramFreePremiumStickers.canReuseWebmBytesDirectly(512, 512, 3.5d, 100_000L), ">3.0s WEBM must re-encode");
        check(!ColgramFreePremiumStickers.canReuseWebmBytesDirectly(512, 512, 2.0d, 255L * 1024L + 1L), ">255KB WEBM must re-encode");
        check(!ColgramFreePremiumStickers.canReuseWebmBytesDirectly(400, 400, 2.0d, 100_000L), "neither side 512 WEBM must re-encode");
        int[] p0 = ColgramFreePremiumStickers.selectWebmEncodePass(0, 60);
        int[] p3 = ColgramFreePremiumStickers.selectWebmEncodePass(3, 60);
        checkEq(30, p0[0], "pass 0 caps fps to 30");
        checkEq(360_000, p0[1], "pass 0 starts at crisp 360kbps");
        check(p3[0] < p0[0] && p3[1] < p0[1], "pass 3 reduces fps & bitrate under budget");
        int[] p4 = ColgramFreePremiumStickers.selectWebmEncodePass(4, 60);
        checkEq(12, p4[0], "pass 4 steps down to 12fps");
        long nextBr = ColgramFreePremiumStickers.computeAdaptiveNextBitrate(360_000L, 380_000L, 255L * 1024L, 1);
        check(nextBr >= 65_000L && nextBr <= 250_000L, "adaptive bitrate scales cleanly, got " + nextBr);
        check(ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(ColgramFreePremiumStickers.FORMAT_TGS, "video/webm"), "TGS caches video/webm");
        check(!ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(ColgramFreePremiumStickers.FORMAT_TGS, "image/webp"), "TGS NEVER caches static webp fallback");
        check(!ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(ColgramFreePremiumStickers.FORMAT_WEBM, "image/webp"), "WEBM NEVER caches static webp fallback");
        check(ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(ColgramFreePremiumStickers.FORMAT_WEBP, "image/webp"), "WEBP caches image/webp");
        checkEq("colgram_free_sticker_v3_42.webm", ColgramFreePremiumStickers.buildDeterministicCacheFileName(-42L, "webm"), "deterministic v3 cache name");
        checkEq("colgram_free_sticker_v4_42.webm", ColgramFreePremiumStickers.buildDeterministicCacheFileNameV4(-42L, "webm"), "deterministic v4 cache name");
        String stg = ColgramFreePremiumStickers.buildUploadStagingFileName(-42L, 12345L, "webm");
        checkEq("colgram_free_sticker_up_42_12345.webm", stg, "unique upload staging filename");
    }

    private static void testDimensionsDurationAltAndFrames() {
        int[] sq = ColgramFreePremiumStickers.computeStickerDimensions(512, 512);
        checkEq(512, sq[0], "square w");
        checkEq(512, sq[1], "square h");

        int[] land = ColgramFreePremiumStickers.computeStickerDimensions(1024, 512);
        checkEq(512, land[0], "landscape w clamped to 512");
        checkEq(256, land[1], "landscape h preserves aspect");

        int[] port = ColgramFreePremiumStickers.computeStickerDimensions(200, 400);
        checkEq(256, port[0], "portrait w scaled proportionally");
        checkEq(512, port[1], "portrait h scaled to 512");

        int[] bad = ColgramFreePremiumStickers.computeStickerDimensions(0, -10);
        checkEq(512, bad[0], "invalid dims default w=512");
        checkEq(512, bad[1], "invalid dims default h=512");

        check(ColgramFreePremiumStickers.canReuseWebpBytesDirectly(512, 512, 100_000L), "valid 512x512 webp reusable");
        check(!ColgramFreePremiumStickers.canReuseWebpBytesDirectly(513, 512, 100_000L), "oversized webp must re-encode");
        check(!ColgramFreePremiumStickers.canReuseWebpBytesDirectly(512, 512, 512L * 1024L + 1L), ">512KB webp must re-encode");
        check(!ColgramFreePremiumStickers.canReuseWebpBytesDirectly(512, 512, 0L), "0-byte webp not reusable");

        checkEq(2.0d, ColgramFreePremiumStickers.clampVideoDuration(Double.NaN), "NaN duration -> default 2.0");
        checkEq(2.0d, ColgramFreePremiumStickers.clampVideoDuration(-1.0d), "negative duration -> default 2.0");
        checkEq(0.1d, ColgramFreePremiumStickers.clampVideoDuration(0.01d), "tiny duration -> 0.1");
        checkEq(1.75d, ColgramFreePremiumStickers.clampVideoDuration(1.75d), "normal duration preserved");
        checkEq(3.0d, ColgramFreePremiumStickers.clampVideoDuration(9.5d), "long duration -> 3.0");

        checkEq(ColgramFreePremiumStickers.DEFAULT_STICKER_ALT, ColgramFreePremiumStickers.normalizeStickerAlt(null), "null alt");
        checkEq(ColgramFreePremiumStickers.DEFAULT_STICKER_ALT, ColgramFreePremiumStickers.normalizeStickerAlt("  \r\n\t "), "blank alt");
        checkEq("\uD83D\uDD25", ColgramFreePremiumStickers.normalizeStickerAlt(" \uD83D\uDD25\n"), "emoji alt preserved");
        check(ColgramFreePremiumStickers.normalizeStickerAlt("abcdefghijklmnopqrstuvwxyz012345").length() <= ColgramFreePremiumStickers.MAX_ALT_LENGTH,
                "alt length capped");

        int[] f0 = ColgramFreePremiumStickers.candidateFrameIndices(0);
        checkEq(1, f0.length, "frameCount=0 yields [0]");
        checkEq(0, f0[0], "frameCount=0 index 0");

        int[] f90 = ColgramFreePremiumStickers.candidateFrameIndices(90);
        check(f90.length >= 4, "frameCount=90 yields multiple probe frames");
        check(f90[0] > 0 && f90[0] < 90, "first candidate skips potential blank fade-in frame 0");
        checkEq(0, f90[f90.length - 1], "last candidate falls back to frame 0");
        Set<Integer> seen = new HashSet<>();
        for (int idx : f90) {
            check(idx >= 0 && idx < 90, "candidate frame in bounds");
            check(seen.add(idx), "candidate frames deduplicated");
        }
    }

    private static void testCacheNamingCopyAndPruning() throws Exception {
        String name1 = ColgramFreePremiumStickers.buildSanitizedCacheFileName(Long.MIN_VALUE, "webm", 1234567L);
        check(name1.startsWith(ColgramFreePremiumStickers.CACHE_FILE_PREFIX), "filename prefix");
        check(name1.endsWith(".webm"), "webm extension");
        check(!name1.contains("..") && !name1.contains("/") && !name1.contains("\\"), "no path traversal");

        String name2 = ColgramFreePremiumStickers.buildSanitizedCacheFileName(-42L, "../../evil.exe", 999L);
        check(name2.endsWith(".webp"), "unknown/malicious ext forced to .webp");
        check(!name2.contains(".."), "no traversal in fallback name");

        File tmpDir = Files.createTempDirectory("cg36_free_prem_stick_").toFile();
        try {
            File src = new File(tmpDir, "src_sticker.webp");
            byte[] payload = "RIFF0000WEBPpayload_test_bytes".getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(src)) {
                fos.write(payload);
            }
            File dst = new File(tmpDir, ColgramFreePremiumStickers.buildSanitizedCacheFileName(99L, "webp", 1000L));
            check(ColgramFreePremiumStickers.copyFileClean(src, dst), "copyFileClean succeeds");
            check(dst.isFile() && dst.length() == payload.length, "copied bytes match");

            // Create an unrelated file + 30 managed files (26 recent, 4 expired)
            File unrelated = new File(tmpDir, "telegram_unrelated_123.webp");
            try (FileOutputStream fos = new FileOutputStream(unrelated)) {
                fos.write(payload);
            }
            long now = System.currentTimeMillis();
            unrelated.setLastModified(now - 2L * 3600L * 1000L);

            int totalFiles = ColgramFreePremiumStickers.CACHE_MAX_FILES + 6;
            for (int i = 0; i < totalFiles; i++) {
                File f = new File(tmpDir, ColgramFreePremiumStickers.buildSanitizedCacheFileName(1000L + i, "webp", now + i));
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    fos.write(payload);
                }
                long mtime = (i < 4)
                        ? (now - ColgramFreePremiumStickers.CACHE_MAX_AGE_MS - 60_000L)
                        : (now - (totalFiles - i) * 1000L);
                f.setLastModified(mtime);
            }

            int pruned = ColgramFreePremiumStickers.pruneStaleCacheFiles(tmpDir, now);
            check(pruned >= 6, "pruneStaleCacheFiles must trim expired + >CACHE_MAX_FILES overflow (pruned=" + pruned + ")");
            check(unrelated.isFile(), "unrelated Telegram cache files must NEVER be deleted");

            File[] remaining = tmpDir.listFiles((d, n) -> n.startsWith(ColgramFreePremiumStickers.CACHE_FILE_PREFIX));
            check(remaining != null && remaining.length <= ColgramFreePremiumStickers.CACHE_MAX_FILES,
                    "remaining managed cache files must stay <= CACHE_MAX_FILES");
        } finally {
            File[] all = tmpDir.listFiles();
            if (all != null) {
                for (File f : all) {
                    f.delete();
                }
            }
            tmpDir.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        testToggleDefaultsAndPersistence();
        testPolicyGates();
        testFormatClassificationAndTargets();
        testDimensionsDurationAltAndFrames();
        testCacheNamingCopyAndPruning();
        System.out.println("ColgramCg36FreePremStickersTest PASS (" + passed + " checks)");
    }
}
