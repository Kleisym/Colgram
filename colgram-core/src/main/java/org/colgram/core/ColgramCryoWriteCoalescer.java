package org.colgram.core;

import android.content.Context;
import android.os.Looper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * CryoWriteCoalescer (CG64) — Unified single-writer WAL transaction coalescer for {@code colgram_vault.db}
 * and background durability drain coordinator for CryoPrefs.
 *
 * All vault writes (anti-delete tombstones, dialog tombstones, text edits, media revisions,
 * media path backfills, collapsed spam, lazy shadow vault records, and peer profile snapshots)
 * flow through ONE idle-expiring background thread ({@code colgram-vault-writer}, 30s timeout)
 * and commit together inside a single {@code BEGIN IMMEDIATE ... COMMIT} WAL transaction:
 * <ul>
 *   <li>Immediate crash-safe tier (&lt;=500ms cool / &lt;=1000ms warm / &gt;=32 items):
 *       anti-delete tombstones, dialog deletes, text edits, media revisions, backfills, spam.</li>
 *   <li>Lazy piggyback tier (5s cool / 8s warm / 15s Cool-Lock / &gt;=128 items):
 *       shadow metadata records and peer profile snapshots ride in the SAME transaction whenever
 *       an immediate flush fires or the lazy deadline expires.</li>
 * </ul>
 */
public final class ColgramCryoWriteCoalescer {

    public static final String WRITER_THREAD_NAME = "colgram-vault-writer";
    public static final long WRITER_IDLE_TIMEOUT_SEC = 30L;

    public static final long IMMEDIATE_FLUSH_DELAY_COOL_MS = 500L;
    public static final long IMMEDIATE_FLUSH_DELAY_WARM_MS = 1_000L;
    public static final int IMMEDIATE_BATCH_THRESHOLD = 32;

    public static final long LAZY_FLUSH_DELAY_COOL_MS = 5_000L;
    public static final long LAZY_FLUSH_DELAY_WARM_MS = 8_000L;
    public static final long LAZY_FLUSH_DELAY_COOLLOCK_MS = 15_000L;
    public static final int LAZY_BATCH_THRESHOLD = 128;

    private static final int MAX_PENDING_IMMEDIATE = 4096;
    private static final int MAX_PENDING_SHADOWS = 1024;
    private static final int MAX_PENDING_PROFILES = ColgramHookHandler.LIVE_SNAPSHOT_CAP;

    private static final int IMMEDIATE_CHUNK_LIMIT = 512;
    private static final int SHADOW_CHUNK_LIMIT = 256;
    private static final int PROFILE_CHUNK_LIMIT = 512;
    private static final long BACKUP_DRAIN_TIMEOUT_MS = 5_000L;

    public static final class PendingDeleteMsg {
        public final int account;
        public final long dialogId;
        public final int messageId;
        public final long deletedAtMs;
        public final String livePath;

        public PendingDeleteMsg(int account, long dialogId, int messageId, long deletedAtMs, String livePath) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.deletedAtMs = deletedAtMs;
            this.livePath = livePath;
        }
    }

    public static final class PendingDeleteDlg {
        public final int account;
        public final long dialogId;
        public final String title;
        public final long deletedAtMs;

        public PendingDeleteDlg(int account, long dialogId, String title, long deletedAtMs) {
            this.account = account;
            this.dialogId = dialogId;
            this.title = title;
            this.deletedAtMs = deletedAtMs;
        }
    }

    public static final class PendingEdit {
        public final int account;
        public final long dialogId;
        public final int messageId;
        public final String prevText;
        public final String prevEntitiesJson;
        public final long editTimestampMs;

        public PendingEdit(int account, long dialogId, int messageId,
                           String prevText, String prevEntitiesJson, long editTimestampMs) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.prevText = prevText;
            this.prevEntitiesJson = prevEntitiesJson;
            this.editTimestampMs = editTimestampMs;
        }
    }

    public static final class PendingMediaRev {
        public final int account;
        public final long dialogId;
        public final int messageId;
        public final int mediaType;
        public final String localPath;
        public final String fileName;
        public final long fileSize;
        public final String mimeType;
        public final long remoteId;
        public final long capturedAtMs;
        public final String mediaTlB64;
        public final boolean incomingFileVerified;

        public PendingMediaRev(int account, long dialogId, int messageId, int mediaType,
                               String localPath, String fileName, long fileSize,
                               String mimeType, long remoteId, long capturedAtMs,
                               String mediaTlB64, boolean incomingFileVerified) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.mediaType = mediaType;
            this.localPath = localPath;
            this.fileName = fileName;
            this.fileSize = fileSize;
            this.mimeType = mimeType;
            this.remoteId = remoteId;
            this.capturedAtMs = capturedAtMs;
            this.mediaTlB64 = mediaTlB64;
            this.incomingFileVerified = incomingFileVerified;
        }
    }

    public static final class PendingMediaBackfill {
        public final int account;
        public final long dialogId;
        public final int messageId;
        public final long remoteId;
        public final String localPath;
        public final long fileSize;

        public PendingMediaBackfill(int account, long dialogId, int messageId,
                                    long remoteId, String localPath, long fileSize) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.remoteId = remoteId;
            this.localPath = localPath;
            this.fileSize = fileSize;
        }
    }

    public static final class PendingSpam {
        public final int account;
        public final long dialogId;
        public final int messageId;
        public final long senderId;
        public final String reason;
        public final long collapsedAtMs;

        public PendingSpam(int account, long dialogId, int messageId,
                           long senderId, String reason, long collapsedAtMs) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.senderId = senderId;
            this.reason = reason;
            this.collapsedAtMs = collapsedAtMs;
        }
    }

    private static final Object QUEUE_LOCK = new Object();
    private static final Object EXEC_LOCK = new Object();

    private static final LinkedHashMap<String, PendingDeleteMsg> pendingDeleteMsgs = new LinkedHashMap<>(64);
    private static final LinkedHashMap<String, PendingDeleteDlg> pendingDeleteDlgs = new LinkedHashMap<>(16);
    private static final ArrayList<PendingEdit> pendingEdits = new ArrayList<>(32);
    private static final ArrayList<PendingMediaRev> pendingMediaRevs = new ArrayList<>(16);
    private static final ArrayList<PendingMediaBackfill> pendingMediaBackfills = new ArrayList<>(16);
    private static final LinkedHashMap<String, PendingSpam> pendingSpams = new LinkedHashMap<>(32);
    private static final LinkedHashMap<String, ColgramDatabase.ShadowMessageRecord> pendingShadows =
            new LinkedHashMap<>(128);
    private static final LinkedHashMap<String, ColgramDatabase.ProfileSnapshot> pendingProfiles =
            new LinkedHashMap<>(128);

    private static volatile Context appContextRef;
    private static volatile ScheduledThreadPoolExecutor writerExecutor;
    private static volatile Thread writerThreadRef;

    private static ScheduledFuture<?> scheduledFlushFuture;
    private static long scheduledDeadlineMs = Long.MAX_VALUE;
    private static boolean flushRunning = false;

    private ColgramCryoWriteCoalescer() {}

    public static void bindContext(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            appContextRef = app != null ? app : ctx;
        }
    }

    private static ScheduledThreadPoolExecutor getWriterExecutor() {
        ScheduledThreadPoolExecutor ex = writerExecutor;
        if (ex != null && !ex.isShutdown()) {
            return ex;
        }
        synchronized (EXEC_LOCK) {
            ex = writerExecutor;
            if (ex == null || ex.isShutdown()) {
                ScheduledThreadPoolExecutor created = new ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(() -> {
                        writerThreadRef = Thread.currentThread();
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        try {
                            r.run();
                        } finally {
                            if (writerThreadRef == Thread.currentThread()) {
                                writerThreadRef = null;
                            }
                        }
                    }, WRITER_THREAD_NAME);
                    t.setDaemon(true);
                    return t;
                });
                created.setKeepAliveTime(WRITER_IDLE_TIMEOUT_SEC, TimeUnit.SECONDS);
                created.allowCoreThreadTimeOut(true);
                created.setRemoveOnCancelPolicy(true);
                writerExecutor = created;
                ex = created;
            }
            return ex;
        }
    }

    private static boolean isOnWriterThread() {
        Thread wt = writerThreadRef;
        return wt != null && wt == Thread.currentThread();
    }

    private static boolean isMainThreadSafe() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && Looper.myLooper() == main;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isCoolLockOrUltraEco(Context ctx) {
        try {
            if (ColgramOptimizer.getEcoMode() == ColgramOptimizer.ECO_ULTRA) return true;
        } catch (Throwable ignored) {}
        if (ctx == null) return false;
        try {
            return ColgramPowerGuard.isCoolLockActive(ctx)
                    || !ColgramPowerGuard.isScreenInteractive(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isWarmOrThrottled(Context ctx) {
        if (ctx == null) return false;
        try {
            return ColgramPowerGuard.isThermalThrottled(ctx)
                    || ColgramPowerGuard.isCoolLockActive(ctx)
                    || ColgramPowerGuard.isPowerSaveMode(ctx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static long resolveImmediateFlushDelayMs(Context ctx) {
        return isWarmOrThrottled(ctx) ? IMMEDIATE_FLUSH_DELAY_WARM_MS : IMMEDIATE_FLUSH_DELAY_COOL_MS;
    }

    public static long resolveLazyFlushDelayMs(Context ctx) {
        if (isCoolLockOrUltraEco(ctx)) return LAZY_FLUSH_DELAY_COOLLOCK_MS;
        if (isWarmOrThrottled(ctx)) return LAZY_FLUSH_DELAY_WARM_MS;
        return LAZY_FLUSH_DELAY_COOL_MS;
    }

    private static int immediateCountLocked() {
        return pendingDeleteMsgs.size()
                + pendingDeleteDlgs.size()
                + pendingEdits.size()
                + pendingMediaRevs.size()
                + pendingMediaBackfills.size()
                + pendingSpams.size();
    }

    private static int lazyCountLocked() {
        return pendingShadows.size() + pendingProfiles.size();
    }

    private static void scheduleFlushLocked(long delayMs) {
        long safeDelay = Math.max(0L, delayMs);
        long now = System.currentTimeMillis();
        long targetDeadline = now + safeDelay;
        if (scheduledFlushFuture != null && !scheduledFlushFuture.isDone()) {
            if (targetDeadline >= scheduledDeadlineMs) {
                return;
            }
            scheduledFlushFuture.cancel(false);
            scheduledFlushFuture = null;
            scheduledDeadlineMs = Long.MAX_VALUE;
        }
        try {
            ScheduledThreadPoolExecutor exec = getWriterExecutor();
            scheduledDeadlineMs = targetDeadline;
            if (safeDelay == 0L) {
                scheduledFlushFuture = exec.schedule(
                        ColgramCryoWriteCoalescer::runScheduledFlushOnWriter, 0L, TimeUnit.MILLISECONDS);
            } else {
                scheduledFlushFuture = exec.schedule(
                        ColgramCryoWriteCoalescer::runScheduledFlushOnWriter, safeDelay, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable t) {
            scheduledFlushFuture = null;
            scheduledDeadlineMs = Long.MAX_VALUE;
            ColgramCrashGuard.recordNonFatal("cryo_coalescer_sched", t);
        }
    }

    // --- Immediate Crash-Safe Tier Enqueue APIs ---

    public static void enqueueDeleteMsg(Context ctx, int acc, long dialogId, int messageId,
                                        String livePath, Supplier<String> spoolFallback) {
        bindContext(ctx);
        String key = acc + ":" + dialogId + ":" + messageId;
        boolean overflow = false;
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() >= MAX_PENDING_IMMEDIATE && !pendingDeleteMsgs.containsKey(key)) {
                overflow = true;
            } else {
                PendingDeleteMsg existing = pendingDeleteMsgs.get(key);
                String mergedPath = (livePath != null && !livePath.isEmpty())
                        ? livePath : (existing != null ? existing.livePath : null);
                pendingDeleteMsgs.put(key, new PendingDeleteMsg(
                        acc, dialogId, messageId, System.currentTimeMillis(), mergedPath));
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
        if (overflow && spoolFallback != null) {
            ColgramHookHandler.enqueueSpoolSupplierFromCoalescer(spoolFallback);
        }
    }

    public static void enqueueDeleteBatch(Context ctx, int acc, long dialogId,
                                          List<Integer> messageIds, String[] livePaths,
                                          Supplier<String> spoolFallback) {
        if (messageIds == null || messageIds.isEmpty()) return;
        bindContext(ctx);
        long now = System.currentTimeMillis();
        boolean overflow = false;
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() + messageIds.size() > MAX_PENDING_IMMEDIATE) {
                overflow = true;
            } else {
                for (int i = 0, n = messageIds.size(); i < n; i++) {
                    Integer midObj = messageIds.get(i);
                    if (midObj == null) continue;
                    int mid = midObj.intValue();
                    String lp = (livePaths != null && i < livePaths.length) ? livePaths[i] : null;
                    String key = acc + ":" + dialogId + ":" + mid;
                    PendingDeleteMsg existing = pendingDeleteMsgs.get(key);
                    String mergedPath = (lp != null && !lp.isEmpty())
                            ? lp : (existing != null ? existing.livePath : null);
                    pendingDeleteMsgs.put(key, new PendingDeleteMsg(acc, dialogId, mid, now, mergedPath));
                }
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
        if (overflow && spoolFallback != null) {
            ColgramHookHandler.enqueueSpoolSupplierFromCoalescer(spoolFallback);
        }
    }

    public static void enqueueDeleteDialog(Context ctx, int acc, long dialogId, String title,
                                           Supplier<String> spoolFallback) {
        bindContext(ctx);
        String key = acc + ":" + dialogId;
        boolean overflow = false;
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() >= MAX_PENDING_IMMEDIATE && !pendingDeleteDlgs.containsKey(key)) {
                overflow = true;
            } else {
                pendingDeleteDlgs.put(key, new PendingDeleteDlg(acc, dialogId, title, System.currentTimeMillis()));
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
        if (overflow && spoolFallback != null) {
            ColgramHookHandler.enqueueSpoolSupplierFromCoalescer(spoolFallback);
        }
    }

    public static void enqueueMessageEdit(Context ctx, int acc, long dialogId, int messageId,
                                          String prevText, String prevEntitiesJson, long editTimestampMs,
                                          Supplier<String> spoolFallback) {
        bindContext(ctx);
        boolean overflow = false;
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() >= MAX_PENDING_IMMEDIATE) {
                overflow = true;
            } else {
                pendingEdits.add(new PendingEdit(acc, dialogId, messageId, prevText, prevEntitiesJson, editTimestampMs));
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
        if (overflow && spoolFallback != null) {
            ColgramHookHandler.enqueueSpoolSupplierFromCoalescer(spoolFallback);
        }
    }

    public static void enqueueMediaRevision(Context ctx, int acc, long dialogId, int messageId, int mediaType,
                                            String localPath, String fileName, long fileSize,
                                            String mimeType, long remoteId, long capturedAtMs,
                                            String mediaTlB64, boolean incomingFileVerified,
                                            Supplier<String> spoolFallback) {
        bindContext(ctx);
        boolean overflow = false;
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() >= MAX_PENDING_IMMEDIATE) {
                overflow = true;
            } else {
                pendingMediaRevs.add(new PendingMediaRev(
                        acc, dialogId, messageId, mediaType, localPath, fileName,
                        fileSize, mimeType, remoteId, capturedAtMs, mediaTlB64, incomingFileVerified));
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
        if (overflow && spoolFallback != null) {
            ColgramHookHandler.enqueueSpoolSupplierFromCoalescer(spoolFallback);
        }
    }

    public static void enqueueMediaPathBackfill(Context ctx, int acc, long dialogId, int messageId,
                                                long remoteId, String localPath, long fileSize) {
        bindContext(ctx);
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() < MAX_PENDING_IMMEDIATE) {
                pendingMediaBackfills.add(new PendingMediaBackfill(
                        acc, dialogId, messageId, remoteId, localPath, fileSize));
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
    }

    public static void enqueueCollapsedSpam(Context ctx, int acc, long dialogId, int messageId,
                                            long senderId, String reason) {
        bindContext(ctx);
        String key = acc + ":" + dialogId + ":" + messageId;
        synchronized (QUEUE_LOCK) {
            if (immediateCountLocked() < MAX_PENDING_IMMEDIATE || pendingSpams.containsKey(key)) {
                pendingSpams.put(key, new PendingSpam(
                        acc, dialogId, messageId, senderId, reason, System.currentTimeMillis()));
                long delay = immediateCountLocked() >= IMMEDIATE_BATCH_THRESHOLD
                        ? 0L : resolveImmediateFlushDelayMs(appContextRef);
                scheduleFlushLocked(delay);
            }
        }
    }

    // --- Lazy Piggyback Tier Enqueue APIs ---

    public static void enqueueShadowRecord(Context ctx, ColgramDatabase.ShadowMessageRecord rec) {
        if (rec == null) return;
        bindContext(ctx);
        synchronized (QUEUE_LOCK) {
            mergeShadowLocked(rec);
            long delay = lazyCountLocked() >= LAZY_BATCH_THRESHOLD
                    ? 0L : resolveLazyFlushDelayMs(appContextRef);
            scheduleFlushLocked(delay);
        }
    }

    public static void enqueueShadowBatch(Context ctx, List<ColgramDatabase.ShadowMessageRecord> batch) {
        if (batch == null || batch.isEmpty()) return;
        bindContext(ctx);
        synchronized (QUEUE_LOCK) {
            for (int i = 0, n = batch.size(); i < n; i++) {
                ColgramDatabase.ShadowMessageRecord rec = batch.get(i);
                if (rec != null) {
                    mergeShadowLocked(rec);
                }
            }
            long delay = lazyCountLocked() >= LAZY_BATCH_THRESHOLD
                    ? 0L : resolveLazyFlushDelayMs(appContextRef);
            scheduleFlushLocked(delay);
        }
    }

    private static void mergeShadowLocked(ColgramDatabase.ShadowMessageRecord rec) {
        String key = rec.account + ":" + rec.dialogId + ":" + rec.messageId;
        if (pendingShadows.size() >= MAX_PENDING_SHADOWS && !pendingShadows.containsKey(key)) {
            return;
        }
        ColgramDatabase.ShadowMessageRecord existing = pendingShadows.get(key);
        if (existing != null) {
            boolean incomingHasPreview = rec.previewPath != null && !rec.previewPath.isEmpty();
            boolean existingHasPreview = existing.previewPath != null && !existing.previewPath.isEmpty();
            if (!incomingHasPreview && existingHasPreview) {
                pendingShadows.put(key, new ColgramDatabase.ShadowMessageRecord(
                        rec.account, rec.dialogId, rec.messageId, rec.senderId, rec.dateSec,
                        rec.mediaType, rec.mediaSize, rec.metaJson, existing.previewPath,
                        rec.dehydrated || existing.dehydrated, rec.capturedAtMs));
                return;
            }
        }
        pendingShadows.put(key, rec);
    }

    public static void enqueueProfileSnapshot(Context ctx, int acc, long peerId,
                                              String name, String username, String about,
                                              long photoId, long capturedAtMs) {
        bindContext(ctx);
        String key = acc + ":" + peerId;
        synchronized (QUEUE_LOCK) {
            if (pendingProfiles.size() < MAX_PENDING_PROFILES || pendingProfiles.containsKey(key)) {
                ColgramDatabase.ProfileSnapshot existing = pendingProfiles.get(key);
                if (existing == null) {
                    pendingProfiles.put(key, new ColgramDatabase.ProfileSnapshot(
                            acc, peerId, name, username, about, photoId, capturedAtMs));
                } else {
                    String mName = name != null ? name : existing.name;
                    String mUser = username != null ? username : existing.username;
                    String mAbout = about != null ? about : existing.about;
                    long mPhoto = photoId >= 0L ? photoId : existing.photoId;
                    pendingProfiles.put(key, new ColgramDatabase.ProfileSnapshot(
                            acc, peerId, mName, mUser, mAbout, mPhoto, capturedAtMs));
                }
            }
            long delay = lazyCountLocked() >= LAZY_BATCH_THRESHOLD
                    ? 0L : resolveLazyFlushDelayMs(appContextRef);
            scheduleFlushLocked(delay);
        }
    }

    // --- Cancellation Hooks (prevent stale queued writes from re-adding purged/unmarked items) ---

    public static void cancelPendingDeleteMsg(int acc, long dialogId, int messageId) {
        String key = acc + ":" + dialogId + ":" + messageId;
        synchronized (QUEUE_LOCK) {
            pendingDeleteMsgs.remove(key);
        }
    }

    public static void cancelPendingMessages(int acc, long dialogId, Collection<Integer> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return;
        synchronized (QUEUE_LOCK) {
            for (Integer id : messageIds) {
                if (id == null || id == 0) continue;
                String key = acc + ":" + dialogId + ":" + id;
                pendingDeleteMsgs.remove(key);
                pendingSpams.remove(key);
                pendingShadows.remove(key);
            }
        }
    }

    public static void cancelPendingDeleteDialog(int acc, long dialogId) {
        String key = acc + ":" + dialogId;
        synchronized (QUEUE_LOCK) {
            pendingDeleteDlgs.remove(key);
        }
    }

    public static void cancelAllPendingCollapsedSpam() {
        synchronized (QUEUE_LOCK) {
            pendingSpams.clear();
        }
    }

    public static void cancelAllPendingCollapsedSpam(int acc) {
        String prefix = acc + ":";
        synchronized (QUEUE_LOCK) {
            pendingSpams.keySet().removeIf(k -> k != null && k.startsWith(prefix));
        }
    }

    /** Serializes direct SQLite maintenance/delete/unmark ops onto the single vault writer thread. */
    public static void executeOnWriter(Runnable task) {
        if (task == null) return;
        try {
            getWriterExecutor().execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    ColgramCrashGuard.recordNonFatal("cryo_writer_task", t);
                }
            });
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("cryo_writer_submit", t);
        }
    }

    // --- Core Single-Transaction Flush Loop ---

    private static void runScheduledFlushOnWriter() {
        synchronized (QUEUE_LOCK) {
            scheduledFlushFuture = null;
            scheduledDeadlineMs = Long.MAX_VALUE;
            if (flushRunning) {
                return;
            }
            flushRunning = true;
        }
        try {
            drainOneBatchInternal(appContextRef);
        } finally {
            synchronized (QUEUE_LOCK) {
                flushRunning = false;
                int imm = immediateCountLocked();
                int lazy = lazyCountLocked();
                if (imm > 0) {
                    long nextDelay = imm >= IMMEDIATE_BATCH_THRESHOLD ? 0L : 50L;
                    scheduleFlushLocked(nextDelay);
                } else if (lazy > 0) {
                    long nextDelay = lazy >= LAZY_BATCH_THRESHOLD ? 25L : resolveLazyFlushDelayMs(appContextRef);
                    scheduleFlushLocked(nextDelay);
                }
            }
        }
    }

    private static int drainOneBatchInternal(Context ctx) {
        ArrayList<PendingDeleteMsg> delMsgs = null;
        ArrayList<PendingDeleteDlg> delDlgs = null;
        ArrayList<PendingEdit> edits = null;
        ArrayList<PendingMediaRev> mediaRevs = null;
        ArrayList<PendingMediaBackfill> mediaBackfills = null;
        ArrayList<PendingSpam> spams = null;
        ArrayList<ColgramDatabase.ShadowMessageRecord> shadows = null;
        ArrayList<ColgramDatabase.ProfileSnapshot> profiles = null;

        synchronized (QUEUE_LOCK) {
            if (!pendingDeleteMsgs.isEmpty()) {
                delMsgs = drainMapChunkLocked(pendingDeleteMsgs, IMMEDIATE_CHUNK_LIMIT);
            }
            if (!pendingDeleteDlgs.isEmpty()) {
                delDlgs = drainMapChunkLocked(pendingDeleteDlgs, IMMEDIATE_CHUNK_LIMIT);
            }
            if (!pendingEdits.isEmpty()) {
                edits = drainListChunkLocked(pendingEdits, IMMEDIATE_CHUNK_LIMIT);
            }
            if (!pendingMediaRevs.isEmpty()) {
                mediaRevs = drainListChunkLocked(pendingMediaRevs, IMMEDIATE_CHUNK_LIMIT);
            }
            if (!pendingMediaBackfills.isEmpty()) {
                mediaBackfills = drainListChunkLocked(pendingMediaBackfills, IMMEDIATE_CHUNK_LIMIT);
            }
            if (!pendingSpams.isEmpty()) {
                spams = drainMapChunkLocked(pendingSpams, IMMEDIATE_CHUNK_LIMIT);
            }
            // Lazy piggyback tier rides along in the exact same WAL transaction!
            if (!pendingShadows.isEmpty()) {
                shadows = drainMapChunkLocked(pendingShadows, SHADOW_CHUNK_LIMIT);
            }
            if (!pendingProfiles.isEmpty()) {
                profiles = drainMapChunkLocked(pendingProfiles, PROFILE_CHUNK_LIMIT);
            }
        }

        int totalDrained = sizeOf(delMsgs) + sizeOf(delDlgs) + sizeOf(edits) + sizeOf(mediaRevs)
                + sizeOf(mediaBackfills) + sizeOf(spams) + sizeOf(shadows) + sizeOf(profiles);
        if (totalDrained == 0) {
            return 0;
        }

        // Dispatch pure-JVM test sinks when registered (preserving CG48/shadow tests without Android SQLite).
        Consumer<List<ColgramDatabase.ProfileSnapshot>> profSink = ColgramHookHandler.getProfileBatchSinkForCoalescer();
        if (profSink != null && profiles != null && !profiles.isEmpty()) {
            try {
                profSink.accept(profiles);
            } catch (Throwable ignored) {}
            profiles = null;
        }
        Consumer<List<ColgramDatabase.ShadowMessageRecord>> shadowSink = ColgramHookHandler.getShadowBatchSinkForCoalescer();
        if (shadowSink != null && shadows != null && !shadows.isEmpty()) {
            try {
                shadowSink.accept(shadows);
            } catch (Throwable ignored) {}
            shadows = null;
        }

        // Filter out any delete tombstones that were force-purged while queued.
        if (delMsgs != null && !delMsgs.isEmpty()) {
            ArrayList<PendingDeleteMsg> filtered = new ArrayList<>(delMsgs.size());
            for (int i = 0, n = delMsgs.size(); i < n; i++) {
                PendingDeleteMsg item = delMsgs.get(i);
                if (item != null && !ColgramHookHandler.isForcePurged(item.account, item.dialogId, item.messageId)) {
                    filtered.add(item);
                }
            }
            delMsgs = filtered.isEmpty() ? null : filtered;
        }

        boolean hasDbWork = sizeOf(delMsgs) + sizeOf(delDlgs) + sizeOf(edits) + sizeOf(mediaRevs)
                + sizeOf(mediaBackfills) + sizeOf(spams) + sizeOf(shadows) + sizeOf(profiles) > 0;

        Context resolvedCtx = ctx != null ? ctx : appContextRef;
        if (hasDbWork && resolvedCtx != null) {
            ColgramDatabase db = null;
            try {
                db = ColgramDatabase.getInstance(resolvedCtx);
            } catch (Throwable ignored) {}
            if (db != null) {
                try {
                    db.flushCoalescedVaultBatch(
                            delMsgs, delDlgs, edits, mediaRevs, mediaBackfills, spams, shadows, profiles);
                } catch (Throwable t) {
                    ColgramCrashGuard.recordNonFatal("cryo_vault_flush_batch", t);
                }
                // Post-commit Anti-Delete media pinning (grouped per account+dialog for bulk IN queries).
                if (delMsgs != null && !delMsgs.isEmpty()) {
                    promoteCommittedDeletesGrouped(resolvedCtx, db, delMsgs);
                }
                if (delDlgs != null && !delDlgs.isEmpty()) {
                    for (int i = 0, n = delDlgs.size(); i < n; i++) {
                        PendingDeleteDlg d = delDlgs.get(i);
                        if (d != null) {
                            try {
                                ColgramInfiniteStorage.promotePinnedDialogToPermanent(resolvedCtx, d.account, d.dialogId);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        }
        return totalDrained;
    }

    private static void promoteCommittedDeletesGrouped(Context ctx, ColgramDatabase db, List<PendingDeleteMsg> delMsgs) {
        if (delMsgs == null || delMsgs.isEmpty()) return;
        if (delMsgs.size() == 1) {
            PendingDeleteMsg m = delMsgs.get(0);
            ColgramHookHandler.promoteDeletedMessagesMediaFromCoalescer(
                    ctx, db, m.account, m.dialogId,
                    Collections.singletonList(m.messageId),
                    new String[]{m.livePath});
            return;
        }
        LinkedHashMap<String, ArrayList<PendingDeleteMsg>> grouped = new LinkedHashMap<>();
        for (int i = 0, n = delMsgs.size(); i < n; i++) {
            PendingDeleteMsg m = delMsgs.get(i);
            String gk = m.account + ":" + m.dialogId;
            grouped.computeIfAbsent(gk, k -> new ArrayList<>(4)).add(m);
        }
        for (ArrayList<PendingDeleteMsg> grp : grouped.values()) {
            PendingDeleteMsg first = grp.get(0);
            ArrayList<Integer> ids = new ArrayList<>(grp.size());
            String[] paths = new String[grp.size()];
            for (int i = 0, n = grp.size(); i < n; i++) {
                PendingDeleteMsg item = grp.get(i);
                ids.add(item.messageId);
                paths[i] = item.livePath;
            }
            ColgramHookHandler.promoteDeletedMessagesMediaFromCoalescer(
                    ctx, db, first.account, first.dialogId, ids, paths);
        }
    }

    private static <V> ArrayList<V> drainMapChunkLocked(LinkedHashMap<String, V> map, int limit) {
        int take = Math.min(limit, map.size());
        ArrayList<V> out = new ArrayList<>(take);
        Iterator<Map.Entry<String, V>> it = map.entrySet().iterator();
        while (it.hasNext() && out.size() < take) {
            Map.Entry<String, V> e = it.next();
            out.add(e.getValue());
            it.remove();
        }
        return out;
    }

    private static <V> ArrayList<V> drainListChunkLocked(ArrayList<V> list, int limit) {
        if (list.size() <= limit) {
            ArrayList<V> out = new ArrayList<>(list);
            list.clear();
            return out;
        }
        ArrayList<V> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            out.add(list.get(i));
        }
        list.subList(0, limit).clear();
        return out;
    }

    private static int sizeOf(List<?> list) {
        return list == null ? 0 : list.size();
    }

    private static void drainAllPendingVaultSync(Context ctx) {
        int guard = 0;
        while (guard++ < 128) {
            int n = drainOneBatchInternal(ctx);
            if (n <= 0) break;
        }
    }

    private static void flushAllDirtyCryoPrefs(Context ctx) {
        try { ColgramLocalReadStore.flushNow(); } catch (Throwable ignored) {}
        try {
            if (ctx != null) {
                ColgramObservedPresenceStore.flushNow(ctx);
            }
        } catch (Throwable ignored) {}
        try { ColgramTrafficSaver.flushStatsNow(); } catch (Throwable ignored) {}
        try { ColgramConfig.flushDefenderStatsNow(); } catch (Throwable ignored) {}
        try { ColgramInfiniteStorage.flushPinsIfDirty(); } catch (Throwable ignored) {}
        try { ColgramStorageIndex.flushNow(); } catch (Throwable ignored) {}
    }

    /**
     * Background durability drain triggered from {@code ColgramUiBridge.onActivityStopped} and
     * {@code ComponentCallbacks2.onTrimMemory(TRIM_MEMORY_UI_HIDDEN)}. Runs strictly off the UI thread.
     */
    public static void drainAllBackgroundAsync(Context ctx) {
        bindContext(ctx);
        final Context resolved = ctx != null ? (ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx)
                : appContextRef;
        executeOnWriter(() -> {
            drainAllPendingVaultSync(resolved);
            flushAllDirtyCryoPrefs(resolved);
        });
    }

    /**
     * Synchronous pre-backup durability drain invoked off-UI by {@link ColgramPersistentBackup}
     * before checkpointing {@code colgram_vault.db} and snapshotting SharedPreferences.
     */
    public static void drainForBackupSync(Context ctx) {
        bindContext(ctx);
        final Context resolved = ctx != null ? (ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx)
                : appContextRef;
        if (isMainThreadSafe()) {
            drainAllBackgroundAsync(resolved);
            return;
        }
        if (isOnWriterThread()) {
            drainAllPendingVaultSync(resolved);
            flushAllDirtyCryoPrefs(resolved);
            return;
        }
        try {
            Future<?> fut = getWriterExecutor().submit(() -> {
                drainAllPendingVaultSync(resolved);
                flushAllDirtyCryoPrefs(resolved);
            });
            fut.get(BACKUP_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        }
    }

    // --- Test Inspection & Deterministic Drain Helpers ---

    static int getPendingProfileCount() {
        synchronized (QUEUE_LOCK) {
            return pendingProfiles.size();
        }
    }

    static int getPendingShadowCount() {
        synchronized (QUEUE_LOCK) {
            return pendingShadows.size();
        }
    }

    static int getPendingImmediateCountForTest() {
        synchronized (QUEUE_LOCK) {
            return immediateCountLocked();
        }
    }

    static int flushProfilesSyncForTest() {
        int total = 0;
        int guard = 0;
        while (guard++ < 128) {
            ArrayList<ColgramDatabase.ProfileSnapshot> batch;
            synchronized (QUEUE_LOCK) {
                if (pendingProfiles.isEmpty()) break;
                batch = drainMapChunkLocked(pendingProfiles, PROFILE_CHUNK_LIMIT);
            }
            if (batch.isEmpty()) break;
            Consumer<List<ColgramDatabase.ProfileSnapshot>> sink = ColgramHookHandler.getProfileBatchSinkForCoalescer();
            if (sink != null) {
                try { sink.accept(batch); } catch (Throwable ignored) {}
            } else if (appContextRef != null) {
                try { ColgramDatabase.getInstance(appContextRef).recordPeerProfileSnapshotsBatch(batch); } catch (Throwable ignored) {}
            }
            total += batch.size();
        }
        return total;
    }

    static int flushShadowsSyncForTest() {
        int total = 0;
        int guard = 0;
        while (guard++ < 128) {
            ArrayList<ColgramDatabase.ShadowMessageRecord> batch;
            synchronized (QUEUE_LOCK) {
                if (pendingShadows.isEmpty()) break;
                batch = drainMapChunkLocked(pendingShadows, SHADOW_CHUNK_LIMIT);
            }
            if (batch.isEmpty()) break;
            Consumer<List<ColgramDatabase.ShadowMessageRecord>> sink = ColgramHookHandler.getShadowBatchSinkForCoalescer();
            if (sink != null) {
                try { sink.accept(batch); } catch (Throwable ignored) {}
            } else if (appContextRef != null) {
                try { ColgramDatabase.getInstance(appContextRef).upsertShadowMessagesBatch(batch); } catch (Throwable ignored) {}
            }
            total += batch.size();
        }
        return total;
    }

    static void drainAllSyncForTest() {
        drainAllPendingVaultSync(appContextRef);
    }

    static void clearAllForTest() {
        synchronized (QUEUE_LOCK) {
            if (scheduledFlushFuture != null) {
                scheduledFlushFuture.cancel(false);
                scheduledFlushFuture = null;
            }
            scheduledDeadlineMs = Long.MAX_VALUE;
            pendingDeleteMsgs.clear();
            pendingDeleteDlgs.clear();
            pendingEdits.clear();
            pendingMediaRevs.clear();
            pendingMediaBackfills.clear();
            pendingSpams.clear();
            pendingShadows.clear();
            pendingProfiles.clear();
        }
    }
}
