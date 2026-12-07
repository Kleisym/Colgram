package org.telegram.ui;

import android.Manifest;
import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.media.SoundPool;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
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
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramFakeChatStore;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatMessageSharedResources;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.CodeHighlighting;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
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
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChoosingStickerStatusDrawable;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.EditTextCaption;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.QuoteSpan;
import org.telegram.ui.Components.RecordStatusDrawable;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.RoundStatusDrawable;
import org.telegram.ui.Components.ScamDrawable;
import org.telegram.ui.Components.SendingFileDrawable;
import org.telegram.ui.Components.SizeNotifierFrameLayout;
import org.telegram.ui.Components.StatusDrawable;
import org.telegram.ui.Components.TextStyleSpan;
import org.telegram.ui.Components.TypingDotsDrawable;
import org.telegram.ui.Components.URLSpanReplacement;
import org.telegram.ui.Components.URLSpanUserMention;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
        implements NotificationCenter.NotificationCenterDelegate {

    private static final String ARG_THREAD_ID = "colgram_fake_thread_id";
    private static final String ARG_REAL_USER_ID = "colgram_fake_real_user_id";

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

    private static final int REQ_PICK_PHOTO = 28601;
    private static final int REQ_PICK_VIDEO = 28602;
    private static final int REQ_PICK_AUDIO = 28603;
    private static final int REQ_PICK_AVATAR = 28604;
    private static final int REQ_PERM_AUDIO = 28605;

    private static final int VIEW_TYPE_MESSAGE = 0;
    private static final int VIEW_TYPE_ACTION = 1;
    private static final int VIEW_TYPE_UNREAD = 2;

    private static final String[] QUICK_REACTIONS = new String[]{
            "\u2764\uFE0F", "\uD83D\uDC4D", "\uD83D\uDD25", "\uD83D\uDE02",
            "\uD83D\uDE2E", "\uD83D\uDE22", "\uD83D\uDC4E", "\uD83D\uDC4F"
    };

    private static final class DisplayRow {
        final int viewType;
        final ColgramFakeChatStore.FakeMessage fakeMessage; // null for auto date dividers
        final MessageObject messageObject;
        final int dateDividerSec;
        final String customActionText;
        boolean bottomNear;
        boolean topNear;
        boolean firstInChat;

        DisplayRow(int viewType, ColgramFakeChatStore.FakeMessage fakeMessage,
                   MessageObject messageObject, int dateDividerSec, String customActionText) {
            this.viewType = viewType;
            this.fakeMessage = fakeMessage;
            this.messageObject = messageObject;
            this.dateDividerSec = dateDividerSec;
            this.customActionText = customActionText;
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
        return new ColgramFakeChatActivity(args);
    }

    public ColgramFakeChatActivity(Bundle args) {
        super(args);
    }

    private final ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "colgram-fake-chat-io");
        t.setDaemon(true);
        return t;
    });

    private long threadId;
    private long realUserId;
    private ColgramFakeChatStore.FakeThread thread;
    private final List<ColgramFakeChatStore.FakeMessage> storedMessages = new ArrayList<>();
    private final List<DisplayRow> displayRows = new ArrayList<>();
    private final Map<Long, MessageObject> messageObjectByRowId = new HashMap<>();

    private volatile boolean destroyed;
    private boolean sendAsOut = true;
    private boolean directorBarVisible = false;
    private ColgramFakeChatStore.FakeMessage replyingToMessage;
    private ColgramFakeChatStore.FakeMessage editingMessage;
    private int pendingCustomTimestampSec;
    private String pendingForwardName = "";
    private long pendingForwardUserId;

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
    private FakeChatHeaderContainer headerContainer;
    private ActionBarMenuItem callMenuItem;
    private ActionBarMenuItem moreMenuItem;
    private ActionBarMenuSubItem muteSubItem;
    private View stealthOverflowGap;
    private ActionBarMenuSubItem senderSwitchSubItem;
    private ActionBarMenuSubItem autoReplySubItem;
    private ActionBarMenuSubItem statusProfileSubItem;
    private ActionBarMenuSubItem eventCallSubItem;
    private ActionBarMenuSubItem directorSubItem;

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
    private ChatAdapter chatAdapter;
    private ChatMessageSharedResources sharedResources;

    // Composer UI
    private LinearLayout composerRoot;
    private LinearLayout contextBanner;
    private View contextBannerBar;
    private TextView contextBannerTitle;
    private TextView contextBannerSub;
    private ImageView contextBannerClose;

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
    private TextView recordingTimerView;
    private HorizontalScrollView directorBarScroll;
    private TextView senderSwitchPill;
    private TextView dirAutoReplyPill;
    private TextView dirStatusPill;
    private TextView dirEventPill;
    private TextView formatToggleBtn;
    private TextView dirProfilePill;
    private TextView dirHidePill;
    private ImageView emojiToggleBtn;
    private EditTextCaption editText;
    private ImageView attachBtn;
    private ImageView sendBtn;
    private FrameLayout emojiDrawerContainer;
    private EmojiView emojiView;

    // Formatting state
    private final int[] lastSel = new int[]{0, 0};
    private final int[] pendingStyleFlags = new int[]{0};
    private final int[] pendingInsert = new int[]{0, 0};
    private boolean suppressWatchers;
    private boolean applyingPending;

    // Voice recording state
    private MediaRecorder voiceRecorder;
    private String voiceRecordingPath;
    private long voiceRecordingStartMs;
    private final Runnable recordingTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (voiceRecorder == null || destroyed) return;
            int sec = Math.max(0, (int) ((System.currentTimeMillis() - voiceRecordingStartMs) / 1000L));
            if (recordingTimerView != null) {
                recordingTimerView.setText("Запись голосового · " + ColgramFakeChatStore.formatDurationMmSs(sec));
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
        }
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx != null) {
            ColgramFakeChatStore.init(ctx);
            if (threadId > 0L) {
                thread = ColgramFakeChatStore.getThread(ctx, threadId);
            } else if (realUserId > 0L) {
                TLRPC.User realUser = MessagesController.getInstance(currentAccount).getUser(realUserId);
                String fallbackName = realUser != null ? UserObject.getUserName(realUser) : ("User " + realUserId);
                String fallbackUname = realUser != null ? UserObject.getPublicUsername(realUser) : "";
                boolean verified = realUser != null && realUser.verified;
                boolean premium = realUser != null && realUser.premium;
                long emojiDocId = realUser != null
                        ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status)
                        : 0L;
                thread = ColgramFakeChatStore.createOrGetThreadForUser(
                        ctx, currentAccount, realUserId, fallbackName, fallbackUname,
                        verified, premium, emojiDocId);
            }
            if (thread != null) {
                threadId = thread.id;
                realUserId = thread.realUserId;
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
    public void onFragmentDestroy() {
        destroyed = true;
        cancelActiveAutoReply();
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
        destroyEmojiView();
        ioExec.shutdownNow();
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (contentView != null) {
            contentView.onResume();
            contentView.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());
        }
        if (headerContainer != null) {
            headerContainer.bind();
        }
        updateOverflowMenuItems();
    }

    @Override
    public void onPause() {
        super.onPause();
        saveDraftSilently();
        if (contentView != null) {
            contentView.onPause();
        }
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (actionBar != null && actionBar.isSearchFieldVisible()) {
            if (invoked) actionBar.closeSearchField();
            return false;
        }
        if (emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
            if (invoked) closeEmojiDrawer();
            return false;
        }
        if (voiceRecorder != null) {
            if (invoked) cancelVoiceRecording(true);
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (destroyed) return;
        if (id == NotificationCenter.didSetNewWallpapper || id == NotificationCenter.didSetNewTheme) {
            if (contentView != null) {
                contentView.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());
            }
            applyChatThemeColors();
            if (headerContainer != null) headerContainer.bind();
            if (chatAdapter != null) chatAdapter.notifyDataSetChanged();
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
            }
        }

        // Stealth Mode ON by default -> zero director/giveaway chrome on screen!
        directorBarVisible = !ColgramFakeChatStore.isStealthModeEnabled(context);

        sharedResources = new ChatMessageSharedResources(context);
        initSounds(context);

        // ActionBar with native FakeChatHeaderContainer + native Call icon + native 3-dot DM menu
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(false);
        actionBar.setAddToContainer(false);

        headerContainer = new FakeChatHeaderContainer(context);
        actionBar.addView(headerContainer, 0, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT,
                Gravity.TOP | Gravity.LEFT, 56, 0, 96, 0));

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
                        if (callMenuItem != null) callMenuItem.setVisibility(View.VISIBLE);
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

        moreMenuItem = menu.addItem(MENU_MORE, R.drawable.ic_ab_other);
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
        directorSubItem = moreMenuItem.addSubItem(SUB_DIRECTOR_TOGGLE, R.drawable.msg_edit, "Доп. инструменты");
        updateOverflowMenuItems();

        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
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
                } else if (id == SUB_DIRECTOR_TOGGLE) {
                    setDirectorBarVisible(!directorBarVisible, true);
                }
            }
        });

        // Root SizeNotifierFrameLayout with real Telegram Wallpaper + motion!
        contentView = new SizeNotifierFrameLayout(context, parentLayout) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        contentView.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());
        contentView.setDelegate((kbHeight, isWidthGreater) -> {
            keyboardHeight = kbHeight;
            if (kbHeight > AndroidUtilities.dp(20)
                    && emojiDrawerContainer != null
                    && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
                closeEmojiDrawer();
            }
        });
        fragmentView = contentView;

        LinearLayout mainColumn = new LinearLayout(context);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        contentView.addView(mainColumn, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        // Add ActionBar at top of mainColumn
        mainColumn.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Native Telegram 48dp Pinned Message top banner (hidden when no pinned message)
        buildPinnedBanner(context, mainColumn);

        // Messages RecyclerListView (reverseLayout=true, stackFromEnd=true)
        listView = new RecyclerListView(context, resourceProvider);
        listView.setClipToPadding(false);
        listView.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(8));
        listView.setVerticalScrollBarEnabled(true);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, true);
        layoutManager.setStackFromEnd(true);
        listView.setLayoutManager(layoutManager);
        listView.setItemAnimator(null);
        chatAdapter = new ChatAdapter(context);
        listView.setAdapter(chatAdapter);
        attachSwipeToReply(listView);
        mainColumn.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        // In-chat Search bottom navigation bar (shown only while searching)
        buildSearchNavBar(context, mainColumn);

        // Composer bar + embedded EmojiView drawer
        buildComposer(context, mainColumn);
        applyChatThemeColors();

        if (thread != null && !TextUtils.isEmpty(thread.draftText)) {
            suppressWatchers = true;
            try {
                editText.setText(thread.draftText);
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

    private void buildPinnedBanner(Context context, LinearLayout parent) {
        pinnedBanner = new FrameLayout(context);
        pinnedBanner.setVisibility(View.GONE);
        pinnedBanner.setBackground(Theme.getSelectorDrawable(false));
        pinnedBanner.setOnClickListener(v -> {
            if (thread != null && thread.pinnedMsgId > 0L) {
                scrollToRowId(thread.pinnedMsgId);
            }
        });

        pinnedAccentLine = new View(context);
        pinnedBanner.addView(pinnedAccentLine, LayoutHelper.createFrame(3, 32, Gravity.LEFT | Gravity.CENTER_VERTICAL, 12, 0, 0, 0));

        pinnedThumbView = new BackupImageView(context);
        pinnedThumbView.setRoundRadius(AndroidUtilities.dp(4));
        pinnedThumbView.setVisibility(View.GONE);
        pinnedBanner.addView(pinnedThumbView, LayoutHelper.createFrame(34, 34, Gravity.LEFT | Gravity.CENTER_VERTICAL, 22, 0, 0, 0));

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);
        textCol.setTag("pinned_text_col");

        pinnedTitleView = new TextView(context);
        pinnedTitleView.setText("Закреплённое сообщение");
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
                Gravity.LEFT | Gravity.CENTER_VERTICAL, 24, 0, 44, 0));

        pinnedCloseBtn = new ImageView(context);
        pinnedCloseBtn.setScaleType(ImageView.ScaleType.CENTER);
        pinnedCloseBtn.setImageResource(R.drawable.ic_ab_close);
        pinnedCloseBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        pinnedCloseBtn.setOnClickListener(v -> unpinCurrentPinnedMessage());
        pinnedBanner.addView(pinnedCloseBtn, LayoutHelper.createFrame(38, 38, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 4, 0));

        pinnedShadowLine = new View(context);
        pinnedBanner.addView(pinnedShadowLine, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 1, Gravity.BOTTOM));

        parent.addView(pinnedBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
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
        pinnedTitleView.setText("Закреплённое сообщение");
        pinnedPreviewView.setText(ColgramFakeChatStore.formatMessagePreview(pinned));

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
        final Context ctx = getParentActivity();
        if (ctx != null && !ioExec.isShutdown()) {
            ioExec.execute(() -> ColgramFakeChatStore.setThreadPinnedMessage(ctx, tid, mid));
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
        final Context ctx = getParentActivity();
        if (ctx != null && !ioExec.isShutdown()) {
            ioExec.execute(() -> ColgramFakeChatStore.setThreadPinnedMessage(ctx, tid, 0L));
        }
        updatePinnedBanner();
    }

    private void buildSearchNavBar(Context context, LinearLayout parent) {
        searchNavBar = new LinearLayout(context);
        searchNavBar.setOrientation(LinearLayout.HORIZONTAL);
        searchNavBar.setGravity(Gravity.CENTER_VERTICAL);
        searchNavBar.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4));
        searchNavBar.setVisibility(View.GONE);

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

        parent.addView(searchNavBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 46));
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

    private void attachSwipeToReply(RecyclerListView rv) {
        if (rv == null) return;
        ItemTouchHelper.SimpleCallback cb = new ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT) {
            @Override
            public boolean onMove(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder,
                                  @NonNull RecyclerView.ViewHolder target) {
                return false;
            }

            @Override
            public int getSwipeDirs(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
                if (viewHolder.itemView instanceof ChatMessageCell) {
                    return ItemTouchHelper.LEFT;
                }
                return 0;
            }

            @Override
            public float getSwipeThreshold(@NonNull RecyclerView.ViewHolder viewHolder) {
                return 0.18f;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
                int pos = viewHolder.getAdapterPosition();
                if (chatAdapter != null && pos >= 0) {
                    chatAdapter.notifyItemChanged(pos);
                }
                if (viewHolder.itemView instanceof ChatMessageCell) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell((ChatMessageCell) viewHolder.itemView);
                    if (fm != null) {
                        try {
                            viewHolder.itemView.performHapticFeedback(
                                    HapticFeedbackConstants.KEYBOARD_TAP,
                                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                        } catch (Throwable ignored) {}
                        beginReplyTo(fm);
                    }
                }
            }
        };
        new ItemTouchHelper(cb).attachToRecyclerView(rv);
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
        boolean showStealthOverflow = directorBarVisible
                || !ColgramFakeChatStore.isStealthModeEnabled(ctx)
                || ColgramFakeChatStore.isDirectorMenuItemEnabled(ctx);
        int stealthVis = showStealthOverflow ? View.VISIBLE : View.GONE;
        if (stealthOverflowGap != null) {
            stealthOverflowGap.setVisibility(stealthVis);
        }
        if (senderSwitchSubItem != null) {
            String peerShort = resolvePeerDisplayName();
            if (peerShort.length() > 18) {
                peerShort = peerShort.substring(0, 17) + "\u2026";
            }
            senderSwitchSubItem.setTextAndIcon(
                    sendAsOut ? "Писать от: Вы" : ("Писать от: " + peerShort),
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
        if (directorSubItem != null) {
            directorSubItem.setVisibility(stealthVis);
            directorSubItem.setText(directorBarVisible ? "Скрыть доп. инструменты" : "Доп. инструменты");
        }
    }

    private void toggleActiveSenderStealthily() {
        sendAsOut = !sendAsOut;
        if (composerRoot != null) {
            try {
                composerRoot.performHapticFeedback(
                        HapticFeedbackConstants.KEYBOARD_TAP,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            } catch (Throwable ignored) {}
        }
        updateSenderPillStyle();
        updateOverflowMenuItems();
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
        if (ctx != null && !ioExec.isShutdown()) {
            ioExec.execute(() -> ColgramFakeChatStore.setThreadMuted(ctx, tid, mutedNow));
        }
        updateOverflowMenuItems();
        try {
            BulletinFactory.createMuteBulletin(this, mutedNow, resourceProvider).show();
        } catch (Throwable ignored) {}
    }

    private void confirmDeleteCurrentThread() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        ColgramUiKit.showConfirmSheet(act, resourceProvider, R.drawable.msg_delete,
                "Удалить чат?",
                "Удалить переписку с «" + resolvePeerDisplayName() + "»?",
                LocaleController.getString(R.string.Delete), true,
                () -> {
                    final long tid = thread.id;
                    ioExec.execute(() -> {
                        ColgramFakeChatStore.deleteThread(act, tid);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed) finishFragment();
                        });
                    });
                },
                LocaleController.getString(R.string.Cancel), null);
    }

    private void setDirectorBarVisible(boolean visible, boolean haptic) {
        directorBarVisible = visible;
        if (directorBarScroll != null) {
            directorBarScroll.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
        if (!visible && formatScroll != null) {
            formatScroll.setVisibility(View.GONE);
        }
        if (haptic && composerRoot != null) {
            try {
                composerRoot.performHapticFeedback(
                        HapticFeedbackConstants.KEYBOARD_TAP,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            } catch (Throwable ignored) {}
        }
        updateOverflowMenuItems();
        updateSenderPillStyle();
        updateFormatToolbar();
    }

    private void openRealUserProfile() {
        if (thread == null) return;
        if (thread.realUserId > 0L && !thread.shouldUseSyntheticProfile()) {
            Bundle args = new Bundle();
            args.putLong("user_id", thread.realUserId);
            presentFragment(new ProfileActivity(args));
        } else {
            openSyntheticProfile();
        }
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
                            updateSenderPillStyle();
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
                        updateSenderPillStyle();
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
    // Composer Bar + Collapsible Stealth Director Bar + Formatting + EmojiView
    // -------------------------------------------------------------------------

    private void buildComposer(Context context, LinearLayout parent) {
        composerRoot = new LinearLayout(context);
        composerRoot.setOrientation(LinearLayout.VERTICAL);

        // Top hairline divider
        View topLine = new View(context);
        topLine.setTag("composer_divider");
        composerRoot.addView(topLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));

        // Reply / Edit context banner
        contextBanner = new LinearLayout(context);
        contextBanner.setOrientation(LinearLayout.HORIZONTAL);
        contextBanner.setGravity(Gravity.CENTER_VERTICAL);
        contextBanner.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(8), AndroidUtilities.dp(6));
        contextBanner.setVisibility(View.GONE);

        contextBannerBar = new View(context);
        contextBanner.addView(contextBannerBar, LayoutHelper.createLinear(3, 32, 0, 0, 10, 0));

        LinearLayout bannerTexts = new LinearLayout(context);
        bannerTexts.setOrientation(LinearLayout.VERTICAL);
        contextBannerTitle = new TextView(context);
        contextBannerTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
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
        composerRoot.addView(contextBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Recording banner
        recordingBanner = new LinearLayout(context);
        recordingBanner.setOrientation(LinearLayout.HORIZONTAL);
        recordingBanner.setGravity(Gravity.CENTER_VERTICAL);
        recordingBanner.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(7), AndroidUtilities.dp(10), AndroidUtilities.dp(7));
        recordingBanner.setVisibility(View.GONE);

        recordingTimerView = new TextView(context);
        recordingTimerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        recordingTimerView.setTypeface(AndroidUtilities.bold());
        recordingBanner.addView(recordingTimerView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView recCancel = ColgramUiKit.makePillChip(context, "Отмена", 0x26E11D48, ColgramMenuChrome.COLOR_CRIMSON, 0x44E11D48);
        recCancel.setOnClickListener(v -> cancelVoiceRecording(true));
        recordingBanner.addView(recCancel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        TextView recSend = ColgramUiKit.makePillChip(context, "Отправить", 0x2610B981, ColgramMenuChrome.COLOR_EMERALD, 0x4410B981);
        recSend.setOnClickListener(v -> stopAndSendVoiceRecording());
        recordingBanner.addView(recSend, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        composerRoot.addView(recordingBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Collapsible rich formatting toolbar (B / I / U / S / Mono / Spoiler / Quote / Link / Clear)
        formatScroll = new HorizontalScrollView(context);
        formatScroll.setHorizontalScrollBarEnabled(false);
        formatScroll.setVisibility(View.GONE);
        formatScroll.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(6), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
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
        fmtQuoteBtn = makeFormatPill(context, pal, "Цитата", AndroidUtilities.bold(), 0);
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

        // Collapsible Director Bar — GONE by default in Stealth Mode so chat is 100% indistinguishable from native TG!
        directorBarScroll = new HorizontalScrollView(context);
        directorBarScroll.setHorizontalScrollBarEnabled(false);
        directorBarScroll.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(5), AndroidUtilities.dp(10), AndroidUtilities.dp(3));
        directorBarScroll.setVisibility(directorBarVisible ? View.VISIBLE : View.GONE);

        LinearLayout pillStrip = new LinearLayout(context);
        pillStrip.setOrientation(LinearLayout.HORIZONTAL);
        pillStrip.setGravity(Gravity.CENTER_VERTICAL);

        senderSwitchPill = new TextView(context);
        senderSwitchPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        senderSwitchPill.setTypeface(AndroidUtilities.bold());
        senderSwitchPill.setSingleLine(true);
        senderSwitchPill.setEllipsize(TextUtils.TruncateAt.END);
        senderSwitchPill.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
        senderSwitchPill.setOnClickListener(v -> {
            sendAsOut = !sendAsOut;
            updateSenderPillStyle();
            updateOverflowMenuItems();
        });
        pillStrip.addView(senderSwitchPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        dirAutoReplyPill = makeFormatPill(context, pal, "Авто-ответ", AndroidUtilities.bold(), 0);
        dirAutoReplyPill.setOnClickListener(v -> showAutoReplySchedulerSheet());
        pillStrip.addView(dirAutoReplyPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        dirStatusPill = makeFormatPill(context, pal, "Статус", AndroidUtilities.bold(), 0);
        dirStatusPill.setOnClickListener(v -> showStatusPickerSheet());
        pillStrip.addView(dirStatusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        dirEventPill = makeFormatPill(context, pal, "Событие", AndroidUtilities.bold(), 0);
        dirEventPill.setOnClickListener(v -> showAddServiceEventSheet());
        pillStrip.addView(dirEventPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        formatToggleBtn = makeFormatPill(context, pal, "Aa", AndroidUtilities.bold(), 0);
        formatToggleBtn.setOnClickListener(v -> {
            boolean show = formatScroll.getVisibility() != View.VISIBLE;
            formatScroll.setVisibility(show ? View.VISIBLE : View.GONE);
            updateFormatToolbar();
        });
        pillStrip.addView(formatToggleBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        dirProfilePill = makeFormatPill(context, pal, "Профиль", AndroidUtilities.bold(), 0);
        dirProfilePill.setOnClickListener(v -> openContactEditor());
        pillStrip.addView(dirProfilePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        dirHidePill = makeFormatPill(context, pal, "Скрыть \u2715", AndroidUtilities.bold(), 0);
        dirHidePill.setOnClickListener(v -> setDirectorBarVisible(false, true));
        pillStrip.addView(dirHidePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        directorBarScroll.addView(pillStrip, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        composerRoot.addView(directorBarScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Pixel-identical native Telegram composer row: [Emoji] [EditTextCaption "Сообщение"] [Attach] [Mic / Send]
        LinearLayout inputRow = new LinearLayout(context);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.BOTTOM);
        inputRow.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(3), AndroidUtilities.dp(6), AndroidUtilities.dp(5));

        emojiToggleBtn = new ImageView(context);
        emojiToggleBtn.setScaleType(ImageView.ScaleType.CENTER);
        emojiToggleBtn.setImageResource(R.drawable.input_smile);
        emojiToggleBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        emojiToggleBtn.setOnClickListener(v -> toggleEmojiDrawer());
        inputRow.addView(emojiToggleBtn, LayoutHelper.createLinear(42, 42, Gravity.BOTTOM));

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
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f);
        editText.setBackground(null);
        editText.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(9), AndroidUtilities.dp(6), AndroidUtilities.dp(9));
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
        attachBtn.setOnClickListener(v -> showAttachSheet());
        attachBtn.setOnLongClickListener(v -> {
            // Stealth gesture #2: long-press Attach toggles the compact Director Bar in 1 tap!
            setDirectorBarVisible(!directorBarVisible, true);
            return true;
        });
        inputRow.addView(attachBtn, LayoutHelper.createLinear(42, 42, Gravity.BOTTOM));

        sendBtn = new ImageView(context);
        sendBtn.setScaleType(ImageView.ScaleType.CENTER);
        sendBtn.setImageResource(R.drawable.input_mic);
        sendBtn.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
        sendBtn.setOnClickListener(v -> {
            if (hasComposerText() || editingMessage != null) {
                handleSendButtonClick();
            } else {
                startVoiceRecording();
            }
        });
        sendBtn.setOnLongClickListener(v -> {
            // Stealth gesture #1: long-press Send / Mic opens the full Stealth Director Popup!
            showStealthDirectorPopup(v);
            return true;
        });
        inputRow.addView(sendBtn, LayoutHelper.createLinear(42, 42, Gravity.BOTTOM));

        composerRoot.addView(inputRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        wireFormatButtons();
        updateSenderPillStyle();
        updateSendOrMicButtonIcon();

        // Embedded native EmojiView container below composer
        emojiDrawerContainer = new FrameLayout(context);
        emojiDrawerContainer.setVisibility(View.GONE);
        composerRoot.addView(emojiDrawerContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 280));

        parent.addView(composerRoot, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private boolean hasComposerText() {
        return editText != null && editText.getText() != null && !TextUtils.isEmpty(editText.getText().toString().trim());
    }

    private void updateSendOrMicButtonIcon() {
        if (sendBtn == null) return;
        boolean hasText = hasComposerText() || editingMessage != null;
        sendBtn.setImageResource(hasText ? R.drawable.send_plane_24 : R.drawable.input_mic);
        int tint = hasText
                ? Theme.getColor(Theme.key_chat_messagePanelSend, resourceProvider)
                : Theme.getColor(Theme.key_chat_messagePanelIcons, resourceProvider);
        sendBtn.setColorFilter(tint, PorterDuff.Mode.SRC_IN);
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
        boolean fmtOpen = formatScroll != null && formatScroll.getVisibility() == View.VISIBLE;
        if (formatToggleBtn != null) {
            styleFormatPill(formatToggleBtn, pal, fmtOpen);
        }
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

    private void updateSenderPillStyle() {
        if (senderSwitchPill == null) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        String peerShort = resolvePeerDisplayName();
        if (peerShort.length() > 16) {
            peerShort = peerShort.substring(0, 15) + "\u2026";
        }
        int accent = sendAsOut ? ColgramMenuChrome.COLOR_BLUE : ColgramMenuChrome.COLOR_EMERALD;
        senderSwitchPill.setText(sendAsOut ? "Я (Исх.) \u21C4" : (peerShort + " (Вх.) \u21C4"));
        senderSwitchPill.setTextColor(accent);
        senderSwitchPill.setBackground(ColgramUiKit.makeRoundedBg(
                ColgramUiKit.withAlpha(accent, pal.dark ? 0x2E : 0x1A),
                ColgramUiKit.PILL_RADIUS_DP,
                ColgramUiKit.withAlpha(accent, 0x55), 1f));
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
        AndroidUtilities.hideKeyboard(editText);
        ensureEmojiView();
        int targetH = keyboardHeight > AndroidUtilities.dp(180)
                ? Math.min(keyboardHeight, AndroidUtilities.dp(340))
                : AndroidUtilities.dp(280);
        ViewGroup.LayoutParams lp = emojiDrawerContainer.getLayoutParams();
        if (lp != null) {
            lp.height = targetH;
            emojiDrawerContainer.setLayoutParams(lp);
        }
        emojiDrawerContainer.setVisibility(View.VISIBLE);
        if (emojiView != null) {
            emojiView.setVisibility(View.VISIBLE);
            emojiView.setShowing(true);
            emojiView.onOpen(true, false);
        }
        if (emojiToggleBtn != null) {
            emojiToggleBtn.setImageResource(R.drawable.input_keyboard);
        }
    }

    private void closeEmojiDrawer() {
        if (emojiDrawerContainer == null) return;
        emojiDrawerContainer.setVisibility(View.GONE);
        if (emojiView != null) {
            emojiView.setVisibility(View.GONE);
            emojiView.setShowing(false);
        }
        if (emojiToggleBtn != null) {
            emojiToggleBtn.setImageResource(R.drawable.input_smile);
        }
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
        // CRITICAL: unlocks ALL TG Premium Custom Emojis without lock badges even on non-Premium accounts!
        ev.allowEmojisForNonPremium(true);
        ev.setAllow(true, true, true, false);
        ev.emojiCacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
        ev.setVisibility(View.GONE);
        try {
            MediaDataController.getInstance(currentAccount).checkStickers(MediaDataController.TYPE_EMOJIPACKS);
            MediaDataController.getInstance(currentAccount).checkStickers(MediaDataController.TYPE_IMAGE);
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
                sendSerializedDocumentMessage(sticker, ColgramFakeChatStore.MEDIA_STICKER);
            }

            @Override
            public void onGifSelected(View view, Object gif, String query, Object parent, boolean notify,
                                      int scheduleDate, int scheduleRepeatPeriod) {
                if (destroyed || !(gif instanceof TLRPC.Document)) return;
                sendSerializedDocumentMessage((TLRPC.Document) gif, ColgramFakeChatStore.MEDIA_GIF);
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
        opts.add(R.drawable.msg_send, "Отправить от себя", () -> {
            sendAsOut = true;
            updateSenderPillStyle();
            updateOverflowMenuItems();
            if (hasComposerText()) {
                handleSendButtonClick();
            }
        });
        opts.add(R.drawable.menu_reply, "Отправить от собеседника", () -> {
            sendAsOut = false;
            updateSenderPillStyle();
            updateOverflowMenuItems();
            if (hasComposerText()) {
                handleSendButtonClick();
            }
        });
        opts.add(R.drawable.msg_online, "Авто-ответ собеседника (3с / 5с / 10с)", this::showAutoReplySchedulerSheet);
        opts.add(R.drawable.msg_calendar2, "Отправить с кастомным временем", this::pickCustomTimestampAndSend);
        opts.add(R.drawable.msg_forward, "Пересланное сообщение (от любого имени)", this::promptForwardAndSend);
        opts.add(R.drawable.msg_calls, "Системное событие (звонок / закреп / дата)", this::showAddServiceEventSheet);
        opts.add(R.drawable.msg_openprofile, "Статус собеседника (все режимы)", this::showStatusPickerSheet);
        opts.add(R.drawable.msg_edit, "Профиль собеседника (имя / био / бейджи)", this::openContactEditor);
        opts.addGap();
        opts.add(R.drawable.msg_secret,
                directorBarVisible ? "Скрыть панель режиссёра" : "Показать панель режиссёра",
                () -> setDirectorBarVisible(!directorBarVisible, true));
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
                ioExec.execute(() -> {
                    File dir = ColgramFakeChatStore.getThreadMediaDir(act, tid);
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
                    ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(act, msg);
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
                    pendingForwardName = name;
                    pendingForwardUserId = 0L;
                    if (hasComposerText()) {
                        handleSendButtonClick();
                    } else if (contextBanner != null) {
                        contextBanner.setVisibility(View.VISIBLE);
                        contextBannerTitle.setText("Переслано от: " + name);
                        contextBannerSub.setText("Введите текст сообщения и нажмите отправку");
                    }
                }, null, null);
    }

    private void showFakeCallPreviewSheet(final boolean videoCall) {
        final Activity act = getParentActivity();
        if (act == null || thread == null) return;

        final boolean[] answered = new boolean[]{false};
        final long[] callStartMs = new long[]{0L};
        final boolean[] micMuted = new boolean[]{false};
        final boolean[] speakerOn = new boolean[]{videoCall};

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(28), AndroidUtilities.dp(24), AndroidUtilities.dp(26));
        root.setBackground(ColgramUiKit.makeRoundedBg(0xFF101826, 20f, 0x22FFFFFF, 1f));

        BackupImageView av = new BackupImageView(act);
        av.setRoundRadius(AndroidUtilities.dp(46));
        AvatarDrawable ad = new AvatarDrawable(resourceProvider);
        String name = resolvePeerDisplayName();
        TLRPC.User realUser = thread.isRealUser()
                ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                : null;
        if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
            ad.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), name, null);
            av.setImage(ImageLocation.getForPath(thread.customAvatarPath), "92_92", ad, thread);
        } else if (realUser != null) {
            ad.setInfo(currentAccount, realUser);
            av.setForUserOrChat(realUser, ad);
        } else {
            ad.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), name, null);
            av.setImageDrawable(ad);
        }
        root.addView(av, LayoutHelper.createLinear(92, 92, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        TextView nameTv = new TextView(act);
        nameTv.setText(name);
        nameTv.setTextColor(0xFFFFFFFF);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f);
        nameTv.setTypeface(AndroidUtilities.bold());
        nameTv.setGravity(Gravity.CENTER);
        root.addView(nameTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final TextView stateTv = new TextView(act);
        stateTv.setText(videoCall ? "Видеозвонок Telegram…" : "Вызов…");
        stateTv.setTextColor(0xB3FFFFFF);
        stateTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        stateTv.setGravity(Gravity.CENTER);
        root.addView(stateTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 26));

        final BottomSheet sheet = new BottomSheet(act, false, resourceProvider);
        sheet.setApplyBottomPadding(false);

        final Runnable[] tickerHolder = new Runnable[1];
        tickerHolder[0] = () -> {
            if (!answered[0] || destroyed || !sheet.isShowing()) return;
            int sec = Math.max(0, (int) ((System.currentTimeMillis() - callStartMs[0]) / 1000L));
            stateTv.setText(ColgramFakeChatStore.formatDurationMmSs(sec));
            AndroidUtilities.runOnUIThread(tickerHolder[0], 500);
        };

        LinearLayout btnRow = new LinearLayout(act);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        TextView speakerBtn = ColgramUiKit.makePillChip(act, speakerOn[0] ? "Динамик ✓" : "Динамик", 0x26FFFFFF, 0xFFFFFFFF, 0x33FFFFFF);
        speakerBtn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));
        speakerBtn.setOnClickListener(v -> {
            speakerOn[0] = !speakerOn[0];
            speakerBtn.setText(speakerOn[0] ? "Динамик ✓" : "Динамик");
        });
        btnRow.addView(speakerBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 10, 0));

        TextView muteBtn = ColgramUiKit.makePillChip(act, "Микрофон", 0x26FFFFFF, 0xFFFFFFFF, 0x33FFFFFF);
        muteBtn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));
        muteBtn.setOnClickListener(v -> {
            micMuted[0] = !micMuted[0];
            muteBtn.setText(micMuted[0] ? "Микр. выкл" : "Микрофон");
        });
        btnRow.addView(muteBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 10, 0));

        TextView answerSimBtn = ColgramUiKit.makePillChip(act, "Ответить", 0xFF22C55E, 0xFFFFFFFF, 0);
        answerSimBtn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));
        answerSimBtn.setOnClickListener(v -> {
            if (!answered[0]) {
                answered[0] = true;
                callStartMs[0] = System.currentTimeMillis();
                answerSimBtn.setVisibility(View.GONE);
                stateTv.setText("0:00");
                AndroidUtilities.runOnUIThread(tickerHolder[0], 500);
            }
        });
        btnRow.addView(answerSimBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        root.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 22));

        ImageView endCallBtn = new ImageView(act);
        endCallBtn.setScaleType(ImageView.ScaleType.CENTER);
        endCallBtn.setImageResource(R.drawable.calls_decline);
        endCallBtn.setColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN);
        endCallBtn.setBackground(Theme.createSimpleSelectorCircleDrawable(AndroidUtilities.dp(60), 0xFFE53935, 0xFFC62828));
        endCallBtn.setOnClickListener(v -> {
            AndroidUtilities.cancelRunOnUIThread(tickerHolder[0]);
            int dur = answered[0] ? Math.max(1, (int) ((System.currentTimeMillis() - callStartMs[0]) / 1000L)) : 0;
            sheet.dismiss();
            if (dur > 0) {
                insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_CALL,
                        ColgramFakeChatStore.SERVICE_CALL_OUTGOING, true, "", dur, 0L);
            }
        });
        root.addView(endCallBtn, LayoutHelper.createLinear(60, 60, Gravity.CENTER_HORIZONTAL));

        sheet.setOnDismissListener(d -> AndroidUtilities.cancelRunOnUIThread(tickerHolder[0]));
        sheet.setCustomView(root);
        try {
            showDialog(sheet);
        } catch (Throwable err) {
            FileLog.e(err);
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
        msg.replyToMsgId = replyingToMessage != null ? replyingToMessage.id : 0L;

        clearComposerInput();
        clearReplyOrEditState();
        insertMessageAsync(msg, true);
    }

    private void sendSerializedDocumentMessage(TLRPC.Document doc, String mediaType) {
        if (doc == null || thread == null) return;
        byte[] blob;
        SerializedData sd = null;
        try {
            sd = new SerializedData();
            doc.serializeToStream(sd);
            blob = sd.toByteArray();
        } catch (Throwable err) {
            FileLog.e(err);
            return;
        } finally {
            if (sd != null) {
                try { sd.cleanup(); } catch (Throwable ignored) {}
            }
        }
        if (blob == null || blob.length == 0) return;

        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = thread.id;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.mediaType = mediaType;
        msg.tlDocBlob = blob;
        msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
        msg.readState = ColgramFakeChatStore.READ_READ;
        msg.replyToMsgId = replyingToMessage != null ? replyingToMessage.id : 0L;
        clearReplyOrEditState();
        insertMessageAsync(msg);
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
        editingMessage = null;
        pendingForwardName = "";
        pendingForwardUserId = 0L;
        if (contextBanner != null) {
            contextBanner.setVisibility(View.GONE);
        }
        updateSendOrMicButtonIcon();
    }

    private void beginReplyTo(ColgramFakeChatStore.FakeMessage target) {
        if (target == null) return;
        editingMessage = null;
        replyingToMessage = target;
        if (contextBanner != null) {
            contextBanner.setVisibility(View.VISIBLE);
            contextBannerTitle.setText("Ответ · " + (target.isOut ? resolveSelfDisplayName() : resolvePeerDisplayName()));
            contextBannerSub.setText(ColgramFakeChatStore.formatMessagePreview(target));
        }
        if (editText != null) {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }
    }

    private void beginEditMessage(ColgramFakeChatStore.FakeMessage target) {
        if (target == null || editText == null) return;
        replyingToMessage = null;
        editingMessage = target;
        if (contextBanner != null) {
            contextBanner.setVisibility(View.VISIBLE);
            contextBannerTitle.setText("Редактирование сообщения");
            contextBannerSub.setText(ColgramFakeChatStore.formatMessagePreview(target));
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
    // Attach Menu: Photo, Video, Record Voice, Synthetic Voice, Audio, Custom Time
    // -------------------------------------------------------------------------

    private void showAttachSheet() {
        Activity act = getParentActivity();
        if (act == null || thread == null) return;
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        items.add(ColgramUiKit.ChoiceItem.of("Фото из галереи", "Изолированная локальная копия · просмотр в PhotoViewer", R.drawable.msg_photos));
        items.add(ColgramUiKit.ChoiceItem.of("Видео из галереи", "Локальное видео с превью · 0 загрузки в Telegram", R.drawable.msg_video));
        items.add(ColgramUiKit.ChoiceItem.of("Записать голосовое", "Запись с микрофона в локальный файл", R.drawable.msg_voicechat));
        items.add(ColgramUiKit.ChoiceItem.of("Синтетическое голосовое", "Задать длительность и реалистичную волну", R.drawable.msg_tone_on));
        items.add(ColgramUiKit.ChoiceItem.of("Выбрать аудио как голосовое", "Импорт .ogg / .m4a / .mp3 как голосового", R.drawable.msg_sendfile));
        items.add(ColgramUiKit.ChoiceItem.of("Отправить с другим временем", "Выбрать дату и время для следующего сообщения", R.drawable.msg_calendar2));

        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_input_attach2,
                "Вложение / опция отправки",
                "Отправитель: " + (sendAsOut ? "Я (Исх.)" : resolvePeerDisplayName() + " (Вх.)"),
                items, idx -> {
                    switch (idx) {
                        case 0:
                            launchDocumentPicker("image/*", REQ_PICK_PHOTO);
                            break;
                        case 1:
                            launchDocumentPicker("video/*", REQ_PICK_VIDEO);
                            break;
                        case 2:
                            startVoiceRecording();
                            break;
                        case 3:
                            promptSyntheticVoiceNote();
                            break;
                        case 4:
                            launchDocumentPicker("audio/*", REQ_PICK_AUDIO);
                            break;
                        case 5:
                            pickCustomTimestampAndSend();
                            break;
                        default:
                            break;
                    }
                });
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
            voiceRecordingPath = outFile.getAbsolutePath();
            voiceRecordingStartMs = System.currentTimeMillis();
            if (recordingBanner != null) {
                recordingBanner.setVisibility(View.VISIBLE);
            }
            AndroidUtilities.runOnUIThread(recordingTickRunnable);
        } catch (Throwable err) {
            FileLog.e(err);
            cancelVoiceRecording(true);
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось начать запись аудио", true);
        }
    }

    private void stopAndSendVoiceRecording() {
        if (voiceRecorder == null || thread == null) return;
        String path = voiceRecordingPath;
        int durSec = Math.max(1, (int) Math.round((System.currentTimeMillis() - voiceRecordingStartMs) / 1000.0));
        cancelVoiceRecording(false);
        if (TextUtils.isEmpty(path) || !new File(path).isFile()) return;

        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
        msg.threadId = thread.id;
        msg.isOut = sendAsOut;
        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
        msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
        msg.mediaPath = path;
        msg.mediaDuration = durSec;
        msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(path).length());
        msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(durSec, System.nanoTime()));
        msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
        msg.readState = ColgramFakeChatStore.READ_READ;
        msg.replyToMsgId = replyingToMessage != null ? replyingToMessage.id : 0L;
        clearReplyOrEditState();
        insertMessageAsync(msg);
    }

    private void cancelVoiceRecording(boolean deleteFile) {
        AndroidUtilities.cancelRunOnUIThread(recordingTickRunnable);
        if (recordingBanner != null) {
            recordingBanner.setVisibility(View.GONE);
        }
        MediaRecorder rec = voiceRecorder;
        String path = voiceRecordingPath;
        voiceRecorder = null;
        voiceRecordingPath = null;
        if (rec != null) {
            try { rec.stop(); } catch (Throwable ignored) {}
            try { rec.release(); } catch (Throwable ignored) {}
        }
        if (deleteFile && !TextUtils.isEmpty(path)) {
            try { new File(path).delete(); } catch (Throwable ignored) {}
        }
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
                    final long replyId = replyingToMessage != null ? replyingToMessage.id : 0L;
                    clearReplyOrEditState();
                    ioExec.execute(() -> {
                        File dir = ColgramFakeChatStore.getThreadMediaDir(act, tid);
                        String wavPath = writeSilentWav(dir, clampedSec);
                        ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
                        msg.threadId = tid;
                        msg.isOut = out;
                        msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
                        msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
                        msg.mediaPath = wavPath;
                        msg.mediaDuration = clampedSec;
                        msg.mediaSize = TextUtils.isEmpty(wavPath) ? 0 : (int) new File(wavPath).length();
                        msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(clampedSec, System.nanoTime()));
                        msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
                        msg.readState = ColgramFakeChatStore.READ_READ;
                        msg.replyToMsgId = replyId;
                        ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(act, msg);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!destroyed && inserted != null) {
                                storedMessages.add(inserted);
                                rebuildDisplayRowsAndRefresh(true);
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

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        final Activity act = getParentActivity();
        if (act == null || thread == null) return;

        if (requestCode == REQ_PICK_AVATAR) {
            final ColgramFakeChatListActivity.AvatarPickedCallback cb = pendingAvatarCallback;
            pendingAvatarCallback = null;
            if (cb == null) return;
            final long tid = thread.id;
            ioExec.execute(() -> {
                String path = ColgramFakeChatListActivity.copyAvatarUriToIsolatedMedia(act, tid, uri);
                AndroidUtilities.runOnUIThread(() -> {
                    if (!destroyed && !TextUtils.isEmpty(path)) cb.onAvatarPicked(path);
                });
            });
            return;
        }

        final String caption = (editText != null && editText.getText() != null)
                ? editText.getText().toString().trim() : "";
        final boolean out = sendAsOut;
        final long tid = thread.id;
        final long replyId = replyingToMessage != null ? replyingToMessage.id : 0L;

        if (requestCode == REQ_PICK_PHOTO) {
            clearComposerInput();
            clearReplyOrEditState();
            ioExec.execute(() -> importLocalPhoto(act, tid, uri, caption, out, replyId));
        } else if (requestCode == REQ_PICK_VIDEO) {
            clearComposerInput();
            clearReplyOrEditState();
            ioExec.execute(() -> importLocalVideo(act, tid, uri, caption, out, replyId));
        } else if (requestCode == REQ_PICK_AUDIO) {
            clearReplyOrEditState();
            ioExec.execute(() -> importLocalAudioAsVoice(act, tid, uri, out, replyId));
        }
    }

    private void importLocalPhoto(Context ctx, long tid, Uri uri, String caption, boolean out, long replyId) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return;
            String ext = "jpg";
            String mime = ctx.getContentResolver().getType(uri);
            if (mime != null && mime.contains("png")) ext = "png";
            else if (mime != null && mime.contains("webp")) ext = "webp";
            String savedPath = ColgramFakeChatStore.copyStreamToThreadMedia(ctx, tid, in, "photo", ext);
            if (TextUtils.isEmpty(savedPath)) return;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(savedPath, opts);
            int w = opts.outWidth > 0 ? opts.outWidth : 1280;
            int h = opts.outHeight > 0 ? opts.outHeight : 960;

            ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
            msg.threadId = tid;
            msg.isOut = out;
            msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
            msg.text = caption;
            msg.mediaType = ColgramFakeChatStore.MEDIA_PHOTO;
            msg.mediaPath = savedPath;
            msg.thumbPath = savedPath;
            msg.mediaW = w;
            msg.mediaH = h;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
            msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
            msg.readState = ColgramFakeChatStore.READ_READ;
            msg.replyToMsgId = replyId;

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    rebuildDisplayRowsAndRefresh(true);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void importLocalVideo(Context ctx, long tid, Uri uri, String caption, boolean out, long replyId) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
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

            ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
            msg.threadId = tid;
            msg.isOut = out;
            msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
            msg.text = caption;
            msg.mediaType = ColgramFakeChatStore.MEDIA_VIDEO;
            msg.mediaPath = savedPath;
            msg.thumbPath = thumbPath;
            msg.mediaW = w;
            msg.mediaH = h;
            msg.mediaDuration = durSec;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
            msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
            msg.readState = ColgramFakeChatStore.READ_READ;
            msg.replyToMsgId = replyId;

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    rebuildDisplayRowsAndRefresh(true);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
        }
    }

    private void importLocalAudioAsVoice(Context ctx, long tid, Uri uri, boolean out, long replyId) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return;
            String ext = "m4a";
            String mime = ctx.getContentResolver().getType(uri);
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

            ColgramFakeChatStore.FakeMessage msg = new ColgramFakeChatStore.FakeMessage();
            msg.threadId = tid;
            msg.isOut = out;
            msg.msgKind = ColgramFakeChatStore.KIND_MESSAGE;
            msg.mediaType = ColgramFakeChatStore.MEDIA_VOICE;
            msg.mediaPath = savedPath;
            msg.mediaDuration = durSec;
            msg.mediaSize = (int) Math.min(Integer.MAX_VALUE, new File(savedPath).length());
            msg.setWaveformBytes(ColgramFakeChatStore.generateSyntheticWaveform(durSec, System.nanoTime()));
            msg.dateSec = (int) (System.currentTimeMillis() / 1000L);
            msg.readState = ColgramFakeChatStore.READ_READ;
            msg.replyToMsgId = replyId;

            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed && inserted != null) {
                    storedMessages.add(inserted);
                    rebuildDisplayRowsAndRefresh(true);
                }
            });
        } catch (Throwable err) {
            FileLog.e(err);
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
            final ColgramFakeChatStore.FakeThread snap = thread.copy();
            ioExec.execute(() -> ColgramFakeChatStore.updateThread(ctx, snap));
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
        items.add(ColgramUiKit.ChoiceItem.of("Исходящий звонок", "Указать длительность разговора", R.drawable.msg_calls));
        items.add(ColgramUiKit.ChoiceItem.of("Входящий звонок", "Указать длительность разговора", R.drawable.msg_callback));
        items.add(ColgramUiKit.ChoiceItem.of("Пропущенный звонок", "Входящий пропущенный вызов", R.drawable.msg_calls_regular));
        items.add(ColgramUiKit.ChoiceItem.of("Закреплённое сообщение", "Сервисная строка «закрепил(а) сообщение»", R.drawable.msg_pin));
        items.add(ColgramUiKit.ChoiceItem.of("Свой разделитель даты", "Например: «14 февраля» или «Сегодня»", R.drawable.msg_calendar2));
        items.add(ColgramUiKit.ChoiceItem.of("Разделитель «Непрочитанные»", "Оригинальная полоса «Непрочитанные сообщения»", R.drawable.msg_seen));
        items.add(ColgramUiKit.ChoiceItem.of("Системный текст", "Произвольное системное уведомление по центру", R.drawable.msg_info));

        ColgramUiKit.showChoiceSheet(act, resourceProvider, R.drawable.msg_calls,
                "Добавить системное событие", null, items, idx -> {
                    switch (idx) {
                        case 0:
                            promptCallEvent(true, ColgramFakeChatStore.SERVICE_CALL_OUTGOING);
                            break;
                        case 1:
                            promptCallEvent(false, ColgramFakeChatStore.SERVICE_CALL_INCOMING);
                            break;
                        case 2:
                            insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_CALL,
                                    ColgramFakeChatStore.SERVICE_CALL_MISSED, false, "", 0, 0L);
                            break;
                        case 3:
                            insertServiceEvent(ColgramFakeChatStore.KIND_SERVICE_PIN,
                                    ColgramFakeChatStore.SERVICE_PIN, sendAsOut, "", 0,
                                    replyingToMessage != null ? replyingToMessage.id : 0L);
                            break;
                        case 4:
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
                        case 5:
                            insertServiceEvent(ColgramFakeChatStore.KIND_UNREAD_DIVIDER,
                                    ColgramFakeChatStore.SERVICE_UNREAD, false,
                                    LocaleController.getString(R.string.UnreadMessages), 0, 0L);
                            break;
                        case 6:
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
        if (act == null || thread == null) return;
        ColgramUiKit.showConfirmSheet(act, resourceProvider, R.drawable.msg_clear,
                LocaleController.getString(R.string.ClearHistory),
                "Очистить историю сообщений в этом диалоге?",
                "Очистить", true,
                () -> {
                    final long tid = thread.id;
                    ioExec.execute(() -> {
                        ColgramFakeChatStore.clearMessages(act, tid);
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
    // Message Tap / Long-Press ItemOptions + Quick Reactions + Premium Emoji Reaction Picker
    // -------------------------------------------------------------------------

    private void showMessageContextMenu(View anchorView, final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null || anchorView == null) return;

        final ItemOptions opts = ItemOptions.makeOptions(this, anchorView);

        // Quick reaction strip (❤️ 👍 🔥 😂 😮 😢 👎 👏 +) via ItemOptions.addView(...)
        if (ColgramFakeChatStore.KIND_MESSAGE.equals(msg.msgKind)) {
            opts.addView(buildQuickReactionStrip(act, msg, opts));
            opts.addGap();
        }

        opts.add(R.drawable.menu_reply, "Ответить", () -> beginReplyTo(msg));

        if (!TextUtils.isEmpty(msg.text)) {
            opts.add(R.drawable.msg_copy, LocaleController.getString(R.string.Copy), () -> {
                AndroidUtilities.addToClipboard(msg.text);
                try {
                    BulletinFactory.createCopyLinkBulletin(this).show();
                } catch (Throwable ignored) {}
            });
        }

        if (ColgramFakeChatStore.KIND_MESSAGE.equals(msg.msgKind)) {
            opts.add(R.drawable.msg_edit, "Редактировать", () -> beginEditMessage(msg));
            opts.add(R.drawable.msg_edit,
                    msg.editDateSec > 0 ? "Убрать «изменено»" : "Отметить «изменено»",
                    () -> {
                        ColgramFakeChatStore.FakeMessage upd = msg.copy();
                        upd.editDateSec = upd.editDateSec > 0 ? 0 : (int) (System.currentTimeMillis() / 1000L);
                        updateMessageAsync(upd);
                    });
        }

        opts.add(R.drawable.msg_calendar2, "Изменить время", () ->
                pickDateTime(msg.dateSec, newSec -> {
                    ColgramFakeChatStore.FakeMessage upd = msg.copy();
                    upd.dateSec = newSec;
                    updateMessageAsync(upd);
                }));

        if (msg.isOut && ColgramFakeChatStore.KIND_MESSAGE.equals(msg.msgKind)) {
            opts.add(R.drawable.msg_seen, "Изменить галочки", () -> showReadStatePicker(msg));
        }

        if (ColgramFakeChatStore.KIND_MESSAGE.equals(msg.msgKind)) {
            opts.add(R.drawable.msg_reactions2, "Добавить реакцию (Premium)", () -> openPremiumReactionPicker(msg));
        }

        if (!ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(msg.msgKind)) {
            opts.add(R.drawable.msg_replace,
                    msg.isOut ? "Поменять сторону (→ Собеседник)" : "Поменять сторону (→ Я)",
                    () -> {
                        ColgramFakeChatStore.FakeMessage upd = msg.copy();
                        upd.isOut = !upd.isOut;
                        updateMessageAsync(upd);
                    });
        }

        if (ColgramFakeChatStore.KIND_MESSAGE.equals(msg.msgKind)) {
            opts.add(R.drawable.msg_forward, "Переслано от...", () -> showForwardFromSheet(msg));
            boolean isPinned = thread != null && thread.pinnedMsgId == msg.id;
            opts.add(isPinned ? R.drawable.msg_unpin : R.drawable.msg_pin,
                    isPinned ? "Открепить из шапки" : "Закрепить",
                    () -> {
                        if (isPinned) {
                            unpinCurrentPinnedMessage();
                        } else {
                            pinMessageInHeader(msg, true);
                        }
                    });
            opts.add(R.drawable.msg_copy, "Дублировать сообщение", () -> duplicateMessageAsync(msg.id));
        }

        opts.addGap();
        opts.add(R.drawable.msg_delete, "Удалить", true, () -> deleteMessageAsync(msg.id));
        opts.setGravity(msg.isOut ? Gravity.END : Gravity.START);
        opts.show();
    }

    private View buildQuickReactionStrip(Context ctx, final ColgramFakeChatStore.FakeMessage msg, final ItemOptions opts) {
        HorizontalScrollView scroll = new HorizontalScrollView(ctx);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(6), AndroidUtilities.dp(8), AndroidUtilities.dp(6));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        for (String emo : QUICK_REACTIONS) {
            TextView tv = new TextView(ctx);
            tv.setText(emo);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(AndroidUtilities.dp(6), AndroidUtilities.dp(4), AndroidUtilities.dp(6), AndroidUtilities.dp(4));
            tv.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, resourceProvider), 1));
            tv.setOnClickListener(v -> {
                opts.dismiss();
                toggleReactionOnMessage(msg, emo, 0L);
            });
            row.addView(tv, LayoutHelper.createLinear(38, 38));
        }

        // "+" button opens full EmojiView(allowEmojisForNonPremium(true)) for ANY TG Premium Custom Emoji reaction!
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);
        TextView plus = new TextView(ctx);
        plus.setText("+");
        plus.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f);
        plus.setTypeface(AndroidUtilities.bold());
        plus.setTextColor(pal.accentPrimary);
        plus.setGravity(Gravity.CENTER);
        plus.setBackground(ColgramUiKit.makeRoundedBg(
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2B : 0x18),
                ColgramUiKit.PILL_RADIUS_DP, 0, 0f));
        plus.setOnClickListener(v -> {
            opts.dismiss();
            openPremiumReactionPicker(msg);
        });
        row.addView(plus, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 4, 0, 2, 0));

        scroll.addView(row, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        return scroll;
    }

    private void openPremiumReactionPicker(final ColgramFakeChatStore.FakeMessage msg) {
        Activity act = getParentActivity();
        if (act == null || msg == null) return;
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(resourceProvider);

        LinearLayout root = ColgramUiKit.makeSheetRoot(act, pal);
        root.addView(ColgramUiKit.makeSheetHeader(
                act, pal, R.drawable.msg_reactions2, pal.accentPrimary,
                "Выбрать реакцию (Premium)",
                "Все стандартные и Telegram Premium кастом-эмодзи доступны локально",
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
        ColgramFakeChatStore.FakeMessage upd = msg.copy();
        List<ColgramFakeChatStore.FakeReaction> list = upd.getReactions();
        String targetKey = docId != 0L ? ("doc:" + docId) : ("emo:" + (emoticon == null ? "" : emoticon));
        int foundIdx = -1;
        for (int i = 0; i < list.size(); i++) {
            if (targetKey.equals(list.get(i).key())) {
                foundIdx = i;
                break;
            }
        }
        if (foundIdx >= 0) {
            list.remove(foundIdx);
        } else {
            ColgramFakeChatStore.FakeReaction nr = docId != 0L
                    ? ColgramFakeChatStore.FakeReaction.customEmoji(docId, 1, true)
                    : ColgramFakeChatStore.FakeReaction.unicode(emoticon, 1, true);
            nr.chosenOrder = list.size();
            list.add(nr);
        }
        upd.setReactions(list);
        updateMessageAsync(upd);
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
        Activity act = getParentActivity();
        if (act == null || cb == null) return;
        final Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis((initialSec > 0 ? (long) initialSec : (System.currentTimeMillis() / 1000L)) * 1000L);
        DatePickerDialog dpd = new DatePickerDialog(act, (view, year, month, day) -> {
            cal.set(Calendar.YEAR, year);
            cal.set(Calendar.MONTH, month);
            cal.set(Calendar.DAY_OF_MONTH, day);
            TimePickerDialog tpd = new TimePickerDialog(act, (tpView, hour, minute) -> {
                cal.set(Calendar.HOUR_OF_DAY, hour);
                cal.set(Calendar.MINUTE, minute);
                cal.set(Calendar.SECOND, 0);
                cb.onPicked((int) (cal.getTimeInMillis() / 1000L));
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true);
            tpd.show();
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
        dpd.show();
    }

    // -------------------------------------------------------------------------
    // Async Store Mutations & MessageObject Construction (ALL 8 Traps Honored!)
    // -------------------------------------------------------------------------

    private void reloadMessagesAsync(final boolean scrollBottom) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || thread == null || ioExec.isShutdown()) return;
        final long tid = thread.id;
        ioExec.execute(() -> {
            List<ColgramFakeChatStore.FakeMessage> loaded = ColgramFakeChatStore.listMessages(ctx, tid);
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
        ioExec.execute(() -> {
            ColgramFakeChatStore.FakeMessage inserted = ColgramFakeChatStore.insertMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || inserted == null) return;
                storedMessages.add(inserted);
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
        ioExec.execute(() -> {
            ColgramFakeChatStore.FakeMessage dup = ColgramFakeChatStore.duplicateMessage(ctx, msgId);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || dup == null) return;
                storedMessages.add(dup);
                rebuildDisplayRowsAndRefresh(true);
            });
        });
    }

    private void updateMessageAsync(final ColgramFakeChatStore.FakeMessage msg) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        ioExec.execute(() -> {
            boolean ok = ColgramFakeChatStore.updateMessage(ctx, msg);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || !ok) return;
                for (int i = 0; i < storedMessages.size(); i++) {
                    if (storedMessages.get(i).id == msg.id) {
                        storedMessages.set(i, msg);
                        break;
                    }
                }
                rebuildDisplayRowsAndRefresh(false);
            });
        });
    }

    private void deleteMessageAsync(final long msgId) {
        final Context ctx = getParentActivity();
        if (destroyed || ctx == null || ioExec.isShutdown()) return;
        ioExec.execute(() -> {
            boolean ok = ColgramFakeChatStore.deleteMessage(ctx, msgId);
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
        displayRows.clear();
        messageObjectByRowId.clear();

        if (thread == null) {
            if (chatAdapter != null) chatAdapter.notifyDataSetChanged();
            return;
        }

        final long selfUserId = UserConfig.getInstance(currentAccount).getClientUserId();
        final long syntheticPeerId = thread.resolveSyntheticPeerId(selfUserId); // Trap #2!
        final String selfName = resolveSelfDisplayName();
        final String peerName = resolvePeerDisplayName();

        HashMap<Long, TLRPC.User> usersMap = buildUsersMap(selfUserId, syntheticPeerId, peerName);

        String lastDayKey = null;
        Calendar cal = Calendar.getInstance();

        for (int i = 0; i < storedMessages.size(); i++) {
            ColgramFakeChatStore.FakeMessage fm = storedMessages.get(i);
            String kind = ColgramFakeChatStore.normalizeMsgKind(fm.msgKind);

            // Auto date divider whenever calendar day changes
            if (!ColgramFakeChatStore.KIND_DATE_OVERRIDE.equals(kind)
                    && !ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(kind)
                    && fm.dateSec > 0) {
                cal.setTimeInMillis((long) fm.dateSec * 1000L);
                String dayKey = cal.get(Calendar.YEAR) + "-" + cal.get(Calendar.DAY_OF_YEAR);
                if (!dayKey.equals(lastDayKey)) {
                    lastDayKey = dayKey;
                    displayRows.add(new DisplayRow(VIEW_TYPE_ACTION, null, null, fm.dateSec, null));
                }
            }

            if (ColgramFakeChatStore.KIND_DATE_OVERRIDE.equals(kind)) {
                displayRows.add(new DisplayRow(VIEW_TYPE_ACTION, fm, null, 0,
                        TextUtils.isEmpty(fm.text) ? LocaleController.formatDateChat(fm.dateSec) : fm.text));
                continue;
            }

            if (ColgramFakeChatStore.KIND_UNREAD_DIVIDER.equals(kind)) {
                String unreadLabel = TextUtils.isEmpty(fm.text)
                        ? LocaleController.getString(R.string.UnreadMessages) : fm.text;
                displayRows.add(new DisplayRow(VIEW_TYPE_UNREAD, fm, null, 0, unreadLabel));
                continue;
            }

            MessageObject replyMo = fm.replyToMsgId > 0L ? messageObjectByRowId.get(fm.replyToMsgId) : null;
            ColgramFakeChatStore.FakeMessage replyFm = fm.replyToMsgId > 0L ? findStoredMessageById(fm.replyToMsgId) : null;

            MessageObject mo = buildMessageObject(fm, syntheticPeerId, selfUserId, selfName, peerName,
                    usersMap, replyMo, replyFm);
            if (mo != null) {
                messageObjectByRowId.put(fm.id, mo);
                int viewType = (mo.contentType == 1) ? VIEW_TYPE_ACTION : VIEW_TYPE_MESSAGE;
                displayRows.add(new DisplayRow(viewType, fm, mo, 0, null));
            }
        }

        // Compute Telegram-identical bubble grouping (topNear, bottomNear, firstInChat)
        for (int i = 0; i < displayRows.size(); i++) {
            DisplayRow cur = displayRows.get(i);
            cur.firstInChat = (i == 0);
            if (cur.viewType != VIEW_TYPE_MESSAGE || cur.fakeMessage == null) continue;
            if (i > 0) {
                DisplayRow prev = displayRows.get(i - 1);
                cur.topNear = isSameBubbleGroup(prev, cur);
            }
            if (i + 1 < displayRows.size()) {
                DisplayRow next = displayRows.get(i + 1);
                cur.bottomNear = isSameBubbleGroup(cur, next);
            }
        }

        if (chatAdapter != null) {
            chatAdapter.notifyDataSetChanged();
        }
        updatePinnedBanner();
        if (scrollToBottom && listView != null && !displayRows.isEmpty()) {
            listView.scrollToPosition(0);
        }
    }

    private static boolean isSameBubbleGroup(DisplayRow a, DisplayRow b) {
        if (a == null || b == null) return false;
        if (a.viewType != VIEW_TYPE_MESSAGE || b.viewType != VIEW_TYPE_MESSAGE) return false;
        if (a.fakeMessage == null || b.fakeMessage == null) return false;
        if (!ColgramFakeChatStore.KIND_MESSAGE.equals(a.fakeMessage.msgKind)
                || !ColgramFakeChatStore.KIND_MESSAGE.equals(b.fakeMessage.msgKind)) {
            return false;
        }
        if (a.fakeMessage.isOut != b.fakeMessage.isOut) return false;
        return Math.abs(b.fakeMessage.dateSec - a.fakeMessage.dateSec) <= 300;
    }

    private ColgramFakeChatStore.FakeMessage findStoredMessageById(long id) {
        for (int i = 0; i < storedMessages.size(); i++) {
            if (storedMessages.get(i).id == id) return storedMessages.get(i);
        }
        return null;
    }

    private HashMap<Long, TLRPC.User> buildUsersMap(long selfUserId, long syntheticPeerId, String peerName) {
        HashMap<Long, TLRPC.User> map = new HashMap<>();
        TLRPC.User selfUser = UserConfig.getInstance(currentAccount).getCurrentUser();
        if (selfUser != null) {
            map.put(selfUser.id, selfUser);
        }
        TLRPC.User realUser = (thread != null && thread.realUserId > 0L)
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
        return map;
    }

    /**
     * Constructs a genuine Telegram `MessageObject` honoring ALL 8 verified 12.10.6 traps from `#971`.
     */
    private MessageObject buildMessageObject(
            ColgramFakeChatStore.FakeMessage fm,
            long syntheticPeerId,
            long selfUserId,
            String selfName,
            String peerName,
            HashMap<Long, TLRPC.User> usersMap,
            MessageObject replyMo,
            ColgramFakeChatStore.FakeMessage replyFm) {

        final String kind = ColgramFakeChatStore.normalizeMsgKind(fm.msgKind);
        // Trap #1: strictly negative synthetic message ID (`msg.id = -rowId`)
        final int syntheticMsgId = ColgramFakeChatStore.toSyntheticMessageId(fm.id);

        TLRPC.TL_peerUser dialogPeer = new TLRPC.TL_peerUser();
        dialogPeer.user_id = syntheticPeerId; // Trap #2: never collides with selfUserId!

        TLRPC.TL_peerUser fromPeer = new TLRPC.TL_peerUser();
        fromPeer.user_id = fm.isOut ? selfUserId : syntheticPeerId;

        if (ColgramFakeChatStore.KIND_SERVICE_CALL.equals(kind)
                || ColgramFakeChatStore.KIND_SERVICE_PIN.equals(kind)
                || ColgramFakeChatStore.KIND_SERVICE_CUSTOM.equals(kind)) {
            TLRPC.TL_messageService svc = new TLRPC.TL_messageService();
            svc.id = syntheticMsgId;
            svc.dialog_id = syntheticPeerId;
            svc.peer_id = dialogPeer;
            svc.from_id = fromPeer;
            svc.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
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

            return new MessageObject(currentAccount, svc, replyMo, usersMap, null, null, null, true, false, 0L);
        }

        // Standard message (`TL_message`)
        TLRPC.TL_message msg = new TLRPC.TL_message();
        msg.id = syntheticMsgId; // Trap #1
        msg.dialog_id = syntheticPeerId; // Trap #2
        msg.peer_id = dialogPeer;
        msg.from_id = fromPeer;
        msg.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        msg.out = fm.isOut;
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

        // Trap #4: Replies
        if (replyMo != null) {
            msg.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            TLRPC.TL_messageReplyHeader rh = new TLRPC.TL_messageReplyHeader();
            rh.flags |= 16;
            rh.reply_to_msg_id = replyMo.getId();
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

        // Reactions (Unicode + Premium Custom Emoji)
        List<ColgramFakeChatStore.FakeReaction> reactions = fm.getReactions();
        if (!reactions.isEmpty()) {
            TLRPC.TL_messageReactions mr = new TLRPC.TL_messageReactions();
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
        }

        // Media attachments (Traps #6, #7, #8)
        boolean hasLocalPhotoOrVideo = false;
        boolean isLocalVideo = false;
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
            attrVid.w = fm.mediaW > 0 ? fm.mediaW : 720;
            attrVid.h = fm.mediaH > 0 ? fm.mediaH : 1280;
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
        } else if ((ColgramFakeChatStore.MEDIA_STICKER.equals(fm.mediaType)
                || ColgramFakeChatStore.MEDIA_GIF.equals(fm.mediaType))
                && fm.tlDocBlob != null && fm.tlDocBlob.length > 0) {
            // Trap #8: SerializedData round-trip for Stickers & GIFs
            SerializedData sd = null;
            try {
                sd = new SerializedData(fm.tlDocBlob);
                TLRPC.Document doc = TLRPC.Document.TLdeserialize(sd, sd.readInt32(false), false);
                if (doc != null) {
                    TLRPC.TL_messageMediaDocument mediaDoc = new TLRPC.TL_messageMediaDocument();
                    mediaDoc.flags |= 1;
                    mediaDoc.document = doc;
                    msg.media = mediaDoc;
                    msg.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
                }
            } catch (Throwable err) {
                FileLog.e(err);
            } finally {
                if (sd != null) {
                    try { sd.cleanup(); } catch (Throwable ignored) {}
                }
            }
        } else {
            msg.media = new TLRPC.TL_messageMediaEmpty();
        }

        // Construct MessageObject with checkMediaExists = false!
        MessageObject mo = new MessageObject(
                currentAccount, msg, replyMo, usersMap, null, null, null, true, false, 0L);

        // Trap #4: Explicit customReplyName so custom contacts never display "Loading"!
        if (replyFm != null) {
            mo.customReplyName = replyFm.isOut ? selfName : peerName;
        }

        // Trap #6 & #7: Mark local media as existing and attach sendPreviewEntry for Photos/Videos
        if (hasLocalPhotoOrVideo) {
            mo.mediaExists = true;
            mo.attachPathExists = true;
            int w = fm.mediaW > 0 ? fm.mediaW : (isLocalVideo ? 720 : 1280);
            int h = fm.mediaH > 0 ? fm.mediaH : (isLocalVideo ? 1280 : 960);
            MediaController.PhotoEntry pe = new MediaController.PhotoEntry(
                    0, (int) Math.max(1L, fm.id), (long) fm.dateSec * 1000L,
                    fm.mediaPath, isLocalVideo ? fm.mediaDuration : 0, isLocalVideo,
                    w, h, fm.mediaSize);
            pe.thumbPath = !TextUtils.isEmpty(fm.thumbPath) ? fm.thumbPath : fm.mediaPath;
            mo.sendPreviewEntry = pe;
        } else if (ColgramFakeChatStore.MEDIA_VOICE.equals(fm.mediaType)) {
            mo.mediaExists = true;
            mo.attachPathExists = !TextUtils.isEmpty(fm.mediaPath) && new File(fm.mediaPath).isFile();
        }

        return mo;
    }

    // -------------------------------------------------------------------------
    // Native Header Container (FakeChatHeaderContainer — NOT ChatAvatarContainer!)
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
            setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_actionBarDefaultSelector, resourceProvider), 2));
            setOnClickListener(v -> openRealUserProfile());

            avatarDrawable = new AvatarDrawable(resourceProvider);
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(21));
            addView(avatarView, LayoutHelper.createFrame(42, 42, Gravity.LEFT | Gravity.CENTER_VERTICAL, 0, 0, 0, 0));

            titleView = new SimpleTextView(context);
            titleView.setTextSize(18);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            titleView.setRightDrawableOutside(true);
            titleView.setDrawablePadding(AndroidUtilities.dp(4));
            addView(titleView, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.LEFT | Gravity.TOP, 54, 7, 8, 0));

            subtitleView = new SimpleTextView(context);
            subtitleView.setTextSize(14);
            subtitleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            subtitleView.setDrawablePadding(AndroidUtilities.dp(4));
            addView(subtitleView, LayoutHelper.createFrame(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.LEFT | Gravity.TOP, 54, 30, 8, 0));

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

        private void stopAllStatusDrawables() {
            typingDrawable.stop();
            recordDrawable.stop();
            videoRecordDrawable.stop();
            uploadingDrawable.stop();
            stickerDrawable.stop();
        }

        void bind() {
            if (thread == null) return;
            TLRPC.User realUser = thread.isRealUser()
                    ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                    : null;

            String title = resolvePeerDisplayName();
            titleView.setText(title);
            titleView.setTextColor(Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider));

            // Avatar (custom override -> real TG user -> synthetic AvatarDrawable)
            if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), title, null);
                avatarView.setImage(ImageLocation.getForPath(thread.customAvatarPath), "42_42", avatarDrawable, thread);
            } else if (realUser != null) {
                avatarDrawable.setInfo(currentAccount, realUser);
                avatarView.setForUserOrChat(realUser, avatarDrawable);
            } else {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), title, null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            // SCAM / FAKE / Verified + Custom Emoji Status / Premium Star
            boolean verified = thread.verified || (realUser != null && realUser.verified);
            boolean premium = thread.premium || (realUser != null && realUser.premium);
            long emojiDocId = thread.emojiStatusDocId != 0L
                    ? thread.emojiStatusDocId
                    : (realUser != null ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status) : 0L);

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

            // Live subtitle + all 5 animated native StatusDrawables (plus live auto-reply simulation override!)
            stopAllStatusDrawables();
            subtitleView.setLeftDrawable(null);

            int onlineColor = Theme.getColor(Theme.key_chat_status, resourceProvider);
            int subColor = Theme.getColor(Theme.key_actionBarDefaultSubtitle, resourceProvider);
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
            } else if (ColgramFakeChatStore.BADGE_BOT.equals(thread.badgeType)
                    && !ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(effectiveMode)) {
                subtitleView.setText(LocaleController.getString(R.string.Bot));
                subtitleView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_ONLINE.equals(effectiveMode)) {
                subtitleView.setText("в сети");
                subtitleView.setTextColor(onlineColor);
            } else if (ColgramFakeChatStore.STATUS_RECENTLY.equals(effectiveMode)) {
                subtitleView.setText("был(а) недавно");
                subtitleView.setTextColor(subColor);
            } else if (ColgramFakeChatStore.STATUS_LAST_SEEN_CUSTOM.equals(effectiveMode)) {
                String custom = TextUtils.isEmpty(thread.statusCustomText) ? "был(а) недавно" : thread.statusCustomText;
                subtitleView.setText(custom);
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
                        showMessageContextMenu(v, (ColgramFakeChatStore.FakeMessage) tag);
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
                        showMessageContextMenu(v, (ColgramFakeChatStore.FakeMessage) tag);
                        return true;
                    }
                    return false;
                });
                return new RecyclerListView.Holder(actionCell);
            }

            // MUST pass canDrawBackgroundInParent = false so RecyclerListView draws full native bubbles!
            ChatMessageCell cell = new ChatMessageCell(mContext, currentAccount, false, sharedResources, resourceProvider);
            cell.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            cell.setDelegate(new ChatMessageCell.ChatMessageCellDelegate() {
                @Override
                public boolean canPerformActions() {
                    return true;
                }

                @Override
                public void didLongPress(ChatMessageCell c, float x, float y) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm != null) showMessageContextMenu(c, fm);
                }

                @Override
                public void didPressOther(ChatMessageCell c, float otherX, float otherY) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm != null) showMessageContextMenu(c, fm);
                }

                @Override
                public void didPressTime(ChatMessageCell c) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm != null) {
                        pickDateTime(fm.dateSec, newSec -> {
                            ColgramFakeChatStore.FakeMessage upd = fm.copy();
                            upd.dateSec = newSec;
                            updateMessageAsync(upd);
                        });
                    }
                }

                @Override
                public void didPressReplyMessage(ChatMessageCell c, int id, float x, float y, boolean longpress) {
                    long targetRowId = ColgramFakeChatStore.fromSyntheticMessageId(id);
                    if (targetRowId > 0L) {
                        scrollToRowId(targetRowId);
                    }
                }

                @Override
                public void didPressReaction(ChatMessageCell c, TLRPC.ReactionCount reaction, boolean longpress, float x, float y) {
                    ColgramFakeChatStore.FakeMessage fm = findFakeMessageForCell(c);
                    if (fm == null || reaction == null || reaction.reaction == null) return;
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
                        showMessageContextMenu(c, fm);
                    }
                }

                @Override
                public boolean needPlayMessage(ChatMessageCell c, MessageObject messageObject, boolean muted) {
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
                cell.setTag(row.fakeMessage);
                cell.setMessageObject(row.messageObject, null, row.bottomNear, row.topNear, row.firstInChat);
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
        if (listView == null) return;
        for (int i = 0; i < displayRows.size(); i++) {
            DisplayRow r = displayRows.get(i);
            if (r.fakeMessage != null && r.fakeMessage.id == rowId) {
                int adapterPos = displayRows.size() - 1 - i;
                listView.smoothScrollToPosition(adapterPos);
                return;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Theme & Display Name Helpers
    // -------------------------------------------------------------------------

    private void applyChatThemeColors() {
        actionBar.setBackgroundColor(Theme.getColor(Theme.key_actionBarDefault, resourceProvider));
        actionBar.setTitleColor(Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider));
        actionBar.setItemsColor(Theme.getColor(Theme.key_actionBarDefaultIcon, resourceProvider), false);
        actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarDefaultSelector, resourceProvider), false);

        int panelBg = Theme.getColor(Theme.key_chat_messagePanelBackground, resourceProvider);
        int panelText = Theme.getColor(Theme.key_chat_messagePanelText, resourceProvider);
        int panelHint = Theme.getColor(Theme.key_chat_messagePanelHint, resourceProvider);
        int panelIcons = Theme.getColor(Theme.key_chat_messagePanelIcons, resourceProvider);
        int sendColor = Theme.getColor(Theme.key_chat_messagePanelSend, resourceProvider);

        if (composerRoot != null) {
            composerRoot.setBackgroundColor(panelBg);
            View divider = composerRoot.findViewWithTag("composer_divider");
            if (divider != null) {
                divider.setBackgroundColor(Theme.getColor(Theme.key_chat_messagePanelShadow, resourceProvider));
            }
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
            recordingTimerView.setTextColor(ColgramMenuChrome.COLOR_CRIMSON);
        }
        if (editText != null) {
            editText.setTextColor(panelText);
            editText.setHintTextColor(panelHint);
            editText.setCursorColor(sendColor);
            editText.setHandlesColor(sendColor);
            editText.quoteColor = sendColor;
        }
        if (emojiToggleBtn != null) {
            emojiToggleBtn.setColorFilter(panelIcons, PorterDuff.Mode.SRC_IN);
        }
        if (pinnedBanner != null) {
            pinnedBanner.setBackgroundColor(Theme.getColor(Theme.key_chat_topPanelBackground, resourceProvider));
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
            pinnedCloseBtn.setColorFilter(Theme.getColor(Theme.key_chat_topPanelClose, resourceProvider), PorterDuff.Mode.SRC_IN);
        }
        if (pinnedShadowLine != null) {
            pinnedShadowLine.setBackgroundColor(Theme.getColor(Theme.key_chat_messagePanelShadow, resourceProvider));
        }
        if (searchNavBar != null) {
            searchNavBar.setBackgroundColor(panelBg);
        }
        if (searchCounterView != null) {
            searchCounterView.setTextColor(panelText);
        }
        if (searchPrevBtn != null) {
            searchPrevBtn.setColorFilter(panelIcons, PorterDuff.Mode.SRC_IN);
        }
        if (searchNextBtn != null) {
            searchNextBtn.setColorFilter(panelIcons, PorterDuff.Mode.SRC_IN);
        }
        if (attachBtn != null) {
            attachBtn.setColorFilter(panelIcons, PorterDuff.Mode.SRC_IN);
        }
        updateSendOrMicButtonIcon();
        updateSenderPillStyle();
        updateFormatToolbar();
    }

    private String resolvePeerDisplayName() {
        if (thread == null) return "Собеседник";
        if (!TextUtils.isEmpty(thread.customName)) return thread.customName;
        if (thread.isRealUser()) {
            TLRPC.User u = MessagesController.getInstance(currentAccount).getUser(thread.realUserId);
            if (u != null) {
                String n = UserObject.getUserName(u);
                if (!TextUtils.isEmpty(n)) return n;
            }
        }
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
            if (contentView != null) {
                contentView.setBackgroundImage(Theme.getCachedWallpaper(), Theme.isWallpaperMotion());
            }
            applyChatThemeColors();
            if (headerContainer != null) headerContainer.bind();
            if (chatAdapter != null) chatAdapter.notifyDataSetChanged();
        }, Theme.key_chat_messagePanelBackground));
        return list;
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
            moreItem.addSubItem(SUB_SHARE, R.drawable.msg_share, LocaleController.getString(R.string.ShareContact));
            moreItem.addSubItem(SUB_SEARCH, R.drawable.msg_search, LocaleController.getString(R.string.Search));
            moreItem.addSubItem(SUB_ADD_CONTACT, R.drawable.msg_addcontact, LocaleController.getString(R.string.AddContact));
            moreItem.addSubItem(SUB_BLOCK, R.drawable.msg_block, LocaleController.getString(R.string.BlockContact));
            if (!ColgramFakeChatStore.isStealthModeEnabled(context)) {
                moreItem.addSubItem(SUB_EDIT_PROFILE, R.drawable.msg_edit, LocaleController.getString(R.string.EditContact));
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

            // Top native Telegram 12.10.6 Profile Hero Header
            LinearLayout heroBox = new LinearLayout(context);
            heroBox.setOrientation(LinearLayout.VERTICAL);
            heroBox.setGravity(Gravity.CENTER_HORIZONTAL);
            heroBox.setBackgroundColor(headerBg);
            heroBox.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(4), AndroidUtilities.dp(16), AndroidUtilities.dp(16));

            heroBox.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

            avatarDrawable = new AvatarDrawable(resourceProvider);
            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(AndroidUtilities.dp(48));
            avatarView.setOnClickListener(v -> openFullScreenAvatar());
            avatarView.setOnLongClickListener(v -> {
                openProfileEditor();
                return true;
            });
            heroBox.addView(avatarView, LayoutHelper.createLinear(96, 96, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 12));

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
            heroBox.addView(nameView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

            emojiStatusDrawable = new AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable(nameView, AndroidUtilities.dp(22));

            statusView = new SimpleTextView(context);
            statusView.setTextSize(14);
            statusView.setGravity(Gravity.CENTER);
            heroBox.addView(statusView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 4, 0, 16));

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
            actionsRow.addView(mutePill, LayoutHelper.createLinear(0, 62, 1f, 0, 0, 6, 0));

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

            heroBox.addView(actionsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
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
            boolean dark = Theme.isCurrentThemeDark();
            int pillFill = dark ? 0x26FFFFFF : 0x22000000;
            int contentColor = Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider);

            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(LinearLayout.VERTICAL);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4), AndroidUtilities.dp(8));
            pill.setBackground(ColgramUiKit.makeRoundedBg(pillFill, 14f, 0x1FFFFFFF, 1f));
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
                Activity act = getParentActivity();
                ColgramFakeChatListActivity.AvatarPickedCallback cb = pendingProfileAvatarCb;
                pendingProfileAvatarCb = null;
                if (act != null && cb != null) {
                    String path = ColgramFakeChatListActivity.copyAvatarUriToIsolatedMedia(act, thread.id, data.getData());
                    if (!TextUtils.isEmpty(path)) {
                        cb.onAvatarPicked(path);
                    }
                }
            }
        }

        private TLRPC.User getRealUser() {
            return thread.isRealUser()
                    ? MessagesController.getInstance(currentAccount).getUser(thread.realUserId)
                    : null;
        }

        private TLRPC.UserFull getRealUserFull() {
            return thread.isRealUser()
                    ? MessagesController.getInstance(currentAccount).getUserFull(thread.realUserId)
                    : null;
        }

        private String resolveEffectiveName() {
            if (!TextUtils.isEmpty(thread.customName)) return thread.customName;
            TLRPC.User u = getRealUser();
            if (u != null) {
                String n = UserObject.getUserName(u);
                if (!TextUtils.isEmpty(n)) return n;
            }
            return thread.displayName();
        }

        private String resolveEffectiveUsername() {
            if (!TextUtils.isEmpty(thread.customUsername)) return thread.customUsername;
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
            String name = resolveEffectiveName();
            nameView.setText(name);
            nameView.setTextColor(Theme.getColor(Theme.key_actionBarDefaultTitle, resourceProvider));

            // Avatar
            if (!TextUtils.isEmpty(thread.customAvatarPath) && new File(thread.customAvatarPath).isFile()) {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), name, null);
                avatarView.setImage(ImageLocation.getForPath(thread.customAvatarPath), "96_96", avatarDrawable, thread);
            } else if (realUser != null) {
                avatarDrawable.setInfo(currentAccount, realUser);
                avatarView.setForUserOrChat(realUser, avatarDrawable);
            } else {
                avatarDrawable.setInfo(ColgramFakeChatStore.SYNTHETIC_PEER_BASE + Math.max(1L, thread.id), name, null);
                avatarView.setImageDrawable(avatarDrawable);
            }

            // Badges: SCAM / FAKE / Emoji Status / Premium Star / Verified
            boolean verified = thread.verified || (realUser != null && realUser.verified);
            boolean premium = thread.premium || (realUser != null && realUser.premium);
            long emojiDocId = thread.emojiStatusDocId != 0L
                    ? thread.emojiStatusDocId
                    : (realUser != null ? DialogObject.getEmojiStatusDocumentId(realUser.emoji_status) : 0L);

            nameView.setRightDrawable2(null);
            if (ColgramFakeChatStore.BADGE_SCAM.equals(thread.badgeType)
                    || ColgramFakeChatStore.BADGE_FAKE.equals(thread.badgeType)) {
                ScamDrawable sd = new ScamDrawable(12, ColgramFakeChatStore.BADGE_FAKE.equals(thread.badgeType) ? 1 : 0);
                sd.checkText();
                sd.setColor(Theme.getColor(Theme.key_chats_sentError, resourceProvider));
                nameView.setRightDrawable(sd);
            } else {
                if (emojiDocId != 0L) {
                    emojiStatusDrawable.set(emojiDocId, false);
                    emojiStatusDrawable.attach();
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
            if (ColgramFakeChatStore.BADGE_BOT.equals(thread.badgeType)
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
                statusView.setText(TextUtils.isEmpty(thread.statusCustomText) ? "был(а) недавно" : thread.statusCustomText);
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
            if (!ColgramFakeChatStore.BADGE_BOT.equals(thread.badgeType)) {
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
                cell.setTextAndValue(entry[0], entry[1], divider);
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
