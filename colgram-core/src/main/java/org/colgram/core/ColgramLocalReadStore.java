package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persistent monotonic local Ghost-Read watermark & mention-read store per (account, dialogId).
 * Prevents server dialog syncs and cold restarts from resurrecting unread badges,
 * unread dividers, or unread @mention badges for chats/mentions already read locally under Ghost Mode.
 * Pure Android Context/SharedPreferences only so pure-JVM tests run cleanly.
 */
public final class ColgramLocalReadStore {

    private static final String PREFS_NAME = "colgram_local_read_watermarks";
    private static final String KEY_PREFIX = "wm_";
    private static final String KEY_GHOST_ONLY_PREFIX = "gho_";
    private static final String KEY_MENTION_WM_PREFIX = "mwm_";
    private static final String KEY_MENTION_IDS_PREFIX = "mids_";
    private static final String KEY_TOPIC_PREFIX = "twm_";
    private static final String KEY_REACT_PREFIX = "rwm_";
    private static final String KEY_POLL_PREFIX = "pwm_";
    private static final String KEY_STORY_PREFIX = "swm_";
    private static final String KEY_CONTENT_IDS_PREFIX = "cids_";
    private static final String KEY_REACT_SUPPRESSED_PREFIX = "rsc_";
    private static final String KEY_TOPIC_REACT_SUPPRESSED_PREFIX = "trsc_";
    private static final String KEY_REACT_ALL_TIME_PREFIX = "rat_";
    private static final String KEY_TOPIC_REACT_ALL_TIME_PREFIX = "trat_";
    private static final String KEY_REACT_MSG_DATES_PREFIX = "rmd_";
    private static final String KEY_POLL_SUPPRESSED_PREFIX = "psc_";
    private static final String KEY_TOPIC_POLL_SUPPRESSED_PREFIX = "tpsc_";
    private static final String KEY_TOPIC_MENTION_WM_PREFIX = "tmwm_";
    public static final int MAX_READ_MENTION_IDS_PER_DIALOG = 1024;
    public static final int MAX_READ_CONTENT_IDS_PER_DIALOG = 512;
    public static final int MAX_READ_REACTION_MSGS_PER_DIALOG = 512;
    public static final long PERSIST_DEBOUNCE_MS = 5_000L;
    private static final Object LOCK = new Object();

    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Boolean>> GHOST_ONLY_DIALOGS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> MENTION_WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, TreeSet<Integer>>> READ_MENTION_IDS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> TOPIC_WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> REACTION_WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> POLL_VOTE_WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> STORY_WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, TreeSet<Integer>>> READ_CONTENT_IDS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> REACTION_SUPPRESSED_COUNTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> TOPIC_REACTION_SUPPRESSED_COUNTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> REACTION_READ_ALL_TIME =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> TOPIC_REACTION_READ_ALL_TIME =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, TreeMap<Integer, Integer>>> READ_REACTION_MSG_DATES =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> POLL_VOTE_SUPPRESSED_COUNTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> TOPIC_POLL_VOTE_SUPPRESSED_COUNTS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> TOPIC_MENTION_WATERMARKS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> SERVER_UNREAD_REACTIONS =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> SERVER_UNREAD_POLL_VOTES =
            new ConcurrentHashMap<>();
    private static final WeakHashMap<Object, Boolean> CLAMPED_DIALOG_OBJECTS =
            new WeakHashMap<>();

    private static final Object PENDING_REMOVE = new Object();
    private static final LinkedHashMap<String, Object> PENDING_PREF_OPS = new LinkedHashMap<>();
    private static final Set<String> PENDING_DROP_DISK_KEYS = new HashSet<>();
    private static final Set<String> PENDING_DROP_DISK_PREFIXES = new HashSet<>();
    private static boolean pendingClearAll = false;
    private static final LinkedHashMap<String, Object> DIRTY_PREF_OPS = new LinkedHashMap<>();
    private static boolean dirtyClearAll = false;
    private static volatile boolean hasAnyPending = false;
    private static volatile java.util.concurrent.ScheduledExecutorService flushExecutor;
    private static volatile java.util.concurrent.ScheduledFuture<?> pendingFlushFuture;

    private static volatile SharedPreferences prefs;
    private static volatile boolean initialized = false;
    private static volatile boolean warmStarted = false;
    private static volatile java.util.concurrent.CountDownLatch warmReadyLatch =
            new java.util.concurrent.CountDownLatch(0);

    private static java.util.concurrent.ScheduledExecutorService getFlushExecutor() {
        java.util.concurrent.ScheduledExecutorService ex = flushExecutor;
        if (ex == null || ex.isShutdown()) {
            synchronized (LOCK) {
                ex = flushExecutor;
                if (ex == null || ex.isShutdown()) {
                    java.util.concurrent.ScheduledThreadPoolExecutor ste =
                            new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                                Thread t = new Thread(() -> {
                                    try {
                                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                    } catch (Throwable ignored) {}
                                    r.run();
                                }, "colgram-localread-flush");
                                t.setDaemon(true);
                                return t;
                            });
                    ste.setKeepAliveTime(30L, java.util.concurrent.TimeUnit.SECONDS);
                    ste.allowCoreThreadTimeOut(true);
                    ste.setRemoveOnCancelPolicy(true);
                    ex = ste;
                    flushExecutor = ex;
                }
            }
        }
        return ex;
    }

    private static void recomputeHasAnyPendingLocked() {
        hasAnyPending = !WATERMARKS.isEmpty()
                || !GHOST_ONLY_DIALOGS.isEmpty()
                || !MENTION_WATERMARKS.isEmpty()
                || !READ_MENTION_IDS.isEmpty()
                || !TOPIC_WATERMARKS.isEmpty()
                || !REACTION_WATERMARKS.isEmpty()
                || !POLL_VOTE_WATERMARKS.isEmpty()
                || !STORY_WATERMARKS.isEmpty()
                || !READ_CONTENT_IDS.isEmpty()
                || !REACTION_SUPPRESSED_COUNTS.isEmpty()
                || !TOPIC_REACTION_SUPPRESSED_COUNTS.isEmpty()
                || !REACTION_READ_ALL_TIME.isEmpty()
                || !TOPIC_REACTION_READ_ALL_TIME.isEmpty()
                || !READ_REACTION_MSG_DATES.isEmpty()
                || !POLL_VOTE_SUPPRESSED_COUNTS.isEmpty()
                || !TOPIC_POLL_VOTE_SUPPRESSED_COUNTS.isEmpty()
                || !TOPIC_MENTION_WATERMARKS.isEmpty();
    }

    private static void scheduleDebouncedFlushLocked() {
        if (prefs == null) return;
        if (pendingFlushFuture != null && !pendingFlushFuture.isDone()) {
            return;
        }
        try {
            pendingFlushFuture = getFlushExecutor().schedule(
                    ColgramLocalReadStore::flushNow,
                    PERSIST_DEBOUNCE_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            pendingFlushFuture = null;
        }
    }

    /** Immediately flushes all coalesced watermark / mention-read mutations to SharedPreferences. */
    public static void flushNow() {
        final SharedPreferences sp;
        final boolean doClear;
        final LinkedHashMap<String, Object> ops;
        synchronized (LOCK) {
            if (pendingFlushFuture != null) {
                pendingFlushFuture.cancel(false);
                pendingFlushFuture = null;
            }
            sp = prefs;
            if (sp == null || (!dirtyClearAll && DIRTY_PREF_OPS.isEmpty())) {
                return;
            }
            doClear = dirtyClearAll;
            dirtyClearAll = false;
            ops = new LinkedHashMap<>(DIRTY_PREF_OPS);
            DIRTY_PREF_OPS.clear();
        }
        try {
            SharedPreferences.Editor ed = sp.edit();
            if (doClear) {
                ed.clear();
            }
            for (Map.Entry<String, Object> entry : ops.entrySet()) {
                String key = entry.getKey();
                Object val = entry.getValue();
                if (key == null) continue;
                if (val == PENDING_REMOVE) {
                    ed.remove(key);
                } else if (val instanceof Integer) {
                    ed.putInt(key, ((Integer) val).intValue());
                } else if (val instanceof String) {
                    ed.putString(key, (String) val);
                }
            }
            ed.apply();
        } catch (Throwable ignored) {}
    }

    private static void stagePrefOpLocked(String key, Object val) {
        if (key == null) return;
        if (prefs != null) {
            DIRTY_PREF_OPS.put(key, val);
            scheduleDebouncedFlushLocked();
        } else {
            if (val == PENDING_REMOVE) {
                PENDING_DROP_DISK_KEYS.add(key);
            }
            PENDING_PREF_OPS.put(key, val);
        }
    }

    private ColgramLocalReadStore() {}

    public static void init(Context ctx) {
        if (ctx == null || initialized) {
            return;
        }
        final Context app;
        synchronized (LOCK) {
            if (initialized || warmStarted) {
                return;
            }
            Context candidate = ctx.getApplicationContext();
            app = candidate != null ? candidate : ctx;
            warmStarted = true;
            warmReadyLatch = new java.util.concurrent.CountDownLatch(1);
        }
        final java.util.concurrent.CountDownLatch latch = warmReadyLatch;
        Thread warm = new Thread(() -> {
            try {
                loadFromPrefs(app);
            } finally {
                latch.countDown();
            }
        }, "colgram-localread-init");
        warm.setDaemon(true);
        warm.start();
    }

    static boolean awaitInitForTest(long timeoutMs) {
        try {
            return warmReadyLatch.await(Math.max(0L, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean isOnMainThread() {
        try {
            android.os.Looper main = android.os.Looper.getMainLooper();
            return main != null && main == android.os.Looper.myLooper();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void ensureInit(Context ctx) {
        if (ctx == null || initialized) {
            return;
        }
        init(ctx);
        long waitMs = isOnMainThread() ? 25L : 2_000L;
        try {
            warmReadyLatch.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void loadFromPrefs(Context app) {
        synchronized (LOCK) {
            if (initialized) {
                return;
            }
            try {
                SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                prefs = sp;
                if (sp != null) {
                    Map<String, ?> all = sp.getAll();
                    if (!pendingClearAll && all != null) {
                        for (Map.Entry<String, ?> entry : all.entrySet()) {
                            String k = entry.getKey();
                            if (k == null || PENDING_DROP_DISK_KEYS.contains(k) || matchesDroppedPrefixLocked(k)) {
                                continue;
                            }
                            Object v = entry.getValue();
                            if (k.startsWith(KEY_PREFIX)) {
                                int sep = k.indexOf('_', KEY_PREFIX.length());
                                if (sep <= KEY_PREFIX.length() || sep + 1 >= k.length() || !(v instanceof Number)) {
                                    continue;
                                }
                                int maxId = ((Number) v).intValue();
                                if (maxId <= 0 || maxId == Integer.MAX_VALUE) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(KEY_PREFIX.length(), sep));
                                    long dialogId = Long.parseLong(k.substring(sep + 1));
                                    if (dialogId != 0L) {
                                        mergeWatermarkLocked(account, dialogId, maxId);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_GHOST_ONLY_PREFIX)) {
                                int sep = k.indexOf('_', KEY_GHOST_ONLY_PREFIX.length());
                                if (sep <= KEY_GHOST_ONLY_PREFIX.length() || sep + 1 >= k.length() || !(v instanceof Number)) {
                                    continue;
                                }
                                if (((Number) v).intValue() <= 0) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(KEY_GHOST_ONLY_PREFIX.length(), sep));
                                    long dialogId = Long.parseLong(k.substring(sep + 1));
                                    if (dialogId != 0L) {
                                        markGhostOnlyLocked(account, dialogId);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_MENTION_WM_PREFIX)) {
                                int sep = k.indexOf('_', KEY_MENTION_WM_PREFIX.length());
                                if (sep <= KEY_MENTION_WM_PREFIX.length() || sep + 1 >= k.length() || !(v instanceof Number)) {
                                    continue;
                                }
                                int maxId = ((Number) v).intValue();
                                if (maxId <= 0) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(KEY_MENTION_WM_PREFIX.length(), sep));
                                    long dialogId = Long.parseLong(k.substring(sep + 1));
                                    if (dialogId != 0L) {
                                        mergeMentionWatermarkLocked(account, dialogId, maxId);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_MENTION_IDS_PREFIX)) {
                                int sep = k.indexOf('_', KEY_MENTION_IDS_PREFIX.length());
                                if (sep <= KEY_MENTION_IDS_PREFIX.length() || sep + 1 >= k.length() || !(v instanceof String)) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(KEY_MENTION_IDS_PREFIX.length(), sep));
                                    long dialogId = Long.parseLong(k.substring(sep + 1));
                                    if (dialogId != 0L) {
                                        mergeMentionIdsFromCsvLocked(account, dialogId, (String) v);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_TOPIC_PREFIX)) {
                                int pLen = KEY_TOPIC_PREFIX.length();
                                int sep1 = k.indexOf('_', pLen);
                                int sep2 = sep1 >= 0 ? k.indexOf('_', sep1 + 1) : -1;
                                if (sep1 <= pLen || sep2 <= sep1 + 1 || sep2 + 1 >= k.length() || !(v instanceof Number)) {
                                    continue;
                                }
                                int maxId = ((Number) v).intValue();
                                if (maxId <= 0 || maxId == Integer.MAX_VALUE) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(pLen, sep1));
                                    long dialogId = Long.parseLong(k.substring(sep1 + 1, sep2));
                                    long topicId = Long.parseLong(k.substring(sep2 + 1));
                                    if (dialogId != 0L && topicId != 0L) {
                                        mergeTopicWatermarkLocked(account, dialogId, topicId, maxId);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_REACT_PREFIX)) {
                                loadDialogWatermarkEntryLocked(REACTION_WATERMARKS, KEY_REACT_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_POLL_PREFIX)) {
                                loadDialogWatermarkEntryLocked(POLL_VOTE_WATERMARKS, KEY_POLL_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_STORY_PREFIX)) {
                                loadDialogWatermarkEntryLocked(STORY_WATERMARKS, KEY_STORY_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_CONTENT_IDS_PREFIX)) {
                                int sep = k.indexOf('_', KEY_CONTENT_IDS_PREFIX.length());
                                if (sep <= KEY_CONTENT_IDS_PREFIX.length() || sep + 1 >= k.length() || !(v instanceof String)) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(KEY_CONTENT_IDS_PREFIX.length(), sep));
                                    long dialogId = Long.parseLong(k.substring(sep + 1));
                                    if (dialogId != 0L) {
                                        mergeIntIdsFromCsvLocked(READ_CONTENT_IDS, account, dialogId,
                                                (String) v, MAX_READ_CONTENT_IDS_PER_DIALOG);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_REACT_SUPPRESSED_PREFIX)) {
                                loadDialogWatermarkEntryLocked(REACTION_SUPPRESSED_COUNTS, KEY_REACT_SUPPRESSED_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_TOPIC_REACT_SUPPRESSED_PREFIX)) {
                                loadTopicWatermarkEntryLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, KEY_TOPIC_REACT_SUPPRESSED_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_REACT_ALL_TIME_PREFIX)) {
                                loadDialogWatermarkEntryLocked(REACTION_READ_ALL_TIME, KEY_REACT_ALL_TIME_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_TOPIC_REACT_ALL_TIME_PREFIX)) {
                                loadTopicWatermarkEntryLocked(TOPIC_REACTION_READ_ALL_TIME, KEY_TOPIC_REACT_ALL_TIME_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_REACT_MSG_DATES_PREFIX)) {
                                int sep = k.indexOf('_', KEY_REACT_MSG_DATES_PREFIX.length());
                                if (sep <= KEY_REACT_MSG_DATES_PREFIX.length() || sep + 1 >= k.length() || !(v instanceof String)) {
                                    continue;
                                }
                                try {
                                    int account = Integer.parseInt(k.substring(KEY_REACT_MSG_DATES_PREFIX.length(), sep));
                                    long dialogId = Long.parseLong(k.substring(sep + 1));
                                    if (dialogId != 0L) {
                                        mergeReactionMsgDatesFromCsvLocked(account, dialogId, (String) v);
                                    }
                                } catch (Throwable ignored) {}
                            } else if (k.startsWith(KEY_POLL_SUPPRESSED_PREFIX)) {
                                loadDialogWatermarkEntryLocked(POLL_VOTE_SUPPRESSED_COUNTS, KEY_POLL_SUPPRESSED_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_TOPIC_POLL_SUPPRESSED_PREFIX)) {
                                loadTopicWatermarkEntryLocked(TOPIC_POLL_VOTE_SUPPRESSED_COUNTS, KEY_TOPIC_POLL_SUPPRESSED_PREFIX, k, v, false);
                            } else if (k.startsWith(KEY_TOPIC_MENTION_WM_PREFIX)) {
                                loadTopicWatermarkEntryLocked(TOPIC_MENTION_WATERMARKS, KEY_TOPIC_MENTION_WM_PREFIX, k, v, true);
                            }
                        }
                    }
                    replayPendingPrefOpsLocked(sp, all);
                }
            } catch (Throwable ignored) {
            } finally {
                recomputeHasAnyPendingLocked();
                initialized = true;
            }
        }
    }

    private static boolean matchesDroppedPrefixLocked(String key) {
        if (key == null || PENDING_DROP_DISK_PREFIXES.isEmpty()) {
            return false;
        }
        for (String prefix : PENDING_DROP_DISK_PREFIXES) {
            if (prefix != null && key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static void loadDialogWatermarkEntryLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> store,
            String prefix,
            String key,
            Object value,
            boolean allowMaxValue) {
        int sep = key.indexOf('_', prefix.length());
        if (sep <= prefix.length() || sep + 1 >= key.length() || !(value instanceof Number)) {
            return;
        }
        int maxId = ((Number) value).intValue();
        if (maxId <= 0 || (!allowMaxValue && maxId == Integer.MAX_VALUE)) {
            return;
        }
        try {
            int account = Integer.parseInt(key.substring(prefix.length(), sep));
            long dialogId = Long.parseLong(key.substring(sep + 1));
            if (dialogId != 0L) {
                mergeDialogWatermarkLocked(store, account, dialogId, maxId);
            }
        } catch (Throwable ignored) {}
    }

    private static void loadTopicWatermarkEntryLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> store,
            String prefix,
            String key,
            Object value,
            boolean allowMaxValue) {
        int pLen = prefix.length();
        int sep1 = key.indexOf('_', pLen);
        int sep2 = sep1 >= 0 ? key.indexOf('_', sep1 + 1) : -1;
        if (sep1 <= pLen || sep2 <= sep1 + 1 || sep2 + 1 >= key.length() || !(value instanceof Number)) {
            return;
        }
        int maxId = ((Number) value).intValue();
        if (maxId <= 0 || (!allowMaxValue && maxId == Integer.MAX_VALUE)) {
            return;
        }
        try {
            int account = Integer.parseInt(key.substring(pLen, sep1));
            long dialogId = Long.parseLong(key.substring(sep1 + 1, sep2));
            long topicId = Long.parseLong(key.substring(sep2 + 1));
            if (dialogId != 0L && topicId != 0L) {
                mergeTopicMapValueLocked(store, account, dialogId, topicId, maxId);
            }
        } catch (Throwable ignored) {}
    }

    private static void mergeReactionMsgDatesFromCsvLocked(int account, long dialogId, String csv) {
        if (csv == null || csv.isEmpty()) {
            return;
        }
        ConcurrentHashMap<Long, TreeMap<Integer, Integer>> accMap =
                READ_REACTION_MSG_DATES.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
        TreeMap<Integer, Integer> map = accMap.computeIfAbsent(dialogId, k -> new TreeMap<>());
        String[] parts = csv.split(",");
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            int colon = part.indexOf(':');
            if (colon <= 0 || colon + 1 >= part.length()) continue;
            try {
                int msgId = Integer.parseInt(part.substring(0, colon).trim());
                int dateSec = Integer.parseInt(part.substring(colon + 1).trim());
                if (msgId > 0 && dateSec > 0) {
                    Integer prev = map.get(msgId);
                    if (prev == null || dateSec > prev) {
                        map.put(msgId, dateSec);
                    }
                }
            } catch (NumberFormatException ignored) {}
        }
        while (map.size() > MAX_READ_REACTION_MSGS_PER_DIALOG) {
            map.pollFirstEntry();
        }
        if (map.isEmpty()) {
            accMap.remove(dialogId, map);
            if (accMap.isEmpty()) {
                READ_REACTION_MSG_DATES.remove(account, accMap);
            }
        }
    }

    private static String serializeReactionMsgDatesLocked(TreeMap<Integer, Integer> map) {
        if (map == null || map.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(map.size() * 16);
        boolean first = true;
        for (Map.Entry<Integer, Integer> e : map.entrySet()) {
            if (e.getKey() == null || e.getKey() <= 0 || e.getValue() == null || e.getValue() <= 0) continue;
            if (!first) sb.append(',');
            sb.append(e.getKey().intValue()).append(':').append(e.getValue().intValue());
            first = false;
        }
        return sb.toString();
    }

    private static String resolveMergedReactionMsgDatesCsvLocked(String key, String fallbackCsv) {
        int sep = key.indexOf('_', KEY_REACT_MSG_DATES_PREFIX.length());
        if (sep <= KEY_REACT_MSG_DATES_PREFIX.length() || sep + 1 >= key.length()) {
            return fallbackCsv;
        }
        try {
            int account = Integer.parseInt(key.substring(KEY_REACT_MSG_DATES_PREFIX.length(), sep));
            long dialogId = Long.parseLong(key.substring(sep + 1));
            ConcurrentHashMap<Long, TreeMap<Integer, Integer>> accMap = READ_REACTION_MSG_DATES.get(account);
            TreeMap<Integer, Integer> map = accMap != null ? accMap.get(dialogId) : null;
            if (map == null || map.isEmpty()) {
                return "";
            }
            return serializeReactionMsgDatesLocked(map);
        } catch (Throwable ignored) {
            return fallbackCsv;
        }
    }

    private static boolean mergeTopicMapValueLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> store,
            int account,
            long dialogId,
            long topicId,
            int value) {
        if (dialogId == 0L || topicId == 0L || value <= 0) {
            return false;
        }
        ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap =
                store.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
        ConcurrentHashMap<Long, Integer> topicMap =
                accMap.computeIfAbsent(dialogId, k -> new ConcurrentHashMap<>());
        Integer prev = topicMap.get(topicId);
        if (prev != null && prev >= value) {
            return false;
        }
        topicMap.put(topicId, value);
        return true;
    }

    private static int getTopicMapValueLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> store,
            int account,
            long dialogId,
            long topicId) {
        ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap = store.get(account);
        if (accMap == null) return 0;
        ConcurrentHashMap<Long, Integer> topicMap = accMap.get(dialogId);
        if (topicMap == null) return 0;
        Integer val = topicMap.get(topicId);
        return val != null ? val : 0;
    }

    private static boolean removeTopicMapValueLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>>> store,
            int account,
            long dialogId,
            long topicId) {
        ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap = store.get(account);
        if (accMap == null) return false;
        ConcurrentHashMap<Long, Integer> topicMap = accMap.get(dialogId);
        if (topicMap == null) return false;
        boolean removed = topicMap.remove(topicId) != null;
        if (topicMap.isEmpty()) {
            accMap.remove(dialogId, topicMap);
            if (accMap.isEmpty()) {
                store.remove(account, accMap);
            }
        }
        return removed;
    }

    private static String serverCounterKey(int account, long dialogId, long topicId) {
        return account + ":" + dialogId + ":" + topicId;
    }

    private static String topicScopedPrefKey(String prefix, int account, long dialogId, long topicId) {
        return prefix + account + "_" + dialogId + "_" + topicId;
    }

    /** Returns true if this exact {@code Dialog}/{@code ForumTopic} instance was already clamped locally. */
    public static boolean isDialogObjectClamped(Object dialogObj) {
        if (dialogObj == null) {
            return false;
        }
        synchronized (LOCK) {
            return Boolean.TRUE.equals(CLAMPED_DIALOG_OBJECTS.get(dialogObj));
        }
    }

    /** Marks a {@code Dialog}/{@code ForumTopic} instance as locally mutated/clamped so re-clamps cannot wipe state. */
    public static void markDialogObjectClamped(Object dialogObj) {
        if (dialogObj == null) {
            return;
        }
        synchronized (LOCK) {
            CLAMPED_DIALOG_OBJECTS.put(dialogObj, Boolean.TRUE);
        }
    }

    public static void recordServerUnreadReactions(int account, long dialogId, long topicId, int count) {
        if (dialogId == 0L) {
            return;
        }
        String key = serverCounterKey(account, dialogId, topicId);
        if (count > 0) {
            SERVER_UNREAD_REACTIONS.put(key, count);
        } else {
            SERVER_UNREAD_REACTIONS.remove(key);
        }
    }

    public static int getKnownServerUnreadReactions(int account, long dialogId, long topicId) {
        if (dialogId == 0L) {
            return 0;
        }
        Integer v = SERVER_UNREAD_REACTIONS.get(serverCounterKey(account, dialogId, topicId));
        return v != null ? v : 0;
    }

    public static void recordServerUnreadPollVotes(int account, long dialogId, long topicId, int count) {
        if (dialogId == 0L) {
            return;
        }
        String key = serverCounterKey(account, dialogId, topicId);
        if (count > 0) {
            SERVER_UNREAD_POLL_VOTES.put(key, count);
        } else {
            SERVER_UNREAD_POLL_VOTES.remove(key);
        }
    }

    public static int getKnownServerUnreadPollVotes(int account, long dialogId, long topicId) {
        if (dialogId == 0L) {
            return 0;
        }
        Integer v = SERVER_UNREAD_POLL_VOTES.get(serverCounterKey(account, dialogId, topicId));
        return v != null ? v : 0;
    }

    private static void replayPendingPrefOpsLocked(SharedPreferences sp, Map<String, ?> diskAll) {
        if (!pendingClearAll && PENDING_PREF_OPS.isEmpty() && PENDING_DROP_DISK_PREFIXES.isEmpty()) {
            PENDING_DROP_DISK_KEYS.clear();
            return;
        }
        try {
            SharedPreferences.Editor ed = sp.edit();
            boolean dirty = false;
            if (pendingClearAll) {
                ed.clear();
                dirty = true;
            } else if (!PENDING_DROP_DISK_PREFIXES.isEmpty() && diskAll != null) {
                for (String diskKey : diskAll.keySet()) {
                    if (diskKey != null && matchesDroppedPrefixLocked(diskKey)
                            && !PENDING_PREF_OPS.containsKey(diskKey)) {
                        ed.remove(diskKey);
                        dirty = true;
                    }
                }
            }
            for (Map.Entry<String, Object> entry : PENDING_PREF_OPS.entrySet()) {
                String key = entry.getKey();
                Object val = entry.getValue();
                if (key == null) continue;
                if (val == PENDING_REMOVE) {
                    ed.remove(key);
                    dirty = true;
                } else if (key.startsWith(KEY_GHOST_ONLY_PREFIX) && val instanceof Integer) {
                    ed.putInt(key, ((Integer) val).intValue());
                    dirty = true;
                } else if ((key.startsWith(KEY_PREFIX)
                        || key.startsWith(KEY_MENTION_WM_PREFIX)
                        || key.startsWith(KEY_TOPIC_PREFIX)
                        || key.startsWith(KEY_REACT_PREFIX)
                        || key.startsWith(KEY_POLL_PREFIX)
                        || key.startsWith(KEY_STORY_PREFIX)
                        || key.startsWith(KEY_REACT_SUPPRESSED_PREFIX)
                        || key.startsWith(KEY_TOPIC_REACT_SUPPRESSED_PREFIX)
                        || key.startsWith(KEY_REACT_ALL_TIME_PREFIX)
                        || key.startsWith(KEY_TOPIC_REACT_ALL_TIME_PREFIX)
                        || key.startsWith(KEY_POLL_SUPPRESSED_PREFIX)
                        || key.startsWith(KEY_TOPIC_POLL_SUPPRESSED_PREFIX)
                        || key.startsWith(KEY_TOPIC_MENTION_WM_PREFIX)) && val instanceof Integer) {
                    int desired = ((Integer) val).intValue();
                    boolean dropped = pendingClearAll
                            || PENDING_DROP_DISK_KEYS.contains(key)
                            || matchesDroppedPrefixLocked(key);
                    Object diskObj = (!dropped && diskAll != null) ? diskAll.get(key) : null;
                    int diskVal = diskObj instanceof Number ? ((Number) diskObj).intValue() : 0;
                    if (dropped || desired > diskVal) {
                        ed.putInt(key, desired);
                        dirty = true;
                    }
                } else if (key.startsWith(KEY_MENTION_IDS_PREFIX) && val instanceof String) {
                    String mergedCsv = resolveMergedMentionCsvLocked(key, (String) val);
                    if (mergedCsv.isEmpty()) {
                        ed.remove(key);
                    } else {
                        ed.putString(key, mergedCsv);
                    }
                    dirty = true;
                } else if (key.startsWith(KEY_CONTENT_IDS_PREFIX) && val instanceof String) {
                    String mergedCsv = resolveMergedContentCsvLocked(key, (String) val);
                    if (mergedCsv.isEmpty()) {
                        ed.remove(key);
                    } else {
                        ed.putString(key, mergedCsv);
                    }
                    dirty = true;
                } else if (key.startsWith(KEY_REACT_MSG_DATES_PREFIX) && val instanceof String) {
                    String mergedCsv = resolveMergedReactionMsgDatesCsvLocked(key, (String) val);
                    if (mergedCsv.isEmpty()) {
                        ed.remove(key);
                    } else {
                        ed.putString(key, mergedCsv);
                    }
                    dirty = true;
                }
            }
            if (dirty) {
                ed.apply();
            }
        } catch (Throwable ignored) {
        } finally {
            PENDING_PREF_OPS.clear();
            PENDING_DROP_DISK_KEYS.clear();
            PENDING_DROP_DISK_PREFIXES.clear();
            pendingClearAll = false;
        }
    }

    private static String resolveMergedContentCsvLocked(String key, String fallbackCsv) {
        int sep = key.indexOf('_', KEY_CONTENT_IDS_PREFIX.length());
        if (sep <= KEY_CONTENT_IDS_PREFIX.length() || sep + 1 >= key.length()) {
            return fallbackCsv;
        }
        try {
            int account = Integer.parseInt(key.substring(KEY_CONTENT_IDS_PREFIX.length(), sep));
            long dialogId = Long.parseLong(key.substring(sep + 1));
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_CONTENT_IDS.get(account);
            TreeSet<Integer> set = accMap != null ? accMap.get(dialogId) : null;
            if (set == null || set.isEmpty()) {
                return "";
            }
            return serializeMentionIdsLocked(set);
        } catch (Throwable ignored) {
            return fallbackCsv;
        }
    }

    private static String resolveMergedMentionCsvLocked(String key, String fallbackCsv) {
        int sep = key.indexOf('_', KEY_MENTION_IDS_PREFIX.length());
        if (sep <= KEY_MENTION_IDS_PREFIX.length() || sep + 1 >= key.length()) {
            return fallbackCsv;
        }
        try {
            int account = Integer.parseInt(key.substring(KEY_MENTION_IDS_PREFIX.length(), sep));
            long dialogId = Long.parseLong(key.substring(sep + 1));
            int wm = getLocalMentionReadMaxLocked(account, dialogId);
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            TreeSet<Integer> set = accMap != null ? accMap.get(dialogId) : null;
            if (set == null || set.isEmpty()) {
                return "";
            }
            if (wm > 0) {
                while (!set.isEmpty() && set.first() <= wm) {
                    set.pollFirst();
                }
                if (set.isEmpty()) {
                    accMap.remove(dialogId, set);
                    if (accMap.isEmpty()) {
                        READ_MENTION_IDS.remove(account, accMap);
                    }
                    return "";
                }
            }
            return serializeMentionIdsLocked(set);
        } catch (Throwable ignored) {
            return fallbackCsv;
        }
    }

    private static boolean mergeDialogWatermarkLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> store,
            int account,
            long dialogId,
            int maxId) {
        if (dialogId == 0L || maxId <= 0) {
            return false;
        }
        ConcurrentHashMap<Long, Integer> map =
                store.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
        Integer prev = map.get(dialogId);
        if (prev != null && prev >= maxId) {
            return false;
        }
        map.put(dialogId, maxId);
        return true;
    }

    private static boolean mergeWatermarkLocked(int account, long dialogId, int maxId) {
        return mergeDialogWatermarkLocked(WATERMARKS, account, dialogId, maxId);
    }

    private static boolean markGhostOnlyLocked(int account, long dialogId) {
        ConcurrentHashMap<Long, Boolean> map =
                GHOST_ONLY_DIALOGS.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
        return map.put(dialogId, Boolean.TRUE) == null;
    }

    private static boolean isGhostOnlyLocked(int account, long dialogId) {
        ConcurrentHashMap<Long, Boolean> map = GHOST_ONLY_DIALOGS.get(account);
        return map != null && Boolean.TRUE.equals(map.get(dialogId));
    }

    private static boolean removeGhostOnlyLocked(int account, long dialogId) {
        ConcurrentHashMap<Long, Boolean> map = GHOST_ONLY_DIALOGS.get(account);
        if (map == null) {
            return false;
        }
        boolean removed = map.remove(dialogId) != null;
        if (map.isEmpty()) {
            GHOST_ONLY_DIALOGS.remove(account, map);
        }
        return removed;
    }

    private static boolean mergeTopicWatermarkLocked(int account, long dialogId, long topicId, int maxId) {
        ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap =
                TOPIC_WATERMARKS.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
        ConcurrentHashMap<Long, Integer> topicMap =
                accMap.computeIfAbsent(dialogId, k -> new ConcurrentHashMap<>());
        Integer prev = topicMap.get(topicId);
        if (prev != null && prev >= maxId) {
            return false;
        }
        topicMap.put(topicId, maxId);
        return true;
    }

    private static String prefKey(int account, long dialogId) {
        return KEY_PREFIX + account + "_" + dialogId;
    }

    private static String ghostOnlyPrefKey(int account, long dialogId) {
        return KEY_GHOST_ONLY_PREFIX + account + "_" + dialogId;
    }

    private static String mentionWmPrefKey(int account, long dialogId) {
        return KEY_MENTION_WM_PREFIX + account + "_" + dialogId;
    }

    private static String mentionIdsPrefKey(int account, long dialogId) {
        return KEY_MENTION_IDS_PREFIX + account + "_" + dialogId;
    }

    private static String topicPrefKey(int account, long dialogId, long topicId) {
        return KEY_TOPIC_PREFIX + account + "_" + dialogId + "_" + topicId;
    }

    private static String topicDialogPrefix(int account, long dialogId) {
        return KEY_TOPIC_PREFIX + account + "_" + dialogId + "_";
    }

    private static String dialogPrefKey(String prefix, int account, long dialogId) {
        return prefix + account + "_" + dialogId;
    }

    private static boolean mergeMentionWatermarkLocked(int account, long dialogId, int maxId) {
        return mergeDialogWatermarkLocked(MENTION_WATERMARKS, account, dialogId, maxId);
    }

    private static void mergeIntIdsFromCsvLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, TreeSet<Integer>>> store,
            int account,
            long dialogId,
            String csv,
            int maxEntries) {
        if (csv == null || csv.isEmpty()) {
            return;
        }
        ConcurrentHashMap<Long, TreeSet<Integer>> accMap =
                store.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
        TreeSet<Integer> set = accMap.computeIfAbsent(dialogId, k -> new TreeSet<>());
        String[] parts = csv.split(",");
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            try {
                int id = Integer.parseInt(part.trim());
                if (id > 0) {
                    set.add(id);
                }
            } catch (NumberFormatException ignored) {}
        }
        while (set.size() > maxEntries) {
            set.pollFirst();
        }
        if (set.isEmpty()) {
            accMap.remove(dialogId, set);
            if (accMap.isEmpty()) {
                store.remove(account, accMap);
            }
        }
    }

    private static void mergeMentionIdsFromCsvLocked(int account, long dialogId, String csv) {
        mergeIntIdsFromCsvLocked(READ_MENTION_IDS, account, dialogId, csv, MAX_READ_MENTION_IDS_PER_DIALOG);
    }

    private static String serializeMentionIdsLocked(TreeSet<Integer> set) {
        if (set == null || set.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(set.size() * 8);
        boolean first = true;
        for (Integer id : set) {
            if (id == null || id <= 0) continue;
            if (!first) sb.append(',');
            sb.append(id.intValue());
            first = false;
        }
        return sb.toString();
    }

    public static boolean recordLocalRead(Context ctx, int account, long dialogId, int maxId) {
        if (dialogId == 0L || maxId <= 0 || maxId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            boolean updated = mergeWatermarkLocked(account, dialogId, maxId);
            if (!updated) {
                return false;
            }
            hasAnyPending = true;
            String key = prefKey(account, dialogId);
            stagePrefOpLocked(key, maxId);
            return true;
        }
    }

    public static int getLocalReadMax(int account, long dialogId) {
        return getLocalReadMax(null, account, dialogId);
    }

    public static int getLocalReadMax(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        ConcurrentHashMap<Long, Integer> map = WATERMARKS.get(account);
        if (map == null) {
            return 0;
        }
        Integer val = map.get(dialogId);
        return val != null ? val : 0;
    }

    /**
     * Returns an immutable snapshot of pending local read watermarks for {@code account}
     * so turning Ghost Read OFF can flush every stored watermark via readHistory RPCs and
     * clear each entry only after the server confirms receipt.
     */
    public static Map<Long, Integer> getAccountWatermarksSnapshot(Context ctx, int account) {
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        ConcurrentHashMap<Long, Integer> map = WATERMARKS.get(account);
        if (map == null || map.isEmpty()) {
            return java.util.Collections.emptyMap();
        }
        return java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(map));
    }

    public static boolean hasPendingWatermarks(Context ctx, int account) {
        if (!hasAnyPending && (ctx == null || initialized)) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        if (!hasAnyPending) {
            return false;
        }
        ConcurrentHashMap<Long, Integer> map = WATERMARKS.get(account);
        return map != null && !map.isEmpty();
    }

    public static boolean recordGhostOnlyRead(Context ctx, int account, long dialogId, int maxId) {
        if (dialogId == 0L || maxId <= 0 || maxId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            boolean wmUpdated = mergeWatermarkLocked(account, dialogId, maxId);
            boolean ghostMarked = markGhostOnlyLocked(account, dialogId);
            if (!wmUpdated && !ghostMarked) {
                return false;
            }
            hasAnyPending = true;
            if (wmUpdated) {
                stagePrefOpLocked(prefKey(account, dialogId), maxId);
            }
            if (ghostMarked) {
                stagePrefOpLocked(ghostOnlyPrefKey(account, dialogId), 1);
            }
            return true;
        }
    }

    public static boolean isGhostOnlyDialog(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> wmMap = WATERMARKS.get(account);
            Integer wm = wmMap != null ? wmMap.get(dialogId) : null;
            return wm != null && wm > 0 && isGhostOnlyLocked(account, dialogId);
        }
    }

    public static Map<Long, Integer> getFlushableWatermarksSnapshot(Context ctx, int account, boolean includeGhostOnly) {
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> map = WATERMARKS.get(account);
            if (map == null || map.isEmpty()) {
                return java.util.Collections.emptyMap();
            }
            LinkedHashMap<Long, Integer> out = new LinkedHashMap<>();
            for (Map.Entry<Long, Integer> e : map.entrySet()) {
                Long did = e.getKey();
                Integer wm = e.getValue();
                if (did == null || did == 0L || wm == null || wm <= 0) {
                    continue;
                }
                if (!includeGhostOnly && isGhostOnlyLocked(account, did)) {
                    continue;
                }
                out.put(did, wm);
            }
            return out.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(out);
        }
    }

    public static boolean clearIfCaughtUp(Context ctx, int account, long dialogId, int serverReadInboxMax) {
        if (dialogId == 0L || serverReadInboxMax <= 0) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> map = WATERMARKS.get(account);
            if (map == null) {
                return false;
            }
            Integer cur = map.get(dialogId);
            if (cur == null || serverReadInboxMax < cur) {
                return false;
            }
            map.remove(dialogId);
            if (map.isEmpty()) {
                WATERMARKS.remove(account, map);
            }
            boolean removedGhostOnly = removeGhostOnlyLocked(account, dialogId);
            recomputeHasAnyPendingLocked();
            String key = prefKey(account, dialogId);
            stagePrefOpLocked(key, PENDING_REMOVE);
            if (removedGhostOnly || !initialized) {
                stagePrefOpLocked(ghostOnlyPrefKey(account, dialogId), PENDING_REMOVE);
            }
            return true;
        }
    }

    public static void clearDialog(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> map = WATERMARKS.get(account);
            if (map != null) {
                map.remove(dialogId);
                if (map.isEmpty()) {
                    WATERMARKS.remove(account, map);
                }
            }
            removeGhostOnlyLocked(account, dialogId);
            recomputeHasAnyPendingLocked();
            stagePrefOpLocked(prefKey(account, dialogId), PENDING_REMOVE);
            stagePrefOpLocked(ghostOnlyPrefKey(account, dialogId), PENDING_REMOVE);
        }
    }

    public static boolean recordLocalTopicRead(Context ctx, int account, long dialogId, long topicId, int maxId) {
        if (dialogId == 0L || topicId == 0L || maxId <= 0 || maxId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            if (!mergeTopicWatermarkLocked(account, dialogId, topicId, maxId)) {
                return false;
            }
            hasAnyPending = true;
            stagePrefOpLocked(topicPrefKey(account, dialogId, topicId), maxId);
            return true;
        }
    }

    public static int getLocalTopicReadMax(Context ctx, int account, long dialogId, long topicId) {
        if (dialogId == 0L || topicId == 0L) {
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap = TOPIC_WATERMARKS.get(account);
        if (accMap == null) {
            return 0;
        }
        ConcurrentHashMap<Long, Integer> topicMap = accMap.get(dialogId);
        if (topicMap == null) {
            return 0;
        }
        Integer val = topicMap.get(topicId);
        return val != null ? val : 0;
    }

    public static boolean clearTopicIfCaughtUp(Context ctx, int account, long dialogId, long topicId, int serverReadInboxMax) {
        if (dialogId == 0L || topicId == 0L || serverReadInboxMax <= 0) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap = TOPIC_WATERMARKS.get(account);
            if (accMap == null) {
                return false;
            }
            ConcurrentHashMap<Long, Integer> topicMap = accMap.get(dialogId);
            if (topicMap == null) {
                return false;
            }
            Integer cur = topicMap.get(topicId);
            if (cur == null || serverReadInboxMax < cur) {
                return false;
            }
            topicMap.remove(topicId);
            if (topicMap.isEmpty()) {
                accMap.remove(dialogId, topicMap);
                if (accMap.isEmpty()) {
                    TOPIC_WATERMARKS.remove(account, accMap);
                }
            }
            recomputeHasAnyPendingLocked();
            stagePrefOpLocked(topicPrefKey(account, dialogId, topicId), PENDING_REMOVE);
            return true;
        }
    }

    public static void clearTopicsForDialog(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            String prefix = topicDialogPrefix(account, dialogId);
            ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap = TOPIC_WATERMARKS.get(account);
            if (accMap != null) {
                ConcurrentHashMap<Long, Integer> removed = accMap.remove(dialogId);
                if (removed != null) {
                    for (Long topicId : removed.keySet()) {
                        if (topicId != null && topicId != 0L) {
                            stagePrefOpLocked(topicPrefKey(account, dialogId, topicId), PENDING_REMOVE);
                        }
                    }
                }
                if (accMap.isEmpty()) {
                    TOPIC_WATERMARKS.remove(account, accMap);
                }
            }
            if (prefs == null) {
                PENDING_PREF_OPS.keySet().removeIf(k -> k != null && k.startsWith(prefix));
                PENDING_DROP_DISK_PREFIXES.add(prefix);
            } else if (!initialized) {
                PENDING_DROP_DISK_PREFIXES.add(prefix);
            } else {
                try {
                    Map<String, ?> all = prefs.getAll();
                    if (all != null) {
                        for (String key : all.keySet()) {
                            if (key != null && key.startsWith(prefix)) {
                                stagePrefOpLocked(key, PENDING_REMOVE);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            recomputeHasAnyPendingLocked();
        }
    }

    private static boolean recordDialogWatermark(
            Context ctx,
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> store,
            String prefix,
            int account,
            long dialogId,
            int maxId) {
        if (dialogId == 0L || maxId <= 0 || maxId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            if (!mergeDialogWatermarkLocked(store, account, dialogId, maxId)) {
                return false;
            }
            hasAnyPending = true;
            stagePrefOpLocked(dialogPrefKey(prefix, account, dialogId), maxId);
            return true;
        }
    }

    private static int getDialogWatermark(
            Context ctx,
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> store,
            int account,
            long dialogId) {
        if (dialogId == 0L) {
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        ConcurrentHashMap<Long, Integer> map = store.get(account);
        if (map == null) {
            return 0;
        }
        Integer val = map.get(dialogId);
        return val != null ? val : 0;
    }

    private static boolean clearDialogCounterWatermarkIfCaughtUp(
            Context ctx,
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> store,
            String prefix,
            int account,
            long dialogId,
            int serverUnreadCount) {
        if (dialogId == 0L || serverUnreadCount > 0) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> map = store.get(account);
            if (map == null || map.remove(dialogId) == null) {
                if (!initialized) {
                    stagePrefOpLocked(dialogPrefKey(prefix, account, dialogId), PENDING_REMOVE);
                }
                return false;
            }
            if (map.isEmpty()) {
                store.remove(account, map);
            }
            recomputeHasAnyPendingLocked();
            stagePrefOpLocked(dialogPrefKey(prefix, account, dialogId), PENDING_REMOVE);
            return true;
        }
    }

    public static boolean recordLocalReactionsRead(Context ctx, int account, long dialogId, int upToTopMsgId) {
        return recordDialogWatermark(ctx, REACTION_WATERMARKS, KEY_REACT_PREFIX, account, dialogId, upToTopMsgId);
    }

    public static boolean shouldClampUnreadReactions(Context ctx, int account, long dialogId, int topMsgId, int serverUnreadReactions) {
        if (dialogId == 0L) {
            return false;
        }
        if (serverUnreadReactions <= 0) {
            clearReactionsIfCaughtUp(ctx, account, dialogId, serverUnreadReactions);
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int wm = getDialogWatermark(null, REACTION_WATERMARKS, account, dialogId);
            return wm > 0 && topMsgId > 0 && topMsgId <= wm;
        }
    }

    public static boolean clearReactionsIfCaughtUp(Context ctx, int account, long dialogId, int serverUnreadReactions) {
        return clearReactionsIfCaughtUp(ctx, account, dialogId, 0L, serverUnreadReactions);
    }

    public static boolean clearReactionsIfCaughtUp(
            Context ctx, int account, long dialogId, long topicId, int serverUnreadReactions) {
        if (dialogId == 0L || serverUnreadReactions > 0) {
            return false;
        }
        SERVER_UNREAD_REACTIONS.remove(serverCounterKey(account, dialogId, topicId));
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        boolean changed = false;
        synchronized (LOCK) {
            if (topicId == 0L) {
                ConcurrentHashMap<Long, Integer> wmMap = REACTION_WATERMARKS.get(account);
                if (wmMap != null && wmMap.remove(dialogId) != null) {
                    if (wmMap.isEmpty()) REACTION_WATERMARKS.remove(account, wmMap);
                    changed = true;
                }
                if (!initialized || changed) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_PREFIX, account, dialogId), PENDING_REMOVE);
                }
                boolean removedSup = false;
                ConcurrentHashMap<Long, Integer> supMap = REACTION_SUPPRESSED_COUNTS.get(account);
                if (supMap != null && supMap.remove(dialogId) != null) {
                    if (supMap.isEmpty()) REACTION_SUPPRESSED_COUNTS.remove(account, supMap);
                    removedSup = true;
                    changed = true;
                }
                if (!initialized || removedSup) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_SUPPRESSED_PREFIX, account, dialogId), PENDING_REMOVE);
                }
                boolean removedAt = false;
                ConcurrentHashMap<Long, Integer> atMap = REACTION_READ_ALL_TIME.get(account);
                if (atMap != null && atMap.remove(dialogId) != null) {
                    if (atMap.isEmpty()) REACTION_READ_ALL_TIME.remove(account, atMap);
                    removedAt = true;
                    changed = true;
                }
                if (!initialized || removedAt) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_ALL_TIME_PREFIX, account, dialogId), PENDING_REMOVE);
                }
                boolean removedMd = false;
                ConcurrentHashMap<Long, TreeMap<Integer, Integer>> mdAcc = READ_REACTION_MSG_DATES.get(account);
                if (mdAcc != null && mdAcc.remove(dialogId) != null) {
                    if (mdAcc.isEmpty()) READ_REACTION_MSG_DATES.remove(account, mdAcc);
                    removedMd = true;
                    changed = true;
                }
                if (!initialized || removedMd) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_MSG_DATES_PREFIX, account, dialogId), PENDING_REMOVE);
                }
            } else {
                boolean removedSup = removeTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId);
                if (removedSup) changed = true;
                if (!initialized || removedSup) {
                    stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_REACT_SUPPRESSED_PREFIX, account, dialogId, topicId), PENDING_REMOVE);
                }
                boolean removedAt = removeTopicMapValueLocked(TOPIC_REACTION_READ_ALL_TIME, account, dialogId, topicId);
                if (removedAt) changed = true;
                if (!initialized || removedAt) {
                    stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_REACT_ALL_TIME_PREFIX, account, dialogId, topicId), PENDING_REMOVE);
                }
            }
            if (changed) {
                recomputeHasAnyPendingLocked();
            }
        }
        return changed;
    }

    public static boolean recordLocalMessageReactionRead(
            Context ctx, int account, long dialogId, long topicId, int messageId, int maxUnreadDateSec) {
        if (dialogId == 0L || messageId <= 0 || messageId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        int effDate = Math.max(1, maxUnreadDateSec);
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeMap<Integer, Integer>> accMap =
                    READ_REACTION_MSG_DATES.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
            TreeMap<Integer, Integer> map = accMap.computeIfAbsent(dialogId, k -> new TreeMap<>());
            Integer prev = map.get(messageId);
            boolean newlyAdded = prev == null;
            boolean updatedDate = prev == null || effDate > prev;
            if (updatedDate) {
                map.put(messageId, effDate);
                while (map.size() > MAX_READ_REACTION_MSGS_PER_DIALOG) {
                    map.pollFirstEntry();
                }
                stagePrefOpLocked(dialogPrefKey(KEY_REACT_MSG_DATES_PREFIX, account, dialogId),
                        serializeReactionMsgDatesLocked(map));
            }
            boolean incrementedSuppressed = false;
            if (newlyAdded) {
                int readAllTime = topicId == 0L
                        ? getDialogWatermarkLocked(REACTION_READ_ALL_TIME, account, dialogId)
                        : getTopicMapValueLocked(TOPIC_REACTION_READ_ALL_TIME, account, dialogId, topicId);
                boolean alreadyCoveredByClearAll = readAllTime > 0 && maxUnreadDateSec > 0 && maxUnreadDateSec <= readAllTime;
                if (!alreadyCoveredByClearAll) {
                    if (topicId == 0L) {
                        ConcurrentHashMap<Long, Integer> supMap =
                                REACTION_SUPPRESSED_COUNTS.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
                        int cur = supMap.getOrDefault(dialogId, 0);
                        int next = cur + 1;
                        supMap.put(dialogId, next);
                        stagePrefOpLocked(dialogPrefKey(KEY_REACT_SUPPRESSED_PREFIX, account, dialogId), next);
                    } else {
                        int cur = getTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId);
                        int next = cur + 1;
                        mergeTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId, next);
                        stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_REACT_SUPPRESSED_PREFIX, account, dialogId, topicId), next);
                    }
                    incrementedSuppressed = true;
                }
            }
            if (updatedDate || incrementedSuppressed) {
                hasAnyPending = true;
                return true;
            }
            return false;
        }
    }

    public static boolean recordLocalReactionsCleared(
            Context ctx, int account, long dialogId, long topicId, int serverUnreadCount, int serverTimeSec, int topMsgId) {
        if (dialogId == 0L) {
            return false;
        }
        ensureInit(ctx);
        int effTime = Math.max(1, serverTimeSec);
        int knownSrv = getKnownServerUnreadReactions(account, dialogId, topicId);
        int targetSup = Math.max(1, Math.max(serverUnreadCount, knownSrv));
        synchronized (LOCK) {
            boolean changed = false;
            if (topicId == 0L) {
                if (mergeDialogWatermarkLocked(REACTION_SUPPRESSED_COUNTS, account, dialogId, targetSup)) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_SUPPRESSED_PREFIX, account, dialogId), targetSup);
                    changed = true;
                }
                if (mergeDialogWatermarkLocked(REACTION_READ_ALL_TIME, account, dialogId, effTime)) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_ALL_TIME_PREFIX, account, dialogId), effTime);
                    changed = true;
                }
                if (topMsgId > 0 && topMsgId != Integer.MAX_VALUE
                        && mergeDialogWatermarkLocked(REACTION_WATERMARKS, account, dialogId, topMsgId)) {
                    stagePrefOpLocked(dialogPrefKey(KEY_REACT_PREFIX, account, dialogId), topMsgId);
                    changed = true;
                }
            } else {
                if (mergeTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId, targetSup)) {
                    stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_REACT_SUPPRESSED_PREFIX, account, dialogId, topicId), targetSup);
                    changed = true;
                }
                if (mergeTopicMapValueLocked(TOPIC_REACTION_READ_ALL_TIME, account, dialogId, topicId, effTime)) {
                    stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_REACT_ALL_TIME_PREFIX, account, dialogId, topicId), effTime);
                    changed = true;
                }
            }
            if (changed) {
                hasAnyPending = true;
            }
            return changed;
        }
    }

    public static boolean isReactionLocallyRead(
            Context ctx, int account, long dialogId, long topicId, int messageId, int reactionDateSec, boolean strictLive) {
        if (dialogId == 0L || messageId <= 0) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeMap<Integer, Integer>> mdAcc = READ_REACTION_MSG_DATES.get(account);
            TreeMap<Integer, Integer> map = mdAcc != null ? mdAcc.get(dialogId) : null;
            if (map != null) {
                Integer storedDate = map.get(messageId);
                if (storedDate != null && (reactionDateSec <= 0 || reactionDateSec <= storedDate)) {
                    return true;
                }
            }
            int readAllTime = topicId == 0L
                    ? getDialogWatermarkLocked(REACTION_READ_ALL_TIME, account, dialogId)
                    : getTopicMapValueLocked(TOPIC_REACTION_READ_ALL_TIME, account, dialogId, topicId);
            if (readAllTime > 0) {
                if (reactionDateSec <= 0) {
                    return true;
                }
                return strictLive ? reactionDateSec < readAllTime : reactionDateSec <= readAllTime;
            }
            return false;
        }
    }

    public static boolean onServerReactionRemoved(Context ctx, int account, long dialogId, long topicId, int messageId) {
        if (dialogId == 0L || messageId <= 0) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeMap<Integer, Integer>> mdAcc = READ_REACTION_MSG_DATES.get(account);
            TreeMap<Integer, Integer> map = mdAcc != null ? mdAcc.get(dialogId) : null;
            if (map == null || map.remove(messageId) == null) {
                return false;
            }
            String mdKey = dialogPrefKey(KEY_REACT_MSG_DATES_PREFIX, account, dialogId);
            if (map.isEmpty()) {
                mdAcc.remove(dialogId, map);
                if (mdAcc.isEmpty()) READ_REACTION_MSG_DATES.remove(account, mdAcc);
                stagePrefOpLocked(mdKey, PENDING_REMOVE);
            } else {
                stagePrefOpLocked(mdKey, serializeReactionMsgDatesLocked(map));
            }
            if (topicId == 0L) {
                ConcurrentHashMap<Long, Integer> supMap = REACTION_SUPPRESSED_COUNTS.get(account);
                if (supMap != null) {
                    Integer cur = supMap.get(dialogId);
                    if (cur != null) {
                        int next = cur - 1;
                        String supKey = dialogPrefKey(KEY_REACT_SUPPRESSED_PREFIX, account, dialogId);
                        if (next <= 0) {
                            supMap.remove(dialogId);
                            if (supMap.isEmpty()) REACTION_SUPPRESSED_COUNTS.remove(account, supMap);
                            stagePrefOpLocked(supKey, PENDING_REMOVE);
                        } else {
                            supMap.put(dialogId, next);
                            stagePrefOpLocked(supKey, next);
                        }
                    }
                }
            } else {
                int cur = getTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId);
                if (cur > 0) {
                    int next = cur - 1;
                    String supKey = topicScopedPrefKey(KEY_TOPIC_REACT_SUPPRESSED_PREFIX, account, dialogId, topicId);
                    if (next <= 0) {
                        removeTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId);
                        stagePrefOpLocked(supKey, PENDING_REMOVE);
                    } else {
                        ConcurrentHashMap<Long, ConcurrentHashMap<Long, Integer>> accMap =
                                TOPIC_REACTION_SUPPRESSED_COUNTS.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
                        accMap.computeIfAbsent(dialogId, k -> new ConcurrentHashMap<>()).put(topicId, next);
                        stagePrefOpLocked(supKey, next);
                    }
                }
            }
            recomputeHasAnyPendingLocked();
            return true;
        }
    }

    public static boolean hasLocalReactionState(Context ctx, int account, long dialogId, long topicId) {
        if (dialogId == 0L) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            if (topicId == 0L) {
                if (getDialogWatermarkLocked(REACTION_WATERMARKS, account, dialogId) > 0
                        || getDialogWatermarkLocked(REACTION_SUPPRESSED_COUNTS, account, dialogId) > 0
                        || getDialogWatermarkLocked(REACTION_READ_ALL_TIME, account, dialogId) > 0) {
                    return true;
                }
            } else {
                if (getTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId) > 0
                        || getTopicMapValueLocked(TOPIC_REACTION_READ_ALL_TIME, account, dialogId, topicId) > 0) {
                    return true;
                }
            }
            ConcurrentHashMap<Long, TreeMap<Integer, Integer>> mdAcc = READ_REACTION_MSG_DATES.get(account);
            TreeMap<Integer, Integer> map = mdAcc != null ? mdAcc.get(dialogId) : null;
            return map != null && !map.isEmpty();
        }
    }

    public static int clampServerUnreadReactionsCount(
            Context ctx,
            int account,
            long dialogId,
            long topicId,
            int serverUnreadReactions,
            int topMsgId,
            boolean allowClearCaughtUp) {
        if (dialogId == 0L) {
            return Math.max(0, serverUnreadReactions);
        }
        if (serverUnreadReactions <= 0) {
            if (allowClearCaughtUp) {
                clearReactionsIfCaughtUp(ctx, account, dialogId, topicId, 0);
            }
            return 0;
        }
        if (allowClearCaughtUp) {
            recordServerUnreadReactions(account, dialogId, topicId, serverUnreadReactions);
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int suppressed = topicId == 0L
                    ? getDialogWatermarkLocked(REACTION_SUPPRESSED_COUNTS, account, dialogId)
                    : getTopicMapValueLocked(TOPIC_REACTION_SUPPRESSED_COUNTS, account, dialogId, topicId);
            if (suppressed > 0) {
                return Math.max(0, serverUnreadReactions - suppressed);
            }
            if (topicId == 0L) {
                int wm = getDialogWatermarkLocked(REACTION_WATERMARKS, account, dialogId);
                if (wm > 0 && topMsgId > 0 && topMsgId <= wm) {
                    return 0;
                }
            }
            return serverUnreadReactions;
        }
    }

    public static boolean hasPendingReactionReads(Context ctx, int account) {
        if (!hasAnyPending && (ctx == null || initialized)) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        if (!hasAnyPending) {
            return false;
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> supMap = REACTION_SUPPRESSED_COUNTS.get(account);
            if (supMap != null && !supMap.isEmpty()) return true;
            ConcurrentHashMap<Long, Integer> wmMap = REACTION_WATERMARKS.get(account);
            return wmMap != null && !wmMap.isEmpty();
        }
    }

    public static Set<Long> getPendingReactionFlushDialogs(Context ctx, int account) {
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            java.util.LinkedHashSet<Long> out = new java.util.LinkedHashSet<>();
            ConcurrentHashMap<Long, Integer> supMap = REACTION_SUPPRESSED_COUNTS.get(account);
            if (supMap != null) {
                for (Map.Entry<Long, Integer> e : supMap.entrySet()) {
                    if (e.getKey() != null && e.getKey() != 0L && e.getValue() != null && e.getValue() > 0) {
                        out.add(e.getKey());
                    }
                }
            }
            ConcurrentHashMap<Long, Integer> wmMap = REACTION_WATERMARKS.get(account);
            if (wmMap != null) {
                for (Map.Entry<Long, Integer> e : wmMap.entrySet()) {
                    if (e.getKey() != null && e.getKey() != 0L && e.getValue() != null && e.getValue() > 0) {
                        out.add(e.getKey());
                    }
                }
            }
            return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
        }
    }

    private static int getDialogWatermarkLocked(
            ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> store,
            int account,
            long dialogId) {
        ConcurrentHashMap<Long, Integer> map = store.get(account);
        if (map == null) {
            return 0;
        }
        Integer val = map.get(dialogId);
        return val != null ? val : 0;
    }

    public static boolean recordLocalPollVotesRead(Context ctx, int account, long dialogId, int upToTopMsgId) {
        return recordDialogWatermark(ctx, POLL_VOTE_WATERMARKS, KEY_POLL_PREFIX, account, dialogId, upToTopMsgId);
    }

    public static boolean shouldClampUnreadPollVotes(Context ctx, int account, long dialogId, int topMsgId, int serverUnreadPollVotes) {
        if (dialogId == 0L) {
            return false;
        }
        if (serverUnreadPollVotes <= 0) {
            clearPollVotesIfCaughtUp(ctx, account, dialogId, serverUnreadPollVotes);
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int wm = getDialogWatermark(null, POLL_VOTE_WATERMARKS, account, dialogId);
            return wm > 0 && topMsgId > 0 && topMsgId <= wm;
        }
    }

    public static boolean clearPollVotesIfCaughtUp(Context ctx, int account, long dialogId, int serverUnreadPollVotes) {
        return clearPollVotesIfCaughtUp(ctx, account, dialogId, 0L, serverUnreadPollVotes);
    }

    public static boolean clearPollVotesIfCaughtUp(
            Context ctx, int account, long dialogId, long topicId, int serverUnreadPollVotes) {
        if (dialogId == 0L || serverUnreadPollVotes > 0) {
            return false;
        }
        SERVER_UNREAD_POLL_VOTES.remove(serverCounterKey(account, dialogId, topicId));
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        boolean changed = false;
        synchronized (LOCK) {
            if (topicId == 0L) {
                ConcurrentHashMap<Long, Integer> wmMap = POLL_VOTE_WATERMARKS.get(account);
                if (wmMap != null && wmMap.remove(dialogId) != null) {
                    if (wmMap.isEmpty()) POLL_VOTE_WATERMARKS.remove(account, wmMap);
                    changed = true;
                }
                if (!initialized || changed) {
                    stagePrefOpLocked(dialogPrefKey(KEY_POLL_PREFIX, account, dialogId), PENDING_REMOVE);
                }
                boolean removedSup = false;
                ConcurrentHashMap<Long, Integer> supMap = POLL_VOTE_SUPPRESSED_COUNTS.get(account);
                if (supMap != null && supMap.remove(dialogId) != null) {
                    if (supMap.isEmpty()) POLL_VOTE_SUPPRESSED_COUNTS.remove(account, supMap);
                    removedSup = true;
                    changed = true;
                }
                if (!initialized || removedSup) {
                    stagePrefOpLocked(dialogPrefKey(KEY_POLL_SUPPRESSED_PREFIX, account, dialogId), PENDING_REMOVE);
                }
            } else {
                boolean removedSup = removeTopicMapValueLocked(TOPIC_POLL_VOTE_SUPPRESSED_COUNTS, account, dialogId, topicId);
                if (removedSup) changed = true;
                if (!initialized || removedSup) {
                    stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_POLL_SUPPRESSED_PREFIX, account, dialogId, topicId), PENDING_REMOVE);
                }
            }
            if (changed) {
                recomputeHasAnyPendingLocked();
            }
        }
        return changed;
    }

    public static boolean recordLocalPollVotesCleared(
            Context ctx, int account, long dialogId, long topicId, int serverUnreadCount, int topMsgId) {
        if (dialogId == 0L) {
            return false;
        }
        ensureInit(ctx);
        int knownSrv = getKnownServerUnreadPollVotes(account, dialogId, topicId);
        int targetSup = Math.max(1, Math.max(serverUnreadCount, knownSrv));
        synchronized (LOCK) {
            boolean changed = false;
            if (topicId == 0L) {
                if (mergeDialogWatermarkLocked(POLL_VOTE_SUPPRESSED_COUNTS, account, dialogId, targetSup)) {
                    stagePrefOpLocked(dialogPrefKey(KEY_POLL_SUPPRESSED_PREFIX, account, dialogId), targetSup);
                    changed = true;
                }
                if (topMsgId > 0 && topMsgId != Integer.MAX_VALUE
                        && mergeDialogWatermarkLocked(POLL_VOTE_WATERMARKS, account, dialogId, topMsgId)) {
                    stagePrefOpLocked(dialogPrefKey(KEY_POLL_PREFIX, account, dialogId), topMsgId);
                    changed = true;
                }
            } else {
                if (mergeTopicMapValueLocked(TOPIC_POLL_VOTE_SUPPRESSED_COUNTS, account, dialogId, topicId, targetSup)) {
                    stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_POLL_SUPPRESSED_PREFIX, account, dialogId, topicId), targetSup);
                    changed = true;
                }
            }
            if (changed) {
                hasAnyPending = true;
            }
            return changed;
        }
    }

    public static int clampServerUnreadPollVotesCount(
            Context ctx,
            int account,
            long dialogId,
            long topicId,
            int serverUnreadPollVotes,
            int topMsgId,
            boolean allowClearCaughtUp) {
        if (dialogId == 0L) {
            return Math.max(0, serverUnreadPollVotes);
        }
        if (serverUnreadPollVotes <= 0) {
            if (allowClearCaughtUp) {
                clearPollVotesIfCaughtUp(ctx, account, dialogId, topicId, 0);
            }
            return 0;
        }
        if (allowClearCaughtUp) {
            recordServerUnreadPollVotes(account, dialogId, topicId, serverUnreadPollVotes);
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int suppressed = topicId == 0L
                    ? getDialogWatermarkLocked(POLL_VOTE_SUPPRESSED_COUNTS, account, dialogId)
                    : getTopicMapValueLocked(TOPIC_POLL_VOTE_SUPPRESSED_COUNTS, account, dialogId, topicId);
            if (suppressed > 0) {
                return Math.max(0, serverUnreadPollVotes - suppressed);
            }
            if (topicId == 0L) {
                int wm = getDialogWatermarkLocked(POLL_VOTE_WATERMARKS, account, dialogId);
                if (wm > 0 && topMsgId > 0 && topMsgId <= wm) {
                    return 0;
                }
            }
            return serverUnreadPollVotes;
        }
    }

    public static boolean recordLocalTopicMentionsRead(
            Context ctx, int account, long dialogId, long topicId, int upToTopMsgId) {
        if (dialogId == 0L || topicId == 0L || upToTopMsgId <= 0) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            if (!mergeTopicMapValueLocked(TOPIC_MENTION_WATERMARKS, account, dialogId, topicId, upToTopMsgId)) {
                return false;
            }
            hasAnyPending = true;
            stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_MENTION_WM_PREFIX, account, dialogId, topicId), upToTopMsgId);
            return true;
        }
    }

    public static int clampServerTopicUnreadMentionsCount(
            Context ctx,
            int account,
            long dialogId,
            long topicId,
            int serverUnreadMentions,
            int topMsgId,
            boolean allowClearCaughtUp) {
        if (dialogId == 0L || topicId == 0L) {
            return Math.max(0, serverUnreadMentions);
        }
        if (serverUnreadMentions <= 0) {
            if (allowClearCaughtUp) {
                ensureInit(ctx);
                synchronized (LOCK) {
                    boolean removed = removeTopicMapValueLocked(TOPIC_MENTION_WATERMARKS, account, dialogId, topicId);
                    if (removed || !initialized) {
                        stagePrefOpLocked(topicScopedPrefKey(KEY_TOPIC_MENTION_WM_PREFIX, account, dialogId, topicId), PENDING_REMOVE);
                    }
                    if (removed) recomputeHasAnyPendingLocked();
                }
            }
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int twm = getTopicMapValueLocked(TOPIC_MENTION_WATERMARKS, account, dialogId, topicId);
            if (twm == Integer.MAX_VALUE || (twm > 0 && topMsgId > 0 && topMsgId <= twm)) {
                return 0;
            }
            int dwm = getLocalMentionReadMaxLocked(account, dialogId);
            if (dwm == Integer.MAX_VALUE || (dwm > 0 && topMsgId > 0 && topMsgId <= dwm)) {
                return 0;
            }
            return serverUnreadMentions;
        }
    }

    public static boolean recordLocalStoryRead(Context ctx, int account, long dialogId, int maxStoryId) {
        return recordDialogWatermark(ctx, STORY_WATERMARKS, KEY_STORY_PREFIX, account, dialogId, maxStoryId);
    }

    public static int getLocalStoryReadMax(Context ctx, int account, long dialogId) {
        return getDialogWatermark(ctx, STORY_WATERMARKS, account, dialogId);
    }

    public static boolean clearStoryIfCaughtUp(Context ctx, int account, long dialogId, int serverMaxReadId) {
        if (dialogId == 0L || serverMaxReadId <= 0) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> map = STORY_WATERMARKS.get(account);
            if (map == null) {
                return false;
            }
            Integer cur = map.get(dialogId);
            if (cur == null || serverMaxReadId < cur) {
                return false;
            }
            map.remove(dialogId);
            if (map.isEmpty()) {
                STORY_WATERMARKS.remove(account, map);
            }
            recomputeHasAnyPendingLocked();
            stagePrefOpLocked(dialogPrefKey(KEY_STORY_PREFIX, account, dialogId), PENDING_REMOVE);
            return true;
        }
    }

    public static boolean recordLocalContentRead(Context ctx, int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId <= 0 || messageId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap =
                    READ_CONTENT_IDS.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
            TreeSet<Integer> set = accMap.computeIfAbsent(dialogId, k -> new TreeSet<>());
            if (!set.add(messageId)) {
                return false;
            }
            while (set.size() > MAX_READ_CONTENT_IDS_PER_DIALOG) {
                set.pollFirst();
            }
            hasAnyPending = true;
            stagePrefOpLocked(dialogPrefKey(KEY_CONTENT_IDS_PREFIX, account, dialogId),
                    serializeMentionIdsLocked(set));
            return true;
        }
    }

    public static boolean isContentLocallyRead(Context ctx, int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId <= 0) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_CONTENT_IDS.get(account);
            if (accMap == null) {
                return false;
            }
            TreeSet<Integer> set = accMap.get(dialogId);
            return set != null && set.contains(messageId);
        }
    }

    /**
     * Records a single locally-read @mention message ID under Ghost Read (or Anti-Ping suppression)
     * so cold restarts and server dialog refreshes never resurrect the mention badge.
     */
    public static boolean recordLocalMentionRead(Context ctx, int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId <= 0 || messageId == Integer.MAX_VALUE) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            int wm = getLocalMentionReadMaxLocked(account, dialogId);
            if (wm > 0 && messageId <= wm) {
                return false;
            }
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap =
                    READ_MENTION_IDS.computeIfAbsent(account, k -> new ConcurrentHashMap<>());
            TreeSet<Integer> set = accMap.computeIfAbsent(dialogId, k -> new TreeSet<>());
            if (!set.add(messageId)) {
                return false;
            }
            while (set.size() > MAX_READ_MENTION_IDS_PER_DIALOG) {
                set.pollFirst();
            }
            hasAnyPending = true;
            String key = mentionIdsPrefKey(account, dialogId);
            String csv = serializeMentionIdsLocked(set);
            stagePrefOpLocked(key, csv);
            return true;
        }
    }

    /**
     * Records that all @mentions in {@code dialogId} up to {@code upToMessageId} (e.g. {@code top_message})
     * were locally marked as read under Ghost Mode. Pass {@code Integer.MAX_VALUE} when no top_message
     * was known yet; the next server sync with a positive top_message will clamp safely.
     */
    public static boolean recordAllMentionsRead(Context ctx, int account, long dialogId, int upToMessageId) {
        if (dialogId == 0L || upToMessageId <= 0) {
            return false;
        }
        ensureInit(ctx);
        synchronized (LOCK) {
            boolean updated = mergeMentionWatermarkLocked(account, dialogId, upToMessageId);
            boolean prunedIds = false;
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            TreeSet<Integer> remaining = null;
            if (accMap != null) {
                TreeSet<Integer> set = accMap.get(dialogId);
                if (set != null && !set.isEmpty()) {
                    while (!set.isEmpty() && set.first() <= upToMessageId) {
                        set.pollFirst();
                        prunedIds = true;
                    }
                    if (set.isEmpty()) {
                        accMap.remove(dialogId, set);
                        if (accMap.isEmpty()) {
                            READ_MENTION_IDS.remove(account, accMap);
                        }
                    } else {
                        remaining = set;
                    }
                }
            }
            if (!updated && !prunedIds) {
                return false;
            }
            hasAnyPending = true;
            String wmKey = mentionWmPrefKey(account, dialogId);
            String idsKey = mentionIdsPrefKey(account, dialogId);
            String remainingCsv = (remaining == null || remaining.isEmpty()) ? "" : serializeMentionIdsLocked(remaining);
            if (updated) {
                stagePrefOpLocked(wmKey, upToMessageId);
            }
            if (prunedIds) {
                if (remainingCsv.isEmpty()) {
                    stagePrefOpLocked(idsKey, PENDING_REMOVE);
                } else {
                    stagePrefOpLocked(idsKey, remainingCsv);
                }
            }
            return true;
        }
    }

    private static int getLocalMentionReadMaxLocked(int account, long dialogId) {
        ConcurrentHashMap<Long, Integer> map = MENTION_WATERMARKS.get(account);
        if (map == null) {
            return 0;
        }
        Integer val = map.get(dialogId);
        return val != null ? val : 0;
    }

    public static int getLocalMentionReadMax(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            return getLocalMentionReadMaxLocked(account, dialogId);
        }
    }

    public static boolean isMentionLocallyRead(Context ctx, int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId <= 0) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int wm = getLocalMentionReadMaxLocked(account, dialogId);
            if (wm > 0 && messageId <= wm) {
                return true;
            }
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            if (accMap == null) {
                return false;
            }
            TreeSet<Integer> set = accMap.get(dialogId);
            return set != null && set.contains(messageId);
        }
    }

    public static List<Integer> getLocallyReadMentionIds(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return Collections.emptyList();
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            if (accMap == null) {
                return Collections.emptyList();
            }
            TreeSet<Integer> set = accMap.get(dialogId);
            if (set == null || set.isEmpty()) {
                return Collections.emptyList();
            }
            return Collections.unmodifiableList(new ArrayList<>(set));
        }
    }

    public static boolean hasLocalMentionState(Context ctx, int account, long dialogId) {
        if (dialogId == 0L) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            if (getLocalMentionReadMaxLocked(account, dialogId) > 0) {
                return true;
            }
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            if (accMap == null) {
                return false;
            }
            TreeSet<Integer> set = accMap.get(dialogId);
            return set != null && !set.isEmpty();
        }
    }

    /**
     * Clamps a server-reported {@code unread_mentions_count} against persistent local mention reads.
     *
     * @param remainingUnreadMentionsInDb count of locally cached unread mentions not yet locally read,
     *                                    or {@code -1} when DB count is unavailable (e.g. UI-only clamp).
     */
    public static int clampServerUnreadMentionsCount(
            Context ctx,
            int account,
            long dialogId,
            int serverUnreadMentions,
            int topMessageId,
            int remainingUnreadMentionsInDb,
            boolean hasHole) {
        return clampServerUnreadMentionsCount(ctx, account, dialogId, serverUnreadMentions,
                topMessageId, remainingUnreadMentionsInDb, hasHole, true);
    }

    public static int clampServerUnreadMentionsCount(
            Context ctx,
            int account,
            long dialogId,
            int serverUnreadMentions,
            int topMessageId,
            int remainingUnreadMentionsInDb,
            boolean hasHole,
            boolean allowClearCaughtUp) {
        if (dialogId == 0L) {
            return Math.max(0, serverUnreadMentions);
        }
        if (serverUnreadMentions <= 0) {
            if (allowClearCaughtUp) {
                clearMentionsIfCaughtUp(ctx, account, dialogId, 0);
            }
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            int wm = getLocalMentionReadMaxLocked(account, dialogId);
            if (wm == Integer.MAX_VALUE || (wm > 0 && topMessageId > 0 && topMessageId <= wm)) {
                return 0;
            }
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            TreeSet<Integer> set = accMap != null ? accMap.get(dialogId) : null;
            int localReadCount = 0;
            if (set != null && !set.isEmpty()) {
                for (Integer mid : set) {
                    if (mid == null || mid <= wm) continue;
                    // Do not skip mid > topMessageId: dialog top_message can lag behind incoming mentions.
                    localReadCount++;
                }
            }
            if (wm <= 0 && localReadCount == 0) {
                return serverUnreadMentions;
            }
            if (!hasHole && remainingUnreadMentionsInDb >= 0) {
                return Math.max(0, Math.min(serverUnreadMentions, remainingUnreadMentionsInDb));
            }
            int adjusted = Math.max(0, serverUnreadMentions - localReadCount);
            if (wm > 0 && remainingUnreadMentionsInDb >= 0) {
                adjusted = Math.min(adjusted, remainingUnreadMentionsInDb);
            }
            return adjusted;
        }
    }

    public static int removeLocalMentionReadIds(
            Context ctx, int account, long dialogId, java.util.Collection<Integer> ids) {
        if (dialogId == 0L || ids == null || ids.isEmpty()) {
            return 0;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        int removed = 0;
        synchronized (LOCK) {
            ConcurrentHashMap<Long, TreeSet<Integer>> accMap = READ_MENTION_IDS.get(account);
            if (accMap == null) {
                return 0;
            }
            TreeSet<Integer> set = accMap.get(dialogId);
            if (set == null || set.isEmpty()) {
                return 0;
            }
            for (Integer mid : ids) {
                if (mid != null && set.remove(mid)) {
                    removed++;
                }
            }
            if (removed > 0) {
                if (set.isEmpty()) {
                    accMap.remove(dialogId);
                    if (accMap.isEmpty()) {
                        READ_MENTION_IDS.remove(account);
                    }
                }
                recomputeHasAnyPendingLocked();
                String idsKey = mentionIdsPrefKey(account, dialogId);
                if (set.isEmpty()) {
                    stagePrefOpLocked(idsKey, PENDING_REMOVE);
                } else {
                    stagePrefOpLocked(idsKey, serializeMentionIdsLocked(set));
                }
            }
        }
        return removed;
    }

    public static boolean clearMentionsIfCaughtUp(Context ctx, int account, long dialogId, int serverUnreadMentionsCount) {
        if (dialogId == 0L || serverUnreadMentionsCount > 0) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            boolean hadWm = false;
            ConcurrentHashMap<Long, Integer> wmMap = MENTION_WATERMARKS.get(account);
            if (wmMap != null && wmMap.remove(dialogId) != null) {
                hadWm = true;
                if (wmMap.isEmpty()) {
                    MENTION_WATERMARKS.remove(account, wmMap);
                }
            }
            boolean hadIds = false;
            ConcurrentHashMap<Long, TreeSet<Integer>> idMap = READ_MENTION_IDS.get(account);
            if (idMap != null && idMap.remove(dialogId) != null) {
                hadIds = true;
                if (idMap.isEmpty()) {
                    READ_MENTION_IDS.remove(account, idMap);
                }
            }
            if (!hadWm && !hadIds) {
                if (!initialized) {
                    stagePrefOpLocked(mentionWmPrefKey(account, dialogId), PENDING_REMOVE);
                    stagePrefOpLocked(mentionIdsPrefKey(account, dialogId), PENDING_REMOVE);
                }
                return false;
            }
            recomputeHasAnyPendingLocked();
            String wmKey = mentionWmPrefKey(account, dialogId);
            String idsKey = mentionIdsPrefKey(account, dialogId);
            if (hadWm) {
                stagePrefOpLocked(wmKey, PENDING_REMOVE);
            }
            if (hadIds) {
                stagePrefOpLocked(idsKey, PENDING_REMOVE);
            }
            return true;
        }
    }

    public static void clearMentionsForDialog(Context ctx, int account, long dialogId) {
        clearMentionsIfCaughtUp(ctx, account, dialogId, 0);
    }

    public static boolean hasPendingMentionReads(Context ctx, int account) {
        if (!hasAnyPending && (ctx == null || initialized)) {
            return false;
        }
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        if (!hasAnyPending) {
            return false;
        }
        synchronized (LOCK) {
            ConcurrentHashMap<Long, Integer> wmMap = MENTION_WATERMARKS.get(account);
            if (wmMap != null && !wmMap.isEmpty()) {
                return true;
            }
            ConcurrentHashMap<Long, TreeSet<Integer>> idMap = READ_MENTION_IDS.get(account);
            return idMap != null && !idMap.isEmpty();
        }
    }

    /**
     * Returns an immutable snapshot of dialogs with pending local mention reads for {@code account}:
     * value {@code > 0} indicates watermark (flush via {@code TL_messages_readMentions}), while
     * {@code 0} indicates individual mention IDs only (query via {@link #getLocallyReadMentionIds}).
     */
    public static Map<Long, Integer> getPendingMentionFlushDialogs(Context ctx, int account) {
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            LinkedHashMap<Long, Integer> out = new LinkedHashMap<>();
            ConcurrentHashMap<Long, Integer> wmMap = MENTION_WATERMARKS.get(account);
            if (wmMap != null) {
                for (Map.Entry<Long, Integer> e : wmMap.entrySet()) {
                    if (e.getKey() != null && e.getKey() != 0L && e.getValue() != null && e.getValue() > 0) {
                        out.put(e.getKey(), e.getValue());
                    }
                }
            }
            ConcurrentHashMap<Long, TreeSet<Integer>> idMap = READ_MENTION_IDS.get(account);
            if (idMap != null) {
                for (Map.Entry<Long, TreeSet<Integer>> e : idMap.entrySet()) {
                    if (e.getKey() != null && e.getKey() != 0L
                            && e.getValue() != null && !e.getValue().isEmpty()
                            && !out.containsKey(e.getKey())) {
                        out.put(e.getKey(), 0);
                    }
                }
            }
            return out.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(out);
        }
    }

    /**
     * Production clear: wipes all in-memory watermarks/mention-read state and clears persisted
     * SharedPreferences while keeping {@code prefs} and {@code initialized} intact.
     */
    public static void clearAll() {
        clearAll(null);
    }

    public static void clearAll(Context ctx) {
        if (ctx != null && !initialized) {
            ensureInit(ctx);
        }
        synchronized (LOCK) {
            WATERMARKS.clear();
            GHOST_ONLY_DIALOGS.clear();
            MENTION_WATERMARKS.clear();
            READ_MENTION_IDS.clear();
            TOPIC_WATERMARKS.clear();
            REACTION_WATERMARKS.clear();
            POLL_VOTE_WATERMARKS.clear();
            STORY_WATERMARKS.clear();
            READ_CONTENT_IDS.clear();
            REACTION_SUPPRESSED_COUNTS.clear();
            TOPIC_REACTION_SUPPRESSED_COUNTS.clear();
            REACTION_READ_ALL_TIME.clear();
            TOPIC_REACTION_READ_ALL_TIME.clear();
            READ_REACTION_MSG_DATES.clear();
            POLL_VOTE_SUPPRESSED_COUNTS.clear();
            TOPIC_POLL_VOTE_SUPPRESSED_COUNTS.clear();
            TOPIC_MENTION_WATERMARKS.clear();
            SERVER_UNREAD_REACTIONS.clear();
            SERVER_UNREAD_POLL_VOTES.clear();
            CLAMPED_DIALOG_OBJECTS.clear();
            PENDING_PREF_OPS.clear();
            PENDING_DROP_DISK_KEYS.clear();
            PENDING_DROP_DISK_PREFIXES.clear();
            DIRTY_PREF_OPS.clear();
            dirtyClearAll = false;
            hasAnyPending = false;
            if (pendingFlushFuture != null) {
                pendingFlushFuture.cancel(false);
                pendingFlushFuture = null;
            }
            SharedPreferences sp = prefs;
            if (sp != null) {
                pendingClearAll = false;
                try {
                    sp.edit().clear().apply();
                } catch (Throwable ignored) {}
            } else {
                pendingClearAll = true;
            }
        }
    }

    public static void resetForTests() {
        synchronized (LOCK) {
            if (pendingFlushFuture != null) {
                pendingFlushFuture.cancel(false);
                pendingFlushFuture = null;
            }
            WATERMARKS.clear();
            GHOST_ONLY_DIALOGS.clear();
            MENTION_WATERMARKS.clear();
            READ_MENTION_IDS.clear();
            TOPIC_WATERMARKS.clear();
            REACTION_WATERMARKS.clear();
            POLL_VOTE_WATERMARKS.clear();
            STORY_WATERMARKS.clear();
            READ_CONTENT_IDS.clear();
            REACTION_SUPPRESSED_COUNTS.clear();
            TOPIC_REACTION_SUPPRESSED_COUNTS.clear();
            REACTION_READ_ALL_TIME.clear();
            TOPIC_REACTION_READ_ALL_TIME.clear();
            READ_REACTION_MSG_DATES.clear();
            POLL_VOTE_SUPPRESSED_COUNTS.clear();
            TOPIC_POLL_VOTE_SUPPRESSED_COUNTS.clear();
            TOPIC_MENTION_WATERMARKS.clear();
            SERVER_UNREAD_REACTIONS.clear();
            SERVER_UNREAD_POLL_VOTES.clear();
            CLAMPED_DIALOG_OBJECTS.clear();
            PENDING_PREF_OPS.clear();
            PENDING_DROP_DISK_KEYS.clear();
            PENDING_DROP_DISK_PREFIXES.clear();
            DIRTY_PREF_OPS.clear();
            pendingClearAll = false;
            dirtyClearAll = false;
            hasAnyPending = false;
            prefs = null;
            initialized = false;
            warmStarted = false;
            warmReadyLatch = new java.util.concurrent.CountDownLatch(0);
        }
    }
}
