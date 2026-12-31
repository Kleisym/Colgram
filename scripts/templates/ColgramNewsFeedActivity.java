package org.telegram.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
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
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LanguageDetector;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LinkSpanDrawable;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ShareAlert;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.TranslateAlert2;
import org.telegram.ui.Components.URLSpanNoUnderline;
import org.telegram.ui.Components.URLSpanUserMention;
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory;
import org.telegram.ui.Components.blur3.BlurredBackgroundWithFadeDrawable;
import org.telegram.ui.Components.blur3.DownscaleScrollableNoiseSuppressor;
import org.telegram.ui.Components.blur3.ViewGroupPartRenderer;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.utils.glass.source.GlassSourceColor;
import org.telegram.utils.glass.source.GlassSourceRenderNode;
import org.telegram.ui.Components.chat.ViewPositionWatcher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ColgramNewsFeedActivity — Authentic 1:1 Telegram Premium "Новости" Channel Feed.
 *
 * Key CG42 architecture:
 *  - Real Liquid Glass chrome via BlurredBackgroundDrawableViewFactory + BlurredBackgroundWithFadeDrawable.
 *  - Lifecycle-isolated zero-poison feed engine (newsVisible guard, 2-query SQLite Tier 1, RAM Tier 0
 *    live incremental inserts, delta-only paced <=2 combined in-flight >=350ms sync, shared flood-wait).
 *  - Safe full-chat guards rejecting min=true & TL_channelForbidden chats + checkCanOpenChat/highlightFoundQuote.
 *  - Real AnimatedEmojiSpan + LinkSpanDrawable.LinksTextView, working reactions, comments thread,
 *    ShareAlert, PhotoViewer, native ItemOptions, Telegram Folders, searchable Sliders, ML Kit translate.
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
    private static final int VIEW_TYPE_SEARCH_CHANNELS = 5;

    private static final int MAX_CACHED_CHANNELS = 120;
    private static final int CACHED_PER_CHANNEL = 12;
    private static final int MAX_FEED_POSTS = 1000;
    private static final int MAX_NETWORK_CHANNELS = 6;
    private static final int NETWORK_LIMIT_PER_CHANNEL = 6;
    private static final int PAGINATION_BATCH_CHANNELS = 6;
    private static final int PAGINATION_LIMIT_PER_CHANNEL = 8;
    private static final int MAX_RECOMMENDED_CHANNELS = 4;
    private static final int RECOMMENDED_POSTS_PER_CHANNEL = 3;
    private static final int MAX_REC_SEED_CHANNELS = 1;
    private static final int MAX_CONCURRENT_REQUESTS = 3;
    private static final int MAX_ACTIVE_FEED_RPCS = 2;
    private static final long RPC_PACE_DELAY_MS = 350L;
    private static final long BATCH_WATCHDOG_MS = 18_000L;
    private static final long MIN_NETWORK_REFRESH_MS = 15_000L;
    private static final long RESUME_REFRESH_DEBOUNCE_MS = 2_000L;
    private static final long MIN_REC_REFRESH_MS = 180_000L;
    private static final long SEARCH_DEBOUNCE_MS = 350L;
    private static final int MAX_COLLAGE_ITEMS = 4;
    private static final int MAX_REACTION_PILLS = 5;
    private static final int EXPAND_TEXT_THRESHOLD = 280;
    private static final int AUTO_TRANSLATE_BATCH_LIMIT = 8;
    private static final int SQLITE_BATCH_MSG_LIMIT = 450;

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
        final int topMsgId;
        final int folderId;

        ChannelInfo(long dialogId, long chatId, long accessHash, String title, String username, int lastDate) {
            this(dialogId, chatId, accessHash, title, username, lastDate, 0, 0);
        }

        ChannelInfo(long dialogId, long chatId, long accessHash, String title, String username,
                    int lastDate, int topMsgId, int folderId) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.accessHash = accessHash;
            this.title = title != null ? title : "";
            this.username = username != null ? username : "";
            this.lastDate = lastDate;
            this.topMsgId = Math.max(0, topMsgId);
            this.folderId = folderId;
        }
    }

    private static final class MediaItem {
        final boolean isVideo;
        final boolean isRoundVideo;
        final int durationSec;
        final int width;
        final int height;
        final TLRPC.Photo photo;
        final TLRPC.PhotoSize compactSize;
        final TLRPC.PhotoSize fullSize;
        final TLRPC.PhotoSize strippedSize;
        final TLRPC.Document document;
        final TLRPC.PhotoSize compactDocThumb;
        final TLRPC.PhotoSize docThumb;
        final TLRPC.Message parentMessage;
        final Object parentObject;
        final @Nullable BitmapDrawable cachedStrippedThumb;

        MediaItem(boolean isVideo, boolean isRoundVideo, int durationSec,
                  int width, int height,
                  TLRPC.Photo photo, TLRPC.PhotoSize compactSize, TLRPC.PhotoSize fullSize,
                  TLRPC.PhotoSize strippedSize, TLRPC.Document document,
                  TLRPC.PhotoSize compactDocThumb, TLRPC.PhotoSize docThumb,
                  TLRPC.Message parentMessage, Object parentObject,
                  @Nullable BitmapDrawable cachedStrippedThumb) {
            this.isVideo = isVideo;
            this.isRoundVideo = isRoundVideo;
            this.durationSec = Math.max(0, durationSec);
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.photo = photo;
            this.compactSize = compactSize != null ? compactSize : fullSize;
            this.fullSize = fullSize != null ? fullSize : compactSize;
            this.strippedSize = strippedSize;
            this.document = document;
            this.compactDocThumb = compactDocThumb != null ? compactDocThumb : docThumb;
            this.docThumb = docThumb != null ? docThumb : compactDocThumb;
            this.parentMessage = parentMessage;
            this.parentObject = parentObject != null ? parentObject : parentMessage;
            this.cachedStrippedThumb = cachedStrippedThumb;
        }
    }

    private static final class ReactionPill {
        final String emoji;
        final long customDocumentId;
        final TLRPC.Reaction tlReaction;
        int count;
        boolean chosen;

        ReactionPill(String emoji, long customDocumentId, TLRPC.Reaction tlReaction, int count, boolean chosen) {
            this.emoji = emoji != null ? emoji : "";
            this.customDocumentId = customDocumentId;
            this.tlReaction = tlReaction;
            this.count = Math.max(0, count);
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

    private static final class TranslatedPayload {
        final String plainText;
        final ArrayList<TLRPC.MessageEntity> entities;
        final CharSequence formattedText;
        final CharSequence compactRichText;

        TranslatedPayload(String plainText, @Nullable ArrayList<TLRPC.MessageEntity> entities,
                          CharSequence formattedText, CharSequence compactRichText) {
            this.plainText = plainText != null ? plainText : "";
            this.entities = entities;
            this.formattedText = formattedText != null ? formattedText : "";
            this.compactRichText = compactRichText != null ? compactRichText : "";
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
        final ArrayList<TLRPC.MessageEntity> entities;
        final CharSequence formattedText;
        final CharSequence compactRichPreview;
        final @Nullable MessageObject primaryMessageObject;
        final List<MessageObject> albumMessageObjects;
        final List<MediaItem> mediaItems;
        final AttachmentSummary attachment;
        final List<ReactionPill> reactions;
        final int views;
        final boolean hasComments;
        final int commentsCount;
        final boolean isRecommended;

        FeedPost(long dialogId, long chatId, int msgId, long groupedId, int dateSec,
                 String channelTitle, String channelUsername, String plainText,
                 @Nullable ArrayList<TLRPC.MessageEntity> entities,
                 CharSequence formattedText, CharSequence compactRichPreview,
                 @Nullable MessageObject primaryMessageObject,
                 @Nullable List<MessageObject> albumMessageObjects,
                 List<MediaItem> mediaItems, AttachmentSummary attachment,
                 List<ReactionPill> reactions, int views, boolean hasComments,
                 int commentsCount, boolean isRecommended) {
            this.dialogId = dialogId;
            this.chatId = chatId;
            this.msgId = msgId;
            this.groupedId = groupedId;
            this.dateSec = dateSec;
            this.channelTitle = channelTitle != null ? channelTitle : "";
            this.channelUsername = channelUsername != null ? channelUsername : "";
            this.plainText = plainText != null ? plainText : "";
            this.compactPreview = ColgramNewsConfig.buildCompactPreviewText(this.plainText);
            this.entities = entities;
            this.formattedText = formattedText != null ? formattedText : "";
            this.compactRichPreview = compactRichPreview != null ? compactRichPreview : this.compactPreview;
            this.primaryMessageObject = primaryMessageObject;
            if (albumMessageObjects != null && !albumMessageObjects.isEmpty()) {
                this.albumMessageObjects = albumMessageObjects;
            } else if (primaryMessageObject != null) {
                this.albumMessageObjects = Collections.singletonList(primaryMessageObject);
            } else {
                this.albumMessageObjects = Collections.emptyList();
            }
            this.mediaItems = mediaItems != null ? mediaItems : Collections.emptyList();
            this.attachment = attachment;
            this.reactions = reactions != null ? new ArrayList<>(reactions) : new ArrayList<>();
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
                    channelTitle, channelUsername, plainText, entities,
                    formattedText, compactRichPreview, primaryMessageObject, albumMessageObjects,
                    mediaItems, attachment, reactions, views, hasComments, commentsCount, rec);
        }

        FeedPost mergeWith(FeedPost other) {
            if (other == null) {
                return this;
            }
            boolean takeOtherText = TextUtils.isEmpty(this.plainText) && !TextUtils.isEmpty(other.plainText);
            String nextPlain = takeOtherText ? other.plainText : this.plainText;
            ArrayList<TLRPC.MessageEntity> nextEntities = takeOtherText ? other.entities : this.entities;
            CharSequence nextFormatted = takeOtherText ? other.formattedText : this.formattedText;
            CharSequence nextCompactRich = takeOtherText ? other.compactRichPreview : this.compactRichPreview;

            List<MediaItem> combinedMedia = new ArrayList<>(this.mediaItems.size() + other.mediaItems.size());
            combinedMedia.addAll(this.mediaItems);
            for (int i = 0; i < other.mediaItems.size(); i++) {
                MediaItem item = other.mediaItems.get(i);
                if (item != null && !containsMediaMessage(combinedMedia, item)) {
                    combinedMedia.add(item);
                }
            }
            List<MessageObject> combinedAlbum = new ArrayList<>(this.albumMessageObjects.size() + other.albumMessageObjects.size());
            combinedAlbum.addAll(this.albumMessageObjects);
            for (int i = 0; i < other.albumMessageObjects.size(); i++) {
                MessageObject mo = other.albumMessageObjects.get(i);
                if (mo != null && !containsMessageObject(combinedAlbum, mo)) {
                    combinedAlbum.add(mo);
                }
            }
            MessageObject nextPrimary = this.primaryMessageObject != null ? this.primaryMessageObject : other.primaryMessageObject;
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
                    channelTitle, channelUsername, nextPlain, nextEntities,
                    nextFormatted, nextCompactRich, nextPrimary, combinedAlbum,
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

        private static boolean containsMessageObject(List<MessageObject> list, MessageObject candidate) {
            int cid = candidate.getId();
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).getId() == cid) {
                    return true;
                }
            }
            return false;
        }
    }

    private boolean hasMainTabs;
    private volatile boolean destroyed;
    private volatile boolean newsVisible;
    private boolean mediaLoadsCancelledOnPause;
    private final Set<BackupImageView> trackedMediaImageViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private volatile boolean dirtyOnResume;
    private long lastResumeRefreshMs;
    private long lastNetworkRefreshMs;
    private long lastTapMs;
    private volatile long floodWaitUntilMs;
    private volatile boolean hasAnyPosts;
    private long observedCacheEpoch;
    private long selectedChannelDialogId;
    private int selectedFolderId = ColgramNewsConfig.FOLDER_ALL;
    private String searchQuery = "";
    private int activeTab = ColgramNewsConfig.TAB_FOR_YOU;
    private boolean compactMode = true;
    private boolean autoTranslateEnabled = false;
    private boolean translateBannerDismissed = false;
    private boolean showChannelStripPref = false;
    private boolean hideMutedChannels = false;
    private boolean showArchivedChannels = false;
    private static final long BOOKMARKS_CHIP_ID = Long.MIN_VALUE + 1L;
    private boolean showBookmarksOnly = false;
    private boolean addedFilterCustom = false;
    private boolean refreshingNetwork;
    private boolean loadingOlderPage;
    private volatile boolean loadingRecommendations;
    private long lastRecRefreshMs;
    private boolean forYouPremiumSearchRunning;
    private int forYouSearchNextRate;
    private int forYouSearchOffsetId;
    private TLRPC.InputPeer forYouSearchOffsetPeer;
    private boolean forYouSearchEndReached;
    private boolean remoteSearchLoading;
    private boolean remoteSearchLoadingMore;
    private String remoteSearchCompletedQuery = "";
    private volatile int remoteSearchGeneration;
    private int remoteSearchGlobalReqId;
    private int remoteSearchPublicReqId;
    private int remoteSearchContactsReqId;
    private int remoteSearchFloodReqId;
    private int remoteSearchGlobalNextRate;
    private int remoteSearchGlobalOffsetId;
    private TLRPC.InputPeer remoteSearchGlobalOffsetPeer;
    private boolean remoteSearchGlobalEndReached;
    private boolean remoteSearchPublicUnavailable;
    private long remoteSearchPaidStarsRequired;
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
    private final AtomicInteger combinedFeedInFlight = new AtomicInteger(0);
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
    private final List<TLRPC.Chat> remoteSearchChannels = new ArrayList<>();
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
    private final Map<Long, Integer> newestMsgIdByDialog = new ConcurrentHashMap<>();
    private final Map<Long, Integer> cachedCountByDialog = new ConcurrentHashMap<>();
    private final Map<Long, TranslatedPayload> translatedByStableId = new ConcurrentHashMap<>();
    private final Set<Long> translatingStableIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<Long> postShowOriginalIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<Long> postForceTranslatedIds = Collections.synchronizedSet(new HashSet<>());
    private final Map<Long, String> detectedLangByStableId = new ConcurrentHashMap<>();
    private final Set<Long> detectingLangIds = Collections.synchronizedSet(new HashSet<>());
    private final Set<Integer> activeReqIds = Collections.synchronizedSet(new HashSet<>());

    private SizeNotifierFrameLayout rootContainer;
    private LinearLayout premiumHeaderContainer;
    private FrameLayout topBarRow;
    private FrameLayout backGlassBtn;
    private GradientDrawable backGlassBg;
    private @Nullable BlurredBackgroundDrawable backGlassBlurBg;
    private ImageView backGlassIcon;
    private FrameLayout slidersGlassBtn;
    private GradientDrawable slidersGlassBg;
    private @Nullable BlurredBackgroundDrawable slidersGlassBlurBg;
    private SlidersIconView slidersIconView;
    private FrameLayout segmentedCapsule;
    private GradientDrawable segmentedCapsuleBg;
    private @Nullable BlurredBackgroundDrawable segmentedCapsuleBlurBg;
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
    private @Nullable BlurredBackgroundDrawable expandGlassBlurBg;
    private ExpandToggleIconView expandIconView;
    private @Nullable BlurredBackgroundWithFadeDrawable headerFadeDrawable;
    private @Nullable BlurredBackgroundDrawable headerFadeInnerBg;
    private @Nullable GlassSourceColor iBlur3SourceColor;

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
    private final @Nullable GlassSourceRenderNode iBlur3SourceGlassFrosted;
    private final @Nullable GlassSourceRenderNode iBlur3SourceGlass;
    private IBlur3Capture iBlur3Capture;
    private final ArrayList<RectF> iBlur3Positions = new ArrayList<>();
    private final RectF iBlur3PositionActionBar = new RectF();
    private final RectF iBlur3PositionMainTabs = new RectF();
    private long lastBlurDrawMs;
    private long lastBlurStateHash;
    private boolean blurDirty = true;
    private boolean blurActiveLastFrame;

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
            iBlur3SourceGlassFrosted = new GlassSourceRenderNode(null);
            iBlur3SourceGlass = new GlassSourceRenderNode(null);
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
        hideMutedChannels = ColgramNewsConfig.isHideMutedChannels(ctx);
        showArchivedChannels = ColgramNewsConfig.isShowArchivedChannels(ctx);
        selectedFolderId = ColgramNewsConfig.getSelectedFolderId(ctx);
        addedChannelIds.clear();
        addedChannelIds.addAll(ColgramNewsConfig.getAddedChannels(ctx));
        addedFilterCustom = ColgramNewsConfig.isAddedFilterCustom(ctx);
        hiddenChannelIds.clear();
        hiddenChannelIds.addAll(ColgramNewsConfig.getHiddenChannels(ctx));
        bookmarkedKeys.clear();
        bookmarkedKeys.addAll(ColgramNewsConfig.getBookmarkedKeys(ctx));
        observedCacheEpoch = ColgramNewsConfig.getCacheEpoch();
    }

    private boolean isSharedFloodWaitActive() {
        long now = SystemClock.elapsedRealtime();
        return floodWaitUntilMs > now || ColgramNewsConfig.isFloodWaitActive(currentAccount, now);
    }

    private void recordSharedFloodWait(int floodSec) {
        if (floodSec <= 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long until = ColgramNewsConfig.recordFloodWait(currentAccount, now, floodSec);
        floodWaitUntilMs = Math.max(floodWaitUntilMs, until);
        batchGeneration.incrementAndGet();
        AndroidUtilities.runOnUIThread(() -> {
            clearBatchWatchdog();
            cancelAllActiveRequests();
            refreshingNetwork = false;
            loadingOlderPage = false;
            loadingRecommendations = false;
            forYouPremiumSearchRunning = false;
            combinedFeedInFlight.set(0);
            updatePullStatusBanner(null, false);
        });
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
        nc.addObserver(this, NotificationCenter.channelRecommendationsLoaded);
        return true;
    }

    @Override
    public void clearViews() {
        clearBatchWatchdog();
        cancelRemoteSearch();
        uiHandler.removeCallbacksAndMessages(null);
        if (segmentSlideAnim != null) {
            segmentSlideAnim.cancel();
            segmentSlideAnim = null;
        }
        iBlur3Capture = null;
        headerFadeDrawable = null;
        headerFadeInnerBg = null;
        backGlassBlurBg = null;
        slidersGlassBlurBg = null;
        segmentedCapsuleBlurBg = null;
        expandGlassBlurBg = null;
        iBlur3SourceColor = null;
        lastBlurDrawMs = 0L;
        lastBlurStateHash = 0L;
        blurDirty = true;
        blurActiveLastFrame = false;
        super.clearViews();
        rootContainer = null;
        premiumHeaderContainer = null;
        topBarRow = null;
        backGlassBtn = null;
        slidersGlassBtn = null;
        segmentedCapsule = null;
        segmentActiveIndicator = null;
        segmentedButtonsRow = null;
        tabForYouBtn = null;
        tabAddedBtn = null;
        expandGlassBtn = null;
        searchBarContainer = null;
        searchEditText = null;
        searchClearBtn = null;
        searchGuideBtn = null;
        channelStripWrapper = null;
        channelStripView = null;
        channelStripAdapter = null;
        pullStatusBar = null;
        listView = null;
        layoutManager = null;
        adapter = null;
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        boolean hasSearchText = !TextUtils.isEmpty(searchQuery)
                || (searchEditText != null && !TextUtils.isEmpty(searchEditText.getText()));
        boolean hasSearchFocus = searchEditText != null && searchEditText.hasFocus();
        if (hasSearchText || hasSearchFocus) {
            if (invoked) {
                clearSearchQuery();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        newsVisible = false;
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
        nc.removeObserver(this, NotificationCenter.channelRecommendationsLoaded);
        cancelAllActiveRequests();
        combinedFeedInFlight.set(0);
        if (segmentSlideAnim != null) {
            segmentSlideAnim.cancel();
            segmentSlideAnim = null;
        }
        joiningChatIds.clear();
        chatCacheById.clear();
        clearOpenHandoffsForAccount(currentAccount);
        if (activeBottomSheet != null) {
            try {
                activeBottomSheet.dismiss();
            } catch (Throwable ignored) {}
            activeBottomSheet = null;
        }
        executor.shutdownNow();
        super.onFragmentDestroy();
    }

    private BackupImageView registerNewsImageView(BackupImageView iv) {
        if (iv != null) {
            if (iv.getImageReceiver() != null) {
                iv.getImageReceiver().setFileLoadingPriority(FileLoader.PRIORITY_NORMAL);
            }
            trackedMediaImageViews.add(iv);
        }
        return iv;
    }

    private void cancelNewsMediaLoads() {
        mediaLoadsCancelledOnPause = true;
        for (BackupImageView iv : trackedMediaImageViews) {
            if (iv != null && iv.getImageReceiver() != null) {
                iv.getImageReceiver().cancelLoadImage();
            }
        }
        cancelVisibleTreeImages(listView);
        cancelVisibleTreeImages(channelStripView);
    }

    private static void cancelVisibleTreeImages(@Nullable ViewGroup group) {
        if (group == null) {
            return;
        }
        for (int i = 0, count = group.getChildCount(); i < count; i++) {
            View child = group.getChildAt(i);
            if (child instanceof BackupImageView) {
                BackupImageView biv = (BackupImageView) child;
                if (biv.getImageReceiver() != null) {
                    biv.getImageReceiver().cancelLoadImage();
                }
            } else if (child instanceof ViewGroup) {
                cancelVisibleTreeImages((ViewGroup) child);
            }
        }
    }

    private void cancelAllActiveRequests() {
        try {
            ConnectionsManager.getInstance(currentAccount).cancelRequestsForGuid(classGuid);
        } catch (Throwable ignored) {}
        synchronized (activeReqIds) {
            activeReqIds.clear();
        }
        remoteSearchGlobalReqId = 0;
        remoteSearchPublicReqId = 0;
        remoteSearchContactsReqId = 0;
        remoteSearchFloodReqId = 0;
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
        if (!newsVisible) {
            if (id == NotificationCenter.dialogsNeedReload
                    || id == NotificationCenter.didReceiveNewMessages
                    || id == NotificationCenter.messagesDidLoad
                    || id == NotificationCenter.didUpdateConnectionState
                    || id == NotificationCenter.channelRecommendationsLoaded) {
                dirtyOnResume = true;
            }
            return;
        }
        if (id == NotificationCenter.channelRecommendationsLoaded) {
            if (args != null && args.length >= 1 && args[0] instanceof Long && ((Long) args[0]) == 0L) {
                ingestCachedChannelRecommendationsIfReady();
            }
            return;
        }
        if (id == NotificationCenter.dialogsNeedReload) {
            long now = SystemClock.elapsedRealtime();
            if ((allPosts.isEmpty() || channels.isEmpty()) && (now - lastResumeRefreshMs) >= RESUME_REFRESH_DEBOUNCE_MS) {
                lastResumeRefreshMs = now;
                loadFromCacheAndMaybeRefresh(true);
            } else {
                dirtyOnResume = true;
            }
        } else if (id == NotificationCenter.didReceiveNewMessages && args != null && args.length >= 2) {
            if (args[0] instanceof Long && args[1] instanceof ArrayList) {
                long did = (Long) args[0];
                if (did < 0 && hasChannelDialog(did)) {
                    @SuppressWarnings("unchecked")
                    ArrayList<MessageObject> incoming = (ArrayList<MessageObject>) args[1];
                    insertLiveMessagesIncrementally(did, incoming);
                }
            }
        } else if (id == NotificationCenter.messagesDidLoad && args != null && args.length >= 3) {
            if (args[0] instanceof Long && args[2] instanceof ArrayList) {
                long did = (Long) args[0];
                if (did < 0 && hasChannelDialog(did)) {
                    @SuppressWarnings("unchecked")
                    ArrayList<MessageObject> loaded = (ArrayList<MessageObject>) args[2];
                    insertLiveMessagesIncrementally(did, loaded);
                }
            }
        } else if (id == NotificationCenter.didUpdateConnectionState) {
            int state = ConnectionsManager.getInstance(currentAccount).getConnectionState();
            if (ColgramNewsConfig.isConnectionReadyForSync(state) && !isSharedFloodWaitActive()) {
                if (pendingRefreshOnConnect || allPosts.isEmpty()) {
                    pendingRefreshOnConnect = false;
                    if (channels.isEmpty()) {
                        loadFromCacheAndMaybeRefresh(true);
                    } else {
                        refreshFromNetwork(false);
                    }
                }
                if (activeTab == ColgramNewsConfig.TAB_FOR_YOU
                        && recommendedPosts.isEmpty() && !loadingRecommendations) {
                    fetchRecommendedChannelsAndPosts(false);
                }
                if (ColgramNewsConfig.shouldTriggerRemoteSearch(searchQuery)
                        && !searchQuery.equals(remoteSearchCompletedQuery)
                        && !remoteSearchLoading) {
                    scheduleRemoteSearch(searchQuery, true);
                }
            }
        }
    }

    /** Tier 0: Zero-SQLite live incremental insert directly from NotificationCenter RAM MessageObjects. */
    private void insertLiveMessagesIncrementally(long dialogId, @Nullable ArrayList<MessageObject> messageObjects) {
        if (destroyed || messageObjects == null || messageObjects.isEmpty()) {
            return;
        }
        ChannelInfo ch = findChannelByDialogId(dialogId);
        if (ch == null) {
            return;
        }
        final List<MessageObject> copy = new ArrayList<>(Math.min(messageObjects.size(), 20));
        for (int i = 0; i < messageObjects.size() && copy.size() < 20; i++) {
            MessageObject mo = messageObjects.get(i);
            if (mo != null && mo.messageOwner != null && !(mo.messageOwner instanceof TLRPC.TL_messageService)) {
                copy.add(mo);
            }
        }
        if (copy.isEmpty()) {
            return;
        }
        safeExecute(() -> {
            List<FeedPost> converted = new ArrayList<>(copy.size());
            for (int i = 0; i < copy.size(); i++) {
                MessageObject mo = copy.get(i);
                FeedPost fp = toFeedPost(currentAccount, ch, mo.messageOwner, mo, false);
                if (fp != null) {
                    converted.add(fp);
                }
            }
            if (converted.isEmpty() || destroyed) {
                return;
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) {
                    return;
                }
                List<FeedPost> merged = mergeAndSortPosts(allPosts, converted);
                allPosts.clear();
                allPosts.addAll(merged);
                rebuildOldestCursors();
                applyChannelFilterAndNotify();
                updateSubtitle();
            });
        });
    }

    @Nullable
    private ChannelInfo findChannelByDialogId(long dialogId) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).dialogId == dialogId) {
                return channels.get(i);
            }
        }
        return null;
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
    public GlassSourceRenderNode getGlassSource() {
        return iBlur3SourceGlass;
    }

    private void blur3_InvalidateBlur() {
        blurDirty = true;
        if (SharedConfig.chatBlurEnabled() && rootContainer != null) {
            rootContainer.invalidate();
        }
    }

    private long computeBlurStateHash(int width, int height, int bgColor) {
        long h = 17L;
        h = 31L * h + width;
        h = 31L * h + height;
        h = 31L * h + bgColor;
        h = 31L * h + (hasMainTabs ? 1L : 0L);
        h = 31L * h + computeHeaderBlockHeight();
        h = 31L * h + (isChannelStripShown() ? 1L : 0L);
        if (channelStripWrapper != null) {
            h = 31L * h + channelStripWrapper.getMeasuredHeight();
            h = 31L * h + Float.floatToIntBits(channelStripWrapper.getTranslationY());
        }
        if (listView != null) {
            h = 31L * h + listView.getChildCount();
            h = 31L * h + listView.computeVerticalScrollOffset();
            h = 31L * h + Float.floatToIntBits(listView.getTranslationY());
            if (listView.getChildCount() > 0) {
                View first = listView.getChildAt(0);
                h = 31L * h + listView.getChildAdapterPosition(first);
                h = 31L * h + first.getTop();
                h = 31L * h + Math.round(first.getTranslationY());
            }
        }
        if (adapter != null) {
            h = 31L * h + adapter.getItemCount();
        }
        return h;
    }

    private void blur3_InvalidateBlurNow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || !SharedConfig.chatBlurEnabled()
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
        newsVisible = true;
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
                    final boolean blurEnabled = SharedConfig.chatBlurEnabled();
                    final int width = getMeasuredWidth();
                    final int height = getMeasuredHeight();
                    final int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider);
                    if (!blurEnabled) {
                        if (blurActiveLastFrame && width > 0 && height > 0) {
                            blurActiveLastFrame = false;
                            blurDirty = false;
                            lastBlurStateHash = 0L;
                            if (iBlur3SourceGlassFrosted != null && !iBlur3SourceGlassFrosted.inRecording()) {
                                final Canvas c = iBlur3SourceGlassFrosted.beginRecording(width, height);
                                c.drawColor(bgColor);
                                iBlur3SourceGlassFrosted.endRecording();
                            }
                            if (iBlur3SourceGlass != null && !iBlur3SourceGlass.inRecording()) {
                                final Canvas c = iBlur3SourceGlass.beginRecording(width, height);
                                c.drawColor(bgColor);
                                iBlur3SourceGlass.endRecording();
                            }
                        }
                    } else if (width > 0 && height > 0) {
                        final long stateHash = computeBlurStateHash(width, height, bgColor);
                        final boolean stateChanged = blurDirty || !blurActiveLastFrame || stateHash != lastBlurStateHash;
                        if (stateChanged) {
                            final Context blurCtx = getContext();
                            final long minIntervalMs = Math.max(16L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(blurCtx));
                            final long nowMs = SystemClock.uptimeMillis();
                            final long elapsedMs = nowMs - lastBlurDrawMs;
                            if (!blurActiveLastFrame || elapsedMs >= minIntervalMs) {
                                lastBlurDrawMs = nowMs;
                                blurActiveLastFrame = true;
                                blurDirty = false;
                                lastBlurStateHash = stateHash;
                                blur3_InvalidateBlurNow();
                                // COLGRAM_CG64_CRYOCORE_NEWS_BLUR_GATE = 1
                                final boolean frostedVisible = premiumHeaderContainer != null
                                        && premiumHeaderContainer.getVisibility() == View.VISIBLE
                                        && headerFadeDrawable != null;
                                if (frostedVisible && iBlur3SourceGlassFrosted != null && !iBlur3SourceGlassFrosted.inRecording()) {
                                    final Canvas c = iBlur3SourceGlassFrosted.beginRecording(width, height);
                                    c.drawColor(bgColor);
                                    scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_FROSTED_GLASS);
                                    iBlur3SourceGlassFrosted.endRecording();
                                }
                                final boolean glassVisible = (backGlassBtn != null && backGlassBtn.getVisibility() == View.VISIBLE)
                                        || (slidersGlassBtn != null && slidersGlassBtn.getVisibility() == View.VISIBLE)
                                        || (segmentedCapsule != null && segmentedCapsule.getVisibility() == View.VISIBLE)
                                        || (expandGlassBtn != null && expandGlassBtn.getVisibility() == View.VISIBLE);
                                if (glassVisible && iBlur3SourceGlass != null && !iBlur3SourceGlass.inRecording()) {
                                    final Canvas c = iBlur3SourceGlass.beginRecording(width, height);
                                    c.drawColor(bgColor);
                                    scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);
                                    iBlur3SourceGlass.endRecording();
                                }
                            } else {
                                postInvalidateDelayed(Math.max(1L, minIntervalMs - elapsedMs));
                            }
                        }
                    }
                }
                super.dispatchDraw(canvas);
            }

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
                if (dy > 0 && !visiblePosts.isEmpty()) {
                    int lastVisible = layoutManager.findLastVisibleItemPosition();
                    if (lastVisible >= Math.max(0, adapter.getItemCount() - 8)) {
                        if (TextUtils.isEmpty(searchQuery)) {
                            if (!loadingOlderPage && !refreshingNetwork) {
                                loadOlderPageFromNetwork();
                            }
                            if (activeTab == ColgramNewsConfig.TAB_FOR_YOU
                                    && UserConfig.getInstance(currentAccount).isPremium()
                                    && !forYouPremiumSearchRunning && !forYouSearchEndReached) {
                                fetchForYouPremiumPostsPage(false);
                            }
                        } else if (!remoteSearchLoading && !remoteSearchLoadingMore && !remoteSearchGlobalEndReached) {
                            loadMoreRemoteSearchResults();
                        }
                    }
                }
                if (autoTranslateEnabled) {
                    translateVisibleForeignPostsIfNeeded();
                } else if (!translateBannerDismissed) {
                    scheduleLanguageDetectionForVisiblePosts();
                }
            }
        });
        listView.setOnItemClickListener((view, position) -> {
            if (destroyed || isFinishing()) {
                return;
            }
            if (visiblePosts.isEmpty() && remoteSearchChannels.isEmpty()) {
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
            /* Authentic 1:1 Telegram Premium News behavior: tap jumps directly to post in ChatActivity */
            openChannelPost(post);
        });
        listView.setOnItemLongClickListener((view, position) -> {
            if (destroyed || isFinishing()) {
                return false;
            }
            FeedPost post = adapter.getPostAtAdapterPosition(position);
            if (post == null) {
                return false;
            }
            showPostItemOptions(post, view);
            return true;
        });
        rootContainer.addView(listView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        iBlur3Capture = new ViewGroupPartRenderer(listView, rootContainer, listView::drawChild);

        /* Real Liquid Glass Blur3 Factories (API 31+, graceful GradientDrawable fallback below API 31) */
        iBlur3SourceColor = new GlassSourceColor();
        iBlur3SourceColor.setColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
        final ViewPositionWatcher viewPositionWatcher = new ViewPositionWatcher(rootContainer);
        BlurredBackgroundDrawableViewFactory iBlur3FactoryGlass = null;
        BlurredBackgroundDrawableViewFactory iBlur3FactoryFade = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && iBlur3SourceGlass != null) {
            iBlur3FactoryGlass = new BlurredBackgroundDrawableViewFactory(iBlur3SourceGlass);
            iBlur3FactoryGlass.setSourceRootView(viewPositionWatcher, rootContainer);
            iBlur3FactoryGlass.setLiquidGlassEffectAllowed(LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));

            iBlur3FactoryFade = new BlurredBackgroundDrawableViewFactory(
                    iBlur3SourceGlassFrosted != null ? iBlur3SourceGlassFrosted : iBlur3SourceColor);
            iBlur3FactoryFade.setSourceRootView(viewPositionWatcher, rootContainer);
        }

        /* =====================================================================
           1:1 Telegram Premium Floating Liquid Glass Header (Top Bar + Clean Search Pill)
           ===================================================================== */
        premiumHeaderContainer = new LinearLayout(context);
        premiumHeaderContainer.setOrientation(LinearLayout.VERTICAL);
        premiumHeaderContainer.setClickable(true);
        if (iBlur3FactoryFade != null) {
            headerFadeInnerBg = iBlur3FactoryFade.create(premiumHeaderContainer, null);
            headerFadeDrawable = new BlurredBackgroundWithFadeDrawable(headerFadeInnerBg);
            headerFadeDrawable.setFadeHeight(dp(24), true);
            premiumHeaderContainer.setBackground(headerFadeDrawable);
        }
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
            if (iBlur3FactoryGlass != null) {
                backGlassBlurBg = iBlur3FactoryGlass.create(backGlassBtn, BlurredBackgroundProviderImpl.topPanel(resourceProvider));
                backGlassBlurBg.setRadius(dp(topBtnSizeDp / 2f));
                backGlassBtn.setBackground(backGlassBlurBg);
            } else {
                backGlassBtn.setBackground(backGlassBg);
            }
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
        if (iBlur3FactoryGlass != null) {
            slidersGlassBlurBg = iBlur3FactoryGlass.create(slidersGlassBtn, BlurredBackgroundProviderImpl.topPanel(resourceProvider));
            slidersGlassBlurBg.setRadius(dp(topBtnSizeDp / 2f));
            slidersGlassBtn.setBackground(slidersGlassBlurBg);
        } else {
            slidersGlassBtn.setBackground(slidersGlassBg);
        }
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
        if (iBlur3FactoryGlass != null) {
            segmentedCapsuleBlurBg = iBlur3FactoryGlass.create(segmentedCapsule, BlurredBackgroundProviderImpl.topPanel(resourceProvider));
            segmentedCapsuleBlurBg.setRadius(dp(20));
            segmentedCapsule.setBackground(segmentedCapsuleBlurBg);
        } else {
            segmentedCapsule.setBackground(segmentedCapsuleBg);
        }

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
        if (iBlur3FactoryGlass != null) {
            expandGlassBlurBg = iBlur3FactoryGlass.create(expandGlassBtn, BlurredBackgroundProviderImpl.topPanel(resourceProvider));
            expandGlassBlurBg.setRadius(dp(topBtnSizeDp / 2f));
            expandGlassBtn.setBackground(expandGlassBlurBg);
        } else {
            expandGlassBtn.setBackground(expandGlassBg);
        }
        expandGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        expandGlassBtn.setContentDescription(ru ? "Компактный или развёрнутый вид" : "Compact or expanded mode");
        expandIconView = new ExpandToggleIconView(context);
        expandIconView.setExpandedMode(!compactMode);
        expandGlassBtn.addView(expandIconView, LayoutHelper.createFrame(22, 22, Gravity.CENTER));
        expandGlassBtn.setOnClickListener(v -> toggleCompactMode());

        if (!hasMainTabs) {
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

        /* Clean 1:1 Telegram Premium Rounded Search Pill (zero extra icons inside search bar!) */
        searchBarContainer = new LinearLayout(context);
        searchBarContainer.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_search");
        searchBarContainer.setOrientation(LinearLayout.HORIZONTAL);
        searchBarContainer.setGravity(Gravity.CENTER_VERTICAL);
        searchBarContainer.setPadding(dp(12), 0, dp(8), 0);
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
                if (!next.equals(searchQuery)) {
                    searchQuery = next;
                    if (TextUtils.isEmpty(searchQuery)) {
                        cancelRemoteSearch();
                        remoteSearchPosts.clear();
                        remoteSearchChannels.clear();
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
            if (position < 0 || position > channels.size() + 1) {
                return;
            }
            if (position == 1) {
                showBookmarksOnly = !showBookmarksOnly;
                if (showBookmarksOnly) {
                    selectedChannelDialogId = 0L;
                }
                ColgramMenuChrome.Motion.animatePillStateChange(view, showBookmarksOnly);
                rebuildChannelChips();
                applyChannelFilterAndNotify();
                updateSubtitle();
                if (listView != null) {
                    listView.scrollToPosition(0);
                }
                return;
            }
            if (position == 0) {
                boolean wasFiltered = showBookmarksOnly || selectedChannelDialogId != 0L;
                showBookmarksOnly = false;
                selectedChannelDialogId = 0L;
                if (wasFiltered) {
                    ColgramMenuChrome.Motion.animatePillStateChange(view, true);
                    rebuildChannelChips();
                    applyChannelFilterAndNotify();
                    updateSubtitle();
                    if (listView != null) {
                        listView.scrollToPosition(0);
                    }
                }
                return;
            }
            long clickedDialogId = channels.get(position - 2).dialogId;
            boolean clearedBookmarks = showBookmarksOnly;
            showBookmarksOnly = false;
            long nextSelected = (!clearedBookmarks && clickedDialogId == selectedChannelDialogId)
                    ? 0L : clickedDialogId;
            if (clearedBookmarks || nextSelected != selectedChannelDialogId) {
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
                    loadFromCacheAndMaybeRefresh(true);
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

        actionBar.setDrawBlurBackground((canvas, y, rectTmp, blurScrimPaint) -> {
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
        });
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
            rebuildChannelChips();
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

    private void setSearchQueryText(String query) {
        if (searchEditText != null && query != null) {
            searchEditText.setText(query);
            searchEditText.setSelection(query.length());
            scheduleRemoteSearch(query, true);
        }
    }

    private void clearSearchQuery() {
        cancelRemoteSearch();
        remoteSearchPosts.clear();
        remoteSearchChannels.clear();
        remoteSearchCompletedQuery = "";
        remoteSearchPaidStarsRequired = 0L;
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

    /* =========================================================================
       Bulletproof Safe Full-Chat Cache & Zero-Poison Open / Comments / Share / Media
       ========================================================================= */

    private static boolean isSafeFullChat(@Nullable TLRPC.Chat chat) {
        if (chat == null || chat.id <= 0L) {
            return false;
        }
        return ColgramNewsConfig.isSafeChannelForCacheOrOpen(
                false, chat.min, chat instanceof TLRPC.TL_channelForbidden,
                ChatObject.isChannel(chat), chat.access_hash);
    }

    private static void stripUnsafeChatsInPlace(@Nullable ArrayList<TLRPC.Chat> chats) {
        if (chats == null || chats.isEmpty()) {
            return;
        }
        for (int i = chats.size() - 1; i >= 0; i--) {
            if (!isSafeFullChat(chats.get(i))) {
                chats.remove(i);
            }
        }
    }

    private void cacheChat(@Nullable TLRPC.Chat chat) {
        if (chat == null || chat.id <= 0L || chat instanceof TLRPC.TL_channelForbidden) {
            return;
        }
        TLRPC.Chat existing = chatCacheById.get(chat.id);
        boolean replace = ColgramNewsConfig.shouldReplaceCachedChat(
                existing == null,
                existing != null && existing.min,
                existing instanceof TLRPC.TL_channelForbidden,
                existing != null ? existing.access_hash : 0L,
                chat.min,
                false,
                chat.access_hash);
        if (replace) {
            chatCacheById.put(chat.id, chat);
        }
    }

    @Nullable
    private TLRPC.Chat resolveChatForDisplay(long chatId) {
        if (chatId <= 0L) {
            return null;
        }
        TLRPC.Chat memChat = MessagesController.getInstance(currentAccount).getChat(chatId);
        if (isSafeFullChat(memChat)) {
            cacheChat(memChat);
            return memChat;
        }
        TLRPC.Chat cached = chatCacheById.get(chatId);
        if (isSafeFullChat(cached)) {
            return cached;
        }
        return memChat != null ? memChat : cached;
    }

    @Nullable
    private TLRPC.Chat resolveChatForOpen(FeedPost post) {
        if (post == null || post.chatId <= 0L) {
            return null;
        }
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat memChat = mc.getChat(post.chatId);
        TLRPC.Chat cached = chatCacheById.get(post.chatId);
        if (isSafeFullChat(memChat)) {
            cacheChat(memChat);
            return memChat;
        }
        if (isSafeFullChat(cached)) {
            return cached;
        }
        return null;
    }

    private boolean ensureChatPersistedForOpen(@Nullable TLRPC.Chat chat) {
        if (!isSafeFullChat(chat)) {
            return false;
        }
        cacheChat(chat);
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            mc.putChat(chat, false);
            ArrayList<TLRPC.Chat> single = new ArrayList<>(1);
            single.add(chat);
            MessagesStorage.getInstance(currentAccount).putUsersAndChats(null, single, true, true);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static final int MAX_PERSISTED_NEWS_KEYS = 8192;
    private final java.util.LinkedHashMap<Long, Boolean> persistedNewsMessageKeys = new java.util.LinkedHashMap<Long, Boolean>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<Long, Boolean> eldest) {
            return size() > MAX_PERSISTED_NEWS_KEYS;
        }
    };

    private static long packNewsMessageKey(long dialogId, int msgId) {
        return ((dialogId & 0xFFFFFFFFFL) << 28) | (msgId & 0x0FFFFFFFL);
    }

    public static final class OpenHandoff {
        public final int account;
        public final long chatId;
        public final int msgId;
        public final @Nullable TLRPC.Chat chat;
        public final @Nullable MessageObject previewMessage;
        final long createdUptimeMs;

        OpenHandoff(int account, long chatId, int msgId, @Nullable TLRPC.Chat chat, @Nullable MessageObject previewMessage, long createdUptimeMs) {
            this.account = account;
            this.chatId = chatId;
            this.msgId = msgId;
            this.chat = chat;
            this.previewMessage = previewMessage;
            this.createdUptimeMs = createdUptimeMs;
        }
    }

    private static final int MAX_OPEN_HANDOFFS = 4;
    private static final long OPEN_HANDOFF_TTL_MS = 10_000L;
    private static final java.util.LinkedHashMap<Long, OpenHandoff> OPEN_HANDOFFS = new java.util.LinkedHashMap<Long, OpenHandoff>(8, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<Long, OpenHandoff> eldest) {
            return size() > MAX_OPEN_HANDOFFS;
        }
    };

    private static long packHandoffKey(int account, long chatId) {
        return ((account & 0x7L) << 60) | (chatId & 0x0FFFFFFFFFFFFFFFL);
    }

    private static void putOpenHandoff(int account, long chatId, int msgId, @Nullable TLRPC.Chat chat, @Nullable MessageObject previewMessage) {
        if (chatId <= 0L || (chat == null && previewMessage == null)) {
            return;
        }
        long key = packHandoffKey(account, chatId);
        OpenHandoff entry = new OpenHandoff(account, chatId, msgId, chat, previewMessage, SystemClock.uptimeMillis());
        synchronized (OPEN_HANDOFFS) {
            OPEN_HANDOFFS.put(key, entry);
        }
    }

    @Nullable
    public static OpenHandoff consumeOpenHandoff(int account, long chatId) {
        if (chatId <= 0L) {
            return null;
        }
        long key = packHandoffKey(account, chatId);
        OpenHandoff entry;
        synchronized (OPEN_HANDOFFS) {
            entry = OPEN_HANDOFFS.remove(key);
        }
        if (entry == null) {
            return null;
        }
        long ageMs = SystemClock.uptimeMillis() - entry.createdUptimeMs;
        if (ageMs < 0L || ageMs > OPEN_HANDOFF_TTL_MS) {
            return null;
        }
        return entry;
    }

    private static void clearOpenHandoffsForAccount(int account) {
        synchronized (OPEN_HANDOFFS) {
            java.util.Iterator<java.util.Map.Entry<Long, OpenHandoff>> it = OPEN_HANDOFFS.entrySet().iterator();
            while (it.hasNext()) {
                OpenHandoff h = it.next().getValue();
                if (h == null || h.account == account) {
                    it.remove();
                }
            }
        }
    }

    private void persistChannelBatchToStorage(MessagesController mc, long dialogId, @Nullable TLRPC.messages_Messages res) {
        // colgram-cg46-news-persist-batch
        if (mc == null || res == null || res.messages == null || res.messages.isEmpty() || dialogId == 0L) {
            return;
        }
        TLRPC.TL_messages_messages persistRes = new TLRPC.TL_messages_messages();
        synchronized (persistedNewsMessageKeys) {
            for (int i = 0, n = res.messages.size(); i < n; i++) {
                TLRPC.Message m = res.messages.get(i);
                if (m == null || m.id <= 0 || m instanceof TLRPC.TL_messageEmpty) {
                    continue;
                }
                boolean canTrack = dialogId > -(1L << 35) && dialogId < (1L << 35) && m.id < (1 << 28);
                if (!canTrack || persistedNewsMessageKeys.put(packNewsMessageKey(dialogId, m.id), Boolean.TRUE) == null) {
                    persistRes.messages.add(m);
                }
            }
        }
        if (persistRes.messages.isEmpty()) {
            return;
        }
        if (res.users != null) {
            persistRes.users.addAll(res.users);
        }
        if (res.chats != null) {
            for (int i = 0, n = res.chats.size(); i < n; i++) {
                TLRPC.Chat c = res.chats.get(i);
                if (isSafeFullChat(c)) {
                    persistRes.chats.add(c);
                }
            }
        }
        long channelId = -dialogId;
        TLRPC.Chat memChat = mc.getChat(channelId);
        if (isSafeFullChat(memChat) && !persistRes.chats.contains(memChat)) {
            persistRes.chats.add(memChat);
        }
        MessagesStorage.getInstance(currentAccount).putMessages(persistRes, dialogId, -1, 0, false, 0, 0);
    }

    private void launchChannelChatActivity(long chatId, int msgId) {
        launchChannelChatActivity(chatId, msgId, null, null);
    }

    private void launchChannelChatActivity(long chatId, int msgId, @Nullable MessageObject msgObj) {
        launchChannelChatActivity(chatId, msgId, msgObj, null);
    }

    private void launchChannelChatActivity(long chatId, int msgId, @Nullable MessageObject msgObj, @Nullable FeedPost post) {
        if (destroyed || isFinishing() || chatId <= 0L) {
            return;
        }
        saveCurrentScrollPosition();
        Bundle args = new Bundle();
        args.putLong("chat_id", chatId);
        if (msgId > 0) {
            args.putInt("message_id", msgId);
        }
        args.putBoolean("colgram_from_news_feed", true);
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat memChat = mc.getChat(chatId);
        TLRPC.Chat dispChat = resolveChatForDisplay(chatId);
        String uname = post != null ? post.channelUsername : null;
        if (TextUtils.isEmpty(uname) && dispChat != null && !TextUtils.isEmpty(dispChat.username)) {
            uname = dispChat.username;
        }
        if (!TextUtils.isEmpty(uname)) {
            String cleanUname = uname.startsWith("@") ? uname.substring(1).trim() : uname.trim();
            if (!TextUtils.isEmpty(cleanUname)) {
                args.putString("colgram_channel_username", cleanUname);
            }
        }
        String title = post != null ? post.channelTitle : null;
        if (TextUtils.isEmpty(title) && dispChat != null && !TextUtils.isEmpty(dispChat.title)) {
            title = dispChat.title;
        }
        if (!TextUtils.isEmpty(title)) {
            args.putString("colgram_channel_title", title);
        }
        if (isSafeFullChat(memChat) && !mc.checkCanOpenChat(args, this, msgObj)) {
            return;
        }
        TLRPC.Chat handoffChat = (dispChat != null && dispChat.id == chatId) ? dispChat : memChat;
        putOpenHandoff(currentAccount, chatId, msgId, handoffChat, msgObj);
        if (msgObj != null) {
            presentFragment(DialogsActivity.highlightFoundQuote(new ChatActivity(args), msgObj));
        } else {
            presentFragment(new ChatActivity(args));
        }
    }

    private void openChannelPost(FeedPost post) {
        // colgram-cg46-news-instant-open
        if (post == null || destroyed || isFinishing() || post.chatId <= 0L) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastTapMs < 280L) {
            return;
        }
        lastTapMs = now;

        /* Cancel all active background News RPCs and media loads immediately so ChatActivity gets uncontested Main-DC & FileLoader bandwidth */
        batchGeneration.incrementAndGet();
        clearBatchWatchdog();
        cancelAllActiveRequests();
        cancelNewsMediaLoads();
        refreshingNetwork = false;
        loadingOlderPage = false;
        loadingRecommendations = false;
        forYouPremiumSearchRunning = false;
        combinedFeedInFlight.set(0);

        TLRPC.Chat chat = resolveChatForOpen(post);
        if (isSafeFullChat(chat)) {
            ensureChatPersistedForOpen(chat);
        }
        launchChannelChatActivity(post.chatId, post.msgId, post.primaryMessageObject, post);
    }

    private void openChannelPostViaGetChannelsOrStorage(FeedPost post, int rpcFlags) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        TLRPC.Chat rawChat = resolveChatForDisplay(post.chatId);
        if (!isSharedFloodWaitActive() && rawChat != null && rawChat.access_hash != 0L
                && !(rawChat instanceof TLRPC.TL_channelForbidden)) {
            TLRPC.TL_channels_getChannels req = new TLRPC.TL_channels_getChannels();
            TLRPC.TL_inputChannel ic = new TLRPC.TL_inputChannel();
            ic.channel_id = post.chatId;
            ic.access_hash = rawChat.access_hash;
            req.id.add(ic);
            final int[] reqIdHolder = new int[1];
            int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
                activeReqIds.remove(reqIdHolder[0]);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || isFinishing()) {
                        return;
                    }
                    if (error == null && response instanceof TLRPC.messages_Chats) {
                        TLRPC.messages_Chats res = (TLRPC.messages_Chats) response;
                        stripUnsafeChatsInPlace(res.chats);
                        if (res.chats != null && !res.chats.isEmpty()) {
                            MessagesController mc = MessagesController.getInstance(currentAccount);
                            mc.putChats(res.chats, false);
                            MessagesStorage.getInstance(currentAccount).putUsersAndChats(null, res.chats, true, true);
                            for (int i = 0; i < res.chats.size(); i++) {
                                cacheChat(res.chats.get(i));
                            }
                            launchChannelChatActivity(post.chatId, post.msgId, post.primaryMessageObject);
                            return;
                        }
                    }
                    openChannelPostFromStorageFallback(post);
                });
            }, rpcFlags);
            reqIdHolder[0] = reqId;
            if (reqId != 0) {
                activeReqIds.add(reqId);
            }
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
                // colgram-cg83-no-storagequeue-self-deadlock
                dbChat = storage.getChat(post.chatId);
            } catch (Throwable ignored) {}
            final TLRPC.Chat found = dbChat;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || isFinishing()) {
                    return;
                }
                if (isSafeFullChat(found)) {
                    cacheChat(found);
                    try {
                        /* SQLite-loaded chat MUST pass fromCache = true so newer RAM Chat is never overwritten */
                        MessagesController.getInstance(currentAccount).putChat(found, true);
                    } catch (Throwable ignored) {}
                }
                launchChannelChatActivity(post.chatId, post.msgId, post.primaryMessageObject);
            });
        });
    }

    private void openPostComments(FeedPost post) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        if (!post.hasComments || post.msgId <= 0) {
            openChannelPost(post);
            return;
        }
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.Chat origChat = resolveChatForOpen(post);
        TLRPC.InputPeer peer = resolveChannelInputPeer(mc, post.dialogId, post.chatId,
                origChat != null ? origChat.access_hash : 0L);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            openChannelPost(post);
            return;
        }
        TLRPC.TL_messages_getDiscussionMessage req = new TLRPC.TL_messages_getDiscussionMessage();
        req.peer = peer;
        req.msg_id = post.msgId;
        final int[] reqIdHolder = new int[1];
        int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            activeReqIds.remove(reqIdHolder[0]);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || isFinishing()) {
                    return;
                }
                if (error == null && response instanceof TLRPC.TL_messages_discussionMessage) {
                    TLRPC.TL_messages_discussionMessage dm = (TLRPC.TL_messages_discussionMessage) response;
                    stripUnsafeChatsInPlace(dm.chats);
                    if (dm.users != null && !dm.users.isEmpty()) {
                        mc.putUsers(dm.users, false);
                    }
                    if (dm.chats != null && !dm.chats.isEmpty()) {
                        mc.putChats(dm.chats, false);
                        for (int i = 0; i < dm.chats.size(); i++) {
                            cacheChat(dm.chats.get(i));
                        }
                    }
                    ArrayList<MessageObject> threadList = new ArrayList<>();
                    if (dm.messages != null) {
                        for (int i = 0; i < dm.messages.size(); i++) {
                            TLRPC.Message m = dm.messages.get(i);
                            if (m == null || m instanceof TLRPC.TL_messageEmpty) {
                                continue;
                            }
                            m.isThreadMessage = true;
                            threadList.add(new MessageObject(currentAccount, m, true, true));
                        }
                    }
                    if (!threadList.isEmpty()) {
                        long discDialogId = threadList.get(0).getDialogId();
                        if (discDialogId < 0) {
                            saveCurrentScrollPosition();
                            Bundle args = new Bundle();
                            args.putLong("chat_id", -discDialogId);
                            args.putInt("message_id", Math.max(1, dm.read_inbox_max_id));
                            args.putInt("unread_count", dm.unread_count);
                            ChatActivity chatActivity = new ChatActivity(args);
                            chatActivity.setThreadMessages(
                                    threadList, origChat != null ? origChat : mc.getChat(post.chatId),
                                    post.msgId, dm.read_inbox_max_id, dm.read_outbox_max_id, null);
                            presentFragment(chatActivity);
                            return;
                        }
                    }
                }
                openChannelPost(post);
            });
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        reqIdHolder[0] = reqId;
        if (reqId != 0) {
            activeReqIds.add(reqId);
        }
    }

    private void sharePostNatively(FeedPost post) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        String link = (!TextUtils.isEmpty(post.channelUsername) && post.msgId > 0)
                ? ("https://t.me/" + post.channelUsername + "/" + post.msgId) : null;
        if (post.primaryMessageObject != null) {
            try {
                ShareAlert alert = ShareAlert.createShareAlert(
                        act, post.primaryMessageObject, post.plainText, true, link, false);
                showDialog(alert);
                return;
            } catch (Throwable ignored) {}
        }
        shareOrCopyPostLink(post);
    }

    private void openPostMediaViewer(FeedPost post, int startIndex) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        ArrayList<MessageObject> mediaMessages = new ArrayList<>();
        for (int i = 0; i < post.albumMessageObjects.size(); i++) {
            MessageObject mo = post.albumMessageObjects.get(i);
            if (mo != null && mo.messageOwner != null && mo.messageOwner.media != null
                    && !(mo.messageOwner.media instanceof TLRPC.TL_messageMediaEmpty)) {
                mediaMessages.add(mo);
            }
        }
        if (mediaMessages.isEmpty() && post.primaryMessageObject != null) {
            mediaMessages.add(post.primaryMessageObject);
        }
        if (mediaMessages.isEmpty()) {
            openChannelPost(post);
            return;
        }
        int clampedIdx = Math.max(0, Math.min(startIndex, mediaMessages.size() - 1));
        try {
            PhotoViewer viewer = PhotoViewer.getInstance();
            viewer.setParentActivity(ColgramNewsFeedActivity.this, resourceProvider);
            if (viewer.openPhoto(mediaMessages, clampedIdx, post.dialogId, 0L, 0L,
                    new PhotoViewer.EmptyPhotoViewerProvider())) {
                return;
            }
        } catch (Throwable ignored) {}
        openChannelPost(post);
    }

    private void togglePostReaction(FeedPost post, int pillIndex) {
        if (post == null || destroyed || isFinishing()
                || pillIndex < 0 || pillIndex >= post.reactions.size()) {
            return;
        }
        ReactionPill tapped = post.reactions.get(pillIndex);
        if (tapped == null || tapped.tlReaction == null) {
            return;
        }
        MessageObject mo = post.primaryMessageObject;
        if (mo == null) {
            openChannelPost(post);
            return;
        }
        /* Optimistic UI toggle + count update */
        boolean nowChosen = !tapped.chosen;
        tapped.chosen = nowChosen;
        tapped.count = Math.max(0, tapped.count + (nowChosen ? 1 : -1));

        ArrayList<ReactionsLayoutInBubble.VisibleReaction> chosenVisible = new ArrayList<>();
        ReactionsLayoutInBubble.VisibleReaction added = null;
        for (int i = 0; i < post.reactions.size(); i++) {
            ReactionPill rp = post.reactions.get(i);
            if (rp != null && rp.chosen && rp.tlReaction != null) {
                ReactionsLayoutInBubble.VisibleReaction vr = ReactionsLayoutInBubble.VisibleReaction.fromTL(rp.tlReaction);
                if (vr != null) {
                    chosenVisible.add(vr);
                    if (rp == tapped) {
                        added = vr;
                    }
                }
            }
        }
        if (adapter != null) {
            int pos = adapter.findAdapterPositionForPost(post.stableId);
            if (pos >= 0) {
                adapter.notifyItemChanged(pos);
            }
        }
        try {
            SendMessagesHelper.getInstance(currentAccount).sendReaction(
                    mo, chosenVisible, added, false, true, ColgramNewsFeedActivity.this, null);
        } catch (Throwable ignored) {}
    }

    private void handleRichLinkClick(@Nullable ClickableSpan span) {
        if (span == null || destroyed || isFinishing()) {
            return;
        }
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        try {
            if (span instanceof URLSpanUserMention) {
                String uidStr = ((URLSpanUserMention) span).getURL();
                if (!TextUtils.isEmpty(uidStr)) {
                    long uid = Long.parseLong(uidStr);
                    if (uid > 0) {
                        Bundle args = new Bundle();
                        args.putLong("user_id", uid);
                        presentFragment(new ProfileActivity(args));
                        return;
                    }
                }
            }
            if (span instanceof URLSpanNoUnderline) {
                String url = ((URLSpanNoUnderline) span).getURL();
                if (!TextUtils.isEmpty(url)) {
                    if (url.startsWith("#")) {
                        setSearchQueryText(url);
                        return;
                    }
                    if (url.startsWith("@") && url.length() > 1) {
                        MessagesController.getInstance(currentAccount).openByUserName(
                                url.substring(1), ColgramNewsFeedActivity.this, 1);
                        return;
                    }
                }
            }
            if (span instanceof URLSpan) {
                String url = ((URLSpan) span).getURL();
                if (!TextUtils.isEmpty(url)) {
                    Browser.openUrl(act, url);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void subscribeToChannelChat(TLRPC.Chat chat, @Nullable Runnable onDoneUi) {
        if (chat == null || chat.id <= 0L || destroyed || isFinishing()) {
            return;
        }
        long did = -chat.id;
        String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chat.id);
        String uname = chat.username != null ? chat.username : "";
        FeedPost synthetic = new FeedPost(
                did, chat.id, 0, 0L, 0, title, uname, "", null, "", "",
                null, null, Collections.emptyList(), null, Collections.emptyList(),
                0, false, 0, true);
        cacheChat(chat);
        subscribeToRecommendedChannel(synthetic, onDoneUi, onDoneUi);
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
        final TLRPC.Chat chat = resolveChatForOpen(post);
        if (isSafeFullChat(chat)) {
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
        if (selfUser != null && isSafeFullChat(mc.getChat(post.chatId))) {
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

        TLRPC.InputChannel inputChannel = null;
        if (isSafeFullChat(chat) && chat.access_hash != 0L) {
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
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        reqIdHolder[0] = reqId;
        if (reqId != 0) {
            activeReqIds.add(reqId);
        }
    }

    private void promoteChannelToSubscribed(FeedPost post, @Nullable TLRPC.Chat chat) {
        if (post == null) {
            return;
        }
        if (isSafeFullChat(chat)) {
            chat.left = false;
            ensureChatPersistedForOpen(chat);
        }
        if (!hasChannelDialog(post.dialogId)) {
            long hash = chat != null ? chat.access_hash : 0L;
            channels.add(0, new ChannelInfo(
                    post.dialogId, post.chatId, hash, post.channelTitle, post.channelUsername, post.dateSec, post.msgId, 0));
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
        if (promoted.isEmpty() && post.msgId > 0) {
            promoted.add(post.withRecommended(false));
        }
        for (int i = 0; i < remoteSearchPosts.size(); i++) {
            FeedPost sp = remoteSearchPosts.get(i);
            if (sp.dialogId == post.dialogId && sp.isRecommended) {
                remoteSearchPosts.set(i, sp.withRecommended(false));
            }
        }
        if (!promoted.isEmpty()) {
            List<FeedPost> combined = mergeAndSortPosts(allPosts, promoted);
            allPosts.clear();
            allPosts.addAll(combined);
        }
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
        TranslatedPayload translated = translatedByStableId.get(post.stableId);
        String textToCopy = (isShowingTranslationForPost(post) && translated != null && !TextUtils.isEmpty(translated.plainText))
                ? translated.plainText : post.plainText;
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
        if (channelStripAdapter != null && channelStripAdapter.getItemCount() > 1) {
            channelStripAdapter.notifyItemChanged(1);
        } else {
            rebuildChannelChips();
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
        boolean currentlySelected = ColgramNewsConfig.isChannelSelectedInAddedSheet(dialogId, addedFilterCustom, addedChannelIds);
        if (!addedFilterCustom && currentlySelected) {
            /* Transitioning from "All selected" by unchecking one channel -> keep all other channels checked */
            addedChannelIds.clear();
            for (int i = 0; i < channels.size(); i++) {
                long d = channels.get(i).dialogId;
                if (d != dialogId) {
                    addedChannelIds.add(d);
                }
            }
            addedFilterCustom = true;
            ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), true);
            ColgramNewsConfig.setAddedChannels(resolveSafeContext(), addedChannelIds);
            applyChannelFilterAndNotify();
            boolean ru = isRuLocale();
            ColgramUiKit.showNotice(this, R.drawable.msg_channel,
                    ru ? ("Канал «" + channelTitle + "» убран из «Добавлены»") : ("Removed " + channelTitle),
                    false);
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
        addedFilterCustom = true;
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
        if (dialogId == BOOKMARKS_CHIP_ID) {
            return 1;
        }
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).dialogId == dialogId) {
                return i + 2;
            }
        }
        return -1;
    }

    @Override
    public void onPause() {
        newsVisible = false;
        saveCurrentScrollPosition();
        batchGeneration.incrementAndGet();
        clearBatchWatchdog();
        cancelAllActiveRequests();
        cancelNewsMediaLoads();
        refreshingNetwork = false;
        loadingOlderPage = false;
        loadingRecommendations = false;
        forYouPremiumSearchRunning = false;
        combinedFeedInFlight.set(0);
        if (searchDebounceRunnable != null) {
            uiHandler.removeCallbacks(searchDebounceRunnable);
            searchDebounceRunnable = null;
        }
        super.onPause();
    }

    @Override
    public void onResume() {
        super.onResume();
        newsVisible = true;
        boolean needMediaRebind = mediaLoadsCancelledOnPause;
        mediaLoadsCancelledOnPause = false;
        Context ctx = resolveSafeContext();
        long epochNow = ColgramNewsConfig.getCacheEpoch();
        boolean epochChanged = epochNow != observedCacheEpoch;
        boolean prefsChanged = (compactMode != ColgramNewsConfig.isCompactMode(ctx))
                || (autoTranslateEnabled != ColgramNewsConfig.isAutoTranslateEnabled(ctx))
                || (showChannelStripPref != ColgramNewsConfig.isChannelStripVisible(ctx))
                || (hideMutedChannels != ColgramNewsConfig.isHideMutedChannels(ctx))
                || (showArchivedChannels != ColgramNewsConfig.isShowArchivedChannels(ctx))
                || (selectedFolderId != ColgramNewsConfig.getSelectedFolderId(ctx))
                || (addedFilterCustom != ColgramNewsConfig.isAddedFilterCustom(ctx))
                || epochChanged;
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

        long now = SystemClock.elapsedRealtime();
        boolean stale = lastNetworkRefreshMs == 0L || (now - lastNetworkRefreshMs) > 60_000L;
        boolean debounced = (now - lastResumeRefreshMs) >= RESUME_REFRESH_DEBOUNCE_MS;
        if (allPosts.isEmpty() || ((dirtyOnResume || epochChanged || stale) && debounced)) {
            dirtyOnResume = false;
            lastResumeRefreshMs = now;
            loadFromCacheAndMaybeRefresh(true);
        } else if (needMediaRebind) {
            if (channelStripAdapter != null) {
                channelStripAdapter.notifyItemRangeChanged(0, channelStripAdapter.getItemCount());
            }
            if (adapter != null && listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof FeedPostCard || ch instanceof CompactPostRow) {
                        int pos = listView.getChildAdapterPosition(ch);
                        if (pos >= 0 && pos < adapter.getItemCount()) {
                            adapter.notifyItemChanged(pos);
                        }
                    }
                }
            }
        }
        if (autoTranslateEnabled && !(allPosts.isEmpty() || ((dirtyOnResume || epochChanged || stale) && debounced))) {
            translateVisibleForeignPostsIfNeeded();
        }
        if (activeTab == ColgramNewsConfig.TAB_FOR_YOU
                && recommendedPosts.isEmpty() && !loadingRecommendations && !isSharedFloodWaitActive()) {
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
        if (segmentedCapsuleBlurBg != null) {
            segmentedCapsuleBlurBg.updateColors();
        } else if (segmentedCapsuleBg != null) {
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

        if (iBlur3SourceColor != null) {
            iBlur3SourceColor.setColor(bgWhite);
        }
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
            if (headerFadeInnerBg != null && headerFadeDrawable != null) {
                headerFadeInnerBg.updateColors();
                premiumHeaderContainer.invalidate();
            } else {
                premiumHeaderContainer.setBackgroundColor(nc.headerScrim);
            }
        }
        int circleRipple = ColgramAeroStyler.Palette.resolve(resourceProvider).dark ? 0x28FFFFFF : 0x1A000000;
        if (backGlassBtn != null) {
            backGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        }
        if (backGlassBlurBg != null) {
            backGlassBlurBg.updateColors();
        } else if (backGlassBg != null) {
            backGlassBg.setColor(nc.glassFill);
            backGlassBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
        }
        if (backGlassIcon != null) {
            backGlassIcon.setColorFilter(new PorterDuffColorFilter(titleColor, PorterDuff.Mode.SRC_IN));
        }
        if (slidersGlassBtn != null) {
            slidersGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        }
        if (slidersGlassBlurBg != null) {
            slidersGlassBlurBg.updateColors();
        } else if (slidersGlassBg != null) {
            slidersGlassBg.setColor(nc.glassFill);
            slidersGlassBg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
        }
        if (slidersIconView != null) {
            slidersIconView.setTintColor(titleColor);
        }
        if (expandGlassBtn != null) {
            expandGlassBtn.setForeground(Theme.createCircleSelectorDrawable(circleRipple, 0, 0));
        }
        if (expandGlassBlurBg != null) {
            expandGlassBlurBg.updateColors();
        } else if (expandGlassBg != null) {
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
       Tier 0 (RAM) + Tier 1 (2-Query SQLite) + Tier 2 (Delta-Only Paced <=2 Sync)
       ========================================================================= */

    private List<ChannelInfo> snapshotSubscribedChannelsFromMemory() {
        final Map<Long, ChannelInfo> byDialog = new LinkedHashMap<>();
        try {
            final MessagesController mc = MessagesController.getInstance(currentAccount);
            if (mc == null) {
                return sortAndTrimChannels(byDialog);
            }
            Runnable collector = () -> {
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
            };
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                collector.run();
            } else {
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        collector.run();
                    } catch (Throwable ignored) {
                    } finally {
                        latch.countDown();
                    }
                });
                latch.await(1500L, java.util.concurrent.TimeUnit.MILLISECONDS);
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
        if (!isSafeFullChat(chat) || !ChatObject.isChannelAndNotMegaGroup(chat) || chat.left || chat.kicked) {
            return;
        }
        cacheChat(chat);
        String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chatId);
        String uname = chat.username != null ? chat.username : "";
        ChannelInfo prev = out.get(d.id);
        int date = prev != null ? Math.max(prev.lastDate, d.last_message_date) : d.last_message_date;
        int topMsg = prev != null ? Math.max(prev.topMsgId, d.top_message) : Math.max(0, d.top_message);
        int folderId = d.folder_id;
        out.put(d.id, new ChannelInfo(d.id, chatId, chat.access_hash, title, uname, date, topMsg, folderId));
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

        if (memChannels.isEmpty() && !mc.dialogsLoaded && !dialogsBootstrapTriggered) {
            dialogsBootstrapTriggered = true;
            try {
                mc.loadDialogs(0, 0, 100, true);
                mc.loadDialogs(0, 0, 100, false);
            } catch (Throwable ignored) {}
        }

        /* Tier 0: Instant Frame-1 RAM harvest from MessagesController.dialogMessage (0ms, 0 SQLite!) */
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

        final long singleChannelFilterId = selectedChannelDialogId;

        /* Tier 1: Fast 2-Query SQLite Cache (NOT 61 sequential queries!) */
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
                    /* Query 1: Discover up to 120 subscribed channels (d.did < 0, no premature LIMIT 160 drop) */
                    SQLiteCursor chCursor = null;
                    try {
                        chCursor = db.queryFinalized(
                                "SELECT d.did, d.date, d.last_mid, d.folder_id, c.data FROM dialogs AS d "
                                        + "INNER JOIN chats AS c ON c.uid = -d.did "
                                        + "WHERE d.did < 0 ORDER BY d.date DESC LIMIT 500");
                        while (chCursor.next()) {
                            if (destroyed || mergedChannelMap.size() >= MAX_CACHED_CHANNELS) {
                                break;
                            }
                            long did = chCursor.longValue(0);
                            int dateSec = chCursor.intValue(1);
                            int topMid = chCursor.intValue(2);
                            int folderId = chCursor.intValue(3);
                            NativeByteBuffer data = chCursor.byteBufferValue(4);
                            if (data == null) {
                                continue;
                            }
                            try {
                                TLRPC.Chat chat = TLRPC.Chat.TLdeserialize(data, data.readInt32(false), false);
                                if (isSafeFullChat(chat) && ChatObject.isChannelAndNotMegaGroup(chat)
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
                                    int bestTop = prev != null ? Math.max(prev.topMsgId, topMid) : Math.max(0, topMid);
                                    long bestHash = chat.access_hash != 0L ? chat.access_hash
                                            : (prev != null ? prev.accessHash : 0L);
                                    mergedChannelMap.put(did, new ChannelInfo(did, chatId, bestHash, title, uname, bestDate, bestTop, folderId));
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

                    /* Query 2: Single batched messages_v2 query grouped top-K per channel in memory */
                    if (!effectiveChannels.isEmpty() && !destroyed) {
                        SQLiteCursor msgCursor = null;
                        try {
                            if (singleChannelFilterId != 0L && mergedChannelMap.containsKey(singleChannelFilterId)) {
                                msgCursor = db.queryFinalized(
                                        "SELECT uid, mid, date, data FROM messages_v2 WHERE uid = "
                                                + singleChannelFilterId + " ORDER BY date DESC LIMIT " + (CACHED_PER_CHANNEL * 2));
                            } else {
                                StringBuilder idCsv = new StringBuilder(effectiveChannels.size() * 14);
                                for (int i = 0; i < effectiveChannels.size(); i++) {
                                    if (i > 0) {
                                        idCsv.append(',');
                                    }
                                    idCsv.append(effectiveChannels.get(i).dialogId);
                                }
                                msgCursor = db.queryFinalized(
                                        "SELECT m.uid, m.mid, m.date, m.data FROM messages_v2 AS m "
                                                + "WHERE m.uid IN (" + idCsv + ") "
                                                + "ORDER BY m.date DESC LIMIT " + SQLITE_BATCH_MSG_LIMIT);
                            }
                            HashMap<Long, Integer> perChannelCounts = new HashMap<>();
                            while (msgCursor.next()) {
                                if (destroyed) {
                                    break;
                                }
                                long uid = msgCursor.longValue(0);
                                int mid = msgCursor.intValue(1);
                                int dateSec = msgCursor.intValue(2);
                                NativeByteBuffer data = msgCursor.byteBufferValue(3);
                                if (data == null) {
                                    continue;
                                }
                                try {
                                    ChannelInfo ch = mergedChannelMap.get(uid);
                                    if (ch == null) {
                                        continue;
                                    }
                                    Integer curCount = perChannelCounts.get(uid);
                                    int nCount = curCount != null ? curCount : 0;
                                    int cap = singleChannelFilterId != 0L ? (CACHED_PER_CHANNEL * 2) : CACHED_PER_CHANNEL;
                                    if (nCount >= cap) {
                                        continue;
                                    }
                                    TLRPC.Message msg = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                                    if (msg != null) {
                                        msg.readAttachPath(data, selfId);
                                        if (msg.id <= 0) msg.id = mid;
                                        if (msg.date <= 0) msg.date = dateSec;
                                        ensureChannelPeerId(msg, ch.chatId);
                                        FeedPost fp = toFeedPost(currentAccount, ch, msg, null);
                                        if (fp != null) {
                                            loaded.add(fp);
                                            perChannelCounts.put(uid, nCount + 1);
                                        }
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    data.reuse();
                                }
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            if (msgCursor != null) {
                                try {
                                    msgCursor.dispose();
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
                            /* SQLite-loaded chats MUST pass fromCache = true */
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
                    if (newsVisible && allowInitialNetworkRefresh && !channels.isEmpty()
                            && !isSharedFloodWaitActive()
                            && (allPosts.size() < 8
                            || (SystemClock.elapsedRealtime() - lastNetworkRefreshMs) > 60_000L)) {
                        refreshFromNetwork(false);
                    } else if (channels.isEmpty() && allowInitialNetworkRefresh && newsVisible) {
                        pendingRefreshOnConnect = true;
                        try {
                            mc.loadDialogs(0, 0, 100, false);
                        } catch (Throwable ignored) {}
                    }
                    if (newsVisible && allowInitialNetworkRefresh && activeTab == ColgramNewsConfig.TAB_FOR_YOU
                            && recommendedPosts.isEmpty() && !loadingRecommendations && !isSharedFloodWaitActive()) {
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
        HashMap<Long, Integer> nextOldest = new HashMap<>();
        HashMap<Long, Integer> nextNewest = new HashMap<>();
        HashMap<Long, Integer> nextCounts = new HashMap<>();
        for (int i = 0; i < allPosts.size(); i++) {
            FeedPost p = allPosts.get(i);
            if (p.msgId <= 0) {
                continue;
            }
            Integer prevOld = nextOldest.get(p.dialogId);
            if (prevOld == null || p.msgId < prevOld) {
                nextOldest.put(p.dialogId, p.msgId);
            }
            Integer prevNew = nextNewest.get(p.dialogId);
            if (prevNew == null || p.msgId > prevNew) {
                nextNewest.put(p.dialogId, p.msgId);
            }
            Integer c = nextCounts.get(p.dialogId);
            nextCounts.put(p.dialogId, (c != null ? c : 0) + 1);
        }
        oldestMsgIdByDialog.putAll(nextOldest);
        oldestMsgIdByDialog.keySet().retainAll(nextOldest.keySet());
        newestMsgIdByDialog.putAll(nextNewest);
        newestMsgIdByDialog.keySet().retainAll(nextNewest.keySet());
        cachedCountByDialog.putAll(nextCounts);
        cachedCountByDialog.keySet().retainAll(nextCounts.keySet());
    }

    private void refreshFromNetwork(boolean manual) {
        if (destroyed || (!manual && !newsVisible)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (isSharedFloodWaitActive()) {
            if (manual) {
                updatePullStatusBanner(isRuLocale() ? "Пауза Telegram (защита от лимита)…" : "Telegram rate-limit cooldown…", true);
                uiHandler.postDelayed(() -> {
                    if (!destroyed && !refreshingNetwork) {
                        updatePullStatusBanner(null, false);
                    }
                }, 2200L);
            }
            return;
        }
        if (!manual && lastNetworkRefreshMs > 0 && (now - lastNetworkRefreshMs) < MIN_NETWORK_REFRESH_MS) {
            return;
        }
        if (refreshingNetwork) {
            if (!manual) {
                return;
            }
            batchGeneration.incrementAndGet();
            clearBatchWatchdog();
            cancelAllActiveRequests();
            refreshingNetwork = false;
            combinedFeedInFlight.set(0);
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
            if (!isChannelEligibleForActiveFilters(ch)) {
                continue;
            }
            if (!manual) {
                Integer newest = newestMsgIdByDialog.get(ch.dialogId);
                Integer count = cachedCountByDialog.get(ch.dialogId);
                int liveTop = resolveLiveDialogTopMessage(ch);
                if (!ColgramNewsConfig.shouldDeltaFetchChannel(
                        liveTop, newest != null ? newest : 0, count != null ? count : 0)) {
                    continue;
                }
            }
            eligible.add(ch);
        }

        final List<ChannelInfo> targets = new ArrayList<>();
        if (selectedChannelDialogId != 0L) {
            for (int i = 0; i < channelSnap.size(); i++) {
                if (channelSnap.get(i).dialogId == selectedChannelDialogId) {
                    targets.add(channelSnap.get(i));
                    break;
                }
            }
        }
        if (targets.isEmpty() && !eligible.isEmpty()) {
            int total = eligible.size();
            int count = Math.min(MAX_NETWORK_CHANNELS, total);
            int start = total > 0 ? (networkRoundRobinOffset % total) : 0;
            for (int i = 0; i < count; i++) {
                targets.add(eligible.get((start + i) % total));
            }
            networkRoundRobinOffset = (start + count) % Math.max(1, total);
        }

        if (targets.isEmpty()) {
            /* All channels are already up-to-date with dialog.top_message — ZERO unnecessary RPCs! */
            lastNetworkRefreshMs = now;
            if (manual) {
                updatePullStatusBanner(null, false);
            }
            if (activeTab == ColgramNewsConfig.TAB_FOR_YOU && (manual || recommendedPosts.isEmpty())) {
                fetchRecommendedChannelsAndPosts(manual);
            }
            return;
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

    private int resolveLiveDialogTopMessage(ChannelInfo ch) {
        int top = ch != null ? ch.topMsgId : 0;
        if (ch == null) {
            return 0;
        }
        try {
            TLRPC.Dialog d = MessagesController.getInstance(currentAccount).dialogs_dict.get(ch.dialogId);
            if (d != null && d.top_message > top) {
                top = d.top_message;
            }
        } catch (Throwable ignored) {}
        return top;
    }

    private void loadOlderPageFromNetwork() {
        if (destroyed || !newsVisible || loadingOlderPage || refreshingNetwork || channels.isEmpty()
                || allPosts.size() >= MAX_FEED_POSTS) {
            return;
        }
        if (isSharedFloodWaitActive()) {
            return;
        }
        Context recCtx = resolveSafeContext();
        if (!newsVisible && recCtx != null
                && org.colgram.core.ColgramTrafficSaver.getMode(recCtx) == org.colgram.core.ColgramTrafficSaver.MODE_ULTRA
                && ApplicationLoader.getAutodownloadNetworkType() != org.telegram.messenger.StatsController.TYPE_WIFI) {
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
                if (!isChannelEligibleForActiveFilters(ch) || exhaustedDialogs.contains(ch.dialogId)) {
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
       Tier 3: Authentic "Для Вас" Discovery
       - Premium: 1 single TL_channels_searchPosts(flags=2, query="", limit=25) w/ offset_rate pagination
       - Non-Premium / Supplement: cached MessagesController.getChannelRecommendations(0) (1 RPC max)
         + lazy top-4 unsubscribed channels (combined concurrency <=2, paced >=350ms)
       ========================================================================= */

    private void fetchRecommendedChannelsAndPosts(boolean manual) {
        if (destroyed || (!manual && !newsVisible) || loadingRecommendations) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (isSharedFloodWaitActive()) {
            return;
        }
        Context recCtx = resolveSafeContext();
        if (!manual && !newsVisible && recCtx != null
                && org.colgram.core.ColgramTrafficSaver.getMode(recCtx) == org.colgram.core.ColgramTrafficSaver.MODE_ULTRA
                && ApplicationLoader.getAutodownloadNetworkType() != org.telegram.messenger.StatsController.TYPE_WIFI) {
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

        if (UserConfig.getInstance(currentAccount).isPremium()) {
            if (manual) {
                forYouSearchNextRate = 0;
                forYouSearchOffsetId = 0;
                forYouSearchOffsetPeer = null;
                forYouSearchEndReached = false;
            }
            fetchForYouPremiumPostsPage(manual);
            return;
        }

        loadingRecommendations = true;
        lastRecRefreshMs = now;
        MessagesController mc = MessagesController.getInstance(currentAccount);
        MessagesController.ChannelRecommendations cachedRec = mc.getChannelRecommendations(0L);
        if (MessagesController.ChannelRecommendations.hasRecommendations(cachedRec)) {
            processChannelRecommendationsList(cachedRec);
        } else {
            /* Waiting cleanly for NotificationCenter.channelRecommendationsLoaded (1 shared Telegram RPC!) */
            uiHandler.postDelayed(() -> {
                if (!destroyed && loadingRecommendations) {
                    MessagesController.ChannelRecommendations late = mc.getCachedChannelRecommendations(0L);
                    if (MessagesController.ChannelRecommendations.hasRecommendations(late)) {
                        processChannelRecommendationsList(late);
                    } else {
                        loadingRecommendations = false;
                    }
                }
            }, 6000L);
        }
    }

    private void ingestCachedChannelRecommendationsIfReady() {
        if (destroyed || !newsVisible || activeTab != ColgramNewsConfig.TAB_FOR_YOU) {
            return;
        }
        MessagesController.ChannelRecommendations rec = MessagesController.getInstance(currentAccount)
                .getCachedChannelRecommendations(0L);
        if (MessagesController.ChannelRecommendations.hasRecommendations(rec) && recommendedPosts.isEmpty()) {
            loadingRecommendations = true;
            processChannelRecommendationsList(rec);
        }
    }

    private void processChannelRecommendationsList(MessagesController.ChannelRecommendations rec) {
        if (destroyed || rec == null || rec.chats == null) {
            loadingRecommendations = false;
            return;
        }
        ArrayList<TLRPC.Chat> raw = new ArrayList<>();
        for (int i = 0; i < rec.chats.size(); i++) {
            TLObject obj = rec.chats.get(i);
            if (obj instanceof TLRPC.Chat) {
                raw.add((TLRPC.Chat) obj);
            }
        }
        Map<Long, ChannelInfo> discoveredRecs = Collections.synchronizedMap(new LinkedHashMap<>());
        ArrayList<TLRPC.Chat> persistedRecChats = new ArrayList<>();
        collectRecommendedChats(raw, discoveredRecs, persistedRecChats);
        if (discoveredRecs.isEmpty() && !channels.isEmpty() && !isSharedFloodWaitActive()) {
            List<ChannelInfo> singleSeed = new ArrayList<>(1);
            for (int i = 0; i < channels.size() && singleSeed.size() < MAX_REC_SEED_CHANNELS; i++) {
                ChannelInfo ch = channels.get(i);
                if (!hiddenChannelIds.contains(ch.dialogId) && ch.chatId > 0L && ch.accessHash != 0L) {
                    singleSeed.add(ch);
                }
            }
            if (!singleSeed.isEmpty()) {
                int rpcFlags = ConnectionsManager.RequestFlagFailOnServerErrors
                        | ConnectionsManager.RequestFlagDoNotWaitFloodWait;
                fetchSeededRecommendations(singleSeed, discoveredRecs, persistedRecChats, rpcFlags);
                return;
            }
        }
        finalizeDiscoveredRecommendations(discoveredRecs, persistedRecChats);
    }

    private void fetchForYouPremiumPostsPage(boolean reset) {
        if (destroyed || !newsVisible || forYouPremiumSearchRunning || isSharedFloodWaitActive()) {
            return;
        }
        if (!reset && forYouSearchEndReached) {
            return;
        }
        forYouPremiumSearchRunning = true;
        loadingRecommendations = true;
        lastRecRefreshMs = SystemClock.elapsedRealtime();

        TLRPC.TL_channels_searchPosts req = new TLRPC.TL_channels_searchPosts();
        req.flags |= 2;
        req.query = "";
        req.offset_rate = reset ? 0 : forYouSearchNextRate;
        req.offset_id = reset ? 0 : forYouSearchOffsetId;
        req.offset_peer = (!reset && forYouSearchOffsetPeer != null)
                ? forYouSearchOffsetPeer : new TLRPC.TL_inputPeerEmpty();
        req.limit = 25;

        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final int[] reqIdHolder = new int[1];
        int reqId = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            activeReqIds.remove(reqIdHolder[0]);
            if (destroyed) {
                forYouPremiumSearchRunning = false;
                loadingRecommendations = false;
                return;
            }
            if (error == null && response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                List<FeedPost> page = new ArrayList<>();
                collectRemoteSearchMessages(mc, res, page);
                final int nextRate;
                final boolean endReached;
                if (res instanceof TLRPC.TL_messages_messagesSlice) {
                    nextRate = res.next_rate;
                    endReached = (res.flags & 1) == 0 || res.messages == null || res.messages.isEmpty();
                } else {
                    nextRate = 0;
                    endReached = true;
                }
                int lastId = 0;
                TLRPC.InputPeer lastPeer = null;
                if (res.messages != null && !res.messages.isEmpty()) {
                    TLRPC.Message tail = res.messages.get(res.messages.size() - 1);
                    if (tail != null) {
                        lastId = tail.id;
                        if (tail.peer_id != null) {
                            lastPeer = mc.getInputPeer(tail.peer_id);
                        }
                    }
                }
                final int fLastId = lastId;
                final TLRPC.InputPeer fLastPeer = lastPeer;
                safeExecute(() -> {
                    List<FeedPost> sorted = mergeAndSortPosts(page, null);
                    AndroidUtilities.runOnUIThread(() -> {
                        forYouPremiumSearchRunning = false;
                        loadingRecommendations = false;
                        if (destroyed) {
                            return;
                        }
                        forYouSearchNextRate = nextRate;
                        forYouSearchOffsetId = fLastId;
                        forYouSearchOffsetPeer = fLastPeer;
                        forYouSearchEndReached = endReached;
                        if (reset) {
                            recommendedPosts.clear();
                        }
                        List<FeedPost> combined = mergeAndSortPosts(recommendedPosts, sorted);
                        recommendedPosts.clear();
                        for (int i = 0; i < combined.size(); i++) {
                            FeedPost fp = combined.get(i);
                            if (!isSubscribedChannelDialog(fp.dialogId)) {
                                recommendedPosts.add(fp.withRecommended(true));
                            }
                        }
                        applyChannelFilterAndNotify();
                        updateSubtitle();
                    });
                });
                return;
            }
            if (error != null && !TextUtils.isEmpty(error.text)) {
                int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                if (floodSec > 0 && ColgramNewsConfig.parsePaidSearchStars(error.text) == 0L) {
                    recordSharedFloodWait(floodSec);
                    return;
                }
            }
            /* Fallback cleanly to Telegram's cached channel recommendations on non-Premium / error */
            AndroidUtilities.runOnUIThread(() -> {
                forYouPremiumSearchRunning = false;
                if (destroyed) {
                    loadingRecommendations = false;
                    return;
                }
                MessagesController.ChannelRecommendations rec = mc.getChannelRecommendations(0L);
                if (MessagesController.ChannelRecommendations.hasRecommendations(rec)) {
                    processChannelRecommendationsList(rec);
                } else {
                    loadingRecommendations = false;
                }
            });
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        reqIdHolder[0] = reqId;
        if (reqId != 0) {
            activeReqIds.add(reqId);
        }
    }

    private void fetchSeededRecommendations(
            List<ChannelInfo> seeds,
            Map<Long, ChannelInfo> discoveredRecs,
            ArrayList<TLRPC.Chat> persistedRecChats,
            int rpcFlags) {
        if (seeds == null || seeds.isEmpty() || isSharedFloodWaitActive()) {
            finalizeDiscoveredRecommendations(discoveredRecs, persistedRecChats);
            return;
        }
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        ChannelInfo seed = seeds.get(0);
        TLRPC.TL_channels_getChannelRecommendations req = new TLRPC.TL_channels_getChannelRecommendations();
        req.flags = 1;
        TLRPC.TL_inputChannel ic = new TLRPC.TL_inputChannel();
        ic.channel_id = seed.chatId;
        ic.access_hash = seed.accessHash;
        req.channel = ic;

        final int[] reqIdHolder = new int[1];
        int rid = cm.sendRequest(req, (response, error) -> {
            activeReqIds.remove(reqIdHolder[0]);
            if (error != null && !TextUtils.isEmpty(error.text)) {
                int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                if (floodSec > 0) {
                    recordSharedFloodWait(floodSec);
                    return;
                }
            }
            if (!destroyed && error == null && response instanceof TLRPC.messages_Chats) {
                collectRecommendedChats(((TLRPC.messages_Chats) response).chats, discoveredRecs, persistedRecChats);
            }
            finalizeDiscoveredRecommendations(discoveredRecs, persistedRecChats);
        }, rpcFlags);
        reqIdHolder[0] = rid;
        if (rid != 0) {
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
                if (!isSafeFullChat(chat) || chat.kicked || !ChatObject.isChannelAndNotMegaGroup(chat)) {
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
        if (destroyed || !newsVisible || isSharedFloodWaitActive()) {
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
        stripUnsafeChatsInPlace(toPersist);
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
        final AtomicInteger localInFlight = new AtomicInteger(0);
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean floodAborted = new AtomicBoolean(false);
        final int total = Math.min(recTargets.size(), MAX_RECOMMENDED_CHANNELS);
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
            if (destroyed || !newsVisible || finalized.get() || isSharedFloodWaitActive()) {
                if (localInFlight.get() == 0) {
                    finishRec.run();
                }
                return;
            }
            if (floodAborted.get()) {
                if (localInFlight.get() == 0) {
                    finishRec.run();
                }
                return;
            }
            if (combinedFeedInFlight.get() >= MAX_ACTIVE_FEED_RPCS) {
                uiHandler.postDelayed(pump[0], RPC_PACE_DELAY_MS);
                return;
            }
            int idx = nextIndex.getAndIncrement();
            if (idx >= total) {
                if (localInFlight.get() == 0) {
                    finishRec.run();
                }
                return;
            }
            final ChannelInfo ch = recTargets.get(idx);
            TLRPC.InputPeer peer = resolveChannelInputPeer(mc, ch.dialogId, ch.chatId, ch.accessHash);
            if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
                uiHandler.postDelayed(pump[0], 50L);
                return;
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

            localInFlight.incrementAndGet();
            combinedFeedInFlight.incrementAndGet();
            final int[] reqIdHolder = new int[1];
            int reqId = cm.sendRequest(req, (response, error) -> {
                int doneId = reqIdHolder[0];
                if (doneId != 0) {
                    activeReqIds.remove(doneId);
                }
                combinedFeedInFlight.updateAndGet(v -> Math.max(0, v - 1));
                if (!destroyed && error == null && response instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                    if (res.chats != null && !res.chats.isEmpty()) {
                        for (int c = 0; c < res.chats.size(); c++) {
                            cacheChat(res.chats.get(c));
                        }
                        stripUnsafeChatsInPlace(res.chats);
                        if (!res.chats.isEmpty()) {
                            AndroidUtilities.runOnUIThread(() -> {
                                if (!destroyed) {
                                    try {
                                        mc.putChats(res.chats, false);
                                        MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                                    } catch (Throwable ignored) {}
                                }
                            });
                        }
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
                        persistChannelBatchToStorage(mc, ch.dialogId, res);
                    }
                } else if (error != null && !TextUtils.isEmpty(error.text)) {
                    int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                    if (floodSec > 0) {
                        floodAborted.set(true);
                        recordSharedFloodWait(floodSec);
                    }
                }
                int rem = localInFlight.decrementAndGet();
                if (destroyed) {
                    loadingRecommendations = false;
                    return;
                }
                if (!floodAborted.get() && !isSharedFloodWaitActive() && nextIndex.get() < total) {
                    uiHandler.postDelayed(pump[0], RPC_PACE_DELAY_MS);
                } else if (rem == 0) {
                    finishRec.run();
                }
            }, rpcFlags);
            reqIdHolder[0] = reqId;
            if (reqId != 0) {
                activeReqIds.add(reqId);
            }
            if (!floodAborted.get() && nextIndex.get() < total && combinedFeedInFlight.get() < MAX_ACTIVE_FEED_RPCS) {
                uiHandler.postDelayed(pump[0], RPC_PACE_DELAY_MS);
            }
        };
        uiHandler.postDelayed(pump[0], RPC_PACE_DELAY_MS);
    }

    /* =========================================================================
       Authentic Global + Channel + Flood-Checked Public Search with Pagination
       ========================================================================= */

    private void cancelRemoteSearch() {
        if (searchDebounceRunnable != null) {
            uiHandler.removeCallbacks(searchDebounceRunnable);
            searchDebounceRunnable = null;
        }
        ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        int[] ids = new int[]{remoteSearchGlobalReqId, remoteSearchPublicReqId, remoteSearchContactsReqId, remoteSearchFloodReqId};
        for (int rid : ids) {
            if (rid != 0) {
                try {
                    cm.cancelRequest(rid, true);
                } catch (Throwable ignored) {}
                activeReqIds.remove(rid);
            }
        }
        remoteSearchGlobalReqId = 0;
        remoteSearchPublicReqId = 0;
        remoteSearchContactsReqId = 0;
        remoteSearchFloodReqId = 0;
        remoteSearchLoading = false;
        remoteSearchLoadingMore = false;
    }

    private void scheduleRemoteSearch(String query, boolean immediate) {
        cancelRemoteSearch();
        final String normalized = ColgramNewsConfig.normalizeSearchQuery(query);
        if (!ColgramNewsConfig.shouldTriggerRemoteSearch(normalized)) {
            remoteSearchPosts.clear();
            remoteSearchChannels.clear();
            remoteSearchCompletedQuery = "";
            return;
        }
        if (isSharedFloodWaitActive()) {
            return;
        }
        Context recCtx = resolveSafeContext();
        if (!immediate && !newsVisible && recCtx != null
                && org.colgram.core.ColgramTrafficSaver.getMode(recCtx) == org.colgram.core.ColgramTrafficSaver.MODE_ULTRA
                && ApplicationLoader.getAutodownloadNetworkType() != org.telegram.messenger.StatsController.TYPE_WIFI) {
            return;
        }
        int connState = ConnectionsManager.getInstance(currentAccount).getConnectionState();
        if (!ColgramNewsConfig.isConnectionReadyForSync(connState)) {
            return;
        }
        final int gen = ++remoteSearchGeneration;
        searchDebounceRunnable = () -> {
            searchDebounceRunnable = null;
            if (!destroyed && newsVisible && gen == remoteSearchGeneration && normalized.equals(searchQuery)) {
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
        if (destroyed || gen != remoteSearchGeneration || isSharedFloodWaitActive()) {
            return;
        }
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        final ConnectionsManager cm = ConnectionsManager.getInstance(currentAccount);
        final boolean isHashtag = ColgramNewsConfig.isHashtagQuery(query);
        final boolean runPublic = ColgramNewsConfig.shouldRunPublicPostSearch(query)
                && (isHashtag || (UserConfig.getInstance(currentAccount).isPremium() && !remoteSearchPublicUnavailable));
        final AtomicInteger pending = new AtomicInteger(runPublic ? 2 : 1);
        final List<FeedPost> remoteCollected = Collections.synchronizedList(new ArrayList<>());
        final int rpcFlags = ConnectionsManager.RequestFlagFailOnServerErrors
                | ConnectionsManager.RequestFlagDoNotWaitFloodWait;

        remoteSearchLoading = true;
        remoteSearchGlobalNextRate = 0;
        remoteSearchGlobalOffsetId = 0;
        remoteSearchGlobalOffsetPeer = null;
        remoteSearchGlobalEndReached = false;
        remoteSearchPaidStarsRequired = 0L;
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

        /* 1. Paginated global broadcast search (TL_messages_searchGlobal) */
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
            if (error != null && !TextUtils.isEmpty(error.text)) {
                int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                if (floodSec > 0) {
                    recordSharedFloodWait(floodSec);
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (remoteSearchGlobalReqId == finishedId) {
                    remoteSearchGlobalReqId = 0;
                }
            });
            if (!destroyed && gen == remoteSearchGeneration
                    && error == null && response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                collectRemoteSearchMessages(mc, res, remoteCollected);
                updateGlobalSearchPaginationCursor(mc, res, gen);
            } else {
                remoteSearchGlobalEndReached = true;
            }
            onPartDone.run();
        }, rpcFlags);
        globalReqHolder[0] = gReqId;
        remoteSearchGlobalReqId = gReqId;
        if (gReqId != 0 && !globalDone.get()) {
            activeReqIds.add(gReqId);
        }

        /* 2. Channel discovery cards (TL_contacts_search with broadcasts = true) */
        if (!isHashtag) {
            TLRPC.TL_contacts_search cReq = new TLRPC.TL_contacts_search();
            cReq.broadcasts = true;
            cReq.q = query;
            cReq.limit = 15;
            final int[] cHolder = new int[1];
            int cId = cm.sendRequest(cReq, (response, error) -> {
                int fin = cHolder[0];
                if (fin != 0) {
                    activeReqIds.remove(fin);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (remoteSearchContactsReqId == fin) {
                        remoteSearchContactsReqId = 0;
                    }
                    if (destroyed || gen != remoteSearchGeneration) {
                        return;
                    }
                    remoteSearchChannels.clear();
                    if (error == null && response instanceof TLRPC.TL_contacts_found) {
                        TLRPC.TL_contacts_found found = (TLRPC.TL_contacts_found) response;
                        stripUnsafeChatsInPlace(found.chats);
                        if (found.chats != null && !found.chats.isEmpty()) {
                            mc.putChats(found.chats, false);
                            MessagesStorage.getInstance(currentAccount).putUsersAndChats(found.users, found.chats, true, true);
                            Set<Long> seen = new HashSet<>();
                            for (int i = 0; i < found.chats.size(); i++) {
                                TLRPC.Chat ch = found.chats.get(i);
                                if (isSafeFullChat(ch) && ChatObject.isChannelAndNotMegaGroup(ch) && seen.add(ch.id)) {
                                    cacheChat(ch);
                                    remoteSearchChannels.add(ch);
                                }
                            }
                        }
                    }
                    if (adapter != null) {
                        adapter.notifyDataSetChanged();
                    }
                });
            }, rpcFlags);
            cHolder[0] = cId;
            remoteSearchContactsReqId = cId;
            if (cId != 0) {
                activeReqIds.add(cId);
            }
        } else {
            remoteSearchChannels.clear();
        }

        /* 3. Public Telegram Posts Search: #hashtag directly OR gated via TL_channels_checkSearchPostsFlood */
        if (runPublic) {
            if (isHashtag) {
                dispatchPublicPostsSearch(query, gen, mc, cm, rpcFlags, remoteCollected, onPartDone);
            } else {
                TLRPC.TL_channels_checkSearchPostsFlood floodReq = new TLRPC.TL_channels_checkSearchPostsFlood();
                floodReq.flags |= 1;
                floodReq.query = query;
                final int[] fHolder = new int[1];
                int fId = cm.sendRequest(floodReq, (response, error) -> {
                    int fin = fHolder[0];
                    if (fin != 0) {
                        activeReqIds.remove(fin);
                    }
                    AndroidUtilities.runOnUIThread(() -> {
                        if (remoteSearchFloodReqId == fin) {
                            remoteSearchFloodReqId = 0;
                        }
                    });
                    if (destroyed || gen != remoteSearchGeneration) {
                        onPartDone.run();
                        return;
                    }
                    if (error != null && !TextUtils.isEmpty(error.text)) {
                        if (ColgramNewsConfig.isPremiumRequiredError(error.text)) {
                            remoteSearchPublicUnavailable = true;
                        }
                        onPartDone.run();
                        return;
                    }
                    if (response instanceof TLRPC.SearchPostsFlood) {
                        TLRPC.SearchPostsFlood fl = (TLRPC.SearchPostsFlood) response;
                        if (fl.query_is_free) {
                            dispatchPublicPostsSearch(query, gen, mc, cm, rpcFlags, remoteCollected, onPartDone);
                            return;
                        }
                        remoteSearchPaidStarsRequired = fl.stars_amount;
                    }
                    onPartDone.run();
                }, rpcFlags);
                fHolder[0] = fId;
                remoteSearchFloodReqId = fId;
                if (fId != 0) {
                    activeReqIds.add(fId);
                }
            }
        }
    }

    private void dispatchPublicPostsSearch(
            final String query, final int gen, final MessagesController mc,
            final ConnectionsManager cm, final int rpcFlags,
            final List<FeedPost> remoteCollected, final Runnable onPartDone) {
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
            if (error != null && !TextUtils.isEmpty(error.text)) {
                if (ColgramNewsConfig.isPremiumRequiredError(error.text)) {
                    remoteSearchPublicUnavailable = true;
                } else {
                    long stars = ColgramNewsConfig.parsePaidSearchStars(error.text);
                    if (stars > 0L) {
                        remoteSearchPaidStarsRequired = stars;
                    } else {
                        int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                        if (floodSec > 0) {
                            recordSharedFloodWait(floodSec);
                        }
                    }
                }
            } else if (!destroyed && gen == remoteSearchGeneration
                    && response instanceof TLRPC.messages_Messages) {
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

    private void updateGlobalSearchPaginationCursor(MessagesController mc, TLRPC.messages_Messages res, int gen) {
        if (destroyed || gen != remoteSearchGeneration || res == null) {
            return;
        }
        if (res instanceof TLRPC.TL_messages_messagesSlice && res.messages != null && !res.messages.isEmpty()) {
            TLRPC.Message tail = res.messages.get(res.messages.size() - 1);
            remoteSearchGlobalNextRate = res.next_rate;
            remoteSearchGlobalOffsetId = tail != null ? tail.id : 0;
            remoteSearchGlobalOffsetPeer = (tail != null && tail.peer_id != null)
                    ? mc.getInputPeer(tail.peer_id) : new TLRPC.TL_inputPeerEmpty();
            remoteSearchGlobalEndReached = (res.next_rate == 0 && remoteSearchGlobalOffsetId == 0);
        } else {
            remoteSearchGlobalEndReached = true;
        }
    }

    private void loadMoreRemoteSearchResults() {
        if (destroyed || !newsVisible || remoteSearchLoading || remoteSearchLoadingMore
                || remoteSearchGlobalEndReached || isSharedFloodWaitActive()
                || !ColgramNewsConfig.shouldTriggerRemoteSearch(searchQuery)) {
            return;
        }
        final String query = searchQuery;
        final int gen = remoteSearchGeneration;
        remoteSearchLoadingMore = true;
        final MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.TL_messages_searchGlobal req = new TLRPC.TL_messages_searchGlobal();
        req.broadcasts_only = true;
        req.q = query;
        req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        req.offset_rate = remoteSearchGlobalNextRate;
        req.offset_id = remoteSearchGlobalOffsetId;
        req.offset_peer = remoteSearchGlobalOffsetPeer != null
                ? remoteSearchGlobalOffsetPeer : new TLRPC.TL_inputPeerEmpty();
        req.limit = 25;

        final int[] holder = new int[1];
        int rid = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            if (holder[0] != 0) {
                activeReqIds.remove(holder[0]);
            }
            if (destroyed || gen != remoteSearchGeneration) {
                remoteSearchLoadingMore = false;
                return;
            }
            if (error == null && response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                List<FeedPost> more = new ArrayList<>();
                collectRemoteSearchMessages(mc, res, more);
                updateGlobalSearchPaginationCursor(mc, res, gen);
                safeExecute(() -> {
                    List<FeedPost> combined = mergeAndSortPosts(remoteSearchPosts, more);
                    AndroidUtilities.runOnUIThread(() -> {
                        remoteSearchLoadingMore = false;
                        if (destroyed || gen != remoteSearchGeneration) {
                            return;
                        }
                        remoteSearchPosts.clear();
                        remoteSearchPosts.addAll(combined);
                        applyChannelFilterAndNotify();
                        updateSubtitle();
                    });
                });
            } else {
                AndroidUtilities.runOnUIThread(() -> {
                    remoteSearchLoadingMore = false;
                    remoteSearchGlobalEndReached = true;
                });
            }
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        holder[0] = rid;
        if (rid != 0) {
            activeReqIds.add(rid);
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
            stripUnsafeChatsInPlace(res.chats);
            if (!res.chats.isEmpty()) {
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
            long hash = isSafeFullChat(chat) ? chat.access_hash : 0L;
            ChannelInfo ch = new ChannelInfo(did, chatId, hash, title, uname, msg.date);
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
            if (isSafeFullChat(chat) && chat.access_hash != 0L) {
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
     * Concurrency-capped (combined <= MAX_ACTIVE_FEED_RPCS = 2 across history + recs), paced (>= 350ms)
     * delta RPC scheduler with progressive UI streaming, shared flood-wait abort, and 18s watchdog.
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
            if (destroyed || !newsVisible || batchGeneration.get() != gen || finalized.get()) {
                return;
            }
            if (floodAborted.get() || isSharedFloodWaitActive()) {
                if (inFlight.get() == 0 && finalized.compareAndSet(false, true)) {
                    AndroidUtilities.runOnUIThread(this::clearBatchWatchdog);
                    finishBatch(channelSnap, fetched, manual, isPagination);
                }
                return;
            }
            if (combinedFeedInFlight.get() >= MAX_ACTIVE_FEED_RPCS || inFlight.get() >= MAX_ACTIVE_FEED_RPCS) {
                return;
            }
            int idx = nextIndex.getAndIncrement();
            if (idx >= totalTargets) {
                if (inFlight.get() == 0 && finalized.compareAndSet(false, true)) {
                    AndroidUtilities.runOnUIThread(this::clearBatchWatchdog);
                    finishBatch(channelSnap, fetched, manual, isPagination);
                }
                return;
            }
            final ChannelInfo ch = targets.get(idx);
            TLRPC.InputPeer peer = resolveChannelInputPeer(mc, ch.dialogId, ch.chatId, ch.accessHash);
            if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
                completedCount.incrementAndGet();
                uiHandler.postDelayed(pumpRef[0], 30L);
                return;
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
            combinedFeedInFlight.incrementAndGet();
            final int[] reqIdHolder = new int[1];
            int reqId = cm.sendRequest(req, (response, error) -> {
                int doneId = reqIdHolder[0];
                if (doneId != 0) {
                    activeReqIds.remove(doneId);
                    batchReqIds.remove(doneId);
                }
                combinedFeedInFlight.updateAndGet(v -> Math.max(0, v - 1));
                if (!destroyed && batchGeneration.get() == gen) {
                    if (error == null && response instanceof TLRPC.messages_Messages) {
                        TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                        if (res.chats != null && !res.chats.isEmpty()) {
                            for (int c = 0; c < res.chats.size(); c++) {
                                cacheChat(res.chats.get(c));
                            }
                            stripUnsafeChatsInPlace(res.chats);
                            if (!res.chats.isEmpty()) {
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (!destroyed) {
                                        try {
                                            mc.putChats(res.chats, false);
                                            MessagesStorage.getInstance(currentAccount).putUsersAndChats(res.users, res.chats, true, true);
                                        } catch (Throwable ignored) {}
                                    }
                                });
                            }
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
                            persistChannelBatchToStorage(mc, ch.dialogId, res);
                            if (isPagination && (minReturnedId <= 1 || res.messages.size() < limitPerChannel)) {
                                AndroidUtilities.runOnUIThread(() -> exhaustedDialogs.add(ch.dialogId));
                            }
                        } else if (isPagination) {
                            AndroidUtilities.runOnUIThread(() -> exhaustedDialogs.add(ch.dialogId));
                        }
                    } else if (error != null && !TextUtils.isEmpty(error.text)) {
                        int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                        if (floodSec > 0) {
                            floodAborted.set(true);
                            recordSharedFloodWait(floodSec);
                        }
                    }
                }

                int done = completedCount.incrementAndGet();
                int remainingInFlight = inFlight.decrementAndGet();

                if (!isPagination && !destroyed && batchGeneration.get() == gen
                        && !fetched.isEmpty() && (!hasAnyPosts || (done % 2 == 0))) {
                    flushPartialPostsToUi(fetched);
                }

                if (destroyed || batchGeneration.get() != gen) {
                    return;
                }
                if (!floodAborted.get() && !isSharedFloodWaitActive() && nextIndex.get() < totalTargets) {
                    uiHandler.postDelayed(pumpRef[0], RPC_PACE_DELAY_MS);
                } else if (remainingInFlight == 0 && (floodAborted.get() || isSharedFloodWaitActive() || nextIndex.get() >= totalTargets)) {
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
            if (!floodAborted.get() && nextIndex.get() < totalTargets
                    && combinedFeedInFlight.get() < MAX_ACTIVE_FEED_RPCS) {
                uiHandler.postDelayed(pumpRef[0], RPC_PACE_DELAY_MS);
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
       Message Parsing, Real AnimatedEmojiSpan + Entity-Preserving Rich Text,
       Off-UI Pre-Decoded Media Extraction & Working Reactions
       ========================================================================= */

    private static FeedPost toFeedPost(int account, ChannelInfo ch, TLRPC.Message msg, @Nullable MessageObject existingMo) {
        return toFeedPost(account, ch, msg, existingMo, false);
    }

    private static FeedPost toFeedPost(int account, ChannelInfo ch, TLRPC.Message msg, @Nullable MessageObject existingMo, boolean isRecommended) {
        if (ch == null || msg == null || msg instanceof TLRPC.TL_messageService) {
            return null;
        }
        String rawText = msg.message != null ? msg.message : "";
        String trimmedText = rawText.trim();
        int leadingTrim = 0;
        while (leadingTrim < rawText.length() && Character.isWhitespace(rawText.charAt(leadingTrim))) {
            leadingTrim++;
        }
        ArrayList<TLRPC.MessageEntity> shiftedEntities = shiftEntitiesForTrim(msg.entities, leadingTrim, trimmedText.length());

        MessageObject parentMo = existingMo;
        if (parentMo == null) {
            try {
                ensureChannelPeerId(msg, ch.chatId);
                msg.dialog_id = ch.dialogId;
                parentMo = new MessageObject(account, msg, false, false);
            } catch (Throwable ignored) {}
        }
        List<MediaItem> mediaList = extractMediaItems(msg, parentMo);
        AttachmentSummary attachment = extractAttachmentSummary(msg.media);
        if (trimmedText.isEmpty() && mediaList.isEmpty() && attachment == null) {
            return null;
        }

        CharSequence formatted = buildFormattedText(trimmedText, shiftedEntities, null);
        CharSequence compactRich = buildCompactRichPreview(trimmedText, shiftedEntities, null);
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
                trimmedText,
                shiftedEntities,
                formatted,
                compactRich,
                parentMo,
                null,
                mediaList,
                attachment,
                reactions,
                msg.views,
                hasComments,
                commentsCount,
                isRecommended);
    }

    @Nullable
    private static ArrayList<TLRPC.MessageEntity> shiftEntitiesForTrim(
            @Nullable ArrayList<TLRPC.MessageEntity> src, int trimStart, int maxLen) {
        if (src == null || src.isEmpty() || maxLen <= 0) {
            return null;
        }
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>(src.size());
        for (int i = 0; i < src.size(); i++) {
            TLRPC.MessageEntity e = src.get(i);
            if (e == null || e.length <= 0) {
                continue;
            }
            int ns = Math.max(0, e.offset - trimStart);
            int ne = Math.min(maxLen, (e.offset + e.length) - trimStart);
            if (ne > ns) {
                TLRPC.MessageEntity copy = cloneEntityWithRange(e, ns, ne - ns);
                if (copy != null) {
                    out.add(copy);
                }
            }
        }
        return out.isEmpty() ? null : out;
    }

    @Nullable
    private static ArrayList<TLRPC.MessageEntity> remapEntitiesForCompact(
            @Nullable ArrayList<TLRPC.MessageEntity> src, ColgramNewsConfig.CompactPreviewMap map) {
        if (src == null || src.isEmpty() || map == null || TextUtils.isEmpty(map.text)) {
            return null;
        }
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>(src.size());
        for (int i = 0; i < src.size(); i++) {
            TLRPC.MessageEntity e = src.get(i);
            if (e == null || e.length <= 0) {
                continue;
            }
            int s = map.mapOffset(e.offset);
            int end = map.mapOffset(e.offset + e.length);
            if (end > s && end <= map.text.length()) {
                TLRPC.MessageEntity copy = cloneEntityWithRange(e, s, end - s);
                if (copy != null) {
                    out.add(copy);
                }
            }
        }
        return out.isEmpty() ? null : out;
    }

    @Nullable
    private static TLRPC.MessageEntity cloneEntityWithRange(TLRPC.MessageEntity src, int newOffset, int newLength) {
        if (src == null || newLength <= 0) {
            return null;
        }
        TLRPC.MessageEntity dst;
        if (src instanceof TLRPC.TL_messageEntityCustomEmoji) {
            TLRPC.TL_messageEntityCustomEmoji ce = new TLRPC.TL_messageEntityCustomEmoji();
            ce.document_id = ((TLRPC.TL_messageEntityCustomEmoji) src).document_id;
            ce.document = ((TLRPC.TL_messageEntityCustomEmoji) src).document;
            dst = ce;
        } else if (src instanceof TLRPC.TL_messageEntityBold) {
            dst = new TLRPC.TL_messageEntityBold();
        } else if (src instanceof TLRPC.TL_messageEntityItalic) {
            dst = new TLRPC.TL_messageEntityItalic();
        } else if (src instanceof TLRPC.TL_messageEntityUnderline) {
            dst = new TLRPC.TL_messageEntityUnderline();
        } else if (src instanceof TLRPC.TL_messageEntityStrike) {
            dst = new TLRPC.TL_messageEntityStrike();
        } else if (src instanceof TLRPC.TL_messageEntityCode) {
            dst = new TLRPC.TL_messageEntityCode();
        } else if (src instanceof TLRPC.TL_messageEntitySpoiler) {
            dst = new TLRPC.TL_messageEntitySpoiler();
        } else if (src instanceof TLRPC.TL_messageEntityUrl) {
            dst = new TLRPC.TL_messageEntityUrl();
        } else if (src instanceof TLRPC.TL_messageEntityTextUrl) {
            TLRPC.TL_messageEntityTextUrl tu = new TLRPC.TL_messageEntityTextUrl();
            tu.url = src.url;
            dst = tu;
        } else if (src instanceof TLRPC.TL_messageEntityMention) {
            dst = new TLRPC.TL_messageEntityMention();
        } else if (src instanceof TLRPC.TL_messageEntityHashtag) {
            dst = new TLRPC.TL_messageEntityHashtag();
        } else if (src instanceof TLRPC.TL_messageEntityCashtag) {
            dst = new TLRPC.TL_messageEntityCashtag();
        } else if (src instanceof TLRPC.TL_messageEntityBotCommand) {
            dst = new TLRPC.TL_messageEntityBotCommand();
        } else if (src instanceof TLRPC.TL_messageEntityEmail) {
            dst = new TLRPC.TL_messageEntityEmail();
        } else if (src instanceof TLRPC.TL_messageEntityMentionName) {
            TLRPC.TL_messageEntityMentionName mn = new TLRPC.TL_messageEntityMentionName();
            mn.user_id = ((TLRPC.TL_messageEntityMentionName) src).user_id;
            dst = mn;
        } else {
            return null;
        }
        dst.offset = newOffset;
        dst.length = newLength;
        dst.url = src.url;
        dst.language = src.language;
        return dst;
    }

    private static CharSequence buildFormattedText(String rawText, @Nullable ArrayList<TLRPC.MessageEntity> entities) {
        return buildFormattedText(rawText, entities, null);
    }

    private static CharSequence buildFormattedText(
            String rawText,
            @Nullable ArrayList<TLRPC.MessageEntity> entities,
            @Nullable Paint.FontMetricsInt fontMetrics) {
        if (TextUtils.isEmpty(rawText)) {
            return "";
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(rawText);
        if (entities != null && !entities.isEmpty()) {
            try {
                MessageObject.addEntitiesToText(sb, entities, false, true, false, false);
            } catch (Throwable ignored) {}
        }
        CharSequence withEmoji = sb;
        try {
            withEmoji = Emoji.replaceEmoji(sb, fontMetrics, false);
        } catch (Throwable ignored) {}
        if (entities != null && !entities.isEmpty()) {
            try {
                return MessageObject.replaceAnimatedEmoji(withEmoji, entities, fontMetrics);
            } catch (Throwable ignored) {}
        }
        return withEmoji;
    }

    private static CharSequence buildCompactRichPreview(
            String rawText,
            @Nullable ArrayList<TLRPC.MessageEntity> entities,
            @Nullable Paint.FontMetricsInt fontMetrics) {
        if (TextUtils.isEmpty(rawText)) {
            return "";
        }
        ColgramNewsConfig.CompactPreviewMap map = ColgramNewsConfig.buildCompactPreviewWithMap(rawText);
        if (TextUtils.isEmpty(map.text)) {
            return "";
        }
        ArrayList<TLRPC.MessageEntity> remapped = remapEntitiesForCompact(entities, map);
        return buildFormattedText(map.text, remapped, fontMetrics);
    }

    private static CharSequence applySearchHighlight(CharSequence src, String query, int highlightBgColor) {
        if (TextUtils.isEmpty(src) || TextUtils.isEmpty(query)) {
            return src;
        }
        String lowerSrc = src.toString().toLowerCase(Locale.ROOT);
        String lowerQ = query.toLowerCase(Locale.ROOT);
        int idx = lowerSrc.indexOf(lowerQ);
        if (idx < 0) {
            return src;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(src);
        int matches = 0;
        while (idx >= 0 && matches < 4) {
            int end = Math.min(sb.length(), idx + lowerQ.length());
            if (end > idx) {
                sb.setSpan(new BackgroundColorSpan(highlightBgColor), idx, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            matches++;
            idx = lowerSrc.indexOf(lowerQ, end);
        }
        return sb;
    }

    private static List<MediaItem> extractMediaItems(TLRPC.Message msg, @Nullable Object parentObject) {
        if (msg == null || msg.media == null || msg.media instanceof TLRPC.TL_messageMediaEmpty) {
            return Collections.emptyList();
        }
        return extractMediaFromMessageMedia(msg.media, msg, parentObject != null ? parentObject : msg);
    }

    private static List<MediaItem> extractMediaFromMessageMedia(
            @Nullable TLRPC.MessageMedia media, TLRPC.Message msg, Object owner) {
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty) {
            return Collections.emptyList();
        }
        if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null && media.photo.sizes != null) {
            TLRPC.PhotoSize compact = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.dp(160));
            TLRPC.PhotoSize full = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.dp(400));
            TLRPC.PhotoSize stripped = findStrippedOrCachedSize(media.photo.sizes);
            if (compact != null || full != null || stripped != null) {
                TLRPC.PhotoSize ref = full != null ? full : compact;
                int w = ref != null ? ref.w : 0;
                int h = ref != null ? ref.h : 0;
                BitmapDrawable preDecoded = decodeStrippedThumb(stripped);
                return Collections.singletonList(new MediaItem(
                        false, false, 0, w, h, media.photo, compact, full, stripped,
                        null, null, null, msg, owner, preDecoded));
            }
        } else if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            MediaItem docItem = buildDocumentMediaItem(media.document, msg, owner);
            if (docItem != null) {
                return Collections.singletonList(docItem);
            }
        } else if (media instanceof TLRPC.TL_messageMediaWebPage
                && media.webpage instanceof TLRPC.TL_webPage) {
            TLRPC.WebPage wp = media.webpage;
            if (wp.photo != null && wp.photo.sizes != null) {
                TLRPC.Photo photo = wp.photo;
                TLRPC.PhotoSize compact = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.dp(160));
                TLRPC.PhotoSize full = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, AndroidUtilities.dp(400));
                TLRPC.PhotoSize stripped = findStrippedOrCachedSize(photo.sizes);
                if (compact != null || full != null || stripped != null) {
                    TLRPC.PhotoSize ref = full != null ? full : compact;
                    BitmapDrawable preDecoded = decodeStrippedThumb(stripped);
                    return Collections.singletonList(new MediaItem(
                            false, false, 0, ref != null ? ref.w : 0, ref != null ? ref.h : 0,
                            photo, compact, full, stripped, null, null, null, msg, wp, preDecoded));
                }
            } else if (wp.document != null) {
                MediaItem docItem = buildDocumentMediaItem(wp.document, msg, wp);
                if (docItem != null) {
                    return Collections.singletonList(docItem);
                }
            }
        } else if (media instanceof TLRPC.TL_messageMediaPaidMedia && media.extended_media != null) {
            List<MediaItem> out = new ArrayList<>();
            for (int i = 0; i < media.extended_media.size(); i++) {
                TLRPC.MessageExtendedMedia em = media.extended_media.get(i);
                if (em instanceof TLRPC.TL_messageExtendedMedia && ((TLRPC.TL_messageExtendedMedia) em).media != null) {
                    out.addAll(extractMediaFromMessageMedia(((TLRPC.TL_messageExtendedMedia) em).media, msg, owner));
                } else if (em instanceof TLRPC.TL_messageExtendedMediaPreview) {
                    TLRPC.TL_messageExtendedMediaPreview prev = (TLRPC.TL_messageExtendedMediaPreview) em;
                    if (prev.thumb != null) {
                        BitmapDrawable preDecoded = decodeStrippedThumb(prev.thumb);
                        out.add(new MediaItem(
                                prev.video_duration > 0, false, prev.video_duration,
                                prev.w, prev.h, null, null, null, prev.thumb,
                                null, null, null, msg, owner, preDecoded));
                    }
                }
            }
            return out;
        }
        return Collections.emptyList();
    }

    @Nullable
    private static MediaItem buildDocumentMediaItem(TLRPC.Document doc, TLRPC.Message msg, Object owner) {
        if (doc == null) {
            return null;
        }
        boolean isVideo = MessageObject.isVideoDocument(doc) || MessageObject.isGifDocument(doc);
        boolean isRound = isRoundVideoDoc(doc);
        boolean isSticker = MessageObject.isStickerDocument(doc) || MessageObject.isAnimatedStickerDocument(doc);
        boolean isImage = doc.mime_type != null && doc.mime_type.startsWith("image/");
        if (!isVideo && !isRound && !isImage && !isSticker) {
            return null;
        }
        TLRPC.PhotoSize compactThumb = doc.thumbs != null
                ? FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, AndroidUtilities.dp(160)) : null;
        TLRPC.PhotoSize fullThumb = doc.thumbs != null
                ? FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, AndroidUtilities.dp(400)) : null;
        TLRPC.PhotoSize stripped = doc.thumbs != null ? findStrippedOrCachedSize(doc.thumbs) : null;
        int dur = extractDurationSec(doc);
        int[] dims = extractDocumentDimensions(doc, fullThumb != null ? fullThumb : compactThumb);
        BitmapDrawable preDecoded = decodeStrippedThumb(stripped);
        return new MediaItem(
                isVideo || isRound, isRound, dur, dims[0], dims[1],
                null, null, null, stripped, doc, compactThumb, fullThumb, msg, owner, preDecoded);
    }

    private static int[] extractDocumentDimensions(TLRPC.Document doc, @Nullable TLRPC.PhotoSize thumb) {
        int w = 0;
        int h = 0;
        if (doc != null && doc.attributes != null) {
            for (int i = 0; i < doc.attributes.size(); i++) {
                TLRPC.DocumentAttribute a = doc.attributes.get(i);
                if (a != null && a.w > 0 && a.h > 0) {
                    w = a.w;
                    h = a.h;
                    break;
                }
            }
        }
        if ((w <= 0 || h <= 0) && thumb != null && thumb.w > 0 && thumb.h > 0) {
            w = thumb.w;
            h = thumb.h;
        }
        return new int[]{w, h};
    }

    private static TLRPC.PhotoSize findStrippedOrCachedSize(ArrayList<TLRPC.PhotoSize> sizes) {
        if (sizes == null) {
            return null;
        }
        TLRPC.PhotoSize stripped = null;
        for (int i = 0; i < sizes.size(); i++) {
            TLRPC.PhotoSize ps = sizes.get(i);
            if (ps instanceof TLRPC.TL_photoCachedSize && ps.bytes != null && ps.bytes.length > 0) {
                return ps;
            }
            if (stripped == null && ps instanceof TLRPC.TL_photoStrippedSize && ps.bytes != null && ps.bytes.length > 0) {
                stripped = ps;
            }
        }
        return stripped;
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
            boolean isVisual = MessageObject.isVideoDocument(doc)
                    || MessageObject.isGifDocument(doc)
                    || MessageObject.isStickerDocument(doc)
                    || MessageObject.isAnimatedStickerDocument(doc)
                    || isRoundVideoDoc(doc)
                    || (doc.mime_type != null && doc.mime_type.startsWith("image/"));
            if (!isVisual) {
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
            if (rc.reaction instanceof TLRPC.TL_reactionEmoji) {
                String emoji = ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon;
                if (!TextUtils.isEmpty(emoji)) {
                    out.add(new ReactionPill(emoji, 0L, rc.reaction, rc.count, rc.chosen));
                }
            } else if (rc.reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                long docId = ((TLRPC.TL_reactionCustomEmoji) rc.reaction).document_id;
                if (docId != 0L) {
                    out.add(new ReactionPill("", docId, rc.reaction, rc.count, rc.chosen));
                }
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
       ML Kit LanguageDetector + Working Auto-Translate + Non-Premium Direct Route
       ========================================================================= */

    private boolean isPostForeign(FeedPost p, boolean targetRu) {
        if (p == null || TextUtils.isEmpty(p.plainText)) {
            return false;
        }
        String mlLang = detectedLangByStableId.get(p.stableId);
        return ColgramNewsConfig.isDetectedLangForeign(mlLang, p.plainText, targetRu);
    }

    private void scheduleLanguageDetectionForVisiblePosts() {
        if (destroyed || visiblePosts.isEmpty() || !LanguageDetector.hasSupport()) {
            return;
        }
        int first = layoutManager != null ? Math.max(0, layoutManager.findFirstVisibleItemPosition()) : 0;
        int last = layoutManager != null ? layoutManager.findLastVisibleItemPosition() : Math.min(12, visiblePosts.size() - 1);
        int limit = Math.min(adapter != null ? adapter.getItemCount() - 1 : visiblePosts.size() - 1, Math.max(first + 10, last + 4));
        int queued = 0;
        for (int ap = first; ap <= limit && queued < 8; ap++) {
            FeedPost p = adapter != null ? adapter.getPostAtAdapterPosition(ap) : null;
            if (p == null || TextUtils.isEmpty(p.plainText) || p.plainText.length() < 12) {
                continue;
            }
            if (detectedLangByStableId.containsKey(p.stableId) || !detectingLangIds.add(p.stableId)) {
                continue;
            }
            queued++;
            final long sid = p.stableId;
            final String sample = p.plainText.length() > 260 ? p.plainText.substring(0, 260) : p.plainText;
            LanguageDetector.detectLanguage(sample, lang -> {
                detectingLangIds.remove(sid);
                detectedLangByStableId.put(sid, lang != null ? lang : "und");
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    if (autoTranslateEnabled) {
                        translateVisibleForeignPostsIfNeeded();
                    } else if (!translateBannerDismissed && bannerRowIndex < 0 && TextUtils.isEmpty(searchQuery)) {
                        if (isPostForeign(p, isRuLocale())) {
                            bannerRowIndex = ColgramNewsConfig.computeBannerInsertIndex(visiblePosts.size());
                            if (adapter != null) {
                                adapter.notifyDataSetChanged();
                            }
                        }
                    }
                });
            }, err -> {
                detectingLangIds.remove(sid);
                detectedLangByStableId.put(sid, "und");
            });
        }
    }

    private boolean isShowingTranslationForPost(FeedPost post) {
        if (post == null || !translatedByStableId.containsKey(post.stableId)) {
            return false;
        }
        if (postShowOriginalIds.contains(post.stableId)) {
            return false;
        }
        return autoTranslateEnabled || postForceTranslatedIds.contains(post.stableId);
    }

    private void toggleInlinePostTranslation(FeedPost post) {
        if (post == null || destroyed || TextUtils.isEmpty(post.plainText)) {
            return;
        }
        if (isShowingTranslationForPost(post)) {
            postShowOriginalIds.add(post.stableId);
            postForceTranslatedIds.remove(post.stableId);
            notifyPostChanged(post.stableId);
            return;
        }
        postShowOriginalIds.remove(post.stableId);
        postForceTranslatedIds.add(post.stableId);
        if (translatedByStableId.containsKey(post.stableId)) {
            notifyPostChanged(post.stableId);
            return;
        }
        translateSinglePost(post, true, null);
    }

    private void notifyPostChanged(long stableId) {
        if (adapter != null) {
            int pos = adapter.findAdapterPositionForPost(stableId);
            if (pos >= 0) {
                adapter.notifyItemChanged(pos);
            }
        }
    }

    private void onEnableAutoTranslateFromBanner() {
        autoTranslateEnabled = true;
        translateBannerDismissed = false;
        postShowOriginalIds.clear();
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
        if (destroyed || !autoTranslateEnabled || visiblePosts.isEmpty() || adapter == null) {
            return;
        }
        scheduleLanguageDetectionForVisiblePosts();
        boolean targetRu = isRuLocale();
        int itemCount = adapter.getItemCount();
        int firstAdapter = layoutManager != null ? Math.max(0, layoutManager.findFirstVisibleItemPosition() - 2) : 0;
        int lastAdapter = layoutManager != null
                ? Math.min(itemCount - 1, layoutManager.findLastVisibleItemPosition() + 6)
                : Math.min(itemCount - 1, AUTO_TRANSLATE_BATCH_LIMIT + 2);
        int dispatched = 0;
        for (int adapterPos = firstAdapter; adapterPos <= lastAdapter && dispatched < AUTO_TRANSLATE_BATCH_LIMIT; adapterPos++) {
            FeedPost p = adapter.getPostAtAdapterPosition(adapterPos);
            if (p == null) {
                continue;
            }
            if (!translatedByStableId.containsKey(p.stableId)
                    && !translatingStableIds.contains(p.stableId)
                    && !postShowOriginalIds.contains(p.stableId)
                    && isPostForeign(p, targetRu)) {
                translateSinglePost(p, false, null);
                dispatched++;
            }
        }
    }

    private void translateSinglePost(FeedPost post, @Nullable Runnable onTranslatedUi) {
        translateSinglePost(post, false, onTranslatedUi);
    }

    private void translateSinglePost(FeedPost post, boolean userInitiated, @Nullable Runnable onTranslatedUi) {
        if (post == null || destroyed || TextUtils.isEmpty(post.plainText)) {
            return;
        }
        if (translatedByStableId.containsKey(post.stableId)) {
            postShowOriginalIds.remove(post.stableId);
            postForceTranslatedIds.add(post.stableId);
            notifyPostChanged(post.stableId);
            if (onTranslatedUi != null) {
                AndroidUtilities.runOnUIThread(onTranslatedUi);
            }
            return;
        }
        if (!translatingStableIds.add(post.stableId)) {
            return;
        }
        final String targetLang = isRuLocale() ? "ru" : "en";
        final boolean isPremium = UserConfig.getInstance(currentAccount).isPremium();

        /* Non-Premium accounts (or active flood-wait) skip doomed TL_messages_translateText RTT directly */
        if (!isPremium || isSharedFloodWaitActive()) {
            translateViaLocalAndAlternative(post, targetLang, userInitiated, onTranslatedUi);
            return;
        }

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
                    CharSequence formatted = buildFormattedText(out.text, out.entities, null);
                    CharSequence compactRich = buildCompactRichPreview(out.text, out.entities, null);
                    deliverTranslatedPost(post, new TranslatedPayload(out.text, out.entities, formatted, compactRich), onTranslatedUi);
                    return;
                }
            } else if (error != null && !TextUtils.isEmpty(error.text)) {
                int floodSec = ColgramNewsConfig.parseFloodWaitSeconds(error.text);
                if (floodSec > 0) {
                    recordSharedFloodWait(floodSec);
                }
            }
            translateViaLocalAndAlternative(post, targetLang, userInitiated, onTranslatedUi);
        }, ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        reqIdHolder[0] = reqId;
        if (reqId != 0) {
            activeReqIds.add(reqId);
        }
    }

    private void translateViaLocalAndAlternative(
            FeedPost post, String targetLang, boolean userInitiated, @Nullable Runnable onTranslatedUi) {
        ColgramLocalTranslator.translateAsync(resolveSafeContext(), post.plainText, "auto", targetLang,
                (ok, translatedText, rateLimited) -> {
                    if (destroyed) {
                        translatingStableIds.remove(post.stableId);
                        return;
                    }
                    if (ok && !TextUtils.isEmpty(translatedText)) {
                        CharSequence formatted = buildFormattedText(translatedText, null, null);
                        CharSequence compactRich = buildCompactRichPreview(translatedText, null, null);
                        deliverTranslatedPost(post, new TranslatedPayload(translatedText, null, formatted, compactRich), onTranslatedUi);
                        return;
                    }
                    /* Secondary fallback: native Telegram TranslateAlert2.alternativeTranslate */
                    String fromLang = detectedLangByStableId.get(post.stableId);
                    if (TextUtils.isEmpty(fromLang) || "und".equals(fromLang)) {
                        fromLang = "ru".equals(targetLang) ? "en" : "ru";
                    }
                    try {
                        TranslateAlert2.alternativeTranslate(post.plainText, fromLang, targetLang, (altText, altLimited) -> {
                            if (destroyed) {
                                translatingStableIds.remove(post.stableId);
                                return;
                            }
                            if (!TextUtils.isEmpty(altText)) {
                                CharSequence formatted = buildFormattedText(altText, null, null);
                                CharSequence compactRich = buildCompactRichPreview(altText, null, null);
                                deliverTranslatedPost(post, new TranslatedPayload(altText, null, formatted, compactRich), onTranslatedUi);
                            } else {
                                onTranslateFailed(post, userInitiated, onTranslatedUi);
                            }
                        });
                    } catch (Throwable ignored) {
                        onTranslateFailed(post, userInitiated, onTranslatedUi);
                    }
                });
    }

    private void onTranslateFailed(FeedPost post, boolean userInitiated, @Nullable Runnable onTranslatedUi) {
        translatingStableIds.remove(post.stableId);
        AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            if (userInitiated && !isFinishing()) {
                ColgramUiKit.showNotice(this, R.drawable.msg_translate,
                        isRuLocale() ? "Не удалось перевести публикацию" : "Could not translate post",
                        false);
            }
            if (onTranslatedUi != null) {
                onTranslatedUi.run();
            }
        });
    }

    private void deliverTranslatedPost(FeedPost post, TranslatedPayload payload, @Nullable Runnable onTranslatedUi) {
        translatingStableIds.remove(post.stableId);
        if (destroyed || payload == null || TextUtils.isEmpty(payload.plainText)) {
            return;
        }
        translatedByStableId.put(post.stableId, payload);
        AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            notifyPostChanged(post.stableId);
            if (onTranslatedUi != null) {
                onTranslatedUi.run();
            }
        });
    }

    private void openNativeTranslateAlert(FeedPost post) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || post == null || TextUtils.isEmpty(post.plainText)) {
            return;
        }
        String targetLang = isRuLocale() ? "ru" : "en";
        String fromLang = detectedLangByStableId.get(post.stableId);
        if ("und".equals(fromLang)) {
            fromLang = null;
        }
        MessagesController mc = MessagesController.getInstance(currentAccount);
        TLRPC.InputPeer peer = resolveChannelInputPeer(mc, post.dialogId, post.chatId, 0L);
        try {
            if (peer != null && !(peer instanceof TLRPC.TL_inputPeerEmpty) && post.msgId > 0) {
                TranslateAlert2.showAlert(
                        act, this, currentAccount, peer, post.msgId, false,
                        fromLang, targetLang, post.plainText, post.entities, false, null, null);
            } else {
                TranslateAlert2.showAlert(
                        act, this, currentAccount, fromLang, targetLang,
                        post.plainText, post.entities, false, null, null);
            }
        } catch (Throwable ignored) {
            toggleInlinePostTranslation(post);
        }
    }

    /* =========================================================================
       Filtering (Telegram Folders, Archive, Muted, Bookmarks, Added, For You)
       ========================================================================= */

    private List<MessagesController.DialogFilter> getChannelDialogFilters() {
        List<MessagesController.DialogFilter> out = new ArrayList<>();
        try {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            ArrayList<MessagesController.DialogFilter> filters = mc.getDialogFilters();
            AccountInstance ai = AccountInstance.getInstance(currentAccount);
            if (filters != null) {
                for (int i = 0; i < filters.size(); i++) {
                    MessagesController.DialogFilter f = filters.get(i);
                    if (f == null || f.id == 0 || TextUtils.isEmpty(f.name)) {
                        continue;
                    }
                    boolean hasAnyChannel = false;
                    for (int c = 0; c < channels.size(); c++) {
                        if (f.includesDialog(ai, channels.get(c).dialogId)) {
                            hasAnyChannel = true;
                            break;
                        }
                    }
                    if (hasAnyChannel) {
                        out.add(f);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    @Nullable
    private MessagesController.DialogFilter findDialogFilterById(int folderId) {
        if (folderId <= 0) {
            return null;
        }
        try {
            ArrayList<MessagesController.DialogFilter> filters = MessagesController.getInstance(currentAccount).getDialogFilters();
            if (filters != null) {
                for (int i = 0; i < filters.size(); i++) {
                    MessagesController.DialogFilter f = filters.get(i);
                    if (f != null && f.id == folderId) {
                        return f;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean isChannelEligibleForActiveFilters(ChannelInfo ch) {
        if (ch == null || hiddenChannelIds.contains(ch.dialogId)) {
            return false;
        }
        if (selectedFolderId == ColgramNewsConfig.FOLDER_ARCHIVED) {
            if (ch.folderId != 1) {
                return false;
            }
        } else if (!showArchivedChannels && ch.folderId == 1 && selectedFolderId == ColgramNewsConfig.FOLDER_ALL) {
            return false;
        }
        if (hideMutedChannels) {
            try {
                if (MessagesController.getInstance(currentAccount).isDialogMuted(ch.dialogId, 0L)) {
                    return false;
                }
            } catch (Throwable ignored) {}
        }
        if (selectedFolderId > 0) {
            MessagesController.DialogFilter filter = findDialogFilterById(selectedFolderId);
            if (filter != null && !filter.includesDialog(AccountInstance.getInstance(currentAccount), ch.dialogId)) {
                return false;
            }
        }
        if (activeTab == ColgramNewsConfig.TAB_ADDED
                && !ColgramNewsConfig.shouldIncludeInAddedTab(
                        ch.dialogId, true, false, addedFilterCustom, addedChannelIds)) {
            return false;
        }
        return true;
    }

    private boolean isDialogIncludedByFolderAndMute(long dialogId) {
        if (hiddenChannelIds.contains(dialogId)) {
            return false;
        }
        ChannelInfo ch = findChannelByDialogId(dialogId);
        if (selectedFolderId == ColgramNewsConfig.FOLDER_ARCHIVED) {
            return ch != null && ch.folderId == 1;
        }
        if (!showArchivedChannels && ch != null && ch.folderId == 1 && selectedFolderId == ColgramNewsConfig.FOLDER_ALL) {
            return false;
        }
        if (hideMutedChannels) {
            try {
                if (MessagesController.getInstance(currentAccount).isDialogMuted(dialogId, 0L)) {
                    return false;
                }
            } catch (Throwable ignored) {}
        }
        if (selectedFolderId > 0) {
            MessagesController.DialogFilter filter = findDialogFilterById(selectedFolderId);
            if (filter != null) {
                return filter.includesDialog(AccountInstance.getInstance(currentAccount), dialogId);
            }
        }
        return true;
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
            boolean show = (!channels.isEmpty() || !bookmarkedKeys.isEmpty())
                    && (showChannelStripPref || selectedChannelDialogId != 0L || showBookmarksOnly);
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
        TranslatedPayload tr = translatedByStableId.get(p.stableId);
        return p.channelTitle.toLowerCase(Locale.ROOT).contains(lowerQ)
                || p.channelUsername.toLowerCase(Locale.ROOT).contains(lowerQ)
                || p.plainText.toLowerCase(Locale.ROOT).contains(lowerQ)
                || (tr != null && tr.plainText.toLowerCase(Locale.ROOT).contains(lowerQ))
                || (p.attachment != null && p.attachment.title.toLowerCase(Locale.ROOT).contains(lowerQ));
    }

    private void applyChannelFilterAndNotify() {
        visiblePosts.clear();
        String q = searchQuery != null ? searchQuery.toLowerCase(Locale.ROOT) : "";
        boolean targetRu = isRuLocale();
        boolean hasForeign = false;

        if (!q.isEmpty()) {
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
                if (!isDialogIncludedByFolderAndMute(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                visiblePosts.add(p);
            }
        } else {
            List<FeedPost> subFiltered = new ArrayList<>();
            for (int i = 0; i < allPosts.size(); i++) {
                FeedPost p = allPosts.get(i);
                if (!isDialogIncludedByFolderAndMute(p.dialogId)) {
                    continue;
                }
                if (selectedChannelDialogId != 0L && p.dialogId != selectedChannelDialogId) {
                    continue;
                }
                subFiltered.add(p);
            }
            List<FeedPost> recFiltered = new ArrayList<>();
            if (selectedChannelDialogId == 0L && selectedFolderId == ColgramNewsConfig.FOLDER_ALL) {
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
            if (isPostForeign(visiblePosts.get(i), targetRu)) {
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
        } else if (!translateBannerDismissed) {
            scheduleLanguageDetectionForVisiblePosts();
        }
        blur3_InvalidateBlur();
    }

    /* =========================================================================
       Authentic Sliders Customization Sheet: Telegram Folders + Searchable RecyclerListView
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

        final Runnable[] populateChannelRowsRef = new Runnable[1];
        final Runnable[] syncRestoreHiddenRef = new Runnable[1];
        final Runnable[] rebuildFolderPillsRef = new Runnable[1];

        /* Section 1: Real Telegram Folders Filter Strip (MessagesController.getDialogFilters) */
        final HorizontalScrollView foldersScroll = new HorizontalScrollView(act);
        foldersScroll.setHorizontalScrollBarEnabled(false);
        final LinearLayout foldersRow = new LinearLayout(act);
        foldersRow.setOrientation(LinearLayout.HORIZONTAL);
        foldersRow.setGravity(Gravity.CENTER_VERTICAL);
        foldersScroll.addView(foldersRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(foldersScroll, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final List<MessagesController.DialogFilter> dialogFilters = getChannelDialogFilters();
        rebuildFolderPillsRef[0] = () -> {
            foldersRow.removeAllViews();
            addFolderFilterPill(act, nc, foldersRow, ru ? "Все каналы" : "All channels",
                    !showBookmarksOnly && selectedFolderId == ColgramNewsConfig.FOLDER_ALL, () -> {
                        showBookmarksOnly = false;
                        selectedFolderId = ColgramNewsConfig.FOLDER_ALL;
                        ColgramNewsConfig.setSelectedFolderId(resolveSafeContext(), selectedFolderId);
                        applyChannelFilterAndNotify();
                        rebuildFolderPillsRef[0].run();
                        if (populateChannelRowsRef[0] != null) populateChannelRowsRef[0].run();
                    });
            for (int i = 0; i < dialogFilters.size(); i++) {
                final MessagesController.DialogFilter df = dialogFilters.get(i);
                addFolderFilterPill(act, nc, foldersRow, df.name,
                        !showBookmarksOnly && selectedFolderId == df.id, () -> {
                            showBookmarksOnly = false;
                            selectedFolderId = df.id;
                            ColgramNewsConfig.setSelectedFolderId(resolveSafeContext(), selectedFolderId);
                            applyChannelFilterAndNotify();
                            rebuildFolderPillsRef[0].run();
                            if (populateChannelRowsRef[0] != null) populateChannelRowsRef[0].run();
                        });
            }
            addFolderFilterPill(act, nc, foldersRow, ru ? "Архив" : "Archive",
                    !showBookmarksOnly && selectedFolderId == ColgramNewsConfig.FOLDER_ARCHIVED, () -> {
                        showBookmarksOnly = false;
                        selectedFolderId = ColgramNewsConfig.FOLDER_ARCHIVED;
                        ColgramNewsConfig.setSelectedFolderId(resolveSafeContext(), selectedFolderId);
                        applyChannelFilterAndNotify();
                        rebuildFolderPillsRef[0].run();
                        if (populateChannelRowsRef[0] != null) populateChannelRowsRef[0].run();
                    });
            addFolderFilterPill(act, nc, foldersRow,
                    (ru ? "Закладки (" : "Saved (") + bookmarkedKeys.size() + ")",
                    showBookmarksOnly, () -> {
                        showBookmarksOnly = !showBookmarksOnly;
                        applyChannelFilterAndNotify();
                        if (activeBottomSheet != null) {
                            activeBottomSheet.dismiss();
                        }
                    });
        };
        rebuildFolderPillsRef[0].run();

        /* Section 2: Feed Toggles (clean native TG style — zero Koliti promo banner in Sliders) */
        if (!focusChannelPicker) {
            content.addView(buildSheetToggleRow(act, nc,
                    ru ? "Компактный дайджест" : "Compact digest mode",
                    ru ? "Плотное отображение публикаций" : "Dense list layout like Telegram Premium",
                    compactMode, this::toggleCompactMode),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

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
                    ru ? "Скрыть каналы без звука" : "Hide muted channels",
                    ru ? "Убирать замьюченные каналы из ленты" : "Exclude muted channels from News",
                    hideMutedChannels, () -> {
                        hideMutedChannels = !hideMutedChannels;
                        ColgramNewsConfig.setHideMutedChannels(resolveSafeContext(), hideMutedChannels);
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

            final TextView restoreHiddenBtn = makeSheetPill(act, nc, "", false);
            syncRestoreHiddenRef[0] = () -> {
                if (hiddenChannelIds.isEmpty()) {
                    restoreHiddenBtn.setVisibility(View.GONE);
                } else {
                    restoreHiddenBtn.setText(ru
                            ? ("Показать скрытые каналы (" + hiddenChannelIds.size() + ")")
                            : ("Restore hidden channels (" + hiddenChannelIds.size() + ")"));
                    restoreHiddenBtn.setVisibility(View.VISIBLE);
                }
            };
            syncRestoreHiddenRef[0].run();
            restoreHiddenBtn.setOnClickListener(v -> {
                hiddenChannelIds.clear();
                ColgramNewsConfig.clearHiddenChannels(resolveSafeContext());
                applyChannelFilterAndNotify();
                updateSubtitle();
                syncRestoreHiddenRef[0].run();
                if (populateChannelRowsRef[0] != null) {
                    populateChannelRowsRef[0].run();
                }
                ColgramUiKit.showNotice(this, R.drawable.msg_unmute,
                        ru ? "Скрытые каналы возвращены в ленту" : "Hidden channels restored", false);
            });
            content.addView(restoreHiddenBtn, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            final TextView clearBookmarksBtn = makeSheetPill(act, nc, "", false);
            final Runnable[] syncClearBookmarksRef = new Runnable[1];
            syncClearBookmarksRef[0] = () -> {
                if (bookmarkedKeys.isEmpty()) {
                    clearBookmarksBtn.setVisibility(View.GONE);
                } else {
                    clearBookmarksBtn.setText(ru
                            ? ("Очистить закладки (" + bookmarkedKeys.size() + ")")
                            : ("Clear bookmarks (" + bookmarkedKeys.size() + ")"));
                    clearBookmarksBtn.setVisibility(View.VISIBLE);
                }
            };
            syncClearBookmarksRef[0].run();
            clearBookmarksBtn.setOnClickListener(v -> {
                if (bookmarkedKeys.isEmpty()) return;
                int count = bookmarkedKeys.size();
                ColgramUiKit.showConfirmSheet(
                        act, resourceProvider, R.drawable.msg_delete,
                        ru ? "Очистить закладки?" : "Clear bookmarks?",
                        ru
                                ? ("Будет удалено сохранённых закладок: " + count + ". Скрытые каналы останутся без изменений.")
                                : ("Remove " + count + " saved bookmarks? Hidden channels will not be changed."),
                        ru ? "Очистить" : "Clear", true, () -> {
                            bookmarkedKeys.clear();
                            ColgramNewsConfig.clearBookmarks(resolveSafeContext());
                            if (showBookmarksOnly) {
                                showBookmarksOnly = false;
                            }
                            rebuildChannelChips();
                            applyChannelFilterAndNotify();
                            updateSubtitle();
                            syncClearBookmarksRef[0].run();
                            rebuildFolderPillsRef[0].run();
                            ColgramUiKit.showNotice(this, R.drawable.msg_clear,
                                    ru ? "Закладки ленты очищены" : "Bookmarks cleared", false);
                        },
                        LocaleController.getString(R.string.Cancel), null);
            });
            content.addView(clearBookmarksBtn, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        /* Section 3: Searchable RecyclerListView Channel Picker for "Добавлены" */
        TextView secTitle = new TextView(act);
        final Runnable updateSecTitle = () -> {
            if (!addedFilterCustom) {
                secTitle.setText(ru
                        ? ("Каналы в «Добавлены» (все: " + channels.size() + ")")
                        : ("Channels in \"Added\" (all: " + channels.size() + ")"));
            } else {
                secTitle.setText(ru
                        ? ("Каналы в «Добавлены» (" + addedChannelIds.size() + "/" + channels.size() + ")")
                        : ("Channels in \"Added\" (" + addedChannelIds.size() + "/" + channels.size() + ")"));
            }
        };
        updateSecTitle.run();
        secTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        secTitle.setTypeface(AndroidUtilities.bold());
        secTitle.setTextColor(nc.segmentActiveText);
        content.addView(secTitle, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 4, 2, 8));

        /* Live search input for Sliders channel list */
        LinearLayout chSearchWrap = new LinearLayout(act);
        chSearchWrap.setOrientation(LinearLayout.HORIZONTAL);
        chSearchWrap.setGravity(Gravity.CENTER_VERTICAL);
        chSearchWrap.setPadding(dp(12), 0, dp(10), 0);
        chSearchWrap.setBackground(ColgramUiKit.makeRoundedBg(nc.searchBg, 999f, nc.glassStroke, 0.5f));
        ImageView chSearchIc = new ImageView(act);
        chSearchIc.setImageResource(R.drawable.msg_search);
        chSearchIc.setColorFilter(new PorterDuffColorFilter(nc.metaText, PorterDuff.Mode.SRC_IN));
        chSearchWrap.addView(chSearchIc, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        final EditText chSearchInput = new EditText(act);
        chSearchInput.setBackground(null);
        chSearchInput.setSingleLine(true);
        chSearchInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        chSearchInput.setTextColor(nc.titleText);
        chSearchInput.setHintTextColor(nc.metaText);
        chSearchInput.setHint(ru ? "Фильтр каналов…" : "Filter channels…");
        chSearchWrap.addView(chSearchInput, LayoutHelper.createLinear(0, 36, 1f));
        content.addView(chSearchWrap, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, 36, 0, 0, 0, 8));

        LinearLayout bulkRow = new LinearLayout(act);
        bulkRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView selectAllBtn = makeSheetPill(act, nc, ru ? "Добавить все" : "Select all", false);
        TextView clearAllBtn = makeSheetPill(act, nc, ru ? "Очистить" : "Clear", false);
        bulkRow.addView(selectAllBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        bulkRow.addView(clearAllBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
        content.addView(bulkRow, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final List<ChannelInfo> filteredSheetChannels = new ArrayList<>();
        final String[] sheetQueryHolder = new String[]{""};

        final RecyclerListView sheetChannelsRv = new RecyclerListView(act, resourceProvider);
        sheetChannelsRv.setLayoutManager(new LinearLayoutManager(act, LinearLayoutManager.VERTICAL, false));
        sheetChannelsRv.setNestedScrollingEnabled(true);
        sheetChannelsRv.setOnTouchListener((v, ev) -> {
            if (ev != null && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            }
            return false;
        });

        final RecyclerListView.SelectionAdapter sheetChannelsAdapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public int getItemCount() {
                return Math.max(1, filteredSheetChannels.size());
            }

            @Override
            public int getItemViewType(int position) {
                return filteredSheetChannels.isEmpty() ? 1 : 0;
            }

            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return holder.getItemViewType() == 0;
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                if (viewType == 1) {
                    TextView noneTv = new TextView(act);
                    noneTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                    noneTv.setTextColor(nc.metaText);
                    noneTv.setGravity(Gravity.CENTER);
                    noneTv.setPadding(dp(8), dp(18), dp(8), dp(18));
                    noneTv.setLayoutParams(new RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    return new RecyclerListView.Holder(noneTv);
                }
                SheetChannelRow row = new SheetChannelRow(act);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(6);
                row.setLayoutParams(lp);
                return new RecyclerListView.Holder(row);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                if (holder.getItemViewType() == 1) {
                    TextView tv = (TextView) holder.itemView;
                    tv.setText(channels.isEmpty()
                            ? (ru ? "Подписанных каналов пока нет" : "No subscribed channels yet")
                            : (ru ? "Каналы не найдены" : "No matching channels"));
                    return;
                }
                ChannelInfo ch = filteredSheetChannels.get(position);
                boolean isAdded = ColgramNewsConfig.isChannelSelectedInAddedSheet(
                        ch.dialogId, addedFilterCustom, addedChannelIds);
                boolean isHidden = hiddenChannelIds.contains(ch.dialogId);
                TLRPC.Chat chat = resolveChatForDisplay(ch.chatId);
                ((SheetChannelRow) holder.itemView).bind(ch, chat, isAdded, isHidden, nc, pal, () -> {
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
                }, () -> {
                    toggleAddedChannel(ch.dialogId, ch.title);
                    if (populateChannelRowsRef[0] != null) {
                        populateChannelRowsRef[0].run();
                    }
                });
            }
        };
        sheetChannelsRv.setAdapter(sheetChannelsAdapter);
        int rvHeightDp = channels.isEmpty() ? 72 : Math.min(264, Math.max(120, channels.size() * 54));
        content.addView(sheetChannelsRv, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, rvHeightDp, 0, 0, 0, 8));

        final Runnable populateChannelRows = () -> {
            updateSecTitle.run();
            if (syncRestoreHiddenRef[0] != null) {
                syncRestoreHiddenRef[0].run();
            }
            filteredSheetChannels.clear();
            String q = sheetQueryHolder[0];
            for (int i = 0; i < channels.size(); i++) {
                ChannelInfo ch = channels.get(i);
                if (!TextUtils.isEmpty(q)) {
                    boolean match = ch.title.toLowerCase(Locale.ROOT).contains(q)
                            || ch.username.toLowerCase(Locale.ROOT).contains(q);
                    if (!match) {
                        continue;
                    }
                }
                filteredSheetChannels.add(ch);
            }
            sheetChannelsAdapter.notifyDataSetChanged();
        };
        populateChannelRowsRef[0] = populateChannelRows;

        chSearchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                sheetQueryHolder[0] = s != null ? s.toString().trim().toLowerCase(Locale.ROOT) : "";
                populateChannelRowsRef[0].run();
            }
        });

        selectAllBtn.setOnClickListener(v -> {
            addedFilterCustom = false;
            addedChannelIds.clear();
            ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), false);
            ColgramNewsConfig.setAddedChannels(resolveSafeContext(), addedChannelIds);
            applyChannelFilterAndNotify();
            populateChannelRowsRef[0].run();
        });
        clearAllBtn.setOnClickListener(v -> {
            addedChannelIds.clear();
            addedFilterCustom = true;
            ColgramNewsConfig.setAddedFilterCustom(resolveSafeContext(), true);
            ColgramNewsConfig.setAddedChannels(resolveSafeContext(), addedChannelIds);
            applyChannelFilterAndNotify();
            populateChannelRowsRef[0].run();
        });
        populateChannelRowsRef[0].run();

        /* Clean Sliders Footer Guide Entry (keeps guide_news_help spotlight tag out of Search pill!) */
        LinearLayout guideFooter = new LinearLayout(act);
        guideFooter.setOrientation(LinearLayout.HORIZONTAL);
        guideFooter.setGravity(Gravity.CENTER_VERTICAL);
        guideFooter.setPadding(dp(12), dp(10), dp(12), dp(10));
        guideFooter.setBackground(ColgramUiKit.makeRoundedBg(nc.cardSurface, 12f, nc.glassStroke, 0.7f));
        searchGuideBtn = new ImageView(act);
        searchGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_help");
        searchGuideBtn.setImageResource(R.drawable.msg_info);
        searchGuideBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        searchGuideBtn.setColorFilter(new PorterDuffColorFilter(nc.accentBlue, PorterDuff.Mode.SRC_IN));
        guideFooter.addView(searchGuideBtn, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));
        TextView guideFooterTv = new TextView(act);
        guideFooterTv.setText(ru ? "Как устроены «Новости»" : "How News works");
        guideFooterTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        guideFooterTv.setTypeface(AndroidUtilities.bold());
        guideFooterTv.setTextColor(nc.segmentActiveText);
        guideFooter.addView(guideFooterTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        guideFooter.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(chSearchInput);
            if (activeBottomSheet != null) {
                activeBottomSheet.dismiss();
            }
            openNewsGuide();
        });
        content.addView(guideFooter, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 2));

        if (activeBottomSheet != null) {
            try {
                activeBottomSheet.dismiss();
            } catch (Throwable ignored) {}
        }
        activeBottomSheet = ColgramUiKit.showCustomViewSheet(
                act, resourceProvider, R.drawable.msg_customize,
                ru ? "Настройка «Новостей»" : "Customize News",
                ru ? "Папки Telegram, каналы, формат ленты и перевод" : "Telegram folders, channels, layout, and translation",
                content,
                ru ? "Готово" : "Done", sheet -> {
                    AndroidUtilities.hideKeyboard(chSearchInput);
                    return true;
                },
                ru ? "Обновить ленту" : "Refresh feed", sheet -> {
                    AndroidUtilities.hideKeyboard(chSearchInput);
                    refreshFromNetwork(true);
                    return true;
                },
                null, true, false);
    }

    private void addFolderFilterPill(
            Activity act, NewsColors nc, LinearLayout row, String label, boolean active, Runnable onClick) {
        TextView tv = makeSheetPill(act, nc, label, active);
        tv.setSingleLine(true);
        tv.setMinHeight(dp(34));
        tv.setPadding(dp(13), dp(6), dp(13), dp(6));
        tv.setOnClickListener(v -> onClick.run());
        row.addView(tv, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 7, 0));
    }

    private final class SheetChannelRow extends LinearLayout {
        private final GradientDrawable rowBg = new GradientDrawable();
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final TextView nameTv;
        private final TextView subTv;
        private final ImageView hideBtn;
        private final TextView checkPill;
        private final GradientDrawable checkBg = new GradientDrawable();

        SheetChannelRow(Context context) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(10), dp(8), dp(10), dp(8));
            rowBg.setCornerRadius(dp(12));
            setBackground(rowBg);

            avatarView = registerNewsImageView(new BackupImageView(context));
            avatarView.setRoundRadius(dp(15));
            addView(avatarView, LayoutHelper.createLinear(30, 30, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

            LinearLayout col = new LinearLayout(context);
            col.setOrientation(VERTICAL);
            nameTv = new TextView(context);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            nameTv.setTypeface(AndroidUtilities.bold());
            nameTv.setMaxLines(1);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(nameTv);

            subTv = new TextView(context);
            subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subTv.setMaxLines(1);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(subTv);
            addView(col, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            hideBtn = new ImageView(context);
            hideBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            hideBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
            addView(hideBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));

            checkPill = new TextView(context);
            checkPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            checkPill.setTypeface(AndroidUtilities.bold());
            checkPill.setGravity(Gravity.CENTER);
            checkBg.setCornerRadius(dp(999));
            checkPill.setBackground(checkBg);
            addView(checkPill, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL));
        }

        void bind(ChannelInfo ch, @Nullable TLRPC.Chat chat, boolean isAdded, boolean isHidden,
                  NewsColors nc, ColgramAeroStyler.Palette pal, Runnable onHide, Runnable onToggle) {
            boolean ru = isRuLocale();
            rowBg.setColor(isAdded ? nc.segmentActiveBg : nc.cardSurface);
            rowBg.setStroke(Math.max(1, dp(0.7f)), isAdded ? nc.accentBlue : nc.glassStroke);
            bindChannelAvatar(avatarView, avatarDrawable, chat, ch.chatId, ch.title);
            nameTv.setText(ch.title);
            nameTv.setTextColor(isHidden ? nc.metaText : nc.titleText);

            if (isHidden) {
                subTv.setVisibility(View.VISIBLE);
                subTv.setText(ru ? "Скрыт из ленты" : "Hidden");
                subTv.setTextColor(pal.semanticCrimson);
            } else if (!TextUtils.isEmpty(ch.username)) {
                subTv.setVisibility(View.VISIBLE);
                subTv.setText("@" + ch.username);
                subTv.setTextColor(nc.metaText);
            } else {
                subTv.setVisibility(View.GONE);
            }

            hideBtn.setImageResource(isHidden ? R.drawable.msg_unmute : R.drawable.msg_mute);
            hideBtn.setColorFilter(new PorterDuffColorFilter(
                    isHidden ? pal.semanticCrimson : nc.metaText, PorterDuff.Mode.SRC_IN));
            hideBtn.setOnClickListener(v -> onHide.run());

            checkPill.setText(isAdded ? "✓" : "+");
            checkPill.setTextColor(isAdded ? nc.onAccentBlue : nc.segmentActiveText);
            checkBg.setColor(isAdded ? nc.accentBlue : nc.notNowBg);
            setOnClickListener(v -> onToggle.run());
        }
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

    private View buildGuideFallbackTipBanner(Activity act, NewsColors nc, boolean ru) {
        return ColgramUiKit.createKolitiTipBanner(
                act,
                resourceProvider,
                ru ? "Новости Telegram Premium" : "Telegram Premium News",
                ru ? "Переключайте «Для Вас» и «Добавлены», компактный дайджест и перевод в 1 тап."
                        : "Switch For You & Added, compact digest and translation in 1 tap.",
                ru ? "Открыть" : "Open",
                nc.accentBlue,
                () -> {});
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
        LinearLayout fallbackContent = new LinearLayout(act);
        fallbackContent.setOrientation(LinearLayout.VERTICAL);
        fallbackContent.addView(buildGuideFallbackTipBanner(act, resolveNewsColors(), ru),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        ColgramUiKit.showCustomViewSheet(
                act, resourceProvider, R.drawable.msg_help,
                ru ? "Новости Telegram Premium" : "Telegram Premium News",
                ru ? "Компактный дайджест, папки, поиск и перевод" : "Compact digest, folders, search, and translation",
                fallbackContent,
                ru ? "Понятно" : "Got it", sheet -> true,
                null, null, null, false, false);
    }

    /** Native Telegram ItemOptions popup menu on long-press (replaces non-Telegram bottom sheet). */
    private void showPostItemOptions(FeedPost post, @Nullable View anchorView) {
        if (post == null || destroyed || isFinishing()) {
            return;
        }
        if (anchorView == null || anchorView.getWindowToken() == null) {
            showPostQuickActionsSheet(post);
            return;
        }
        final boolean ru = isRuLocale();
        final boolean saved = bookmarkedKeys.contains(ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId));
        final boolean inAdded = ColgramNewsConfig.isChannelSelectedInAddedSheet(post.dialogId, addedFilterCustom, addedChannelIds);
        final boolean unsubscribed = !isSubscribedChannelDialog(post.dialogId);
        final NewsColors nc = resolveNewsColors();

        try {
            ItemOptions options = ItemOptions.makeOptions(this, anchorView)
                    .setScrimViewBackground(new ColorDrawable(nc.bgCanvas))
                    .setGravity(Gravity.LEFT)
                    .setRoundRadius(dp(12));

            options.add(R.drawable.msg_openin, ru ? "Открыть в канале" : "Open in channel",
                    () -> openChannelPost(post));

            if (post.hasComments) {
                String cLabel = post.commentsCount > 0
                        ? (ru ? ("Комментарии (" + formatViews(post.commentsCount) + ")")
                                : ("Comments (" + formatViews(post.commentsCount) + ")"))
                        : (ru ? "Комментарии" : "Comments");
                options.add(R.drawable.msg_discuss, cLabel, () -> openPostComments(post));
            }

            options.add(R.drawable.msg_forward, ru ? "Переслать" : "Forward",
                    () -> sharePostNatively(post));

            if (!TextUtils.isEmpty(post.plainText)) {
                options.add(R.drawable.msg_translate, ru ? "Перевести" : "Translate",
                        () -> openNativeTranslateAlert(post));
                options.add(R.drawable.msg_copy, ru ? "Скопировать текст" : "Copy text",
                        () -> copyPostText(post));
            }

            options.add(saved ? R.drawable.msg_unfave : R.drawable.msg_fave,
                    saved ? (ru ? "Убрать из закладок" : "Remove bookmark")
                            : (ru ? "В закладки" : "Bookmark"),
                    () -> toggleBookmark(post));

            if (unsubscribed) {
                options.add(R.drawable.msg_add, ru ? "Подписаться на канал" : "Subscribe to channel",
                        () -> subscribeToRecommendedChannel(post));
            } else {
                options.add(R.drawable.msg_channel,
                        inAdded ? (ru ? "Убрать из «Добавлены»" : "Remove from Added")
                                : (ru ? "Добавить в «Добавлены»" : "Add to Added"),
                        () -> toggleAddedChannel(post.dialogId, post.channelTitle));
            }

            options.addGap();
            options.add(R.drawable.msg_mute, ru ? "Скрыть канал" : "Hide channel", true,
                    () -> hideChannelFromFeed(post.dialogId, post.channelTitle));
            options.show();
        } catch (Throwable ignored) {
            showPostQuickActionsSheet(post);
        }
    }

    private void showPostViewerSheet(FeedPost post) {
        openChannelPost(post);
    }

    private void showPostQuickActionsSheet(FeedPost post) {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || post == null || destroyed || isFinishing()) {
            return;
        }
        final boolean ru = isRuLocale();
        final boolean saved = bookmarkedKeys.contains(ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId));
        final boolean inAdded = ColgramNewsConfig.isChannelSelectedInAddedSheet(post.dialogId, addedFilterCustom, addedChannelIds);

        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Открыть в канале" : "Open in channel", null, R.drawable.msg_openin));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Комментарии" : "Comments", null, R.drawable.msg_discuss));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Переслать" : "Forward", null, R.drawable.msg_forward));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Перевести публикацию" : "Translate post", null, R.drawable.msg_translate));
        items.add(ColgramUiKit.ChoiceItem.of(ru ? "Копировать текст" : "Copy text", null, R.drawable.msg_copy));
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
                        openPostComments(post);
                    } else if (index == 2) {
                        sharePostNatively(post);
                    } else if (index == 3) {
                        openNativeTranslateAlert(post);
                    } else if (index == 4) {
                        copyPostText(post);
                    } else if (index == 5) {
                        toggleBookmark(post);
                    } else if (index == 6) {
                        toggleAddedChannel(post.dialogId, post.channelTitle);
                    } else if (index == 7) {
                        hideChannelFromFeed(post.dialogId, post.channelTitle);
                    }
                });
    }

    /* =========================================================================
       Shared Formatting & Fast Media Binding (Zero UI-Thread Stripped Decode!)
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
        if (avatarView.getImageReceiver() != null) {
            avatarView.getImageReceiver().setFileLoadingPriority(FileLoader.PRIORITY_NORMAL);
        }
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
            Bitmap bmp;
            if (strippedSize instanceof TLRPC.TL_photoCachedSize) {
                bmp = BitmapFactory.decodeByteArray(strippedSize.bytes, 0, strippedSize.bytes.length);
            } else {
                bmp = ImageLoader.getStrippedPhotoBitmap(strippedSize.bytes, "b");
            }
            if (bmp != null) {
                return new BitmapDrawable(ApplicationLoader.applicationContext.getResources(), bmp);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void bindMediaToImageView(
            BackupImageView iv, MediaItem item, String filter, Drawable fallbackBg, boolean useCompactThumb) {
        if (iv == null || item == null) {
            return;
        }
        if (iv.getImageReceiver() != null) {
            iv.getImageReceiver().setFileLoadingPriority(FileLoader.PRIORITY_NORMAL);
        }
        /* Strictly reuse off-UI pre-decoded BitmapDrawable — ZERO UI-thread bitmap decode during scroll! */
        Drawable thumb = item.cachedStrippedThumb != null ? item.cachedStrippedThumb : fallbackBg;
        Object owner = item.parentObject != null ? item.parentObject : item.parentMessage;
        boolean saverOrMetered = !ApplicationLoader.isConnectedToWiFi()
                && org.colgram.core.ColgramTrafficSaver.isSmartOrUltraSaverActive(iv.getContext());
        boolean compactEff = useCompactThumb || saverOrMetered;
        TLRPC.PhotoSize chosenPhotoSize = compactEff ? item.compactSize : item.fullSize;
        TLRPC.PhotoSize chosenDocThumb = compactEff ? item.compactDocThumb : item.docThumb;

        if (item.photo != null && chosenPhotoSize != null) {
            ImageLocation loc = ImageLocation.getForPhoto(chosenPhotoSize, item.photo);
            iv.setImage(loc, filter, thumb, owner);
        } else if (item.document != null && chosenDocThumb != null) {
            ImageLocation loc = ImageLocation.getForDocument(chosenDocThumb, item.document);
            iv.setImage(loc, filter, thumb, owner);
        } else if (item.document != null && ApplicationLoader.isConnectedToWiFi()
                && (org.colgram.core.ColgramTrafficSaver.getMode(iv.getContext()) == org.colgram.core.ColgramTrafficSaver.MODE_OFF
                || (org.colgram.core.ColgramTrafficSaver.getMode(iv.getContext()) == org.colgram.core.ColgramTrafficSaver.MODE_SMART
                        && item.document.mime_type != null
                        && item.document.mime_type.startsWith("image/")
                        && (item.document.size <= 0L || item.document.size <= 2L * 1024L * 1024L)))) {
            ImageLocation loc = ImageLocation.getForDocument(item.document);
            iv.setImage(loc, filter, thumb, owner);
        } else {
            iv.setImageDrawable(thumb);
        }
    }

    /* =========================================================================
       Custom Pixel-Exact Vector Canvas Icons (Top-Left Sliders & Split Expand)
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

    /** Pixel-exact Telegram Premium Expand icon: split outward/inward diagonal arrowheads in rounded square. */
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
            float sw = Math.max(dp(1.65f), w * 0.082f);
            paint.setStrokeWidth(sw);
            float pad = w * 0.13f;
            boxRect.set(pad, pad, w - pad, h - pad);
            canvas.drawRoundRect(boxRect, w * 0.20f, w * 0.20f, paint);

            float outer1 = w * 0.31f;
            float outer2 = w * 0.69f;
            float gap = w * 0.045f;
            float mid = w * 0.50f;
            float head = w * 0.15f;

            /* Split shafts with crisp center gap (never a single continuous diagonal slash) */
            canvas.drawLine(mid + gap, mid - gap, outer2, outer1, paint);
            canvas.drawLine(outer1, outer2, mid - gap, mid + gap, paint);

            if (!expandedMode) {
                /* Outward diagonal arrowheads pointing to top-right & bottom-left corners */
                canvas.drawLine(outer2 - head, outer1, outer2, outer1, paint);
                canvas.drawLine(outer2, outer1, outer2, outer1 + head, paint);
                canvas.drawLine(outer1, outer2 - head, outer1, outer2, paint);
                canvas.drawLine(outer1, outer2, outer1 + head, outer2, paint);
            } else {
                /* Inward diagonal arrowheads pointing toward center */
                float trX = mid + gap;
                float trY = mid - gap;
                float blX = mid - gap;
                float blY = mid + gap;
                canvas.drawLine(trX, trY, trX + head, trY, paint);
                canvas.drawLine(trX, trY, trX, trY - head, paint);
                canvas.drawLine(blX, blY, blX - head, blY, paint);
                canvas.drawLine(blX, blY, blX, blY + head, paint);
            }
        }
    }

    /** Non-intercepting LinksTextView for Compact rows so AnimatedEmojiSpan renders while row taps open post. */
    private static final class NonInterceptLinksTextView extends LinkSpanDrawable.LinksTextView {
        NonInterceptLinksTextView(Context context, Theme.ResourcesProvider rp) {
            super(context, rp);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            return false;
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
            return (channels.isEmpty() && bookmarkedKeys.isEmpty()) ? 0 : (2 + channels.size());
        }

        @Override
        public long getItemId(int position) {
            if (position == 0) {
                return 0L;
            }
            if (position == 1) {
                return BOOKMARKS_CHIP_ID;
            }
            int idx = position - 2;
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
                chip.bindAll(isRuLocale() ? "Все" : "All", !showBookmarksOnly && selectedChannelDialogId == 0L, nc);
                return;
            }
            if (position == 1) {
                String label = isRuLocale() ? "Закладки" : "Saved";
                if (!bookmarkedKeys.isEmpty()) {
                    label = label + " (" + bookmarkedKeys.size() + ")";
                }
                chip.bindBookmarks(label, showBookmarksOnly, nc);
                return;
            }
            ChannelInfo ch = channels.get(position - 2);
            TLRPC.Chat chat = resolveChatForDisplay(ch.chatId);
            chip.bindChannel(ch, chat, !showBookmarksOnly && selectedChannelDialogId == ch.dialogId, nc);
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

            avatarView = registerNewsImageView(new BackupImageView(context));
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
            allIconView.setImageResource(R.drawable.msg_channel);
            styleChip(0L, label, active, nc);
            int iconInk = active ? nc.onAccentBlue : nc.accentBlue;
            allIconView.setColorFilter(new PorterDuffColorFilter(iconInk, PorterDuff.Mode.SRC_IN));
        }

        void bindBookmarks(String label, boolean active, NewsColors nc) {
            avatarView.setVisibility(View.GONE);
            allIconView.setVisibility(View.VISIBLE);
            allIconView.setImageResource(R.drawable.msg_fave);
            styleChip(BOOKMARKS_CHIP_ID, label, active, nc);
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
       Unified Adapter: Search Channels Strip, Compact Rows, Translate Banner, Expanded Cards
       ========================================================================= */

    private final class FeedAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        FeedAdapter(Context context) {
            this.mContext = context;
        }

        private boolean hasSearchChannelsHeader() {
            return !TextUtils.isEmpty(searchQuery) && !remoteSearchChannels.isEmpty();
        }

        private int headerOffset() {
            return hasSearchChannelsHeader() ? 1 : 0;
        }

        @Override
        public int getItemCount() {
            int hdr = headerOffset();
            if (visiblePosts.isEmpty()) {
                return hdr + 1;
            }
            int count = hdr + visiblePosts.size();
            if (bannerRowIndex >= 0) {
                count++;
            }
            if (loadingOlderPage || remoteSearchLoadingMore) {
                count++;
            }
            return count;
        }

        @Override
        public int getItemViewType(int position) {
            int hdr = headerOffset();
            if (hdr > 0 && position == 0) {
                return VIEW_TYPE_SEARCH_CHANNELS;
            }
            int p = position - hdr;
            if (visiblePosts.isEmpty()) {
                return VIEW_TYPE_EMPTY;
            }
            if (bannerRowIndex >= 0 && p == bannerRowIndex) {
                return VIEW_TYPE_TRANSLATE_BANNER;
            }
            if ((loadingOlderPage || remoteSearchLoadingMore) && position == getItemCount() - 1) {
                return VIEW_TYPE_SYNC_FOOTER;
            }
            return compactMode ? VIEW_TYPE_COMPACT_POST : VIEW_TYPE_EXPANDED_POST;
        }

        @Nullable
        FeedPost getPostAtAdapterPosition(int position) {
            int hdr = headerOffset();
            int p = position - hdr;
            if (visiblePosts.isEmpty() || p < 0) {
                return null;
            }
            if (bannerRowIndex >= 0 && p == bannerRowIndex) {
                return null;
            }
            if ((loadingOlderPage || remoteSearchLoadingMore) && position == getItemCount() - 1) {
                return null;
            }
            int idx = (bannerRowIndex >= 0 && p > bannerRowIndex) ? (p - 1) : p;
            return (idx >= 0 && idx < visiblePosts.size()) ? visiblePosts.get(idx) : null;
        }

        int findAdapterPositionForPost(long stableId) {
            int hdr = headerOffset();
            for (int i = 0; i < visiblePosts.size(); i++) {
                if (visiblePosts.get(i).stableId == stableId) {
                    int base = (bannerRowIndex >= 0 && i >= bannerRowIndex) ? (i + 1) : i;
                    return hdr + base;
                }
            }
            return -1;
        }

        @Override
        public long getItemId(int position) {
            int type = getItemViewType(position);
            if (type == VIEW_TYPE_SEARCH_CHANNELS) {
                return -4L;
            }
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
            return type == VIEW_TYPE_COMPACT_POST
                    || type == VIEW_TYPE_EXPANDED_POST
                    || type == VIEW_TYPE_EMPTY;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == VIEW_TYPE_SEARCH_CHANNELS) {
                SearchChannelsStripRow strip = new SearchChannelsStripRow(mContext);
                strip.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(strip);
            }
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
            if (type == VIEW_TYPE_SEARCH_CHANNELS) {
                ((SearchChannelsStripRow) holder.itemView).bind(remoteSearchChannels, nc);
                return;
            }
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
                    sub = ru ? "Удерживайте публикацию и выберите «В закладки», чтобы сохранить её здесь."
                            : "Long-press any post and choose Bookmark to save it here.";
                    cta = ru ? "Вернуться к ленте" : "Back to feed";
                } else if (!TextUtils.isEmpty(searchQuery) && remoteSearchLoading) {
                    title = ru ? "Поиск публикаций…" : "Searching posts…";
                    sub = ru ? ("Ищем «" + searchQuery + "» в каналах Telegram…")
                            : ("Searching Telegram channels for \"" + searchQuery + "\"…");
                    cta = "";
                } else if (!TextUtils.isEmpty(searchQuery)) {
                    title = ru ? "Ничего не найдено" : "No matching posts";
                    sub = remoteSearchPaidStarsRequired > 0L
                            ? (ru ? ("Дневной лимит бесплатного глобального поиска исчерпан (или " + remoteSearchPaidStarsRequired + " ★).")
                                    : ("Daily free global search limit reached (or " + remoteSearchPaidStarsRequired + " ★)."))
                            : (ru ? ("По запросу «" + searchQuery + "» публикаций нет.")
                                    : ("No posts matched \"" + searchQuery + "\"."));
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
            TLRPC.Chat chat = resolveChatForDisplay(post.chatId);
            if (type == VIEW_TYPE_EXPANDED_POST) {
                ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
                ((FeedPostCard) holder.itemView).bind(post, chat, pal, expandedPostIds.contains(post.stableId));
            } else {
                boolean showDivider = position < getItemCount() - 1;
                ((CompactPostRow) holder.itemView).bind(post, chat, nc, showDivider);
            }
        }
    }

    /** Horizontal Telegram Channel Search Results with 1-tap Join (from TL_contacts_search). */
    private final class SearchChannelsStripRow extends LinearLayout {
        private final TextView headerTv;
        private final RecyclerListView rv;
        private final View divider;
        private final List<TLRPC.Chat> items = new ArrayList<>();
        private final SearchChannelsAdapter stripAdapter;
        private NewsColors currentColors;

        SearchChannelsStripRow(Context context) {
            super(context);
            setOrientation(VERTICAL);
            headerTv = new TextView(context);
            headerTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            headerTv.setTypeface(AndroidUtilities.bold());
            headerTv.setPadding(dp(16), dp(10), dp(16), dp(4));
            addView(headerTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            rv = new RecyclerListView(context, resourceProvider);
            rv.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false));
            rv.setHorizontalScrollBarEnabled(false);
            rv.setClipToPadding(false);
            rv.setPadding(dp(12), dp(4), dp(12), dp(10));
            stripAdapter = new SearchChannelsAdapter(context);
            rv.setAdapter(stripAdapter);
            addView(rv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            divider = new View(context);
            addView(divider, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, Math.max(1, Math.round(AndroidUtilities.density * 0.5f))));
        }

        void bind(List<TLRPC.Chat> found, NewsColors nc) {
            currentColors = nc;
            headerTv.setText(isRuLocale() ? "Каналы" : "Channels");
            headerTv.setTextColor(nc.metaText);
            divider.setBackgroundColor(nc.divider);
            items.clear();
            if (found != null) {
                items.addAll(found);
            }
            stripAdapter.notifyDataSetChanged();
        }

        private final class SearchChannelsAdapter extends RecyclerListView.SelectionAdapter {
            private final Context ctx;

            SearchChannelsAdapter(Context ctx) {
                this.ctx = ctx;
            }

            @Override
            public int getItemCount() {
                return items.size();
            }

            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return true;
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                SearchChannelCardView card = new SearchChannelCardView(ctx);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(dp(146), ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = dp(8);
                card.setLayoutParams(lp);
                return new RecyclerListView.Holder(card);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                ((SearchChannelCardView) holder.itemView).bind(items.get(position), currentColors != null ? currentColors : resolveNewsColors());
            }
        }

        private final class SearchChannelCardView extends LinearLayout {
            private final GradientDrawable bg = new GradientDrawable();
            private final BackupImageView av;
            private final AvatarDrawable ad = new AvatarDrawable();
            private final TextView titleTv;
            private final TextView subTv;
            private final TextView joinBtn;
            private final GradientDrawable joinBg = new GradientDrawable();

            SearchChannelCardView(Context context) {
                super(context);
                setOrientation(VERTICAL);
                setGravity(Gravity.CENTER_HORIZONTAL);
                setPadding(dp(10), dp(10), dp(10), dp(10));
                bg.setCornerRadius(dp(14));
                setBackground(bg);

                av = registerNewsImageView(new BackupImageView(context));
                av.setRoundRadius(dp(20));
                addView(av, LayoutHelper.createLinear(40, 40, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 6));

                titleTv = new TextView(context);
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
                titleTv.setTypeface(AndroidUtilities.bold());
                titleTv.setSingleLine(true);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                titleTv.setGravity(Gravity.CENTER);
                addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                subTv = new TextView(context);
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                subTv.setSingleLine(true);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                subTv.setGravity(Gravity.CENTER);
                addView(subTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 7));

                joinBtn = new TextView(context);
                joinBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                joinBtn.setTypeface(AndroidUtilities.bold());
                joinBtn.setGravity(Gravity.CENTER);
                joinBtn.setSingleLine(true);
                joinBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
                joinBg.setCornerRadius(dp(999));
                joinBtn.setBackground(joinBg);
                addView(joinBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }

            void bind(TLRPC.Chat chat, NewsColors nc) {
                boolean ru = isRuLocale();
                bg.setColor(nc.cardSurface);
                bg.setStroke(Math.max(1, dp(0.7f)), nc.glassStroke);
                String title = !TextUtils.isEmpty(chat.title) ? chat.title : ("Channel " + chat.id);
                bindChannelAvatar(av, ad, chat, chat.id, title);
                titleTv.setText(title);
                titleTv.setTextColor(nc.titleText);
                subTv.setText(!TextUtils.isEmpty(chat.username) ? ("@" + chat.username) : (ru ? "Канал" : "Channel"));
                subTv.setTextColor(nc.metaText);

                boolean subscribed = isSubscribedChannelDialog(-chat.id);
                boolean joining = joiningChatIds.contains(chat.id);
                if (subscribed) {
                    joinBtn.setText(ru ? "Открыть" : "Open");
                    joinBg.setColor(nc.notNowBg);
                    joinBtn.setTextColor(nc.notNowText);
                    joinBtn.setOnClickListener(v -> launchChannelChatActivity(chat.id, 0, null));
                } else {
                    joinBtn.setText(joining ? "…" : (ru ? "Подписаться" : "Join"));
                    joinBg.setColor(nc.accentBlue);
                    joinBtn.setTextColor(nc.onAccentBlue);
                    joinBtn.setOnClickListener(v -> subscribeToChannelChat(chat, () -> stripAdapter.notifyDataSetChanged()));
                }
                setOnClickListener(v -> {
                    if (isSafeFullChat(chat)) {
                        ensureChatPersistedForOpen(chat);
                    }
                    launchChannelChatActivity(chat.id, 0, null);
                });
            }
        }
    }

    /* =========================================================================
       1:1 Pixel-Exact Telegram Premium Compact Digest Post Row (Zero per-bind alloc)
       ========================================================================= */

    private final class CompactPostRow extends FrameLayout {
        private final LinearLayout rowContent;
        private final LinearLayout leftCol;
        private final LinearLayout headerLine;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final LinkSpanDrawable.LinksTextView channelTitleTv;
        private final TextView timeTv;
        private final TextView subscribePillTv;
        private final GradientDrawable subscribePillBg = new GradientDrawable();
        private final LinkSpanDrawable.LinksTextView bodyPreviewTv;

        private final FrameLayout rightThumbWrap;
        private final BackupImageView rightThumbView;
        private final GradientDrawable thumbPlaceholderBg = new GradientDrawable();
        private final TextView videoDurationBadge;
        private final GradientDrawable videoBadgeBg = new GradientDrawable();
        private final TextView albumCountBadge;
        private final GradientDrawable albumBadgeBg = new GradientDrawable();
        private final View bottomDivider;

        private FeedPost boundPost;
        private int cachedFilterAccent;
        private int cachedFilterMeta;
        private PorterDuffColorFilter filterAccent;
        private PorterDuffColorFilter filterMeta;
        private long cachedBodyPostId;
        private boolean cachedBodyShowingTr;
        private String cachedBodyQuery = "";
        private CharSequence cachedBodyText = "";
        private boolean cachedBodyNeedsExpand;
        private String cachedTitleRaw;
        private int cachedTitleColor;
        private CharSequence cachedTitleText = "";

        private PorterDuffColorFilter getFilterAccent(int color) {
            if (filterAccent == null || cachedFilterAccent != color) {
                cachedFilterAccent = color;
                filterAccent = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
            }
            return filterAccent;
        }

        private PorterDuffColorFilter getFilterMeta(int color) {
            if (filterMeta == null || cachedFilterMeta != color) {
                cachedFilterMeta = color;
                filterMeta = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
            }
            return filterMeta;
        }

        CompactPostRow(Context context) {
            super(context);
            setForeground(Theme.getSelectorDrawable(false));

            rowContent = new LinearLayout(context);
            rowContent.setOrientation(LinearLayout.HORIZONTAL);
            rowContent.setGravity(Gravity.TOP);
            rowContent.setPadding(dp(16), dp(11), dp(16), dp(12));
            addView(rowContent, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Left text column: 22dp avatar + bold 14.5sp title + 13sp relative date + 3-line rich LinksTextView */
            leftCol = new LinearLayout(context);
            leftCol.setOrientation(LinearLayout.VERTICAL);
            rowContent.addView(leftCol, LayoutHelper.createLinear(
                    0, LayoutHelper.WRAP_CONTENT, 1f));

            headerLine = new LinearLayout(context);
            headerLine.setOrientation(LinearLayout.HORIZONTAL);
            headerLine.setGravity(Gravity.CENTER_VERTICAL);
            leftCol.addView(headerLine, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            avatarView = registerNewsImageView(new BackupImageView(context));
            avatarView.setRoundRadius(dp(11));
            headerLine.addView(avatarView, LayoutHelper.createLinear(
                    22, 22, Gravity.CENTER_VERTICAL, 0, 0, 7, 0));

            channelTitleTv = new NonInterceptLinksTextView(context, resourceProvider);
            channelTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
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

            /* Kept hidden in compact mode so channel titles are never crushed on 360dp phones */
            subscribePillTv = new TextView(context);
            subscribePillTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            subscribePillTv.setTypeface(AndroidUtilities.bold());
            subscribePillTv.setSingleLine(true);
            subscribePillBg.setCornerRadius(dp(999));
            subscribePillTv.setBackground(subscribePillBg);
            subscribePillTv.setVisibility(View.GONE);
            subscribePillTv.setOnClickListener(v -> subscribeToRecommendedChannel(boundPost));
            headerLine.addView(subscribePillTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

            bodyPreviewTv = new NonInterceptLinksTextView(context, resourceProvider);
            bodyPreviewTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            bodyPreviewTv.setLineSpacing(dp(2.2f), 1f);
            bodyPreviewTv.setMaxLines(3);
            bodyPreviewTv.setEllipsize(TextUtils.TruncateAt.END);
            leftCol.addView(bodyPreviewTv, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

            /* Right 68x68dp (10dp radius) media thumbnail matching Telegram Premium News 1:1 */
            rightThumbWrap = new FrameLayout(context);
            rightThumbWrap.setVisibility(View.GONE);
            rightThumbView = registerNewsImageView(new BackupImageView(context));
            rightThumbView.setRoundRadius(dp(10));
            thumbPlaceholderBg.setCornerRadius(dp(10));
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
                    68, 68, Gravity.TOP, 12, 2, 0, 0));

            bottomDivider = new View(context);
            addView(bottomDivider, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, Math.max(1, Math.round(AndroidUtilities.density * 0.5f)), Gravity.BOTTOM));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int totalW = MeasureSpec.getSize(widthMeasureSpec);
            if (totalW > 0) {
                boolean hasThumb = rightThumbWrap.getVisibility() == View.VISIBLE;
                int reserved = dp(32) + dp(29) + dp(70) + (hasThumb ? dp(80) : 0);
                int maxTitleW = Math.max(dp(110), totalW - reserved);
                channelTitleTv.setMaxWidth(maxTitleW);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        void bind(FeedPost post, @Nullable TLRPC.Chat chat, NewsColors nc, boolean showDivider) {
            boundPost = post;
            boolean ru = isRuLocale();

            bindChannelAvatar(avatarView, avatarDrawable, chat, post.chatId, post.channelTitle);

            channelTitleTv.setEmojiColor(nc.titleText);
            CharSequence chTitleSeq = Emoji.replaceEmoji(
                    post.channelTitle, channelTitleTv.getPaint().getFontMetricsInt(), false);
            channelTitleTv.setText(chTitleSeq);
            channelTitleTv.setTextColor(nc.titleText);

            String relDate = ColgramNewsConfig.formatCompactRelativeDate(
                    post.dateSec, System.currentTimeMillis() / 1000L, ru);
            if (isShowingTranslationForPost(post)) {
                timeTv.setText(relDate.isEmpty()
                        ? (ru ? "Переведено" : "Translated")
                        : (relDate + " · " + (ru ? "Переведено" : "Translated")));
            } else {
                timeTv.setText(relDate);
            }
            timeTv.setTextColor(nc.metaText);
            subscribePillTv.setVisibility(View.GONE);

            /* Rich compact preview preserving entities + live AnimatedEmojiSpan! */
            TranslatedPayload translated = isShowingTranslationForPost(post) ? translatedByStableId.get(post.stableId) : null;
            CharSequence previewRich;
            if (translated != null && !TextUtils.isEmpty(translated.compactRichText)) {
                previewRich = buildCompactRichPreview(
                        translated.plainText, translated.entities, bodyPreviewTv.getPaint().getFontMetricsInt());
            } else if (!TextUtils.isEmpty(post.plainText)) {
                previewRich = buildCompactRichPreview(
                        post.plainText, post.entities, bodyPreviewTv.getPaint().getFontMetricsInt());
            } else if (post.attachment != null && !TextUtils.isEmpty(post.attachment.title)) {
                previewRich = Emoji.replaceEmoji(
                        post.attachment.title, bodyPreviewTv.getPaint().getFontMetricsInt(), false);
            } else if (!post.mediaItems.isEmpty()) {
                MediaItem first = post.mediaItems.get(0);
                previewRich = first.isVideo
                        ? (ru ? "Видео" : "Video")
                        : (post.mediaItems.size() > 1
                        ? (ru ? ("Альбом (" + post.mediaItems.size() + ")") : ("Album (" + post.mediaItems.size() + ")"))
                        : (ru ? "Фото" : "Photo"));
            } else {
                previewRich = "";
            }
            if (!TextUtils.isEmpty(previewRich)) {
                if (!TextUtils.isEmpty(searchQuery)) {
                    int hlColor = (nc.accentBlue & 0x00FFFFFF) | (nc.dark ? 0x44000000 : 0x33000000);
                    previewRich = applySearchHighlight(previewRich, searchQuery, hlColor);
                }
                bodyPreviewTv.setVisibility(View.VISIBLE);
                bodyPreviewTv.setTextColor(nc.bodyText);
                bodyPreviewTv.setLinkTextColor(nc.bodyText);
                bodyPreviewTv.setEmojiColor(nc.bodyText);
                bodyPreviewTv.setText(previewRich);
            } else {
                bodyPreviewTv.setVisibility(View.GONE);
            }

            /* Right 68x68dp rounded-square media thumbnail using lightweight dp(160) 'm' thumb */
            int mediaCount = post.mediaItems.size();
            if (mediaCount > 0) {
                rightThumbWrap.setVisibility(View.VISIBLE);
                thumbPlaceholderBg.setColor(nc.thumbPlaceholder);
                MediaItem first = post.mediaItems.get(0);
                bindMediaToImageView(rightThumbView, first, "140_140", thumbPlaceholderBg, true);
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
       1:1 Telegram Premium Inline Translation Prompt Banner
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
                    LayoutHelper.MATCH_PARENT, Math.max(1, Math.round(AndroidUtilities.density * 0.5f)), Gravity.BOTTOM));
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
       Interactive Expanded Post Card (Real Reactions, Comments, ShareAlert,
       PhotoViewer, Aspect-Ratio Media, Clickable LinksTextView, Inline Translate)
       Zero per-bind GradientDrawable allocations!
       ========================================================================= */

    private final class FeedPostCard extends FrameLayout {
        private final LinearLayout cardBox;
        private final GradientDrawable cardBg = new GradientDrawable();
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final LinkSpanDrawable.LinksTextView channelTitleTv;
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

        private final TextView translatedChipTv;
        private final GradientDrawable translatedChipBg = new GradientDrawable();
        private final LinkSpanDrawable.LinksTextView bodyTv;
        private final TextView expandTv;

        private final LinearLayout reactionsRow;
        private final AnimatedEmojiSpan.TextViewEmojis[] reactionViews = new AnimatedEmojiSpan.TextViewEmojis[MAX_REACTION_PILLS];
        private final GradientDrawable[] reactionBgs = new GradientDrawable[MAX_REACTION_PILLS];

        private final View footerDivider;
        private final LinearLayout footerRow;
        private final LinearLayout commentsBtn;
        private final ImageView commentsIcon;
        private final TextView commentsTv;
        private final ImageView shareBtn;
        private final ImageView translateBtn;
        private final ImageView bookmarkBtn;
        private final ImageView viewsIcon;
        private final TextView viewsTv;

        private FeedPost boundPost;
        private int cachedFilterAccent;
        private int cachedFilterMeta;
        private PorterDuffColorFilter filterAccent;
        private PorterDuffColorFilter filterMeta;
        private long cachedBodyPostId;
        private boolean cachedBodyShowingTr;
        private String cachedBodyQuery = "";
        private CharSequence cachedBodyText = "";
        private boolean cachedBodyNeedsExpand;
        private String cachedTitleRaw;
        private int cachedTitleColor;
        private CharSequence cachedTitleText = "";

        private PorterDuffColorFilter getFilterAccent(int color) {
            if (filterAccent == null || cachedFilterAccent != color) {
                cachedFilterAccent = color;
                filterAccent = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
            }
            return filterAccent;
        }

        private PorterDuffColorFilter getFilterMeta(int color) {
            if (filterMeta == null || cachedFilterMeta != color) {
                cachedFilterMeta = color;
                filterMeta = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
            }
            return filterMeta;
        }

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

            /* Header: 38dp channel avatar + title + handle/time + Join pill + open channel icon */
            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            headerRow.setPadding(dp(14), dp(12), dp(12), dp(8));
            cardBox.addView(headerRow, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            avatarView = registerNewsImageView(new BackupImageView(context));
            avatarView.setRoundRadius(dp(19));
            headerRow.addView(avatarView, LayoutHelper.createLinear(38, 38, 0, 0, 11, 0));

            LinearLayout titleCol = new LinearLayout(context);
            titleCol.setOrientation(LinearLayout.VERTICAL);
            headerRow.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            channelTitleTv = new NonInterceptLinksTextView(context, resourceProvider);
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

            /* Single Media Preview (aspect-ratio aware height 160..320dp + native PhotoViewer tap) */
            singleMediaContainer = new FrameLayout(context);
            singleMediaContainer.setPadding(dp(12), 0, dp(12), dp(8));
            singleMediaContainer.setVisibility(View.GONE);
            singleMediaView = registerNewsImageView(new BackupImageView(context));
            singleMediaView.setRoundRadius(dp(12));
            singleMediaView.setOnClickListener(v -> openPostMediaViewer(boundPost, 0));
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

            /* Album Collage Container (2..4+ photos/videos, each tile opens PhotoViewer at exact index!) */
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
                final int mediaIdx = i;
                FrameLayout cell = new FrameLayout(context);
                BackupImageView tile = registerNewsImageView(new BackupImageView(context));
                tile.setRoundRadius(dp(10));
                cell.addView(tile, LayoutHelper.createFrame(
                        LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
                cell.setOnClickListener(v -> openPostMediaViewer(boundPost, mediaIdx));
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

            /* Structured Attachment Card */
            attachmentBox = new LinearLayout(context);
            attachmentBox.setOrientation(LinearLayout.HORIZONTAL);
            attachmentBox.setGravity(Gravity.CENTER_VERTICAL);
            attachmentBox.setPadding(dp(10), dp(8), dp(12), dp(8));
            attachmentBg.setCornerRadius(dp(10));
            attachmentBox.setBackground(attachmentBg);
            attachmentBox.setVisibility(View.GONE);
            attachmentBox.setOnClickListener(v -> openChannelPost(boundPost));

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

            /* Subtle inline "Переведено · Оригинал" toggle chip */
            translatedChipTv = new TextView(context);
            translatedChipTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            translatedChipTv.setTypeface(AndroidUtilities.bold());
            translatedChipTv.setPadding(dp(9), dp(3), dp(9), dp(3));
            translatedChipBg.setCornerRadius(dp(999));
            translatedChipTv.setBackground(translatedChipBg);
            translatedChipTv.setVisibility(View.GONE);
            translatedChipTv.setOnClickListener(v -> toggleInlinePostTranslation(boundPost));
            cardBox.addView(translatedChipTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 14, 0, 14, 5));

            /* Interactive Rich Post Body (Clickable URLs/@mentions/#hashtags + Live AnimatedEmojiSpan!) */
            bodyTv = new LinkSpanDrawable.LinksTextView(context, resourceProvider);
            bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            bodyTv.setLineSpacing(dp(2.5f), 1f);
            bodyTv.setEllipsize(TextUtils.TruncateAt.END);
            bodyTv.setPadding(dp(14), 0, dp(14), dp(4));
            bodyTv.setOnLinkPressListener(ColgramNewsFeedActivity.this::handleRichLinkClick);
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
                notifyPostChanged(sid);
            });
            cardBox.addView(expandTv, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            /* Pooled Real Working Reaction Pills (AnimatedEmojiSpan.TextViewEmojis + SendMessagesHelper.sendReaction!) */
            reactionsRow = new LinearLayout(context);
            reactionsRow.setOrientation(LinearLayout.HORIZONTAL);
            reactionsRow.setGravity(Gravity.CENTER_VERTICAL);
            reactionsRow.setPadding(dp(14), dp(4), dp(14), dp(8));
            reactionsRow.setVisibility(View.GONE);
            for (int i = 0; i < MAX_REACTION_PILLS; i++) {
                final int pillIdx = i;
                AnimatedEmojiSpan.TextViewEmojis pill = new AnimatedEmojiSpan.TextViewEmojis(context);
                pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                pill.setTypeface(AndroidUtilities.bold());
                pill.setPadding(dp(10), dp(4.5f), dp(10), dp(4.5f));
                pill.setSingleLine(true);
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(999));
                pill.setBackground(bg);
                pill.setVisibility(View.GONE);
                pill.setOnClickListener(v -> togglePostReaction(boundPost, pillIdx));
                reactionViews[i] = pill;
                reactionBgs[i] = bg;
                reactionsRow.addView(pill, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            }
            cardBox.addView(reactionsRow, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            /* Telegram Footer Action Bar (Real Comments Thread + ShareAlert + Inline Translate + Bookmark + Views) */
            footerDivider = new View(context);
            cardBox.addView(footerDivider, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, Math.max(1, Math.round(AndroidUtilities.density * 0.5f)), 14, 2, 14, 0));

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
            commentsBtn.setOnClickListener(v -> {
                if (boundPost != null && boundPost.hasComments) {
                    openPostComments(boundPost);
                } else {
                    openChannelPost(boundPost);
                }
            });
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
            shareBtn.setOnClickListener(v -> sharePostNatively(boundPost));
            footerRow.addView(shareBtn, LayoutHelper.createLinear(
                    34, 30, Gravity.CENTER_VERTICAL, 2, 0, 0, 0));

            translateBtn = new ImageView(context);
            translateBtn.setImageResource(R.drawable.msg_translate);
            translateBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            translateBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
            translateBtn.setOnClickListener(v -> toggleInlinePostTranslation(boundPost));
            footerRow.addView(translateBtn, LayoutHelper.createLinear(
                    34, 30, Gravity.CENTER_VERTICAL, 2, 0, 0, 0));

            bookmarkBtn = new ImageView(context);
            bookmarkBtn.setImageResource(R.drawable.msg_fave);
            bookmarkBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            bookmarkBtn.setPadding(dp(8), dp(4), dp(8), dp(4));
            bookmarkBtn.setOnClickListener(v -> {
                toggleBookmark(boundPost);
                if (boundPost != null) {
                    notifyPostChanged(boundPost.stableId);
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

            channelTitleTv.setEmojiColor(nc.titleText);
            if (!TextUtils.equals(cachedTitleRaw, post.channelTitle) || cachedTitleColor != nc.titleText) {
                cachedTitleRaw = post.channelTitle;
                cachedTitleColor = nc.titleText;
                cachedTitleText = Emoji.replaceEmoji(
                        post.channelTitle, channelTitleTv.getPaint().getFontMetricsInt(), false);
            }
            channelTitleTv.setText(cachedTitleText);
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
            openChannelIcon.setColorFilter(getFilterMeta(nc.metaText));

            /* Aspect-ratio-aware media preview (160..320dp) + dp(400) sharp expanded thumb */
            int mediaCount = post.mediaItems.size();
            if (mediaCount == 1) {
                singleMediaContainer.setVisibility(View.VISIBLE);
                collageContainer.setVisibility(View.GONE);
                MediaItem item = post.mediaItems.get(0);
                int containerWdp = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.x > 0
                        ? Math.max(240, Math.round(AndroidUtilities.displaySize.x / Math.max(0.5f, AndroidUtilities.density)) - 44)
                        : 320;
                int targetHpx = dp(ColgramNewsConfig.computeExpandedMediaHeightDp(item.width, item.height, containerWdp));
                ViewGroup.LayoutParams mlp = singleMediaView.getLayoutParams();
                if (mlp != null && mlp.height != targetHpx) {
                    mlp.height = targetHpx;
                    singleMediaView.setLayoutParams(mlp);
                }
                bindMediaToImageView(singleMediaView, item, "400_320", mediaPlaceholderBg, compactMode);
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
                        bindMediaToImageView(collageViews[i], post.mediaItems.get(i), "240_200", mediaPlaceholderBg, compactMode);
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
                attachmentIcon.setColorFilter(getFilterAccent(accentColor));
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

            /* Interactive Rich Body Text + Inline "Переведено" toggle chip */
            boolean showingTr = isShowingTranslationForPost(post);
            TranslatedPayload trPayload = showingTr ? translatedByStableId.get(post.stableId) : null;
            if (showingTr && trPayload != null) {
                translatedChipTv.setVisibility(View.VISIBLE);
                translatedChipBg.setColor(softAccent);
                translatedChipTv.setTextColor(accentColor);
                translatedChipTv.setText(ru ? "Переведено · Оригинал" : "Translated · Original");
            } else {
                translatedChipTv.setVisibility(View.GONE);
            }

            String curQ = searchQuery == null ? "" : searchQuery;
            boolean bodyCacheHit = cachedBodyPostId == post.stableId
                    && cachedBodyShowingTr == showingTr
                    && curQ.equals(cachedBodyQuery);
            CharSequence displayBody;
            boolean needsExpand;
            if (bodyCacheHit) {
                displayBody = cachedBodyText;
                needsExpand = cachedBodyNeedsExpand;
            } else {
                if (trPayload != null && !TextUtils.isEmpty(trPayload.plainText)) {
                    displayBody = buildFormattedText(trPayload.plainText, trPayload.entities, bodyTv.getPaint().getFontMetricsInt());
                } else if (!TextUtils.isEmpty(post.plainText)) {
                    displayBody = buildFormattedText(post.plainText, post.entities, bodyTv.getPaint().getFontMetricsInt());
                } else {
                    displayBody = "";
                }
                if (!TextUtils.isEmpty(displayBody) && !curQ.isEmpty()) {
                    int hlColor = (accentColor & 0x00FFFFFF) | (nc.dark ? 0x44000000 : 0x33000000);
                    displayBody = applySearchHighlight(displayBody, curQ, hlColor);
                }
                if (!TextUtils.isEmpty(displayBody)) {
                    String rawStr = displayBody.toString();
                    needsExpand = rawStr.length() > EXPAND_TEXT_THRESHOLD
                            || countNewlines(rawStr) >= 5;
                } else {
                    needsExpand = false;
                }
                cachedBodyPostId = post.stableId;
                cachedBodyShowingTr = showingTr;
                cachedBodyQuery = curQ;
                cachedBodyText = displayBody;
                cachedBodyNeedsExpand = needsExpand;
            }
            if (!TextUtils.isEmpty(displayBody)) {
                bodyTv.setVisibility(View.VISIBLE);
                bodyTv.setTextColor(nc.titleText);
                bodyTv.setLinkTextColor(accentColor);
                bodyTv.setEmojiColor(nc.titleText);
                bodyTv.setMaxLines(expanded ? 60 : 6);
                bodyTv.setText(displayBody);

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

            /* Real Working Reaction Pills with Custom AnimatedEmojiSpan (zero "✦" placeholder!) */
            if (!post.reactions.isEmpty()) {
                reactionsRow.setVisibility(View.VISIBLE);
                for (int i = 0; i < MAX_REACTION_PILLS; i++) {
                    if (i < post.reactions.size()) {
                        ReactionPill rp = post.reactions.get(i);
                        AnimatedEmojiSpan.TextViewEmojis pill = reactionViews[i];
                        pill.setVisibility(View.VISIBLE);
                        int inkColor = rp.chosen ? nc.onAccentBlue : accentColor;
                        pill.setTextColor(inkColor);
                        pill.setEmojiColor(inkColor);
                        reactionBgs[i].setColor(rp.chosen ? accentColor : softAccent);

                        String countSuffix = rp.count > 0 ? (" " + formatViews(rp.count)) : "";
                        if (rp.customDocumentId != 0L) {
                            SpannableStringBuilder rsb = new SpannableStringBuilder("*" + countSuffix);
                            AnimatedEmojiSpan span = new AnimatedEmojiSpan(
                                    rp.customDocumentId, 1.05f, pill.getPaint().getFontMetricsInt());
                            rsb.setSpan(span, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                            pill.setText(rsb);
                        } else {
                            pill.setText(Emoji.replaceEmoji(
                                    rp.emoji + countSuffix, pill.getPaint().getFontMetricsInt(), false));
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
            commentsIcon.setColorFilter(getFilterAccent(accentColor));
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
            shareBtn.setColorFilter(getFilterMeta(nc.metaText));
            translateBtn.setVisibility(TextUtils.isEmpty(post.plainText) ? View.GONE : View.VISIBLE);
            translateBtn.setColorFilter(showingTr ? getFilterAccent(accentColor) : getFilterMeta(nc.metaText));
            boolean isSaved = bookmarkedKeys.contains(ColgramNewsConfig.makePostBookmarkKey(post.dialogId, post.msgId));
            bookmarkBtn.setColorFilter(isSaved ? getFilterAccent(accentColor) : getFilterMeta(nc.metaText));

            String viewsStr = formatViews(post.views);
            if (!viewsStr.isEmpty()) {
                viewsIcon.setVisibility(View.VISIBLE);
                viewsTv.setVisibility(View.VISIBLE);
                viewsIcon.setColorFilter(getFilterMeta(nc.metaText));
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
