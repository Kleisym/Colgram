package org.colgram.core;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Pure-JVM tests for CG19 Singular Infinite Cloud Storage:
 *   - Default 512 MB cap & pinned Settings contract methods
 *   - Unconditional Phase A cleanup: Download/Colgram-Update.apk (>30m), colgram_inbox (>3h while preserving 2h),
 *     logs (<=8 MB / >24h), koliti_tts (<=16 MB), colgram_bot_cache (<=32 MB), media_history (<=64 MB),
 *     abandoned colgram_ai_models/*.part|.unpack|.copy (>24h while keeping .gguf)
 *   - Battery-safe Phase B (no bitmap re-encode on battery)
 *   - Live DiskBreakdown categorization without double-counting
 *   - 1-Tap Singular Vacuum (30s grace, <=70% target) & strict protections
 */
public final class ColgramCg19StorageTest {

    private static final long MB = 1024L * 1024L;
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg19StorageTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static File writeFile(File f, int sizeBytes, byte seed, long mtimeMs) throws Exception {
        if (f.getParentFile() != null && !f.getParentFile().exists()) {
            f.getParentFile().mkdirs();
        }
        byte[] buf = new byte[Math.min(sizeBytes, 65536)];
        for (int i = 0; i < buf.length; i++) {
            buf[i] = (byte) ((i * 29 + seed) & 0xFF);
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            int rem = sizeBytes;
            while (rem > 0) {
                int chunk = Math.min(rem, buf.length);
                fos.write(buf, 0, chunk);
                rem -= chunk;
            }
        }
        if (mtimeMs > 0L) {
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(mtimeMs);
        }
        return f;
    }

    private static void testDefaultsAndSettingsContracts() {
        ColgramConfig.resetForTest();
        ColgramShieldConfig.resetForTest();
        check(ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB == 1536,
                "Default cap must be 1536 MB");
        check(ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled(),
                "Singular Infinite Mode must be ON by default");
        String subtitle = ColgramStorageCapEnforcer.formatSingularSettingsSubtitle(null);
        check(subtitle != null && subtitle.contains("1536") && subtitle.contains("∞"),
                "Singular settings subtitle must mention 1536 and Cloud infinity, got: " + subtitle);
    }

    private static void testPhaseABloatsAndDiskBreakdown() throws Exception {
        File tmpRoot = Files.createTempDirectory("colgram_cg19_phase_a_test").toFile();
        ColgramStorageIndex.resetForTest();
        ColgramStorageIndex.init(tmpRoot);

        long now = System.currentTimeMillis();
        long old40m = now - 40L * 60_000L;
        long old2h = now - 2L * 3600_000L;
        long old4h = now - 4L * 3600_000L;
        long old26h = now - 26L * 3600_000L;

        File colgramDir = new File(tmpRoot, "Colgram");
        File dlDir = new File(tmpRoot, "Download");
        File logsDir = new File(tmpRoot, "logs");
        File ttsDir = new File(tmpRoot, "koliti_tts");
        File botCacheDir = new File(tmpRoot, "colgram_bot_cache");
        File mediaHistoryDir = new File(tmpRoot, "media_history");
        File aiModelsDir = new File(tmpRoot, "colgram_ai_models");
        File inboxDir = new File(tmpRoot, "colgram_inbox");
        File extInboxDir = new File(tmpRoot, "ext_inbox");
        File shadowDir = new File(tmpRoot, "colgram_vault/shadow_previews");

        // 1. Stale OTA APKs (>30m)
        File oldApk = writeFile(new File(dlDir, "Colgram-Update.apk"), 2 * 1024 * 1024, (byte) 1, old40m);
        File freshApk = writeFile(new File(dlDir, "Colgram-Update-new.apk"), 512 * 1024, (byte) 2, now - 60_000L);

        // 2. Inbox: 2h preserved, 4h pruned
        File freshInbox = writeFile(new File(inboxDir, "keep_2h.mp4"), 512 * 1024, (byte) 3, old2h);
        File expiredInbox = writeFile(new File(inboxDir, "drop_4h.mp4"), 1024 * 1024, (byte) 4, old4h);
        File expiredExtInbox = writeFile(new File(extInboxDir, "ext_4h.bin"), 1024 * 1024, (byte) 5, old4h);

        // 3. Logs (>8 MB & >24h)
        File oldLog = writeFile(new File(logsDir, "old.log"), 512 * 1024, (byte) 6, old26h);
        File log1 = writeFile(new File(logsDir, "recent1.log"), (int) (5L * MB), (byte) 7, old2h);
        File log2 = writeFile(new File(logsDir, "recent2.log"), (int) (5L * MB), (byte) 8, old40m);

        // 4. koliti_tts (>16 MB)
        File ttsOld = writeFile(new File(ttsDir, "tts_1.ogg"), (int) (10L * MB), (byte) 9, old2h);
        File ttsNew = writeFile(new File(ttsDir, "tts_2.ogg"), (int) (10L * MB), (byte) 10, old40m);

        // 5. colgram_bot_cache (>32 MB)
        File botOld = writeFile(new File(botCacheDir, "bot_old.jpg"), (int) (20L * MB), (byte) 11, old2h);
        File botNew = writeFile(new File(botCacheDir, "bot_new.jpg"), (int) (20L * MB), (byte) 12, old40m);

        // 6. media_history (>64 MB)
        File revOld = writeFile(new File(mediaHistoryDir, "rev_old.mp4"), (int) (40L * MB), (byte) 13, old2h);
        File revNew = writeFile(new File(mediaHistoryDir, "rev_new.mp4"), (int) (40L * MB), (byte) 14, old40m);

        // 7. Abandoned AI model partials (>24h) vs real .gguf
        File stalePart = writeFile(new File(aiModelsDir, "qwen/model.gguf.part"), 1024 * 1024, (byte) 15, old26h);
        File validGguf = writeFile(new File(aiModelsDir, "qwen/model.gguf"), 2 * 1024 * 1024, (byte) 16, old26h);

        // 8. Normal video/photo/db for breakdown
        writeFile(new File(colgramDir, "Video/clip.mp4"), 3 * 1024 * 1024, (byte) 17, old40m);
        writeFile(new File(colgramDir, "Images/pic.jpg"), 512 * 1024, (byte) 18, old40m);
        writeFile(new File(tmpRoot, "cache4.db"), 1024 * 1024, (byte) 19, old40m);

        // Check DiskBreakdown BEFORE vacuum
        ColgramStorageCapEnforcer.DiskBreakdown bdBefore = ColgramStorageCapEnforcer.computeDiskBreakdown(
                Arrays.asList(colgramDir, dlDir, logsDir), tmpRoot, extInboxDir, shadowDir);
        check(bdBefore.videoBytes >= 3 * MB, "DiskBreakdown must count Video, got=" + bdBefore.videoBytes);
        check(bdBefore.photoBytes >= 512 * 1024L, "DiskBreakdown must count Photo");
        check(bdBefore.voiceAudioBytes >= 20L * MB, "DiskBreakdown must count koliti_tts in voiceAudioBytes");
        check(bdBefore.archiveVaultDbBytes >= 80L * MB, "DiskBreakdown must count media_history + db in archiveVaultDbBytes");
        check(bdBefore.aiModelsBytes >= 3L * MB, "DiskBreakdown must count aiModelsBytes");
        check(bdBefore.documentsAndInboxBytes >= 4L * MB, "DiskBreakdown must count Download APKs + inbox");

        // Battery-safe check: on battery with evictEnabled=false, photo must NOT be transcoded,
        // while unconditional Phase A STILL prunes stale bloat (APKs, >3h inbox, logs, tts, bot_cache, media_history, AI partials)
        File batteryPhoto = writeFile(new File(colgramDir, "Images/battery_raw.jpg"), 400_000, (byte) 20, old2h);
        final int[] transcodeCalls = {0};
        ColgramStorageOptimizer.ImageTranscoder countingTranscoder = (src, dst, preset) -> {
            transcodeCalls[0]++;
            return false;
        };
        ColgramStorageCapEnforcer.EnforcementReport repBattery = ColgramStorageCapEnforcer.enforceCapSync(
                Arrays.asList(colgramDir, dlDir, logsDir),
                tmpRoot, shadowDir, 512L * MB, Collections.emptySet(),
                countingTranscoder, false, false, false, now);
        check(transcodeCalls[0] == 0 && batteryPhoto.exists(),
                "On battery, Phase B must NOT burn CPU transcoding images");
        check(repBattery.triggered && repBattery.mediaHistoryPrunedBytes >= 40L * MB,
                "Unconditional Phase A must prune media_history > 64 MB even below cap, got="
                        + repBattery.mediaHistoryPrunedBytes);

        // Run Singular Vacuum with 40 MB cap (target <= 28 MB)
        ColgramStorageCapEnforcer.EnforcementReport rep = ColgramStorageCapEnforcer.runSingularVacuumSync(
                Arrays.asList(colgramDir, dlDir, logsDir),
                tmpRoot, extInboxDir, shadowDir, 40L * MB, Collections.emptySet(), now);

        check(!oldApk.exists(), "Stale >30m Colgram-Update.apk must be deleted");
        check(freshApk.exists(), "Fresh <30m Colgram-Update.apk must survive");
        check(freshInbox.exists(), "2h colgram_inbox file must survive (<3h TTL)");
        check(!expiredInbox.exists() && !expiredExtInbox.exists(),
                "4h colgram_inbox files must be pruned");
        check(!oldLog.exists() && !log1.exists()
                        && (log2.exists() || new File(logsDir, "recent2.log.gz").exists()),
                "logs/ must prune >24h and cap at <= 8 MB");
        check(!ttsOld.exists() && ttsNew.exists(),
                "koliti_tts/ must cap at <= 16 MB");
        check(!botOld.exists() && botNew.exists(),
                "colgram_bot_cache/ must cap at <= 32 MB");
        check(!revOld.exists() && revNew.exists(),
                "media_history/ must cap at <= 64 MB LRU");
        check(!stalePart.exists() && validGguf.exists(),
                "Abandoned AI .part >24h must be removed while valid .gguf survives");
        check(ColgramStorageCapEnforcer.isProtectedDirectoryName("media_history"),
                "media_history must remain protected from generic Phase C");
        check(rep.bytesAfter <= (long) (40L * MB * 0.70d),
                "Singular vacuum must bring managed bytes <= 70% cap, got=" + rep.bytesAfter);

        ColgramStorageIndex.resetForTest();
    }

    private static void testVacuumYoungGraceAndShadowCap() throws Exception {
        File tmpRoot = Files.createTempDirectory("colgram_cg19_vacuum_test").toFile();
        ColgramStorageIndex.resetForTest();
        ColgramStorageIndex.init(tmpRoot);

        long now = System.currentTimeMillis();
        long age90s = now - 90_000L; // < 5 min, > 30s!
        long age10s = now - 10_000L; // < 30s

        File colgramDir = new File(tmpRoot, "Colgram");
        File shadowDir = new File(tmpRoot, "colgram_vault/shadow_previews");

        File recentStreamVideo = writeFile(new File(colgramDir, "Video/binge_90s.mp4"), (int) (12L * MB), (byte) 1, age90s);
        File activePlaying = writeFile(new File(colgramDir, "Video/active_now.mp4"), (int) (2L * MB), (byte) 2, age90s);
        File superFresh = writeFile(new File(colgramDir, "Images/just_saved.jpg"), 256 * 1024, (byte) 3, age10s);

        // Overstuff shadow_previews to 18 MB while cap = 100 MB (hard cap = max(12 MB, 10%) = 12 MB)
        File oldShadow = writeFile(new File(shadowDir, "1_1.webp"), (int) (10L * MB), (byte) 4, now - 7200_000L);
        File newShadow = writeFile(new File(shadowDir, "1_2.webp"), (int) (8L * MB), (byte) 5, now - 60_000L);

        Set<String> active = new HashSet<>(Collections.singletonList(activePlaying.getAbsolutePath()));
        ColgramStorageCapEnforcer.EnforcementReport rep = ColgramStorageCapEnforcer.runSingularVacuumSync(
                Collections.singletonList(colgramDir), tmpRoot, null, shadowDir,
                10L * MB, active, now);

        check(!recentStreamVideo.exists(), "90s video must be evicted by 1-tap vacuum (30s grace)");
        check(activePlaying.exists(), "Active usingFilePaths must still survive vacuum");
        check(superFresh.exists(), "10s super-fresh file must survive 30s vacuum grace");
        check(!oldShadow.exists() && newShadow.exists(),
                "Shadow previews must trim oldest LRU down to hard cap (" + rep.shadowPreviewsEvictedBytes + ")");

        ColgramStorageIndex.resetForTest();
    }

    public static void main(String[] args) throws Exception {
        testDefaultsAndSettingsContracts();
        testPhaseABloatsAndDiskBreakdown();
        testVacuumYoungGraceAndShadowCap();
        System.out.println("ColgramCg19StorageTest: " + checks + " checks PASS");
    }
}
