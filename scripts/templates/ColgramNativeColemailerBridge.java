package org.telegram.messenger;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramAutoReplyPolicy;
import org.colgram.core.ColgramBootReceiver;
import org.colgram.core.ColgramInternalReceiver;
import org.colgram.core.ColgramBotChatIdPolicy;
import org.colgram.core.ColgramColemailerEngine;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramCrashGuard;
import org.colgram.core.ColgramDpiBypass;
import org.colgram.core.ColgramFileSafetyPolicy;
import org.colgram.core.ColgramForegroundService;
import org.colgram.core.ColgramGhostMode;
import org.colgram.core.ColgramHookHandler;
import org.colgram.core.ColgramHttp;
import org.colgram.core.ColgramLocalReadStore;
import org.colgram.core.ColgramPowerGuard;
import org.colgram.core.ColgramPremiumConfig;
import org.colgram.core.ColgramSessionHygiene;
import org.colgram.core.ColgramShieldConfig;
import org.colgram.core.ColgramSpamGuard;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ColgramMenuChrome;
import org.telegram.ui.ColgramUiKit;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native Java bridge connecting ColgramColemailerEngine & ColgramSpamGuard to
 * Telegram 12.10.6 MTProto / Bot API, chat commands, folder sync, notification suppression,
 * and 1-on-1 DM instant auto-delete mute.
 */
public final class ColgramNativeColemailerBridge {

    private static final String TAG = "ColgramColemailer";
    private static final long FOLDER_SYNC_MIN_INTERVAL_MS = 30_000L;
    private static final long[] lastFolderSyncMsByAccount = new long[5];
    private static final long TOO_LONG_RECONCILE_DEBOUNCE_MS = 5_000L;
    private static final long PENDING_CLIENT_SEND_TTL_MS = 60_000L;
    private static final long PENDING_AUTO_DELETE_TTL_MS = 10 * 60_000L;
    private static final int MAX_BOUNDED_AUX_ENTRIES = 256;
    private static final int MAX_PENDING_REPLY_ENTRIES = 32;
    private static final int MAX_MENTION_BATCH_PER_DIALOG = 128;
    private static final long ZERO_DISPATCH_SPIN_GUARD_MS = 2_000L;
    private static final long THERMAL_TICK_FLOOR_MS = 10_000L;
    private static final int BROADCAST_ALARM_REQUEST_CODE = 771043;
    private static final String BROADCAST_WAKELOCK_TAG = "colgram:broadcast_dispatch";
    private static final long ACCOUNT_MASK_RETRY_DELAY_MS = 2_500L;
    private static final int ACCOUNT_MASK_MAX_RETRIES = 5;
    private static final long ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS = 15_000L;
    private static final long QUEUED_DISPATCH_WAKELOCK_BUFFER_MS = 20_000L;
    private static final long ALARM_DISPATCH_WAKELOCK_MS = 15_000L;
    private static final long DEFERRED_WAKE_THRESHOLD_MS = 15_000L;
    private static final long MAX_BOUNDED_WAKELOCK_MS = 15_000L;
    private static final long NOTIF_PROGRESS_THROTTLE_MS = 1_500L;

    private static final Runnable scheduledTickRunnable = ColgramNativeColemailerBridge::runDueBroadcastsOnUi;
    private static final Runnable accountMaskRetryRunnable = () -> rescheduleScheduler(false);
    private static final AtomicInteger accountMaskRetryCount = new AtomicInteger(0);
    private static final Object dispatchWakeLockLock = new Object();
    private static PowerManager.WakeLock dispatchWakeLock = null;
    private static long dispatchWakeLockExpiresAtMs = 0L;
    private static volatile long lastNotifProgressUpdateMs = 0L;

    private static ScheduledThreadPoolExecutor createIdleExpiringScheduler(String threadName) {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(() -> {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                r.run();
            }, threadName);
            t.setDaemon(true);
            return t;
        });
        exec.setKeepAliveTime(30, TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static final ScheduledExecutorService broadcastExecutor =
            createIdleExpiringScheduler("colgram-broadcaster");
    private static final ScheduledExecutorService mentionClearExecutor =
            createIdleExpiringScheduler("colgram-mention-clear");
    private static final AtomicLong broadcastEpoch = new AtomicLong(1L);
    private static final AtomicInteger queuedBroadcastCount = new AtomicInteger(0);
    private static final AtomicInteger activeDispatchCount = new AtomicInteger(0);
    private static volatile long earliestDeferredDispatchAtMs = 0L;
    private static final Set<String> inFlightBroadcastKeys = ConcurrentHashMap.newKeySet();

    private static final class PendingAutoDelete {
        final int delaySec;
        final long createdAtMs;

        PendingAutoDelete(int delaySec, long createdAtMs) {
            this.delaySec = delaySec;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final ConcurrentHashMap<String, PendingAutoDelete> pendingAutoDeleteSecByDialog = new ConcurrentHashMap<>();
    private static volatile long nextBroadcastReadyAtMs = 0L;

    private static final class PendingClientSend {
        final String campaignName;
        final String chatTitle;
        final long prevLastSentSec;
        final long dispatchedAtMs;

        PendingClientSend(String campaignName, String chatTitle, long prevLastSentSec, long dispatchedAtMs) {
            this.campaignName = campaignName;
            this.chatTitle = chatTitle == null ? "" : chatTitle;
            this.prevLastSentSec = prevLastSentSec;
            this.dispatchedAtMs = dispatchedAtMs;
        }
    }

    public static final class FolderInfo {
        public final int id;
        public final String name;
        public final int chatCount;

        public FolderInfo(int id, String name, int chatCount) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.chatCount = chatCount;
        }
    }

    public static final class RunSnapshot {
        public final boolean running;
        public final boolean paused;
        public final String campaignName;
        public final int total;
        public final int processed;
        public final int sent;
        public final int failed;
        public final int skipped;
        public final String currentChatTitle;
        public final long startedAtMs;

        public RunSnapshot(boolean running, boolean paused, String campaignName,
                           int total, int processed, int sent, int failed, int skipped,
                           String currentChatTitle, long startedAtMs) {
            this.running = running;
            this.paused = paused;
            this.campaignName = campaignName == null ? "" : campaignName;
            this.total = total;
            this.processed = processed;
            this.sent = sent;
            this.failed = failed;
            this.skipped = skipped;
            this.currentChatTitle = currentChatTitle == null ? "" : currentChatTitle;
            this.startedAtMs = startedAtMs;
        }
    }

    private static final ConcurrentHashMap<String, PendingClientSend> lastDispatchedCampaignByDialog = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> lastTooLongReconcileMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> lastTooLongReconcileMentionCount = new ConcurrentHashMap<>();
    private static final int MAX_RECONCILE_DIALOGS_PER_PASS = 40;
    private static final long RECONCILE_DIALOG_SPACING_MS = 250L;
    private static final Set<String> inFlightReconcileKeys = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> pendingReconcileByAccount = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, java.util.concurrent.atomic.AtomicBoolean> reconcileFlushScheduledByAccount = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<Integer>> pendingMentionClearIds = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, java.util.LinkedHashSet<Integer>> pendingMentionRetryIds = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ScheduledFuture<?>> pendingMentionRetryFutures = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> pendingMentionRetryAttempts = new ConcurrentHashMap<>();
    private static final int MAX_MENTION_CLEAR_RETRIES = 3;
    private static final long MENTION_CLEAR_RETRY_BASE_MS = 1_500L;
    private static final int MAX_READ_CONTENTS_CHUNK = 100;
    private static final long RECENT_SERVER_CLEAR_TTL_MS = 300_000L;
    private static final int MAX_RECENT_SERVER_CLEARED = 512;
    private static final long CONNECT_RECONCILE_DEBOUNCE_MS = 20_000L;
    private static final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, Integer>> serverUnreadMentionsByAccount =
            new ConcurrentHashMap<>();
    private static final LinkedHashMap<String, Long> recentlyServerClearedMsgKeys =
            new LinkedHashMap<>(64, 0.75f, true);
    private static final long[] lastConnectReconcileMsByAccount = new long[8];
    private static final Object mentionBatchLock = new Object();
    private static final ThreadLocal<Boolean> inBangCommandReply = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final Object activeRunLock = new Object();
    private static final class ActiveRunState {
        final long epoch;
        final long bEpoch;
        final int account;
        final String campaignName;
        final List<ColgramColemailerEngine.DialogCandidate> targets;
        final int minSec;
        final int maxSec;
        final int batchSize;
        final int batchPauseSec;
        int nextIndex = 0;
        int sentInBatch = 0;
        int processed = 0;
        int sent = 0;
        int failed = 0;
        int skipped = 0;
        boolean workerActive = false;
        final java.util.ArrayList<ColgramColemailerEngine.DialogCandidate> floodDeferredQueue = new java.util.ArrayList<>();
        final java.util.HashSet<Long> floodDeferredIds = new java.util.HashSet<>();

        ActiveRunState(long epoch, long bEpoch, int account, String campaignName,
                       List<ColgramColemailerEngine.DialogCandidate> targets,
                       int minSec, int maxSec, int batchSize, int batchPauseSec) {
            this.epoch = epoch;
            this.bEpoch = bEpoch;
            this.account = account;
            this.campaignName = campaignName;
            this.targets = targets;
            this.minSec = minSec;
            this.maxSec = maxSec;
            this.batchSize = batchSize;
            this.batchPauseSec = batchPauseSec;
        }
    }
    private static ActiveRunState activeRunState = null;
    private static volatile boolean activeRunRunning = false;
    private static volatile boolean activeRunPaused = false;
    private static volatile long activeRunEpoch = 0L;
    private static volatile String activeRunCampaign = "";
    private static volatile int activeRunTotal = 0;
    private static volatile int activeRunProcessed = 0;
    private static volatile int activeRunSent = 0;
    private static volatile int activeRunFailed = 0;
    private static volatile int activeRunSkipped = 0;
    private static volatile String activeRunCurrentTitle = "";
    private static volatile long activeRunStartedAtMs = 0L;
    private static volatile Runnable runProgressListener = null;
    private static final java.util.concurrent.CopyOnWriteArraySet<Runnable> broadcastStateListeners =
            new java.util.concurrent.CopyOnWriteArraySet<>();
    private static final Object schedulerAlarmLock = new Object();
    private static volatile long nextScheduledRunAtMs = 0L;
    public static final String MAILER_MEDIA_DIR_NAME = "colgram_mailer_media";

    private static final Map<String, Long> recentIncomingDedupe = new LinkedHashMap<String, Long>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 256;
        }
    };

    private static final int SPAM_REPORT_CACHE_MAX = 512;
    private static final long SPAM_REPORT_CACHE_TTL_MS = 120_000L;
    private static final long SUPPRESS_VERDICT_POSITIVE_TTL_MS = 120_000L;
    private static final long SUPPRESS_VERDICT_NEGATIVE_TTL_MS = 15_000L;
    private static final int SHADOW_LIVE_WINDOW_SEC = 120;

    private static volatile long observedAntiPingConfigVersion = -1L;
    private static volatile boolean observedSpamGuardEnabled = true;
    private static volatile boolean observedSaveLeadsEnabled = false;
    private static volatile boolean observedBlockSponsoredAdsEnabled = false;

    private static long currentAntiPingCacheEpoch() {
        return ColgramShieldConfig.getAntiPingConfigVersion();
    }

    private static boolean isSameAntiPingConfigSnapshot(long ver, boolean guardOn, boolean saveLeads, boolean blockAds) {
        return ColgramShieldConfig.getAntiPingConfigVersion() == ver
                && ColgramConfig.isSpamGuardEnabled() == guardOn
                && ColgramConfig.isSaveLeadsEnabled() == saveLeads
                && ColgramPremiumConfig.isBlockSponsoredAdsEnabled() == blockAds;
    }

    private static final class CachedSpamVerdict {
        final ColgramSpamGuard.SpamReport report;
        final String pingKind;
        final boolean isPing;
        final boolean hiddenEntity;
        final boolean allowLeadCheck;
        final long createdAtMs;

        CachedSpamVerdict(ColgramSpamGuard.SpamReport report, String pingKind, boolean isPing,
                          boolean hiddenEntity, boolean allowLeadCheck, long createdAtMs) {
            this.report = report;
            this.pingKind = pingKind;
            this.isPing = isPing;
            this.hiddenEntity = hiddenEntity;
            this.allowLeadCheck = allowLeadCheck;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final class CachedSuppressVerdict {
        final boolean suppress;
        final boolean isFcm;
        final boolean mentioned;
        final long createdAtMs;

        CachedSuppressVerdict(boolean suppress, boolean isFcm, boolean mentioned, long createdAtMs) {
            this.suppress = suppress;
            this.isFcm = isFcm;
            this.mentioned = mentioned;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final Map<String, CachedSpamVerdict> spamReportLruCache =
            new LinkedHashMap<String, CachedSpamVerdict>(SPAM_REPORT_CACHE_MAX, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSpamVerdict> eldest) {
                    return size() > SPAM_REPORT_CACHE_MAX;
                }
            };

    private static final Map<String, CachedSpamVerdict> earlyAdReportLruCache =
            new LinkedHashMap<String, CachedSpamVerdict>(SPAM_REPORT_CACHE_MAX, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSpamVerdict> eldest) {
                    return size() > SPAM_REPORT_CACHE_MAX;
                }
            };

    private static final Map<String, CachedSuppressVerdict> recentSuppressVerdicts =
            new LinkedHashMap<String, CachedSuppressVerdict>(512, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSuppressVerdict> eldest) {
                    return size() > SPAM_REPORT_CACHE_MAX;
                }
            };

    private static void logAntiPingDebug(String message) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.d(TAG + ": " + message);
        }
    }

    private static void logAntiPingError(String context, Throwable tr) {
        if (BuildVars.LOGS_ENABLED) {
            FileLog.e(TAG + ": " + context, tr);
        } else {
            ColgramCrashGuard.recordNonFatal("antiping_" + context, tr);
        }
    }

    /** Clears all Anti-Ping verdict caches (called when toggles/config change). */
    public static void invalidateAntiPingCaches() {
        synchronized (spamReportLruCache) {
            spamReportLruCache.clear();
        }
        synchronized (earlyAdReportLruCache) {
            earlyAdReportLruCache.clear();
        }
        synchronized (recentSuppressVerdicts) {
            recentSuppressVerdicts.clear();
        }
        lastTooLongReconcileMs.clear();
        lastTooLongReconcileMentionCount.clear();
        synchronized (mentionBatchLock) {
            recentlyServerClearedMsgKeys.clear();
        }
    }

    /** Records raw pre-clamp server unread_mentions_count for a group dialog. */
    public static void recordServerUnreadMentions(int account, long dialogId, int rawServerCount) {
        if (dialogId >= 0L || rawServerCount <= 0) return;
        ConcurrentHashMap<Long, Integer> map =
                serverUnreadMentionsByAccount.computeIfAbsent(account, a -> new ConcurrentHashMap<>());
        if (map.size() >= MAX_BOUNDED_AUX_ENTRIES && !map.containsKey(dialogId)) {
            long minDid = 0L;
            int minCount = Integer.MAX_VALUE;
            for (Map.Entry<Long, Integer> e : map.entrySet()) {
                int c = e.getValue() == null ? 0 : e.getValue();
                if (c < minCount) {
                    minCount = c;
                    minDid = e.getKey();
                }
            }
            if (rawServerCount <= minCount) return;
            if (minDid != 0L) map.remove(minDid);
        }
        map.merge(dialogId, rawServerCount, Math::max);
    }

    public static void clearServerUnreadMentions(int account, long dialogId) {
        if (dialogId >= 0L) return;
        ConcurrentHashMap<Long, Integer> map = serverUnreadMentionsByAccount.get(account);
        if (map != null) {
            map.remove(dialogId);
        }
    }

    public static void decrementServerUnreadMentions(int account, long dialogId, int clearedCount) {
        if (dialogId >= 0L || clearedCount <= 0) return;
        ConcurrentHashMap<Long, Integer> map = serverUnreadMentionsByAccount.get(account);
        if (map == null) return;
        map.computeIfPresent(dialogId, (k, cur) -> {
            int next = (cur == null ? 0 : cur) - clearedCount;
            return next > 0 ? next : null;
        });
    }

    public static int getKnownServerUnreadMentions(int account, long dialogId) {
        if (dialogId >= 0L) return 0;
        ConcurrentHashMap<Long, Integer> map = serverUnreadMentionsByAccount.get(account);
        if (map == null) return 0;
        Integer v = map.get(dialogId);
        return v == null ? 0 : Math.max(0, v);
    }

    private static void pruneRecentServerClearedLocked(long nowMs) {
        if (recentlyServerClearedMsgKeys.isEmpty()) return;
        java.util.Iterator<Map.Entry<String, Long>> it = recentlyServerClearedMsgKeys.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            Long ts = e.getValue();
            if (ts == null || (nowMs - ts) > RECENT_SERVER_CLEAR_TTL_MS) {
                it.remove();
            } else {
                break;
            }
        }
        while (recentlyServerClearedMsgKeys.size() > MAX_RECENT_SERVER_CLEARED) {
            java.util.Iterator<Map.Entry<String, Long>> oldest = recentlyServerClearedMsgKeys.entrySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
        }
    }

    private static boolean isRecentlyServerCleared(int account, long dialogId, int msgId, long nowMs) {
        if (msgId <= 0) return false;
        String k = account + ":" + dialogId + ":" + msgId;
        synchronized (mentionBatchLock) {
            pruneRecentServerClearedLocked(nowMs);
            Long ts = recentlyServerClearedMsgKeys.get(k);
            return ts != null && (nowMs - ts) <= RECENT_SERVER_CLEAR_TTL_MS;
        }
    }

    private static List<Integer> filterAndMarkRecentServerCleared(int account, long dialogId,
                                                                   List<Integer> ids, boolean force) {
        long nowMs = System.currentTimeMillis();
        List<Integer> out = new ArrayList<>(ids.size());
        synchronized (mentionBatchLock) {
            pruneRecentServerClearedLocked(nowMs);
            for (int i = 0, n = ids.size(); i < n; i++) {
                Integer idObj = ids.get(i);
                if (idObj == null || idObj <= 0) continue;
                String k = account + ":" + dialogId + ":" + idObj;
                if (!force) {
                    Long ts = recentlyServerClearedMsgKeys.get(k);
                    if (ts != null && (nowMs - ts) <= RECENT_SERVER_CLEAR_TTL_MS) {
                        continue;
                    }
                }
                if (!out.contains(idObj)) {
                    out.add(idObj);
                    recentlyServerClearedMsgKeys.put(k, nowMs);
                }
            }
            while (recentlyServerClearedMsgKeys.size() > MAX_RECENT_SERVER_CLEARED) {
                java.util.Iterator<Map.Entry<String, Long>> oldest = recentlyServerClearedMsgKeys.entrySet().iterator();
                if (!oldest.hasNext()) break;
                oldest.next();
                oldest.remove();
            }
        }
        return out;
    }

    private static void unmarkRecentServerCleared(int account, long dialogId, List<Integer> ids) {
        if (ids == null || ids.isEmpty()) return;
        synchronized (mentionBatchLock) {
            for (int i = 0, n = ids.size(); i < n; i++) {
                Integer idObj = ids.get(i);
                if (idObj != null && idObj > 0) {
                    recentlyServerClearedMsgKeys.remove(account + ":" + dialogId + ":" + idObj);
                }
            }
        }
    }

    private static void syncAntiPingCacheEpoch() {
        long ver = ColgramShieldConfig.getAntiPingConfigVersion();
        boolean guardOn = ColgramConfig.isSpamGuardEnabled();
        boolean saveLeads = ColgramConfig.isSaveLeadsEnabled();
        boolean blockAds = ColgramPremiumConfig.isBlockSponsoredAdsEnabled();
        if (observedAntiPingConfigVersion != ver
                || observedSpamGuardEnabled != guardOn
                || observedSaveLeadsEnabled != saveLeads
                || observedBlockSponsoredAdsEnabled != blockAds) {
            observedAntiPingConfigVersion = ver;
            observedSpamGuardEnabled = guardOn;
            observedSaveLeadsEnabled = saveLeads;
            observedBlockSponsoredAdsEnabled = blockAds;
            invalidateAntiPingCaches();
        }
    }

    private static CachedSpamVerdict getCachedSpamVerdict(String key, boolean needLeadCheck, long nowMs) {
        if (key == null) return null;
        syncAntiPingCacheEpoch();
        synchronized (spamReportLruCache) {
            CachedSpamVerdict entry = spamReportLruCache.get(key);
            if (entry == null) return null;
            if ((nowMs - entry.createdAtMs) > SPAM_REPORT_CACHE_TTL_MS) {
                spamReportLruCache.remove(key);
                return null;
            }
            if (needLeadCheck && !entry.allowLeadCheck) {
                return null;
            }
            return entry;
        }
    }

    private static void putCachedSpamVerdict(String key, CachedSpamVerdict verdict) {
        if (key == null || verdict == null) return;
        synchronized (spamReportLruCache) {
            spamReportLruCache.put(key, verdict);
        }
    }

    private static CachedSpamVerdict getCachedEarlyAdReport(String key, long nowMs) {
        if (key == null) return null;
        syncAntiPingCacheEpoch();
        synchronized (earlyAdReportLruCache) {
            CachedSpamVerdict entry = earlyAdReportLruCache.get(key);
            if (entry == null) return null;
            if ((nowMs - entry.createdAtMs) > SPAM_REPORT_CACHE_TTL_MS) {
                earlyAdReportLruCache.remove(key);
                return null;
            }
            return entry;
        }
    }

    private static void putCachedEarlyAdReport(String key, CachedSpamVerdict verdict) {
        if (key == null || verdict == null) return;
        synchronized (earlyAdReportLruCache) {
            earlyAdReportLruCache.put(key, verdict);
        }
    }

    private static Boolean getCachedSuppressVerdict(String key, boolean isFcm, boolean mentioned, long nowMs) {
        if (key == null) return null;
        syncAntiPingCacheEpoch();
        synchronized (recentSuppressVerdicts) {
            CachedSuppressVerdict entry = recentSuppressVerdicts.get(key);
            if (entry == null) return null;
            long ttl = entry.suppress ? SUPPRESS_VERDICT_POSITIVE_TTL_MS : SUPPRESS_VERDICT_NEGATIVE_TTL_MS;
            if ((nowMs - entry.createdAtMs) > ttl) {
                recentSuppressVerdicts.remove(key);
                return null;
            }
            // Positive suppression stays sticky regardless of FCM flag; negative verdicts must match state.
            if (entry.suppress) {
                return Boolean.TRUE;
            }
            if (entry.isFcm != isFcm || entry.mentioned != mentioned) {
                return null;
            }
            return Boolean.FALSE;
        }
    }

    private static void putCachedSuppressVerdict(String key, boolean suppress, boolean isFcm, boolean mentioned, long nowMs) {
        if (key == null) return;
        synchronized (recentSuppressVerdicts) {
            recentSuppressVerdicts.put(key, new CachedSuppressVerdict(suppress, isFcm, mentioned, nowMs));
        }
    }

    private static final Map<String, WeakReference<MessageObject>> pendingReplyByDialog =
            new LinkedHashMap<String, WeakReference<MessageObject>>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, WeakReference<MessageObject>> eldest) {
                    return size() > MAX_PENDING_REPLY_ENTRIES;
                }
            };
    private static final Map<String, Boolean> activeGatekeeperDialogs =
            new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_BOUNDED_AUX_ENTRIES;
                }
            };
    private static volatile List<List<ColgramColemailerEngine.ButtonSpec>> draftButtons = Collections.emptyList();

    private static void putPendingClientSendBounded(String key, PendingClientSend value, long nowMs) {
        if (lastDispatchedCampaignByDialog.size() >= MAX_BOUNDED_AUX_ENTRIES) {
            lastDispatchedCampaignByDialog.entrySet().removeIf(
                    e -> e.getValue() == null || (nowMs - e.getValue().dispatchedAtMs) > PENDING_CLIENT_SEND_TTL_MS);
            if (lastDispatchedCampaignByDialog.size() >= MAX_BOUNDED_AUX_ENTRIES) {
                java.util.Iterator<String> it = lastDispatchedCampaignByDialog.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        lastDispatchedCampaignByDialog.put(key, value);
    }

    private static void putPendingAutoDeleteBounded(String key, int delaySec, long nowMs) {
        if (pendingAutoDeleteSecByDialog.size() >= MAX_BOUNDED_AUX_ENTRIES) {
            pendingAutoDeleteSecByDialog.entrySet().removeIf(
                    e -> e.getValue() == null || (nowMs - e.getValue().createdAtMs) > PENDING_AUTO_DELETE_TTL_MS);
            if (pendingAutoDeleteSecByDialog.size() >= MAX_BOUNDED_AUX_ENTRIES) {
                java.util.Iterator<String> it = pendingAutoDeleteSecByDialog.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        pendingAutoDeleteSecByDialog.put(key, new PendingAutoDelete(delaySec, nowMs));
    }

    private static void putTooLongReconcileBounded(String key, long nowMs, int unreadMentionsCount) {
        if (lastTooLongReconcileMs.size() >= MAX_BOUNDED_AUX_ENTRIES) {
            lastTooLongReconcileMs.entrySet().removeIf(
                    e -> e.getValue() == null || (nowMs - e.getValue()) > TOO_LONG_RECONCILE_DEBOUNCE_MS * 4L);
            lastTooLongReconcileMentionCount.keySet().retainAll(lastTooLongReconcileMs.keySet());
            if (lastTooLongReconcileMs.size() >= MAX_BOUNDED_AUX_ENTRIES) {
                java.util.Iterator<String> it = lastTooLongReconcileMs.keySet().iterator();
                if (it.hasNext()) {
                    String evicted = it.next();
                    it.remove();
                    lastTooLongReconcileMentionCount.remove(evicted);
                }
            }
        }
        lastTooLongReconcileMs.put(key, nowMs);
        lastTooLongReconcileMentionCount.put(key, unreadMentionsCount);
    }

    private static boolean isActiveGatekeeperDialog(String key) {
        synchronized (activeGatekeeperDialogs) {
            return activeGatekeeperDialogs.containsKey(key);
        }
    }

    private static void markActiveGatekeeperDialog(String key) {
        synchronized (activeGatekeeperDialogs) {
            activeGatekeeperDialogs.put(key, Boolean.TRUE);
        }
    }

    private ColgramNativeColemailerBridge() {}

    private static String accountKey(int account, long dialogId) {
        return account + ":" + dialogId;
    }

    /** Never allow Saved Messages, Secret Chats, Folders, or official Telegram service dialogs as broadcast/auto targets. */
    private static boolean isBlockedTargetDialog(int account, long dialogId) {
        if (dialogId == 0L || DialogObject.isEncryptedDialog(dialogId)
                || DialogObject.isFolderDialogId(dialogId)
                || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) {
            return true;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        return selfId == 0L || dialogId == selfId;
    }

    /**
     * Event-driven scheduler entry point (backwards-compatible name):
     * Schedules ONE exact delayed UI runnable for the next due campaign.
     * Cancels all callbacks when disabled or activeCampaignCount == 0 -> 0.0% idle CPU & 0 wakeups.
     */
    public static void startScheduler() {
        rescheduleScheduler();
    }

    public static void stopScheduler() {
        AndroidUtilities.cancelRunOnUIThread(scheduledTickRunnable);
        AndroidUtilities.cancelRunOnUIThread(accountMaskRetryRunnable);
        accountMaskRetryCount.set(0);
        cancelScheduledDozeAlarm();
        nextScheduledRunAtMs = 0L;
        broadcastEpoch.incrementAndGet();
        synchronized (broadcastExecutor) {
            nextBroadcastReadyAtMs = 0L;
        }
        inFlightBroadcastKeys.clear();
        queuedBroadcastCount.set(0);
        ColgramColemailerEngine.getInstance().clearAllInFlightLeases();
        releaseDispatchWakeLock(true);
        stopActiveRun();
        ColgramColemailerEngine.getInstance().flushPersistNow();
        syncBackgroundBroadcastState(false);
    }

    public static int getQueuedBroadcastCount() {
        return Math.max(0, queuedBroadcastCount.get());
    }

    public static File getMailerMediaDir(Context ctx) {
        if (ctx == null) return null;
        File dir = new File(ctx.getFilesDir(), MAILER_MEDIA_DIR_NAME);
        if (!dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static void deleteStagedMediaIfUnreferenced(Context ctx, String path, String ignoreCampaignName) {
        if (ctx == null || TextUtils.isEmpty(path)) return;
        try {
            File target = new File(path);
            String targetCanon = target.getCanonicalPath();
            File persistentDir = new File(ctx.getFilesDir(), MAILER_MEDIA_DIR_NAME);
            File legacyCacheDir = new File(ctx.getCacheDir(), "colgram_broadcast_media");
            String persistentPrefix = persistentDir.getCanonicalPath() + File.separator;
            String legacyPrefix = legacyCacheDir.getCanonicalPath() + File.separator;
            if (!targetCanon.startsWith(persistentPrefix) && !targetCanon.startsWith(legacyPrefix)) {
                return;
            }
            List<ColgramColemailerEngine.BroadcastCampaign> all = ColgramColemailerEngine.getInstance().listCampaigns();
            for (int i = 0, n = all.size(); i < n; i++) {
                ColgramColemailerEngine.BroadcastCampaign c = all.get(i);
                if (c == null || TextUtils.isEmpty(c.mediaPath)) continue;
                if (ignoreCampaignName != null && ignoreCampaignName.equals(c.name)) continue;
                try {
                    if (targetCanon.equals(new File(c.mediaPath).getCanonicalPath())) {
                        return;
                    }
                } catch (Throwable ignored) {}
            }
            if (target.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
        } catch (Throwable ignored) {}
    }

    public static void setRunProgressListener(Runnable listener) {
        runProgressListener = listener;
    }

    public static void clearRunProgressListener(Runnable expected) {
        if (expected != null && runProgressListener == expected) {
            runProgressListener = null;
        }
    }

    public static void addBroadcastStateListener(Runnable listener) {
        if (listener != null) {
            broadcastStateListeners.add(listener);
        }
    }

    public static void removeBroadcastStateListener(Runnable listener) {
        if (listener != null) {
            broadcastStateListeners.remove(listener);
        }
    }

    public static void notifyBroadcastStateChanged() {
        if (broadcastStateListeners.isEmpty()) return;
        AndroidUtilities.runOnUIThread(() -> {
            for (Runnable l : broadcastStateListeners) {
                try {
                    l.run();
                } catch (Throwable ignored) {}
            }
        });
    }

    public static RunSnapshot getRunSnapshot() {
        return new RunSnapshot(
                activeRunRunning, activeRunPaused, activeRunCampaign,
                activeRunTotal, activeRunProcessed, activeRunSent, activeRunFailed, activeRunSkipped,
                activeRunCurrentTitle, activeRunStartedAtMs);
    }

    private static void notifyRunProgress() {
        Runnable l = runProgressListener;
        if (l != null) {
            AndroidUtilities.runOnUIThread(l);
        }
    }

    private static void notifyRunStateTransition() {
        notifyRunProgress();
        notifyBroadcastStateChanged();
    }

    private static PowerManager.WakeLock acquireScopedBroadcastWakeLock(Context ctx, long holdMs) {
        if (ctx == null) return null;
        long boundedMs = Math.max(1_000L, Math.min(holdMs, MAX_BOUNDED_WAKELOCK_MS));
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, BROADCAST_WAKELOCK_TAG);
            wl.setReferenceCounted(false);
            wl.acquire(boundedMs);
            return wl;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static PowerManager.WakeLock refreshScopedBroadcastWakeLock(PowerManager.WakeLock existing, long holdMs) {
        long boundedMs = Math.max(1_000L, Math.min(holdMs, MAX_BOUNDED_WAKELOCK_MS));
        if (existing != null) {
            try {
                existing.acquire(boundedMs);
                return existing;
            } catch (Throwable ignored) {
                releaseWakeLockSafe(existing);
            }
        }
        return acquireScopedBroadcastWakeLock(ApplicationLoader.applicationContext, boundedMs);
    }

    private static void releaseWakeLockSafe(PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) {
                wl.release();
            }
        } catch (Throwable ignored) {}
    }

    static long computeDispatchWakeLockHoldMs(long delayMs) {
        if (delayMs > DEFERRED_WAKE_THRESHOLD_MS) {
            return 0L;
        }
        return Math.min(ALARM_DISPATCH_WAKELOCK_MS, Math.max(1_000L, delayMs + QUEUED_DISPATCH_WAKELOCK_BUFFER_MS));
    }

    private static void acquireOrExtendDispatchWakeLock(long holdMs) {
        long boundedMs = Math.max(1_000L, Math.min(holdMs, ALARM_DISPATCH_WAKELOCK_MS));
        long now = SystemClock.elapsedRealtime();
        long targetExpire = now + boundedMs;
        synchronized (dispatchWakeLockLock) {
            if (dispatchWakeLock != null && dispatchWakeLock.isHeld() && targetExpire <= dispatchWakeLockExpiresAtMs) {
                return;
            }
            dispatchWakeLock = refreshScopedBroadcastWakeLock(dispatchWakeLock, boundedMs);
            dispatchWakeLockExpiresAtMs = dispatchWakeLock != null ? targetExpire : 0L;
        }
    }

    private static void releaseDispatchWakeLock(boolean force) {
        synchronized (dispatchWakeLockLock) {
            if (!force && activeDispatchCount.get() > 0) {
                return;
            }
            if (dispatchWakeLock != null) {
                releaseWakeLockSafe(dispatchWakeLock);
                dispatchWakeLock = null;
            }
            dispatchWakeLockExpiresAtMs = 0L;
        }
    }

    private static void syncBackgroundBroadcastState(boolean allowStartForeground) {
        boolean liveActive = activeRunRunning && !activeRunPaused;
        ColgramColemailerEngine.setLiveRunActive(liveActive);
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        boolean scheduledActive = ColgramConfig.isBroadcasterEnabled() && engine.hasActiveCampaigns();
        boolean bgActive = liveActive || scheduledActive;
        Context app = ApplicationLoader.applicationContext;
        if (bgActive) {
            String title;
            String detail;
            if (liveActive) {
                String campTitle = TextUtils.isEmpty(activeRunCampaign)
                        || ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME.equals(activeRunCampaign)
                        ? "Рассылка Colgram"
                        : ("Рассылка: " + activeRunCampaign);
                title = campTitle;
                String cur = TextUtils.isEmpty(activeRunCurrentTitle) ? "" : (" · " + activeRunCurrentTitle);
                detail = "Отправлено " + activeRunProcessed + "/" + activeRunTotal + cur;
            } else {
                int activeCount = engine.getActiveCampaignCount(-1);
                title = "Фоновая рассылка Colgram";
                detail = activeCount > 1
                        ? ("Активных кампаний: " + activeCount + " · 24/7")
                        : "Ожидание по расписанию · 24/7";
            }
            lastNotifProgressUpdateMs = SystemClock.elapsedRealtime();
            ColgramForegroundService.updateBroadcastNotification(app, true, title, detail);
            if (app != null) {
                if (allowStartForeground && !ColgramForegroundService.isServiceRunning()) {
                    ColgramForegroundService.start(app);
                }
                ColgramForegroundService.scheduleDozeKeepalive(app);
            }
        } else {
            ColgramForegroundService.updateBroadcastNotification(app, false, null, null);
            if (app != null && !ColgramConfig.isAlwaysBackgroundEnabled()) {
                ColgramForegroundService.cancelDozeKeepalive(app);
            }
        }
    }

    private static void updateActiveRunNotificationThrottled(boolean force) {
        if (!activeRunRunning || activeRunPaused) return;
        long now = SystemClock.elapsedRealtime();
        if (!force && (now - lastNotifProgressUpdateMs) < NOTIF_PROGRESS_THROTTLE_MS) {
            return;
        }
        syncBackgroundBroadcastState(false);
    }

    /** Cleanly pauses active manual run and all scheduled campaigns from the FGS notification without re-enabling auto-resume. */
    public static void pauseOrStopFromNotification() {
        try {
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            engine.pauseAllActiveCampaignNames(-1);
            if (activeRunRunning && !activeRunPaused) {
                pauseActiveRun();
            }
            AndroidUtilities.cancelRunOnUIThread(scheduledTickRunnable);
            AndroidUtilities.cancelRunOnUIThread(accountMaskRetryRunnable);
            accountMaskRetryCount.set(0);
            cancelScheduledDozeAlarm();
            nextScheduledRunAtMs = 0L;
            broadcastEpoch.incrementAndGet();
            synchronized (broadcastExecutor) {
                nextBroadcastReadyAtMs = 0L;
            }
            inFlightBroadcastKeys.clear();
            engine.clearAllInFlightLeases();
            releaseDispatchWakeLock(true);
            ColgramColemailerEngine.setLiveRunActive(false);
            engine.flushPersistNow();
            Context app = ApplicationLoader.applicationContext;
            ColgramForegroundService.updateBroadcastNotification(app, false, null, null);
            if (app != null && !ColgramConfig.isAlwaysBackgroundEnabled()) {
                ColgramForegroundService.cancelDozeKeepalive(app);
            }
            notifyRunStateTransition();
        } catch (Throwable tr) {
            FileLog.e(tr);
            ColgramCrashGuard.recordNonFatal("colemailer_notif_pause", tr);
        }
    }

    public static boolean pauseActiveRun() {
        synchronized (activeRunLock) {
            if (!activeRunRunning || activeRunPaused) return false;
            activeRunPaused = true;
            activeRunLock.notifyAll();
        }
        syncBackgroundBroadcastState(false);
        ColgramColemailerEngine.getInstance().flushPersistNow();
        notifyRunStateTransition();
        return true;
    }

    public static boolean resumeActiveBroadcast() {
        return resumeActiveRun();
    }

    public static boolean resumeActiveRun() {
        final ActiveRunState toResume;
        synchronized (activeRunLock) {
            if (!activeRunRunning || !activeRunPaused) return false;
            activeRunPaused = false;
            activeRunLock.notifyAll();
            if (activeRunState != null
                    && activeRunState.epoch == activeRunEpoch
                    && !activeRunState.workerActive
                    && (activeRunState.nextIndex < activeRunState.targets.size() || !activeRunState.floodDeferredQueue.isEmpty())) {
                activeRunState.workerActive = true;
                toResume = activeRunState;
            } else {
                toResume = null;
            }
        }
        syncBackgroundBroadcastState(true);
        if (toResume != null) {
            submitActiveRunWorker(toResume);
        }
        notifyRunStateTransition();
        return true;
    }

    public static void stopActiveRun() {
        int remainingUnclaimed = 0;
        synchronized (activeRunLock) {
            if (activeRunState != null && !activeRunState.workerActive) {
                remainingUnclaimed = Math.max(0, activeRunState.targets.size() - activeRunState.processed);
            }
            activeRunEpoch++;
            activeRunRunning = false;
            activeRunPaused = false;
            activeRunCurrentTitle = "";
            activeRunState = null;
            activeRunLock.notifyAll();
        }
        if (remainingUnclaimed > 0) {
            final int rem = remainingUnclaimed;
            queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - rem));
        }
        syncBackgroundBroadcastState(false);
        ColgramColemailerEngine.getInstance().flushPersistNow();
        notifyRunStateTransition();
    }

    private static int clampAccount(int account) {
        return (account >= 0 && account < lastFolderSyncMsByAccount.length) ? account : 0;
    }

    /** Debounced (>=30s per account) folder sync called from MessagesController on dialogsNeedReload / dialogFiltersUpdated. */
    public static void scheduleDebouncedFolderSync(int account) {
        if (!ColgramConfig.isBroadcasterEnabled()) return;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        if (!anyActiveCampaignNeedsFolderSync(engine)) return;
        final int slot = clampAccount(account);
        long nowMs = System.currentTimeMillis();
        if ((nowMs - lastFolderSyncMsByAccount[slot]) < FOLDER_SYNC_MIN_INTERVAL_MS) return;
        AndroidUtilities.runOnUIThread(() -> {
            if (System.currentTimeMillis() - lastFolderSyncMsByAccount[slot] >= FOLDER_SYNC_MIN_INTERVAL_MS) {
                syncFoldersIntoEngine(account, true);
            }
        });
    }

    private static int buildActivatedAccountMask(ColgramColemailerEngine engine) {
        int mask = 0;
        for (int acc = 0; acc < UserConfig.MAX_ACCOUNT_COUNT && acc < 5; acc++) {
            try {
                UserConfig uc = UserConfig.getInstance(acc);
                if (uc != null && uc.isClientActivated()) {
                    mask |= (1 << acc);
                    long selfId = uc.getClientUserId();
                    if (selfId > 0L) {
                        engine.setSelfUserId(acc, selfId);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return mask;
    }

    public static void rescheduleScheduler() {
        rescheduleScheduler(false);
    }

    private static PendingIntent buildBroadcastTickPendingIntent(Context ctx, int baseFlags) {
        if (ctx == null) return null;
        Intent intent = new Intent(ctx, ColgramInternalReceiver.class);
        intent.setAction(ColgramBootReceiver.ACTION_BROADCAST_TICK);
        int flags = baseFlags;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, BROADCAST_ALARM_REQUEST_CODE, intent, flags);
    }

    private static void cancelScheduledDozeAlarm() {
        synchronized (schedulerAlarmLock) {
            try {
                Context ctx = ApplicationLoader.applicationContext;
                if (ctx == null) return;
                AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
                if (am == null) return;
                PendingIntent pi = buildBroadcastTickPendingIntent(ctx, PendingIntent.FLAG_NO_CREATE);
                if (pi != null) {
                    am.cancel(pi);
                    pi.cancel();
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void scheduleDozeResilientAlarm(long triggerAtWallMs) {
        synchronized (schedulerAlarmLock) {
            cancelScheduledDozeAlarm();
            try {
                Context ctx = ApplicationLoader.applicationContext;
                if (ctx == null) return;
                AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
                if (am == null) return;
                PendingIntent pi = buildBroadcastTickPendingIntent(ctx, PendingIntent.FLAG_UPDATE_CURRENT);
                if (pi == null) return;
                long delayMs = Math.max(0L, triggerAtWallMs - System.currentTimeMillis());
                long triggerAtElapsedMs = SystemClock.elapsedRealtime() + delayMs;
                if (Build.VERSION.SDK_INT >= 31) {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                    } else {
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                    }
                } else if (Build.VERSION.SDK_INT >= 23) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                }
            } catch (SecurityException se) {
                try {
                    Context ctx = ApplicationLoader.applicationContext;
                    AlarmManager am = ctx != null ? (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE) : null;
                    PendingIntent pi = ctx != null ? buildBroadcastTickPendingIntent(ctx, PendingIntent.FLAG_UPDATE_CURRENT) : null;
                    if (am != null && pi != null) {
                        long delayMs = Math.max(0L, triggerAtWallMs - System.currentTimeMillis());
                        long triggerAtElapsedMs = SystemClock.elapsedRealtime() + delayMs;
                        if (Build.VERSION.SDK_INT >= 23) {
                            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                        } else {
                            am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pi);
                        }
                    }
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
        }
    }

    /** Entry point invoked by ColgramInternalReceiver on ACTION_BROADCAST_TICK Doze alarm wakeup. */
    public static void onDozeBroadcastAlarm(Context ctx, BroadcastReceiver.PendingResult pending) {
        final Context app = ctx != null
                ? (ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx)
                : ApplicationLoader.applicationContext;
        final PowerManager.WakeLock wakeLock = acquireScopedBroadcastWakeLock(app, ALARM_DISPATCH_WAKELOCK_MS);
        final java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable completeOnce = () -> {
            if (!completed.compareAndSet(false, true)) return;
            releaseWakeLockSafe(wakeLock);
            if (pending != null) {
                try {
                    pending.finish();
                } catch (Throwable ignored) {}
            }
        };
        try {
            if (app != null) {
                ColgramConfig.init(app);
            }
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    AndroidUtilities.cancelRunOnUIThread(scheduledTickRunnable);
                    runDueBroadcastsOnUi();
                } finally {
                    completeOnce.run();
                }
            });
        } catch (Throwable tr) {
            FileLog.e(tr);
            ColgramCrashGuard.recordNonFatal("colemailer_doze_alarm", tr);
            completeOnce.run();
        }
    }

    private static void rescheduleScheduler(boolean zeroDispatchGuard) {
        AndroidUtilities.cancelRunOnUIThread(scheduledTickRunnable);
        AndroidUtilities.cancelRunOnUIThread(accountMaskRetryRunnable);
        cancelScheduledDozeAlarm();
        if (!ColgramConfig.isBroadcasterEnabled()) {
            accountMaskRetryCount.set(0);
            nextScheduledRunAtMs = 0L;
            syncBackgroundBroadcastState(false);
            return;
        }
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        if (!engine.hasActiveCampaigns()) {
            accountMaskRetryCount.set(0);
            nextScheduledRunAtMs = 0L;
            syncBackgroundBroadcastState(false);
            return;
        }
        int activeMask = buildActivatedAccountMask(engine);
        if (activeMask == 0) {
            int attempt = accountMaskRetryCount.incrementAndGet();
            if (attempt <= ACCOUNT_MASK_MAX_RETRIES) {
                nextScheduledRunAtMs = System.currentTimeMillis() + ACCOUNT_MASK_RETRY_DELAY_MS;
                AndroidUtilities.runOnUIThread(accountMaskRetryRunnable, ACCOUNT_MASK_RETRY_DELAY_MS);
                scheduleDozeResilientAlarm(nextScheduledRunAtMs);
                syncBackgroundBroadcastState(true);
            } else {
                accountMaskRetryCount.set(0);
                nextScheduledRunAtMs = 0L;
                syncBackgroundBroadcastState(false);
            }
            return;
        }
        accountMaskRetryCount.set(0);
        long nowMs = System.currentTimeMillis();
        long delayMs = engine.getNextDueCampaignDelayMs(-1, nowMs, activeMask);
        if (delayMs < 0L) {
            nextScheduledRunAtMs = 0L;
            syncBackgroundBroadcastState(false);
            return;
        }
        long safeDelay = Math.max(0L, delayMs);
        if (zeroDispatchGuard && safeDelay < ZERO_DISPATCH_SPIN_GUARD_MS) {
            safeDelay = ZERO_DISPATCH_SPIN_GUARD_MS;
        }
        try {
            if (ColgramPowerGuard.isThermalThrottled(ApplicationLoader.applicationContext)) {
                safeDelay = Math.max(safeDelay, THERMAL_TICK_FLOOR_MS);
            }
        } catch (Throwable ignored) {}
        nextScheduledRunAtMs = nowMs + safeDelay;
        long alarmAtMs = nextScheduledRunAtMs;
        long deferredAt = earliestDeferredDispatchAtMs;
        if (deferredAt > nowMs && deferredAt < alarmAtMs) {
            alarmAtMs = deferredAt;
        }
        AndroidUtilities.runOnUIThread(scheduledTickRunnable, safeDelay);
        if (alarmAtMs > nowMs) {
            scheduleDozeResilientAlarm(alarmAtMs);
        }
        syncBackgroundBroadcastState(true);
    }

    public static void onFloodWait(int account, long dialogId, String errorText) {
        long waitSec = ColgramColemailerEngine.parseFloodWaitSeconds(errorText);
        if (waitSec <= 0L) waitSec = 60L;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        engine.recordFloodWait(account, dialogId, waitSec, System.currentTimeMillis());
        engine.recordPingRpc(dialogId, "flood_wait", false, "wait=" + waitSec + "s");
        rescheduleScheduler();
    }

    public static void rememberPendingReply(long dialogId, MessageObject replyToMsg) {
        rememberPendingReply(UserConfig.selectedAccount, dialogId, replyToMsg);
    }

    public static void rememberPendingReply(int account, long dialogId, MessageObject replyToMsg) {
        if (dialogId == 0L) return;
        String key = accountKey(account, dialogId);
        synchronized (pendingReplyByDialog) {
            if (replyToMsg == null) {
                pendingReplyByDialog.remove(key);
            } else {
                pendingReplyByDialog.put(key, new WeakReference<>(replyToMsg));
            }
        }
    }

    public static void syncFoldersIntoEngine() {
        syncFoldersIntoEngine(UserConfig.selectedAccount);
    }

    public static void syncFoldersIntoEngine(int account) {
        syncFoldersIntoEngine(account, true);
    }

    public static String resolveDialogTitlePublic(int account, long dialogId) {
        return resolveDialogTitle(account, dialogId);
    }

    public static boolean isCampaignActivelyRunning(ColgramColemailerEngine.BroadcastCampaign c) {
        if (c == null) return false;
        if (activeRunRunning && !activeRunPaused && c.name != null && c.name.equals(activeRunCampaign)) {
            return true;
        }
        if (ColgramColemailerEngine.isManualOnlyCampaign(c)) {
            return false;
        }
        boolean hasPayload = !TextUtils.isEmpty(c.text) || !TextUtils.isEmpty(c.mediaPath);
        return c.enabled && hasPayload && ColgramConfig.isBroadcasterEnabled();
    }

    public static boolean hasAnyActiveBroadcast(int account) {
        if (activeRunRunning && !activeRunPaused) {
            return true;
        }
        if (!ColgramConfig.isBroadcasterEnabled()) {
            return false;
        }
        List<ColgramColemailerEngine.BroadcastCampaign> saved =
                ColgramColemailerEngine.getInstance().listSavedCampaigns(account);
        for (int i = 0, n = saved.size(); i < n; i++) {
            if (isCampaignActivelyRunning(saved.get(i))) {
                return true;
            }
        }
        return false;
    }

    public static boolean isDialogTargetedByCampaign(
            int account, ColgramColemailerEngine.BroadcastCampaign c, long dialogId) {
        if (c == null || dialogId == 0L) return false;
        if (account >= 0 && c.ownerAccount >= 0 && c.ownerAccount != account) return false;
        if (c.excludeChatIds.contains(dialogId)) return false;
        if (c.getTargetChatsSnapshot().contains(dialogId) || c.includeChatIds.contains(dialogId)) {
            return true;
        }
        if (c.folderIds.isEmpty() && c.folderNames.isEmpty() && TextUtils.isEmpty(c.folderName)) {
            return false;
        }
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return false;
        TLRPC.Dialog d = mc.dialogs_dict.get(dialogId);
        if (d == null) return false;
        if ((c.filterFlags & ColgramColemailerEngine.FILTER_SKIP_ARCHIVED) != 0 && d.folder_id == 1) {
            return false;
        }
        if ((c.filterFlags & ColgramColemailerEngine.FILTER_SKIP_MUTED) != 0 && mc.isDialogMuted(dialogId, 0)) {
            return false;
        }
        boolean dmsOnly = (c.filterFlags & ColgramColemailerEngine.FILTER_DMS_ONLY) != 0;
        boolean groupsOnly = (c.filterFlags & ColgramColemailerEngine.FILTER_GROUPS_ONLY) != 0;
        if (dmsOnly && !groupsOnly && dialogId < 0L) return false;
        if (groupsOnly && !dmsOnly && dialogId > 0L) return false;
        ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
        if (filters == null || filters.isEmpty()) return false;
        AccountInstance ai = AccountInstance.getInstance(account);
        for (int i = 0, n = filters.size(); i < n; i++) {
            MessagesController.DialogFilter f = filters.get(i);
            if (f == null || f.isDefault()) continue;
            boolean match = c.folderIds.contains(f.id);
            if (!match && !TextUtils.isEmpty(f.name)) {
                String fn = f.name.trim();
                if (!TextUtils.isEmpty(c.folderName) && fn.equalsIgnoreCase(c.folderName.trim())) {
                    match = true;
                } else {
                    for (String wanted : c.folderNames) {
                        if (wanted != null && fn.equalsIgnoreCase(wanted.trim())) {
                            match = true;
                            break;
                        }
                    }
                }
            }
            if (match && f.includesDialog(ai, dialogId, d)) {
                return true;
            }
        }
        return false;
    }

    public static List<ColgramColemailerEngine.BroadcastCampaign> getCampaignsForDialog(int account, long dialogId) {
        if (dialogId == 0L) return Collections.emptyList();
        List<ColgramColemailerEngine.BroadcastCampaign> saved =
                ColgramColemailerEngine.getInstance().listSavedCampaigns(account);
        if (saved.isEmpty()) return Collections.emptyList();
        List<ColgramColemailerEngine.BroadcastCampaign> out = new ArrayList<>();
        for (int i = 0, n = saved.size(); i < n; i++) {
            ColgramColemailerEngine.BroadcastCampaign c = saved.get(i);
            if (isDialogTargetedByCampaign(account, c, dialogId)) {
                out.add(c);
            }
        }
        return out;
    }

    public static List<ColgramColemailerEngine.BroadcastCampaign> getActiveCampaignsForDialog(int account, long dialogId) {
        List<ColgramColemailerEngine.BroadcastCampaign> all = getCampaignsForDialog(account, dialogId);
        if (all.isEmpty()) return Collections.emptyList();
        List<ColgramColemailerEngine.BroadcastCampaign> active = new ArrayList<>();
        for (int i = 0, n = all.size(); i < n; i++) {
            ColgramColemailerEngine.BroadcastCampaign c = all.get(i);
            if (isCampaignActivelyRunning(c)) {
                active.add(c);
            }
        }
        return active;
    }

    /** Pauses all active broadcasts targeting dialogId while keeping 100% of saved settings intact. */
    public static List<String> pauseCampaignsForDialog(int account, long dialogId) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        List<ColgramColemailerEngine.BroadcastCampaign> active = getActiveCampaignsForDialog(account, dialogId);
        if (active.isEmpty()) return Collections.emptyList();
        List<String> pausedNames = new ArrayList<>(active.size());
        for (int i = 0, n = active.size(); i < n; i++) {
            ColgramColemailerEngine.BroadcastCampaign c = active.get(i);
            if (c.enabled) {
                engine.setCampaignEnabled(c.name, false);
            }
            pausedNames.add(c.name);
        }
        if (activeRunRunning && !activeRunPaused && pausedNames.contains(activeRunCampaign)) {
            pauseActiveRun();
        }
        rescheduleScheduler();
        notifyBroadcastStateChanged();
        return pausedNames;
    }

    /** Resumes paused saved broadcasts targeting dialogId without altering their settings. */
    public static List<String> resumePausedCampaignsForDialog(int account, long dialogId) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        List<ColgramColemailerEngine.BroadcastCampaign> all = getCampaignsForDialog(account, dialogId);
        if (all.isEmpty()) return Collections.emptyList();
        List<String> resumedNames = new ArrayList<>();
        boolean enabledScheduled = false;
        boolean resumedLiveRun = false;
        for (int i = 0, n = all.size(); i < n; i++) {
            ColgramColemailerEngine.BroadcastCampaign c = all.get(i);
            boolean hasPayload = !TextUtils.isEmpty(c.text) || !TextUtils.isEmpty(c.mediaPath);
            if (!isCampaignActivelyRunning(c) && hasPayload) {
                if (ColgramColemailerEngine.isManualOnlyCampaign(c)) {
                    if (activeRunRunning && activeRunPaused && c.name.equals(activeRunCampaign)) {
                        if (resumeActiveRun()) {
                            resumedLiveRun = true;
                            resumedNames.add(c.name);
                        }
                    }
                } else {
                    if (engine.setCampaignEnabled(c.name, true)) {
                        enabledScheduled = true;
                        resumedNames.add(c.name);
                        if (activeRunRunning && activeRunPaused && c.name.equals(activeRunCampaign)) {
                            resumedLiveRun = resumeActiveRun() || resumedLiveRun;
                        }
                    }
                }
            }
        }
        if (enabledScheduled) {
            ColgramConfig.setBroadcasterEnabled(true);
            engine.armMissingBaselines(account, System.currentTimeMillis() / 1000L);
            rescheduleScheduler();
            notifyBroadcastStateChanged();
        } else if (resumedLiveRun) {
            notifyBroadcastStateChanged();
        }
        return resumedNames;
    }

    public static int resumeCampaignsByName(int account, List<String> names) {
        if (names == null || names.isEmpty()) return 0;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        int changed = engine.setCampaignsEnabledByName(names, true);
        boolean resumedLive = false;
        if (activeRunRunning && activeRunPaused && names.contains(activeRunCampaign)) {
            resumedLive = resumeActiveRun();
            if (resumedLive && changed == 0) changed = 1;
        }
        if (changed > 0) {
            if (!resumedLive || engine.hasActiveCampaigns()) {
                ColgramConfig.setBroadcasterEnabled(true);
                engine.armMissingBaselines(account, System.currentTimeMillis() / 1000L);
                rescheduleScheduler();
            }
            notifyBroadcastStateChanged();
        }
        return changed;
    }

    /** Pauses EVERY running broadcast (scheduled + live run) while keeping 100% of campaigns saved. */
    public static List<String> pauseAllActiveCampaigns(int account) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        List<String> paused = new ArrayList<>(engine.pauseAllActiveCampaignNames(account));
        if (activeRunRunning && !activeRunPaused) {
            String runName = activeRunCampaign;
            pauseActiveRun();
            if (!TextUtils.isEmpty(runName) && !paused.contains(runName)) {
                paused.add(runName);
            }
        }
        rescheduleScheduler();
        notifyBroadcastStateChanged();
        return paused;
    }

    public static boolean setCampaignPausedState(int account, String campaignName, boolean enabled) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = engine.getCampaign(campaignName);
        if (camp == null) return false;
        if (ColgramColemailerEngine.isManualOnlyCampaign(camp)) {
            if (enabled) {
                if (activeRunRunning && activeRunPaused && campaignName.equals(activeRunCampaign)) {
                    return resumeActiveRun();
                }
                return false;
            }
            if (activeRunRunning && !activeRunPaused && campaignName.equals(activeRunCampaign)) {
                pauseActiveRun();
            }
            engine.setCampaignEnabled(campaignName, false);
            rescheduleScheduler();
            notifyBroadcastStateChanged();
            return true;
        }
        boolean ok = engine.setCampaignEnabled(campaignName, enabled);
        if (!ok) return false;
        if (enabled) {
            ColgramConfig.setBroadcasterEnabled(true);
            engine.armMissingBaselines(account, System.currentTimeMillis() / 1000L);
            if (activeRunRunning && activeRunPaused && campaignName.equals(activeRunCampaign)) {
                resumeActiveRun();
            }
        } else {
            if (activeRunRunning && !activeRunPaused && campaignName.equals(activeRunCampaign)) {
                pauseActiveRun();
            }
        }
        rescheduleScheduler();
        notifyBroadcastStateChanged();
        return true;
    }

    public static boolean excludeDialogFromCampaign(int account, String campaignName, long dialogId) {
        boolean ok = ColgramColemailerEngine.getInstance().excludeDialogFromCampaign(campaignName, dialogId);
        if (ok) {
            rescheduleScheduler();
            notifyBroadcastStateChanged();
        }
        return ok;
    }

    public static boolean deleteCampaignPermanently(int account, String campaignName) {
        if (TextUtils.isEmpty(campaignName)) return false;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign existing = engine.getCampaign(campaignName);
        String oldMediaPath = existing != null ? existing.mediaPath : "";
        if (activeRunRunning && campaignName.equals(activeRunCampaign)) {
            stopActiveRun();
        }
        boolean removed = engine.removeCampaign(campaignName);
        if (removed) {
            deleteStagedMediaIfUnreferenced(ApplicationLoader.applicationContext, oldMediaPath, campaignName);
            rescheduleScheduler();
            notifyBroadcastStateChanged();
        }
        return removed;
    }

    public static String formatCampaignScheduleSummary(ColgramColemailerEngine.BroadcastCampaign c) {
        if (c == null) return "ручной";
        if (c.mode == ColgramColemailerEngine.MODE_COUNTER && c.counterThreshold > 0) {
            return "каждые " + c.counterThreshold + " смс";
        }
        if (c.mode == ColgramColemailerEngine.MODE_HYBRID && c.counterThreshold > 0) {
            return formatIntervalShort(c.intervalSec) + " + " + c.counterThreshold + " смс";
        }
        if (c.repeatIntervalMin > 0) {
            return "каждые " + formatIntervalShort(c.repeatIntervalMin * 60L);
        }
        if (!ColgramColemailerEngine.DEFAULT_CAMPAIGN_NAME.equals(c.name) && c.intervalSec > 0L) {
            return "каждые " + formatIntervalShort(c.intervalSec);
        }
        return "джиттер " + c.minDelaySec + "–" + c.maxDelaySec + " с";
    }

    private static String formatIntervalShort(long sec) {
        if (sec <= 0L) return "ручной";
        if (sec % 86400L == 0L) return (sec / 86400L) + " д";
        if (sec % 3600L == 0L) return (sec / 3600L) + " ч";
        if (sec % 60L == 0L) return (sec / 60L) + " мин";
        return sec + " с";
    }

    private static String resolveDialogTitle(int account, long dialogId) {
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return "ID " + dialogId;
        if (dialogId > 0L) {
            TLRPC.User u = mc.getUser(dialogId);
            if (u != null) {
                String n = UserObject.getUserName(u);
                if (!TextUtils.isEmpty(n)) return n;
            }
        } else if (dialogId < 0L) {
            TLRPC.Chat c = mc.getChat(-dialogId);
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title;
        }
        return "ID " + dialogId;
    }

    private static String resolveDialogUsername(int account, long dialogId) {
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return "";
        if (dialogId > 0L) {
            TLRPC.User u = mc.getUser(dialogId);
            String uname = u != null ? UserObject.getPublicUsername(u) : "";
            return TextUtils.isEmpty(uname) ? "" : uname;
        } else if (dialogId < 0L) {
            TLRPC.Chat c = mc.getChat(-dialogId);
            String uname = c != null ? ChatObject.getPublicUsername(c) : "";
            return TextUtils.isEmpty(uname) ? "" : uname;
        }
        return "";
    }

    private static ColgramColemailerEngine.DialogCandidate buildCandidate(int account, TLRPC.Dialog d) {
        if (d == null) return null;
        long did = d.id;
        MessagesController mc = MessagesController.getInstance(account);
        boolean isDm = did > 0L;
        boolean isGroup = did < 0L;
        boolean bot = false;
        boolean readOnlyChannel = false;
        String title = resolveDialogTitle(account, did);
        String username = resolveDialogUsername(account, did);
        if (mc != null) {
            if (isDm) {
                TLRPC.User u = mc.getUser(did);
                if (u != null) bot = u.bot;
            } else if (isGroup) {
                TLRPC.Chat chat = mc.getChat(-did);
                if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) {
                    readOnlyChannel = !ChatObject.canPost(chat);
                }
            }
        }
        boolean muted = mc != null && mc.isDialogMuted(did, 0);
        boolean archived = d.folder_id == 1;
        return new ColgramColemailerEngine.DialogCandidate(
                did, title, username, muted, bot, archived, readOnlyChannel, isDm, isGroup);
    }

    /** Lists all user Telegram dialog folders with live eligible chat counts for Broadcast UI & !папки. */
    public static List<FolderInfo> listAvailableFolders(int account) {
        List<FolderInfo> result = new ArrayList<>();
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return result;
        ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
        ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
        if (filters == null || filters.isEmpty()) return result;
        long selfId = UserConfig.getInstance(account).getClientUserId();
        AccountInstance ai = AccountInstance.getInstance(account);
        for (int i = 0, n = filters.size(); i < n; i++) {
            MessagesController.DialogFilter f = filters.get(i);
            if (f == null || f.isDefault() || TextUtils.isEmpty(f.name)) continue;
            int cnt = 0;
            if (dialogs != null) {
                for (int j = 0, dn = dialogs.size(); j < dn; j++) {
                    TLRPC.Dialog d = dialogs.get(j);
                    if (d == null || d.id == 0L || d.id == selfId
                            || DialogObject.isEncryptedDialog(d.id)
                            || DialogObject.isFolderDialogId(d.id)
                            || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(d.id)) {
                        continue;
                    }
                    if (f.includesDialog(ai, d.id, d)) cnt++;
                }
            }
            result.add(new FolderInfo(f.id, f.name.trim(), cnt));
        }
        return result;
    }

    /** Lists all eligible dialogs (for per-chat Include/Exclude picker in Broadcast UI). */
    public static List<ColgramColemailerEngine.DialogCandidate> listAllSelectableDialogs(int account) {
        List<ColgramColemailerEngine.DialogCandidate> out = new ArrayList<>();
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return out;
        ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
        if (dialogs == null) return out;
        long selfId = UserConfig.getInstance(account).getClientUserId();
        for (int i = 0, n = dialogs.size(); i < n; i++) {
            TLRPC.Dialog d = dialogs.get(i);
            if (d == null || d.id == 0L || d.id == selfId
                    || DialogObject.isEncryptedDialog(d.id)
                    || DialogObject.isFolderDialogId(d.id)
                    || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(d.id)) {
                continue;
            }
            ColgramColemailerEngine.DialogCandidate cand = buildCandidate(account, d);
            if (cand != null) out.add(cand);
        }
        return out;
    }

    /** Resolves final filtered recipients for a campaign (multi-folder + filters + include/exclude overrides). */
    public static List<ColgramColemailerEngine.DialogCandidate> resolveCampaignCandidates(
            int account, ColgramColemailerEngine.BroadcastCampaign campaign) {
        if (campaign == null) return Collections.emptyList();
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return Collections.emptyList();
        ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
        if (dialogs == null) return Collections.emptyList();
        long selfId = UserConfig.getInstance(account).getClientUserId();
        AccountInstance ai = AccountInstance.getInstance(account);

        Set<Integer> wantIds = new LinkedHashSet<>(campaign.folderIds);
        Set<String> wantNames = new LinkedHashSet<>();
        if (!TextUtils.isEmpty(campaign.folderName)) {
            wantNames.add(campaign.folderName.trim().toLowerCase(Locale.ROOT));
        }
        for (String fn : campaign.folderNames) {
            if (!TextUtils.isEmpty(fn)) wantNames.add(fn.trim().toLowerCase(Locale.ROOT));
        }

        List<MessagesController.DialogFilter> matchedFilters = new ArrayList<>();
        ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
        if (filters != null) {
            for (int i = 0, n = filters.size(); i < n; i++) {
                MessagesController.DialogFilter f = filters.get(i);
                if (f == null || f.isDefault()) continue;
                boolean idHit = wantIds.contains(f.id);
                boolean nameHit = !TextUtils.isEmpty(f.name) && wantNames.contains(f.name.trim().toLowerCase(Locale.ROOT));
                if (idHit || nameHit) matchedFilters.add(f);
            }
        }

        Map<Long, TLRPC.Dialog> byId = new LinkedHashMap<>();
        for (int i = 0, n = dialogs.size(); i < n; i++) {
            TLRPC.Dialog d = dialogs.get(i);
            if (d != null && d.id != 0L) byId.put(d.id, d);
        }

        List<ColgramColemailerEngine.DialogCandidate> raw = new ArrayList<>();
        Set<Long> addedIds = new LinkedHashSet<>();
        for (int fIdx = 0; fIdx < matchedFilters.size(); fIdx++) {
            MessagesController.DialogFilter f = matchedFilters.get(fIdx);
            for (int dIdx = 0, dn = dialogs.size(); dIdx < dn; dIdx++) {
                TLRPC.Dialog d = dialogs.get(dIdx);
                if (d == null || d.id == 0L || d.id == selfId) continue;
                if (f.includesDialog(ai, d.id, d) && addedIds.add(d.id)) {
                    ColgramColemailerEngine.DialogCandidate cand = buildCandidate(account, d);
                    if (cand != null) raw.add(cand);
                }
            }
        }
        // Also honor explicitly included chats even if outside selected folders
        for (Long incId : new ArrayList<>(campaign.includeChatIds)) {
            if (incId == null || incId == 0L || incId == selfId || !addedIds.add(incId)) continue;
            TLRPC.Dialog d = byId.get(incId);
            if (d != null) {
                ColgramColemailerEngine.DialogCandidate cand = buildCandidate(account, d);
                if (cand != null) raw.add(cand);
            } else {
                raw.add(new ColgramColemailerEngine.DialogCandidate(
                        incId, resolveDialogTitle(account, incId), resolveDialogUsername(account, incId),
                        false, false, false, false, incId > 0L, incId < 0L));
            }
        }
        // Fallback: if no folders & no includeChatIds were set, use legacy campaign.targetChats
        if (matchedFilters.isEmpty() && campaign.includeChatIds.isEmpty()) {
            for (Long tid : campaign.getTargetChatsSnapshot()) {
                if (tid == null || tid == 0L || tid == selfId || !addedIds.add(tid)) continue;
                TLRPC.Dialog d = byId.get(tid);
                if (d != null) {
                    ColgramColemailerEngine.DialogCandidate cand = buildCandidate(account, d);
                    if (cand != null) raw.add(cand);
                } else {
                    raw.add(new ColgramColemailerEngine.DialogCandidate(
                            tid, resolveDialogTitle(account, tid), resolveDialogUsername(account, tid),
                            false, false, false, false, tid > 0L, tid < 0L));
                }
            }
        }
        return ColgramColemailerEngine.filterCandidates(
                raw, selfId, campaign.filterFlags, campaign.includeChatIds, campaign.excludeChatIds);
    }

    private static void syncFoldersIntoEngine(int account, boolean reschedule) {
        final int slot = clampAccount(account);
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        Set<String> neededFolders = engine.collectNeededFolderNames(account);
        Set<Integer> neededIds = engine.collectNeededFolderIds(account);
        if (neededFolders.isEmpty() && neededIds.isEmpty()) {
            lastFolderSyncMsByAccount[slot] = System.currentTimeMillis();
            return;
        }
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return;
        ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
        if (filters == null || filters.isEmpty()) return;
        ArrayList<MessagesController.DialogFilter> matchingFilters = null;
        for (int i = 0, n = filters.size(); i < n; i++) {
            MessagesController.DialogFilter f = filters.get(i);
            if (f == null || f.isDefault()) continue;
            boolean byName = !TextUtils.isEmpty(f.name) && neededFolders.contains(f.name.trim().toLowerCase(Locale.ROOT));
            boolean byId = neededIds.contains(f.id);
            if (byName || byId) {
                if (matchingFilters == null) matchingFilters = new ArrayList<>();
                matchingFilters.add(f);
            }
        }
        if (matchingFilters == null || matchingFilters.isEmpty()) {
            lastFolderSyncMsByAccount[slot] = System.currentTimeMillis();
            return;
        }
        ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
        if (dialogs == null) return;
        final long selfId = UserConfig.getInstance(account).getClientUserId();
        ArrayList<TLRPC.Dialog> eligibleDialogs = new ArrayList<>(dialogs.size());
        if (selfId != 0L) {
            for (int i = 0, n = dialogs.size(); i < n; i++) {
                TLRPC.Dialog d = dialogs.get(i);
                if (d == null) continue;
                long did = d.id;
                if (did == 0L || did == selfId
                        || DialogObject.isEncryptedDialog(did)
                        || DialogObject.isFolderDialogId(did)
                        || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(did)) {
                    continue;
                }
                eligibleDialogs.add(d);
            }
        }
        AccountInstance ai = AccountInstance.getInstance(account);
        for (int fIdx = 0, fn = matchingFilters.size(); fIdx < fn; fIdx++) {
            MessagesController.DialogFilter f = matchingFilters.get(fIdx);
            Set<Long> ids = new LinkedHashSet<>();
            for (int dIdx = 0, dn = eligibleDialogs.size(); dIdx < dn; dIdx++) {
                TLRPC.Dialog d = eligibleDialogs.get(dIdx);
                if (f.includesDialog(ai, d.id, d)) {
                    ids.add(d.id);
                }
            }
            if (!TextUtils.isEmpty(f.name)) {
                engine.syncFolderTargets(account, f.name, ids);
            }
        }
        // Also reconcile multi-folder campaigns with full filterFlags/include/exclude
        for (ColgramColemailerEngine.BroadcastCampaign camp : engine.listCampaigns()) {
            if (camp == null || !camp.enabled) continue;
            if (camp.ownerAccount >= 0 && camp.ownerAccount != account) continue;
            if (camp.folderIds.isEmpty() && camp.folderNames.isEmpty() && camp.includeChatIds.isEmpty()) continue;
            List<ColgramColemailerEngine.DialogCandidate> cands = resolveCampaignCandidates(account, camp);
            Set<Long> resolved = new LinkedHashSet<>(cands.size());
            for (ColgramColemailerEngine.DialogCandidate cand : cands) {
                resolved.add(cand.dialogId);
            }
            engine.syncCampaignTargets(camp.name, resolved);
        }
        lastFolderSyncMsByAccount[slot] = System.currentTimeMillis();
        if (reschedule) {
            rescheduleScheduler();
        }
    }

    private static boolean anyActiveCampaignNeedsFolderSync(ColgramColemailerEngine engine) {
        return !engine.collectNeededFolderNames(-1).isEmpty() || !engine.collectNeededFolderIds(-1).isEmpty();
    }

    private static void runDueBroadcastsOnUi() {
        boolean dispatchedAny = false;
        long maxQueuedDelayMs = -1L;
        long[] delayOut = new long[1];
        try {
            if (!ColgramConfig.isBroadcasterEnabled()) {
                return;
            }
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            if (!engine.hasActiveCampaigns()) {
                return;
            }
            long nowMs = System.currentTimeMillis();
            long nowSec = nowMs / 1000L;
            int selectedAcc = UserConfig.selectedAccount;
            boolean foldersRelevant = anyActiveCampaignNeedsFolderSync(engine);
            for (int acc = 0; acc < UserConfig.MAX_ACCOUNT_COUNT; acc++) {
                if (!UserConfig.getInstance(acc).isClientActivated()) continue;
                if (acc != selectedAcc && !engine.hasActiveCampaigns(acc)) continue;
                int slot = clampAccount(acc);
                if (foldersRelevant && (nowMs - lastFolderSyncMsByAccount[slot] >= FOLDER_SYNC_MIN_INTERVAL_MS)) {
                    syncFoldersIntoEngine(acc, false);
                }
                List<ColgramColemailerEngine.BroadcastDueEvent> due = engine.collectDueBroadcasts(acc, nowSec);
                if (due.isEmpty()) continue;
                final int targetAccount = acc;
                for (int i = 0; i < due.size(); i++) {
                    final ColgramColemailerEngine.BroadcastDueEvent ev = due.get(i);
                    if (isBlockedTargetDialog(targetAccount, ev.chatId)) {
                        engine.recordDeliveryFailureBackoff(targetAccount, ev.chatId, 300L, nowMs);
                        continue;
                    }
                    if (engine.isFloodBackedOff(targetAccount, ev.chatId, nowMs)) continue;
                    ColgramColemailerEngine.BroadcastCampaign contentCamp =
                            engine.resolveRotatedCampaign(ev.campaign, ev.chatId);
                    if (contentCamp == null || !contentCamp.enabled
                            || (TextUtils.isEmpty(contentCamp.text) && TextUtils.isEmpty(contentCamp.mediaPath))) {
                        engine.recordDeliveryFailureBackoff(targetAccount, ev.chatId, 60L, nowMs);
                        continue;
                    }
                    delayOut[0] = 0L;
                    if (enqueueBroadcastDispatch(targetAccount, ev.campaign, contentCamp, ev.chatId, false, delayOut)) {
                        dispatchedAny = true;
                        if (delayOut[0] > maxQueuedDelayMs) {
                            maxQueuedDelayMs = delayOut[0];
                        }
                    } else {
                        engine.recordDeliveryFailureBackoff(targetAccount, ev.chatId, 30L, nowMs);
                    }
                }
            }
            if (dispatchedAny && maxQueuedDelayMs >= 0L) {
                long holdMs = computeDispatchWakeLockHoldMs(maxQueuedDelayMs);
                if (holdMs > 0L) {
                    acquireOrExtendDispatchWakeLock(holdMs);
                }
            }
        } catch (Throwable tr) {
            FileLog.e(tr);
            ColgramCrashGuard.recordNonFatal("colemailer_tick", tr);
        } finally {
            rescheduleScheduler(!dispatchedAny);
        }
    }

    public static void triggerCampaignNow(String name) {
        if (TextUtils.isEmpty(name)) return;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign c = engine.getCampaign(name);
        if (c == null) {
            showToast("Рассылка не найдена", name);
            return;
        }
        if (c.ownerAccount < 0 || c.ownerAccount >= UserConfig.MAX_ACCOUNT_COUNT
                || !UserConfig.getInstance(c.ownerAccount).isClientActivated()) {
            showToast("Рассылка недоступна", "Укажите активный аккаунт-владелец кампании");
            return;
        }
        startFolderBroadcastRun(c.ownerAccount, c.name);
    }

    /**
     * Launches a paced, pause/resume/stop-capable folder broadcast burst honoring campaign
     * min..max jitter, batchSize + batchPauseSec, template tags, and optional media attachment.
     */
    public static int startFolderBroadcastRun(int account, String campaignName) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        final ColgramColemailerEngine.BroadcastCampaign camp = engine.getCampaign(campaignName);
        if (camp == null) return 0;
        if (TextUtils.isEmpty(camp.text) && TextUtils.isEmpty(camp.mediaPath)) {
            showToast("Пустое сообщение", "Укажите текст или прикрепите медиа");
            return 0;
        }
        final List<ColgramColemailerEngine.DialogCandidate> targets = resolveCampaignCandidates(account, camp);
        if (targets.isEmpty()) {
            showToast("Нет целевых чатов", "Выберите папки или чаты для рассылки");
            return 0;
        }
        final int minSec = Math.max(1, camp.minDelaySec);
        final int maxSec = Math.max(minSec, camp.maxDelaySec);
        final int batchSize = Math.max(1, camp.batchSize);
        final int batchPauseSec = Math.max(0, camp.batchPauseSec);
        final long bEpoch = broadcastEpoch.get();

        final ActiveRunState runState;
        int prevPausedUnclaimed = 0;
        synchronized (activeRunLock) {
            if (activeRunState != null && !activeRunState.workerActive) {
                prevPausedUnclaimed = Math.max(0, activeRunState.targets.size() - activeRunState.processed);
            }
            activeRunEpoch++;
            long myEpoch = activeRunEpoch;
            runState = new ActiveRunState(
                    myEpoch, bEpoch, account, camp.name, targets,
                    minSec, maxSec, batchSize, batchPauseSec);
            runState.workerActive = true;
            activeRunState = runState;
            activeRunRunning = true;
            activeRunPaused = false;
            activeRunCampaign = camp.name;
            activeRunTotal = targets.size();
            activeRunProcessed = 0;
            activeRunSent = 0;
            activeRunFailed = 0;
            activeRunSkipped = 0;
            activeRunCurrentTitle = "";
            activeRunStartedAtMs = System.currentTimeMillis();
            activeRunLock.notifyAll();
        }
        if (prevPausedUnclaimed > 0) {
            final int rem = prevPausedUnclaimed;
            queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - rem));
        }
        queuedBroadcastCount.addAndGet(targets.size());
        syncBackgroundBroadcastState(true);
        notifyRunStateTransition();
        submitActiveRunWorker(runState);
        return targets.size();
    }

    private static void submitActiveRunWorker(final ActiveRunState state) {
        broadcastExecutor.execute(() -> {
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            boolean releasedOnPause = false;
            boolean finishedAll = false;
            PowerManager.WakeLock stepWakeLock = null;
            try {
                while (true) {
                    final int idx;
                    final boolean fromDeferred;
                    final ColgramColemailerEngine.DialogCandidate target;
                    final ColgramColemailerEngine.BroadcastCampaign camp;
                    synchronized (activeRunLock) {
                        if (activeRunEpoch != state.epoch || state.bEpoch != broadcastEpoch.get() || activeRunState != state) {
                            return;
                        }
                        if (activeRunPaused) {
                            state.workerActive = false;
                            releasedOnPause = true;
                            return;
                        }
                        if (state.nextIndex < state.targets.size()) {
                            idx = state.nextIndex;
                            fromDeferred = false;
                            target = state.targets.get(idx);
                        } else if (!state.floodDeferredQueue.isEmpty()) {
                            long checkNow = System.currentTimeMillis();
                            int pick = 0;
                            long bestRem = Long.MAX_VALUE;
                            for (int di = 0; di < state.floodDeferredQueue.size(); di++) {
                                long r = engine.getFloodBackoffRemainingMs(state.account, state.floodDeferredQueue.get(di).dialogId, checkNow);
                                if (r < bestRem) {
                                    bestRem = r;
                                    pick = di;
                                }
                            }
                            idx = state.nextIndex;
                            fromDeferred = true;
                            target = state.floodDeferredQueue.get(pick);
                        } else {
                            finishedAll = true;
                            return;
                        }
                        activeRunCurrentTitle = target.title;
                    }
                    stepWakeLock = refreshScopedBroadcastWakeLock(stepWakeLock, ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS + 15_000L);
                    notifyRunProgress();

                    camp = engine.getCampaign(state.campaignName);
                    if (camp == null) {
                        return;
                    }

                    if (isBlockedTargetDialog(state.account, target.dialogId)) {
                        synchronized (activeRunLock) {
                            if (fromDeferred) {
                                state.floodDeferredQueue.remove(target);
                            } else {
                                state.nextIndex = idx + 1;
                            }
                            state.skipped++;
                            state.processed++;
                            if (activeRunEpoch == state.epoch) {
                                activeRunSkipped = state.skipped;
                                activeRunProcessed = state.processed;
                            }
                        }
                        engine.recordDelivery(camp.name, target.dialogId, target.title,
                                ColgramColemailerEngine.DELIVERY_SKIPPED, "защищённый диалог");
                        queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - 1));
                        notifyRunProgress();
                        updateActiveRunNotificationThrottled(false);
                        continue;
                    }
                    long nowMs = System.currentTimeMillis();
                    if (engine.isFloodBackedOff(state.account, target.dialogId, nowMs)) {
                        long remMs = engine.getFloodBackoffRemainingMs(state.account, target.dialogId, nowMs);
                        long remSec = (remMs + 999L) / 1000L;
                        if (!fromDeferred && remSec <= 300L && state.floodDeferredIds.add(target.dialogId)) {
                            synchronized (activeRunLock) {
                                state.floodDeferredQueue.add(target);
                                state.nextIndex = idx + 1;
                            }
                            engine.recordDelivery(camp.name, target.dialogId, target.title,
                                    ColgramColemailerEngine.DELIVERY_FLOOD_WAIT, "отложено на " + remSec + "с");
                            notifyRunProgress();
                            updateActiveRunNotificationThrottled(false);
                            continue;
                        }
                        if (fromDeferred && remMs > 0L && remSec <= 300L) {
                            long waitMs = Math.min(remMs + 250L, 300_250L);
                            if (waitMs > 10_000L) {
                                // CryoPulse [P1-6]: release PARTIAL_WAKE_LOCK across >10s flood waits;
                                // re-acquire strictly for the next RPC send step.
                                releaseWakeLockSafe(stepWakeLock);
                                stepWakeLock = null;
                                scheduleDozeResilientAlarm(System.currentTimeMillis() + waitMs);
                            } else {
                                stepWakeLock = refreshScopedBroadcastWakeLock(stepWakeLock, waitMs + ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS);
                            }
                            if (!sleepInterruptible(waitMs, state.epoch, state.bEpoch)) {
                                synchronized (activeRunLock) {
                                    if (activeRunPaused && activeRunEpoch == state.epoch
                                            && state.bEpoch == broadcastEpoch.get() && activeRunState == state) {
                                        state.workerActive = false;
                                        releasedOnPause = true;
                                    }
                                }
                                return;
                            }
                            if (!engine.isFloodBackedOff(state.account, target.dialogId, System.currentTimeMillis())) {
                                continue;
                            }
                        }
                        synchronized (activeRunLock) {
                            if (fromDeferred) {
                                state.floodDeferredQueue.remove(target);
                            } else {
                                state.nextIndex = idx + 1;
                            }
                            state.skipped++;
                            state.processed++;
                            if (activeRunEpoch == state.epoch) {
                                activeRunSkipped = state.skipped;
                                activeRunProcessed = state.processed;
                            }
                        }
                        engine.recordDelivery(camp.name, target.dialogId, target.title,
                                ColgramColemailerEngine.DELIVERY_FLOOD_WAIT, "ожидание " + remSec + "с");
                        queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - 1));
                        notifyRunProgress();
                        updateActiveRunNotificationThrottled(false);
                        continue;
                    }

                    ColgramColemailerEngine.BroadcastCampaign contentCamp = engine.resolveRotatedCampaign(camp, target.dialogId);
                    if (contentCamp == null || (TextUtils.isEmpty(contentCamp.text) && TextUtils.isEmpty(contentCamp.mediaPath))) {
                        contentCamp = camp;
                    }
                    boolean ok = dispatchCampaignToChatSync(
                            state.account, camp, contentCamp, target.dialogId, target.title, target.username);
                    final long sleepMs;
                    synchronized (activeRunLock) {
                        if (fromDeferred) {
                            state.floodDeferredQueue.remove(target);
                        } else {
                            state.nextIndex = idx + 1;
                        }
                        if (ok) state.sent++;
                        else state.failed++;
                        state.processed++;
                        state.sentInBatch++;
                        if (activeRunEpoch == state.epoch) {
                            activeRunSent = state.sent;
                            activeRunFailed = state.failed;
                            activeRunProcessed = state.processed;
                        }
                        if (state.nextIndex < state.targets.size() || !state.floodDeferredQueue.isEmpty()) {
                            if (state.batchPauseSec > 0 && state.sentInBatch >= state.batchSize) {
                                state.sentInBatch = 0;
                                sleepMs = state.batchPauseSec * 1000L;
                            } else {
                                int span = Math.max(0, state.maxSec - state.minSec);
                                int sec = state.minSec + (span > 0 ? ThreadLocalRandom.current().nextInt(span + 1) : 0);
                                sleepMs = sec * 1000L;
                            }
                        } else {
                            sleepMs = 0L;
                        }
                    }
                    queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - 1));
                    notifyRunProgress();
                    updateActiveRunNotificationThrottled(false);

                    if (sleepMs > 0L) {
                        if (sleepMs > 10_000L) {
                            // CryoPulse [P1-6]: release PARTIAL_WAKE_LOCK before any >10s batch pause;
                            // re-acquire at top of next loop strictly for RPC send.
                            releaseWakeLockSafe(stepWakeLock);
                            stepWakeLock = null;
                            scheduleDozeResilientAlarm(System.currentTimeMillis() + sleepMs);
                        } else {
                            stepWakeLock = refreshScopedBroadcastWakeLock(stepWakeLock, sleepMs + ACTIVE_RUN_STEP_WAKELOCK_BUFFER_MS);
                        }
                        if (!sleepInterruptible(sleepMs, state.epoch, state.bEpoch)) {
                            synchronized (activeRunLock) {
                                if (activeRunPaused && activeRunEpoch == state.epoch
                                        && state.bEpoch == broadcastEpoch.get() && activeRunState == state) {
                                    state.workerActive = false;
                                    releasedOnPause = true;
                                }
                            }
                            return;
                        }
                    }
                }
            } finally {
                releaseWakeLockSafe(stepWakeLock);
                if (!releasedOnPause) {
                    final int remaining;
                    final boolean isCurrentEpoch;
                    final int finalSent;
                    final int finalFailed;
                    final int finalSkipped;
                    synchronized (activeRunLock) {
                        state.workerActive = false;
                        remaining = Math.max(0, state.targets.size() - state.processed);
                        finalSent = state.sent;
                        finalFailed = state.failed;
                        finalSkipped = state.skipped;
                        isCurrentEpoch = (activeRunEpoch == state.epoch && activeRunState == state);
                        if (isCurrentEpoch) {
                            activeRunRunning = false;
                            activeRunPaused = false;
                            activeRunCurrentTitle = "";
                            activeRunState = null;
                        }
                    }
                    if (remaining > 0) {
                        queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - remaining));
                    }
                    if (isCurrentEpoch) {
                        syncBackgroundBroadcastState(false);
                        if (finishedAll) {
                            engine.notifyBroadcastEvent(
                                    "Рассылка «" + state.campaignName + "» завершена: отправлено " + finalSent
                                            + "/" + state.targets.size()
                                            + (finalFailed > 0 ? ", ошибок: " + finalFailed : "")
                                            + (finalSkipped > 0 ? ", пропущено: " + finalSkipped : ""),
                                    finalFailed > 0);
                        }
                        notifyRunStateTransition();
                        AndroidUtilities.runOnUIThread(ColgramNativeColemailerBridge::rescheduleScheduler);
                    }
                }
            }
        });
    }

    private static boolean sleepInterruptible(long totalMs, long myRunEpoch, long bEpoch) {
        long deadline = SystemClock.elapsedRealtime() + Math.max(0L, totalMs);
        synchronized (activeRunLock) {
            while (true) {
                if (activeRunEpoch != myRunEpoch || bEpoch != broadcastEpoch.get() || activeRunPaused) {
                    return false;
                }
                long remainingMs = deadline - SystemClock.elapsedRealtime();
                if (remainingMs <= 0L) {
                    return true;
                }
                try {
                    activeRunLock.wait(remainingMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    private static boolean enqueueBroadcastDispatch(int account,
                                                    ColgramColemailerEngine.BroadcastCampaign baseCampaign,
                                                    ColgramColemailerEngine.BroadcastCampaign contentCampaign,
                                                    long dialogId,
                                                    boolean manualTrigger) {
        return enqueueBroadcastDispatch(account, baseCampaign, contentCampaign, dialogId, manualTrigger, null);
    }

    private static boolean enqueueBroadcastDispatch(int account,
                                                    ColgramColemailerEngine.BroadcastCampaign baseCampaign,
                                                    ColgramColemailerEngine.BroadcastCampaign contentCampaign,
                                                    long dialogId,
                                                    boolean manualTrigger,
                                                    long[] outDelayMs) {
        if (baseCampaign == null || contentCampaign == null || isBlockedTargetDialog(account, dialogId)) return false;
        final String flightKey = account + ":" + baseCampaign.name + ":" + dialogId;
        if (!inFlightBroadcastKeys.add(flightKey)) {
            return false;
        }
        final long epoch = broadcastEpoch.get();
        long nowMs = System.currentTimeMillis();
        int minMs = Math.max(1000, baseCampaign.minDelaySec * 1000);
        int maxMs = Math.max(minMs, baseCampaign.maxDelaySec * 1000);
        long jitterMs = minMs + (maxMs > minMs ? ThreadLocalRandom.current().nextInt(maxMs - minMs + 1) : 0);
        long scheduleAt;
        synchronized (broadcastExecutor) {
            long earliest = Math.max(nowMs, nextBroadcastReadyAtMs);
            nextBroadcastReadyAtMs = earliest + jitterMs;
            scheduleAt = earliest;
        }
        long delayMs = Math.max(0L, scheduleAt - nowMs);
        if (outDelayMs != null && outDelayMs.length > 0) {
            outDelayMs[0] = delayMs;
        }
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        // Reserve in-flight lease BEFORE returning so rescheduleScheduler() never busy-spins at 0ms!
        engine.reserveBroadcastInFlight(baseCampaign, dialogId, nowMs, delayMs + 15_000L);
        queuedBroadcastCount.incrementAndGet();
        long initialHoldMs = computeDispatchWakeLockHoldMs(delayMs);
        if (initialHoldMs > 0L) {
            acquireOrExtendDispatchWakeLock(initialHoldMs);
        } else {
            long prevDeferred = earliestDeferredDispatchAtMs;
            if (prevDeferred <= nowMs || scheduleAt < prevDeferred) {
                earliestDeferredDispatchAtMs = scheduleAt;
            }
            scheduleDozeResilientAlarm(scheduleAt);
        }
        try {
            broadcastExecutor.schedule(() -> {
                boolean handedToUi = false;
                boolean acquiredActive = false;
                try {
                    if (epoch != broadcastEpoch.get()) return;
                    if (!manualTrigger && (!ColgramConfig.isBroadcasterEnabled() || !baseCampaign.enabled)) return;
                    if (engine.isFloodBackedOff(account, dialogId, System.currentTimeMillis())) return;
                    long fireNow = System.currentTimeMillis();
                    if (earliestDeferredDispatchAtMs > 0L && earliestDeferredDispatchAtMs <= fireNow + 1_000L) {
                        earliestDeferredDispatchAtMs = 0L;
                    }
                    activeDispatchCount.incrementAndGet();
                    acquiredActive = true;
                    acquireOrExtendDispatchWakeLock(ALARM_DISPATCH_WAKELOCK_MS);
                    String title = resolveDialogTitle(account, dialogId);
                    String uname = resolveDialogUsername(account, dialogId);
                    handedToUi = dispatchCampaignToChatAsync(account, baseCampaign, contentCampaign, dialogId, title, uname, flightKey);
                } finally {
                    if (!handedToUi) {
                        inFlightBroadcastKeys.remove(flightKey);
                        engine.releaseBroadcastInFlight(baseCampaign.name, dialogId);
                        queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - 1));
                        if (acquiredActive) {
                            activeDispatchCount.updateAndGet(v -> Math.max(0, v - 1));
                        }
                        releaseDispatchWakeLock(false);
                    }
                }
            }, delayMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (Throwable t) {
            inFlightBroadcastKeys.remove(flightKey);
            engine.releaseBroadcastInFlight(baseCampaign.name, dialogId);
            queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - 1));
            releaseDispatchWakeLock(false);
            return false;
        }
    }

    private static String resolveDialogFirstName(int account, long dialogId) {
        if (dialogId <= 0L) return null;
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return null;
        TLRPC.User u = mc.getUser(dialogId);
        if (u != null && !TextUtils.isEmpty(u.first_name)) {
            return u.first_name.trim();
        }
        return null;
    }

    private static ColgramColemailerEngine.RenderedTemplate renderPersonalizedTemplate(
            int account,
            ColgramColemailerEngine.BroadcastCampaign campaign,
            long dialogId,
            String title,
            String username) {
        if (campaign == null || TextUtils.isEmpty(campaign.text)) {
            return new ColgramColemailerEngine.RenderedTemplate("", Collections.emptyList());
        }
        String firstName = resolveDialogFirstName(account, dialogId);
        return ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                campaign.text,
                campaign.getEntitiesSnapshot(),
                title,
                firstName,
                username,
                System.currentTimeMillis());
    }

    /** Converts pure-Java TextEntity models into Telegram TLRPC.MessageEntity objects for MTProto send. */
    public static ArrayList<TLRPC.MessageEntity> toTlMessageEntities(
            int account,
            List<ColgramColemailerEngine.TextEntity> src,
            int maxLen) {
        if (src == null || src.isEmpty()) return null;
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>(src.size());
        MessagesController mc = MessagesController.getInstance(account);
        for (int i = 0; i < src.size(); i++) {
            ColgramColemailerEngine.TextEntity e = src.get(i);
            if (e == null || TextUtils.isEmpty(e.type) || e.offset < 0 || e.length <= 0) continue;
            int offset = e.offset;
            int len = e.length;
            if (maxLen >= 0) {
                if (offset >= maxLen) continue;
                if ("custom_emoji".equals(e.type)) {
                    if (offset + len > maxLen) continue;
                } else {
                    len = Math.min(len, maxLen - offset);
                    if (len <= 0) continue;
                }
            }
            TLRPC.MessageEntity tl = null;
            switch (e.type) {
                case "bold":
                    tl = new TLRPC.TL_messageEntityBold();
                    break;
                case "italic":
                    tl = new TLRPC.TL_messageEntityItalic();
                    break;
                case "underline":
                    tl = new TLRPC.TL_messageEntityUnderline();
                    break;
                case "strike":
                    tl = new TLRPC.TL_messageEntityStrike();
                    break;
                case "code":
                    tl = new TLRPC.TL_messageEntityCode();
                    break;
                case "pre": {
                    TLRPC.TL_messageEntityPre pre = new TLRPC.TL_messageEntityPre();
                    pre.language = e.language == null ? "" : e.language;
                    tl = pre;
                    break;
                }
                case "spoiler":
                    tl = new TLRPC.TL_messageEntitySpoiler();
                    break;
                case "blockquote": {
                    TLRPC.TL_messageEntityBlockquote bq = new TLRPC.TL_messageEntityBlockquote();
                    bq.collapsed = e.collapsed;
                    if (e.collapsed) {
                        bq.flags |= 1;
                    }
                    tl = bq;
                    break;
                }
                case "text_url": {
                    if (TextUtils.isEmpty(e.url)) continue;
                    TLRPC.TL_messageEntityTextUrl tu = new TLRPC.TL_messageEntityTextUrl();
                    tu.url = e.url;
                    tl = tu;
                    break;
                }
                case "url":
                    tl = new TLRPC.TL_messageEntityUrl();
                    break;
                case "custom_emoji": {
                    if (e.documentId == 0L) continue;
                    TLRPC.TL_messageEntityCustomEmoji ce = new TLRPC.TL_messageEntityCustomEmoji();
                    ce.document_id = e.documentId;
                    try {
                        ce.document = AnimatedEmojiDrawable.findDocument(account, e.documentId);
                    } catch (Throwable ignored) {}
                    tl = ce;
                    break;
                }
                case "mention_name": {
                    if (e.userId <= 0L || mc == null) continue;
                    TLRPC.InputUser iu = mc.getInputUser(e.userId);
                    if (iu == null || iu instanceof TLRPC.TL_inputUserEmpty) continue;
                    TLRPC.TL_inputMessageEntityMentionName mn = new TLRPC.TL_inputMessageEntityMentionName();
                    mn.user_id = iu;
                    tl = mn;
                    break;
                }
                default:
                    continue;
            }
            if (tl != null) {
                tl.offset = offset;
                tl.length = len;
                out.add(tl);
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** Converts Telegram TLRPC.MessageEntity objects into pure-Java TextEntity models for persistence. */
    public static List<ColgramColemailerEngine.TextEntity> fromTlMessageEntities(
            List<TLRPC.MessageEntity> src,
            int maxLen) {
        if (src == null || src.isEmpty()) return Collections.emptyList();
        List<ColgramColemailerEngine.TextEntity> out = new ArrayList<>(src.size());
        for (int i = 0; i < src.size(); i++) {
            TLRPC.MessageEntity ent = src.get(i);
            if (ent == null || ent.offset < 0 || ent.length <= 0) continue;
            int offset = ent.offset;
            int len = ent.length;
            boolean isCustomEmoji = ent instanceof TLRPC.TL_messageEntityCustomEmoji;
            if (maxLen >= 0) {
                if (offset >= maxLen) continue;
                if (isCustomEmoji) {
                    if (offset + len > maxLen) continue;
                } else {
                    len = Math.min(len, maxLen - offset);
                    if (len <= 0) continue;
                }
            }
            if (ent instanceof TLRPC.TL_messageEntityBold) {
                out.add(new ColgramColemailerEngine.TextEntity("bold", offset, len, 0L, "", "", false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityItalic) {
                out.add(new ColgramColemailerEngine.TextEntity("italic", offset, len, 0L, "", "", false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityUnderline) {
                out.add(new ColgramColemailerEngine.TextEntity("underline", offset, len, 0L, "", "", false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityStrike) {
                out.add(new ColgramColemailerEngine.TextEntity("strike", offset, len, 0L, "", "", false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityCode) {
                out.add(new ColgramColemailerEngine.TextEntity("code", offset, len, 0L, "", "", false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityPre) {
                out.add(new ColgramColemailerEngine.TextEntity("pre", offset, len, 0L, "",
                        ent.language == null ? "" : ent.language, false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntitySpoiler) {
                out.add(new ColgramColemailerEngine.TextEntity("spoiler", offset, len, 0L, "", "", false, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityBlockquote) {
                out.add(new ColgramColemailerEngine.TextEntity("blockquote", offset, len, 0L, "", "",
                        ent.collapsed, 0L));
            } else if (ent instanceof TLRPC.TL_messageEntityTextUrl) {
                if (!TextUtils.isEmpty(ent.url)) {
                    out.add(new ColgramColemailerEngine.TextEntity("text_url", offset, len, 0L, ent.url, "", false, 0L));
                }
            } else if (ent instanceof TLRPC.TL_messageEntityUrl) {
                out.add(new ColgramColemailerEngine.TextEntity("url", offset, len, 0L, "", "", false, 0L));
            } else if (isCustomEmoji) {
                TLRPC.TL_messageEntityCustomEmoji ce = (TLRPC.TL_messageEntityCustomEmoji) ent;
                long docId = ce.document_id != 0L ? ce.document_id : (ce.document != null ? ce.document.id : 0L);
                if (docId != 0L) {
                    out.add(new ColgramColemailerEngine.TextEntity("custom_emoji", offset, len, docId, "", "", false, 0L));
                }
            } else if (ent instanceof TLRPC.TL_messageEntityMentionName) {
                long uid = ((TLRPC.TL_messageEntityMentionName) ent).user_id;
                if (uid > 0L) {
                    out.add(new ColgramColemailerEngine.TextEntity("mention_name", offset, len, 0L, "", "", false, uid));
                }
            } else if (ent instanceof TLRPC.TL_inputMessageEntityMentionName) {
                TLRPC.InputUser iu = ((TLRPC.TL_inputMessageEntityMentionName) ent).user_id;
                long uid = iu != null ? iu.user_id : 0L;
                if (uid > 0L) {
                    out.add(new ColgramColemailerEngine.TextEntity("mention_name", offset, len, 0L, "", "", false, uid));
                }
            }
        }
        return out;
    }

    private static void ensureDpiBypassReadyOnBg() {
        try {
            if (ColgramHookHandler.canAutoRestartDpiBypass() && !ColgramDpiBypass.isBound()) {
                ColgramDpiBypass.restartIfDeadAndWait(1500L);
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureAccountConnectionReadyForBroadcast(int account) {
        try {
            ConnectionsManager cm = ConnectionsManager.getInstance(account);
            if (cm != null && (cm.getPauseTime() != 0 || cm.colgramIsRawDisconnected())) {
                cm.resumeNetworkMaybe();
                cm.checkConnection();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean dispatchCampaignToChatSync(int account,
                                                      ColgramColemailerEngine.BroadcastCampaign baseCampaign,
                                                      ColgramColemailerEngine.BroadcastCampaign contentCampaign,
                                                      long dialogId,
                                                      String chatTitle,
                                                      String username) {
        if (baseCampaign == null || contentCampaign == null || isBlockedTargetDialog(account, dialogId)) return false;
        if (baseCampaign.ownerAccount >= 0 && baseCampaign.ownerAccount != account) return false;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        if (engine.isFloodBackedOff(account, dialogId, System.currentTimeMillis())) return false;
        ensureDpiBypassReadyOnBg();
        ColgramColemailerEngine.RenderedTemplate rendered =
                renderPersonalizedTemplate(account, contentCampaign, dialogId, chatTitle, username);
        List<List<ColgramColemailerEngine.ButtonSpec>> btns = contentCampaign.getButtonsSnapshot();
        String botToken = ColgramConfig.getHelperBotToken();
        if (!btns.isEmpty() && TextUtils.isEmpty(contentCampaign.mediaPath) && !TextUtils.isEmpty(botToken)) {
            int botStatus = trySendViaBotApi(account, baseCampaign, contentCampaign, btns, rendered, dialogId, chatTitle, botToken);
            if (botStatus != 0) {
                return botStatus > 0;
            }
        }
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final boolean[] okOut = new boolean[]{false};
        AndroidUtilities.runOnUIThread(() -> {
            try {
                okOut[0] = sendClientPost(account, baseCampaign, contentCampaign, rendered, dialogId, chatTitle);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(10L, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return okOut[0];
    }

    /** Returns true if completion was handed to UI thread (which owns removing flightKey & decrementing queue). */
    private static boolean dispatchCampaignToChatAsync(int account,
                                                       ColgramColemailerEngine.BroadcastCampaign baseCampaign,
                                                       ColgramColemailerEngine.BroadcastCampaign contentCampaign,
                                                       long dialogId,
                                                       String chatTitle,
                                                       String username,
                                                       String flightKey) {
        if (baseCampaign == null || contentCampaign == null || isBlockedTargetDialog(account, dialogId)) return false;
        if (baseCampaign.ownerAccount >= 0 && baseCampaign.ownerAccount != account) return false;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        if (engine.isFloodBackedOff(account, dialogId, System.currentTimeMillis())) return false;
        ensureDpiBypassReadyOnBg();
        ColgramColemailerEngine.RenderedTemplate rendered =
                renderPersonalizedTemplate(account, contentCampaign, dialogId, chatTitle, username);
        List<List<ColgramColemailerEngine.ButtonSpec>> btns = contentCampaign.getButtonsSnapshot();
        String botToken = ColgramConfig.getHelperBotToken();
        if (!btns.isEmpty() && TextUtils.isEmpty(contentCampaign.mediaPath) && !TextUtils.isEmpty(botToken)) {
            int botStatus = trySendViaBotApi(account, baseCampaign, contentCampaign, btns, rendered, dialogId, chatTitle, botToken);
            if (botStatus != 0) {
                return false;
            }
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                sendClientPost(account, baseCampaign, contentCampaign, rendered, dialogId, chatTitle);
            } finally {
                inFlightBroadcastKeys.remove(flightKey);
                engine.releaseBroadcastInFlight(baseCampaign.name, dialogId);
                queuedBroadcastCount.updateAndGet(v -> Math.max(0, v - 1));
                activeDispatchCount.updateAndGet(v -> Math.max(0, v - 1));
                releaseDispatchWakeLock(false);
            }
        });
        return true;
    }

    /** Returns 1 if sent, -1 if hard error (handled), 0 to fall back to client MTProto send. */
    private static int trySendViaBotApi(int account,
                                        ColgramColemailerEngine.BroadcastCampaign baseCampaign,
                                        ColgramColemailerEngine.BroadcastCampaign contentCampaign,
                                        List<List<ColgramColemailerEngine.ButtonSpec>> btns,
                                        ColgramColemailerEngine.RenderedTemplate rendered,
                                        long dialogId,
                                        String chatTitle,
                                        String botToken) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        final String markupJson = ColgramColemailerEngine.toBotApiReplyMarkupJson(btns);
        final String botChatId = toBotApiChatId(account, dialogId);
        final String renderedText = rendered != null ? rendered.text : "";
        final String entitiesJson = rendered != null
                ? ColgramColemailerEngine.toBotApiEntitiesJson(rendered.entities)
                : "";
        try {
            String apiUrl = "https://api.telegram.org/bot" + botToken + "/sendMessage";
            StringBuilder json = new StringBuilder(256);
            json.append("{\"chat_id\":").append(botChatId)
                    .append(",\"text\":\"").append(jsonEscape(renderedText)).append('"')
                    .append(",\"disable_web_page_preview\":").append(contentCampaign.disablePreview);
            if (!TextUtils.isEmpty(entitiesJson)) {
                json.append(",\"entities\":").append(entitiesJson);
            }
            if (!TextUtils.isEmpty(markupJson)) {
                json.append(",\"reply_markup\":").append(markupJson);
            }
            json.append('}');
            ColgramHttp.Response resp = ColgramHttp.post(apiUrl, json.toString(), null);
            if (resp != null && resp.code >= 200 && resp.code < 300) {
                engine.markBroadcastSentAndRecordSuccess(baseCampaign, dialogId, System.currentTimeMillis() / 1000L);
                engine.recordDelivery(baseCampaign.name, dialogId, chatTitle, ColgramColemailerEngine.DELIVERY_SENT, "Bot API");
                engine.recordPingRpc(dialogId, "broadcast_bot_api", true, baseCampaign.name);
                return 1;
            }
            if (resp != null && resp.code == 429) {
                long waitSec = ColgramColemailerEngine.parseFloodWaitSeconds(resp.body);
                if (waitSec <= 0L) waitSec = 60L;
                engine.recordFloodWait(account, dialogId, waitSec, System.currentTimeMillis());
                engine.recordCampaignDispatchOutcome(baseCampaign.name, false, "FLOOD_WAIT_" + waitSec);
                engine.recordDelivery(baseCampaign.name, dialogId, chatTitle, ColgramColemailerEngine.DELIVERY_FLOOD_WAIT, "HTTP 429 (" + waitSec + "с)");
                engine.recordPingRpc(dialogId, "broadcast_bot_api_429", false, "HTTP 429 wait=" + waitSec + "s");
                AndroidUtilities.runOnUIThread(ColgramNativeColemailerBridge::rescheduleScheduler);
                return -1;
            }
            if (resp != null && (resp.code == 401 || resp.code == 404)) {
                engine.recordDeliveryFailureBackoff(account, dialogId, 300L, System.currentTimeMillis());
                engine.recordCampaignDispatchOutcome(baseCampaign.name, false, "BOT_TOKEN_INVALID_" + resp.code);
                engine.recordDelivery(baseCampaign.name, dialogId, chatTitle, ColgramColemailerEngine.DELIVERY_FAILED, "HTTP " + resp.code);
                engine.recordPingRpc(dialogId, "broadcast_bot_api_unauth", false, "HTTP " + resp.code);
                return -1;
            }
            if (resp != null && (resp.code == 400 || resp.code == 403)
                    && resp.body != null && resp.body.toUpperCase(Locale.ROOT).contains("FORBIDDEN")) {
                engine.recordFloodWait(account, dialogId, 86400L, System.currentTimeMillis());
                engine.recordCampaignDispatchOutcome(baseCampaign.name, false, "CHAT_WRITE_FORBIDDEN");
                engine.recordDelivery(baseCampaign.name, dialogId, chatTitle, ColgramColemailerEngine.DELIVERY_FAILED, "CHAT_WRITE_FORBIDDEN");
                engine.recordPingRpc(dialogId, "broadcast_bot_api_forbidden", false,
                        ColgramSessionHygiene.redactBotToken(resp.body));
                return -1;
            }
            engine.recordPingRpc(
                    dialogId, "broadcast_bot_api_fallback", false, "HTTP " + (resp == null ? -1 : resp.code));
        } catch (Throwable t) {
            engine.recordPingRpc(dialogId, "broadcast_bot_api_err", false,
                    ColgramSessionHygiene.redactBotToken(t.getMessage()));
        }
        return 0;
    }

    private static boolean isImageFilePath(String path) {
        if (TextUtils.isEmpty(path)) return false;
        String low = path.toLowerCase(Locale.ROOT);
        return low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png") || low.endsWith(".webp");
    }

    private static boolean isVideoFilePath(String path) {
        if (TextUtils.isEmpty(path)) return false;
        String low = path.toLowerCase(Locale.ROOT);
        return low.endsWith(".mp4") || low.endsWith(".mov") || low.endsWith(".mkv")
                || low.endsWith(".webm") || low.endsWith(".m4v");
    }

    private static boolean sendClientPost(int account,
                                          ColgramColemailerEngine.BroadcastCampaign baseCampaign,
                                          ColgramColemailerEngine.BroadcastCampaign contentCampaign,
                                          ColgramColemailerEngine.RenderedTemplate rendered,
                                          long dialogId,
                                          String chatTitle) {
        if (baseCampaign == null || contentCampaign == null || isBlockedTargetDialog(account, dialogId)) return false;
        if (baseCampaign.ownerAccount >= 0 && baseCampaign.ownerAccount != account) return false;
        ensureAccountConnectionReadyForBroadcast(account);
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        try {
            String baseText = rendered != null ? rendered.text : "";
            List<ColgramColemailerEngine.TextEntity> storedEntities = contentCampaign.getEntitiesSnapshot();
            ArrayList<TLRPC.MessageEntity> finalEntities;
            String finalBody;
            if (!storedEntities.isEmpty()) {
                finalBody = baseText;
                finalEntities = toTlMessageEntities(account, rendered.entities, finalBody.length());
            } else {
                CharSequence[] msgHolder = new CharSequence[]{baseText};
                finalEntities = MediaDataController.getInstance(account).getEntities(msgHolder, true, true);
                finalBody = msgHolder[0] == null ? "" : msgHolder[0].toString();
            }

            StringBuilder payload = new StringBuilder(finalBody);
            List<List<ColgramColemailerEngine.ButtonSpec>> btns = contentCampaign.getButtonsSnapshot();
            if (!btns.isEmpty()) {
                boolean anyBtn = false;
                for (List<ColgramColemailerEngine.ButtonSpec> row : btns) {
                    if (row == null) continue;
                    boolean rowAdded = false;
                    for (ColgramColemailerEngine.ButtonSpec b : row) {
                        if (b != null && "url".equals(b.type)
                                && !TextUtils.isEmpty(b.value) && !TextUtils.isEmpty(b.text)) {
                            if (!anyBtn) {
                                if (payload.length() > 0) payload.append("\n\n");
                                anyBtn = true;
                            } else if (!rowAdded) {
                                payload.append('\n');
                            } else {
                                payload.append(" | ");
                            }
                            int btnStart = payload.length();
                            payload.append(b.text);
                            if (finalEntities == null) finalEntities = new ArrayList<>();
                            TLRPC.TL_messageEntityTextUrl linkEnt = new TLRPC.TL_messageEntityTextUrl();
                            linkEnt.offset = btnStart;
                            linkEnt.length = b.text.length();
                            linkEnt.url = b.value;
                            finalEntities.add(linkEnt);
                            rowAdded = true;
                        }
                    }
                }
            }
            String finalText = payload.toString();

            Long prevTsObj = baseCampaign.chatLastSentAt.get(dialogId);
            long prevTs = prevTsObj == null ? 0L : prevTsObj;
            long nowMs = System.currentTimeMillis();
            putPendingClientSendBounded(
                    accountKey(account, dialogId),
                    new PendingClientSend(baseCampaign.name, chatTitle, prevTs, nowMs),
                    nowMs);
            int autoDelSec = contentCampaign.autoDeleteSec > 0 ? contentCampaign.autoDeleteSec : baseCampaign.autoDeleteSec;
            if (autoDelSec > 0) {
                putPendingAutoDeleteBounded(accountKey(account, dialogId), autoDelSec, nowMs);
            }

            String mediaPath = contentCampaign.mediaPath;
            if (!TextUtils.isEmpty(mediaPath) && new File(mediaPath).isFile()) {
                AccountInstance ai = AccountInstance.getInstance(account);
                if (isImageFilePath(mediaPath)) {
                    SendMessagesHelper.prepareSendingPhoto(
                            ai, mediaPath, null, dialogId, null, null, null,
                            finalText, finalEntities, null, null, 0, null, true, 0, 0, null);
                } else if (isVideoFilePath(mediaPath)) {
                    SendMessagesHelper.prepareSendingVideo(
                            ai, mediaPath, null, null, null, dialogId,
                            null, null, null, null, finalEntities,
                            0, null, true, 0, 0, false, false,
                            finalText, null, 0L, 0L);
                } else {
                    ArrayList<String> docPaths = new ArrayList<>(1);
                    docPaths.add(mediaPath);
                    SendMessagesHelper.prepareSendingDocuments(
                            ai, docPaths, docPaths, null,
                            finalText, finalEntities, null, dialogId,
                            null, null, null, null, null,
                            true, 0, 0, null, null, 0L, false, 0L, 0L, null);
                }
            } else {
                SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(
                        finalText,
                        dialogId,
                        null, null, null,
                        !contentCampaign.disablePreview,
                        finalEntities,
                        null, null, true, 0, 0, null, false
                );
                SendMessagesHelper.getInstance(account).sendMessage(params);
            }
            engine.markBroadcastSentAndRecordSuccess(baseCampaign, dialogId, System.currentTimeMillis() / 1000L);
            engine.recordDelivery(baseCampaign.name, dialogId, chatTitle, ColgramColemailerEngine.DELIVERY_SENT,
                    !TextUtils.isEmpty(mediaPath) ? "медиа + текст" : "MTProto");
            engine.recordPingRpc(dialogId, "broadcast_client", true, baseCampaign.name);
            return true;
        } catch (Throwable t) {
            FileLog.e(t);
            ColgramCrashGuard.recordNonFatal("colemailer_send", t);
            engine.recordDeliveryFailureBackoff(account, dialogId, 60L, System.currentTimeMillis());
            engine.recordCampaignDispatchOutcome(baseCampaign.name, false, t.getMessage());
            engine.recordDelivery(baseCampaign.name, dialogId, chatTitle, ColgramColemailerEngine.DELIVERY_FAILED,
                    t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            engine.recordPingRpc(dialogId, "broadcast_client_err", false, t.getMessage());
            return false;
        }
    }

    /** Hooked from SendMessagesHelper.performSendMessageRequest on server error (FLOOD_WAIT / SLOWMODE / FORBIDDEN). */
    public static void onSendMessageError(int account, long dialogId, String errorText) {
        if (TextUtils.isEmpty(errorText) || dialogId == 0L) return;
        try {
            String upper = errorText.toUpperCase(Locale.ROOT);
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            String key = accountKey(account, dialogId);
            PendingClientSend pending = lastDispatchedCampaignByDialog.remove(key);
            long nowMs = System.currentTimeMillis();
            boolean isFreshCampaignSend = pending != null && (nowMs - pending.dispatchedAtMs) <= PENDING_CLIENT_SEND_TTL_MS;
            if (upper.contains("FLOOD_WAIT") || upper.contains("SLOWMODE_WAIT")) {
                long waitSec = ColgramColemailerEngine.parseFloodWaitSeconds(errorText);
                if (waitSec <= 0L) waitSec = 60L;
                engine.recordFloodWait(account, dialogId, waitSec, nowMs);
                if (isFreshCampaignSend) {
                    engine.rollbackClientSendAndRecordFailure(pending.campaignName, dialogId, pending.prevLastSentSec, errorText);
                    engine.recordDelivery(pending.campaignName, dialogId, pending.chatTitle,
                            ColgramColemailerEngine.DELIVERY_FLOOD_WAIT, errorText + " (" + waitSec + "с)");
                }
                engine.recordPingRpc(dialogId, "send_wait", false, errorText);
                AndroidUtilities.runOnUIThread(ColgramNativeColemailerBridge::rescheduleScheduler);
            } else if (upper.contains("CHAT_WRITE_FORBIDDEN") || (upper.contains("CHAT_SEND_") && upper.contains("_FORBIDDEN"))) {
                engine.recordFloodWait(account, dialogId, 86400L, nowMs);
                if (isFreshCampaignSend) {
                    engine.rollbackClientSendAndRecordFailure(pending.campaignName, dialogId, pending.prevLastSentSec, errorText);
                    engine.recordDelivery(pending.campaignName, dialogId, pending.chatTitle,
                            ColgramColemailerEngine.DELIVERY_FAILED, errorText);
                }
                engine.recordPingRpc(dialogId, "send_forbidden", false, errorText);
            } else if (isFreshCampaignSend) {
                engine.recordDeliveryFailureBackoff(account, dialogId, 60L, nowMs);
                engine.rollbackClientSendAndRecordFailure(pending.campaignName, dialogId, pending.prevLastSentSec, errorText);
                engine.recordDelivery(pending.campaignName, dialogId, pending.chatTitle,
                        ColgramColemailerEngine.DELIVERY_FAILED, errorText);
                engine.recordPingRpc(dialogId, "send_error", false, errorText);
            }
        } catch (Throwable tr) {
            ColgramCrashGuard.recordNonFatal("colemailer_send_err", tr);
        }
    }

    /**
     * Self-only Saved Messages `!` command controller for Folder Broadcaster.
     *
     * Hard security invariants:
     *  1. Enabled by default (`ColgramConfig.isColemailerCommandsEnabled()` defaults to true),
     *     while `ColgramConfig.isBroadcasterEnabled()` remains false until explicitly started.
     *  2. Strictly triggers ONLY when `peerDialogId == selfUserId` (Saved Messages, outgoing only).
     *  3. Never fires on incoming messages or in any group/channel/DM with another user.
     *  4. Zero recursion guaranteed via ThreadLocal `inBangCommandReply` guard + `📨 ` reply prefix.
     */
    public static boolean tryHandleSelfSavedCommand(int account, long peerDialogId, String text,
                                                    ArrayList<TLRPC.MessageEntity> entities,
                                                    MessageObject replyToMsg,
                                                    String attachPath,
                                                    TLRPC.TL_photo attachPhoto,
                                                    TLRPC.TL_document attachDocument) {
        if (Boolean.TRUE.equals(inBangCommandReply.get())) return false;
        if (!ColgramConfig.isColemailerCommandsEnabled()) return false;
        if (TextUtils.isEmpty(text)) return false;
        int safeAcc = (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) ? account : UserConfig.selectedAccount;
        long selfId = UserConfig.getInstance(safeAcc).getClientUserId();
        if (selfId <= 0L || peerDialogId != selfId) {
            return false;
        }
        ColgramColemailerEngine.BangCommand cmd = ColgramColemailerEngine.parseBangCommand(text);
        if (cmd == null) {
            return false;
        }
        String reply = executeSelfSavedBangCommand(
                safeAcc, cmd, text, entities, replyToMsg, attachPath, attachPhoto, attachDocument);
        ColgramColemailerEngine.getInstance().notifyBroadcastEvent(
                "Команда !" + cmd.action + (cmd.valid ? " выполнена" : ": ошибка"), !cmd.valid);
        postSavedCommandReply(safeAcc, selfId, reply);
        return true;
    }

    public static boolean tryHandleSelfSavedCommand(int account, long peerDialogId, String text,
                                                    ArrayList<TLRPC.MessageEntity> entities) {
        return tryHandleSelfSavedCommand(account, peerDialogId, text, entities, null, null, null, null);
    }

    public static boolean tryHandleSelfSavedCommand(int account, long peerDialogId, String text) {
        return tryHandleSelfSavedCommand(account, peerDialogId, text, null, null, null, null, null);
    }

    /** One-tap UI helper: posts `!инструкция` directly into the current account's Saved Messages. */
    public static boolean sendInstructionToSavedMessages(int account) {
        int safeAcc = (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) ? account : UserConfig.selectedAccount;
        long selfId = UserConfig.getInstance(safeAcc).getClientUserId();
        if (selfId <= 0L) return false;
        postSavedCommandReply(safeAcc, selfId, ColgramColemailerEngine.formatBangInstructionText());
        return true;
    }

    private static String resolveExistingMediaPath(int account, MessageObject replyToMsg,
                                                   String attachPath, TLRPC.TL_photo attachPhoto,
                                                   TLRPC.TL_document attachDocument) {
        if (!TextUtils.isEmpty(attachPath) && new File(attachPath).isFile()) {
            return attachPath;
        }
        try {
            FileLoader fl = FileLoader.getInstance(account);
            if (fl != null) {
                if (attachDocument != null) {
                    File f = fl.getPathToAttach(attachDocument, true);
                    if (f != null && f.isFile()) return f.getAbsolutePath();
                }
                if (attachPhoto != null && attachPhoto.sizes != null && !attachPhoto.sizes.isEmpty()) {
                    TLRPC.PhotoSize best = FileLoader.getClosestPhotoSizeWithSize(attachPhoto.sizes, 2560);
                    if (best != null) {
                        File f = fl.getPathToAttach(best, true);
                        if (f != null && f.isFile()) return f.getAbsolutePath();
                    }
                }
                if (replyToMsg != null && replyToMsg.messageOwner != null) {
                    File f = fl.getPathToMessage(replyToMsg.messageOwner);
                    if (f != null && f.isFile()) return f.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static Long resolveDialogByQuery(int account, String query, MessageObject replyToMsg) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty() && replyToMsg != null && replyToMsg.messageOwner != null
                && replyToMsg.messageOwner.fwd_from != null && replyToMsg.messageOwner.fwd_from.from_id != null) {
            long fwdDid = MessageObject.getPeerId(replyToMsg.messageOwner.fwd_from.from_id);
            if (fwdDid != 0L) return fwdDid;
        }
        if (q.isEmpty()) return null;
        try {
            return Long.parseLong(q);
        } catch (NumberFormatException ignored) {}
        String cleanUser = q.startsWith("@") ? q.substring(1).toLowerCase(Locale.ROOT) : q.toLowerCase(Locale.ROOT);
        String normQ = ColgramColemailerEngine.normalizeFolderQuery(q);
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return null;
        ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
        Long partialMatch = null;
        if (dialogs != null) {
            for (int i = 0, n = dialogs.size(); i < n; i++) {
                TLRPC.Dialog d = dialogs.get(i);
                if (d == null || d.id == 0L) continue;
                String title = "";
                String uname = "";
                if (d.id > 0L) {
                    TLRPC.User u = mc.getUser(d.id);
                    if (u != null) {
                        title = ((u.first_name != null ? u.first_name : "") + " " + (u.last_name != null ? u.last_name : "")).trim();
                        uname = u.username != null ? u.username.toLowerCase(Locale.ROOT) : "";
                    }
                } else {
                    TLRPC.Chat c = mc.getChat(-d.id);
                    if (c != null) {
                        title = c.title != null ? c.title : "";
                        uname = c.username != null ? c.username.toLowerCase(Locale.ROOT) : "";
                    }
                }
                if (!uname.isEmpty() && uname.equals(cleanUser)) {
                    return d.id;
                }
                if (!title.isEmpty() && title.equalsIgnoreCase(q)) {
                    return d.id;
                }
                if (partialMatch == null && !normQ.isEmpty()
                        && ColgramColemailerEngine.normalizeFolderQuery(title).contains(normQ)) {
                    partialMatch = d.id;
                }
            }
        }
        return partialMatch;
    }

    private static String executeSelfSavedBangCommand(int account, ColgramColemailerEngine.BangCommand cmd,
                                                      String rawText, ArrayList<TLRPC.MessageEntity> rawEntities,
                                                      MessageObject replyToMsg,
                                                      String attachPath, TLRPC.TL_photo attachPhoto,
                                                      TLRPC.TL_document attachDocument) {
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        ColgramColemailerEngine.BroadcastCampaign camp = engine.getOrCreateDefaultCampaign(account);

        // Allow reply-to-message template capture on bare `!текст`
        if ("text".equals(cmd.action) && TextUtils.isEmpty(cmd.rawArg) && replyToMsg != null && replyToMsg.messageOwner != null) {
            String srcText = !TextUtils.isEmpty(replyToMsg.messageOwner.message)
                    ? replyToMsg.messageOwner.message
                    : (replyToMsg.caption != null ? replyToMsg.caption.toString() : "");
            List<ColgramColemailerEngine.TextEntity> capturedEntities =
                    fromTlMessageEntities(replyToMsg.messageOwner.entities, srcText.length());
            String capturedMedia = resolveExistingMediaPath(account, replyToMsg, attachPath, attachPhoto, attachDocument);
            if (TextUtils.isEmpty(srcText) && TextUtils.isEmpty(capturedMedia)) {
                return "📨 Ошибка: сообщение в ответе не содержит текста или скачанного медиа.";
            }
            ColgramColemailerEngine.ParsedPost parsed = ColgramColemailerEngine.extractButtonsFromPost(srcText);
            camp.text = parsed.body;
            camp.buttons.clear();
            if (!parsed.buttons.isEmpty()) {
                camp.buttons.addAll(parsed.buttons);
            } else if (replyToMsg.messageOwner.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
                TLRPC.TL_replyInlineMarkup rm = (TLRPC.TL_replyInlineMarkup) replyToMsg.messageOwner.reply_markup;
                if (rm.rows != null) {
                    for (TL_keyboard.KeyboardInlineButtonRow row : rm.rows) {
                        if (row == null || row.buttons == null) continue;
                        List<ColgramColemailerEngine.ButtonSpec> bRow = new ArrayList<>();
                        for (TL_keyboard.KeyboardInlineButton kb : row.buttons) {
                            if (kb != null && kb.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                                String btnUrl = ((TL_keyboard.TL_inlineButtonTypeUrl) kb.type).url;
                                if (!TextUtils.isEmpty(kb.text) && !TextUtils.isEmpty(btnUrl)) {
                                    bRow.add(new ColgramColemailerEngine.ButtonSpec(kb.text, "url", btnUrl));
                                }
                            }
                        }
                        if (!bRow.isEmpty()) camp.buttons.add(bRow);
                    }
                }
            }
            List<ColgramColemailerEngine.TextEntity> shifted = parsed.body.isEmpty()
                    ? Collections.emptyList()
                    : ColgramColemailerEngine.sliceAndShiftEntities(capturedEntities, 0, parsed.body.length());
            camp.setEntities(shifted);
            if (!TextUtils.isEmpty(capturedMedia)) {
                String oldMedia = camp.mediaPath;
                camp.mediaPath = capturedMedia;
                if (!capturedMedia.equals(oldMedia)) {
                    deleteStagedMediaIfUnreferenced(ApplicationLoader.applicationContext, oldMedia, camp.name);
                }
            }
            engine.addOrUpdateCampaign(camp);
            return "📨 Шаблон взят из ответа (" + camp.text.length() + " симв."
                    + (camp.getEntitiesSnapshot().isEmpty() ? "" : ", стилей/эмодзи: " + camp.getEntitiesSnapshot().size())
                    + (camp.buttons.isEmpty() ? "" : ", рядов кнопок: " + camp.buttons.size())
                    + (TextUtils.isEmpty(capturedMedia) ? "" : ", +медиа") + ").";
        }

        if (!cmd.valid) {
            return "📨 Ошибка: " + cmd.error;
        }

        switch (cmd.action) {
            case "help":
                return ColgramColemailerEngine.formatBangInstructionText();

            case "broadcast": {
                String arg = cmd.rawArg.trim();
                if (arg.equals("вкл") || arg.equals("on") || arg.equals("1")) {
                    ColgramConfig.setBroadcasterEnabled(true);
                    rescheduleScheduler();
                    notifyBroadcastStateChanged();
                    return "📨 Рассыльщик Colgram включён. Для запуска используйте !старт или откройте настройки рассылки.";
                }
                if (arg.equals("выкл") || arg.equals("off") || arg.equals("0")) {
                    stopScheduler();
                    camp.enabled = false;
                    engine.addOrUpdateCampaign(camp);
                    ColgramConfig.setBroadcasterEnabled(false);
                    notifyBroadcastStateChanged();
                    return "📨 Рассыльщик Colgram выключен и остановлен.";
                }
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                return "📨 Рассыльщик Colgram: " + (ColgramConfig.isBroadcasterEnabled() ? "Вкл" : "Выкл")
                        + "\nПапок: " + camp.folderNames.size() + " • Получателей: " + resolved.size()
                        + "\nКоманды: !рассылка вкл | !рассылка выкл | !статус | !инструкция";
            }

            case "folders": {
                List<FolderInfo> folders = listAvailableFolders(account);
                if (folders.isEmpty()) {
                    return "📨 Папки Telegram не найдены. Создайте папку в Telegram и повторите !папки.";
                }
                StringBuilder sb = new StringBuilder("📨 Доступные папки Telegram:\n");
                for (int i = 0; i < folders.size(); i++) {
                    FolderInfo f = folders.get(i);
                    boolean sel = camp.folderIds.contains(f.id) || camp.folderNames.contains(f.name);
                    sb.append(i + 1).append(". ").append(sel ? "✅ " : "⬜ ")
                            .append(f.name).append(" (id=").append(f.id)
                            .append(", чатов: ").append(f.chatCount).append(")\n");
                }
                sb.append("\nВыбрать/снять папку: !папка <имя или номер>");
                return sb.toString().trim();
            }

            case "folder": {
                List<FolderInfo> folders = listAvailableFolders(account);
                FolderInfo match = null;
                String arg = cmd.rawArg.trim();
                try {
                    int idx = Integer.parseInt(arg);
                    if (idx >= 1 && idx <= folders.size()) {
                        match = folders.get(idx - 1);
                    } else {
                        for (FolderInfo f : folders) {
                            if (f.id == idx) { match = f; break; }
                        }
                    }
                } catch (NumberFormatException ignored) {}
                if (match == null) {
                    for (FolderInfo f : folders) {
                        if (f.name.equalsIgnoreCase(arg)) { match = f; break; }
                    }
                }
                if (match == null) {
                    String normArg = ColgramColemailerEngine.normalizeFolderQuery(arg);
                    if (!normArg.isEmpty()) {
                        for (FolderInfo f : folders) {
                            if (ColgramColemailerEngine.normalizeFolderQuery(f.name).equals(normArg)) {
                                match = f;
                                break;
                            }
                        }
                        if (match == null) {
                            for (FolderInfo f : folders) {
                                if (ColgramColemailerEngine.normalizeFolderQuery(f.name).contains(normArg)) {
                                    match = f;
                                    break;
                                }
                            }
                        }
                    }
                }
                if (match == null) {
                    return "📨 Папка «" + arg + "» не найдена. Проверьте список через !папки.";
                }
                String normMatch = ColgramColemailerEngine.normalizeFolderQuery(match.name);
                boolean hadByName = camp.folderNames.contains(match.name);
                if (!hadByName && !normMatch.isEmpty()) {
                    for (String fn : camp.folderNames) {
                        if (ColgramColemailerEngine.normalizeFolderQuery(fn).equals(normMatch)) {
                            hadByName = true;
                            break;
                        }
                    }
                }
                boolean removed = camp.folderIds.remove(match.id) || hadByName;
                if (removed) {
                    camp.folderNames.remove(match.name);
                    if (!normMatch.isEmpty()) {
                        java.util.Iterator<String> it = camp.folderNames.iterator();
                        while (it.hasNext()) {
                            if (ColgramColemailerEngine.normalizeFolderQuery(it.next()).equals(normMatch)) {
                                it.remove();
                            }
                        }
                    }
                } else {
                    camp.folderIds.add(match.id);
                    camp.folderNames.add(match.name);
                }
                camp.folderName = camp.folderNames.isEmpty() ? "" : camp.folderNames.iterator().next();
                engine.addOrUpdateCampaign(camp);
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                return "📨 Папка «" + match.name + "» " + (removed ? "убрана из рассылки" : "добавлена в рассылку")
                        + ".\nВыбрано папок: " + camp.folderNames.size()
                        + " • Итого получателей: " + resolved.size();
            }

            case "chats": {
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                StringBuilder sb = new StringBuilder("📨 Получатели рассылки (").append(resolved.size()).append(")\n");
                sb.append("Вручную добавлено: ").append(camp.includeChatIds.size())
                        .append(" • Исключено: ").append(camp.excludeChatIds.size()).append('\n');
                int lim = Math.min(resolved.size(), 25);
                for (int i = 0; i < lim; i++) {
                    ColgramColemailerEngine.DialogCandidate c = resolved.get(i);
                    sb.append(i + 1).append(". ").append(c.title).append(" [").append(c.dialogId).append("]\n");
                }
                if (resolved.size() > lim) {
                    sb.append("… и ещё ").append(resolved.size() - lim).append(" чатов\n");
                }
                sb.append("\nДобавить: !добавить <id/@user/имя> • Убрать: !удалить <id/@user/имя>");
                return sb.toString().trim();
            }

            case "add_chat": {
                Long did = resolveDialogByQuery(account, cmd.rawArg, replyToMsg);
                if (did == null || did == 0L) {
                    return "📨 Не найден чат «" + cmd.rawArg + "». Укажите ID, @username или часть названия: !добавить @channel";
                }
                if (isBlockedTargetDialog(account, did)) {
                    return "📨 Нельзя добавить защищённый/служебный диалог (" + did + ").";
                }
                camp.excludeChatIds.remove(did);
                camp.includeChatIds.add(did);
                engine.addOrUpdateCampaign(camp);
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                return "📨 Чат " + did + " добавлен в рассылку. Итого получателей: " + resolved.size();
            }

            case "remove_chat": {
                Long did = resolveDialogByQuery(account, cmd.rawArg, replyToMsg);
                if (did == null || did == 0L) {
                    return "📨 Не найден чат «" + cmd.rawArg + "». Укажите ID, @username или часть названия: !удалить @channel";
                }
                camp.includeChatIds.remove(did);
                camp.excludeChatIds.add(did);
                engine.addOrUpdateCampaign(camp);
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                return "📨 Чат " + did + " исключён из рассылки. Итого получателей: " + resolved.size();
            }

            case "text": {
                ColgramColemailerEngine.ParsedPost parsed = ColgramColemailerEngine.extractButtonsFromPost(cmd.rawArg);
                camp.text = parsed.body;
                camp.buttons.clear();
                camp.buttons.addAll(parsed.buttons);
                List<ColgramColemailerEngine.TextEntity> preservedEntities = Collections.emptyList();
                if (rawEntities != null && !rawEntities.isEmpty() && rawText != null && !parsed.body.isEmpty()) {
                    int bodyStart = cmd.bodyOffset;
                    if (bodyStart < 0 || bodyStart + parsed.body.length() > rawText.length()
                            || !rawText.regionMatches(bodyStart, parsed.body, 0, parsed.body.length())) {
                        int searchFrom = Math.max(0, cmd.bodyOffset);
                        bodyStart = rawText.indexOf(parsed.body, searchFrom);
                    }
                    if (bodyStart >= 0) {
                        List<ColgramColemailerEngine.TextEntity> rawConverted =
                                fromTlMessageEntities(rawEntities, rawText.length());
                        preservedEntities = ColgramColemailerEngine.sliceAndShiftEntities(
                                rawConverted, bodyStart, bodyStart + parsed.body.length());
                    }
                }
                camp.setEntities(preservedEntities);
                String attachedMedia = resolveExistingMediaPath(account, null, attachPath, attachPhoto, attachDocument);
                if (!TextUtils.isEmpty(attachedMedia)) {
                    String oldMedia = camp.mediaPath;
                    camp.mediaPath = attachedMedia;
                    if (!attachedMedia.equals(oldMedia)) {
                        deleteStagedMediaIfUnreferenced(ApplicationLoader.applicationContext, oldMedia, camp.name);
                    }
                }
                engine.addOrUpdateCampaign(camp);
                int entCount = camp.getEntitiesSnapshot().size();
                return "📨 Текст рассылки обновлён (" + camp.text.length() + " симв."
                        + (entCount > 0 ? ", стилей/эмодзи: " + entCount : "")
                        + (camp.buttons.isEmpty() ? "" : ", рядов кнопок: " + camp.buttons.size())
                        + (TextUtils.isEmpty(attachedMedia) ? "" : ", +медиа") + ").";
            }

            case "media": {
                String arg = cmd.rawArg.trim();
                if (arg.equals("убрать") || arg.equals("удалить") || arg.equals("clear")
                        || arg.equals("off") || arg.equals("нет") || arg.equals("сброс")) {
                    String oldMedia = camp.mediaPath;
                    camp.mediaPath = "";
                    engine.addOrUpdateCampaign(camp);
                    deleteStagedMediaIfUnreferenced(ApplicationLoader.applicationContext, oldMedia, camp.name);
                    return "📨 Медиавложение убрано из рассылки.";
                }
                String resolvedMedia = resolveExistingMediaPath(account, replyToMsg, attachPath, attachPhoto, attachDocument);
                if (TextUtils.isEmpty(resolvedMedia)) {
                    if (!TextUtils.isEmpty(camp.mediaPath) && arg.isEmpty()) {
                        return "📨 Текущее медиа: " + new File(camp.mediaPath).getName()
                                + "\nЧтобы заменить — отправьте файл с подписью !медиа или ответьте !медиа на скачанное медиа. Убрать: !медиа убрать";
                    }
                    return "📨 Медиа не найдено. Отправьте фото/видео/файл с подписью !медиа, либо ответьте !медиа на скачанное сообщение, либо !медиа убрать.";
                }
                String oldMedia = camp.mediaPath;
                camp.mediaPath = resolvedMedia;
                engine.addOrUpdateCampaign(camp);
                if (!resolvedMedia.equals(oldMedia)) {
                    deleteStagedMediaIfUnreferenced(ApplicationLoader.applicationContext, oldMedia, camp.name);
                }
                return "📨 Медиа прикреплено к рассылке: " + new File(resolvedMedia).getName();
            }

            case "repeat": {
                if (cmd.intA < 0) {
                    return camp.repeatIntervalMin > 0
                            ? "📨 Автоповтор: каждые " + camp.repeatIntervalMin + " мин. Отключить: !автоповтор выкл"
                            : "📨 Автоповтор выключен. Включить: !автоповтор 30м или !автоповтор 2ч";
                }
                camp.repeatIntervalMin = cmd.intA;
                if (cmd.intA > 0) {
                    camp.mode = ColgramColemailerEngine.MODE_INTERVAL;
                    camp.intervalSec = cmd.intA * 60L;
                    camp.enabled = true;
                } else {
                    camp.mode = ColgramColemailerEngine.MODE_INTERVAL;
                    camp.intervalSec = 0L;
                    camp.enabled = false;
                }
                engine.addOrUpdateCampaign(camp);
                rescheduleScheduler();
                notifyBroadcastStateChanged();
                return cmd.intA > 0
                        ? "📨 Автоповтор установлен: каждые " + cmd.intA + " мин."
                        : "📨 Автоповтор отключён.";
            }

            case "autodelete": {
                if (cmd.intA < 0) {
                    return camp.autoDeleteSec > 0
                            ? "📨 Автоудаление отправленных постов: через " + camp.autoDeleteSec + " сек. Отключить: !автоудаление выкл"
                            : "📨 Автоудаление выключено (по умолчанию). Пример: !автоудаление 60с или !автоудаление 5м";
                }
                camp.autoDeleteSec = cmd.intA;
                engine.addOrUpdateCampaign(camp);
                return cmd.intA > 0
                        ? "📨 Автоудаление отправленных постов: через " + cmd.intA + " сек."
                        : "📨 Автоудаление отключено.";
            }

            case "buttons": {
                String arg = cmd.rawArg.trim();
                if (arg.isEmpty()) {
                    if (camp.buttons.isEmpty()) {
                        return "📨 Кнопки не заданы. Пример:\n!кнопки [Канал](https://t.me/example)\nУбрать: !кнопки убрать";
                    }
                    return "📨 Текущие кнопки:\n" + ColgramColemailerEngine.formatButtonsPreview(camp.buttons)
                            + "\nУбрать: !кнопки убрать";
                }
                String low = arg.toLowerCase(Locale.ROOT);
                if (low.equals("убрать") || low.equals("clear") || low.equals("нет") || low.equals("off") || low.equals("сброс")) {
                    camp.buttons.clear();
                    engine.addOrUpdateCampaign(camp);
                    return "📨 Кнопки рассылки очищены.";
                }
                List<List<ColgramColemailerEngine.ButtonSpec>> parsedBtns;
                try {
                    parsedBtns = ColgramColemailerEngine.parseButtonLayout(arg);
                } catch (IllegalArgumentException badBtn) {
                    return "📨 Неверный формат кнопок. Пример: !кнопки [Текст](https://example.com)";
                }
                if (parsedBtns.isEmpty()) {
                    return "📨 Не удалось разобрать кнопки. Формат: !кнопки [Текст](https://example.com)";
                }
                camp.buttons.clear();
                camp.buttons.addAll(parsedBtns);
                engine.addOrUpdateCampaign(camp);
                return "📨 Кнопки обновлены (рядов: " + camp.buttons.size() + ").";
            }

            case "log": {
                if ("clear".equals(cmd.rawArg)) {
                    engine.clearDeliveryLog();
                    return "📨 Журнал отправок очищен.";
                }
                List<ColgramColemailerEngine.DeliveryEntry> entries = engine.listDeliveryLog(cmd.intA > 0 ? cmd.intA : 10);
                if (entries.isEmpty()) {
                    return "📨 Журнал отправок пуст.";
                }
                StringBuilder sb = new StringBuilder("📨 Последние отправки (").append(entries.size()).append("):\n");
                for (int i = 0; i < entries.size(); i++) {
                    ColgramColemailerEngine.DeliveryEntry e = entries.get(i);
                    String icon = ColgramColemailerEngine.DELIVERY_SENT.equals(e.status) ? "✅"
                            : (ColgramColemailerEngine.DELIVERY_FLOOD_WAIT.equals(e.status) ? "⏳"
                            : (ColgramColemailerEngine.DELIVERY_SKIPPED.equals(e.status) ? "⏭" : "❌"));
                    sb.append(i + 1).append(". ").append(icon).append(' ')
                            .append(TextUtils.isEmpty(e.chatTitle) ? String.valueOf(e.dialogId) : e.chatTitle);
                    if (!TextUtils.isEmpty(e.detail)) {
                        sb.append(" — ").append(e.detail);
                    }
                    sb.append('\n');
                }
                return sb.toString().trim();
            }

            case "interval": {
                camp.minDelaySec = cmd.intA;
                camp.maxDelaySec = cmd.intB;
                engine.addOrUpdateCampaign(camp);
                return "📨 Интервал между чатами: " + camp.minDelaySec + "–" + camp.maxDelaySec + " сек.";
            }

            case "batch": {
                camp.batchSize = cmd.intA;
                camp.batchPauseSec = cmd.intB;
                engine.addOrUpdateCampaign(camp);
                return "📨 Пачка: " + camp.batchSize + " чатов, пауза между пачками " + camp.batchPauseSec + " сек.";
            }

            case "filters": {
                String tok = cmd.rawArg.trim();
                if (!tok.isEmpty()) {
                    if (tok.contains("сброс") || tok.equals("reset")) {
                        camp.filterFlags = ColgramColemailerEngine.DEFAULT_FILTER_FLAGS;
                    } else if (tok.contains("мут") || tok.contains("mut")) {
                        camp.filterFlags ^= ColgramColemailerEngine.FILTER_SKIP_MUTED;
                    } else if (tok.contains("бот") || tok.contains("bot")) {
                        camp.filterFlags ^= ColgramColemailerEngine.FILTER_SKIP_BOTS;
                    } else if (tok.contains("архив") || tok.contains("arch")) {
                        camp.filterFlags ^= ColgramColemailerEngine.FILTER_SKIP_ARCHIVED;
                    } else if (tok.contains("канал") || tok.contains("chan") || tok.contains("read")) {
                        camp.filterFlags ^= ColgramColemailerEngine.FILTER_SKIP_READONLY_CHANNELS;
                    } else if (tok.equals("лс") || tok.contains("dm")) {
                        camp.filterFlags ^= ColgramColemailerEngine.FILTER_DMS_ONLY;
                        if ((camp.filterFlags & ColgramColemailerEngine.FILTER_DMS_ONLY) != 0) {
                            camp.filterFlags &= ~ColgramColemailerEngine.FILTER_GROUPS_ONLY;
                        }
                    } else if (tok.contains("груп") || tok.contains("group")) {
                        camp.filterFlags ^= ColgramColemailerEngine.FILTER_GROUPS_ONLY;
                        if ((camp.filterFlags & ColgramColemailerEngine.FILTER_GROUPS_ONLY) != 0) {
                            camp.filterFlags &= ~ColgramColemailerEngine.FILTER_DMS_ONLY;
                        }
                    } else {
                        return "📨 Неизвестный фильтр: " + tok + ". Доступны: мут, боты, архив, каналы, лс, группы, сброс.";
                    }
                    engine.addOrUpdateCampaign(camp);
                }
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                return "📨 Активные фильтры: " + ColgramColemailerEngine.formatFilterSummary(camp.filterFlags)
                        + "\nПолучателей после фильтрации: " + resolved.size();
            }

            case "dry_run": {
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                StringBuilder sb = new StringBuilder("📨 Пробный прогон (без отправки)\n");
                sb.append("Папки: ").append(camp.folderNames.isEmpty() ? "не выбраны" : String.join(", ", camp.folderNames)).append('\n');
                sb.append("Получателей: ").append(resolved.size()).append('\n');
                int limit = Math.min(resolved.size(), 15);
                for (int i = 0; i < limit; i++) {
                    ColgramColemailerEngine.DialogCandidate c = resolved.get(i);
                    sb.append(i + 1).append(". ").append(c.title).append(" (").append(c.isDm ? "ЛС" : "группа").append(")\n");
                }
                if (resolved.size() > limit) {
                    sb.append("… и ещё ").append(resolved.size() - limit).append(" чатов\n");
                }
                if (!TextUtils.isEmpty(camp.text)) {
                    String previewSample = resolved.isEmpty()
                            ? ColgramColemailerEngine.renderBroadcastTemplateWithEntities(
                                    camp.text, camp.getEntitiesSnapshot(), "Имя Получателя", null, "username", System.currentTimeMillis()).text
                            : renderPersonalizedTemplate(account, camp, resolved.get(0).dialogId, resolved.get(0).title, resolved.get(0).username).text;
                    sb.append("\nПример текста:\n").append(previewSample);
                    int entCount = camp.getEntitiesSnapshot().size();
                    if (entCount > 0) {
                        sb.append("\n(форматирование/премиум-эмодзи: ").append(entCount).append(')');
                    }
                } else {
                    sb.append("\nТекст ещё не задан (!текст <сообщение>).");
                }
                return sb.toString().trim();
            }

            case "start": {
                if (TextUtils.isEmpty(camp.text) && TextUtils.isEmpty(camp.mediaPath)) {
                    return "📨 Сначала задайте текст: !текст <сообщение>";
                }
                List<ColgramColemailerEngine.DialogCandidate> previewTargets = resolveCampaignCandidates(account, camp);
                if (previewTargets.isEmpty()) {
                    return "📨 Нет подходящих чатов. Выберите папки через !папка <имя> или добавьте чат через !добавить.";
                }
                ColgramConfig.setBroadcasterEnabled(true);
                int count = startFolderBroadcastRun(account, camp.name);
                if (count <= 0) {
                    return "📨 Нет подходящих чатов. Выберите папки через !папка <имя>.";
                }
                return "📨 Рассылка запущена! Получателей: " + count
                        + " • Задержка: " + camp.minDelaySec + "–" + camp.maxDelaySec + "с"
                        + " • Пачка: " + camp.batchSize + "/" + camp.batchPauseSec + "с.";
            }

            case "pause":
                return pauseActiveRun()
                        ? "📨 Рассылка поставлена на паузу. Возобновить: !продолжить"
                        : "📨 Сейчас нет активной рассылки на выполнении.";

            case "resume":
                return resumeActiveRun()
                        ? "📨 Рассылка возобновлена."
                        : "📨 Рассылка не находится на паузе.";

            case "stop":
                stopScheduler();
                camp.enabled = false;
                engine.addOrUpdateCampaign(camp);
                ColgramConfig.setBroadcasterEnabled(false);
                return "📨 Рассылка остановлена, автоповтор и рассыльщик отключены, очередь очищена.";

            case "reset": {
                String oldMedia = camp.mediaPath;
                stopActiveRun();
                engine.resetCampaignSettings(camp.name);
                deleteStagedMediaIfUnreferenced(ApplicationLoader.applicationContext, oldMedia, camp.name);
                return "📨 Настройки рассылки сброшены по умолчанию.";
            }

            case "status":
            default: {
                RunSnapshot snap = getRunSnapshot();
                List<ColgramColemailerEngine.DialogCandidate> resolved = resolveCampaignCandidates(account, camp);
                StringBuilder sb = new StringBuilder("📨 Статус рассыльщика Colgram\n");
                sb.append("Состояние: ").append(snap.running ? (snap.paused ? "На паузе" : "Идёт рассылка")
                        : (ColgramConfig.isBroadcasterEnabled() ? "Готов (Вкл)" : "Ожидание (Выкл)")).append('\n');
                if (snap.running) {
                    sb.append("Прогресс: ").append(snap.processed).append('/').append(snap.total)
                            .append(" (отправлено: ").append(snap.sent)
                            .append(", ошибок: ").append(snap.failed)
                            .append(", пропущено: ").append(snap.skipped).append(")\n");
                }
                sb.append("Папки: ").append(camp.folderNames.isEmpty() ? "не выбраны" : String.join(", ", camp.folderNames)).append('\n');
                sb.append("Получателей: ").append(resolved.size())
                        .append(" (+вкл: ").append(camp.includeChatIds.size())
                        .append(", -искл: ").append(camp.excludeChatIds.size()).append(")\n");
                sb.append("Фильтры: ").append(ColgramColemailerEngine.formatFilterSummary(camp.filterFlags)).append('\n');
                sb.append("Интервал: ").append(camp.minDelaySec).append('–').append(camp.maxDelaySec)
                        .append("с • Пачка: ").append(camp.batchSize).append(" / пауза ").append(camp.batchPauseSec).append("с\n");
                if (camp.repeatIntervalMin > 0) {
                    sb.append("Автоповтор: каждые ").append(camp.repeatIntervalMin).append(" мин\n");
                }
                if (camp.autoDeleteSec > 0) {
                    sb.append("Автоудаление: через ").append(camp.autoDeleteSec).append(" сек\n");
                }
                if (!TextUtils.isEmpty(camp.mediaPath)) {
                    sb.append("Медиа: ").append(new File(camp.mediaPath).getName()).append('\n');
                }
                sb.append("Текст: ").append(TextUtils.isEmpty(camp.text) ? "(не задан)"
                        : (camp.text.length() > 80 ? camp.text.substring(0, 80) + "…" : camp.text));
                return sb.toString();
            }
        }
    }

    private static void postSavedCommandReply(int account, long selfId, String replyText) {
        if (TextUtils.isEmpty(replyText) || selfId <= 0L) return;
        final String safeReply = replyText.startsWith("📨") ? replyText : ("📨 " + replyText);
        AndroidUtilities.runOnUIThread(() -> {
            inBangCommandReply.set(Boolean.TRUE);
            try {
                SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(
                        safeReply, selfId, null, null, null, false, null, null, null, true, 0, 0, null, false);
                SendMessagesHelper.getInstance(account).sendMessage(params);
            } catch (Throwable t) {
                FileLog.e(t);
                showAlert("Рассыльщик Colgram", safeReply);
            } finally {
                inBangCommandReply.set(Boolean.FALSE);
            }
        });
    }

    /** Hooked from SendMessagesHelper on outgoing message dispatch/reply so group replies unblock legitimate interlocutors for 24h. */
    public static void onOutgoingMessageSent(int account, TLRPC.Message msg) {
        if (msg == null) return;
        try {
            long dialogId = MessageObject.getDialogId(msg);
            if (dialogId != 0L && msg.id > 0) {
                PendingAutoDelete autoDel = pendingAutoDeleteSecByDialog.remove(accountKey(account, dialogId));
                if (autoDel != null && autoDel.delaySec > 0) {
                    final int mid = msg.id;
                    final long did = dialogId;
                    mentionClearExecutor.schedule(() -> AndroidUtilities.runOnUIThread(() -> {
                        try {
                            MessagesController mc = MessagesController.getInstance(account);
                            if (mc != null) {
                                ArrayList<Integer> ids = new ArrayList<>(1);
                                ids.add(mid);
                                mc.deleteMessages(ids, null, null, did, 0, true, 0);
                            }
                        } catch (Throwable ignored) {}
                    }), autoDel.delaySec, TimeUnit.SECONDS);
                }
            }
            if (dialogId > 0L) {
                ColgramHookHandler.recordOutgoingUserInteraction(dialogId);
            }
            if (msg.replyMessage != null && msg.replyMessage.from_id != null) {
                long uid = MessageObject.getPeerId(msg.replyMessage.from_id);
                if (uid > 0L) ColgramHookHandler.recordOutgoingUserInteraction(uid);
            }
            if (msg.entities != null) {
                for (int i = 0, n = msg.entities.size(); i < n; i++) {
                    TLRPC.MessageEntity ent = msg.entities.get(i);
                    if (ent instanceof TLRPC.TL_messageEntityMentionName) {
                        long uid = ((TLRPC.TL_messageEntityMentionName) ent).user_id;
                        if (uid > 0L) ColgramHookHandler.recordOutgoingUserInteraction(uid);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static boolean handleChatCommand(long dialogId, int replyToMsgId, String rawText, long replySenderId) {
        return handleChatCommand(UserConfig.selectedAccount, dialogId, replyToMsgId, rawText, replySenderId);
    }

    public static boolean handleChatCommand(int account, long dialogId, int replyToMsgId, String rawText, long replySenderId) {
        if (TextUtils.isEmpty(rawText)) return false;
        String trimmed = rawText.trim();
        if (!trimmed.startsWith(".")) return false;
        int safeAcc = (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) ? account : UserConfig.selectedAccount;
        int nl = trimmed.indexOf('\n');
        String firstLine = nl >= 0 ? trimmed.substring(0, nl).trim() : trimmed;
        String restBody = nl >= 0 ? trimmed.substring(nl + 1).trim() : "";
        String[] parts = firstLine.split("\\s+");
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        account = safeAcc;
        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        MessageObject replyObj = null;
        synchronized (pendingReplyByDialog) {
            WeakReference<MessageObject> ref = pendingReplyByDialog.remove(accountKey(account, dialogId));
            if (ref != null) replyObj = ref.get();
        }

        switch (cmd) {
            case ".инструкция":
            case ".инструкц":
                sendInstructionToSavedMessages(account);
                showToast("Инструкция ColeMailer", "Отправлена в «Избранное» (!инструкция)");
                return true;

            case ".очиститьпинги":
            case ".clearpings":
                startClearUnreadSpamPings(account, dialogId);
                return true;

            case ".пингдиаг":
            case ".pingdiag": {
                String argText = firstLine.length() > cmd.length() ? firstLine.substring(cmd.length()).trim() : "";
                if (!restBody.isEmpty()) {
                    argText = argText.isEmpty() ? restBody : argText + "\n" + restBody;
                }
                showPingDiagnostic(account, dialogId, replyObj, argText);
                return true;
            }

            case ".тишина":
            case ".quiet": {
                boolean turnOff = parts.length > 1 && ("выкл".equalsIgnoreCase(parts[1])
                        || "off".equalsIgnoreCase(parts[1])
                        || "стоп".equalsIgnoreCase(parts[1]));
                if (turnOff) {
                    restoreQuietMode(account, dialogId);
                } else {
                    applyQuietMode(account, dialogId);
                }
                return true;
            }

            case ".dmmute":
            case ".мутлс": {
                long selfId = UserConfig.getInstance(account).getClientUserId();
                if (DialogObject.isEncryptedDialog(dialogId)
                        || !ColgramColemailerEngine.isEligibleDmAutoDeleteDialog(dialogId, selfId)) {
                    showToast("Мут ЛС недоступен здесь", "Доступно только в обычном личном чате 1-на-1");
                    return true;
                }
                boolean nextState;
                if (parts.length > 1 && ("выкл".equalsIgnoreCase(parts[1]) || "off".equalsIgnoreCase(parts[1]) || "0".equals(parts[1]))) {
                    engine.setDmAutoDeleteMuted(account, dialogId, selfId, false);
                    nextState = false;
                } else if (parts.length > 1 && ("вкл".equalsIgnoreCase(parts[1]) || "on".equalsIgnoreCase(parts[1]) || "1".equals(parts[1]))) {
                    engine.setDmAutoDeleteMuted(account, dialogId, selfId, true);
                    nextState = true;
                } else {
                    nextState = engine.toggleDmAutoDeleteMuted(account, dialogId, selfId);
                }
                if (nextState) {
                    NotificationsController nc = NotificationsController.getInstance(account);
                    if (nc != null) nc.removeNotificationsForDialog(dialogId);
                    showToast("Мут ЛС включён", "Все входящие сообщения этого собеседника удаляются мгновенно");
                } else {
                    showToast("Мут ЛС выключен", "Входящие сообщения снова приходят обычно");
                }
                return true;
            }

            case ".dmunmute":
            case ".размутлс": {
                long selfId = UserConfig.getInstance(account).getClientUserId();
                engine.setDmAutoDeleteMuted(account, dialogId, selfId, false);
                showToast("Мут ЛС выключен", "Автоудаление входящих отключено");
                return true;
            }

            case ".мутить":
            case ".мут":
            case ".mute": {
                boolean wholeChat = false;
                boolean explicitMode = false;
                String mode = ColgramConfig.getDefaultMuteMode();
                for (int i = 1; i < parts.length; i++) {
                    String tok = parts[i].toLowerCase(Locale.ROOT);
                    if (tok.equals("чат") || tok.equals("chat")) wholeChat = true;
                    else {
                        mode = ColgramColemailerEngine.normalizeMuteMode(tok);
                        explicitMode = true;
                    }
                }
                long selfId = UserConfig.getInstance(account).getClientUserId();
                // Inside a 1-on-1 DM, `.mute` (or `.mute delete`) toggles/enables instant DM Auto-Delete Mute cleanly.
                if (dialogId > 0L && replySenderId == 0L && !wholeChat
                        && !DialogObject.isEncryptedDialog(dialogId)
                        && ColgramColemailerEngine.isEligibleDmAutoDeleteDialog(dialogId, selfId)
                        && (!explicitMode || ColgramColemailerEngine.MUTE_DELETE.equals(mode))) {
                    boolean nextState = explicitMode
                            ? engine.setDmAutoDeleteMuted(account, dialogId, selfId, true)
                            : engine.toggleDmAutoDeleteMuted(account, dialogId, selfId);
                    if (nextState) {
                        NotificationsController nc = NotificationsController.getInstance(account);
                        if (nc != null) nc.removeNotificationsForDialog(dialogId);
                        showToast("Мут ЛС включён", "Все входящие сообщения удаляются мгновенно");
                    } else {
                        showToast("Мут ЛС выключен", "Автоудаление входящих отключено");
                    }
                    return true;
                }
                long target = replySenderId != 0 ? replySenderId : (dialogId > 0 ? dialogId : 0L);
                if (wholeChat && target == 0) {
                    engine.setMuteRule(0L, dialogId, true, mode);
                    showToast("Режим чата: " + mode, "Для всего чата включено правило автодействия");
                    return true;
                }
                if (target == 0) {
                    showToast("Ответьте на сообщение", "`.мутить [тихо|удалить|варн|бан] [чат]` работает в личке или ответом");
                    return true;
                }
                long scope = wholeChat ? dialogId : 0L;
                engine.setMuteRule(target, scope, false, mode);
                if (scope == 0L) {
                    ColgramHookHandler.setNotificationsBlocked(account, target, true);
                }
                showToast("Правило мута добавлено", "ID " + target + " -> " + mode + (scope == 0 ? " (глобально)" : " (в чате)"));
                return true;
            }

            case ".размутить":
            case ".размут":
            case ".unmute": {
                long selfId = UserConfig.getInstance(account).getClientUserId();
                boolean wasDmMuted = dialogId > 0L && engine.isDmAutoDeleteMuted(account, dialogId);
                if (wasDmMuted) {
                    engine.setDmAutoDeleteMuted(account, dialogId, selfId, false);
                }
                long target = replySenderId != 0 ? replySenderId : (dialogId > 0 ? dialogId : 0L);
                boolean wholeChat = parts.length > 1 && ("чат".equalsIgnoreCase(parts[1]) || "chat".equalsIgnoreCase(parts[1]));
                if (wholeChat) {
                    engine.removeMuteRule(0L, dialogId, true);
                    showToast("Чат размучен", "Групповое правило удалено");
                    return true;
                }
                if (target == 0) {
                    showToast("Укажите пользователя ответом", "Ответьте на сообщение или откройте личный чат");
                    return true;
                }
                engine.removeMuteRule(target, dialogId, false);
                engine.removeMuteRule(target, 0L, false);
                ColgramHookHandler.setNotificationsBlocked(account, target, false);
                showToast(wasDmMuted ? "Мут ЛС выключен" : "Пользователь размучен",
                        wasDmMuted ? "Входящие сообщения снова отображаются" : ("ID " + target + " снова активен"));
                return true;
            }

            case ".мутлист":
            case ".mutelist": {
                List<ColgramColemailerEngine.MuteRule> rules = engine.listMuteRules();
                Set<Long> dmMuted = engine.getDmAutoDeleteMutedDialogs(account);
                List<Long> wl = engine.listWhitelist();
                StringBuilder sb = new StringBuilder();
                sb.append("Мут ЛС (автоудаление): ").append(dmMuted.size()).append("\n");
                for (Long did : dmMuted) {
                    sb.append("• ЛС ID ").append(did).append("\n");
                }
                sb.append("\nПравила мута: ").append(rules.size()).append("\n");
                for (ColgramColemailerEngine.MuteRule r : rules) {
                    sb.append("• ");
                    if (r.wholeChat) sb.append("Чат ").append(r.scopeChatId);
                    else sb.append("Юзер ").append(r.senderId).append(r.scopeChatId == 0 ? " (везде)" : " (чат " + r.scopeChatId + ")");
                    sb.append(" -> ").append(r.mode).append("\n");
                }
                sb.append("\nБелый список (").append(wl.size()).append("): ").append(wl);
                showAlert("Список мута и исключений", sb.toString());
                return true;
            }

            case ".вайтлист":
            case ".белый":
            case ".wl": {
                long target = replySenderId != 0 ? replySenderId : (dialogId > 0 ? dialogId : 0L);
                if (target == 0) {
                    showToast("Ответьте на сообщение", "`.вайтлист` добавляет/удаляет автора в белый список");
                    return true;
                }
                if (engine.isWhitelisted(target)) {
                    engine.removeWhitelist(target);
                    showToast("Удалён из белого списка", "ID " + target);
                } else {
                    engine.addWhitelist(target);
                    engine.removeMuteRule(target, 0L, false);
                    engine.removeMuteRule(target, dialogId, false);
                    ColgramHookHandler.setNotificationsBlocked(account, target, false);
                    showToast("Добавлен в белый список", "ID " + target + " защищён от антиспама");
                }
                return true;
            }

            case ".кнопки":
            case ".buttons": {
                String tail = trimmed.length() > cmd.length() ? trimmed.substring(cmd.length()).trim() : "";
                if ("очистить".equalsIgnoreCase(tail) || "clear".equalsIgnoreCase(tail)) {
                    draftButtons = Collections.emptyList();
                    showToast("Черновик кнопок очищен", "Новые рассылки создаются без кнопок");
                    return true;
                }
                if ("тест".equalsIgnoreCase(tail) || "test".equalsIgnoreCase(tail)) {
                    if (draftButtons.isEmpty()) {
                        showToast("Нет кнопок в черновике", "Задайте через `.кнопки [Текст](https://...)`");
                    } else {
                        showAlert("Предпросмотр кнопок (Bot API JSON)",
                                ColgramColemailerEngine.formatButtonsPreview(draftButtons)
                                        + "\n\n" + ColgramColemailerEngine.toBotApiReplyMarkupJson(draftButtons));
                    }
                    return true;
                }
                try {
                    List<List<ColgramColemailerEngine.ButtonSpec>> rows = ColgramColemailerEngine.parseButtonLayout(tail);
                    if (rows.isEmpty()) {
                        showToast("Формат `.кнопки`", "[Сайт](https://example.com) || [Купить](cb:buy)");
                        return true;
                    }
                    draftButtons = rows;
                    showAlert("Кнопки сохранены в черновик", ColgramColemailerEngine.formatButtonsPreview(rows));
                } catch (IllegalArgumentException e) {
                    showToast("Ошибка разбора кнопок", e.getMessage());
                }
                return true;
            }

            case ".превью":
            case ".preview": {
                String body = trimmed.length() > cmd.length() ? trimmed.substring(cmd.length()).trim() : "";
                if (body.isEmpty() && replyObj != null && replyObj.messageOwner != null) {
                    body = replyObj.messageOwner.message;
                }
                ColgramColemailerEngine.ParsedPost parsed = ColgramColemailerEngine.extractButtonsFromPost(body);
                List<List<ColgramColemailerEngine.ButtonSpec>> btns = !parsed.buttons.isEmpty() ? parsed.buttons : draftButtons;
                showAlert("Предпросмотр поста",
                        parsed.body + "\n\n--- Кнопки ---\n" + ColgramColemailerEngine.formatButtonsPreview(btns));
                return true;
            }

            case ".рассыл":
            case ".broadcast": {
                String tail = trimmed.length() > cmd.length() ? trimmed.substring(cmd.length()).trim() : "";
                String[] pipeSplit = tail.split("\\|", 2);
                String header = pipeSplit[0].trim();
                String body = pipeSplit.length > 1 ? pipeSplit[1].trim() : restBody;
                if (body.isEmpty() && replyObj != null && replyObj.messageOwner != null) {
                    body = replyObj.messageOwner.message;
                }
                String[] hTokens = header.split("\\s+");
                if (hTokens.length == 0 || hTokens[0].isEmpty() || body.isEmpty()) {
                    showToast("Формат рассылки", ".рассыл Имя 15м | Текст поста (или в UI Colgram Антиспам)");
                    return true;
                }
                String campName = hTokens[0];
                String schedRaw = header.length() > campName.length() ? header.substring(campName.length()).trim() : "10м";
                ColgramColemailerEngine.ScheduleSpec spec = ColgramColemailerEngine.parseSchedule(schedRaw);
                ColgramColemailerEngine.ParsedPost parsed = ColgramColemailerEngine.extractButtonsFromPost(body);
                ColgramColemailerEngine.BroadcastCampaign existing = engine.getCampaign(campName);
                ColgramColemailerEngine.BroadcastCampaign c = new ColgramColemailerEngine.BroadcastCampaign(
                        campName, parsed.body, spec.mode, spec.intervalSec, spec.counterThreshold,
                        existing != null ? existing.folderName : "");
                c.ownerAccount = account;
                if (existing != null) {
                    c.targetChats.addAll(existing.targetChats);
                    c.chatLastSentAt.putAll(existing.chatLastSentAt);
                    c.chatCounters.putAll(existing.chatCounters);
                    c.chatCounterUpdatedAt.putAll(existing.chatCounterUpdatedAt);
                    c.disablePreview = existing.disablePreview;
                }
                if (c.targetChats.isEmpty() && TextUtils.isEmpty(c.folderName)
                        && !isBlockedTargetDialog(account, dialogId)) {
                    c.targetChats.add(dialogId);
                }
                c.buttons.addAll(!parsed.buttons.isEmpty() ? parsed.buttons : draftButtons);
                engine.addOrUpdateCampaign(c);
                engine.armMissingBaselines(account, System.currentTimeMillis() / 1000L);
                ColgramConfig.setBroadcasterEnabled(true);
                rescheduleScheduler();
                notifyBroadcastStateChanged();
                showToast("Кампания сохранена: " + campName,
                        "Режим " + modeTitle(spec.mode) + ", чатов: " + c.targetChats.size());
                return true;
            }

            case ".стоп":
            case ".stop": {
                if (parts.length > 1) {
                    boolean ok = engine.setCampaignEnabled(parts[1], false);
                    rescheduleScheduler();
                    notifyBroadcastStateChanged();
                    showToast(ok ? "Кампания на паузе (сохранена)" : "Кампания не найдена", parts[1]);
                } else {
                    List<String> paused = pauseAllActiveCampaigns(account);
                    if (paused.isEmpty()) {
                        ColgramConfig.setBroadcasterEnabled(false);
                        stopScheduler();
                    }
                    showToast("Рассылки на паузе (сохранены)", "Включить: `.продолжить` или в меню чата ⋮");
                }
                return true;
            }

            case ".продолжить":
            case ".resume": {
                if (parts.length > 1) {
                    boolean ok = engine.setCampaignEnabled(parts[1], true);
                    ColgramConfig.setBroadcasterEnabled(true);
                    engine.armMissingBaselines(account, System.currentTimeMillis() / 1000L);
                    rescheduleScheduler();
                    notifyBroadcastStateChanged();
                    showToast(ok ? "Кампания возобновлена" : "Кампания не найдена", parts[1]);
                } else {
                    List<String> resumed = resumePausedCampaignsForDialog(account, dialogId);
                    if (resumed.isEmpty()) {
                        ColgramConfig.setBroadcasterEnabled(true);
                        engine.armMissingBaselines(account, System.currentTimeMillis() / 1000L);
                        rescheduleScheduler();
                        notifyBroadcastStateChanged();
                    }
                    showToast("Авторассылка активна", "Событийный планировщик (0% нагрузки в простое)");
                }
                return true;
            }

            case ".синк":
            case ".sync": {
                syncFoldersIntoEngine(account);
                showToast("Папки синхронизированы", "Списки чатов в кампаниях обновлены из Telegram");
                return true;
            }

            default:
                return false;
        }
    }

    /**
     * Zero-latency notification suppression gate called from NotificationsController BEFORE sound/vibration/banner.
     * Returns true to silently suppress notifications for:
     *   1. 1-on-1 DM Instant Auto-Delete Mute dialogs
     *   2. Explicitly muted users / chats (respecting whitelist)
     *   3. Ads, promos (`erid:`, `#реклама`, promo links, suspicious URL buttons / ad channel forwards) and spam pings
     *      from non-contacts — with 0% false positives on contacts, Saved Messages, Secret Chats, and normal conversations.
     */
    private static final ThreadLocal<java.util.Map<Long, TLRPC.Chat>> pendingChatsContext = new ThreadLocal<>();
    private static final ThreadLocal<java.util.Map<Long, TLRPC.User>> pendingUsersContext = new ThreadLocal<>();

    private static TLRPC.User resolveUserWithFallback(int account, long userId) {
        if (userId <= 0L) return null;
        java.util.Map<Long, TLRPC.User> localUsers = pendingUsersContext.get();
        TLRPC.User u = localUsers != null ? localUsers.get(userId) : null;
        if (u != null) return u;
        MessagesController mc = MessagesController.getInstance(account);
        return mc != null ? mc.getUser(userId) : null;
    }

    private static TLRPC.Chat resolveChatWithFallback(int account, long chatId) {
        if (chatId <= 0L) return null;
        java.util.Map<Long, TLRPC.Chat> localChats = pendingChatsContext.get();
        TLRPC.Chat chat = localChats != null ? localChats.get(chatId) : null;
        if (chat != null && !chat.min && chat.access_hash != 0L) {
            return chat;
        }
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat mcChat = mc != null ? mc.getChat(chatId) : null;
        if (mcChat != null) {
            chat = mcChat;
            if (!chat.min && chat.access_hash != 0L) {
                return chat;
            }
        }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            try {
                MessagesStorage ms = MessagesStorage.getInstance(account);
                if (ms != null) {
                    DispatchQueue2 storageQueue = ms.getStorageQueue();
                    TLRPC.Chat dbChat = storageQueue == null ? null
                            : (Thread.currentThread() == storageQueue ? ms.getChat(chatId) : ms.getChatSync(chatId));
                    if (dbChat != null && (chat == null || (!dbChat.min && dbChat.access_hash != 0L) || chat.participants_count <= 0)) {
                        chat = dbChat;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return chat;
    }

    private static int getGroupParticipantsCount(int account, long dialogId) {
        if (dialogId >= 0L) return 0;
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = resolveChatWithFallback(account, -dialogId);
        int raw = 0;
        if (chat != null && chat.participants_count > 0) {
            raw = chat.participants_count;
        } else if (mc != null) {
            TLRPC.ChatFull full = mc.getChatFull(-dialogId);
            if (full != null && full.participants_count > 0) {
                raw = full.participants_count;
            }
        }
        boolean isMegagroup = chat != null && chat.megagroup && !ChatObject.isChannelAndNotMegaGroup(chat);
        return ColgramShieldConfig.resolveEffectiveGroupParticipants(raw, isMegagroup);
    }

    /**
     * Synchronous pre-filter called from MessagesController BEFORE enqueueing
     * NotificationsController.processNewMessages so Silent Anti-Ping strips `msg.mentioned`
     * and caches `recentSuppressVerdicts` ahead of any notification evaluation (CG27).
     */
    public static void preFilterIncomingMessages(int account, List<TLRPC.Message> messages) {
        if (messages == null || messages.isEmpty()) return;
        for (int i = 0, n = messages.size(); i < n; i++) {
            TLRPC.Message m = messages.get(i);
            if (m != null) {
                interceptIncomingSpamPing(account, m);
            }
        }
    }

    /**
     * Race-free variant used by MessagesController.processUpdateArray where chatsDict is populated
     * synchronously before async UI putChats() runs, ensuring getGroupParticipantsCount() never sees null.
     */
    public static void preFilterIncomingMessagesWithChats(int account, List<TLRPC.Message> messages,
                                                          java.util.Map<Long, TLRPC.Chat> chatsDict) {
        preFilterIncomingMessagesWithChatsAndUsers(account, messages, chatsDict, null);
    }

    /**
     * Race-free variant passing both chatsDict and usersDict before async UI putChats/putUsers run.
     */
    public static void preFilterIncomingMessagesWithChatsAndUsers(int account, List<TLRPC.Message> messages,
                                                                  java.util.Map<Long, TLRPC.Chat> chatsDict,
                                                                  java.util.Map<Long, TLRPC.User> usersDict) {
        if (messages == null || messages.isEmpty()) return;
        java.util.Map<Long, TLRPC.Chat> prevChats = pendingChatsContext.get();
        java.util.Map<Long, TLRPC.User> prevUsers = pendingUsersContext.get();
        if (chatsDict != null && !chatsDict.isEmpty()) {
            pendingChatsContext.set(chatsDict);
        }
        if (usersDict != null && !usersDict.isEmpty()) {
            pendingUsersContext.set(usersDict);
        }
        try {
            for (int i = 0, n = messages.size(); i < n; i++) {
                TLRPC.Message m = messages.get(i);
                if (m != null) {
                    interceptIncomingSpamPing(account, m);
                }
            }
        } finally {
            if (prevChats != null) pendingChatsContext.set(prevChats);
            else pendingChatsContext.remove();
            if (prevUsers != null) pendingUsersContext.set(prevUsers);
            else pendingUsersContext.remove();
        }
    }

    private static String extractWebPageMetadata(TLRPC.Message msg) {
        if (msg == null || !(msg.media instanceof TLRPC.TL_messageMediaWebPage)) {
            return "";
        }
        TLRPC.WebPage wp = msg.media.webpage;
        if (wp == null || wp instanceof TLRPC.TL_webPageEmpty) {
            return "";
        }
        StringBuilder sb = null;
        String[] parts = {wp.site_name, wp.title, wp.description, wp.url, wp.display_url, wp.author};
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (sb == null) {
                sb = new StringBuilder(128);
            } else {
                sb.append('\n');
            }
            if (part.length() > 256) {
                sb.append(part, 0, 256);
            } else {
                sb.append(part);
            }
        }
        return sb == null ? "" : sb.toString();
    }

    private static String extractRichMessageMetadata(int account, TLRPC.Message msg, long senderId) {
        if (msg == null) return "";
        StringBuilder sb = null;
        String wpMeta = extractWebPageMetadata(msg);
        if (!wpMeta.isEmpty()) {
            sb = new StringBuilder(Math.min(1024, wpMeta.length() + 128));
            sb.append(wpMeta);
        }
        if (msg.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            TLRPC.TL_replyInlineMarkup markup = (TLRPC.TL_replyInlineMarkup) msg.reply_markup;
            if (markup.rows != null) {
                for (TL_keyboard.KeyboardInlineButtonRow row : markup.rows) {
                    if (row == null || row.buttons == null) continue;
                    for (TL_keyboard.KeyboardInlineButton btn : row.buttons) {
                        if (btn == null) continue;
                        if (!TextUtils.isEmpty(btn.text)) {
                            sb = appendMetaPart(sb, btn.text);
                        }
                        if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                            sb = appendMetaPart(sb, ((TL_keyboard.TL_inlineButtonTypeUrl) btn.type).url);
                        } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeWebView) {
                            sb = appendMetaPart(sb, ((TL_keyboard.TL_inlineButtonTypeWebView) btn.type).url);
                        } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeUrlAuth) {
                            sb = appendMetaPart(sb, ((TL_keyboard.TL_inlineButtonTypeUrlAuth) btn.type).url);
                        } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeSwitchInline) {
                            sb = appendMetaPart(sb, ((TL_keyboard.TL_inlineButtonTypeSwitchInline) btn.type).query);
                        } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeCopy) {
                            sb = appendMetaPart(sb, ((TL_keyboard.TL_inlineButtonTypeCopy) btn.type).copy_text);
                        }
                    }
                }
            }
        }
        if (senderId > 0L) {
            TLRPC.User sender = resolveUserWithFallback(account, senderId);
            if (sender != null) {
                String full = ((sender.first_name != null ? sender.first_name : "")
                        + " " + (sender.last_name != null ? sender.last_name : "")).trim();
                if (!full.isEmpty()) sb = appendMetaPart(sb, full);
            }
        }
        if (msg.fwd_from != null && !TextUtils.isEmpty(msg.fwd_from.from_name)) {
            sb = appendMetaPart(sb, msg.fwd_from.from_name);
        }
        if (msg.reply_to != null && !TextUtils.isEmpty(msg.reply_to.quote_text)) {
            sb = appendMetaPart(sb, msg.reply_to.quote_text);
        }
        if (msg.media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.Poll poll = ((TLRPC.TL_messageMediaPoll) msg.media).poll;
            if (poll != null && poll.question != null && !TextUtils.isEmpty(poll.question.text)) {
                sb = appendMetaPart(sb, poll.question.text);
            }
        }
        if (msg.media instanceof TLRPC.TL_messageMediaDocument) {
            TLRPC.Document doc = MessageObject.getDocument(msg);
            if (doc != null) {
                String docName = FileLoader.getDocumentFileName(doc);
                if (!TextUtils.isEmpty(docName)) sb = appendMetaPart(sb, docName);
            }
        }
        return sb == null ? "" : sb.toString();
    }

    private static StringBuilder appendMetaPart(StringBuilder sb, String part) {
        if (part == null || part.isEmpty()) return sb;
        if (sb == null) sb = new StringBuilder(128);
        else if (sb.length() < 1536) sb.append('\n');
        else return sb;
        int remain = 1536 - sb.length();
        if (remain <= 0) return sb;
        if (part.length() > Math.min(256, remain)) {
            sb.append(part, 0, Math.min(256, remain));
        } else {
            sb.append(part);
        }
        return sb;
    }

    private static int computeExtraContextScore(int account, long dialogId, TLRPC.Message msg, long senderId,
                                                boolean isPing, ColgramSpamGuard.MentionAnalysis ma) {
        int extra = ma != null ? ma.additiveScore : 0;
        if (msg == null) return extra;
        if (msg.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            TLRPC.TL_replyInlineMarkup markup = (TLRPC.TL_replyInlineMarkup) msg.reply_markup;
            int btnBonus = 0;
            if (markup.rows != null) {
                for (TL_keyboard.KeyboardInlineButtonRow row : markup.rows) {
                    if (row == null || row.buttons == null) continue;
                    for (TL_keyboard.KeyboardInlineButton btn : row.buttons) {
                        if (btn == null || btn.type == null) continue;
                        if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeUserProfile) btnBonus = Math.max(btnBonus, 30);
                        else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeCopy) btnBonus = Math.max(btnBonus, 25);
                        else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeWebView
                                || btn.type instanceof TL_keyboard.TL_inlineButtonTypeUrlAuth) btnBonus = Math.max(btnBonus, 35);
                    }
                }
            }
            extra += btnBonus;
        }
        if (msg.from_id instanceof TLRPC.TL_peerChannel && dialogId < 0L && msg.from_id.channel_id != -dialogId) {
            if (isPing || hasInlineUrlButtons(msg) || hasAnyUrlEntity(msg)) extra += 20;
        }
        if (msg.entities != null) {
            for (int i = 0, n = msg.entities.size(); i < n; i++) {
                TLRPC.MessageEntity e = msg.entities.get(i);
                if (e instanceof TLRPC.TL_messageEntityBlockquote && e.collapsed) {
                    if (isPing || hasInlineUrlButtons(msg) || hasAnyUrlEntity(msg)) extra += 15;
                    break;
                }
            }
        }
        if (msg.media instanceof TLRPC.TL_messageMediaGiveaway) {
            extra += 35;
        }
        if (msg.reply_to != null && msg.reply_to.quote_entities != null && !msg.reply_to.quote_entities.isEmpty()) {
            List<ColgramSpamGuard.MentionTarget> qt = extractMentionTargetsFromList(msg.reply_to.quote_entities);
            if (ColgramSpamGuard.hasHiddenOrMassMentionEntity(msg.reply_to.quote_text, qt)) {
                extra += 45;
            }
        }
        return extra;
    }

    private static ColgramSpamGuard.SpamReport evaluateMessage(int account, long dialogId, TLRPC.Message msg,
                                                               long senderId, String pingKind, boolean isPing,
                                                               ColgramSpamGuard.MentionAnalysis ma,
                                                               boolean allowLeads, Collection<String> ownUsernames) {
        String text = msg.message == null ? "" : msg.message;
        boolean hidden = ma != null && ma.isHardMassOrHidden;
        int extraScore = computeExtraContextScore(account, dialogId, msg, senderId, isPing, ma);
        long selfId = UserConfig.getInstance(account).getClientUserId();
        int replyState = resolveReplyToSelfState(account, dialogId, msg, selfId);
        int distinctMentions = ma != null ? ma.distinctUserMentions : 0;
        int totalMentions = ma != null ? ma.totalMentions : 0;
        ColgramSpamGuard.SpamReport report = ColgramSpamGuard.diagnose(
                text, extractRichMessageMetadata(account, msg, senderId), pingKind, isPing,
                msg.via_bot_id != 0, isVisualMedia(msg), hidden, allowLeads, ownUsernames,
                hasInlineUrlButtons(msg), isForwardedFromChannel(msg),
                countCustomEmojiEntities(msg), hasAnyUrlEntity(msg),
                isDeletedSender(account, senderId), extractEntityBackedHandles(msg),
                extraScore, senderId, dialogId,
                isBotSender(account, senderId), distinctMentions, totalMentions, replyState);
        if (report != null && (report.isHardSpam || report.isExplicitAd || (report.isSpam && report.score >= 65))
                && !report.isLead && senderId != 0L) {
            ColgramSpamGuard.recordSenderSpamHit(senderId, dialogId);
            long fp = ColgramSpamGuard.computeTemplateFingerprint(report.normalizedText);
            if (fp != 0L) ColgramSpamGuard.recordAndScoreTemplate(fp, senderId, dialogId, true);
        }
        return report;
    }

    private static boolean isBotSender(int account, long senderId) {
        if (senderId <= 0L) return false;
        try {
            TLRPC.User u = resolveUserWithFallback(account, senderId);
            return u != null && u.bot;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isDialogMuted(int account, long dialogId) {
        if (dialogId >= 0L) return false;
        try {
            MessagesController mc = MessagesController.getInstance(account);
            if (mc != null && mc.isDialogMuted(dialogId, 0)) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            SharedPreferences prefs = MessagesController.getNotificationsSettings(account);
            String key = NotificationsController.getSharedPrefKey(dialogId, 0);
            int notify2 = prefs.getInt("notify2_" + key, -1);
            if (notify2 == 2) return true;
            if (notify2 == 3) {
                int until = prefs.getInt("notifyuntil_" + key, 0);
                return until > (int) (System.currentTimeMillis() / 1000L);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean isDeletedSender(int account, long senderId) {
        if (senderId <= 0L) return false;
        try {
            TLRPC.User u = resolveUserWithFallback(account, senderId);
            return u != null && u.deleted;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static List<String> extractEntityBackedHandles(TLRPC.Message msg) {
        if (msg == null || msg.entities == null || msg.entities.isEmpty() || TextUtils.isEmpty(msg.message)) {
            return Collections.emptyList();
        }
        List<String> out = null;
        String text = msg.message;
        for (int i = 0, n = msg.entities.size(); i < n; i++) {
            TLRPC.MessageEntity ent = msg.entities.get(i);
            if (ent == null || ent.length < 3) continue;
            boolean isMentionLike = ent instanceof TLRPC.TL_messageEntityMentionName
                    || ent instanceof TLRPC.TL_inputMessageEntityMentionName
                    || ent instanceof TLRPC.TL_messageEntityMention
                    || (ent instanceof TLRPC.TL_messageEntityTextUrl
                        && ColgramSpamGuard.isUserMentionUrl(((TLRPC.TL_messageEntityTextUrl) ent).url));
            if (!isMentionLike) continue;
            String slice = ColgramSpamGuard.utf16Slice(text, ent.offset, ent.length).trim();
            if (slice.startsWith("@") && slice.length() >= 4) {
                if (out == null) out = new ArrayList<>(4);
                out.add(slice);
            }
        }
        return out == null ? Collections.emptyList() : out;
    }

    public static void preFilterIncomingMessageObjects(int account, List<MessageObject> messageObjects) {
        if (messageObjects == null || messageObjects.isEmpty()) return;
        for (int i = 0, n = messageObjects.size(); i < n; i++) {
            MessageObject mo = messageObjects.get(i);
            if (mo != null && mo.messageOwner != null) {
                interceptIncomingSpamPing(account, mo.messageOwner);
            }
        }
    }

    private static int countCustomEmojiEntities(TLRPC.Message msg) {
        if (msg == null || msg.entities == null) return 0;
        int count = 0;
        for (int i = 0, n = msg.entities.size(); i < n; i++) {
            if (msg.entities.get(i) instanceof TLRPC.TL_messageEntityCustomEmoji) count++;
        }
        return count;
    }

    private static boolean hasAnyUrlEntity(TLRPC.Message msg) {
        if (msg == null || msg.entities == null) return false;
        for (int i = 0, n = msg.entities.size(); i < n; i++) {
            TLRPC.MessageEntity ent = msg.entities.get(i);
            if (ent instanceof TLRPC.TL_messageEntityUrl || ent instanceof TLRPC.TL_messageEntityTextUrl) {
                return true;
            }
        }
        return false;
    }

    /**
     * Storage-layer pre-insertion gate called from MessagesStorage BEFORE putMessagesInternal():
     * inspects incoming messages synchronously, strips msg.mentioned & media_unread before writing
     * so 317 @ mention badge spikes NEVER happen even with Ghost Read active, records collapsed
     * spam stub if enabled, and queues server mention clearing wrapped in Contract A.
     */
    public static boolean interceptIncomingSpamPing(int account, TLRPC.Message msg) {
        if (msg == null || msg.out || msg.id <= 0 || msg instanceof TLRPC.TL_messageEmpty
                || (msg.action != null && !(msg.action instanceof TLRPC.TL_messageActionPinMessage && msg.mentioned))) {
            return false;
        }
        try {
            long dialogId = MessageObject.getDialogId(msg);
            if (dialogId == 0L || DialogObject.isEncryptedDialog(dialogId)
                    || DialogObject.isFolderDialogId(dialogId)
                    || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) {
                return false;
            }
            long selfId = UserConfig.getInstance(account).getClientUserId();
            if (selfId == 0L || dialogId == selfId) return false;
            long senderId = msg.from_id != null ? MessageObject.getPeerId(msg.from_id) : (dialogId > 0L ? dialogId : 0L);
            if (senderId == selfId) return false;

            ColgramShieldConfig.init(ApplicationLoader.applicationContext);
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            engine.setSelfUserId(account, selfId);

            if (ColgramShieldConfig.isLazyShadowVaultEnabled()) {
                captureShadowMessageFromTL(dialogId, msg);
            }

            if (dialogId > 0L && engine.isDmAutoDeleteMuted(account, dialogId)) {
                return true;
            }
            boolean isContactOrWhitelisted = senderId != 0L
                    && (isUserContact(account, senderId) || engine.isWhitelisted(senderId));
            if (isContactOrWhitelisted && (dialogId > 0L || !msg.mentioned)) {
                return false;
            }
            if (!isContactOrWhitelisted && senderId != 0L && engine.getMuteActionFor(senderId, dialogId) != null) {
                clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, "mute_rule", msg.mentioned, true);
                return true;
            }
            if (!ColgramConfig.isSpamGuardEnabled()) return false;
            String earlyCacheKey = msg.id > 0 ? (account + ":" + dialogId + ":" + msg.id + ":" + msg.edit_date) : null;
            long earlyNowMs = System.currentTimeMillis();
            long earlyConfigVer = currentAntiPingCacheEpoch();
            boolean earlyGuardOn = ColgramConfig.isSpamGuardEnabled();
            boolean earlySaveLeads = ColgramConfig.isSaveLeadsEnabled();
            boolean earlyBlockAds = ColgramPremiumConfig.isBlockSponsoredAdsEnabled();
            if (dialogId < 0L && !isContactOrWhitelisted
                    && earlyBlockAds
                    && ColgramShieldConfig.isCollapseSpamPingsEnabled()
                    && !TextUtils.isEmpty(msg.message)
                    && colgramMaybeHasExplicitAdMarker(msg.message)) {
                CachedSpamVerdict earlyCached = getCachedEarlyAdReport(earlyCacheKey, earlyNowMs);
                ColgramSpamGuard.SpamReport adReport = earlyCached != null ? earlyCached.report : null;
                if (adReport == null) {
                    adReport = evaluateMessage(account, dialogId, msg, senderId, null, msg.mentioned,
                            null, false, Collections.emptyList());
                    if (adReport != null && earlyCacheKey != null
                            && isSameAntiPingConfigSnapshot(earlyConfigVer, earlyGuardOn, earlySaveLeads, earlyBlockAds)) {
                        putCachedEarlyAdReport(earlyCacheKey, new CachedSpamVerdict(
                                adReport, null, msg.mentioned, false, false, earlyNowMs));
                    }
                }
                if (adReport != null && adReport.isExplicitAd && !adReport.isLead) {
                    clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, "explicit_ad_disclosure", true, true);
                    return true;
                }
            }
            if (msg.post) return false;

            boolean isGroup = dialogId < 0L;
            TLRPC.Chat chat = null;
            if (isGroup) {
                chat = resolveChatWithFallback(account, -dialogId);
                if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) {
                    return false;
                }
            }
            if (msg.action instanceof TLRPC.TL_messageActionPinMessage) {
                if (!msg.mentioned || isContactOrWhitelisted || !isGroup
                        || !ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled()) {
                    return false;
                }
                int pinParticipants = getGroupParticipantsCount(account, dialogId);
                if (pinParticipants < 50 || !isDialogMuted(account, dialogId)
                        || (senderId > 0L && ColgramSpamGuard.hasRecentInteraction(senderId, System.currentTimeMillis()))) {
                    return false;
                }
                clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, "stranger_pin_ping",
                        false, ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled());
                return true;
            }
            if (!isGroup && !msg.mentioned) return false;

            int nowSec = (int) (System.currentTimeMillis() / 1000L);
            if (msg.date > 0 && (nowSec - msg.date) > 86400 && !msg.mentioned) {
                return false;
            }

            String text = msg.message == null ? "" : msg.message;
            String cacheKey = msg.id > 0 ? (account + ":" + dialogId + ":" + msg.id + ":" + msg.edit_date) : null;
            long nowMs = System.currentTimeMillis();
            boolean allowLeads = isGroup && !isContactOrWhitelisted && ColgramConfig.isSaveLeadsEnabled();
            CachedSpamVerdict cached = getCachedSpamVerdict(cacheKey, allowLeads, nowMs);
            String pingKind;
            boolean isPing;
            boolean hiddenEntity;
            ColgramSpamGuard.SpamReport report;
            if (cached != null) {
                pingKind = cached.pingKind;
                isPing = msg.mentioned || cached.isPing;
                if (!isPing) return false;
                hiddenEntity = cached.hiddenEntity;
                report = cached.report;
            } else {
                String ownUname = ownUsername(account);
                List<String> ownUnames = collectOwnUsernames(account, ownUname);
                List<ColgramSpamGuard.MentionTarget> targets = extractMentionTargets(msg, ownUnames);
                List<String> own = ownLabels(account);
                pingKind = classifyMessagePing(account, dialogId, msg, selfId, ownUname, own, targets);
                isPing = msg.mentioned || pingKind != null;
                if (!isPing) return false;
                ColgramSpamGuard.MentionAnalysis ma = ColgramSpamGuard.analyzeMentionEntities(text, targets);
                hiddenEntity = ma.isHardMassOrHidden;
                if (isContactOrWhitelisted) {
                    boolean contactHidden = ma.hasHidden || ma.hasOverlap;
                    boolean contactPhantomOrStealth = isGroup
                            && (ColgramSpamGuard.isPhantomOrStealthPing(pingKind) || contactHidden);
                    if (!contactPhantomOrStealth) {
                        return false;
                    }
                    String contactReason = ColgramSpamGuard.isPhantomOrStealthPing(pingKind) ? pingKind : "hidden_entity";
                    boolean allowContactServerClear = !ColgramSpamGuard.PING_PHANTOM.equals(contactReason)
                            || ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled();
                    clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, contactReason, false, allowContactServerClear);
                    return true;
                }
                report = evaluateMessage(account, dialogId, msg, senderId, pingKind, isPing, ma, allowLeads, own);
                TLRPC.User selfUserForCache = UserConfig.getInstance(account).getCurrentUser();
                boolean ownProfileReady = selfUserForCache != null || !TextUtils.isEmpty(ownUname);
                if ((!isGroup || chat != null) && ownProfileReady
                        && isSameAntiPingConfigSnapshot(earlyConfigVer, earlyGuardOn, earlySaveLeads, earlyBlockAds)) {
                    putCachedSpamVerdict(cacheKey, new CachedSpamVerdict(
                            report, pingKind, isPing, hiddenEntity, allowLeads, nowMs));
                }
            }

            boolean isPhantomOrStealth = isGroup && ColgramSpamGuard.isPhantomOrStealthPing(pingKind);
            if (isContactOrWhitelisted) {
                if (!isPhantomOrStealth && !hiddenEntity) {
                    return false;
                }
                String contactReason = isPhantomOrStealth ? pingKind : "hidden_entity";
                boolean allowContactServerClear = !ColgramSpamGuard.PING_PHANTOM.equals(contactReason)
                        || ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled();
                clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, contactReason, false, allowContactServerClear);
                return true;
            }

            int participants = getGroupParticipantsCount(account, dialogId);
            boolean strangerPing = isGroup && isPing && ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                    senderId, participants, false, false,
                    ColgramSpamGuard.PING_REPLY.equals(pingKind),
                    ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled(),
                    nowMs);

            boolean genuineReplyToSelf = ColgramSpamGuard.PING_REPLY.equals(pingKind);
            boolean blocked = (!report.isLead)
                    && (genuineReplyToSelf
                        ? (report.isExplicitAd || report.isHardSpam || report.score >= 70)
                        : (isPhantomOrStealth
                            || strangerPing
                            || hiddenEntity
                            || report.isSpam
                            || report.shouldAutoRead));
            if (!blocked) return false;

            String reason = isPhantomOrStealth ? pingKind
                    : (strangerPing ? "stranger_big_group_ping"
                    : (!TextUtils.isEmpty(report.primaryTrigger) ? report.primaryTrigger : "spam_ping"));
            boolean shouldCollapse = ColgramSpamGuard.shouldCollapseAsSpamPing(isPing, pingKind, hiddenEntity, report);
            boolean autoClearEnabled = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled();
            boolean allowServerClear = hiddenEntity || ColgramSpamGuard.PING_STEALTH.equals(pingKind)
                    || report.isHardSpam || report.isExplicitAd || report.isSpam || report.shouldAutoRead
                    || (autoClearEnabled && (isPhantomOrStealth || strangerPing));
            clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, reason, shouldCollapse, allowServerClear);
            return true;
        } catch (Throwable tr) {
            logAntiPingError("intercept", tr);
            return false;
        }
    }

    private static void captureShadowMessageFromTL(long dialogId, TLRPC.Message msg) {
        if (msg == null || msg.id <= 0) return;
        try {
            int nowSec = (int) (System.currentTimeMillis() / 1000L);
            if (msg.date <= 0 || (nowSec - msg.date) > SHADOW_LIVE_WINDOW_SEC) {
                return;
            }
            long senderId = msg.from_id != null ? MessageObject.getPeerId(msg.from_id) : 0L;
            int mediaType = 0;
            long mediaSize = 0L;
            if (msg.media instanceof TLRPC.TL_messageMediaPhoto) {
                mediaType = 1;
            } else if (msg.media instanceof TLRPC.TL_messageMediaDocument && msg.media.document != null) {
                mediaType = MessageObject.isVideoDocument(msg.media.document) ? 2 : 3;
                mediaSize = msg.media.document.size;
            }
            String txt = msg.message == null ? "" : msg.message;
            if (txt.length() > 512) txt = txt.substring(0, 512);
            String meta = "{\"s\":" + senderId + ",\"t\":\"" + jsonEscape(txt) + "\"}";
            ColgramHookHandler.captureShadowMessageMetadata(
                    dialogId, msg.id, senderId, msg.date, mediaType, mediaSize, meta, null);
        } catch (Throwable ignored) {}
    }

    private static void clearMentionFlagsAndEnqueueClear(int account, long dialogId,
                                                         TLRPC.Message msg, long senderId, String reason) {
        clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, reason, false, true);
    }

    private static void clearMentionFlagsAndEnqueueClear(int account, long dialogId,
                                                         TLRPC.Message msg, long senderId, String reason,
                                                         boolean allowCollapse) {
        clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, reason, allowCollapse, true);
    }

    private static void clearMentionFlagsAndEnqueueClear(int account, long dialogId,
                                                         TLRPC.Message msg, long senderId, String reason,
                                                         boolean allowCollapse, boolean allowServerClearInGhost) {
        boolean hadMention = msg.mentioned || msg.media_unread;
        msg.mentioned = false;
        msg.media_unread = false;
        // CG27 Silent Anti-Ping: do NOT mutate msg.unread = false so chat/topic unread counters stay accurate
        // and collapse ONLY verified spam/ad/stealth pings when collapse_spam_pings is explicitly ON.
        String cacheKey = msg.id > 0 ? (account + ":" + dialogId + ":" + msg.id + ":" + msg.edit_date) : null;
        if (cacheKey != null) {
            putCachedSuppressVerdict(cacheKey, true, false, true, System.currentTimeMillis());
        }
        if (allowCollapse && ColgramShieldConfig.isCollapseSpamPingsEnabled() && msg.id > 0) {
            ColgramHookHandler.recordCollapsedSpam(account, dialogId, msg.id, senderId, reason);
        }
        if (hadMention && msg.id > 0) {
            boolean ghostOn = ColgramHookHandler.shouldPreventReadReceipt(dialogId);
            // Always persist Anti-Ping suppressed mention IDs locally even when Ghost Read is OFF,
            // so dialog syncs / cold starts cannot resurrect the @ badge before the server RPC completes.
            ColgramLocalReadStore.recordLocalMentionRead(
                    ApplicationLoader.applicationContext, account, dialogId, msg.id);
            if (allowServerClearInGhost || !ghostOn) {
                ColgramShieldConfig.init(ApplicationLoader.applicationContext);
                if (ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()) {
                    enqueueServerSpamMentionClear(account, dialogId, msg.id);
                }
            }
        }
    }

    private static boolean colgramMaybeHasExplicitAdMarker(String text) {
        if (text == null || text.length() < 4) return false;
        String low = text.toLowerCase(Locale.ROOT);
        return low.contains("erid")
                || low.contains("#реклам")
                || low.contains("#промо")
                || low.contains("#promo")
                || low.contains("#ad")
                || low.contains("#sponsored")
                || low.contains("реклам")
                || low.contains("маркировк");
    }

    private static void enqueueServerSpamMentionClear(int account, long dialogId, int msgId) {
        if (msgId > 0) {
            ColgramLocalReadStore.recordLocalMentionRead(
                    ApplicationLoader.applicationContext, account, dialogId, msgId);
        }
        ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()) {
            return;
        }
        if (msgId > 0 && isRecentlyServerCleared(account, dialogId, msgId, System.currentTimeMillis())) {
            return;
        }
        final String key = account + ":" + dialogId;
        boolean shouldSchedule;
        synchronized (mentionBatchLock) {
            if (pendingMentionClearIds.size() >= MAX_BOUNDED_AUX_ENTRIES && !pendingMentionClearIds.containsKey(key)) {
                return;
            }
            List<Integer> list = pendingMentionClearIds.get(key);
            if (list == null) {
                list = new ArrayList<>();
                pendingMentionClearIds.put(key, list);
                shouldSchedule = true;
            } else {
                shouldSchedule = list.isEmpty();
            }
            if (list.size() < MAX_MENTION_BATCH_PER_DIALOG && !list.contains(msgId)) {
                list.add(msgId);
            }
        }
        if (shouldSchedule) {
            scheduleMentionBatchDrain(account, dialogId, key);
        }
    }

    private static void scheduleMentionBatchDrain(int account, long dialogId, String key) {
        mentionClearExecutor.schedule(() -> {
            List<Integer> batch;
            boolean hasMore;
            synchronized (mentionBatchLock) {
                List<Integer> cur = pendingMentionClearIds.get(key);
                if (cur == null || cur.isEmpty()) {
                    pendingMentionClearIds.remove(key);
                    return;
                }
                batch = new ArrayList<>(cur);
                cur.removeAll(batch);
                if (cur.isEmpty()) {
                    pendingMentionClearIds.remove(key);
                    hasMore = false;
                } else {
                    hasMore = true;
                }
            }
            if (hasMore) {
                scheduleMentionBatchDrain(account, dialogId, key);
            }
            ColgramShieldConfig.init(ApplicationLoader.applicationContext);
            if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                    || ColgramConfig.isMaxAnonymityEnabled()) {
                return;
            }
            MessagesController mc = MessagesController.getInstance(account);
            TLRPC.Chat chat = (dialogId < 0L && mc != null) ? resolveChatWithFallback(account, -dialogId) : null;
            boolean peerReady;
            if (dialogId > 0L) {
                peerReady = true;
            } else if (chat == null) {
                peerReady = false;
            } else if (!ChatObject.isChannel(chat)) {
                peerReady = true;
            } else if (mc == null) {
                peerReady = false;
            } else {
                TLRPC.InputChannel ic = mc.getInputChannel(chat);
                peerReady = ic != null && !(ic instanceof TLRPC.TL_inputChannelEmpty)
                        && (!(ic instanceof TLRPC.TL_inputChannel) || ic.access_hash != 0L);
            }
            if (!peerReady) {
                logAntiPingDebug("keeping mention clear batch queued until peer ready did=" + dialogId + " count=" + batch.size());
                // Use attempt=-1 so the first retry delay does not consume retry #1 before any RPC was attempted.
                scheduleMentionClearRetryDelay(account, dialogId, batch, false, -1, MENTION_CLEAR_RETRY_BASE_MS, "batch_peer_not_ready");
                return;
            }
            markMessageIdsRead(account, dialogId, batch, false);
        }, 150, TimeUnit.MILLISECONDS);
    }

    /** Reconciles unread spam mentions when TL_updates_channelDifferenceTooLong or dialog sync reports unread @ mentions. */
    public static void reconcileChannelMentionsAfterTooLong(int account, long channelId, TLRPC.Dialog dialog) {
        if (channelId <= 0L) return;
        if (!ColgramConfig.isSpamGuardEnabled()) return;
        ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()) return;
        final int knownServer = getKnownServerUnreadMentions(account, -channelId);
        final int dlgCount = dialog != null ? dialog.unread_mentions_count : 0;
        final int requestedCount = Math.max(dlgCount, knownServer);
        if (requestedCount <= 0) return;
        recordServerUnreadMentions(account, -channelId, requestedCount);
        final String k = account + ":" + channelId;
        long checkNow = System.currentTimeMillis();
        Long prev = lastTooLongReconcileMs.get(k);
        Integer prevCount = lastTooLongReconcileMentionCount.get(k);
        boolean mentionsIncreased = prevCount == null || requestedCount > prevCount;
        if (!mentionsIncreased && prev != null && (checkNow - prev) < TOO_LONG_RECONCILE_DEBOUNCE_MS) return;
        if (!inFlightReconcileKeys.add(k)) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                if (!ColgramConfig.isSpamGuardEnabled()) return;
                ColgramShieldConfig.init(ApplicationLoader.applicationContext);
                if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                        || ColgramConfig.isMaxAnonymityEnabled()) return;
                MessagesController mc = MessagesController.getInstance(account);
                if (mc == null) return;
                TLRPC.InputPeer peer = mc.getInputPeer(-channelId);
                if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) return;
                TLRPC.Dialog liveDialog = mc.dialogs_dict.get(-channelId);
                int liveUnread = liveDialog != null ? liveDialog.unread_mentions_count : 0;
                int effUnread = Math.max(Math.max(liveUnread, requestedCount), getKnownServerUnreadMentions(account, -channelId));
                if (effUnread <= 0) return;
                long now = System.currentTimeMillis();
                Long p = lastTooLongReconcileMs.get(k);
                Integer pc = lastTooLongReconcileMentionCount.get(k);
                boolean inc = pc == null || effUnread > pc;
                if (!inc && p != null && (now - p) < TOO_LONG_RECONCILE_DEBOUNCE_MS) return;
                putTooLongReconcileBounded(k, now, effUnread);
                fetchMentionsPage(account, -channelId, peer, 0, 0, 0, 0, 0, true, false, effUnread);
            } finally {
                inFlightReconcileKeys.remove(k);
            }
        });
    }

    /** Bounded throttled priority reconciliation helper for group dialogs loaded via getDialogs / loadPinnedDialogs / getPeerDialogs. */
    public static void reconcileDialogMentionsIfNeeded(int account, TLRPC.Dialog dialog) {
        if (dialog == null || dialog.id >= 0L) return;
        int effCount = Math.max(dialog.unread_mentions_count, getKnownServerUnreadMentions(account, dialog.id));
        if (effCount <= 0) return;
        reconcileDialogMentionsIfNeeded(account, dialog.id, effCount);
    }

    /** Raw-count overload so locally clamped dialogs (unread_mentions_count == 0 in RAM) still reconcile on Telegram's server. */
    public static void reconcileDialogMentionsIfNeeded(int account, long dialogId, int serverMentionsCount) {
        if (dialogId >= 0L) return;
        int effCount = Math.max(serverMentionsCount, getKnownServerUnreadMentions(account, dialogId));
        if (effCount <= 0) return;
        if (!ColgramConfig.isSpamGuardEnabled()) return;
        ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()) return;
        recordServerUnreadMentions(account, dialogId, effCount);
        ConcurrentHashMap<Long, Integer> queue = pendingReconcileByAccount.computeIfAbsent(account, a -> new ConcurrentHashMap<>());
        if (queue.size() >= MAX_BOUNDED_AUX_ENTRIES && !queue.containsKey(dialogId)) {
            long minDid = 0L;
            int minCount = Integer.MAX_VALUE;
            for (Map.Entry<Long, Integer> e : queue.entrySet()) {
                int c = e.getValue() == null ? 0 : e.getValue();
                if (c < minCount) {
                    minCount = c;
                    minDid = e.getKey();
                }
            }
            if (effCount <= minCount) return;
            if (minDid != 0L) queue.remove(minDid);
        }
        queue.merge(dialogId, effCount, Math::max);
        java.util.concurrent.atomic.AtomicBoolean scheduled =
                reconcileFlushScheduledByAccount.computeIfAbsent(account, a -> new java.util.concurrent.atomic.AtomicBoolean(false));
        if (scheduled.compareAndSet(false, true)) {
            AndroidUtilities.runOnUIThread(() -> flushReconcileQueueForAccount(account), 150L);
        }
    }

    /** Connect-time and toggle-on reconciliation sweep for group dialogs with known server mentions or local suppressed mention state. */
    public static void reconcilePendingMentionsOnConnect(int account) {
        reconcilePendingMentionsOnConnect(account, false);
    }

    public static void reconcilePendingMentionsOnConnect(int account, boolean force) {
        if (!ColgramConfig.isSpamGuardEnabled()) return;
        ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                || (!force && ColgramConfig.isMaxAnonymityEnabled())) return;
        long nowMs = System.currentTimeMillis();
        if (!force && account >= 0 && account < lastConnectReconcileMsByAccount.length) {
            long prev = lastConnectReconcileMsByAccount[account];
            if (prev > 0L && (nowMs - prev) < CONNECT_RECONCILE_DEBOUNCE_MS) {
                return;
            }
            lastConnectReconcileMsByAccount[account] = nowMs;
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                if (!ColgramConfig.isSpamGuardEnabled()) return;
                ColgramShieldConfig.init(ApplicationLoader.applicationContext);
                if (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                        || (!force && ColgramConfig.isMaxAnonymityEnabled())) return;
                MessagesController mc = MessagesController.getInstance(account);
                if (mc == null) return;
                LinkedHashMap<Long, Integer> candidates = new LinkedHashMap<>();
                ConcurrentHashMap<Long, Integer> srvMap = serverUnreadMentionsByAccount.get(account);
                if (srvMap != null) {
                    for (Map.Entry<Long, Integer> e : srvMap.entrySet()) {
                        Long did = e.getKey();
                        Integer cnt = e.getValue();
                        if (did != null && did < 0L && cnt != null && cnt > 0) {
                            candidates.merge(did, cnt, Math::max);
                        }
                    }
                }
                ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
                if (dialogs != null) {
                    for (int i = 0, n = dialogs.size(); i < n; i++) {
                        TLRPC.Dialog d = dialogs.get(i);
                        if (d == null || d.id >= 0L) continue;
                        TLRPC.Chat chat = resolveChatWithFallback(account, -d.id);
                        if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) continue;
                        int eff = Math.max(d.unread_mentions_count, getKnownServerUnreadMentions(account, d.id));
                        if (eff > 0) {
                            candidates.merge(d.id, eff, Math::max);
                        }
                    }
                }
                Map<Long, Integer> localPending = ColgramLocalReadStore.getPendingMentionFlushDialogs(
                        ApplicationLoader.applicationContext, account);
                for (Long did : localPending.keySet()) {
                    if (did == null || did >= 0L) continue;
                    TLRPC.Chat chat = resolveChatWithFallback(account, -did);
                    if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) continue;
                    int eff = Math.max(1, getKnownServerUnreadMentions(account, did));
                    candidates.merge(did, eff, Math::max);
                }
                int queued = 0;
                for (Map.Entry<Long, Integer> e : candidates.entrySet()) {
                    if (queued >= MAX_RECONCILE_DIALOGS_PER_PASS) break;
                    long did = e.getKey();
                    TLRPC.Chat chat = resolveChatWithFallback(account, -did);
                    if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) continue;
                    reconcileDialogMentionsIfNeeded(account, did, e.getValue());
                    queued++;
                }
            } catch (Throwable tr) {
                logAntiPingError("connect_reconcile", tr);
            }
        });
    }

    private static void flushReconcileQueueForAccount(int account) {
        ConcurrentHashMap<Long, Integer> queue = pendingReconcileByAccount.get(account);
        java.util.concurrent.atomic.AtomicBoolean scheduled =
                reconcileFlushScheduledByAccount.computeIfAbsent(account, a -> new java.util.concurrent.atomic.AtomicBoolean(false));
        if (queue == null || queue.isEmpty()) {
            scheduled.set(false);
            return;
        }
        MessagesController mc = MessagesController.getInstance(account);
        List<long[]> entries = new ArrayList<>(queue.size());
        for (Map.Entry<Long, Integer> e : queue.entrySet()) {
            long did = e.getKey();
            int count = e.getValue() == null ? 0 : e.getValue();
            int liveCount = 0;
            int srvCount = getKnownServerUnreadMentions(account, did);
            if (mc != null) {
                TLRPC.Dialog live = mc.dialogs_dict.get(did);
                if (live != null) {
                    liveCount = Math.max(0, live.unread_mentions_count);
                    if (liveCount <= 0 && srvCount <= 0
                            && !ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, account, did)) {
                        queue.remove(did, e.getValue());
                        continue;
                    }
                }
            }
            int effCount = Math.max(count, Math.max(liveCount, srvCount));
            if (effCount > 0) {
                entries.add(new long[]{did, effCount});
            }
            queue.remove(did, e.getValue());
        }
        if (entries.isEmpty()) {
            scheduled.set(false);
            return;
        }
        entries.sort((a, b) -> Long.compare(b[1], a[1]));
        int passCount = Math.min(MAX_RECONCILE_DIALOGS_PER_PASS, entries.size());
        for (int i = passCount; i < entries.size(); i++) {
            queue.merge(entries.get(i)[0], (int) entries.get(i)[1], Math::max);
        }
        for (int i = 0; i < passCount; i++) {
            final long did = entries.get(i)[0];
            final int count = (int) entries.get(i)[1];
            final long delayMs = i * RECONCILE_DIALOG_SPACING_MS;
            AndroidUtilities.runOnUIThread(() -> {
                MessagesController curMc = MessagesController.getInstance(account);
                TLRPC.Dialog live = curMc != null ? curMc.dialogs_dict.get(did) : null;
                if (live == null || live.unread_mentions_count <= 0) {
                    TLRPC.Dialog syn = new TLRPC.TL_dialog();
                    syn.id = did;
                    syn.unread_mentions_count = count;
                    live = syn;
                }
                if (live.unread_mentions_count > 0) {
                    reconcileChannelMentionsAfterTooLong(account, -did, live);
                }
            }, delayMs);
        }
        final boolean hasMore = !queue.isEmpty();
        final long nextDelayMs = passCount * RECONCILE_DIALOG_SPACING_MS + 250L;
        if (hasMore) {
            AndroidUtilities.runOnUIThread(() -> flushReconcileQueueForAccount(account), nextDelayMs);
        } else {
            AndroidUtilities.runOnUIThread(() -> {
                scheduled.set(false);
                if (!queue.isEmpty() && scheduled.compareAndSet(false, true)) {
                    flushReconcileQueueForAccount(account);
                }
            }, Math.min(nextDelayMs, 500L));
        }
    }

    /** 1-tap cleanup of unread spam mentions across all active group/channel dialogs (including locally clamped chats). */
    public static void clearAllUnreadSpamPings(int account) {
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return;
        ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
        LinkedHashSet<Long> mentionDialogSet = new LinkedHashSet<>();
        List<Long> recentGroupIds = new ArrayList<>();
        if (dialogs != null) {
            for (int i = 0, n = dialogs.size(); i < n; i++) {
                TLRPC.Dialog d = dialogs.get(i);
                if (d == null || d.id >= 0L) continue;
                TLRPC.Chat chat = resolveChatWithFallback(account, -d.id);
                if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) continue;
                if (recentGroupIds.size() < 60) {
                    recentGroupIds.add(d.id);
                }
                if (d.unread_mentions_count > 0
                        || getKnownServerUnreadMentions(account, d.id) > 0
                        || ColgramLocalReadStore.hasLocalMentionState(ApplicationLoader.applicationContext, account, d.id)) {
                    mentionDialogSet.add(d.id);
                }
            }
        }
        ConcurrentHashMap<Long, Integer> srvMap = serverUnreadMentionsByAccount.get(account);
        if (srvMap != null) {
            for (Map.Entry<Long, Integer> e : srvMap.entrySet()) {
                Long did = e.getKey();
                Integer cnt = e.getValue();
                if (did != null && did < 0L && cnt != null && cnt > 0) {
                    TLRPC.Chat chat = resolveChatWithFallback(account, -did);
                    if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) continue;
                    mentionDialogSet.add(did);
                }
            }
        }
        if (mentionDialogSet.isEmpty()) {
            if (recentGroupIds.isEmpty()) {
                ColgramUiKit.showHudBanner(
                        ApplicationLoader.applicationContext,
                        "Спам-пингов не найдено",
                        "Непрочитанных @ упоминаний в группах сейчас 0",
                        R.drawable.outline_shield_check,
                        ColgramMenuChrome.COLOR_EMERALD);
                return;
            }
            ColgramUiKit.showHudBanner(
                    ApplicationLoader.applicationContext,
                    "Проверяю группы на сервере…",
                    "Ищу скрытые @ упоминания в последних чатах: " + recentGroupIds.size(),
                    R.drawable.outline_shield_check,
                    ColgramMenuChrome.COLOR_CYAN);
            final int batchSize = 20;
            final int batchCount = (recentGroupIds.size() + batchSize - 1) / batchSize;
            final AtomicInteger remainingBatches = new AtomicInteger(batchCount);
            final ConcurrentHashMap<Long, Integer> foundOnServer = new ConcurrentHashMap<>();
            for (int b = 0; b < batchCount; b++) {
                final int from = b * batchSize;
                final int to = Math.min(recentGroupIds.size(), from + batchSize);
                final long delayMs = b * 250L;
                AndroidUtilities.runOnUIThread(() -> {
                    TLRPC.TL_messages_getPeerDialogs req = new TLRPC.TL_messages_getPeerDialogs();
                    for (int i = from; i < to; i++) {
                        TLRPC.InputPeer peer = mc.getInputPeer(recentGroupIds.get(i));
                        if (peer != null && !(peer instanceof TLRPC.TL_inputPeerEmpty)) {
                            TLRPC.TL_inputDialogPeer idp = new TLRPC.TL_inputDialogPeer();
                            idp.peer = peer;
                            req.peers.add(idp);
                        }
                    }
                    if (req.peers.isEmpty()) {
                        if (remainingBatches.decrementAndGet() == 0) {
                            dispatchDiscoveredServerMentions(account, mc, foundOnServer);
                        }
                        return;
                    }
                    ConnectionsManager.getInstance(account).sendRequest(req, (resp, err) -> {
                        if (err == null && resp instanceof TLRPC.TL_messages_peerDialogs) {
                            TLRPC.TL_messages_peerDialogs pd = (TLRPC.TL_messages_peerDialogs) resp;
                            mc.putUsers(pd.users, true);
                            mc.putChats(pd.chats, true);
                            for (int di = 0, dn = pd.dialogs.size(); di < dn; di++) {
                                TLRPC.Dialog d = pd.dialogs.get(di);
                                if (d == null) continue;
                                DialogObject.initDialog(d);
                                if (d.id < 0L && d.unread_mentions_count > 0) {
                                    recordServerUnreadMentions(account, d.id, d.unread_mentions_count);
                                    foundOnServer.merge(d.id, d.unread_mentions_count, Math::max);
                                }
                            }
                        }
                        if (remainingBatches.decrementAndGet() == 0) {
                            AndroidUtilities.runOnUIThread(() ->
                                    dispatchDiscoveredServerMentions(account, mc, foundOnServer));
                        }
                    });
                }, delayMs);
            }
            return;
        }
        List<Long> mentionDialogs = new ArrayList<>(mentionDialogSet);
        ColgramUiKit.showHudBanner(
                ApplicationLoader.applicationContext,
                "Очистка спам-пингов",
                "Проверяем чатов с упоминаниями: " + mentionDialogs.size(),
                R.drawable.outline_shield_check,
                ColgramMenuChrome.COLOR_CYAN);
        final int totalDialogs = mentionDialogs.size();
        for (int i = 0; i < totalDialogs; i++) {
            final long did = mentionDialogs.get(i);
            final long delay = i * 300L;
            final boolean silentDialog = totalDialogs > 1 && i < totalDialogs - 1;
            final int knownSrv = getKnownServerUnreadMentions(account, did);
            AndroidUtilities.runOnUIThread(() -> {
                TLRPC.InputPeer peer = mc.getInputPeer(did);
                if (peer != null && !(peer instanceof TLRPC.TL_inputPeerEmpty)) {
                    fetchMentionsPage(account, did, peer, 0, 0, 0, 0, 0, silentDialog, true, knownSrv);
                }
            }, delay);
        }
    }

    private static void dispatchDiscoveredServerMentions(int account, MessagesController mc,
                                                         ConcurrentHashMap<Long, Integer> foundOnServer) {
        if (foundOnServer == null || foundOnServer.isEmpty()) {
            ColgramUiKit.showHudBanner(
                    ApplicationLoader.applicationContext,
                    "Спам-пингов не найдено",
                    "Сервер подтвердил 0 непрочитанных @ упоминаний в проверенных группах",
                    R.drawable.outline_shield_check,
                    ColgramMenuChrome.COLOR_EMERALD);
            return;
        }
        List<Map.Entry<Long, Integer>> list = new ArrayList<>(foundOnServer.entrySet());
        ColgramUiKit.showHudBanner(
                ApplicationLoader.applicationContext,
                "Очистка спам-пингов",
                "Найдено на сервере чатов с @: " + list.size(),
                R.drawable.outline_shield_check,
                ColgramMenuChrome.COLOR_CYAN);
        for (int i = 0, n = list.size(); i < n; i++) {
            final long did = list.get(i).getKey();
            final int srvCount = list.get(i).getValue() == null ? 0 : list.get(i).getValue();
            final long delay = i * 300L;
            final boolean silentDialog = n > 1 && i < n - 1;
            AndroidUtilities.runOnUIThread(() -> {
                TLRPC.InputPeer peer = mc.getInputPeer(did);
                if (peer != null && !(peer instanceof TLRPC.TL_inputPeerEmpty)) {
                    fetchMentionsPage(account, did, peer, 0, 0, 0, 0, 0, silentDialog, true, srvCount);
                }
            }, delay);
        }
    }

    public static boolean shouldSuppressNotification(int account, MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) return false;
        TLRPC.Message msg = messageObject.messageOwner;
        return shouldSuppressNotificationInternal(account, MessageObject.getDialogId(msg), msg, messageObject.isFcmMessage(), false);
    }

    public static boolean shouldSuppressNotification(int account, TLRPC.Message msg) {
        long dialogId = msg != null ? MessageObject.getDialogId(msg) : 0L;
        return shouldSuppressNotificationInternal(account, dialogId, msg, false, false);
    }

    public static boolean shouldSuppressNotification(int account, long dialogId, TLRPC.Message msg,
                                                     boolean isFcm, boolean isSupergroup) {
        return shouldSuppressNotificationInternal(account, dialogId, msg, isFcm, isSupergroup);
    }

    private static boolean shouldSuppressNotificationInternal(int account, long explicitDialogId, TLRPC.Message msg,
                                                              boolean isFcm, boolean isSupergroup) {
        if (msg == null || msg.out || msg instanceof TLRPC.TL_messageEmpty) return false;
        try {
            long selfId = UserConfig.getInstance(account).getClientUserId();
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            if (selfId > 0L) {
                engine.setSelfUserId(account, selfId);
            }
            long dialogId = explicitDialogId != 0L ? explicitDialogId : MessageObject.getDialogId(msg);
            if (dialogId == 0L || (selfId > 0L && dialogId == selfId)
                    || DialogObject.isEncryptedDialog(dialogId)
                    || DialogObject.isFolderDialogId(dialogId)
                    || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) {
                return false;
            }
            long senderId = msg.from_id != null ? MessageObject.getPeerId(msg.from_id)
                    : (dialogId > 0L ? dialogId : 0L);
            if (selfId > 0L && senderId == selfId) {
                return false;
            }

            // 1. 1-on-1 DM Instant Auto-Delete Mute (O(1) lock-free, supersedes contact check because explicitly toggled).
            if (dialogId > 0L && engine.isDmAutoDeleteMuted(account, dialogId)) {
                return true;
            }

            // 2. Explicit mute rules (O(1) lock-free, respects whitelist).
            if (senderId != 0L && engine.getMuteActionFor(senderId, dialogId) != null) {
                return true;
            }
            if (dialogId < 0L && engine.getMuteActionFor(0L, dialogId) != null) {
                return true;
            }

            // 3. Anti-spam / phantom anti-ping / ad suppression.
            ColgramShieldConfig.init(ApplicationLoader.applicationContext);
            if (!ColgramConfig.isSpamGuardEnabled()) return false;
            long cfgVer = currentAntiPingCacheEpoch();
            boolean cfgGuardOn = ColgramConfig.isSpamGuardEnabled();
            boolean cfgSaveLeads = ColgramConfig.isSaveLeadsEnabled();
            boolean cfgBlockAds = ColgramPremiumConfig.isBlockSponsoredAdsEnabled();

            // Only trust fast cache when TTL & (isFcm, mentioned) state match.
            String cacheKey = msg.id > 0 ? (account + ":" + dialogId + ":" + msg.id + ":" + msg.edit_date) : null;
            long nowMs = System.currentTimeMillis();
            if (cacheKey != null) {
                Boolean cached = getCachedSuppressVerdict(cacheKey, isFcm, msg.mentioned, nowMs);
                if (cached != null) return cached;
            }

            boolean isGroup = dialogId < 0L;
            boolean isBroadcastChannel = false;
            TLRPC.Chat chat = null;
            if (isGroup) {
                chat = resolveChatWithFallback(account, -dialogId);
                isBroadcastChannel = chat != null && ChatObject.isChannelAndNotMegaGroup(chat);
            }

            boolean isContactOrWhitelisted = senderId != 0L
                    && (isUserContact(account, senderId) || engine.isWhitelisted(senderId));
            if (isContactOrWhitelisted && (isFcm || !isGroup || isBroadcastChannel || !msg.mentioned)) {
                return false;
            }
            if (msg.action instanceof TLRPC.TL_messageActionPinMessage) {
                if (!msg.mentioned || isContactOrWhitelisted || !isGroup || isBroadcastChannel
                        || !ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled()) {
                    return false;
                }
                int pinParticipants = getGroupParticipantsCount(account, dialogId);
                if (isSupergroup && pinParticipants < 50) pinParticipants = 50;
                return pinParticipants >= 50
                        && isDialogMuted(account, dialogId)
                        && !(senderId > 0L && ColgramSpamGuard.hasRecentInteraction(senderId, nowMs));
            }

            String text = msg.message == null ? "" : msg.message;
            boolean inlineUrlBtns = hasInlineUrlButtons(msg);
            if (text.isEmpty() && !inlineUrlBtns && !msg.mentioned) {
                return false;
            }

            boolean needLeadCheck = !isBroadcastChannel && !isContactOrWhitelisted;
            CachedSpamVerdict cachedVerdict = getCachedSpamVerdict(cacheKey, false, nowMs);
            if (cachedVerdict != null && needLeadCheck && cachedVerdict.isPing && !cachedVerdict.allowLeadCheck) {
                cachedVerdict = null;
            }
            if (cachedVerdict != null && isGroup && !cachedVerdict.isPing && msg.mentioned) {
                cachedVerdict = null;
            }
            String pingKind;
            boolean isPing;
            boolean hiddenEntity;
            ColgramSpamGuard.SpamReport report;
            if (cachedVerdict != null) {
                pingKind = cachedVerdict.pingKind;
                isPing = msg.mentioned || cachedVerdict.isPing;
                hiddenEntity = cachedVerdict.hiddenEntity;
                report = cachedVerdict.report;
            } else {
                boolean fwdFromChannel = isForwardedFromChannel(msg);
                String ownUname = ownUsername(account);
                List<String> ownUnames = collectOwnUsernames(account, ownUname);
                List<ColgramSpamGuard.MentionTarget> targets = extractMentionTargets(msg, ownUnames);
                List<String> own = ownLabels(account);
                pingKind = classifyMessagePing(account, dialogId, msg, selfId, ownUname, own, targets);
                isPing = msg.mentioned || pingKind != null;
                ColgramSpamGuard.MentionAnalysis ma = ColgramSpamGuard.analyzeMentionEntities(text, targets);
                hiddenEntity = ma.isHardMassOrHidden;
                if (isContactOrWhitelisted) {
                    boolean contactHidden = ma.hasHidden || ma.hasOverlap;
                    boolean contactPhantomOrStealth = isGroup && !isBroadcastChannel
                            && (ColgramSpamGuard.isPhantomOrStealthPing(pingKind) || contactHidden);
                    if (!isFcm && cacheKey != null && (!isGroup || chat != null || contactPhantomOrStealth)) {
                        putCachedSuppressVerdict(cacheKey, contactPhantomOrStealth, isFcm, msg.mentioned, nowMs);
                    }
                    return contactPhantomOrStealth;
                }
                boolean allowLead = isPing && needLeadCheck;

                report = evaluateMessage(account, dialogId, msg, senderId, pingKind, isPing, ma, allowLead, own);
                TLRPC.User selfUserForCache = UserConfig.getInstance(account).getCurrentUser();
                boolean ownProfileReady = selfUserForCache != null || !TextUtils.isEmpty(ownUname);
                // Never poison the shared spamReportLruCache with incomplete chat==null, missing profile, or non-ping false verdicts.
                if (!isFcm && isPing && ownProfileReady && (!isGroup || chat != null)
                        && isSameAntiPingConfigSnapshot(cfgVer, cfgGuardOn, cfgSaveLeads, cfgBlockAds)) {
                    putCachedSpamVerdict(cacheKey, new CachedSpamVerdict(
                            report, pingKind, isPing, hiddenEntity, allowLead, nowMs));
                }
            }

            boolean isPhantomOrStealth = isGroup && !isBroadcastChannel
                    && ColgramSpamGuard.isPhantomOrStealthPing(pingKind);
            if (isContactOrWhitelisted) {
                boolean contactSuppress = isPhantomOrStealth || (isGroup && !isBroadcastChannel && hiddenEntity);
                if (!isFcm && cacheKey != null && (!isGroup || chat != null || contactSuppress)) {
                    putCachedSuppressVerdict(cacheKey, contactSuppress, isFcm, msg.mentioned, nowMs);
                }
                return contactSuppress;
            }

            int participants = isGroup ? getGroupParticipantsCount(account, dialogId) : 0;
            if (isGroup && isSupergroup && !isBroadcastChannel && participants < 50) {
                participants = 50;
            }
            boolean strangerBigGroup = isGroup && isPing && ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                    senderId, participants, false, false,
                    ColgramSpamGuard.PING_REPLY.equals(pingKind),
                    ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled(),
                    nowMs);

            String fcmOwnUname = isFcm ? ownUsername(account) : "";
            boolean fcmHasVisibleSelf = isFcm && ColgramSpamGuard.hasVisibleSelfUsername(text, collectOwnUsernames(account, fcmOwnUname));
            boolean fcmIsReply = ColgramSpamGuard.PING_REPLY.equals(pingKind)
                    || ColgramSpamGuard.PING_UNCACHED_REPLY.equals(pingKind);
            boolean fcmUnsolicitedMention = isFcm && isGroup && !isBroadcastChannel && msg.mentioned
                    && !fcmHasVisibleSelf
                    && !fcmIsReply
                    && (isPhantomOrStealth || strangerBigGroup
                        || ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled()
                        || report.score >= ColgramSpamGuard.SPAM_THRESHOLD);

            boolean suppress;
            boolean genuineReplyToSelf = ColgramSpamGuard.PING_REPLY.equals(pingKind);
            if (report.isLead) {
                suppress = false;
            } else if (genuineReplyToSelf) {
                suppress = report.isExplicitAd || report.isHardSpam || report.score >= 70;
            } else if (isBroadcastChannel) {
                suppress = report.isExplicitAd
                        || (report.isSpam && report.score >= 85 && (inlineUrlBtns || report.isHardSpam || report.shouldAutoRead));
            } else if (isGroup) {
                suppress = isPhantomOrStealth || hiddenEntity || fcmUnsolicitedMention
                        || strangerBigGroup || report.isSpam || report.shouldAutoRead;
            } else {
                // Non-contact 1-on-1 DM: silence obvious cold spam/ad disclosures without touching ordinary first DMs.
                suppress = report.isExplicitAd || report.isHardSpam || report.score >= 70;
            }

            if (suppress && isGroup && !isBroadcastChannel && msg.mentioned && !report.isLead
                    && ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()) {
                if (msg.id > 0) {
                    enqueueServerSpamMentionClear(account, dialogId, msg.id);
                }
                if (isFcm) {
                    int srv = Math.max(1, getKnownServerUnreadMentions(account, dialogId));
                    recordServerUnreadMentions(account, dialogId, srv);
                    reconcileDialogMentionsIfNeeded(account, dialogId, srv);
                }
            }

            if (!isFcm && cacheKey != null && (suppress || !isGroup || chat != null)
                    && isSameAntiPingConfigSnapshot(cfgVer, cfgGuardOn, cfgSaveLeads, cfgBlockAds)) {
                putCachedSuppressVerdict(cacheKey, suppress, isFcm, msg.mentioned, nowMs);
            }
            return suppress;
        } catch (Throwable tr) {
            logAntiPingError("suppress_notif", tr);
            return false;
        }
    }

    private static void executeDmInstantAutoDelete(int account, long dialogId, int msgId, int msgDate) {
        if (dialogId <= 0L || msgId <= 0) return;
        // Mark force-purged synchronously BEFORE UI/storage dispatch so neither Anti-Delete nor
        // ChatActivity.processNewMessages() can ever insert or keep this spam message visible.
        ColgramHookHandler.markForcePurged(dialogId, msgId);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                ColgramHookHandler.markForcePurged(dialogId, msgId);
                final MessagesController mc = MessagesController.getInstance(account);
                final ArrayList<Integer> ids = new ArrayList<>(1);
                ids.add(msgId);
                if (mc != null) {
                    // revoke=true deletes for BOTH sides on Telegram servers instantaneously.
                    mc.deleteMessages(ids, null, null, dialogId, 0, true, 0);
                    if (!ColgramHookHandler.shouldPreventReadReceipt(dialogId)) {
                        mc.markDialogAsRead(dialogId, msgId, msgId, msgDate, false, 0, 0, true, 0);
                    }
                    // Post-frame reconciliation: if MessagesController posted didReceiveNewMessages or
                    // storageQueue wrote putMessagesInternal AFTER the immediate deleteMessages() ran,
                    // this second local purge guarantees 0 sticky rows remain in ChatActivity or SQLite.
                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            ColgramHookHandler.markForcePurged(dialogId, msgId);
                            ColgramHookHandler.unmarkMessageDeleted(dialogId, msgId);
                            MessagesStorage ms = MessagesStorage.getInstance(account);
                            if (ms != null) {
                                ms.markMessagesAsDeletedLocal(dialogId, ids, true, true, 0, 0);
                                ms.updateDialogsWithDeletedMessages(dialogId, 0L, ids, null);
                            }
                            NotificationCenter.getInstance(account).postNotificationName(
                                    NotificationCenter.messagesDeleted, ids, 0L, false, false, false, 0);
                            NotificationsController nc2 = NotificationsController.getInstance(account);
                            if (nc2 != null) {
                                nc2.removeNotificationsForDialog(dialogId);
                            }
                        } catch (Throwable ignored) {}
                    }, 220L);
                }
                NotificationsController nc = NotificationsController.getInstance(account);
                if (nc != null) {
                    nc.removeNotificationsForDialog(dialogId);
                }
                ColgramColemailerEngine.getInstance().recordPingRpc(dialogId, "dm_auto_delete", true, "msgId=" + msgId);
            } catch (Throwable tr) {
                FileLog.e(tr);
            }
        });
    }

    public static void onIncomingMessage(int account, TLRPC.Message msg) {
        try {
            onIncomingMessageGuarded(account, msg);
        } catch (Throwable tr) {
            ColgramCrashGuard.recordNonFatal("colemailer_incoming", tr);
        }
    }

    private static void onIncomingMessageGuarded(int account, TLRPC.Message msg) {
        if (msg == null || msg.id <= 0 || msg instanceof TLRPC.TL_messageEmpty || msg.action != null) return;
        TLRPC.User selfUser = UserConfig.getInstance(account).getCurrentUser();
        if (selfUser != null && selfUser.bot) return;
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (selfId == 0L) return;

        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        engine.setSelfUserId(account, selfId);

        long dialogId = MessageObject.getDialogId(msg);
        if (dialogId == 0L || dialogId == selfId
                || DialogObject.isEncryptedDialog(dialogId)
                || DialogObject.isFolderDialogId(dialogId)
                || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) {
            return;
        }
        String dedupeKey = account + ":" + dialogId + ":" + msg.id + ":" + msg.edit_date;
        long nowMs = System.currentTimeMillis();
        synchronized (recentIncomingDedupe) {
            if (recentIncomingDedupe.containsKey(dedupeKey)) return;
            recentIncomingDedupe.put(dedupeKey, nowMs);
        }

        long senderId = msg.from_id != null ? MessageObject.getPeerId(msg.from_id)
                : (dialogId > 0L ? dialogId : 0L);
        if (msg.out || (senderId != 0 && senderId == selfId)) {
            return;
        }

        // 0. 1-on-1 DM Instant Auto-Delete Mute (handles ALL message types including media/stickers/voice, even if from_id is null).
        if (dialogId > 0L && engine.isDmAutoDeleteMuted(account, dialogId)) {
            executeDmInstantAutoDelete(account, dialogId, msg.id, msg.date);
            return;
        }

        long nowSec = nowMs / 1000L;
        if (msg.date >= nowSec - 180L && engine.hasActiveCampaigns()) {
            boolean thresholdReached = engine.onIncomingChatMessageAndCheckDue(account, dialogId, nowSec);
            if (thresholdReached && ColgramConfig.isBroadcasterEnabled()) {
                rescheduleScheduler();
            }
        }

        // Safe Gatekeeper Auto-Sub when active in a group/bot dialog
        if (ColgramConfig.isAutoSubEnabled() && !TextUtils.isEmpty(msg.message)
                && msg.reply_markup instanceof TLRPC.TL_replyInlineMarkup
                && (msg.mentioned || dialogId > 0 || isActiveGatekeeperDialog(accountKey(account, dialogId)))
                && ColgramColemailerEngine.isGatekeeperText(msg.message)) {
            handleGatekeeperMessage(account, dialogId, msg);
        }

        // 1. Explicit Mute Rule overrides everything (except whitelisted users, handled inside engine)
        if (senderId != 0L) {
            String ruleAction = engine.getMuteActionFor(senderId, dialogId);
            if (ruleAction != null) {
                applyMuteAction(account, dialogId, senderId, msg.id, ruleAction);
                return;
            }
        }

        if (!ColgramConfig.isSpamGuardEnabled()) return;
        long cfgVer = currentAntiPingCacheEpoch();
        boolean cfgGuardOn = ColgramConfig.isSpamGuardEnabled();
        boolean cfgSaveLeads = ColgramConfig.isSaveLeadsEnabled();
        boolean cfgBlockAds = ColgramPremiumConfig.isBlockSponsoredAdsEnabled();
        if (senderId != 0L && (isUserContact(account, senderId) || engine.isWhitelisted(senderId))) return;

        // 1-on-1 private DMs and pure broadcast channels are NEVER touched by automatic
        // group spam deletion, auto-read, or Saved Messages lead forwarding.
        if (msg.post) return;
        boolean isGroup = dialogId < 0;
        if (!isGroup) return;
        TLRPC.Chat chat = resolveChatWithFallback(account, -dialogId);
        if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)) {
            return;
        }

        String text = msg.message == null ? "" : msg.message;
        Boolean cachedSuppress = getCachedSuppressVerdict(dedupeKey, false, msg.mentioned, nowMs);
        boolean preFilteredMention = Boolean.TRUE.equals(cachedSuppress);
        boolean saveLeadsEnabled = ColgramConfig.isSaveLeadsEnabled();
        CachedSpamVerdict cachedVerdict = getCachedSpamVerdict(dedupeKey, saveLeadsEnabled, nowMs);
        if (cachedVerdict != null && !cachedVerdict.isPing && (msg.mentioned || preFilteredMention)) {
            cachedVerdict = null;
        }
        String pingKind;
        boolean isPing;
        boolean hiddenEntity;
        boolean allowLeadCheck;
        ColgramSpamGuard.SpamReport report;
        if (cachedVerdict != null) {
            pingKind = cachedVerdict.pingKind;
            isPing = msg.mentioned || cachedVerdict.isPing || preFilteredMention;
            hiddenEntity = cachedVerdict.hiddenEntity;
            allowLeadCheck = isPing && saveLeadsEnabled;
            report = cachedVerdict.report;
        } else {
            String ownUname = ownUsername(account);
            List<String> ownUnames = collectOwnUsernames(account, ownUname);
            List<ColgramSpamGuard.MentionTarget> targets = extractMentionTargets(msg, ownUnames);
            List<String> own = ownLabels(account);
            pingKind = classifyMessagePing(account, dialogId, msg, selfId, ownUname, own, targets);
            isPing = msg.mentioned || pingKind != null || preFilteredMention;
            ColgramSpamGuard.MentionAnalysis ma = ColgramSpamGuard.analyzeMentionEntities(text, targets);
            hiddenEntity = ma.isHardMassOrHidden;
            allowLeadCheck = isPing && saveLeadsEnabled;
            report = evaluateMessage(account, dialogId, msg, senderId, pingKind, isPing, ma, allowLeadCheck, own);
            boolean ownProfileReady = !TextUtils.isEmpty(ownUname) || selfUser != null;
            if (isPing && chat != null && ownProfileReady
                    && isSameAntiPingConfigSnapshot(cfgVer, cfgGuardOn, cfgSaveLeads, cfgBlockAds)) {
                putCachedSpamVerdict(dedupeKey, new CachedSpamVerdict(
                        report, pingKind, isPing, hiddenEntity, allowLeadCheck, nowMs));
            }
        }

        if (report.isLead && allowLeadCheck) {
            saveLeadCopyToSavedMessages(account, dialogId, msg, report);
            return;
        }

        // Unified sender-burst verdict (replaces duplicate MessagesStorage.colgramSpamVerdict pass)
        if (senderId != 0L && !text.isEmpty() && !report.isLead) {
            int burstVerdict = ColgramSpamGuard.recordSenderBurstVerdict(senderId, report, true);
            if (burstVerdict >= ColgramSpamGuard.VERDICT_MUTE) {
                ColgramHookHandler.setNotificationsBlocked(account, senderId, true);
            }
        }

        int participants = getGroupParticipantsCount(account, dialogId);
        boolean isPhantomOrStealth = ColgramSpamGuard.isPhantomOrStealthPing(pingKind);
        boolean strangerBigGroup = isPing && ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                senderId, participants, false, false,
                ColgramSpamGuard.PING_REPLY.equals(pingKind),
                ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled(),
                nowMs);

        if (isPhantomOrStealth || hiddenEntity || strangerBigGroup || report.isSpam || report.shouldAutoRead) {
            if (isSameAntiPingConfigSnapshot(cfgVer, cfgGuardOn, cfgSaveLeads, cfgBlockAds)) {
                putCachedSuppressVerdict(dedupeKey, true, false, msg.mentioned, nowMs);
            }
            String trigger = isPhantomOrStealth ? pingKind
                    : (strangerBigGroup ? "stranger_big_group_ping" : report.primaryTrigger);
            engine.recordPingRpc(dialogId, "incoming_spam", true,
                    "score=" + report.score + " trigger=" + trigger);
            boolean shouldCollapse = ColgramSpamGuard.shouldCollapseAsSpamPing(isPing, pingKind, hiddenEntity, report);
            if (shouldCollapse && ColgramShieldConfig.isCollapseSpamPingsEnabled()) {
                ColgramHookHandler.recordCollapsedSpam(account, dialogId, msg.id, senderId, trigger);
            }
            if (isPing) {
                boolean autoClearEnabled = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled();
                boolean allowServerClear = hiddenEntity || ColgramSpamGuard.PING_STEALTH.equals(pingKind)
                        || report.isHardSpam || report.isExplicitAd || report.isSpam || report.shouldAutoRead
                        || (autoClearEnabled && (isPhantomOrStealth || strangerBigGroup));
                clearMentionFlagsAndEnqueueClear(account, dialogId, msg, senderId, trigger, shouldCollapse, allowServerClear);
            }
            // CG27: NEVER permanently mute/block non-spam strangers or ordinary non-ping group chatters
            // via TABLE_BLOCKED_USERS; mute only verified high-confidence spam pings or explicit ads.
            boolean muteWorthy = isPing
                    ? (report.isHardSpam || report.isExplicitAd || (report.isSpam && report.score >= 65))
                    : (report.isExplicitAd || (report.isSpam && report.score >= 85));
            if (muteWorthy) {
                applyMuteAction(account, dialogId, senderId, msg.id, ColgramConfig.getDefaultMuteMode());
            }
        }
    }

    private static void startClearUnreadSpamPings(int account, long dialogId) {
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return;
        TLRPC.InputPeer inputPeer = mc.getInputPeer(dialogId);
        if (inputPeer == null || inputPeer instanceof TLRPC.TL_inputPeerEmpty) {
            showToast("Чат недоступен", "Откройте чат перед очисткой пингов");
            return;
        }
        ColgramUiKit.showHudBanner(
                ApplicationLoader.applicationContext,
                "Сканирую непрочитанные пинги…",
                "Ищу спам-упоминания без открытия переписки",
                R.drawable.outline_shield_check,
                ColgramMenuChrome.COLOR_CYAN);
        fetchMentionsPage(account, dialogId, inputPeer, 0, 0, 0, 0, 0, false, true, 0);
    }

    private static void fetchMentionsPage(int account, long dialogId, TLRPC.InputPeer peer,
                                          int offsetId, int page, int totalScanned, int totalCleared, int totalLeads,
                                          boolean silent, boolean userInitiated, int knownServerCount,
                                          int totalLocallyRead) {
        if (page >= 10) {
            finishClearPings(account, dialogId, totalScanned, totalCleared, totalLeads, silent, userInitiated, true, knownServerCount, totalLocallyRead);
            return;
        }
        TLRPC.TL_messages_getUnreadMentions req = new TLRPC.TL_messages_getUnreadMentions();
        req.peer = peer;
        req.offset_id = offsetId;
        req.limit = 100;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error != null || !(response instanceof TLRPC.messages_Messages)) {
                if (error != null && error.text != null && error.text.toUpperCase(Locale.ROOT).contains("FLOOD_WAIT")) {
                    onFloodWait(account, dialogId, error.text);
                }
                ColgramColemailerEngine.getInstance().recordPingRpc(
                        dialogId, "unread_mentions", false, error != null ? error.text : "empty");
                if (!silent) {
                    AndroidUtilities.runOnUIThread(() ->
                            showToast("Ошибка RPC", error != null ? error.text : "Не удалось прочитать пинги"));
                }
                return;
            }
            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
            final int effServerTotal = Math.max(knownServerCount, res.count > 0 ? res.count : 0);
            MessagesController mc = MessagesController.getInstance(account);
            mc.putUsers(res.users, true);
            mc.putChats(res.chats, true);

            if (res.messages.isEmpty()) {
                if (totalScanned == 0 && effServerTotal <= 0) {
                    clearServerUnreadMentions(account, dialogId);
                }
                ColgramColemailerEngine.getInstance().recordPingRpc(
                        dialogId, "unread_mentions_done", true, "cleared=" + totalCleared);
                finishClearPings(account, dialogId, totalScanned, totalCleared, totalLeads, silent, userInitiated, false, effServerTotal, totalLocallyRead);
                return;
            }

            long selfId = UserConfig.getInstance(account).getClientUserId();
            String ownUname = ownUsername(account);
            List<String> ownUnames = collectOwnUsernames(account, ownUname);
            List<String> own = ownLabels(account);
            ArrayList<Integer> spamIds = new ArrayList<>();
            ArrayList<Integer> serverClearIds = new ArrayList<>();
            int leadsInPage = 0;
            int locallyReadNonSpamInPage = 0;
            int minId = Integer.MAX_VALUE;
            ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
            int participants = getGroupParticipantsCount(account, dialogId);
            long pageNowMs = System.currentTimeMillis();

            for (TLRPC.Message m : res.messages) {
                if (m == null) continue;
                if (m.id < minId) minId = m.id;
                boolean isLocallyRead = ColgramLocalReadStore.isMentionLocallyRead(
                        ApplicationLoader.applicationContext, account, dialogId, m.id);
                long sender = m.from_id != null ? MessageObject.getPeerId(m.from_id) : 0L;
                boolean isContactOrWl = sender != 0 && (isUserContact(account, sender) || engine.isWhitelisted(sender));
                if (m.action instanceof TLRPC.TL_messageActionPinMessage) {
                    boolean pinSpam = false;
                    if (!isContactOrWl && ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled()
                            && participants >= 50 && isDialogMuted(account, dialogId)
                            && !(sender > 0L && ColgramSpamGuard.hasRecentInteraction(sender, pageNowMs))) {
                        spamIds.add(m.id);
                        pinSpam = true;
                        if (ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                                && !ColgramConfig.isMaxAnonymityEnabled()) {
                            serverClearIds.add(m.id);
                        }
                    }
                    if (!pinSpam && isLocallyRead) {
                        locallyReadNonSpamInPage++;
                    }
                    continue;
                }
                boolean origMentioned = m.mentioned;
                boolean markedSpamInPage = false;
                m.mentioned = true;
                try {
                    List<ColgramSpamGuard.MentionTarget> targets = extractMentionTargets(m, ownUnames);
                    String pingKind = classifyMessagePing(account, dialogId, m, selfId, ownUname, own, targets);
                    String txt = m.message == null ? "" : m.message;
                    ColgramSpamGuard.MentionAnalysis ma = ColgramSpamGuard.analyzeMentionEntities(txt, targets);
                    boolean hiddenEntity = ma.isHardMassOrHidden;
                    boolean isPhantomOrStealth = ColgramSpamGuard.isPhantomOrStealthPing(pingKind);
                    if (isContactOrWl) {
                        boolean contactHidden = ma.hasHidden || ma.hasOverlap;
                        if (isPhantomOrStealth || contactHidden) {
                            markedSpamInPage = true;
                            spamIds.add(m.id);
                            boolean autoClearOn = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                                    && !ColgramConfig.isMaxAnonymityEnabled();
                            if (contactHidden || ColgramSpamGuard.PING_STEALTH.equals(pingKind)
                                    || (autoClearOn && ColgramSpamGuard.PING_PHANTOM.equals(pingKind))) {
                                serverClearIds.add(m.id);
                            }
                        }
                        continue;
                    }
                    boolean allowLeads = dialogId < 0 && ColgramConfig.isSaveLeadsEnabled();
                    ColgramSpamGuard.SpamReport report = evaluateMessage(account, dialogId, m, sender, pingKind, true, ma, allowLeads, own);
                    if (report.isLead && allowLeads) {
                        saveLeadCopyToSavedMessages(account, dialogId, m, report);
                        leadsInPage++;
                        continue;
                    }
                    String forced = sender != 0 ? engine.getMuteActionFor(sender, dialogId) : null;
                    boolean strangerPing = ColgramSpamGuard.isUnsolicitedStrangerBigGroupPing(
                            sender, participants, false, false,
                            ColgramSpamGuard.PING_REPLY.equals(pingKind),
                            ColgramShieldConfig.isAntiPingStrangersBigGroupsEnabled(),
                            pageNowMs);
                    if (forced != null || isPhantomOrStealth || hiddenEntity || strangerPing
                            || report.shouldAutoRead || report.isSpam) {
                        markedSpamInPage = true;
                        spamIds.add(m.id);
                        boolean autoClearOn = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                                && !ColgramConfig.isMaxAnonymityEnabled();
                        if (forced != null || hiddenEntity || ColgramSpamGuard.PING_STEALTH.equals(pingKind)
                                || report.isHardSpam || report.isExplicitAd || report.isSpam || report.shouldAutoRead
                                || (autoClearOn && (isPhantomOrStealth || strangerPing))) {
                            serverClearIds.add(m.id);
                        }
                        boolean shouldCollapse = forced != null
                                || ColgramSpamGuard.shouldCollapseAsSpamPing(true, pingKind, hiddenEntity, report);
                        if (shouldCollapse && ColgramShieldConfig.isCollapseSpamPingsEnabled()) {
                            ColgramHookHandler.recordCollapsedSpam(account, dialogId, m.id, sender,
                                    forced != null ? "mute_rule" : (isPhantomOrStealth ? pingKind : report.primaryTrigger));
                        }
                    }
                } finally {
                    m.mentioned = markedSpamInPage ? false : origMentioned;
                    if (!markedSpamInPage && isLocallyRead) {
                        locallyReadNonSpamInPage++;
                    }
                }
            }

            final int nextScanned = totalScanned + res.messages.size();
            final int nextCleared = totalCleared + spamIds.size();
            final int nextLeads = totalLeads + leadsInPage;
            final int nextLocallyRead = totalLocallyRead + locallyReadNonSpamInPage;

            if (!spamIds.isEmpty()) {
                ColgramShieldConfig.init(ApplicationLoader.applicationContext);
                boolean autoClearOn = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                        && !ColgramConfig.isMaxAnonymityEnabled();
                boolean ghostOn = ColgramHookHandler.shouldPreventReadReceipt(dialogId);
                MessagesStorage ms = MessagesStorage.getInstance(account);
                for (int si = 0, sn = spamIds.size(); si < sn; si++) {
                    int sid = spamIds.get(si);
                    // Always record suppressed mention IDs locally even when Ghost Read is OFF.
                    ColgramLocalReadStore.recordLocalMentionRead(
                            ApplicationLoader.applicationContext, account, dialogId, sid);
                    if (!userInitiated && ghostOn && !serverClearIds.contains(sid) && ms != null) {
                        try {
                            ms.markMentionMessageAsRead(dialogId, sid, dialogId);
                        } catch (Throwable tr) {
                            logAntiPingError("fetch_mark_local_mention", tr);
                        }
                    }
                }
                if (ms != null && effServerTotal > 0) {
                    int pageServerRemaining = Math.max(0, effServerTotal - nextCleared);
                    int pageLocalRemaining = Math.max(0, effServerTotal - nextCleared - nextLocallyRead);
                    int pageClamped = ColgramLocalReadStore.clampServerUnreadMentionsCount(
                            ApplicationLoader.applicationContext, account, dialogId,
                            pageServerRemaining, 0, pageLocalRemaining, true, false);
                    ms.resetMentionsCount(dialogId, 0, pageClamped);
                }
                List<Integer> idsToMarkServer = (ghostOn && !userInitiated) ? serverClearIds : spamIds;
                // CG82: When auto-clear is ON, clear spam @ badges on Telegram's server even under Ghost Online;
                // ConnectionsManager.colgramIsOnlineTriggeringRequest immediately restores offline status afterwards.
                if (!idsToMarkServer.isEmpty() && (userInitiated || autoClearOn)) {
                    markMessageIdsRead(account, dialogId, idsToMarkServer, userInitiated);
                }
            }

            if (res.messages.size() < 100 || minId == Integer.MAX_VALUE) {
                finishClearPings(account, dialogId, nextScanned, nextCleared, nextLeads, silent, userInitiated, false, effServerTotal, nextLocallyRead);
            } else {
                final int nextOffset = minId;
                AndroidUtilities.runOnUIThread(() ->
                        fetchMentionsPage(account, dialogId, peer, nextOffset, page + 1, nextScanned, nextCleared, nextLeads, silent, userInitiated, effServerTotal, nextLocallyRead), 250L);
            }
        });
    }

    private static void fetchMentionsPage(int account, long dialogId, TLRPC.InputPeer peer,
                                          int offsetId, int page, int totalScanned, int totalCleared, int totalLeads,
                                          boolean silent, boolean userInitiated, int knownServerCount) {
        fetchMentionsPage(account, dialogId, peer, offsetId, page, totalScanned, totalCleared, totalLeads,
                silent, userInitiated, knownServerCount, 0);
    }

    private static void finishClearPings(int account, long dialogId, int scanned, int cleared, int leads,
                                         boolean silent, boolean userInitiated, boolean truncated, int serverTotalCount,
                                         int locallyReadNonSpam) {
        AndroidUtilities.runOnUIThread(() -> {
            int serverRemaining = !truncated
                    ? Math.max(0, scanned - cleared)
                    : (serverTotalCount > 0 ? Math.max(0, serverTotalCount - cleared) : -1);
            int localRemaining = !truncated
                    ? Math.max(0, scanned - cleared - locallyReadNonSpam)
                    : (serverTotalCount > 0 ? Math.max(0, serverTotalCount - cleared - locallyReadNonSpam) : -1);
            if (localRemaining >= 0) {
                int clampedLocalRemaining = ColgramLocalReadStore.clampServerUnreadMentionsCount(
                        ApplicationLoader.applicationContext, account, dialogId,
                        Math.max(0, serverRemaining), 0, localRemaining, truncated, false);
                MessagesStorage ms = MessagesStorage.getInstance(account);
                if (ms != null) {
                    ms.resetMentionsCount(dialogId, 0, clampedLocalRemaining);
                }
            }
            boolean allCleared = !truncated && leads == 0 && locallyReadNonSpam == 0
                    && ((cleared >= scanned && scanned > 0) || (scanned == 0 && serverTotalCount > 0));
            if (allCleared) {
                ColgramShieldConfig.init(ApplicationLoader.applicationContext);
                boolean autoClearOn = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                        && !ColgramConfig.isMaxAnonymityEnabled();
                if (userInitiated || autoClearOn) {
                    ColgramGhostMode.runAllowingSpamMentionClear(() ->
                            MessagesController.getInstance(account).markMentionsAsRead(dialogId, 0));
                    clearServerUnreadMentions(account, dialogId);
                }
            } else if (!truncated && serverRemaining >= 0) {
                if (serverRemaining == 0) {
                    clearServerUnreadMentions(account, dialogId);
                } else {
                    recordServerUnreadMentions(account, dialogId, serverRemaining);
                }
            }
            if (!silent || cleared > 0) {
                ColgramUiKit.showHudBanner(
                        ApplicationLoader.applicationContext,
                        "Пинги проверены: " + scanned,
                        "Спам-пингов снято: " + cleared + (leads > 0 ? ", лидов сохранено: " + leads : ""),
                        R.drawable.outline_shield_check,
                        cleared > 0 ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_CYAN);
            }
        });
    }

    private static void finishClearPings(int account, long dialogId, int scanned, int cleared, int leads,
                                         boolean silent, boolean userInitiated, boolean truncated, int serverTotalCount) {
        finishClearPings(account, dialogId, scanned, cleared, leads, silent, userInitiated, truncated, serverTotalCount, 0);
    }

    private static void showPingDiagnostic(int account, long dialogId, MessageObject replyObj, String inlineArg) {
        String text = inlineArg;
        String pingKind = null;
        boolean viaBot = false;
        boolean visual = false;
        boolean hidden = false;
        boolean inlineUrlBtns = false;
        boolean fwdFromChannel = false;
        long senderId = 0L;
        ColgramSpamGuard.MentionAnalysis diagMa = null;
        int diagReplyState = ColgramSpamGuard.REPLY_NONE;
        if ((text == null || text.isEmpty()) && replyObj != null && replyObj.messageOwner != null) {
            TLRPC.Message m = replyObj.messageOwner;
            text = m.message == null ? "" : m.message;
            long selfId = UserConfig.getInstance(account).getClientUserId();
            String diagOwnUname = ownUsername(account);
            List<String> diagOwnUnames = collectOwnUsernames(account, diagOwnUname);
            List<ColgramSpamGuard.MentionTarget> targets = extractMentionTargets(m, diagOwnUnames);
            pingKind = classifyMessagePing(account, dialogId, m, selfId, diagOwnUname, ownLabels(account), targets);
            viaBot = m.via_bot_id != 0;
            visual = isVisualMedia(m);
            diagMa = ColgramSpamGuard.analyzeMentionEntities(text, targets);
            hidden = diagMa.isHardMassOrHidden;
            diagReplyState = resolveReplyToSelfState(account, dialogId, m, selfId);
            inlineUrlBtns = hasInlineUrlButtons(m);
            fwdFromChannel = isForwardedFromChannel(m);
            senderId = replyObj.getSenderId();
        }
        if (TextUtils.isEmpty(text) && !inlineUrlBtns) {
            showAlert("Диагностика (.пингдиаг)",
                    "Ответьте на сообщение командой `.пингдиаг` или передайте текст после команды.\n\n"
                            + "Последние RPC события для чата:\n"
                            + ColgramColemailerEngine.getInstance().formatRecentRpcForDialog(dialogId));
            return;
        }
        ColgramSpamGuard.SpamReport rep = ColgramSpamGuard.diagnose(
                text,
                replyObj != null && replyObj.messageOwner != null ? extractWebPageMetadata(replyObj.messageOwner) : "",
                pingKind, pingKind != null || replyObj == null, viaBot, visual, hidden,
                true, ownLabels(account), inlineUrlBtns, fwdFromChannel,
                replyObj != null && replyObj.messageOwner != null ? countCustomEmojiEntities(replyObj.messageOwner) : 0,
                replyObj != null && replyObj.messageOwner != null && hasAnyUrlEntity(replyObj.messageOwner),
                isDeletedSender(account, senderId),
                replyObj != null && replyObj.messageOwner != null ? extractEntityBackedHandles(replyObj.messageOwner) : Collections.emptyList(),
                0, senderId, dialogId,
                isBotSender(account, senderId),
                diagMa != null ? diagMa.distinctUserMentions : 0,
                diagMa != null ? diagMa.totalMentions : 0,
                diagReplyState);
        StringBuilder sb = new StringBuilder();
        sb.append("Скор: ").append(rep.score).append(" / ").append(ColgramSpamGuard.SPAM_THRESHOLD);
        sb.append(rep.isSpam ? " [СПАМ]" : (rep.isLead ? " [ЖИВОЙ ЛИД]" : " [ЧИСТО]")).append("\n");
        if (senderId != 0) sb.append("Отправитель ID: ").append(senderId).append("\n");
        if (pingKind != null) sb.append("Тип пинга: ").append(pingKind).append("\n");
        sb.append("Автопрочтение: ").append(rep.shouldAutoRead ? "да" : "нет").append("\n");
        if (!rep.obfuscationFlags.isEmpty()) {
            sb.append("Обфускация: ").append(rep.obfuscationFlags).append("\n");
        }
        sb.append("\nФакторы:\n");
        if (rep.factors.isEmpty()) sb.append("• (нет срабатываний)\n");
        else for (String f : rep.factors) sb.append("• ").append(f).append("\n");
        sb.append("\nRPC журнал:\n").append(ColgramColemailerEngine.getInstance().formatRecentRpcForDialog(dialogId));
        showAlert("Диагностика антиспама (.пингдиаг)", sb.toString());
    }

    private static void applyMuteAction(int account, long dialogId, long senderId, int msgId, String mode) {
        String normalized = ColgramColemailerEngine.normalizeMuteMode(mode);
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null) return;
        if (ColgramColemailerEngine.MUTE_SILENT.equals(normalized)) {
            if (senderId != 0L) {
                ColgramHookHandler.setNotificationsBlocked(account, senderId, true);
            }
            return;
        }
        if (ColgramColemailerEngine.MUTE_DELETE.equals(normalized)
                || ColgramColemailerEngine.MUTE_WARN.equals(normalized)
                || ColgramColemailerEngine.MUTE_BAN.equals(normalized)) {
            // Mark force-purged immediately before posting to UI thread so Anti-Delete never resurrects it.
            ColgramHookHandler.markForcePurged(dialogId, msgId);
            ArrayList<Integer> ids = new ArrayList<>(1);
            ids.add(msgId);
            AndroidUtilities.runOnUIThread(() -> {
                ColgramHookHandler.markForcePurged(dialogId, msgId);
                mc.deleteMessages(ids, null, null, dialogId, 0, true, 0);
                NotificationsController nc = NotificationsController.getInstance(account);
                if (nc != null) {
                    nc.removeNotificationsForDialog(dialogId);
                }
                if (ColgramColemailerEngine.MUTE_WARN.equals(normalized)) {
                    showToast("Спам-сообщение удалено", "Отправитель ID " + senderId);
                }
            });
        }
        if (ColgramColemailerEngine.MUTE_BAN.equals(normalized) && dialogId < 0) {
            TLRPC.Chat chat = mc.getChat(-dialogId);
            if (chat != null && ChatObject.canBlockUsers(chat)) {
                if (ChatObject.isChannel(chat)) {
                    TLRPC.TL_channels_editBanned banReq = new TLRPC.TL_channels_editBanned();
                    banReq.channel = mc.getInputChannel(-dialogId);
                    banReq.participant = mc.getInputPeer(senderId);
                    banReq.banned_rights = new TLRPC.TL_chatBannedRights();
                    banReq.banned_rights.view_messages = true;
                    banReq.banned_rights.until_date = 0;
                    ConnectionsManager.getInstance(account).sendRequest(banReq, null);
                } else {
                    TLRPC.User u = mc.getUser(senderId);
                    if (u != null) mc.deleteParticipantFromChat(-dialogId, u);
                }
            }
        }
    }

    private static void applyQuietMode(int account, long dialogId) {
        SharedPreferences prefs = MessagesController.getNotificationsSettings(account);
        String key = NotificationsController.getSharedPrefKey(dialogId, 0);
        int prevNotify2 = prefs.getInt("notify2_" + key, -1);
        int prevUntil = prefs.getInt("notifyuntil_" + key, 0);
        boolean prevSilent = prefs.getBoolean("silent_" + key, false);
        boolean prevPreviews = prefs.getBoolean("content_preview_" + key, true);
        String prevSoundTitle = prefs.getString("sound_" + key, null);
        String prevSoundPath = prefs.getString("sound_path_" + key, null);
        long prevSoundDocId = prefs.getLong("sound_document_id_" + key, 0L);

        ColgramColemailerEngine engine = ColgramColemailerEngine.getInstance();
        if (engine.getQuietSnapshot(dialogId) == null) {
            engine.saveQuietSnapshot(new ColgramColemailerEngine.QuietSnapshot(
                    dialogId, prevNotify2, prevUntil, prevSilent, prevPreviews,
                    prevSoundTitle, prevSoundPath, prevSoundDocId));
        }

        prefs.edit()
                .putInt("notify2_" + key, 2)
                .remove("notifyuntil_" + key)
                .putBoolean("silent_" + key, true)
                .putString("sound_path_" + key, "NoSound")
                .remove("sound_" + key)
                .remove("sound_document_id_" + key)
                .apply();

        MessagesStorage.getInstance(account).setDialogFlags(dialogId, 1L);
        TLRPC.Dialog dialog = MessagesController.getInstance(account).dialogs_dict.get(dialogId);
        if (dialog != null) {
            dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
            dialog.notify_settings.mute_until = Integer.MAX_VALUE;
            dialog.notify_settings.silent = true;
        }
        NotificationsController nc = NotificationsController.getInstance(account);
        nc.removeNotificationsForDialog(dialogId);
        nc.updateServerNotificationsSettings(dialogId, 0, true);
        showToast("Тихий режим (.тишина)", "Снимок настроек сохранён. Вернуть: `.тишина выкл`");
    }

    private static void restoreQuietMode(int account, long dialogId) {
        ColgramColemailerEngine.QuietSnapshot snap = ColgramColemailerEngine.getInstance().removeQuietSnapshot(dialogId);
        if (snap == null) {
            NotificationsController.getInstance(account).setDialogNotificationsSettings(
                    dialogId, 0, NotificationsController.SETTING_MUTE_UNMUTE);
            showToast("Уведомления включены", "Для этого чата снимок не найден — включён стандартный звук");
            return;
        }
        SharedPreferences prefs = MessagesController.getNotificationsSettings(account);
        String key = NotificationsController.getSharedPrefKey(dialogId, 0);
        SharedPreferences.Editor ed = prefs.edit();
        if (snap.prevNotifyType == -1) ed.remove("notify2_" + key);
        else ed.putInt("notify2_" + key, snap.prevNotifyType);
        if (snap.prevMuteUntil <= 0) ed.remove("notifyuntil_" + key);
        else ed.putInt("notifyuntil_" + key, snap.prevMuteUntil);
        ed.putBoolean("silent_" + key, snap.prevSilent);
        ed.putBoolean("content_preview_" + key, snap.prevShowPreviews);
        if (snap.prevSoundDocId != 0L) ed.putLong("sound_document_id_" + key, snap.prevSoundDocId);
        else ed.remove("sound_document_id_" + key);
        if (snap.prevSoundPath != null && !snap.prevSoundPath.isEmpty()) ed.putString("sound_path_" + key, snap.prevSoundPath);
        else ed.remove("sound_path_" + key);
        if (snap.prevSoundTitle != null && !snap.prevSoundTitle.isEmpty()) ed.putString("sound_" + key, snap.prevSoundTitle);
        else ed.remove("sound_" + key);
        ed.apply();

        long restoredFlags = (snap.prevNotifyType == 2 || snap.prevNotifyType == 3)
                ? (((long) snap.prevMuteUntil << 32) | 1L) : 0L;
        MessagesStorage.getInstance(account).setDialogFlags(dialogId, restoredFlags);
        TLRPC.Dialog dialog = MessagesController.getInstance(account).dialogs_dict.get(dialogId);
        if (dialog != null) {
            dialog.notify_settings = new TLRPC.TL_peerNotifySettings();
            dialog.notify_settings.mute_until = snap.prevMuteUntil;
            dialog.notify_settings.silent = snap.prevSilent;
        }
        NotificationsController.getInstance(account).updateServerNotificationsSettings(dialogId, 0, true);
        showToast("Тихий режим снят", "Восстановлены точные звук и уведомления чата");
    }

    private static void markMessageIdsRead(int account, long dialogId, List<Integer> ids) {
        markMessageIdsRead(account, dialogId, ids, false);
    }

    private static void markMessageIdsRead(int account, long dialogId, List<Integer> ids, boolean explicitUserAction) {
        markMessageIdsReadWithRetry(account, dialogId, ids, explicitUserAction, 0);
    }

    private static void markMessageIdsReadWithRetry(int account, long dialogId, List<Integer> ids,
                                                    boolean explicitUserAction, int attempt) {
        if (ids == null || ids.isEmpty() || dialogId == 0L) return;
        ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        boolean autoClearOn = ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                && !ColgramConfig.isMaxAnonymityEnabled();
        final boolean allowServerSend = explicitUserAction || autoClearOn;
        // Always persist suppressed mention IDs locally even when Ghost Read is OFF.
        for (int i = 0, n = ids.size(); i < n; i++) {
            Integer id = ids.get(i);
            if (id != null && id > 0) {
                ColgramLocalReadStore.recordLocalMentionRead(
                        ApplicationLoader.applicationContext, account, dialogId, id);
            }
        }
        if (!allowServerSend) {
            final MessagesStorage msLocal = MessagesStorage.getInstance(account);
            if (msLocal != null) {
                try {
                    for (int i = 0, n = ids.size(); i < n; i++) {
                        Integer id = ids.get(i);
                        if (id == null || id <= 0) continue;
                        msLocal.markMentionMessageAsRead(dialogId, id, dialogId);
                    }
                } catch (Throwable tr) {
                    logAntiPingError("mark_local_mention", tr);
                }
            }
            return;
        }
        final List<Integer> idsCopy = filterAndMarkRecentServerCleared(
                account, dialogId, ids, explicitUserAction || attempt > 0);
        if (idsCopy.isEmpty()) {
            return;
        }
        Runnable dispatch = () -> {
            MessagesController mc = MessagesController.getInstance(account);
            if (mc == null) {
                unmarkRecentServerCleared(account, dialogId, idsCopy);
                return;
            }
            TLRPC.Chat chat = dialogId < 0L ? resolveChatWithFallback(account, -dialogId) : null;
            TLRPC.InputChannel resolvedInputChannel = null;
            if (dialogId < 0L) {
                if (chat != null && ChatObject.isChannel(chat)) {
                    resolvedInputChannel = mc.getInputChannel(chat);
                    if (resolvedInputChannel == null || resolvedInputChannel instanceof TLRPC.TL_inputChannelEmpty
                            || (resolvedInputChannel instanceof TLRPC.TL_inputChannel && resolvedInputChannel.access_hash == 0L)) {
                        unmarkRecentServerCleared(account, dialogId, idsCopy);
                        scheduleMentionClearRetry(account, dialogId, idsCopy, explicitUserAction, attempt, "channel_access_hash_missing");
                        return;
                    }
                } else if (chat == null) {
                    unmarkRecentServerCleared(account, dialogId, idsCopy);
                    scheduleMentionClearRetry(account, dialogId, idsCopy, explicitUserAction, attempt, "chat_unresolved");
                    return;
                }
            }
            // Keep pending batch cleared only once target peer is resolved.
            final TLRPC.InputChannel inputChannel = resolvedInputChannel;
            final boolean isChannel = dialogId < 0L && chat != null && ChatObject.isChannel(chat);
            final boolean isBasicGroup = dialogId < 0L && chat != null && !isChannel;

            // Mark confirmed spam mention IDs locally; MessagesStorage.markMentionMessageAsRead guards SQLite decrement.
            final MessagesStorage ms = MessagesStorage.getInstance(account);
            if (ms != null) {
                try {
                    for (int i = 0, n = idsCopy.size(); i < n; i++) {
                        Integer id = idsCopy.get(i);
                        if (id == null || id <= 0) continue;
                        ms.markMentionMessageAsRead(dialogId, id, dialogId);
                    }
                } catch (Throwable tr) {
                    logAntiPingError("mark_local_mention", tr);
                }
            }

            // CG82: Chunk to <= 100 message IDs per readMessageContents RPC and allow under Ghost Online
            // when auto-clear is ON; ConnectionsManager immediately restores offline status after response.
            final List<List<Integer>> chunks = new ArrayList<>();
            for (int ci = 0, cn = idsCopy.size(); ci < cn; ci += MAX_READ_CONTENTS_CHUNK) {
                chunks.add(new ArrayList<>(idsCopy.subList(ci, Math.min(cn, ci + MAX_READ_CONTENTS_CHUNK))));
            }
            Runnable send = () -> {
                if (!explicitUserAction && (!ColgramShieldConfig.isAntiPingAutoClearServerMentionsEnabled()
                        || ColgramConfig.isMaxAnonymityEnabled())) {
                    unmarkRecentServerCleared(account, dialogId, idsCopy);
                    return;
                }
                for (int cIdx = 0; cIdx < chunks.size(); cIdx++) {
                    final List<Integer> chunk = chunks.get(cIdx);
                    final RequestDelegate chunkHandler = (response, error) -> {
                        if (error != null) {
                            unmarkRecentServerCleared(account, dialogId, chunk);
                            String errText = error.text == null ? "" : error.text.toUpperCase(Locale.ROOT);
                            logAntiPingDebug("readMessageContents failed did=" + dialogId + " err=" + errText + " ids=" + chunk.size());
                            ColgramColemailerEngine.getInstance().recordPingRpc(dialogId, "read_contents", false, errText);
                            if (errText.contains("FLOOD_WAIT")) {
                                onFloodWait(account, dialogId, error.text);
                                long waitSec = Math.max(2L, Math.min(120L, ColgramColemailerEngine.parseFloodWaitSeconds(error.text)));
                                scheduleMentionClearRetryDelay(account, dialogId, chunk, explicitUserAction, attempt, waitSec * 1000L, errText);
                                return;
                            }
                            if (errText.contains("CHANNEL_INVALID") || errText.contains("MSG_ID_INVALID") || errText.contains("PEER_ID_INVALID")) {
                                fallbackReadMentionsIfAllowed(account, dialogId, explicitUserAction, errText);
                                return;
                            }
                            scheduleMentionClearRetry(account, dialogId, chunk, explicitUserAction, attempt, errText);
                            return;
                        }
                        decrementServerUnreadMentions(account, dialogId, chunk.size());
                        // CG84: Remove server-cleared spam mention IDs from local read store so
                        // subsequent genuine human @ mentions are never double-subtracted.
                        try {
                            org.colgram.core.ColgramLocalReadStore.removeLocalMentionReadIds(
                                    ApplicationLoader.applicationContext, account, dialogId, chunk);
                        } catch (Throwable ignored) {}
                        ColgramColemailerEngine.getInstance().recordPingRpc(dialogId, "read_contents", true, "ids=" + chunk.size());
                        // CG68: Advance account PTS immediately so next outgoing send does not trigger a PTS hole ("Updating").
                        if (response instanceof TLRPC.TL_messages_affectedMessages) {
                            final TLRPC.TL_messages_affectedMessages am = (TLRPC.TL_messages_affectedMessages) response;
                            if (am.pts > 0) {
                                Utilities.stageQueue.postRunnable(() -> {
                                    MessagesController colgramMc = MessagesController.getInstance(account);
                                    if (colgramMc != null) colgramMc.processNewDifferenceParams(-1, am.pts, -1, am.pts_count);
                                });
                            }
                        }
                    };
                    if (isChannel && inputChannel != null) {
                        TLRPC.TL_channels_readMessageContents req = new TLRPC.TL_channels_readMessageContents();
                        req.channel = inputChannel;
                        req.id.addAll(chunk);
                        ConnectionsManager.getInstance(account).sendRequest(req, chunkHandler);
                    } else if (isBasicGroup || dialogId > 0L) {
                        TLRPC.TL_messages_readMessageContents req = new TLRPC.TL_messages_readMessageContents();
                        req.id.addAll(chunk);
                        ConnectionsManager.getInstance(account).sendRequest(req, chunkHandler);
                    }
                }
            };
            ColgramGhostMode.runAllowingSpamMentionClear(send);
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() && dialogId < 0L) {
            MessagesController mc = MessagesController.getInstance(account);
            TLRPC.Chat cached = mc != null ? mc.getChat(-dialogId) : null;
            if (cached == null || cached.min || (ChatObject.isChannel(cached) && cached.access_hash == 0L)) {
                mentionClearExecutor.execute(dispatch);
                return;
            }
        }
        dispatch.run();
    }

    private static void scheduleMentionClearRetry(int account, long dialogId, List<Integer> ids,
                                                  boolean explicitUserAction, int attempt, String reason) {
        long delayMs = MENTION_CLEAR_RETRY_BASE_MS * (1L << Math.min(Math.max(0, attempt), 4));
        scheduleMentionClearRetryDelay(account, dialogId, ids, explicitUserAction, attempt, delayMs, reason);
    }

    private static void scheduleMentionClearRetryDelay(int account, long dialogId, List<Integer> ids,
                                                       boolean explicitUserAction, int attempt, long delayMs, String reason) {
        int nextAttempt = attempt + 1;
        if (attempt >= MAX_MENTION_CLEAR_RETRIES) {
            logAntiPingDebug("mention clear retries exhausted did=" + dialogId + " reason=" + reason);
            fallbackReadMentionsIfAllowed(account, dialogId, explicitUserAction, reason);
            return;
        }
        final String key = account + ":" + dialogId;
        final long boundedDelay = Math.max(500L, Math.min(delayMs, 120_000L));
        synchronized (mentionBatchLock) {
            if (pendingMentionRetryIds.size() >= MAX_BOUNDED_AUX_ENTRIES && !pendingMentionRetryIds.containsKey(key)) {
                return;
            }
            java.util.LinkedHashSet<Integer> merged = pendingMentionRetryIds.get(key);
            if (merged == null) {
                merged = new java.util.LinkedHashSet<>();
                pendingMentionRetryIds.put(key, merged);
            }
            for (int i = 0, n = ids.size(); i < n && merged.size() < MAX_MENTION_BATCH_PER_DIALOG; i++) {
                Integer id = ids.get(i);
                if (id != null && id > 0) merged.add(id);
            }
            Integer prevAttempt = pendingMentionRetryAttempts.get(key);
            int effAttempt = (prevAttempt == null) ? nextAttempt : Math.max(prevAttempt, nextAttempt);
            pendingMentionRetryAttempts.put(key, effAttempt);
            ScheduledFuture<?> existing = pendingMentionRetryFutures.get(key);
            if (existing != null && !existing.isDone()) {
                logAntiPingDebug("coalesced mention clear retry did=" + dialogId + " queued=" + merged.size() + " reason=" + reason);
                return;
            }
            logAntiPingDebug("retrying mention clear did=" + dialogId + " attempt=" + effAttempt
                    + " delayMs=" + boundedDelay + " queued=" + merged.size() + " reason=" + reason);
            ScheduledFuture<?> future = mentionClearExecutor.schedule(() -> {
                List<Integer> retryBatch;
                int runAttempt;
                synchronized (mentionBatchLock) {
                    pendingMentionRetryFutures.remove(key);
                    java.util.LinkedHashSet<Integer> set = pendingMentionRetryIds.remove(key);
                    Integer storedAttempt = pendingMentionRetryAttempts.remove(key);
                    if (set == null || set.isEmpty()) {
                        return;
                    }
                    retryBatch = new ArrayList<>(set);
                    runAttempt = storedAttempt == null ? nextAttempt : storedAttempt;
                }
                markMessageIdsReadWithRetry(account, dialogId, retryBatch, explicitUserAction, runAttempt);
            }, boundedDelay, TimeUnit.MILLISECONDS);
            pendingMentionRetryFutures.put(key, future);
        }
    }

    private static void fallbackReadMentionsIfAllowed(int account, long dialogId, boolean explicitUserAction, String reason) {
        // NEVER auto-fire whole-dialog TL_messages_readMentions without explicit user action:
        // it wipes genuine human mentions and leads across the whole dialog and bypasses Ghost Read.
        if (dialogId >= 0L || !explicitUserAction) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                MessagesController mc = MessagesController.getInstance(account);
                if (mc == null) return;
                TLRPC.InputPeer peer = mc.getInputPeer(dialogId);
                if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) return;
                logAntiPingDebug("explicit fallback TL_messages_readMentions did=" + dialogId + " reason=" + reason);
                ColgramGhostMode.runAllowingSpamMentionClear(() -> {
                    TLRPC.TL_messages_readMentions rm = new TLRPC.TL_messages_readMentions();
                    rm.peer = peer;
                    ConnectionsManager.getInstance(account).sendRequest(rm, (res, err) -> {
                        if (err != null) {
                            logAntiPingDebug("fallback readMentions failed did=" + dialogId + " err=" + err.text);
                        } else {
                            // CG68: Propagate affectedHistory PTS to avoid instant Updating on next send.
                            if (res instanceof TLRPC.TL_messages_affectedHistory) {
                                final TLRPC.TL_messages_affectedHistory ah = (TLRPC.TL_messages_affectedHistory) res;
                                if (ah.pts > 0) {
                                    Utilities.stageQueue.postRunnable(() -> mc.processNewDifferenceParams(-1, ah.pts, -1, ah.pts_count));
                                }
                            }
                            mc.getMessagesStorage().resetMentionsCount(dialogId, 0, 0);
                        }
                    });
                });
            } catch (Throwable tr) {
                logAntiPingError("fallback_read_mentions", tr);
            }
        });
    }

    private static void saveLeadCopyToSavedMessages(int account, long fromDialogId,
                                                    TLRPC.Message msg, ColgramSpamGuard.SpamReport report) {
        if (!ColgramConfig.isSaveLeadsEnabled()) return;
        if (msg == null || msg.id <= 0 || msg.out || msg.noforwards) return;
        // Strictly allow forwarding verified group pings ONLY — never 1-on-1 DMs, Saved Messages,
        // Secret Chats, folders, or Telegram service chats.
        if (fromDialogId >= 0L || DialogObject.isEncryptedDialog(fromDialogId)
                || DialogObject.isFolderDialogId(fromDialogId)
                || ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(fromDialogId)) {
            return;
        }
        long selfId = UserConfig.getInstance(account).getClientUserId();
        if (selfId == 0L || fromDialogId == selfId) return;
        MessagesController mc = MessagesController.getInstance(account);
        if (mc == null || mc.isPeerNoForwards(fromDialogId)) return;
        TLRPC.InputPeer fromPeer = mc.getInputPeer(fromDialogId);
        TLRPC.InputPeer selfPeer = mc.getInputPeer(selfId);
        if (fromPeer == null || selfPeer == null
                || fromPeer instanceof TLRPC.TL_inputPeerEmpty
                || fromPeer instanceof TLRPC.TL_inputPeerSelf
                || selfPeer instanceof TLRPC.TL_inputPeerEmpty) {
            return;
        }

        TLRPC.TL_messages_forwardMessages fwd = new TLRPC.TL_messages_forwardMessages();
        fwd.from_peer = fromPeer;
        fwd.to_peer = selfPeer;
        fwd.id.add(msg.id);
        fwd.random_id.add(Utilities.random.nextLong());
        fwd.silent = true;
        ConnectionsManager.getInstance(account).sendRequest(fwd, null);
    }

    private static void handleGatekeeperMessage(int account, long dialogId, TLRPC.Message msg) {
        if (!(msg.reply_markup instanceof TLRPC.TL_replyInlineMarkup)) return;
        TLRPC.TL_replyInlineMarkup markup = (TLRPC.TL_replyInlineMarkup) msg.reply_markup;
        if (markup.rows == null || markup.rows.isEmpty()) return;
        List<String> links = new ArrayList<>(ColgramColemailerEngine.extractChannelLinks(msg.message));
        TL_keyboard.KeyboardInlineButton verifyBtn = null;

        for (TL_keyboard.KeyboardInlineButtonRow row : markup.rows) {
            if (row == null || row.buttons == null) continue;
            for (TL_keyboard.KeyboardInlineButton btn : row.buttons) {
                if (btn == null) continue;
                String label = btn.text == null ? "" : btn.text;
                String rawUrl = btn.type instanceof TL_keyboard.TL_inlineButtonTypeUrl
                        ? ((TL_keyboard.TL_inlineButtonTypeUrl) btn.type).url : null;
                String url = rawUrl != null ? rawUrl : "";
                byte[] rawCb = btn.type instanceof TL_keyboard.TL_inlineButtonTypeCallback
                        ? ((TL_keyboard.TL_inlineButtonTypeCallback) btn.type).data : null;
                String cb = rawCb != null ? new String(rawCb, StandardCharsets.UTF_8) : "";
                if (ColgramColemailerEngine.isUnsafeButton(label, url, cb)) continue;
                if (!url.isEmpty() && (ColgramColemailerEngine.isSubscribeButton(label) || url.contains("t.me/"))) {
                    links.addAll(ColgramColemailerEngine.extractChannelLinks(url));
                }
                if (verifyBtn == null && ColgramColemailerEngine.isVerifyButton(label)
                        && btn.type instanceof TL_keyboard.TL_inlineButtonTypeCallback
                        && !((TL_keyboard.TL_inlineButtonTypeCallback) btn.type).requires_password) {
                    verifyBtn = btn;
                }
            }
        }

        int joined = 0;
        for (String target : new LinkedHashSet<>(links)) {
            if (joined >= 2) break;
            joined++;
            joinSafeTarget(account, target);
        }
        if (verifyBtn != null && verifyBtn.type instanceof TL_keyboard.TL_inlineButtonTypeCallback) {
            final byte[] cbData = ((TL_keyboard.TL_inlineButtonTypeCallback) verifyBtn.type).data;
            AndroidUtilities.runOnUIThread(() -> {
                TLRPC.TL_messages_getBotCallbackAnswer req = new TLRPC.TL_messages_getBotCallbackAnswer();
                req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
                req.msg_id = msg.id;
                req.game = false;
                if (cbData != null) {
                    req.flags |= 1;
                    req.data = cbData;
                }
                ConnectionsManager.getInstance(account).sendRequest(req, null);
                markActiveGatekeeperDialog(accountKey(account, dialogId));
            }, joined > 0 ? 1500L : 400L);
        }
    }

    private static void joinSafeTarget(int account, String target) {
        if (TextUtils.isEmpty(target)) return;
        MessagesController mc = MessagesController.getInstance(account);
        if (target.startsWith("+")) {
            TLRPC.TL_messages_importChatInvite req = new TLRPC.TL_messages_importChatInvite();
            req.hash = target.substring(1);
            ConnectionsManager.getInstance(account).sendRequest(req, null);
        } else {
            TLRPC.TL_contacts_resolveUsername res = new TLRPC.TL_contacts_resolveUsername();
            res.username = target.replace("@", "");
            ConnectionsManager.getInstance(account).sendRequest(res, (response, error) -> {
                if (error == null && response instanceof TLRPC.TL_contacts_resolvedPeer) {
                    TLRPC.TL_contacts_resolvedPeer rp = (TLRPC.TL_contacts_resolvedPeer) response;
                    mc.putUsers(rp.users, true);
                    mc.putChats(rp.chats, true);
                    for (TLRPC.Chat c : rp.chats) {
                        if (c != null && ChatObject.isChannel(c) && c.left) {
                            TLRPC.TL_channels_joinChannel join = new TLRPC.TL_channels_joinChannel();
                            join.channel = mc.getInputChannel(c);
                            ConnectionsManager.getInstance(account).sendRequest(join, null);
                            break;
                        }
                    }
                }
            });
        }
    }

    private static List<ColgramSpamGuard.MentionTarget> extractMentionTargetsFromList(List<TLRPC.MessageEntity> entities) {
        return extractMentionTargetsFromList(entities, Collections.emptyList());
    }

    private static List<ColgramSpamGuard.MentionTarget> extractMentionTargetsFromList(List<TLRPC.MessageEntity> entities,
                                                                                      Collection<String> ownUsernames) {
        if (entities == null || entities.isEmpty()) return Collections.emptyList();
        List<ColgramSpamGuard.MentionTarget> out = new ArrayList<>();
        for (TLRPC.MessageEntity ent : entities) {
            if (ent == null) continue;
            if (ent instanceof TLRPC.TL_messageEntityMentionName) {
                out.add(new ColgramSpamGuard.MentionTarget(
                        ((TLRPC.TL_messageEntityMentionName) ent).user_id, "", ent.offset, ent.length));
            } else if (ent instanceof TLRPC.TL_inputMessageEntityMentionName) {
                TLRPC.InputUser iu = ((TLRPC.TL_inputMessageEntityMentionName) ent).user_id;
                long uid = iu != null ? iu.user_id : 0L;
                if (uid != 0L) {
                    out.add(new ColgramSpamGuard.MentionTarget(uid, "", ent.offset, ent.length));
                }
            } else if (ent instanceof TLRPC.TL_messageEntityTextUrl) {
                String url = ((TLRPC.TL_messageEntityTextUrl) ent).url;
                if (ColgramSpamGuard.isUserMentionUrl(url)
                        || ColgramSpamGuard.isSelfDomainUrl(url, ownUsernames)) {
                    out.add(new ColgramSpamGuard.MentionTarget(0L, url, ent.offset, ent.length));
                }
            } else if (ent instanceof TLRPC.TL_messageEntityMention) {
                out.add(new ColgramSpamGuard.MentionTarget(0L, "", ent.offset, ent.length));
            }
        }
        return out;
    }

    private static List<ColgramSpamGuard.MentionTarget> extractMentionTargets(TLRPC.Message msg) {
        return extractMentionTargets(msg, Collections.emptyList());
    }

    private static List<ColgramSpamGuard.MentionTarget> extractMentionTargets(TLRPC.Message msg,
                                                                              Collection<String> ownUsernames) {
        if (msg == null || msg.entities == null || msg.entities.isEmpty()) return Collections.emptyList();
        return extractMentionTargetsFromList(msg.entities, ownUsernames);
    }

    private static boolean hasStealthQuoteMention(TLRPC.Message msg, long selfId, List<String> own) {
        return hasStealthQuoteMention(msg, selfId, own, Collections.emptyList());
    }

    private static boolean hasStealthQuoteMention(TLRPC.Message msg, long selfId, List<String> own,
                                                  Collection<String> ownUsernames) {
        if (msg == null || msg.reply_to == null
                || msg.reply_to.quote_entities == null || msg.reply_to.quote_entities.isEmpty()) {
            return false;
        }
        List<ColgramSpamGuard.MentionTarget> quoteTargets =
                extractMentionTargetsFromList(msg.reply_to.quote_entities, ownUsernames);
        if (quoteTargets.isEmpty()) return false;
        String qText = msg.reply_to.quote_text == null ? "" : msg.reply_to.quote_text;
        return ColgramSpamGuard.PING_STEALTH.equals(
                ColgramSpamGuard.classifyEntityPing(qText, quoteTargets, selfId, own, ownUsernames));
    }

    private static int resolveReplyToSelfState(int account, long dialogId, TLRPC.Message msg, long selfId) {
        if (msg == null || msg.reply_to == null || msg.reply_to.reply_to_msg_id == 0) {
            return ColgramSpamGuard.REPLY_NONE;
        }
        boolean isTopicRootReply = msg.reply_to.forum_topic
                && msg.reply_to.reply_to_msg_id == msg.reply_to.reply_to_top_id
                && msg.reply_to.reply_to_top_id != 0;
        if (isTopicRootReply) {
            return ColgramSpamGuard.REPLY_TO_OTHER;
        }
        // Check cross-chat quotes BEFORE replyMessage / reply_from so quotes from another chat never grant PING_REPLY immunity.
        if (msg.reply_to.reply_to_peer_id != null) {
            long replyPeer = MessageObject.getPeerId(msg.reply_to.reply_to_peer_id);
            if (replyPeer != 0L && dialogId != 0L && replyPeer != dialogId) {
                return ColgramSpamGuard.REPLY_TO_OTHER;
            }
        }
        if (msg.replyMessage != null) {
            if (msg.replyMessage.out) {
                return ColgramSpamGuard.REPLY_TO_SELF;
            }
            if (msg.replyMessage.from_id != null) {
                long replyAuthor = MessageObject.getPeerId(msg.replyMessage.from_id);
                return (selfId != 0L && replyAuthor == selfId)
                        ? ColgramSpamGuard.REPLY_TO_SELF
                        : ColgramSpamGuard.REPLY_TO_OTHER;
            }
        }
        if (msg.reply_to.reply_from != null && msg.reply_to.reply_from.from_id != null) {
            long quoteAuthor = MessageObject.getPeerId(msg.reply_to.reply_from.from_id);
            return (selfId != 0L && quoteAuthor == selfId)
                    ? ColgramSpamGuard.REPLY_TO_SELF
                    : ColgramSpamGuard.REPLY_TO_OTHER;
        }
        if (dialogId != 0L && msg.reply_to.reply_to_msg_id > 0 && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            try {
                MessagesStorage ms = MessagesStorage.getInstance(account);
                if (ms != null) {
                    int dbState = ms.colgramLookupReplyIsSelfState(dialogId, msg.reply_to.reply_to_msg_id);
                    if (dbState > 0) return ColgramSpamGuard.REPLY_TO_SELF;
                    if (dbState < 0) return ColgramSpamGuard.REPLY_TO_OTHER;
                }
            } catch (Throwable ignored) {}
        }
        return ColgramSpamGuard.REPLY_UNCACHED_SAME_CHAT;
    }

    private static String classifyMessagePing(TLRPC.Message msg, long selfId, String ownUsername,
                                              List<String> own, List<ColgramSpamGuard.MentionTarget> targets) {
        long did = msg != null ? MessageObject.getDialogId(msg) : 0L;
        return classifyMessagePing(UserConfig.selectedAccount, did, msg, selfId, ownUsername, own, targets);
    }

    private static String classifyMessagePing(int account, TLRPC.Message msg, long selfId, String ownUsername,
                                              List<String> own, List<ColgramSpamGuard.MentionTarget> targets) {
        long did = msg != null ? MessageObject.getDialogId(msg) : 0L;
        return classifyMessagePing(account, did, msg, selfId, ownUsername, own, targets);
    }

    private static boolean hasStealthOverlapEntity(TLRPC.Message msg, long selfId) {
        return hasStealthOverlapEntity(msg, selfId, Collections.emptyList(), msg != null ? msg.message : "");
    }

    private static boolean hasStealthOverlapEntity(TLRPC.Message msg, long selfId,
                                                   Collection<String> ownUsernames, String text) {
        if (msg == null || msg.entities == null || msg.entities.size() < 2) return false;
        String safeText = text == null ? "" : text;
        for (int i = 0, n = msg.entities.size(); i < n; i++) {
            TLRPC.MessageEntity a = msg.entities.get(i);
            if (a == null || a.length <= 0) continue;
            boolean targetsSelf = false;
            if (a instanceof TLRPC.TL_messageEntityMentionName) {
                targetsSelf = selfId != 0L && ((TLRPC.TL_messageEntityMentionName) a).user_id == selfId;
            } else if (a instanceof TLRPC.TL_inputMessageEntityMentionName) {
                TLRPC.InputUser iu = ((TLRPC.TL_inputMessageEntityMentionName) a).user_id;
                targetsSelf = selfId != 0L && iu != null && iu.user_id == selfId;
            } else if (a instanceof TLRPC.TL_messageEntityTextUrl) {
                String url = ((TLRPC.TL_messageEntityTextUrl) a).url;
                targetsSelf = (selfId != 0L && ColgramSpamGuard.extractUserIdFromUrl(url) == selfId)
                        || ColgramSpamGuard.isSelfDomainUrl(url, ownUsernames);
            } else if (a instanceof TLRPC.TL_messageEntityMention && ownUsernames != null && !ownUsernames.isEmpty()) {
                String slice = ColgramSpamGuard.utf16Slice(safeText, a.offset, a.length);
                targetsSelf = ColgramSpamGuard.hasVisibleSelfUsername(slice, ownUsernames);
            }
            if (!targetsSelf) continue;
            int aStart = a.offset;
            int aEnd = a.offset + a.length;
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                TLRPC.MessageEntity b = msg.entities.get(j);
                if (b == null || b.length <= 0) continue;
                if (b instanceof TLRPC.TL_messageEntityCustomEmoji
                        || b instanceof TLRPC.TL_messageEntitySpoiler
                        || (b instanceof TLRPC.TL_messageEntityBlockquote && b.collapsed)) {
                    if (aStart < b.offset + b.length && aEnd > b.offset) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String classifyMessagePing(int account, long dialogId, TLRPC.Message msg, long selfId,
                                              String ownUsername, List<String> own,
                                              List<ColgramSpamGuard.MentionTarget> targets) {
        if (msg == null) return null;
        String txt = msg.message == null ? "" : msg.message;
        List<String> ownUnames = collectOwnUsernames(account, ownUsername);
        if (hasStealthQuoteMention(msg, selfId, own, ownUnames)
                || hasStealthOverlapEntity(msg, selfId, ownUnames, txt)) {
            return ColgramSpamGuard.PING_STEALTH;
        }
        int replyState = resolveReplyToSelfState(account, dialogId, msg, selfId);
        return ColgramSpamGuard.classifyGroupMention(
                txt, targets, msg.mentioned, replyState, selfId, ownUnames, own);
    }

    private static List<String> collectOwnUsernames(int account, String primaryUsername) {
        List<String> out = new ArrayList<>();
        if (!TextUtils.isEmpty(primaryUsername)) {
            out.add(primaryUsername);
        }
        TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        if (self != null) {
            if (!TextUtils.isEmpty(self.username) && !out.contains(self.username)) {
                out.add(self.username);
            }
            if (self.usernames != null) {
                for (int i = 0; i < self.usernames.size(); i++) {
                    TLRPC.TL_username u = self.usernames.get(i);
                    if (u != null && u.active && !TextUtils.isEmpty(u.username) && !out.contains(u.username)) {
                        out.add(u.username);
                    }
                }
            }
        }
        return out;
    }

    /** Records finished download into storage cap accounting (lazy: zero eager per-photo WebP transcoding). */
    public static void onMediaDownloadedForShadowAndCap(int account, File file, Object parentObject) {
        if (file == null || !file.isFile()) return;
        ColgramHookHandler.notifyMediaFileLoaded(file);
    }

    /** Enforces malware/huge auto-download shield at MessagesStorage queue gate. */
    public static boolean isStorageAutoDownloadBlocked(int account, TLRPC.Message msg) {
        if (msg == null || msg.media == null) return false;
        try {
            ColgramShieldConfig.init(ApplicationLoader.applicationContext);
            if (!ColgramShieldConfig.isMalwareDownloadShieldEnabled()
                    && !ColgramShieldConfig.isStorageCapEnabled()) {
                return false;
            }
            TLRPC.Document doc = MessageObject.getDocument(msg);
            if (doc == null) return false;
            String name = FileLoader.getDocumentFileName(doc);
            boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
            long capBytes = ColgramShieldConfig.isStorageCapEnabled()
                    ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            long did = MessageObject.getDialogId(msg);
            boolean pmOrSmall = did > 0L
                    || org.colgram.core.ColgramHookHandler.isEncryptedDialogId(did)
                    || (msg.peer_id instanceof TLRPC.TL_peerChat);
            boolean ttl = msg.ttl > 0 || (msg.media != null && msg.media.ttl_seconds > 0);
            boolean antiDelPreserve = ColgramConfig.isAntiDeleteEnabled()
                    && org.colgram.core.ColgramTrafficSaver.isPreserveAntiDeleteMedia(ApplicationLoader.applicationContext)
                    && (pmOrSmall || ttl || ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled());
            if (antiDelPreserve) {
                if (ColgramShieldConfig.isMalwareDownloadShieldEnabled()
                        && ColgramFileSafetyPolicy.assess(name, doc.mime_type, doc.size, isWifi, 150, 150, 0L, true).isDangerousType) {
                    return true;
                }
                int maxMb = ColgramConfig.getAntiDeleteMaxMediaMb();
                if (maxMb <= 0) {
                    return false;
                }
                long maxBytes = maxMb * 1024L * 1024L;
                return doc.size > 0L && doc.size > maxBytes;
            }
            return ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, doc.mime_type, doc.size, isWifi, capBytes);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isUsernameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    private static String ownUsername(int account) {
        TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        if (self == null) return "";
        String uname = UserObject.getPublicUsername(self);
        return TextUtils.isEmpty(uname) ? "" : uname;
    }

    private static final class CachedOwnLabels {
        final long selfId;
        final String publicUsername;
        final String firstName;
        final String lastName;
        final int usernamesSize;
        final List<String> labels;

        CachedOwnLabels(long selfId, String publicUsername, String firstName, String lastName,
                        int usernamesSize, List<String> labels) {
            this.selfId = selfId;
            this.publicUsername = publicUsername;
            this.firstName = firstName;
            this.lastName = lastName;
            this.usernamesSize = usernamesSize;
            this.labels = labels;
        }
    }

    private static final CachedOwnLabels[] cachedOwnLabelsByAccount = new CachedOwnLabels[8];

    private static List<String> ownLabels(int account) {
        TLRPC.User self = UserConfig.getInstance(account).getCurrentUser();
        if (self == null) return Collections.emptyList();
        String uname = UserObject.getPublicUsername(self);
        String safeUname = uname == null ? "" : uname;
        String safeFirst = self.first_name == null ? "" : self.first_name;
        String safeLast = self.last_name == null ? "" : self.last_name;
        int unamesSize = self.usernames == null ? 0 : self.usernames.size();
        if (account >= 0 && account < cachedOwnLabelsByAccount.length) {
            CachedOwnLabels cached = cachedOwnLabelsByAccount[account];
            if (cached != null
                    && cached.selfId == self.id
                    && cached.usernamesSize == unamesSize
                    && cached.publicUsername.equals(safeUname)
                    && cached.firstName.equals(safeFirst)
                    && cached.lastName.equals(safeLast)) {
                return cached.labels;
            }
        }
        List<String> out = new ArrayList<>();
        if (!TextUtils.isEmpty(safeUname)) out.add(safeUname);
        if (self.usernames != null) {
            for (int i = 0; i < self.usernames.size(); i++) {
                TLRPC.TL_username u = self.usernames.get(i);
                if (u != null && u.active && !TextUtils.isEmpty(u.username) && !out.contains(u.username)) {
                    out.add(u.username);
                }
            }
        }
        if (!TextUtils.isEmpty(safeFirst)) out.add(safeFirst);
        if (!TextUtils.isEmpty(safeLast)) out.add(safeLast);
        List<String> immutable = out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
        if (account >= 0 && account < cachedOwnLabelsByAccount.length) {
            cachedOwnLabelsByAccount[account] = new CachedOwnLabels(
                    self.id, safeUname, safeFirst, safeLast, unamesSize, immutable);
        }
        return immutable;
    }

    private static boolean isUserContact(int account, long userId) {
        if (userId <= 0L) return false;
        ContactsController cc = ContactsController.getInstance(account);
        if (cc != null && cc.isContact(userId)) {
            return true;
        }
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.User u = mc != null ? mc.getUser(userId) : null;
        return u != null && (u.contact || u.mutual_contact);
    }

    private static boolean isVisualMedia(TLRPC.Message msg) {
        return msg.media instanceof TLRPC.TL_messageMediaPhoto || msg.media instanceof TLRPC.TL_messageMediaDocument;
    }

    private static boolean hasInlineUrlButtons(TLRPC.Message msg) {
        if (msg == null || !(msg.reply_markup instanceof TLRPC.TL_replyInlineMarkup)) return false;
        TLRPC.TL_replyInlineMarkup markup = (TLRPC.TL_replyInlineMarkup) msg.reply_markup;
        if (markup.rows == null || markup.rows.isEmpty()) return false;
        for (TL_keyboard.KeyboardInlineButtonRow row : markup.rows) {
            if (row == null || row.buttons == null) continue;
            for (TL_keyboard.KeyboardInlineButton btn : row.buttons) {
                if (btn == null || btn.type == null) continue;
                if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeUrl) {
                    if (!TextUtils.isEmpty(((TL_keyboard.TL_inlineButtonTypeUrl) btn.type).url)) return true;
                } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeWebView) {
                    if (!TextUtils.isEmpty(((TL_keyboard.TL_inlineButtonTypeWebView) btn.type).url)) return true;
                } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeUrlAuth) {
                    if (!TextUtils.isEmpty(((TL_keyboard.TL_inlineButtonTypeUrlAuth) btn.type).url)) return true;
                } else if (btn.type instanceof TL_keyboard.TL_inlineButtonTypeSwitchInline) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isForwardedFromChannel(TLRPC.Message msg) {
        if (msg == null || msg.fwd_from == null) return false;
        if (msg.fwd_from.channel_post != 0) return true;
        return msg.fwd_from.from_id != null && msg.fwd_from.from_id.channel_id != 0;
    }

    private static String toBotApiChatId(int account, long dialogId) {
        Boolean isChannelHint = null;
        if (dialogId < 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
            if (chat != null) {
                isChannelHint = ChatObject.isChannel(chat);
            }
        }
        long[] resolved = ColgramBotChatIdPolicy.resolveChatIds(dialogId, isChannelHint);
        long chosen = resolved != null && resolved.length > 0 ? resolved[0] : dialogId;
        return Long.toString(chosen);
    }

    private static String modeTitle(int mode) {
        if (mode == ColgramColemailerEngine.MODE_COUNTER) return "По сообщениям";
        if (mode == ColgramColemailerEngine.MODE_HYBRID) return "Гибрид";
        return "Интервал";
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    public static void showToast(String title, String subtitle) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BaseFragment frag = LaunchActivity.getLastFragment();
                BulletinFactory bf = (frag != null && frag.getParentActivity() != null && frag.getVisibleDialog() == null)
                        ? BulletinFactory.of(frag) : BulletinFactory.global();
                if (bf != null) {
                    bf.createSimpleBulletin(title, subtitle).show();
                }
            } catch (Throwable ignored) {}
        });
    }

    public static void showAlert(String title, String body) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BaseFragment frag = LaunchActivity.getLastFragment();
                if (frag == null || frag.getParentActivity() == null) {
                    showToast(title, body);
                    return;
                }
                ColgramUiKit.showInfoSheet(
                        frag.getParentActivity(),
                        frag.getResourceProvider(),
                        R.drawable.msg_info,
                        title,
                        body,
                        "Копировать",
                        () -> {
                            AndroidUtilities.addToClipboard(body);
                            ColgramUiKit.showNotice(frag, R.drawable.msg_copy, "Скопировано", false);
                        },
                        "OK",
                        null,
                        true
                );
            } catch (Throwable ignored) {}
        });
    }
}
