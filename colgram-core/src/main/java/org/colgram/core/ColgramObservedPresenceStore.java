package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Passive local tracker for real observed user activity timestamps when a peer hides their
 * exact online time behind {@code TL_userStatusRecently} / {@code LastWeek} / {@code LastMonth}.
 *
 * <p>All reads on {@link #getObservedLastSeenSec(Context, long)} are O(1) lock-free RAM lookups
 * backed by {@link ConcurrentHashMap} so {@code LocaleController.formatUserStatus} never contends
 * on SQLite or disk I/O during chat/dialog scrolling.</p>
 */
public final class ColgramObservedPresenceStore {

    public static final String PREFS_NAME = "colgram_observed_presence_v1";
    private static final String KEY_ENTRIES = "entries_v1";

    public static final int MAX_ENTRIES = 2000;
    public static final int MAX_FUTURE_SKEW_SEC = 120;
    public static final int JUST_NOW_WINDOW_SEC = 90;
    public static final int RELATIVE_MINUTES_WINDOW_SEC = 3600;
    public static final int RECENTLY_FRESHNESS_MAX_AGE_SEC = 7 * 86400;
    /** Legacy constant retained for binary/test compatibility; runtime persistence uses 60s/120s adaptive coalescing with >=5s minimum burst window. */
    public static final long PERSIST_DEBOUNCE_MS = 30_000L;
    public static final long MIN_COALESCE_WINDOW_MS = 5_000L;
    public static final long PERSIST_INTERVAL_COOL_MS = 60_000L;
    public static final long PERSIST_INTERVAL_ECO_MS = 120_000L;

    private static final Object STORE_LOCK = new Object();
    private static final ConcurrentHashMap<Long, Integer> FAST_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Byte> LAST_SOURCE = new ConcurrentHashMap<>();
    private static final LinkedHashMap<Long, Integer> LRU_ORDER =
            new LinkedHashMap<>(256, 0.75f, true);
    private static final ScheduledExecutorService PERSIST_EXECUTOR = createIdleExpiringPersistExecutor();

    private static ScheduledExecutorService createIdleExpiringPersistExecutor() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                r.run();
            }, "colgram-presence-persist");
            t.setDaemon(true);
            return t;
        });
        exec.setKeepAliveTime(30, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static volatile boolean loadedFromPrefs = false;
    private static volatile SharedPreferences testPrefsOverride = null;
    private static long lastPersistElapsedMs = 0L;
    private static boolean dirtyPendingPersist = false;
    private static ScheduledFuture<?> pendingPersistFuture = null;
    private static volatile Context pendingPersistContext = null;

    private ColgramObservedPresenceStore() {}

    /**
     * Returns {@code true} when Telegram's {@code user.status.expires} value is one of the
     * privacy-bucketed / empty sentinels rather than an exact Unix timestamp.
     */
    public static boolean isHiddenStatus(int expires) {
        return expires == 0
                || expires == -100
                || expires == -101
                || expires == -102
                || expires == -1000
                || expires == -1001
                || expires == -1002;
    }

    /**
     * Records a real observed activity timestamp (monotonic max) for a positive user ID.
     * Rejects non-positive IDs, non-positive timestamps, and timestamps skewed more than
     * {@link #MAX_FUTURE_SKEW_SEC} seconds ahead of {@code nowSec}.
     */
    public static void recordObservedActivity(Context ctx, long userId, int unixSec, int nowSec) {
        recordObservedActivityIfNewer(ctx, userId, unixSec, nowSec);
    }

    /**
     * Records a real observed activity timestamp (monotonic max) and returns {@code true}
     * iff the user's stored timestamp strictly advanced (useful for triggering UI status refresh).
     */
    public static boolean recordObservedActivityIfNewer(Context ctx, long userId, int unixSec, int nowSec) {
        return recordObservedActivityWithSource(
                ctx, userId, unixSec, nowSec, ColgramPresenceWatchlistStore.SRC_UNKNOWN);
    }

    /**
     * Source-tagged observed activity recorder. Keeps O(1) lock-free reads and forwards to
     * {@link ColgramPresenceWatchlistStore} only when {@code userId} is on the VIP watchlist.
     */
    public static boolean recordObservedActivityWithSource(
            Context ctx, long userId, int unixSec, int nowSec, byte source) {
        if (userId <= 0L || unixSec <= 0) {
            return false;
        }
        if (nowSec > 0 && unixSec > nowSec + MAX_FUTURE_SKEW_SEC) {
            return false;
        }
        ensureLoaded(ctx);
        if (source != ColgramPresenceWatchlistStore.SRC_UNKNOWN
                && ColgramPresenceWatchlistStore.isVip(userId)) {
            ColgramPresenceWatchlistStore.onObservedEvent(ctx, userId, unixSec, nowSec, source, 0);
        }
        Integer curFast = FAST_CACHE.get(userId);
        if (curFast != null && curFast >= unixSec) {
            if (curFast == unixSec && source != ColgramPresenceWatchlistStore.SRC_UNKNOWN) {
                Byte prevSrc = LAST_SOURCE.get(userId);
                if (prevSrc == null || prevSrc == ColgramPresenceWatchlistStore.SRC_UNKNOWN) {
                    LAST_SOURCE.put(userId, source);
                }
            }
            return false;
        }
        synchronized (STORE_LOCK) {
            Integer existing = LRU_ORDER.get(userId);
            if (existing != null && existing >= unixSec) {
                FAST_CACHE.put(userId, existing);
                return false;
            }
            LRU_ORDER.put(userId, unixSec);
            FAST_CACHE.put(userId, unixSec);
            if (source != ColgramPresenceWatchlistStore.SRC_UNKNOWN) {
                LAST_SOURCE.put(userId, source);
            }
            while (LRU_ORDER.size() > MAX_ENTRIES) {
                Iterator<Map.Entry<Long, Integer>> it = LRU_ORDER.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                Map.Entry<Long, Integer> eldest = it.next();
                it.remove();
                FAST_CACHE.remove(eldest.getKey());
                LAST_SOURCE.remove(eldest.getKey());
            }
            dirtyPendingPersist = true;
            if (ctx != null) {
                Context app = ctx.getApplicationContext();
                pendingPersistContext = app != null ? app : ctx;
            }
            if ((pendingPersistContext != null || testPrefsOverride != null)
                    && (pendingPersistFuture == null || pendingPersistFuture.isDone())) {
                long nowMs = System.currentTimeMillis();
                Context evalCtx = pendingPersistContext;
                boolean eco = evalCtx != null
                        && (ColgramPowerGuard.isCoolLockActive(evalCtx)
                                || ColgramPowerGuard.isWarmOrHotThermal(evalCtx)
                                || !ColgramPowerGuard.isScreenInteractive(evalCtx));
                long targetIntervalMs = eco ? PERSIST_INTERVAL_ECO_MS : PERSIST_INTERVAL_COOL_MS;
                // Always wait at least MIN_COALESCE_WINDOW_MS (5s) on leading edge after long gaps
                // so a burst of presence packets coalesces into a single disk write instead of 0ms fire!
                long delayMs = lastPersistElapsedMs == 0L
                        ? targetIntervalMs
                        : Math.max(MIN_COALESCE_WINDOW_MS, targetIntervalMs - Math.max(0L, nowMs - lastPersistElapsedMs));
                try {
                    pendingPersistFuture = PERSIST_EXECUTOR.schedule(
                            ColgramObservedPresenceStore::runBackgroundPersist,
                            delayMs,
                            TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    pendingPersistFuture = null;
                }
            }
        }
        return true;
    }

    private static void runBackgroundPersist() {
        String snapshot = null;
        Context targetCtx;
        synchronized (STORE_LOCK) {
            pendingPersistFuture = null;
            targetCtx = pendingPersistContext;
            if (!dirtyPendingPersist || (targetCtx == null && testPrefsOverride == null)) {
                return;
            }
            dirtyPendingPersist = false;
            lastPersistElapsedMs = System.currentTimeMillis();
            snapshot = encodeLocked();
        }
        if (snapshot != null) {
            writeSnapshotSafe(targetCtx, snapshot);
        }
    }

    /** Returns the latest recorded {@link ColgramPresenceWatchlistStore} source byte for {@code userId}. */
    public static byte getObservedLastSource(long userId) {
        if (userId <= 0L) return ColgramPresenceWatchlistStore.SRC_UNKNOWN;
        Byte src = LAST_SOURCE.get(userId);
        return src != null ? src.byteValue() : ColgramPresenceWatchlistStore.SRC_UNKNOWN;
    }

    /**
     * Freshness guard for compact list/subtitle rendering: prevents ancient (>7d) SQLite backfill
     * timestamps from overwriting Telegram's guaranteed {@code <=3d} {@code TL_userStatusRecently}.
     */
    public static boolean isObservedFreshForStatus(int statusExpires, int observedSec, int nowSec) {
        if (observedSec <= 0) return false;
        if ((statusExpires == -100 || statusExpires == -1000)
                && nowSec > 0
                && (nowSec - observedSec) > RECENTLY_FRESHNESS_MAX_AGE_SEC) {
            return false;
        }
        return true;
    }

    /**
     * O(1) lock-free lookup of the latest observed Unix timestamp (seconds) for {@code userId},
     * or {@code 0} when no activity has been observed locally.
     */
    public static int getObservedLastSeenSec(Context ctx, long userId) {
        if (userId <= 0L) {
            return 0;
        }
        if (!loadedFromPrefs && (ctx != null || testPrefsOverride != null)) {
            ensureLoaded(ctx);
        }
        Integer sec = FAST_CACHE.get(userId);
        return sec != null ? sec : 0;
    }

    /**
     * Formats exact relative minutes ({@code "был(а) N мин назад"} / {@code "last seen N min ago"})
     * when {@code observedSec} is between {@link #JUST_NOW_WINDOW_SEC} and
     * {@link #RELATIVE_MINUTES_WINDOW_SEC} (1 hour) ago; otherwise returns {@code formattedOnlineDate}
     * (clock time such as {@code "был(а) сегодня в 21:40"} / {@code "был(а) вчера в 18:15"}).
     */
    public static String formatRelativeMinutesOrDate(
            int observedSec,
            int nowSec,
            String formattedOnlineDate,
            boolean russian) {
        if (observedSec <= 0) {
            return null;
        }
        if (nowSec > 0) {
            int diffSec = nowSec - observedSec;
            if (diffSec < JUST_NOW_WINDOW_SEC) {
                return null;
            }
            if (diffSec < RELATIVE_MINUTES_WINDOW_SEC) {
                int mins = Math.max(1, diffSec / 60);
                return russian
                        ? ("был(а) " + mins + " мин назад")
                        : ("last seen " + mins + " min ago");
            }
        }
        return formattedOnlineDate;
    }

    /**
     * Formats an honest observed-presence string for UI display when Telegram's status is hidden,
     * or returns {@code null} if {@code observedSec <= 0} so standard {@code "был(а) недавно"} stays intact.
     */
    public static String formatObservedSuffix(
            int observedSec,
            int nowSec,
            String formattedOnlineDate,
            boolean russian) {
        if (observedSec <= 0) {
            return null;
        }
        if (nowSec > 0 && (nowSec - observedSec) < JUST_NOW_WINDOW_SEC) {
            return russian ? "замечен(а) только что" : "seen just now (observed)";
        }
        if (formattedOnlineDate == null) {
            return null;
        }
        String clean = formattedOnlineDate.trim();
        if (clean.isEmpty() || "LOC_ERR".equals(clean)) {
            return null;
        }
        String lower = clean.toLowerCase(Locale.ROOT);
        if (russian) {
            if (lower.startsWith("был") || lower.startsWith("замечен")) {
                return clean + " (замечен)";
            }
            return "был(а) " + clean + " (замечен)";
        }
        if (lower.startsWith("last seen") || lower.startsWith("seen ")) {
            return clean + " (observed)";
        }
        return "last seen " + clean + " (observed)";
    }

    /** Flushes any debounced in-memory updates immediately to SharedPreferences. */
    public static void flushNow(Context ctx) {
        Context targetCtx = ctx != null ? ctx : pendingPersistContext;
        if (targetCtx == null && testPrefsOverride == null) {
            return;
        }
        ensureLoaded(targetCtx);
        String snapshot = null;
        synchronized (STORE_LOCK) {
            if (pendingPersistFuture != null) {
                pendingPersistFuture.cancel(false);
                pendingPersistFuture = null;
            }
            if (dirtyPendingPersist) {
                dirtyPendingPersist = false;
                lastPersistElapsedMs = System.currentTimeMillis();
                snapshot = encodeLocked();
            }
        }
        if (snapshot != null) {
            writeSnapshotSafe(targetCtx, snapshot);
        }
    }

    static void setPrefsForTest(SharedPreferences sp) {
        synchronized (STORE_LOCK) {
            testPrefsOverride = sp;
            loadedFromPrefs = false;
        }
    }

    public static int sizeForTest() {
        return FAST_CACHE.size();
    }

    public static void resetForTest() {
        synchronized (STORE_LOCK) {
            if (pendingPersistFuture != null) {
                pendingPersistFuture.cancel(false);
                pendingPersistFuture = null;
            }
            pendingPersistContext = null;
            LRU_ORDER.clear();
            FAST_CACHE.clear();
            LAST_SOURCE.clear();
            loadedFromPrefs = false;
            testPrefsOverride = null;
            lastPersistElapsedMs = 0L;
            dirtyPendingPersist = false;
        }
    }

    private static SharedPreferences resolvePrefs(Context ctx) {
        SharedPreferences override = testPrefsOverride;
        if (override != null) {
            return override;
        }
        if (ctx == null) {
            return null;
        }
        Context app = ctx.getApplicationContext();
        if (app == null) {
            app = ctx;
        }
        return app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void ensureLoaded(Context ctx) {
        if (loadedFromPrefs || (ctx == null && testPrefsOverride == null)) {
            return;
        }
        synchronized (STORE_LOCK) {
            if (loadedFromPrefs) {
                return;
            }
            try {
                SharedPreferences sp = resolvePrefs(ctx);
                if (sp != null) {
                    String raw = sp.getString(KEY_ENTRIES, null);
                    if (raw != null && !raw.isEmpty()) {
                        decodeIntoLocked(raw);
                    }
                    loadedFromPrefs = true;
                }
            } catch (Throwable ignored) {
                // Unit-test Context stubs without SharedPreferences remain non-fatal in RAM mode.
            }
        }
    }

    private static void decodeIntoLocked(String raw) {
        int start = 0;
        int len = raw.length();
        while (start < len) {
            int semi = raw.indexOf(';', start);
            int end = semi >= 0 ? semi : len;
            if (end > start) {
                int colon = raw.indexOf(':', start);
                if (colon > start && colon < end - 1) {
                    try {
                        long uid = Long.parseLong(raw.substring(start, colon));
                        int sec = Integer.parseInt(raw.substring(colon + 1, end));
                        if (uid > 0L && sec > 0) {
                            Integer prev = LRU_ORDER.get(uid);
                            int merged = prev != null ? Math.max(prev, sec) : sec;
                            LRU_ORDER.put(uid, merged);
                            FAST_CACHE.put(uid, merged);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            start = end + 1;
        }
        while (LRU_ORDER.size() > MAX_ENTRIES) {
            Iterator<Map.Entry<Long, Integer>> it = LRU_ORDER.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            Map.Entry<Long, Integer> eldest = it.next();
            it.remove();
            FAST_CACHE.remove(eldest.getKey());
            LAST_SOURCE.remove(eldest.getKey());
        }
    }

    private static String encodeLocked() {
        if (LRU_ORDER.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(LRU_ORDER.size() * 20);
        for (Map.Entry<Long, Integer> entry : LRU_ORDER.entrySet()) {
            Long uid = entry.getKey();
            Integer sec = entry.getValue();
            if (uid == null || sec == null || uid <= 0L || sec <= 0) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(uid.longValue()).append(':').append(sec.intValue());
        }
        return sb.toString();
    }

    private static void writeSnapshotSafe(Context ctx, String encoded) {
        if (ctx == null && testPrefsOverride == null) {
            return;
        }
        try {
            SharedPreferences sp = resolvePrefs(ctx);
            if (sp != null) {
                SharedPreferences.Editor ed = sp.edit();
                if (ed != null) {
                    ed.putString(KEY_ENTRIES, encoded).apply();
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
