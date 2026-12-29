package org.colgram.core;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ColgramCrashGuard — makes a crash say what it was.
 *
 * The problem this exists to solve is measured, not hypothetical. On the device, every tombstone
 * Colgram ever produced is zero bytes:
 *
 *     /data/tombstones/app/org.colgram.messenger/10075.log   0 bytes
 *     /data/tombstones/app/org.colgram.messenger/10081.log   0 bytes
 *
 * The process died, the report says nothing, and the only trace in ColgramWarpServiceBridge is the
 * phrase "the crash report is 0 bytes". A native fault in this app - which is a normal outcome when
 * two runtimes or a filter-driver library are in one process - writes its backtrace into that file
 * and loses it.
 *
 * So the report is written here instead, into the app's own storage, where it survives the process
 * that produced it and can be read back over adb without root:
 *
 *     adb shell run-as org.colgram.messenger cat files/colgram_crash.log
 *
 * Only Java crashes are recorded here. A SIGSEGV from a native library kills the process with no
 * Throwable anywhere, and catching that needs a signal handler installed from native code - see
 * NativeCrashSignal for why this app cannot do that today. So this file turns the Java crashes from
 * invisible into readable, and leaves the native ones exactly as invisible as they were.
 *
 * The handler chains to whatever was installed before it. An app that had a handler - a crash
 * reporter, a custom logger - keeps it, because this is here to add a record, not to replace one.
 */
public final class ColgramCrashGuard {

    private static final String TAG = "ColgramCrashGuard";
    private static final String FILE_NAME = "colgram_crash.log";
    /** Enough history to see a pattern, small enough to append to without thinking about it. */
    private static final int MAX_BYTES = 256 * 1024;
    /** Hard upper bound when reading crash logs into RAM for redaction or diagnostics. */
    private static final int MAX_REDACT_BYTES = 512 * 1024;
    /** Bounded in-memory ring for non-fatal hook errors (zero disk I/O on hot path). */
    public static final int NON_FATAL_RING_CAP = 64;
    private static final long NON_FATAL_RATE_LIMIT_MS = 1_000L;
    private static final int NON_FATAL_RATE_MAP_CAP = 128;

    private static volatile boolean installed;
    private static volatile Context storedAppContext;
    private static Thread.UncaughtExceptionHandler previousHandler;
    private static final Object NON_FATAL_LOCK = new Object();
    private static final String[] nonFatalRing = new String[NON_FATAL_RING_CAP];
    private static int nonFatalHead = 0;
    private static int nonFatalCount = 0;
    private static final ConcurrentHashMap<String, Long> nonFatalLastRecordedAtMs = new ConcurrentHashMap<>();

    private ColgramCrashGuard() {}

    /** Installs the handlers. Safe to call more than once; only the first call does anything. */
    public static synchronized void install(Context context) {
        if (context != null) {
            Context candidate = context.getApplicationContext();
            storedAppContext = candidate != null ? candidate : context;
        }
        if (installed || storedAppContext == null) {
            return;
        }
        Context app = storedAppContext;
        final File file = new File(app.getFilesDir(), FILE_NAME);

        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                write(file, header("java") + ColgramSecurityPolicy.redactSensitiveLogs(describe(thread, throwable)));
            } catch (Throwable ignored) {
                // A handler that throws while handling a crash replaces the crash with a different
                // one, which is worse than losing the report.
            }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable);
            } else {
                Log.e(TAG, "uncaught on " + thread.getName(), throwable);
                android.os.Process.killProcess(android.os.Process.myPid());
                System.exit(10);
            }
        });

        try {
            NativeCrashSignal.install(file);
        } catch (Throwable t) {
            // The Java handler is the one that always works; the native one is a bonus.
            Log.w(TAG, "native crash handler unavailable: " + t);
        }

        installed = true;
        Log.i(TAG, "crash reporting installed -> " + file.getAbsolutePath());
    }

    private static String header(String kind) {
        return "\n===== " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date()) + "  " + kind + " =====\n";
    }

    private static String describe(Thread thread, Throwable throwable) {
        StringWriter writer = new StringWriter();
        PrintWriter out = new PrintWriter(writer);
        out.println("thread: " + thread.getName() + "  id=" + thread.getId());
        if (throwable != null) {
            throwable.printStackTrace(out);
        }
        out.flush();
        return writer.toString();
    }

    private static synchronized void write(File file, String body) {
        FileOutputStream out = null;
        try {
            // Rotate once into .prev (keeping 1 backup) so prior crash history is preserved.
            if (file.length() > MAX_BYTES) {
                File keep = new File(file.getParentFile(), file.getName() + ".prev");
                if (keep.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    keep.delete();
                }
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(keep);
            }
            out = new FileOutputStream(file, true);
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Where the report is, so a reader does not have to guess the path. */
    public static String reportPath(Context context) {
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        return new File(app.getFilesDir(), FILE_NAME).getAbsolutePath();
    }

    /** True once the uncaught handler is active in this process. */
    public static boolean isInstalled() {
        return installed;
    }

    /** True if the native crash signal handler library loaded and registered successfully. */
    public static boolean isNativeSignalInstalled() {
        return NativeCrashSignal.isInstalled();
    }

    private static Context resolveContext(Context explicit) {
        if (explicit != null) {
            Context app = explicit.getApplicationContext();
            return app != null ? app : explicit;
        }
        if (storedAppContext != null) {
            return storedAppContext;
        }
        try {
            Context pyCtx = ColgramPythonEngine.appContext();
            if (pyCtx != null) {
                storedAppContext = pyCtx;
                return pyCtx;
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> loader = Class.forName("org.telegram.messenger.ApplicationLoader");
            Object val = loader.getField("applicationContext").get(null);
            if (val instanceof Context) {
                storedAppContext = (Context) val;
                return (Context) val;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static byte[] readBoundedTail(File file, int maxBytes) throws java.io.IOException {
        long len = file.length();
        int cap = Math.max(1024, Math.min(maxBytes, MAX_REDACT_BYTES));
        int toRead = (int) Math.min(len, (long) cap);
        long skip = Math.max(0L, len - toRead);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            if (skip > 0L) {
                raf.seek(skip);
            }
            byte[] buf = new byte[toRead];
            int offset = 0;
            while (offset < toRead) {
                int r = raf.read(buf, offset, toRead - offset);
                if (r <= 0) break;
                offset += r;
            }
            if (offset == toRead) return buf;
            byte[] trimmed = new byte[offset];
            System.arraycopy(buf, 0, trimmed, 0, offset);
            return trimmed;
        }
    }

    private static int redactFileBounded(File file) {
        if (file == null || !file.isFile() || file.length() == 0L) return 0;
        try {
            boolean oversized = file.length() > MAX_REDACT_BYTES;
            byte[] data = readBoundedTail(file, MAX_REDACT_BYTES);
            String orig = new String(data, StandardCharsets.UTF_8);
            String cleaned = ColgramSecurityPolicy.redactSensitiveLogs(orig);
            if (oversized || !cleaned.equals(orig)) {
                try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    fos.write(cleaned.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                return 1;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    /** Redacts any sensitive tokens/phones/secrets in crash logs (bounded to 512 KB max RAM). */
    public static synchronized int redactExistingLog(Context context) {
        Context app = resolveContext(context);
        if (app == null) return 0;
        File current = new File(app.getFilesDir(), FILE_NAME);
        File prev = new File(app.getFilesDir(), FILE_NAME + ".prev");
        return redactFileBounded(current) + redactFileBounded(prev);
    }

    /** Returns up to {@code maxBytes} (capped at 512 KB) of redacted tail from the crash log. */
    public static synchronized String readTailRedacted(Context context, int maxBytes) {
        Context app = resolveContext(context);
        if (app == null) return "";
        File file = new File(app.getFilesDir(), FILE_NAME);
        if (!file.isFile() || file.length() == 0L) return "";
        try {
            byte[] data = readBoundedTail(file, maxBytes);
            return ColgramSecurityPolicy.redactSensitiveLogs(new String(data, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Classifies crashes recorded within {@code windowMs} (Java exceptions, OOMs, native signals). */
    public static ColgramSecurityPolicy.CrashSummary summarizeRecentCrashes(Context context, long windowMs) {
        String tail = readTailRedacted(context, 128 * 1024);
        return ColgramSecurityPolicy.analyzeCrashLog(tail, System.currentTimeMillis(), windowMs);
    }

    /** Appends a line by hand, for the failures that are not crashes at all. */
    public static void note(String message) {
        final Context ctx = resolveContext(null);
        if (ctx == null) {
            return;
        }
        final String hdr = header("note");
        final String raw = message == null ? "" : message;
        ColgramCryoPulse.executeHousekeeping(() -> {
            try {
                write(new File(ctx.getFilesDir(), FILE_NAME),
                        hdr + ColgramSecurityPolicy.redactSensitiveLogs(raw) + "\n");
            } catch (Throwable ignored) {}
        });
    }

    /**
     * Records a caught non-fatal background/hook failure into a bounded in-memory ring buffer
     * with per-source rate limiting (1 entry/sec per tag, max 64 entries, zero disk I/O).
     */
    public static void recordNonFatal(String source, Throwable throwable) {
        try {
            String tag = (source == null || source.isEmpty()) ? "hook" : source;
            long now = System.currentTimeMillis();
            Long prev = nonFatalLastRecordedAtMs.get(tag);
            if (prev != null && (now - prev) < NON_FATAL_RATE_LIMIT_MS) {
                return;
            }
            if (nonFatalLastRecordedAtMs.size() >= NON_FATAL_RATE_MAP_CAP
                    && !nonFatalLastRecordedAtMs.containsKey(tag)) {
                nonFatalLastRecordedAtMs.entrySet().removeIf(
                        e -> e.getValue() == null || (now - e.getValue()) > 60_000L);
                if (nonFatalLastRecordedAtMs.size() >= NON_FATAL_RATE_MAP_CAP) {
                    java.util.Iterator<String> it = nonFatalLastRecordedAtMs.keySet().iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
            }
            nonFatalLastRecordedAtMs.put(tag, now);

            String errName = throwable == null ? "null" : throwable.getClass().getSimpleName();
            String errMsg = (throwable == null || throwable.getMessage() == null) ? "" : throwable.getMessage();
            if (errMsg.length() > 160) {
                errMsg = errMsg.substring(0, 160);
            }
            String entry = now + " [" + tag + "] " + errName
                    + (errMsg.isEmpty() ? "" : (": " + ColgramSecurityPolicy.redactSensitiveLogs(errMsg)));
            synchronized (NON_FATAL_LOCK) {
                nonFatalRing[nonFatalHead] = entry;
                nonFatalHead = (nonFatalHead + 1) % NON_FATAL_RING_CAP;
                if (nonFatalCount < NON_FATAL_RING_CAP) {
                    nonFatalCount++;
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Returns an oldest-to-newest snapshot of recent non-fatal hook errors. */
    public static List<String> snapshotNonFatalRing() {
        synchronized (NON_FATAL_LOCK) {
            if (nonFatalCount == 0) return java.util.Collections.emptyList();
            List<String> out = new ArrayList<>(nonFatalCount);
            int start = (nonFatalHead - nonFatalCount + NON_FATAL_RING_CAP) % NON_FATAL_RING_CAP;
            for (int i = 0; i < nonFatalCount; i++) {
                String line = nonFatalRing[(start + i) % NON_FATAL_RING_CAP];
                if (line != null) out.add(line);
            }
            return out;
        }
    }

    public static int getNonFatalRingSize() {
        synchronized (NON_FATAL_LOCK) {
            return nonFatalCount;
        }
    }

    public static void clearNonFatalRingForTest() {
        synchronized (NON_FATAL_LOCK) {
            java.util.Arrays.fill(nonFatalRing, null);
            nonFatalHead = 0;
            nonFatalCount = 0;
        }
        nonFatalLastRecordedAtMs.clear();
    }
}
