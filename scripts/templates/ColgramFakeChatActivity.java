package org.telegram.ui;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.LayoutTransition;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.Dialog;
import android.app.TimePickerDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.media.SoundPool;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.SparseIntArray;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramFakeChatStore;
import org.colgram.core.ColgramGifSearch;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatMessageSharedResources;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.ChatThemeController;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.utils.code.highlight.CodeHighlighting;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.ActionBarPopupWindow;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.EdgeToEdgeSupportMode;
import org.telegram.ui.ActionBar.EmojiThemes;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.ChatActionCell;
import org.telegram.ui.Cells.ChatMessageCell;
import org.telegram.ui.Cells.ChatUnreadCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextDetailCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AnimatedTextView;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatAttachAlert;
import org.telegram.ui.Components.ChatAttachAlertAudioLayout;
import org.telegram.ui.Components.ChatAttachAlertDocumentLayout;
import org.telegram.ui.Components.ChatAttachAlertLocationLayout;
import org.telegram.ui.Components.ChatScrimPopupContainerLayout;
import org.telegram.ui.Components.CheckBox2;
import org.telegram.ui.Components.ChoosingStickerStatusDrawable;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextCaption;
import org.telegram.ui.Components.EmojiPacksAlert;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.MessageBackgroundDrawable;
import org.telegram.utils.wallpaper.drawable.MotionBackgroundDrawable;
import org.telegram.ui.Components.PopupSwipeBackLayout;
import org.telegram.ui.Components.QuoteSpan;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;
import org.telegram.ui.Components.ReactionsContainerLayout;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.RecordStatusDrawable;
import org.telegram.ui.Components.RoundStatusDrawable;
import org.telegram.ui.Components.ScaleStateListAnimator;
import org.telegram.ui.Components.ScamDrawable;
import org.telegram.ui.Components.ScrimOptions;
import org.telegram.ui.Components.SendingFileDrawable;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StatusDrawable;
import org.telegram.ui.Components.TextStyleSpan;
import org.telegram.ui.Components.TypingDotsDrawable;
import org.telegram.ui.Components.URLSpanReplacement;
import org.telegram.ui.Components.URLSpanUserMention;
import org.telegram.ui.Components.blur3.BlurredBackgroundDrawableViewFactory;
import org.telegram.ui.Components.blur3.DownscaleScrollableNoiseSuppressor;
import org.telegram.ui.Components.blur3.ViewGroupPartRenderer;
import org.telegram.ui.Components.blur3.capture.IBlur3Capture;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.utils.glass.source.GlassSourceBitmap;
import org.telegram.utils.glass.source.GlassSourceColor;
import org.telegram.utils.glass.source.GlassSourceRenderNode;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;
import org.telegram.ui.Components.chat.ViewPositionWatcher;
import org.telegram.ui.Components.inset.WindowInsetsStateHolder;
import org.telegram.ui.Components.voip.AcceptDeclineView;
import org.telegram.ui.Components.voip.EmojiRationalLayout;
import org.telegram.ui.Components.voip.HideEmojiTextView;
import org.telegram.ui.Components.voip.ImageWithWavesView;
import org.telegram.ui.Components.voip.VoIPBackgroundProvider;
import org.telegram.ui.Components.voip.VoIPButtonsLayout;
import org.telegram.ui.Components.voip.VoIPEllipsizeSpan;
import org.telegram.ui.Components.voip.VoIPToggleButton;
import org.telegram.ui.Components.voip.VoIpGradientLayout;
import org.telegram.ui.Stories.recorder.PreviewView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-fidelity local Fake Chat / Sandbox Dialogue Studio built on genuine Telegram 12.10.6
 * components (`SizeNotifierFrameLayout`, `ChatMessageCell`, `ChatActionCell`, `EditTextCaption`,
 * `EmojiView` with `allowEmojisForNonPremium(true)`, `PhotoViewer`, `MediaController`).
 *
 * Strictly zero writes to `cache4.db` and strictly zero MTProto/network requests.
 */
public class ColgramFakeChatActivity extends BaseFragment
        implements NotificationCenter.NotificationCenterDelegate,
        ChatAttachAlertDocumentLayout.DocumentSelectActivityDelegate {

    private static final String ARG_THREAD_ID = "colgram_fake_thread_id";
    private static final String ARG_REAL_USER_ID = "colgram_fake_real_user_id";
    private static final String ARG_REAL_DIALOG_ID = "colgram_fake_real_dialog_id";

    private static final int MENU_CALL = 1;
    private static final int MENU_MORE = 2;
    private static final int MENU_SEARCH = 3;

    // Native Telegram 1:1 DM overflow menu items (zero giveaway labels on main screen!)
    private static final int SUB_MUTE = 10;
    private static final int SUB_VIDEO_CALL = 11;
    private static final int SUB_SEARCH = 12;
    private static final int SUB_CLEAR_HISTORY = 13;
    private static final int SUB_DELETE_CHAT = 14;
    // Stealth sender-switch & extra tools tucked quietly inside top-right ⋮ menu
    private static final int SUB_TOGGLE_SENDER = 15;
    private static final int SUB_AUTO_REPLY = 16;
    private static final int SUB_STATUS_PROFILE = 17;
    private static final int SUB_EVENT_CALL = 18;
    private static final int SUB_DIRECTOR_TOGGLE = 19;
    private static final int SUB_IMPORT_REAL_CHAT = 20;
    private static final int SUB_ADD_MEMBER = 21;
    private static final int SUB_WALLPAPER = 22;
    private static final int SUB_EXPORT_JSON = 23;
    private static final int SUB_GUIDE = 24;

    // Native Telegram Selection ActionMode button IDs
    private ViewTreeObserver.OnPreDrawListener selectionPreDrawListener;
    private static final int ACTION_MODE_REPLY = 31;
    private static final int ACTION_MODE_EDIT = 32;
    private static final int ACTION_MODE_SWITCH_SIDE = 33;
    private static final int ACTION_MODE_COPY = 34;
    private static final int ACTION_MODE_FORWARD = 35;
    private static final int ACTION_MODE_DELETE = 36;

    private static final int REQ_PICK_PHOTO = 28601;
    private static final int REQ_PICK_VIDEO = 28602;
    private static final int REQ_PICK_AUDIO = 28603;
    private static final int REQ_PICK_AVATAR = 28604;
    private static final int REQ_PERM_AUDIO = 28605;
    private static final int REQ_PICK_GIF = 28606;
    private static final int REQ_PICK_STICKER = 28607;
    private static final int REQ_PICK_FILE = 28608;

    private static final int VIEW_TYPE_MESSAGE = 0;
    private static final int VIEW_TYPE_ACTION = 1;
    private static final int VIEW_TYPE_UNREAD = 2;

    private static final class DisplayRow {
        final int viewType;
        final long stableId;
        final ColgramFakeChatStore.FakeMessage fakeMessage; // null for auto date dividers
        final MessageObject messageObject;
        final int dateDividerSec;
        final String customActionText;
        boolean bottomNear;
        boolean topNear;
        boolean firstInChat;
        int contentHash;

        DisplayRow(int viewType, ColgramFakeChatStore.FakeMessage fakeMessage,
                   MessageObject messageObject, int dateDividerSec, String customActionText) {
            this.viewType = viewType;
            this.fakeMessage = fakeMessage;
            this.messageObject = messageObject;
            this.dateDividerSec = dateDividerSec;
            this.customActionText = customActionText;
            if (fakeMessage != null && fakeMessage.id > 0L) {
                this.stableId = fakeMessage.id;
            } else if (dateDividerSec > 0) {
                this.stableId = -1_000_000L - (long) dateDividerSec;
            } else {
                this.stableId = -2_000_000L - (customActionText != null ? Math.abs((long) customActionText.hashCode()) : 1L);
            }
        }

        void computeContentHash() {
            int h = viewType * 31 + dateDividerSec;
            h = h * 31 + (bottomNear ? 1 : 0);
            h = h * 31 + (topNear ? 1 : 0);
            h = h * 31 + (firstInChat ? 1 : 0);
            if (customActionText != null) h = h * 31 + customActionText.hashCode();
            if (fakeMessage != null) {
                h = h * 31 + (fakeMessage.isOut ? 1 : 0);
                h = h * 31 + fakeMessage.dateSec;
                h = h * 31 + fakeMessage.editDateSec;
                h = h * 31 + fakeMessage.readState;
                h = h * 31 + (int) (fakeMessage.replyToMsgId ^ (fakeMessage.replyToMsgId >>> 32));
                h = h * 31 + fakeMessage.viewsCount;
                if (fakeMessage.text != null) h = h * 31 + fakeMessage.text.hashCode();
                if (fakeMessage.entitiesJson != null) h = h * 31 + fakeMessage.entitiesJson.hashCode();
                if (fakeMessage.reactionsJson != null) h = h * 31 + fakeMessage.reactionsJson.hashCode();
                if (fakeMessage.serviceMetaJson != null) h = h * 31 + fakeMessage.serviceMetaJson.hashCode();
                if (fakeMessage.fwdFromName != null) h = h * 31 + fakeMessage.fwdFromName.hashCode();
                if (fakeMessage.senderName != null) h = h * 31 + fakeMessage.senderName.hashCode();
                if (fakeMessage.mediaType != null) h = h * 31 + fakeMessage.mediaType.hashCode();
                if (fakeMessage.mediaPath != null) h = h * 31 + fakeMessage.mediaPath.hashCode();
                h = h * 31 + (int) (fakeMessage.documentId ^ (fakeMessage.documentId >>> 32));
                if (fakeMessage.mimeType != null) h = h * 31 + fakeMessage.mimeType.hashCode();
                if (fakeMessage.stickerAlt != null) h = h * 31 + fakeMessage.stickerAlt.hashCode();
                if (fakeMessage.tlDocBlob != null) h = h * 31 + fakeMessage.tlDocBlob.length;
            }
            if (messageObject != null && messageObject.replyMessageObject != null) {
                h = h * 31 + messageObject.replyMessageObject.getId();
                if (messageObject.customReplyName != null) {
                    h = h * 31 + messageObject.customReplyName.hashCode();
                }
                if (messageObject.replyMessageObject.messageOwner != null
                        && messageObject.replyMessageObject.messageOwner.message != null) {
                    h = h * 31 + messageObject.replyMessageObject.messageOwner.message.hashCode();
                }
            }
            this.contentHash = h;
        }
    }

    public static ColgramFakeChatActivity openThread(long threadId) {
        Bundle args = new Bundle();
        args.putLong(ARG_THREAD_ID, threadId);
        return new ColgramFakeChatActivity(args);
    }

    public static ColgramFakeChatActivity openForUser(long realUserId) {
        Bundle args = new Bundle();
        args.putLong(ARG_REAL_USER_ID, realUserId);
        args.putLong(ARG_REAL_DIALOG_ID, realUserId);
        return new ColgramFakeChatActivity(args);
    }

    public static ColgramFakeChatActivity openForDialog(long realDialogId) {
        Bundle args = new Bundle();
        args.putLong(ARG_REAL_DIALOG_ID, realDialogId);
        if (realDialogId > 0L) {
            args.putLong(ARG_REAL_USER_ID, realDialogId);
        }
        return new ColgramFakeChatActivity(args);
    }

    public ColgramFakeChatActivity(Bundle args) {
        super(args);
    }

    public void setPendingImportNotice(String notice) {
        this.pendingImportNotice = notice;
    }

    private void deliverOrQueueImportNotice(String notice) {
        if (TextUtils.isEmpty(notice) || destroyed) return;
        Activity act = getParentActivity();
        if (fakeWallpaperHostActive && act != null && !act.isFinishing() && !act.isDestroyed()) {
            AndroidUtilities.runOnUIThread(() -> {
                Activity cur = getParentActivity();
                if (!destroyed && fakeWallpaperHostActive && cur != null && !cur.isFinishing() && !cur.isDestroyed()) {
                    ColgramUiKit.showNotice(ColgramFakeChatActivity.this, R.drawable.msg_download, notice, false);
                }
            }, 120L);
        } else {
            pendingImportNotice = notice;
        }
    }

    private final ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "colgram-fake-chat-io");
        t.setDaemon(true);
        return t;
    });

    private void safeRunIo(Runnable task) {
        if (task == null || destroyed || ioExec.isShutdown()) {
            return;
        }
        try {
            ioExec.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    private long threadId;
    private long realUserId;
    private long realDialogId;
    private ColgramFakeChatStore.FakeThread thread;
    private final List<ColgramFakeChatStore.FakeMessage> storedMessages = new ArrayList<>();
    private final List<DisplayRow> displayRows = new ArrayList<>();
    private final Map<Long, MessageObject> messageObjectByRowId = new HashMap<>();

    private volatile boolean destroyed;
    private boolean sendAsOut = true;
    private long activeGroupSenderUserId;
    private String activeGroupSenderName = "";
    private boolean directorBarVisible = false;
    private ColgramFakeChatStore.FakeMessage replyingToMessage;
    private String pendingReplyQuoteText = "";
    private ColgramFakeChatStore.FakeMessage editingMessage;
    private int pendingCustomTimestampSec;
    private String pendingForwardName = "";
    private long pendingForwardUserId;
    private long highlightedRowId;
    private Runnable clearHighlightRunnable;

    // Live auto-reply simulation state (e.g. "печатает..." for 3s/5s/10s -> incoming message + sound)
    private String tempSimulatedActivityMode;
    private Runnable activeAutoReplyRunnable;

    // In-chat search state
    private ActionBarMenuItem searchMenuItem;
    private LinearLayout searchNavBar;
    private TextView searchCounterView;
    private ImageView searchPrevBtn;
    private ImageView searchNextBtn;
    private final List<Long> searchMatchRowIds = new ArrayList<>();
    private int searchMatchIndex = -1;

    // Local Telegram pop sounds (R.raw.sound_in / R.raw.sound_out)
    private SoundPool soundPool;
    private int soundInId;
    private int soundOutId;

    // UI references
    private SizeNotifierFrameLayout contentView;
    private ColgramVideoWallpaperView fakeVideoWallpaperView;
    private String fakeLoadedWallpaperImagePath;
    private android.graphics.drawable.BitmapDrawable fakeLoadedWallpaperDrawable;
    private Drawable fakeServerWallpaperDrawable;
    private boolean fakeServerWallpaperMotion;
    private boolean fakeWallpaperHostActive;
    private int fakeWallpaperLoadGen;
    private GlassSourceColor glassSource;
    private GlassSourceRenderNode glassRenderNode;
    private DownscaleScrollableNoiseSuppressor fakeNoiseSuppressor;
    private IBlur3Capture fakeBlurCapture;
    private ViewPositionWatcher glassViewPositionWatcher;
    private final ArrayList<RectF> fakeBlurPositions = new ArrayList<>();
    private final RectF fakeBlurTopRect = new RectF();
    private final RectF fakeBlurBottomRect = new RectF();
    private final Rect savedGlassWallpaperBounds = new Rect();
    private boolean fakeGlassBlurDirty = true;
    private String pendingImportNotice;
    private BlurredBackgroundDrawableViewFactory glassFactory;
    private BlurredBackgroundDrawable inputPillGlassBg;
    private BlurredBackgroundDrawable sendCircleGlassBg;
    private BlurredBackgroundDrawable pinnedGlassBg;
    private BlurredBackgroundDrawable searchGlassBg;
    private View topFadeView;
    private View bottomFadeView;
    private LinearLayout topOverlayColumn;
    private FakeChatHeaderContainer headerContainer;
    private ActionBarMenuItem callMenuItem;
    private ActionBarMenuItem moreMenuItem;
    private ActionBarMenuSubItem muteSubItem;
    private View stealthOverflowGap;
    private ActionBarMenuSubItem senderSwitchSubItem;
    private ActionBarMenuSubItem autoReplySubItem;
    private ActionBarMenuSubItem statusProfileSubItem;
    private ActionBarMenuSubItem eventCallSubItem;
    private ActionBarMenuSubItem importRealChatSubItem;
    private ActionBarMenuSubItem addMemberSubItem;
    private ActionBarMenuSubItem wallpaperSubItem;
    private ActionBarMenuSubItem exportJsonSubItem;
    private ActionBarMenuSubItem guideSubItem;
    private ActionBarMenuSubItem directorSubItem;

    // Native Telegram Selection ActionMode UI (1:1 ChatActivity)
    private final ColgramFakeChatStore.SelectionState selectionState = new ColgramFakeChatStore.SelectionState();
    private ActionBarMenu selectionActionMode;
    private AnimatedTextView selectedCountTextView;
    private ActionBarMenuItem selReplyItem;
    private ActionBarMenuItem selEditItem;
    private ActionBarMenuItem selSwitchSideItem;
    private ActionBarMenuItem selCopyItem;
    private ActionBarMenuItem selForwardItem;
    private ActionBarMenuItem selDeleteItem;

    // Theme provider wrapper ensuring ChatMessageCell selection circles ALWAYS use active Telegram theme accent (NEVER legacy green!)
    private final Theme.ResourcesProvider fakeChatThemeProvider = new Theme.ResourcesProvider() {
        @Override
        public int getColor(int key) {
            if (key == Theme.key_checkbox) {
                int cb = resourceProvider != null
                        ? resourceProvider.getColor(Theme.key_checkbox)
                        : Theme.getColor(Theme.key_checkbox);
                int accent = resourceProvider != null
                        ? resourceProvider.getColor(Theme.key_featuredStickers_addButton)
                        : Theme.getColor(Theme.key_featuredStickers_addButton);
                return ColgramFakeChatStore.resolveSelectionAccentColor(cb, accent);
            }
            return resourceProvider != null ? resourceProvider.getColor(key) : Theme.getColor(key);
        }

        @Override
        public int getColorOrDefault(int key) {
            if (key == Theme.key_checkbox) {
                return getColor(key);
            }
            return resourceProvider != null ? resourceProvider.getColorOrDefault(key) : Theme.getColor(key);
        }

        @Override
        public int getCurrentColor(int key) {
            if (key == Theme.key_checkbox) {
                return getColor(key);
            }
            return resourceProvider != null ? resourceProvider.getCurrentColor(key) : Theme.getColor(key);
        }

        @Override
        public Drawable getDrawable(String drawableKey) {
            return resourceProvider != null ? resourceProvider.getDrawable(drawableKey) : null;
        }

        @Override
        public Paint getPaint(String paintKey) {
            return resourceProvider != null ? resourceProvider.getPaint(paintKey) : Theme.getThemePaint(paintKey);
        }

        @Override
        public boolean hasGradientService() {
            return resourceProvider != null && resourceProvider.hasGradientService();
        }

        @Override
        public boolean isDark() {
            return resourceProvider != null ? resourceProvider.isDark() : Theme.isCurrentThemeDark();
        }

        @Override
        public void applyServiceShaderMatrix(int w, int h, float translationX, float translationY) {
            if (resourceProvider != null) {
                resourceProvider.applyServiceShaderMatrix(w, h, translationX, translationY);
            } else {
                Theme.applyServiceShaderMatrix(w, h, translationX, translationY);
            }
        }

        @Override
        public ColorFilter getAnimatedEmojiColorFilter() {
            return resourceProvider != null
                    ? resourceProvider.getAnimatedEmojiColorFilter()
                    : Theme.chat_animatedEmojiTextColorFilter;
        }
    };

    // Native Telegram 48dp Pinned Message top banner
    private FrameLayout pinnedBanner;
    private View pinnedAccentLine;
    private BackupImageView pinnedThumbView;
    private TextView pinnedTitleView;
    private TextView pinnedPreviewView;
    private ImageView pinnedCloseBtn;
    private View pinnedShadowLine;

    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private boolean allowListVerticalScroll = true;
    private Dialog activeFakeCallDialog;
    private ChatAdapter chatAdapter;
    private ChatMessageSharedResources sharedResources;

    // Composer UI (Telegram 12.10.6 floating Liquid Glass pill + separate 46dp Send/Mic circle)
    private LinearLayout composerRoot;
    private LinearLayout inputPillCard;
    private LinearLayout inputRow;
    private LinearLayout contextBanner;
    private ImageView contextBannerIcon;
    private View contextBannerBar;
    private BackupImageView contextBannerThumb;
    private TextView contextBannerTitle;
    private TextView contextBannerSub;
    private ImageView contextBannerClose;

    // Native Telegram ChatAttachAlert + Scrim ActionBarPopupWindow / ReactionsContainerLayout state
    private ChatAttachAlert chatAttachAlert;
    private ActionBarPopupWindow scrimPopupWindow;
    private View scrimDimView;
    private View scrimFocusView;
    private Bitmap scrimBlurBgBitmap;
    private final GlassSourceBitmap scrimBlur3SourceBitmap = new GlassSourceBitmap();
    private final BlurredBackgroundDrawableViewFactory scrimBlur3Factory = new BlurredBackgroundDrawableViewFactory(scrimBlur3SourceBitmap);
    private final List<View> activeReactionBursts = new ArrayList<>();
    private boolean pendingEmojiReplace;

    private HorizontalScrollView formatScroll;
    private TextView fmtBoldBtn;
    private TextView fmtItalicBtn;
    private TextView fmtUnderlineBtn;
    private TextView fmtStrikeBtn;
    private TextView fmtMonoBtn;
    private TextView fmtSpoilerBtn;
    private TextView fmtQuoteBtn;
    private TextView fmtLinkBtn;
    private TextView fmtClearBtn;

    private LinearLayout recordingBanner;
    private View recordingDotView;
    private TextView recordingTimerView;
    private TextView recordingCancelBtn;
    private ImageView emojiToggleBtn;
    private EditTextCaption editText;
    private ImageView attachBtn;
    private ImageView sendBtn;
    private boolean lastSendBtnMode;
    private long lastContextMenuShownAtMs;
    private FrameLayout emojiDrawerContainer;
    private EmojiView emojiView;
    private boolean emojiSearchOpen;

    // Exact edge-to-edge WindowInsets & IME state (1:1 real ChatActivity — zero levitating composer!)
    private final WindowInsetsStateHolder windowInsetsStateHolder = new WindowInsetsStateHolder(this::applyComposerBottomInset);
    private boolean animatedInsetsSubscribed;
    private boolean hasWindowInsets;
    private boolean lastImeVisible;
    private int insetSystemLeft;
    private int insetSystemRight;
    private int navBarBottomInset;
    private int imeBottomInset;
    private int currentComposerBottomOffset;

    // Formatting state
    private final int[] lastSel = new int[]{0, 0};
    private final int[] pendingStyleFlags = new int[]{0};
    private final int[] pendingInsert = new int[]{0, 0};
    private boolean suppressWatchers;
    private boolean applyingPending;

    // Voice recording state
    private MediaRecorder voiceRecorder;
    private boolean syntheticVoiceRecording;
    private String voiceRecordingPath;
    private long voiceRecordingStartMs;
    private boolean micHoldRecordingActive;
    private boolean micHoldCancelled;
    private float micHoldStartX;
    private Runnable micHoldStartRunnable;
    private final Runnable recordingTickRunnable = new Runnable() {
        @Override
        public void run() {
            if ((voiceRecorder == null && !syntheticVoiceRecording) || destroyed) return;
            int sec = Math.max(0, (int) ((System.currentTimeMillis() - voiceRecordingStartMs) / 1000L));
            if (recordingTimerView != null) {
                recordingTimerView.setText(ColgramFakeChatStore.formatDurationMmSs(sec));
            }
            if (recordingDotView != null) {
                long phase = (System.currentTimeMillis() / 450L) & 1L;
                recordingDotView.setAlpha(phase == 0L ? 1.0f : 0.35f);
            }
            AndroidUtilities.runOnUIThread(this, 250);
        }
    };

    private ColgramFakeChatListActivity.AvatarPickedCallback pendingAvatarCallback;
    private int keyboardHeight;

    @Override
    public boolean onFragmentCreate() {
        Bundle args = getArguments();
        if (args != null) {
            threadId = args.getLong(ARG_THREAD_ID, 0L);
            realUserId = args.getLong(ARG_REAL_USER_ID, 0L);
            realDialogId = args.getLong(ARG_REAL_DIALOG_ID, realUserId);
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            ColgramFakeChatStore.init(ctx);
            if (threadId > 0L) {
                thread = ColgramFakeChatStore.getThread(ctx, threadId);
            } else if (realDialogId < 0L) {
                long chatId = -realDialogId;
                TLRPC.Chat realChat = MessagesController.getInstance(currentAccount).getChat(chatId);
                boolean isChannel = realChat != null && ChatObject.isChannelAndNotMegaGroup(realChat);
                String peerType = isChannel ? ColgramFakeChatStore.PEER_TYPE_CHANNEL : ColgramFakeChatStore.PEER_TYPE_GROUP;
                String fallbackName = realChat != null && !TextUtils.isEmpty(realChat.title)
                        ? realChat.title : (isChannel ? "Канал" : "Группа");
                String fallbackUname = realChat != null ? ChatObject.getPublicUsername(realChat) : "";
                boolean verified = realChat != null && realChat.verified;
                int members = realChat != null ? Math.max(0, realChat.participants_count) : 0;
                long emojiDocId = realChat != null ? DialogObject.getEmojiStatusDocumentId(realChat.emoji_status) : 0L;
                thread = ColgramFakeChatStore.createOrGetThreadForDialog(
                        ctx, currentAccount, realDialogId, peerType, fallbackName, fallbackUname,
                        members, verified, false, emojiDocId);
            } else if (realUserId > 0L || realDialogId > 0L) {
                long uid = realUserId > 0L ? realUserId : realDialogId;
                TLRPC.User realUser = MessagesController.getInstance(currentAccount).getUser(uid);
                String fallbackName = realUser != null ? UserObject.getUserName(realUser) : ("User " + uid);
                String fallbackUname = realUser != null ? UserObject.getPublicUsername(realUser) : "";
                boolean verified = realUser != null && realUser.verified;
                boolean premium = realUser != null && realUser.premium;
                long emojiDocId = realUser != null
                        ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status)
                        : 0L;
                thread = ColgramFakeChatStore.createOrGetThreadForUser(
                        ctx, currentAccount, uid, fallbackName, fallbackUname,
                        verified, premium, emojiDocId);
            }
            if (thread != null) {
                threadId = thread.id;
                realUserId = thread.realUserId;
                realDialogId = thread.resolveRealDialogId();
                if (thread.isChannel()) {
                    sendAsOut = false;
                }
            }
        }
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didSetNewWallpapper);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didSetNewTheme);
        NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
        if (nc != null) {
            nc.addObserver(this, NotificationCenter.messagePlayingDidStart);
            nc.addObserver(this, NotificationCenter.messagePlayingPlayStateChanged);
            nc.addObserver(this, NotificationCenter.messagePlayingDidReset);
            nc.addObserver(this, NotificationCenter.messagePlayingProgressDidChanged);
        }
        return super.onFragmentCreate();
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public EdgeToEdgeSupportMode getEdgeToEdgeSupportMode() {
        return EdgeToEdgeSupportMode.FULL;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (animatedInsetsSubscribed) {
            animatedInsetsSubscribed = false;
            Activity act = getParentActivity();
            if (act instanceof LaunchActivity && ((LaunchActivity) act).getRootAnimatedInsetsListener() != null) {
                try {
                    ((LaunchActivity) act).getRootAnimatedInsetsListener().unsubscribeFromWindowInsetsAnimation(windowInsetsStateHolder);
                } catch (Throwable ignored) {}
            }
        }
        AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
        selectionState.clear();
        fakeWallpaperLoadGen++;
        fakeWallpaperHostActive = false;
        if (fakeVideoWallpaperView != null) {
            try { fakeVideoWallpaperView.releasePlayer(); } catch (Throwable ignored) {}
            fakeVideoWallpaperView = null;
        }
        fakeLoadedWallpaperImagePath = null;
        fakeLoadedWallpaperDrawable = null;
        fakeServerWallpaperDrawable = null;
        fakeServerWallpaperMotion = false;
        cancelActiveAutoReply();
        closeMessageMenu();
        if (scrimBlurBgBitmap != null && !scrimBlurBgBitmap.isRecycled()) {
            try { scrimBlurBgBitmap.recycle(); } catch (Throwable ignored) {}
        }
        scrimBlurBgBitmap = null;
        if (chatAttachAlert != null) {
            try { chatAttachAlert.onDestroy(); } catch (Throwable ignored) {}
            chatAttachAlert = null;
        }
        if (activeFakeCallDialog != null) {
            try { activeFakeCallDialog.dismiss(); } catch (Throwable ignored) {}
            activeFakeCallDialog = null;
        }
        if (clearHighlightRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(clearHighlightRunnable);
            clearHighlightRunnable = null;
        }
        clearActiveReactionBursts();
        if (micHoldStartRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(micHoldStartRunnable);
            micHoldStartRunnable = null;
        }
        cancelVoiceRecording(true);
        saveDraftSilently();
        releaseSounds();
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didSetNewWallpapper);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didSetNewTheme);
        NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
        if (nc != null) {
            nc.removeObserver(this, NotificationCenter.messagePlayingDidStart);
            nc.removeObserver(this, NotificationCenter.messagePlayingPlayStateChanged);
            nc.removeObserver(this, NotificationCenter.messagePlayingDidReset);
            nc.removeObserver(this, NotificationCenter.messagePlayingProgressDidChanged);
        }
        if (headerContainer != null) {
            headerContainer.cleanup();
        }
        if (editText != null) {
            try { editText.hideActionMode(); } catch (Throwable ignored) {}
            try { editText.closeCreationLinkDialog(true); } catch (Throwable ignored) {}
            try { editText.recycleEmojis(); } catch (Throwable ignored) {}
        }
        if (selectionActionMode != null && selectionPreDrawListener != null) {
            try {
                selectionActionMode.getViewTreeObserver().removeOnPreDrawListener(selectionPreDrawListener);
            } catch (Throwable ignored) {}
            selectionPreDrawListener = null;
        }
        destroyEmojiView();
        ioExec.shutdownNow();
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        super.onResume();
        AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
        fakeWallpaperHostActive = true;
        if (fakeVideoWallpaperView != null) {
            fakeVideoWallpaperView.setHostPaused(false);
        }
        if (contentView != null) {
            contentView.onResume();
            applyFakeChatWallpaper(getParentActivity());
            syncRootWindowInsetsOnResume();
        }
        if (headerContainer != null) {
            headerContainer.bind();
        }
        if (chatAttachAlert != null) {
            try { chatAttachAlert.onResume(); } catch (Throwable ignored) {}
        }
        updateOverflowMenuItems();
        fakeGlassBlurDirty = true;
        if (!TextUtils.isEmpty(pendingImportNotice)) {
            final String queuedNotice = pendingImportNotice;
            pendingImportNotice = null;
            AndroidUtilities.runOnUIThread(() -> {
                Activity cur = getParentActivity();
                if (!destroyed && fakeWallpaperHostActive && cur != null && !cur.isFinishing() && !cur.isDestroyed()) {
                    ColgramUiKit.showNotice(ColgramFakeChatActivity.this, R.drawable.msg_download, queuedNotice, false);
                }
            }, 120L);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        closeMessageMenu();
        if (chatAttachAlert != null) {
            try { chatAttachAlert.onPause(); } catch (Throwable ignored) {}
        }
        AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
        keyboardHeight = 0;
        imeBottomInset = 0;
        lastImeVisible = false;
        applyComposerBottomInset();
        fakeWallpaperHostActive = false;
        if (fakeVideoWallpaperView != null) {
            fakeVideoWallpaperView.setHostPaused(true);
        }
        if (micHoldStartRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(micHoldStartRunnable);
            micHoldStartRunnable = null;
        }
        micHoldRecordingActive = false;
        micHoldCancelled = false;
        cancelVoiceRecording(true);
        saveDraftSilently();
        if (contentView != null) {
            contentView.onPause();
        }
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (scrimPopupWindow != null && scrimPopupWindow.isShowing()) {
            if (invoked) closeMessageMenu();
            return false;
        }
        if (isSelectionModeActive()) {
            if (invoked) exitSelectionMode(true);
            return false;
        }
        if (actionBar != null && actionBar.isSearchFieldVisible()) {
            if (invoked) actionBar.closeSearchField();
            return false;
        }
        if (emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
            if (emojiSearchOpen && emojiView != null) {
                if (invoked) {
                    emojiSearchOpen = false;
                    try {
                        emojiView.closeSearch(true);
                        emojiView.hideSearchKeyboard();
                    } catch (Throwable ignored) {}
                    applyComposerBottomInset();
                }
                return false;
            }
            if (invoked) closeEmojiDrawer();
            return false;
        }
        if (voiceRecorder != null || syntheticVoiceRecording) {
            if (invoked) cancelVoiceRecording(true);
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (destroyed) return;
        if (id == NotificationCenter.didSetNewWallpapper || id == NotificationCenter.didSetNewTheme) {
            if (id == NotificationCenter.didSetNewTheme && chatAttachAlert != null) {
                try {
                    if (chatAttachAlert.isShowing()) {
                        chatAttachAlert.dismiss();
                    }
                } catch (Throwable ignored) {}
                try { chatAttachAlert.onDestroy(); } catch (Throwable ignored) {}
                chatAttachAlert = null;
            }
            applyFakeChatWallpaper(getParentActivity());
            applyChatThemeColors();
            if (headerContainer != null) headerContainer.bind();
            if (chatAdapter != null) chatAdapter.notifyDataSetChanged();
            invalidateVisibleChatCells();
        } else if (id == NotificationCenter.messagePlayingDidStart
                || id == NotificationCenter.messagePlayingPlayStateChanged
                || id == NotificationCenter.messagePlayingDidReset
                || id == NotificationCenter.messagePlayingProgressDidChanged) {
            updatePlayingCells();
        }
    }

    private void updatePlayingCells() {
        if (listView == null) return;
        for (int i = 0, n = listView.getChildCount(); i < n; i++) {
            View child = listView.getChildAt(i);
            if (child instanceof ChatMessageCell) {
                ChatMessageCell cell = (ChatMessageCell) child;
                try {
                    cell.updatePlayingMessageProgress();
                    cell.updateButtonState(false, true, false);
                } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public View createView(Context context) {
        ColgramFakeChatStore.init(context);
        if (thread == null) {
            thread = ColgramFakeChatStore.createCustomThread(
                    context, currentAccount, "Собеседник", "", "", false, false, 0L,
                    ColgramFakeChatStore.STATUS_ONLINE, "");
            if (thread != null) {
                threadId = thread.id;
            } else {
                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось создать чат", true);
            }
        }

        // Initialize native Telegram chat drawables/gradients even if opened before any real chat
        Theme.createChatResources(context, false);
        hasOwnBackground = true;

        // Permanently locked false: zero on-canvas director/sandbox/Koliti chrome EVER (1:1 native Telegram)
        directorBarVisible = false;

        sharedResources = new ChatMessageSharedResources(context);
        initSounds(context);

        // Native Telegram 12.10.6 Liquid Glass source & factory (RenderNode blur on API 31+, color fallback on API <31)
        fakeBlurPositions.clear();
        fakeBlurPositions.add(fakeBlurTopRect);
        fakeBlurPositions.add(fakeBlurBottomRect);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SharedConfig.chatBlurEnabled()) {
            fakeNoiseSuppressor = new DownscaleScrollableNoiseSuppressor();
            glassRenderNode = new GlassSourceRenderNode(null);
            glassRenderNode.setScrollableNoiseSuppressor(fakeNoiseSuppressor, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);
            glassFactory = new BlurredBackgroundDrawableViewFactory(glassRenderNode);
            glassFactory.setLiquidGlassEffectAllowed(LiteMode.isEnabled(LiteMode.FLAG_LIQUID_GLASS));
        } else {
            fakeNoiseSuppressor = null;
            glassRenderNode = null;
            glassSource = new GlassSourceColor();
            glassSource.setColor(0x00000000);
            glassFactory = new BlurredBackgroundDrawableViewFactory(glassSource);
        }

        // ActionBar with native BackDrawable + Liquid Glass floating pills + FakeChatHeaderContainer
        actionBar.setBackButtonDrawable(new BackDrawable(false));
        actionBar.setAllowOverlayTitle(false);
        actionBar.setCastShadows(false);
        actionBar.setAddToContainer(false);
        actionBar.setOccupyStatusBar(true);

        headerContainer = new FakeChatHeaderContainer(context);
        int headerRightMargin = (thread != null && thread.isChannel()) ? 60 : 104;
        actionBar.addView(headerContainer, 0, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT,
                Gravity.TOP | Gravity.LEFT, 60, 0, headerRightMargin, 0));

        ActionBarMenu menu = actionBar.createMenu();
        searchMenuItem = menu.addItem(MENU_SEARCH, R.drawable.msg_search).setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onSearchExpand() {
                        if (headerContainer != null) headerContainer.setVisibility(View.GONE);
                        if (callMenuItem != null) callMenuItem.setVisibility(View.GONE);
                        if (moreMenuItem != null) moreMenuItem.setVisibility(View.GONE);
                        if (searchNavBar != null) searchNavBar.setVisibility(View.VISIBLE);
                        runInChatSearch("");
                    }

                    @Override
                    public void onSearchCollapse() {
                        if (headerContainer != null) headerContainer.setVisibility(View.VISIBLE);
                        if (callMenuItem != null) {
                            callMenuItem.setVisibility(thread != null && thread.isChannel() ? View.GONE : View.VISIBLE);
                        }
                        if (moreMenuItem != null) moreMenuItem.setVisibility(View.VISIBLE);
                        if (searchMenuItem != null) searchMenuItem.setVisibility(View.GONE);
                        if (searchNavBar != null) searchNavBar.setVisibility(View.GONE);
                        searchMatchRowIds.clear();
                        searchMatchIndex = -1;
                    }

                    @Override
                    public void onTextChanged(EditText et) {
                        runInChatSearch(et == null || et.getText() == null ? "" : et.getText().toString());
                    }
                });
        searchMenuItem.setSearchFieldHint(LocaleController.getString(R.string.Search));
        searchMenuItem.setVisibility(View.GONE);

        callMenuItem = menu.addItem(MENU_CALL, R.drawable.msg_calls);
        callMenuItem.setContentDescription(LocaleController.getString(R.string.Call));
        callMenuItem.setOnLongClickListener(v -> {
            showFakeCallModePickerSheet();
            return true;
        });
        if (thread != null && thread.isChannel()) {
            callMenuItem.setVisibility(View.GONE);
        }

        moreMenuItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other);
        moreMenuItem.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_fakechat_stealth");
        moreMenuItem.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
        muteSubItem = moreMenuItem.addSubItem(SUB_MUTE, R.drawable.msg_mute, LocaleController.getString(R.string.MuteNotifications));
        moreMenuItem.addSubItem(SUB_VIDEO_CALL, R.drawable.msg_videocall, LocaleController.getString(R.string.VideoCall));
        moreMenuItem.addSubItem(SUB_SEARCH, R.drawable.msg_search, LocaleController.getString(R.string.Search));
        moreMenuItem.addSubItem(SUB_CLEAR_HISTORY, R.drawable.msg_clear, LocaleController.getString(R.string.ClearHistory));
        moreMenuItem.addSubItem(SUB_DELETE_CHAT, R.drawable.msg_delete, LocaleController.getString(R.string.DeleteChatUser));
        stealthOverflowGap = moreMenuItem.addColoredGap();
        senderSwitchSubItem = moreMenuItem.addSubItem(SUB_TOGGLE_SENDER, R.drawable.msg_send, "Писать от: Вы");
        autoReplySubItem = moreMenuItem.addSubItem(SUB_AUTO_REPLY, R.drawable.msg_online, "Авто-ответ собеседника");
        statusProfileSubItem = moreMenuItem.addSubItem(SUB_STATUS_PROFILE, R.drawable.msg_openprofile, "Статус и профиль");
        eventCallSubItem = moreMenuItem.addSubItem(SUB_EVENT_CALL, R.drawable.msg_calls, "Событие / Звонок");
        addMemberSubItem = moreMenuItem.addSubItem(SUB_ADD_MEMBER, R.drawable.msg_contact_add, "Добавить участника");
        wallpaperSubItem = moreMenuItem.addSubItem(SUB_WALLPAPER, R.drawable.msg_background, "Обои чата");
        importRealChatSubItem = moreMenuItem.addSubItem(SUB_IMPORT_REAL_CHAT, R.drawable.msg_download, "Импорт из обычного чата");
        exportJsonSubItem = moreMenuItem.addSubItem(SUB_EXPORT_JSON, R.drawable.msg_share, "Экспорт чата (JSON)");
        directorSubItem = moreMenuItem.addSubItem(SUB_DIRECTOR_TOGGLE, R.drawable.msg_edit, "Доп. инструменты");
        guideSubItem = moreMenuItem.addSubItem(SUB_GUIDE, R.drawable.msg_help, "Справка");
        updateOverflowMenuItems();

        actionBar.setupGlass(
                glassFactory,
                BlurredBackgroundProviderImpl.topPanelChatActivity(resourceProvider),
                false);
        createSelectionActionMode();
        actionBar.setOnActionModeFactorChangeListener(() -> {
            float factor = actionBar != null ? actionBar.getActionModeFactor() : 0f;
            if (headerContainer != null) {
                headerContainer.setAlpha(Math.max(0f, 1f - factor * 1.4f));
                headerContainer.setVisibility(factor >= 0.99f ? View.INVISIBLE : View.VISIBLE);
            }
            if (actionBar != null) {
                actionBar.invalidate();
            }
        });
        menu.bringToFront();

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    if (isSelectionModeActive()) {
                        exitSelectionMode(true);
                    } else {
                        finishFragment();
                    }
                } else if (id == ACTION_MODE_REPLY) {
                    List<ColgramFakeChatStore.FakeMessage> sel = selectionState.getOrderedSelectedMessages(storedMessages);
                    exitSelectionMode(true);
                    if (sel.size() == 1) {
                        beginReplyTo(sel.get(0));
                    }
                } else if (id == ACTION_MODE_EDIT) {
                    List<ColgramFakeChatStore.FakeMessage> sel = selectionState.getOrderedSelectedMessages(storedMessages);
                    exitSelectionMode(true);
                    if (sel.size() == 1) {
                        beginEditMessage(sel.get(0));
                    }
                } else if (id == ACTION_MODE_SWITCH_SIDE) {
                    switchSideSelectedMessages();
                } else if (id == ACTION_MODE_COPY) {
                    copySelectedMessages();
                } else if (id == ACTION_MODE_FORWARD) {
                    showForwardSelectedToFakeChatSheet(selectionState.getOrderedSelectedMessages(storedMessages));
                } else if (id == ACTION_MODE_DELETE) {
                    confirmDeleteSelectedMessages();
                } else if (id == MENU_CALL) {
                    showFakeCallPreviewSheet(false);
                } else if (id == SUB_MUTE) {
                    toggleThreadMute();
                } else if (id == SUB_VIDEO_CALL) {
                    showFakeCallPreviewSheet(true);
                } else if (id == SUB_SEARCH) {
                    openInChatSearch();
                } else if (id == SUB_CLEAR_HISTORY) {
                    confirmClearChat();
                } else if (id == SUB_DELETE_CHAT) {
                    confirmDeleteCurrentThread();
                } else if (id == SUB_TOGGLE_SENDER) {
                    toggleActiveSenderStealthily();
                } else if (id == SUB_AUTO_REPLY) {
                    showAutoReplySchedulerSheet();
                } else if (id == SUB_STATUS_PROFILE) {
                    showStatusAndProfileChooserSheet();
                } else if (id == SUB_EVENT_CALL) {
                    showAddServiceEventSheet();
                } else if (id == SUB_ADD_MEMBER) {
                    showGroupSenderPickerSheet();
                } else if (id == SUB_WALLPAPER) {
                    presentFragment(new WallpapersListActivity(WallpapersListActivity.TYPE_ALL));
                } else if (id == SUB_IMPORT_REAL_CHAT) {
                    openRealChatImportFlow();
                } else if (id == SUB_EXPORT_JSON) {
                    exportCurrentThreadJsonAsync();
                } else if (id == SUB_DIRECTOR_TOGGLE) {
                    showStealthDirectorPopup(moreMenuItem != null ? moreMenuItem : (attachBtn != null ? attachBtn : sendBtn));
                } else if (id == SUB_GUIDE) {
                    ColgramGuideSheet.show(ColgramFakeChatActivity.this, ColgramGuideSheet.GUIDE_FAKECHAT);
                }
            }
        });

        // Root edge-to-edge SizeNotifierFrameLayout with real Telegram / Colgram Wallpaper + motion!
        // Override isActionBarVisible/isStatusBarVisible -> false so wallpaper fills edge-to-edge
        // behind the transparent Liquid Glass header & status bar (zero previous-fragment bleed-through!).
        contentView = new SizeNotifierFrameLayout(context, parentLayout) {
            @Override
            protected boolean isActionBarVisible() {
                return false;
            }

            @Override
            protected boolean isStatusBarVisible() {
                return false;
            }

            @Override
            protected Drawable getNewDrawable() {
                if (fakeLoadedWallpaperDrawable != null) {
                    return fakeLoadedWallpaperDrawable;
                }
                if (fakeServerWallpaperDrawable != null) {
                    return fakeServerWallpaperDrawable;
                }
                return super.getNewDrawable();
            }

            @Override
            protected boolean getNewDrawableMotion() {
                if (fakeLoadedWallpaperDrawable != null
                        || (fakeVideoWallpaperView != null && fakeVideoWallpaperView.getVisibility() == View.VISIBLE)) {
                    return false;
                }
                if (fakeServerWallpaperDrawable != null) {
                    return fakeServerWallpaperMotion;
                }
                return super.getNewDrawableMotion();
            }

            @Override
            protected void dispatchDraw(Canvas canvas) {
                if (fakeGlassBlurDirty) {
                    fakeGlassBlurDirty = false;
                    invalidateFakeGlassBlur();
                }
                super.dispatchDraw(canvas);
            }

            @Override
            protected void onLayout(boolean changed, int l, int t, int r, int b) {
                super.onLayout(changed, l, t, r, b);
                syncListEdgeToEdgePaddings();
                invalidateVisibleChatCells();
                if (changed || fakeGlassBlurDirty) {
                    fakeGlassBlurDirty = false;
                    invalidateFakeGlassBlur();
                }
            }
        };
        contentView.setOccupyStatusBar(true);
        navBarBottomInset = Math.max(0, AndroidUtilities.navigationBarHeight);
        imeBottomInset = 0;
        hasWindowInsets = false;
        if (context instanceof LaunchActivity && ((LaunchActivity) context).getRootAnimatedInsetsListener() != null) {
            windowInsetsStateHolder.setupAnimatedInsetsProvider(
                    ((LaunchActivity) context).getRootAnimatedInsetsListener(), contentView);
            animatedInsetsSubscribed = true;
        }
        ViewCompat.setOnApplyWindowInsetsListener(contentView, this::onApplyFakeChatWindowInsets);
        contentView.setDelegate((kbHeight, isWidthGreater) -> {
            int sanitizedKb = kbHeight > AndroidUtilities.dp(20) ? kbHeight : 0;
            keyboardHeight = sanitizedKb;
            if (!hasWindowInsets) {
                imeBottomInset = sanitizedKb;
            }
            if (sanitizedKb > AndroidUtilities.dp(20)
                    && !emojiSearchOpen
                    && emojiDrawerContainer != null
                    && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
                closeEmojiDrawer();
            }
            applyComposerBottomInset();
            invalidateVisibleChatCells();
        });
        fragmentView = contentView;

        // Layer 1: Edge-to-edge Messages RecyclerListView (reverseLayout=true, stackFromEnd=false => bottom-anchored 1:1 like Telegram!)
        listView = new FakeChatListView(context, fakeChatThemeProvider);
        listView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_fakechat_list");
        listView.setClipToPadding(false);
        listView.setVerticalScrollBarEnabled(true);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, true) {
            @Override
            public boolean canScrollVertically() {
                return allowListVerticalScroll && super.canScrollVertically();
            }
        };
        layoutManager.setStackFromEnd(false);
        listView.setLayoutManager(layoutManager);
        listView.setItemAnimator(null);
        chatAdapter = new ChatAdapter(context);
        chatAdapter.setHasStableIds(true);
        listView.setAdapter(chatAdapter);
        listView.setOnItemClickListener(new RecyclerListView.OnItemClickListenerExtended() {
            @Override
            public void onItemClick(View view, int position, float x, float y) {
                ColgramFakeChatStore.FakeMessage fm = extractFakeMessageFromRowView(view);
                if (fm == null) return;
                if (isSelectionModeActive()) {
                    if (view instanceof ChatMessageCell) {
                        ((ChatMessageCell) view).setLastTouchCoords(x, y);
                    }
                    toggleMessageSelection(fm, true);
                    return;
                }
                showMessageContextMenu(view, fm, x, y);
            }

            @Override
            public boolean hasDoubleTap(View view, int position) {
                if (isSelectionModeActive() || !(view instanceof ChatMessageCell)) {
                    return false;
                }
                ColgramFakeChatStore.FakeMessage fm = extractFakeMessageFromRowView(view);
                return fm != null && ColgramFakeChatStore.KIND_MESSAGE.equals(
                        ColgramFakeChatStore.normalizeMsgKind(fm.msgKind));
            }

            @Override
            public void onDoubleTap(View view, int position, float x, float y) {
                if (isSelectionModeActive() || !(view instanceof ChatMessageCell)) {
                    return;
                }
                ColgramFakeChatStore.FakeMessage fm = extractFakeMessageFromRowView(view);
                if (fm == null || !ColgramFakeChatStore.KIND_MESSAGE.equals(
                        ColgramFakeChatStore.normalizeMsgKind(fm.msgKind))) {
                    return;
                }
                String doubleTapSetting = null;
                try {
                    doubleTapSetting = MediaDataController.getInstance(currentAccount).getDoubleTapReaction();
                } catch (Throwable ignored) {}
                long customDocId = ColgramFakeChatStore.parseAnimatedReactionDocId(doubleTapSetting);
                String emoji = ColgramFakeChatStore.resolveDoubleTapReactionEmoji(doubleTapSetting);
                try {
                    view.performHapticFeedback(
                            HapticFeedbackConstants.KEYBOARD_TAP,
                            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                } catch (Throwable ignored) {}
                toggleReactionOnMessage(fm, emoji, customDocId);
            }
        });
        listView.setOnItemLongClickListener((RecyclerListView.OnItemLongClickListenerExtended) (view, position, x, y) -> {
            ColgramFakeChatStore.FakeMessage fm = extractFakeMessageFromRowView(view);
            if (fm == null) return false;
            if (view instanceof ChatMessageCell) {
                ((ChatMessageCell) view).setLastTouchCoords(x, y);
            }
            if (!isSelectionModeActive()) {
                enterSelectionMode(fm, view);
            } else {
                toggleMessageSelection(fm, true);
            }
            if (view instanceof ChatMessageCell) {
                startDragMultiSelect(position);
            }
            return true;
        });
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING && listView instanceof FakeChatListView) {
                    ((FakeChatListView) listView).resetSwipeIfIdle();
                }
            }

            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                invalidateVisibleChatCells();
                if (dx != 0 || dy != 0) {
                    invalidateFakeGlassBlur();
                }
            }
        });
        contentView.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        glassViewPositionWatcher = new ViewPositionWatcher(contentView);
        if (glassFactory != null) {
            glassFactory.setSourceRootView(glassViewPositionWatcher, contentView);
        }
        scrimBlur3Factory.setSourceRootView(glassViewPositionWatcher, contentView);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && fakeNoiseSuppressor != null) {
            fakeBlurCapture = new ViewGroupPartRenderer(listView, contentView, listView::drawChild);
        }

        // Subtle Telegram 12.10.6 top & bottom gradient scrims behind floating glass header & composer
        topFadeView = new View(context);
        topFadeView.setClickable(false);
        topFadeView.setFocusable(false);
        contentView.addView(topFadeView, new FrameLayout.LayoutParams(
                LayoutHelper.MATCH_PARENT,
                AndroidUtilities.statusBarHeight + AndroidUtilities.dp(64),
                Gravity.TOP));

        bottomFadeView = new View(context);
        bottomFadeView.setClickable(false);
        bottomFadeView.setFocusable(false);
        contentView.addView(bottomFadeView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, 88, Gravity.BOTTOM));

        // Layer 2: Floating Top Overlay (Glass ActionBar + Floating Glass Pinned Banner)
        topOverlayColumn = new LinearLayout(context);
        topOverlayColumn.setOrientation(LinearLayout.VERTICAL);
        topOverlayColumn.setClipChildren(false);
        topOverlayColumn.setClipToPadding(false);
        topOverlayColumn.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        buildPinnedBanner(context, topOverlayColumn);
        topOverlayColumn.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> syncListEdgeToEdgePaddings());
        contentView.addView(topOverlayColumn, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        // Layer 3: Floating Bottom Overlay (In-chat Search + Glass Composer Island + Emoji Drawer)
        buildComposer(context, contentView);

        // Layer 4: Telegram-style dimmed/blurred Scrim Overlay behind active message menu + focused bubble
        scrimDimView = new View(context) {
            private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            private final Rect srcRect = new Rect();
            private final Rect dstRect = new Rect();
            private final int[] contentLoc = new int[2];
            private final int[] focusLoc = new int[2];

            @Override
            protected void onDraw(Canvas canvas) {
                int w = getWidth();
                int h = getHeight();
                if (w <= 0 || h <= 0) return;
                if (scrimBlurBgBitmap != null && !scrimBlurBgBitmap.isRecycled()) {
                    srcRect.set(0, 0, scrimBlurBgBitmap.getWidth(), scrimBlurBgBitmap.getHeight());
                    dstRect.set(0, 0, w, h);
                    canvas.drawBitmap(scrimBlurBgBitmap, srcRect, dstRect, bmpPaint);
                    dimPaint.setColor(0x38000000);
                    canvas.drawRect(0, 0, w, h, dimPaint);
                } else {
                    dimPaint.setColor(0x66000000);
                    canvas.drawRect(0, 0, w, h, dimPaint);
                }
                if (scrimFocusView != null && scrimFocusView.isAttachedToWindow()) {
                    getLocationInWindow(contentLoc);
                    scrimFocusView.getLocationInWindow(focusLoc);
                    int dx = focusLoc[0] - contentLoc[0];
                    int dy = focusLoc[1] - contentLoc[1];
                    int saveCount = canvas.save();
                    canvas.translate(dx, dy);
                    try {
                        scrimFocusView.draw(canvas);
                    } catch (Throwable ignored) {}
                    canvas.restoreToCount(saveCount);
                }
            }
        };
        scrimDimView.setVisibility(View.GONE);
        scrimDimView.setAlpha(0f);
        scrimDimView.setClickable(true);
        scrimDimView.setOnClickListener(v -> closeMessageMenu());
        contentView.addView(scrimDimView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        applyFakeChatWallpaper(context);
        applyChatThemeColors();
        applyComposerBottomInset();

        if (thread != null && !TextUtils.isEmpty(thread.draftText)) {
            suppressWatchers = true;
            try {
                Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
                editText.setText(Emoji.replaceEmoji(thread.draftText, fm, false));
                editText.setSelection(editText.length());
            } finally {
                suppressWatchers = false;
            }
        }
        updateSendOrMicButtonIcon();

        headerContainer.bind();
        reloadMessagesAsync(true);
        return fragmentView;
    }

    private long resolveWallpaperDialogId() {
        if (thread != null) {
            long d = thread.resolveRealDialogId();
            if (d != 0L) return d;
        }
        if (realDialogId != 0L) return realDialogId;
        return realUserId > 0L ? realUserId : 0L;
    }

    private ColgramVideoWallpaperView ensureFakeVideoWallpaperView() {
        if (fakeVideoWallpaperView != null || contentView == null) {
            return fakeVideoWallpaperView;
        }
        Context ctx = contentView.getContext() != null ? contentView.getContext() : getParentActivity();
        if (ctx == null) {
            return null;
        }
        fakeVideoWallpaperView = new ColgramVideoWallpaperView(ctx);
        fakeVideoWallpaperView.setHostPaused(!fakeWallpaperHostActive);
        fakeVideoWallpaperView.setVisibility(View.GONE);
        contentView.addView(fakeVideoWallpaperView, 0,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        ensureFakeVideoWallpaperZOrder();
        return fakeVideoWallpaperView;
    }

    private void ensureFakeVideoWallpaperZOrder() {
        if (contentView == null || fakeVideoWallpaperView == null || contentView.backgroundView == null) {
            return;
        }
        int bgIdx = contentView.indexOfChild(contentView.backgroundView);
        if (bgIdx < 0) {
            return;
        }
        int vidIdx = contentView.indexOfChild(fakeVideoWallpaperView);
        int listIdx = listView != null ? contentView.indexOfChild(listView) : -1;
        if (vidIdx == bgIdx + 1 || (vidIdx > bgIdx && (listIdx < 0 || vidIdx < listIdx))) {
            return;
        }
        if (vidIdx >= 0) {
            contentView.removeView(fakeVideoWallpaperView);
        }
        int targetBgIdx = contentView.indexOfChild(contentView.backgroundView);
        int targetIdx = targetBgIdx >= 0 ? Math.min(targetBgIdx + 1, contentView.getChildCount()) : 0;
        contentView.addView(fakeVideoWallpaperView, targetIdx,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    private void applyResolvedFakeVideoWallpaper(String videoPath,
                                                 android.graphics.drawable.BitmapDrawable posterDrawable,
                                                 String posterPath) {
        if (contentView == null || destroyed) return;
        contentView.setColgramCustomWallpaperActive(true);
        if (posterDrawable != null) {
            fakeLoadedWallpaperDrawable = posterDrawable;
            fakeLoadedWallpaperImagePath = posterPath;
            contentView.setBackgroundImage(posterDrawable, false);
        } else {
            fakeLoadedWallpaperImagePath = null;
            fakeLoadedWallpaperDrawable = null;
            if (contentView.getBackgroundImage() == null) {
                contentView.setBackgroundImage(Theme.getCachedWallpaper(), false);
            }
        }
        contentView.setSkipBackgroundDrawing(false);
        ColgramVideoWallpaperView vw = !TextUtils.isEmpty(videoPath)
                ? ensureFakeVideoWallpaperView()
                : fakeVideoWallpaperView;
        if (vw != null) {
            ensureFakeVideoWallpaperZOrder();
            vw.setHostPaused(!fakeWallpaperHostActive);
            vw.setVideoPath(videoPath);
        }
        contentView.invalidateBackground();
    }

    private void applyResolvedFakeImageWallpaper(android.graphics.drawable.BitmapDrawable imgDrawable, String imgPath) {
        if (contentView == null || imgDrawable == null || destroyed) return;
        if (fakeVideoWallpaperView != null) {
            fakeVideoWallpaperView.setVideoPath("");
        }
        fakeLoadedWallpaperDrawable = imgDrawable;
        fakeLoadedWallpaperImagePath = imgPath;
        contentView.setColgramCustomWallpaperActive(true);
        contentView.setSkipBackgroundDrawing(false);
        contentView.setBackgroundImage(imgDrawable, false);
        contentView.invalidateBackground();
    }

    private Drawable buildChatThemeWallpaperDrawable(EmojiThemes chatTheme, boolean isDark, int loadGen) {
        if (chatTheme == null || chatTheme.showAsDefaultStub) {
            return null;
        }
        try {
            final int themeIdx = isDark ? 1 : 0;
            SparseIntArray colors = chatTheme.createColors(currentAccount, themeIdx);
            if (colors == null) {
                return null;
            }
            Theme.colgramEnforceSmartContrast(colors, isDark);
            int bgColor = colors.get(Theme.key_chat_wallpaper, Theme.getColor(Theme.key_chat_wallpaper));
            int g1 = colors.get(Theme.key_chat_wallpaper_gradient_to1, bgColor);
            int g2 = colors.get(Theme.key_chat_wallpaper_gradient_to2, g1);
            int g3 = colors.get(Theme.key_chat_wallpaper_gradient_to3, g2);
            TLRPC.WallPaper themeWp = chatTheme.getWallpaper(themeIdx);
            final int intensity = (themeWp != null && themeWp.settings != null) ? themeWp.settings.intensity : 0;

            final MotionBackgroundDrawable motionDrawable = new MotionBackgroundDrawable();
            motionDrawable.setPatternBitmap(intensity);
            motionDrawable.setGiftDrawable(chatTheme.getEmojiAnimatedSticker());
            motionDrawable.setColors(bgColor, g1, g2, g3, 0, true);
            motionDrawable.setPhase(0);
            final int patternColor = motionDrawable.getPatternColor();
            final long expectedThemeId = chatTheme.getThemeId(themeIdx);

            chatTheme.loadWallpaperGiftPattern(themeIdx, pair -> {
                if (destroyed || fakeWallpaperLoadGen != loadGen || pair == null) return;
                if (pair.first != null && pair.first == expectedThemeId && pair.second != null) {
                    motionDrawable.setGiftPatternBitmap(pair.second);
                    if (contentView != null) contentView.invalidateBackground();
                }
            });
            chatTheme.loadWallpaper(themeIdx, pair -> {
                if (destroyed || fakeWallpaperLoadGen != loadGen || pair == null || pair.second == null) return;
                if (pair.first != null && pair.first == expectedThemeId && pair.second.bitmap != null) {
                    motionDrawable.setPatternGiftPositions(pair.second.giftPatternPositions);
                    motionDrawable.setPatternBitmap(intensity, pair.second.bitmap);
                    motionDrawable.setPatternColorFilter(patternColor);
                    if (contentView != null) contentView.invalidateBackground();
                }
            });
            return motionDrawable;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void applyNativeOrThemeFakeWallpaper(TLRPC.WallPaper serverWp, EmojiThemes chatTheme, int loadGen) {
        if (contentView == null || destroyed) return;
        if (fakeVideoWallpaperView != null) {
            fakeVideoWallpaperView.setVideoPath("");
        }
        fakeLoadedWallpaperImagePath = null;
        fakeLoadedWallpaperDrawable = null;

        Drawable resolved = null;
        boolean motion = false;
        boolean hasServerWp = serverWp != null;
        final boolean isDark = Theme.isCurrentThemeDark();
        try {
            if (serverWp != null && !TextUtils.isEmpty(ChatThemeController.getWallpaperEmoticon(serverWp))) {
                resolved = PreviewView.getBackgroundDrawable(fakeServerWallpaperDrawable, currentAccount, serverWp, isDark);
                motion = (serverWp.settings != null && serverWp.settings.motion) || (resolved instanceof MotionBackgroundDrawable);
            } else if (serverWp != null) {
                resolved = ChatBackgroundDrawable.getOrCreate(fakeServerWallpaperDrawable, serverWp, isDark);
                motion = (serverWp.settings != null && serverWp.settings.motion) || (resolved instanceof MotionBackgroundDrawable);
            } else if (chatTheme != null) {
                resolved = buildChatThemeWallpaperDrawable(chatTheme, isDark, loadGen);
                motion = resolved instanceof MotionBackgroundDrawable;
            }
        } catch (Throwable ignored) {
            resolved = null;
        }

        if (resolved != null) {
            fakeServerWallpaperDrawable = resolved;
            fakeServerWallpaperMotion = motion;
            contentView.setColgramCustomWallpaperActive(hasServerWp);
            contentView.setSkipBackgroundDrawing(false);
            contentView.setBackgroundImage(resolved, motion);
            contentView.invalidateBackground();
            return;
        }
        fakeServerWallpaperDrawable = null;
        fakeServerWallpaperMotion = false;
        contentView.setColgramCustomWallpaperActive(false);
        contentView.setSkipBackgroundDrawing(false);
        contentView.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());
        contentView.invalidateBackground();
    }

    private void applyFakeChatWallpaper(Context ctx) {
        if (contentView == null || destroyed) return;
        final Context c = ctx != null ? ctx : ApplicationLoader.applicationContext;
        final long linkedDialogId = resolveWallpaperDialogId();
        final int loadGen = ++fakeWallpaperLoadGen;

        TLRPC.WallPaper serverWp = null;
        EmojiThemes chatTheme = null;
        if (linkedDialogId != 0L) {
            try {
                ChatThemeController ctc = ChatThemeController.getInstance(currentAccount);
                if (ctc != null) {
                    chatTheme = ctc.getDialogTheme(linkedDialogId);
                    serverWp = ctc.getDialogWallpaper(linkedDialogId);
                }
            } catch (Throwable ignored) {}
        }
        final TLRPC.WallPaper finalServerWp = serverWp;
        final EmojiThemes finalChatTheme = chatTheme;
        final boolean hasExplicitPerChatTheme = linkedDialogId != 0L && (chatTheme != null || serverWp != null);

        String videoPath = "";
        String customImgPath = "";
        try {
            if (c != null) {
                String exactVidPath = linkedDialogId != 0L ? ColgramConfig.getExactChatVideoWallpaper(linkedDialogId) : "";
                String exactImgPath = linkedDialogId != 0L ? ColgramConfig.getExactChatImageWallpaper(linkedDialogId) : "";
                boolean deferToServerTheme = hasExplicitPerChatTheme
                        && TextUtils.isEmpty(exactVidPath)
                        && TextUtils.isEmpty(exactImgPath);
                if (!deferToServerTheme) {
                    videoPath = ColgramConfig.getChatVideoWallpaper(linkedDialogId);
                    customImgPath = ColgramConfig.getChatImageWallpaper(linkedDialogId);
                }
            }
        } catch (Throwable ignored) {}

        if (!TextUtils.isEmpty(videoPath)) {
            try {
                String cachedPoster = ColgramVideoWallpaperView.getCachedVideoPosterPath(videoPath);
                android.graphics.drawable.BitmapDrawable cachedDrawable = !TextUtils.isEmpty(cachedPoster)
                        ? ColgramVideoWallpaperView.getCachedImageDrawable(c, cachedPoster)
                        : null;
                if (ColgramVideoWallpaperView.hasCachedFile(videoPath) && cachedDrawable != null) {
                    applyResolvedFakeVideoWallpaper(videoPath, cachedDrawable, cachedPoster);
                    return;
                }
                contentView.setColgramCustomWallpaperActive(true);
                contentView.setSkipBackgroundDrawing(false);
                if (fakeLoadedWallpaperDrawable != null) {
                    contentView.setBackgroundImage(fakeLoadedWallpaperDrawable, false);
                } else if (contentView.getBackgroundImage() == null) {
                    contentView.setBackgroundImage(Theme.getCachedWallpaper(), false);
                }
                ColgramVideoWallpaperView lazyView = ensureFakeVideoWallpaperView();
                if (lazyView != null) {
                    ensureFakeVideoWallpaperZOrder();
                    lazyView.setHostPaused(!fakeWallpaperHostActive);
                    lazyView.setVideoPath(videoPath);
                }
                final String finalImgFallback = customImgPath;
                ColgramVideoWallpaperView.resolveWallpaperAsync(c, videoPath, finalImgFallback,
                        (hasVid, resolvedVid, drawable, resolvedImgPath) -> {
                            if (destroyed || loadGen != fakeWallpaperLoadGen || contentView == null) return;
                            if (hasVid && !TextUtils.isEmpty(resolvedVid)) {
                                applyResolvedFakeVideoWallpaper(resolvedVid, drawable, resolvedImgPath);
                            } else if (drawable != null && !TextUtils.isEmpty(resolvedImgPath)) {
                                applyResolvedFakeImageWallpaper(drawable, resolvedImgPath);
                            } else {
                                applyNativeOrThemeFakeWallpaper(finalServerWp, finalChatTheme, loadGen);
                            }
                        });
                return;
            } catch (Throwable ignored) {}
        }

        if (!TextUtils.isEmpty(customImgPath)) {
            try {
                android.graphics.drawable.BitmapDrawable cachedImg =
                        ColgramVideoWallpaperView.getCachedImageDrawable(c, customImgPath);
                if (cachedImg == null
                        && customImgPath.equals(fakeLoadedWallpaperImagePath)
                        && fakeLoadedWallpaperDrawable != null) {
                    cachedImg = fakeLoadedWallpaperDrawable;
                }
                if (cachedImg != null) {
                    applyResolvedFakeImageWallpaper(cachedImg, customImgPath);
                    return;
                }
                contentView.setColgramCustomWallpaperActive(true);
                ColgramVideoWallpaperView.resolveWallpaperAsync(c, "", customImgPath,
                        (hasVid, resolvedVid, drawable, resolvedImgPath) -> {
                            if (destroyed || loadGen != fakeWallpaperLoadGen || contentView == null) return;
                            if (drawable != null && !TextUtils.isEmpty(resolvedImgPath)) {
                                applyResolvedFakeImageWallpaper(drawable, resolvedImgPath);
                            } else {
                                applyNativeOrThemeFakeWallpaper(finalServerWp, finalChatTheme, loadGen);
                            }
                        });
                return;
            } catch (Throwable ignored) {}
        }

        applyNativeOrThemeFakeWallpaper(finalServerWp, finalChatTheme, loadGen);
    }

    @NonNull
    private WindowInsetsCompat onApplyFakeChatWindowInsets(@NonNull View v, @NonNull WindowInsetsCompat insets) {
        final Insets sysInsets = AndroidUtilities.getDefaultWindowInsets(insets, false);
        final int newLeft = Math.max(0, sysInsets.left);
        final int newRight = Math.max(0, sysInsets.right);
        final int navBottom = Math.max(0, insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom);
        final boolean imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime());
        final int imeBottom = imeVisible ? Math.max(0, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom) : 0;

        hasWindowInsets = true;
        insetSystemLeft = newLeft;
        insetSystemRight = newRight;
        navBarBottomInset = navBottom;
        imeBottomInset = imeBottom;
        if (!imeVisible) {
            keyboardHeight = 0;
        } else if (imeBottom > AndroidUtilities.dp(20)) {
            keyboardHeight = imeBottom;
            if (!emojiSearchOpen
                    && emojiDrawerContainer != null
                    && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
                closeEmojiDrawer();
            }
        }

        windowInsetsStateHolder.setInsets(insets);

        if (lastImeVisible != imeVisible) {
            lastImeVisible = imeVisible;
            if (contentView != null) {
                contentView.notifyHeightChanged();
            }
        }
        applyComposerBottomInset();
        return WindowInsetsCompat.CONSUMED;
    }

    private void syncRootWindowInsetsOnResume() {
        if (contentView == null) return;
        WindowInsetsCompat root = ViewCompat.getRootWindowInsets(contentView);
        if (root != null) {
            boolean imeVisible = root.isVisible(WindowInsetsCompat.Type.ime());
            int imeBottom = imeVisible ? Math.max(0, root.getInsets(WindowInsetsCompat.Type.ime()).bottom) : 0;
            int navBottom = Math.max(0, root.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom);
            hasWindowInsets = true;
            navBarBottomInset = navBottom;
            imeBottomInset = imeBottom;
            if (!imeVisible) {
                keyboardHeight = 0;
                lastImeVisible = false;
                windowInsetsStateHolder.setInsets(null);
            }
            windowInsetsStateHolder.setInsets(root);
        } else {
            keyboardHeight = 0;
            imeBottomInset = 0;
            lastImeVisible = false;
            windowInsetsStateHolder.setInsets(null);
        }
        applyComposerBottomInset();
        ViewCompat.requestApplyInsets(contentView);
    }

    private void syncListEdgeToEdgePaddings() {
        if (listView == null) return;
        int topPad = topOverlayColumn != null && topOverlayColumn.getMeasuredHeight() > 0
                ? topOverlayColumn.getMeasuredHeight() + AndroidUtilities.dp(6)
                : (AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight() + AndroidUtilities.dp(10));
        boolean emojiOpen = emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE;
        int composerH = composerRoot != null && composerRoot.getMeasuredHeight() > 0
                ? composerRoot.getMeasuredHeight()
                : AndroidUtilities.dp(64);
        int botPad = composerH + (emojiOpen ? 0 : currentComposerBottomOffset) + AndroidUtilities.dp(6);
        if (listView.getPaddingLeft() != insetSystemLeft
                || listView.getPaddingTop() != topPad
                || listView.getPaddingRight() != insetSystemRight
                || listView.getPaddingBottom() != botPad) {
            listView.setPadding(insetSystemLeft, topPad, insetSystemRight, botPad);
        }
    }

    private void applyComposerBottomInset() {
        if (composerRoot == null) return;
        boolean emojiOpen = emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE;
        boolean emojiDrawerCoversBottom = emojiOpen && !emojiSearchOpen;
        int effectiveNav = hasWindowInsets
                ? Math.max(0, navBarBottomInset)
                : Math.max(0, navBarBottomInset);
        int effectiveIme;
        if (hasWindowInsets) {
            float animatedIme = windowInsetsStateHolder.getAnimatedImeBottomInset();
            effectiveIme = Math.max(0, Math.round(animatedIme));
            if (!lastImeVisible && effectiveIme <= effectiveNav && imeBottomInset == 0) {
                effectiveIme = 0;
            }
        } else {
            effectiveIme = keyboardHeight;
        }
        int bottomOffset = ColgramFakeChatStore.computeComposerBottomOffsetPx(
                effectiveIme,
                effectiveNav,
                emojiDrawerCoversBottom,
                keyboardHeight,
                hasWindowInsets,
                AndroidUtilities.dp(20));
        currentComposerBottomOffset = bottomOffset;

        // Zero bottom padding on composerRoot itself — NEVER double-apply navBar inset!
        if (composerRoot.getPaddingLeft() != insetSystemLeft
                || composerRoot.getPaddingTop() != 0
                || composerRoot.getPaddingRight() != insetSystemRight
                || composerRoot.getPaddingBottom() != 0) {
            composerRoot.setPadding(insetSystemLeft, 0, insetSystemRight, 0);
        }
        if (emojiDrawerContainer != null) {
            // Never apply bottom padding to emojiDrawerContainer directly (it clips EmojiView's bottomTabContainer!).
            // Instead pass effectiveNav into EmojiView.setBottomInset(...) and add it to the container height.
            if (emojiDrawerContainer.getPaddingBottom() != 0) {
                emojiDrawerContainer.setPadding(0, 0, 0, 0);
            }
            if (emojiOpen) {
                int panelNavInset = (emojiSearchOpen && effectiveIme > effectiveNav) ? 0 : effectiveNav;
                int baseH = emojiSearchOpen
                        ? AndroidUtilities.dp(236)
                        : (keyboardHeight > AndroidUtilities.dp(200)
                                ? Math.min(keyboardHeight, AndroidUtilities.dp(340))
                                : AndroidUtilities.dp(300));
                int targetDrawerH = baseH + panelNavInset;
                ViewGroup.LayoutParams dlp = emojiDrawerContainer.getLayoutParams();
                if (dlp != null && dlp.height != targetDrawerH) {
                    dlp.height = targetDrawerH;
                    emojiDrawerContainer.setLayoutParams(dlp);
                }
                if (emojiView != null) {
                    emojiView.setBottomInset(panelNavInset);
                }
            }
        }
        float targetTranslationY = emojiDrawerCoversBottom ? 0f : -bottomOffset;
        if (composerRoot.getTranslationY() != targetTranslationY) {
            composerRoot.setTranslationY(targetTranslationY);
        }
        if (bottomFadeView != null && bottomFadeView.getTranslationY() != targetTranslationY) {
            bottomFadeView.setTranslationY(targetTranslationY);
        }
        syncListEdgeToEdgePaddings();
        invalidateFakeGlassBlur();
    }

    private void invalidateVisibleChatCells() {
        if (listView == null) return;
        for (int i = 0, n = listView.getChildCount(); i < n; i++) {
            View child = listView.getChildAt(i);
            if (child instanceof ChatMessageCell || child instanceof ChatActionCell) {
                child.invalidate();
            }
        }
    }

    private void buildPinnedBanner(Context context, LinearLayout parent) {
        pinnedBanner = new FrameLayout(context);
        pinnedBanner.setVisibility(View.GONE);
        if (glassFactory != null) {
            pinnedGlassBg = glassFactory.create(pinnedBanner)
                    .setColorProvider(BlurredBackgroundProviderImpl.topPanelChatActivity(resourceProvider))
                    .setRadius(AndroidUtilities.dp(20))
                    .setPadding(AndroidUtilities.dp(4));
            pinnedBanner.setBackground(pinnedGlassBg);
        } else {
            pinnedBanner.setBackground(Theme.getSelectorDrawable(false));
        }
        pinnedBanner.setForeground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 20, 20));
        pinnedBanner.setOnClickListener(v -> {
            if (thread != null && thread.pinnedMsgId > 0L) {
                scrollToRowId(thread.pinnedMsgId);
            }
        });

        pinnedAccentLine = new View(context);
        pinnedBanner.addView(pinnedAccentLine, LayoutHelper.createFrame(3, 30, Gravity.LEFT | Gravity.CENTER_VERTICAL, 14, 0, 0, 0));

        pinnedThumbView = new BackupImageView(context);
        pinnedThumbView.setRoundRadius(AndroidUtilities.dp(4));
        pinnedThumbView.setVisibility(View.GONE);
        pinnedBanner.addView(pinnedThumbView, LayoutHelper.createFrame(34, 34, Gravity.LEFT | Gravity.CENTER_VERTICAL, 24, 0, 0, 0));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setTag("pinned_text_col");

        pinnedTitleView = new TextView(context);
        pinnedTitleView.setText(LocaleController.getString(R.string.PinnedMessage));
        pinnedTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        pinnedTitleView.setTypeface(AndroidUtilities.bold());
        pinnedTitleView.setSingleLine(true);
        pinnedTitleView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(pinnedTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        pinnedPreviewView = new TextView(context);
        pinnedPreviewView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        pinnedPreviewView.setSingleLine(true);
        pinnedPreviewView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(pinnedPreviewView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        pinnedBanner.addView(textCol, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                Gravity.LEFT | Gravity.CENTER_VERTICAL, 26, 0, 46, 0));

        pinnedCloseBtn = new ImageView(context);
        pinnedCloseBtn.setScaleType(ImageView.ScaleType.CENTER);
        pinnedCloseBtn.setImageResource(R.drawable.ic_ab_close);
        pinnedCloseBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        pinnedCloseBtn.setOnClickListener(v -> unpinCurrentPinnedMessage());
        pinnedBanner.addView(pinnedCloseBtn, LayoutHelper.createFrame(38, 38, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        pinnedShadowLine = new View(context);
        pinnedShadowLine.setVisibility(View.GONE);
        pinnedBanner.addView(pinnedShadowLine, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM));

        parent.addView(pinnedBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 54, 6, 2, 6, 0));
    }

    private void updatePinnedBanner() {
        if (pinnedBanner == null) return;
        if (thread == null || thread.pinnedMsgId <= 0L) {
            pinnedBanner.setVisibility(View.GONE);
            return;
        }
        ColgramFakeChatStore.FakeMessage pinned = findStoredMessageById(thread.pinnedMsgId);
        if (pinned == null) {
            pinnedBanner.setVisibility(View.GONE);
            return;
        }
        pinnedBanner.setVisibility(View.VISIBLE);
        pinnedTitleView.setText(LocaleController.getString(R.string.PinnedMessage));
        String pinnedPreview = ColgramFakeChatStore.formatMessagePreview(pinned);
        pinnedPreviewView.setText(Emoji.replaceEmoji(
                pinnedPreview,
                pinnedPreviewView.getPaint() != null ? pinnedPreviewView.getPaint().getFontMetricsInt() : null,
                false));

        String thumbPath = !TextUtils.isEmpty(pinned.thumbPath) ? pinned.thumbPath : pinned.mediaPath;
        boolean hasThumb = (ColgramFakeChatStore.MEDIA_PHOTO.equals(pinned.mediaType)
                || ColgramFakeChatStore.MEDIA_VIDEO.equals(pinned.mediaType))
                && !TextUtils.isEmpty(thumbPath) && new File(thumbPath).isFile();
        View textCol = pinnedBanner.findViewWithTag("pinned_text_col");
        if (hasThumb) {
            pinnedThumbView.setVisibility(View.VISIBLE);
            pinnedThumbView.setImage(ImageLocation.getForPath(thumbPath), "34_34", (android.graphics.drawable.Drawable) null, pinned);
            if (textCol != null && textCol.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                ((FrameLayout.LayoutParams) textCol.getLayoutParams()).leftMargin = AndroidUtilities.dp(64);
                textCol.requestLayout();
            }
        } else {
            pinnedThumbView.setVisibility(View.GONE);
            if (textCol != null && textCol.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                ((FrameLayout.LayoutParams) textCol.getLayoutParams()).leftMargin = AndroidUtilities.dp(24);
                textCol.requestLayout();
            }
        }
    }

    private void pinMessageInHeader(final ColgramFakeChatStore.FakeMessage msg, boolean insertServiceLine) {
        if (thread == null || msg == null) return;
        thread.pinnedMsgId = msg.id;
        final long tid = thread.id;
        final long mid = msg.id;
        final Activity act = getParentActivity();
        if (act != null) {
            final Context appCtx = act.getApplicationContext();
            safeRunIo(() -> ColgramFakeChatStore.setThreadPinnedMessage(appCtx, tid, mid));
        }
        updatePinnedBanner();
        if (insertServiceLine) {
            insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_PIN,
                    ColgramFakeChatStore.SERVICE_PIN, msg.isOut, "", 0, msg.id);
        }
    }

    private void unpinCurrentPinnedMessage() {
        if (thread == null || thread.pinnedMsgId <= 0L) return;
        thread.pinnedMsgId = 0L;
        final long tid = thread.id;
        final Activity act = getParentActivity();
        if (act != null) {
            final Context appCtx = act.getApplicationContext();
            safeRunIo(() -> ColgramFakeChatStore.setThreadPinnedMessage(appCtx, tid, 0L));
        }
        updatePinnedBanner();
    }

    private void buildSearchNavBar(Context context, LinearLayout parent) {
        searchNavBar = new LinearLayout(context);
        searchNavBar.setOrientation(LinearLayout.HORIZONTAL);
        searchNavBar.setGravity(Gravity.CENTER_VERTICAL);
        searchNavBar.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(6), AndroidUtilities.dp(10), AndroidUtilities.dp(6));
        searchNavBar.setVisibility(View.GONE);
        if (glassFactory != null) {
            searchGlassBg = glassFactory.create(searchNavBar)
                    .setColorProvider(BlurredBackgroundProviderImpl.bottomPanelChatActivity(resourceProvider))
                    .setRadius(AndroidUtilities.dp(20))
                    .setPadding(AndroidUtilities.dp(4));
            searchNavBar.setBackground(searchGlassBg);
        }

        searchCounterView = new TextView(context);
        searchCounterView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        searchNavBar.addView(searchCounterView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        searchPrevBtn = new ImageView(context);
        searchPrevBtn.setScaleType(ImageView.ScaleType.CENTER);
        searchPrevBtn.setImageResource(R.drawable.ic_ab_back);
        searchPrevBtn.setRotation(90f);
        searchPrevBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        searchPrevBtn.setOnClickListener(v -> stepSearchMatch(1));
        searchNavBar.addView(searchPrevBtn, LayoutHelper.createLinear(40, 40));

        searchNextBtn = new ImageView(context);
        searchNextBtn.setScaleType(ImageView.ScaleType.CENTER);
        searchNextBtn.setImageResource(R.drawable.ic_ab_back);
        searchNextBtn.setRotation(-90f);
        searchNextBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        searchNextBtn.setOnClickListener(v -> stepSearchMatch(-1));
        searchNavBar.addView(searchNextBtn, LayoutHelper.createLinear(40, 40));

        parent.addView(searchNavBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 52, 6, 0, 6, 4));
    }

    private void openInChatSearch() {
        if (actionBar == null || searchMenuItem == null) return;
        searchMenuItem.setVisibility(View.VISIBLE);
        actionBar.openSearchField("", true);
    }

    private void runInChatSearch(String rawQuery) {
        searchMatchRowIds.clear();
        searchMatchIndex = -1;
        String q = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            if (searchCounterView != null) searchCounterView.setText("");
            return;
        }
        for (int i = storedMessages.size() - 1; i >= 0; i--) {
            ColgramFakeChatStore.FakeMessage m = storedMessages.get(i);
            String txt = m.text == null ? "" : m.text.toLowerCase(Locale.ROOT);
            String fwd = m.fwdFromName == null ? "" : m.fwdFromName.toLowerCase(Locale.ROOT);
            if (txt.contains(q) || fwd.contains(q)) {
                searchMatchRowIds.add(m.id);
            }
        }
        if (searchMatchRowIds.isEmpty()) {
            if (searchCounterView != null) searchCounterView.setText("Совпадений нет");
            return;
        }
        searchMatchIndex = 0;
        updateSearchCounterAndScroll();
    }

    private void stepSearchMatch(int delta) {
        if (searchMatchRowIds.isEmpty()) return;
        searchMatchIndex = (searchMatchIndex + delta + searchMatchRowIds.size()) % searchMatchRowIds.size();
        updateSearchCounterAndScroll();
    }

    private void updateSearchCounterAndScroll() {
        if (searchMatchIndex < 0 || searchMatchIndex >= searchMatchRowIds.size()) return;
        if (searchCounterView != null) {
            searchCounterView.setText((searchMatchIndex + 1) + " из " + searchMatchRowIds.size());
        }
        scrollToRowId(searchMatchRowIds.get(searchMatchIndex));
    }

    private void invalidateFakeGlassBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || fakeNoiseSuppressor == null
                || glassRenderNode == null
                || fakeBlurCapture == null
                || contentView == null) {
            return;
        }
        final int w = contentView.getMeasuredWidth();
        final int h = contentView.getMeasuredHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        int topH = topOverlayColumn != null && topOverlayColumn.getMeasuredHeight() > 0
                ? topOverlayColumn.getMeasuredHeight()
                : (AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight());
        int botH = composerRoot != null && composerRoot.getMeasuredHeight() > 0
                ? composerRoot.getMeasuredHeight()
                : AndroidUtilities.dp(72);
        int bottomShift = (emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE)
                ? 0 : currentComposerBottomOffset;
        fakeBlurTopRect.set(0, 0, w, Math.min(h, topH + AndroidUtilities.dp(16)));
        fakeBlurBottomRect.set(0, Math.max(0, h - botH - bottomShift - AndroidUtilities.dp(16)), w, h);
        try {
            fakeNoiseSuppressor.setupRenderNodes(fakeBlurPositions, 2);
            fakeNoiseSuppressor.invalidateResultRenderNodes(fakeBlurCapture, w, h);
            if (!glassRenderNode.inRecording()) {
                final Canvas c = glassRenderNode.beginRecording(w, h);
                Drawable wp = contentView.getBackgroundImage();
                if (wp != null) {
                    wp.copyBounds(savedGlassWallpaperBounds);
                    int bw = savedGlassWallpaperBounds.width();
                    int bh = savedGlassWallpaperBounds.height();
                    if (bw > 0 && bh > 0) {
                        c.save();
                        c.scale((float) w / (float) bw, (float) h / (float) bh);
                        c.translate(-savedGlassWallpaperBounds.left, -savedGlassWallpaperBounds.top);
                        wp.draw(c);
                        c.restore();
                    } else {
                        Drawable.ConstantState cs = wp.getConstantState();
                        Drawable copy = cs != null ? cs.newDrawable().mutate() : null;
                        if (copy != null) {
                            copy.setBounds(0, 0, w, h);
                            copy.draw(c);
                        } else {
                            c.drawColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                        }
                    }
                } else {
                    c.drawColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
                }
                if (SharedConfig.chatBlurEnabled()) {
                    fakeNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);
                }
                glassRenderNode.endRecording();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Native Telegram-style chat RecyclerListView:
     * 1) Draws parent-owned scroll-linked gradient bubble backgrounds (`drawBackgroundInParent()`).
     * 2) Implements 1:1 Telegram ChatActivity left-swipe-to-reply (`[-72dp..0]`, haptic at 48dp,
     *    circular translucent reply icon `R.drawable.menu_reply` drawn in `dispatchDraw`,
     *    SpringAnimation snap-back via `setSlidingOffset`) wired into BOTH `onInterceptTouchEvent`
     *    and `onTouchEvent` so normal message bubbles whose `onTouchEvent(DOWN)` returns `false`
     *    always receive MOVE/UP left-drag events.
     */
    private final class FakeChatListView extends RecyclerListView {
        private final ColgramFakeChatStore.SwipeReplyTracker swipeTracker;
        private final Drawable swipeReplyIcon;
        private final Paint swipeCircleBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint swipeRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF swipeArcRect = new RectF();

        private ChatMessageCell swipingCell;
        private ColgramFakeChatStore.FakeMessage swipingMessage;
        private float swipeCurrentDx;
        private long lastSwipeDownEventTime = -1L;
        private boolean dispatchingSyntheticCancel;
        private SpringAnimation activeSnapAnim;

        FakeChatListView(Context context, Theme.ResourcesProvider rp) {
            super(context, rp);
            int touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            swipeTracker = new ColgramFakeChatStore.SwipeReplyTracker(
                    touchSlop,
                    AndroidUtilities.dp(48),
                    AndroidUtilities.dp(52),
                    AndroidUtilities.dp(72));
            Drawable d = ContextCompat.getDrawable(context, R.drawable.menu_reply);
            swipeReplyIcon = d != null ? d.mutate() : null;
            if (swipeReplyIcon != null) {
                swipeReplyIcon.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
            }
            swipeRingPaint.setStyle(Paint.Style.STROKE);
            swipeRingPaint.setStrokeWidth(AndroidUtilities.dp(1.8f));
            swipeRingPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        public boolean drawChild(Canvas canvas, View child, long drawingTime) {
            ChatMessageCell cell = child instanceof ChatMessageCell ? (ChatMessageCell) child : null;
            if (cell != null) {
                MessageBackgroundDrawable bgDrawable = cell.getBackgroundDrawable();
                if (bgDrawable != null && (bgDrawable.isAnimationInProgress() || cell.isDrawingSelectionBackground())) {
                    if (cell.isHighlighted() || cell.isHighlightedAnimated()) {
                        Paint bgPaint = Theme.getThemePaint(Theme.key_paint_chatMessageBackgroundSelected, fakeChatThemeProvider);
                        if (fakeChatThemeProvider.isDark() || bgPaint == null) {
                            bgPaint = Theme.chat_replyLinePaint;
                            bgPaint.setColor(Theme.getColor(Theme.key_chat_selectedBackground, fakeChatThemeProvider));
                        }
                        canvas.save();
                        canvas.translate(0, cell.getTranslationY());
                        int wasAlpha = bgPaint.getAlpha();
                        bgPaint.setAlpha((int) (wasAlpha * cell.getHighlightAlpha() * cell.getAlpha()));
                        canvas.drawRect(0, cell.getTop(), getMeasuredWidth(), cell.getBottom(), bgPaint);
                        bgPaint.setAlpha(wasAlpha);
                        canvas.restore();
                    } else {
                        int y = (int) cell.getY();
                        int height = cell.getMeasuredHeight();
                        canvas.save();
                        canvas.clipRect(0, y, getMeasuredWidth(), y + height);
                        Paint selectedPaint = Theme.getThemePaint(Theme.key_paint_chatMessageBackgroundSelected, fakeChatThemeProvider);
                        if (!fakeChatThemeProvider.isDark() && selectedPaint != null) {
                            bgDrawable.setCustomPaint(selectedPaint);
                        } else {
                            bgDrawable.setCustomPaint(null);
                            bgDrawable.setColor(Theme.getColor(Theme.key_chat_selectedBackground, fakeChatThemeProvider));
                        }
                        bgDrawable.setBounds(0, y, getMeasuredWidth(), y + height);
                        bgDrawable.draw(canvas);
                        canvas.restore();
                    }
                }
                if (cell.drawBackgroundInParent()) {
                    canvas.save();
                    canvas.translate(cell.getX(), cell.getY() + cell.getPaddingTop());
                    if (cell.getScaleX() != 1f) {
                        canvas.scale(cell.getScaleX(), cell.getScaleY(), cell.getPivotX(), (cell.getHeight() >> 1));
                    }
                    cell.drawBackgroundInternal(canvas, true);
                    canvas.restore();
                }
            }
            boolean result = super.drawChild(canvas, child, drawingTime);
            if (cell != null) {
                boolean hasTy = cell.getTranslationY() != 0f;
                if (hasTy) {
                    canvas.save();
                    canvas.translate(0, cell.getTranslationY());
                }
                cell.drawCheckBox(canvas);
                if (hasTy) {
                    canvas.restore();
                }
            }
            return result;
        }

        void resetSwipeIfIdle() {
            if (!swipeTracker.isActive()) {
                cancelSnapAnimation();
                allowListVerticalScroll = true;
                swipeTracker.reset();
                if (swipingCell != null) {
                    swipingCell.setSlidingOffset(0f);
                    swipingCell.setTranslationX(0f);
                    swipingCell = null;
                }
                swipingMessage = null;
                swipeCurrentDx = 0f;
            }
        }

        void resetAllSwipesImmediately() {
            cancelSnapAnimation();
            allowListVerticalScroll = true;
            swipeTracker.reset();
            swipingMessage = null;
            swipeCurrentDx = 0f;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            if (swipingCell != null) {
                swipingCell.setSlidingOffset(0f);
                swipingCell.setTranslationX(0f);
                swipingCell = null;
            }
            for (int i = 0, n = getChildCount(); i < n; i++) {
                View ch = getChildAt(i);
                if (ch instanceof ChatMessageCell) {
                    ((ChatMessageCell) ch).setSlidingOffset(0f);
                    ch.setTranslationX(0f);
                }
            }
            invalidate();
        }

        @Override
        protected void onDetachedFromWindow() {
            resetAllSwipesImmediately();
            super.onDetachedFromWindow();
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (swipingCell != null && swipeCurrentDx < -AndroidUtilities.dp(10)) {
                float absDx = Math.abs(swipeCurrentDx);
                float triggerDist = AndroidUtilities.dp(48);
                float progress = Math.max(0f, Math.min(1f, (absDx - AndroidUtilities.dp(10)) / (triggerDist - AndroidUtilities.dp(10))));
                float radius = AndroidUtilities.dp(16) * (0.65f + 0.35f * progress);
                if (absDx >= triggerDist) {
                    radius *= 1.08f;
                }
                float cx = getMeasuredWidth() - AndroidUtilities.dp(26) + (1f - progress) * AndroidUtilities.dp(16);
                float cy = swipingCell.getTop() + swipingCell.getMeasuredHeight() * 0.5f;

                boolean isDark = resourceProvider != null ? resourceProvider.isDark() : Theme.isCurrentThemeDark();
                Paint actionBgPaint = Theme.getThemePaint(Theme.key_paint_chatActionBackground, resourceProvider);
                if (actionBgPaint != null) {
                    int prevAlpha = actionBgPaint.getAlpha();
                    actionBgPaint.setAlpha((int) (Math.min(1f, progress * 1.15f) * Math.max(prevAlpha, isDark ? 175 : 140)));
                    canvas.drawCircle(cx, cy, radius, actionBgPaint);
                    actionBgPaint.setAlpha(prevAlpha);
                } else {
                    swipeCircleBgPaint.setColor(isDark ? 0x991C242F : 0x77000000);
                    swipeCircleBgPaint.setAlpha((int) (Math.min(1f, progress * 1.15f) * (isDark ? 175 : 135)));
                    canvas.drawCircle(cx, cy, radius, swipeCircleBgPaint);
                }

                if (progress < 1f) {
                    swipeRingPaint.setColor(Color.WHITE);
                    swipeRingPaint.setAlpha((int) (progress * 215));
                    swipeArcRect.set(cx - radius, cy - radius, cx + radius, cy + radius);
                    canvas.drawArc(swipeArcRect, -90f, 360f * progress, false, swipeRingPaint);
                }

                if (swipeReplyIcon != null) {
                    int iconHalf = Math.max(AndroidUtilities.dp(6), (int) (AndroidUtilities.dp(9.5f) * (0.7f + 0.3f * progress)));
                    swipeReplyIcon.setAlpha((int) (Math.min(1f, progress * 1.2f) * 255));
                    swipeReplyIcon.setBounds((int) (cx - iconHalf), (int) (cy - iconHalf), (int) (cx + iconHalf), (int) (cy + iconHalf));
                    swipeReplyIcon.draw(canvas);
                }
            }
        }

        private void cancelSnapAnimation() {
            if (activeSnapAnim != null) {
                activeSnapAnim.cancel();
                activeSnapAnim = null;
            }
        }

        private void snapBackSwipe(boolean triggerReply) {
            final ChatMessageCell cell = swipingCell;
            final ColgramFakeChatStore.FakeMessage target = swipingMessage;
            final float startDx = swipeCurrentDx;
            allowListVerticalScroll = true;
            swipeTracker.reset();
            swipingMessage = null;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }

            if (cell != null && Math.abs(startDx) > 0.5f) {
                cancelSnapAnimation();
                FloatValueHolder holder = new FloatValueHolder(startDx);
                SpringAnimation anim = new SpringAnimation(holder);
                anim.setSpring(new SpringForce(0f)
                        .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY)
                        .setStiffness(SpringForce.STIFFNESS_MEDIUM));
                anim.addUpdateListener((animation, value, velocity) -> {
                    if (!cell.isAttachedToWindow()) {
                        cell.setSlidingOffset(0f);
                        cell.setTranslationX(0f);
                        animation.cancel();
                        return;
                    }
                    cell.setSlidingOffset(value);
                    if (swipingCell == cell) {
                        swipeCurrentDx = value;
                    }
                    invalidate();
                });
                anim.addEndListener((animation, canceled, value, velocity) -> {
                    cell.setSlidingOffset(0f);
                    cell.setTranslationX(0f);
                    if (swipingCell == cell) {
                        swipingCell = null;
                        swipeCurrentDx = 0f;
                    }
                    if (activeSnapAnim == animation) {
                        activeSnapAnim = null;
                    }
                    invalidate();
                });
                activeSnapAnim = anim;
                anim.start();
            } else {
                if (cell != null) {
                    cell.setSlidingOffset(0f);
                    cell.setTranslationX(0f);
                }
                swipingCell = null;
                swipeCurrentDx = 0f;
                invalidate();
            }

            if (triggerReply && target != null) {
                beginReplyTo(target);
            }
        }

        private void beginSwipeTrackingOnDown(MotionEvent e) {
            if (e == null || dispatchingSyntheticCancel) return;
            if (e.getEventTime() == lastSwipeDownEventTime && swipeTracker.isTracking()) {
                return;
            }
            lastSwipeDownEventTime = e.getEventTime();
            allowListVerticalScroll = true;
            swipeTracker.reset();
            swipingMessage = null;
            if (!isSelectionModeActive() && voiceRecorder == null && !syntheticVoiceRecording) {
                View child = findChildViewUnder(e.getX(), e.getY());
                if (child instanceof ChatMessageCell) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell((ChatMessageCell) child);
                    if (fm != null && ColgramFakeChatStore.KIND_MESSAGE.equals(
                            ColgramFakeChatStore.normalizeMsgKind(fm.msgKind))) {
                        cancelSnapAnimation();
                        if (swipingCell != null && swipingCell != child) {
                            swipingCell.setSlidingOffset(0f);
                            swipingCell.setTranslationX(0f);
                        }
                        swipingCell = (ChatMessageCell) child;
                        swipingMessage = fm;
                        swipeCurrentDx = 0f;
                        swipeTracker.onDown(e.getPointerId(0), fm.id, e.getX(), e.getY());
                    }
                }
            }
        }

        private boolean handleSwipeMove(MotionEvent e, boolean fromIntercept) {
            if (e == null || dispatchingSyntheticCancel || !swipeTracker.isTracking() || swipingCell == null) {
                return false;
            }
            int pIdx = e.findPointerIndex(swipeTracker.getPointerId());
            if (pIdx < 0) {
                if (swipeTracker.isActive()) {
                    snapBackSwipe(false);
                    return true;
                }
                resetSwipeIfIdle();
                return false;
            }
            int res = swipeTracker.onMove(
                    swipeTracker.getPointerId(),
                    e.getX(pIdx),
                    e.getY(pIdx),
                    getScrollState() == SCROLL_STATE_IDLE);
            if (res == ColgramFakeChatStore.SwipeReplyTracker.ACTION_ACTIVATED) {
                allowListVerticalScroll = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                cancelClickRunnables(true);
                MotionEvent cancelEv = MotionEvent.obtain(
                        SystemClock.uptimeMillis(), SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_CANCEL, 0f, 0f, 0);
                dispatchingSyntheticCancel = true;
                try {
                    swipingCell.onTouchEvent(cancelEv);
                    if (!fromIntercept) {
                        super.onTouchEvent(cancelEv);
                    }
                } catch (Throwable ignored) {
                } finally {
                    dispatchingSyntheticCancel = false;
                    cancelEv.recycle();
                }
                applySwipeOffsetAndHaptic();
                return true;
            } else if (res == ColgramFakeChatStore.SwipeReplyTracker.ACTION_MOVED) {
                applySwipeOffsetAndHaptic();
                return true;
            } else if (res == ColgramFakeChatStore.SwipeReplyTracker.ACTION_CANCELLED) {
                allowListVerticalScroll = true;
                if (swipingCell != null) {
                    swipingCell.setSlidingOffset(0f);
                    swipingCell.setTranslationX(0f);
                }
                swipingCell = null;
                swipingMessage = null;
                swipeCurrentDx = 0f;
                return false;
            }
            return false;
        }

        private void applySwipeOffsetAndHaptic() {
            if (swipingCell == null) return;
            swipeCurrentDx = swipeTracker.getCurrentOffsetPx();
            swipingCell.setSlidingOffset(swipeCurrentDx);
            if (swipeTracker.consumeHapticIfCrossed()) {
                try {
                    swipingCell.performHapticFeedback(
                            HapticFeedbackConstants.KEYBOARD_TAP,
                            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                } catch (Throwable ignored) {}
            }
            invalidate();
        }

        private boolean handleSwipeEnd(MotionEvent e) {
            if (e == null || dispatchingSyntheticCancel) return false;
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_POINTER_UP) {
                int upPid = e.getPointerId(e.getActionIndex());
                if (upPid != swipeTracker.getPointerId()) {
                    return swipeTracker.isActive();
                }
            }
            boolean wasActive = swipeTracker.isActive();
            boolean cancelled = (action == MotionEvent.ACTION_CANCEL);
            int res = swipeTracker.onUpOrCancel(cancelled);
            allowListVerticalScroll = true;
            if (wasActive) {
                if (cancelled) {
                    swipeCurrentDx = 0f;
                    if (swipingCell != null) {
                        swipingCell.setSlidingOffset(0f);
                        swipingCell.setTranslationX(0f);
                    }
                    snapBackSwipe(false);
                } else {
                    snapBackSwipe(res == ColgramFakeChatStore.SwipeReplyTracker.ACTION_TRIGGER_REPLY);
                }
                return true;
            }
            swipingCell = null;
            swipingMessage = null;
            swipeCurrentDx = 0f;
            return false;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            if (e != null && !dispatchingSyntheticCancel) {
                int action = e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    beginSwipeTrackingOnDown(e);
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (handleSwipeMove(e, true)) {
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL
                        || action == MotionEvent.ACTION_POINTER_UP) {
                    if (handleSwipeEnd(e)) {
                        return true;
                    }
                }
            }
            return super.onInterceptTouchEvent(e);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (e != null && !dispatchingSyntheticCancel) {
                int action = e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    beginSwipeTrackingOnDown(e);
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (handleSwipeMove(e, false)) {
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_UP
                        || action == MotionEvent.ACTION_CANCEL
                        || action == MotionEvent.ACTION_POINTER_UP) {
                    if (handleSwipeEnd(e)) {
                        return true;
                    }
                }
            }
            return super.onTouchEvent(e);
        }
    }

    private void updateOverflowMenuItems() {
        if (muteSubItem != null && thread != null) {
            muteSubItem.setTextAndIcon(
                    thread.muted
                            ? LocaleController.getString(R.string.UnmuteNotifications)
                            : LocaleController.getString(R.string.MuteNotifications),
                    thread.muted ? R.drawable.msg_unmute : R.drawable.msg_mute);
        }
        Context ctx = getParentActivity();
        boolean showStealthOverflow = !ColgramFakeChatStore.isStealthModeEnabled(ctx)
                || ColgramFakeChatStore.isDirectorMenuItemEnabled(ctx);
        int stealthVis = showStealthOverflow ? View.VISIBLE : View.GONE;
        if (stealthOverflowGap != null) {
            stealthOverflowGap.setVisibility(stealthVis);
        }
        if (senderSwitchSubItem != null) {
            String activeLabel = resolveActiveSenderLabel();
            if (activeLabel.length() > 18) {
                activeLabel = activeLabel.substring(0, 17) + "\u2026";
            }
            senderSwitchSubItem.setTextAndIcon(
                    "Писать от: " + activeLabel,
                    sendAsOut ? R.drawable.msg_send : R.drawable.menu_reply);
            senderSwitchSubItem.setVisibility(stealthVis);
        }
        if (autoReplySubItem != null) {
            autoReplySubItem.setVisibility(stealthVis);
        }
        if (statusProfileSubItem != null) {
            statusProfileSubItem.setVisibility(stealthVis);
        }
        if (eventCallSubItem != null) {
            eventCallSubItem.setVisibility(stealthVis);
        }
        if (addMemberSubItem != null) {
            boolean isGroup = thread != null && thread.isGroup();
            addMemberSubItem.setVisibility((showStealthOverflow && isGroup) ? View.VISIBLE : View.GONE);
        }
        if (wallpaperSubItem != null) {
            wallpaperSubItem.setVisibility(stealthVis);
        }
        if (importRealChatSubItem != null) {
            importRealChatSubItem.setVisibility(stealthVis);
        }
        if (exportJsonSubItem != null) {
            exportJsonSubItem.setVisibility(stealthVis);
        }
        if (directorSubItem != null) {
            directorSubItem.setVisibility(stealthVis);
            directorSubItem.setText("Доп. инструменты");
        }
        if (guideSubItem != null) {
            guideSubItem.setVisibility(stealthVis);
        }
    }

    // -------------------------------------------------------------------------
    // Native Telegram Multi-Selection Mode & Selection ActionBar (1:1 ChatActivity)
    // -------------------------------------------------------------------------

    private void createSelectionActionMode() {
        if (actionBar == null || selectedCountTextView != null || getContext() == null) return;
        selectionActionMode = actionBar.createActionMode();

        LayoutTransition transition = new LayoutTransition();
        transition.setDuration(260);
        transition.setInterpolator(LayoutTransition.APPEARING, CubicBezierInterpolator.EASE_OUT_QUINT);
        transition.setInterpolator(LayoutTransition.CHANGE_APPEARING, CubicBezierInterpolator.EASE_OUT_QUINT);
        transition.setInterpolator(LayoutTransition.CHANGING, CubicBezierInterpolator.EASE_OUT_QUINT);
        transition.setInterpolator(LayoutTransition.CHANGE_DISAPPEARING, CubicBezierInterpolator.EASE_OUT_QUINT);
        transition.setInterpolator(LayoutTransition.DISAPPEARING, CubicBezierInterpolator.EASE_OUT_QUINT);
        transition.addTransitionListener(new LayoutTransition.TransitionListener() {
            int counter;

            @Override
            public void startTransition(LayoutTransition t, ViewGroup container, View view, int transitionType) {
                if (counter == 0 && selectionPreDrawListener == null) {
                    selectionPreDrawListener = () -> {
                        if (actionBar != null) actionBar.invalidate();
                        return true;
                    };
                    selectionActionMode.getViewTreeObserver().addOnPreDrawListener(selectionPreDrawListener);
                }
                counter++;
            }

            @Override
            public void endTransition(LayoutTransition t, ViewGroup container, View view, int transitionType) {
                counter--;
                if (counter <= 0 && selectionPreDrawListener != null) {
                    try {
                        selectionActionMode.getViewTreeObserver().removeOnPreDrawListener(selectionPreDrawListener);
                    } catch (Throwable ignored) {}
                    selectionPreDrawListener = null;
                    counter = 0;
                }
            }
        });
        selectionActionMode.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {}

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (selectionPreDrawListener != null) {
                    try {
                        v.getViewTreeObserver().removeOnPreDrawListener(selectionPreDrawListener);
                    } catch (Throwable ignored) {}
                    selectionPreDrawListener = null;
                }
            }
        });
        selectionActionMode.setLayoutTransition(transition);

        selectedCountTextView = new AnimatedTextView(selectionActionMode.getContext(), true, true, true);
        selectedCountTextView.setTextSize(AndroidUtilities.dp(18));
        selectedCountTextView.setTypeface(AndroidUtilities.bold());
        selectedCountTextView.setTextColor(Theme.getColor(Theme.key_glass_defaultText, resourceProvider));
        selectedCountTextView.setOnTouchListener((v, ev) -> true);
        selectedCountTextView.setEllipsizeByGradient(true);
        selectedCountTextView.setRightPadding(AndroidUtilities.dp(8));
        selectedCountTextView.getDrawable().setOverrideFullWidth(AndroidUtilities.dp(180));
        selectionActionMode.addView(selectedCountTextView,
                LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1.0f, 72, 0, 4, 0));
        selectionActionMode.setOnLayoutListener(() -> {
            if (actionBar != null) actionBar.invalidate();
        });

        selReplyItem = selectionActionMode.addItemWithWidth(ACTION_MODE_REPLY, R.drawable.menu_reply, AndroidUtilities.dp(44), "Ответить");
        selEditItem = selectionActionMode.addItemWithWidth(ACTION_MODE_EDIT, R.drawable.msg_edit, AndroidUtilities.dp(44), "Редактировать");
        selSwitchSideItem = selectionActionMode.addItemWithWidth(ACTION_MODE_SWITCH_SIDE, R.drawable.msg_replace, AndroidUtilities.dp(44), "Сменить сторону");
        selCopyItem = selectionActionMode.addItemWithWidth(ACTION_MODE_COPY, R.drawable.msg_copy, AndroidUtilities.dp(44), LocaleController.getString(R.string.Copy));
        selForwardItem = selectionActionMode.addItemWithWidth(ACTION_MODE_FORWARD, R.drawable.msg_forward, AndroidUtilities.dp(44), LocaleController.getString(R.string.Forward));
        selDeleteItem = selectionActionMode.addItemWithWidth(ACTION_MODE_DELETE, R.drawable.msg_delete, AndroidUtilities.dp(44), LocaleController.getString(R.string.Delete));
    }

    private boolean isSelectionModeActive() {
        return selectionState.isActive() || (actionBar != null && actionBar.isActionModeShowed());
    }

    private ColgramFakeChatStore.FakeMessage extractFakeMessageFromRowView(View view) {
        if (view instanceof ChatMessageCell) {
            return findFakeMessageForCell((ChatMessageCell) view);
        }
        if (view != null && view.getTag() instanceof ColgramFakeChatStore.FakeMessage) {
            return (ColgramFakeChatStore.FakeMessage) view.getTag();
        }
        return null;
    }

    private void enterSelectionMode(ColgramFakeChatStore.FakeMessage initialMessage, View anchorView) {
        if (initialMessage == null || initialMessage.id <= 0L) return;
        if (actionBar != null && actionBar.isSearchFieldVisible()) {
            actionBar.closeSearchField();
        }
        if (listView instanceof FakeChatListView) {
            ((FakeChatListView) listView).resetAllSwipesImmediately();
        }
        if (anchorView != null) {
            try {
                anchorView.performHapticFeedback(
                        HapticFeedbackConstants.LONG_PRESS,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            } catch (Throwable ignored) {}
        }
        selectionState.enterWith(initialMessage.id);
        if (actionBar != null && !actionBar.isActionModeShowed()) {
            createSelectionActionMode();
            actionBar.showActionMode(true, null, null,
                    headerContainer != null ? new View[]{headerContainer} : null,
                    null, null, 0);
        }
        updateSelectionActionModeUi(false);
        updateVisibleSelectionCells(true);
    }

    private void toggleMessageSelection(ColgramFakeChatStore.FakeMessage msg, boolean animated) {
        if (msg == null || msg.id <= 0L) return;
        selectionState.toggle(msg.id);
        if (!selectionState.isActive()) {
            exitSelectionMode(animated);
            return;
        }
        updateSelectionActionModeUi(true);
        updateVisibleSelectionCells(animated);
    }

    private void exitSelectionMode(boolean animated) {
        selectionState.clear();
        if (actionBar != null && actionBar.isActionModeShowed()) {
            actionBar.hideActionMode();
        }
        if (headerContainer != null) {
            headerContainer.setAlpha(1f);
            headerContainer.setVisibility(View.VISIBLE);
        }
        updateVisibleSelectionCells(animated);
    }

    private void updateSelectionActionModeUi(boolean animated) {
        if (selectedCountTextView != null) {
            selectedCountTextView.setText(String.valueOf(selectionState.count()), animated);
        }
        if (selectionActionMode != null) {
            boolean canReply = selectionState.canReplySingle(storedMessages);
            boolean canEdit = selectionState.canEditSingle(storedMessages);
            boolean canSwitch = selectionState.canSwitchSide(storedMessages);
            boolean canCopy = selectionState.canCopy(storedMessages);
            boolean hasAny = selectionState.isActive();
            if (selReplyItem != null) selReplyItem.setVisibility(canReply ? View.VISIBLE : View.GONE);
            if (selEditItem != null) selEditItem.setVisibility(canEdit ? View.VISIBLE : View.GONE);
            if (selSwitchSideItem != null) selSwitchSideItem.setVisibility(canSwitch ? View.VISIBLE : View.GONE);
            if (selCopyItem != null) selCopyItem.setVisibility(canCopy ? View.VISIBLE : View.GONE);
            if (selForwardItem != null) selForwardItem.setVisibility(hasAny ? View.VISIBLE : View.GONE);
            if (selDeleteItem != null) selDeleteItem.setVisibility(hasAny ? View.VISIBLE : View.GONE);
        }
        if (actionBar != null) {
            actionBar.checkMenuItemsWidth();
            actionBar.invalidate();
        }
    }

    private void updateVisibleSelectionCells(boolean animated) {
        if (listView == null) return;
        boolean inSelection = isSelectionModeActive();
        for (int i = 0, n = listView.getChildCount(); i < n; i++) {
            View child = listView.getChildAt(i);
            if (child instanceof ChatMessageCell) {
                ChatMessageCell cell = (ChatMessageCell) child;
                ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(cell);
                boolean isSel = inSelection && fm != null && selectionState.isSelected(fm.id);
                if (inSelection) {
                    cell.setCheckBoxVisible(true, animated);
                    cell.setDrawSelectionBackground(isSel);
                    cell.setChecked(isSel, isSel, animated);
                } else {
                    cell.setDrawSelectionBackground(false);
                    cell.setChecked(false, false, animated);
                    cell.setCheckBoxVisible(false, animated);
                }
                cell.setCheckPressed(!inSelection, inSelection && isSel);
                cell.invalidate();
            }
        }
        listView.invalidate();
    }

    private void startDragMultiSelect(int startPosition) {
        if (listView == null || chatAdapter == null || startPosition < 0) return;
        DisplayRow startRow = chatAdapter.getRow(startPosition);
        if (startRow == null || startRow.fakeMessage == null || startRow.fakeMessage.id <= 0L) return;
        final boolean targetSelect = selectionState.isSelected(startRow.fakeMessage.id);
        final Set<Long> initialSnapshot = new HashSet<>(selectionState.snapshotIds());
        listView.startMultiselect(startPosition, false, new RecyclerListView.onMultiSelectionChanged() {
            @Override
            public void onSelectionChanged(int position, boolean selected, float x, float y) {
                DisplayRow row = chatAdapter != null ? chatAdapter.getRow(position) : null;
                if (row == null || row.fakeMessage == null || row.fakeMessage.id <= 0L) return;
                boolean wantSelected = targetSelect ? selected : !selected;
                boolean currently = selectionState.isSelected(row.fakeMessage.id);
                if (wantSelected == currently) return;
                if (wantSelected) {
                    selectionState.select(row.fakeMessage.id);
                } else {
                    selectionState.deselect(row.fakeMessage.id);
                }
                if (!selectionState.isActive()) {
                    exitSelectionMode(true);
                } else {
                    updateSelectionActionModeUi(true);
                    updateVisibleSelectionCells(true);
                }
            }

            @Override
            public boolean canSelect(int position) {
                DisplayRow row = chatAdapter != null ? chatAdapter.getRow(position) : null;
                if (row == null || row.fakeMessage == null || row.fakeMessage.id <= 0L) return false;
                return targetSelect ? !initialSnapshot.contains(row.fakeMessage.id) : initialSnapshot.contains(row.fakeMessage.id);
            }

            @Override
            public int checkPosition(int position, boolean selectionTop) {
                return position;
            }

            @Override
            public boolean limitReached() {
                return selectionState.count() >= 100;
            }

            @Override
            public void getPaddings(int[] paddings) {
                paddings[0] = listView != null ? listView.getPaddingTop() : 0;
                paddings[1] = listView != null ? listView.getPaddingBottom() : 0;
            }

            @Override
            public void scrollBy(int dy) {
                if (listView != null) listView.scrollBy(0, dy);
            }
        });
    }

    private void copySelectedMessages() {
        List<ColgramFakeChatStore.FakeMessage> selected = selectionState.getOrderedSelectedMessages(storedMessages);
        if (selected.isEmpty()) return;
        String formatted = ColgramFakeChatStore.formatSelectedMessagesForCopy(
                selected,
                resolveSelfDisplayName(),
                resolvePeerDisplayName(),
                thread != null && thread.isGroup());
        exitSelectionMode(true);
        if (!TextUtils.isEmpty(formatted)) {
            AndroidUtilities.addToClipboard(formatted);
            try {
                BulletinFactory.createCopyLinkBulletin(this).show();
            } catch (Throwable err) {
                ColgramUiKit.showNotice(this, R.drawable.msg_copy,
                        selected.size() == 1 ? "Скопировано" : ("Скопировано сообщений: " + selected.size()), false);
            }
        }
    }

    private void switchSideSelectedMessages() {
        if (thread == null || !selectionState.isActive()) return;
        final Activity act = getParentActivity();
        if (act == null || destroyed || ioExec.isShutdown()) return;
        final Context appCtx = act.getApplicationContext();
        final long tid = thread.id;
        final Set<Long> ids = new HashSet<>(selectionState.snapshotIds());
        exitSelectionMode(true);
        safeRunIo(() -> {
            int flipped = ColgramFakeChatStore.switchSideBulk(appCtx, tid, ids);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || flipped <= 0) return;
                for (int i = 0; i < storedMessages.size(); i++) {
                    ColgramFakeChatStore.FakeMessage m = storedMessages.get(i);
                    if (m != null && ids.contains(m.id)
                            && !ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(ColgramFakeChatStore.normalizeMsgKind(m.msgKind))) {
                        m.isOut = !m.isOut;
                    }
                }
                rebuildDisplayRowsAndRefresh(false);
                ColgramUiKit.showNotice(this, R.drawable.msg_replace,
                        flipped == 1 ? "Сторона изменена" : ("Сторона изменена: " + flipped), false);
            });
        });
    }

    private void confirmDeleteSelectedMessages() {
        final Activity act = getParentActivity();
        if (act == null || thread == null || !selectionState.isActive()) return;
        final Set<Long> ids = new HashSet<>(selectionState.snapshotIds());
        final int count = ids.size();
        ColgramUiKit.showConfirmSheet(
                act, resourceProvider, R.drawable.msg_delete,
                count == 1 ? "Удалить сообщение?" : ("Удалить сообщения (" + count + ")?"),
                count == 1
                        ? "Выбранное сообщение будет удалено из этого чата."
                        : ("Будет удалено выбранных сообщений: " + count + "."),
                LocaleController.getString(R.string.Delete), true,
                () -> {
                    final long tid = thread.id;
                    final Context appCtx = act.getApplicationContext();
                    exitSelectionMode(true);
                    safeRunIo(() -> {
                        int deleted = ColgramFakeChatStore.deleteMessagesBulk(appCtx, tid, ids);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed || deleted <= 0) return;
                            for (int i = storedMessages.size() - 1; i >= 0; i--) {
                                if (ids.contains(storedMessages.get(i).id)) {
                                    storedMessages.remove(i);
                                }
                            }
                            if (replyingToMessage != null && ids.contains(replyingToMessage.id)) clearReplyOrEditState();
                            if (editingMessage != null && ids.contains(editingMessage.id)) clearReplyOrEditState();
                            if (thread != null && ids.contains(thread.pinnedMsgId)) thread.pinnedMsgId = 0L;
                            rebuildDisplayRowsAndRefresh(false);
                        });
                    });
                },
                LocaleController.getString(R.string.Cancel), null);
    }

    private void showForwardSelectedToFakeChatSheet(final List<ColgramFakeChatStore.FakeMessage> messages) {
        final Activity act = getParentActivity();
        if (act == null || thread == null || messages == null || messages.isEmpty() || ioExec.isShutdown()) return;
        final int acc = currentAccount;
        final long currentTid = thread.id;
        final List<ColgramFakeChatStore.FakeMessage> snap = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) != null) snap.add(messages.get(i).copy());
        }
        final Context appCtx = act.getApplicationContext();
        safeRunIo(() -> {
            List<ColgramFakeChatStore.FakeThread> allThreads = ColgramFakeChatStore.listThreads(appCtx, acc);
            AndroidUtilities.runOnUIThread(() -> {
                Activity curAct = getParentActivity();
                if (destroyed || curAct == null || curAct.isFinishing() || curAct.isDestroyed()) return;
                List<ColgramFakeChatStore.FakeThread> targets = new ArrayList<>();
                List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
                for (int i = 0; i < allThreads.size(); i++) {
                    ColgramFakeChatStore.FakeThread t = allThreads.get(i);
                    if (t == null || t.id == currentTid) continue;
                    targets.add(t);
                    items.add(ColgramUiKit.ChoiceItem.of(
                            t.displayName(),
                            t.isChannel() ? "Канал" : (t.isGroup() ? "Группа" : "Чат"),
                            R.drawable.msg_forward));
                }
                final int createNewIdx = items.size();
                items.add(ColgramUiKit.ChoiceItem.of(
                        "Создать новый чат…",
                        "Переслать выбранные сообщения в новый диалог",
                        R.drawable.msg_contact_add));

                ColgramUiKit.showChoiceSheet(curAct, resourceProvider, R.drawable.msg_forward,
                        "Переслать в чат (" + snap.size() + ")",
                        "Выберите целевой диалог (копирование или перенос)",
                        items, chosenIdx -> {
                            if (chosenIdx == createNewIdx) {
                                ColgramFakeChatStore.FakeThread created = ColgramFakeChatStore.createCustomThread(
                                        appCtx, acc, "Пересланные", "", "", false, false, 0L,
                                        ColgramFakeChatStore.STATUS_ONLINE, "");
                                if (created != null) {
                                    promptForwardModeAndExecute(created, snap);
                                }
                            } else if (chosenIdx >= 0 && chosenIdx < targets.size()) {
                                promptForwardModeAndExecute(targets.get(chosenIdx), snap);
                            }
                        });
            });
        });
    }

    private void promptForwardModeAndExecute(
            final ColgramFakeChatStore.FakeThread targetThread,
            final List<ColgramFakeChatStore.FakeMessage> messages) {
        final Activity act = getParentActivity();
        if (act == null || targetThread == null || messages == null || messages.isEmpty()) return;
        List<ColgramUiKit.ChoiceItem> modes = new ArrayList<>();
        modes.add(ColgramUiKit.ChoiceItem.of("Скопировать с «Переслано от»", "Оставит оригиналы в текущем чате", R.drawable.msg_forward));
        modes.add(ColgramUiKit.ChoiceItem.of("Скопировать без подписи автора", "Чистая копия в целевой чат", R.drawable.msg_copy));
        modes.add(ColgramUiKit.ChoiceItem.of("Переместить в «" + targetThread.displayName() + "»", "Скопирует туда и удалит отсюда", R.drawable.msg_replace));

        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_forward,
                "Переслать в «" + targetThread.displayName() + "»", null, modes, modeIdx -> {
                    final boolean includeHeader = (modeIdx == 0 || modeIdx == 2);
                    final boolean moveMode = (modeIdx == 2);
                    final String fwdLabel = resolvePeerDisplayName();
                    final long fwdUid = thread != null ? thread.realUserId : 0L;
                    final long srcTid = thread != null ? thread.id : 0L;
                    final Set<Long> srcIds = new HashSet<>();
                    for (int i = 0; i < messages.size(); i++) {
                        if (messages.get(i).id > 0L) srcIds.add(messages.get(i).id);
                    }
                    final Context appCtx = act.getApplicationContext();
                    exitSelectionMode(true);
                    safeRunIo(() -> {
                        int count = ColgramFakeChatStore.forwardMessagesToThread(
                                appCtx, targetThread.id, messages, true, fwdLabel, fwdUid, includeHeader);
                        int deleted = 0;
                        if (moveMode && count > 0 && srcTid > 0L && !srcIds.isEmpty()) {
                            deleted = ColgramFakeChatStore.deleteMessagesBulk(appCtx, srcTid, srcIds);
                        }
                        final int finalDeleted = deleted;
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed) return;
                            if (moveMode && count > 0 && finalDeleted > 0) {
                                for (int i = storedMessages.size() - 1; i >= 0; i--) {
                                    if (srcIds.contains(storedMessages.get(i).id)) {
                                        storedMessages.remove(i);
                                    }
                                }
                                if (replyingToMessage != null && srcIds.contains(replyingToMessage.id)) clearReplyOrEditState();
                                if (editingMessage != null && srcIds.contains(editingMessage.id)) clearReplyOrEditState();
                                if (thread != null && srcIds.contains(thread.pinnedMsgId)) thread.pinnedMsgId = 0L;
                                rebuildDisplayRowsAndRefresh(false);
                            }
                            if (moveMode && count > 0 && finalDeleted <= 0) {
                                ColgramUiKit.showNotice(this, R.drawable.msg_info,
                                        "Скопировано в «" + targetThread.displayName() + "»: " + count
                                                + ", но не удалось удалить оригиналы",
                                        true);
                            } else {
                                ColgramUiKit.showNotice(this, R.drawable.msg_forward,
                                        (moveMode ? "Перемещено в «" : "Переслано в «")
                                                + targetThread.displayName() + "»: " + count,
                                        false);
                            }
                        });
                    });
                });
    }

    private void exportCurrentThreadJsonAsync() {
        final Activity act = getParentActivity();
        if (destroyed || act == null || thread == null) return;
        final Context appCtx = act.getApplicationContext();
        final long tid = thread.id;
        safeRunIo(() -> {
            final String json = ColgramFakeChatStore.exportThreadToJson(appCtx, tid);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                if (!TextUtils.isEmpty(json)) {
                    AndroidUtilities.addToClipboard(json);
                    ColgramUiKit.showNotice(this, R.drawable.msg_copy, "JSON чата скопирован в буфер", false);
                } else {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось экспортировать чат", true);
                }
            });
        });
    }

    private String resolveActiveSenderLabel() {
        if (thread != null && thread.isChannel()) {
            return sendAsOut ? "Вы" : resolvePeerDisplayName();
        }
        if (sendAsOut) {
            return "Вы";
        }
        if (thread != null && thread.isGroup() && !TextUtils.isEmpty(activeGroupSenderName)) {
            return activeGroupSenderName;
        }
        return resolvePeerDisplayName();
    }

    private void toggleActiveSenderStealthily() {
        if (thread != null && thread.isGroup()) {
            showGroupSenderPickerSheet();
            return;
        }
        sendAsOut = !sendAsOut;
        View hapticTarget = sendBtn != null ? sendBtn : composerRoot;
        if (hapticTarget != null) {
            try {
                hapticTarget.performHapticFeedback(
                        HapticFeedbackConstants.KEYBOARD_TAP,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            } catch (Throwable ignored) {}
        }
        updateOverflowMenuItems();
        Activity act = getParentActivity();
        if (act != null && !act.isFinishing() && !act.isDestroyed() && !destroyed) {
            try {
                Drawable icon = ContextCompat.getDrawable(act, sendAsOut ? R.drawable.msg_send : R.drawable.menu_reply);
                if (icon != null) {
                    icon = icon.mutate();
                    icon.setColorFilter(new PorterDuffColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN));
                }
                String label = sendAsOut
                        ? "Отправитель: Я (исходящие)"
                        : ("Отправитель: " + resolveActiveSenderLabel() + " (входящие)");
                Bulletin b = BulletinFactory.of(this).createSimpleBulletin(
                        icon,
                        label,
                        "Меню",
                        () -> {
                            if (!destroyed && sendBtn != null) {
                                showStealthDirectorPopup(sendBtn);
                            }
                        });
                if (b != null) {
                    b.setDuration(Bulletin.DURATION_SHORT);
                    b.show();
                }
            } catch (Throwable ignored) {}
        }
    }

    private void showStatusAndProfileChooserSheet() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of(
                "Быстрая смена статуса",
                "В сети, печатает, записывает, был(а) в…",
                R.drawable.msg_online));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Редактировать профиль",
                "Имя, фото, @username, био, бейджи, эмодзи-статус",
                R.drawable.msg_edit));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Открыть экран профиля",
                "Оригинальный профиль Telegram 1:1",
                R.drawable.msg_openprofile));
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_openprofile,
                "Статус и профиль", resolvePeerDisplayName(), items, idx -> {
                    if (idx == 0) {
                        showStatusPickerSheet();
                    } else if (idx == 1) {
                        openContactEditor();
                    } else if (idx == 2) {
                        openRealUserProfile();
                    }
                });
    }

    private void toggleThreadMute() {
        if (thread == null) return;
        thread.muted = !thread.muted;
        final long tid = thread.id;
        final boolean mutedNow = thread.muted;
        final Context ctx = getParentActivity();
        if (ctx != null) {
            safeRunIo(() -> ColgramFakeChatStore.setThreadMuted(ctx, tid, mutedNow));
        }
        updateOverflowMenuItems();
        try {
            BulletinFactory.createMuteBulletin(this, mutedNow, resourceProvider).show();
        } catch (Throwable ignored) {}
    }

    private void confirmDeleteCurrentThread() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || thread == null) return;
        ColgramUiKit.showConfirmSheet(act, resourceProvider, R.drawable.msg_delete,
                "Удалить чат?",
                "Удалить переписку с «" + resolvePeerDisplayName() + "»?",
                LocaleController.getString(R.string.Delete), true,
                () -> {
                    final long tid = thread.id;
                    final Context appCtx = act.getApplicationContext();
                    safeRunIo(() -> {
                        ColgramFakeChatStore.deleteThread(appCtx, tid);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed) finishFragment();
                        });
                    });
                },
                LocaleController.getString(R.string.Cancel), null);
    }

    private void openRealUserProfile() {
        if (thread == null) return;
        if (!thread.shouldUseSyntheticProfile()) {
            if (thread.isChatDialog() && thread.resolveRealChatId() > 0L) {
                Bundle args = new Bundle();
                args.putLong("chat_id", thread.resolveRealChatId());
                presentFragment(new ProfileActivity(args));
                return;
            }
            if (thread.realUserId > 0L) {
                Bundle args = new Bundle();
                args.putLong("user_id", thread.realUserId);
                presentFragment(new ProfileActivity(args));
                return;
            }
        }
        openSyntheticProfile();
    }

    private void openSyntheticProfile() {
        if (thread == null) return;
        FakeProfileFragment profile = new FakeProfileFragment(
                thread.copy(),
                new ArrayList<>(storedMessages),
                new FakeProfileFragment.HostCallbacks() {
                    @Override
                    public void onCallRequested(boolean video) {
                        showFakeCallPreviewSheet(video);
                    }

                    @Override
                    public void onMuteToggled(boolean muted) {
                        if (thread != null) {
                            thread.muted = muted;
                            updateOverflowMenuItems();
                        }
                    }

                    @Override
                    public void onSearchRequested() {
                        AndroidUtilities.runOnUIThread(ColgramFakeChatActivity.this::openInChatSearch, 150);
                    }

                    @Override
                    public void onThreadUpdated(ColgramFakeChatStore.FakeThread updated) {
                        if (updated != null && !destroyed) {
                            thread = updated;
                            updateOverflowMenuItems();
                            if (headerContainer != null) headerContainer.bind();
                            rebuildDisplayRowsAndRefresh(false);
                        }
                    }
                });
        presentFragment(profile);
    }

    private void openContactEditor() {
        if (thread == null) return;
        ColgramFakeChatListActivity.showContactEditorSheet(
                this, currentAccount, thread,
                (tid, cb) -> {
                    pendingAvatarCallback = cb;
                    try {
                        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("image/*");
                        startActivityForResult(intent, REQ_PICK_AVATAR);
                    } catch (Throwable err) {
                        FileLog.e(err);
                        pendingAvatarCallback = null;
                    }
                },
                (saved, isNew) -> {
                    if (saved != null) {
                        thread = saved;
                        updateOverflowMenuItems();
                        if (headerContainer != null) headerContainer.bind();
                        rebuildDisplayRowsAndRefresh(false);
                    }
                });
    }

    // -------------------------------------------------------------------------
    // Local Native Telegram SoundPool (R.raw.sound_in / R.raw.sound_out)
    // -------------------------------------------------------------------------

    private void initSounds(Context ctx) {
        if (ctx == null) return;
        try {
            soundPool = new SoundPool(2, AudioManager.STREAM_SYSTEM, 0);
            soundInId = soundPool.load(ctx.getApplicationContext(), R.raw.sound_in, 1);
            soundOutId = soundPool.load(ctx.getApplicationContext(), R.raw.sound_out, 1);
        } catch (Throwable ignored) {}
    }

    private void playLocalChatSound(boolean outgoing) {
        if (destroyed || soundPool == null) return;
        Context ctx = getParentActivity();
        if (!ColgramFakeChatStore.isSoundsEnabled(ctx)) return;
        if (!outgoing && thread != null && thread.muted) return;
        try {
            AudioManager am = ctx != null ? (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE) : null;
            if (am != null && am.getRingerMode() == AudioManager.RINGER_MODE_SILENT) return;
            int sid = outgoing ? soundOutId : soundInId;
            if (sid != 0) {
                soundPool.play(sid, 0.9f, 0.9f, 1, 0, 1.0f);
            }
        } catch (Throwable ignored) {}
    }

    private void releaseSounds() {
        if (soundPool != null) {
            try { soundPool.release(); } catch (Throwable ignored) {}
            soundPool = null;
            soundInId = 0;
            soundOutId = 0;
        }
    }

    // -------------------------------------------------------------------------
    // Telegram 12.10.6 Floating Liquid Glass Composer + EmojiView
    // -------------------------------------------------------------------------

    private void buildComposer(Context context, FrameLayout parent) {
        composerRoot = new LinearLayout(context);
        composerRoot.setOrientation(LinearLayout.VERTICAL);
        composerRoot.setBackground(null);
        composerRoot.setClipChildren(false);
        composerRoot.setClipToPadding(false);

        buildSearchNavBar(context, composerRoot);

        // Collapsible rich formatting toolbar (B / I / U / S / Mono / Spoiler / Quote / Link / Clear)
        formatScroll = new HorizontalScrollView(context);
        formatScroll.setHorizontalScrollBarEnabled(false);
        formatScroll.setVisibility(View.GONE);
        formatScroll.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
        LinearLayout fmtBar = new LinearLayout(context);
        fmtBar.setOrientation(LinearLayout.HORIZONTAL);
        fmtBar.setGravity(Gravity.CENTER_VERTICAL);

        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        fmtBoldBtn = makeFormatPill(context, pal, "B", AndroidUtilities.bold(), 0);
        fmtItalicBtn = makeFormatPill(context, pal, "I", AndroidUtilities.getTypeface("fonts/ritalic.ttf"), 0);
        fmtUnderlineBtn = makeFormatPill(context, pal, "U", null, Paint.UNDERLINE_TEXT_FLAG);
        fmtStrikeBtn = makeFormatPill(context, pal, "S", null, Paint.STRIKE_THRU_TEXT_FLAG);
        fmtMonoBtn = makeFormatPill(context, pal, "Mono", Typeface.MONOSPACE, 0);
        fmtSpoilerBtn = makeFormatPill(context, pal, "Спойлер", AndroidUtilities.bold(), 0);
        fmtQuoteBtn = makeFormatPill(context, pal, LocaleController.getString(R.string.Quote), AndroidUtilities.bold(), 0);
        fmtLinkBtn = makeFormatPill(context, pal, "Ссылка", null, 0);
        fmtClearBtn = makeFormatPill(context, pal, "Сброс", AndroidUtilities.bold(), 0);

        TextView[] fmtBtns = new TextView[]{
                fmtBoldBtn, fmtItalicBtn, fmtUnderlineBtn, fmtStrikeBtn,
                fmtMonoBtn, fmtSpoilerBtn, fmtQuoteBtn, fmtLinkBtn, fmtClearBtn
        };
        for (int i = 0; i < fmtBtns.length; i++) {
            fmtBar.addView(fmtBtns[i], LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, i == fmtBtns.length - 1 ? 0 : 6, 0));
        }
        formatScroll.addView(fmtBar, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        composerRoot.addView(formatScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Telegram 12.10.6 Floating Liquid Glass Composer Row:
        // [ Floating 23dp Glass Pill (Reply/Edit + Emoji + EditText + Attach) ]  [ 46dp Floating Glass Mic / Blue Send Circle ]
        LinearLayout composerBarRow = new LinearLayout(context);
        composerBarRow.setOrientation(LinearLayout.HORIZONTAL);
        composerBarRow.setGravity(Gravity.BOTTOM);
        composerBarRow.setClipChildren(false);
        composerBarRow.setClipToPadding(false);
        composerBarRow.setPadding(0, AndroidUtilities.dp(2), 0, AndroidUtilities.dp(2));

        inputPillCard = new LinearLayout(context);
        inputPillCard.setOrientation(LinearLayout.VERTICAL);
        inputPillCard.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
        if (glassFactory != null) {
            inputPillGlassBg = glassFactory.create(inputPillCard)
                    .setColorProvider(BlurredBackgroundProviderImpl.bottomPanelChatActivity(resourceProvider))
                    .setRadius(AndroidUtilities.dp(23))
                    .setPadding(AndroidUtilities.dp(6));
            inputPillCard.setBackground(inputPillGlassBg);
        }

        // Reply / Edit / Forward context banner cleanly docked inside top of glass pill
        contextBanner = new LinearLayout(context);
        contextBanner.setOrientation(LinearLayout.HORIZONTAL);
        contextBanner.setGravity(Gravity.CENTER_VERTICAL);
        contextBanner.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
        contextBanner.setVisibility(View.GONE);

        contextBannerIcon = new ImageView(context);
        contextBannerIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        contextBannerIcon.setImageResource(R.drawable.menu_reply);
        contextBanner.addView(contextBannerIcon, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 2, 0, 8, 0));

        contextBannerBar = new View(context);
        contextBanner.addView(contextBannerBar, LayoutHelper.createLinear(2, 32, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        contextBannerThumb = new BackupImageView(context);
        contextBannerThumb.setRoundRadius(AndroidUtilities.dp(4));
        contextBannerThumb.setVisibility(View.GONE);
        contextBanner.addView(contextBannerThumb, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        LinearLayout bannerTexts = new LinearLayout(context);
        bannerTexts.setOrientation(LinearLayout.VERTICAL);
        bannerTexts.setOnClickListener(v -> {
            if (replyingToMessage != null && replyingToMessage.id > 0L) {
                scrollToRowId(replyingToMessage.id);
            } else if (editingMessage != null && editingMessage.id > 0L) {
                scrollToRowId(editingMessage.id);
            }
        });
        contextBannerTitle = new TextView(context);
        contextBannerTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        contextBannerTitle.setTypeface(AndroidUtilities.bold());
        contextBannerTitle.setSingleLine(true);
        contextBannerTitle.setEllipsize(TextUtils.TruncateAt.END);
        bannerTexts.addView(contextBannerTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        contextBannerSub = new TextView(context);
        contextBannerSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        contextBannerSub.setSingleLine(true);
        contextBannerSub.setEllipsize(TextUtils.TruncateAt.END);
        bannerTexts.addView(contextBannerSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        contextBanner.addView(bannerTexts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        contextBannerClose = new ImageView(context);
        contextBannerClose.setScaleType(ImageView.ScaleType.CENTER);
        contextBannerClose.setImageResource(R.drawable.ic_ab_close);
        contextBannerClose.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        contextBannerClose.setOnClickListener(v -> clearReplyOrEditState());
        contextBanner.addView(contextBannerClose, LayoutHelper.createLinear(34, 34));
        inputPillCard.addView(contextBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Inline native voice recording row inside the glass pill (replaces inputRow only during active recording)
        recordingBanner = new LinearLayout(context);
        recordingBanner.setOrientation(LinearLayout.HORIZONTAL);
        recordingBanner.setGravity(Gravity.CENTER_VERTICAL);
        recordingBanner.setMinimumHeight(AndroidUtilities.dp(46));
        recordingBanner.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(12), 0);
        recordingBanner.setVisibility(View.GONE);

        recordingDotView = new View(context);
        GradientDrawable recDotBg = new GradientDrawable();
        recDotBg.setShape(GradientDrawable.OVAL);
        recDotBg.setColor(0xFFE53935);
        recordingDotView.setBackground(recDotBg);
        recordingBanner.addView(recordingDotView, LayoutHelper.createLinear(9, 9, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        recordingTimerView = new TextView(context);
        recordingTimerView.setText("0:00");
        recordingTimerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        recordingTimerView.setTypeface(AndroidUtilities.bold());
        recordingBanner.addView(recordingTimerView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        recordingCancelBtn = new TextView(context);
        recordingCancelBtn.setText(LocaleController.getString(R.string.Cancel));
        recordingCancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        recordingCancelBtn.setTypeface(AndroidUtilities.bold());
        recordingCancelBtn.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(6), AndroidUtilities.dp(8));
        recordingCancelBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 2));
        recordingCancelBtn.setOnClickListener(v -> cancelVoiceRecording(true));
        recordingBanner.addView(recordingCancelBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        inputPillCard.addView(recordingBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Pixel-identical Telegram 12.10.6 inner input row: [Emoji 44dp] [EditTextCaption "Сообщение" 18dp] [Attach 44dp]
        inputRow = new LinearLayout(context);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.BOTTOM);
        inputRow.setMinimumHeight(AndroidUtilities.dp(46));
        inputRow.setPadding(AndroidUtilities.dp(2), 0, AndroidUtilities.dp(2), 0);

        emojiToggleBtn = new ImageView(context);
        emojiToggleBtn.setScaleType(ImageView.ScaleType.CENTER);
        emojiToggleBtn.setImageResource(R.drawable.input_smile);
        emojiToggleBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        emojiToggleBtn.setOnClickListener(v -> toggleEmojiDrawer());
        inputRow.addView(emojiToggleBtn, LayoutHelper.createLinear(44, 46, Gravity.BOTTOM));

        editText = new EditTextCaption(context, resourceProvider) {
            @Override
            protected void extendActionMode(ActionMode mode, Menu menu) {
                ChatActivity.fillActionModeMenu(menu, null, true, true);
                super.extendActionMode(mode, menu);
            }

            @Override
            protected void onSelectionChanged(int selStart, int selEnd) {
                super.onSelectionChanged(selStart, selEnd);
                if (suppressWatchers) return;
                int len = getText() != null ? getText().length() : 0;
                int a = Math.max(0, Math.min(selStart, len));
                int b = Math.max(0, Math.min(selEnd, len));
                if (a > b) {
                    int t = a; a = b; b = t;
                }
                lastSel[0] = a;
                lastSel[1] = b;
                updateFormatToolbar();
            }
        };
        editText.setAllowTextEntitiesIntersection(true);
        if (Build.VERSION.SDK_INT >= 28) {
            editText.setFallbackLineSpacing(false);
        }
        editText.setHint(LocaleController.getString(R.string.Message));
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        editText.setBackground(null);
        editText.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10));
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        editText.setSingleLine(false);
        editText.setMaxLines(6);
        editText.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        editText.setOnClickListener(v -> closeEmojiDrawer());
        editText.setDelegate(this::updateFormatToolbar);
        editText.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (suppressWatchers || applyingPending) return;
                if (count > 0) {
                    pendingEmojiReplace = true;
                }
                if (pendingStyleFlags[0] != 0 && count > 0) {
                    pendingInsert[0] = start;
                    pendingInsert[1] = count;
                } else {
                    pendingInsert[1] = 0;
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (suppressWatchers || applyingPending) return;
                if (s != null && pendingEmojiReplace) {
                    pendingEmojiReplace = false;
                    applyingPending = true;
                    try {
                        Emoji.EmojiSpan[] oldSpans = s.getSpans(0, s.length(), Emoji.EmojiSpan.class);
                        if (oldSpans != null) {
                            for (int i = 0; i < oldSpans.length; i++) {
                                s.removeSpan(oldSpans[i]);
                            }
                        }
                        Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
                        Emoji.replaceEmoji(s, fm, false);
                        editText.updateAnimatedEmoji(true);
                    } finally {
                        applyingPending = false;
                    }
                }
                if (s != null && pendingStyleFlags[0] != 0 && pendingInsert[1] > 0) {
                    int applyStart = Math.max(0, pendingInsert[0]);
                    int applyEnd = Math.min(s.length(), pendingInsert[0] + pendingInsert[1]);
                    pendingInsert[1] = 0;
                    if (applyStart < applyEnd) {
                        applyingPending = true;
                        try {
                            TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
                            run.flags = pendingStyleFlags[0];
                            MediaDataController.addStyleToText(new TextStyleSpan(run), applyStart, applyEnd, s, true);
                            if ((pendingStyleFlags[0] & TextStyleSpan.FLAG_STYLE_SPOILER) != 0) {
                                editText.invalidateEffects();
                            }
                        } finally {
                            applyingPending = false;
                        }
                    }
                }
                updateSendOrMicButtonIcon();
                updateFormatToolbar();
            }
        });
        inputRow.addView(editText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.BOTTOM));

        attachBtn = new ImageView(context);
        attachBtn.setScaleType(ImageView.ScaleType.CENTER);
        attachBtn.setImageResource(R.drawable.msg_input_attach2);
        attachBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        attachBtn.setOnClickListener(v -> openNativeChatAttachAlert());
        attachBtn.setOnLongClickListener(v -> {
            // Stealth gesture #2: long-press Attach opens discreet tools popup (zero on-canvas bar)
            showStealthDirectorPopup(v);
            return true;
        });
        inputRow.addView(attachBtn, LayoutHelper.createLinear(44, 46, Gravity.BOTTOM));

        inputPillCard.addView(inputRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        composerBarRow.addView(inputPillCard, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.BOTTOM, 0, 0, -4, 0));

        // Separate 58dp container (46dp visual circle + 6dp glass shadow padding) matching Telegram 12.10.6
        sendBtn = new ImageView(context);
        sendBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_fakechat_send");
        sendBtn.setScaleType(ImageView.ScaleType.CENTER);
        sendBtn.setImageResource(R.drawable.input_mic);
        sendBtn.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6), AndroidUtilities.dp(6));
        if (glassFactory != null) {
            sendCircleGlassBg = glassFactory.create(sendBtn)
                    .setColorProvider(BlurredBackgroundProviderImpl.bottomPanelChatActivity(resourceProvider))
                    .setRadius(AndroidUtilities.dp(23))
                    .setPadding(AndroidUtilities.dp(6));
            sendBtn.setBackground(sendCircleGlassBg);
        }
        sendBtn.setOnTouchListener((v, ev) -> {
            if (ev == null) return false;
            boolean inMicIdleMode = !hasComposerText() && editingMessage == null && voiceRecorder == null && !syntheticVoiceRecording;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && inMicIdleMode) {
                micHoldRecordingActive = false;
                micHoldCancelled = false;
                micHoldStartX = ev.getRawX();
                if (micHoldStartRunnable != null) {
                    AndroidUtilities.cancelRunOnUIThread(micHoldStartRunnable);
                }
                micHoldStartRunnable = () -> {
                    if (destroyed || hasComposerText() || editingMessage != null) return;
                    micHoldRecordingActive = true;
                    try {
                        v.performHapticFeedback(
                                HapticFeedbackConstants.KEYBOARD_TAP,
                                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                    } catch (Throwable ignored) {}
                    startVoiceRecordingForHold();
                };
                AndroidUtilities.runOnUIThread(micHoldStartRunnable, 250L);
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE && micHoldRecordingActive && !micHoldCancelled) {
                float dragLeft = micHoldStartX - ev.getRawX();
                if (dragLeft > AndroidUtilities.dp(68)) {
                    micHoldCancelled = true;
                    micHoldRecordingActive = false;
                    try {
                        v.performHapticFeedback(
                                HapticFeedbackConstants.LONG_PRESS,
                                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                    } catch (Throwable ignored) {}
                    cancelVoiceRecording(true);
                    return true;
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (micHoldStartRunnable != null) {
                    AndroidUtilities.cancelRunOnUIThread(micHoldStartRunnable);
                    micHoldStartRunnable = null;
                }
                if (micHoldRecordingActive) {
                    micHoldRecordingActive = false;
                    if (action == MotionEvent.ACTION_UP && !micHoldCancelled) {
                        stopAndSendVoiceRecording();
                    } else {
                        cancelVoiceRecording(true);
                    }
                    return true;
                }
                if (micHoldCancelled) {
                    micHoldCancelled = false;
                    return true;
                }
            }
            return false;
        });
        sendBtn.setOnClickListener(v -> {
            if (voiceRecorder != null || syntheticVoiceRecording) {
                stopAndSendVoiceRecording();
            } else if (hasComposerText() || editingMessage != null) {
                handleSendButtonClick();
            } else {
                // Clean, predictable UX on empty composer: short-tap mic toggles active sender
                // while hold >= 250ms starts voice recording (zero dead tap, zero long-press conflict).
                toggleActiveSenderStealthily();
            }
        });
        sendBtn.setOnLongClickListener(v -> {
            if (micHoldRecordingActive || voiceRecorder != null || syntheticVoiceRecording) {
                return true;
            }
            if (!hasComposerText() && editingMessage == null) {
                // Empty composer long-press is owned by >=250ms mic-hold voice recording.
                return true;
            }
            // Non-empty composer: long-press Send toggles sender side (Я <-> Собеседник) before sending.
            toggleActiveSenderStealthily();
            return true;
        });
        composerBarRow.addView(sendBtn, LayoutHelper.createLinear(58, 58, Gravity.BOTTOM));

        composerRoot.addView(composerBarRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        wireFormatButtons();
        updateSendOrMicButtonIcon();

        // Embedded native EmojiView container below composer
        emojiDrawerContainer = new FrameLayout(context);
        emojiDrawerContainer.setVisibility(View.GONE);
        emojiDrawerContainer.setBackgroundColor(Theme.getColor(Theme.key_chat_emojiPanelBackground, resourceProvider));
        composerRoot.addView(emojiDrawerContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 280));

        composerRoot.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> syncListEdgeToEdgePaddings());
        parent.addView(composerRoot, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM));
    }

    private boolean hasComposerText() {
        return editText != null && editText.getText() != null && !TextUtils.isEmpty(editText.getText().toString().trim());
    }

    private void updateSendOrMicButtonIcon() {
        if (sendBtn == null) return;
        boolean sendMode = voiceRecorder != null || syntheticVoiceRecording || hasComposerText() || editingMessage != null;
        boolean modeChanged = sendMode != lastSendBtnMode;
        lastSendBtnMode = sendMode;
        sendBtn.setImageResource(sendMode ? R.drawable.send_plane_24 : R.drawable.input_mic);
        if (sendMode) {
            int sendColor = Theme.getColor(Theme.key_chat_messagePanelSend, resourceProvider);
            GradientDrawable blueCircle = new GradientDrawable();
            blueCircle.setShape(GradientDrawable.OVAL);
            blueCircle.setColor(sendColor);
            android.graphics.drawable.InsetDrawable inset = new android.graphics.drawable.InsetDrawable(
                    blueCircle, AndroidUtilities.dp(6));
            sendBtn.setBackground(inset);
            sendBtn.setColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN);
        } else {
            if (sendCircleGlassBg != null) {
                sendBtn.setBackground(sendCircleGlassBg);
            } else {
                sendBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
            }
            sendBtn.setColorFilter(Theme.getColor(Theme.key_glass_defaultIcon, resourceProvider), PorterDuff.Mode.SRC_IN);
        }
        if (modeChanged && sendBtn.getWidth() > 0) {
            sendBtn.animate().cancel();
            sendBtn.setScaleX(0.76f);
            sendBtn.setScaleY(0.76f);
            sendBtn.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .start();
        }
    }

    private void wireFormatButtons() {
        View.OnClickListener styleToggle = v -> {
            Object tag = v.getTag();
            if (!(tag instanceof Integer) || editText == null) return;
            int flag = (Integer) tag;
            Editable ed = editText.getText();
            int[] sel = resolveSelection(editText, ed, lastSel);
            if (ed != null && sel[0] < sel[1]) {
                editText.setSelection(sel[0], sel[1]);
                editText.setSelectionOverride(-1, -1);
                editText.toggleStyleForSelection(flag);
            } else {
                if ((pendingStyleFlags[0] & flag) == 0) {
                    if (flag == TextStyleSpan.FLAG_STYLE_MONO) {
                        pendingStyleFlags[0] = TextStyleSpan.FLAG_STYLE_MONO;
                    } else {
                        pendingStyleFlags[0] &= ~TextStyleSpan.FLAG_STYLE_MONO;
                        pendingStyleFlags[0] |= flag;
                    }
                } else {
                    pendingStyleFlags[0] &= ~flag;
                }
            }
            updateFormatToolbar();
        };
        fmtBoldBtn.setTag(TextStyleSpan.FLAG_STYLE_BOLD);
        fmtBoldBtn.setOnClickListener(styleToggle);
        fmtItalicBtn.setTag(TextStyleSpan.FLAG_STYLE_ITALIC);
        fmtItalicBtn.setOnClickListener(styleToggle);
        fmtUnderlineBtn.setTag(TextStyleSpan.FLAG_STYLE_UNDERLINE);
        fmtUnderlineBtn.setOnClickListener(styleToggle);
        fmtStrikeBtn.setTag(TextStyleSpan.FLAG_STYLE_STRIKE);
        fmtStrikeBtn.setOnClickListener(styleToggle);
        fmtMonoBtn.setTag(TextStyleSpan.FLAG_STYLE_MONO);
        fmtMonoBtn.setOnClickListener(styleToggle);
        fmtSpoilerBtn.setTag(TextStyleSpan.FLAG_STYLE_SPOILER);
        fmtSpoilerBtn.setOnClickListener(styleToggle);

        fmtQuoteBtn.setOnClickListener(v -> {
            if (editText == null) return;
            Editable ed = editText.getText();
            if (ed == null) return;
            int[] sel = resolveSelection(editText, ed, lastSel);
            QuoteSpan.QuoteStyleSpan[] existing = findIntersectingQuotes(ed, sel[0], sel[1]);
            if (existing.length > 0) {
                removeQuoteSpans(ed, existing);
                editText.invalidateQuotes(true);
                editText.invalidateEffects();
            } else {
                int[] target = (sel[0] < sel[1]) ? sel : expandLine(ed, sel[0]);
                if (target[0] < target[1]) {
                    editText.setSelection(target[0], target[1]);
                    editText.setSelectionOverride(-1, -1);
                    editText.makeSelectedQuote(false);
                }
            }
            updateFormatToolbar();
        });

        fmtLinkBtn.setOnClickListener(v -> {
            if (editText == null) return;
            Editable ed = editText.getText();
            if (ed == null) return;
            int[] sel = resolveSelection(editText, ed, lastSel);
            if (sel[0] < sel[1]) {
                editText.setSelection(sel[0], sel[1]);
                editText.setSelectionOverride(-1, -1);
                editText.makeSelectedUrl(this::updateFormatToolbar);
                return;
            }
            final int insertPos = sel[0];
            editText.showInputDialog(
                    LocaleController.getString(R.string.CreateLink),
                    LocaleController.getString(R.string.URL),
                    "https://", true,
                    url -> {
                        if (destroyed) return;
                        String clean = url == null ? "" : url.trim();
                        if (clean.isEmpty() || "http://".equalsIgnoreCase(clean) || "https://".equalsIgnoreCase(clean)) {
                            return;
                        }
                        String targetUrl = clean.contains("://") ? clean : ("https://" + clean);
                        Editable curEd = editText.getText();
                        if (curEd == null) return;
                        int pos = Math.max(0, Math.min(insertPos, curEd.length()));
                        SpannableString linked = new SpannableString(clean);
                        linked.setSpan(new URLSpanReplacement(targetUrl), 0, linked.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        curEd.insert(pos, linked);
                        int nextPos = pos + linked.length();
                        editText.setSelection(nextPos, nextPos);
                        lastSel[0] = nextPos;
                        lastSel[1] = nextPos;
                        updateFormatToolbar();
                    });
        });

        fmtClearBtn.setOnClickListener(v -> {
            pendingStyleFlags[0] = 0;
            if (editText == null) return;
            Editable ed = editText.getText();
            int[] sel = resolveSelection(editText, ed, lastSel);
            if (ed != null && sel[0] < sel[1]) {
                editText.setSelection(sel[0], sel[1]);
                editText.setSelectionOverride(-1, -1);
                editText.makeSelectedRegular();
                URLSpanReplacement[] urls = ed.getSpans(sel[0], sel[1], URLSpanReplacement.class);
                if (urls != null) {
                    for (URLSpanReplacement us : urls) {
                        if (us != null) ed.removeSpan(us);
                    }
                }
            }
            updateFormatToolbar();
        });
    }

    private void updateFormatToolbar() {
        if (editText == null) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        Editable ed = editText.getText();
        int[] sel = resolveSelection(editText, ed, lastSel);
        int activeFlags = (sel[0] < sel[1]) ? editText.getCurrentStyle(sel[0], sel[1]) : pendingStyleFlags[0];
        styleFormatPill(fmtBoldBtn, pal, (activeFlags & TextStyleSpan.FLAG_STYLE_BOLD) != 0);
        styleFormatPill(fmtItalicBtn, pal, (activeFlags & TextStyleSpan.FLAG_STYLE_ITALIC) != 0);
        styleFormatPill(fmtUnderlineBtn, pal, (activeFlags & TextStyleSpan.FLAG_STYLE_UNDERLINE) != 0);
        styleFormatPill(fmtStrikeBtn, pal, (activeFlags & TextStyleSpan.FLAG_STYLE_STRIKE) != 0);
        styleFormatPill(fmtMonoBtn, pal, (activeFlags & TextStyleSpan.FLAG_STYLE_MONO) != 0);
        styleFormatPill(fmtSpoilerBtn, pal, (activeFlags & TextStyleSpan.FLAG_STYLE_SPOILER) != 0);
        styleFormatPill(fmtQuoteBtn, pal, findIntersectingQuotes(ed, sel[0], sel[1]).length > 0);
        styleFormatPill(fmtLinkBtn, pal, false);
        styleFormatPill(fmtClearBtn, pal, false);
    }

    private void toggleEmojiDrawer() {
        if (emojiDrawerContainer == null) return;
        if (emojiDrawerContainer.getVisibility() == View.VISIBLE) {
            closeEmojiDrawer();
            if (editText != null) {
                editText.requestFocus();
                AndroidUtilities.showKeyboard(editText);
            }
            return;
        }
        openEmojiDrawer(-1);
    }

    private void openEmojiDrawer(int preferredTab) {
        if (emojiDrawerContainer == null) return;
        emojiSearchOpen = false;
        AndroidUtilities.hideKeyboard(editText);
        ensureEmojiView();
        int effectiveNav = Math.max(0, navBarBottomInset);
        int baseH = keyboardHeight > AndroidUtilities.dp(200)
                ? Math.min(keyboardHeight, AndroidUtilities.dp(340))
                : AndroidUtilities.dp(300);
        emojiDrawerContainer.setPadding(0, 0, 0, 0);
        ViewGroup.LayoutParams lp = emojiDrawerContainer.getLayoutParams();
        if (lp != null) {
            lp.height = baseH + effectiveNav;
            emojiDrawerContainer.setLayoutParams(lp);
        }
        emojiDrawerContainer.setVisibility(View.VISIBLE);
        if (emojiView != null) {
            emojiView.setBottomInset(effectiveNav);
            emojiView.setVisibility(View.VISIBLE);
            emojiView.setShowing(true);
            boolean forceEmoji = preferredTab == 0 || (preferredTab < 0 && hasComposerText());
            emojiView.onOpen(forceEmoji, false);
            if (preferredTab == 1) {
                emojiView.switchToGifRecent();
            }
        }
        if (emojiToggleBtn != null) {
            emojiToggleBtn.setImageResource(R.drawable.input_keyboard);
        }
        applyComposerBottomInset();
    }

    private void closeEmojiDrawer() {
        if (emojiDrawerContainer == null) return;
        emojiSearchOpen = false;
        emojiDrawerContainer.setVisibility(View.GONE);
        if (emojiView != null) {
            try {
                emojiView.closeSearch(false);
                emojiView.hideSearchKeyboard();
            } catch (Throwable ignored) {}
            emojiView.setVisibility(View.GONE);
            emojiView.setShowing(false);
        }
        if (emojiToggleBtn != null) {
            emojiToggleBtn.setImageResource(R.drawable.input_smile);
        }
        applyComposerBottomInset();
    }

    private void ensureEmojiView() {
        if (emojiView != null || getParentActivity() == null) return;
        EmojiView ev = new EmojiView(
                this,
                true, true, true,
                getParentActivity(),
                true,
                null,
                contentView,
                true,
                resourceProvider,
                false);
        // CRITICAL #1: unlocks ALL TG Premium Custom Emojis without lock badges even on non-Premium accounts!
        ev.allowEmojisForNonPremium(true);
        // CRITICAL #2: prevent updateBottomTabContainerPosition() from shifting the [Emoji | GIF | Stickers] tab bar off-screen!
        ev.fixBottomTabContainerTranslation = false;
        ev.setAllow(true, true, true, false);
        ev.setStickersBanned(false, false, 0L);
        ev.setBottomInset(Math.max(0, navBarBottomInset));
        ev.emojiCacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
        ev.setVisibility(View.GONE);
        try {
            MediaDataController mdc = MediaDataController.getInstance(currentAccount);
            mdc.checkFeaturedEmoji();
            mdc.checkStickers(MediaDataController.TYPE_EMOJIPACKS);
            mdc.checkStickers(MediaDataController.TYPE_IMAGE);
            mdc.loadRecents(MediaDataController.TYPE_IMAGE, true, true, false);
            mdc.loadRecents(MediaDataController.TYPE_IMAGE, false, true, false);
            mdc.loadRecents(MediaDataController.TYPE_FAVE, false, true, false);
        } catch (Throwable ignored) {}

        ev.setDelegate(new EmojiView.EmojiViewDelegate() {
            @Override
            public boolean onBackspace() {
                if (editText == null || editText.length() == 0) return false;
                editText.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
                return true;
            }

            @Override
            public void onEmojiSelected(String symbol) {
                if (destroyed || editText == null || TextUtils.isEmpty(symbol)) return;
                Editable ed = editText.getText();
                if (ed == null) return;
                int[] sel = resolveSelection(editText, ed, lastSel);
                Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
                CharSequence replaced = Emoji.replaceEmoji(symbol, fm, false, null);
                if (replaced == null) replaced = symbol;
                ed.replace(sel[0], sel[1], replaced);
                int nextPos = sel[0] + replaced.length();
                editText.setSelection(nextPos, nextPos);
                lastSel[0] = nextPos;
                lastSel[1] = nextPos;
            }

            @Override
            public void onCustomEmojiSelected(long documentId, TLRPC.Document document, String emoticon, boolean isRecent) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || editText == null) return;
                    long docId = document != null ? document.id : documentId;
                    if (docId == 0L) return;
                    if (document != null) {
                        AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).putDocument(document);
                    }
                    Editable ed = editText.getText();
                    if (ed == null) return;
                    int[] sel = resolveSelection(editText, ed, lastSel);
                    Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
                    String fallback = !TextUtils.isEmpty(emoticon) ? emoticon : "\uD83D\uDE00";
                    SpannableString emoji = new SpannableString(fallback);
                    AnimatedEmojiSpan span = document != null
                            ? new AnimatedEmojiSpan(document, fm)
                            : new AnimatedEmojiSpan(docId, fm);
                    if (!isRecent) {
                        span.fromEmojiKeyboard = true;
                    }
                    span.cacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
                    emoji.setSpan(span, 0, emoji.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ed.replace(sel[0], sel[1], emoji);
                    int nextPos = sel[0] + emoji.length();
                    editText.setSelection(nextPos, nextPos);
                    lastSel[0] = nextPos;
                    lastSel[1] = nextPos;
                    editText.updateAnimatedEmoji(true);
                });
            }

            @Override
            public void onStickerSelected(View view, TLRPC.Document sticker, String query, Object parent,
                                          MessageObject.SendAnimationData sendAnimationData, boolean notify,
                                          int scheduleDate, int scheduleRepeatPeriod) {
                if (destroyed || sticker == null) return;
                if (emojiSearchOpen && emojiView != null) {
                    emojiSearchOpen = false;
                    try {
                        emojiView.closeSearch(true);
                        emojiView.hideSearchKeyboard();
                    } catch (Throwable ignored) {}
                    applyComposerBottomInset();
                }
                sendSerializedDocumentMessage(sticker, ColgramFakeChatStore.MEDIA_STICKER);
            }

            @Override
            public void onGifSelected(View view, Object gif, String query, Object parent, boolean notify,
                                      int scheduleDate, int scheduleRepeatPeriod) {
                if (destroyed || gif == null) return;
                if (emojiSearchOpen && emojiView != null) {
                    emojiSearchOpen = false;
                    try {
                        emojiView.closeSearch(true);
                        emojiView.hideSearchKeyboard();
                    } catch (Throwable ignored) {}
                    applyComposerBottomInset();
                }
                handlePickedGifObject(gif);
            }

            @Override
            public void onGifSelectedForAddCaption(View view, Object gif, String query, Object parent, boolean notify,
                                                   int scheduleDate, int scheduleRepeatPeriod) {
                if (destroyed || gif == null) return;
                handlePickedGifObject(gif);
            }

            @Override
            public void onSearchOpenClose(int type) {
                if (destroyed) return;
                emojiSearchOpen = (type != 0);
                applyComposerBottomInset();
            }

            @Override
            public boolean isSearchOpened() {
                return emojiSearchOpen;
            }

            @Override
            public void onStickersSettingsClick() {
                if (destroyed) return;
                showStickerGifPickerSheet(0);
            }

            @Override
            public void onShowStickerSet(TLRPC.StickerSet stickerSet, TLRPC.InputStickerSet inputStickerSet, boolean edit) {
                if (destroyed) return;
                Activity act = getParentActivity();
                boolean isEmojiPack = (stickerSet != null && stickerSet.emojis)
                        || (stickerSet == null && inputStickerSet != null);
                if (act != null && isEmojiPack) {
                    TLRPC.InputStickerSet setToOpen = inputStickerSet;
                    if (setToOpen == null && stickerSet != null) {
                        setToOpen = MediaDataController.getInputStickerSet(stickerSet);
                    }
                    if (setToOpen != null) {
                        ArrayList<TLRPC.InputStickerSet> sets = new ArrayList<>(1);
                        sets.add(setToOpen);
                        showDialog(new EmojiPacksAlert(ColgramFakeChatActivity.this, act, resourceProvider, sets));
                        return;
                    }
                }
                showStickerGifPickerSheet(0);
            }
        });

        emojiView = ev;
        emojiDrawerContainer.removeAllViews();
        emojiDrawerContainer.addView(ev, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    private void destroyEmojiView() {
        if (emojiView != null) {
            try {
                NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
                if (nc != null) {
                    nc.removeObserver(emojiView, NotificationCenter.stickersDidLoad);
                    nc.removeObserver(emojiView, NotificationCenter.recentDocumentsDidLoad);
                    nc.removeObserver(emojiView, NotificationCenter.groupStickersDidLoad);
                }
            } catch (Throwable ignored) {}
            try { emojiView.onDestroy(); } catch (Throwable ignored) {}
            emojiView = null;
        }
        if (emojiDrawerContainer != null) {
            emojiDrawerContainer.removeAllViews();
        }
    }

    // -------------------------------------------------------------------------
    // Stealth Director Popup, Live Auto-Reply Simulation & Local Fake Call Sheet
    // -------------------------------------------------------------------------

    private void showStealthDirectorPopup(View anchorView) {
        Activity act = getParentActivity();
        if (act == null || thread == null || anchorView == null) return;
        try {
            anchorView.performHapticFeedback(
                    HapticFeedbackConstants.LONG_PRESS,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
        } catch (Throwable ignored) {}

        ItemOptions opts = ItemOptions.makeOptions(this, anchorView);
        opts.add(R.drawable.msg_send, sendAsOut ? "Отправить от себя ✓" : "Отправить от себя", () -> {
            sendAsOut = true;
            updateOverflowMenuItems();
            if (hasComposerText()) {
                handleSendButtonClick();
            }
        });
        opts.add(R.drawable.menu_reply, !sendAsOut ? "Отправить от собеседника ✓" : "Отправить от собеседника", () -> {
            sendAsOut = false;
            updateOverflowMenuItems();
            if (hasComposerText()) {
                handleSendButtonClick();
            }
        });
        opts.add(R.drawable.msg_sticker, "Стикеры и GIF (все наборы / Premium)", () -> showStickerGifPickerSheet(0));
        opts.add(R.drawable.msg_tone_on, "Синтетическое голосовое", this::promptSyntheticVoiceNote);
        opts.add(R.drawable.msg_online, "Авто-ответ собеседника (3с / 5с / 10с)", this::showAutoReplySchedulerSheet);
        opts.add(R.drawable.msg_calendar2, "Отправить с кастомным временем", this::pickCustomTimestampAndSend);
        opts.add(R.drawable.msg_forward, "Пересланное сообщение (от любого имени)", this::promptForwardAndSend);
        opts.add(R.drawable.msg_calls, "Системное событие (звонок / закреп / дата)", this::showAddServiceEventSheet);
        opts.add(R.drawable.msg_openprofile, "Статус собеседника (все режимы)", this::showStatusPickerSheet);
        opts.add(R.drawable.msg_edit, "Профиль собеседника (имя / био / бейджи)", this::openContactEditor);
        if (thread.isGroup()) {
            opts.add(R.drawable.msg_contacts, "Выбрать участника группы (от кого писать)", this::showGroupSenderPickerSheet);
        }
        opts.add(R.drawable.msg_download, "Импорт из обычного чата / группы", this::openRealChatImportFlow);
        boolean fmtVisible = formatScroll != null && formatScroll.getVisibility() == View.VISIBLE;
        opts.add(R.drawable.msg_edit, fmtVisible ? "Скрыть форматирование (Aa)" : "Форматирование текста (Aa)", () -> {
            if (formatScroll != null) {
                formatScroll.setVisibility(fmtVisible ? View.GONE : View.VISIBLE);
                updateFormatToolbar();
            }
        });
        opts.add(R.drawable.msg_help, "Справка", () ->
                ColgramGuideSheet.show(ColgramFakeChatActivity.this, ColgramGuideSheet.GUIDE_FAKECHAT));
        opts.setGravity(Gravity.END);
        opts.show();
    }

    private void showAutoReplySchedulerSheet() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_online, pal.accentPrimary,
                "Авто-ответ собеседника",
                "В шапке появится «печатает…» или «записывает голосовое…», затем придёт сообщение со звуком",
                null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final int[] delaySecBox = new int[]{3};
        final boolean[] isVoiceBox = new boolean[]{false};

        // Delay preset row: 3с / 5с / 10с
        LinearLayout delayRow = new LinearLayout(act);
        delayRow.setOrientation(LinearLayout.HORIZONTAL);
        delayRow.setGravity(Gravity.CENTER_VERTICAL);
        final int[] presets = new int[]{3, 5, 10};
        final TextView[] delayChips = new TextView[presets.length];
        for (int i = 0; i < presets.length; i++) {
            final int sec = presets[i];
            TextView chip = makeFormatPill(act, pal, "Через " + sec + "с", AndroidUtilities.bold(), 0);
            delayChips[i] = chip;
            chip.setOnClickListener(v -> {
                delaySecBox[0] = sec;
                for (int j = 0; j < delayChips.length; j++) {
                    styleFormatPill(delayChips[j], pal, presets[j] == sec);
                }
            });
            styleFormatPill(chip, pal, sec == delaySecBox[0]);
            delayRow.addView(chip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, i == presets.length - 1 ? 0 : 8, 0));
        }
        root.addView(delayRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Mode row: Печатает (текст) vs Записывает голосовое
        LinearLayout modeRow = new LinearLayout(act);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView textModeChip = makeFormatPill(act, pal, "Печатает (текст)", AndroidUtilities.bold(), 0);
        final TextView voiceModeChip = makeFormatPill(act, pal, "Голосовое", AndroidUtilities.bold(), 0);
        styleFormatPill(textModeChip, pal, true);
        styleFormatPill(voiceModeChip, pal, false);
        modeRow.addView(textModeChip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));
        modeRow.addView(voiceModeChip, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        root.addView(modeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        final org.telegram.ui.Components.EditTextBoldCursor replyInput = ColgramUiKit.makeStyledEditText(
                act, resourceProvider, pal,
                "Текст входящего ответа (или длительность в сек для голосового)",
                hasComposerText() ? editText.getText().toString().trim() : "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                false);
        replyInput.setMaxLines(4);
        root.addView(ColgramUiKit.makeInputContainer(act, pal, replyInput, true),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        textModeChip.setOnClickListener(v -> {
            isVoiceBox[0] = false;
            styleFormatPill(textModeChip, pal, true);
            styleFormatPill(voiceModeChip, pal, false);
            replyInput.setHint("Текст входящего ответа");
            replyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        });
        voiceModeChip.setOnClickListener(v -> {
            isVoiceBox[0] = true;
            styleFormatPill(textModeChip, pal, false);
            styleFormatPill(voiceModeChip, pal, true);
            replyInput.setHint("Длительность голосового в секундах (например: 9)");
            replyInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            if (TextUtils.isEmpty(replyInput.getText())) {
                replyInput.setText("8");
            }
        });

        final BottomSheet sheet = new BottomSheet(act, true, resourceProvider);
        sheet.setApplyBottomPadding(false);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);
        sheet.setCustomView(root);

        TextView cancelBtn = ColgramUiKit.makeCtaButton(
                act, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(replyInput);
            sheet.dismiss();
        });

        TextView startBtn = ColgramUiKit.makeCtaButton(
                act, "Запустить", pal.accentPrimary, pal.onAccentPrimary, false, 0);
        startBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(replyInput);
            String raw = replyInput.getText() == null ? "" : replyInput.getText().toString().trim();
            ColgramFakeChatStore.AutoReplySpec spec;
            if (isVoiceBox[0]) {
                int dur = 8;
                try {
                    dur = Integer.parseInt(raw);
                } catch (NumberFormatException ignored) {}
                spec = ColgramFakeChatStore.AutoReplySpec.ofVoice(delaySecBox[0], dur);
            } else {
                if (raw.isEmpty()) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Введите текст авто-ответа", true);
                    return;
                }
                spec = ColgramFakeChatStore.AutoReplySpec.ofText(delaySecBox[0], raw);
            }
            sheet.dismiss();
            if (hasComposerText() && !isVoiceBox[0] && raw.equals(editText.getText().toString().trim())) {
                clearComposerInput();
            }
            scheduleSimulatedAutoReply(spec);
        });

        root.addView(ColgramUiKit.buildAdaptiveActionButtons(act, cancelBtn, startBtn, 1f, 1.3f),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        try {
            showDialog(sheet);
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void scheduleSimulatedAutoReply(final ColgramFakeChatStore.AutoReplySpec spec) {
        if (destroyed || thread == null || spec == null || !spec.isValid()) return;
        cancelActiveAutoReply();

        tempSimulatedActivityMode = ColgramFakeChatStore.AutoReplySpec.normalizeActivityMode(spec.activityMode);
        if (headerContainer != null) {
            headerContainer.bind();
        }

        final long tid = thread.id;
        final long delayMs = ColgramFakeChatStore.AutoReplySpec.clampDelaySec(spec.delaySec) * 1000L;
        activeAutoReplyRunnable = () -> {
            activeAutoReplyRunnable = null;
            tempSimulatedActivityMode = null;
            if (destroyed || thread == null || thread.id != tid) return;
            if (headerContainer != null) {
                headerContainer.bind();
            }
            Activity act = getParentActivity();
            if (act == null || ioExec.isShutdown()) return;

            if (spec.isVoice()) {
                final int clampedSec = Math.max(1, Math.min(300, spec.voiceDurationSec));
                final Context appCtx = act.getApplicationContext();
                safeRunIo(() -> {
                    File dir = ColgramFakeChatStore.getThreadMediaDir(appCtx, tid);
                    String wavPath = writeSilentWav(dir, clampedSec);
                    ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
                    msg.threadId = tid;
                    msg.isOut = false;
                    msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
                    msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
                    msg.mediaPath = wavPath;
                    msg.mediaDuration = clampedSec;
                    msg.mediaSize = TextUtils.isEmpty(wavPath) ? 0 : (int) new File(wavPath).length();
                    msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(clampedSec, System.nanoTime()));
                    msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
                    msg.readState = ColgramFakeChatStore.READ_READ;
                    ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, msg);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!destroyed && inserted != null) {
                            storedMessages.add(inserted);
                            rebuildDisplayRowsAndRefresh(true);
                            if (spec.playSound) playLocalChatSound(false);
                        }
                    });
                });
            } else {
                ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
                msg.threadId = tid;
                msg.isOut = false;
                msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
                msg.text = spec.text;
                if (spec.entities != null && !spec.entities.isEmpty()) {
                    msg.setEntities(spec.entities);
                }
                msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
                msg.readState = ColgramFakeChatStore.READ_READ;
                insertMessageAsync(msg, spec.playSound);
            }
        };
        AndroidUtilities.runOnUIThread(activeAutoReplyRunnable, delayMs);
    }

    private void cancelActiveAutoReply() {
        if (activeAutoReplyRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(activeAutoReplyRunnable);
            activeAutoReplyRunnable = null;
        }
        tempSimulatedActivityMode = null;
    }

    private void promptForwardAndSend() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        ColgramUiKit.showInputSheet(
                act, resourceProvider, R.drawable.msg_forward,
                "Пересланное сообщение",
                "Укажите имя автора пересылки (следующее сообщение будет отправлено с шапкой «Переслано от»)",
                "Например: Pavel Durov",
                pendingForwardName,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                false, false, true, "Применить",
                val -> {
                    String name = val == null ? "" : val.trim();
                    if (name.isEmpty()) return;
                    clearReplyOrEditState();
                    pendingForwardName = name;
                    pendingForwardUserId = 0L;
                    if (hasComposerText()) {
                        handleSendButtonClick();
                    } else if (contextBanner != null) {
                        contextBanner.setVisibility(View.VISIBLE);
                        if (contextBannerIcon != null) {
                            contextBannerIcon.setImageResource(R.drawable.msg_forward);
                        }
                        contextBannerTitle.setText(Emoji.replaceEmoji(
                                name,
                                contextBannerTitle.getPaint() != null ? contextBannerTitle.getPaint().getFontMetricsInt() : null,
                                false));
                        contextBannerSub.setText(LocaleController.getString(R.string.Forward));
                    }
                }, null, null);
    }

    /**
     * Standalone 1:1 Telegram VoIP live timer + 4 signal-strength bars view matching
     * `org.telegram.ui.Components.voip.VoIPTimerView` without touching `VoIPService`.
     */
    private static final class FakeVoipTimerView extends View {
        private final RectF barRect = new RectF();
        private final Paint activeBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint inactiveBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private StaticLayout timerLayout;
        private String currentTimeStr = "00:00";
        private int signalBarCount = 4;

        FakeVoipTimerView(Context context) {
            super(context);
            textPaint.setTextSize(AndroidUtilities.dp(15));
            textPaint.setColor(Color.WHITE);
            activeBarPaint.setColor(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * 0.9f)));
            inactiveBarPaint.setColor(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * 0.4f)));
            rebuildLayout();
        }

        void setElapsedSeconds(int totalSeconds) {
            String next = ColgramFakeChatStore.formatVoipTimer(totalSeconds);
            if (!next.equals(currentTimeStr)) {
                currentTimeStr = next;
                rebuildLayout();
                requestLayout();
                invalidate();
            }
        }

        void setSignalBarCount(int count) {
            int clamped = ColgramFakeChatStore.clampVoipSignalBars(count);
            if (signalBarCount != clamped) {
                signalBarCount = clamped;
                invalidate();
            }
        }

        private void rebuildLayout() {
            int w = Math.max(1, (int) Math.ceil(textPaint.measureText(currentTimeStr)));
            timerLayout = new StaticLayout(currentTimeStr, textPaint, w, Layout.Alignment.ALIGN_NORMAL, 1.0f, 0.0f, false);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int h = timerLayout != null ? timerLayout.getHeight() : AndroidUtilities.dp(18);
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), Math.max(h, AndroidUtilities.dp(18)));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (timerLayout == null) return;
            int totalWidth = timerLayout.getWidth() + AndroidUtilities.dp(21);
            canvas.save();
            canvas.translate((getMeasuredWidth() - totalWidth) / 2f, 0f);
            canvas.save();
            canvas.translate(0f, (getMeasuredHeight() - AndroidUtilities.dp(11)) / 2f);
            for (int i = 0; i < 4; i++) {
                Paint p = (i + 1) > signalBarCount ? inactiveBarPaint : activeBarPaint;
                float left = AndroidUtilities.dpf2(4.16f) * i;
                float top = AndroidUtilities.dpf2(2.75f) * (3 - i);
                barRect.set(left, top, left + AndroidUtilities.dpf2(2.75f), AndroidUtilities.dp(11));
                canvas.drawRoundRect(barRect, AndroidUtilities.dpf2(0.7f), AndroidUtilities.dpf2(0.7f), p);
            }
            canvas.restore();
            canvas.translate(AndroidUtilities.dp(21), 0f);
            timerLayout.draw(canvas);
            canvas.restore();
        }
    }

    private void showFakeCallModePickerSheet() {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || thread == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Исходящий звонок", "Вызов → Соединение → Обмен ключами → таймер", R.drawable.msg_calls));
        items.add(ColgramUiKit.ChoiceItem.of("Входящий звонок", "Экран входящего вызова с кнопками «Ответить» / «Отклонить»", R.drawable.msg_callback));
        items.add(ColgramUiKit.ChoiceItem.of("Активный разговор", "Сразу подключённый звонок с настраиваемым таймером", R.drawable.msg_online));
        items.add(ColgramUiKit.ChoiceItem.of("Исходящий видеозвонок", "Экран видеозвонка Telegram с активной камерой", R.drawable.msg_videocall));
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_calls,
                "Экран звонка Telegram",
                "1:1 оригинальный интерфейс VoIP-звонка (без сети)",
                items, idx -> {
                    if (idx == 0) {
                        showFakeCallPreviewSheet(false, ColgramFakeChatStore.VOIP_MODE_OUTGOING);
                    } else if (idx == 1) {
                        showFakeCallPreviewSheet(false, ColgramFakeChatStore.VOIP_MODE_INCOMING);
                    } else if (idx == 2) {
                        showFakeCallPreviewSheet(false, ColgramFakeChatStore.VOIP_MODE_ACTIVE);
                    } else if (idx == 3) {
                        showFakeCallPreviewSheet(true, ColgramFakeChatStore.VOIP_MODE_OUTGOING);
                    }
                });
    }

    private void showFakeCallPreviewSheet(final boolean videoCall) {
        showFakeCallPreviewSheet(videoCall, ColgramFakeChatStore.VOIP_MODE_OUTGOING);
    }

    /**
     * Fullscreen 1-to-1 Telegram 12.10.6 VoIP Call screen built directly on genuine Telegram VoIP
     * components (`VoIpGradientLayout`, `VoIPBackgroundProvider`, `ImageWithWavesView`,
     * `EmojiRationalLayout`, `HideEmojiTextView`, `AcceptDeclineView`, `VoIPButtonsLayout`,
     * `VoIPToggleButton`). Strictly local — zero VoIPService or network calls.
     */
    private void showFakeCallPreviewSheet(final boolean initialVideoCall, final int initialMode) {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || thread == null) return;
        if (activeFakeCallDialog != null) {
            try { activeFakeCallDialog.dismiss(); } catch (Throwable ignored) {}
            activeFakeCallDialog = null;
        }

        final String peerName = resolvePeerDisplayName();
        final String peerFirstName = peerName.contains(" ") ? peerName.substring(0, peerName.indexOf(' ')) : peerName;
        final boolean[] videoOn = new boolean[]{initialVideoCall};
        final boolean[] speakerOn = new boolean[]{initialVideoCall};
        final boolean[] micMuted = new boolean[]{false};
        final int[] callMode = new int[]{initialMode};
        final int[] callStage = new int[]{ColgramFakeChatStore.VOIP_STAGE_RINGING};
        final boolean[] connected = new boolean[]{false};
        final long[] connectedAtMs = new long[]{0L};
        final int[] startOffsetSec = new int[]{0};
        final int[] signalBars = new int[]{4};
        final boolean[] emojiExpanded = new boolean[]{false};
        final boolean[] hideDirectorIcon = new boolean[]{true};
        final boolean[] callClosed = new boolean[]{false};
        final String[] keyEmojis = ColgramFakeChatStore.defaultVoipKeyEmojis();
        final int[] insetsBox = new int[]{Math.max(AndroidUtilities.statusBarHeight, 0), Math.max(AndroidUtilities.navigationBarHeight, 0)};

        final VoIPBackgroundProvider backgroundProvider = new VoIPBackgroundProvider();
        backgroundProvider.setTotalSize(
                Math.max(1, AndroidUtilities.displaySize.x),
                Math.max(1, AndroidUtilities.displaySize.y));

        final FrameLayout root = new FrameLayout(act);
        root.setBackgroundColor(0xFF0E1621);
        root.setClipToPadding(false);
        root.setClipChildren(false);

        // Layer 1: Authentic Telegram animated rotating radial/mesh VoIP gradient background
        final VoIpGradientLayout gradientLayout = new VoIpGradientLayout(act, false, backgroundProvider);
        root.addView(gradientLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        View topShadow = new View(act);
        topShadow.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x4D000000, Color.TRANSPARENT}));
        root.addView(topShadow, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 148, Gravity.TOP));

        View bottomShadow = new View(act);
        bottomShadow.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.TRANSPARENT, 0x5A000000}));
        root.addView(bottomShadow, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 180, Gravity.BOTTOM));

        // Layer 2: Center caller showcase (135dp circular avatar + pulsing radial audio-wave rings)
        final ImageWithWavesView avatarWaves = new ImageWithWavesView(act);
        avatarWaves.setRoundRadius(AndroidUtilities.dp(135) / 2);
        AvatarDrawable ad = new AvatarDrawable(resourceProvider);
        TLRPC.Chat realChat = (thread.isChatDialog() && thread.resolveRealChatId() > 0L)
                ? MessagesController.getInstance(currentAccount).getChat(thread.resolveRealChatId())
                : null;
        TLRPC.User realUser = (!thread.isChatDialog() && thread.isRealUser())
                ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                : null;
        if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
            ad.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), peerName, null);
            avatarWaves.setImage(ImageLocation.getForPath(thread.customAvatarPath), "135_135", ad, thread);
        } else if (realChat != null) {
            ad.setInfo(currentAccount, realChat);
            avatarWaves.setImage(ImageLocation.getForUserOrChat(currentAccount, realChat, ImageLocation.TYPE_BIG), null, ad, realChat);
        } else if (realUser != null) {
            ad.setInfo(currentAccount, realUser);
            avatarWaves.setImage(ImageLocation.getForUserOrChat(currentAccount, realUser, ImageLocation.TYPE_BIG), null, ad, realUser);
        } else {
            ad.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), peerName, null);
            avatarWaves.setImage(null, null, ad, thread);
        }
        root.addView(avatarWaves, LayoutHelper.createFrame(204, 204, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 92, 0, 0));

        // Caller name (bold 26sp white) + live status / ticking timer + 4 signal bars
        final LinearLayout statusLayout = new LinearLayout(act);
        statusLayout.setOrientation(LinearLayout.VERTICAL);
        statusLayout.setGravity(Gravity.CENTER_HORIZONTAL);
        statusLayout.setClipChildren(false);
        statusLayout.setClipToPadding(false);

        final TextView callingUserTitle = new TextView(act);
        callingUserTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26f);
        callingUserTitle.setTypeface(AndroidUtilities.bold());
        callingUserTitle.setTextColor(Color.WHITE);
        callingUserTitle.setMaxLines(2);
        callingUserTitle.setEllipsize(TextUtils.TruncateAt.END);
        callingUserTitle.setGravity(Gravity.CENTER_HORIZONTAL);
        callingUserTitle.setText(Emoji.replaceEmoji(peerName, callingUserTitle.getPaint().getFontMetricsInt(), false));
        statusLayout.addView(callingUserTitle, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 20, 0, 20, 6));

        final FrameLayout stateSlot = new FrameLayout(act);
        final TextView stateTextView = new TextView(act);
        stateTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        stateTextView.setTextColor(0xE8FFFFFF);
        stateTextView.setGravity(Gravity.CENTER_HORIZONTAL);
        stateSlot.addView(stateTextView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        final FakeVoipTimerView timerView = new FakeVoipTimerView(act);
        timerView.setVisibility(View.GONE);
        stateSlot.addView(timerView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));

        statusLayout.addView(stateSlot, LayoutHelper.createLinear(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 16, 0, 16, 6));

        final TextView weakNetworkPill = new TextView(act);
        weakNetworkPill.setText(LocaleController.getString(R.string.VoipWeakNetwork));
        weakNetworkPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        weakNetworkPill.setTextColor(Color.WHITE);
        weakNetworkPill.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(3), AndroidUtilities.dp(12), AndroidUtilities.dp(3));
        weakNetworkPill.setBackground(ColgramUiKit.makeRoundedBg(0x44000000, 14f, 0, 0f));
        weakNetworkPill.setVisibility(View.GONE);
        statusLayout.addView(weakNetworkPill, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 0));

        root.addView(statusLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 0, 296, 0, 0));

        // Layer 3: Top bar (Back/minimize chevron + Telegram branding & 4-emoji E2EE strip + discreet overflow)
        final TextView topBrandLabel = new TextView(act);
        topBrandLabel.setText(videoOn[0] ? "Видеозвонок Telegram" : "Telegram");
        topBrandLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        topBrandLabel.setTypeface(AndroidUtilities.bold());
        topBrandLabel.setTextColor(0xD8FFFFFF);
        topBrandLabel.setGravity(Gravity.CENTER);
        root.addView(topBrandLabel, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 12, 0, 0));

        final HideEmojiTextView hideEmojiTextView = new HideEmojiTextView(act, backgroundProvider);
        final FrameLayout hideEmojiLayout = new FrameLayout(act);
        hideEmojiLayout.addView(hideEmojiTextView, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 14, 0, 0));
        hideEmojiLayout.setVisibility(View.GONE);
        root.addView(hideEmojiLayout, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        final EmojiRationalLayout emojiRationalLayout = new EmojiRationalLayout(act, backgroundProvider);
        emojiRationalLayout.setOrientation(LinearLayout.VERTICAL);
        emojiRationalLayout.setGravity(Gravity.CENTER_HORIZONTAL);
        emojiRationalLayout.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(74), AndroidUtilities.dp(18), AndroidUtilities.dp(16));
        emojiRationalLayout.setVisibility(View.GONE);

        TextView emojiRationalTitle = new TextView(act);
        emojiRationalTitle.setText(LocaleController.getString(R.string.VoipCallEncryptionEndToEnd));
        emojiRationalTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        emojiRationalTitle.setTypeface(AndroidUtilities.bold());
        emojiRationalTitle.setTextColor(Color.WHITE);
        emojiRationalTitle.setGravity(Gravity.CENTER);
        emojiRationalLayout.addView(emojiRationalTitle, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        TextView emojiRationalDesc = new TextView(act);
        emojiRationalDesc.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        emojiRationalDesc.setTextColor(0xE8FFFFFF);
        emojiRationalDesc.setGravity(Gravity.CENTER);
        CharSequence ellipsizeName = TextUtils.ellipsize(peerFirstName, emojiRationalDesc.getPaint(), AndroidUtilities.dp(260), TextUtils.TruncateAt.END);
        emojiRationalDesc.setText(LocaleController.formatString("CallEmojiKeyTooltip", R.string.CallEmojiKeyTooltip, ellipsizeName));
        emojiRationalLayout.addView(emojiRationalDesc, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 12));

        TextView editEmojiKeyBtn = new TextView(act);
        editEmojiKeyBtn.setText("Изменить 4 эмодзи");
        editEmojiKeyBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        editEmojiKeyBtn.setTypeface(AndroidUtilities.bold());
        editEmojiKeyBtn.setTextColor(Color.WHITE);
        editEmojiKeyBtn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(6), AndroidUtilities.dp(14), AndroidUtilities.dp(6));
        editEmojiKeyBtn.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(14), 0x33FFFFFF, 0x55FFFFFF));
        emojiRationalLayout.addView(editEmojiKeyBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        root.addView(emojiRationalLayout, LayoutHelper.createFrame(
                304, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 114, 0, 0));

        final LinearLayout emojiLayout = new LinearLayout(act);
        emojiLayout.setOrientation(LinearLayout.HORIZONTAL);
        emojiLayout.setGravity(Gravity.CENTER);
        emojiLayout.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
        emojiLayout.setContentDescription(LocaleController.getString(R.string.VoipHintEncryptionKey));
        final TextView[] emojiKeyViews = new TextView[4];
        for (int i = 0; i < 4; i++) {
            TextView tv = new TextView(act);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f);
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setText(Emoji.replaceEmoji(keyEmojis[i], tv.getPaint().getFontMetricsInt(), false));
            emojiKeyViews[i] = tv;
            emojiLayout.addView(tv, LayoutHelper.createLinear(28, 28, i == 0 ? 0 : 6, 0, 0, 0));
        }
        root.addView(emojiLayout, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 32, 0, 0));

        final ImageView backIcon = new ImageView(act);
        backIcon.setBackground(Theme.createSelectorDrawable(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * 0.28f)), 1));
        backIcon.setImageResource(R.drawable.msg_call_minimize_shadow);
        backIcon.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(16), AndroidUtilities.dp(16), AndroidUtilities.dp(16));
        backIcon.setContentDescription(LocaleController.getString(R.string.Back));
        ScaleStateListAnimator.apply(backIcon);
        root.addView(backIcon, LayoutHelper.createFrame(56, 56, Gravity.TOP | Gravity.LEFT));

        final ImageView callOptionsBtn = new ImageView(act);
        callOptionsBtn.setBackground(Theme.createSelectorDrawable(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * 0.28f)), 1));
        callOptionsBtn.setImageResource(R.drawable.ic_ab_other);
        callOptionsBtn.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        callOptionsBtn.setAlpha(0.82f);
        callOptionsBtn.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(16), AndroidUtilities.dp(16), AndroidUtilities.dp(16));
        callOptionsBtn.setContentDescription("Параметры звонка");
        ScaleStateListAnimator.apply(callOptionsBtn);
        callOptionsBtn.setVisibility(View.GONE);
        root.addView(callOptionsBtn, LayoutHelper.createFrame(56, 56, Gravity.TOP | Gravity.RIGHT));

        // Translucent status notification pill above bottom buttons (e.g. "Микрофон выключен")
        final LinearLayout callNoticePill = new LinearLayout(act);
        callNoticePill.setOrientation(LinearLayout.HORIZONTAL);
        callNoticePill.setGravity(Gravity.CENTER_VERTICAL);
        callNoticePill.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(7), AndroidUtilities.dp(14), AndroidUtilities.dp(7));
        callNoticePill.setBackground(ColgramUiKit.makeRoundedBg(0x40000000, 18f, 0x22FFFFFF, 0.8f));
        callNoticePill.setVisibility(View.GONE);
        final ImageView callNoticeIcon = new ImageView(act);
        callNoticeIcon.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        callNoticePill.addView(callNoticeIcon, LayoutHelper.createLinear(18, 18, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
        final TextView callNoticeText = new TextView(act);
        callNoticeText.setTextColor(Color.WHITE);
        callNoticeText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        callNoticePill.addView(callNoticeText, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(callNoticePill, LayoutHelper.createFrame(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 16, 0, 16, 134));

        // Layer 4: Bottom Telegram VoIP 4-button glass control row (Динамик / Видео / Микрофон / Завершить)
        final VoIPButtonsLayout buttonsLayout = new VoIPButtonsLayout(act);
        buttonsLayout.setChildSize(74);

        final VoIPToggleButton speakerBtn = new VoIPToggleButton(act, 56f) {
            @Override
            protected void dispatchSetPressed(boolean pressed) {
                super.dispatchSetPressed(pressed);
                setPressedBtn(pressed);
            }
        };
        final VoIPToggleButton videoBtn = new VoIPToggleButton(act, 56f) {
            @Override
            protected void dispatchSetPressed(boolean pressed) {
                super.dispatchSetPressed(pressed);
                setPressedBtn(pressed);
            }
        };
        final VoIPToggleButton muteBtn = new VoIPToggleButton(act, 56f) {
            @Override
            protected void dispatchSetPressed(boolean pressed) {
                super.dispatchSetPressed(pressed);
                setPressedBtn(pressed);
            }
        };
        final VoIPToggleButton endCallBtn = new VoIPToggleButton(act, 56f) {
            @Override
            protected void dispatchSetPressed(boolean pressed) {
                super.dispatchSetPressed(pressed);
                setPressedBtn(pressed);
            }
        };
        buttonsLayout.addView(speakerBtn);
        buttonsLayout.addView(videoBtn);
        buttonsLayout.addView(muteBtn);
        buttonsLayout.addView(endCallBtn);
        root.addView(buttonsLayout, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.BOTTOM, 10, 0, 10, 28));

        // Layer 5: Incoming call Accept / Decline controls (real Telegram AcceptDeclineView)
        final AcceptDeclineView acceptDeclineView = new AcceptDeclineView(act);
        acceptDeclineView.setVisibility(View.GONE);
        int acceptMarginH = AndroidUtilities.isTablet() ? 96 : 24;
        root.addView(acceptDeclineView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, 186, Gravity.BOTTOM, acceptMarginH, 0, acceptMarginH, 10));

        // Fullscreen edge-to-edge Dialog
        final Dialog dialog = new Dialog(act, R.style.TransparentDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Window win = dialog.getWindow();
        if (win != null) {
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            win.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR);
            win.setStatusBarColor(Color.TRANSPARENT);
            win.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WindowManager.LayoutParams lp = win.getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                win.setAttributes(lp);
            }
            win.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            AndroidUtilities.setLightStatusBar(win, false);
            AndroidUtilities.setLightNavigationBar(dialog, false);
        }

        final Runnable applyCallInsets = () -> {
            int topIn = insetsBox[0];
            int botIn = insetsBox[1];
            ((FrameLayout.LayoutParams) backIcon.getLayoutParams()).topMargin = topIn;
            ((FrameLayout.LayoutParams) callOptionsBtn.getLayoutParams()).topMargin = topIn;
            ((FrameLayout.LayoutParams) topBrandLabel.getLayoutParams()).topMargin = topIn + AndroidUtilities.dp(10);
            ((FrameLayout.LayoutParams) emojiLayout.getLayoutParams()).topMargin = topIn + AndroidUtilities.dp(32);
            ((FrameLayout.LayoutParams) hideEmojiLayout.getLayoutParams()).topMargin = topIn;
            ((FrameLayout.LayoutParams) emojiRationalLayout.getLayoutParams()).topMargin = topIn + AndroidUtilities.dp(114);
            ((FrameLayout.LayoutParams) avatarWaves.getLayoutParams()).topMargin = topIn + AndroidUtilities.dp(92);
            ((FrameLayout.LayoutParams) statusLayout.getLayoutParams()).topMargin = topIn + AndroidUtilities.dp(296);
            ((FrameLayout.LayoutParams) buttonsLayout.getLayoutParams()).bottomMargin = botIn + AndroidUtilities.dp(28);
            ((FrameLayout.LayoutParams) acceptDeclineView.getLayoutParams()).bottomMargin = botIn + AndroidUtilities.dp(10);
            ((FrameLayout.LayoutParams) callNoticePill.getLayoutParams()).bottomMargin = botIn + AndroidUtilities.dp(134);
            root.requestLayout();
        };

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            insetsBox[0] = Math.max(0, sys.top);
            insetsBox[1] = Math.max(0, sys.bottom);
            applyCallInsets.run();
            return WindowInsetsCompat.CONSUMED;
        });
        applyCallInsets.run();

        final int glassIdleBg = 0x38FFFFFF;
        final int activeBtnBg = 0xFFFFFFFF;
        final int activeIconInk = 0xFF141C24;
        final int endCallRed = 0xFFF01D2C;

        final Runnable refreshCallNotice = () -> {
            if (micMuted[0]) {
                callNoticeIcon.setImageResource(R.drawable.calls_mute_mini);
                callNoticeText.setText(LocaleController.getString(R.string.VoipMyMicrophoneState));
                callNoticePill.setVisibility(View.VISIBLE);
            } else if (videoOn[0]) {
                callNoticeIcon.setImageResource(R.drawable.calls_camera_mini);
                callNoticeText.setText("Камера включена");
                callNoticePill.setVisibility(View.VISIBLE);
            } else {
                callNoticePill.setVisibility(View.GONE);
            }
        };

        final Runnable refreshButtons = () -> {
            speakerBtn.setData(
                    R.drawable.calls_speaker,
                    speakerOn[0] ? activeIconInk : Color.WHITE,
                    speakerOn[0] ? activeBtnBg : glassIdleBg,
                    LocaleController.getString(R.string.VoipSpeaker),
                    false,
                    true);
            videoBtn.setData(
                    R.drawable.calls_video,
                    videoOn[0] ? activeIconInk : Color.WHITE,
                    videoOn[0] ? activeBtnBg : glassIdleBg,
                    videoOn[0] ? LocaleController.getString(R.string.VoipStopVideo) : LocaleController.getString(R.string.VoipStartVideo),
                    !videoOn[0],
                    true);
            muteBtn.setData(
                    R.drawable.calls_unmute,
                    micMuted[0] ? activeIconInk : Color.WHITE,
                    micMuted[0] ? activeBtnBg : glassIdleBg,
                    micMuted[0] ? LocaleController.getString(R.string.VoipUnmute) : LocaleController.getString(R.string.VoipMute),
                    micMuted[0],
                    true);
            endCallBtn.setData(
                    R.drawable.calls_decline,
                    Color.WHITE,
                    endCallRed,
                    LocaleController.getString(R.string.VoipEndCall2),
                    false,
                    false);
            topBrandLabel.setText(videoOn[0] ? "Видеозвонок Telegram" : "Telegram");
            avatarWaves.setMute(micMuted[0] || !connected[0], false);
            refreshCallNotice.run();
        };

        // Initial non-animated setup for crisp frame-0 appearance
        speakerBtn.setData(R.drawable.calls_speaker, speakerOn[0] ? activeIconInk : Color.WHITE,
                speakerOn[0] ? activeBtnBg : glassIdleBg, LocaleController.getString(R.string.VoipSpeaker), false, false);
        videoBtn.setData(R.drawable.calls_video, videoOn[0] ? activeIconInk : Color.WHITE,
                videoOn[0] ? activeBtnBg : glassIdleBg,
                videoOn[0] ? LocaleController.getString(R.string.VoipStopVideo) : LocaleController.getString(R.string.VoipStartVideo),
                !videoOn[0], false);
        muteBtn.setData(R.drawable.calls_unmute, Color.WHITE, glassIdleBg,
                LocaleController.getString(R.string.VoipMute), false, false);
        endCallBtn.setData(R.drawable.calls_decline, Color.WHITE, endCallRed,
                LocaleController.getString(R.string.VoipEndCall2), false, false);

        final Runnable[] progressionHolder = new Runnable[1];
        final Runnable[] tickerHolder = new Runnable[1];
        final Runnable[] wavePulseHolder = new Runnable[1];
        final int[] waveStep = new int[]{0};

        final Runnable cancelAllCallRunnables = () -> {
            if (progressionHolder[0] != null) {
                AndroidUtilities.cancelRunOnUIThread(progressionHolder[0]);
                progressionHolder[0] = null;
            }
            if (tickerHolder[0] != null) {
                AndroidUtilities.cancelRunOnUIThread(tickerHolder[0]);
            }
            if (wavePulseHolder[0] != null) {
                AndroidUtilities.cancelRunOnUIThread(wavePulseHolder[0]);
            }
        };

        final Runnable setStatusAnimatedText = () -> {
            String base;
            boolean ellipsis;
            if (callStage[0] == ColgramFakeChatStore.VOIP_STAGE_INCOMING) {
                base = LocaleController.getString(videoOn[0] ? R.string.VoipInVideoCallBranding : R.string.VoipInCallBranding);
                ellipsis = false;
            } else if (callStage[0] == ColgramFakeChatStore.VOIP_STAGE_CONNECTING) {
                base = LocaleController.getString(R.string.VoipConnecting);
                ellipsis = true;
            } else if (callStage[0] == ColgramFakeChatStore.VOIP_STAGE_EXCHANGING_KEYS) {
                base = LocaleController.getString(R.string.VoipExchangingKeys);
                ellipsis = true;
            } else {
                base = LocaleController.getString(R.string.VoipRinging);
                ellipsis = true;
            }
            if (ellipsis) {
                SpannableStringBuilder ssb = new SpannableStringBuilder(base);
                SpannableString ell = new SpannableString(".");
                ell.setSpan(new VoIPEllipsizeSpan(stateTextView), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ssb.append(ell);
                stateTextView.setText(ssb);
            } else {
                stateTextView.setText(base);
            }
            stateTextView.setVisibility(View.VISIBLE);
            timerView.setVisibility(View.GONE);
        };

        final Runnable computeAndApplySignal = () -> {
            timerView.setSignalBarCount(signalBars[0]);
            if (connected[0]) {
                if (signalBars[0] <= 1) {
                    gradientLayout.showToBadConnection();
                    weakNetworkPill.setVisibility(View.VISIBLE);
                } else {
                    gradientLayout.hideBadConnection();
                    weakNetworkPill.setVisibility(View.GONE);
                }
            } else {
                weakNetworkPill.setVisibility(View.GONE);
            }
        };

        tickerHolder[0] = () -> {
            if (callClosed[0] || destroyed || !dialog.isShowing() || !connected[0]) return;
            int elapsed = startOffsetSec[0] + Math.max(0, (int) ((SystemClock.elapsedRealtime() - connectedAtMs[0]) / 1000L));
            timerView.setElapsedSeconds(elapsed);
            AndroidUtilities.runOnUIThread(tickerHolder[0], 300);
        };

        wavePulseHolder[0] = () -> {
            if (callClosed[0] || destroyed || !dialog.isShowing() || !connected[0]) return;
            if (!micMuted[0]) {
                int s = (waveStep[0]++) % 6;
                double amp = (s == 1 || s == 4) ? 28.0 : ((s == 2) ? 44.0 : 12.0);
                avatarWaves.setAmplitude(amp);
            }
            AndroidUtilities.runOnUIThread(wavePulseHolder[0], 420);
        };

        final Runnable toggleEmojiPopover = () -> {
            boolean next = !emojiExpanded[0];
            emojiExpanded[0] = next;
            if (next) {
                avatarWaves.animate().alpha(0f).scaleX(0.2f).scaleY(0.2f).translationY(AndroidUtilities.dp(40)).setDuration(220).start();
                hideEmojiLayout.setVisibility(View.VISIBLE);
                hideEmojiLayout.setAlpha(0f);
                hideEmojiLayout.animate().alpha(1f).setDuration(220).start();
                topBrandLabel.animate().alpha(0f).setDuration(160).start();
                emojiLayout.animate().scaleX(1.62f).scaleY(1.62f).translationY(AndroidUtilities.dp(100)).setDuration(320).setInterpolator(CubicBezierInterpolator.DEFAULT).start();
                emojiRationalLayout.setVisibility(View.VISIBLE);
                emojiRationalLayout.setAlpha(0f);
                emojiRationalLayout.setScaleX(0.8f);
                emojiRationalLayout.setScaleY(0.8f);
                emojiRationalLayout.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(CubicBezierInterpolator.DEFAULT).start();
            } else {
                avatarWaves.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(240).start();
                hideEmojiLayout.animate().alpha(0f).setDuration(180).setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (!emojiExpanded[0]) hideEmojiLayout.setVisibility(View.GONE);
                    }
                }).start();
                topBrandLabel.animate().alpha(1f).setDuration(200).start();
                emojiLayout.animate().scaleX(1f).scaleY(1f).translationY(0f).setDuration(260).setInterpolator(CubicBezierInterpolator.DEFAULT).start();
                emojiRationalLayout.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(220).setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (!emojiExpanded[0]) emojiRationalLayout.setVisibility(View.GONE);
                    }
                }).start();
            }
        };

        final Runnable enterConnectedState = () -> {
            if (callClosed[0] || destroyed) return;
            connected[0] = true;
            callStage[0] = ColgramFakeChatStore.VOIP_STAGE_CONNECTED;
            connectedAtMs[0] = SystemClock.elapsedRealtime();
            acceptDeclineView.stopAnimations();
            acceptDeclineView.setVisibility(View.GONE);
            buttonsLayout.setVisibility(View.VISIBLE);
            buttonsLayout.setAlpha(1f);

            int cx = Math.max(AndroidUtilities.dp(120), root.getMeasuredWidth() / 2);
            int cy = insetsBox[0] + AndroidUtilities.dp(190);
            gradientLayout.switchToCallConnected(cx, cy, true);
            avatarWaves.onConnected();
            avatarWaves.setShowWaves(true);
            avatarWaves.setMute(micMuted[0], false);

            emojiLayout.setVisibility(View.VISIBLE);
            emojiLayout.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start();

            stateTextView.setVisibility(View.GONE);
            timerView.setVisibility(View.VISIBLE);
            timerView.setElapsedSeconds(startOffsetSec[0]);
            computeAndApplySignal.run();
            refreshButtons.run();

            AndroidUtilities.cancelRunOnUIThread(tickerHolder[0]);
            AndroidUtilities.runOnUIThread(tickerHolder[0], 300);
            AndroidUtilities.cancelRunOnUIThread(wavePulseHolder[0]);
            AndroidUtilities.runOnUIThread(wavePulseHolder[0], 350);
        };

        final Runnable[] applyCallModeHolder = new Runnable[1];
        applyCallModeHolder[0] = () -> {
            cancelAllCallRunnables.run();
            if (emojiExpanded[0]) {
                toggleEmojiPopover.run();
            }
            if (callMode[0] == ColgramFakeChatStore.VOIP_MODE_ACTIVE) {
                enterConnectedState.run();
            } else if (callMode[0] == ColgramFakeChatStore.VOIP_MODE_INCOMING) {
                connected[0] = false;
                callStage[0] = ColgramFakeChatStore.VOIP_STAGE_INCOMING;
                gradientLayout.switchToCalling();
                avatarWaves.setShowWaves(true);
                avatarWaves.setMute(true, false);
                emojiLayout.setAlpha(0f);
                emojiLayout.setVisibility(View.INVISIBLE);
                buttonsLayout.setVisibility(View.GONE);
                callNoticePill.setVisibility(View.GONE);
                acceptDeclineView.stopAnimations();
                acceptDeclineView.setVisibility(View.VISIBLE);
                acceptDeclineView.setAlpha(1f);
                acceptDeclineView.setTranslationY(0f);
                acceptDeclineView.setRetryMod(false);
                setStatusAnimatedText.run();
                computeAndApplySignal.run();
            } else {
                // Outgoing live progression: Вызов... -> Соединение... -> Обмен ключами... -> Active timer
                connected[0] = false;
                callStage[0] = ColgramFakeChatStore.VOIP_STAGE_RINGING;
                gradientLayout.switchToCalling();
                avatarWaves.setShowWaves(true);
                avatarWaves.setMute(true, false);
                acceptDeclineView.stopAnimations();
                acceptDeclineView.setVisibility(View.GONE);
                buttonsLayout.setVisibility(View.VISIBLE);
                buttonsLayout.setAlpha(1f);
                emojiLayout.setVisibility(View.VISIBLE);
                emojiLayout.setAlpha(0.75f);
                setStatusAnimatedText.run();
                computeAndApplySignal.run();
                refreshButtons.run();

                progressionHolder[0] = () -> {
                    if (callClosed[0] || destroyed || !dialog.isShowing() || callMode[0] != ColgramFakeChatStore.VOIP_MODE_OUTGOING) return;
                    callStage[0] = ColgramFakeChatStore.VOIP_STAGE_CONNECTING;
                    setStatusAnimatedText.run();
                    progressionHolder[0] = () -> {
                        if (callClosed[0] || destroyed || !dialog.isShowing() || callMode[0] != ColgramFakeChatStore.VOIP_MODE_OUTGOING) return;
                        callStage[0] = ColgramFakeChatStore.VOIP_STAGE_EXCHANGING_KEYS;
                        setStatusAnimatedText.run();
                        emojiLayout.animate().alpha(1f).setDuration(240).start();
                        progressionHolder[0] = () -> {
                            if (callClosed[0] || destroyed || !dialog.isShowing() || callMode[0] != ColgramFakeChatStore.VOIP_MODE_OUTGOING) return;
                            enterConnectedState.run();
                        };
                        AndroidUtilities.runOnUIThread(progressionHolder[0], 1100);
                    };
                    AndroidUtilities.runOnUIThread(progressionHolder[0], 1300);
                };
                AndroidUtilities.runOnUIThread(progressionHolder[0], 1500);
            }
        };

        final Runnable openCustomizeEmojis = () -> {
            String cur = keyEmojis[0] + " " + keyEmojis[1] + " " + keyEmojis[2] + " " + keyEmojis[3];
            ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_secret,
                    "4 эмодзи шифрования",
                    "Введите 4 эмодзи для проверки сквозного шифрования звонка.",
                    "\uD83E\uDD8A \uD83D\uDE80 \uD83D\uDC8E \u26A1",
                    cur,
                    InputType.TYPE_CLASS_TEXT, false, false, true, "Применить",
                    val -> {
                        String[] parsed = ColgramFakeChatStore.parseVoipKeyEmojis(val);
                        for (int i = 0; i < 4; i++) {
                            keyEmojis[i] = parsed[i];
                            emojiKeyViews[i].setText(Emoji.replaceEmoji(
                                    keyEmojis[i], emojiKeyViews[i].getPaint().getFontMetricsInt(), false));
                        }
                    }, null, null);
        };

        final Runnable openCallDirectorSheet = () -> {
            List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
            items.add(ColgramUiKit.ChoiceItem.of("Режим: Исходящий звонок", "Вызов → Соединение → Обмен ключами → таймер", R.drawable.msg_calls));
            items.add(ColgramUiKit.ChoiceItem.of("Режим: Входящий звонок", "Показать кнопки «Ответить» и «Отклонить»", R.drawable.msg_callback));
            items.add(ColgramUiKit.ChoiceItem.of("Режим: Активный разговор", "Сразу подключить и запустить таймер", R.drawable.msg_online));
            items.add(ColgramUiKit.ChoiceItem.of("Начальное время таймера", "Сейчас: " + ColgramFakeChatStore.formatVoipTimer(startOffsetSec[0]), R.drawable.msg_calendar2));
            items.add(ColgramUiKit.ChoiceItem.of("Качество связи", "Полосок сигнала: " + signalBars[0] + " из 4", R.drawable.msg_info));
            items.add(ColgramUiKit.ChoiceItem.of("Изменить 4 эмодзи шифрования", keyEmojis[0] + " " + keyEmojis[1] + " " + keyEmojis[2] + " " + keyEmojis[3], R.drawable.msg_secret));
            items.add(ColgramUiKit.ChoiceItem.of(
                    hideDirectorIcon[0] ? "Показать кнопку ⋮ сверху" : "Скрыть кнопку ⋮ (для скриншота)",
                    "Настройки всегда доступны по удержанию имени",
                    R.drawable.msg_edit));
            ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_calls,
                    "Настройки экрана звонка", null, items, idx -> {
                        if (idx == 0) {
                            callMode[0] = ColgramFakeChatStore.VOIP_MODE_OUTGOING;
                            applyCallModeHolder[0].run();
                        } else if (idx == 1) {
                            callMode[0] = ColgramFakeChatStore.VOIP_MODE_INCOMING;
                            applyCallModeHolder[0].run();
                        } else if (idx == 2) {
                            callMode[0] = ColgramFakeChatStore.VOIP_MODE_ACTIVE;
                            applyCallModeHolder[0].run();
                        } else if (idx == 3) {
                            ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_calendar2,
                                    "Начальное время таймера",
                                    "Укажите секунды или формат ММ:СС / Ч:ММ:СС (например: 05:24).",
                                    "05:24",
                                    ColgramFakeChatStore.formatVoipTimer(startOffsetSec[0]),
                                    InputType.TYPE_CLASS_TEXT, false, false, true, "Установить",
                                    val -> {
                                        startOffsetSec[0] = ColgramFakeChatStore.parseVoipStartDurationSec(val);
                                        callMode[0] = ColgramFakeChatStore.VOIP_MODE_ACTIVE;
                                        applyCallModeHolder[0].run();
                                    }, null, null);
                        } else if (idx == 4) {
                            CharSequence[] barsLabels = new CharSequence[]{"4 полоски (Отлично)", "3 полоски (Хорошо)", "2 полоски (Средне)", "1 полоска (Слабый сигнал)"};
                            int curIdx = Math.max(0, Math.min(3, 4 - signalBars[0]));
                            ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_info,
                                    "Индикатор сигнала", null, barsLabels, curIdx, bIdx -> {
                                        signalBars[0] = ColgramFakeChatStore.clampVoipSignalBars(4 - bIdx);
                                        computeAndApplySignal.run();
                                    });
                        } else if (idx == 5) {
                            openCustomizeEmojis.run();
                        } else if (idx == 6) {
                            hideDirectorIcon[0] = !hideDirectorIcon[0];
                            callOptionsBtn.setVisibility(hideDirectorIcon[0] ? View.GONE : View.VISIBLE);
                        }
                    });
        };

        emojiLayout.setOnClickListener(v -> toggleEmojiPopover.run());
        hideEmojiLayout.setOnClickListener(v -> {
            if (emojiExpanded[0]) toggleEmojiPopover.run();
        });
        editEmojiKeyBtn.setOnClickListener(v -> openCustomizeEmojis.run());
        callOptionsBtn.setOnClickListener(v -> openCallDirectorSheet.run());
        callingUserTitle.setOnLongClickListener(v -> {
            openCallDirectorSheet.run();
            return true;
        });
        avatarWaves.setOnLongClickListener(v -> {
            openCallDirectorSheet.run();
            return true;
        });

        final Runnable closeAndLogCall = () -> {
            if (callClosed[0]) return;
            callClosed[0] = true;
            cancelAllCallRunnables.run();
            acceptDeclineView.stopAnimations();
            int elapsed = connected[0]
                    ? Math.max(1, startOffsetSec[0] + (int) ((SystemClock.elapsedRealtime() - connectedAtMs[0]) / 1000L))
                    : 0;
            boolean wasIncoming = callMode[0] == ColgramFakeChatStore.VOIP_MODE_INCOMING;
            try { dialog.dismiss(); } catch (Throwable ignored) {}
            if (elapsed > 0) {
                insertServiceEvent(
                        ColgramFakeChatStore.KIND_SERVICE_CALL,
                        wasIncoming ? ColgramFakeChatStore.SERVICE_CALL_INCOMING : ColgramFakeChatStore.SERVICE_CALL_OUTGOING,
                        !wasIncoming, "", elapsed, 0L);
            }
        };

        backIcon.setOnClickListener(v -> {
            if (emojiExpanded[0]) {
                toggleEmojiPopover.run();
            } else {
                callClosed[0] = true;
                cancelAllCallRunnables.run();
                acceptDeclineView.stopAnimations();
                try { dialog.dismiss(); } catch (Throwable ignored) {}
            }
        });

        speakerBtn.setOnClickListener(v -> {
            speakerOn[0] = !speakerOn[0];
            refreshButtons.run();
        });
        videoBtn.setOnClickListener(v -> {
            videoOn[0] = !videoOn[0];
            refreshButtons.run();
        });
        muteBtn.setOnClickListener(v -> {
            micMuted[0] = !micMuted[0];
            refreshButtons.run();
        });
        endCallBtn.setOnClickListener(v -> closeAndLogCall.run());

        acceptDeclineView.setListener(new AcceptDeclineView.Listener() {
            @Override
            public void onAccept() {
                callStage[0] = ColgramFakeChatStore.VOIP_STAGE_EXCHANGING_KEYS;
                acceptDeclineView.stopAnimations();
                acceptDeclineView.setVisibility(View.GONE);
                buttonsLayout.setVisibility(View.VISIBLE);
                setStatusAnimatedText.run();
                progressionHolder[0] = () -> {
                    if (!callClosed[0] && !destroyed && dialog.isShowing()) {
                        enterConnectedState.run();
                    }
                };
                AndroidUtilities.runOnUIThread(progressionHolder[0], 850);
            }

            @Override
            public void onDecline() {
                callClosed[0] = true;
                cancelAllCallRunnables.run();
                acceptDeclineView.stopAnimations();
                try { dialog.dismiss(); } catch (Throwable ignored) {}
            }
        });

        final android.content.DialogInterface.OnDismissListener dismissListener = d -> {
            callClosed[0] = true;
            cancelAllCallRunnables.run();
            acceptDeclineView.stopAnimations();
            gradientLayout.pause();
            if (activeFakeCallDialog == dialog) {
                activeFakeCallDialog = null;
            }
        };

        // Staggered Telegram entrance animation on bottom glass buttons
        View[] animBtns = new View[]{speakerBtn, videoBtn, muteBtn, endCallBtn};
        for (int i = 0; i < animBtns.length; i++) {
            View b = animBtns[i];
            b.setTranslationY(AndroidUtilities.dp(72));
            b.setScaleX(0.4f);
            b.setScaleY(0.4f);
            b.setAlpha(0f);
            b.animate()
                    .setStartDelay(80L + i * 24L)
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(240L)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .start();
        }

        applyCallModeHolder[0].run();
        activeFakeCallDialog = dialog;
        try {
            Dialog shown = showDialog(dialog, false, dismissListener);
            if (shown == null) {
                callClosed[0] = true;
                cancelAllCallRunnables.run();
                acceptDeclineView.stopAnimations();
                gradientLayout.pause();
                if (activeFakeCallDialog == dialog) {
                    activeFakeCallDialog = null;
                }
            }
        } catch (Throwable err) {
            FileLog.e(err);
            callClosed[0] = true;
            cancelAllCallRunnables.run();
            acceptDeclineView.stopAnimations();
            gradientLayout.pause();
            if (activeFakeCallDialog == dialog) {
                activeFakeCallDialog = null;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Sending & Editing Messages (Text, Rich Entities, Media, Voice, Stickers/GIFs)
    // -------------------------------------------------------------------------

    private void handleSendButtonClick() {
        if (editText == null || thread == null) return;
        CharSequence stripped = QuoteSpan.stripNewlineHacks(editText.getTextToUse());
        SpannableStringBuilder copy = stripped == null
                ? new SpannableStringBuilder()
                : new SpannableStringBuilder(stripped);
        CharSequence[] box = new CharSequence[]{copy};
        ArrayList<TLRPC.MessageEntity> tlEntities =
                MediaDataController.getInstance(currentAccount).getEntities(box, true);
        String finalText = box[0] == null ? "" : box[0].toString();
        if (TextUtils.isEmpty(finalText.trim())) {
            return;
        }
        List<ColgramFakeChatStore.FakeEntity> fakeEntities = fromTlMessageEntities(tlEntities, finalText.length());

        if (editingMessage != null) {
            ColgramFakeChatStore.FakeMessage updated = editingMessage.copy();
            updated.text = finalText;
            updated.setEntities(fakeEntities);
            updated.editDateSec = (int) (System.currentTimeMillis() / 1000L);
            clearComposerInput();
            clearReplyOrEditState();
            updateMessageAsync(updated);
            return;
        }

        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = thread.id;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.text = finalText;
        msg.setEntities(fakeEntities);
        msg.dateSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        if (!TextUtils.isEmpty(pendingForwardName) || pendingForwardUserId > 0L) {
            msg.fwdFromName = pendingForwardName;
            msg.fwdFromUserId = pendingForwardUserId;
            pendingForwardName = "";
            pendingForwardUserId = 0L;
        }
        msg.readState = ColgramFakeChatStore.READ_READ;
        applyReplyMetadata(msg, replyingToMessage, pendingReplyQuoteText);
        applyActiveSenderAndViews(msg);

        clearComposerInput();
        clearReplyOrEditState();
        insertMessageAsync(msg, true);
    }

    public void sendCustomEmojiDirect(TLRPC.Document emoji) {
        if (destroyed || emoji == null || thread == null || emoji.id == 0L) return;
        AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).putDocument(emoji);
        String alt = MessageObject.findAnimatedEmojiEmoticon(emoji, "\uD83D\uDE00");
        if (TextUtils.isEmpty(alt)) {
            alt = "\uD83D\uDE00";
        }
        List<ColgramFakeChatStore.FakeEntity> fakeEntities = new ArrayList<>(1);
        fakeEntities.add(ColgramFakeChatStore.FakeEntity.customEmoji(0, alt.length(), emoji.id));

        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = thread.id;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.text = alt;
        msg.setEntities(fakeEntities);
        msg.dateSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        if (!TextUtils.isEmpty(pendingForwardName) || pendingForwardUserId > 0L) {
            msg.fwdFromName = pendingForwardName;
            msg.fwdFromUserId = pendingForwardUserId;
            pendingForwardName = "";
            pendingForwardUserId = 0L;
        }
        msg.readState = ColgramFakeChatStore.READ_READ;
        applyReplyMetadata(msg, replyingToMessage, pendingReplyQuoteText);
        applyActiveSenderAndViews(msg);

        clearReplyOrEditState();
        insertMessageAsync(msg, true);
    }

    private String resolveReplyAuthorTitle(ColgramFakeChatStore.FakeMessage target) {
        if (target == null) return resolvePeerDisplayName();
        if (target.isOut) return resolveSelfDisplayName();
        if (thread != null && thread.isGroup() && !TextUtils.isEmpty(target.senderName)) {
            return target.senderName;
        }
        return resolvePeerDisplayName();
    }

    private static String resolveLocalReplyThumbPath(ColgramFakeChatStore.FakeMessage target) {
        if (target == null) return "";
        if (ColgramFakeChatStore.MEDIA_PHOTO.equals(target.mediaType)) {
            String p = !TextUtils.isEmpty(target.thumbPath) ? target.thumbPath : target.mediaPath;
            return (!TextUtils.isEmpty(p) && new File(p).isFile()) ? p : "";
        }
        if (ColgramFakeChatStore.MEDIA_VIDEO.equals(target.mediaType)) {
            String p = target.thumbPath;
            return (!TextUtils.isEmpty(p) && new File(p).isFile()) ? p : "";
        }
        return "";
    }

    private void applyReplyMetadata(ColgramFakeChatStore.FakeMessage msg,
                                    ColgramFakeChatStore.FakeMessage target,
                                    String quoteText) {
        if (msg == null || target == null || target.id <= 0L) return;
        msg.replyToMsgId = target.id;
        msg.setReplyDeletedFallbackName(resolveReplyAuthorTitle(target));
        if (!TextUtils.isEmpty(quoteText)) {
            msg.setReplyQuoteText(quoteText);
        }
    }

    private void applyActiveSenderAndViews(ColgramFakeChatStore.FakeMessage msg) {
        if (msg == null || thread == null) return;
        if (!msg.isOut && thread.isGroup()) {
            msg.senderUserId = activeGroupSenderUserId;
            msg.senderName = !TextUtils.isEmpty(activeGroupSenderName)
                    ? activeGroupSenderName
                    : resolvePeerDisplayName();
        }
        if (thread.isChannel()) {
            msg.viewsCount = Math.max(1, thread.memberCount > 0 ? Math.max(12, thread.memberCount / 3) : 124);
        }
    }

    private void populateFakeMessageFromDocument(ColgramFakeChatStore.FakeMessage msg,
                                                 TLRPC.Document doc,
                                                 String mediaType,
                                                 String localMediaPath) {
        if (msg == null || doc == null) return;
        int w = 0;
        int h = 0;
        int dur = 0;
        String alt = "";
        if (doc.attributes != null) {
            for (int i = 0; i < doc.attributes.size(); i++) {
                TLRPC.DocumentAttribute attr = doc.attributes.get(i);
                if (attr instanceof TLRPC.TL_documentAttributeImageSize) {
                    if (w <= 0) w = attr.w;
                    if (h <= 0) h = attr.h;
                } else if (attr instanceof TLRPC.TL_documentAttributeVideo) {
                    if (attr.w > 0) w = attr.w;
                    if (attr.h > 0) h = attr.h;
                    if (attr.duration > 0) dur = Math.max(1, (int) Math.round(attr.duration));
                } else if (attr instanceof TLRPC.TL_documentAttributeSticker) {
                    if (!TextUtils.isEmpty(attr.alt)) {
                        alt = attr.alt;
                    }
                }
            }
        }
        if (TextUtils.isEmpty(alt) && ColgramFakeChatStore.MEDIA_STICKER.equals(mediaType)) {
            String found = MessageObject.findAnimatedEmojiEmoticon(doc, "");
            if (!TextUtils.isEmpty(found)) {
                alt = found;
            }
        }
        int sz = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, doc.size));
        msg.applyDocumentMetadata(
                mediaType,
                doc.id,
                doc.access_hash,
                doc.file_reference,
                doc.dc_id,
                doc.mime_type,
                w,
                h,
                dur,
                sz,
                alt,
                localMediaPath);
    }

    private void sendSerializedDocumentMessage(TLRPC.Document doc, String mediaType) {
        if (doc == null || thread == null) return;
        byte[] blob = null;
        SerializedData sd = null;
        try {
            sd = new SerializedData();
            doc.serializeToStream(sd);
            blob = sd.toByteArray();
        } catch (Throwable err) {
            FileLog.e(err);
        } finally {
            if (sd != null) {
                try { sd.cleanup(); } catch (Throwable ignored) {}
            }
        }

        final String resolvedType = ColgramFakeChatStore.MEDIA_GIF.equals(mediaType)
                ? ColgramFakeChatStore.MEDIA_GIF
                : ColgramFakeChatStore.MEDIA_STICKER;
        final ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = thread.id;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.mediaType = resolvedType;
        msg.tlDocBlob = (blob != null && blob.length > 0) ? blob : null;
        populateFakeMessageFromDocument(msg, doc, resolvedType, "");
        msg.dateSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        msg.readState = ColgramFakeChatStore.READ_READ;
        applyReplyMetadata(msg, replyingToMessage, pendingReplyQuoteText);
        applyActiveSenderAndViews(msg);
        clearReplyOrEditState();

        final Context ctx = ApplicationLoader.applicationContext;
        final long tid = thread.id;
        final int acc = currentAccount;
        if (ctx != null && !destroyed && !ioExec.isShutdown()) {
            safeRunIo(() -> {
                try {
                    FileLoader fl = FileLoader.getInstance(acc);
                    File cached = fl.getPathToAttach(doc, false);
                    if (cached == null || !cached.isFile() || cached.length() == 0L) {
                        cached = fl.getPathToAttach(doc, true);
                    }
                    if (cached != null && cached.isFile() && cached.length() > 0L) {
                        String prefix = ColgramFakeChatStore.MEDIA_GIF.equals(resolvedType) ? "gif" : "sticker";
                        String copied = ColgramFakeChatStore.copyFileToThreadMedia(ctx, tid, cached, prefix);
                        if (!TextUtils.isEmpty(copied)) {
                            msg.mediaPath = copied;
                        }
                    }
                } catch (Throwable ignored) {}
                ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed || inserted == null) return;
                    storedMessages.add(inserted);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(inserted.isOut);
                });
            });
        } else {
            insertMessageAsync(msg, true);
        }
    }

    private void handlePickedGifObject(Object gif) {
        if (destroyed || gif == null || thread == null) return;
        if (gif instanceof TLRPC.Document) {
            sendSerializedDocumentMessage((TLRPC.Document) gif, ColgramFakeChatStore.MEDIA_GIF);
            return;
        }
        if (gif instanceof TLRPC.BotInlineResult) {
            TLRPC.BotInlineResult result = (TLRPC.BotInlineResult) gif;
            if (result.document != null) {
                sendSerializedDocumentMessage(result.document, ColgramFakeChatStore.MEDIA_GIF);
                return;
            }
            String downloadUrl = null;
            if (!TextUtils.isEmpty(result.url)) {
                downloadUrl = result.url;
            } else if (result.content != null && !TextUtils.isEmpty(result.content.url)) {
                downloadUrl = result.content.url;
            }
            if (!TextUtils.isEmpty(downloadUrl)) {
                downloadAndSendRemoteGif(downloadUrl);
            }
        }
    }

    private void downloadAndSendRemoteGif(final String gifUrl) {
        final Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null || destroyed || thread == null || TextUtils.isEmpty(gifUrl) || ioExec.isShutdown()) return;
        final long tid = thread.id;
        final ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = tid;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.dateSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        msg.readState = ColgramFakeChatStore.READ_READ;
        applyReplyMetadata(msg, replyingToMessage, pendingReplyQuoteText);
        applyActiveSenderAndViews(msg);
        clearReplyOrEditState();

        safeRunIo(() -> {
            try {
                File dir = ColgramFakeChatStore.getThreadMediaDir(ctx, tid);
                if (dir == null) return;
                File downloaded = ColgramGifSearch.downloadToCache(gifUrl, dir);
                if (downloaded == null || !downloaded.isFile() || downloaded.length() < 64L) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!destroyed) {
                            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось загрузить GIF", true);
                        }
                    });
                    return;
                }
                String lower = downloaded.getName().toLowerCase(Locale.US);
                boolean isMp4 = lower.endsWith(".mp4");
                String mime = isMp4 ? "video/mp4" : "image/gif";
                int w = 320;
                int h = 320;
                int dur = 2;
                if (isMp4) {
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(downloaded.getAbsolutePath());
                        String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                        String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                        String ds = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (ws != null) w = Math.max(1, Integer.parseInt(ws));
                        if (hs != null) h = Math.max(1, Integer.parseInt(hs));
                        if (ds != null) dur = Math.max(1, (int) (Long.parseLong(ds) / 1000L));
                    } catch (Throwable ignored) {
                    } finally {
                        try { mmr.release(); } catch (Throwable ignored) {}
                    }
                } else {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(downloaded.getAbsolutePath(), opts);
                    if (opts.outWidth > 0) w = opts.outWidth;
                    if (opts.outHeight > 0) h = opts.outHeight;
                }
                msg.applyDocumentMetadata(
                        ColgramFakeChatStore.MEDIA_GIF,
                        0L, 0L, null, Integer.MIN_VALUE,
                        mime, w, h, dur,
                        (int) Math.min(Integer.MAX_VALUE, downloaded.length()),
                        "",
                        downloaded.getAbsolutePath());

                ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && inserted != null) {
                        storedMessages.add(inserted);
                        ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                        rebuildDisplayRowsAndRefresh(true);
                        playLocalChatSound(inserted.isOut);
                    }
                });
            } catch (Throwable err) {
                FileLog.e(err);
            }
        });
    }

    private void clearComposerInput() {
        if (editText == null) return;
        suppressWatchers = true;
        try {
            editText.setText("");
            pendingStyleFlags[0] = 0;
            lastSel[0] = 0;
            lastSel[1] = 0;
        } finally {
            suppressWatchers = false;
        }
        updateSendOrMicButtonIcon();
        updateFormatToolbar();
    }

    private void clearReplyOrEditState() {
        replyingToMessage = null;
        pendingReplyQuoteText = "";
        editingMessage = null;
        pendingForwardName = "";
        pendingForwardUserId = 0L;
        if (contextBanner != null) {
            contextBanner.setVisibility(View.GONE);
        }
        if (contextBannerThumb != null) {
            contextBannerThumb.setVisibility(View.GONE);
            contextBannerThumb.clearImage();
        }
        updateSendOrMicButtonIcon();
    }

    private void beginReplyTo(ColgramFakeChatStore.FakeMessage target) {
        beginReplyTo(target, "");
    }

    private void beginReplyTo(ColgramFakeChatStore.FakeMessage target, String quoteText) {
        if (target == null) return;
        editingMessage = null;
        replyingToMessage = target;
        pendingReplyQuoteText = quoteText != null ? quoteText.trim() : "";
        if (contextBanner != null) {
            contextBanner.setVisibility(View.VISIBLE);
            if (contextBannerIcon != null) {
                contextBannerIcon.setImageResource(R.drawable.menu_reply);
            }
            String author = ColgramFakeChatStore.formatCleanReplyAuthor(
                    resolveReplyAuthorTitle(target), resolvePeerDisplayName());
            boolean hasQuote = !TextUtils.isEmpty(pendingReplyQuoteText);
            contextBannerTitle.setText(Emoji.replaceEmoji(
                    author,
                    contextBannerTitle.getPaint() != null ? contextBannerTitle.getPaint().getFontMetricsInt() : null,
                    false));
            String preview = hasQuote ? pendingReplyQuoteText : ColgramFakeChatStore.formatMessagePreview(target);
            contextBannerSub.setText(Emoji.replaceEmoji(
                    preview,
                    contextBannerSub.getPaint() != null ? contextBannerSub.getPaint().getFontMetricsInt() : null,
                    false));
            if (contextBannerThumb != null) {
                String thumbPath = resolveLocalReplyThumbPath(target);
                if (!TextUtils.isEmpty(thumbPath)) {
                    contextBannerThumb.setVisibility(View.VISIBLE);
                    contextBannerThumb.setImage(ImageLocation.getForPath(thumbPath), "40_40", (Drawable) null, null);
                } else {
                    contextBannerThumb.setVisibility(View.GONE);
                    contextBannerThumb.clearImage();
                }
            }
        }
        if (editText != null) {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }
    }

    private void promptReplyQuoteSheet(final ColgramFakeChatStore.FakeMessage target) {
        Activity act = getParentActivity();
        if (act == null || target == null || TextUtils.isEmpty(target.text)) return;
        String initial = !TextUtils.isEmpty(pendingReplyQuoteText)
                ? pendingReplyQuoteText
                : (target.text.length() > 80 ? target.text.substring(0, 80) : target.text);
        ColgramUiKit.showInputSheet(
                act, resourceProvider, R.drawable.menu_reply,
                LocaleController.getString(R.string.Quote),
                "Выделите часть текста сообщения для ответа (оставьте пустым для обычного ответа).",
                "Фрагмент текста…",
                initial,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                false, false, false, "Применить",
                val -> beginReplyTo(target, val == null ? "" : val.trim()),
                null, null);
    }

    private void beginEditMessage(ColgramFakeChatStore.FakeMessage target) {
        if (target == null || editText == null) return;
        replyingToMessage = null;
        pendingReplyQuoteText = "";
        editingMessage = target;
        if (contextBanner != null) {
            contextBanner.setVisibility(View.VISIBLE);
            if (contextBannerIcon != null) {
                contextBannerIcon.setImageResource(R.drawable.msg_edit);
            }
            if (contextBannerThumb != null) {
                contextBannerThumb.setVisibility(View.GONE);
                contextBannerThumb.clearImage();
            }
            contextBannerTitle.setText(LocaleController.getString(R.string.EditMessage));
            contextBannerSub.setText(Emoji.replaceEmoji(
                    ColgramFakeChatStore.formatMessagePreview(target),
                    contextBannerSub.getPaint() != null ? contextBannerSub.getPaint().getFontMetricsInt() : null,
                    false));
        }
        Paint.FontMetricsInt fm = editText.getPaint() != null ? editText.getPaint().getFontMetricsInt() : null;
        SpannableStringBuilder ssb = buildEditableSpannable(target.text, target.getEntities(), fm);
        suppressWatchers = true;
        try {
            editText.setText(ssb);
            editText.setSelection(editText.length());
            lastSel[0] = editText.length();
            lastSel[1] = editText.length();
        } finally {
            suppressWatchers = false;
        }
        editText.updateAnimatedEmoji(true);
        editText.invalidateQuotes(true);
        updateSendOrMicButtonIcon();
        editText.requestFocus();
        AndroidUtilities.showKeyboard(editText);
    }

    private void saveDraftSilently() {
        if (thread == null || editText == null || editingMessage != null) return;
        String draft = editText.getText() == null ? "" : editText.getText().toString();
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null && thread.id > 0L) {
            try {
                ColgramFakeChatStore.updateThreadDraft(ctx, thread.id, draft);
            } catch (Throwable ignored) {}
        }
    }

    // -------------------------------------------------------------------------
    // Native Original Telegram ChatAttachAlert (Gallery + Camera + File + Music — 100% Local)
    // -------------------------------------------------------------------------

    private void openNativeChatAttachAlert() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || destroyed || thread == null) return;
        closeMessageMenu();
        closeEmojiDrawer();

        createNativeChatAttachAlert();
        if (chatAttachAlert == null) return;

        try {
            if (chatAttachAlert.getPhotoLayout() != null) {
                chatAttachAlert.getPhotoLayout().loadGalleryPhotos();
            }
        } catch (Throwable err) {
            FileLog.e(err);
        }
        chatAttachAlert.allowEnterCaption = true;
        chatAttachAlert.allowLivePhotos = true;
        chatAttachAlert.setDialogId(0L);
        chatAttachAlert.setMaxSelectedPhotos(-1, true);
        chatAttachAlert.enableDefaultMode();
        chatAttachAlert.init();
        try {
            if (chatAttachAlert.getCommentView() != null) {
                CharSequence draft = (editText != null && editText.getText() != null) ? editText.getText() : "";
                chatAttachAlert.getCommentView().setText(draft);
            }
        } catch (Throwable ignored) {}
        try {
            showDialog(chatAttachAlert);
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void createNativeChatAttachAlert() {
        final Activity act = getParentActivity();
        if (act == null || chatAttachAlert != null) return;

        chatAttachAlert = new ChatAttachAlert(act, this, false, false, true, resourceProvider) {
            @Override
            public void dismissInternal() {
                if (chatAttachAlert != null && chatAttachAlert.isShowing()) {
                    AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
                }
                super.dismissInternal();
            }

            @Override
            public void onDismissAnimationStart() {
                if (chatAttachAlert != null) {
                    chatAttachAlert.setFocusable(false);
                }
                if (chatAttachAlert != null && chatAttachAlert.isShowing()) {
                    AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
                }
            }
        };
        chatAttachAlert.allowEnterCaption = true;
        chatAttachAlert.allowLivePhotos = true;
        chatAttachAlert.setDialogId(0L);
        chatAttachAlert.setMaxSelectedPhotos(-1, true);

        chatAttachAlert.setDelegate(new ChatAttachAlert.ChatAttachViewDelegate() {
            @Override
            public void didPressedButton(
                    int button, boolean arg, boolean notify, int scheduleDate,
                    int scheduleRepeatPeriod, long effectId, boolean invertMedia,
                    boolean forceDocument, long payStars) {
                if (getParentActivity() == null || chatAttachAlert == null || thread == null) {
                    return;
                }
                if (button == 8 || button == 7
                        || (button == 4 && chatAttachAlert.getPhotoLayout() != null
                                && !chatAttachAlert.getPhotoLayout().getSelectedPhotos().isEmpty())) {
                    final HashMap<Object, Object> selectedPhotos = chatAttachAlert.getPhotoLayout().getSelectedPhotos();
                    final ArrayList<Object> selectedPhotosOrder = chatAttachAlert.getPhotoLayout().getSelectedPhotosOrder();
                    final CharSequence rawComment = chatAttachAlert.getCommentView() != null
                            ? chatAttachAlert.getCommentView().getText() : null;
                    final String fallbackCaption = rawComment != null ? rawComment.toString().trim() : "";
                    final boolean sendAsDoc = (button == 4 || forceDocument);

                    final List<PickedAttachEntry> snapshot = new ArrayList<>();
                    if (selectedPhotos != null && selectedPhotosOrder != null && !selectedPhotos.isEmpty()) {
                        for (int i = 0; i < selectedPhotosOrder.size(); i++) {
                            Object obj = selectedPhotos.get(selectedPhotosOrder.get(i));
                            if (!(obj instanceof MediaController.PhotoEntry)) continue;
                            MediaController.PhotoEntry pe = (MediaController.PhotoEntry) obj;
                            boolean isVideo = pe.isVideo;
                            String srcPath = (!isVideo && !TextUtils.isEmpty(pe.imagePath)) ? pe.imagePath : pe.path;
                            if (TextUtils.isEmpty(srcPath)) continue;
                            String cap = pe.caption != null ? pe.caption.toString().trim() : "";
                            if (cap.isEmpty() && i == 0 && !fallbackCaption.isEmpty()) {
                                cap = fallbackCaption;
                            }
                            List<ColgramFakeChatStore.FakeEntity> ents = fromTlMessageEntities(pe.entities, cap.length());
                            snapshot.add(new PickedAttachEntry(
                                    srcPath, pe.thumbPath, isVideo, sendAsDoc,
                                    pe.width, pe.height, pe.duration, cap, ents));
                            try { pe.reset(); } catch (Throwable ignored) {}
                        }
                    }

                    if (button != 8) {
                        chatAttachAlert.dismiss(true);
                    }
                    if (!snapshot.isEmpty()) {
                        if (!fallbackCaption.isEmpty() && editText != null && editText.getText() != null
                                && fallbackCaption.equals(editText.getText().toString().trim())) {
                            clearComposerInput();
                        }
                        importPickedAttachEntries(snapshot);
                    }
                    return;
                }
                chatAttachAlert.dismissWithButtonClick(button);
            }

            @Override
            public View getRevealView() {
                return attachBtn;
            }

            @Override
            public void onCameraOpened() {
                closeEmojiDrawer();
                if (editText != null) {
                    AndroidUtilities.hideKeyboard(editText);
                }
            }

            @Override
            public void doOnIdle(Runnable runnable) {
                if (runnable == null) return;
                NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
                if (nc != null) {
                    nc.doOnIdle(runnable);
                } else {
                    runnable.run();
                }
            }

            @Override
            public void sendAudio(
                    ArrayList<MessageObject> audios, CharSequence caption, boolean notify,
                    int scheduleDate, int scheduleRepeatPeriod, long effectId,
                    boolean invertMedia, long payStars) {
                importLocalAudioMessages(audios, caption);
            }
        });

        chatAttachAlert.setDocumentsDelegate(this);
        chatAttachAlert.setAudioSelectDelegate((audios, caption, notify, scheduleDate, scheduleRepeatPeriod, effectId, invertMedia, payStars) ->
                importLocalAudioMessages(audios, caption));
        chatAttachAlert.setLocationActivityDelegate((location, live, notify, scheduleDate, payStars) ->
                importLocalGeoLocation(location));
    }

    private static final class PickedAttachEntry {
        final String path;
        final String thumbPath;
        final boolean isVideo;
        final boolean forceDocument;
        final int width;
        final int height;
        final int duration;
        final String caption;
        final List<ColgramFakeChatStore.FakeEntity> entities;

        PickedAttachEntry(String path, String thumbPath, boolean isVideo, boolean forceDocument,
                          int width, int height, int duration, String caption,
                          List<ColgramFakeChatStore.FakeEntity> entities) {
            this.path = path;
            this.thumbPath = thumbPath;
            this.isVideo = isVideo;
            this.forceDocument = forceDocument;
            this.width = width;
            this.height = height;
            this.duration = duration;
            this.caption = caption == null ? "" : caption;
            this.entities = entities;
        }
    }

    private ColgramFakeChatStore.FakeMessage createBaseOutgoingOrIncomingMessage(long tid, int baseSec, int offsetIdx) {
        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = tid;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.dateSec = baseSec + offsetIdx;
        msg.readState = ColgramFakeChatStore.READ_READ;
        if (offsetIdx == 0) {
            applyReplyMetadata(msg, replyingToMessage, pendingReplyQuoteText);
        }
        applyActiveSenderAndViews(msg);
        return msg;
    }

    private void importPickedAttachEntries(final List<PickedAttachEntry> entries) {
        final Activity act = getParentActivity();
        if (act == null || thread == null || entries == null || entries.isEmpty()) return;
        final Context appCtx = act.getApplicationContext();
        final long tid = thread.id;
        final int baseSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;

        final List<ColgramFakeChatStore.FakeMessage> drafts = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            drafts.add(createBaseOutgoingOrIncomingMessage(tid, baseSec, i));
        }
        clearReplyOrEditState();

        safeRunIo(() -> {
            final List<ColgramFakeChatStore.FakeMessage> insertedList = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                PickedAttachEntry entry = entries.get(i);
                ColgramFakeChatStore.FakeMessage msg = drafts.get(i);
                File src = new File(entry.path);
                if (!src.isFile() || !src.canRead()) continue;
                try {
                    if (entry.forceDocument) {
                        importLocalFileFromFile(appCtx, tid, src, entry.caption, entry.entities, msg);
                    } else if (entry.isVideo) {
                        importLocalVideoFromFile(appCtx, tid, src, entry.thumbPath, entry.width, entry.height,
                                entry.duration, entry.caption, entry.entities, msg);
                    } else {
                        importLocalPhotoFromFile(appCtx, tid, src, entry.width, entry.height,
                                entry.caption, entry.entities, msg);
                    }
                    ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, msg);
                    if (inserted != null) {
                        insertedList.add(inserted);
                    }
                } catch (Throwable err) {
                    FileLog.e(err);
                }
            }
            if (!insertedList.isEmpty()) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) return;
                    storedMessages.addAll(insertedList);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(insertedList.get(insertedList.size() - 1).isOut);
                });
            }
        });
    }

    private void importLocalPhotoFromFile(Context ctx, long tid, File src, int hintW, int hintH,
                                          String caption, List<ColgramFakeChatStore.FakeEntity> entities,
                                          ColgramFakeChatStore.FakeMessage msg) {
        String savedPath = ColgramFakeChatStore.copyFileToThreadMedia(ctx, tid, src, "photo");
        if (TextUtils.isEmpty(savedPath)) return;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(savedPath, opts);
        int w = opts.outWidth > 0 ? opts.outWidth : (hintW > 0 ? hintW : 1280);
        int h = opts.outHeight > 0 ? opts.outHeight : (hintH > 0 ? hintH : 960);
        msg.text = caption == null ? "" : caption;
        if (entities != null && !entities.isEmpty()) msg.setEntities(entities);
        msg.mediaType = ColgramFakeChatStore.MEDIA_PHOTO;
        msg.mediaPath = savedPath;
        msg.thumbPath = savedPath;
        msg.mediaW = w;
        msg.mediaH = h;
        msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
    }

    private void importLocalVideoFromFile(Context ctx, long tid, File src, String existingThumb,
                                          int hintW, int hintH, int hintDur, String caption,
                                          List<ColgramFakeChatStore.FakeEntity> entities,
                                          ColgramFakeChatStore.FakeMessage msg) {
        String savedPath = ColgramFakeChatStore.copyFileToThreadMedia(ctx, tid, src, "video");
        if (TextUtils.isEmpty(savedPath)) return;
        int w = hintW > 0 ? hintW : 720;
        int h = hintH > 0 ? hintH : 1280;
        int durSec = hintDur > 0 ? hintDur : 5;
        String thumbPath = "";
        if (!TextUtils.isEmpty(existingThumb)) {
            File tf = new File(existingThumb);
            if (tf.isFile()) {
                thumbPath = ColgramFakeChatStore.copyFileToThreadMedia(ctx, tid, tf, "vthumb");
            }
        }
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(savedPath);
            String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String ds = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (ws != null) w = Math.max(160, Integer.parseInt(ws));
            if (hs != null) h = Math.max(160, Integer.parseInt(hs));
            if (ds != null) durSec = Math.max(1, (int) (Long.parseLong(ds) / 1000L));
            if (TextUtils.isEmpty(thumbPath)) {
                Bitmap frame = mmr.getFrameAtTime(0);
                if (frame != null) {
                    File dir = ColgramFakeChatStore.getThreadMediaDir(ctx, tid);
                    if (dir != null) {
                        File outThumb = new File(dir, "vthumb_" + System.currentTimeMillis() + ".jpg");
                        try (FileOutputStream fos = new FileOutputStream(outThumb)) {
                            frame.compress(Bitmap.CompressFormat.JPEG, 85, fos);
                            thumbPath = outThumb.getAbsolutePath();
                        }
                    }
                    frame.recycle();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        msg.text = caption == null ? "" : caption;
        if (entities != null && !entities.isEmpty()) msg.setEntities(entities);
        msg.mediaType = ColgramFakeChatStore.MEDIA_VIDEO;
        msg.mediaPath = savedPath;
        msg.thumbPath = thumbPath;
        msg.mediaW = w;
        msg.mediaH = h;
        msg.mediaDuration = durSec;
        msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
    }

    private void importLocalFileFromFile(Context ctx, long tid, File src, String caption,
                                         List<ColgramFakeChatStore.FakeEntity> entities,
                                         ColgramFakeChatStore.FakeMessage msg) {
        String savedPath = ColgramFakeChatStore.copyFileToThreadMedia(ctx, tid, src, "file");
        if (TextUtils.isEmpty(savedPath)) return;
        String fileName = src.getName();
        String mime = guessMimeFromFileName(fileName);
        msg.text = caption == null ? "" : caption;
        if (entities != null && !entities.isEmpty()) msg.setEntities(entities);
        msg.mediaType = ColgramFakeChatStore.MEDIA_FILE;
        msg.mediaPath = savedPath;
        msg.mimeType = mime;
        msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
        msg.setFileName(fileName);
        msg.syncDocumentMetaToServiceMeta();
    }

    private static String guessMimeFromFileName(String fileName) {
        if (TextUtils.isEmpty(fileName)) return "application/octet-stream";
        int dot = fileName.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < fileName.length()) {
            String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (!TextUtils.isEmpty(m)) return m;
        }
        return "application/octet-stream";
    }

    @Override
    public void didSelectFiles(
            ArrayList<String> files, String caption, ArrayList<TLRPC.MessageEntity> captionEntities,
            ArrayList<MessageObject> fmessages, boolean notify, int scheduleDate,
            int scheduleRepeatPeriod, long effectId, boolean invertMedia, long payStars) {
        if (chatAttachAlert != null) {
            chatAttachAlert.dismiss(true);
        }
        final Activity act = getParentActivity();
        if (act == null || thread == null || files == null || files.isEmpty()) return;
        final Context appCtx = act.getApplicationContext();
        final long tid = thread.id;
        final String safeCaption = caption == null ? "" : caption.trim();
        final List<ColgramFakeChatStore.FakeEntity> safeEntities = fromTlMessageEntities(captionEntities, safeCaption.length());
        final int baseSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;

        final List<ColgramFakeChatStore.FakeMessage> drafts = new ArrayList<>(files.size());
        for (int i = 0; i < files.size(); i++) {
            drafts.add(createBaseOutgoingOrIncomingMessage(tid, baseSec, i));
        }
        clearReplyOrEditState();

        final ArrayList<String> fileCopy = new ArrayList<>(files);
        safeRunIo(() -> {
            final List<ColgramFakeChatStore.FakeMessage> insertedList = new ArrayList<>();
            for (int i = 0; i < fileCopy.size(); i++) {
                String path = fileCopy.get(i);
                if (TextUtils.isEmpty(path)) continue;
                File src = new File(path);
                if (!src.isFile() || !src.canRead()) continue;
                ColgramFakeChatStore.FakeMessage msg = drafts.get(i);
                String cap = (i == fileCopy.size() - 1) ? safeCaption : "";
                List<ColgramFakeChatStore.FakeEntity> ents = (i == fileCopy.size() - 1) ? safeEntities : null;
                importLocalFileFromFile(appCtx, tid, src, cap, ents, msg);
                ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, msg);
                if (inserted != null) insertedList.add(inserted);
            }
            if (!insertedList.isEmpty()) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) return;
                    storedMessages.addAll(insertedList);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(insertedList.get(insertedList.size() - 1).isOut);
                });
            }
        });
    }

    @Override
    public void startDocumentSelectActivity() {
        if (chatAttachAlert != null) {
            chatAttachAlert.dismiss(true);
        }
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(intent, REQ_PICK_FILE);
        } catch (Throwable err) {
            FileLog.e(err);
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось открыть файловый менеджер", true);
        }
    }

    private void importLocalAudioMessages(ArrayList<MessageObject> audios, CharSequence caption) {
        if (chatAttachAlert != null) {
            chatAttachAlert.dismiss(true);
        }
        final Activity act = getParentActivity();
        if (act == null || thread == null || audios == null || audios.isEmpty()) return;
        final Context appCtx = act.getApplicationContext();
        final long tid = thread.id;
        final String safeCaption = caption == null ? "" : caption.toString().trim();
        final int baseSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;

        final List<String> paths = new ArrayList<>();
        final List<String> titles = new ArrayList<>();
        final List<String> performers = new ArrayList<>();
        final List<Integer> durations = new ArrayList<>();
        final List<String> mimes = new ArrayList<>();
        for (int i = 0; i < audios.size(); i++) {
            MessageObject mo = audios.get(i);
            if (mo == null || mo.messageOwner == null) continue;
            String p = mo.messageOwner.attachPath;
            if (TextUtils.isEmpty(p)) {
                TLRPC.Document d = mo.getDocument();
                if (d != null) p = d.localPath;
            }
            if (TextUtils.isEmpty(p)) continue;
            paths.add(p);
            String title = mo.getMusicTitle();
            String performer = mo.getMusicAuthor();
            int dur = Math.max(1, (int) Math.round(mo.getDuration()));
            TLRPC.Document doc = mo.getDocument();
            String mime = (doc != null && !TextUtils.isEmpty(doc.mime_type)) ? doc.mime_type : "audio/mpeg";
            titles.add(title == null ? "" : title);
            performers.add(performer == null ? "" : performer);
            durations.add(dur);
            mimes.add(mime);
        }
        if (paths.isEmpty()) return;

        final List<ColgramFakeChatStore.FakeMessage> drafts = new ArrayList<>(paths.size());
        for (int i = 0; i < paths.size(); i++) {
            drafts.add(createBaseOutgoingOrIncomingMessage(tid, baseSec, i));
        }
        clearReplyOrEditState();

        safeRunIo(() -> {
            final List<ColgramFakeChatStore.FakeMessage> insertedList = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) {
                File src = new File(paths.get(i));
                if (!src.isFile() || !src.canRead()) continue;
                String savedPath = ColgramFakeChatStore.copyFileToThreadMedia(appCtx, tid, src, "audio");
                if (TextUtils.isEmpty(savedPath)) continue;
                ColgramFakeChatStore.FakeMessage msg = drafts.get(i);
                msg.text = (i == paths.size() - 1) ? safeCaption : "";
                msg.mediaType = ColgramFakeChatStore.MEDIA_AUDIO;
                msg.mediaPath = savedPath;
                msg.mediaDuration = durations.get(i);
                msg.mimeType = mimes.get(i);
                msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
                String title = titles.get(i);
                if (TextUtils.isEmpty(title)) title = src.getName();
                msg.setAudioMetadata(title, performers.get(i));
                msg.setFileName(src.getName());
                msg.syncDocumentMetaToServiceMeta();
                ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, msg);
                if (inserted != null) insertedList.add(inserted);
            }
            if (!insertedList.isEmpty()) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (destroyed) return;
                    storedMessages.addAll(insertedList);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(insertedList.get(insertedList.size() - 1).isOut);
                });
            }
        });
    }

    private void importLocalGeoLocation(TLRPC.MessageMedia location) {
        if (chatAttachAlert != null) {
            chatAttachAlert.dismiss(true);
        }
        if (thread == null || location == null || location.geo == null) return;
        int nowSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        ColgramFakeChatStore.FakeMessage msg = createBaseOutgoingOrIncomingMessage(thread.id, nowSec, 0);
        msg.mediaType = ColgramFakeChatStore.MEDIA_LOCATION;
        msg.setGeoCoords(location.geo.lat, location.geo._long);
        clearReplyOrEditState();
        insertMessageAsync(msg, true);
    }

    /**
     * Native Telegram-styled Sticker & GIF Quick Picker backed directly by `MediaDataController`
     * (recent stickers, favorite stickers, all installed sticker packs including Premium stickers unlocked,
     * saved GIFs, and local `.gif`/`.webp` file picker).
     */
    private void showStickerGifPickerSheet(final int initialTab) {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || thread == null) return;
        closeEmojiDrawer();
        AndroidUtilities.hideKeyboard(editText);

        final MediaDataController mdc = MediaDataController.getInstance(currentAccount);
        try {
            mdc.checkStickers(MediaDataController.TYPE_IMAGE);
            mdc.loadRecents(MediaDataController.TYPE_IMAGE, true, true, false);
            mdc.loadRecents(MediaDataController.TYPE_IMAGE, false, true, false);
            mdc.loadRecents(MediaDataController.TYPE_FAVE, false, true, false);
        } catch (Throwable ignored) {}

        final BottomSheet sheet = new BottomSheet(act, false, resourceProvider);
        sheet.setApplyBottomPadding(false);

        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        final LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal,
                initialTab == 1 ? R.drawable.msg_gif : R.drawable.msg_sticker,
                pal.accentPrimary,
                "Стикеры и GIF",
                "Отправитель: " + (sendAsOut ? "Я (Исх.)" : resolveActiveSenderLabel() + " (Вх.)") + " · все наборы и Premium",
                null,
                sheet::dismiss),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final int[] activeTab = new int[]{initialTab == 1 ? 1 : 0};
        final int[] activePackIdx = new int[]{0};

        // Top 2-tab pill switch: Стикеры | GIF
        LinearLayout tabRow = new LinearLayout(act);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        final TextView stickersTabBtn = makeFormatPill(act, pal, "Стикеры", AndroidUtilities.bold(), 0);
        final TextView gifsTabBtn = makeFormatPill(act, pal, "GIF", AndroidUtilities.bold(), 0);
        tabRow.addView(stickersTabBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));
        tabRow.addView(gifsTabBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        root.addView(tabRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Sticker pack selector strip (Recent + Favorites + all installed packs)
        final HorizontalScrollView packStripScroll = new HorizontalScrollView(act);
        packStripScroll.setHorizontalScrollBarEnabled(false);
        final LinearLayout packStrip = new LinearLayout(act);
        packStrip.setOrientation(LinearLayout.HORIZONTAL);
        packStrip.setGravity(Gravity.CENTER_VERTICAL);
        packStripScroll.addView(packStrip, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(packStripScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Collect user's real installed sticker packs + recent + favorites + saved GIFs
        final List<String> packTitles = new ArrayList<>();
        final List<List<TLRPC.Document>> packDocs = new ArrayList<>();
        final List<Object> packParents = new ArrayList<>();

        ArrayList<TLRPC.Document> favStickers = mdc.getRecentStickers(MediaDataController.TYPE_FAVE);
        if (favStickers != null && !favStickers.isEmpty()) {
            packTitles.add("★ Избранные");
            packDocs.add(new ArrayList<>(favStickers));
            packParents.add("fave");
        }
        ArrayList<TLRPC.Document> recStickers = mdc.getRecentStickers(MediaDataController.TYPE_IMAGE);
        if (recStickers != null && !recStickers.isEmpty()) {
            packTitles.add("Недавние");
            packDocs.add(new ArrayList<>(recStickers));
            packParents.add("recent");
        }
        ArrayList<TLRPC.TL_messages_stickerSet> sets = mdc.getStickerSets(MediaDataController.TYPE_IMAGE);
        if (sets != null) {
            for (int i = 0; i < sets.size(); i++) {
                TLRPC.TL_messages_stickerSet ss = sets.get(i);
                if (ss == null || ss.documents == null || ss.documents.isEmpty()) continue;
                String title = (ss.set != null && !TextUtils.isEmpty(ss.set.title))
                        ? ss.set.title
                        : ("Набор #" + (i + 1));
                if (title.length() > 16) title = title.substring(0, 15) + "\u2026";
                packTitles.add(title);
                packDocs.add(new ArrayList<>(ss.documents));
                packParents.add(ss);
            }
        }
        final List<TLRPC.Document> savedGifs = new ArrayList<>();
        ArrayList<TLRPC.Document> rawGifs = mdc.getRecentGifs();
        if (rawGifs != null) {
            savedGifs.addAll(rawGifs);
        }

        final List<TLRPC.Document> currentGridItems = new ArrayList<>();
        final Object[] currentParentRef = new Object[]{"recent"};

        final TextView emptyStateView = new TextView(act);
        emptyStateView.setTextColor(pal.textSecondary);
        emptyStateView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        emptyStateView.setGravity(Gravity.CENTER);
        emptyStateView.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(28), AndroidUtilities.dp(16), AndroidUtilities.dp(28));
        emptyStateView.setVisibility(View.GONE);
        root.addView(emptyStateView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final RecyclerView grid = new RecyclerView(act);
        final GridLayoutManager glm = new GridLayoutManager(act, 4);
        grid.setLayoutManager(glm);
        grid.setClipToPadding(false);
        grid.setPadding(0, AndroidUtilities.dp(2), 0, AndroidUtilities.dp(6));

        final RecyclerView.Adapter<RecyclerView.ViewHolder> gridAdapter = new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                FrameLayout cell = new FrameLayout(act);
                int pad = AndroidUtilities.dp(4);
                cell.setPadding(pad, pad, pad, pad);
                cell.setBackground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 12, 12));
                BackupImageView img = new BackupImageView(act);
                img.setAspectFit(true);
                img.setRoundRadius(AndroidUtilities.dp(8));
                cell.addView(img, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 76, Gravity.CENTER));
                return new RecyclerListView.Holder(cell);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                if (position < 0 || position >= currentGridItems.size()) return;
                final TLRPC.Document doc = currentGridItems.get(position);
                if (doc == null) return;
                FrameLayout cell = (FrameLayout) holder.itemView;
                BackupImageView img = (BackupImageView) cell.getChildAt(0);
                boolean isGifTab = activeTab[0] == 1;
                ViewGroup.LayoutParams ilp = img.getLayoutParams();
                int targetH = AndroidUtilities.dp(isGifTab ? 88 : 74);
                if (ilp != null && ilp.height != targetH) {
                    ilp.height = targetH;
                    img.setLayoutParams(ilp);
                }
                img.setAspectFit(!isGifTab);
                TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 90);
                ImageLocation thumbLoc = thumb != null ? ImageLocation.getForDocument(thumb, doc) : null;
                Object parentObj = isGifTab ? "gif" : currentParentRef[0];
                if (isGifTab) {
                    img.setImage(ImageLocation.getForDocument(doc), ImageLoader.AUTOPLAY_FILTER, thumbLoc, "90_90", (Drawable) null, parentObj);
                } else if (MessageObject.isVideoStickerDocument(doc)) {
                    img.setImage(ImageLocation.getForDocument(doc), ImageLoader.AUTOPLAY_FILTER, thumbLoc, "90_90", (Drawable) null, parentObj);
                } else if (MessageObject.isAnimatedStickerDocument(doc, true)) {
                    img.setImage(ImageLocation.getForDocument(doc), "74_74", thumbLoc, "74_74", (Drawable) null, parentObj);
                } else {
                    img.setImage(ImageLocation.getForDocument(doc), "74_74", "webp", (Drawable) null, parentObj);
                }
                cell.setOnClickListener(v -> {
                    sheet.dismiss();
                    sendSerializedDocumentMessage(
                            doc,
                            isGifTab ? ColgramFakeChatStore.MEDIA_GIF : ColgramFakeChatStore.MEDIA_STICKER);
                });
            }

            @Override
            public int getItemCount() {
                return currentGridItems.size();
            }
        };
        grid.setAdapter(gridAdapter);
        root.addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 286, 0, 0, 0, 10));

        final List<TextView> packButtons = new ArrayList<>();
        final Runnable refreshGrid = () -> {
            boolean isGifTab = activeTab[0] == 1;
            styleFormatPill(stickersTabBtn, pal, !isGifTab);
            styleFormatPill(gifsTabBtn, pal, isGifTab);
            packStripScroll.setVisibility(!isGifTab && !packTitles.isEmpty() ? View.VISIBLE : View.GONE);
            glm.setSpanCount(isGifTab ? 3 : 4);
            currentGridItems.clear();
            if (isGifTab) {
                currentGridItems.addAll(savedGifs);
                currentParentRef[0] = "gif";
            } else if (!packDocs.isEmpty()) {
                int idx = Math.max(0, Math.min(activePackIdx[0], packDocs.size() - 1));
                currentGridItems.addAll(packDocs.get(idx));
                currentParentRef[0] = packParents.get(idx);
                for (int i = 0; i < packButtons.size(); i++) {
                    styleFormatPill(packButtons.get(i), pal, i == idx);
                }
            }
            if (currentGridItems.isEmpty()) {
                grid.setVisibility(View.GONE);
                emptyStateView.setVisibility(View.VISIBLE);
                emptyStateView.setText(isGifTab
                        ? "Нет сохранённых GIF в Telegram. Выберите GIF из файлов устройства или воспользуйтесь поиском GIF во вкладке эмодзи."
                        : "Установленные наборы стикеров ещё не загружены. Выберите локальный .webp стикер или откройте вкладку стикеров в панели эмодзи.");
            } else {
                emptyStateView.setVisibility(View.GONE);
                grid.setVisibility(View.VISIBLE);
                gridAdapter.notifyDataSetChanged();
                grid.scrollToPosition(0);
            }
        };

        for (int i = 0; i < packTitles.size(); i++) {
            final int packIndex = i;
            TextView pill = makeFormatPill(act, pal, packTitles.get(i), AndroidUtilities.bold(), 0);
            pill.setOnClickListener(v -> {
                activePackIdx[0] = packIndex;
                refreshGrid.run();
            });
            packButtons.add(pill);
            packStrip.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        }

        stickersTabBtn.setOnClickListener(v -> {
            activeTab[0] = 0;
            refreshGrid.run();
        });
        gifsTabBtn.setOnClickListener(v -> {
            activeTab[0] = 1;
            refreshGrid.run();
        });

        TextView localFileBtn = ColgramUiKit.makeCtaButton(
                act, "Выбрать GIF / стикер с устройства",
                pal.cardSurface, pal.accentPrimary, true, pal.borderSubtle);
        localFileBtn.setOnClickListener(v -> {
            sheet.dismiss();
            if (activeTab[0] == 1) {
                launchDocumentPicker("image/gif", REQ_PICK_GIF);
            } else {
                launchDocumentPicker("image/webp", REQ_PICK_STICKER);
            }
        });
        TextView openDrawerBtn = ColgramUiKit.makeCtaButton(
                act, "Панель Telegram",
                pal.accentPrimary, pal.onAccentPrimary, false, 0);
        openDrawerBtn.setOnClickListener(v -> {
            sheet.dismiss();
            if (!destroyed) {
                openEmojiDrawer(activeTab[0] == 1 ? 1 : -1);
            }
        });
        root.addView(ColgramUiKit.buildAdaptiveActionButtons(act, localFileBtn, openDrawerBtn, 1.35f, 1f),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        refreshGrid.run();
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);
        sheet.setCustomView(root);
        try {
            showDialog(sheet);
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void launchDocumentPicker(String mime, int reqCode) {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(mime);
            startActivityForResult(intent, reqCode);
        } catch (Throwable err) {
            FileLog.e(err);
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось открыть файловый менеджер", true);
        }
    }

    private void startVoiceRecordingForHold() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        boolean hasMicPerm = Build.VERSION.SDK_INT < 23
                || act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        if (hasMicPerm) {
            startVoiceRecording();
            if (recordingCancelBtn != null) {
                recordingCancelBtn.setText("◀ Сдвиньте для отмены");
            }
            return;
        }
        // Fallback when mic permission isn't granted: smooth synthetic hold-to-record timer
        cancelVoiceRecording(true);
        syntheticVoiceRecording = true;
        voiceRecordingStartMs = System.currentTimeMillis();
        if (inputRow != null) inputRow.setVisibility(View.GONE);
        if (recordingBanner != null) recordingBanner.setVisibility(View.VISIBLE);
        if (recordingCancelBtn != null) recordingCancelBtn.setText("◀ Сдвиньте для отмены");
        updateSendOrMicButtonIcon();
        AndroidUtilities.runOnUIThread(recordingTickRunnable);
    }

    private void startVoiceRecording() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        if (Build.VERSION.SDK_INT >= 23
                && act.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            act.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM_AUDIO);
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Разрешите доступ к микрофону и нажмите ещё раз", false);
            return;
        }
        cancelVoiceRecording(true);
        File dir = ColgramFakeChatStore.getThreadMediaDir(act, thread.id);
        if (dir == null) return;
        File outFile = new File(dir, "voice_" + System.currentTimeMillis() + ".m4a");
        try {
            MediaRecorder rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioEncodingBitRate(48000);
            rec.setAudioSamplingRate(24000);
            rec.setOutputFile(outFile.getAbsolutePath());
            rec.prepare();
            rec.start();
            voiceRecorder = rec;
            syntheticVoiceRecording = false;
            voiceRecordingPath = outFile.getAbsolutePath();
            voiceRecordingStartMs = System.currentTimeMillis();
            if (inputRow != null) {
                inputRow.setVisibility(View.GONE);
            }
            if (recordingBanner != null) {
                recordingBanner.setVisibility(View.VISIBLE);
            }
            if (recordingCancelBtn != null) {
                recordingCancelBtn.setText(LocaleController.getString(R.string.Cancel));
            }
            updateSendOrMicButtonIcon();
            AndroidUtilities.runOnUIThread(recordingTickRunnable);
        } catch (Throwable err) {
            FileLog.e(err);
            cancelVoiceRecording(true);
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось начать запись аудио", true);
        }
    }

    private void stopAndSendVoiceRecording() {
        if ((voiceRecorder == null && !syntheticVoiceRecording) || thread == null) return;
        final boolean wasSynthetic = syntheticVoiceRecording && voiceRecorder == null;
        final String path = voiceRecordingPath;
        final long elapsedMs = Math.max(0L, System.currentTimeMillis() - voiceRecordingStartMs);
        final int durationSec = elapsedMs >= 500L ? Math.max(1, (int) Math.round(elapsedMs / 1000.0)) : 0;
        final ColgramFakeChatStore.FakeMessage replyTarget = replyingToMessage;
        final String replyQuote = pendingReplyQuoteText;
        final int chosenDateSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        final boolean stopOk = stopVoiceRecordingInternal(false);

        if (wasSynthetic) {
            if (durationSec < 1) {
                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Удерживайте дольше", false);
                return;
            }
            final Activity act = getParentActivity();
            if (act == null) return;
            final long tid = thread.id;
            final boolean out = sendAsOut;
            final ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
            msg.threadId = tid;
            msg.isOut = out;
            msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
            msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
            msg.mediaDuration = durationSec;
            msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(durationSec, System.nanoTime()));
            msg.dateSec = chosenDateSec;
            msg.readState = ColgramFakeChatStore.READ_READ;
            applyReplyMetadata(msg, replyTarget, replyQuote);
            applyActiveSenderAndViews(msg);
            clearReplyOrEditState();
            final Context appCtx = act.getApplicationContext();
            safeRunIo(() -> {
                File dir = ColgramFakeChatStore.getThreadMediaDir(appCtx, tid);
                String wavPath = writeSilentWav(dir, durationSec);
                msg.mediaPath = wavPath;
                msg.mediaSize = TextUtils.isEmpty(wavPath) ? 0 : (int) new File(wavPath).length();
                ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, msg);
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && inserted != null) {
                        storedMessages.add(inserted);
                        ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                        rebuildDisplayRowsAndRefresh(true);
                        playLocalChatSound(inserted.isOut);
                    }
                });
            });
            return;
        }

        File outFile = TextUtils.isEmpty(path) ? null : new File(path);
        if (!stopOk || durationSec < 1 || outFile == null || !outFile.isFile() || outFile.length() <= 128L) {
            if (outFile != null && outFile.exists()) {
                try { outFile.delete(); } catch (Throwable ignored) {}
            }
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Удерживайте дольше", false);
            return;
        }

        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = thread.id;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
        msg.mediaPath = path;
        msg.mediaDuration = durationSec;
        msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, outFile.length());
        msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(durationSec, System.nanoTime()));
        msg.dateSec = chosenDateSec;
        msg.readState = ColgramFakeChatStore.READ_READ;
        applyReplyMetadata(msg, replyTarget, replyQuote);
        applyActiveSenderAndViews(msg);
        clearReplyOrEditState();
        insertMessageAsync(msg, true);
    }

    private void cancelVoiceRecording(boolean deleteFile) {
        stopVoiceRecordingInternal(deleteFile);
    }

    private boolean stopVoiceRecordingInternal(boolean deleteFile) {
        AndroidUtilities.cancelRunOnUIThread(recordingTickRunnable);
        if (recordingBanner != null) {
            recordingBanner.setVisibility(View.GONE);
        }
        if (inputRow != null) {
            inputRow.setVisibility(View.VISIBLE);
        }
        if (recordingCancelBtn != null) {
            recordingCancelBtn.setText(LocaleController.getString(R.string.Cancel));
        }
        MediaRecorder rec = voiceRecorder;
        String path = voiceRecordingPath;
        voiceRecorder = null;
        syntheticVoiceRecording = false;
        voiceRecordingPath = null;
        boolean stopOk = true;
        if (rec != null) {
            try {
                rec.stop();
            } catch (Throwable err) {
                stopOk = false;
            }
            try { rec.release(); } catch (Throwable ignored) {}
        }
        if ((deleteFile || !stopOk) && !TextUtils.isEmpty(path)) {
            try { new File(path).delete(); } catch (Throwable ignored) {}
        }
        updateSendOrMicButtonIcon();
        return stopOk;
    }

    private void promptSyntheticVoiceNote() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        ColgramUiKit.showInputSheet(
                act, resourceProvider, R.drawable.msg_tone_on,
                "Синтетическое голосовое",
                "Укажите длительность в секундах (1–300). Будет создан локальный воспроизводимый файл.",
                "Например: 14",
                "12",
                InputType.TYPE_CLASS_NUMBER,
                false, false, true, "Создать",
                val -> {
                    int sec = 12;
                    try {
                        sec = Integer.parseInt(val == null ? "12" : val.trim());
                    } catch (NumberFormatException ignored) {}
                    final int clampedSec = Math.max(1, Math.min(300, sec));
                    final long tid = thread.id;
                    final boolean out = sendAsOut;
                    final ColgramFakeChatStore.FakeMessage draftMsg = new ColgramFakeChatStore.FakeMessage();
                    draftMsg.threadId = tid;
                    draftMsg.isOut = out;
                    draftMsg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
                    draftMsg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
                    draftMsg.mediaDuration = clampedSec;
                    draftMsg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(clampedSec, System.nanoTime()));
                    draftMsg.dateSec = pendingCustomTimestampSec > 0
                            ? pendingCustomTimestampSec
                            : (int) (System.currentTimeMillis() / 1000L);
                    pendingCustomTimestampSec = 0;
                    draftMsg.readState = ColgramFakeChatStore.READ_READ;
                    applyReplyMetadata(draftMsg, replyingToMessage, pendingReplyQuoteText);
                    applyActiveSenderAndViews(draftMsg);
                    clearReplyOrEditState();
                    final Context appCtx = act.getApplicationContext();
                    safeRunIo(() -> {
                        File dir = ColgramFakeChatStore.getThreadMediaDir(appCtx, tid);
                        String wavPath = writeSilentWav(dir, clampedSec);
                        draftMsg.mediaPath = wavPath;
                        draftMsg.mediaSize = TextUtils.isEmpty(wavPath) ? 0 : (int) new File(wavPath).length();
                        ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, draftMsg);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed && inserted != null) {
                                storedMessages.add(inserted);
                                ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                                rebuildDisplayRowsAndRefresh(true);
                                playLocalChatSound(inserted.isOut);
                            }
                        });
                    });
                }, null, null);
    }

    /** Generates a minimal valid PCM 8-bit 8kHz mono WAV so MediaController plays synthetic voice notes locally. */
    private static String writeSilentWav(File dir, int durationSec) {
        if (dir == null) return "";
        int sampleRate = 8000;
        int safeSec = Math.max(1, Math.min(300, durationSec));
        int dataSize = sampleRate * safeSec;
        File out = new File(dir, "synth_voice_" + System.currentTimeMillis() + ".wav");
        try (FileOutputStream fos = new FileOutputStream(out)) {
            int totalDataLen = 36 + dataSize;
            byte[] header = new byte[44];
            header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
            writeLeInt(header, 4, totalDataLen);
            header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
            header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
            writeLeInt(header, 16, 16); // PCM chunk size
            header[20] = 1; header[21] = 0; // PCM
            header[22] = 1; header[23] = 0; // Mono
            writeLeInt(header, 24, sampleRate);
            writeLeInt(header, 28, sampleRate); // byte rate
            header[32] = 1; header[33] = 0; // block align
            header[34] = 8; header[35] = 0; // 8-bit unsigned PCM
            header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
            writeLeInt(header, 40, dataSize);
            fos.write(header);
            byte[] silence = new byte[4096];
            for (int i = 0; i < silence.length; i++) silence[i] = (byte) 128; // 8-bit PCM zero
            int remaining = dataSize;
            while (remaining > 0) {
                int chunk = Math.min(remaining, silence.length);
                fos.write(silence, 0, chunk);
                remaining -= chunk;
            }
            fos.flush();
            return out.getAbsolutePath();
        } catch (Throwable err) {
            FileLog.e(err);
            try { out.delete(); } catch (Throwable ignored) {}
            return "";
        }
    }

    private static void writeLeInt(byte[] buf, int off, int val) {
        buf[off] = (byte) (val & 0xFF);
        buf[off + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private void pickCustomTimestampAndSend() {
        int nowSec = (int) (System.currentTimeMillis() / 1000L);
        pickDateTime(nowSec, chosenSec -> {
            pendingCustomTimestampSec = chosenSec;
            if (editText != null && !TextUtils.isEmpty(editText.getText())
                    && !TextUtils.isEmpty(editText.getText().toString().trim())) {
                handleSendButtonClick();
            } else {
                ColgramUiKit.showNotice(this, R.drawable.msg_calendar2,
                        "Время задано для следующего сообщения", false);
            }
        });
    }

    private static final class StagedUri implements java.io.Closeable {
        final Uri uri;
        final android.content.res.AssetFileDescriptor afd;
        final android.os.ParcelFileDescriptor pfd;
        final String mime;
        final String displayName;

        StagedUri(Uri uri,
                  android.content.res.AssetFileDescriptor afd,
                  android.os.ParcelFileDescriptor pfd,
                  String mime,
                  String displayName) {
            this.uri = uri;
            this.afd = afd;
            this.pfd = pfd;
            this.mime = mime;
            this.displayName = displayName;
        }

        InputStream openStream(android.content.ContentResolver cr) throws java.io.IOException {
            if (afd != null) {
                return afd.createInputStream();
            }
            if (pfd != null) {
                return new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
            }
            return cr != null ? cr.openInputStream(uri) : null;
        }

        @Override
        public void close() {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static StagedUri stagePickedUri(
            android.content.ContentResolver cr,
            Uri uri,
            int intentFlags,
            boolean queryDisplayName) {
        if (cr == null || uri == null) return null;
        if ((intentFlags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
            try {
                cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {}
        }
        android.content.res.AssetFileDescriptor afd = null;
        android.os.ParcelFileDescriptor pfd = null;
        try {
            afd = cr.openAssetFileDescriptor(uri, "r");
        } catch (Throwable ignored) {}
        if (afd == null) {
            try {
                pfd = cr.openFileDescriptor(uri, "r");
            } catch (Throwable ignored) {}
        }
        String mime = null;
        try { mime = cr.getType(uri); } catch (Throwable ignored) {}
        String displayName = "";
        if (queryDisplayName) {
            try (Cursor cursor = cr.query(
                    uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    displayName = cursor.getString(0);
                }
            } catch (Throwable ignored) {}
        }
        return new StagedUri(uri, afd, pfd, mime, displayName);
    }

    private boolean safeRunIoTracked(Runnable task) {
        if (task == null || destroyed || ioExec.isShutdown()) {
            return false;
        }
        try {
            ioExec.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            return false;
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null) return;
        final Activity act = getParentActivity();
        if (act == null || thread == null) return;
        final android.content.ContentResolver cr = act.getContentResolver();
        final int dataFlags = data.getFlags();

        if (requestCode == REQ_PICK_FILE) {
            List<Uri> pickedUris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i) != null ? clip.getItemAt(i).getUri() : null;
                    if (u != null) pickedUris.add(u);
                }
            } else if (data.getData() != null) {
                pickedUris.add(data.getData());
            }
            if (pickedUris.isEmpty()) return;
            final List<StagedUri> stagedList = new ArrayList<>(pickedUris.size());
            for (int i = 0; i < pickedUris.size(); i++) {
                StagedUri staged = stagePickedUri(cr, pickedUris.get(i), dataFlags, true);
                if (staged != null) stagedList.add(staged);
            }
            if (stagedList.isEmpty()) return;
            final Context appCtx = act.getApplicationContext();
            final long tid = thread.id;
            final String caption = (editText != null && editText.getText() != null)
                    ? editText.getText().toString().trim() : "";
            final int baseSec = pendingCustomTimestampSec > 0
                    ? pendingCustomTimestampSec
                    : (int) (System.currentTimeMillis() / 1000L);
            pendingCustomTimestampSec = 0;
            final List<ColgramFakeChatStore.FakeMessage> drafts = new ArrayList<>(stagedList.size());
            for (int i = 0; i < stagedList.size(); i++) {
                drafts.add(createBaseOutgoingOrIncomingMessage(tid, baseSec, i));
            }
            clearComposerInput();
            clearReplyOrEditState();
            boolean scheduled = false;
            try {
                scheduled = safeRunIoTracked(() -> {
                    try {
                        List<ColgramFakeChatStore.FakeMessage> insertedList = new ArrayList<>();
                        for (int i = 0; i < stagedList.size(); i++) {
                            String cap = (i == stagedList.size() - 1) ? caption : "";
                            ColgramFakeChatStore.FakeMessage inserted = importLocalDocumentUri(
                                    appCtx, tid, stagedList.get(i), cap, drafts.get(i));
                            if (inserted != null) insertedList.add(inserted);
                        }
                        if (!insertedList.isEmpty()) {
                            AndroidUtilities.runOnUIThread(() -> {
                                if (destroyed) return;
                                storedMessages.addAll(insertedList);
                                ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                                rebuildDisplayRowsAndRefresh(true);
                                playLocalChatSound(insertedList.get(insertedList.size() - 1).isOut);
                            });
                        }
                    } finally {
                        for (int i = 0; i < stagedList.size(); i++) {
                            stagedList.get(i).close();
                        }
                    }
                });
            } finally {
                if (!scheduled) {
                    for (int i = 0; i < stagedList.size(); i++) {
                        stagedList.get(i).close();
                    }
                }
            }
            return;
        }

        if (data.getData() == null) return;
        final Uri uri = data.getData();

        if (requestCode == REQ_PICK_AVATAR) {
            final ColgramFakeChatListActivity.AvatarPickedCallback cb = pendingAvatarCallback;
            pendingAvatarCallback = null;
            if (cb == null) return;
            final StagedUri staged = stagePickedUri(cr, uri, dataFlags, false);
            if (staged == null) return;
            final long tid = thread.id;
            final Context appCtx = act.getApplicationContext();
            boolean scheduled = false;
            try {
                scheduled = safeRunIoTracked(() -> {
                    String path = "";
                    try (StagedUri s = staged; InputStream in = s.openStream(appCtx.getContentResolver())) {
                        if (in != null) {
                            String ext = "jpg";
                            String mime = s.mime;
                            if (mime != null) {
                                if (mime.contains("png")) ext = "png";
                                else if (mime.contains("webp")) ext = "webp";
                            }
                            path = ColgramFakeChatStore.copyStreamToThreadMedia(appCtx, tid, in, "avatar", ext);
                        }
                    } catch (Throwable err) {
                        FileLog.e(err);
                    }
                    final String savedPath = path;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!destroyed && !TextUtils.isEmpty(savedPath)) cb.onAvatarPicked(savedPath);
                    });
                });
            } finally {
                if (!scheduled) staged.close();
            }
            return;
        }

        if (requestCode != REQ_PICK_PHOTO
                && requestCode != REQ_PICK_VIDEO
                && requestCode != REQ_PICK_AUDIO
                && requestCode != REQ_PICK_GIF
                && requestCode != REQ_PICK_STICKER) {
            return;
        }
        final StagedUri staged = stagePickedUri(cr, uri, dataFlags, false);
        if (staged == null) return;
        final Context appCtx = act.getApplicationContext();
        final String caption = (editText != null && editText.getText() != null)
                ? editText.getText().toString().trim() : "";
        final long tid = thread.id;
        final ColgramFakeChatStore.FakeMessage draft = new ColgramFakeChatStore.FakeMessage();
        draft.threadId = tid;
        draft.isOut = sendAsOut;
        draft.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        draft.dateSec = pendingCustomTimestampSec > 0
                ? pendingCustomTimestampSec
                : (int) (System.currentTimeMillis() / 1000L);
        pendingCustomTimestampSec = 0;
        draft.readState = ColgramFakeChatStore.READ_READ;
        applyReplyMetadata(draft, replyingToMessage, pendingReplyQuoteText);
        applyActiveSenderAndViews(draft);

        boolean scheduled = false;
        try {
            if (requestCode == REQ_PICK_PHOTO) {
                clearComposerInput();
                clearReplyOrEditState();
                scheduled = safeRunIoTracked(() -> {
                    try (StagedUri s = staged) {
                        importLocalPhoto(appCtx, tid, s, caption, draft);
                    }
                });
            } else if (requestCode == REQ_PICK_VIDEO) {
                clearComposerInput();
                clearReplyOrEditState();
                scheduled = safeRunIoTracked(() -> {
                    try (StagedUri s = staged) {
                        importLocalVideo(appCtx, tid, s, caption, draft);
                    }
                });
            } else if (requestCode == REQ_PICK_AUDIO) {
                clearReplyOrEditState();
                scheduled = safeRunIoTracked(() -> {
                    try (StagedUri s = staged) {
                        importLocalAudioAsVoice(appCtx, tid, s, draft);
                    }
                });
            } else if (requestCode == REQ_PICK_GIF) {
                clearReplyOrEditState();
                scheduled = safeRunIoTracked(() -> {
                    try (StagedUri s = staged) {
                        importLocalStickerOrGif(appCtx, tid, s, ColgramFakeChatStore.MEDIA_GIF, draft);
                    }
                });
            } else if (requestCode == REQ_PICK_STICKER) {
                clearReplyOrEditState();
                scheduled = safeRunIoTracked(() -> {
                    try (StagedUri s = staged) {
                        importLocalStickerOrGif(appCtx, tid, s, ColgramFakeChatStore.MEDIA_STICKER, draft);
                    }
                });
            }
        } finally {
            if (!scheduled) staged.close();
        }
    }

    private void importLocalPhoto(Context ctx, long tid, StagedUri staged, String caption, ColgramFakeChatStore.FakeMessage msg) {
        try (InputStream in = staged.openStream(ctx.getContentResolver())) {
            if (in == null) return;
            String ext = "jpg";
            String mime = staged.mime;
            if (mime != null && mime.contains("png")) ext = "png";
            else if (mime != null && mime.contains("webp")) ext = "webp";
            String savedPath = ColgramFakeChatStore.copyStreamToThreadMedia(ctx, tid, in, "photo", ext);
            if (TextUtils.isEmpty(savedPath)) return;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(savedPath, opts);
            int w = opts.outWidth > 0 ? opts.outWidth : 1280;
            int h = opts.outHeight > 0 ? opts.outHeight : 960;

            msg.text = caption;
            msg.mediaType = ColgramFakeChatStore.MEDIA_PHOTO;
            msg.mediaPath = savedPath;
            msg.thumbPath = savedPath;
            msg.mediaW = w;
            msg.mediaH = h;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(inserted.isOut);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void importLocalVideo(Context ctx, long tid, StagedUri staged, String caption, ColgramFakeChatStore.FakeMessage msg) {
        try (InputStream in = staged.openStream(ctx.getContentResolver())) {
            if (in == null) return;
            String savedPath = ColgramFakeChatStore.copyStreamToThreadMedia(ctx, tid, in, "video", "mp4");
            if (TextUtils.isEmpty(savedPath)) return;

            int w = 720;
            int h = 1280;
            int durSec = 5;
            String thumbPath = "";
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(savedPath);
                String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                String ds = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (ws != null) w = Math.max(160, Integer.parseInt(ws));
                if (hs != null) h = Math.max(160, Integer.parseInt(hs));
                if (ds != null) durSec = Math.max(1, (int) (Long.parseLong(ds) / 1000L));
                Bitmap frame = mmr.getFrameAtTime(0);
                if (frame != null) {
                    File dir = ColgramFakeChatStore.getThreadMediaDir(ctx, tid);
                    if (dir != null) {
                        File tf = new File(dir, "vthumb_" + System.currentTimeMillis() + ".jpg");
                        try (FileOutputStream fos = new FileOutputStream(tf)) {
                            frame.compress(Bitmap.CompressFormat.JPEG, 85, fos);
                            thumbPath = tf.getAbsolutePath();
                        }
                    }
                    frame.recycle();
                }
            } catch (Throwable ignored) {
            } finally {
                try { mmr.release(); } catch (Throwable ignored) {}
            }

            msg.text = caption;
            msg.mediaType = ColgramFakeChatStore.MEDIA_VIDEO;
            msg.mediaPath = savedPath;
            msg.thumbPath = thumbPath;
            msg.mediaW = w;
            msg.mediaH = h;
            msg.mediaDuration = durSec;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(inserted.isOut);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void importLocalAudioAsVoice(Context ctx, long tid, StagedUri staged, ColgramFakeChatStore.FakeMessage msg) {
        try (InputStream in = staged.openStream(ctx.getContentResolver())) {
            if (in == null) return;
            String ext = "m4a";
            String mime = staged.mime;
            if (mime != null) {
                if (mime.contains("ogg") || mime.contains("opus")) ext = "ogg";
                else if (mime.contains("mpeg") || mime.contains("mp3")) ext = "mp3";
                else if (mime.contains("wav")) ext = "wav";
            }
            String savedPath = ColgramFakeChatStore.copyStreamToThreadMedia(ctx, tid, in, "voice", ext);
            if (TextUtils.isEmpty(savedPath)) return;

            int durSec = 5;
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(savedPath);
                String ds = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (ds != null) durSec = Math.max(1, (int) (Long.parseLong(ds) / 1000L));
            } catch (Throwable ignored) {
            } finally {
                try { mmr.release(); } catch (Throwable ignored) {}
            }

            msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
            msg.mediaPath = savedPath;
            msg.mediaDuration = durSec;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
            msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(durSec, System.nanoTime()));

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(inserted.isOut);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void importLocalStickerOrGif(Context ctx, long tid, StagedUri staged, String mediaType, ColgramFakeChatStore.FakeMessage msg) {
        try (InputStream in = staged.openStream(ctx.getContentResolver())) {
            if (in == null) return;
            boolean isGif = ColgramFakeChatStore.MEDIA_GIF.equals(mediaType);
            String rawMime = staged.mime;
            String mime = ColgramFakeChatStore.normalizeStickerOrGifMime(mediaType, rawMime, staged.uri.toString());
            String ext;
            if ("video/mp4".equals(mime)) ext = "mp4";
            else if ("image/gif".equals(mime)) ext = "gif";
            else if ("video/webm".equals(mime)) ext = "webm";
            else if ("application/x-tgsticker".equals(mime)) ext = "tgs";
            else ext = isGif ? "gif" : "webp";

            String savedPath = ColgramFakeChatStore.copyStreamToThreadMedia(
                    ctx, tid, in, isGif ? "gif" : "sticker", ext);
            if (TextUtils.isEmpty(savedPath)) return;

            int w = isGif ? 320 : 512;
            int h = isGif ? 320 : 512;
            int dur = isGif ? 2 : 0;
            if ("video/mp4".equals(mime) || "video/webm".equals(mime)) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(savedPath);
                    String ws = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                    String hs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                    String ds = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    if (ws != null) w = Math.max(1, Integer.parseInt(ws));
                    if (hs != null) h = Math.max(1, Integer.parseInt(hs));
                    if (ds != null) dur = Math.max(1, (int) (Long.parseLong(ds) / 1000L));
                } catch (Throwable ignored) {
                } finally {
                    try { mmr.release(); } catch (Throwable ignored) {}
                }
            } else if (!"application/x-tgsticker".equals(mime)) {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(savedPath, opts);
                if (opts.outWidth > 0) w = opts.outWidth;
                if (opts.outHeight > 0) h = opts.outHeight;
            }

            msg.applyDocumentMetadata(
                    mediaType,
                    0L, 0L, null, Integer.MIN_VALUE,
                    mime, w, h, dur,
                    (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length()),
                    "",
                    savedPath);

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                    rebuildDisplayRowsAndRefresh(true);
                    playLocalChatSound(inserted.isOut);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private ColgramFakeChatStore.FakeMessage importLocalDocumentUri(
            Context ctx, long tid, StagedUri staged, String caption, ColgramFakeChatStore.FakeMessage msg) {
        String displayName = staged.displayName;
        if (TextUtils.isEmpty(displayName)) {
            String seg = staged.uri.getLastPathSegment();
            displayName = !TextUtils.isEmpty(seg) ? seg : ("file_" + System.currentTimeMillis());
        }
        String ext = "bin";
        int dot = displayName.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < displayName.length()) {
            ext = displayName.substring(dot + 1).toLowerCase(Locale.US);
        }
        String mime = staged.mime;
        if (TextUtils.isEmpty(mime)) {
            mime = guessMimeFromFileName(displayName);
        }
        try (InputStream in = staged.openStream(ctx.getContentResolver())) {
            if (in == null) return null;
            String savedPath = ColgramFakeChatStore.copyStreamToThreadMedia(ctx, tid, in, "file", ext);
            if (TextUtils.isEmpty(savedPath)) return null;
            msg.text = caption == null ? "" : caption;
            msg.mediaType = ColgramFakeChatStore.MEDIA_FILE;
            msg.mediaPath = savedPath;
            msg.mimeType = mime;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
            msg.setFileName(displayName);
            msg.syncDocumentMetaToServiceMeta();
            return ColgramFakeChatStore.insertMessage(ctx, msg);
        } catch (Throwable err) {
            FileLog.e(err);
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Header 3-Dot Actions: Status, System Events, Clear Chat
    // -------------------------------------------------------------------------

    private void showStatusPickerSheet() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        final String[] modes = ColgramFakeChatListActivity.getAllStatusModes();
        final String[] labels = ColgramFakeChatListActivity.getAllStatusLabels();
        int cur = 0;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i].equals(thread.statusMode)) {
                cur = i;
                break;
            }
        }
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_online,
                "Статус собеседника", "Все статусы Telegram 1:1 (плюс кастомный текст)",
                labels, cur, idx -> {
                    if (idx < 0 || idx >= modes.length) return;
                    String chosen = modes[idx];
                    if (ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(chosen)) {
                        ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_edit,
                                "Свой текст статуса",
                                "Например: был(а) в 18:45",
                                "Текст статуса", thread.statusCustomText,
                                InputType.TYPE_CLASS_TEXT, false, false, true, "Применить",
                                text -> {
                                    thread.statusMode = ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM;
                                    thread.statusCustomText = text == null ? "" : text.trim();
                                    persistThreadAndRefreshHeader();
                                }, null, null);
                    } else {
                        thread.statusMode = chosen;
                        persistThreadAndRefreshHeader();
                    }
                });
    }

    private void persistThreadAndRefreshHeader() {
        Context ctx = getParentActivity();
        if (ctx != null && thread != null) {
            final Context appCtx = ctx.getApplicationContext();
            final ColgramFakeChatStore.FakeThread snap = thread.copy();
            safeRunIo(() -> ColgramFakeChatStore.updateThread(appCtx, snap));
        }
        if (headerContainer != null) {
            headerContainer.bind();
        }
        updateOverflowMenuItems();
    }

    private void showAddServiceEventSheet() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Экран звонка Telegram", "Исходящий, входящий или активный VoIP-экран 1:1", R.drawable.msg_calls));
        items.add(ColgramUiKit.ChoiceItem.of("Запись: исходящий звонок", "Указать длительность разговора в чате", R.drawable.msg_calls));
        items.add(ColgramUiKit.ChoiceItem.of("Запись: входящий звонок", "Указать длительность разговора в чате", R.drawable.msg_callback));
        items.add(ColgramUiKit.ChoiceItem.of("Пропущенный звонок", "Входящий пропущенный вызов", R.drawable.msg_calls_regular));
        items.add(ColgramUiKit.ChoiceItem.of("Закреплённое сообщение", "Сервисная строка «закрепил(а) сообщение»", R.drawable.msg_pin));
        items.add(ColgramUiKit.ChoiceItem.of("Свой разделитель даты", "Например: «14 февраля» или «Сегодня»", R.drawable.msg_calendar2));
        items.add(ColgramUiKit.ChoiceItem.of("Разделитель «Непрочитанные»", "Оригинальная полоса «Непрочитанные сообщения»", R.drawable.msg_seen));
        items.add(ColgramUiKit.ChoiceItem.of("Системный текст", "Произвольное системное уведомление по центру", R.drawable.msg_info));

        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_calls,
                "Добавить системное событие", null, items, idx -> {
                    switch (idx) {
                        case 0:
                            showFakeCallModePickerSheet();
                            break;
                        case 1:
                            promptCallEvent(true, ColgramFakeChatStore.SERVICE_CALL_OUTGOING);
                            break;
                        case 2:
                            promptCallEvent(false, ColgramFakeChatStore.SERVICE_CALL_INCOMING);
                            break;
                        case 3:
                            insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_CALL,
                                    ColgramFakeChatStore.SERVICE_CALL_MISSED, false, "", 0, 0L);
                            break;
                        case 4:
                            insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_PIN,
                                    ColgramFakeChatStore.SERVICE_PIN, sendAsOut, "", 0,
                                    replyingToMessage != null ? replyingToMessage.id : 0L);
                            break;
                        case 5:
                            ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_calendar2,
                                    "Свой разделитель даты", null, "Например: 12 марта", "",
                                    InputType.TYPE_CLASS_TEXT, false, false, true, "Добавить",
                                    val -> {
                                        String txt = val == null ? "" : val.trim();
                                        if (!txt.isEmpty()) {
                                            insertServiceEvent(ColgramFakeChatStore.KIND_DATE_OVERRIDE,
                                                    ColgramFakeChatStore.SERVICE_DATE, true, txt, 0, 0L);
                                        }
                                    }, null, null);
                            break;
                        case 6:
                            insertServiceEvent(ColgramFakeChatStore.KIND_UNREAD_DIVIDER,
                                    ColgramFakeChatStore.SERVICE_UNREAD, false,
                                    LocaleController.getString(R.string.UnreadMessages), 0, 0L);
                            break;
                        case 7:
                            ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_info,
                                    "Системный текст", null, "Например: Собеседник сделал скриншот", "",
                                    InputType.TYPE_CLASS_TEXT, false, false, true, "Добавить",
                                    val -> {
                                        String txt = val == null ? "" : val.trim();
                                        if (!txt.isEmpty()) {
                                            insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_CUSTOM,
                                                    ColgramFakeChatStore.SERVICE_CUSTOM, sendAsOut, txt, 0, 0L);
                                        }
                                    }, null, null);
                            break;
                        default:
                            break;
                    }
                });
    }

    private void promptCallEvent(boolean out, String serviceType) {
        Activity act = getParentActivity();
        if (act == null) return;
        ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_calls,
                out ? "Исходящий звонок" : "Входящий звонок",
                "Длительность звонка в секундах (0 = отменён/без ответа)",
                "Например: 185", "95",
                InputType.TYPE_CLASS_NUMBER, false, false, true, "Добавить",
                val -> {
                    int sec = 0;
                    try {
                        sec = Integer.parseInt(val == null ? "0" : val.trim());
                    } catch (NumberFormatException ignored) {}
                    insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_CALL, serviceType, out, "", Math.max(0, sec), 0L);
                }, null, null);
    }

    private void insertServiceEvent(String kind, String serviceType, boolean isOut,
                                    String text, int durationSec, long replyId) {
        if (thread == null) return;
        ColgramFakeChatStore.FakeMessage m = new ColgramFakeChatStore.FakeMessage();
        m.threadId = thread.id;
        m.isOut = isOut;
        m.msgKind = kind;
        m.serviceType = serviceType;
        m.text = text == null ? "" : text;
        m.mediaDuration = durationSec;
        m.replyToMsgId = replyId;
        m.dateSec = (int) (System.currentTimeMillis() / 1000L);
        m.readState = ColgramFakeChatStore.READ_READ;
        insertMessageAsync(m);
    }

    private void confirmClearChat() {
        Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || thread == null) return;
        ColgramUiKit.showConfirmSheet(act, resourceProvider, R.drawable.msg_clear,
                LocaleController.getString(R.string.ClearHistory),
                "Очистить историю сообщений в этом диалоге?",
                "Очистить", true,
                () -> {
                    final long tid = thread.id;
                    final Context appCtx = act.getApplicationContext();
                    safeRunIo(() -> {
                        ColgramFakeChatStore.clearMessages(appCtx, tid);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed) {
                                storedMessages.clear();
                                if (thread != null) thread.pinnedMsgId = 0L;
                                clearReplyOrEditState();
                                rebuildDisplayRowsAndRefresh(false);
                                ColgramUiKit.showNotice(this, R.drawable.msg_clear, "История очищена", false);
                            }
                        });
                    });
                },
                LocaleController.getString(R.string.Cancel), null);
    }

    // -------------------------------------------------------------------------
    // Native Telegram Scrim + ReactionsContainerLayout + ActionBarPopupWindow (1:1 ChatActivity)
    // -------------------------------------------------------------------------

    private void closeMessageMenu() {
        if (scrimPopupWindow != null) {
            ActionBarPopupWindow w = scrimPopupWindow;
            scrimPopupWindow = null;
            try {
                w.dismiss();
            } catch (Throwable ignored) {}
        }
        hideScrimOverlay();
        allowListVerticalScroll = true;
    }

    private void showScrimOverlay(View targetView) {
        scrimFocusView = targetView;
        if (scrimDimView == null) return;
        scrimDimView.animate().cancel();
        scrimDimView.setVisibility(View.VISIBLE);
        scrimDimView.setAlpha(0f);
        scrimDimView.invalidate();
        scrimDimView.animate()
                .alpha(1f)
                .setDuration(180)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT)
                .setListener(null)
                .start();
    }

    private void hideScrimOverlay() {
        if (scrimDimView == null) {
            scrimFocusView = null;
            return;
        }
        scrimDimView.animate().cancel();
        if (scrimDimView.getVisibility() != View.VISIBLE) {
            scrimFocusView = null;
            return;
        }
        scrimDimView.animate()
                .alpha(0f)
                .setDuration(150)
                .setInterpolator(CubicBezierInterpolator.EASE_IN)
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (scrimDimView != null) {
                            scrimDimView.setVisibility(View.GONE);
                        }
                        scrimFocusView = null;
                    }
                })
                .start();
    }

    private ActionBarMenuSubItem makeNativePopupSubItem(
            Context ctx, CharSequence text, int iconRes, boolean isTop, boolean isBottom, boolean destructive) {
        ActionBarMenuSubItem cell = new ActionBarMenuSubItem(ctx, isTop, isBottom, resourceProvider);
        cell.setMinimumWidth(AndroidUtilities.dp(208));
        CharSequence emojiText = text != null
                ? Emoji.replaceEmoji(text, cell.textView.getPaint().getFontMetricsInt(), false)
                : "";
        cell.setTextAndIcon(emojiText, iconRes);
        if (destructive) {
            int red = Theme.getColor(Theme.key_text_RedRegular, resourceProvider);
            cell.setColors(red, red);
            cell.setSelectorColor(Theme.multAlpha(red, 0.12f));
        }
        return cell;
    }

    private void showMessageContextMenu(View anchorView, final ColgramFakeChatStore.FakeMessage msg) {
        float cx = anchorView != null ? anchorView.getWidth() * 0.5f : 0f;
        float cy = anchorView != null ? anchorView.getHeight() * 0.5f : 0f;
        showMessageContextMenu(anchorView, msg, cx, cy);
    }

    private void showMessageContextMenu(View anchorView, final ColgramFakeChatStore.FakeMessage msg, float touchX, float touchY) {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing() || msg == null || anchorView == null || listView == null || contentView == null) {
            return;
        }
        long nowMs = SystemClock.uptimeMillis();
        if (nowMs - lastContextMenuShownAtMs < 200L) return;
        lastContextMenuShownAtMs = nowMs;

        closeMessageMenu();
        closeEmojiDrawer();

        final boolean isRegularMsg = ColgramFakeChatStore.KIND_MESSAGE.equals(
                ColgramFakeChatStore.normalizeMsgKind(msg.msgKind));
        final boolean isUnreadDivider = ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(
                ColgramFakeChatStore.normalizeMsgKind(msg.msgKind));
        final MessageObject targetMo = messageObjectByRowId.get(msg.id);

        final ActionBarPopupWindow.ActionBarPopupWindowLayout popupLayout =
                new ActionBarPopupWindow.ActionBarPopupWindowLayout(
                        act,
                        R.drawable.popup_fixed_alert4,
                        resourceProvider,
                        ActionBarPopupWindow.ActionBarPopupWindowLayout.FLAG_USE_SWIPEBACK);
        popupLayout.setMinimumWidth(AndroidUtilities.dp(208));
        Rect backgroundPaddings = new Rect();
        Drawable shadowDrawable = ContextCompat.getDrawable(act, R.drawable.popup_fixed_alert4);
        if (shadowDrawable != null) {
            shadowDrawable.mutate().getPadding(backgroundPaddings);
        }
        popupLayout.setBackgroundColor(Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground, resourceProvider));

        try {
            ScrimOptions.makeGlobalBlurBitmaps((bitmapBg, bitmapOptions) -> {
                if (destroyed) return;
                if (bitmapBg != null) {
                    Bitmap prev = scrimBlurBgBitmap;
                    scrimBlurBgBitmap = bitmapBg;
                    if (prev != null && prev != bitmapBg && !prev.isRecycled()) {
                        try { prev.recycle(); } catch (Throwable ignored) {}
                    }
                    if (scrimDimView != null && scrimDimView.getVisibility() == View.VISIBLE) {
                        scrimDimView.invalidate();
                    }
                }
                if (bitmapOptions != null) {
                    scrimBlur3SourceBitmap.setBitmap(bitmapOptions);
                    Blur3Utils.checkBitmapSourceMatrixScale(scrimBlur3SourceBitmap, fragmentView);
                    scrimBlur3Factory.invalidateAllLinkedViews();
                }
            });
            popupLayout.setBackground(scrimBlur3Factory.create(popupLayout, true)
                    .setColorProvider(BlurredBackgroundProviderImpl.messageMenuBackground(resourceProvider))
                    .setRadius(AndroidUtilities.dp(12))
                    .setPadding(AndroidUtilities.dp(8)));
        } catch (Throwable err) {
            FileLog.e(err);
        }

        // Build nested swipe-back sub-page ("Настройки сообщения") holding local FakeChat director tools
        LinearLayout settingsSubPage = new LinearLayout(act);
        settingsSubPage.setOrientation(LinearLayout.VERTICAL);

        ActionBarMenuSubItem backCell = new ActionBarMenuSubItem(act, true, false, resourceProvider);
        backCell.setItemHeight(44);
        backCell.setMinimumWidth(AndroidUtilities.dp(208));
        backCell.setTextAndIcon(LocaleController.getString(R.string.Back), R.drawable.msg_arrow_back);
        backCell.getTextView().setPadding(
                LocaleController.isRTL ? 0 : AndroidUtilities.dp(40), 0,
                LocaleController.isRTL ? AndroidUtilities.dp(40) : 0, 0);
        backCell.setOnClickListener(v1 -> {
            if (popupLayout.getSwipeBack() != null) {
                popupLayout.getSwipeBack().closeForeground();
            }
        });
        settingsSubPage.addView(backCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        settingsSubPage.addView(
                new ActionBarPopupWindow.GapView(act, resourceProvider),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 8));

        final List<ActionBarMenuSubItem> subEntries = new ArrayList<>();
        if (!isUnreadDivider) {
            ActionBarMenuSubItem sideItem = makeNativePopupSubItem(
                    act, "Сменить сторону", R.drawable.msg_replace, true, false, false);
            sideItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                ColgramFakeChatStore.FakeMessage upd = msg.copy();
                upd.isOut = !upd.isOut;
                updateMessageAsync(upd);
            });
            subEntries.add(sideItem);
        }
        ActionBarMenuSubItem timeItem = makeNativePopupSubItem(
                act, "Изменить время", R.drawable.msg_calendar2, subEntries.isEmpty(), false, false);
        timeItem.setOnClickListener(v1 -> {
            closeMessageMenu();
            pickDateTime(msg.dateSec, newSec -> {
                ColgramFakeChatStore.FakeMessage upd = msg.copy();
                upd.dateSec = newSec;
                updateMessageAsync(upd);
            });
        });
        subEntries.add(timeItem);

        if (msg.isOut && isRegularMsg) {
            ActionBarMenuSubItem statusItem = makeNativePopupSubItem(
                    act, "Статус доставки (✓ / ✓✓)", R.drawable.msg_seen, false, false, false);
            statusItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                showReadStatePicker(msg);
            });
            subEntries.add(statusItem);
        }

        if (isRegularMsg) {
            ActionBarMenuSubItem editedMarkItem = makeNativePopupSubItem(
                    act,
                    msg.editDateSec > 0 ? "Убрать «изменено»" : "Пометка «изменено»",
                    R.drawable.msg_edit, false, false, false);
            editedMarkItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                ColgramFakeChatStore.FakeMessage upd = msg.copy();
                upd.editDateSec = upd.editDateSec > 0 ? 0 : (int) (System.currentTimeMillis() / 1000L);
                updateMessageAsync(upd);
            });
            subEntries.add(editedMarkItem);

            ActionBarMenuSubItem fwdFromItem = makeNativePopupSubItem(
                    act, "Переслано от…", R.drawable.msg_forward, false, false, false);
            fwdFromItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                showForwardFromSheet(msg);
            });
            subEntries.add(fwdFromItem);

            ActionBarMenuSubItem customReactionItem = makeNativePopupSubItem(
                    act, "Кастомная реакция", R.drawable.msg_reactions2, false, false, false);
            customReactionItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                openPremiumReactionPicker(msg);
            });
            subEntries.add(customReactionItem);

            if (thread != null && thread.isGroup() && !msg.isOut) {
                ActionBarMenuSubItem senderItem = makeNativePopupSubItem(
                        act, "Изменить автора", R.drawable.msg_contacts, false, false, false);
                senderItem.setOnClickListener(v1 -> {
                    closeMessageMenu();
                    showEditMessageSenderSheet(msg);
                });
                subEntries.add(senderItem);
            }
            if (thread != null && thread.isChannel()) {
                ActionBarMenuSubItem viewsItem = makeNativePopupSubItem(
                        act, "Изменить просмотры", R.drawable.msg_seen, false, false, false);
                viewsItem.setOnClickListener(v1 -> {
                    closeMessageMenu();
                    showEditMessageViewsSheet(msg);
                });
                subEntries.add(viewsItem);
            }
            ActionBarMenuSubItem dupItem = makeNativePopupSubItem(
                    act, "Дублировать", R.drawable.msg_copy, false, TextUtils.isEmpty(msg.text), false);
            dupItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                duplicateMessageAsync(msg.id);
            });
            subEntries.add(dupItem);

            if (!TextUtils.isEmpty(msg.text)) {
                ActionBarMenuSubItem quoteFragItem = makeNativePopupSubItem(
                        act, LocaleController.getString(R.string.Quote), R.drawable.menu_quote_specific, false, true, false);
                quoteFragItem.setOnClickListener(v1 -> {
                    closeMessageMenu();
                    promptReplyQuoteSheet(msg);
                });
                subEntries.add(quoteFragItem);
            }
        }
        for (int i = 0; i < subEntries.size(); i++) {
            settingsSubPage.addView(
                    subEntries.get(i),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        final int settingsSubPageIdx = popupLayout.addViewToSwipeBack(settingsSubPage);

        // Top-level menu: 100% stock Telegram actions ONLY + single bottom collapsible "Настройки сообщения ›"
        final List<ActionBarMenuSubItem> stockItems = new ArrayList<>();

        ActionBarMenuSubItem replyItem = makeNativePopupSubItem(
                act, LocaleController.getString(R.string.Reply), R.drawable.menu_reply, true, false, false);
        replyItem.setOnClickListener(v1 -> {
            closeMessageMenu();
            beginReplyTo(msg);
        });
        stockItems.add(replyItem);

        if (!TextUtils.isEmpty(msg.text)) {
            ActionBarMenuSubItem copyItem = makeNativePopupSubItem(
                    act, LocaleController.getString(R.string.Copy), R.drawable.msg_copy, false, false, false);
            copyItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                AndroidUtilities.addToClipboard(msg.text);
                try {
                    BulletinFactory.of(this).createCopyBulletin(
                            LocaleController.getString(R.string.MessageCopied)).show();
                } catch (Throwable ignored) {}
            });
            stockItems.add(copyItem);
        }

        if (isRegularMsg) {
            ActionBarMenuSubItem forwardItem = makeNativePopupSubItem(
                    act, LocaleController.getString(R.string.Forward), R.drawable.msg_forward, false, false, false);
            forwardItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                showForwardSelectedToFakeChatSheet(Collections.singletonList(msg));
            });
            stockItems.add(forwardItem);

            final boolean isPinned = thread != null && thread.pinnedMsgId == msg.id;
            ActionBarMenuSubItem pinItem = makeNativePopupSubItem(
                    act,
                    LocaleController.getString(isPinned ? R.string.UnpinMessage : R.string.PinMessage),
                    isPinned ? R.drawable.msg_unpin : R.drawable.msg_pin,
                    false, false, false);
            pinItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                if (isPinned) {
                    unpinCurrentPinnedMessage();
                } else {
                    pinMessageInHeader(msg, true);
                }
            });
            stockItems.add(pinItem);

            ActionBarMenuSubItem editItem = makeNativePopupSubItem(
                    act, LocaleController.getString(R.string.Edit), R.drawable.msg_edit, false, false, false);
            editItem.setOnClickListener(v1 -> {
                closeMessageMenu();
                beginEditMessage(msg);
            });
            stockItems.add(editItem);
        }

        ActionBarMenuSubItem selectItem = makeNativePopupSubItem(
                act, LocaleController.getString(R.string.Select), R.drawable.msg_select, false, false, false);
        selectItem.setOnClickListener(v1 -> {
            closeMessageMenu();
            enterSelectionMode(msg, anchorView);
        });
        stockItems.add(selectItem);

        ActionBarMenuSubItem deleteItem = makeNativePopupSubItem(
                act, LocaleController.getString(R.string.Delete), R.drawable.msg_delete, false, true, true);
        deleteItem.setOnClickListener(v1 -> {
            closeMessageMenu();
            deleteMessageAsync(msg.id);
        });
        stockItems.add(deleteItem);

        for (int i = 0; i < stockItems.size(); i++) {
            popupLayout.addView(stockItems.get(i));
        }

        popupLayout.addView(
                new ActionBarPopupWindow.GapView(act, resourceProvider),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 8));

        ActionBarMenuSubItem settingsRow = makeNativePopupSubItem(
                act, "Настройки сообщения", R.drawable.msg_settings, true, true, false);
        settingsRow.setRightIcon(R.drawable.msg_arrowright);
        settingsRow.setOnClickListener(v1 -> {
            if (popupLayout.getSwipeBack() != null) {
                popupLayout.getSwipeBack().openForeground(settingsSubPageIdx);
            }
        });
        popupLayout.addView(settingsRow);

        // Wrap in real ChatScrimPopupContainerLayout + real Telegram ReactionsContainerLayout
        final ChatScrimPopupContainerLayout scrimPopupContainerLayout = new ChatScrimPopupContainerLayout(act) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getRepeatCount() == 0) {
                    closeMessageMenu();
                }
                return super.dispatchKeyEvent(event);
            }

            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                boolean handled = super.dispatchTouchEvent(ev);
                if (ev.getAction() == MotionEvent.ACTION_DOWN && !handled) {
                    closeMessageMenu();
                }
                return handled;
            }
        };
        scrimPopupContainerLayout.setClipChildren(false);

        ReactionsContainerLayout reactionsLayout = null;
        final boolean showReactions = isRegularMsg && targetMo != null;
        if (showReactions) {
            reactionsLayout = new ReactionsContainerLayout(
                    ReactionsContainerLayout.TYPE_DEFAULT,
                    ColgramFakeChatActivity.this,
                    act,
                    currentAccount,
                    resourceProvider);
            reactionsLayout.setBackgroundFactory(
                    scrimBlur3Factory,
                    BlurredBackgroundProviderImpl.messageMenuReactionsBackground(resourceProvider));
            int pad = 22;
            int sPad = 24;
            reactionsLayout.setPadding(
                    AndroidUtilities.dp(4) + (LocaleController.isRTL ? 0 : sPad),
                    AndroidUtilities.dp(4),
                    AndroidUtilities.dp(4) + (LocaleController.isRTL ? sPad : 0),
                    AndroidUtilities.dp(pad));

            reactionsLayout.setDelegate(new ReactionsContainerLayout.ReactionsContainerDelegate() {
                @Override
                public void onReactionClicked(
                        View v, ReactionsLayoutInBubble.VisibleReaction visibleReaction,
                        boolean longpress, boolean addToRecent) {
                    if (visibleReaction == null) return;
                    closeMessageMenu();
                    applyVisibleReaction(msg, visibleReaction);
                }

                @Override
                public void hideMenu() {
                    closeMessageMenu();
                }
            });

            LinearLayout.LayoutParams rParams = LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT,
                    (int) (52 + reactionsLayout.getTopOffset() / AndroidUtilities.density + pad),
                    Gravity.RIGHT, 0, 12, 0, -20);
            scrimPopupContainerLayout.addView(reactionsLayout, rParams);
            scrimPopupContainerLayout.setReactionsLayout(reactionsLayout);
            reactionsLayout.setMessage(targetMo, null, true);
            reactionsLayout.setTransitionProgress(0);
            reactionsLayout.setParentLayout(scrimPopupContainerLayout);

            if (popupLayout.getSwipeBack() != null) {
                final ReactionsContainerLayout finalRl = reactionsLayout;
                popupLayout.getSwipeBack().addOnSwipeBackProgressListener(new PopupSwipeBackLayout.OnSwipeBackProgressListener() {
                    boolean isEnter = true;

                    @Override
                    public void onSwipeBackProgress(PopupSwipeBackLayout layout, float toProgress, float progress) {
                        if (toProgress == 0 && !isEnter) {
                            finalRl.startEnterAnimation(false);
                            isEnter = true;
                        } else if (toProgress == 1 && isEnter) {
                            finalRl.setAlpha(1f - progress);
                            if (progress == 1f) {
                                isEnter = false;
                            }
                        }
                    }
                });
            }
        }

        scrimPopupContainerLayout.addView(
                popupLayout,
                LayoutHelper.createLinearRelatively(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT,
                        showReactions ? 16 : 0, 0, showReactions ? 36 : 0, 0));
        scrimPopupContainerLayout.setPopupWindowLayout(popupLayout);

        final ReactionsContainerLayout finalReactionsLayout = reactionsLayout;
        scrimPopupWindow = new ActionBarPopupWindow(
                scrimPopupContainerLayout, LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT) {
            @Override
            public void dismiss() {
                super.dismiss();
                if (scrimPopupWindow != this) {
                    return;
                }
                scrimPopupWindow = null;
                allowListVerticalScroll = true;
                hideScrimOverlay();
            }

            @Override
            public void dismiss(boolean animated) {
                super.dismiss(animated);
                if (finalReactionsLayout != null) {
                    finalReactionsLayout.dismissParent(animated);
                }
            }
        };
        scrimPopupWindow.setPauseNotifications(true);
        scrimPopupWindow.setDismissAnimationDuration(220);
        scrimPopupWindow.setOutsideTouchable(true);
        scrimPopupWindow.setClippingEnabled(true);
        if (!showReactions || !ReactionsContainerLayout.allowSmoothEnterTransition()) {
            scrimPopupWindow.setAnimationStyle(R.style.PopupContextAnimation);
        } else {
            scrimPopupWindow.setAnimationStyle(0);
        }
        scrimPopupWindow.setFocusable(true);
        scrimPopupWindow.setInputMethodMode(ActionBarPopupWindow.INPUT_METHOD_NOT_NEEDED);
        scrimPopupWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        scrimPopupWindow.getContentView().setFocusableInTouchMode(true);
        popupLayout.setFitItems(true);
        ItemOptions.setGapBackgroundColor(
                popupLayout,
                Theme.multAlpha(Theme.getColor(Theme.key_actionBarDefaultSubmenuItem, resourceProvider), 0.06f));

        scrimPopupContainerLayout.measure(
                View.MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(1000), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(1000), View.MeasureSpec.AT_MOST));

        int measuredW = scrimPopupContainerLayout.getMeasuredWidth();
        int measuredH = scrimPopupContainerLayout.getMeasuredHeight();
        int listW = listView.getMeasuredWidth() > 0 ? listView.getMeasuredWidth() : AndroidUtilities.displaySize.x;
        int totalH = contentView.getHeight() > 0 ? contentView.getHeight() : AndroidUtilities.displaySize.y;

        int popupX;
        if (msg.isOut) {
            popupX = listW - measuredW - AndroidUtilities.dp(6);
        } else {
            popupX = anchorView.getLeft() + (int) touchX - measuredW / 2 + backgroundPaddings.left;
        }
        int minX = AndroidUtilities.dp(6);
        int maxX = Math.max(minX, listW - AndroidUtilities.dp(6) - measuredW);
        popupX = Utilities.clamp(popupX, maxX, minX);

        int[] anchorLoc = new int[2];
        anchorView.getLocationInWindow(anchorLoc);
        int minY = AndroidUtilities.statusBarHeight + AndroidUtilities.dp(12);
        int maxY = Math.max(minY, totalH - measuredH - AndroidUtilities.dp(12));
        int desiredY = showReactions
                ? (anchorLoc[1] - AndroidUtilities.dp(56))
                : (anchorLoc[1] + (int) touchY);
        int popupY = Utilities.clamp(desiredY, maxY, minY);
        int availMaxH = totalH - popupY - AndroidUtilities.dp(8);
        if (availMaxH > AndroidUtilities.dp(140)) {
            scrimPopupContainerLayout.setMaxHeight(availMaxH);
        }

        listView.stopScroll();
        allowListVerticalScroll = false;
        showScrimOverlay(anchorView);
        try {
            scrimPopupWindow.showAtLocation(listView, Gravity.LEFT | Gravity.TOP, popupX, popupY);
            if (showReactions && finalReactionsLayout != null) {
                finalReactionsLayout.startEnterAnimation(true);
            }
        } catch (Throwable err) {
            FileLog.e(err);
            closeMessageMenu();
        }
    }

    private void applyVisibleReaction(
            ColgramFakeChatStore.FakeMessage msg, ReactionsLayoutInBubble.VisibleReaction visibleReaction) {
        if (msg == null || visibleReaction == null) return;
        if (visibleReaction.documentId != 0L) {
            toggleReactionOnMessage(msg, "", visibleReaction.documentId);
        } else if (!TextUtils.isEmpty(visibleReaction.emojicon)) {
            toggleReactionOnMessage(msg, visibleReaction.emojicon, 0L);
        }
    }

    private void openPremiumReactionPicker(final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_reactions2, pal.accentPrimary,
                "Выбрать реакцию",
                "Стандартные и анимированные эмодзи Telegram",
                null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final BottomSheet sheet = new BottomSheet(act, false, resourceProvider);
        sheet.setApplyBottomPadding(false);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        final EmojiView pickerEmoji = new EmojiView(
                this, true, false, false, act, true, null, null, true, resourceProvider, false);
        pickerEmoji.allowEmojisForNonPremium(true);
        pickerEmoji.setAllow(true, false, false, false);
        pickerEmoji.emojiCacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
        try {
            MediaDataController mdc = MediaDataController.getInstance(currentAccount);
            mdc.checkFeaturedEmoji();
            mdc.checkStickers(MediaDataController.TYPE_EMOJIPACKS);
        } catch (Throwable ignored) {}

        final AtomicBoolean cleaned = new AtomicBoolean(false);
        final Runnable cleanup = () -> {
            if (cleaned.compareAndSet(false, true)) {
                try {
                    NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
                    if (nc != null) {
                        nc.removeObserver(pickerEmoji, NotificationCenter.stickersDidLoad);
                        nc.removeObserver(pickerEmoji, NotificationCenter.recentDocumentsDidLoad);
                        nc.removeObserver(pickerEmoji, NotificationCenter.groupStickersDidLoad);
                    }
                } catch (Throwable ignored) {}
                try { pickerEmoji.onDestroy(); } catch (Throwable ignored) {}
            }
        };

        pickerEmoji.setDelegate(new EmojiView.EmojiViewDelegate() {
            @Override
            public void onEmojiSelected(String emoji) {
                if (TextUtils.isEmpty(emoji)) return;
                sheet.dismiss();
                toggleReactionOnMessage(msg, emoji, 0L);
            }

            @Override
            public void onCustomEmojiSelected(long documentId, TLRPC.Document document, String emoticon, boolean isRecent) {
                long docId = document != null ? document.id : documentId;
                if (docId == 0L) return;
                if (document != null) {
                    AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).putDocument(document);
                }
                sheet.dismiss();
                toggleReactionOnMessage(msg, "", docId);
            }
        });

        FrameLayout holder = new FrameLayout(act);
        holder.addView(pickerEmoji, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 330));
        root.addView(holder, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 330, 0, 0, 0, 8));

        pickerEmoji.setShowing(true);
        pickerEmoji.onOpen(true, false);

        sheet.setOnDismissListener(d -> cleanup.run());
        sheet.setCustomView(root);
        try {
            showDialog(sheet, true, d -> cleanup.run());
        } catch (Throwable err) {
            FileLog.e(err);
            cleanup.run();
        }
    }

    private void toggleReactionOnMessage(ColgramFakeChatStore.FakeMessage msg, String emoticon, long docId) {
        if (msg == null) return;
        ColgramFakeChatStore.FakeMessage current = findStoredMessageById(msg.id);
        ColgramFakeChatStore.FakeMessage upd = (current != null ? current : msg).copy();
        boolean reactionAdded = ColgramFakeChatStore.toggleReaction(upd, emoticon, docId);

        // Optimistic immediate UI update so reaction pills render on the very same frame
        for (int i = 0; i < storedMessages.size(); i++) {
            if (storedMessages.get(i).id == upd.id) {
                storedMessages.set(i, upd);
                break;
            }
        }
        rebuildDisplayRowsAndRefresh(false);
        forceRefreshVisibleReactionCell(upd.id, emoticon, docId, reactionAdded);

        final Context ctx = getParentActivity();
        if (ctx != null && !destroyed && !ioExec.isShutdown()) {
            final Context appCtx = ctx.getApplicationContext();
            safeRunIo(() -> ColgramFakeChatStore.updateMessage(appCtx, upd));
        }
    }

    private void forceRefreshVisibleReactionCell(long rowId, String emoticon, long docId, boolean reactionAdded) {
        if (listView == null || rowId <= 0L) return;
        MessageObject updatedMo = messageObjectByRowId.get(rowId);
        if (updatedMo == null) return;
        updatedMo.reactionsChanged = true;
        updatedMo.forceUpdate = true;
        for (int i = 0, n = listView.getChildCount(); i < n; i++) {
            View child = listView.getChildAt(i);
            if (child instanceof ChatMessageCell) {
                ChatMessageCell cell = (ChatMessageCell) child;
                ColgramFakeChatStore.FakeMessage cellFm = findFakeMessageForCell(cell);
                if (cellFm != null && cellFm.id == rowId) {
                    int adapterPos = listView.getChildAdapterPosition(cell);
                    DisplayRow row = (chatAdapter != null && adapterPos >= 0) ? chatAdapter.getRow(adapterPos) : null;
                    boolean bottomNear = row != null && row.bottomNear;
                    boolean topNear = row != null && row.topNear;
                    boolean firstInChat = row != null && row.firstInChat;
                    cell.setTag(row != null ? row.fakeMessage : cellFm);
                    cell.setMessageObject(updatedMo, null, bottomNear, topNear, firstInChat);
                    cell.requestLayout();
                    cell.invalidate();
                    playReactionBurstSpring(cell, row != null ? row.fakeMessage : cellFm, emoticon, docId, reactionAdded);
                    break;
                }
            }
        }
    }

    private void clearActiveReactionBursts() {
        for (int i = activeReactionBursts.size() - 1; i >= 0; i--) {
            View v = activeReactionBursts.get(i);
            if (v instanceof FakeReactionBurstView) {
                ((FakeReactionBurstView) v).cancelAndCleanup();
            }
            if (v != null && v.getParent() instanceof ViewGroup) {
                ((ViewGroup) v.getParent()).removeView(v);
            }
        }
        activeReactionBursts.clear();
    }

    private void playReactionBurstSpring(
            ChatMessageCell cell, ColgramFakeChatStore.FakeMessage fm,
            String emoticon, long docId, boolean reactionAdded) {
        if (destroyed || cell == null) return;
        try {
            cell.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        } catch (Throwable ignored) {}
        if (!SharedConfig.animationsEnabled()) {
            return;
        }
        // Crisp tactile spring bounce on the message cell itself
        cell.setPivotX(fm != null && fm.isOut ? cell.getWidth() * 0.82f : cell.getWidth() * 0.18f);
        cell.setPivotY(Math.max(0f, cell.getHeight() - AndroidUtilities.dp(14)));
        cell.setScaleX(reactionAdded ? 0.972f : 0.986f);
        cell.setScaleY(reactionAdded ? 0.972f : 0.986f);
        SpringAnimation sx = new SpringAnimation(cell, SpringAnimation.SCALE_X, 1.0f);
        sx.getSpring().setStiffness(SpringForce.STIFFNESS_HIGH).setDampingRatio(SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY);
        sx.addEndListener((anim, canceled, value, velocity) -> cell.setScaleX(1.0f));
        SpringAnimation sy = new SpringAnimation(cell, SpringAnimation.SCALE_Y, 1.0f);
        sy.getSpring().setStiffness(SpringForce.STIFFNESS_HIGH).setDampingRatio(SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY);
        sy.addEndListener((anim, canceled, value, velocity) -> cell.setScaleY(1.0f));
        sx.start();
        sy.start();

        if (!reactionAdded || contentView == null || listView == null || getParentActivity() == null) {
            return;
        }
        int burstSize = AndroidUtilities.dp(64);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton, fakeChatThemeProvider);
        FakeReactionBurstView burst = new FakeReactionBurstView(
                getParentActivity(), currentAccount, emoticon, docId, accent);
        float centerX = listView.getX() + cell.getX()
                + (fm != null && fm.isOut
                ? Math.max(AndroidUtilities.dp(48), cell.getWidth() - AndroidUtilities.dp(64))
                : Math.min(Math.max(AndroidUtilities.dp(48), cell.getWidth() - AndroidUtilities.dp(48)), AndroidUtilities.dp(88)));
        float centerY = listView.getY() + cell.getY() + Math.max(AndroidUtilities.dp(20), cell.getHeight() - AndroidUtilities.dp(18));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(burstSize, burstSize, Gravity.LEFT | Gravity.TOP);
        lp.leftMargin = Math.max(0, Math.round(centerX - burstSize * 0.5f));
        lp.topMargin = Math.max(0, Math.round(centerY - burstSize * 0.5f));
        contentView.addView(burst, lp);
        activeReactionBursts.add(burst);
        burst.startSpringBurst(() -> {
            activeReactionBursts.remove(burst);
            if (burst.getParent() instanceof ViewGroup) {
                ((ViewGroup) burst.getParent()).removeView(burst);
            }
        });
    }

    private static final class FakeReactionBurstView extends View {
        private static final int SPARKLE_COUNT = 6;
        private final Paint sparklePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Drawable unicodeDrawable;
        private final AnimatedEmojiDrawable animatedDrawable;
        private SpringAnimation scaleSpring;
        private ValueAnimator floatAnimator;
        private float burstScale = 0.32f;
        private float burstProgress = 0f;
        private boolean finished;

        FakeReactionBurstView(Context context, int account, String emoticon, long docId, int accentColor) {
            super(context);
            sparklePaint.setStyle(Paint.Style.FILL);
            sparklePaint.setColor(accentColor);
            if (docId != 0L) {
                animatedDrawable = AnimatedEmojiDrawable.make(account, AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES, docId);
                unicodeDrawable = null;
            } else {
                animatedDrawable = null;
                unicodeDrawable = !TextUtils.isEmpty(emoticon) ? Emoji.getEmojiBigDrawable(emoticon) : null;
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (animatedDrawable != null) {
                animatedDrawable.addView(this);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            cancelAndCleanup();
        }

        void cancelAndCleanup() {
            finished = true;
            if (scaleSpring != null) {
                try { scaleSpring.cancel(); } catch (Throwable ignored) {}
                scaleSpring = null;
            }
            if (floatAnimator != null) {
                try { floatAnimator.cancel(); } catch (Throwable ignored) {}
                floatAnimator = null;
            }
            if (animatedDrawable != null) {
                try { animatedDrawable.removeView(this); } catch (Throwable ignored) {}
            }
        }

        void startSpringBurst(final Runnable onDone) {
            scaleSpring = new SpringAnimation(new FloatValueHolder(32f));
            scaleSpring.setSpring(new SpringForce(100f)
                    .setStiffness(SpringForce.STIFFNESS_MEDIUM)
                    .setDampingRatio(SpringForce.DAMPING_RATIO_LOW_BOUNCY));
            scaleSpring.addUpdateListener((anim, value, velocity) -> {
                burstScale = Math.max(0.15f, value / 100f);
                invalidate();
            });
            scaleSpring.start();

            floatAnimator = ValueAnimator.ofFloat(0f, 1f);
            floatAnimator.setDuration(440L);
            floatAnimator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
            floatAnimator.addUpdateListener(anim -> {
                burstProgress = (Float) anim.getAnimatedValue();
                setTranslationY(-AndroidUtilities.dp(30) * burstProgress);
                float alpha = burstProgress < 0.65f ? 1f : Math.max(0f, 1f - (burstProgress - 0.65f) / 0.35f);
                setAlpha(alpha);
                invalidate();
            });
            floatAnimator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (finished) return;
                    cancelAndCleanup();
                    if (onDone != null) {
                        onDone.run();
                    }
                }
            });
            floatAnimator.start();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = w * 0.5f;
            float cy = h * 0.5f;

            // Radial accent sparkles
            float ringRadius = AndroidUtilities.dp(10) + AndroidUtilities.dp(18) * burstProgress;
            float dotRadius = AndroidUtilities.dpf2(2.6f) * (1f - burstProgress * 0.72f);
            if (dotRadius > 0.3f) {
                sparklePaint.setAlpha((int) (220 * (1f - burstProgress)));
                for (int i = 0; i < SPARKLE_COUNT; i++) {
                    double angle = (Math.PI * 2.0 * i) / SPARKLE_COUNT - Math.PI / 6.0;
                    float sx = cx + (float) Math.cos(angle) * ringRadius;
                    float sy = cy + (float) Math.sin(angle) * ringRadius;
                    canvas.drawCircle(sx, sy, dotRadius, sparklePaint);
                }
            }

            Drawable active = animatedDrawable != null ? animatedDrawable : unicodeDrawable;
            if (active != null) {
                int half = Math.round(AndroidUtilities.dp(15) * burstScale);
                canvas.save();
                active.setBounds(
                        Math.round(cx - half),
                        Math.round(cy - half),
                        Math.round(cx + half),
                        Math.round(cy + half));
                active.draw(canvas);
                canvas.restore();
            }
        }
    }

    private void showReadStatePicker(final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null) return;
        String[] labels = new String[]{
                "2 галочки (Прочитано)",
                "1 галочка (Отправлено)",
                "Часы (Отправляется)",
                "Ошибка отправки (!)"
        };
        int[] states = new int[]{
                ColgramFakeChatStore.READ_READ,
                ColgramFakeChatStore.READ_SENT,
                ColgramFakeChatStore.READ_SENDING,
                ColgramFakeChatStore.READ_ERROR
        };
        int cur = 0;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == msg.readState) {
                cur = i;
                break;
            }
        }
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_seen,
                "Статус доставки (галочки)", null, labels, cur, idx -> {
                    if (idx < 0 || idx >= states.length) return;
                    ColgramFakeChatStore.FakeMessage upd = msg.copy();
                    upd.readState = states[idx];
                    updateMessageAsync(upd);
                });
    }

    private void showForwardFromSheet(final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать пользователя Telegram", "Подтянет настоящее имя из Telegram", R.drawable.msg_contacts));
        items.add(ColgramUiKit.ChoiceItem.of("Ввести имя вручную", "Любой произвольный автор пересылки", R.drawable.msg_edit));
        if (!TextUtils.isEmpty(msg.fwdFromName) || msg.fwdFromUserId > 0L) {
            items.add(ColgramUiKit.ChoiceItem.destructive("Убрать пометку «Переслано от»", null, R.drawable.msg_delete));
        }

        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_forward,
                "Переслано от...", null, items, idx -> {
                    if (idx == 0) {
                        Bundle args = new Bundle();
                        args.putBoolean("onlySelect", true);
                        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_USERS_ONLY);
                        args.putBoolean("allowGlobalSearch", true);
                        args.putBoolean("checkCanWrite", false);
                        DialogsActivity picker = new DialogsActivity(args);
                        picker.setDelegate((fragment, dids, text, param, notify, sched, rep, topics) -> {
                            if (dids == null || dids.isEmpty()) return false;
                            long uid = dids.get(0).dialogId;
                            if (uid > 0L) {
                                TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(uid);
                                ColgramFakeChatStore.FakeMessage upd = msg.copy();
                                upd.fwdFromUserId = uid;
                                upd.fwdFromName = u != null ? UserObject.getUserName(u) : ("User " + uid);
                                updateMessageAsync(upd);
                            }
                            fragment.finishFragment();
                            return true;
                        });
                        presentFragment(picker);
                    } else if (idx == 1) {
                        ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_forward,
                                "Имя автора пересылки", null, "Например: Pavel Durov",
                                msg.fwdFromName, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                                false, false, true, "Сохранить",
                                val -> {
                                    ColgramFakeChatStore.FakeMessage upd = msg.copy();
                                    upd.fwdFromUserId = 0L;
                                    upd.fwdFromName = val == null ? "" : val.trim();
                                    updateMessageAsync(upd);
                                }, null, null);
                    } else if (idx == 2) {
                        ColgramFakeChatStore.FakeMessage upd = msg.copy();
                        upd.fwdFromUserId = 0L;
                        upd.fwdFromName = "";
                        updateMessageAsync(upd);
                    }
                });
    }

    private interface OnTimestampPicked {
        void onPicked(int epochSec);
    }

    private void pickDateTime(int initialSec, final OnTimestampPicked cb) {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || destroyed || cb == null) return;
        final Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis((initialSec > 0 ? (long) initialSec : (System.currentTimeMillis() / 1000L)) * 1000L);
        DatePickerDialog dpd = new DatePickerDialog(act, (view, year, month, day) -> {
            if (destroyed || act.isFinishing() || act.isDestroyed()) return;
            cal.set(Calendar.YEAR, year);
            cal.set(Calendar.MONTH, month);
            cal.set(Calendar.DAY_OF_MONTH, day);
            TimePickerDialog tpd = new TimePickerDialog(act, (tpView, hour, minute) -> {
                if (destroyed) return;
                cal.set(Calendar.HOUR_OF_DAY, hour);
                cal.set(Calendar.MINUTE, minute);
                cal.set(Calendar.SECOND, 0);
                cb.onPicked((int) (cal.getTimeInMillis() / 1000L));
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true);
            try {
                tpd.show();
            } catch (Throwable ignored) {}
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
        try {
            dpd.show();
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Async Store Mutations & MessageObject Construction (ALL 8 Traps Honored!)
    // -------------------------------------------------------------------------

    private void reloadMessagesAsync(final boolean scrollBottom) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || thread == null || ioExec.isShutdown()) return;
        final Context appCtx = ctx.getApplicationContext();
        final long tid = thread.id;
        safeRunIo(() -> {
            List<ColgramFakeChatStore.FakeMessage> loaded = ColgramFakeChatStore.listMessages(appCtx, tid);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                storedMessages.clear();
                storedMessages.addAll(loaded);
                rebuildDisplayRowsAndRefresh(scrollBottom);
            });
        });
    }

    private void insertMessageAsync(final ColgramFakeChatStore.FakeMessage msg) {
        insertMessageAsync(msg, false);
    }

    private void insertMessageAsync(final ColgramFakeChatStore.FakeMessage msg, final boolean playSound) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        final Context appCtx = ctx.getApplicationContext();
        safeRunIo(() -> {
            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(appCtx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || inserted == null) return;
                storedMessages.add(inserted);
                ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                rebuildDisplayRowsAndRefresh(true);
                if (playSound) {
                    playLocalChatSound(inserted.isOut);
                }
            });
        });
    }

    private void duplicateMessageAsync(final long msgId) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        final Context appCtx = ctx.getApplicationContext();
        safeRunIo(() -> {
            ColgramFakeChatStore.FakeMessage dup = ColgramFakeChatStore.duplicateMessage(appCtx, msgId);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || dup == null) return;
                storedMessages.add(dup);
                ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                rebuildDisplayRowsAndRefresh(true);
            });
        });
    }

    private void updateMessageAsync(final ColgramFakeChatStore.FakeMessage msg) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        final Context appCtx = ctx.getApplicationContext();
        safeRunIo(() -> {
            boolean ok = ColgramFakeChatStore.updateMessage(appCtx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || !ok) return;
                for (int i = 0; i < storedMessages.size(); i++) {
                    if (storedMessages.get(i).id == msg.id) {
                        storedMessages.set(i, msg);
                        break;
                    }
                }
                ColgramFakeChatStore.sortMessagesChronologically(storedMessages);
                rebuildDisplayRowsAndRefresh(false);
            });
        });
    }

    private void deleteMessageAsync(final long msgId) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        final Context appCtx = ctx.getApplicationContext();
        safeRunIo(() -> {
            boolean ok = ColgramFakeChatStore.deleteMessage(appCtx, msgId);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || !ok) return;
                for (int i = storedMessages.size() - 1; i >= 0; i--) {
                    if (storedMessages.get(i).id == msgId) {
                        storedMessages.remove(i);
                        break;
                    }
                }
                if (replyingToMessage != null && replyingToMessage.id == msgId) clearReplyOrEditState();
                if (editingMessage != null && editingMessage.id == msgId) clearReplyOrEditState();
                if (thread != null && thread.pinnedMsgId == msgId) thread.pinnedMsgId = 0L;
                rebuildDisplayRowsAndRefresh(false);
            });
        });
    }

    private void rebuildDisplayRowsAndRefresh(boolean scrollToBottom) {
        final List<DisplayRow> oldRows = new ArrayList<>(displayRows);
        final List<DisplayRow> newRows = new ArrayList<>();
        messageObjectByRowId.clear();

        if (thread == null) {
            displayRows.clear();
            if (chatAdapter != null) chatAdapter.notifyDataSetChanged();
            return;
        }

        ColgramFakeChatStore.sortMessagesChronologically(storedMessages);

        final long selfUserId = UserConfig.getInstance(currentAccount).getClientUserId();
        final long syntheticPeerId = thread.resolveSyntheticPeerId(selfUserId); // Trap #2!
        final String selfName = resolveSelfDisplayName();
        final String peerName = resolvePeerDisplayName();

        HashMap<Long, TLRPC.User> usersMap = buildUsersMap(selfUserId, syntheticPeerId, peerName);
        HashMap<Long, TLRPC.Chat> chatsMap = buildChatsMap(syntheticPeerId, peerName);

        // Pass 1: Build lookup map for ALL stored messages first so out-of-order / backdated replies resolve cleanly
        Map<Long, ColgramFakeChatStore.FakeMessage> storedById = new HashMap<>(storedMessages.size() * 2 + 4);
        for (int i = 0; i < storedMessages.size(); i++) {
            ColgramFakeChatStore.FakeMessage fm = storedMessages.get(i);
            if (fm == null) continue;
            storedById.put(fm.id, fm);
            String kind = ColgramFakeChatStore.normalizeMsgKind(fm.msgKind);
            if (ColgramFakeChatStore.KIND_DATE_OVERRIDE.equals(kind)
                    || ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(kind)) {
                continue;
            }
            MessageObject baseMo = buildMessageObject(fm, syntheticPeerId, selfUserId, selfName, peerName,
                    usersMap, chatsMap, null, null);
            if (baseMo != null) {
                messageObjectByRowId.put(fm.id, baseMo);
            }
        }

        // Pass 2: Emit rows with fully-linked replies (including deleted-target "Удалённое сообщение" stubs)
        String lastDayKey = null;
        Calendar cal = Calendar.getInstance();

        for (int i = 0; i < storedMessages.size(); i++) {
            ColgramFakeChatStore.FakeMessage fm = storedMessages.get(i);
            if (fm == null) continue;
            String kind = ColgramFakeChatStore.normalizeMsgKind(fm.msgKind);

            // Auto date divider whenever calendar day changes
            if (!ColgramFakeChatStore.KIND_DATE_OVERRIDE.equals(kind)
                    && !ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(kind)
                    && fm.dateSec > 0) {
                cal.setTimeInMillis((long) fm.dateSec * 1000L);
                String dayKey = cal.get(Calendar.YEAR) + "-" + cal.get(Calendar.DAY_OF_YEAR);
                if (!dayKey.equals(lastDayKey)) {
                    lastDayKey = dayKey;
                    newRows.add(new DisplayRow(VIEW_TYPE_ACTION, null, null, fm.dateSec, null));
                }
            }

            if (ColgramFakeChatStore.KIND_DATE_OVERRIDE.equals(kind)) {
                newRows.add(new DisplayRow(VIEW_TYPE_ACTION, fm, null, 0,
                        TextUtils.isEmpty(fm.text) ? LocaleController.formatDateChat(fm.dateSec) : fm.text));
                continue;
            }

            if (ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(kind)) {
                String unreadLabel = TextUtils.isEmpty(fm.text)
                        ? LocaleController.getString(R.string.UnreadMessages) : fm.text;
                newRows.add(new DisplayRow(VIEW_TYPE_UNREAD, fm, null, 0, unreadLabel));
                continue;
            }

            MessageObject mo;
            if (fm.replyToMsgId > 0L) {
                MessageObject replyMo = messageObjectByRowId.get(fm.replyToMsgId);
                ColgramFakeChatStore.FakeMessage replyFm = storedById.get(fm.replyToMsgId);
                if (replyMo == null) {
                    replyMo = buildDeletedReplyStub(fm, syntheticPeerId, selfUserId, peerName, usersMap, chatsMap);
                }
                mo = buildMessageObject(fm, syntheticPeerId, selfUserId, selfName, peerName,
                        usersMap, chatsMap, replyMo, replyFm);
                if (mo != null) {
                    messageObjectByRowId.put(fm.id, mo);
                }
            } else {
                mo = messageObjectByRowId.get(fm.id);
            }

            if (mo != null) {
                int viewType = (mo.contentType == 1) ? VIEW_TYPE_ACTION : VIEW_TYPE_MESSAGE;
                newRows.add(new DisplayRow(viewType, fm, mo, 0, null));
            }
        }

        // Compute Telegram-identical bubble grouping (topNear, bottomNear, firstInChat ignoring index-0 date divider!)
        int firstMessageIdx = -1;
        for (int i = 0; i < newRows.size(); i++) {
            if (newRows.get(i).viewType == VIEW_TYPE_MESSAGE) {
                firstMessageIdx = i;
                break;
            }
        }
        for (int i = 0; i < newRows.size(); i++) {
            DisplayRow cur = newRows.get(i);
            cur.firstInChat = (i == firstMessageIdx);
            if (cur.viewType == VIEW_TYPE_MESSAGE && cur.fakeMessage != null) {
                if (i > 0) {
                    DisplayRow prev = newRows.get(i - 1);
                    cur.topNear = isSameBubbleGroup(prev, cur, thread.isGroup());
                }
                if (i + 1 < newRows.size()) {
                    DisplayRow next = newRows.get(i + 1);
                    cur.bottomNear = isSameBubbleGroup(cur, next, thread.isGroup());
                }
            }
            cur.computeContentHash();
        }

        displayRows.clear();
        displayRows.addAll(newRows);

        if (chatAdapter != null) {
            if (oldRows.isEmpty() || newRows.isEmpty()) {
                chatAdapter.notifyDataSetChanged();
            } else {
                // Adapter renders displayRows in reverse order (adapterPos = size - 1 - idx)
                DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                    @Override
                    public int getOldListSize() {
                        return oldRows.size();
                    }

                    @Override
                    public int getNewListSize() {
                        return newRows.size();
                    }

                    @Override
                    public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
                        DisplayRow o = oldRows.get(oldRows.size() - 1 - oldItemPosition);
                        DisplayRow n = newRows.get(newRows.size() - 1 - newItemPosition);
                        return o.stableId == n.stableId && o.viewType == n.viewType;
                    }

                    @Override
                    public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
                        DisplayRow o = oldRows.get(oldRows.size() - 1 - oldItemPosition);
                        DisplayRow n = newRows.get(newRows.size() - 1 - newItemPosition);
                        return o.contentHash == n.contentHash;
                    }
                }, false);
                diff.dispatchUpdatesTo(chatAdapter);
            }
        }
        updatePinnedBanner();
        if (selectionState.isActive()) {
            selectionState.retainExisting(storedById.keySet());
            if (!selectionState.isActive()) {
                exitSelectionMode(false);
            } else {
                updateSelectionActionModeUi(false);
                updateVisibleSelectionCells(false);
            }
        }
        invalidateFakeGlassBlur();
        if (scrollToBottom && listView != null && !displayRows.isEmpty()) {
            listView.scrollToPosition(0);
        }
    }

    private MessageObject buildDeletedReplyStub(ColgramFakeChatStore.FakeMessage referringMsg,
                                                long syntheticPeerId, long selfUserId, String peerName,
                                                HashMap<Long, TLRPC.User> usersMap,
                                                HashMap<Long, TLRPC.Chat> chatsMap) {
        TLRPC.TL_message deletedMsg = new TLRPC.TL_message();
        deletedMsg.id = ColgramFakeChatStore.toSyntheticMessageId(referringMsg.replyToMsgId);
        deletedMsg.dialog_id = syntheticPeerId;
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = syntheticPeerId;
        deletedMsg.peer_id = peer;
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = syntheticPeerId;
        deletedMsg.from_id = from;
        deletedMsg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        deletedMsg.out = false;
        deletedMsg.date = referringMsg.dateSec;
        deletedMsg.message = "Удалённое сообщение";
        deletedMsg.media = new TLRPC.TL_messageMediaEmpty();
        deletedMsg.media_unread = false;
        MessageObject stub = new MessageObject(currentAccount, deletedMsg, null, usersMap, chatsMap, null, null, false, false, 0L);
        stub.viewsReloaded = true;
        String fallbackName = referringMsg.getReplyDeletedFallbackName();
        stub.customName = !TextUtils.isEmpty(fallbackName) ? fallbackName : "Удалённое сообщение";
        return stub;
    }

    private static boolean isSameBubbleGroup(DisplayRow a, DisplayRow b, boolean isGroup) {
        if (a == null || b == null) return false;
        if (a.viewType != VIEW_TYPE_MESSAGE || b.viewType != VIEW_TYPE_MESSAGE) return false;
        if (a.fakeMessage == null || b.fakeMessage == null) return false;
        if (!ColgramFakeChatStore.KIND_MESSAGE.equals(a.fakeMessage.msgKind)
                || !ColgramFakeChatStore.KIND_MESSAGE.equals(b.fakeMessage.msgKind)) {
            return false;
        }
        if (a.fakeMessage.isOut != b.fakeMessage.isOut) return false;
        if (a.fakeMessage.fwdFromUserId != b.fakeMessage.fwdFromUserId) return false;
        String fa = a.fakeMessage.fwdFromName == null ? "" : a.fakeMessage.fwdFromName;
        String fb = b.fakeMessage.fwdFromName == null ? "" : b.fakeMessage.fwdFromName;
        if (!fa.equals(fb)) return false;
        if (isGroup && !a.fakeMessage.isOut) {
            if (a.fakeMessage.senderUserId != b.fakeMessage.senderUserId) return false;
            String sa = a.fakeMessage.senderName == null ? "" : a.fakeMessage.senderName;
            String sb = b.fakeMessage.senderName == null ? "" : b.fakeMessage.senderName;
            if (!sa.equals(sb)) return false;
        }
        return Math.abs(b.fakeMessage.dateSec - a.fakeMessage.dateSec) <= 300;
    }

    private ColgramFakeChatStore.FakeMessage findStoredMessageById(long id) {
        for (int i = 0; i < storedMessages.size(); i++) {
            if (storedMessages.get(i).id == id) return storedMessages.get(i);
        }
        return null;
    }

    private static long resolveSyntheticGroupSenderId(ColgramFakeChatStore.FakeMessage fm, long fallbackPeerId) {
        if (fm == null) return fallbackPeerId;
        if (fm.senderUserId > 0L) return fm.senderUserId;
        if (!TextUtils.isEmpty(fm.senderName)) {
            long h = Math.abs((long) fm.senderName.trim().hashCode()) % 90_000_000L;
            return ColgramFakeChatStore.SYNTHETIC_PEER_BASE + 10_000_000L + h + 1L;
        }
        return fallbackPeerId;
    }

    private HashMap<Long, TLRPC.Chat> buildChatsMap(long syntheticPeerId, String peerName) {
        HashMap<Long, TLRPC.Chat> map = new HashMap<>();
        if (thread == null || !thread.isChatDialog()) return map;
        long realChatId = thread.resolveRealChatId();
        TLRPC.Chat realChat = realChatId > 0L
                ? MessagesController.getInstance(currentAccount).getChat(realChatId)
                : null;
        long targetChatId = realChatId > 0L ? realChatId : syntheticPeerId;
        if (realChat != null && !thread.shouldUseSyntheticProfile()) {
            map.put(realChat.id, realChat);
        } else if (thread.isChannel()) {
            TLRPC.TL_channel ch = new TLRPC.TL_channel();
            ch.id = targetChatId;
            ch.title = peerName;
            ch.broadcast = true;
            ch.verified = thread.verified;
            ch.username = thread.customUsername;
            ch.participants_count = Math.max(0, thread.memberCount);
            if (realChat != null) ch.photo = realChat.photo;
            map.put(targetChatId, ch);
        } else {
            TLRPC.TL_chat ch = new TLRPC.TL_chat();
            ch.id = targetChatId;
            ch.title = peerName;
            ch.participants_count = Math.max(0, thread.memberCount);
            if (realChat != null) ch.photo = realChat.photo;
            map.put(targetChatId, ch);
        }
        return map;
    }

    private HashMap<Long, TLRPC.User> buildUsersMap(long selfUserId, long syntheticPeerId, String peerName) {
        HashMap<Long, TLRPC.User> map = new HashMap<>();
        TLRPC.User selfUser = UserConfig.getInstance(currentAccount).getCurrentUser();
        if (selfUser != null) {
            map.put(selfUser.id, selfUser);
        }
        TLRPC.User realUser = (thread != null && thread.realUserId > 0L && !thread.isChatDialog())
                ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                : null;
        if (realUser != null && syntheticPeerId == realUser.id) {
            map.put(realUser.id, realUser);
        } else {
            TLRPC.TL_user synth = new TLRPC.TL_user();
            synth.id = syntheticPeerId;
            synth.first_name = peerName;
            synth.last_name = "";
            synth.username = thread != null ? thread.customUsername : "";
            synth.verified = thread != null && thread.verified;
            synth.premium = thread != null && thread.premium;
            map.put(syntheticPeerId, synth);
        }
        if (thread != null && thread.isGroup()) {
            MessagesController mc = MessagesController.getInstance(currentAccount);
            for (int i = 0; i < storedMessages.size(); i++) {
                ColgramFakeChatStore.FakeMessage fm = storedMessages.get(i);
                if (fm == null || fm.isOut) continue;
                long sid = resolveSyntheticGroupSenderId(fm, syntheticPeerId);
                if (map.containsKey(sid)) continue;
                TLRPC.User realSender = fm.senderUserId > 0L ? mc.getUser(fm.senderUserId) : null;
                if (realSender != null && (TextUtils.isEmpty(fm.senderName)
                        || fm.senderName.equals(UserObject.getUserName(realSender)))) {
                    map.put(realSender.id, realSender);
                } else {
                    TLRPC.TL_user gs = new TLRPC.TL_user();
                    gs.id = sid;
                    gs.first_name = !TextUtils.isEmpty(fm.senderName) ? fm.senderName : peerName;
                    gs.last_name = "";
                    if (realSender != null) {
                        gs.photo = realSender.photo;
                        gs.verified = realSender.verified;
                        gs.premium = realSender.premium;
                    }
                    map.put(sid, gs);
                }
            }
        }
        return map;
    }

    /**
     * Constructs a genuine Telegram `MessageObject` honoring ALL 8 verified 12.10.6 traps from `#971`
     * plus full DM, Group/Supergroup, and Channel rendering.
     */
    private MessageObject buildMessageObject(
            ColgramFakeChatStore.FakeMessage fm,
            long syntheticPeerId,
            long selfUserId,
            String selfName,
            String peerName,
            HashMap<Long, TLRPC.User> usersMap,
            HashMap<Long, TLRPC.Chat> chatsMap,
            MessageObject replyMo,
            ColgramFakeChatStore.FakeMessage replyFm) {

        final String kind = ColgramFakeChatStore.normalizeMsgKind(fm.msgKind);
        // Trap #1: strictly negative synthetic message ID (`msg.id = -rowId`)
        final int syntheticMsgId = ColgramFakeChatStore.toSyntheticMessageId(fm.id);

        final boolean isGroup = thread != null && thread.isGroup();
        final boolean isChannel = thread != null && thread.isChannel();
        final long realChatId = (isGroup || isChannel) ? thread.resolveRealChatId() : 0L;
        final TLRPC.Chat realChat = realChatId > 0L
                ? MessagesController.getInstance(currentAccount).getChat(realChatId)
                : null;
        final long chatId = (isGroup || isChannel)
                ? (realChatId > 0L ? realChatId : syntheticPeerId)
                : 0L;

        TLRPC.Peer dialogPeer;
        long dialogIdForMsg;
        if (isChannel || (isGroup && realChat != null && ChatObject.isMegagroup(realChat))) {
            TLRPC.TL_peerChannel pc = new TLRPC.TL_peerChannel();
            pc.channel_id = chatId;
            dialogPeer = pc;
            dialogIdForMsg = -chatId;
        } else if (isGroup) {
            TLRPC.TL_peerChat pc = new TLRPC.TL_peerChat();
            pc.chat_id = chatId;
            dialogPeer = pc;
            dialogIdForMsg = -chatId;
        } else {
            TLRPC.TL_peerUser pu = new TLRPC.TL_peerUser();
            pu.user_id = syntheticPeerId; // Trap #2: never collides with selfUserId!
            dialogPeer = pu;
            dialogIdForMsg = syntheticPeerId;
        }

        TLRPC.Peer fromPeer = null;
        long groupSenderId = 0L;
        if (!isChannel) {
            TLRPC.TL_peerUser fp = new TLRPC.TL_peerUser();
            if (fm.isOut) {
                fp.user_id = selfUserId;
            } else if (isGroup) {
                groupSenderId = resolveSyntheticGroupSenderId(fm, syntheticPeerId);
                fp.user_id = groupSenderId;
            } else {
                fp.user_id = syntheticPeerId;
            }
            fromPeer = fp;
        }

        if (ColgramFakeChatStore.KIND_SERVICE_CALL.equals(kind)
                || ColgramFakeChatStore.KIND_SERVICE_PIN.equals(kind)
                || ColgramFakeChatStore.KIND_SERVICE_CUSTOM.equals(kind)) {
            TLRPC.TL_messageService svc = new TLRPC.TL_messageService();
            svc.id = syntheticMsgId;
            svc.dialog_id = dialogIdForMsg;
            svc.peer_id = dialogPeer;
            if (fromPeer != null) {
                svc.from_id = fromPeer;
                svc.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            }
            svc.out = fm.isOut;
            svc.unread = false;
            svc.media_unread = false;
            svc.date = fm.dateSec;
            svc.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;

            if (ColgramFakeChatStore.KIND_SERVICE_CALL.equals(kind)) {
                TLRPC.TL_messageActionPhoneCall call = new TLRPC.TL_messageActionPhoneCall();
                call.call_id = Math.abs(fm.id) + 1000L;
                call.duration = fm.mediaDuration;
                if (fm.mediaDuration > 0) {
                    call.flags |= 2;
                    call.reason = new TLRPC.TL_phoneCallDiscardReasonHangup();
                    call.flags |= 1;
                } else if (ColgramFakeChatStore.SERVICE_CALL_MISSED.equals(fm.serviceType)) {
                    call.reason = new TLRPC.TL_phoneCallDiscardReasonMissed();
                    call.flags |= 1;
                } else {
                    call.reason = new TLRPC.TL_phoneCallDiscardReasonBusy();
                    call.flags |= 1;
                }
                svc.action = call;
            } else if (ColgramFakeChatStore.KIND_SERVICE_PIN.equals(kind)) {
                svc.action = new TLRPC.TL_messageActionPinMessage();
                if (replyMo != null) {
                    svc.flags |= TLRPC.MESSAGE_FLAG_REPLY;
                    TLRPC.TL_messageReplyHeader rh = new TLRPC.TL_messageReplyHeader();
                    rh.flags |= 16;
                    rh.reply_to_msg_id = replyMo.getId();
                    svc.reply_to = rh;
                }
            } else {
                TLRPC.TL_messageActionCustomAction ca = new TLRPC.TL_messageActionCustomAction();
                ca.message = TextUtils.isEmpty(fm.text) ? "Системное событие" : fm.text;
                svc.action = ca;
            }

            MessageObject svcMo = new MessageObject(currentAccount, svc, replyMo, usersMap, chatsMap, null, null, true, false, 0L);
            svcMo.viewsReloaded = true;
            return svcMo;
        }

        // Standard message (`TL_message`)
        TLRPC.TL_message msg = new TLRPC.TL_message();
        msg.id = syntheticMsgId; // Trap #1
        msg.dialog_id = dialogIdForMsg; // Trap #2
        msg.peer_id = dialogPeer;
        if (fromPeer != null) {
            msg.from_id = fromPeer;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        }
        if (isChannel) {
            msg.post = true;
            msg.out = false;
            if (fm.viewsCount > 0) {
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_VIEWS;
                msg.views = fm.viewsCount;
            }
        } else {
            msg.out = fm.isOut;
        }
        msg.date = fm.dateSec;
        msg.message = fm.text == null ? "" : fm.text;
        msg.send_state = fm.getTelegramSendState(); // Trap #1: SENT/SENDING/SEND_ERROR
        msg.unread = fm.isTelegramUnread();         // Trap #1: unread=false => 2 ticks; unread=true + id<=0 => 1 tick!
        // Trap #7 CRITICAL: NEVER let MediaController trigger markMessageContentAsRead RPC!
        msg.media_unread = false;

        // Trap #3: Edited badge
        if (fm.editDateSec > 0) {
            msg.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            msg.edit_date = fm.editDateSec;
            msg.edit_hide = false;
        }

        // Rich entities (all 12 types incl. custom_emoji)
        ArrayList<TLRPC.MessageEntity> tlEntities = toTlMessageEntities(fm.getEntities(), msg.message.length());
        if (!tlEntities.isEmpty()) {
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            msg.entities = tlEntities;
        }

        // Trap #4: Replies + Optional Quote Substring
        if (replyMo != null) {
            msg.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            TLRPC.TL_messageReplyHeader rh = new TLRPC.TL_messageReplyHeader();
            rh.flags |= 16;
            rh.reply_to_msg_id = replyMo.getId();
            String quoteText = fm.getReplyQuoteText();
            if (!TextUtils.isEmpty(quoteText)) {
                rh.flags |= (64 | 512);
                rh.quote = true;
                rh.quote_text = quoteText;
            }
            msg.reply_to = rh;
        }

        // Trap #5: Forwards
        if (fm.fwdFromUserId > 0L || !TextUtils.isEmpty(fm.fwdFromName)) {
            msg.flags |= TLRPC.MESSAGE_FLAG_FWD;
            TLRPC.TL_messageFwdHeader fwd = new TLRPC.TL_messageFwdHeader();
            fwd.date = fm.dateSec;
            TLRPC.User fwdUser = fm.fwdFromUserId > 0L
                    ? MessagesController.getInstance(currentAccount).getUser(fm.fwdFromUserId)
                    : null;
            if (fwdUser != null) {
                usersMap.put(fwdUser.id, fwdUser);
                fwd.flags |= 1;
                TLRPC.TL_peerUser fp = new TLRPC.TL_peerUser();
                fp.user_id = fwdUser.id;
                fwd.from_id = fp;
            } else {
                fwd.flags |= 32;
                fwd.from_name = !TextUtils.isEmpty(fm.fwdFromName) ? fm.fwdFromName : ("User " + fm.fwdFromUserId);
            }
            msg.fwd_from = fwd;
        }

        // Reactions (Unicode + Premium Custom Emoji — with MESSAGE_FLAG_REACTIONS bit 1048576!)
        List<ColgramFakeChatStore.FakeReaction> reactions = fm.getReactions();
        if (!reactions.isEmpty()) {
            TLRPC.TL_messageReactions mr = new TLRPC.TL_messageReactions();
            mr.flags |= 1;
            for (int r = 0; r < reactions.size(); r++) {
                ColgramFakeChatStore.FakeReaction fr = reactions.get(r);
                TLRPC.TL_reactionCount rc = new TLRPC.TL_reactionCount();
                rc.count = Math.max(1, fr.count);
                rc.chosen = fr.chosen;
                rc.chosen_order = fr.chosenOrder;
                if (fr.chosen) {
                    rc.flags |= 1;
                }
                if (fr.isCustom()) {
                    TLRPC.TL_reactionCustomEmoji ce = new TLRPC.TL_reactionCustomEmoji();
                    ce.document_id = fr.documentId;
                    rc.reaction = ce;
                } else {
                    TLRPC.TL_reactionEmoji ue = new TLRPC.TL_reactionEmoji();
                    ue.emoticon = fr.emoticon;
                    rc.reaction = ue;
                }
                mr.results.add(rc);
            }
            msg.reactions = mr;
            msg.flags |= 1048576;
        }

        // Media attachments (Traps #6, #7, #8)
        boolean hasLocalPhotoOrVideo = false;
        boolean isLocalVideo = false;
        boolean isRoundVideo = false;
        boolean hasStickerOrGifDoc = false;
        boolean stickerOrGifLocalExists = false;
        boolean stickerOrGifIsSticker = false;
        boolean stickerOrGifIsVideoSticker = false;
        if (ColgramFakeChatStore.MEDIA_PHOTO.equals(fm.mediaType) && !TextUtils.isEmpty(fm.mediaPath)) {
            // Trap #6: Local Photo with Integer.MIN_VALUE dc_id/volume_id (zero DC fetch!)
            TLRPC.TL_messageMediaPhoto mediaPhoto = new TLRPC.TL_messageMediaPhoto();
            mediaPhoto.flags |= 1;
            TLRPC.TL_photo photo = new TLRPC.TL_photo();
            photo.id = syntheticMsgId;
            photo.dc_id = Integer.MIN_VALUE;
            photo.date = fm.dateSec;
            TLRPC.TL_photoSize ps = new TLRPC.TL_photoSize();
            ps.type = "x";
            ps.w = fm.mediaW > 0 ? fm.mediaW : 1280;
            ps.h = fm.mediaH > 0 ? fm.mediaH : 960;
            ps.size = fm.mediaSize;
            TLRPC.TL_fileLocationToBeDeprecated loc = new TLRPC.TL_fileLocationToBeDeprecated();
            loc.volume_id = Integer.MIN_VALUE;
            loc.dc_id = Integer.MIN_VALUE;
            loc.local_id = syntheticMsgId;
            ps.location = loc;
            photo.sizes.add(ps);
            mediaPhoto.photo = photo;
            msg.media = mediaPhoto;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.attachPath = fm.mediaPath;
            hasLocalPhotoOrVideo = true;
        } else if (ColgramFakeChatStore.MEDIA_VIDEO.equals(fm.mediaType) && !TextUtils.isEmpty(fm.mediaPath)) {
            // Trap #6: Local Video with Integer.MIN_VALUE dc_id (zero DC fetch!)
            TLRPC.TL_messageMediaDocument mediaDoc = new TLRPC.TL_messageMediaDocument();
            mediaDoc.flags |= 1;
            TLRPC.TL_document doc = new TLRPC.TL_document();
            doc.id = syntheticMsgId;
            doc.dc_id = Integer.MIN_VALUE;
            doc.date = fm.dateSec;
            doc.mime_type = "video/mp4";
            doc.size = fm.mediaSize;
            doc.localPath = fm.mediaPath;
            doc.localThumbPath = fm.thumbPath;
            TLRPC.TL_documentAttributeVideo attrVid = new TLRPC.TL_documentAttributeVideo();
            isRoundVideo = "1".equals(fm.getServiceMeta().get("round"));
            attrVid.w = fm.mediaW > 0 ? fm.mediaW : (isRoundVideo ? 400 : 720);
            attrVid.h = fm.mediaH > 0 ? fm.mediaH : (isRoundVideo ? 400 : 1280);
            if (isRoundVideo) {
                attrVid.w = Math.min(1280, attrVid.w);
                attrVid.h = Math.min(1280, attrVid.h);
                attrVid.round_message = true;
            }
            attrVid.duration = Math.max(1, fm.mediaDuration);
            attrVid.supports_streaming = true;
            attrVid.flags |= 2;
            doc.attributes.add(attrVid);
            TLRPC.TL_photoSize thumbPs = new TLRPC.TL_photoSize();
            thumbPs.type = "m";
            thumbPs.w = attrVid.w;
            thumbPs.h = attrVid.h;
            TLRPC.TL_fileLocationToBeDeprecated tloc = new TLRPC.TL_fileLocationToBeDeprecated();
            tloc.volume_id = Integer.MIN_VALUE;
            tloc.dc_id = Integer.MIN_VALUE;
            tloc.local_id = syntheticMsgId;
            thumbPs.location = tloc;
            doc.thumbs.add(thumbPs);
            mediaDoc.document = doc;
            msg.media = mediaDoc;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.attachPath = fm.mediaPath;
            hasLocalPhotoOrVideo = true;
            isLocalVideo = true;
        } else if (ColgramFakeChatStore.MEDIA_VOICE.equals(fm.mediaType)) {
            // Trap #7: Local Voice Note with media_unread = false (zero markMessageContentAsRead RPC!)
            TLRPC.TL_messageMediaDocument mediaDoc = new TLRPC.TL_messageMediaDocument();
            mediaDoc.flags |= 1;
            TLRPC.TL_document doc = new TLRPC.TL_document();
            doc.id = syntheticMsgId;
            doc.dc_id = Integer.MIN_VALUE;
            doc.date = fm.dateSec;
            String lp = fm.mediaPath == null ? "" : fm.mediaPath.toLowerCase(Locale.US);
            if (lp.endsWith(".ogg") || lp.endsWith(".opus")) doc.mime_type = "audio/ogg";
            else if (lp.endsWith(".mp3")) doc.mime_type = "audio/mpeg";
            else if (lp.endsWith(".wav")) doc.mime_type = "audio/wav";
            else doc.mime_type = "audio/mp4";
            doc.size = fm.mediaSize;
            doc.localPath = fm.mediaPath;
            TLRPC.TL_documentAttributeAudio attrAudio = new TLRPC.TL_documentAttributeAudio();
            attrAudio.voice = true;
            attrAudio.flags = 1024 | 4;
            attrAudio.duration = Math.max(1, fm.mediaDuration);
            byte[] wf = fm.getWaveformBytes();
            if (wf.length == 0) {
                wf = ColgramFakeChatStore.generateSyntheticWaveform(fm.mediaDuration, fm.id);
            }
            attrAudio.waveform = wf;
            doc.attributes.add(attrAudio);
            mediaDoc.document = doc;
            msg.media = mediaDoc;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.attachPath = fm.mediaPath;
            msg.media_unread = false; // Trap #7 double-enforced!
        } else if (ColgramFakeChatStore.MEDIA_STICKER.equals(fm.mediaType)
                || ColgramFakeChatStore.MEDIA_GIF.equals(fm.mediaType)) {
            // Trap #8: Dual-layer Sticker & GIF reconstruction (`tlDocBlob` + structured metadata + local file)
            boolean isSticker = ColgramFakeChatStore.MEDIA_STICKER.equals(fm.mediaType);
            TLRPC.Document doc = buildStickerOrGifDocument(fm, syntheticMsgId, isSticker);
            if (doc != null) {
                TLRPC.TL_messageMediaDocument mediaDoc = new TLRPC.TL_messageMediaDocument();
                mediaDoc.flags |= 1;
                mediaDoc.document = doc;
                msg.media = mediaDoc;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
                boolean localExists = !TextUtils.isEmpty(fm.mediaPath) && new File(fm.mediaPath).isFile();
                if (localExists) {
                    doc.localPath = fm.mediaPath;
                    if (isSticker && !MessageObject.isVideoStickerDocument(doc)) {
                        msg.attachPath = fm.mediaPath;
                    }
                }
                hasStickerOrGifDoc = true;
                stickerOrGifLocalExists = localExists;
                stickerOrGifIsSticker = isSticker;
                stickerOrGifIsVideoSticker = isSticker && MessageObject.isVideoStickerDocument(doc);
            } else {
                msg.media = new TLRPC.TL_messageMediaEmpty();
            }
        } else if (ColgramFakeChatStore.MEDIA_FILE.equals(fm.mediaType) && !TextUtils.isEmpty(fm.mediaPath)) {
            TLRPC.TL_messageMediaDocument mediaDoc = new TLRPC.TL_messageMediaDocument();
            mediaDoc.flags |= 1;
            TLRPC.TL_document doc = new TLRPC.TL_document();
            doc.id = syntheticMsgId;
            doc.dc_id = Integer.MIN_VALUE;
            doc.date = fm.dateSec;
            doc.mime_type = !TextUtils.isEmpty(fm.mimeType) ? fm.mimeType : "application/octet-stream";
            doc.size = fm.mediaSize;
            doc.localPath = fm.mediaPath;
            TLRPC.TL_documentAttributeFilename fnAttr = new TLRPC.TL_documentAttributeFilename();
            String fn = fm.getFileName();
            if (TextUtils.isEmpty(fn)) {
                fn = new File(fm.mediaPath).getName();
            }
            fnAttr.file_name = fn;
            doc.attributes.add(fnAttr);
            mediaDoc.document = doc;
            msg.media = mediaDoc;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.attachPath = fm.mediaPath;
        } else if (ColgramFakeChatStore.MEDIA_AUDIO.equals(fm.mediaType) && !TextUtils.isEmpty(fm.mediaPath)) {
            TLRPC.TL_messageMediaDocument mediaDoc = new TLRPC.TL_messageMediaDocument();
            mediaDoc.flags |= 1;
            TLRPC.TL_document doc = new TLRPC.TL_document();
            doc.id = syntheticMsgId;
            doc.dc_id = Integer.MIN_VALUE;
            doc.date = fm.dateSec;
            doc.mime_type = !TextUtils.isEmpty(fm.mimeType) ? fm.mimeType : "audio/mpeg";
            doc.size = fm.mediaSize;
            doc.localPath = fm.mediaPath;
            TLRPC.TL_documentAttributeAudio attrAudio = new TLRPC.TL_documentAttributeAudio();
            attrAudio.voice = false;
            attrAudio.duration = Math.max(1, fm.mediaDuration);
            String title = fm.getAudioTitle();
            String performer = fm.getAudioPerformer();
            if (!TextUtils.isEmpty(title)) {
                attrAudio.title = title;
                attrAudio.flags |= 1;
            }
            if (!TextUtils.isEmpty(performer)) {
                attrAudio.performer = performer;
                attrAudio.flags |= 2;
            }
            doc.attributes.add(attrAudio);
            String fn = fm.getFileName();
            if (!TextUtils.isEmpty(fn)) {
                TLRPC.TL_documentAttributeFilename fnAttr = new TLRPC.TL_documentAttributeFilename();
                fnAttr.file_name = fn;
                doc.attributes.add(fnAttr);
            }
            mediaDoc.document = doc;
            msg.media = mediaDoc;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            msg.attachPath = fm.mediaPath;
            msg.media_unread = false;
        } else if (ColgramFakeChatStore.MEDIA_LOCATION.equals(fm.mediaType)) {
            TLRPC.TL_messageMediaGeo mediaGeo = new TLRPC.TL_messageMediaGeo();
            TLRPC.TL_geoPoint gp = new TLRPC.TL_geoPoint();
            gp.lat = fm.getGeoLat();
            gp._long = fm.getGeoLng();
            mediaGeo.geo = gp;
            msg.media = mediaGeo;
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        } else if (ColgramFakeChatStore.MEDIA_POLL.equals(fm.mediaType)) {
            ColgramFakeChatStore.PollData pd = fm.getPollData();
            if (pd != null) {
                TLRPC.TL_messageMediaPoll mediaPoll = new TLRPC.TL_messageMediaPoll();
                TLRPC.TL_poll poll = new TLRPC.TL_poll();
                poll.id = pd.id != 0L ? pd.id : (-Math.max(1L, Math.abs(fm.id)));
                poll.closed = pd.closed;
                poll.public_voters = pd.publicVoters;
                poll.multiple_choice = pd.multipleChoice;
                poll.quiz = pd.quiz;
                TLRPC.TL_textWithEntities q = new TLRPC.TL_textWithEntities();
                q.text = pd.question != null ? pd.question : "";
                poll.question = q;
                poll.answers = new ArrayList<>();
                TLRPC.TL_pollResults results = new TLRPC.TL_pollResults();
                results.total_voters = Math.max(0, pd.totalVoters);
                results.results = new ArrayList<>();
                results.recent_voters = new ArrayList<>();
                results.flags |= 2 | 4;
                if (!TextUtils.isEmpty(pd.solution)) {
                    results.solution = pd.solution;
                    results.solution_entities = new ArrayList<>();
                    results.flags |= 16;
                }
                List<ColgramFakeChatStore.PollOptionData> opts = pd.options != null ? pd.options : Collections.emptyList();
                for (int oi = 0; oi < opts.size(); oi++) {
                    ColgramFakeChatStore.PollOptionData od = opts.get(oi);
                    if (od == null) continue;
                    byte[] optBytes = od.getOptionBytes();
                    if (optBytes.length == 0) {
                        optBytes = String.valueOf(oi).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                    TLRPC.TL_pollAnswer ans = new TLRPC.TL_pollAnswer();
                    TLRPC.TL_textWithEntities at = new TLRPC.TL_textWithEntities();
                    at.text = od.text != null ? od.text : "";
                    ans.text = at;
                    ans.option = optBytes;
                    poll.answers.add(ans);

                    TLRPC.TL_pollAnswerVoters av = new TLRPC.TL_pollAnswerVoters();
                    av.option = optBytes;
                    av.chosen = od.chosen;
                    av.correct = od.correct;
                    av.voters = Math.max(0, od.voters);
                    av.recent_voters = new ArrayList<>();
                    if (av.chosen) av.flags |= 1;
                    if (av.correct) av.flags |= 2;
                    if (av.voters > 0 || results.total_voters > 0) av.flags |= 4;
                    results.results.add(av);
                }
                mediaPoll.poll = poll;
                mediaPoll.results = results;
                msg.media = mediaPoll;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            } else {
                msg.media = new TLRPC.TL_messageMediaEmpty();
            }
        } else if (ColgramFakeChatStore.MEDIA_CONTACT.equals(fm.mediaType)) {
            ColgramFakeChatStore.ContactData cd = fm.getContactData();
            if (cd != null) {
                TLRPC.TL_messageMediaContact mc = new TLRPC.TL_messageMediaContact();
                mc.first_name = cd.firstName != null ? cd.firstName : "";
                mc.last_name = cd.lastName != null ? cd.lastName : "";
                mc.phone_number = cd.phoneNumber != null ? cd.phoneNumber : "";
                mc.vcard = cd.vcard != null ? cd.vcard : "";
                mc.user_id = cd.userId;
                msg.media = mc;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            } else {
                msg.media = new TLRPC.TL_messageMediaEmpty();
            }
        } else if (ColgramFakeChatStore.MEDIA_DICE.equals(fm.mediaType)) {
            ColgramFakeChatStore.DiceData dd = fm.getDiceData();
            if (dd != null) {
                TLRPC.TL_messageMediaDice md = new TLRPC.TL_messageMediaDice();
                md.emoticon = !TextUtils.isEmpty(dd.emoticon) ? dd.emoticon : "🎲";
                md.value = Math.max(0, dd.value);
                msg.media = md;
                msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            } else {
                msg.media = new TLRPC.TL_messageMediaEmpty();
            }
        } else {
            msg.media = new TLRPC.TL_messageMediaEmpty();
        }

        // Construct MessageObject with checkMediaExists = false!
        MessageObject mo = new MessageObject(
                currentAccount, msg, replyMo, usersMap, chatsMap, null, null, true, false, 0L);
        mo.viewsReloaded = true; // Never queue MTProto messages.getMessagesViews RPCs for fake posts
        mo.reactionsChanged = true; // Always refresh ChatMessageCell.reactionsLayoutInBubble on bind/rebind!
        mo.forceUpdate = true;

        if (isGroup && !fm.isOut) {
            long sid = groupSenderId != 0L ? groupSenderId : resolveSyntheticGroupSenderId(fm, syntheticPeerId);
            TLRPC.User realSender = sid > 0L ? MessagesController.getInstance(currentAccount).getUser(sid) : null;
            if (realSender == null) {
                String senderLabel = !TextUtils.isEmpty(fm.senderName) ? fm.senderName : peerName;
                mo.customName = senderLabel;
                AvatarDrawable ad = new AvatarDrawable();
                ad.setInfo(sid, senderLabel, null);
                mo.customAvatarDrawable = ad;
                mo.overrideLinkColor = AvatarDrawable.getColorIndex(sid);
            } else if (!TextUtils.isEmpty(fm.senderName)
                    && !fm.senderName.equals(UserObject.getUserName(realSender))) {
                mo.customName = fm.senderName;
            }
        } else if (isChannel && (realChat == null || (thread != null && thread.shouldUseSyntheticProfile()))) {
            mo.customName = peerName;
        } else if (!isGroup && !isChannel && !fm.isOut) {
            TLRPC.User realDmUser = thread != null && thread.realUserId > 0L
                    ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                    : null;
            if (realDmUser != null && realDmUser.color != null && realDmUser.color.color >= 0) {
                mo.overrideLinkColor = realDmUser.color.color;
            } else {
                mo.overrideLinkColor = AvatarDrawable.getColorIndex(syntheticPeerId);
            }
        }

        // Trap #4: Explicit customReplyName so custom contacts, group members & deleted targets never show "Loading"!
        if (replyFm != null) {
            if (replyFm.isOut) {
                mo.customReplyName = selfName;
            } else if (isGroup && !TextUtils.isEmpty(replyFm.senderName)) {
                mo.customReplyName = replyFm.senderName;
            } else {
                mo.customReplyName = peerName;
            }
        } else if (fm.replyToMsgId > 0L) {
            String fallbackName = fm.getReplyDeletedFallbackName();
            mo.customReplyName = !TextUtils.isEmpty(fallbackName) ? fallbackName : "Удалённое сообщение";
        }

        // Trap #6 & #7: Mark local media as existing only when backing file exists
        if (hasLocalPhotoOrVideo) {
            boolean mediaFileOk = !TextUtils.isEmpty(fm.mediaPath) && new File(fm.mediaPath).isFile();
            mo.mediaExists = mediaFileOk;
            mo.attachPathExists = mediaFileOk;
            if (!isRoundVideo && mediaFileOk) {
                int w = fm.mediaW > 0 ? fm.mediaW : (isLocalVideo ? 720 : 1280);
                int h = fm.mediaH > 0 ? fm.mediaH : (isLocalVideo ? 1280 : 960);
                MediaController.PhotoEntry pe = new MediaController.PhotoEntry(
                        0, (int) Math.max(1L, fm.id), (long) fm.dateSec * 1000L,
                        fm.mediaPath, isLocalVideo ? fm.mediaDuration : 0, isLocalVideo,
                        w, h, fm.mediaSize);
                boolean hasThumbFile = !TextUtils.isEmpty(fm.thumbPath) && new File(fm.thumbPath).isFile();
                pe.thumbPath = hasThumbFile ? fm.thumbPath : (isLocalVideo ? null : fm.mediaPath);
                mo.sendPreviewEntry = pe;
            }
        } else if (ColgramFakeChatStore.MEDIA_VOICE.equals(fm.mediaType)
                || ColgramFakeChatStore.MEDIA_AUDIO.equals(fm.mediaType)
                || ColgramFakeChatStore.MEDIA_FILE.equals(fm.mediaType)) {
            boolean mediaFileOk = !TextUtils.isEmpty(fm.mediaPath) && new File(fm.mediaPath).isFile();
            mo.mediaExists = mediaFileOk;
            mo.attachPathExists = mediaFileOk;
        } else if (hasStickerOrGifDoc) {
            if (stickerOrGifLocalExists) {
                mo.mediaExists = true;
                // Keep attachPathExists=false for GIFs & video stickers so ChatMessageCell enters
                // ImageLoader.AUTOPLAY_FILTER using doc.localPath directly via FileLoader!
                mo.attachPathExists = stickerOrGifIsSticker && !stickerOrGifIsVideoSticker;
            } else {
                try {
                    mo.checkMediaExistance(false);
                } catch (Throwable ignored) {}
            }
            if (!stickerOrGifIsSticker) {
                mo.gifState = 0;
            }
        }

        return mo;
    }

    /**
     * Reconstructs a genuine `TLRPC.Document` for FakeChat Stickers (WebP / TGS / WEBM / Premium)
     * and GIFs (`video/mp4` / `image/gif`) from `tlDocBlob` with automatic structured-metadata fallback
     * so every sticker and GIF renders authentically in `ChatMessageCell` across reopen & JSON import.
     */
    private static TLRPC.Document buildStickerOrGifDocument(
            ColgramFakeChatStore.FakeMessage fm, int syntheticMsgId, boolean isSticker) {
        if (fm == null) return null;
        TLRPC.Document doc = null;
        if (fm.tlDocBlob != null && fm.tlDocBlob.length > 0) {
            SerializedData sd = null;
            try {
                sd = new SerializedData(fm.tlDocBlob);
                doc = TLRPC.Document.TLdeserialize(sd, sd.readInt32(false), false);
            } catch (Throwable err) {
                FileLog.e(err);
            } finally {
                if (sd != null) {
                    try { sd.cleanup(); } catch (Throwable ignored) {}
                }
            }
        }
        if (doc == null) {
            if (!fm.hasDocumentMetadata()) return null;
            TLRPC.TL_document built = new TLRPC.TL_document();
            built.id = fm.documentId != 0L ? fm.documentId : syntheticMsgId;
            built.access_hash = fm.accessHash;
            built.file_reference = fm.getFileReferenceBytes();
            built.dc_id = fm.dcId != 0 ? fm.dcId : Integer.MIN_VALUE;
            built.date = fm.dateSec;
            built.mime_type = ColgramFakeChatStore.normalizeStickerOrGifMime(
                    fm.mediaType, fm.mimeType, fm.mediaPath);
            built.size = fm.mediaSize;
            doc = built;
        }
        if (TextUtils.isEmpty(doc.mime_type)) {
            doc.mime_type = ColgramFakeChatStore.normalizeStickerOrGifMime(
                    fm.mediaType, fm.mimeType, fm.mediaPath);
        }
        if (doc.file_reference == null) {
            doc.file_reference = fm.getFileReferenceBytes();
        }
        if (doc.attributes == null) {
            doc.attributes = new ArrayList<>();
        }
        if (doc.thumbs == null) {
            doc.thumbs = new ArrayList<>();
        }

        boolean hasStickerAttr = false;
        boolean hasAnimatedAttr = false;
        boolean hasImageSizeAttr = false;
        boolean hasVideoAttr = false;
        for (int i = 0; i < doc.attributes.size(); i++) {
            TLRPC.DocumentAttribute attr = doc.attributes.get(i);
            if (attr instanceof TLRPC.TL_documentAttributeSticker) hasStickerAttr = true;
            else if (attr instanceof TLRPC.TL_documentAttributeAnimated) hasAnimatedAttr = true;
            else if (attr instanceof TLRPC.TL_documentAttributeImageSize) hasImageSizeAttr = true;
            else if (attr instanceof TLRPC.TL_documentAttributeVideo) hasVideoAttr = true;
        }

        if (isSticker) {
            int sw = fm.mediaW > 0 ? fm.mediaW : 512;
            int sh = fm.mediaH > 0 ? fm.mediaH : 512;
            if (!hasStickerAttr) {
                TLRPC.TL_documentAttributeSticker sa = new TLRPC.TL_documentAttributeSticker();
                sa.alt = fm.stickerAlt != null ? fm.stickerAlt : "";
                sa.stickerset = new TLRPC.TL_inputStickerSetEmpty();
                doc.attributes.add(sa);
            }
            if ("video/webm".equals(doc.mime_type) && !hasVideoAttr) {
                TLRPC.TL_documentAttributeVideo va = new TLRPC.TL_documentAttributeVideo();
                va.w = sw;
                va.h = sh;
                va.duration = Math.max(1, fm.mediaDuration);
                va.supports_streaming = true;
                va.flags |= 2;
                doc.attributes.add(va);
            }
            if (!hasImageSizeAttr) {
                TLRPC.TL_documentAttributeImageSize ia = new TLRPC.TL_documentAttributeImageSize();
                ia.w = sw;
                ia.h = sh;
                doc.attributes.add(ia);
            }
            // MessageObject.isAnimatedStickerDocument() requires !doc.thumbs.isEmpty() for application/x-tgsticker!
            if ("application/x-tgsticker".equals(doc.mime_type) && doc.thumbs.isEmpty()) {
                TLRPC.TL_photoSize tps = new TLRPC.TL_photoSize();
                tps.type = "s";
                tps.w = sw;
                tps.h = sh;
                tps.location = new TLRPC.TL_fileLocationUnavailable();
                doc.thumbs.add(tps);
            }
        } else {
            int[] dims = ColgramFakeChatStore.clampGifDimensions(fm.mediaW, fm.mediaH, 1280);
            if (!hasAnimatedAttr) {
                doc.attributes.add(new TLRPC.TL_documentAttributeAnimated());
            }
            if ("video/mp4".equals(doc.mime_type)) {
                if (!hasVideoAttr) {
                    TLRPC.TL_documentAttributeVideo va = new TLRPC.TL_documentAttributeVideo();
                    va.w = dims[0];
                    va.h = dims[1];
                    va.duration = Math.max(1, fm.mediaDuration);
                    va.supports_streaming = true;
                    va.flags |= 2;
                    doc.attributes.add(va);
                }
            } else if (!hasImageSizeAttr) {
                TLRPC.TL_documentAttributeImageSize ia = new TLRPC.TL_documentAttributeImageSize();
                ia.w = dims[0];
                ia.h = dims[1];
                doc.attributes.add(ia);
            }
            if (doc.thumbs.isEmpty() && doc.dc_id == Integer.MIN_VALUE) {
                TLRPC.TL_photoSize tps = new TLRPC.TL_photoSize();
                tps.type = "m";
                tps.w = dims[0];
                tps.h = dims[1];
                TLRPC.TL_fileLocationToBeDeprecated tloc = new TLRPC.TL_fileLocationToBeDeprecated();
                tloc.volume_id = Integer.MIN_VALUE;
                tloc.dc_id = Integer.MIN_VALUE;
                tloc.local_id = syntheticMsgId;
                tps.location = tloc;
                doc.thumbs.add(tps);
            }
        }
        return doc;
    }

    // -------------------------------------------------------------------------
    // Native Header Container (1:1 isolated Telegram header — zero ConnectionsManager coupling!)
    // -------------------------------------------------------------------------

    private final class FakeChatHeaderContainer extends FrameLayout {
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable;
        private final SimpleTextView titleView;
        private final SimpleTextView subtitleView;
        private final AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable emojiStatusDrawable;
        private final TypingDotsDrawable typingDrawable;
        private final RecordStatusDrawable recordDrawable;
        private final RoundStatusDrawable videoRecordDrawable;
        private final SendingFileDrawable uploadingDrawable;
        private final ChoosingStickerStatusDrawable stickerDrawable;

        FakeChatHeaderContainer(Context context) {
            super(context);
            setClipChildren(false);
            setBackground(null);
            setOnClickListener(v -> openRealUserProfile());

            avatarDrawable = new AvatarDrawable(resourceProvider);
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(21));
            addView(avatarView);

            titleView = new SimpleTextView(context);
            titleView.setTextSize(18);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            titleView.setRightDrawableOutside(true);
            titleView.setDrawablePadding(AndroidUtilities.dp(4));
            titleView.setEllipsizeByGradient(true);
            addView(titleView);

            subtitleView = new SimpleTextView(context);
            subtitleView.setTextSize(14);
            subtitleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            subtitleView.setDrawablePadding(AndroidUtilities.dp(4));
            subtitleView.setEllipsizeByGradient(true);
            addView(subtitleView);

            emojiStatusDrawable = new AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable(titleView, AndroidUtilities.dp(20));
            typingDrawable = new TypingDotsDrawable(true);
            typingDrawable.setIsChat(true);
            recordDrawable = new RecordStatusDrawable(true);
            recordDrawable.setIsChat(true);
            videoRecordDrawable = new RoundStatusDrawable(true);
            videoRecordDrawable.setIsChat(true);
            uploadingDrawable = new SendingFileDrawable(true);
            uploadingDrawable.setIsChat(true);
            stickerDrawable = new ChoosingStickerStatusDrawable(true);
            stickerDrawable.setIsChat(true);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int topInset = (actionBar != null && actionBar.getOccupyStatusBar())
                    ? AndroidUtilities.statusBarHeight : 0;
            int abH = ActionBar.getCurrentActionBarHeight();
            int totalH = topInset + abH;

            int avatarSize = AndroidUtilities.dp(42);
            avatarView.measure(
                    MeasureSpec.makeMeasureSpec(avatarSize, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(avatarSize, MeasureSpec.EXACTLY));

            int availableWidth = Math.max(0, width - avatarSize - AndroidUtilities.dp(16));
            titleView.measure(
                    MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(24), MeasureSpec.AT_MOST));
            subtitleView.measure(
                    MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(20), MeasureSpec.AT_MOST));
            setMeasuredDimension(width, totalH);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int topInset = (actionBar != null && actionBar.getOccupyStatusBar())
                    ? AndroidUtilities.statusBarHeight : 0;
            int abH = ActionBar.getCurrentActionBarHeight();
            int avatarSize = AndroidUtilities.dp(42);
            int avatarTop = topInset + (abH - avatarSize) / 2;
            int avatarLeft = AndroidUtilities.dp(2);
            avatarView.layout(avatarLeft, avatarTop, avatarLeft + avatarSize, avatarTop + avatarSize);

            int textLeft = avatarLeft + avatarSize + AndroidUtilities.dp(10);
            int titleTop = avatarTop + AndroidUtilities.dp(1.5f);
            titleView.layout(
                    textLeft, titleTop,
                    textLeft + titleView.getMeasuredWidth(),
                    titleTop + titleView.getMeasuredHeight());

            int subTop = avatarTop + AndroidUtilities.dp(22.5f);
            subtitleView.layout(
                    textLeft, subTop,
                    textLeft + subtitleView.getMeasuredWidth(),
                    subTop + subtitleView.getMeasuredHeight());
        }

        private void stopAllStatusDrawables() {
            typingDrawable.stop();
            recordDrawable.stop();
            videoRecordDrawable.stop();
            uploadingDrawable.stop();
            stickerDrawable.stop();
        }

        void bind() {
            if (thread == null) return;
            TLRPC.Chat realChat = thread.isChatDialog() && thread.resolveRealChatId() > 0L
                    ? MessagesController.getInstance(currentAccount).getChat(thread.resolveRealChatId())
                    : null;
            TLRPC.User realUser = (!thread.isChatDialog() && thread.isRealUser())
                    ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                    : null;

            if (callMenuItem != null) {
                callMenuItem.setVisibility(thread.isChannel() ? View.GONE : View.VISIBLE);
            }
            if (getLayoutParams() instanceof FrameLayout.LayoutParams) {
                int wantedRight = AndroidUtilities.dp(thread.isChannel() ? 60 : 104);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
                if (lp.rightMargin != wantedRight) {
                    lp.rightMargin = wantedRight;
                    setLayoutParams(lp);
                }
            }

            String title = resolvePeerDisplayName();
            titleView.setText(Emoji.replaceEmoji(
                    title, titleView.getPaint() != null ? titleView.getPaint().getFontMetricsInt() : null, false));
            titleView.setTextColor(Theme.getColor(Theme.key_glass_defaultText, resourceProvider));

            // Avatar (custom override -> real TG chat/user -> synthetic AvatarDrawable)
            if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), title, null);
                avatarView.setImage(ImageLocation.getForPath(thread.customAvatarPath), "42_42", avatarDrawable, thread);
            } else if (realChat != null) {
                avatarDrawable.setInfo(currentAccount, realChat);
                avatarView.setForUserOrChat(realChat, avatarDrawable);
            } else if (realUser != null) {
                avatarDrawable.setInfo(currentAccount, realUser);
                avatarView.setForUserOrChat(realUser, avatarDrawable);
            } else {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), title, null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            // SCAM / FAKE / Verified + Custom Emoji Status / Premium Star
            boolean verified = thread.verified || (realUser != null && realUser.verified) || (realChat != null && realChat.verified);
            boolean premium = thread.premium || (realUser != null && realUser.premium);
            long emojiDocId = thread.emojiStatusDocId != 0L
                    ? thread.emojiStatusDocId
                    : (realUser != null
                            ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status)
                            : (realChat != null ? DialogObject.getEmojiStatusDocumentId(realChat.emoji_status) : 0L));

            titleView.setRightDrawable2(null);
            if (ColgramFakeChatStore.BADGE_SCAM.equals(thread.badgeType)
                    || ColgramFakeChatStore.BADGE_FAKE.equals(thread.badgeType)) {
                ScamDrawable sd = new ScamDrawable(11, ColgramFakeChatStore.BADGE_FAKE.equals(thread.badgeType) ? 1 : 0);
                sd.checkText();
                sd.setColor(Theme.getColor(Theme.key_chats_sentError, resourceProvider));
                titleView.setRightDrawable(sd);
            } else {
                if (emojiDocId != 0L) {
                    emojiStatusDrawable.set(emojiDocId, false);
                    emojiStatusDrawable.attach();
                    titleView.setRightDrawable(emojiStatusDrawable);
                } else if (premium) {
                    Drawable star = ContextCompat.getDrawable(getContext(), R.drawable.msg_premium_liststar);
                    if (star != null) {
                        star = star.mutate();
                        star.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_chats_verifiedBackground, resourceProvider), PorterDuff.Mode.MULTIPLY));
                        emojiStatusDrawable.set(star, false);
                        titleView.setRightDrawable(emojiStatusDrawable);
                    } else {
                        titleView.setRightDrawable(null);
                    }
                } else {
                    titleView.setRightDrawable(null);
                }
                if (verified) {
                    Drawable area = ContextCompat.getDrawable(getContext(), R.drawable.verified_area);
                    Drawable check = ContextCompat.getDrawable(getContext(), R.drawable.verified_check);
                    if (area != null && check != null) {
                        area = area.mutate();
                        check = check.mutate();
                        area.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_chats_verifiedBackground, resourceProvider), PorterDuff.Mode.MULTIPLY));
                        check.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_chats_verifiedCheck, resourceProvider), PorterDuff.Mode.MULTIPLY));
                        CombinedDrawable cd = new CombinedDrawable(area, check);
                        if (titleView.getRightDrawable() == null) {
                            titleView.setRightDrawable(cd);
                        } else {
                            titleView.setRightDrawable2(cd);
                        }
                    }
                }
            }

            // Live subtitle + all 5 animated native StatusDrawables (plus group/channel member counts!)
            stopAllStatusDrawables();
            subtitleView.setLeftDrawable(null);

            int onlineColor = Theme.getColor(Theme.key_chat_status, resourceProvider);
            int subColor = Theme.multAlpha(Theme.getColor(Theme.key_glass_defaultText, resourceProvider), 0.65f);
            String effectiveMode = !TextUtils.isEmpty(tempSimulatedActivityMode)
                    ? tempSimulatedActivityMode
                    : ColgramFakeChatStore.normalizeStatusMode(thread.statusMode);

            if (ColgramFakeChatStore.STATUS_TYPING.equals(effectiveMode)) {
                subtitleView.setText("печатает");
                subtitleView.setTextColor(onlineColor);
                typingDrawable.setColor(onlineColor);
                typingDrawable.start();
                subtitleView.setLeftDrawable(typingDrawable);
            } else if (ColgramFakeChatStore.STATUS_RECORDING_VOICE.equals(effectiveMode)) {
                subtitleView.setText("записывает голосовое");
                subtitleView.setTextColor(onlineColor);
                recordDrawable.setColor(onlineColor);
                recordDrawable.start();
                subtitleView.setLeftDrawable(recordDrawable);
            } else if (ColgramFakeChatStore.STATUS_RECORDING_VIDEO.equals(effectiveMode)) {
                subtitleView.setText("записывает видео");
                subtitleView.setTextColor(onlineColor);
                videoRecordDrawable.setColor(onlineColor);
                videoRecordDrawable.start();
                subtitleView.setLeftDrawable(videoRecordDrawable);
            } else if (ColgramFakeChatStore.STATUS_UPLOADING_PHOTO.equals(effectiveMode)) {
                subtitleView.setText("отправляет фото");
                subtitleView.setTextColor(onlineColor);
                uploadingDrawable.setColor(onlineColor);
                uploadingDrawable.start();
                subtitleView.setLeftDrawable(uploadingDrawable);
            } else if (ColgramFakeChatStore.STATUS_CHOOSING_STICKER.equals(effectiveMode)) {
                subtitleView.setText("выбирает стикер");
                subtitleView.setTextColor(onlineColor);
                stickerDrawable.setColor(onlineColor);
                stickerDrawable.start();
                subtitleView.setLeftDrawable(stickerDrawable);
            } else if (ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(effectiveMode)
                    && !TextUtils.isEmpty(thread.statusCustomText)) {
                subtitleView.setText(Emoji.replaceEmoji(
                        thread.statusCustomText,
                        subtitleView.getPaint() != null ? subtitleView.getPaint().getFontMetricsInt() : null,
                        false));
                subtitleView.setTextColor(subColor);
            } else if (thread.isChannel()) {
                int subs = thread.memberCount > 0
                        ? thread.memberCount
                        : (realChat != null && realChat.participants_count > 0 ? realChat.participants_count : 1240);
                subtitleView.setText(LocaleController.formatPluralString("Subscribers", subs));
                subtitleView.setTextColor(subColor);
            } else if (thread.isGroup()) {
                int mems = thread.memberCount > 0
                        ? thread.memberCount
                        : (realChat != null && realChat.participants_count > 0 ? realChat.participants_count : 42);
                subtitleView.setText(LocaleController.formatPluralString("Members", mems));
                subtitleView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.BADGE_BOT.equals(thread.badgeType)) {
                subtitleView.setText(LocaleController.getString(R.string.Bot));
                subtitleView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_ONLINE.equals(effectiveMode)) {
                subtitleView.setText("в сети");
                subtitleView.setTextColor(onlineColor);
            } else if (ColgramFakeChatStore.STATUS_RECENTLY.equals(effectiveMode)) {
                subtitleView.setText("был(а) недавно");
                subtitleView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(effectiveMode)) {
                subtitleView.setText("был(а) недавно");
                subtitleView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_OFFLINE_HIDDEN.equals(effectiveMode)) {
                subtitleView.setText("был(а) давно");
                subtitleView.setTextColor(subColor);
            } else {
                // STATUS_REAL_SYNC
                if (realUser != null) {
                    boolean[] isOnline = new boolean[]{false};
                    String statusStr = LocaleController.formatUserStatus(currentAccount, realUser, isOnline);
                    subtitleView.setText(TextUtils.isEmpty(statusStr) ? "был(а) недавно" : statusStr);
                    subtitleView.setTextColor(isOnline[0] ? onlineColor : subColor);
                } else {
                    subtitleView.setText("в сети");
                    subtitleView.setTextColor(onlineColor);
                }
            }
            requestLayout();
            if (actionBar != null) {
                actionBar.checkMenuItemsWidth();
                actionBar.invalidate();
            }
        }

        void cleanup() {
            stopAllStatusDrawables();
            emojiStatusDrawable.detach();
        }
    }

    // -------------------------------------------------------------------------
    // Messages RecyclerView Adapter (`ChatMessageCell` + `ChatActionCell`)
    // -------------------------------------------------------------------------

    private final class ChatAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ChatAdapter(Context ctx) {
            this.mContext = ctx;
        }

        @Override
        public int getItemCount() {
            return displayRows.size();
        }

        @Override
        public long getItemId(int position) {
            DisplayRow row = getRow(position);
            return row != null ? row.stableId : RecyclerView.NO_ID;
        }

        @Override
        public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
            super.onViewRecycled(holder);
            if (holder.itemView instanceof ChatMessageCell) {
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                cell.setSlidingOffset(0f);
                cell.setTranslationX(0f);
                cell.setAlpha(1f);
                cell.setScaleX(1f);
                cell.setScaleY(1f);
                cell.setHighlighted(false);
                cell.setDrawSelectionBackground(false);
                cell.setChecked(false, false, false);
                cell.setCheckBoxVisible(false, false);
                cell.setCheckPressed(true, false);
            }
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        private DisplayRow getRow(int adapterPos) {
            int idx = displayRows.size() - 1 - adapterPos;
            if (idx < 0 || idx >= displayRows.size()) return null;
            return displayRows.get(idx);
        }

        @Override
        public int getItemViewType(int position) {
            DisplayRow row = getRow(position);
            return row != null ? row.viewType : VIEW_TYPE_MESSAGE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            if (viewType == VIEW_TYPE_UNREAD) {
                ChatUnreadCell unreadCell = new ChatUnreadCell(mContext, resourceProvider);
                unreadCell.setLayoutParams(new RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
                unreadCell.setOnLongClickListener(v -> {
                    Object tag = v.getTag();
                    if (tag instanceof ColgramFakeChatStore.FakeMessage) {
                        ColgramFakeChatStore.FakeMessage fm = (ColgramFakeChatStore.FakeMessage) tag;
                        if (!isSelectionModeActive()) {
                            enterSelectionMode(fm, v);
                        } else {
                            toggleMessageSelection(fm, true);
                        }
                        return true;
                    }
                    return false;
                });
                return new RecyclerListView.Holder(unreadCell);
            }
            if (viewType == VIEW_TYPE_ACTION) {
                // MUST pass canDrawInParent = false!
                ChatActionCell actionCell = new ChatActionCell(mContext, false, resourceProvider);
                actionCell.setLayoutParams(new RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
                actionCell.setOnLongClickListener(v -> {
                    Object tag = v.getTag();
                    if (tag instanceof ColgramFakeChatStore.FakeMessage) {
                        ColgramFakeChatStore.FakeMessage fm = (ColgramFakeChatStore.FakeMessage) tag;
                        if (!isSelectionModeActive()) {
                            enterSelectionMode(fm, v);
                        } else {
                            toggleMessageSelection(fm, true);
                        }
                        return true;
                    }
                    return false;
                });
                return new RecyclerListView.Holder(actionCell);
            }

            // Keep canDrawBackgroundInParent = false per CG28 isolation invariant; FakeChatListView.drawChild also supports drawBackgroundInParent()
            ChatMessageCell cell = new ChatMessageCell(mContext, currentAccount, false, sharedResources, fakeChatThemeProvider);
            cell.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            cell.setDelegate(new ChatMessageCell.ChatMessageCellDelegate() {
                @Override
                public boolean canPerformActions() {
                    return !isSelectionModeActive();
                }

                @Override
                public boolean hasSelectedMessages() {
                    return isSelectionModeActive();
                }

                @Override
                public void didLongPress(ChatMessageCell c, float x, float y) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm == null) return;
                    c.setLastTouchCoords(x, y);
                    if (!isSelectionModeActive()) {
                        enterSelectionMode(fm, c);
                    } else {
                        toggleMessageSelection(fm, true);
                    }
                    if (listView != null) {
                        int adapterPos = listView.getChildAdapterPosition(c);
                        if (adapterPos >= 0) {
                            startDragMultiSelect(adapterPos);
                        }
                    }
                }

                @Override
                public void didPressOther(ChatMessageCell c, float otherX, float otherY) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm == null) return;
                    if (isSelectionModeActive()) {
                        c.setLastTouchCoords(otherX, otherY);
                        toggleMessageSelection(fm, true);
                        return;
                    }
                    showMessageContextMenu(c, fm, otherX, otherY);
                }

                @Override
                public void didPressTime(ChatMessageCell c) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm == null) return;
                    if (isSelectionModeActive()) {
                        toggleMessageSelection(fm, true);
                        return;
                    }
                    pickDateTime(fm.dateSec, newSec -> {
                        ColgramFakeChatStore.FakeMessage upd = fm.copy();
                        upd.dateSec = newSec;
                        updateMessageAsync(upd);
                    });
                }

                @Override
                public void didPressReplyMessage(ChatMessageCell c, int id, float x, float y, boolean longpress) {
                    if (isSelectionModeActive()) {
                        ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                        if (fm != null) {
                            c.setLastTouchCoords(x, y);
                            toggleMessageSelection(fm, true);
                        }
                        return;
                    }
                    long targetRowId = ColgramFakeChatStore.fromSyntheticMessageId(id);
                    if (targetRowId > 0L) {
                        scrollToRowId(targetRowId);
                    }
                }

                @Override
                public void didPressReaction(ChatMessageCell c, TLRPC.ReactionCount reaction, boolean longpress, float x, float y) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm == null) return;
                    if (isSelectionModeActive()) {
                        c.setLastTouchCoords(x, y);
                        toggleMessageSelection(fm, true);
                        return;
                    }
                    if (reaction == null || reaction.reaction == null) return;
                    if (reaction.reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                        toggleReactionOnMessage(fm, "", ((TLRPC.TL_reactionCustomEmoji) reaction.reaction).document_id);
                    } else if (reaction.reaction instanceof TLRPC.TL_reactionEmoji) {
                        toggleReactionOnMessage(fm, ((TLRPC.TL_reactionEmoji) reaction.reaction).emoticon, 0L);
                    }
                }

                @Override
                public void didPressImage(ChatMessageCell c, float x, float y, boolean fullPreview) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm == null) return;
                    if (isSelectionModeActive()) {
                        c.setLastTouchCoords(x, y);
                        toggleMessageSelection(fm, true);
                        return;
                    }
                    if (ColgramFakeChatStore.MEDIA_PHOTO.equals(fm.mediaType)
                            && !TextUtils.isEmpty(fm.mediaPath) && new File(fm.mediaPath).isFile()) {
                        try {
                            PhotoViewer.getInstance().setParentActivity(ColgramFakeChatActivity.this, resourceProvider);
                            PhotoViewer.getInstance().openPhoto(
                                    (TLRPC.FileLocation) null,
                                    ImageLocation.getForPath(fm.mediaPath),
                                    new PhotoViewer.EmptyPhotoViewerProvider());
                        } catch (Throwable err) {
                            FileLog.e(err);
                        }
                    } else if (ColgramFakeChatStore.MEDIA_VIDEO.equals(fm.mediaType)
                            && !TextUtils.isEmpty(fm.mediaPath) && new File(fm.mediaPath).isFile()) {
                        try {
                            PhotoViewer.getInstance().setParentActivity(ColgramFakeChatActivity.this, resourceProvider);
                            String tp = !TextUtils.isEmpty(fm.thumbPath) ? fm.thumbPath : fm.mediaPath;
                            PhotoViewer.getInstance().openPhotoWithVideo(
                                    (TLRPC.FileLocation) null,
                                    ImageLocation.getForPath(tp),
                                    ImageLocation.getForPath(fm.mediaPath),
                                    new PhotoViewer.EmptyPhotoViewerProvider());
                        } catch (Throwable err) {
                            FileLog.e(err);
                        }
                    } else {
                        showMessageContextMenu(c, fm, x, y);
                    }
                }

                @Override
                public boolean needPlayMessage(ChatMessageCell c, MessageObject messageObject, boolean muted) {
                    if (isSelectionModeActive()) {
                        ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                        if (fm != null) {
                            toggleMessageSelection(fm, true);
                        }
                        return false;
                    }
                    if (messageObject == null) return false;
                    // Double-check Trap #7 before handoff to MediaController
                    if (messageObject.messageOwner != null) {
                        messageObject.messageOwner.media_unread = false;
                    }
                    try {
                        if (MediaController.getInstance().isPlayingMessage(messageObject)) {
                            return MediaController.getInstance().pauseMessage(messageObject);
                        }
                        return MediaController.getInstance().playMessage(messageObject);
                    } catch (Throwable err) {
                        FileLog.e(err);
                        return false;
                    }
                }
            });
            return new RecyclerListView.Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            DisplayRow row = getRow(position);
            if (row == null) return;
            if (holder.itemView instanceof ChatUnreadCell) {
                ChatUnreadCell uc = (ChatUnreadCell) holder.itemView;
                uc.setTag(row.fakeMessage);
                uc.setText(TextUtils.isEmpty(row.customActionText)
                        ? LocaleController.getString(R.string.UnreadMessages) : row.customActionText);
            } else if (holder.itemView instanceof ChatActionCell) {
                ChatActionCell ac = (ChatActionCell) holder.itemView;
                ac.setTag(row.fakeMessage);
                if (row.messageObject != null) {
                    ac.setMessageObject(row.messageObject);
                } else if (!TextUtils.isEmpty(row.customActionText)) {
                    ac.setCustomText(row.customActionText);
                } else if (row.dateDividerSec > 0) {
                    ac.setCustomDate(row.dateDividerSec, false, false);
                }
            } else if (holder.itemView instanceof ChatMessageCell && row.messageObject != null) {
                ChatMessageCell cell = (ChatMessageCell) holder.itemView;
                // Defensive reset so recycled/swiped cells NEVER retain stale horizontal offset or transforms
                cell.setSlidingOffset(0f);
                cell.setTranslationX(0f);
                cell.setAlpha(1f);
                cell.setScaleX(1f);
                cell.setScaleY(1f);
                boolean isGroupChat = thread != null && thread.isGroup();
                boolean isChannelChat = thread != null && thread.isChannel();
                cell.isChat = isGroupChat || isChannelChat;
                TLRPC.Chat realBindChat = isGroupChat && thread.resolveRealChatId() > 0L
                        ? MessagesController.getInstance(currentAccount).getChat(thread.resolveRealChatId())
                        : null;
                cell.isMegagroup = isGroupChat && realBindChat != null && ChatObject.isMegagroup(realBindChat);
                cell.setTag(row.fakeMessage);
                if (cell.getMessageObject() != row.messageObject) {
                    row.messageObject.reactionsChanged = true;
                    row.messageObject.forceUpdate = true;
                }
                cell.setMessageObject(row.messageObject, null, row.bottomNear, row.topNear, row.firstInChat);
                if (row.fakeMessage != null && row.fakeMessage.replyToMsgId > 0L && cell.replyImageReceiver != null) {
                    ColgramFakeChatStore.FakeMessage replyTarget = findStoredMessageById(row.fakeMessage.replyToMsgId);
                    String replyThumbPath = resolveLocalReplyThumbPath(replyTarget);
                    if (!TextUtils.isEmpty(replyThumbPath)) {
                        cell.replyImageReceiver.setImage(
                                ImageLocation.getForPath(replyThumbPath), "50_50", null, null, null, 0, null, row.messageObject, 1);
                    }
                }
                boolean inSelection = isSelectionModeActive();
                boolean isSel = inSelection && row.fakeMessage != null && selectionState.isSelected(row.fakeMessage.id);
                cell.setCheckBoxVisible(inSelection, false);
                cell.setDrawSelectionBackground(isSel);
                cell.setChecked(isSel, isSel, false);
                cell.setCheckPressed(!inSelection, inSelection && isSel);
                cell.setHighlighted(highlightedRowId != 0L && row.fakeMessage != null && row.fakeMessage.id == highlightedRowId);
            }
        }
    }

    private ColgramFakeChatStore.FakeMessage findFakeMessageForCell(ChatMessageCell cell) {
        if (cell == null) return null;
        Object tag = cell.getTag();
        if (tag instanceof ColgramFakeChatStore.FakeMessage) {
            return (ColgramFakeChatStore.FakeMessage) tag;
        }
        MessageObject mo = cell.getMessageObject();
        if (mo != null) {
            long rowId = ColgramFakeChatStore.fromSyntheticMessageId(mo.getId());
            if (rowId > 0L) return findStoredMessageById(rowId);
        }
        return null;
    }

    private void scrollToRowId(long rowId) {
        if (listView == null || layoutManager == null || rowId <= 0L) return;
        for (int i = 0; i < displayRows.size(); i++) {
            DisplayRow r = displayRows.get(i);
            if (r.fakeMessage != null && r.fakeMessage.id == rowId) {
                final int adapterPos = displayRows.size() - 1 - i;
                final int centerOffset = Math.max(AndroidUtilities.dp(96), (listView.getHeight() - AndroidUtilities.dp(120)) / 2);
                int firstVis = layoutManager.findFirstVisibleItemPosition();
                if (firstVis >= 0 && Math.abs(adapterPos - firstVis) > 18) {
                    layoutManager.scrollToPositionWithOffset(adapterPos, centerOffset);
                } else {
                    LinearSmoothScroller scroller = new LinearSmoothScroller(listView.getContext()) {
                        @Override
                        public int calculateDtToFit(int viewStart, int viewEnd, int boxStart, int boxEnd, int snapPreference) {
                            return (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2);
                        }
                    };
                    scroller.setTargetPosition(adapterPos);
                    layoutManager.startSmoothScroll(scroller);
                }
                highlightMessageRow(rowId);
                return;
            }
        }
    }

    private void highlightMessageRow(long rowId) {
        highlightedRowId = rowId;
        applyHighlightToVisibleCells(rowId);
        if (clearHighlightRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(clearHighlightRunnable);
        }
        clearHighlightRunnable = () -> {
            if (destroyed) return;
            highlightedRowId = 0L;
            applyHighlightToVisibleCells(0L);
        };
        AndroidUtilities.runOnUIThread(clearHighlightRunnable, 1400L);
    }

    private void applyHighlightToVisibleCells(long activeRowId) {
        if (listView == null) return;
        for (int i = 0; i < listView.getChildCount(); i++) {
            View child = listView.getChildAt(i);
            if (child instanceof ChatMessageCell) {
                ChatMessageCell cell = (ChatMessageCell) child;
                ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(cell);
                cell.setHighlighted(activeRowId != 0L && fm != null && fm.id == activeRowId);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Theme & Display Name Helpers
    // -------------------------------------------------------------------------

    private void applyChatThemeColors() {
        boolean isDark = resourceProvider != null ? resourceProvider.isDark() : Theme.isCurrentThemeDark();
        int glassIcon = Theme.getColor(Theme.key_glass_defaultIcon, resourceProvider);
        int glassText = Theme.getColor(Theme.key_glass_defaultText, resourceProvider);

        // Keep ActionBar & composerRoot transparent so Telegram 12.10.6 Liquid Glass pills float over wallpaper!
        actionBar.setBackground(null);
        actionBar.setTitleColor(glassText);
        actionBar.setItemsColor(glassIcon, false);
        actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarDefaultSelector, resourceProvider), false);
        actionBar.setItemsColor(glassIcon, true);
        actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarActionModeDefaultSelector, resourceProvider), true);
        actionBar.updateColors();
        if (selectedCountTextView != null) {
            selectedCountTextView.setTextColor(glassText);
        }

        if (inputPillGlassBg != null) inputPillGlassBg.updateColors();
        if (sendCircleGlassBg != null) sendCircleGlassBg.updateColors();
        if (pinnedGlassBg != null) pinnedGlassBg.updateColors();
        if (searchGlassBg != null) searchGlassBg.updateColors();

        int scrimEdge = isDark ? 0x52000000 : 0x22000000;
        if (topFadeView != null) {
            topFadeView.setBackground(new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{scrimEdge, Color.TRANSPARENT}));
        }
        if (bottomFadeView != null) {
            bottomFadeView.setBackground(new GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    new int[]{scrimEdge, Color.TRANSPARENT}));
        }

        int panelText = Theme.getColor(Theme.key_chat_messagePanelText, resourceProvider);
        int panelHint = Theme.getColor(Theme.key_chat_messagePanelHint, resourceProvider);
        int cursorColor = Theme.getColor(Theme.key_chat_messagePanelCursor, resourceProvider);
        int sendColor = Theme.getColor(Theme.key_chat_messagePanelSend, resourceProvider);

        if (composerRoot != null) {
            composerRoot.setBackground(null);
        }
        if (emojiDrawerContainer != null) {
            emojiDrawerContainer.setBackgroundColor(Theme.getColor(Theme.key_chat_emojiPanelBackground, resourceProvider));
        }
        if (contextBannerIcon != null) {
            contextBannerIcon.setColorFilter(Theme.getColor(Theme.key_chat_replyPanelIcons, resourceProvider), PorterDuff.Mode.SRC_IN);
        }
        if (contextBannerBar != null) {
            contextBannerBar.setBackgroundColor(Theme.getColor(Theme.key_chat_replyPanelLine, resourceProvider));
        }
        if (contextBannerTitle != null) {
            contextBannerTitle.setTextColor(Theme.getColor(Theme.key_chat_replyPanelName, resourceProvider));
        }
        if (contextBannerSub != null) {
            contextBannerSub.setTextColor(panelText);
        }
        if (contextBannerClose != null) {
            contextBannerClose.setColorFilter(Theme.getColor(Theme.key_chat_replyPanelClose, resourceProvider), PorterDuff.Mode.SRC_IN);
        }
        if (recordingTimerView != null) {
            recordingTimerView.setTextColor(panelText);
        }
        if (recordingCancelBtn != null) {
            recordingCancelBtn.setTextColor(sendColor);
        }
        if (editText != null) {
            editText.setTextColor(panelText);
            editText.setHintTextColor(panelHint);
            editText.setCursorColor(cursorColor);
            editText.setHandlesColor(sendColor);
            editText.quoteColor = sendColor;
        }
        if (emojiToggleBtn != null) {
            emojiToggleBtn.setColorFilter(glassIcon, PorterDuff.Mode.SRC_IN);
        }
        if (pinnedAccentLine != null) {
            pinnedAccentLine.setBackgroundColor(Theme.getColor(Theme.key_chat_topPanelLine, resourceProvider));
        }
        if (pinnedTitleView != null) {
            pinnedTitleView.setTextColor(Theme.getColor(Theme.key_chat_topPanelTitle, resourceProvider));
        }
        if (pinnedPreviewView != null) {
            pinnedPreviewView.setTextColor(Theme.getColor(Theme.key_chat_topPanelMessage, resourceProvider));
        }
        if (pinnedCloseBtn != null) {
            pinnedCloseBtn.setColorFilter(glassIcon, PorterDuff.Mode.SRC_IN);
        }
        if (searchCounterView != null) {
            searchCounterView.setTextColor(panelText);
        }
        if (searchPrevBtn != null) {
            searchPrevBtn.setColorFilter(glassIcon, PorterDuff.Mode.SRC_IN);
        }
        if (searchNextBtn != null) {
            searchNextBtn.setColorFilter(glassIcon, PorterDuff.Mode.SRC_IN);
        }
        if (attachBtn != null) {
            attachBtn.setColorFilter(glassIcon, PorterDuff.Mode.SRC_IN);
        }
        updateSendOrMicButtonIcon();
        updateFormatToolbar();
    }

    private String resolvePeerDisplayName() {
        if (thread == null) return "Собеседник";
        if (!TextUtils.isEmpty(thread.customName) && !"Собеседник".equals(thread.customName.trim())) {
            return thread.customName.trim();
        }
        if (thread.isChatDialog() && thread.resolveRealChatId() > 0L) {
            TLRPC.Chat c = MessagesController.getInstance(currentAccount).getChat(thread.resolveRealChatId());
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title;
        }
        if (thread.isRealUser()) {
            TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(thread.realUserId);
            if (u != null) {
                String n = UserObject.getUserName(u);
                if (!TextUtils.isEmpty(n)) return n;
            }
        }
        if (!TextUtils.isEmpty(thread.customName)) return thread.customName.trim();
        return thread.displayName();
    }

    private String resolveSelfDisplayName() {
        TLRPC.User me = UserConfig.getInstance(currentAccount).getCurrentUser();
        if (me != null) {
            String n = UserObject.getUserName(me);
            if (!TextUtils.isEmpty(n)) return n;
        }
        return "Я";
    }

    // -------------------------------------------------------------------------
    // Rich Entity Conversion (`FakeEntity` <-> `TLRPC.MessageEntity` <-> `Editable`)
    // -------------------------------------------------------------------------

    private static List<ColgramFakeChatStore.FakeEntity> fromTlMessageEntities(
            List<TLRPC.MessageEntity> list, int maxLen) {
        List<ColgramFakeChatStore.FakeEntity> out = new ArrayList<>();
        if (list == null || list.isEmpty() || maxLen <= 0) return out;
        for (int i = 0; i < list.size(); i++) {
            TLRPC.MessageEntity e = list.get(i);
            if (e == null || e.offset < 0 || e.length <= 0 || e.offset >= maxLen) continue;
            int len = Math.min(e.length, maxLen - e.offset);
            if (len <= 0) continue;

            ColgramFakeChatStore.FakeEntity fe = null;
            if (e instanceof TLRPC.TL_messageEntityBold) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_BOLD, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntityItalic) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_ITALIC, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntityUnderline) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_UNDERLINE, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntityStrike) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_STRIKE, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntitySpoiler) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_SPOILER, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntityCode) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_CODE, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntityPre) {
                fe = ColgramFakeChatStore.FakeEntity.pre(e.offset, len, e.language);
            } else if (e instanceof TLRPC.TL_messageEntityBlockquote) {
                fe = ColgramFakeChatStore.FakeEntity.blockquote(e.offset, len, e.collapsed);
            } else if (e instanceof TLRPC.TL_messageEntityTextUrl) {
                fe = ColgramFakeChatStore.FakeEntity.textUrl(e.offset, len, e.url);
            } else if (e instanceof TLRPC.TL_messageEntityMention) {
                fe = new ColgramFakeChatStore.FakeEntity(ColgramFakeChatStore.ENT_MENTION, e.offset, len);
            } else if (e instanceof TLRPC.TL_messageEntityMentionName) {
                fe = ColgramFakeChatStore.FakeEntity.mentionName(e.offset, len, ((TLRPC.TL_messageEntityMentionName) e).user_id);
            } else if (e instanceof TLRPC.TL_messageEntityCustomEmoji) {
                fe = ColgramFakeChatStore.FakeEntity.customEmoji(e.offset, len, ((TLRPC.TL_messageEntityCustomEmoji) e).document_id);
            }
            if (fe != null) out.add(fe);
        }
        return out;
    }

    private static ArrayList<TLRPC.MessageEntity> toTlMessageEntities(
            List<ColgramFakeChatStore.FakeEntity> list, int textLen) {
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();
        if (list == null || list.isEmpty() || textLen <= 0) return out;
        for (int i = 0; i < list.size(); i++) {
            ColgramFakeChatStore.FakeEntity fe = list.get(i);
            if (fe == null || TextUtils.isEmpty(fe.type) || fe.offset < 0 || fe.length <= 0 || fe.offset >= textLen) {
                continue;
            }
            int len = Math.min(fe.length, textLen - fe.offset);
            TLRPC.MessageEntity te = null;
            switch (fe.type) {
                case ColgramFakeChatStore.ENT_BOLD:
                    te = new TLRPC.TL_messageEntityBold();
                    break;
                case ColgramFakeChatStore.ENT_ITALIC:
                    te = new TLRPC.TL_messageEntityItalic();
                    break;
                case ColgramFakeChatStore.ENT_UNDERLINE:
                    te = new TLRPC.TL_messageEntityUnderline();
                    break;
                case ColgramFakeChatStore.ENT_STRIKE:
                    te = new TLRPC.TL_messageEntityStrike();
                    break;
                case ColgramFakeChatStore.ENT_SPOILER:
                    te = new TLRPC.TL_messageEntitySpoiler();
                    break;
                case ColgramFakeChatStore.ENT_CODE:
                    te = new TLRPC.TL_messageEntityCode();
                    break;
                case ColgramFakeChatStore.ENT_PRE: {
                    TLRPC.TL_messageEntityPre p = new TLRPC.TL_messageEntityPre();
                    p.language = fe.language == null ? "" : fe.language;
                    te = p;
                    break;
                }
                case ColgramFakeChatStore.ENT_BLOCKQUOTE: {
                    TLRPC.TL_messageEntityBlockquote bq = new TLRPC.TL_messageEntityBlockquote();
                    bq.collapsed = fe.collapsed;
                    if (fe.collapsed) bq.flags |= 1;
                    te = bq;
                    break;
                }
                case ColgramFakeChatStore.ENT_TEXT_URL: {
                    if (!TextUtils.isEmpty(fe.url)) {
                        TLRPC.TL_messageEntityTextUrl tu = new TLRPC.TL_messageEntityTextUrl();
                        tu.url = fe.url;
                        te = tu;
                    }
                    break;
                }
                case ColgramFakeChatStore.ENT_MENTION:
                    te = new TLRPC.TL_messageEntityMention();
                    break;
                case ColgramFakeChatStore.ENT_MENTION_NAME: {
                    if (fe.userId > 0L) {
                        TLRPC.TL_messageEntityMentionName mn = new TLRPC.TL_messageEntityMentionName();
                        mn.user_id = fe.userId;
                        te = mn;
                    }
                    break;
                }
                case ColgramFakeChatStore.ENT_CUSTOM_EMOJI: {
                    if (fe.documentId != 0L) {
                        TLRPC.TL_messageEntityCustomEmoji ce = new TLRPC.TL_messageEntityCustomEmoji();
                        ce.document_id = fe.documentId;
                        te = ce;
                    }
                    break;
                }
                default:
                    break;
            }
            if (te != null) {
                te.offset = fe.offset;
                te.length = len;
                out.add(te);
            }
        }
        return out;
    }

    private SpannableStringBuilder buildEditableSpannable(
            String text, List<ColgramFakeChatStore.FakeEntity> entities, Paint.FontMetricsInt fm) {
        SpannableStringBuilder ssb = new SpannableStringBuilder(text == null ? "" : text);
        int textLen = ssb.length();
        List<ColgramFakeChatStore.FakeEntity> blockquotes = new ArrayList<>();
        if (entities != null && textLen > 0) {
            for (int i = 0; i < entities.size(); i++) {
                ColgramFakeChatStore.FakeEntity ent = entities.get(i);
                if (ent == null || TextUtils.isEmpty(ent.type) || ent.offset < 0 || ent.length <= 0) continue;
                int s = Math.max(0, Math.min(ent.offset, textLen));
                int e = Math.max(s, Math.min(ent.offset + ent.length, textLen));
                if (e <= s) continue;
                switch (ent.type) {
                    case ColgramFakeChatStore.ENT_BOLD:
                        applyStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_BOLD);
                        break;
                    case ColgramFakeChatStore.ENT_ITALIC:
                        applyStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_ITALIC);
                        break;
                    case ColgramFakeChatStore.ENT_UNDERLINE:
                        applyStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_UNDERLINE);
                        break;
                    case ColgramFakeChatStore.ENT_STRIKE:
                        applyStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_STRIKE);
                        break;
                    case ColgramFakeChatStore.ENT_CODE:
                        applyStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_MONO);
                        break;
                    case ColgramFakeChatStore.ENT_SPOILER:
                        applyStyleSpan(ssb, s, e, TextStyleSpan.FLAG_STYLE_SPOILER);
                        break;
                    case ColgramFakeChatStore.ENT_PRE: {
                        TextStyleSpan.TextStyleRun preRun = new TextStyleSpan.TextStyleRun();
                        preRun.flags = TextStyleSpan.FLAG_STYLE_MONO;
                        preRun.lng = ent.language;
                        ssb.setSpan(new CodeHighlighting.Span(false, 0, preRun, ent.language,
                                ssb.subSequence(s, e).toString()), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        break;
                    }
                    case ColgramFakeChatStore.ENT_TEXT_URL:
                        if (!TextUtils.isEmpty(ent.url)) {
                            ssb.setSpan(new URLSpanReplacement(ent.url), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case ColgramFakeChatStore.ENT_MENTION_NAME:
                        if (ent.userId > 0L) {
                            ssb.setSpan(new URLSpanUserMention(Long.toString(ent.userId), 3), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case ColgramFakeChatStore.ENT_CUSTOM_EMOJI:
                        if (ent.documentId != 0L) {
                            TLRPC.Document doc = null;
                            try {
                                doc = AnimatedEmojiDrawable.findDocument(currentAccount, ent.documentId);
                            } catch (Throwable ignored) {}
                            AnimatedEmojiSpan sp = doc != null
                                    ? new AnimatedEmojiSpan(doc, fm)
                                    : new AnimatedEmojiSpan(ent.documentId, fm);
                            sp.cacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
                            ssb.setSpan(sp, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        }
                        break;
                    case ColgramFakeChatStore.ENT_BLOCKQUOTE:
                        blockquotes.add(ent);
                        break;
                    default:
                        break;
                }
            }
        }
        Emoji.replaceEmoji(ssb, fm, false, null);
        if (!blockquotes.isEmpty()) {
            Collections.sort(blockquotes, (a, b) -> Integer.compare(b.offset, a.offset));
            for (int i = 0; i < blockquotes.size(); i++) {
                ColgramFakeChatStore.FakeEntity bq = blockquotes.get(i);
                int s = Math.max(0, Math.min(bq.offset, ssb.length()));
                int e = Math.max(s, Math.min(bq.offset + bq.length, ssb.length()));
                if (e > s) {
                    QuoteSpan.putQuoteToEditable(ssb, s, e, bq.collapsed);
                }
            }
        }
        return ssb;
    }

    private static void applyStyleSpan(SpannableStringBuilder ssb, int start, int end, int flag) {
        TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
        run.flags = flag;
        MediaDataController.addStyleToText(new TextStyleSpan(run), start, end, ssb, true);
    }

    private static TextView makeFormatPill(Context ctx, ColgramAeroStyler.Palette pal,
                                           String label, Typeface typeface, int extraPaintFlags) {
        TextView pill = ColgramUiKit.makePillChip(ctx, label, pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        pill.setMinWidth(AndroidUtilities.dp(32));
        pill.setMinHeight(AndroidUtilities.dp(28));
        pill.setPadding(AndroidUtilities.dp(9), AndroidUtilities.dp(4), AndroidUtilities.dp(9), AndroidUtilities.dp(4));
        pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        if (typeface != null) pill.setTypeface(typeface);
        if (extraPaintFlags != 0) pill.setPaintFlags(pill.getPaintFlags() | extraPaintFlags);
        return pill;
    }

    private static void styleFormatPill(TextView pill, ColgramAeroStyler.Palette pal, boolean active) {
        if (pill == null) return;
        pill.setTextColor(active ? pal.accentPrimary : pal.textPrimary);
        pill.setBackground(ColgramUiKit.makeRoundedBg(
                active ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2F : 0x1A) : pal.chipSurface,
                ColgramUiKit.PILL_RADIUS_DP,
                active ? ColgramUiKit.withAlpha(pal.accentPrimary, 0x66) : pal.borderSubtle,
                1f));
    }

    private static int[] resolveSelection(EditTextCaption et, Editable ed, int[] lastSel) {
        if (et == null || ed == null) return new int[]{0, 0};
        int len = ed.length();
        int s = et.getSelectionStart();
        int e = et.getSelectionEnd();
        if (s < 0 || e < 0) {
            s = lastSel[0];
            e = lastSel[1];
        }
        s = Math.max(0, Math.min(s, len));
        e = Math.max(0, Math.min(e, len));
        if (s > e) {
            int tmp = s; s = e; e = tmp;
        }
        return new int[]{s, e};
    }

    private static int[] expandLine(Editable ed, int pos) {
        if (ed == null || ed.length() == 0) return new int[]{0, 0};
        int len = ed.length();
        int p = Math.max(0, Math.min(pos, len));
        int ls = p;
        while (ls > 0 && ed.charAt(ls - 1) != '\n') ls--;
        int le = p;
        while (le < len && ed.charAt(le) != '\n') le++;
        return new int[]{ls, le};
    }

    private static QuoteSpan.QuoteStyleSpan[] findIntersectingQuotes(Editable ed, int start, int end) {
        if (ed == null) return new QuoteSpan.QuoteStyleSpan[0];
        int[] check = (start == end) ? expandLine(ed, start) : new int[]{start, end};
        int rStart = check[0];
        int rEnd = check[1];
        if (rStart >= rEnd) {
            return ed.getSpans(start, end, QuoteSpan.QuoteStyleSpan.class);
        }
        QuoteSpan.QuoteStyleSpan[] all = ed.getSpans(rStart, rEnd, QuoteSpan.QuoteStyleSpan.class);
        if (all == null || all.length == 0) return new QuoteSpan.QuoteStyleSpan[0];
        ArrayList<QuoteSpan.QuoteStyleSpan> matches = new ArrayList<>(all.length);
        for (QuoteSpan.QuoteStyleSpan qs : all) {
            int ss = ed.getSpanStart(qs);
            int se = ed.getSpanEnd(qs);
            if (se > rStart && ss < rEnd) matches.add(qs);
        }
        return matches.toArray(new QuoteSpan.QuoteStyleSpan[0]);
    }

    private static void removeQuoteSpans(Editable ed, QuoteSpan.QuoteStyleSpan[] spans) {
        if (ed == null || spans == null) return;
        for (QuoteSpan.QuoteStyleSpan qs : spans) {
            if (qs == null) continue;
            ed.removeSpan(qs);
            if (qs.span != null) ed.removeSpan(qs.span);
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        list.add(new ThemeDescription(contentView, 0, null, null, null, () -> {
            applyFakeChatWallpaper(getParentActivity());
            applyChatThemeColors();
            if (headerContainer != null) headerContainer.bind();
            if (chatAdapter != null) chatAdapter.notifyDataSetChanged();
            invalidateVisibleChatCells();
        }, Theme.key_chat_messagePanelBackground));
        return list;
    }

    // -------------------------------------------------------------------------
    // Group Participant Sender Picker & Channel Views Editor
    // -------------------------------------------------------------------------

    private void showGroupSenderPickerSheet() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        final List<Long> ids = new ArrayList<>();
        final List<String> names = new ArrayList<>();

        items.add(ColgramUiKit.ChoiceItem.of("Вы (исходящее)", "Отправлять от своего имени справа", R.drawable.msg_send));
        ids.add(-1L);
        names.add("");

        LinkedHashMap<String, Long> known = new LinkedHashMap<>();
        MessagesController mc = MessagesController.getInstance(currentAccount);
        for (int i = storedMessages.size() - 1; i >= 0; i--) {
            ColgramFakeChatStore.FakeMessage m = storedMessages.get(i);
            if (m == null || m.isOut) continue;
            String sName = m.senderName;
            if (TextUtils.isEmpty(sName) && m.senderUserId > 0L) {
                TLRPC.User u = mc.getUser(m.senderUserId);
                if (u != null) sName = UserObject.getUserName(u);
            }
            if (!TextUtils.isEmpty(sName) && !known.containsKey(sName)) {
                known.put(sName, m.senderUserId);
                if (known.size() >= 8) break;
            }
        }
        for (Map.Entry<String, Long> e : known.entrySet()) {
            items.add(ColgramUiKit.ChoiceItem.of(e.getKey(), "Участник из этого чата", R.drawable.msg_contacts));
            ids.add(e.getValue());
            names.add(e.getKey());
        }

        final int idxPickTg = items.size();
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать пользователя Telegram", "Подтянет имя и аватар из Telegram", R.drawable.msg_search));
        final int idxCustom = items.size();
        items.add(ColgramUiKit.ChoiceItem.of("Ввести имя участника вручную", "Любой произвольный ник в группе", R.drawable.msg_edit));

        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_contacts,
                "От кого писать в группе",
                "Сейчас: " + resolveActiveSenderLabel(),
                items, idx -> {
                    if (idx == 0) {
                        sendAsOut = true;
                        updateOverflowMenuItems();
                    } else if (idx > 0 && idx < idxPickTg) {
                        sendAsOut = false;
                        activeGroupSenderUserId = ids.get(idx);
                        activeGroupSenderName = names.get(idx);
                        updateOverflowMenuItems();
                    } else if (idx == idxPickTg) {
                        pickTelegramUserForSender((uid, uname) -> {
                            sendAsOut = false;
                            activeGroupSenderUserId = uid;
                            activeGroupSenderName = uname;
                            updateOverflowMenuItems();
                        });
                    } else if (idx == idxCustom) {
                        ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_edit,
                                "Имя участника", null, "Например: Алексей", activeGroupSenderName,
                                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                                false, false, true, "Выбрать",
                                val -> {
                                    String clean = val == null ? "" : val.trim();
                                    if (!clean.isEmpty()) {
                                        sendAsOut = false;
                                        activeGroupSenderUserId = 0L;
                                        activeGroupSenderName = clean;
                                        updateOverflowMenuItems();
                                    }
                                }, null, null);
                    }
                });
    }

    private void showEditMessageSenderSheet(final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать пользователя Telegram", "Подтянет имя и аватар", R.drawable.msg_contacts));
        items.add(ColgramUiKit.ChoiceItem.of("Ввести имя вручную", "Любое имя автора сообщения", R.drawable.msg_edit));
        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_contacts,
                "Изменить автора сообщения", null, items, idx -> {
                    if (idx == 0) {
                        pickTelegramUserForSender((uid, uname) -> {
                            ColgramFakeChatStore.FakeMessage upd = msg.copy();
                            upd.senderUserId = uid;
                            upd.senderName = uname;
                            updateMessageAsync(upd);
                        });
                    } else if (idx == 1) {
                        ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_edit,
                                "Имя автора", null, "Например: Иван", msg.senderName,
                                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS,
                                false, false, true, "Сохранить",
                                val -> {
                                    String clean = val == null ? "" : val.trim();
                                    if (!clean.isEmpty()) {
                                        ColgramFakeChatStore.FakeMessage upd = msg.copy();
                                        upd.senderUserId = 0L;
                                        upd.senderName = clean;
                                        updateMessageAsync(upd);
                                    }
                                }, null, null);
                    }
                });
    }

    private void showEditMessageViewsSheet(final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null) return;
        ColgramUiKit.showInputSheet(act, resourceProvider, R.drawable.msg_seen,
                "Количество просмотров", "Укажите число просмотров поста (0 = скрыть)",
                "Например: 1540", String.valueOf(Math.max(0, msg.viewsCount)),
                InputType.TYPE_CLASS_NUMBER, false, false, true, "Сохранить",
                val -> {
                    int views = 0;
                    try {
                        views = Math.max(0, Integer.parseInt(val == null ? "0" : val.trim()));
                    } catch (NumberFormatException ignored) {}
                    ColgramFakeChatStore.FakeMessage upd = msg.copy();
                    upd.viewsCount = views;
                    updateMessageAsync(upd);
                }, null, null);
    }

    private interface OnSenderPicked {
        void onPicked(long userId, String displayName);
    }

    private void pickTelegramUserForSender(final OnSenderPicked cb) {
        if (cb == null) return;
        Bundle args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_USERS_ONLY);
        args.putBoolean("allowGlobalSearch", true);
        args.putBoolean("checkCanWrite", false);
        DialogsActivity picker = new DialogsActivity(args);
        picker.setDelegate((fragment, dids, text, param, notify, sched, rep, topics) -> {
            if (dids == null || dids.isEmpty()) return false;
            long uid = dids.get(0).dialogId;
            if (uid > 0L) {
                TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(uid);
                String name = u != null ? UserObject.getUserName(u) : ("User " + uid);
                cb.onPicked(uid, name);
            }
            fragment.finishFragment();
            return true;
        });
        presentFragment(picker);
    }

    // -------------------------------------------------------------------------
    // Full & Partial Real-Chat / Group / Channel Importer (Read-Only from cache4.db!)
    // -------------------------------------------------------------------------

    private void openRealChatImportFlow() {
        if (thread == null) return;
        long linked = thread.resolveRealDialogId();
        if (linked != 0L) {
            showImportIntoExistingThreadSheet(this, currentAccount, thread.id, linked, () -> reloadMessagesAsync(true));
            return;
        }
        Bundle args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_DEFAULT);
        args.putBoolean("allowGlobalSearch", false);
        args.putBoolean("checkCanWrite", false);
        DialogsActivity picker = new DialogsActivity(args);
        picker.setDelegate((fragment, dids, text, param, notify, sched, rep, topics) -> {
            if (dids == null || dids.isEmpty()) return false;
            long did = dids.get(0).dialogId;
            fragment.finishFragment();
            if (DialogObject.isEncryptedDialog(did)) {
                AndroidUtilities.runOnUIThread(() -> ColgramUiKit.showNotice(
                        ColgramFakeChatActivity.this, R.drawable.msg_secret,
                        "Секретный чат недоступен для прямого импорта — выберите обычный диалог", true), 120);
                return true;
            }
            if (did != 0L && thread != null) {
                final long pickedDid = did;
                final long tid = thread.id;
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && getParentActivity() != null && !getParentActivity().isFinishing()) {
                        showImportIntoExistingThreadSheet(ColgramFakeChatActivity.this, currentAccount, tid, pickedDid,
                                () -> reloadMessagesAsync(true));
                    }
                }, 180L);
            }
            return true;
        });
        presentFragment(picker);
    }

    /**
     * Entry point from real `ChatActivity` (DM / Group / Supergroup / Channel) AND `ColgramFakeChatListActivity`:
     * lets user transfer preselected messages, full history (up to 200), last 40, pick a partial subset manually,
     * or open an empty fake chat clone of the real dialog.
     */
    public static void showImportOrOpenSheet(
            final BaseFragment host,
            final int account,
            final long dialogId,
            final List<MessageObject> preselected) {
        if (host == null || dialogId == 0L) return;
        final Activity act = host.getParentActivity();
        if (act == null || act.isFinishing()) return;
        final Theme.ResourcesProvider rp = host.getResourceProvider();

        final String peerLabel = describeRealDialog(account, dialogId);
        final boolean hasPreselected = preselected != null && !preselected.isEmpty();

        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        if (hasPreselected) {
            items.add(ColgramUiKit.ChoiceItem.of(
                    "Перенести выделенные (" + preselected.size() + ")",
                    "Скопирует отмеченные сообщения в диалог для редактирования",
                    R.drawable.msg_select));
        }
        items.add(ColgramUiKit.ChoiceItem.of(
                "Перенести весь чат (до 200 соо)",
                "Полная копия с ответами, реакциями и медиа",
                R.drawable.msg_download));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Перенести последние 40 сообщений",
                "Быстрый перенос свежей переписки с полным редактированием",
                R.drawable.msg_forward));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Выбрать часть сообщений вручную",
                "Отметить галочками нужные сообщения из истории",
                R.drawable.msg_list));
        items.add(ColgramUiKit.ChoiceItem.of(
                "Открыть пустой чат",
                "Только шапка и профиль без переноса сообщений",
                R.drawable.msg_secret));

        ColgramUiKit.showChoiceSheet(act, rp, R.drawable.msg_secret,
                "Открыть диалог", peerLabel, items, idx -> {
                    int shift = hasPreselected ? 1 : 0;
                    if (hasPreselected && idx == 0) {
                        List<TLRPC.Message> raw = new ArrayList<>(preselected.size());
                        for (int i = 0; i < preselected.size(); i++) {
                            MessageObject mo = preselected.get(i);
                            if (mo != null && mo.messageOwner != null) raw.add(mo.messageOwner);
                        }
                        Collections.sort(raw, (a, b) -> {
                            int cmp = Integer.compare(a.date, b.date);
                            return cmp != 0 ? cmp : Integer.compare(a.id, b.id);
                        });
                        createDialogThreadAndImportAsync(host, account, dialogId, raw, true);
                    } else if (idx == shift) {
                        loadRealMessagesAsync(account, dialogId, 200, loaded -> {
                            if (loaded.isEmpty()) {
                                ColgramUiKit.showNotice(host, R.drawable.msg_info, "В кэше нет сообщений этого чата", true);
                                if (host.getParentLayout() != null && !host.isFinishing() && host.getParentActivity() != null) {
                                    host.presentFragment(openForDialog(dialogId));
                                }
                                return;
                            }
                            createDialogThreadAndImportAsync(host, account, dialogId, loaded, true);
                        });
                    } else if (idx == shift + 1) {
                        loadRealMessagesAsync(account, dialogId, 40, loaded -> {
                            if (loaded.isEmpty()) {
                                ColgramUiKit.showNotice(host, R.drawable.msg_info, "В кэше нет сообщений этого чата", true);
                                if (host.getParentLayout() != null && !host.isFinishing() && host.getParentActivity() != null) {
                                    host.presentFragment(openForDialog(dialogId));
                                }
                                return;
                            }
                            createDialogThreadAndImportAsync(host, account, dialogId, loaded, true);
                        });
                    } else if (idx == shift + 2) {
                        loadRealMessagesAsync(account, dialogId, 160, loaded -> {
                            if (loaded.isEmpty()) {
                                ColgramUiKit.showNotice(host, R.drawable.msg_info, "В кэше нет сообщений этого чата", true);
                                return;
                            }
                            showPartialMessagePickerSheet(host, account, dialogId, loaded, chosen -> {
                                if (!chosen.isEmpty()) {
                                    createDialogThreadAndImportAsync(host, account, dialogId, chosen, true);
                                }
                            });
                        });
                    } else if (idx == shift + 3) {
                        if (host.getParentLayout() != null && !host.isFinishing() && host.getParentActivity() != null) {
                            host.presentFragment(openForDialog(dialogId));
                        }
                    }
                });
    }

    private static void showImportIntoExistingThreadSheet(
            final BaseFragment host,
            final int account,
            final long targetThreadId,
            final long sourceDialogId,
            final Runnable onImportedUi) {
        Activity act = host.getParentActivity();
        if (act == null || act.isFinishing()) return;
        Theme.ResourcesProvider rp = host.getResourceProvider();

        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Добавить весь чат (до 200 соо)", "Скопирует историю в конец этого чата", R.drawable.msg_download));
        items.add(ColgramUiKit.ChoiceItem.of("Добавить последние 40 сообщений", "Быстрый перенос свежей части диалога", R.drawable.msg_forward));
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать часть сообщений вручную", "Отметить галочками нужные сообщения", R.drawable.msg_list));

        ColgramUiKit.showChoiceSheet(act, rp, R.drawable.msg_download,
                "Импорт из обычного чата", describeRealDialog(account, sourceDialogId), items, idx -> {
                    if (idx == 0) {
                        loadRealMessagesAsync(account, sourceDialogId, 200, loaded ->
                                importRawIntoThreadAsync(host, account, targetThreadId, loaded, false, onImportedUi));
                    } else if (idx == 1) {
                        loadRealMessagesAsync(account, sourceDialogId, 40, loaded ->
                                importRawIntoThreadAsync(host, account, targetThreadId, loaded, false, onImportedUi));
                    } else if (idx == 2) {
                        loadRealMessagesAsync(account, sourceDialogId, 160, loaded -> {
                            if (loaded.isEmpty()) {
                                ColgramUiKit.showNotice(host, R.drawable.msg_info, "В кэше нет сообщений", true);
                                return;
                            }
                            showPartialMessagePickerSheet(host, account, sourceDialogId, loaded, chosen -> {
                                if (!chosen.isEmpty()) {
                                    importRawIntoThreadAsync(host, account, targetThreadId, chosen, false, onImportedUi);
                                }
                            });
                        });
                    }
                });
    }

    private static String describeRealDialog(int account, long dialogId) {
        MessagesController mc = MessagesController.getInstance(account);
        if (dialogId < 0L) {
            TLRPC.Chat c = mc.getChat(-dialogId);
            if (c != null) {
                String kind = ChatObject.isChannelAndNotMegaGroup(c) ? "Канал" : "Группа";
                return kind + " · " + (TextUtils.isEmpty(c.title) ? ("Чат " + (-dialogId)) : c.title);
            }
            return "Чат " + (-dialogId);
        }
        TLRPC.User u = mc.getUser(dialogId);
        return u != null ? UserObject.getUserName(u) : ("User " + dialogId);
    }

    private interface OnRealMessagesLoaded {
        void onLoaded(List<TLRPC.Message> messages);
    }

    /** Strictly READ-ONLY query of Telegram's `messages_v2` on `MessagesStorage.getStorageQueue()`. */
    private static void loadRealMessagesAsync(
            final int account,
            final long dialogId,
            final int limit,
            final OnRealMessagesLoaded cb) {
        if (cb == null) return;
        final int safeLimit = Math.max(1, Math.min(300, limit));
        MessagesStorage storage = MessagesStorage.getInstance(account);
        if (storage == null || storage.getStorageQueue() == null) {
            AndroidUtilities.runOnUIThread(() -> cb.onLoaded(Collections.emptyList()));
            return;
        }
        storage.getStorageQueue().postRunnable(() -> {
            List<TLRPC.Message> out = new ArrayList<>();
            SQLiteCursor cursor = null;
            try {
                SQLiteDatabase db = storage.getDatabase();
                if (db != null) {
                    long clientUid = UserConfig.getInstance(account).getClientUserId();
                    cursor = db.queryFinalized(String.format(
                            Locale.US,
                            "SELECT data, mid, date, read_state, send_state FROM messages_v2 WHERE uid = %d ORDER BY date DESC, mid DESC LIMIT %d",
                            dialogId, safeLimit));
                    while (cursor.next()) {
                        NativeByteBuffer data = cursor.byteBufferValue(0);
                        if (data == null) continue;
                        try {
                            TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                            if (m != null) {
                                m.readAttachPath(data, clientUid);
                                int mid = cursor.intValue(1);
                                int date = cursor.intValue(2);
                                int readState = cursor.intValue(3);
                                int sendState = cursor.intValue(4);
                                if (mid != 0) m.id = mid;
                                if (date != 0) m.date = date;
                                m.send_state = sendState;
                                m.dialog_id = dialogId;
                                MessageObject.setUnreadFlags(m, readState);
                                out.add(m);
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            data.reuse();
                        }
                    }
                }
            } catch (Throwable err) {
                FileLog.e(err);
            } finally {
                if (cursor != null) {
                    try { cursor.dispose(); } catch (Throwable ignored) {}
                }
            }
            Collections.reverse(out);
            AndroidUtilities.runOnUIThread(() -> cb.onLoaded(out));
        });
    }

    private static void showPartialMessagePickerSheet(
            final BaseFragment host,
            final int account,
            final long dialogId,
            final List<TLRPC.Message> messages,
            final OnRealMessagesLoaded onConfirmed) {
        final Activity act = host.getParentActivity();
        if (act == null || act.isFinishing() || messages == null || messages.isEmpty()) return;
        final Theme.ResourcesProvider rp = host.getResourceProvider();
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final Set<Integer> selectedIds = new HashSet<>();
        int defaultStart = Math.max(0, messages.size() - 25);
        for (int i = defaultStart; i < messages.size(); i++) {
            selectedIds.add(messages.get(i).id);
        }

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_list, pal.accentPrimary,
                "Выбрать сообщения для переноса",
                describeRealDialog(account, dialogId) + " · всего " + messages.size(),
                null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout quickRow = new LinearLayout(act);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView btnAll = ColgramUiKit.makePillChip(act, "Выбрать все", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        TextView btnNone = ColgramUiKit.makePillChip(act, "Снять все", pal.chipSurface, pal.textSecondary, pal.borderSubtle);
        quickRow.addView(btnAll, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
        quickRow.addView(btnNone, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(quickRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        final TextView importBtn = ColgramUiKit.makeCtaButton(
                act, "Перенести (" + selectedIds.size() + ")",
                pal.accentPrimary, pal.onAccentPrimary, false, 0);

        final Runnable refreshBtnText = () -> {
            importBtn.setText("Перенести (" + selectedIds.size() + ")");
            importBtn.setAlpha(selectedIds.isEmpty() ? 0.5f : 1f);
        };

        RecyclerListView rv = new RecyclerListView(act, rp);
        rv.setLayoutManager(new LinearLayoutManager(act, LinearLayoutManager.VERTICAL, false));
        final MessagesController mc = MessagesController.getInstance(account);
        final RecyclerListView.SelectionAdapter adapter = new RecyclerListView.SelectionAdapter() {
            @Override public int getItemCount() { return messages.size(); }
            @Override public boolean isEnabled(RecyclerView.ViewHolder holder) { return true; }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(10), AndroidUtilities.dp(8));
                row.setBackground(Theme.getSelectorDrawable(false));
                row.setLayoutParams(new RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));

                CheckBox2 cb = new CheckBox2(act, 21, rp);
                cb.setColor(Theme.key_featuredStickers_addButton, Theme.key_checkboxDisabled, Theme.key_checkboxCheck);
                cb.setDrawUnchecked(true);
                cb.setTag("cb");
                row.addView(cb, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                LinearLayout txtCol = new LinearLayout(act);
                txtCol.setOrientation(LinearLayout.VERTICAL);
                TextView top = new TextView(act);
                top.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                top.setTypeface(AndroidUtilities.bold());
                top.setSingleLine(true);
                top.setEllipsize(TextUtils.TruncateAt.END);
                top.setTag("top");
                txtCol.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                TextView body = new TextView(act);
                body.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                body.setMaxLines(2);
                body.setEllipsize(TextUtils.TruncateAt.END);
                body.setTag("body");
                txtCol.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

                row.addView(txtCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
                return new RecyclerListView.Holder(row);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                TLRPC.Message m = messages.get(position);
                View item = holder.itemView;
                CheckBox2 cb = item.findViewWithTag("cb");
                TextView top = item.findViewWithTag("top");
                TextView body = item.findViewWithTag("body");
                cb.setChecked(selectedIds.contains(m.id), false);

                String sender = m.out ? "Вы" : resolveRealSenderLabel(mc, dialogId, m);
                String timeStr = m.date > 0 ? LocaleController.stringForMessageListDate(m.date) : "";
                String topStr = sender + (timeStr.isEmpty() ? "" : (" · " + timeStr));
                top.setText(Emoji.replaceEmoji(
                        topStr, top.getPaint() != null ? top.getPaint().getFontMetricsInt() : null, false));
                top.setTextColor(m.out ? pal.accentPrimary : pal.textSecondary);

                String preview = formatRealMessageSnippet(m);
                body.setText(Emoji.replaceEmoji(
                        preview, body.getPaint() != null ? body.getPaint().getFontMetricsInt() : null, false));
                body.setTextColor(pal.textPrimary);
            }
        };
        rv.setAdapter(adapter);
        rv.scrollToPosition(Math.max(0, messages.size() - 1));
        rv.setOnItemClickListener((v, position) -> {
            if (position < 0 || position >= messages.size()) return;
            int mid = messages.get(position).id;
            if (selectedIds.contains(mid)) {
                selectedIds.remove(mid);
            } else {
                selectedIds.add(mid);
            }
            adapter.notifyItemChanged(position);
            refreshBtnText.run();
        });

        btnAll.setOnClickListener(v -> {
            for (int i = 0; i < messages.size(); i++) selectedIds.add(messages.get(i).id);
            adapter.notifyDataSetChanged();
            refreshBtnText.run();
        });
        btnNone.setOnClickListener(v -> {
            selectedIds.clear();
            adapter.notifyDataSetChanged();
            refreshBtnText.run();
        });

        root.addView(rv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 340, 0, 0, 0, 10));

        final BottomSheet sheet = new BottomSheet(act, false, rp);
        sheet.setApplyBottomPadding(false);
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        TextView cancelBtn = ColgramUiKit.makeCtaButton(
                act, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> sheet.dismiss());
        importBtn.setOnClickListener(v -> {
            if (selectedIds.isEmpty()) return;
            List<TLRPC.Message> chosen = new ArrayList<>();
            for (int i = 0; i < messages.size(); i++) {
                TLRPC.Message m = messages.get(i);
                if (selectedIds.contains(m.id)) chosen.add(m);
            }
            sheet.dismiss();
            if (onConfirmed != null) onConfirmed.onLoaded(chosen);
        });
        root.addView(ColgramUiKit.buildAdaptiveActionButtons(act, cancelBtn, importBtn, 1f, 1.4f),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        sheet.setCustomView(root);
        try {
            host.showDialog(sheet);
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private static String resolveRealSenderLabel(MessagesController mc, long dialogId, TLRPC.Message m) {
        if (m == null) return "Собеседник";
        if (m.from_id instanceof TLRPC.TL_peerUser) {
            TLRPC.User u = mc.getUser(m.from_id.user_id);
            if (u != null) return UserObject.getUserName(u);
        }
        if (dialogId < 0L) {
            TLRPC.Chat c = mc.getChat(-dialogId);
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title;
        } else if (dialogId > 0L) {
            TLRPC.User u = mc.getUser(dialogId);
            if (u != null) return UserObject.getUserName(u);
        }
        return "Собеседник";
    }

    private static String formatRealMessageSnippet(TLRPC.Message m) {
        if (m == null) return "";
        String txt = m.message == null ? "" : m.message.replace('\n', ' ').trim();
        if (m instanceof TLRPC.TL_messageService) {
            return "[Системное событие]";
        }
        if (m.media instanceof TLRPC.TL_messageMediaPhoto) {
            return txt.isEmpty() ? "[Фото]" : ("[Фото] " + txt);
        }
        if (m.media instanceof TLRPC.TL_messageMediaDocument && m.media.document != null) {
            if (MessageObject.isVoiceMessage(m)) return "[Голосовое]";
            if (MessageObject.isStickerDocument(m.media.document)) return "[Стикер]";
            if (MessageObject.isGifDocument(m.media.document)) return "[GIF]";
            if (MessageObject.isRoundVideoDocument(m.media.document)) return "[Видеосообщение]";
            if (MessageObject.isVideoDocument(m.media.document)) return txt.isEmpty() ? "[Видео]" : ("[Видео] " + txt);
            return txt.isEmpty() ? "[Файл]" : ("[Файл] " + txt);
        }
        return txt.isEmpty() ? "[Сообщение]" : txt;
    }

    private static void createDialogThreadAndImportAsync(
            final BaseFragment host,
            final int account,
            final long dialogId,
            final List<TLRPC.Message> rawMessages,
            final boolean openAfter) {
        final Context appCtx = ApplicationLoader.applicationContext;
        if (appCtx == null || host == null) return;
        final java.lang.ref.WeakReference<BaseFragment> hostRef = new java.lang.ref.WeakReference<>(host);
        new Thread(() -> {
            try {
                ColgramFakeChatStore.init(appCtx);
                MessagesController mc = MessagesController.getInstance(account);
                ColgramFakeChatStore.FakeThread target;
                if (dialogId < 0L) {
                    TLRPC.Chat chat = mc.getChat(-dialogId);
                    boolean isChannel = chat != null && ChatObject.isChannelAndNotMegaGroup(chat);
                    String peerType = isChannel ? ColgramFakeChatStore.PEER_TYPE_CHANNEL : ColgramFakeChatStore.PEER_TYPE_GROUP;
                    String title = chat != null && !TextUtils.isEmpty(chat.title)
                            ? chat.title : (isChannel ? "Канал" : "Группа");
                    String uname = chat != null ? ChatObject.getPublicUsername(chat) : "";
                    boolean verified = chat != null && chat.verified;
                    int members = chat != null ? Math.max(0, chat.participants_count) : 0;
                    long emo = chat != null ? DialogObject.getEmojiStatusDocumentId(chat.emoji_status) : 0L;
                    target = ColgramFakeChatStore.createOrGetThreadForDialog(
                            appCtx, account, dialogId, peerType, title, uname, members, verified, false, emo);
                } else {
                    TLRPC.User u = mc.getUser(dialogId);
                    String name = u != null ? UserObject.getUserName(u) : ("User " + dialogId);
                    String uname = u != null ? UserObject.getPublicUsername(u) : "";
                    boolean verified = u != null && u.verified;
                    boolean premium = u != null && u.premium;
                    long emo = u != null ? DialogObject.getEmojiStatusDocumentId(u.emoji_status) : 0L;
                    target = ColgramFakeChatStore.createOrGetThreadForUser(
                            appCtx, account, dialogId, name, uname, verified, premium, emo);
                }
                if (target == null) {
                    AndroidUtilities.runOnUIThread(() -> {
                        BaseFragment h = hostRef.get();
                        if (h == null || h.isFinishing()) return;
                        Activity act = h.getParentActivity();
                        if (act == null || act.isFinishing() || act.isDestroyed()) return;
                        ColgramUiKit.showNotice(h, R.drawable.msg_info, "Не удалось создать чат", true);
                    });
                    return;
                }
                int imported = convertAndInsertRealMessages(appCtx, account, target.id, dialogId, rawMessages);
                final long tid = target.id;
                final String notice = imported > 0
                        ? ("Перенесено сообщений: " + imported)
                        : "Новых сообщений нет (дубликаты пропущены)";
                AndroidUtilities.runOnUIThread(() -> {
                    BaseFragment h = hostRef.get();
                    if (h == null || h.isFinishing()) return;
                    Activity act = h.getParentActivity();
                    if (act == null || act.isFinishing() || act.isDestroyed()) return;
                    if (openAfter && h.getParentLayout() != null) {
                        ColgramFakeChatActivity nextFrag = openThread(tid);
                        nextFrag.setPendingImportNotice(notice);
                        h.presentFragment(nextFrag);
                    } else if (h instanceof ColgramFakeChatActivity) {
                        ((ColgramFakeChatActivity) h).deliverOrQueueImportNotice(notice);
                    } else {
                        ColgramUiKit.showNotice(h, R.drawable.msg_download, notice, false);
                    }
                });
            } catch (Throwable err) {
                FileLog.e(err);
                AndroidUtilities.runOnUIThread(() -> {
                    BaseFragment h = hostRef.get();
                    if (h == null || h.isFinishing()) return;
                    Activity act = h.getParentActivity();
                    if (act == null || act.isFinishing() || act.isDestroyed()) return;
                    ColgramUiKit.showNotice(h, R.drawable.msg_info, "Не удалось импортировать сообщения", true);
                });
            }
        }, "colgram-fake-import").start();
    }

    private static void importRawIntoThreadAsync(
            final BaseFragment host,
            final int account,
            final long threadId,
            final List<TLRPC.Message> rawMessages,
            final boolean openAfter,
            final Runnable onDoneUi) {
        final Context appCtx = ApplicationLoader.applicationContext;
        if (appCtx == null || host == null) return;
        final java.lang.ref.WeakReference<BaseFragment> hostRef = new java.lang.ref.WeakReference<>(host);
        new Thread(() -> {
            try {
                ColgramFakeChatStore.init(appCtx);
                int imported = convertAndInsertRealMessages(appCtx, account, threadId, 0L, rawMessages);
                final String notice = imported > 0
                        ? ("Перенесено сообщений: " + imported)
                        : "Новых сообщений нет (дубликаты пропущены)";
                AndroidUtilities.runOnUIThread(() -> {
                    if (onDoneUi != null) onDoneUi.run();
                    BaseFragment h = hostRef.get();
                    if (h == null || h.isFinishing()) return;
                    Activity act = h.getParentActivity();
                    if (act == null || act.isFinishing() || act.isDestroyed()) return;
                    if (openAfter && h.getParentLayout() != null) {
                        ColgramFakeChatActivity nextFrag = openThread(threadId);
                        nextFrag.setPendingImportNotice(notice);
                        h.presentFragment(nextFrag);
                    } else if (h instanceof ColgramFakeChatActivity) {
                        ((ColgramFakeChatActivity) h).deliverOrQueueImportNotice(notice);
                    } else {
                        ColgramUiKit.showNotice(h, R.drawable.msg_download, notice, false);
                    }
                });
            } catch (Throwable err) {
                FileLog.e(err);
                AndroidUtilities.runOnUIThread(() -> {
                    BaseFragment h = hostRef.get();
                    if (h == null || h.isFinishing()) return;
                    Activity act = h.getParentActivity();
                    if (act == null || act.isFinishing() || act.isDestroyed()) return;
                    ColgramUiKit.showNotice(h, R.drawable.msg_info, "Не удалось импортировать сообщения", true);
                });
            }
        }, "colgram-fake-import-into").start();
    }

    private static File resolveCachedOrAttachFile(FileLoader fl, TLRPC.Message src) {
        if (src == null) return null;
        try {
            if (fl != null) {
                File cached = fl.getPathToMessage(src);
                if (cached != null && cached.isFile()) {
                    return cached;
                }
            }
        } catch (Throwable err) {
            FileLog.e(err);
        }
        try {
            if (!TextUtils.isEmpty(src.attachPath)) {
                File attach = new File(src.attachPath);
                if (attach.isFile()) {
                    return attach;
                }
            }
        } catch (Throwable err) {
            FileLog.e(err);
        }
        return null;
    }

    private static String buildImportDedupeKey(int dateSec, boolean out, String text) {
        return dateSec + "|" + (out ? "1" : "0") + "|" + (text == null ? "" : text.trim());
    }

    private static String appendMediaPlaceholder(String placeholder, String caption) {
        if (TextUtils.isEmpty(caption)) return placeholder;
        return placeholder + "\n" + caption;
    }

    private static int convertAndInsertRealMessages(
            Context ctx, int account, long threadId, long sourceDialogId, List<TLRPC.Message> rawMessages) {
        if (ctx == null || threadId <= 0L || rawMessages == null || rawMessages.isEmpty()) return 0;
        MessagesController mc = MessagesController.getInstance(account);
        FileLoader fl = FileLoader.getInstance(account);
        ColgramFakeChatStore.FakeThread targetThread = ColgramFakeChatStore.getThread(ctx, threadId);
        long threadRealDialogId = targetThread != null ? targetThread.realDialogId : 0L;

        // Deduplicate on re-import using dialog-scoped sourceMsgId and (timestampSec, out, text) fingerprint
        List<ColgramFakeChatStore.FakeMessage> existingMsgs = ColgramFakeChatStore.listMessages(ctx, threadId);
        Set<String> seenSourceIds = new HashSet<>();
        Set<String> seenLegacySourceIds = new HashSet<>();
        Set<String> seenTextKeys = new HashSet<>();
        Set<String> seenMediaOnlyKeys = new HashSet<>();
        if (existingMsgs != null) {
            for (int e = 0; e < existingMsgs.size(); e++) {
                ColgramFakeChatStore.FakeMessage ex = existingMsgs.get(e);
                if (ex == null) continue;
                Map<String, String> exMeta = ex.getServiceMeta();
                String smid = exMeta.get("src_mid");
                if (!TextUtils.isEmpty(smid)) {
                    seenSourceIds.add(smid);
                    if (smid.indexOf(':') < 0) {
                        seenLegacySourceIds.add(smid);
                    }
                }
                String normTxt = ex.text == null ? "" : ex.text.trim();
                if (!normTxt.isEmpty()) {
                    seenTextKeys.add(buildImportDedupeKey(ex.dateSec, ex.isOut, normTxt));
                } else {
                    seenMediaOnlyKeys.add(ex.dateSec + "|" + (ex.isOut ? "1" : "0") + "|"
                            + (ex.mediaType == null ? "" : ex.mediaType) + "|" + ex.mediaDuration + "|" + ex.msgKind);
                }
            }
        }

        List<ColgramFakeChatStore.FakeMessage> converted = new ArrayList<>(rawMessages.size());
        List<Integer> origIds = new ArrayList<>(rawMessages.size());
        List<Integer> origReplyIds = new ArrayList<>(rawMessages.size());

        for (int i = 0; i < rawMessages.size(); i++) {
            try {
                TLRPC.Message src = rawMessages.get(i);
                if (src == null) continue;
                long effDlgId = sourceDialogId != 0L
                        ? sourceDialogId
                        : (src.dialog_id != 0L ? src.dialog_id : (src.peer_id != null ? MessageObject.getPeerId(src.peer_id) : 0L));
                String bareSrcId = src.id > 0 ? String.valueOf(src.id) : "";
                String srcIdKey = src.id > 0 ? (effDlgId != 0L ? (effDlgId + ":" + src.id) : bareSrcId) : "";
                boolean legacySameDialog = !bareSrcId.isEmpty() && effDlgId != 0L && threadRealDialogId == effDlgId
                        && seenLegacySourceIds.contains(bareSrcId);
                if (!srcIdKey.isEmpty() && (seenSourceIds.contains(srcIdKey) || legacySameDialog)) {
                    continue;
                }
                if (src instanceof TLRPC.TL_messageService) {
                    if (src.action instanceof TLRPC.TL_messageActionPhoneCall) {
                        TLRPC.TL_messageActionPhoneCall call = (TLRPC.TL_messageActionPhoneCall) src.action;
                        ColgramFakeChatStore.FakeMessage fm = new ColgramFakeChatStore.FakeMessage();
                        fm.threadId = threadId;
                        fm.isOut = src.out;
                        fm.msgKind = ColgramFakeChatStore.KIND_SERVICE_CALL;
                        fm.mediaDuration = Math.max(0, call.duration);
                        fm.serviceType = call.duration > 0
                                ? (src.out ? ColgramFakeChatStore.SERVICE_CALL_OUTGOING : ColgramFakeChatStore.SERVICE_CALL_INCOMING)
                                : ColgramFakeChatStore.SERVICE_CALL_MISSED;
                        fm.dateSec = src.date > 0 ? src.date : (int) (System.currentTimeMillis() / 1000L);
                        fm.readState = ColgramFakeChatStore.READ_READ;
                        String callKey = fm.dateSec + "|" + (fm.isOut ? "1" : "0") + "||" + fm.mediaDuration + "|" + fm.msgKind;
                        if (seenMediaOnlyKeys.contains(callKey)) {
                            continue;
                        }
                        if (!srcIdKey.isEmpty()) {
                            Map<String, String> meta = fm.getServiceMeta();
                            meta.put("src_mid", srcIdKey);
                            fm.setServiceMeta(meta);
                            seenSourceIds.add(srcIdKey);
                        }
                        seenMediaOnlyKeys.add(callKey);
                        converted.add(fm);
                        origIds.add(src.id);
                        origReplyIds.add(0);
                    }
                    continue;
                }

                ColgramFakeChatStore.FakeMessage fm = new ColgramFakeChatStore.FakeMessage();
                fm.threadId = threadId;
                fm.isOut = src.out && !src.post;
                fm.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
                fm.text = src.message == null ? "" : src.message;
                if (src.entities != null && !src.entities.isEmpty()) {
                    fm.setEntities(fromTlMessageEntities(src.entities, fm.text.length()));
                }
                fm.dateSec = src.date > 0 ? src.date : (int) (System.currentTimeMillis() / 1000L);
                fm.editDateSec = Math.max(0, src.edit_date);
                if (src.send_state == MessageObject.MESSAGE_SEND_STATE_SENDING) {
                    fm.readState = ColgramFakeChatStore.READ_SENDING;
                } else if (src.send_state == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) {
                    fm.readState = ColgramFakeChatStore.READ_ERROR;
                } else {
                    fm.readState = src.unread ? ColgramFakeChatStore.READ_SENT : ColgramFakeChatStore.READ_READ;
                }
                fm.viewsCount = Math.max(0, src.views);

                if (src.from_id instanceof TLRPC.TL_peerUser) {
                    fm.senderUserId = src.from_id.user_id;
                    TLRPC.User su = mc.getUser(src.from_id.user_id);
                    if (su != null) {
                        fm.senderName = UserObject.getUserName(su);
                    }
                }
                if (src.fwd_from != null) {
                    if (src.fwd_from.from_id instanceof TLRPC.TL_peerUser) {
                        fm.fwdFromUserId = src.fwd_from.from_id.user_id;
                        TLRPC.User fu = mc.getUser(fm.fwdFromUserId);
                        fm.fwdFromName = fu != null ? UserObject.getUserName(fu) : "";
                    } else if (!TextUtils.isEmpty(src.fwd_from.from_name)) {
                        fm.fwdFromName = src.fwd_from.from_name;
                    }
                }
                if (src.reactions != null && src.reactions.results != null && !src.reactions.results.isEmpty()) {
                    List<ColgramFakeChatStore.FakeReaction> reacts = new ArrayList<>();
                    for (int r = 0; r < src.reactions.results.size(); r++) {
                        TLRPC.ReactionCount rc = src.reactions.results.get(r);
                        if (rc == null || rc.reaction == null) continue;
                        if (rc.reaction instanceof TLRPC.TL_reactionCustomEmoji) {
                            ColgramFakeChatStore.FakeReaction fr = ColgramFakeChatStore.FakeReaction.customEmoji(
                                    ((TLRPC.TL_reactionCustomEmoji) rc.reaction).document_id, Math.max(1, rc.count), rc.chosen);
                            fr.chosenOrder = rc.chosen_order;
                            reacts.add(fr);
                        } else if (rc.reaction instanceof TLRPC.TL_reactionEmoji) {
                            ColgramFakeChatStore.FakeReaction fr = ColgramFakeChatStore.FakeReaction.unicode(
                                    ((TLRPC.TL_reactionEmoji) rc.reaction).emoticon, Math.max(1, rc.count), rc.chosen);
                            fr.chosenOrder = rc.chosen_order;
                            reacts.add(fr);
                        }
                    }
                    fm.setReactions(reacts);
                }

                // Copy locally cached media into isolated fake-chat directory (zero Telegram cache mutation!)
                if (src.media instanceof TLRPC.TL_messageMediaPhoto && src.media.photo != null) {
                    File cached = resolveCachedOrAttachFile(fl, src);
                    if (cached != null && cached.isFile()) {
                        String copied = ColgramFakeChatStore.copyFileToThreadMedia(ctx, threadId, cached, "imp_photo");
                        if (!TextUtils.isEmpty(copied)) {
                            BitmapFactory.Options opts = new BitmapFactory.Options();
                            opts.inJustDecodeBounds = true;
                            BitmapFactory.decodeFile(copied, opts);
                            fm.mediaType = ColgramFakeChatStore.MEDIA_PHOTO;
                            fm.mediaPath = copied;
                            fm.thumbPath = copied;
                            fm.mediaW = opts.outWidth > 0 ? opts.outWidth : 1280;
                            fm.mediaH = opts.outHeight > 0 ? opts.outHeight : 960;
                            fm.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(copied).length());
                        }
                    }
                    if (TextUtils.isEmpty(fm.mediaType)) {
                        fm.text = appendMediaPlaceholder("[Фото]", fm.text);
                    }
                } else if (src.media instanceof TLRPC.TL_messageMediaDocument && src.media.document != null) {
                    TLRPC.Document doc = src.media.document;
                    boolean isRealSticker = MessageObject.isStickerDocument(doc)
                            || MessageObject.isAnimatedStickerDocument(doc, true);
                    String docFileName = "";
                    String audioTitle = "";
                    String audioPerformer = "";
                    int audioDur = 0;
                    boolean isAudioMusic = MessageObject.isMusicDocument(doc);
                    if (doc.attributes != null) {
                        for (int a = 0; a < doc.attributes.size(); a++) {
                            TLRPC.DocumentAttribute da = doc.attributes.get(a);
                            if (da instanceof TLRPC.TL_documentAttributeFilename && !TextUtils.isEmpty(da.file_name)) {
                                docFileName = da.file_name;
                            } else if (da instanceof TLRPC.TL_documentAttributeAudio && !da.voice) {
                                isAudioMusic = true;
                                audioDur = Math.max(1, (int) Math.round(da.duration));
                                if (!TextUtils.isEmpty(da.title)) audioTitle = da.title;
                                if (!TextUtils.isEmpty(da.performer)) audioPerformer = da.performer;
                            }
                        }
                    }
                    if (isRealSticker || MessageObject.isGifDocument(doc)) {
                        String importedMediaType = isRealSticker
                                ? ColgramFakeChatStore.MEDIA_STICKER
                                : ColgramFakeChatStore.MEDIA_GIF;
                        SerializedData sd = null;
                        try {
                            sd = new SerializedData();
                            doc.serializeToStream(sd);
                            byte[] blob = sd.toByteArray();
                            if (blob != null && blob.length > 0) {
                                fm.tlDocBlob = blob;
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            if (sd != null) {
                                try { sd.cleanup(); } catch (Throwable ignored) {}
                            }
                        }
                        File cachedDoc = resolveCachedOrAttachFile(fl, src);
                        String copiedDoc = (cachedDoc != null && cachedDoc.isFile())
                                ? ColgramFakeChatStore.copyFileToThreadMedia(
                                        ctx, threadId, cachedDoc, isRealSticker ? "imp_sticker" : "imp_gif")
                                : "";
                        int docW = 0;
                        int docH = 0;
                        int docDur = 0;
                        String docAlt = "";
                        if (doc.attributes != null) {
                            for (int a = 0; a < doc.attributes.size(); a++) {
                                TLRPC.DocumentAttribute da = doc.attributes.get(a);
                                if (da instanceof TLRPC.TL_documentAttributeImageSize) {
                                    if (docW <= 0) docW = da.w;
                                    if (docH <= 0) docH = da.h;
                                } else if (da instanceof TLRPC.TL_documentAttributeVideo) {
                                    if (da.w > 0) docW = da.w;
                                    if (da.h > 0) docH = da.h;
                                    if (da.duration > 0) docDur = Math.max(1, (int) Math.round(da.duration));
                                } else if (da instanceof TLRPC.TL_documentAttributeSticker && !TextUtils.isEmpty(da.alt)) {
                                    docAlt = da.alt;
                                }
                            }
                        }
                        fm.applyDocumentMetadata(
                                importedMediaType,
                                doc.id,
                                doc.access_hash,
                                doc.file_reference,
                                doc.dc_id,
                                doc.mime_type,
                                docW,
                                docH,
                                docDur,
                                (int) Math.min(Integer.MAX_VALUE, Math.max(0L, doc.size)),
                                docAlt,
                                copiedDoc);
                    } else if (MessageObject.isVoiceMessage(src)) {
                        File cached = resolveCachedOrAttachFile(fl, src);
                        String copied = (cached != null && cached.isFile())
                                ? ColgramFakeChatStore.copyFileToThreadMedia(ctx, threadId, cached, "imp_voice")
                                : "";
                        if (!TextUtils.isEmpty(copied)) {
                            int dur = 5;
                            byte[] wf = null;
                            if (doc.attributes != null) {
                                for (int a = 0; a < doc.attributes.size(); a++) {
                                    TLRPC.DocumentAttribute da = doc.attributes.get(a);
                                    if (da instanceof TLRPC.TL_documentAttributeAudio) {
                                        dur = Math.max(1, (int) Math.round(da.duration));
                                        wf = da.waveform;
                                        break;
                                    }
                                }
                            }
                            fm.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
                            fm.mediaPath = copied;
                            fm.mediaDuration = dur;
                            fm.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(copied).length());
                            fm.setWaveformBytes(wf != null && wf.length > 0
                                    ? wf : ColgramFakeChatStore.generateSyntheticWaveform(dur, src.id));
                        } else {
                            fm.text = appendMediaPlaceholder("[Голосовое]", fm.text);
                        }
                    } else if (MessageObject.isVideoDocument(doc) || MessageObject.isRoundVideoDocument(doc)) {
                        boolean isRoundVideo = MessageObject.isRoundVideoDocument(doc);
                        int vidDur = 0;
                        if (doc.attributes != null) {
                            for (int a = 0; a < doc.attributes.size(); a++) {
                                TLRPC.DocumentAttribute da = doc.attributes.get(a);
                                if (da instanceof TLRPC.TL_documentAttributeVideo) {
                                    vidDur = Math.max(0, (int) Math.round(da.duration));
                                    if (da.round_message) {
                                        isRoundVideo = true;
                                    }
                                    break;
                                }
                            }
                        }
                        File cached = resolveCachedOrAttachFile(fl, src);
                        if (cached != null && cached.isFile()) {
                            String copied = ColgramFakeChatStore.copyFileToThreadMedia(ctx, threadId, cached, "imp_video");
                            if (!TextUtils.isEmpty(copied)) {
                                fm.mediaType = ColgramFakeChatStore.MEDIA_VIDEO;
                                fm.mediaPath = copied;
                                fm.thumbPath = "";
                                fm.mediaW = isRoundVideo ? 400 : 720;
                                fm.mediaH = isRoundVideo ? 400 : 1280;
                                fm.mediaDuration = Math.max(1, vidDur > 0 ? vidDur : 5);
                                if (doc.attributes != null) {
                                    for (int a = 0; a < doc.attributes.size(); a++) {
                                        TLRPC.DocumentAttribute da = doc.attributes.get(a);
                                        if (da instanceof TLRPC.TL_documentAttributeVideo) {
                                            fm.mediaW = Math.max(160, da.w);
                                            fm.mediaH = Math.max(160, da.h);
                                            fm.mediaDuration = Math.max(1, (int) Math.round(da.duration));
                                            if (da.round_message) {
                                                isRoundVideo = true;
                                            }
                                            break;
                                        }
                                    }
                                }
                                if (isRoundVideo) {
                                    Map<String, String> meta = fm.getServiceMeta();
                                    meta.put("round", "1");
                                    fm.setServiceMeta(meta);
                                }
                                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                                try {
                                    mmr.setDataSource(copied);
                                    Bitmap frame = mmr.getFrameAtTime(0);
                                    if (frame != null) {
                                        File dir = ColgramFakeChatStore.getThreadMediaDir(ctx, threadId);
                                        if (dir != null) {
                                            File tf = new File(dir, "imp_vthumb_" + System.currentTimeMillis() + "_" + i + ".jpg");
                                            try (FileOutputStream fos = new FileOutputStream(tf)) {
                                                frame.compress(Bitmap.CompressFormat.JPEG, 85, fos);
                                                fm.thumbPath = tf.getAbsolutePath();
                                            }
                                        }
                                        frame.recycle();
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    try { mmr.release(); } catch (Throwable ignored) {}
                                }
                                fm.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(copied).length());
                            }
                        }
                        if (TextUtils.isEmpty(fm.mediaType)) {
                            String vLabel = isRoundVideo ? "[Видеосообщение]" : "[Видео]";
                            fm.text = appendMediaPlaceholder(vLabel, fm.text);
                        }
                    } else if (isAudioMusic) {
                        File cached = resolveCachedOrAttachFile(fl, src);
                        if (cached != null && cached.isFile()) {
                            String copied = ColgramFakeChatStore.copyFileToThreadMedia(ctx, threadId, cached, "imp_audio");
                            if (!TextUtils.isEmpty(copied)) {
                                fm.mediaType = ColgramFakeChatStore.MEDIA_AUDIO;
                                fm.mediaPath = copied;
                                fm.mimeType = !TextUtils.isEmpty(doc.mime_type) ? doc.mime_type : "audio/mpeg";
                                fm.mediaDuration = Math.max(1, audioDur);
                                fm.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(copied).length());
                                String fn = !TextUtils.isEmpty(docFileName) ? docFileName : new File(copied).getName();
                                fm.setAudioMetadata(!TextUtils.isEmpty(audioTitle) ? audioTitle : fn, audioPerformer);
                                fm.setFileName(fn);
                                fm.syncDocumentMetaToServiceMeta();
                            }
                        }
                        if (TextUtils.isEmpty(fm.mediaType)) {
                            String label = !TextUtils.isEmpty(audioTitle)
                                    ? (!TextUtils.isEmpty(audioPerformer) ? (audioPerformer + " — " + audioTitle) : audioTitle)
                                    : (!TextUtils.isEmpty(docFileName) ? docFileName : "Аудио");
                            fm.text = appendMediaPlaceholder("[Аудио: " + label + "]", fm.text);
                        }
                    } else {
                        File cached = resolveCachedOrAttachFile(fl, src);
                        String fn = !TextUtils.isEmpty(docFileName) ? docFileName : "Файл";
                        if (cached != null && cached.isFile()) {
                            String copied = ColgramFakeChatStore.copyFileToThreadMedia(ctx, threadId, cached, "imp_file");
                            if (!TextUtils.isEmpty(copied)) {
                                fm.mediaType = ColgramFakeChatStore.MEDIA_FILE;
                                fm.mediaPath = copied;
                                fm.mimeType = !TextUtils.isEmpty(doc.mime_type) ? doc.mime_type : guessMimeFromFileName(fn);
                                fm.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(copied).length());
                                fm.setFileName(fn);
                                fm.syncDocumentMetaToServiceMeta();
                            }
                        }
                        if (TextUtils.isEmpty(fm.mediaType)) {
                            fm.text = appendMediaPlaceholder("[Файл: " + fn + "]", fm.text);
                        }
                    }
                } else if (src.media instanceof TLRPC.TL_messageMediaGeo
                        || src.media instanceof TLRPC.TL_messageMediaGeoLive
                        || src.media instanceof TLRPC.TL_messageMediaVenue) {
                    if (src.media.geo != null) {
                        fm.mediaType = ColgramFakeChatStore.MEDIA_LOCATION;
                        fm.setGeoCoords(src.media.geo.lat, src.media.geo._long);
                    }
                    if (src.media instanceof TLRPC.TL_messageMediaVenue) {
                        String venueTitle = src.media.title == null ? "" : src.media.title.trim();
                        String venueAddr = src.media.address == null ? "" : src.media.address.trim();
                        String place = !venueTitle.isEmpty() && !venueAddr.isEmpty()
                                ? (venueTitle + " · " + venueAddr)
                                : (!venueTitle.isEmpty() ? venueTitle : venueAddr);
                        if (!place.isEmpty()) {
                            fm.text = appendMediaPlaceholder("[Геолокация: " + place + "]", fm.text);
                        }
                    } else if (TextUtils.isEmpty(fm.mediaType)) {
                        fm.text = appendMediaPlaceholder("[Геолокация]", fm.text);
                    }
                } else if (src.media instanceof TLRPC.TL_messageMediaPoll) {
                    TLRPC.TL_messageMediaPoll mp = (TLRPC.TL_messageMediaPoll) src.media;
                    ColgramFakeChatStore.PollData pd = new ColgramFakeChatStore.PollData();
                    if (mp.poll != null) {
                        pd.id = mp.poll.id;
                        pd.question = (mp.poll.question != null && mp.poll.question.text != null)
                                ? mp.poll.question.text.trim() : "";
                        pd.closed = mp.poll.closed;
                        pd.publicVoters = mp.poll.public_voters;
                        pd.multipleChoice = mp.poll.multiple_choice;
                        pd.quiz = mp.poll.quiz;
                        if (mp.poll.answers != null) {
                            for (int ai = 0; ai < mp.poll.answers.size(); ai++) {
                                TLRPC.PollAnswer ans = mp.poll.answers.get(ai);
                                if (ans == null) continue;
                                ColgramFakeChatStore.PollOptionData od = new ColgramFakeChatStore.PollOptionData();
                                od.text = (ans.text != null && ans.text.text != null) ? ans.text.text : "";
                                byte[] optBytes = ans.option != null ? ans.option : new byte[0];
                                if (optBytes.length > 0) {
                                    od.optionB64 = org.colgram.core.ColgramBase64.encodeToString(optBytes);
                                }
                                if (mp.results != null && mp.results.results != null) {
                                    for (TLRPC.PollAnswerVoters av : mp.results.results) {
                                        if (av != null && av.option != null && java.util.Arrays.equals(av.option, optBytes)) {
                                            od.voters = Math.max(0, av.voters);
                                            od.chosen = av.chosen;
                                            od.correct = av.correct;
                                            break;
                                        }
                                    }
                                }
                                pd.options.add(od);
                            }
                        }
                    }
                    if (mp.results != null) {
                        pd.totalVoters = Math.max(0, mp.results.total_voters);
                        pd.solution = mp.results.solution != null ? mp.results.solution : "";
                    }
                    fm.mediaType = ColgramFakeChatStore.MEDIA_POLL;
                    fm.setPollData(pd);
                } else if (src.media instanceof TLRPC.TL_messageMediaContact) {
                    ColgramFakeChatStore.ContactData cd = new ColgramFakeChatStore.ContactData();
                    cd.firstName = src.media.first_name == null ? "" : src.media.first_name.trim();
                    cd.lastName = src.media.last_name == null ? "" : src.media.last_name.trim();
                    cd.phoneNumber = src.media.phone_number == null ? "" : src.media.phone_number.trim();
                    cd.vcard = src.media.vcard == null ? "" : src.media.vcard;
                    cd.userId = src.media.user_id;
                    fm.mediaType = ColgramFakeChatStore.MEDIA_CONTACT;
                    fm.setContactData(cd);
                } else if (src.media instanceof TLRPC.TL_messageMediaDice) {
                    TLRPC.TL_messageMediaDice dice = (TLRPC.TL_messageMediaDice) src.media;
                    ColgramFakeChatStore.DiceData dd = new ColgramFakeChatStore.DiceData();
                    dd.emoticon = !TextUtils.isEmpty(dice.emoticon) ? dice.emoticon : "🎲";
                    dd.value = Math.max(0, dice.value);
                    fm.mediaType = ColgramFakeChatStore.MEDIA_DICE;
                    fm.setDiceData(dd);
                } else if (src.media != null
                        && !(src.media instanceof TLRPC.TL_messageMediaEmpty)
                        && !(src.media instanceof TLRPC.TL_messageMediaWebPage)
                        && TextUtils.isEmpty(fm.text)
                        && TextUtils.isEmpty(fm.mediaType)) {
                    fm.text = "[Вложение]";
                }

                if (TextUtils.isEmpty(fm.text) && TextUtils.isEmpty(fm.mediaType)) {
                    continue;
                }
                String normFinalTxt = fm.text == null ? "" : fm.text.trim();
                if (!normFinalTxt.isEmpty()) {
                    String textKey = buildImportDedupeKey(fm.dateSec, fm.isOut, normFinalTxt);
                    if (seenTextKeys.contains(textKey)) {
                        continue;
                    }
                    seenTextKeys.add(textKey);
                } else {
                    String mediaSig = "";
                    if (ColgramFakeChatStore.MEDIA_POLL.equals(fm.mediaType)) {
                        mediaSig = fm.getServiceMeta().get(ColgramFakeChatStore.FakeMessage.META_POLL_JSON);
                    } else if (ColgramFakeChatStore.MEDIA_CONTACT.equals(fm.mediaType)) {
                        mediaSig = fm.getServiceMeta().get(ColgramFakeChatStore.FakeMessage.META_CONTACT_JSON);
                    } else if (ColgramFakeChatStore.MEDIA_DICE.equals(fm.mediaType)) {
                        mediaSig = fm.getServiceMeta().get(ColgramFakeChatStore.FakeMessage.META_DICE_JSON);
                    }
                    String mediaKey = fm.dateSec + "|" + (fm.isOut ? "1" : "0") + "|"
                            + (fm.mediaType == null ? "" : fm.mediaType) + "|" + fm.mediaDuration + "|" + fm.msgKind
                            + (mediaSig == null || mediaSig.isEmpty() ? "" : ("|" + mediaSig.hashCode()));
                    if (seenMediaOnlyKeys.contains(mediaKey)) {
                        continue;
                    }
                    seenMediaOnlyKeys.add(mediaKey);
                }
                if (!srcIdKey.isEmpty()) {
                    Map<String, String> meta = fm.getServiceMeta();
                    meta.put("src_mid", srcIdKey);
                    fm.setServiceMeta(meta);
                    seenSourceIds.add(srcIdKey);
                }
                int replyMid = (src.reply_to != null && src.reply_to.reply_to_msg_id > 0)
                        ? src.reply_to.reply_to_msg_id : 0;
                converted.add(fm);
                origIds.add(src.id);
                origReplyIds.add(replyMid);
            } catch (Throwable err) {
                FileLog.e(err);
            }
        }
        int[] origIdsArr = new int[origIds.size()];
        int[] origReplyArr = new int[origReplyIds.size()];
        for (int i = 0; i < origIdsArr.length; i++) {
            origIdsArr[i] = origIds.get(i);
            origReplyArr[i] = origReplyIds.get(i);
        }
        return ColgramFakeChatStore.insertImportedMessages(ctx, threadId, converted, origIdsArr, origReplyArr);
    }

    /**
     * Debug-only helper to populate a clean realistic demo fake chat for local UI inspection
     * (never invoked in release builds).
     */
    public static ColgramFakeChatActivity createDebugDemoPreview(Context ctx, int account) {
        ColgramFakeChatStore.init(ctx);
        ColgramFakeChatStore.FakeThread demo = ColgramFakeChatStore.createCustomThread(
                ctx, account, "RONFL", "ronfl_dev", "",
                false, true, 0L,
                ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM, "был(а) в 06:43",
                "Colgram preview contact", "", "", "", ColgramFakeChatStore.BADGE_NONE);
        if (demo != null) {
            int now = (int) (System.currentTimeMillis() / 1000L);
            ColgramFakeChatStore.FakeMessage m1 = new ColgramFakeChatStore.FakeMessage();
            m1.threadId = demo.id;
            m1.isOut = true;
            m1.text = "Ку";
            m1.dateSec = now - 180;
            m1.readState = ColgramFakeChatStore.READ_READ;
            ColgramFakeChatStore.FakeMessage ins1 = ColgramFakeChatStore.insertMessage(ctx, m1);

            ColgramFakeChatStore.FakeMessage m2 = new ColgramFakeChatStore.FakeMessage();
            m2.threadId = demo.id;
            m2.isOut = false;
            m2.text = "Ку, как дела? Новый интерфейс вообще 1 в 1 выглядит 🔥";
            m2.dateSec = now - 120;
            m2.readState = ColgramFakeChatStore.READ_READ;
            if (ins1 != null) m2.replyToMsgId = ins1.id;
            List<ColgramFakeChatStore.FakeReaction> reacts = new ArrayList<>();
            reacts.add(ColgramFakeChatStore.FakeReaction.unicode("\uD83D\uDD25", 1, true));
            m2.setReactions(reacts);
            ColgramFakeChatStore.insertMessage(ctx, m2);

            ColgramFakeChatStore.FakeMessage m3 = new ColgramFakeChatStore.FakeMessage();
            m3.threadId = demo.id;
            m3.isOut = true;
            m3.text = "Ага, Liquid Glass шапка, низ и перенос из обычных чатов и групп тоже работают";
            m3.dateSec = now - 60;
            m3.readState = ColgramFakeChatStore.READ_READ;
            ColgramFakeChatStore.insertMessage(ctx, m3);
            return openThread(demo.id);
        }
        return openThread(0L);
    }

    // -------------------------------------------------------------------------
    // Pixel-Identical Native Telegram 12.10.6 Profile Screen for Synthetic / Custom Contacts
    // (Zero network requests, zero cache4.db pollution, zero giveaway markers!)
    // -------------------------------------------------------------------------

    public static final class FakeProfileFragment extends BaseFragment {

        private static final int MENU_MORE = 1;
        private static final int SUB_SHARE = 10;
        private static final int SUB_SEARCH = 11;
        private static final int SUB_ADD_CONTACT = 12;
        private static final int SUB_BLOCK = 13;
        private static final int SUB_EDIT_PROFILE = 14;
        private static final int REQ_PROFILE_AVATAR = 28701;

        public interface HostCallbacks {
            void onCallRequested(boolean video);
            void onMuteToggled(boolean muted);
            void onSearchRequested();
            void onThreadUpdated(ColgramFakeChatStore.FakeThread updated);
        }

        private ColgramFakeChatStore.FakeThread thread;
        private final List<ColgramFakeChatStore.FakeMessage> chatMessages;
        private final HostCallbacks hostCallbacks;

        private BackupImageView avatarView;
        private AvatarDrawable avatarDrawable;
        private SimpleTextView nameView;
        private SimpleTextView statusView;
        private AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable emojiStatusDrawable;
        private boolean hasAttachedEmojiStatus;
        private TextView muteActionLabel;
        private ImageView muteActionIcon;
        private LinearLayout infoCard;
        private LinearLayout mediaContentContainer;
        private TextView tabMediaBtn;
        private TextView tabVoiceBtn;
        private TextView tabLinksBtn;
        private View tabMediaLine;
        private View tabVoiceLine;
        private View tabLinksLine;
        private int activeTab = 0;
        private ColgramFakeChatListActivity.AvatarPickedCallback pendingProfileAvatarCb;

        public FakeProfileFragment(
                ColgramFakeChatStore.FakeThread thread,
                List<ColgramFakeChatStore.FakeMessage> chatMessages,
                HostCallbacks hostCallbacks) {
            super();
            this.thread = thread != null ? thread.copy() : new ColgramFakeChatStore.FakeThread();
            this.chatMessages = chatMessages != null ? chatMessages : new ArrayList<>();
            this.hostCallbacks = hostCallbacks;
        }

        @Override
        public void onFragmentDestroy() {
            pendingProfileAvatarCb = null;
            if (emojiStatusDrawable != null) {
                emojiStatusDrawable.detach();
            }
            super.onFragmentDestroy();
        }

        @Override
        public View createView(Context context) {
            actionBar.setBackButtonImage(R.drawable.ic_ab_back);
            actionBar.setAllowOverlayTitle(false);
            actionBar.setCastShadows(false);
            actionBar.setAddToContainer(false);

            ActionBarMenu menu = actionBar.createMenu();
            ActionBarMenuItem moreItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other);
            moreItem.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
            moreItem.addSubItem(SUB_SHARE, R.drawable.msg_share,
                    thread.isChatDialog()
                            ? LocaleController.getString(R.string.ShareLink)
                            : LocaleController.getString(R.string.ShareContact));
            moreItem.addSubItem(SUB_SEARCH, R.drawable.msg_search, LocaleController.getString(R.string.Search));
            if (!thread.isChatDialog()) {
                moreItem.addSubItem(SUB_ADD_CONTACT, R.drawable.msg_addcontact, LocaleController.getString(R.string.AddContact));
                moreItem.addSubItem(SUB_BLOCK, R.drawable.msg_block, LocaleController.getString(R.string.BlockContact));
            }
            if (!ColgramFakeChatStore.isStealthModeEnabled(context)) {
                moreItem.addSubItem(SUB_EDIT_PROFILE, R.drawable.msg_edit,
                        thread.isChatDialog()
                                ? LocaleController.getString(R.string.ChannelEdit)
                                : LocaleController.getString(R.string.EditContact));
            }

            actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    if (id == -1) {
                        finishFragment();
                    } else if (id == SUB_SHARE) {
                        String shareTxt = resolveEffectiveUsername().isEmpty()
                                ? resolveEffectiveName()
                                : ("https://t.me/" + resolveEffectiveUsername());
                        AndroidUtilities.addToClipboard(shareTxt);
                        try {
                            BulletinFactory.createCopyLinkBulletin(FakeProfileFragment.this).show();
                        } catch (Throwable ignored) {}
                    } else if (id == SUB_SEARCH) {
                        finishFragment();
                        if (hostCallbacks != null) hostCallbacks.onSearchRequested();
                    } else if (id == SUB_ADD_CONTACT) {
                        ColgramUiKit.showNotice(FakeProfileFragment.this, R.drawable.msg_addcontact,
                                LocaleController.getString(R.string.AddContact), false);
                    } else if (id == SUB_BLOCK) {
                        ColgramUiKit.showNotice(FakeProfileFragment.this, R.drawable.msg_block,
                                LocaleController.getString(R.string.BlockContact), false);
                    } else if (id == SUB_EDIT_PROFILE) {
                        openProfileEditor();
                    }
                }
            });

            int bgGray = Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider);
            int headerBg = Theme.getColor(Theme.key_actionBarDefault, resourceProvider);
            actionBar.setBackgroundColor(headerBg);
            actionBar.setItemsColor(Theme.getColor(Theme.key_actionBarDefaultIcon, resourceProvider), false);
            actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarDefaultSelector, resourceProvider), false);

            FrameLayout rootFrame = new FrameLayout(context);
            rootFrame.setBackgroundColor(bgGray);
            fragmentView = rootFrame;

            ScrollView scroll = new ScrollView(context);
            scroll.setFillViewport(true);
            scroll.setVerticalScrollBarEnabled(false);

            LinearLayout contentCol = new LinearLayout(context);
            contentCol.setOrientation(LinearLayout.VERTICAL);

            // Top native Telegram 12.10.6 Profile Hero Header (actionBar flush at 0dp horizontal padding!)
            LinearLayout heroBox = new LinearLayout(context);
            heroBox.setOrientation(LinearLayout.VERTICAL);
            heroBox.setGravity(Gravity.CENTER_HORIZONTAL);
            heroBox.setBackgroundColor(headerBg);
            heroBox.setPadding(0, 0, 0, AndroidUtilities.dp(16));

            heroBox.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

            LinearLayout heroInner = new LinearLayout(context);
            heroInner.setOrientation(LinearLayout.VERTICAL);
            heroInner.setGravity(Gravity.CENTER_HORIZONTAL);
            heroInner.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(16), 0);

            avatarDrawable = new AvatarDrawable(resourceProvider);
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(48));
            avatarView.setOnClickListener(v -> openFullScreenAvatar());
            avatarView.setOnLongClickListener(v -> {
                openProfileEditor();
                return true;
            });
            heroInner.addView(avatarView, LayoutHelper.createLinear(96, 96, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 12));

            nameView = new SimpleTextView(context);
            nameView.setTextSize(22);
            nameView.setTypeface(AndroidUtilities.bold());
            nameView.setGravity(Gravity.CENTER);
            nameView.setRightDrawableOutside(true);
            nameView.setDrawablePadding(AndroidUtilities.dp(5));
            nameView.setOnLongClickListener(v -> {
                openProfileEditor();
                return true;
            });
            heroInner.addView(nameView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            emojiStatusDrawable = new AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable(nameView, AndroidUtilities.dp(22));
            nameView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    if (hasAttachedEmojiStatus && emojiStatusDrawable != null) {
                        emojiStatusDrawable.attach();
                    }
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    if (emojiStatusDrawable != null) {
                        emojiStatusDrawable.detach();
                    }
                }
            });

            statusView = new SimpleTextView(context);
            statusView.setTextSize(14);
            statusView.setGravity(Gravity.CENTER);
            heroInner.addView(statusView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 16));

            // 4 Native Telegram 12.10.6 Rounded Action Pills: Сообщение / Без звука / Звонок / Видео
            LinearLayout actionsRow = new LinearLayout(context);
            actionsRow.setOrientation(LinearLayout.HORIZONTAL);
            actionsRow.setGravity(Gravity.CENTER);

            actionsRow.addView(makeActionPill(context, R.drawable.msg_message,
                    LocaleController.getString(R.string.SendMessage), false, v -> finishFragment()),
                    LayoutHelper.createLinear(0, 62, 1f, 0, 0, 6, 0));

            LinearLayout mutePill = makeActionPill(context,
                    thread.muted ? R.drawable.msg_unmute : R.drawable.msg_mute,
                    thread.muted ? LocaleController.getString(R.string.Unmute) : LocaleController.getString(R.string.Mute),
                    true,
                    v -> toggleMuteFromProfile());
            actionsRow.addView(mutePill, LayoutHelper.createLinear(0, 62, 1f, 0, 0, thread.isChannel() ? 0 : 6, 0));

            if (!thread.isChannel()) {
                actionsRow.addView(makeActionPill(context, R.drawable.msg_calls,
                        LocaleController.getString(R.string.Call), false, v -> {
                            if (hostCallbacks != null) hostCallbacks.onCallRequested(false);
                        }),
                        LayoutHelper.createLinear(0, 62, 1f, 0, 0, 6, 0));

                actionsRow.addView(makeActionPill(context, R.drawable.msg_videocall,
                        LocaleController.getString(R.string.VideoCall), false, v -> {
                            if (hostCallbacks != null) hostCallbacks.onCallRequested(true);
                        }),
                        LayoutHelper.createLinear(0, 62, 1f));
            }

            heroInner.addView(actionsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            heroBox.addView(heroInner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            contentCol.setPadding(0, 0, 0, Math.max(0, AndroidUtilities.navigationBarHeight));
            contentCol.addView(heroBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            // Native white Info section (Phone, Bio, @username, Birthday, Channel)
            infoCard = new LinearLayout(context);
            infoCard.setOrientation(LinearLayout.VERTICAL);
            infoCard.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
            contentCol.addView(infoCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            contentCol.addView(new ShadowSectionCell(context, resourceProvider),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            // Shared Media section (Tabs: Медиа / Голосовые / Ссылки from the fake chat's messages!)
            buildSharedMediaSection(context, contentCol);

            scroll.addView(contentCol, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
            rootFrame.addView(scroll, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            bindProfileViews();
            return fragmentView;
        }

        private LinearLayout makeActionPill(Context ctx, int iconRes, String label, boolean isMutePill, View.OnClickListener onClick) {
            int contentColor = Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider);
            boolean lightInk = ColorUtils.calculateLuminance(contentColor) > 0.5;
            int pillFill = lightInk ? 0x24FFFFFF : 0x16000000;
            int pillStroke = lightInk ? 0x22FFFFFF : 0x14000000;

            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(LinearLayout.VERTICAL);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4), AndroidUtilities.dp(8));
            pill.setBackground(ColgramUiKit.makeRoundedBg(pillFill, 14f, pillStroke, 1f));
            pill.setForeground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 14, 14));
            pill.setOnClickListener(onClick);

            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setImageResource(iconRes);
            iv.setColorFilter(contentColor, PorterDuff.Mode.SRC_IN);
            pill.addView(iv, LayoutHelper.createLinear(24, 24, Gravity.CENTER_HORIZONTAL));

            TextView tv = new TextView(ctx);
            tv.setText(label);
            tv.setTextColor(contentColor);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setGravity(Gravity.CENTER);
            pill.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 0));

            if (isMutePill) {
                muteActionIcon = iv;
                muteActionLabel = tv;
            }
            return pill;
        }

        private void toggleMuteFromProfile() {
            thread.muted = !thread.muted;
            Context ctx = getParentActivity();
            if (ctx != null && thread.id > 0L) {
                ColgramFakeChatStore.setThreadMuted(ctx, thread.id, thread.muted);
            }
            if (muteActionIcon != null) {
                muteActionIcon.setImageResource(thread.muted ? R.drawable.msg_unmute : R.drawable.msg_mute);
            }
            if (muteActionLabel != null) {
                muteActionLabel.setText(thread.muted
                        ? LocaleController.getString(R.string.Unmute)
                        : LocaleController.getString(R.string.Mute));
            }
            if (hostCallbacks != null) {
                hostCallbacks.onMuteToggled(thread.muted);
            }
            try {
                BulletinFactory.createMuteBulletin(this, thread.muted, resourceProvider).show();
            } catch (Throwable ignored) {}
        }

        private void openFullScreenAvatar() {
            if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
                try {
                    PhotoViewer.getInstance().setParentActivity(this, resourceProvider);
                    PhotoViewer.getInstance().openPhoto(
                            (TLRPC.FileLocation) null,
                            ImageLocation.getForPath(thread.customAvatarPath),
                            new PhotoViewer.EmptyPhotoViewerProvider());
                } catch (Throwable err) {
                    FileLog.e(err);
                }
            }
        }

        private void openProfileEditor() {
            ColgramFakeChatListActivity.showContactEditorSheet(
                    this, currentAccount, thread,
                    (tid, cb) -> {
                        pendingProfileAvatarCb = cb;
                        try {
                            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            intent.addCategory(Intent.CATEGORY_OPENABLE);
                            intent.setType("image/*");
                            startActivityForResult(intent, REQ_PROFILE_AVATAR);
                        } catch (Throwable err) {
                            FileLog.e(err);
                            pendingProfileAvatarCb = null;
                        }
                    },
                    (saved, isNew) -> {
                        if (saved != null) {
                            thread = saved;
                            bindProfileViews();
                            if (hostCallbacks != null) {
                                hostCallbacks.onThreadUpdated(saved);
                            }
                        }
                    });
        }

        @Override
        public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
            super.onActivityResultFragment(requestCode, resultCode, data);
            if (requestCode == REQ_PROFILE_AVATAR && resultCode == Activity.RESULT_OK
                    && data != null && data.getData() != null) {
                final Activity act = getParentActivity();
                final ColgramFakeChatListActivity.AvatarPickedCallback cb = pendingProfileAvatarCb;
                final Uri uri = data.getData();
                final long tid = thread != null ? thread.id : 0L;
                pendingProfileAvatarCb = null;
                if (act != null && cb != null) {
                    final Context appCtx = act.getApplicationContext();
                    Utilities.globalQueue.postRunnable(() -> {
                        final String path = ColgramFakeChatListActivity.copyAvatarUriToIsolatedMedia(appCtx, tid, uri);
                        AndroidUtilities.runOnUIThread(() -> {
                            Activity cur = getParentActivity();
                            if (!isFinishing() && cur != null && !cur.isFinishing() && !TextUtils.isEmpty(path)) {
                                cb.onAvatarPicked(path);
                            }
                        });
                    });
                }
            }
        }

        private TLRPC.User getRealUser() {
            return (!thread.isChatDialog() && thread.isRealUser())
                    ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                    : null;
        }

        private TLRPC.Chat getRealChat() {
            return (thread.isChatDialog() && thread.resolveRealChatId() > 0L)
                    ? MessagesController.getInstance(currentAccount).getChat(thread.resolveRealChatId())
                    : null;
        }

        private TLRPC.UserFull getRealUserFull() {
            return (!thread.isChatDialog() && thread.isRealUser())
                    ? MessagesController.getInstance(currentAccount).getUserFull(thread.realUserId)
                    : null;
        }

        private String resolveEffectiveName() {
            if (!TextUtils.isEmpty(thread.customName)) return thread.customName;
            TLRPC.Chat c = getRealChat();
            if (c != null && !TextUtils.isEmpty(c.title)) return c.title;
            TLRPC.User u = getRealUser();
            if (u != null) {
                String n = UserObject.getUserName(u);
                if (!TextUtils.isEmpty(n)) return n;
            }
            return thread.displayName();
        }

        private String resolveEffectiveUsername() {
            if (!TextUtils.isEmpty(thread.customUsername)) return thread.customUsername;
            TLRPC.Chat c = getRealChat();
            if (c != null) {
                String un = ChatObject.getPublicUsername(c);
                if (!TextUtils.isEmpty(un)) return un;
            }
            TLRPC.User u = getRealUser();
            if (u != null) {
                String un = UserObject.getPublicUsername(u);
                if (!TextUtils.isEmpty(un)) return un;
            }
            return "";
        }

        private String resolveEffectiveBio() {
            if (!TextUtils.isEmpty(thread.customBio)) return thread.customBio;
            TLRPC.UserFull uf = getRealUserFull();
            if (uf != null && !TextUtils.isEmpty(uf.about)) return uf.about;
            return "";
        }

        private String resolveEffectivePhone() {
            if (!TextUtils.isEmpty(thread.customPhone)) return thread.customPhone;
            TLRPC.User u = getRealUser();
            if (u != null && !TextUtils.isEmpty(u.phone)) {
                return "+" + u.phone;
            }
            return "";
        }

        private void bindProfileViews() {
            Context ctx = getParentActivity();
            if (ctx == null || nameView == null || infoCard == null) return;

            TLRPC.User realUser = getRealUser();
            TLRPC.Chat realChat = getRealChat();
            String name = resolveEffectiveName();
            nameView.setText(Emoji.replaceEmoji(
                    name, nameView.getPaint() != null ? nameView.getPaint().getFontMetricsInt() : null, false));
            nameView.setTextColor(Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider));

            // Avatar
            if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), name, null);
                avatarView.setImage(ImageLocation.getForPath(thread.customAvatarPath), "96_96", avatarDrawable, thread);
            } else if (realChat != null) {
                avatarDrawable.setInfo(currentAccount, realChat);
                avatarView.setForUserOrChat(realChat, avatarDrawable);
            } else if (realUser != null) {
                avatarDrawable.setInfo(currentAccount, realUser);
                avatarView.setForUserOrChat(realUser, avatarDrawable);
            } else {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), name, null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            // Badges: SCAM / FAKE / Emoji Status / Premium Star / Verified
            boolean verified = thread.verified || (realUser != null && realUser.verified) || (realChat != null && realChat.verified);
            boolean premium = thread.premium || (realUser != null && realUser.premium);
            long emojiDocId = thread.emojiStatusDocId != 0L
                    ? thread.emojiStatusDocId
                    : (realUser != null
                            ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status)
                            : (realChat != null ? DialogObject.getEmojiStatusDocumentId(realChat.emoji_status) : 0L));

            nameView.setRightDrawable2(null);
            if (hasAttachedEmojiStatus && emojiStatusDrawable != null) {
                emojiStatusDrawable.detach();
                hasAttachedEmojiStatus = false;
            }
            if (ColgramFakeChatStore.BADGE_SCAM.equals(thread.badgeType)
                    || ColgramFakeChatStore.BADGE_FAKE.equals(thread.badgeType)) {
                ScamDrawable sd = new ScamDrawable(12, ColgramFakeChatStore.BADGE_FAKE.equals(thread.badgeType) ? 1 : 0);
                sd.checkText();
                sd.setColor(Theme.getColor(Theme.key_chats_sentError, resourceProvider));
                nameView.setRightDrawable(sd);
            } else {
                if (emojiDocId != 0L) {
                    emojiStatusDrawable.set(emojiDocId, false);
                    hasAttachedEmojiStatus = true;
                    if (nameView.isAttachedToWindow()) {
                        emojiStatusDrawable.attach();
                    }
                    nameView.setRightDrawable(emojiStatusDrawable);
                } else if (premium) {
                    Drawable star = ContextCompat.getDrawable(ctx, R.drawable.msg_premium_liststar);
                    if (star != null) {
                        star = star.mutate();
                        star.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_profile_verifiedBackground, resourceProvider), PorterDuff.Mode.MULTIPLY));
                        emojiStatusDrawable.set(star, false);
                        nameView.setRightDrawable(emojiStatusDrawable);
                    } else {
                        nameView.setRightDrawable(null);
                    }
                } else {
                    nameView.setRightDrawable(null);
                }
                if (verified) {
                    Drawable area = ContextCompat.getDrawable(ctx, R.drawable.verified_area);
                    Drawable check = ContextCompat.getDrawable(ctx, R.drawable.verified_check);
                    if (area != null && check != null) {
                        area = area.mutate();
                        check = check.mutate();
                        area.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_profile_verifiedBackground, resourceProvider), PorterDuff.Mode.MULTIPLY));
                        check.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_profile_verifiedCheck, resourceProvider), PorterDuff.Mode.MULTIPLY));
                        CombinedDrawable cd = new CombinedDrawable(area, check);
                        if (nameView.getRightDrawable() == null) {
                            nameView.setRightDrawable(cd);
                        } else {
                            nameView.setRightDrawable2(cd);
                        }
                    }
                }
            }

            // Live Status Subtitle
            int onlineColor = Theme.getColor(Theme.key_profile_status, resourceProvider);
            int subColor = Theme.getColor(Theme.key_actionBarDefaultSubtitle, resourceProvider);
            String mode = ColgramFakeChatStore.normalizeStatusMode(thread.statusMode);
            if (thread.isChannel()) {
                int subs = thread.memberCount > 0
                        ? thread.memberCount
                        : (realChat != null && realChat.participants_count > 0 ? realChat.participants_count : 1240);
                statusView.setText(LocaleController.formatPluralString("Subscribers", subs));
                statusView.setTextColor(subColor);
            } else if (thread.isGroup()) {
                int mems = thread.memberCount > 0
                        ? thread.memberCount
                        : (realChat != null && realChat.participants_count > 0 ? realChat.participants_count : 42);
                statusView.setText(LocaleController.formatPluralString("Members", mems));
                statusView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.BADGE_BOT.equals(thread.badgeType)
                    && !ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(mode)) {
                statusView.setText(LocaleController.getString(R.string.Bot));
                statusView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_ONLINE.equals(mode)
                    || ColgramFakeChatStore.STATUS_TYPING.equals(mode)
                    || ColgramFakeChatStore.STATUS_RECORDING_VOICE.equals(mode)
                    || ColgramFakeChatStore.STATUS_RECORDING_VIDEO.equals(mode)
                    || ColgramFakeChatStore.STATUS_UPLOADING_PHOTO.equals(mode)
                    || ColgramFakeChatStore.STATUS_CHOOSING_STICKER.equals(mode)) {
                statusView.setText("в сети");
                statusView.setTextColor(onlineColor);
            } else if (ColgramFakeChatStore.STATUS_RECENTLY.equals(mode)) {
                statusView.setText("был(а) недавно");
                statusView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(mode)) {
                String customSt = TextUtils.isEmpty(thread.statusCustomText) ? "был(а) недавно" : thread.statusCustomText;
                statusView.setText(Emoji.replaceEmoji(
                        customSt, statusView.getPaint() != null ? statusView.getPaint().getFontMetricsInt() : null, false));
                statusView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_OFFLINE_HIDDEN.equals(mode)) {
                statusView.setText("был(а) давно");
                statusView.setTextColor(subColor);
            } else if (realUser != null) {
                boolean[] isOnline = new boolean[]{false};
                String st = LocaleController.formatUserStatus(currentAccount, realUser, isOnline);
                statusView.setText(TextUtils.isEmpty(st) ? "был(а) недавно" : st);
                statusView.setTextColor(isOnline[0] ? onlineColor : subColor);
            } else {
                statusView.setText("в сети");
                statusView.setTextColor(onlineColor);
            }

            // Native Telegram Info Rows (TextDetailCell)
            infoCard.removeAllViews();
            String phone = resolveEffectivePhone();
            String bio = resolveEffectiveBio();
            String username = resolveEffectiveUsername();
            String birthday = thread.customBirthday == null ? "" : thread.customBirthday.trim();
            String channel = thread.customChannel == null ? "" : thread.customChannel.trim();

            List<String[]> infoEntries = new ArrayList<>();
            if (!thread.isChatDialog() && !ColgramFakeChatStore.BADGE_BOT.equals(thread.badgeType)) {
                infoEntries.add(new String[]{
                        TextUtils.isEmpty(phone) ? LocaleController.getString(R.string.PhoneHidden) : phone,
                        LocaleController.getString(R.string.PhoneMobile),
                        "phone"
                });
            }
            if (!TextUtils.isEmpty(bio)) {
                infoEntries.add(new String[]{bio, LocaleController.getString(R.string.UserBio), "bio"});
            }
            if (!TextUtils.isEmpty(username)) {
                infoEntries.add(new String[]{"@" + username, LocaleController.getString(R.string.Username), "username"});
            }
            if (!TextUtils.isEmpty(birthday)) {
                infoEntries.add(new String[]{birthday, "День рождения", "birthday"});
            }
            if (!TextUtils.isEmpty(channel)) {
                infoEntries.add(new String[]{channel, "Личный канал", "channel"});
            }

            for (int i = 0; i < infoEntries.size(); i++) {
                final String[] entry = infoEntries.get(i);
                boolean divider = i < infoEntries.size() - 1;
                boolean multiline = "bio".equals(entry[2]);
                TextDetailCell cell = new TextDetailCell(ctx, resourceProvider, multiline, false);
                cell.setBackground(Theme.getSelectorDrawable(false));
                CharSequence entryVal = Emoji.replaceEmoji(
                        entry[0],
                        cell.textView != null && cell.textView.getPaint() != null
                                ? cell.textView.getPaint().getFontMetricsInt() : null,
                        false);
                cell.setTextAndValue(entryVal, entry[1], divider);
                if ("username".equals(entry[2])) {
                    Drawable qr = ContextCompat.getDrawable(ctx, R.drawable.msg_qrcode);
                    if (qr != null) {
                        qr = qr.mutate();
                        qr.setColorFilter(new PorterDuffColorFilter(
                                Theme.getColor(Theme.key_windowBackgroundWhiteBlueIcon, resourceProvider), PorterDuff.Mode.SRC_IN));
                        cell.setImage(qr);
                    }
                }
                cell.setOnClickListener(v -> {
                    if (!TextUtils.isEmpty(entry[0])
                            && !entry[0].equals(LocaleController.getString(R.string.PhoneHidden))) {
                        AndroidUtilities.addToClipboard(entry[0]);
                        try {
                            BulletinFactory.createCopyLinkBulletin(FakeProfileFragment.this).show();
                        } catch (Throwable ignored) {}
                    }
                });
                infoCard.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        }

        private void buildSharedMediaSection(Context ctx, LinearLayout parent) {
            LinearLayout mediaSection = new LinearLayout(ctx);
            mediaSection.setOrientation(LinearLayout.VERTICAL);
            mediaSection.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));

            // Tab Strip: Медиа / Голосовые / Ссылки
            LinearLayout tabRow = new LinearLayout(ctx);
            tabRow.setOrientation(LinearLayout.HORIZONTAL);
            tabRow.setGravity(Gravity.CENTER_VERTICAL);

            FrameLayout t0 = makeTabButton(ctx, "Медиа", 0);
            FrameLayout t1 = makeTabButton(ctx, "Голосовые", 1);
            FrameLayout t2 = makeTabButton(ctx, "Ссылки", 2);
            tabRow.addView(t0, LayoutHelper.createLinear(0, 46, 1f));
            tabRow.addView(t1, LayoutHelper.createLinear(0, 46, 1f));
            tabRow.addView(t2, LayoutHelper.createLinear(0, 46, 1f));
            mediaSection.addView(tabRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));

            View tabDivider = new View(ctx);
            tabDivider.setBackgroundColor(Theme.getColor(Theme.key_divider, resourceProvider));
            mediaSection.addView(tabDivider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

            mediaContentContainer = new LinearLayout(ctx);
            mediaContentContainer.setOrientation(LinearLayout.VERTICAL);
            mediaContentContainer.setMinimumHeight(AndroidUtilities.dp(180));
            mediaSection.addView(mediaContentContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            parent.addView(mediaSection, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            selectMediaTab(0);
        }

        private FrameLayout makeTabButton(Context ctx, String title, final int index) {
            FrameLayout box = new FrameLayout(ctx);
            box.setBackground(Theme.getSelectorDrawable(false));
            box.setOnClickListener(v -> selectMediaTab(index));

            TextView tv = new TextView(ctx);
            tv.setText(title);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            tv.setTypeface(AndroidUtilities.bold());
            tv.setGravity(Gravity.CENTER);
            box.addView(tv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            View line = new View(ctx);
            line.setBackgroundColor(Theme.getColor(Theme.key_profile_tabSelectedLine, resourceProvider));
            box.addView(line, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 3, Gravity.BOTTOM, 16, 0, 16, 0));

            if (index == 0) {
                tabMediaBtn = tv;
                tabMediaLine = line;
            } else if (index == 1) {
                tabVoiceBtn = tv;
                tabVoiceLine = line;
            } else {
                tabLinksBtn = tv;
                tabLinksLine = line;
            }
            return box;
        }

        private void selectMediaTab(int idx) {
            activeTab = idx;
            int selColor = Theme.getColor(Theme.key_profile_tabSelectedText, resourceProvider);
            int idleColor = Theme.getColor(Theme.key_profile_tabText, resourceProvider);
            if (tabMediaBtn != null) {
                tabMediaBtn.setTextColor(idx == 0 ? selColor : idleColor);
                tabMediaLine.setVisibility(idx == 0 ? View.VISIBLE : View.INVISIBLE);
            }
            if (tabVoiceBtn != null) {
                tabVoiceBtn.setTextColor(idx == 1 ? selColor : idleColor);
                tabVoiceLine.setVisibility(idx == 1 ? View.VISIBLE : View.INVISIBLE);
            }
            if (tabLinksBtn != null) {
                tabLinksBtn.setTextColor(idx == 2 ? selColor : idleColor);
                tabLinksLine.setVisibility(idx == 2 ? View.VISIBLE : View.INVISIBLE);
            }
            renderActiveMediaTab();
        }

        private void renderActiveMediaTab() {
            Context ctx = getParentActivity();
            if (ctx == null || mediaContentContainer == null) return;
            mediaContentContainer.removeAllViews();

            if (activeTab == 0) {
                List<ColgramFakeChatStore.FakeMessage> mediaMsgs = new ArrayList<>();
                for (int i = chatMessages.size() - 1; i >= 0; i--) {
                    ColgramFakeChatStore.FakeMessage m = chatMessages.get(i);
                    if ((ColgramFakeChatStore.MEDIA_PHOTO.equals(m.mediaType)
                            || ColgramFakeChatStore.MEDIA_VIDEO.equals(m.mediaType))
                            && !TextUtils.isEmpty(m.mediaPath) && new File(m.mediaPath).isFile()) {
                        mediaMsgs.add(m);
                    }
                }
                if (mediaMsgs.isEmpty()) {
                    addEmptyTabPlaceholder(ctx, "Нет общих фото и видео");
                    return;
                }
                GridLayout grid = new GridLayout(ctx);
                grid.setColumnCount(3);
                grid.setPadding(AndroidUtilities.dp(2), AndroidUtilities.dp(2), AndroidUtilities.dp(2), AndroidUtilities.dp(12));
                int cellSize = Math.max(AndroidUtilities.dp(96), (AndroidUtilities.displaySize.x - AndroidUtilities.dp(12)) / 3);
                for (int i = 0; i < mediaMsgs.size(); i++) {
                    final ColgramFakeChatStore.FakeMessage m = mediaMsgs.get(i);
                    FrameLayout tile = new FrameLayout(ctx);
                    BackupImageView img = new BackupImageView(ctx);
                    String thumb = !TextUtils.isEmpty(m.thumbPath) && new File(m.thumbPath).isFile()
                            ? m.thumbPath : m.mediaPath;
                    img.setImage(ImageLocation.getForPath(thumb), "120_120", (android.graphics.drawable.Drawable) null, m);
                    tile.addView(img, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

                    if (ColgramFakeChatStore.MEDIA_VIDEO.equals(m.mediaType)) {
                        TextView dur = new TextView(ctx);
                        dur.setText(ColgramFakeChatStore.formatDurationMmSs(m.mediaDuration));
                        dur.setTextColor(0xFFFFFFFF);
                        dur.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
                        dur.setPadding(AndroidUtilities.dp(5), AndroidUtilities.dp(2), AndroidUtilities.dp(5), AndroidUtilities.dp(2));
                        dur.setBackground(ColgramUiKit.makeRoundedBg(0x88000000, 6f, 0, 0f));
                        tile.addView(dur, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                                Gravity.LEFT | Gravity.BOTTOM, 5, 0, 0, 5));
                    }
                    tile.setOnClickListener(v -> {
                        try {
                            PhotoViewer.getInstance().setParentActivity(FakeProfileFragment.this, resourceProvider);
                            if (ColgramFakeChatStore.MEDIA_VIDEO.equals(m.mediaType)) {
                                PhotoViewer.getInstance().openPhotoWithVideo(
                                        (TLRPC.FileLocation) null,
                                        ImageLocation.getForPath(thumb),
                                        ImageLocation.getForPath(m.mediaPath),
                                        new PhotoViewer.EmptyPhotoViewerProvider());
                            } else {
                                PhotoViewer.getInstance().openPhoto(
                                        (TLRPC.FileLocation) null,
                                        ImageLocation.getForPath(m.mediaPath),
                                        new PhotoViewer.EmptyPhotoViewerProvider());
                            }
                        } catch (Throwable err) {
                            FileLog.e(err);
                        }
                    });
                    GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
                    glp.width = cellSize;
                    glp.height = cellSize;
                    glp.setMargins(AndroidUtilities.dp(1.5f), AndroidUtilities.dp(1.5f), AndroidUtilities.dp(1.5f), AndroidUtilities.dp(1.5f));
                    grid.addView(tile, glp);
                }
                mediaContentContainer.addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            } else if (activeTab == 1) {
                List<ColgramFakeChatStore.FakeMessage> voices = new ArrayList<>();
                for (int i = chatMessages.size() - 1; i >= 0; i--) {
                    ColgramFakeChatStore.FakeMessage m = chatMessages.get(i);
                    if (ColgramFakeChatStore.MEDIA_VOICE.equals(m.mediaType)) {
                        voices.add(m);
                    }
                }
                if (voices.isEmpty()) {
                    addEmptyTabPlaceholder(ctx, "Нет голосовых сообщений");
                    return;
                }
                for (int i = 0; i < voices.size(); i++) {
                    ColgramFakeChatStore.FakeMessage m = voices.get(i);
                    TextDetailCell cell = new TextDetailCell(ctx, resourceProvider);
                    cell.setBackground(Theme.getSelectorDrawable(false));
                    String who = m.isOut ? "Вы" : resolveEffectiveName();
                    cell.setTextAndValue(
                            who + " · " + ColgramFakeChatStore.formatDurationMmSs(m.mediaDuration),
                            LocaleController.stringForMessageListDate(m.dateSec),
                            i < voices.size() - 1);
                    mediaContentContainer.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
            } else {
                List<String[]> links = new ArrayList<>();
                for (int i = chatMessages.size() - 1; i >= 0; i--) {
                    ColgramFakeChatStore.FakeMessage m = chatMessages.get(i);
                    List<ColgramFakeChatStore.FakeEntity> ents = m.getEntities();
                    for (int j = 0; j < ents.size(); j++) {
                        ColgramFakeChatStore.FakeEntity fe = ents.get(j);
                        if (ColgramFakeChatStore.ENT_TEXT_URL.equals(fe.type) && !TextUtils.isEmpty(fe.url)) {
                            links.add(new String[]{fe.url, m.text});
                        }
                    }
                    if (!TextUtils.isEmpty(m.text)) {
                        String[] tokens = m.text.split("\\s+");
                        for (String tok : tokens) {
                            if (tok.startsWith("http://") || tok.startsWith("https://")) {
                                links.add(new String[]{tok, m.text});
                            }
                        }
                    }
                }
                if (links.isEmpty()) {
                    addEmptyTabPlaceholder(ctx, "Нет общих ссылок");
                    return;
                }
                for (int i = 0; i < links.size(); i++) {
                    final String url = links.get(i)[0];
                    TextDetailCell cell = new TextDetailCell(ctx, resourceProvider);
                    cell.setBackground(Theme.getSelectorDrawable(false));
                    cell.setTextAndValue(url, links.get(i)[1], i < links.size() - 1);
                    cell.setOnClickListener(v -> {
                        AndroidUtilities.addToClipboard(url);
                        try {
                            BulletinFactory.createCopyLinkBulletin(FakeProfileFragment.this).show();
                        } catch (Throwable ignored) {}
                    });
                    mediaContentContainer.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                }
            }
        }

        private void addEmptyTabPlaceholder(Context ctx, String label) {
            TextView tv = new TextView(ctx);
            tv.setText(label);
            tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText3, resourceProvider));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(42), AndroidUtilities.dp(24), AndroidUtilities.dp(42));
            mediaContentContainer.addView(tv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
    }
}
