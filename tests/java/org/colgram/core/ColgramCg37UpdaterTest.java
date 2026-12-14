package org.colgram.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM verification suite for CG37 Track 1:
 *   1. Tag/build/flavor matching (Main vs Koliti, ci282 loops, /releases/latest redirect, upstream gradle.properties)
 *   2. Exact Russian progress formatting ("48.2 / 216.0 МБ · 22% · 11.4 МБ/с", speed + ETA)
 *   3. Multi-range chunk partitioning (contiguous, zero overlap, zero gaps)
 *   4. Real loopback 4-connection parallel HTTP Range download across 302 redirect + SHA-256 verification
 *   5. Real loopback mid-chunk disconnect + saved-offset resume + SHA-256 verification
 *   6. Real loopback graceful single-stream fallback when Accept-Ranges is absent
 */
public final class ColgramCg37UpdaterTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg37UpdaterTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void testTagBuildAndFlavorMatching() {
        // Exact CI build equality: NEVER false-loop on the same build!
        check(!ColgramUpdatePolicy.isNewerTag("v12.10.6-ci282", "12.10.6-colgram.ci282"),
                "Same CI build v12.10.6-ci282 vs 12.10.6-colgram.ci282 must not loop");
        check(ColgramUpdatePolicy.isSameReleaseTag("v12.10.6-ci282", "12.10.6-colgram.ci282"),
                "v12.10.6-ci282 and 12.10.6-colgram.ci282 must be recognized as same build");
        check(!ColgramUpdatePolicy.isNewerTag("v12.10.6-ci282", "v12.10.6-ci282"),
                "Identical tag must not be newer");
        check(ColgramUpdatePolicy.isNewerTag("v12.10.6-ci283", "12.10.6-colgram.ci282"),
                "Higher CI build ci283 must beat ci282");
        check(!ColgramUpdatePolicy.isNewerTag("v12.10.6-ci281", "12.10.6-colgram.ci282"),
                "Lower CI build ci281 must not beat ci282");
        check(ColgramUpdatePolicy.isNewerTag("v12.10.6-ci282", "12.10.6-colgram.local"),
                "CI release must beat local build");
        check(ColgramUpdatePolicy.isNewerTag("v12.10.6-ci282", "12.10.6"),
                "CI release must beat bare version");
        check(ColgramUpdatePolicy.extractBuildNumber("v12.10.6-ci282-hotfix") == 282,
                "extractBuildNumber must parse ci282 before label suffix");
        check(ColgramUpdatePolicy.extractBuildNumber("Colgram 12.10.6 (Build 282)") == 282,
                "extractBuildNumber must parse Build 282 in title");
        check(ColgramUpdatePolicy.compareReleaseTags("v12.10.6-ci283", "v12.10.6-ci282") > 0,
                "compareReleaseTags must rank ci283 above ci282");
        check(ColgramUpdatePolicy.compareReleaseTags("v12.10.6-ci282", "colgram-f2908b1-98") > 0,
                "Semver release tag must beat legacy SHA tag");

        // Redirect & upstream parsers
        check("v12.10.6-ci282".equals(ColgramUpdatePolicy.extractTagFromReleaseLocation(
                "https://github.com/Kleisym/Colgram/releases/tag/v12.10.6-ci282?ref=latest")),
                "extractTagFromReleaseLocation mismatch");
        check("13.4.6".equals(ColgramUpdatePolicy.parseUpstreamVersionFromGradleProperties(
                "APP_VERSION_CODE=7412\nAPP_VERSION_NAME=13.4.6\n")),
                "parseUpstreamVersionFromGradleProperties mismatch");
        check("13.4.6".equals(ColgramUpdatePolicy.parseCommitUpdateVersion("update to 13.4.6 (7412)\nbody")),
                "parseCommitUpdateVersion mismatch");

        // Strict Main vs Koliti flavor isolation
        check(!ColgramUpdatePolicy.isKolitiRuntimeFlavor(false, true),
                "Build flag false must force Main flavor");
        check(!ColgramUpdatePolicy.isKolitiRuntimeFlavor(true, false),
                "Missing Koliti runtime classes must force Main flavor");
        check(ColgramUpdatePolicy.isKolitiRuntimeFlavor(true, true),
                "Both flag and Koliti classes present -> Koliti flavor");

        List<ColgramUpdatePolicy.ApkAsset> dual = Arrays.asList(
                new ColgramUpdatePolicy.ApkAsset("Colgram-12.10.6-Koliti.apk",
                        "https://example.invalid/Colgram-12.10.6-Koliti.apk", 1704416211L),
                new ColgramUpdatePolicy.ApkAsset("Colgram-12.10.6.apk",
                        "https://example.invalid/Colgram-12.10.6.apk", 226529094L)
        );
        String[] abis = new String[]{"arm64-v8a", "armeabi-v7a"};
        ColgramUpdatePolicy.ApkAsset mainAsset = ColgramUpdatePolicy.pickBestApkAsset(dual, abis, false);
        check(mainAsset != null && "Colgram-12.10.6.apk".equals(mainAsset.name)
                && mainAsset.sizeBytes == 226529094L,
                "Main flavor must pick Main APK with exact sizeBytes");
        ColgramUpdatePolicy.ApkAsset kolitiAsset = ColgramUpdatePolicy.pickBestApkAsset(dual, abis, true);
        check(kolitiAsset != null && "Colgram-12.10.6-Koliti.apk".equals(kolitiAsset.name)
                && kolitiAsset.sizeBytes == 1704416211L,
                "Koliti flavor must pick Koliti APK with exact sizeBytes");
        check(ColgramUpdatePolicy.pickBestApkAsset(Collections.singletonList(dual.get(0)), abis, false) == null,
                "Main flavor must NEVER pull 1.7 GB Koliti APK");
        check(ColgramUpdatePolicy.pickBestApkAsset(Collections.singletonList(dual.get(1)), abis, true) == null,
                "Koliti flavor must NEVER downgrade to Main APK");
    }

    private static void testProgressFormatting() {
        long downloaded = Math.round(48.2 * 1024.0 * 1024.0);
        long total = Math.round(216.0 * 1024.0 * 1024.0);
        long speed = Math.round(11.4 * 1024.0 * 1024.0);

        String sizePct = ColgramUpdatePolicy.formatSizeAndPercent(downloaded, total);
        check("48.2 / 216.0 МБ · 22%".equals(sizePct),
                "Expected '48.2 / 216.0 МБ · 22%', got: '" + sizePct + "'");

        String speedEta = ColgramUpdatePolicy.formatSpeedAndEta(downloaded, total, speed);
        check("11.4 МБ/с · ~15 сек".equals(speedEta),
                "Expected '11.4 МБ/с · ~15 сек', got: '" + speedEta + "'");

        String combined = ColgramUpdatePolicy.formatDownloadProgress(downloaded, total, speed);
        check("48.2 / 216.0 МБ · 22% · 11.4 МБ/с".equals(combined),
                "Expected '48.2 / 216.0 МБ · 22% · 11.4 МБ/с', got: '" + combined + "'");

        String withEta = ColgramUpdatePolicy.formatDownloadProgressWithEta(downloaded, total, speed);
        check("48.2 / 216.0 МБ · 22% · 11.4 МБ/с · ~15 сек".equals(withEta),
                "Expected full ETA line, got: '" + withEta + "'");

        String unknownTotal = ColgramUpdatePolicy.formatSizeAndPercent(downloaded, -1L);
        check("48.2 МБ".equals(unknownTotal),
                "Unknown total must still format decimal MB, got: '" + unknownTotal + "'");

        String gbLine = ColgramUpdatePolicy.formatSizeAndPercent(536870912L, 1704416211L);
        check(gbLine.contains("ГБ") && gbLine.contains("31%"),
                "Koliti 1.7 GB progress should show GB & percent, got: '" + gbLine + "'");
    }

    private static void testChunkPartitioning() {
        for (long size : new long[]{226529094L, 1704416211L, 1048579L, 524288L}) {
            List<ColgramUpdatePolicy.ChunkRange> ranges =
                    ColgramUpdatePolicy.computeChunkRanges(size, 4, 65536L);
            check(ranges.size() == 4, "Expected 4 chunks for size=" + size + ", got " + ranges.size());
            long cursor = 0L;
            long sum = 0L;
            for (int i = 0; i < ranges.size(); i++) {
                ColgramUpdatePolicy.ChunkRange r = ranges.get(i);
                check(r.index == i, "Chunk index mismatch");
                check(r.start == cursor, "Gap/overlap at chunk " + i);
                check(r.end >= r.start, "Invalid chunk bounds");
                sum += r.length();
                cursor = r.end + 1L;
            }
            check(cursor == size && sum == size, "Chunk coverage mismatch for size=" + size);
        }
        // Small file falls back to 1 chunk
        List<ColgramUpdatePolicy.ChunkRange> small =
                ColgramUpdatePolicy.computeChunkRanges(32768L, 4, 65536L);
        check(small.size() == 1 && small.get(0).start == 0L && small.get(0).end == 32767L,
                "Small file should produce 1 chunk");
    }

    private static final class LoopbackRangeServer implements AutoCloseable {
        final ServerSocket server;
        final byte[] payload;
        final boolean supportRanges;
        final AtomicBoolean failMidChunkOnce;
        final AtomicInteger rangeRequestCount = new AtomicInteger(0);
        final AtomicInteger totalRequestCount = new AtomicInteger(0);
        final List<String> receivedRanges = new CopyOnWriteArrayList<>();
        volatile boolean running = true;
        final Thread acceptThread;

        LoopbackRangeServer(byte[] payload, boolean supportRanges, boolean failMidChunkOnce) throws Exception {
            this.payload = payload;
            this.supportRanges = supportRanges;
            this.failMidChunkOnce = new AtomicBoolean(failMidChunkOnce);
            this.server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            this.acceptThread = new Thread(this::acceptLoop, "cg37-loopback-http");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (running) {
                try {
                    final Socket sock = server.accept();
                    Thread worker = new Thread(() -> handleClient(sock), "cg37-http-worker");
                    worker.setDaemon(true);
                    worker.start();
                } catch (Throwable ignored) {
                    if (!running) break;
                }
            }
        }

        private void handleClient(Socket sock) {
            try (Socket s = sock) {
                s.setSoTimeout(10_000);
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                String requestLine = br.readLine();
                if (requestLine == null) return;
                totalRequestCount.incrementAndGet();
                String path = "/";
                String[] parts = requestLine.split(" ");
                if (parts.length >= 2) path = parts[1];
                String rangeHdr = null;
                String line;
                while ((line = br.readLine()) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && "range".equalsIgnoreCase(line.substring(0, colon).trim())) {
                        rangeHdr = line.substring(colon + 1).trim();
                    }
                }
                OutputStream os = s.getOutputStream();

                if ("/redirect.apk".equals(path)) {
                    String resp = "HTTP/1.1 302 Found\r\n"
                            + "Location: http://127.0.0.1:" + port() + "/cdn/Colgram-12.10.6.apk\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n";
                    os.write(resp.getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                    return;
                }

                if (supportRanges && rangeHdr != null && rangeHdr.toLowerCase(Locale.US).startsWith("bytes=")) {
                    receivedRanges.add(rangeHdr);
                    String spec = rangeHdr.substring("bytes=".length()).trim();
                    int dash = spec.indexOf('-');
                    long start = Long.parseLong(spec.substring(0, dash).trim());
                    long end = (dash + 1 < spec.length() && !spec.substring(dash + 1).trim().isEmpty())
                            ? Long.parseLong(spec.substring(dash + 1).trim())
                            : (payload.length - 1L);
                    if (end >= payload.length) end = payload.length - 1L;
                    int len = (int) (end - start + 1L);
                    if (len > 1) {
                        rangeRequestCount.incrementAndGet();
                    }
                    String hdr = "HTTP/1.1 206 Partial Content\r\n"
                            + "Accept-Ranges: bytes\r\n"
                            + "Content-Range: bytes " + start + "-" + end + "/" + payload.length + "\r\n"
                            + "Content-Length: " + len + "\r\n"
                            + "Connection: close\r\n\r\n";
                    os.write(hdr.getBytes(StandardCharsets.US_ASCII));

                    // Optional fault injection: drop connection mid-stream on first full chunk > 1024 bytes.
                    if (len > 1024 && start > 0 && failMidChunkOnce.compareAndSet(true, false)) {
                        int half = len / 2;
                        os.write(payload, (int) start, half);
                        os.flush();
                        return; // abrupt close before full slice -> forces chunk resume from start + half!
                    }
                    os.write(payload, (int) start, len);
                    os.flush();
                    return;
                }

                // Server lacks Range support -> return 200 OK full payload without Accept-Ranges
                String hdr = "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: " + payload.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                os.write(hdr.getBytes(StandardCharsets.US_ASCII));
                os.write(payload);
                os.flush();
            } catch (Throwable ignored) {}
        }

        @Override
        public void close() {
            running = false;
            try {
                server.close();
            } catch (Throwable ignored) {}
        }
    }

    private static byte[] deterministicPayload(int size) {
        byte[] data = new byte[size];
        new Random(0xC01637L).nextBytes(data);
        return data;
    }

    private static void testParallelRangeDownloadAndSha256() throws Exception {
        ColgramConfig.resetForTest();
        byte[] payload = deterministicPayload(512 * 1024 + 137);
        String expectedSha = ColgramUpdatePolicy.sha256Hex(payload);

        File tmpDir = Files.createTempDirectory("cg37-parallel-dl").toFile();
        File partFile = new File(tmpDir, "Colgram-12.10.6-v12.10.6-ci282.apk.part");
        try (LoopbackRangeServer srv = new LoopbackRangeServer(payload, true, false)) {
            ColgramParallelDownloader.Options opts = new ColgramParallelDownloader.Options();
            opts.maxChunks = 4;
            opts.minParallelBytes = 64 * 1024;
            opts.preferDirectFirst = true;
            opts.allowDirectFallback = false;
            opts.connectTimeoutMs = 5000;
            opts.readTimeoutMs = 5000;
            opts.retryBackoffBaseMs = 50L;

            AtomicLong maxTotalSeen = new AtomicLong(-1L);
            AtomicInteger maxPctSeen = new AtomicInteger(-1);
            ColgramParallelDownloader.Result res = ColgramParallelDownloader.download(
                    "http://127.0.0.1:" + srv.port() + "/redirect.apk",
                    partFile,
                    opts,
                    ColgramParallelDownloader.COLGRAM_HTTP_OPENER,
                    new ColgramParallelDownloader.CancelToken(),
                    (pct, done, total, bps, streams, route) -> {
                        if (total > maxTotalSeen.get()) maxTotalSeen.set(total);
                        if (pct > maxPctSeen.get()) maxPctSeen.set(pct);
                    }
            );
            check(res.usedParallel, "Expected parallel download mode");
            check(res.streamCount == 4, "Expected 4 parallel streams, got " + res.streamCount);
            check(srv.rangeRequestCount.get() >= 4,
                    "Expected >=4 HTTP Range chunk requests, got " + srv.rangeRequestCount.get());
            check(res.downloadedBytes == payload.length && res.totalBytes == payload.length,
                    "Exact byte count mismatch");
            check(maxTotalSeen.get() == payload.length && maxPctSeen.get() == 100,
                    "Progress callback must report exact totalBytes and 100%");
            check(expectedSha.equals(ColgramUpdatePolicy.sha256Hex(partFile)),
                    "Parallel stitched APK SHA-256 mismatch!");
            check(!ColgramParallelDownloader.stateFileFor(partFile).exists(),
                    ".state metadata must be cleaned up after successful completion");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            //noinspection ResultOfMethodCallIgnored
            ColgramParallelDownloader.stateFileFor(partFile).delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    private static void testMidChunkDropAutoResumeAndSha256() throws Exception {
        ColgramConfig.resetForTest();
        byte[] payload = deterministicPayload(400 * 1024 + 55);
        String expectedSha = ColgramUpdatePolicy.sha256Hex(payload);

        File tmpDir = Files.createTempDirectory("cg37-resume-dl").toFile();
        File partFile = new File(tmpDir, "Colgram-resume.apk.part");
        try (LoopbackRangeServer srv = new LoopbackRangeServer(payload, true, true)) {
            ColgramParallelDownloader.Options opts = new ColgramParallelDownloader.Options();
            opts.maxChunks = 4;
            opts.minParallelBytes = 64 * 1024;
            opts.preferDirectFirst = true;
            opts.allowDirectFallback = false;
            opts.perChunkRetries = 4;
            opts.retryBackoffBaseMs = 30L;

            ColgramParallelDownloader.Result res = ColgramParallelDownloader.download(
                    "http://127.0.0.1:" + srv.port() + "/cdn/Colgram-12.10.6.apk",
                    partFile,
                    opts,
                    ColgramParallelDownloader.COLGRAM_HTTP_OPENER,
                    new ColgramParallelDownloader.CancelToken(),
                    null
            );
            check(res.usedParallel && res.streamCount == 4, "Expected 4-stream parallel mode with retry");
            check(srv.rangeRequestCount.get() >= 5,
                    "Mid-chunk drop must trigger resumed sub-range request (>=5), got " + srv.rangeRequestCount.get());
            check(expectedSha.equals(ColgramUpdatePolicy.sha256Hex(partFile)),
                    "Resumed parallel download SHA-256 mismatch!");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            //noinspection ResultOfMethodCallIgnored
            ColgramParallelDownloader.stateFileFor(partFile).delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    private static void testGracefulSingleStreamFallbackWithoutRanges() throws Exception {
        ColgramConfig.resetForTest();
        byte[] payload = deterministicPayload(256 * 1024 + 19);
        String expectedSha = ColgramUpdatePolicy.sha256Hex(payload);

        File tmpDir = Files.createTempDirectory("cg37-fallback-dl").toFile();
        File partFile = new File(tmpDir, "Colgram-single.apk.part");
        try (LoopbackRangeServer srv = new LoopbackRangeServer(payload, false, false)) {
            ColgramParallelDownloader.Options opts = new ColgramParallelDownloader.Options();
            opts.maxChunks = 4;
            opts.minParallelBytes = 64 * 1024;
            opts.preferDirectFirst = true;
            opts.allowDirectFallback = false;
            opts.retryBackoffBaseMs = 30L;

            AtomicLong reportedTotal = new AtomicLong(-1L);
            ColgramParallelDownloader.Result res = ColgramParallelDownloader.download(
                    "http://127.0.0.1:" + srv.port() + "/cdn/Colgram-12.10.6.apk",
                    partFile,
                    opts,
                    ColgramParallelDownloader.COLGRAM_HTTP_OPENER,
                    new ColgramParallelDownloader.CancelToken(),
                    (pct, done, total, bps, streams, route) -> {
                        if (total > 0) reportedTotal.set(total);
                    }
            );
            check(!res.usedParallel, "Server without Accept-Ranges must cleanly fall back to single-stream");
            check(res.streamCount == 1, "Single-stream fallback must report streamCount=1");
            check(reportedTotal.get() == payload.length, "Fallback must still report exact totalBytes");
            check(expectedSha.equals(ColgramUpdatePolicy.sha256Hex(partFile)),
                    "Single-stream fallback SHA-256 mismatch!");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            //noinspection ResultOfMethodCallIgnored
            ColgramParallelDownloader.stateFileFor(partFile).delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        testTagBuildAndFlavorMatching();
        testProgressFormatting();
        testChunkPartitioning();
        testParallelRangeDownloadAndSha256();
        testMidChunkDropAutoResumeAndSha256();
        testGracefulSingleStreamFallbackWithoutRanges();
        System.out.println("ColgramCg37UpdaterTest: " + checks + " checks PASS");
    }
}
