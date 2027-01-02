package org.telegram.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramDpiBypass;
import org.colgram.core.ColgramPolymorphicStealth;
import org.colgram.core.ColgramTelegramWsBridge;
import org.colgram.core.ColgramThemePolicy;
import org.colgram.core.ColgramUiBridge;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ColgramUiKit — unified 120fps custom Design System for Colgram Next-Gen.
 *
 * Strictly zero Koliti core imports so shared templates compile cleanly in both
 * `--koliti` and `--no-koliti` build flavors. Pure hardware-accelerated
 * GradientDrawable / RippleDrawable / Canvas primitives; zero infinite idle animators
 * or BlurMaskFilter / RenderEffect overhead.
 */
public final class ColgramUiKit {

    public static final float SHEET_TOP_RADIUS_DP = 24f;
    public static final float CARD_RADIUS_DP = 16f;
    public static final float INNER_CARD_RADIUS_DP = 14f;
    public static final float ICON_BADGE_RADIUS_DP = 10f;
    public static final float PILL_RADIUS_DP = 999f;
    public static final int ICON_BADGE_SIZE_DP = 32;
    public static final int CTA_HEIGHT_DP = 46;
    public static final int HANDLE_WIDTH_DP = 38;
    public static final int HANDLE_HEIGHT_DP = 4;
    public static final int SHEET_PAD_H_DP = 18;
    public static final int SHEET_PAD_T_DP = 12;
    public static final int SHEET_PAD_B_DP = 20;

    private static final Handler UI_HANDLER = new Handler(Looper.getMainLooper());

    private ColgramUiKit() {
    }

    private static boolean isRu() {
        LocaleController.LocaleInfo info = LocaleController.getInstance().getCurrentLocaleInfo();
        return info != null && "ru".equalsIgnoreCase(info.shortName);
    }

    public interface OnChoiceSelected {
        void onSelected(int index);
    }

    public interface OnInputConfirmed {
        void onConfirmed(String value);
    }

    public interface OnSheetButtonClick {
        boolean onClick(BottomSheet sheet);
    }

    public static final class ChoiceItem {
        public final CharSequence title;
        public final CharSequence subtitle;
        public final CharSequence badge;
        public final int iconRes;
        public final int iconTint;
        public final boolean selected;
        public final boolean destructive;

        public ChoiceItem(CharSequence title, CharSequence subtitle, int iconRes, int iconTint,
                          boolean selected, boolean destructive, CharSequence badge) {
            this.title = title == null ? "" : title;
            this.subtitle = subtitle;
            this.iconRes = iconRes;
            this.iconTint = iconTint;
            this.selected = selected;
            this.destructive = destructive;
            this.badge = badge;
        }

        public static ChoiceItem of(CharSequence title) {
            return new ChoiceItem(title, null, 0, 0, false, false, null);
        }

        public static ChoiceItem of(CharSequence title, CharSequence subtitle) {
            return new ChoiceItem(title, subtitle, 0, 0, false, false, null);
        }

        public static ChoiceItem of(CharSequence title, CharSequence subtitle, int iconRes) {
            return new ChoiceItem(title, subtitle, iconRes, 0, false, false, null);
        }

        public static ChoiceItem selected(CharSequence title, CharSequence subtitle, int iconRes) {
            return new ChoiceItem(title, subtitle, iconRes, 0, true, false, null);
        }

        public static ChoiceItem destructive(CharSequence title, CharSequence subtitle, int iconRes) {
            return new ChoiceItem(title, subtitle, iconRes, 0, false, true, null);
        }
    }

    public static int dp(float value) {
        return AndroidUtilities.dp(value);
    }

    public static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    public static GradientDrawable makeRoundedBg(int fillColor, float radiusDp, int strokeColor, float strokeWidthDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeWidthDp > 0f && strokeColor != 0) {
            d.setStroke(Math.max(1, dp(strokeWidthDp)), strokeColor);
        }
        return d;
    }

    public static Drawable makeRippleCardBg(int fillColor, int rippleColor, float radiusDp,
                                          int strokeColor, float strokeWidthDp) {
        GradientDrawable content = makeRoundedBg(fillColor, radiusDp, strokeColor, strokeWidthDp);
        GradientDrawable mask = makeRoundedBg(0xFFFFFFFF, radiusDp, 0, 0f);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    public static View makeDragHandle(Context ctx, ColgramAeroStyler.Palette pal) {
        View pill = new View(ctx);
        int handleCol = Theme.getColor(Theme.key_sheet_scrollUp);
        if (handleCol == 0) {
            handleCol = pal.dark ? 0x38FFFFFF : 0x22000000;
        }
        pill.setBackground(makeRoundedBg(handleCol, PILL_RADIUS_DP, 0, 0f));
        return pill;
    }

    public static FrameLayout makeIconBadge(Context ctx, int iconRes, int tintColor, int bgColor, int strokeColor) {
        FrameLayout badge = new FrameLayout(ctx);
        int accent = tintColor != 0 ? tintColor : Theme.getColor(Theme.key_featuredStickers_addButton);
        int[] grad = ColgramMenuChrome.resolveSquircleGradient(accent);
        int iconInk = ColgramThemePolicy.contrastInkOn(grad[0]);
        badge.setBackground(ColgramMenuChrome.createTelegramSquircleDrawable(accent, ICON_BADGE_RADIUS_DP));
        if (iconRes != 0) {
            ImageView iv = new ImageView(ctx);
            iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            iv.setImageResource(iconRes);
            iv.setColorFilter(iconInk, PorterDuff.Mode.SRC_IN);
            badge.addView(iv, LayoutHelper.createFrame(18, 18, Gravity.CENTER));
        }
        return badge;
    }

    public static TextView makePillChip(Context ctx, CharSequence text, int bgColor, int textColor, int strokeColor) {
        TextView chip = new TextView(ctx);
        chip.setText(text);
        chip.setTextColor(textColor);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
        chip.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(10), dp(4), dp(10), dp(4));
        chip.setBackground(makeRoundedBg(bgColor, PILL_RADIUS_DP, 0, 0f));
        return chip;
    }

    public static TextView makeCtaButton(Context ctx, CharSequence text, int fillColor, int textColor,
                                         boolean outlined, int strokeColor) {
        return makeCtaButton(ctx, ColgramAeroStyler.Palette.resolve(), text, fillColor, textColor, outlined, strokeColor);
    }

    public static TextView makeCtaButton(Context ctx, ColgramAeroStyler.Palette pal, CharSequence text, int fillColor,
                                         int textColor, boolean outlined, int strokeColor) {
        if (pal == null) {
            pal = ColgramAeroStyler.Palette.resolve();
        }
        int resolvedTextColor = (!outlined && (textColor == 0 || textColor == 0xFFFFFFFF))
                ? ColgramThemePolicy.contrastInkOn(fillColor)
                : textColor;
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setTextColor(resolvedTextColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        btn.setTypeface(AndroidUtilities.bold());
        btn.setGravity(Gravity.CENTER);
        btn.setMinHeight(dp(CTA_HEIGHT_DP));
        btn.setPadding(dp(12), dp(9), dp(12), dp(9));
        btn.setMaxLines(2);
        btn.setLineSpacing(0f, 1.05f);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        int bg = outlined ? pal.chipSurface : fillColor;
        int stroke = 0;
        int ripple = outlined
                ? withAlpha(pal.accentPrimary, pal.dark ? 0x24 : 0x16)
                : withAlpha(ColgramThemePolicy.contrastInkOn(fillColor), 0x33);
        ColgramMenuChrome.attachTactileFeedback(btn, 12f, bg, stroke, ripple);
        return btn;
    }

    /**
     * Lays out primary/secondary sheet CTA buttons horizontally when concise, or stacks them
     * vertically (primary on top, cancel/secondary below) whenever labels or system fontScale
     * would truncate on 360dp-412dp screens.
     */
    public static LinearLayout buildAdaptiveActionButtons(Context act, TextView neg, TextView pos,
                                                          float wNeg, float wPos) {
        LinearLayout container = new LinearLayout(act);
        if (neg == null && pos == null) {
            container.setOrientation(LinearLayout.HORIZONTAL);
            return container;
        }
        if (neg == null) {
            container.setOrientation(LinearLayout.VERTICAL);
            container.addView(pos, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return container;
        }
        if (pos == null) {
            container.setOrientation(LinearLayout.VERTICAL);
            container.addView(neg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return container;
        }
        CharSequence negCs = neg.getText();
        CharSequence posCs = pos.getText();
        int negLen = negCs != null ? negCs.length() : 0;
        int posLen = posCs != null ? posCs.length() : 0;
        float fontScale = 1f;
        try {
            if (act != null && act.getResources() != null && act.getResources().getConfiguration() != null) {
                fontScale = act.getResources().getConfiguration().fontScale;
            }
        } catch (Throwable ignored) {}
        boolean stackVertical = negLen > 15 || posLen > 15 || (negLen + posLen) > 26 || fontScale > 1.08f;
        if (stackVertical) {
            container.setOrientation(LinearLayout.VERTICAL);
            container.addView(pos, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
            container.addView(neg, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            container.setOrientation(LinearLayout.HORIZONTAL);
            container.setGravity(Gravity.CENTER_VERTICAL);
            container.addView(neg, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, wNeg, 0, 0, 10, 0));
            container.addView(pos, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, wPos));
        }
        return container;
    }

    public static LinearLayout makeCard(Context ctx, ColgramAeroStyler.Palette pal, boolean elevated) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(makeRoundedBg(
                elevated ? pal.cardElevated : pal.chipSurface,
                CARD_RADIUS_DP,
                0,
                0f
        ));
        return card;
    }

    public static LinearLayout makeSheetRoot(Context ctx, ColgramAeroStyler.Palette pal) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(SHEET_PAD_H_DP), dp(SHEET_PAD_T_DP), dp(SHEET_PAD_H_DP), dp(SHEET_PAD_B_DP));
        root.addView(makeDragHandle(ctx, pal),
                LayoutHelper.createLinear(HANDLE_WIDTH_DP, HANDLE_HEIGHT_DP, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 14));
        return root;
    }

    public static LinearLayout makeSheetHeader(Context ctx, ColgramAeroStyler.Palette pal,
                                             int iconRes, int iconTint,
                                             CharSequence title, CharSequence subtitle, CharSequence badgeText) {
        return makeSheetHeader(ctx, pal, iconRes, iconTint, title, subtitle, badgeText, null);
    }

    public static LinearLayout makeSheetHeader(Context ctx, ColgramAeroStyler.Palette pal,
                                             int iconRes, int iconTint,
                                             CharSequence title, CharSequence subtitle, CharSequence badgeText,
                                             Runnable onClose) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, 0, 0, dp(14));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        wrap.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        int tint = iconTint != 0 ? iconTint : pal.accentPrimary;
        if (iconRes != 0) {
            FrameLayout badge = makeIconBadge(
                    ctx, iconRes, tint,
                    withAlpha(tint, pal.dark ? 0x26 : 0x16),
                    0
            );
            row.addView(badge, LayoutHelper.createLinear(ICON_BADGE_SIZE_DP, ICON_BADGE_SIZE_DP,
                    Gravity.CENTER_VERTICAL, 0, 0, 12, 0));
        }

        LinearLayout titles = new LinearLayout(ctx);
        titles.setOrientation(LinearLayout.VERTICAL);
        row.addView(titles, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView titleView = new TextView(ctx);
        titleView.setText(title == null ? "" : title);
        titleView.setTextColor(pal.textPrimary);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19.5f);
        titleView.setTypeface(AndroidUtilities.bold());
        titles.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(subtitle)) {
            TextView subView = new TextView(ctx);
            subView.setText(subtitle);
            subView.setTextColor(pal.textSecondary);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            subView.setLineSpacing(dp(2), 1.0f);
            titles.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        }

        if (!TextUtils.isEmpty(badgeText)) {
            TextView pill = makePillChip(ctx, badgeText, withAlpha(tint, pal.dark ? 0x24 : 0x14),
                    tint, 0);
            pill.setMaxWidth(dp(128));
            row.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 8, 0, 0, 0));
        }

        if (onClose != null) {
            ImageView closeBtn = ColgramMenuChrome.makeSheetCloseButton(ctx, pal, onClose);
            row.addView(closeBtn, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));
        }

        return wrap;
    }

    public static EditTextBoldCursor makeStyledEditText(Context ctx, Theme.ResourcesProvider rp,
                                                      ColgramAeroStyler.Palette pal,
                                                      CharSequence hint, CharSequence initial,
                                                      int inputType, boolean singleLine) {
        EditTextBoldCursor et = new EditTextBoldCursor(ctx);
        et.setHint(hint == null ? "" : hint);
        if (!TextUtils.isEmpty(initial)) {
            et.setText(initial);
            et.setSelection(et.getText().length());
        }
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        et.setTextColor(pal.textPrimary);
        et.setHintTextColor(pal.textSecondary);
        et.setCursorColor(pal.accentPrimary);
        et.setCursorSize(dp(18));
        et.setCursorWidth(1.6f);
        et.setBackground(null);
        et.setPadding(0, 0, 0, 0);
        if (inputType != 0) {
            et.setInputType(inputType);
        }
        et.setSingleLine(singleLine);
        if (!singleLine) {
            et.setMinLines(2);
            et.setMaxLines(6);
            et.setGravity(Gravity.TOP | Gravity.START);
        } else {
            et.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            et.setImeOptions(EditorInfo.IME_ACTION_DONE);
        }
        return et;
    }

    public static LinearLayout makeInputContainer(Context ctx, ColgramAeroStyler.Palette pal,
                                                EditTextBoldCursor editText, boolean passwordMode) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(14), dp(11), dp(10), dp(11));
        final GradientDrawable idleBg = makeRoundedBg(pal.inputSurface, 12f, pal.borderSubtle, 1f);
        final GradientDrawable focusedBg = makeRoundedBg(pal.inputSurface, 12f, pal.accentPrimary, 1.5f);
        box.setBackground(idleBg);
        editText.setOnFocusChangeListener((v, hasFocus) -> box.setBackground(hasFocus ? focusedBg : idleBg));
        box.addView(editText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        if (passwordMode) {
            final boolean[] revealed = new boolean[]{false};
            editText.setTransformationMethod(PasswordTransformationMethod.getInstance());
            ImageView eye = new ImageView(ctx);
            eye.setImageResource(R.drawable.msg_viewchats);
            eye.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            eye.setPadding(dp(6), dp(6), dp(6), dp(6));
            eye.setColorFilter(pal.textSecondary, PorterDuff.Mode.SRC_IN);
            eye.setOnClickListener(v -> {
                revealed[0] = !revealed[0];
                int sel = editText.getSelectionEnd();
                editText.setTransformationMethod(revealed[0]
                        ? null
                        : PasswordTransformationMethod.getInstance());
                eye.setColorFilter(revealed[0] ? pal.accentPrimary : pal.textSecondary, PorterDuff.Mode.SRC_IN);
                if (sel >= 0 && sel <= editText.length()) {
                    editText.setSelection(sel);
                }
            });
            box.addView(eye, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 6, 0, 0, 0));
        }
        return box;
    }

    private static final class MaxHeightScrollView extends ScrollView {
        MaxHeightScrollView(Context context) {
            super(context);
            setVerticalScrollBarEnabled(false);
            setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int screenH = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.y > 0
                    ? AndroidUtilities.displaySize.y : dp(720);
            int maxH = Math.max(dp(180), (int) (screenH * 0.58f));
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            int size = MeasureSpec.getSize(heightMeasureSpec);
            if (mode == MeasureSpec.UNSPECIFIED || size > maxH) {
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

    private static boolean isValidActivity(Activity act) {
        return act != null && !act.isFinishing() && !act.isDestroyed();
    }

    private static BottomSheet createFlagshipSheet(Activity act, Theme.ResourcesProvider rp, boolean needFocus,
                                                   boolean secureWindow, LinearLayout root) {
        BottomSheet sheet = ColgramMenuChrome.createTelegramSheet(act, rp, needFocus, root);
        if (secureWindow && sheet.getWindow() != null) {
            sheet.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                ColgramMenuChrome.Motion.playSheetContentStagger(root);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                ColgramMenuChrome.Motion.cancelViewAnimations(root);
                for (int i = 0; i < root.getChildCount(); i++) {
                    View ch = root.getChildAt(i);
                    if (ch != null) {
                        ColgramMenuChrome.Motion.cancelViewAnimations(ch);
                        ch.setAlpha(1f);
                        ch.setTranslationY(0f);
                        ch.setScaleY(1f);
                    }
                }
            }
        });
        return sheet;
    }

    public static BottomSheet showChoiceSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                              CharSequence title, CharSequence subtitle,
                                              CharSequence[] labels, int selectedIndex,
                                              OnChoiceSelected listener) {
        if (labels == null) return null;
        List<ChoiceItem> items = new ArrayList<>(labels.length);
        for (int i = 0; i < labels.length; i++) {
            items.add(new ChoiceItem(labels[i], null, 0, 0, i == selectedIndex, false, null));
        }
        return showChoiceSheet(act, rp, iconRes, title, subtitle, items, listener);
    }

    public static BottomSheet showChoiceSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                              CharSequence title, CharSequence subtitle,
                                              List<ChoiceItem> items, OnChoiceSelected listener) {
        if (!isValidActivity(act) || items == null) return null;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        LinearLayout root = makeSheetRoot(act, pal);
        final BottomSheet sheet = createFlagshipSheet(act, rp, false, false, root);
        root.addView(makeSheetHeader(act, pal, iconRes, pal.accentPrimary, title, subtitle, null, sheet::dismiss),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout listWrap = new LinearLayout(act);
        listWrap.setOrientation(LinearLayout.VERTICAL);
        listWrap.setBackground(makeRoundedBg(pal.chipSurface, CARD_RADIUS_DP, 0, 0f));
        if (Build.VERSION.SDK_INT >= 21) {
            listWrap.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(CARD_RADIUS_DP));
                }
            });
            listWrap.setClipToOutline(true);
        }

        int selectorColor = Theme.getColor(Theme.key_listSelector, rp);
        int dividerColor = Theme.getColor(Theme.key_divider, rp);
        if (dividerColor == 0) {
            dividerColor = pal.borderSubtle;
        }

        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            ChoiceItem item = items.get(i);
            int accent = item.destructive
                    ? pal.semanticCrimson
                    : (item.iconTint != 0 ? item.iconTint : pal.accentPrimary);

            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(50));
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            row.setBackground(Theme.createSelectorDrawable(selectorColor, Theme.RIPPLE_MASK_ALL));

            if (item.iconRes != 0) {
                FrameLayout badge = makeIconBadge(
                        act, item.iconRes, accent,
                        withAlpha(accent, pal.dark ? 0x24 : 0x16),
                        0
                );
                row.addView(badge, LayoutHelper.createLinear(ICON_BADGE_SIZE_DP, ICON_BADGE_SIZE_DP,
                        Gravity.CENTER_VERTICAL, 0, 0, 12, 0));
            }

            LinearLayout texts = new LinearLayout(act);
            texts.setOrientation(LinearLayout.VERTICAL);
            row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            TextView tvTitle = new TextView(act);
            tvTitle.setText(item.title);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
            tvTitle.setTypeface(item.selected ? AndroidUtilities.bold() : AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
            tvTitle.setTextColor(item.destructive ? pal.semanticCrimson : (item.selected ? accent : pal.textPrimary));
            texts.addView(tvTitle, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            if (!TextUtils.isEmpty(item.subtitle)) {
                TextView tvSub = new TextView(act);
                tvSub.setText(item.subtitle);
                tvSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
                tvSub.setTextColor(pal.textSecondary);
                tvSub.setLineSpacing(dp(1.5f), 1.0f);
                texts.addView(tvSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            }

            if (!TextUtils.isEmpty(item.badge)) {
                TextView pill = makePillChip(act, item.badge, withAlpha(accent, pal.dark ? 0x24 : 0x14),
                        accent, 0);
                row.addView(pill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                        Gravity.CENTER_VERTICAL, 8, 0, 0, 0));
            } else if (item.selected) {
                ImageView checkIv = new ImageView(act);
                checkIv.setImageResource(R.drawable.msg_check_s);
                checkIv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                checkIv.setColorFilter(accent, PorterDuff.Mode.SRC_IN);
                row.addView(checkIv, LayoutHelper.createLinear(22, 22, Gravity.CENTER_VERTICAL, 8, 0, 2, 0));
            }

            row.setOnClickListener(v -> {
                sheet.dismiss();
                if (listener != null) {
                    listener.onSelected(idx);
                }
            });
            listWrap.addView(row, LayoutHelper.createLinear(
                    LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT
            ));
            if (i < items.size() - 1) {
                View sep = new View(act);
                sep.setBackgroundColor(dividerColor);
                listWrap.addView(sep, LayoutHelper.createLinear(
                        LayoutHelper.MATCH_PARENT, 1,
                        item.iconRes != 0 ? 58 : 16, 0, 0, 0
                ));
            }
        }

        MaxHeightScrollView scroll = new MaxHeightScrollView(act);
        scroll.addView(listWrap);
        LinearLayout.LayoutParams lp = LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12);
        root.addView(scroll, lp);

        TextView cancelBtn = makeCtaButton(act, pal, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> sheet.dismiss());
        root.addView(cancelBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        presentBottomSheet(act, sheet);
        return sheet;
    }

    public static BottomSheet showConfirmSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                               CharSequence title, CharSequence message,
                                               CharSequence confirmText, boolean destructive,
                                               Runnable onConfirm, CharSequence cancelText, Runnable onCancel) {
        return showConfirmSheet(act, rp, iconRes, title, message, confirmText, destructive,
                onConfirm, null, null, cancelText, onCancel);
    }

    public static BottomSheet showConfirmSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                               CharSequence title, CharSequence message,
                                               CharSequence confirmText, boolean destructive, Runnable onConfirm,
                                               CharSequence neutralText, Runnable onNeutral,
                                               CharSequence cancelText, Runnable onCancel) {
        if (!isValidActivity(act)) return null;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        LinearLayout root = makeSheetRoot(act, pal);
        final BottomSheet sheet = createFlagshipSheet(act, rp, false, false, root);
        int headerTint = destructive ? pal.semanticCrimson : pal.accentPrimary;
        root.addView(makeSheetHeader(act, pal, iconRes, headerTint, title, null, null, () -> {
                    ColgramHudManager.getInstance().markSheetDismissing(sheet);
                    sheet.dismiss();
                    if (onCancel != null) onCancel.run();
                }),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(message)) {
            TextView msgView = new TextView(act);
            msgView.setText(message);
            msgView.setTextColor(pal.textSecondary);
            msgView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            msgView.setLineSpacing(dp(3), 1.0f);
            msgView.setPadding(dp(2), 0, dp(2), dp(2));
            MaxHeightScrollView scroll = new MaxHeightScrollView(act);
            scroll.addView(msgView);
            root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 16));
        }

        int ctaColor = destructive ? pal.semanticCrimson : pal.accentPrimary;
        String posLabel = TextUtils.isEmpty(confirmText) ? LocaleController.getString(R.string.OK) : confirmText.toString();
        String negLabel = TextUtils.isEmpty(cancelText) ? LocaleController.getString(R.string.Cancel) : cancelText.toString();

        TextView btnNeg = makeCtaButton(act, pal, negLabel, pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        btnNeg.setOnClickListener(v -> {
            ColgramHudManager.getInstance().markSheetDismissing(sheet);
            sheet.dismiss();
            if (onCancel != null) onCancel.run();
        });
        TextView btnPos = makeCtaButton(act, pal, posLabel, ctaColor, ColgramThemePolicy.contrastInkOn(ctaColor), false, 0);
        btnPos.setOnClickListener(v -> {
            ColgramHudManager.getInstance().markSheetDismissing(sheet);
            sheet.dismiss();
            if (onConfirm != null) onConfirm.run();
        });
        LinearLayout btnRow = buildAdaptiveActionButtons(act, btnNeg, btnPos, 1f, 1.25f);
        root.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(neutralText)) {
            TextView btnNeutral = makeCtaButton(act, pal, neutralText, pal.cardSurface, pal.accentPrimary, true,
                    withAlpha(pal.accentPrimary, 0x45));
            btnNeutral.setOnClickListener(v -> {
                ColgramHudManager.getInstance().markSheetDismissing(sheet);
                sheet.dismiss();
                if (onNeutral != null) onNeutral.run();
            });
            root.addView(btnNeutral, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        presentBottomSheet(act, sheet);
        return sheet;
    }

    public static BottomSheet showInfoSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                            CharSequence title, CharSequence message,
                                            CharSequence primaryText, Runnable onPrimary,
                                            CharSequence secondaryText, Runnable onSecondary,
                                            boolean selectableText) {
        if (!isValidActivity(act)) return null;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        LinearLayout root = makeSheetRoot(act, pal);
        final BottomSheet sheet = createFlagshipSheet(act, rp, false, false, root);
        root.addView(makeSheetHeader(act, pal, iconRes, pal.accentPrimary, title, null, null, sheet::dismiss),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout msgCard = makeCard(act, pal, false);
        TextView msgView = new TextView(act);
        msgView.setText(message == null ? "" : message);
        msgView.setTextColor(pal.textPrimary);
        msgView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        msgView.setLineSpacing(dp(3), 1.0f);
        msgView.setTextIsSelectable(selectableText);
        msgCard.addView(msgView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        MaxHeightScrollView scroll = new MaxHeightScrollView(act);
        scroll.addView(msgCard);
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        if (!TextUtils.isEmpty(primaryText) || !TextUtils.isEmpty(secondaryText)) {
            TextView btnSec = null;
            if (!TextUtils.isEmpty(secondaryText)) {
                btnSec = makeCtaButton(act, pal, secondaryText, pal.cardSurface, pal.textPrimary, true, pal.borderSubtle);
                btnSec.setOnClickListener(v -> {
                    ColgramHudManager.getInstance().markSheetDismissing(sheet);
                    sheet.dismiss();
                    if (onSecondary != null) onSecondary.run();
                });
            }
            TextView btnPri = null;
            if (!TextUtils.isEmpty(primaryText)) {
                btnPri = makeCtaButton(act, pal, primaryText, pal.accentPrimary, pal.onAccentPrimary, false, 0);
                btnPri.setOnClickListener(v -> {
                    ColgramHudManager.getInstance().markSheetDismissing(sheet);
                    sheet.dismiss();
                    if (onPrimary != null) onPrimary.run();
                });
            }
            LinearLayout row = buildAdaptiveActionButtons(act, btnSec, btnPri, 1f, 1.2f);
            root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            TextView closeBtn = makeCtaButton(act, pal, LocaleController.getString(R.string.Close),
                    pal.accentPrimary, pal.onAccentPrimary, false, 0);
            closeBtn.setOnClickListener(v -> sheet.dismiss());
            root.addView(closeBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        presentBottomSheet(act, sheet);
        return sheet;
    }

    public static BottomSheet showInputSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                             CharSequence title, CharSequence subtitle,
                                             CharSequence hint, CharSequence initialText,
                                             int inputType, boolean passwordMode, boolean secureWindow,
                                             boolean singleLine, CharSequence confirmText,
                                             OnInputConfirmed listener,
                                             CharSequence neutralText, OnInputConfirmed onNeutral) {
        if (!isValidActivity(act)) return null;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        LinearLayout root = makeSheetRoot(act, pal);
        final BottomSheet sheet = createFlagshipSheet(act, rp, true, secureWindow, root);
        final EditTextBoldCursor editText = makeStyledEditText(act, rp, pal, hint, initialText, inputType, singleLine);
        root.addView(makeSheetHeader(act, pal, iconRes, pal.accentPrimary, title, subtitle, null, () -> {
                    AndroidUtilities.hideKeyboard(editText);
                    sheet.dismiss();
                }),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout inputBox = makeInputContainer(act, pal, editText, passwordMode);

        LinearLayout inner = new LinearLayout(act);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.addView(inputBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        MaxHeightScrollView scroll = new MaxHeightScrollView(act);
        scroll.addView(inner);
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        Runnable submit = () -> {
            AndroidUtilities.hideKeyboard(editText);
            String val = editText.getText() == null ? "" : editText.getText().toString();
            sheet.dismiss();
            if (listener != null) listener.onConfirmed(val);
        };

        if (singleLine) {
            editText.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submit.run();
                    return true;
                }
                return false;
            });
        }

        TextView cancelBtn = makeCtaButton(act, pal, LocaleController.getString(R.string.Cancel),
                pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
        cancelBtn.setOnClickListener(v -> {
            AndroidUtilities.hideKeyboard(editText);
            sheet.dismiss();
        });
        String okLabel = TextUtils.isEmpty(confirmText) ? LocaleController.getString(R.string.Save) : confirmText.toString();
        TextView confirmBtn = makeCtaButton(act, pal, okLabel, pal.accentPrimary, pal.onAccentPrimary, false, 0);
        confirmBtn.setOnClickListener(v -> submit.run());
        LinearLayout btnRow = buildAdaptiveActionButtons(act, cancelBtn, confirmBtn, 1f, 1.3f);
        root.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (!TextUtils.isEmpty(neutralText)) {
            TextView nBtn = makeCtaButton(act, pal, neutralText, pal.cardSurface, pal.accentPrimary, true,
                    withAlpha(pal.accentPrimary, 0x45));
            nBtn.setOnClickListener(v -> {
                AndroidUtilities.hideKeyboard(editText);
                String val = editText.getText() == null ? "" : editText.getText().toString();
                ColgramHudManager.getInstance().markSheetDismissing(sheet);
                sheet.dismiss();
                if (onNeutral != null) onNeutral.onConfirmed(val);
            });
            root.addView(nBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        sheet.setOnShowListener(d -> UI_HANDLER.postDelayed(() -> {
            if (!sheet.isShowing() || sheet.isDismissed() || !isValidActivity(act)) return;
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        }, 120L));
        presentBottomSheet(act, sheet);
        return sheet;
    }

    public static BottomSheet showCustomViewSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                                  CharSequence title, CharSequence subtitle,
                                                  View customContent,
                                                  CharSequence positiveText, OnSheetButtonClick onPositive,
                                                  CharSequence neutralText, OnSheetButtonClick onNeutral,
                                                  CharSequence negativeText,
                                                  boolean needFocus, boolean secureWindow) {
        if (!isValidActivity(act)) return null;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        LinearLayout root = makeSheetRoot(act, pal);
        final BottomSheet sheet = createFlagshipSheet(act, rp, needFocus, secureWindow, root);
        root.addView(makeSheetHeader(act, pal, iconRes, pal.accentPrimary, title, subtitle, null, () -> {
                    AndroidUtilities.hideKeyboard(root);
                    sheet.dismiss();
                }),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        MaxHeightScrollView scroll = new MaxHeightScrollView(act);
        if (customContent != null) {
            if (customContent.getParent() instanceof ViewGroup) {
                ((ViewGroup) customContent.getParent()).removeView(customContent);
            }
            scroll.addView(customContent);
        }
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        if (!TextUtils.isEmpty(positiveText) || !TextUtils.isEmpty(negativeText)) {
            TextView btnNeg = null;
            if (!TextUtils.isEmpty(negativeText)) {
                btnNeg = makeCtaButton(act, pal, negativeText, pal.cardSurface, pal.textSecondary, true, pal.borderSubtle);
                btnNeg.setOnClickListener(v -> {
                    AndroidUtilities.hideKeyboard(root);
                    sheet.dismiss();
                });
            }
            TextView btnPos = null;
            if (!TextUtils.isEmpty(positiveText)) {
                btnPos = makeCtaButton(act, pal, positiveText, pal.accentPrimary, pal.onAccentPrimary, false, 0);
                btnPos.setOnClickListener(v -> {
                    ColgramHudManager.getInstance().beginSheetButtonAction(sheet);
                    try {
                        if (onPositive == null || onPositive.onClick(sheet)) {
                            ColgramHudManager.getInstance().markSheetDismissing(sheet);
                            AndroidUtilities.hideKeyboard(root);
                            sheet.dismiss();
                        }
                    } finally {
                        ColgramHudManager.getInstance().endSheetButtonAction(sheet);
                    }
                });
            }
            LinearLayout row = buildAdaptiveActionButtons(act, btnNeg, btnPos, 1f, 1.25f);
            root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        if (!TextUtils.isEmpty(neutralText)) {
            TextView btnNeutral = makeCtaButton(act, pal, neutralText, pal.cardSurface, pal.accentPrimary, true,
                    withAlpha(pal.accentPrimary, 0x45));
            btnNeutral.setOnClickListener(v -> {
                ColgramHudManager.getInstance().beginSheetButtonAction(sheet);
                try {
                    if (onNeutral == null || onNeutral.onClick(sheet)) {
                        ColgramHudManager.getInstance().markSheetDismissing(sheet);
                        AndroidUtilities.hideKeyboard(root);
                        sheet.dismiss();
                    }
                } finally {
                    ColgramHudManager.getInstance().endSheetButtonAction(sheet);
                }
            });
            root.addView(btnNeutral, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }

        presentBottomSheet(act, sheet);
        return sheet;
    }

    public static final class ProgressSheetHandle {
        private final BottomSheet sheet;
        private final TextView statusView;
        private final TextView metaView;
        private final ColgramProgressBarView progressBar;
        private final TextView percentView;
        private final TextView cancelBtn;
        private final TextView minimizeBtn;
        private final TextView retryBtn;
        private final ColgramAeroStyler.Palette pal;
        private final String activeCancelLabel;
        private Runnable activeCancelAction;
        private Runnable activeRetryAction;
        private boolean inErrorState;

        ProgressSheetHandle(BottomSheet sheet, TextView statusView, TextView metaView,
                            ColgramProgressBarView progressBar, TextView percentView,
                            TextView cancelBtn, TextView minimizeBtn, TextView retryBtn,
                            ColgramAeroStyler.Palette pal, Runnable onCancel, Runnable onRetry,
                            String activeCancelLabel) {
            this.sheet = sheet;
            this.statusView = statusView;
            this.metaView = metaView;
            this.progressBar = progressBar;
            this.percentView = percentView;
            this.cancelBtn = cancelBtn;
            this.minimizeBtn = minimizeBtn;
            this.retryBtn = retryBtn;
            this.pal = pal;
            this.activeCancelAction = onCancel;
            this.activeRetryAction = onRetry;
            this.activeCancelLabel = TextUtils.isEmpty(activeCancelLabel)
                    ? LocaleController.getString(R.string.Cancel) : activeCancelLabel;
        }

        public void setStatus(String text) {
            UI_HANDLER.post(() -> {
                if (statusView != null) statusView.setText(text == null ? "" : text);
            });
        }

        public void setProgress(int percent, String detail) {
            UI_HANDLER.post(() -> {
                inErrorState = false;
                if (retryBtn != null) retryBtn.setVisibility(View.GONE);
                if (minimizeBtn != null) minimizeBtn.setVisibility(View.VISIBLE);
                if (cancelBtn != null) cancelBtn.setText(activeCancelLabel);
                int clamped = Math.max(0, Math.min(100, percent));
                if (progressBar != null) {
                    if (percent >= 0) {
                        progressBar.setIndeterminate(false);
                        progressBar.setProgressFraction(clamped / 100f, true);
                    } else {
                        progressBar.setIndeterminate(true);
                    }
                }
                if (percentView != null) {
                    percentView.setText(percent >= 0 ? (clamped + "%") : "…");
                }
                if (statusView != null && detail != null) {
                    int nl = detail.indexOf('\n');
                    if (nl > 0 && metaView != null) {
                        statusView.setText(detail.substring(0, nl).trim());
                        String sub = detail.substring(nl + 1).trim();
                        metaView.setText(sub);
                        metaView.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
                    } else {
                        statusView.setText(detail);
                    }
                }
            });
        }

        public void setDownloadProgress(int percent, String primaryLine, String secondaryLine) {
            UI_HANDLER.post(() -> {
                inErrorState = false;
                if (retryBtn != null) retryBtn.setVisibility(View.GONE);
                if (minimizeBtn != null) minimizeBtn.setVisibility(View.VISIBLE);
                if (cancelBtn != null) cancelBtn.setText(activeCancelLabel);
                if (pal != null && statusView != null) {
                    statusView.setTextColor(pal.textPrimary);
                }
                if (progressBar != null) {
                    if (percent >= 0) {
                        int clamped = Math.max(0, Math.min(100, percent));
                        progressBar.setIndeterminate(false);
                        progressBar.setProgressFraction(clamped / 100f, true);
                    } else {
                        progressBar.setIndeterminate(true);
                    }
                }
                if (percentView != null) {
                    percentView.setText(percent >= 0 ? (Math.max(0, Math.min(100, percent)) + "%") : "");
                }
                if (statusView != null && primaryLine != null && !primaryLine.isEmpty()) {
                    statusView.setText(primaryLine);
                }
                if (metaView != null) {
                    String safeSub = secondaryLine == null ? "" : secondaryLine.trim();
                    metaView.setText(safeSub);
                    metaView.setVisibility(safeSub.isEmpty() ? View.GONE : View.VISIBLE);
                }
            });
        }

        public void resetForRetry(String primaryLine, String secondaryLine) {
            UI_HANDLER.post(() -> {
                inErrorState = false;
                if (retryBtn != null) retryBtn.setVisibility(View.GONE);
                if (minimizeBtn != null) minimizeBtn.setVisibility(View.VISIBLE);
                if (cancelBtn != null) cancelBtn.setText(activeCancelLabel);
                if (pal != null && statusView != null) {
                    statusView.setTextColor(pal.textPrimary);
                }
                if (progressBar != null) {
                    progressBar.setIndeterminate(true);
                }
                if (percentView != null) {
                    percentView.setText("");
                }
                if (statusView != null) {
                    statusView.setText(primaryLine == null ? "Повторное подключение…" : primaryLine);
                }
                if (metaView != null) {
                    String safeSub = secondaryLine == null ? "" : secondaryLine.trim();
                    metaView.setText(safeSub);
                    metaView.setVisibility(safeSub.isEmpty() ? View.GONE : View.VISIBLE);
                }
            });
        }

        public void showErrorWithRetry(String errorMessage, Runnable onRetry) {
            UI_HANDLER.post(() -> {
                inErrorState = true;
                if (onRetry != null) {
                    activeRetryAction = onRetry;
                }
                if (progressBar != null) {
                    progressBar.stopAnimations();
                    progressBar.setIndeterminate(false);
                }
                if (statusView != null) {
                    if (pal != null) statusView.setTextColor(pal.semanticCrimson);
                    statusView.setText("Не удалось скачать обновление");
                }
                if (metaView != null) {
                    String msg = (errorMessage == null || errorMessage.trim().isEmpty())
                            ? "Проверьте соединение и нажмите «Повторить»."
                            : errorMessage.trim();
                    metaView.setText(msg);
                    metaView.setVisibility(View.VISIBLE);
                }
                if (retryBtn != null && activeRetryAction != null) {
                    retryBtn.setVisibility(View.VISIBLE);
                }
                if (minimizeBtn != null) {
                    minimizeBtn.setVisibility(View.GONE);
                }
                if (cancelBtn != null) {
                    cancelBtn.setText(LocaleController.getString(R.string.Close));
                }
            });
        }

        public boolean isInErrorState() {
            return inErrorState;
        }

        public boolean isShowing() {
            return sheet != null && sheet.isShowing();
        }

        public BottomSheet getSheet() {
            return sheet;
        }

        public void dismiss() {
            UI_HANDLER.post(() -> {
                try {
                    if (progressBar != null) {
                        progressBar.stopAnimations();
                    }
                    if (sheet != null && sheet.isShowing()) {
                        sheet.dismiss();
                    }
                } catch (Throwable ignored) {
                }
            });
        }
    }

    public static ProgressSheetHandle showProgressSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                                        CharSequence title, CharSequence initialStatus,
                                                        boolean horizontalBar, Runnable onCancel) {
        return showOtaProgressSheet(act, rp, iconRes, title, initialStatus, null, horizontalBar, onCancel, null);
    }

    public static ProgressSheetHandle showOtaProgressSheet(Activity act, Theme.ResourcesProvider rp, int iconRes,
                                                           CharSequence title, CharSequence initialPrimary,
                                                           CharSequence initialSecondary, boolean horizontalBar,
                                                           Runnable onCancel, Runnable onRetry) {
        if (!isValidActivity(act)) return null;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        LinearLayout root = makeSheetRoot(act, pal);
        root.addView(makeSheetHeader(act, pal, iconRes, pal.accentPrimary, title, null, null),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout card = makeCard(act, pal, false);
        LinearLayout topRow = new LinearLayout(act);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView statusView = new TextView(act);
        statusView.setText(initialPrimary == null ? "" : initialPrimary);
        statusView.setTextColor(pal.textPrimary);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        statusView.setTypeface(AndroidUtilities.getTypeface("fonts/rmedium.ttf"));
        topRow.addView(statusView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        TextView pctView = null;
        if (horizontalBar) {
            pctView = new TextView(act);
            pctView.setText("");
            pctView.setTextColor(pal.accentPrimary);
            pctView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
            pctView.setTypeface(AndroidUtilities.bold());
            pctView.setGravity(Gravity.END);
            topRow.addView(pctView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 8, 0, 0, 0));
        }
        card.addView(topRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        ColgramProgressBarView hBar = null;
        if (horizontalBar) {
            hBar = new ColgramProgressBarView(act);
            hBar.setAccentColor(pal.accentPrimary, withAlpha(pal.textPrimary, pal.dark ? 0x22 : 0x14));
            hBar.setIndeterminate(true);
            card.addView(hBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 7, 0, 0, 0, 8));
        } else {
            org.telegram.ui.Components.RadialProgressView spinner =
                    new org.telegram.ui.Components.RadialProgressView(act, rp);
            spinner.setSize(dp(28));
            spinner.setProgressColor(pal.accentPrimary);
            card.addView(spinner, LayoutHelper.createLinear(36, 36, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 6));
        }

        TextView metaView = new TextView(act);
        String initSub = initialSecondary == null ? "" : initialSecondary.toString().trim();
        metaView.setText(initSub);
        metaView.setTextColor(pal.textSecondary);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        metaView.setLineSpacing(dp(2), 1.0f);
        metaView.setVisibility(initSub.isEmpty() ? View.GONE : View.VISIBLE);
        card.addView(metaView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        root.addView(card, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        final BottomSheet sheet = createFlagshipSheet(act, rp, false, false, root);
        final ProgressSheetHandle[] handleRef = new ProgressSheetHandle[1];

        TextView retryBtn = null;
        if (onRetry != null) {
            retryBtn = makeCtaButton(act, pal, "Повторить", pal.accentPrimary, pal.onAccentPrimary, false, 0);
            retryBtn.setVisibility(View.GONE);
            retryBtn.setOnClickListener(v -> {
                ProgressSheetHandle h = handleRef[0];
                Runnable r = h != null && h.activeRetryAction != null ? h.activeRetryAction : onRetry;
                if (h != null) {
                    h.resetForRetry("Повторное подключение…", "Возобновляем загрузку…");
                }
                if (r != null) r.run();
            });
            root.addView(retryBtn, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));
        }

        TextView cancelBtn = null;
        TextView minimizeBtn = null;
        final String cancelLabel = "Отменить загрузку";
        if (onCancel != null) {
            final AtomicBoolean cancelledOnce = new AtomicBoolean(false);
            final Runnable fireCancelOnce = () -> {
                if (cancelledOnce.compareAndSet(false, true)) {
                    onCancel.run();
                }
            };
            // Outside tap & hardware Back dismiss (minimize) the sheet WITHOUT cancelling the background download.
            sheet.setCancelable(true);
            sheet.setCanceledOnTouchOutside(true);

            minimizeBtn = makeCtaButton(act, pal, "Свернуть",
                    pal.cardSurface, pal.accentPrimary, true, withAlpha(pal.accentPrimary, 0x45));
            minimizeBtn.setOnClickListener(v -> sheet.dismiss());

            cancelBtn = makeCtaButton(act, pal, cancelLabel,
                    pal.cardSurface, pal.semanticCrimson, true, withAlpha(pal.semanticCrimson, 0x40));
            cancelBtn.setOnClickListener(v -> {
                ProgressSheetHandle h = handleRef[0];
                boolean wasError = h != null && h.isInErrorState();
                sheet.dismiss();
                if (!wasError) {
                    fireCancelOnce.run();
                }
            });
            root.addView(buildAdaptiveActionButtons(act, minimizeBtn, cancelBtn, 1f, 1.35f),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        } else {
            sheet.setCancelable(false);
            sheet.setCanceledOnTouchOutside(false);
        }

        ProgressSheetHandle handle = new ProgressSheetHandle(
                sheet, statusView, metaView, hBar, pctView, cancelBtn, minimizeBtn, retryBtn,
                pal, onCancel, onRetry, cancelLabel);
        handleRef[0] = handle;
        presentBottomSheet(act, sheet);
        return handle;
    }

    /**
     * Launches an OTA APK download through {@link org.colgram.core.ColgramUpdater} with a live
     * native Telegram progress sheet displaying exact MB/total, %, speed, ETA, Cancel, and Retry.
     */
    public static ProgressSheetHandle startOtaDownloadWithSheet(
            Activity act,
            Theme.ResourcesProvider rp,
            String versionTitle,
            String apkUrl,
            String expectedSha256,
            String sha256Url,
            long expectedSizeBytes
    ) {
        if (!isValidActivity(act) || apkUrl == null || apkUrl.trim().isEmpty()) {
            return null;
        }
        final Context appCtx = act.getApplicationContext();
        final String safeTitle = (versionTitle == null || versionTitle.trim().isEmpty())
                ? "Загрузка обновления" : versionTitle.trim();
        final String initPrimary = expectedSizeBytes > 0L
                ? org.colgram.core.ColgramUpdatePolicy.formatSizeAndPercent(0L, expectedSizeBytes)
                : "Подключение к серверу…";

        final ProgressSheetHandle[] handleRef = new ProgressSheetHandle[1];
        final Runnable[] startDownloadRef = new Runnable[1];

        final org.colgram.core.ColgramUpdater.ExtendedDownloadProgressListener listener =
                new org.colgram.core.ColgramUpdater.ExtendedDownloadProgressListener() {
                    @Override
                    public void onDetailedProgress(int percent, long downloadedBytes, long totalBytes,
                                                   long bytesPerSec, int streams,
                                                   String primaryLine, String secondaryLine) {
                        ProgressSheetHandle h = handleRef[0];
                        if (h != null && h.isShowing()) {
                            h.setDownloadProgress(percent, primaryLine, secondaryLine);
                        }
                    }

                    @Override
                    public void onProgress(int percent, long downloadedBytes, long totalBytes, String statusText) {
                        // Handled cleanly by onDetailedProgress without double redraws.
                    }

                    @Override
                    public void onComplete(boolean success, java.io.File apkFile, String message) {
                        ProgressSheetHandle h = handleRef[0];
                        if (success) {
                            if (h != null) h.dismiss();
                            return;
                        }
                        boolean cancelled = message != null && message.contains("отменена");
                        if (cancelled) {
                            if (h != null) h.dismiss();
                            return;
                        }
                        if (h != null && h.isShowing()) {
                            h.showErrorWithRetry(message, startDownloadRef[0]);
                        } else if (isValidActivity(act)) {
                            showNotice(act, R.drawable.msg_info,
                                    message == null || message.isEmpty() ? "Не удалось скачать обновление" : message,
                                    true);
                        }
                    }
                };

        startDownloadRef[0] = () -> org.colgram.core.ColgramUpdater.downloadAndInstall(
                appCtx, apkUrl, safeTitle, expectedSha256, sha256Url, expectedSizeBytes, listener);

        ProgressSheetHandle handle = showOtaProgressSheet(
                act,
                rp,
                R.drawable.msg_download,
                "Обновление " + safeTitle,
                initPrimary,
                "Подключение к каналу загрузки…",
                true,
                org.colgram.core.ColgramUpdater::cancelActiveDownload,
                startDownloadRef[0]
        );
        handleRef[0] = handle;
        if (handle != null) {
            startDownloadRef[0].run();
        }
        return handle;
    }

    public static void showNotice(BaseFragment fragment, CharSequence text, boolean isError) {
        showNotice(fragment, 0, text, isError);
    }

    public static void showNotice(Context context, CharSequence text, boolean isError) {
        showNotice(context, 0, text, isError);
    }

    public static void showNotice(Context context, int iconRes, CharSequence text, boolean isError) {
        if (TextUtils.isEmpty(text)) return;
        BaseFragment last = null;
        try {
            last = LaunchActivity.getSafeLastFragment();
        } catch (Throwable ignored) {
        }
        showNoticeInternal(last, context, iconRes, text, isError);
    }

    public static void showNotice(BaseFragment fragment, int iconRes, CharSequence text, boolean isError) {
        if (TextUtils.isEmpty(text)) return;
        Context ctx = fragment != null ? fragment.getParentActivity() : null;
        showNoticeInternal(fragment, ctx, iconRes, text, isError);
    }

    private static void showNoticeInternal(BaseFragment fragment, Context context, int iconRes,
                                           CharSequence text, boolean isError) {
        if (TextUtils.isEmpty(text)) return;
        String raw = text.toString().trim();
        String title = raw;
        String subtitle = "";
        int nl = raw.indexOf('\n');
        if (nl > 0) {
            title = raw.substring(0, nl).trim();
            subtitle = raw.substring(nl + 1).trim();
        } else {
            int colon = raw.indexOf(": ");
            if (colon > 0 && colon <= 36 && colon + 2 < raw.length()) {
                title = raw.substring(0, colon).trim();
                subtitle = raw.substring(colon + 2).trim();
            }
        }
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
        int accent = isError ? pal.semanticCrimson : pal.accentPrimary;
        int effIcon = iconRes != 0 ? iconRes : (isError ? R.drawable.msg_info : R.drawable.msg_check_s);
        Context hostCtx = context != null ? context
                : (fragment != null && fragment.getParentActivity() != null ? fragment.getParentActivity() : ColgramUiBridge.currentActivity());
        showHudBanner(hostCtx, title, subtitle, effIcon, accent, null, null);
    }

    public static void showHudBanner(Context ctx, String title, String subtitle, int iconRes, int accentColor) {
        showHudBanner(ctx, title, subtitle, iconRes, accentColor, null, null);
    }

    public static void showHudBanner(Context ctx, String title, String subtitle, int iconRes, int accentColor,
                                     String actionLabel, Runnable onAction) {
        final String safeTitle = title == null ? "" : title.trim();
        final String safeSub = subtitle == null ? "" : subtitle.trim();
        if (safeTitle.isEmpty() && safeSub.isEmpty()) return;
        Runnable task = () -> {
            Activity act = resolveHudActivity(ctx);
            if (!isValidActivity(act)) {
                Context appCtx = ctx != null ? ctx.getApplicationContext() : ApplicationLoader.applicationContext;
                if (appCtx != null) {
                    String msg = safeSub.isEmpty() ? safeTitle : (safeTitle.isEmpty() ? safeSub : (safeTitle + " — " + safeSub));
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
                }
                return;
            }
            ColgramHudManager.getInstance().showBanner(act, safeTitle, safeSub, iconRes, accentColor, actionLabel, onAction);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            UI_HANDLER.post(task);
        }
    }

    public static ProgressHudHandle showProgressHud(Context ctx, int iconRes, CharSequence title,
                                                    CharSequence initialMeta, Runnable onCancel) {
        final ProgressHudHandle handle = new ProgressHudHandle(ctx, iconRes, title, initialMeta, onCancel);
        Runnable startTask = handle::attachAndShowOnUi;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startTask.run();
        } else {
            UI_HANDLER.post(startTask);
        }
        return handle;
    }

    public static void showMalwareWarningSheet(
            Activity act,
            Theme.ResourcesProvider rp,
            String fileName, String ext, long sizeBytes,
            String threatReason, boolean isOpenAction,
            Runnable onProceedConfirmed) {
        if (!isValidActivity(act)) return;
        final ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        final LinearLayout root = makeSheetRoot(act, pal);
        final String rawName = fileName == null ? "file" : fileName;
        final boolean hasBidiSpoof = hasBidiOverrideChars(rawName);
        final String displayName = sanitizeDisplayFilename(rawName);
        final boolean ru = isRu();
        final String extLabel = TextUtils.isEmpty(ext) ? (ru ? "ФАЙЛ" : "FILE") : ext.trim().toUpperCase(Locale.ROOT);

        root.addView(makeSheetHeader(
                act, pal,
                R.drawable.outline_shield_check, pal.semanticCrimson,
                isOpenAction
                        ? (ru ? "Опасный файл перед запуском" : "Dangerous file before launch")
                        : (ru ? "Щит загрузок заблокировал файл" : "Download Shield blocked file"),
                isOpenAction
                        ? (ru ? "Проверьте тип файла перед открытием" : "Verify file type before opening")
                        : (ru ? "Потенциально опасный или сверхбольшой файл" : "Potentially unsafe or oversized file"),
                extLabel
        ), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout infoCard = makeCard(act, pal, false);
        TextView nameTv = new TextView(act);
        nameTv.setText(displayName);
        nameTv.setTextColor(pal.textPrimary);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        nameTv.setTypeface(AndroidUtilities.bold());
        nameTv.setMaxLines(3);
        nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        infoCard.addView(nameTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        LinearLayout pillsRow = new LinearLayout(act);
        pillsRow.setOrientation(LinearLayout.HORIZONTAL);
        pillsRow.addView(makePillChip(act, formatBytesRu(sizeBytes),
                withAlpha(pal.semanticCrimson, pal.dark ? 0x26 : 0x14),
                pal.semanticCrimson, withAlpha(pal.semanticCrimson, 0x48)),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        pillsRow.addView(makePillChip(act, (ru ? "Тип: " : "Type: ") + extLabel,
                pal.chipSurface, pal.textSecondary, pal.borderSubtle),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
        if (hasBidiSpoof) {
            pillsRow.addView(makePillChip(act, ru ? "RLO-подмена!" : "RLO spoof!",
                    withAlpha(pal.semanticAmber, 0x28), pal.semanticAmber, withAlpha(pal.semanticAmber, 0x55)),
                    LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        }
        infoCard.addView(pillsRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

        TextView reasonTv = new TextView(act);
        String reason = TextUtils.isEmpty(threatReason)
                ? (ru
                        ? "Файл содержит исполняемое расширение или превышает безопасный лимит автозагрузки."
                        : "File uses an executable extension or exceeds the safe auto-download limit.")
                : threatReason;
        if (hasBidiSpoof) {
            reason = reason + (ru
                    ? "\nОбнаружены скрытые символы направления текста (Unicode RLO), маскирующие расширение."
                    : "\nHidden Unicode directional override characters detected, masking the extension.");
        }
        reasonTv.setText(reason);
        reasonTv.setTextColor(pal.textSecondary);
        reasonTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
        reasonTv.setLineSpacing(dp(2.5f), 1.0f);
        infoCard.addView(reasonTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        MaxHeightScrollView scroll = new MaxHeightScrollView(act);
        scroll.addView(infoCard);
        root.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 14));

        final BottomSheet sheet = createFlagshipSheet(act, rp, false, false, root);

        TextView proceedBtn = makeCtaButton(
                act,
                pal,
                isOpenAction
                        ? (ru ? "Всё равно открыть" : "Open anyway")
                        : (ru ? "Всё равно скачать" : "Download anyway"),
                pal.cardSurface,
                pal.semanticCrimson,
                true,
                withAlpha(pal.semanticCrimson, 0x60)
        );
        proceedBtn.setOnClickListener(v -> {
            ColgramHudManager.getInstance().markSheetDismissing(sheet);
            sheet.dismiss();
            if (onProceedConfirmed != null) onProceedConfirmed.run();
        });

        TextView cancelBtn = makeCtaButton(
                act,
                pal,
                LocaleController.getString(R.string.Cancel),
                pal.accentPrimary,
                pal.onAccentPrimary,
                false,
                0
        );
        cancelBtn.setOnClickListener(v -> sheet.dismiss());

        LinearLayout btnRow = buildAdaptiveActionButtons(act, proceedBtn, cancelBtn, 1.05f, 1f);
        root.addView(btnRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        presentBottomSheet(act, sheet);
    }

    private static final java.util.WeakHashMap<BottomSheet, android.content.DialogInterface.OnDismissListener> SHEET_DISMISS_LISTENERS =
            new java.util.WeakHashMap<>();
    private static final java.util.Set<BottomSheet> FRAGMENT_HOSTED_SHEETS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    /**
     * Attaches a dismiss callback without overwriting {@code BaseFragment.showDialog}'s internal
     * listener (which clears {@code visibleDialog = null}).
     */
    public static void addOnDismissListener(
            BottomSheet sheet, android.content.DialogInterface.OnDismissListener listener) {
        if (sheet == null || listener == null) return;
        boolean hosted;
        synchronized (SHEET_DISMISS_LISTENERS) {
            hosted = FRAGMENT_HOSTED_SHEETS.contains(sheet);
            if (hosted) {
                android.content.DialogInterface.OnDismissListener prev = SHEET_DISMISS_LISTENERS.get(sheet);
                if (prev == null) {
                    SHEET_DISMISS_LISTENERS.put(sheet, listener);
                } else {
                    SHEET_DISMISS_LISTENERS.put(sheet, d -> {
                        try { prev.onDismiss(d); } catch (Throwable ignored) {}
                        listener.onDismiss(d);
                    });
                }
            }
        }
        if (!hosted) {
            sheet.setOnDismissListener(listener);
        }
    }

    private static void presentBottomSheet(Activity act, BottomSheet sheet) {
        if (sheet == null || !isValidActivity(act)) return;
        if (act instanceof org.telegram.ui.LaunchActivity) {
            try {
                BaseFragment last = org.telegram.ui.LaunchActivity.getSafeLastFragment();
                if (last != null && !last.isFinishing() && last.getParentLayout() != null && last.getParentActivity() == act) {
                    android.app.Dialog visible = last.getVisibleDialog();
                    if (visible == null || (visible instanceof BottomSheet && ((BottomSheet) visible).isDismissed())) {
                        synchronized (SHEET_DISMISS_LISTENERS) {
                            FRAGMENT_HOSTED_SHEETS.add(sheet);
                        }
                        android.app.Dialog shown = last.showDialog(sheet, d -> {
                            android.content.DialogInterface.OnDismissListener extra;
                            synchronized (SHEET_DISMISS_LISTENERS) {
                                FRAGMENT_HOSTED_SHEETS.remove(sheet);
                                extra = SHEET_DISMISS_LISTENERS.remove(sheet);
                            }
                            if (extra != null) {
                                extra.onDismiss(d);
                            }
                        });
                        if (shown != null) {
                            return;
                        }
                        synchronized (SHEET_DISMISS_LISTENERS) {
                            FRAGMENT_HOSTED_SHEETS.remove(sheet);
                            SHEET_DISMISS_LISTENERS.remove(sheet);
                        }
                    }
                }
            } catch (Throwable ignored) {
                synchronized (SHEET_DISMISS_LISTENERS) {
                    FRAGMENT_HOSTED_SHEETS.remove(sheet);
                }
            }
        }
        try {
            sheet.show();
        } catch (Throwable ignored) {
        }
    }

    private static Activity resolveHudActivity(Context ctx) {
        if (ctx instanceof Activity) {
            Activity a = (Activity) ctx;
            if (isValidActivity(a)) return a;
        }
        if (ctx != null) {
            Activity found = AndroidUtilities.findActivity(ctx);
            if (isValidActivity(found)) return found;
        }
        Activity cur = ColgramUiBridge.currentActivity();
        if (isValidActivity(cur)) return cur;
        return isValidActivity(LaunchActivity.instance) ? LaunchActivity.instance : null;
    }

    private static boolean hasBidiOverrideChars(String name) {
        if (name == null) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069') || c == '\u200E' || c == '\u200F') {
                return true;
            }
        }
        return false;
    }

    private static String sanitizeDisplayFilename(String name) {
        if (name == null) return "";
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069') || c == '\u200E' || c == '\u200F' || c < 0x20) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String formatBytesRu(long bytes) {
        boolean ru = isRu();
        if (bytes <= 0L) return ru ? "0 Б" : "0 B";
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, ru ? "%.2f ГБ" : "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.US, ru ? "%.1f МБ" : "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return Math.max(1L, bytes / 1024L) + (ru ? " КБ" : " KB");
        }
        return bytes + (ru ? " Б" : " B");
    }

    private static String formatProgressMetaRu(long copied, long total) {
        boolean ru = isRu();
        if (total <= 0L) {
            return copied <= 0L ? (ru ? "Подготовка…" : "Preparing…") : formatBytesRu(copied);
        }
        if (total >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, ru ? "%.2f / %.2f ГБ" : "%.2f / %.2f GB",
                    Math.min(copied, total) / (1024.0 * 1024.0 * 1024.0),
                    total / (1024.0 * 1024.0 * 1024.0));
        }
        if (total >= 1024L * 1024L) {
            long cMb = Math.round(Math.min(copied, total) / (1024.0 * 1024.0));
            long tMb = Math.max(1L, Math.round(total / (1024.0 * 1024.0)));
            return cMb + " / " + tMb + (ru ? " МБ" : " MB");
        }
        long cKb = Math.round(Math.min(copied, total) / 1024.0);
        long tKb = Math.max(1L, Math.round(total / 1024.0));
        return cKb + " / " + tKb + (ru ? " КБ" : " KB");
    }

    public static final class ColgramProgressBarView extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shimmerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final RectF fillRect = new RectF();
        private final Matrix shimmerMatrix = new Matrix();
        private LinearGradient fillShader;
        private LinearGradient shimmerShader;
        private int lastW;
        private int accentColor;
        private int trackColor;
        private float animatedFraction = 0f;
        private float targetFraction = 0f;
        private boolean indeterminate = false;
        private float shimmerOffset = 0f;
        private ObjectAnimator fractionAnim;
        private ValueAnimator shimmerAnim;

        public ColgramProgressBarView(Context context) {
            super(context);
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            this.accentColor = pal.accentPrimary;
            this.trackColor = withAlpha(pal.textPrimary, pal.dark ? 0x1A : 0x12);
        }

        public void setAccentColor(int accent, int track) {
            if (this.accentColor != accent || this.trackColor != track) {
                this.accentColor = accent;
                this.trackColor = track;
                this.fillShader = null;
                invalidate();
            }
        }

        public float getAnimatedFraction() {
            return animatedFraction;
        }

        public void setAnimatedFraction(float fraction) {
            this.animatedFraction = Math.max(0f, Math.min(1f, fraction));
            invalidate();
        }

        public void setProgressFraction(float fraction, boolean animate) {
            float clamped = Math.max(0f, Math.min(1f, fraction));
            if (indeterminate) {
                indeterminate = false;
                syncShimmerAnim();
            }
            targetFraction = clamped;
            if (fractionAnim != null) {
                ObjectAnimator a = fractionAnim;
                fractionAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            if (animate && Math.abs(clamped - animatedFraction) > 0.002f) {
                fractionAnim = ObjectAnimator.ofFloat(this, "animatedFraction", animatedFraction, clamped);
                fractionAnim.setDuration(180L);
                fractionAnim.setInterpolator(new DecelerateInterpolator());
                fractionAnim.start();
            } else {
                setAnimatedFraction(clamped);
            }
        }

        public void setIndeterminate(boolean ind) {
            if (this.indeterminate != ind) {
                this.indeterminate = ind;
                if (ind && fractionAnim != null) {
                    ObjectAnimator a = fractionAnim;
                    fractionAnim = null;
                    a.removeAllUpdateListeners();
                    a.removeAllListeners();
                    a.cancel();
                }
                syncShimmerAnim();
                invalidate();
            }
        }

        public void stopAnimations() {
            if (fractionAnim != null) {
                ObjectAnimator a = fractionAnim;
                fractionAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            if (shimmerAnim != null) {
                ValueAnimator a = shimmerAnim;
                shimmerAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
        }

        private long lastShimmerFrameMs;

        private void syncShimmerAnim() {
            Context ctx = getContext();
            boolean shouldRun = indeterminate
                    && org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()
                    && isAttachedToWindow()
                    && getVisibility() == VISIBLE
                    && getWindowVisibility() == VISIBLE
                    && !ApplicationLoader.mainInterfacePaused
                    && org.colgram.core.ColgramOptimizer.snapshotMotionState(ctx)
                    && (Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled());
            if (shouldRun && shimmerAnim == null) {
                lastShimmerFrameMs = 0L;
                shimmerAnim = ValueAnimator.ofFloat(0f, 1f);
                shimmerAnim.setDuration(1100L);
                shimmerAnim.setRepeatCount(ValueAnimator.INFINITE);
                shimmerAnim.setInterpolator(new LinearInterpolator());
                shimmerAnim.addUpdateListener(a -> {
                    Context c = getContext();
                    if (!isAttachedToWindow() || !org.colgram.core.ColgramOptimizer.snapshotMotionState(c)) {
                        syncShimmerAnim();
                        return;
                    }
                    long stepMs = Math.max(24L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(c));
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastShimmerFrameMs < stepMs) {
                        return;
                    }
                    lastShimmerFrameMs = nowMs;
                    shimmerOffset = (float) a.getAnimatedValue();
                    invalidate();
                });
                shimmerAnim.start();
            } else if (!shouldRun && shimmerAnim != null) {
                ValueAnimator a = shimmerAnim;
                shimmerAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncShimmerAnim();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            stopAnimations();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            syncShimmerAnim();
        }

        @Override
        protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            syncShimmerAnim();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h * 0.5f;

            trackPaint.setColor(trackColor);
            trackRect.set(0f, 0f, w, h);
            canvas.drawRoundRect(trackRect, r, r, trackPaint);

            if (fillShader == null || lastW != w) {
                lastW = w;
                int c2 = ColgramAeroStyler.Palette.resolve().accentSecondary;
                if (accentColor != ColgramAeroStyler.Palette.resolve().accentPrimary) {
                    c2 = accentColor;
                }
                fillShader = new LinearGradient(0f, 0f, w, 0f, accentColor, c2, Shader.TileMode.CLAMP);
                fillPaint.setShader(fillShader);
                shimmerShader = new LinearGradient(-w * 0.35f, 0f, w * 0.35f, 0f,
                        new int[]{withAlpha(accentColor, 0x33), accentColor, withAlpha(accentColor, 0x33)},
                        new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
                shimmerPaint.setShader(shimmerShader);
            }

            if (indeterminate) {
                if (!org.colgram.core.ColgramDesignConfig.isMenuEffectsEnabled()) {
                    float barW = w * 0.35f;
                    fillRect.set(0f, 0f, Math.min(w, barW), h);
                    canvas.drawRoundRect(fillRect, r, r, fillPaint);
                } else {
                    float barW = w * 0.42f;
                    float startX = (w + barW) * shimmerOffset - barW;
                    shimmerMatrix.setTranslate(startX, 0f);
                    shimmerShader.setLocalMatrix(shimmerMatrix);
                    fillRect.set(Math.max(0f, startX), 0f, Math.min(w, startX + barW), h);
                    if (fillRect.width() > 0f) {
                        canvas.drawRoundRect(fillRect, r, r, shimmerPaint);
                    }
                }
            } else if (animatedFraction > 0f) {
                float fillW = Math.max(h, w * animatedFraction);
                fillRect.set(0f, 0f, Math.min(w, fillW), h);
                canvas.drawRoundRect(fillRect, r, r, fillPaint);
            }
        }
    }

    public static final class ProgressHudHandle {
        private final Context initCtx;
        private final int iconRes;
        private final CharSequence initTitle;
        private final CharSequence initMeta;
        private final Runnable onCancel;

        private boolean attached;
        private boolean finished;
        private boolean dismissed;
        private long lastBytes;
        private long lastTotal;
        private CharSequence latestTitle;
        private CharSequence latestMeta;
        private ColgramHudManager.HudCardView cardView;

        ProgressHudHandle(Context ctx, int iconRes, CharSequence title, CharSequence initialMeta, Runnable onCancel) {
            this.initCtx = ctx;
            this.iconRes = iconRes;
            this.initTitle = title == null ? "" : title;
            this.initMeta = initialMeta == null ? "" : initialMeta;
            this.onCancel = onCancel;
            this.latestTitle = this.initTitle;
            this.latestMeta = this.initMeta;
        }

        void attachAndShowOnUi() {
            if (dismissed || finished) return;
            Activity act = resolveHudActivity(initCtx);
            if (!isValidActivity(act)) return;
            cardView = ColgramHudManager.getInstance().showProgressCard(
                    act, iconRes != 0 ? iconRes : R.drawable.msg_download,
                    latestTitle, latestMeta, () -> {
                        dismiss();
                        if (onCancel != null) {
                            onCancel.run();
                        }
                    });
            attached = cardView != null;
            if (attached && lastTotal > 0L) {
                cardView.updateProgress(lastBytes, lastTotal, latestTitle);
            }
        }

        public void update(long bytesCopied, long totalBytes, CharSequence titleOrNull) {
            Runnable r = () -> {
                if (dismissed || finished) return;
                lastBytes = bytesCopied;
                lastTotal = totalBytes;
                if (titleOrNull != null) {
                    latestTitle = titleOrNull;
                }
                latestMeta = formatProgressMetaRu(bytesCopied, totalBytes);
                if (!attached) {
                    attachAndShowOnUi();
                }
                if (cardView != null) {
                    cardView.updateProgress(bytesCopied, totalBytes, latestTitle);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else UI_HANDLER.post(r);
        }

        public void setIndeterminate(CharSequence meta) {
            Runnable r = () -> {
                if (dismissed || finished) return;
                latestMeta = meta == null ? "" : meta;
                if (!attached) {
                    attachAndShowOnUi();
                }
                if (cardView != null) {
                    cardView.setProgressIndeterminate(latestMeta);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else UI_HANDLER.post(r);
        }

        public void complete(CharSequence doneTitle, CharSequence doneSub) {
            Runnable r = () -> {
                if (dismissed || finished) return;
                if (!attached) {
                    attachAndShowOnUi();
                }
                finished = true;
                if (cardView != null) {
                    ColgramHudManager.getInstance().completeProgressCard(cardView, doneTitle, doneSub);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else UI_HANDLER.post(r);
        }

        public void fail(CharSequence errTitle, CharSequence errSub) {
            Runnable r = () -> {
                if (dismissed || finished) return;
                if (!attached) {
                    attachAndShowOnUi();
                }
                finished = true;
                if (cardView != null) {
                    ColgramHudManager.getInstance().failProgressCard(cardView, errTitle, errSub);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else UI_HANDLER.post(r);
        }

        public void dismiss() {
            Runnable r = () -> {
                if (dismissed) return;
                dismissed = true;
                if (cardView != null) {
                    ColgramHudManager.getInstance().dismissCard(cardView);
                    cardView = null;
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else UI_HANDLER.post(r);
        }
    }

    private static final class ColgramHudManager {
        private static final ColgramHudManager INSTANCE = new ColgramHudManager();

        static ColgramHudManager getInstance() {
            return INSTANCE;
        }

        private static final class PendingBanner {
            final Activity act;
            final String title;
            final String subtitle;
            final int iconRes;
            final int accentColor;
            final String actionLabel;
            final Runnable onAction;

            PendingBanner(Activity act, String title, String subtitle, int iconRes,
                          int accentColor, String actionLabel, Runnable onAction) {
                this.act = act;
                this.title = title;
                this.subtitle = subtitle;
                this.iconRes = iconRes;
                this.accentColor = accentColor;
                this.actionLabel = actionLabel;
                this.onAction = onAction;
            }
        }

        private HudCardView activeBanner;
        private HudCardView activeProgress;
        private BottomSheet activeActionSheet;
        private java.lang.ref.WeakReference<BottomSheet> dismissingSheetRef;
        private PendingBanner pendingBanner;
        private final Runnable autoDismissBanner = () -> {
            if (activeBanner != null) {
                dismissCard(activeBanner);
            }
        };
        private final Runnable autoDismissProgress = () -> {
            if (activeProgress != null) {
                dismissCard(activeProgress);
            }
        };

        void beginSheetButtonAction(BottomSheet sheet) {
            activeActionSheet = sheet;
            pendingBanner = null;
        }

        void markSheetDismissing(BottomSheet sheet) {
            if (sheet != null) {
                dismissingSheetRef = new java.lang.ref.WeakReference<>(sheet);
                final java.lang.ref.WeakReference<BottomSheet> ref = dismissingSheetRef;
                UI_HANDLER.postDelayed(() -> {
                    if (dismissingSheetRef == ref) {
                        BottomSheet cur = ref.get();
                        if (cur == null || !cur.isShowing() || cur.isDismissed()) {
                            dismissingSheetRef = null;
                        }
                    }
                }, 600L);
            }
        }

        void clearDismissingSheet(BottomSheet sheet) {
            if (dismissingSheetRef != null) {
                BottomSheet cur = dismissingSheetRef.get();
                if (cur == null || cur == sheet) {
                    dismissingSheetRef = null;
                }
            }
        }

        void endSheetButtonAction(BottomSheet sheet) {
            if (activeActionSheet == sheet) {
                activeActionSheet = null;
            }
            PendingBanner deferred = pendingBanner;
            pendingBanner = null;
            if (deferred != null) {
                showBanner(deferred.act, deferred.title, deferred.subtitle, deferred.iconRes,
                        deferred.accentColor, deferred.actionLabel, deferred.onAction);
            }
        }

        void showBanner(Activity act, String title, String subtitle, int iconRes, int accentColor,
                        String actionLabel, Runnable onAction) {
            if (activeActionSheet != null) {
                pendingBanner = new PendingBanner(act, title, subtitle, iconRes, accentColor, actionLabel, onAction);
                return;
            }
            UI_HANDLER.removeCallbacks(autoDismissBanner);
            ViewGroup host = resolveOverlayHost(act);
            if (host == null) return;

            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            int effAccent = accentColor != 0 ? accentColor : pal.accentPrimary;
            int effIcon = iconRes != 0 ? iconRes
                    : (effAccent == pal.semanticCrimson ? R.drawable.msg_info : R.drawable.msg_check_s);

            if (activeBanner != null && activeBanner.getParent() == host && !activeBanner.isDismissing) {
                activeBanner.bindBanner(pal, effIcon, effAccent, title, subtitle, actionLabel, onAction);
                applyHostMargins(host, activeBanner, false);
                long delay = (effAccent == pal.semanticCrimson || safeLen(subtitle) > 48) ? 4000L : 2800L;
                UI_HANDLER.postDelayed(autoDismissBanner, delay);
                return;
            }
            if (activeBanner != null) {
                removeImmediate(activeBanner);
                activeBanner = null;
            }

            final HudCardView[] cardHolder = new HudCardView[1];
            HudCardView card = new HudCardView(act, false, () -> dismissCard(cardHolder[0]));
            cardHolder[0] = card;
            card.bindBanner(pal, effIcon, effAccent, title, subtitle, actionLabel, onAction);
            activeBanner = card;
            attachAndAnimateIn(host, card, false);

            long delay = (effAccent == pal.semanticCrimson || safeLen(subtitle) > 48) ? 4000L : 2800L;
            UI_HANDLER.postDelayed(autoDismissBanner, delay);
        }

        HudCardView showProgressCard(Activity act, int iconRes, CharSequence title, CharSequence meta, Runnable onCancel) {
            UI_HANDLER.removeCallbacks(autoDismissProgress);
            ViewGroup host = resolveOverlayHost(act);
            if (host == null) return null;
            if (activeProgress != null) {
                removeImmediate(activeProgress);
                activeProgress = null;
            }
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            HudCardView card = new HudCardView(act, true, onCancel);
            card.bindProgress(pal, iconRes, pal.accentPrimary, title, meta);
            activeProgress = card;
            attachAndAnimateIn(host, card, true);
            return card;
        }

        void completeProgressCard(HudCardView card, CharSequence title, CharSequence sub) {
            if (card == null || card.isDismissing) return;
            UI_HANDLER.removeCallbacks(autoDismissProgress);
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            card.showCompleted(pal, title, sub);
            UI_HANDLER.postDelayed(autoDismissProgress, 1200L);
        }

        void failProgressCard(HudCardView card, CharSequence title, CharSequence sub) {
            if (card == null || card.isDismissing) return;
            UI_HANDLER.removeCallbacks(autoDismissProgress);
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            card.showFailed(pal, title, sub);
            UI_HANDLER.postDelayed(autoDismissProgress, 3200L);
        }

        void dismissCard(HudCardView card) {
            if (card == null || card.isDismissing) return;
            card.isDismissing = true;
            if (card == activeBanner) {
                UI_HANDLER.removeCallbacks(autoDismissBanner);
            } else if (card == activeProgress) {
                UI_HANDLER.removeCallbacks(autoDismissProgress);
            }
            if (card.progressBar != null) {
                card.progressBar.stopAnimations();
            }
            card.cancelEnterSprings();
            float targetY = card.topOverlay ? -dp(24) : dp(24);
            card.animate().setListener(null).cancel();
            card.animate()
                    .alpha(0f)
                    .translationY(targetY)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(190L)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .setListener(new AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(Animator animation) {
                            removeImmediate(card);
                            if (card == activeBanner) activeBanner = null;
                            if (card == activeProgress) activeProgress = null;
                        }
                    })
                    .start();
        }

        private void removeImmediate(HudCardView card) {
            if (card == null) return;
            card.cancelEnterSprings();
            card.animate().setListener(null).cancel();
            ViewCompat.setOnApplyWindowInsetsListener(card, null);
            if (card.progressBar != null) {
                card.progressBar.stopAnimations();
            }
            if (card.getParent() instanceof ViewGroup) {
                ((ViewGroup) card.getParent()).removeView(card);
            }
            if (card == activeBanner) activeBanner = null;
            if (card == activeProgress) activeProgress = null;
        }

        private ViewGroup resolveOverlayHost(Activity act) {
            if (!isValidActivity(act)) return null;
            try {
                BaseFragment last = LaunchActivity.getSafeLastFragment();
                BottomSheet dismissingSheet = dismissingSheetRef != null ? dismissingSheetRef.get() : null;
                if (dismissingSheet == null || last == null || last.getVisibleDialog() != dismissingSheet) {
                    dismissingSheetRef = null;
                    dismissingSheet = null;
                }
                if (last != null && last.getVisibleDialog() instanceof BottomSheet) {
                    BottomSheet bs = (BottomSheet) last.getVisibleDialog();
                    if (bs != dismissingSheet && bs.isShowing() && !bs.isDismissed()
                            && bs.getWindow() != null
                            && bs.getWindow().getDecorView() instanceof ViewGroup
                            && bs.getWindow().getDecorView().isAttachedToWindow()) {
                        return (ViewGroup) bs.getWindow().getDecorView();
                    }
                }
            } catch (Throwable ignored) {}
            if (act.getWindow() != null && act.getWindow().getDecorView() instanceof ViewGroup) {
                return (ViewGroup) act.getWindow().getDecorView();
            }
            return null;
        }

        private void attachAndAnimateIn(ViewGroup host, HudCardView card, boolean topOverlay) {
            int hostW = host.getWidth();
            if (hostW <= 0) {
                hostW = AndroidUtilities.displaySize != null && AndroidUtilities.displaySize.x > 0
                        ? AndroidUtilities.displaySize.x : dp(360);
            }
            int maxW = Math.max(dp(200), Math.min(hostW - dp(28), dp(420)));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    maxW,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    (topOverlay ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL
            );
            card.setLayoutParams(lp);
            applyHostMargins(host, card, topOverlay);

            ViewCompat.setOnApplyWindowInsetsListener(card, (v, insets) -> {
                applyHostMargins(host, card, topOverlay, insets);
                return insets;
            });

            host.addView(card);
            if (!ColgramMenuChrome.canRunRichMotion(card.getContext())) {
                card.setAlpha(1f);
                card.setScaleX(1f);
                card.setScaleY(1f);
                card.setTranslationY(0f);
                return;
            }
            card.setAlpha(0f);
            card.setScaleX(0.95f);
            card.setScaleY(0.95f);
            card.setTranslationY(topOverlay ? -dp(22) : dp(22));
            card.animate()
                    .alpha(1f)
                    .setDuration(180L)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .start();
            card.cancelEnterSprings();
            androidx.dynamicanimation.animation.SpringAnimation ty =
                    new androidx.dynamicanimation.animation.SpringAnimation(
                            card, androidx.dynamicanimation.animation.DynamicAnimation.TRANSLATION_Y, 0f);
            ty.getSpring().setStiffness(420f).setDampingRatio(0.72f);
            card.enterTy = ty;
            ty.start();
            androidx.dynamicanimation.animation.SpringAnimation sx =
                    new androidx.dynamicanimation.animation.SpringAnimation(
                            card, androidx.dynamicanimation.animation.DynamicAnimation.SCALE_X, 1f);
            sx.setMinimumVisibleChange(0.002f);
            sx.getSpring().setStiffness(420f).setDampingRatio(0.72f);
            card.enterSx = sx;
            sx.start();
            androidx.dynamicanimation.animation.SpringAnimation sy =
                    new androidx.dynamicanimation.animation.SpringAnimation(
                            card, androidx.dynamicanimation.animation.DynamicAnimation.SCALE_Y, 1f);
            sy.setMinimumVisibleChange(0.002f);
            sy.getSpring().setStiffness(420f).setDampingRatio(0.72f);
            card.enterSy = sy;
            sy.start();
        }

        private void applyHostMargins(ViewGroup host, HudCardView card, boolean topOverlay) {
            WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(host);
            applyHostMargins(host, card, topOverlay, insets);
        }

        private void applyHostMargins(ViewGroup host, HudCardView card, boolean topOverlay, WindowInsetsCompat insets) {
            if (!(card.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
            int topInset = AndroidUtilities.statusBarHeight;
            int bottomInset = AndroidUtilities.navigationBarHeight;
            if (insets != null) {
                Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
                Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
                topInset = Math.max(topInset, sys.top);
                bottomInset = Math.max(bottomInset, Math.max(sys.bottom, ime.bottom));
            }
            boolean changed = false;
            if (topOverlay) {
                int targetTop = topInset + dp(10);
                if (lp.topMargin != targetTop) {
                    lp.topMargin = targetTop;
                    changed = true;
                }
            } else {
                int targetBottom = bottomInset + dp(14);
                if (lp.bottomMargin != targetBottom) {
                    lp.bottomMargin = targetBottom;
                    changed = true;
                }
            }
            if (changed) {
                card.setLayoutParams(lp);
            }
        }

        private static int safeLen(String s) {
            return s == null ? 0 : s.length();
        }

        static final class HudCardView extends LinearLayout {
            final boolean topOverlay;
            final FrameLayout iconBadge;
            final ImageView iconView;
            final TextView titleView;
            final TextView subtitleView;
            final TextView metaView;
            final ColgramProgressBarView progressBar;
            final TextView ctaBtn;
            final ImageView closeBtn;
            final Runnable onClose;
            boolean isDismissing;
            androidx.dynamicanimation.animation.SpringAnimation enterTy;
            androidx.dynamicanimation.animation.SpringAnimation enterSx;
            androidx.dynamicanimation.animation.SpringAnimation enterSy;
            private float downX;
            private float downY;
            private boolean swiping;

            void cancelEnterSprings() {
                if (enterTy != null) {
                    androidx.dynamicanimation.animation.SpringAnimation s = enterTy;
                    enterTy = null;
                    s.cancel();
                }
                if (enterSx != null) {
                    androidx.dynamicanimation.animation.SpringAnimation s = enterSx;
                    enterSx = null;
                    s.cancel();
                }
                if (enterSy != null) {
                    androidx.dynamicanimation.animation.SpringAnimation s = enterSy;
                    enterSy = null;
                    s.cancel();
                }
            }

            HudCardView(Context ctx, boolean isProgress, Runnable onClose) {
                super(ctx);
                this.topOverlay = isProgress;
                this.onClose = onClose;
                setOrientation(HORIZONTAL);
                setGravity(Gravity.CENTER_VERTICAL);
                setPadding(dp(14), dp(11), dp(14), dp(11));
                if (Build.VERSION.SDK_INT >= 21) {
                    setElevation(dp(10));
                }

                iconBadge = new FrameLayout(ctx);
                iconView = new ImageView(ctx);
                iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                iconBadge.addView(iconView, LayoutHelper.createFrame(18, 18, Gravity.CENTER));
                addView(iconBadge, LayoutHelper.createLinear(34, 34, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                LinearLayout centerCol = new LinearLayout(ctx);
                centerCol.setOrientation(VERTICAL);
                addView(centerCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                if (isProgress) {
                    LinearLayout topLine = new LinearLayout(ctx);
                    topLine.setOrientation(HORIZONTAL);
                    topLine.setGravity(Gravity.CENTER_VERTICAL);

                    titleView = new TextView(ctx);
                    titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f);
                    titleView.setTypeface(AndroidUtilities.bold());
                    titleView.setMaxLines(1);
                    titleView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    topLine.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 8, 0));

                    metaView = new TextView(ctx);
                    metaView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f);
                    metaView.setMaxLines(1);
                    topLine.addView(metaView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
                    centerCol.addView(topLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    subtitleView = new TextView(ctx);
                    subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                    subtitleView.setMaxLines(1);
                    subtitleView.setEllipsize(TextUtils.TruncateAt.END);
                    subtitleView.setVisibility(GONE);
                    centerCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

                    progressBar = new ColgramProgressBarView(ctx);
                    centerCol.addView(progressBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 6, 0, 6, 0, 0));
                    ctaBtn = null;
                } else {
                    titleView = new TextView(ctx);
                    titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                    titleView.setTypeface(AndroidUtilities.bold());
                    titleView.setMaxLines(2);
                    titleView.setEllipsize(TextUtils.TruncateAt.END);
                    centerCol.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

                    subtitleView = new TextView(ctx);
                    subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                    subtitleView.setMaxLines(2);
                    subtitleView.setEllipsize(TextUtils.TruncateAt.END);
                    centerCol.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

                    metaView = null;
                    progressBar = null;

                    ctaBtn = new TextView(ctx);
                    ctaBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
                    ctaBtn.setTypeface(AndroidUtilities.bold());
                    ctaBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
                    ctaBtn.setSingleLine(true);
                    ctaBtn.setVisibility(GONE);
                    addView(ctaBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                            Gravity.CENTER_VERTICAL, 8, 0, 0, 0));
                }

                closeBtn = new ImageView(ctx);
                closeBtn.setImageResource(R.drawable.msg_close);
                closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                closeBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
                closeBtn.setOnClickListener(v -> {
                    if (onClose != null) onClose.run();
                });
                addView(closeBtn, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL, 8, 0, 0, 0));
            }

            private void applySurface(ColgramAeroStyler.Palette pal, int accent, int iconRes) {
                int tgUndo = Theme.getColor(Theme.key_undo_background);
                int surface = (tgUndo != 0) ? withAlpha(tgUndo, 0xF5) : withAlpha(pal.cardElevated, 0xF5);
                boolean darkSurface = ColgramThemePolicy.isDarkColor(surface);
                int inkPrimary = ColgramThemePolicy.ensureReadableOnSurface(
                        Theme.getColor(Theme.key_undo_infoColor), surface, 0xFFFFFFFF, 0xFF111820, 7.0);
                int inkSecondary = darkSurface ? 0xFFB8C4D0 : 0xFF5A6875;
                int readableAccent = ColgramMenuChrome.resolveReadableAccent(accent, surface, 4.0);
                setBackground(makeRoundedBg(surface, 14f, darkSurface ? 0x16FFFFFF : 0x12000000, 0.5f));
                iconBadge.setBackground(makeRoundedBg(withAlpha(readableAccent, 0x24), 10f, 0, 0f));
                if (iconRes != 0) {
                    iconView.setImageResource(iconRes);
                }
                iconView.setColorFilter(readableAccent, PorterDuff.Mode.SRC_IN);
                titleView.setTextColor(inkPrimary);
                subtitleView.setTextColor(inkSecondary);
                if (metaView != null) {
                    metaView.setTextColor(inkSecondary);
                }
                closeBtn.setBackground(Theme.createSelectorDrawable(
                        darkSurface ? 0x22FFFFFF : 0x14000000, Theme.RIPPLE_MASK_CIRCLE_20DP));
                closeBtn.setColorFilter(inkSecondary, PorterDuff.Mode.SRC_IN);
            }

            void bindBanner(ColgramAeroStyler.Palette pal, int iconRes, int accent,
                            String title, String subtitle, String actionLabel, Runnable onAction) {
                applySurface(pal, accent, iconRes);
                titleView.setText(title == null ? "" : title);
                if (TextUtils.isEmpty(subtitle)) {
                    subtitleView.setVisibility(GONE);
                } else {
                    subtitleView.setText(subtitle);
                    subtitleView.setVisibility(VISIBLE);
                }
                if (ctaBtn != null) {
                    if (!TextUtils.isEmpty(actionLabel) && onAction != null) {
                        ctaBtn.setText(actionLabel);
                        ctaBtn.setTextColor(accent);
                        ColgramMenuChrome.attachTactileFeedback(ctaBtn, PILL_RADIUS_DP,
                                withAlpha(accent, 0x1E), withAlpha(accent, 0x44), withAlpha(accent, 0x30));
                        ctaBtn.setOnClickListener(v -> {
                            onAction.run();
                            if (onClose != null) onClose.run();
                        });
                        ctaBtn.setVisibility(VISIBLE);
                        closeBtn.setVisibility(GONE);
                    } else {
                        ctaBtn.setVisibility(GONE);
                        closeBtn.setVisibility(VISIBLE);
                    }
                }
            }

            void bindProgress(ColgramAeroStyler.Palette pal, int iconRes, int accent,
                              CharSequence title, CharSequence meta) {
                applySurface(pal, accent, iconRes);
                titleView.setText(title == null ? "" : title);
                if (metaView != null) {
                    metaView.setText(meta == null ? "" : meta);
                }
                if (progressBar != null) {
                    progressBar.setAccentColor(accent, withAlpha(pal.textPrimary, pal.dark ? 0x1A : 0x12));
                    progressBar.setIndeterminate(true);
                }
            }

            void updateProgress(long copied, long total, CharSequence titleOrNull) {
                if (titleOrNull != null) {
                    titleView.setText(titleOrNull);
                }
                if (metaView != null) {
                    metaView.setText(formatProgressMetaRu(copied, total));
                }
                if (progressBar != null) {
                    if (total > 0L) {
                        float frac = Math.max(0f, Math.min(1f, (float) copied / (float) total));
                        progressBar.setProgressFraction(frac, true);
                    } else {
                        progressBar.setIndeterminate(true);
                    }
                }
            }

            void setProgressIndeterminate(CharSequence meta) {
                if (metaView != null && meta != null) {
                    metaView.setText(meta);
                }
                if (progressBar != null) {
                    progressBar.setIndeterminate(true);
                }
            }

            void showCompleted(ColgramAeroStyler.Palette pal, CharSequence doneTitle, CharSequence doneSub) {
                boolean ru = isRu();
                String doneLabel = ru ? "Готово" : "Done";
                applySurface(pal, pal.semanticEmerald, R.drawable.msg_check_s);
                titleView.setText(TextUtils.isEmpty(doneTitle) ? doneLabel : doneTitle);
                if (!TextUtils.isEmpty(doneSub)) {
                    subtitleView.setText(doneSub);
                    subtitleView.setVisibility(VISIBLE);
                }
                if (metaView != null) {
                    metaView.setText(doneLabel);
                    metaView.setTextColor(pal.semanticEmerald);
                }
                if (progressBar != null) {
                    progressBar.setAccentColor(pal.semanticEmerald, withAlpha(pal.semanticEmerald, 0x22));
                    progressBar.setProgressFraction(1f, true);
                }
                closeBtn.setVisibility(GONE);
            }

            void showFailed(ColgramAeroStyler.Palette pal, CharSequence errTitle, CharSequence errSub) {
                applySurface(pal, pal.semanticCrimson, R.drawable.msg_info);
                titleView.setText(TextUtils.isEmpty(errTitle) ? (isRu() ? "Ошибка" : "Error") : errTitle);
                if (!TextUtils.isEmpty(errSub)) {
                    subtitleView.setText(errSub);
                    subtitleView.setVisibility(VISIBLE);
                }
                if (metaView != null) {
                    metaView.setText("");
                }
                if (progressBar != null) {
                    progressBar.stopAnimations();
                    progressBar.setVisibility(GONE);
                }
                closeBtn.setVisibility(VISIBLE);
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    swiping = false;
                } else if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    if (Math.abs(ev.getRawX() - downX) > dp(10) || Math.abs(ev.getRawY() - downY) > dp(12)) {
                        swiping = true;
                        return true;
                    }
                }
                return super.onInterceptTouchEvent(ev);
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = ev.getRawX();
                    downY = ev.getRawY();
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    float dx = ev.getRawX() - downX;
                    float dy = ev.getRawY() - downY;
                    if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(10)) {
                        swiping = true;
                    }
                    if (swiping) {
                        if (Math.abs(dy) > Math.abs(dx)) {
                            float clampedY = topOverlay ? Math.min(0f, dy) : Math.max(0f, dy);
                            setTranslationX(0f);
                            setTranslationY(clampedY);
                            setAlpha(Math.max(0.25f, 1f - Math.abs(clampedY) / (float) Math.max(1, getHeight() * 2)));
                        } else {
                            setTranslationY(0f);
                            setTranslationX(dx);
                            setAlpha(Math.max(0.25f, 1f - Math.abs(dx) / (float) Math.max(1, getWidth())));
                        }
                    }
                    return true;
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    float dx = ev.getRawX() - downX;
                    float dy = ev.getRawY() - downY;
                    boolean horizDismiss = Math.abs(dx) >= Math.abs(dy) && Math.abs(dx) > dp(topOverlay ? 72 : 56);
                    boolean vertDismiss = Math.abs(dy) > Math.abs(dx) && ((topOverlay && dy < -dp(32)) || (!topOverlay && dy > dp(32)));
                    if (swiping && (horizDismiss || vertDismiss)) {
                        if (onClose != null) {
                            onClose.run();
                        }
                    } else if (swiping) {
                        animate().translationX(0f).translationY(0f).alpha(1f)
                                .setDuration(220L)
                                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                                .start();
                    }
                    swiping = false;
                    return true;
                }
                return super.onTouchEvent(ev);
            }

            @Override
            protected void onDetachedFromWindow() {
                cancelEnterSprings();
                super.onDetachedFromWindow();
                animate().setListener(null).cancel();
                if (progressBar != null) {
                    progressBar.stopAnimations();
                }
                ColgramHudManager mgr = ColgramHudManager.getInstance();
                if (mgr.activeBanner == this) mgr.activeBanner = null;
                if (mgr.activeProgress == this) mgr.activeProgress = null;
            }
        }
    }

    /**
     * Animated BypassShieldPulseView micro-scene: concentric radar/shield pulse rings
     * synchronized to live Colgram bypass state (Emerald connected / Amber connecting / Crimson idle).
     * Strictly gated by Motion/PowerSave and cleanly stopped on detach or visibility loss (0% idle drain).
     */
    public static final class BypassShieldPulseView extends View {
        public static final int STATE_CONNECTED = 0;
        public static final int STATE_CONNECTING = 1;
        public static final int STATE_IDLE = 2;

        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint coreFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint coreRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shieldFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shieldPath = new Path();
        private final Path checkPath = new Path();

        private int state = STATE_IDLE;
        private int stateColor = ColgramMenuChrome.COLOR_CRIMSON;
        private float pulsePhase = 0f;
        private ValueAnimator pulseAnim;
        private int cachedW = -1;
        private int cachedH = -1;

        public BypassShieldPulseView(@NonNull Context context) {
            super(context);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(dp(1.5f));
            coreFillPaint.setStyle(Paint.Style.FILL);
            coreRimPaint.setStyle(Paint.Style.STROKE);
            coreRimPaint.setStrokeWidth(dp(1.1f));
            shieldFillPaint.setStyle(Paint.Style.FILL);
            glyphPaint.setStyle(Paint.Style.STROKE);
            glyphPaint.setStrokeCap(Paint.Cap.ROUND);
            glyphPaint.setStrokeJoin(Paint.Join.ROUND);
            glyphPaint.setStrokeWidth(dp(1.7f));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        public void setState(int newState, int color) {
            int resolvedColor = color != 0 ? color : (newState == STATE_CONNECTED
                    ? ColgramMenuChrome.COLOR_EMERALD
                    : (newState == STATE_CONNECTING ? ColgramMenuChrome.COLOR_AMBER : ColgramMenuChrome.COLOR_CRIMSON));
            boolean stateChanged = (this.state != newState);
            this.state = newState;
            this.stateColor = resolvedColor;
            if (stateChanged && pulseAnim != null) {
                stopAnimations();
            }
            syncAnim();
            invalidate();
        }

        public int getState() {
            return state;
        }

        private long lastPulseFrameMs;

        private int lastAnimatedState = -1;

        private boolean canAnimate() {
            Context ctx = getContext();
            return isAttachedToWindow()
                    && getVisibility() == VISIBLE
                    && getWindowVisibility() == VISIBLE
                    && !ApplicationLoader.mainInterfacePaused
                    && org.colgram.core.ColgramOptimizer.snapshotMotionState(ctx)
                    && ColgramMenuChrome.Motion.isMotionAllowed(ctx);
        }

        private void syncAnim() {
            boolean stateChanged = (lastAnimatedState != state);
            lastAnimatedState = state;
            if (!canAnimate()) {
                stopAnimations();
                return;
            }
            if (state == STATE_CONNECTING) {
                if (pulseAnim == null || pulseAnim.getRepeatCount() != ValueAnimator.INFINITE) {
                    stopAnimations();
                    lastPulseFrameMs = 0L;
                    pulseAnim = ValueAnimator.ofFloat(0f, 1f);
                    pulseAnim.setDuration(1350L);
                    pulseAnim.setRepeatCount(ValueAnimator.INFINITE);
                    pulseAnim.setInterpolator(new LinearInterpolator());
                    pulseAnim.addUpdateListener(a -> {
                        if (!canAnimate()) {
                            stopAnimations();
                            return;
                        }
                        long stepMs = Math.max(24L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(getContext()));
                        long nowMs = android.os.SystemClock.uptimeMillis();
                        if (nowMs - lastPulseFrameMs < stepMs) {
                            return;
                        }
                        lastPulseFrameMs = nowMs;
                        pulsePhase = (float) a.getAnimatedValue();
                        invalidate();
                    });
                    pulseAnim.start();
                }
            } else if (stateChanged) {
                // Single one-shot transition pulse on steady STATE_CONNECTED / STATE_IDLE (0 idle burn).
                stopAnimations();
                lastPulseFrameMs = 0L;
                pulseAnim = ValueAnimator.ofFloat(0f, 1f);
                pulseAnim.setDuration(750L);
                pulseAnim.setInterpolator(new LinearInterpolator());
                pulseAnim.addUpdateListener(a -> {
                    if (!canAnimate()) {
                        stopAnimations();
                        return;
                    }
                    long stepMs = Math.max(24L, org.colgram.core.ColgramOptimizer.cachedUiMotionFrameIntervalMs(getContext()));
                    long nowMs = android.os.SystemClock.uptimeMillis();
                    if (nowMs - lastPulseFrameMs < stepMs) {
                        return;
                    }
                    lastPulseFrameMs = nowMs;
                    pulsePhase = (float) a.getAnimatedValue();
                    invalidate();
                });
                pulseAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(android.animation.Animator animation) {
                        if (pulseAnim == animation) {
                            ValueAnimator a = pulseAnim;
                            pulseAnim = null;
                            if (a != null) {
                                a.removeAllUpdateListeners();
                                a.removeAllListeners();
                            }
                        }
                        pulsePhase = 0f;
                        invalidate();
                    }

                    @Override
                    public void onAnimationCancel(android.animation.Animator animation) {
                        if (pulseAnim == animation) {
                            ValueAnimator a = pulseAnim;
                            pulseAnim = null;
                            if (a != null) {
                                a.removeAllUpdateListeners();
                                a.removeAllListeners();
                            }
                        }
                    }
                });
                pulseAnim.start();
            } else if (pulseAnim != null && pulseAnim.getRepeatCount() == ValueAnimator.INFINITE) {
                stopAnimations();
            }
        }

        public void stopAnimations() {
            if (pulseAnim != null) {
                ValueAnimator a = pulseAnim;
                pulseAnim = null;
                a.removeAllUpdateListeners();
                a.removeAllListeners();
                a.cancel();
            }
            pulsePhase = 0f;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncAnim();
        }

        @Override
        protected void onDetachedFromWindow() {
            stopAnimations();
            super.onDetachedFromWindow();
        }

        @Override
        protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            if (visibility == VISIBLE) {
                syncAnim();
            } else {
                stopAnimations();
            }
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) {
                syncAnim();
            } else {
                stopAnimations();
            }
        }

        private void ensureShieldGeometry(int w, int h) {
            if (cachedW == w && cachedH == h) return;
            cachedW = w;
            cachedH = h;
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float s = Math.min(w, h) * 0.24f;
            shieldPath.reset();
            shieldPath.moveTo(cx, cy - s * 1.12f);
            shieldPath.lineTo(cx + s * 0.96f, cy - s * 0.68f);
            shieldPath.lineTo(cx + s * 0.96f, cy + s * 0.08f);
            shieldPath.cubicTo(cx + s * 0.92f, cy + s * 0.72f, cx + s * 0.38f, cy + s * 1.04f, cx, cy + s * 1.22f);
            shieldPath.cubicTo(cx - s * 0.38f, cy + s * 1.04f, cx - s * 0.92f, cy + s * 0.72f, cx - s * 0.96f, cy + s * 0.08f);
            shieldPath.lineTo(cx - s * 0.96f, cy - s * 0.68f);
            shieldPath.close();

            checkPath.reset();
            checkPath.moveTo(cx - s * 0.42f, cy + s * 0.04f);
            checkPath.lineTo(cx - s * 0.10f, cy + s * 0.36f);
            checkPath.lineTo(cx + s * 0.46f, cy - s * 0.28f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            ensureShieldGeometry(w, h);

            boolean dark = Theme.isCurrentThemeDark();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float maxR = Math.min(w, h) * 0.47f;
            float coreR = maxR * 0.60f;

            // Concentric radar / shield pulse rings
            if (pulseAnim != null) {
                for (int i = 0; i < 2; i++) {
                    float p = (pulsePhase + i * 0.5f) % 1f;
                    float r = coreR + (maxR - coreR) * p;
                    float fade = 1f - p;
                    int alpha = Math.round(fade * fade * (dark ? 155f : 120f));
                    if (alpha > 2) {
                        ringPaint.setColor(withAlpha(stateColor, alpha));
                        canvas.drawCircle(cx, cy, r, ringPaint);
                    }
                }
            } else {
                ringPaint.setColor(withAlpha(stateColor, dark ? 0x44 : 0x30));
                canvas.drawCircle(cx, cy, coreR + (maxR - coreR) * 0.45f, ringPaint);
            }

            // Soft circular aura core + rim
            coreFillPaint.setColor(withAlpha(stateColor, dark ? 0x34 : 0x20));
            canvas.drawCircle(cx, cy, coreR, coreFillPaint);
            coreRimPaint.setColor(withAlpha(stateColor, dark ? 0x88 : 0x62));
            canvas.drawCircle(cx, cy, coreR, coreRimPaint);

            // Crisp central shield emblem
            shieldFillPaint.setColor(stateColor);
            canvas.drawPath(shieldPath, shieldFillPaint);

            int ink = ColgramThemePolicy.contrastInkOn(stateColor);
            glyphPaint.setColor(ink);
            if (state == STATE_CONNECTED) {
                canvas.drawPath(checkPath, glyphPaint);
            } else if (state == STATE_CONNECTING) {
                float dotY = cy + dp(0.4f);
                float span = dp(3.1f);
                float wave = (float) Math.sin(pulsePhase * Math.PI * 2.0);
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx - span, dotY - Math.max(0f, wave) * dp(1.2f), dp(1.1f), glyphPaint);
                canvas.drawCircle(cx, dotY - Math.max(0f, -wave) * dp(1.2f), dp(1.1f), glyphPaint);
                canvas.drawCircle(cx + span, dotY - Math.max(0f, wave) * dp(1.2f), dp(1.1f), glyphPaint);
                glyphPaint.setStyle(Paint.Style.STROKE);
            } else {
                canvas.drawLine(cx, cy - dp(2.6f), cx, cy + dp(1.0f), glyphPaint);
                glyphPaint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy + dp(3.1f), dp(1.05f), glyphPaint);
                glyphPaint.setStyle(Paint.Style.STROKE);
            }
        }
    }

    /**
     * LiveTelemetryCardView — compact 120fps telemetry card mounted in Colgram Settings and ProxyList.
     *
     * Strictly uses Track 1 public static snapshots (no blocking I/O on main thread,
     * no infinite idle animators; auto-refresh runs ONLY while attached & visible).
     */
    public static final class LiveTelemetryCardView extends FrameLayout {
        private static final long REFRESH_INTERVAL_MS = 5000L;
        private static final long REFRESH_INTERVAL_THROTTLED_MS = 10000L;

        private final LinearLayout card;
        private final BypassShieldPulseView shieldPulseView;
        private final TextView titleView;
        private final TextView modePill;
        private final TextView chipRtt;
        private final TextView chipSni;
        private final TextView chipSessions;
        private final TextView lineStealth;
        private final TextView lineBridge;
        private final Handler refreshHandler = new Handler(Looper.getMainLooper());
        private boolean externalDriven;
        private int lastPillColor = 0;
        private int lastPillBgAlpha = -1;
        private String lastPillText;
        private String lastRttText;
        private String lastSniText;
        private String lastSessionsText;
        private String lastStealthText;
        private String lastBridgeText;
        private long getRefreshIntervalMs() {
            Context c = getContext();
            if (c != null && !org.colgram.core.ColgramOptimizer.snapshotMotionState(c)) {
                return REFRESH_INTERVAL_THROTTLED_MS;
            }
            return REFRESH_INTERVAL_MS;
        }
        private final Runnable refreshTick = new Runnable() {
            @Override
            public void run() {
                if (!isVisibleOnScreen()) {
                    return;
                }
                refreshTelemetry();
                if (isVisibleOnScreen()) {
                    refreshHandler.postDelayed(this, getRefreshIntervalMs());
                }
            }
        };

        public LiveTelemetryCardView(@NonNull Context context) {
            super(context);
            setTag(org.telegram.ui.Components.RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
            ));
            setPadding(dp(12), dp(6), dp(12), dp(8));

            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();

            card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(14), dp(12), dp(14), dp(12));
            addView(card, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            LinearLayout header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 10));

            shieldPulseView = new BypassShieldPulseView(context);
            header.addView(shieldPulseView, LayoutHelper.createLinear(40, 40,
                    Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

            titleView = new TextView(context);
            titleView.setText(isRu() ? "Универсальный обход Colgram" : "Colgram Universal Bypass");
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            titleView.setTypeface(AndroidUtilities.bold());
            header.addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

            modePill = makePillChip(context, isRu() ? "АКТИВЕН" : "ACTIVE", withAlpha(pal.semanticEmerald, 0x22),
                    pal.semanticEmerald, withAlpha(pal.semanticEmerald, 0x44));
            header.addView(modePill, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL, 8, 0, 0, 0));

            HorizontalScrollView chipsScroll = new HorizontalScrollView(context);
            chipsScroll.setHorizontalScrollBarEnabled(false);
            chipsScroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
            chipsScroll.setClipToPadding(false);
            LinearLayout chipsRow = new LinearLayout(context);
            chipsRow.setOrientation(LinearLayout.HORIZONTAL);
            chipsRow.setGravity(Gravity.CENTER_VERTICAL);
            chipsScroll.addView(chipsRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            card.addView(chipsScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

            chipRtt = makePillChip(context, "RTT —", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
            chipSni = makePillChip(context, "SNI —", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
            chipSessions = makePillChip(context, isRu() ? "Сессии 0" : "Sessions 0", pal.chipSurface, pal.textPrimary, pal.borderSubtle);
            chipsRow.addView(chipRtt, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            chipsRow.addView(chipSni, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 0, 6, 0));
            chipsRow.addView(chipSessions, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));

            lineStealth = new TextView(context);
            lineStealth.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            lineStealth.setMaxLines(2);
            lineStealth.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(lineStealth, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 3));

            lineBridge = new TextView(context);
            lineBridge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            lineBridge.setMaxLines(2);
            lineBridge.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(lineBridge, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            card.setOnClickListener(v -> {
                refreshTelemetry();
                showNotice(getContext(), R.drawable.msg_speed_fast, isRu() ? "Телеметрия обновлена" : "Telemetry refreshed", false);
            });

            bindTheme();
            refreshTelemetry();
        }

        public void bindTheme() {
            setBackgroundColor(android.graphics.Color.TRANSPARENT);
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            int surfaceCol = Theme.getColor(Theme.key_windowBackgroundWhite);
            if ((surfaceCol >>> 24) < 0xE0) {
                surfaceCol = pal.cardSurface;
            }
            int subtleRim = pal.dark ? 0x14FFFFFF : 0x0A000000;
            ColgramMenuChrome.attachTactileFeedback(card, CARD_RADIUS_DP, surfaceCol, subtleRim,
                    withAlpha(pal.accentPrimary, pal.dark ? 0x20 : 0x12));
            shieldPulseView.invalidate();
            titleView.setTextColor(pal.textPrimary);
            lineStealth.setTextColor(pal.textSecondary);
            lineBridge.setTextColor(pal.textSecondary);
            chipRtt.setBackground(makeRoundedBg(pal.chipSurface, 9.5f, 0, 0f));
            chipSni.setBackground(makeRoundedBg(pal.chipSurface, 9.5f, 0, 0f));
            chipSessions.setBackground(makeRoundedBg(pal.chipSurface, 9.5f, 0, 0f));
            chipRtt.setTextColor(pal.textPrimary);
            chipSni.setTextColor(pal.textPrimary);
            chipSessions.setTextColor(pal.textPrimary);
        }

        public void refreshTelemetry() {
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            String modeLabel = "DPI";
            int activeSessions = 0;
            boolean bound = false;
            int port = 0;
            String upstream = "";
            try {
                modeLabel = ColgramDpiBypass.getLiveModeLabel();
                activeSessions = ColgramDpiBypass.getActiveSessionCount();
                bound = ColgramDpiBypass.isBound();
                port = ColgramDpiBypass.activePort();
                upstream = ColgramDpiBypass.upstreamStatus();
            } catch (Throwable ignored) {
            }

            String stealthSummary = "Stealth v6";
            int sniCount = 0;
            try {
                stealthSummary = ColgramPolymorphicStealth.getStealthStatsSummary();
                sniCount = ColgramPolymorphicStealth.getBenignSniCount();
            } catch (Throwable ignored) {
            }

            boolean v2Active = false;
            try {
                v2Active = ColgramDpiBypass.isNetPulseV2Active();
            } catch (Throwable ignored) {
            }

            String wsSummary = isRu() ? "Универсальный обход" : "Universal bypass";
            int rttMs = -1;
            int prewarmed = 0;
            String v2RxSuffix = "";
            if (v2Active) {
                try {
                    wsSummary = org.colgram.core.net.MasqueH2Engine.unifiedUserStatus();
                    long v2Rtt = org.colgram.core.net.MasqueH2Engine.getLastRttMs();
                    if (v2Rtt > 0L) {
                        rttMs = (int) Math.min(Integer.MAX_VALUE, v2Rtt);
                    }
                    long rxAgeMs = org.colgram.core.net.MasqueH2Engine.getLastFlowRxAgeMs();
                    if (rxAgeMs >= 0L) {
                        v2RxSuffix = " · RX " + (rxAgeMs / 1_000L) + (isRu() ? "с" : "s");
                    } else if (org.colgram.core.net.MasqueH2Engine.isPersistentFailure()) {
                        v2RxSuffix = isRu() ? " · сбой WARP" : " · WARP err";
                    }
                } catch (Throwable ignored) {
                }
            } else {
                try {
                    wsSummary = ColgramTelegramWsBridge.getLiveTelemetrySummary();
                    rttMs = ColgramTelegramWsBridge.getLastHandshakeRttMs();
                    prewarmed = ColgramTelegramWsBridge.getPrewarmedTotalCount();
                } catch (Throwable ignored) {
                }
            }

            boolean sysWideActive = false;
            boolean externalVpn = false;
            boolean warpActive = false;
            boolean userProxyActive = false;
            boolean localRouteDetached = false;
            try {
                Context ctx = getContext();
                sysWideActive = ctx != null && org.colgram.core.ColgramCallSocksTunnel.isSystemDpiStartingOrRunning(ctx);
                externalVpn = ctx != null && org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(ctx);
                warpActive = ColgramConfig.isWarpEnabled() && org.colgram.core.ColgramWarpTunnel.isConnected();
                org.colgram.core.ColgramProxyManager.ProxyItem route =
                        org.colgram.core.ColgramProxyManager.getCurrentActiveProxy();
                localRouteDetached = route == null;
                userProxyActive = ctx != null
                        && org.colgram.core.ColgramProxyManager.isProxyEnabled(ctx)
                        && route != null && !route.isLocalDpi();
            } catch (Throwable ignored) {
            }

            String unifiedStatus = ColgramDpiBypass.unifiedUserStatus(
                    sysWideActive, externalVpn, warpActive, userProxyActive);
            if (v2Active && "ПОДКЛЮЧЕНИЕ".equals(unifiedStatus)) {
                try {
                    if (org.colgram.core.net.MasqueH2Engine.isHealthyForUserUi()) {
                        unifiedStatus = "АКТИВЕН";
                    }
                } catch (Throwable ignored) {
                }
            }
            boolean connected = "WARP".equals(unifiedStatus)
                    || "АКТИВЕН".equals(unifiedStatus)
                    || "ВСЕ ПРИЛОЖЕНИЯ".equals(unifiedStatus)
                    || "VPN".equals(unifiedStatus)
                    || "ПРОКСИ".equals(unifiedStatus);
            int shieldState = connected
                    ? BypassShieldPulseView.STATE_CONNECTED
                    : (bound ? BypassShieldPulseView.STATE_CONNECTING : BypassShieldPulseView.STATE_IDLE);
            int pillColor = connected
                    ? pal.semanticEmerald
                    : (bound ? pal.semanticAmber : pal.semanticCrimson);
            shieldPulseView.setState(shieldState, pillColor);
            String pillText = !TextUtils.isEmpty(unifiedStatus)
                    ? unifiedStatus
                    : (TextUtils.isEmpty(modeLabel) ? (bound ? "АКТИВЕН" : "ПОДКЛЮЧЕНИЕ") : modeLabel);
            if (!TextUtils.equals(pillText, lastPillText)) {
                lastPillText = pillText;
                modePill.setText(pillText);
            }
            int pillBgAlpha = pal.dark ? 0x26 : 0x16;
            if (pillColor != lastPillColor || pillBgAlpha != lastPillBgAlpha) {
                lastPillColor = pillColor;
                lastPillBgAlpha = pillBgAlpha;
                modePill.setTextColor(pillColor);
                modePill.setBackground(makeRoundedBg(withAlpha(pillColor, pillBgAlpha),
                        PILL_RADIUS_DP, 0, 0f));
            }

            String rttText = rttMs >= 0 ? ("RTT " + rttMs + (isRu() ? "мс" : "ms")) : "RTT —";
            if (!TextUtils.equals(rttText, lastRttText)) {
                lastRttText = rttText;
                chipRtt.setText(rttText);
            }
            String sniText = "SNI " + sniCount;
            if (!TextUtils.equals(sniText, lastSniText)) {
                lastSniText = sniText;
                chipSni.setText(sniText);
            }
            String sessionsText = (isRu() ? "Конн " : "Conn ") + activeSessions + (prewarmed > 0 ? ("+" + prewarmed) : "");
            if (!TextUtils.equals(sessionsText, lastSessionsText)) {
                lastSessionsText = sessionsText;
                chipSessions.setText(sessionsText);
            }

            String flags = (ColgramConfig.isDohEnabled() ? "DoH" : "DNS")
                    + " · " + (warpActive ? "WARP" : (sysWideActive ? (isRu() ? "Все приложения" : "All apps") : "Telegram"))
                    + (ColgramConfig.isAntiDeleteEnabled() ? " · AntiDel" : "");
            String stealthText = stealthSummary + " · " + flags;
            if (!TextUtils.equals(stealthText, lastStealthText)) {
                lastStealthText = stealthText;
                lineStealth.setText(stealthText);
            }

            String plainRoute;
            if (warpActive) {
                plainRoute = isRu() ? "Cloudflare WARP · шифрование трафика" : "Cloudflare WARP · encrypted traffic";
            } else if (externalVpn) {
                plainRoute = isRu() ? "Внешний VPN · трафик через туннель" : "External VPN · tunneled traffic";
            } else if (userProxyActive) {
                plainRoute = isRu() ? "Пользовательский прокси активен" : "Custom proxy active";
            } else if (sysWideActive) {
                plainRoute = isRu() ? "Все приложения · локальный фильтр" : "All apps · local filter";
            } else if (v2Active && "АКТИВЕН".equals(unifiedStatus)) {
                plainRoute = (!TextUtils.isEmpty(wsSummary) ? wsSummary : "WARP MASQUE H2") + v2RxSuffix;
            } else if (v2Active) {
                plainRoute = (!TextUtils.isEmpty(wsSummary)
                        ? wsSummary
                        : (isRu() ? "Подключение к WARP MASQUE…" : "Connecting to WARP MASQUE…")) + v2RxSuffix;
            } else if ("АКТИВЕН".equals(unifiedStatus)) {
                plainRoute = isRu() ? "Универсальный обход работает" : "Universal bypass active";
            } else if (!bound) {
                plainRoute = isRu() ? "Запуск локального транспорта…" : "Starting local transport…";
            } else if (!TextUtils.isEmpty(modeLabel) && "OFF".equalsIgnoreCase(modeLabel)) {
                plainRoute = !TextUtils.isEmpty(upstream) ? upstream : wsSummary;
            } else {
                plainRoute = isRu() ? "Подключение к Telegram…" : "Connecting to Telegram…";
            }
            String bridgeText = plainRoute
                    + (bound && port > 0 && !externalVpn && !localRouteDetached ? (" · 127.0.0.1:" + port) : "");
            if (!TextUtils.equals(bridgeText, lastBridgeText)) {
                lastBridgeText = bridgeText;
                lineBridge.setText(bridgeText);
            }
        }

        /** When true, the host screen owns the refresh cadence and invokes {@link #refreshTelemetry()} directly. */
        public void setExternalDriven(boolean external) {
            if (externalDriven == external) return;
            externalDriven = external;
            syncPolling();
        }

        private boolean isVisibleOnScreen() {
            return isAttachedToWindow()
                    && getWindowVisibility() == VISIBLE
                    && getVisibility() == VISIBLE
                    && !ApplicationLoader.mainInterfacePaused
                    && org.colgram.core.ColgramOptimizer.snapshotMotionState(getContext());
        }

        private void syncPolling() {
            refreshHandler.removeCallbacks(refreshTick);
            if (externalDriven) {
                if (isVisibleOnScreen()) {
                    refreshTelemetry();
                }
                return;
            }
            if (isVisibleOnScreen()) {
                refreshTelemetry();
                refreshHandler.postDelayed(refreshTick, getRefreshIntervalMs());
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncPolling();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            refreshHandler.removeCallbacks(refreshTick);
            shieldPulseView.stopAnimations();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            syncPolling();
        }

        @Override
        protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            syncPolling();
        }
    }

    /**
     * Reusable contextual Professor Koliti tip banner with tactile accent CTA opening an interactive guide.
     * Clean native Telegram 12.x card chrome — zero AI-slop hexes, zero emoji spam, theme-coherent across
     * Day / Night / Cyber / Custom accents.
     */
    public static LinearLayout createKolitiTipBanner(Context ctx, String tipText, Runnable onOpenGuide) {
        return createKolitiTipBanner(ctx, null,
                isRu() ? "Подсказка Колити" : "Koliti Tip",
                tipText,
                isRu() ? "Показать" : "Show guide",
                0,
                onOpenGuide);
    }

    public static LinearLayout createKolitiTipBanner(Context ctx, Theme.ResourcesProvider rp,
                                                     String title, String tipText, String ctaLabel,
                                                     int accentColor, Runnable onOpenGuide) {
        ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve(rp);
        int surface = Theme.getColor(Theme.key_windowBackgroundWhite, rp);
        if ((surface >>> 24) < 0xE0) {
            surface = pal.cardSurface;
        }
        int effAccent = accentColor != 0 ? accentColor : pal.accentPrimary;
        int readableAccent = ColgramMenuChrome.resolveReadableAccent(effAccent, surface, 4.5);

        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        int subtleRim = withAlpha(effAccent, pal.dark ? 0x3A : 0x24);
        card.setBackground(makeRoundedBg(surface, CARD_RADIUS_DP, subtleRim, 0.85f));

        FrameLayout avatarRing = new FrameLayout(ctx);
        avatarRing.setPadding(dp(1.5f), dp(1.5f), dp(1.5f), dp(1.5f));
        avatarRing.setBackground(makeRoundedBg(
                pal.chipSurface,
                PILL_RADIUS_DP,
                withAlpha(effAccent, pal.dark ? 0x6A : 0x4A),
                1.0f));
        ImageView avatarIv = new ImageView(ctx);
        avatarIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarIv.setColorFilter(null);
        ColgramAeroStyler.applyKolitiAvatar(avatarIv);
        avatarRing.addView(avatarIv, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        card.addView(avatarRing, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 10, 0));

        LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        card.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));

        TextView titleTv = new TextView(ctx);
        titleTv.setText(TextUtils.isEmpty(title)
                ? (org.colgram.core.ColgramBuildFlags.KOLITI_ENABLED
                        ? (isRu() ? "Подсказка Колити" : "Koliti Tip")
                        : (isRu() ? "Подсказка Colgram" : "Colgram Tip"))
                : title);
        titleTv.setTextColor(readableAccent);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        titleTv.setTypeface(AndroidUtilities.bold());
        titleTv.setMaxLines(1);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(titleTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        TextView tipTv = new TextView(ctx);
        tipTv.setText(tipText == null ? "" : tipText);
        tipTv.setTextColor(pal.textSecondary);
        tipTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.2f);
        tipTv.setLineSpacing(dp(1.5f), 1.0f);
        tipTv.setMaxLines(3);
        tipTv.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(tipTv, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        if (onOpenGuide != null) {
            TextView cta = new TextView(ctx);
            cta.setText(TextUtils.isEmpty(ctaLabel) ? (isRu() ? "Гайд" : "Guide") : ctaLabel);
            cta.setTextColor(readableAccent);
            cta.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.8f);
            cta.setTypeface(AndroidUtilities.bold());
            cta.setSingleLine(true);
            cta.setGravity(Gravity.CENTER);
            cta.setPadding(dp(10), dp(6), dp(10), dp(6));
            cta.setBackground(makeRoundedBg(withAlpha(effAccent, pal.dark ? 0x28 : 0x16), PILL_RADIUS_DP, 0, 0f));
            ColgramMenuChrome.Motion.attachPremiumRipple(cta, effAccent, PILL_RADIUS_DP);
            cta.setOnClickListener(v -> onOpenGuide.run());
            card.addView(cta, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));

            ColgramMenuChrome.Motion.attachPremiumRipple(card, effAccent, CARD_RADIUS_DP);
            card.setOnClickListener(v -> onOpenGuide.run());
        }
        return card;
    }

    /** Section-safe RecyclerListView cell hosting a live theme-aware contextual Koliti tip banner. */
    public static final class KolitiTipBannerCell extends FrameLayout {
        private final Theme.ResourcesProvider rp;
        private String lastTitle = "";
        private String lastTip = "";
        private String lastCta = "";
        private int lastAccent = 0;
        private Runnable lastAction;

        public KolitiTipBannerCell(@NonNull Context context) {
            this(context, null);
        }

        public KolitiTipBannerCell(@NonNull Context context, Theme.ResourcesProvider rp) {
            super(context);
            this.rp = rp;
            setTag(org.telegram.ui.Components.RecyclerListView.TAG_NOT_SECTION);
            setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
            ));
            setPadding(dp(12), dp(4), dp(12), dp(8));
        }

        public void bind(String title, String tipText, String ctaLabel, int accentColor, Runnable onOpenGuide) {
            this.lastTitle = title;
            this.lastTip = tipText;
            this.lastCta = ctaLabel;
            this.lastAccent = accentColor;
            this.lastAction = onOpenGuide;
            rebuild();
        }

        public void updateTheme() {
            if (!TextUtils.isEmpty(lastTip) || !TextUtils.isEmpty(lastTitle)) {
                rebuild();
            }
        }

        private void rebuild() {
            setBackgroundColor(android.graphics.Color.TRANSPARENT);
            removeAllViews();
            LinearLayout banner = createKolitiTipBanner(getContext(), rp, lastTitle, lastTip, lastCta, lastAccent, lastAction);
            addView(banner, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
    }
}
