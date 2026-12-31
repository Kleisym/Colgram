package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * Pure-JVM regression suite for CG84 New Year Full-Stack Release:
 *  - Free Premium animated VP9 .webm sticker policy & adaptive pass ladder
 *  - ColgramTelegramWsBridge effective 1-RTT live estimate & network reset
 *  - ColgramLocalReadStore.removeLocalMentionReadIds (no double-subtraction!)
 *  - MasqueH2Carrier effectivePingTimeoutMs + initialRttHintMs (no 3.5s kill / 125ms spin)
 *  - MasqueH2Engine effectiveBulkIdleCloseMs + bypass redial guard + warmBulkCarrierIfForeground
 *  - ColgramAiEngine idle-unload re-arm in runRequest finally
 *  - ColgramKolitiVoice loopback/LAN bypass + TTS watchdog + seq filename
 *  - ColgramAiVisionProcessor nested ODT skipDepth + UTF-16 BOM text extraction
 *  - ColgramDohResolver onNetworkChanged RTT reset & stale AAAA flush
 *  - ColgramPowerGuard TTL fallback + ColgramStorageIndex atomic rename-before-delete
 */
public final class ColgramCg84NewYearFullStackTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg84NewYearFullStackTest FAILED: " + msg);
        }
        passed++;
    }

    private static void testFreePremiumAnimatedWebmPolicy() {
        check(ColgramFreePremiumStickers.MAX_WEBM_BYTES == 255L * 1024L, "MAX_WEBM_BYTES must be 255KB");
        check("video/webm".equals(ColgramFreePremiumStickers.targetUploadMimeType(ColgramFreePremiumStickers.FORMAT_TGS)),
                "TGS must target video/webm");
        check("sticker.webm".equals(ColgramFreePremiumStickers.targetUploadFileName(ColgramFreePremiumStickers.FORMAT_TGS)),
                "TGS target filename sticker.webm");
        check("webm".equals(ColgramFreePremiumStickers.targetUploadExtension(ColgramFreePremiumStickers.FORMAT_TGS)),
                "TGS target ext webm");
        check(ColgramFreePremiumStickers.canReuseWebmBytesDirectly(512, 256, 2.0d, 100_000L), "valid webm reusable");
        check(!ColgramFreePremiumStickers.canReuseWebmBytesDirectly(512, 256, 3.1d, 100_000L), ">3.0s rejected");
        check(!ColgramFreePremiumStickers.canReuseWebmBytesDirectly(512, 256, 2.0d, 255L * 1024L + 1L), ">255KB rejected");
        check(!ColgramFreePremiumStickers.canReuseWebmBytesDirectly(256, 256, 2.0d, 100_000L), "non-512 rejected");
        int[] p0 = ColgramFreePremiumStickers.selectWebmEncodePass(0, 60);
        int[] p1 = ColgramFreePremiumStickers.selectWebmEncodePass(1, 60);
        int[] p2 = ColgramFreePremiumStickers.selectWebmEncodePass(2, 60);
        int[] p3 = ColgramFreePremiumStickers.selectWebmEncodePass(3, 60);
        check(p0[0] == 30 && p1[0] == 24 && p2[0] == 20 && p3[0] == 15, "fps ladder 30->24->20->15");
        check(p0[1] > p1[1] && p1[1] > p2[1] && p2[1] > p3[1], "bitrate strictly decreasing");
        check("colgram_free_sticker_v3_777.webm".equals(ColgramFreePremiumStickers.buildDeterministicCacheFileName(-777L, "webm")),
                "deterministic v3 cache filename");
        check("colgram_free_sticker_v4_777.webm".equals(ColgramFreePremiumStickers.buildDeterministicCacheFileNameV4(-777L, "webm")),
                "deterministic v4 cache filename");
        check(ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(ColgramFreePremiumStickers.FORMAT_TGS, "video/webm"),
                "animated TGS caches video/webm");
        check(!ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(ColgramFreePremiumStickers.FORMAT_TGS, "image/webp"),
                "animated TGS must never cache static webp");
        check(ColgramFreePremiumStickers.computeAdaptiveNextBitrate(360_000L, 420_000L, 255L * 1024L, 1) <= 250_000L,
                "adaptive bitrate steps down on overshoot");
        try {
            File goodWebm = Files.createTempFile("cg84_good_", ".webm").toFile();
            File badWebm = Files.createTempFile("cg84_bad_", ".webm").toFile();
            try {
                byte[] okBytes = new byte[64];
                okBytes[0] = (byte) 0x1A; okBytes[1] = (byte) 0x45; okBytes[2] = (byte) 0xDF; okBytes[3] = (byte) 0xA3;
                try (FileOutputStream fos = new FileOutputStream(goodWebm)) { fos.write(okBytes); }
                try (FileOutputStream fos = new FileOutputStream(badWebm)) { fos.write("NOT_WEBM_DATA_AT_ALL".getBytes(StandardCharsets.UTF_8)); }
                check(ColgramFreePremiumStickers.hasValidWebmHeader(goodWebm), "valid EBML webm accepted");
                check(!ColgramFreePremiumStickers.hasValidWebmHeader(badWebm), "corrupt non-EBML webm rejected");
            } finally {
                goodWebm.delete();
                badWebm.delete();
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void testWsBridgeEffectiveLiveRttAndReset() {
        long now = 1_000_000L;
        ColgramTelegramWsBridge.resetRttTelemetry();
        check(ColgramTelegramWsBridge.getEffectiveLiveRttAtMs(now, false) == 0L, "fresh effectiveLiveRtt == 0");

        // Fresh 900ms TLS+WS handshake scales to ~300ms 1-RTT estimate
        ColgramTelegramWsBridge.recordHandshakeRttForTest(900, now);
        long eff = ColgramTelegramWsBridge.getEffectiveLiveRttAtMs(now, false);
        check(eff == 300L, "900ms handshake scales to 300ms 1-RTT, got " + eff);
        check(ColgramTelegramWsBridge.getEffectiveLiveRttAtMs(now, true) == 0L, "bypassed (V2/VPN) returns 0");

        // Stale >60s handshake expires to 0
        ColgramTelegramWsBridge.recordHandshakeRttForTest(900, now - 120_000L);
        check(ColgramTelegramWsBridge.getEffectiveLiveRttAtMs(now, false) == 0L, "stale >60s handshake must return 0");

        // onNetworkChanged clears telemetry immediately
        ColgramTelegramWsBridge.recordHandshakeRttForTest(900, now);
        ColgramTelegramWsBridge.onNetworkChanged();
        check(ColgramTelegramWsBridge.getEffectiveLiveRttAtMs(now, false) == 0L, "onNetworkChanged clears live RTT");
        check(ColgramTelegramWsBridge.getLastHandshakeRttMs() == -1, "onNetworkChanged resets lastHandshakeRttMs");
    }

    private static void testLocalReadStoreRemoveMentionReadIds() {
        ColgramLocalReadStore.resetForTests();
        long did = -100123456L;
        ColgramLocalReadStore.recordLocalMentionRead(null, 0, did, 101);
        ColgramLocalReadStore.recordLocalMentionRead(null, 0, did, 102);
        int clampedBefore = ColgramLocalReadStore.clampServerUnreadMentionsCount(null, 0, did, 2, 102, -1, true);
        check(clampedBefore == 0, "before server clear, 2 local reads clamp 2 -> 0, got " + clampedBefore);

        // Server cleared spam IDs 101 and 102 -> prune them from local read store!
        int removed = ColgramLocalReadStore.removeLocalMentionReadIds(null, 0, did, Arrays.asList(101, 102));
        check(removed == 2, "must remove 2 server-cleared mention IDs, got " + removed);

        // Now a genuine human @ arrives (server reports unread_mentions_count=1)
        int clampedAfter = ColgramLocalReadStore.clampServerUnreadMentionsCount(null, 0, did, 1, 103, -1, true);
        check(clampedAfter == 1, "genuine human @ must NOT be double-subtracted, got " + clampedAfter);
        ColgramLocalReadStore.resetForTests();
    }

    private static void testMasqueCarrierAndEngineContracts() throws Exception {
        String cSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Carrier.java"),
                StandardCharsets.UTF_8);
        check(cSrc.contains("public void setInitialRttHintMs(long rttMs)"), "MasqueH2Carrier exposes setInitialRttHintMs");
        check(cSrc.contains("private long effectivePingTimeoutMs(boolean zeroRx, long txB)"),
                "MasqueH2Carrier shares effectivePingTimeoutMs");
        check(cSrc.contains("long effPingTimeout = effectivePingTimeoutMs(zeroRx, txB);"),
                "nextWatchdogDelayMs uses effectivePingTimeoutMs (no 125ms spin)");

        Method effIdle = MasqueH2Engine.class.getDeclaredMethod("effectiveBulkIdleCloseMs", boolean.class, boolean.class);
        effIdle.setAccessible(true);
        check(((Long) effIdle.invoke(null, true, false)) == 30_000L, "bg cell idle close stays 30s");
        check(((Long) effIdle.invoke(null, false, false)) == 60_000L, "bg wifi idle close stays 60s");
        check(((Long) effIdle.invoke(null, true, true)) == 90_000L, "fg screen-on cell idle close 90s");
        check(((Long) effIdle.invoke(null, false, true)) == 180_000L, "fg screen-on wifi idle close 180s");

        String eSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java"),
                StandardCharsets.UTF_8);
        check(eSrc.contains("public static void warmBulkCarrierIfForeground()"), "warmBulkCarrierIfForeground present");
        check(eSrc.contains("now >= slot1BypassUntilMs && hasAnyBulkFlow()"), "bypass redial guard present");
        check(eSrc.contains("!hasBulkFlowOnCarrier(c1)"), "stall check requires active flow on slot1");
    }

    private static void testAiVisionUtf16AndNestedOdt() throws Exception {
        String odtXml = "<office:document-content>"
                + "<office:automatic-styles>"
                + "<style:style style:name=\"P1\"><style:text-properties/></style:style>"
                + "LEAKED_STYLE_TEXT"
                + "</office:automatic-styles>"
                + "<office:body><office:text><text:p>Привет Мир</text:p></office:text></office:body>"
                + "</office:document-content>";
        String extracted = ColgramAiVisionProcessor.extractPlainTextFromOfficeXml(odtXml, 4096);
        check(extracted.contains("Привет Мир"), "ODT body text extracted");
        check(!extracted.contains("LEAKED_STYLE_TEXT"), "nested ODT style XML must not leak");

        File tmp = Files.createTempFile("cg84_utf16_", ".txt").toFile();
        try {
            byte[] bom = new byte[]{(byte) 0xFF, (byte) 0xFE};
            byte[] body = "Hello UTF-16!".getBytes(StandardCharsets.UTF_16LE);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bom);
                fos.write(body);
            }
            String txt = ColgramAiVisionProcessor.extractTextFromFile(tmp, 1024);
            check("Hello UTF-16!".equals(txt), "UTF-16LE BOM text must decode cleanly, got: " + txt);
        } finally {
            tmp.delete();
        }
    }

    private static void testAiEngineVoiceDohPowerStorageContracts() throws Exception {
        String aiSrc = Files.readString(Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramAiEngine.java"), StandardCharsets.UTF_8);
        check(aiSrc.contains("else if (modelLoaded && requestSeq.get() == myReqId) {\n                        scheduleIdleUnload(safeCtx);")
                || aiSrc.contains("else if (modelLoaded && requestSeq.get() == myReqId) {\r\n                        scheduleIdleUnload(safeCtx);"),
                "ColgramAiEngine re-arms scheduleIdleUnload in finally");

        Method loopM = ColgramKolitiVoice.class.getDeclaredMethod("isLoopbackOrLanHost", String.class);
        loopM.setAccessible(true);
        check((Boolean) loopM.invoke(null, "127.0.0.1"), "127.0.0.1 loopback");
        check((Boolean) loopM.invoke(null, "localhost"), "localhost loopback");
        check((Boolean) loopM.invoke(null, "192.168.1.42"), "192.168.x LAN");
        check((Boolean) loopM.invoke(null, "10.0.0.5"), "10.x LAN");
        check(!(Boolean) loopM.invoke(null, "api.elevenlabs.io"), "public host must NOT bypass proxy");

        ColgramDohResolver.setLastObservedRttMsForTest(850L);
        check(ColgramDohResolver.isObservedHighRtt(), "850ms RTT flags high");
        ColgramDohResolver.onNetworkChanged();
        check(!ColgramDohResolver.isObservedHighRtt(), "onNetworkChanged resets lastObservedRttMs");

        String siSrc = Files.readString(Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramStorageIndex.java"), StandardCharsets.UTF_8);
        check(siSrc.contains("if (!tmp.renameTo(file)) {"), "ColgramStorageIndex attempts atomic renameTo BEFORE delete");

        String pgSrc = Files.readString(Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramPowerGuard.java"), StandardCharsets.UTF_8);
        check(pgSrc.contains("SCREEN_INTERACTIVE_CACHE_MS") && pgSrc.contains("isPowerReceiverFallbackNeeded()"),
                "ColgramPowerGuard enforces TTL fallback when receiver inactive");
    }

    public static void main(String[] args) throws Exception {
        testFreePremiumAnimatedWebmPolicy();
        testWsBridgeEffectiveLiveRttAndReset();
        testLocalReadStoreRemoveMentionReadIds();
        testMasqueCarrierAndEngineContracts();
        testAiVisionUtf16AndNestedOdt();
        testAiEngineVoiceDohPowerStorageContracts();
        System.out.println("ColgramCg84NewYearFullStackTest PASS (" + passed + " checks)");
    }
}
