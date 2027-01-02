package org.telegram.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.EditorInfo;
import android.webkit.MimeTypeMap;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.core.view.ContentInfoCompat;
import androidx.core.view.ViewCompat;
import androidx.exifinterface.media.ExifInterface;

import org.colgram.core.ColgramAiAgentTools;
import org.colgram.core.ColgramAiChatStore;
import org.colgram.core.ColgramAiConfig;
import org.colgram.core.ColgramAiContextEngine;
import org.colgram.core.ColgramAiEngine;
import org.colgram.core.ColgramAiModelManager;
import org.colgram.core.ColgramAiModels;
import org.colgram.core.ColgramAiVisionProcessor;
import org.colgram.core.ColgramAiWebSearch;
import org.colgram.core.ColgramKolitiVoice;
import org.colgram.core.ColgramStorageSandbox;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Flagship Adaptive Chat Sheet for Koliti AI:
 * - Unified Light / Dark / Cyber palette via ColgramAeroStyler.Palette
 * - Scroll-proof viewport + keyboard-safe onMeasure + IME_ACTION_SEND
 * - Animated TypingWaveView during inference + async off-thread media thumbnails
 * - Borderless horizontally scrollable action pills (zero narrow-screen clipping)
 */
public final class ColgramAiSheet {

    private static final ExecutorService MEDIA_THUMB_EXEC = createMediaThumbExecutor();

    private static ExecutorService createMediaThumbExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2,
                2,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "koliti-media-thumb");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static final int MAX_ATTACHMENTS = 4;
    private static final long MAX_IMAGE_ATTACH_BYTES = 50L * 1024L * 1024L;
    private static final long MAX_DOC_ATTACH_BYTES = 25L * 1024L * 1024L;
    private static final long MAX_VIDEO_ATTACH_BYTES = 250L * 1024L * 1024L;
    private static final long MEDIA_STATFS_HEADROOM_BYTES = 16L * 1024L * 1024L;
    private static final AtomicInteger ATTACH_SEQ = new AtomicInteger(1);
    private static final int ACCENT_CRIMSON = 0xFFE11D48;
    private static final int ACCENT_CORAL = 0xFFF43F5E;
    private static final int ACCENT_AMBER = 0xFFF59E0B;
    private static final int ACCENT_EMERALD = 0xFF10B981;

    private final ColgramAeroStyler.Palette pal;
    private final boolean isDark;
    private final int cBgTop;
    private final int cBgBottom;
    private final int cCard;
    private final int cCardElevated;
    private final int cInputBg;
    private final int cChipBg;
    private final int cBorder;
    private final int cTextPrimary;
    private final int cTextSecondary;
    private final int cCodeBg;
    private final int cCodeFg;
    private final int cMathBg;
    private final int cMathFg;
    private final int cIconMuted;
    private final int cAccent;

    private final BaseFragment parentFragment;
    private final ChatActivity chatActivity;
    private final ColgramAiOrbView orbView;
    private final BottomSheet sheet;

    private final LinearLayout messagesContainer;
    private final ScrollView scrollView;
    private final EditTextBoldCursor promptInput;
    private final TextView sessionTitleView;
    private final TextView statusLine;
    private final TextView contextPill;
    private final TextView voiceOverPill;
    private final TextView infoPill;
    private String lastFooterTelemetry = "";
    private final View liveDot;
    private final HorizontalScrollView attachmentStripScroll;
    private final LinearLayout attachmentStripContainer;
    private final ImageView micButton;
    private final ImageView sendButton;
    private final LinearLayout coreInstallBanner;
    private final TextView coreInstallText;
    private final TextView coreInstallAction;
    private final ProgressBar coreInstallProgress;

    private ValueAnimator dotPulseAnimator;
    private ValueAnimator thinkingPulseAnimator;
    private boolean busyGenerating = false;
    private long activeRequestSeq = 0L;
    private long lastSendClickElapsedMs = 0L;
    private boolean activeRequestHasTokens = false;
    private View pendingUserBubbleView;
    private String pendingUserBubbleText = "";
    private View pendingAssistantCardView;
    private boolean allowHandleSwipeDismiss = false;
    private boolean attachActiveChatContext;
    private final List<String> attachedPaths = new java.util.concurrent.CopyOnWriteArrayList<>();
    private int loadingAttachmentCount = 0;
    private ColgramAiChatStore.ChatSession activeSession;
    private View emptyStateView;
    private SpeechRecognizer speechRecognizer;
    private boolean listeningSpeech = false;
    private boolean recordingVoiceNote = false;
    private long voiceRecordStartMs = 0L;
    private String detectedUserLang = "ru";
    private static final int HISTORY_PAGE_SIZE = 40;
    private static final long STREAM_UI_THROTTLE_MS = 72L;

    private static android.util.LruCache<String, Bitmap> createMediaThumbCache() {
        int maxKb = Math.min(8 * 1024, Math.max(2 * 1024, (int) (Runtime.getRuntime().maxMemory() / 1024L / 16L)));
        return new android.util.LruCache<String, Bitmap>(maxKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                if (value == null || value.isRecycled()) return 1;
                int bytes = Build.VERSION.SDK_INT >= 19 ? value.getAllocationByteCount() : value.getByteCount();
                return Math.max(1, bytes / 1024);
            }
        };
    }

    private static void dismissTrackedDialog(java.lang.ref.WeakReference<? extends Dialog> ref) {
        if (ref == null) return;
        Dialog d = ref.get();
        ref.clear();
        if (d != null) {
            try {
                if (d.isShowing()) d.dismiss();
            } catch (Throwable ignored) {}
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean cleanedUp = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final android.util.LruCache<String, Bitmap> mediaThumbCache = createMediaThumbCache();
    private int renderedHistoryWindow = HISTORY_PAGE_SIZE;
    private String lastRenderedSessionId = "";
    private boolean sessionLoaded = false;
    private java.lang.ref.WeakReference<Dialog> activeLightboxRef = new java.lang.ref.WeakReference<>(null);
    private java.lang.ref.WeakReference<BottomSheet> activeHistorySheetRef = new java.lang.ref.WeakReference<>(null);
    private java.lang.ref.WeakReference<BottomSheet> activeInfoSheetRef = new java.lang.ref.WeakReference<>(null);
    private Runnable pendingWelcomeRunnable;
    private boolean embeddedUnpackRequested = false;
    private final ColgramAiModelManager.DownloadObserver downloadObserver;
    private ColgramAiEngine.GenerationObserver liveGenerationObserver;
    private Runnable liveStreamFlushRunnable;
    private View activeLiveBannerView;
    private static java.lang.ref.WeakReference<ColgramAiSheet> activeSheetRef = new java.lang.ref.WeakReference<>(null);

    private static ColgramAiSheet prepareShow(String targetSessionId, boolean reuseIfSameSession) {
        ColgramAiSheet prev = activeSheetRef.get();
        if (prev != null && !prev.cleanedUp.get() && prev.sheet != null && prev.sheet.isShowing()) {
            if (reuseIfSameSession && targetSessionId != null && !targetSessionId.isEmpty()
                    && prev.activeSession != null && targetSessionId.equals(prev.activeSession.id)) {
                return prev;
            }
            try {
                prev.sheet.dismiss();
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Activity resolveValidActivity(BaseFragment parentFragment) {
        Activity act = (parentFragment != null && parentFragment.getParentActivity() != null)
                ? parentFragment.getParentActivity()
                : LaunchActivity.instance;
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return null;
        }
        return act;
    }

    public static ColgramAiSheet show(BaseFragment parentFragment, ChatActivity chatActivity, ColgramAiOrbView orbView) {
        if (resolveValidActivity(parentFragment) == null) return null;
        ColgramAiSheet reused = prepareShow(null, false);
        if (reused != null) return reused;
        return new ColgramAiSheet(parentFragment, chatActivity, orbView, null, null, null, null, false, null);
    }

    public static ColgramAiSheet showForSession(
            BaseFragment parentFragment,
            ChatActivity chatActivity,
            ColgramAiOrbView orbView,
            String targetSessionId
    ) {
        if (resolveValidActivity(parentFragment) == null) return null;
        String sid = (targetSessionId != null && !targetSessionId.trim().isEmpty()) ? targetSessionId.trim() : null;
        ColgramAiSheet reused = prepareShow(sid, true);
        if (reused != null) return reused;
        return new ColgramAiSheet(parentFragment, chatActivity, orbView, null, null, null, null, sid != null, sid);
    }

    public static ColgramAiSheet showWithQuickPrompt(
            BaseFragment parentFragment,
            ChatActivity chatActivity,
            ColgramAiOrbView orbView,
            String autoPrompt
    ) {
        if (resolveValidActivity(parentFragment) == null) return null;
        prepareShow(null, false);
        return new ColgramAiSheet(parentFragment, chatActivity, orbView, autoPrompt, null, null, null, false, null);
    }

    public static ColgramAiSheet showWithAttachment(
            BaseFragment parentFragment,
            ChatActivity chatActivity,
            ColgramAiOrbView orbView,
            String filePath,
            String displayName,
            String prefillPrompt
    ) {
        List<String> paths = (filePath != null && !filePath.trim().isEmpty())
                ? Collections.singletonList(filePath.trim()) : null;
        List<String> names = (displayName != null && !displayName.trim().isEmpty())
                ? Collections.singletonList(displayName.trim()) : null;
        return showWithAttachment(parentFragment, chatActivity, orbView, paths, names, prefillPrompt);
    }

    public static ColgramAiSheet showWithAttachment(
            BaseFragment parentFragment,
            ChatActivity chatActivity,
            ColgramAiOrbView orbView,
            List<String> filePaths,
            List<String> displayNames,
            String prefillPrompt
    ) {
        if (resolveValidActivity(parentFragment) == null) return null;
        prepareShow(null, false);
        return new ColgramAiSheet(parentFragment, chatActivity, orbView, null, filePaths, displayNames, prefillPrompt, true, null);
    }

    public static boolean handleActivityResult(Activity act, int requestCode, int resultCode, Intent data) {
        if (requestCode == ColgramAiActivity.REQ_VOICE_RECOGNIZE) {
            ColgramAiSheet pending = ColgramAiActivity.pendingSheetForVoice;
            ColgramAiActivity.pendingSheetForVoice = null;
            if (resultCode == Activity.RESULT_OK && data != null && pending != null && !pending.cleanedUp.get()) {
                ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (matches != null && !matches.isEmpty() && !TextUtils.isEmpty(matches.get(0))) {
                    pending.onVoiceRecognizedResult(matches.get(0));
                }
            }
            return true;
        }
        if (requestCode == ColgramAiActivity.REQ_CAPTURE_CAMERA_FROM_SHEET) {
            ColgramAiSheet pending = ColgramAiActivity.pendingSheetForMedia;
            ColgramAiActivity.pendingSheetForMedia = null;
            String camPath = ColgramAiActivity.pendingCameraOutputPath;
            ColgramAiActivity.pendingCameraOutputPath = null;
            if (resultCode == Activity.RESULT_OK && pending != null && !pending.cleanedUp.get() && act != null) {
                File camFile = camPath != null ? new File(camPath) : null;
                if (camFile != null && camFile.isFile() && camFile.length() > 0L) {
                    pending.attachReadyPathOnUi(camFile.getAbsolutePath());
                } else if (data != null && data.getData() != null) {
                    pending.attachExternalMediaUrisSyncStaged(act, Collections.singletonList(data.getData()), data.getFlags());
                } else if (data != null && data.getExtras() != null && data.getExtras().get("data") instanceof Bitmap) {
                    Bitmap thumbBmp = (Bitmap) data.getExtras().get("data");
                    pending.saveCameraBitmapFallback(act, thumbBmp);
                } else if (camFile != null && camFile.exists() && camFile.length() == 0L) {
                    //noinspection ResultOfMethodCallIgnored
                    camFile.delete();
                }
            } else if (camPath != null) {
                File camFile = new File(camPath);
                if (camFile.exists() && camFile.length() == 0L) {
                    //noinspection ResultOfMethodCallIgnored
                    camFile.delete();
                }
            }
            return true;
        }
        if (requestCode == ColgramAiActivity.REQ_PICK_MEDIA_FROM_SHEET
                || requestCode == ColgramAiActivity.REQ_PICK_FILE_FROM_SHEET) {
            ColgramAiSheet pending = ColgramAiActivity.pendingSheetForMedia;
            ColgramAiActivity.pendingSheetForMedia = null;
            if (resultCode == Activity.RESULT_OK && data != null && pending != null && !pending.cleanedUp.get() && act != null) {
                List<Uri> uris = extractUrisFromIntent(data);
                if (!uris.isEmpty()) {
                    pending.attachExternalMediaUrisSyncStaged(act, uris, data.getFlags());
                }
            }
            return true;
        }
        return false;
    }

    public static boolean handlePermissionResult(Activity act, int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == ColgramAiActivity.REQ_PERM_CAMERA_KOLITI) {
            ColgramAiSheet pending = ColgramAiActivity.pendingSheetForCameraPerm;
            ColgramAiActivity.pendingSheetForCameraPerm = null;
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && pending != null && !pending.cleanedUp.get() && act != null) {
                pending.launchCameraCapture(act);
            } else if (!granted && act != null) {
                Toast.makeText(act, "Нужно разрешение камеры для съёмки фото", Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        if (requestCode == ColgramAiActivity.REQ_PERM_MIC_KOLITI) {
            ColgramAiSheet pending = ColgramAiActivity.pendingSheetForVoice;
            ColgramAiActivity.pendingSheetForVoice = null;
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && pending != null && !pending.cleanedUp.get() && act != null) {
                pending.toggleVoiceInput(act);
            } else if (!granted && act != null) {
                Toast.makeText(act, "Разрешите микрофон, чтобы говорить с Koliti", Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        return false;
    }

    private static List<Uri> extractUrisFromIntent(Intent data) {
        List<Uri> uris = new ArrayList<>();
        if (data == null) return uris;
        Set<String> seen = new LinkedHashSet<>();
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            int count = Math.min(MAX_ATTACHMENTS, clip.getItemCount());
            for (int i = 0; i < count; i++) {
                ClipData.Item item = clip.getItemAt(i);
                Uri u = item != null ? item.getUri() : null;
                if (u != null && seen.add(u.toString())) {
                    uris.add(u);
                }
            }
        }
        if (uris.isEmpty() && data.getData() != null) {
            Uri u = data.getData();
            if (seen.add(u.toString())) {
                uris.add(u);
            }
        }
        return uris;
    }

    private ColgramAiSheet(
            BaseFragment parentFragment,
            ChatActivity chatActivity,
            ColgramAiOrbView orbView,
            String autoPrompt,
            List<String> initialAttachPaths,
            List<String> initialAttachNames,
            String prefillPrompt,
            boolean skipWelcome,
            String targetSessionId
    ) {
        this.parentFragment = parentFragment;
        this.chatActivity = (targetSessionId != null && !targetSessionId.isEmpty())
                ? chatActivity
                : (chatActivity != null ? chatActivity : ColgramAiChatBridge.resolveActiveChat(parentFragment));
        this.orbView = orbView != null
                ? orbView
                : (ColgramGlobalOrbController.getInstance() != null ? ColgramGlobalOrbController.getInstance().getOrbView() : null);
        this.downloadObserver = state -> AndroidUtilities.runOnUIThread(() -> {
            if (cleanedUp.get()) return;
            Activity obsAct = resolveValidActivity(parentFragment);
            if (obsAct != null) {
                syncCoreInstallBanner(obsAct);
            }
        });

        Activity act = resolveValidActivity(parentFragment);
        if (act == null) {
            throw new IllegalStateException("Parent activity required");
        }
        ColgramAiChatStore.initAsync(act.getApplicationContext());

        this.pal = ColgramAeroStyler.Palette.resolve();
        this.isDark = pal.dark;
        this.cAccent = pal.accentPrimary;
        this.cBgTop = pal.sheetBgTop;
        this.cBgBottom = pal.sheetBgBottom;
        this.cCard = pal.cardSurface;
        this.cCardElevated = pal.cardElevated;
        this.cInputBg = pal.inputSurface;
        this.cChipBg = pal.chipSurface;
        this.cBorder = pal.borderSubtle;
        this.cTextPrimary = pal.textPrimary;
        this.cTextSecondary = pal.textSecondary;
        if (isDark) {
            cCodeBg = pal.inputSurface;
            cCodeFg = pal.accentSecondary;
            cMathBg = pal.accentSoft;
            cMathFg = pal.textPrimary;
            cIconMuted = pal.textSecondary;
        } else {
            cCodeBg = pal.inputSurface;
            cCodeFg = pal.accentPrimary;
            cMathBg = pal.accentSoft;
            cMathFg = pal.textPrimary;
            cIconMuted = pal.textSecondary;
        }

        this.sheet = new BottomSheet(act, true) {
            @Override
            protected boolean canDismissWithSwipe() {
                return allowHandleSwipeDismiss;
            }
        };
        this.sheet.colgramKeepOnPause = true;

        LinearLayout root = new LinearLayout(act) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int screenH = AndroidUtilities.displaySize.y > 0 ? AndroidUtilities.displaySize.y : dp(720);
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int availH = mode != MeasureSpec.UNSPECIFIED ? MeasureSpec.getSize(heightMeasureSpec) : 0;
                int preferredH = Math.max(dp(320), (int) (screenH * 0.84f));
                int targetH = availH > 0 ? Math.min(availH, preferredH) : preferredH;
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(Math.max(dp(120), targetH), MeasureSpec.EXACTLY));
            }

            @Override
            protected void onWindowVisibilityChanged(int visibility) {
                super.onWindowVisibilityChanged(visibility);
                syncPulseAnimators(visibility == VISIBLE);
            }
        };
        final boolean compactPortrait = AndroidUtilities.displaySize.x > 0 && AndroidUtilities.displaySize.x <= dp(395);
        final int hPadDp = compactPortrait ? 12 : 16;
        final int hdrBtnDp = compactPortrait ? 31 : 34;
        final int hdrGapDp = compactPortrait ? 4 : 6;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(hPadDp), dp(6), dp(hPadDp), dp(12));
        ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, pal);

        // Top drag handle (ONLY swipe-to-dismiss surface)
        FrameLayout handleZone = new FrameLayout(act);
        handleZone.setPadding(0, dp(4), 0, dp(10));
        handleZone.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) allowHandleSwipeDismiss = true;
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) allowHandleSwipeDismiss = false;
            return false;
        });
        handleZone.addView(ColgramUiKit.makeDragHandle(act, pal),
                LayoutHelper.createFrame(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP, Gravity.CENTER));
        root.addView(handleZone, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // Sleek minimal Header
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        FrameLayout avatarWrap = new FrameLayout(act);
        GradientDrawable avatarRing = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{ACCENT_CRIMSON, ACCENT_AMBER}
        );
        avatarRing.setShape(GradientDrawable.OVAL);
        avatarWrap.setBackground(avatarRing);
        avatarWrap.setPadding(dp(2), dp(2), dp(2), dp(2));

        ImageView kolitiAvatar = new ImageView(act);
        ColgramAeroStyler.applyKolitiAvatar(kolitiAvatar);
        kolitiAvatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarWrap.addView(kolitiAvatar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        liveDot = new View(act);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(ACCENT_EMERALD);
        dotBg.setStroke(dp(1.5f), cBgTop);
        liveDot.setBackground(dotBg);
        avatarWrap.addView(liveDot, LayoutHelper.createFrame(11, 11, Gravity.BOTTOM | Gravity.END));
        header.addView(avatarWrap, LayoutHelper.createLinear(40, 40, 0, 0, 10, 0));

        LinearLayout titleCol = new LinearLayout(act);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setOnClickListener(v -> showChatHistorySheet(act));
        header.addView(titleCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        sessionTitleView = new TextView(act);
        sessionTitleView.setText(org.colgram.core.ColgramDesignConfig.getKolitiDisplayName());
        sessionTitleView.setTextColor(cTextPrimary);
        sessionTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f);
        sessionTitleView.setTypeface(AndroidUtilities.bold());
        sessionTitleView.setMaxLines(1);
        sessionTitleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(sessionTitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        statusLine = new TextView(act);
        statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
        statusLine.setTextColor(cTextSecondary);
        statusLine.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        statusLine.setMaxLines(1);
        statusLine.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(statusLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));

        ImageView historyBtn = makeIconBtn(act, R.drawable.msg_list, cChipBg, cIconMuted);
        historyBtn.setContentDescription("История чатов Koliti");
        historyBtn.setOnClickListener(v -> showChatHistorySheet(act));
        header.addView(historyBtn, LayoutHelper.createLinear(hdrBtnDp, hdrBtnDp, hdrGapDp, 0, 0, 0));

        ImageView newChatBtn = makeIconBtn(act, R.drawable.msg_add, isDark ? 0xFF2D1422 : 0xFFFFE4E6, ACCENT_CRIMSON);
        newChatBtn.setContentDescription("Новый чат");
        newChatBtn.setOnClickListener(v -> startNewChatSession(act));
        header.addView(newChatBtn, LayoutHelper.createLinear(hdrBtnDp, hdrBtnDp, hdrGapDp, 0, 0, 0));

        ImageView studioBtn = makeIconBtn(act, R.drawable.msg_settings, cChipBg, cIconMuted);
        studioBtn.setContentDescription("Koliti Studio");
        studioBtn.setOnClickListener(v -> {
            sheet.dismiss();
            if (parentFragment != null) {
                parentFragment.presentFragment(new ColgramAiActivity());
            }
        });
        header.addView(studioBtn, LayoutHelper.createLinear(hdrBtnDp, hdrBtnDp, hdrGapDp, 0, 0, 0));

        ImageView closeBtn = makeIconBtn(act, R.drawable.msg_close, cChipBg, cIconMuted);
        closeBtn.setContentDescription("Закрыть");
        closeBtn.setOnClickListener(v -> sheet.dismiss());
        header.addView(closeBtn, LayoutHelper.createLinear(hdrBtnDp, hdrBtnDp, hdrGapDp, 0, 0, 0));

        // Interactive Context Scope & Voice-Over Bar (horizontally scrollable so pills never clip)
        HorizontalScrollView metaScroll = new HorizontalScrollView(act);
        metaScroll.setHorizontalScrollBarEnabled(false);
        metaScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout metaStrip = new LinearLayout(act);
        metaStrip.setOrientation(LinearLayout.HORIZONTAL);
        metaStrip.setGravity(Gravity.CENTER_VERTICAL);
        metaScroll.addView(metaStrip, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(metaScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        contextPill = new TextView(act);
        contextPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        contextPill.setTypeface(AndroidUtilities.bold());
        contextPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        contextPill.setMaxLines(1);
        contextPill.setEllipsize(TextUtils.TruncateAt.END);
        ColgramMenuChrome.attachSpringPress(contextPill);
        contextPill.setOnClickListener(v -> {
            if (this.chatActivity == null) {
                Toast.makeText(act, "Откройте любой чат Telegram, чтобы подключить его контекст", Toast.LENGTH_SHORT).show();
                return;
            }
            attachActiveChatContext = !attachActiveChatContext;
            updateContextPillUi();
            Toast.makeText(act,
                    attachActiveChatContext ? "Контекст чата подключён" : "Свободный режим (без контекста чата)",
                    Toast.LENGTH_SHORT).show();
        });
        metaStrip.addView(contextPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 7, 0));

        voiceOverPill = new TextView(act);
        voiceOverPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        voiceOverPill.setTypeface(AndroidUtilities.bold());
        voiceOverPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        voiceOverPill.setMaxLines(1);
        ColgramMenuChrome.attachSpringPress(voiceOverPill);
        voiceOverPill.setOnClickListener(v -> {
            if (ColgramKolitiVoice.isSpeakingNow()) {
                ColgramKolitiVoice.stopSpeaking();
                updateVoiceOverPillUi(act);
                Toast.makeText(act, "Озвучка остановлена", Toast.LENGTH_SHORT).show();
                return;
            }
            boolean next = !ColgramAiConfig.isVoiceOverEnabled(act);
            ColgramAiConfig.setVoiceOverEnabled(act, next);
            if (!next) {
                ColgramKolitiVoice.stopSpeaking();
            }
            updateVoiceOverPillUi(act);
            Toast.makeText(act,
                    next ? ("Озвучка включена (" + ColgramKolitiVoice.getVoiceEngineSummary(act) + ")")
                            : "Озвучка ответов отключена",
                    Toast.LENGTH_SHORT).show();
        });
        voiceOverPill.setOnLongClickListener(v -> {
            sheet.dismiss();
            if (parentFragment != null) {
                parentFragment.presentFragment(new ColgramAiActivity());
            }
            return true;
        });
        metaStrip.addView(voiceOverPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 7, 0));

        infoPill = new TextView(act);
        infoPill.setText("ⓘ Инфо");
        infoPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        infoPill.setTypeface(AndroidUtilities.bold());
        infoPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        infoPill.setMaxLines(1);
        infoPill.setTextColor(isDark ? 0xFF93C5FD : 0xFF1D4ED8);
        GradientDrawable infoPillBg = new GradientDrawable();
        infoPillBg.setCornerRadius(dp(999));
        infoPillBg.setColor(isDark ? 0x223B82F6 : 0x163B82F6);
        infoPillBg.setStroke(dp(1), isDark ? 0x553B82F6 : 0x443B82F6);
        infoPill.setBackground(infoPillBg);
        ColgramMenuChrome.attachSpringPress(infoPill);
        infoPill.setOnClickListener(v -> showKolitiInfoSheet(act, lastFooterTelemetry));
        metaStrip.addView(infoPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        // Subtle divider below header
        View divider = new View(act);
        divider.setBackgroundColor(cBorder);
        root.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 0, 0, 6));

        // Optional core banner (hidden when embedded assets are bundled/ready)
        coreInstallBanner = new LinearLayout(act);
        coreInstallBanner.setOrientation(LinearLayout.VERTICAL);
        coreInstallBanner.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable installBg = new GradientDrawable();
        installBg.setColor(cCard);
        installBg.setCornerRadius(dp(16));
        installBg.setStroke(dp(1), 0x44E11D48);
        coreInstallBanner.setBackground(installBg);

        LinearLayout installTop = new LinearLayout(act);
        installTop.setOrientation(LinearLayout.HORIZONTAL);
        installTop.setGravity(Gravity.CENTER_VERTICAL);
        coreInstallBanner.addView(installTop, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        coreInstallText = new TextView(act);
        coreInstallText.setText("Подготовка ядра Koliti…");
        coreInstallText.setTextColor(cTextPrimary);
        coreInstallText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        coreInstallText.setMaxLines(1);
        coreInstallText.setEllipsize(TextUtils.TruncateAt.END);
        installTop.addView(coreInstallText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        coreInstallAction = new TextView(act);
        coreInstallAction.setText("Установить");
        coreInstallAction.setTextColor(Color.WHITE);
        coreInstallAction.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        coreInstallAction.setTypeface(AndroidUtilities.bold());
        coreInstallAction.setPadding(dp(12), dp(5), dp(12), dp(5));
        GradientDrawable actBg = new GradientDrawable();
        actBg.setColor(ACCENT_CRIMSON);
        actBg.setCornerRadius(dp(999));
        coreInstallAction.setBackground(actBg);
        ColgramMenuChrome.attachSpringPress(coreInstallAction);
        coreInstallAction.setOnClickListener(v -> triggerCoreDownload(act));
        installTop.addView(coreInstallAction, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        coreInstallProgress = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        coreInstallProgress.setMax(100);
        coreInstallProgress.setVisibility(View.GONE);
        coreInstallProgress.getProgressDrawable().setColorFilter(ACCENT_CRIMSON, PorterDuff.Mode.SRC_IN);
        coreInstallBanner.addView(coreInstallProgress, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 4, 0, 8, 0, 0));

        syncCoreInstallBanner(act);
        root.addView(coreInstallBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        // Responsive, Scroll-Locked Conversation Viewport (flexes cleanly with keyboard & attachment preview strip)
        scrollView = new ScrollView(act) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                allowHandleSwipeDismiss = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                allowHandleSwipeDismiss = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return super.onTouchEvent(ev);
            }
        };
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(true);
        scrollView.setScrollbarFadingEnabled(true);
        scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        messagesContainer = new LinearLayout(act);
        messagesContainer.setOrientation(LinearLayout.VERTICAL);
        messagesContainer.setPadding(0, dp(4), 0, dp(10));
        scrollView.addView(messagesContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, 0, 1f);
        scrollLp.bottomMargin = dp(8);
        root.addView(scrollView, scrollLp);

        // Resolve session metadata without blocking the UI thread on disk reads
        final int initAccount = this.chatActivity != null
                ? this.chatActivity.getCurrentAccount()
                : (this.parentFragment != null ? this.parentFragment.getCurrentAccount() : UserConfig.selectedAccount);
        detectedUserLang = ColgramAiChatBridge.detectUserLanguage(initAccount, this.chatActivity);
        final long openDialogId = this.chatActivity != null ? this.chatActivity.getDialogId() : 0L;
        final String openChatTitle = this.chatActivity != null ? ColgramAiChatBridge.resolveChatTitle(this.chatActivity) : "";
        final File chatStoreFilesDir = act.getApplicationContext().getFilesDir();
        activeSession = null;
        sessionLoaded = false;
        attachActiveChatContext = (this.chatActivity != null);
        updateHeaderForSession();
        updateContextPillUi();
        updateVoiceOverPillUi(act);

        // Visual Attachment Preview Strip (rounded thumbnails + remove badge + add button, never clips composer)
        attachmentStripScroll = new HorizontalScrollView(act);
        attachmentStripScroll.setHorizontalScrollBarEnabled(false);
        attachmentStripScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        attachmentStripScroll.setVisibility(View.GONE);
        GradientDrawable attStripBg = new GradientDrawable();
        attStripBg.setColor(cCard);
        attStripBg.setCornerRadius(dp(16));
        attStripBg.setStroke(dp(1), cBorder);
        attachmentStripScroll.setBackground(attStripBg);
        attachmentStripScroll.setPadding(dp(8), dp(6), dp(8), dp(6));

        attachmentStripContainer = new LinearLayout(act);
        attachmentStripContainer.setOrientation(LinearLayout.HORIZONTAL);
        attachmentStripContainer.setGravity(Gravity.CENTER_VERTICAL);
        attachmentStripScroll.addView(attachmentStripContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(attachmentStripScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        // Sleek floating pill composer bar
        LinearLayout inputRow = new LinearLayout(act);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setPadding(dp(6), dp(5), dp(6), dp(5));
        GradientDrawable composerBg = new GradientDrawable();
        composerBg.setColor(cInputBg);
        composerBg.setCornerRadius(dp(26));
        composerBg.setStroke(dp(1), cBorder);
        inputRow.setBackground(composerBg);
        inputRow.setElevation(isDark ? 0f : dp(2));
        root.addView(inputRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        ImageView mediaBtn = makeIconBtn(act, R.drawable.input_attach, Color.TRANSPARENT, cIconMuted);
        mediaBtn.setContentDescription("Прикрепить фото, файл или с камеры");
        mediaBtn.setOnClickListener(v -> showAttachSourceMenu(act));
        inputRow.addView(mediaBtn, LayoutHelper.createLinear(38, 38, 0, 0, 4, 0));

        promptInput = new EditTextBoldCursor(act);
        promptInput.setHint("Спросите Koliti о чём угодно…");
        promptInput.setHintTextColor(cTextSecondary);
        promptInput.setTextColor(cTextPrimary);
        promptInput.setCursorColor(pal.accentPrimary);
        promptInput.setCursorSize(dp(18));
        promptInput.setCursorWidth(1.6f);
        promptInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        promptInput.setPadding(dp(6), dp(8), dp(6), dp(8));
        promptInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        promptInput.setMaxLines(5);
        promptInput.setBackground(null);
        ViewCompat.setOnReceiveContentListener(
                promptInput,
                new String[]{"image/*", "application/pdf", "text/*"},
                (view, payload) -> {
                    if (payload == null || cleanedUp.get()) return payload;
                    android.util.Pair<ContentInfoCompat, ContentInfoCompat> split =
                            payload.partition(item -> item != null && item.getUri() != null);
                    if (split.first != null && split.first.getClip() != null) {
                        ClipData clip = split.first.getClip();
                        List<Uri> uris = new ArrayList<>();
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            Uri u = clip.getItemAt(i) != null ? clip.getItemAt(i).getUri() : null;
                            if (u != null) uris.add(u);
                        }
                        if (!uris.isEmpty()) {
                            attachExternalMediaUrisSyncStaged(act, uris, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        }
                    }
                    return split.second;
                }
        );
        promptInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                if (!busyGenerating && !ColgramAiEngine.getInstance().isBusy()) {
                    submitComposerPrompt();
                }
                return true;
            }
            return false;
        });
        if (promptInput != null) {
            final boolean[] warmedOnType = {false};
            promptInput.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    if (!warmedOnType[0] && s != null && s.length() > 0 && !cleanedUp.get()) {
                        warmedOnType[0] = true;
                        ColgramAiEngine.getInstance().warmUpAsync(root.getContext());
                    }
                }
                @Override public void afterTextChanged(android.text.Editable s) {}
            });
        }
        inputRow.addView(promptInput, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 4, 0));

        micButton = makeIconBtn(act, R.drawable.input_mic, cChipBg, cIconMuted);
        micButton.setContentDescription("Голосовой ввод для Koliti");
        micButton.setOnClickListener(v -> toggleVoiceInput(act));
        micButton.setOnLongClickListener(v -> {
            toggleDirectVoiceRecording(act);
            return true;
        });
        inputRow.addView(micButton, LayoutHelper.createLinear(38, 38, 0, 0, 5, 0));

        sendButton = makeIconBtn(act, R.drawable.msg_send, cAccent, Color.WHITE);
        sendButton.setContentDescription("Отправить");
        sendButton.setOnClickListener(v -> {
            if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) {
                activeRequestSeq++;
                removeLiveObserver();
                if (activeLiveBannerView != null) {
                    messagesContainer.removeView(activeLiveBannerView);
                    activeLiveBannerView = null;
                }
                if (!activeRequestHasTokens) {
                    if (pendingAssistantCardView != null) {
                        messagesContainer.removeView(pendingAssistantCardView);
                    }
                    if (pendingUserBubbleView != null) {
                        messagesContainer.removeView(pendingUserBubbleView);
                    }
                    if (activeSession != null && !pendingUserBubbleText.isEmpty()) {
                        ColgramAiChatStore.removeTrailingUnansweredUserMessage(activeSession.id, pendingUserBubbleText);
                    }
                }
                pendingAssistantCardView = null;
                pendingUserBubbleView = null;
                pendingUserBubbleText = "";
                activeRequestHasTokens = false;
                statusLine.setText("Останавливаю…");
                ColgramAiEngine.getInstance().cancelCurrent();
                setBusyUi(false);
                setOrbState(ColgramAiOrbView.State.IDLE);
                return;
            }
            if (recordingVoiceNote) {
                toggleDirectVoiceRecording(act);
                return;
            }
            submitComposerPrompt();
        });
        inputRow.addView(sendButton, LayoutHelper.createLinear(38, 38));

        ColgramKolitiVoice.setSpeakingStateListener((active, label) -> AndroidUtilities.runOnUIThread(() -> {
            if (cleanedUp.get() || !sheet.isShowing()) return;
            updateVoiceOverPillUi(act);
            if (!busyGenerating && statusLine != null) {
                if (active && label != null && !label.isEmpty()) {
                    statusLine.setText("Озвучка: " + label);
                } else {
                    statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
                }
            }
        }));
        // Keep status dot static while idle (0 infinite idle animators; animated only when busyGenerating).
        if (liveDot != null) {
            liveDot.setAlpha(1.0f);
        }
        sheet.setCustomView(root);
        final Runnable cleanupAction = () -> {
            if (cleanedUp.compareAndSet(false, true)) {
                if (activeSheetRef.get() == ColgramAiSheet.this) {
                    activeSheetRef.clear();
                }
                ColgramAiModelManager.removeDownloadObserver(downloadObserver);
                if (pendingWelcomeRunnable != null) {
                    root.removeCallbacks(pendingWelcomeRunnable);
                    pendingWelcomeRunnable = null;
                }
                removeLiveObserver();
                if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) {
                    ColgramAiEngine.getInstance().detachSheetUi(activeSession != null ? activeSession.id : "");
                    busyGenerating = false;
                }
                if (ColgramAiActivity.pendingSheetForMedia == ColgramAiSheet.this) {
                    ColgramAiActivity.pendingSheetForMedia = null;
                    if (ColgramAiActivity.pendingCameraOutputPath != null) {
                        File camTmp = new File(ColgramAiActivity.pendingCameraOutputPath);
                        if (camTmp.exists() && camTmp.length() == 0L) {
                            //noinspection ResultOfMethodCallIgnored
                            camTmp.delete();
                        }
                        ColgramAiActivity.pendingCameraOutputPath = null;
                    }
                }
                if (ColgramAiActivity.pendingSheetForVoice == ColgramAiSheet.this) {
                    ColgramAiActivity.pendingSheetForVoice = null;
                }
                if (ColgramAiActivity.pendingSheetForCameraPerm == ColgramAiSheet.this) {
                    ColgramAiActivity.pendingSheetForCameraPerm = null;
                }
                ColgramGlobalOrbController.popModalSuppression();
                dismissTrackedDialog(activeLightboxRef);
                dismissTrackedDialog(activeHistorySheetRef);
                dismissTrackedDialog(activeInfoSheetRef);
                mediaThumbCache.evictAll();
                ColgramKolitiVoice.setSpeakingStateListener(null);
                stopDotPulse();
                stopThinkingPulse();
                stopVoiceRecognition();
                ColgramKolitiVoice.stopAll();
                ColgramKolitiVoice.scheduleDismissGraceUnload(25_000L);
                ColgramAiEngine.getInstance().onSheetDismissed(root.getContext());
                ColgramAiChatStore.flushPendingSavesAsync();
            }
        };
        final android.content.DialogInterface.OnDismissListener dismissListener = d -> cleanupAction.run();
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {}

            @Override
            public void onViewDetachedFromWindow(View v) {
                cleanupAction.run();
            }
        });
        ColgramGlobalOrbController.pushModalSuppression();
        sheet.setOnDismissListener(dismissListener);
        try {
            if (parentFragment != null) {
                android.app.Dialog shown = parentFragment.showDialog(sheet, dismissListener);
                if (shown == null) {
                    if (!act.isFinishing() && !act.isDestroyed()) {
                        sheet.setOnDismissListener(dismissListener);
                        sheet.show();
                    } else {
                        cleanupAction.run();
                        return;
                    }
                }
            } else {
                sheet.show();
            }
        } catch (Throwable showErr) {
            cleanupAction.run();
            return;
        }
        activeSheetRef = new java.lang.ref.WeakReference<>(this);
        ColgramAiModelManager.addDownloadObserver(downloadObserver);

        if (initialAttachPaths != null && !initialAttachPaths.isEmpty()) {
            attachLocalFilesAsync(act, initialAttachPaths, initialAttachNames);
        }
        if (prefillPrompt != null && !prefillPrompt.trim().isEmpty()) {
            boolean hasInitialAtt = initialAttachPaths != null && !initialAttachPaths.isEmpty();
            String formattedPrefill = hasInitialAtt
                    ? prefillPrompt.trim()
                    : ("Проанализируй это сообщение:\n«" + prefillPrompt.trim() + "»");
            promptInput.setText(formattedPrefill);
            promptInput.setSelection(formattedPrefill.length());
        }

        // Lightweight loading state while ColgramAiChatStore finishes loading off the UI thread
        TextView loadingTv = new TextView(act);
        loadingTv.setText("Загрузка истории…");
        loadingTv.setTextColor(cTextSecondary);
        loadingTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        loadingTv.setGravity(Gravity.CENTER);
        loadingTv.setPadding(dp(16), dp(28), dp(16), dp(28));
        messagesContainer.addView(loadingTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        statusLine.setText("Загрузка истории…");

        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            try {
                ColgramAiChatStore.init(chatStoreFilesDir);
            } catch (Throwable ignored) {}
            AndroidUtilities.runOnUIThread(() -> {
                if (cleanedUp.get() || !sheet.isShowing()) return;
                ColgramAiChatStore.ChatSession matchedTarget = null;
                if (targetSessionId != null && !targetSessionId.isEmpty()) {
                    for (ColgramAiChatStore.ChatSession s : ColgramAiChatStore.listSessions()) {
                        if (s != null && targetSessionId.equals(s.id)) {
                            matchedTarget = ColgramAiChatStore.switchSession(targetSessionId);
                            break;
                        }
                    }
                }
                activeSession = matchedTarget != null
                        ? matchedTarget
                        : ColgramAiChatStore.getOrCreateSessionForDialog(openDialogId, openChatTitle);
                sessionLoaded = true;
                updateHeaderForSession();
                updateContextPillUi();
                Activity cbAct = resolveValidActivity(parentFragment);
                if (cbAct != null) {
                    statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(cbAct));
                }
                renderActiveSessionMessages();

                boolean shouldWelcomeAudio = !skipWelcome
                        && activeSession != null && activeSession.messages.isEmpty()
                        && !ColgramAiEngine.getInstance().isGeneratingForSession(activeSession.id)
                        && (autoPrompt == null || autoPrompt.trim().isEmpty())
                        && (prefillPrompt == null || prefillPrompt.trim().isEmpty())
                        && (initialAttachPaths == null || initialAttachPaths.isEmpty());
                if (autoPrompt != null && !autoPrompt.trim().isEmpty()) {
                    root.post(() -> {
                        if (!cleanedUp.get() && sheet.isShowing()) {
                            submitPrompt(autoPrompt.trim());
                        }
                    });
                } else if (shouldWelcomeAudio) {
                    pendingWelcomeRunnable = () -> {
                        pendingWelcomeRunnable = null;
                        Activity wAct = resolveValidActivity(parentFragment);
                        if (!cleanedUp.get() && sheet.isShowing() && wAct != null) {
                            maybeSendWelcomeGreeting(wAct, true);
                        }
                    };
                    root.postDelayed(pendingWelcomeRunnable, 260L);
                }
            });
        });
    }

    private void updateHeaderForSession() {
        if (activeSession == null || "Новый чат".equals(activeSession.title) || activeSession.messages.isEmpty()) {
            sessionTitleView.setText(org.colgram.core.ColgramDesignConfig.getKolitiDisplayName());
        } else {
            sessionTitleView.setText(shorten(activeSession.title, 26));
        }
    }

    private void updateContextPillUi() {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        if (this.chatActivity != null && attachActiveChatContext) {
            String t = shorten(ColgramAiChatBridge.resolveChatTitle(this.chatActivity), 18);
            contextPill.setText("● Чат: вкл (" + t + ")");
            contextPill.setTextColor(isDark ? 0xFFFDA4AF : 0xFFBE123C);
            bg.setColor(isDark ? 0x22E11D48 : 0x16E11D48);
            bg.setStroke(dp(1), 0x4CE11D48);
        } else if (this.chatActivity != null) {
            contextPill.setText("○ Авто (чат)");
            contextPill.setTextColor(cTextSecondary);
            bg.setColor(cChipBg);
            bg.setStroke(dp(1), cBorder);
        } else {
            contextPill.setText("○ Свободный чат");
            contextPill.setTextColor(cTextSecondary);
            bg.setColor(cChipBg);
            bg.setStroke(dp(1), cBorder);
        }
        contextPill.setBackground(bg);
    }

    private void startNewChatSession(Activity act) {
        activeRequestSeq++;
        removeLiveObserver();
        if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) {
            ColgramAiEngine.getInstance().detachSheetUi(activeSession != null ? activeSession.id : "");
            setBusyUi(false);
        }
        // New chat is 100% clean & isolated from previous Koliti chats and unrelated Telegram chats!
        activeSession = ColgramAiChatStore.createNewSession("Новый чат", 0L, "");
        attachActiveChatContext = false;
        ColgramAiEngine.getInstance().setHistoryForSession(
                activeSession != null ? activeSession.id : "",
                Collections.emptyList());
        updateHeaderForSession();
        updateContextPillUi();
        updateVoiceOverPillUi(act);
        renderActiveSessionMessages();
        int acct = chatActivity != null
                ? chatActivity.getCurrentAccount()
                : (parentFragment != null ? parentFragment.getCurrentAccount() : UserConfig.selectedAccount);
        detectedUserLang = ColgramAiChatBridge.detectUserLanguage(acct, chatActivity);
        maybeSendWelcomeGreeting(act, true);
        statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
        Toast.makeText(act, "Новый изолированный чат создан", Toast.LENGTH_SHORT).show();
    }

    private void renderActiveSessionMessages() {
        renderActiveSessionMessages(true);
    }

    private void renderActiveSessionMessages(boolean scrollToEnd) {
        removeLiveObserver();
        activeLiveBannerView = null;
        messagesContainer.removeAllViews();
        emptyStateView = null;
        if (activeSession != null) {
            if (!activeSession.id.equals(lastRenderedSessionId)) {
                lastRenderedSessionId = activeSession.id;
                renderedHistoryWindow = HISTORY_PAGE_SIZE;
            }
            ColgramAiChatStore.clearSessionUnread(activeSession.id);
            Activity curAct = resolveValidActivity(parentFragment);
            if (curAct != null) {
                org.colgram.core.ColgramNotificationCenter.cancelKolitiReplyNotification(curAct);
            }
            if (orbView != null) {
                orbView.setUnreadCount(ColgramAiChatStore.getTotalUnreadCount());
            }
        }
        ColgramAiEngine.ActiveGenerationSnapshot live = ColgramAiEngine.getInstance().getActiveGeneration();
        boolean liveForThisSession = live != null && live.running && activeSession != null
                && live.sessionId != null && live.sessionId.equals(activeSession.id);
        boolean liveForOtherSession = live != null && live.running && !liveForThisSession;

        List<ColgramAiContextEngine.ConversationTurn> turns =
                (activeSession == null || activeSession.messages.isEmpty())
                        ? Collections.emptyList()
                        : ColgramAiChatStore.toConversationTurns(activeSession, 10);
        ColgramAiEngine.getInstance().setHistoryForSession(activeSession != null ? activeSession.id : "", turns);

        if (liveForOtherSession) {
            addOtherSessionLiveBanner(live);
            final String otherSid = live.sessionId;
            liveGenerationObserver = new ColgramAiEngine.GenerationObserver() {
                @Override
                public void onGenerationUpdated(ColgramAiEngine.ActiveGenerationSnapshot snap) {}

                @Override
                public void onGenerationCompleted(String sessionId, long boundDialogId, String sessionTitle,
                                                  String userQuery, String finalText, String footerInfo,
                                                  boolean stoppedByUser, boolean backgrounded) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || !sheet.isShowing()) return;
                        if (otherSid != null && otherSid.equals(sessionId) && activeLiveBannerView != null) {
                            messagesContainer.removeView(activeLiveBannerView);
                            activeLiveBannerView = null;
                        }
                    });
                }

                @Override
                public void onGenerationFailed(String sessionId, long boundDialogId, String errorMessage, boolean backgrounded) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || !sheet.isShowing()) return;
                        if (otherSid != null && otherSid.equals(sessionId) && activeLiveBannerView != null) {
                            messagesContainer.removeView(activeLiveBannerView);
                            activeLiveBannerView = null;
                        }
                    });
                }
            };
            ColgramAiEngine.getInstance().addGenerationObserver(liveGenerationObserver);
        }

        if (activeSession == null || activeSession.messages.isEmpty()) {
            if (liveForThisSession) {
                attachToLiveGeneration(live);
            } else {
                addHeroEmptyState();
            }
            return;
        }
        final List<ColgramAiChatStore.ChatMessage> msgs = activeSession.getMessagesSnapshot();
        final int total = msgs.size();
        final int startIdx = Math.max(0, total - renderedHistoryWindow);
        if (startIdx > 0) {
            Activity btnAct = resolveValidActivity(parentFragment);
            if (btnAct != null) {
                TextView loadMoreBtn = new TextView(btnAct);
                loadMoreBtn.setText("Показать ранние сообщения (" + startIdx + ")");
                loadMoreBtn.setTextColor(cTextSecondary);
                loadMoreBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                loadMoreBtn.setTypeface(AndroidUtilities.bold());
                loadMoreBtn.setGravity(Gravity.CENTER);
                loadMoreBtn.setPadding(dp(14), dp(8), dp(14), dp(8));
                GradientDrawable lmBg = new GradientDrawable();
                lmBg.setColor(cChipBg);
                lmBg.setCornerRadius(dp(999));
                lmBg.setStroke(dp(1), cBorder);
                loadMoreBtn.setBackground(lmBg);
                ColgramMenuChrome.attachSpringPress(loadMoreBtn);
                loadMoreBtn.setOnClickListener(v -> {
                    renderedHistoryWindow += HISTORY_PAGE_SIZE;
                    renderActiveSessionMessages(false);
                });
                messagesContainer.addView(loadMoreBtn, LayoutHelper.createLinear(
                        LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 2, 0, 10));
            }
        }
        for (int i = startIdx; i < total; i++) {
            ColgramAiChatStore.ChatMessage m = msgs.get(i);
            String audioTag = findKolitiAudioTag(m.mediaPaths);
            if ("user".equals(m.role)) {
                if (audioTag != null && audioTag.startsWith(ColgramKolitiVoice.MEDIA_PREFIX_AUDIO_FILE)) {
                    String path = audioTag.substring(ColgramKolitiVoice.MEDIA_PREFIX_AUDIO_FILE.length());
                    addKolitiAudioBubble(true, m.text, "Голосовое сообщение", audioTag, 0, path, false);
                } else {
                    addUserBubble(m.text, m.mediaPaths);
                }
            } else if (audioTag != null) {
                renderTaggedAssistantAudioBubble(m.text, m.footer, audioTag, false);
            } else {
                String prevUser = (i > 0 && "user".equals(msgs.get(i - 1).role))
                        ? msgs.get(i - 1).text : null;
                addAssistantBubble(m.text, m.footer, true, false, prevUser);
            }
        }
        if (liveForThisSession) {
            attachToLiveGeneration(live);
        }
        if (scrollToEnd) {
            scrollToBottomSmooth();
        }
    }

    private void removeLiveObserver() {
        if (liveStreamFlushRunnable != null) {
            messagesContainer.removeCallbacks(liveStreamFlushRunnable);
            liveStreamFlushRunnable = null;
        }
        if (liveGenerationObserver != null) {
            try {
                ColgramAiEngine.getInstance().removeGenerationObserver(liveGenerationObserver);
            } catch (Throwable ignored) {}
            liveGenerationObserver = null;
        }
    }

    private void addOtherSessionLiveBanner(ColgramAiEngine.ActiveGenerationSnapshot live) {
        Activity act = resolveValidActivity(parentFragment);
        if (act == null || live == null) return;
        LinearLayout banner = new LinearLayout(act);
        banner.setOrientation(LinearLayout.HORIZONTAL);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setPadding(dp(12), dp(9), dp(10), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isDark ? 0x2238BDF8 : 0x160284C7);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), isDark ? 0x5538BDF8 : 0x440284C7);
        banner.setBackground(bg);

        String title = (live.sessionTitle != null && !live.sessionTitle.trim().isEmpty())
                ? live.sessionTitle.trim() : "Другой чат";
        TextView tv = new TextView(act);
        tv.setText("Колити генерирует в «" + shorten(title, 24) + "»…");
        tv.setTextColor(cTextPrimary);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        banner.addView(tv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        TextView goBtn = new TextView(act);
        goBtn.setText("Перейти");
        goBtn.setTextColor(Color.WHITE);
        goBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        goBtn.setTypeface(AndroidUtilities.bold());
        goBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable goBg = new GradientDrawable();
        goBg.setColor(cAccent);
        goBg.setCornerRadius(dp(999));
        goBtn.setBackground(goBg);
        ColgramMenuChrome.attachSpringPress(goBtn);
        final String targetSid = live.sessionId;
        goBtn.setOnClickListener(v -> {
            if (targetSid == null || targetSid.isEmpty()) return;
            activeRequestSeq++;
            removeLiveObserver();
            if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) {
                ColgramAiEngine.getInstance().detachSheetUi(activeSession != null ? activeSession.id : "");
                setBusyUi(false);
            }
            ColgramAiChatStore.ChatSession switched = ColgramAiChatStore.switchSession(targetSid);
            if (switched != null) {
                activeSession = switched;
                attachActiveChatContext = false;
                updateHeaderForSession();
                updateContextPillUi();
                renderActiveSessionMessages();
            }
        });
        banner.addView(goBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));

        TextView stopBtn = new TextView(act);
        stopBtn.setText("Стоп");
        stopBtn.setTextColor(isDark ? 0xFFFDA4AF : 0xFFBE123C);
        stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        stopBtn.setTypeface(AndroidUtilities.bold());
        stopBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable stopBg = new GradientDrawable();
        stopBg.setColor(isDark ? 0x26F43F5E : 0x16E11D48);
        stopBg.setCornerRadius(dp(999));
        stopBg.setStroke(dp(1), 0x44E11D48);
        stopBtn.setBackground(stopBg);
        ColgramMenuChrome.attachSpringPress(stopBtn);
        stopBtn.setOnClickListener(v -> {
            ColgramAiEngine.getInstance().cancelCurrent();
            if (activeLiveBannerView != null) {
                messagesContainer.removeView(activeLiveBannerView);
                activeLiveBannerView = null;
            }
            setOrbState(ColgramAiOrbView.State.IDLE);
            Activity curAct = resolveValidActivity(parentFragment);
            if (curAct != null) {
                statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(curAct));
            }
        });
        banner.addView(stopBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        activeLiveBannerView = banner;
        messagesContainer.addView(banner, 0, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 8));
    }

    private void attachToLiveGeneration(ColgramAiEngine.ActiveGenerationSnapshot live) {
        if (live == null || activeSession == null) return;
        final String sid = activeSession.id;
        final long myLiveSeq = ++activeRequestSeq;

        final View[] liveRowRef = new View[1];
        final TextView[] liveAnsRef = new TextView[1];
        final TextView[] liveFootRef = new TextView[1];
        final LinearLayout[] liveActRef = new LinearLayout[1];
        final View[] liveWaveRef = new View[1];
        boolean hasInitialText = live.accumulatedText != null && !live.accumulatedText.isEmpty();
        createStreamingAssistantCard(liveRowRef, liveAnsRef, liveFootRef, liveActRef, liveWaveRef, !hasInitialText);
        final CharSequence[] lastFormattedMd = {null};
        if (hasInitialText) {
            liveAnsRef[0].setVisibility(View.VISIBLE);
            liveAnsRef[0].setAlpha(1f);
            if (hasMarkdownOrMathMarkers(live.accumulatedText)) {
                CharSequence md = formatMarkdownSpans(live.accumulatedText);
                lastFormattedMd[0] = md;
                liveAnsRef[0].setText(md);
            } else {
                liveAnsRef[0].setText(live.accumulatedText);
            }
        }
        setBusyUi(true);
        if (live.stageLabel != null && !live.stageLabel.isEmpty()) {
            statusLine.setText(live.stageLabel);
        }
        setOrbState(parseOrbState(live.orbStateName));
        ColgramAiEngine.getInstance().attachSheetUi(sid);

        final String[] pendingLiveText = {null};
        final boolean[] flushScheduled = {false};
        final long[] lastFlushMs = {0L};
        final long[] lastMdFormatMs = {hasInitialText ? android.os.SystemClock.uptimeMillis() : 0L};
        final Runnable flushRunnable = () -> {
            flushScheduled[0] = false;
            if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myLiveSeq
                    || activeSession == null || !sid.equals(activeSession.id)) return;
            String snap = pendingLiveText[0];
            if (snap == null) return;
            pendingLiveText[0] = null;
            stopThinkingPulse();
            if (liveWaveRef[0] != null && liveWaveRef[0].getVisibility() != View.GONE) {
                liveWaveRef[0].setVisibility(View.GONE);
            }
            if (liveAnsRef[0].getVisibility() != View.VISIBLE) {
                liveAnsRef[0].setVisibility(View.VISIBLE);
                liveAnsRef[0].setAlpha(1f);
            }
            long now = android.os.SystemClock.uptimeMillis();
            lastFlushMs[0] = now;
            if (hasMarkdownOrMathMarkers(snap)) {
                if (lastFormattedMd[0] == null || (now - lastMdFormatMs[0] >= 320L)) {
                    lastMdFormatMs[0] = now;
                    CharSequence md = formatMarkdownSpans(snap);
                    lastFormattedMd[0] = md;
                    liveAnsRef[0].setText(md);
                }
            } else {
                lastFormattedMd[0] = null;
                liveAnsRef[0].setText(snap);
            }
            scrollToBottomIfNearBottom();
        };
        liveStreamFlushRunnable = flushRunnable;

        liveGenerationObserver = new ColgramAiEngine.GenerationObserver() {
            @Override
            public void onGenerationUpdated(ColgramAiEngine.ActiveGenerationSnapshot snap) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myLiveSeq
                            || activeSession == null || snap == null
                            || !sid.equals(snap.sessionId)) {
                        return;
                    }
                    if (!snap.running) return;
                    if (snap.stageLabel != null && !snap.stageLabel.isEmpty()) {
                        statusLine.setText(snap.stageLabel);
                    }
                    setOrbState(parseOrbState(snap.orbStateName));
                    Activity curAct = resolveValidActivity(parentFragment);
                    if (snap.isThinking && curAct != null && !ColgramAiConfig.isThinkingEnabled(curAct)) {
                        statusLine.setText("Думаю…");
                        return;
                    }
                    if (snap.accumulatedText != null && !snap.accumulatedText.isEmpty()) {
                        pendingLiveText[0] = snap.accumulatedText;
                        if (!flushScheduled[0]) {
                            flushScheduled[0] = true;
                            long elapsed = android.os.SystemClock.uptimeMillis() - lastFlushMs[0];
                            if (lastFlushMs[0] == 0L || elapsed >= STREAM_UI_THROTTLE_MS) {
                                messagesContainer.postOnAnimation(flushRunnable);
                            } else {
                                messagesContainer.postDelayed(flushRunnable, STREAM_UI_THROTTLE_MS - elapsed);
                            }
                        }
                    }
                });
            }

            @Override
            public void onGenerationCompleted(String sessionId, long boundDialogId, String sessionTitle,
                                              String userQuery, String finalText, String footerInfo,
                                              boolean stoppedByUser, boolean backgrounded) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myLiveSeq
                            || activeSession == null || !sid.equals(sessionId)) {
                        return;
                    }
                    removeLiveObserver();
                    stopThinkingPulse();
                    if (liveWaveRef[0] != null) liveWaveRef[0].setVisibility(View.GONE);
                    liveAnsRef[0].setVisibility(View.VISIBLE);
                    liveAnsRef[0].setAlpha(1f);
                    setBusyUi(false);
                    setOrbState(ColgramAiOrbView.State.IDLE);
                    String body = finalText == null ? "" : finalText;
                    liveAnsRef[0].setText(formatMarkdownSpans(body));
                    lastFooterTelemetry = footerInfo == null ? "" : footerInfo;
                    Activity curAct = resolveValidActivity(parentFragment);
                    applyTelemetryFooter(liveFootRef[0], footerInfo, curAct);
                    if (curAct != null) {
                        statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(curAct));
                    }
                    populateAnswerActions(liveActRef[0], body, false, false, userQuery);
                    scrollToBottomSmooth();
                });
            }

            @Override
            public void onGenerationFailed(String sessionId, long boundDialogId, String errorMessage, boolean backgrounded) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myLiveSeq
                            || activeSession == null || !sid.equals(sessionId)) {
                        return;
                    }
                    removeLiveObserver();
                    stopThinkingPulse();
                    if (liveWaveRef[0] != null) liveWaveRef[0].setVisibility(View.GONE);
                    liveAnsRef[0].setVisibility(View.VISIBLE);
                    liveAnsRef[0].setAlpha(1f);
                    setBusyUi(false);
                    setOrbState(ColgramAiOrbView.State.IDLE);
                    String msg = (errorMessage != null && !errorMessage.isEmpty()) ? errorMessage : "Ошибка генерации";
                    statusLine.setText(msg);
                    liveAnsRef[0].setText(msg);
                });
            }
        };
        ColgramAiEngine.getInstance().addGenerationObserver(liveGenerationObserver);
    }

    private static ColgramAiOrbView.State parseOrbState(String name) {
        if (name == null || name.isEmpty() || "IDLE".equals(name)) {
            return ColgramAiOrbView.State.IDLE;
        }
        if ("VISION".equals(name)) return ColgramAiOrbView.State.VISION;
        if ("SEARCHING".equals(name)) return ColgramAiOrbView.State.SEARCHING;
        if ("FLYING".equals(name)) return ColgramAiOrbView.State.FLYING;
        return ColgramAiOrbView.State.THINKING;
    }

    private void addHeroEmptyState() {
        Context ctx = messagesContainer.getContext();
        LinearLayout hero = new LinearLayout(ctx);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(dp(8), dp(26), dp(8), dp(12));

        FrameLayout orbWrap = new FrameLayout(ctx);
        GradientDrawable ring = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{ACCENT_CRIMSON, ACCENT_AMBER}
        );
        ring.setShape(GradientDrawable.OVAL);
        orbWrap.setBackground(ring);
        orbWrap.setPadding(dp(3), dp(3), dp(3), dp(3));
        ImageView ava = new ImageView(ctx);
        ColgramAeroStyler.applyKolitiAvatar(ava);
        ava.setScaleType(ImageView.ScaleType.CENTER_CROP);
        orbWrap.addView(ava, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        hero.addView(orbWrap, LayoutHelper.createLinear(64, 64, 0, 0, 0, 14));

        TextView heading = new TextView(ctx);
        heading.setText("Чем я могу помочь?");
        heading.setTextColor(cTextPrimary);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21f);
        heading.setTypeface(AndroidUtilities.bold());
        heading.setGravity(Gravity.CENTER);
        hero.addView(heading, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        TextView sub = new TextView(ctx);
        sub.setText(chatActivity != null && attachActiveChatContext
                ? "Подключён контекст «" + shorten(ColgramAiChatBridge.resolveChatTitle(chatActivity), 24) + "»"
                : "Спроси о чём угодно — код, математика, анализ чата, фото и поиск");
        sub.setTextColor(cTextSecondary);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        sub.setGravity(Gravity.CENTER);
        hero.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        emptyStateView = hero;
        messagesContainer.addView(hero, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    private void showChatHistorySheet(Activity act) {
        if (cleanedUp.get() || act == null || act.isFinishing() || act.isDestroyed()) return;
        dismissTrackedDialog(activeHistorySheetRef);
        final List<ColgramAiChatStore.ChatSession> all = ColgramAiChatStore.listSessions();
        BottomSheet histSheet = new BottomSheet(act, false);
        activeHistorySheetRef = new java.lang.ref.WeakReference<>(histSheet);
        histSheet.setOnDismissListener(d -> {
            if (activeHistorySheetRef.get() == histSheet) {
                activeHistorySheetRef.clear();
            }
        });

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(16));
        ColgramAeroStyler.applyFlagshipSheetChrome(histSheet, box, pal);

        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        TextView title = new TextView(act);
        title.setText("Чаты Koliti (" + all.size() + ")");
        title.setTextColor(cTextPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
        title.setTypeface(AndroidUtilities.bold());
        top.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView newBtn = new TextView(act);
        newBtn.setText("+ Новый чат");
        newBtn.setTextColor(Color.WHITE);
        newBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        newBtn.setTypeface(AndroidUtilities.bold());
        newBtn.setPadding(dp(14), dp(7), dp(14), dp(7));
        GradientDrawable nbBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{ACCENT_CRIMSON, ACCENT_CORAL});
        nbBg.setCornerRadius(dp(999));
        newBtn.setBackground(nbBg);
        ColgramMenuChrome.attachSpringPress(newBtn);
        newBtn.setOnClickListener(v -> {
            histSheet.dismiss();
            startNewChatSession(act);
        });
        top.addView(newBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

        ScrollView listScroll = new ScrollView(act);
        LinearLayout listCol = new LinearLayout(act);
        listCol.setOrientation(LinearLayout.VERTICAL);
        listScroll.addView(listCol, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        SimpleDateFormat fmt = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault());
        for (ColgramAiChatStore.ChatSession s : all) {
            boolean isCurrent = activeSession != null && s.id.equals(activeSession.id);
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(13), dp(11), dp(10), dp(11));
            GradientDrawable rBg = new GradientDrawable();
            rBg.setColor(isCurrent ? (isDark ? 0x24E11D48 : 0x14E11D48) : cCard);
            rBg.setCornerRadius(dp(15));
            rBg.setStroke(dp(1), isCurrent ? 0x66E11D48 : cBorder);
            row.setBackground(rBg);

            LinearLayout info = new LinearLayout(act);
            info.setOrientation(LinearLayout.VERTICAL);
            row.addView(info, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

            TextView t = new TextView(act);
            t.setText(shorten(s.title, 34));
            t.setTextColor(isCurrent ? ACCENT_CRIMSON : cTextPrimary);
            t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            t.setTypeface(AndroidUtilities.bold());
            t.setMaxLines(1);
            t.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(t);

            String scopeTag = s.boundDialogId != 0L && !s.boundChatTitle.isEmpty()
                    ? "Контекст: " + shorten(s.boundChatTitle, 18) + " • "
                    : "Свободный • ";
            TextView meta = new TextView(act);
            meta.setText(scopeTag + s.messages.size() + " соо • " + fmt.format(new Date(s.updatedAtMs > 0 ? s.updatedAtMs : s.createdAtMs)));
            meta.setTextColor(cTextSecondary);
            meta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            info.addView(meta, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            ImageView del = makeIconBtn(act, R.drawable.msg_delete, Color.TRANSPARENT, cTextSecondary);
            del.setOnClickListener(v -> {
                if (ColgramAiEngine.getInstance().isGeneratingForSession(s.id)) {
                    ColgramAiEngine.getInstance().cancelCurrent();
                }
                ColgramAiChatStore.deleteSession(s.id);
                if (activeSession != null && activeSession.id.equals(s.id)) {
                    activeRequestSeq++;
                    activeSession = ColgramAiChatStore.getOrCreateActiveSession();
                    attachActiveChatContext = false;
                    setBusyUi(false);
                    setOrbState(ColgramAiOrbView.State.IDLE);
                    updateHeaderForSession();
                    updateContextPillUi();
                    renderActiveSessionMessages();
                }
                histSheet.dismiss();
                if (!cleanedUp.get() && sheet.isShowing() && !act.isFinishing() && !act.isDestroyed()) {
                    showChatHistorySheet(act);
                }
            });
            row.addView(del, LayoutHelper.createLinear(34, 34));

            ColgramMenuChrome.attachSpringPress(row);
            row.setOnClickListener(v -> {
                activeRequestSeq++;
                removeLiveObserver();
                if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) {
                    ColgramAiEngine.getInstance().detachSheetUi(activeSession != null ? activeSession.id : "");
                    setBusyUi(false);
                }
                activeSession = ColgramAiChatStore.switchSession(s.id);
                attachActiveChatContext = false;
                updateHeaderForSession();
                updateContextPillUi();
                renderActiveSessionMessages();
                histSheet.dismiss();
            });
            listCol.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        int maxH = Math.min(dp(420), (int) (AndroidUtilities.displaySize.y * 0.55f));
        box.addView(listScroll, new LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, Math.min(maxH, Math.max(dp(120), all.size() * dp(74)))));
        histSheet.setCustomView(box);
        if (!act.isFinishing() && !act.isDestroyed()) {
            try {
                histSheet.show();
            } catch (Throwable ignored) {}
        }
    }

    private void submitPrompt(String query) {
        submitPromptInternal(query, true);
    }

    private void submitPromptInternal(String query, boolean renderUserBubble) {
        submitPromptWithCard(query, renderUserBubble, null, null, null, null, null);
    }

    private void submitPromptWithCard(
            String query,
            boolean renderUserBubble,
            View preCreatedRow,
            TextView preCreatedAns,
            TextView preCreatedFoot,
            LinearLayout preCreatedActions,
            View preCreatedWave
    ) {
        Activity act = parentFragment != null ? parentFragment.getParentActivity() : LaunchActivity.instance;
        if (act == null || act.isFinishing() || act.isDestroyed()
                || cleanedUp.get() || !sheet.isShowing()
                || query == null || query.trim().isEmpty()) return;

        if (emptyStateView != null) {
            messagesContainer.removeView(emptyStateView);
            emptyStateView = null;
        }
        removeLiveObserver();

        List<String> mediaCopy = new ArrayList<>(attachedPaths);
        attachedPaths.clear();
        refreshAttachmentStrip();

        final List<ColgramAiContextEngine.ConversationTurn> preSubmitTurns =
                (activeSession != null && !activeSession.messages.isEmpty())
                        ? ColgramAiChatStore.toConversationTurns(activeSession, 10)
                        : Collections.emptyList();

        View addedUserBubble = null;
        if (renderUserBubble) {
            int beforeCount = messagesContainer.getChildCount();
            addUserBubble(query, mediaCopy);
            if (messagesContainer.getChildCount() > beforeCount) {
                addedUserBubble = messagesContainer.getChildAt(messagesContainer.getChildCount() - 1);
            }
            if (activeSession != null) {
                ColgramAiChatStore.appendMessage(activeSession.id, "user", query, "", mediaCopy);
                updateHeaderForSession();
            }
        }

        final boolean[] ttsWarmedForTurn = {false};

        final View[] cardRowRef = new View[]{preCreatedRow};
        final TextView[] answerViewRef = new TextView[]{preCreatedAns};
        final TextView[] footerViewRef = new TextView[]{preCreatedFoot};
        final LinearLayout[] cardActionsRef = new LinearLayout[]{preCreatedActions};
        final View[] typingWaveRef = new View[]{preCreatedWave};
        if (answerViewRef[0] == null) {
            createStreamingAssistantCard(cardRowRef, answerViewRef, footerViewRef, cardActionsRef, typingWaveRef, true);
        }
        final View userBubbleForTurn = addedUserBubble;
        pendingUserBubbleView = userBubbleForTurn;
        pendingUserBubbleText = renderUserBubble ? query : "";
        pendingAssistantCardView = cardRowRef[0];
        activeRequestHasTokens = false;

        setBusyUi(true);
        setOrbState(ColgramAiOrbView.State.THINKING);
        final long myReqSeq = ++activeRequestSeq;

        final int account = chatActivity != null
                ? chatActivity.getCurrentAccount()
                : (parentFragment != null ? parentFragment.getCurrentAccount() : UserConfig.selectedAccount);
        long dialogId = chatActivity != null ? chatActivity.getDialogId() : 0L;
        boolean hasChat = chatActivity != null;
        boolean forceChat = hasChat && attachActiveChatContext;
        final String activeSessionId = activeSession != null ? activeSession.id : "";
        final String activeSessionTitle = activeSession != null ? activeSession.title : "";
        final long activeBoundDialogId = activeSession != null ? activeSession.boundDialogId : 0L;

        // Lightweight pre-plan (<0.05ms in-memory) so generic messages inside a chat do not dump
        // thousands of characters automatically; planAutonomousIntent auto-attaches when relevant.
        ColgramAiContextEngine.IntentPlan prePlan = ColgramAiContextEngine.planAutonomousIntent(
                query,
                ColgramAiContextEngine.AssistantMode.AUTO,
                !mediaCopy.isEmpty(),
                hasChat,
                false
        );
        boolean needActiveChat = forceChat || (hasChat && prePlan.shouldUseActiveChatContext);
        boolean needCrossChat = prePlan.shouldIncludeCrossChat && ColgramAiConfig.isCrossChatRagEnabled(act);
        boolean needDialogDir = ColgramAiAgentTools.queryNeedsDialogDirectory(query, "")
                || queryContainsPronounRef(query);

        String title = needActiveChat ? ColgramAiChatBridge.resolveContextTitle(parentFragment, chatActivity) : "";
        String activeMeta = needActiveChat ? ColgramAiChatBridge.collectActiveChatMetadata(chatActivity) : "";
        List<ColgramAiContextEngine.ChatSnippet> activeSnippetsMem = needActiveChat
                ? ColgramAiChatBridge.collectActiveChatSnippets(chatActivity, 60, false)
                : new ArrayList<>();
        List<ColgramAiContextEngine.ChatSnippet> crossSnippets = needCrossChat
                ? ColgramAiChatBridge.collectCrossChatSnippets(account, dialogId, 45)
                : new ArrayList<>();
        List<String> recentMedia = (needActiveChat && prePlan.shouldAutoGrabMedia)
                ? ColgramAiChatBridge.collectRecentChatMediaPaths(chatActivity, 2)
                : new ArrayList<>();
        String dialogDirectory = needDialogDir
                ? ColgramAiChatBridge.collectDialogDirectorySummary(account, dialogId, 22)
                : "";

        final ColgramAiContextEngine.IntentPlan[] resolvedPlanHolder = new ColgramAiContextEngine.IntentPlan[1];
        final ColgramAiAgentTools.InstalledPluginResult[] installedPluginHolder = new ColgramAiAgentTools.InstalledPluginResult[1];
        final boolean[] directActionFired = {false};
        final boolean[] songChosenByLlm = {false};
        final String[] deliveredChatTarget = {""};
        final long[] engineReqIdRef = {0L};
        final String[] pendingStreamText = {null};
        final boolean[] streamUiFlushScheduled = {false};
        final boolean[] firstTokenRendered = {false};
        final long[] lastFlushMs = {0L};
        final long[] lastMdFormatMs = {0L};
        final CharSequence[] lastFormattedMd = {null};
        final Runnable streamUiFlushRunnable = () -> {
            streamUiFlushScheduled[0] = false;
            if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myReqSeq) return;
            String snap = pendingStreamText[0];
            if (snap == null) return;
            pendingStreamText[0] = null;
            stopThinkingPulse();
            if (typingWaveRef[0] != null && typingWaveRef[0].getVisibility() != View.GONE) {
                typingWaveRef[0].setVisibility(View.GONE);
            }
            if (answerViewRef[0].getVisibility() != View.VISIBLE) {
                answerViewRef[0].setVisibility(View.VISIBLE);
                answerViewRef[0].setAlpha(1f);
            }
            long nowMs = android.os.SystemClock.uptimeMillis();
            lastFlushMs[0] = nowMs;
            if (hasMarkdownOrMathMarkers(snap)) {
                if (lastFormattedMd[0] == null || (nowMs - lastMdFormatMs[0] >= 320L)) {
                    lastMdFormatMs[0] = nowMs;
                    CharSequence md = formatMarkdownSpans(snap);
                    lastFormattedMd[0] = md;
                    answerViewRef[0].setText(md);
                }
            } else {
                lastFormattedMd[0] = null;
                answerViewRef[0].setText(snap);
            }
            scrollToBottomIfNearBottom();
        };

        ColgramAiEngine.ToolExecutor toolExecutor = normalizedAction -> {
            final ColgramAiEngine.ToolResult[] resHolder = new ColgramAiEngine.ToolResult[1];
            final CountDownLatch latch = new CountDownLatch(1);
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    resHolder[0] = ColgramAiChatBridge.executeToolWithResult(parentFragment, act, account, normalizedAction);
                } catch (Throwable err) {
                    resHolder[0] = new ColgramAiEngine.ToolResult(false, false, false, normalizedAction, "",
                            "Ошибка выполнения: " + (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()));
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(4500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return resHolder[0] != null ? resHolder[0]
                    : new ColgramAiEngine.ToolResult(false, false, false, normalizedAction, "", "Таймаут выполнения инструмента.");
        };

        final ColgramAiEngine.ResponseListener responseListener = new ColgramAiEngine.ResponseListener() {
            @Override
            public void onPlanResolved(ColgramAiContextEngine.IntentPlan plan) {
                if (engineReqIdRef[0] == 0L) {
                    engineReqIdRef[0] = ColgramAiEngine.getInstance().getCurrentRequestId();
                }
                if (cleanedUp.get() || activeRequestSeq != myReqSeq) return;
                resolvedPlanHolder[0] = plan;
                if (plan.resolvedMode == ColgramAiContextEngine.AssistantMode.VISION) {
                    setOrbState(ColgramAiOrbView.State.VISION);
                } else if (plan.shouldSearchWeb) {
                    setOrbState(ColgramAiOrbView.State.SEARCHING);
                } else {
                    setOrbState(ColgramAiOrbView.State.THINKING);
                }
            }

            @Override
            public void onToolResult(ColgramAiEngine.ToolResult result) {
                if (result == null || cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myReqSeq) return;
                if (result.ok) {
                    if ("SING_SONG".equals(result.toolName)) {
                        songChosenByLlm[0] = true;
                        return;
                    }
                    directActionFired[0] = true;
                    if ("SEND_TO_CHAT".equals(result.toolName) && !result.resolvedTarget.isEmpty()) {
                        deliveredChatTarget[0] = result.resolvedTarget;
                    }
                    if (result.dismissSheetOnFinish) {
                        AndroidUtilities.runOnUIThread(() -> {
                            try {
                                sheet.dismiss();
                            } catch (Throwable ignored) {}
                        }, 320L);
                    }
                }
            }

            @Override
            public void onDirectUiAction(String uiAction) {
                if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myReqSeq) return;
                if ("SING_SONG".equals(uiAction)) {
                    songChosenByLlm[0] = true;
                    return;
                }
                if (uiAction != null && !uiAction.isEmpty()) {
                    boolean ok = ColgramAiChatBridge.executeInAppAction(parentFragment, act, account, uiAction);
                    if (ok) {
                        directActionFired[0] = true;
                    }
                    if (ok && (uiAction.startsWith("DRAFT_TO_CHAT:")
                            || uiAction.startsWith("OPEN_CHAT:")
                            || uiAction.startsWith("OPEN_"))) {
                        AndroidUtilities.runOnUIThread(() -> {
                            try {
                                sheet.dismiss();
                            } catch (Throwable ignored) {}
                        }, 300L);
                    }
                }
            }

            @Override
            public void onPluginInstalled(ColgramAiAgentTools.InstalledPluginResult plugin) {
                if (activeRequestSeq != myReqSeq) return;
                installedPluginHolder[0] = plugin;
            }

            @Override
            public void onStage(String stageLabel) {
                if (engineReqIdRef[0] == 0L) {
                    engineReqIdRef[0] = ColgramAiEngine.getInstance().getCurrentRequestId();
                }
                if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myReqSeq) return;
                statusLine.setText(stageLabel);
            }

            @Override
            public void onWebHits(List<ColgramAiWebSearch.SearchHit> hits) {
                if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myReqSeq) return;
                if (hits != null && !hits.isEmpty()) {
                    statusLine.setText("Анализирую " + hits.size() + " источников…");
                }
            }

            @Override
            public void onTokenDelta(String accumulatedVisibleText, boolean isThinking) {
                if (cleanedUp.get() || !sheet.isShowing() || activeRequestSeq != myReqSeq) return;
                if (isThinking && !ColgramAiConfig.isThinkingEnabled(act)) {
                    statusLine.setText("Думаю…");
                    return;
                }
                if (!isThinking && !ttsWarmedForTurn[0] && ColgramAiConfig.isVoiceOverEnabled(act)) {
                    ttsWarmedForTurn[0] = true;
                    ColgramKolitiVoice.warmUpNeuralTtsAsync(act, detectedUserLang, R.raw.koliti_user_voice_ref);
                }
                pendingStreamText[0] = accumulatedVisibleText;
                if (!firstTokenRendered[0]) {
                    firstTokenRendered[0] = true;
                    activeRequestHasTokens = true;
                    messagesContainer.removeCallbacks(streamUiFlushRunnable);
                    streamUiFlushRunnable.run();
                } else if (!streamUiFlushScheduled[0]) {
                    streamUiFlushScheduled[0] = true;
                    long elapsed = android.os.SystemClock.uptimeMillis() - lastFlushMs[0];
                    if (lastFlushMs[0] == 0L || elapsed >= STREAM_UI_THROTTLE_MS) {
                        messagesContainer.postOnAnimation(streamUiFlushRunnable);
                    } else {
                        messagesContainer.postDelayed(streamUiFlushRunnable, STREAM_UI_THROTTLE_MS - elapsed);
                    }
                }
            }

            @Override
            public void onFinished(String finalText, String footerInfo, boolean usedLocalModel) {
                if (activeRequestSeq != myReqSeq) return;
                if (cleanedUp.get() || !sheet.isShowing()) {
                    return;
                }
                messagesContainer.removeCallbacks(streamUiFlushRunnable);
                streamUiFlushScheduled[0] = false;
                pendingStreamText[0] = null;
                stopThinkingPulse();
                if (typingWaveRef[0] != null) typingWaveRef[0].setVisibility(View.GONE);
                answerViewRef[0].setVisibility(View.VISIBLE);
                answerViewRef[0].setAlpha(1f);
                pendingAssistantCardView = null;
                pendingUserBubbleView = null;
                pendingUserBubbleText = "";
                activeRequestHasTokens = false;
                setBusyUi(false);
                setOrbState(ColgramAiOrbView.State.IDLE);
                long myEngineReqId = engineReqIdRef[0] != 0L
                        ? engineReqIdRef[0]
                        : ColgramAiEngine.getInstance().getCurrentRequestId();
                boolean canPersistReply = myEngineReqId <= 0L
                        || ColgramAiEngine.getInstance().markReplyPersisted(myEngineReqId);
                ColgramAiContextEngine.IntentPlan plan = resolvedPlanHolder[0];

                if (songChosenByLlm[0]) {
                    if (cardRowRef[0] != null) {
                        messagesContainer.removeView(cardRowRef[0]);
                    }
                    String caption = (finalText != null && !finalText.trim().isEmpty())
                            ? finalText.trim()
                            : "Ладно, держи мою фирменную песню!";
                    String songFooter = "Koliti • Фирменная песня";
                    lastFooterTelemetry = footerInfo == null ? "" : footerInfo;
                    if (!activeSessionId.isEmpty() && canPersistReply) {
                        ColgramAiChatStore.appendMessage(activeSessionId, "assistant", caption, songFooter,
                                java.util.Collections.singletonList(ColgramKolitiVoice.MEDIA_TAG_SONG));
                    }
                    addKolitiAudioBubble(false, caption, songFooter, ColgramKolitiVoice.MEDIA_TAG_SONG, R.raw.koliti_song, null, true);
                    statusLine.setText("Koliti поёт свою песню…");
                    scrollToBottomSmooth();
                    return;
                }

                if (!usedLocalModel && !directActionFired[0] && plan != null && !plan.inAppAction.isEmpty()) {
                    statusLine.setText(plan.intentSummary);
                    answerViewRef[0].setText(formatMarkdownSpans(finalText));
                    footerViewRef[0].setText(footerInfo);
                    if (!activeSessionId.isEmpty() && canPersistReply) {
                        ColgramAiChatStore.appendMessage(activeSessionId, "assistant", finalText, footerInfo);
                    }
                    sheet.dismiss();
                    ColgramAiChatBridge.executeInAppAction(parentFragment, act, account, plan.inAppAction);
                    return;
                }

                String displayBody = finalText;
                ColgramAiAgentTools.InstalledPluginResult installedPlugin = installedPluginHolder[0];
                if (installedPlugin != null && installedPlugin.installed) {
                    String cmdHint = installedPlugin.command.isEmpty() ? "" : (" (команда ." + installedPlugin.command + ")");
                    displayBody = "Плагин «" + installedPlugin.displayName + "» (" + installedPlugin.fileName + ") создан и включён" + cmdHint + ".\n\n" + finalText;
                }

                boolean autoInsertDraft = !directActionFired[0] && plan != null && plan.shouldDraftIntoInput
                        && canWriteToActiveChat()
                        && displayBody != null && !displayBody.isEmpty() && displayBody.length() < 900;
                if (autoInsertDraft) {
                    ColgramAiChatBridge.insertDraftIntoChat(chatActivity, displayBody, false);
                    statusLine.setText("Вставлено в поле ввода");
                    Toast.makeText(act, "Текст вставлен в поле ввода", Toast.LENGTH_SHORT).show();
                } else {
                    statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
                }

                answerViewRef[0].setText(formatMarkdownSpans(displayBody));
                lastFooterTelemetry = footerInfo == null ? "" : footerInfo;
                applyTelemetryFooter(footerViewRef[0], footerInfo, act);
                if (!activeSessionId.isEmpty() && canPersistReply) {
                    ColgramAiChatStore.appendMessage(activeSessionId, "assistant", displayBody, footerInfo);
                }
                populateAnswerActions(cardActionsRef[0], displayBody, autoInsertDraft,
                        installedPlugin != null && installedPlugin.installed, query);
                if (ColgramAiConfig.isVoiceOverEnabled(act) && displayBody != null && !displayBody.trim().isEmpty()) {
                    ColgramKolitiVoice.speakReplyAsync(act, displayBody, detectedUserLang, R.raw.koliti_user_voice_ref,
                            (usedClone, file, note) -> AndroidUtilities.runOnUIThread(() -> {
                                updateVoiceOverPillUi(act);
                                if (!busyGenerating && note != null && !note.isEmpty()) {
                                    statusLine.setText(note);
                                }
                            }));
                }
                if (!deliveredChatTarget[0].isEmpty()) {
                    final String targetToOpen = deliveredChatTarget[0];
                    View openSentBtn = makeIconTextPill(act, R.drawable.msg_send, "Открыть «" + shorten(targetToOpen, 16) + "»",
                            isDark ? 0xFF0F3B2E : 0xFFD1FAE5,
                            isDark ? 0xFF34D399 : 0xFF047857);
                    openSentBtn.setOnClickListener(v -> {
                        sheet.dismiss();
                        ColgramAiChatBridge.executeInAppAction(parentFragment, act, account, "OPEN_CHAT:" + targetToOpen);
                    });
                    cardActionsRef[0].addView(openSentBtn, 0, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 30, 0, 0, 7, 0));
                }
                scrollToBottomSmooth();
            }

            @Override
            public void onError(String message) {
                if (activeRequestSeq != myReqSeq || cleanedUp.get() || !sheet.isShowing()) return;
                messagesContainer.removeCallbacks(streamUiFlushRunnable);
                streamUiFlushScheduled[0] = false;
                pendingStreamText[0] = null;
                stopThinkingPulse();
                if (typingWaveRef[0] != null) typingWaveRef[0].setVisibility(View.GONE);
                pendingAssistantCardView = null;
                pendingUserBubbleView = null;
                pendingUserBubbleText = "";
                activeRequestHasTokens = false;
                setBusyUi(false);
                setOrbState(ColgramAiOrbView.State.IDLE);
                statusLine.setText(message);
                if (!firstTokenRendered[0]) {
                    if (cardRowRef[0] != null) {
                        messagesContainer.removeView(cardRowRef[0]);
                    }
                    if (renderUserBubble) {
                        if (userBubbleForTurn != null) {
                            messagesContainer.removeView(userBubbleForTurn);
                        }
                        if (!activeSessionId.isEmpty()) {
                            ColgramAiChatStore.removeTrailingUnansweredUserMessage(activeSessionId, query);
                        }
                    }
                    Toast.makeText(act, message, Toast.LENGTH_SHORT).show();
                } else {
                    answerViewRef[0].setVisibility(View.VISIBLE);
                    answerViewRef[0].setAlpha(1f);
                    answerViewRef[0].setText(message);
                }
            }
        };

        // Run SQLite messages_v2 backfill strictly off the UI thread whenever the current chat is linked.
        if (needActiveChat && activeSnippetsMem.size() < 25) {
            final ChatActivity chatRef = chatActivity;
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                if (cleanedUp.get() || activeRequestSeq != myReqSeq) return;
                List<ColgramAiContextEngine.ChatSnippet> hydrated =
                        ColgramAiChatBridge.collectActiveChatSnippets(chatRef, 80, true);
                final List<ColgramAiContextEngine.ChatSnippet> finalSnippets =
                        (hydrated != null && !hydrated.isEmpty()) ? hydrated : activeSnippetsMem;
                if (cleanedUp.get() || activeRequestSeq != myReqSeq) return;
                ColgramAiEngine.Request req = new ColgramAiEngine.Request(
                        query,
                        ColgramAiContextEngine.AssistantMode.AUTO,
                        title,
                        activeMeta,
                        finalSnippets,
                        crossSnippets,
                        mediaCopy,
                        false,
                        hasChat,
                        forceChat,
                        recentMedia,
                        dialogDirectory,
                        toolExecutor,
                        activeSessionId
                );
                req.sessionTitle = activeSessionTitle;
                req.boundDialogId = activeBoundDialogId;
                if (!activeSessionId.isEmpty() && !ColgramAiEngine.getInstance().isBusy()) {
                    ColgramAiEngine.getInstance().setHistoryForSession(activeSessionId, preSubmitTurns);
                }
                ColgramAiEngine.getInstance().runRequest(act, req, responseListener);
                engineReqIdRef[0] = ColgramAiEngine.getInstance().getCurrentRequestId();
            });
        } else {
            ColgramAiEngine.Request req = new ColgramAiEngine.Request(
                    query,
                    ColgramAiContextEngine.AssistantMode.AUTO,
                    title,
                    activeMeta,
                    activeSnippetsMem,
                    crossSnippets,
                    mediaCopy,
                    false,
                    hasChat,
                    forceChat,
                    recentMedia,
                    dialogDirectory,
                    toolExecutor,
                    activeSessionId
            );
            req.sessionTitle = activeSessionTitle;
            req.boundDialogId = activeBoundDialogId;
            if (!activeSessionId.isEmpty() && !ColgramAiEngine.getInstance().isBusy()) {
                ColgramAiEngine.getInstance().setHistoryForSession(activeSessionId, preSubmitTurns);
            }
            ColgramAiEngine.getInstance().runRequest(act, req, responseListener);
            engineReqIdRef[0] = ColgramAiEngine.getInstance().getCurrentRequestId();
        }
    }

    private static boolean hasMarkdownOrMathMarkers(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '*' || c == '`' || c == '$' || c == '#' || c == '~' || c == '\\') {
                return true;
            }
        }
        return false;
    }

    private static boolean queryContainsPronounRef(String q) {
        if (q == null || q.isEmpty()) return false;
        String l = q.toLowerCase(Locale.ROOT);
        return l.contains("ему") || l.contains("ей") || l.contains("него")
                || l.contains("неё") || l.contains("нее") || l.contains("туда")
                || l.contains("ещё раз") || l.contains("еще раз");
    }

    private boolean canWriteToActiveChat() {
        return chatActivity != null
                && chatActivity.chatActivityEnterView != null
                && chatActivity.chatActivityEnterView.getVisibility() == View.VISIBLE
                && chatActivity.chatActivityEnterView.getEditField() != null;
    }

    private CharSequence formatMarkdownSpans(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String normalized = raw.replace("\r\n", "\n");
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = normalized.split("\n", -1);
        boolean inCodeBlock = false;
        boolean inMathBlock = false;
        StringBuilder mathBlockBuf = new StringBuilder();
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li];
            String trimmed = line.trim();

            // Fenced code blocks ```
            if (!inMathBlock && trimmed.startsWith("```")) {
                inCodeBlock = !inCodeBlock;
                continue;
            }
            if (inCodeBlock) {
                if (out.length() > 0) out.append('\n');
                int s = out.length();
                out.append("  ").append(line);
                out.setSpan(new TypefaceSpan("monospace"), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(cCodeFg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(cCodeBg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }

            // Multi-line display math blocks: $$ ... $$ or \[ ... \]
            if (inMathBlock) {
                if (trimmed.equals("$$") || trimmed.equals("\\]") || trimmed.endsWith("$$") || trimmed.endsWith("\\]")) {
                    String endPart = trimmed.replaceAll("(?:\\$\\$|\\\\\\])$", "").trim();
                    if (!endPart.isEmpty()) {
                        if (mathBlockBuf.length() > 0) mathBlockBuf.append(' ');
                        mathBlockBuf.append(endPart);
                    }
                    appendDisplayMathBlock(out, mathBlockBuf.toString());
                    mathBlockBuf.setLength(0);
                    inMathBlock = false;
                } else {
                    if (mathBlockBuf.length() > 0) mathBlockBuf.append(' ');
                    mathBlockBuf.append(trimmed);
                }
                continue;
            }

            // Single-line display math: $$...$$ or \[...\]
            if ((trimmed.startsWith("$$") && trimmed.endsWith("$$") && trimmed.length() > 4)
                    || (trimmed.startsWith("\\[") && trimmed.endsWith("\\]") && trimmed.length() > 4)) {
                String inner = trimmed.substring(2, trimmed.length() - 2).trim();
                appendDisplayMathBlock(out, inner);
                continue;
            }
            if (trimmed.equals("$$") || trimmed.equals("\\[")
                    || (trimmed.startsWith("$$") && !trimmed.substring(2).contains("$$"))
                    || (trimmed.startsWith("\\[") && !trimmed.contains("\\]"))) {
                inMathBlock = true;
                mathBlockBuf.setLength(0);
                String firstPart = trimmed.substring(2).trim();
                if (!firstPart.isEmpty()) mathBlockBuf.append(firstPart);
                continue;
            }

            if (out.length() > 0) out.append('\n');
            if (trimmed.startsWith("### ") || trimmed.startsWith("## ") || trimmed.startsWith("# ")) {
                String hdr = trimmed.replaceFirst("^#+\\s+", "");
                int s = out.length();
                appendInlineMarkdown(out, hdr);
                out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.08f), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("> ")) {
                int barStart = out.length();
                out.append("▎ ");
                out.setSpan(new ForegroundColorSpan(ACCENT_CRIMSON), barStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                int qStart = out.length();
                appendInlineMarkdown(out, trimmed.substring(2));
                out.setSpan(new StyleSpan(Typeface.ITALIC), qStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(cTextSecondary), qStart, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                out.append("• ");
                appendInlineMarkdown(out, trimmed.substring(2));
            } else {
                appendInlineMarkdown(out, line);
            }
        }
        if (inMathBlock && mathBlockBuf.length() > 0) {
            appendDisplayMathBlock(out, mathBlockBuf.toString());
        }
        return out;
    }

    private void appendDisplayMathBlock(SpannableStringBuilder out, String tex) {
        String rendered = ColgramAiContextEngine.renderLatexFormula(tex);
        if (rendered.isEmpty()) return;
        if (out.length() > 0) out.append('\n');
        int s = out.length();
        out.append("  ").append(rendered).append("  ");
        out.setSpan(new TypefaceSpan("serif"), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new RelativeSizeSpan(1.12f), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new ForegroundColorSpan(cMathFg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new BackgroundColorSpan(cMathBg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static final Pattern INLINE_MD = Pattern.compile(
            "(\\$\\$([^\\n]+?)\\$\\$|\\\\\\[([^\\n]+?)\\\\\\]|\\\\\\(([^\\n]+?)\\\\\\)|\\$([^$\\s\\n](?:[^$\\n]*?[^$\\s\\n])?)\\$|\\*\\*(.+?)\\*\\*|`([^`]+)`|~~([^~\n]+)~~|\\*([^*\n]+)\\*)"
    );

    private void appendInlineMarkdown(SpannableStringBuilder out, String text) {
        Matcher m = INLINE_MD.matcher(text);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) {
                appendPlainOrBareLatex(out, text.substring(last, m.start()));
            }
            int s = out.length();
            if (m.group(2) != null || m.group(3) != null || m.group(4) != null || m.group(5) != null) {
                String tex = m.group(2) != null ? m.group(2)
                        : (m.group(3) != null ? m.group(3)
                        : (m.group(4) != null ? m.group(4) : m.group(5)));
                String rendered = ColgramAiContextEngine.renderLatexFormula(tex);
                out.append(" ").append(rendered).append(" ");
                out.setSpan(new TypefaceSpan("serif"), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(cMathFg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(cMathBg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (m.group(6) != null) {
                appendInlineMarkdown(out, m.group(6));
                out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (m.group(7) != null) {
                out.append(" ").append(m.group(7)).append(" ");
                out.setSpan(new TypefaceSpan("monospace"), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(cCodeFg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new BackgroundColorSpan(cCodeBg), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (m.group(8) != null) {
                out.append(m.group(8));
                out.setSpan(new StrikethroughSpan(), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (m.group(9) != null) {
                out.append(m.group(9));
                out.setSpan(new StyleSpan(Typeface.ITALIC), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            last = m.end();
        }
        if (last < text.length()) {
            appendPlainOrBareLatex(out, text.substring(last));
        }
    }

    private void appendPlainOrBareLatex(SpannableStringBuilder out, String segment) {
        if (segment == null || segment.isEmpty()) return;
        if (segment.contains("\\frac{") || segment.contains("\\sqrt{") || segment.contains("\\pm")) {
            int s = out.length();
            out.append(ColgramAiContextEngine.renderLatexFormula(segment));
            out.setSpan(new TypefaceSpan("serif"), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            out.append(segment);
        }
    }

    private void syncCoreInstallBanner(Activity act) {
        if (act == null || coreInstallBanner == null) return;
        boolean localCoreReady = ColgramAiModelManager.resolveActiveModel(act).isReady()
                && !ColgramAiModelManager.needsEmbeddedUpgrade(act);
        boolean hasEmbedded = ColgramAiModelManager.hasEmbeddedAssets(act);
        ColgramAiModelManager.DownloadState st = ColgramAiModelManager.getDownloadState();
        boolean downloading = ColgramAiModelManager.isDownloading() || st.active;
        ColgramAiModels.ModelSpec activeSpec = ColgramAiModels.findById(ColgramAiConfig.getActiveModelId(act));

        if (localCoreReady && !downloading) {
            coreInstallBanner.setVisibility(View.GONE);
            if (!busyGenerating) {
                statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
            }
            return;
        }
        if (hasEmbedded && !downloading) {
            coreInstallBanner.setVisibility(View.GONE);
            if (!embeddedUnpackRequested) {
                embeddedUnpackRequested = true;
                ColgramAiModelManager.ensureEmbeddedReadyAsync(act, null);
            }
            return;
        }
        if (downloading) {
            if (st.extracting || ColgramAiModelManager.isExtractingEmbedded()) {
                coreInstallBanner.setVisibility(View.GONE);
                int pct = st.percent();
                if (!busyGenerating) {
                    statusLine.setText(pct >= 0 ? ("Обновление ядра • " + pct + "%") : "Обновление ядра…");
                }
                return;
            }
            coreInstallBanner.setVisibility(View.VISIBLE);
            coreInstallAction.setText("Пауза");
            coreInstallProgress.setVisibility(View.VISIBLE);
            int pct = st.percent();
            coreInstallProgress.setIndeterminate(pct < 0);
            if (pct >= 0) {
                coreInstallProgress.setProgress(pct);
            }
            String stage = st.phase.isEmpty() ? ("Загрузка " + activeSpec.title + "…") : st.phase;
            if (pct >= 0 && st.totalBytes > 0) {
                String sz = ColgramAiModelManager.formatSizeMb(st.downloadedBytes)
                        + "/" + ColgramAiModelManager.formatSizeMb(st.totalBytes);
                if (st.speedMbPerSec > 0.05) {
                    coreInstallText.setText(String.format(Locale.US, "%s • %d%% (%s • %.1f МБ/с)",
                            stage, pct, sz, st.speedMbPerSec));
                } else {
                    coreInstallText.setText(String.format(Locale.US, "%s • %d%% (%s)", stage, pct, sz));
                }
            } else {
                coreInstallText.setText(stage);
            }
            if (!busyGenerating) {
                statusLine.setText(pct >= 0 ? ("Загрузка Koliti • " + pct + "%") : "Загрузка Koliti…");
            }
            return;
        }

        // Lite APK, not currently downloading
        coreInstallBanner.setVisibility(View.VISIBLE);
        long partialBytes = ColgramAiModelManager.getPartialBytes(act, activeSpec);
        boolean hasErr = !TextUtils.isEmpty(st.lastError) && !st.pausedByUser
                && (st.modelId.isEmpty() || st.modelId.equals(activeSpec.id));
        if (partialBytes > 0L) {
            long total = activeSpec.approxModelBytes > 0L ? activeSpec.approxModelBytes : partialBytes;
            int pct = (int) Math.min(99L, (partialBytes * 100L) / Math.max(1L, total));
            coreInstallProgress.setVisibility(View.VISIBLE);
            coreInstallProgress.setIndeterminate(false);
            coreInstallProgress.setProgress(pct);
            coreInstallText.setText((hasErr ? (shorten(st.lastError, 26) + " • ") : "Пауза • ")
                    + ColgramAiModelManager.formatSizeMb(partialBytes) + "/" + ColgramAiModelManager.formatSizeMb(total));
            coreInstallAction.setText("Продолжить");
        } else if (hasErr) {
            coreInstallProgress.setVisibility(View.GONE);
            coreInstallText.setText(shorten(st.lastError, 52));
            coreInstallAction.setText("Повторить");
        } else {
            coreInstallProgress.setVisibility(View.GONE);
            coreInstallText.setText(activeSpec.title + " • " + ColgramAiModelManager.formatSizeMb(activeSpec.approxModelBytes) + " + Vision");
            coreInstallAction.setText("Установить");
        }
        if (!busyGenerating) {
            statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
        }
    }

    private void triggerCoreDownload(Activity act) {
        if (ColgramAiModelManager.isDownloading()) {
            ColgramAiModelManager.cancelDownload();
            syncCoreInstallBanner(act);
            return;
        }
        ColgramAiModels.ModelSpec activeSpec = ColgramAiModels.findById(ColgramAiConfig.getActiveModelId(act));
        final Context appCtx = act.getApplicationContext() != null ? act.getApplicationContext() : act;
        ColgramAiModelManager.startDownloadAsync(appCtx, activeSpec, true, new ColgramAiModelManager.DownloadListener() {
            @Override
            public void onProgress(String stage, long downloadedBytes, long totalBytes, double speedMbSec) {
                // Live UI progress pushed via global downloadObserver
            }

            @Override
            public void onComplete(boolean success, String message) {
                AndroidUtilities.runOnUIThread(() -> {
                    Activity curAct = resolveValidActivity(parentFragment);
                    if (curAct != null) {
                        Toast.makeText(curAct, success ? ("Готово: " + activeSpec.title) : message, Toast.LENGTH_LONG).show();
                    }
                    if (!cleanedUp.get() && curAct != null) {
                        syncCoreInstallBanner(curAct);
                    }
                });
            }
        });
    }

    private void syncPulseAnimators(boolean windowVisible) {
        Context ctx = liveDot != null ? liveDot.getContext() : null;
        boolean allow = windowVisible
                && !cleanedUp.get()
                && !ApplicationLoader.mainInterfacePaused
                && !org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx)
                && !org.colgram.core.ColgramPowerGuard.isThermalThrottled(ctx);
        if (dotPulseAnimator != null) {
            if (allow) {
                if (dotPulseAnimator.isPaused()) dotPulseAnimator.resume();
                else if (!dotPulseAnimator.isStarted()) dotPulseAnimator.start();
            } else if (dotPulseAnimator.isRunning()) {
                dotPulseAnimator.pause();
            }
        } else if (allow && busyGenerating) {
            startDotPulse();
        }
        if (thinkingPulseAnimator != null) {
            if (allow) {
                if (thinkingPulseAnimator.isPaused()) thinkingPulseAnimator.resume();
                else if (!thinkingPulseAnimator.isStarted()) thinkingPulseAnimator.start();
            } else if (thinkingPulseAnimator.isRunning()) {
                thinkingPulseAnimator.pause();
            }
        }
    }

    private void startDotPulse() {
        stopDotPulse();
        if (liveDot == null) return;
        Context ctx = liveDot.getContext();
        if (!busyGenerating
                || !ColgramMenuChrome.canRunRichMotion(ctx)
                || ApplicationLoader.mainInterfacePaused) {
            liveDot.setAlpha(1.0f);
            return;
        }
        final long[] lastDotFrameMs = new long[]{0L};
        dotPulseAnimator = ValueAnimator.ofFloat(0.6f, 1.0f);
        dotPulseAnimator.setDuration(1400L);
        dotPulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        dotPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        dotPulseAnimator.setInterpolator(new LinearInterpolator());
        dotPulseAnimator.addUpdateListener(a -> {
            if (liveDot == null || !busyGenerating
                    || liveDot.getWindowVisibility() != View.VISIBLE
                    || ApplicationLoader.mainInterfacePaused
                    || !org.colgram.core.ColgramOptimizer.snapshotMotionState(liveDot.getContext())) {
                stopDotPulse();
                if (liveDot != null) liveDot.setAlpha(1.0f);
                return;
            }
            long stepMs = Math.max(50L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(liveDot.getContext()));
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastDotFrameMs[0] < stepMs) return;
            lastDotFrameMs[0] = now;
            float v = (float) a.getAnimatedValue();
            liveDot.setAlpha(v);
        });
        dotPulseAnimator.start();
    }

    private void stopDotPulse() {
        if (dotPulseAnimator != null) {
            dotPulseAnimator.cancel();
            dotPulseAnimator = null;
        }
    }

    private void startThinkingPulse(View target) {
        stopThinkingPulse();
        Context ctx = target != null ? target.getContext() : null;
        if (target == null
                || !ColgramMenuChrome.canRunRichMotion(ctx)
                || ApplicationLoader.mainInterfacePaused) {
            if (target != null) target.setAlpha(1.0f);
            return;
        }
        final long[] lastFrameMs = new long[]{0L};
        thinkingPulseAnimator = ValueAnimator.ofFloat(0.45f, 1.0f);
        thinkingPulseAnimator.setDuration(680L);
        thinkingPulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        thinkingPulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        thinkingPulseAnimator.addUpdateListener(a -> {
            if (target.getWindowVisibility() != View.VISIBLE
                    || ApplicationLoader.mainInterfacePaused
                    || !org.colgram.core.ColgramOptimizer.snapshotMotionState(target.getContext())) {
                stopThinkingPulse();
                target.setAlpha(1.0f);
                return;
            }
            long stepMs = Math.max(50L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(target.getContext()));
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastFrameMs[0] < stepMs) return;
            lastFrameMs[0] = now;
            target.setAlpha((float) a.getAnimatedValue());
        });
        thinkingPulseAnimator.start();
    }

    private void stopThinkingPulse() {
        if (thinkingPulseAnimator != null) {
            thinkingPulseAnimator.cancel();
            thinkingPulseAnimator = null;
        }
    }

    private void setBusyUi(boolean busy) {
        this.busyGenerating = busy;
        if (sendButton != null) {
            sendButton.setImageResource(busy ? R.drawable.msg_cancel : R.drawable.msg_send);
        }
        if (liveDot != null && liveDot.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) liveDot.getBackground()).setColor(busy ? 0xFF38BDF8 : ACCENT_EMERALD);
        }
        if (busy) {
            startDotPulse();
        } else {
            stopDotPulse();
            if (liveDot != null) liveDot.setAlpha(1.0f);
        }
    }

    private static final class StagedExternalUri {
        final Uri uri;
        final AssetFileDescriptor afd;
        final ParcelFileDescriptor pfd;
        final String displayName;
        final long knownSize;

        StagedExternalUri(Uri uri, AssetFileDescriptor afd, ParcelFileDescriptor pfd, String displayName, long knownSize) {
            this.uri = uri;
            this.afd = afd;
            this.pfd = pfd;
            this.displayName = displayName;
            this.knownSize = knownSize;
        }

        void closeQuietly() {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static final class RecentChatAttachment {
        final String path;
        final String displayName;
        final String subtitle;
        final int iconRes;

        RecentChatAttachment(String path, String displayName, String subtitle, int iconRes) {
            this.path = path;
            this.displayName = displayName;
            this.subtitle = subtitle;
            this.iconRes = iconRes;
        }
    }

    private void submitComposerPrompt() {
        if (promptInput == null) return;
        long nowClick = android.os.SystemClock.elapsedRealtime();
        if (nowClick - lastSendClickElapsedMs < 350L) {
            return;
        }
        String q = promptInput.getText().toString().trim();
        if (loadingAttachmentCount > 0 && attachedPaths.isEmpty()) {
            Activity act = resolveValidActivity(parentFragment);
            if (act != null) {
                Toast.makeText(act, "Файл ещё подготавливается…", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (!q.isEmpty() || !attachedPaths.isEmpty()) {
            lastSendClickElapsedMs = nowClick;
            promptInput.setText("");
            submitPrompt(q.isEmpty() ? buildDefaultAttachmentPrompt(attachedPaths) : q);
        }
    }

    private static String buildDefaultAttachmentPrompt(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "Опиши прикреплённый файл.";
        }
        int imgCount = 0;
        int vidCount = 0;
        int pdfCount = 0;
        int docCount = 0;
        for (String p : paths) {
            ColgramAiVisionProcessor.AttachmentKind kind = ColgramAiVisionProcessor.classifyKind(p);
            if (kind == ColgramAiVisionProcessor.AttachmentKind.IMAGE) imgCount++;
            else if (kind == ColgramAiVisionProcessor.AttachmentKind.VIDEO) vidCount++;
            else if (kind == ColgramAiVisionProcessor.AttachmentKind.PDF) pdfCount++;
            else docCount++;
        }
        int total = paths.size();
        if (imgCount == total) {
            return total == 1 ? "Опиши прикреплённое фото." : "Опиши прикреплённые фото.";
        }
        if (vidCount == total) {
            return "Опиши прикреплённое видео.";
        }
        if (pdfCount == total) {
            return "Проанализируй прикреплённый PDF-документ и перескажи главное.";
        }
        if (docCount == total) {
            return "Проанализируй прикреплённый файл и помоги разобраться с содержимым.";
        }
        if (imgCount + vidCount == total) {
            return "Опиши прикреплённое фото или видео.";
        }
        return "Проанализируй прикреплённые файлы и изображения.";
    }

    private static File ensureKolitiMediaDir(Context ctx) {
        File mediaDir = new File(ctx.getFilesDir(), "koliti_media");
        ColgramStorageSandbox.ensureDirWithNoMedia(mediaDir);
        return mediaDir;
    }

    public void attachExternalMediaUri(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return;
        attachExternalMediaUrisSyncStaged(ctx, Collections.singletonList(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    /**
     * Stages all picked URIs synchronously via AssetFileDescriptor / ParcelFileDescriptor INSIDE
     * onActivityResult before Android 11-16 temporary read grants expire, then copies them off-thread.
     */
    private void attachExternalMediaUrisSyncStaged(Context ctx, List<Uri> uris, int intentFlags) {
        if (ctx == null || uris == null || uris.isEmpty() || cleanedUp.get()) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final ContentResolver cr = appCtx.getContentResolver();
        int cap = Math.min(MAX_ATTACHMENTS, uris.size());
        final List<StagedExternalUri> stagedList = new ArrayList<>(cap);
        String firstRejectMsg = null;

        for (int i = 0; i < cap; i++) {
            Uri uri = uris.get(i);
            if (uri == null) continue;
            if ((intentFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
                try {
                    cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {}
            }
            StagedExternalUri staged = openStagedExternalUriSync(cr, uri);
            if (staged == null) {
                if (firstRejectMsg == null) firstRejectMsg = "Не удалось открыть выбранный файл";
                continue;
            }
            String reject = validateAttachmentLimits(appCtx, staged.displayName, staged.knownSize);
            if (reject != null) {
                staged.closeQuietly();
                if (firstRejectMsg == null) firstRejectMsg = reject;
                continue;
            }
            stagedList.add(staged);
        }

        if (stagedList.isEmpty()) {
            final String msg = firstRejectMsg != null ? firstRejectMsg : "Не удалось прочитать файл";
            AndroidUtilities.runOnUIThread(() -> {
                if (!cleanedUp.get()) {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }

        if (firstRejectMsg != null) {
            final String warnMsg = firstRejectMsg;
            AndroidUtilities.runOnUIThread(() -> {
                if (!cleanedUp.get()) Toast.makeText(appCtx, warnMsg, Toast.LENGTH_SHORT).show();
            });
        }

        final int batchCount = stagedList.size();
        AndroidUtilities.runOnUIThread(() -> {
            if (!cleanedUp.get()) {
                loadingAttachmentCount += batchCount;
                refreshAttachmentStrip();
            }
        });

        final Set<String> activeProtected = new LinkedHashSet<>(attachedPaths);
        MEDIA_THUMB_EXEC.execute(() -> {
            try {
                File mediaDir = ensureKolitiMediaDir(appCtx);
                pruneOldKolitiMedia(mediaDir, 250, activeProtected);
                for (int i = 0; i < stagedList.size(); i++) {
                    StagedExternalUri staged = stagedList.get(i);
                    File dst = null;
                    try {
                        long maxBytes = maxAttachBytesForName(staged.displayName);
                        dst = allocateUniqueMediaFile(mediaDir, staged.displayName);
                        long totalCopied = 0L;
                        try (InputStream is = openStagedInputStream(cr, staged);
                             FileOutputStream fos = new FileOutputStream(dst)) {
                            if (is == null) {
                                throw new java.io.IOException("open_failed");
                            }
                            byte[] buf = new byte[32768];
                            int n;
                            while ((n = is.read(buf)) != -1) {
                                totalCopied += n;
                                if (totalCopied > maxBytes) {
                                    throw new java.io.IOException("too_large");
                                }
                                fos.write(buf, 0, n);
                            }
                            fos.flush();
                        }
                        if (dst.length() > 0L) {
                            final String savedPath = dst.getAbsolutePath();
                            AndroidUtilities.runOnUIThread(() -> {
                                loadingAttachmentCount = Math.max(0, loadingAttachmentCount - 1);
                                attachReadyPathOnUi(savedPath);
                            });
                        } else {
                            //noinspection ResultOfMethodCallIgnored
                            dst.delete();
                            decrementLoadingOnUi();
                        }
                    } catch (Throwable err) {
                        if (dst != null) {
                            try { dst.delete(); } catch (Throwable ignored) {}
                        }
                        decrementLoadingOnUi();
                        final String errTxt = "too_large".equals(err.getMessage())
                                ? "Файл слишком большой для прикрепления"
                                : "Не удалось прочитать файл";
                        AndroidUtilities.runOnUIThread(() -> {
                            if (!cleanedUp.get()) Toast.makeText(appCtx, errTxt, Toast.LENGTH_SHORT).show();
                        });
                    } finally {
                        staged.closeQuietly();
                    }
                }
            } finally {
                for (StagedExternalUri s : stagedList) {
                    s.closeQuietly();
                }
            }
        });
    }

    private void decrementLoadingOnUi() {
        AndroidUtilities.runOnUIThread(() -> {
            loadingAttachmentCount = Math.max(0, loadingAttachmentCount - 1);
            if (!cleanedUp.get()) {
                refreshAttachmentStrip();
            }
        });
    }

    private void attachReadyPathOnUi(String savedPath) {
        if (cleanedUp.get() || savedPath == null || savedPath.isEmpty()) return;
        if (attachedPaths.contains(savedPath)) {
            refreshAttachmentStrip();
            return;
        }
        while (attachedPaths.size() >= MAX_ATTACHMENTS) {
            attachedPaths.remove(0);
        }
        attachedPaths.add(savedPath);
        refreshAttachmentStrip();
    }

    private void attachLocalFilesAsync(Context ctx, List<String> sourcePaths, List<String> displayNames) {
        if (ctx == null || sourcePaths == null || sourcePaths.isEmpty() || cleanedUp.get()) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final List<String> pathsCopy = new ArrayList<>();
        final List<String> namesCopy = new ArrayList<>();
        for (int i = 0; i < sourcePaths.size() && pathsCopy.size() < MAX_ATTACHMENTS; i++) {
            String sp = sourcePaths.get(i);
            if (sp == null || sp.trim().isEmpty()) continue;
            File f = new File(sp.trim());
            if (!f.isFile() || f.length() <= 0L) continue;
            pathsCopy.add(f.getAbsolutePath());
            String dn = (displayNames != null && i < displayNames.size() && displayNames.get(i) != null)
                    ? displayNames.get(i).trim() : f.getName();
            namesCopy.add(dn.isEmpty() ? f.getName() : dn);
        }
        if (pathsCopy.isEmpty()) return;
        loadingAttachmentCount += pathsCopy.size();
        refreshAttachmentStrip();

        final Set<String> activeProtected = new LinkedHashSet<>(attachedPaths);
        MEDIA_THUMB_EXEC.execute(() -> {
            File mediaDir = ensureKolitiMediaDir(appCtx);
            pruneOldKolitiMedia(mediaDir, 250, activeProtected);
            for (int i = 0; i < pathsCopy.size(); i++) {
                File src = new File(pathsCopy.get(i));
                String wantName = sanitizeAttachFileName(namesCopy.get(i), src.getName());
                if (wantName.indexOf('.') < 0 && src.getName().indexOf('.') > 0) {
                    wantName = wantName + src.getName().substring(src.getName().lastIndexOf('.'));
                }
                String reject = validateAttachmentLimits(appCtx, wantName, src.length());
                if (reject != null) {
                    decrementLoadingOnUi();
                    final String msg = reject;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (!cleanedUp.get()) Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
                    });
                    continue;
                }
                File dst = null;
                try {
                    if (src.getParentFile() != null && src.getParentFile().equals(mediaDir)) {
                        final String ready = src.getAbsolutePath();
                        AndroidUtilities.runOnUIThread(() -> {
                            loadingAttachmentCount = Math.max(0, loadingAttachmentCount - 1);
                            attachReadyPathOnUi(ready);
                        });
                        continue;
                    }
                    dst = allocateUniqueMediaFile(mediaDir, wantName);
                    try (FileInputStream fis = new FileInputStream(src);
                         FileOutputStream fos = new FileOutputStream(dst)) {
                        byte[] buf = new byte[32768];
                        int n;
                        while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
                        fos.flush();
                    }
                    if (dst.length() > 0L) {
                        final String saved = dst.getAbsolutePath();
                        AndroidUtilities.runOnUIThread(() -> {
                            loadingAttachmentCount = Math.max(0, loadingAttachmentCount - 1);
                            attachReadyPathOnUi(saved);
                        });
                    } else {
                        //noinspection ResultOfMethodCallIgnored
                        dst.delete();
                        decrementLoadingOnUi();
                    }
                } catch (Throwable err) {
                    if (dst != null) {
                        try { dst.delete(); } catch (Throwable ignored) {}
                    }
                    decrementLoadingOnUi();
                }
            }
        });
    }

    private void saveCameraBitmapFallback(Context ctx, Bitmap bmp) {
        if (ctx == null || bmp == null) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        loadingAttachmentCount++;
        refreshAttachmentStrip();
        MEDIA_THUMB_EXEC.execute(() -> {
            File dst = null;
            try {
                File mediaDir = ensureKolitiMediaDir(appCtx);
                dst = new File(mediaDir, "cam_" + System.currentTimeMillis() + "_" + ATTACH_SEQ.getAndIncrement() + ".jpg");
                try (FileOutputStream fos = new FileOutputStream(dst)) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, fos);
                }
                if (dst.length() > 0L) {
                    final String saved = dst.getAbsolutePath();
                    AndroidUtilities.runOnUIThread(() -> {
                        loadingAttachmentCount = Math.max(0, loadingAttachmentCount - 1);
                        attachReadyPathOnUi(saved);
                    });
                } else {
                    decrementLoadingOnUi();
                }
            } catch (Throwable err) {
                if (dst != null) {
                    try { dst.delete(); } catch (Throwable ignored) {}
                }
                decrementLoadingOnUi();
            }
        });
    }

    private static StagedExternalUri openStagedExternalUriSync(ContentResolver cr, Uri uri) {
        if (cr == null || uri == null) return null;
        String mime = null;
        try {
            mime = cr.getType(uri);
        } catch (Throwable ignored) {}

        String displayName = queryUriDisplayName(cr, uri);
        long knownSize = queryUriSize(cr, uri);
        AssetFileDescriptor afd = null;
        ParcelFileDescriptor pfd = null;
        try {
            afd = cr.openTypedAssetFileDescriptor(uri, (mime != null && !mime.isEmpty()) ? mime : "*/*", null);
        } catch (Throwable ignored) {
            try {
                afd = cr.openAssetFileDescriptor(uri, "r");
            } catch (Throwable ignored2) {
                afd = null;
            }
        }
        if (afd == null) {
            try {
                pfd = cr.openFileDescriptor(uri, "r");
            } catch (Throwable ignored3) {
                pfd = null;
            }
        }
        if (afd == null && pfd == null && !"file".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        if (knownSize <= 0L && afd != null && afd.getLength() > 0L) {
            knownSize = afd.getLength();
        } else if (knownSize <= 0L && pfd != null && pfd.getStatSize() > 0L) {
            knownSize = pfd.getStatSize();
        }
        displayName = resolveSanitizedFileName(cr, uri, mime, displayName);
        return new StagedExternalUri(uri, afd, pfd, displayName, knownSize);
    }

    private static InputStream openStagedInputStream(ContentResolver cr, StagedExternalUri staged) throws java.io.IOException {
        if (staged.afd != null) {
            return staged.afd.createInputStream();
        }
        if (staged.pfd != null) {
            return new ParcelFileDescriptor.AutoCloseInputStream(staged.pfd);
        }
        return cr.openInputStream(staged.uri);
    }

    private static String queryUriDisplayName(ContentResolver cr, Uri uri) {
        Cursor c = null;
        try {
            c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.trim().isEmpty()) return n.trim();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
        String last = uri.getLastPathSegment();
        if (last != null && !last.trim().isEmpty()) {
            int slash = last.lastIndexOf('/');
            String tail = slash >= 0 ? last.substring(slash + 1) : last;
            int colon = tail.lastIndexOf(':');
            if (colon >= 0 && colon + 1 < tail.length()) {
                tail = tail.substring(colon + 1);
            }
            if (!tail.trim().isEmpty()) return tail.trim();
        }
        return "";
    }

    private static long queryUriSize(ContentResolver cr, Uri uri) {
        Cursor c = null;
        try {
            c = cr.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) {
                    long s = c.getLong(idx);
                    if (s > 0L) return s;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
        return -1L;
    }

    private static String resolveSanitizedFileName(ContentResolver cr, Uri uri, String mime, String rawName) {
        String clean = sanitizeAttachFileName(rawName, "");
        if (clean.isEmpty()) {
            clean = "att_" + System.currentTimeMillis();
        }
        if (clean.indexOf('.') < 0) {
            String ext = null;
            if (mime != null && !mime.isEmpty()) {
                String low = mime.toLowerCase(Locale.US);
                if (low.contains("pdf")) ext = "pdf";
                else if (low.contains("png")) ext = "png";
                else if (low.contains("webp")) ext = "webp";
                else if (low.contains("gif")) ext = "gif";
                else if (low.contains("heic")) ext = "heic";
                else if (low.contains("heif")) ext = "heif";
                else if (low.contains("jpeg") || low.contains("jpg")) ext = "jpg";
                else if (low.startsWith("video/")) ext = "mp4";
                else if (low.contains("wordprocessingml")) ext = "docx";
                else if (low.contains("opendocument.text")) ext = "odt";
                else if (low.contains("json")) ext = "json";
                else if (low.startsWith("text/plain")) ext = "txt";
                else ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(low);
            }
            if (ext != null && !ext.isEmpty()) {
                clean = clean + "." + ext.toLowerCase(Locale.US);
            } else {
                clean = clean + ".bin";
            }
        }
        return clean;
    }

    private static String sanitizeAttachFileName(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) return fallback;
        String base = new File(raw.trim()).getName().replaceAll("[\\\\/:*?\"<>|\\x00-\\x1F]", "_").trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) return fallback;
        if (base.length() > 96) {
            int dot = base.lastIndexOf('.');
            if (dot > 0 && base.length() - dot <= 12) {
                String ext = base.substring(dot);
                base = base.substring(0, 96 - ext.length()) + ext;
            } else {
                base = base.substring(0, 96);
            }
        }
        return base;
    }

    private static File allocateUniqueMediaFile(File dir, String sanitizedName) {
        String name = sanitizeAttachFileName(sanitizedName, "file_" + System.currentTimeMillis() + ".bin");
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String prefix = stem + "_" + System.currentTimeMillis() + "_" + ATTACH_SEQ.getAndIncrement();
        return new File(dir, prefix + ext);
    }

    private static long maxAttachBytesForName(String name) {
        ColgramAiVisionProcessor.AttachmentKind kind = ColgramAiVisionProcessor.classifyKind(name);
        if (kind == ColgramAiVisionProcessor.AttachmentKind.VIDEO) return MAX_VIDEO_ATTACH_BYTES;
        if (kind == ColgramAiVisionProcessor.AttachmentKind.IMAGE) return MAX_IMAGE_ATTACH_BYTES;
        return MAX_DOC_ATTACH_BYTES;
    }

    private static String validateAttachmentLimits(Context ctx, String displayName, long knownBytes) {
        if (knownBytes > 0L) {
            long limit = maxAttachBytesForName(displayName);
            if (knownBytes > limit) {
                return "Файл «" + displayName + "» больше лимита (" + ColgramAiVisionProcessor.formatFileSize(limit) + ")";
            }
            try {
                StatFs sf = new StatFs(ensureKolitiMediaDir(ctx).getAbsolutePath());
                long avail = sf.getAvailableBytes();
                if (avail > 0L && avail < knownBytes + MEDIA_STATFS_HEADROOM_BYTES) {
                    return "Недостаточно памяти устройства для копирования «" + displayName + "»";
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void pruneOldKolitiMedia(File dir, int maxFiles, Set<String> activeProtected) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length <= maxFiles) return;
            Set<String> protectedPaths = activeProtected != null
                    ? new LinkedHashSet<>(activeProtected)
                    : new LinkedHashSet<>();
            try {
                for (ColgramAiChatStore.ChatSession s : ColgramAiChatStore.listSessions()) {
                    if (s == null || s.messages == null) continue;
                    for (ColgramAiChatStore.ChatMessage m : s.messages) {
                        if (m == null || m.mediaPaths == null) continue;
                        for (String mp : m.mediaPaths) {
                            if (mp != null && !mp.isEmpty()) protectedPaths.add(mp);
                        }
                    }
                }
            } catch (Throwable ignored) {}

            List<File> evictable = new ArrayList<>();
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                if (".nomedia".equals(f.getName())) continue;
                if (protectedPaths.contains(f.getAbsolutePath())) continue;
                evictable.add(f);
            }
            if (evictable.size() <= maxFiles) return;
            Collections.sort(evictable, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            int toDelete = evictable.size() - maxFiles;
            for (int i = 0; i < toDelete; i++) {
                //noinspection ResultOfMethodCallIgnored
                evictable.get(i).delete();
            }
        } catch (Throwable ignored) {}
    }

    private static Uri getClipboardAttachmentUri(Activity act) {
        if (act == null) return null;
        try {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                if (item != null && item.getUri() != null) {
                    return item.getUri();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private List<RecentChatAttachment> collectRecentChatAttachments(int maxItems) {
        List<RecentChatAttachment> out = new ArrayList<>();
        if (chatActivity == null || chatActivity.messages == null || chatActivity.messages.isEmpty()) {
            return out;
        }
        FileLoader loader = FileLoader.getInstance(chatActivity.getCurrentAccount());
        Set<String> seen = new LinkedHashSet<>();
        ArrayList<MessageObject> copy = new ArrayList<>(chatActivity.messages);
        int scanLimit = Math.min(copy.size(), 80);
        for (int i = 0; i < scanLimit && out.size() < maxItems; i++) {
            MessageObject m = copy.get(i);
            if (m == null || m.messageOwner == null) continue;
            if (!m.isPhoto() && !m.isVideo() && !m.isRoundVideo() && !m.isDocument()) continue;
            try {
                File f = resolveLocalFileForMessage(loader, m);
                if (f == null || !f.isFile() || f.length() <= 0L) continue;
                String abs = f.getAbsolutePath();
                if (!seen.add(abs)) continue;
                String displayName = f.getName();
                int icon = R.drawable.msg_view_file;
                String kindLabel = "Файл";
                if (m.isPhoto()) {
                    icon = R.drawable.msg_photos;
                    kindLabel = "Фото";
                    if (!ColgramAiVisionProcessor.isImagePath(displayName)) {
                        displayName = "photo_" + m.getId() + ".jpg";
                    }
                } else if (m.isVideo() || m.isRoundVideo()) {
                    icon = R.drawable.msg_media;
                    kindLabel = m.isRoundVideo() ? "Видеокружок" : "Видео";
                    if (!ColgramAiVisionProcessor.isVideoPath(displayName)) {
                        displayName = "video_" + m.getId() + ".mp4";
                    }
                } else if (m.messageOwner.media != null && m.messageOwner.media.document != null) {
                    String docName = FileLoader.getDocumentFileName(m.messageOwner.media.document);
                    if (docName != null && !docName.trim().isEmpty()) {
                        displayName = docName.trim();
                    }
                    if (ColgramAiVisionProcessor.isImagePath(displayName)) {
                        icon = R.drawable.msg_photos;
                        kindLabel = "Изображение";
                    } else if (ColgramAiVisionProcessor.isVideoPath(displayName)) {
                        icon = R.drawable.msg_media;
                        kindLabel = "Видео";
                    }
                }
                String sub = kindLabel + " • " + ColgramAiVisionProcessor.formatFileSize(f.length());
                out.add(new RecentChatAttachment(abs, displayName, sub, icon));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static File resolveLocalFileForMessage(FileLoader loader, MessageObject m) {
        if (m == null || m.messageOwner == null) return null;
        if (!TextUtils.isEmpty(m.messageOwner.attachPath)) {
            File af = new File(m.messageOwner.attachPath);
            if (af.isFile() && af.length() > 0L) return af;
        }
        if (loader != null) {
            File mf = loader.getPathToMessage(m.messageOwner);
            if (mf != null && mf.isFile() && mf.length() > 0L) return mf;
            if (m.messageOwner.media != null && m.messageOwner.media.photo != null
                    && m.messageOwner.media.photo.sizes != null) {
                for (int sIdx = m.messageOwner.media.photo.sizes.size() - 1; sIdx >= 0; sIdx--) {
                    TLRPC.PhotoSize ps = m.messageOwner.media.photo.sizes.get(sIdx);
                    if (ps == null || ps instanceof TLRPC.TL_photoStrippedSize || ps instanceof TLRPC.TL_photoPathSize) continue;
                    File pf = loader.getPathToAttach(ps, false);
                    if (pf == null || !pf.isFile() || pf.length() == 0L) pf = loader.getPathToAttach(ps, true);
                    if (pf != null && pf.isFile() && pf.length() > 0L) return pf;
                }
            }
            if (m.messageOwner.media != null && m.messageOwner.media.document != null) {
                File df = loader.getPathToAttach(m.messageOwner.media.document, false);
                if (df == null || !df.isFile() || df.length() == 0L) df = loader.getPathToAttach(m.messageOwner.media.document, true);
                if (df != null && df.isFile() && df.length() > 0L) return df;
            }
        }
        return null;
    }

    private void showAttachSourceMenu(Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        final List<ColgramUiKit.ChoiceItem> items = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();

        items.add(ColgramUiKit.ChoiceItem.of("Фото или видео из галереи", "Системная медиатека · до 4 файлов", R.drawable.msg_photos));
        actions.add(() -> launchMediaPicker(act));

        items.add(ColgramUiKit.ChoiceItem.of("Сделать фото (Камера)", "Снимок прямо в Koliti", R.drawable.msg_camera));
        actions.add(() -> launchCameraCapture(act));

        items.add(ColgramUiKit.ChoiceItem.of("Файл, документ или код", "PDF, DOCX, TXT, PY, JSON, код и др.", R.drawable.msg_view_file));
        actions.add(() -> launchDocumentPicker(act));

        final Uri clipUri = getClipboardAttachmentUri(act);
        if (clipUri != null) {
            items.add(ColgramUiKit.ChoiceItem.of("Вставить из буфера обмена", "Картинка или файл из буфера", R.drawable.msg_copy));
            actions.add(() -> attachExternalMediaUrisSyncStaged(act, Collections.singletonList(clipUri), Intent.FLAG_GRANT_READ_URI_PERMISSION));
        }

        final List<RecentChatAttachment> recentChatItems = collectRecentChatAttachments(6);
        if (!recentChatItems.isEmpty()) {
            items.add(ColgramUiKit.ChoiceItem.of("Взять медиа или файл из чата", "Последние из открытой переписки (" + recentChatItems.size() + ")", R.drawable.msg_media));
            actions.add(() -> showRecentChatPicker(act, recentChatItems));
        }

        ColgramUiKit.showChoiceSheet(
                act,
                parentFragment != null ? parentFragment.getResourceProvider() : null,
                R.drawable.input_attach,
                "Прикрепить к Koliti",
                "Фото, видео, камера или документы",
                items,
                which -> {
                    if (which >= 0 && which < actions.size()) {
                        actions.get(which).run();
                    }
                }
        );
    }

    private void showRecentChatPicker(Activity act, List<RecentChatAttachment> recent) {
        if (recent.size() == 1) {
            RecentChatAttachment one = recent.get(0);
            attachLocalFilesAsync(act, Collections.singletonList(one.path), Collections.singletonList(one.displayName));
            return;
        }
        List<ColgramUiKit.ChoiceItem> items = new ArrayList<>(recent.size());
        for (RecentChatAttachment r : recent) {
            items.add(ColgramUiKit.ChoiceItem.of(shorten(r.displayName, 36), r.subtitle, r.iconRes));
        }
        ColgramUiKit.showChoiceSheet(
                act,
                parentFragment != null ? parentFragment.getResourceProvider() : null,
                R.drawable.msg_media,
                "Файлы из этого чата",
                "Выберите медиа или документ",
                items,
                idx -> {
                    if (idx >= 0 && idx < recent.size()) {
                        RecentChatAttachment picked = recent.get(idx);
                        attachLocalFilesAsync(act, Collections.singletonList(picked.path), Collections.singletonList(picked.displayName));
                    }
                }
        );
    }

    private static boolean hasNativePhotoPicker() {
        if (Build.VERSION.SDK_INT >= 33) return true;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                return SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2;
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }

    private void startSheetActivityForResult(Activity act, Intent intent, int requestCode) {
        if (parentFragment != null && parentFragment.getParentLayout() != null) {
            parentFragment.startActivityForResult(intent, requestCode);
        } else {
            act.startActivityForResult(intent, requestCode);
        }
    }

    private void launchMediaPicker(Activity act) {
        if (act == null) return;
        int remaining = Math.max(1, MAX_ATTACHMENTS - attachedPaths.size() - loadingAttachmentCount);
        Intent primary = null;
        if (hasNativePhotoPicker()) {
            Intent pick = new Intent(MediaStore.ACTION_PICK_IMAGES);
            if (remaining > 1) {
                pick.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, remaining);
            }
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (pick.resolveActivity(act.getPackageManager()) != null) {
                primary = pick;
            }
        }
        if (primary == null) {
            Intent doc = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            doc.addCategory(Intent.CATEGORY_OPENABLE);
            doc.setType("*/*");
            doc.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
            doc.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            doc.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            primary = doc;
        }
        try {
            ColgramAiActivity.pendingSheetForMedia = this;
            startSheetActivityForResult(act, primary, ColgramAiActivity.REQ_PICK_MEDIA_FROM_SHEET);
        } catch (Throwable t) {
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.setType("*/*");
                fallback.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent chooser = Intent.createChooser(fallback, "Фото или видео для Koliti");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                ColgramAiActivity.pendingSheetForMedia = this;
                startSheetActivityForResult(act, chooser, ColgramAiActivity.REQ_PICK_MEDIA_FROM_SHEET);
            } catch (Throwable t2) {
                if (ColgramAiActivity.pendingSheetForMedia == this) {
                    ColgramAiActivity.pendingSheetForMedia = null;
                }
                Toast.makeText(act, "Не удалось открыть галерею", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void launchDocumentPicker(Activity act) {
        if (act == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ColgramAiActivity.pendingSheetForMedia = this;
            startSheetActivityForResult(act, intent, ColgramAiActivity.REQ_PICK_FILE_FROM_SHEET);
        } catch (Throwable t) {
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                fallback.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Intent chooser = Intent.createChooser(fallback, "Документ или код для Koliti");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                ColgramAiActivity.pendingSheetForMedia = this;
                startSheetActivityForResult(act, chooser, ColgramAiActivity.REQ_PICK_FILE_FROM_SHEET);
            } catch (Throwable t2) {
                if (ColgramAiActivity.pendingSheetForMedia == this) {
                    ColgramAiActivity.pendingSheetForMedia = null;
                }
                Toast.makeText(act, "Не удалось открыть проводник файлов", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void launchCameraCapture(Activity act) {
        if (act == null) return;
        if (Build.VERSION.SDK_INT >= 23
                && act.checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ColgramAiActivity.pendingSheetForCameraPerm = this;
            act.requestPermissions(new String[]{android.Manifest.permission.CAMERA}, ColgramAiActivity.REQ_PERM_CAMERA_KOLITI);
            Toast.makeText(act, "Разрешите доступ к камере для съёмки", Toast.LENGTH_SHORT).show();
            return;
        }
        File photo = null;
        try {
            File mediaDir = ensureKolitiMediaDir(act);
            photo = new File(mediaDir, "cam_" + System.currentTimeMillis() + "_" + ATTACH_SEQ.getAndIncrement() + ".jpg");
            final Set<String> camProtected = new LinkedHashSet<>(attachedPaths);
            camProtected.add(photo.getAbsolutePath());
            MEDIA_THUMB_EXEC.execute(() -> pruneOldKolitiMedia(mediaDir, 250, camProtected));
            Uri outUri = FileProvider.getUriForFile(act, ApplicationLoader.getApplicationId() + ".provider", photo);
            Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            cam.putExtra(MediaStore.EXTRA_OUTPUT, outUri);
            cam.setClipData(ClipData.newRawUri("koliti_camera", outUri));
            cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ColgramAiActivity.pendingSheetForMedia = this;
            ColgramAiActivity.pendingCameraOutputPath = photo.getAbsolutePath();
            startSheetActivityForResult(act, cam, ColgramAiActivity.REQ_CAPTURE_CAMERA_FROM_SHEET);
        } catch (Throwable t) {
            if (ColgramAiActivity.pendingSheetForMedia == this) {
                ColgramAiActivity.pendingSheetForMedia = null;
            }
            ColgramAiActivity.pendingCameraOutputPath = null;
            if (photo != null && photo.exists() && photo.length() == 0L) {
                //noinspection ResultOfMethodCallIgnored
                photo.delete();
            }
            Toast.makeText(act, "Камера недоступна на этом устройстве", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshAttachmentStrip() {
        attachmentStripContainer.removeAllViews();
        if (promptInput != null) {
            if (attachedPaths.isEmpty() && loadingAttachmentCount <= 0) {
                promptInput.setHint("Спросите Koliti о чём угодно…");
            } else if (!attachedPaths.isEmpty()) {
                boolean hasDoc = false;
                boolean hasMedia = false;
                for (String p : attachedPaths) {
                    ColgramAiVisionProcessor.AttachmentKind k = ColgramAiVisionProcessor.classifyKind(p);
                    if (k == ColgramAiVisionProcessor.AttachmentKind.IMAGE || k == ColgramAiVisionProcessor.AttachmentKind.VIDEO) {
                        hasMedia = true;
                    } else {
                        hasDoc = true;
                    }
                }
                promptInput.setHint(hasDoc && !hasMedia
                        ? "Спросите Koliti об этом файле…"
                        : "Спросите Koliti о вложении…");
            }
        }
        if (attachedPaths.isEmpty() && loadingAttachmentCount <= 0) {
            attachmentStripScroll.setVisibility(View.GONE);
            return;
        }
        Context ctx = attachmentStripContainer.getContext();
        attachmentStripScroll.setVisibility(View.VISIBLE);
        for (int i = 0; i < attachedPaths.size(); i++) {
            final String path = attachedPaths.get(i);
            FrameLayout itemWrap = new FrameLayout(ctx);
            boolean isMediaVisual = isVisualMediaPath(path);
            if (isMediaVisual) {
                View thumb = buildRoundedMediaThumb(ctx, path, dp(58), dp(58), dp(12), true);
                itemWrap.addView(thumb, LayoutHelper.createFrame(58, 58, Gravity.BOTTOM | Gravity.START, 0, 6, 6, 0));
            } else {
                View docCard = buildDocumentCard(ctx, path, true, false);
                itemWrap.addView(docCard, LayoutHelper.createFrame(134, 58, Gravity.BOTTOM | Gravity.START, 0, 6, 6, 0));
            }

            ImageView removeBtn = new ImageView(ctx);
            removeBtn.setImageResource(R.drawable.msg_close);
            removeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            removeBtn.setPadding(dp(5), dp(5), dp(5), dp(5));
            removeBtn.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
            GradientDrawable rmBg = new GradientDrawable();
            rmBg.setShape(GradientDrawable.OVAL);
            rmBg.setColor(0xCC000000);
            removeBtn.setBackground(rmBg);
            removeBtn.setOnClickListener(v -> {
                if (attachedPaths.remove(path)) {
                    refreshAttachmentStrip();
                }
            });
            itemWrap.addView(removeBtn, LayoutHelper.createFrame(24, 24, Gravity.TOP | Gravity.END));

            attachmentStripContainer.addView(itemWrap, LayoutHelper.createLinear(isMediaVisual ? 66 : 142, 66, 0, 0, 6, 0));
        }

        for (int l = 0; l < loadingAttachmentCount && (attachedPaths.size() + l) < MAX_ATTACHMENTS; l++) {
            attachmentStripContainer.addView(buildLoadingAttachmentPill(ctx), LayoutHelper.createLinear(64, 58, 0, 6, 6, 0));
        }

        if (attachedPaths.size() + loadingAttachmentCount < MAX_ATTACHMENTS) {
            TextView addMore = new TextView(ctx);
            addMore.setText("+");
            addMore.setTextColor(cTextSecondary);
            addMore.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f);
            addMore.setGravity(Gravity.CENTER);
            GradientDrawable addBg = new GradientDrawable();
            addBg.setColor(cChipBg);
            addBg.setCornerRadius(dp(12));
            addBg.setStroke(dp(1), cBorder);
            addMore.setBackground(addBg);
            ColgramMenuChrome.attachSpringPress(addMore);
            addMore.setOnClickListener(v -> {
                Activity act = resolveValidActivity(parentFragment);
                if (act != null) showAttachSourceMenu(act);
            });
            attachmentStripContainer.addView(addMore, LayoutHelper.createLinear(56, 58, 0, 6, 2, 0));
        }
        scrollToBottomSmooth();
    }

    private View buildLoadingAttachmentPill(Context ctx) {
        FrameLayout box = new FrameLayout(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cChipBg);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), cBorder);
        box.setBackground(bg);

        org.telegram.ui.Components.RadialProgressView pb = new org.telegram.ui.Components.RadialProgressView(ctx);
        pb.setSize(dp(20));
        pb.setProgressColor(cAccent);
        box.addView(pb, LayoutHelper.createFrame(24, 24, Gravity.CENTER));
        return box;
    }

    private static boolean isVisualMediaPath(String path) {
        ColgramAiVisionProcessor.AttachmentKind kind = ColgramAiVisionProcessor.classifyKind(path);
        return kind == ColgramAiVisionProcessor.AttachmentKind.IMAGE
                || kind == ColgramAiVisionProcessor.AttachmentKind.VIDEO;
    }

    private static boolean isVideoPath(String path) {
        return ColgramAiVisionProcessor.isVideoPath(path);
    }

    private static int badgeColorForExtension(String extUpper) {
        if ("PDF".equals(extUpper)) return 0xFFEF4444;
        if ("DOCX".equals(extUpper) || "ODT".equals(extUpper) || "RTF".equals(extUpper)) return 0xFF2563EB;
        if ("JSON".equals(extUpper) || "XML".equals(extUpper) || "YAML".equals(extUpper)
                || "YML".equals(extUpper) || "CSV".equals(extUpper)) return 0xFFD97706;
        if ("TXT".equals(extUpper) || "MD".equals(extUpper) || "LOG".equals(extUpper)) return 0xFF10B981;
        return 0xFF6366F1;
    }

    private View buildDocumentCard(Context ctx, String path, boolean compactStrip, boolean inUserBubble) {
        File f = new File(path);
        String name = f.getName();
        String ext = ColgramAiVisionProcessor.getExtensionUpper(name);
        int badgeColor = badgeColorForExtension(ext);
        String sizeStr = f.isFile() ? ColgramAiVisionProcessor.formatFileSize(f.length()) : "";

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(8), dp(7), dp(8), dp(7));
        GradientDrawable bg = new GradientDrawable();
        if (inUserBubble) {
            bg.setColor(0x28FFFFFF);
            bg.setStroke(dp(1), 0x4DFFFFFF);
        } else {
            bg.setColor(cCardElevated);
            bg.setStroke(dp(1), cBorder);
        }
        bg.setCornerRadius(dp(12));
        card.setBackground(bg);

        TextView extPill = new TextView(ctx);
        extPill.setText(ext);
        extPill.setTextColor(Color.WHITE);
        extPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f);
        extPill.setTypeface(AndroidUtilities.bold());
        extPill.setGravity(Gravity.CENTER);
        extPill.setPadding(dp(5), dp(4), dp(5), dp(4));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(badgeColor);
        pillBg.setCornerRadius(dp(8));
        extPill.setBackground(pillBg);
        card.addView(extPill, LayoutHelper.createLinear(38, 34, 0, 0, 8, 0));

        LinearLayout metaCol = new LinearLayout(ctx);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        card.addView(metaCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView nameTv = new TextView(ctx);
        nameTv.setText(name);
        nameTv.setTextColor(inUserBubble ? Color.WHITE : cTextPrimary);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, compactStrip ? 11.5f : 12.5f);
        nameTv.setTypeface(AndroidUtilities.bold());
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        metaCol.addView(nameTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!sizeStr.isEmpty()) {
            TextView sizeTv = new TextView(ctx);
            sizeTv.setText(sizeStr);
            sizeTv.setTextColor(inUserBubble ? 0xD9FFFFFF : cTextSecondary);
            sizeTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            sizeTv.setSingleLine(true);
            metaCol.addView(sizeTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
        }

        ColgramMenuChrome.attachSpringPress(card);
        card.setOnClickListener(v -> showDocumentPreviewSheet(ctx, path));
        return card;
    }

    private void showDocumentPreviewSheet(Context ctx, String path) {
        if (ctx == null || path == null) return;
        File f = new File(path);
        if (!f.isFile()) return;
        Activity host = AndroidUtilities.findActivity(ctx);
        if (host == null) host = resolveValidActivity(parentFragment);
        if (host == null) return;
        final Activity finalHost = host;
        MEDIA_THUMB_EXEC.execute(() -> {
            ColgramAiVisionProcessor.AttachmentKind kind = ColgramAiVisionProcessor.classifyKind(f.getName());
            String previewBody;
            if (kind == ColgramAiVisionProcessor.AttachmentKind.TEXT_DOC) {
                ColgramAiVisionProcessor.PreparedAttachment pa = ColgramAiVisionProcessor.prepareDocumentAttachment(f);
                previewBody = (pa != null && pa.hasText())
                        ? pa.extractedText
                        : ("Файл: " + f.getName() + "\nРазмер: " + ColgramAiVisionProcessor.formatFileSize(f.length()));
            } else {
                previewBody = "Файл: " + f.getName()
                        + "\nТип: " + ColgramAiVisionProcessor.getExtensionUpper(f.getName())
                        + "\nРазмер: " + ColgramAiVisionProcessor.formatFileSize(f.length());
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (cleanedUp.get() || finalHost.isFinishing() || finalHost.isDestroyed()) return;
                ColgramUiKit.showInfoSheet(
                        finalHost,
                        parentFragment != null ? parentFragment.getResourceProvider() : null,
                        R.drawable.msg_view_file,
                        f.getName(),
                        previewBody,
                        "Открыть",
                        () -> openAttachedFileExternally(finalHost, f),
                        "Закрыть",
                        null,
                        true
                );
            });
        });
    }

    private static void openAttachedFileExternally(Activity act, File f) {
        try {
            Uri uri = FileProvider.getUriForFile(act, ApplicationLoader.getApplicationId() + ".provider", f);
            String ext = ColgramAiVisionProcessor.getExtensionUpper(f.getName()).toLowerCase(Locale.US);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime == null || mime.isEmpty()) {
                mime = ColgramAiVisionProcessor.isPdfPath(f.getName()) ? "application/pdf" : "*/*";
            }
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, mime);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            act.startActivity(Intent.createChooser(view, f.getName()));
        } catch (Throwable t) {
            Toast.makeText(act, "Нет приложения для просмотра этого файла", Toast.LENGTH_SHORT).show();
        }
    }

    private static Bitmap decodeMediaThumbnail(String path, int reqW, int reqH) {
        if (path == null || path.isEmpty()) return null;
        File f = new File(path);
        if (!f.isFile() || f.length() <= 0L) return null;
        if (isVideoPath(path)) {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(path);
                Bitmap frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (frame != null) {
                    Bitmap scaled = Bitmap.createScaledBitmap(frame, Math.max(1, reqW), Math.max(1, reqH), true);
                    if (scaled != frame) {
                        frame.recycle();
                    }
                    return scaled;
                }
            } catch (Throwable ignored) {
            } finally {
                try { retriever.release(); } catch (Throwable ignored) {}
            }
            return null;
        }
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                ImageDecoder.Source src = ImageDecoder.createSource(f);
                return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    int iw = info.getSize().getWidth();
                    int ih = info.getSize().getHeight();
                    if (iw > 0 && ih > 0 && reqW > 0 && reqH > 0) {
                        float scale = Math.min(1f, Math.max(reqW / (float) iw, reqH / (float) ih));
                        int tw = Math.max(1, Math.round(iw * scale));
                        int th = Math.max(1, Math.round(ih * scale));
                        if (tw < iw || th < ih) {
                            decoder.setTargetSize(tw, th);
                        }
                    }
                });
            } catch (Throwable ignored) {}
        }
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int inSample = 1;
            while ((w / (inSample * 2) >= reqW) && (h / (inSample * 2) >= reqH)) {
                inSample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = Math.max(1, inSample);
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp = BitmapFactory.decodeFile(path, opts);
            if (bmp == null) return null;
            try {
                ExifInterface exif = new ExifInterface(path);
                int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                int[] tf = ColgramAiVisionProcessor.exifFlipAndRotate(orient);
                if (tf[0] != 0 || tf[1] != 1 || tf[2] != 1) {
                    Matrix m = new Matrix();
                    if (tf[0] != 0) m.postRotate(tf[0]);
                    if (tf[1] != 1 || tf[2] != 1) m.postScale(tf[1], tf[2]);
                    Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                    if (rotated != null && rotated != bmp) {
                        bmp.recycle();
                        bmp = rotated;
                    }
                }
            } catch (Throwable ignored) {}
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private View buildRoundedMediaThumb(Context ctx, String path, int widthPx, int heightPx, int radiusPx, boolean openLightboxOnClick) {
        FrameLayout card = new FrameLayout(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isDark ? 0xFF1F2638 : 0xFFE2E8F0);
        bg.setCornerRadius(radiusPx);
        bg.setStroke(dp(1), cBorder);
        card.setBackground(bg);
        card.setClipToOutline(true);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });

        final ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setAlpha(0f);
        card.addView(iv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ImageView ph = new ImageView(ctx);
        ph.setImageResource(R.drawable.msg_media);
        ph.setColorFilter(cIconMuted, PorterDuff.Mode.SRC_IN);
        ph.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        card.addView(ph, LayoutHelper.createFrame(24, 24, Gravity.CENTER));

        final int decW = Math.max(128, widthPx);
        final int decH = Math.max(128, heightPx);
        final String cacheKey = path + "|" + decW + "x" + decH;
        Bitmap cached = mediaThumbCache.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            iv.setImageBitmap(cached);
            ph.setVisibility(View.GONE);
            iv.setAlpha(1f);
        } else {
            MEDIA_THUMB_EXEC.execute(() -> {
                if (cleanedUp.get()) return;
                Bitmap bmp = mediaThumbCache.get(cacheKey);
                if (bmp == null || bmp.isRecycled()) {
                    bmp = decodeMediaThumbnail(path, decW, decH);
                    if (bmp != null) {
                        if (cleanedUp.get()) {
                            bmp.recycle();
                            return;
                        }
                        mediaThumbCache.put(cacheKey, bmp);
                    }
                }
                if (bmp != null) {
                    final Bitmap readyBmp = bmp;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || readyBmp.isRecycled()) {
                            return;
                        }
                        iv.setImageBitmap(readyBmp);
                        ph.setVisibility(View.GONE);
                        iv.animate().alpha(1f).setDuration(160L).start();
                    });
                }
            });
        }

        if (isVideoPath(path)) {
            ImageView playBadge = new ImageView(ctx);
            playBadge.setImageResource(R.drawable.msg_round_play_m);
            playBadge.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            playBadge.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
            playBadge.setPadding(dp(5), dp(5), dp(5), dp(5));
            GradientDrawable pBg = new GradientDrawable();
            pBg.setShape(GradientDrawable.OVAL);
            pBg.setColor(0xA6000000);
            playBadge.setBackground(pBg);
            card.addView(playBadge, LayoutHelper.createFrame(24, 24, Gravity.CENTER));
        }

        if (openLightboxOnClick) {
            ColgramMenuChrome.attachSpringPress(card);
            card.setOnClickListener(v -> showImageLightbox(ctx, path));
        }
        return card;
    }

    private void showImageLightbox(Context ctx, String path) {
        if (cleanedUp.get() || path == null || !new File(path).isFile()) return;
        Activity hostAct = ctx != null ? AndroidUtilities.findActivity(ctx) : null;
        if (hostAct == null) hostAct = resolveValidActivity(parentFragment);
        if (hostAct == null || hostAct.isFinishing() || hostAct.isDestroyed()) return;
        dismissTrackedDialog(activeLightboxRef);
        try {
            final Activity dlgAct = hostAct;
            Dialog dlg = new Dialog(dlgAct, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
            dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
            if (dlg.getWindow() != null) {
                dlg.getWindow().setBackgroundDrawable(new ColorDrawable(0xF005070D));
                dlg.getWindow().setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            }
            FrameLayout root = new FrameLayout(dlgAct);
            root.setAlpha(0f);
            root.setOnClickListener(v -> dlg.dismiss());

            final ImageView fullImg = new ImageView(dlgAct);
            fullImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
            fullImg.setScaleX(0.94f);
            fullImg.setScaleY(0.94f);
            int topInset = Math.max(dp(48), AndroidUtilities.statusBarHeight + dp(44));
            int botInset = Math.max(dp(48), AndroidUtilities.navigationBarHeight + dp(44));
            FrameLayout.LayoutParams imgLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
            imgLp.setMargins(dp(16), topInset, dp(16), botInset);
            root.addView(fullImg, imgLp);

            final Bitmap[] shownBmpRef = {null};
            dlg.setOnDismissListener(d -> {
                fullImg.setImageDrawable(null);
                if (activeLightboxRef.get() == dlg) {
                    activeLightboxRef.clear();
                }
                Bitmap b = shownBmpRef[0];
                shownBmpRef[0] = null;
                if (b != null && !b.isRecycled()) {
                    b.recycle();
                }
            });

            final int maxDim = Math.max(720, Math.min(1600, Math.max(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y)));
            MEDIA_THUMB_EXEC.execute(() -> {
                if (cleanedUp.get()) return;
                Bitmap fullBmp = decodeMediaThumbnail(path, maxDim, maxDim);
                if (fullBmp != null) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || !dlg.isShowing() || dlgAct.isFinishing() || dlgAct.isDestroyed()) {
                            if (!fullBmp.isRecycled()) fullBmp.recycle();
                            return;
                        }
                        shownBmpRef[0] = fullBmp;
                        fullImg.setImageBitmap(fullBmp);
                        fullImg.animate().scaleX(1f).scaleY(1f).setDuration(190L)
                                .setInterpolator(new DecelerateInterpolator()).start();
                    });
                }
            });

            ImageView close = new ImageView(dlgAct);
            close.setImageResource(R.drawable.msg_close);
            close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            close.setPadding(dp(10), dp(10), dp(10), dp(10));
            close.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
            ColgramMenuChrome.attachTactileFeedback(close, 99, 0x80000000, 0, 0x33FFFFFF);
            close.setOnClickListener(v -> dlg.dismiss());
            FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP | Gravity.END);
            closeLp.topMargin = AndroidUtilities.statusBarHeight + dp(12);
            closeLp.rightMargin = dp(16);
            root.addView(close, closeLp);

            TextView nameView = new TextView(dlgAct);
            nameView.setText(new File(path).getName());
            nameView.setTextColor(0xD9FFFFFF);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            FrameLayout.LayoutParams nameLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            nameLp.leftMargin = dp(16);
            nameLp.rightMargin = dp(16);
            nameLp.bottomMargin = AndroidUtilities.navigationBarHeight + dp(16);
            root.addView(nameView, nameLp);

            dlg.setContentView(root);
            activeLightboxRef = new java.lang.ref.WeakReference<>(dlg);
            dlg.show();
            root.animate().alpha(1f).setDuration(160L).start();
        } catch (Throwable ignored) {}
    }

    private void scrollToBottomSmooth() {
        scrollView.post(() -> {
            View last = messagesContainer.getChildAt(messagesContainer.getChildCount() - 1);
            if (last != null) {
                int targetY = Math.max(0, last.getBottom() - scrollView.getHeight() + dp(16));
                scrollView.smoothScrollTo(0, targetY);
            }
        });
    }

    private void scrollToBottomIfNearBottom() {
        View last = messagesContainer.getChildAt(messagesContainer.getChildCount() - 1);
        if (last == null) return;
        int viewH = scrollView.getHeight();
        if (viewH <= 0) return;
        int targetY = Math.max(0, last.getBottom() - viewH + dp(16));
        int currentY = scrollView.getScrollY();
        if (targetY - currentY <= dp(140) || currentY == 0) {
            scrollView.scrollTo(0, targetY);
        }
    }

    private void addUserBubble(String text) {
        addUserBubble(text, null);
    }

    private void addUserBubble(String text, List<String> mediaPaths) {
        Context ctx = messagesContainer.getContext();
        List<String> validMedia = new ArrayList<>();
        if (mediaPaths != null) {
            for (String p : mediaPaths) {
                if (p != null && !p.isEmpty() && new File(p).isFile()) {
                    validMedia.add(p);
                }
            }
        }

        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{ACCENT_CRIMSON, 0xFFBE123C}
        );
        bg.setCornerRadii(new float[]{dp(20), dp(20), dp(20), dp(20), dp(6), dp(6), dp(20), dp(20)});

        if (validMedia.isEmpty()) {
            TextView tv = new TextView(ctx);
            tv.setText(text);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            tv.setLineSpacing(dp(2f), 1f);
            tv.setPadding(dp(15), dp(10), dp(15), dp(10));
            tv.setBackground(bg);
            LinearLayout.LayoutParams lp = LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END, 48, 4, 0, 12);
            animateBubbleEntrance(tv, true);
            messagesContainer.addView(tv, lp);
            scrollToBottomSmooth();
            return;
        }

        LinearLayout bubble = new LinearLayout(ctx);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setPadding(dp(7), dp(7), dp(7), dp(8));
        bubble.setBackground(bg);

        if (validMedia.size() == 1) {
            String p0 = validMedia.get(0);
            if (isVisualMediaPath(p0)) {
                View thumb = buildRoundedMediaThumb(ctx, p0, dp(210), dp(160), dp(14), true);
                bubble.addView(thumb, LayoutHelper.createLinear(210, 160));
            } else {
                View docCard = buildDocumentCard(ctx, p0, false, true);
                bubble.addView(docCard, LayoutHelper.createLinear(218, LayoutHelper.WRAP_CONTENT));
            }
        } else {
            HorizontalScrollView rowScroll = new HorizontalScrollView(ctx);
            rowScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < validMedia.size(); i++) {
                String pi = validMedia.get(i);
                if (isVisualMediaPath(pi)) {
                    View thumb = buildRoundedMediaThumb(ctx, pi, dp(116), dp(116), dp(12), true);
                    row.addView(thumb, LayoutHelper.createLinear(116, 116, 0, 0, i < validMedia.size() - 1 ? 6 : 0, 0));
                } else {
                    View docCard = buildDocumentCard(ctx, pi, false, true);
                    row.addView(docCard, LayoutHelper.createLinear(150, 72, Gravity.CENTER_VERTICAL, 0, 0, i < validMedia.size() - 1 ? 6 : 0, 0));
                }
            }
            rowScroll.addView(row);
            bubble.addView(rowScroll, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }

        if (text != null && !text.trim().isEmpty()) {
            TextView tv = new TextView(ctx);
            tv.setText(text);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            tv.setLineSpacing(dp(2f), 1f);
            tv.setPadding(dp(8), dp(7), dp(8), dp(2));
            bubble.addView(tv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }

        LinearLayout.LayoutParams lp = LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END, 48, 4, 0, 12);
        animateBubbleEntrance(bubble, true);
        messagesContainer.addView(bubble, lp);
        scrollToBottomSmooth();
    }

    private void addAssistantBubble(String text, String footer, boolean withActions, boolean alreadyInserted, String retryPrompt) {
        final TextView[] ans = new TextView[1];
        final TextView[] ft = new TextView[1];
        final LinearLayout[] act = new LinearLayout[1];
        createStreamingAssistantCard(ans, ft, act, null, false);
        ans[0].setText(formatMarkdownSpans(text));
        if (footer != null && !footer.trim().isEmpty()) {
            lastFooterTelemetry = footer;
        }
        applyTelemetryFooter(ft[0], footer, AndroidUtilities.findActivity(messagesContainer.getContext()));
        if (withActions) {
            populateAnswerActions(act[0], text, alreadyInserted, false, retryPrompt);
        }
    }

    private void createStreamingAssistantCard(
            TextView[] ansOut,
            TextView[] footerOut,
            LinearLayout[] actionsOut,
            View[] waveOut,
            boolean showTypingWave
    ) {
        createStreamingAssistantCard(null, ansOut, footerOut, actionsOut, waveOut, showTypingWave);
    }

    private void createStreamingAssistantCard(
            View[] rowOut,
            TextView[] ansOut,
            TextView[] footerOut,
            LinearLayout[] actionsOut,
            View[] waveOut,
            boolean showTypingWave
    ) {
        Context ctx = messagesContainer.getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);

        ImageView miniAva = new ImageView(ctx);
        ColgramAeroStyler.applyKolitiAvatar(miniAva);
        miniAva.setScaleType(ImageView.ScaleType.CENTER_CROP);
        row.addView(miniAva, LayoutHelper.createLinear(28, 28, 0, 2, 10, 0));

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard);
        bg.setCornerRadii(new float[]{dp(18), dp(18), dp(18), dp(18), dp(18), dp(18), dp(6), dp(6)});
        bg.setStroke(dp(1), cBorder);
        card.setBackground(bg);
        if (!isDark) card.setElevation(dp(1));

        ColgramMenuChrome.TypingWaveView wave = new ColgramMenuChrome.TypingWaveView(ctx, cAccent);
        wave.setVisibility(showTypingWave ? View.VISIBLE : View.GONE);
        card.addView(wave, LayoutHelper.createLinear(44, 22, 0, 2, 0, 2));

        TextView body = new TextView(ctx);
        body.setTextColor(cTextPrimary);
        body.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        body.setLineSpacing(dp(3f), 1f);
        body.setTextIsSelectable(true);
        body.setVisibility(showTypingWave ? View.GONE : View.VISIBLE);
        card.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView foot = new TextView(ctx);
        foot.setTextColor(cTextSecondary);
        foot.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        foot.setTypeface(AndroidUtilities.bold());
        foot.setPadding(dp(9), dp(4), dp(9), dp(4));
        foot.setMaxLines(1);
        foot.setEllipsize(TextUtils.TruncateAt.END);
        foot.setVisibility(View.GONE);
        card.addView(foot, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 2));

        HorizontalScrollView actionsScroll = new HorizontalScrollView(ctx);
        actionsScroll.setHorizontalScrollBarEnabled(false);
        actionsScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actionsScroll.addView(actions, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(actionsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        row.addView(card, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        animateBubbleEntrance(row, false);
        messagesContainer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 6, 12));
        scrollToBottomSmooth();

        if (rowOut != null) rowOut[0] = row;
        ansOut[0] = body;
        footerOut[0] = foot;
        actionsOut[0] = actions;
        if (waveOut != null) waveOut[0] = wave;
    }

    private void populateAnswerActions(LinearLayout actionsRow, String answerText, boolean alreadyInserted, boolean pluginInstalled, String retryPrompt) {
        actionsRow.removeAllViews();
        Context ctx = actionsRow.getContext();
        if (pluginInstalled) {
            View openPlug = makeIconTextPill(ctx, R.drawable.msg_settings, "Открыть Плагины",
                    isDark ? 0xFF0F3B2E : 0xFFD1FAE5, isDark ? 0xFF34D399 : 0xFF047857);
            openPlug.setOnClickListener(v -> {
                sheet.dismiss();
                if (parentFragment != null) parentFragment.presentFragment(new ColgramPluginsActivity());
            });
            actionsRow.addView(openPlug, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 30, 0, 0, 7, 0));
        }
        if (canWriteToActiveChat()) {
            String label = alreadyInserted ? "В поле ввода" : "Вставить";
            View insertBtn = makeIconTextPill(ctx, R.drawable.msg_edit, label,
                    alreadyInserted ? (isDark ? 0xFF0F3B2E : 0xFFD1FAE5) : (isDark ? 0xFF2D1422 : 0xFFFFE4E6),
                    alreadyInserted ? (isDark ? 0xFF34D399 : 0xFF047857) : ACCENT_CRIMSON);
            insertBtn.setOnClickListener(v -> {
                ColgramAiChatBridge.insertDraftIntoChat(chatActivity, answerText, false);
                sheet.dismiss();
            });
            actionsRow.addView(insertBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 30, 0, 0, 7, 0));
        }

        View copyBtn = makeIconTextPill(ctx, R.drawable.msg_copy, "Копировать", cChipBg, cIconMuted);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Koliti", answerText));
                Toast.makeText(ctx, "Скопировано", Toast.LENGTH_SHORT).show();
            }
        });
        actionsRow.addView(copyBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 30, 0, 0, 7, 0));

        if (retryPrompt != null && !retryPrompt.trim().isEmpty()) {
            View retryBtn = makeIconTextPill(ctx, R.drawable.msg_retry, "Ещё раз", cChipBg, cIconMuted);
            retryBtn.setOnClickListener(v -> {
                if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) return;
                android.view.ViewParent p = actionsRow.getParent();
                if (p != null) p = p.getParent();
                if (p != null) p = p.getParent();
                if (p instanceof View && ((View) p).getParent() == messagesContainer) {
                    messagesContainer.removeView((View) p);
                }
                submitPromptInternal(retryPrompt, false);
            });
            actionsRow.addView(retryBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 30));
        }
    }

    private void animateBubbleEntrance(View v, boolean fromRight) {
        v.setAlpha(0f);
        v.setTranslationY(dp(10));
        v.setTranslationX(fromRight ? dp(8) : -dp(6));
        v.animate()
                .alpha(1f)
                .translationY(0f)
                .translationX(0f)
                .setDuration(200L)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void setOrbState(ColgramAiOrbView.State st) {
        if (orbView != null) orbView.setState(st);
    }

    private ImageView makeIconBtn(Context ctx, int resId, int bgColor, int tintColor) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(resId);
        iv.setColorFilter(tintColor, PorterDuff.Mode.SRC_IN);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setPadding(dp(8), dp(8), dp(8), dp(8));
        if (bgColor != Color.TRANSPARENT) {
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(bgColor);
            if (bgColor == cChipBg) gd.setStroke(1, cBorder);
            iv.setBackground(gd);
        }
        ColgramMenuChrome.attachSpringPress(iv);
        return iv;
    }

    private View makeIconTextPill(Context ctx, int iconRes, String label, int bgColor, int fgColor) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(10), dp(4), dp(11), dp(4));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(999));
        gd.setStroke(1, cBorder);
        box.setBackground(gd);

        ImageView icon = new ImageView(ctx);
        icon.setImageResource(iconRes);
        icon.setColorFilter(fgColor, PorterDuff.Mode.SRC_IN);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        box.addView(icon, LayoutHelper.createLinear(13, 13, 0, 0, 5, 0));

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(fgColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        tv.setTypeface(AndroidUtilities.bold());
        tv.setSingleLine(true);
        box.addView(tv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        ColgramMenuChrome.attachSpringPress(box);
        return box;
    }

    private void updateVoiceOverPillUi(Context ctx) {
        if (voiceOverPill == null) return;
        boolean enabled = ColgramAiConfig.isVoiceOverEnabled(ctx);
        boolean speaking = ColgramKolitiVoice.isSpeakingNow();
        boolean cloneConfigured = ColgramAiConfig.hasVoiceCloneServer(ctx);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        if (speaking) {
            voiceOverPill.setText("Озвучка · Стоп");
            voiceOverPill.setTextColor(Color.WHITE);
            bg.setColor(ACCENT_EMERALD);
            bg.setStroke(dp(1), 0x8834D399);
        } else if (enabled) {
            voiceOverPill.setText(cloneConfigured ? "Клон голоса" : "Озвучка: ВКЛ");
            voiceOverPill.setTextColor(isDark ? 0xFF34D399 : 0xFF047857);
            bg.setColor(isDark ? 0x2210B981 : 0x1610B981);
            bg.setStroke(dp(1), 0x5510B981);
        } else {
            voiceOverPill.setText("Озвучка: ВЫКЛ");
            voiceOverPill.setTextColor(cTextSecondary);
            bg.setColor(cChipBg);
            bg.setStroke(dp(1), cBorder);
        }
        voiceOverPill.setBackground(bg);
    }

    private void applyTelemetryFooter(TextView foot, String rawFooter, Activity act) {
        if (foot == null) return;
        if (rawFooter == null || rawFooter.trim().isEmpty()) {
            foot.setVisibility(View.GONE);
            return;
        }
        String tps = extractRegexGroup(rawFooter, "\\(([0-9.]+)\\s*tok/s\\)");
        String genTok = extractRegexGroup(rawFooter, "gen\\s+([0-9]+)\\s*tok");
        String display;
        if (!tps.isEmpty() && !genTok.isEmpty()) {
            display = tps + " tok/s · " + genTok + " tok · Инфо";
        } else {
            display = shorten(rawFooter.trim(), 40) + " · Инфо";
        }
        foot.setVisibility(View.VISIBLE);
        foot.setText(display);
        foot.setTextColor(pal.textSecondary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(pal.chipSurface);
        foot.setBackground(bg);
        ColgramMenuChrome.attachSpringPress(foot);
        final String capturedRaw = rawFooter;
        foot.setOnClickListener(v -> {
            Activity host = act != null ? act : AndroidUtilities.findActivity(foot.getContext());
            if (host != null) showKolitiInfoSheet(host, capturedRaw);
        });
    }

    private static String extractRegexGroup(String src, String regex) {
        if (src == null || src.isEmpty()) return "";
        try {
            Matcher m = Pattern.compile(regex).matcher(src);
            if (m.find() && m.groupCount() >= 1) {
                return m.group(1);
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /**
     * Flagship frosted-glass Koliti Info & Telemetry BottomSheet showing live speed,
     * MAX reasoning state, voice engine, memory/sleep status, and hardware telemetry.
     */
    private void showKolitiInfoSheet(Activity act, String rawTelemetry) {
        if (cleanedUp.get() || act == null || act.isFinishing() || act.isDestroyed()) return;
        dismissTrackedDialog(activeInfoSheetRef);
        BottomSheet infoSheet = new BottomSheet(act, false);
        activeInfoSheetRef = new java.lang.ref.WeakReference<>(infoSheet);
        infoSheet.setOnDismissListener(d -> {
            if (activeInfoSheetRef.get() == infoSheet) {
                activeInfoSheetRef.clear();
            }
        });

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(18));
        ColgramAeroStyler.applyFlagshipSheetChrome(infoSheet, box, pal);

        // Top handle
        box.addView(ColgramUiKit.makeDragHandle(act, pal),
                LayoutHelper.createLinear(ColgramUiKit.HANDLE_WIDTH_DP, ColgramUiKit.HANDLE_HEIGHT_DP,
                        Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));

        // Clean native Telegram-style Header Card
        LinearLayout hero = new LinearLayout(act);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(14), dp(13), dp(14), dp(13));
        GradientDrawable heroBg = new GradientDrawable();
        heroBg.setColor(pal.chipSurface);
        heroBg.setCornerRadius(dp(16));
        hero.setBackground(heroBg);
        box.addView(hero, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        FrameLayout avaRing = new FrameLayout(act);
        GradientDrawable ringBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{ACCENT_CRIMSON, ACCENT_AMBER}
        );
        ringBg.setShape(GradientDrawable.OVAL);
        avaRing.setBackground(ringBg);
        avaRing.setPadding(dp(2), dp(2), dp(2), dp(2));
        ImageView ava = new ImageView(act);
        ColgramAeroStyler.applyKolitiAvatar(ava);
        ava.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avaRing.addView(ava, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        hero.addView(avaRing, LayoutHelper.createLinear(46, 46, 0, 0, 12, 0));

        LinearLayout heroTxt = new LinearLayout(act);
        heroTxt.setOrientation(LinearLayout.VERTICAL);
        hero.addView(heroTxt, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView heroTitle = new TextView(act);
        heroTitle.setText(org.colgram.core.ColgramDesignConfig.getKolitiDisplayName() + " Core Ultra");
        heroTitle.setTextColor(cTextPrimary);
        heroTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f);
        heroTitle.setTypeface(AndroidUtilities.bold());
        heroTxt.addView(heroTitle);

        boolean loaded = ColgramAiEngine.getInstance().isModelLoaded();
        TextView stateBadge = new TextView(act);
        stateBadge.setText(loaded ? "● Активна в RAM · Готова" : "● Глубокий сон · 0 МБ / 0% CPU");
        stateBadge.setTextColor(loaded ? (isDark ? 0xFF34D399 : 0xFF047857) : (isDark ? 0xFF93C5FD : 0xFF1D4ED8));
        stateBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        stateBadge.setTypeface(AndroidUtilities.bold());
        heroTxt.addView(stateBadge, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

        // Parse live telemetry numbers
        String tps = extractRegexGroup(rawTelemetry, "\\(([0-9.]+)\\s*tok/s\\)");
        String genTok = extractRegexGroup(rawTelemetry, "gen\\s+([0-9]+)\\s*tok");
        String ttftMs = extractRegexGroup(rawTelemetry, "ttft\\s+([0-9.]+)ms");
        String prefillMs = extractRegexGroup(rawTelemetry, "prefill\\s+([0-9.]+)ms");
        String reuseTok = extractRegexGroup(rawTelemetry, "reuse\\s+([0-9]+)tok");
        String latencySrc = !ttftMs.isEmpty() ? ttftMs : prefillMs;
        String prefillFmt = "";
        if (!latencySrc.isEmpty()) {
            try {
                double ms = Double.parseDouble(latencySrc);
                prefillFmt = ms >= 1000.0 ? String.format(Locale.US, "%.1f с", ms / 1000.0) : (Math.round(ms) + " мс");
            } catch (Throwable ignored) {}
        }

        // 2x2 Metric Grid
        boolean thinkModeOn = ColgramAiConfig.isThinkingEnabled(act);
        LinearLayout row1 = new LinearLayout(act);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(makeInfoMetricTile(act, "Скорость", tps.isEmpty() ? "Локально" : (tps + " tok/s"),
                genTok.isEmpty() ? "Офлайн ядро" : (genTok + " токенов"), pal.semanticAmber),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));
        row1.addView(makeInfoMetricTile(act, "Режим", thinkModeOn ? "Мышление" : "Турбо",
                (thinkModeOn ? "CoT" : "Мгновенный") + " · Q" + ColgramAiConfig.getKvQuantBits(act), pal.accentPrimary),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        box.addView(row1, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        boolean voiceOn = ColgramAiConfig.isVoiceOverEnabled(act);
        LinearLayout row2 = new LinearLayout(act);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(makeInfoMetricTile(act, "Озвучка", voiceOn ? "Включена" : "Выключена",
                ColgramKolitiVoice.getVoiceEngineSummary(act), pal.semanticEmerald),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));
        row2.addView(makeInfoMetricTile(act, "TTFT / KV", prefillFmt.isEmpty() ? "Готово" : prefillFmt,
                reuseTok.isEmpty() ? "FlashAttention" : ("Повтор кэша: " + reuseTok + " tok"), pal.semanticCyan),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        box.addView(row2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        // Structured Glass Spec Details Card
        LinearLayout specCard = new LinearLayout(act);
        specCard.setOrientation(LinearLayout.VERTICAL);
        specCard.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable specBg = new GradientDrawable();
        specBg.setColor(cCard);
        specBg.setCornerRadius(dp(18));
        specBg.setStroke(dp(1), cBorder);
        specCard.setBackground(specBg);

        int sleepSec = ColgramAiConfig.getIdleUnloadSeconds(act);
        String sleepLabel = sleepSec <= 0 ? "Отключён" : (sleepSec + " сек (0 МБ в простое)");
        String ctxLabel = (this.chatActivity != null && attachActiveChatContext)
                ? ("Чат: " + shorten(ColgramAiChatBridge.resolveChatTitle(this.chatActivity), 24))
                : "Свободный (изолированный)";
        String nativeCpu = org.colgram.core.ColgramNativeLlama.getSystemInfoSafe();
        if (nativeCpu.length() > 46) nativeCpu = nativeCpu.substring(0, 46) + "…";

        addInfoSpecRow(specCard, "Ядро ИИ", "Koliti Core Ultra · Текст + Vision", true);
        addInfoSpecRow(specCard, "Автосон RAM", sleepLabel, true);
        addInfoSpecRow(specCard, "Режим контекста", ctxLabel, true);
        addInfoSpecRow(specCard, "Язык диалога", "ru".equalsIgnoreCase(detectedUserLang) ? "Русский (RU)" : "English (EN)", true);
        String nexusStats = ColgramAiEngine.getInstance().getNexusStatusSummary();
        if (!TextUtils.isEmpty(nexusStats)) {
            addInfoSpecRow(specCard, "NEXUS v59", nexusStats, true);
        }
        addInfoSpecRow(specCard, "Движок CPU", nativeCpu, false);
        box.addView(specCard, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        // Action Buttons (adaptive horizontal / vertical)
        TextView studioOpenBtn = new TextView(act);
        studioOpenBtn.setText("Открыть Koliti Studio");
        studioOpenBtn.setGravity(Gravity.CENTER);
        studioOpenBtn.setTextColor(Color.WHITE);
        studioOpenBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        studioOpenBtn.setTypeface(AndroidUtilities.bold());
        studioOpenBtn.setMinHeight(dp(44));
        studioOpenBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
        studioOpenBtn.setMaxLines(2);
        studioOpenBtn.setEllipsize(TextUtils.TruncateAt.END);
        GradientDrawable stBg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[]{ACCENT_CRIMSON, ACCENT_CORAL});
        stBg.setCornerRadius(dp(14));
        studioOpenBtn.setBackground(stBg);
        ColgramMenuChrome.attachSpringPress(studioOpenBtn);
        studioOpenBtn.setOnClickListener(v -> {
            infoSheet.dismiss();
            sheet.dismiss();
            if (parentFragment != null) {
                parentFragment.presentFragment(new ColgramAiActivity());
            }
        });

        TextView closeInfoBtn = new TextView(act);
        closeInfoBtn.setText("Закрыть");
        closeInfoBtn.setGravity(Gravity.CENTER);
        closeInfoBtn.setTextColor(cTextPrimary);
        closeInfoBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        closeInfoBtn.setTypeface(AndroidUtilities.bold());
        closeInfoBtn.setMinHeight(dp(44));
        closeInfoBtn.setPadding(dp(12), dp(10), dp(12), dp(10));
        closeInfoBtn.setMaxLines(2);
        closeInfoBtn.setEllipsize(TextUtils.TruncateAt.END);
        GradientDrawable clBg = new GradientDrawable();
        clBg.setColor(cChipBg);
        clBg.setCornerRadius(dp(14));
        clBg.setStroke(dp(1), cBorder);
        closeInfoBtn.setBackground(clBg);
        ColgramMenuChrome.attachSpringPress(closeInfoBtn);
        closeInfoBtn.setOnClickListener(v -> infoSheet.dismiss());

        LinearLayout btns = ColgramUiKit.buildAdaptiveActionButtons(act, closeInfoBtn, studioOpenBtn, 1f, 1.4f);
        box.addView(btns, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        infoSheet.setCustomView(box);
        if (!act.isFinishing() && !act.isDestroyed()) {
            try {
                infoSheet.show();
            } catch (Throwable ignored) {}
        }
    }

    private LinearLayout makeInfoMetricTile(Activity act, String label, String value, String sub, int accentColor) {
        LinearLayout tile = new LinearLayout(act);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isDark ? ((accentColor & 0x00FFFFFF) | 0x1A000000) : ((accentColor & 0x00FFFFFF) | 0x10000000));
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), (accentColor & 0x00FFFFFF) | (isDark ? 0x44000000 : 0x30000000));
        tile.setBackground(bg);

        TextView lTv = new TextView(act);
        lTv.setText(label);
        lTv.setTextColor(cTextSecondary);
        lTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        lTv.setTypeface(AndroidUtilities.bold());
        lTv.setMaxLines(1);
        tile.addView(lTv);

        TextView vTv = new TextView(act);
        vTv.setText(value);
        vTv.setTextColor(cTextPrimary);
        vTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        vTv.setTypeface(AndroidUtilities.bold());
        vTv.setMaxLines(1);
        vTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(vTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 1));

        TextView sTv = new TextView(act);
        sTv.setText(sub);
        sTv.setTextColor(cTextSecondary);
        sTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
        sTv.setMaxLines(1);
        sTv.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(sTv);
        return tile;
    }

    private void addInfoSpecRow(LinearLayout parent, String key, String value, boolean withDivider) {
        Context ctx = parent.getContext();
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(7), 0, dp(7));

        TextView kTv = new TextView(ctx);
        kTv.setText(key);
        kTv.setTextColor(cTextSecondary);
        kTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        r.addView(kTv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 10, 0));

        TextView vTv = new TextView(ctx);
        vTv.setText(value);
        vTv.setTextColor(cTextPrimary);
        vTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        vTv.setTypeface(AndroidUtilities.bold());
        vTv.setGravity(Gravity.END);
        vTv.setMaxLines(1);
        vTv.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(vTv, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        parent.addView(r, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (withDivider) {
            View div = new View(ctx);
            div.setBackgroundColor(cBorder);
            parent.addView(div, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1));
        }
    }

    private void maybeSendWelcomeGreeting(Activity act, boolean autoPlay) {
        if (act == null || cleanedUp.get() || !sheet.isShowing() || activeSession == null
                || !activeSession.messages.isEmpty()
                || ColgramAiEngine.getInstance().isGeneratingForSession(activeSession.id)) return;
        // Zero canned assistant greeting messages injected into chat history: keep clean hero empty state.
        if (emptyStateView == null && messagesContainer != null && messagesContainer.getChildCount() == 0) {
            addHeroEmptyState();
        }
    }

    private static String findKolitiAudioTag(List<String> mediaPaths) {
        if (mediaPaths == null) return null;
        for (String p : mediaPaths) {
            if (p == null) continue;
            if (ColgramKolitiVoice.MEDIA_TAG_SONG.equals(p)
                    || ColgramKolitiVoice.MEDIA_TAG_GREET_RU.equals(p)
                    || ColgramKolitiVoice.MEDIA_TAG_GREET_EN.equals(p)
                    || p.startsWith(ColgramKolitiVoice.MEDIA_PREFIX_AUDIO_FILE)) {
                return p;
            }
        }
        return null;
    }

    private void renderTaggedAssistantAudioBubble(String text, String footer, String tag, boolean autoPlay) {
        if (ColgramKolitiVoice.MEDIA_TAG_SONG.equals(tag)) {
            addKolitiAudioBubble(false, text, footer, tag, R.raw.koliti_song, null, autoPlay);
        } else if (ColgramKolitiVoice.MEDIA_TAG_GREET_RU.equals(tag)) {
            addKolitiAudioBubble(false, text, footer, tag, R.raw.koliti_greet_ru, null, autoPlay);
        } else if (ColgramKolitiVoice.MEDIA_TAG_GREET_EN.equals(tag)) {
            addKolitiAudioBubble(false, text, footer, tag, R.raw.koliti_greet_en, null, autoPlay);
        } else if (tag.startsWith(ColgramKolitiVoice.MEDIA_PREFIX_AUDIO_FILE)) {
            String path = tag.substring(ColgramKolitiVoice.MEDIA_PREFIX_AUDIO_FILE.length());
            addKolitiAudioBubble(false, text, footer, tag, 0, path, autoPlay);
        }
    }

    private TextView addKolitiAudioBubble(
            boolean fromUser,
            String caption,
            String footer,
            String baseKey,
            int rawResId,
            String audioFilePath,
            boolean autoPlay
    ) {
        Context ctx = messagesContainer.getContext();
        final String playKey = baseKey + "_" + System.identityHashCode(new Object());

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(fromUser ? Gravity.END : Gravity.TOP);

        if (!fromUser) {
            ImageView miniAva = new ImageView(ctx);
            ColgramAeroStyler.applyKolitiAvatar(miniAva);
            miniAva.setScaleType(ImageView.ScaleType.CENTER_CROP);
            row.addView(miniAva, LayoutHelper.createLinear(28, 28, 0, 2, 10, 0));
        }

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(11), dp(13), dp(10));
        GradientDrawable bg = new GradientDrawable();
        if (fromUser) {
            bg.setColor(ACCENT_CRIMSON);
            bg.setCornerRadii(new float[]{dp(20), dp(20), dp(20), dp(20), dp(6), dp(6), dp(20), dp(20)});
        } else {
            bg.setColor(cCard);
            bg.setCornerRadii(new float[]{dp(18), dp(18), dp(18), dp(18), dp(18), dp(18), dp(6), dp(6)});
            bg.setStroke(dp(1), 0x44E11D48);
        }
        card.setBackground(bg);
        if (!isDark && !fromUser) card.setElevation(dp(1));

        LinearLayout playerRow = new LinearLayout(ctx);
        playerRow.setOrientation(LinearLayout.HORIZONTAL);
        playerRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(playerRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final ImageView playBtn = makeIconBtn(
                ctx,
                R.drawable.ic_play,
                fromUser ? 0x33FFFFFF : ACCENT_CRIMSON,
                Color.WHITE
        );
        playerRow.addView(playBtn, LayoutHelper.createLinear(38, 38, 0, 0, 10, 0));

        LinearLayout waveCol = new LinearLayout(ctx);
        waveCol.setOrientation(LinearLayout.VERTICAL);
        playerRow.addView(waveCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        final VoiceWaveformView waveform = new VoiceWaveformView(
                ctx,
                fromUser ? Color.WHITE : pal.accentPrimary,
                fromUser ? 0x55FFFFFF : pal.borderSubtle,
                Math.abs(baseKey.hashCode())
        );
        waveCol.addView(waveform, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 24));

        final TextView timerView = new TextView(ctx);
        String defaultTimerLabel;
        if (rawResId == R.raw.koliti_song) {
            defaultTimerLabel = "0:15 • Песня Koliti";
        } else if (fromUser) {
            defaultTimerLabel = (footer != null && !footer.trim().isEmpty()) ? footer.trim() : "Ваше голосовое";
        } else {
            defaultTimerLabel = "Голосовое Koliti";
        }
        timerView.setText(defaultTimerLabel);
        timerView.setTextColor(fromUser ? 0xF2FFFFFF : cTextSecondary);
        timerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        timerView.setMaxLines(1);
        timerView.setEllipsize(TextUtils.TruncateAt.END);
        waveCol.addView(timerView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

        TextView capTv = null;
        if (caption != null && !caption.trim().isEmpty()) {
            capTv = new TextView(ctx);
            capTv.setText(caption);
            capTv.setTextColor(fromUser ? Color.WHITE : cTextPrimary);
            capTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
            capTv.setLineSpacing(dp(2.5f), 1f);
            card.addView(capTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        if (footer != null && !footer.trim().isEmpty() && !fromUser) {
            TextView footTv = new TextView(ctx);
            footTv.setText(footer);
            footTv.setTextColor(cTextSecondary);
            footTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f);
            card.addView(footTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 5, 0, 0));
        }

        final ColgramKolitiVoice.PlaybackListener listener = (k, playing, posMs, durMs) -> {
            if (!playKey.equals(k)) return;
            playBtn.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            float progress = durMs > 0 ? Math.min(1f, Math.max(0f, (float) posMs / (float) durMs)) : 0f;
            waveform.setProgress(playing ? progress : 0f, playing);
            if (durMs > 0) {
                timerView.setText(ColgramKolitiVoice.formatDurationMs(posMs) + " / " + ColgramKolitiVoice.formatDurationMs(durMs));
            }
        };

        View.OnClickListener toggleClick = v -> {
            if (rawResId != 0) {
                ColgramKolitiVoice.toggleRawPlayback(ctx, playKey, rawResId, listener);
            } else if (audioFilePath != null && !audioFilePath.isEmpty()) {
                ColgramKolitiVoice.toggleFilePlayback(playKey, audioFilePath, listener);
            }
        };
        playBtn.setOnClickListener(toggleClick);
        playerRow.setOnClickListener(toggleClick);

        if (fromUser) {
            // CRITICAL: LayoutHelper.createLinear ALREADY scales dp -> px! Passing dp(236) previously
            // caused double-dp multiplication (2124px wide on 3x phones, clipping the entire bubble)!
            float screenDp = AndroidUtilities.displaySize.x > 0 && AndroidUtilities.density > 0f
                    ? (AndroidUtilities.displaySize.x / AndroidUtilities.density) : 360f;
            int userCardDp = Math.min(256, Math.max(198, (int) screenDp - 80));
            row.addView(card, LayoutHelper.createLinear(userCardDp, LayoutHelper.WRAP_CONTENT));
            animateBubbleEntrance(row, true);
            messagesContainer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 40, 4, 0, 12));
        } else {
            row.addView(card, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            animateBubbleEntrance(row, false);
            messagesContainer.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 6, 12));
        }
        scrollToBottomSmooth();

        if (autoPlay) {
            if (rawResId != 0) {
                ColgramKolitiVoice.playRawResource(ctx, playKey, rawResId, listener);
            } else if (audioFilePath != null && !audioFilePath.isEmpty()) {
                ColgramKolitiVoice.playAudioFile(playKey, audioFilePath, listener);
            }
        }
        return capTv;
    }

    private void toggleVoiceInput(Activity act) {
        if (act == null) return;
        if (recordingVoiceNote) {
            toggleDirectVoiceRecording(act);
            return;
        }
        if (listeningSpeech) {
            stopVoiceRecognition();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 23
                && act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            ColgramAiActivity.pendingSheetForVoice = this;
            act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, ColgramAiActivity.REQ_PERM_MIC_KOLITI);
            Toast.makeText(act, "Разрешите микрофон, чтобы говорить с Koliti", Toast.LENGTH_SHORT).show();
            return;
        }
        ColgramKolitiVoice.stopPlayback();
        ColgramKolitiVoice.stopSpeaking();

        // For Russian (default), go straight to our built-in 100% offline Vosk Zipformer voice-note pipeline:
        // records a playable ГС bubble, transcribes offline (~200 ms), and Koliti replies immediately with zero popups.
        if ("ru".equals(detectedUserLang)) {
            toggleDirectVoiceRecording(act);
            return;
        }

        // In Max Anonymity mode, hard-block Android cloud SpeechRecognizer and stay strictly on offline recording.
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            toggleDirectVoiceRecording(act);
            return;
        }
        if (SpeechRecognizer.isRecognitionAvailable(act)) {
            startLiveSpeechRecognition(act);
            return;
        }
        // Fallback 1: System voice recognition Activity if present
        try {
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru".equals(detectedUserLang) ? "ru-RU" : "en-US");
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Говорите с Koliti…");
            if (intent.resolveActivity(act.getPackageManager()) != null) {
                ColgramAiActivity.pendingSheetForVoice = this;
                startSheetActivityForResult(act, intent, ColgramAiActivity.REQ_VOICE_RECOGNIZE);
                return;
            }
        } catch (Throwable ignored) {}
        // Fallback 2: Direct offline voice note recording
        toggleDirectVoiceRecording(act);
    }

    private void startLiveSpeechRecognition(Activity act) {
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            toggleDirectVoiceRecording(act);
            return;
        }
        try {
            stopVoiceRecognition();
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(act);
            listeningSpeech = true;
            updateMicButtonUi();
            statusLine.setText("Слушаю вас…");

            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru".equals(detectedUserLang) ? "ru-RU" : "en-US");
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);

            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || act.isFinishing() || act.isDestroyed()) return;
                        statusLine.setText("Говорите…");
                    });
                }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rmsdB) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || act.isFinishing() || act.isDestroyed()) return;
                        statusLine.setText("Распознаю речь…");
                    });
                }
                @Override public void onError(int error) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || act.isFinishing() || act.isDestroyed()) return;
                        stopVoiceRecognition();
                        statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
                        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            Toast.makeText(act, "Речь не распознана — попробуйте ещё раз", Toast.LENGTH_SHORT).show();
                        } else {
                            // Offer direct recording if device lacks online/offline speech engine
                            toggleDirectVoiceRecording(act);
                        }
                    });
                }
                @Override public void onResults(Bundle results) {
                    ArrayList<String> matches = results != null ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (cleanedUp.get() || act.isFinishing() || act.isDestroyed()) return;
                        stopVoiceRecognition();
                        if (matches != null && !matches.isEmpty() && !TextUtils.isEmpty(matches.get(0))) {
                            onVoiceRecognizedResult(matches.get(0));
                        } else {
                            statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
                        }
                    });
                }
                @Override public void onPartialResults(Bundle partialResults) {
                    ArrayList<String> partial = partialResults != null ? partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                    if (partial != null && !partial.isEmpty() && !TextUtils.isEmpty(partial.get(0))) {
                        String live = partial.get(0);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (cleanedUp.get() || act.isFinishing() || act.isDestroyed()) return;
                            promptInput.setText(live);
                            promptInput.setSelection(live.length());
                        });
                    }
                }
                @Override public void onEvent(int eventType, Bundle params) {}
            });
            speechRecognizer.startListening(intent);
        } catch (Throwable err) {
            stopVoiceRecognition();
            toggleDirectVoiceRecording(act);
        }
    }

    public void onVoiceRecognizedResult(String spokenText) {
        if (spokenText == null || spokenText.trim().isEmpty()) return;
        String clean = spokenText.trim();
        promptInput.setText("");
        if (!busyGenerating && !ColgramAiEngine.getInstance().isBusy()) {
            submitPrompt(clean);
        } else {
            promptInput.setText(clean);
            promptInput.setSelection(clean.length());
        }
    }

    private void toggleDirectVoiceRecording(Activity act) {
        if (act == null) return;
        if (!recordingVoiceNote) {
            if (android.os.Build.VERSION.SDK_INT >= 23
                    && act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                ColgramAiActivity.pendingSheetForVoice = this;
                act.requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, ColgramAiActivity.REQ_PERM_MIC_KOLITI);
                Toast.makeText(act, "Разрешите доступ к микрофону", Toast.LENGTH_SHORT).show();
                return;
            }
            stopVoiceRecognition();
            File dir = new File(act.getFilesDir(), "koliti_voice_notes");
            File out = new File(dir, "voice_" + System.currentTimeMillis() + ".m4a");
            if (ColgramKolitiVoice.startRecording(out)) {
                recordingVoiceNote = true;
                voiceRecordStartMs = System.currentTimeMillis();
                // Sequence mic flow: warm offline ASR first while speaking; warm LLM only after recording stops.
                ColgramKolitiVoice.warmUpOfflineAsrAsync(act);
                updateMicButtonUi();
                statusLine.setText("Запись голоса… Нажмите микрофон или Отправить");
            } else {
                Toast.makeText(act, "Микрофон недоступен на этом устройстве", Toast.LENGTH_SHORT).show();
            }
        } else {
            recordingVoiceNote = false;
            long recDurMs = voiceRecordStartMs > 0L ? Math.max(500L, System.currentTimeMillis() - voiceRecordStartMs) : 0L;
            voiceRecordStartMs = 0L;
            updateMicButtonUi();
            File recorded = ColgramKolitiVoice.stopRecording();
            if (recorded != null && recorded.isFile()) {
                if (emptyStateView != null) {
                    messagesContainer.removeView(emptyStateView);
                    emptyStateView = null;
                }
                final String tag = ColgramKolitiVoice.MEDIA_PREFIX_AUDIO_FILE + recorded.getAbsolutePath();
                String durTitle = recDurMs > 0L
                        ? (ColgramKolitiVoice.formatDurationMs((int) recDurMs) + " • Ваше ГС")
                        : "Ваше голосовое";
                final TextView captionView = addKolitiAudioBubble(
                        true,
                        "Распознаю речь…",
                        durTitle,
                        tag,
                        0,
                        recorded.getAbsolutePath(),
                        false
                );
                // Show Koliti's live typing card IMMEDIATELY so the user sees instant responsiveness!
                final boolean canStreamNow = !busyGenerating && !ColgramAiEngine.getInstance().isBusy();
                final View[] preRow = new View[1];
                final TextView[] preAns = new TextView[1];
                final TextView[] preFoot = new TextView[1];
                final LinearLayout[] preAct = new LinearLayout[1];
                final View[] preWave = new View[1];
                if (canStreamNow) {
                    createStreamingAssistantCard(preRow, preAns, preFoot, preAct, preWave, true);
                    setBusyUi(true);
                }
                statusLine.setText("Слушаю ваше ГС…");
                setOrbState(ColgramAiOrbView.State.THINKING);
                // 100% offline Vosk Zipformer ASR — sequence ASR first, then warm LLM once transcript arrives.
                ColgramKolitiVoice.transcribeAudioFileAsync(act, recorded, transcript -> AndroidUtilities.runOnUIThread(() -> {
                    if (cleanedUp.get() || !sheet.isShowing()) return;
                    String clean = transcript == null ? "" : transcript.trim();
                    if (!clean.isEmpty()) {
                        String bubbleCap = "«" + clean + "»";
                        if (captionView != null) {
                            captionView.setText(bubbleCap);
                        }
                        if (activeSession != null) {
                            ColgramAiChatStore.appendMessage(activeSession.id, "user", bubbleCap, durTitle,
                                    java.util.Collections.singletonList(tag));
                            updateHeaderForSession();
                        }
                        if (canStreamNow && preAns[0] != null) {
                            submitPromptWithCard(clean, false, preRow[0], preAns[0], preFoot[0], preAct[0], preWave[0]);
                        } else if (!busyGenerating && !ColgramAiEngine.getInstance().isBusy()) {
                            submitPromptInternal(clean, false);
                        } else {
                            promptInput.setText(clean);
                            promptInput.setSelection(clean.length());
                            statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
                        }
                    } else {
                        String fallbackCap = "Голосовое сообщение (речь не распознана)";
                        if (captionView != null) {
                            captionView.setText(fallbackCap);
                        }
                        if (activeSession != null) {
                            ColgramAiChatStore.appendMessage(activeSession.id, "user", fallbackCap, durTitle,
                                    java.util.Collections.singletonList(tag));
                            updateHeaderForSession();
                        }
                        if (canStreamNow && preAns[0] != null) {
                            if (preWave[0] != null) preWave[0].setVisibility(View.GONE);
                            preAns[0].setVisibility(View.VISIBLE);
                            preAns[0].setText("Не расслышал голосовое — попробуй сказать чуть громче или напиши текстом.");
                            setBusyUi(false);
                        }
                        setOrbState(ColgramAiOrbView.State.IDLE);
                        statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
                    }
                }));
            } else {
                statusLine.setText(ColgramAiEngine.getInstance().buildStatusSummary(act));
            }
        }
    }

    private void stopVoiceRecognition() {
        listeningSpeech = false;
        if (speechRecognizer != null) {
            try { speechRecognizer.stopListening(); } catch (Throwable ignored) {}
            try { speechRecognizer.cancel(); } catch (Throwable ignored) {}
            try { speechRecognizer.destroy(); } catch (Throwable ignored) {}
            speechRecognizer = null;
        }
        updateMicButtonUi();
    }

    private void updateMicButtonUi() {
        if (micButton == null) return;
        boolean active = listeningSpeech || recordingVoiceNote;
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(active ? ACCENT_CRIMSON : cChipBg);
        if (!active) gd.setStroke(1, cBorder);
        micButton.setBackground(gd);
        micButton.setColorFilter(active ? Color.WHITE : cIconMuted, PorterDuff.Mode.SRC_IN);
    }

    private static final class VoiceWaveformView extends View {
        private static final int BAR_COUNT = 22;
        private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint idlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF barRect = new RectF();
        private final float[] heights = new float[BAR_COUNT];
        private float progress = 0f;
        private boolean animating = false;

        VoiceWaveformView(Context ctx, int activeColor, int idleColor, int seed) {
            super(ctx);
            activePaint.setColor(activeColor);
            idlePaint.setColor(idleColor);
            int s = seed == 0 ? 17 : seed;
            for (int i = 0; i < BAR_COUNT; i++) {
                s = (s * 1103515245 + 12345) & 0x7fffffff;
                float env = (float) Math.sin(Math.PI * (i + 1.0) / (BAR_COUNT + 1.0));
                heights[i] = 0.24f + 0.72f * (0.4f * env + 0.6f * ((s % 100) / 100f));
            }
        }

        void setProgress(float p, boolean isPlaying) {
            this.progress = Math.max(0f, Math.min(1f, p));
            this.animating = isPlaying;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float gap = dp(2f);
            float barW = Math.max(1.5f, (w - gap * (BAR_COUNT - 1)) / (float) BAR_COUNT);
            float r = barW * 0.5f;
            float cy = h * 0.5f;
            long now = animating ? android.os.SystemClock.uptimeMillis() : 0L;
            for (int i = 0; i < BAR_COUNT; i++) {
                float frac = (float) i / (float) BAR_COUNT;
                float amp = heights[i];
                if (animating) {
                    float wave = (float) (0.14 * Math.sin(now * 0.012 + i * 0.65));
                    amp = Math.max(0.22f, Math.min(1f, amp + wave));
                }
                float bh = Math.max(dp(4f), h * amp);
                float left = i * (barW + gap);
                barRect.set(left, cy - bh * 0.5f, left + barW, cy + bh * 0.5f);
                canvas.drawRoundRect(barRect, r, r, frac <= progress ? activePaint : idlePaint);
            }
        }
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }
}
