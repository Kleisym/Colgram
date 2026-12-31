package org.telegram.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramPowerGuard;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBar;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ColgramSpotlightOverlay — live interactive coachmark overlay attached to the current Activity's
 * decorView.
 *
 * Features:
 * - Hardware-accelerated dimmed scrim (0xA8000000) with smooth animated rounded cutout (EVEN_ODD)
 * - Live target lookup by view tag ("guide_<id>" via setTag or TAG_GUIDE_KEY), ActionBar item ID,
 *   RecyclerListView row index (with automatic centered scrolling), or text match fallback
 * - Directional arrow + compact floating card ("Шаг i/N", "Далее", "Пропустить")
 * - Tap-through spotlight hole: tapping the real highlighted View executes the real action and
 *   auto-advances to the next step
 * - Auto-cleans on Back key, host fragment detach, overlay detach, or finish (zero leaks)
 */
public final class ColgramSpotlightOverlay extends FrameLayout {

    /** Keyed tag ID so views using default setTag(Object) (e.g. TAG_NOT_SECTION) stay intact. */
    public static final int TAG_GUIDE_KEY = 0x636f6c67;

    private static final int SCRIM_COLOR = 0xA8000000;
    private static final float CUTOUT_RADIUS_DP = 14f;
    private static final float CUTOUT_PAD_DP = 6f;
    private static final float KOLITI_RADIUS_DP = 16f;
    private static final float KOLITI_CLEARANCE_DP = 10f;
    private static final int MAX_SCROLL_SCAN_ATTEMPTS = 8;
    private static final int MAX_TRANSITION_RETRIES = 2;
    private static final long TRANSITION_RETRY_MS = 220L;

    private static WeakReference<ColgramSpotlightOverlay> activeOverlayRef;

    public static final class Step {
        public final String targetTag;
        public final int actionBarItemId;
        public final int recyclerRowPosition;
        public final String rowTextHint;
        public final String title;
        public final String description;
        public final String hintBadge;
        public final boolean allowTapThrough;
        public final String kolitiSpeech;
        public final String tip;
        public final int stepAccent;

        public Step(
                String targetTag,
                int actionBarItemId,
                int recyclerRowPosition,
                String rowTextHint,
                String title,
                String description,
                String hintBadge,
                boolean allowTapThrough
        ) {
            this(targetTag, actionBarItemId, recyclerRowPosition, rowTextHint,
                    title, description, hintBadge, allowTapThrough, "", "", 0);
        }

        public Step(
                String targetTag,
                int actionBarItemId,
                int recyclerRowPosition,
                String rowTextHint,
                String title,
                String description,
                String hintBadge,
                boolean allowTapThrough,
                String kolitiSpeech,
                String tip,
                int stepAccent
        ) {
            this.targetTag = targetTag == null ? "" : targetTag.trim();
            this.actionBarItemId = actionBarItemId;
            this.recyclerRowPosition = recyclerRowPosition;
            this.rowTextHint = rowTextHint == null ? "" : rowTextHint.trim();
            this.title = title == null ? "" : title;
            this.description = description == null ? "" : description;
            this.hintBadge = hintBadge == null ? "" : hintBadge;
            this.allowTapThrough = allowTapThrough;
            this.kolitiSpeech = kolitiSpeech == null ? "" : kolitiSpeech.trim();
            this.tip = tip == null ? "" : tip.trim();
            this.stepAccent = stepAccent;
        }

        public static Step forTag(String tag, String title, String description) {
            return new Step(tag, 0, -1, "", title, description, "Нажмите на выделенную область", true);
        }

        public static Step forTagOrText(String tag, String rowTextHint, String title, String description) {
            return new Step(tag, 0, -1, rowTextHint, title, description, "Нажмите на элемент или «Далее»", true);
        }

        public static Step forActionBarItem(int itemId, String fallbackTag, String title, String description) {
            return new Step(fallbackTag, itemId, -1, "", title, description, "Нажмите на кнопку в шапке", true);
        }

        public static Step forRecyclerRow(int adapterPosition, String fallbackTag, String rowTextHint,
                                          String title, String description) {
            return new Step(fallbackTag, 0, adapterPosition, rowTextHint, title, description,
                    "Нажмите на строку или «Далее»", true);
        }

        public static Step floating(String title, String description) {
            return new Step("", 0, -1, "", title, description, "Нажмите «Далее»", false);
        }
    }

    private final Activity activity;
    private final WeakReference<BaseFragment> hostFragmentRef;
    private final WeakReference<View> rootScopeRef;
    private final WeakReference<ActionBar> actionBarRef;
    private final WeakReference<SimpleActionBar> simpleActionBarRef;
    private final Theme.ResourcesProvider resourcesProvider;
    private final ColgramAeroStyler.Palette palette;
    private final List<Step> steps;
    private final Runnable onFinishCallback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean dismissed = new AtomicBoolean(false);
    private final AtomicBoolean modalSuppressed = new AtomicBoolean(false);

    // Pre-allocated drawing primitives (strictly zero allocations in onDraw)
    private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint kolitiFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint kolitiStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path scrimPath = new Path();
    private final Path arrowPath = new Path();
    private final Path arrowStrokePath = new Path();
    private final Path kolitiCapPath = new Path();
    private final Path kolitiTasselPath = new Path();

    private final RectF startCutoutRect = new RectF();
    private final RectF targetCutoutRect = new RectF();
    private final RectF currentCutoutRect = new RectF();
    private final RectF hitCutoutRect = new RectF();
    private final RectF haloRect = new RectF();
    private final RectF kolitiTmpRect = new RectF();
    private final RectF nextRectScratch = new RectF();
    private final float[] pointerTargetScratch = new float[2];
    private final int[] tmpLocA = new int[2];
    private final int[] tmpLocB = new int[2];
    private final int[] tmpLocC = new int[2];

    private int currentStepIndex = 0;
    private int scrollScanAttempts = 0;
    private int scanDirection = 1;
    private int transitionRetries = 0;
    private boolean hasTarget = false;
    private boolean cardAboveTarget = false;
    private boolean kolitiAboveCard = true;
    private boolean kolitiOnLeft = true;
    private float kolitiCx = 0f;
    private float kolitiCy = 0f;
    private float pulsePhase = 0f;
    private float attentionBump = 0f;

    private ValueAnimator morphAnimator;
    private ValueAnimator pulseAnimator;
    private Runnable pendingResolveTask;
    private Runnable pendingAutoAdvanceTask;
    private Runnable pendingLayoutDebounce;
    private Object backInvokedCallback;
    private int lastPositionedTop = -1;

    private final LinearLayout cardContainer;
    private final TextView stepPillView;
    private final TextView titleView;
    private final TextView descView;
    private final TextView tipView;
    private final TextView prevBtn;
    private final TextView skipBtn;
    private final TextView nextBtn;

    private final View.OnAttachStateChangeListener hostDetachListener = new View.OnAttachStateChangeListener() {
        @Override
        public void onViewAttachedToWindow(@NonNull View v) {}

        @Override
        public void onViewDetachedFromWindow(@NonNull View v) {
            dismiss();
        }
    };

    private final ViewTreeObserver.OnGlobalLayoutListener globalLayoutListener = () -> {
        if (dismissed.get() || !isAttachedToWindow()) return;
        if (pendingLayoutDebounce != null) {
            mainHandler.removeCallbacks(pendingLayoutDebounce);
        }
        pendingLayoutDebounce = () -> {
            pendingLayoutDebounce = null;
            if (!dismissed.get() && isAttachedToWindow() && pendingResolveTask == null) {
                scheduleResolveCurrentStep(0L, false);
            }
        };
        mainHandler.postDelayed(pendingLayoutDebounce, 48L);
    };

    // -------------------------------------------------------------------------
    // Public Static API
    // -------------------------------------------------------------------------

    public static ColgramSpotlightOverlay start(BaseFragment fragment, List<Step> steps) {
        return start(fragment, steps, null);
    }

    public static ColgramSpotlightOverlay start(BaseFragment fragment, List<Step> steps, Runnable onFinish) {
        if (fragment == null || steps == null || steps.isEmpty()) return null;
        Activity act = fragment.getParentActivity();
        if (!isValidActivity(act)) return null;
        return startInternal(act, fragment, fragment.getFragmentView(), fragment.getActionBar(),
                fragment.getResourceProvider(), steps, onFinish);
    }

    public static ColgramSpotlightOverlay start(Activity activity, View rootScope, ActionBar actionBar,
                                                List<Step> steps, Runnable onFinish) {
        if (!isValidActivity(activity) || steps == null || steps.isEmpty()) return null;
        return startInternal(activity, null, rootScope, actionBar, null, steps, onFinish);
    }

    public static ColgramSpotlightOverlay startForGuide(BaseFragment fragment, String guideId) {
        if (fragment == null || TextUtils.isEmpty(guideId)) return null;
        List<Step> built = ColgramGuideSheet.buildSpotlightSteps(guideId, fragment);
        if (built == null || built.isEmpty()) return null;
        return start(fragment, built, () -> {
            Activity act = fragment.getParentActivity();
            if (isValidActivity(act)) {
                ColgramGuideSheet.markGuideSeen(act, guideId);
            }
        });
    }

    public static void dismissActive() {
        ColgramSpotlightOverlay active = activeOverlayRef != null ? activeOverlayRef.get() : null;
        if (active != null) {
            active.dismiss();
        }
        activeOverlayRef = null;
    }

    public static boolean isShowing() {
        ColgramSpotlightOverlay active = activeOverlayRef != null ? activeOverlayRef.get() : null;
        return active != null && !active.dismissed.get() && active.isAttachedToWindow();
    }

    private static ColgramSpotlightOverlay startInternal(
            Activity activity,
            BaseFragment hostFragment,
            View rootScope,
            ActionBar actionBar,
            Theme.ResourcesProvider rp,
            List<Step> steps,
            Runnable onFinish
    ) {
        dismissActive();
        if (activity.getWindow() == null || !(activity.getWindow().getDecorView() instanceof ViewGroup)) {
            return null;
        }
        ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
        ColgramSpotlightOverlay overlay = new ColgramSpotlightOverlay(
                activity, hostFragment, rootScope, actionBar, rp, new ArrayList<>(steps), onFinish);
        activeOverlayRef = new WeakReference<>(overlay);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        decor.addView(overlay, lp);
        overlay.requestFocus();
        return overlay;
    }

    private static boolean isValidActivity(Activity act) {
        return act != null && !act.isFinishing() && !act.isDestroyed();
    }

    // -------------------------------------------------------------------------
    // Constructor & Floating Card Construction
    // -------------------------------------------------------------------------

    private ColgramSpotlightOverlay(
            Activity activity,
            BaseFragment hostFragment,
            View rootScope,
            ActionBar actionBar,
            Theme.ResourcesProvider rp,
            List<Step> steps,
            Runnable onFinish
    ) {
        super(activity);
        this.activity = activity;
        this.hostFragmentRef = new WeakReference<>(hostFragment);
        this.rootScopeRef = new WeakReference<>(rootScope);
        this.actionBarRef = new WeakReference<>(actionBar);
        this.simpleActionBarRef = new WeakReference<>(hostFragment != null ? hostFragment.getSimpleActionBar() : null);
        this.resourcesProvider = rp;
        this.palette = ColgramAeroStyler.Palette.resolve(rp);
        this.steps = steps;
        this.onFinishCallback = onFinish;
        ColgramGuideStageView.ensureRealKolitiBitmap(activity);

        setWillNotDraw(false);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClipChildren(false);
        setClipToPadding(false);
        if (Build.VERSION.SDK_INT >= 21) {
            setElevation(dp(32));
        }

        scrimPaint.setStyle(Paint.Style.FILL);
        scrimPaint.setColor(SCRIM_COLOR);
        scrimPath.setFillType(Path.FillType.EVEN_ODD);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(2f, dp(2f)));
        borderPaint.setColor(palette.accentPrimary);

        haloPaint.setStyle(Paint.Style.STROKE);
        haloPaint.setStrokeWidth(Math.max(1.5f, dp(1.5f)));

        arrowPaint.setStyle(Paint.Style.FILL);
        arrowPaint.setColor(palette.cardElevated);

        arrowStrokePaint.setStyle(Paint.Style.STROKE);
        arrowStrokePaint.setStrokeWidth(Math.max(0.85f, dp(0.85f)));
        arrowStrokePaint.setColor(palette.borderSubtle);

        kolitiFillPaint.setStyle(Paint.Style.FILL);
        kolitiStrokePaint.setStyle(Paint.Style.STROKE);
        kolitiStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        kolitiStrokePaint.setStrokeJoin(Paint.Join.ROUND);

        // Clean Telegram-style floating speech card guided by REAL Professor Koliti
        cardContainer = new LinearLayout(activity);
        cardContainer.setOrientation(LinearLayout.VERTICAL);
        cardContainer.setPadding(dp(16), dp(13), dp(16), dp(14));
        cardContainer.setBackground(ColgramUiKit.makeRoundedBg(
                palette.cardElevated,
                16f,
                palette.borderSubtle,
                0.85f
        ));
        if (Build.VERSION.SDK_INT >= 21) {
            cardContainer.setElevation(dp(10));
        }

        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        cardContainer.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 6));

        // CG68/CG84: Clean 32dp circular Koliti/Colgram avatar in card header (respects custom name/avatar & non-Koliti builds)
        ImageView kolitiAvatar = new ImageView(activity);
        if (ColgramBuildFlags.KOLITI_ENABLED) {
            ColgramAeroStyler.applyKolitiAvatar(kolitiAvatar);
        } else {
            kolitiAvatar.setImageResource(R.drawable.msg_info);
            kolitiAvatar.setColorFilter(palette.accentPrimary, android.graphics.PorterDuff.Mode.SRC_IN);
        }
        kolitiAvatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        android.graphics.drawable.GradientDrawable avatarBg = new android.graphics.drawable.GradientDrawable();
        avatarBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        avatarBg.setColor(palette.chipSurface);
        avatarBg.setStroke(Math.max(1, dp(1f)), palette.borderSubtle);
        kolitiAvatar.setBackground(avatarBg);
        if (Build.VERSION.SDK_INT >= 21) {
            kolitiAvatar.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            kolitiAvatar.setClipToOutline(true);
        }
        topRow.addView(kolitiAvatar, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        stepPillView = new TextView(activity);
        stepPillView.setText(resolveGuideBrandLabel() + " · шаг 1 из " + steps.size());
        stepPillView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        stepPillView.setTypeface(AndroidUtilities.bold());
        stepPillView.setTextColor(palette.accentPrimary);
        stepPillView.setSingleLine(true);
        topRow.addView(stepPillView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        ImageView closeBtn = new ImageView(activity);
        closeBtn.setImageResource(R.drawable.msg_close);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setPadding(dp(5), dp(5), dp(5), dp(5));
        closeBtn.setColorFilter(palette.textSecondary, android.graphics.PorterDuff.Mode.SRC_IN);
        closeBtn.setContentDescription("Закрыть подсказку");
        ColgramMenuChrome.attachTactileFeedback(
                closeBtn, 99f,
                ColgramUiKit.withAlpha(palette.textPrimary, palette.dark ? 0x16 : 0x0C),
                0,
                ColgramUiKit.withAlpha(palette.textPrimary, palette.dark ? 0x26 : 0x18));
        closeBtn.setOnClickListener(v -> dismiss());
        topRow.addView(closeBtn, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL));

        titleView = new TextView(activity);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(palette.textPrimary);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        cardContainer.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        descView = new TextView(activity);
        descView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        descView.setTextColor(palette.textSecondary);
        descView.setLineSpacing(dp(2.2f), 1.0f);
        cardContainer.addView(descView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        tipView = new TextView(activity);
        tipView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
        tipView.setTextColor(palette.textSecondary);
        tipView.setLineSpacing(dp(1.5f), 1.0f);
        tipView.setVisibility(GONE);
        cardContainer.addView(tipView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        cardContainer.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        prevBtn = ColgramUiKit.makeCtaButton(
                activity, palette, "Назад",
                palette.cardSurface, palette.textPrimary, true, palette.borderSubtle);
        prevBtn.setMinHeight(dp(40));
        prevBtn.setVisibility(GONE);
        prevBtn.setOnClickListener(v -> stepBackward());
        btnRow.addView(prevBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 0.9f, 0, 0, 8, 0));

        skipBtn = ColgramUiKit.makeCtaButton(
                activity, palette, "Пропустить",
                palette.cardSurface, palette.textSecondary, true, palette.borderSubtle);
        skipBtn.setMinHeight(dp(40));
        skipBtn.setOnClickListener(v -> dismiss());
        btnRow.addView(skipBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 0.95f, 0, 0, 8, 0));

        nextBtn = ColgramUiKit.makeCtaButton(
                activity, palette, "Далее",
                palette.accentPrimary, palette.onAccentPrimary, false, 0);
        nextBtn.setMinHeight(dp(40));
        nextBtn.setOnClickListener(v -> advanceStep());
        btnRow.addView(nextBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.2f));

        int maxCardW = resolveCardWidth(activity);
        addView(cardContainer, new FrameLayout.LayoutParams(
                maxCardW, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
    }

    private static int resolveCardWidth(Context ctx) {
        int sw = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.x > 0
                ? AndroidUtilities.displaySize.x : dp(360);
        return Math.max(dp(240), Math.min(sw - dp(28), dp(380)));
    }

    // -------------------------------------------------------------------------
    // Lifecycle & Cleanup (Zero Leaked Windows / Animators / Listeners)
    // -------------------------------------------------------------------------

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ColgramGuideStageView.ensureRealKolitiBitmap(getContext());
        if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(false, true)) {
            ColgramGlobalOrbController.pushModalSuppression();
        }
        View scope = rootScopeRef.get();
        if (scope != null) {
            scope.addOnAttachStateChangeListener(hostDetachListener);
            try {
                scope.getViewTreeObserver().addOnGlobalLayoutListener(globalLayoutListener);
            } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 33 && activity != null && backInvokedCallback == null) {
            try {
                android.window.OnBackInvokedCallback cb = this::dismiss;
                activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb);
                backInvokedCallback = cb;
            } catch (Throwable ignored) {}
        }
        setAlpha(0f);
        if (ColgramMenuChrome.canRunRichMotion(getContext())) {
            animate().alpha(1f).setDuration(200L).setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT).start();
        } else {
            setAlpha(1f);
        }
        bindCurrentStep(true);
        startPulseAnimatorIfAllowed();
    }

    @Override
    protected void onDetachedFromWindow() {
        cleanupInternal();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE && !dismissed.get()) {
            startPulseAnimatorIfAllowed();
        } else {
            stopPulseAnimator();
        }
    }

    public void dismiss() {
        if (!dismissed.compareAndSet(false, true)) return;
        cleanupInternal();
        if (getParent() instanceof ViewGroup) {
            ((ViewGroup) getParent()).removeView(this);
        }
    }

    private void cleanupInternal() {
        if (pendingResolveTask != null) {
            mainHandler.removeCallbacks(pendingResolveTask);
            pendingResolveTask = null;
        }
        if (pendingAutoAdvanceTask != null) {
            mainHandler.removeCallbacks(pendingAutoAdvanceTask);
            pendingAutoAdvanceTask = null;
        }
        if (pendingLayoutDebounce != null) {
            mainHandler.removeCallbacks(pendingLayoutDebounce);
            pendingLayoutDebounce = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        animate().setListener(null).cancel();
        if (morphAnimator != null) {
            ValueAnimator a = morphAnimator;
            morphAnimator = null;
            a.removeAllUpdateListeners();
            a.removeAllListeners();
            a.cancel();
        }
        stopPulseAnimator();

        View scope = rootScopeRef.get();
        if (scope != null) {
            try {
                scope.removeOnAttachStateChangeListener(hostDetachListener);
            } catch (Throwable ignored) {}
            try {
                ViewTreeObserver vto = scope.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.removeOnGlobalLayoutListener(globalLayoutListener);
                }
            } catch (Throwable ignored) {}
        }

        if (Build.VERSION.SDK_INT >= 33 && activity != null && backInvokedCallback != null) {
            try {
                activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                        (android.window.OnBackInvokedCallback) backInvokedCallback);
            } catch (Throwable ignored) {}
            backInvokedCallback = null;
        }
        if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(true, false)) {
            ColgramGlobalOrbController.popModalSuppression();
        }
        ColgramSpotlightOverlay cur = activeOverlayRef != null ? activeOverlayRef.get() : null;
        if (cur == this) {
            activeOverlayRef = null;
        }
    }

    private long lastPulseFrameMs;

    private void startPulseAnimatorIfAllowed() {
        Context ctx = getContext();
        boolean ok = !dismissed.get()
                && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE
                && !ApplicationLoader.mainInterfacePaused
                && ColgramMenuChrome.canRunRichMotion(ctx);
        if (!ok) {
            stopPulseAnimator();
            pulsePhase = 0f;
            return;
        }
        // CG68: Single-shot 650ms arrival pulse (ZERO INFINITE animators -> 0fps idle).
        stopPulseAnimator();
        lastPulseFrameMs = 0L;
        pulsePhase = 0f;
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f);
        pulseAnimator.setDuration(650L);
        pulseAnimator.setRepeatCount(0);
        pulseAnimator.setInterpolator(new DecelerateInterpolator());
        pulseAnimator.addUpdateListener(a -> {
            Context c = getContext();
            if (dismissed.get() || !isAttachedToWindow()
                    || !org.colgram.core.ColgramOptimizer.snapshotMotionState(c)) {
                stopPulseAnimator();
                return;
            }
            long stepMs = Math.max(16L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(c));
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (nowMs - lastPulseFrameMs < stepMs && (float) a.getAnimatedValue() < 0.99f) {
                return;
            }
            lastPulseFrameMs = nowMs;
            pulsePhase = (float) a.getAnimatedValue();
            attentionBump = Math.max(0f, 1f - pulsePhase);
            invalidate();
        });
        pulseAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (pulseAnimator == animation) {
                    pulseAnimator = null;
                    pulsePhase = 0f;
                    attentionBump = 0f;
                    invalidate();
                }
            }
        });
        pulseAnimator.start();
    }

    private void stopPulseAnimator() {
        if (pulseAnimator != null) {
            ValueAnimator a = pulseAnimator;
            pulseAnimator = null;
            a.removeAllUpdateListeners();
            a.removeAllListeners();
            a.cancel();
        }
    }

    // -------------------------------------------------------------------------
    // Step Flow & Target Resolution (Tag / ActionBar / RecyclerListView Auto-Scroll)
    // -------------------------------------------------------------------------

    private int resolveActiveAccent() {
        if (currentStepIndex >= 0 && currentStepIndex < steps.size()) {
            int custom = steps.get(currentStepIndex).stepAccent;
            if (custom != 0) return custom;
        }
        return palette.accentPrimary;
    }

    private void bindCurrentStep(boolean allowAutoScroll) {
        if (dismissed.get() || currentStepIndex < 0 || currentStepIndex >= steps.size()) {
            dismiss();
            return;
        }
        if (pendingAutoAdvanceTask != null) {
            mainHandler.removeCallbacks(pendingAutoAdvanceTask);
            pendingAutoAdvanceTask = null;
        }
        if (pendingLayoutDebounce != null) {
            mainHandler.removeCallbacks(pendingLayoutDebounce);
            pendingLayoutDebounce = null;
        }
        scrollScanAttempts = 0;
        transitionRetries = 0;
        Step step = steps.get(currentStepIndex);
        boolean isLast = currentStepIndex == steps.size() - 1;
        int accent = resolveActiveAccent();
        int readableAccent = ColgramMenuChrome.resolveReadableAccent(accent, palette.cardElevated, 4.5);

        stepPillView.setText(resolveGuideBrandLabel() + " · шаг " + (currentStepIndex + 1) + " из " + steps.size());
        stepPillView.setTextColor(readableAccent);

        titleView.setText(step.title);
        String bodyText = !TextUtils.isEmpty(step.description) ? step.description : step.kolitiSpeech;
        descView.setText(bodyText);

        if (!TextUtils.isEmpty(step.tip)) {
            String cleanTip = step.tip.startsWith("Совет:") ? step.tip.substring("Совет:".length()).trim() : step.tip;
            if (!TextUtils.isEmpty(cleanTip)) {
                tipView.setText(cleanTip);
                tipView.setVisibility(VISIBLE);
            } else {
                tipView.setVisibility(GONE);
            }
        } else {
            tipView.setVisibility(GONE);
        }

        cardContainer.setBackground(ColgramUiKit.makeRoundedBg(
                palette.cardElevated,
                16f,
                palette.borderSubtle,
                0.85f
        ));
        arrowStrokePaint.setColor(palette.borderSubtle);

        prevBtn.setVisibility(currentStepIndex > 0 ? VISIBLE : GONE);
        skipBtn.setVisibility(currentStepIndex == 0 && !isLast ? VISIBLE : GONE);
        nextBtn.setText(isLast ? "Готово" : "Далее");
        nextBtn.setTextColor(org.colgram.core.ColgramThemePolicy.contrastInkOn(accent));
        ColgramMenuChrome.attachTactileFeedback(nextBtn, 14f, accent, 0,
                ColgramUiKit.withAlpha(0xFFFFFFFF, 0x26));

        scheduleResolveCurrentStep(0L, allowAutoScroll);
        startPulseAnimatorIfAllowed();
    }

    private void stepBackward() {
        if (dismissed.get() || currentStepIndex <= 0) return;
        scanDirection = -1;
        currentStepIndex--;
        bindCurrentStep(true);
    }

    private void advanceStep() {
        if (dismissed.get()) return;
        if (currentStepIndex + 1 >= steps.size()) {
            Runnable cb = onFinishCallback;
            dismiss();
            if (cb != null) {
                try {
                    cb.run();
                } catch (Throwable ignored) {}
            }
            return;
        }
        scanDirection = 1;
        currentStepIndex++;
        bindCurrentStep(true);
    }

    private void scheduleResolveCurrentStep(long delayMs, boolean allowAutoScroll) {
        if (pendingResolveTask != null) {
            mainHandler.removeCallbacks(pendingResolveTask);
        }
        pendingResolveTask = () -> {
            pendingResolveTask = null;
            if (!dismissed.get() && isAttachedToWindow()) {
                resolveAndPositionTarget(allowAutoScroll);
            }
        };
        if (delayMs <= 0L) {
            mainHandler.post(pendingResolveTask);
        } else {
            mainHandler.postDelayed(pendingResolveTask, delayMs);
        }
    }

    private void resolveAndPositionTarget(boolean allowAutoScroll) {
        if (currentStepIndex < 0 || currentStepIndex >= steps.size()) return;
        Step step = steps.get(currentStepIndex);
        View target = findTargetView(step);

        if (target == null && allowAutoScroll) {
            RecyclerListView rv = findRecyclerListView(rootScopeRef.get());
            if (rv == null || rv.getChildCount() == 0) {
                // Freshly transitioned fragment may still be binding its initial layout — retry once/twice
                if (transitionRetries < MAX_TRANSITION_RETRIES) {
                    transitionRetries++;
                    scheduleResolveCurrentStep(TRANSITION_RETRY_MS, true);
                    return;
                }
            } else if (rv.getAdapter() != null && rv.getAdapter().getItemCount() > 0) {
                if (step.recyclerRowPosition >= 0 && step.recyclerRowPosition < rv.getAdapter().getItemCount()) {
                    scrollRecyclerCentered(rv, step.recyclerRowPosition);
                    if (scrollScanAttempts < 3) {
                        scrollScanAttempts++;
                        scheduleResolveCurrentStep(170L, true);
                        return;
                    }
                } else if ((!TextUtils.isEmpty(step.targetTag) || !TextUtils.isEmpty(step.rowTextHint))
                        && scrollScanAttempts < MAX_SCROLL_SCAN_ATTEMPTS) {
                    scrollScanAttempts++;
                    int stepPx = Math.max(dp(180), (int) (rv.getHeight() * 0.55f));
                    int dir = scanDirection < 0 ? -1 : 1;
                    if (rv.canScrollVertically(dir)) {
                        rv.scrollBy(0, dir * stepPx);
                    } else {
                        scanDirection = -dir;
                        if (rv.canScrollVertically(scanDirection)) {
                            rv.scrollBy(0, scanDirection * stepPx);
                        } else {
                            scrollRecyclerCentered(rv, 0);
                        }
                    }
                    scheduleResolveCurrentStep(160L, true);
                    return;
                }
            }
        }

        if (target != null && target.isShown() && target.getWidth() > 0 && target.getHeight() > 0) {
            getLocationOnScreen(tmpLocA);
            target.getLocationOnScreen(tmpLocB);
            float pad = dp(CUTOUT_PAD_DP);
            float rawL = (tmpLocB[0] - tmpLocA[0]);
            float rawT = (tmpLocB[1] - tmpLocA[1]);
            float rawB = rawT + target.getHeight();

            float ovW = Math.max(1f, getWidth());
            float ovH = Math.max(1f, getHeight());
            int actionBarBottom = AndroidUtilities.statusBarHeight;
            ActionBar ab = actionBarRef.get();
            if (ab != null && ab.isShown() && ab.getHeight() > 0) {
                ab.getLocationOnScreen(tmpLocC);
                actionBarBottom = Math.max(actionBarBottom, (tmpLocC[1] - tmpLocA[1]) + ab.getHeight());
            }
            SimpleActionBar sab = simpleActionBarRef.get();
            if (sab != null && sab.isShown() && sab.getHeight() > 0) {
                sab.getLocationOnScreen(tmpLocC);
                actionBarBottom = Math.max(actionBarBottom, (tmpLocC[1] - tmpLocA[1]) + sab.getHeight());
            }
            int safeTop = actionBarBottom + dp(8);
            int safeBottom = Math.max(safeTop + dp(48), (int) ovH - AndroidUtilities.navigationBarHeight - dp(8));

            // If target row inside RecyclerListView is clipped under ActionBar/StatusBar or NavBar, scroll it into safe viewport
            if (allowAutoScroll && scrollScanAttempts < 3) {
                RecyclerListView rv = findRecyclerListView(rootScopeRef.get());
                if (rv != null && isDescendantOf(rv, target) && (rawT < safeTop || rawB > safeBottom)) {
                    View rowChild = findDirectRecyclerChild(rv, target);
                    int adapterPos = rowChild != null ? rv.getChildAdapterPosition(rowChild) : RecyclerView.NO_POSITION;
                    if (adapterPos >= 0) {
                        scrollScanAttempts++;
                        scrollRecyclerCentered(rv, adapterPos);
                        scheduleResolveCurrentStep(170L, true);
                        return;
                    }
                }
            }

            float l = rawL - pad;
            float t = rawT - pad;
            float r = rawL + target.getWidth() + pad;
            float b = rawB + pad;

            boolean inActionBar = (ab != null && isDescendantOf(ab, target)) || (sab != null && isDescendantOf(sab, target));
            float minTopClamp = inActionBar ? dp(4) : Math.max(dp(4), safeTop - pad);
            l = Math.max(dp(4), Math.min(ovW - dp(24), l));
            t = Math.max(minTopClamp, Math.min(ovH - dp(24), t));
            r = Math.max(l + dp(20), Math.min(ovW - dp(4), r));
            b = Math.max(t + dp(20), Math.min(ovH - dp(4), b));

            nextRectScratch.set(l, t, r, b);
            boolean hadPrev = hasTarget && !currentCutoutRect.isEmpty();
            boolean cutoutUnchanged = hadPrev
                    && Math.abs(nextRectScratch.left - targetCutoutRect.left) < 1f
                    && Math.abs(nextRectScratch.top - targetCutoutRect.top) < 1f
                    && Math.abs(nextRectScratch.right - targetCutoutRect.right) < 1f
                    && Math.abs(nextRectScratch.bottom - targetCutoutRect.bottom) < 1f;
            hasTarget = true;
            hitCutoutRect.set(nextRectScratch);

            if (!cutoutUnchanged) {
                if (hadPrev && ColgramMenuChrome.canRunRichMotion(getContext())) {
                    animateCutoutMorph(nextRectScratch);
                } else {
                    targetCutoutRect.set(nextRectScratch);
                    currentCutoutRect.set(nextRectScratch);
                    invalidate();
                }
            }
            positionFloatingCard(nextRectScratch);
        } else {
            boolean hadPrevTarget = hasTarget;
            hasTarget = false;
            currentCutoutRect.setEmpty();
            targetCutoutRect.setEmpty();
            hitCutoutRect.setEmpty();
            positionFloatingCard(null);
            if (hadPrevTarget) {
                invalidate();
            }
        }
    }

    private void animateCutoutMorph(RectF nextRect) {
        if (Math.abs(nextRect.left - targetCutoutRect.left) < 1f
                && Math.abs(nextRect.top - targetCutoutRect.top) < 1f
                && Math.abs(nextRect.right - targetCutoutRect.right) < 1f
                && Math.abs(nextRect.bottom - targetCutoutRect.bottom) < 1f) {
            return;
        }
        if (morphAnimator != null) {
            ValueAnimator a = morphAnimator;
            morphAnimator = null;
            a.removeAllUpdateListeners();
            a.removeAllListeners();
            a.cancel();
        }
        startCutoutRect.set(currentCutoutRect);
        targetCutoutRect.set(nextRect);
        morphAnimator = ValueAnimator.ofFloat(0f, 1f);
        morphAnimator.setDuration(240L);
        morphAnimator.setInterpolator(new DecelerateInterpolator());
        morphAnimator.addUpdateListener(a -> {
            float k = (float) a.getAnimatedValue();
            currentCutoutRect.set(
                    startCutoutRect.left + (targetCutoutRect.left - startCutoutRect.left) * k,
                    startCutoutRect.top + (targetCutoutRect.top - startCutoutRect.top) * k,
                    startCutoutRect.right + (targetCutoutRect.right - startCutoutRect.right) * k,
                    startCutoutRect.bottom + (targetCutoutRect.bottom - startCutoutRect.bottom) * k
            );
            invalidate();
        });
        morphAnimator.start();
    }

    private void positionFloatingCard(RectF cutout) {
        int ovW = getWidth() > 0 ? getWidth()
                : (AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.x > 0
                        ? AndroidUtilities.displaySize.x : dp(360));
        int ovH = getHeight() > 0 ? getHeight()
                : (AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                        ? AndroidUtilities.displaySize.y : dp(760));
        int topSafe = AndroidUtilities.statusBarHeight + dp(12);
        int botSafe = AndroidUtilities.navigationBarHeight + dp(16);
        int kolitiClearance = dp(KOLITI_CLEARANCE_DP);
        int cardW = resolveCardWidth(activity);

        cardContainer.measure(
                MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ovH, MeasureSpec.AT_MOST)
        );
        int cardH = Math.max(dp(124), cardContainer.getMeasuredHeight());
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) cardContainer.getLayoutParams();
        int nextTop;

        if (cutout == null || cutout.isEmpty()) {
            cardAboveTarget = false;
            kolitiAboveCard = true;
            int minTop = topSafe + kolitiClearance;
            int maxTop = Math.max(minTop, ovH - botSafe - cardH);
            nextTop = Math.max(minTop, Math.min(maxTop, (ovH - cardH) / 2 + dp(16)));
            int oldTop = lastPositionedTop;
            lastPositionedTop = nextTop;
            if (lp.topMargin != nextTop || lp.width != cardW) {
                lp.width = cardW;
                lp.topMargin = nextTop;
                cardContainer.setLayoutParams(lp);
                if (oldTop >= 0 && oldTop != nextTop && ColgramMenuChrome.canRunRichMotion(getContext())) {
                    cardContainer.animate().cancel();
                    cardContainer.setTranslationY(oldTop - nextTop);
                    cardContainer.animate()
                            .translationY(0f)
                            .setDuration(280L)
                            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                            .start();
                } else {
                    cardContainer.setTranslationY(0f);
                }
            }
            computeKolitiAnchor(ovW, ovH, nextTop, cardW, cardH, null, topSafe, botSafe);
            return;
        }

        int gap = dp(12);
        int gapWithKoliti = gap + kolitiClearance;
        int spaceBelow = ovH - botSafe - (int) cutout.bottom;
        int spaceAbove = (int) cutout.top - topSafe;

        if (spaceBelow >= cardH + gapWithKoliti || spaceBelow >= spaceAbove) {
            cardAboveTarget = false;
            kolitiAboveCard = true;
            int desiredTop = (int) cutout.bottom + gapWithKoliti;
            int minTop = topSafe;
            int maxTop = Math.max(minTop, ovH - botSafe - cardH);
            nextTop = Math.max(minTop, Math.min(maxTop, desiredTop));
        } else {
            cardAboveTarget = true;
            kolitiAboveCard = false;
            int desiredTop = (int) cutout.top - gapWithKoliti - cardH;
            int minTop = topSafe;
            int maxTop = Math.max(minTop, ovH - botSafe - cardH);
            nextTop = Math.max(minTop, Math.min(maxTop, desiredTop));
        }
        int oldTop = lastPositionedTop;
        lastPositionedTop = nextTop;
        if (lp.topMargin != nextTop || lp.width != cardW) {
            lp.width = cardW;
            lp.topMargin = nextTop;
            cardContainer.setLayoutParams(lp);
            if (oldTop >= 0 && oldTop != nextTop && ColgramMenuChrome.canRunRichMotion(getContext())) {
                cardContainer.animate().cancel();
                cardContainer.setTranslationY(oldTop - nextTop);
                cardContainer.animate()
                        .translationY(0f)
                        .setDuration(280L)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .start();
            } else {
                cardContainer.setTranslationY(0f);
            }
        }
        computeKolitiAnchor(ovW, ovH, nextTop, cardW, cardH, cutout, topSafe, botSafe);
    }

    private static boolean isDescendantOf(View ancestor, View child) {
        if (ancestor == null || child == null) return false;
        View cur = child;
        while (cur != null) {
            if (cur == ancestor) return true;
            if (!(cur.getParent() instanceof View)) break;
            cur = (View) cur.getParent();
        }
        return false;
    }

    private static View findDirectRecyclerChild(RecyclerListView rv, View descendant) {
        if (rv == null || descendant == null) return null;
        View cur = descendant;
        while (cur != null && cur.getParent() instanceof View) {
            View p = (View) cur.getParent();
            if (p == rv) return cur;
            cur = p;
        }
        return null;
    }

    private void computeKolitiAnchor(
            int ovW,
            int ovH,
            int cardTop,
            int cardW,
            int cardH,
            RectF cutout,
            int topSafe,
            int botSafe
    ) {
        float cardLeft = (ovW - cardW) * 0.5f;
        float cardRight = cardLeft + cardW;
        if (cutout != null && !cutout.isEmpty()) {
            kolitiOnLeft = cutout.centerX() >= ovW * 0.5f;
        } else {
            kolitiOnLeft = true;
        }

        float desiredX = kolitiOnLeft ? (cardLeft + dp(44)) : (cardRight - dp(44));
        float desiredY = kolitiAboveCard ? (cardTop - dp(32)) : (cardTop + cardH + dp(34));

        float minX = dp(40);
        float maxX = Math.max(minX, ovW - dp(40));
        float minY = topSafe + dp(38);
        float maxY = Math.max(minY, ovH - botSafe - dp(34));

        desiredX = Math.max(minX, Math.min(maxX, desiredX));
        desiredY = Math.max(minY, Math.min(maxY, desiredY));

        // Extra collision guard: ensure REAL Koliti never covers the live target cutout
        if (cutout != null && !cutout.isEmpty()) {
            float guard = dp(KOLITI_RADIUS_DP + 10f);
            boolean overlapsCutout = desiredX + guard > cutout.left
                    && desiredX - guard < cutout.right
                    && desiredY + guard > cutout.top
                    && desiredY - guard < cutout.bottom;
            if (overlapsCutout) {
                float altX = kolitiOnLeft ? (cardRight - dp(44)) : (cardLeft + dp(44));
                altX = Math.max(minX, Math.min(maxX, altX));
                boolean altOverlaps = altX + guard > cutout.left
                        && altX - guard < cutout.right
                        && desiredY + guard > cutout.top
                        && desiredY - guard < cutout.bottom;
                if (!altOverlaps) {
                    desiredX = altX;
                    kolitiOnLeft = !kolitiOnLeft;
                } else if (kolitiAboveCard && (cardTop + cardH + dp(34)) <= maxY) {
                    kolitiAboveCard = false;
                    desiredY = cardTop + cardH + dp(34);
                } else if (!kolitiAboveCard && (cardTop - dp(32)) >= minY) {
                    kolitiAboveCard = true;
                    desiredY = cardTop - dp(32);
                }
            }
        }

        kolitiCx = desiredX;
        kolitiCy = desiredY;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (cardContainer.getWidth() > 0 && cardContainer.getHeight() > 0) {
            int topSafe = AndroidUtilities.statusBarHeight + dp(12);
            int botSafe = AndroidUtilities.navigationBarHeight + dp(16);
            computeKolitiAnchor(
                    right - left,
                    bottom - top,
                    cardContainer.getTop(),
                    cardContainer.getWidth(),
                    cardContainer.getHeight(),
                    hasTarget && !currentCutoutRect.isEmpty() ? currentCutoutRect : null,
                    topSafe,
                    botSafe
            );
        }
    }

    private View findTargetView(Step step) {
        // 1. ActionBar / SimpleActionBar menu item lookup
        ActionBar ab = actionBarRef.get();
        SimpleActionBar sab = simpleActionBarRef.get();
        if (step.actionBarItemId != 0 && ab != null) {
            View item = findActionBarMenuItem(ab, step.actionBarItemId);
            if (item != null && item.isShown()) {
                return item;
            }
        }
        if (step.actionBarItemId != 0 && sab != null) {
            SimpleActionBarMenu sMenu = sab.getMenu();
            View item = sMenu != null ? sMenu.getItem(step.actionBarItemId) : null;
            if (item != null && item.isShown()) {
                return item;
            }
        }

        // 2. View tag lookup ("guide_<id>" on setTag or TAG_GUIDE_KEY)
        View scope = rootScopeRef.get();
        if (!TextUtils.isEmpty(step.targetTag)) {
            if (ab != null) {
                View taggedInBar = findViewByGuideTag(ab, step.targetTag);
                if (taggedInBar != null && taggedInBar.isShown()) return taggedInBar;
            }
            if (sab != null) {
                View taggedInSBar = findViewByGuideTag(sab, step.targetTag);
                if (taggedInSBar != null && taggedInSBar.isShown()) return taggedInSBar;
            }
            if (scope != null) {
                View taggedInScope = findViewByGuideTag(scope, step.targetTag);
                if (taggedInScope != null && taggedInScope.isShown()) return taggedInScope;
            }
        }

        // 3. RecyclerListView explicit adapter position
        if (step.recyclerRowPosition >= 0 && scope != null) {
            RecyclerListView rv = findRecyclerListView(scope);
            if (rv != null) {
                RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(step.recyclerRowPosition);
                if (vh != null && vh.itemView != null && vh.itemView.isShown()) {
                    return vh.itemView;
                }
            }
        }

        // 4. Visible cell text match fallback
        if (!TextUtils.isEmpty(step.rowTextHint) && scope != null) {
            String needle = step.rowTextHint.toLowerCase(Locale.ROOT);
            RecyclerListView rv = findRecyclerListView(scope);
            if (rv != null) {
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View row = rv.getChildAt(i);
                    if (row != null && row.isShown() && viewContainsText(row, needle)) {
                        return row;
                    }
                }
            }
            View matched = findViewByText(scope, needle);
            if (matched != null && matched.isShown()) {
                return matched;
            }
        }

        return null;
    }

    private static View findActionBarMenuItem(ActionBar ab, int itemId) {
        if (ab == null || itemId == 0) return null;
        for (int i = 0; i < ab.getChildCount(); i++) {
            View ch = ab.getChildAt(i);
            if (ch instanceof ActionBarMenu) {
                View found = ((ActionBarMenu) ch).getItem(itemId);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findViewByGuideTag(View root, String wanted) {
        if (root == null || TextUtils.isEmpty(wanted)) return null;
        String prefixed = wanted.startsWith("guide_") ? wanted : ("guide_" + wanted);
        if (matchesTagValue(root.getTag(TAG_GUIDE_KEY), wanted, prefixed)
                || matchesTagValue(root.getTag(), wanted, prefixed)) {
            return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View hit = findViewByGuideTag(vg.getChildAt(i), wanted);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static boolean matchesTagValue(Object tag, String wanted, String prefixed) {
        if (!(tag instanceof CharSequence)) return false;
        String s = tag.toString();
        return wanted.equals(s) || prefixed.equals(s);
    }

    private static RecyclerListView findRecyclerListView(View root) {
        if (root == null) return null;
        if (root instanceof RecyclerListView) return (RecyclerListView) root;
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                RecyclerListView found = findRecyclerListView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void scrollRecyclerCentered(RecyclerListView rv, int position) {
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof LinearLayoutManager) {
            int offset = Math.max(dp(48), rv.getHeight() / 3);
            ((LinearLayoutManager) lm).scrollToPositionWithOffset(position, offset);
        } else {
            rv.smoothScrollToPosition(position);
        }
    }

    private static boolean viewContainsText(View v, String lowerNeedle) {
        if (v == null) return false;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.toString().toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
                return true;
            }
        } else if (v instanceof SimpleTextView) {
            CharSequence cs = ((SimpleTextView) v).getText();
            if (cs != null && cs.toString().toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
                return true;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (viewContainsText(vg.getChildAt(i), lowerNeedle)) return true;
            }
        }
        return false;
    }

    private static View findViewByText(View root, String lowerNeedle) {
        if (root == null) return null;
        if (root instanceof TextView) {
            CharSequence cs = ((TextView) root).getText();
            if (cs != null && cs.toString().toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
                return root;
            }
        } else if (root instanceof SimpleTextView) {
            CharSequence cs = ((SimpleTextView) root).getText();
            if (cs != null && cs.toString().toLowerCase(Locale.ROOT).contains(lowerNeedle)) {
                return root;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View hit = findViewByText(vg.getChildAt(i), lowerNeedle);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Input Routing: Tap-Through Cutout Hole + Hardware Back Dismiss
    // -------------------------------------------------------------------------

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                dismiss();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (dismissed.get() || ev == null) {
            return false;
        }
        float x = ev.getX();
        float y = ev.getY();

        // 1. Always allow interaction with our floating coachmark card
        if (x >= cardContainer.getLeft() && x <= cardContainer.getRight()
                && y >= cardContainer.getTop() && y <= cardContainer.getBottom()) {
            return super.dispatchTouchEvent(ev);
        }

        // 2. Tap-through spotlight hole: return false so the underlying real View executes its click,
        //    and schedule clean auto-advance!
        Step step = (currentStepIndex >= 0 && currentStepIndex < steps.size())
                ? steps.get(currentStepIndex) : null;
        if (hasTarget && step != null && step.allowTapThrough && hitCutoutRect.contains(x, y)) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                final int tappedStep = currentStepIndex;
                if (pendingAutoAdvanceTask != null) {
                    mainHandler.removeCallbacks(pendingAutoAdvanceTask);
                }
                pendingAutoAdvanceTask = () -> {
                    pendingAutoAdvanceTask = null;
                    if (!dismissed.get() && currentStepIndex == tappedStep) {
                        BaseFragment host = hostFragmentRef.get();
                        if (host != null && host.getVisibleDialog() != null) {
                            // User's real tap opened a live dialog/sheet — close coachmark cleanly
                            // so it never obscures the dialog they just opened.
                            dismiss();
                        } else {
                            advanceStep();
                        }
                    }
                };
                mainHandler.postDelayed(pendingAutoAdvanceTask, 320L);
            }
            return false;
        }

        // 3. Stray tap on dimmed scrim: absorb touch & play single-shot arrival pulse
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            startPulseAnimatorIfAllowed();
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Drawing: EVEN_ODD Dim Scrim + Cutout + Speech Tail + LIVE REAL Professor Koliti
    // -------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        int activeAccent = resolveActiveAccent();

        scrimPath.rewind();
        scrimPath.addRect(0f, 0f, w, h, Path.Direction.CW);
        float radius = dp(CUTOUT_RADIUS_DP);
        boolean liveTarget = hasTarget && !currentCutoutRect.isEmpty();
        if (liveTarget) {
            scrimPath.addRoundRect(currentCutoutRect, radius, radius, Path.Direction.CW);
        }
        canvas.drawPath(scrimPath, scrimPaint);

        if (liveTarget) {
            // Single-shot arrival pulse halo (0fps idle once settled)
            if (pulsePhase > 0.01f || attentionBump > 0.01f) {
                float expand = dp(2f) + (pulsePhase * dp(7f)) + (attentionBump * dp(2f));
                int haloAlpha = Math.round((1f - pulsePhase) * 115f);
                haloPaint.setColor(ColgramUiKit.withAlpha(activeAccent, Math.min(255, Math.max(0, haloAlpha))));
                haloRect.set(
                        currentCutoutRect.left - expand,
                        currentCutoutRect.top - expand,
                        currentCutoutRect.right + expand,
                        currentCutoutRect.bottom + expand
                );
                canvas.drawRoundRect(haloRect, radius + expand * 0.45f, radius + expand * 0.45f, haloPaint);
            }

            // Crisp 2dp cutout border
            borderPaint.setColor(activeAccent);
            canvas.drawRoundRect(currentCutoutRect, radius, radius, borderPaint);

            // Compact constant-stroke (2.5dp) vector pointer chevron strictly <= 34dp near cutout edge
            drawCompactCutoutChevron(canvas, activeAccent);
        }

        // Anchored 12dp x 7dp speech-bubble beak bridging floating card cleanly to target
        if (liveTarget) {
            drawPointerArrow(canvas);
        }
    }

    private void drawCompactCutoutChevron(Canvas canvas, int activeAccent) {
        if (cardContainer.getWidth() <= 0 || cardContainer.getHeight() <= 0) return;
        float originX = Math.max(cardContainer.getLeft() + dp(20),
                Math.min(cardContainer.getRight() - dp(20), currentCutoutRect.centerX()));
        float originY = cardAboveTarget ? cardContainer.getBottom() : cardContainer.getTop();
        resolveCutoutEdgeTarget(originX, originY, currentCutoutRect, dp(3f), pointerTargetScratch);
        float tipX = pointerTargetScratch[0];
        float tipY = pointerTargetScratch[1];
        float dx = tipX - originX;
        float dy = tipY - originY;
        float dist = (float) Math.hypot(dx, dy);
        // CG68: Skip chevron when card sits flush against cutout so beak and chevron never collide.
        if (dist < dp(32f)) return;
        float ux = dx / dist;
        float uy = dy / dist;
        float shaftLen = Math.min(dp(30f), Math.max(dp(12f), dist - dp(8f)));
        float startX = tipX - ux * shaftLen;
        float startY = tipY - uy * shaftLen;
        float headLen = Math.min(dp(6f), shaftLen * 0.42f);
        float nx = -uy;
        float ny = ux;
        kolitiStrokePaint.setStyle(Paint.Style.STROKE);
        kolitiStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        kolitiStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        kolitiStrokePaint.setStrokeWidth(Math.max(1.8f, dp(2.5f)));
        kolitiStrokePaint.setColor(activeAccent);
        canvas.drawLine(startX, startY, tipX, tipY, kolitiStrokePaint);
        canvas.drawLine(tipX, tipY, tipX - ux * headLen + nx * headLen * 0.72f, tipY - uy * headLen + ny * headLen * 0.72f, kolitiStrokePaint);
        canvas.drawLine(tipX, tipY, tipX - ux * headLen - nx * headLen * 0.72f, tipY - uy * headLen - ny * headLen * 0.72f, kolitiStrokePaint);
    }

    private static void resolveCutoutEdgeTarget(float originX, float originY, RectF rect, float outPad, float[] outXY) {
        float cx = rect.centerX();
        float cy = rect.centerY();
        float eL = rect.left - outPad;
        float eT = rect.top - outPad;
        float eR = rect.right + outPad;
        float eB = rect.bottom + outPad;
        if (originX >= eL && originX <= eR && originY >= eT && originY <= eB) {
            outXY[0] = cx;
            outXY[1] = cy;
            return;
        }
        float dx = cx - originX;
        float dy = cy - originY;
        float tMin = 0f;
        float tMax = 1f;
        if (Math.abs(dx) > 1e-4f) {
            float tx1 = (eL - originX) / dx;
            float tx2 = (eR - originX) / dx;
            tMin = Math.max(tMin, Math.min(tx1, tx2));
            tMax = Math.min(tMax, Math.max(tx1, tx2));
        } else if (originX < eL || originX > eR) {
            tMin = 1f;
        }
        if (Math.abs(dy) > 1e-4f) {
            float ty1 = (eT - originY) / dy;
            float ty2 = (eB - originY) / dy;
            tMin = Math.max(tMin, Math.min(ty1, ty2));
            tMax = Math.min(tMax, Math.max(ty1, ty2));
        } else if (originY < eT || originY > eB) {
            tMin = 1f;
        }
        if (tMin > 0f && tMin <= tMax && tMin < 1f) {
            outXY[0] = originX + dx * tMin;
            outXY[1] = originY + dy * tMin;
        } else {
            outXY[0] = Math.max(eL, Math.min(eR, originX));
            outXY[1] = Math.max(eT, Math.min(eB, originY));
        }
    }

    private void drawPointerArrow(Canvas canvas) {
        if (cardContainer.getWidth() <= 0 || cardContainer.getHeight() <= 0) return;
        float minAx = cardContainer.getLeft() + dp(26);
        float maxAx = cardContainer.getRight() - dp(26);
        if (maxAx <= minAx) return;
        float anchorX = hasTarget ? currentCutoutRect.centerX() : (cardContainer.getLeft() + cardContainer.getWidth() * 0.5f);
        float ax = Math.max(minAx, Math.min(maxAx, anchorX));
        float halfBase = dp(6f);
        float arrowH = dp(7f);

        arrowPath.rewind();
        arrowStrokePath.rewind();
        float yShift = cardContainer.getTranslationY();
        if (cardAboveTarget) {
            float baseY = cardContainer.getBottom() + yShift - dp(0.5f);
            arrowPath.moveTo(ax - halfBase, baseY);
            arrowPath.lineTo(ax + halfBase, baseY);
            arrowPath.lineTo(ax, baseY + arrowH);
            arrowPath.close();

            arrowStrokePath.moveTo(ax - halfBase, baseY + dp(0.5f));
            arrowStrokePath.lineTo(ax, baseY + arrowH);
            arrowStrokePath.lineTo(ax + halfBase, baseY + dp(0.5f));
        } else {
            float baseY = cardContainer.getTop() + yShift + dp(0.5f);
            arrowPath.moveTo(ax - halfBase, baseY);
            arrowPath.lineTo(ax + halfBase, baseY);
            arrowPath.lineTo(ax, baseY - arrowH);
            arrowPath.close();

            arrowStrokePath.moveTo(ax - halfBase, baseY - dp(0.5f));
            arrowStrokePath.lineTo(ax, baseY - arrowH);
            arrowStrokePath.lineTo(ax + halfBase, baseY - dp(0.5f));
        }
        arrowPaint.setColor(palette.cardElevated);
        canvas.drawPath(arrowPath, arrowPaint);
        canvas.drawPath(arrowStrokePath, arrowStrokePaint);
    }

    private static String resolveGuideBrandLabel() {
        if (!ColgramBuildFlags.KOLITI_ENABLED) {
            return "Гид Colgram";
        }
        String custom = org.colgram.core.ColgramDesignConfig.getKolitiCustomName();
        return !TextUtils.isEmpty(custom) ? custom.trim() : "Колити";
    }

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }
}
