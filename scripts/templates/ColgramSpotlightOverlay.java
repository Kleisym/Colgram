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
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramPowerGuard;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BaseFragment;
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
            this.targetTag = targetTag == null ? "" : targetTag.trim();
            this.actionBarItemId = actionBarItemId;
            this.recyclerRowPosition = recyclerRowPosition;
            this.rowTextHint = rowTextHint == null ? "" : rowTextHint.trim();
            this.title = title == null ? "" : title;
            this.description = description == null ? "" : description;
            this.hintBadge = hintBadge == null ? "" : hintBadge;
            this.allowTapThrough = allowTapThrough;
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
    private final Theme.ResourcesProvider resourcesProvider;
    private final ColgramAeroStyler.Palette palette;
    private final List<Step> steps;
    private final Runnable onFinishCallback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean dismissed = new AtomicBoolean(false);
    private final AtomicBoolean modalSuppressed = new AtomicBoolean(false);

    private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path scrimPath = new Path();
    private final Path arrowPath = new Path();

    private final RectF startCutoutRect = new RectF();
    private final RectF targetCutoutRect = new RectF();
    private final RectF currentCutoutRect = new RectF();
    private final RectF hitCutoutRect = new RectF();
    private final RectF haloRect = new RectF();
    private final int[] tmpLocA = new int[2];
    private final int[] tmpLocB = new int[2];

    private int currentStepIndex = 0;
    private int scrollScanAttempts = 0;
    private boolean hasTarget = false;
    private boolean cardAboveTarget = false;
    private float pulsePhase = 0f;
    private float attentionBump = 0f;

    private ValueAnimator morphAnimator;
    private ValueAnimator pulseAnimator;
    private Runnable pendingResolveTask;
    private Runnable pendingAutoAdvanceTask;

    private final LinearLayout cardContainer;
    private final TextView stepPillView;
    private final TextView hintChipView;
    private final TextView titleView;
    private final TextView descView;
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
        if (!dismissed.get() && isAttachedToWindow()) {
            scheduleResolveCurrentStep(0L, false);
        }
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
        List<Step> built = ColgramGuideSheet.buildSpotlightSteps(guideId);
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
        this.resourcesProvider = rp;
        this.palette = ColgramAeroStyler.Palette.resolve(rp);
        this.steps = steps;
        this.onFinishCallback = onFinish;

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

        // Compact floating coachmark card
        cardContainer = new LinearLayout(activity);
        cardContainer.setOrientation(LinearLayout.VERTICAL);
        cardContainer.setPadding(dp(15), dp(13), dp(15), dp(13));
        cardContainer.setBackground(ColgramUiKit.makeRoundedBg(
                palette.cardElevated,
                18f,
                ColgramUiKit.withAlpha(palette.accentPrimary, palette.dark ? 0x77 : 0x55),
                1.2f
        ));
        if (Build.VERSION.SDK_INT >= 21) {
            cardContainer.setElevation(dp(12));
        }

        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        cardContainer.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        stepPillView = ColgramUiKit.makePillChip(
                activity,
                "Шаг 1/" + steps.size(),
                ColgramUiKit.withAlpha(palette.accentPrimary, palette.dark ? 0x30 : 0x1A),
                palette.accentPrimary,
                ColgramUiKit.withAlpha(palette.accentPrimary, 0x55)
        );
        topRow.addView(stepPillView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 8, 0));

        hintChipView = new TextView(activity);
        hintChipView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f);
        hintChipView.setTextColor(palette.textSecondary);
        hintChipView.setSingleLine(true);
        hintChipView.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(hintChipView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        titleView = new TextView(activity);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        titleView.setTypeface(AndroidUtilities.bold());
        titleView.setTextColor(palette.textPrimary);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        cardContainer.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 4));

        descView = new TextView(activity);
        descView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        descView.setTextColor(palette.textSecondary);
        descView.setLineSpacing(dp(2), 1.0f);
        cardContainer.addView(descView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        cardContainer.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        skipBtn = ColgramUiKit.makeCtaButton(
                activity, palette, "Пропустить",
                palette.cardSurface, palette.textSecondary, true, palette.borderSubtle);
        skipBtn.setMinHeight(dp(40));
        skipBtn.setOnClickListener(v -> dismiss());
        btnRow.addView(skipBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

        nextBtn = ColgramUiKit.makeCtaButton(
                activity, palette, "Далее",
                palette.accentPrimary, palette.onAccentPrimary, false, 0);
        nextBtn.setMinHeight(dp(40));
        nextBtn.setOnClickListener(v -> advanceStep());
        btnRow.addView(nextBtn, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1.15f));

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
        mainHandler.removeCallbacksAndMessages(null);
        animate().cancel();
        if (morphAnimator != null) {
            morphAnimator.cancel();
            morphAnimator.removeAllUpdateListeners();
            morphAnimator = null;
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

        if (ColgramBuildFlags.KOLITI_ENABLED && modalSuppressed.compareAndSet(true, false)) {
            ColgramGlobalOrbController.popModalSuppression();
        }
        ColgramSpotlightOverlay cur = activeOverlayRef != null ? activeOverlayRef.get() : null;
        if (cur == this) {
            activeOverlayRef = null;
        }
    }

    private void startPulseAnimatorIfAllowed() {
        boolean ok = !dismissed.get()
                && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE
                && !ApplicationLoader.mainInterfacePaused
                && !ColgramPowerGuard.isPowerSaveMode(getContext())
                && ColgramMenuChrome.canRunRichMotion(getContext())
                && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled());
        if (!ok) {
            stopPulseAnimator();
            return;
        }
        if (pulseAnimator == null) {
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f);
            pulseAnimator.setDuration(1500L);
            pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
            pulseAnimator.setInterpolator(new LinearInterpolator());
            pulseAnimator.addUpdateListener(a -> {
                pulsePhase = (float) a.getAnimatedValue();
                if (attentionBump > 0f) {
                    attentionBump = Math.max(0f, attentionBump - 0.08f);
                }
                invalidate();
            });
            pulseAnimator.start();
        }
    }

    private void stopPulseAnimator() {
        if (pulseAnimator != null) {
            pulseAnimator.cancel();
            pulseAnimator.removeAllUpdateListeners();
            pulseAnimator = null;
        }
    }

    // -------------------------------------------------------------------------
    // Step Flow & Target Resolution (Tag / ActionBar / RecyclerListView Auto-Scroll)
    // -------------------------------------------------------------------------

    private void bindCurrentStep(boolean allowAutoScroll) {
        if (dismissed.get() || currentStepIndex < 0 || currentStepIndex >= steps.size()) {
            dismiss();
            return;
        }
        if (pendingAutoAdvanceTask != null) {
            mainHandler.removeCallbacks(pendingAutoAdvanceTask);
            pendingAutoAdvanceTask = null;
        }
        scrollScanAttempts = 0;
        Step step = steps.get(currentStepIndex);
        boolean isLast = currentStepIndex == steps.size() - 1;
        stepPillView.setText("Шаг " + (currentStepIndex + 1) + "/" + steps.size());
        hintChipView.setText(step.hintBadge);
        hintChipView.setVisibility(TextUtils.isEmpty(step.hintBadge) ? GONE : VISIBLE);
        titleView.setText(step.title);
        descView.setText(step.description);
        nextBtn.setText(isLast ? "Готово" : "Далее");
        skipBtn.setVisibility(isLast ? GONE : VISIBLE);

        scheduleResolveCurrentStep(0L, allowAutoScroll);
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
            if (rv != null && rv.getAdapter() != null && rv.getAdapter().getItemCount() > 0) {
                if (step.recyclerRowPosition >= 0 && step.recyclerRowPosition < rv.getAdapter().getItemCount()) {
                    scrollRecyclerCentered(rv, step.recyclerRowPosition);
                    if (scrollScanAttempts < 2) {
                        scrollScanAttempts++;
                        scheduleResolveCurrentStep(170L, true);
                        return;
                    }
                } else if (!TextUtils.isEmpty(step.rowTextHint) && scrollScanAttempts < 3) {
                    scrollScanAttempts++;
                    if (rv.canScrollVertically(1)) {
                        rv.smoothScrollBy(0, Math.max(dp(180), rv.getHeight() / 2));
                    } else if (rv.canScrollVertically(-1)) {
                        rv.smoothScrollToPosition(0);
                    }
                    scheduleResolveCurrentStep(200L, true);
                    return;
                }
            }
        }

        if (target != null && target.isShown() && target.getWidth() > 0 && target.getHeight() > 0) {
            getLocationOnScreen(tmpLocA);
            target.getLocationOnScreen(tmpLocB);
            float pad = dp(CUTOUT_PAD_DP);
            float l = (tmpLocB[0] - tmpLocA[0]) - pad;
            float t = (tmpLocB[1] - tmpLocA[1]) - pad;
            float r = l + target.getWidth() + pad * 2f;
            float b = t + target.getHeight() + pad * 2f;

            float ovW = Math.max(1f, getWidth());
            float ovH = Math.max(1f, getHeight());
            l = Math.max(dp(4), Math.min(ovW - dp(24), l));
            t = Math.max(dp(4), Math.min(ovH - dp(24), t));
            r = Math.max(l + dp(20), Math.min(ovW - dp(4), r));
            b = Math.max(t + dp(20), Math.min(ovH - dp(4), b));

            RectF nextRect = new RectF(l, t, r, b);
            boolean hadPrev = hasTarget && !currentCutoutRect.isEmpty();
            hasTarget = true;
            hitCutoutRect.set(nextRect);

            if (hadPrev && ColgramMenuChrome.canRunRichMotion(getContext())) {
                animateCutoutMorph(nextRect);
            } else {
                targetCutoutRect.set(nextRect);
                currentCutoutRect.set(nextRect);
                invalidate();
            }
            positionFloatingCard(nextRect);
        } else {
            hasTarget = false;
            currentCutoutRect.setEmpty();
            hitCutoutRect.setEmpty();
            positionFloatingCard(null);
            invalidate();
        }
    }

    private void animateCutoutMorph(RectF nextRect) {
        if (morphAnimator != null) {
            morphAnimator.cancel();
            morphAnimator.removeAllUpdateListeners();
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
        int ovH = getHeight() > 0 ? getHeight()
                : (AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                        ? AndroidUtilities.displaySize.y : dp(760));
        int topSafe = AndroidUtilities.statusBarHeight + dp(12);
        int botSafe = AndroidUtilities.navigationBarHeight + dp(16);

        cardContainer.measure(
                MeasureSpec.makeMeasureSpec(resolveCardWidth(activity), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ovH, MeasureSpec.AT_MOST)
        );
        int cardH = Math.max(dp(120), cardContainer.getMeasuredHeight());
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) cardContainer.getLayoutParams();

        if (cutout == null || cutout.isEmpty()) {
            cardAboveTarget = false;
            lp.topMargin = Math.max(topSafe, (ovH - cardH) / 2);
            cardContainer.setLayoutParams(lp);
            return;
        }

        int gap = dp(18);
        int spaceBelow = ovH - botSafe - (int) cutout.bottom - gap;
        int spaceAbove = (int) cutout.top - topSafe - gap;

        if (spaceBelow >= cardH || spaceBelow >= spaceAbove) {
            cardAboveTarget = false;
            int desiredTop = (int) cutout.bottom + gap;
            int maxTop = Math.max(topSafe, ovH - botSafe - cardH);
            lp.topMargin = Math.max(topSafe, Math.min(maxTop, desiredTop));
        } else {
            cardAboveTarget = true;
            int desiredTop = (int) cutout.top - gap - cardH;
            lp.topMargin = Math.max(topSafe, desiredTop);
        }
        cardContainer.setLayoutParams(lp);
    }

    private View findTargetView(Step step) {
        // 1. ActionBar menu item lookup
        ActionBar ab = actionBarRef.get();
        if (step.actionBarItemId != 0 && ab != null) {
            View item = findActionBarMenuItem(ab, step.actionBarItemId);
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

        // 3. Stray tap on dimmed scrim: absorb touch & gently pulse the spotlight ring
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            attentionBump = 1f;
            invalidate();
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Drawing: EVEN_ODD Dim Scrim + Glowing Rounded Cutout + Directional Arrow
    // -------------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        scrimPath.rewind();
        scrimPath.addRect(0f, 0f, w, h, Path.Direction.CW);
        float radius = dp(CUTOUT_RADIUS_DP);
        if (hasTarget && !currentCutoutRect.isEmpty()) {
            scrimPath.addRoundRect(currentCutoutRect, radius, radius, Path.Direction.CW);
        }
        canvas.drawPath(scrimPath, scrimPaint);

        if (hasTarget && !currentCutoutRect.isEmpty()) {
            // Outer pulsing attention halo
            float expand = dp(3) + (pulsePhase * dp(8)) + (attentionBump * dp(4));
            int haloAlpha = Math.round((1f - pulsePhase) * 140f + attentionBump * 75f);
            haloPaint.setColor(ColgramUiKit.withAlpha(palette.accentPrimary, Math.min(255, Math.max(0, haloAlpha))));
            haloRect.set(
                    currentCutoutRect.left - expand,
                    currentCutoutRect.top - expand,
                    currentCutoutRect.right + expand,
                    currentCutoutRect.bottom + expand
            );
            canvas.drawRoundRect(haloRect, radius + expand * 0.45f, radius + expand * 0.45f, haloPaint);

            // Crisp glowing cutout border
            borderPaint.setColor(palette.accentPrimary);
            canvas.drawRoundRect(currentCutoutRect, radius, radius, borderPaint);

            // Directional pointer arrow bridging floating card to spotlight cutout
            drawPointerArrow(canvas);
        }
    }

    private void drawPointerArrow(Canvas canvas) {
        if (cardContainer.getWidth() <= 0 || cardContainer.getHeight() <= 0) return;
        float targetCx = currentCutoutRect.centerX();
        float minAx = cardContainer.getLeft() + dp(24);
        float maxAx = cardContainer.getRight() - dp(24);
        if (maxAx <= minAx) return;
        float ax = Math.max(minAx, Math.min(maxAx, targetCx));
        float halfBase = dp(9);
        float arrowH = dp(10);

        arrowPath.rewind();
        if (cardAboveTarget) {
            float baseY = cardContainer.getBottom() - dp(1);
            arrowPath.moveTo(ax - halfBase, baseY);
            arrowPath.lineTo(ax + halfBase, baseY);
            arrowPath.lineTo(ax, baseY + arrowH);
            arrowPath.close();
        } else {
            float baseY = cardContainer.getTop() + dp(1);
            arrowPath.moveTo(ax - halfBase, baseY);
            arrowPath.lineTo(ax + halfBase, baseY);
            arrowPath.lineTo(ax, baseY - arrowH);
            arrowPath.close();
        }
        arrowPaint.setColor(palette.cardElevated);
        canvas.drawPath(arrowPath, arrowPaint);
    }

    private static int dp(float value) {
        return AndroidUtilities.dp(value);
    }
}
