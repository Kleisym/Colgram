package org.telegram.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.blur3.DownscaleScrollableNoiseSuppressor;
import org.telegram.ui.Components.blur3.ViewGroupPartRenderer;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;
import org.telegram.ui.Components.blur3.source.BlurredBackgroundSourceRenderNode;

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
 * ColgramNewsFeedActivity — Native Telegram-grade "Новости" (Channel Feed) bottom tab.
 *
 * Integrates native Telegram Liquid Glass blur (getGlassSource + DownscaleScrollableNoiseSuppressor
 * + actionBar.setDrawBlurBackground / setAdaptiveBackground), balanced per-channel SQLite & network
 * queries with pagination, grouped album collages, rich MessageEntity formatting, real BackupImageView
 * media previews, reaction pills, comments/views/share footer actions, and a scroll-preserving
 * RecyclerView channel filter strip with mini-avatars.
 */
public class ColgramNewsFeedActivity extends BaseFragment
        implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate {

    private static final int ID_SEARCH = 1;
    private static final int ID_REFRESH = 2;

    private static final int MAX_CACHED_CHANNELS = 60;
    private static final int CACHED_PER_CHANNEL = 12;
    private static final int MAX_FEED_POSTS = 320;
    private static final int MAX_NETWORK_CHANNELS = 14;
    private static final int NETWORK_LIMIT_PER_CHANNEL = 10;
    private static final int PAGINATION_BATCH_CHANNELS = 6;
    private static final int PAGINATION_LIMIT_PER_CHANNEL = 8;
    private static final long MIN_NETWORK_REFRESH_MS = 20_000L;
    private static final int MAX_COLLAGE_ITEMS = 4;
    private static final int MAX_REACTION_PILLS = 5;
    private static final int EXPAND_TEXT_THRESHOLD = 280;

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

    private static final class MediaItem {
        final boolean isVideo;
        final boolean isRoundVideo;
        final int durationSec;
        final TLRPC.Photo photo;
        final TLRPC.PhotoSize fullSize;
        final TLRPC.PhotoSize strippedSize;
        final TLRPC.Document document;
        final TLRPC.PhotoSize docThumb;
        final TLRPC.Message parentMessage;

        MediaItem(boolean isVideo, boolean isRoundVideo, int durationSec,
                  TLRPC.Photo photo, TLRPC.PhotoSize fullSize, TLRPC.PhotoSize strippedSize,
                  TLRPC.Document document, TLRPC.PhotoSize docThumb, TLRPC.Message parentMessage) {
            this.isVideo = isVideo;
            this.isRoundVideo = isRoundVideo;
            this.durationSec = Math.max(0, durationSec);
            this.photo = photo;
            this.fullSize = fullSize;
            this.strippedSize = strippedSize;
            this.document = document;
            this.docThumb = docThumb;
            this.parentMessage = parentMessage;
        }
    }

    private static final class ReactionPill {
        final String emoji;
        final int count;
        final boolean chosen;

        ReactionPill(String emoji, int count, boolean chosen) {
            this.emoji = emoji;
            this.count = count;
            this.chosen = chosen;
        }
    }

    private static final class AttachmentSummary {
        final int iconRes;
        final String title;
        final String subtitle;

        AttachmentSummary(int iconRes, String title, String subtitle) {
            this.iconRes = iconRes;
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
        }
    }

    private static final class FeedPost {
        final long stableId;
        final long dialogId;
        final long chatId;
        final int msgId;
        final long groupedId;
        final int dateSec;
        final String channelTitle;
        final String channelUsername;
        final String plainText;
        final CharSequence formattedText;
        final List<MediaItem> mediaItems;
        final AttachmentSummary attachment;
        final List<ReactionPill> reactions;
        final int views;
        final boolean hasComments;
        final int commentsCount;

        FeedPost(long dialogId, long chatId, int msgId, long groupedId, int dateSec,
                 String channelTitle, String channelUsername, String plainText,
                 CharSequence formattedText, List<MediaItem> mediaItems,
                 AttachmentSummary attachment, List<ReactionPill> reactions,
                 int views, boolean hasComments, int commentsCount) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.msgId = msgId;
            this.groupedId = groupedId;
            this.dateSec = dateSec;
            this.channelTitle = channelTitle != null ? channelTitle : "";
            this.channelUsername = channelUsername != null ? channelUsername : "";
            this.plainText = plainText != null ? plainText : "";
            this.formattedText = formattedText != null ? formattedText : "";
            this.mediaItems = mediaItems != null ? mediaItems : Collections.emptyList();
            this.attachment = attachment;
            this.reactions = reactions != null ? reactions : Collections.emptyList();
            this.views = Math.max(0, views);
            this.hasComments = hasComments;
            this.commentsCount = Math.max(0, commentsCount);
            this.stableId = ((dialogId & 0xFFFFFFFFL) << 32) ^ (msgId & 0xFFFFFFFFL);
        }

        FeedPost mergeWith(FeedPost other) {
            if (other == null) {
                return this;
            }
            boolean takeOtherText = TextUtils.isEmpty(this.plainText) && !TextUtils.isEmpty(other.plainText);
            String nextPlain = takeOtherText ? other.plainText : this.plainText;
            CharSequence nextFormatted = takeOtherText ? other.formattedText : this.formattedText;

            List<MediaItem> combinedMedia = new ArrayList<>(this.mediaItems.size() + other.mediaItems.size());
            combinedMedia.addAll(this.mediaItems);
            for (int i = 0; i < other.mediaItems.size(); i++) {
                MediaItem item = other.mediaItems.get(i);
                if (item != null && !containsMediaMessage(combinedMedia, item)) {
                    combinedMedia.add(item);
                }
            }
            AttachmentSummary nextAtt = this.attachment != null ? this.attachment : other.attachment;
            List<ReactionPill> nextReactions = this.reactions.size() >= other.reactions.size()
                    ? this.reactions : other.reactions;
            int nextViews = Math.max(this.views, other.views);
            boolean nextComments = this.hasComments || other.hasComments;
            int nextCommentsCount = Math.max(this.commentsCount, other.commentsCount);
            int primaryMsgId = Math.min(this.msgId, other.msgId);
            int nextDate = Math.max(this.dateSec, other.dateSec);
            return new FeedPost(
                    dialogId, chatId, primaryMsgId, groupedId, nextDate,
                    channelTitle, channelUsername, nextPlain, nextFormatted,
                    combinedMedia, nextAtt, nextReactions,
                    nextViews, nextComments, nextCommentsCount);
        }

        private static boolean containsMediaMessage(List<MediaItem> list, MediaItem candidate) {
            if (candidate.parentMessage == null) {
                return false;
            }
            int cid = candidate.parentMessage.id;
            for (int i = 0; i < list.size(); i++) {
                MediaItem existing = list.get(i);
                if (existing.parentMessage != null && existing.parentMessage.id == cid) {
                    return true;
                }
            }
            return false;
        }
    }

    private boolean hasMainTabs;
    private volatile boolean destroyed;
    private long lastNetworkRefreshMs;
    private long lastTapMs;
    private long selectedChannelDialogId;
    private String searchQuery = "";
    private boolean refreshingNetwork;
    private boolean loadingOlderPage;
    private int networkRoundRobinOffset;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "colgram-news-feed");
        t.setDaemon(true);
        return t;
    });

    private final List<ChannelInfo> channels = new ArrayList<>();
    private final List<FeedPost> allPosts = new ArrayList<>();
    private final List<FeedPost> visiblePosts = new ArrayList<>();
    private final Set<Long> expandedPostIds = new HashSet<>();
    private final Map<Long, Integer> oldestMsgIdByDialog = new HashMap<>();
    private final Set<Integer> activeReqIds = Collections.synchronizedSet(new HashSet<>());

    private SizeNotifierFrameLayout rootContainer;
    private FrameLayout channelStripWrapper;
    private RecyclerListView channelStripView;
    private LinearLayoutManager channelStripLm;
    private ChannelStripAdapter channelStripAdapter;
    private View channelStripDivider;
    private TextView pullStatusBar;
    private GradientDrawable pullStatusBg;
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

    /* Native Telegram Blur3 / Liquid Glass */
    private final @Nullable DownscaleScrollableNoiseSuppressor scrollableViewNoiseSuppressor;
    private final @Nullable BlurredBackgroundSourceRenderNode iBlur3SourceGlassFrosted;
    private final @Nullable BlurredBackgroundSourceRenderNode iBlur3SourceGlass;
    private IBlur3Capture iBlur3Capture;
    private final ArrayList<RectF> iBlur3Positions = new ArrayList<>();
    private final RectF iBlur3PositionActionBar = new RectF();
    private final RectF iBlur3PositionMainTabs = new RectF();

    {
        iBlur3Positions.add(iBlur3PositionActionBar);
        iBlur3Positions.add(iBlur3PositionMainTabs);
    }

    public ColgramNewsFeedActivity() {
        this(null);
    }

    public ColgramNewsFeedActivity(Bundle args) {
        super(args);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            scrollableViewNoiseSuppressor = new DownscaleScrollableNoiseSuppressor();
            iBlur3SourceGlassFrosted = new BlurredBackgroundSourceRenderNode(null);
            iBlur3SourceGlass = new BlurredBackgroundSourceRenderNode(null);
        } else {
            scrollableViewNoiseSuppressor = null;
            iBlur3SourceGlassFrosted = null;
            iBlur3SourceGlass = null;
        }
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

    @Override
    public BlurredBackgroundSourceRenderNode getGlassSource() {
        return iBlur3SourceGlass;
    }

    private void blur3_InvalidateBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || scrollableViewNoiseSuppressor == null
                || iBlur3Capture == null
                || fragmentView == null) {
            return;
        }
        final int w = fragmentView.getMeasuredWidth();
        final int h = fragmentView.getMeasuredHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        final int topActionHeight = actionBar != null && actionBar.getMeasuredHeight() > 0
                ? actionBar.getMeasuredHeight()
                : (statusBarTop + ActionBar.getCurrentActionBarHeight());
        final int stripHeight = channelStripWrapper != null && channelStripWrapper.getMeasuredHeight() > 0
                ? channelStripWrapper.getMeasuredHeight()
                : dp(48);
        final int additionalList = dp(40);
        final int mainTabBottom = h - navBarBottom - dp(DialogsActivity.MAIN_TABS_MARGIN);
        final int mainTabTop = mainTabBottom - dp(DialogsActivity.MAIN_TABS_HEIGHT);

        iBlur3PositionActionBar.set(0, -additionalList, w, topActionHeight + stripHeight + additionalList);
        iBlur3PositionMainTabs.set(0, mainTabTop, w, mainTabBottom);
        iBlur3PositionMainTabs.inset(0, LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS) ? 0 : -dp(48));

        scrollableViewNoiseSuppressor.setupRenderNodes(iBlur3Positions, hasMainTabs ? 2 : 1);
        scrollableViewNoiseSuppressor.invalidateResultRenderNodes(iBlur3Capture, w, h);
    }

    private boolean isTouchInsideChips(MotionEvent ev) {
        if (ev == null || channelStripWrapper == null || channelStripWrapper.getVisibility() != View.VISIBLE) {
            return false;
        }
        Rect r = new Rect();
        return channelStripWrapper.getGlobalVisibleRect(r)
                && r.contains((int) ev.getRawX(), (int) ev.getRawY());
    }

    private void applyLayoutInsets() {
        int topOffset = hasMainTabs ? (statusBarTop + ActionBar.getCurrentActionBarHeight()) : 0;
        int stripHeight = (channelStripWrapper != null && channelStripWrapper.getVisibility() == View.VISIBLE)
                ? (channelStripWrapper.getMeasuredHeight() > 0 ? channelStripWrapper.getMeasuredHeight() : dp(48))
                : 0;

        if (channelStripWrapper != null && channelStripWrapper.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams slp = (FrameLayout.LayoutParams) channelStripWrapper.getLayoutParams();
            if (slp.topMargin != topOffset) {
                slp.topMargin = topOffset;
                channelStripWrapper.setLayoutParams(slp);
            }
        }

        if (pullStatusBar != null && pullStatusBar.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams plp = (FrameLayout.LayoutParams) pullStatusBar.getLayoutParams();
            int targetTop = topOffset + stripHeight + dp(6);
            if (plp.topMargin != targetTop) {
                plp.topMargin = targetTop;
                pullStatusBar.setLayoutParams(plp);
            }
        }

        if (listView != null) {
            int topPad = topOffset + stripHeight + dp(4);
            int bottomPad = navBarBottom + (hasMainTabs
                    ? (AndroidUtilities.dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS) + dp(12))
                    : dp(16));
            if (listView.getPaddingTop() != topPad || listView.getPaddingBottom() != bottomPad) {
                listView.setPadding(0, topPad, 0, bottomPad);
            }
        }
    }

    @Override
    public View createView(Context context) {
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        final boolean ru = isRuLocale();

        if (!hasMainTabs) {
            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        } else {
            actionBar.setOccupyStatusBar(true);
        }
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(ru ? "Новости" : "News");
        actionBar.setSubtitle(ru ? "Лента каналов" : "Channel feed");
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
        ActionBarMenuItem searchItem = menu.addItem(ID_SEARCH, R.drawable.msg_search)
                .setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onSearchCollapse() {
                        if (!TextUtils.isEmpty(searchQuery)) {
                            searchQuery = "";
                            applyChannelFilterAndNotify();
                            updateSubtitle();
                        }
                    }

                    @Override
                    public void onTextChanged(EditText editText) {
                        String next = editText != null && editText.getText() != null
                                ? editText.getText().toString().trim() : "";
                        if (!next.equals(searchQuery)) {
                            searchQuery = next;
                            applyChannelFilterAndNotify();
                            updateSubtitle();
                        }
                    }
                });
        searchItem.setSearchFieldHint(ru ? "Поиск по ленте каналов" : "Search channel feed");
        menu.addItem(ID_REFRESH, R.drawable.msg_retry)
                .setContentDescription(ru ? "Обновить ленту" : "Refresh feed");

        rootContainer = new SizeNotifierFrameLayout(context) {
            @Override
            protected void dispatchDraw(Canvas canvas) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && scrollableViewNoiseSuppressor != null) {
                    blur3_InvalidateBlur();
                    final int width = getMeasuredWidth();
                    final int height = getMeasuredHeight();
                    final int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider);
                    if (iBlur3SourceGlassFrosted != null && !iBlur3SourceGlassFrosted.inRecording()) {
                        final Canvas c = iBlur3SourceGlassFrosted.beginRecording(width, height);
                        c.drawColor(bgColor);
                        if (SharedConfig.chatBlurEnabled()) {
                            scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_FROSTED_GLASS);
                        }
                        iBlur3SourceGlassFrosted.endRecording();
                    }
                    if (iBlur3SourceGlass != null && !iBlur3SourceGlass.inRecording()) {
                        final Canvas c = iBlur3SourceGlass.beginRecording(width, height);
                        c.drawColor(bgColor);
                        if (SharedConfig.chatBlurEnabled()) {
                            scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);
                        }
                        iBlur3SourceGlass.endRecording();
                    }
                }
                super.dispatchDraw(canvas);
            }

            @Override
            public void drawBlurRect(Canvas canvas, float y, Rect rectTmp, Paint blurScrimPaint, boolean top) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                        || !SharedConfig.chatBlurEnabled()
                        || iBlur3SourceGlassFrosted == null) {
                    canvas.drawRect(rectTmp, blurScrimPaint);
                    return;
                }
                canvas.save();
                canvas.translate(0, -y);
                iBlur3SourceGlassFrosted.draw(canvas, rectTmp.left, rectTmp.top + y, rectTmp.right, rectTmp.bottom + y);
                canvas.restore();

                final int oldScrimAlpha = blurScrimPaint.getAlpha();
                blurScrimPaint.setAlpha(ChatActivity.ACTION_BAR_BLUR_ALPHA);
                canvas.drawRect(rectTmp, blurScrimPaint);
                blurScrimPaint.setAlpha(oldScrimAlpha);
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (ev != null) {
                    int action = ev.getActionMasked();
                    if (pullingDown && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                        pullingDown = false;
                        pullTracking = false;
                        if (action == MotionEvent.ACTION_UP && !refreshingNetwork && !channels.isEmpty()) {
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
                                && !refreshingNetwork && !channels.isEmpty() && !isTouchInsideChips(ev)) {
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
        rootContainer.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider));
        fragmentView = rootContainer;

        listView = new RecyclerListView(context, resourceProvider);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(layoutManager);
        listView.setVerticalScrollBarEnabled(false);
        listView.setClipToPadding(false);
        DefaultItemAnimator itemAnimator = new DefaultItemAnimator();
        itemAnimator.setDelayAnimations(false);
        itemAnimator.setSupportsChangeAnimations(false);
        itemAnimator.setMoveDuration(200L);
        itemAnimator.setAddDuration(180L);
        itemAnimator.setRemoveDuration(150L);
        itemAnimator.setTranslationInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        listView.setItemAnimator(itemAnimator);
        adapter = new FeedAdapter(context);
        adapter.setHasStableIds(true);
        listView.setAdapter(adapter);
        listView.addEdgeEffectListener(() -> listView.postOnAnimation(this::blur3_InvalidateBlur));
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                blur3_InvalidateBlur();
                if (dy > 0 && !loadingOlderPage && !refreshingNetwork && !visiblePosts.isEmpty()) {
                    int lastVisible = layoutManager.findLastVisibleItemPosition();
                    if (lastVisible >= visiblePosts.size() - 5) {
                        loadOlderPageFromNetwork();
                    }
                }
            }
        });
        listView.setOnItemClickListener((view, position) -> {
            if (destroyed || isFinishing()) {
                return;
            }
            if (visiblePosts.isEmpty()) {
                if (!channels.isEmpty() && TextUtils.isEmpty(searchQuery)) {
                    refreshFromNetwork(true);
                }
                return;
            }
            if (position < 0 || position >= visiblePosts.size()) {
                return;
            }
            openChannelPost(visiblePosts.get(position));
        });
        rootContainer.addView(listView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        iBlur3Capture = new ViewGroupPartRenderer(listView, rootContainer, listView::drawChild);

        /* Scroll-preserving horizontal RecyclerView channel filter bar */
        channelStripWrapper = new FrameLayout(context);
        channelStripView = new RecyclerListView(context, resourceProvider);
        channelStripLm = new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false);
        channelStripView.setLayoutManager(channelStripLm);
        channelStripView.setHorizontalScrollBarEnabled(false);
        channelStripView.setClipToPadding(false);
        channelStripView.setPadding(dp(10), dp(7), dp(10), dp(7));
        channelStripView.setItemAnimator(null);
        channelStripAdapter = new ChannelStripAdapter(context);
        channelStripAdapter.setHasStableIds(true);
        channelStripView.setAdapter(channelStripAdapter);
        channelStripView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position > channels.size()) {
                return;
            }
            long clickedDialogId = position == 0 ? 0L : channels.get(position - 1).dialogId;
            long nextSelected = (clickedDialogId != 0L && clickedDialogId == selectedChannelDialogId)
                    ? 0L : clickedDialogId;
            if (nextSelected != selectedChannelDialogId) {
                int oldPos = findChannelChipPosition(selectedChannelDialogId);
                selectedChannelDialogId = nextSelected;
                int newPos = findChannelChipPosition(selectedChannelDialogId);
                if (oldPos >= 0) {
                    channelStripAdapter.notifyItemChanged(oldPos);
                }
                if (newPos >= 0 && newPos != oldPos) {
                    channelStripAdapter.notifyItemChanged(newPos);
                }
                applyChannelFilterAndNotify();
                updateSubtitle();
                if (listView != null) {
                    listView.scrollToPosition(0);
                }
                if (selectedChannelDialogId != 0L && visiblePosts.size() < 4) {
                    refreshFromNetwork(false);
                }
            }
        });
        channelStripWrapper.addView(channelStripView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        channelStripDivider = new View(context);
        channelStripWrapper.addView(channelStripDivider, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM));

        rootContainer.addView(channelStripWrapper, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        pullStatusBg = new GradientDrawable();
        pullStatusBg.setCornerRadius(dp(999));
        pullStatusBar = new TextView(context);
        pullStatusBar.setGravity(Gravity.CENTER);
        pullStatusBar.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        pullStatusBar.setTypeface(AndroidUtilities.bold());
        pullStatusBar.setPadding(dp(16), dp(7), dp(16), dp(7));
        pullStatusBar.setElevation(dp(4));
        pullStatusBar.setBackground(pullStatusBg);
        pullStatusBar.setVisibility(View.GONE);
        rootContainer.addView(pullStatusBar, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL, 16, 0, 16, 0));

        actionBar.setDrawBlurBackground(rootContainer);
        actionBar.setAdaptiveBackground(listView);

        statusBarTop = AndroidUtilities.statusBarHeight;
        navBarBottom = AndroidUtilities.navigationBarHeight;
        applyLayoutInsets();
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (v, insets) -> {
            final Insets systemInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
            statusBarTop = systemInsets.top;
            navBarBottom = systemInsets.bottom;
            applyLayoutInsets();
            blur3_InvalidateBlur();
            return hasMainTabs ? WindowInsetsCompat.CONSUMED : insets;
        });

        applyThemeToChrome();
        loadFromCacheAndMaybeRefresh(true);
        return fragmentView;
    }

    private void openChannelPost(FeedPost post) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastTapMs < 280L) {
            return;
        }
        lastTapMs = now;
        Bundle args = new Bundle();
        args.putLong("chat_id", post.chatId);
        if (post.msgId > 0) {
            args.putInt("message_id", post.msgId);
        }
        presentFragment(new ChatActivity(args));
    }

    private void shareOrCopyPostLink(FeedPost post) {
        if (post == null || destroyed) {
            return;
        }
        if (!TextUtils.isEmpty(post.channelUsername) && post.msgId > 0) {
            String link = "https://t.me/" + post.channelUsername + "/" + post.msgId;
            AndroidUtilities.addToClipboard(link);
            ColgramUiKit.showNotice(this, R.drawable.msg_copy,
                    isRuLocale() ? "Ссылка на пост скопирована" : "Post link copied", false);
        } else {
            openChannelPost(post);
        }
    }

    private int findChannelChipPosition(long dialogId) {
        if (dialogId == 0L) {
            return 0;
        }
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).dialogId == dialogId) {
                return i + 1;
            }
        }
        return -1;
    }

    @Override
    public void onResume() {
        super.onResume();
        blur3_InvalidateBlur();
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
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        pullStatusBg.setColor(pal.cardSurface);
        pullStatusBg.setStroke(Math.max(1, dp(0.8f)), pal.borderSubtle);
        pullStatusBar.setText(text);
        pullStatusBar.setTextColor(pal.accentPrimary);
        pullStatusBar.setVisibility(View.VISIBLE);
    }

    private void applyThemeToChrome() {
        int bgWhite = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider);
        int bgGray = Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider);
        int titleColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider);
        int subColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider);
        int iconColor = Theme.getColor(Theme.key_actionBarDefaultIcon, resourceProvider);
        int dividerColor = Theme.getColor(Theme.key_divider, resourceProvider);

        if (actionBar != null) {
            actionBar.setBackgroundColor(bgWhite);
            actionBar.setTitleColor(titleColor);
            actionBar.setSubtitleColor(subColor);
            actionBar.setItemsColor(iconColor, false);
            actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarActionModeDefaultSelector, resourceProvider), false);
        }
        if (rootContainer != null) {
            rootContainer.setBackgroundColor(bgGray);
        }
        if (channelStripWrapper != null) {
            channelStripWrapper.setBackgroundColor((bgWhite & 0x00FFFFFF) | 0xF0000000);
        }
        if (channelStripDivider != null) {
            channelStripDivider.setBackgroundColor(dividerColor);
        }
        if (channelStripAdapter != null) {
            channelStripAdapter.notifyDataSetChanged();
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        blur3_InvalidateBlur();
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
            rebuildChannelChips();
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
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    long selfId = UserConfig.getInstance(currentAccount).getClientUserId();
                    /* Balanced per-channel query prevents 1 noisy channel from starving all others */
                    for (int i = 0; i < channelSnap.size(); i++) {
                        if (destroyed) {
                            break;
                        }
                        ChannelInfo ch = channelSnap.get(i);
                        SQLiteCursor cursor = null;
                        try {
                            cursor = db.queryFinalized(
                                    "SELECT mid, date, data FROM messages_v2 WHERE uid = "
                                            + ch.dialogId + " ORDER BY date DESC LIMIT " + CACHED_PER_CHANNEL);
                            while (cursor.next()) {
                                int mid = cursor.intValue(0);
                                int dateSec = cursor.intValue(1);
                                NativeByteBuffer data = cursor.byteBufferValue(2);
                                if (data == null) {
                                    continue;
                                }
                                try {
                                    TLRPC.Message msg = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                                    if (msg != null) {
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
                        } catch (Throwable ignored) {
                        } finally {
                            if (cursor != null) {
                                try {
                                    cursor.dispose();
                                } catch (Throwable ignored) {}
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}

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
                    rebuildOldestCursors();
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

    private void rebuildOldestCursors() {
        oldestMsgIdByDialog.clear();
        for (int i = 0; i < allPosts.size(); i++) {
            FeedPost p = allPosts.get(i);
            if (p.msgId <= 0) {
                continue;
            }
            Integer prev = oldestMsgIdByDialog.get(p.dialogId);
            if (prev == null || p.msgId < prev) {
                oldestMsgIdByDialog.put(p.dialogId, p.msgId);
            }
        }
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
            int total = channelSnap.size();
            int count = Math.min(MAX_NETWORK_CHANNELS, total);
            int start = total > 0 ? (networkRoundRobinOffset % total) : 0;
            for (int i = 0; i < count; i++) {
                targets.add(channelSnap.get((start + i) % total));
            }
            networkRoundRobinOffset = (start + count) % Math.max(1, total);
        }

        refreshingNetwork = true;
        lastNetworkRefreshMs = now;
        if (manual) {
            updatePullStatusBanner(isRuLocale() ? "Обновление ленты каналов…" : "Refreshing channel feed…", true);
        }

        fetchHistoryBatch(channelSnap, targets, 0, NETWORK_LIMIT_PER_CHANNEL, manual, false);
    }

    private void loadOlderPageFromNetwork() {
        if (destroyed || loadingOlderPage || refreshingNetwork || channels.isEmpty() || allPosts.size() >= MAX_FEED_POSTS) {
            return;
        }
        final List<ChannelInfo> channelSnap = new ArrayList<>(channels);
        final List<ChannelInfo> targets = new ArrayList<>();
        if (selectedChannelDialogId != 0) {
            for (int i = 0; i < channelSnap.size(); i++) {
                if (channelSnap.get(i).dialogId == selectedChannelDialogId) {
                    targets.add(channelSnap.get(i));
                    break;
                }
            }
        } else {
            int count = Math.min(PAGINATION_BATCH_CHANNELS, channelSnap.size());
            for (int i = 0; i < count; i++) {
                ChannelInfo ch = channelSnap.get(i);
                Integer oldest = oldestMsgIdByDialog.get(ch.dialogId);
                if (oldest != null && oldest > 1) {
                    targets.add(ch);
                }
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        loadingOlderPage = true;
        fetchHistoryBatch(channelSnap, targets, -1, PAGINATION_LIMIT_PER_CHANNEL, false, true);
    }

    private void fetchHistoryBatch(List<ChannelInfo> channelSnap, List<ChannelInfo> targets,
                                   int fixedOffsetId, int limitPerChannel, boolean manual, boolean isPagination) {
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final AtomicInteger remaining = new AtomicInteger(targets.size());
        final List<FeedPost> fetched = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < targets.size(); i++) {
            final ChannelInfo ch = targets.get(i);
            TLRPC.InputPeer peer = mc.getInputPeer(ch.dialogId);
            if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
                if (remaining.decrementAndGet() == 0) {
                    finishBatch(channelSnap, fetched, manual, isPagination);
                }
                continue;
            }
            int offsetId = fixedOffsetId;
            if (offsetId < 0) {
                Integer oldest = oldestMsgIdByDialog.get(ch.dialogId);
                offsetId = oldest != null ? oldest : 0;
            }
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = peer;
            req.limit = limitPerChannel;
            req.offset_id = offsetId;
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
                    finishBatch(channelSnap, fetched, manual, isPagination);
                }
            });
            reqIdHolder[0] = reqId;
            activeReqIds.add(reqId);
        }
    }

    private void finishBatch(List<ChannelInfo> channelSnap, List<FeedPost> fetched,
                             boolean manual, boolean isPagination) {
        if (isPagination) {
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
                        loadingOlderPage = false;
                        if (merged.size() > allPosts.size()) {
                            allPosts.clear();
                            allPosts.addAll(merged);
                            rebuildOldestCursors();
                            applyChannelFilterAndNotify();
                            updateSubtitle();
                        }
                    });
                });
            });
            return;
        }
        finishNetworkRefresh(channelSnap, fetched, manual);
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
                    rebuildOldestCursors();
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
        List<MediaItem> mediaList = extractMediaItems(msg);
        AttachmentSummary attachment = extractAttachmentSummary(msg.media);
        if (rawText.isEmpty() && mediaList.isEmpty() && attachment == null) {
            return null;
        }

        CharSequence formatted = buildFormattedText(rawText, msg.entities);
        List<ReactionPill> reactions = extractTopReactions(msg.reactions);
        boolean hasComments = msg.replies != null && msg.replies.comments;
        int commentsCount = msg.replies != null ? Math.max(0, msg.replies.replies) : 0;

        return new FeedPost(
                ch.dialogId,
                ch.chatId,
                msg.id,
                msg.grouped_id,
                msg.date,
                ch.title,
                ch.username,
                rawText,
                formatted,
                mediaList,
                attachment,
                reactions,
                msg.views,
                hasComments,
                commentsCount);
    }

    private static CharSequence buildFormattedText(String rawText, ArrayList<TLRPC.MessageEntity> entities) {
        if (TextUtils.isEmpty(rawText)) {
            return "";
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(rawText);
        if (entities != null && !entities.isEmpty()) {
            try {
                MessageObject.addEntitiesToText(sb, entities, false, true, false, false);
            } catch (Throwable ignored) {}
        }
        return sb;
    }

    private static List<MediaItem> extractMediaItems(TLRPC.Message msg) {
        if (msg == null || msg.media == null || msg.media instanceof TLRPC.TL_messageMediaEmpty) {
            return Collections.emptyList();
        }
        TLRPC.MessageMedia media = msg.media;
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null && media.photo.sizes != null) {
            TLRPC.PhotoSize full = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.dp(360));
            TLRPC.PhotoSize stripped = findStrippedSize(media.photo.sizes);
            if (full != null || stripped != null) {
                return Collections.singletonList(new MediaItem(
                        false, false, 0, media.photo, full, stripped, null, null, msg));
            }
        } else if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            TLRPC.Document doc = media.document;
            boolean isVideo = MessageObject.isVideoDocument(doc) || MessageObject.isGifDocument(doc);
            boolean isRound = isRoundVideoDoc(doc);
            if (isVideo || isRound || (doc.mime_type != null && doc.mime_type.startsWith("image/"))) {
                TLRPC.PhotoSize thumb = doc.thumbs != null
                        ? FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, AndroidUtilities.dp(320))
                        : null;
                TLRPC.PhotoSize stripped = doc.thumbs != null ? findStrippedSize(doc.thumbs) : null;
                int dur = extractDurationSec(doc);
                return Collections.singletonList(new MediaItem(
                        isVideo || isRound, isRound, dur, null, null, stripped, doc, thumb, msg));
            }
        } else if (media instanceof TLRPC.TL_messageMediaWebPage
                && media.webpage instanceof TLRPC.TL_webPage
                && media.webpage.photo != null
                && media.webpage.photo.sizes != null) {
            TLRPC.Photo photo = media.webpage.photo;
            TLRPC.PhotoSize full = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.dp(320));
            TLRPC.PhotoSize stripped = findStrippedSize(photo.sizes);
            if (full != null || stripped != null) {
                return Collections.singletonList(new MediaItem(
                        false, false, 0, photo, full, stripped, null, null, msg));
            }
        }
        return Collections.emptyList();
    }

    private static TLRPC.PhotoSize findStrippedSize(ArrayList<TLRPC.PhotoSize> sizes) {
        if (sizes == null) {
            return null;
        }
        for (int i = 0; i < sizes.size(); i++) {
            TLRPC.PhotoSize ps = sizes.get(i);
            if (ps instanceof TLRPC.TL_photoStrippedSize && ps.bytes != null && ps.bytes.length > 0) {
                return ps;
            }
        }
        return null;
    }

    private static boolean isRoundVideoDoc(TLRPC.Document doc) {
        if (doc == null || doc.attributes == null) {
            return false;
        }
        for (int i = 0; i < doc.attributes.size(); i++) {
            TLRPC.DocumentAttribute a = doc.attributes.get(i);
            if (a != null && a.round_message) {
                return true;
            }
        }
        return false;
    }

    private static int extractDurationSec(TLRPC.Document doc) {
        if (doc == null || doc.attributes == null) {
            return 0;
        }
        for (int i = 0; i < doc.attributes.size(); i++) {
            TLRPC.DocumentAttribute a = doc.attributes.get(i);
            if (a != null && a.duration > 0) {
                return (int) Math.round(a.duration);
            }
        }
        return 0;
    }

    private static String extractDocumentName(TLRPC.Document doc) {
        if (doc == null || doc.attributes == null) {
            return "";
        }
        for (int i = 0; i < doc.attributes.size(); i++) {
            TLRPC.DocumentAttribute a = doc.attributes.get(i);
            if (a != null && !TextUtils.isEmpty(a.file_name)) {
                return a.file_name;
            }
            if (a != null && !TextUtils.isEmpty(a.title)) {
                return a.title;
            }
        }
        return "";
    }

    private static AttachmentSummary extractAttachmentSummary(TLRPC.MessageMedia media) {
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return null;
        }
        boolean ru = isRuLocale();
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.TL_messageMediaPoll pollMedia = (TLRPC.TL_messageMediaPoll) media;
            if (pollMedia.poll != null) {
                String q = pollMedia.poll.question != null && !TextUtils.isEmpty(pollMedia.poll.question.text)
                        ? pollMedia.poll.question.text : (ru ? "Опрос в канале" : "Channel poll");
                int optCount = pollMedia.poll.answers != null ? pollMedia.poll.answers.size() : 0;
                String sub = optCount > 0
                        ? (ru ? ("Вариантов ответа: " + optCount) : (optCount + " options"))
                        : (ru ? "Нажмите, чтобы проголосовать" : "Tap to vote");
                return new AttachmentSummary(R.drawable.msg_info, q, sub);
            }
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage && media.webpage instanceof TLRPC.TL_webPage) {
            TLRPC.WebPage wp = media.webpage;
            String title = !TextUtils.isEmpty(wp.title) ? wp.title
                    : (!TextUtils.isEmpty(wp.site_name) ? wp.site_name : wp.display_url);
            String sub = !TextUtils.isEmpty(wp.description) ? wp.description
                    : (!TextUtils.isEmpty(wp.site_name) ? wp.site_name : wp.url);
            if (!TextUtils.isEmpty(title)) {
                return new AttachmentSummary(R.drawable.msg_openin, title, sub);
            }
        }
        if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            TLRPC.Document doc = media.document;
            boolean isVideoOrImage = MessageObject.isVideoDocument(doc)
                    || MessageObject.isGifDocument(doc)
                    || isRoundVideoDoc(doc)
                    || (doc.mime_type != null && doc.mime_type.startsWith("image/"));
            if (!isVideoOrImage) {
                boolean isAudio = doc.mime_type != null && doc.mime_type.startsWith("audio/");
                String name = extractDocumentName(doc);
                if (TextUtils.isEmpty(name)) {
                    name = isAudio ? (ru ? "Аудиозапись" : "Audio") : (ru ? "Файл" : "Document");
                }
                String sub = doc.size > 0 ? AndroidUtilities.formatFileSize(doc.size) : "";
                int dur = extractDurationSec(doc);
                if (dur > 0) {
                    String durStr = formatDuration(dur);
                    sub = sub.isEmpty() ? durStr : (durStr + " · " + sub);
                }
                return new AttachmentSummary(isAudio ? R.drawable.ic_action_play : R.drawable.msg_sendfile, name, sub);
            }
        }
        return null;
    }

    private static List<ReactionPill> extractTopReactions(TLRPC.MessageReactions mr) {
        if (mr == null || mr.results == null || mr.results.isEmpty()) {
            return Collections.emptyList();
        }
        List<ReactionPill> out = new ArrayList<>();
        for (int i = 0; i < mr.results.size() && out.size() < MAX_REACTION_PILLS; i++) {
            TLRPC.ReactionCount rc = mr.results.get(i);
            if (rc == null || rc.count <= 0 || rc.reaction == null) {
                continue;
            }
            String emoji = null;
            if (rc.reaction instanceof TLRPC.TL_reactionEmoji) {
                emoji = ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon;
            } else if (rc.reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                emoji = "✦";
            }
            if (!TextUtils.isEmpty(emoji)) {
                out.add(new ReactionPill(emoji, rc.count, rc.chosen));
            }
        }
        return out;
    }

    private static List<FeedPost> mergeAndSortPosts(List<FeedPost> a, List<FeedPost> b) {
        Map<String, FeedPost> byKey = new LinkedHashMap<>();
        insertAllMerged(byKey, a);
        insertAllMerged(byKey, b);
        List<FeedPost> merged = new ArrayList<>(byKey.values());
        Collections.sort(merged, (p1, p2) -> {
            int cmp = Integer.compare(p2.dateSec, p1.dateSec);
            return cmp != 0 ? cmp : Integer.compare(p2.msgId, p1.msgId);
        });
        if (merged.size() > MAX_FEED_POSTS) {
            return new ArrayList<>(merged.subList(0, MAX_FEED_POSTS));
        }
        return merged;
    }

    private static void insertAllMerged(Map<String, FeedPost> map, List<FeedPost> list) {
        if (list == null) {
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            FeedPost p = list.get(i);
            if (p == null) {
                continue;
            }
            String key = p.groupedId != 0L
                    ? (p.dialogId + ":g:" + p.groupedId)
                    : (p.dialogId + ":m:" + p.msgId);
            FeedPost existing = map.get(key);
            map.put(key, existing == null ? p : existing.mergeWith(p));
        }
    }

    private void updateSubtitle() {
        if (actionBar == null) {
            return;
        }
        boolean ru = isRuLocale();
        if (channels.isEmpty()) {
            actionBar.setSubtitle(ru ? "Нет подписок на каналы" : "No subscribed channels");
        } else if (!TextUtils.isEmpty(searchQuery)) {
            actionBar.setSubtitle(ru
                    ? ("Найдено: " + visiblePosts.size())
                    : ("Found: " + visiblePosts.size()));
        } else if (selectedChannelDialogId != 0L) {
            String title = "";
            for (int i = 0; i < channels.size(); i++) {
                if (channels.get(i).dialogId == selectedChannelDialogId) {
                    title = channels.get(i).title;
                    break;
                }
            }
            actionBar.setSubtitle(title + " · " + visiblePosts.size());
        } else {
            actionBar.setSubtitle(ru
                    ? (channels.size() + " каналов · " + visiblePosts.size() + " постов")
                    : (channels.size() + " channels · " + visiblePosts.size() + " posts"));
        }
    }

    private void rebuildChannelChips() {
        if (channelStripWrapper != null) {
            channelStripWrapper.setVisibility(channels.isEmpty() ? View.GONE : View.VISIBLE);
        }
        applyLayoutInsets();
        if (channelStripAdapter != null) {
            channelStripAdapter.notifyDataSetChanged();
        }
    }

    private TextView makeChip(Context ctx, String label, boolean active,
                              ColgramAeroStyler.Palette pal, Runnable onClick) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setMinHeight(dp(32));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMaxWidth(dp(168));
        tv.setTextColor(active ? ColgramThemePolicy.contrastInkOn(pal.accentPrimary) : pal.textPrimary);
        if (onClick != null) {
            tv.setOnClickListener(v -> onClick.run());
        }
        return tv;
    }

    private void applyChannelFilterAndNotify() {
        visiblePosts.clear();
        String q = searchQuery != null ? searchQuery.toLowerCase(Locale.ROOT) : "";
        for (int i = 0; i < allPosts.size(); i++) {
            FeedPost p = allPosts.get(i);
            if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                continue;
            }
            if (!q.isEmpty()) {
                boolean hit = p.channelTitle.toLowerCase(Locale.ROOT).contains(q)
                        || p.plainText.toLowerCase(Locale.ROOT).contains(q)
                        || (p.attachment != null && p.attachment.title.toLowerCase(Locale.ROOT).contains(q));
                if (!hit) {
                    continue;
                }
            }
            visiblePosts.add(p);
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        blur3_InvalidateBlur();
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

    private static String formatDuration(int sec) {
        int m = sec / 60;
        int s = sec % 60;
        return String.format(Locale.US, "%d:%02d", m, s);
    }

    private static BitmapDrawable decodeStrippedThumb(TLRPC.PhotoSize strippedSize) {
        if (strippedSize == null || strippedSize.bytes == null || strippedSize.bytes.length == 0) {
            return null;
        }
        try {
            Bitmap bmp = ImageLoader.getStrippedPhotoBitmap(strippedSize.bytes, "b");
            if (bmp != null) {
                return new BitmapDrawable(ApplicationLoader.applicationContext.getResources(), bmp);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void bindMediaToImageView(BackupImageView iv, MediaItem item, String filter, int placeholderColor) {
        if (iv == null || item == null) {
            return;
        }
        Drawable thumb = decodeStrippedThumb(item.strippedSize);
        if (thumb == null) {
            GradientDrawable fallback = new GradientDrawable();
            fallback.setColor(placeholderColor);
            fallback.setCornerRadius(dp(10));
            thumb = fallback;
        }
        if (item.photo != null && item.fullSize != null) {
            ImageLocation loc = ImageLocation.getForPhoto(item.fullSize, item.photo);
            iv.setImage(loc, filter, thumb, item.parentMessage);
        } else if (item.document != null && item.docThumb != null) {
            ImageLocation loc = ImageLocation.getForDocument(item.docThumb, item.document);
            iv.setImage(loc, filter, thumb, item.parentMessage);
        } else if (item.document != null) {
            ImageLocation loc = ImageLocation.getForDocument(item.document);
            iv.setImage(loc, filter, thumb, item.parentMessage);
        } else {
            iv.setImageDrawable(thumb);
        }
    }

    /* =========================================================================
       Horizontal Channel Filter Strip Adapter (Avatar + Title Pills)
       ========================================================================= */

    private final class ChannelStripAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ChannelStripAdapter(Context context) {
            this.mContext = context;
        }

        @Override
        public int getItemCount() {
            return channels.isEmpty() ? 0 : (1 + channels.size());
        }

        @Override
        public long getItemId(int position) {
            if (position == 0) {
                return 0L;
            }
            int idx = position - 1;
            return (idx >= 0 && idx < channels.size()) ? channels.get(idx).dialogId : position;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            ChannelChipView chip = new ChannelChipView(mContext);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(7);
            chip.setLayoutParams(lp);
            return new RecyclerListView.Holder(chip);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            ChannelChipView chip = (ChannelChipView) holder.itemView;
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
            if (position == 0) {
                chip.bindAll(isRuLocale() ? "Все" : "All", selectedChannelDialogId == 0L, pal);
                return;
            }
            ChannelInfo ch = channels.get(position - 1);
            TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(ch.chatId);
            chip.bindChannel(ch, chat, selectedChannelDialogId == ch.dialogId, pal);
        }
    }

    private final class ChannelChipView extends LinearLayout {
        private final GradientDrawable pillBg = new GradientDrawable();
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final ImageView allIconView;
        private final TextView labelView;

        ChannelChipView(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(7), dp(4), dp(12), dp(4));
            pillBg.setCornerRadius(dp(999));
            setBackground(pillBg);

            allIconView = new ImageView(context);
            allIconView.setImageResource(R.drawable.msg_channel);
            allIconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            addView(allIconView, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 4, 0, 6, 0));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(11));
            addView(avatarView, LayoutHelper.createLinear(22, 22, Gravity.CENTER_VERTICAL, 0, 0, 7, 0));

            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
            labelView = makeChip(context, "", false, pal, null);
            labelView.setSingleLine(true);
            addView(labelView, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        }

        void bindAll(String label, boolean active, ColgramAeroStyler.Palette pal) {
            avatarView.setVisibility(View.GONE);
            allIconView.setVisibility(View.VISIBLE);
            styleChip(label, active, pal);
            int iconInk = active ? ColgramThemePolicy.contrastInkOn(pal.accentPrimary) : pal.accentPrimary;
            allIconView.setColorFilter(new PorterDuffColorFilter(iconInk, PorterDuff.Mode.SRC_IN));
        }

        void bindChannel(ChannelInfo ch, TLRPC.Chat chat, boolean active, ColgramAeroStyler.Palette pal) {
            allIconView.setVisibility(View.GONE);
            avatarView.setVisibility(View.VISIBLE);
            if (chat != null) {
                avatarDrawable.setInfo(chat);
                avatarView.setForUserOrChat(chat, avatarDrawable);
            } else {
                avatarDrawable.setInfo(ch.chatId, ch.title, null);
                avatarView.setImageDrawable(avatarDrawable);
            }
            styleChip(ch.title, active, pal);
        }

        private void styleChip(String label, boolean active, ColgramAeroStyler.Palette pal) {
            labelView.setText(label);
            if (active) {
                pillBg.setColor(pal.accentPrimary);
                pillBg.setStroke(0, 0);
                labelView.setTextColor(ColgramThemePolicy.contrastInkOn(pal.accentPrimary));
            } else {
                int bg = Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider);
                pillBg.setColor(bg);
                pillBg.setStroke(Math.max(1, dp(0.7f)), pal.borderSubtle);
                labelView.setTextColor(pal.textPrimary);
            }
        }
    }

    /* =========================================================================
       Telegram-Native Channel Feed Adapter & Pooled Post Card
       ========================================================================= */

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
        public long getItemId(int position) {
            if (visiblePosts.isEmpty()) {
                return -1L;
            }
            return visiblePosts.get(position).stableId;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == 0 || !channels.isEmpty();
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
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
            if (holder.getItemViewType() == 1) {
                EmptyStateCard empty = (EmptyStateCard) holder.itemView;
                boolean ru = isRuLocale();
                String title;
                String sub;
                if (channels.isEmpty()) {
                    title = ru ? "Нет подписанных каналов" : "No subscribed channels";
                    sub = ru ? "Подпишитесь на каналы Telegram — их публикации появятся здесь в единой ленте."
                            : "Subscribe to Telegram channels to read their updates here in one unified feed.";
                } else if (!TextUtils.isEmpty(searchQuery)) {
                    title = ru ? "Ничего не найдено" : "No matching posts";
                    sub = ru ? ("По запросу «" + searchQuery + "» публикаций нет.")
                            : ("No posts matched \"" + searchQuery + "\".");
                } else {
                    title = ru ? "Посты пока не загружены" : "No cached channel posts yet";
                    sub = ru ? "Нажмите здесь или потяните вниз, чтобы загрузить свежие публикации каналов."
                            : "Tap here or pull down to fetch recent channel updates.";
                }
                empty.bind(title, sub, pal);
                return;
            }
            FeedPost post = visiblePosts.get(position);
            FeedPostCard card = (FeedPostCard) holder.itemView;
            TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(post.chatId);
            card.bind(post, chat, pal, expandedPostIds.contains(post.stableId));
        }
    }

    private final class FeedPostCard extends FrameLayout {
        private final LinearLayout cardBox;
        private final GradientDrawable cardBg = new GradientDrawable();
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView channelTitleTv;
        private final TextView metaTv;
        private final ImageView openChannelIcon;

        private final FrameLayout singleMediaContainer;
        private final BackupImageView singleMediaView;
        private final LinearLayout videoBadgeRow;
        private final GradientDrawable videoBadgeBg = new GradientDrawable();
        private final ImageView videoPlayIcon;
        private final TextView videoDurationTv;

        private final LinearLayout collageContainer;
        private final LinearLayout collageRowTop;
        private final LinearLayout collageRowBottom;
        private final BackupImageView[] collageViews = new BackupImageView[MAX_COLLAGE_ITEMS];
        private final FrameLayout[] collageCells = new FrameLayout[MAX_COLLAGE_ITEMS];
        private final TextView collageMoreOverlay;

        private final LinearLayout attachmentBox;
        private final GradientDrawable attachmentBg = new GradientDrawable();
        private final View attachmentStripe;
        private final ImageView attachmentIcon;
        private final TextView attachmentTitleTv;
        private final TextView attachmentSubTv;

        private final TextView bodyTv;
        private final TextView expandTv;

        private final LinearLayout reactionsRow;
        private final TextView[] reactionViews = new TextView[MAX_REACTION_PILLS];
        private final GradientDrawable[] reactionBgs = new GradientDrawable[MAX_REACTION_PILLS];

        private final View footerDivider;
        private final LinearLayout footerRow;
        private final LinearLayout commentsBtn;
        private final ImageView commentsIcon;
        private final TextView commentsTv;
        private final ImageView shareBtn;
        private final ImageView viewsIcon;
        private final TextView viewsTv;

        private FeedPost boundPost;

        FeedPostCard(Context context) {
            super(context);
            setPadding(dp(8), dp(4), dp(8), dp(4));

            cardBox = new LinearLayout(context);
            cardBox.setOrientation(LinearLayout.VERTICAL);
            cardBg.setCornerRadius(dp(16));
            cardBox.setBackground(cardBg);
            cardBox.setForeground(Theme.getSelectorDrawable(false));
            addView(cardBox, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Header: 38dp channel avatar + title + handle/time + chevron */
            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            headerRow.setPadding(dp(14), dp(12), dp(12), dp(8));
            cardBox.addView(headerRow, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(19));
            headerRow.addView(avatarView, LayoutHelper.createLinear(38, 38, 0, 0, 11, 0));

            LinearLayout titleCol = new LinearLayout(context);
            titleCol.setOrientation(LinearLayout.VERTICAL);
            headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            channelTitleTv = new TextView(context);
            channelTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
            channelTitleTv.setTypeface(AndroidUtilities.bold());
            channelTitleTv.setMaxLines(1);
            channelTitleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(channelTitleTv);

            metaTv = new TextView(context);
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            metaTv.setMaxLines(1);
            metaTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(metaTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

            openChannelIcon = new ImageView(context);
            openChannelIcon.setImageResource(R.drawable.msg_openin);
            openChannelIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            openChannelIcon.setPadding(dp(6), dp(6), dp(6), dp(6));
            openChannelIcon.setOnClickListener(v -> openChannelPost(boundPost));
            headerRow.addView(openChannelIcon, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL));

            /* Single Media Preview (Photo / Video with play overlay) */
            singleMediaContainer = new FrameLayout(context);
            singleMediaContainer.setPadding(dp(12), 0, dp(12), dp(8));
            singleMediaContainer.setVisibility(View.GONE);
            singleMediaView = new BackupImageView(context);
            singleMediaView.setRoundRadius(dp(12));
            singleMediaContainer.addView(singleMediaView, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, 210));

            videoBadgeRow = new LinearLayout(context);
            videoBadgeRow.setOrientation(LinearLayout.HORIZONTAL);
            videoBadgeRow.setGravity(Gravity.CENTER_VERTICAL);
            videoBadgeRow.setPadding(dp(10), dp(5), dp(11), dp(5));
            videoBadgeBg.setCornerRadius(dp(999));
            videoBadgeBg.setColor(0xA6000000);
            videoBadgeRow.setBackground(videoBadgeBg);
            videoPlayIcon = new ImageView(context);
            videoPlayIcon.setImageResource(R.drawable.ic_action_play);
            videoPlayIcon.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
            videoBadgeRow.addView(videoPlayIcon, LayoutHelper.createLinear(14, 14, Gravity.CENTER_VERTICAL, 0, 0, 5, 0));
            videoDurationTv = new TextView(context);
            videoDurationTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            videoDurationTv.setTypeface(AndroidUtilities.bold());
            videoDurationTv.setTextColor(Color.WHITE);
            videoBadgeRow.addView(videoDurationTv);
            singleMediaContainer.addView(videoBadgeRow, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.LEFT | Gravity.BOTTOM, 10, 0, 0, 10));
            cardBox.addView(singleMediaContainer, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Album Collage Container (2..4+ photos/videos) */
            collageContainer = new LinearLayout(context);
            collageContainer.setOrientation(LinearLayout.VERTICAL);
            collageContainer.setPadding(dp(12), 0, dp(12), dp(8));
            collageContainer.setVisibility(View.GONE);

            collageRowTop = new LinearLayout(context);
            collageRowTop.setOrientation(LinearLayout.HORIZONTAL);
            collageContainer.addView(collageRowTop, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, 136));

            collageRowBottom = new LinearLayout(context);
            collageRowBottom.setOrientation(LinearLayout.HORIZONTAL);
            collageContainer.addView(collageRowBottom, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, 118, 0, 3, 0, 0));

            for (int i = 0; i < MAX_COLLAGE_ITEMS; i++) {
                FrameLayout cell = new FrameLayout(context);
                BackupImageView tile = new BackupImageView(context);
                tile.setRoundRadius(dp(10));
                cell.addView(tile, LayoutHelper.createFrame(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
                collageCells[i] = cell;
                collageViews[i] = tile;
                LinearLayout targetRow = i < 2 ? collageRowTop : collageRowBottom;
                int leftMargin = (i % 2 == 1) ? 3 : 0;
                targetRow.addView(cell, LayoutHelper.createLinear(
                        0, LayoutHelper.MATCH_PARENT, 1f, leftMargin, 0, 0, 0));
            }
            collageMoreOverlay = new TextView(context);
            collageMoreOverlay.setGravity(Gravity.CENTER);
            collageMoreOverlay.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
            collageMoreOverlay.setTypeface(AndroidUtilities.bold());
            collageMoreOverlay.setTextColor(Color.WHITE);
            collageMoreOverlay.setBackgroundColor(0x88000000);
            collageMoreOverlay.setVisibility(View.GONE);
            collageCells[3].addView(collageMoreOverlay, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            cardBox.addView(collageContainer, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Structured Attachment Card (Link preview / Poll / Document / Audio) */
            attachmentBox = new LinearLayout(context);
            attachmentBox.setOrientation(LinearLayout.HORIZONTAL);
            attachmentBox.setGravity(Gravity.CENTER_VERTICAL);
            attachmentBox.setPadding(dp(10), dp(8), dp(12), dp(8));
            attachmentBg.setCornerRadius(dp(10));
            attachmentBox.setBackground(attachmentBg);
            attachmentBox.setVisibility(View.GONE);

            attachmentStripe = new View(context);
            attachmentBox.addView(attachmentStripe, LayoutHelper.createLinear(
                    3, LayoutHelper.MATCH_PARENT, 0, 0, 9, 0));

            attachmentIcon = new ImageView(context);
            attachmentIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            attachmentBox.addView(attachmentIcon, LayoutHelper.createLinear(
                    22, 22, Gravity.CENTER_VERTICAL, 0, 0, 9, 0));

            LinearLayout attTextCol = new LinearLayout(context);
            attTextCol.setOrientation(LinearLayout.VERTICAL);
            attachmentBox.addView(attTextCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            attachmentTitleTv = new TextView(context);
            attachmentTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            attachmentTitleTv.setTypeface(AndroidUtilities.bold());
            attachmentTitleTv.setMaxLines(2);
            attachmentTitleTv.setEllipsize(TextUtils.TruncateAt.END);
            attTextCol.addView(attachmentTitleTv);

            attachmentSubTv = new TextView(context);
            attachmentSubTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            attachmentSubTv.setMaxLines(2);
            attachmentSubTv.setEllipsize(TextUtils.TruncateAt.END);
            attTextCol.addView(attachmentSubTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            cardBox.addView(attachmentBox, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 8));

            /* Rich Post Body Text (preserves line breaks + entities) */
            bodyTv = new TextView(context);
            bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            bodyTv.setLineSpacing(dp(2.5f), 1f);
            bodyTv.setEllipsize(TextUtils.TruncateAt.END);
            bodyTv.setPadding(dp(14), 0, dp(14), dp(4));
            cardBox.addView(bodyTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            expandTv = new TextView(context);
            expandTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            expandTv.setTypeface(AndroidUtilities.bold());
            expandTv.setPadding(dp(14), dp(2), dp(14), dp(6));
            expandTv.setVisibility(View.GONE);
            expandTv.setOnClickListener(v -> {
                if (boundPost == null) {
                    return;
                }
                long sid = boundPost.stableId;
                if (expandedPostIds.contains(sid)) {
                    expandedPostIds.remove(sid);
                } else {
                    expandedPostIds.add(sid);
                }
                int pos = visiblePosts.indexOf(boundPost);
                if (pos >= 0 && adapter != null) {
                    adapter.notifyItemChanged(pos);
                }
            });
            cardBox.addView(expandTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            /* Pooled Reaction Pills Row (0 allocations in bind) */
            reactionsRow = new LinearLayout(context);
            reactionsRow.setOrientation(LinearLayout.HORIZONTAL);
            reactionsRow.setGravity(Gravity.CENTER_VERTICAL);
            reactionsRow.setPadding(dp(14), dp(4), dp(14), dp(8));
            reactionsRow.setVisibility(View.GONE);
            for (int i = 0; i < MAX_REACTION_PILLS; i++) {
                TextView pill = new TextView(context);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                pill.setTypeface(AndroidUtilities.bold());
                pill.setPadding(dp(9), dp(4), dp(9), dp(4));
                pill.setSingleLine(true);
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(999));
                pill.setBackground(bg);
                pill.setVisibility(View.GONE);
                reactionViews[i] = pill;
                reactionBgs[i] = bg;
                reactionsRow.addView(pill, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            }
            cardBox.addView(reactionsRow, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Telegram Footer Action Bar (Comments / Open Post + Share + Views) */
            footerDivider = new View(context);
            cardBox.addView(footerDivider, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, 1, 14, 2, 14, 0));

            footerRow = new LinearLayout(context);
            footerRow.setOrientation(LinearLayout.HORIZONTAL);
            footerRow.setGravity(Gravity.CENTER_VERTICAL);
            footerRow.setPadding(dp(10), dp(6), dp(14), dp(8));
            cardBox.addView(footerRow, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            commentsBtn = new LinearLayout(context);
            commentsBtn.setOrientation(LinearLayout.HORIZONTAL);
            commentsBtn.setGravity(Gravity.CENTER_VERTICAL);
            commentsBtn.setPadding(dp(6), dp(4), dp(10), dp(4));
            commentsBtn.setOnClickListener(v -> openChannelPost(boundPost));
            commentsIcon = new ImageView(context);
            commentsIcon.setImageResource(R.drawable.msg_discuss);
            commentsIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            commentsBtn.addView(commentsIcon, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
            commentsTv = new TextView(context);
            commentsTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            commentsTv.setTypeface(AndroidUtilities.bold());
            commentsTv.setSingleLine(true);
            commentsBtn.addView(commentsTv);
            footerRow.addView(commentsBtn, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            shareBtn = new ImageView(context);
            shareBtn.setImageResource(R.drawable.msg_forward);
            shareBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            shareBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
            shareBtn.setOnClickListener(v -> shareOrCopyPostLink(boundPost));
            footerRow.addView(shareBtn, LayoutHelper.createLinear(
                    34, 30, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));

            View spacer = new View(context);
            footerRow.addView(spacer, LayoutHelper.createLinear(0, 1, 1f));

            viewsIcon = new ImageView(context);
            viewsIcon.setImageResource(R.drawable.msg_views);
            viewsIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            footerRow.addView(viewsIcon, LayoutHelper.createLinear(
                    15, 15, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));

            viewsTv = new TextView(context);
            viewsTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            viewsTv.setSingleLine(true);
            footerRow.addView(viewsTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        }

        void bind(FeedPost post, TLRPC.Chat chat, ColgramAeroStyler.Palette pal, boolean expanded) {
            boundPost = post;
            boolean ru = isRuLocale();
            int cardSurface = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider);
            int dividerColor = Theme.getColor(Theme.key_divider, resourceProvider);
            int accentColor = pal.accentPrimary;
            int softAccent = (accentColor & 0x00FFFFFF) | (pal.dark ? 0x26000000 : 0x16000000);
            int placeholderColor = (pal.textSecondary & 0x00FFFFFF) | (pal.dark ? 0x24000000 : 0x18000000);

            cardBg.setColor(cardSurface);
            cardBg.setStroke(Math.max(1, dp(0.6f)), pal.borderSubtle);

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
            String handle = !TextUtils.isEmpty(post.channelUsername) ? ("@" + post.channelUsername) : "";
            metaTv.setText(handle.isEmpty() ? dateStr : (handle + " · " + dateStr));
            metaTv.setTextColor(pal.textSecondary);
            openChannelIcon.setColorFilter(new PorterDuffColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN));

            /* Media rendering: single preview or 2..4+ album collage */
            int mediaCount = post.mediaItems.size();
            if (mediaCount == 1) {
                singleMediaContainer.setVisibility(View.VISIBLE);
                collageContainer.setVisibility(View.GONE);
                MediaItem item = post.mediaItems.get(0);
                bindMediaToImageView(singleMediaView, item, "360_240", placeholderColor);
                if (item.isVideo) {
                    videoBadgeRow.setVisibility(View.VISIBLE);
                    videoDurationTv.setText(item.durationSec > 0
                            ? formatDuration(item.durationSec)
                            : (ru ? "Видео" : "Video"));
                } else {
                    videoBadgeRow.setVisibility(View.GONE);
                }
            } else if (mediaCount >= 2) {
                singleMediaContainer.setVisibility(View.GONE);
                collageContainer.setVisibility(View.VISIBLE);
                collageRowBottom.setVisibility(mediaCount > 2 ? View.VISIBLE : View.GONE);
                for (int i = 0; i < MAX_COLLAGE_ITEMS; i++) {
                    if (i < mediaCount) {
                        collageCells[i].setVisibility(View.VISIBLE);
                        bindMediaToImageView(collageViews[i], post.mediaItems.get(i), "200_160", placeholderColor);
                    } else {
                        collageCells[i].setVisibility(View.GONE);
                        collageViews[i].clearImage();
                    }
                }
                if (mediaCount > MAX_COLLAGE_ITEMS) {
                    collageMoreOverlay.setText("+" + (mediaCount - MAX_COLLAGE_ITEMS));
                    collageMoreOverlay.setVisibility(View.VISIBLE);
                } else {
                    collageMoreOverlay.setVisibility(View.GONE);
                }
            } else {
                singleMediaContainer.setVisibility(View.GONE);
                collageContainer.setVisibility(View.GONE);
                singleMediaView.clearImage();
            }

            /* Structured Attachment Card */
            if (post.attachment != null) {
                attachmentBox.setVisibility(View.VISIBLE);
                attachmentBg.setColor(softAccent);
                attachmentStripe.setBackgroundColor(accentColor);
                attachmentIcon.setImageResource(post.attachment.iconRes);
                attachmentIcon.setColorFilter(new PorterDuffColorFilter(accentColor, PorterDuff.Mode.SRC_IN));
                attachmentTitleTv.setText(post.attachment.title);
                attachmentTitleTv.setTextColor(pal.textPrimary);
                if (!TextUtils.isEmpty(post.attachment.subtitle)) {
                    attachmentSubTv.setVisibility(View.VISIBLE);
                    attachmentSubTv.setText(post.attachment.subtitle);
                    attachmentSubTv.setTextColor(pal.textSecondary);
                } else {
                    attachmentSubTv.setVisibility(View.GONE);
                }
            } else {
                attachmentBox.setVisibility(View.GONE);
            }

            /* Rich Post Body Text */
            if (!TextUtils.isEmpty(post.formattedText)) {
                bodyTv.setVisibility(View.VISIBLE);
                bodyTv.setTextColor(pal.textPrimary);
                bodyTv.setLinkTextColor(accentColor);
                bodyTv.setMaxLines(expanded ? 60 : 6);
                bodyTv.setText(post.formattedText);

                boolean needsExpand = post.plainText.length() > EXPAND_TEXT_THRESHOLD
                        || countNewlines(post.plainText) >= 5;
                if (needsExpand) {
                    expandTv.setVisibility(View.VISIBLE);
                    expandTv.setTextColor(accentColor);
                    expandTv.setText(expanded
                            ? (ru ? "Свернуть" : "Show less")
                            : (ru ? "Показать полностью" : "Read more"));
                } else {
                    expandTv.setVisibility(View.GONE);
                }
            } else {
                bodyTv.setVisibility(View.GONE);
                expandTv.setVisibility(View.GONE);
            }

            /* Reaction Pills */
            if (!post.reactions.isEmpty()) {
                reactionsRow.setVisibility(View.VISIBLE);
                for (int i = 0; i < MAX_REACTION_PILLS; i++) {
                    if (i < post.reactions.size()) {
                        ReactionPill rp = post.reactions.get(i);
                        reactionViews[i].setVisibility(View.VISIBLE);
                        reactionViews[i].setText(rp.emoji + " " + formatViews(rp.count));
                        if (rp.chosen) {
                            reactionBgs[i].setColor(accentColor);
                            reactionViews[i].setTextColor(ColgramThemePolicy.contrastInkOn(accentColor));
                        } else {
                            reactionBgs[i].setColor(softAccent);
                            reactionViews[i].setTextColor(accentColor);
                        }
                    } else {
                        reactionViews[i].setVisibility(View.GONE);
                    }
                }
            } else {
                reactionsRow.setVisibility(View.GONE);
            }

            /* Footer Action Bar */
            footerDivider.setBackgroundColor(dividerColor);
            commentsIcon.setColorFilter(new PorterDuffColorFilter(accentColor, PorterDuff.Mode.SRC_IN));
            commentsTv.setTextColor(accentColor);
            if (post.hasComments) {
                commentsIcon.setImageResource(R.drawable.msg_discuss);
                commentsTv.setText(post.commentsCount > 0
                        ? (ru ? ("Комментарии · " + formatViews(post.commentsCount)) : ("Comments · " + formatViews(post.commentsCount)))
                        : (ru ? "Комментарии" : "Comments"));
            } else {
                commentsIcon.setImageResource(R.drawable.msg_openin);
                commentsTv.setText(ru ? "Открыть пост" : "Open post");
            }
            shareBtn.setColorFilter(new PorterDuffColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN));

            String viewsStr = formatViews(post.views);
            if (!viewsStr.isEmpty()) {
                viewsIcon.setVisibility(View.VISIBLE);
                viewsTv.setVisibility(View.VISIBLE);
                viewsIcon.setColorFilter(new PorterDuffColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN));
                viewsTv.setText(viewsStr);
                viewsTv.setTextColor(pal.textSecondary);
            } else {
                viewsIcon.setVisibility(View.GONE);
                viewsTv.setVisibility(View.GONE);
            }
        }

        private int countNewlines(String s) {
            int n = 0;
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) == '\n') {
                    n++;
                }
            }
            return n;
        }
    }

    private final class EmptyStateCard extends FrameLayout {
        private final LinearLayout box;
        private final GradientDrawable bg = new GradientDrawable();
        private final ImageView iconView;
        private final TextView titleTv;
        private final TextView subTv;

        EmptyStateCard(Context context) {
            super(context);
            setPadding(dp(14), dp(28), dp(14), dp(28));
            box = new LinearLayout(context);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            box.setPadding(dp(22), dp(24), dp(22), dp(24));
            bg.setCornerRadius(dp(18));
            box.setBackground(bg);
            addView(box, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            iconView = new ImageView(context);
            iconView.setImageResource(R.drawable.msg_channel);
            iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            box.addView(iconView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 10));

            titleTv = new TextView(context);
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f);
            titleTv.setTypeface(AndroidUtilities.bold());
            titleTv.setGravity(Gravity.CENTER);
            box.addView(titleTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            subTv = new TextView(context);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            subTv.setGravity(Gravity.CENTER);
            subTv.setLineSpacing(dp(2), 1f);
            box.addView(subTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        void bind(String title, String sub, ColgramAeroStyler.Palette pal) {
            bg.setColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
            bg.setStroke(Math.max(1, dp(0.7f)), pal.borderSubtle);
            iconView.setColorFilter(new PorterDuffColorFilter(pal.accentPrimary, PorterDuff.Mode.SRC_IN));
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
                null, null, null, null, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, delegate, Theme.key_listSelector));
        return list;
    }
}
