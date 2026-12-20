package org.telegram.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.colgram.core.ColgramBotApiPayload;
import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramPostButtonsModel;
import org.colgram.core.ColgramPostButtonsStore;
import org.colgram.core.ColgramThemePolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.EditTextCaption;
import org.telegram.ui.Components.EmojiView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.QuoteSpan;
import org.telegram.ui.Components.TextStyleSpan;
import org.telegram.ui.Components.URLSpanReplacement;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native ColgramAeroStyler + ColgramUiKit BottomSheet for building multi-row colored inline
 * post buttons, managing Poster Bot tokens & presets, attaching media/options, and editing
 * inline keyboards on existing posts.
 *
 * Strictly ZERO Koliti imports. Global orb modal suppression is gated on ColgramBuildFlags.KOLITI_ENABLED.
 */
public final class ColgramPostButtonsSheet {

    private static final int MODE_COMPOSER = 0;
    private static final int MODE_EDIT_MESSAGE = 1;
    private static final int MODE_GLOBAL_SETUP = 2;
    private static final int EMOJI_TARGET_NONE = 0;
    private static final int EMOJI_TARGET_POST_TEXT = 1;
    private static final int EMOJI_TARGET_BUTTON_ICON = 2;
    private static final long MAX_STAGED_MEDIA_BYTES = 50L * 1024L * 1024L;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static WeakReference<ColgramPostButtonsSheet> pendingMediaSheetRef;
    private static WeakReference<ColgramPostButtonsSheet> activeSheetRef;

    private final Activity activity;
    private final BaseFragment hostFragment;
    private final ChatActivity chatActivity;
    private final Theme.ResourcesProvider resourcesProvider;
    private final ColgramAeroStyler.Palette pal;
    private final boolean ru;
    private final int mode;
    private final int currentAccount;
    private final long ownerUserId;
    private final long dialogId;
    private final MessageObject editTargetMessage;
    private final ColgramPostButtonsBridge.DeliveryMode deliveryMode;
    private final CharSequence initialPostText;

    private BottomSheet sheet;
    private final AtomicBoolean dismissed = new AtomicBoolean(false);
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private ColgramPostButtonsModel.Grid grid;
    private ColgramPostButtonsModel.PostOptions options;
    private int selectedRow = 0;
    private int selectedCol = 0;
    private boolean suppressEditorWatchers = false;

    private boolean botPanelExpanded = false;
    private boolean botScopePerChannel = false;

    private File stagedMediaFile;
    private String stagedMediaName = "";
    private String stagedMediaMime = "";

    // Dynamic UI references
    private TextView headerSubtitleView;
    private TextView botStatusPill;
    private LinearLayout botSetupCard;
    private LinearLayout botQuickConnectRow;
    private TextView botFatherBtn;
    private EditTextBoldCursor botTokenInput;
    private TextView botScopeGlobalChip;
    private TextView botScopeChannelChip;
    private TextView botVerifyBtn;
    private TextView botClearBtn;
    private TextView botMetaLabel;

    private LinearLayout presetsRow;
    private TextView gridBadgeChip;
    private LinearLayout forwardWarnBanner;
    private TextView forwardWarnText;
    private TextView forwardFilterBtn;
    private LinearLayout gridPreviewContainer;

    private LinearLayout editorCard;
    private EditTextBoldCursor btnTextInput;
    private LinearLayout colorChipsRow;
    private LinearLayout typeChipsRow;
    private EditTextBoldCursor btnValueInput;
    private TextView btnValueHintView;
    private EditTextBoldCursor btnIconInput;
    private LinearLayout btnIconRow;
    private View btnIconPreviewView;
    private AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable btnIconPreviewDrawable;
    private TextView btnIconClearBtn;

    private LinearLayout composerCardView;
    private EditTextCaption postTextInput;
    private int lastPostSelStart = 0;
    private int lastPostSelEnd = 0;
    private int pendingTypingStyleFlags = 0;
    private boolean suppressPostWatchers = false;
    private boolean applyingPendingTypingStyle = false;
    private int pendingInsertStart = 0;
    private int pendingInsertCount = 0;

    private TextView fmtEmojiBtn;
    private TextView fmtBoldBtn;
    private TextView fmtItalicBtn;
    private TextView fmtUnderlineBtn;
    private TextView fmtStrikeBtn;
    private TextView fmtMonoBtn;
    private TextView fmtSpoilerBtn;
    private TextView fmtQuoteBtn;
    private TextView fmtLinkBtn;
    private TextView fmtClearBtn;

    private ScrollView bodyScrollView;
    private int normalMaxScrollH;
    private int emojiOpenMaxScrollH;
    private FrameLayout emojiDrawerContainer;
    private EmojiView emojiView;
    private int emojiTarget = EMOJI_TARGET_NONE;
    private final boolean[] allowHandleDismiss = new boolean[]{false};

    private TextView mediaStatusLabel;
    private TextView mediaClearBtn;
    private LinearLayout optionsChipsRow;

    private TextView inlineStatusBanner;
    private final Runnable autoHideBannerTask = this::clearSheetFeedback;

    private TextView secondaryCta;
    private TextView primaryCta;

    private ColgramPostButtonsSheet(
            Activity activity,
            BaseFragment hostFragment,
            ChatActivity chatActivity,
            int mode,
            MessageObject editTargetMessage,
            String initialMediaPath) {
        this.activity = activity;
        this.hostFragment = hostFragment;
        this.chatActivity = chatActivity;
        this.resourcesProvider = hostFragment != null ? hostFragment.getResourceProvider() : null;
        this.pal = ColgramAeroStyler.Palette.resolve(this.resourcesProvider);
        this.ru = ColgramPostButtonsBridge.isRuLocale();
        this.mode = mode;
        this.currentAccount = chatActivity != null
                ? chatActivity.getCurrentAccount()
                : (hostFragment != null ? hostFragment.getCurrentAccount() : org.telegram.messenger.UserConfig.selectedAccount);
        long resolvedOwner = 0L;
        try {
            resolvedOwner = org.telegram.messenger.UserConfig.getInstance(this.currentAccount).getClientUserId();
        } catch (Throwable ignored) {}
        this.ownerUserId = resolvedOwner;
        this.dialogId = chatActivity != null ? chatActivity.getDialogId() : 0L;
        this.editTargetMessage = editTargetMessage;
        this.deliveryMode = chatActivity != null
                ? ColgramPostButtonsBridge.resolveDeliveryMode(
                        currentAccount, dialogId, chatActivity.getCurrentChat(), chatActivity.getCurrentUser())
                : (ColgramPostButtonsBridge.isBotAccount(currentAccount)
                        ? ColgramPostButtonsBridge.DeliveryMode.BOT_ACCOUNT_NATIVE
                        : ColgramPostButtonsBridge.DeliveryMode.DIRECT_CHANNEL);

        CharSequence composerTxt = "";
        if (chatActivity != null && chatActivity.chatActivityEnterView != null
                && chatActivity.chatActivityEnterView.getEditField() != null) {
            EditTextCaption editField = chatActivity.chatActivityEnterView.getEditField();
            CharSequence rawComposer = editField.getTextToUse();
            if (rawComposer != null && rawComposer.length() > 0) {
                Paint.FontMetricsInt fm = editField.getPaint() != null ? editField.getPaint().getFontMetricsInt() : null;
                composerTxt = cloneRichTextForTarget(rawComposer, fm, false);
            }
        }
        this.initialPostText = composerTxt;

        if (mode == MODE_EDIT_MESSAGE && editTargetMessage != null && editTargetMessage.messageOwner != null) {
            this.grid = ColgramPostButtonsBridge.fromReplyMarkup(editTargetMessage.messageOwner.reply_markup);
            this.options = ColgramPostButtonsModel.PostOptions.DEFAULT;
        } else if (mode == MODE_COMPOSER && chatActivity != null) {
            ColgramPostButtonsModel.DraftState draft = ColgramPostButtonsBridge.getDraft(currentAccount, dialogId);
            this.grid = draft.grid;
            this.options = draft.options;
        } else {
            this.grid = ColgramPostButtonsModel.Grid.EMPTY;
            this.options = ColgramPostButtonsModel.PostOptions.DEFAULT;
        }
        if (this.grid.isEmpty()) {
            this.grid = ColgramPostButtonsModel.Grid.of(
                    ColgramPostButtonsModel.RowSpec.of(ColgramPostButtonsModel.defaultNewButton(1, 1, this.ru)));
        }
        if (!TextUtils.isEmpty(initialMediaPath)) {
            File f = new File(initialMediaPath);
            if (f.isFile() && f.length() > 0L) {
                this.stagedMediaFile = f;
                this.stagedMediaName = f.getName();
                this.stagedMediaMime = ColgramPostButtonsBridge.guessMimeType(activity, null, f.getName());
            }
        } else if (mode == MODE_COMPOSER && chatActivity != null) {
            ColgramPostButtonsModel.DraftState draftState = ColgramPostButtonsBridge.getDraft(currentAccount, dialogId);
            if (draftState.hasStagedMedia()) {
                File f = new File(draftState.stagedMediaPath);
                if (f.isFile() && f.length() > 0L) {
                    this.stagedMediaFile = f;
                    this.stagedMediaName = !draftState.stagedMediaName.isEmpty() ? draftState.stagedMediaName : f.getName();
                    this.stagedMediaMime = !draftState.stagedMediaMime.isEmpty()
                            ? draftState.stagedMediaMime
                            : ColgramPostButtonsBridge.guessMimeType(activity, null, f.getName());
                }
            }
        }
        Context appCtx = ApplicationLoader.applicationContext;
        if (!ColgramPostButtonsBridge.isBotAccount(currentAccount) && appCtx != null) {
            boolean allowLegacy = (currentAccount == 0);
            this.botScopePerChannel = dialogId != 0L && ColgramPostButtonsStore.hasChannelOverride(appCtx, ownerUserId, dialogId, allowLegacy);
            ColgramPostButtonsStore.BotRecord eff = ColgramPostButtonsStore.resolveEffectiveBot(appCtx, ownerUserId, dialogId, allowLegacy);
            this.botPanelExpanded = (mode == MODE_GLOBAL_SETUP) || (eff == null || !eff.hasValidToken());
        }
    }

    public static ColgramPostButtonsSheet showForComposer(ChatActivity chat, String initialMediaPath) {
        if (chat == null) return null;
        Activity act = chat.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        dismissActive();
        ColgramPostButtonsSheet instance = new ColgramPostButtonsSheet(
                act, chat, chat, MODE_COMPOSER, null, initialMediaPath);
        instance.show();
        return instance;
    }

    public static ColgramPostButtonsSheet showForEditMessage(ChatActivity chat, MessageObject message) {
        if (chat == null || message == null) return null;
        Activity act = chat.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        dismissActive();
        ColgramPostButtonsSheet instance = new ColgramPostButtonsSheet(
                act, chat, chat, MODE_EDIT_MESSAGE, message, null);
        instance.show();
        return instance;
    }

    public static ColgramPostButtonsSheet showGlobalSetup(BaseFragment fragment) {
        if (fragment == null) return null;
        Activity act = fragment.getParentActivity();
        if (act == null || act.isFinishing() || act.isDestroyed()) return null;
        dismissActive();
        ColgramPostButtonsSheet instance = new ColgramPostButtonsSheet(
                act, fragment, null, MODE_GLOBAL_SETUP, null, null);
        instance.show();
        return instance;
    }

    public static void detachForChat(ChatActivity chat) {
        if (chat == null) return;
        ColgramPostButtonsSheet active = activeSheetRef != null ? activeSheetRef.get() : null;
        if (active != null && active.chatActivity == chat) {
            active.dismissQuietly();
        }
        ColgramPostButtonsSheet pending = pendingMediaSheetRef != null ? pendingMediaSheetRef.get() : null;
        if (pending != null && pending.chatActivity == chat) {
            pendingMediaSheetRef = null;
        }
    }

    private static void dismissActive() {
        ColgramPostButtonsSheet prev = activeSheetRef != null ? activeSheetRef.get() : null;
        if (prev != null) {
            prev.dismissQuietly();
        }
    }

    public static boolean handleActivityResult(Activity act, int requestCode, int resultCode, Intent data) {
        if (requestCode != 9744) return false;
        ColgramPostButtonsSheet target = pendingMediaSheetRef != null ? pendingMediaSheetRef.get() : null;
        pendingMediaSheetRef = null;
        if (resultCode != Activity.RESULT_OK || data == null || act == null || target == null || target.dismissed.get()) {
            return true;
        }
        Uri uri = data.getData();
        if (uri == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
            uri = data.getClipData().getItemAt(0).getUri();
        }
        if (uri == null) return true;
        target.stagePickedMediaUri(act, uri);
        return true;
    }

    private void stagePickedMediaUri(Activity act, Uri uri) {
        // Synchronously open AssetFileDescriptor & resolve metadata before temporary URI permission expires.
        AssetFileDescriptor afd = null;
        String resolvedName = "media.bin";
        long knownSize = -1L;
        try {
            ContentResolver cr = act.getContentResolver();
            try (Cursor cursor = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int ni = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int si = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (ni >= 0 && !cursor.isNull(ni)) resolvedName = cursor.getString(ni);
                    if (si >= 0 && !cursor.isNull(si)) knownSize = cursor.getLong(si);
                }
            } catch (Throwable ignored) {}
            afd = cr.openAssetFileDescriptor(uri, "r");
            if (afd != null && knownSize <= 0L && afd.getLength() > 0L) {
                knownSize = afd.getLength();
            }
        } catch (Throwable t) {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
            ColgramUiKit.showNotice(hostFragment,
                    ru ? "Не удалось открыть выбранный файл" : "Could not open selected media", true);
            return;
        }

        if (knownSize > MAX_STAGED_MEDIA_BYTES) {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
            ColgramUiKit.showNotice(hostFragment,
                    ru ? "Файл больше 50 МБ — превышает лимит Bot API"
                            : "File exceeds 50 MB Bot API upload limit", true);
            return;
        }

        final AssetFileDescriptor openedAfd = afd;
        final String displayName = ColgramBotApiPayload.sanitizeDispositionToken(resolvedName, "media.bin");
        final String mime = ColgramPostButtonsBridge.guessMimeType(act, uri, displayName);
        if (mediaStatusLabel != null) {
            mediaStatusLabel.setText(ru ? "Подготовка файла…" : "Staging media…");
        }

        Utilities.globalQueue.postRunnable(() -> {
            File outFile = null;
            try {
                File dir = new File(act.getCacheDir(), "colgram_post_media");
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                outFile = new File(dir, "post_" + System.currentTimeMillis() + "_" + displayName);
                try (InputStream in = openedAfd != null
                        ? openedAfd.createInputStream()
                        : act.getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(outFile)) {
                    if (in == null) throw new java.io.IOException("null input stream");
                    byte[] buf = new byte[65536];
                    long copied = 0L;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (n > 0) {
                            copied += n;
                            if (copied > MAX_STAGED_MEDIA_BYTES) {
                                throw new java.io.IOException("file exceeds 50 MB");
                            }
                            out.write(buf, 0, n);
                        }
                    }
                    out.flush();
                }
                final File finalFile = outFile;
                MAIN_HANDLER.post(() -> {
                    if (dismissed.get()) {
                        deleteStagedFileQuietly(finalFile);
                        return;
                    }
                    deleteStagedFileQuietly(stagedMediaFile);
                    stagedMediaFile = finalFile;
                    stagedMediaName = displayName;
                    stagedMediaMime = mime;
                    refreshMediaSection();
                });
            } catch (Throwable t) {
                if (outFile != null) deleteStagedFileQuietly(outFile);
                MAIN_HANDLER.post(() -> {
                    if (!dismissed.get()) {
                        refreshMediaSection();
                        ColgramUiKit.showNotice(hostFragment,
                                ru ? "Ошибка подготовки медиа: " + t.getMessage()
                                        : "Media staging failed: " + t.getMessage(), true);
                    }
                });
            } finally {
                if (openedAfd != null) {
                    try { openedAfd.close(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private void show() {
        activeSheetRef = new WeakReference<>(this);
        allowHandleDismiss[0] = false;
        sheet = new BottomSheet(activity, true, resourcesProvider) {
            @Override
            protected boolean canDismissWithSwipe() {
                return allowHandleDismiss[0];
            }

            @Override
            public void onBackPressed() {
                if (closeEmojiDrawer()) {
                    return;
                }
                super.onBackPressed();
            }
        };

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(16));
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        // Drag handle zone (exclusive swipe-dismiss area)
        FrameLayout handleZone = new FrameLayout(activity);
        handleZone.setPadding(0, dp(4), 0, dp(10));
        handleZone.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) allowHandleDismiss[0] = true;
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) allowHandleDismiss[0] = false;
            return false;
        });
        handleZone.addView(ColgramUiKit.makeDragHandle(activity, pal),
                LayoutHelper.createFrame(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP, Gravity.CENTER));
        root.addView(handleZone, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Header
        root.addView(buildHeader(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Scrollable body
        int screenH = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                ? AndroidUtilities.displaySize.y : dp(720);
        normalMaxScrollH = Math.max(dp(240), Math.min(dp(560), (int) (screenH * 0.64f)));
        emojiOpenMaxScrollH = Math.max(dp(150), Math.min(dp(340), (int) (screenH * 0.34f)));
        bodyScrollView = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                boolean drawerOpen = emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE;
                int activeMax = drawerOpen ? emojiOpenMaxScrollH : normalMaxScrollH;
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int capped = hSize > 0 ? Math.min(hSize, activeMax) : activeMax;
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST));
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                allowHandleDismiss[0] = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                allowHandleDismiss[0] = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onTouchEvent(ev);
            }
        };
        bodyScrollView.setVerticalScrollBarEnabled(true);
        bodyScrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(2), 0, dp(8));
        bodyScrollView.addView(body, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        if (!ColgramPostButtonsBridge.isBotAccount(currentAccount)) {
            body.addView(buildBotSetupCard(),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        }

        body.addView(buildPresetsSection(),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        body.addView(buildGridPreviewCard(),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));
        body.addView(buildInlineEditorCard(),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        if (mode == MODE_COMPOSER) {
            body.addView(buildComposerContentCard(),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        root.addView(bodyScrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        // Embedded native EmojiView drawer outside ScrollView so RecyclerListView never fights ScrollView
        emojiDrawerContainer = new FrameLayout(activity);
        emojiDrawerContainer.setVisibility(View.GONE);
        emojiDrawerContainer.setPadding(dp(1), dp(1), dp(1), dp(1));
        emojiDrawerContainer.setBackground(ColgramUiKit.makeRoundedBg(
                pal.cardSurface, ColgramUiKit.CARD_RADIUS_DP, pal.borderSubtle, 1f));
        if (Build.VERSION.SDK_INT >= 21) {
            emojiDrawerContainer.setClipToOutline(true);
        }
        root.addView(emojiDrawerContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 260, 0, 0, 0, 8));

        inlineStatusBanner = new TextView(activity);
        inlineStatusBanner.setVisibility(View.GONE);
        inlineStatusBanner.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        inlineStatusBanner.setTypeface(AndroidUtilities.bold());
        inlineStatusBanner.setPadding(dp(12), dp(9), dp(12), dp(9));
        inlineStatusBanner.setLineSpacing(dp(2), 1.0f);
        inlineStatusBanner.setOnClickListener(v -> clearSheetFeedback());
        root.addView(inlineStatusBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Sticky CTA bar
        root.addView(buildBottomCtaBar(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final AtomicBoolean popped = new AtomicBoolean(false);
        final AtomicBoolean resourcesCleaned = new AtomicBoolean(false);
        final Runnable cleanupOnClose = () -> {
            dismissed.set(true);
            MAIN_HANDLER.removeCallbacks(autoHideBannerTask);
            if (ColgramBuildFlags.KOLITI_ENABLED && popped.compareAndSet(false, true)) {
                ColgramGlobalOrbController.popModalSuppression();
            }
            if (resourcesCleaned.compareAndSet(false, true)) {
                if (postTextInput != null) {
                    try {
                        postTextInput.hideActionMode();
                    } catch (Throwable ignored) {}
                    try {
                        postTextInput.closeCreationLinkDialog(true);
                    } catch (Throwable ignored) {}
                    try {
                        postTextInput.recycleEmojis();
                    } catch (Throwable ignored) {}
                }
                if (btnIconPreviewDrawable != null) {
                    try {
                        btnIconPreviewDrawable.detach();
                    } catch (Throwable ignored) {}
                }
                if (emojiView != null) {
                    detachEmojiViewObservers(emojiView);
                    try {
                        emojiView.onDestroy();
                    } catch (Throwable ignored) {}
                    emojiView = null;
                }
                if (emojiDrawerContainer != null) {
                    emojiDrawerContainer.removeAllViews();
                }
                emojiTarget = EMOJI_TARGET_NONE;
            }
            ColgramPostButtonsSheet cur = activeSheetRef != null ? activeSheetRef.get() : null;
            if (cur == ColgramPostButtonsSheet.this) {
                activeSheetRef = null;
            }
            if (!busy.get() && !ColgramPostButtonsBridge.isFileReferencedByAnyDraft(stagedMediaFile)) {
                deleteStagedFileQuietly(stagedMediaFile);
            }
            stagedMediaFile = null;
        };

        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { cleanupOnClose.run(); }
        });
        if (ColgramBuildFlags.KOLITI_ENABLED) {
            ColgramGlobalOrbController.pushModalSuppression();
        }
        sheet.setCustomView(root);

        refreshAllViews();
        try {
            if (hostFragment != null && hostFragment.getParentActivity() != null) {
                Dialog shown = hostFragment.showDialog(sheet, true, d -> cleanupOnClose.run());
                if (shown == null) {
                    sheet.setOnDismissListener(d -> cleanupOnClose.run());
                    sheet.show();
                }
            } else {
                sheet.setOnDismissListener(d -> cleanupOnClose.run());
                sheet.show();
            }
        } catch (Throwable err) {
            FileLog.e(err);
            cleanupOnClose.run();
        }
    }

    private View buildHeader() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout iconBadge = ColgramUiKit.makeIconBadge(
                activity,
                R.drawable.msg_mini_customize,
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2A : 0x16),
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x44));
        row.addView(iconBadge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        row.addView(titles, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView title = new TextView(activity);
        if (mode == MODE_EDIT_MESSAGE) {
            title.setText(ru ? "Кнопки сообщения" : "Edit Post Buttons");
        } else if (mode == MODE_GLOBAL_SETUP) {
            title.setText(ru ? "Poster Bot и пресеты" : "Poster Bot & Presets");
        } else {
            title.setText(ru ? "Кнопки поста" : "Post Buttons");
        }
        title.setTextColor(pal.textPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        title.setTypeface(AndroidUtilities.bold());
        titles.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        headerSubtitleView = new TextView(activity);
        headerSubtitleView.setTextColor(pal.textSecondary);
        headerSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        titles.addView(headerSubtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        botStatusPill = ColgramUiKit.makePillChip(activity, "", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        botStatusPill.setMaxWidth(dp(145));
        if (!ColgramPostButtonsBridge.isBotAccount(currentAccount)) {
            botStatusPill.setOnClickListener(v -> {
                botPanelExpanded = !botPanelExpanded;
                if (botSetupCard != null) {
                    botSetupCard.setVisibility(botPanelExpanded ? View.VISIBLE : View.GONE);
                }
            });
        }
        row.addView(botStatusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, 6, 0, 8, 0));

        ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(activity, pal, this::dismissQuietly);
        row.addView(closeBtn, LayoutHelper.createLinear(32, 32));
        return row;
    }

    private View buildBotSetupCard() {
        botSetupCard = ColgramUiKit.makeCard(activity, pal, true);

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView cardTitle = new TextView(activity);
        cardTitle.setText(ru ? "Poster Bot (@BotFather)" : "Poster Bot (@BotFather)");
        cardTitle.setTextColor(pal.textPrimary);
        cardTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        cardTitle.setTypeface(AndroidUtilities.bold());
        top.addView(cardTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        botMetaLabel = new TextView(activity);
        botMetaLabel.setTextColor(pal.textSecondary);
        botMetaLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        top.addView(botMetaLabel, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        botSetupCard.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        TextView hint = new TextView(activity);
        hint.setText(ru
                ? "Telegram API позволяет прикреплять инлайн-кнопки только через бота — привяжите своего @BotFather бота один раз, и посты будут уходить прямо из вашего обычного аккаунта (в каналы/группы напрямую, в ЛС и Избранное — пересылкой без автора). Токен шифруется в AndroidKeyStore (AES-256-GCM). Сетку, пресеты и черновик можно собирать и без токена."
                : "Telegram API only allows inline buttons via a bot — link your @BotFather bot once and posts will publish directly from your regular account (direct in channels/groups, authorless forward in PMs/Saved). Token is encrypted in AndroidKeyStore (AES-256-GCM). Authoring, presets, and draft attach work offline too.");
        hint.setTextColor(pal.textSecondary);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        hint.setLineSpacing(dp(2), 1.0f);
        botSetupCard.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        if (dialogId != 0L) {
            LinearLayout scopeRow = new LinearLayout(activity);
            scopeRow.setOrientation(LinearLayout.HORIZONTAL);
            botScopeGlobalChip = makeToggleChip(ru ? "По умолчанию" : "Global Default");
            botScopeGlobalChip.setOnClickListener(v -> {
                botScopePerChannel = false;
                refreshBotSection();
            });
            botScopeChannelChip = makeToggleChip(ru ? "Только этот чат" : "This Chat Only");
            botScopeChannelChip.setOnClickListener(v -> {
                botScopePerChannel = true;
                refreshBotSection();
            });
            scopeRow.addView(botScopeGlobalChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            scopeRow.addView(botScopeChannelChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            botSetupCard.addView(scopeRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        HorizontalScrollView quickScroll = new HorizontalScrollView(activity);
        quickScroll.setHorizontalScrollBarEnabled(false);
        botQuickConnectRow = new LinearLayout(activity);
        botQuickConnectRow.setOrientation(LinearLayout.HORIZONTAL);
        botQuickConnectRow.setGravity(Gravity.CENTER_VERTICAL);
        quickScroll.addView(botQuickConnectRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        botSetupCard.addView(quickScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        LinearLayout tokenInputRow = new LinearLayout(activity);
        tokenInputRow.setOrientation(LinearLayout.HORIZONTAL);
        tokenInputRow.setGravity(Gravity.CENTER_VERTICAL);
        botTokenInput = ColgramUiKit.makeStyledEditText(
                activity, resourcesProvider, pal,
                ru ? "123456:AAH... токен от @BotFather" : "123456:AAH... @BotFather token",
                "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
                true);
        attachCloseEmojiOnFocus(botTokenInput);
        LinearLayout tokenBox = ColgramUiKit.makeInputContainer(activity, pal, botTokenInput, true);
        tokenInputRow.addView(tokenBox, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        TextView pasteBtn = ColgramUiKit.makePillChip(
                activity,
                ru ? "Вставить" : "Paste",
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2C : 0x18),
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x4A));
        pasteBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
        pasteBtn.setOnClickListener(v -> pasteTokenFromClipboard());
        tokenInputRow.addView(pasteBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        botSetupCard.addView(tokenInputRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        botVerifyBtn = ColgramUiKit.makeCtaButton(
                activity, pal,
                ru ? "Проверить и сохранить" : "Verify & Save",
                pal.accentPrimary, pal.onAccentPrimary, false, 0);
        botVerifyBtn.setMinHeight(dp(40));
        botVerifyBtn.setOnClickListener(v -> verifyAndSaveBot());

        botClearBtn = ColgramUiKit.makeCtaButton(
                activity, pal,
                ru ? "Удалить" : "Clear",
                pal.cardSurface, pal.semanticCrimson, true, ColgramUiKit.withAlpha(pal.semanticCrimson, 0x44));
        botClearBtn.setMinHeight(dp(40));
        botClearBtn.setOnClickListener(v -> clearBotToken());

        LinearLayout botActions = ColgramUiKit.buildAdaptiveActionButtons(activity, botClearBtn, botVerifyBtn, 0.7f, 1.4f);
        botSetupCard.addView(botActions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        return botSetupCard;
    }

    private View buildPresetsSection() {
        LinearLayout card = ColgramUiKit.makeCard(activity, pal, false);
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView lbl = new TextView(activity);
        lbl.setText(ru ? "Пресеты сеток" : "Grid Presets");
        lbl.setTextColor(pal.textPrimary);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        lbl.setTypeface(AndroidUtilities.bold());
        header.addView(lbl, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView saveChip = ColgramUiKit.makePillChip(
                activity,
                ru ? "+ Сохранить" : "+ Save",
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x26 : 0x16),
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x44));
        saveChip.setOnClickListener(v -> promptSavePreset());
        header.addView(saveChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        card.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        HorizontalScrollView hsv = new HorizontalScrollView(activity);
        hsv.setHorizontalScrollBarEnabled(false);
        presetsRow = new LinearLayout(activity);
        presetsRow.setOrientation(LinearLayout.HORIZONTAL);
        presetsRow.setGravity(Gravity.CENTER_VERTICAL);
        hsv.addView(presetsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        card.addView(hsv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return card;
    }

    private View buildGridPreviewCard() {
        LinearLayout card = ColgramUiKit.makeCard(activity, pal, false);

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView lbl = new TextView(activity);
        lbl.setText(ru ? "Предпросмотр сетки" : "Live Grid Preview");
        lbl.setTextColor(pal.textPrimary);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        lbl.setTypeface(AndroidUtilities.bold());
        top.addView(lbl, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        gridBadgeChip = ColgramUiKit.makePillChip(
                activity, "", pal.chipSurface, pal.textSecondary, pal.borderSubtle);
        top.addView(gridBadgeChip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        TextView addRowBtn = ColgramUiKit.makePillChip(
                activity,
                ru ? "+ Ряд" : "+ Row",
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2A : 0x18),
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x4A));
        addRowBtn.setOnClickListener(v -> {
            grid = grid.addRow(null);
            selectedRow = Math.max(0, grid.rowCount() - 1);
            selectedCol = 0;
            refreshGridAndEditor();
        });
        top.addView(addRowBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        card.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        forwardWarnBanner = new LinearLayout(activity);
        forwardWarnBanner.setOrientation(LinearLayout.HORIZONTAL);
        forwardWarnBanner.setGravity(Gravity.CENTER_VERTICAL);
        forwardWarnBanner.setPadding(dp(10), dp(8), dp(10), dp(8));
        forwardWarnBanner.setBackground(ColgramUiKit.makeRoundedBg(
                ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x22 : 0x14),
                12f,
                ColgramUiKit.withAlpha(pal.semanticAmber, 0x55),
                1f));
        forwardWarnBanner.setVisibility(View.GONE);

        forwardWarnText = new TextView(activity);
        forwardWarnText.setTextColor(pal.semanticAmber);
        forwardWarnText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        forwardWarnText.setLineSpacing(dp(1.5f), 1.0f);
        forwardWarnBanner.addView(forwardWarnText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        forwardFilterBtn = ColgramUiKit.makePillChip(
                activity,
                ru ? "Оставить URL/Inline" : "Keep URL/Inline",
                ColgramUiKit.withAlpha(pal.semanticAmber, pal.dark ? 0x33 : 0x22),
                pal.semanticAmber,
                ColgramUiKit.withAlpha(pal.semanticAmber, 0x66));
        forwardFilterBtn.setOnClickListener(v -> {
            grid = grid.onlyForwardCompatibleButtons();
            if (grid.isEmpty()) {
                grid = ColgramPostButtonsModel.Grid.of(
                        ColgramPostButtonsModel.RowSpec.of(ColgramPostButtonsModel.defaultNewButton(1, 1)));
            }
            selectedRow = 0;
            selectedCol = 0;
            refreshGridAndEditor();
            showSheetFeedback(ru ? "Оставлены кнопки URL и Inline" : "Kept URL and Inline buttons", false);
        });
        forwardWarnBanner.addView(forwardFilterBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        card.addView(forwardWarnBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        gridPreviewContainer = new LinearLayout(activity);
        gridPreviewContainer.setOrientation(LinearLayout.VERTICAL);
        card.addView(gridPreviewContainer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        return card;
    }

    private View buildInlineEditorCard() {
        editorCard = ColgramUiKit.makeCard(activity, pal, true);

        TextView lbl = new TextView(activity);
        lbl.setText(ru ? "Редактор выбранной кнопки" : "Selected Button Editor");
        lbl.setTextColor(pal.textPrimary);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        lbl.setTypeface(AndroidUtilities.bold());
        editorCard.addView(lbl, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Button text
        btnTextInput = ColgramUiKit.makeStyledEditText(
                activity, resourcesProvider, pal,
                ru ? "Текст кнопки" : "Button label", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, true);
        attachCloseEmojiOnFocus(btnTextInput);
        btnTextInput.addTextChangedListener(new SimpleWatcher(() -> {
            if (suppressEditorWatchers) return;
            ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
            if (cur == null) return;
            grid = grid.updateButton(selectedRow, selectedCol, cur.withText(textOf(btnTextInput)));
            refreshGridPreviewOnly();
        }));
        editorCard.addView(ColgramUiKit.makeInputContainer(activity, pal, btnTextInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Color selector chips
        colorChipsRow = new LinearLayout(activity);
        colorChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        colorChipsRow.setGravity(Gravity.CENTER_VERTICAL);
        editorCard.addView(colorChipsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Action type chips
        HorizontalScrollView typeScroll = new HorizontalScrollView(activity);
        typeScroll.setHorizontalScrollBarEnabled(false);
        typeChipsRow = new LinearLayout(activity);
        typeChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        typeScroll.addView(typeChipsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        editorCard.addView(typeScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Value / destination input
        btnValueInput = ColgramUiKit.makeStyledEditText(
                activity, resourcesProvider, pal,
                "https://t.me/...", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, true);
        attachCloseEmojiOnFocus(btnValueInput);
        btnValueInput.addTextChangedListener(new SimpleWatcher(() -> {
            if (suppressEditorWatchers) return;
            ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
            if (cur == null) return;
            grid = grid.updateButton(selectedRow, selectedCol, cur.withValue(textOf(btnValueInput)));
            updateValueHintLabel(currentSelectedButton());
        }));
        editorCard.addView(ColgramUiKit.makeInputContainer(activity, pal, btnValueInput, false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        btnValueHintView = new TextView(activity);
        btnValueHintView.setTextColor(pal.textSecondary);
        btnValueHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        editorCard.addView(btnValueHintView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Optional Custom Emoji ID + live AnimatedEmojiDrawable preview badge + picker + clear
        btnIconInput = ColgramUiKit.makeStyledEditText(
                activity, resourcesProvider, pal,
                ru ? "Custom Emoji ID (или выбрать)"
                        : "Custom Emoji ID (or pick)",
                "",
                InputType.TYPE_CLASS_NUMBER, true);
        attachCloseEmojiOnFocus(btnIconInput);
        btnIconInput.addTextChangedListener(new SimpleWatcher(() -> {
            if (suppressEditorWatchers) return;
            ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
            if (cur == null) return;
            long iconId = parseIconId(textOf(btnIconInput));
            grid = grid.updateButton(selectedRow, selectedCol, cur.withIconCustomEmojiId(iconId));
            refreshButtonIconPreview(iconId, null);
            refreshGridPreviewOnly();
        }));

        btnIconRow = new LinearLayout(activity);
        btnIconRow.setOrientation(LinearLayout.HORIZONTAL);
        btnIconRow.setGravity(Gravity.CENTER_VERTICAL);
        btnIconRow.addView(ColgramUiKit.makeInputContainer(activity, pal, btnIconInput, false),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));

        btnIconPreviewView = new View(activity) {
            @Override
            protected void onAttachedToWindow() {
                super.onAttachedToWindow();
                if (btnIconPreviewDrawable != null) {
                    btnIconPreviewDrawable.attach();
                }
            }

            @Override
            protected void onDetachedFromWindow() {
                super.onDetachedFromWindow();
                if (btnIconPreviewDrawable != null) {
                    btnIconPreviewDrawable.detach();
                }
            }

            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                if (btnIconPreviewDrawable != null && !btnIconPreviewDrawable.isEmpty()) {
                    int pad = dp(5);
                    btnIconPreviewDrawable.setBounds(pad, pad, getWidth() - pad, getHeight() - pad);
                    btnIconPreviewDrawable.draw(canvas);
                }
            }
        };
        btnIconPreviewDrawable = new AnimatedEmojiDrawable.SwapAnimatedEmojiDrawable(
                btnIconPreviewView, false, dp(22), AnimatedEmojiDrawable.CACHE_TYPE_ALERT_PREVIEW);
        btnIconPreviewDrawable.setCurrentAccount(currentAccount);
        btnIconPreviewView.setBackground(ColgramUiKit.makeRoundedBg(
                pal.chipSurface, ColgramUiKit.PILL_RADIUS_DP, pal.borderSubtle, 1f));
        btnIconPreviewView.setVisibility(View.GONE);
        btnIconRow.addView(btnIconPreviewView, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

        TextView btnIconPickerBtn = ColgramUiKit.makePillChip(
                activity, ru ? "Эмодзи" : "Emoji",
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x28 : 0x16),
                pal.accentPrimary,
                0);
        btnIconPickerBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        btnIconPickerBtn.setMinHeight(dp(34));
        btnIconPickerBtn.setPadding(dp(11), dp(7), dp(11), dp(7));
        btnIconPickerBtn.setOnClickListener(v -> {
            if (emojiTarget == EMOJI_TARGET_BUTTON_ICON
                    && emojiDrawerContainer != null
                    && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
                closeEmojiDrawer();
            } else {
                openEmojiDrawer(EMOJI_TARGET_BUTTON_ICON);
            }
        });
        btnIconRow.addView(btnIconPickerBtn, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 0, 0, 0, 0));

        btnIconClearBtn = ColgramUiKit.makePillChip(
                activity, ru ? "Сброс" : "Clear",
                pal.chipSurface, pal.semanticCrimson, 0);
        btnIconClearBtn.setMinHeight(dp(34));
        btnIconClearBtn.setPadding(dp(10), dp(7), dp(10), dp(7));
        btnIconClearBtn.setVisibility(View.GONE);
        btnIconClearBtn.setOnClickListener(v -> clearSelectedButtonIcon());
        btnIconRow.addView(btnIconClearBtn, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));

        editorCard.addView(btnIconRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Button quick-move / duplicate / delete row
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        TextView leftBtn = makeSmallActionPill("←", () -> {
            if (selectedCol > 0) {
                grid = grid.moveButtonInRow(selectedRow, selectedCol, selectedCol - 1);
                selectedCol--;
                refreshGridAndEditor();
            }
        });
        TextView rightBtn = makeSmallActionPill("→", () -> {
            ColgramPostButtonsModel.RowSpec row = selectedRow < grid.rowCount() ? grid.rows.get(selectedRow) : null;
            if (row != null && selectedCol + 1 < row.size()) {
                grid = grid.moveButtonInRow(selectedRow, selectedCol, selectedCol + 1);
                selectedCol++;
                refreshGridAndEditor();
            }
        });
        TextView dupBtn = makeSmallActionPill(ru ? "Дубль" : "Duplicate", () -> {
            int before = grid.totalButtonCount();
            grid = grid.duplicateButton(selectedRow, selectedCol);
            if (grid.totalButtonCount() > before) {
                ColgramPostButtonsModel.RowSpec r = selectedRow < grid.rowCount() ? grid.rows.get(selectedRow) : null;
                if (r != null && selectedCol + 1 < r.size()) selectedCol++;
            }
            refreshGridAndEditor();
        });
        TextView delBtn = makeSmallActionPill(ru ? "Удалить" : "Delete", () -> {
            grid = grid.removeButton(selectedRow, selectedCol);
            clampSelection();
            refreshGridAndEditor();
        });
        delBtn.setTextColor(pal.semanticCrimson);

        actions.addView(leftBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        actions.addView(rightBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        actions.addView(dupBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        actions.addView(delBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        editorCard.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        return editorCard;
    }

    private View buildComposerContentCard() {
        composerCardView = ColgramUiKit.makeCard(activity, pal, false);
        TextView lbl = new TextView(activity);
        lbl.setText(ru ? "Текст, медиа и параметры поста" : "Post Text, Media & Options");
        lbl.setTextColor(pal.textPrimary);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        lbl.setTypeface(AndroidUtilities.bold());
        composerCardView.addView(lbl, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // 1-Tap Rich Formatting + Emoji Toolbar
        HorizontalScrollView fmtScroll = new HorizontalScrollView(activity);
        fmtScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout fmtBar = new LinearLayout(activity);
        fmtBar.setOrientation(LinearLayout.HORIZONTAL);
        fmtBar.setGravity(Gravity.CENTER_VERTICAL);

        fmtEmojiBtn = makeFormatPill(ru ? "Эмодзи" : "Emoji", null, 0);
        fmtEmojiBtn.setOnClickListener(v -> {
            if (emojiTarget == EMOJI_TARGET_POST_TEXT
                    && emojiDrawerContainer != null
                    && emojiDrawerContainer.getVisibility() == View.VISIBLE) {
                closeEmojiDrawer();
                if (postTextInput != null) {
                    postTextInput.requestFocus();
                    AndroidUtilities.showKeyboard(postTextInput);
                }
            } else {
                if (postTextInput != null) {
                    AndroidUtilities.hideKeyboard(postTextInput);
                }
                openEmojiDrawer(EMOJI_TARGET_POST_TEXT);
            }
        });
        fmtBoldBtn = makeFormatPill("B", AndroidUtilities.bold(), 0);
        fmtBoldBtn.setOnClickListener(v -> togglePostStyle(TextStyleSpan.FLAG_STYLE_BOLD));
        fmtItalicBtn = makeFormatPill("I", AndroidUtilities.getTypeface("fonts/ritalic.ttf"), 0);
        fmtItalicBtn.setOnClickListener(v -> togglePostStyle(TextStyleSpan.FLAG_STYLE_ITALIC));
        fmtUnderlineBtn = makeFormatPill("U", null, Paint.UNDERLINE_TEXT_FLAG);
        fmtUnderlineBtn.setOnClickListener(v -> togglePostStyle(TextStyleSpan.FLAG_STYLE_UNDERLINE));
        fmtStrikeBtn = makeFormatPill("S", null, Paint.STRIKE_THRU_TEXT_FLAG);
        fmtStrikeBtn.setOnClickListener(v -> togglePostStyle(TextStyleSpan.FLAG_STYLE_STRIKE));
        fmtMonoBtn = makeFormatPill("</>", Typeface.MONOSPACE, 0);
        fmtMonoBtn.setOnClickListener(v -> togglePostStyle(TextStyleSpan.FLAG_STYLE_MONO));
        fmtSpoilerBtn = makeFormatPill("||", AndroidUtilities.bold(), 0);
        fmtSpoilerBtn.setOnClickListener(v -> togglePostStyle(TextStyleSpan.FLAG_STYLE_SPOILER));
        fmtQuoteBtn = makeFormatPill(ru ? "Цитата" : "Quote", AndroidUtilities.bold(), 0);
        fmtQuoteBtn.setOnClickListener(v -> handleQuoteToolbarTap());
        fmtQuoteBtn.setOnLongClickListener(v -> {
            handleQuoteToolbarLongPress();
            return true;
        });
        fmtLinkBtn = makeFormatPill(ru ? "Ссылка" : "Link", null, 0);
        fmtLinkBtn.setOnClickListener(v -> handleLinkToolbarTap());
        fmtClearBtn = makeFormatPill(ru ? "Сброс" : "Clear", AndroidUtilities.bold(), 0);
        fmtClearBtn.setOnClickListener(v -> handleClearFormattingTap());

        TextView[] fmtButtons = new TextView[]{
                fmtEmojiBtn, fmtBoldBtn, fmtItalicBtn, fmtUnderlineBtn, fmtStrikeBtn,
                fmtMonoBtn, fmtSpoilerBtn, fmtQuoteBtn, fmtLinkBtn, fmtClearBtn
        };
        for (int i = 0; i < fmtButtons.length; i++) {
            fmtBar.addView(fmtButtons[i], LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, i == fmtButtons.length - 1 ? 0 : 6, 0));
        }
        fmtScroll.addView(fmtBar, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        composerCardView.addView(fmtScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        postTextInput = new EditTextCaption(activity, resourcesProvider) {
            @Override
            protected void extendActionMode(ActionMode mode, Menu menu) {
                ChatActivity.fillActionModeMenu(menu, null, true, true);
                super.extendActionMode(mode, menu);
            }

            @Override
            protected void onSelectionChanged(int selStart, int selEnd) {
                super.onSelectionChanged(selStart, selEnd);
                if (suppressOnTextChanged || suppressPostWatchers) {
                    return;
                }
                int len = getText() != null ? getText().length() : 0;
                int a = Math.max(0, Math.min(selStart, len));
                int b = Math.max(0, Math.min(selEnd, len));
                if (a > b) {
                    int tmp = a;
                    a = b;
                    b = tmp;
                }
                lastPostSelStart = a;
                lastPostSelEnd = b;
                updateFormattingToolbarState();
            }
        };
        postTextInput.setAllowTextEntitiesIntersection(true);
        postTextInput.quoteColor = pal.accentPrimary;
        if (Build.VERSION.SDK_INT >= 28) {
            postTextInput.setFallbackLineSpacing(false);
        }
        postTextInput.setHint(ru
                ? "Текст поста или подпись к медиа (жирный, цитаты, ссылки, спойлеры, эмодзи)"
                : "Post text or media caption (rich formatting, quotes, links, spoilers, emoji)");
        postTextInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        postTextInput.setTextColor(pal.textPrimary);
        postTextInput.setHintTextColor(pal.textSecondary);
        postTextInput.setCursorColor(pal.accentPrimary);
        postTextInput.setCursorSize(dp(18));
        postTextInput.setCursorWidth(1.6f);
        postTextInput.setHandlesColor(pal.accentPrimary);
        postTextInput.setHighlightColor(ColgramUiKit.withAlpha(pal.accentPrimary, 0x38));
        postTextInput.setLinkTextColor(pal.accentPrimary);
        postTextInput.setBackground(null);
        postTextInput.setPadding(0, 0, 0, 0);
        postTextInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        postTextInput.setSingleLine(false);
        postTextInput.setMinLines(2);
        postTextInput.setMaxLines(6);
        postTextInput.setGravity(Gravity.TOP | Gravity.START);
        postTextInput.setVerticalScrollBarEnabled(true);
        postTextInput.setDelegate(this::updateFormattingToolbarState);

        if (initialPostText != null && initialPostText.length() > 0) {
            SpannableStringBuilder initSsb = cloneRichTextForTarget(
                    initialPostText,
                    postTextInput.getPaint() != null ? postTextInput.getPaint().getFontMetricsInt() : null,
                    true);
            suppressPostWatchers = true;
            try {
                postTextInput.setText(initSsb);
                int len = postTextInput.getText() != null ? postTextInput.getText().length() : 0;
                postTextInput.setSelection(len, len);
                lastPostSelStart = len;
                lastPostSelEnd = len;
            } finally {
                suppressPostWatchers = false;
            }
            postTextInput.updateAnimatedEmoji(true);
        }

        postTextInput.setOnTouchListener((v, ev) -> {
            allowHandleDismiss[0] = false;
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                closeEmojiDrawer();
            }
            if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                if (v.getParent() != null) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            if ((act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) && v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(false);
            }
            return false;
        });

        postTextInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (suppressPostWatchers || applyingPendingTypingStyle) return;
                if (pendingTypingStyleFlags != 0 && count > 0) {
                    pendingInsertStart = start;
                    pendingInsertCount = count;
                } else {
                    pendingInsertCount = 0;
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (suppressPostWatchers || applyingPendingTypingStyle) return;
                if (s != null && pendingTypingStyleFlags != 0 && pendingInsertCount > 0) {
                    int applyStart = Math.max(0, pendingInsertStart);
                    int applyEnd = Math.min(s.length(), pendingInsertStart + pendingInsertCount);
                    pendingInsertCount = 0;
                    if (applyStart < applyEnd) {
                        applyingPendingTypingStyle = true;
                        try {
                            TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
                            run.flags = pendingTypingStyleFlags;
                            MediaDataController.addStyleToText(
                                    new TextStyleSpan(run), applyStart, applyEnd, s, true);
                            if ((pendingTypingStyleFlags & TextStyleSpan.FLAG_STYLE_SPOILER) != 0) {
                                postTextInput.invalidateEffects();
                            }
                        } finally {
                            applyingPendingTypingStyle = false;
                        }
                    }
                }
                updateFormattingToolbarState();
            }
        });

        LinearLayout postInputBox = ColgramUiKit.makeInputContainer(activity, pal, postTextInput, false);
        postInputBox.setClipChildren(false);
        postInputBox.setClipToPadding(false);
        composerCardView.addView(postInputBox,
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        updateFormattingToolbarState();

        // Media row
        LinearLayout mediaRow = new LinearLayout(activity);
        mediaRow.setOrientation(LinearLayout.HORIZONTAL);
        mediaRow.setGravity(Gravity.CENTER_VERTICAL);
        mediaRow.setPadding(dp(10), dp(8), dp(10), dp(8));
        mediaRow.setBackground(ColgramUiKit.makeRoundedBg(pal.inputSurface, 12f, pal.borderSubtle, 1f));

        ImageView mediaIcon = new ImageView(activity);
        mediaIcon.setImageResource(R.drawable.msg_photos);
        mediaIcon.setColorFilter(pal.accentPrimary, PorterDuff.Mode.SRC_IN);
        mediaRow.addView(mediaIcon, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        mediaStatusLabel = new TextView(activity);
        mediaStatusLabel.setTextColor(pal.textPrimary);
        mediaStatusLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        mediaStatusLabel.setSingleLine(true);
        mediaStatusLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        mediaRow.addView(mediaStatusLabel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView pickBtn = ColgramUiKit.makePillChip(
                activity, ru ? "Выбрать" : "Attach",
                ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x26 : 0x16),
                pal.accentPrimary,
                ColgramUiKit.withAlpha(pal.accentPrimary, 0x44));
        pickBtn.setOnClickListener(v -> promptMediaPicker());
        mediaRow.addView(pickBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));

        mediaClearBtn = ColgramUiKit.makePillChip(
                activity, ru ? "Убрать" : "Clear",
                pal.chipSurface, pal.semanticCrimson, 0);
        mediaClearBtn.setOnClickListener(v -> {
            if (busy.get()) return;
            if (!ColgramPostButtonsBridge.isFileReferencedByAnyDraft(stagedMediaFile)) {
                deleteStagedFileQuietly(stagedMediaFile);
            }
            stagedMediaFile = null;
            stagedMediaName = "";
            stagedMediaMime = "";
            refreshMediaSection();
        });
        mediaRow.addView(mediaClearBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 6, 0, 0, 0));
        composerCardView.addView(mediaRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Post options toggles
        HorizontalScrollView optScroll = new HorizontalScrollView(activity);
        optScroll.setHorizontalScrollBarEnabled(false);
        optionsChipsRow = new LinearLayout(activity);
        optionsChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        optScroll.addView(optionsChipsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        composerCardView.addView(optScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        return composerCardView;
    }

    private View buildBottomCtaBar() {
        if (mode == MODE_GLOBAL_SETUP) {
            LinearLayout bar = new LinearLayout(activity);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            primaryCta = ColgramUiKit.makeCtaButton(
                    activity, pal, ru ? "Готово" : "Done",
                    pal.accentPrimary, pal.onAccentPrimary, false, 0);
            primaryCta.setOnClickListener(v -> dismissQuietly());
            bar.addView(primaryCta, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return bar;
        }

        if (mode == MODE_EDIT_MESSAGE) {
            secondaryCta = ColgramUiKit.makeCtaButton(
                    activity, pal, ru ? "Очистить кнопки" : "Clear Buttons",
                    pal.cardSurface, pal.semanticCrimson, true, ColgramUiKit.withAlpha(pal.semanticCrimson, 0x44));
            secondaryCta.setOnClickListener(v -> submitEditButtons(true));

            primaryCta = ColgramUiKit.makeCtaButton(
                    activity, pal, ru ? "Сохранить кнопки" : "Save Buttons",
                    pal.accentPrimary, pal.onAccentPrimary, false, 0);
            primaryCta.setOnClickListener(v -> submitEditButtons(false));
        } else {
            secondaryCta = ColgramUiKit.makeCtaButton(
                    activity, pal, ru ? "В черновик" : "Attach Draft",
                    pal.cardSurface, pal.textPrimary, true, pal.borderSubtle);
            secondaryCta.setOnClickListener(v -> saveDraftAndClose());

            primaryCta = ColgramUiKit.makeCtaButton(
                    activity, pal, ru ? "Опубликовать пост" : "Publish Post",
                    pal.accentPrimary, pal.onAccentPrimary, false, 0);
            primaryCta.setOnClickListener(v -> publishNow());
        }

        return ColgramUiKit.buildAdaptiveActionButtons(activity, secondaryCta, primaryCta, 1f, 1.25f);
    }

    // --- Refresh & state sync ---

    private void refreshAllViews() {
        refreshBotSection();
        refreshPresetsRow();
        refreshGridAndEditor();
        if (mode == MODE_COMPOSER) {
            refreshMediaSection();
            refreshOptionsChips();
        }
    }

    private void refreshHeaderSummary() {
        if (headerSubtitleView == null) return;
        if (mode == MODE_GLOBAL_SETUP) {
            headerSubtitleView.setText((ru ? "Poster Bot и пресеты · " : "Poster Bot & presets · ") + grid.summaryText(ru));
            return;
        }
        String modeTag = ColgramPostButtonsBridge.deliveryModeLabel(deliveryMode, currentAccount, dialogId, ru);
        headerSubtitleView.setText(grid.summaryText(ru) + (modeTag.isEmpty() ? "" : (" · " + modeTag)));
    }

    private void refreshBotSection() {
        if (ColgramPostButtonsBridge.isBotAccount(currentAccount)) {
            if (botStatusPill != null) {
                botStatusPill.setText("MTProto");
                botStatusPill.setTextColor(pal.semanticEmerald);
                botStatusPill.setBackground(ColgramUiKit.makeRoundedBg(
                        ColgramUiKit.withAlpha(pal.semanticEmerald, pal.dark ? 0x28 : 0x16),
                        ColgramUiKit.PILL_RADIUS_DP,
                        0, 0f));
            }
            return;
        }
        Context ctx = ApplicationLoader.applicationContext;
        boolean allowLegacy = (currentAccount == 0);
        ColgramPostButtonsStore.BotRecord eff = ctx != null
                ? ColgramPostButtonsStore.resolveEffectiveBot(ctx, ownerUserId, dialogId, allowLegacy) : null;
        ColgramPostButtonsStore.BotRecord scoped = ctx != null
                ? (botScopePerChannel
                        ? ColgramPostButtonsStore.getChannelBot(ctx, ownerUserId, dialogId, allowLegacy)
                        : ColgramPostButtonsStore.getGlobalBot(ctx, ownerUserId, allowLegacy))
                : null;

        if (botStatusPill != null) {
            boolean hasBot = eff != null && eff.hasValidToken();
            int pillColor = hasBot ? pal.semanticEmerald : pal.semanticAmber;
            String label = hasBot
                    ? (eff.displayHandle() + (eff.channelOverride ? " • Канал" : " • OK"))
                    : (ru ? "Нет бота" : "Setup Bot");
            botStatusPill.setText(label);
            botStatusPill.setTextColor(pillColor);
            botStatusPill.setBackground(ColgramUiKit.makeRoundedBg(
                    ColgramUiKit.withAlpha(pillColor, pal.dark ? 0x26 : 0x15),
                    ColgramUiKit.PILL_RADIUS_DP,
                    ColgramUiKit.withAlpha(pillColor, 0x4A), 1f));
        }

        if (botSetupCard != null) {
            botSetupCard.setVisibility(botPanelExpanded ? View.VISIBLE : View.GONE);
        }
        if (botScopeGlobalChip != null && botScopeChannelChip != null) {
            styleToggleChip(botScopeGlobalChip, !botScopePerChannel);
            styleToggleChip(botScopeChannelChip, botScopePerChannel);
        }
        if (botQuickConnectRow != null) {
            botQuickConnectRow.removeAllViews();
            List<ColgramPostButtonsBridge.DiscoveredBot> found =
                    ColgramPostButtonsBridge.discoverAvailableColgramBots(ctx, currentAccount);
            for (int i = 0; i < found.size(); i++) {
                final ColgramPostButtonsBridge.DiscoveredBot db = found.get(i);
                boolean isActiveScoped = scoped != null && db.token.equals(scoped.token);
                boolean isActiveEff = eff != null && db.token.equals(eff.token);
                String srcSuffix = db.sourceLabel.isEmpty() ? "" : (" · " + db.sourceLabel);
                String chipTitle = (isActiveScoped || isActiveEff ? (ru ? "Активен: " : "Active: ") : (ru ? "Подключить " : "Connect "))
                        + db.displayHandle()
                        + srcSuffix;
                int fg = (isActiveScoped || isActiveEff) ? pal.semanticEmerald : pal.accentPrimary;
                TextView quickChip = ColgramUiKit.makePillChip(
                        activity,
                        chipTitle,
                        ColgramUiKit.withAlpha(fg, pal.dark ? 0x28 : 0x16),
                        fg,
                        ColgramUiKit.withAlpha(fg, 0x4D));
                quickChip.setPadding(dp(10), dp(6), dp(10), dp(6));
                quickChip.setOnClickListener(v -> {
                    if (botTokenInput != null) {
                        botTokenInput.setText(db.token);
                        botTokenInput.setSelection(db.token.length());
                    }
                    verifyAndSaveBot(db.token);
                });
                botQuickConnectRow.addView(quickChip, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));
            }
            botFatherBtn = ColgramUiKit.makePillChip(
                    activity,
                    ru ? "Открыть @BotFather" : "Open @BotFather",
                    pal.chipSurface,
                    pal.textPrimary,
                    pal.borderSubtle);
            botFatherBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
            botFatherBtn.setOnClickListener(v -> {
                ColgramPostButtonsBridge.openBotFather(hostFragment, currentAccount);
                dismissQuietly();
            });
            botQuickConnectRow.addView(botFatherBtn, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }
        if (botMetaLabel != null) {
            if (scoped != null && scoped.hasValidToken()) {
                botMetaLabel.setText(scoped.displayHandle() + " · " + ColgramPostButtonsStore.maskTokenForDisplay(scoped.token));
            } else {
                botMetaLabel.setText(ru ? "Не задан" : "Not configured");
            }
        }
        if (botClearBtn != null) {
            botClearBtn.setVisibility(scoped != null && scoped.hasValidToken() ? View.VISIBLE : View.GONE);
        }
    }

    private void refreshPresetsRow() {
        if (presetsRow == null) return;
        presetsRow.removeAllViews();
        Context ctx = ApplicationLoader.applicationContext;
        List<ColgramPostButtonsModel.Preset> presets = ctx != null
                ? ColgramPostButtonsStore.loadAllPresets(ctx, ru)
                : ColgramPostButtonsModel.builtInPresets(ru);
        for (int i = 0; i < presets.size(); i++) {
            final ColgramPostButtonsModel.Preset p = presets.get(i);
            TextView chip = ColgramUiKit.makePillChip(
                    activity,
                    p.name,
                    pal.chipSurface, pal.textPrimary, 0);
            chip.setPadding(dp(11), dp(6), dp(11), dp(6));
            chip.setOnClickListener(v -> {
                grid = p.grid;
                selectedRow = 0;
                selectedCol = 0;
                refreshGridAndEditor();
                showSheetFeedback((ru ? "Применён пресет: " : "Loaded preset: ") + p.name, false);
            });
            if (!p.builtIn) {
                chip.setOnLongClickListener(v -> {
                    ColgramUiKit.showConfirmSheet(
                            activity, resourcesProvider, R.drawable.msg_delete,
                            ru ? "Удалить пресет?" : "Delete preset?",
                            p.name,
                            ru ? "Удалить" : "Delete", true,
                            () -> {
                                ColgramPostButtonsStore.deleteUserPreset(ctx, p.id);
                                refreshPresetsRow();
                            },
                            ru ? "Отмена" : "Cancel", null);
                    return true;
                });
            }
            presetsRow.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, i == presets.size() - 1 ? 0 : 8, 0));
        }
    }

    private void refreshGridAndEditor() {
        clampSelection();
        refreshHeaderSummary();
        refreshGridPreviewOnly();
        refreshEditorFields();
    }

    private void refreshGridPreviewOnly() {
        refreshHeaderSummary();
        if (gridBadgeChip != null) {
            String badge = grid.badgeText();
            gridBadgeChip.setText(badge.isEmpty() ? "0×0" : (badge + " · " + grid.totalButtonCount() + "/100"));
        }
        if (secondaryCta != null && mode == MODE_COMPOSER) {
            boolean hadDraft = ColgramPostButtonsBridge.hasPendingButtons(currentAccount, dialogId);
            secondaryCta.setText(grid.isEmpty() && hadDraft
                    ? (ru ? "Снять кнопки" : "Clear Draft")
                    : (ru ? "В черновик" : "Attach Draft"));
        }
        if (forwardWarnBanner != null && forwardWarnText != null) {
            int badCount = (mode == MODE_COMPOSER
                    && deliveryMode == ColgramPostButtonsBridge.DeliveryMode.BOT_DM_FORWARD)
                    ? grid.countForwardIncompatibleButtons()
                    : 0;
            if (badCount > 0) {
                forwardWarnText.setText(ru
                        ? "При пересылке в ЛС/Избранном сохраняются только URL и Inline (несовместимо: " + badCount + ")."
                        : "PM/Saved forwarding only keeps URL and Inline buttons (incompatible: " + badCount + ").");
                forwardWarnBanner.setVisibility(View.VISIBLE);
            } else {
                forwardWarnBanner.setVisibility(View.GONE);
            }
        }
        if (gridPreviewContainer == null) return;
        gridPreviewContainer.removeAllViews();

        if (grid.isEmpty()) {
            TextView emptyBtn = ColgramUiKit.makeCtaButton(
                    activity,
                    ru ? "+ Добавить первую кнопку" : "+ Add First Button",
                    pal.chipSurface, pal.accentPrimary, true, ColgramUiKit.withAlpha(pal.accentPrimary, 0x44));
            emptyBtn.setOnClickListener(v -> {
                grid = grid.addRow(null);
                selectedRow = 0;
                selectedCol = 0;
                refreshGridAndEditor();
            });
            gridPreviewContainer.addView(emptyBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 42));
            return;
        }

        for (int r = 0; r < grid.rowCount(); r++) {
            final int rowIdx = r;
            ColgramPostButtonsModel.RowSpec rowSpec = grid.rows.get(r);
            boolean isRowSelected = (r == selectedRow);

            LinearLayout rowWrap = new LinearLayout(activity);
            rowWrap.setOrientation(LinearLayout.VERTICAL);

            LinearLayout buttonsRow = new LinearLayout(activity);
            buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < rowSpec.size(); c++) {
                final int colIdx = c;
                ColgramPostButtonsModel.ButtonSpec btn = rowSpec.buttons.get(c);
                boolean isSelected = isRowSelected && (c == selectedCol);
                boolean forwardIncompatible = (mode == MODE_COMPOSER
                        && deliveryMode == ColgramPostButtonsBridge.DeliveryMode.BOT_DM_FORWARD
                        && !ColgramPostButtonsModel.isForwardCompatibleButtonType(btn.type));

                TextView cell = new TextView(activity);
                String prefix = typeGlyph(btn.type);
                String warnTag = forwardIncompatible ? "! " : "";
                String emojiTag = btn.iconCustomEmojiId != 0L ? "[ID] " : "";
                String label = btn.text.trim().isEmpty() ? (ru ? "Без текста" : "Untitled") : btn.text.trim();
                cell.setText(warnTag + emojiTag + label + prefix);
                cell.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                cell.setTypeface(AndroidUtilities.bold());
                cell.setGravity(Gravity.CENTER);
                cell.setSingleLine(true);
                cell.setEllipsize(TextUtils.TruncateAt.END);
                cell.setPadding(dp(8), dp(9), dp(8), dp(9));

                int fillColor = btn.style != null && btn.style.argb != 0
                        ? btn.style.argb
                        : pal.chipSurface;
                int inkColor = btn.style != null && btn.style.argb != 0
                        ? ColgramThemePolicy.contrastInkOn(fillColor)
                        : pal.textPrimary;
                cell.setTextColor(inkColor);

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(fillColor);
                bg.setCornerRadius(dp(9));
                if (isSelected) {
                    bg.setStroke(Math.max(2, dp(2f)), pal.accentPrimary);
                } else if (forwardIncompatible) {
                    bg.setStroke(Math.max(2, dp(1.5f)), pal.semanticAmber);
                } else {
                    bg.setStroke(1, pal.borderSubtle);
                }
                cell.setBackground(bg);
                cell.setOnClickListener(v -> {
                    selectedRow = rowIdx;
                    selectedCol = colIdx;
                    refreshGridAndEditor();
                });

                buttonsRow.addView(cell, LayoutHelper.createLinear(
                        0, 38, 1f, 0, 0, c == rowSpec.size() - 1 ? 0 : 6, 0));
            }
            rowWrap.addView(buttonsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            if (isRowSelected) {
                LinearLayout rowCtrls = new LinearLayout(activity);
                rowCtrls.setOrientation(LinearLayout.HORIZONTAL);
                rowCtrls.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                rowCtrls.setPadding(0, dp(5), 0, dp(2));

                TextView addColBtn = makeSmallActionPill(ru ? "+ Кнопка" : "+ Btn", () -> {
                    int prevCols = grid.rows.get(rowIdx).size();
                    if (prevCols >= ColgramPostButtonsModel.MAX_BUTTONS_PER_ROW) {
                        ColgramUiKit.showNotice(hostFragment,
                                ru ? "Максимум 8 кнопок в одном ряду" : "Max 8 buttons per row", true);
                        return;
                    }
                    grid = grid.addButtonToRow(rowIdx, null);
                    selectedRow = rowIdx;
                    selectedCol = grid.rows.get(rowIdx).size() - 1;
                    refreshGridAndEditor();
                });
                TextView upBtn = makeSmallActionPill("↑", () -> {
                    if (rowIdx > 0) {
                        grid = grid.moveRow(rowIdx, rowIdx - 1);
                        selectedRow = rowIdx - 1;
                        refreshGridAndEditor();
                    }
                });
                TextView downBtn = makeSmallActionPill("↓", () -> {
                    if (rowIdx + 1 < grid.rowCount()) {
                        grid = grid.moveRow(rowIdx, rowIdx + 1);
                        selectedRow = rowIdx + 1;
                        refreshGridAndEditor();
                    }
                });
                TextView delRowBtn = makeSmallActionPill(ru ? "Удалить ряд" : "Del row", () -> {
                    grid = grid.removeRow(rowIdx);
                    clampSelection();
                    refreshGridAndEditor();
                });
                delRowBtn.setTextColor(pal.semanticCrimson);

                rowCtrls.addView(addColBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
                if (grid.rowCount() > 1) {
                    rowCtrls.addView(upBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
                    rowCtrls.addView(downBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
                }
                rowCtrls.addView(delRowBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
                rowWrap.addView(rowCtrls, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }

            gridPreviewContainer.addView(rowWrap, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, 0, r == grid.rowCount() - 1 ? 0 : 7));
        }
    }

    private void refreshEditorFields() {
        if (editorCard == null) return;
        ColgramPostButtonsModel.ButtonSpec btn = currentSelectedButton();
        if (btn == null) {
            editorCard.setVisibility(View.GONE);
            return;
        }
        editorCard.setVisibility(View.VISIBLE);
        suppressEditorWatchers = true;
        try {
            if (!textOf(btnTextInput).equals(btn.text)) {
                btnTextInput.setText(btn.text);
                btnTextInput.setSelection(btn.text.length());
            }
            if (!textOf(btnValueInput).equals(btn.value)) {
                btnValueInput.setText(btn.value);
                btnValueInput.setSelection(btn.value.length());
            }
            String iconStr = btn.iconCustomEmojiId == 0L ? "" : Long.toString(btn.iconCustomEmojiId);
            if (!textOf(btnIconInput).equals(iconStr)) {
                btnIconInput.setText(iconStr);
                btnIconInput.setSelection(iconStr.length());
            }
        } finally {
            suppressEditorWatchers = false;
        }

        refreshButtonIconPreview(btn.iconCustomEmojiId, null);
        btnValueInput.setHint(hintForType(btn.type));
        refreshColorChips(btn.style);
        refreshTypeChips(btn.type);
        updateValueHintLabel(btn);
    }

    private void refreshColorChips(ColgramPostButtonsModel.ButtonStyle activeStyle) {
        if (colorChipsRow == null) return;
        colorChipsRow.removeAllViews();
        ColgramPostButtonsModel.ButtonStyle[] styles = ColgramPostButtonsModel.ButtonStyle.values();
        for (int i = 0; i < styles.length; i++) {
            final ColgramPostButtonsModel.ButtonStyle st = styles[i];
            boolean selected = (st == activeStyle);
            String label = styleLabel(st);
            int fill = st.argb != 0 ? st.argb : pal.chipSurface;
            int ink = st.argb != 0 ? ColgramThemePolicy.contrastInkOn(fill) : pal.textPrimary;
            int stroke = selected ? pal.accentPrimary : 0;

            TextView chip = ColgramUiKit.makePillChip(
                    activity, label, fill, ink, stroke);
            if (selected) {
                chip.setBackground(ColgramUiKit.makeRoundedBg(fill, ColgramUiKit.PILL_RADIUS_DP, pal.accentPrimary, 1.5f));
            }
            chip.setPadding(dp(10), dp(6), dp(10), dp(6));
            chip.setOnClickListener(v -> {
                ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
                if (cur == null) return;
                grid = grid.updateButton(selectedRow, selectedCol, cur.withStyle(st));
                refreshGridPreviewOnly();
                refreshColorChips(st);
            });
            colorChipsRow.addView(chip, LayoutHelper.createLinear(
                    0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, i == styles.length - 1 ? 0 : 6, 0));
        }
    }

    private void refreshTypeChips(ColgramPostButtonsModel.ButtonType activeType) {
        if (typeChipsRow == null) return;
        typeChipsRow.removeAllViews();
        ColgramPostButtonsModel.ButtonType[] types = ColgramPostButtonsModel.ButtonType.values();
        for (int i = 0; i < types.length; i++) {
            final ColgramPostButtonsModel.ButtonType tp = types[i];
            boolean selected = (tp == activeType);
            TextView chip = makeToggleChip(typeLabel(tp));
            styleToggleChip(chip, selected);
            chip.setOnClickListener(v -> {
                ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
                if (cur == null) return;
                grid = grid.updateButton(selectedRow, selectedCol, cur.withType(tp));
                btnValueInput.setHint(hintForType(tp));
                refreshGridPreviewOnly();
                refreshTypeChips(tp);
                updateValueHintLabel(currentSelectedButton());
            });
            typeChipsRow.addView(chip, LayoutHelper.createLinear(
                    LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    0, 0, i == types.length - 1 ? 0 : 6, 0));
        }
    }

    private void updateValueHintLabel(ColgramPostButtonsModel.ButtonSpec btn) {
        if (btnValueHintView == null || btn == null) return;
        switch (btn.type) {
            case URL: {
                String norm = ColgramPostButtonsModel.normalizeButtonUrl(btn.value);
                boolean valid = ColgramPostButtonsModel.isValidButtonUrl(btn.value);
                btnValueHintView.setTextColor(valid || btn.value.trim().isEmpty() ? pal.textSecondary : pal.semanticCrimson);
                if (!btn.value.trim().isEmpty() && !norm.equals(btn.value.trim())) {
                    btnValueHintView.setText("→ " + norm);
                } else {
                    btnValueHintView.setText(ru
                            ? "Принимает https://, tg://, t.me/... или @username"
                            : "Accepts https://, tg://, t.me/... or @username");
                }
                break;
            }
            case WEB_APP: {
                boolean valid = ColgramPostButtonsModel.isValidWebAppUrl(btn.value);
                btnValueHintView.setTextColor(valid || btn.value.trim().isEmpty() ? pal.textSecondary : pal.semanticCrimson);
                btnValueHintView.setText(ru
                        ? "Mini App требует https:// ссылку"
                        : "Web App requires an https:// URL");
                break;
            }
            case COPY_TEXT: {
                int len = btn.value.length();
                btnValueHintView.setTextColor(len <= ColgramPostButtonsModel.MAX_COPY_TEXT_LENGTH ? pal.textSecondary : pal.semanticCrimson);
                btnValueHintView.setText(len + "/" + ColgramPostButtonsModel.MAX_COPY_TEXT_LENGTH
                        + (ru ? " символов" : " chars"));
                break;
            }
            case CALLBACK: {
                int bytes = btn.value.getBytes(StandardCharsets.UTF_8).length;
                btnValueHintView.setTextColor(bytes <= ColgramPostButtonsModel.MAX_CALLBACK_UTF8_BYTES ? pal.textSecondary : pal.semanticCrimson);
                btnValueHintView.setText(bytes + "/" + ColgramPostButtonsModel.MAX_CALLBACK_UTF8_BYTES
                        + (ru ? " байт UTF-8 (для webhook/бота)" : " UTF-8 bytes"));
                break;
            }
            case SWITCH_INLINE:
            case SWITCH_INLINE_CURRENT: {
                btnValueHintView.setTextColor(pal.textSecondary);
                btnValueHintView.setText(ru
                        ? "Inline-запрос для подстановки (можно оставить пустым)"
                        : "Inline query text (can be empty)");
                break;
            }
        }
    }

    private void refreshMediaSection() {
        if (mediaStatusLabel == null || mediaClearBtn == null) return;
        if (stagedMediaFile != null && stagedMediaFile.isFile()) {
            ColgramBotApiPayload.MediaKind kind =
                    ColgramBotApiPayload.detectMediaKind(stagedMediaName, stagedMediaMime);
            String sizeStr = AndroidUtilities.formatFileSize(stagedMediaFile.length());
            mediaStatusLabel.setText(mediaKindLabel(kind) + ": " + stagedMediaName + " (" + sizeStr + ")");
            mediaClearBtn.setVisibility(View.VISIBLE);
        } else {
            mediaStatusLabel.setText(ru ? "Медиа не прикреплено (текстовый пост)" : "No media attached (text post)");
            mediaClearBtn.setVisibility(View.GONE);
        }
    }

    private void refreshOptionsChips() {
        if (optionsChipsRow == null) return;
        optionsChipsRow.removeAllViews();
        addOptionChip(ru ? "Без звука" : "Silent", options.silent,
                () -> options = new ColgramPostButtonsModel.PostOptions(
                        !options.silent, options.disableWebPagePreview, options.protectContent,
                        options.showCaptionAboveMedia, options.hasSpoiler));
        addOptionChip(ru ? "Скрыть превью" : "No Preview", options.disableWebPagePreview,
                () -> options = new ColgramPostButtonsModel.PostOptions(
                        options.silent, !options.disableWebPagePreview, options.protectContent,
                        options.showCaptionAboveMedia, options.hasSpoiler));
        addOptionChip(ru ? "Защита контента" : "Protect", options.protectContent,
                () -> options = new ColgramPostButtonsModel.PostOptions(
                        options.silent, options.disableWebPagePreview, !options.protectContent,
                        options.showCaptionAboveMedia, options.hasSpoiler));
        addOptionChip(ru ? "Подпись сверху" : "Caption Above", options.showCaptionAboveMedia,
                () -> options = new ColgramPostButtonsModel.PostOptions(
                        options.silent, options.disableWebPagePreview, options.protectContent,
                        !options.showCaptionAboveMedia, options.hasSpoiler));
        addOptionChip(ru ? "Спойлер" : "Spoiler", options.hasSpoiler,
                () -> options = new ColgramPostButtonsModel.PostOptions(
                        options.silent, options.disableWebPagePreview, options.protectContent,
                        options.showCaptionAboveMedia, !options.hasSpoiler));
    }

    private void addOptionChip(String label, boolean enabled, Runnable toggle) {
        TextView chip = makeToggleChip(label);
        styleToggleChip(chip, enabled);
        chip.setOnClickListener(v -> {
            toggle.run();
            refreshOptionsChips();
        });
        optionsChipsRow.addView(chip, LayoutHelper.createLinear(
                LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
    }

    // --- Actions ---

    private void pasteTokenFromClipboard() {
        try {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                showSheetFeedback(ru ? "Буфер обмена пуст" : "Clipboard is empty", true);
                return;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return;
            CharSequence raw = clip.getItemAt(0).coerceToText(activity);
            String extracted = ColgramBotApiPayload.extractToken(raw == null ? "" : raw.toString());
            if (extracted.isEmpty()) {
                showSheetFeedback(
                        ru ? "Токен @BotFather не найден в буфере" : "No @BotFather token found in clipboard", true);
                return;
            }
            botTokenInput.setText(extracted);
            botTokenInput.setSelection(extracted.length());
            showSheetFeedback(
                    ru ? "Токен вставлен — нажмите «Проверить и сохранить»"
                            : "Token pasted — tap Verify & Save", false);
        } catch (Throwable t) {
            showSheetFeedback(ru ? "Ошибка буфера обмена" : "Clipboard error", true);
        }
    }

    private void verifyAndSaveBot() {
        verifyAndSaveBot(textOf(botTokenInput));
    }

    private void verifyAndSaveBot(String tokenOverride) {
        if (!busy.compareAndSet(false, true)) return;
        String rawToken = tokenOverride == null ? "" : tokenOverride.trim();
        setBusyUi(true, botVerifyBtn, ru ? "Проверка…" : "Checking…");
        Boolean isChannelHint = (chatActivity != null && chatActivity.getCurrentChat() != null)
                ? org.telegram.messenger.ChatObject.isChannel(chatActivity.getCurrentChat())
                : null;
        ColgramPostButtonsBridge.verifyAndSavePosterBot(
                ApplicationLoader.applicationContext,
                currentAccount,
                rawToken,
                dialogId,
                botScopePerChannel,
                isChannelHint,
                (ok, savedRecord, summary, err) -> {
                    busy.set(false);
                    setBusyUi(false, botVerifyBtn, ru ? "Проверить и сохранить" : "Verify & Save");
                    if (dismissed.get()) return;
                    if (ok) {
                        botTokenInput.setText("");
                        if (mode != MODE_GLOBAL_SETUP) {
                            botPanelExpanded = false;
                        }
                        refreshBotSection();
                        showSheetFeedback(
                                (ru ? "Бот подключён: " : "Bot verified: ") + summary, false);
                    } else {
                        showSheetFeedback(err, true);
                    }
                });
    }

    private void clearBotToken() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return;
        if (botScopePerChannel && dialogId != 0L) {
            ColgramPostButtonsStore.clearChannelBot(ctx, ownerUserId, dialogId);
            if (currentAccount == 0 && ownerUserId > 0L) {
                ColgramPostButtonsStore.clearChannelBot(ctx, 0L, dialogId);
            }
        } else {
            ColgramPostButtonsStore.clearGlobalBot(ctx, ownerUserId);
            if (currentAccount == 0 && ownerUserId > 0L) {
                ColgramPostButtonsStore.clearGlobalBot(ctx, 0L);
            }
        }
        refreshBotSection();
        showSheetFeedback(
                ru ? "Токен удалён из хранилища" : "Bot token removed", false);
    }

    private void promptSavePreset() {
        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(grid, false, ru);
        if (!vr.valid) {
            focusValidationError(vr);
            showSheetFeedback(vr.message, true);
            return;
        }
        ColgramUiKit.showInputSheet(
                activity,
                resourcesProvider,
                R.drawable.msg_list,
                ru ? "Сохранить пресет" : "Save Grid Preset",
                grid.summaryText(ru),
                ru ? "Название пресета" : "Preset name",
                "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
                false, false, true,
                ru ? "Сохранить" : "Save",
                name -> {
                    if (TextUtils.isEmpty(name) || name.trim().isEmpty()) return;
                    ColgramPostButtonsStore.saveUserPreset(ApplicationLoader.applicationContext, name.trim(), grid);
                    refreshPresetsRow();
                    showSheetFeedback(
                            ru ? "Пресет сохранён" : "Preset saved", false);
                },
                null, null);
    }

    private void promptMediaPicker() {
        if (chatActivity == null) return;
        CharSequence[] labels = new CharSequence[]{
                ru ? "Фото / GIF" : "Photo / GIF",
                ru ? "Видео" : "Video",
                ru ? "Документ / Аудио" : "File / Audio"
        };
        ColgramUiKit.showChoiceSheet(
                activity, resourcesProvider, R.drawable.msg_photos,
                ru ? "Медиа для поста" : "Attach Post Media",
                ru ? "Photo ≤ 10 МБ · Video/File ≤ 50 МБ" : "Photo ≤ 10 MB · Video/File ≤ 50 MB",
                labels, -1,
                idx -> {
                    String mime = idx == 0 ? "image/*" : (idx == 1 ? "video/*" : "*/*");
                    pendingMediaSheetRef = new WeakReference<>(this);
                    chatActivity.colgramLaunchPostMediaPicker(mime);
                });
    }

    private void syncComposerTextOnDraftSave() {
        if (chatActivity != null && chatActivity.chatActivityEnterView != null && postTextInput != null) {
            EditTextCaption targetField = chatActivity.chatActivityEnterView.getEditField();
            if (targetField == null) return;
            CharSequence edited = postTextInput.getTextToUse();
            if (richTextDiffers(edited, initialPostText)) {
                Paint.FontMetricsInt fm = targetField.getPaint() != null ? targetField.getPaint().getFontMetricsInt() : null;
                SpannableStringBuilder synced = cloneRichTextForTarget(edited, fm, true);
                chatActivity.chatActivityEnterView.setFieldText(synced);
                targetField.updateAnimatedEmoji(true);
            }
        }
    }

    private void saveDraftAndClose() {
        if (grid.isEmpty()) {
            ColgramPostButtonsBridge.clearDraft(currentAccount, dialogId);
            syncComposerTextOnDraftSave();
            if (chatActivity != null && chatActivity.chatActivityEnterView != null) {
                chatActivity.chatActivityEnterView.colgramUpdatePostButtonsBadge();
            }
            dismissQuietly();
            ColgramUiKit.showNotice(hostFragment,
                    ru ? "Кнопки сняты с черновика" : "Buttons detached from draft", false);
            return;
        }
        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(grid, false, ru);
        if (!vr.valid) {
            focusValidationError(vr);
            showSheetFeedback(vr.message, true);
            return;
        }
        if (deliveryMode == ColgramPostButtonsBridge.DeliveryMode.BOT_DM_FORWARD
                && grid.hasForwardIncompatibleButtons()) {
            showSheetFeedback(ru
                    ? "В ЛС и Избранном при пересылке сохраняются только URL и Inline кнопки. Нажмите «Оставить URL/Inline» выше."
                    : "PM/Saved forwarding only keeps URL and Inline buttons. Tap Keep URL/Inline above.", true);
            return;
        }
        String mediaPath = (stagedMediaFile != null && stagedMediaFile.isFile() && stagedMediaFile.length() > 0L)
                ? stagedMediaFile.getAbsolutePath() : "";
        ColgramPostButtonsBridge.setDraft(currentAccount, dialogId,
                new ColgramPostButtonsModel.DraftState(grid, options, mediaPath, stagedMediaName, stagedMediaMime));
        syncComposerTextOnDraftSave();
        if (chatActivity != null && chatActivity.chatActivityEnterView != null) {
            chatActivity.chatActivityEnterView.colgramUpdatePostButtonsBadge();
        }
        dismissQuietly();
        ColgramUiKit.showNotice(hostFragment,
                (ru ? "Кнопки прикреплены (" : "Buttons attached (") + grid.badgeText() + ")", false);
    }

    private void publishNow() {
        if (!busy.compareAndSet(false, true)) return;
        ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(grid, false, ru);
        if (!vr.valid) {
            busy.set(false);
            focusValidationError(vr);
            showSheetFeedback(vr.message, true);
            return;
        }
        if (deliveryMode == ColgramPostButtonsBridge.DeliveryMode.BOT_DM_FORWARD
                && grid.hasForwardIncompatibleButtons()) {
            busy.set(false);
            showSheetFeedback(ru
                    ? "В ЛС и Избранном при пересылке сохраняются только URL и Inline кнопки. Нажмите «Оставить URL/Inline» выше."
                    : "PM/Saved forwarding only keeps URL and Inline buttons. Tap Keep URL/Inline above.", true);
            return;
        }
        CharSequence rawRich = postTextInput != null ? postTextInput.getTextToUse() : "";
        Paint.FontMetricsInt richFm = (postTextInput != null && postTextInput.getPaint() != null)
                ? postTextInput.getPaint().getFontMetricsInt() : null;
        final SpannableStringBuilder richText = cloneRichTextForTarget(rawRich, richFm, false);
        final File uploadMedia = stagedMediaFile;
        if (uploadMedia != null) {
            ColgramPostButtonsBridge.markMediaUploadInFlight(uploadMedia);
        }
        setBusyUi(true, primaryCta, ru ? "Публикация…" : "Publishing…");
        ColgramPostButtonsBridge.publishPost(
                chatActivity,
                richText,
                uploadMedia,
                stagedMediaName,
                stagedMediaMime,
                grid,
                options,
                (success, notModified, needBotToken, message) -> {
                    busy.set(false);
                    if (uploadMedia != null) {
                        ColgramPostButtonsBridge.unmarkMediaUploadInFlight(uploadMedia);
                    }
                    setBusyUi(false, primaryCta, ru ? "Опубликовать пост" : "Publish Post");
                    if (dismissed.get()) {
                        if (uploadMedia != null && (success || !ColgramPostButtonsBridge.isFileReferencedByAnyDraft(uploadMedia))) {
                            deleteStagedFileQuietly(uploadMedia);
                        }
                        return;
                    }
                    if (success) {
                        ColgramPostButtonsBridge.clearDraft(currentAccount, dialogId);
                        stagedMediaFile = null;
                        if (chatActivity != null && chatActivity.chatActivityEnterView != null) {
                            EditTextCaption composerField = chatActivity.chatActivityEnterView.getEditField();
                            CharSequence curComposer = composerField != null ? composerField.getTextToUse() : "";
                            if (curComposer != null && curComposer.length() > 0
                                    && (MediaDataController.stringsEqual(curComposer, richText)
                                    || MediaDataController.stringsEqual(curComposer, initialPostText)
                                    || TextUtils.equals(AndroidUtilities.getTrimmedString(curComposer), AndroidUtilities.getTrimmedString(richText))
                                    || TextUtils.equals(AndroidUtilities.getTrimmedString(curComposer), AndroidUtilities.getTrimmedString(initialPostText)))) {
                                chatActivity.chatActivityEnterView.setFieldText("");
                            }
                            chatActivity.chatActivityEnterView.colgramUpdatePostButtonsBadge();
                        }
                        dismissQuietly();
                        ColgramUiKit.showNotice(hostFragment, message, false);
                    } else {
                        if (needBotToken) {
                            botPanelExpanded = true;
                            refreshBotSection();
                        }
                        showSheetFeedback(message, true);
                    }
                });
    }

    private void submitEditButtons(boolean clearing) {
        if (!busy.compareAndSet(false, true)) return;
        ColgramPostButtonsModel.Grid targetGrid = clearing ? ColgramPostButtonsModel.Grid.EMPTY : grid;
        if (!clearing) {
            ColgramPostButtonsModel.ValidationResult vr = ColgramPostButtonsModel.validate(targetGrid, false, ru);
            if (!vr.valid) {
                busy.set(false);
                focusValidationError(vr);
                showSheetFeedback(vr.message, true);
                return;
            }
        }
        TextView activeBtn = clearing ? secondaryCta : primaryCta;
        String origLabel = clearing
                ? (ru ? "Очистить кнопки" : "Clear Buttons")
                : (ru ? "Сохранить кнопки" : "Save Buttons");
        setBusyUi(true, activeBtn, ru ? "Сохранение…" : "Saving…");

        ColgramPostButtonsBridge.editExistingMessageButtons(
                chatActivity,
                editTargetMessage,
                targetGrid,
                (success, notModified, needBotToken, message) -> {
                    busy.set(false);
                    setBusyUi(false, activeBtn, origLabel);
                    if (dismissed.get()) return;
                    if (success) {
                        dismissQuietly();
                        ColgramUiKit.showNotice(hostFragment, message, false);
                    } else {
                        if (needBotToken) {
                            botPanelExpanded = true;
                            refreshBotSection();
                        }
                        showSheetFeedback(message, true);
                    }
                });
    }

    // --- Helpers ---

    private void showSheetFeedback(String message, boolean isError) {
        if (TextUtils.isEmpty(message)) return;
        MAIN_HANDLER.removeCallbacks(autoHideBannerTask);
        if (inlineStatusBanner != null) {
            int accent = isError ? pal.semanticCrimson : pal.semanticEmerald;
            inlineStatusBanner.setText(message);
            inlineStatusBanner.setTextColor(accent);
            inlineStatusBanner.setBackground(ColgramUiKit.makeRoundedBg(
                    ColgramUiKit.withAlpha(accent, pal.dark ? 0x28 : 0x16),
                    12f,
                    ColgramUiKit.withAlpha(accent, 0x55),
                    1f));
            inlineStatusBanner.setVisibility(View.VISIBLE);
            if (!isError) {
                MAIN_HANDLER.postDelayed(autoHideBannerTask, 4000L);
            }
        }
        ColgramUiKit.showNotice(hostFragment, message, isError);
    }

    private void clearSheetFeedback() {
        MAIN_HANDLER.removeCallbacks(autoHideBannerTask);
        if (inlineStatusBanner != null) {
            inlineStatusBanner.setVisibility(View.GONE);
        }
    }

    private void focusValidationError(ColgramPostButtonsModel.ValidationResult vr) {
        if (vr.errorRow >= 0 && vr.errorRow < grid.rowCount()) {
            selectedRow = vr.errorRow;
            if (vr.errorCol >= 0 && vr.errorCol < grid.rows.get(vr.errorRow).size()) {
                selectedCol = vr.errorCol;
            }
            refreshGridAndEditor();
        }
    }

    private void clampSelection() {
        if (grid.isEmpty()) {
            selectedRow = 0;
            selectedCol = 0;
            return;
        }
        if (selectedRow < 0) selectedRow = 0;
        if (selectedRow >= grid.rowCount()) selectedRow = grid.rowCount() - 1;
        int cols = grid.rows.get(selectedRow).size();
        if (selectedCol < 0) selectedCol = 0;
        if (selectedCol >= cols) selectedCol = cols - 1;
    }

    private ColgramPostButtonsModel.ButtonSpec currentSelectedButton() {
        return grid.getButton(selectedRow, selectedCol);
    }

    private void setBusyUi(boolean isBusy, TextView btn, String label) {
        if (btn == null) return;
        btn.setEnabled(!isBusy);
        btn.setAlpha(isBusy ? 0.68f : 1f);
        btn.setText(label);
    }

    private void dismissQuietly() {
        if (dismissed.compareAndSet(false, true)) {
            MAIN_HANDLER.removeCallbacks(autoHideBannerTask);
            if (postTextInput != null) {
                try {
                    postTextInput.hideActionMode();
                    postTextInput.closeCreationLinkDialog(true);
                } catch (Throwable ignored) {}
            }
            try {
                if (sheet != null && !sheet.isDismissed()) {
                    sheet.dismiss();
                }
            } catch (Throwable ignored) {}
            if (!busy.get() && !ColgramPostButtonsBridge.isFileReferencedByAnyDraft(stagedMediaFile)) {
                deleteStagedFileQuietly(stagedMediaFile);
            }
            stagedMediaFile = null;
        }
    }

    private static void deleteStagedFileQuietly(File f) {
        if (f == null) return;
        try {
            if (f.getParentFile() != null && "colgram_post_media".equals(f.getParentFile().getName())) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    private TextView makeToggleChip(String text) {
        TextView chip = ColgramUiKit.makePillChip(activity, text, pal.chipSurface, pal.textSecondary, pal.borderSubtle);
        chip.setPadding(dp(10), dp(6), dp(10), dp(6));
        return chip;
    }

    private void styleToggleChip(TextView chip, boolean selected) {
        if (chip == null) return;
        chip.setTextColor(selected ? pal.accentPrimary : pal.textSecondary);
        chip.setBackground(ColgramUiKit.makeRoundedBg(
                selected ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2B : 0x16) : pal.chipSurface,
                ColgramUiKit.PILL_RADIUS_DP,
                selected ? ColgramUiKit.withAlpha(pal.accentPrimary, 0x55) : pal.borderSubtle,
                1f));
    }

    private TextView makeSmallActionPill(String label, Runnable onClick) {
        TextView pill = ColgramUiKit.makePillChip(
                activity, label, pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        pill.setPadding(dp(9), dp(5), dp(9), dp(5));
        pill.setOnClickListener(v -> onClick.run());
        return pill;
    }

    private String styleLabel(ColgramPostButtonsModel.ButtonStyle st) {
        switch (st) {
            case PRIMARY: return ru ? "Синяя" : "Blue";
            case SUCCESS: return ru ? "Зелёная" : "Green";
            case DANGER:  return ru ? "Красная" : "Red";
            default:      return ru ? "Обычная" : "Default";
        }
    }

    private String typeLabel(ColgramPostButtonsModel.ButtonType t) {
        switch (t) {
            case URL: return "URL / TG";
            case COPY_TEXT: return ru ? "Копировать" : "Copy";
            case WEB_APP: return "Web App";
            case CALLBACK: return "Callback";
            case SWITCH_INLINE: return "Inline";
            case SWITCH_INLINE_CURRENT: return ru ? "В чате" : "Here";
        }
        return "URL";
    }

    private String typeGlyph(ColgramPostButtonsModel.ButtonType t) {
        switch (t) {
            case URL: return " [URL]";
            case COPY_TEXT: return " [Copy]";
            case WEB_APP: return " [App]";
            case CALLBACK: return " [CB]";
            case SWITCH_INLINE:
            case SWITCH_INLINE_CURRENT: return " [Inline]";
        }
        return "";
    }

    private String hintForType(ColgramPostButtonsModel.ButtonType t) {
        switch (t) {
            case URL: return "https://t.me/... / @username / tg://...";
            case COPY_TEXT: return ru ? "Текст, который скопируется по тапу" : "Text copied on tap";
            case WEB_APP: return "https://app.example.com";
            case CALLBACK: return "action_id (1..64 UTF-8 bytes)";
            case SWITCH_INLINE:
            case SWITCH_INLINE_CURRENT: return ru ? "Запрос (необяз.)" : "Inline query (optional)";
        }
        return "";
    }

    private String mediaKindLabel(ColgramBotApiPayload.MediaKind k) {
        if (k == null) return ru ? "Файл" : "File";
        switch (k) {
            case PHOTO: return ru ? "Фото" : "Photo";
            case VIDEO: return ru ? "Видео" : "Video";
            case ANIMATION: return "GIF";
            case AUDIO: return ru ? "Аудио" : "Audio";
            default: return ru ? "Файл" : "File";
        }
    }

    private void attachCloseEmojiOnFocus(View v) {
        if (v == null) return;
        v.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) {
                closeEmojiDrawer();
            }
        });
    }

    private TextView makeFormatPill(String label, Typeface typeface, int extraPaintFlags) {
        TextView pill = ColgramUiKit.makePillChip(
                activity, label, pal.chipSurface, pal.textPrimary, pal.borderSubtle);
        pill.setMinWidth(dp(32));
        pill.setMinHeight(dp(30));
        pill.setPadding(dp(9), dp(5), dp(9), dp(5));
        pill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        if (typeface != null) {
            pill.setTypeface(typeface);
        }
        if (extraPaintFlags != 0) {
            pill.setPaintFlags(pill.getPaintFlags() | extraPaintFlags);
        }
        return pill;
    }

    private void styleFormatPill(TextView pill, boolean active) {
        if (pill == null) return;
        pill.setTextColor(active ? pal.accentPrimary : pal.textPrimary);
        pill.setBackground(ColgramUiKit.makeRoundedBg(
                active ? ColgramUiKit.withAlpha(pal.accentPrimary, pal.dark ? 0x2F : 0x1A) : pal.chipSurface,
                ColgramUiKit.PILL_RADIUS_DP,
                active ? ColgramUiKit.withAlpha(pal.accentPrimary, 0x66) : pal.borderSubtle,
                1f));
    }

    private int[] resolvePostTextRange(Editable ed) {
        if (postTextInput == null || ed == null) {
            return new int[]{0, 0};
        }
        int len = ed.length();
        int start = postTextInput.getSelectionStart();
        int end = postTextInput.getSelectionEnd();
        if (start < 0 || end < 0) {
            start = lastPostSelStart;
            end = lastPostSelEnd;
        }
        start = Math.max(0, Math.min(start, len));
        end = Math.max(0, Math.min(end, len));
        if (start > end) {
            int tmp = start;
            start = end;
            end = tmp;
        }
        return new int[]{start, end};
    }

    private void togglePostStyle(int flag) {
        if (postTextInput == null) return;
        Editable ed = postTextInput.getText();
        int[] sel = resolvePostTextRange(ed);
        int start = sel[0];
        int end = sel[1];
        if (ed != null && start < end) {
            postTextInput.setSelection(start, end);
            postTextInput.setSelectionOverride(-1, -1);
            postTextInput.toggleStyleForSelection(flag);
        } else {
            if ((pendingTypingStyleFlags & flag) == 0) {
                if (flag == TextStyleSpan.FLAG_STYLE_MONO) {
                    pendingTypingStyleFlags = TextStyleSpan.FLAG_STYLE_MONO;
                } else {
                    pendingTypingStyleFlags &= ~TextStyleSpan.FLAG_STYLE_MONO;
                    pendingTypingStyleFlags |= flag;
                }
            } else {
                pendingTypingStyleFlags &= ~flag;
            }
        }
        updateFormattingToolbarState();
    }

    private static int[] expandToCurrentLine(Editable ed, int pos) {
        if (ed == null || ed.length() == 0) return new int[]{0, 0};
        int len = ed.length();
        int p = Math.max(0, Math.min(pos, len));
        int lineStart = p;
        while (lineStart > 0 && ed.charAt(lineStart - 1) != '\n') {
            lineStart--;
        }
        int lineEnd = p;
        while (lineEnd < len && ed.charAt(lineEnd) != '\n') {
            lineEnd++;
        }
        return new int[]{lineStart, lineEnd};
    }

    private static QuoteSpan.QuoteStyleSpan[] findIntersectingQuotes(Editable ed, int start, int end) {
        if (ed == null) return new QuoteSpan.QuoteStyleSpan[0];
        int[] checkRange = (start == end) ? expandToCurrentLine(ed, start) : new int[]{start, end};
        int rStart = checkRange[0];
        int rEnd = checkRange[1];
        if (rStart >= rEnd) {
            return ed.getSpans(start, end, QuoteSpan.QuoteStyleSpan.class);
        }
        QuoteSpan.QuoteStyleSpan[] all = ed.getSpans(rStart, rEnd, QuoteSpan.QuoteStyleSpan.class);
        if (all == null || all.length == 0) return new QuoteSpan.QuoteStyleSpan[0];
        java.util.ArrayList<QuoteSpan.QuoteStyleSpan> matches = new java.util.ArrayList<>(all.length);
        for (QuoteSpan.QuoteStyleSpan qs : all) {
            int ss = ed.getSpanStart(qs);
            int se = ed.getSpanEnd(qs);
            if (se > rStart && ss < rEnd) {
                matches.add(qs);
            }
        }
        return matches.toArray(new QuoteSpan.QuoteStyleSpan[0]);
    }

    private static void removeQuoteSpans(Editable ed, QuoteSpan.QuoteStyleSpan[] spans) {
        if (ed == null || spans == null) return;
        java.util.List<int[]> removedRanges = new java.util.ArrayList<>(spans.length);
        for (QuoteSpan.QuoteStyleSpan qs : spans) {
            if (qs == null) continue;
            int ss = ed.getSpanStart(qs);
            int se = ed.getSpanEnd(qs);
            if (ss >= 0 && se >= ss) {
                removedRanges.add(new int[]{ss, se});
            }
            ed.removeSpan(qs);
            if (qs.span != null) {
                int bs = ed.getSpanStart(qs.span);
                int be = ed.getSpanEnd(qs.span);
                if (bs >= 0 && be >= bs) {
                    removedRanges.add(new int[]{bs, be});
                }
                ed.removeSpan(qs.span);
                if (qs.span.collapsedSpan != null) {
                    ed.removeSpan(qs.span.collapsedSpan);
                }
            }
        }
        if (removedRanges.isEmpty()) return;
        QuoteSpan.QuoteButtonNewLineSpan[] hacks = ed.getSpans(0, ed.length(), QuoteSpan.QuoteButtonNewLineSpan.class);
        if (hacks != null) {
            for (int i = hacks.length - 1; i >= 0; i--) {
                int hs = ed.getSpanStart(hacks[i]);
                int he = ed.getSpanEnd(hacks[i]);
                boolean intersects = false;
                for (int r = 0; r < removedRanges.size(); r++) {
                    int[] range = removedRanges.get(r);
                    if (he > range[0] && hs <= range[1]) {
                        intersects = true;
                        break;
                    }
                }
                if (!intersects) continue;
                ed.removeSpan(hacks[i]);
                if (hs >= 0 && he > hs && he <= ed.length()) {
                    ed.delete(hs, he);
                }
            }
        }
    }

    private void handleQuoteToolbarTap() {
        if (postTextInput == null) return;
        Editable ed = postTextInput.getText();
        if (ed == null) return;
        int[] sel = resolvePostTextRange(ed);
        int start = sel[0];
        int end = sel[1];

        QuoteSpan.QuoteStyleSpan[] existing = findIntersectingQuotes(ed, start, end);
        if (existing.length > 0) {
            int qStart = ed.length();
            int qEnd = 0;
            boolean anyCollapsing = false;
            for (QuoteSpan.QuoteStyleSpan qs : existing) {
                int ss = ed.getSpanStart(qs);
                int se = ed.getSpanEnd(qs);
                if (ss >= 0 && ss < qStart) qStart = ss;
                if (se > qEnd) qEnd = se;
                if (qs.span != null && qs.span.isCollapsing) {
                    anyCollapsing = true;
                }
            }
            if (!anyCollapsing) {
                // Normal quote -> collapsible quote via makeSelectedQuote(true)
                int preLen = ed.length();
                removeQuoteSpans(ed, existing);
                int delta = preLen - ed.length();
                qEnd = Math.max(qStart, Math.min(ed.length(), qEnd - delta));
                while (qEnd > qStart && ed.charAt(qEnd - 1) == '\n') {
                    qEnd--;
                }
                if (qStart < qEnd) {
                    postTextInput.setSelection(qStart, qEnd);
                    postTextInput.setSelectionOverride(-1, -1);
                    postTextInput.makeSelectedQuote(true);
                } else {
                    postTextInput.invalidateQuotes(true);
                    postTextInput.invalidateEffects();
                }
            } else {
                // Collapsible quote -> clear quote
                removeQuoteSpans(ed, existing);
                postTextInput.invalidateQuotes(true);
                postTextInput.invalidateEffects();
            }
            updateFormattingToolbarState();
            return;
        }

        int[] target = (start < end) ? new int[]{start, end} : expandToCurrentLine(ed, start);
        if (target[0] >= target[1]) {
            showSheetFeedback(ru ? "Введите текст или выделите строку для цитаты" : "Enter or select text to quote", false);
            return;
        }
        postTextInput.setSelection(target[0], target[1]);
        postTextInput.setSelectionOverride(-1, -1);
        postTextInput.makeSelectedQuote(false);
        updateFormattingToolbarState();
    }

    private void handleQuoteToolbarLongPress() {
        if (postTextInput == null) return;
        Editable ed = postTextInput.getText();
        if (ed == null) return;
        int[] sel = resolvePostTextRange(ed);
        int start = sel[0];
        int end = sel[1];

        QuoteSpan.QuoteStyleSpan[] existing = findIntersectingQuotes(ed, start, end);
        int targetStart;
        int targetEnd;
        if (existing.length > 0) {
            targetStart = ed.length();
            targetEnd = 0;
            for (QuoteSpan.QuoteStyleSpan qs : existing) {
                int ss = ed.getSpanStart(qs);
                int se = ed.getSpanEnd(qs);
                if (ss >= 0 && ss < targetStart) targetStart = ss;
                if (se > targetEnd) targetEnd = se;
            }
            int preLen = ed.length();
            removeQuoteSpans(ed, existing);
            int delta = preLen - ed.length();
            targetEnd = Math.max(targetStart, Math.min(ed.length(), targetEnd - delta));
            while (targetEnd > targetStart && ed.charAt(targetEnd - 1) == '\n') {
                targetEnd--;
            }
        } else {
            int[] target = (start < end) ? new int[]{start, end} : expandToCurrentLine(ed, start);
            targetStart = target[0];
            targetEnd = target[1];
        }
        if (targetStart >= targetEnd) {
            showSheetFeedback(ru ? "Введите текст или выделите строку для цитаты" : "Enter or select text to quote", false);
            return;
        }
        postTextInput.setSelection(targetStart, targetEnd);
        postTextInput.setSelectionOverride(-1, -1);
        postTextInput.makeSelectedQuote(true);
        updateFormattingToolbarState();
    }

    private void handleLinkToolbarTap() {
        if (postTextInput == null) return;
        Editable ed = postTextInput.getText();
        if (ed == null) return;
        int[] sel = resolvePostTextRange(ed);
        int start = sel[0];
        int end = sel[1];
        if (start < end) {
            postTextInput.setSelection(start, end);
            postTextInput.setSelectionOverride(-1, -1);
            postTextInput.makeSelectedUrl(this::updateFormattingToolbarState);
            return;
        }
        final int insertPos = start;
        postTextInput.showInputDialog(
                LocaleController.getString(R.string.CreateLink),
                LocaleController.getString(R.string.URL),
                "https://",
                true,
                url -> {
                    if (dismissed.get() || postTextInput == null) return;
                    String clean = url == null ? "" : url.trim();
                    if (clean.isEmpty() || "http://".equalsIgnoreCase(clean) || "https://".equalsIgnoreCase(clean)) {
                        return;
                    }
                    String normalized = ColgramPostButtonsModel.normalizeButtonUrl(clean);
                    String targetUrl = !TextUtils.isEmpty(normalized) ? normalized : clean;
                    Editable curEd = postTextInput.getText();
                    if (curEd == null) return;
                    int pos = Math.max(0, Math.min(insertPos, curEd.length()));
                    SpannableString linked = new SpannableString(clean);
                    linked.setSpan(new URLSpanReplacement(targetUrl), 0, linked.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    curEd.insert(pos, linked);
                    int nextPos = pos + linked.length();
                    postTextInput.setSelection(nextPos, nextPos);
                    lastPostSelStart = nextPos;
                    lastPostSelEnd = nextPos;
                    updateFormattingToolbarState();
                });
    }

    private void handleClearFormattingTap() {
        pendingTypingStyleFlags = 0;
        if (postTextInput == null) return;
        Editable ed = postTextInput.getText();
        int[] sel = resolvePostTextRange(ed);
        int start = sel[0];
        int end = sel[1];
        if (ed != null && start < end) {
            postTextInput.setSelection(start, end);
            postTextInput.setSelectionOverride(-1, -1);
            postTextInput.makeSelectedRegular();
            URLSpanReplacement[] urlSpans = ed.getSpans(start, end, URLSpanReplacement.class);
            if (urlSpans != null) {
                for (URLSpanReplacement us : urlSpans) {
                    if (us == null) continue;
                    int ss = ed.getSpanStart(us);
                    int se = ed.getSpanEnd(us);
                    ed.removeSpan(us);
                    if (ss >= 0 && ss < start) {
                        ed.setSpan(new URLSpanReplacement(us.getURL(), us.getTextStyleRun()), ss, start, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    if (se > end && se <= ed.length()) {
                        ed.setSpan(new URLSpanReplacement(us.getURL(), us.getTextStyleRun()), end, se, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                }
            }
        }
        updateFormattingToolbarState();
    }

    private void updateFormattingToolbarState() {
        boolean emojiOpenForPost = emojiTarget == EMOJI_TARGET_POST_TEXT
                && emojiDrawerContainer != null
                && emojiDrawerContainer.getVisibility() == View.VISIBLE;
        if (fmtEmojiBtn != null) {
            fmtEmojiBtn.setText(emojiOpenForPost ? (ru ? "Клавиатура" : "Keyboard") : (ru ? "Эмодзи" : "Emoji"));
            styleFormatPill(fmtEmojiBtn, emojiOpenForPost);
        }
        if (postTextInput == null) return;
        Editable ed = postTextInput.getText();
        int[] sel = resolvePostTextRange(ed);
        int start = sel[0];
        int end = sel[1];
        int activeFlags = (start < end) ? postTextInput.getCurrentStyle(start, end) : pendingTypingStyleFlags;
        styleFormatPill(fmtBoldBtn, (activeFlags & TextStyleSpan.FLAG_STYLE_BOLD) != 0);
        styleFormatPill(fmtItalicBtn, (activeFlags & TextStyleSpan.FLAG_STYLE_ITALIC) != 0);
        styleFormatPill(fmtUnderlineBtn, (activeFlags & TextStyleSpan.FLAG_STYLE_UNDERLINE) != 0);
        styleFormatPill(fmtStrikeBtn, (activeFlags & TextStyleSpan.FLAG_STYLE_STRIKE) != 0);
        styleFormatPill(fmtMonoBtn, (activeFlags & TextStyleSpan.FLAG_STYLE_MONO) != 0);
        styleFormatPill(fmtSpoilerBtn, (activeFlags & TextStyleSpan.FLAG_STYLE_SPOILER) != 0);

        boolean quoteActive = findIntersectingQuotes(ed, start, end).length > 0;
        styleFormatPill(fmtQuoteBtn, quoteActive);

        boolean linkActive = false;
        if (ed != null) {
            URLSpanReplacement[] urls = ed.getSpans(start, end, URLSpanReplacement.class);
            if (urls != null) {
                for (URLSpanReplacement u : urls) {
                    int ss = ed.getSpanStart(u);
                    int se = ed.getSpanEnd(u);
                    if (start == end ? (ss <= start && start <= se) : (se > start && ss < end)) {
                        linkActive = true;
                        break;
                    }
                }
            }
        }
        styleFormatPill(fmtLinkBtn, linkActive);
        styleFormatPill(fmtClearBtn, false);
    }

    private void ensureEmojiViewCreated() {
        if (emojiView != null && emojiView.currentAccount != currentAccount) {
            detachEmojiViewObservers(emojiView);
            if (emojiDrawerContainer != null) {
                emojiDrawerContainer.removeView(emojiView);
            }
            try {
                emojiView.onDestroy();
            } catch (Throwable ignored) {}
            emojiView = null;
        }
        if (emojiView != null || emojiDrawerContainer == null) {
            return;
        }
        TLRPC.ChatFull chatFull = chatActivity != null ? chatActivity.getCurrentChatInfo() : null;
        emojiView = new EmojiView(
                hostFragment,
                true,
                false,
                false,
                activity,
                false,
                chatFull,
                null,
                true,
                resourcesProvider,
                false);
        emojiView.allowEmojisForNonPremium(true);
        emojiView.forceHideSettingsButton();
        emojiView.setAllow(true, false, false, false);
        emojiView.emojiCacheType = AnimatedEmojiDrawable.getCacheTypeForEnterView();
        emojiView.setVisibility(View.GONE);
        emojiView.didReceivedNotification(
                NotificationCenter.stickersDidLoad,
                currentAccount,
                MediaDataController.TYPE_EMOJIPACKS,
                Boolean.TRUE);
        MediaDataController.getInstance(currentAccount).checkStickers(MediaDataController.TYPE_EMOJIPACKS);
        emojiView.setDelegate(createEmojiViewDelegate());

        emojiDrawerContainer.removeAllViews();
        emojiDrawerContainer.addView(emojiView,
                LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    private EmojiView.EmojiViewDelegate createEmojiViewDelegate() {
        return new EmojiView.EmojiViewDelegate() {
            @Override
            public boolean isUserSelf() {
                return dialogId > 0L
                        && dialogId == org.telegram.messenger.UserConfig.getInstance(currentAccount).getClientUserId();
            }

            @Override
            public boolean onBackspace() {
                if (emojiTarget == EMOJI_TARGET_BUTTON_ICON) {
                    if (btnIconInput != null && btnIconInput.length() > 0) {
                        clearSelectedButtonIcon();
                        return true;
                    }
                    return false;
                }
                if (postTextInput == null || postTextInput.length() == 0) {
                    return false;
                }
                postTextInput.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
                return true;
            }

            @Override
            public void onEmojiSelected(String symbol) {
                if (dismissed.get() || TextUtils.isEmpty(symbol)) return;
                if (emojiTarget == EMOJI_TARGET_BUTTON_ICON) {
                    showSheetFeedback(ru
                            ? "Для иконки кнопки выберите анимированный эмодзи из списка ниже"
                            : "Select a custom animated emoji for the button icon", false);
                    if (emojiView != null) {
                        emojiView.scrollEmojisToAnimated();
                    }
                    return;
                }
                if (postTextInput == null) return;
                Editable ed = postTextInput.getText();
                if (ed == null) return;
                int[] sel = resolvePostTextRange(ed);
                int start = sel[0];
                int end = sel[1];
                Paint.FontMetricsInt fm = postTextInput.getPaint() != null
                        ? postTextInput.getPaint().getFontMetricsInt() : null;
                CharSequence replaced = Emoji.replaceEmoji(symbol, fm, false, null);
                if (replaced == null) {
                    replaced = symbol;
                }
                ed.replace(start, end, replaced);
                int nextPos = start + replaced.length();
                postTextInput.setSelection(nextPos, nextPos);
                lastPostSelStart = nextPos;
                lastPostSelEnd = nextPos;
                updateFormattingToolbarState();
            }

            @Override
            public void onCustomEmojiSelected(long documentId, TLRPC.Document document, String emoticon, boolean isRecent) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (dismissed.get()) return;
                    long docId = document != null ? document.id : documentId;
                    if (emojiTarget == EMOJI_TARGET_BUTTON_ICON) {
                        if (docId <= 0L) return;
                        String idStr = Long.toString(docId);
                        if (btnIconInput != null) {
                            suppressEditorWatchers = true;
                            try {
                                btnIconInput.setText(idStr);
                                btnIconInput.setSelection(idStr.length());
                            } finally {
                                suppressEditorWatchers = false;
                            }
                        }
                        ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
                        if (cur != null) {
                            grid = grid.updateButton(selectedRow, selectedCol, cur.withIconCustomEmojiId(docId));
                            refreshGridPreviewOnly();
                        }
                        refreshButtonIconPreview(docId, document);
                        closeEmojiDrawer();
                        return;
                    }
                    if (postTextInput == null || docId == 0L) return;
                    Editable ed = postTextInput.getText();
                    if (ed == null) return;
                    int[] sel = resolvePostTextRange(ed);
                    int start = sel[0];
                    int end = sel[1];
                    Paint.FontMetricsInt fm = postTextInput.getPaint() != null
                            ? postTextInput.getPaint().getFontMetricsInt() : null;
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
                    ed.replace(start, end, emoji);
                    int nextPos = start + emoji.length();
                    postTextInput.setSelection(nextPos, nextPos);
                    lastPostSelStart = nextPos;
                    lastPostSelEnd = nextPos;
                    postTextInput.updateAnimatedEmoji(true);
                    updateFormattingToolbarState();
                });
            }

            @Override
            public void onAnimatedEmojiUnlockClick() {
                showSheetFeedback(ru
                        ? "Эмодзи-паки доступны через Bot API и в предпросмотре"
                        : "Custom emojis are available in preview and Bot API", false);
            }
        };
    }

    private void openEmojiDrawer(int target) {
        if (dismissed.get() || emojiDrawerContainer == null) return;
        emojiTarget = target;
        ensureEmojiViewCreated();
        View focused = sheet != null ? sheet.getCurrentFocus() : null;
        if (focused != null) {
            AndroidUtilities.hideKeyboard(focused);
        } else if (postTextInput != null) {
            AndroidUtilities.hideKeyboard(postTextInput);
        }
        emojiDrawerContainer.setVisibility(View.VISIBLE);
        if (emojiView != null) {
            emojiView.setVisibility(View.VISIBLE);
            emojiView.setShowing(true);
            emojiView.onOpen(true, false);
            if (target == EMOJI_TARGET_BUTTON_ICON) {
                emojiView.post(emojiView::scrollEmojisToAnimated);
            }
        }
        if (bodyScrollView != null) {
            bodyScrollView.requestLayout();
            bodyScrollView.post(() -> {
                if (dismissed.get() || bodyScrollView == null) return;
                if (target == EMOJI_TARGET_BUTTON_ICON && editorCard != null) {
                    int y = editorCard.getTop();
                    if (btnIconRow != null) {
                        y = Math.max(0, editorCard.getTop() + btnIconRow.getTop() - dp(12));
                    }
                    bodyScrollView.smoothScrollTo(0, y);
                } else if (composerCardView != null) {
                    bodyScrollView.smoothScrollTo(0, Math.max(0, composerCardView.getTop() - dp(6)));
                }
            });
        }
        updateFormattingToolbarState();
    }

    private boolean closeEmojiDrawer() {
        boolean wasOpen = (emojiDrawerContainer != null && emojiDrawerContainer.getVisibility() == View.VISIBLE)
                || emojiTarget != EMOJI_TARGET_NONE;
        emojiTarget = EMOJI_TARGET_NONE;
        if (emojiDrawerContainer != null) {
            emojiDrawerContainer.setVisibility(View.GONE);
        }
        if (emojiView != null) {
            emojiView.setVisibility(View.GONE);
            emojiView.setShowing(false);
        }
        if (bodyScrollView != null) {
            bodyScrollView.requestLayout();
        }
        updateFormattingToolbarState();
        return wasOpen;
    }

    private void detachEmojiViewObservers(EmojiView ev) {
        if (ev == null) return;
        try {
            NotificationCenter nc = NotificationCenter.getInstance(currentAccount);
            if (nc != null) {
                nc.removeObserver(ev, NotificationCenter.stickersDidLoad);
                nc.removeObserver(ev, NotificationCenter.recentDocumentsDidLoad);
                nc.removeObserver(ev, NotificationCenter.groupStickersDidLoad);
            }
        } catch (Throwable ignored) {}
    }

    private void refreshButtonIconPreview(long docId, TLRPC.Document document) {
        if (btnIconPreviewView == null || btnIconPreviewDrawable == null) return;
        if (docId > 0L) {
            if (document != null) {
                btnIconPreviewDrawable.set(document, false);
            } else {
                btnIconPreviewDrawable.set(docId, false);
            }
            if (btnIconPreviewView.isAttachedToWindow()) {
                btnIconPreviewDrawable.attach();
            }
            btnIconPreviewView.setVisibility(View.VISIBLE);
            btnIconPreviewView.invalidate();
            if (btnIconClearBtn != null) {
                btnIconClearBtn.setVisibility(View.VISIBLE);
            }
        } else {
            btnIconPreviewDrawable.set((Drawable) null, false);
            btnIconPreviewDrawable.detach();
            btnIconPreviewView.setVisibility(View.GONE);
            if (btnIconClearBtn != null) {
                btnIconClearBtn.setVisibility(View.GONE);
            }
        }
    }

    private void clearSelectedButtonIcon() {
        if (btnIconInput != null) {
            suppressEditorWatchers = true;
            try {
                btnIconInput.setText("");
            } finally {
                suppressEditorWatchers = false;
            }
        }
        ColgramPostButtonsModel.ButtonSpec cur = currentSelectedButton();
        if (cur != null) {
            grid = grid.updateButton(selectedRow, selectedCol, cur.withIconCustomEmojiId(0L));
            refreshGridPreviewOnly();
        }
        refreshButtonIconPreview(0L, null);
    }

    private static SpannableStringBuilder cloneRichTextForTarget(
            CharSequence source, Paint.FontMetricsInt fm, boolean normalizeQuotes) {
        CharSequence stripped = QuoteSpan.stripNewlineHacks(source);
        if (stripped == null || stripped.length() == 0) {
            return new SpannableStringBuilder();
        }
        CharSequence cloned = AnimatedEmojiSpan.cloneSpans(
                stripped, AnimatedEmojiDrawable.getCacheTypeForEnterView(), fm);
        SpannableStringBuilder ssb = new SpannableStringBuilder(cloned != null ? cloned : "");
        Emoji.EmojiSpan[] oldEmoji = ssb.getSpans(0, ssb.length(), Emoji.EmojiSpan.class);
        if (oldEmoji != null) {
            for (int i = 0; i < oldEmoji.length; i++) {
                ssb.removeSpan(oldEmoji[i]);
            }
        }
        Emoji.replaceEmoji(ssb, fm, false, null);
        if (normalizeQuotes) {
            QuoteSpan.normalizeQuotes((Editable) ssb);
        }
        return ssb;
    }

    private static boolean richTextDiffers(CharSequence a, CharSequence b) {
        if (!MediaDataController.stringsEqual(a, b)) {
            return true;
        }
        return quoteCollapsedStateDiffers(a, b);
    }

    private static boolean quoteCollapsedStateDiffers(CharSequence a, CharSequence b) {
        if (!(a instanceof Spanned) && !(b instanceof Spanned)) {
            return false;
        }
        QuoteSpan.QuoteStyleSpan[] qa = (a instanceof Spanned)
                ? ((Spanned) a).getSpans(0, a.length(), QuoteSpan.QuoteStyleSpan.class)
                : new QuoteSpan.QuoteStyleSpan[0];
        QuoteSpan.QuoteStyleSpan[] qb = (b instanceof Spanned)
                ? ((Spanned) b).getSpans(0, b.length(), QuoteSpan.QuoteStyleSpan.class)
                : new QuoteSpan.QuoteStyleSpan[0];
        int la = qa != null ? qa.length : 0;
        int lb = qb != null ? qb.length : 0;
        if (la != lb) return true;
        for (int i = 0; i < la; i++) {
            boolean ca = qa[i].span != null && qa[i].span.isCollapsing;
            boolean cb = qb[i].span != null && qb[i].span.isCollapsing;
            if (ca != cb) return true;
        }
        return false;
    }

    private static String textOf(EditTextBoldCursor et) {
        if (et == null || et.getText() == null) return "";
        return et.getText().toString();
    }

    private static long parseIconId(String raw) {
        if (raw == null || raw.trim().isEmpty()) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    private static final class SimpleWatcher implements TextWatcher {
        private final Runnable onChanged;

        SimpleWatcher(Runnable onChanged) {
            this.onChanged = onChanged;
        }

        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        @Override public void afterTextChanged(Editable s) {
            if (onChanged != null) onChanged.run();
        }
    }
}
