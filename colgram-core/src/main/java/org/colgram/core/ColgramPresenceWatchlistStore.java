package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java per-user VIP presence watchlist & activity history store.
 *
 * <p>Stores up to {@link #MAX_VIP_USERS} monitored contacts (fitting inside a single
 * {@code TL_users_getUsers} RPC batch with zero FloodWait risk), records a bounded 25-event
 * ring buffer per VIP with 60-second same-source coalescing, pairs Online -&gt; Offline session
 * durations, and enforces per-user notification cooldowns and live-event freshness checks.</p>
 */
public final class ColgramPresenceWatchlistStore {

    public static final String PREFS_NAME = "colgram_presence_watchlist_v1";
    private static final String KEY_STATE = "state_v1";

    public static final int MAX_VIP_USERS = 25;
    public static final int MAX_EVENTS_PER_VIP = 25;
    public static final int COALESCE_WINDOW_SEC = 60;
    public static final int DEFAULT_COOLDOWN_SEC = 300;
    public static final int LIVE_EVENT_MAX_SKEW_SEC = 120;
    public static final int MAX_SESSION_DURATION_SEC = 86_400;
    public static final long PERSIST_DEBOUNCE_MS = 30_000L;
    public static final int[] COOLDOWN_CHOICES_SEC = {180, 300, 900};

    public static final byte SRC_UNKNOWN = 0;
    public static final byte SRC_ONLINE = 1;
    public static final byte SRC_OFFLINE = 2;
    public static final byte SRC_MESSAGE = 3;
    public static final byte SRC_EDIT = 4;
    public static final byte SRC_READ_OUTBOX = 5;
    public static final byte SRC_READ_CONTENT = 6;
    public static final byte SRC_TYPING = 7;
    public static final byte SRC_REACTION = 8;
    public static final byte SRC_STORY = 9;
    public static final byte SRC_STORY_VIEW = 10;
    public static final byte SRC_PROFILE = 11;
    public static final byte SRC_GROUP_CALL = 12;
    public static final byte SRC_CALL = 13;
    public static final byte SRC_GROUP_READ = 14;

    public static final class PresenceEvent {
        public final int timestampSec;
        public final byte source;
        public final int durationSec;

        public PresenceEvent(int timestampSec, byte source, int durationSec) {
            this.timestampSec = timestampSec;
            this.source = source;
            this.durationSec = Math.max(0, durationSec);
        }
    }

    public static final class VipEntry {
        public final long userId;
        public final boolean notifyOnline;
        public final boolean notifyRead;
        public final boolean notifyTyping;
        public final int cooldownSec;
        public final int addedAtSec;
        public final int activeSessionStartSec;
        public final int lastAlertAtSec;
        public final int eventCount;

        public VipEntry(long userId, boolean notifyOnline, boolean notifyRead, boolean notifyTyping,
                        int cooldownSec, int addedAtSec, int activeSessionStartSec,
                        int lastAlertAtSec, int eventCount) {
            this.userId = userId;
            this.notifyOnline = notifyOnline;
            this.notifyRead = notifyRead;
            this.notifyTyping = notifyTyping;
            this.cooldownSec = cooldownSec;
            this.addedAtSec = addedAtSec;
            this.activeSessionStartSec = activeSessionStartSec;
            this.lastAlertAtSec = lastAlertAtSec;
            this.eventCount = eventCount;
        }
    }

    public static final class AlertDecision {
        public static final AlertDecision NONE = new AlertDecision(false, SRC_UNKNOWN, 0, 0);

        public final boolean shouldNotify;
        public final byte source;
        public final int eventSec;
        public final int durationSec;

        public AlertDecision(boolean shouldNotify, byte source, int eventSec, int durationSec) {
            this.shouldNotify = shouldNotify;
            this.source = source;
            this.eventSec = eventSec;
            this.durationSec = Math.max(0, durationSec);
        }
    }

    private static final class VipState {
        final long userId;
        boolean notifyOnline = true;
        boolean notifyRead = true;
        boolean notifyTyping = false;
        int cooldownSec = DEFAULT_COOLDOWN_SEC;
        int addedAtSec;
        int activeSessionStartSec;
        int lastAlertAtSec;
        final ArrayList<PresenceEvent> events = new ArrayList<>();

        VipState(long userId, int addedAtSec) {
            this.userId = userId;
            this.addedAtSec = addedAtSec;
        }

        VipEntry snapshot() {
            return new VipEntry(userId, notifyOnline, notifyRead, notifyTyping,
                    cooldownSec, addedAtSec, activeSessionStartSec, lastAlertAtSec, events.size());
        }
    }

    private static final Object LOCK = new Object();
    private static final ConcurrentHashMap<Long, VipState> VIP_MAP = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService PERSIST_EXEC = createPersistExecutor();

    private static volatile boolean loaded = false;
    private static volatile SharedPreferences testPrefsOverride = null;
    private static volatile Context pendingContext = null;
    private static boolean dirty = false;
    private static ScheduledFuture<?> pendingPersistFuture = null;

    private static ScheduledExecutorService createPersistExecutor() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                r.run();
            }, "colgram-vip-presence-persist");
            t.setDaemon(true);
            return t;
        });
        exec.setKeepAliveTime(30, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private ColgramPresenceWatchlistStore() {}

    public static void init(Context ctx) {
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            pendingContext = app != null ? app : ctx;
        }
        ensureLoaded(ctx);
    }

    /** O(1) lock-free, allocation-free check for whether {@code userId} is on the VIP watchlist. */
    public static boolean isVip(long userId) {
        if (userId <= 0L) return false;
        return VIP_MAP.containsKey(userId);
    }

    public static int getVipCount() {
        return VIP_MAP.size();
    }

    public static long[] getVipUserIds() {
        if (VIP_MAP.isEmpty()) return new long[0];
        synchronized (LOCK) {
            long[] out = new long[VIP_MAP.size()];
            int i = 0;
            for (Long uid : VIP_MAP.keySet()) {
                if (uid != null && uid > 0L) {
                    out[i++] = uid.longValue();
                }
            }
            if (i == out.length) return out;
            long[] trimmed = new long[i];
            System.arraycopy(out, 0, trimmed, 0, i);
            return trimmed;
        }
    }

    public static VipEntry getVipEntry(Context ctx, long userId) {
        if (userId <= 0L) return null;
        ensureLoaded(ctx);
        synchronized (LOCK) {
            VipState st = VIP_MAP.get(userId);
            return st != null ? st.snapshot() : null;
        }
    }

    public static boolean addOrEnableVip(Context ctx, long userId, int nowSec) {
        if (userId <= 0L) return false;
        ensureLoaded(ctx);
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            pendingContext = app != null ? app : ctx;
        }
        String snapshot;
        synchronized (LOCK) {
            VipState existing = VIP_MAP.get(userId);
            if (existing != null) {
                return true;
            }
            if (VIP_MAP.size() >= MAX_VIP_USERS) {
                return false;
            }
            VipState created = new VipState(userId, Math.max(0, nowSec));
            VIP_MAP.put(userId, created);
            dirty = false;
            cancelPendingPersistLocked();
            snapshot = encodeLocked();
        }
        writeImmediate(ctx, snapshot);
        return true;
    }

    public static boolean removeVip(Context ctx, long userId) {
        if (userId <= 0L) return false;
        ensureLoaded(ctx);
        String snapshot;
        synchronized (LOCK) {
            if (VIP_MAP.remove(userId) == null) {
                return false;
            }
            dirty = false;
            cancelPendingPersistLocked();
            snapshot = encodeLocked();
        }
        writeImmediate(ctx, snapshot);
        return true;
    }

    public static void updateVipOptions(Context ctx, long userId, boolean notifyOnline,
                                        boolean notifyRead, boolean notifyTyping, int cooldownSec) {
        if (userId <= 0L) return;
        ensureLoaded(ctx);
        String snapshot = null;
        int safeCooldown = normalizeCooldown(cooldownSec);
        synchronized (LOCK) {
            VipState st = VIP_MAP.get(userId);
            if (st == null) return;
            st.notifyOnline = notifyOnline;
            st.notifyRead = notifyRead;
            st.notifyTyping = notifyTyping;
            st.cooldownSec = safeCooldown;
            dirty = false;
            cancelPendingPersistLocked();
            snapshot = encodeLocked();
        }
        writeImmediate(ctx, snapshot);
    }

    public static void clearHistory(Context ctx, long userId) {
        if (userId <= 0L) return;
        ensureLoaded(ctx);
        String snapshot = null;
        synchronized (LOCK) {
            VipState st = VIP_MAP.get(userId);
            if (st == null) return;
            st.events.clear();
            st.activeSessionStartSec = 0;
            dirty = false;
            cancelPendingPersistLocked();
            snapshot = encodeLocked();
        }
        writeImmediate(ctx, snapshot);
    }

    /** Returns newest-first immutable copy of the monitored user's activity history. */
    public static List<PresenceEvent> getHistory(Context ctx, long userId) {
        if (userId <= 0L) return Collections.emptyList();
        ensureLoaded(ctx);
        synchronized (LOCK) {
            VipState st = VIP_MAP.get(userId);
            if (st == null || st.events.isEmpty()) return Collections.emptyList();
            ArrayList<PresenceEvent> out = new ArrayList<>(st.events.size());
            for (int i = st.events.size() - 1; i >= 0; i--) {
                out.add(st.events.get(i));
            }
            return Collections.unmodifiableList(out);
        }
    }

    /**
     * Records a presence event for a VIP user, pairs Online-&gt;Offline durations, coalesces
     * identical sources within {@link #COALESCE_WINDOW_SEC}, and evaluates alert eligibility.
     */
    public static AlertDecision onObservedEvent(Context ctx, long userId, int eventSec,
                                                int nowSec, byte source, int explicitDurationSec) {
        if (userId <= 0L || eventSec <= 0 || !VIP_MAP.containsKey(userId)) {
            return AlertDecision.NONE;
        }
        if (nowSec > 0 && eventSec > nowSec + LIVE_EVENT_MAX_SKEW_SEC) {
            return AlertDecision.NONE;
        }
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            pendingContext = app != null ? app : ctx;
        }
        synchronized (LOCK) {
            VipState st = VIP_MAP.get(userId);
            if (st == null) return AlertDecision.NONE;

            boolean isLive = nowSec <= 0 || Math.abs(nowSec - eventSec) <= LIVE_EVENT_MAX_SKEW_SEC;
            int durationSec = Math.max(0, Math.min(MAX_SESSION_DURATION_SEC, explicitDurationSec));
            boolean continuingOnlineSession = source == SRC_ONLINE
                    && st.activeSessionStartSec > 0
                    && (isLive || eventSec >= st.activeSessionStartSec);
            if (source == SRC_ONLINE) {
                if (isLive && (st.activeSessionStartSec <= 0 || eventSec < st.activeSessionStartSec)) {
                    st.activeSessionStartSec = eventSec;
                }
            } else if (source == SRC_OFFLINE) {
                if (st.activeSessionStartSec > 0 && eventSec >= st.activeSessionStartSec) {
                    int diff = eventSec - st.activeSessionStartSec;
                    if (diff <= MAX_SESSION_DURATION_SEC && durationSec == 0) {
                        durationSec = diff;
                    }
                }
                st.activeSessionStartSec = 0;
            }

            boolean coalesced = false;
            if (!st.events.isEmpty()) {
                PresenceEvent last = st.events.get(st.events.size() - 1);
                if (last.source == source
                        && (continuingOnlineSession
                            || Math.abs(eventSec - last.timestampSec) <= COALESCE_WINDOW_SEC)) {
                    int mergedTs = Math.max(last.timestampSec, eventSec);
                    int mergedDur = Math.max(last.durationSec, durationSec);
                    st.events.set(st.events.size() - 1, new PresenceEvent(mergedTs, source, mergedDur));
                    coalesced = true;
                }
            }
            if (!coalesced) {
                st.events.add(new PresenceEvent(eventSec, source, durationSec));
                while (st.events.size() > MAX_EVENTS_PER_VIP) {
                    st.events.remove(0);
                }
            }

            scheduleDebouncedPersistLocked(ctx);

            if (!isLive) {
                return AlertDecision.NONE;
            }
            if (!isSourceAlertEnabled(st, source)) {
                return AlertDecision.NONE;
            }
            int clockSec = nowSec > 0 ? nowSec : eventSec;
            if (st.lastAlertAtSec > 0 && clockSec >= st.lastAlertAtSec
                    && (clockSec - st.lastAlertAtSec) < st.cooldownSec) {
                return AlertDecision.NONE;
            }
            st.lastAlertAtSec = clockSec;
            return new AlertDecision(true, source, eventSec, durationSec);
        }
    }

    private static boolean isSourceAlertEnabled(VipState st, byte source) {
        switch (source) {
            case SRC_ONLINE:
            case SRC_MESSAGE:
            case SRC_EDIT:
            case SRC_REACTION:
            case SRC_STORY:
            case SRC_STORY_VIEW:
            case SRC_PROFILE:
            case SRC_GROUP_CALL:
            case SRC_CALL:
                return st.notifyOnline;
            case SRC_READ_OUTBOX:
            case SRC_READ_CONTENT:
            case SRC_GROUP_READ:
                return st.notifyRead;
            case SRC_TYPING:
                return st.notifyTyping;
            case SRC_OFFLINE:
            case SRC_UNKNOWN:
            default:
                return false;
        }
    }

    private static int normalizeCooldown(int cooldownSec) {
        if (cooldownSec <= 0) return DEFAULT_COOLDOWN_SEC;
        return Math.max(60, Math.min(3600, cooldownSec));
    }

    public static String labelForSource(byte source, int durationSec, boolean russian) {
        switch (source) {
            case SRC_ONLINE:
                return russian ? "В сети" : "Online";
            case SRC_OFFLINE:
                if (durationSec >= 60) {
                    int mins = durationSec / 60;
                    return russian
                            ? ("Вышел из сети (был " + mins + " мин)")
                            : ("Went offline (" + mins + " min)");
                }
                if (durationSec > 0) {
                    return russian
                            ? ("Вышел из сети (был " + durationSec + " сек)")
                            : ("Went offline (" + durationSec + "s)");
                }
                return russian ? "Вышел из сети" : "Went offline";
            case SRC_MESSAGE:
                return russian ? "Отправил сообщение" : "Sent a message";
            case SRC_EDIT:
                return russian ? "Изменил сообщение" : "Edited a message";
            case SRC_READ_OUTBOX:
                return russian ? "Прочитал ваше сообщение" : "Read your message";
            case SRC_READ_CONTENT:
                return russian ? "Открыл голосовое / кружок" : "Opened voice / round video";
            case SRC_TYPING:
                return russian ? "Печатал / записывал" : "Typing / recording";
            case SRC_REACTION:
                return russian ? "Поставил реакцию" : "Added a reaction";
            case SRC_STORY:
                return russian ? "Опубликовал историю" : "Posted a story";
            case SRC_STORY_VIEW:
                return russian ? "Посмотрел вашу историю" : "Viewed your story";
            case SRC_PROFILE:
                return russian ? "Обновил профиль" : "Updated profile";
            case SRC_GROUP_CALL:
                return russian ? "Вошёл в голосовой чат" : "Joined voice chat";
            case SRC_CALL:
                return russian ? "Звонок" : "Call";
            case SRC_GROUP_READ:
                return russian ? "Прочитал в группе" : "Read in group";
            case SRC_UNKNOWN:
            default:
                return russian ? "Активность" : "Activity";
        }
    }

    public static void flushNow(Context ctx) {
        Context target = ctx != null ? ctx : pendingContext;
        if (target == null && testPrefsOverride == null) return;
        ensureLoaded(target);
        String snapshot = null;
        synchronized (LOCK) {
            cancelPendingPersistLocked();
            if (dirty) {
                dirty = false;
                snapshot = encodeLocked();
            }
        }
        if (snapshot != null) {
            writeImmediate(target, snapshot);
        }
    }

    static void setTestPrefsForTest(SharedPreferences sp) {
        synchronized (LOCK) {
            testPrefsOverride = sp;
            loaded = false;
        }
    }

    public static void resetForTest() {
        synchronized (LOCK) {
            cancelPendingPersistLocked();
            VIP_MAP.clear();
            dirty = false;
            loaded = false;
            testPrefsOverride = null;
            pendingContext = null;
        }
    }

    private static void cancelPendingPersistLocked() {
        if (pendingPersistFuture != null) {
            pendingPersistFuture.cancel(false);
            pendingPersistFuture = null;
        }
    }

    private static void scheduleDebouncedPersistLocked(Context ctx) {
        dirty = true;
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            pendingContext = app != null ? app : ctx;
        }
        if ((pendingContext == null && testPrefsOverride == null)
                || (pendingPersistFuture != null && !pendingPersistFuture.isDone())) {
            return;
        }
        try {
            pendingPersistFuture = PERSIST_EXEC.schedule(
                    () -> flushNow(pendingContext), PERSIST_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            pendingPersistFuture = null;
        }
    }

    private static SharedPreferences resolvePrefs(Context ctx) {
        SharedPreferences ov = testPrefsOverride;
        if (ov != null) return ov;
        if (ctx == null) return null;
        Context app = ctx.getApplicationContext();
        return (app != null ? app : ctx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void ensureLoaded(Context ctx) {
        if (loaded || (ctx == null && testPrefsOverride == null)) return;
        synchronized (LOCK) {
            if (loaded) return;
            try {
                SharedPreferences sp = resolvePrefs(ctx);
                if (sp != null) {
                    String raw = sp.getString(KEY_STATE, null);
                    if (raw != null && !raw.isEmpty()) {
                        decodeLocked(raw);
                    }
                    loaded = true;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeImmediate(Context ctx, String snapshot) {
        if (snapshot == null || (ctx == null && testPrefsOverride == null)) return;
        try {
            SharedPreferences sp = resolvePrefs(ctx);
            if (sp != null) {
                SharedPreferences.Editor ed = sp.edit();
                if (ed != null) {
                    ed.putString(KEY_STATE, snapshot).apply();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String encodeLocked() {
        if (VIP_MAP.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(VIP_MAP.size() * 96);
        Map<Long, VipState> sorted = new LinkedHashMap<>(VIP_MAP);
        for (VipState st : sorted.values()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(st.userId)
                    .append('|').append(st.notifyOnline ? 1 : 0)
                    .append('|').append(st.notifyRead ? 1 : 0)
                    .append('|').append(st.notifyTyping ? 1 : 0)
                    .append('|').append(st.cooldownSec)
                    .append('|').append(st.addedAtSec)
                    .append('|').append(st.activeSessionStartSec)
                    .append('|').append(st.lastAlertAtSec)
                    .append('|');
            for (int i = 0; i < st.events.size(); i++) {
                if (i > 0) sb.append(',');
                PresenceEvent ev = st.events.get(i);
                sb.append(ev.timestampSec).append(':').append(ev.source).append(':').append(ev.durationSec);
            }
        }
        return sb.toString();
    }

    private static void decodeLocked(String raw) {
        String[] lines = raw.split("\n");
        for (String line : lines) {
            if (line == null || line.isEmpty() || VIP_MAP.size() >= MAX_VIP_USERS) continue;
            String[] parts = line.split("\\|", -1);
            if (parts.length < 8) continue;
            try {
                long uid = Long.parseLong(parts[0].trim());
                if (uid <= 0L) continue;
                VipState st = new VipState(uid, Integer.parseInt(parts[5].trim()));
                st.notifyOnline = "1".equals(parts[1].trim());
                st.notifyRead = "1".equals(parts[2].trim());
                st.notifyTyping = "1".equals(parts[3].trim());
                st.cooldownSec = normalizeCooldown(Integer.parseInt(parts[4].trim()));
                st.activeSessionStartSec = Math.max(0, Integer.parseInt(parts[6].trim()));
                st.lastAlertAtSec = Math.max(0, Integer.parseInt(parts[7].trim()));
                if (parts.length >= 9 && !parts[8].isEmpty()) {
                    String[] evs = parts[8].split(",");
                    for (String evRaw : evs) {
                        String[] ef = evRaw.split(":");
                        if (ef.length < 2) continue;
                        int ts = Integer.parseInt(ef[0].trim());
                        byte src = Byte.parseByte(ef[1].trim());
                        int dur = ef.length >= 3 ? Math.max(0, Integer.parseInt(ef[2].trim())) : 0;
                        if (ts > 0) {
                            st.events.add(new PresenceEvent(ts, src, dur));
                        }
                    }
                    while (st.events.size() > MAX_EVENTS_PER_VIP) {
                        st.events.remove(0);
                    }
                }
                VIP_MAP.put(uid, st);
            } catch (NumberFormatException ignored) {
            }
        }
    }
}
