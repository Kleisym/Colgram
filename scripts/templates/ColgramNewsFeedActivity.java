package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.LongSparseArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramThemePolicy;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ColgramNewsFeedActivity — Native Telegram-style "Новости" (Channel Feed) bottom tab.
 *
 * Aggregates subscribed broadcast channels (ChatObject.isChannelAndNotMegaGroup),
 * merges recent posts from MessagesStorage cache + throttled TL_messages_getHistory refresh
 * newest-first, supports channel filter chips, pull-to-refresh, and opens ChatActivity at
 * (dialogId, msg_id) on tap.
 */
public class ColgramNewsFeedActivity extends BaseFragment
        implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate {

    private static final int ID_REFRESH = 1;
    private static final int MAX_CACHED_CHANNELS = 40;
    private static final int MAX_CACHED_POSTS = 140;
    private static final int MAX_NETWORK_CHANNELS = 8;
    private static final int NETWORK_LIMIT_PER_CHANNEL = 8;
    private static final long MIN_NETWORK_REFRESH_MS = 20_000L;

    private static final class ChannelInfo {
        final long dialogId;
        final long chatId;
        final String title;
        final String username;
        final int lastDate;

        ChannelInfo(long dialogId, long chatId, String title, String username, int lastDate) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.title = title != null ? title : "";
            this.username = username != null ? username : "";
            this.lastDate = lastDate;
        }
    }

    private static final class FeedPost {
        final long dialogId;
        final long chatId;
        final int msgId;
        final int dateSec;
        final String channelTitle;
        final String text;
        final String mediaBadge;
        final int views;

        FeedPost(long dialogId, long chatId, int msgId, int dateSec,
                 String channelTitle, String text, String mediaBadge, int views) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.msgId = msgId;
            this.dateSec = dateSec;
            this.channelTitle = channelTitle != null ? channelTitle : "";
            this.text = text != null ? text : "";
            this.mediaBadge = mediaBadge != null ? mediaBadge : "";
            this.views = views;
        }
    }

    private boolean hasMainTabs;
    private volatile boolean destroyed;
    private long lastNetworkRefreshMs;
    private long lastTapMs;
    private long selectedChannelDialogId;
    private boolean refreshingNetwork;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "colgram-news-feed");
        t.setDaemon(true);
        return t;
    });

    private final List<ChannelInfo> channels = new ArrayList<>();
    private final List<FeedPost> allPosts = new ArrayList<>();
    private final List<FeedPost> visiblePosts = new ArrayList<>();
    private final Set<Integer> activeReqIds = Collections.synchronizedSet(new HashSet<>());

    private FrameLayout rootContainer;
    private LinearLayout contentCol;
    private HorizontalScrollView chipsScrollView;
    private LinearLayout chipsContainer;
    private TextView pullStatusBar;
    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private FeedAdapter adapter;

    private int statusBarTop;
    private int navBarBottom;
    private float pullStartX;
    private float pullStartY;
    private boolean pullTracking;
    private boolean pullingDown;
    private int touchSlop;

    public ColgramNewsFeedActivity() {
        super();
    }

    public ColgramNewsFeedActivity(Bundle args) {
        super(args);
    }

    private boolean safeExecute(Runnable task) {
        if (destroyed || executor.isShutdown()) {
            return false;
        }
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private static boolean isRuLocale() {
        try {
            Locale loc = LocaleController.getInstance().getCurrentLocale();
            if (loc != null && "ru".equalsIgnoreCase(loc.getLanguage())) {
                return true;
            }
        } catch (Throwable ignored) {}
        return "ru".equalsIgnoreCase(Locale.getDefault().getLanguage());
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        destroyed = false;
        hasMainTabs = arguments != null && arguments.getBoolean("hasMainTabs", false);
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(currentAccount).addObserver(this, NotificationCenter.didReceiveNewMessages);
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.dialogsNeedReload);
        NotificationCenter.getInstance(currentAccount).removeObserver(this, NotificationCenter.didReceiveNewMessages);
        synchronized (activeReqIds) {
            for (Integer reqId : activeReqIds) {
                if (reqId != null && reqId != 0) {
                    try {
                        ConnectionsManager.getInstance(currentAccount).cancelRequest(reqId, true);
                    } catch (Throwable ignored) {}
                }
            }
            activeReqIds.clear();
        }
        executor.shutdownNow();
        super.onFragmentDestroy();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (destroyed || account != currentAccount) {
            return;
        }
        if (id == NotificationCenter.dialogsNeedReload) {
            loadFromCacheAndMaybeRefresh(false);
        } else if (id == NotificationCenter.didReceiveNewMessages && args != null && args.length >= 2) {
            if (args[0] instanceof Long) {
                long did = (Long) args[0];
                if (did < 0 && hasChannelDialog(did)) {
                    loadFromCacheAndMaybeRefresh(false);
                }
            }
        }
    }

    private boolean hasChannelDialog(long dialogId) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).dialogId == dialogId) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return hasMainTabs;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    private boolean isTouchInsideChips(MotionEvent ev) {
        if (ev == null || chipsScrollView == null || chipsScrollView.getVisibility() != View.VISIBLE) {
            return false;
        }
        Rect r = new Rect();
        return chipsScrollView.getGlobalVisibleRect(r)
                && r.contains((int) ev.getRawX(), (int) ev.getRawY());
    }

    private void applyLayoutInsets() {
        int topOffset = hasMainTabs ? (statusBarTop + ActionBar.getCurrentActionBarHeight()) : 0;
        if (contentCol != null && contentCol.getPaddingTop() != topOffset) {
            contentCol.setPadding(0, topOffset, 0, 0);
        }
        if (pullStatusBar != null && pullStatusBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams plp = (FrameLayout.LayoutParams) pullStatusBar.getLayoutParams();
            int chipsHeight = (chipsScrollView != null && chipsScrollView.getHeight() > 0)
                    ? chipsScrollView.getHeight() : dp(48);
            int targetTop = topOffset + chipsHeight + dp(4);
            if (plp.topMargin != targetTop) {
                plp.topMargin = targetTop;
                pullStatusBar.setLayoutParams(plp);
            }
        }
        if (listView != null) {
            int bottomPad = navBarBottom + (hasMainTabs
                    ? (AndroidUtilities.dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS) + dp(12))
                    : dp(16));
            listView.setPadding(dp(10), dp(2), dp(10), bottomPad);
        }
    }

    @Override
    public View createView(Context context) {
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        boolean ru = isRuLocale();

        if (!hasMainTabs) {
            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        } else {
            actionBar.setOccupyStatusBar(true);
        }
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(ru ? "Новости" : "News");
        actionBar.setSubtitle(ru ? "Лента каналов" : "Channel feed");
        ColgramMenuChrome.styleActionBar(actionBar);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1 && !hasMainTabs) {
                    finishFragment();
                } else if (id == ID_REFRESH) {
                    refreshFromNetwork(true);
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        menu.addItem(ID_REFRESH, R.drawable.msg_retry);

        rootContainer = new FrameLayout(context) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (ev != null) {
                    int action = ev.getActionMasked();
                    if (pullingDown && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                        pullingDown = false;
                        pullTracking = false;
                        if (action == MotionEvent.ACTION_UP && !refreshingNetwork) {
                            refreshFromNetwork(true);
                        } else {
                            updatePullStatusBanner(null, false);
                        }
                    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        pullTracking = false;
                        pullingDown = false;
                    } else if (action == MotionEvent.ACTION_DOWN) {
                        pullingDown = false;
                        if (listView != null && !listView.canScrollVertically(-1)
                                && !refreshingNetwork && !isTouchInsideChips(ev)) {
                            pullStartX = ev.getX();
                            pullStartY = ev.getY();
                            pullTracking = true;
                        } else {
                            pullTracking = false;
                        }
                    } else if (action == MotionEvent.ACTION_MOVE && pullTracking) {
                        if (listView == null || listView.canScrollVertically(-1) || refreshingNetwork) {
                            pullTracking = false;
                            if (pullingDown) {
                                pullingDown = false;
                                updatePullStatusBanner(null, false);
                            }
                        } else {
                            float dx = ev.getX() - pullStartX;
                            float dy = ev.getY() - pullStartY;
                            int pullThreshold = Math.max(AndroidUtilities.dp(64), touchSlop * 5);
                            if (!pullingDown) {
                                if (dy > pullThreshold && dy > Math.abs(dx) * 2.0f) {
                                    pullingDown = true;
                                    updatePullStatusBanner(ru ? "Отпустите для обновления ленты…" : "Release to refresh feed…", true);
                                }
                            } else if (dy < AndroidUtilities.dp(48)) {
                                pullingDown = false;
                                updatePullStatusBanner(null, false);
                            }
                        }
                    }
                }
                return super.onInterceptTouchEvent(ev);
            }
        };
        rootContainer.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = rootContainer;

        contentCol = new LinearLayout(context);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        rootContainer.addView(contentCol, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        chipsScrollView = new HorizontalScrollView(context);
        chipsScrollView.setHorizontalScrollBarEnabled(false);
        chipsScrollView.setClipToPadding(false);
        chipsScrollView.setPadding(dp(12), dp(8), dp(12), dp(8));

        chipsContainer = new LinearLayout(context);
        chipsContainer.setOrientation(LinearLayout.HORIZONTAL);
        chipsContainer.setGravity(Gravity.CENTER_VERTICAL);
        chipsScrollView.addView(chipsContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        contentCol.addView(chipsScrollView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        listView = new RecyclerListView(context);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(layoutManager);
        listView.setVerticalScrollBarEnabled(false);
        listView.setClipToPadding(false);
        DefaultItemAnimator itemAnimator = new DefaultItemAnimator();
        itemAnimator.setDelayAnimations(false);
        itemAnimator.setSupportsChangeAnimations(false);
        itemAnimator.setMoveDuration(220L);
        itemAnimator.setAddDuration(200L);
        itemAnimator.setRemoveDuration(160L);
        itemAnimator.setTranslationInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        listView.setItemAnimator(itemAnimator);
        adapter = new FeedAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (destroyed || isFinishing()) {
                return;
            }
            if (visiblePosts.isEmpty()) {
                refreshFromNetwork(true);
                return;
            }
            if (position < 0 || position >= visiblePosts.size()) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now - lastTapMs < 320L) {
                return;
            }
            lastTapMs = now;
            FeedPost post = visiblePosts.get(position);
            Bundle args = new Bundle();
            args.putLong("chat_id", post.chatId);
            if (post.msgId > 0) {
                args.putInt("message_id", post.msgId);
            }
            presentFragment(new ChatActivity(args));
        });
        contentCol.addView(listView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 0, 1f));

        pullStatusBar = new TextView(context);
        pullStatusBar.setGravity(Gravity.CENTER);
        pullStatusBar.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        pullStatusBar.setTypeface(AndroidUtilities.bold());
        pullStatusBar.setPadding(dp(14), dp(6), dp(14), dp(6));
        pullStatusBar.setElevation(dp(4));
        pullStatusBar.setVisibility(View.GONE);
        rootContainer.addView(pullStatusBar, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL, 16, 0, 16, 0));

        statusBarTop = AndroidUtilities.statusBarHeight;
        navBarBottom = AndroidUtilities.navigationBarHeight;
        applyLayoutInsets();
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (v, insets) -> {
            final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
            statusBarTop = systemInsets.top;
            navBarBottom = systemInsets.bottom;
            applyLayoutInsets();
            return hasMainTabs ? WindowInsetsCompat.CONSUMED : insets;
        });

        applyThemeToChrome();
        loadFromCacheAndMaybeRefresh(true);
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (allPosts.isEmpty()) {
            loadFromCacheAndMaybeRefresh(false);
        }
    }

    @Override
    public boolean canParentTabsSlide(MotionEvent ev, boolean forward) {
        return !isTouchInsideChips(ev);
    }

    @Override
    public void onParentScrollToTop() {
        if (listView != null && layoutManager != null) {
            if (layoutManager.findFirstVisibleItemPosition() > 12) {
                listView.scrollToPosition(0);
            } else {
                listView.smoothScrollToPosition(0);
            }
        }
    }

    private void updatePullStatusBanner(String text, boolean visible) {
        if (pullStatusBar == null) {
            return;
        }
        if (!visible || TextUtils.isEmpty(text)) {
            pullStatusBar.setVisibility(View.GONE);
            return;
        }
        applyLayoutInsets();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setCornerRadius(dp(999));
        pillBg.setColor(pal.cardSurface);
        pillBg.setStroke(Math.max(1, dp(0.8f)), pal.borderSubtle);
        pullStatusBar.setBackground(pillBg);
        pullStatusBar.setText(text);
        pullStatusBar.setTextColor(pal.accentPrimary);
        pullStatusBar.setVisibility(View.VISIBLE);
    }

    private void applyThemeToChrome() {
        if (actionBar != null) {
            ColgramMenuChrome.styleActionBar(actionBar);
        }
        if (rootContainer != null) {
            rootContainer.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        }
        rebuildChannelChips();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private List<ChannelInfo> snapshotSubscribedChannels() {
        List<ChannelInfo> result = new ArrayList<>();
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
            if (dialogs == null) {
                return result;
            }
            ArrayList<TLRPC.Dialog> copy = new ArrayList<>(dialogs);
            for (int i = 0; i < copy.size(); i++) {
                TLRPC.Dialog d = copy.get(i);
                if (d == null || d.id >= 0) {
                    continue;
                }
                long chatId = -d.id;
                TLRPC.Chat chat = mc.getChat(chatId);
                if (chat == null || !ChatObject.isChannelAndNotMegaGroup(chat) || chat.left || chat.kicked) {
                    continue;
                }
                String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chatId);
                String uname = chat.username != null ? chat.username : "";
                result.add(new ChannelInfo(d.id, chatId, title, uname, d.last_message_date));
            }
            Collections.sort(result, (a, b) -> Integer.compare(b.lastDate, a.lastDate));
            if (result.size() > MAX_CACHED_CHANNELS) {
                return new ArrayList<>(result.subList(0, MAX_CACHED_CHANNELS));
            }
        } catch (Throwable ignored) {}
        return result;
    }

    private void loadFromCacheAndMaybeRefresh(boolean allowInitialNetworkRefresh) {
        if (destroyed) {
            return;
        }
        final List<ChannelInfo> channelSnap = snapshotSubscribedChannels();
        final Map<Long, ChannelInfo> byDialog = new LinkedHashMap<>();
        for (int i = 0; i < channelSnap.size(); i++) {
            ChannelInfo ch = channelSnap.get(i);
            byDialog.put(ch.dialogId, ch);
        }

        // Snapshot in-memory dialogMessage snippets on UI thread before dispatching to storage queue.
        final List<FeedPost> memFallback = new ArrayList<>();
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            androidx.collection.LongSparseArray<ArrayList<MessageObject>> dm = mc.dialogMessage;
            if (dm != null) {
                for (int i = 0; i < channelSnap.size(); i++) {
                    ChannelInfo ch = channelSnap.get(i);
                    ArrayList<MessageObject> arr = dm.get(ch.dialogId);
                    if (arr != null) {
                        for (int j = 0; j < arr.size(); j++) {
                            MessageObject mo = arr.get(j);
                            if (mo != null && mo.messageOwner != null) {
                                FeedPost fp = toFeedPost(ch, mo.messageOwner);
                                if (fp != null) {
                                    memFallback.add(fp);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (channelSnap.isEmpty()) {
            channels.clear();
            allPosts.clear();
            applyChannelFilterAndNotify();
            updateSubtitle();
            return;
        }

        MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
        storage.getStorageQueue().postRunnable(() -> {
            if (destroyed) {
                return;
            }
            final List<FeedPost> loaded = new ArrayList<>();
            SQLiteCursor cursor = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    StringBuilder uidList = new StringBuilder();
                    for (int i = 0; i < channelSnap.size(); i++) {
                        if (i > 0) uidList.append(',');
                        uidList.append(channelSnap.get(i).dialogId);
                    }
                    String sql = "SELECT uid, mid, date, data FROM messages_v2 WHERE uid IN ("
                            + uidList + ") ORDER BY date DESC LIMIT " + MAX_CACHED_POSTS;
                    cursor = db.queryFinalized(sql);
                    long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
                    while (cursor.next()) {
                        long uid = cursor.longValue(0);
                        int mid = cursor.intValue(1);
                        int dateSec = cursor.intValue(2);
                        NativeByteBuffer data = cursor.byteBufferValue(3);
                        ChannelInfo ch = byDialog.get(uid);
                        if (data == null) {
                            continue;
                        }
                        try {
                            TLRPC.Message msg = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                            if (msg != null && ch != null) {
                                msg.readAttachPath(data, selfId);
                                if (msg.id <= 0) msg.id = mid;
                                if (msg.date <= 0) msg.date = dateSec;
                                FeedPost fp = toFeedPost(ch, msg);
                                if (fp != null) {
                                    loaded.add(fp);
                                }
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            data.reuse();
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (cursor != null) {
                    try {
                        cursor.dispose();
                    } catch (Throwable ignored) {}
                }
            }

            safeExecute(() -> {
                List<FeedPost> merged = mergeAndSortPosts(loaded, memFallback);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    channels.clear();
                    channels.addAll(channelSnap);
                    if (selectedChannelDialogId != 0 && !byDialog.containsKey(selectedChannelDialogId)) {
                        selectedChannelDialogId = 0;
                    }
                    allPosts.clear();
                    allPosts.addAll(merged);
                    rebuildChannelChips();
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                    if (allowInitialNetworkRefresh
                            && (allPosts.isEmpty() || (SystemClock.elapsedRealtime() - lastNetworkRefreshMs) > 60_000L)) {
                        refreshFromNetwork(false);
                    }
                });
            });
        });
    }

    private void refreshFromNetwork(boolean manual) {
        if (destroyed) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!manual && lastNetworkRefreshMs > 0 && (now - lastNetworkRefreshMs) < MIN_NETWORK_REFRESH_MS) {
            return;
        }
        if (refreshingNetwork) {
            return;
        }

        final List<ChannelInfo> channelSnap = snapshotSubscribedChannels();
        if (channelSnap.isEmpty()) {
            updatePullStatusBanner(null, false);
            if (manual) {
                ColgramUiKit.showNotice(this, R.drawable.msg_channel,
                        isRuLocale() ? "Нет подписанных каналов для ленты" : "No subscribed channels found",
                        false);
            }
            return;
        }

        final List<ChannelInfo> targets = new ArrayList<>();
        if (selectedChannelDialogId != 0) {
            for (int i = 0; i < channelSnap.size(); i++) {
                if (channelSnap.get(i).dialogId == selectedChannelDialogId) {
                    targets.add(channelSnap.get(i));
                    break;
                }
            }
        }
        if (targets.isEmpty()) {
            int count = Math.min(MAX_NETWORK_CHANNELS, channelSnap.size());
            for (int i = 0; i < count; i++) {
                targets.add(channelSnap.get(i));
            }
        }

        refreshingNetwork = true;
        lastNetworkRefreshMs = now;
        if (manual) {
            updatePullStatusBanner(isRuLocale() ? "Обновление ленты каналов…" : "Refreshing channel feed…", true);
        }

        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final AtomicInteger remaining = new AtomicInteger(targets.size());
        final List<FeedPost> fetched = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < targets.size(); i++) {
            final ChannelInfo ch = targets.get(i);
            TLRPC.InputPeer peer = mc.getInputPeer(ch.dialogId);
            if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
                if (remaining.decrementAndGet() == 0) {
                    finishNetworkRefresh(channelSnap, fetched, manual);
                }
                continue;
            }
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = peer;
            req.limit = NETWORK_LIMIT_PER_CHANNEL;
            req.offset_id = 0;
            req.offset_date = 0;
            req.add_offset = 0;
            req.max_id = 0;
            req.min_id = 0;
            req.hash = 0;

            final int[] reqIdHolder = new int[1];
            int reqId = cm.sendRequest(req, (response, error) -> {
                activeReqIds.remove(reqIdHolder[0]);
                if (!destroyed && error == null && response instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                    if (res.messages != null) {
                        for (int m = 0; m < res.messages.size(); m++) {
                            FeedPost fp = toFeedPost(ch, res.messages.get(m));
                            if (fp != null) {
                                fetched.add(fp);
                            }
                        }
                    }
                }
                if (remaining.decrementAndGet() == 0) {
                    finishNetworkRefresh(channelSnap, fetched, manual);
                }
            });
            reqIdHolder[0] = reqId;
            activeReqIds.add(reqId);
        }
    }

    private void finishNetworkRefresh(List<ChannelInfo> channelSnap, List<FeedPost> fetched, boolean manual) {
        AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            final List<FeedPost> existingCopy = new ArrayList<>(allPosts);
            final List<FeedPost> fetchedCopy;
            synchronized (fetched) {
                fetchedCopy = new ArrayList<>(fetched);
            }
            safeExecute(() -> {
                List<FeedPost> merged = mergeAndSortPosts(existingCopy, fetchedCopy);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    refreshingNetwork = false;
                    updatePullStatusBanner(null, false);
                    channels.clear();
                    channels.addAll(channelSnap);
                    allPosts.clear();
                    allPosts.addAll(merged);
                    rebuildChannelChips();
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                });
            });
        });
    }

    private static FeedPost toFeedPost(ChannelInfo ch, TLRPC.Message msg) {
        if (ch == null || msg == null || msg instanceof TLRPC.TL_messageService) {
            return null;
        }
        String rawText = msg.message != null ? msg.message.trim() : "";
        String mediaBadge = describeMedia(msg.media);
        if (rawText.isEmpty() && mediaBadge.isEmpty()) {
            return null;
        }
        String cleanText = rawText.replaceAll("\\s+", " ").trim();
        if (cleanText.length() > 360) {
            cleanText = cleanText.substring(0, 357) + "…";
        }
        return new FeedPost(
                ch.dialogId,
                ch.chatId,
                msg.id,
                msg.date,
                ch.title,
                cleanText,
                mediaBadge,
                msg.views);
    }

    private static String describeMedia(TLRPC.MessageMedia media) {
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return "";
        }
        boolean ru = isRuLocale();
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            return ru ? "Фото" : "Photo";
        }
        if (media instanceof TLRPC.TL_messageMediaDocument) {
            TLRPC.Document doc = media.document;
            if (doc != null && MessageObject.isVideoDocument(doc)) {
                return ru ? "Видео" : "Video";
            }
            if (doc != null && doc.mime_type != null && doc.mime_type.startsWith("audio/")) {
                return ru ? "Аудио" : "Audio";
            }
            return ru ? "Файл" : "File";
        }
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            return ru ? "Опрос" : "Poll";
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage) {
            return ru ? "Ссылка" : "Link";
        }
        return ru ? "Медиа" : "Media";
    }

    private static List<FeedPost> mergeAndSortPosts(List<FeedPost> a, List<FeedPost> b) {
        Map<String, FeedPost> dedup = new HashMap<>();
        if (a != null) {
            for (int i = 0; i < a.size(); i++) {
                FeedPost p = a.get(i);
                if (p != null) {
                    dedup.put(p.dialogId + ":" + p.msgId, p);
                }
            }
        }
        if (b != null) {
            for (int i = 0; i < b.size(); i++) {
                FeedPost p = b.get(i);
                if (p != null) {
                    dedup.put(p.dialogId + ":" + p.msgId, p);
                }
            }
        }
        List<FeedPost> merged = new ArrayList<>(dedup.values());
        Collections.sort(merged, (p1, p2) -> {
            int cmp = Integer.compare(p2.dateSec, p1.dateSec);
            return cmp != 0 ? cmp : Integer.compare(p2.msgId, p1.msgId);
        });
        if (merged.size() > MAX_CACHED_POSTS) {
            return new ArrayList<>(merged.subList(0, MAX_CACHED_POSTS));
        }
        return merged;
    }

    private void updateSubtitle() {
        if (actionBar == null) {
            return;
        }
        boolean ru = isRuLocale();
        if (channels.isEmpty()) {
            actionBar.setSubtitle(ru ? "Нет подписок на каналы" : "No subscribed channels");
        } else {
            actionBar.setSubtitle(ru
                    ? (channels.size() + " каналов · " + visiblePosts.size() + " постов")
                    : (channels.size() + " channels · " + visiblePosts.size() + " posts"));
        }
    }

    private void rebuildChannelChips() {
        if (chipsContainer == null) {
            return;
        }
        Context ctx = chipsContainer.getContext();
        if (ctx == null) {
            return;
        }
        chipsContainer.removeAllViews();
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        boolean ru = isRuLocale();

        chipsContainer.addView(
                makeChip(ctx, ru ? "Все каналы" : "All channels", selectedChannelDialogId == 0, pal, () -> {
                    if (selectedChannelDialogId != 0) {
                        selectedChannelDialogId = 0;
                        rebuildChannelChips();
                        applyChannelFilterAndNotify();
                        updateSubtitle();
                    }
                }),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        int chipLimit = Math.min(18, channels.size());
        for (int i = 0; i < chipLimit; i++) {
            final ChannelInfo ch = channels.get(i);
            boolean active = selectedChannelDialogId == ch.dialogId;
            chipsContainer.addView(
                    makeChip(ctx, ch.title, active, pal, () -> {
                        selectedChannelDialogId = active ? 0 : ch.dialogId;
                        rebuildChannelChips();
                        applyChannelFilterAndNotify();
                        updateSubtitle();
                    }),
                    LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
        }
    }

    private TextView makeChip(Context ctx, String label, boolean active,
                              ColgramAeroStyler.Palette pal, Runnable onClick) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setGravity(Gravity.CENTER);
        tv.setMinHeight(dp(32));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMaxWidth(dp(160));
        tv.setPadding(dp(12), dp(5), dp(12), dp(5));

        GradientDrawable gd = new GradientDrawable();
        gd.setCornerRadius(dp(999));
        if (active) {
            gd.setColor(pal.accentPrimary);
            tv.setTextColor(ColgramThemePolicy.contrastInkOn(pal.accentPrimary));
        } else {
            gd.setColor(pal.cardSurface);
            gd.setStroke(Math.max(1, dp(0.8f)), pal.borderSubtle);
            tv.setTextColor(pal.textPrimary);
        }
        tv.setBackground(gd);
        ColgramMenuChrome.attachSpringPress(tv);
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private void applyChannelFilterAndNotify() {
        visiblePosts.clear();
        for (int i = 0; i < allPosts.size(); i++) {
            FeedPost p = allPosts.get(i);
            if (selectedChannelDialogId == 0 || p.dialogId == selectedChannelDialogId) {
                visiblePosts.add(p);
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private static String formatViews(int views) {
        if (views <= 0) {
            return "";
        }
        if (views >= 1_000_000) {
            return String.format(Locale.US, "%.1fM", views / 1_000_000.0);
        }
        if (views >= 1_000) {
            return String.format(Locale.US, "%.1fK", views / 1_000.0);
        }
        return String.valueOf(views);
    }

    private final class FeedAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        FeedAdapter(Context context) {
            this.mContext = context;
        }

        @Override
        public int getItemCount() {
            return visiblePosts.isEmpty() ? 1 : visiblePosts.size();
        }

        @Override
        public int getItemViewType(int position) {
            return visiblePosts.isEmpty() ? 1 : 0;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == 1) {
                EmptyStateCard card = new EmptyStateCard(mContext);
                card.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(card);
            }
            FeedPostCard card = new FeedPostCard(mContext);
            card.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(card);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            if (holder.getItemViewType() == 1) {
                EmptyStateCard empty = (EmptyStateCard) holder.itemView;
                boolean ru = isRuLocale();
                String title = channels.isEmpty()
                        ? (ru ? "Нет подписанных каналов" : "No subscribed channels")
                        : (ru ? "Посты пока не загружены" : "No cached channel posts yet");
                String sub = channels.isEmpty()
                        ? (ru ? "Подпишитесь на каналы Telegram — их публикации появятся здесь в единой ленте."
                                : "Subscribe to Telegram channels to read their updates here in one unified feed.")
                        : (ru ? "Нажмите здесь или потяните вниз, чтобы загрузить свежие публикации каналов."
                                : "Tap here or pull down to fetch recent channel updates.");
                empty.bind(title, sub, pal);
                return;
            }
            FeedPost post = visiblePosts.get(position);
            FeedPostCard card = (FeedPostCard) holder.itemView;
            TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(post.chatId);
            card.bind(post, chat, pal);
        }
    }

    private final class FeedPostCard extends FrameLayout {
        private final LinearLayout cardBox;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView channelTitleTv;
        private final TextView metaTv;
        private final TextView bodyTv;
        private final TextView badgeTv;

        FeedPostCard(Context context) {
            super(context);
            setPadding(dp(2), dp(4), dp(2), dp(4));

            cardBox = new LinearLayout(context);
            cardBox.setOrientation(LinearLayout.VERTICAL);
            cardBox.setPadding(dp(13), dp(11), dp(13), dp(11));
            addView(cardBox, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            cardBox.addView(headerRow, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 7));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(16));
            headerRow.addView(avatarView, LayoutHelper.createLinear(32, 32, 0, 0, 10, 0));

            LinearLayout titleCol = new LinearLayout(context);
            titleCol.setOrientation(LinearLayout.VERTICAL);
            headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            channelTitleTv = new TextView(context);
            channelTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            channelTitleTv.setTypeface(AndroidUtilities.bold());
            channelTitleTv.setMaxLines(1);
            channelTitleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(channelTitleTv);

            metaTv = new TextView(context);
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            metaTv.setMaxLines(1);
            metaTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(metaTv);

            badgeTv = new TextView(context);
            badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            badgeTv.setTypeface(AndroidUtilities.bold());
            badgeTv.setPadding(dp(8), dp(3), dp(8), dp(3));
            headerRow.addView(badgeTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));

            bodyTv = new TextView(context);
            bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            bodyTv.setMaxLines(5);
            bodyTv.setEllipsize(TextUtils.TruncateAt.END);
            bodyTv.setLineSpacing(dp(2), 1f);
            cardBox.addView(bodyTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        void bind(FeedPost post, TLRPC.Chat chat, ColgramAeroStyler.Palette pal) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(16));
            bg.setColor(pal.cardSurface);
            bg.setStroke(Math.max(1, dp(0.8f)), pal.borderSubtle);
            cardBox.setBackground(bg);

            if (chat != null) {
                avatarDrawable.setInfo(chat);
                avatarView.setForUserOrChat(chat, avatarDrawable);
            } else {
                avatarDrawable.setInfo(post.chatId, post.channelTitle, null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            channelTitleTv.setText(post.channelTitle);
            channelTitleTv.setTextColor(pal.textPrimary);

            String dateStr = post.dateSec > 0 ? LocaleController.stringForMessageListDate(post.dateSec) : "";
            String viewsStr = formatViews(post.views);
            metaTv.setText(viewsStr.isEmpty() ? dateStr : (dateStr + " · " + viewsStr));
            metaTv.setTextColor(pal.textSecondary);

            if (!post.mediaBadge.isEmpty()) {
                badgeTv.setVisibility(View.VISIBLE);
                badgeTv.setText(post.mediaBadge);
                badgeTv.setTextColor(pal.accentPrimary);
                GradientDrawable bBg = new GradientDrawable();
                bBg.setCornerRadius(dp(999));
                bBg.setColor((pal.accentPrimary & 0x00FFFFFF) | (pal.dark ? 0x2E000000 : 0x1A000000));
                badgeTv.setBackground(bBg);
            } else {
                badgeTv.setVisibility(View.GONE);
            }

            if (!post.text.isEmpty()) {
                bodyTv.setVisibility(View.VISIBLE);
                bodyTv.setText(post.text);
                bodyTv.setTextColor(pal.textPrimary);
            } else {
                bodyTv.setVisibility(View.VISIBLE);
                bodyTv.setText("[" + post.mediaBadge + "]");
                bodyTv.setTextColor(pal.textSecondary);
            }
        }
    }

    private static final class EmptyStateCard extends FrameLayout {
        private final LinearLayout box;
        private final TextView titleTv;
        private final TextView subTv;

        EmptyStateCard(Context context) {
            super(context);
            setPadding(dp(8), dp(24), dp(8), dp(24));
            box = new LinearLayout(context);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(dp(20), dp(22), dp(20), dp(22));
            addView(box, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            titleTv = new TextView(context);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setGravity(Gravity.CENTER);
            box.addView(titleTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            subTv = new TextView(context);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            subTv.setGravity(Gravity.CENTER);
            box.addView(subTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        void bind(String title, String sub, ColgramAeroStyler.Palette pal) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(18));
            bg.setColor(pal.cardSurface);
            bg.setStroke(Math.max(1, dp(0.8f)), pal.borderSubtle);
            box.setBackground(bg);
            titleTv.setText(title);
            titleTv.setTextColor(pal.textPrimary);
            subTv.setText(sub);
            subTv.setTextColor(pal.textSecondary);
        }
    }

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        ThemeDescription.ThemeDescriptionDelegate delegate = this::applyThemeToChrome;
        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, delegate, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_actionBarDefault));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_ITEMSCOLOR,
                null, null, null, null, Theme.key_actionBarDefaultIcon));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_TITLECOLOR,
                null, null, null, null, Theme.key_actionBarDefaultTitle));
        list.add(new ThemeDescription(actionBar, ThemeDescription.FLAG_AB_SELECTORCOLOR,
                null, null, null, null, Theme.key_actionBarDefaultSelector));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, null, Theme.key_listSelector));
        return list;
    }
}
