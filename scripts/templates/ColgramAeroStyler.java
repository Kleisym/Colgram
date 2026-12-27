package org.telegram.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

/**
 * Flagship Obsidian / Porcelain / Cyber Visual Design System for Colgram:
 * - Unified Light / Dark / Cyber surface, border, and WCAG-AA semantic tokens
 * - Zero-allocation Matrix-animated hairline strips & badge shaders
 * - Unified double-border-free BottomSheet chrome with edge-to-edge nav tint
 * - RTL-safe, Cyber-aware DialogCell row decorations
 */
public final class ColgramAeroStyler {

    public static final class Palette {
        public final boolean dark;
        public final boolean cyber;
        public final int sheetBgTop;
        public final int sheetBgBottom;
        public final int cardSurface;
        public final int cardElevated;
        public final int inputSurface;
        public final int chipSurface;
        public final int borderSubtle;
        public final int borderAccent;
        public final int textPrimary;
        public final int textSecondary;
        public final int accentPrimary;
        public final int onAccentPrimary;
        public final int accentSecondary;
        public final int accentSoft;
        public final int semanticEmerald;
        public final int semanticAmber;
        public final int semanticCyan;
        public final int semanticCrimson;

        private Palette(
                boolean dark, boolean cyber,
                int sheetBgTop, int sheetBgBottom, int cardSurface, int cardElevated,
                int inputSurface, int chipSurface, int borderSubtle, int borderAccent,
                int textPrimary, int textSecondary, int accentPrimary, int onAccentPrimary, int accentSecondary, int accentSoft,
                int semanticEmerald, int semanticAmber, int semanticCyan, int semanticCrimson
        ) {
            this.dark = dark;
            this.cyber = cyber;
            this.sheetBgTop = sheetBgTop;
            this.sheetBgBottom = sheetBgBottom;
            this.cardSurface = cardSurface;
            this.cardElevated = cardElevated;
            this.inputSurface = inputSurface;
            this.chipSurface = chipSurface;
            this.borderSubtle = borderSubtle;
            this.borderAccent = borderAccent;
            this.textPrimary = textPrimary;
            this.textSecondary = textSecondary;
            this.accentPrimary = accentPrimary;
            this.onAccentPrimary = onAccentPrimary;
            this.accentSecondary = accentSecondary;
            this.accentSoft = accentSoft;
            this.semanticEmerald = semanticEmerald;
            this.semanticAmber = semanticAmber;
            this.semanticCyan = semanticCyan;
            this.semanticCrimson = semanticCrimson;
        }

        public static Palette resolve() {
            return resolve(null);
        }

        public static Palette resolve(Theme.ResourcesProvider rp) {
            boolean dark = rp != null ? rp.isDark() : Theme.isCurrentThemeDark();
            boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();

            int customSurface = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();
            if (customSurface != 0) {
                dark = org.colgram.core.ColgramThemePolicy.isDarkColor(customSurface);
                if (!dark) cyber = false;
            }

            int sheetBgTop, sheetBgBottom, cardSurface, cardElevated, inputSurface, chipSurface;
            int borderSubtle, borderAccent, textPrimary, textSecondary;
            int accentPrimary, accentSecondary, accentSoft;
            int semanticEmerald, semanticAmber, semanticCyan, semanticCrimson;

            int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();

            if (cyber) {
                sheetBgTop = 0xFF101116; sheetBgBottom = 0xFF101116;
                cardSurface = 0xFF161820; cardElevated = 0xFF1C1F2A;
                inputSurface = 0xFF1B1E28; chipSurface = 0xFF212430;
                borderSubtle = 0x1AFFFFFF; borderAccent = 0x52FF3344;
                textPrimary = 0xFFF8FAFC; textSecondary = 0xFFA1A8B8;
                accentPrimary = 0xFFFF3344; accentSecondary = 0xFFFF6B7A; accentSoft = 0x26FF3344;
                semanticEmerald = 0xFF34C759; semanticAmber = 0xFFFFB340; semanticCyan = 0xFF5AC8FA; semanticCrimson = 0xFFFF5A66;
            } else if (dark) {
                int tgGray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
                int tgWhite = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
                int tgDialog = Theme.getColor(Theme.key_dialogBackground, rp);
                int tgText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                int tgSub = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                int tgDivider = Theme.getColor(Theme.key_divider, rp);
                int tgAccent = resolveThemeAccent(rp, true, false, customAccent);
                int baseBg = (customSurface == 0 && (tgGray >>> 24) >= 0xE0) ? (0xFF000000 | tgGray) : 0xFF14181F;
                int baseCard = (customSurface == 0 && (tgWhite >>> 24) >= 0xE0) ? (0xFF000000 | tgWhite) : 0xFF1C242F;
                if (customSurface == 0 && baseCard == baseBg) {
                    baseCard = blendRgb(baseBg, 0xFFFFFFFF, 0.055f);
                }
                int baseDialog = (customSurface == 0 && (tgDialog >>> 24) >= 0xE0) ? (0xFF000000 | tgDialog) : baseCard;
                sheetBgTop = baseDialog;
                sheetBgBottom = baseDialog;
                cardSurface = baseCard;
                cardElevated = blendRgb(baseCard, 0xFFFFFFFF, 0.045f);
                inputSurface = blendRgb(baseDialog, 0xFFFFFFFF, 0.06f);
                chipSurface = blendRgb(baseCard, 0xFFFFFFFF, 0.075f);
                borderSubtle = (tgDivider != 0) ? tgDivider : 0x16FFFFFF;
                borderAccent = (tgAccent & 0x00FFFFFF) | 0x44000000;
                textPrimary = (customSurface == 0 && (tgText >>> 24) >= 0xE0) ? (0xFF000000 | tgText) : 0xFFF3F6FC;
                textSecondary = (customSurface == 0 && (tgSub >>> 24) >= 0xE0) ? (0xFF000000 | tgSub) : 0xFF8C9AA8;
                accentPrimary = tgAccent;
                accentSecondary = blendRgb(tgAccent, 0xFFFFFFFF, 0.22f);
                accentSoft = (tgAccent & 0x00FFFFFF) | 0x24000000;
                semanticEmerald = 0xFF34C759; semanticAmber = 0xFFFFB340; semanticCyan = 0xFF5AC8FA; semanticCrimson = 0xFFFF5A66;
            } else {
                int tgGray = Theme.getColor(Theme.key_windowBackgroundGray, rp);
                int tgWhite = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
                int tgDialog = Theme.getColor(Theme.key_dialogBackground, rp);
                int tgText = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp);
                int tgSub = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, rp);
                int tgDivider = Theme.getColor(Theme.key_divider, rp);
                int tgAccent = resolveThemeAccent(rp, false, false, customAccent);
                int baseBg = (customSurface == 0 && (tgGray >>> 24) >= 0xE0) ? (0xFF000000 | tgGray) : 0xFFF0F2F5;
                int baseCard = (customSurface == 0 && (tgWhite >>> 24) >= 0xE0) ? (0xFF000000 | tgWhite) : 0xFFFFFFFF;
                int baseDialog = (customSurface == 0 && (tgDialog >>> 24) >= 0xE0) ? (0xFF000000 | tgDialog) : baseCard;
                sheetBgTop = baseDialog;
                sheetBgBottom = baseDialog;
                cardSurface = baseCard;
                cardElevated = blendRgb(baseBg, 0xFF000000, 0.025f);
                inputSurface = blendRgb(baseBg, 0xFF000000, 0.03f);
                chipSurface = blendRgb(baseBg, 0xFF000000, 0.045f);
                borderSubtle = (tgDivider != 0) ? tgDivider : 0x14000000;
                borderAccent = (tgAccent & 0x00FFFFFF) | 0x30000000;
                textPrimary = (customSurface == 0 && (tgText >>> 24) >= 0xE0) ? (0xFF000000 | tgText) : 0xFF111820;
                textSecondary = (customSurface == 0 && (tgSub >>> 24) >= 0xE0) ? (0xFF000000 | tgSub) : 0xFF6B7885;
                accentPrimary = tgAccent;
                accentSecondary = blendRgb(tgAccent, 0xFF000000, 0.10f);
                accentSoft = (tgAccent & 0x00FFFFFF) | 0x16000000;
                semanticEmerald = 0xFF248A3D; semanticAmber = 0xFFB25000; semanticCyan = 0xFF0071A4; semanticCrimson = 0xFFD70015;
            }

            if (customSurface != 0) {
                if (dark) {
                    sheetBgBottom = customSurface;
                    sheetBgTop = blendRgb(customSurface, 0xFFFFFFFF, 0.035f);
                    cardSurface = blendRgb(customSurface, 0xFFFFFFFF, 0.06f);
                    cardElevated = blendRgb(customSurface, 0xFFFFFFFF, 0.095f);
                    inputSurface = blendRgb(customSurface, 0xFFFFFFFF, 0.08f);
                    chipSurface = blendRgb(customSurface, 0xFFFFFFFF, 0.11f);
                } else {
                    sheetBgTop = 0xFFFFFFFF;
                    sheetBgBottom = 0xFFFFFFFF;
                    cardSurface = 0xFFFFFFFF;
                    cardElevated = blendRgb(customSurface, 0xFF000000, 0.03f);
                    inputSurface = blendRgb(customSurface, 0xFF000000, 0.04f);
                    chipSurface = blendRgb(customSurface, 0xFF000000, 0.055f);
                }
            }

            if (customAccent != 0) {
                accentPrimary = customAccent;
                accentSecondary = dark ? blendRgb(customAccent, 0xFFFFFFFF, 0.24f) : blendRgb(customAccent, 0xFF000000, 0.12f);
                accentSoft = (customAccent & 0x00FFFFFF) | ((dark ? 0x26 : 0x16) << 24);
                borderAccent = (customAccent & 0x00FFFFFF) | ((dark ? 0x52 : 0x38) << 24);
            }

            // Guarantee WCAG AA contrast across custom / mid-grey / native Telegram surfaces so text & semantic
            // accents remain crisp on Day, Night, Dark Blue, Cyber, and custom themes without stock-blue leaks.
            textPrimary = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurfaces(
                    textPrimary, cardSurface, sheetBgBottom, 0xFFF8FAFC, 0xFF111820, 7.0);
            textSecondary = org.colgram.core.ColgramThemePolicy.ensureReadableOnSurfaces(
                    textSecondary, cardSurface, sheetBgBottom, 0xFFD0DAE5, 0xFF42505E, 4.5);
            int accentBase = (accentPrimary != 0)
                    ? (0xFF000000 | accentPrimary)
                    : resolveThemeAccent(rp, dark, cyber, customAccent);
            int accentFallbackLight = cyber
                    ? 0xFFFF6B7A
                    : blendRgb(accentBase, 0xFFFFFFFF, 0.35f);
            int accentFallbackDark = cyber
                    ? 0xFFCC2233
                    : org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(accentBase);
            if (accentFallbackDark == 0) {
                accentFallbackDark = 0xFF111820;
            }
            accentPrimary = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    accentPrimary, cardSurface, accentFallbackLight, accentFallbackDark, 4.5);
            accentSecondary = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    accentSecondary, cardSurface, blendRgb(accentFallbackLight, 0xFFFFFFFF, 0.15f), accentFallbackDark, 4.5);
            semanticEmerald = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    semanticEmerald, cardSurface, 0xFF5CE0A8, 0xFF047857, 4.5);
            semanticAmber = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    semanticAmber, cardSurface, 0xFFFCD34D, 0xFFB45309, 4.5);
            semanticCyan = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    semanticCyan, cardSurface, 0xFF7DD3FC, 0xFF0369A1, 4.5);
            semanticCrimson = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(
                    semanticCrimson, cardSurface, 0xFFFF8290, 0xFFBE123C, 4.5);
            int onAccentPrimary = org.colgram.core.ColgramThemePolicy.contrastInkOn(accentPrimary);

            return new Palette(
                    dark, cyber,
                    sheetBgTop, sheetBgBottom, cardSurface, cardElevated,
                    inputSurface, chipSurface, borderSubtle, borderAccent,
                    textPrimary, textSecondary, accentPrimary, onAccentPrimary, accentSecondary, accentSoft,
                    semanticEmerald, semanticAmber, semanticCyan, semanticCrimson
            );
        }

        private static int resolveThemeAccent(Theme.ResourcesProvider rp, boolean dark, boolean cyber, int customAccent) {
            if (customAccent != 0) {
                return 0xFF000000 | customAccent;
            }
            if (cyber) {
                return 0xFFFF3344;
            }
            int tgAccent = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            if ((tgAccent >>> 24) < 0xE0) {
                tgAccent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
            }
            if ((tgAccent >>> 24) < 0xE0) {
                tgAccent = Theme.getColor(Theme.key_chats_actionBackground, rp);
            }
            if ((tgAccent >>> 24) < 0xE0) {
                tgAccent = Theme.getColor(Theme.key_telegram_color, rp);
            }
            if ((tgAccent >>> 24) >= 0xE0) {
                return 0xFF000000 | tgAccent;
            }
            return dark ? 0xFFF8FAFC : 0xFF111820;
        }

        private static int blendRgb(int base, int target, float amount) {
            int br = (base >> 16) & 0xFF, bg = (base >> 8) & 0xFF, bb = base & 0xFF;
            int tr = (target >> 16) & 0xFF, tg = (target >> 8) & 0xFF, tb = target & 0xFF;
            int r = Math.max(0, Math.min(255, Math.round(br + (tr - br) * amount)));
            int g = Math.max(0, Math.min(255, Math.round(bg + (tg - bg) * amount)));
            int b = Math.max(0, Math.min(255, Math.round(bb + (tb - bb) * amount)));
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

    private static final int MAX_AVATAR_DECODE_PX = 256;
    private static volatile String cachedKolitiAvatarKey = "";
    private static volatile android.graphics.Bitmap cachedKolitiAvatarBitmap;
    private static volatile String inflightAvatarKey = "";
    private static final java.util.Set<java.lang.ref.WeakReference<android.widget.ImageView>> pendingAvatarTargets =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private static Bitmap decodeSampledFile(java.io.File f, int maxSidePx) {
        if (f == null || !f.isFile() || f.length() <= 0) return null;
        try {
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / sample > maxSidePx || bounds.outHeight / sample > maxSidePx) {
                sample *= 2;
            }
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inSampleSize = Math.max(1, sample);
            return android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void scheduleCustomAvatarLoad(final Context appCtx, final String customPath) {
        if (appCtx == null || customPath == null || customPath.isEmpty()) return;
        if (customPath.equals(inflightAvatarKey)) return;
        inflightAvatarKey = customPath;
        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
            Bitmap loaded = null;
            String loadedKey = "";
            try {
                java.io.File f = new java.io.File(customPath);
                if (f.isFile() && f.length() > 0) {
                    String key = f.getAbsolutePath() + "@" + f.lastModified();
                    if (key.equals(cachedKolitiAvatarKey) && cachedKolitiAvatarBitmap != null && !cachedKolitiAvatarBitmap.isRecycled()) {
                        loaded = cachedKolitiAvatarBitmap;
                        loadedKey = key;
                    } else {
                        loaded = decodeSampledFile(f, MAX_AVATAR_DECODE_PX);
                        if (loaded != null) {
                            loadedKey = key;
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (customPath.equals(inflightAvatarKey)) {
                    inflightAvatarKey = "";
                }
            }
            if (loaded != null) {
                cachedKolitiAvatarKey = loadedKey;
                cachedKolitiAvatarBitmap = loaded;
                final Bitmap ready = loaded;
                AndroidUtilities.runOnUIThread(() -> {
                    java.util.ArrayList<android.widget.ImageView> targets = new java.util.ArrayList<>();
                    synchronized (pendingAvatarTargets) {
                        java.util.Iterator<java.lang.ref.WeakReference<android.widget.ImageView>> it = pendingAvatarTargets.iterator();
                        while (it.hasNext()) {
                            android.widget.ImageView target = it.next().get();
                            it.remove();
                            if (target != null) targets.add(target);
                        }
                    }
                    for (android.widget.ImageView target : targets) {
                        if (Boolean.TRUE.equals(target.getTag(0x636f6c19)) && !ready.isRecycled()) {
                            target.setImageBitmap(ready);
                        }
                    }
                });
            }
        });
    }

    /** Loads the user's custom Koliti avatar (if configured) or falls back cleanly to built-in koliti_avatar. */
    public static android.graphics.Bitmap loadKolitiAvatarBitmap(Context ctx) {
        if (ctx == null) return null;
        if (!ColgramBuildFlags.KOLITI_ENABLED) {
            String brandKey = "res:colgram_brand_logo";
            if (brandKey.equals(cachedKolitiAvatarKey) && cachedKolitiAvatarBitmap != null && !cachedKolitiAvatarBitmap.isRecycled()) {
                return cachedKolitiAvatarBitmap;
            }
            try {
                android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeResource(
                        ctx.getResources(), org.telegram.messenger.R.drawable.colgram_brand_logo);
                if (bmp != null) {
                    cachedKolitiAvatarKey = brandKey;
                    cachedKolitiAvatarBitmap = bmp;
                }
                return bmp;
            } catch (Throwable ignored) {
                return null;
            }
        }
        String customPath = org.colgram.core.ColgramDesignConfig.getKolitiCustomAvatarPath();
        String path = customPath == null ? "" : customPath;
        if (!path.isEmpty()) {
            String curKey = cachedKolitiAvatarKey;
            if (curKey.startsWith(path + "@") && cachedKolitiAvatarBitmap != null && !cachedKolitiAvatarBitmap.isRecycled()) {
                return cachedKolitiAvatarBitmap;
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                // Never stall the UI thread with File.isFile() or unbounded BitmapFactory.decodeFile().
                scheduleCustomAvatarLoad(ctx.getApplicationContext(), path);
            } else {
                java.io.File f = new java.io.File(path);
                if (f.isFile() && f.length() > 0) {
                    String key = f.getAbsolutePath() + "@" + f.lastModified();
                    if (key.equals(cachedKolitiAvatarKey) && cachedKolitiAvatarBitmap != null && !cachedKolitiAvatarBitmap.isRecycled()) {
                        return cachedKolitiAvatarBitmap;
                    }
                    android.graphics.Bitmap bmp = decodeSampledFile(f, MAX_AVATAR_DECODE_PX);
                    if (bmp != null) {
                        cachedKolitiAvatarKey = key;
                        cachedKolitiAvatarBitmap = bmp;
                        return bmp;
                    }
                }
            }
        }
        String defKey = "res:koliti_avatar";
        if (defKey.equals(cachedKolitiAvatarKey) && cachedKolitiAvatarBitmap != null && !cachedKolitiAvatarBitmap.isRecycled()) {
            return cachedKolitiAvatarBitmap;
        }
        try {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeResource(
                    ctx.getResources(), org.telegram.messenger.R.drawable.koliti_avatar);
            if (path.isEmpty()) {
                cachedKolitiAvatarKey = defKey;
                cachedKolitiAvatarBitmap = bmp;
            }
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void invalidateKolitiAvatarCache() {
        cachedKolitiAvatarKey = "";
        cachedKolitiAvatarBitmap = null;
        inflightAvatarKey = "";
    }

    public static void applyKolitiAvatar(android.widget.ImageView iv) {
        if (iv == null) return;
        if (!ColgramBuildFlags.KOLITI_ENABLED) {
            iv.setTag(0x636f6c19, Boolean.FALSE);
            iv.setImageResource(org.telegram.messenger.R.drawable.colgram_brand_logo);
        } else {
            String customPath = org.colgram.core.ColgramDesignConfig.getKolitiCustomAvatarPath();
            boolean hasCustom = customPath != null && !customPath.isEmpty();
            android.graphics.Bitmap bmp = loadKolitiAvatarBitmap(iv.getContext());
            if (bmp != null) {
                iv.setImageBitmap(bmp);
            } else {
                iv.setImageResource(org.telegram.messenger.R.drawable.koliti_avatar);
            }
            if (hasCustom && !cachedKolitiAvatarKey.startsWith(customPath + "@")) {
                iv.setTag(0x636f6c19, Boolean.TRUE);
                synchronized (pendingAvatarTargets) {
                    pendingAvatarTargets.add(new java.lang.ref.WeakReference<>(iv));
                }
                scheduleCustomAvatarLoad(iv.getContext() != null ? iv.getContext().getApplicationContext() : null, customPath);
            } else {
                iv.setTag(0x636f6c19, Boolean.FALSE);
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    int w = view.getWidth();
                    int h = view.getHeight();
                    if (w > 0 && h > 0) {
                        outline.setOval(0, 0, w, h);
                    }
                }
            });
            iv.setClipToOutline(true);
        }
    }

    private static final Paint ROW_CARD_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint ROW_STROKE_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint ROW_ACCENT_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF ROW_RECT = new RectF();
    private static final RectF ROW_BAR_RECT = new RectF();

    // Cached geometry & state palette for DialogCell rows keyed by (designRev, dark, cyber, density)
    private static long cachedRowRev = Long.MIN_VALUE;
    private static boolean cachedRowDark;
    private static boolean cachedRowCyber;
    private static float cachedRowDensity = -1f;
    private static int cachedRowCardStyle;
    private static float cachedRowRadius;
    private static float cachedRowPadX;
    private static float cachedRowPadY;
    private static float cachedRowStrokeW;
    private static float cachedRowBarInsetTop;
    private static float cachedRowBarThin;
    private static float cachedRowBarThick;
    private static float cachedRowBarRadius;
    private static float cachedRowNeonMul;
    private static int cachedRowBgSel;
    private static int cachedRowStrokeSel;
    private static int cachedRowBgNeon;
    private static int cachedRowStrokeNeonPinned;
    private static int cachedRowStrokeNeonNormal;
    private static int cachedRowBgPinned;
    private static int cachedRowStrokePinned;
    private static int cachedRowBgNormal;
    private static int cachedRowStrokeNormal;
    private static int cachedRowAccentActive;
    private static int cachedRowAccentIdle;

    // Cached immutable origin-anchored badge shader + Paint (0 local-matrix mutations & 0 allocations per DialogCell)
    private static LinearGradient cachedBadgeShader;
    private static boolean cachedBadgeCyber;
    private static boolean cachedBadgeDark;
    private static int cachedBadgeAccent;
    private static final Paint AERO_BADGE_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static ColorFilter cachedBadgeColorFilter;
    private static int cachedBadgeAlpha = -1;

    static {
        ROW_STROKE_PAINT.setStyle(Paint.Style.STROKE);
        ROW_STROKE_PAINT.setStrokeWidth(Math.max(1f, AndroidUtilities.dpf2(0.75f)));
    }

    private ColgramAeroStyler() {}

    /**
     * Applies native Telegram 12.x BottomSheet chrome: clean solid dialog surface,
     * crisp 24dp top corners without artificial outer stroke borders, and edge-to-edge
     * navigation bar tinting across Day, Night, Dark Blue, Cyber, and custom themes.
     */
    public static void applyFlagshipSheetChrome(BottomSheet sheet, View root, Palette p) {
        if (sheet == null || root == null || p == null) return;
        sheet.setApplyTopPadding(false);
        sheet.setApplyBottomPadding(false);
        try {
            sheet.setBackgroundColor(Color.TRANSPARENT);
        } catch (Throwable ignored) {}
        try {
            sheet.fixNavigationBar(p.sheetBgBottom);
        } catch (Throwable ignored) {}
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(p.sheetBgTop);
        bg.setCornerRadii(new float[]{dp(24), dp(24), dp(24), dp(24), 0, 0, 0, 0});
        root.setBackground(bg);
        if (Build.VERSION.SDK_INT >= 21) {
            root.setElevation(dp(12));
        }
    }

    /**
     * Installs a razor-thin zero-allocation animated accent hairline along the bottom edge of
     * DialogsActivity's ActionBar.
     */
    public static void installDialogsAeroHeader(final DialogsActivity fragment, final ActionBar actionBar) {
        if (fragment == null || actionBar == null) return;
        android.os.Bundle args = fragment.getArguments();
        if (args != null && (args.getBoolean("onlySelect", false) || args.getInt("folderId", 0) != 0)) return;
        if (Boolean.TRUE.equals(actionBar.getTag(0x636f6c11))) return;
        actionBar.setTag(0x636f6c11, Boolean.TRUE);

        Context ctx = actionBar.getContext();
        final AccentHairlineStrip strip = new AccentHairlineStrip(ctx);
        actionBar.addView(strip, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 4f, Gravity.BOTTOM));
    }

    /**
     * Installs a living, zero-allocation ambient wave/aurora backdrop behind the main chat list
     * in DialogsActivity. Auto-pauses completely when hidden or in Battery Saver mode.
     */
    public static void installDialogsAmbientBackdrop(final DialogsActivity fragment, final ViewGroup contentView) {
        if (fragment == null || contentView == null) return;
        android.os.Bundle args = fragment.getArguments();
        if (args != null && (args.getBoolean("onlySelect", false) || args.getInt("folderId", 0) != 0)) return;
        if (Boolean.TRUE.equals(contentView.getTag(0x636f6c14))) return;
        contentView.setTag(0x636f6c14, Boolean.TRUE);

        AmbientMenuBackdropView backdrop = new AmbientMenuBackdropView(contentView.getContext());
        contentView.addView(backdrop, 0, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    /**
     * Safe no-op on AnimatedLinearLayout (MainTabsLayout) so we never inject a permanently-GONE
     * child view that wastes 60fps GPU allocations.
     */
    public static void styleMainTabsDock(final View tabsView) {
        if (tabsView == null || Boolean.TRUE.equals(tabsView.getTag(0x636f6c12))) return;
        tabsView.setTag(0x636f6c12, Boolean.TRUE);
    }

    /** Adds spring tactile press feedback to ProfileActivity quick action tiles. */
    public static void styleProfileActionContainer(View container) {
        if (container == null || Boolean.TRUE.equals(container.getTag(0x636f6c13))) return;
        container.setTag(0x636f6c13, Boolean.TRUE);
        if (container instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) container;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                ColgramMenuChrome.attachSpringPress(child);
            }
        }
    }

    /** Styles sheet container background matching active Telegram Day / Night / Cyber surface. */
    public static GradientDrawable createAeroSheetDrawable(boolean dark) {
        Palette p = Palette.resolve();
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(p.sheetBgTop);
        gd.setCornerRadii(new float[]{dp(20), dp(20), dp(20), dp(20), 0, 0, 0, 0});
        return gd;
    }

    private static void ensureDialogRowCache(boolean dark) {
        long rev = org.colgram.core.ColgramDesignConfig.getRevision();
        boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        float density = AndroidUtilities.density;
        if (cachedRowRev == rev && cachedRowDark == dark && cachedRowCyber == cyber && cachedRowDensity == density) {
            return;
        }
        cachedRowRev = rev;
        cachedRowDark = dark;
        cachedRowCyber = cyber;
        cachedRowDensity = density;

        int cardStyle = org.colgram.core.ColgramDesignConfig.getCardStyle();
        cachedRowCardStyle = cardStyle;
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        int baseAccent = customAccent != 0 ? customAccent : Palette.resolve().accentPrimary;
        int accentRgb = baseAccent & 0x00FFFFFF;
        float neonMul = org.colgram.core.ColgramDesignConfig.getNeonMultiplier();
        cachedRowNeonMul = neonMul;
        cachedRowRadius = dp(cardStyle == org.colgram.core.ColgramDesignConfig.CARD_STYLE_SOFT_PILL
                ? Math.max(18, org.colgram.core.ColgramDesignConfig.getCornerRadiusDp())
                : org.colgram.core.ColgramDesignConfig.getCornerRadiusDp());
        cachedRowPadX = dp(cardStyle == org.colgram.core.ColgramDesignConfig.CARD_STYLE_SOFT_PILL ? 10 : 8);
        cachedRowPadY = dp(2.5f);
        cachedRowStrokeW = Math.max(1f, AndroidUtilities.dpf2(
                cardStyle == org.colgram.core.ColgramDesignConfig.CARD_STYLE_NEON_BORDER ? 1.0f : 0.65f));
        cachedRowBarInsetTop = dp(14);
        cachedRowBarThin = dp(1.5f);
        cachedRowBarThick = dp(4f);
        cachedRowBarRadius = dp(1.5f);

        cachedRowBgSel = ((dark ? 0x20 : 0x14) << 24) | accentRgb;
        cachedRowStrokeSel = (Math.min(255, Math.round((dark ? 0x48 : 0x36) * Math.max(0.5f, neonMul))) << 24) | accentRgb;

        cachedRowBgNeon = dark ? 0x08FFFFFF : 0x04000000;
        cachedRowStrokeNeonPinned = (Math.min(255, Math.round(0x46 * Math.max(0.35f, neonMul))) << 24) | accentRgb;
        cachedRowStrokeNeonNormal = (Math.min(255, Math.round(0x28 * Math.max(0.35f, neonMul))) << 24) | accentRgb;

        cachedRowBgPinned = (cyber || customAccent != 0)
                ? (((dark ? 0x0E : 0x08) << 24) | accentRgb)
                : (dark ? 0x0BFFFFFF : 0x05000000);
        int aPin = Math.min(255, Math.round((dark ? 0x20 : 0x14) * Math.max(0.3f, neonMul)));
        cachedRowStrokePinned = (cyber || customAccent != 0) ? ((aPin << 24) | accentRgb) : (dark ? 0x14FFFFFF : 0x0E000000);

        cachedRowBgNormal = dark ? 0x05FFFFFF : 0x00000000;
        cachedRowStrokeNormal = dark ? 0x0BFFFFFF : 0x08000000;

        cachedRowAccentActive = 0xFF000000 | accentRgb;
        cachedRowAccentIdle = dark ? 0x8094A3B8 : 0x8064748B;
    }

    /**
     * Allocation-free, RTL-aware, Cyber-aware card surface & crisp edge indicator for DialogCell rows.
     */
    public static void drawDialogRowDecoration(
            Canvas canvas,
            int width,
            int height,
            boolean dark,
            boolean isPinned,
            boolean isSelected,
            boolean hasUnread
    ) {
        if (width <= 0 || height <= 0) return;
        ensureDialogRowCache(dark);
        int cardStyle = cachedRowCardStyle;
        if (cardStyle == org.colgram.core.ColgramDesignConfig.CARD_STYLE_CLASSIC_FLAT && !isSelected) {
            return;
        }
        float padX = cachedRowPadX;
        float padY = cachedRowPadY;
        float radius = cachedRowRadius;
        ROW_RECT.set(padX, padY, width - padX, height - padY);

        int cardBg;
        int strokeCol;
        if (isSelected) {
            cardBg = cachedRowBgSel;
            strokeCol = cachedRowStrokeSel;
        } else if (cardStyle == org.colgram.core.ColgramDesignConfig.CARD_STYLE_NEON_BORDER) {
            cardBg = cachedRowBgNeon;
            strokeCol = isPinned ? cachedRowStrokeNeonPinned : cachedRowStrokeNeonNormal;
        } else if (isPinned) {
            cardBg = cachedRowBgPinned;
            strokeCol = cachedRowStrokePinned;
        } else {
            cardBg = cachedRowBgNormal;
            strokeCol = cachedRowStrokeNormal;
        }

        if ((cardBg >>> 24) != 0) {
            ROW_CARD_PAINT.setColor(cardBg);
            canvas.drawRoundRect(ROW_RECT, radius, radius, ROW_CARD_PAINT);
        }
        if ((strokeCol >>> 24) != 0) {
            ROW_STROKE_PAINT.setStrokeWidth(cachedRowStrokeW);
            ROW_STROKE_PAINT.setColor(strokeCol);
            canvas.drawRoundRect(ROW_RECT, radius, radius, ROW_STROKE_PAINT);
        }

        if ((isPinned || isSelected || hasUnread) && cachedRowNeonMul > 0f) {
            float barTop = padY + cachedRowBarInsetTop;
            float barBot = height - padY - cachedRowBarInsetTop;
            if (barBot > barTop) {
                if (LocaleController.isRTL) {
                    ROW_BAR_RECT.set(width - padX - cachedRowBarThick, barTop, width - padX - cachedRowBarThin, barBot);
                } else {
                    ROW_BAR_RECT.set(padX + cachedRowBarThin, barTop, padX + cachedRowBarThick, barBot);
                }
                ROW_ACCENT_PAINT.setColor((isSelected || hasUnread) ? cachedRowAccentActive : cachedRowAccentIdle);
                canvas.drawRoundRect(ROW_BAR_RECT, cachedRowBarRadius, cachedRowBarRadius, ROW_ACCENT_PAINT);
            }
        }
    }

    /** Returns the immutable origin-anchored Colgram gradient shader for unread counter badges (0 matrix mutations). */
    public static Shader getAeroBadgeShader(boolean muted) {
        if (muted) return null;
        boolean dark = Theme.isCurrentThemeDark();
        boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        if (cachedBadgeShader == null || cachedBadgeDark != dark || cachedBadgeCyber != cyber || cachedBadgeAccent != customAccent) {
            cachedBadgeDark = dark;
            cachedBadgeCyber = cyber;
            cachedBadgeAccent = customAccent;
            int[] cols;
            Palette resolvedPal = Palette.resolve();
            if (customAccent != 0) {
                cols = new int[]{customAccent, resolvedPal.accentSecondary};
            } else {
                cols = new int[]{resolvedPal.accentPrimary, resolvedPal.accentSecondary};
            }
            cachedBadgeShader = new LinearGradient(
                    -dp(18), -dp(10), dp(18), dp(10),
                    cols,
                    null, Shader.TileMode.CLAMP);
            AERO_BADGE_PAINT.setShader(cachedBadgeShader);
        }
        return cachedBadgeShader;
    }

    /** Backwards-compatible overload: ignores per-cell coords so HWUI shader batches without setLocalMatrix. */
    public static Shader getAeroBadgeShader(float cx, float cy, float w, boolean muted) {
        return getAeroBadgeShader(muted);
    }

    /**
     * Dedicated cached badge Paint holding the immutable origin-anchored Aero gradient shader.
     * Draw centered around (0, 0) inside {@code canvas.save(); canvas.translate(cx, cy); ... canvas.restore()}.
     */
    public static Paint getAeroBadgePaint(int alpha, ColorFilter colorFilter) {
        getAeroBadgeShader(false);
        if (cachedBadgeAlpha != alpha) {
            cachedBadgeAlpha = alpha;
            AERO_BADGE_PAINT.setAlpha(alpha);
        }
        if (cachedBadgeColorFilter != colorFilter) {
            cachedBadgeColorFilter = colorFilter;
            AERO_BADGE_PAINT.setColorFilter(colorFilter);
        }
        return AERO_BADGE_PAINT;
    }

    /** Allocation-free flowing dual-sine shimmer wave ribbon for DialogsActivity ActionBar (auto-pauses when hidden). */
    private static final class AccentHairlineStrip extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path wavePath = new android.graphics.Path();
        private final Matrix shaderMatrix = new Matrix();
        private LinearGradient cachedGradient;
        private int cachedWidth;
        private boolean cachedDark;
        private boolean cachedCyber;
        private float sheenPhase = 0.5f;
        private ValueAnimator sheenAnim;
        private boolean sheenPlayed;

        AccentHairlineStrip(Context ctx) {
            super(ctx);
            wavePaint.setStyle(Paint.Style.STROKE);
            wavePaint.setStrokeCap(Paint.Cap.ROUND);
            wavePaint.setStrokeWidth(Math.max(1.2f, dp(1.35f)));
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (!sheenPlayed && ColgramMenuChrome.canRunRichMotion(getContext())
                    && org.colgram.core.ColgramDesignConfig.getNeonIntensity() > 0) {
                sheenPlayed = true;
                if (sheenAnim != null) {
                    sheenAnim.cancel();
                }
                sheenAnim = ValueAnimator.ofFloat(0f, 1f);
                sheenAnim.setDuration(720L);
                sheenAnim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
                sheenAnim.addUpdateListener(a -> {
                    sheenPhase = (float) a.getAnimatedValue();
                    invalidate();
                });
                sheenAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(android.animation.Animator animation) {
                        sheenPhase = 0.5f;
                        sheenAnim = null;
                        invalidate();
                    }

                    @Override
                    public void onAnimationCancel(android.animation.Animator animation) {
                        sheenPhase = 0.5f;
                        sheenAnim = null;
                    }
                });
                sheenAnim.start();
            } else {
                sheenPhase = 0.5f;
                invalidate();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            sheenPlayed = false;
            if (sheenAnim != null) {
                sheenAnim.cancel();
                sheenAnim = null;
            }
            sheenPhase = 0.5f;
        }

        private int cachedAccent;
        private int cachedWaveW;
        private int cachedWaveH;

        @Override
        protected void onDraw(Canvas canvas) {
            int neonLevel = org.colgram.core.ColgramDesignConfig.getNeonIntensity();
            if (!org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled() || neonLevel == 0) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            // CG68: Clean Telegram-native 0.5dp divider by default; flowing wave only at neonIntensity >= 3.
            if (neonLevel < 3) {
                paint.setShader(null);
                paint.setColor(Theme.getColor(Theme.key_divider));
                float divH = Math.max(1f, AndroidUtilities.dpf2(0.5f));
                canvas.drawRect(0, h - divH, w, h, paint);
                return;
            }
            boolean dark = Theme.isCurrentThemeDark();
            boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
            int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
            if (cachedGradient == null || cachedWidth != w || cachedDark != dark || cachedCyber != cyber || cachedAccent != customAccent) {
                cachedWidth = w;
                cachedDark = dark;
                cachedCyber = cyber;
                cachedAccent = customAccent;
                int[] cols;
                Palette resolvedPal = Palette.resolve();
                int rgb = (customAccent != 0 ? customAccent : resolvedPal.accentPrimary) & 0x00FFFFFF;
                int soft = resolvedPal.accentSecondary & 0x00FFFFFF;
                cols = new int[]{rgb, 0x38000000 | rgb, 0x72000000 | soft, 0x38000000 | rgb, rgb};
                cachedGradient = new LinearGradient(
                        -w * 0.42f, 0, w * 0.42f, 0,
                        cols,
                        new float[]{0f, 0.28f, 0.52f, 0.76f, 1f},
                        Shader.TileMode.CLAMP
                );
                paint.setShader(cachedGradient);
                wavePaint.setShader(cachedGradient);
            }
            float shift = (sheenPhase * 1.85f - 0.42f) * w;
            shaderMatrix.setTranslate(shift, 0f);
            cachedGradient.setLocalMatrix(shaderMatrix);

            // Soft bottom glow bed
            canvas.drawRect(0, h - dp(1.2f), w, h, paint);

            // Cached liquid sine wave ribbon across the header seam
            if (cachedWaveW != w || cachedWaveH != h) {
                cachedWaveW = w;
                cachedWaveH = h;
                float t = 0.5f * (float) (Math.PI * 2.0);
                float midY = h * 0.56f;
                float amp = Math.max(1f, h * 0.34f);
                wavePath.rewind();
                int steps = 20;
                for (int i = 0; i <= steps; i++) {
                    float f = (float) i / steps;
                    float x = f * w;
                    float y = midY + (float) Math.sin(f * Math.PI * 3.0 - t) * amp;
                    if (i == 0) wavePath.moveTo(x, y);
                    else wavePath.lineTo(x, y);
                }
            }
            canvas.drawPath(wavePath, wavePaint);
        }
    }

    /** Pre-rendered static 0.25x offscreen bitmap backdrop for main menu (DialogsActivity) & onboarding. */
    public static final class AmbientMenuBackdropView extends View {
        private static final float BACKDROP_SCALE = 0.25f;
        private final android.graphics.Rect dstRect = new android.graphics.Rect();
        private final Paint backdropPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private Bitmap cachedBitmap;
        private Canvas cachedCanvas;
        private int cachedWidth;
        private int cachedHeight;
        private int cachedScaledW;
        private int cachedScaledH;
        private int cachedStyle = -1;
        private int cachedAccent;
        private boolean cachedDark;
        private boolean cachedCyber;
        private float cachedDensity;
        private Context trimCallbackCtx;
        private final android.content.ComponentCallbacks2 trimCallbacks = new android.content.ComponentCallbacks2() {
            @Override
            public void onTrimMemory(int level) {
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                    releaseCachedBitmap();
                }
            }

            @Override
            public void onConfigurationChanged(android.content.res.Configuration newConfig) {}

            @Override
            public void onLowMemory() {
                releaseCachedBitmap();
            }
        };

        public AmbientMenuBackdropView(Context ctx) {
            super(ctx);
            setWillNotDraw(false);
            setClickable(false);
            setFocusable(false);
        }

        private void releaseCachedBitmap() {
            cachedCanvas = null;
            if (cachedBitmap != null) {
                cachedBitmap.recycle();
                cachedBitmap = null;
            }
            cachedWidth = 0;
            cachedHeight = 0;
            cachedScaledW = 0;
            cachedScaledH = 0;
            cachedStyle = -1;
        }

        private boolean ensureScaledBuffer(int w, int h) {
            if (w <= 0 || h <= 0) return false;
            int sw = Math.max(1, Math.round(w * BACKDROP_SCALE));
            int sh = Math.max(1, Math.round(h * BACKDROP_SCALE));
            if (cachedBitmap == null || cachedBitmap.isRecycled() || cachedScaledW != sw || cachedScaledH != sh) {
                releaseCachedBitmap();
                cachedBitmap = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
                cachedCanvas = new Canvas(cachedBitmap);
                cachedScaledW = sw;
                cachedScaledH = sh;
            }
            return true;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0
                    || !org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                    || org.colgram.core.ColgramConfig.getLiveWallpaperStyle() == org.colgram.core.ColgramLiveWallpaper.STYLE_OFF) {
                releaseCachedBitmap();
                return;
            }
            if (org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                    || !org.colgram.core.ColgramOptimizer.snapshotMotionState(getContext())) {
                return;
            }
            try {
                if (ensureScaledBuffer(w, h)) {
                    cachedWidth = 0;
                    cachedHeight = 0;
                    cachedStyle = -1;
                }
            } catch (OutOfMemoryError oom) {
                releaseCachedBitmap();
            }
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            // Retain the 0.25x cached bitmap across chat open/close; freed on detach or TRIM_MEMORY_UI_HIDDEN.
            if (visibility == VISIBLE && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused) {
                invalidate();
            }
        }

        @Override
        protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (visibility == VISIBLE && isShown()) {
                invalidate();
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (trimCallbackCtx == null && getContext() != null) {
                Context app = getContext().getApplicationContext();
                if (app != null) {
                    try {
                        app.registerComponentCallbacks(trimCallbacks);
                        trimCallbackCtx = app;
                    } catch (Throwable ignored) {}
                }
            }
            invalidate();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (trimCallbackCtx != null) {
                try {
                    trimCallbackCtx.unregisterComponentCallbacks(trimCallbacks);
                } catch (Throwable ignored) {}
                trimCallbackCtx = null;
            }
            releaseCachedBitmap();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            int style = org.colgram.core.ColgramConfig.getLiveWallpaperStyle();
            if (!org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                    || style == org.colgram.core.ColgramLiveWallpaper.STYLE_OFF) {
                releaseCachedBitmap();
                return;
            }
            if (!isAttachedToWindow() || getWindowVisibility() != VISIBLE
                    || org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                    || !org.colgram.core.ColgramOptimizer.snapshotMotionState(getContext())) {
                return;
            }
            boolean dark = Theme.isCurrentThemeDark();
            boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
            int accent = Theme.getColor(Theme.key_featuredStickers_addButton);
            float density = AndroidUtilities.density;
            if (cachedBitmap == null || cachedBitmap.isRecycled()
                    || cachedWidth != w || cachedHeight != h
                    || cachedStyle != style || cachedAccent != accent
                    || cachedDark != dark || cachedCyber != cyber
                    || cachedDensity != density) {
                try {
                    if (!ensureScaledBuffer(w, h)) {
                        return;
                    }
                    cachedBitmap.eraseColor(Color.TRANSPARENT);
                    cachedWidth = w;
                    cachedHeight = h;
                    cachedStyle = style;
                    cachedAccent = accent;
                    cachedDark = dark;
                    cachedCyber = cyber;
                    cachedDensity = density;
                    cachedCanvas.save();
                    cachedCanvas.scale(cachedScaledW / (float) w, cachedScaledH / (float) h);
                    org.colgram.core.ColgramLiveWallpaper.drawMainMenuAmbient(
                            cachedCanvas, w, h, accent, dark, cyber, 0f, density);
                    cachedCanvas.restore();
                } catch (OutOfMemoryError oom) {
                    releaseCachedBitmap();
                    org.colgram.core.ColgramLiveWallpaper.drawMainMenuAmbient(
                            canvas, w, h, accent, dark, cyber, 0f, density);
                    return;
                }
            }
            dstRect.set(0, 0, w, h);
            canvas.drawBitmap(cachedBitmap, null, dstRect, backdropPaint);
        }
    }

    // -------------------------------------------------------------------------
    // CG72 Pinned Chat Reorder Handle Pill (zero-allocation, LTR/RTL, theme-reactive)
    // -------------------------------------------------------------------------
    private static final Paint REORDER_FADE_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint REORDER_PILL_FILL_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint REORDER_PILL_STROKE_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint REORDER_PILL_SHADOW_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint REORDER_DOT_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final RectF REORDER_PILL_RECT = new RectF();
    private static final RectF REORDER_SHADOW_RECT = new RectF();
    private static int reorderCachedRowBg;
    private static boolean reorderCachedRtl;
    private static int reorderCachedKeyAccent;
    private static int reorderCachedKeySurface;
    private static int reorderCachedKeyBorder;
    private static int reorderCachedKeyIcon;
    private static boolean reorderCachedDark;
    private static boolean reorderCachedCyber;
    private static int reorderCachedRpHash;
    private static long reorderThemeGen = -1L;

    static {
        REORDER_PILL_STROKE_PAINT.setStyle(Paint.Style.STROKE);
        REORDER_PILL_FILL_PAINT.setStyle(Paint.Style.FILL);
        REORDER_PILL_SHADOW_PAINT.setStyle(Paint.Style.FILL);
        REORDER_DOT_PAINT.setStyle(Paint.Style.FILL);
    }

    private static void syncReorderPaletteCache(Theme.ResourcesProvider rp) {
        final boolean dark = rp != null ? rp.isDark() : Theme.isCurrentThemeDark();
        final boolean cyber = dark && ColgramConfig.isCyberThemeEnabled();
        final int rpHash = rp != null ? System.identityHashCode(rp) : 0;
        final int curAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();
        final int curBg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        final long sig = ((long) curBg << 32) ^ (curAccent * 31L) ^ (dark ? 7L : 13L) ^ (cyber ? 19L : 0L);
        if (reorderThemeGen == sig && reorderCachedRpHash == rpHash
                && reorderCachedDark == dark && reorderCachedCyber == cyber) {
            return;
        }
        reorderThemeGen = sig;
        reorderCachedRpHash = rpHash;
        reorderCachedDark = dark;
        reorderCachedCyber = cyber;
        if (cyber) {
            reorderCachedKeyAccent = 0xFFFF3344;
            reorderCachedKeySurface = 0xFF212430;
            reorderCachedKeyBorder = 0x2EFFFFFF;
            reorderCachedKeyIcon = 0xFFD0D6E2;
        } else {
            int accent = curAccent != 0 ? (0xFF000000 | curAccent)
                    : Theme.getColor(Theme.key_featuredStickers_addButton, rp);
            if ((accent >>> 24) < 0xE0) {
                accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4, rp);
            }
            if ((accent >>> 24) < 0xE0) {
                accent = dark ? 0xFF5EA8FF : 0xFF2481CC;
            }
            reorderCachedKeyAccent = 0xFF000000 | accent;
            reorderCachedKeySurface = dark
                    ? blendArgb(0xFF000000 | curBg, 0xFFFFFFFF, 0.11f)
                    : blendArgb(0xFF000000 | curBg, 0xFF000000, 0.055f);
            reorderCachedKeyBorder = dark ? 0x24FFFFFF : 0x1A000000;
            int icon = Theme.getColor(Theme.key_chats_pinnedIcon, rp);
            if ((icon >>> 24) < 0x80) {
                icon = dark ? 0xFFB8C4D4 : 0xFF6B7885;
            }
            reorderCachedKeyIcon = 0xFF000000 | icon;
        }
    }

    /**
     * Draws a crisp, rounded frosted-glass capsule drag handle with a 6-dot grip
     * replacing the legacy flat two-bar webp sprite on pinned DialogCell rows.
     * Strictly zero allocations per frame; supports LTR/RTL, Day/Night/Cyber & active lift glow.
     */
    public static void drawPinnedReorderHandle(
            Canvas canvas,
            int rowWidth,
            int pinLeft,
            int pinTop,
            android.graphics.drawable.Drawable fallbackDrawable,
            float progress,
            float dragProgress,
            boolean isRtl,
            int rowBgColor,
            Theme.ResourcesProvider rp
    ) {
        if (canvas == null || progress <= 0.004f) {
            return;
        }
        syncReorderPaletteCache(rp);
        final float p = Math.max(0f, Math.min(1f, progress));
        final float d = Math.max(0f, Math.min(1f, dragProgress));
        final float eased = 1f - (1f - p) * (1f - p) * (1f - p);

        final float pillW = dp(34f);
        final float pillH = dp(26f);
        final float halfW = pillW * 0.5f;
        final float halfH = pillH * 0.5f;

        final int baseIconW = fallbackDrawable != null ? Math.max(dp(18), fallbackDrawable.getIntrinsicWidth()) : dp(22);
        final int baseIconH = fallbackDrawable != null ? Math.max(dp(18), fallbackDrawable.getIntrinsicHeight()) : dp(22);
        final float minCx = dp(10f) + halfW;
        final float maxCx = Math.max(minCx, rowWidth - dp(10f) - halfW);
        final float rawCx = pinLeft + baseIconW * 0.5f;
        final float cx = Math.max(minCx, Math.min(maxCx, rawCx));
        final float cy = pinTop + baseIconH * 0.5f;

        // Smooth wide fade mask (works symmetrically in LTR and RTL so unread badges/text never clash)
        final int fadeW = dp(42f);
        final int solidBg = 0xFF000000 | rowBgColor;
        if (reorderCachedRowBg != solidBg || reorderCachedRtl != isRtl || REORDER_FADE_PAINT.getShader() == null) {
            reorderCachedRowBg = solidBg;
            reorderCachedRtl = isRtl;
            REORDER_FADE_PAINT.setShader(new LinearGradient(
                    0, 0, fadeW, 0,
                    isRtl ? new int[]{solidBg, solidBg & 0x00FFFFFF} : new int[]{solidBg & 0x00FFFFFF, solidBg},
                    new float[]{0f, 1f},
                    Shader.TileMode.CLAMP
            ));
        }
        REORDER_FADE_PAINT.setAlpha(Math.round(eased * 255f));
        canvas.save();
        if (!isRtl) {
            final float fadeStart = Math.max(0f, cx - halfW - fadeW * 0.65f);
            canvas.translate(fadeStart, cy - halfH - dp(2f));
            canvas.drawRect(0, 0, rowWidth - fadeStart, pillH + dp(4f), REORDER_FADE_PAINT);
        } else {
            final float fadeRight = Math.min(rowWidth, cx + halfW + fadeW * 0.65f);
            canvas.drawRect(0, cy - halfH - dp(2f), fadeRight, cy + halfH + dp(2f), REORDER_FADE_PAINT);
        }
        canvas.restore();

        // Scale smoothly in on reorder enter and slightly lift when actively dragging
        final float scale = (0.76f + 0.24f * eased) * (1f + 0.08f * d);
        canvas.save();
        canvas.translate(cx, cy);
        canvas.scale(scale, scale);

        REORDER_PILL_RECT.set(-halfW, -halfH, halfW, halfH);

        // Soft drop halo during active drag (zero BlurMaskFilter allocation)
        if (d > 0.01f) {
            final float pad = dp(2.2f) * d;
            REORDER_SHADOW_RECT.set(
                    REORDER_PILL_RECT.left - pad,
                    REORDER_PILL_RECT.top - pad * 0.6f + dp(1.2f) * d,
                    REORDER_PILL_RECT.right + pad,
                    REORDER_PILL_RECT.bottom + pad + dp(1.2f) * d
            );
            REORDER_PILL_SHADOW_PAINT.setColor((reorderCachedKeyAccent & 0x00FFFFFF) | (Math.round(eased * d * (reorderCachedDark ? 68f : 44f)) << 24));
            canvas.drawRoundRect(REORDER_SHADOW_RECT, halfH + pad, halfH + pad, REORDER_PILL_SHADOW_PAINT);
        }

        // Frosted capsule fill + hairline stroke (morphs toward accent on drag)
        final int accentSoft = (reorderCachedKeyAccent & 0x00FFFFFF) | ((reorderCachedDark ? 0x40 : 0x26) << 24);
        final int fillColor = d > 0.005f ? blendArgb(reorderCachedKeySurface, accentSoft, d) : reorderCachedKeySurface;
        REORDER_PILL_FILL_PAINT.setColor(fillColor);
        REORDER_PILL_FILL_PAINT.setAlpha(Math.round(Color.alpha(fillColor) * eased));
        canvas.drawRoundRect(REORDER_PILL_RECT, halfH, halfH, REORDER_PILL_FILL_PAINT);

        final int accentStroke = (reorderCachedKeyAccent & 0x00FFFFFF) | ((reorderCachedDark ? 0xA8 : 0x80) << 24);
        final int strokeColor = d > 0.005f ? blendArgb(reorderCachedKeyBorder, accentStroke, d) : reorderCachedKeyBorder;
        REORDER_PILL_STROKE_PAINT.setColor(strokeColor);
        REORDER_PILL_STROKE_PAINT.setAlpha(Math.round(Color.alpha(strokeColor) * eased));
        REORDER_PILL_STROKE_PAINT.setStrokeWidth(dp(d > 0.01f ? 1.15f : 0.85f));
        canvas.drawRoundRect(REORDER_PILL_RECT, halfH, halfH, REORDER_PILL_STROKE_PAINT);

        // Clean 2x3 rounded drag grip dots (horizontal pair x 3 rows — unmistakable grab handle)
        final int dotBase = d > 0.005f ? blendArgb(reorderCachedKeyIcon, reorderCachedKeyAccent, d) : reorderCachedKeyIcon;
        REORDER_DOT_PAINT.setColor(dotBase);
        REORDER_DOT_PAINT.setAlpha(Math.round(255f * eased));
        final float dotR = dp(1.55f);
        final float colOffset = dp(3.8f);
        final float rowStep = dp(4.7f);
        for (int row = -1; row <= 1; row++) {
            final float dy = row * rowStep;
            canvas.drawCircle(-colOffset, dy, dotR, REORDER_DOT_PAINT);
            canvas.drawCircle(colOffset, dy, dotR, REORDER_DOT_PAINT);
        }

        canvas.restore();
    }

    /** Builds a subtle elevated rounded card surface for a pinned chat row while actively dragged. */
    public static GradientDrawable buildPinnedDragRowBackground(Theme.ResourcesProvider rp) {
        syncReorderPaletteCache(rp);
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        int elevated = reorderCachedDark ? blendArgb(0xFF000000 | bg, 0xFFFFFFFF, 0.06f) : (0xFF000000 | bg);
        GradientDrawable d = new GradientDrawable();
        d.setColor(elevated);
        d.setCornerRadius(dp(14f));
        int stroke = (reorderCachedKeyAccent & 0x00FFFFFF) | ((reorderCachedDark ? 0x66 : 0x44) << 24);
        d.setStroke(dp(1f), stroke);
        return d;
    }

    private static int blendArgb(int c1, int c2, float t) {
        float inv = 1f - t;
        int a = Math.round(Color.alpha(c1) * inv + Color.alpha(c2) * t);
        int r = Math.round(Color.red(c1) * inv + Color.red(c2) * t);
        int g = Math.round(Color.green(c1) * inv + Color.green(c2) * t);
        int b = Math.round(Color.blue(c1) * inv + Color.blue(c2) * t);
        return Color.argb(a, r, g, b);
    }

    private static int dp(float v) {
        return AndroidUtilities.dp(v);
    }
}
