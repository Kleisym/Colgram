package org.colgram.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CG48 startup "Обновление..." no-freeze / no-ANR / no-livelock regression tests (pure JVM):
 *  1. recordPeerProfileSnapshot: 5,000 distinct peers hammer returns <500ms, zero sync caller spool,
 *     coalesced into batched flushes on colgram-edit-history without losing dedup/inheritance.
 *  2. editHistoryExecutor & mediaCopyExecutor overflow rejection: strictly non-blocking (<5ms per reject,
 *     zero 15ms offer() spin, zero sync caller spool writes).
 *  3. ColgramDatabase: PRAGMA busy_timeout=500, 3-attempt retry cap (<=1650ms worst-case),
 *     latestProfileCache cap >= 10_000, shadowPreviewInFlight deduplication, and bulk IN (...) queries.
 *  4. ColgramStorageIndex: debounced async flush under burst / large index + explicit flushNow() reload.
 *  5. ColgramBotSync: cached EntityMeta reflection + zero-JSONObject serializeTlEntitiesToJsonString.
 *  6. ColgramDpiBypass: aligned non-system-wide CallListener cap (64) <= total burst worker capacity (96).
 */
public final class ColgramCg48StartupNoFreezeTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg48StartupNoFreezeTest FAILED: " + msg);
        }
        checks++;
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRec(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // Synthetic TLRPC.MessageEntity classes for pure-JVM EntityMeta cache verification
    public static final class TL_messageEntityBold {
        public int offset;
        public int length;
        public TL_messageEntityBold(int offset, int length) { this.offset = offset; this.length = length; }
    }

    public static final class TL_messageEntityItalic {
        public int offset;
        public int length;
        public TL_messageEntityItalic(int offset, int length) { this.offset = offset; this.length = length; }
    }

    public static final class TL_messageEntityCustomEmoji {
        public int offset;
        public int length;
        public long document_id;
        public TL_messageEntityCustomEmoji(int offset, int length, long docId) {
            this.offset = offset; this.length = length; this.document_id = docId;
        }
    }

    public static final class TL_messageEntityPre {
        public int offset;
        public int length;
        public String language;
        public TL_messageEntityPre(int offset, int length, String lang) {
            this.offset = offset; this.length = length; this.language = lang;
        }
    }

    public static final class TL_messageEntityTextUrl {
        public int offset;
        public int length;
        public String url;
        public TL_messageEntityTextUrl(int offset, int length, String url) {
            this.offset = offset; this.length = length; this.url = url;
        }
    }

    public static final class TL_messageEntityBlockquote {
        public int offset;
        public int length;
        public boolean collapsed;
        public TL_messageEntityBlockquote(int offset, int length, boolean collapsed) {
            this.offset = offset; this.length = length; this.collapsed = collapsed;
        }
    }

    public static final class TL_messageEntityMentionName {
        public int offset;
        public int length;
        public long user_id;
        public TL_messageEntityMentionName(int offset, int length, long uid) {
            this.offset = offset; this.length = length; this.user_id = uid;
        }
    }

    public static final class SyntheticInputUser {
        public long user_id;
        public SyntheticInputUser(long uid) { this.user_id = uid; }
    }

    public static final class TL_inputMessageEntityMentionName {
        public int offset;
        public int length;
        public SyntheticInputUser user_id;
        public TL_inputMessageEntityMentionName(int offset, int length, long uid) {
            this.offset = offset; this.length = length; this.user_id = new SyntheticInputUser(uid);
        }
    }

    public static final class TL_messageEntityUnknown {
        public int offset = 0;
        public int length = 5;
    }

    private static void test1ProfileSnapshot5000PeersCoalescedNoFreeze() throws Exception {
        ColgramHookHandler.clearLiveCachesForTest();
        try {
            AtomicInteger batchCalls = new AtomicInteger(0);
            AtomicInteger totalFlushed = new AtomicInteger(0);
            Set<Long> seenPeerIds = ConcurrentHashMap.newKeySet();
            AtomicReference<String> flushWorkerThread = new AtomicReference<>();
            CountDownLatch firstBatchLatch = new CountDownLatch(1);

            ColgramHookHandler.setProfileBatchSinkForTest(batch -> {
                batchCalls.incrementAndGet();
                totalFlushed.addAndGet(batch.size());
                String tName = Thread.currentThread().getName();
                if (tName != null && tName.contains(ColgramCryoWriteCoalescer.WRITER_THREAD_NAME)) {
                    flushWorkerThread.compareAndSet(null, tName);
                }
                for (ColgramDatabase.ProfileSnapshot s : batch) {
                    seenPeerIds.add(s.peerId);
                }
                firstBatchLatch.countDown();
            });

            // 1a. Hammer 5,000 distinct peers on caller thread -> must return in <500ms, zero sync spool!
            long t0 = System.nanoTime();
            for (int i = 1; i <= 5000; i++) {
                ColgramHookHandler.recordPeerProfileSnapshot(
                        0, 100_000L + i, "Peer " + i, "user_" + i, null, 5000L + i);
            }
            // Immediate duplicate pass must be O(1) RAM no-op
            for (int i = 1; i <= 5000; i++) {
                ColgramHookHandler.recordPeerProfileSnapshot(
                        0, 100_000L + i, "Peer " + i, "user_" + i, null, 5000L + i);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(elapsedMs < 500L,
                    "5,000 distinct peers + 5,000 dupes must finish in <500ms, took " + elapsedMs + "ms");
            check(ColgramHookHandler.getSyncSpoolWritesCountForTest() == 0L,
                    "recordPeerProfileSnapshot must NEVER invoke sync appendSpoolLine on caller");

            // CG64: Background batch flush must fire automatically on unified colgram-vault-writer
            check(firstBatchLatch.await(3L, TimeUnit.SECONDS),
                    "Coalesced profile batch flush must fire automatically when >=128 dirty entries accumulate");
            check(flushWorkerThread.get() != null
                            && flushWorkerThread.get().contains(ColgramCryoWriteCoalescer.WRITER_THREAD_NAME),
                    "CG64: Async profile batch flush must run on colgram-vault-writer, got " + flushWorkerThread.get());

            // Drain any remaining chunks deterministically and verify every unique peer was coalesced
            ColgramHookHandler.flushPendingProfileSnapshotsSyncForTest();
            long deadline = System.currentTimeMillis() + 3000L;
            while (seenPeerIds.size() < 5000 && System.currentTimeMillis() < deadline) {
                ColgramHookHandler.flushPendingProfileSnapshotsSyncForTest();
                Thread.sleep(10L);
            }
            check(seenPeerIds.size() == 5000,
                    "All 5,000 distinct peers must be delivered via coalesced batches, got " + seenPeerIds.size());
            check(batchCalls.get() < 100,
                    "5,000 peers must coalesce into far fewer than 100 batch writes, got " + batchCalls.get());

            // 1b. Verify repeated updates to the same peer coalesce into latest merged snapshot
            ColgramHookHandler.clearLiveCachesForTest();
            List<ColgramDatabase.ProfileSnapshot> captured = Collections.synchronizedList(new ArrayList<>());
            ColgramHookHandler.setProfileBatchSinkForTest(captured::addAll);
            ColgramHookHandler.recordPeerProfileSnapshot(0, 999111L, "NameV1", "u1", null, 10L);
            ColgramHookHandler.recordPeerProfileSnapshot(0, 999111L, "NameV2", null, "BioV2", -1L);
            ColgramHookHandler.recordPeerProfileSnapshot(0, 999111L, "NameV3", "u3", null, 30L);
            check(ColgramHookHandler.getPendingProfileSnapshotCountForTest() == 1,
                    "3 rapid updates to the same peer must coalesce to 1 pending entry");
            int flushed = ColgramHookHandler.flushPendingProfileSnapshotsSyncForTest();
            check(flushed == 1 && captured.size() == 1,
                    "Coalesced flush must emit 1 merged snapshot, got " + captured.size());
            ColgramDatabase.ProfileSnapshot merged = captured.get(0);
            check("NameV3".equals(merged.name) && "u3".equals(merged.username)
                            && "BioV2".equals(merged.about) && merged.photoId == 30L,
                    "Coalesced snapshot must preserve merged fields");

            // 1c. Verify seedLiveProfileSnapshotsIfAbsent warms cache without overwriting fresher entry
            ColgramDatabase.ProfileHistoryEntry staleDb =
                    new ColgramDatabase.ProfileHistoryEntry(0, 999111L, "OldDbName", "old_u", "old_bio", 1L, 1000L);
            ColgramDatabase.ProfileHistoryEntry freshDb =
                    new ColgramDatabase.ProfileHistoryEntry(0, 999222L, "WarmDbName", "warm_u", "warm_bio", 2L, 2000L);
            java.util.Map<String, ColgramDatabase.ProfileHistoryEntry> seed = new java.util.HashMap<>();
            seed.put("0:999111", staleDb);
            seed.put("0:999222", freshDb);
            ColgramHookHandler.seedLiveProfileSnapshotsIfAbsent(seed);
            check("NameV3".equals(ColgramHookHandler.peekLiveProfileSnapshot(0, 999111L).name),
                    "seedLiveProfileSnapshotsIfAbsent must NOT overwrite fresher live entry");
            check("WarmDbName".equals(ColgramHookHandler.peekLiveProfileSnapshot(0, 999222L).name),
                    "seedLiveProfileSnapshotsIfAbsent must warm absent peer entry");
        } finally {
            ColgramHookHandler.clearLiveCachesForTest();
        }
    }

    private static void test2OverflowRejectionNonBlockingAndNoSyncSpool() throws Exception {
        ColgramHookHandler.clearLiveCachesForTest();
        File tmp = Files.createTempDirectory("cg48_overflow_").toFile();
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        ThreadPoolExecutor saturated = new ThreadPoolExecutor(
                1, 1, 5L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(1),
                r -> {
                    Thread t = new Thread(r, "cg48-test-saturated");
                    t.setDaemon(true);
                    return t;
                });
        try {
            ColgramHookHandler.setSpoolDirForTest(tmp);
            saturated.execute(() -> {
                workerStarted.countDown();
                try { blocker.await(5L, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            });
            check(workerStarted.await(2L, TimeUnit.SECONDS), "Saturated worker started");
            saturated.execute(() -> {}); // fills the 1-slot queue completely

            // Single edit overflow rejection must return immediately (<5ms), never blocking 15ms!
            long singleStartNs = System.nanoTime();
            ColgramHookHandler.invokeEditOverflowForTest(() -> {}, saturated);
            long singleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - singleStartNs);
            check(singleMs < 5L, "Single edit overflow rejection must return in <5ms, took " + singleMs + "ms");

            long singleMediaStartNs = System.nanoTime();
            ColgramHookHandler.invokeMediaCopyOverflowForTest(() -> {}, saturated);
            long singleMediaMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - singleMediaStartNs);
            check(singleMediaMs < 5L, "Single media overflow rejection must return in <5ms, took " + singleMediaMs + "ms");

            // 100 rapid rejections on both overflow handlers must complete far faster than 15ms * 100 = 1500ms!
            long burstStartNs = System.nanoTime();
            for (int i = 0; i < 100; i++) {
                ColgramHookHandler.invokeEditOverflowForTest(() -> {}, saturated);
                ColgramHookHandler.invokeMediaCopyOverflowForTest(() -> {}, saturated);
            }
            long burstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - burstStartNs);
            check(burstMs < 100L, "200 overflow rejections must return in <100ms (zero 15ms offer), took " + burstMs + "ms");
            check(ColgramHookHandler.getSyncSpoolWritesCountForTest() == 0L,
                    "Overflow rejection must NEVER perform sync caller appendSpoolLine");

            // Source contract: zero blocking offer(..., 15L, ...) in ColgramHookHandler.java
            File hhFile = new File("colgram-core/src/main/java/org/colgram/core/ColgramHookHandler.java");
            String hhSrc = new String(Files.readAllBytes(hhFile.toPath()), StandardCharsets.UTF_8);
            check(!hhSrc.contains("offer(task, 15L"),
                    "ColgramHookHandler must NOT contain blocking offer(task, 15L, ...)");
            check(hhSrc.contains("remainingCapacity() <= 0"),
                    "Overflow drains must check remainingCapacity() <= 0 before polling");
            check(hhSrc.contains("getShadowPreviewPathsBatch(") && hhSrc.contains("getMediaRevisionPathsBatch("),
                    "promoteDeletedMessagesMediaNow must use bulk IN (...) queries");
        } finally {
            blocker.countDown();
            saturated.shutdownNow();
            ColgramHookHandler.clearLiveCachesForTest();
            deleteRec(tmp);
        }
    }

    private static void test3DatabaseRetryCapShadowInFlightDedupAndContracts() throws Exception {
        check(ColgramDatabase.SQLITE_BUSY_TIMEOUT_MS == 500,
                "SQLITE_BUSY_TIMEOUT_MS must be 500ms");
        check(ColgramDatabase.MAX_DB_RETRY_ATTEMPTS == 3,
                "MAX_DB_RETRY_ATTEMPTS must be capped at 3");
        check(Arrays.equals(ColgramDatabase.DB_RETRY_BACKOFF_ACTIVE_MS, new long[]{15L, 40L, 100L}),
                "DB_RETRY_BACKOFF_ACTIVE_MS must be {15, 40, 100}");
        check(ColgramDatabase.worstCaseDbRetryCeilingMsForTest() <= 1650L,
                "Worst-case DB retry ceiling must be <=1650ms, got " + ColgramDatabase.worstCaseDbRetryCeilingMsForTest());
        check(ColgramDatabase.MAX_PROFILE_SNAPSHOT_CACHE_RAM >= ColgramHookHandler.LIVE_SNAPSHOT_CAP,
                "latestProfileCache cap must be >= LIVE_SNAPSHOT_CAP (10,000)");

        // Default schedule (null) must cap retries to 3 total attempts and complete quickly
        AtomicInteger attempts = new AtomicInteger(0);
        long t0 = System.nanoTime();
        boolean threw = false;
        try {
            ColgramDatabase.executeWithBackoffForTest(null, () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("database is locked (code 5)");
            });
        } catch (IllegalStateException expected) {
            threw = true;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(threw && attempts.get() == 3,
                "Default DB retry schedule must run strictly 3 attempts, got " + attempts.get());
        check(elapsedMs < 500L,
                "Default DB retry backoffs (15+40ms) must finish in <500ms, took " + elapsedMs + "ms");

        // shadowPreviewInFlight deduplication: 50 duplicate submits for same key dispatch strictly ONCE
        Set<String> inFlight = ConcurrentHashMap.newKeySet();
        AtomicInteger dispatchCount = new AtomicInteger(0);
        AtomicInteger runCount = new AtomicInteger(0);
        List<Runnable> queued = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            boolean accepted = ColgramDatabase.runDeduplicatedInFlight(
                    inFlight, "0:12345:77", r -> {
                        dispatchCount.incrementAndGet();
                        queued.add(r);
                        return Boolean.TRUE;
                    }, runCount::incrementAndGet);
            check(i == 0 ? accepted : !accepted, "Only first in-flight lookup for same key may dispatch");
        }
        check(dispatchCount.get() == 1 && inFlight.size() == 1,
                "50 duplicate requests must deduplicate to 1 dispatch, got " + dispatchCount.get());
        queued.get(0).run();
        check(runCount.get() == 1 && inFlight.isEmpty(),
                "Completing lookup must clear key from shadowPreviewInFlight");

        // Failed dispatcher must immediately clean up inFlight key (no permanent leak)
        boolean failed = ColgramDatabase.runDeduplicatedInFlight(
                inFlight, "0:12345:78", r -> Boolean.FALSE, runCount::incrementAndGet);
        check(!failed && inFlight.isEmpty(),
                "Failed dispatcher must immediately release shadowPreviewInFlight key");

        // Source contracts
        File dbFile = new File("colgram-core/src/main/java/org/colgram/core/ColgramDatabase.java");
        String dbSrc = new String(Files.readAllBytes(dbFile.toPath()), StandardCharsets.UTF_8);
        check(dbSrc.contains("PRAGMA busy_timeout=500"), "ColgramDatabase must set PRAGMA busy_timeout=500");
        check(!dbSrc.contains("PRAGMA busy_timeout=5000"), "ColgramDatabase must NOT retain busy_timeout=5000");
        check(dbSrc.contains("recordPeerProfileSnapshotsBatch("), "ColgramDatabase must expose batched profile writer");
        check(dbSrc.contains("shadowPreviewInFlight"), "ColgramDatabase must deduplicate with shadowPreviewInFlight");
    }

    private static void test4StorageIndexDebouncedFlushAndExplicitFlushNow() throws Exception {
        File tmp = Files.createTempDirectory("cg48_stor_idx_").toFile();
        try {
            ColgramStorageIndex.resetForTest();
            ColgramStorageIndex.init(tmp);

            // First small flush persists synchronously
            ColgramStorageIndex.recordEntry("/a/f0.jpg", 2000L, 1000L, 1L, "sha0", ColgramStorageIndex.STATE_COMPRESSED);
            ColgramStorageIndex.flush();
            check(ColgramStorageIndex.getDiskFlushCountForTest() == 1,
                    "First small flush must persist synchronously");

            // 50 rapid back-to-back recordEntry + flush() calls within 1500ms MUST coalesce (no 50 GZIP rewrites!)
            long t0 = System.nanoTime();
            for (int i = 1; i <= 50; i++) {
                ColgramStorageIndex.recordEntry("/a/f" + i + ".jpg", 2000L, 1000L, 10L + i,
                        "sha" + i, ColgramStorageIndex.STATE_COMPRESSED);
                ColgramStorageIndex.flush();
            }
            long burstMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            check(ColgramStorageIndex.getDiskFlushCountForTest() == 1,
                    "Rapid back-to-back flush() calls must debounce asynchronously, got disk flushes="
                            + ColgramStorageIndex.getDiskFlushCountForTest());
            check(burstMs < 100L, "50 debounced flush() calls must complete in <100ms, took " + burstMs + "ms");

            // Large index (>=1024 entries): flushNow() persists all synchronously and reloads cleanly
            for (int i = 51; i <= 1100; i++) {
                ColgramStorageIndex.recordEntry("/a/f" + i + ".jpg", 3000L, 1500L, 100L + i,
                        "sha" + i, ColgramStorageIndex.STATE_COMPRESSED);
            }
            ColgramStorageIndex.flushNow();
            check(ColgramStorageIndex.getDiskFlushCountForTest() == 2,
                    "Explicit flushNow() must persist synchronously");

            ColgramStorageIndex.resetForTest();
            ColgramStorageIndex.init(tmp);
            check(ColgramStorageIndex.size() == 1101,
                    "Reloaded index must contain all 1,101 entries, got " + ColgramStorageIndex.size());
        } finally {
            ColgramStorageIndex.resetForTest();
            deleteRec(tmp);
        }
    }

    private static void test5BotSyncEntityMetaCacheAndFastSerializer() {
        List<Object> sample = Arrays.asList(
                new TL_messageEntityBold(0, 4),
                new TL_messageEntityItalic(5, 3),
                new TL_messageEntityCustomEmoji(9, 2, 543210987654321L),
                new TL_messageEntityPre(12, 10, "java\"\\\n"),
                new TL_messageEntityTextUrl(23, 5, "https://example.com/a?x=1&y=\"2\""),
                new TL_messageEntityBlockquote(30, 8, false),
                new TL_messageEntityBlockquote(40, 8, true),
                new TL_messageEntityMentionName(50, 4, 777888L),
                new TL_inputMessageEntityMentionName(56, 4, 999000L),
                new TL_messageEntityUnknown(),
                new TL_messageEntityBold(-1, 4),
                new TL_messageEntityBold(0, 0)
        );
        String json = ColgramBotSync.serializeTlEntitiesToJsonString(sample);
        check(json != null && json.startsWith("[") && json.endsWith("]"),
                "serializeTlEntitiesToJsonString must emit valid JSON array");
        check(json.contains("\"type\":\"bold\""), "bold serialized");
        check(json.contains("\"type\":\"italic\""), "italic serialized");
        check(json.contains("\"type\":\"custom_emoji\",\"custom_emoji_id\":\"543210987654321\""),
                "custom_emoji serialized");
        check(json.contains("\"type\":\"pre\",\"language\":\"java\\\"\\\\\\n\""),
                "pre language JSON-escaped accurately: " + json);
        check(json.contains("\"type\":\"text_link\",\"url\":\"https://example.com/a?x=1&y=\\\"2\\\"\""),
                "text_link url JSON-escaped accurately");
        check(json.contains("\"type\":\"blockquote\""), "blockquote serialized");
        check(json.contains("\"type\":\"expandable_blockquote\""), "expandable_blockquote serialized");
        check(json.contains("\"type\":\"text_mention\",\"user_id\":777888,\"user\":{\"id\":777888}"),
                "primitive user_id text_mention serialized");
        check(json.contains("\"type\":\"text_mention\",\"user_id\":999000,\"user\":{\"id\":999000}"),
                "nested InputUser text_mention serialized");
        check(!json.contains("Unknown") && !json.contains("\"offset\":-1"),
                "unknown and invalid-bounds entities skipped");

        int cacheSizeAfterFirst = ColgramBotSync.entityMetaCacheSizeForTest();
        check(cacheSizeAfterFirst >= 8 && cacheSizeAfterFirst <= 16,
                "ENTITY_META_CACHE must cache each entity class once, got " + cacheSizeAfterFirst);

        // Stress 20,000 entities -> fast cached reflection with zero cache growth
        List<Object> bulk = new ArrayList<>(20_000);
        for (int i = 0; i < 4_000; i++) {
            bulk.add(new TL_messageEntityBold(i * 5, 4));
            bulk.add(new TL_messageEntityCustomEmoji(i * 5 + 1, 2, 1000L + i));
            bulk.add(new TL_messageEntityPre(i * 5 + 2, 3, "py"));
            bulk.add(new TL_messageEntityTextUrl(i * 5 + 3, 2, "https://t.me/test"));
            bulk.add(new TL_messageEntityMentionName(i * 5 + 4, 2, 12345L));
        }
        long t0 = System.nanoTime();
        String bulkJson = ColgramBotSync.serializeTlEntitiesToJsonString(bulk);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(bulkJson != null && bulkJson.length() > 100_000, "20,000 entities serialized");
        check(ColgramBotSync.entityMetaCacheSizeForTest() == cacheSizeAfterFirst,
                "ENTITY_META_CACHE must not grow on repeated entity classes");
        check(elapsedMs < 500L, "20,000 cached entities must serialize in <500ms, took " + elapsedMs + "ms");
    }

    private static void test6DpiBypassCallListenerAndBurstWorkerAlignment() throws Exception {
        int totalWorkers = ColgramDpiBypass.totalWorkerBurstCapacityForTest();
        check(totalWorkers == 96,
                "Total non-system-wide worker burst capacity (24+24+48) must be 96, got " + totalWorkers);
        check(ColgramDpiBypass.CallListener.NON_SYSTEM_WIDE_CLIENT_CAP <= totalWorkers,
                "Non-system-wide CallListener cap must not exceed worker burst capacity");
        try (ColgramDpiBypass.CallListener localCall = new ColgramDpiBypass.CallListener()) {
            check(localCall.clientCapForTest() == ColgramDpiBypass.CallListener.NON_SYSTEM_WIDE_CLIENT_CAP
                            && localCall.clientCapForTest() == 64,
                    "Default non-system-wide CallListener cap must be 64, got " + localCall.clientCapForTest());
        }
        try (ColgramDpiBypass.CallListener sysCall = new ColgramDpiBypass.CallListener(true)) {
            check(sysCall.clientCapForTest() == ColgramDpiBypass.systemWideClientCapForTest(),
                    "System-wide CallListener cap must stay 256, got " + sysCall.clientCapForTest());
        }
    }

    public static void main(String[] args) throws Exception {
        test1ProfileSnapshot5000PeersCoalescedNoFreeze();
        test2OverflowRejectionNonBlockingAndNoSyncSpool();
        test3DatabaseRetryCapShadowInFlightDedupAndContracts();
        test4StorageIndexDebouncedFlushAndExplicitFlushNow();
        test5BotSyncEntityMetaCacheAndFastSerializer();
        test6DpiBypassCallListenerAndBurstWorkerAlignment();
        System.out.println("ColgramCg48StartupNoFreezeTest: PASS (" + checks + " checks)");
    }
}
