# -*- coding: utf-8 -*-
"""
Colgram Track 3 Modular Patcher — Zero Text-Overlap UI, Floating HUD, and Client-Side Premium+.

Contract E entrypoint:
    apply(repo_path: str, patch_file_fn, eol_patch_fn, koliti_enabled: bool = True) -> None

Every transform is strictly 2-pass idempotent, CRLF/LF-preserving, and isolated from
Track 1 (`bypass_bg_patches.py`) and Track 2 (`spam_storage_patches.py`) patch anchors.
"""

import os
import re


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn, marker: str = "") -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    marker_hit = _tlm.is_marker_present(norm, marker)
    if marker_hit or _tlm.is_replacement_present(norm, new.replace("\r\n", "\n")):
        return
    matched = _tlm.find_matching_anchor(norm, old.replace("\r\n", "\n"), new.replace("\r\n", "\n"))
    if matched is not None:
        eol_patch_fn(path, matched[0], matched[1], label)
        return
    eol_patch_fn(path, old, new, label)


def _upgrade_or_patch(
    path: str,
    legacy_variants,
    raw_old: str,
    new: str,
    label: str,
    eol_patch_fn,
    marker: str = "",
) -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    new_n = new.replace("\r\n", "\n")
    marker_hit = _tlm.is_marker_present(norm, marker)
    if marker_hit or _tlm.is_replacement_present(norm, new_n):
        return
    for legacy in legacy_variants:
        if legacy:
            matched = _tlm.find_matching_anchor(norm, legacy.replace("\r\n", "\n"), new_n)
            if matched is not None:
                eol_patch_fn(path, matched[0], matched[1], label)
                return
    eol_patch_fn(path, raw_old, new, label)


def _patch_ui_cells_and_hud(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    ui = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")

    # 1. CheckBoxCell.java — hide empty valueTextView, prevent value/links overlap & fix multiline hit height
    checkbox_cell = os.path.join(ui, "Cells", "CheckBoxCell.java")
    _upgrade_or_patch(
        checkbox_cell,
        (
            (
                "        } else if (isMultiline) {\n"
                "            // colgram-checkbox-layout-v1\n"
                "            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
                "            int colgramMinH = dp(50) + (needDivider ? 1 : 0);\n"
                "            if (getMeasuredHeight() < colgramMinH) {\n"
                "                setMeasuredDimension(getMeasuredWidth(), colgramMinH);\n"
                "            }\n"
                "        } else {"
            ),
        ),
        (
            "        } else if (isMultiline) {\n"
            "            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
            "        } else {"
        ),
        (
            "        } else if (isMultiline) {\n"
            "            // colgram-checkbox-layout-v2\n"
            "            int w = MeasureSpec.getSize(widthMeasureSpec);\n"
            "            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
            "            if (valueTextView != null && valueTextView.getVisibility() == VISIBLE && textView != null && textView.getLayoutParams() instanceof MarginLayoutParams) {\n"
            "                int valW = valueTextView.getMeasuredWidth();\n"
            "                if (valW > 0) {\n"
            "                    MarginLayoutParams tlp = (MarginLayoutParams) textView.getLayoutParams();\n"
            "                    int maxTextW = Math.max(dp(80), w - getPaddingLeft() - getPaddingRight() - tlp.leftMargin - tlp.rightMargin - valW - dp(8));\n"
            "                    if (textView.getMeasuredWidth() > maxTextW) {\n"
            "                        textView.measure(MeasureSpec.makeMeasureSpec(maxTextW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
            "                        setMeasuredDimension(getMeasuredWidth(), Math.max(getMeasuredHeight(), textView.getMeasuredHeight() + (needDivider ? 1 : 0)));\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            int colgramMinH = dp(50) + (needDivider ? 1 : 0);\n"
            "            if (getMeasuredHeight() < colgramMinH) {\n"
            "                setMeasuredDimension(getMeasuredWidth(), colgramMinH);\n"
            "            }\n"
            "        } else {"
        ),
        "CheckBoxCell.java isMultiline min height and value overlap guard",
        eol_patch_fn,
        marker="// colgram-checkbox-layout-v2",
    )
    _eol_replace(
        checkbox_cell,
        (
            "        if (click1Container != null) {\n"
            "            MarginLayoutParams margin = (MarginLayoutParams) click1Container.getLayoutParams();\n"
            "            click1Container.measure(MeasureSpec.makeMeasureSpec(width - margin.leftMargin - margin.rightMargin, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(50), MeasureSpec.EXACTLY));\n"
            "        }\n"
            "        if (click2Container != null) {\n"
            "            click2Container.measure(MeasureSpec.makeMeasureSpec(dp(56), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(50), MeasureSpec.EXACTLY));\n"
            "        }"
        ),
        (
            "        int colgramClickH = Math.max(dp(50), getMeasuredHeight());\n"
            "        if (click1Container != null) {\n"
            "            MarginLayoutParams margin = (MarginLayoutParams) click1Container.getLayoutParams();\n"
            "            click1Container.measure(MeasureSpec.makeMeasureSpec(width - margin.leftMargin - margin.rightMargin, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(colgramClickH, MeasureSpec.EXACTLY));\n"
            "        }\n"
            "        if (click2Container != null) {\n"
            "            click2Container.measure(MeasureSpec.makeMeasureSpec(dp(56), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(colgramClickH, MeasureSpec.EXACTLY));\n"
            "        }"
        ),
        "CheckBoxCell.java click container dynamic height",
        eol_patch_fn,
    )
    _eol_replace(
        checkbox_cell,
        (
            "        valueTextView.setText(value);\n"
            "        needDivider = divider;"
        ),
        (
            "        valueTextView.setText(value);\n"
            "        valueTextView.setVisibility(android.text.TextUtils.isEmpty(value) ? GONE : VISIBLE);\n"
            "        needDivider = divider;"
        ),
        "CheckBoxCell.java hide empty valueTextView",
        eol_patch_fn,
    )
    _eol_replace(
        checkbox_cell,
        (
            "            if (currentType != TYPE_CHECK_BOX_URL) {\n"
            "//                layoutParams.height = LayoutParams.WRAP_CONTENT;\n"
            "//                layoutParams.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP;\n"
            "//                layoutParams.topMargin = dp(14);\n"
            "//                layoutParams.bottomMargin = dp(10);\n"
            "            }"
        ),
        (
            "            if (currentType != TYPE_CHECK_BOX_URL) {\n"
            "                layoutParams.height = LayoutParams.WRAP_CONTENT;\n"
            "                layoutParams.topMargin = 0;\n"
            "                layoutParams.bottomMargin = 0;\n"
            "                linksTextView.setPadding(0, dp(10), 0, dp(10));\n"
            "                textView.setLayoutParams(layoutParams);\n"
            "                requestLayout();\n"
            "            }"
        ),
        "CheckBoxCell.java setMultiline padding",
        eol_patch_fn,
    )

    # 2. TextSettingsCell.java — exact innerW math in release builds + requestLayout on text/icon change + RTL fix
    text_settings_cell = os.path.join(ui, "Cells", "TextSettingsCell.java")
    _eol_replace(
        text_settings_cell,
        "    private boolean betterLayout = BuildVars.DEBUG_PRIVATE_VERSION;",
        "    private boolean betterLayout = true;",
        "TextSettingsCell.java enable betterLayout in release",
        eol_patch_fn,
        marker="// colgram-textsettingscell-layout-v2",
    )
    _v1_tsc_measure = (
        "    @Override\n"
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        // colgram-textsettingscell-layout-v1\n"
        "        int totalW = MeasureSpec.getSize(widthMeasureSpec);\n"
        "        int cellH = AndroidUtilities.dp(50) + (needDivider ? 1 : 0);\n"
        "        setMeasuredDimension(totalW, cellH);\n\n"
        "        int leftMarginPx = AndroidUtilities.dp(imageView.getVisibility() == VISIBLE ? 58 : padding);\n"
        "        int rightMarginPx = AndroidUtilities.dp(Math.max(12, padding - 4));\n"
        "        int innerW = Math.max(0, totalW - getPaddingLeft() - getPaddingRight() - leftMarginPx - rightMarginPx);\n"
        "        if (valueImageView.getVisibility() == VISIBLE) {\n"
        "            valueImageView.measure(MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
        "        }\n"
        "        if (imageView.getVisibility() == VISIBLE) {\n"
        "            if (imageViewIsColorful) {\n"
        "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY));\n"
        "            } else {\n"
        "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.AT_MOST));\n"
        "            }\n"
        "        }\n"
        "        if (valueBackupImageView != null && valueBackupImageView.getVisibility() == VISIBLE) {\n"
        "            valueBackupImageView.measure(MeasureSpec.makeMeasureSpec(valueBackupImageView.getLayoutParams().height, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(valueBackupImageView.getLayoutParams().width, MeasureSpec.EXACTLY));\n"
        "            innerW = Math.max(0, innerW - valueBackupImageView.getMeasuredWidth() - AndroidUtilities.dp(8));\n"
        "        }\n"
        "        int textW = innerW;\n"
        "        if (valueTextView.getVisibility() == VISIBLE) {\n"
        "            int maxValWidth = betterLayout\n"
        "                    ? Math.max(AndroidUtilities.dp(48), Math.min((int) (innerW * 0.44f), innerW - AndroidUtilities.dp(96)))\n"
        "                    : innerW / 2;\n"
        "            maxValWidth = Math.max(0, Math.min(innerW, maxValWidth));\n"
        "            valueTextView.measure(MeasureSpec.makeMeasureSpec(maxValWidth, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
        "            int valW = valueTextView.getMeasuredWidth();\n"
        "            textW = Math.max(0, innerW - valW - AndroidUtilities.dp(12));\n"
        "            if (valueImageView.getVisibility() == VISIBLE) {\n"
        "                MarginLayoutParams params = (MarginLayoutParams) valueImageView.getLayoutParams();\n"
        "                if (LocaleController.isRTL) {\n"
        "                    params.leftMargin = AndroidUtilities.dp(padding + 4) + valW;\n"
        "                } else {\n"
        "                    params.rightMargin = AndroidUtilities.dp(padding + 4) + valW;\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        textView.measure(MeasureSpec.makeMeasureSpec(textW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
        "    }"
    )
    _raw_tsc_measure = (
        "    @Override\n"
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), AndroidUtilities.dp(50) + (needDivider ? 1 : 0));\n\n"
        "        int availableWidth = getMeasuredWidth() - getPaddingLeft() - getPaddingRight() - AndroidUtilities.dp(34);\n"
        "        int width = betterLayout ? availableWidth : availableWidth / 2;\n"
        "        if (valueImageView.getVisibility() == VISIBLE) {\n"
        "            valueImageView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));\n"
        "        }\n\n"
        "        if (imageView.getVisibility() == VISIBLE) {\n"
        "            if (imageViewIsColorful) {\n"
        "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY));\n"
        "            } else {\n"
        "                imageView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.AT_MOST));\n"
        "            }\n"
        "            if (betterLayout) width -= imageView.getMeasuredWidth() + AndroidUtilities.dp(8);\n"
        "        }\n\n"
        "        if (valueBackupImageView != null) {\n"
        "            valueBackupImageView.measure(MeasureSpec.makeMeasureSpec(valueBackupImageView.getLayoutParams().height, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(valueBackupImageView.getLayoutParams().width, MeasureSpec.EXACTLY));\n"
        "            if (betterLayout) width -= valueBackupImageView.getMeasuredWidth() + AndroidUtilities.dp(8);\n"
        "        }\n"
        "        if (valueTextView.getVisibility() == VISIBLE) {\n"
        "            int maxValWidth = betterLayout ? Math.max(AndroidUtilities.dp(72), (int) (availableWidth * 0.45f)) : width;\n"
        "            valueTextView.measure(MeasureSpec.makeMeasureSpec(Math.min(width, maxValWidth), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));\n"
        "            if (betterLayout) {\n"
        "                width = Math.max(AndroidUtilities.dp(80), width - valueTextView.getMeasuredWidth() - AndroidUtilities.dp(10));\n"
        "            } else {\n"
        "                width = Math.max(AndroidUtilities.dp(80), availableWidth - valueTextView.getMeasuredWidth() - AndroidUtilities.dp(8));\n"
        "            }\n\n"
        "            if (valueImageView.getVisibility() == VISIBLE) {\n"
        "                MarginLayoutParams params = (MarginLayoutParams) valueImageView.getLayoutParams();\n"
        "                if (LocaleController.isRTL) {\n"
        "                    params.leftMargin = AndroidUtilities.dp(padding + 4) + valueTextView.getMeasuredWidth();\n"
        "                } else {\n"
        "                    params.rightMargin = AndroidUtilities.dp(padding + 4) + valueTextView.getMeasuredWidth();\n"
        "                }\n"
        "            }\n"
        "        } else {\n"
        "            width = availableWidth;\n"
        "        }\n"
        "        textView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));\n"
        "    }"
    )
    _new_tsc_measure = (
        "    @Override\n"
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        // colgram-textsettingscell-layout-v2\n"
        "        int totalW = MeasureSpec.getSize(widthMeasureSpec);\n"
        "        int cellH = AndroidUtilities.dp(50) + (needDivider ? 1 : 0);\n"
        "        setMeasuredDimension(totalW, cellH);\n\n"
        "        int leftMarginPx = AndroidUtilities.dp(imageView.getVisibility() == VISIBLE ? 58 : padding);\n"
        "        int rightMarginPx = AndroidUtilities.dp(Math.max(12, padding - 4));\n"
        "        int innerW = Math.max(0, totalW - getPaddingLeft() - getPaddingRight() - leftMarginPx - rightMarginPx);\n"
        "        if (valueImageView.getVisibility() == VISIBLE) {\n"
        "            valueImageView.measure(MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
        "        }\n"
        "        if (imageView.getVisibility() == VISIBLE) {\n"
        "            if (imageViewIsColorful) {\n"
        "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.EXACTLY));\n"
        "            } else {\n"
        "                imageView.measure(MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(28), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.AT_MOST));\n"
        "            }\n"
        "        }\n"
        "        if (valueBackupImageView != null && valueBackupImageView.getVisibility() == VISIBLE) {\n"
        "            valueBackupImageView.measure(MeasureSpec.makeMeasureSpec(valueBackupImageView.getLayoutParams().height, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(valueBackupImageView.getLayoutParams().width, MeasureSpec.EXACTLY));\n"
        "            innerW = Math.max(0, innerW - valueBackupImageView.getMeasuredWidth() - AndroidUtilities.dp(8));\n"
        "        }\n"
        "        int textW = innerW;\n"
        "        if (valueTextView.getVisibility() == VISIBLE) {\n"
        "            int maxValWidth = betterLayout\n"
        "                    ? Math.max(AndroidUtilities.dp(48), Math.min((int) (innerW * 0.54f), innerW - AndroidUtilities.dp(88)))\n"
        "                    : innerW / 2;\n"
        "            maxValWidth = Math.max(0, Math.min(innerW, maxValWidth));\n"
        "            valueTextView.measure(MeasureSpec.makeMeasureSpec(maxValWidth, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
        "            int valW = valueTextView.getMeasuredWidth();\n"
        "            textW = Math.max(0, innerW - valW - AndroidUtilities.dp(12));\n"
        "            if (valueImageView.getVisibility() == VISIBLE) {\n"
        "                MarginLayoutParams params = (MarginLayoutParams) valueImageView.getLayoutParams();\n"
        "                if (LocaleController.isRTL) {\n"
        "                    params.leftMargin = AndroidUtilities.dp(padding + 4) + valW;\n"
        "                } else {\n"
        "                    params.rightMargin = AndroidUtilities.dp(padding + 4) + valW;\n"
        "                }\n"
        "                textW = Math.max(0, textW - valueImageView.getMeasuredWidth() - AndroidUtilities.dp(6));\n"
        "            }\n"
        "        } else if (valueImageView.getVisibility() == VISIBLE) {\n"
        "            textW = Math.max(0, textW - valueImageView.getMeasuredWidth() - AndroidUtilities.dp(8));\n"
        "        }\n"
        "        textView.measure(MeasureSpec.makeMeasureSpec(textW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY));\n"
        "    }"
    )
    _upgrade_or_patch(
        text_settings_cell,
        (_v1_tsc_measure,),
        _raw_tsc_measure,
        _new_tsc_measure,
        "TextSettingsCell.java release width clamp",
        eol_patch_fn,
        marker="// colgram-textsettingscell-layout-v2",
    )
    _eol_replace(
        text_settings_cell,
        (
            "    public void setText(CharSequence text, boolean divider) {\n"
            "        textView.setText(text);\n"
            "        valueTextView.setVisibility(INVISIBLE);\n"
            "        valueImageView.setVisibility(INVISIBLE);\n"
            "        needDivider = divider;\n"
            "        setWillNotDraw(!divider);\n"
            "    }"
        ),
        (
            "    public void setText(CharSequence text, boolean divider) {\n"
            "        textView.setText(text);\n"
            "        valueTextView.setVisibility(INVISIBLE);\n"
            "        valueImageView.setVisibility(INVISIBLE);\n"
            "        needDivider = divider;\n"
            "        setWillNotDraw(!divider);\n"
            "        requestLayout();\n"
            "    }"
        ),
        "TextSettingsCell.java setText requestLayout",
        eol_patch_fn,
    )
    _eol_replace(
        text_settings_cell,
        (
            "    public void setTextAndIcon(CharSequence text, int resId, boolean divider) {\n"
            "        textView.setText(text);\n"
            "        valueTextView.setVisibility(INVISIBLE);\n"
            "        if (resId != 0) {\n"
            "            valueImageView.setVisibility(VISIBLE);\n"
            "            valueImageView.setImageResource(resId);\n"
            "        } else {\n"
            "            valueImageView.setVisibility(INVISIBLE);\n"
            "        }\n"
            "        needDivider = divider;\n"
            "        setWillNotDraw(!divider);\n"
            "    }"
        ),
        (
            "    public void setTextAndIcon(CharSequence text, int resId, boolean divider) {\n"
            "        textView.setText(text);\n"
            "        valueTextView.setVisibility(INVISIBLE);\n"
            "        if (resId != 0) {\n"
            "            valueImageView.setVisibility(VISIBLE);\n"
            "            valueImageView.setImageResource(resId);\n"
            "        } else {\n"
            "            valueImageView.setVisibility(INVISIBLE);\n"
            "        }\n"
            "        needDivider = divider;\n"
            "        setWillNotDraw(!divider);\n"
            "        requestLayout();\n"
            "    }"
        ),
        "TextSettingsCell.java setTextAndIcon requestLayout",
        eol_patch_fn,
    )
    _eol_replace(
        text_settings_cell,
        "            imageView.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));",
        "            imageView.setColorFilter(new PorterDuffColorFilter(org.colgram.core.ColgramThemePolicy.contrastInkOn(color), PorterDuff.Mode.SRC_IN));",
        "TextSettingsCell.java setColorfulIcon contrastInkOn",
        eol_patch_fn,
    )
    _eol_replace(
        text_settings_cell,
        (
            "    public void updateRTL() {\n"
            "        textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);\n"
            "        removeView(textView);\n"
            "        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, padding, 0, padding, 0));\n\n"
            "        valueTextView.setGravity((LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL);\n"
            "        removeView(valueTextView);\n"
            "        addView(valueTextView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.TOP, padding, 0, padding, 0));\n\n"
            "        removeView(imageView);\n"
            "        addView(imageView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 21, 0, 21, 0));"
        ),
        (
            "    public void updateRTL() {\n"
            "        int textMargin = imageView.getVisibility() == VISIBLE ? 58 : padding;\n"
            "        textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);\n"
            "        removeView(textView);\n"
            "        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LocaleController.isRTL ? padding : textMargin, 0, LocaleController.isRTL ? textMargin : padding, 0));\n\n"
            "        valueTextView.setGravity((LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL);\n"
            "        removeView(valueTextView);\n"
            "        addView(valueTextView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.TOP, padding - 4, 0, padding - 4, 0));\n\n"
            "        removeView(imageView);\n"
            "        addView(imageView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL, 16, 0, 16, 0));"
        ),
        "TextSettingsCell.java updateRTL preserve margins",
        eol_patch_fn,
    )
    _eol_replace(
        text_settings_cell,
        (
            "            if (LocaleController.isRTL) {\n"
            "                params.rightMargin = AndroidUtilities.dp(58);\n"
            "            } else {\n"
            "                params.leftMargin = AndroidUtilities.dp(58);\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public void setColorfulIcon("
        ),
        (
            "            if (LocaleController.isRTL) {\n"
            "                params.rightMargin = AndroidUtilities.dp(58);\n"
            "            } else {\n"
            "                params.leftMargin = AndroidUtilities.dp(58);\n"
            "            }\n"
            "        }\n"
            "        textView.setLayoutParams(params);\n"
            "        requestLayout();\n"
            "    }\n"
            "\n"
            "    public void setColorfulIcon("
        ),
        "TextSettingsCell.java setIcon requestLayout",
        eol_patch_fn,
    )
    _eol_replace(
        text_settings_cell,
        (
            "            if (LocaleController.isRTL) {\n"
            "                params.rightMargin = AndroidUtilities.dp(58);\n"
            "            } else {\n"
            "                params.leftMargin = AndroidUtilities.dp(58);\n"
            "            }\n"
            "        }\n"
            "    }\n"
            "\n"
            "    public void setEnabled(boolean value, ArrayList<Animator> animators)"
        ),
        (
            "            if (LocaleController.isRTL) {\n"
            "                params.rightMargin = AndroidUtilities.dp(58);\n"
            "            } else {\n"
            "                params.leftMargin = AndroidUtilities.dp(58);\n"
            "            }\n"
            "        }\n"
            "        textView.setLayoutParams(params);\n"
            "        requestLayout();\n"
            "    }\n"
            "\n"
            "    public void setEnabled(boolean value, ArrayList<Animator> animators)"
        ),
        "TextSettingsCell.java setColorfulIcon requestLayout",
        eol_patch_fn,
        marker="COLGRAM_CG36_COLORFUL_MARGIN = 1",
    )

    # 3. AnimatedTextView.java — clamp AT_MOST width against maxWidth & re-elide only when inner bounds change
    anim_text_view = os.path.join(ui, "Components", "AnimatedTextView.java")
    _upgrade_or_patch(
        anim_text_view,
        (
            (
                "        if (adaptWidth && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {\n"
                "            int specSize = MeasureSpec.getSize(widthMeasureSpec);\n"
                "            if (drawable.getWidth() > specSize) {\n"
                "                int innerSpec = Math.max(0, specSize - getPaddingLeft() - getPaddingRight());\n"
                "                drawable.setBounds(getPaddingLeft(), getPaddingTop(), getPaddingLeft() + innerSpec, height - getPaddingBottom());\n"
                "                drawable.setText(drawable.getText(), false, true);\n"
                "            }\n"
                "            width = Math.min(specSize, getPaddingLeft() + (int) Math.ceil(drawable.getWidth()) + getPaddingRight());\n"
                "        }"
            ),
        ),
        (
            "        if (adaptWidth && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {\n"
            "            width = getPaddingLeft() + (int) Math.ceil(drawable.getWidth()) + getPaddingRight();\n"
            "        }"
        ),
        (
            "        if (adaptWidth && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {\n"
            "            int specSize = width;\n"
            "            int innerSpec = Math.max(0, specSize - getPaddingLeft() - getPaddingRight());\n"
            "            if (drawable.getWidth() > innerSpec && drawable.getBounds().width() != innerSpec) {\n"
            "                drawable.setBounds(getPaddingLeft(), getPaddingTop(), getPaddingLeft() + innerSpec, height - getPaddingBottom());\n"
            "                drawable.setText(drawable.getText(), false, true);\n"
            "            }\n"
            "            width = Math.min(specSize, getPaddingLeft() + (int) Math.ceil(drawable.getWidth()) + getPaddingRight());\n"
            "        }"
        ),
        "AnimatedTextView.java clamp AT_MOST width",
        eol_patch_fn,
        marker="int innerSpec = Math.max(0, specSize - getPaddingLeft() - getPaddingRight());\n            if (drawable.getWidth() > innerSpec",
    )

    # 4. TextCheckCell.java — dynamic height, wrap reset on recycle & dp(padding) divider
    text_check_cell = os.path.join(ui, "Cells", "TextCheckCell.java")
    _old_tcc_layout = (
        "    @Override\n"
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        // colgram-textcheck-dynamic-layout-v1\n"
        "        int w = MeasureSpec.getSize(widthMeasureSpec);\n"
        "        boolean hasVal = valueTextView != null && valueTextView.getVisibility() == VISIBLE;\n"
        "        if (isMultiline || colgramWrapTitle || hasVal) {\n"
        "            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
        "            int minH = AndroidUtilities.dp(hasVal ? 64 : height) + (needDivider ? 1 : 0);\n"
        "            int contentH = AndroidUtilities.dp(10) + (textView != null ? textView.getMeasuredHeight() : 0)\n"
        "                    + (hasVal ? AndroidUtilities.dp(3) + valueTextView.getMeasuredHeight() + AndroidUtilities.dp(isMultiline ? 0 : 10) : AndroidUtilities.dp(10))\n"
        "                    + (needDivider ? 1 : 0);\n"
        "            int finalH = Math.max(minH, contentH);\n"
        "            if (finalH != getMeasuredHeight()) {\n"
        "                setMeasuredDimension(w, finalH);\n"
        "            }\n"
        "        } else {\n"
        "            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(height) + (needDivider ? 1 : 0), MeasureSpec.EXACTLY));\n"
        "        }\n"
        "    }\n\n"
        "    @Override\n"
        "    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {\n"
        "        super.onLayout(changed, left, top, right, bottom);\n"
        "        if (valueTextView != null && valueTextView.getVisibility() == VISIBLE && textView != null) {\n"
        "            int tTop = Math.max(textView.getTop(), AndroidUtilities.dp(10));\n"
        "            int vTop = tTop + textView.getMeasuredHeight() + AndroidUtilities.dp(3);\n"
        "            int vLeft = valueTextView.getLeft();\n"
        "            valueTextView.layout(vLeft, vTop, vLeft + valueTextView.getMeasuredWidth(), vTop + valueTextView.getMeasuredHeight());\n"
        "        }\n"
        "    }"
    )
    _raw_tcc_layout = (
        "    @Override\n"
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        if (isMultiline) {\n"
        "            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
        "            if (getMeasuredHeight() < AndroidUtilities.dp(height) + (needDivider ? 1 : 0)) {\n"
        "                setMeasuredDimension(getMeasuredWidth(), AndroidUtilities.dp(height) + (needDivider ? 1 : 0));\n"
        "            }\n"
        "        } else {\n"
        "            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(valueTextView.getVisibility() == VISIBLE ? 64 : height) + (needDivider ? 1 : 0), MeasureSpec.EXACTLY));\n"
        "        }\n"
        "    }"
    )
    _new_tcc_layout = (
        "    @Override\n"
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        // colgram-textcheck-dynamic-layout-v2\n"
        "        int w = MeasureSpec.getSize(widthMeasureSpec);\n"
        "        boolean hasVal = valueTextView != null && valueTextView.getVisibility() == VISIBLE && !TextUtils.isEmpty(valueTextView.getText());\n"
        "        if (isMultiline || colgramWrapTitle || hasVal) {\n"
        "            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
        "            int minH = AndroidUtilities.dp(hasVal ? 64 : height) + (needDivider ? 1 : 0);\n"
        "            int contentH = AndroidUtilities.dp(10) + (textView != null ? textView.getMeasuredHeight() : 0)\n"
        "                    + (hasVal ? AndroidUtilities.dp(3) + valueTextView.getMeasuredHeight() + AndroidUtilities.dp(isMultiline ? 0 : 10) : AndroidUtilities.dp(10))\n"
        "                    + (needDivider ? 1 : 0);\n"
        "            int finalH = Math.max(minH, contentH);\n"
        "            if (finalH != getMeasuredHeight()) {\n"
        "                setMeasuredDimension(w, finalH);\n"
        "            }\n"
        "        } else {\n"
        "            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(height) + (needDivider ? 1 : 0), MeasureSpec.EXACTLY));\n"
        "        }\n"
        "    }\n\n"
        "    @Override\n"
        "    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {\n"
        "        super.onLayout(changed, left, top, right, bottom);\n"
        "        if (textView != null) {\n"
        "            boolean hasVal = valueTextView != null && valueTextView.getVisibility() == VISIBLE && !TextUtils.isEmpty(valueTextView.getText());\n"
        "            if (hasVal) {\n"
        "                int tTop = Math.max(textView.getTop(), AndroidUtilities.dp(10));\n"
        "                int vTop = tTop + textView.getMeasuredHeight() + AndroidUtilities.dp(3);\n"
        "                int vLeft = valueTextView.getLeft();\n"
        "                valueTextView.layout(vLeft, vTop, vLeft + valueTextView.getMeasuredWidth(), vTop + valueTextView.getMeasuredHeight());\n"
        "            } else if (!colgramWrapTitle && !isMultiline) {\n"
        "                int tH = textView.getMeasuredHeight();\n"
        "                int tTop = Math.max(0, (getMeasuredHeight() - tH) / 2);\n"
        "                int tLeft = textView.getLeft();\n"
        "                textView.layout(tLeft, tTop, tLeft + textView.getMeasuredWidth(), tTop + tH);\n"
        "            }\n"
        "        }\n"
        "    }"
    )
    _upgrade_or_patch(
        text_check_cell,
        (_old_tcc_layout,),
        _raw_tcc_layout,
        _new_tcc_layout,
        "TextCheckCell.java dynamic vertical spacing",
        eol_patch_fn,
    )
    _old_wrap_fn = (
        "    public void setColgramWrapTitle(boolean wrap) {\n"
        "        colgramWrapTitle = wrap;\n"
        "        if (wrap) {\n"
        "            textView.setSingleLine(false);\n"
        "            textView.setLines(0);\n"
        "            textView.setMaxLines(2);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);\n"
        "            textView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            LayoutParams lp = (LayoutParams) textView.getLayoutParams();\n"
        "            if (lp != null) {\n"
        "                lp.height = LayoutParams.WRAP_CONTENT;\n"
        "                lp.topMargin = AndroidUtilities.dp(10);\n"
        "                textView.setLayoutParams(lp);\n"
        "            }\n"
        "            isMultiline = true;\n"
        "            requestLayout();\n"
        "        }\n"
        "    }"
    )
    _raw_wrap_fn = (
        "    public void setColgramWrapTitle(boolean wrap) {\n"
        "        colgramWrapTitle = wrap;\n"
        "        if (wrap) {\n"
        "            textView.setSingleLine(false);\n"
        "            textView.setLines(0);\n"
        "            textView.setMaxLines(2);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);\n"
        "            textView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "        }\n"
        "    }"
    )
    _new_wrap_fn = (
        "    public void setColgramWrapTitle(boolean wrap) {\n"
        "        colgramWrapTitle = wrap;\n"
        "        if (wrap) {\n"
        "            textView.setSingleLine(false);\n"
        "            textView.setLines(0);\n"
        "            textView.setMaxLines(2);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);\n"
        "            textView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            LayoutParams lp = (LayoutParams) textView.getLayoutParams();\n"
        "            if (lp != null) {\n"
        "                lp.height = LayoutParams.WRAP_CONTENT;\n"
        "                lp.topMargin = AndroidUtilities.dp(10);\n"
        "                textView.setLayoutParams(lp);\n"
        "            }\n"
        "            isMultiline = true;\n"
        "            requestLayout();\n"
        "        } else {\n"
        "            textView.setSingleLine(true);\n"
        "            textView.setLines(1);\n"
        "            textView.setMaxLines(1);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);\n"
        "            textView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            LayoutParams lp = (LayoutParams) textView.getLayoutParams();\n"
        "            if (lp != null) {\n"
        "                lp.height = LayoutParams.MATCH_PARENT;\n"
        "                lp.topMargin = 0;\n"
        "                textView.setLayoutParams(lp);\n"
        "            }\n"
        "            isMultiline = false;\n"
        "            requestLayout();\n"
        "        }\n"
        "    }"
    )
    _upgrade_or_patch(
        text_check_cell,
        (_old_wrap_fn,),
        _raw_wrap_fn,
        _new_wrap_fn,
        "TextCheckCell.java setColgramWrapTitle wrap and reset state",
        eol_patch_fn,
    )
    _eol_replace(
        text_check_cell,
        (
            "        needDivider = divider;\n"
            "        valueTextView.setVisibility(GONE);"
        ),
        (
            "        needDivider = divider;\n"
            "        valueTextView.setText(\"\");\n"
            "        valueTextView.setVisibility(GONE);"
        ),
        "TextCheckCell.java clear recycled valueTextView",
        eol_patch_fn,
    )
    _eol_replace(
        text_check_cell,
        (
            "        } else {\n"
            "            layoutParams.height = LayoutParams.MATCH_PARENT;\n"
            "            layoutParams.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP;\n"
            "            layoutParams.topMargin = 0;\n"
            "            layoutParams.bottomMargin = 0;\n"
            "        }"
        ),
        (
            "        } else {\n"
            "            textView.setSingleLine(true);\n"
            "            textView.setLines(1);\n"
            "            textView.setMaxLines(1);\n"
            "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);\n"
            "            textView.setEllipsize(TextUtils.TruncateAt.END);\n"
            "            layoutParams.height = LayoutParams.MATCH_PARENT;\n"
            "            layoutParams.gravity = (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP;\n"
            "            layoutParams.topMargin = 0;\n"
            "            layoutParams.bottomMargin = 0;\n"
            "        }"
        ),
        "TextCheckCell.java setTextAndCheck reset single-line and size",
        eol_patch_fn,
    )
    _tvc_core_raw = (
        "        isMultiline = multiline;\n"
        "        if (multiline) {\n"
        "            valueTextView.setLines(0);\n"
        "            valueTextView.setMaxLines(0);\n"
        "            valueTextView.setSingleLine(false);\n"
        "            valueTextView.setEllipsize(null);\n"
        "            valueTextView.setPadding(0, 0, 0, AndroidUtilities.dp(11));\n"
        "        } else {\n"
        "            valueTextView.setLines(1);\n"
        "            valueTextView.setMaxLines(1);\n"
        "            valueTextView.setSingleLine(true);\n"
        "            valueTextView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            valueTextView.setPadding(0, 0, 0, 0);\n"
        "        }\n"
        "        textView.setSingleLine(true);\n"
        "        textView.setLines(1);\n"
        "        textView.setMaxLines(1);\n"
        "        textView.setEllipsize(TextUtils.TruncateAt.END);"
    )
    _tvc_core_v1 = (
        "        isMultiline = multiline || colgramWrapTitle;\n"
        "        if (multiline) {\n"
        "            valueTextView.setLines(0);\n"
        "            valueTextView.setMaxLines(0);\n"
        "            valueTextView.setSingleLine(false);\n"
        "            valueTextView.setEllipsize(null);\n"
        "            valueTextView.setPadding(0, 0, 0, AndroidUtilities.dp(11));\n"
        "        } else {\n"
        "            valueTextView.setLines(1);\n"
        "            valueTextView.setMaxLines(1);\n"
        "            valueTextView.setSingleLine(true);\n"
        "            valueTextView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            valueTextView.setPadding(0, 0, 0, 0);\n"
        "        }\n"
        "        if (colgramWrapTitle) {\n"
        "            textView.setSingleLine(false);\n"
        "            textView.setLines(0);\n"
        "            textView.setMaxLines(2);\n"
        "        } else {\n"
        "            textView.setSingleLine(true);\n"
        "            textView.setLines(1);\n"
        "            textView.setMaxLines(1);\n"
        "        }\n"
        "        textView.setEllipsize(TextUtils.TruncateAt.END);"
    )
    _tvc_core_v2 = (
        "        isMultiline = multiline || colgramWrapTitle;\n"
        "        if (multiline) {\n"
        "            valueTextView.setLines(0);\n"
        "            valueTextView.setMaxLines(0);\n"
        "            valueTextView.setSingleLine(false);\n"
        "            valueTextView.setEllipsize(null);\n"
        "            valueTextView.setPadding(0, 0, 0, AndroidUtilities.dp(11));\n"
        "        } else {\n"
        "            valueTextView.setLines(1);\n"
        "            valueTextView.setMaxLines(1);\n"
        "            valueTextView.setSingleLine(true);\n"
        "            valueTextView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            valueTextView.setPadding(0, 0, 0, colgramWrapTitle ? AndroidUtilities.dp(8) : 0);\n"
        "        }\n"
        "        if (colgramWrapTitle) {\n"
        "            textView.setSingleLine(false);\n"
        "            textView.setLines(0);\n"
        "            textView.setMaxLines(2);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);\n"
        "        } else {\n"
        "            textView.setSingleLine(true);\n"
        "            textView.setLines(1);\n"
        "            textView.setMaxLines(1);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);\n"
        "        }\n"
        "        textView.setEllipsize(TextUtils.TruncateAt.END);"
    )
    _tvc_core_v3 = (
        "        boolean colgramHasValue = !TextUtils.isEmpty(valueTextView.getText());\n"
        "        valueTextView.setVisibility(colgramHasValue ? VISIBLE : GONE);\n"
        "        isMultiline = (multiline && colgramHasValue) || colgramWrapTitle;\n"
        "        if (multiline) {\n"
        "            valueTextView.setLines(0);\n"
        "            valueTextView.setMaxLines(0);\n"
        "            valueTextView.setSingleLine(false);\n"
        "            valueTextView.setEllipsize(null);\n"
        "            valueTextView.setPadding(0, 0, 0, AndroidUtilities.dp(11));\n"
        "        } else {\n"
        "            valueTextView.setLines(1);\n"
        "            valueTextView.setMaxLines(1);\n"
        "            valueTextView.setSingleLine(true);\n"
        "            valueTextView.setEllipsize(TextUtils.TruncateAt.END);\n"
        "            valueTextView.setPadding(0, 0, 0, colgramWrapTitle ? AndroidUtilities.dp(8) : 0);\n"
        "        }\n"
        "        if (colgramWrapTitle) {\n"
        "            textView.setSingleLine(false);\n"
        "            textView.setLines(0);\n"
        "            textView.setMaxLines(2);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);\n"
        "        } else {\n"
        "            textView.setSingleLine(true);\n"
        "            textView.setLines(1);\n"
        "            textView.setMaxLines(1);\n"
        "            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);\n"
        "        }\n"
        "        textView.setEllipsize(TextUtils.TruncateAt.END);"
    )
    _tvc_prefix_check = (
        "        checkBox.setVisibility(View.VISIBLE);\n"
        "        checkBox.setChecked(checked, false);\n"
        "        needDivider = divider;\n"
        "        valueTextView.setVisibility(VISIBLE);\n"
    )
    _tvc_prefix_val = (
        "        checkBox.setVisibility(View.GONE);\n"
        "        needDivider = divider;\n"
        "        valueTextView.setVisibility(VISIBLE);\n"
    )
    _upgrade_or_patch(
        text_check_cell,
        (_tvc_prefix_check + _tvc_core_v1, _tvc_prefix_check + _tvc_core_v2),
        _tvc_prefix_check + _tvc_core_raw,
        _tvc_prefix_check + _tvc_core_v3,
        "TextCheckCell.java setTextAndValueAndCheck wrap",
        eol_patch_fn,
    )
    _upgrade_or_patch(
        text_check_cell,
        (_tvc_prefix_val + _tvc_core_v1, _tvc_prefix_val + _tvc_core_v2),
        _tvc_prefix_val + _tvc_core_raw,
        _tvc_prefix_val + _tvc_core_v3,
        "TextCheckCell.java setTextAndValue wrap",
        eol_patch_fn,
    )
    _old_tcc_divider = (
        "                if (imageView != null) {\n"
        "                    canvas.drawLine(LocaleController.isRTL ? 0 : AndroidUtilities.dp(padding), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? AndroidUtilities.dp(padding) : 0), getMeasuredHeight() - 1, dividerPaint);\n"
        "                }"
    )
    _raw_tcc_divider = (
        "                if (imageView != null) {\n"
        "                    canvas.drawLine(LocaleController.isRTL ? 0 : padding, getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? padding : 0), getMeasuredHeight() - 1, dividerPaint);\n"
        "                }"
    )
    _new_tcc_divider = (
        "                if (imageView != null) {\n"
        "                    int divLeft = imageView.getVisibility() == VISIBLE ? AndroidUtilities.dp(62) : AndroidUtilities.dp(padding);\n"
        "                    canvas.drawLine(LocaleController.isRTL ? 0 : divLeft, getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? divLeft : 0), getMeasuredHeight() - 1, dividerPaint);\n"
        "                }"
    )
    _upgrade_or_patch(
        text_check_cell,
        (_old_tcc_divider,),
        _raw_tcc_divider,
        _new_tcc_divider,
        "TextCheckCell.java onDraw dp(padding) divider",
        eol_patch_fn,
        marker="COLGRAM_CG36_CHECK_DIVIDER = 1",
    )

    # 5. TextDetailSettingsCell.java — 2-line titles, dynamic height, ellipsize & icon/padding reset
    text_detail_cell = os.path.join(ui, "Cells", "TextDetailSettingsCell.java")
    _eol_replace(
        text_detail_cell,
        (
            "        textView.setLines(1);\n"
            "        textView.setMaxLines(1);\n"
            "        textView.setSingleLine(true);\n"
            "        textView.setEllipsize(TextUtils.TruncateAt.END);"
        ),
        (
            "        textView.setLines(0);\n"
            "        textView.setMaxLines(2);\n"
            "        textView.setSingleLine(false);\n"
            "        textView.setEllipsize(TextUtils.TruncateAt.END);"
        ),
        "TextDetailSettingsCell.java 2-line title",
        eol_patch_fn,
        marker="// colgram-textdetail-dynamic-v1",
    )
    _eol_replace(
        text_detail_cell,
        (
            "        valueTextView.setLines(1);\n"
            "        valueTextView.setMaxLines(1);\n"
            "        valueTextView.setSingleLine(true);\n"
            "        valueTextView.setPadding(0, 0, 0, 0);"
        ),
        (
            "        valueTextView.setLines(1);\n"
            "        valueTextView.setMaxLines(1);\n"
            "        valueTextView.setSingleLine(true);\n"
            "        valueTextView.setEllipsize(TextUtils.TruncateAt.END);\n"
            "        valueTextView.setPadding(0, 0, 0, 0);"
        ),
        "TextDetailSettingsCell.java single-line value ellipsize",
        eol_patch_fn,
    )
    _eol_replace(
        text_detail_cell,
        (
            "    @Override\n"
            "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "        if (!multiline) {\n"
            "            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(AndroidUtilities.dp(64) + (needDivider ? 1 : 0), MeasureSpec.EXACTLY));\n"
            "        } else {\n"
            "            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
            "        }\n"
            "    }"
        ),
        (
            "    @Override\n"
            "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "        // colgram-textdetail-dynamic-v1\n"
            "        int w = MeasureSpec.getSize(widthMeasureSpec);\n"
            "        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));\n"
            "        int minH = AndroidUtilities.dp(64) + (needDivider ? 1 : 0);\n"
            "        int botPad = multiline ? 0 : AndroidUtilities.dp(11);\n"
            "        int contentH = AndroidUtilities.dp(10) + textView.getMeasuredHeight() + AndroidUtilities.dp(3) + valueTextView.getMeasuredHeight() + botPad + (needDivider ? 1 : 0);\n"
            "        setMeasuredDimension(w, Math.max(minH, contentH));\n"
            "    }\n\n"
            "    @Override\n"
            "    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {\n"
            "        super.onLayout(changed, left, top, right, bottom);\n"
            "        if (textView != null && valueTextView != null && valueTextView.getVisibility() == VISIBLE) {\n"
            "            int tTop = Math.max(textView.getTop(), AndroidUtilities.dp(10));\n"
            "            int vTop = tTop + textView.getMeasuredHeight() + AndroidUtilities.dp(3);\n"
            "            int vLeft = valueTextView.getLeft();\n"
            "            valueTextView.layout(vLeft, vTop, vLeft + valueTextView.getMeasuredWidth(), vTop + valueTextView.getMeasuredHeight());\n"
            "        }\n"
            "    }"
        ),
        "TextDetailSettingsCell.java dynamic height",
        eol_patch_fn,
        marker="// colgram-textdetail-dynamic-v1",
    )
    _old_td_reset_v1 = (
        "    public void setTextAndValue(CharSequence text, CharSequence value, boolean divider) {\n"
        "        textView.setText(text);\n"
        "        valueTextView.setText(value);\n"
        "        textView.setPadding(0, 0, 0, 0);\n"
        "        valueTextView.setPadding(0, 0, 0, multiline ? AndroidUtilities.dp(12) : 0);\n"
        "        needDivider = divider;\n"
        "        imageView.setVisibility(GONE);\n"
        "        setWillNotDraw(!divider);\n"
        "    }"
    )
    _raw_td_reset = (
        "    public void setTextAndValue(CharSequence text, CharSequence value, boolean divider) {\n"
        "        textView.setText(text);\n"
        "        valueTextView.setText(value);\n"
        "        needDivider = divider;\n"
        "        imageView.setVisibility(GONE);\n"
        "        setWillNotDraw(!divider);\n"
        "    }"
    )
    _new_td_reset_v2 = (
        "    private void colgramResetImageViewStyle() {\n"
        "        imageView.setBackground(null);\n"
        "        imageView.setPadding(0, 0, 0, 0);\n"
        "        imageView.setScaleType(ImageView.ScaleType.CENTER);\n"
        "        imageView.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.MULTIPLY));\n"
        "        imageView.setLayoutParams(LayoutHelper.createFrame(52, 52, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, 8, 6, 8, 0));\n"
        "    }\n\n"
        "    public void setTextAndValue(CharSequence text, CharSequence value, boolean divider) {\n"
        "        textView.setText(text);\n"
        "        valueTextView.setText(value);\n"
        "        textView.setPadding(0, 0, 0, 0);\n"
        "        valueTextView.setPadding(0, 0, 0, multiline ? AndroidUtilities.dp(12) : 0);\n"
        "        needDivider = divider;\n"
        "        colgramResetImageViewStyle();\n"
        "        imageView.setVisibility(GONE);\n"
        "        setWillNotDraw(!divider);\n"
        "    }"
    )
    _upgrade_or_patch(
        text_detail_cell,
        (_old_td_reset_v1,),
        _raw_td_reset,
        _new_td_reset_v2,
        "TextDetailSettingsCell.java reset padding and imageView on reuse",
        eol_patch_fn,
        marker="colgramResetImageViewStyle()",
    )
    _eol_replace(
        text_detail_cell,
        (
            "    public void setTextAndValueAndIcon(String text, CharSequence value, int resId, boolean divider) {\n"
            "        textView.setText(text);\n"
            "        valueTextView.setText(value);\n"
            "        imageView.setImageResource(resId);"
        ),
        (
            "    public void setTextAndValueAndIcon(String text, CharSequence value, int resId, boolean divider) {\n"
            "        textView.setText(text);\n"
            "        valueTextView.setText(value);\n"
            "        colgramResetImageViewStyle();\n"
            "        imageView.setImageResource(resId);"
        ),
        "TextDetailSettingsCell.java setTextAndValueAndIcon reset imageView",
        eol_patch_fn,
    )
    _eol_replace(
        text_detail_cell,
        (
            "    public void setTextWithEmojiAnd21Value(String text, CharSequence value, boolean divider) {\n"
            "        textView.setText(Emoji.replaceEmoji(text, textView.getPaint().getFontMetricsInt(), false));\n"
            "        valueTextView.setText(value);\n"
            "        needDivider = divider;\n"
            "        setWillNotDraw(!divider);\n"
            "    }"
        ),
        (
            "    public void setTextWithEmojiAnd21Value(String text, CharSequence value, boolean divider) {\n"
            "        textView.setText(Emoji.replaceEmoji(text, textView.getPaint().getFontMetricsInt(), false));\n"
            "        valueTextView.setText(value);\n"
            "        textView.setPadding(0, 0, 0, 0);\n"
            "        valueTextView.setPadding(0, 0, 0, multiline ? AndroidUtilities.dp(12) : 0);\n"
            "        colgramResetImageViewStyle();\n"
            "        imageView.setVisibility(GONE);\n"
            "        needDivider = divider;\n"
            "        setWillNotDraw(!divider);\n"
            "    }"
        ),
        "TextDetailSettingsCell.java setTextWithEmojiAnd21Value reset padding and icon",
        eol_patch_fn,
    )

    # 6. SettingsActivity.java — SettingCell dynamic 2-line height & add Colgram Premium+ row 110
    settings_act = os.path.join(ui, "SettingsActivity.java")
    _eol_replace(
        settings_act,
        (
            "            titleView = new TextView(context);\n"
            "            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);\n"
            "            textLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 0));\n"
            "\n"
            "            subtitleView = new TextView(context);\n"
            "            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
            "            textLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));"
        ),
        (
            "            titleView = new TextView(context);\n"
            "            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);\n"
            "            titleView.setMaxLines(2);\n"
            "            titleView.setEllipsize(TextUtils.TruncateAt.END);\n"
            "            textLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 0));\n"
            "\n"
            "            subtitleView = new TextView(context);\n"
            "            subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);\n"
            "            subtitleView.setMaxLines(2);\n"
            "            subtitleView.setEllipsize(TextUtils.TruncateAt.END);\n"
            "            textLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));"
        ),
        "SettingsActivity.java SettingCell maxLines",
        eol_patch_fn,
        marker="// colgram-settingcell-dynamic-v1",
    )
    _eol_replace(
        settings_act,
        (
            "        @Override\n"
            "        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "            super.onMeasure(\n"
            "                MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY),\n"
            "                MeasureSpec.makeMeasureSpec(dp(mini ? 44 : twoLines ? 60 : 50), MeasureSpec.EXACTLY)\n"
            "            );\n"
            "        }"
        ),
        (
            "        @Override\n"
            "        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "            // colgram-settingcell-dynamic-v1\n"
            "            int w = MeasureSpec.getSize(widthMeasureSpec);\n"
            "            textLayout.setPadding(0, dp(mini ? 6 : 8), 0, dp(mini ? 6 : 8));\n"
            "            super.onMeasure(\n"
            "                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),\n"
            "                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)\n"
            "            );\n"
            "            int minH = dp(mini ? 44 : twoLines ? 60 : 50);\n"
            "            if (getMeasuredHeight() < minH) {\n"
            "                super.onMeasure(\n"
            "                    MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),\n"
            "                    MeasureSpec.makeMeasureSpec(minH, MeasureSpec.EXACTLY)\n"
            "                );\n"
            "            }\n"
            "        }"
        ),
        "SettingsActivity.java SettingCell dynamic height",
        eol_patch_fn,
        marker="// colgram-settingcell-dynamic-v1",
    )
    _eol_replace(
        settings_act,
        "        items.add(SettingCell.Factory.of(101,",
        (
            '        items.add(SettingCell.Factory.of(110, 0xFF7C3AED, 0xFF2563EB, R.drawable.msg_reactions, "Colgram Premium+", "Теги в Избранном, без рекламы, STT и перевод"));\n'
            "        items.add(SettingCell.Factory.of(101,"
        ),
        "SettingsActivity.java add Colgram Premium+ row",
        eol_patch_fn,
        marker="SettingCell.Factory.of(110,",
    )
    _eol_replace(
        settings_act,
        (
            "            case 109:\n"
            "                presentSettingFragment(new ColgramDesignStudioActivity());\n"
            "                break;"
        ),
        (
            "            case 109:\n"
            "                presentSettingFragment(new ColgramDesignStudioActivity());\n"
            "                break;\n"
            "            case 110:\n"
            "                presentSettingFragment(new ColgramPremiumActivity());\n"
            "                break;"
        ),
        "SettingsActivity.java handle Colgram Premium+ click",
        eol_patch_fn,
        marker="case 110:",
    )

    # 7. AlertsCreator.java — upgrade any legacy 2nd-arg purgeCell string to SpannableStringBuilder + setMultiline(true)
    alerts_path = os.path.join(ui, "Components", "AlertsCreator.java")
    if os.path.isfile(alerts_path):
        with open(alerts_path, "r", encoding="utf-8", errors="ignore", newline="") as _af:
            _alerts_norm = _af.read().replace("\r\n", "\n")
        _legacy_pat = re.compile(
            r'                purgeCell\.allowMultiline\(\);\n'
            r'                purgeCell\.setMinimumHeight\(dp\(48\)\);\n'
            r'                purgeCell\.setText\("Удалить полностью у себя", "(?:Стереть локальную копию из сейфа анти-удаления)?", false, false\);'
        )
        _m = _legacy_pat.search(_alerts_norm)
        if _m and "// colgram-purge-cell-multiline-v1" not in _alerts_norm:
            _new_alerts_block = (
                "                // colgram-purge-cell-multiline-v1\n"
                "                purgeCell.setMultiline(true);\n"
                "                purgeCell.setMinimumHeight(dp(56));\n"
                '                String colgramPurgeTitleText = "Удалить полностью у себя";\n'
                '                android.text.SpannableStringBuilder colgramPurgeSb = new android.text.SpannableStringBuilder(colgramPurgeTitleText + "\\nСтереть локальную копию из сейфа анти-удаления");\n'
                "                int colgramSubStart = colgramPurgeTitleText.length() + 1;\n"
                "                colgramPurgeSb.setSpan(new android.text.style.RelativeSizeSpan(0.81f), colgramSubStart, colgramPurgeSb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);\n"
                "                colgramPurgeSb.setSpan(new android.text.style.ForegroundColorSpan(Theme.getColor(Theme.key_dialogTextGray3, resourcesProvider)), colgramSubStart, colgramPurgeSb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);\n"
                '                purgeCell.setText(colgramPurgeSb, "", false, false);'
            )
            eol_patch_fn(alerts_path, _m.group(0), _new_alerts_block, "AlertsCreator.java multiline delete prompt safety")

    # 8. LaunchActivity.java — register Contract D NoticeDispatcher for colgram-core
    launch_path = os.path.join(ui, "LaunchActivity.java")
    _eol_replace(
        launch_path,
        "        setContentView(frameLayout);\n",
        (
            "        setContentView(frameLayout);\n"
            "        org.colgram.core.ColgramUiBridge.setNoticeDispatcher(ColgramUiKit::showHudBanner);\n"
        ),
        "LaunchActivity.java register ColgramUiBridge NoticeDispatcher",
        eol_patch_fn,
        marker="ColgramUiBridge.setNoticeDispatcher(",
    )


def _patch_native_saved_tags_symbiosis(repo_path: str, eol_patch_fn) -> None:
    """Unlock all 14+ native Telegram Saved Messages tag gates & wire ColgramSavedTagsStore symbiosis."""
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    ui = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    comp = os.path.join(ui, "Components")

    chat_act = os.path.join(ui, "ChatActivity.java")
    search_tags_list = os.path.join(comp, "SearchTagsList.java")
    react_layout = os.path.join(comp, "ReactionsContainerLayout.java")
    shared_media = os.path.join(comp, "SharedMediaLayout.java")
    msg_obj = os.path.join(msg_dir, "MessageObject.java")
    mc_path = os.path.join(msg_dir, "MessagesController.java")
    ms_path = os.path.join(msg_dir, "MessagesStorage.java")
    smh_path = os.path.join(msg_dir, "SendMessagesHelper.java")
    mdc_path = os.path.join(msg_dir, "MediaDataController.java")

    # A. ChatActivity.java native tag gates (1..8)
    _eol_replace(
        chat_act,
        (
            "\tprivate boolean isSupportedTags() {\n"
            "\t\treturn getUserConfig().getClientUserId() == getDialogId() && !getMessagesController().getSavedMessagesController().unsupported && getUserConfig().isPremium();\n"
            "\t}"
        ),
        (
            "\tprivate boolean isSupportedTags() {\n"
            "\t\treturn getUserConfig().getClientUserId() == getDialogId() && !getMessagesController().getSavedMessagesController().unsupported && (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled());\n"
            "\t}"
        ),
        "ChatActivity.java unlock isSupportedTags()",
        eol_patch_fn,
        marker="!getMessagesController().getSavedMessagesController().unsupported && (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )
    _eol_replace(
        chat_act,
        (
            "            if (getUserConfig().isPremium()) {\n"
            "                savedMessagesTagHint = new HintView2(context, HintView2.DIRECTION_BOTTOM)"
        ),
        (
            "            if (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "                savedMessagesTagHint = new HintView2(context, HintView2.DIRECTION_BOTTOM)"
        ),
        "ChatActivity.java unlock savedMessagesTagHint",
        eol_patch_fn,
        marker="if (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n                savedMessagesTagHint",
    )
    _eol_replace(
        chat_act,
        "        actionMode.setItemVisibility(tag_message, getUserConfig().isPremium() ? View.VISIBLE : View.GONE);",
        "        actionMode.setItemVisibility(tag_message, (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) ? View.VISIBLE : View.GONE);",
        "ChatActivity.java unlock actionMode tag_message item",
        eol_patch_fn,
        marker="actionMode.setItemVisibility(tag_message, (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )
    _eol_replace(
        chat_act,
        "        if (getDialogId() != getUserConfig().getClientUserId() || !getUserConfig().isPremium()) return;",
        "        if (getDialogId() != getUserConfig().getClientUserId() || (!getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) return;",
        "ChatActivity.java unlock showTagSelector()",
        eol_patch_fn,
        marker="if (getDialogId() != getUserConfig().getClientUserId() || (!getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) return;",
    )
    _eol_replace(
        chat_act,
        "                if (getDialogId() == getUserConfig().getClientUserId() && !getUserConfig().isPremium()) {",
        "                if (getDialogId() == getUserConfig().getClientUserId() && !getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {",
        "ChatActivity.java unlock tagSelector.onReactionClicked",
        eol_patch_fn,
        marker="if (getDialogId() == getUserConfig().getClientUserId() && !getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {",
    )
    _eol_replace(
        chat_act,
        "                    tagItem.setVisibility(getUserConfig().isPremium() && (",
        "                    tagItem.setVisibility((getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) && (",
        "ChatActivity.java unlock ActionMode tagItem visibility",
        eol_patch_fn,
        marker="tagItem.setVisibility((getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) && (",
    )
    _eol_replace(
        chat_act,
        (
            "                if (tags) {\n"
            "                    reactionsLayout.setHint(getUserConfig().isPremium() ? LocaleController.getString(R.string.SavedTagReactionsHint2) : AndroidUtilities.replaceSingleTag("
        ),
        (
            "                if (tags) {\n"
            "                    reactionsLayout.setHint((getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) ? LocaleController.getString(R.string.SavedTagReactionsHint2) : AndroidUtilities.replaceSingleTag("
        ),
        "ChatActivity.java unlock message menu TYPE_TAGS hint",
        eol_patch_fn,
        marker="reactionsLayout.setHint((getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) ? LocaleController.getString(R.string.SavedTagReactionsHint2)",
    )
    _eol_replace(
        chat_act,
        "                if (isReactionsAvailable && (!tags || !getMessagesController().premiumFeaturesBlocked())) {",
        "                if (isReactionsAvailable && (!tags || !getMessagesController().premiumFeaturesBlocked() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {",
        "ChatActivity.java unlock message menu TYPE_TAGS interactive container",
        eol_patch_fn,
        marker="!tags || !getMessagesController().premiumFeaturesBlocked() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()",
    )
    _eol_replace(
        chat_act,
        "        if (SharedConfig.multipleReactionsPromoShowed || cell == null || visibleReaction == null || getUserConfig().isPremium()) {",
        "        if (SharedConfig.multipleReactionsPromoShowed || cell == null || visibleReaction == null || getUserConfig().isPremium() || (getDialogId() == getUserConfig().getClientUserId() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {",
        "ChatActivity.java skip showMultipleReactionsPromo in Saved Messages",
        eol_patch_fn,
        marker="getDialogId() == getUserConfig().getClientUserId() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()",
    )
    _eol_replace(
        chat_act,
        "        if (getDialogId() == getUserConfig().getClientUserId() && !getUserConfig().isPremium() && primaryMessage.messageOwner != null && (primaryMessage.messageOwner.reactions == null || (primaryMessage.messageOwner.reactions.reactions_as_tags || primaryMessage.messageOwner.reactions.results.isEmpty()))) {",
        "        if (getDialogId() == getUserConfig().getClientUserId() && !getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && primaryMessage.messageOwner != null && (primaryMessage.messageOwner.reactions == null || (primaryMessage.messageOwner.reactions.reactions_as_tags || primaryMessage.messageOwner.reactions.results.isEmpty()))) {",
        "ChatActivity.java unlock selectReaction in Saved Messages",
        eol_patch_fn,
        marker="!getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && primaryMessage.messageOwner != null",
    )
    _eol_replace(
        chat_act,
        "        if (getUserConfig().getClientUserId() == getDialogId() && messageObject.areTags() && !getUserConfig().isPremium()) {",
        "        if (getUserConfig().getClientUserId() == getDialogId() && messageObject.areTags() && !getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {",
        "ChatActivity.java unlock didPressReaction tag pill tap/long-press",
        eol_patch_fn,
        marker="messageObject.areTags() && !getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()",
    )
    _eol_replace(
        chat_act,
        (
            "                if (getUserConfig().isPremium()) {\n"
            "                    ActionBarMenuSubItem editTag = new ActionBarMenuSubItem(getParentActivity(), false, false);"
        ),
        (
            "                if (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "                    ActionBarMenuSubItem editTag = new ActionBarMenuSubItem(getParentActivity(), false, false);"
        ),
        "ChatActivity.java unlock editTag rename popup option",
        eol_patch_fn,
        marker="if (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n                    ActionBarMenuSubItem editTag",
    )

    # B. SearchTagsList.java (9..11)
    _eol_replace(
        search_tags_list,
        (
            "            if (!UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "                new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_SAVED_TAGS, true).show();\n"
            "                return;\n"
            "            }"
        ),
        (
            "            if (!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "                new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_SAVED_TAGS, true).show();\n"
            "                return;\n"
            "            }"
        ),
        "SearchTagsList.java unlock tag click filter",
        eol_patch_fn,
        marker="!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n                new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_SAVED_TAGS, true).show();\n                return;",
    )
    _eol_replace(
        search_tags_list,
        (
            "            if (position < 0 || position >= items.size() || !UserConfig.getInstance(currentAccount).isPremium())\n"
            "                return false;\n"
            "            if (!UserConfig.getInstance(currentAccount).isPremium()) {"
        ),
        (
            "            if (position < 0 || position >= items.size())\n"
            "                return false;\n"
            "            if (!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {"
        ),
        "SearchTagsList.java unlock tag long-press rename",
        eol_patch_fn,
        marker="if (!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n                new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_SAVED_TAGS, true).show();\n                return true;",
    )
    _eol_replace(
        search_tags_list,
        (
            "        if (shownPremiumLayout = !UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "            createPremiumLayout();\n"
            "            if (!notify) {\n"
            "                premiumLayout.setVisibility(View.VISIBLE);\n"
            "                premiumLayout.setAlpha(0f);\n"
            "                premiumLayout.animate().alpha(1f).start();\n"
            "            }\n"
            "        } else if (premiumLayout != null) {\n"
            "            if (notify) {\n"
            "                premiumLayout.animate().alpha(0f).withEndAction(() -> {\n"
            "                    premiumLayout.setVisibility(View.GONE);\n"
            "                }).start();\n"
            "            } else {\n"
            "                premiumLayout.setAlpha(1f);\n"
            "                premiumLayout.setVisibility(View.VISIBLE);\n"
            "            }\n"
            "        }"
        ),
        (
            "        if (shownPremiumLayout = (!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n"
            "            createPremiumLayout();\n"
            "            if (!notify) {\n"
            "                premiumLayout.setVisibility(View.VISIBLE);\n"
            "                premiumLayout.setAlpha(0f);\n"
            "                premiumLayout.animate().alpha(1f).start();\n"
            "            }\n"
            "        } else if (premiumLayout != null) {\n"
            "            if (notify) {\n"
            "                premiumLayout.animate().alpha(0f).withEndAction(() -> {\n"
            "                    premiumLayout.setVisibility(View.GONE);\n"
            "                }).start();\n"
            "            } else {\n"
            "                premiumLayout.setAlpha(0f);\n"
            "                premiumLayout.setVisibility(View.GONE);\n"
            "            }\n"
            "        }"
        ),
        "SearchTagsList.java unlock shownPremiumLayout and hide lock banner",
        eol_patch_fn,
        marker="shownPremiumLayout = (!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )

    # C. ReactionsContainerLayout.java (12)
    _eol_replace(
        react_layout,
        (
            "        if (type == TYPE_TAGS) {\n"
            "            allReactionsAvailable = UserConfig.getInstance(currentAccount).isPremium();\n"
            "            fillRecentReactionsList(visibleReactions);"
        ),
        (
            "        if (type == TYPE_TAGS) {\n"
            "            allReactionsAvailable = UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "            fillRecentReactionsList(visibleReactions);"
        ),
        "ReactionsContainerLayout.java TYPE_TAGS allReactionsAvailable",
        eol_patch_fn,
        marker="allReactionsAvailable = UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()",
    )
    _eol_replace(
        react_layout,
        "        if (type == TYPE_TAGS && !UserConfig.getInstance(currentAccount).isPremium()) {\n            showExpandableReactions = false;",
        "        if (type == TYPE_TAGS && !UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n            showExpandableReactions = false;",
        "ReactionsContainerLayout.java TYPE_TAGS showExpandableReactions",
        eol_patch_fn,
        marker="if (type == TYPE_TAGS && !UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )
    _eol_replace(
        react_layout,
        "        if (type != TYPE_TAGS || UserConfig.getInstance(currentAccount).isPremium()) {",
        "        if (type != TYPE_TAGS || UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {",
        "ReactionsContainerLayout.java TYPE_TAGS populate recent and enabled emojis",
        eol_patch_fn,
        marker="if (type != TYPE_TAGS || UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )
    _eol_replace(
        react_layout,
        "        if (UserConfig.getInstance(currentAccount).isPremium()) {\n            return;\n        }\n        try {\n            for (int i = 0; i < reactions.size(); i++) {\n                if (reactions.get(i).premium) {",
        "        if (UserConfig.getInstance(currentAccount).isPremium() || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n            return;\n        }\n        try {\n            for (int i = 0; i < reactions.size(); i++) {\n                if (reactions.get(i).premium) {",
        "ReactionsContainerLayout.java TYPE_TAGS keep all available reactions unlocked",
        eol_patch_fn,
        marker="UserConfig.getInstance(currentAccount).isPremium() || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )
    _eol_replace(
        react_layout,
        (
            "            final boolean userIsPremium = UserConfig.getInstance(currentAccount).isPremium();\n"
            "            isLocked = type == TYPE_TAGS && !userIsPremium || type == TYPE_MESSAGE_EFFECTS && react.premium && !userIsPremium;"
        ),
        (
            "            final boolean userIsPremium = UserConfig.getInstance(currentAccount).isPremium();\n"
            "            final boolean colgramTagsUnlocked = type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "            isLocked = type == TYPE_TAGS && !userIsPremium && !colgramTagsUnlocked || type == TYPE_MESSAGE_EFFECTS && react.premium && !userIsPremium;"
        ),
        "ReactionsContainerLayout.java TYPE_TAGS unlock holder padlock",
        eol_patch_fn,
        marker="colgramTagsUnlocked",
    )

    # D. SharedMediaLayout.java (13 + SavedMessagesSearchAdapter local short-circuit)
    _eol_replace(
        shared_media,
        "                        searchItemIcon.setIcon(hasFilters() && profileActivity.getUserConfig().isPremium() ? R.drawable.navbar_search_tag : R.drawable.outline_header_search, notify);",
        "                        searchItemIcon.setIcon(hasFilters() && (profileActivity.getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) ? R.drawable.navbar_search_tag : R.drawable.outline_header_search, notify);",
        "SharedMediaLayout.java unlock navbar_search_tag icon",
        eol_patch_fn,
        marker="hasFilters() && (profileActivity.getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())",
    )
    _eol_replace(
        shared_media,
        (
            "                    updateMessages(true);\n"
            "                    AndroidUtilities.runOnUIThread(request, 540);\n"
            "                }, false);"
        ),
        (
            "                    if (!UserConfig.getInstance(currentAccount).isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "                        count = cachedMessages.size();\n"
            "                        endReached = true;\n"
            "                        loading = false;\n"
            "                        reqId = -1;\n"
            "                        updateMessages(true);\n"
            "                        return;\n"
            "                    }\n"
            "                    updateMessages(true);\n"
            "                    AndroidUtilities.runOnUIThread(request, 540);\n"
            "                }, false);"
        ),
        "SharedMediaLayout.java SavedMessagesSearchAdapter local-only tag search",
        eol_patch_fn,
        marker="if (!UserConfig.getInstance(currentAccount).isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n                        count = cachedMessages.size();",
    )

    # E. MessageObject.java (14: allow >= 3 tags per message in Saved Messages)
    _mc_rx_path = os.path.join(os.path.dirname(msg_obj), "MessagesController.java")
    _mc_rx_src = open(_mc_rx_path, "r", encoding="utf-8", errors="ignore").read() if os.path.isfile(_mc_rx_path) else ""
    _mo_rx_expr = (
        "MessagesController.getInstance(currentAccount).config.reactionsUserMaxPremium.get()"
        if "config.reactionsUserMaxPremium.get()" in _mc_rx_src
        else "MessagesController.getInstance(currentAccount).reactionsUserMaxPremium"
    )
    _eol_replace(
        msg_obj,
        "        int maxReactionsCount = MessagesController.getInstance(currentAccount).getMaxUserReactionsCount();",
        (
            "        int maxReactionsCount = MessagesController.getInstance(currentAccount).getMaxUserReactionsCount();\n"
            "        if (getDialogId() == UserConfig.getInstance(currentAccount).getClientUserId() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            f"            maxReactionsCount = Math.max(maxReactionsCount, Math.max(3, {_mo_rx_expr}));\n"
            "        }"
        ),
        "MessageObject.java allow >=3 tags per Saved Message",
        eol_patch_fn,
        marker=f"Math.max(3, {_mo_rx_expr})",
    )

    # F. MessagesStorage.java — hydration (getMessages, putMessagesInternal, searchSavedByTag), prune, and onReactionsUpdate null-past fix
    _eol_replace(
        ms_path,
        (
            "                        res.messages.add(message);\n\n"
            "                        addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, animatedEmojiToLoad);"
        ),
        (
            "                        if (dialogId == currentUserId) {\n"
            "                            org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, dialogId, message);\n"
            "                        }\n"
            "                        res.messages.add(message);\n\n"
            "                        addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, animatedEmojiToLoad);"
        ),
        "MessagesStorage.java getMessages hydrate local tags",
        eol_patch_fn,
        marker="ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, dialogId, message);\n                        }\n                        res.messages.add(message);",
    )
    _eol_replace(
        ms_path,
        (
            "                    for (int a = 0; a < count; a++) {\n"
            "                        TLRPC.Message message = messages.messages.get(a);\n"
            "                        if (lastMessageId == null && message != null || lastMessageId != null && lastMessageId < message.id) {"
        ),
        (
            "                    for (int a = 0; a < count; a++) {\n"
            "                        TLRPC.Message message = messages.messages.get(a);\n"
            "                        if (self && message != null) {\n"
            "                            org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, dialogId, message);\n"
            "                        }\n"
            "                        if (lastMessageId == null && message != null || lastMessageId != null && lastMessageId < message.id) {"
        ),
        "MessagesStorage.java putMessagesInternal hydrate local tags before bindMessageTags",
        eol_patch_fn,
        marker="if (self && message != null) {\n                            org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage",
    )
    _eol_replace(
        ms_path,
        (
            "            if (getUserConfig().getClientUserId() == dialogId) {\n"
            '                database.executeFast(String.format(Locale.US, "DELETE FROM tag_message_id WHERE mid IN(%s)", TextUtils.join(",", messages))).stepThis().dispose();\n'
            "            }"
        ),
        (
            "            if (getUserConfig().getClientUserId() == dialogId) {\n"
            '                database.executeFast(String.format(Locale.US, "DELETE FROM tag_message_id WHERE mid IN(%s)", TextUtils.join(",", messages))).stepThis().dispose();\n'
            "                org.colgram.core.ColgramSavedTagsStore.pruneDeletedMessages(ApplicationLoader.applicationContext, currentAccount, messages);\n"
            "            }"
        ),
        "MessagesStorage.java pruneDeletedMessages in Saved Messages",
        eol_patch_fn,
        marker="ColgramSavedTagsStore.pruneDeletedMessages(",
    )
    _eol_replace(
        ms_path,
        (
            "                ArrayList<MessageObject> messageObjects = new ArrayList<>();\n"
            "                while (cursor.next()) {\n"
            "                    long group_id = cursor.longValue(2);\n"
            "                    if (group_id != 0 && includeGroups) {\n"
            '                        cursor_groups = database.queryFinalized("SELECT data, replydata, group_id FROM messages_v2 WHERE uid = ? AND group_id = ? ORDER BY mid DESC", selfId, group_id);\n'
            "                        ArrayList<MessageObject> groupmessages = new ArrayList<>();\n"
            "                        while (cursor_groups.next()) {\n"
            "                            NativeByteBuffer data = cursor_groups.byteBufferValue(0);\n"
            "                            TLRPC.Message groupmessage = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                            groupmessage.readAttachPath(data, selfId);\n"
            "                            data.reuse();\n"
            "                            addUsersAndChatsFromMessage(groupmessage, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                            MessageObject messageObject = new MessageObject(currentAccount, groupmessage, null, null, null, null, null, true, true, 0, false, false, true);\n"
            "                            if (groupmessage.reactions != null) {\n"
            "                                messageObject.isPrimaryGroupMessage = true;\n"
            "                            }\n"
            "                            groupmessages.add(messageObject);\n"
            "                        }\n"
            "                        cursor_groups.dispose();\n"
            "                        messageObjects.addAll(groupmessages);\n"
            "                    } else {\n"
            "                        NativeByteBuffer data = cursor.byteBufferValue(0);\n"
            "                        if (data == null) continue;\n"
            "                        TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                        if (message != null) {\n"
            "                            message.readAttachPath(data, selfId);\n"
            "                            data.reuse();\n"
            "                            addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                            if (message.reply_to != null && (message.reply_to.reply_to_msg_id != 0 || message.reply_to.reply_to_random_id != 0)) {\n"
            "                                if (!cursor.isNull(1)) {\n"
            "                                    data = cursor.byteBufferValue(1);\n"
            "                                    if (data != null) {\n"
            "                                        message.replyMessage = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                                        message.replyMessage.readAttachPath(data, selfId);\n"
            "                                        data.reuse();\n"
            "                                        if (message.replyMessage != null) {\n"
            "                                            addUsersAndChatsFromMessage(message.replyMessage, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                                        }\n"
            "                                    }\n"
            "                                }\n"
            "                            }\n"
            "                            MessageObject messageObject = new MessageObject(currentAccount, message, null, null, null, null, null, true, true, 0, false, false, true);\n"
            "                            messageObjects.add(messageObject);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                cursor.dispose();"
        ),
        (
            "                ArrayList<MessageObject> messageObjects = new ArrayList<>();\n"
            "                ArrayList<Integer> colgramFoundMids = new ArrayList<>();\n"
            "                while (cursor.next()) {\n"
            "                    long group_id = cursor.longValue(2);\n"
            "                    if (group_id != 0 && includeGroups) {\n"
            '                        cursor_groups = database.queryFinalized("SELECT data, replydata, group_id FROM messages_v2 WHERE uid = ? AND group_id = ? ORDER BY mid DESC", selfId, group_id);\n'
            "                        ArrayList<MessageObject> groupmessages = new ArrayList<>();\n"
            "                        while (cursor_groups.next()) {\n"
            "                            NativeByteBuffer data = cursor_groups.byteBufferValue(0);\n"
            "                            TLRPC.Message groupmessage = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                            groupmessage.readAttachPath(data, selfId);\n"
            "                            data.reuse();\n"
            "                            org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, selfId, groupmessage);\n"
            "                            colgramFoundMids.add(groupmessage.id);\n"
            "                            addUsersAndChatsFromMessage(groupmessage, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                            MessageObject messageObject = new MessageObject(currentAccount, groupmessage, null, null, null, null, null, true, true, 0, false, false, true);\n"
            "                            if (groupmessage.reactions != null) {\n"
            "                                messageObject.isPrimaryGroupMessage = true;\n"
            "                            }\n"
            "                            groupmessages.add(messageObject);\n"
            "                        }\n"
            "                        cursor_groups.dispose();\n"
            "                        messageObjects.addAll(groupmessages);\n"
            "                    } else {\n"
            "                        NativeByteBuffer data = cursor.byteBufferValue(0);\n"
            "                        if (data == null) continue;\n"
            "                        TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                        if (message != null) {\n"
            "                            message.readAttachPath(data, selfId);\n"
            "                            data.reuse();\n"
            "                            org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, selfId, message);\n"
            "                            colgramFoundMids.add(message.id);\n"
            "                            addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                            if (message.reply_to != null && (message.reply_to.reply_to_msg_id != 0 || message.reply_to.reply_to_random_id != 0)) {\n"
            "                                if (!cursor.isNull(1)) {\n"
            "                                    data = cursor.byteBufferValue(1);\n"
            "                                    if (data != null) {\n"
            "                                        message.replyMessage = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                                        message.replyMessage.readAttachPath(data, selfId);\n"
            "                                        data.reuse();\n"
            "                                        if (message.replyMessage != null) {\n"
            "                                            addUsersAndChatsFromMessage(message.replyMessage, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                                        }\n"
            "                                    }\n"
            "                                }\n"
            "                            }\n"
            "                            MessageObject messageObject = new MessageObject(currentAccount, message, null, null, null, null, null, true, true, 0, false, false, true);\n"
            "                            messageObjects.add(messageObject);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                cursor.dispose();\n"
            "                if (org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && offset == 0) {\n"
            "                    ArrayList<Integer> colgramExtraIds = org.telegram.ui.ColgramNativeTagsBridge.mergeLocalTagIdsIntoSearch(currentAccount, topic_id, tag, colgramFoundMids);\n"
            "                    if (!colgramExtraIds.isEmpty()) {\n"
            "                        SQLiteCursor colgramCursor = null;\n"
            "                        try {\n"
            '                            String colgramQueryNorm = !TextUtils.isEmpty(query) ? LocaleController.getInstance().getTranslitString(query) : "";\n'
            '                            colgramCursor = database.queryFinalized("SELECT data, replydata, group_id FROM messages_v2 WHERE uid = " + selfId + " AND mid IN (" + TextUtils.join(",", colgramExtraIds) + ") ORDER BY mid DESC");\n'
            "                            while (colgramCursor.next()) {\n"
            "                                NativeByteBuffer data = colgramCursor.byteBufferValue(0);\n"
            "                                if (data == null) continue;\n"
            "                                TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);\n"
            "                                if (message != null) {\n"
            "                                    message.readAttachPath(data, selfId);\n"
            "                                    data.reuse();\n"
            "                                    if (!TextUtils.isEmpty(colgramQueryNorm)) {\n"
            '                                        String mt = LocaleController.getInstance().getTranslitString(message.message == null ? "" : message.message);\n'
            "                                        if (mt == null || !mt.contains(colgramQueryNorm)) {\n"
            "                                            continue;\n"
            "                                        }\n"
            "                                    }\n"
            "                                    org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, selfId, message);\n"
            "                                    addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, animatedEmojiToLoad);\n"
            "                                    MessageObject messageObject = new MessageObject(currentAccount, message, null, null, null, null, null, true, true, 0, false, false, true);\n"
            "                                    messageObjects.add(messageObject);\n"
            "                                }\n"
            "                            }\n"
            "                            java.util.Collections.sort(messageObjects, (a, b) -> Integer.compare(b.getId(), a.getId()));\n"
            "                        } finally {\n"
            "                            if (colgramCursor != null) {\n"
            "                                colgramCursor.dispose();\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                }"
        ),
        "MessagesStorage.java searchSavedByTag hydrate & union local tags",
        eol_patch_fn,
        marker="mergeLocalTagIdsIntoSearch(",
    )
    _eol_replace(
        ms_path,
        "                if (dialogId == selfId && pastReactions != null) {\n                    onReactionsUpdate(topicId, pastReactions, reactions);\n                }",
        "                if (dialogId == selfId && (pastReactions != null || reactions != null)) {\n                    onReactionsUpdate(topicId, pastReactions, reactions);\n                }",
        "MessagesStorage.java updateMessageReactions trigger onReactionsUpdate on first tag",
        eol_patch_fn,
        marker="if (dialogId == selfId && (pastReactions != null || reactions != null))",
    )
    _eol_replace(
        ms_path,
        (
            "    private void onReactionsUpdate(long topic_id, TLRPC.TL_messageReactions a, TLRPC.TL_messageReactions b) {\n"
            "        if (a == null || a.results == null || a != null && a.results != null && a.results.isEmpty() && b != null && b.results.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            LongSparseArray<ReactionsLayoutInBubble.VisibleReaction> oldTags = new LongSparseArray<>();\n"
            "            LongSparseArray<ReactionsLayoutInBubble.VisibleReaction> newTags = new LongSparseArray<>();\n"
            "            if (a != null && a.results != null && a.reactions_as_tags) {\n"
            "                for (int i = 0; i < a.results.size(); ++i) {\n"
            "                    ReactionsLayoutInBubble.VisibleReaction reaction = ReactionsLayoutInBubble.VisibleReaction.fromTL(a.results.get(i).reaction);\n"
            "                    oldTags.put(reaction.hash, reaction);\n"
            "                }\n"
            "            }\n"
            "            if (b != null && b.results != null && b.reactions_as_tags) {\n"
            "                for (int i = 0; i < b.results.size(); ++i) {\n"
            "                    ReactionsLayoutInBubble.VisibleReaction reaction = ReactionsLayoutInBubble.VisibleReaction.fromTL(b.results.get(i).reaction);\n"
            "                    newTags.put(reaction.hash, reaction);\n"
            "                }\n"
            "            }"
        ),
        (
            "    private void onReactionsUpdate(long topic_id, TLRPC.TL_messageReactions a, TLRPC.TL_messageReactions b) {\n"
            "        if ((a == null || a.results == null || a.results.isEmpty()) && (b == null || b.results == null || b.results.isEmpty())) {\n"
            "            return;\n"
            "        }\n"
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            LongSparseArray<ReactionsLayoutInBubble.VisibleReaction> oldTags = new LongSparseArray<>();\n"
            "            LongSparseArray<ReactionsLayoutInBubble.VisibleReaction> newTags = new LongSparseArray<>();\n"
            "            if (a != null && a.results != null && a.reactions_as_tags) {\n"
            "                for (int i = 0; i < a.results.size(); ++i) {\n"
            "                    ReactionsLayoutInBubble.VisibleReaction reaction = ReactionsLayoutInBubble.VisibleReaction.fromTL(a.results.get(i).reaction);\n"
            "                    if (reaction != null) oldTags.put(reaction.hash, reaction);\n"
            "                }\n"
            "            }\n"
            "            if (b != null && b.results != null && b.reactions_as_tags) {\n"
            "                for (int i = 0; i < b.results.size(); ++i) {\n"
            "                    ReactionsLayoutInBubble.VisibleReaction reaction = ReactionsLayoutInBubble.VisibleReaction.fromTL(b.results.get(i).reaction);\n"
            "                    if (reaction != null) newTags.put(reaction.hash, reaction);\n"
            "                }\n"
            "            }"
        ),
        "MessagesStorage.java onReactionsUpdate handle null pastReactions",
        eol_patch_fn,
        marker=("if ((a == null || a.results == null || a.results.isEmpty()) && (b == null || b.results == null || b.results.isEmpty()))", "SavedReactionsUpdate pair = reactionUpdates.get(i);"),
    )

    # G. MessagesController.java — processLoadedMessages hydrate, getSavedTagName/Count/Rename/Fetch symbiosis
    _eol_replace(
        mc_path,
        (
            "            final TLRPC.Message message = messagesRes.messages.get(a);\n"
            "            message.dialog_id = dialogId;"
        ),
        (
            "            final TLRPC.Message message = messagesRes.messages.get(a);\n"
            "            message.dialog_id = dialogId;\n"
            "            if (dialogId == getUserConfig().getClientUserId()) {\n"
            "                org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage(currentAccount, dialogId, message);\n"
            "            }"
        ),
        "MessagesController.java processLoadedMessages hydrate local tags",
        eol_patch_fn,
        marker="if (dialogId == getUserConfig().getClientUserId()) {\n                org.telegram.ui.ColgramNativeTagsBridge.mergeIntoMessage",
    )
    _eol_replace(
        mc_path,
        (
            "    public String getSavedTagName(ReactionsLayoutInBubble.VisibleReaction reaction) {\n"
            "        if (reactionTags == null) {\n"
            "            return null;\n"
            "        }"
        ),
        (
            "    public String getSavedTagName(ReactionsLayoutInBubble.VisibleReaction reaction) {\n"
            "        if (reaction != null && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "            String colgramLabel = org.colgram.core.ColgramSavedTagsStore.getTagLabel(currentAccount, org.telegram.ui.ColgramNativeTagsBridge.visibleReactionToKey(reaction));\n"
            "            if (!TextUtils.isEmpty(colgramLabel)) {\n"
            "                return colgramLabel;\n"
            "            }\n"
            "        }\n"
            "        if (reactionTags == null) {\n"
            "            return null;\n"
            "        }"
        ),
        "MessagesController.java getSavedTagName(VisibleReaction) local label fallback",
        eol_patch_fn,
        marker="ColgramNativeTagsBridge.visibleReactionToKey(reaction)",
    )
    _eol_replace(
        mc_path,
        (
            "    public int getSavedTagCount(long topic_id, ReactionsLayoutInBubble.VisibleReaction reaction) {\n"
            "        if (reactionTags == null) {\n"
            "            return 0;\n"
            "        }\n"
            "        TLRPC.TL_messages_savedReactionsTags tags = reactionTags.get(topic_id);\n"
            "        if (tags == null) return 0;\n"
            "        for (int i = 0; i < tags.tags.size(); ++i) {\n"
            "            if (reaction.isSame(tags.tags.get(i).reaction)) {\n"
            "                return tags.tags.get(i).count;\n"
            "            }\n"
            "        }\n"
            "        return 0;\n"
            "    }"
        ),
        (
            "    public int getSavedTagCount(long topic_id, ReactionsLayoutInBubble.VisibleReaction reaction) {\n"
            "        int best = 0;\n"
            "        if (reactionTags != null && reaction != null) {\n"
            "            TLRPC.TL_messages_savedReactionsTags tags = reactionTags.get(topic_id);\n"
            "            if (tags != null && tags.tags != null) {\n"
            "                for (int i = 0; i < tags.tags.size(); ++i) {\n"
            "                    if (reaction.isSame(tags.tags.get(i).reaction)) {\n"
            "                        best = Math.max(best, tags.tags.get(i).count);\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        if (reaction != null && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "            String key = org.telegram.ui.ColgramNativeTagsBridge.visibleReactionToKey(reaction);\n"
            "            if (!TextUtils.isEmpty(key)) {\n"
            "                java.util.List<org.colgram.core.ColgramSavedTagsStore.TagCount> local = org.colgram.core.ColgramSavedTagsStore.getTagCounts(currentAccount, topic_id);\n"
            "                for (int i = 0; i < local.size(); i++) {\n"
            "                    if (key.equals(local.get(i).emoji)) {\n"
            "                        best = Math.max(best, local.get(i).count);\n"
            "                        break;\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        return best;\n"
            "    }"
        ),
        "MessagesController.java getSavedTagCount local count fallback",
        eol_patch_fn,
        marker="ColgramSavedTagsStore.getTagCounts(currentAccount, topic_id)",
    )
    _eol_replace(
        mc_path,
        (
            "    public String getSavedTagName(TLRPC.Reaction reaction) {\n"
            "        if (reactionTags == null) {\n"
            "            return null;\n"
            "        }"
        ),
        (
            "    public String getSavedTagName(TLRPC.Reaction reaction) {\n"
            "        if (reaction != null && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "            String colgramLabel = org.colgram.core.ColgramSavedTagsStore.getTagLabel(currentAccount, org.telegram.ui.ColgramNativeTagsBridge.reactionToKey(reaction));\n"
            "            if (!TextUtils.isEmpty(colgramLabel)) {\n"
            "                return colgramLabel;\n"
            "            }\n"
            "        }\n"
            "        if (reactionTags == null) {\n"
            "            return null;\n"
            "        }"
        ),
        "MessagesController.java getSavedTagName(TLRPC.Reaction) local label fallback",
        eol_patch_fn,
        marker="ColgramNativeTagsBridge.reactionToKey(reaction)",
    )
    _eol_replace(
        mc_path,
        (
            "    public void renameSavedReactionTag(ReactionsLayoutInBubble.VisibleReaction reaction, String name) {\n"
            "        if (reactionTags == null) {\n"
            "            return;\n"
            "        }"
        ),
        (
            "    public void renameSavedReactionTag(ReactionsLayoutInBubble.VisibleReaction reaction, String name) {\n"
            "        if (reaction != null && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "            org.colgram.core.ColgramSavedTagsStore.setTagLabel(\n"
            "                    ApplicationLoader.applicationContext,\n"
            "                    currentAccount,\n"
            "                    org.telegram.ui.ColgramNativeTagsBridge.visibleReactionToKey(reaction),\n"
            "                    name);\n"
            "        }\n"
            "        if (reactionTags == null) {\n"
            "            if (!org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "                return;\n"
            "            }\n"
            "            reactionTags = new LongSparseArray<>();\n"
            "        }"
        ),
        "MessagesController.java renameSavedReactionTag local store persistence",
        eol_patch_fn,
        marker="ColgramSavedTagsStore.setTagLabel(",
    )
    _upgrade_or_patch(
        mc_path,
        [
            (
                "            if (!TextUtils.isEmpty(name)) {\n"
                "                tag.title = name;\n"
                "            }\n"
                "            tag.count = 1;\n"
                "            tags.tags.add(tag);\n"
                "            changed = true;\n"
                "        }\n"
                "        if (changed) {\n"
                "            TLMethod_messages_updateSavedReactionTag req = new TLMethod_messages_updateSavedReactionTag();\n"
                "            req.reaction = reaction.toTLReaction();\n"
                "            if (!TextUtils.isEmpty(name)) {\n"
                "                req.title = name;\n"
                "            }\n"
                "            getConnectionsManager().sendRequest(req, null);"
            ),
        ],
        (
            "            if (!TextUtils.isEmpty(name)) {\n"
            "                tag.title = name;\n"
            "            }\n"
            "            tag.count = 1;\n"
            "            tags.tags.add(tag);\n"
            "            changed = true;\n"
            "        }\n"
            "        if (changed) {\n"
            "            TLRPC.TL_messages_updateSavedReactionTag req = new TLRPC.TL_messages_updateSavedReactionTag();\n"
            "            req.reaction = reaction.toTLReaction();\n"
            "            if (!TextUtils.isEmpty(name)) {\n"
            "                req.flags |= 1;\n"
            "                req.title = name;\n"
            "            }\n"
            "            getConnectionsManager().sendRequest(req, null);"
        ),
        (
            "            if (!TextUtils.isEmpty(name)) {\n"
            "                tag.flags |= 1;\n"
            "                tag.title = name;\n"
            "            }\n"
            "            tag.count = 1;\n"
            "            tags.tags.add(tag);\n"
            "            changed = true;\n"
            "        }\n"
            "        if (changed) {\n"
            "            if (getUserConfig().isPremium()) {\n"
            "                TLMethod_messages_updateSavedReactionTag req = new TLMethod_messages_updateSavedReactionTag();\n"
            "                req.reaction = reaction.toTLReaction();\n"
            "                if (!TextUtils.isEmpty(name)) {\n"
            "                    req.title = name;\n"
            "                }\n"
            "                getConnectionsManager().sendRequest(req, null);\n"
            "            }"
        ),
        "MessagesController.java renameSavedReactionTag gate RPC on isPremium()",
        eol_patch_fn,
        marker=("if (getUserConfig().isPremium()) {\n                TLRPC.TL_messages_updateSavedReactionTag req =", "if (getUserConfig().isPremium()) {\n                TLMethod_messages_updateSavedReactionTag req ="),
    )
    _eol_replace(
        mc_path,
        (
            "        if (loadingReactionTags != null && loadingReactionTags.contains(topic_id) && !force) {\n"
            "            if (reactionTags == null) return null;\n"
            "            return reactionTags.get(topic_id);\n"
            "        }"
        ),
        (
            "        if (loadingReactionTags != null && loadingReactionTags.contains(topic_id) && !force) {\n"
            "            TLRPC.TL_messages_savedReactionsTags cached = reactionTags != null ? reactionTags.get(topic_id) : null;\n"
            "            return org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(currentAccount, topic_id, cached);\n"
            "        }"
        ),
        "MessagesController.java getSavedReactionTags merge cached return",
        eol_patch_fn,
        marker="ColgramNativeTagsBridge.mergeIntoSavedReactionTags(currentAccount, topic_id, cached)",
    )
    _upgrade_or_patch(
        mc_path,
        [
            (
                "                if (finalResult instanceof TLGen_messages_SavedReactionTags_savedReactionTags) {\n"
                "                    reactionTags.put(topic_id, (TLGen_messages_SavedReactionTags_savedReactionTags) finalResult);\n"
                "                    getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
                "                }\n\n"
                "                TLMethod_messages_getSavedReactionTags req = new TLMethod_messages_getSavedReactionTags();\n"
                "                if (finalResult instanceof TLGen_messages_SavedReactionTags_savedReactionTags) {\n"
                "                    req.hash = finalResult.hash;\n"
                "                }\n"
                "                if (topic_id != 0) {\n"
                "                    req.peer = getInputPeer(topic_id);\n"
                "                }\n"
                "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                    if (res instanceof TLGen_messages_SavedReactionTags_savedReactionTags) {\n"
                "                        TLGen_messages_SavedReactionTags_savedReactionTags tags = (TLGen_messages_SavedReactionTags_savedReactionTags) res;\n"
                "                        reactionTags.put(topic_id, tags);\n"
                "                        getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
                "                        saveSavedReactionsTags(topic_id, tags);\n"
                "                    } else if (res instanceof TLGen_messages_SavedReactionTags_savedReactionTagsNotModified && finalResult == null && req.hash == 0) {\n"
                "                        TLGen_messages_SavedReactionTags_savedReactionTags emptyTags = new TLGen_messages_SavedReactionTags_savedReactionTags();\n"
                "                        reactionTags.put(topic_id, emptyTags);\n"
                "                        getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
                "                        saveSavedReactionsTags(topic_id, emptyTags);\n"
                "                    }\n"
                "                }));"
            ),
        ],
        (
            "                if (finalResult instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                    reactionTags.put(topic_id, (TLRPC.TL_messages_savedReactionsTags) finalResult);\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                }\n\n"
            "                TLRPC.TL_messages_getSavedReactionTags req = new TLRPC.TL_messages_getSavedReactionTags();\n"
            "                if (finalResult instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                    req.hash = finalResult.hash;\n"
            "                }\n"
            "                if (topic_id != 0) {\n"
            "                    req.flags |= 1;\n"
            "                    req.peer = getInputPeer(topic_id);\n"
            "                }\n"
            "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (res instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                        TLRPC.TL_messages_savedReactionsTags tags = (TLRPC.TL_messages_savedReactionsTags) res;\n"
            "                        reactionTags.put(topic_id, tags);\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                        saveSavedReactionsTags(topic_id, tags);\n"
            "                    } else if (res instanceof TLRPC.TL_messages_savedReactionsTagsNotModified && finalResult == null && req.hash == 0) {\n"
            "                        TLRPC.TL_messages_savedReactionsTags emptyTags = new TLRPC.TL_messages_savedReactionsTags();\n"
            "                        reactionTags.put(topic_id, emptyTags);\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                        saveSavedReactionsTags(topic_id, emptyTags);\n"
            "                    }\n"
            "                }));"
        ),
        (
            "                TLRPC.TL_messages_savedReactionsTags mergedDb = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(\n"
            "                        currentAccount,\n"
            "                        topic_id,\n"
            "                        finalResult instanceof TLRPC.TL_messages_savedReactionsTags ? (TLRPC.TL_messages_savedReactionsTags) finalResult : null);\n"
            "                if (mergedDb != null) {\n"
            "                    reactionTags.put(topic_id, mergedDb);\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                }\n\n"
            "                TLRPC.TL_messages_getSavedReactionTags req = new TLRPC.TL_messages_getSavedReactionTags();\n"
            "                if (finalResult instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                    req.hash = finalResult.hash;\n"
            "                }\n"
            "                if (topic_id != 0) {\n"
            "                    req.peer = getInputPeer(topic_id);\n"
            "                }\n"
            "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (res instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                        TLRPC.TL_messages_savedReactionsTags tags = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(\n"
            "                                currentAccount, topic_id, (TLRPC.TL_messages_savedReactionsTags) res);\n"
            "                        reactionTags.put(topic_id, tags);\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                        saveSavedReactionsTags(topic_id, tags);\n"
            "                    } else if (res instanceof TLRPC.TL_messages_savedReactionsTagsNotModified) {\n"
            "                        TLRPC.TL_messages_savedReactionsTags baseTags = finalResult instanceof TLRPC.TL_messages_savedReactionsTags\n"
            "                                ? (TLRPC.TL_messages_savedReactionsTags) finalResult\n"
            "                                : reactionTags.get(topic_id);\n"
            "                        if (baseTags == null && req.hash == 0) {\n"
            "                            baseTags = new TLRPC.TL_messages_savedReactionsTags();\n"
            "                        }\n"
            "                        TLRPC.TL_messages_savedReactionsTags tags = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(\n"
            "                                currentAccount, topic_id, baseTags);\n"
            "                        if (tags != null) {\n"
            "                            reactionTags.put(topic_id, tags);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                            saveSavedReactionsTags(topic_id, tags);\n"
            "                        }\n"
            "                    } else if (err != null) {\n"
            "                        TLRPC.TL_messages_savedReactionsTags tags = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(\n"
            "                                currentAccount, topic_id, reactionTags.get(topic_id));\n"
            "                        if (tags != null) {\n"
            "                            reactionTags.put(topic_id, tags);\n"
            "                            getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                        }\n"
            "                    }\n"
            "                }));"
        ),
        "MessagesController.java getSavedReactionTags DB & server merge symbiosis",
        eol_patch_fn,
        marker=("TLRPC.TL_messages_savedReactionsTags mergedDb = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(", "TLGen_messages_SavedReactionTags_savedReactionTags mergedDb = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags("),
    )

    # H. SendMessagesHelper.java — Saved Messages local persistence (!isPremium short-circuit + PREMIUM_ACCOUNT_REQUIRED fallback)
    _eol_replace(
        smh_path,
        "        TLRPC.User colgramBotSelf = getUserConfig().getCurrentUser();",
        (
            "        if (org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && messageObject.getDialogId() == getUserConfig().getClientUserId()) {\n"
            "            if (!getUserConfig().isPremium()) {\n"
            "                org.telegram.ui.ColgramNativeTagsBridge.handleLocalSavedReaction(currentAccount, messageObject, visibleReactions, callback);\n"
            "                return;\n"
            "            }\n"
            "        }\n"
            "        TLRPC.User colgramBotSelf = getUserConfig().getCurrentUser();"
        ),
        "SendMessagesHelper.java sendReaction Saved Messages local persistence",
        eol_patch_fn,
        marker="ColgramNativeTagsBridge.handleLocalSavedReaction(currentAccount, messageObject, visibleReactions, callback);",
    )
    _eol_replace(
        smh_path,
        (
            "            if (response != null) {\n"
            "                getMessagesController().processUpdates((TLRPC.Updates) response, false);\n"
            "                if (callback != null) {\n"
            "                    AndroidUtilities.runOnUIThread(callback);\n"
            "                }\n"
            '            } else if (error != null && error.text != null && error.text.contains("BOT_METHOD_INVALID")) {'
        ),
        (
            "            if (response != null) {\n"
            "                if (org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && messageObject.getDialogId() == getUserConfig().getClientUserId()) {\n"
            "                    org.telegram.ui.ColgramNativeTagsBridge.syncServerReactionTags(currentAccount, messageObject, visibleReactions);\n"
            "                }\n"
            "                getMessagesController().processUpdates((TLRPC.Updates) response, false);\n"
            "                if (callback != null) {\n"
            "                    AndroidUtilities.runOnUIThread(callback);\n"
            "                }\n"
            '            } else if (error != null && error.text != null && error.text.contains("PREMIUM_ACCOUNT_REQUIRED") && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && messageObject.getDialogId() == getUserConfig().getClientUserId()) {\n'
            "                org.telegram.ui.ColgramNativeTagsBridge.handleLocalSavedReaction(currentAccount, messageObject, visibleReactions, callback);\n"
            '            } else if (error != null && error.text != null && error.text.contains("BOT_METHOD_INVALID")) {'
        ),
        "SendMessagesHelper.java sync server tags and handle PREMIUM_ACCOUNT_REQUIRED fallback",
        eol_patch_fn,
        marker='error.text.contains("PREMIUM_ACCOUNT_REQUIRED")',
    )

    # I. MediaDataController.java — local Saved Messages tag search short-circuit + search count & empty fix
    _eol_replace(
        mdc_path,
        (
            "    public int getSearchCount() {\n"
            "        if (searchServerResultMessages.isEmpty()) {\n"
            "            return Math.max(Math.max(messagesSearchCount[0] + messagesSearchCount[1], messagesLocalSearchCount), searchServerResultMessages.size());\n"
            "        }\n"
            "        return Math.max(messagesSearchCount[0] + messagesSearchCount[1], searchServerResultMessages.size());\n"
            "    }"
        ),
        (
            "    public int getSearchCount() {\n"
            "        if (searchServerResultMessages.isEmpty()) {\n"
            "            return Math.max(Math.max(messagesSearchCount[0] + messagesSearchCount[1], Math.max(messagesLocalSearchCount, searchResultMessages.size())), searchServerResultMessages.size());\n"
            "        }\n"
            "        return Math.max(messagesSearchCount[0] + messagesSearchCount[1], Math.max(searchResultMessages.size(), searchServerResultMessages.size()));\n"
            "    }"
        ),
        "MediaDataController.java getSearchCount include local tag searchResultMessages",
        eol_patch_fn,
        marker="Math.max(searchResultMessages.size(), searchServerResultMessages.size())",
    )
    _eol_replace(
        mdc_path,
        (
            "            getMessagesStorage().searchSavedByTag(reaction.toTLReaction(), lastReplyMessageId, query, 300, searchLocalResultMessages == null ? 0 : searchLocalResultMessages.size(), (messages, users, chats, emojis) -> {\n"
            "                if (currentReqId == lastReqId) {\n"
            "                    loadedPredirectedSearchLocal = messages.size() == predictedCount;\n"
            "                    loadingSearchLocal = false;\n"
            "                    getMessagesController().putUsers(users, true);\n"
            "                    getMessagesController().putChats(chats, true);\n"
            "                    AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).processDocuments(emojis);\n"
            "                    searchLocalResultMessages = messages;\n"
            "                    updateSearchResults();\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.chatSearchResultsAvailable, guid, 0, getMask(), dialogId, lastReturnedNum, getSearchCount(), true);\n"
            "                }\n"
            "            }, true);\n"
            "        }"
        ),
        (
            "            final boolean colgramLocalTagOnly = !getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "            getMessagesStorage().searchSavedByTag(reaction.toTLReaction(), lastReplyMessageId, query, 300, searchLocalResultMessages == null ? 0 : searchLocalResultMessages.size(), (messages, users, chats, emojis) -> {\n"
            "                if (currentReqId == lastReqId) {\n"
            "                    loadedPredirectedSearchLocal = colgramLocalTagOnly || messages.size() == predictedCount;\n"
            "                    loadingSearchLocal = false;\n"
            "                    getMessagesController().putUsers(users, true);\n"
            "                    getMessagesController().putChats(chats, true);\n"
            "                    AnimatedEmojiDrawable.getDocumentFetcher(currentAccount).processDocuments(emojis);\n"
            "                    searchLocalResultMessages = messages;\n"
            "                    if (colgramLocalTagOnly) {\n"
            "                        messagesLocalSearchCount = messages.size();\n"
            "                        messagesSearchEndReached[0] = true;\n"
            "                        messagesSearchEndReached[1] = true;\n"
            "                        loadingMoreSearchMessages = false;\n"
            "                    }\n"
            "                    updateSearchResults();\n"
            "                    int colgramFirstId = colgramLocalTagOnly && !searchResultMessages.isEmpty() ? searchResultMessages.get(0).getId() : 0;\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.chatSearchResultsAvailable, guid, colgramFirstId, getMask(), dialogId, lastReturnedNum, getSearchCount(), true);\n"
            "                }\n"
            "            }, true);\n"
            "            if (colgramLocalTagOnly) {\n"
            "                return;\n"
            "            }\n"
            "        }\n"
            "        if (isSaved && reaction != null && !getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "            messagesSearchEndReached[0] = true;\n"
            "            messagesSearchEndReached[1] = true;\n"
            "            loadingMoreSearchMessages = false;\n"
            "            int colgramCurId = !searchResultMessages.isEmpty() ? searchResultMessages.get(Math.min(lastReturnedNum, searchResultMessages.size() - 1)).getId() : 0;\n"
            "            getNotificationCenter().postNotificationName(NotificationCenter.chatSearchResultsAvailable, guid, colgramCurId, getMask(), dialogId, lastReturnedNum, getSearchCount(), jumpToMessage);\n"
            "            return;\n"
            "        }"
        ),
        "MediaDataController.java Saved Messages local tag search short-circuit",
        eol_patch_fn,
        marker="final boolean colgramLocalTagOnly = !getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();",
    )
    _eol_replace(
        mdc_path,
        "                            if (searchServerResultMessages.isEmpty()) {",
        "                            if (searchResultMessages.isEmpty()) {",
        "MediaDataController.java avoid server empty wiping local tag search results",
        eol_patch_fn,
        marker="if (searchResultMessages.isEmpty()) {\n                                getNotificationCenter().postNotificationName(NotificationCenter.chatSearchResultsAvailable, guid, 0, getMask(), (long) 0, 0, 0, jumpToMessage);",
    )


def _patch_premium_plus_features(repo_path: str, eol_patch_fn) -> None:
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    ui = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")

    # 9. MessagesController.java — ad-blocker short-circuit + noforwards bypass
    mc_path = os.path.join(msg_dir, "MessagesController.java")
    _eol_replace(
        mc_path,
        "    public boolean isChatNoForwards(TLRPC.Chat chat) {\n        if (chat == null) {\n            return false;\n        }",
        (
            "    public boolean isChatNoForwards(TLRPC.Chat chat) {\n"
            "        // colgram-premium-plus-mc-v1\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (chat == null) {\n"
            "            return false;\n"
            "        }"
        ),
        "MessagesController.isChatNoForwards bypass",
        eol_patch_fn,
        marker="// colgram-premium-plus-mc-v1",
    )
    _eol_replace(
        mc_path,
        "    public boolean isUserNoForwards(TLRPC.UserFull userFull) {\n        if (userFull == null) {\n            return false;\n        }",
        (
            "    public boolean isUserNoForwards(TLRPC.UserFull userFull) {\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled()) {\n"
            "            return false;\n"
            "        }\n"
            "        if (userFull == null) {\n"
            "            return false;\n"
            "        }"
        ),
        "MessagesController.isUserNoForwards bypass",
        eol_patch_fn,
    )
    _eol_replace(
        mc_path,
        (
            "    public SponsoredMessagesInfo getSponsoredMessages(long dialogId) {\n"
            "        SponsoredMessagesInfo info = sponsoredMessages.get(dialogId);"
        ),
        (
            "    public SponsoredMessagesInfo getSponsoredMessages(long dialogId) {\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled()) {\n"
            "            return null;\n"
            "        }\n"
            "        SponsoredMessagesInfo info = sponsoredMessages.get(dialogId);"
        ),
        "MessagesController.getSponsoredMessages ad-block",
        eol_patch_fn,
    )

    # 10. DialogsSearchAdapter.java — skip TL_contacts_getSponsoredPeers
    search_adapter = os.path.join(ui, "Adapters", "DialogsSearchAdapter.java")
    _eol_replace(
        search_adapter,
        "if (query == null || query.length() < 4 || UserConfig.getInstance(currentAccount).isPremium() && MessagesController.getInstance(currentAccount).isSponsoredDisabled()) {",
        "if (query == null || query.length() < 4 || org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled() || UserConfig.getInstance(currentAccount).isPremium() && MessagesController.getInstance(currentAccount).isSponsoredDisabled()) {",
        "DialogsSearchAdapter.java skip sponsored peers RPC",
        eol_patch_fn,
        marker="ColgramPremiumConfig.isBlockSponsoredAdsEnabled()",
    )

    # 11. ChatActivity.java — ad-block + noforwards bypass + 100% Native Saved Messages Tags Symbiosis
    chat_act = os.path.join(ui, "ChatActivity.java")

    def _strip_eol_variants(path: str, variants, label: str) -> None:
        if not os.path.isfile(path):
            return
        with open(path, "r", encoding="utf-8", errors="ignore", newline="") as _sf:
            _raw = _sf.read()
        _file_eol = "\r\n" if "\r\n" in _raw else "\n"
        _snorm = _raw.replace("\r\n", "\n")
        _changed = False
        for _v in variants:
            _vn = _v.replace("\r\n", "\n") if _v else ""
            if _vn and _vn in _snorm:
                _snorm = _snorm.replace(_vn, "")
                _changed = True
        if _changed:
            with open(path, "w", encoding="utf-8", newline="") as _sf_out:
                _sf_out.write(_snorm.replace("\n", _file_eol))

    # Strip any legacy duplicate Saved Tags UI (ColgramSavedTagsBarView / OPTION_COLGRAM_SAVED_TAG / custom bubble pills)
    _legacy_tag_fields_v2 = (
        "    // colgram-premium-plus-chat-v1\n"
        "    private ColgramSavedTagsBarView colgramSavedTagsBar;\n"
        "    private String colgramActiveSavedTagEmoji;\n"
        "    private boolean colgramSavedTagFiltered;\n"
        "    private org.colgram.core.ColgramSavedTagsStore.ChangeListener colgramSavedTagsListener;\n"
    )
    _legacy_tag_fields_v1 = (
        "    // colgram-premium-plus-chat-v1\n"
        "    private ColgramSavedTagsBarView colgramSavedTagsBar;\n"
        "    private String colgramActiveSavedTagEmoji;\n"
        "    private boolean colgramSavedTagFiltered;\n"
    )
    _legacy_listener_cleanup = (
        "        if (colgramSavedTagsListener != null) {\n"
        "            org.colgram.core.ColgramSavedTagsStore.removeListener(colgramSavedTagsListener);\n"
        "            colgramSavedTagsListener = null;\n"
        "        }\n"
    )
    _legacy_opt_const = "    public final static int OPTION_COLGRAM_SAVED_TAG = 9992;\n"
    _legacy_mount_v2 = (
        "        if (dialog_id == getUserConfig().getClientUserId() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
        "            colgramSavedTagsBar = new ColgramSavedTagsBarView(context, currentAccount);\n"
        "            colgramSavedTagsBar.setCallback(new ColgramSavedTagsBarView.Callback() {\n"
        "                @Override\n"
        "                public void onFilterChanged(String activeEmojiOrNull, java.util.List<Integer> matchingMsgIds) {\n"
        "                    colgramApplySavedTagFilter(activeEmojiOrNull, matchingMsgIds);\n"
        "                }\n"
        "                @Override\n"
        "                public void onJumpToMessage(int msgId) {\n"
        "                    scrollToMessageId(msgId, 0, true, 0, true, 0);\n"
        "                }\n"
        "                @Override\n"
        "                public void onAddTagClicked() {\n"
        "                    ColgramUiKit.showNotice(ChatActivity.this, R.drawable.msg_reactions,\n"
        '                            "Удерживайте сообщение -> «Тег (эмодзи)» для разметки", false);\n'
        "                }\n"
        "            });\n"
        "            topPanelLayout.addView(colgramSavedTagsBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44));\n"
        "            topPanelLayout.setPriority(colgramSavedTagsBar, 8);\n"
        "            topPanelLayout.setViewVisible(colgramSavedTagsBar, true, false);\n"
        "            colgramSavedTagsListener = acc -> {\n"
        "                if (acc == currentAccount) {\n"
        "                    AndroidUtilities.runOnUIThread(() -> {\n"
        "                        if (isFinishing()) return;\n"
        "                        if (colgramSavedTagsBar != null) colgramSavedTagsBar.rebuild();\n"
        "                        if (chatAdapter != null) chatAdapter.notifyDataSetChanged();\n"
        "                        if (chatListView != null) chatListView.requestLayout();\n"
        "                    });\n"
        "                }\n"
        "            };\n"
        "            org.colgram.core.ColgramSavedTagsStore.addListener(colgramSavedTagsListener);\n"
        "        }\n"
    )
    _legacy_mount_v1 = (
        "        if (dialog_id == getUserConfig().getClientUserId() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
        "            colgramSavedTagsBar = new ColgramSavedTagsBarView(context, currentAccount);\n"
        "            colgramSavedTagsBar.setCallback(new ColgramSavedTagsBarView.Callback() {\n"
        "                @Override\n"
        "                public void onFilterChanged(String activeEmojiOrNull, java.util.List<Integer> matchingMsgIds) {\n"
        "                    colgramApplySavedTagFilter(activeEmojiOrNull, matchingMsgIds);\n"
        "                }\n"
        "                @Override\n"
        "                public void onJumpToMessage(int msgId) {\n"
        "                    scrollToMessageId(msgId, 0, true, 0, true, 0);\n"
        "                }\n"
        "                @Override\n"
        "                public void onAddTagClicked() {\n"
        "                    ColgramUiKit.showNotice(ChatActivity.this, R.drawable.msg_reactions,\n"
        '                            "Удерживайте сообщение -> «Тег (эмодзи)» для разметки", false);\n'
        "                }\n"
        "            });\n"
        "            topPanelLayout.addView(colgramSavedTagsBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44));\n"
        "            topPanelLayout.setPriority(colgramSavedTagsBar, 8);\n"
        "            topPanelLayout.setViewVisible(colgramSavedTagsBar, true, false);\n"
        "        }\n"
    )
    _legacy_tag_filter_v2 = (
        "    private void colgramApplySavedTagFilter(String emoji, java.util.List<Integer> matchingIds) {\n"
        "        if (chatAdapter == null || chatListView == null) {\n"
        "            return;\n"
        "        }\n"
        "        if (emoji == null || emoji.isEmpty()) {\n"
        "            colgramActiveSavedTagEmoji = null;\n"
        "            if (colgramSavedTagFiltered) {\n"
        "                colgramSavedTagFiltered = false;\n"
        "                chatAdapter.isFiltered = false;\n"
        "                chatAdapter.filteredEndReached = false;\n"
        "                chatAdapter.filteredMessages.clear();\n"
        "                if (filteredMessagesDict != null) {\n"
        "                    filteredMessagesDict.clear();\n"
        "                }\n"
        "                updateVisibleRows();\n"
        "                chatAdapter.notifyDataSetChanged();\n"
        "            }\n"
        "            return;\n"
        "        }\n"
        "        colgramActiveSavedTagEmoji = emoji;\n"
        "        java.util.HashSet<Integer> idSet = new java.util.HashSet<>();\n"
        "        if (matchingIds != null) {\n"
        "            idSet.addAll(matchingIds);\n"
        "        }\n"
        "        if (filteredMessagesDict == null) {\n"
        "            filteredMessagesDict = new LongSparseArray<>();\n"
        "        } else {\n"
        "            filteredMessagesDict.clear();\n"
        "        }\n"
        "        chatAdapter.filteredMessages.clear();\n"
        "        for (int i = 0; i < messages.size(); i++) {\n"
        "            MessageObject m = messages.get(i);\n"
        "            if (m != null && !m.isDateObject && idSet.contains(m.getId())) {\n"
        "                chatAdapter.filteredMessages.add(m);\n"
        "                filteredMessagesDict.put(m.getId(), m);\n"
        "            }\n"
        "        }\n"
        "        if (chatAdapter.filteredMessages.isEmpty() && matchingIds != null && !matchingIds.isEmpty()) {\n"
        "            colgramSavedTagFiltered = false;\n"
        "            chatAdapter.isFiltered = false;\n"
        "            chatAdapter.filteredEndReached = false;\n"
        "            filteredMessagesDict.clear();\n"
        "            updateVisibleRows();\n"
        "            chatAdapter.notifyDataSetChanged();\n"
        "            scrollToMessageId(matchingIds.get(0), 0, true, 0, true, 0);\n"
        "            return;\n"
        "        }\n"
        "        colgramSavedTagFiltered = true;\n"
        "        chatAdapter.isFiltered = true;\n"
        "        chatAdapter.filteredEndReached = true;\n"
        "        updateVisibleRows();\n"
        "        chatAdapter.notifyDataSetChanged();\n"
        "    }\n\n"
    )
    _legacy_tag_filter_v1 = (
        "    private void colgramApplySavedTagFilter(String emoji, java.util.List<Integer> matchingIds) {\n"
        "        if (chatAdapter == null || chatListView == null) {\n"
        "            return;\n"
        "        }\n"
        "        if (emoji == null || emoji.isEmpty()) {\n"
        "            colgramActiveSavedTagEmoji = null;\n"
        "            if (colgramSavedTagFiltered) {\n"
        "                colgramSavedTagFiltered = false;\n"
        "                chatAdapter.isFiltered = false;\n"
        "                chatAdapter.filteredMessages.clear();\n"
        "                updateVisibleRows();\n"
        "                chatAdapter.notifyDataSetChanged();\n"
        "            }\n"
        "            return;\n"
        "        }\n"
        "        colgramActiveSavedTagEmoji = emoji;\n"
        "        java.util.HashSet<Integer> idSet = new java.util.HashSet<>();\n"
        "        if (matchingIds != null) {\n"
        "            idSet.addAll(matchingIds);\n"
        "        }\n"
        "        chatAdapter.filteredMessages.clear();\n"
        "        for (int i = 0; i < messages.size(); i++) {\n"
        "            MessageObject m = messages.get(i);\n"
        "            if (m != null && !m.isDateObject && idSet.contains(m.getId())) {\n"
        "                chatAdapter.filteredMessages.add(m);\n"
        "            }\n"
        "        }\n"
        "        if (chatAdapter.filteredMessages.isEmpty() && matchingIds != null && !matchingIds.isEmpty()) {\n"
        "            colgramSavedTagFiltered = false;\n"
        "            chatAdapter.isFiltered = false;\n"
        "            updateVisibleRows();\n"
        "            chatAdapter.notifyDataSetChanged();\n"
        "            scrollToMessageId(matchingIds.get(0), 0, true, 0, true, 0);\n"
        "            return;\n"
        "        }\n"
        "        colgramSavedTagFiltered = true;\n"
        "        chatAdapter.isFiltered = true;\n"
        "        updateVisibleRows();\n"
        "        chatAdapter.notifyDataSetChanged();\n"
        "    }\n\n"
    )
    _legacy_fill_menu = (
        "                if (dialog_id == getUserConfig().getClientUserId() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && selectedObject.getId() > 0 && !selectedObject.isSponsored()) {\n"
        '                    items.add("Тег (эмодзи)");\n'
        "                    options.add(OPTION_COLGRAM_SAVED_TAG);\n"
        "                    icons.add(R.drawable.msg_reactions);\n"
        "                }\n"
    )
    _legacy_case_v2 = (
        "            case OPTION_COLGRAM_SAVED_TAG: {\n"
        "                final MessageObject tagTarget = selectedObject;\n"
        "                selectedObject = null;\n"
        "                selectedObjectToEditCaption = null;\n"
        "                selectedObjectGroup = null;\n"
        "                if (tagTarget != null && getParentActivity() != null && tagTarget.getId() > 0) {\n"
        "                    ColgramUiKit.showEmojiTagPickerSheet(\n"
        "                            getParentActivity(), themeDelegate, currentAccount, tagTarget.getId(),\n"
        "                            () -> {\n"
        "                                if (colgramSavedTagsBar != null) colgramSavedTagsBar.rebuild();\n"
        "                                updateVisibleRows();\n"
        "                                if (chatAdapter != null) chatAdapter.notifyDataSetChanged();\n"
        "                                if (chatListView != null) chatListView.requestLayout();\n"
        "                            }\n"
        "                    );\n"
        "                }\n"
        "                return;\n"
        "            }\n"
    )
    _legacy_case_v1 = (
        "            case OPTION_COLGRAM_SAVED_TAG: {\n"
        "                final MessageObject tagTarget = selectedObject;\n"
        "                selectedObject = null;\n"
        "                selectedObjectToEditCaption = null;\n"
        "                selectedObjectGroup = null;\n"
        "                if (tagTarget != null && getParentActivity() != null && tagTarget.getId() > 0) {\n"
        "                    ColgramUiKit.showEmojiTagPickerSheet(\n"
        "                            getParentActivity(), themeDelegate, currentAccount, tagTarget.getId(),\n"
        "                            () -> {\n"
        "                                if (colgramSavedTagsBar != null) colgramSavedTagsBar.rebuild();\n"
        "                                if (chatListView != null) chatListView.invalidateViews();\n"
        "                            }\n"
        "                    );\n"
        "                }\n"
        "                return;\n"
        "            }\n"
    )
    _legacy_chat_delegate = (
        "        @Override\n"
        "        public void didPressColgramSavedTag(ChatMessageCell cell, String emoji) {\n"
        "            if (colgramSavedTagsBar != null && emoji != null && !emoji.isEmpty()) {\n"
        "                colgramSavedTagsBar.activateEmojiFilter(emoji);\n"
        "            }\n"
        "        }\n\n"
    )
    _strip_eol_variants(
        chat_act,
        (
            _legacy_tag_fields_v2,
            _legacy_tag_fields_v1,
            _legacy_listener_cleanup,
            _legacy_opt_const,
            _legacy_mount_v2,
            _legacy_mount_v1,
            _legacy_tag_filter_v2,
            _legacy_tag_filter_v1,
            _legacy_fill_menu,
            _legacy_case_v2,
            _legacy_case_v1,
            _legacy_chat_delegate,
        ),
        "ChatActivity.java strip legacy duplicate Saved Tags UI",
    )

    _eol_replace(
        chat_act,
        (
            "    private void forwardMessages(ArrayList<MessageObject> arrayList, boolean fromMyName, boolean hideCaption, boolean notify, int scheduleDate, long payStars) {\n"
            "        if (arrayList == null || arrayList.isEmpty()) {\n"
            "            return;\n"
            "        }"
        ),
        (
            "    private void forwardMessages(ArrayList<MessageObject> arrayList, boolean fromMyName, boolean hideCaption, boolean notify, int scheduleDate, long payStars) {\n"
            "        if (arrayList == null || arrayList.isEmpty()) {\n"
            "            return;\n"
            "        }\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && !fromMyName) {\n"
            "            for (int ci = 0; ci < arrayList.size(); ci++) {\n"
            "                MessageObject cm = arrayList.get(ci);\n"
            "                if (cm != null && ((cm.messageOwner != null && cm.messageOwner.noforwards) || (cm.getChatId() != 0 && getMessagesController().getChat(cm.getChatId()) != null && getMessagesController().getChat(cm.getChatId()).noforwards))) {\n"
            "                    fromMyName = true;\n"
            "                    break;\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        "ChatActivity.java noforwards resend bypass",
        eol_patch_fn,
        marker="org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && !fromMyName",
    )
    _eol_replace(
        chat_act,
        "        MessageObject obj = chatAdapter != null && chatAdapter.isFiltered ? filteredMessagesDict.get(mid) :  messagesDict[loadIndex].get(mid);",
        "        MessageObject obj = chatAdapter != null && chatAdapter.isFiltered ? (filteredMessagesDict != null ? filteredMessagesDict.get(mid) : null) : messagesDict[loadIndex].get(mid);",
        "ChatActivity.java null-safe filteredMessagesDict lookup",
        eol_patch_fn,
    )
    _upgrade_or_patch(
        chat_act,
        (
            "                        if (chatAdapter.isFiltered && !colgramSavedTagFiltered && searchingReaction != null && !messageObject.hasReaction(searchingReaction)) {",
            "                        if (chatAdapter.isFiltered && !messageObject.hasReaction(searchingReaction)) {",
        ),
        "                        if (chatAdapter.isFiltered && !messageObject.hasReaction(searchingReaction)) {",
        "                        if (chatAdapter.isFiltered && searchingReaction != null && !messageObject.hasReaction(searchingReaction)) {",
        "ChatActivity.java restore native searchingReaction filter update",
        eol_patch_fn,
        marker="if (chatAdapter.isFiltered && searchingReaction != null && !messageObject.hasReaction(searchingReaction)) {",
    )
    _eol_replace(
        chat_act,
        "        if (sponsoredMessagesAdded || chatMode != 0 || !ChatObject.isChannel(currentChat) && !UserObject.isBot(currentUser) || !forwardEndReached[0] || getUserConfig().isPremium() && getMessagesController().isSponsoredDisabled() || isReport()) {",
        "        if (sponsoredMessagesAdded || org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled() || chatMode != 0 || !ChatObject.isChannel(currentChat) && !UserObject.isBot(currentUser) || !forwardEndReached[0] || getUserConfig().isPremium() && getMessagesController().isSponsoredDisabled() || isReport()) {",
        "ChatActivity.java addSponsoredMessages ad-block",
        eol_patch_fn,
        marker="|| org.colgram.core.ColgramPremiumConfig.isBlockSponsoredAdsEnabled() || getUserConfig().isPremium()",
    )

    if os.path.isfile(chat_act):
        with open(chat_act, "r", encoding="utf-8", errors="ignore", newline="") as _cf:
            _cnorm = _cf.read().replace("\r\n", "\n")
        for _old_nf, _new_nf, _lbl in (
            (
                "boolean noforwards = !colgramUnlockMedia && (isPeerNoForwards() || message.messageOwner.noforwards || getDialogId() == UserObject.VERIFY);",
                "boolean noforwards = !colgramUnlockMedia && !(org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && getDialogId() != UserObject.VERIFY && !message.isExpiredStory()) && (isPeerNoForwards() || message.messageOwner.noforwards || getDialogId() == UserObject.VERIFY);",
                "ChatActivity.java fillMessageMenu noforwards bypass",
            ),
            (
                "boolean noforwards = isPeerNoForwards() || message.messageOwner.noforwards || getDialogId() == UserObject.VERIFY;",
                "boolean noforwards = !(org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && getDialogId() != UserObject.VERIFY && !message.isExpiredStory()) && (isPeerNoForwards() || message.messageOwner.noforwards || getDialogId() == UserObject.VERIFY);",
                "ChatActivity.java single-menu noforwards bypass",
            ),
            (
                "            final boolean noforwards = (\n                chatActivity != null && chatActivity.isPeerNoForwards() ||\n                selectedView != null && selectedView.getMessageObject() != null && selectedView.getMessageObject().messageOwner != null && selectedView.getMessageObject().messageOwner.noforwards\n            );",
                "            final boolean noforwards = !org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && (\n                chatActivity != null && chatActivity.isPeerNoForwards() ||\n                selectedView != null && selectedView.getMessageObject() != null && selectedView.getMessageObject().messageOwner != null && selectedView.getMessageObject().messageOwner.noforwards\n            );",
                "ChatActivity.java selection quote noforwards bypass",
            ),
            (
                "            return chatActivity == null || !(\n                chatActivity.getDialogId() < 0 && chatActivity.getMessagesController().isPeerNoForwards(chatActivity.getDialogId()) ||\n                selectedView != null && selectedView.getMessageObject() != null && (selectedView.getMessageObject().messageOwner != null && selectedView.getMessageObject().messageOwner.noforwards)\n            );",
                "            return chatActivity == null || org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() || !(\n                chatActivity.getDialogId() < 0 && chatActivity.getMessagesController().isPeerNoForwards(chatActivity.getDialogId()) ||\n                selectedView != null && selectedView.getMessageObject() != null && (selectedView.getMessageObject().messageOwner != null && selectedView.getMessageObject().messageOwner.noforwards)\n            );",
                "ChatActivity.java selection copy noforwards bypass",
            ),
            (
                "boolean noforwards = !org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia() && (isPeerNoForwards() || hasSelectedNoforwardsMessage());",
                "boolean noforwards = !org.colgram.core.ColgramHookHandler.shouldUnlockOneTimeMedia() && !org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && (isPeerNoForwards() || hasSelectedNoforwardsMessage());",
                "ChatActivity.java multiselect save noforwards bypass",
            ),
            (
                "boolean noforwards = isPeerNoForwards() || (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.noforwards);",
                "boolean noforwards = !org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && (isPeerNoForwards() || (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.noforwards));",
                "ChatActivity.java url copy noforwards bypass",
            ),
        ):
            if _old_nf in _cnorm:
                eol_patch_fn(chat_act, _old_nf, _new_nf, _lbl)
        # Second occurrence (mono-span url press at line 37203)
        if _cnorm.count("boolean noforwards = isPeerNoForwards() || (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.noforwards);") >= 2:
            eol_patch_fn(
                chat_act,
                "boolean noforwards = isPeerNoForwards() || (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.noforwards);",
                "boolean noforwards = !org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled() && (isPeerNoForwards() || (messageObject != null && messageObject.messageOwner != null && messageObject.messageOwner.noforwards));",
                "ChatActivity.java mono url copy noforwards bypass",
            )

    # 12. ChatMessageCell.java — strip any legacy duplicate Saved Tags custom bubble pills (use native ReactionsLayoutInBubble instead)
    cell_path = os.path.join(ui, "Cells", "ChatMessageCell.java")
    _legacy_cell_delegate = (
        "\n\n        default void didPressColgramSavedTag(ChatMessageCell cell, String emoji) {\n"
        "        }"
    )
    _legacy_cell_touch = (
        "        if (colgramCheckSavedTagTouch(event)) {\n"
        "            return true;\n"
        "        }\n"
    )
    _legacy_cell_measure = (
        "        // colgram-saved-tag-pills-v1\n"
        "        resultHeight += colgramSavedTagExtraHeight();\n"
    )
    _legacy_cell_helpers_prefix = (
        "\n\n    private final java.util.ArrayList<android.graphics.RectF> colgramTagHitRects = new java.util.ArrayList<>(4);\n"
        "    private final java.util.ArrayList<String> colgramTagHitEmojis = new java.util.ArrayList<>(4);\n"
        "    private Paint colgramTagBgPaint;\n"
        "    private android.text.TextPaint colgramTagTextPaint;\n\n"
        "    private int colgramSavedTagExtraHeight() {\n"
        "        if (currentMessageObject == null\n"
        "                || !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()\n"
        "                || currentMessageObject.getDialogId() != UserConfig.getInstance(currentAccount).getClientUserId()) {\n"
        "            return 0;\n"
        "        }\n"
        "        java.util.List<String> tags = org.colgram.core.ColgramSavedTagsStore.getTags(currentAccount, currentMessageObject.getId());\n"
        "        return tags.isEmpty() ? 0 : dp(26);\n"
        "    }\n\n"
        "    private boolean colgramCheckSavedTagTouch(MotionEvent event) {\n"
        "        if (colgramTagHitRects.isEmpty() || delegate == null) return false;\n"
        "        int act = event.getAction();\n"
        "        if (act != MotionEvent.ACTION_DOWN && act != MotionEvent.ACTION_UP) return false;\n"
        "        float ex = getEventX(event);\n"
        "        float ey = getEventY(event);\n"
        "        for (int i = 0; i < colgramTagHitRects.size(); i++) {\n"
        "            if (colgramTagHitRects.get(i).contains(ex, ey)) {\n"
        "                if (act == MotionEvent.ACTION_UP && i < colgramTagHitEmojis.size()) {\n"
        "                    playSoundEffect(android.view.SoundEffectConstants.CLICK);\n"
        "                    delegate.didPressColgramSavedTag(this, colgramTagHitEmojis.get(i));\n"
        "                }\n"
        "                return true;\n"
        "            }\n"
        "        }\n"
        "        return false;\n"
        "    }\n\n"
        "    private void colgramDrawSavedTagPills(Canvas canvas) {\n"
        "        colgramTagHitRects.clear();\n"
        "        colgramTagHitEmojis.clear();\n"
        "        if (currentMessageObject == null\n"
        "                || !org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()\n"
        "                || currentMessageObject.getDialogId() != UserConfig.getInstance(currentAccount).getClientUserId()) {\n"
        "            return;\n"
        "        }\n"
        "        java.util.List<String> tags = org.colgram.core.ColgramSavedTagsStore.getTags(currentAccount, currentMessageObject.getId());\n"
        "        if (tags.isEmpty()) return;\n"
        "        if (colgramTagBgPaint == null) {\n"
        "            colgramTagBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);\n"
        "        }\n"
        "        if (colgramTagTextPaint == null) {\n"
        "            colgramTagTextPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);\n"
        "            colgramTagTextPaint.setTextSize(dp(12));\n"
        "        }\n"
        "        int accent = Theme.getColor(Theme.key_chat_inTimeText, resourcesProvider);\n"
        "        colgramTagBgPaint.setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 42));\n"
        "        colgramTagTextPaint.setColor(Theme.getColor(Theme.key_chat_messageTextIn, resourcesProvider));\n"
    )
    _legacy_draw_pills = (
        "        int maxShow = Math.min(3, tags.size());\n"
        "        float h = dp(20);\n"
        "        float yTop = Math.max(dp(4), getMeasuredHeight() - dp(23));\n"
        "        float xCursor = Math.max(dp(12), backgroundDrawableLeft);\n"
        "        for (int i = 0; i < maxShow; i++) {\n"
        "            String emoji = tags.get(i);\n"
        "            String label = (i == maxShow - 1 && tags.size() > maxShow)\n"
        '                    ? (emoji + " +" + (tags.size() - maxShow))\n'
        "                    : emoji;\n"
        "            float tw = colgramTagTextPaint.measureText(label);\n"
        "            float pillW = tw + dp(14);\n"
        "            android.graphics.RectF r = new android.graphics.RectF(xCursor, yTop, xCursor + pillW, yTop + h);\n"
        "            canvas.drawRoundRect(r, dp(10), dp(10), colgramTagBgPaint);\n"
        "            Paint.FontMetrics fm = colgramTagTextPaint.getFontMetrics();\n"
        "            float textY = r.centerY() - (fm.ascent + fm.descent) * 0.5f;\n"
        "            canvas.drawText(label, r.left + dp(7), textY, colgramTagTextPaint);\n"
        "            colgramTagHitRects.add(r);\n"
        "            colgramTagHitEmojis.add(emoji);\n"
        "            xCursor += pillW + dp(5);\n"
        "        }\n"
        "    }"
    )
    _new_draw_pills = (
        "        int maxShow = Math.min(3, tags.size());\n"
        "        float h = dp(20);\n"
        "        float yTop = Math.max(dp(4), getMeasuredHeight() - dp(23));\n"
        "        String[] labels = new String[maxShow];\n"
        "        float[] pillWidths = new float[maxShow];\n"
        "        float totalW = 0f;\n"
        "        for (int i = 0; i < maxShow; i++) {\n"
        "            String emoji = tags.get(i);\n"
        "            String label = (i == maxShow - 1 && tags.size() > maxShow)\n"
        '                    ? (emoji + " +" + (tags.size() - maxShow))\n'
        "                    : emoji;\n"
        "            labels[i] = label;\n"
        "            pillWidths[i] = colgramTagTextPaint.measureText(label) + dp(14);\n"
        "            totalW += pillWidths[i];\n"
        "            if (i + 1 < maxShow) totalW += dp(5);\n"
        "        }\n"
        "        float minLeft = dp(12);\n"
        "        float maxRight = Math.max(minLeft + dp(24), getMeasuredWidth() - dp(12));\n"
        "        float xCursor;\n"
        "        if (currentMessageObject.isOutOwner()) {\n"
        "            float rightAnchor = backgroundDrawableRight > minLeft ? Math.min(maxRight, backgroundDrawableRight) : maxRight;\n"
        "            xCursor = Math.max(minLeft, rightAnchor - totalW);\n"
        "        } else {\n"
        "            float leftAnchor = backgroundDrawableLeft > 0 ? Math.max(minLeft, backgroundDrawableLeft) : minLeft;\n"
        "            xCursor = Math.max(minLeft, Math.min(leftAnchor, maxRight - totalW));\n"
        "        }\n"
        "        for (int i = 0; i < maxShow; i++) {\n"
        "            if (xCursor >= maxRight) break;\n"
        "            String emoji = tags.get(i);\n"
        "            String label = labels[i];\n"
        "            float pillW = pillWidths[i];\n"
        "            float pillRight = Math.min(xCursor + pillW, maxRight);\n"
        "            android.graphics.RectF r = new android.graphics.RectF(xCursor, yTop, pillRight, yTop + h);\n"
        "            canvas.drawRoundRect(r, dp(10), dp(10), colgramTagBgPaint);\n"
        "            Paint.FontMetrics fm = colgramTagTextPaint.getFontMetrics();\n"
        "            float textY = r.centerY() - (fm.ascent + fm.descent) * 0.5f;\n"
        "            canvas.drawText(label, r.left + dp(7), textY, colgramTagTextPaint);\n"
        "            colgramTagHitRects.add(r);\n"
        "            colgramTagHitEmojis.add(emoji);\n"
        "            xCursor += pillW + dp(5);\n"
        "        }\n"
        "    }"
    )
    _strip_eol_variants(
        cell_path,
        (
            _legacy_cell_delegate,
            _legacy_cell_touch,
            _legacy_cell_measure,
            _legacy_cell_helpers_prefix + _new_draw_pills,
            _legacy_cell_helpers_prefix + _legacy_draw_pills,
            "        colgramDrawSavedTagPills(canvas);\n",
        ),
        "ChatMessageCell.java strip legacy duplicate Saved Tags pills",
    )

    # 12b. 100% Native Saved Messages Tags Symbiosis (gates + hydration + persistence + local search short-circuit)
    _patch_native_saved_tags_symbiosis(repo_path, eol_patch_fn)

    # 13. TranscribeButton.java — 3-tier local STT fallback without Premium paywall
    transcribe_path = os.path.join(ui, "Components", "TranscribeButton.java")
    _upgrade_or_patch(
        transcribe_path,
        (
            "            if ((premium || canTranscribeTrial(parent.getMessageObject())) && parent.getMessageObject().isSent()) {",
        ),
        "            if ((premium || canTranscribeTrial(parent.getMessageObject()) || useLocal(parent.getMessageObject())) && parent.getMessageObject().isSent()) {",
        "            if ((premium || org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() || canTranscribeTrial(parent.getMessageObject()) || useLocal(parent.getMessageObject())) && parent.getMessageObject().isSent()) {",
        "TranscribeButton.java onTap loading local STT bypass",
        eol_patch_fn,
        marker="org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() || canTranscribeTrial",
    )
    _eol_replace(
        transcribe_path,
        "            if (!premium && toOpen) {",
        "            if (!premium && !org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() && toOpen) {",
        "TranscribeButton.java onTap click local STT bypass",
        eol_patch_fn,
        marker="!premium && !org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() && toOpen",
    )
    _eol_replace(
        transcribe_path,
        "        if (UserConfig.getInstance(messageObject.currentAccount).isPremium()) {",
        "        if (UserConfig.getInstance(messageObject.currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()) {",
        "TranscribeButton.java showTranscribeLock local STT bypass",
        eol_patch_fn,
        marker="isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()",
    )
    _eol_replace(
        transcribe_path,
        (
            "            } else {\n"
            "                if (BuildVars.LOGS_ENABLED) {\n"
            '                    FileLog.d("sending Transcription request, msg_id=" + messageId + " dialog_id=" + dialogId);\n'
            "                }"
        ),
        (
            "            } else if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled() && org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeLocalFirst()) {\n"
            "                // colgram-local-stt-v1\n"
            "                colgramRunLocalStt(messageObject);\n"
            "            } else {\n"
            "                if (BuildVars.LOGS_ENABLED) {\n"
            '                    FileLog.d("sending Transcription request, msg_id=" + messageId + " dialog_id=" + dialogId);\n'
            "                }"
        ),
        "TranscribeButton.java local-first STT branch",
        eol_patch_fn,
        marker="// colgram-local-stt-v1",
    )
    _eol_replace(
        transcribe_path,
        (
            "                    } else {\n"
            "                        if (err != null && err.text != null) {\n"
            '                            if (err.text.startsWith("FLOOD_WAIT_")) {'
        ),
        (
            "                    } else {\n"
            "                        if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()) {\n"
            "                            colgramRunLocalStt(messageObject);\n"
            "                            return;\n"
            "                        }\n"
            "                        if (err != null && err.text != null) {\n"
            '                            if (err.text.startsWith("FLOOD_WAIT_")) {'
        ),
        "TranscribeButton.java local STT RPC fallback",
        eol_patch_fn,
        marker="colgramRunLocalStt(messageObject);\n                            return;",
    )
    _legacy_run_stt = (
        "                TLRPC.InputPeer peer = MessagesController.getInstance(account).getInputPeer(messageObject.messageOwner.peer_id);\n"
        "                long dialogId = DialogObject.getPeerDialogId(peer);\n"
        "                int messageId = messageObject.messageOwner.id;\n"
        "                TranscribeButton.openVideoTranscription(messageObject);\n"
        "                messageObject.messageOwner.voiceTranscriptionOpen = true;\n"
        "                messageObject.messageOwner.voiceTranscriptionFinal = true;\n"
        "                MessagesStorage.getInstance(account).updateMessageVoiceTranscription(dialogId, messageId, text, messageObject.messageOwner);\n"
        "                finishTranscription(messageObject, 0L, text);"
    )
    _new_run_stt = (
        "                if (messageObject.isRoundVideo()) {\n"
        "                    TranscribeButton.openVideoTranscription(messageObject);\n"
        "                }\n"
        "                messageObject.messageOwner.voiceTranscriptionOpen = true;\n"
        "                messageObject.messageOwner.voiceTranscriptionFinal = true;\n"
        "                finishTranscription(messageObject, 0L, text);"
    )
    _tr_norm = ""
    if os.path.isfile(transcribe_path):
        with open(transcribe_path, "r", encoding="utf-8", errors="ignore", newline="") as _trf:
            _tr_norm = _trf.read().replace("\r\n", "\n")
    if _legacy_run_stt in _tr_norm:
        eol_patch_fn(
            transcribe_path,
            _legacy_run_stt,
            _new_run_stt,
            "TranscribeButton.java colgramRunLocalStt round-video guard and single DB write",
        )
    else:
        _eol_replace(
            transcribe_path,
            "    public static boolean finishTranscription(MessageObject messageObject, long transcription_id, String text) {",
            (
                "    private static void colgramRunLocalStt(final MessageObject messageObject) {\n"
                "        if (messageObject == null || messageObject.messageOwner == null) return;\n"
                "        final int account = messageObject.currentAccount;\n"
                "        if (transcribeOperationsByDialogPosition == null) {\n"
                "            transcribeOperationsByDialogPosition = new HashMap<>();\n"
                "        }\n"
                "        transcribeOperationsByDialogPosition.put((Integer) reqInfoHash(messageObject), messageObject);\n"
                "        java.io.File path = org.telegram.messenger.FileLoader.getInstance(account).getPathToMessage(messageObject.messageOwner);\n"
                "        if (path == null || !path.isFile() || path.length() <= 0L) {\n"
                "            TLRPC.Document doc = messageObject.getDocument();\n"
                "            if (doc != null) {\n"
                "                org.telegram.messenger.FileLoader.getInstance(account).loadFile(doc, messageObject, org.telegram.messenger.FileLoader.PRIORITY_HIGH, 1);\n"
                "            }\n"
                "            if (transcribeOperationsByDialogPosition != null) {\n"
                "                transcribeOperationsByDialogPosition.remove((Integer) reqInfoHash(messageObject));\n"
                "            }\n"
                "            org.colgram.core.ColgramUiBridge.postNotice(org.telegram.messenger.ApplicationLoader.applicationContext,\n"
                '                    "Скачивание аудио", "Загружаю голосовое, нажмите ещё раз после загрузки", false);\n'
                "            AndroidUtilities.runOnUIThread(() ->\n"
                "                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.voiceTranscriptionUpdate, messageObject));\n"
                "            return;\n"
                "        }\n"
                "        org.colgram.core.ColgramLocalStt.transcribeFileAsync(org.telegram.messenger.ApplicationLoader.applicationContext, path, (ok, text, reason) -> {\n"
                "            AndroidUtilities.runOnUIThread(() -> {\n"
                "                if (transcribeOperationsByDialogPosition != null) {\n"
                "                    transcribeOperationsByDialogPosition.remove((Integer) reqInfoHash(messageObject));\n"
                "                }\n"
                "                if (!ok || TextUtils.isEmpty(text)) {\n"
                "                    org.colgram.core.ColgramUiBridge.postNotice(org.telegram.messenger.ApplicationLoader.applicationContext,\n"
                '                            "Озвучка -> Текст", reason != null ? reason : "Не удалось распознать речь локально", true);\n'
                "                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.voiceTranscriptionUpdate, messageObject);\n"
                "                    return;\n"
                "                }\n"
                + _new_run_stt + "\n"
                "            });\n"
                "        });\n"
                "    }\n\n"
                "    public static boolean finishTranscription(MessageObject messageObject, long transcription_id, String text) {"
            ),
            "TranscribeButton.java colgramRunLocalStt helper",
            eol_patch_fn,
            marker="private static void colgramRunLocalStt(",
        )

    # 14. TranslateController.java & TranslateAlert2.java — local keyless translator bypass, callback & debounce
    tc_path = os.path.join(msg_dir, "TranslateController.java")
    _eol_replace(
        tc_path,
        (
            "    public boolean isFeatureAvailable() {\n"
            "        return isChatTranslateEnabled() && UserConfig.getInstance(currentAccount).isPremium();\n"
            "    }"
        ),
        (
            "    public boolean isFeatureAvailable() {\n"
            "        return isChatTranslateEnabled() && (UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled());\n"
            "    }"
        ),
        "TranslateController.java isFeatureAvailable local translator",
        eol_patch_fn,
    )
    _tc_src = open(tc_path, "r", encoding="utf-8", errors="ignore").read() if os.path.isfile(tc_path) else ""
    if "public boolean hasDialogAccess(long dialogId)" in _tc_src:
        _eol_replace(
            tc_path,
            (
                "    public boolean hasDialogAccess(long dialogId) {\n"
                "        if (getUserConfig().isPremium()) return true;\n"
                "        final TLGen_Chat chat = getMessagesController().getChat(-dialogId);\n"
                "        if (chat != null && chat.autotranslation) return true;"
            ),
            (
                "    public boolean hasDialogAccess(long dialogId) {\n"
                "        if (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) return true;\n"
                "        final TLGen_Chat chat = getMessagesController().getChat(-dialogId);\n"
                "        if (chat != null && chat.autotranslation) return true;"
            ),
            "TranslateController.java isFeatureAvailable(dialogId) local translator",
            eol_patch_fn,
            marker="org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) return true;",
        )
    else:
        _eol_replace(
            tc_path,
            (
                "        return (\n"
                "            UserConfig.getInstance(currentAccount).isPremium() ||\n"
                "            chat != null && chat.autotranslation\n"
                "        );"
            ),
            (
                "        return (\n"
                "            UserConfig.getInstance(currentAccount).isPremium() ||\n"
                "            org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled() ||\n"
                "            chat != null && chat.autotranslation\n"
                "        );"
            ),
            "TranslateController.java isFeatureAvailable(dialogId) local translator",
            eol_patch_fn,
        )
    _eol_replace(
        tc_path,
        "    private Boolean chatTranslateEnabled;",
        "    private Boolean chatTranslateEnabled;\n    private long colgramLastTranslateErrMs;",
        "TranslateController.java colgramLastTranslateErrMs field",
        eol_patch_fn,
        marker="colgramLastTranslateErrMs;",
    )
    _eol_replace(
        tc_path,
        (
            '                if ("alternative".equals(method) || "system".equals(method)) {\n'
            "                    final String toLanguage = pendingTranslation1.language;\n"
            "                    for (int i = 0; i < pendingTranslation1.messageIds.size(); ++i) {\n"
            "                        final int id = pendingTranslation1.messageIds.get(i);\n"
            "                        final Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> _callback = pendingTranslation1.callbacks.get(i);\n"
            "                        final String _text = pendingTranslation1.messageTexts.get(i).text;\n"
            "                        TranslateAlert2.alternativeTranslate(_text, null, toLanguage, (result, rateLimit) -> {\n"
            "                            if (result != null) {\n"
            "                                final TLRPC.TL_textWithEntities resultWithEntities = new TLRPC.TL_textWithEntities();\n"
            "                                resultWithEntities.text = result;\n"
            "                                _callback.run(isTranscription, id, resultWithEntities, toLanguage);\n"
            "                            } else {\n"
            "                                toggleTranslatingDialog(dialogId, false);\n"
            "                                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(rateLimit ? R.string.TranslationFailedAlert1 : R.string.TranslationFailedAlert2));\n"
            "                            }\n"
            "                        });\n"
            "                    }"
        ),
        (
            '                if ("alternative".equals(method) || "system".equals(method) || (!getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled())) {\n'
            "                    final String toLanguage = pendingTranslation1.language;\n"
            "                    for (int i = 0; i < pendingTranslation1.messageIds.size(); ++i) {\n"
            "                        final int id = pendingTranslation1.messageIds.get(i);\n"
            "                        final Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> _callback = pendingTranslation1.callbacks.get(i);\n"
            "                        final String _text = pendingTranslation1.messageTexts.get(i).text;\n"
            "                        TranslateAlert2.alternativeTranslate(_text, null, toLanguage, (result, rateLimit) -> {\n"
            "                            synchronized (TranslateController.this) {\n"
            "                                loadingTranslations.remove(id);\n"
            "                            }\n"
            "                            if (result != null) {\n"
            "                                final TLRPC.TL_textWithEntities resultWithEntities = new TLRPC.TL_textWithEntities();\n"
            "                                resultWithEntities.text = result;\n"
            "                                _callback.run(isTranscription, id, resultWithEntities, toLanguage);\n"
            "                            } else {\n"
            "                                _callback.run(isTranscription, id, null, toLanguage);\n"
            "                                long nowMs = System.currentTimeMillis();\n"
            "                                if (nowMs - colgramLastTranslateErrMs >= 4000L) {\n"
            "                                    colgramLastTranslateErrMs = nowMs;\n"
            "                                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(rateLimit ? R.string.TranslationFailedAlert1 : R.string.TranslationFailedAlert2));\n"
            "                                }\n"
            "                            }\n"
            "                        });\n"
            "                    }"
        ),
        "TranslateController.java bypass server RPC for non-Premium and invoke _callback(null) cleanly",
        eol_patch_fn,
        marker="!getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()",
    )
    _legacy_tc_fallback = (
        "                    } else if (!(res instanceof TLRPC.TL_messages_translateResult) && ((err != null && \"TRANSLATIONS_DISABLED_ALT\".equalsIgnoreCase(err.text)) || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled())) {\n"
        "                        for (int i = 0; i < ids.size(); ++i) {\n"
        "                            final int id = ids.get(i);\n"
        "                            final Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> _callback = callbacks.get(i);\n"
        "                            final String _text = texts.get(i).text;\n"
        "                            TranslateAlert2.alternativeTranslate(_text, null, toLanguage, (result, rateLimit) -> {\n"
        "                                if (result != null) {\n"
        "                                    final TLRPC.TL_textWithEntities resultWithEntities = new TLRPC.TL_textWithEntities();\n"
        "                                    resultWithEntities.text = result;\n"
        "                                    _callback.run(isTranscription, id, resultWithEntities, toLanguage);\n"
        "                                } else {\n"
        "                                    toggleTranslatingDialog(dialogId, false);\n"
        "                                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(rateLimit ? R.string.TranslationFailedAlert1 : R.string.TranslationFailedAlert2));\n"
        "                                }\n"
        "                            });\n"
        "                        }"
    )
    _raw_tc_fallback = (
        '                    } else if (err != null && "TRANSLATIONS_DISABLED_ALT".equalsIgnoreCase(err.text)) {\n'
        "                        for (int i = 0; i < ids.size(); ++i) {\n"
        "                            final int id = ids.get(i);\n"
        "                            final Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> _callback = callbacks.get(i);\n"
        "                            final String _text = texts.get(i).text;\n"
        "                            TranslateAlert2.alternativeTranslate(_text, null, toLanguage, (result, rateLimit) -> {\n"
        "                                if (result != null) {\n"
        "                                    final TLRPC.TL_textWithEntities resultWithEntities = new TLRPC.TL_textWithEntities();\n"
        "                                    resultWithEntities.text = result;\n"
        "                                    _callback.run(isTranscription, id, resultWithEntities, toLanguage);\n"
        "                                } else {\n"
        "                                    toggleTranslatingDialog(dialogId, false);\n"
        "                                    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(rateLimit ? R.string.TranslationFailedAlert1 : R.string.TranslationFailedAlert2));\n"
        "                                }\n"
        "                            });\n"
        "                        }"
    )
    _new_tc_fallback = (
        "                    } else if (!(res instanceof TLRPC.TL_messages_translateResult) && ((err != null && \"TRANSLATIONS_DISABLED_ALT\".equalsIgnoreCase(err.text)) || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled())) {\n"
        "                        for (int i = 0; i < ids.size(); ++i) {\n"
        "                            final int id = ids.get(i);\n"
        "                            final Utilities.Callback4<Boolean, Integer, TLRPC.TL_textWithEntities, String> _callback = callbacks.get(i);\n"
        "                            final String _text = texts.get(i).text;\n"
        "                            TranslateAlert2.alternativeTranslate(_text, null, toLanguage, (result, rateLimit) -> {\n"
        "                                if (result != null) {\n"
        "                                    final TLRPC.TL_textWithEntities resultWithEntities = new TLRPC.TL_textWithEntities();\n"
        "                                    resultWithEntities.text = result;\n"
        "                                    _callback.run(isTranscription, id, resultWithEntities, toLanguage);\n"
        "                                } else {\n"
        "                                    _callback.run(isTranscription, id, null, toLanguage);\n"
        "                                    long nowMs = System.currentTimeMillis();\n"
        "                                    if (nowMs - colgramLastTranslateErrMs >= 4000L) {\n"
        "                                        colgramLastTranslateErrMs = nowMs;\n"
        "                                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.showBulletin, Bulletin.TYPE_ERROR, getString(rateLimit ? R.string.TranslationFailedAlert1 : R.string.TranslationFailedAlert2));\n"
        "                                    }\n"
        "                                }\n"
        "                            });\n"
        "                        }"
    )
    _upgrade_or_patch(
        tc_path,
        (_legacy_tc_fallback,),
        _raw_tc_fallback,
        _new_tc_fallback,
        "TranslateController.java local translator fallback callback and debounce",
        eol_patch_fn,
    )

    ta_path = os.path.join(ui, "Components", "TranslateAlert2.java")
    _old_ta_err = 'if (err != null && "TRANSLATIONS_DISABLED_ALT".equalsIgnoreCase(err.text)) {'
    _new_ta_err = 'if (err != null && ("TRANSLATIONS_DISABLED_ALT".equalsIgnoreCase(err.text) || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled())) {'
    if os.path.isfile(ta_path):
        with open(ta_path, "r", encoding="utf-8", errors="ignore", newline="") as _tf:
            _tnorm = _tf.read().replace("\r\n", "\n")
        for _idx in range(_tnorm.count(_old_ta_err)):
            eol_patch_fn(ta_path, _old_ta_err, _new_ta_err, f"TranslateAlert2.java fallback #{_idx + 1}")
    _eol_replace(
        ta_path,
        "    public static void alternativeTranslate(String text, String fromLng, String toLng, Utilities.Callback2<String, Boolean> done) {\n        if (done == null) return;",
        (
            "    public static void alternativeTranslate(String text, String fromLng, String toLng, Utilities.Callback2<String, Boolean> done) {\n"
            "        if (done == null) return;\n"
            "        // colgram-local-translator-v1\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n"
            "            org.colgram.core.ColgramLocalTranslator.translateAsync(\n"
            "                    org.telegram.messenger.ApplicationLoader.applicationContext,\n"
            "                    text, fromLng, toLng,\n"
            "                    (ok, translatedText, rateLimit) -> done.run(ok ? translatedText : null, rateLimit)\n"
            "            );\n"
            "            return;\n"
            "        }"
        ),
        "TranslateAlert2.java local translator routing",
        eol_patch_fn,
        marker="// colgram-local-translator-v1",
    )

    # 15. DialogsActivity.java — hide stories strip, auto-hide archive, default start folder tab
    dialogs_path = os.path.join(ui, "DialogsActivity.java")
    _eol_replace(
        dialogs_path,
        "    private int initialDialogsType;",
        (
            "    private int initialDialogsType;\n"
            "    private boolean colgramAppliedDefaultFolder;"
        ),
        "DialogsActivity.java colgramAppliedDefaultFolder field",
        eol_patch_fn,
        marker="colgramAppliedDefaultFolder",
    )
    _eol_replace(
        dialogs_path,
        "        if (initialDialogsType == DIALOGS_TYPE_DEFAULT) {\n            askAboutContacts =",
        (
            "        // colgram-premium-dialogs-v1\n"
            "        if (initialDialogsType == DIALOGS_TYPE_DEFAULT && folderId == 0 && !onlySelect && org.colgram.core.ColgramPremiumConfig.isAutoHideArchiveEnabled() && !SharedConfig.archiveHidden) {\n"
            "            SharedConfig.toggleArchiveHidden();\n"
            "        }\n"
            "        if (initialDialogsType == DIALOGS_TYPE_DEFAULT) {\n"
            "            askAboutContacts ="
        ),
        "DialogsActivity.java onFragmentCreate auto-hide archive",
        eol_patch_fn,
        marker="// colgram-premium-dialogs-v1",
    )
    _upgrade_or_patch(
        dialogs_path,
        (
            "        super.onResume();\n        Theme.colgramSyncDrawableTintsIfNeeded();",
        ),
        "        super.onResume();\n        listViewTick();",
        (
            "        super.onResume();\n"
            "        listViewTick();\n"
            "        // colgram-premium-dialogs-resume-archive-v1\n"
            "        if (initialDialogsType == DIALOGS_TYPE_DEFAULT && folderId == 0 && !onlySelect && org.colgram.core.ColgramPremiumConfig.isAutoHideArchiveEnabled() && !SharedConfig.archiveHidden) {\n"
            "            SharedConfig.toggleArchiveHidden();\n"
            "        }"
        ),
        "DialogsActivity.java onResume auto-hide archive",
        eol_patch_fn,
        marker="// colgram-premium-dialogs-resume-archive-v1",
    )
    _legacy_start_folder = (
        "                if (!colgramAppliedDefaultFolder && folderId == 0 && communityId == 0 && !onlySelect && initialDialogsType == DIALOGS_TYPE_DEFAULT) {\n"
        "                    colgramAppliedDefaultFolder = true;\n"
        "                    final int defFid = org.colgram.core.ColgramPremiumConfig.getDefaultStartFolderId();\n"
        "                    if (defFid > 0) {\n"
        "                        AndroidUtilities.runOnUIThread(() -> { if (filterTabsView != null) scrollToFolder(defFid); });\n"
        "                    }\n"
        "                }"
    )
    _raw_start_folder = (
        "                if (filterTabsView.isLocked(filterTabsView.getCurrentTabId())) {\n"
        "                    filterTabsView.selectFirstTab();\n"
        "                }\n"
        "            }"
    )
    _new_start_folder_body = (
        "                if (!colgramAppliedDefaultFolder && folderId == 0 && communityId == 0 && !onlySelect && initialDialogsType == DIALOGS_TYPE_DEFAULT) {\n"
        "                    final int defFid = org.colgram.core.ColgramPremiumConfig.getDefaultStartFolderId();\n"
        "                    if (defFid <= 0) {\n"
        "                        colgramAppliedDefaultFolder = true;\n"
        "                    } else if (filterTabsView.hasTab(defFid)) {\n"
        "                        colgramAppliedDefaultFolder = true;\n"
        "                        AndroidUtilities.runOnUIThread(() -> { if (filterTabsView != null) scrollToFolder(defFid); });\n"
        "                    }\n"
        "                }"
    )
    _dl_pre_norm = ""
    if os.path.isfile(dialogs_path):
        with open(dialogs_path, "r", encoding="utf-8", errors="ignore", newline="") as _dlpf:
            _dl_pre_norm = _dlpf.read().replace("\r\n", "\n")
    if _legacy_start_folder in _dl_pre_norm:
        eol_patch_fn(
            dialogs_path,
            _legacy_start_folder,
            _new_start_folder_body,
            "DialogsActivity.java default start folder tab sync-safe upgrade",
        )
    else:
        _eol_replace(
            dialogs_path,
            _raw_start_folder,
            (
                "                if (filterTabsView.isLocked(filterTabsView.getCurrentTabId())) {\n"
                "                    filterTabsView.selectFirstTab();\n"
                "                }\n"
                + _new_start_folder_body + "\n"
                "            }"
            ),
            "DialogsActivity.java default start folder tab sync-safe",
            eol_patch_fn,
            marker="else if (filterTabsView.hasTab(defFid))",
        )
    if os.path.isfile(dialogs_path):
        with open(dialogs_path, "r", encoding="utf-8", errors="ignore", newline="") as _dlf:
            _dl_norm = _dlf.read().replace("\r\n", "\n")
        _legacy_hide_stories = (
            "        boolean newVisibility;\n"
            "        if (communityId != 0) {\n"
            "            newVisibility = false;\n"
            "        } else if (isArchive()) {\n"
            "            newVisibility = !getStoriesController().getHiddenList().isEmpty();\n"
            "        } else {\n"
            "            newVisibility = !onlySelfStories && getStoriesController().hasStories();\n"
            "            onlySelfStories = getStoriesController().hasOnlySelfStories();\n"
            "        }\n\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isHideStoriesEnabled()) {\n"
            "            newVisibility = false;\n"
            "            onlySelfStories = false;\n"
            "        }"
        )
        _clean_hide_stories = (
            "        boolean newVisibility;\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isHideStoriesEnabled()) {\n"
            "            newVisibility = false;\n"
            "            onlySelfStories = false;\n"
            "        } else if (communityId != 0) {\n"
            "            newVisibility = false;\n"
            "        } else if (isArchive()) {\n"
            "            newVisibility = !getStoriesController().getHiddenList().isEmpty();\n"
            "        } else {\n"
            "            newVisibility = !onlySelfStories && getStoriesController().hasStories();\n"
            "            onlySelfStories = getStoriesController().hasOnlySelfStories();\n"
            "        }"
        )
        if _legacy_hide_stories in _dl_norm:
            eol_patch_fn(dialogs_path, _legacy_hide_stories, _clean_hide_stories, "DialogsActivity.java hide stories strip")
        elif "if (org.colgram.core.ColgramPremiumConfig.isHideStoriesEnabled()) {\n            newVisibility = false;" not in _dl_norm:
            eol_patch_fn(
                dialogs_path,
                (
                    "        boolean newVisibility;\n"
                    "        if (communityId != 0) {"
                ),
                (
                    "        boolean newVisibility;\n"
                    "        if (org.colgram.core.ColgramPremiumConfig.isHideStoriesEnabled()) {\n"
                    "            newVisibility = false;\n"
                    "            onlySelfStories = false;\n"
                    "        } else if (communityId != 0) {"
                ),
                "DialogsActivity.java hide stories strip",
            )

    # 16. AppIconsSelectorCell.java — keep all built-in launcher icons unlocked regardless of remote flag
    icons_path = os.path.join(ui, "Cells", "AppIconsSelectorCell.java")
    _eol_replace(
        icons_path,
        "        if (MessagesController.getInstance(currentAccount).premiumFeaturesBlocked()) {",
        "        if (false && MessagesController.getInstance(currentAccount).premiumFeaturesBlocked()) {",
        "AppIconsSelectorCell.java keep all app icons unlocked",
        eol_patch_fn,
        marker="if (false && MessagesController.getInstance(currentAccount).premiumFeaturesBlocked())",
    )

    # 17. MediaDataController.java & Double-Tap disabled NPE guards (ReactionsDoubleTapManageActivity + ChatActivity)
    mdc_path = os.path.join(msg_dir, "MediaDataController.java")
    _eol_replace(
        mdc_path,
        "    public String getDoubleTapReaction() {\n        if (doubleTapReaction != null) {",
        (
            "    public String getDoubleTapReaction() {\n"
            "        String colgramOverride = org.colgram.core.ColgramPremiumConfig.getLocalDoubleTapReaction();\n"
            '        if ("disabled".equals(colgramOverride)) {\n'
            "            return null;\n"
            "        }\n"
            "        if (!android.text.TextUtils.isEmpty(colgramOverride)) {\n"
            "            return colgramOverride;\n"
            "        }\n"
            "        if (doubleTapReaction != null) {"
        ),
        "MediaDataController.java local double-tap reaction override",
        eol_patch_fn,
        marker="ColgramPremiumConfig.getLocalDoubleTapReaction()",
    )
    dt_manage_path = os.path.join(ui, "ReactionsDoubleTapManageActivity.java")
    _eol_replace(
        dt_manage_path,
        "                        reactionCell.bind(react, react.reaction.contains(MediaDataController.getInstance(currentAccount).getDoubleTapReaction()), currentAccount);",
        (
            "                        String colgramCurDoubleTap = MediaDataController.getInstance(currentAccount).getDoubleTapReaction();\n"
            "                        reactionCell.bind(react, colgramCurDoubleTap != null && react.reaction.contains(colgramCurDoubleTap), currentAccount);"
        ),
        "ReactionsDoubleTapManageActivity.java double-tap disabled null guard",
        eol_patch_fn,
        marker="colgramCurDoubleTap",
    )
    _eol_replace(
        chat_act,
        (
            "            String reactionString = getMediaDataController().getDoubleTapReaction();\n"
            '            if (reactionString.startsWith("animated_")) {'
        ),
        (
            "            String reactionString = getMediaDataController().getDoubleTapReaction();\n"
            "            if (TextUtils.isEmpty(reactionString)) {\n"
            "                return;\n"
            "            }\n"
            '            if (reactionString.startsWith("animated_")) {'
        ),
        "ChatActivity.java double-tap disabled null guard",
        eol_patch_fn,
        marker="if (TextUtils.isEmpty(reactionString)) {\n                return;\n            }\n            if (reactionString.startsWith",
    )


def _patch_cg27_premium_unlocks_and_forward_folders(repo_path: str, eol_patch_fn) -> None:
    """CG27 Track B: Complete client-side Premium unlocks, Folder local overlay, and Forward-to-Folder."""
    ui = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")

    # =========================================================================
    # 1. Saved Messages Tags — Unlock all 4 missed custom-emoji picker gates
    #    + instant local return & skip redundant RPC in MessagesController
    # =========================================================================
    custom_rx_win = os.path.join(ui, "Components", "Reactions", "CustomEmojiReactionsWindow.java")
    _eol_replace(
        custom_rx_win,
        (
            "                if (baseFragment != null && !reactionsContainerLayout.channelReactions && reactionsContainerLayout.getWindowType() != SelectAnimatedEmojiDialog.TYPE_STICKER_SET_EMOJI && !UserConfig.getInstance(baseFragment.getCurrentAccount()).isPremium()) {\n"
            "                    try {\n"
            "                        windowView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);\n"
            "                    } catch (Exception ignored) {}\n"
            "                    BulletinFactory.of(windowView, null).createEmojiBulletin(\n"
            "                            document,\n"
            "                            AndroidUtilities.replaceTags(LocaleController.getString(R.string.UnlockPremiumEmojiReaction)),\n"
            "                            LocaleController.getString(R.string.PremiumMore),\n"
            "                            () -> showUnlockPremiumAlert()\n"
            "                    ).show();\n"
            "                    return;\n"
            "                }\n"
            "                if (documentId == null && document == null) return;\n"
            "                if (document != null) {\n"
            "                    AnimatedEmojiDrawable.getDocumentFetcher(UserConfig.selectedAccount).putDocument(document);\n"
            "                }"
        ),
        (
            "                boolean colgramSavedTagsFree = reactionsContainerLayout.getWindowType() == SelectAnimatedEmojiDialog.TYPE_TAGS\n"
            "                        && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "                if (baseFragment != null && !reactionsContainerLayout.channelReactions && reactionsContainerLayout.getWindowType() != SelectAnimatedEmojiDialog.TYPE_STICKER_SET_EMOJI && !colgramSavedTagsFree && !UserConfig.getInstance(baseFragment.getCurrentAccount()).isPremium()) {\n"
            "                    try {\n"
            "                        windowView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);\n"
            "                    } catch (Exception ignored) {}\n"
            "                    BulletinFactory.of(windowView, null).createEmojiBulletin(\n"
            "                            document,\n"
            "                            AndroidUtilities.replaceTags(LocaleController.getString(R.string.UnlockPremiumEmojiReaction)),\n"
            "                            LocaleController.getString(R.string.PremiumMore),\n"
            "                            () -> showUnlockPremiumAlert()\n"
            "                    ).show();\n"
            "                    return;\n"
            "                }\n"
            "                if (documentId == null && document == null) return;\n"
            "                if (document != null) {\n"
            "                    int colgramAcc = baseFragment != null ? baseFragment.getCurrentAccount() : UserConfig.selectedAccount;\n"
            "                    AnimatedEmojiDrawable.getDocumentFetcher(colgramAcc).putDocument(document);\n"
            "                }"
        ),
        "CustomEmojiReactionsWindow.java CG27 unlock TYPE_TAGS custom emoji + multi-account fetcher",
        eol_patch_fn,
        marker="boolean colgramSavedTagsFree = reactionsContainerLayout.getWindowType() == SelectAnimatedEmojiDialog.TYPE_TAGS",
    )

    select_emoji = os.path.join(ui, "SelectAnimatedEmojiDialog.java")
    _eol_replace(
        select_emoji,
        (
            "                @Override\n"
            "                protected ColorFilter getEmojiColorFilter() {\n"
            "                    return premiumStarColorFilter;\n"
            "                }"
        ),
        (
            "                @Override\n"
            "                protected boolean allowEmojisForNonPremium() {\n"
            "                    return type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "                }\n"
            "\n"
            "                @Override\n"
            "                protected ColorFilter getEmojiColorFilter() {\n"
            "                    return premiumStarColorFilter;\n"
            "                }"
        ),
        "SelectAnimatedEmojiDialog.java CG27 allowEmojisForNonPremium for TYPE_TAGS tab strip",
        eol_patch_fn,
        marker="protected boolean allowEmojisForNonPremium() {",
    )
    _eol_replace(
        select_emoji,
        (
            "                    boolean lock = false;\n"
            "                    if (type != TYPE_SET_REPLY_ICON && type != TYPE_SET_REPLY_ICON_BOTTOM && type != TYPE_CHAT_REACTIONS) {\n"
            "                        lock = !pack.free && !UserConfig.getInstance(currentAccount).isPremium();\n"
            "                    }"
        ),
        (
            "                    boolean lock = false;\n"
            "                    if (type != TYPE_SET_REPLY_ICON && type != TYPE_SET_REPLY_ICON_BOTTOM && type != TYPE_CHAT_REACTIONS && !(type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n"
            "                        lock = !pack.free && !UserConfig.getInstance(currentAccount).isPremium();\n"
            "                    }"
        ),
        "SelectAnimatedEmojiDialog.java CG27 remove pack header padlocks in TYPE_TAGS",
        eol_patch_fn,
        marker="!(type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled())) {\n                        lock = !pack.free",
    )
    _eol_replace(
        select_emoji,
        (
            "                        button.set(pack.set.title, !pack.free && !UserConfig.getInstance(currentAccount).isPremium(), pack.installed, e -> {\n"
            "                            if (!pack.free && !UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "                                BaseFragment fragment = LaunchActivity.getLastFragment();\n"
            "                                if (fragment != null) {\n"
            "                                    fragment.showDialog(new PremiumFeatureBottomSheet(baseFragment, getContext(), currentAccount, PremiumPreviewFragment.PREMIUM_FEATURE_ANIMATED_EMOJI, false));\n"
            "                                }\n"
            "                                return;\n"
            "                            }"
        ),
        (
            "                        boolean colgramTagsFree = type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();\n"
            "                        button.set(pack.set.title, !pack.free && !colgramTagsFree && !UserConfig.getInstance(currentAccount).isPremium(), pack.installed, e -> {\n"
            "                            if (!pack.free && !colgramTagsFree && !UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "                                BaseFragment fragment = LaunchActivity.getLastFragment();\n"
            "                                if (fragment != null) {\n"
            "                                    fragment.showDialog(new PremiumFeatureBottomSheet(baseFragment, getContext(), currentAccount, PremiumPreviewFragment.PREMIUM_FEATURE_ANIMATED_EMOJI, false));\n"
            "                                }\n"
            "                                return;\n"
            "                            }"
        ),
        "SelectAnimatedEmojiDialog.java CG27 unlock VIEW_TYPE_BUTTON expand in TYPE_TAGS",
        eol_patch_fn,
        marker="boolean colgramTagsFree = ",
    )

    mc_path = os.path.join(msg_dir, "MessagesController.java")
    _eol_replace(
        mc_path,
        (
            "                TLRPC.TL_messages_getSavedReactionTags req = new TLRPC.TL_messages_getSavedReactionTags();\n"
            "                if (finalResult instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                    req.hash = finalResult.hash;\n"
            "                }\n"
            "                if (topic_id != 0) {\n"
            "                    req.peer = getInputPeer(topic_id);\n"
            "                }\n"
            "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {"
        ),
        (
            "                if (!getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && reactionTags != null && reactionTags.get(topic_id) != null) {\n"
            "                    TLRPC.TL_messages_savedReactionsTags localMerged = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(\n"
            "                            currentAccount, topic_id, reactionTags.get(topic_id));\n"
            "                    if (localMerged != null) {\n"
            "                        reactionTags.put(topic_id, localMerged);\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.savedReactionTagsUpdate, topic_id);\n"
            "                    }\n"
            "                    return;\n"
            "                }\n"
            "                TLRPC.TL_messages_getSavedReactionTags req = new TLRPC.TL_messages_getSavedReactionTags();\n"
            "                if (finalResult instanceof TLRPC.TL_messages_savedReactionsTags) {\n"
            "                    req.hash = finalResult.hash;\n"
            "                }\n"
            "                if (topic_id != 0) {\n"
            "                    req.peer = getInputPeer(topic_id);\n"
            "                }\n"
            "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {"
        ),
        "MessagesController.java CG27 skip redundant getSavedReactionTags RPC for non-Premium",
        eol_patch_fn,
        marker="if (!getUserConfig().isPremium() && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled() && reactionTags != null && reactionTags.get(topic_id) != null)",
    )
    _eol_replace(
        mc_path,
        (
            "                }));\n"
            "            });\n"
            "        });\n"
            "        return null;\n"
            "    }\n"
            "\n"
            "    private void saveSavedReactionsTags(long topic_id, TLRPC.TL_messages_savedReactionsTags res) {"
        ),
        (
            "                }));\n"
            "            });\n"
            "        });\n"
            "        if (org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled()) {\n"
            "            TLRPC.TL_messages_savedReactionsTags colgramImmediate = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(\n"
            "                    currentAccount, topic_id, reactionTags != null ? reactionTags.get(topic_id) : null);\n"
            "            if (colgramImmediate != null) {\n"
            "                if (reactionTags != null) {\n"
            "                    reactionTags.put(topic_id, colgramImmediate);\n"
            "                }\n"
            "                return colgramImmediate;\n"
            "            }\n"
            "        }\n"
            "        return null;\n"
            "    }\n"
            "\n"
            "    private void saveSavedReactionsTags(long topic_id, TLRPC.TL_messages_savedReactionsTags res) {"
        ),
        "MessagesController.java CG27 return local saved reaction tags synchronously on first load",
        eol_patch_fn,
        marker="TLRPC.TL_messages_savedReactionsTags colgramImmediate = org.telegram.ui.ColgramNativeTagsBridge.mergeIntoSavedReactionTags(",
    )

    # =========================================================================
    # 2. Folder Settings Local Overlay (ColgramFolderMetaStore)
    # =========================================================================
    _upgrade_or_patch(
        mc_path,
        (
            (
                "    public void lockFiltersInternal() {\n"
                "        boolean changed = false;\n"
                "        if (!getUserConfig().isPremium() && dialogFilters.size() - 1 > dialogFiltersLimitDefault) {\n"
                "            int n = dialogFilters.size() - 1 - dialogFiltersLimitDefault;\n"
                "            ArrayList<DialogFilter> filtersSortedById = new ArrayList<>(dialogFilters);\n"
                "            Collections.reverse(filtersSortedById);\n"
                "            for (int i = 0; i < filtersSortedById.size(); i++) {\n"
                "                if (i < n) {\n"
                "                    if (!filtersSortedById.get(i).locked) {\n"
                "                        changed = true;\n"
                "                    }\n"
                "                    filtersSortedById.get(i).locked = true;\n"
                "                } else {\n"
                "                    if (filtersSortedById.get(i).locked) {\n"
                "                        changed = true;\n"
                "                    }\n"
                "                    filtersSortedById.get(i).locked = false;\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "        if (changed) {\n"
                "            getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
                "        }\n"
                "    }"
            ),
        ),
        (
            "    public void lockFiltersInternal() {\n"
            "        boolean changed = false;\n"
            "        if (!getUserConfig().isPremium() && dialogFilters.size() - 1 > config.dialogFiltersLimitDefault.get()) {\n"
            "            int n = dialogFilters.size() - 1 - config.dialogFiltersLimitDefault.get();\n"
            "            ArrayList<DialogFilter> filtersSortedById = new ArrayList<>(dialogFilters);\n"
            "            Collections.reverse(filtersSortedById);\n"
            "            for (int i = 0; i < filtersSortedById.size(); i++) {\n"
            "                if (i < n) {\n"
            "                    if (!filtersSortedById.get(i).locked) {\n"
            "                        changed = true;\n"
            "                    }\n"
            "                    filtersSortedById.get(i).locked = true;\n"
            "                } else {\n"
            "                    if (filtersSortedById.get(i).locked) {\n"
            "                        changed = true;\n"
            "                    }\n"
            "                    filtersSortedById.get(i).locked = false;\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        if (changed) {\n"
            "            getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "        }\n"
            "    }"
        ),
        (
            "    public void colgramApplyFolderMetaOverlay() {\n"
            "        try {\n"
            "            org.colgram.core.ColgramFolderMetaStore.init(ApplicationLoader.applicationContext);\n"
            "            boolean effTags = org.colgram.core.ColgramFolderMetaStore.getEffectiveFolderTags(\n"
            "                    currentAccount, folderTags, getUserConfig().isPremium());\n"
            "            if (folderTags != effTags) {\n"
            "                setFolderTags(effTags);\n"
            "            }\n"
            "            if (dialogFilters == null || dialogFilters.isEmpty()) return;\n"
            "            java.util.ArrayList<Integer> serverOrder = new java.util.ArrayList<>(dialogFilters.size());\n"
            "            java.util.HashMap<Integer, DialogFilter> byKey = new java.util.HashMap<>(dialogFilters.size());\n"
            "            for (int i = 0; i < dialogFilters.size(); i++) {\n"
            "                DialogFilter f = dialogFilters.get(i);\n"
            "                if (f == null) continue;\n"
            "                f.locked = false;\n"
            "                int key = f.isDefault() ? 0 : f.id;\n"
            "                serverOrder.add(key);\n"
            "                byKey.put(key, f);\n"
            "                if (!f.isDefault()) {\n"
            "                    int localColor = org.colgram.core.ColgramFolderMetaStore.getFilterColor(currentAccount, f.id);\n"
            "                    if (localColor >= 0) {\n"
            "                        f.color = localColor;\n"
            "                    }\n"
            "                    org.colgram.core.ColgramFolderMetaStore.RichTitle rt =\n"
            "                            org.colgram.core.ColgramFolderMetaStore.getRichTitle(currentAccount, f.id);\n"
            "                    if (rt != null && !android.text.TextUtils.isEmpty(rt.text)) {\n"
            "                        f.name = rt.text;\n"
            "                        f.title_noanimate = rt.noAnimate;\n"
            "                        java.util.List<org.colgram.core.ColgramFolderMetaStore.CustomEmojiEntity> dec =\n"
            "                                org.colgram.core.ColgramFolderMetaStore.decodeCustomEmojiEntities(rt.entitiesJson);\n"
            "                        if (!dec.isEmpty()) {\n"
            "                            ArrayList<TLRPC.MessageEntity> ents = new ArrayList<>(dec.size());\n"
            "                            for (int e = 0; e < dec.size(); e++) {\n"
            "                                org.colgram.core.ColgramFolderMetaStore.CustomEmojiEntity ce = dec.get(e);\n"
            "                                TLRPC.TL_messageEntityCustomEmoji te = new TLRPC.TL_messageEntityCustomEmoji();\n"
            "                                te.offset = ce.offset;\n"
            "                                te.length = ce.length;\n"
            "                                te.document_id = ce.documentId;\n"
            "                                ents.add(te);\n"
            "                            }\n"
            "                            f.entities = ents;\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "            java.util.List<Integer> mergedOrder = org.colgram.core.ColgramFolderMetaStore.applyLocalOrder(currentAccount, serverOrder);\n"
            "            if (mergedOrder.size() == dialogFilters.size()) {\n"
            "                ArrayList<DialogFilter> reordered = new ArrayList<>(mergedOrder.size());\n"
            "                for (int i = 0; i < mergedOrder.size(); i++) {\n"
            "                    DialogFilter f = byKey.get(mergedOrder.get(i));\n"
            "                    if (f != null) {\n"
            "                        f.order = i;\n"
            "                        reordered.add(f);\n"
            "                    }\n"
            "                }\n"
            "                if (reordered.size() == dialogFilters.size()) {\n"
            "                    dialogFilters.clear();\n"
            "                    dialogFilters.addAll(reordered);\n"
            "                }\n"
            "            }\n"
            "        } catch (Throwable ignored) {}\n"
            "    }\n"
            "\n"
            "    public void lockFiltersInternal() {\n"
            "        // CG27: disable artificial client-side locking of >10 existing folders\n"
            "        boolean changed = false;\n"
            "        for (int i = 0; i < dialogFilters.size(); i++) {\n"
            "            DialogFilter f = dialogFilters.get(i);\n"
            "            if (f != null && f.locked) {\n"
            "                f.locked = false;\n"
            "                changed = true;\n"
            "            }\n"
            "        }\n"
            "        if (changed) {\n"
            "            getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "        }\n"
            "    }"
        ),
        "MessagesController.java CG27 ColgramFolderMetaStore overlay + unlock >10 excess folders",
        eol_patch_fn,
        marker="public void colgramApplyFolderMetaOverlay() {",
    )
    _eol_replace(
        mc_path,
        (
            "                lockFiltersInternal();\n"
            "\n"
            "                if (onDone != null) {"
        ),
        (
            "                colgramApplyFolderMetaOverlay();\n"
            "                lockFiltersInternal();\n"
            "\n"
            "                if (onDone != null) {"
        ),
        "MessagesController.java CG27 apply folder meta overlay in processLoadedDialogFilters",
        eol_patch_fn,
        marker="colgramApplyFolderMetaOverlay();\n                lockFiltersInternal();",
    )
    _eol_replace(
        mc_path,
        (
            "            } else if (response instanceof TLRPC.TL_messages_dialogFilters) {\n"
            "                TLRPC.TL_messages_dialogFilters res = (TLRPC.TL_messages_dialogFilters) response;\n"
            "                if (folderTags != res.tags_enabled) {\n"
            "                    setFolderTags(res.tags_enabled);\n"
            "                    AndroidUtilities.runOnUIThread(() -> {\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "                    });\n"
            "                }"
        ),
        (
            "            } else if (response instanceof TLRPC.TL_messages_dialogFilters) {\n"
            "                TLRPC.TL_messages_dialogFilters res = (TLRPC.TL_messages_dialogFilters) response;\n"
            "                org.colgram.core.ColgramFolderMetaStore.init(ApplicationLoader.applicationContext);\n"
            "                boolean colgramEffTags = org.colgram.core.ColgramFolderMetaStore.getEffectiveFolderTags(\n"
            "                        currentAccount, res.tags_enabled, getUserConfig().isPremium());\n"
            "                if (folderTags != colgramEffTags) {\n"
            "                    setFolderTags(colgramEffTags);\n"
            "                    AndroidUtilities.runOnUIThread(() -> {\n"
            "                        getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "                    });\n"
            "                }"
        ),
        "MessagesController.java CG27 preserve local folderTags overlay in loadRemoteFilters",
        eol_patch_fn,
        marker="boolean colgramEffTags = org.colgram.core.ColgramFolderMetaStore.getEffectiveFolderTags(",
    )

    dialog_cell_tags = os.path.join(ui, "Components", "DialogCellTags.java")
    _eol_replace(
        dialog_cell_tags,
        "        if (!(controller.folderTags && account.getUserConfig().isPremium())) {",
        "        if (!org.colgram.core.ColgramFolderMetaStore.getEffectiveFolderTags(currentAccount, controller.folderTags, account.getUserConfig().isPremium())) {",
        "DialogCellTags.java CG27 draw folder tags locally for non-Premium",
        eol_patch_fn,
        marker="ColgramFolderMetaStore.getEffectiveFolderTags(currentAccount, controller.folderTags",
    )

    filters_setup = os.path.join(ui, "FiltersSetupActivity.java")
    _eol_replace(
        filters_setup,
        (
            "        items.add(ItemInner.asShadow(!getUserConfig().isPremium() ? AndroidUtilities.replaceSingleTag(LocaleController.getString(R.string.FolderShowTagsInfoPremium), Theme.key_windowBackgroundWhiteBlueHeader, AndroidUtilities.REPLACING_TAG_TYPE_LINKBOLD, () -> {\n"
            "            presentFragment(new PremiumPreviewFragment(\"settings\"));\n"
            "        }) : LocaleController.getString(R.string.FolderShowTagsInfo)));"
        ),
        "        items.add(ItemInner.asShadow(LocaleController.getString(R.string.FolderShowTagsInfo)));",
        "FiltersSetupActivity.java CG27 remove FolderShowTagsInfoPremium upsell footer",
        eol_patch_fn,
        marker="items.add(ItemInner.asShadow(LocaleController.getString(R.string.FolderShowTagsInfo)));",
    )
    _upgrade_or_patch(
        filters_setup,
        (
            (
                "            getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
                "            getMessagesStorage().saveDialogFiltersOrder();\n"
                "            TLRPC.TL_messages_updateDialogFiltersOrder req = new TLRPC.TL_messages_updateDialogFiltersOrder();\n"
                "            ArrayList<MessagesController.DialogFilter> filters = getMessagesController().getDialogFilters();\n"
                "            for (int a = 0, N = filters.size(); a < N; a++) {\n"
                "                MessagesController.DialogFilter filter = filters.get(a);\n"
                "                req.order.add(filter.id);\n"
                "            }"
            ),
        ),
        (
            "        getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "        getMessagesStorage().saveDialogFiltersOrder();\n"
            "        TLRPC.TL_messages_updateDialogFiltersOrder req = new TLRPC.TL_messages_updateDialogFiltersOrder();\n"
            "        ArrayList<MessagesController.DialogFilter> filters = getMessagesController().getDialogFilters();\n"
            "        for (int a = 0, N = filters.size(); a < N; a++) {\n"
            "            MessagesController.DialogFilter filter = filters.get(a);\n"
            "            req.order.add(filter.id);\n"
            "        }"
        ),
        (
            "        getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "        getMessagesStorage().saveDialogFiltersOrder();\n"
            "        TLRPC.TL_messages_updateDialogFiltersOrder req = new TLRPC.TL_messages_updateDialogFiltersOrder();\n"
            "        ArrayList<MessagesController.DialogFilter> filters = getMessagesController().getDialogFilters();\n"
            "        java.util.ArrayList<Integer> colgramOrder = new java.util.ArrayList<>(filters.size());\n"
            "        for (int a = 0, N = filters.size(); a < N; a++) {\n"
            "            MessagesController.DialogFilter filter = filters.get(a);\n"
            "            req.order.add(filter.id);\n"
            "            colgramOrder.add(filter.isDefault() ? 0 : filter.id);\n"
            "        }\n"
            "        org.colgram.core.ColgramFolderMetaStore.setLocalOrder(currentAccount, colgramOrder);"
        ),
        "FiltersSetupActivity.java CG27 persist local folder order including All Chats",
        eol_patch_fn,
        marker="ColgramFolderMetaStore.setLocalOrder(currentAccount, colgramOrder);",
    )
    _eol_replace(
        filters_setup,
        (
            "            if (item.viewType == VIEW_TYPE_CHECK) {\n"
            "                if (!getUserConfig().isPremium()) {\n"
            "                    showDialog(new PremiumFeatureBottomSheet(this, PremiumPreviewFragment.PREMIUM_FEATURE_FOLDER_TAGS, true));\n"
            "                    return;\n"
            "                }\n"
            "                TLRPC.TL_messages_toggleDialogFilterTags req = new TLRPC.TL_messages_toggleDialogFilterTags();\n"
            "                req.enabled = !getMessagesController().folderTags;\n"
            "                getMessagesController().setFolderTags(req.enabled);\n"
            "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (req.enabled && !loadedColors) {\n"
            "                        loadingFiltersForColors = true;"
        ),
        (
            "            if (item.viewType == VIEW_TYPE_CHECK) {\n"
            "                boolean colgramNextTags = !getMessagesController().folderTags;\n"
            "                org.colgram.core.ColgramFolderMetaStore.setLocalFolderTagsEnabled(currentAccount, colgramNextTags);\n"
            "                getMessagesController().setFolderTags(colgramNextTags);\n"
            "                if (view instanceof TextCheckCell) {\n"
            "                    ((TextCheckCell) view).setChecked(colgramNextTags);\n"
            "                }\n"
            "                getNotificationCenter().postNotificationName(NotificationCenter.dialogFiltersUpdated);\n"
            "                if (!getUserConfig().isPremium()) {\n"
            "                    return;\n"
            "                }\n"
            "                TLRPC.TL_messages_toggleDialogFilterTags req = new TLRPC.TL_messages_toggleDialogFilterTags();\n"
            "                req.enabled = colgramNextTags;\n"
            "                getConnectionsManager().sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                    if (req.enabled && !loadedColors) {\n"
            "                        loadingFiltersForColors = true;"
        ),
        "FiltersSetupActivity.java CG27 unlock Folder Tags toggle via local overlay",
        eol_patch_fn,
        marker="ColgramFolderMetaStore.setLocalFolderTagsEnabled(currentAccount, colgramNextTags);",
    )
    _upgrade_or_patch(
        filters_setup,
        (
            (
                "        if (\n"
                "            count - 1 >= getMessagesController().dialogFiltersLimitDefault && !getUserConfig().isPremium() ||\n"
                "            count >= getMessagesController().dialogFiltersLimitPremium\n"
                "        ) {\n"
                "            showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_FOLDERS, currentAccount, null));\n"
                "        } else if (navigationLayout != null) {"
            ),
        ),
        (
            "        if (\n"
            "            count - 1 >= getMessagesController().config.dialogFiltersLimitDefault.get() && !getUserConfig().isPremium() ||\n"
            "            count >= getMessagesController().config.dialogFiltersLimitPremium.get()\n"
            "        ) {\n"
            "            showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_FOLDERS, currentAccount, null));\n"
            "        } else if (navigationLayout != null) {"
        ),
        (
            "        if (\n"
            "            count - 1 >= getMessagesController().config.dialogFiltersLimitDefault.get() && !getUserConfig().isPremium() ||\n"
            "            count >= getMessagesController().config.dialogFiltersLimitPremium.get()\n"
            "        ) {\n"
            "            ColgramUiKit.showNotice(this, R.drawable.msg_folders, \"Сервер Telegram ограничивает число папок (\" + getMessagesController().config.dialogFiltersLimitDefault.get() + \") без подписки Premium.\", false);\n"
            "        } else if (navigationLayout != null) {"
        ),
        "FiltersSetupActivity.java CG27 honest notice on server folder limit",
        eol_patch_fn,
        marker="Сервер Telegram ограничивает число папок",
    )
    _eol_replace(
        filters_setup,
        "                    cell.setCheckBoxIcon(!getUserConfig().isPremium() ? R.drawable.permission_locked : 0);",
        "                    cell.setCheckBoxIcon(0);",
        "FiltersSetupActivity.java CG27 remove Folder Tags padlock icon",
        eol_patch_fn,
        marker="cell.setTextAndCheck(item.text, getMessagesController().folderTags, divider);\n                    cell.setCheckBoxIcon(0);",
    )
    _eol_replace(
        filters_setup,
        (
            "        private void resetDefaultPosition() {\n"
            "            if (UserConfig.getInstance(UserConfig.selectedAccount).isPremium()) {\n"
            "                return;\n"
            "            }"
        ),
        (
            "        private void resetDefaultPosition() {\n"
            "            if (true || UserConfig.getInstance(UserConfig.selectedAccount).isPremium()) {\n"
            "                return;\n"
            "            }"
        ),
        "FiltersSetupActivity.java CG27 allow moving All Chats folder anywhere",
        eol_patch_fn,
        marker="if (true || UserConfig.getInstance(UserConfig.selectedAccount).isPremium()) {\n                return;\n            }\n            ArrayList<MessagesController.DialogFilter>",
    )

    filter_tabs = os.path.join(ui, "Components", "FilterTabsView.java")
    _eol_replace(
        filter_tabs,
        (
            "            for (int a = 0, N = filters.size(); a < N; a++) {\n"
            "                MessagesController.DialogFilter filter = filters.get(a);\n"
            "                if (filter.isDefault()) {\n"
            "                    req.order.add(0);\n"
            "                } else {\n"
            "                    req.order.add(filter.id);\n"
            "                }\n"
            "            }\n"
            "            MessagesController.getInstance(UserConfig.selectedAccount).lockFiltersInternal();"
        ),
        (
            "            java.util.ArrayList<Integer> colgramTabOrder = new java.util.ArrayList<>(filters.size());\n"
            "            for (int a = 0, N = filters.size(); a < N; a++) {\n"
            "                MessagesController.DialogFilter filter = filters.get(a);\n"
            "                if (filter.isDefault()) {\n"
            "                    req.order.add(0);\n"
            "                    colgramTabOrder.add(0);\n"
            "                } else {\n"
            "                    req.order.add(filter.id);\n"
            "                    colgramTabOrder.add(filter.id);\n"
            "                }\n"
            "            }\n"
            "            org.colgram.core.ColgramFolderMetaStore.setLocalOrder(UserConfig.selectedAccount, colgramTabOrder);\n"
            "            MessagesController.getInstance(UserConfig.selectedAccount).lockFiltersInternal();"
        ),
        "FilterTabsView.java CG27 persist local folder tab order including All Chats",
        eol_patch_fn,
        marker="ColgramFolderMetaStore.setLocalOrder(UserConfig.selectedAccount, colgramTabOrder);",
    )
    _eol_replace(
        filter_tabs,
        "            if (MessagesController.getInstance(UserConfig.selectedAccount).premiumFeaturesBlocked() && (!isEditing || (viewHolder.getAdapterPosition() == 0 && tabs.get(0).isDefault && !UserConfig.getInstance(UserConfig.selectedAccount).isPremium()))) {",
        "            if (MessagesController.getInstance(UserConfig.selectedAccount).premiumFeaturesBlocked() && !isEditing) {",
        "FilterTabsView.java CG27 unlock getMovementFlags for All Chats tab",
        eol_patch_fn,
        marker="if (MessagesController.getInstance(UserConfig.selectedAccount).premiumFeaturesBlocked() && !isEditing) {",
    )
    _eol_replace(
        filter_tabs,
        "            if (MessagesController.getInstance(UserConfig.selectedAccount).premiumFeaturesBlocked() && ((source.getAdapterPosition() == 0 || target.getAdapterPosition() == 0) && !UserConfig.getInstance(UserConfig.selectedAccount).isPremium())) {",
        "            if (false && MessagesController.getInstance(UserConfig.selectedAccount).premiumFeaturesBlocked() && ((source.getAdapterPosition() == 0 || target.getAdapterPosition() == 0) && !UserConfig.getInstance(UserConfig.selectedAccount).isPremium())) {",
        "FilterTabsView.java CG27 unlock onMove for All Chats tab",
        eol_patch_fn,
        marker="if (false && MessagesController.getInstance(UserConfig.selectedAccount).premiumFeaturesBlocked() && ((source.getAdapterPosition() == 0",
    )
    _eol_replace(
        filter_tabs,
        (
            "        private final Runnable resetDefaultPosition = () ->  {\n"
            "            if (UserConfig.getInstance(UserConfig.selectedAccount).isPremium()) {\n"
            "                return;\n"
            "            }"
        ),
        (
            "        private final Runnable resetDefaultPosition = () ->  {\n"
            "            if (true || UserConfig.getInstance(UserConfig.selectedAccount).isPremium()) {\n"
            "                return;\n"
            "            }"
        ),
        "FilterTabsView.java CG27 disable All Chats tab snap-back",
        eol_patch_fn,
        marker="private final Runnable resetDefaultPosition = () ->  {\n            if (true || UserConfig.getInstance(UserConfig.selectedAccount).isPremium())",
    )

    filter_create = os.path.join(ui, "FilterCreateActivity.java")
    _eol_replace(
        filter_create,
        (
            "        req.filter.title = new TLRPC.TL_textWithEntities();\n"
            "        req.filter.title.text = newFilterName;\n"
            "        req.filter.title.entities = newFilterNameEntities;\n"
            "        req.filter.title_noanimate = newFilterNoanimate;\n"
            "        if (newFilterColor < 0) {\n"
            "            req.filter.flags &=~ 134217728;\n"
            "            req.filter.color = 0;\n"
            "        } else {\n"
            "            req.filter.flags |= 134217728;\n"
            "            req.filter.color = newFilterColor;\n"
            "        }"
        ),
        (
            "        final int colgramFilterAcc = fragment.getCurrentAccount();\n"
            "        final boolean colgramIsPrem = fragment.getUserConfig().isPremium();\n"
            "        org.colgram.core.ColgramFolderMetaStore.setFilterColor(colgramFilterAcc, filter.id, newFilterColor);\n"
            "        java.util.ArrayList<org.colgram.core.ColgramFolderMetaStore.CustomEmojiEntity> colgramRichEnts = new java.util.ArrayList<>();\n"
            "        if (newFilterNameEntities != null) {\n"
            "            for (int ceIdx = 0; ceIdx < newFilterNameEntities.size(); ceIdx++) {\n"
            "                TLRPC.MessageEntity me = newFilterNameEntities.get(ceIdx);\n"
            "                if (me instanceof TLRPC.TL_messageEntityCustomEmoji) {\n"
            "                    TLRPC.TL_messageEntityCustomEmoji ce = (TLRPC.TL_messageEntityCustomEmoji) me;\n"
            "                    long docId = ce.document_id != 0 ? ce.document_id : (ce.document != null ? ce.document.id : 0L);\n"
            "                    if (docId != 0L && ce.length > 0) {\n"
            "                        colgramRichEnts.add(new org.colgram.core.ColgramFolderMetaStore.CustomEmojiEntity(ce.offset, ce.length, docId));\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        org.colgram.core.ColgramFolderMetaStore.setRichTitle(\n"
            "                colgramFilterAcc, filter.id, newFilterName,\n"
            "                org.colgram.core.ColgramFolderMetaStore.encodeCustomEmojiEntities(colgramRichEnts),\n"
            "                newFilterNoanimate);\n"
            "        req.filter.title = new TLRPC.TL_textWithEntities();\n"
            "        req.filter.title.text = newFilterName;\n"
            "        req.filter.title.entities = colgramIsPrem ? newFilterNameEntities : new ArrayList<>();\n"
            "        req.filter.title_noanimate = colgramIsPrem && newFilterNoanimate;\n"
            "        if (newFilterColor < 0 || !colgramIsPrem) {\n"
            "            req.filter.flags &=~ 134217728;\n"
            "            req.filter.color = 0;\n"
            "        } else {\n"
            "            req.filter.flags |= 134217728;\n"
            "            req.filter.color = newFilterColor;\n"
            "        }"
        ),
        "FilterCreateActivity.java CG27 save local folder color & rich title, strip server flags when !isPremium",
        eol_patch_fn,
        marker="ColgramFolderMetaStore.setFilterColor(colgramFilterAcc, filter.id, newFilterColor);",
    )
    _upgrade_or_patch(
        filter_create,
        (
            (
                "                    cell.setAllowEntities(false);\n"
                "                    cell.editTextEmoji.getEditText().setEmojiColor(getThemedColor(Theme.key_featuredStickers_addButton));"
            ),
        ),
        (
            "                    cell.setAllowEntities(false);\n"
            "                    cell.setAllowEmojiSearch(true);\n"
            "                    cell.editTextEmoji.getEditText().setEmojiColor(getThemedColor(Theme.key_featuredStickers_addButton));"
        ),
        (
            "                    cell.setAllowEntities(false);\n"
            "                    cell.setAllowEmojiSearch(true);\n"
            "                    cell.editTextEmoji.allowEmojisForNonPremium(true);\n"
            "                    cell.editTextEmoji.getEditText().setEmojiColor(getThemedColor(Theme.key_featuredStickers_addButton));"
        ),
        "FilterCreateActivity.java CG27 allow custom/animated emoji in folder title",
        eol_patch_fn,
        marker="cell.editTextEmoji.allowEmojisForNonPremium(true);",
    )
    _eol_replace(
        filter_create,
        (
            "                    folderTagsHeader.setPreviewColor(!getUserConfig().isPremium() ? -1 : newFilterColor, false);\n"
            "                    folderTagsHeader.setText(LocaleController.getString(R.string.FolderTagColor));\n"
            "                    break;\n"
            "                }\n"
            "                case VIEW_TYPE_COLOR: {\n"
            "                    PeerColorActivity.PeerColorGrid cell = (PeerColorActivity.PeerColorGrid) holder.itemView;\n"
            "                    cell.setCloseAsLock(!getUserConfig().isPremium());\n"
            "                    cell.setSelected(!getUserConfig().isPremium() ? -1 : newFilterColor, false);\n"
            "                    cell.setOnColorClick(color -> {\n"
            "                        if (!getUserConfig().isPremium()) {\n"
            "                            showDialog(new PremiumFeatureBottomSheet(FilterCreateActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_FOLDER_TAGS, true));\n"
            "                            return;\n"
            "                        }\n"
            "                        cell.setSelected(newFilterColor = color, true);\n"
            "                        if (folderTagsHeader != null) {\n"
            "                            folderTagsHeader.setPreviewColor(!getUserConfig().isPremium() ? -1 : newFilterColor, true);\n"
            "                        }"
        ),
        (
            "                    folderTagsHeader.setPreviewColor(newFilterColor, false);\n"
            "                    folderTagsHeader.setText(LocaleController.getString(R.string.FolderTagColor));\n"
            "                    break;\n"
            "                }\n"
            "                case VIEW_TYPE_COLOR: {\n"
            "                    PeerColorActivity.PeerColorGrid cell = (PeerColorActivity.PeerColorGrid) holder.itemView;\n"
            "                    cell.setCloseAsLock(false);\n"
            "                    cell.setSelected(newFilterColor, false);\n"
            "                    cell.setOnColorClick(color -> {\n"
            "                        cell.setSelected(newFilterColor = color, true);\n"
            "                        if (folderTagsHeader != null) {\n"
            "                            folderTagsHeader.setPreviewColor(newFilterColor, true);\n"
            "                        }"
        ),
        "FilterCreateActivity.java CG27 unlock Folder Tag Color picker locally",
        eol_patch_fn,
        marker="cell.setCloseAsLock(false);\n                    cell.setSelected(newFilterColor, false);",
    )
    _upgrade_or_patch(
        filter_create,
        (
            (
                "            noTag.setTextColor(FilterCreateActivity.this.getThemedColor(Theme.key_windowBackgroundWhiteGrayText2));\n"
                "            noTag.setText(LocaleController.getString(getUserConfig().isPremium() ? R.string.FolderTagNoColor : R.string.FolderTagNoColorPremium));"
            ),
        ),
        (
            "            ThemeBind.textColor(noTag, Theme.key_windowBackgroundWhiteGrayText2, FilterCreateActivity.this.getResourceProvider());\n"
            "            noTag.setText(LocaleController.getString(getUserConfig().isPremium() ? R.string.FolderTagNoColor : R.string.FolderTagNoColorPremium));"
        ),
        (
            "            ThemeBind.textColor(noTag, Theme.key_windowBackgroundWhiteGrayText2, FilterCreateActivity.this.getResourceProvider());\n"
            "            noTag.setText(LocaleController.getString(R.string.FolderTagNoColor));"
        ),
        "FilterCreateActivity.java CG27 remove FolderTagNoColorPremium label (ctor)",
        eol_patch_fn,
        marker="ThemeBind.textColor(noTag, Theme.key_windowBackgroundWhiteGrayText2, FilterCreateActivity.this.getResourceProvider());\n            noTag.setText(LocaleController.getString(R.string.FolderTagNoColor));",
    )
    _eol_replace(
        filter_create,
        (
            "        public void setPreviewColor(int colorId, boolean animated) {\n"
            "            noTag.setText(LocaleController.getString(getUserConfig().isPremium() ? R.string.FolderTagNoColor : R.string.FolderTagNoColorPremium));"
        ),
        (
            "        public void setPreviewColor(int colorId, boolean animated) {\n"
            "            noTag.setText(LocaleController.getString(R.string.FolderTagNoColor));"
        ),
        "FilterCreateActivity.java CG27 remove FolderTagNoColorPremium label (setPreviewColor)",
        eol_patch_fn,
        marker="public void setPreviewColor(int colorId, boolean animated) {\n            noTag.setText(LocaleController.getString(R.string.FolderTagNoColor));",
    )
    _eol_replace(
        filter_create,
        (
            "            if (peers.size() > maxCount) {\n"
            "                showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, currentAccount, null));\n"
            "                return;\n"
            "            }"
        ),
        (
            "            if (peers.size() > maxCount) {\n"
            "                ColgramUiKit.showNotice(this, R.drawable.msg_folders, \"Сервер Telegram ограничивает число чатов в папке (\" + maxCount + \") без подписки Premium.\", false);\n"
            "                return;\n"
            "            }"
        ),
        "FilterCreateActivity.java CG27 honest notice on server chat-in-folder limit",
        eol_patch_fn,
        marker="Сервер Telegram ограничивает число чатов в папке",
    )
    _eol_replace(
        filter_create,
        (
            "        if (\"INVITE_PEERS_TOO_MUCH\".equals(err.text)) {\n"
            "            new LimitReachedBottomSheet(fragment, fragment.getContext(), LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, fragment.getCurrentAccount(), null).show();\n"
            "        } else if (\"PEERS_LIST_EMPTY\".equals(err.text)) {\n"
            "            factory.createErrorBulletin(LocaleController.getString(R.string.FolderLinkNoChatsError)).show();\n"
            "        } else if (\"USER_CHANNELS_TOO_MUCH\".equals(err.text)) {\n"
            "            factory.createErrorBulletin(LocaleController.getString(R.string.FolderLinkOtherAdminLimitError)).show();\n"
            "        } else if (\"CHANNELS_TOO_MUCH\".equals(err.text)) {\n"
            "            new LimitReachedBottomSheet(fragment, fragment.getContext(), LimitReachedBottomSheet.TYPE_TO0_MANY_COMMUNITIES, fragment.getCurrentAccount(), null).show();\n"
            "        } else if (\"INVITES_TOO_MUCH\".equals(err.text)) {\n"
            "            new LimitReachedBottomSheet(fragment, fragment.getContext(), LimitReachedBottomSheet.TYPE_FOLDER_INVITES, fragment.getCurrentAccount(), null).show();\n"
            "        } else if (\"CHATLISTS_TOO_MUCH\".equals(err.text)) {\n"
            "            new LimitReachedBottomSheet(fragment, fragment.getContext(), LimitReachedBottomSheet.TYPE_SHARED_FOLDERS, fragment.getCurrentAccount(), null).show();\n"
            "        } else if (\"INVITE_SLUG_EXPIRED\".equals(err.text)) {\n"
            "            factory.createErrorBulletin(LocaleController.getString(R.string.NoFolderFound)).show();\n"
            "        } else if (\"FILTER_INCLUDE_TOO_MUCH\".equals(err.text)) {\n"
            "            new LimitReachedBottomSheet(fragment, fragment.getContext(), LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, fragment.getCurrentAccount(), null).show();\n"
            "        } else if (\"DIALOG_FILTERS_TOO_MUCH\".equals(err.text)) {\n"
            "            new LimitReachedBottomSheet(fragment, fragment.getContext(), LimitReachedBottomSheet.TYPE_FOLDERS, fragment.getCurrentAccount(), null).show();"
        ),
        (
            "        if (\"INVITE_PEERS_TOO_MUCH\".equals(err.text) || \"FILTER_INCLUDE_TOO_MUCH\".equals(err.text)) {\n"
            "            ColgramUiKit.showNotice(fragment, R.drawable.msg_folders, \"Достигнут серверный лимит чатов в папке Telegram.\", false);\n"
            "        } else if (\"PEERS_LIST_EMPTY\".equals(err.text)) {\n"
            "            factory.createErrorBulletin(LocaleController.getString(R.string.FolderLinkNoChatsError)).show();\n"
            "        } else if (\"USER_CHANNELS_TOO_MUCH\".equals(err.text)) {\n"
            "            factory.createErrorBulletin(LocaleController.getString(R.string.FolderLinkOtherAdminLimitError)).show();\n"
            "        } else if (\"CHANNELS_TOO_MUCH\".equals(err.text)) {\n"
            "            ColgramUiKit.showNotice(fragment, R.drawable.msg_folders, \"Достигнут серверный лимит каналов/групп Telegram.\", false);\n"
            "        } else if (\"INVITES_TOO_MUCH\".equals(err.text)) {\n"
            "            ColgramUiKit.showNotice(fragment, R.drawable.msg_folders, \"Достигнут серверный лимит ссылок на папку Telegram.\", false);\n"
            "        } else if (\"CHATLISTS_TOO_MUCH\".equals(err.text)) {\n"
            "            ColgramUiKit.showNotice(fragment, R.drawable.msg_folders, \"Достигнут серверный лимит общих папок Telegram.\", false);\n"
            "        } else if (\"INVITE_SLUG_EXPIRED\".equals(err.text)) {\n"
            "            factory.createErrorBulletin(LocaleController.getString(R.string.NoFolderFound)).show();\n"
            "        } else if (\"DIALOG_FILTERS_TOO_MUCH\".equals(err.text)) {\n"
            "            ColgramUiKit.showNotice(fragment, R.drawable.msg_folders, \"Достигнут серверный лимит папок Telegram (10 без Premium).\", false);"
        ),
        "FilterCreateActivity.java CG27 honest notices on server folder RPC limit errors",
        eol_patch_fn,
        marker="Достигнут серверный лимит папок Telegram (10 без Premium).",
    )

    filter_chatlist = os.path.join(ui, "FilterChatlistActivity.java")
    _eol_replace(
        filter_chatlist,
        (
            "                    if (selectedPeers.size() + 1 > getMaxChats()) {\n"
            "                        showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, currentAccount, null));\n"
            "                        return;\n"
            "                    }"
        ),
        (
            "                    if (selectedPeers.size() + 1 > getMaxChats()) {\n"
            "                        ColgramUiKit.showNotice(this, R.drawable.msg_folders, \"Достигнут серверный лимит чатов в общей папке Telegram.\", false);\n"
            "                        return;\n"
            "                    }"
        ),
        "FilterChatlistActivity.java CG27 honest notice on max chats",
        eol_patch_fn,
        marker="Достигнут серверный лимит чатов в общей папке Telegram.",
    )
    _eol_replace(
        filter_chatlist,
        (
            "            if (err != null && \"INVITES_TOO_MUCH\".equals(err.text)) {\n"
            "                showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_FOLDER_INVITES, currentAccount, null));\n"
            "            } else if (err != null && \"INVITE_PEERS_TOO_MUCH\".equals(err.text)) {\n"
            "                showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, currentAccount, null));\n"
            "            } else if (err != null && \"CHATLISTS_TOO_MUCH\".equals(err.text)) {\n"
            "                showDialog(new LimitReachedBottomSheet(this, getContext(), LimitReachedBottomSheet.TYPE_SHARED_FOLDERS, currentAccount, null));\n"
            "            }"
        ),
        (
            "            if (err != null && (\"INVITES_TOO_MUCH\".equals(err.text) || \"INVITE_PEERS_TOO_MUCH\".equals(err.text) || \"CHATLISTS_TOO_MUCH\".equals(err.text))) {\n"
            "                ColgramUiKit.showNotice(this, R.drawable.msg_folders, \"Серверный лимит общих папок/ссылок Telegram (\" + err.text + \").\", false);\n"
            "            }"
        ),
        "FilterChatlistActivity.java CG27 honest notice on RPC folder invite limits",
        eol_patch_fn,
        marker="Серверный лимит общих папок/ссылок Telegram",
    )

    users_select = os.path.join(ui, "UsersSelectActivity.java")
    _upgrade_or_patch(
        users_select,
        (
            (
                "                    if (!(object instanceof String) && (!getUserConfig().isPremium() && selectedCount >= MessagesController.getInstance(currentAccount).dialogFiltersChatsLimitDefault) || selectedCount >= MessagesController.getInstance(currentAccount).dialogFiltersChatsLimitPremium) {\n"
                "                        LimitReachedBottomSheet limitReachedBottomSheet = new LimitReachedBottomSheet(this, context, LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, currentAccount, null);\n"
                "                        limitReachedBottomSheet.setCurrentValue(selectedCount);\n"
                "                        showDialog(limitReachedBottomSheet);\n"
                "                        return;\n"
                "                    }"
            ),
        ),
        (
            "                    if (!(object instanceof String) && (!getUserConfig().isPremium() && selectedCount >= MessagesController.getInstance(currentAccount).config.dialogFiltersChatsLimitDefault.get()) || selectedCount >= MessagesController.getInstance(currentAccount).config.dialogFiltersChatsLimitPremium.get()) {\n"
            "                        LimitReachedBottomSheet limitReachedBottomSheet = new LimitReachedBottomSheet(this, context, LimitReachedBottomSheet.TYPE_CHATS_IN_FOLDER, currentAccount, null);\n"
            "                        limitReachedBottomSheet.setCurrentValue(selectedCount);\n"
            "                        showDialog(limitReachedBottomSheet);\n"
            "                        return;\n"
            "                    }"
        ),
        (
            "                    if (!(object instanceof String) && (!getUserConfig().isPremium() && selectedCount >= MessagesController.getInstance(currentAccount).config.dialogFiltersChatsLimitDefault.get()) || selectedCount >= MessagesController.getInstance(currentAccount).config.dialogFiltersChatsLimitPremium.get()) {\n"
            "                        ColgramUiKit.showNotice(this, R.drawable.msg_folders, \"Серверный лимит чатов в папке Telegram (\" + selectedCount + \").\", false);\n"
            "                        return;\n"
            "                    }"
        ),
        "UsersSelectActivity.java CG27 honest notice on folder chat limit",
        eol_patch_fn,
        marker="Серверный лимит чатов в папке Telegram",
    )

    # =========================================================================
    # 3. Everywhere Else in the App — Pure Client Unlocks & Upsell Removal
    # =========================================================================

    # 3a. Native App Icons (Settings -> Chat Settings -> App Icon)
    icons_path = os.path.join(ui, "Cells", "AppIconsSelectorCell.java")
    _eol_replace(
        icons_path,
        (
            "            if (icon.premium && !UserConfig.hasPremiumOnAccounts()) {\n"
            "                fragment.showDialog(new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_APPLICATION_ICONS, true));\n"
            "                return;\n"
            "            }"
        ),
        (
            "            if (false && icon.premium && !UserConfig.hasPremiumOnAccounts()) {\n"
            "                fragment.showDialog(new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_APPLICATION_ICONS, true));\n"
            "                return;\n"
            "            }"
        ),
        "AppIconsSelectorCell.java CG27 unlock click on all native app icons",
        eol_patch_fn,
        marker="if (false && icon.premium && !UserConfig.hasPremiumOnAccounts()) {\n                fragment.showDialog",
    )
    _eol_replace(
        icons_path,
        "            if (icon.premium && !UserConfig.hasPremiumOnAccounts()) {\n                SpannableString str = new SpannableString(\"d \" + LocaleController.getString(icon.title));",
        "            if (false && icon.premium && !UserConfig.hasPremiumOnAccounts()) {\n                SpannableString str = new SpannableString(\"d \" + LocaleController.getString(icon.title));",
        "AppIconsSelectorCell.java CG27 remove lock badge on native app icons",
        eol_patch_fn,
        marker="if (false && icon.premium && !UserConfig.hasPremiumOnAccounts()) {\n                SpannableString str",
    )

    # 3b. Translate Entire Chats — all 4 remaining UI gates
    chat_act = os.path.join(ui, "ChatActivity.java")
    _eol_replace(
        chat_act,
        "                if (getUserConfig().isPremium() || currentChat != null && currentChat.autotranslation) {\n                    getMessagesController().getTranslateController().toggleTranslatingDialog(getDialogId());",
        "                if (getUserConfig().isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled() || currentChat != null && currentChat.autotranslation) {\n                    getMessagesController().getTranslateController().toggleTranslatingDialog(getDialogId());",
        "ChatActivity.java CG27 unlock top Translate bar tap",
        eol_patch_fn,
        marker=("org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled() || currentChat != null && currentChat.autotranslation", "getMessagesController().getTranslateController().hasDialogAccess(getDialogId())"),
    )
    lang_sel = os.path.join(ui, "LanguageSelectActivity.java")
    _eol_replace(
        lang_sel,
        "                        if (value && !getUserConfig().isPremium()) {\n                            showDialog(new PremiumFeatureBottomSheet(LanguageSelectActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_TRANSLATIONS, false));",
        "                        if (value && !getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n                            showDialog(new PremiumFeatureBottomSheet(LanguageSelectActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_TRANSLATIONS, false));",
        "LanguageSelectActivity.java CG27 unlock Translate Entire Chats toggle",
        eol_patch_fn,
        marker="!getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n                            showDialog(new PremiumFeatureBottomSheet(LanguageSelectActivity.this",
    )
    _eol_replace(
        lang_sel,
        "                        cell.setCheckBoxIcon(!getUserConfig().isPremium() ? R.drawable.permission_locked : 0);",
        "                        cell.setCheckBoxIcon((!getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) ? R.drawable.permission_locked : 0);",
        "LanguageSelectActivity.java CG27 remove padlock on Translate Entire Chats",
        eol_patch_fn,
        marker="(!getUserConfig().isPremium() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) ? R.drawable.permission_locked : 0",
    )
    translate_alert3 = os.path.join(ui, "Components", "TranslateAlert3.java")
    _eol_replace(
        translate_alert3,
        "                if (!UserConfig.getInstance(currentAccount).isPremium()) {\n                    final BaseFragment fragment = LaunchActivity.getSafeLastFragment();",
        "                if (!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n                    final BaseFragment fragment = LaunchActivity.getSafeLastFragment();",
        "TranslateAlert3.java CG27 unlock Translate Entire Chat row",
        eol_patch_fn,
        marker="!UserConfig.getInstance(currentAccount).isPremium() && !org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) {\n                    final BaseFragment fragment",
    )
    translate_btn = os.path.join(ui, "Components", "TranslateButton.java")
    _eol_replace(
        translate_btn,
        "        if (UserConfig.getInstance(currentAccount).isPremium() && detectedLanguageNameAccusative != null) {",
        "        if ((UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) && detectedLanguageNameAccusative != null) {",
        "TranslateButton.java CG27 unlock Do Not Translate Language menu item",
        eol_patch_fn,
        marker="UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isLocalTranslatorEnabled()) && detectedLanguageNameAccusative",
    )

    # 3c. Stories Save to Gallery & Stories HD Playback Quality
    peer_stories = os.path.join(ui, "Stories", "PeerStoriesView.java")
    _eol_replace(
        peer_stories,
        (
            "                        if (!unsupported && allowShare && !currentStory.isLive) {\n"
            "                            if (UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "                                ActionBarMenuItem.addItem(popupLayout, R.drawable.msg_gallery, getString(R.string.SaveToGallery), false, resourcesProvider).setOnClickListener(v -> {"
        ),
        (
            "                        if (!unsupported && allowShare && !currentStory.isLive) {\n"
            "                            if (UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled()) {\n"
            "                                ActionBarMenuItem.addItem(popupLayout, R.drawable.msg_gallery, getString(R.string.SaveToGallery), false, resourcesProvider).setOnClickListener(v -> {"
        ),
        "PeerStoriesView.java CG27 unlock Save Story to Gallery",
        eol_patch_fn,
        marker="UserConfig.getInstance(currentAccount).isPremium() || org.colgram.core.ColgramPremiumConfig.isBypassNoForwardsEnabled()) {\n                                ActionBarMenuItem.addItem(popupLayout, R.drawable.msg_gallery",
    )
    _eol_replace(
        peer_stories,
        (
            "        final boolean qualityFull = MessagesController.getInstance(currentAccount).storyQualityFull;\n"
            "        if (UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "            ActionBarMenuItem.addItem(popupLayout, qualityFull ? R.drawable.menu_quality_sd : R.drawable.menu_quality_hd,"
        ),
        (
            "        final boolean qualityFull = MessagesController.getInstance(currentAccount).storyQualityFull;\n"
            "        if (true || UserConfig.getInstance(currentAccount).isPremium()) {\n"
            "            ActionBarMenuItem.addItem(popupLayout, qualityFull ? R.drawable.menu_quality_sd : R.drawable.menu_quality_hd,"
        ),
        "PeerStoriesView.java CG27 unlock Stories HD Playback Quality menu",
        eol_patch_fn,
        marker="final boolean qualityFull = MessagesController.getInstance(currentAccount).storyQualityFull;\n        if (true || UserConfig.getInstance(currentAccount).isPremium())",
    )
    _upgrade_or_patch(
        mc_path,
        [
            (
                "    public boolean isStoryQualityFullOnAccount() {\n"
                "        return storyQualityFull;\n"
                "    }"
            ),
        ],
        (
            "    public boolean isStoryQualityFullOnAccount() {\n"
            "        return getUserConfig().isPremium() && storyQualityFull;\n"
            "    }"
        ),
        (
            "    public boolean isStoryQualityFullOnAccount() {\n"
            "        return storyQualityFull && ApplicationLoader.isConnectedToWiFi();\n"
            "    }"
        ),
        "MessagesController.java CG30 gate local Stories HD playback quality to Wi-Fi",
        eol_patch_fn,
        marker="public boolean isStoryQualityFullOnAccount() {\n        return storyQualityFull && ApplicationLoader.isConnectedToWiFi();",
    )

    # 3d. Allow installing emoji packs (for Saved Messages tags & local folder titles)
    stickers_alert = os.path.join(ui, "Components", "StickersAlert.java")
    _eol_replace(
        stickers_alert,
        "            if (stickerSet != null && stickerSet.set != null && stickerSet.set.emojis && !UserConfig.getInstance(currentAccount).isPremium() && customButtonDelegate == null) {",
        "            if (false && stickerSet != null && stickerSet.set != null && stickerSet.set.emojis && !UserConfig.getInstance(currentAccount).isPremium() && customButtonDelegate == null) {",
        "StickersAlert.java CG27 allow installing emoji packs without Premium",
        eol_patch_fn,
        marker="if (false && stickerSet != null && stickerSet.set != null && stickerSet.set.emojis",
    )
    emoji_packs_alert = os.path.join(ui, "Components", "EmojiPacksAlert.java")
    _eol_replace(
        emoji_packs_alert,
        "            if (premium && unlockButtonView != null && !UserConfig.getInstance(currentAccount).isPremium()) {",
        "            if (false && premium && unlockButtonView != null && !UserConfig.getInstance(currentAccount).isPremium()) {",
        "EmojiPacksAlert.java CG27 show Add button instead of Unlock on emoji packs",
        eol_patch_fn,
        marker="if (false && premium && unlockButtonView != null && !UserConfig.getInstance(currentAccount).isPremium())",
    )
    _eol_replace(
        emoji_packs_alert,
        (
            "    public void showPremiumAlert() {\n"
            "        if (fragment != null) {\n"
            "            new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_ANIMATED_EMOJI, false).show();\n"
            "        } else if (getContext() instanceof LaunchActivity) {\n"
            "            ((LaunchActivity) getContext()).presentFragment(new PremiumPreviewFragment(null));\n"
            "        }\n"
            "    }"
        ),
        (
            "    public void showPremiumAlert() {\n"
            "        org.telegram.ui.ColgramUiKit.showNotice(getContext(), R.drawable.msg_emoji_smiles, \"Набор эмодзи можно установить для тегов «Избранного» и названий папок Colgram.\", false);\n"
            "    }"
        ),
        "EmojiPacksAlert.java CG27 replace Premium upsell with honest notice",
        eol_patch_fn,
        marker="Набор эмодзи можно установить для тегов «Избранного»",
    )
    stickers_act = os.path.join(ui, "StickersActivity.java")
    _eol_replace(
        stickers_act,
        (
            "        } else if (cell.premiumButtonView == view) {\n"
            "            showDialog(new PremiumFeatureBottomSheet(this, PremiumPreviewFragment.PREMIUM_FEATURE_ANIMATED_EMOJI, false));\n"
            "        }"
        ),
        (
            "        } else if (cell.premiumButtonView == view) {\n"
            "            MediaDataController.getInstance(currentAccount).toggleStickerSet(getParentActivity(), set, 2, this, false, false);\n"
            "        }"
        ),
        "StickersActivity.java CG27 install emoji pack directly on premiumButtonView tap",
        eol_patch_fn,
        marker="} else if (cell.premiumButtonView == view) {\n            MediaDataController.getInstance(currentAccount).toggleStickerSet",
    )

    # 3e. StealthModeAlert -> redirect to Colgram Ghost Mode notice
    stealth_alert = os.path.join(ui, "Stories", "StealthModeAlert.java")
    _eol_replace(
        stealth_alert,
        (
            "            button.setButton(LocaleController.getString(R.string.UnlockStealthMode), v -> {\n"
            "                dismiss();\n"
            "                BaseFragment baseFragment = LaunchActivity.getLastFragment();\n"
            "                if (baseFragment != null) {\n"
            "                    PremiumFeatureBottomSheet sheet = new PremiumFeatureBottomSheet(baseFragment, PremiumPreviewFragment.PREMIUM_FEATURE_STORIES, false);\n"
            "                    baseFragment.showDialog(sheet);\n"
            "                }\n"
            "            });"
        ),
        (
            "            button.setButton(\"Включить Ghost Stories (Colgram)\", v -> {\n"
            "                org.colgram.core.ColgramConfig.setStealthStoriesEnabled(true);\n"
            "                dismiss();\n"
            "                org.telegram.ui.ColgramUiKit.showNotice(getContext(), R.drawable.msg_secret, \"Режим призрака для историй (Colgram Ghost Stories) включён!\", false);\n"
            "            });"
        ),
        "StealthModeAlert.java CG27 redirect UnlockStealthMode button to Colgram Ghost Stories",
        eol_patch_fn,
        marker="Включить Ghost Stories (Colgram)",
    )
    _eol_replace(
        stealth_alert,
        (
            "            if (!user.premium) {\n"
            "                dismiss();\n"
            "                BaseFragment baseFragment = LaunchActivity.getLastFragment();\n"
            "                if (baseFragment != null) {\n"
            "                    PremiumFeatureBottomSheet sheet = new PremiumFeatureBottomSheet(baseFragment, PremiumPreviewFragment.PREMIUM_FEATURE_STORIES, false);\n"
            "                    baseFragment.showDialog(sheet);\n"
            "                }\n"
            "            } else {"
        ),
        (
            "            if (!user.premium) {\n"
            "                org.colgram.core.ColgramConfig.setStealthStoriesEnabled(true);\n"
            "                dismiss();\n"
            "                org.telegram.ui.ColgramUiKit.showNotice(getContext(), R.drawable.msg_secret, \"Режим призрака для историй (Colgram Ghost Stories) включён!\", false);\n"
            "            } else {"
        ),
        "StealthModeAlert.java CG27 redirect StealthMode click to Colgram Ghost Stories",
        eol_patch_fn,
        marker="if (!user.premium) {\n                org.colgram.core.ColgramConfig.setStealthStoriesEnabled(true);",
    )

    # 3f. Suppress download-speed promo & STT trial-end upsells; route Ad-removal upsells to Colgram ad-blocker
    search_vp = os.path.join(ui, "Components", "SearchViewPager.java")
    _eol_replace(
        search_vp,
        (
            "                        } else {\n"
            "                            new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true).show();\n"
            "                        }"
        ),
        (
            "                        } else {\n"
            "                            org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                            removeAllAds();\n"
            "                            org.telegram.ui.ColgramUiKit.showNotice(fragment, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                        }"
        ),
        "SearchViewPager.java CG27 route Remove Ads to Colgram ad-blocker",
        eol_patch_fn,
        marker="ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n                            removeAllAds();",
    )
    _eol_replace(
        search_vp,
        "            parent.showDialog(new PremiumFeatureBottomSheet(parent, PremiumPreviewFragment.PREMIUM_FEATURE_DOWNLOAD_SPEED, true));",
        "            org.telegram.ui.ColgramUiKit.showNotice(parent, R.drawable.msg_download, \"Ускорение загрузки Colgram управляется в настройках Colgram.\", false);",
        "SearchViewPager.java CG27 suppress download speed Premium upsell",
        eol_patch_fn,
        marker="Ускорение загрузки Colgram управляется в настройках Colgram.",
    )
    _eol_replace(
        chat_act,
        (
            "            case OPTION_SPEED_PROMO: {\n"
            "                showDialog(new PremiumFeatureBottomSheet(ChatActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_DOWNLOAD_SPEED, true));\n"
            "                break;\n"
            "            }"
        ),
        (
            "            case OPTION_SPEED_PROMO: {\n"
            "                ColgramUiKit.showNotice(ChatActivity.this, R.drawable.msg_download, \"Ускорение загрузки Colgram управляется в настройках Colgram.\", false);\n"
            "                break;\n"
            "            }"
        ),
        "ChatActivity.java CG27 suppress OPTION_SPEED_PROMO Premium upsell",
        eol_patch_fn,
        marker="case OPTION_SPEED_PROMO: {\n                ColgramUiKit.showNotice",
    )
    _eol_replace(
        chat_act,
        (
            "        @Override\n"
            "        public void needShowPremiumBulletin(int type) {\n"
            "            if (type == 0) {"
        ),
        (
            "        @Override\n"
            "        public void needShowPremiumBulletin(int type) {\n"
            "            if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled()) {\n"
            "                return;\n"
            "            }\n"
            "            if (type == 0) {"
        ),
        "ChatActivity.java CG27 suppress STT trial-end Premium upsell when local STT enabled",
        eol_patch_fn,
        marker="public void needShowPremiumBulletin(int type) {\n            if (org.colgram.core.ColgramPremiumConfig.isLocalVoiceTranscribeEnabled())",
    )
    _ca_cg34_txt = open(chat_act, "r", encoding="utf-8", errors="ignore").read() if os.path.isfile(chat_act) else ""
    if "// colgram-cg34-bot-ad-hide-sync-1" not in _ca_cg34_txt:
        _eol_replace(
            chat_act,
            (
                "                                getMessagesController().disableAds(true);\n"
                "                            } else {\n"
                "                                showDialog(new PremiumFeatureBottomSheet(this, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true));\n"
                "                            }"
            ),
            (
                "                                getMessagesController().disableAds(true);\n"
                "                            } else {\n"
                "                                org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
                "                                botSponsoredMessage = null;\n"
                "                                updateTopPanel(true);\n"
                "                                ColgramUiKit.showNotice(this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
                "                            }"
            ),
            "ChatActivity.java CG27 route sponsored banner Remove Ads (1) to Colgram ad-blocker",
            eol_patch_fn,
            marker="org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n                                botSponsoredMessage = null;",
        )
    if "// colgram-cg34-bot-ad-hide-sync-2" not in _ca_cg34_txt:
        _eol_replace(
            chat_act,
            (
                "                        getMessagesController().disableAds(true);\n"
                "                    } else {\n"
                "                        showDialog(new PremiumFeatureBottomSheet(this, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true));\n"
                "                    }"
            ),
            (
                "                        getMessagesController().disableAds(true);\n"
                "                    } else {\n"
                "                        org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
                "                        botSponsoredMessage = null;\n"
                "                        updateTopPanel(true);\n"
                "                        ColgramUiKit.showNotice(this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
                "                    }"
            ),
            "ChatActivity.java CG27 route sponsored banner Remove Ads (2) to Colgram ad-blocker",
            eol_patch_fn,
            marker="org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n                        botSponsoredMessage = null;",
        )
    if "// colgram-cg34-hide-ads-order-and-sync" not in _ca_cg34_txt:
        _eol_replace(
            chat_act,
            (
                "            removeFromSponsored(selectedObject);\n"
                "            removeMessageWithThanos(selectedObject);\n"
                "        } else {\n"
                "            showDialog(new PremiumFeatureBottomSheet(ChatActivity.this, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true));\n"
                "        }"
            ),
            (
                "            removeFromSponsored(selectedObject);\n"
                "            removeMessageWithThanos(selectedObject);\n"
                "        } else {\n"
                "            org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
                "            removeFromSponsored(selectedObject);\n"
                "            removeMessageWithThanos(selectedObject);\n"
                "            ColgramUiKit.showNotice(ChatActivity.this, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
                "        }"
            ),
            "ChatActivity.java CG27 route hideAds() to Colgram ad-blocker",
            eol_patch_fn,
            marker="org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n            removeFromSponsored(selectedObject);",
        )
    photo_viewer = os.path.join(ui, "PhotoViewer.java")
    _eol_replace(
        photo_viewer,
        (
            "                } else {\n"
            "                    new PremiumFeatureBottomSheet(parentFragment, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true).show();\n"
            "                }"
        ),
        (
            "                } else {\n"
            "                    org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                    if (parentFragment instanceof ChatActivity) {\n"
            "                        ChatActivity chatActivity = (ChatActivity) parentFragment;\n"
            "                        chatActivity.removeFromSponsored(currentMessageObject);\n"
            "                        chatActivity.removeMessageWithThanos(currentMessageObject);\n"
            "                    }\n"
            "                    ColgramUiKit.showNotice(parentFragment, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                }"
        ),
        "PhotoViewer.java CG27 route sponsored media Remove Ads (1) to Colgram ad-blocker",
        eol_patch_fn,
        marker="org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n                    if (parentFragment instanceof ChatActivity)",
    )
    _eol_replace(
        photo_viewer,
        (
            "                    } else {\n"
            "                        new PremiumFeatureBottomSheet(parentFragment, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true).show();\n"
            "                    }"
        ),
        (
            "                    } else {\n"
            "                        org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                        if (parentFragment instanceof ChatActivity) {\n"
            "                            ChatActivity chatActivity = (ChatActivity) parentFragment;\n"
            "                            chatActivity.removeFromSponsored(currentMessageObject);\n"
            "                            chatActivity.removeMessageWithThanos(currentMessageObject);\n"
            "                        }\n"
            "                        ColgramUiKit.showNotice(parentFragment, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                    }"
        ),
        "PhotoViewer.java CG27 route sponsored media Remove Ads (2) to Colgram ad-blocker",
        eol_patch_fn,
        marker="org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n                        if (parentFragment instanceof ChatActivity)",
    )
    report_sheet = os.path.join(ui, "ReportBottomSheet.java")
    _eol_replace(
        report_sheet,
        (
            "                                        fragment.removeFromSponsored(message);\n"
            "                                        fragment.removeMessageWithThanos(message);\n"
            "                                    }, 200);\n"
            "                                }\n"
            "\n"
            "                                @Override\n"
            "                                public void onPremiumRequired() {\n"
            "                                    fragment.showDialog(new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true));\n"
            "                                }"
        ),
        (
            "                                        fragment.removeFromSponsored(message);\n"
            "                                        fragment.removeMessageWithThanos(message);\n"
            "                                    }, 200);\n"
            "                                }\n"
            "\n"
            "                                @Override\n"
            "                                public void onPremiumRequired() {\n"
            "                                    org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                                    fragment.removeFromSponsored(message);\n"
            "                                    fragment.removeMessageWithThanos(message);\n"
            "                                    ColgramUiKit.showNotice(fragment, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                                }"
        ),
        "ReportBottomSheet.java CG27 route ad report onPremiumRequired (1) to Colgram ad-blocker",
        eol_patch_fn,
        marker="fragment.removeMessageWithThanos(message);\n                                    ColgramUiKit.showNotice(fragment, R.drawable.msg_cancel",
    )
    _eol_replace(
        report_sheet,
        (
            "                                @Override\n"
            "                                public void onPremiumRequired() {\n"
            "                                    showPremium.run();\n"
            "//                                    fragment.showDialog(new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true));\n"
            "                                }"
        ),
        (
            "                                @Override\n"
            "                                public void onPremiumRequired() {\n"
            "                                    org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                                    if (done != null) done.run();\n"
            "                                    ColgramUiKit.showNotice(context, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                                }"
        ),
        "ReportBottomSheet.java CG27 route showPremium ad callback (2) to Colgram ad-blocker",
        eol_patch_fn,
        marker="if (done != null) done.run();\n                                    ColgramUiKit.showNotice(context, R.drawable.msg_cancel",
    )
    _eol_replace(
        report_sheet,
        (
            "                                        AndroidUtilities.runOnUIThread(remove);\n"
            "                                    }, 200);\n"
            "                                }\n"
            "\n"
            "                                @Override\n"
            "                                public void onPremiumRequired() {\n"
            "                                    fragment.showDialog(new PremiumFeatureBottomSheet(fragment, PremiumPreviewFragment.PREMIUM_FEATURE_ADS, true));\n"
            "                                }"
        ),
        (
            "                                        AndroidUtilities.runOnUIThread(remove);\n"
            "                                    }, 200);\n"
            "                                }\n"
            "\n"
            "                                @Override\n"
            "                                public void onPremiumRequired() {\n"
            "                                    org.colgram.core.ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);\n"
            "                                    AndroidUtilities.runOnUIThread(remove);\n"
            "                                    ColgramUiKit.showNotice(fragment, R.drawable.msg_cancel, \"Блокировка рекламы Colgram включена\", false);\n"
            "                                }"
        ),
        "ReportBottomSheet.java CG27 route ad report onPremiumRequired (3) to Colgram ad-blocker",
        eol_patch_fn,
        marker="AndroidUtilities.runOnUIThread(remove);\n                                    ColgramUiKit.showNotice(fragment, R.drawable.msg_cancel",
    )

    # =========================================================================
    # 4. Forward Message to Folder (ShareAlert + ChatActivity) + Multi-Account EditHistory
    # =========================================================================
    share_alert = os.path.join(ui, "Components", "ShareAlert.java")
    _eol_replace(
        share_alert,
        "        frameLayout.addView(searchView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.BOTTOM | Gravity.LEFT, 11, 7, 11, 11));",
        (
            "        if (sendingMessageObjects != null && org.telegram.ui.ColgramForwardFolderSheet.hasCustomFolders(currentAccount)) {\n"
            "            ImageView colgramFoldersBtn = new ImageView(context);\n"
            "            colgramFoldersBtn.setScaleType(ImageView.ScaleType.CENTER);\n"
            "            colgramFoldersBtn.setImageResource(R.drawable.msg_folders);\n"
            "            colgramFoldersBtn.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_dialogSearchIcon), PorterDuff.Mode.MULTIPLY));\n"
            "            colgramFoldersBtn.setBackground(Theme.createSelectorDrawable(getThemedColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));\n"
            "            colgramFoldersBtn.setContentDescription(\"Папки\");\n"
            "            colgramFoldersBtn.setOnClickListener(v -> {\n"
            "                org.telegram.ui.ColgramForwardFolderSheet.show(\n"
            "                        context, resourcesProvider, currentAccount, sendingMessageObjects, null,\n"
            "                        new org.telegram.ui.ColgramForwardFolderSheet.FolderActionCallback() {\n"
            "                            @Override\n"
            "                            public void onSelectDialogs(ArrayList<Long> dialogIds) {\n"
            "                                if (dialogIds == null || dialogIds.isEmpty()) return;\n"
            "                                MessagesController mc = MessagesController.getInstance(currentAccount);\n"
            "                                for (int i = 0; i < dialogIds.size(); i++) {\n"
            "                                    long did = dialogIds.get(i);\n"
            "                                    TLRPC.Dialog d = mc != null ? mc.dialogs_dict.get(did) : null;\n"
            "                                    if (d == null) {\n"
            "                                        d = new TLRPC.TL_dialog();\n"
            "                                        d.id = did;\n"
            "                                    }\n"
            "                                    selectedDialogs.put(did, d);\n"
            "                                }\n"
            "                                updateSelectedCount(2);\n"
            "                                if (listAdapter != null) {\n"
            "                                    listAdapter.notifyDataSetChanged();\n"
            "                                }\n"
            "                            }\n"
            "\n"
            "                            @Override\n"
            "                            public void onForwardNow(ArrayList<Long> dialogIds) {\n"
            "                                if (dialogIds == null || dialogIds.isEmpty()) return;\n"
            "                                selectedDialogs.clear();\n"
            "                                onSelectDialogs(dialogIds);\n"
            "                                sendInternal(true);\n"
            "                            }\n"
            "                        });\n"
            "            });\n"
            "            searchView.addAdditionalIcon(colgramFoldersBtn);\n"
            "        }\n"
            "        frameLayout.addView(searchView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.BOTTOM | Gravity.LEFT, 11, 7, 11, 11));"
        ),
        "ShareAlert.java CG27 add Folders button to searchView for Forward-to-Folder",
        eol_patch_fn,
        marker="searchView.addAdditionalIcon(colgramFoldersBtn);",
    )
    _eol_replace(
        share_alert,
        (
            "        AlertsCreator.ensurePaidMessagesMultiConfirmation(currentAccount, paidDialogIds, messagesCount, prices -> {\n"
            "            boolean hadPaid = false;\n"
            "            if (sendingMessageObjects != null) {\n"
            "                List<Long> removeKeys = new ArrayList<>();"
        ),
        (
            "        AlertsCreator.ensurePaidMessagesMultiConfirmation(currentAccount, paidDialogIds, messagesCount, prices -> {\n"
            "            boolean hadPaid = false;\n"
            "            if (sendingMessageObjects != null && org.colgram.core.ColgramForwardPacingPolicy.shouldUsePacedForward(selectedDialogs.size())) {\n"
            "                ArrayList<Long> colgramDids = new ArrayList<>(selectedDialogs.size());\n"
            "                java.util.HashMap<Long, MessageObject> colgramReplyTops = new java.util.HashMap<>();\n"
            "                java.util.HashMap<Long, Long> colgramMonoPeers = new java.util.HashMap<>();\n"
            "                for (int a = 0; a < selectedDialogs.size(); a++) {\n"
            "                    long key = selectedDialogs.keyAt(a);\n"
            "                    colgramDids.add(key);\n"
            "                    boolean isMonoForum = MessagesController.getInstance(currentAccount).isMonoForum(key);\n"
            "                    TLRPC.TL_forumTopic topic = selectedDialogTopics.get(selectedDialogs.get(key));\n"
            "                    if (topic != null && isMonoForum) {\n"
            "                        colgramMonoPeers.put(key, DialogObject.getPeerDialogId(topic.from_id));\n"
            "                    } else if (topic != null) {\n"
            "                        MessageObject replyTopMsg = new MessageObject(currentAccount, topic.topicStartMessage, false, false);\n"
            "                        replyTopMsg.isTopicMainMessage = true;\n"
            "                        colgramReplyTops.put(key, replyTopMsg);\n"
            "                    }\n"
            "                }\n"
            "                CharSequence colgramCap = (frameLayout2.getTag() != null && commentTextView.length() > 0 && text[0] != null) ? text[0] : null;\n"
            "                org.telegram.ui.ColgramFolderForwarder.forwardWithPacing(\n"
            "                        getContext(), parentFragment, currentAccount, colgramDids, sendingMessageObjects,\n"
            "                        colgramCap, entities, !showSendersName, false, !withSound,\n"
            "                        0, 0, video_timestamp, prices, colgramReplyTops, colgramMonoPeers, null);\n"
            "                if (delegate != null) {\n"
            "                    delegate.didShare();\n"
            "                }\n"
            "                dismiss();\n"
            "                return;\n"
            "            }\n"
            "            if (sendingMessageObjects != null) {\n"
            "                List<Long> removeKeys = new ArrayList<>();"
        ),
        "ShareAlert.java CG27 use paced ColgramFolderForwarder when >3 chats",
        eol_patch_fn,
        marker="ColgramForwardPacingPolicy.shouldUsePacedForward(selectedDialogs.size())",
    )

    _eol_replace(
        chat_act,
        (
            "        for (int j = 0; j < dids.size(); j++) {\n"
            "            TLRPC.Chat chat = getMessagesController().getChat(-dids.get(j).dialogId);\n"
            "            if (chat != null) {\n"
            "                for (int i = 0; i < fmessages.size(); i++) {\n"
            "                    int sendError = SendMessagesHelper.canSendMessageToChat(chat, fmessages.get(i));\n"
            "                    if (sendError != 0) {\n"
            "                        AlertsCreator.showSendMediaAlert(sendError, fragment, null);\n"
            "                        return false;\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        (
            "        if (dids.size() == 1) {\n"
            "            TLRPC.Chat chat = getMessagesController().getChat(-dids.get(0).dialogId);\n"
            "            if (chat != null) {\n"
            "                for (int i = 0; i < fmessages.size(); i++) {\n"
            "                    int sendError = SendMessagesHelper.canSendMessageToChat(chat, fmessages.get(i));\n"
            "                    if (sendError != 0) {\n"
            "                        AlertsCreator.showSendMediaAlert(sendError, fragment, null);\n"
            "                        return false;\n"
            "                    }\n"
            "                }\n"
            "            }\n"
            "        } else if (dids.size() > 1) {\n"
            "            ArrayList<MessagesStorage.TopicKey> colgramFilteredDids = new ArrayList<>(dids.size());\n"
            "            for (int j = 0; j < dids.size(); j++) {\n"
            "                MessagesStorage.TopicKey tk = dids.get(j);\n"
            "                TLRPC.Chat chat = getMessagesController().getChat(-tk.dialogId);\n"
            "                boolean ok = true;\n"
            "                if (chat != null) {\n"
            "                    for (int i = 0; i < fmessages.size(); i++) {\n"
            "                        if (SendMessagesHelper.canSendMessageToChat(chat, fmessages.get(i)) != 0) {\n"
            "                            ok = false;\n"
            "                            break;\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                if (ok) colgramFilteredDids.add(tk);\n"
            "            }\n"
            "            if (colgramFilteredDids.isEmpty()) {\n"
            "                ColgramUiKit.showNotice(fragment, R.drawable.msg_forward, \"Ни один из выбранных чатов не разрешает отправку этого сообщения.\", true);\n"
            "                return false;\n"
            "            }\n"
            "            dids.clear();\n"
            "            dids.addAll(colgramFilteredDids);\n"
            "        }"
        ),
        "ChatActivity.java CG27 skip individual unwritable chats instead of aborting multi-forward batch",
        eol_patch_fn,
        marker="ArrayList<MessagesStorage.TopicKey> colgramFilteredDids = new ArrayList<>(dids.size());",
    )
    _eol_replace(
        chat_act,
        (
            "                for (int a = 0; a < dids.size(); a++) {\n"
            "                    final long did = dids.get(a).dialogId;\n"
            "                    final Long price = prices == null ? (Long) 0L : prices.get(did);\n"
            "                    if (message != null) {\n"
            "                        final SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(message.toString(), did, null, null, null, true, null, null, null, notify, scheduleDate, scheduleRepeatPeriod, null, false);\n"
            "                        params.sendMessageChatArguments = getMessageChatSendParams();\n"
            "                        params.payStars = price == null ? 0 : price;\n"
            "                        params.monoForumPeer = getSendMonoForumPeerId();\n"
            "                        params.suggestionParams = messageSuggestionParams;\n"
            "                        getSendMessagesHelper().sendMessage(params);\n"
            "                    }\n"
            "                    getSendMessagesHelper().sendMessage(fmessages, did, false, false, notify, scheduleDate, scheduleRepeatPeriod, null, -1, price == null ? 0 : price, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
            "                }"
        ),
        (
            "                if (org.colgram.core.ColgramForwardPacingPolicy.shouldUsePacedForward(dids.size())) {\n"
            "                    ArrayList<Long> colgramFwdIds = new ArrayList<>(dids.size());\n"
            "                    for (int a = 0; a < dids.size(); a++) {\n"
            "                        colgramFwdIds.add(dids.get(a).dialogId);\n"
            "                    }\n"
            "                    org.telegram.ui.ColgramFolderForwarder.forwardWithPacing(\n"
            "                            getParentActivity(), ChatActivity.this, currentAccount, colgramFwdIds, fmessages,\n"
            "                            message, null, false, false, !notify,\n"
            "                            scheduleDate, scheduleRepeatPeriod, -1, prices, null, null, null);\n"
            "                } else {\n"
            "                    for (int a = 0; a < dids.size(); a++) {\n"
            "                        final long did = dids.get(a).dialogId;\n"
            "                        final Long price = prices == null ? (Long) 0L : prices.get(did);\n"
            "                        if (message != null) {\n"
            "                            final SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(message.toString(), did, null, null, null, true, null, null, null, notify, scheduleDate, scheduleRepeatPeriod, null, false);\n"
            "                            params.sendMessageChatArguments = getMessageChatSendParams();\n"
            "                            params.payStars = price == null ? 0 : price;\n"
            "                            params.monoForumPeer = getSendMonoForumPeerId();\n"
            "                            params.suggestionParams = messageSuggestionParams;\n"
            "                            getSendMessagesHelper().sendMessage(params);\n"
            "                        }\n"
            "                        getSendMessagesHelper().sendMessage(fmessages, did, false, false, notify, scheduleDate, scheduleRepeatPeriod, null, -1, price == null ? 0 : price, getSendMonoForumPeerId(), getSendMessageSuggestionParams());\n"
            "                    }\n"
            "                }"
        ),
        "ChatActivity.java CG27 use paced ColgramFolderForwarder when dids.size() > 3",
        eol_patch_fn,
        marker="ColgramForwardPacingPolicy.shouldUsePacedForward(dids.size())",
    )
    _eol_replace(
        chat_act,
        (
            "            org.telegram.ui.ColgramEditHistorySheet.show(\n"
            "                    getParentActivity(),\n"
            "                    histDid,\n"
            "                    histMsgId,\n"
            "                    curText,\n"
            "                    curEntities,\n"
            "                    curMediaPath,\n"
            "                    curIsVideo);"
        ),
        (
            "            org.telegram.ui.ColgramEditHistorySheet.show(\n"
            "                    getParentActivity(),\n"
            "                    currentAccount,\n"
            "                    histDid,\n"
            "                    histMsgId,\n"
            "                    curText,\n"
            "                    curEntities,\n"
            "                    curMediaPath,\n"
            "                    curIsVideo);"
        ),
        "ChatActivity.java CG27 pass currentAccount to ColgramEditHistorySheet.show",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramEditHistorySheet.show(\n                    getParentActivity(),\n                    currentAccount,",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn, koliti_enabled: bool = True) -> None:
    """Apply all Track 3 UI overhaul, HUD, and Client-Side Premium+ patches idempotently."""
    _ = koliti_enabled  # shared UI/Premium+ hooks are cleanly decoupled from Koliti via ColgramLocalStt reflection
    _patch_ui_cells_and_hud(repo_path, patch_file_fn, eol_patch_fn)
    _patch_premium_plus_features(repo_path, eol_patch_fn)
    _patch_cg27_premium_unlocks_and_forward_folders(repo_path, eol_patch_fn)
