package org.telegram.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

/**
 * Native Telegram 12.x visual chrome & motion foundation for Colgram screens:
 * - Authentic Telegram ActionBar, section cards (`setSections`), and vibrant Telegram 12.x 2-stop gradient
 *   29dp squircle icon tiles (`TelegramSquircleDrawable`, mirroring `SettingsActivity.SettingCell.Background`)
 *   with crisp white vector glyphs and dark-mode translucent glass top rim
 * - Unified 64dp text & hairline divider alignment across `TextSettingsCell`, `TextCheckCell`, and `TextDetailSettingsCell`
 * - Elevated Telegram-Premium-inspired HeroBannerCell harmonizing across Day / Night / Dark Blue / Cyber / Custom themes
 * - Unified native BottomSheet factory (`createTelegramSheet`) & crisp vector close button helper
 * - Zero-overlap `setBetterLayout(true)` rows, 120Hz motion gating, and tactile spring feedback
 */
public final class ColgramMenuChrome {

    public static final int COLOR_CRIMSON = 0xFFE53935;
    public static final int COLOR_EMERALD = 0xFF34B359;
    public static final int COLOR_BLUE = 0xFF2481CC;
    public static final int COLOR_CYAN = 0xFF29A9EB;
    public static final int COLOR_VIOLET = 0xFF7B61FF;
    public static final int COLOR_AMBER = 0xFFF2992E;
    public static final int COLOR_INDIGO = 0xFF5856D6;
    public static final int COLOR_TEAL = 0xFF00A896;
    public static final int COLOR_ROSE = 0xFFE84A7F;
    public static final int COLOR_SLATE = 0xFF6B7B8C;

    private static final int TAG_TRAILING_CHEVRON = 0x636f6c25;
    private static final int TAG_HERO_ENTRANCE_DONE = 0x636f6c26;
    private static final int TAG_SHEET_STAGGER_DONE = 0x636f6c27;
    private static final int TAG_SECTION_POP_DONE = 0x636f6c28;
    private static final int TAG_PILL_COLOR_ANIM = 0x636f6c29;
    private static final int TAG_DETACH_CANCEL_BOUND = 0x636f6c2a;
    private static final int TAG_SPRING_X = 0x636f6c2b;
    private static final int TAG_SPRING_Y = 0x636f6c2c;
    private static final int TAG_CROSSFADE_GEN = 0x636f6c2d;
    private static final int TAG_SHEET_DETACH_BOUND = 0x636f6c2e;

    private ColgramMenuChrome() {}

    private static boolean isWarmRedHue(int color) {
        int r = Color.red(color);
        int g = Color.green(color);
        int b = Color.blue(color);
        return r >= 165 && (r - b) >= 65 && (r - g) >= 55;
    }

    /**
     * Resolves a theme-coherent accent fallback respecting Cyber mode, Design Studio custom accent,
     * and the active Telegram theme accent (never forcing stock Telegram blue on Red/Crimson themes).
     */
    public static int resolveThemeAccentFallback(boolean dark) {
        boolean cyber = Theme.isCurrentThemeDark() && ColgramConfig.isCyberThemeEnabled();
        if (cyber) {
            return dark ? 0xFFFF5566 : 0xFFD92638;
        }
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        if (customAccent != 0) {
            return 0xFF000000 | customAccent;
        }
        int tgAccent = Theme.getColor(Theme.key_featuredStickers_addButton);
        if ((tgAccent >>> 24) >= 0xC0) {
            return 0xFF000000 | tgAccent;
        }
        return dark ? lighten(COLOR_BLUE, 0.24f) : COLOR_BLUE;
    }

    /**
     * Ensures an accent color meets WCAG {@code minContrast} on {@code bg} using hue-coherent
     * light/dark fallbacks instead of hardcoded stock-blue literals.
     */
    public static int resolveReadableAccent(int raw, int bg, double minContrast) {
        boolean dark = Theme.isCurrentThemeDark();
        boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        int seed = (raw >>> 24) >= 0xC0 ? raw : resolveThemeAccentFallback(dark);
        int fallbackLight;
        int fallbackDark;
        if (cyber) {
            fallbackLight = 0xFFFF8A96;
            fallbackDark = 0xFFB91C3C;
        } else if (customAccent != 0) {
            fallbackLight = lighten(customAccent, 0.42f);
            fallbackDark = darken(customAccent, 0.30f);
        } else {
            int maxC = Math.max(Color.red(seed), Math.max(Color.green(seed), Color.blue(seed)));
            int minC = Math.min(Color.red(seed), Math.min(Color.green(seed), Color.blue(seed)));
            if (maxC - minC >= 24) {
                fallbackLight = lighten(seed, 0.42f);
                fallbackDark = darken(seed, 0.30f);
            } else {
                fallbackLight = 0xFFF4F7FA;
                fallbackDark = 0xFF1C242C;
            }
        }
        return org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                seed, bg, fallbackLight, fallbackDark, minContrast);
    }

    /**
     * Resolves an authentic Telegram 12.x 2-stop vertical gradient pair [topColor, bottomColor]
     * modeled directly on `IconBackgroundColors` + `SettingsActivity.SettingCell.Background`.
     */
    public static int[] resolveSquircleGradient(int rawAccent) {
        boolean dark = Theme.isCurrentThemeDark();
        boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        int themeAccent = Theme.getColor(Theme.key_featuredStickers_addButton);
        int base = rawAccent != 0 ? rawAccent : (cyber ? 0xFFFF3344 : (customAccent != 0 ? customAccent : themeAccent));
        if ((base >>> 24) < 0xE0) {
            base = cyber ? 0xFFFF3344 : (customAccent != 0 ? customAccent : COLOR_BLUE);
        }
        boolean isStockBlue = (base == COLOR_BLUE || base == COLOR_CYAN);
        if (cyber && isStockBlue) {
            return new int[]{0xFFFF5263, 0xFFD92638};
        }
        if (customAccent != 0 && isStockBlue) {
            int opaqueCustom = 0xFF000000 | customAccent;
            return new int[]{lighten(opaqueCustom, 0.12f), darken(opaqueCustom, 0.14f)};
        }
        if (!cyber && customAccent == 0 && isStockBlue && (themeAccent >>> 24) >= 0xE0 && isWarmRedHue(themeAccent)) {
            int opaqueTheme = 0xFF000000 | themeAccent;
            return new int[]{lighten(opaqueTheme, 0.12f), darken(opaqueTheme, 0.14f)};
        }
        if (base == COLOR_BLUE) return new int[]{0xFF1CA5ED, 0xFF1488E1};
        if (base == COLOR_INDIGO) return new int[]{0xFF558AF7, 0xFF3669E8};
        if (base == COLOR_EMERALD) return new int[]{0xFF55CA47, 0xFF27B434};
        if (base == COLOR_AMBER) return new int[]{0xFFF4A31E, 0xFFE28110};
        if (base == COLOR_CRIMSON) return new int[]{0xFFF45255, 0xFFDF3955};
        if (base == COLOR_CYAN) return new int[]{0xFF32C0CE, 0xFF1D9CC6};
        if (base == COLOR_VIOLET) return new int[]{0xFFC46EF4, 0xFF964EE0};
        if (base == COLOR_ROSE) return new int[]{0xFFF5588E, 0xFFD83670};
        if (base == COLOR_TEAL) return new int[]{0xFF26C6B4, 0xFF0F9D8C};
        if (base == COLOR_SLATE) return new int[]{0xFF8699AA, 0xFF6B8094};
        return new int[]{lighten(base, 0.12f), darken(base, 0.14f)};
    }

    /**
     * Authentic Telegram 12.x gradient squircle background with optional dark-mode translucent glass top rim
     * (matching `SettingsActivity.SettingCell.Background`).
     */
    public static final class TelegramSquircleDrawable extends android.graphics.drawable.Drawable {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF boundsF = new RectF();
        private final float radiusPx;
        private final int topColor;
        private final int bottomColor;
        private final boolean drawRim;
        private int lastH = -1;

        public TelegramSquircleDrawable(int topColor, int bottomColor, float radiusDp, boolean drawRim) {
            this.topColor = topColor;
            this.bottomColor = bottomColor;
            this.radiusPx = dp(radiusDp);
            this.drawRim = drawRim;
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(dp(1));
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int h = b.height();
            if (b.width() <= 0 || h <= 0) return;
            if (lastH != h) {
                lastH = h;
                fillPaint.setShader(new LinearGradient(
                        0, b.top, 0, b.bottom,
                        new int[]{topColor, bottomColor},
                        new float[]{0f, 1f},
                        Shader.TileMode.CLAMP
                ));
                if (drawRim) {
                    rimPaint.setShader(new LinearGradient(
                            0, b.top, 0, b.bottom,
                            new int[]{0x4DFFFFFF, 0x00FFFFFF, 0x1AFFFFFF},
                            new float[]{0f, 0.5f, 1f},
                            Shader.TileMode.CLAMP
                    ));
                }
            }
            boundsF.set(b);
            canvas.drawRoundRect(boundsF, radiusPx, radiusPx, fillPaint);
            if (drawRim) {
                float half = rimPaint.getStrokeWidth() * 0.5f;
                boundsF.inset(half, half);
                canvas.drawRoundRect(boundsF, Math.max(0f, radiusPx - half), Math.max(0f, radiusPx - half), rimPaint);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /** Creates an authentic Telegram 12.x 2-stop gradient squircle drawable for settings & sheet icon tiles. */
    public static android.graphics.drawable.Drawable createTelegramSquircleDrawable(int rawAccent, float radiusDp) {
        int[] grad = resolveSquircleGradient(rawAccent);
        return new TelegramSquircleDrawable(grad[0], grad[1], radiusDp, Theme.isCurrentThemeDark());
    }

    /**
     * Styles a 29dp Telegram 12.x vibrant gradient squircle icon tile with crisp white vector glyph
     * and dark-mode glass top rim (matching `SettingsActivity.SettingCell`).
     */
    public static void styleSquircleIconBadge(ImageView icon, int iconRes, int rawAccent) {
        if (icon == null) return;
        if (iconRes == 0) {
            icon.setVisibility(View.GONE);
            return;
        }
        int[] grad = resolveSquircleGradient(rawAccent);
        int iconInk = org.colgram.core.ColgramThemePolicy.contrastInkOn(grad[0]);
        icon.setImageResource(iconRes);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setColorFilter(new android.graphics.PorterDuffColorFilter(iconInk, android.graphics.PorterDuff.Mode.SRC_IN));
        icon.setBackground(createTelegramSquircleDrawable(rawAccent, 9.5f));
        icon.setVisibility(View.VISIBLE);
    }

    /** Creates a standalone Telegram 12.x vibrant gradient squircle icon tile with crisp white glyph. */
    public static FrameLayout createIconBadge(Context ctx, int iconRes, int accentColor) {
        FrameLayout badge = new FrameLayout(ctx);
        int[] grad = resolveSquircleGradient(accentColor);
        int iconInk = org.colgram.core.ColgramThemePolicy.contrastInkOn(grad[0]);
        badge.setBackground(createTelegramSquircleDrawable(accentColor, 9.5f));
        if (iconRes != 0) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setImageResource(iconRes);
            iv.setColorFilter(new android.graphics.PorterDuffColorFilter(iconInk, android.graphics.PorterDuff.Mode.SRC_IN));
            badge.addView(iv, LayoutHelper.createFrame(18, 18, Gravity.CENTER));
        }
        return badge;
    }

    /**
     * Attaches or toggles Telegram's crisp trailing navigation chevron (`R.drawable.msg_arrowright`)
     * on drill-down settings rows (`TextDetailSettingsCell` / `TextSettingsCell`), safely reusable across recycled ViewHolders.
     */
    public static void attachTrailingChevron(android.view.ViewGroup cell, boolean show) {
        if (cell == null) return;
        ImageView arrow = null;
        Object tagged = cell.getTag(TAG_TRAILING_CHEVRON);
        if (tagged instanceof ImageView) {
            arrow = (ImageView) tagged;
        }
        if (!show) {
            if (arrow != null) {
                arrow.setVisibility(View.GONE);
            }
            return;
        }
        if (arrow == null) {
            arrow = new ImageView(cell.getContext());
            arrow.setImageResource(org.telegram.messenger.R.drawable.msg_arrowright);
            arrow.setScaleType(ImageView.ScaleType.CENTER);
            if (LocaleController.isRTL) {
                arrow.setScaleX(-1f);
            }
            cell.addView(arrow, LayoutHelper.createFrame(
                    22, 22,
                    (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL,
                    14, 0, 14, 0
            ));
            cell.setTag(TAG_TRAILING_CHEVRON, arrow);
        }
        int iconTint = Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon);
        arrow.setColorFilter(new android.graphics.PorterDuffColorFilter(
                iconTint != 0 ? iconTint : 0xFF8E9BA8,
                android.graphics.PorterDuff.Mode.SRC_IN
        ));
        arrow.setAlpha(0.68f);
        arrow.setVisibility(View.VISIBLE);
    }

    /** Creates a crisp native Telegram circular vector close button (R.drawable.msg_close) for sheets. */
    public static ImageView makeSheetCloseButton(Context ctx, ColgramAeroStyler.Palette pal, Runnable onDismiss) {
        ImageView closeBtn = new ImageView(ctx);
        closeBtn.setImageResource(org.telegram.messenger.R.drawable.msg_close);
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
        int tint = pal != null ? pal.textSecondary : Theme.getColor(Theme.key_dialogIcon);
        closeBtn.setColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN);
        closeBtn.setBackground(Theme.createSelectorDrawable(
                Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
        closeBtn.setContentDescription(LocaleController.getString(org.telegram.messenger.R.string.Close));
        if (onDismiss != null) {
            closeBtn.setOnClickListener(v -> onDismiss.run());
        }
        return closeBtn;
    }

    /**
     * Unified native Telegram 12.x BottomSheet helper with clean dialog background, 20dp top corners,
     * edge-to-edge navigation bar fix, and zero artificial outer border strokes.
     */
    public static org.telegram.ui.ActionBar.BottomSheet createTelegramSheet(
            android.app.Activity act,
            Theme.ResourcesProvider rp,
            boolean needFocus,
            View root
    ) {
        org.telegram.ui.ActionBar.BottomSheet.Builder builder =
                new org.telegram.ui.ActionBar.BottomSheet.Builder(act, needFocus, rp);
        builder.setApplyTopPadding(false);
        builder.setApplyBottomPadding(false);
        if (root != null) {
            builder.setCustomView(root);
        }
        org.telegram.ui.ActionBar.BottomSheet sheet = builder.create();
        sheet.openInterpolator = CubicBezierInterpolator.EASE_OUT_QUINT;
        sheet.openDuration = 280;
        if (root != null) {
            ColgramAeroStyler.applyFlagshipSheetChrome(sheet, root, ColgramAeroStyler.Palette.resolve(rp));
        }
        return sheet;
    }

    public static void applySettingIcon(TextSettingsCell cell, int iconRes, int iconColor) {
        if (cell == null) return;
        // CRITICAL: enable betterLayout so title & value NEVER collide on release builds!
        cell.setBetterLayout(true);
        cell.setColorfulIcon(iconRes, iconColor);
        if (iconRes != 0) {
            for (int i = 0, n = cell.getChildCount(); i < n; i++) {
                View ch = cell.getChildAt(i);
                if (ch instanceof org.telegram.ui.Components.RLottieImageView) {
                    ImageView icon = (ImageView) ch;
                    android.view.ViewGroup.LayoutParams rawLp = icon.getLayoutParams();
                    if (rawLp instanceof FrameLayout.LayoutParams) {
                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
                        lp.width = dp(29);
                        lp.height = dp(29);
                        lp.leftMargin = dp(18);
                        lp.rightMargin = dp(18);
                        lp.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL;
                        icon.setLayoutParams(lp);
                    }
                    int pad = dp(5.5f);
                    icon.setPadding(pad, pad, pad, pad);
                    styleSquircleIconBadge(icon, iconRes, iconColor);
                    break;
                }
            }
        }
        attachSpringPress(cell);
    }

    public static void applyCheckIcon(TextCheckCell cell, int iconColor, int iconRes) {
        applyCheckIcon(cell, iconColor, iconRes, true);
    }

    public static void applyCheckIcon(TextCheckCell cell, int iconColor, int iconRes, boolean wrapTitle) {
        if (cell == null) return;
        cell.setColgramWrapTitle(wrapTitle);
        cell.setColorfullIcon(iconColor, iconRes);
        if (iconRes != 0) {
            for (int i = 0, n = cell.getChildCount(); i < n; i++) {
                View ch = cell.getChildAt(i);
                if (ch instanceof org.telegram.ui.Components.RLottieImageView) {
                    ImageView icon = (ImageView) ch;
                    android.view.ViewGroup.LayoutParams rawLp = icon.getLayoutParams();
                    if (rawLp instanceof FrameLayout.LayoutParams) {
                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
                        lp.width = dp(29);
                        lp.height = dp(29);
                        lp.leftMargin = dp(18);
                        lp.rightMargin = dp(18);
                        lp.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL;
                        icon.setLayoutParams(lp);
                    }
                    int pad = dp(5.5f);
                    icon.setPadding(pad, pad, pad, pad);
                    styleSquircleIconBadge(icon, iconRes, iconColor);
                    break;
                }
            }
        }
        attachSpringPress(cell);
    }

    /** Styles a two-line detail row with unified 29dp Telegram 12.x gradient squircle & exact 64dp text alignment. */
    public static void applyDetailIcon(org.telegram.ui.Cells.TextDetailSettingsCell cell,
                                       CharSequence title, CharSequence value,
                                       int iconRes, int iconColor, boolean divider) {
        applyDetailIcon(cell, title, value, iconRes, iconColor, divider, false);
    }

    /** Styles a two-line detail row with optional crisp trailing Telegram navigation chevron. */
    public static void applyDetailIcon(org.telegram.ui.Cells.TextDetailSettingsCell cell,
                                       CharSequence title, CharSequence value,
                                       int iconRes, int iconColor, boolean divider, boolean showChevron) {
        if (cell == null) return;
        cell.setMultilineDetail(true);
        cell.setTextAndValueAndIcon(title == null ? "" : title.toString(), value == null ? "" : value, iconRes, divider);
        if (cell.getChildCount() > 2 && cell.getChildAt(2) instanceof ImageView) {
            ImageView icon = (ImageView) cell.getChildAt(2);
            android.view.ViewGroup.LayoutParams rawLp = icon.getLayoutParams();
            if (rawLp instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
                lp.width = AndroidUtilities.dp(29);
                lp.height = AndroidUtilities.dp(29);
                lp.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL;
                lp.leftMargin = AndroidUtilities.dp(18);
                lp.rightMargin = AndroidUtilities.dp(18);
                lp.topMargin = 0;
                lp.bottomMargin = 0;
                icon.setLayoutParams(lp);
            }
            int pad = AndroidUtilities.dp(5.5f);
            icon.setPadding(pad, pad, pad, pad);
            styleSquircleIconBadge(icon, iconRes, iconColor);
        }
        // Align text start to exact 64dp (21dp built-in margin + 43dp padding), matching TextSettingsCell & TextCheckCell
        int startPad = AndroidUtilities.dp(iconRes != 0 ? 43 : 0);
        int endPad = showChevron ? AndroidUtilities.dp(26) : 0;
        TextView tv = cell.getTextView();
        TextView vv = cell.getValueTextView();
        if (tv != null) {
            tv.setPadding(LocaleController.isRTL ? endPad : startPad, 0, LocaleController.isRTL ? startPad : endPad, 0);
        }
        if (vv != null) {
            vv.setPadding(LocaleController.isRTL ? endPad : startPad, 0, LocaleController.isRTL ? startPad : endPad, AndroidUtilities.dp(12));
        }
        attachTrailingChevron(cell, showChevron);
        attachSpringPress(cell);
    }

    public static void styleHeader(HeaderCell cell, int lightAccent, int darkAccent) {
        if (cell == null) return;
        boolean dark = Theme.isCurrentThemeDark();
        boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        int raw;
        if (cyber) {
            raw = 0xFFFF5566;
        } else if (customAccent != 0) {
            raw = customAccent;
        } else {
            int tgHeader = Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader);
            raw = (tgHeader != 0) ? tgHeader : (dark ? darkAccent : lightAccent);
        }
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite);
        cell.setTextColor(resolveReadableAccent(raw, bg, 4.5));
    }

    /** Applies authentic native Telegram ActionBar palette (harmonizing across Day, Night, Dark Blue, Cyber & Custom). */
    public static void styleActionBar(org.telegram.ui.ActionBar.ActionBar actionBar) {
        if (actionBar == null) return;
        boolean dark = Theme.isCurrentThemeDark();
        boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        int customSurface = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();
        if (cyber || customSurface != 0) {
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            actionBar.setBackgroundColor(pal.sheetBgTop);
            actionBar.setTitleColor(pal.textPrimary);
            actionBar.setItemsColor(pal.textPrimary, false);
            actionBar.setItemsBackgroundColor(Theme.getColor(Theme.key_actionBarDefaultSelector), false);
            actionBar.setCastShadows(false);
            return;
        }
        int bg = Theme.getColor(Theme.key_actionBarDefault);
        int title = Theme.getColor(Theme.key_actionBarDefaultTitle);
        int icon = Theme.getColor(Theme.key_actionBarDefaultIcon);
        int selector = Theme.getColor(Theme.key_actionBarDefaultSelector);
        actionBar.setBackgroundColor(bg);
        actionBar.setTitleColor(org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(
                title, bg, 0xFFFFFFFF, 0xFF111820, 4.5));
        actionBar.setItemsColor(org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(
                icon, bg, 0xFFFFFFFF, 0xFF111820, 4.5), false);
        actionBar.setItemsBackgroundColor(selector, false);
        actionBar.setCastShadows(false);
    }

    /** Creates a properly themed, padded Telegram EditTextBoldCursor for AlertDialogs. */
    public static EditTextBoldCursor makeDialogEditText(Context ctx, Theme.ResourcesProvider rp, String hint, boolean multiline) {
        EditTextBoldCursor et = new EditTextBoldCursor(ctx);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        int textColor = Theme.getColor(Theme.key_dialogTextBlack, rp);
        int hintColor = Theme.getColor(Theme.key_dialogTextHint, rp);
        int lineColor = Theme.getColor(Theme.key_dialogInputField, rp);
        int activeLine = Theme.getColor(Theme.key_dialogInputFieldActivated, rp);
        et.setTextColor(textColor);
        et.setHintTextColor(hintColor);
        et.setCursorColor(activeLine);
        et.setCursorSize(dp(18));
        et.setCursorWidth(1.5f);
        et.setLineColors(lineColor, activeLine, Theme.getColor(Theme.key_text_RedBold, rp));
        if (hint != null) et.setHint(hint);
        if (multiline) {
            et.setSingleLine(false);
            et.setMinLines(3);
            et.setMaxLines(8);
            et.setGravity(Gravity.TOP | Gravity.START);
        } else {
            et.setSingleLine(true);
            et.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        }
        et.setPadding(dp(4), dp(8), dp(4), dp(8));
        return et;
    }

    /** Wraps multi-field AlertDialog forms in a padded ScrollView so keyboards/landscape never clip fields. */
    public static ScrollView wrapDialogScroll(Context ctx, View content) {
        ScrollView sv = new ScrollView(ctx);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setClipToPadding(false);
        sv.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    /**
     * Configures a RecyclerListView to match Telegram 12.x's native inset rounded section cards,
     * tuned 120Hz DefaultItemAnimator, and one-shot entrance choreography.
     */
    public static void setupTelegramSectionsList(RecyclerListView listView) {
        if (listView == null) return;
        listView.setSections();
        listView.setClipToPadding(false);
        int navPad = Math.max(AndroidUtilities.dp(24), AndroidUtilities.navigationBarHeight + AndroidUtilities.dp(12));
        if (listView.getPaddingBottom() < navPad) {
            listView.setPadding(
                    listView.getPaddingLeft(),
                    listView.getPaddingTop(),
                    listView.getPaddingRight(),
                    navPad
            );
        }
        RecyclerView.ItemAnimator animator = listView.getItemAnimator();
        if (animator instanceof androidx.recyclerview.widget.DefaultItemAnimator) {
            androidx.recyclerview.widget.DefaultItemAnimator def = (androidx.recyclerview.widget.DefaultItemAnimator) animator;
            def.setDelayAnimations(false);
            def.setSupportsChangeAnimations(false);
            def.setMoveDuration(240L);
            def.setAddDuration(220L);
            def.setRemoveDuration(180L);
            def.setTranslationInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        }
        attachDynamicListAnimations(listView);
    }

    /** Single-source-of-truth motion gate respecting "Чистый Telegram", OS animator scale, thermal, and Power Save mode (0 Binder IPC per frame). */
    public static boolean canRunRichMotion(Context ctx) {
        return org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled())
                && org.colgram.core.ColgramOptimizer.snapshotMotionState(ctx);
    }

    /**
     * Reusable Flagship Motion Kit automatically available to all 40+ Colgram screens & sheets.
     *
     * Every animation is strictly gated by {@link #canRunRichMotion(Context)}, Android's
     * {@link PowerManager#isPowerSaveMode()}, and {@code onViewDetachedFromWindow} cancellation
     * so idle/background CPU & battery drain stay strictly 0%.
     */
    public static final class Motion {
        private static final long ICON_POP_STAGGER_MS = 18L;
        private static final long ICON_POP_DURATION_MS = 260L;
        private static final float ICON_POP_START_SCALE = 0.84f;
        private static final float ICON_POP_OVERSHOOT = 1.35f;

        private Motion() {}

        public static boolean isMotionAllowed(Context ctx) {
            return canRunRichMotion(ctx) && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused;
        }

        /** Cancels any running Motion view-property, spring, or color animators on {@code v}. */
        public static void cancelViewAnimations(View v) {
            if (v == null) return;
            v.animate().setListener(null).cancel();
            Object sx = v.getTag(TAG_SPRING_X);
            if (sx instanceof SpringAnimation) {
                ((SpringAnimation) sx).cancel();
            }
            Object sy = v.getTag(TAG_SPRING_Y);
            if (sy instanceof SpringAnimation) {
                ((SpringAnimation) sy).cancel();
            }
            Object ca = v.getTag(TAG_PILL_COLOR_ANIM);
            if (ca instanceof ValueAnimator) {
                ValueAnimator a = (ValueAnimator) ca;
                v.setTag(TAG_PILL_COLOR_ANIM, null);
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
        }

        private static void ensureDetachCancelBound(View v) {
            if (v == null || Boolean.TRUE.equals(v.getTag(TAG_DETACH_CANCEL_BOUND))) return;
            v.setTag(TAG_DETACH_CANCEL_BOUND, Boolean.TRUE);
            v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View view) {}

                @Override
                public void onViewDetachedFromWindow(@NonNull View view) {
                    cancelViewAnimations(view);
                    view.setAlpha(1f);
                    view.setTranslationX(0f);
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    view.setTag(TAG_HERO_ENTRANCE_DONE, null);
                    view.setTag(TAG_SHEET_STAGGER_DONE, null);
                    view.setTag(TAG_SECTION_POP_DONE, null);
                }
            });
        }

        /** Locates the inner 29dp Telegram 12.x squircle icon tile inside a settings/campaign row. */
        static View findRowSquircleIcon(View row) {
            if (!(row instanceof ViewGroup) || row instanceof HeroBannerCell) return null;
            ViewGroup vg = (ViewGroup) row;
            for (int i = 0, n = vg.getChildCount(); i < n; i++) {
                View ch = vg.getChildAt(i);
                if (ch == null || ch.getVisibility() != View.VISIBLE) continue;
                if (ch instanceof org.telegram.ui.Components.RLottieImageView) {
                    return ch;
                }
                if (ch.getBackground() instanceof TelegramSquircleDrawable) {
                    return ch;
                }
            }
            return null;
        }

        static void popSquircleIcon(View icon, int staggerIndex) {
            if (icon == null) return;
            ensureDetachCancelBound(icon);
            icon.animate().setListener(null).cancel();
            if (!isMotionAllowed(icon.getContext())) {
                icon.setScaleX(1f);
                icon.setScaleY(1f);
                return;
            }
            long delay = Math.min(Math.max(0, staggerIndex) * ICON_POP_STAGGER_MS, 216L);
            icon.setScaleX(ICON_POP_START_SCALE);
            icon.setScaleY(ICON_POP_START_SCALE);
            icon.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(ICON_POP_DURATION_MS)
                    .setStartDelay(delay)
                    .setInterpolator(new OvershootInterpolator(ICON_POP_OVERSHOOT))
                    .withEndAction(() -> {
                        icon.setScaleX(1f);
                        icon.setScaleY(1f);
                    })
                    .start();
        }

        /** Crisp spring translate + alpha + scale overshoot entrance for HeroBannerCell cards. */
        public static void playHeroEntrance(View hero) {
            if (hero == null) return;
            ensureDetachCancelBound(hero);
            if (!isMotionAllowed(hero.getContext())) {
                cancelViewAnimations(hero);
                hero.setAlpha(1f);
                hero.setTranslationY(0f);
                hero.setScaleX(1f);
                hero.setScaleY(1f);
                return;
            }
            if (Boolean.TRUE.equals(hero.getTag(TAG_HERO_ENTRANCE_DONE))) {
                return;
            }
            hero.setTag(TAG_HERO_ENTRANCE_DONE, Boolean.TRUE);
            cancelViewAnimations(hero);
            hero.setAlpha(0.08f);
            hero.setTranslationY(dp(14));
            hero.setScaleX(0.94f);
            hero.setScaleY(0.94f);

            hero.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(240L)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .withEndAction(() -> {
                        hero.setAlpha(1f);
                        hero.setTranslationY(0f);
                    })
                    .start();

            SpringAnimation sx = new SpringAnimation(hero, DynamicAnimation.SCALE_X, 1f);
            sx.setMinimumVisibleChange(0.002f);
            sx.setSpring(new SpringForce(1f).setStiffness(380f).setDampingRatio(0.64f));
            SpringAnimation sy = new SpringAnimation(hero, DynamicAnimation.SCALE_Y, 1f);
            sy.setMinimumVisibleChange(0.002f);
            sy.setSpring(new SpringForce(1f).setStiffness(380f).setDampingRatio(0.64f));
            hero.setTag(TAG_SPRING_X, sx);
            hero.setTag(TAG_SPRING_Y, sy);
            sx.start();
            sy.start();
        }

        /**
         * Section-safe entrance choreography for Telegram 12.x sectioned RecyclerViews:
         * keeps outer section card bounds 100% stationary (zero RecyclerListView tearing) while
         * staggering inner 29dp squircle icon tiles 0.84 -> 1.0 (18ms stagger, Overshoot 1.35).
         */
        public static void playSectionIconPop(RecyclerView recyclerView) {
            playSectionIconPop((ViewGroup) recyclerView);
        }

        public static void playSectionIconPop(ViewGroup container) {
            if (container == null) return;
            ensureDetachCancelBound(container);
            if (Boolean.TRUE.equals(container.getTag(TAG_SECTION_POP_DONE))) {
                return;
            }
            int childCount = container.getChildCount();
            if (childCount > 0) {
                container.setTag(TAG_SECTION_POP_DONE, Boolean.TRUE);
            }
            boolean allowed = isMotionAllowed(container.getContext());
            int iconIdx = 0;
            for (int i = 0, n = Math.min(childCount, 14); i < n; i++) {
                View row = container.getChildAt(i);
                if (row == null) continue;
                if (row instanceof HeroBannerCell) {
                    playHeroEntrance(row);
                    continue;
                }
                row.animate().cancel();
                row.setAlpha(1f);
                row.setTranslationX(0f);
                row.setTranslationY(0f);
                row.setScaleX(1f);
                row.setScaleY(1f);
                View icon = findRowSquircleIcon(row);
                if (icon != null) {
                    if (allowed) {
                        popSquircleIcon(icon, iconIdx++);
                    } else {
                        icon.animate().cancel();
                        icon.setScaleX(1f);
                        icon.setScaleY(1f);
                    }
                }
            }
        }

        /** Smooth staggered content entrance for Telegram 12.x bottom sheets with detach cancellation. */
        public static void playSheetContentStagger(ViewGroup container) {
            if (container == null) return;
            ensureDetachCancelBound(container);
            if (!Boolean.TRUE.equals(container.getTag(TAG_SHEET_DETACH_BOUND))) {
                container.setTag(TAG_SHEET_DETACH_BOUND, Boolean.TRUE);
                container.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(@NonNull View v) {}

                    @Override
                    public void onViewDetachedFromWindow(@NonNull View v) {
                        for (int i = 0, n = container.getChildCount(); i < n; i++) {
                            View ch = container.getChildAt(i);
                            if (ch != null) {
                                ch.animate().setListener(null).cancel();
                                ch.setAlpha(1f);
                                ch.setTranslationY(0f);
                                ch.setScaleY(1f);
                            }
                        }
                        container.setTag(TAG_SHEET_STAGGER_DONE, null);
                    }
                });
            }
            if (Boolean.TRUE.equals(container.getTag(TAG_SHEET_STAGGER_DONE))) {
                return;
            }
            container.setTag(TAG_SHEET_STAGGER_DONE, Boolean.TRUE);
            if (!isMotionAllowed(container.getContext())) {
                for (int i = 0, n = container.getChildCount(); i < n; i++) {
                    View ch = container.getChildAt(i);
                    if (ch != null) {
                        ch.setAlpha(1f);
                        ch.setTranslationY(0f);
                        ch.setScaleY(1f);
                    }
                }
                return;
            }
            int count = Math.min(container.getChildCount(), 8);
            int startIdx = count > 1 ? 1 : 0;
            int step = 0;
            for (int i = startIdx; i < count; i++) {
                View ch = container.getChildAt(i);
                if (ch == null || ch.getVisibility() != View.VISIBLE) continue;
                ch.animate().setListener(null).cancel();
                ch.setAlpha(0f);
                ch.setTranslationY(dp(14));
                ch.setScaleY(0.985f);
                ch.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .scaleY(1f)
                        .setDuration(250L)
                        .setStartDelay(Math.min(step * 22L, 154L))
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .withEndAction(() -> {
                            ch.setAlpha(1f);
                            ch.setTranslationY(0f);
                            ch.setScaleY(1f);
                        })
                        .start();
                step++;
            }
        }

        /** Tactile spring micro-scale feedback for segmented/filter pill state transitions. */
        public static void animatePillStateChange(View pill, boolean active) {
            animatePillStateChange(pill, active, 0, 0, null);
        }

        /** Spring micro-scale + optional ARGB background color morph for active/inactive pills. */
        public static void animatePillStateChange(View pill, boolean active,
                                                  int fromBgColor, int toBgColor,
                                                  GradientDrawable bgDrawable) {
            if (pill == null) return;
            ensureDetachCancelBound(pill);
            cancelViewAnimations(pill);
            if (!isMotionAllowed(pill.getContext())) {
                pill.setScaleX(1f);
                pill.setScaleY(1f);
                if (bgDrawable != null && (fromBgColor != 0 || toBgColor != 0)) {
                    bgDrawable.setColor(toBgColor);
                }
                return;
            }
            float startScale = active ? 0.91f : 0.96f;
            float stiffness = active ? 520f : 560f;
            float damping = active ? 0.58f : 0.78f;
            pill.setScaleX(startScale);
            pill.setScaleY(startScale);
            SpringAnimation sx = new SpringAnimation(pill, DynamicAnimation.SCALE_X, 1f);
            sx.setMinimumVisibleChange(0.002f);
            sx.setSpring(new SpringForce(1f).setStiffness(stiffness).setDampingRatio(damping));
            SpringAnimation sy = new SpringAnimation(pill, DynamicAnimation.SCALE_Y, 1f);
            sy.setMinimumVisibleChange(0.002f);
            sy.setSpring(new SpringForce(1f).setStiffness(stiffness).setDampingRatio(damping));
            pill.setTag(TAG_SPRING_X, sx);
            pill.setTag(TAG_SPRING_Y, sy);
            sx.start();
            sy.start();

            if (bgDrawable != null && fromBgColor != toBgColor) {
                ValueAnimator colorAnim = ValueAnimator.ofObject(new ArgbEvaluator(), fromBgColor, toBgColor);
                colorAnim.setDuration(180L);
                colorAnim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
                colorAnim.addUpdateListener(a -> {
                    Object val = a.getAnimatedValue();
                    if (val instanceof Integer) {
                        bgDrawable.setColor((Integer) val);
                    }
                });
                colorAnim.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        bgDrawable.setColor(toBgColor);
                        if (pill.getTag(TAG_PILL_COLOR_ANIM) == colorAnim) {
                            pill.setTag(TAG_PILL_COLOR_ANIM, null);
                        }
                    }

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        if (pill.getTag(TAG_PILL_COLOR_ANIM) == colorAnim) {
                            pill.setTag(TAG_PILL_COLOR_ANIM, null);
                        }
                    }
                });
                pill.setTag(TAG_PILL_COLOR_ANIM, colorAnim);
                colorAnim.start();
            }
        }

        /** Fluid animated crossfade + gentle horizontal glide for guide/walkthrough step transitions. */
        public static void animateStepCrossfade(View container, Runnable swapContent) {
            if (container == null) {
                if (swapContent != null) swapContent.run();
                return;
            }
            ensureDetachCancelBound(container);
            container.animate().setListener(null).cancel();
            Object prevGenObj = container.getTag(TAG_CROSSFADE_GEN);
            final int gen = (prevGenObj instanceof Integer ? (Integer) prevGenObj : 0) + 1;
            container.setTag(TAG_CROSSFADE_GEN, gen);

            if (!isMotionAllowed(container.getContext()) || !container.isAttachedToWindow()) {
                if (swapContent != null) swapContent.run();
                container.setAlpha(1f);
                container.setTranslationX(0f);
                container.setScaleX(1f);
                container.setScaleY(1f);
                return;
            }
            container.animate()
                    .alpha(0f)
                    .translationX(-dp(8))
                    .scaleX(0.985f)
                    .scaleY(0.985f)
                    .setDuration(105L)
                    .setInterpolator(CubicBezierInterpolator.EASE_IN)
                    .setListener(new AnimatorListenerAdapter() {
                        private boolean cancelled;

                        @Override
                        public void onAnimationCancel(Animator animation) {
                            cancelled = true;
                        }

                        @Override
                        public void onAnimationEnd(Animator animation) {
                            if (cancelled || !container.isAttachedToWindow()) {
                                return;
                            }
                            Object cur = container.getTag(TAG_CROSSFADE_GEN);
                            if (!(cur instanceof Integer) || (Integer) cur != gen) {
                                return;
                            }
                            if (swapContent != null) {
                                swapContent.run();
                            }
                            container.setAlpha(0f);
                            container.setTranslationX(dp(8));
                            container.setScaleX(0.985f);
                            container.setScaleY(0.985f);
                            container.animate()
                                    .setListener(null)
                                    .alpha(1f)
                                    .translationX(0f)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setDuration(210L)
                                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                                    .withEndAction(() -> {
                                        container.setAlpha(1f);
                                        container.setTranslationX(0f);
                                        container.setScaleX(1f);
                                        container.setScaleY(1f);
                                    })
                                    .start();
                        }
                    })
                    .start();
        }

        /** Attaches a theme-coherent accent RippleDrawable (zero stock-blue leaks) to any control. */
        public static void attachPremiumRipple(View v, int accentColor) {
            attachPremiumRipple(v, accentColor, 14f);
        }

        public static void attachPremiumRipple(View v, int accentColor, float cornerDp) {
            if (v == null) return;
            boolean dark = Theme.isCurrentThemeDark();
            boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
            int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
            int effAccent;
            if (cyber && (accentColor == 0 || accentColor == COLOR_BLUE || accentColor == COLOR_CYAN)) {
                effAccent = 0xFFFF3344;
            } else if (accentColor != 0 && (accentColor >>> 24) >= 0xC0) {
                effAccent = 0xFF000000 | accentColor;
            } else if (customAccent != 0) {
                effAccent = 0xFF000000 | customAccent;
            } else {
                effAccent = resolveThemeAccentFallback(dark);
            }
            int rippleTint = withAlpha(effAccent, dark ? 0x2E : 0x1C);
            if (Build.VERSION.SDK_INT >= 21) {
                Drawable existing = v.getBackground();
                GradientDrawable mask = new GradientDrawable();
                mask.setCornerRadius(dp(cornerDp));
                mask.setColor(Color.WHITE);
                if (existing instanceof RippleDrawable) {
                    ((RippleDrawable) existing).setColor(ColorStateList.valueOf(rippleTint));
                } else {
                    v.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleTint), existing, mask));
                }
            }
            attachSpringPress(v);
        }
    }

    /** Adds one-shot 120Hz staggered entrance choreography without ever dimming alpha or causing scroll jitter. */
    public static void attachDynamicListAnimations(RecyclerListView listView) {
        if (listView == null || Boolean.TRUE.equals(listView.getTag(0x636f6c02))) return;
        listView.setTag(0x636f6c02, Boolean.TRUE);
        if (listView.hasSections()) {
            final boolean[] sectionEntranceDone = new boolean[]{false};
            final boolean[] sectionFinishScheduled = new boolean[]{false};
            listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
                @Override
                public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                        sectionEntranceDone[0] = true;
                    }
                }
            });
            listView.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
                private int lastIconPos = -1;

                @Override
                public void onChildViewAttachedToWindow(@NonNull View view) {
                    if (view instanceof HeroBannerCell) {
                        if (!sectionEntranceDone[0] && canRunRichMotion(listView.getContext()) && listView.isShown()) {
                            Motion.playHeroEntrance(view);
                        } else {
                            view.animate().cancel();
                            view.setAlpha(1f);
                            view.setTranslationX(0f);
                            view.setTranslationY(0f);
                            view.setScaleX(1f);
                            view.setScaleY(1f);
                        }
                        return;
                    }
                    // Keep outer section row bounds 100% stationary so RecyclerListView card chrome never tears.
                    view.animate().cancel();
                    view.setAlpha(1f);
                    view.setTranslationX(0f);
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    if (sectionEntranceDone[0] || !canRunRichMotion(listView.getContext()) || !listView.isShown()) {
                        return;
                    }
                    int pos = listView.getChildAdapterPosition(view);
                    if (pos > lastIconPos && pos >= 0 && pos < 12) {
                        lastIconPos = pos;
                        if (!sectionFinishScheduled[0]) {
                            sectionFinishScheduled[0] = true;
                            listView.postDelayed(() -> sectionEntranceDone[0] = true, 440L);
                        }
                        View icon = Motion.findRowSquircleIcon(view);
                        if (icon != null) {
                            Motion.popSquircleIcon(icon, pos);
                        }
                    }
                }

                @Override
                public void onChildViewDetachedFromWindow(@NonNull View view) {
                    Motion.cancelViewAnimations(view);
                    view.setAlpha(1f);
                    view.setTranslationX(0f);
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    View icon = Motion.findRowSquircleIcon(view);
                    if (icon != null) {
                        icon.animate().cancel();
                        icon.setScaleX(1f);
                        icon.setScaleY(1f);
                    }
                }
            });
            for (int i = 0, n = listView.getChildCount(); i < n; i++) {
                View view = listView.getChildAt(i);
                if (view != null && !(view instanceof HeroBannerCell)) {
                    view.animate().cancel();
                    view.setAlpha(1f);
                    view.setTranslationX(0f);
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                }
            }
            listView.post(() -> {
                if (!sectionEntranceDone[0] && listView.isAttachedToWindow()) {
                    Motion.playSectionIconPop(listView);
                }
            });
            return;
        }
        final boolean[] entranceDone = new boolean[]{false};
        final boolean[] finishScheduled = new boolean[]{false};
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                    entranceDone[0] = true;
                }
            }
        });
        listView.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            private int lastAnimatedPos = -1;

            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                view.animate().cancel();
                view.setAlpha(1f);
                view.setTranslationX(0f);
                if (listView.hasSections()) {
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    return;
                }
                boolean animOk = !entranceDone[0]
                        && canRunRichMotion(listView.getContext());
                if (!animOk || view instanceof HeroBannerCell || !listView.isShown()) {
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    view.setTranslationY(0f);
                    return;
                }
                int pos = listView.getChildAdapterPosition(view);
                if (pos > lastAnimatedPos && pos >= 0 && pos < 10) {
                    lastAnimatedPos = pos;
                    if (!finishScheduled[0]) {
                        finishScheduled[0] = true;
                        listView.postDelayed(() -> entranceDone[0] = true, 420L);
                    }
                    long delay = Math.min(pos * 18L, 120L);
                    view.setTranslationY(dp(16));
                    view.setScaleX(0.985f);
                    view.setScaleY(0.985f);
                    view.animate()
                            .translationY(0f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(260L)
                            .setStartDelay(delay)
                            .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                            .withEndAction(() -> {
                                view.setAlpha(1f);
                                view.setTranslationY(0f);
                                view.setScaleX(1f);
                                view.setScaleY(1f);
                            })
                            .start();
                } else {
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    view.setTranslationY(0f);
                }
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {
                view.animate().cancel();
                view.setAlpha(1f);
                view.setTranslationX(0f);
                view.setTranslationY(0f);
                view.setScaleX(1f);
                view.setScaleY(1f);
            }
        });
    }

    /** Attaches ripple background + tactile spring press-scale feedback to pill/card buttons. */
    public static void attachTactileFeedback(View target, float cornerDp, int fillColor, int strokeColor, int rippleColor) {
        if (target == null) return;
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadius(dp(cornerDp));
        base.setColor(fillColor);
        if (strokeColor != 0) {
            base.setStroke(Math.max(1, dp(0.8f)), strokeColor);
        }
        if (Build.VERSION.SDK_INT >= 21) {
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(dp(cornerDp));
            mask.setColor(Color.WHITE);
            target.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask));
        } else {
            target.setBackground(base);
        }
        attachSpringPress(target);
    }

    private static final float SPRING_PRESS_STIFFNESS = 550f;
    private static final float SPRING_RELEASE_DAMPING = 0.62f;

    public static void attachSpringPress(View target) {
        if (target == null || Boolean.TRUE.equals(target.getTag(0x636f6c01))) return;
        if (target instanceof TextCheckCell
                || target instanceof TextSettingsCell
                || target instanceof org.telegram.ui.Cells.TextDetailSettingsCell
                || target instanceof HeaderCell
                || target instanceof org.telegram.ui.Cells.DialogCell) {
            target.setScaleX(1f);
            target.setScaleY(1f);
            return;
        }
        target.setTag(0x636f6c01, Boolean.TRUE);
        final SpringAnimation[] springPair = new SpringAnimation[2];
        target.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {}

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                if (springPair[0] != null) {
                    springPair[0].cancel();
                }
                if (springPair[1] != null) {
                    springPair[1].cancel();
                }
                if (v.getScaleX() != 1f) v.setScaleX(1f);
                if (v.getScaleY() != 1f) v.setScaleY(1f);
            }
        });
        target.setOnTouchListener(new View.OnTouchListener() {
            private boolean springCancelledByMove;

            private void ensureSprings(View v) {
                if (springPair[0] == null) {
                    SpringAnimation sx = new SpringAnimation(v, DynamicAnimation.SCALE_X, 1f);
                    sx.setMinimumVisibleChange(0.002f);
                    sx.setSpring(new SpringForce(1f)
                            .setStiffness(SPRING_PRESS_STIFFNESS)
                            .setDampingRatio(SPRING_RELEASE_DAMPING));
                    springPair[0] = sx;
                    v.setTag(TAG_SPRING_X, sx);
                }
                if (springPair[1] == null) {
                    SpringAnimation sy = new SpringAnimation(v, DynamicAnimation.SCALE_Y, 1f);
                    sy.setMinimumVisibleChange(0.002f);
                    sy.setSpring(new SpringForce(1f)
                            .setStiffness(SPRING_PRESS_STIFFNESS)
                            .setDampingRatio(SPRING_RELEASE_DAMPING));
                    springPair[1] = sy;
                    v.setTag(TAG_SPRING_Y, sy);
                }
            }

            private void animateScale(View v, float targetScale, float dampingRatio) {
                ensureSprings(v);
                springPair[0].getSpring().setStiffness(SPRING_PRESS_STIFFNESS).setDampingRatio(dampingRatio);
                springPair[1].getSpring().setStiffness(SPRING_PRESS_STIFFNESS).setDampingRatio(dampingRatio);
                springPair[0].animateToFinalPosition(targetScale);
                springPair[1].animateToFinalPosition(targetScale);
            }

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                if (!canRunRichMotion(v.getContext())) {
                    if (springPair[0] != null && springPair[0].isRunning()) springPair[0].cancel();
                    if (springPair[1] != null && springPair[1].isRunning()) springPair[1].cancel();
                    if (v.getScaleX() != 1f) v.setScaleX(1f);
                    if (v.getScaleY() != 1f) v.setScaleY(1f);
                    return false;
                }
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    springCancelledByMove = false;
                    animateScale(v, 0.965f, 0.88f);
                } else if (action == MotionEvent.ACTION_MOVE) {
                    if (!springCancelledByMove) {
                        float slop = dp(8);
                        if (ev.getX() < -slop || ev.getY() < -slop
                                || ev.getX() > v.getWidth() + slop || ev.getY() > v.getHeight() + slop) {
                            springCancelledByMove = true;
                            animateScale(v, 1f, 0.85f);
                        }
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    if (!springCancelledByMove) {
                        springCancelledByMove = true;
                        animateScale(v, 1f, SPRING_RELEASE_DAMPING);
                    }
                }
                return false;
            }
        });
    }

    /** Smooth 3-dot sine-wave thinking indicator for Koliti AI chat bubbles. */
    public static final class TypingWaveView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator anim;
        private float phase = 0f;
        private int dotColor = COLOR_CRIMSON;
        private long lastFrameStepMs = 0L;

        public TypingWaveView(Context ctx) {
            super(ctx);
        }

        public TypingWaveView(Context ctx, int color) {
            super(ctx);
            this.dotColor = color;
        }

        public void setDotColor(int color) {
            dotColor = color;
            invalidate();
        }

        private void syncAnim() {
            Context ctx = getContext();
            boolean run = isAttachedToWindow() && getVisibility() == VISIBLE && getWindowVisibility() == VISIBLE
                    && isShown()
                    && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                    && !org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(ctx)
                    && !org.colgram.core.ColgramPowerGuard.isCoolLockActive(ctx)
                    && org.colgram.core.ColgramOptimizer.snapshotMotionState(ctx)
                    && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled());
            if (run && anim == null) {
                lastFrameStepMs = 0L;
                anim = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2.0));
                anim.setDuration(980L);
                anim.setRepeatCount(ValueAnimator.INFINITE);
                anim.setInterpolator(new LinearInterpolator());
                anim.addUpdateListener(a -> {
                    Context c = getContext();
                    if (!isAttachedToWindow()
                            || getVisibility() != VISIBLE
                            || getWindowVisibility() != VISIBLE
                            || !isShown()
                            || org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                            || org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(c)
                            || org.colgram.core.ColgramPowerGuard.isCoolLockActive(c)
                            || !org.colgram.core.ColgramOptimizer.snapshotMotionState(c)) {
                        syncAnim();
                        return;
                    }
                    long stepMs = Math.max(24L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(c));
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastFrameStepMs < stepMs) {
                        return;
                    }
                    lastFrameStepMs = nowMs;
                    phase = (float) a.getAnimatedValue();
                    invalidate();
                });
                anim.start();
            } else if (!run && anim != null) {
                ValueAnimator a = anim;
                anim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
        }

        @Override
        protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            syncAnim();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            syncAnim();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(dp(42), dp(20));
        }

        @Override
        public void setVisibility(int visibility) {
            super.setVisibility(visibility);
            syncAnim();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncAnim();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (anim != null) {
                ValueAnimator a = anim;
                anim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cy = getHeight() * 0.54f;
            float baseR = dp(3.2f);
            float spacing = dp(11);
            float startX = (getWidth() - spacing * 2f) * 0.5f;
            for (int i = 0; i < 3; i++) {
                float s = (float) Math.sin(phase - i * 0.85f);
                float lift = Math.max(0f, s) * dp(4.5f);
                float scale = 0.82f + 0.28f * ((s + 1f) * 0.5f);
                int alpha = Math.round((0.45f + 0.55f * ((s + 1f) * 0.5f)) * 255f);
                paint.setColor(dotColor);
                paint.setAlpha(alpha);
                canvas.drawCircle(startX + i * spacing, cy - lift, baseR * scale, paint);
            }
        }
    }

    /**
     * Dynamic flagship HeroBannerCell for all Colgram menus:
     * - Living dual-layer animated liquid sine waves along the bottom edge + gentle micro-bubbles
     * - Soft cached specular glass sheen gliding smoothly across the card + ambient emblem glow
     * - Interactive liquid touch-ripple ring radiating from finger tap
     * - 100% lifecycle-aware: pauses immediately when hidden or in Battery Saver (0% background drain)
     */
    public static final class HeroBannerCell extends FrameLayout {
        private final LinearLayout card;
        private final ImageView badgeIcon;
        private final TextView titleView;
        private final TextView subtitleView;
        private final TextView statusPill;
        private final HorizontalScrollView chipsScroll;
        private final LinearLayout chipsRow;
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint waveCrestPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pulseHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pulseRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path[] cachedWavePaths = new android.graphics.Path[]{
                new android.graphics.Path(), new android.graphics.Path()
        };
        private final android.graphics.Path[] cachedCrestPaths = new android.graphics.Path[]{
                new android.graphics.Path(), new android.graphics.Path()
        };
        private int cachedWaveW;
        private int cachedWaveH;
        private float cachedWavePhase = -1f;
        private final Matrix sheenMatrix = new Matrix();
        private android.graphics.RadialGradient cachedGlow;
        private LinearGradient cachedSheen;
        private int cachedGlowW;
        private int cachedGlowH;
        private int cachedGlowAccent;
        private boolean cachedGlowDark;
        private int currentAccent = COLOR_VIOLET;
        private int lastIconRes;
        private String lastTitle = "";
        private String lastSubtitle = "";
        private String lastPill = "";
        private String[] lastChips;
        private ValueAnimator waveAnim;
        private ValueAnimator sheenAnim;
        private ValueAnimator livePulseAnim;
        private boolean livePulseActive = false;
        private int livePulseColor = 0;
        private float livePulsePhase = 0f;
        private long lastPulseFrameMs = 0L;
        private float wavePhase = 0f;
        private float sheenProgress = -1f;
        private boolean sheenPlayed = false;
        private long lastWaveDrawMs = 0L;
        private float rippleX = -1f;
        private float rippleY = -1f;
        private float rippleProgress = 1f;
        private ValueAnimator rippleAnim;

        public HeroBannerCell(Context context) {
            super(context);
            setTag(RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
            ));
            setPadding(dp(12), dp(10), dp(12), dp(8));

            waveCrestPaint.setStyle(Paint.Style.STROKE);
            waveCrestPaint.setStrokeWidth(Math.max(1f, dp(1.0f)));
            ripplePaint.setStyle(Paint.Style.STROKE);
            ripplePaint.setStrokeWidth(dp(1.6f));
            pulseHaloPaint.setStyle(Paint.Style.FILL);
            pulseRingPaint.setStyle(Paint.Style.STROKE);
            pulseRingPaint.setStrokeWidth(dp(1.5f));

            card = new LinearLayout(context) {
                @Override
                protected void onDraw(Canvas canvas) {
                    super.onDraw(canvas);
                    int w = getWidth();
                    int h = getHeight();
                    if (w <= 0 || h <= 0) return;

                    boolean dark = Theme.isCurrentThemeDark();
                    boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
                    int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
                    int effAccent = cyber
                            ? 0xFFFF3344
                            : ((customAccent != 0 && (currentAccent == COLOR_BLUE || currentAccent == COLOR_CYAN))
                                    ? (0xFF000000 | customAccent) : currentAccent);
                    if (cachedGlow == null || cachedGlowW != w || cachedGlowH != h
                            || cachedGlowAccent != effAccent || cachedGlowDark != dark) {
                        cachedGlowW = w;
                        cachedGlowH = h;
                        cachedGlowAccent = effAccent;
                        cachedGlowDark = dark;
                        int glowCenter = withAlpha(effAccent, dark ? 0x28 : 0x16);
                        cachedGlow = new android.graphics.RadialGradient(
                                dp(44), dp(38), Math.max(dp(160), w * 0.56f),
                                new int[]{glowCenter, 0x00000000},
                                new float[]{0f, 1f},
                                Shader.TileMode.CLAMP
                        );
                        glowPaint.setShader(cachedGlow);
                        int sheenMid = dark ? 0x18FFFFFF : 0x28FFFFFF;
                        cachedSheen = new LinearGradient(
                                -w * 0.22f, 0, w * 0.22f, h * 0.6f,
                                new int[]{0x00FFFFFF, sheenMid, 0x00FFFFFF},
                                new float[]{0f, 0.5f, 1f},
                                Shader.TileMode.CLAMP
                        );
                        sheenPaint.setShader(cachedSheen);
                    }

                    // Always draw the soft Telegram-Premium-style radial aura behind the emblem (0 allocs, 0 timers)
                    canvas.drawRect(0, 0, w, h, glowPaint);

                    // Subtle breathing halo behind the hero emblem when live pulse is enabled
                    if (livePulseActive && badgeIcon.getWidth() > 0) {
                        int pulseBase = livePulseColor != 0 ? livePulseColor : effAccent;
                        View parentRow = badgeIcon.getParent() instanceof View ? (View) badgeIcon.getParent() : null;
                        float cx = (parentRow != null ? parentRow.getLeft() : 0f) + badgeIcon.getLeft() + badgeIcon.getWidth() * 0.5f;
                        float cy = (parentRow != null ? parentRow.getTop() : 0f) + badgeIcon.getTop() + badgeIcon.getHeight() * 0.5f;
                        float baseR = Math.max(badgeIcon.getWidth(), badgeIcon.getHeight()) * 0.52f;
                        float breathe = 0.5f - 0.5f * (float) Math.cos(livePulsePhase * Math.PI * 2.0);
                        float haloR = baseR + dp(4f + 7f * breathe);
                        int fillAlpha = Math.round((dark ? 38f : 22f) * (0.45f + 0.55f * (1f - breathe)));
                        pulseHaloPaint.setColor(withAlpha(pulseBase, fillAlpha));
                        canvas.drawCircle(cx, cy, haloR, pulseHaloPaint);

                        float ringProgress = livePulsePhase;
                        float ringR = baseR + dp(2f) + dp(14f) * ringProgress;
                        int ringAlpha = Math.round((1f - ringProgress) * (dark ? 88f : 56f));
                        if (ringAlpha > 2) {
                            pulseRingPaint.setColor(withAlpha(pulseBase, ringAlpha));
                            canvas.drawCircle(cx, cy, ringR, pulseRingPaint);
                        }
                    }

                    if (!org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                            || org.colgram.core.ColgramDesignConfig.getNeonIntensity() == 0) {
                        return;
                    }

                    // Subtle architectural bottom tint only when user explicitly enables effects + neon
                    if (cachedWaveW != w || cachedWaveH != h || cachedWavePhase != wavePhase) {
                        cachedWaveW = w;
                        cachedWaveH = h;
                        cachedWavePhase = wavePhase;
                        float t = wavePhase * (float) (Math.PI * 2.0);
                        int steps = 20;
                        for (int layer = 0; layer < 2; layer++) {
                            float baseY = h - dp(layer == 0 ? 7f : 4f);
                            float amp = dp(layer == 0 ? 1.6f : 1.0f);
                            float phase = t + layer * 1.85f;
                            android.graphics.Path wp = cachedWavePaths[layer];
                            android.graphics.Path cp = cachedCrestPaths[layer];
                            wp.rewind();
                            cp.rewind();
                            wp.moveTo(0, h);
                            float y0 = baseY + (float) Math.sin(-phase) * amp;
                            wp.lineTo(0, y0);
                            cp.moveTo(0, y0);
                            float px = 0f;
                            float py = y0;
                            for (int i = 1; i <= steps; i++) {
                                float f = (float) i / steps;
                                float x = f * w;
                                float y = baseY + (float) Math.sin(f * Math.PI * (1.2 + layer * 0.25) - phase) * amp;
                                float mx = (px + x) * 0.5f;
                                float my = (py + y) * 0.5f;
                                wp.quadTo(px, py, mx, my);
                                cp.quadTo(px, py, mx, my);
                                px = x;
                                py = y;
                            }
                            wp.lineTo(w, py);
                            cp.lineTo(w, py);
                            wp.lineTo(w, h);
                            wp.close();
                        }
                    }

                    for (int layer = 0; layer < 2; layer++) {
                        int wAlpha = dark ? (layer == 0 ? 0x0A : 0x0D) : (layer == 0 ? 0x06 : 0x09);
                        wavePaint.setColor(withAlpha(effAccent, wAlpha));
                        canvas.drawPath(cachedWavePaths[layer], wavePaint);
                    }

                    if (sheenProgress >= 0f && sheenProgress <= 1f && cachedSheen != null) {
                        sheenMatrix.reset();
                        sheenMatrix.setTranslate(-w * 0.35f + sheenProgress * w * 1.7f, 0f);
                        cachedSheen.setLocalMatrix(sheenMatrix);
                        canvas.drawRect(0, 0, w, h, sheenPaint);
                    }

                    // Interactive subtle tap ring when card is tapped and menu effects are enabled
                    if (rippleProgress < 1f && rippleX >= 0f) {
                        float maxR = Math.max(w, h) * 0.65f;
                        float curR = maxR * rippleProgress;
                        int ra = Math.round((1f - rippleProgress) * (dark ? 40f : 28f));
                        ripplePaint.setColor(withAlpha(effAccent, ra));
                        canvas.drawCircle(rippleX, rippleY, curR, ripplePaint);
                    }
                }
            };
            card.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(18));
                }
            });
            card.setClipToOutline(true);
            card.setWillNotDraw(false);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(16), dp(16), dp(16), dp(15));
            card.setOnTouchListener((v, ev) -> {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    triggerRipple(ev.getX(), ev.getY());
                }
                return false;
            });
            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout topRow = new LinearLayout(context);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            badgeIcon = new ImageView(context);
            badgeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            badgeIcon.setPadding(dp(10), dp(10), dp(10), dp(10));
            badgeIcon.setColorFilter(Color.WHITE);
            topRow.addView(badgeIcon, LayoutHelper.createLinear(46, 46, Gravity.CENTER_VERTICAL, 0, 0, 14, 0));

            LinearLayout textCol = new LinearLayout(context);
            textCol.setOrientation(LinearLayout.VERTICAL);
            topRow.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f);
            titleView.setTypeface(AndroidUtilities.bold());
            titleView.setMaxLines(2);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            subtitleView = new TextView(context);
            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            subtitleView.setMaxLines(2);
            subtitleView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

            statusPill = new TextView(context);
            statusPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
            statusPill.setTypeface(AndroidUtilities.bold());
            statusPill.setPadding(dp(10), dp(4.5f), dp(10), dp(4.5f));
            statusPill.setMaxLines(1);
            statusPill.setMaxWidth(dp(140));
            statusPill.setEllipsize(TextUtils.TruncateAt.END);
            topRow.addView(statusPill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

            chipsScroll = new HorizontalScrollView(context);
            chipsScroll.setHorizontalScrollBarEnabled(false);
            chipsScroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
            chipsScroll.setClipToPadding(false);
            chipsRow = new LinearLayout(context);
            chipsRow.setOrientation(LinearLayout.HORIZONTAL);
            chipsRow.setGravity(Gravity.CENTER_VERTICAL);
            chipsScroll.addView(chipsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            card.addView(chipsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 11, 0, 0));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
                widthMeasureSpec = MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        private void triggerRipple(float x, float y) {
            if (!org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                    || org.colgram.core.ColgramDesignConfig.getNeonIntensity() == 0) {
                rippleProgress = 1f;
                rippleX = -1f;
                rippleY = -1f;
                if (rippleAnim != null) {
                    ValueAnimator a = rippleAnim;
                    rippleAnim = null;
                    a.removeAllUpdateListeners();
                    a.removeAllListeners();
                    a.cancel();
                }
                return;
            }
            rippleX = x;
            rippleY = y;
            if (rippleAnim != null) {
                ValueAnimator a = rippleAnim;
                rippleAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            rippleAnim = ValueAnimator.ofFloat(0f, 1f);
            rippleAnim.setDuration(520L);
            rippleAnim.setInterpolator(new DecelerateInterpolator());
            rippleAnim.addUpdateListener(a -> {
                rippleProgress = (float) a.getAnimatedValue();
                card.invalidate();
            });
            rippleAnim.start();
        }

        private void triggerOneShotSheen() {
            if (sheenPlayed || !canRunRichMotion(getContext())
                    || org.colgram.core.ColgramDesignConfig.getNeonIntensity() == 0) {
                return;
            }
            sheenPlayed = true;
            if (sheenAnim != null) {
                ValueAnimator a = sheenAnim;
                sheenAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            sheenAnim = ValueAnimator.ofFloat(0f, 1f);
            sheenAnim.setDuration(720L);
            sheenAnim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
            sheenAnim.addUpdateListener(a -> {
                sheenProgress = (float) a.getAnimatedValue();
                card.invalidate();
            });
            sheenAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    if (sheenAnim != animation) {
                        return;
                    }
                    sheenProgress = -1f;
                    ValueAnimator a = sheenAnim;
                    sheenAnim = null;
                    if (a != null) {
                        a.removeAllUpdateListeners();
                        a.removeAllListeners();
                    }
                    card.invalidate();
                }

                @Override
                public void onAnimationCancel(android.animation.Animator animation) {
                    if (sheenAnim != animation) {
                        return;
                    }
                    sheenProgress = -1f;
                    ValueAnimator a = sheenAnim;
                    sheenAnim = null;
                    if (a != null) {
                        a.removeAllUpdateListeners();
                        a.removeAllListeners();
                    }
                }
            });
            sheenAnim.start();
        }

        /** Plays a single subtle one-shot halo pulse behind the hero emblem when a feature/bypass transitions active (0 idle loops). */
        public void setLivePulse(boolean active, int accentColor) {
            boolean becameActive = active && !livePulseActive;
            boolean colorChanged = (livePulseColor != accentColor);
            livePulseActive = active;
            livePulseColor = accentColor;
            if (becameActive || (active && colorChanged)) {
                syncLivePulseAnim();
            } else if (!active && livePulseAnim != null) {
                syncLivePulseAnim();
            }
        }

        private void syncLivePulseAnim() {
            boolean shouldRun = livePulseActive
                    && isAttachedToWindow()
                    && getVisibility() == VISIBLE
                    && getWindowVisibility() == VISIBLE
                    && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                    && canRunRichMotion(getContext());
            if (shouldRun) {
                if (livePulseAnim == null) {
                    lastPulseFrameMs = 0L;
                    livePulseAnim = ValueAnimator.ofFloat(0f, 1f);
                    livePulseAnim.setDuration(900L);
                    livePulseAnim.setRepeatCount(1);
                    livePulseAnim.setRepeatMode(ValueAnimator.REVERSE);
                    livePulseAnim.setInterpolator(new LinearInterpolator());
                    livePulseAnim.addUpdateListener(a -> {
                        Context c = getContext();
                        if (!isAttachedToWindow() || !canRunRichMotion(c)) {
                            syncLivePulseAnim();
                            return;
                        }
                        long stepMs = Math.max(24L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(c));
                        long nowMs = android.os.SystemClock.uptimeMillis();
                        if (nowMs - lastPulseFrameMs < stepMs) {
                            return;
                        }
                        lastPulseFrameMs = nowMs;
                        livePulsePhase = (float) a.getAnimatedValue();
                        card.invalidate();
                    });
                    livePulseAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            if (livePulseAnim == animation) {
                                ValueAnimator a = livePulseAnim;
                                livePulseAnim = null;
                                if (a != null) {
                                    a.removeAllUpdateListeners();
                                    a.removeAllListeners();
                                }
                            }
                            livePulsePhase = livePulseActive ? 0.28f : 0f;
                            if (isAttachedToWindow()) {
                                card.invalidate();
                            }
                        }

                        @Override
                        public void onAnimationCancel(android.animation.Animator animation) {
                            if (livePulseAnim == animation) {
                                ValueAnimator a = livePulseAnim;
                                livePulseAnim = null;
                                if (a != null) {
                                    a.removeAllUpdateListeners();
                                    a.removeAllListeners();
                                }
                            }
                        }
                    });
                    livePulseAnim.start();
                }
            } else {
                ValueAnimator a = livePulseAnim;
                livePulseAnim = null;
                if (a != null) {
                    a.removeAllUpdateListeners();
                    a.removeAllListeners();
                    a.cancel();
                }
                livePulsePhase = livePulseActive ? 0.28f : 0f;
                if (isAttachedToWindow()) {
                    card.invalidate();
                }
            }
        }

        private void syncWaveAnim(boolean visible) {
            // Static crisp wave phase (0.35f) -> 0 invalidations/sec, 0% idle GPU/CPU drain.
            if (waveAnim != null) {
                ValueAnimator a = waveAnim;
                waveAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            wavePhase = 0.35f;
            if (!visible && sheenAnim != null) {
                ValueAnimator a = sheenAnim;
                sheenAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
                sheenProgress = -1f;
            }
            syncLivePulseAnim();
            if (visible && isAttachedToWindow()) {
                card.invalidate();
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (getParent() instanceof RecyclerListView) {
                attachDynamicListAnimations((RecyclerListView) getParent());
            }
            syncWaveAnim(getVisibility() == VISIBLE && getWindowVisibility() == VISIBLE);
            if (getVisibility() == VISIBLE && getWindowVisibility() == VISIBLE) {
                triggerOneShotSheen();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            sheenPlayed = false;
            if (sheenAnim != null) {
                ValueAnimator a = sheenAnim;
                sheenAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            sheenProgress = -1f;
            if (waveAnim != null) {
                ValueAnimator a = waveAnim;
                waveAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            if (livePulseAnim != null) {
                ValueAnimator a = livePulseAnim;
                livePulseAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            livePulsePhase = 0f;
            if (rippleAnim != null) {
                ValueAnimator a = rippleAnim;
                rippleAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            syncWaveAnim(visibility == VISIBLE && getVisibility() == VISIBLE);
        }

        @Override
        protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            syncWaveAnim(visibility == VISIBLE && getWindowVisibility() == VISIBLE);
        }

        /** Re-applies Light / Dark / Cyber styling on live theme switch. */
        public void updateTheme() {
            if (lastIconRes != 0) {
                bind(lastIconRes, currentAccent, lastTitle, lastSubtitle, lastPill, lastChips);
            }
        }

        public void bind(int iconRes, int accentColor, String title, String subtitle, String pillText, String... chips) {
            lastIconRes = iconRes;
            currentAccent = accentColor;
            lastTitle = title;
            lastSubtitle = subtitle;
            lastPill = pillText;
            lastChips = chips;

            boolean dark = Theme.isCurrentThemeDark();
            boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
            int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
            int effectiveAccent = cyber
                    ? 0xFFFF3344
                    : ((customAccent != 0 && (accentColor == COLOR_BLUE || accentColor == COLOR_CYAN))
                            ? (0xFF000000 | customAccent) : accentColor);
            setBackgroundColor(Color.TRANSPARENT);

            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            boolean effectsOn = org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                    && org.colgram.core.ColgramDesignConfig.getNeonIntensity() > 0;
            int surfaceCol = Theme.getColor(Theme.key_windowBackgroundWhite);
            if ((surfaceCol >>> 24) < 0xE0) {
                surfaceCol = pal.cardSurface;
            }
            if (!effectsOn && rippleAnim != null) {
                ValueAnimator a = rippleAnim;
                rippleAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
                rippleProgress = 1f;
                rippleX = -1f;
                rippleY = -1f;
            }
            int titleCol = pal.textPrimary;
            int subCol = pal.textSecondary;
            int pillBgCol = withAlpha(effectiveAccent, dark ? 0x26 : 0x16);
            int pillTextCol = cyber ? 0xFFFFB4BE : (dark ? lighten(effectiveAccent, 0.28f) : darken(effectiveAccent, 0.14f));
            int chipBgCol = pal.chipSurface;
            int chipTextCol = pal.textSecondary;

            titleCol = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(
                    titleCol, surfaceCol, 0xFFF8FAFC, 0xFF111820, 7.0);
            subCol = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(
                    subCol, surfaceCol, 0xFFD0DAE5, 0xFF42505E, 4.5);
            chipTextCol = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurface(
                    chipTextCol, chipBgCol, 0xFFD0DAE5, 0xFF42505E, 4.5);
            int pillEffectiveBg = org.colgram.core.ColgramThemePolicy.compositeOver(pillBgCol, surfaceCol);
            pillTextCol = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    pillTextCol, pillEffectiveBg, 0xFFF8FAFC, 0xFF14181E, 4.5);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(surfaceCol);
            bg.setCornerRadius(dp(18));
            int subtleRim = dark ? 0x14FFFFFF : 0x0C000000;
            bg.setStroke(1, subtleRim);
            card.setBackground(bg);

            int effectiveIconRes = (!ColgramBuildFlags.KOLITI_ENABLED
                    && iconRes == org.telegram.messenger.R.drawable.koliti_avatar)
                    ? org.telegram.messenger.R.drawable.colgram_brand_logo
                    : iconRes;
            boolean fullColorAsset = (ColgramBuildFlags.KOLITI_ENABLED
                    && effectiveIconRes == org.telegram.messenger.R.drawable.koliti_avatar)
                    || effectiveIconRes == org.telegram.messenger.R.drawable.colgram_brand_logo;
            if (fullColorAsset) {
                GradientDrawable badgeBg = new GradientDrawable();
                badgeBg.setColor(withAlpha(effectiveAccent, dark ? 0x24 : 0x16));
                badgeBg.setCornerRadius(dp(23));
                badgeBg.setStroke(dp(1.2f), withAlpha(effectiveAccent, dark ? 0x55 : 0x35));
                badgeIcon.setBackground(badgeBg);
                badgeIcon.clearColorFilter();
                badgeIcon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                badgeIcon.setPadding(dp(2f), dp(2f), dp(2f), dp(2f));
                badgeIcon.setImageResource(effectiveIconRes);
            } else {
                int[] grad = resolveSquircleGradient(effectiveAccent);
                int iconInk = org.colgram.core.ColgramThemePolicy.contrastInkOn(grad[0]);
                badgeIcon.setBackground(createTelegramSquircleDrawable(effectiveAccent, 14f));
                badgeIcon.setColorFilter(iconInk, android.graphics.PorterDuff.Mode.SRC_IN);
                badgeIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                badgeIcon.setPadding(dp(10.5f), dp(10.5f), dp(10.5f), dp(10.5f));
                badgeIcon.setImageResource(effectiveIconRes);
            }

            titleView.setTextColor(titleCol);
            titleView.setText(title);
            subtitleView.setTextColor(subCol);
            subtitleView.setText(subtitle);
            subtitleView.setVisibility(TextUtils.isEmpty(subtitle) ? GONE : VISIBLE);

            if (TextUtils.isEmpty(pillText)) {
                statusPill.setVisibility(GONE);
            } else {
                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setCornerRadius(dp(999));
                pillBg.setColor(pillBgCol);
                statusPill.setBackground(pillBg);
                statusPill.setTextColor(pillTextCol);
                statusPill.setText(pillText);
                statusPill.setVisibility(VISIBLE);
            }

            chipsRow.removeAllViews();
            int chipCount = 0;
            if (chips != null) {
                for (String c : chips) {
                    if (TextUtils.isEmpty(c)) continue;
                    boolean firstChip = (chipCount == 0);
                    TextView chip = new TextView(getContext());
                    chip.setText(c);
                    chip.setTextColor(firstChip ? pillTextCol : chipTextCol);
                    chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                    chip.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
                    chip.setSingleLine(true);
                    chip.setGravity(Gravity.CENTER);
                    chip.setMinHeight(dp(27));
                    chip.setPadding(dp(10), dp(4), dp(10), dp(4));
                    GradientDrawable chipBg = new GradientDrawable();
                    chipBg.setCornerRadius(dp(9.5f));
                    chipBg.setColor(firstChip ? withAlpha(effectiveAccent, dark ? 0x20 : 0x12) : chipBgCol);
                    chip.setBackground(chipBg);
                    chipsRow.addView(chip, LayoutHelper.createLinear(
                            LayoutHelper.WRAP_CONTENT, 27, Gravity.CENTER_VERTICAL,
                            chipCount == 0 ? 0 : 6, 0, 0, 0));
                    chipCount++;
                }
            }
            chipsScroll.setVisibility(chipCount == 0 ? GONE : VISIBLE);
            cachedGlowAccent = 0; // refresh subtle radial tint cleanly
            syncLivePulseAnim();
            card.invalidate();
        }
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int blendDark(int fg, int bg, float fgWeight) {
        float inv = 1f - fgWeight;
        int r = Math.min(255, Math.round(Color.red(fg) * fgWeight + Color.red(bg) * inv));
        int g = Math.min(255, Math.round(Color.green(fg) * fgWeight + Color.green(bg) * inv));
        int b = Math.min(255, Math.round(Color.blue(fg) * fgWeight + Color.blue(bg) * inv));
        return Color.rgb(r, g, b);
    }

    private static int lighten(int color, float factor) {
        int r = Math.min(255, Math.round(Color.red(color) + (255 - Color.red(color)) * factor));
        int g = Math.min(255, Math.round(Color.green(color) + (255 - Color.green(color)) * factor));
        int b = Math.min(255, Math.round(Color.blue(color) + (255 - Color.blue(color)) * factor));
        return Color.rgb(r, g, b);
    }

    private static int darken(int color, float factor) {
        float scale = 1f - factor;
        return Color.rgb(
                Math.max(0, Math.round(Color.red(color) * scale)),
                Math.max(0, Math.round(Color.green(color) * scale)),
                Math.max(0, Math.round(Color.blue(color) * scale))
        );
    }
}
