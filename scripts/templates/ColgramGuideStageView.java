package org.telegram.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.PowerManager;
import android.view.View;
import android.view.animation.LinearInterpolator;

import androidx.annotation.NonNull;

import org.colgram.core.ColgramPowerGuard;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;

/**
 * ColgramGuideStageView — 60fps pure-Canvas animated interactive stage for Colgram walkthroughs.
 *
 * Zero MP4/WebM/network assets, zero per-frame allocations in onDraw, and strict lifecycle
 * cleanup (animator pauses/cancels immediately on detach, window hidden, pause, or Power Save
 * mode for 0% background CPU/battery drain).
 */
public final class ColgramGuideStageView extends View {

    // Guide 1: Colemailer (Рассылка)
    public static final int SCENE_COLEMAILER_FOLDERS = 101;
    public static final int SCENE_COLEMAILER_TEMPLATE = 102;
    public static final int SCENE_COLEMAILER_BANG = 103;
    public static final int SCENE_COLEMAILER_RUN = 104;

    // Guide 2: Bypass & VPN
    public static final int SCENE_VPN_LOCAL = 201;
    public static final int SCENE_VPN_SYSTEM = 202;
    public static final int SCENE_VPN_SUBS = 203;
    public static final int SCENE_VPN_ROUTING = 204;

    // Guide 3: FakeChat (1:1 Telegram Stealth)
    public static final int SCENE_FAKECHAT_CREATE = 301;
    public static final int SCENE_FAKECHAT_SWIPE = 302;
    public static final int SCENE_FAKECHAT_HOLD_SEND = 303;
    public static final int SCENE_FAKECHAT_STEALTH = 304;

    // Guide 4: Ghost & Anti-Delete
    public static final int SCENE_PRIVACY_GHOST = 401;
    public static final int SCENE_PRIVACY_ANTIDELETE = 402;
    public static final int SCENE_PRIVACY_EDIT_HISTORY = 403;
    public static final int SCENE_PRIVACY_MENTIONS = 404;

    // Guide 5: Local Profile & Gifts
    public static final int SCENE_PROFILE_TOGGLE = 501;
    public static final int SCENE_PROFILE_GIFTS = 502;
    public static final int SCENE_PROFILE_BADGES = 503;
    public static final int SCENE_PROFILE_THEME = 504;

    // Guide 6: Plugins
    public static final int SCENE_PLUGINS_BUILTIN = 601;
    public static final int SCENE_PLUGINS_CATALOG = 602;
    public static final int SCENE_PLUGINS_INSTALL = 603;
    public static final int SCENE_PLUGINS_MANAGE = 604;

    // Guide 7: News Premium (Новости как в Telegram Premium)
    public static final int SCENE_NEWS_TABS = 701;
    public static final int SCENE_NEWS_COMPACT = 702;
    public static final int SCENE_NEWS_TRANSLATE = 703;
    public static final int SCENE_NEWS_FILTER = 704;

    // Guide 8: Anti-Ping, Anti-Reactions & Ad-Blocker
    public static final int SCENE_CHATS_ANTIPING = 801;
    public static final int SCENE_CHATS_ANTIREACTIONS = 802;
    public static final int SCENE_CHATS_ADBLOCK = 803;
    public static final int SCENE_CHATS_SELECTION_ACCENT = 804;

    // Guide 9: Battery, Traffic Saver, Infinite Storage & Backup
    public static final int SCENE_BATTERY_OPTIMIZE = 901;
    public static final int SCENE_TRAFFIC_SAVER = 902;
    public static final int SCENE_INFINITE_STORAGE = 903;
    public static final int SCENE_SETTINGS_BACKUP = 904;

    // Guide 10: Free Telegram Premium Hub (Премиум без подписки)
    public static final int SCENE_PREMIUM_OVERVIEW = 1001;
    public static final int SCENE_PREMIUM_EMOJIS = 1002;
    public static final int SCENE_PREMIUM_TRANSLATE = 1003;
    public static final int SCENE_PREMIUM_ADBLOCK_SPEED = 1004;

    // Guide 11: Versions & 4-Stream OTA Updates (Версии и обновления)
    public static final int SCENE_UPDATES_VERSIONS = 1101;
    public static final int SCENE_UPDATES_FLAVORS = 1102;
    public static final int SCENE_UPDATES_PARALLEL = 1103;
    public static final int SCENE_UPDATES_AUTO = 1104;

    // Guide 12: Design Studio, Selection Color, Bottom Bar & Clean Mode (Дизайн и панели)
    public static final int SCENE_DESIGN_STUDIO = 1201;
    public static final int SCENE_DESIGN_SELECTION = 1202;
    public static final int SCENE_DESIGN_BOTTOMBAR = 1203;
    public static final int SCENE_DESIGN_CLEAN_MODE = 1204;

    private static final float STAGE_W = 320f;
    private static final float STAGE_H = 220f;
    private static final float PHONE_FRAME_H = 184f;
    private static final float PHONE_SCALE = 0.78f;
    private static final float PHONE_TX = 56f;
    private static final float PHONE_TY = 4f;
    private static final long CYCLE_DURATION_MS = 3800L;
    private static final float STATIC_KEYFRAME_PHASE = 0.68f;

    /** Shared process-wide cache of the REAL Professor Koliti drawable (always R.drawable.koliti_avatar). */
    private static volatile Bitmap cachedRealKolitiBitmap;

    static void ensureRealKolitiBitmap(Context ctx) {
        if (ctx == null) return;
        Bitmap cur = cachedRealKolitiBitmap;
        if (cur != null && !cur.isRecycled()) return;
        try {
            Context appCtx = ctx.getApplicationContext();
            if (appCtx == null) appCtx = ctx;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap decoded = BitmapFactory.decodeResource(appCtx.getResources(), R.drawable.koliti_avatar, opts);
            if (decoded != null && !decoded.isRecycled()) {
                cachedRealKolitiBitmap = decoded;
            }
        } catch (Throwable ignored) {}
    }

    static Bitmap getCachedRealKolitiBitmap() {
        Bitmap cur = cachedRealKolitiBitmap;
        return (cur != null && !cur.isRecycled()) ? cur : null;
    }

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint boldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint monoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stageBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final RectF rect2 = new RectF();
    private final RectF kolitiTmpRect = new RectF();
    private final RectF bubbleRect = new RectF();
    private final Path path = new Path();
    private final Path kolitiPath = new Path();
    private final Path tasselPath = new Path();
    private final int[] selectionAccentSwatches = new int[4];
    private final float[] pointerTargetXY = new float[2];

    private Theme.ResourcesProvider resourcesProvider;
    private ColgramAeroStyler.Palette palette;
    private LinearGradient cachedStageGradient;
    private boolean cachedDark;
    private boolean cachedCyber;
    private int cachedAccent;

    private int sceneId = SCENE_COLEMAILER_FOLDERS;
    private float phase = 0f;
    private float speechProgress = 1f;
    private String speechText = "";
    private String cachedSpeechSource;
    private int cachedSpeechVisibleLen = -1;
    private String cachedSpeechLine1 = "";
    private String cachedSpeechLine2;
    private boolean paused = false;
    private boolean motionEnabled = true;
    private ValueAnimator cycleAnimator;

    public ColgramGuideStageView(Context context) {
        this(context, null);
    }

    public ColgramGuideStageView(Context context, Theme.ResourcesProvider rp) {
        super(context);
        this.resourcesProvider = rp;
        this.palette = ColgramAeroStyler.Palette.resolve(rp);
        ensureRealKolitiBitmap(context);
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);

        textPaint.setTypeface(Typeface.SANS_SERIF);
        boldPaint.setTypeface(AndroidUtilities.bold());
        monoPaint.setTypeface(Typeface.MONOSPACE);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setResourcesProvider(Theme.ResourcesProvider rp) {
        this.resourcesProvider = rp;
        this.palette = ColgramAeroStyler.Palette.resolve(rp);
        cachedStageGradient = null;
        invalidate();
    }

    public void setScene(int newSceneId) {
        if (this.sceneId != newSceneId) {
            this.sceneId = newSceneId;
            cachedSpeechSource = null;
            cachedSpeechVisibleLen = -1;
            replayStep();
        } else {
            invalidate();
        }
    }

    public void setSpeechText(String text) {
        this.speechText = text == null ? "" : text.trim();
        cachedSpeechSource = null;
        cachedSpeechVisibleLen = -1;
        invalidate();
    }

    public float getSpeechProgress() {
        return speechProgress;
    }

    public int getSceneId() {
        return sceneId;
    }

    public void replayStep() {
        phase = paused ? STATIC_KEYFRAME_PHASE : 0f;
        if (cycleAnimator != null) {
            cancelAnimator();
        }
        syncAnimator();
        invalidate();
    }

    public void setPaused(boolean paused) {
        if (this.paused == paused) return;
        this.paused = paused;
        if (paused) {
            cancelAnimator();
            if (phase < 0.08f) {
                phase = STATIC_KEYFRAME_PHASE;
            }
        } else {
            syncAnimator();
        }
        invalidate();
    }

    public boolean isPaused() {
        return paused;
    }

    public void setMotionEnabled(boolean enabled) {
        if (this.motionEnabled == enabled) return;
        this.motionEnabled = enabled;
        syncAnimator();
        invalidate();
    }

    public void stopAndRelease() {
        paused = true;
        cancelAnimator();
    }

    private boolean isSystemPowerSave() {
        Context ctx = getContext();
        if (ctx == null || Build.VERSION.SDK_INT < 21) return false;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isPowerSaveMode();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private long lastStageFrameMs;

    private boolean canAnimateNow() {
        if (paused || !motionEnabled) return false;
        if (!isAttachedToWindow() || getVisibility() != VISIBLE || getWindowVisibility() != VISIBLE) {
            return false;
        }
        if (ApplicationLoader.mainInterfacePaused) return false;
        Context ctx = getContext();
        if (ColgramPowerGuard.isPowerSaveMode(ctx)
                || ColgramPowerGuard.isThermalThrottled(ctx)
                || ColgramPowerGuard.shouldThrottle(ctx)
                || org.colgram.core.ColgramOptimizer.shouldUseLowPowerUiMotion(ctx)
                || isSystemPowerSave()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) return false;
        return true;
    }

    private void syncAnimator() {
        if (canAnimateNow()) {
            if (cycleAnimator == null) {
                lastStageFrameMs = 0L;
                final float startPhase = phase;
                cycleAnimator = ValueAnimator.ofFloat(0f, 1f);
                cycleAnimator.setDuration(CYCLE_DURATION_MS);
                cycleAnimator.setRepeatCount(ValueAnimator.INFINITE);
                cycleAnimator.setInterpolator(new LinearInterpolator());
                cycleAnimator.addUpdateListener(anim -> {
                    if (!canAnimateNow()) {
                        cancelAnimator();
                        return;
                    }
                    long stepMs = Math.max(24L, org.colgram.core.ColgramOptimizer.getUiMotionFrameIntervalMs(getContext()));
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastStageFrameMs < stepMs) {
                        return;
                    }
                    lastStageFrameMs = nowMs;
                    float raw = (float) anim.getAnimatedValue();
                    phase = (startPhase + raw) % 1f;
                    invalidate();
                });
                cycleAnimator.start();
            }
        } else {
            cancelAnimator();
            Context ctx = getContext();
            if (!motionEnabled || ColgramPowerGuard.isPowerSaveMode(ctx)
                    || ColgramPowerGuard.isThermalThrottled(ctx)
                    || ColgramPowerGuard.shouldThrottle(ctx)
                    || org.colgram.core.ColgramOptimizer.shouldUseLowPowerUiMotion(ctx)
                    || (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled())) {
                phase = STATIC_KEYFRAME_PHASE;
            }
        }
    }

    private void cancelAnimator() {
        if (cycleAnimator != null) {
            cycleAnimator.cancel();
            cycleAnimator.removeAllUpdateListeners();
            cycleAnimator = null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ensureRealKolitiBitmap(getContext());
        palette = ColgramAeroStyler.Palette.resolve(resourcesProvider);
        cachedStageGradient = null;
        syncAnimator();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelAnimator();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {
            syncAnimator();
        } else {
            cancelAnimator();
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            syncAnimator();
        } else {
            cancelAnimator();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredH = AndroidUtilities.dp(224);
        int w = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
                ? AndroidUtilities.dp(320)
                : MeasureSpec.getSize(widthMeasureSpec);
        int hMode = MeasureSpec.getMode(heightMeasureSpec);
        int hSize = MeasureSpec.getSize(heightMeasureSpec);
        int h;
        if (hMode == MeasureSpec.EXACTLY) {
            h = hSize;
        } else if (hMode == MeasureSpec.AT_MOST) {
            h = Math.min(desiredH, hSize);
        } else {
            h = desiredH;
        }
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        ColgramAeroStyler.Palette pal = palette != null ? palette : ColgramAeroStyler.Palette.resolve(resourcesProvider);
        ensureStageShader(pal);

        float scale = Math.min(w / STAGE_W, h / STAGE_H);
        int outerSave = canvas.save();
        canvas.translate((w - STAGE_W * scale) * 0.5f, (h - STAGE_H * scale) * 0.5f);
        canvas.scale(scale, scale);

        // Subtle calm backdrop card (clean Telegram surface, no noisy dot grid or neon orbs)
        rect.set(0f, 0f, STAGE_W, STAGE_H);
        canvas.drawRoundRect(rect, 16f, 16f, stageBgPaint);

        int accent = sceneAccent(pal, sceneId);
        strokePaint.setColor(pal.borderSubtle);
        strokePaint.setStrokeWidth(0.9f);
        canvas.drawRoundRect(rect, 16f, 16f, strokePaint);

        float t = clamp01(phase);
        boolean animateSpeech = (cycleAnimator != null) && !paused;
        speechProgress = animateSpeech ? clamp01((t - 0.04f) / 0.66f) : 1f;

        // Render mini-phone interactive UI scene cleanly on the right so Professor Koliti & his speech bubble never collide
        int phoneSave = canvas.save();
        canvas.translate(PHONE_TX, PHONE_TY);
        canvas.scale(PHONE_SCALE, PHONE_SCALE);
        switch (sceneId) {
            case SCENE_COLEMAILER_FOLDERS:
                drawColemailerFolders(canvas, pal, accent, t);
                break;
            case SCENE_COLEMAILER_TEMPLATE:
                drawColemailerTemplate(canvas, pal, accent, t);
                break;
            case SCENE_COLEMAILER_BANG:
                drawColemailerBang(canvas, pal, accent, t);
                break;
            case SCENE_COLEMAILER_RUN:
                drawColemailerRun(canvas, pal, accent, t);
                break;

            case SCENE_VPN_LOCAL:
                drawVpnLocal(canvas, pal, accent, t);
                break;
            case SCENE_VPN_SYSTEM:
                drawVpnSystem(canvas, pal, accent, t);
                break;
            case SCENE_VPN_SUBS:
                drawVpnSubs(canvas, pal, accent, t);
                break;
            case SCENE_VPN_ROUTING:
                drawVpnRouting(canvas, pal, accent, t);
                break;

            case SCENE_FAKECHAT_CREATE:
                drawFakeChatCreate(canvas, pal, accent, t);
                break;
            case SCENE_FAKECHAT_SWIPE:
                drawFakeChatSwipe(canvas, pal, accent, t);
                break;
            case SCENE_FAKECHAT_HOLD_SEND:
                drawFakeChatHoldSend(canvas, pal, accent, t);
                break;
            case SCENE_FAKECHAT_STEALTH:
                drawFakeChatStealth(canvas, pal, accent, t);
                break;

            case SCENE_PRIVACY_GHOST:
                drawPrivacyGhost(canvas, pal, accent, t);
                break;
            case SCENE_PRIVACY_ANTIDELETE:
                drawPrivacyAntiDelete(canvas, pal, accent, t);
                break;
            case SCENE_PRIVACY_EDIT_HISTORY:
                drawPrivacyEditHistory(canvas, pal, accent, t);
                break;
            case SCENE_PRIVACY_MENTIONS:
                drawPrivacyMentions(canvas, pal, accent, t);
                break;

            case SCENE_PROFILE_TOGGLE:
                drawProfileToggle(canvas, pal, accent, t);
                break;
            case SCENE_PROFILE_GIFTS:
                drawProfileGifts(canvas, pal, accent, t);
                break;
            case SCENE_PROFILE_BADGES:
                drawProfileBadges(canvas, pal, accent, t);
                break;
            case SCENE_PROFILE_THEME:
                drawProfileTheme(canvas, pal, accent, t);
                break;

            case SCENE_PLUGINS_BUILTIN:
                drawPluginsBuiltin(canvas, pal, accent, t);
                break;
            case SCENE_PLUGINS_CATALOG:
                drawPluginsCatalog(canvas, pal, accent, t);
                break;
            case SCENE_PLUGINS_INSTALL:
                drawPluginsInstall(canvas, pal, accent, t);
                break;
            case SCENE_PLUGINS_MANAGE:
                drawPluginsManage(canvas, pal, accent, t);
                break;

            case SCENE_NEWS_TABS:
                drawNewsTabs(canvas, pal, accent, t);
                break;
            case SCENE_NEWS_COMPACT:
                drawNewsCompact(canvas, pal, accent, t);
                break;
            case SCENE_NEWS_TRANSLATE:
                drawNewsTranslate(canvas, pal, accent, t);
                break;
            case SCENE_NEWS_FILTER:
                drawNewsFilter(canvas, pal, accent, t);
                break;

            case SCENE_CHATS_ANTIPING:
                drawChatsAntiPing(canvas, pal, accent, t);
                break;
            case SCENE_CHATS_ANTIREACTIONS:
                drawChatsAntiReactions(canvas, pal, accent, t);
                break;
            case SCENE_CHATS_ADBLOCK:
                drawChatsAdBlock(canvas, pal, accent, t);
                break;
            case SCENE_CHATS_SELECTION_ACCENT:
                drawChatsSelectionAccent(canvas, pal, accent, t);
                break;

            case SCENE_BATTERY_OPTIMIZE:
                drawBatteryOptimize(canvas, pal, accent, t);
                break;
            case SCENE_TRAFFIC_SAVER:
                drawTrafficSaver(canvas, pal, accent, t);
                break;
            case SCENE_INFINITE_STORAGE:
                drawInfiniteStorage(canvas, pal, accent, t);
                break;
            case SCENE_SETTINGS_BACKUP:
                drawSettingsBackup(canvas, pal, accent, t);
                break;

            case SCENE_PREMIUM_OVERVIEW:
                drawPremiumOverview(canvas, pal, accent, t);
                break;
            case SCENE_PREMIUM_EMOJIS:
                drawPremiumEmojis(canvas, pal, accent, t);
                break;
            case SCENE_PREMIUM_TRANSLATE:
                drawPremiumTranslate(canvas, pal, accent, t);
                break;
            case SCENE_PREMIUM_ADBLOCK_SPEED:
                drawPremiumAdBlockSpeed(canvas, pal, accent, t);
                break;

            case SCENE_UPDATES_VERSIONS:
                drawUpdatesVersions(canvas, pal, accent, t);
                break;
            case SCENE_UPDATES_FLAVORS:
                drawUpdatesFlavors(canvas, pal, accent, t);
                break;
            case SCENE_UPDATES_PARALLEL:
                drawUpdatesParallel(canvas, pal, accent, t);
                break;
            case SCENE_UPDATES_AUTO:
                drawUpdatesAuto(canvas, pal, accent, t);
                break;

            case SCENE_DESIGN_STUDIO:
                drawDesignStudio(canvas, pal, accent, t);
                break;
            case SCENE_DESIGN_SELECTION:
                drawDesignSelection(canvas, pal, accent, t);
                break;
            case SCENE_DESIGN_BOTTOMBAR:
                drawDesignBottomBar(canvas, pal, accent, t);
                break;
            case SCENE_DESIGN_CLEAN_MODE:
            default:
                drawDesignCleanMode(canvas, pal, accent, t);
                break;
        }
        canvas.restoreToCount(phoneSave);

        // Animated Professor Koliti mascot (academic mortarboard cap + pointer stick + live speech bubble)
        resolvePointerTarget(sceneId, t, pointerTargetXY);
        float targetX = PHONE_TX + pointerTargetXY[0] * PHONE_SCALE;
        float targetY = PHONE_TY + pointerTargetXY[1] * PHONE_SCALE;
        drawProfessorKoliti(canvas, pal, accent, t, targetX, targetY);
        drawKolitiSpeechBubble(canvas, pal, accent, t);

        // Pause indicator overlay pill when paused
        if (paused) {
            drawBadgePill(canvas, STAGE_W - 58f, 8f, 48f, 16f,
                    withAlpha(pal.cardSurface, 0xE2), pal.borderSubtle, "ПАУЗА", pal.textSecondary, 7.2f);
        }

        canvas.restoreToCount(outerSave);
    }

    private void ensureStageShader(ColgramAeroStyler.Palette pal) {
        if (cachedStageGradient != null
                && cachedDark == pal.dark
                && cachedCyber == pal.cyber
                && cachedAccent == pal.accentPrimary) {
            return;
        }
        cachedDark = pal.dark;
        cachedCyber = pal.cyber;
        cachedAccent = pal.accentPrimary;
        int top = pal.cardSurface;
        int bot = pal.chipSurface;
        cachedStageGradient = new LinearGradient(0f, 0f, STAGE_W, STAGE_H, top, bot, Shader.TileMode.CLAMP);
        stageBgPaint.setShader(cachedStageGradient);
    }

    private static int sceneAccent(ColgramAeroStyler.Palette pal, int id) {
        if (id >= 100 && id < 200) return pal.semanticCyan;
        if (id >= 200 && id < 300) return pal.semanticEmerald;
        if (id >= 300 && id < 400) return pal.accentPrimary;
        if (id >= 400 && id < 500) return pal.accentSecondary;
        if (id >= 500 && id < 600) return pal.semanticAmber;
        if (id >= 600 && id < 700) return 0xFF8B5CF6;
        if (id >= 700 && id < 800) return pal.accentPrimary;
        if (id >= 800 && id < 900) return 0xFFF43F5E;
        if (id >= 900 && id < 1000) return pal.semanticEmerald;
        if (id >= 1000 && id < 1100) return pal.accentPrimary;
        if (id >= 1100 && id < 1200) return pal.semanticEmerald;
        if (id >= 1200 && id < 1300) return pal.accentPrimary;
        return pal.semanticEmerald;
    }

    // -------------------------------------------------------------------------
    // Shared Phone Frame & UI Primitives (Zero Allocations)
    // -------------------------------------------------------------------------

    private void drawPhoneFrame(Canvas c, ColgramAeroStyler.Palette pal, String headerTitle, int accent, String rightPill) {
        // Outer phone bezel
        float px = 28f;
        float py = 10f;
        float pw = STAGE_W - 56f;
        float ph = PHONE_FRAME_H;

        fillPaint.setColor(pal.sheetBgBottom);
        rect.set(px, py, px + pw, py + ph);
        c.drawRoundRect(rect, 18f, 18f, fillPaint);

        strokePaint.setColor(pal.borderSubtle);
        strokePaint.setStrokeWidth(1.2f);
        c.drawRoundRect(rect, 18f, 18f, strokePaint);

        // Mini ActionBar header
        fillPaint.setColor(pal.cardSurface);
        rect.set(px + 2f, py + 2f, px + pw - 2f, py + 32f);
        c.drawRoundRect(rect, 15f, 15f, fillPaint);
        fillPaint.setColor(pal.cardSurface);
        c.drawRect(px + 2f, py + 18f, px + pw - 2f, py + 32f, fillPaint);

        // Header bottom divider
        fillPaint.setColor(pal.borderSubtle);
        c.drawRect(px + 2f, py + 32f, px + pw - 2f, py + 33f, fillPaint);

        // Back arrow
        strokePaint.setColor(pal.textPrimary);
        strokePaint.setStrokeWidth(1.8f);
        c.drawLine(px + 14f, py + 17f, px + 22f, py + 17f, strokePaint);
        c.drawLine(px + 14f, py + 17f, px + 18f, py + 13.5f, strokePaint);
        c.drawLine(px + 14f, py + 17f, px + 18f, py + 20.5f, strokePaint);

        // Header title
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(10.5f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(headerTitle, px + 30f, py + 20.5f, boldPaint);

        if (rightPill != null && !rightPill.isEmpty()) {
            drawBadgePill(c, px + pw - 68f, py + 9f, 58f, 16f,
                    withAlpha(accent, pal.dark ? 0x30 : 0x1A),
                    withAlpha(accent, 0x66), rightPill, accent, 7.8f);
        }
    }

    private void drawToggleRow(Canvas c, ColgramAeroStyler.Palette pal, float y, String title, String sub,
                               float toggleT, int accent) {
        float x = 38f;
        float w = STAGE_W - 76f;
        float h = 30f;

        fillPaint.setColor(pal.cardSurface);
        rect.set(x, y, x + w, y + h);
        c.drawRoundRect(rect, 9f, 9f, fillPaint);
        strokePaint.setColor(toggleT > 0.5f ? withAlpha(accent, 0x55) : pal.borderSubtle);
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 9f, 9f, strokePaint);

        // Icon dot
        fillPaint.setColor(withAlpha(accent, pal.dark ? 0x2E : 0x1B));
        rect2.set(x + 7f, y + 6f, x + 25f, y + 24f);
        c.drawRoundRect(rect2, 6f, 6f, fillPaint);
        fillPaint.setColor(accent);
        c.drawCircle(x + 16f, y + 15f, 3.6f, fillPaint);

        // Texts
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.8f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(title, x + 32f, y + (sub == null ? 18f : 13.5f), boldPaint);
        if (sub != null) {
            textPaint.setColor(pal.textSecondary);
            textPaint.setTextSize(7.2f);
            textPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(sub, x + 32f, y + 23.5f, textPaint);
        }

        // Toggle switch
        float sx = x + w - 34f;
        float sy = y + 8f;
        float sw = 26f;
        float sh = 14f;
        int offTrack = pal.dark ? 0xFF334155 : 0xFFCBD5E1;
        fillPaint.setColor(lerpColor(offTrack, accent, clamp01(toggleT)));
        rect2.set(sx, sy, sx + sw, sy + sh);
        c.drawRoundRect(rect2, 7f, 7f, fillPaint);

        float thumbX = sx + 7f + clamp01(toggleT) * 12f;
        fillPaint.setColor(0xFFFFFFFF);
        c.drawCircle(thumbX, sy + 7f, 5.2f, fillPaint);
    }

    private void drawBadgePill(Canvas c, float x, float y, float w, float h, int bg, int stroke,
                               String label, int textCol, float textSize) {
        fillPaint.setColor(bg);
        rect2.set(x, y, x + w, y + h);
        c.drawRoundRect(rect2, h * 0.5f, h * 0.5f, fillPaint);
        if (stroke != 0) {
            strokePaint.setColor(stroke);
            strokePaint.setStrokeWidth(0.9f);
            c.drawRoundRect(rect2, h * 0.5f, h * 0.5f, strokePaint);
        }
        boldPaint.setColor(textCol);
        boldPaint.setTextSize(textSize);
        boldPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(label, x + w * 0.5f, y + h * 0.5f + textSize * 0.34f, boldPaint);
    }

    private void drawBubble(Canvas c, ColgramAeroStyler.Palette pal, float x, float y, float w, float h,
                            boolean outgoing, int accent, String line1, String line2, String timeStr) {
        int bg = outgoing
                ? (pal.dark ? lerpColor(pal.cardElevated, accent, 0.34f) : lerpColor(0xFFFFFFFF, accent, 0.16f))
                : pal.cardElevated;
        fillPaint.setColor(bg);
        rect.set(x, y, x + w, y + h);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        strokePaint.setColor(outgoing ? withAlpha(accent, 0x55) : pal.borderSubtle);
        strokePaint.setStrokeWidth(0.9f);
        c.drawRoundRect(rect, 10f, 10f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.5f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(line1, x + 9f, y + 13.5f, boldPaint);
        if (line2 != null && !line2.isEmpty()) {
            textPaint.setColor(pal.textSecondary);
            textPaint.setTextSize(7.4f);
            textPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(line2, x + 9f, y + 24f, textPaint);
        }
        if (timeStr != null && !timeStr.isEmpty()) {
            textPaint.setColor(outgoing ? accent : pal.textSecondary);
            textPaint.setTextSize(6.6f);
            textPaint.setTextAlign(Paint.Align.RIGHT);
            c.drawText(timeStr, x + w - 7f, y + h - 5f, textPaint);
        }
    }

    private void drawFingerTap(Canvas c, float x, float y, float press01, float ripple01, int accent) {
        if (ripple01 > 0.01f && ripple01 < 0.99f) {
            float rr = 7f + ripple01 * 20f;
            strokePaint.setColor(withAlpha(accent, Math.round((1f - ripple01) * 190f)));
            strokePaint.setStrokeWidth(2f - ripple01 * 1.1f);
            c.drawCircle(x, y, rr, strokePaint);
        }
        float r = 8.5f - press01 * 1.8f;
        fillPaint.setColor(withAlpha(accent, 0x44));
        c.drawCircle(x, y, r + 3.5f, fillPaint);
        fillPaint.setColor(0xF2FFFFFF);
        c.drawCircle(x, y, r, fillPaint);
        strokePaint.setColor(accent);
        strokePaint.setStrokeWidth(1.8f);
        c.drawCircle(x, y, r, strokePaint);
    }

    private void drawHoldRing(Canvas c, float x, float y, float holdProgress01, int accent) {
        if (holdProgress01 <= 0.01f) return;
        float r = 15f;
        strokePaint.setColor(withAlpha(accent, 0x45));
        strokePaint.setStrokeWidth(2.6f);
        c.drawCircle(x, y, r, strokePaint);

        strokePaint.setColor(accent);
        strokePaint.setStrokeWidth(2.8f);
        rect2.set(x - r, y - r, x + r, y + r);
        c.drawArc(rect2, -90f, 360f * clamp01(holdProgress01), false, strokePaint);
    }

    // -------------------------------------------------------------------------
    // Guide 1: Colemailer (Рассылка)
    // -------------------------------------------------------------------------

    private void drawColemailerFolders(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float row1On = smoothstep(0.18f, 0.34f, t);
        float row2On = smoothstep(0.50f, 0.66f, t);
        int count = (row1On > 0.5f ? 11 : 0) + (row2On > 0.5f ? 7 : 0);
        drawPhoneFrame(c, pal, "Рассыльщик по папкам", accent, count + " чатов");

        drawToggleRow(c, pal, 50f, "Папка «Клиенты»", "11 диалогов · группы и ЛС", row1On, accent);
        drawToggleRow(c, pal, 86f, "Папка «VIP»", "7 диалогов · без ботов", row2On, pal.semanticEmerald);
        drawToggleRow(c, pal, 122f, "Пропускать архив и мут", "Умный фильтр получателей", 1f, pal.semanticAmber);

        // Counter chip at bottom
        drawBadgePill(c, 74f, 158f, 172f, 20f,
                withAlpha(accent, pal.dark ? 0x2E : 0x18), withAlpha(accent, 0x55),
                "Готово к отправке: " + count + " чатов", accent, 8.2f);

        // Animated finger tapping first then second folder toggle
        float fx = 262f;
        float fy = t < 0.45f ? 65f : lerp(65f, 101f, smoothstep(0.38f, 0.52f, t));
        float press = (t > 0.16f && t < 0.28f) || (t > 0.48f && t < 0.60f) ? 1f : 0f;
        float rip = t < 0.45f ? clamp01((t - 0.18f) / 0.24f) : clamp01((t - 0.50f) / 0.26f);
        drawFingerTap(c, fx, fy, press, rip, accent);
    }

    private void drawColemailerTemplate(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Шаблон и интервал", accent, "2–6 сек");

        // Template card
        fillPaint.setColor(pal.cardSurface);
        rect.set(38f, 50f, STAGE_W - 38f, 114f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 10f, 10f, strokePaint);

        String full = "Привет, {first_name}! Новое предложение";
        int shown = Math.max(4, Math.min(full.length(), Math.round(full.length() * smoothstep(0.05f, 0.58f, t))));
        String typed = full.substring(0, shown);
        boldPaint.setColor(pal.textSecondary);
        boldPaint.setTextSize(7.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Текст рассылки:", 48f, 64f, boldPaint);

        textPaint.setColor(pal.textPrimary);
        textPaint.setTextSize(8.6f);
        c.drawText(typed + (((int) (t * 10f) % 2 == 0) ? "|" : ""), 48f, 80f, textPaint);

        // Variable pills
        drawBadgePill(c, 48f, 90f, 64f, 16f, withAlpha(accent, 0x26), withAlpha(accent, 0x55), "{first_name}", accent, 7.2f);
        drawBadgePill(c, 118f, 90f, 52f, 16f, pal.chipSurface, pal.borderSubtle, "{time}", pal.textSecondary, 7.2f);
        drawBadgePill(c, 176f, 90f, 64f, 16f, pal.chipSurface, pal.borderSubtle, "+ Медиа", pal.textSecondary, 7.2f);

        // Jitter slider card
        fillPaint.setColor(pal.cardSurface);
        rect.set(38f, 122f, STAGE_W - 38f, 174f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        strokePaint.setColor(pal.borderSubtle);
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 10f, 10f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Анти-флуд пауза (джиттер)", 48f, 138f, boldPaint);

        float sliderT = smoothstep(0.55f, 0.85f, t);
        float tx1 = 48f;
        float tx2 = STAGE_W - 48f;
        fillPaint.setColor(pal.chipSurface);
        rect2.set(tx1, 150f, tx2, 156f);
        c.drawRoundRect(rect2, 3f, 3f, fillPaint);

        float knobX = lerp(tx1 + 54f, tx1 + 144f, sliderT);
        fillPaint.setColor(accent);
        rect2.set(tx1, 150f, knobX, 156f);
        c.drawRoundRect(rect2, 3f, 3f, fillPaint);

        fillPaint.setColor(0xFFFFFFFF);
        c.drawCircle(knobX, 153f, 6f, fillPaint);
        strokePaint.setColor(accent);
        strokePaint.setStrokeWidth(2f);
        c.drawCircle(knobX, 153f, 6f, strokePaint);

        drawFingerTap(c, knobX, 156f, sliderT > 0.05f && sliderT < 0.95f ? 1f : 0f,
                clamp01((t - 0.55f) / 0.30f), accent);
    }

    private void drawColemailerBang(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Избранное (Saved)", accent, "!команды");

        // Typing bar at bottom
        String cmd = "!инструкция";
        float typeT = smoothstep(0.06f, 0.42f, t);
        boolean sent = t >= 0.48f;
        int len = Math.max(1, Math.min(cmd.length(), Math.round(cmd.length() * typeT)));

        if (sent) {
            float pop = easeOutBack(clamp01((t - 0.48f) / 0.16f));
            c.save();
            c.scale(0.92f + 0.08f * pop, 0.92f + 0.08f * pop, 224f, 64f);
            drawBubble(c, pal, 166f, 48f, 114f, 28f, true, accent, "!инструкция", null, "12:04");
            c.restore();
        }
        if (t >= 0.62f) {
            float pop2 = easeOutBack(clamp01((t - 0.62f) / 0.18f));
            c.save();
            c.scale(0.94f + 0.06f * pop2, 0.94f + 0.06f * pop2, 126f, 114f);
            drawBubble(c, pal, 40f, 84f, 198f, 56f, false, pal.semanticEmerald,
                    "Colemailer · Команды",
                    "!папки · !текст · !интервал 2-6 · !старт",
                    "локально");
            c.restore();
        }

        // Composer input bar
        fillPaint.setColor(pal.inputSurface);
        rect.set(38f, 152f, STAGE_W - 72f, 176f);
        c.drawRoundRect(rect, 12f, 12f, fillPaint);
        strokePaint.setColor(pal.borderSubtle);
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 12f, 12f, strokePaint);

        monoPaint.setColor(sent ? pal.textSecondary : accent);
        monoPaint.setTextSize(8.8f);
        monoPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(sent ? "Сообщение…" : cmd.substring(0, len), 48f, 167f, monoPaint);

        // Send button
        fillPaint.setColor(accent);
        c.drawCircle(STAGE_W - 52f, 164f, 11f, fillPaint);
        path.reset();
        path.moveTo(STAGE_W - 56f, 160f);
        path.lineTo(STAGE_W - 47f, 164f);
        path.lineTo(STAGE_W - 56f, 168f);
        path.close();
        fillPaint.setColor(0xFFFFFFFF);
        c.drawPath(path, fillPaint);

        if (t >= 0.40f && t <= 0.66f) {
            drawFingerTap(c, STAGE_W - 52f, 164f, t < 0.50f ? 1f : 0f,
                    clamp01((t - 0.46f) / 0.20f), accent);
        }
    }

    private void drawColemailerRun(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float prog = smoothstep(0.08f, 0.88f, t);
        int sentCount = Math.max(1, Math.round(prog * 18f));
        drawPhoneFrame(c, pal, "Ход рассылки", pal.semanticEmerald, sentCount + " / 18");

        // Progress card
        fillPaint.setColor(pal.cardSurface);
        rect.set(38f, 50f, STAGE_W - 38f, 100f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        strokePaint.setColor(withAlpha(pal.semanticEmerald, 0x55));
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 10f, 10f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(9.2f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Отправка… " + sentCount + " из 18 чатов", 48f, 67f, boldPaint);

        fillPaint.setColor(pal.chipSurface);
        rect2.set(48f, 76f, STAGE_W - 48f, 84f);
        c.drawRoundRect(rect2, 4f, 4f, fillPaint);
        fillPaint.setColor(pal.semanticEmerald);
        rect2.set(48f, 76f, 48f + (STAGE_W - 96f) * Math.max(0.08f, prog), 84f);
        c.drawRoundRect(rect2, 4f, 4f, fillPaint);

        // Live log rows
        drawBadgePill(c, 38f, 108f, 118f, 20f, withAlpha(pal.semanticEmerald, 0x22),
                withAlpha(pal.semanticEmerald, 0x55), "Клиенты · отпр.", pal.semanticEmerald, 7.6f);
        drawBadgePill(c, 162f, 108f, 120f, 20f, withAlpha(pal.semanticAmber, 0x22),
                withAlpha(pal.semanticAmber, 0x55), "Пауза 3.4с", pal.semanticAmber, 7.6f);

        // Pause / Stop buttons
        drawBadgePill(c, 38f, 146f, 116f, 24f, pal.cardElevated, pal.borderSubtle, "Пауза", pal.textPrimary, 8.4f);
        drawBadgePill(c, 164f, 146f, 118f, 24f, withAlpha(pal.semanticCrimson, 0x22),
                withAlpha(pal.semanticCrimson, 0x55), "■ Стоп", pal.semanticCrimson, 8.4f);
    }

    // -------------------------------------------------------------------------
    // Guide 2: Bypass & VPN
    // -------------------------------------------------------------------------

    private void drawVpnLocal(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Локальный обход DPI", accent, "38 ms");

        // Shield center
        float cx = 104f;
        float cy = 108f;
        for (int i = 0; i < 3; i++) {
            float rp = (t + i * 0.33f) % 1f;
            strokePaint.setColor(withAlpha(accent, Math.round((1f - rp) * 140f)));
            strokePaint.setStrokeWidth(1.6f);
            c.drawCircle(cx, cy, 18f + rp * 26f, strokePaint);
        }
        fillPaint.setColor(withAlpha(accent, pal.dark ? 0x35 : 0x20));
        c.drawCircle(cx, cy, 22f, fillPaint);
        strokePaint.setColor(accent);
        strokePaint.setStrokeWidth(2.2f);
        c.drawCircle(cx, cy, 22f, strokePaint);

        // Shield icon inside circle
        path.reset();
        path.moveTo(cx, cy - 11f);
        path.lineTo(cx + 9f, cy - 6.5f);
        path.lineTo(cx + 8f, cy + 3f);
        path.quadTo(cx, cy + 12f, cx, cy + 12f);
        path.quadTo(cx, cy + 12f, cx - 8f, cy + 3f);
        path.lineTo(cx - 9f, cy - 6.5f);
        path.close();
        fillPaint.setColor(accent);
        c.drawPath(path, fillPaint);

        // Bypass arc curving cleanly around red block
        float wallX = 186f;
        fillPaint.setColor(withAlpha(pal.semanticCrimson, 0x36));
        rect2.set(wallX - 6f, 88f, wallX + 6f, 132f);
        c.drawRoundRect(rect2, 4f, 4f, fillPaint);
        strokePaint.setColor(pal.semanticCrimson);
        strokePaint.setStrokeWidth(1.2f);
        c.drawRoundRect(rect2, 4f, 4f, strokePaint);

        path.reset();
        path.moveTo(132f, 108f);
        path.cubicTo(156f, 64f, 214f, 64f, 250f, 108f);
        strokePaint.setColor(accent);
        strokePaint.setStrokeWidth(2.4f);
        c.drawPath(path, strokePaint);

        // Animated packet dot gliding along arc
        float pt = t;
        float px = lerp(132f, 250f, pt);
        float py = 108f - 33f * (float) Math.sin(pt * Math.PI);
        fillPaint.setColor(0xFFFFFFFF);
        c.drawCircle(px, py, 4.5f, fillPaint);
        fillPaint.setColor(accent);
        c.drawCircle(px, py, 2.8f, fillPaint);

        drawBadgePill(c, 50f, 152f, 220f, 20f, withAlpha(accent, 0x22), withAlpha(accent, 0x55),
                "Только Telegram · без потери скорости", accent, 7.8f);
    }

    private void drawVpnSystem(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float onT = smoothstep(0.24f, 0.44f, t);
        drawPhoneFrame(c, pal, "VPN для всех приложений", accent, onT > 0.5f ? "VPN ON" : "ВЫКЛ");

        drawToggleRow(c, pal, 52f, "Обход для всех приложений", "Системный TUN · весь трафик", onT, accent);

        // 3 app cards lighting up green when switch turns ON
        String[] apps = {"Telegram", "YouTube", "Браузер"};
        for (int i = 0; i < 3; i++) {
            float ax = 42f + i * 80f;
            float lit = smoothstep(0.42f + i * 0.10f, 0.60f + i * 0.10f, t);
            int col = lerpColor(pal.textSecondary, accent, lit);
            fillPaint.setColor(lerpColor(pal.cardSurface, withAlpha(accent, pal.dark ? 0x2E : 0x16), lit));
            rect.set(ax, 98f, ax + 72f, 148f);
            c.drawRoundRect(rect, 10f, 10f, fillPaint);
            strokePaint.setColor(lit > 0.5f ? withAlpha(accent, 0x77) : pal.borderSubtle);
            strokePaint.setStrokeWidth(1.1f);
            c.drawRoundRect(rect, 10f, 10f, strokePaint);

            fillPaint.setColor(col);
            c.drawCircle(ax + 36f, 116f, 8f, fillPaint);
            boldPaint.setColor(pal.textPrimary);
            boldPaint.setTextSize(8f);
            boldPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText(apps[i], ax + 36f, 138f, boldPaint);
        }

        drawFingerTap(c, 260f, 67f, (t > 0.20f && t < 0.34f) ? 1f : 0f,
                clamp01((t - 0.24f) / 0.26f), accent);
    }

    private void drawVpnSubs(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        int activeNode = t < 0.48f ? 0 : 1;
        drawPhoneFrame(c, pal, "Подписки и WARP", accent, activeNode == 0 ? "DE · 42ms" : "WARP+");

        drawBadgePill(c, 42f, 52f, 236f, 24f, pal.cardSurface, withAlpha(accent, 0x55),
                "+ Импорт VLESS / VMess / Hysteria / WARP", pal.textPrimary, 8f);

        String[] nodes = {"DE · Франкфурт", "Cloudflare WARP", "NL · Амстердам"};
        String[] pings = {"42 ms", "31 ms", "55 ms"};
        for (int i = 0; i < 3; i++) {
            float ny = 84f + i * 31f;
            boolean sel = i == activeNode;
            fillPaint.setColor(sel ? withAlpha(accent, pal.dark ? 0x2C : 0x16) : pal.cardSurface);
            rect.set(42f, ny, STAGE_W - 42f, ny + 25f);
            c.drawRoundRect(rect, 8f, 8f, fillPaint);
            strokePaint.setColor(sel ? withAlpha(accent, 0x77) : pal.borderSubtle);
            strokePaint.setStrokeWidth(1f);
            c.drawRoundRect(rect, 8f, 8f, strokePaint);

            boldPaint.setColor(pal.textPrimary);
            boldPaint.setTextSize(8.4f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(nodes[i], 54f, ny + 15.5f, boldPaint);

            boldPaint.setColor(sel ? accent : pal.textSecondary);
            boldPaint.setTextAlign(Paint.Align.RIGHT);
            c.drawText(pings[i], STAGE_W - 54f, ny + 15.5f, boldPaint);
        }

        drawFingerTap(c, 160f, 128f, (t > 0.40f && t < 0.54f) ? 1f : 0f,
                clamp01((t - 0.45f) / 0.25f), accent);
    }

    private void drawVpnRouting(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Маршруты и телеметрия", accent, "LIVE");

        drawToggleRow(c, pal, 52f, "Звонки Telegram", "Через активный туннель", smoothstep(0.15f, 0.35f, t), accent);
        drawToggleRow(c, pal, 88f, "Встроенный браузер", "Локальный обходник по умолчанию", 1f, pal.semanticCyan);

        // Live telemetry strip
        fillPaint.setColor(pal.cardSurface);
        rect.set(38f, 128f, STAGE_W - 38f, 174f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 10f, 10f, strokePaint);

        boldPaint.setColor(accent);
        boldPaint.setTextSize(8.2f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("● Подключено · TLS-Fragment · 38 ms", 48f, 145f, boldPaint);

        // Mini sparkline waveform
        path.reset();
        for (int i = 0; i <= 16; i++) {
            float fx = 48f + (STAGE_W - 96f) * (i / 16f);
            float fy = 162f - 6f * (float) Math.sin(i * 0.7f + t * Math.PI * 2.0);
            if (i == 0) path.moveTo(fx, fy);
            else path.lineTo(fx, fy);
        }
        strokePaint.setColor(accent);
        strokePaint.setStrokeWidth(1.8f);
        c.drawPath(path, strokePaint);
    }

    // -------------------------------------------------------------------------
    // Guide 3: FakeChat (1:1 Telegram Stealth)
    // -------------------------------------------------------------------------

    private void drawFakeChatCreate(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Локальные чаты", accent, "ОФЛАЙН");

        drawBadgePill(c, 42f, 52f, 114f, 24f, withAlpha(accent, 0x26), withAlpha(accent, 0x66),
                "+ Создать чат", accent, 8.2f);
        drawBadgePill(c, 162f, 52f, 116f, 24f, pal.cardSurface, pal.borderSubtle,
                "⇄ Перенести чат", pal.textPrimary, 8.2f);

        float appear = easeOutBack(clamp01((t - 0.32f) / 0.24f));
        if (appear > 0.02f) {
            c.save();
            c.scale(0.94f + 0.06f * appear, 0.94f + 0.06f * appear, 160f, 110f);
            drawToggleRow(c, pal, 86f, "Алексей", "Хранится на телефоне · 0 байт в сеть", 1f, accent);
            c.restore();
        }
        drawBadgePill(c, 58f, 134f, 204f, 22f, withAlpha(pal.semanticEmerald, 0x22),
                withAlpha(pal.semanticEmerald, 0x55), "Ничего не отправляется в Telegram", pal.semanticEmerald, 7.8f);

        drawFingerTap(c, 98f, 64f, (t > 0.16f && t < 0.30f) ? 1f : 0f,
                clamp01((t - 0.22f) / 0.24f), accent);
    }

    private void drawFakeChatSwipe(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Свайп-ответ в чате", accent, "1:1 UI");

        // Incoming bubble swiping left, then snapping back with reply quote bar
        float swipeOut = smoothstep(0.14f, 0.44f, t);
        float snapBack = smoothstep(0.50f, 0.68f, t);
        float dx = -34f * swipeOut * (1f - snapBack);

        drawBubble(c, pal, 42f + dx, 54f, 182f, 34f, false, accent,
                "Во сколько встречаемся сегодня?", "Собеседник", "18:20");

        // Circular reply icon ring popping on right edge during swipe
        float ringVis = swipeOut * (1f - snapBack);
        if (ringVis > 0.05f) {
            float rx = 248f;
            float ry = 71f;
            fillPaint.setColor(withAlpha(accent, Math.round(ringVis * 220f)));
            c.drawCircle(rx, ry, 10f * ringVis, fillPaint);
            strokePaint.setColor(0xFFFFFFFF);
            strokePaint.setStrokeWidth(1.6f);
            c.drawLine(rx - 4f, ry, rx + 4f, ry, strokePaint);
            c.drawLine(rx - 4f, ry, rx - 1f, ry - 3f, strokePaint);
            c.drawLine(rx - 4f, ry, rx - 1f, ry + 3f, strokePaint);
        }

        // Reply quote bar snapping above composer after swipe
        float quoteT = smoothstep(0.56f, 0.72f, t);
        if (quoteT > 0.02f) {
            float qy = lerp(152f, 130f, quoteT);
            fillPaint.setColor(pal.cardSurface);
            rect.set(38f, qy, STAGE_W - 38f, qy + 22f);
            c.drawRoundRect(rect, 7f, 7f, fillPaint);
            fillPaint.setColor(accent);
            rect2.set(42f, qy + 3f, 45f, qy + 19f);
            c.drawRoundRect(rect2, 1.5f, 1.5f, fillPaint);
            boldPaint.setColor(accent);
            boldPaint.setTextSize(7.4f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("Ответ · Во сколько встречаемся сегодня?", 52f, qy + 13.5f, boldPaint);
        }

        // Bottom composer bar
        fillPaint.setColor(pal.inputSurface);
        rect.set(38f, 156f, STAGE_W - 38f, 176f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(8f);
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("В 19:00 у входа.", 48f, 169f, textPaint);

        if (t < 0.62f) {
            float fx = lerp(196f, 134f, swipeOut);
            drawFingerTap(c, fx, 72f, swipeOut > 0.05f && snapBack < 0.2f ? 1f : 0f, 0f, accent);
        }
    }

    private void drawFakeChatHoldSend(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean switchedToPeer = t >= 0.56f;
        drawPhoneFrame(c, pal, "Смена отправителя", accent, switchedToPeer ? "СОБЕСЕДНИК" : "ОТ СЕБЯ");

        // Bubble preview showing side switch
        if (!switchedToPeer) {
            drawBubble(c, pal, 118f, 52f, 160f, 30f, true, accent, "Привет, как дела?", null, "18:21");
        } else {
            drawBubble(c, pal, 42f, 52f, 160f, 30f, false, accent, "Отлично, уже иду!", "От собеседника", "18:22");
        }

        // Sender popup above Send button during hold
        float popupT = smoothstep(0.36f, 0.52f, t);
        if (popupT > 0.02f) {
            float py = lerp(142f, 102f, popupT);
            fillPaint.setColor(pal.cardElevated);
            rect.set(138f, py, STAGE_W - 40f, py + 42f);
            c.drawRoundRect(rect, 10f, 10f, fillPaint);
            strokePaint.setColor(withAlpha(accent, 0x77));
            strokePaint.setStrokeWidth(1.2f);
            c.drawRoundRect(rect, 10f, 10f, strokePaint);

            boldPaint.setColor(switchedToPeer ? pal.textSecondary : accent);
            boldPaint.setTextSize(8f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("От себя", 150f, py + 16f, boldPaint);

            boldPaint.setColor(switchedToPeer ? accent : pal.textPrimary);
            c.drawText("От собеседника", 150f, py + 32f, boldPaint);
        }

        // Composer + Send button
        fillPaint.setColor(pal.inputSurface);
        rect.set(38f, 152f, STAGE_W - 72f, 176f);
        c.drawRoundRect(rect, 12f, 12f, fillPaint);
        textPaint.setColor(pal.textPrimary);
        textPaint.setTextSize(8f);
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Удерживайте кнопку Отправить", 48f, 167f, textPaint);

        float sendX = STAGE_W - 52f;
        float sendY = 164f;
        fillPaint.setColor(accent);
        c.drawCircle(sendX, sendY, 11f, fillPaint);
        path.reset();
        path.moveTo(sendX - 4f, sendY - 4f);
        path.lineTo(sendX + 5f, sendY);
        path.lineTo(sendX - 4f, sendY + 4f);
        path.close();
        fillPaint.setColor(0xFFFFFFFF);
        c.drawPath(path, fillPaint);

        // Long-press hold ring around Send button
        float holdP = clamp01((t - 0.12f) / 0.36f);
        if (t >= 0.12f && t <= 0.60f) {
            drawHoldRing(c, sendX, sendY, holdP, accent);
            drawFingerTap(c, sendX, sendY, 1f, 0f, accent);
        }
    }

    private void drawFakeChatStealth(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Алексей", accent, "был(а) недавно");

        drawBubble(c, pal, 42f, 54f, 158f, 28f, false, accent, "Выглядит 1:1 как Telegram", null, "18:25");
        drawBubble(c, pal, 122f, 90f, 156f, 28f, true, accent, "Чистый экран без плашек", null, "18:26");

        // Discreet ⋮ dropdown menu opening from top-right corner
        float menuT = smoothstep(0.26f, 0.50f, t);
        if (menuT > 0.02f) {
            float my = lerp(42f, 48f, menuT);
            fillPaint.setColor(pal.cardElevated);
            rect.set(148f, my, STAGE_W - 36f, my + 60f);
            c.drawRoundRect(rect, 10f, 10f, fillPaint);
            strokePaint.setColor(withAlpha(accent, 0x66));
            strokePaint.setStrokeWidth(1.1f);
            c.drawRoundRect(rect, 10f, 10f, strokePaint);

            boldPaint.setColor(pal.textPrimary);
            boldPaint.setTextSize(7.6f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("⋮ Доп. инструменты", 158f, my + 16f, boldPaint);
            textPaint.setColor(pal.textSecondary);
            textPaint.setTextSize(7.1f);
            textPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("• Сменить дату / статус", 158f, my + 32f, textPaint);
            c.drawText("• Форматирование (Aa)", 158f, my + 47f, textPaint);
        }

        drawBadgePill(c, 50f, 134f, 220f, 22f, withAlpha(pal.semanticEmerald, 0x22),
                withAlpha(pal.semanticEmerald, 0x55), "Все настройки спрятаны в меню ⋮ и скрепке", pal.semanticEmerald, 7.2f);

        drawFingerTap(c, 268f, 28f, (t > 0.16f && t < 0.32f) ? 1f : 0f,
                clamp01((t - 0.22f) / 0.26f), accent);
    }

    // -------------------------------------------------------------------------
    // Guide 4: Privacy (Невидимка и Анти-удаление)
    // -------------------------------------------------------------------------

    private void drawPrivacyGhost(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float ghostOn = smoothstep(0.20f, 0.42f, t);
        drawPhoneFrame(c, pal, "Режим призрака", accent, ghostOn > 0.5f ? "АКТИВЕН" : "ВЫКЛ");

        drawToggleRow(c, pal, 52f, "Невидимка (Ghost Mode)", "Не читать · Не печатать · Офлайн", ghostOn, accent);

        String[] perks = {"Не читать", "Не печатать", "Скрыть онлайн"};
        for (int i = 0; i < 3; i++) {
            float lit = smoothstep(0.42f + i * 0.12f, 0.58f + i * 0.12f, t);
            float bx = 38f + i * 82f;
            drawBadgePill(c, bx, 96f, 78f, 22f,
                    lerpColor(pal.cardSurface, withAlpha(accent, pal.dark ? 0x2E : 0x18), lit),
                    lit > 0.5f ? withAlpha(accent, 0x66) : pal.borderSubtle,
                    perks[i], lit > 0.5f ? accent : pal.textSecondary, 7.3f);
        }

        drawBadgePill(c, 52f, 134f, 216f, 24f, pal.cardSurface, pal.borderSubtle,
                "Быстрый переключатель в QuickBar сверху", pal.textSecondary, 7.6f);

        drawFingerTap(c, 260f, 67f, (t > 0.18f && t < 0.32f) ? 1f : 0f,
                clamp01((t - 0.20f) / 0.25f), accent);
    }

    private void drawPrivacyAntiDelete(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean saved = t >= 0.42f;
        drawPhoneFrame(c, pal, "Анти-удаление", pal.semanticCrimson, saved ? "СОХРАНЕНО" : "АКТИВНО");

        float shake = (t > 0.30f && t < 0.44f) ? (float) Math.sin(t * 95f) * 3f : 0f;
        drawBubble(c, pal, 42f + shake, 54f, 214f, 44f, false, pal.semanticCrimson,
                "Собеседник удалил это сообщение",
                saved ? "Перехвачено и сохранено локально" : "Попытка удаления…",
                saved ? "[Удалено] 14:12" : "14:12");

        drawToggleRow(c, pal, 112f, "Анти-удаление по чатам", "Вкл/выкл для каналов и групп", 1f, pal.semanticEmerald);

        if (saved) {
            drawBadgePill(c, 68f, 152f, 184f, 20f, withAlpha(pal.semanticCrimson, 0x24),
                    withAlpha(pal.semanticCrimson, 0x66), "Удалённые посты отмечены бейджем", pal.semanticCrimson, 7.5f);
        }
    }

    private void drawPrivacyEditHistory(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "История правок", accent, "2 версии");

        drawBubble(c, pal, 42f, 50f, 232f, 34f, false, accent,
                "Текущая: Встреча в 19:00", "изменено · нажмите для истории", "15:10");

        float reveal = smoothstep(0.32f, 0.56f, t);
        if (reveal > 0.02f) {
            float cy = lerp(128f, 94f, reveal);
            fillPaint.setColor(pal.cardSurface);
            rect.set(42f, cy, STAGE_W - 42f, cy + 56f);
            c.drawRoundRect(rect, 10f, 10f, fillPaint);
            strokePaint.setColor(withAlpha(accent, 0x66));
            strokePaint.setStrokeWidth(1.1f);
            c.drawRoundRect(rect, 10f, 10f, strokePaint);

            drawBadgePill(c, 50f, cy + 7f, 66f, 14f, withAlpha(accent, 0x26), 0, "Оригинал #1", accent, 6.8f);
            textPaint.setColor(pal.textPrimary);
            textPaint.setTextSize(8.2f);
            textPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("Встреча в 17:30 у офиса", 52f, cy + 36f, textPaint);
            textPaint.setColor(pal.textSecondary);
            textPaint.setTextSize(7f);
            c.drawText("Сохраняет текст и заменённые фото", 52f, cy + 48f, textPaint);
        }

        drawFingerTap(c, 224f, 68f, (t > 0.18f && t < 0.30f) ? 1f : 0f,
                clamp01((t - 0.22f) / 0.24f), accent);
    }

    private void drawPrivacyMentions(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float shieldOn = smoothstep(0.24f, 0.44f, t);
        drawPhoneFrame(c, pal, "Защита упоминаний", pal.semanticCyan, shieldOn > 0.5f ? "ТИШИНА" : "ШУМ");

        drawToggleRow(c, pal, 52f, "Анти-реакции и упоминания", "Фильтр по чатам и папкам", shieldOn, pal.semanticCyan);

        // Unwanted badges fading out when shield turns ON
        float fade = 1f - smoothstep(0.42f, 0.72f, t);
        if (fade > 0.04f) {
            int a = Math.round(fade * 255f);
            drawBadgePill(c, 56f, 102f, 92f, 24f, withAlpha(pal.semanticCrimson, Math.round(fade * 52f)),
                    withAlpha(pal.semanticCrimson, Math.round(fade * 130f)), "@mention · 12",
                    withAlpha(pal.semanticCrimson, a), 8.2f);
            drawBadgePill(c, 162f, 102f, 98f, 24f, withAlpha(pal.semanticAmber, Math.round(fade * 52f)),
                    withAlpha(pal.semanticAmber, Math.round(fade * 130f)), "Реакции · 9",
                    withAlpha(pal.semanticAmber, a), 8.2f);
        } else {
            drawBadgePill(c, 64f, 102f, 192f, 24f, withAlpha(pal.semanticEmerald, 0x24),
                    withAlpha(pal.semanticEmerald, 0x66), "Бесполезные пинги скрыты", pal.semanticEmerald, 8.2f);
        }

        drawBadgePill(c, 48f, 142f, 224f, 20f, pal.cardSurface, pal.borderSubtle,
                "Настраивается отдельно для каждого чата (⋮)", pal.textSecondary, 7.4f);

        drawFingerTap(c, 260f, 67f, (t > 0.20f && t < 0.34f) ? 1f : 0f,
                clamp01((t - 0.24f) / 0.24f), pal.semanticCyan);
    }

    // -------------------------------------------------------------------------
    // Guide 5: Local Profile & Gifts
    // -------------------------------------------------------------------------

    private void drawProfileToggle(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float onT = smoothstep(0.22f, 0.44f, t);
        drawPhoneFrame(c, pal, "Профиль и подарки", accent, onT > 0.5f ? "ВКЛ" : "ВЫКЛ");

        drawToggleRow(c, pal, 52f, "Локальное оформление", "Видите только вы · без запросов", onT, accent);
        drawBadgePill(c, 52f, 96f, 216f, 24f, withAlpha(accent, pal.dark ? 0x26 : 0x16),
                withAlpha(accent, 0x55), "Экспорт / Импорт настроек в JSON", accent, 8f);
        drawBadgePill(c, 64f, 132f, 192f, 22f, pal.cardSurface, pal.borderSubtle,
                "Мгновенный возврат при выключении", pal.textSecondary, 7.6f);

        drawFingerTap(c, 260f, 67f, (t > 0.18f && t < 0.32f) ? 1f : 0f,
                clamp01((t - 0.22f) / 0.25f), accent);
    }

    private void drawProfileGifts(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Локальные NFT-подарки", accent, "12 слотов");

        float cx = 160f;
        float cy = 104f;

        // Profile avatar circle in center
        fillPaint.setColor(withAlpha(accent, 0x35));
        c.drawCircle(cx, cy, 24f, fillPaint);
        fillPaint.setColor(accent);
        c.drawCircle(cx, cy - 4f, 7.5f, fillPaint);
        rect2.set(cx - 12f, cy + 5f, cx + 12f, cy + 17f);
        c.drawRoundRect(rect2, 6f, 6f, fillPaint);

        // Orbiting gift badges around avatar
        int[] giftCols = {0xFFF59E0B, 0xFFEC4899, 0xFF38BDF8, 0xFF34D399, 0xFFA855F7, 0xFFEF4444};
        for (int i = 0; i < 6; i++) {
            double ang = (i / 6.0) * Math.PI * 2.0 + t * Math.PI * 2.0 * 0.25;
            float gx = cx + (float) Math.cos(ang) * 64f;
            float gy = cy + (float) Math.sin(ang) * 34f;
            fillPaint.setColor(withAlpha(giftCols[i], pal.dark ? 0x44 : 0x26));
            c.drawCircle(gx, gy, 12f, fillPaint);
            strokePaint.setColor(giftCols[i]);
            strokePaint.setStrokeWidth(1.4f);
            c.drawCircle(gx, gy, 12f, strokePaint);
            boldPaint.setColor(giftCols[i]);
            boldPaint.setTextSize(8.2f);
            boldPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText("#" + (i + 1), gx, gy + 3f, boldPaint);
        }

        drawBadgePill(c, 58f, 152f, 204f, 20f, withAlpha(accent, 0x22), withAlpha(accent, 0x55),
                "Каталог Telegram · Конструктор NFT · Стикеры", accent, 7.3f);
    }

    private void drawProfileBadges(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Бейджи и статусы", accent, "PREMIUM");

        // Profile name card
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 54f, STAGE_W - 42f, 114f);
        c.drawRoundRect(rect, 12f, 12f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 12f, 12f, strokePaint);

        fillPaint.setColor(accent);
        c.drawCircle(72f, 84f, 17f, fillPaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(11f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Ваш Профиль", 98f, 80f, boldPaint);

        // Animated badges next to name
        float b1 = smoothstep(0.12f, 0.30f, t);
        float b2 = smoothstep(0.40f, 0.58f, t);
        drawBadgePill(c, 98f, 88f, 52f, 16f, withAlpha(accent, Math.round(45 * b1 + 10)),
                withAlpha(accent, 0x77), "Prem", accent, 7.2f);
        drawBadgePill(c, 156f, 88f, 56f, 16f, withAlpha(pal.semanticCyan, Math.round(45 * b2 + 10)),
                withAlpha(pal.semanticCyan, 0x77), "Verif", pal.semanticCyan, 7.2f);
        drawBadgePill(c, 218f, 88f, 48f, 16f, withAlpha(pal.semanticEmerald, 0x28),
                withAlpha(pal.semanticEmerald, 0x66), "Lvl 9", pal.semanticEmerald, 7.2f);

        drawBadgePill(c, 50f, 130f, 220f, 22f, pal.cardSurface, pal.borderSubtle,
                "Звезда Premium · Галочка · Эмодзи-статус · Bio", pal.textSecondary, 7.4f);
    }

    private void drawProfileTheme(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        int[] swatches = {0xFF7C3AED, 0xFFE11D48, 0xFF0EA5E9, 0xFFF59E0B};
        int activeIdx = Math.min(3, (int) (t * 4f));
        int curCol = swatches[activeIdx];
        drawPhoneFrame(c, pal, "Цвет шапки профиля", curCol, "HEX / 24");

        // Morphing profile header preview
        fillPaint.setColor(withAlpha(curCol, pal.dark ? 0x66 : 0x3A));
        rect.set(42f, 50f, STAGE_W - 42f, 114f);
        c.drawRoundRect(rect, 12f, 12f, fillPaint);
        strokePaint.setColor(curCol);
        strokePaint.setStrokeWidth(1.4f);
        c.drawRoundRect(rect, 12f, 12f, strokePaint);

        fillPaint.setColor(0xFFFFFFFF);
        c.drawCircle(160f, 78f, 14f, fillPaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(9f);
        boldPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText("Палитра шапки + узор", 160f, 105f, boldPaint);

        // 4 color swatches
        for (int i = 0; i < 4; i++) {
            float sx = 86f + i * 48f;
            float sy = 142f;
            fillPaint.setColor(swatches[i]);
            c.drawCircle(sx, sy, i == activeIdx ? 13f : 10f, fillPaint);
            if (i == activeIdx) {
                strokePaint.setColor(0xFFFFFFFF);
                strokePaint.setStrokeWidth(2.2f);
                c.drawCircle(sx, sy, 15.5f, strokePaint);
            }
        }
        drawFingerTap(c, 86f + activeIdx * 48f, 144f, 0.6f, (t * 4f) % 1f, curCol);
    }

    // -------------------------------------------------------------------------
    // Guide 6: Plugins
    // -------------------------------------------------------------------------

    private void drawPluginsBuiltin(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Плагины Colgram", accent, "5 встроен.");

        drawToggleRow(c, pal, 50f, "Автоответчик", "Отвечает за вас в ЛС и группах", smoothstep(0.15f, 0.35f, t), pal.semanticCyan);
        drawToggleRow(c, pal, 86f, "Ключевые слова", "Уведомления о нужных фразах", smoothstep(0.45f, 0.65f, t), pal.semanticAmber);
        drawToggleRow(c, pal, 122f, "Журнал и .export", "Локальная история и экспорт HTML", 1f, pal.semanticEmerald);

        drawFingerTap(c, 260f, t < 0.42f ? 65f : 101f,
                (t > 0.14f && t < 0.26f) || (t > 0.44f && t < 0.56f) ? 1f : 0f,
                t < 0.42f ? clamp01((t - 0.15f) / 0.24f) : clamp01((t - 0.45f) / 0.24f), accent);
    }

    private void drawPluginsCatalog(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean installed = t >= 0.54f;
        drawPhoneFrame(c, pal, "Каталог расширений", accent, "ОНЛАЙН");

        fillPaint.setColor(pal.cardSurface);
        rect.set(40f, 52f, STAGE_W - 40f, 114f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(installed ? withAlpha(pal.semanticEmerald, 0x77) : withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(9.5f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("translator_pro.py", 52f, 70f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.6f);
        c.drawText("Автоперевод сообщений в 1 тап", 52f, 84f, textPaint);

        drawBadgePill(c, 52f, 92f, 94f, 16f,
                withAlpha(installed ? pal.semanticEmerald : accent, 0x28),
                withAlpha(installed ? pal.semanticEmerald : accent, 0x66),
                installed ? "Установлен" : "Установить",
                installed ? pal.semanticEmerald : accent, 7.6f);

        drawBadgePill(c, 48f, 132f, 224f, 22f, pal.cardSurface, pal.borderSubtle,
                "Офлайн-набор доступен даже без сети", pal.textSecondary, 7.5f);

        if (t >= 0.18f && t <= 0.58f) {
            drawFingerTap(c, 98f, 100f, t < 0.34f ? 1f : 0f, clamp01((t - 0.24f) / 0.28f), accent);
        }
    }

    private void drawPluginsInstall(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Установка .py плагина", accent, "+ ДОБАВИТЬ");

        int hi = Math.min(2, (int) (t * 3f));
        String[] paths = {"Написать код вручную", "Установить по ссылке (.py)", "Выбрать .py / .plugin файл"};
        for (int i = 0; i < 3; i++) {
            float py = 54f + i * 36f;
            boolean sel = i == hi;
            fillPaint.setColor(sel ? withAlpha(accent, pal.dark ? 0x2C : 0x16) : pal.cardSurface);
            rect.set(42f, py, STAGE_W - 42f, py + 28f);
            c.drawRoundRect(rect, 9f, 9f, fillPaint);
            strokePaint.setColor(sel ? withAlpha(accent, 0x77) : pal.borderSubtle);
            strokePaint.setStrokeWidth(1.1f);
            c.drawRoundRect(rect, 9f, 9f, strokePaint);

            boldPaint.setColor(sel ? accent : pal.textPrimary);
            boldPaint.setTextSize(8.6f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(paths[i], 54f, py + 17f, boldPaint);
        }
        drawFingerTap(c, 224f, 68f + hi * 36f, 0.7f, (t * 3f) % 1f, accent);
    }

    private void drawPluginsManage(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Управление плагинами", accent, "ДОЛГ. ТАП");

        drawToggleRow(c, pal, 52f, "my_helper.py (.cmd)", "Удерживайте для меню действий", 1f, accent);

        float sheetT = smoothstep(0.34f, 0.56f, t);
        if (sheetT > 0.02f) {
            float sy = lerp(164f, 98f, sheetT);
            fillPaint.setColor(pal.cardElevated);
            rect.set(52f, sy, STAGE_W - 52f, sy + 68f);
            c.drawRoundRect(rect, 11f, 11f, fillPaint);
            strokePaint.setColor(withAlpha(accent, 0x66));
            strokePaint.setStrokeWidth(1.1f);
            c.drawRoundRect(rect, 11f, 11f, strokePaint);

            boldPaint.setColor(pal.textPrimary);
            boldPaint.setTextSize(8.2f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText("Настройки плагина", 66f, sy + 19f, boldPaint);
            c.drawText("Редактировать код", 66f, sy + 38f, boldPaint);
            boldPaint.setColor(pal.semanticCrimson);
            c.drawText("Удалить плагин", 66f, sy + 57f, boldPaint);
        }

        if (t < 0.52f) {
            drawHoldRing(c, 130f, 67f, clamp01(t / 0.36f), accent);
            drawFingerTap(c, 130f, 67f, 1f, 0f, accent);
        }
    }

    // -------------------------------------------------------------------------
    // Guide 7: News Premium (Новости как в Telegram Premium)
    // -------------------------------------------------------------------------

    private void drawNewsTabs(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean onAdded = t >= 0.48f;
        drawPhoneFrame(c, pal, "Новости Premium", accent, onAdded ? "Добавлены" : "Для Вас");

        // Segmented glass pill ("Для Вас" | "Добавлены")
        fillPaint.setColor(pal.cardSurface);
        rect.set(66f, 48f, STAGE_W - 66f, 70f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(pal.borderSubtle);
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);

        float slide = smoothstep(0.42f, 0.58f, t);
        float pillX = lerp(69f, 160f, slide);
        fillPaint.setColor(withAlpha(accent, pal.dark ? 0x50 : 0x26));
        rect2.set(pillX, 50.5f, pillX + 91f, 67.5f);
        c.drawRoundRect(rect2, 8.5f, 8.5f, fillPaint);

        boldPaint.setTextSize(8.2f);
        boldPaint.setTextAlign(Paint.Align.CENTER);
        boldPaint.setColor(!onAdded ? (pal.dark ? 0xFFFFFFFF : accent) : pal.textSecondary);
        c.drawText("Для Вас", 114f, 62f, boldPaint);
        boldPaint.setColor(onAdded ? (pal.dark ? 0xFFFFFFFF : accent) : pal.textSecondary);
        c.drawText("Добавлены", 205f, 62f, boldPaint);

        // Two compact post rows with right-aligned square thumb
        for (int i = 0; i < 2; i++) {
            float ry = 80f + i * 44f;
            fillPaint.setColor(pal.cardSurface);
            rect.set(42f, ry, STAGE_W - 42f, ry + 38f);
            c.drawRoundRect(rect, 10f, 10f, fillPaint);

            fillPaint.setColor(i == 0 ? accent : pal.semanticCyan);
            c.drawCircle(54f, ry + 11f, 5.5f, fillPaint);
            boldPaint.setColor(pal.textPrimary);
            boldPaint.setTextSize(8.0f);
            boldPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(onAdded ? (i == 0 ? "Избранный канал · 5 мин." : "Новости IT · 1 ч.")
                    : (i == 0 ? "Техно Дайджест · 12 мин." : "Мир и Наука · 2 ч."), 64f, ry + 13.5f, boldPaint);
            textPaint.setColor(pal.textSecondary);
            textPaint.setTextSize(7.2f);
            textPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(i == 0 ? "Мгновенная лента из кэша без ожиданий" : "Свежие посты с превью и закладками", 50f, ry + 28f, textPaint);

            fillPaint.setColor(withAlpha(i == 0 ? accent : pal.semanticCyan, pal.dark ? 0x44 : 0x26));
            rect2.set(STAGE_W - 76f, ry + 5f, STAGE_W - 48f, ry + 33f);
            c.drawRoundRect(rect2, 6f, 6f, fillPaint);
        }

        if (t >= 0.32f && t <= 0.62f) {
            drawFingerTap(c, 205f, 59f, t < 0.46f ? 1f : 0f, clamp01((t - 0.36f) / 0.24f), accent);
        }
    }

    private void drawNewsCompact(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean expanded = t >= 0.50f;
        drawPhoneFrame(c, pal, "Режим отображения", accent, expanded ? "Полный" : "Дайджест");

        float cardH = lerp(42f, 94f, smoothstep(0.44f, 0.62f, t));
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 52f, STAGE_W - 42f, 52f + cardH);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Канал новостей · 20 мин.", 52f, 68f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.4f);
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(expanded ? "Полный текст публикации с картинкой," : "Компактный 3-строчный дайджест", 52f, 82f, textPaint);
        if (expanded) {
            c.drawText("ссылками, реакциями и быстрым переходом.", 52f, 95f, textPaint);
            fillPaint.setColor(withAlpha(accent, pal.dark ? 0x36 : 0x1E));
            rect2.set(52f, 103f, STAGE_W - 52f, 136f);
            c.drawRoundRect(rect2, 8f, 8f, fillPaint);
        } else {
            fillPaint.setColor(withAlpha(accent, pal.dark ? 0x44 : 0x26));
            rect2.set(STAGE_W - 78f, 58f, STAGE_W - 50f, 86f);
            c.drawRoundRect(rect2, 6f, 6f, fillPaint);
        }

        drawBadgePill(c, 58f, 152f, 204f, 18f, withAlpha(accent, pal.dark ? 0x28 : 0x14),
                withAlpha(accent, 0x55), "Кнопка ⤢ в шапке переключает вид в 1 тап", pal.textPrimary, 7.2f);
        if (t >= 0.34f && t <= 0.62f) {
            drawFingerTap(c, STAGE_W - 56f, 34f, t < 0.48f ? 1f : 0f, clamp01((t - 0.38f) / 0.22f), accent);
        }
    }

    private void drawNewsTranslate(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean translated = t >= 0.52f;
        drawPhoneFrame(c, pal, "Перевод публикаций", accent, translated ? "RU ВКЛ" : "EN -> RU");

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 50f, STAGE_W - 42f, 92f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.2f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Global Tech Daily · 15 мин.", 52f, 65f, boldPaint);
        textPaint.setColor(translated ? pal.textPrimary : pal.textSecondary);
        textPaint.setTextSize(7.6f);
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(translated ? "Вышла новая версия с ускоренным обходом" : "New release ships faster bypass engine", 52f, 80f, textPaint);

        // Inline translation prompt banner
        fillPaint.setColor(pal.cardElevated);
        rect.set(42f, 100f, STAGE_W - 42f, 160f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x50));
        strokePaint.setStrokeWidth(1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(7.8f);
        boldPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText("Переводить посты на других языках?", 160f, 119f, boldPaint);

        drawBadgePill(c, 56f, 130f, 102f, 20f, translated ? pal.semanticEmerald : accent,
                0, translated ? "Переведено" : "Переводить", 0xFFFFFFFF, 7.8f);
        drawBadgePill(c, 166f, 130f, 98f, 20f, pal.cardSurface, pal.borderSubtle,
                "Не сейчас", pal.textSecondary, 7.8f);

        if (t >= 0.34f && t <= 0.62f) {
            drawFingerTap(c, 107f, 140f, t < 0.48f ? 1f : 0f, clamp01((t - 0.38f) / 0.22f), accent);
        }
    }

    private void drawNewsFilter(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Фильтры и каналы", accent, "ПОИСК");

        // Search pill
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 50f, STAGE_W - 42f, 70f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.8f);
        textPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Поиск по каналам и тексту…", 52f, 63f, textPaint);

        drawToggleRow(c, pal, 78f, "Добавить канал в «Добавлены»", "Своя подборка лучших каналов", smoothstep(0.18f, 0.38f, t), accent);
        drawToggleRow(c, pal, 114f, "Скрыть шумный канал", "Больше не показывать в ленте", smoothstep(0.50f, 0.70f, t), pal.semanticCrimson);

        drawFingerTap(c, 260f, t < 0.46f ? 93f : 129f,
                (t > 0.16f && t < 0.28f) || (t > 0.48f && t < 0.60f) ? 1f : 0f,
                t < 0.46f ? clamp01((t - 0.18f) / 0.24f) : clamp01((t - 0.50f) / 0.24f), accent);
    }

    // -------------------------------------------------------------------------
    // Guide 8: Anti-Ping, Anti-Reactions & Ad-Blocker
    // -------------------------------------------------------------------------

    private void drawChatsAntiPing(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float on = smoothstep(0.24f, 0.46f, t);
        drawPhoneFrame(c, pal, "Анти-пинг в группах", accent, on > 0.5f ? "ЗАЩИТА" : "@99+");

        drawToggleRow(c, pal, 52f, "Анти-пинг чужаков (100+)", "Глушит спам-упоминания в чатах", on, accent);
        drawToggleRow(c, pal, 88f, "Сворачивать цепочки пингов", "Убирает бейдж @ из списка чатов", smoothstep(0.50f, 0.70f, t), pal.semanticCyan);

        drawBadgePill(c, 48f, 134f, 224f, 22f,
                withAlpha(on > 0.5f ? pal.semanticEmerald : accent, pal.dark ? 0x26 : 0x14),
                withAlpha(on > 0.5f ? pal.semanticEmerald : accent, 0x55),
                on > 0.5f ? "Спам-@упоминания не тревожат" : "Назойливые @теги от незнакомцев",
                pal.textPrimary, 7.6f);
        if (t >= 0.16f && t <= 0.48f) {
            drawFingerTap(c, 260f, 67f, t < 0.30f ? 1f : 0f, clamp01((t - 0.20f) / 0.24f), accent);
        }
    }

    private void drawChatsAntiReactions(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean hidden = t >= 0.48f;
        drawPhoneFrame(c, pal, "Анти-реакции", accent, hidden ? "СКРЫТО" : "ЧАТ/ПАПКА");

        // Bubble with reactions disappearing
        fillPaint.setColor(pal.cardSurface);
        rect.set(46f, 52f, 232f, 90f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.2f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Важное сообщение в группе", 58f, 70f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.4f);
        c.drawText(hidden ? "Чистый вид без мусорных реакций" : "🤡 14   👎 9   💩 23", 58f, 83f, textPaint);

        drawToggleRow(c, pal, 102f, "Скрывать реакции (глобально/папка)", "Или в конкретном чате через (⋮)", smoothstep(0.36f, 0.56f, t), accent);
        if (t >= 0.28f && t <= 0.58f) {
            drawFingerTap(c, 260f, 117f, t < 0.42f ? 1f : 0f, clamp01((t - 0.32f) / 0.22f), accent);
        }
    }

    private void drawChatsAdBlock(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean blocked = t >= 0.46f;
        drawPhoneFrame(c, pal, "Блокировка рекламы", accent, blocked ? "0 РЕКЛАМЫ" : "AD-BLOCK");

        drawToggleRow(c, pal, 50f, "Блокировать рекламу Telegram", "Спонсорские посты и видеореклама", smoothstep(0.28f, 0.48f, t), pal.semanticEmerald);

        float alpha = blocked ? 0.28f : 1f;
        fillPaint.setColor(withAlpha(pal.cardSurface, Math.round(255 * alpha)));
        rect.set(44f, 94f, STAGE_W - 44f, 134f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        strokePaint.setColor(withAlpha(blocked ? pal.semanticEmerald : pal.semanticCrimson, 0x77));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 10f, 10f, strokePaint);

        boldPaint.setColor(blocked ? pal.semanticEmerald : pal.semanticCrimson);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.CENTER);
        c.drawText(blocked ? "Спонсорский пост заблокирован" : "Спонсорское сообщение (Реклама)", 160f, 117f, boldPaint);

        drawBadgePill(c, 58f, 144f, 204f, 18f, pal.cardSurface, pal.borderSubtle,
                "Фильтр работает и в каналах, и в видеоплеере", pal.textSecondary, 7.2f);
    }

    private void drawChatsSelectionAccent(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        selectionAccentSwatches[0] = pal.accentPrimary;
        selectionAccentSwatches[1] = 0xFF7C3AED;
        selectionAccentSwatches[2] = 0xFFE11D48;
        selectionAccentSwatches[3] = 0xFF0891B2;
        int idx = Math.min(3, (int) (t * 4f));
        int curCol = selectionAccentSwatches[idx];
        drawPhoneFrame(c, pal, "Выделение сообщений", curCol, "АКЦЕНТ");

        // Selected message row with clean themed checkmark circle (never legacy green)
        fillPaint.setColor(withAlpha(curCol, pal.dark ? 0x26 : 0x16));
        rect.set(42f, 54f, STAGE_W - 42f, 98f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);

        fillPaint.setColor(curCol);
        c.drawCircle(60f, 76f, 10f, fillPaint);
        strokePaint.setColor(0xFFFFFFFF);
        strokePaint.setStrokeWidth(2f);
        path.reset();
        path.moveTo(55.5f, 76f);
        path.lineTo(59f, 79.5f);
        path.lineTo(65f, 72.5f);
        c.drawPath(path, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Выделено: цвет акцента темы", 78f, 74f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.2f);
        c.drawText("Цвет совпадает с темой", 78f, 87f, textPaint);

        for (int i = 0; i < 4; i++) {
            float sx = 86f + i * 48f;
            fillPaint.setColor(selectionAccentSwatches[i]);
            c.drawCircle(sx, 134f, i == idx ? 12f : 9.5f, fillPaint);
            if (i == idx) {
                strokePaint.setColor(0xFFFFFFFF);
                strokePaint.setStrokeWidth(2f);
                c.drawCircle(sx, 134f, 14.5f, strokePaint);
            }
        }
        drawFingerTap(c, 86f + idx * 48f, 136f, 0.6f, (t * 4f) % 1f, curCol);
    }

    // -------------------------------------------------------------------------
    // Guide 9: Battery, Traffic Saver, Infinite Storage & Backup
    // -------------------------------------------------------------------------

    private void drawBatteryOptimize(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float on = smoothstep(0.20f, 0.42f, t);
        drawPhoneFrame(c, pal, "Батарея и охлаждение", accent, "ЭКОНОМИЯ");

        drawToggleRow(c, pal, 50f, "Чистый режим (без эффектов)", "Убирает лишние анимации и нагрев", on, accent);
        drawToggleRow(c, pal, 86f, "Авто-сон фоновых служб", "0% разряда при выключенном экране", smoothstep(0.46f, 0.66f, t), pal.semanticCyan);

        drawBadgePill(c, 48f, 132f, 224f, 22f,
                withAlpha(accent, pal.dark ? 0x28 : 0x14), withAlpha(accent, 0x55),
                "Энергосбережение снижает нагрузку на CPU", pal.textPrimary, 7.6f);
    }

    private void drawTrafficSaver(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float on = smoothstep(0.24f, 0.48f, t);
        drawPhoneFrame(c, pal, "Экономия трафика", accent, on > 0.5f ? "-70% МБ" : "АВТО");

        drawToggleRow(c, pal, 50f, "Блокировать фоновый предзагруз", "Без лишних историй, GIF и авто-видео", on, accent);

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 94f, STAGE_W - 42f, 152f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Видимые фото и новости — мгновенно", 54f, 113f, boldPaint);
        textPaint.setColor(accent);
        textPaint.setTextSize(8.2f);
        c.drawText(on > 0.5f ? "Сэкономлено трафика: 148 МБ сегодня" : "Включите экономию в разделе «Обход и сеть»", 54f, 132f, textPaint);
    }

    private void drawInfiniteStorage(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float pct = lerp(0.84f, 0.16f, smoothstep(0.28f, 0.72f, t));
        drawPhoneFrame(c, pal, "Бесконечное хранилище", accent, "ОБЛАКО ∞");

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 52f, STAGE_W - 42f, 112f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Локальный кэш на телефоне", 54f, 70f, boldPaint);

        // Animated shrinking local storage bar
        fillPaint.setColor(pal.borderSubtle);
        rect2.set(54f, 79f, STAGE_W - 54f, 90f);
        c.drawRoundRect(rect2, 5.5f, 5.5f, fillPaint);
        fillPaint.setColor(pct > 0.5f ? pal.semanticAmber : accent);
        rect2.set(54f, 79f, 54f + (STAGE_W - 108f) * pct, 90f);
        c.drawRoundRect(rect2, 5.5f, 5.5f, fillPaint);

        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.4f);
        c.drawText(pct < 0.35f ? "Кэш 128 МБ · Все файлы надёжно в облаке" : "Авто-очистка .tmp и выгрузка в облако…", 54f, 104f, textPaint);

        drawBadgePill(c, 52f, 126f, 216f, 24f, withAlpha(accent, pal.dark ? 0x28 : 0x15),
                withAlpha(accent, 0x55), "Тап по файлу мгновенно вернёт его из облака", pal.textPrimary, 7.3f);
    }

    private void drawSettingsBackup(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean done = t >= 0.56f;
        drawPhoneFrame(c, pal, "Бэкап настроек", accent, done ? "СОХРАНЕНО" : "AES-256");

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 54f, STAGE_W - 42f, 116f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(done ? accent : pal.semanticCyan, 0x66));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.8f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("colgram_backup.json", 54f, 74f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.4f);
        c.drawText("Настройки, дизайн, фильтры и сейф аккаунтов", 54f, 89f, textPaint);

        drawBadgePill(c, 54f, 96f, 106f, 15f,
                withAlpha(done ? accent : pal.semanticCyan, 0x2A),
                withAlpha(done ? accent : pal.semanticCyan, 0x66),
                done ? "Бэкап готов" : "Экспорт / Импорт",
                done ? accent : pal.semanticCyan, 7.3f);

        drawBadgePill(c, 48f, 130f, 224f, 22f, pal.cardSurface, pal.borderSubtle,
                "Перенос на новый телефон за 10 секунд", pal.textSecondary, 7.5f);
        if (t >= 0.26f && t <= 0.60f) {
            drawFingerTap(c, 106f, 104f, t < 0.42f ? 1f : 0f, clamp01((t - 0.30f) / 0.24f), accent);
        }
    }

    // -------------------------------------------------------------------------
    // Guide 10: Free Telegram Premium Hub
    // -------------------------------------------------------------------------

    private void drawPremiumOverview(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Colgram Premium", accent, "БЕСПЛАТНО");
        drawToggleRow(c, pal, 48f, "Премиум-стикеры и эмодзи", "Бесплатные паки и реакции в чатах", smoothstep(0.14f, 0.32f, t), accent);
        drawToggleRow(c, pal, 82f, "Мгновенный перевод и STT", "Локальный перевод и расшифровка ГС", smoothstep(0.32f, 0.50f, t), pal.semanticCyan);
        drawToggleRow(c, pal, 116f, "0 рекламы + Ускорение", "Скрытие промо-баннеров и буст загрузок", smoothstep(0.50f, 0.68f, t), pal.semanticEmerald);
        drawBadgePill(c, 52f, 152f, 216f, 20f, withAlpha(accent, pal.dark ? 0x28 : 0x16),
                withAlpha(accent, 0x55), "Все локальные функции открыты без подписки", pal.textPrimary, 7.2f);
    }

    private void drawPremiumEmojis(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean sent = t >= 0.54f;
        drawPhoneFrame(c, pal, "Премиум-эмодзи", accent, sent ? "ГОТОВО" : "FREE");
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 50f, STAGE_W - 42f, 104f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Анимированные паки без замков", 54f, 70f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.4f);
        c.drawText("Вставка в Фейк-чат и реакции в 1 тап", 54f, 84f, textPaint);

        for (int i = 0; i < 4; i++) {
            float bx = 66f + i * 54f;
            float lift = (i == (int) (t * 4f) % 4) ? -3f : 0f;
            fillPaint.setColor(withAlpha(i % 2 == 0 ? accent : pal.semanticAmber, pal.dark ? 0x38 : 0x22));
            c.drawCircle(bx, 130f + lift, 14f, fillPaint);
            strokePaint.setColor(i % 2 == 0 ? accent : pal.semanticAmber);
            strokePaint.setStrokeWidth(1.3f);
            c.drawCircle(bx, 130f + lift, 14f, strokePaint);
            boldPaint.setColor(pal.textPrimary);
            boldPaint.setTextSize(7.4f);
            boldPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText(i % 2 == 0 ? "PRO" : "VIP", bx, 133f + lift, boldPaint);
        }
        drawBadgePill(c, 58f, 152f, 204f, 18f, withAlpha(pal.semanticEmerald, pal.dark ? 0x26 : 0x15),
                withAlpha(pal.semanticEmerald, 0x55), "Бесплатные стикеры и кастом-реакции", pal.semanticEmerald, 7.2f);
    }

    private void drawPremiumTranslate(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean tr = t >= 0.44f;
        drawPhoneFrame(c, pal, "Перевод и ГС в текст", accent, tr ? "ПЕРЕВЕДЕНО" : "1 ТАП");
        drawBadgePill(c, 42f, 48f, STAGE_W - 84f, 22f,
                withAlpha(accent, pal.dark ? 0x2C : 0x18), withAlpha(accent, 0x60),
                tr ? "Перевод всего чата включён" : "Нажмите: Перевести весь чат", accent, 7.6f);

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 78f, STAGE_W - 42f, 126f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.2f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(tr ? "Привет! Обновление уже доступно." : "Hello! The update is live now.", 54f, 97f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.2f);
        c.drawText(tr ? "Переведено локально · Без лимитов" : "Оригинал · Английский", 54f, 112f, textPaint);

        drawBadgePill(c, 46f, 136f, STAGE_W - 92f, 24f, pal.cardSurface, pal.borderSubtle,
                "Голосовое 0:18 -> «Расшифровка в текст готова»", pal.textPrimary, 7.2f);
    }

    private void drawPremiumAdBlockSpeed(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float speed = smoothstep(0.15f, 0.85f, t);
        drawPhoneFrame(c, pal, "Скорость и Анти-реклама", accent, "4 ПОТОКА");
        drawToggleRow(c, pal, 48f, "Ускорение загрузок", "Параллельные потоки для фото и видео", smoothstep(0.15f, 0.35f, t), pal.semanticEmerald);
        drawToggleRow(c, pal, 82f, "Скрыть баннеры Premium", "Никаких навязчивых предложений покупки", smoothstep(0.35f, 0.55f, t), accent);

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 120f, STAGE_W - 42f, 162f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(7.8f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Загрузка файла · " + Math.round(speed * 100) + "%", 52f, 136f, boldPaint);
        fillPaint.setColor(pal.borderSubtle);
        rect2.set(52f, 144f, STAGE_W - 52f, 152f);
        c.drawRoundRect(rect2, 4f, 4f, fillPaint);
        fillPaint.setColor(pal.semanticEmerald);
        rect2.set(52f, 144f, 52f + (STAGE_W - 104f) * speed, 152f);
        c.drawRoundRect(rect2, 4f, 4f, fillPaint);
    }

    // -------------------------------------------------------------------------
    // Guide 11: Versions & 4-Stream OTA Updates
    // -------------------------------------------------------------------------

    private void drawUpdatesVersions(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean verified = t >= 0.58f;
        drawPhoneFrame(c, pal, "Версии Colgram", accent, verified ? "SHA-256 OK" : "OTA");
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 50f, STAGE_W - 42f, 108f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x60));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.6f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Colgram Release · Новая сборка", 54f, 70f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.4f);
        c.drawText("Проверка подписи SHA-256 и прямая установка", 54f, 84f, textPaint);
        drawBadgePill(c, 54f, 90f, 112f, 14f, withAlpha(accent, 0x28), withAlpha(accent, 0x60),
                verified ? "Проверено SHA-256" : "Скачать и установить", accent, 7.1f);

        drawBadgePill(c, 48f, 124f, 224f, 24f, pal.cardSurface, pal.borderSubtle,
                "Данные аккаунтов сохраняются при обновлении", pal.textSecondary, 7.3f);
    }

    private void drawUpdatesFlavors(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        boolean kolitiPick = t >= 0.50f;
        drawPhoneFrame(c, pal, "Выбор редакции", accent, kolitiPick ? "KOLITI AI" : "ОСНОВНАЯ");
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 52f, STAGE_W - 42f, 96f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(kolitiPick ? pal.borderSubtle : accent, 0x88));
        strokePaint.setStrokeWidth(kolitiPick ? 1f : 1.6f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Основная сборка (лёгкая)", 54f, 70f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.2f);
        c.drawText("Обход, анти-удаление, новости, без локального ИИ", 54f, 84f, textPaint);

        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 106f, STAGE_W - 42f, 152f);
        c.drawRoundRect(rect, 11f, 11f, fillPaint);
        strokePaint.setColor(withAlpha(kolitiPick ? pal.semanticAmber : pal.borderSubtle, 0x88));
        strokePaint.setStrokeWidth(kolitiPick ? 1.6f : 1f);
        c.drawRoundRect(rect, 11f, 11f, strokePaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        c.drawText("Koliti AI Edition (с ассистентом)", 54f, 124f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.2f);
        c.drawText("Полный Colgram + умный ИИ-помощник Колити", 54f, 138f, textPaint);
    }

    private void drawUpdatesParallel(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float pct = smoothstep(0.08f, 0.90f, t);
        drawPhoneFrame(c, pal, "4-поточная загрузка", accent, Math.round(pct * 100) + "%");
        fillPaint.setColor(pal.cardSurface);
        rect.set(42f, 52f, STAGE_W - 42f, 146f);
        c.drawRoundRect(rect, 12f, 12f, fillPaint);
        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.4f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("4 параллельных потока · 8.4 МБ/с", 54f, 72f, boldPaint);
        for (int i = 0; i < 4; i++) {
            float y = 82f + i * 13f;
            float lanePct = clamp01(pct * (1.06f - i * 0.05f));
            fillPaint.setColor(pal.borderSubtle);
            rect2.set(54f, y, STAGE_W - 54f, y + 6f);
            c.drawRoundRect(rect2, 3f, 3f, fillPaint);
            fillPaint.setColor(i % 2 == 0 ? accent : pal.semanticCyan);
            rect2.set(54f, y, 54f + (STAGE_W - 108f) * lanePct, y + 6f);
            c.drawRoundRect(rect2, 3f, 3f, fillPaint);
        }
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.2f);
        c.drawText("Осталось ~4 сек · Можно свернуть и вернуться", 54f, 139f, textPaint);
    }

    private void drawUpdatesAuto(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Автообновление", accent, "АВТО");
        drawToggleRow(c, pal, 50f, "Автопроверка обновлений", "Уведомит при выходе нового релиза", smoothstep(0.18f, 0.42f, t), accent);
        drawBadgePill(c, 42f, 96f, STAGE_W - 84f, 24f, pal.cardSurface, pal.borderSubtle,
                "База DrKLO/Telegram отслеживается автоматически", pal.textPrimary, 7.2f);
        drawBadgePill(c, 58f, 132f, 204f, 22f, withAlpha(accent, pal.dark ? 0x26 : 0x15),
                withAlpha(accent, 0x55), "Кнопка ↻ в шапке проверяет релизы сразу", accent, 7.3f);
    }

    // -------------------------------------------------------------------------
    // Guide 12: Design Studio, Selection Circle, Bottom Bar & Clean Mode
    // -------------------------------------------------------------------------

    private void drawDesignStudio(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        selectionAccentSwatches[0] = 0xFFE53935;
        selectionAccentSwatches[1] = 0xFF8B5CF6;
        selectionAccentSwatches[2] = 0xFF10B981;
        selectionAccentSwatches[3] = 0xFFF59E0B;
        int idx = Math.min(3, (int) (t * 4f));
        int curAccent = selectionAccentSwatches[idx];

        drawPhoneFrame(c, pal, "Студия дизайна", curAccent, "LIVE");
        drawBubble(c, pal, 42f, 52f, 148f, 26f, false, curAccent, "Пример входящего текста", null, "12:01");
        drawBubble(c, pal, 128f, 84f, 150f, 26f, true, curAccent, "Ваш акцент и скругление", null, "12:02");

        // Swatch strip
        for (int i = 0; i < 4; i++) {
            float sx = 76f + i * 56f;
            float sy = 132f;
            fillPaint.setColor(selectionAccentSwatches[i]);
            c.drawCircle(sx, sy, i == idx ? 11.5f : 8.5f, fillPaint);
            if (i == idx) {
                strokePaint.setColor(0xFFFFFFFF);
                strokePaint.setStrokeWidth(1.8f);
                c.drawCircle(sx, sy, 14f, strokePaint);
            }
        }
        drawBadgePill(c, 64f, 154f, 192f, 20f, withAlpha(curAccent, pal.dark ? 0x28 : 0x16),
                withAlpha(curAccent, 0x55), "Мгновенный предпросмотр без перезапуска", curAccent, 7.1f);
    }

    private void drawDesignSelection(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        selectionAccentSwatches[0] = 0xFFE53935;
        selectionAccentSwatches[1] = 0xFF8B5CF6;
        selectionAccentSwatches[2] = 0xFF0EA5E9;
        selectionAccentSwatches[3] = 0xFF10B981;
        int idx = Math.min(3, (int) (t * 4f));
        int circleCol = selectionAccentSwatches[idx];

        drawPhoneFrame(c, pal, "Кружок выделения", circleCol, "АКЦЕНТ");
        // Highlighted message row with themed selection circle
        fillPaint.setColor(withAlpha(circleCol, pal.dark ? 0x24 : 0x14));
        rect.set(38f, 52f, STAGE_W - 38f, 94f);
        c.drawRoundRect(rect, 10f, 10f, fillPaint);

        fillPaint.setColor(circleCol);
        c.drawCircle(56f, 73f, 9.5f, fillPaint);
        strokePaint.setColor(0xFFFFFFFF);
        strokePaint.setStrokeWidth(1.8f);
        c.drawLine(52.5f, 73f, 55.2f, 76f, strokePaint);
        c.drawLine(55.2f, 76f, 60.2f, 70f, strokePaint);

        boldPaint.setColor(pal.textPrimary);
        boldPaint.setTextSize(8.2f);
        boldPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("Выбрано 1 сообщение", 74f, 69f, boldPaint);
        textPaint.setColor(pal.textSecondary);
        textPaint.setTextSize(7.2f);
        c.drawText("Кружок повторяет цвет вашей темы", 74f, 83f, textPaint);

        for (int i = 0; i < 4; i++) {
            float sx = 82f + i * 52f;
            fillPaint.setColor(selectionAccentSwatches[i]);
            c.drawCircle(sx, 124f, i == idx ? 10.5f : 8f, fillPaint);
        }
        drawBadgePill(c, 58f, 148f, 204f, 22f, pal.cardSurface, pal.borderSubtle,
                "Режим: Акцент темы или свой HEX-цвет", pal.textPrimary, 7.3f);
    }

    private void drawDesignBottomBar(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        drawPhoneFrame(c, pal, "Нижняя панель", accent, "ВКЛАДКИ");
        drawToggleRow(c, pal, 50f, "Вкладка «Новости»", "Быстрый переход к ленте каналов", 1f, accent);
        drawToggleRow(c, pal, 86f, "Компактная капсула", "Плавное переключение разделов", smoothstep(0.24f, 0.48f, t), pal.semanticCyan);

        // Animated floating glass bottom bar mockup
        fillPaint.setColor(pal.cardElevated);
        rect.set(44f, 132f, STAGE_W - 44f, 166f);
        c.drawRoundRect(rect, 17f, 17f, fillPaint);
        strokePaint.setColor(withAlpha(accent, 0x55));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(rect, 17f, 17f, strokePaint);

        int activeTab = (int) (t * 4f) % 4;
        String[] tabs = {"Чаты", "Новости", "Контакты", "Меню"};
        float slotW = (STAGE_W - 96f) / 4f;
        float pillX = 48f + activeTab * slotW;
        fillPaint.setColor(withAlpha(accent, pal.dark ? 0x34 : 0x1E));
        rect2.set(pillX + 2f, 136f, pillX + slotW - 2f, 162f);
        c.drawRoundRect(rect2, 13f, 13f, fillPaint);

        boldPaint.setTextSize(7.2f);
        boldPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < 4; i++) {
            boldPaint.setColor(i == activeTab ? accent : pal.textSecondary);
            c.drawText(tabs[i], 48f + (i + 0.5f) * slotW, 152f, boldPaint);
        }
    }

    private void drawDesignCleanMode(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float cleanOn = smoothstep(0.22f, 0.46f, t);
        drawPhoneFrame(c, pal, "Эффекты меню", accent, cleanOn > 0.5f ? "ЧИСТЫЙ" : "ПОЛНЫЙ");
        drawToggleRow(c, pal, 50f, "Чистый режим Telegram", "Минимум блюра · 120 FPS · холоднее батарея", cleanOn, pal.semanticEmerald);
        drawBadgePill(c, 42f, 94f, 114f, 26f, pal.cardSurface, pal.borderSubtle,
                "Плавные списки", pal.textPrimary, 7.6f);
        drawBadgePill(c, 164f, 94f, 114f, 26f, withAlpha(pal.semanticEmerald, pal.dark ? 0x28 : 0x16),
                withAlpha(pal.semanticEmerald, 0x55), "Экономия заряда", pal.semanticEmerald, 7.6f);
        drawBadgePill(c, 52f, 136f, 216f, 22f, pal.cardSurface, pal.borderSubtle,
                "Сбалансированные переходы без лишнего нагрева", pal.textSecondary, 7.2f);
    }

    // -------------------------------------------------------------------------
    // Animated REAL Professor Koliti Mascot (koliti_avatar + Cap + Pointer Stick)
    // -------------------------------------------------------------------------

    private void resolvePointerTarget(int id, float t, float[] outXY) {
        switch (id) {
            case SCENE_COLEMAILER_FOLDERS:
                outXY[0] = 236f; outXY[1] = t < 0.5f ? 66f : 102f; break;
            case SCENE_COLEMAILER_TEMPLATE:
                outXY[0] = 165f; outXY[1] = 88f; break;
            case SCENE_COLEMAILER_BANG:
                outXY[0] = 185f; outXY[1] = 136f; break;
            case SCENE_COLEMAILER_RUN:
                outXY[0] = 238f; outXY[1] = 70f; break;
            case SCENE_VPN_LOCAL:
                outXY[0] = 170f; outXY[1] = 84f; break;
            case SCENE_VPN_SYSTEM:
                outXY[0] = 248f; outXY[1] = 68f; break;
            case SCENE_VPN_SUBS:
                outXY[0] = 170f; outXY[1] = 104f; break;
            case SCENE_VPN_ROUTING:
                outXY[0] = 188f; outXY[1] = 112f; break;
            case SCENE_FAKECHAT_CREATE:
                outXY[0] = 165f; outXY[1] = 94f; break;
            case SCENE_FAKECHAT_SWIPE:
                outXY[0] = 152f; outXY[1] = 88f; break;
            case SCENE_FAKECHAT_HOLD_SEND:
                outXY[0] = 258f; outXY[1] = 152f; break;
            case SCENE_FAKECHAT_STEALTH:
                outXY[0] = 244f; outXY[1] = 68f; break;
            case SCENE_PRIVACY_GHOST:
                outXY[0] = 248f; outXY[1] = 68f; break;
            case SCENE_PRIVACY_ANTIDELETE:
                outXY[0] = 175f; outXY[1] = 92f; break;
            case SCENE_PRIVACY_EDIT_HISTORY:
                outXY[0] = 165f; outXY[1] = 98f; break;
            case SCENE_PRIVACY_MENTIONS:
                outXY[0] = 248f; outXY[1] = 112f; break;
            case SCENE_PROFILE_TOGGLE:
                outXY[0] = 248f; outXY[1] = 68f; break;
            case SCENE_PROFILE_GIFTS:
                outXY[0] = 160f; outXY[1] = 84f; break;
            case SCENE_PROFILE_BADGES:
                outXY[0] = 170f; outXY[1] = 82f; break;
            case SCENE_PROFILE_THEME:
                outXY[0] = 160f; outXY[1] = 132f; break;
            case SCENE_PLUGINS_BUILTIN:
                outXY[0] = 248f; outXY[1] = 68f; break;
            case SCENE_PLUGINS_CATALOG:
                outXY[0] = 180f; outXY[1] = 98f; break;
            case SCENE_PLUGINS_INSTALL:
                outXY[0] = 266f; outXY[1] = 28f; break;
            case SCENE_PLUGINS_MANAGE:
                outXY[0] = 170f; outXY[1] = 92f; break;
            case SCENE_NEWS_TABS:
                outXY[0] = t < 0.5f ? 124f : 196f; outXY[1] = 64f; break;
            case SCENE_NEWS_COMPACT:
                outXY[0] = 258f; outXY[1] = 28f; break;
            case SCENE_NEWS_TRANSLATE:
                outXY[0] = 170f; outXY[1] = 70f; break;
            case SCENE_NEWS_FILTER:
                outXY[0] = 248f; outXY[1] = 92f; break;
            case SCENE_CHATS_ANTIPING:
                outXY[0] = 248f; outXY[1] = 68f; break;
            case SCENE_CHATS_ANTIREACTIONS:
                outXY[0] = 248f; outXY[1] = 116f; break;
            case SCENE_CHATS_ADBLOCK:
                outXY[0] = 248f; outXY[1] = 66f; break;
            case SCENE_CHATS_SELECTION_ACCENT:
                outXY[0] = 86f + Math.min(3, (int) (t * 4f)) * 48f; outXY[1] = 134f; break;
            case SCENE_BATTERY_OPTIMIZE:
                outXY[0] = 248f; outXY[1] = 66f; break;
            case SCENE_TRAFFIC_SAVER:
                outXY[0] = 248f; outXY[1] = 66f; break;
            case SCENE_INFINITE_STORAGE:
                outXY[0] = 160f; outXY[1] = 86f; break;
            case SCENE_SETTINGS_BACKUP:
                outXY[0] = 112f; outXY[1] = 104f; break;
            case SCENE_PREMIUM_OVERVIEW:
                outXY[0] = 248f; outXY[1] = t < 0.5f ? 62f : 96f; break;
            case SCENE_PREMIUM_EMOJIS:
                outXY[0] = 66f + ((int) (t * 4f) % 4) * 54f; outXY[1] = 130f; break;
            case SCENE_PREMIUM_TRANSLATE:
                outXY[0] = 160f; outXY[1] = 59f; break;
            case SCENE_PREMIUM_ADBLOCK_SPEED:
                outXY[0] = 248f; outXY[1] = 62f; break;
            case SCENE_UPDATES_VERSIONS:
                outXY[0] = 112f; outXY[1] = 97f; break;
            case SCENE_UPDATES_FLAVORS:
                outXY[0] = 160f; outXY[1] = t < 0.5f ? 74f : 128f; break;
            case SCENE_UPDATES_PARALLEL:
                outXY[0] = 165f; outXY[1] = 100f; break;
            case SCENE_UPDATES_AUTO:
                outXY[0] = 248f; outXY[1] = 64f; break;
            case SCENE_DESIGN_STUDIO:
                outXY[0] = 76f + Math.min(3, (int) (t * 4f)) * 56f; outXY[1] = 132f; break;
            case SCENE_DESIGN_SELECTION:
                outXY[0] = 56f; outXY[1] = 73f; break;
            case SCENE_DESIGN_BOTTOMBAR:
                outXY[0] = 76f + ((int) (t * 4f) % 4) * 56f; outXY[1] = 148f; break;
            case SCENE_DESIGN_CLEAN_MODE:
            default:
                outXY[0] = 248f; outXY[1] = 64f; break;
        }
    }

    private String resolveActiveSpeechText() {
        if (speechText != null && !speechText.isEmpty()) {
            return speechText;
        }
        return defaultSpeechForScene(sceneId);
    }

    private static String defaultSpeechForScene(int id) {
        if (id >= 100 && id < 200) return "Настройте папки, шаблон и паузу в один клик.";
        if (id >= 200 && id < 300) return "Обход DPI работает сразу, а VPN — для всех приложений.";
        if (id >= 300 && id < 400) return "Локальный чат выглядит один в один как Telegram.";
        if (id >= 400 && id < 500) return "Включите невидимку и сохраняйте удалённые сообщения.";
        if (id >= 500 && id < 600) return "Соберите локальный профиль с подарками и значками.";
        if (id >= 600 && id < 700) return "Подключайте встроенные модули или свой .py плагин.";
        if (id >= 700 && id < 800) return "Лента «Для Вас» и «Добавлены» с переводом постов.";
        if (id >= 800 && id < 900) return "Скройте спам-упоминания, рекламу и лишние реакции.";
        if (id >= 900 && id < 1000) return "Контроль кэша, расхода батареи и резервная копия.";
        if (id >= 1000 && id < 1100) return "Локальные возможности Premium в одном разделе.";
        if (id >= 1100 && id < 1200) return "Загрузка сборок в 4 потока с проверкой SHA-256.";
        return "Настройте цвета, нижнюю панель и плавность меню.";
    }

    /**
     * Shared REAL Professor Koliti renderer used by BOTH ColgramGuideStageView AND ColgramSpotlightOverlay.
     * Draws the authentic R.drawable.koliti_avatar bitmap (circular clipped, subtle halo,
     * cherry/gold rim) with an animated mortarboard graduation cap, swinging golden tassel, and
     * a realistic tapered mahogany-handle / brass-ferrule / honey-beech teacher pointer stick.
     *
     * Strictly zero allocations per frame (all Paint/RectF/Path arguments are pre-allocated by caller).
     */
    static void drawRealProfessorKoliti(
            Canvas c,
            Context ctx,
            ColgramAeroStyler.Palette pal,
            int accent,
            float cx,
            float cy,
            float radius,
            float phase,
            float targetX,
            float targetY,
            boolean hasTarget,
            boolean talking,
            Paint fillPaint,
            Paint strokePaint,
            Paint bitmapPaint,
            RectF tmpRect,
            Path capPath,
            Path tasselPath
    ) {
        if (c == null || radius <= 1f) return;
        float r = radius;
        float bob = (float) Math.sin(phase * Math.PI * 4.0) * (r * 0.065f);
        float drawCy = cy + bob;
        float talkPulse = talking ? (1f + 0.024f * Math.abs((float) Math.sin(phase * Math.PI * 10.0))) : 1f;
        float headR = r * talkPulse;
        float rockDeg = (float) Math.sin(phase * Math.PI * 2.0) * 2.4f;
        boolean dark = pal == null || pal.dark;

        // 1. Subtle calm halo behind REAL Koliti (no neon glow)
        float breath = 0.5f + 0.5f * (float) Math.sin(phase * Math.PI * 4.0);
        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(withAlpha(0xFFFFA000, dark ? 0x1E : 0x14));
        c.drawCircle(cx, drawCy, headR * (1.16f + 0.03f * breath), fillPaint);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
        strokePaint.setColor(withAlpha(accent, dark ? 0x5C : 0x42));
        strokePaint.setStrokeWidth(Math.max(1.0f, r * 0.05f));
        c.drawCircle(cx, drawCy, headR * (1.10f + 0.025f * breath), strokePaint);

        // 2. Circular clipped REAL R.drawable.koliti_avatar + mortarboard cap (gentle head rock)
        int headSave = c.save();
        c.rotate(rockDeg, cx, drawCy);

        // Deep dark-cherry backing disc so transparent PNG edges stay crisp on any surface
        fillPaint.setColor(0xFF4A0000);
        c.drawCircle(cx, drawCy, headR, fillPaint);

        int clipSave = c.save();
        capPath.reset();
        capPath.addCircle(cx, drawCy, headR, Path.Direction.CW);
        c.clipPath(capPath);

        Bitmap realBmp = getCachedRealKolitiBitmap();
        if (realBmp != null && !realBmp.isRecycled()) {
            bitmapPaint.setAlpha(255);
            bitmapPaint.setColorFilter(null);
            tmpRect.set(cx - headR, drawCy - headR, cx + headR, drawCy + headR);
            c.drawBitmap(realBmp, null, tmpRect, bitmapPaint);
        } else {
            // Headless fallback only if bitmap unavailable: authentic golden-amber smiley + toothy grin
            fillPaint.setColor(0xFFFFB800);
            c.drawCircle(cx, drawCy, headR * 0.92f, fillPaint);
            fillPaint.setColor(0xFFFF8C00);
            tmpRect.set(cx - headR * 0.88f, drawCy + headR * 0.08f, cx + headR * 0.88f, drawCy + headR * 0.92f);
            c.drawArc(tmpRect, 0f, 180f, false, fillPaint);
            // Glossy top-left highlight
            fillPaint.setColor(0x66FFF4CC);
            tmpRect.set(cx - headR * 0.64f, drawCy - headR * 0.68f, cx - headR * 0.08f, drawCy - headR * 0.24f);
            c.drawOval(tmpRect, fillPaint);
            // Tilted black vertical oval eyes
            fillPaint.setColor(0xFF141010);
            tmpRect.set(cx - headR * 0.36f, drawCy - headR * 0.42f, cx - headR * 0.14f, drawCy - headR * 0.04f);
            c.drawOval(tmpRect, fillPaint);
            tmpRect.set(cx + headR * 0.14f, drawCy - headR * 0.42f, cx + headR * 0.36f, drawCy - headR * 0.04f);
            c.drawOval(tmpRect, fillPaint);
            // Wide gleaming ivory toothy grin
            fillPaint.setColor(0xFF4A0000);
            tmpRect.set(cx - headR * 0.60f, drawCy + headR * 0.02f, cx + headR * 0.60f, drawCy + headR * 0.64f);
            c.drawArc(tmpRect, 0f, 180f, true, fillPaint);
            fillPaint.setColor(0xFFFFF8E8);
            tmpRect.set(cx - headR * 0.54f, drawCy + headR * 0.06f, cx + headR * 0.54f, drawCy + headR * 0.56f);
            c.drawArc(tmpRect, 0f, 180f, true, fillPaint);
            strokePaint.setColor(0xFF8C5200);
            strokePaint.setStrokeWidth(Math.max(0.8f, r * 0.035f));
            c.drawLine(cx - headR * 0.48f, drawCy + headR * 0.30f, cx + headR * 0.48f, drawCy + headR * 0.30f, strokePaint);
        }
        c.restoreToCount(clipSave);

        // Crisp dark-cherry outer rim + gleaming gold inner ring
        strokePaint.setColor(0xFF4A0000);
        strokePaint.setStrokeWidth(Math.max(1.4f, r * 0.085f));
        c.drawCircle(cx, drawCy, headR, strokePaint);
        strokePaint.setColor(0xFFF5B72F);
        strokePaint.setStrokeWidth(Math.max(1.0f, r * 0.055f));
        c.drawCircle(cx, drawCy, headR * 0.96f, strokePaint);

        // 3. Academic Mortarboard Graduation Cap (шапка-конфедератка) + swinging golden tassel
        float capBaseY = drawCy - headR * 0.76f;
        fillPaint.setColor(0xFF232834);
        tmpRect.set(cx - headR * 0.64f, capBaseY - headR * 0.16f, cx + headR * 0.64f, capBaseY + headR * 0.16f);
        c.drawRoundRect(tmpRect, headR * 0.14f, headR * 0.14f, fillPaint);

        strokePaint.setColor(0xFFF5B72F);
        strokePaint.setStrokeWidth(Math.max(0.9f, r * 0.045f));
        c.drawLine(cx - headR * 0.58f, capBaseY + headR * 0.12f, cx + headR * 0.58f, capBaseY + headR * 0.12f, strokePaint);

        float tilt = (float) Math.sin(phase * Math.PI * 4.0) * (headR * 0.055f);
        capPath.reset();
        capPath.moveTo(cx, capBaseY - headR * 0.64f + tilt);
        capPath.lineTo(cx + headR * 1.12f, capBaseY - headR * 0.28f - tilt);
        capPath.lineTo(cx, capBaseY + headR * 0.05f - tilt);
        capPath.lineTo(cx - headR * 1.12f, capBaseY - headR * 0.28f + tilt);
        capPath.close();
        fillPaint.setColor(0xFF262D3B);
        c.drawPath(capPath, fillPaint);
        strokePaint.setColor(withAlpha(0xFFFFFFFF, 0x48));
        strokePaint.setStrokeWidth(Math.max(0.8f, r * 0.045f));
        c.drawPath(capPath, strokePaint);

        // Golden center stud + animated swinging golden tassel
        float studY = capBaseY - headR * 0.30f;
        fillPaint.setColor(0xFFF5B72F);
        c.drawCircle(cx, studY, Math.max(1.5f, headR * 0.095f), fillPaint);

        float tasselSwing = (float) Math.sin(phase * Math.PI * 4.0 - 0.65f) * (headR * 0.18f);
        float tAnchorX = cx - headR * 0.96f;
        float tAnchorY = capBaseY - headR * 0.26f + tilt;
        float tEndX = tAnchorX - headR * 0.08f + tasselSwing;
        float tEndY = tAnchorY + headR * 0.72f;
        tasselPath.reset();
        tasselPath.moveTo(cx, studY);
        tasselPath.lineTo(tAnchorX, tAnchorY);
        tasselPath.quadTo(tAnchorX - headR * 0.12f + tasselSwing * 0.45f, tAnchorY + headR * 0.38f, tEndX, tEndY);
        strokePaint.setColor(0xFFF5B72F);
        strokePaint.setStrokeWidth(Math.max(1.2f, r * 0.07f));
        c.drawPath(tasselPath, strokePaint);
        fillPaint.setColor(0xFFF5B72F);
        c.drawCircle(tEndX, tEndY + headR * 0.08f, Math.max(1.8f, headR * 0.12f), fillPaint);

        c.restoreToCount(headSave);

        // 4. Realistic Tapered Wooden Teacher Pointer (Mahogany Handle -> Brass Ferrule -> Beech Shaft -> Ebony Tip)
        if (hasTarget) {
            float sideSign = targetX >= cx ? 1f : -1f;
            float handYBias = targetY >= drawCy ? 0.36f : 0.26f;
            float wristSway = (float) Math.sin(phase * Math.PI * 4.0 + 0.4f) * (r * 0.035f);
            float handX = cx + sideSign * (headR * 0.84f);
            float handY = drawCy + (headR * handYBias) + wristSway;

            float dx = targetX - handX;
            float dy = targetY - handY;
            float dist = (float) Math.hypot(dx, dy);
            if (dist > headR * 0.55f) {
                float ux = dx / dist;
                float uy = dy / dist;
                // Perpendicular unit vector oriented toward the sunlit upper side
                float nx = -uy;
                float ny = ux;
                if (ny > 0f) {
                    nx = -nx;
                    ny = -ny;
                }

                float tapSwing = 0.5f + 0.5f * (float) Math.sin(phase * Math.PI * 4.0);
                float stopGap = Math.min(dist * 0.14f, Math.max(1.8f, r * 0.085f))
                        + (1f - tapSwing) * Math.max(1.5f, r * 0.075f);
                float stickLen = Math.max(r * 0.48f, dist - stopGap);
                float tipX = handX + ux * stickLen;
                float tipY = handY + uy * stickLen;

                // Segment station distances from handX,handY along (ux, uy)
                float buttBack = Math.min(r * 0.34f, stickLen * 0.24f);
                float gripFront = Math.min(r * 0.22f, stickLen * 0.17f);
                float ferruleLen = Math.min(r * 0.14f, stickLen * 0.11f);
                float tipCapLen = Math.min(r * 0.11f, stickLen * 0.09f);

                float sButt = -buttBack;
                float sGripMid = -buttBack * 0.30f;
                float sHandleEnd = gripFront;
                float sFerruleEnd = sHandleEnd + ferruleLen;
                float sTipNeck = Math.max(sFerruleEnd + r * 0.10f, stickLen - tipCapLen);

                // Tapered half-widths for ergonomic turned handle, collar, shaft, and slender tip
                float wButt = Math.max(1.5f, r * 0.070f);
                float wGrip = Math.max(1.9f, r * 0.088f);
                float wHandleEnd = Math.max(1.5f, r * 0.070f);
                float wFerrule = Math.max(1.6f, r * 0.076f);
                float wShaftStart = Math.max(1.25f, r * 0.060f);
                float wShaftEnd = Math.max(0.45f, r * 0.022f);
                float tipCapR = Math.max(0.95f, r * 0.048f);

                // Soft directional drop shadow underneath entire tapered pointer
                float shX = Math.max(0.9f, r * 0.045f);
                float shY = Math.max(1.5f, r * 0.075f);
                capPath.reset();
                capPath.moveTo(handX + ux * sButt + nx * wButt + shX, handY + uy * sButt + ny * wButt + shY);
                capPath.lineTo(handX + ux * sGripMid + nx * wGrip + shX, handY + uy * sGripMid + ny * wGrip + shY);
                capPath.lineTo(handX + ux * sHandleEnd + nx * wFerrule + shX, handY + uy * sHandleEnd + ny * wFerrule + shY);
                capPath.lineTo(handX + ux * sFerruleEnd + nx * wShaftStart + shX, handY + uy * sFerruleEnd + ny * wShaftStart + shY);
                capPath.lineTo(tipX + nx * wShaftEnd + shX, tipY + ny * wShaftEnd + shY);
                capPath.lineTo(tipX - nx * wShaftEnd + shX, tipY - ny * wShaftEnd + shY);
                capPath.lineTo(handX + ux * sFerruleEnd - nx * wShaftStart + shX, handY + uy * sFerruleEnd - ny * wShaftStart + shY);
                capPath.lineTo(handX + ux * sHandleEnd - nx * wFerrule + shX, handY + uy * sHandleEnd - ny * wFerrule + shY);
                capPath.lineTo(handX + ux * sGripMid - nx * wGrip + shX, handY + uy * sGripMid - ny * wGrip + shY);
                capPath.lineTo(handX + ux * sButt - nx * wButt + shX, handY + uy * sButt - ny * wButt + shY);
                capPath.close();
                fillPaint.setColor(0x36000000);
                c.drawPath(capPath, fillPaint);

                // A. Turned Dark-Walnut / Mahogany Ergonomic Grip Handle
                float buttX = handX + ux * sButt;
                float buttY = handY + uy * sButt;
                capPath.reset();
                capPath.moveTo(buttX + nx * wButt, buttY + ny * wButt);
                capPath.lineTo(handX + ux * sGripMid + nx * wGrip, handY + uy * sGripMid + ny * wGrip);
                capPath.lineTo(handX + ux * sHandleEnd + nx * wHandleEnd, handY + uy * sHandleEnd + ny * wHandleEnd);
                capPath.lineTo(handX + ux * sHandleEnd - nx * wHandleEnd, handY + uy * sHandleEnd - ny * wHandleEnd);
                capPath.lineTo(handX + ux * sGripMid - nx * wGrip, handY + uy * sGripMid - ny * wGrip);
                capPath.lineTo(buttX - nx * wButt, buttY - ny * wButt);
                capPath.close();
                fillPaint.setColor(0xFF5C2B14);
                c.drawPath(capPath, fillPaint);
                fillPaint.setColor(0xFF471E0C);
                c.drawCircle(buttX, buttY, wButt * 1.02f, fillPaint);
                strokePaint.setColor(0x88995632);
                strokePaint.setStrokeWidth(Math.max(0.75f, wGrip * 0.42f));
                c.drawLine(
                        buttX + nx * (wButt * 0.35f), buttY + ny * (wButt * 0.35f),
                        handX + ux * sHandleEnd + nx * (wHandleEnd * 0.35f), handY + uy * sHandleEnd + ny * (wHandleEnd * 0.35f),
                        strokePaint);

                // B. Long Slender Tapered Honey-Beech / Birch Shaft (Path polygon)
                float fEndX = handX + ux * sFerruleEnd;
                float fEndY = handY + uy * sFerruleEnd;
                float neckX = handX + ux * sTipNeck;
                float neckY = handY + uy * sTipNeck;
                capPath.reset();
                capPath.moveTo(fEndX + nx * wShaftStart, fEndY + ny * wShaftStart);
                capPath.lineTo(neckX + nx * wShaftEnd, neckY + ny * wShaftEnd);
                capPath.lineTo(neckX - nx * wShaftEnd, neckY - ny * wShaftEnd);
                capPath.lineTo(fEndX - nx * wShaftStart, fEndY - ny * wShaftStart);
                capPath.close();
                fillPaint.setColor(0xFFE0AC62);
                c.drawPath(capPath, fillPaint);

                // Subtle darker lower-edge shading for cylindrical wooden depth
                strokePaint.setColor(0xAA9E6728);
                strokePaint.setStrokeWidth(Math.max(0.7f, wShaftStart * 0.48f));
                c.drawLine(
                        fEndX - nx * (wShaftStart * 0.48f), fEndY - ny * (wShaftStart * 0.48f),
                        neckX - nx * (wShaftEnd * 0.45f), neckY - ny * (wShaftEnd * 0.45f),
                        strokePaint);

                // Delicate wood-grain highlight along upper sunlit edge
                strokePaint.setColor(0xB8FFF1CC);
                strokePaint.setStrokeWidth(Math.max(0.65f, wShaftStart * 0.38f));
                c.drawLine(
                        fEndX + nx * (wShaftStart * 0.46f), fEndY + ny * (wShaftStart * 0.46f),
                        neckX + nx * (wShaftEnd * 0.42f), neckY + ny * (wShaftEnd * 0.42f),
                        strokePaint);

                // C. Antique Brass Ferrule Collar Ring between grip & wooden shaft
                float hEndX = handX + ux * sHandleEnd;
                float hEndY = handY + uy * sHandleEnd;
                capPath.reset();
                capPath.moveTo(hEndX + nx * wFerrule, hEndY + ny * wFerrule);
                capPath.lineTo(fEndX + nx * wFerrule, fEndY + ny * wFerrule);
                capPath.lineTo(fEndX - nx * wFerrule, fEndY - ny * wFerrule);
                capPath.lineTo(hEndX - nx * wFerrule, hEndY - ny * wFerrule);
                capPath.close();
                fillPaint.setColor(0xFFD4A238);
                c.drawPath(capPath, fillPaint);
                strokePaint.setColor(0xCCF7DF8E);
                strokePaint.setStrokeWidth(Math.max(0.7f, wFerrule * 0.42f));
                c.drawLine(
                        hEndX + nx * (wFerrule * 0.42f), hEndY + ny * (wFerrule * 0.42f),
                        fEndX + nx * (wFerrule * 0.42f), fEndY + ny * (wFerrule * 0.42f),
                        strokePaint);
                strokePaint.setColor(0xFF8C6214);
                strokePaint.setStrokeWidth(Math.max(0.6f, r * 0.025f));
                c.drawPath(capPath, strokePaint);

                // D. Neat Small Dark-Graphite / Ebony Rounded Cap Tip (<= 2.5dp)
                capPath.reset();
                capPath.moveTo(neckX + nx * wShaftEnd, neckY + ny * wShaftEnd);
                capPath.lineTo(tipX + nx * (tipCapR * 0.85f), tipY + ny * (tipCapR * 0.85f));
                capPath.lineTo(tipX - nx * (tipCapR * 0.85f), tipY - ny * (tipCapR * 0.85f));
                capPath.lineTo(neckX - nx * wShaftEnd, neckY - ny * wShaftEnd);
                capPath.close();
                fillPaint.setColor(0xFF231F24);
                c.drawPath(capPath, fillPaint);
                c.drawCircle(tipX, tipY, tipCapR, fillPaint);
                fillPaint.setColor(0x668C8694);
                c.drawCircle(tipX + nx * (tipCapR * 0.28f), tipY + ny * (tipCapR * 0.28f), tipCapR * 0.34f, fillPaint);

                // E. Natural Small Subtle Grip Cuff Clasping the Mahogany Handle
                float angleDeg = (float) Math.toDegrees(Math.atan2(uy, ux));
                float gripRx = Math.max(1.9f, r * 0.095f);
                float gripRy = Math.max(2.3f, r * 0.118f);
                int gripSave = c.save();
                c.rotate(angleDeg, handX, handY);
                tmpRect.set(handX - gripRx, handY - gripRy, handX + gripRx, handY + gripRy);
                fillPaint.setColor(0xFFF0BE76);
                c.drawRoundRect(tmpRect, gripRx, gripRx, fillPaint);
                strokePaint.setColor(0xFF8C5318);
                strokePaint.setStrokeWidth(Math.max(0.75f, r * 0.036f));
                c.drawRoundRect(tmpRect, gripRx, gripRx, strokePaint);
                fillPaint.setColor(0x66FFF4DC);
                c.drawCircle(handX - gripRx * 0.22f, handY - gripRy * 0.28f, gripRx * 0.36f, fillPaint);
                c.restoreToCount(gripSave);

                // F. At most ONE subtle soft tap ring at tip (never obscuring target text!)
                float ringPhase = (phase * 2f) % 1f;
                float haloR = tipCapR * 1.6f + ringPhase * Math.max(4.5f, r * 0.24f);
                strokePaint.setColor(withAlpha(accent, Math.round((1f - ringPhase) * 125f)));
                strokePaint.setStrokeWidth(Math.max(0.9f, r * 0.042f));
                c.drawCircle(tipX, tipY, haloR, strokePaint);
            }
        }
    }

    private void drawProfessorKoliti(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t, float targetX, float targetY) {
        boolean talking = !paused && cycleAnimator != null && speechProgress > 0.02f && speechProgress < 0.98f;
        drawRealProfessorKoliti(
                c,
                getContext(),
                pal,
                accent,
                36f,
                92f,
                22f,
                t,
                targetX,
                targetY,
                true,
                talking,
                fillPaint,
                strokePaint,
                bitmapPaint,
                kolitiTmpRect,
                kolitiPath,
                tasselPath
        );
    }

    private void drawKolitiSpeechBubble(Canvas c, ColgramAeroStyler.Palette pal, int accent, float t) {
        float bx = 10f;
        float by = 166f;
        float bw = STAGE_W - 20f;
        float bh = 46f;

        bubbleRect.set(bx, by, bx + bw, by + bh);
        fillPaint.setColor(pal.cardSurface);
        c.drawRoundRect(bubbleRect, 12f, 12f, fillPaint);
        strokePaint.setColor(withAlpha(accent, pal.dark ? 0x72 : 0x52));
        strokePaint.setStrokeWidth(1.1f);
        c.drawRoundRect(bubbleRect, 12f, 12f, strokePaint);

        // Speech tail pointing cleanly up to REAL Professor Koliti (cx = 36f)
        kolitiPath.reset();
        kolitiPath.moveTo(29f, by + 1f);
        kolitiPath.lineTo(36f, by - 7.5f);
        kolitiPath.lineTo(43f, by + 1f);
        kolitiPath.close();
        fillPaint.setColor(pal.cardSurface);
        c.drawPath(kolitiPath, fillPaint);

        String full = resolveActiveSpeechText();
        int fullLen = full == null ? 0 : full.length();
        if (fullLen == 0) return;
        int visibleLen = Math.max(1, Math.min(fullLen, Math.round(fullLen * speechProgress)));
        if (visibleLen > 0 && visibleLen < fullLen && Character.isHighSurrogate(full.charAt(visibleLen - 1))) {
            visibleLen = (visibleLen + 1 <= fullLen) ? (visibleLen + 1) : (visibleLen - 1);
        }

        // Clean 2-line wrap inside the speech bubble (8.5sp crisp text, cached across frames for zero GC churn)
        textPaint.setColor(pal.textPrimary);
        textPaint.setTextSize(8.5f);
        textPaint.setTextAlign(Paint.Align.LEFT);
        float textX = bx + 12f;
        float maxW = bw - 24f;
        if (visibleLen != cachedSpeechVisibleLen || !full.equals(cachedSpeechSource)) {
            cachedSpeechSource = full;
            cachedSpeechVisibleLen = visibleLen;
            int split = textPaint.breakText(full, 0, visibleLen, true, maxW, null);
            if (split >= visibleLen) {
                cachedSpeechLine1 = (visibleLen == fullLen) ? full : full.substring(0, visibleLen);
                cachedSpeechLine2 = null;
            } else {
                int spaceIdx = -1;
                for (int i = split; i > 6; i--) {
                    if (full.charAt(i - 1) == ' ') {
                        spaceIdx = i - 1;
                        break;
                    }
                }
                int cut = (spaceIdx > 6) ? spaceIdx : split;
                if (cut > 1 && cut < visibleLen && Character.isHighSurrogate(full.charAt(cut - 1))) {
                    cut--;
                }
                int l1End = cut;
                while (l1End > 0 && full.charAt(l1End - 1) <= ' ') l1End--;
                int l2Start = cut;
                while (l2Start < visibleLen && full.charAt(l2Start) <= ' ') l2Start++;
                cachedSpeechLine1 = full.substring(0, l1End);
                int restLen = Math.max(0, visibleLen - l2Start);
                if (restLen <= 0) {
                    cachedSpeechLine2 = null;
                } else {
                    int split2 = textPaint.breakText(full, l2Start, visibleLen, true, maxW, null);
                    if (split2 < restLen) {
                        int end2 = l2Start + Math.max(1, split2 - 1);
                        if (end2 > l2Start && end2 < visibleLen && Character.isHighSurrogate(full.charAt(end2 - 1))) {
                            end2--;
                        }
                        while (end2 > l2Start && full.charAt(end2 - 1) <= ' ') end2--;
                        cachedSpeechLine2 = full.substring(l2Start, end2) + "…";
                    } else {
                        int end2 = visibleLen;
                        while (end2 > l2Start && full.charAt(end2 - 1) <= ' ') end2--;
                        cachedSpeechLine2 = full.substring(l2Start, end2);
                    }
                }
            }
        }
        if (cachedSpeechLine2 == null) {
            c.drawText(cachedSpeechLine1, textX, by + 25.5f, textPaint);
        } else {
            c.drawText(cachedSpeechLine1, textX, by + 19.2f, textPaint);
            c.drawText(cachedSpeechLine2, textX, by + 32.8f, textPaint);
        }
    }

    // -------------------------------------------------------------------------
    // Math & Color Helpers
    // -------------------------------------------------------------------------

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * clamp01(t);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = clamp01((x - edge0) / Math.max(0.0001f, edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static float easeOutBack(float t) {
        float x = clamp01(t) - 1f;
        float s = 1.70158f;
        return 1f + (s + 1f) * x * x * x + s * x * x;
    }

    private static int withAlpha(int color, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private static int lerpColor(int a, int b, float t) {
        float k = clamp01(t);
        int aa = Math.round(Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * k);
        int rr = Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * k);
        int gg = Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * k);
        int bb = Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k);
        return Color.argb(aa, rr, gg, bb);
    }
}
