package org.telegram.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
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
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.collection.LongSparseArray;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramLocalTranslator;
import org.colgram.core.ColgramNewsConfig;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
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
import org.telegram.ui.ActionBar.BottomSheet;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ColgramNewsFeedActivity — 1-to-1 Telegram Premium "Новости" Channel Feed.
 *
 * Visual & UX parity with Telegram Premium News:
 *  - Floating glass top bar: Sliders customization button | segmented capsule ("Для Вас" | "Добавлены") |
 *    Expand/Collapse diagonal-arrows button toggling between Compact Digest mode (default, 1-to-1) and
 *    Full Expanded Post Reader mode.
 *  - Full-width rounded "Поиск" pill bar filtering posts in real time.
 *  - Compact dense rows separated by 1px dividers: 20dp circular channel avatar + bold channel title +
 *    inline muted relative date ("20 ч.", "вчера", "12 дек.") + 3-line preview text + 76dp rounded-square
 *    media thumbnail with video duration / album badges.
 *  - Inline centered translation prompt banner ("Переводить публикации на других языках на Русский?"
 *    with solid Telegram-blue "Переводить" and translucent "Не сейчас" pills), backed by
 *    TL_messages_translateText with automatic ColgramLocalTranslator fallback.
 *  - Bulletproof 4-layer feed loader: instant Frame-1 RAM cache -> deep SQLite dialogs+chats+messages_v2
 *    balanced scan -> concurrency-capped (3 in-flight) stall-proof TL_messages_getHistory sync with
 *    18s watchdog, flood-wait guard, progressive UI streaming, and automatic connection-restore retry.
 */
public class ColgramNewsFeedActivity extends BaseFragment
        implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate {

    private static final int ID_SEARCH = 1;
    private static final int ID_REFRESH = 2;

    private static final int VIEW_TYPE_COMPACT_POST = 0;
    private static final int VIEW_TYPE_EMPTY = 1;
    private static final int VIEW_TYPE_TRANSLATE_BANNER = 2;
    private static final int VIEW_TYPE_EXPANDED_POST = 3;
    private static final int VIEW_TYPE_SYNC_FOOTER = 4;

    private static final int MAX_CACHED_CHANNELS = 60;
    private static final int CACHED_PER_CHANNEL = 12;
    private static final int MAX_FEED_POSTS = 1000;
    private static final int MAX_NETWORK_CHANNELS = 16;
    private static final int NETWORK_LIMIT_PER_CHANNEL = 10;
    private static final int PAGINATION_BATCH_CHANNELS = 6;
    private static final int PAGINATION_LIMIT_PER_CHANNEL = 10;
    private static final int MAX_RECOMMENDED_CHANNELS = 8;
    private static final int RECOMMENDED_POSTS_PER_CHANNEL = 4;
    private static final int MAX_REC_SEED_CHANNELS = 3;
    private static final int MAX_CONCURRENT_REQUESTS = 3;
    private static final long BATCH_WATCHDOG_MS = 18_000L;
    private static final long MIN_NETWORK_REFRESH_MS = 15_000L;
    private static final long MIN_REC_REFRESH_MS = 180_000L;
    private static final long SEARCH_DEBOUNCE_MS = 350L;
    private static final int MAX_COLLAGE_ITEMS = 4;
    private static final int MAX_REACTION_PILLS = 5;
    private static final int EXPAND_TEXT_THRESHOLD = 280;
    private static final int AUTO_TRANSLATE_BATCH_LIMIT = 10;

    private static final class NewsColors {
        final boolean dark;
        final int bgCanvas;
        final int headerScrim;
        final int accentBlue;
        final int onAccentBlue;
        final int glassFill;
        final int glassStroke;
        final int segmentActiveBg;
        final int segmentActiveText;
        final int segmentInactiveText;
        final int searchBg;
        final int titleText;
        final int bodyText;
        final int metaText;
        final int divider;
        final int notNowBg;
        final int notNowText;
        final int thumbPlaceholder;
        final int cardSurface;

        NewsColors(boolean dark, int bgCanvas, int headerScrim, int accentBlue, int onAccentBlue,
                   int glassFill, int glassStroke, int segmentActiveBg, int segmentActiveText,
                   int segmentInactiveText, int searchBg, int titleText, int bodyText, int metaText,
                   int divider, int notNowBg, int notNowText, int thumbPlaceholder, int cardSurface) {
            this.dark = dark;
            this.bgCanvas = bgCanvas;
            this.headerScrim = headerScrim;
            this.accentBlue = accentBlue;
            this.onAccentBlue = onAccentBlue;
            this.glassFill = glassFill;
            this.glassStroke = glassStroke;
            this.segmentActiveBg = segmentActiveBg;
            this.segmentActiveText = segmentActiveText;
            this.segmentInactiveText = segmentInactiveText;
            this.searchBg = searchBg;
            this.titleText = titleText;
            this.bodyText = bodyText;
            this.metaText = metaText;
            this.divider = divider;
            this.notNowBg = notNowBg;
            this.notNowText = notNowText;
            this.thumbPlaceholder = thumbPlaceholder;
            this.cardSurface = cardSurface;
        }
    }

    private static final class ChannelInfo {
        final long dialogId;
        final long chatId;
        final long accessHash;
        final String title;
        final String username;
        final int lastDate;

        ChannelInfo(long dialogId, long chatId, long accessHash, String title, String username, int lastDate) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.accessHash = accessHash;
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
        final Object parentObject;

        MediaItem(boolean isVideo, boolean isRoundVideo, int durationSec,
                  TLRPC.Photo photo, TLRPC.PhotoSize fullSize, TLRPC.PhotoSize strippedSize,
                  TLRPC.Document document, TLRPC.PhotoSize docThumb,
                  TLRPC.Message parentMessage, Object parentObject) {
            this.isVideo = isVideo;
            this.isRoundVideo = isRoundVideo;
            this.durationSec = Math.max(0, durationSec);
            this.photo = photo;
            this.fullSize = fullSize;
            this.strippedSize = strippedSize;
            this.document = document;
            this.docThumb = docThumb;
            this.parentMessage = parentMessage;
            this.parentObject = parentObject != null ? parentObject : parentMessage;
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
        final String compactPreview;
        final CharSequence formattedText;
        final List<MediaItem> mediaItems;
        final AttachmentSummary attachment;
        final List<ReactionPill> reactions;
        final int views;
        final boolean hasComments;
        final int commentsCount;
        final boolean isRecommended;

        FeedPost(long dialogId, long chatId, int msgId, long groupedId, int dateSec,
                 String channelTitle, String channelUsername, String plainText,
                 CharSequence formattedText, List<MediaItem> mediaItems,
                 AttachmentSummary attachment, List<ReactionPill> reactions,
                 int views, boolean hasComments, int commentsCount) {
            this(dialogId, chatId, msgId, groupedId, dateSec, channelTitle, channelUsername,
                    plainText, formattedText, mediaItems, attachment, reactions,
                    views, hasComments, commentsCount, false);
        }

        FeedPost(long dialogId, long chatId, int msgId, long groupedId, int dateSec,
                 String channelTitle, String channelUsername, String plainText,
                 CharSequence formattedText, List<MediaItem> mediaItems,
                 AttachmentSummary attachment, List<ReactionPill> reactions,
                 int views, boolean hasComments, int commentsCount, boolean isRecommended) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.msgId = msgId;
            this.groupedId = groupedId;
            this.dateSec = dateSec;
            this.channelTitle = channelTitle != null ? channelTitle : "";
            this.channelUsername = channelUsername != null ? channelUsername : "";
            this.plainText = plainText != null ? plainText : "";
            this.compactPreview = ColgramNewsConfig.buildCompactPreviewText(this.plainText);
            this.formattedText = formattedText != null ? formattedText : "";
            this.mediaItems = mediaItems != null ? mediaItems : Collections.emptyList();
            this.attachment = attachment;
            this.reactions = reactions != null ? reactions : Collections.emptyList();
            this.views = Math.max(0, views);
            this.hasComments = hasComments;
            this.commentsCount = Math.max(0, commentsCount);
            this.isRecommended = isRecommended;
            this.stableId = ((dialogId & 0xFFFFFFFFL) << 32) ^ (msgId & 0xFFFFFFFFL);
        }

        FeedPost withRecommended(boolean rec) {
            if (this.isRecommended == rec) {
                return this;
            }
            return new FeedPost(
                    dialogId, chatId, msgId, groupedId, dateSec,
                    channelTitle, channelUsername, plainText, formattedText,
                    mediaItems, attachment, reactions,
                    views, hasComments, commentsCount, rec);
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
            boolean nextRec = this.isRecommended && other.isRecommended;
            return new FeedPost(
                    dialogId, chatId, primaryMsgId, groupedId, nextDate,
                    channelTitle, channelUsername, nextPlain, nextFormatted,
                    combinedMedia, nextAtt, nextReactions,
                    nextViews, nextComments, nextCommentsCount, nextRec);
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
    private volatile long floodWaitUntilMs;
    private volatile boolean hasAnyPosts;
    private long observedCacheEpoch;
    private long selectedChannelDialogId;
    private String searchQuery = "";
    private int activeTab = ColgramNewsConfig.TAB_FOR_YOU;
    private boolean compactMode = true;
    private boolean autoTranslateEnabled = false;
    private boolean translateBannerDismissed = false;
    private boolean showChannelStripPref = false;
    private boolean showBookmarksOnly = false;
    private boolean addedFilterCustom = false;
    private boolean refreshingNetwork;
    private boolean loadingOlderPage;
    private volatile boolean loadingRecommendations;
    private long lastRecRefreshMs;
    private boolean remoteSearchLoading;
    private String remoteSearchCompletedQuery = "";
    private volatile int remoteSearchGeneration;
    private int remoteSearchGlobalReqId;
    private int remoteSearchPublicReqId;
    private Runnable searchDebounceRunnable;
    private boolean initialCacheCompleted;
    private boolean pendingRefreshOnConnect;
    private boolean dialogsBootstrapTriggered;
    private int networkRoundRobinOffset;
    private int paginationRoundRobinOffset;
    private int bannerRowIndex = -1;
    private int savedScrollPosition = RecyclerView.NO_POSITION;
    private int savedScrollOffset;

    private final AtomicInteger batchGeneration = new AtomicInteger(0);
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private Runnable activeBatchWatchdog;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "colgram-news-feed");
        t.setDaemon(true);
        return t;
    });

    private final List<ChannelInfo> channels = new ArrayList<>();
    private final List<ChannelInfo> recommendedChannels = new ArrayList<>();
    private final List<FeedPost> allPosts = new ArrayList<>();
    private final List<FeedPost> recommendedPosts = new ArrayList<>();
    private final List<FeedPost> remoteSearchPosts = new ArrayList<>();
    private final List<FeedPost> visiblePosts = new ArrayList<>();
    private final ConcurrentHashMap<Long, TLRPC.Chat> chatCacheById = new ConcurrentHashMap<>();
    private final Set<Long> joiningChatIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<Long> subscribedDialogIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<Long> exhaustedDialogs = new HashSet<>();
    private final Set<Long> addedChannelIds = new HashSet<>();
    private final Set<Long> hiddenChannelIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> bookmarkedKeys = new HashSet<>();
    private final Set<Long> expandedPostIds = new HashSet<>();
    private final Map<Long, Integer> oldestMsgIdByDialog = new ConcurrentHashMap<>();
    private final Map<Long, CharSequence> translatedByStableId = new ConcurrentHashMap<>();
    private final Set<Long> translatingStableIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<Integer> activeReqIds = Collections.synchronizedSet(new HashSet<>());

    private SizeNotifierFrameLayout rootContainer;
    private LinearLayout premiumHeaderContainer;
    private FrameLayout topBarRow;
    private FrameLayout backGlassBtn;
    private GradientDrawable backGlassBg;
    private ImageView backGlassIcon;
    private FrameLayout slidersGlassBtn;
    private GradientDrawable slidersGlassBg;
    private SlidersIconView slidersIconView;
    private FrameLayout segmentedCapsule;
    private GradientDrawable segmentedCapsuleBg;
    private View segmentActiveIndicator;
    private GradientDrawable segmentActiveIndicatorBg;
    private LinearLayout segmentedButtonsRow;
    private ValueAnimator segmentSlideAnim;
    private TextView tabForYouBtn;
    private GradientDrawable tabForYouBg;
    private TextView tabAddedBtn;
    private GradientDrawable tabAddedBg;
    private FrameLayout expandGlassBtn;
    private GradientDrawable expandGlassBg;
    private ExpandToggleIconView expandIconView;

    private LinearLayout searchBarContainer;
    private GradientDrawable searchBarBg;
    private ImageView searchBarIcon;
    private EditText searchEditText;
    private ImageView searchClearBtn;
    private ImageView searchGuideBtn;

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
    private BottomSheet activeBottomSheet;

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

    private Context resolveSafeContext() {
        Context ctx = getContext();
        if (ctx != null) {
            return ctx;
        }
        return ApplicationLoader.applicationContext;
    }

    private void reloadPreferences(Context ctx) {
        compactMode = ColgramNewsConfig.isCompactMode(ctx);
        activeTab = ColgramNewsConfig.getDefaultTab(ctx);
        autoTranslateEnabled = ColgramNewsConfig.isAutoTranslateEnabled(ctx);
        translateBannerDismissed = ColgramNewsConfig.isTranslateBannerDismissed(ctx);
        showChannelStripPref = ColgramNewsConfig.isChannelStripVisible(ctx);
        addedChannelIds.clear();
        addedChannelIds.addAll(ColgramNewsConfig.getAddedChannels(ctx));
        addedFilterCustom = ColgramNewsConfig.isAddedFilterCustom(ctx);
        hiddenChannelIds.clear();
        hiddenChannelIds.addAll(ColgramNewsConfig.getHiddenChannels(ctx));
        bookmarkedKeys.clear();
        bookmarkedKeys.addAll(ColgramNewsConfig.getBookmarkedKeys(ctx));
        observedCacheEpoch = ColgramNewsConfig.getCacheEpoch();
    }

    private NewsColors resolveNewsColors() {
        int bgWhite = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider);
        if ((bgWhite >>> 24) < 0xE0) {
            bgWhite = Theme.isCurrentThemeDark() ? 0xFF17212B : 0xFFFFFFFF;
        }
        boolean dark = ColgramThemePolicy.isDarkColor(bgWhite);

        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, resourceProvider);
        if ((accent >>> 24) < 0xC0 || accent == bgWhite) {
            accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, resourceProvider);
        }
        if ((accent >>> 24) < 0xC0) {
            accent = ColgramMenuChrome.resolveThemeAccentFallback(dark);
        }
        accent = 0xFF000000 | accent;
        int onAccent = ColgramThemePolicy.contrastInkOn(accent);

        int titleColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider);
        if ((titleColor >>> 24) < 0xC0) {
            titleColor = dark ? 0xFFF5F8FC : 0xFF141B24;
        }
        int metaColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider);
        if ((metaColor >>> 24) < 0xA0) {
            metaColor = dark ? 0xFF7D8B99 : 0xFF707B88;
        }
        int dividerColor = Theme.getColor(Theme.key_divider, resourceProvider);
        if ((dividerColor >>> 24) == 0) {
            dividerColor = dark ? 0x16FFFFFF : 0x14000000;
        }

        int headerScrim = (bgWhite & 0x00FFFFFF) | (dark ? 0xEB000000 : 0xF0000000);
        int glassFill = dark ? blendRgb(bgWhite, 0xFFFFFFFF, 0.085f) : blendRgb(bgWhite, 0xFF000000, 0.055f);
        int glassStroke = dark ? 0x1FFFFFFF : 0x14000000;
        int segActiveBg = dark ? blendRgb(bgWhite, accent, 0.25f) : blendRgb(bgWhite, accent, 0.14f);
        int segActiveText = dark ? blendRgb(accent, 0xFFFFFFFF, 0.28f) : accent;
        int segInactiveText = dark ? blendRgb(titleColor, metaColor, 0.58f) : metaColor;
        int searchBg = dark ? blendRgb(bgWhite, 0xFFFFFFFF, 0.075f) : blendRgb(bgWhite, 0xFF000000, 0.055f);
        int bodyColor = dark ? blendRgb(titleColor, metaColor, 0.20f) : blendRgb(titleColor, metaColor, 0.10f);
        int notNowBg = dark ? blendRgb(bgWhite, 0xFFFFFFFF, 0.085f) : blendRgb(bgWhite, 0xFF000000, 0.06f);
        int notNowText = segActiveText;
        int thumbPh = dark ? blendRgb(bgWhite, 0xFFFFFFFF, 0.10f) : blendRgb(bgWhite, 0xFF000000, 0.07f);
        int cardSurf = dark ? blendRgb(bgWhite, 0xFFFFFFFF, 0.04f) : bgWhite;

        return new NewsColors(
                dark, bgWhite, headerScrim, accent, onAccent,
                glassFill, glassStroke, segActiveBg, segActiveText, segInactiveText,
                searchBg, titleColor, bodyColor, metaColor, dividerColor,
                notNowBg, notNowText, thumbPh, cardSurf);
    }

    private static int blendRgb(int base, int overlay, float ratio) {
        float inv = 1f - ratio;
        int r = Math.round(((base >> 16) & 0xFF) * inv + ((overlay >> 16) & 0xFF) * ratio);
        int g = Math.round(((base >> 8) & 0xFF) * inv + ((overlay >> 8) & 0xFF) * ratio);
        int b = Math.round((base & 0xFF) * inv + (overlay & 0xFF) * ratio);
        return Color.argb(255, clampByte(r), clampByte(g), clampByte(b));
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        destroyed = false;
        hasMainTabs = arguments != null && arguments.getBoolean("hasMainTabs", false);
        reloadPreferences(resolveSafeContext());
        NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
        nc.addObserver(this, NotificationCenter.dialogsNeedReload);
        nc.addObserver(this, NotificationCenter.didReceiveNewMessages);
        nc.addObserver(this, NotificationCenter.didUpdateConnectionState);
        nc.addObserver(this, NotificationCenter.messagesDidLoad);
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        batchGeneration.incrementAndGet();
        remoteSearchGeneration++;
        clearBatchWatchdog();
        cancelRemoteSearch();
        uiHandler.removeCallbacksAndMessages(null);
        NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
        nc.removeObserver(this, NotificationCenter.dialogsNeedReload);
        nc.removeObserver(this, NotificationCenter.didReceiveNewMessages);
        nc.removeObserver(this, NotificationCenter.didUpdateConnectionState);
        nc.removeObserver(this, NotificationCenter.messagesDidLoad);
        cancelAllActiveRequests();
        if (segmentSlideAnim != null) {
            segmentSlideAnim.cancel();
            segmentSlideAnim = null;
        }
        joiningChatIds.clear();
        chatCacheById.clear();
        if (activeBottomSheet != null) {
            try {
                activeBottomSheet.dismiss();
            } catch (Throwable ignored) {}
            activeBottomSheet = null;
        }
        executor.shutdownNow();
        super.onFragmentDestroy();
    }

    private void cancelAllActiveRequests() {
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
    }

    private void cancelRequests(Set<Integer> reqIds) {
        if (reqIds == null) {
            return;
        }
        synchronized (reqIds) {
            for (Integer reqId : reqIds) {
                if (reqId != null && reqId != 0) {
                    try {
                        ConnectionsManager.getInstance(currentAccount).cancelRequest(reqId, true);
                    } catch (Throwable ignored) {}
                    activeReqIds.remove(reqId);
                }
            }
            reqIds.clear();
        }
    }

    private void clearBatchWatchdog() {
        if (activeBatchWatchdog != null) {
            uiHandler.removeCallbacks(activeBatchWatchdog);
            activeBatchWatchdog = null;
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (destroyed || account != currentAccount) {
            return;
        }
        if (id == NotificationCenter.dialogsNeedReload) {
            boolean allowNet = allPosts.isEmpty() || channels.isEmpty();
            loadFromCacheAndMaybeRefresh(allowNet);
        } else if (id == NotificationCenter.didReceiveNewMessages && args != null && args.length >= 2) {
            if (args[0] instanceof Long) {
                long did = (Long) args[0];
                if (did < 0 && (hasChannelDialog(did) || channels.isEmpty())) {
                    loadFromCacheAndMaybeRefresh(false);
                }
            }
        } else if (id == NotificationCenter.messagesDidLoad && args != null && args.length >= 1) {
            if (args[0] instanceof Long) {
                long did = (Long) args[0];
                if (did < 0 && hasChannelDialog(did)) {
                    loadFromCacheAndMaybeRefresh(false);
                }
            }
        } else if (id == NotificationCenter.didUpdateConnectionState) {
            int state = ConnectionsManager.getInstance(currentAccount).getConnectionState();
            if (ColgramNewsConfig.isConnectionReadyForSync(state)) {
                if (pendingRefreshOnConnect || allPosts.isEmpty() || recommendedPosts.isEmpty()) {
                    pendingRefreshOnConnect = false;
                    if (channels.isEmpty()) {
                        loadFromCacheAndMaybeRefresh(true);
                    } else {
                        refreshFromNetwork(false);
                    }
                    if (recommendedPosts.isEmpty() && !loadingRecommendations) {
                        fetchRecommendedChannelsAndPosts(false);
                    }
                }
                if (ColgramNewsConfig.shouldTriggerRemoteSearch(searchQuery)
                        && !searchQuery.equals(remoteSearchCompletedQuery)
                        && !remoteSearchLoading) {
                    scheduleRemoteSearch(searchQuery, true);
                }
            }
        }
    }

    private void syncSubscribedDialogIds() {
        Set<Long> next = new HashSet<>();
        for (int i = 0; i < channels.size(); i++) {
            next.add(channels.get(i).dialogId);
        }
        subscribedDialogIds.addAll(next);
        subscribedDialogIds.retainAll(next);
    }

    private boolean hasChannelDialog(long dialogId) {
        return subscribedDialogIds.contains(dialogId);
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
        final int headerHeight = computeHeaderBlockHeight();
        final int stripHeight = isChannelStripShown()
                ? (channelStripWrapper != null && channelStripWrapper.getMeasuredHeight() > 0
                ? channelStripWrapper.getMeasuredHeight() : dp(46))
                : 0;
        final int additionalList = dp(40);
        final int mainTabBottom = h - navBarBottom - dp(DialogsActivity.MAIN_TABS_MARGIN);
        final int mainTabTop = mainTabBottom - dp(DialogsActivity.MAIN_TABS_HEIGHT);

        iBlur3PositionActionBar.set(0, -additionalList, w, headerHeight + stripHeight + additionalList);
        iBlur3PositionMainTabs.set(0, mainTabTop, w, mainTabBottom);
        iBlur3PositionMainTabs.inset(0, LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS) ? 0 : -dp(48));

        scrollableViewNoiseSuppressor.setupRenderNodes(iBlur3Positions, hasMainTabs ? 2 : 1);
        scrollableViewNoiseSuppressor.invalidateResultRenderNodes(iBlur3Capture, w, h);
    }

    private int computeHeaderBlockHeight() {
        if (premiumHeaderContainer != null && premiumHeaderContainer.getMeasuredHeight() > 0) {
            return premiumHeaderContainer.getMeasuredHeight();
        }
        int fallbackAction = ActionBar.getCurrentActionBarHeight();
        return statusBarTop + Math.max(fallbackAction, dp(52)) + dp(52);
    }

    private boolean isChannelStripShown() {
        return channelStripWrapper != null
                && channelStripWrapper.getVisibility() == View.VISIBLE
                && !channels.isEmpty();
    }

    private boolean isTouchInsideChips(MotionEvent ev) {
        if (ev == null) {
            return false;
        }
        Rect r = new Rect();
        if (channelStripWrapper != null && channelStripWrapper.getVisibility() == View.VISIBLE
                && channelStripWrapper.getGlobalVisibleRect(r)
                && r.contains((int) ev.getRawX(), (int) ev.getRawY())) {
            return true;
        }
        if (premiumHeaderContainer != null && premiumHeaderContainer.getVisibility() == View.VISIBLE
                && premiumHeaderContainer.getGlobalVisibleRect(r)
                && r.contains((int) ev.getRawX(), (int) ev.getRawY())) {
            return true;
        }
        return false;
    }

    private void applyLayoutInsets() {
        if (premiumHeaderContainer != null) {
            int padTop = statusBarTop + dp(6);
            if (premiumHeaderContainer.getPaddingTop() != padTop) {
                premiumHeaderContainer.setPadding(0, padTop, 0, dp(6));
            }
        }

        int topOffset = computeHeaderBlockHeight();
        int stripHeight = isChannelStripShown()
                ? (channelStripWrapper.getMeasuredHeight() > 0 ? channelStripWrapper.getMeasuredHeight() : dp(46))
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
            int topPad = topOffset + stripHeight;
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
        reloadPreferences(context);
        final boolean ru = isRuLocale();

        /* Configure BaseFragment ActionBar for lifecycle/blur hooks, then hide it so
           our pixel-exact Telegram Premium floating top bar renders unobstructed. */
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
                .setIsSearchField(true);
        searchItem.setSearchFieldHint(ru ? "Поиск" : "Search");
        menu.addItem(ID_REFRESH, R.drawable.msg_retry)
                .setContentDescription(ru ? "Обновить ленту" : "Refresh feed");
        actionBar.setAddToContainer(false);
        actionBar.setVisibility(View.GONE);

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
                                    updatePullStatusBanner(ru ? "Отпустите для обновления…" : "Release to refresh…", true);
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
        fragmentView = rootContainer;

        /* Feed ListView */
        listView = new RecyclerListView(context, resourceProvider);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(layoutManager);
        listView.setVerticalScrollBarEnabled(false);
        listView.setClipToPadding(false);
        DefaultItemAnimator itemAnimator = new DefaultItemAnimator();
        itemAnimator.setDelayAnimations(false);
        itemAnimator.setSupportsChangeAnimations(false);
        itemAnimator.setMoveDuration(180L);
        itemAnimator.setAddDuration(160L);
        itemAnimator.setRemoveDuration(140L);
        itemAnimator.setTranslationInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        listView.setItemAnimator(itemAnimator);
        adapter = new FeedAdapter(context);
        adapter.setHasStableIds(true);
        listView.setAdapter(adapter);
        listView.addEdgeEffectListener(() -> listView.postOnAnimation(this::blur3_InvalidateBlur));
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING && searchEditText != null && searchEditText.hasFocus()) {
                    AndroidUtilities.hideKeyboard(searchEditText);
                    searchEditText.clearFocus();
                }
            }

            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                blur3_InvalidateBlur();
                if (dy > 0 && !loadingOlderPage && !refreshingNetwork && !visiblePosts.isEmpty()
                        && TextUtils.isEmpty(searchQuery)) {
                    int lastVisible = layoutManager.findLastVisibleItemPosition();
                    if (lastVisible >= Math.max(0, adapter.getItemCount() - 8)) {
                        loadOlderPageFromNetwork();
                    }
                }
                if (autoTranslateEnabled) {
                    translateVisibleForeignPostsIfNeeded();
                }
            }
        });
        listView.setOnItemClickListener((view, position) -> {
            if (destroyed || isFinishing()) {
                return;
            }
            if (visiblePosts.isEmpty()) {
                if (activeTab == ColgramNewsConfig.TAB_ADDED && addedFilterCustom && addedChannelIds.isEmpty() && !channels.isEmpty()) {
                    showCustomizationSheet(true);
                } else if (!TextUtils.isEmpty(searchQuery)) {
                    if (!remoteSearchLoading) {
                        clearSearchQuery();
                    }
                } else if (showBookmarksOnly) {
                    showBookmarksOnly = false;
                    applyChannelFilterAndNotify();
                } else if (!channels.isEmpty() && TextUtils.isEmpty(searchQuery)) {
                    refreshFromNetwork(true);
                } else {
                    loadFromCacheAndMaybeRefresh(true);
                    fetchRecommendedChannelsAndPosts(true);
                }
                return;
            }
            FeedPost post = adapter.getPostAtAdapterPosition(position);
            if (post == null) {
                return;
            }
            if (compactMode) {
                showPostViewerSheet(post);
            } else {
                openChannelPost(post);
            }
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (destroyed || isFinishing()) {
                return false;
            }
            FeedPost post = adapter.getPostAtAdapterPosition(position);
            if (post == null) {
                return false;
            }
            showPostQuickActionsSheet(post);
            return true;
        });
        rootContainer.addView(listView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        iBlur3Capture = new ViewGroupPartRenderer(listView, rootContainer, listView::drawChild);

        /* =====================================================================
           1-to-1 Telegram Premium Floating Header (Top Bar + Rounded Search Pill)
           ===================================================================== */
        premiumHeaderContainer = new LinearLayout(context);
        premiumHeaderContainer.setOrientation(LinearLayout.VERTICAL);
        premiumHeaderContainer.setClickable(true);
        premiumHeaderContainer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if ((b - t) != (ob - ot)) {
                applyLayoutInsets();
                blur3_InvalidateBlur();
            }
        });

        final boolean isDarkChrome = ColgramAeroStyler.Palette.resolve(resourceProvider).dark;
        final int circleRipple = isDarkChrome ? 0x28FFFFFF : 0x1A000000;
        final int screenDp = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.x > 0
                ? Math.round(AndroidUtilities.displaySize.x / Math.max(0.5f, AndroidUtilities.density)) : 360;
        final boolean compactStandalone = !hasMainTabs && screenDp < 400;
        final int topBtnSizeDp = compactStandalone ? 36 : 40;
        final int topBtnGapDp = compactStandalone ? 6 : 8;

        topBarRow = new FrameLayout(context);
        topBarRow.setPadding(dp(compactStandalone ? 8 : 12), dp(2), dp(compactStandalone ? 8 : 12), dp(2));
        premiumHeaderContainer.addView(topBarRow, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 46));

        /* Left circular glass buttons (optional Back in standalone mode + Sliders customization) */
        LinearLayout leftButtonsRow = new LinearLayout(context);
        leftButtonsRow.setOrientation(LinearLayout.HORIZONTAL);
        leftButtonsRow.setGravity(Gravity.CENTER_VERTICAL);

        if (!hasMainTabs) {
            backGlassBtn = new FrameLayout(context);
            backGlassBg = new GradientDrawable();
            backGlassBg.setShape(GradientDrawable.OVAL);
            backGlassBtn.setBackground(backGlassBg);
            backGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
            backGlassIcon = new ImageView(context);
            backGlassIcon.setImageResource(R.drawable.ic_ab_back);
            backGlassIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            backGlassBtn.addView(backGlassIcon, LayoutHelper.createFrame(20, 20, Gravity.CENTER));
            backGlassBtn.setOnClickListener(v -> finishFragment());
            leftButtonsRow.addView(backGlassBtn, LayoutHelper.createLinear(topBtnSizeDp, topBtnSizeDp, 0, 0, topBtnGapDp, 0));
        }

        slidersGlassBtn = new FrameLayout(context);
        slidersGlassBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_filter");
        slidersGlassBg = new GradientDrawable();
        slidersGlassBg.setShape(GradientDrawable.OVAL);
        slidersGlassBtn.setBackground(slidersGlassBg);
        slidersGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        slidersGlassBtn.setContentDescription(ru ? "Настройка ленты и каналов" : "Customize feed and channels");
        slidersIconView = new SlidersIconView(context);
        slidersGlassBtn.addView(slidersIconView, LayoutHelper.createFrame(22, 22, Gravity.CENTER));
        slidersGlassBtn.setOnClickListener(v -> showCustomizationSheet(false));
        leftButtonsRow.addView(slidersGlassBtn, LayoutHelper.createLinear(topBtnSizeDp, topBtnSizeDp));

        /* Center rounded glass capsule segmented switcher: "Для Вас" | "Добавлены" with sliding indicator */
        segmentedCapsule = new FrameLayout(context);
        segmentedCapsule.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_tabs");
        segmentedCapsule.setPadding(dp(3), dp(3), dp(3), dp(3));
        segmentedCapsuleBg = new GradientDrawable();
        segmentedCapsuleBg.setCornerRadius(dp(999));
        segmentedCapsule.setBackground(segmentedCapsuleBg);

        segmentActiveIndicator = new View(context);
        segmentActiveIndicatorBg = new GradientDrawable();
        segmentActiveIndicatorBg.setCornerRadius(dp(999));
        segmentActiveIndicator.setBackground(segmentActiveIndicatorBg);
        segmentedCapsule.addView(segmentActiveIndicator, LayoutHelper.createFrame(
                0, 34, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        segmentedButtonsRow = new LinearLayout(context);
        segmentedButtonsRow.setOrientation(LinearLayout.HORIZONTAL);
        segmentedButtonsRow.setGravity(Gravity.CENTER_VERTICAL);
        segmentedCapsule.addView(segmentedButtonsRow, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, 34, Gravity.CENTER_VERTICAL));

        final int tabPadH = compactStandalone ? dp(10) : dp(15);
        final float tabTextSp = compactStandalone ? 13f : 14f;

        tabForYouBtn = new TextView(context);
        tabForYouBtn.setText(ru ? "Для Вас" : "For You");
        tabForYouBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, tabTextSp);
        tabForYouBtn.setTypeface(AndroidUtilities.bold());
        tabForYouBtn.setGravity(Gravity.CENTER);
        tabForYouBtn.setSingleLine(true);
        tabForYouBtn.setEllipsize(TextUtils.TruncateAt.END);
        tabForYouBtn.setPadding(tabPadH, 0, tabPadH, 0);
        tabForYouBg = new GradientDrawable();
        tabForYouBg.setCornerRadius(dp(999));
        tabForYouBg.setColor(Color.TRANSPARENT);
        tabForYouBtn.setBackground(tabForYouBg);
        tabForYouBtn.setOnClickListener(v -> selectFeedTab(ColgramNewsConfig.TAB_FOR_YOU));
        segmentedButtonsRow.addView(tabForYouBtn, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, 34));

        tabAddedBtn = new TextView(context);
        tabAddedBtn.setText(ru ? "Добавлены" : "Added");
        tabAddedBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, tabTextSp);
        tabAddedBtn.setTypeface(AndroidUtilities.bold());
        tabAddedBtn.setGravity(Gravity.CENTER);
        tabAddedBtn.setSingleLine(true);
        tabAddedBtn.setEllipsize(TextUtils.TruncateAt.END);
        tabAddedBtn.setPadding(tabPadH, 0, tabPadH, 0);
        tabAddedBg = new GradientDrawable();
        tabAddedBg.setCornerRadius(dp(999));
        tabAddedBg.setColor(Color.TRANSPARENT);
        tabAddedBtn.setBackground(tabAddedBg);
        tabAddedBtn.setOnClickListener(v -> selectFeedTab(ColgramNewsConfig.TAB_ADDED));
        segmentedButtonsRow.addView(tabAddedBtn, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, 34, 2, 0, 0, 0));

        segmentedCapsule.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if (segmentSlideAnim == null || !segmentSlideAnim.isRunning()) {
                updateSlidingSegmentIndicator(false);
            }
        });
        segmentedCapsule.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                v.post(() -> updateSlidingSegmentIndicator(false));
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                if (segmentSlideAnim != null) {
                    segmentSlideAnim.cancel();
                    segmentSlideAnim = null;
                }
            }
        });

        /* Right circular glass Expand/Collapse mode toggle button */
        expandGlassBtn = new FrameLayout(context);
        expandGlassBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_compact");
        expandGlassBg = new GradientDrawable();
        expandGlassBg.setShape(GradientDrawable.OVAL);
        expandGlassBtn.setBackground(expandGlassBg);
        expandGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        expandGlassBtn.setContentDescription(ru ? "Компактный или развёрнутый вид" : "Compact or expanded mode");
        expandIconView = new ExpandToggleIconView(context);
        expandIconView.setExpandedMode(!compactMode);
        expandGlassBtn.addView(expandIconView, LayoutHelper.createFrame(22, 22, Gravity.CENTER));
        expandGlassBtn.setOnClickListener(v -> toggleCompactMode());

        if (!hasMainTabs) {
            // Standalone mode: weighted horizontal bar prevents leftButtonsRow (Back+Sliders) from colliding with segmentedCapsule on 360dp phones
            LinearLayout standaloneRow = new LinearLayout(context);
            standaloneRow.setOrientation(LinearLayout.HORIZONTAL);
            standaloneRow.setGravity(Gravity.CENTER_VERTICAL);
            standaloneRow.addView(leftButtonsRow, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));
            FrameLayout capsuleSlot = new FrameLayout(context);
            capsuleSlot.addView(segmentedCapsule, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, 40, Gravity.CENTER));
            standaloneRow.addView(capsuleSlot, LayoutHelper.createLinear(
                    0, LayoutHelper.MATCH_PARENT, 1f, 0, 0, 6, 0));
            standaloneRow.addView(expandGlassBtn, LayoutHelper.createLinear(
                    topBtnSizeDp, topBtnSizeDp, Gravity.CENTER_VERTICAL));
            topBarRow.addView(standaloneRow, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        } else {
            topBarRow.addView(leftButtonsRow, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.CENTER_VERTICAL));
            topBarRow.addView(segmentedCapsule, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, 40, Gravity.CENTER));
            topBarRow.addView(expandGlassBtn, LayoutHelper.createFrame(
                    40, 40, Gravity.RIGHT | Gravity.CENTER_VERTICAL));
        }

        /* Full-width Rounded Search Pill directly below top bar */
        searchBarContainer = new LinearLayout(context);
        searchBarContainer.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_search");
        searchBarContainer.setOrientation(LinearLayout.HORIZONTAL);
        searchBarContainer.setGravity(Gravity.CENTER_VERTICAL);
        searchBarContainer.setPadding(dp(12), 0, dp(6), 0);
        searchBarBg = new GradientDrawable();
        searchBarBg.setCornerRadius(dp(999));
        searchBarContainer.setBackground(searchBarBg);

        searchBarIcon = new ImageView(context);
        searchBarIcon.setImageResource(R.drawable.msg_search);
        searchBarIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchBarContainer.addView(searchBarIcon, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 2, 0, 8, 0));

        searchEditText = new EditText(context);
        searchEditText.setBackground(null);
        searchEditText.setSingleLine(true);
        searchEditText.setMaxLines(1);
        searchEditText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        searchEditText.setGravity(Gravity.CENTER_VERTICAL);
        searchEditText.setHint(ru ? "Поиск" : "Search");
        searchEditText.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        searchEditText.setPadding(0, 0, dp(4), 0);
        searchEditText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                String next = ColgramNewsConfig.normalizeSearchQuery(s != null ? s.toString() : "");
                if (searchClearBtn != null) {
                    searchClearBtn.setVisibility(TextUtils.isEmpty(next) ? View.GONE : View.VISIBLE);
                }
                if (searchGuideBtn != null) {
                    searchGuideBtn.setVisibility(TextUtils.isEmpty(next) ? View.VISIBLE : View.GONE);
                }
                if (!next.equals(searchQuery)) {
                    searchQuery = next;
                    if (TextUtils.isEmpty(searchQuery)) {
                        cancelRemoteSearch();
                        remoteSearchPosts.clear();
                        remoteSearchCompletedQuery = "";
                    } else {
                        scheduleRemoteSearch(searchQuery, false);
                    }
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                }
            }
        });
        searchEditText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                AndroidUtilities.hideKeyboard(searchEditText);
                searchEditText.clearFocus();
                if (ColgramNewsConfig.shouldTriggerRemoteSearch(searchQuery)) {
                    scheduleRemoteSearch(searchQuery, true);
                }
                return true;
            }
            return false;
        });
        searchBarContainer.addView(searchEditText, LayoutHelper.createLinear(
                0, LayoutHelper.MATCH_PARENT, 1f));

        searchClearBtn = new ImageView(context);
        searchClearBtn.setImageResource(R.drawable.input_clear);
        searchClearBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchClearBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        searchClearBtn.setVisibility(View.GONE);
        searchClearBtn.setOnClickListener(v -> clearSearchQuery());
        searchBarContainer.addView(searchClearBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL));

        searchGuideBtn = new ImageView(context);
        searchGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_help");
        searchGuideBtn.setImageResource(R.drawable.msg_info);
        searchGuideBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchGuideBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        searchGuideBtn.setContentDescription(ru ? "Гайд Колити по Новостям" : "Koliti News Guide");
        ColgramMenuChrome.attachSpringPress(searchGuideBtn);
        searchGuideBtn.setOnClickListener(v -> openNewsGuide());
        searchBarContainer.addView(searchGuideBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL));

        premiumHeaderContainer.addView(searchBarContainer, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 38, 12, 8, 12, 2));

        rootContainer.addView(premiumHeaderContainer, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        /* Scroll-preserving horizontal RecyclerView channel filter bar (opt-in or active filter) */
        channelStripWrapper = new FrameLayout(context);
        channelStripWrapper.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if ((b - t) != (ob - ot)) {
                applyLayoutInsets();
                blur3_InvalidateBlur();
            }
        });
        channelStripView = new RecyclerListView(context, resourceProvider);
        channelStripLm = new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false);
        channelStripView.setLayoutManager(channelStripLm);
        channelStripView.setHorizontalScrollBarEnabled(false);
        channelStripView.setClipToPadding(false);
        channelStripView.setPadding(dp(10), dp(6), dp(10), dp(6));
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
                ColgramMenuChrome.Motion.animatePillStateChange(view, selectedChannelDialogId == clickedDialogId);
                rebuildChannelChips();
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

        channelStripWrapper.setVisibility(View.GONE);
        rootContainer.addView(channelStripWrapper, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        /* Floating pull-to-refresh / sync status pill */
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

    private void selectFeedTab(int tab) {
        int normalized = tab == ColgramNewsConfig.TAB_ADDED
                ? ColgramNewsConfig.TAB_ADDED : ColgramNewsConfig.TAB_FOR_YOU;
        boolean changed = (activeTab != normalized) || showBookmarksOnly;
        activeTab = normalized;
        showBookmarksOnly = false;
        ColgramNewsConfig.setDefaultTab(resolveSafeContext(), normalized);
        applySegmentedStyle(resolveNewsColors(), changed);
        if (changed) {
            applyChannelFilterAndNotify();
            updateSubtitle();
            if (listView != null) {
                listView.scrollToPosition(0);
            }
            if (activeTab == ColgramNewsConfig.TAB_ADDED && !channels.isEmpty() && visiblePosts.size() < 4) {
                refreshFromNetwork(false);
            } else if (activeTab == ColgramNewsConfig.TAB_FOR_YOU && recommendedPosts.isEmpty() && !loadingRecommendations) {
                fetchRecommendedChannelsAndPosts(false);
            }
        }
    }

    private void toggleCompactMode() {
        compactMode = !compactMode;
        ColgramNewsConfig.setCompactMode(resolveSafeContext(), compactMode);
        if (expandIconView != null) {
            expandIconView.setExpandedMode(!compactMode);
        }
        if (expandGlassBtn != null) {
            expandGlassBtn.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80)
                    .withEndAction(() -> {
                        if (expandGlassBtn != null) {
                            expandGlassBtn.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                        }
                    }).start();
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        blur3_InvalidateBlur();
    }

    private void clearSearchQuery() {
        cancelRemoteSearch();
        remoteSearchPosts.clear();
        remoteSearchCompletedQuery = "";
        if (searchEditText != null) {
            searchEditText.setText("");
            AndroidUtilities.hideKeyboard(searchEditText);
            searchEditText.clearFocus();
        }
        if (!TextUtils.isEmpty(searchQuery)) {
            searchQuery = "";
            applyChannelFilterAndNotify();
            updateSubtitle();
        }
    }

    private void cacheChat(@Nullable TLRPC.Chat chat) {
        if (chat == null || chat.id <= 0L) {
            return;
        }
        TLRPC.Chat existing = chatCacheById.get(chat.id);
        if (existing == null || chat.access_hash != 0L || existing.access_hash == 0L) {
            chatCacheById.put(chat.id, chat);
        }
    }

    @Nullable
    private TLRPC.Chat resolveChatForOpen(FeedPost post) {
        if (post == null || post.chatId <= 0L) {
            return null;
        }
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat memChat = mc.getChat(post.chatId);
        TLRPC.Chat cached = chatCacheById.get(post.chatId);
        if (memChat != null && memChat.access_hash != 0L) {
            cacheChat(memChat);
            return memChat;
        }
        if (cached != null && cached.access_hash != 0L) {
            return cached;
        }
        return memChat != null ? memChat : cached;
    }

    private boolean ensureChatPersistedForOpen(@Nullable TLRPC.Chat chat) {
        if (chat == null || chat.id <= 0L) {
            return false;
        }
        cacheChat(chat);
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            mc.putChat(chat, false);
            ArrayList<TLRPC.Chat> single = new ArrayList<>(1);
            single.add(chat);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(null, single, true, true);
            return !ChatObject.isChannel(chat) || chat.access_hash != 0L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void launchChannelChatActivity(long chatId, int msgId) {
        if (destroyed || isFinishing() || chatId <= 0L) {
            return;
        }
        saveCurrentScrollPosition();
        Bundle args = new Bundle();
        args.putLong("chat_id", chatId);
        if (msgId > 0) {
            args.putInt("message_id", msgId);
        }
        presentFragment(new ChatActivity(args));
    }

    private void openChannelPost(FeedPost post) {
        if (post == null || destroyed || isFinishing() || post.chatId <= 0L) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastTapMs < 280L) {
            return;
        }
        lastTapMs = now;

        TLRPC.Chat chat = resolveChatForOpen(post);
        if (chat != null && (!ChatObject.isChannel(chat) || chat.access_hash != 0L)) {
            ensureChatPersistedForOpen(chat);
            launchChannelChatActivity(post.chatId, post.msgId);
            return;
        }

        /* Fallback 1: resolve public channel username live so access_hash is guaranteed before opening */
        if (!TextUtils.isEmpty(post.channelUsername)) {
            final String cleanUsername = post.channelUsername.startsWith("@")
                    ? post.channelUsername.substring(1) : post.channelUsername;
            TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
            req.username = cleanUsername;
            final int[] reqIdHolder = new int[1];
            int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                activeReqIds.remove(reqIdHolder[0]);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || isFinishing()) {
                        return;
                    }
                    if (error == null && response instanceof TLRPC.TL_contacts_resolvedPeer) {
                        TLRPC.TL_contacts_resolvedPeer res = (TLRPC.TL_contacts_resolvedPeer) response;
                        if (res.chats != null && !res.chats.isEmpty()) {
                            MessagesController mc = MessagesController.getInstance(currentAccount);
                            mc.putChats(res.chats, false);
                            if (res.users != null && !res.users.isEmpty()) {
                                mc.putUsers(res.users, false);
                            }
                            MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                            for (int i = 0; i < res.chats.size(); i++) {
                                cacheChat(res.chats.get(i));
                            }
                            long resolvedId = res.chats.get(0).id > 0L ? res.chats.get(0).id : post.chatId;
                            launchChannelChatActivity(resolvedId, post.msgId);
                            return;
                        }
                    }
                    openChannelPostFromStorageFallback(post);
                });
            }, ConnectionsManager.RequestFlagFailOnServerErrors);
            reqIdHolder[0] = reqId;
            activeReqIds.add(reqId);
            return;
        }

        openChannelPostFromStorageFallback(post);
    }

    private void openChannelPostFromStorageFallback(FeedPost post) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        final MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
        storage.getStorageQueue().postRunnable(() -> {
            TLRPC.Chat dbChat = null;
            try {
                dbChat = storage.getChatSync(post.chatId);
            } catch (Throwable ignored) {}
            final TLRPC.Chat found = dbChat;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || isFinishing()) {
                    return;
                }
                if (found != null) {
                    ensureChatPersistedForOpen(found);
                }
                launchChannelChatActivity(post.chatId, post.msgId);
            });
        });
    }

    private void subscribeToRecommendedChannel(FeedPost post) {
        subscribeToRecommendedChannel(post, null, null);
    }

    private void subscribeToRecommendedChannel(FeedPost post, @Nullable Runnable onSuccessUi, @Nullable Runnable onFailureUi) {
        if (post == null || destroyed || isFinishing() || post.chatId <= 0L) {
            return;
        }
        if (isSubscribedChannelDialog(post.dialogId)) {
            if (onSuccessUi != null) {
                onSuccessUi.run();
            }
            return;
        }
        if (!joiningChatIds.add(post.chatId)) {
            return;
        }
        if (adapter != null) {
            int pos = adapter.findAdapterPositionForPost(post.stableId);
            if (pos >= 0) {
                adapter.notifyItemChanged(pos);
            }
        }

        final MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat chat = resolveChatForOpen(post);
        if (chat != null) {
            ensureChatPersistedForOpen(chat);
        }
        final Runnable onJoined = () -> AndroidUtilities.runOnUIThread(() -> {
            joiningChatIds.remove(post.chatId);
            if (destroyed) {
                return;
            }
            promoteChannelToSubscribed(post, chat);
            if (onSuccessUi != null) {
                onSuccessUi.run();
            }
            if (!isFinishing()) {
                boolean ru = isRuLocale();
                ColgramUiKit.showNotice(this, R.drawable.msg_channel,
                        ru ? ("Вы подписались на «" + post.channelTitle + "»")
                                : ("Subscribed to " + post.channelTitle),
                        false);
            }
        });
        final Runnable onFailed = () -> AndroidUtilities.runOnUIThread(() -> {
            joiningChatIds.remove(post.chatId);
            if (destroyed) {
                return;
            }
            if (adapter != null) {
                adapter.notifyDataSetChanged();
            }
            if (onFailureUi != null) {
                onFailureUi.run();
            }
            if (!isFinishing()) {
                boolean ru = isRuLocale();
                ColgramUiKit.showNotice(this, R.drawable.msg_info,
                        ru ? "Не удалось подписаться на канал" : "Could not subscribe to channel",
                        false);
            }
        });

        TLRPC.User selfUser = UserConfig.getInstance(currentAccount).getCurrentUser();
        if (selfUser != null && mc.getChat(post.chatId) != null) {
            try {
                mc.addUserToChat(
                        post.chatId,
                        selfUser,
                        0,
                        null,
                        ColgramNewsFeedActivity.this,
                        true,
                        onJoined,
                        err -> {
                            onFailed.run();
                            return false;
                        });
                return;
            } catch (Throwable ignored) {}
        }

        /* Direct TL_channels_joinChannel fallback when chat object only exists in local cache */
        TLRPC.InputChannel inputChannel = null;
        if (chat != null && chat.access_hash != 0L) {
            TLRPC.TL_inputChannel ic = new TLRPC.TL_inputChannel();
            ic.channel_id = chat.id;
            ic.access_hash = chat.access_hash;
            inputChannel = ic;
        } else {
            inputChannel = mc.getInputChannel(post.chatId);
        }
        if (inputChannel == null || inputChannel.access_hash == 0L) {
            onFailed.run();
            return;
        }
        TLRPC.TL_channels_joinChannel req = new TLRPC.TL_channels_joinChannel();
        req.channel = inputChannel;
        final int[] reqIdHolder = new int[1];
        int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            activeReqIds.remove(reqIdHolder[0]);
            if (error == null || "USER_ALREADY_PARTICIPANT".equals(error.text)) {
                if (response instanceof TLRPC.TL_chatInviteJoinResultOk) {
                    TLRPC.Updates upd = ((TLRPC.TL_chatInviteJoinResultOk) response).updates;
                    if (upd != null) {
                        mc.processUpdates(upd, false);
                    }
                }
                onJoined.run();
            } else {
                onFailed.run();
            }
        }, ConnectionsManager.RequestFlagFailOnServerErrors);
        reqIdHolder[0] = reqId;
        activeReqIds.add(reqId);
    }

    private void promoteChannelToSubscribed(FeedPost post, @Nullable TLRPC.Chat chat) {
        if (post == null) {
            return;
        }
        if (chat != null) {
            chat.left = false;
            ensureChatPersistedForOpen(chat);
        }
        if (!hasChannelDialog(post.dialogId)) {
            long hash = chat != null ? chat.access_hash : 0L;
            channels.add(0, new ChannelInfo(
                    post.dialogId, post.chatId, hash, post.channelTitle, post.channelUsername, post.dateSec));
            syncSubscribedDialogIds();
        }
        for (int i = recommendedChannels.size() - 1; i >= 0; i--) {
            if (recommendedChannels.get(i).dialogId == post.dialogId) {
                recommendedChannels.remove(i);
            }
        }
        List<FeedPost> promoted = new ArrayList<>();
        for (int i = recommendedPosts.size() - 1; i >= 0; i--) {
            FeedPost rp = recommendedPosts.get(i);
            if (rp.dialogId == post.dialogId) {
                promoted.add(rp.withRecommended(false));
                recommendedPosts.remove(i);
            }
        }
        if (promoted.isEmpty()) {
            promoted.add(post.withRecommended(false));
        }
        for (int i = 0; i < remoteSearchPosts.size(); i++) {
            FeedPost sp = remoteSearchPosts.get(i);
            if (sp.dialogId == post.dialogId && sp.isRecommended) {
                remoteSearchPosts.set(i, sp.withRecommended(false));
            }
        }
        List<FeedPost> combined = mergeAndSortPosts(allPosts, promoted);
        allPosts.clear();
        allPosts.addAll(combined);
        rebuildOldestCursors();
        rebuildChannelChips();
        applyChannelFilterAndNotify();
        updateSubtitle();
    }

    private boolean isSubscribedChannelDialog(long dialogId) {
        if (dialogId >= 0L) {
            return false;
        }
        if (hasChannelDialog(dialogId)) {
            return true;
        }
        try {
            TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(-dialogId);
            return chat != null && ChatObject.isChannelAndNotMegaGroup(chat) && !chat.left && !chat.kicked
                    && MessagesController.getInstance(currentAccount).dialogs_dict.get(dialogId) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void saveCurrentScrollPosition() {
        if (layoutManager == null || listView == null) {
            return;
        }
        int firstPos = layoutManager.findFirstVisibleItemPosition();
        if (firstPos != RecyclerView.NO_POSITION) {
            savedScrollPosition = firstPos;
            View firstChild = layoutManager.findViewByPosition(firstPos);
            savedScrollOffset = firstChild != null ? (firstChild.getTop() - listView.getPaddingTop()) : 0;
        }
    }

    private void restoreSavedScrollPositionIfNeeded() {
        if (savedScrollPosition == RecyclerView.NO_POSITION || layoutManager == null || adapter == null) {
            return;
        }
        int targetPos = savedScrollPosition;
        int targetOff = savedScrollOffset;
        savedScrollPosition = RecyclerView.NO_POSITION;
        savedScrollOffset = 0;
        if (targetPos >= 0 && targetPos < adapter.getItemCount()) {
            layoutManager.scrollToPositionWithOffset(targetPos, targetOff);
        }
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
        } else if (!TextUtils.isEmpty(post.plainText)) {
            AndroidUtilities.addToClipboard(post.plainText);
            ColgramUiKit.showNotice(this, R.drawable.msg_copy,
                    isRuLocale() ? "Текст поста скопирован" : "Post text copied", false);
        } else {
            openChannelPost(post);
        }
    }

    private void copyPostText(FeedPost post) {
        if (post == null || destroyed) {
            return;
        }
        CharSequence translated = translatedByStableId.get(post.stableId);
        String textToCopy = (autoTranslateEnabled && translated != null && translated.length() > 0)
                ? translated.toString() : post.plainText;
        if (TextUtils.isEmpty(textToCopy)) {
            shareOrCopyPostLink(post);
            return;
        }
        AndroidUtilities.addToClipboard(textToCopy);
        ColgramUiKit.showNotice(this, R.drawable.msg_copy,
                isRuLocale() ? "Текст публикации скопирован" : "Post text copied", false);
    }

    private void toggleBookmark(FeedPost post) {
        if (post == null || destroyed) {
            return;
        }
        String key = ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId);
        boolean saved = ColgramNewsConfig.togglePostBookmarked(resolveSafeContext(), key);
        if (saved) {
            bookmarkedKeys.add(key);
        } else {
            bookmarkedKeys.remove(key);
        }
        if (showBookmarksOnly) {
            applyChannelFilterAndNotify();
        }
        boolean ru = isRuLocale();
        ColgramUiKit.showNotice(this, saved ? R.drawable.msg_fave : R.drawable.msg_unfave,
                saved ? (ru ? "Сохранено в закладки" : "Saved to bookmarks")
                        : (ru ? "Удалено из закладок" : "Removed from bookmarks"),
                false);
    }

    private void toggleAddedChannel(long dialogId, String channelTitle) {
        if (dialogId == 0L || destroyed) {
            return;
        }
        boolean nowAdded = !addedChannelIds.contains(dialogId);
        if (nowAdded) {
            addedChannelIds.add(dialogId);
            hiddenChannelIds.remove(dialogId);
            ColgramNewsConfig.setChannelHidden(resolveSafeContext(), dialogId, false);
        } else {
            addedChannelIds.remove(dialogId);
        }
        addedFilterCustom = !addedChannelIds.isEmpty();
        ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), addedFilterCustom);
        ColgramNewsConfig.setChannelAdded(resolveSafeContext(), dialogId, nowAdded);
        applyChannelFilterAndNotify();
        boolean ru = isRuLocale();
        ColgramUiKit.showNotice(this, R.drawable.msg_channel,
                nowAdded ? (ru ? ("Канал «" + channelTitle + "» добавлен") : ("Added " + channelTitle))
                        : (ru ? ("Канал «" + channelTitle + "» убран из «Добавлены»") : ("Removed " + channelTitle)),
                false);
    }

    private void hideChannelFromFeed(long dialogId, String channelTitle) {
        if (dialogId == 0L || destroyed) {
            return;
        }
        hiddenChannelIds.add(dialogId);
        ColgramNewsConfig.setChannelHidden(resolveSafeContext(), dialogId, true);
        if (selectedChannelDialogId == dialogId) {
            selectedChannelDialogId = 0L;
        }
        rebuildChannelChips();
        applyChannelFilterAndNotify();
        updateSubtitle();
        boolean ru = isRuLocale();
        ColgramUiKit.showNotice(this, R.drawable.msg_mute,
                ru ? ("Канал «" + channelTitle + "» скрыт из ленты")
                        : ("Hidden " + channelTitle + " from News"),
                false);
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
    public void onPause() {
        saveCurrentScrollPosition();
        super.onPause();
    }

    @Override
    public void onResume() {
        super.onResume();
        Context ctx = resolveSafeContext();
        long epochNow = ColgramNewsConfig.getCacheEpoch();
        boolean prefsChanged = (compactMode != ColgramNewsConfig.isCompactMode(ctx))
                || (autoTranslateEnabled != ColgramNewsConfig.isAutoTranslateEnabled(ctx))
                || (showChannelStripPref != ColgramNewsConfig.isChannelStripVisible(ctx))
                || (addedFilterCustom != ColgramNewsConfig.isAddedFilterCustom(ctx))
                || (epochNow != observedCacheEpoch);
        if (prefsChanged) {
            reloadPreferences(ctx);
            if (expandIconView != null) {
                expandIconView.setExpandedMode(!compactMode);
            }
            applyThemeToChrome();
            rebuildChannelChips();
            applyChannelFilterAndNotify();
        }
        restoreSavedScrollPositionIfNeeded();
        blur3_InvalidateBlur();
        boolean stale = lastNetworkRefreshMs == 0L || (SystemClock.elapsedRealtime() - lastNetworkRefreshMs) > 60_000L;
        if (allPosts.isEmpty() || epochNow != observedCacheEpoch || stale) {
            loadFromCacheAndMaybeRefresh(true);
        } else if (autoTranslateEnabled) {
            translateVisibleForeignPostsIfNeeded();
        }
        if (recommendedPosts.isEmpty() && !loadingRecommendations) {
            fetchRecommendedChannelsAndPosts(false);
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
        NewsColors nc = resolveNewsColors();
        pullStatusBg.setColor(nc.glassFill);
        pullStatusBg.setStroke(Math.max(1, dp(0.8f)), nc.glassStroke);
        pullStatusBar.setText(text);
        pullStatusBar.setTextColor(nc.segmentActiveText);
        pullStatusBar.setVisibility(View.VISIBLE);
    }

    private void applySegmentedStyle(NewsColors nc) {
        applySegmentedStyle(nc, false);
    }

    private void applySegmentedStyle(NewsColors nc, boolean animate) {
        if (segmentedCapsuleBg != null) {
            segmentedCapsuleBg.setColor(nc.glassFill);
            segmentedCapsuleBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
        }
        if (segmentActiveIndicatorBg != null) {
            segmentActiveIndicatorBg.setColor(nc.segmentActiveBg);
        }
        boolean forYouActive = activeTab == ColgramNewsConfig.TAB_FOR_YOU;
        if (tabForYouBtn != null && tabForYouBg != null) {
            tabForYouBg.setColor(Color.TRANSPARENT);
            tabForYouBtn.setTextColor(forYouActive ? nc.segmentActiveText : nc.segmentInactiveText);
        }
        if (tabAddedBtn != null && tabAddedBg != null) {
            tabAddedBg.setColor(Color.TRANSPARENT);
            tabAddedBtn.setTextColor(!forYouActive ? nc.segmentActiveText : nc.segmentInactiveText);
        }
        updateSlidingSegmentIndicator(animate);
        if (animate) {
            View activeBtn = forYouActive ? tabForYouBtn : tabAddedBtn;
            if (activeBtn != null) {
                ColgramMenuChrome.Motion.animatePillStateChange(activeBtn, true);
            }
        }
    }

    private void updateSlidingSegmentIndicator(boolean animate) {
        if (segmentActiveIndicator == null || segmentedCapsule == null) return;
        View target = (activeTab == ColgramNewsConfig.TAB_ADDED) ? tabAddedBtn : tabForYouBtn;
        if (target == null) return;
        int targetW = target.getWidth();
        if (targetW <= 0) return;
        float targetX = target.getLeft();
        ViewGroup.LayoutParams rawLp = segmentActiveIndicator.getLayoutParams();
        if (rawLp == null) return;
        if (segmentSlideAnim != null) {
            segmentSlideAnim.cancel();
            segmentSlideAnim = null;
        }
        if (!animate
                || !segmentedCapsule.isAttachedToWindow()
                || !ColgramMenuChrome.Motion.isMotionAllowed(segmentedCapsule.getContext())
                || rawLp.width <= 0) {
            if (rawLp.width != targetW) {
                rawLp.width = targetW;
                segmentActiveIndicator.setLayoutParams(rawLp);
            }
            segmentActiveIndicator.setTranslationX(targetX);
            return;
        }
        final float startX = segmentActiveIndicator.getTranslationX();
        final int startW = rawLp.width > 0 ? rawLp.width : targetW;
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(240L);
        anim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        anim.addUpdateListener(a -> {
            if (segmentActiveIndicator == null) return;
            float f = (float) a.getAnimatedValue();
            segmentActiveIndicator.setTranslationX(startX + (targetX - startX) * f);
            ViewGroup.LayoutParams lp = segmentActiveIndicator.getLayoutParams();
            int nextW = Math.round(startW + (targetW - startW) * f);
            if (lp != null && lp.width != nextW) {
                lp.width = nextW;
                segmentActiveIndicator.setLayoutParams(lp);
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (segmentSlideAnim == anim) {
                    segmentSlideAnim = null;
                }
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                if (segmentSlideAnim == anim) {
                    segmentSlideAnim = null;
                }
            }
        });
        segmentSlideAnim = anim;
        anim.start();
    }

    private void applyThemeToChrome() {
        NewsColors nc = resolveNewsColors();
        int bgWhite = nc.bgCanvas;
        int titleColor = nc.titleText;
        int subColor = nc.metaText;
        int iconColor = nc.titleText;
        int dividerColor = nc.divider;

        if (actionBar != null) {
            actionBar.setBackgroundColor(bgWhite);
            actionBar.setTitleColor(titleColor);
            actionBar.setSubtitleColor(subColor);
            actionBar.setItemsColor(iconColor, false);
            actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarActionModeDefaultSelector, resourceProvider), false);
        }
        if (rootContainer != null) {
            rootContainer.setBackgroundColor(bgWhite);
        }
        if (premiumHeaderContainer != null) {
            premiumHeaderContainer.setBackgroundColor(nc.headerScrim);
        }
        int circleRipple = ColgramAeroStyler.Palette.resolve(resourceProvider).dark ? 0x28FFFFFF : 0x1A000000;
        if (backGlassBtn != null) {
            backGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        }
        if (backGlassBg != null) {
            backGlassBg.setColor(nc.glassFill);
            backGlassBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
        }
        if (backGlassIcon != null) {
            backGlassIcon.setColorFilter(new PorterDuffColorFilter(titleColor, PorterDuff.Mode.SRC_IN));
        }
        if (slidersGlassBtn != null) {
            slidersGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        }
        if (slidersGlassBg != null) {
            slidersGlassBg.setColor(nc.glassFill);
            slidersGlassBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
        }
        if (slidersIconView != null) {
            slidersIconView.setTintColor(titleColor);
        }
        if (expandGlassBtn != null) {
            expandGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        }
        if (expandGlassBg != null) {
            expandGlassBg.setColor(nc.glassFill);
            expandGlassBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
        }
        if (expandIconView != null) {
            expandIconView.setTintColor(titleColor);
        }
        applySegmentedStyle(nc);

        if (searchBarBg != null) {
            searchBarBg.setColor(nc.searchBg);
        }
        if (searchBarIcon != null) {
            searchBarIcon.setColorFilter(new PorterDuffColorFilter(subColor, PorterDuff.Mode.SRC_IN));
        }
        if (searchEditText != null) {
            searchEditText.setTextColor(titleColor);
            searchEditText.setHintTextColor(subColor);
        }
        if (searchClearBtn != null) {
            searchClearBtn.setColorFilter(new PorterDuffColorFilter(subColor, PorterDuff.Mode.SRC_IN));
        }
        if (searchGuideBtn != null) {
            searchGuideBtn.setColorFilter(new PorterDuffColorFilter(nc.accentBlue, PorterDuff.Mode.SRC_IN));
        }

        if (channelStripWrapper != null) {
            channelStripWrapper.setBackgroundColor(nc.headerScrim);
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

    /* =========================================================================
       Bulletproof 4-Layer Channel Discovery & Instant Cache + Capped Sync
       ========================================================================= */

    private List<ChannelInfo> snapshotSubscribedChannelsFromMemory() {
        Map<Long, ChannelInfo> byDialog = new LinkedHashMap<>();
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            ArrayList<TLRPC.Dialog> dialogs = mc.getAllDialogs();
            if (dialogs != null) {
                ArrayList<TLRPC.Dialog> copy = new ArrayList<>(dialogs);
                for (int i = 0; i < copy.size(); i++) {
                    collectChannelFromDialog(mc, copy.get(i), byDialog);
                }
            }
            LongSparseArray<TLRPC.Dialog> dict = mc.dialogs_dict;
            if (dict != null) {
                for (int i = 0, n = dict.size(); i < n; i++) {
                    collectChannelFromDialog(mc, dict.valueAt(i), byDialog);
                }
            }
        } catch (Throwable ignored) {}
        return sortAndTrimChannels(byDialog);
    }

    private void collectChannelFromDialog(MessagesController mc, TLRPC.Dialog d, Map<Long, ChannelInfo> out) {
        if (d == null || d.id >= 0) {
            return;
        }
        long chatId = -d.id;
        TLRPC.Chat chat = mc.getChat(chatId);
        if (chat == null || !ChatObject.isChannelAndNotMegaGroup(chat) || chat.left || chat.kicked) {
            return;
        }
        cacheChat(chat);
        String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chatId);
        String uname = chat.username != null ? chat.username : "";
        ChannelInfo prev = out.get(d.id);
        int date = prev != null ? Math.max(prev.lastDate, d.last_message_date) : d.last_message_date;
        out.put(d.id, new ChannelInfo(d.id, chatId, chat.access_hash, title, uname, date));
    }

    private static List<ChannelInfo> sortAndTrimChannels(Map<Long, ChannelInfo> byDialog) {
        List<ChannelInfo> result = new ArrayList<>(byDialog.values());
        Collections.sort(result, (a, b) -> Integer.compare(b.lastDate, a.lastDate));
        if (result.size() > MAX_CACHED_CHANNELS) {
            return new ArrayList<>(result.subList(0, MAX_CACHED_CHANNELS));
        }
        return result;
    }

    private void loadFromCacheAndMaybeRefresh(boolean allowInitialNetworkRefresh) {
        if (destroyed) {
            return;
        }
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final List<ChannelInfo> memChannels = snapshotSubscribedChannelsFromMemory();

        /* Trigger Telegram dialog load if memory dialogs are still empty on cold start */
        if (memChannels.isEmpty() && !mc.dialogsLoaded && !dialogsBootstrapTriggered) {
            dialogsBootstrapTriggered = true;
            try {
                mc.loadDialogs(0, 0, 100, true);
                mc.loadDialogs(0, 0, 100, false);
            } catch (Throwable ignored) {}
        }

        /* Layer 0: Instant Frame-1 RAM cache harvest (ZERO wait on storageQueue!) */
        final List<FeedPost> memFallback = new ArrayList<>();
        try {
            LongSparseArray<ArrayList<MessageObject>> dm = mc.dialogMessage;
            if (dm != null) {
                for (int i = 0; i < memChannels.size(); i++) {
                    ChannelInfo ch = memChannels.get(i);
                    ArrayList<MessageObject> arr = dm.get(ch.dialogId);
                    if (arr != null) {
                        for (int j = 0; j < arr.size(); j++) {
                            MessageObject mo = arr.get(j);
                            if (mo != null && mo.messageOwner != null) {
                                FeedPost fp = toFeedPost(currentAccount, ch, mo.messageOwner, mo);
                                if (fp != null) {
                                    memFallback.add(fp);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        /* Render Frame-1 RAM posts immediately so the user NEVER sees a blank screen */
        if (allPosts.isEmpty() && !memChannels.isEmpty()) {
            channels.clear();
            channels.addAll(memChannels);
            syncSubscribedDialogIds();
            if (!memFallback.isEmpty()) {
                List<FeedPost> instantMerged = mergeAndSortPosts(memFallback, null);
                allPosts.clear();
                allPosts.addAll(instantMerged);
                rebuildOldestCursors();
            }
            rebuildChannelChips();
            applyChannelFilterAndNotify();
            updateSubtitle();
        }

        /* Layer 1: Deep SQLite discovery (dialogs JOIN chats + balanced per-channel messages_v2) */
        final MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
        storage.getStorageQueue().postRunnable(() -> {
            if (destroyed) {
                return;
            }
            final Map<Long, ChannelInfo> mergedChannelMap = new LinkedHashMap<>();
            for (int i = 0; i < memChannels.size(); i++) {
                ChannelInfo ch = memChannels.get(i);
                mergedChannelMap.put(ch.dialogId, ch);
            }
            final ArrayList<TLRPC.Chat> discoveredChats = new ArrayList<>();
            final List<FeedPost> loaded = new ArrayList<>();

            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    /* Discover subscribed channels directly from SQLite dialogs + chats tables so
                       cold-boot / archived / deep channels are NEVER missed even before dialogsLoaded! */
                    SQLiteCursor chCursor = null;
                    try {
                        chCursor = db.queryFinalized(
                                "SELECT d.did, d.date, c.data FROM dialogs AS d "
                                        + "INNER JOIN chats AS c ON c.uid = -d.did "
                                        + "WHERE d.did < 0 ORDER BY d.date DESC LIMIT 160");
                        while (chCursor.next()) {
                            if (destroyed) {
                                break;
                            }
                            long did = chCursor.longValue(0);
                            int dateSec = chCursor.intValue(1);
                            NativeByteBuffer data = chCursor.byteBufferValue(2);
                            if (data == null) {
                                continue;
                            }
                            try {
                                TLRPC.Chat chat = TLRPC.Chat.TLdeserialize(data, data.readInt32(false), false);
                                if (chat != null && ChatObject.isChannelAndNotMegaGroup(chat)
                                        && !chat.left && !chat.kicked) {
                                    cacheChat(chat);
                                    long chatId = -did;
                                    if (mc.getChat(chatId) == null) {
                                        discoveredChats.add(chat);
                                    }
                                    String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chatId);
                                    String uname = chat.username != null ? chat.username : "";
                                    ChannelInfo prev = mergedChannelMap.get(did);
                                    int bestDate = prev != null ? Math.max(prev.lastDate, dateSec) : dateSec;
                                    long bestHash = chat.access_hash != 0L ? chat.access_hash
                                            : (prev != null ? prev.accessHash : 0L);
                                    mergedChannelMap.put(did, new ChannelInfo(did, chatId, bestHash, title, uname, bestDate));
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                data.reuse();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (chCursor != null) {
                            try {
                                chCursor.dispose();
                            } catch (Throwable ignored) {}
                        }
                    }

                    final List<ChannelInfo> effectiveChannels = sortAndTrimChannels(mergedChannelMap);
                    long selfId = UserConfig.getInstance(currentAccount).getClientUserId();

                    /* Balanced per-channel query prevents 1 noisy channel from starving all others */
                    for (int i = 0; i < effectiveChannels.size(); i++) {
                        if (destroyed) {
                            break;
                        }
                        ChannelInfo ch = effectiveChannels.get(i);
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
                                        ensureChannelPeerId(msg, ch.chatId);
                                        FeedPost fp = toFeedPost(currentAccount, ch, msg, null);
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

            final List<ChannelInfo> finalChannels = sortAndTrimChannels(mergedChannelMap);
            safeExecute(() -> {
                List<FeedPost> merged = mergeAndSortPosts(loaded, memFallback);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    if (!discoveredChats.isEmpty()) {
                        try {
                            mc.putChats(discoveredChats, true);
                        } catch (Throwable ignored) {}
                    }
                    initialCacheCompleted = true;
                    channels.clear();
                    channels.addAll(finalChannels);
                    syncSubscribedDialogIds();
                    if (selectedChannelDialogId != 0L && !mergedChannelMap.containsKey(selectedChannelDialogId)) {
                        selectedChannelDialogId = 0L;
                    }
                    List<FeedPost> combined = allPosts.isEmpty() ? merged : mergeAndSortPosts(allPosts, merged);
                    allPosts.clear();
                    allPosts.addAll(combined);
                    rebuildOldestCursors();
                    rebuildChannelChips();
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                    if (allowInitialNetworkRefresh && !channels.isEmpty()
                            && (allPosts.size() < 8
                            || (SystemClock.elapsedRealtime() - lastNetworkRefreshMs) > 60_000L)) {
                        refreshFromNetwork(false);
                    } else if (channels.isEmpty() && allowInitialNetworkRefresh) {
                        pendingRefreshOnConnect = true;
                        try {
                            mc.loadDialogs(0, 0, 100, false);
                        } catch (Throwable ignored) {}
                    }
                    if (allowInitialNetworkRefresh && recommendedPosts.isEmpty() && !loadingRecommendations) {
                        fetchRecommendedChannelsAndPosts(false);
                    }
                });
            });
        });
    }

    private static void ensureChannelPeerId(TLRPC.Message msg, long chatId) {
        if (msg != null && msg.peer_id == null && chatId > 0) {
            TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
            peer.channel_id = chatId;
            msg.peer_id = peer;
        }
    }

    private void rebuildOldestCursors() {
        hasAnyPosts = !allPosts.isEmpty();
        HashMap<Long, Integer> next = new HashMap<>();
        for (int i = 0; i < allPosts.size(); i++) {
            FeedPost p = allPosts.get(i);
            if (p.msgId <= 0) {
                continue;
            }
            Integer prev = next.get(p.dialogId);
            if (prev == null || p.msgId < prev) {
                next.put(p.dialogId, p.msgId);
            }
        }
        oldestMsgIdByDialog.putAll(next);
        oldestMsgIdByDialog.keySet().retainAll(next.keySet());
    }

    private void refreshFromNetwork(boolean manual) {
        if (destroyed) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!manual && floodWaitUntilMs > now) {
            return;
        }
        if (!manual && lastNetworkRefreshMs > 0 && (now - lastNetworkRefreshMs) < MIN_NETWORK_REFRESH_MS) {
            return;
        }
        if (refreshingNetwork) {
            if (!manual) {
                return;
            }
            // Manual retry cancels any stalled prior batch cleanly
            batchGeneration.incrementAndGet();
            clearBatchWatchdog();
            cancelAllActiveRequests();
            refreshingNetwork = false;
        }

        final List<ChannelInfo> channelSnap = !channels.isEmpty()
                ? new ArrayList<>(channels)
                : snapshotSubscribedChannelsFromMemory();
        if (channelSnap.isEmpty()) {
            updatePullStatusBanner(null, false);
            fetchRecommendedChannelsAndPosts(manual);
            if (manual) {
                try {
                    MessagesController.getInstance(currentAccount).loadDialogs(0, 0, 100, false);
                } catch (Throwable ignored) {}
                if (recommendedPosts.isEmpty()) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_channel,
                            isRuLocale() ? "Загружаем рекомендованные каналы…" : "Loading recommended channels…",
                            false);
                }
            }
            return;
        }

        int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (!ColgramNewsConfig.isConnectionReadyForSync(connState)) {
            pendingRefreshOnConnect = true;
            if (manual) {
                updatePullStatusBanner(isRuLocale() ? "Ожидание подключения к сети…" : "Waiting for network…", true);
                uiHandler.postDelayed(() -> {
                    if (!destroyed && !refreshingNetwork) {
                        updatePullStatusBanner(null, false);
                    }
                }, 2400L);
            }
            return;
        }

        final List<ChannelInfo> eligible = new ArrayList<>();
        for (int i = 0; i < channelSnap.size(); i++) {
            ChannelInfo ch = channelSnap.get(i);
            if (hiddenChannelIds.contains(ch.dialogId)) {
                continue;
            }
            if (activeTab == ColgramNewsConfig.TAB_ADDED
                    && !ColgramNewsConfig.shouldIncludeInAddedTab(
                            ch.dialogId, true, false, addedFilterCustom, addedChannelIds)) {
                continue;
            }
            eligible.add(ch);
        }
        final List<ChannelInfo> pool = eligible.isEmpty() ? channelSnap : eligible;

        final List<ChannelInfo> targets = new ArrayList<>();
        if (selectedChannelDialogId != 0L) {
            for (int i = 0; i < channelSnap.size(); i++) {
                if (channelSnap.get(i).dialogId == selectedChannelDialogId) {
                    targets.add(channelSnap.get(i));
                    break;
                }
            }
        }
        if (targets.isEmpty()) {
            int total = pool.size();
            int count = Math.min(MAX_NETWORK_CHANNELS, total);
            int start = total > 0 ? (networkRoundRobinOffset % total) : 0;
            for (int i = 0; i < count; i++) {
                targets.add(pool.get((start + i) % total));
            }
            networkRoundRobinOffset = (start + count) % Math.max(1, total);
        }

        if (manual) {
            exhaustedDialogs.clear();
        }
        refreshingNetwork = true;
        pendingRefreshOnConnect = false;
        lastNetworkRefreshMs = now;
        if (manual) {
            updatePullStatusBanner(isRuLocale() ? "Обновление ленты…" : "Refreshing feed…", true);
        }
        if (allPosts.isEmpty() && adapter != null) {
            adapter.notifyDataSetChanged();
        }

        fetchHistoryBatch(channelSnap, targets, 0, NETWORK_LIMIT_PER_CHANNEL, manual, false);
        if (activeTab == ColgramNewsConfig.TAB_FOR_YOU && (manual || recommendedPosts.isEmpty())) {
            fetchRecommendedChannelsAndPosts(manual);
        }
    }

    private void loadOlderPageFromNetwork() {
        if (destroyed || loadingOlderPage || refreshingNetwork || channels.isEmpty()
                || allPosts.size() >= MAX_FEED_POSTS) {
            return;
        }
        if (floodWaitUntilMs > SystemClock.elapsedRealtime()) {
            return;
        }
        int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (!ColgramNewsConfig.isConnectionReadyForSync(connState)) {
            return;
        }

        final List<ChannelInfo> channelSnap = new ArrayList<>(channels);
        final List<ChannelInfo> targets = new ArrayList<>();
        if (selectedChannelDialogId != 0L) {
            if (!exhaustedDialogs.contains(selectedChannelDialogId)) {
                for (int i = 0; i < channelSnap.size(); i++) {
                    if (channelSnap.get(i).dialogId == selectedChannelDialogId) {
                        targets.add(channelSnap.get(i));
                        break;
                    }
                }
            }
        } else {
            int total = channelSnap.size();
            boolean[] eligibleMask = new boolean[total];
            for (int i = 0; i < total; i++) {
                ChannelInfo ch = channelSnap.get(i);
                if (hiddenChannelIds.contains(ch.dialogId) || exhaustedDialogs.contains(ch.dialogId)) {
                    continue;
                }
                if (activeTab == ColgramNewsConfig.TAB_ADDED
                        && !ColgramNewsConfig.shouldIncludeInAddedTab(
                                ch.dialogId, true, false, addedFilterCustom, addedChannelIds)) {
                    continue;
                }
                Integer oldest = oldestMsgIdByDialog.get(ch.dialogId);
                if (oldest == null || oldest > 1) {
                    eligibleMask[i] = true;
                }
            }
            List<Integer> picked = ColgramNewsConfig.selectPaginationBatchIndices(
                    total, paginationRoundRobinOffset, PAGINATION_BATCH_CHANNELS, eligibleMask);
            for (int i = 0; i < picked.size(); i++) {
                targets.add(channelSnap.get(picked.get(i)));
            }
            if (!picked.isEmpty()) {
                paginationRoundRobinOffset = (picked.get(picked.size() - 1) + 1) % Math.max(1, total);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        loadingOlderPage = true;
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        fetchHistoryBatch(channelSnap, targets, -1, PAGINATION_LIMIT_PER_CHANNEL, false, true);
    }

    /* =========================================================================
       Telegram Premium "Для Вас" Real Recommendations (TL_channels_getChannelRecommendations)
       ========================================================================= */

    private void fetchRecommendedChannelsAndPosts(boolean manual) {
        if (destroyed || loadingRecommendations) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!manual && floodWaitUntilMs > now) {
            return;
        }
        if (!manual && lastRecRefreshMs > 0L && (now - lastRecRefreshMs) < MIN_REC_REFRESH_MS
                && !recommendedPosts.isEmpty()) {
            return;
        }
        int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (!ColgramNewsConfig.isConnectionReadyForSync(connState)) {
            pendingRefreshOnConnect = true;
            return;
        }

        loadingRecommendations = true;
        lastRecRefreshMs = now;
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final List<ChannelInfo> seedCandidates = new ArrayList<>();
        for (int i = 0; i < channels.size() && seedCandidates.size() < MAX_REC_SEED_CHANNELS; i++) {
            ChannelInfo ch = channels.get(i);
            if (!hiddenChannelIds.contains(ch.dialogId) && ch.chatId > 0L) {
                long hash = ch.accessHash;
                if (hash == 0L) {
                    TLRPC.Chat c = mc.getChat(ch.chatId);
                    if (c != null) {
                        hash = c.access_hash;
                    }
                }
                if (hash != 0L) {
                    seedCandidates.add(new ChannelInfo(ch.dialogId, ch.chatId, hash, ch.title, ch.username, ch.lastDate));
                }
            }
        }

        final Map<Long, ChannelInfo> discoveredRecs = Collections.synchronizedMap(new LinkedHashMap<>());
        final ArrayList<TLRPC.Chat> persistedRecChats = new ArrayList<>();
        final int rpcFlags = ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagDoNotWaitFloodWait;

        /* Step 1: Global personalized Telegram channel recommendations (flags = 0) */
        TLRPC.TL_channels_getChannelRecommendations globalReq = new TLRPC.TL_channels_getChannelRecommendations();
        globalReq.flags = 0;
        final int[] globalReqId = new int[1];
        int reqId = cm.sendRequest(globalReq, (response, error) -> {
            activeReqIds.remove(globalReqId[0]);
            if (destroyed) {
                loadingRecommendations = false;
                return;
            }
            if (error == null && response instanceof TLRPC.messages_Chats) {
                collectRecommendedChats(((TLRPC.messages_Chats) response).chats, discoveredRecs, persistedRecChats);
            } else if (error != null && !TextUtils.isEmpty(error.text)) {
                int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                if (floodSec > 0) {
                    floodWaitUntilMs = SystemClock.elapsedRealtime() + floodSec * 1000L;
                    loadingRecommendations = false;
                    return;
                }
            }
            /* Step 2: Supplement with similar channels seeded from user's top subscribed channels */
            if (discoveredRecs.size() < MAX_RECOMMENDED_CHANNELS && !seedCandidates.isEmpty()) {
                fetchSeededRecommendations(seedCandidates, discoveredRecs, persistedRecChats, rpcFlags);
            } else {
                finalizeDiscoveredRecommendations(discoveredRecs, persistedRecChats);
            }
        }, rpcFlags);
        globalReqId[0] = reqId;
        activeReqIds.add(reqId);
    }

    private void fetchSeededRecommendations(
            List<ChannelInfo> seeds,
            Map<Long, ChannelInfo> discoveredRecs,
            ArrayList<TLRPC.Chat> persistedRecChats,
            int rpcFlags) {
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final AtomicInteger pending = new AtomicInteger(seeds.size());
        for (int i = 0; i < seeds.size(); i++) {
            ChannelInfo seed = seeds.get(i);
            TLRPC.TL_channels_getChannelRecommendations req = new TLRPC.TL_channels_getChannelRecommendations();
            req.flags = 1;
            TLRPC.TL_inputChannel ic = new TLRPC.TL_inputChannel();
            ic.channel_id = seed.chatId;
            ic.access_hash = seed.accessHash;
            req.channel = ic;

            final int[] reqIdHolder = new int[1];
            int rid = cm.sendRequest(req, (response, error) -> {
                activeReqIds.remove(reqIdHolder[0]);
                if (!destroyed && error == null && response instanceof TLRPC.messages_Chats) {
                    collectRecommendedChats(((TLRPC.messages_Chats) response).chats, discoveredRecs, persistedRecChats);
                }
                if (pending.decrementAndGet() == 0) {
                    finalizeDiscoveredRecommendations(discoveredRecs, persistedRecChats);
                }
            }, rpcFlags);
            reqIdHolder[0] = rid;
            activeReqIds.add(rid);
        }
    }

    private void collectRecommendedChats(
            @Nullable ArrayList<TLRPC.Chat> rawChats,
            Map<Long, ChannelInfo> discoveredRecs,
            ArrayList<TLRPC.Chat> persistedRecChats) {
        if (rawChats == null || rawChats.isEmpty()) {
            return;
        }
        synchronized (persistedRecChats) {
            for (int i = 0; i < rawChats.size(); i++) {
                TLRPC.Chat chat = rawChats.get(i);
                if (chat == null || chat.id <= 0L || chat.access_hash == 0L || chat.kicked
                        || !ChatObject.isChannelAndNotMegaGroup(chat)) {
                    continue;
                }
                long did = -chat.id;
                if (isSubscribedChannelDialog(did) || hiddenChannelIds.contains(did)) {
                    continue;
                }
                cacheChat(chat);
                if (!discoveredRecs.containsKey(did) && discoveredRecs.size() < MAX_RECOMMENDED_CHANNELS) {
                    String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chat.id);
                    String uname = chat.username != null ? chat.username : "";
                    discoveredRecs.put(did, new ChannelInfo(did, chat.id, chat.access_hash, title, uname, 0));
                    persistedRecChats.add(chat);
                }
            }
        }
    }

    private void finalizeDiscoveredRecommendations(
            Map<Long, ChannelInfo> discoveredRecs,
            ArrayList<TLRPC.Chat> persistedRecChats) {
        if (destroyed) {
            loadingRecommendations = false;
            return;
        }
        final List<ChannelInfo> recList;
        synchronized (discoveredRecs) {
            recList = new ArrayList<>(discoveredRecs.values());
        }
        final ArrayList<TLRPC.Chat> toPersist;
        synchronized (persistedRecChats) {
            toPersist = new ArrayList<>(persistedRecChats);
        }
        if (!toPersist.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed) {
                    try {
                        MessagesController.getInstance(currentAccount).putChats(toPersist, false);
                        MessagesStorage.getInstance(currentAccount).putUsersAndChats(null, toPersist, true, true);
                    } catch (Throwable ignored) {}
                }
            });
        }
        if (recList.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> loadingRecommendations = false);
            return;
        }
        fetchRecommendedPostsBatch(recList);
    }

    private void fetchRecommendedPostsBatch(List<ChannelInfo> recTargets) {
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final List<FeedPost> fetchedRecs = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger nextIndex = new AtomicInteger(0);
        final AtomicInteger inFlight = new AtomicInteger(0);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean floodAborted = new AtomicBoolean(false);
        final int total = recTargets.size();
        final int rpcFlags = ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagDoNotWaitFloodWait;

        final Runnable finishRec = () -> {
            if (!finalized.compareAndSet(false, true)) {
                return;
            }
            final List<FeedPost> snapshot;
            synchronized (fetchedRecs) {
                snapshot = new ArrayList<>(fetchedRecs);
            }
            safeExecute(() -> {
                List<FeedPost> sorted = mergeAndSortPosts(snapshot, null);
                AndroidUtilities.runOnUIThread(() -> {
                    loadingRecommendations = false;
                    if (destroyed) {
                        return;
                    }
                    recommendedChannels.clear();
                    recommendedChannels.addAll(recTargets);
                    recommendedPosts.clear();
                    for (int i = 0; i < sorted.size(); i++) {
                        FeedPost fp = sorted.get(i);
                        if (!isSubscribedChannelDialog(fp.dialogId)) {
                            recommendedPosts.add(fp.withRecommended(true));
                        }
                    }
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                });
            });
        };

        final Runnable[] pump = new Runnable[1];
        pump[0] = () -> {
            if (destroyed || finalized.get()) {
                return;
            }
            while (!floodAborted.get() && inFlight.get() < MAX_CONCURRENT_REQUESTS) {
                int idx = nextIndex.getAndIncrement();
                if (idx >= total) {
                    break;
                }
                final ChannelInfo ch = recTargets.get(idx);
                TLRPC.InputPeer peer = resolveChannelInputPeer(mc, ch.dialogId, ch.chatId, ch.accessHash);
                if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
                    continue;
                }
                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
                req.peer = peer;
                req.limit = RECOMMENDED_POSTS_PER_CHANNEL;
                req.offset_id = 0;
                req.offset_date = 0;
                req.add_offset = 0;
                req.max_id = 0;
                req.min_id = 0;
                req.hash = 0;

                inFlight.incrementAndGet();
                final int[] reqIdHolder = new int[1];
                int reqId = cm.sendRequest(req, (response, error) -> {
                    int doneId = reqIdHolder[0];
                    if (doneId != 0) {
                        activeReqIds.remove(doneId);
                    }
                    if (!destroyed && error == null && response instanceof TLRPC.messages_Messages) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res.chats != null && !res.chats.isEmpty()) {
                            for (int c = 0; c < res.chats.size(); c++) {
                                cacheChat(res.chats.get(c));
                            }
                            AndroidUtilities.runOnUIThread(() -> {
                                if (!destroyed) {
                                    try {
                                        mc.putChats(res.chats, false);
                                        MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                                    } catch (Throwable ignored) {}
                                }
                            });
                        }
                        if (res.messages != null) {
                            for (int m = 0; m < res.messages.size(); m++) {
                                TLRPC.Message msg = res.messages.get(m);
                                ensureChannelPeerId(msg, ch.chatId);
                                FeedPost fp = toFeedPost(currentAccount, ch, msg, null, true);
                                if (fp != null) {
                                    fetchedRecs.add(fp);
                                }
                            }
                        }
                    } else if (error != null && !TextUtils.isEmpty(error.text)) {
                        int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                        if (floodSec > 0) {
                            floodWaitUntilMs = SystemClock.elapsedRealtime() + floodSec * 1000L;
                            floodAborted.set(true);
                        }
                    }
                    int rem = inFlight.decrementAndGet();
                    if (destroyed) {
                        loadingRecommendations = false;
                        return;
                    }
                    if (!floodAborted.get() && nextIndex.get() < total) {
                        pump[0].run();
                    } else if (rem == 0) {
                        finishRec.run();
                    }
                }, rpcFlags);
                reqIdHolder[0] = reqId;
                activeReqIds.add(reqId);
            }
            if (inFlight.get() == 0 && (floodAborted.get() || nextIndex.get() >= total)) {
                finishRec.run();
            }
        };
        pump[0].run();
    }

    /* =========================================================================
       Local + Remote Telegram Search (TL_messages_searchGlobal + TL_channels_searchPosts)
       ========================================================================= */

    private void cancelRemoteSearch() {
        if (searchDebounceRunnable != null) {
            uiHandler.removeCallbacks(searchDebounceRunnable);
            searchDebounceRunnable = null;
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        if (remoteSearchGlobalReqId != 0) {
            try {
                cm.cancelRequest(remoteSearchGlobalReqId, true);
            } catch (Throwable ignored) {}
            activeReqIds.remove(remoteSearchGlobalReqId);
            remoteSearchGlobalReqId = 0;
        }
        if (remoteSearchPublicReqId != 0) {
            try {
                cm.cancelRequest(remoteSearchPublicReqId, true);
            } catch (Throwable ignored) {}
            activeReqIds.remove(remoteSearchPublicReqId);
            remoteSearchPublicReqId = 0;
        }
        remoteSearchLoading = false;
    }

    private void scheduleRemoteSearch(String query, boolean immediate) {
        cancelRemoteSearch();
        final String normalized = ColgramNewsConfig.normalizeSearchQuery(query);
        if (!ColgramNewsConfig.shouldTriggerRemoteSearch(normalized)) {
            remoteSearchPosts.clear();
            remoteSearchCompletedQuery = "";
            return;
        }
        int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (!ColgramNewsConfig.isConnectionReadyForSync(connState)) {
            return;
        }
        final int gen = ++remoteSearchGeneration;
        searchDebounceRunnable = () -> {
            searchDebounceRunnable = null;
            if (!destroyed && gen == remoteSearchGeneration && normalized.equals(searchQuery)) {
                executeRemoteSearch(normalized, gen);
            }
        };
        if (immediate) {
            searchDebounceRunnable.run();
        } else {
            uiHandler.postDelayed(searchDebounceRunnable, SEARCH_DEBOUNCE_MS);
        }
    }

    private void executeRemoteSearch(final String query, final int gen) {
        if (destroyed || gen != remoteSearchGeneration) {
            return;
        }
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final boolean runPublic = ColgramNewsConfig.shouldRunPublicPostSearch(query);
        final AtomicInteger pending = new AtomicInteger(runPublic ? 2 : 1);
        final List<FeedPost> remoteCollected = Collections.synchronizedList(new ArrayList<>());
        final int rpcFlags = ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagDoNotWaitFloodWait;

        remoteSearchLoading = true;
        if (visiblePosts.isEmpty() && adapter != null) {
            adapter.notifyDataSetChanged();
        }

        final Runnable onPartDone = () -> {
            if (pending.decrementAndGet() > 0) {
                return;
            }
            final List<FeedPost> snap;
            synchronized (remoteCollected) {
                snap = new ArrayList<>(remoteCollected);
            }
            safeExecute(() -> {
                List<FeedPost> merged = mergeAndSortPosts(snap, null);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || gen != remoteSearchGeneration) {
                        return;
                    }
                    remoteSearchLoading = false;
                    remoteSearchCompletedQuery = query;
                    remoteSearchPosts.clear();
                    remoteSearchPosts.addAll(merged);
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                });
            });
        };

        /* 1. Search across ALL user's subscribed channels on Telegram (TL_messages_searchGlobal) */
        TLRPC.TL_messages_searchGlobal globalReq = new TLRPC.TL_messages_searchGlobal();
        globalReq.broadcasts_only = true;
        globalReq.q = query;
        globalReq.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        globalReq.min_date = 0;
        globalReq.max_date = 0;
        globalReq.offset_rate = 0;
        globalReq.offset_id = 0;
        globalReq.offset_peer = new TLRPC.TL_inputPeerEmpty();
        globalReq.limit = 25;

        final int[] globalReqHolder = new int[1];
        final AtomicBoolean globalDone = new AtomicBoolean(false);
        int gReqId = cm.sendRequest(globalReq, (response, error) -> {
            if (!globalDone.compareAndSet(false, true)) {
                return;
            }
            int finishedId = globalReqHolder[0];
            if (finishedId != 0) {
                activeReqIds.remove(finishedId);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (remoteSearchGlobalReqId == finishedId) {
                    remoteSearchGlobalReqId = 0;
                }
            });
            if (!destroyed && gen == remoteSearchGeneration
                    && error == null && response instanceof TLRPC.messages_Messages) {
                collectRemoteSearchMessages(mc, (TLRPC.messages_Messages) response, remoteCollected);
            }
            onPartDone.run();
        }, rpcFlags);
        globalReqHolder[0] = gReqId;
        remoteSearchGlobalReqId = gReqId;
        if (gReqId != 0 && !globalDone.get()) {
            activeReqIds.add(gReqId);
        }

        /* 2. Search worldwide public Telegram channel posts / #hashtags (TL_channels_searchPosts) */
        if (runPublic) {
            TLRPC.TL_channels_searchPosts postsReq = new TLRPC.TL_channels_searchPosts();
            if (ColgramNewsConfig.isHashtagQuery(query)) {
                postsReq.flags |= 1;
                postsReq.hashtag = query.substring(1);
            } else {
                postsReq.flags |= 2;
                postsReq.query = query;
            }
            postsReq.offset_rate = 0;
            postsReq.offset_id = 0;
            postsReq.offset_peer = new TLRPC.TL_inputPeerEmpty();
            postsReq.limit = 20;

            final int[] publicReqHolder = new int[1];
            final AtomicBoolean publicDone = new AtomicBoolean(false);
            int pReqId = cm.sendRequest(postsReq, (response, error) -> {
                if (!publicDone.compareAndSet(false, true)) {
                    return;
                }
                int finishedId = publicReqHolder[0];
                if (finishedId != 0) {
                    activeReqIds.remove(finishedId);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (remoteSearchPublicReqId == finishedId) {
                        remoteSearchPublicReqId = 0;
                    }
                });
                if (!destroyed && gen == remoteSearchGeneration
                        && error == null && response instanceof TLRPC.messages_Messages) {
                    collectRemoteSearchMessages(mc, (TLRPC.messages_Messages) response, remoteCollected);
                }
                onPartDone.run();
            }, rpcFlags);
            publicReqHolder[0] = pReqId;
            remoteSearchPublicReqId = pReqId;
            if (pReqId != 0 && !publicDone.get()) {
                activeReqIds.add(pReqId);
            }
        }
    }

    private void collectRemoteSearchMessages(
            MessagesController mc,
            TLRPC.messages_Messages res,
            List<FeedPost> out) {
        if (res == null) {
            return;
        }
        Map<Long, TLRPC.Chat> respChats = new HashMap<>();
        if (res.chats != null && !res.chats.isEmpty()) {
            for (int i = 0; i < res.chats.size(); i++) {
                TLRPC.Chat c = res.chats.get(i);
                if (c != null && c.id > 0L) {
                    respChats.put(c.id, c);
                    cacheChat(c);
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed) {
                    try {
                        mc.putChats(res.chats, false);
                        if (res.users != null && !res.users.isEmpty()) {
                            mc.putUsers(res.users, false);
                        }
                        MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                    } catch (Throwable ignored) {}
                }
            });
        }
        if (res.messages == null || res.messages.isEmpty()) {
            return;
        }
        for (int i = 0; i < res.messages.size(); i++) {
            TLRPC.Message msg = res.messages.get(i);
            if (msg == null || msg.peer_id == null) {
                continue;
            }
            long did = DialogObject.getPeerDialogId(msg.peer_id);
            if (did >= 0L) {
                continue;
            }
            long chatId = -did;
            TLRPC.Chat chat = respChats.get(chatId);
            if (chat == null) {
                chat = mc.getChat(chatId);
            }
            if (chat == null) {
                chat = chatCacheById.get(chatId);
            }
            if (chat == null || !ChatObject.isChannelAndNotMegaGroup(chat)) {
                continue;
            }
            String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chatId);
            String uname = chat.username != null ? chat.username : "";
            ChannelInfo ch = new ChannelInfo(did, chatId, chat.access_hash, title, uname, msg.date);
            boolean rec = !isSubscribedChannelDialog(did);
            FeedPost fp = toFeedPost(currentAccount, ch, msg, null, rec);
            if (fp != null) {
                out.add(fp);
            }
        }
    }

    private static TLRPC.InputPeer resolveChannelInputPeer(MessagesController mc, long dialogId, long chatId, long fallbackHash) {
        try {
            TLRPC.Chat chat = mc.getChat(chatId);
            if (chat != null && chat.access_hash != 0L) {
                TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
                peer.channel_id = chatId;
                peer.access_hash = chat.access_hash;
                return peer;
            }
            TLRPC.InputPeer resolved = mc.getInputPeer(dialogId);
            if (resolved instanceof TLRPC.TL_inputPeerChannel && resolved.access_hash != 0L) {
                return resolved;
            }
            if (fallbackHash != 0L && chatId > 0L) {
                TLRPC.TL_inputPeerChannel peer = new TLRPC.TL_inputPeerChannel();
                peer.channel_id = chatId;
                peer.access_hash = fallbackHash;
                return peer;
            }
            if (resolved != null && !(resolved instanceof TLRPC.TL_inputPeerEmpty)) {
                return resolved;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Concurrency-capped (MAX_CONCURRENT_REQUESTS = 3) windowed RPC scheduler with
     * progressive UI streaming, flood-wait guard, and an 18s stall-proof watchdog.
     */
    private void fetchHistoryBatch(List<ChannelInfo> channelSnap, List<ChannelInfo> targets,
                                   int fixedOffsetId, int limitPerChannel, boolean manual, boolean isPagination) {
        if (targets.isEmpty()) {
            finishBatch(channelSnap, Collections.emptyList(), manual, isPagination);
            return;
        }
        final int gen = batchGeneration.incrementAndGet();
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final List<FeedPost> fetched = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger nextIndex = new AtomicInteger(0);
        final AtomicInteger completedCount = new AtomicInteger(0);
        final AtomicInteger inFlight = new AtomicInteger(0);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean floodAborted = new AtomicBoolean(false);
        final int totalTargets = targets.size();
        final int rpcFlags = ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagDoNotWaitFloodWait;

        final Set<Integer> batchReqIds = Collections.synchronizedSet(new HashSet<>());
        clearBatchWatchdog();
        activeBatchWatchdog = () -> {
            if (destroyed || batchGeneration.get() != gen) {
                return;
            }
            if (finalized.compareAndSet(false, true)) {
                cancelRequests(batchReqIds);
                pendingRefreshOnConnect = fetched.isEmpty();
                finishBatch(channelSnap, fetched, manual, isPagination);
            }
        };
        uiHandler.postDelayed(activeBatchWatchdog, BATCH_WATCHDOG_MS);

        final Runnable[] pumpRef = new Runnable[1];
        pumpRef[0] = () -> {
            if (destroyed || batchGeneration.get() != gen || finalized.get()) {
                return;
            }
            while (!floodAborted.get() && inFlight.get() < MAX_CONCURRENT_REQUESTS) {
                int idx = nextIndex.getAndIncrement();
                if (idx >= totalTargets) {
                    break;
                }
                final ChannelInfo ch = targets.get(idx);
                TLRPC.InputPeer peer = resolveChannelInputPeer(mc, ch.dialogId, ch.chatId, ch.accessHash);
                if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
                    completedCount.incrementAndGet();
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

                inFlight.incrementAndGet();
                final int[] reqIdHolder = new int[1];
                int reqId = cm.sendRequest(req, (response, error) -> {
                    int doneId = reqIdHolder[0];
                    if (doneId != 0) {
                        activeReqIds.remove(doneId);
                        batchReqIds.remove(doneId);
                    }
                    if (!destroyed && batchGeneration.get() == gen) {
                        if (error == null && response instanceof TLRPC.messages_Messages) {
                            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                            if (res.chats != null && !res.chats.isEmpty()) {
                                for (int c = 0; c < res.chats.size(); c++) {
                                    cacheChat(res.chats.get(c));
                                }
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (!destroyed) {
                                        try {
                                            mc.putChats(res.chats, false);
                                            MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                                        } catch (Throwable ignored) {}
                                    }
                                });
                            }
                            if (res.users != null && !res.users.isEmpty()) {
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (!destroyed) {
                                        try {
                                            mc.putUsers(res.users, false);
                                        } catch (Throwable ignored) {}
                                    }
                                });
                            }
                            if (res.messages != null && !res.messages.isEmpty()) {
                                int minReturnedId = Integer.MAX_VALUE;
                                for (int m = 0; m < res.messages.size(); m++) {
                                    TLRPC.Message msg = res.messages.get(m);
                                    if (msg != null && msg.id > 0 && msg.id < minReturnedId) {
                                        minReturnedId = msg.id;
                                    }
                                    ensureChannelPeerId(msg, ch.chatId);
                                    FeedPost fp = toFeedPost(currentAccount, ch, msg, null);
                                    if (fp != null) {
                                        fetched.add(fp);
                                    }
                                }
                                if (isPagination && (minReturnedId <= 1 || res.messages.size() < limitPerChannel)) {
                                    AndroidUtilities.runOnUIThread(() -> exhaustedDialogs.add(ch.dialogId));
                                }
                            } else if (isPagination) {
                                AndroidUtilities.runOnUIThread(() -> exhaustedDialogs.add(ch.dialogId));
                            }
                        } else if (error != null && !TextUtils.isEmpty(error.text)) {
                            int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                            if (floodSec > 0) {
                                floodWaitUntilMs = SystemClock.elapsedRealtime() + floodSec * 1000L;
                                floodAborted.set(true);
                            }
                        }
                    }

                    int done = completedCount.incrementAndGet();
                    int remainingInFlight = inFlight.decrementAndGet();

                    /* Progressive UI streaming when feed was empty or every 3 channels */
                    if (!isPagination && !destroyed && batchGeneration.get() == gen
                            && !fetched.isEmpty() && (!hasAnyPosts || (done % 3 == 0))) {
                        flushPartialPostsToUi(fetched);
                    }

                    if (destroyed || batchGeneration.get() != gen) {
                        return;
                    }
                    if (!floodAborted.get() && nextIndex.get() < totalTargets) {
                        pumpRef[0].run();
                    } else if (remainingInFlight == 0 && (floodAborted.get() || nextIndex.get() >= totalTargets)) {
                        if (finalized.compareAndSet(false, true)) {
                            AndroidUtilities.runOnUIThread(this::clearBatchWatchdog);
                            finishBatch(channelSnap, fetched, manual, isPagination);
                        }
                    }
                }, rpcFlags);
                reqIdHolder[0] = reqId;
                if (reqId != 0) {
                    activeReqIds.add(reqId);
                    batchReqIds.add(reqId);
                }
            }

            if (inFlight.get() == 0 && (floodAborted.get() || nextIndex.get() >= totalTargets)) {
                if (finalized.compareAndSet(false, true)) {
                    AndroidUtilities.runOnUIThread(this::clearBatchWatchdog);
                    finishBatch(channelSnap, fetched, manual, isPagination);
                }
            }
        };

        pumpRef[0].run();
    }

    private void flushPartialPostsToUi(List<FeedPost> fetched) {
        final List<FeedPost> snapshot;
        synchronized (fetched) {
            snapshot = new ArrayList<>(fetched);
        }
        if (snapshot.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            final List<FeedPost> existingCopy = new ArrayList<>(allPosts);
            safeExecute(() -> {
                List<FeedPost> merged = mergeAndSortPosts(existingCopy, snapshot);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    allPosts.clear();
                    allPosts.addAll(merged);
                    rebuildOldestCursors();
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                });
            });
        });
    }

    private void finishBatch(List<ChannelInfo> channelSnap, List<FeedPost> fetched,
                             boolean manual, boolean isPagination) {
        if (isPagination) {
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) {
                    return;
                }
                clearBatchWatchdog();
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
                        } else if (adapter != null) {
                            adapter.notifyDataSetChanged();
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
            clearBatchWatchdog();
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
                    syncSubscribedDialogIds();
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

    /* =========================================================================
       Message Parsing, Rich Formatting, Media Extraction & Live Translation
       ========================================================================= */

    private static FeedPost toFeedPost(int account, ChannelInfo ch, TLRPC.Message msg, @Nullable MessageObject existingMo) {
        return toFeedPost(account, ch, msg, existingMo, false);
    }

    private static FeedPost toFeedPost(int account, ChannelInfo ch, TLRPC.Message msg, @Nullable MessageObject existingMo, boolean isRecommended) {
        if (ch == null || msg == null || msg instanceof TLRPC.TL_messageService) {
            return null;
        }
        String rawText = msg.message != null ? msg.message.trim() : "";
        MessageObject parentMo = existingMo;
        if (parentMo == null && msg.media != null && !(msg.media instanceof TLRPC.TL_messageMediaEmpty)) {
            try {
                ensureChannelPeerId(msg, ch.chatId);
                msg.dialog_id = ch.dialogId;
                parentMo = new MessageObject(account, msg, false, false);
            } catch (Throwable ignored) {}
        }
        List<MediaItem> mediaList = extractMediaItems(msg, parentMo);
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
                commentsCount,
                isRecommended);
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

    private static List<MediaItem> extractMediaItems(TLRPC.Message msg, @Nullable Object parentObject) {
        if (msg == null || msg.media == null || msg.media instanceof TLRPC.TL_messageMediaEmpty) {
            return Collections.emptyList();
        }
        TLRPC.MessageMedia media = msg.media;
        Object owner = parentObject != null ? parentObject : msg;
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null && media.photo.sizes != null) {
            TLRPC.PhotoSize full = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.dp(360));
            TLRPC.PhotoSize stripped = findStrippedSize(media.photo.sizes);
            if (full != null || stripped != null) {
                return Collections.singletonList(new MediaItem(
                        false, false, 0, media.photo, full, stripped, null, null, msg, owner));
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
                        isVideo || isRound, isRound, dur, null, null, stripped, doc, thumb, msg, owner));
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
                        false, false, 0, photo, full, stripped, null, null, msg, media.webpage));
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

    /* =========================================================================
       Inline Translation Banner & Live TL_messages_translateText + Local Fallback
       ========================================================================= */

    private void onEnableAutoTranslateFromBanner() {
        autoTranslateEnabled = true;
        translateBannerDismissed = false;
        Context ctx = resolveSafeContext();
        ColgramNewsConfig.setAutoTranslateEnabled(ctx, true);
        ColgramNewsConfig.setTranslateBannerDismissed(ctx, false);
        bannerRowIndex = -1;
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        translateVisibleForeignPostsIfNeeded();
    }

    private void onDismissTranslateBanner() {
        translateBannerDismissed = true;
        ColgramNewsConfig.setTranslateBannerDismissed(resolveSafeContext(), true);
        bannerRowIndex = -1;
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void translateVisibleForeignPostsIfNeeded() {
        if (destroyed || !autoTranslateEnabled || visiblePosts.isEmpty()) {
            return;
        }
        boolean targetRu = isRuLocale();
        int start = layoutManager != null ? Math.max(0, layoutManager.findFirstVisibleItemPosition() - 2) : 0;
        int end = layoutManager != null
                ? Math.min(visiblePosts.size(), layoutManager.findLastVisibleItemPosition() + 6)
                : Math.min(visiblePosts.size(), AUTO_TRANSLATE_BATCH_LIMIT);
        int dispatched = 0;
        for (int i = Math.min(start, visiblePosts.size()); i < end && dispatched < AUTO_TRANSLATE_BATCH_LIMIT; i++) {
            FeedPost p = visiblePosts.get(i);
            if (!translatedByStableId.containsKey(p.stableId)
                    && !translatingStableIds.contains(p.stableId)
                    && ColgramNewsConfig.isForeignLanguageText(p.plainText, targetRu)) {
                translateSinglePost(p, null);
                dispatched++;
            }
        }
    }

    private void translateSinglePost(FeedPost post, @Nullable Runnable onTranslatedUi) {
        if (post == null || destroyed || TextUtils.isEmpty(post.plainText)) {
            return;
        }
        if (translatedByStableId.containsKey(post.stableId)) {
            if (onTranslatedUi != null) {
                AndroidUtilities.runOnUIThread(onTranslatedUi);
            }
            return;
        }
        if (!translatingStableIds.add(post.stableId)) {
            return;
        }
        final String targetLang = isRuLocale() ? "ru" : "en";
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);

        TLRPC.TL_messages_translateText req = new TLRPC.TL_messages_translateText();
        TLRPC.InputPeer peer = resolveChannelInputPeer(mc, post.dialogId, post.chatId, 0L);
        if (peer != null && !(peer instanceof TLRPC.TL_inputPeerEmpty) && post.msgId > 0) {
            req.flags = 1;
            req.peer = peer;
            req.id.add(post.msgId);
        } else {
            req.flags = 2;
            TLRPC.TL_textWithEntities twe = new TLRPC.TL_textWithEntities();
            twe.text = post.plainText;
            req.text.add(twe);
        }
        req.to_lang = targetLang;

        final int[] reqIdHolder = new int[1];
        int reqId = cm.sendRequest(req, (response, error) -> {
            activeReqIds.remove(reqIdHolder[0]);
            if (destroyed) {
                translatingStableIds.remove(post.stableId);
                return;
            }
            if (error == null && response instanceof TLRPC.TL_messages_translateResult) {
                TLRPC.TL_messages_translateResult res = (TLRPC.TL_messages_translateResult) response;
                if (res.result != null && !res.result.isEmpty()
                        && res.result.get(0) != null && !TextUtils.isEmpty(res.result.get(0).text)) {
                    TLRPC.TL_textWithEntities out = res.result.get(0);
                    CharSequence formatted = buildFormattedText(out.text, out.entities);
                    deliverTranslatedPost(post, formatted, onTranslatedUi);
                    return;
                }
            }
            /* Graceful fallback via ColgramLocalTranslator (works without paid Telegram Premium) */
            ColgramLocalTranslator.translateAsync(resolveSafeContext(), post.plainText, "auto", targetLang,
                    (ok, translatedText, rateLimited) -> {
                        if (destroyed) {
                            translatingStableIds.remove(post.stableId);
                            return;
                        }
                        if (ok && !TextUtils.isEmpty(translatedText)) {
                            deliverTranslatedPost(post, translatedText, onTranslatedUi);
                        } else {
                            translatingStableIds.remove(post.stableId);
                            if (onTranslatedUi != null) {
                                AndroidUtilities.runOnUIThread(onTranslatedUi);
                            }
                        }
                    });
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        reqIdHolder[0] = reqId;
        activeReqIds.add(reqId);
    }

    private void deliverTranslatedPost(FeedPost post, CharSequence translated, @Nullable Runnable onTranslatedUi) {
        translatingStableIds.remove(post.stableId);
        if (destroyed || TextUtils.isEmpty(translated)) {
            return;
        }
        translatedByStableId.put(post.stableId, translated);
        AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            if (adapter != null) {
                int adapterPos = adapter.findAdapterPositionForPost(post.stableId);
                if (adapterPos >= 0) {
                    adapter.notifyItemChanged(adapterPos);
                }
            }
            if (onTranslatedUi != null) {
                onTranslatedUi.run();
            }
        });
    }

    /* =========================================================================
       Filtering, Subtitles & Channel Strip
       ========================================================================= */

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
            boolean show = !channels.isEmpty() && (showChannelStripPref || selectedChannelDialogId != 0L);
            channelStripWrapper.setVisibility(show ? View.VISIBLE : View.GONE);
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

    private boolean matchesSearchQuery(FeedPost p, String lowerQ) {
        if (p == null) {
            return false;
        }
        if (TextUtils.isEmpty(lowerQ)) {
            return true;
        }
        CharSequence tr = translatedByStableId.get(p.stableId);
        return p.channelTitle.toLowerCase(Locale.ROOT).contains(lowerQ)
                || p.channelUsername.toLowerCase(Locale.ROOT).contains(lowerQ)
                || p.plainText.toLowerCase(Locale.ROOT).contains(lowerQ)
                || (tr != null && tr.toString().toLowerCase(Locale.ROOT).contains(lowerQ))
                || (p.attachment != null && p.attachment.title.toLowerCase(Locale.ROOT).contains(lowerQ));
    }

    private void applyChannelFilterAndNotify() {
        visiblePosts.clear();
        String q = searchQuery != null ? searchQuery.toLowerCase(Locale.ROOT) : "";
        boolean targetRu = isRuLocale();
        boolean hasForeign = false;

        if (!q.isEmpty()) {
            /* Combine instant local hits + remote Telegram search results cleanly without duplicates */
            List<FeedPost> localHits = new ArrayList<>();
            for (int i = 0; i < allPosts.size(); i++) {
                FeedPost p = allPosts.get(i);
                if (hiddenChannelIds.contains(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                if (matchesSearchQuery(p, q)) {
                    localHits.add(p);
                }
            }
            for (int i = 0; i < recommendedPosts.size(); i++) {
                FeedPost p = recommendedPosts.get(i);
                if (hiddenChannelIds.contains(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                if (matchesSearchQuery(p, q)) {
                    localHits.add(p);
                }
            }
            List<FeedPost> remoteFiltered = new ArrayList<>();
            for (int i = 0; i < remoteSearchPosts.size(); i++) {
                FeedPost p = remoteSearchPosts.get(i);
                if (hiddenChannelIds.contains(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                remoteFiltered.add(p);
            }
            visiblePosts.addAll(mergeAndSortPosts(localHits, remoteFiltered));
        } else if (showBookmarksOnly) {
            for (int i = 0; i < allPosts.size(); i++) {
                FeedPost p = allPosts.get(i);
                if (hiddenChannelIds.contains(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                String bKey = ColgramNewsConfig.makePostBookmarkKey(p.dialogId, p.msgId);
                if (bookmarkedKeys.contains(bKey)) {
                    visiblePosts.add(p);
                }
            }
            for (int i = 0; i < recommendedPosts.size(); i++) {
                FeedPost p = recommendedPosts.get(i);
                if (hiddenChannelIds.contains(p.dialogId)) {
                    continue;
                }
                String bKey = ColgramNewsConfig.makePostBookmarkKey(p.dialogId, p.msgId);
                if (bookmarkedKeys.contains(bKey)) {
                    visiblePosts.add(p);
                }
            }
        } else if (activeTab == ColgramNewsConfig.TAB_ADDED) {
            for (int i = 0; i < allPosts.size(); i++) {
                FeedPost p = allPosts.get(i);
                if (!ColgramNewsConfig.shouldIncludeInAddedTab(
                        p.dialogId, isSubscribedChannelDialog(p.dialogId),
                        hiddenChannelIds.contains(p.dialogId), addedFilterCustom, addedChannelIds)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                visiblePosts.add(p);
            }
        } else {
            /* "Для Вас" Tab: smartly interleave user's subscribed feed with real Telegram recommendations */
            List<FeedPost> subFiltered = new ArrayList<>();
            for (int i = 0; i < allPosts.size(); i++) {
                FeedPost p = allPosts.get(i);
                if (hiddenChannelIds.contains(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                subFiltered.add(p);
            }
            List<FeedPost> recFiltered = new ArrayList<>();
            if (selectedChannelDialogId == 0L) {
                for (int i = 0; i < recommendedPosts.size(); i++) {
                    FeedPost p = recommendedPosts.get(i);
                    if (hiddenChannelIds.contains(p.dialogId) || isSubscribedChannelDialog(p.dialogId)) {
                        continue;
                    }
                    recFiltered.add(p);
                }
            }
            visiblePosts.addAll(ColgramNewsConfig.interleaveForYouFeed(subFiltered, recFiltered, MAX_FEED_POSTS));
        }

        int scanLimit = Math.min(30, visiblePosts.size());
        for (int i = 0; i < scanLimit; i++) {
            if (ColgramNewsConfig.isForeignLanguageText(visiblePosts.get(i).plainText, targetRu)) {
                hasForeign = true;
                break;
            }
        }

        if (ColgramNewsConfig.shouldShowTranslateBanner(hasForeign, autoTranslateEnabled, translateBannerDismissed)
                && TextUtils.isEmpty(q)) {
            bannerRowIndex = ColgramNewsConfig.computeBannerInsertIndex(visiblePosts.size());
        } else {
            bannerRowIndex = -1;
        }

        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        if (autoTranslateEnabled) {
            translateVisibleForeignPostsIfNeeded();
        }
        blur3_InvalidateBlur();
    }

    /* =========================================================================
       Sliders Customization Sheet, Channel Picker, Post Viewer & Quick Actions
       ========================================================================= */

    private void showCustomizationSheet(boolean focusChannelPicker) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || isFinishing()) {
            return;
        }
        final boolean ru = isRuLocale();
        final NewsColors nc = resolveNewsColors();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);

        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);

        /* Section 1: Feed Controls */
        if (!focusChannelPicker) {
            content.addView(ColgramUiKit.createKolitiTipBanner(
                    act,
                    resourceProvider,
                    ru ? "Подсказка Колити · Новости" : "Koliti Tip · News",
                    ru ? "Переключайте «Для Вас» и «Добавлены», автоперевод иностранных постов и компактный дайджест в 1 тап."
                            : "Switch For You & Added, toggle auto-translate and compact digest in 1 tap.",
                    ru ? "Показать" : "Guide",
                    nc.accentBlue,
                    () -> {
                        if (activeBottomSheet != null) {
                            activeBottomSheet.dismiss();
                        }
                        openNewsGuide();
                    }
            ), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            content.addView(buildSheetToggleRow(act, nc,
                    ru ? "Компактный дайджест" : "Compact digest mode",
                    ru ? "Плотное отображение как в Telegram Premium" : "Dense list layout like Telegram Premium",
                    compactMode, () -> {
                        toggleCompactMode();
                    }), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            content.addView(buildSheetToggleRow(act, nc,
                    ru ? "Переводить публикации" : "Auto-translate foreign posts",
                    ru ? "Перевод иностранных постов на Русский" : "Translate foreign posts automatically",
                    autoTranslateEnabled, () -> {
                        autoTranslateEnabled = !autoTranslateEnabled;
                        ColgramNewsConfig.setAutoTranslateEnabled(resolveSafeContext(), autoTranslateEnabled);
                        if (autoTranslateEnabled) {
                            translateBannerDismissed = false;
                            ColgramNewsConfig.setTranslateBannerDismissed(resolveSafeContext(), false);
                        }
                        applyChannelFilterAndNotify();
                    }), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            content.addView(buildSheetToggleRow(act, nc,
                    ru ? "Полоса каналов под поиском" : "Channel filter strip",
                    ru ? "Быстрые чипы каналов над списком" : "Horizontal channel chips bar",
                    showChannelStripPref, () -> {
                        showChannelStripPref = !showChannelStripPref;
                        ColgramNewsConfig.setChannelStripVisible(resolveSafeContext(), showChannelStripPref);
                        rebuildChannelChips();
                    }), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            /* Quick action chips row: Bookmarks, Hidden channels, Guide ? */
            LinearLayout quickActions = new LinearLayout(act);
            quickActions.setOrientation(LinearLayout.HORIZONTAL);
            quickActions.setGravity(Gravity.CENTER_VERTICAL);

            TextView bookmarksPill = makeSheetPill(act, nc,
                    (showBookmarksOnly ? "✓ " : "") + (ru ? ("Закладки (" + bookmarkedKeys.size() + ")")
                            : ("Saved (" + bookmarkedKeys.size() + ")")),
                    showBookmarksOnly);
            bookmarksPill.setOnClickListener(v -> {
                showBookmarksOnly = !showBookmarksOnly;
                applyChannelFilterAndNotify();
                if (activeBottomSheet != null) {
                    activeBottomSheet.dismiss();
                }
            });
            quickActions.addView(bookmarksPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

            TextView guidePill = makeSheetPill(act, nc, ru ? "? Как устроены Новости" : "? News Guide", false);
            guidePill.setOnClickListener(v -> {
                if (activeBottomSheet != null) {
                    activeBottomSheet.dismiss();
                }
                openNewsGuide();
            });
            quickActions.addView(guidePill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
            content.addView(quickActions, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 10));

            final TextView restoreHiddenBtn = makeSheetPill(act, nc, "", false);
            final Runnable syncRestoreHiddenBtn = () -> {
                if (hiddenChannelIds.isEmpty()) {
                    restoreHiddenBtn.setVisibility(View.GONE);
                } else {
                    restoreHiddenBtn.setText(ru
                            ? ("Показать скрытые каналы (" + hiddenChannelIds.size() + ")")
                            : ("Restore hidden channels (" + hiddenChannelIds.size() + ")"));
                    restoreHiddenBtn.setVisibility(View.VISIBLE);
                }
            };
            syncRestoreHiddenBtn.run();
            final Runnable[] populateRowsRefOuter = new Runnable[1];
            restoreHiddenBtn.setOnClickListener(v -> {
                hiddenChannelIds.clear();
                ColgramNewsConfig.clearHiddenChannels(resolveSafeContext());
                applyChannelFilterAndNotify();
                updateSubtitle();
                syncRestoreHiddenBtn.run();
                if (populateRowsRefOuter[0] != null) {
                    populateRowsRefOuter[0].run();
                }
                ColgramUiKit.showNotice(this, R.drawable.msg_unmute,
                        ru ? "Скрытые каналы возвращены в ленту" : "Hidden channels restored", false);
            });
            content.addView(restoreHiddenBtn, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
            content.setTag(0x636f6c51, syncRestoreHiddenBtn);
            content.setTag(0x636f6c52, populateRowsRefOuter);
        }

        /* Section 2: Channel Picker for "Добавлены" + Hide/Mute noisy channels */
        TextView secTitle = new TextView(act);
        final Runnable updateSecTitle = () -> {
            if (!addedFilterCustom && addedChannelIds.isEmpty()) {
                secTitle.setText(ru
                        ? ("Каналы для вкладки «Добавлены» (все: " + channels.size() + ")")
                        : ("Channels in \"Added\" (all: " + channels.size() + ")"));
            } else {
                secTitle.setText(ru
                        ? ("Каналы для вкладки «Добавлены» (" + addedChannelIds.size() + "/" + channels.size() + ")")
                        : ("Channels in \"Added\" (" + addedChannelIds.size() + "/" + channels.size() + ")"));
            }
        };
        updateSecTitle.run();
        secTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        secTitle.setTypeface(AndroidUtilities.bold());
        secTitle.setTextColor(nc.segmentActiveText);
        content.addView(secTitle, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 4, 2, 8));

        LinearLayout bulkRow = new LinearLayout(act);
        bulkRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView selectAllBtn = makeSheetPill(act, nc, ru ? "Добавить все" : "Select all", false);
        TextView clearAllBtn = makeSheetPill(act, nc, ru ? "Очистить" : "Clear", false);
        bulkRow.addView(selectAllBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        bulkRow.addView(clearAllBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
        content.addView(bulkRow, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final LinearLayout channelsListBox = new LinearLayout(act);
        channelsListBox.setOrientation(LinearLayout.VERTICAL);
        content.addView(channelsListBox, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final Runnable[] populateChannelRowsRef = new Runnable[1];
        final Runnable populateChannelRows = () -> {
            channelsListBox.removeAllViews();
            updateSecTitle.run();
            Object syncHiddenObj = content.getTag(0x636f6c51);
            if (syncHiddenObj instanceof Runnable) {
                ((Runnable) syncHiddenObj).run();
            }
            if (channels.isEmpty()) {
                TextView noneTv = new TextView(act);
                noneTv.setText(ru ? "Подписанных каналов пока нет" : "No subscribed channels yet");
                noneTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                noneTv.setTextColor(nc.metaText);
                noneTv.setPadding(dp(4), dp(8), dp(4), dp(8));
                channelsListBox.addView(noneTv);
                return;
            }
            MessagesController mc = MessagesController.getInstance(currentAccount);
            for (int i = 0; i < channels.size(); i++) {
                final ChannelInfo ch = channels.get(i);
                final boolean isAdded = addedChannelIds.contains(ch.dialogId);
                final boolean isHidden = hiddenChannelIds.contains(ch.dialogId);

                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                GradientDrawable rowBg = ColgramUiKit.makeRoundedBg(
                        isAdded ? nc.segmentActiveBg : nc.cardSurface, 12f,
                        isAdded ? nc.accentBlue : nc.glassStroke, 0.7f);
                row.setBackground(rowBg);

                BackupImageView av = new BackupImageView(act);
                av.setRoundRadius(dp(15));
                AvatarDrawable ad = new AvatarDrawable();
                TLRPC.Chat chat = mc.getChat(ch.chatId);
                bindChannelAvatar(av, ad, chat, ch.chatId, ch.title);
                row.addView(av, LayoutHelper.createLinear(30, 30, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

                LinearLayout col = new LinearLayout(act);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView nameTv = new TextView(act);
                nameTv.setText(ch.title);
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
                nameTv.setTypeface(AndroidUtilities.bold());
                nameTv.setMaxLines(1);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                nameTv.setTextColor(isHidden ? nc.metaText : nc.titleText);
                col.addView(nameTv);

                if (isHidden || !TextUtils.isEmpty(ch.username)) {
                    TextView subTv = new TextView(act);
                    subTv.setText(isHidden ? (ru ? "Скрыт из ленты" : "Hidden") : ("@" + ch.username));
                    subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                    subTv.setMaxLines(1);
                    subTv.setEllipsize(TextUtils.TruncateAt.END);
                    subTv.setTextColor(isHidden ? pal.semanticCrimson : nc.metaText);
                    col.addView(subTv);
                }
                row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

                /* Mute / Hide toggle button */
                ImageView hideBtn = new ImageView(act);
                hideBtn.setImageResource(isHidden ? R.drawable.msg_unmute : R.drawable.msg_mute);
                hideBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                hideBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
                hideBtn.setColorFilter(new PorterDuffColorFilter(
                        isHidden ? pal.semanticCrimson : nc.metaText, PorterDuff.Mode.SRC_IN));
                hideBtn.setOnClickListener(v -> {
                    boolean nextHide = !hiddenChannelIds.contains(ch.dialogId);
                    if (nextHide) {
                        hiddenChannelIds.add(ch.dialogId);
                    } else {
                        hiddenChannelIds.remove(ch.dialogId);
                    }
                    ColgramNewsConfig.setChannelHidden(resolveSafeContext(), ch.dialogId, nextHide);
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                    if (populateChannelRowsRef[0] != null) {
                        populateChannelRowsRef[0].run();
                    }
                });
                row.addView(hideBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));

                /* Curated check indicator */
                TextView checkPill = new TextView(act);
                checkPill.setText(isAdded ? "✓" : "+");
                checkPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                checkPill.setTypeface(AndroidUtilities.bold());
                checkPill.setGravity(Gravity.CENTER);
                checkPill.setTextColor(isAdded ? nc.onAccentBlue : nc.segmentActiveText);
                checkPill.setBackground(ColgramUiKit.makeRoundedBg(
                        isAdded ? nc.accentBlue : nc.notNowBg, 999f, 0, 0f));
                row.addView(checkPill, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL));

                row.setOnClickListener(v -> {
                    boolean nextAdded = !addedChannelIds.contains(ch.dialogId);
                    if (nextAdded) {
                        addedChannelIds.add(ch.dialogId);
                        hiddenChannelIds.remove(ch.dialogId);
                        ColgramNewsConfig.setChannelHidden(resolveSafeContext(), ch.dialogId, false);
                    } else {
                        addedChannelIds.remove(ch.dialogId);
                    }
                    addedFilterCustom = !addedChannelIds.isEmpty();
                    ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), addedFilterCustom);
                    ColgramNewsConfig.setChannelAdded(resolveSafeContext(), ch.dialogId, nextAdded);
                    applyChannelFilterAndNotify();
                    if (populateChannelRowsRef[0] != null) {
                        populateChannelRowsRef[0].run();
                    }
                });

                channelsListBox.addView(row, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));
            }
        };
        populateChannelRowsRef[0] = populateChannelRows;
        Object outerRefObj = content.getTag(0x636f6c52);
        if (outerRefObj instanceof Runnable[]) {
            ((Runnable[]) outerRefObj)[0] = populateChannelRows;
        }

        selectAllBtn.setOnClickListener(v -> {
            addedFilterCustom = false;
            addedChannelIds.clear();
            ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), false);
            ColgramNewsConfig.setAddedChannels(resolveSafeContext(), addedChannelIds);
            applyChannelFilterAndNotify();
            populateChannelRows.run();
        });
        clearAllBtn.setOnClickListener(v -> {
            addedChannelIds.clear();
            addedFilterCustom = true;
            ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), true);
            ColgramNewsConfig.setAddedChannels(resolveSafeContext(), addedChannelIds);
            applyChannelFilterAndNotify();
            populateChannelRows.run();
        });
        populateChannelRows.run();

        if (activeBottomSheet != null) {
            try {
                activeBottomSheet.dismiss();
            } catch (Throwable ignored) {}
        }
        activeBottomSheet = ColgramUiKit.showCustomViewSheet(
                act, resourceProvider, R.drawable.msg_customize,
                ru ? "Настройка «Новостей»" : "Customize News",
                ru ? "Выберите каналы, формат ленты и перевод" : "Choose channels, layout, and translation",
                content,
                ru ? "Готово" : "Done", sheet -> true,
                ru ? "Обновить ленту" : "Refresh feed", sheet -> {
                    refreshFromNetwork(true);
                    return true;
                },
                null, false, false);
    }

    private View buildSheetToggleRow(Activity act, NewsColors nc, String title, String subtitle,
                                     boolean initialChecked, Runnable onToggle) {
        final boolean[] state = new boolean[]{initialChecked};
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(ColgramUiKit.makeRoundedBg(nc.cardSurface, 12f, nc.glassStroke, 0.7f));

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(act);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        t.setTypeface(AndroidUtilities.bold());
        t.setTextColor(nc.titleText);
        col.addView(t);

        TextView s = new TextView(act);
        s.setText(subtitle);
        s.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        s.setTextColor(nc.metaText);
        col.addView(s, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        row.addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 10, 0));

        TextView pill = new TextView(act);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        pill.setTypeface(AndroidUtilities.bold());
        pill.setPadding(dp(10), dp(5), dp(10), dp(5));
        Runnable stylePill = () -> {
            boolean on = state[0];
            pill.setText(on ? (isRuLocale() ? "Вкл" : "On") : (isRuLocale() ? "Выкл" : "Off"));
            pill.setTextColor(on ? nc.onAccentBlue : nc.metaText);
            pill.setBackground(ColgramUiKit.makeRoundedBg(on ? nc.accentBlue : nc.notNowBg, 999f, 0, 0f));
        };
        stylePill.run();
        row.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        row.setOnClickListener(v -> {
            state[0] = !state[0];
            stylePill.run();
            onToggle.run();
        });
        return row;
    }

    private TextView makeSheetPill(Activity act, NewsColors nc, String text, boolean active) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(2);
        tv.setMinHeight(dp(36));
        tv.setPadding(dp(12), dp(7), dp(12), dp(7));
        tv.setTextColor(active ? nc.onAccentBlue : nc.notNowText);
        tv.setBackground(ColgramUiKit.makeRoundedBg(active ? nc.accentBlue : nc.notNowBg, 999f, 0, 0f));
        return tv;
    }

    private void openNewsGuide() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || isFinishing()) {
            return;
        }
        try {
            ColgramGuideSheet.GuideSpec spec = ColgramGuideSheet.findGuide("news");
            if (spec != null && ColgramGuideSheet.GUIDE_NEWS.equals(spec.id)) {
                ColgramGuideSheet.showGuide(this, ColgramGuideSheet.GUIDE_NEWS);
                return;
            }
        } catch (Throwable ignored) {}
        boolean ru = isRuLocale();
        ColgramUiKit.showInfoSheet(
                act, resourceProvider, R.drawable.msg_help,
                ru ? "Новости Telegram Premium" : "Telegram Premium News",
                ru ? "• «Для Вас» собирает свежие публикации всех подписанных каналов.\n"
                        + "• «Добавлены» показывает только каналы, выбранные через кнопку фильтров слева.\n"
                        + "• Кнопка со стрелками справа мгновенно переключает компактный дайджест и полный вид.\n"
                        + "• Нажмите на пост для быстрого чтения, перевода, закладки или перехода прямо к сообщению в канале."
                        : "• \"For You\" aggregates recent posts across your subscribed channels.\n"
                        + "• \"Added\" displays only channels curated via the top-left sliders button.\n"
                        + "• Top-right expand icon toggles between Compact Digest and Full Expanded cards.\n"
                        + "• Tap any post to read, translate, bookmark, or jump directly to the channel message.",
                ru ? "Понятно" : "Got it", null,
                null, null,
                false);
    }

    private void showPostViewerSheet(FeedPost post) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || post == null || destroyed || isFinishing()) {
            return;
        }
        final boolean ru = isRuLocale();
        final NewsColors nc = resolveNewsColors();
        final TLRPC.Chat chat = resolveChatForOpen(post);

        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);

        /* Channel header row (tap jumps directly to channel message) */
        LinearLayout chHeader = new LinearLayout(act);
        chHeader.setOrientation(LinearLayout.HORIZONTAL);
        chHeader.setGravity(Gravity.CENTER_VERTICAL);
        chHeader.setPadding(dp(2), dp(2), dp(2), dp(10));
        chHeader.setOnClickListener(v -> {
            if (activeBottomSheet != null) {
                activeBottomSheet.dismiss();
            }
            openChannelPost(post);
        });

        BackupImageView av = new BackupImageView(act);
        av.setRoundRadius(dp(18));
        AvatarDrawable ad = new AvatarDrawable();
        bindChannelAvatar(av, ad, chat, post.chatId, post.channelTitle);
        chHeader.addView(av, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView chTitle = new TextView(act);
        chTitle.setText(post.channelTitle);
        chTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        chTitle.setTypeface(AndroidUtilities.bold());
        chTitle.setTextColor(nc.titleText);
        chTitle.setMaxLines(1);
        chTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(chTitle);

        String relDate = ColgramNewsConfig.formatCompactRelativeDate(post.dateSec, System.currentTimeMillis() / 1000L, ru);
        String metaLine = !TextUtils.isEmpty(post.channelUsername)
                ? ("@" + post.channelUsername + " · " + relDate) : relDate;
        if (post.views > 0) {
            metaLine = metaLine.isEmpty() ? formatViews(post.views) : (metaLine + " · 👁 " + formatViews(post.views));
        }
        TextView chMeta = new TextView(act);
        chMeta.setText(metaLine);
        chMeta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        chMeta.setTextColor(nc.metaText);
        titleCol.addView(chMeta);
        chHeader.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        if (post.isRecommended && !isSubscribedChannelDialog(post.dialogId)) {
            TextView joinSheetPill = new TextView(act);
            boolean joining = joiningChatIds.contains(post.chatId);
            joinSheetPill.setText(joining ? (ru ? "Подписка…" : "Joining…") : (ru ? "Подписаться" : "Join"));
            joinSheetPill.setEnabled(!joining);
            joinSheetPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            joinSheetPill.setTypeface(AndroidUtilities.bold());
            joinSheetPill.setTextColor(nc.onAccentBlue);
            joinSheetPill.setPadding(dp(12), dp(6), dp(12), dp(6));
            joinSheetPill.setBackground(ColgramUiKit.makeRoundedBg(nc.accentBlue, 999f, 0, 0f));
            joinSheetPill.setOnClickListener(v -> {
                if (joiningChatIds.contains(post.chatId) || isSubscribedChannelDialog(post.dialogId)) {
                    return;
                }
                joinSheetPill.setEnabled(false);
                joinSheetPill.setText(ru ? "Подписка…" : "Joining…");
                subscribeToRecommendedChannel(post, () -> {
                    joinSheetPill.setText(ru ? "Вы подписаны ✓" : "Joined ✓");
                    joinSheetPill.setEnabled(false);
                }, () -> {
                    joinSheetPill.setText(ru ? "Подписаться" : "Join");
                    joinSheetPill.setEnabled(true);
                });
            });
            chHeader.addView(joinSheetPill, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));
        }
        content.addView(chHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        /* Media preview inside post viewer */
        if (!post.mediaItems.isEmpty()) {
            FrameLayout mediaWrap = new FrameLayout(act);
            BackupImageView mediaIv = new BackupImageView(act);
            mediaIv.setRoundRadius(dp(12));
            GradientDrawable mediaPh = ColgramUiKit.makeRoundedBg(nc.thumbPlaceholder, 12f, 0, 0f);
            MediaItem first = post.mediaItems.get(0);
            bindMediaToImageView(mediaIv, first, "360_240", mediaPh);
            mediaWrap.addView(mediaIv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 210));
            if (first.isVideo) {
                TextView durBadge = new TextView(act);
                durBadge.setText("▶ " + (first.durationSec > 0 ? formatDuration(first.durationSec) : (ru ? "Видео" : "Video")));
                durBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                durBadge.setTypeface(AndroidUtilities.bold());
                durBadge.setTextColor(Color.WHITE);
                durBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
                durBadge.setBackground(ColgramUiKit.makeRoundedBg(0xAA000000, 999f, 0, 0f));
                mediaWrap.addView(durBadge, LayoutHelper.createFrame(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                        Gravity.LEFT | Gravity.BOTTOM, 10, 0, 0, 10));
            }
            if (post.mediaItems.size() > 1) {
                TextView cntBadge = new TextView(act);
                cntBadge.setText("1 / " + post.mediaItems.size());
                cntBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                cntBadge.setTypeface(AndroidUtilities.bold());
                cntBadge.setTextColor(Color.WHITE);
                cntBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
                cntBadge.setBackground(ColgramUiKit.makeRoundedBg(0xAA000000, 999f, 0, 0f));
                mediaWrap.addView(cntBadge, LayoutHelper.createFrame(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                        Gravity.RIGHT | Gravity.TOP, 0, 10, 10, 0));
            }
            mediaWrap.setOnClickListener(v -> {
                if (activeBottomSheet != null) {
                    activeBottomSheet.dismiss();
                }
                openChannelPost(post);
            });
            content.addView(mediaWrap, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        /* Full Post Body with 1-tap live translation toggle */
        final TextView bodyView = new TextView(act);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        bodyView.setLineSpacing(dp(3f), 1f);
        bodyView.setTextColor(nc.titleText);
        bodyView.setLinkTextColor(nc.accentBlue);
        bodyView.setTextIsSelectable(true);
        final boolean[] showingTranslated = new boolean[]{
                autoTranslateEnabled && translatedByStableId.containsKey(post.stableId)
        };
        Runnable bindViewerBody = () -> {
            CharSequence src = showingTranslated[0] && translatedByStableId.containsKey(post.stableId)
                    ? translatedByStableId.get(post.stableId)
                    : post.formattedText;
            if (TextUtils.isEmpty(src) && post.attachment != null) {
                src = post.attachment.title + (TextUtils.isEmpty(post.attachment.subtitle) ? "" : ("\n" + post.attachment.subtitle));
            }
            if (!TextUtils.isEmpty(src)) {
                bodyView.setVisibility(View.VISIBLE);
                bodyView.setText(Emoji.replaceEmoji(src, bodyView.getPaint().getFontMetricsInt(), false));
            } else {
                bodyView.setVisibility(View.GONE);
            }
        };
        bindViewerBody.run();
        content.addView(bodyView, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 0, 2, 12));

        /* Action Pills Grid (2 crisp rows: Translate / Save / Share / Copy + Added / Hide) */
        LinearLayout actRow1 = new LinearLayout(act);
        actRow1.setOrientation(LinearLayout.HORIZONTAL);
        final TextView translatePill = makeSheetPill(act, nc,
                showingTranslated[0] ? (ru ? "Оригинал" : "Original") : (ru ? "Перевести" : "Translate"),
                showingTranslated[0]);
        translatePill.setOnClickListener(v -> {
            if (showingTranslated[0]) {
                showingTranslated[0] = false;
                translatePill.setText(ru ? "Перевести" : "Translate");
                bindViewerBody.run();
            } else if (translatedByStableId.containsKey(post.stableId)) {
                showingTranslated[0] = true;
                translatePill.setText(ru ? "Оригинал" : "Original");
                bindViewerBody.run();
            } else {
                translatePill.setText(ru ? "Перевод…" : "Translating…");
                translateSinglePost(post, () -> {
                    if (translatedByStableId.containsKey(post.stableId)) {
                        showingTranslated[0] = true;
                        translatePill.setText(ru ? "Оригинал" : "Original");
                        bindViewerBody.run();
                    } else {
                        translatePill.setText(ru ? "Перевести" : "Translate");
                    }
                });
            }
        });

        final String bKey = ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId);
        final boolean[] isSaved = new boolean[]{bookmarkedKeys.contains(bKey)};
        final TextView savePill = makeSheetPill(act, nc,
                isSaved[0] ? (ru ? "В закладках ✓" : "Saved ✓") : (ru ? "Сохранить" : "Save"),
                isSaved[0]);
        savePill.setOnClickListener(v -> {
            toggleBookmark(post);
            isSaved[0] = bookmarkedKeys.contains(bKey);
            savePill.setText(isSaved[0] ? (ru ? "В закладках ✓" : "Saved ✓") : (ru ? "Сохранить" : "Save"));
            savePill.setTextColor(isSaved[0] ? nc.onAccentBlue : nc.notNowText);
            savePill.setBackground(ColgramUiKit.makeRoundedBg(isSaved[0] ? nc.accentBlue : nc.notNowBg, 999f, 0, 0f));
        });

        TextView copyPill = makeSheetPill(act, nc, ru ? "Копировать" : "Copy", false);
        copyPill.setOnClickListener(v -> copyPostText(post));

        if (!TextUtils.isEmpty(post.plainText)) {
            actRow1.addView(translatePill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        }
        actRow1.addView(savePill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        actRow1.addView(copyPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        content.addView(actRow1, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        LinearLayout actRow2 = new LinearLayout(act);
        actRow2.setOrientation(LinearLayout.HORIZONTAL);
        TextView sharePill = makeSheetPill(act, nc, ru ? "Поделиться" : "Share", false);
        sharePill.setOnClickListener(v -> shareOrCopyPostLink(post));

        final boolean inAdded = addedChannelIds.contains(post.dialogId);
        TextView addChPill = makeSheetPill(act, nc,
                inAdded ? (ru ? "В «Добавлены» ✓" : "In Added ✓") : (ru ? "+ Добавлены" : "+ Added"),
                inAdded);
        addChPill.setOnClickListener(v -> {
            toggleAddedChannel(post.dialogId, post.channelTitle);
            if (activeBottomSheet != null) {
                activeBottomSheet.dismiss();
            }
        });

        TextView hideChPill = makeSheetPill(act, nc, ru ? "Скрыть канал" : "Hide channel", false);
        hideChPill.setOnClickListener(v -> {
            hideChannelFromFeed(post.dialogId, post.channelTitle);
            if (activeBottomSheet != null) {
                activeBottomSheet.dismiss();
            }
        });

        actRow2.addView(sharePill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        actRow2.addView(addChPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        actRow2.addView(hideChPill, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        content.addView(actRow2, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        if (activeBottomSheet != null) {
            try {
                activeBottomSheet.dismiss();
            } catch (Throwable ignored) {}
        }
        activeBottomSheet = ColgramUiKit.showCustomViewSheet(
                act, resourceProvider, R.drawable.msg_channel,
                ru ? "Публикация" : "Post",
                post.channelTitle,
                content,
                ru ? "Открыть в канале" : "Open in channel", sheet -> {
                    openChannelPost(post);
                    return true;
                },
                null, null,
                ru ? "Закрыть" : "Close",
                false, false);
    }

    private void showPostQuickActionsSheet(FeedPost post) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || post == null || destroyed || isFinishing()) {
            return;
        }
        final boolean ru = isRuLocale();
        final boolean saved = bookmarkedKeys.contains(ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId));
        final boolean inAdded = addedChannelIds.contains(post.dialogId);

        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Открыть в канале" : "Open in channel", null, R.drawable.msg_openin));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Перевести публикацию" : "Translate post", null, R.drawable.msg_translate));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Копировать текст" : "Copy text", null, R.drawable.msg_copy));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Поделиться ссылкой" : "Share link", null, R.drawable.msg_forward));
        items.add(ColgramUiKit.ChoiceItem.of(
                saved ? (ru ? "Убрать из закладок" : "Remove bookmark") : (ru ? "Сохранить в закладки" : "Save bookmark"),
                null, saved ? R.drawable.msg_unfave : R.drawable.msg_fave));
        items.add(ColgramUiKit.ChoiceItem.of(
                inAdded ? (ru ? "Убрать канал из «Добавлены»" : "Remove from Added") : (ru ? "Добавить канал в «Добавлены»" : "Add channel to Added"),
                null, R.drawable.msg_channel));
        items.add(ColgramUiKit.ChoiceItem.destructive(
                ru ? "Скрыть канал из «Новостей»" : "Hide channel from News", null, R.drawable.msg_mute));

        activeBottomSheet = ColgramUiKit.showChoiceSheet(
                act, resourceProvider, R.drawable.msg_channel,
                post.channelTitle,
                ru ? "Действия с публикацией" : "Post actions",
                items, index -> {
                    if (index == 0) {
                        openChannelPost(post);
                    } else if (index == 1) {
                        translateSinglePost(post, () -> showPostViewerSheet(post));
                    } else if (index == 2) {
                        copyPostText(post);
                    } else if (index == 3) {
                        shareOrCopyPostLink(post);
                    } else if (index == 4) {
                        toggleBookmark(post);
                    } else if (index == 5) {
                        toggleAddedChannel(post.dialogId, post.channelTitle);
                    } else if (index == 6) {
                        hideChannelFromFeed(post.dialogId, post.channelTitle);
                    }
                });
    }

    /* =========================================================================
       Shared Formatting & Media Binding Utilities (Zero per-bind alloc)
       ========================================================================= */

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

    private static void bindChannelAvatar(BackupImageView avatarView, AvatarDrawable avatarDrawable,
                                          @Nullable TLRPC.Chat chat, long chatId, String channelTitle) {
        if (chat != null) {
            avatarDrawable.setInfo(chat);
            ImageLocation loc = ImageLocation.getForChat(chat, ImageLocation.TYPE_SMALL);
            if (loc != null) {
                avatarView.setImage(loc, "50_50", avatarDrawable, chat);
            } else {
                avatarView.setForUserOrChat(chat, avatarDrawable);
            }
        } else {
            avatarDrawable.setInfo(chatId, channelTitle, null);
            avatarView.setImageDrawable(avatarDrawable);
        }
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

    private static void bindMediaToImageView(BackupImageView iv, MediaItem item, String filter, Drawable fallbackBg) {
        if (iv == null || item == null) {
            return;
        }
        Drawable thumb = decodeStrippedThumb(item.strippedSize);
        if (thumb == null) {
            thumb = fallbackBg;
        }
        Object owner = item.parentObject != null ? item.parentObject : item.parentMessage;
        if (item.photo != null && item.fullSize != null) {
            ImageLocation loc = ImageLocation.getForPhoto(item.fullSize, item.photo);
            iv.setImage(loc, filter, thumb, owner);
        } else if (item.document != null && item.docThumb != null) {
            ImageLocation loc = ImageLocation.getForDocument(item.docThumb, item.document);
            iv.setImage(loc, filter, thumb, owner);
        } else if (item.document != null) {
            ImageLocation loc = ImageLocation.getForDocument(item.document);
            iv.setImage(loc, filter, thumb, owner);
        } else {
            iv.setImageDrawable(thumb);
        }
    }

    /* =========================================================================
       Custom Pixel-Exact Vector Canvas Icons (Top-Left Sliders & Top-Right Expand)
       ========================================================================= */

    private static final class SlidersIconView extends View {
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        SlidersIconView(Context context) {
            super(context);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setColor(Color.WHITE);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(Color.WHITE);
        }

        void setTintColor(int color) {
            strokePaint.setColor(color);
            fillPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float sw = Math.max(dp(1.65f), w * 0.08f);
            strokePaint.setStrokeWidth(sw);
            float padX = w * 0.12f;
            float r = w * 0.11f;
            float[] ys = new float[]{h * 0.24f, h * 0.50f, h * 0.76f};
            float[] ks = new float[]{w * 0.34f, w * 0.68f, w * 0.44f};
            for (int i = 0; i < 3; i++) {
                float y = ys[i];
                float kx = ks[i];
                if (kx - r > padX) {
                    canvas.drawLine(padX, y, kx - r, y, strokePaint);
                }
                if (w - padX > kx + r) {
                    canvas.drawLine(kx + r, y, w - padX, y, strokePaint);
                }
                canvas.drawCircle(kx, y, r, strokePaint);
            }
        }
    }

    private static final class ExpandToggleIconView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boxRect = new RectF();
        private boolean expandedMode;

        ExpandToggleIconView(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(Color.WHITE);
        }

        void setTintColor(int color) {
            paint.setColor(color);
            invalidate();
        }

        void setExpandedMode(boolean expanded) {
            if (this.expandedMode != expanded) {
                this.expandedMode = expanded;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float sw = Math.max(dp(1.65f), w * 0.08f);
            paint.setStrokeWidth(sw);
            float pad = w * 0.14f;
            boxRect.set(pad, pad, w - pad, h - pad);
            canvas.drawRoundRect(boxRect, w * 0.18f, w * 0.18f, paint);

            float in1 = w * 0.33f;
            float in2 = w * 0.67f;
            float head = w * 0.16f;
            canvas.drawLine(in1, in2, in2, in1, paint);
            if (!expandedMode) {
                // Outward diagonal arrows (Compact -> tap to Expand)
                canvas.drawLine(in2 - head, in1, in2, in1, paint);
                canvas.drawLine(in2, in1, in2, in1 + head, paint);
                canvas.drawLine(in1, in2 - head, in1, in2, paint);
                canvas.drawLine(in1, in2, in1 + head, in2, paint);
            } else {
                // Inward diagonal arrows (Expanded -> tap to Collapse)
                float mid = w * 0.50f;
                float off = w * 0.04f;
                canvas.drawLine(mid + off, mid - off, mid + off + head * 0.85f, mid - off, paint);
                canvas.drawLine(mid + off, mid - off, mid + off, mid - off - head * 0.85f, paint);
                canvas.drawLine(mid - off, mid + off, mid - off - head * 0.85f, mid + off, paint);
                canvas.drawLine(mid - off, mid + off, mid - off, mid + off + head * 0.85f, paint);
            }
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
            NewsColors nc = resolveNewsColors();
            if (position == 0) {
                chip.bindAll(isRuLocale() ? "Все" : "All", selectedChannelDialogId == 0L, nc);
                return;
            }
            ChannelInfo ch = channels.get(position - 1);
            TLRPC.Chat chat = MessagesController.getInstance(currentAccount).getChat(ch.chatId);
            chip.bindChannel(ch, chat, selectedChannelDialogId == ch.dialogId, nc);
        }
    }

    private final class ChannelChipView extends LinearLayout {
        private final GradientDrawable pillBg = new GradientDrawable();
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final ImageView allIconView;
        private final TextView labelView;
        private boolean hasBoundState = false;
        private boolean lastActiveState = false;
        private long boundDialogId = Long.MIN_VALUE;
        private int lastFillColor = 0;

        ChannelChipView(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(7), dp(4), dp(12), dp(4));
            pillBg.setCornerRadius(dp(999));
            setBackground(pillBg);
            ColgramMenuChrome.attachSpringPress(this);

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

        void bindAll(String label, boolean active, NewsColors nc) {
            avatarView.setVisibility(View.GONE);
            allIconView.setVisibility(View.VISIBLE);
            styleChip(0L, label, active, nc);
            int iconInk = active ? nc.onAccentBlue : nc.accentBlue;
            allIconView.setColorFilter(new PorterDuffColorFilter(iconInk, PorterDuff.Mode.SRC_IN));
        }

        void bindChannel(ChannelInfo ch, TLRPC.Chat chat, boolean active, NewsColors nc) {
            allIconView.setVisibility(View.GONE);
            avatarView.setVisibility(View.VISIBLE);
            bindChannelAvatar(avatarView, avatarDrawable, chat, ch.chatId, ch.title);
            styleChip(ch.dialogId, ch.title, active, nc);
        }

        private void styleChip(long dialogId, String label, boolean active, NewsColors nc) {
            labelView.setText(label);
            int targetFill = active ? nc.accentBlue : nc.glassFill;
            if (active) {
                pillBg.setStroke(0, 0);
                labelView.setTextColor(nc.onAccentBlue);
            } else {
                pillBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
                labelView.setTextColor(nc.titleText);
            }
            if (hasBoundState && boundDialogId == dialogId && lastActiveState != active && isAttachedToWindow()) {
                ColgramMenuChrome.Motion.animatePillStateChange(this, active, lastFillColor, targetFill, pillBg);
            } else {
                pillBg.setColor(targetFill);
            }
            hasBoundState = true;
            boundDialogId = dialogId;
            lastActiveState = active;
            lastFillColor = targetFill;
        }
    }

    /* =========================================================================
       Unified Adapter: Compact Telegram Premium Rows, Translate Banner, Expanded Cards
       ========================================================================= */

    private final class FeedAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        FeedAdapter(Context context) {
            this.mContext = context;
        }

        @Override
        public int getItemCount() {
            if (visiblePosts.isEmpty()) {
                return 1;
            }
            int count = visiblePosts.size();
            if (bannerRowIndex >= 0) {
                count++;
            }
            if (loadingOlderPage) {
                count++;
            }
            return count;
        }

        @Override
        public int getItemViewType(int position) {
            if (visiblePosts.isEmpty()) {
                return VIEW_TYPE_EMPTY;
            }
            if (bannerRowIndex >= 0 && position == bannerRowIndex) {
                return VIEW_TYPE_TRANSLATE_BANNER;
            }
            if (loadingOlderPage && position == getItemCount() - 1) {
                return VIEW_TYPE_SYNC_FOOTER;
            }
            return compactMode ? VIEW_TYPE_COMPACT_POST : VIEW_TYPE_EXPANDED_POST;
        }

        @Nullable
        FeedPost getPostAtAdapterPosition(int position) {
            if (visiblePosts.isEmpty() || position < 0) {
                return null;
            }
            if (bannerRowIndex >= 0 && position == bannerRowIndex) {
                return null;
            }
            if (loadingOlderPage && position == getItemCount() - 1) {
                return null;
            }
            int idx = (bannerRowIndex >= 0 && position > bannerRowIndex) ? (position - 1) : position;
            return (idx >= 0 && idx < visiblePosts.size()) ? visiblePosts.get(idx) : null;
        }

        int findAdapterPositionForPost(long stableId) {
            for (int i = 0; i < visiblePosts.size(); i++) {
                if (visiblePosts.get(i).stableId == stableId) {
                    return (bannerRowIndex >= 0 && i >= bannerRowIndex) ? (i + 1) : i;
                }
            }
            return -1;
        }

        @Override
        public long getItemId(int position) {
            int type = getItemViewType(position);
            if (type == VIEW_TYPE_EMPTY) {
                return -1L;
            }
            if (type == VIEW_TYPE_TRANSLATE_BANNER) {
                return -2L;
            }
            if (type == VIEW_TYPE_SYNC_FOOTER) {
                return -3L;
            }
            FeedPost post = getPostAtAdapterPosition(position);
            return post != null ? post.stableId : position;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int type = holder.getItemViewType();
            if (type == VIEW_TYPE_COMPACT_POST || type == VIEW_TYPE_EXPANDED_POST) {
                return true;
            }
            if (type == VIEW_TYPE_EMPTY) {
                return true;
            }
            return false;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == VIEW_TYPE_EMPTY) {
                EmptyStateCard card = new EmptyStateCard(mContext);
                card.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(card);
            }
            if (viewType == VIEW_TYPE_TRANSLATE_BANNER) {
                TranslatePromptBannerRow banner = new TranslatePromptBannerRow(mContext);
                banner.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(banner);
            }
            if (viewType == VIEW_TYPE_SYNC_FOOTER) {
                SyncFooterRow footer = new SyncFooterRow(mContext);
                footer.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(footer);
            }
            if (viewType == VIEW_TYPE_EXPANDED_POST) {
                FeedPostCard card = new FeedPostCard(mContext);
                card.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(card);
            }
            CompactPostRow row = new CompactPostRow(mContext);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(row);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            int type = holder.getItemViewType();
            NewsColors nc = resolveNewsColors();
            if (type == VIEW_TYPE_TRANSLATE_BANNER) {
                ((TranslatePromptBannerRow) holder.itemView).bind(nc);
                return;
            }
            if (type == VIEW_TYPE_SYNC_FOOTER) {
                ((SyncFooterRow) holder.itemView).bind(nc);
                return;
            }
            if (type == VIEW_TYPE_EMPTY) {
                EmptyStateCard empty = (EmptyStateCard) holder.itemView;
                boolean ru = isRuLocale();
                int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();
                boolean online = ColgramNewsConfig.isConnectionReadyForSync(connState);
                String title;
                String sub;
                String cta;
                if (showBookmarksOnly) {
                    title = ru ? "Закладок пока нет" : "No bookmarks yet";
                    sub = ru ? "Нажмите на любую публикацию и выберите «Сохранить», чтобы вернуться к ней позже."
                            : "Tap any post and choose Save to keep it here.";
                    cta = ru ? "Вернуться к ленте" : "Back to feed";
                } else if (!TextUtils.isEmpty(searchQuery) && remoteSearchLoading) {
                    title = ru ? "Поиск публикаций…" : "Searching posts…";
                    sub = ru ? ("Ищем «" + searchQuery + "» в каналах Telegram…")
                            : ("Searching Telegram channels for \"" + searchQuery + "\"…");
                    cta = "";
                } else if (!TextUtils.isEmpty(searchQuery)) {
                    title = ru ? "Ничего не найдено" : "No matching posts";
                    sub = ru ? ("По запросу «" + searchQuery + "» публикаций нет.")
                            : ("No posts matched \"" + searchQuery + "\".");
                    cta = ru ? "Сбросить поиск" : "Clear search";
                } else if (activeTab == ColgramNewsConfig.TAB_ADDED && addedFilterCustom && addedChannelIds.isEmpty() && !channels.isEmpty()) {
                    title = ru ? "Выберите каналы для «Добавлены»" : "Choose channels for \"Added\"";
                    sub = ru ? "Отметьте любимые каналы или сбросьте фильтр, чтобы видеть все подписки."
                            : "Pick your favorite channels or reset filter to show all subscriptions.";
                    cta = ru ? "Выбрать каналы" : "Pick channels";
                } else if ((channels.isEmpty() && !initialCacheCompleted) || loadingRecommendations) {
                    title = ru ? "Загрузка ленты…" : "Loading news feed…";
                    sub = ru ? "Собираем свежие публикации и рекомендации каналов."
                            : "Loading recent posts and channel recommendations.";
                    cta = "";
                } else if (channels.isEmpty()) {
                    title = ru ? "Нет подписанных каналов" : "No subscribed channels";
                    sub = ru ? "Подпишитесь на каналы Telegram — их публикации появятся здесь в единой ленте."
                            : "Subscribe to Telegram channels to read their updates here in one unified feed.";
                    cta = ru ? "Проверить снова" : "Check again";
                } else if (refreshingNetwork) {
                    title = ru ? "Загрузка публикаций…" : "Loading posts…";
                    sub = ru ? "Получаем свежие записи из ваших каналов."
                            : "Fetching fresh posts from your subscribed channels.";
                    cta = "";
                } else if (!online) {
                    title = ru ? "Нет подключения к сети" : "No network connection";
                    sub = ru ? "Лента обновится автоматически, как только соединение восстановится."
                            : "Your feed will refresh automatically once connected.";
                    cta = ru ? "Повторить" : "Retry";
                } else {
                    title = ru ? "Посты пока не загружены" : "No cached channel posts yet";
                    sub = ru ? "Нажмите кнопку ниже или потяните вниз, чтобы загрузить свежие публикации."
                            : "Tap below or pull down to fetch recent channel updates.";
                    cta = ru ? "Загрузить новости" : "Load news";
                }
                empty.bind(title, sub, cta, nc);
                return;
            }

            FeedPost post = getPostAtAdapterPosition(position);
            if (post == null) {
                return;
            }
            TLRPC.Chat chat = resolveChatForOpen(post);
            if (type == VIEW_TYPE_EXPANDED_POST) {
                ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
                ((FeedPostCard) holder.itemView).bind(post, chat, pal, expandedPostIds.contains(post.stableId));
            } else {
                boolean showDivider = position < getItemCount() - 1;
                ((CompactPostRow) holder.itemView).bind(post, chat, nc, showDivider);
            }
        }
    }

    /* =========================================================================
       1-to-1 Telegram Premium Compact Digest Post Row (Zero per-bind alloc)
       ========================================================================= */

    private final class CompactPostRow extends FrameLayout {
        private final LinearLayout rowContent;
        private final LinearLayout leftCol;
        private final LinearLayout headerLine;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView channelTitleTv;
        private final TextView timeTv;
        private final TextView subscribePillTv;
        private final GradientDrawable subscribePillBg = new GradientDrawable();
        private final TextView bodyPreviewTv;

        private final FrameLayout rightThumbWrap;
        private final BackupImageView rightThumbView;
        private final GradientDrawable thumbPlaceholderBg = new GradientDrawable();
        private final TextView videoDurationBadge;
        private final GradientDrawable videoBadgeBg = new GradientDrawable();
        private final TextView albumCountBadge;
        private final GradientDrawable albumBadgeBg = new GradientDrawable();
        private final View bottomDivider;

        private FeedPost boundPost;

        CompactPostRow(Context context) {
            super(context);
            setForeground(Theme.getSelectorDrawable(false));

            rowContent = new LinearLayout(context);
            rowContent.setOrientation(LinearLayout.HORIZONTAL);
            rowContent.setGravity(Gravity.TOP);
            rowContent.setPadding(dp(16), dp(11), dp(16), dp(12));
            addView(rowContent, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Left text column: Header (20dp avatar + bold title + inline relative date) + 3-line body */
            leftCol = new LinearLayout(context);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            rowContent.addView(leftCol, LayoutHelper.createLinear(
                    0, LayoutHelper.WRAP_CONTENT, 1f));

            headerLine = new LinearLayout(context);
            headerLine.setOrientation(LinearLayout.HORIZONTAL);
            headerLine.setGravity(Gravity.CENTER_VERTICAL);
            headerLine.setOnClickListener(v -> openChannelPost(boundPost));
            leftCol.addView(headerLine, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(10));
            headerLine.addView(avatarView, LayoutHelper.createLinear(
                    20, 20, Gravity.CENTER_VERTICAL, 0, 0, 7, 0));

            channelTitleTv = new TextView(context);
            channelTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            channelTitleTv.setTypeface(AndroidUtilities.bold());
            channelTitleTv.setSingleLine(true);
            channelTitleTv.setMaxLines(1);
            channelTitleTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            titleLp.weight = 0f;
            headerLine.addView(channelTitleTv, titleLp);

            timeTv = new TextView(context);
            timeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            timeTv.setSingleLine(true);
            timeTv.setMaxLines(1);
            headerLine.addView(timeTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

            subscribePillTv = new TextView(context);
            subscribePillTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            subscribePillTv.setTypeface(AndroidUtilities.bold());
            subscribePillTv.setSingleLine(true);
            subscribePillTv.setGravity(Gravity.CENTER);
            subscribePillTv.setPadding(dp(9), dp(2.5f), dp(9), dp(2.5f));
            subscribePillBg.setCornerRadius(dp(999));
            subscribePillTv.setBackground(subscribePillBg);
            subscribePillTv.setVisibility(View.GONE);
            subscribePillTv.setOnClickListener(v -> subscribeToRecommendedChannel(boundPost));
            headerLine.addView(subscribePillTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 7, 0, 0, 0));

            bodyPreviewTv = new TextView(context);
            bodyPreviewTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            bodyPreviewTv.setLineSpacing(dp(2.2f), 1f);
            bodyPreviewTv.setMaxLines(3);
            bodyPreviewTv.setEllipsize(TextUtils.TruncateAt.END);
            leftCol.addView(bodyPreviewTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

            /* Right 76dp x 76dp rounded-square (12dp radius) media thumbnail */
            rightThumbWrap = new FrameLayout(context);
            rightThumbWrap.setVisibility(View.GONE);
            rightThumbView = new BackupImageView(context);
            rightThumbView.setRoundRadius(dp(12));
            thumbPlaceholderBg.setCornerRadius(dp(12));
            rightThumbWrap.addView(rightThumbView, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            videoDurationBadge = new TextView(context);
            videoDurationBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            videoDurationBadge.setTypeface(AndroidUtilities.bold());
            videoDurationBadge.setTextColor(Color.WHITE);
            videoDurationBadge.setPadding(dp(5), dp(1.5f), dp(5), dp(1.5f));
            videoBadgeBg.setCornerRadius(dp(6));
            videoBadgeBg.setColor(0xB8000000);
            videoDurationBadge.setBackground(videoBadgeBg);
            videoDurationBadge.setVisibility(View.GONE);
            rightThumbWrap.addView(videoDurationBadge, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.LEFT | Gravity.BOTTOM, 4, 0, 0, 4));

            albumCountBadge = new TextView(context);
            albumCountBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            albumCountBadge.setTypeface(AndroidUtilities.bold());
            albumCountBadge.setTextColor(Color.WHITE);
            albumCountBadge.setPadding(dp(5), dp(1.5f), dp(5), dp(1.5f));
            albumBadgeBg.setCornerRadius(dp(6));
            albumBadgeBg.setColor(0xB8000000);
            albumCountBadge.setBackground(albumBadgeBg);
            albumCountBadge.setVisibility(View.GONE);
            rightThumbWrap.addView(albumCountBadge, LayoutHelper.createFrame(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.RIGHT | Gravity.TOP, 0, 4, 4, 0));

            rowContent.addView(rightThumbWrap, LayoutHelper.createLinear(
                    76, 76, Gravity.TOP, 12, 2, 0, 0));

            bottomDivider = new View(context);
            addView(bottomDivider, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            /* Constrain channelTitleTv maxWidth dynamically so inline relative timestamp
               ALWAYS remains visible right beside long ellipsized channel titles! */
            int totalW = MeasureSpec.getSize(widthMeasureSpec);
            if (totalW > 0) {
                boolean hasThumb = rightThumbWrap.getVisibility() == View.VISIBLE;
                boolean hasSubPill = subscribePillTv.getVisibility() == View.VISIBLE;
                int reserved = dp(32) + dp(27) + dp(72) + (hasThumb ? dp(88) : 0) + (hasSubPill ? dp(104) : 0);
                int maxTitleW = Math.max(dp(76), totalW - reserved);
                channelTitleTv.setMaxWidth(maxTitleW);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        void bind(FeedPost post, @Nullable TLRPC.Chat chat, NewsColors nc, boolean showDivider) {
            boundPost = post;
            boolean ru = isRuLocale();

            bindChannelAvatar(avatarView, avatarDrawable, chat, post.chatId, post.channelTitle);

            CharSequence chTitleSeq = Emoji.replaceEmoji(
                    post.channelTitle, channelTitleTv.getPaint().getFontMetricsInt(), false);
            channelTitleTv.setText(chTitleSeq);
            channelTitleTv.setTextColor(nc.titleText);

            String relDate = ColgramNewsConfig.formatCompactRelativeDate(
                    post.dateSec, System.currentTimeMillis() / 1000L, ru);
            timeTv.setText(relDate);
            timeTv.setTextColor(nc.metaText);

            if (post.isRecommended && !isSubscribedChannelDialog(post.dialogId)) {
                subscribePillTv.setVisibility(View.VISIBLE);
                boolean joining = joiningChatIds.contains(post.chatId);
                subscribePillTv.setText(joining ? "…" : (ru ? "Подписаться" : "Join"));
                subscribePillBg.setColor(nc.accentBlue);
                subscribePillTv.setTextColor(nc.onAccentBlue);
            } else {
                subscribePillTv.setVisibility(View.GONE);
            }

            /* Preview text (translated if auto-translate succeeded, else original compact preview) */
            CharSequence translated = autoTranslateEnabled ? translatedByStableId.get(post.stableId) : null;
            String previewStr;
            if (translated != null && translated.length() > 0) {
                previewStr = ColgramNewsConfig.buildCompactPreviewText(translated.toString());
            } else if (!TextUtils.isEmpty(post.compactPreview)) {
                previewStr = post.compactPreview;
            } else if (post.attachment != null && !TextUtils.isEmpty(post.attachment.title)) {
                previewStr = post.attachment.title;
            } else if (!post.mediaItems.isEmpty()) {
                MediaItem first = post.mediaItems.get(0);
                previewStr = first.isVideo
                        ? (ru ? "Видео" : "Video")
                        : (post.mediaItems.size() > 1
                        ? (ru ? ("Альбом (" + post.mediaItems.size() + ")") : ("Album (" + post.mediaItems.size() + ")"))
                        : (ru ? "Фото" : "Photo"));
            } else {
                previewStr = "";
            }
            if (!TextUtils.isEmpty(previewStr)) {
                bodyPreviewTv.setVisibility(View.VISIBLE);
                bodyPreviewTv.setTextColor(nc.bodyText);
                bodyPreviewTv.setText(Emoji.replaceEmoji(
                        previewStr, bodyPreviewTv.getPaint().getFontMetricsInt(), false));
            } else {
                bodyPreviewTv.setVisibility(View.GONE);
            }

            /* Right 76dp x 76dp rounded-square media thumbnail */
            int mediaCount = post.mediaItems.size();
            if (mediaCount > 0) {
                rightThumbWrap.setVisibility(View.VISIBLE);
                thumbPlaceholderBg.setColor(nc.thumbPlaceholder);
                MediaItem first = post.mediaItems.get(0);
                bindMediaToImageView(rightThumbView, first, "120_120", thumbPlaceholderBg);
                if (first.isVideo) {
                    videoDurationBadge.setVisibility(View.VISIBLE);
                    videoDurationBadge.setText(first.durationSec > 0
                            ? formatDuration(first.durationSec) : "▶");
                } else {
                    videoDurationBadge.setVisibility(View.GONE);
                }
                if (mediaCount > 1) {
                    albumCountBadge.setVisibility(View.VISIBLE);
                    albumCountBadge.setText("+" + (mediaCount - 1));
                } else {
                    albumCountBadge.setVisibility(View.GONE);
                }
            } else {
                rightThumbWrap.setVisibility(View.GONE);
                rightThumbView.clearImage();
            }

            bottomDivider.setVisibility(showDivider ? View.VISIBLE : View.GONE);
            bottomDivider.setBackgroundColor(nc.divider);
        }
    }

    /* =========================================================================
       1-to-1 Telegram Premium Inline Translation Prompt Banner
       ========================================================================= */

    private final class TranslatePromptBannerRow extends FrameLayout {
        private final LinearLayout container;
        private final TextView promptTv;
        private final TextView translateBtn;
        private final GradientDrawable translateBtnBg = new GradientDrawable();
        private final TextView notNowBtn;
        private final GradientDrawable notNowBtnBg = new GradientDrawable();
        private final View bottomDivider;

        TranslatePromptBannerRow(Context context) {
            super(context);
            setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_translate");
            container = new LinearLayout(context);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setGravity(Gravity.CENTER_HORIZONTAL);
            container.setPadding(dp(18), dp(15), dp(18), dp(16));
            addView(container, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            promptTv = new TextView(context);
            promptTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            promptTv.setTypeface(AndroidUtilities.bold());
            promptTv.setGravity(Gravity.CENTER);
            promptTv.setLineSpacing(dp(2f), 1f);
            container.addView(promptTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

            LinearLayout btnRow = new LinearLayout(context);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.CENTER);
            container.addView(btnRow, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            translateBtn = new TextView(context);
            translateBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            translateBtn.setTypeface(AndroidUtilities.bold());
            translateBtn.setGravity(Gravity.CENTER);
            translateBtn.setSingleLine(true);
            translateBtn.setMinWidth(dp(116));
            translateBtn.setMinHeight(dp(38));
            translateBtn.setPadding(dp(20), dp(8), dp(20), dp(8));
            translateBtnBg.setCornerRadius(dp(999));
            translateBtn.setBackground(translateBtnBg);
            translateBtn.setOnClickListener(v -> onEnableAutoTranslateFromBanner());
            btnRow.addView(translateBtn, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 10, 0));

            notNowBtn = new TextView(context);
            notNowBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            notNowBtn.setTypeface(AndroidUtilities.bold());
            notNowBtn.setGravity(Gravity.CENTER);
            notNowBtn.setSingleLine(true);
            notNowBtn.setMinWidth(dp(112));
            notNowBtn.setMinHeight(dp(38));
            notNowBtn.setPadding(dp(20), dp(8), dp(20), dp(8));
            notNowBtnBg.setCornerRadius(dp(999));
            notNowBtn.setBackground(notNowBtnBg);
            notNowBtn.setOnClickListener(v -> onDismissTranslateBanner());
            btnRow.addView(notNowBtn, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            bottomDivider = new View(context);
            addView(bottomDivider, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM));
        }

        void bind(NewsColors nc) {
            boolean ru = isRuLocale();
            promptTv.setText(ru
                    ? "Переводить публикации на других языках на Русский?"
                    : "Translate posts in other languages to English?");
            promptTv.setTextColor(nc.titleText);

            translateBtn.setText(ru ? "Переводить" : "Translate");
            translateBtnBg.setColor(nc.accentBlue);
            translateBtn.setTextColor(nc.onAccentBlue);

            notNowBtn.setText(ru ? "Не сейчас" : "Not now");
            notNowBtnBg.setColor(nc.notNowBg);
            notNowBtn.setTextColor(nc.notNowText);

            bottomDivider.setBackgroundColor(nc.divider);
        }
    }

    private final class SyncFooterRow extends FrameLayout {
        private final TextView labelTv;

        SyncFooterRow(Context context) {
            super(context);
            setPadding(dp(16), dp(14), dp(16), dp(18));
            labelTv = new TextView(context);
            labelTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            labelTv.setGravity(Gravity.CENTER);
            addView(labelTv, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        }

        void bind(NewsColors nc) {
            labelTv.setText(isRuLocale() ? "Загрузка более ранних публикаций…" : "Loading older posts…");
            labelTv.setTextColor(nc.metaText);
        }
    }

    /* =========================================================================
       Expanded Full Post Reader Card (Toggled via Top-Right Expand Button)
       Zero per-bind GradientDrawable allocations!
       ========================================================================= */

    private final class FeedPostCard extends FrameLayout {
        private final LinearLayout cardBox;
        private final GradientDrawable cardBg = new GradientDrawable();
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView channelTitleTv;
        private final TextView metaTv;
        private final TextView subscribeCardPillTv;
        private final GradientDrawable subscribeCardPillBg = new GradientDrawable();
        private final ImageView openChannelIcon;

        private final FrameLayout singleMediaContainer;
        private final BackupImageView singleMediaView;
        private final GradientDrawable mediaPlaceholderBg = new GradientDrawable();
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
        private final ImageView bookmarkBtn;
        private final ImageView viewsIcon;
        private final TextView viewsTv;

        private FeedPost boundPost;

        FeedPostCard(Context context) {
            super(context);
            setPadding(dp(10), dp(5), dp(10), dp(5));

            cardBox = new LinearLayout(context);
            cardBox.setOrientation(LinearLayout.VERTICAL);
            cardBg.setCornerRadius(dp(16));
            mediaPlaceholderBg.setCornerRadius(dp(10));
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

            subscribeCardPillTv = new TextView(context);
            subscribeCardPillTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subscribeCardPillTv.setTypeface(AndroidUtilities.bold());
            subscribeCardPillTv.setSingleLine(true);
            subscribeCardPillTv.setGravity(Gravity.CENTER);
            subscribeCardPillTv.setPadding(dp(11), dp(5), dp(11), dp(5));
            subscribeCardPillBg.setCornerRadius(dp(999));
            subscribeCardPillTv.setBackground(subscribeCardPillBg);
            subscribeCardPillTv.setVisibility(View.GONE);
            subscribeCardPillTv.setOnClickListener(v -> subscribeToRecommendedChannel(boundPost));
            headerRow.addView(subscribeCardPillTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 6, 0, 4, 0));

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

            /* Rich Post Body Text (preserves line breaks + entities + emoji) */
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
                if (adapter != null) {
                    int pos = adapter.findAdapterPositionForPost(sid);
                    if (pos >= 0) {
                        adapter.notifyItemChanged(pos);
                    }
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

            /* Telegram Footer Action Bar (Comments / Open Post + Share + Bookmark + Views) */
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

            bookmarkBtn = new ImageView(context);
            bookmarkBtn.setImageResource(R.drawable.msg_fave);
            bookmarkBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            bookmarkBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
            bookmarkBtn.setOnClickListener(v -> {
                toggleBookmark(boundPost);
                if (boundPost != null && adapter != null) {
                    int pos = adapter.findAdapterPositionForPost(boundPost.stableId);
                    if (pos >= 0) {
                        adapter.notifyItemChanged(pos);
                    }
                }
            });
            footerRow.addView(bookmarkBtn, LayoutHelper.createLinear(
                    34, 30, Gravity.CENTER_VERTICAL, 2, 0, 0, 0));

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
            NewsColors nc = resolveNewsColors();
            int accentColor = nc.accentBlue;
            int softAccent = (accentColor & 0x00FFFFFF) | (nc.dark ? 0x26000000 : 0x16000000);
            mediaPlaceholderBg.setColor(nc.thumbPlaceholder);

            cardBg.setColor(nc.cardSurface);
            cardBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);

            bindChannelAvatar(avatarView, avatarDrawable, chat, post.chatId, post.channelTitle);

            channelTitleTv.setText(Emoji.replaceEmoji(
                    post.channelTitle, channelTitleTv.getPaint().getFontMetricsInt(), false));
            channelTitleTv.setTextColor(nc.titleText);

            String dateStr = ColgramNewsConfig.formatCompactRelativeDate(
                    post.dateSec, System.currentTimeMillis() / 1000L, ru);
            String handle = !TextUtils.isEmpty(post.channelUsername) ? ("@" + post.channelUsername) : "";
            metaTv.setText(handle.isEmpty() ? dateStr : (handle + " · " + dateStr));
            metaTv.setTextColor(nc.metaText);
            if (post.isRecommended && !isSubscribedChannelDialog(post.dialogId)) {
                subscribeCardPillTv.setVisibility(View.VISIBLE);
                boolean joining = joiningChatIds.contains(post.chatId);
                subscribeCardPillTv.setText(joining ? "…" : (ru ? "Подписаться" : "Join"));
                subscribeCardPillBg.setColor(nc.accentBlue);
                subscribeCardPillTv.setTextColor(nc.onAccentBlue);
            } else {
                subscribeCardPillTv.setVisibility(View.GONE);
            }
            openChannelIcon.setColorFilter(new PorterDuffColorFilter(nc.metaText, PorterDuff.Mode.SRC_IN));

            /* Media rendering: single preview or 2..4+ album collage */
            int mediaCount = post.mediaItems.size();
            if (mediaCount == 1) {
                singleMediaContainer.setVisibility(View.VISIBLE);
                collageContainer.setVisibility(View.GONE);
                MediaItem item = post.mediaItems.get(0);
                bindMediaToImageView(singleMediaView, item, "360_240", mediaPlaceholderBg);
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
                        bindMediaToImageView(collageViews[i], post.mediaItems.get(i), "200_160", mediaPlaceholderBg);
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
                attachmentTitleTv.setTextColor(nc.titleText);
                if (!TextUtils.isEmpty(post.attachment.subtitle)) {
                    attachmentSubTv.setVisibility(View.VISIBLE);
                    attachmentSubTv.setText(post.attachment.subtitle);
                    attachmentSubTv.setTextColor(nc.metaText);
                } else {
                    attachmentSubTv.setVisibility(View.GONE);
                }
            } else {
                attachmentBox.setVisibility(View.GONE);
            }

            /* Rich Post Body Text (translated if auto-translate enabled and available) */
            CharSequence displayBody = (autoTranslateEnabled && translatedByStableId.containsKey(post.stableId))
                    ? translatedByStableId.get(post.stableId)
                    : post.formattedText;
            if (!TextUtils.isEmpty(displayBody)) {
                bodyTv.setVisibility(View.VISIBLE);
                bodyTv.setTextColor(nc.titleText);
                bodyTv.setLinkTextColor(accentColor);
                bodyTv.setMaxLines(expanded ? 60 : 6);
                bodyTv.setText(Emoji.replaceEmoji(displayBody, bodyTv.getPaint().getFontMetricsInt(), false));

                String rawStr = displayBody.toString();
                boolean needsExpand = rawStr.length() > EXPAND_TEXT_THRESHOLD
                        || countNewlines(rawStr) >= 5;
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
                            reactionViews[i].setTextColor(nc.onAccentBlue);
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
            footerDivider.setBackgroundColor(nc.divider);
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
            shareBtn.setColorFilter(new PorterDuffColorFilter(nc.metaText, PorterDuff.Mode.SRC_IN));
            boolean isSaved = bookmarkedKeys.contains(ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId));
            bookmarkBtn.setColorFilter(new PorterDuffColorFilter(
                    isSaved ? accentColor : nc.metaText, PorterDuff.Mode.SRC_IN));

            String viewsStr = formatViews(post.views);
            if (!viewsStr.isEmpty()) {
                viewsIcon.setVisibility(View.VISIBLE);
                viewsTv.setVisibility(View.VISIBLE);
                viewsIcon.setColorFilter(new PorterDuffColorFilter(nc.metaText, PorterDuff.Mode.SRC_IN));
                viewsTv.setText(viewsStr);
                viewsTv.setTextColor(nc.metaText);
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
        private final TextView ctaPill;
        private final GradientDrawable ctaBg = new GradientDrawable();

        EmptyStateCard(Context context) {
            super(context);
            setPadding(dp(16), dp(36), dp(16), dp(36));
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

            ctaPill = new TextView(context);
            ctaPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            ctaPill.setTypeface(AndroidUtilities.bold());
            ctaPill.setGravity(Gravity.CENTER);
            ctaPill.setPadding(dp(22), dp(9), dp(22), dp(9));
            ctaBg.setCornerRadius(dp(999));
            ctaPill.setBackground(ctaBg);
            ctaPill.setVisibility(View.GONE);
            box.addView(ctaPill, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 14, 0, 0));
        }

        void bind(String title, String sub, String ctaText, NewsColors nc) {
            bg.setColor(nc.cardSurface);
            bg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
            iconView.setColorFilter(new PorterDuffColorFilter(nc.accentBlue, PorterDuff.Mode.SRC_IN));
            titleTv.setText(title);
            titleTv.setTextColor(nc.titleText);
            subTv.setText(sub);
            subTv.setTextColor(nc.metaText);
            if (!TextUtils.isEmpty(ctaText)) {
                ctaPill.setVisibility(View.VISIBLE);
                ctaPill.setText(ctaText);
                ctaBg.setColor(nc.accentBlue);
                ctaPill.setTextColor(nc.onAccentBlue);
            } else {
                ctaPill.setVisibility(View.GONE);
            }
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
                null, null, null, null, Theme.key_windowBackgroundWhite));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, delegate, Theme.key_listSelector));
        return list;
    }
}
