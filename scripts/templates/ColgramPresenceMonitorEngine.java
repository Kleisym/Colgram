package org.telegram.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import org.colgram.core.ColgramNotificationCenter;
import org.colgram.core.ColgramObservedPresenceStore;
import org.colgram.core.ColgramPowerGuard;
import org.colgram.core.ColgramPresenceWatchlistStore;
import org.colgram.core.ColgramSessionHygiene;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;

import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Foreground-only VIP presence refresh engine & passive signal dispatcher.
 *
 * <p>Zero extra threads, zero wakelocks, zero background wakeups: driven strictly by
 * {@code MessagesController.updateTimerProc()} while the app is visible and screen-on.
 * Packs all up to 25 VIP contacts into ONE coalesced {@code TL_users_getUsers} RPC.</p>
 */
public final class ColgramPresenceMonitorEngine {

    private static final long UI_RELATIVE_TICK_MS = 30_000L;
    private static final long POLL_FOCUSED_VIP_MS = 45_000L;
    private static final long POLL_FG_COOL_MS = 90_000L;
    private static final long POLL_FG_ECO_MS = 180_000L;
    private static final long MANUAL_REFRESH_COOLDOWN_MS = 10_000L;
    private static final long STARTUP_BACKFILL_DELAY_MS = 6_000L;
    private static final long FLOOD_MIN_MS = 60_000L;
    private static final long FLOOD_MAX_MS = 600_000L;
    private static final Pattern FLOOD_WAIT_RE = Pattern.compile("FLOOD_WAIT_(\\d+)");

    private static final long POLL_IN_FLIGHT_STALE_MS = 30_000L;
    private static final java.util.concurrent.atomic.AtomicLongArray nextPollAtMs =
            new java.util.concurrent.atomic.AtomicLongArray(UserConfig.MAX_ACCOUNT_COUNT);
    private static final java.util.concurrent.atomic.AtomicIntegerArray errorBackoffStep =
            new java.util.concurrent.atomic.AtomicIntegerArray(UserConfig.MAX_ACCOUNT_COUNT);
    private static final java.util.concurrent.atomic.AtomicLongArray lastUiTickMs =
            new java.util.concurrent.atomic.AtomicLongArray(UserConfig.MAX_ACCOUNT_COUNT);
    private static final java.util.concurrent.atomic.AtomicLongArray pollInFlightSinceMs =
            new java.util.concurrent.atomic.AtomicLongArray(UserConfig.MAX_ACCOUNT_COUNT);
    private static final boolean[] backfillScheduled = new boolean[UserConfig.MAX_ACCOUNT_COUNT];
    // COLGRAM_CG81_PME_ACCOUNT_KEYS = 1
    private static final ConcurrentHashMap<String, Integer> lastQueriedOutboxMsgId = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> backfilledUserAttempted = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> lastManualRefreshMs = new ConcurrentHashMap<>();

    private static volatile long activeVipFocusUserId = 0L;

    private ColgramPresenceMonitorEngine() {}

    public static void setActiveVipFocus(long userId) {
        activeVipFocusUserId = userId > 0L ? userId : 0L;
    }

    public static long getActiveVipFocus() {
        return activeVipFocusUserId;
    }

    /**
     * Records a source-tagged observed activity event and fires a per-user VIP notification
     * when the contact is on the watchlist and passes live-event + cooldown checks.
     */
    public static boolean dispatchObservedWithVipAlert(
            int currentAccount,
            long userId,
            int eventSec,
            int nowSec,
            byte source,
            int explicitDurationSec) {
        if (userId <= 0L || eventSec <= 0) {
            return false;
        }
        Context ctx = ApplicationLoader.applicationContext;
        ColgramPresenceWatchlistStore.init(ctx);
        boolean isVip = ColgramPresenceWatchlistStore.isVip(userId);
        boolean advanced;
        if (isVip && source == ColgramPresenceWatchlistStore.SRC_OFFLINE) {
            ColgramPresenceWatchlistStore.onObservedEvent(
                    ctx, userId, eventSec, nowSec, source, explicitDurationSec);
            advanced = ColgramObservedPresenceStore.recordObservedActivityIfNewer(
                    ctx, userId, eventSec, nowSec);
            return advanced;
        }
        ColgramPresenceWatchlistStore.AlertDecision decision = ColgramPresenceWatchlistStore.AlertDecision.NONE;
        if (isVip && source != ColgramPresenceWatchlistStore.SRC_UNKNOWN) {
            decision = ColgramPresenceWatchlistStore.onObservedEvent(
                    ctx, userId, eventSec, nowSec, source, explicitDurationSec);
            advanced = ColgramObservedPresenceStore.recordObservedActivityIfNewer(
                    ctx, userId, eventSec, nowSec);
        } else {
            advanced = ColgramObservedPresenceStore.recordObservedActivityWithSource(
                    ctx, userId, eventSec, nowSec, source);
        }
        if (decision.shouldNotify && currentAccount >= 0 && currentAccount < UserConfig.MAX_ACCOUNT_COUNT) {
            String displayName = resolveUserDisplayName(currentAccount, userId);
            ColgramNotificationCenter.notifyVipPresence(
                    currentAccount, userId, displayName, decision.source, decision.eventSec, decision.durationSec);
        }
        return advanced;
    }

    private static String resolveUserDisplayName(int account, long userId) {
        try {
            TLRPC.User u = MessagesController.getInstance(account).getUser(userId);
            if (u == null) return "";
            String f = u.first_name != null ? u.first_name.trim() : "";
            String l = u.last_name != null ? u.last_name.trim() : "";
            if (!f.isEmpty() && !l.isEmpty()) return f + " " + l;
            return !f.isEmpty() ? f : l;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Called from {@code MessagesController.updateTimerProc()} — strict foreground/online gates. */
    public static void onForegroundTimerTick(final int currentAccount) {
        if (currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        if (ApplicationLoader.mainInterfacePaused || !ApplicationLoader.isScreenOn) {
            return;
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null || !ColgramPowerGuard.isScreenInteractive(ctx)) {
            return;
        }
        ColgramPresenceWatchlistStore.init(ctx);
        long nowMs = SystemClock.elapsedRealtime();

        if (lastUiTickMs.get(currentAccount) == 0L) {
            lastUiTickMs.set(currentAccount, nowMs);
        } else if (nowMs - lastUiTickMs.get(currentAccount) >= UI_RELATIVE_TICK_MS) {
            lastUiTickMs.set(currentAccount, nowMs);
            if (ColgramPresenceWatchlistStore.getVipCount() > 0 || activeVipFocusUserId > 0L) {
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        NotificationCenter.getInstance(currentAccount)
                                .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_STATUS);
                    } catch (Throwable ignored) {}
                });
            }
        }

        if (ColgramPresenceWatchlistStore.getVipCount() <= 0) {
            return;
        }
        if (ColgramPowerGuard.isPowerSaveMode(ctx) || ColgramPowerGuard.isDeviceIdle(ctx)) {
            return;
        }
        long inFlightAt = pollInFlightSinceMs.get(currentAccount);
        if (inFlightAt > 0L && nowMs >= inFlightAt && (nowMs - inFlightAt) < POLL_IN_FLIGHT_STALE_MS) {
            return;
        }
        if (nowMs < nextPollAtMs.get(currentAccount)) {
            return;
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        MessagesController mc = MessagesController.getInstance(currentAccount);
        if (cm.getConnectionState() != ConnectionsManager.ConnectionStateConnected || mc.gettingDifference) {
            return;
        }
        long[] vips = ColgramPresenceWatchlistStore.getVipUserIds();
        if (vips.length == 0) {
            return;
        }
        TLRPC.TL_users_getUsers req = new TLRPC.TL_users_getUsers();
        for (int i = 0; i < vips.length; i++) {
            TLRPC.InputUser input = mc.getInputUser(vips[i]);
            if (input != null && !(input instanceof TLRPC.TL_inputUserEmpty)) {
                req.id.add(input);
            }
        }
        if (req.id.isEmpty()) {
            nextPollAtMs.set(currentAccount, nowMs + POLL_FG_ECO_MS);
            return;
        }
        boolean eco = ColgramPowerGuard.isCoolLockActive(ctx) || ColgramPowerGuard.isWarmOrHotThermal(ctx);
        long focused = activeVipFocusUserId;
        boolean focusedInWatchlist = focused > 0L && ColgramPresenceWatchlistStore.isVip(focused);
        long intervalMs = eco ? POLL_FG_ECO_MS : (focusedInWatchlist ? POLL_FOCUSED_VIP_MS : POLL_FG_COOL_MS);
        pollInFlightSinceMs.set(currentAccount, Math.max(1L, nowMs));
        nextPollAtMs.set(currentAccount, nowMs + intervalMs);

        final long myPollStamp = pollInFlightSinceMs.get(currentAccount);
        cm.sendRequest(req, (response, error) -> {
            pollInFlightSinceMs.compareAndSet(currentAccount, myPollStamp, 0L);
            long doneMs = SystemClock.elapsedRealtime();
            if (error != null) {
                long floodMs = parseFloodWaitMs(error.text);
                if (floodMs > 0L) {
                    nextPollAtMs.set(currentAccount, doneMs + floodMs);
                    errorBackoffStep.set(currentAccount, 0);
                } else {
                    int step = Math.min(2, errorBackoffStep.getAndIncrement(currentAccount));
                    long back = 90_000L << step;
                    nextPollAtMs.set(currentAccount, doneMs + back);
                }
                return;
            }
            errorBackoffStep.set(currentAccount, 0);
            if (response instanceof Vector) {
                ArrayList<TLRPC.User> users = new ArrayList<>();
                Vector vec = (Vector) response;
                for (int i = 0; i < vec.objects.size(); i++) {
                    Object o = vec.objects.get(i);
                    if (o instanceof TLRPC.User) {
                        users.add((TLRPC.User) o);
                    }
                }
                if (!users.isEmpty()) {
                    mc.putUsers(users, false);
                }
            }
        });
    }

    /** Manual user-triggered refresh inside {@code ColgramPresenceMonitorSheet} (10s per-user cooldown). */
    public static void requestImmediateVipRefresh(final int currentAccount, final long userId, final Runnable onDone) {
        if (userId <= 0L || currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT) {
            if (onDone != null) AndroidUtilities.runOnUIThread(onDone);
            return;
        }
        long nowMs = SystemClock.elapsedRealtime();
        String refreshKey = currentAccount + ":" + userId;
        Long prev = lastManualRefreshMs.get(refreshKey);
        if (prev != null && nowMs >= prev && (nowMs - prev) < MANUAL_REFRESH_COOLDOWN_MS) {
            if (onDone != null) AndroidUtilities.runOnUIThread(onDone);
            return;
        }
        lastManualRefreshMs.put(refreshKey, nowMs);
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.InputUser input = mc.getInputUser(userId);
        if (input == null || input instanceof TLRPC.TL_inputUserEmpty) {
            if (onDone != null) AndroidUtilities.runOnUIThread(onDone);
            return;
        }
        TLRPC.TL_users_getUsers req = new TLRPC.TL_users_getUsers();
        req.id.add(input);
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            if (error == null && response instanceof Vector) {
                ArrayList<TLRPC.User> users = new ArrayList<>();
                Vector vec = (Vector) response;
                for (int i = 0; i < vec.objects.size(); i++) {
                    Object o = vec.objects.get(i);
                    if (o instanceof TLRPC.User) {
                        users.add((TLRPC.User) o);
                    }
                }
                if (!users.isEmpty()) {
                    mc.putUsers(users, false);
                }
            }
            try {
                TLRPC.Dialog dlg = mc.dialogs_dict.get(userId);
                if (dlg != null && dlg.read_outbox_max_id > 0) {
                    maybeFetchVipOutboxReadDate(currentAccount, userId, dlg.read_outbox_max_id);
                }
            } catch (Throwable ignored) {}
            if (onDone != null) {
                AndroidUtilities.runOnUIThread(onDone);
            }
        });
    }

    /** Opportunistically resolves exact server read timestamp for a hidden-status VIP DM. */
    public static void maybeFetchVipOutboxReadDate(final int currentAccount, final long userId, final int maxMsgId) {
        if (userId <= 0L || maxMsgId <= 0 || currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        if (!ColgramPresenceWatchlistStore.isVip(userId)) {
            return;
        }
        final String colgramOutboxKey = currentAccount + ":" + userId;
        Integer prevMsgId = lastQueriedOutboxMsgId.get(colgramOutboxKey);
        if (prevMsgId != null && prevMsgId.intValue() >= maxMsgId) {
            return;
        }
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.User user = mc.getUser(userId);
        if (user == null || user.bot || (user.status != null && !ColgramObservedPresenceStore.isHiddenStatus(user.status.expires))) {
            return;
        }
        TLRPC.UserFull full = mc.getUserFull(userId);
        if (full != null && full.read_dates_private) {
            return;
        }
        if (!ColgramSessionHygiene.allowReadReceiptRpc(currentAccount)) {
            return;
        }
        lastQueriedOutboxMsgId.put(colgramOutboxKey, maxMsgId);
        TLRPC.TL_messages_getOutboxReadDate req = new TLRPC.TL_messages_getOutboxReadDate();
        req.peer = mc.getInputPeer(userId);
        req.msg_id = maxMsgId;
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> {
            if (err == null && res instanceof TLRPC.TL_outboxReadDate) {
                TLRPC.TL_outboxReadDate rd = (TLRPC.TL_outboxReadDate) res;
                if (rd.date > 0) {
                    int nowSec = ConnectionsManager.colgramPeekCurrentTime(currentAccount);
                    if (dispatchObservedWithVipAlert(
                            currentAccount, userId, rd.date, nowSec,
                            ColgramPresenceWatchlistStore.SRC_READ_OUTBOX, 0)) {
                        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(currentAccount)
                                .postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_STATUS));
                    }
                }
            }
        });
    }

    /** One-time startup SQLite backfill across the top 200 DM dialogs (6s delayed, off UI thread). */
    public static void scheduleStartupBackfillOnce(final int currentAccount) {
        if (currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        if (backfillScheduled[currentAccount]) {
            return;
        }
        backfillScheduled[currentAccount] = true;
        final Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            ColgramPresenceWatchlistStore.init(ctx);
        }
        AndroidUtilities.runOnUIThread(() -> {
            try {
                SharedPreferences sp = MessagesController.getMainSettings(currentAccount);
                String key = "colgram_presence_backfill_v1_acc_" + currentAccount;
                if (sp != null && sp.getBoolean(key, false)) {
                    return;
                }
                if (!UserConfig.getInstance(currentAccount).isClientActivated()) {
                    return;
                }
                MessagesStorage.getInstance(currentAccount).colgramBackfillObservedPresenceTopDialogs(() -> {
                    if (sp != null) {
                        sp.edit().putBoolean(key, true).apply();
                    }
                });
            } catch (Throwable ignored) {}
        }, STARTUP_BACKFILL_DELAY_MS);
    }

    /** On-demand single-row indexed lookup when opening a profile/chat with no observed timestamp yet. */
    public static void requestOnDemandUserBackfill(final int currentAccount, final long userId) {
        if (userId <= 0L || currentAccount < 0 || currentAccount >= UserConfig.MAX_ACCOUNT_COUNT) {
            return;
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ColgramObservedPresenceStore.getObservedLastSeenSec(ctx, userId) > 0) {
            return;
        }
        if (backfilledUserAttempted.putIfAbsent(currentAccount + ":" + userId, Boolean.TRUE) != null) {
            return;
        }
        try {
            MessagesStorage.getInstance(currentAccount).colgramBackfillObservedPresenceForUser(userId);
        } catch (Throwable ignored) {}
    }

    private static long parseFloodWaitMs(String text) {
        if (text == null || text.isEmpty()) return 0L;
        Matcher m = FLOOD_WAIT_RE.matcher(text);
        if (m.find()) {
            try {
                long sec = Long.parseLong(m.group(1));
                return Math.max(FLOOD_MIN_MS, Math.min(FLOOD_MAX_MS, (sec + 10L) * 1000L));
            } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }
}
