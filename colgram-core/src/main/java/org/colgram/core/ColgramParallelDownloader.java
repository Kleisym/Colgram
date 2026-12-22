package org.colgram.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Java multi-connection HTTP Range downloader with automatic per-chunk resume,
 * instant cancellation, 256 KB buffered I/O, smoothed throughput estimation, and clean
 * fallback to single-stream downloads when a server does not support byte ranges.
 */
public final class ColgramParallelDownloader {

    public static final int DEFAULT_CHUNKS = ColgramUpdatePolicy.DEFAULT_PARALLEL_CHUNKS;
    public static final int STREAM_BUFFER_BYTES = 262144;
    public static final long DEFAULT_MIN_PARALLEL_BYTES = ColgramUpdatePolicy.MIN_PARALLEL_BYTES;
    public static final long PROGRESS_THROTTLE_MS = 150L;
    public static final int DEFAULT_CHUNK_RETRIES = 4;
    public static final int DEFAULT_SINGLE_RETRIES = 5;
    private static final long STATE_SAVE_INTERVAL_MS = 5000L;

    public interface ProgressCallback {
        void onProgress(int percent, long downloadedBytes, long totalBytes, long bytesPerSec, int streams, String routeLabel);
    }

    public interface StreamOpener {
        ColgramHttp.BinaryStreamProbe probe(String url, int connectTimeoutMs, int readTimeoutMs, boolean directOnly) throws IOException;
        HttpURLConnection open(String url, int connectTimeoutMs, int readTimeoutMs, boolean directOnly, String rangeHeader) throws IOException;
    }

    public static final StreamOpener COLGRAM_HTTP_OPENER = new StreamOpener() {
        @Override
        public ColgramHttp.BinaryStreamProbe probe(String url, int connectTimeoutMs, int readTimeoutMs, boolean directOnly) throws IOException {
            return ColgramHttp.probeBinaryStream(url, connectTimeoutMs, readTimeoutMs, directOnly);
        }

        @Override
        public HttpURLConnection open(String url, int connectTimeoutMs, int readTimeoutMs, boolean directOnly, String rangeHeader) throws IOException {
            return ColgramHttp.openConnectedBinaryStream(url, connectTimeoutMs, readTimeoutMs, directOnly, rangeHeader);
        }
    };

    public static final class CancelToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final Set<HttpURLConnection> activeConnections =
                Collections.newSetFromMap(new ConcurrentHashMap<>());

        public void cancel() {
            cancelled.set(true);
            for (HttpURLConnection conn : activeConnections) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
            activeConnections.clear();
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        void register(HttpURLConnection conn) {
            if (conn == null) return;
            activeConnections.add(conn);
            if (cancelled.get()) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
                activeConnections.remove(conn);
            }
        }

        void unregister(HttpURLConnection conn) {
            if (conn != null) {
                activeConnections.remove(conn);
            }
        }
    }

    public static final class Options {
        public int maxChunks = DEFAULT_CHUNKS;
        public long minParallelBytes = DEFAULT_MIN_PARALLEL_BYTES;
        public long hintTotalBytes = -1L;
        public int connectTimeoutMs = 20_000;
        public int readTimeoutMs = 45_000;
        public int perChunkRetries = DEFAULT_CHUNK_RETRIES;
        public int singleStreamRetries = DEFAULT_SINGLE_RETRIES;
        public boolean allowDirectFallback = true;
        public boolean preferDirectFirst = false;
        public long retryBackoffBaseMs = 450L;
    }

    public static final class Result {
        public final boolean usedParallel;
        public final int streamCount;
        public final long downloadedBytes;
        public final long totalBytes;
        public final boolean resumedFromDisk;
        public final String resolvedUrl;

        public Result(boolean usedParallel, int streamCount, long downloadedBytes, long totalBytes,
                      boolean resumedFromDisk, String resolvedUrl) {
            this.usedParallel = usedParallel;
            this.streamCount = streamCount;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
            this.resumedFromDisk = resumedFromDisk;
            this.resolvedUrl = resolvedUrl;
        }
    }

    private static final class SpeedTracker {
        private final Object lock = new Object();
        private long lastNotifyMs = 0L;
        private long windowStartMs;
        private long windowStartBytes;
        private double emaBytesPerSec = 0.0;
        private int lastPercent = -2;

        SpeedTracker(long initialBytes) {
            long now = System.currentTimeMillis();
            this.windowStartMs = now;
            this.windowStartBytes = Math.max(0L, initialBytes);
        }

        void maybeReport(long downloaded, long total, int streams, String routeLabel,
                         boolean force, ProgressCallback callback) {
            if (callback == null) return;
            long now = System.currentTimeMillis();
            long speedBps;
            int pct = ColgramUpdatePolicy.computePercent(downloaded, total);
            synchronized (lock) {
                long elapsedSinceNotify = now - lastNotifyMs;
                if (!force && elapsedSinceNotify < PROGRESS_THROTTLE_MS
                        && !(pct >= 0 && pct != lastPercent && pct == 100)) {
                    return;
                }
                long windowElapsed = now - windowStartMs;
                long deltaBytes = Math.max(0L, downloaded - windowStartBytes);
                if (windowElapsed >= 250L && deltaBytes > 0L) {
                    double instant = (deltaBytes * 1000.0) / windowElapsed;
                    emaBytesPerSec = emaBytesPerSec <= 0.0 ? instant : (emaBytesPerSec * 0.65 + instant * 0.35);
                    if (windowElapsed >= 1500L) {
                        windowStartMs = now;
                        windowStartBytes = downloaded;
                    }
                } else if (windowElapsed >= 2000L && deltaBytes == 0L) {
                    emaBytesPerSec = emaBytesPerSec * 0.5;
                    windowStartMs = now;
                    windowStartBytes = downloaded;
                }
                lastNotifyMs = now;
                lastPercent = pct;
                speedBps = Math.max(0L, Math.round(emaBytesPerSec));
            }
            callback.onProgress(pct, downloaded, total, speedBps, streams, routeLabel);
        }
    }

    private ColgramParallelDownloader() {}

    public static File stateFileFor(File partFile) {
        return new File(partFile.getParentFile(), partFile.getName() + ".state");
    }

    /** Downloads {@code url} into {@code partFile} using 4 parallel Range streams when supported. */
    public static Result download(
            String url,
            File partFile,
            Options options,
            StreamOpener opener,
            CancelToken cancelToken,
            ProgressCallback progressCallback
    ) throws IOException {
        if (url == null || url.trim().isEmpty()) {
            throw new IOException("Empty download URL");
        }
        if (partFile == null) {
            throw new IOException("Target part file is null");
        }
        Options opts = options != null ? options : new Options();
        StreamOpener streamOpener = opener != null ? opener : COLGRAM_HTTP_OPENER;
        CancelToken token = cancelToken != null ? cancelToken : new CancelToken();
        if (token.isCancelled()) {
            throw new IOException("Загрузка отменена");
        }
        File parent = partFile.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }

        // 1. Probe redirects, exact Content-Length / Content-Range, and Accept-Ranges support.
        ProbeOutcome probeOut = probeWithRouteFallback(url, opts, streamOpener, token);
        long totalBytes = probeOut.probe.totalBytes > 0L
                ? probeOut.probe.totalBytes
                : (opts.hintTotalBytes > 0L ? opts.hintTotalBytes : -1L);
        String resolvedUrl = (probeOut.probe.resolvedUrl != null && !probeOut.probe.resolvedUrl.isEmpty())
                ? probeOut.probe.resolvedUrl : url;
        boolean directPreferred = probeOut.directOnly;
        String routeLabel = routeLabelFor(directPreferred);

        // 2. Parallel 4-connection Range download when server confirms byte ranges & file size is known.
        if (probeOut.probe.acceptsRanges && totalBytes >= opts.minParallelBytes && opts.maxChunks > 1) {
            try {
                Result parallelResult = downloadParallelChunks(
                        url, resolvedUrl, partFile, totalBytes, directPreferred, opts, streamOpener, token, progressCallback);
                if (parallelResult != null) {
                    return parallelResult;
                }
            } catch (ParallelRangeRejectedException fallbackSignal) {
                // Server unexpectedly answered 200 OK instead of 206; fall back cleanly to single stream.
                deleteQuietly(stateFileFor(partFile));
                deleteQuietly(partFile);
            }
        }

        // 3. Clean single-stream 256 KB buffered fallback (with Range resume if supported).
        deleteQuietly(stateFileFor(partFile));
        return downloadSingleStream(
                url, resolvedUrl, partFile, totalBytes, probeOut.probe.acceptsRanges,
                directPreferred, routeLabel, opts, streamOpener, token, progressCallback);
    }

    private static final class ProbeOutcome {
        final ColgramHttp.BinaryStreamProbe probe;
        final boolean directOnly;

        ProbeOutcome(ColgramHttp.BinaryStreamProbe probe, boolean directOnly) {
            this.probe = probe;
            this.directOnly = directOnly;
        }
    }

    private static final class ParallelRangeRejectedException extends Exception {
        ParallelRangeRejectedException(String msg) {
            super(msg);
        }
    }

    private static ProbeOutcome probeWithRouteFallback(
            String url, Options opts, StreamOpener opener, CancelToken token) throws IOException {
        boolean[] modes = opts.allowDirectFallback
                ? (opts.preferDirectFirst ? new boolean[]{true, false} : new boolean[]{false, true})
                : new boolean[]{opts.preferDirectFirst};
        IOException lastErr = null;
        for (boolean directOnly : modes) {
            if (token.isCancelled()) {
                throw new IOException("Загрузка отменена");
            }
            try {
                ColgramHttp.BinaryStreamProbe p = opener.probe(
                        url, opts.connectTimeoutMs, opts.readTimeoutMs, directOnly);
                if (p.httpCode >= 200 && p.httpCode < 300) {
                    return new ProbeOutcome(p, directOnly);
                }
                if (p.httpCode == 416) {
                    // Range 0-0 rejected (e.g. empty file or strict server) -> treat as non-range single stream
                    return new ProbeOutcome(new ColgramHttp.BinaryStreamProbe(
                            p.resolvedUrl != null ? p.resolvedUrl : url, 200, opts.hintTotalBytes, false), directOnly);
                }
                lastErr = new IOException("HTTP " + p.httpCode);
            } catch (IOException err) {
                lastErr = err;
            }
        }
        if (lastErr != null) {
            // Fall back to direct single-stream attempt with hint size instead of aborting on HEAD/probe quirks.
            return new ProbeOutcome(
                    new ColgramHttp.BinaryStreamProbe(url, 0, opts.hintTotalBytes, false),
                    opts.preferDirectFirst);
        }
        return new ProbeOutcome(
                new ColgramHttp.BinaryStreamProbe(url, 0, opts.hintTotalBytes, false),
                opts.preferDirectFirst);
    }

    private static Result downloadParallelChunks(
            final String originalUrl,
            final String initialResolvedUrl,
            final File partFile,
            final long totalBytes,
            final boolean initialDirectOnly,
            final Options opts,
            final StreamOpener opener,
            final CancelToken token,
            final ProgressCallback progressCallback
    ) throws IOException, ParallelRangeRejectedException {
        long minPerChunk = Math.max(1L, opts.minParallelBytes / Math.max(1, opts.maxChunks));
        final List<ColgramUpdatePolicy.ChunkRange> ranges =
                ColgramUpdatePolicy.computeChunkRanges(totalBytes, opts.maxChunks, minPerChunk);
        if (ranges.size() <= 1) {
            return null;
        }
        final int numChunks = ranges.size();
        final File stateFile = stateFileFor(partFile);
        final long[] chunkOffsets = new long[numChunks];
        boolean resumed = loadChunkStateIfValid(stateFile, partFile, originalUrl, totalBytes, ranges, chunkOffsets);
        if (!resumed) {
            deleteQuietly(stateFile);
            try (RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
                raf.setLength(totalBytes);
            }
            for (int i = 0; i < numChunks; i++) {
                chunkOffsets[i] = 0L;
            }
            saveChunkStateSafe(stateFile, originalUrl, totalBytes, chunkOffsets);
        }

        long initialDone = 0L;
        for (long v : chunkOffsets) initialDone += v;

        final AtomicLong totalDownloaded = new AtomicLong(initialDone);
        final AtomicReference<String> sharedResolvedUrl = new AtomicReference<>(initialResolvedUrl);
        final Object stateLock = new Object();
        final AtomicLong lastStateSaveMs = new AtomicLong(System.currentTimeMillis());
        final AtomicBoolean rangeRejected = new AtomicBoolean(false);
        final AtomicReference<Throwable> firstFatal = new AtomicReference<>();
        // Distinct from user's CancelToken so fatal sibling errors abort sockets fast without reporting user cancel.
        final CancelToken abortToken = new CancelToken();
        final SpeedTracker speedTracker = new SpeedTracker(initialDone);
        final String baseRoute = routeLabelFor(initialDirectOnly);

        speedTracker.maybeReport(initialDone, totalBytes, numChunks, baseRoute, true, progressCallback);

        final AtomicInteger threadIdx = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(numChunks, r -> {
            Thread t = new Thread(r, "ColgramOtaChunk-" + threadIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        try {
            List<Future<?>> futures = new ArrayList<>(numChunks);
            for (int i = 0; i < numChunks; i++) {
                final ColgramUpdatePolicy.ChunkRange range = ranges.get(i);
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        downloadSingleChunk(
                                originalUrl, sharedResolvedUrl, partFile, stateFile, stateLock,
                                lastStateSaveMs, totalBytes, range, idx, chunkOffsets,
                                totalDownloaded, initialDirectOnly, opts, opener, token, abortToken,
                                speedTracker, numChunks, rangeRejected, firstFatal, progressCallback);
                    } catch (Throwable t) {
                        if (firstFatal.compareAndSet(null, t)) {
                            abortToken.cancel();
                        }
                    }
                }));
            }

            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    token.cancel();
                    abortToken.cancel();
                    throw new IOException("Загрузка прервана");
                } catch (ExecutionException ee) {
                    if (firstFatal.compareAndSet(null, ee.getCause() != null ? ee.getCause() : ee)) {
                        abortToken.cancel();
                    }
                }
            }
        } finally {
            abortToken.cancel();
            pool.shutdownNow();
            saveChunkStateSafe(stateFile, originalUrl, totalBytes, chunkOffsets);
        }

        if (token.isCancelled()) {
            throw new IOException("Загрузка отменена");
        }
        if (rangeRejected.get()) {
            throw new ParallelRangeRejectedException("Server did not honor 206 Partial Content");
        }
        Throwable fatal = firstFatal.get();
        if (fatal != null) {
            if (fatal instanceof IOException) throw (IOException) fatal;
            throw new IOException(fatal.getMessage() != null ? fatal.getMessage() : fatal.toString(), fatal);
        }

        long verifiedTotal = 0L;
        for (int i = 0; i < numChunks; i++) {
            long expectedLen = ranges.get(i).length();
            if (chunkOffsets[i] != expectedLen) {
                throw new IOException("Чанк #" + i + " неполный (" + chunkOffsets[i] + "/" + expectedLen + ")");
            }
            verifiedTotal += chunkOffsets[i];
        }
        if (verifiedTotal != totalBytes || partFile.length() != totalBytes) {
            throw new IOException("Неполный размер файла (" + verifiedTotal + "/" + totalBytes + ")");
        }

        deleteQuietly(stateFile);
        speedTracker.maybeReport(totalBytes, totalBytes, numChunks, baseRoute, true, progressCallback);
        return new Result(true, numChunks, totalBytes, totalBytes, resumed, sharedResolvedUrl.get());
    }

    private static void downloadSingleChunk(
            String originalUrl,
            AtomicReference<String> sharedResolvedUrl,
            File partFile,
            File stateFile,
            Object stateLock,
            AtomicLong lastStateSaveMs,
            long totalBytes,
            ColgramUpdatePolicy.ChunkRange range,
            int idx,
            long[] chunkOffsets,
            AtomicLong totalDownloaded,
            boolean initialDirectOnly,
            Options opts,
            StreamOpener opener,
            CancelToken token,
            CancelToken abortToken,
            SpeedTracker speedTracker,
            int numChunks,
            AtomicBoolean rangeRejected,
            AtomicReference<Throwable> firstFatal,
            ProgressCallback progressCallback
    ) throws IOException {
        long targetLen = range.length();
        long done = chunkOffsets[idx];
        if (done >= targetLen) {
            return;
        }

        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        IOException lastErr = null;
        int maxAttempts = Math.max(1, opts.perChunkRetries);

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (token.isCancelled() || abortToken.isCancelled() || rangeRejected.get() || firstFatal.get() != null) {
                return;
            }
            boolean directOnly = opts.allowDirectFallback
                    ? ((attempt % 2 == 0) ? initialDirectOnly : !initialDirectOnly)
                    : initialDirectOnly;
            String routeLabel = routeLabelFor(directOnly);
            long reqStart = range.start + done;
            long reqEnd = range.end;
            if (reqStart > reqEnd) {
                return;
            }
            String rangeHeader = "bytes=" + reqStart + "-" + reqEnd;
            String targetUrl = sharedResolvedUrl.get();
            HttpURLConnection conn = null;
            try {
                conn = opener.open(targetUrl, opts.connectTimeoutMs, opts.readTimeoutMs, directOnly, rangeHeader);
                token.register(conn);
                abortToken.register(conn);
                int code = conn.getResponseCode();
                if ((code == 403 || code == 410) && !originalUrl.equals(targetUrl)) {
                    // Signed CDN redirect URL likely expired mid-download: re-resolve fresh URL from originalUrl.
                    conn.disconnect();
                    abortToken.unregister(conn);
                    token.unregister(conn);
                    conn = null;
                    try {
                        ColgramHttp.BinaryStreamProbe refreshed = opener.probe(
                                originalUrl, opts.connectTimeoutMs, opts.readTimeoutMs, directOnly);
                        if (refreshed.resolvedUrl != null && !refreshed.resolvedUrl.isEmpty()) {
                            sharedResolvedUrl.set(refreshed.resolvedUrl);
                        }
                    } catch (Throwable ignored) {
                        sharedResolvedUrl.set(originalUrl);
                    }
                    lastErr = new IOException("HTTP " + code + " (обновление ссылки CDN)");
                    continue;
                }
                if (code == HttpURLConnection.HTTP_OK) {
                    rangeRejected.set(true);
                    return;
                }
                if (code != HttpURLConnection.HTTP_PARTIAL) {
                    throw new IOException("HTTP " + code + " для диапазона " + rangeHeader);
                }

                long expectedSlice = reqEnd - reqStart + 1L;
                long sliceReceived = 0L;
                long flushedDone = done;
                boolean stateDirty = false;
                try (InputStream in = conn.getInputStream();
                     RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
                    raf.seek(reqStart);
                    int buffered = 0;
                    try {
                        while (sliceReceived < expectedSlice) {
                            if (token.isCancelled() || abortToken.isCancelled() || rangeRejected.get() || firstFatal.get() != null) {
                                return;
                            }
                            int maxRead = (int) Math.min(buf.length - buffered, expectedSlice - sliceReceived);
                            int n = in.read(buf, buffered, maxRead);
                            if (n == -1) {
                                break;
                            }
                            buffered += n;
                            sliceReceived += n;
                            done += n;
                            if (buffered >= buf.length) {
                                raf.write(buf, 0, buffered);
                                buffered = 0;
                                flushedDone = done;
                                stateDirty = true;
                                synchronized (stateLock) {
                                    chunkOffsets[idx] = flushedDone;
                                }
                            }
                            long aggDone = totalDownloaded.addAndGet(n);
                            speedTracker.maybeReport(aggDone, totalBytes, numChunks, routeLabel, false, progressCallback);
                            long now = System.currentTimeMillis();
                            long prevSave = lastStateSaveMs.get();
                            if (stateDirty && (now - prevSave) >= STATE_SAVE_INTERVAL_MS
                                    && lastStateSaveMs.compareAndSet(prevSave, now)) {
                                synchronized (stateLock) {
                                    saveChunkStateSafe(stateFile, originalUrl, totalBytes, chunkOffsets);
                                    stateDirty = false;
                                }
                            }
                        }
                    } finally {
                        if (buffered > 0) {
                            raf.write(buf, 0, buffered);
                            buffered = 0;
                            flushedDone = done;
                            stateDirty = true;
                        }
                        synchronized (stateLock) {
                            chunkOffsets[idx] = flushedDone;
                        }
                    }
                }
                done = flushedDone;
                if (done >= targetLen) {
                    synchronized (stateLock) {
                        chunkOffsets[idx] = done;
                        saveChunkStateSafe(stateFile, originalUrl, totalBytes, chunkOffsets);
                    }
                    stateDirty = false;
                    return;
                }
                if (stateDirty) {
                    synchronized (stateLock) {
                        chunkOffsets[idx] = done;
                        saveChunkStateSafe(stateFile, originalUrl, totalBytes, chunkOffsets);
                    }
                }
                lastErr = new IOException("Поток чанка #" + idx + " оборвался (" + done + "/" + targetLen + ")");
            } catch (IOException err) {
                lastErr = err;
            } finally {
                if (conn != null) {
                    abortToken.unregister(conn);
                    token.unregister(conn);
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {}
                }
                synchronized (stateLock) {
                    if (chunkOffsets[idx] < targetLen) {
                        saveChunkStateSafe(stateFile, originalUrl, totalBytes, chunkOffsets);
                    }
                }
            }

            if (attempt + 1 < maxAttempts && !token.isCancelled() && !abortToken.isCancelled()
                    && !rangeRejected.get() && firstFatal.get() == null) {
                sleepBackoff(opts.retryBackoffBaseMs * (attempt + 1));
            }
        }
        throw lastErr != null ? lastErr : new IOException("Не удалось загрузить сегмент #" + idx);
    }

    private static Result downloadSingleStream(
            String originalUrl,
            String resolvedUrl,
            File partFile,
            long knownTotalBytes,
            boolean supportsRanges,
            boolean initialDirectOnly,
            String initialRouteLabel,
            Options opts,
            StreamOpener opener,
            CancelToken token,
            ProgressCallback progressCallback
    ) throws IOException {
        byte[] buf = new byte[STREAM_BUFFER_BYTES];
        long total = knownTotalBytes;
        int maxAttempts = Math.max(1, opts.singleStreamRetries);
        IOException lastErr = null;
        boolean resumedAny = false;
        String activeUrl = (resolvedUrl != null && !resolvedUrl.isEmpty()) ? resolvedUrl : originalUrl;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (token.isCancelled()) {
                throw new IOException("Загрузка отменена");
            }
            boolean directOnly = opts.allowDirectFallback
                    ? ((attempt % 2 == 0) ? initialDirectOnly : !initialDirectOnly)
                    : initialDirectOnly;
            String routeLabel = routeLabelFor(directOnly);
            long existingLen = (supportsRanges && partFile.isFile()) ? Math.max(0L, partFile.length()) : 0L;
            if (total > 0L && existingLen > total) {
                deleteQuietly(partFile);
                existingLen = 0L;
            }
            if (total > 0L && existingLen == total && partFile.isFile()) {
                if (progressCallback != null) {
                    progressCallback.onProgress(100, total, total, 0L, 1, routeLabel);
                }
                return new Result(false, 1, total, total, true, activeUrl);
            }
            String rangeHeader = (supportsRanges && existingLen > 0L) ? ("bytes=" + existingLen + "-") : null;
            HttpURLConnection conn = null;
            try {
                conn = opener.open(activeUrl, opts.connectTimeoutMs, opts.readTimeoutMs, directOnly, rangeHeader);
                token.register(conn);
                int code = conn.getResponseCode();
                if ((code == 403 || code == 410) && !originalUrl.equals(activeUrl)) {
                    activeUrl = originalUrl;
                    lastErr = new IOException("HTTP " + code);
                    continue;
                }
                if (code == 416) {
                    deleteQuietly(partFile);
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code);
                }
                boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existingLen > 0L);
                if (append) {
                    resumedAny = true;
                }
                long respTotal = append
                        ? ColgramUpdatePolicy.parseContentRangeTotal(
                                conn.getHeaderField("Content-Range"), existingLen, conn.getContentLengthLong())
                        : conn.getContentLengthLong();
                if (respTotal > 0L) {
                    total = respTotal;
                }
                long downloaded = append ? existingLen : 0L;
                SpeedTracker tracker = new SpeedTracker(downloaded);
                tracker.maybeReport(downloaded, total, 1, routeLabel, true, progressCallback);

                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(partFile, append)) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (token.isCancelled()) {
                            throw new IOException("Загрузка отменена");
                        }
                        out.write(buf, 0, n);
                        downloaded += n;
                        tracker.maybeReport(downloaded, total, 1, routeLabel, false, progressCallback);
                    }
                    out.flush();
                }
                if (total > 0L && downloaded < total) {
                    throw new IOException("Поток оборвался (" + downloaded + "/" + total + ")");
                }
                long finalTotal = total > 0L ? total : downloaded;
                tracker.maybeReport(downloaded, finalTotal, 1, routeLabel, true, progressCallback);
                return new Result(false, 1, downloaded, finalTotal, resumedAny, activeUrl);
            } catch (IOException err) {
                lastErr = err;
                if (token.isCancelled()) {
                    throw new IOException("Загрузка отменена");
                }
            } finally {
                if (conn != null) {
                    token.unregister(conn);
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {}
                }
            }

            if (attempt + 1 < maxAttempts) {
                sleepBackoff(opts.retryBackoffBaseMs * (attempt + 1));
            }
        }
        throw lastErr != null ? lastErr : new IOException("Не удалось завершить загрузку (" + initialRouteLabel + ")");
    }

    private static boolean loadChunkStateIfValid(
            File stateFile,
            File partFile,
            String expectedUrl,
            long expectedTotal,
            List<ColgramUpdatePolicy.ChunkRange> ranges,
            long[] outOffsets
    ) {
        if (!stateFile.isFile() || !partFile.isFile() || partFile.length() != expectedTotal) {
            return false;
        }
        Properties p = new Properties();
        try (FileInputStream fis = new FileInputStream(stateFile)) {
            p.load(fis);
        } catch (Throwable ignored) {
            return false;
        }
        if (!expectedUrl.equals(p.getProperty("url", ""))) return false;
        try {
            long savedTotal = Long.parseLong(p.getProperty("total", "-1"));
            int savedChunks = Integer.parseInt(p.getProperty("chunks", "-1"));
            if (savedTotal != expectedTotal || savedChunks != ranges.size()) {
                return false;
            }
            boolean anyProgress = false;
            for (int i = 0; i < ranges.size(); i++) {
                long done = Long.parseLong(p.getProperty("chunk." + i, "0"));
                long maxLen = ranges.get(i).length();
                if (done < 0L || done > maxLen) {
                    return false;
                }
                outOffsets[i] = done;
                if (done > 0L) anyProgress = true;
            }
            return anyProgress;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void saveChunkStateSafe(File stateFile, String url, long totalBytes, long[] offsets) {
        try {
            Properties p = new Properties();
            p.setProperty("url", url);
            p.setProperty("total", Long.toString(totalBytes));
            p.setProperty("chunks", Integer.toString(offsets.length));
            for (int i = 0; i < offsets.length; i++) {
                p.setProperty("chunk." + i, Long.toString(Math.max(0L, offsets[i])));
            }
            File tmp = new File(stateFile.getParentFile(), stateFile.getName() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                p.store(fos, null);
                fos.flush();
            }
            if (!tmp.renameTo(stateFile)) {
                if (stateFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    stateFile.delete();
                }
                if (!tmp.renameTo(stateFile)) {
                    try (FileOutputStream fos = new FileOutputStream(stateFile)) {
                        p.store(fos, null);
                    }
                    deleteQuietly(tmp);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static String routeLabelFor(boolean directOnly) {
        return directOnly ? "DoH напрямую" : "канал Colgram";
    }

    private static void sleepBackoff(long ms) {
        if (ms <= 0L) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
