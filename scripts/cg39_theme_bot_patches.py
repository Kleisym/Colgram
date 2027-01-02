# -*- coding: utf-8 -*-
"""CG39 Bot Red->Blue Press Bug Fix & Full Stock-Blue Theme Leak Elimination.

Eliminates the bot menu/command button Red -> Stock Blue press flash and sweeps
remaining stock-blue leaks across Cyber Red (#FF3344), custom accent colors,
imported .attheme files, and per-chat ThemeDelegate providers:

1. BotCommandsMenuView.java:
   - Makes `updateColors()` public, accepts `Theme.ResourcesProvider`, rebuilds
     `backgroundDrawable` with `Theme.createSimpleSelectorRoundRectDrawable` +
     `ColgramThemePolicy.resolvePressedAccent(...)`, refreshes text/icon ink via
     `ColgramThemePolicy.resolveSelectionCheckmarkInk(...)`, and refreshes on
     construction and window attach.
2. ChatActivityBotWebViewButton.java:
   - Adds `setResourcesProvider(...)` and public `updateColors()` rebuilding
     `rippleView` with theme-coherent pressed color and propagating to
     `menuButton.updateColors()`.
3. ChatActivityEnterView.java:
   - Passes `resourcesProvider` to `botCommandsMenuButton` and `botWebViewButton`,
     and calls both `.updateColors()` inside `ChatActivityEnterView.updateColors()`.
4. Theme.java:
   - Expands `colgramGuardImpl` (`customAccent != 0`) and `colgramEffectiveColor`
     to cover all pressed, voice, bot keyboard, tab, reply/top panel, dialog,
     telegram_color, checkbox, and InstantView primary accent keys.
   - Adds Universal Pressed-Hue Guard (`ColgramThemePolicy.resolvePressedAccent`)
     in both `colgramGuardImpl` and `colgramEnforceSmartContrast` (for per-chat
     `ThemeDelegate` providers).
   - Closes all missing Cyber Red (#FF3344) stock-blue leaks inside
     `colgramCyberOverride`.

Strictly 2-pass idempotent and EOL-preserving.
"""
from __future__ import annotations

import os
import pathlib
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_variants(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, new_norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(path, anchors[0].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg39_theme_bot_patches: missing anchor for {label} in {path}")


def _patch_bot_commands_menu_view(repo_str: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_str,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "bots",
        "BotCommandsMenuView.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    _bcmv_norm, _ = _read_norm(path)
    _bcmv_134_anchor = (
        "    Drawable backgroundDrawable;\n"
        "    boolean drawBackgroundDrawable = true;\n"
        "\n"
        "    public BotCommandsMenuView(Context context) {\n"
        "        super(context);\n"
        "        updateColors();\n"
        "        backDrawable.setMiniIcon(true);\n"
        "        backDrawable.setRotateToBack(false);\n"
        "        backDrawable.setRotation(0f, false);\n"
        "        backDrawable.setCallback(this);\n"
        "        textPaint.setTypeface(AndroidUtilities.bold());\n"
        "        backDrawable.setRoundCap();\n"
        "        backgroundDrawable = Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(16), Color.TRANSPARENT, backgroundRippleColor = Theme.getColor(Theme.key_featuredStickers_addButtonPressed));\n"
        "        backgroundDrawable.setCallback(this);\n"
        "        webViewAnimation.setCallback(this);\n"
        "        webViewAnimation.setMasterParent(this);\n"
        "        setContentDescription(getString(\"AccDescrBotMenu\", R.string.AccDescrBotMenu));\n"
        "    }\n"
        "\n"
        "    public void setDrawBackgroundDrawable(boolean drawBackgroundDrawable) {\n"
        "        this.drawBackgroundDrawable = drawBackgroundDrawable;\n"
        "        invalidate();\n"
        "    }\n"
        "\n"
        "    public void setWebView(boolean webView) {\n"
        "        isWebView = webView;\n"
        "        invalidate();\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public void updateColors() {\n"
        "        try {\n"
        "            paint.setColor(Theme.getColor(Theme.key_chat_messagePanelVoiceBackground));\n"
        "            int textColor = Theme.getColor(Theme.key_chat_messagePanelVoiceDuration);\n"
        "            backDrawable.setBackColor(textColor);\n"
        "            backDrawable.setIconColor(textColor);\n"
        "            if (webViewAnimation != null && (webViewAnimation != lastWebViewAnimation || textColor != lastWebViewAnimationColor)) {\n"
        "                lastWebViewAnimation = webViewAnimation;\n"
        "                lastWebViewAnimationColor = textColor;\n"
        "                webViewAnimation.setColorFilter(new PorterDuffColorFilter(textColor, PorterDuff.Mode.SRC_IN));\n"
        "            }\n"
        "            final int alpha = textPaint.getAlpha();\n"
        "            textPaint.setColor(textColor);\n"
        "            if (alpha != 255) {\n"
        "                textPaint.setAlpha(alpha);\n"
        "            }\n"
        "            invalidate();\n"
        "        } catch (Exception e) {\n"
        "            FileLog.e(e);\n"
        "        }\n"
        "    }"
    )
    if _bcmv_134_anchor in _bcmv_norm or "COLGRAM_CG39_BOT_MENU_COLORS = 1" in _bcmv_norm:
        changed |= _patch_variants(
            path,
            [_bcmv_134_anchor],
            (
                "    Drawable backgroundDrawable;\n"
                "    boolean drawBackgroundDrawable = true;\n"
                "    // COLGRAM_CG39_BOT_MENU_COLORS = 1\n"
                "    private Theme.ResourcesProvider resourcesProvider;\n"
                "\n"
                "    public BotCommandsMenuView(Context context) {\n"
                "        super(context);\n"
                "        backDrawable.setMiniIcon(true);\n"
                "        backDrawable.setRotateToBack(false);\n"
                "        backDrawable.setRotation(0f, false);\n"
                "        backDrawable.setCallback(this);\n"
                "        textPaint.setTypeface(AndroidUtilities.bold());\n"
                "        backDrawable.setRoundCap();\n"
                "        webViewAnimation.setCallback(this);\n"
                "        webViewAnimation.setMasterParent(this);\n"
                "        updateColors();\n"
                "        setContentDescription(getString(\"AccDescrBotMenu\", R.string.AccDescrBotMenu));\n"
                "    }\n"
                "\n"
                "    public void setResourcesProvider(Theme.ResourcesProvider resourcesProvider) {\n"
                "        this.resourcesProvider = resourcesProvider;\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    private int getThemedColor(int key) {\n"
                "        return Theme.getColor(key, resourcesProvider);\n"
                "    }\n"
                "\n"
                "    public void setDrawBackgroundDrawable(boolean drawBackgroundDrawable) {\n"
                "        this.drawBackgroundDrawable = drawBackgroundDrawable;\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    public void setWebView(boolean webView) {\n"
                "        isWebView = webView;\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    public void updateColors() {\n"
                "        try {\n"
                "            int bgColor = getThemedColor(Theme.key_chat_messagePanelVoiceBackground);\n"
                "            paint.setColor(bgColor);\n"
                "            int rawPressed = getThemedColor(Theme.key_featuredStickers_addButtonPressed);\n"
                "            int pressedColor = org.colgram.core.ColgramThemePolicy.resolvePressedAccent(bgColor, rawPressed);\n"
                "            if (backgroundDrawable != null) {\n"
                "                backgroundDrawable.setCallback(null);\n"
                "            }\n"
                "            backgroundDrawable = Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(16), Color.TRANSPARENT, backgroundRippleColor = pressedColor);\n"
                "            backgroundDrawable.setCallback(this);\n"
                "            backgroundDrawable.setState(getDrawableState());\n"
                "            int textColor = org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(\n"
                "                    getThemedColor(Theme.key_chat_messagePanelVoiceDuration), bgColor);\n"
                "            backDrawable.setBackColor(textColor);\n"
                "            backDrawable.setIconColor(textColor);\n"
                "            if (webViewAnimation != null && (webViewAnimation != lastWebViewAnimation || textColor != lastWebViewAnimationColor)) {\n"
                "                lastWebViewAnimation = webViewAnimation;\n"
                "                lastWebViewAnimationColor = textColor;\n"
                "                webViewAnimation.setColorFilter(new PorterDuffColorFilter(textColor, PorterDuff.Mode.SRC_IN));\n"
                "            }\n"
                "            final int alpha = textPaint.getAlpha();\n"
                "            textPaint.setColor(textColor);\n"
                "            if (alpha != 255) {\n"
                "                textPaint.setAlpha(alpha);\n"
                "            }\n"
                "            invalidate();\n"
                "        } catch (Exception e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    protected void onAttachedToWindow() {\n"
                "        super.onAttachedToWindow();\n"
                "        updateColors();\n"
                "    }"
            ),
            "BotCommandsMenuView make updateColors() public & rebuild pressed backgroundDrawable (CG39)",
            marker="COLGRAM_CG39_BOT_MENU_COLORS = 1",
            eol_patch_fn=eol_patch_fn,
        )
        changed |= _patch_variants(
            path,
            [
                (
                    "                final int rippleColor = Theme.getColor(Theme.key_featuredStickers_addButtonPressed);\n"
                    "                if (rippleColor != backgroundRippleColor) {\n"
                    "                    // follow theme changes\n"
                    "                    Theme.setSelectorDrawableColor(backgroundDrawable, backgroundRippleColor = rippleColor, true);\n"
                    "                }"
                ),
            ],
            (
                "                final int rippleColor = org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
                "                        paint.getColor(), getThemedColor(Theme.key_featuredStickers_addButtonPressed));\n"
                "                if (rippleColor != backgroundRippleColor) {\n"
                "                    // follow theme changes\n"
                "                    Theme.setSelectorDrawableColor(backgroundDrawable, backgroundRippleColor = rippleColor, true);\n"
                "                }"
            ),
            "BotCommandsMenuView.dispatchDraw resolve pressed ripple against paint color (CG39)",
            marker="org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n                        paint.getColor(),",
            eol_patch_fn=eol_patch_fn,
        )
    else:
        changed |= _patch_variants(
            path,
            [
                (
                    "    Drawable backgroundDrawable;\n"
                    "    boolean drawBackgroundDrawable = true;\n"
                    "\n"
                    "    public BotCommandsMenuView(Context context) {\n"
                    "        super(context);\n"
                    "        updateColors();\n"
                    "        backDrawable.setMiniIcon(true);\n"
                    "        backDrawable.setRotateToBack(false);\n"
                    "        backDrawable.setRotation(0f, false);\n"
                    "        backDrawable.setCallback(this);\n"
                    "        textPaint.setTypeface(AndroidUtilities.bold());\n"
                    "        backDrawable.setRoundCap();\n"
                    "        backgroundDrawable = Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(16), Color.TRANSPARENT, Theme.getColor(Theme.key_featuredStickers_addButtonPressed));\n"
                    "        backgroundDrawable.setCallback(this);\n"
                    "        webViewAnimation.setCallback(this);\n"
                    "        webViewAnimation.setMasterParent(this);\n"
                    "        setContentDescription(getString(\"AccDescrBotMenu\", R.string.AccDescrBotMenu));\n"
                    "    }\n"
                    "\n"
                    "    public void setDrawBackgroundDrawable(boolean drawBackgroundDrawable) {\n"
                    "        this.drawBackgroundDrawable = drawBackgroundDrawable;\n"
                    "        invalidate();\n"
                    "    }\n"
                    "\n"
                    "    public void setWebView(boolean webView) {\n"
                    "        isWebView = webView;\n"
                    "        invalidate();\n"
                    "    }\n"
                    "\n"
                    "    private void updateColors() {\n"
                    "        paint.setColor(Theme.getColor(Theme.key_chat_messagePanelVoiceBackground));\n"
                    "        int textColor = Theme.getColor(Theme.key_chat_messagePanelVoiceDuration);\n"
                    "        backDrawable.setBackColor(textColor);\n"
                    "        backDrawable.setIconColor(textColor);\n"
                    "        if (webViewAnimation != null) {\n"
                    "            webViewAnimation.setColorFilter(new PorterDuffColorFilter(textColor, PorterDuff.Mode.SRC_IN));\n"
                    "        }\n"
                    "        textPaint.setColor(textColor);\n"
                    "    }"
                ),
            ],
            (
                "    Drawable backgroundDrawable;\n"
                "    boolean drawBackgroundDrawable = true;\n"
                "    // COLGRAM_CG39_BOT_MENU_COLORS = 1\n"
                "    private Theme.ResourcesProvider resourcesProvider;\n"
                "\n"
                "    public BotCommandsMenuView(Context context) {\n"
                "        super(context);\n"
                "        backDrawable.setMiniIcon(true);\n"
                "        backDrawable.setRotateToBack(false);\n"
                "        backDrawable.setRotation(0f, false);\n"
                "        backDrawable.setCallback(this);\n"
                "        textPaint.setTypeface(AndroidUtilities.bold());\n"
                "        backDrawable.setRoundCap();\n"
                "        webViewAnimation.setCallback(this);\n"
                "        webViewAnimation.setMasterParent(this);\n"
                "        updateColors();\n"
                "        setContentDescription(getString(\"AccDescrBotMenu\", R.string.AccDescrBotMenu));\n"
                "    }\n"
                "\n"
                "    public void setResourcesProvider(Theme.ResourcesProvider resourcesProvider) {\n"
                "        this.resourcesProvider = resourcesProvider;\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    private int getThemedColor(int key) {\n"
                "        return Theme.getColor(key, resourcesProvider);\n"
                "    }\n"
                "\n"
                "    public void setDrawBackgroundDrawable(boolean drawBackgroundDrawable) {\n"
                "        this.drawBackgroundDrawable = drawBackgroundDrawable;\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    public void setWebView(boolean webView) {\n"
                "        isWebView = webView;\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    public void updateColors() {\n"
                "        int bgColor = getThemedColor(Theme.key_chat_messagePanelVoiceBackground);\n"
                "        paint.setColor(bgColor);\n"
                "        int rawPressed = getThemedColor(Theme.key_featuredStickers_addButtonPressed);\n"
                "        int pressedColor = org.colgram.core.ColgramThemePolicy.resolvePressedAccent(bgColor, rawPressed);\n"
                "        if (backgroundDrawable != null) {\n"
                "            backgroundDrawable.setCallback(null);\n"
                "        }\n"
                "        backgroundDrawable = Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(16), Color.TRANSPARENT, pressedColor);\n"
                "        backgroundDrawable.setCallback(this);\n"
                "        backgroundDrawable.setState(getDrawableState());\n"
                "        int textColor = org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(\n"
                "                getThemedColor(Theme.key_chat_messagePanelVoiceDuration), bgColor);\n"
                "        backDrawable.setBackColor(textColor);\n"
                "        backDrawable.setIconColor(textColor);\n"
                "        if (webViewAnimation != null) {\n"
                "            webViewAnimation.setColorFilter(new PorterDuffColorFilter(textColor, PorterDuff.Mode.SRC_IN));\n"
                "        }\n"
                "        textPaint.setColor(textColor);\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    protected void onAttachedToWindow() {\n"
                "        super.onAttachedToWindow();\n"
                "        updateColors();\n"
                "    }"
            ),
            "BotCommandsMenuView make updateColors() public & rebuild pressed backgroundDrawable (CG39)",
            marker="COLGRAM_CG39_BOT_MENU_COLORS = 1",
            eol_patch_fn=eol_patch_fn,
        )

    changed |= _patch_variants(
        path,
        [
            (
                "    @Override\n"
                "    protected void drawableStateChanged() {\n"
                "        super.drawableStateChanged();\n"
                "        backgroundDrawable.setState(getDrawableState());\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    public void jumpDrawablesToCurrentState() {\n"
                "        super.jumpDrawablesToCurrentState();\n"
                "        backgroundDrawable.jumpToCurrentState();\n"
                "    }"
            ),
        ],
        (
            "    @Override\n"
            "    protected void drawableStateChanged() {\n"
            "        super.drawableStateChanged();\n"
            "        // COLGRAM_CG39_BOT_MENU_DRAWABLE_GUARD = 1\n"
            "        if (backgroundDrawable != null) {\n"
            "            backgroundDrawable.setState(getDrawableState());\n"
            "        }\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public void jumpDrawablesToCurrentState() {\n"
            "        super.jumpDrawablesToCurrentState();\n"
            "        if (backgroundDrawable != null) {\n"
            "            backgroundDrawable.jumpToCurrentState();\n"
            "        }\n"
            "    }"
        ),
        "BotCommandsMenuView null-guard backgroundDrawable state dispatch (CG39)",
        marker="COLGRAM_CG39_BOT_MENU_DRAWABLE_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_chat_activity_bot_webview_button(repo_str: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_str,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "bots",
        "ChatActivityBotWebViewButton.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    _bwv_norm, _ = _read_norm(path)
    _bwv_134_anchor = (
        "    private boolean progressWasVisible;\n"
        "    private BotCommandsMenuView menuButton;\n"
        "\n"
        "    public ChatActivityBotWebViewButton(Context context) {\n"
        "        super(context);\n"
        "\n"
        "        textView = new TextView(context);\n"
        "        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);\n"
        "        textView.setSingleLine();\n"
        "        textView.setAlpha(0f);\n"
        "        textView.setGravity(Gravity.CENTER);\n"
        "        textView.setTypeface(AndroidUtilities.bold());\n"
        "        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
        "\n"
        "        progressView = new RadialProgressView(context);\n"
        "        progressView.setSize(AndroidUtilities.dp(18));\n"
        "        progressView.setAlpha(0f);\n"
        "        progressView.setScaleX(0);\n"
        "        progressView.setScaleY(0);\n"
        "        addView(progressView, LayoutHelper.createFrame(28, 28, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 12, 0));\n"
        "\n"
        "        rippleView = new View(context);\n"
        "        ThemeBind.selectorBackground(rippleView, Theme.createSelectorDrawable(Theme.getColor(Theme.key_featuredStickers_addButtonPressed), 2), null, ThemeBind.of(Theme.key_featuredStickers_addButtonPressed));\n"
        "        addView(rippleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
        "\n"
        "        setWillNotDraw(false);\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public void updateColors() {\n"
        "        try {\n"
        "            if (buttonColorThemed) {\n"
        "                buttonColor = Theme.getColor(Theme.key_featuredStickers_addButton);\n"
        "            }\n"
        "            if (backgroundColor != 0) {\n"
        "                backgroundColor = ColorUtils.blendARGB(Theme.getColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);\n"
        "                invalidate();\n"
        "            }\n"
        "        } catch (Exception e) {\n"
        "            FileLog.e(e);\n"
        "        }\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public void addColorKeys(HashSet<Integer> colors) {\n"
        "        colors.add(Theme.key_chat_messagePanelVoiceBackground);\n"
        "        colors.add(Theme.key_featuredStickers_addButton);\n"
        "    }\n"
        "\n"
        "    public void setBotMenuButton(BotCommandsMenuView menuButton) {\n"
        "        this.menuButton = menuButton;\n"
        "        invalidate();\n"
        "    }\n"
        "\n"
        "    public void setupButtonParams(boolean isActive, String text, int color, int textColor, boolean isProgressVisible) {\n"
        "        setClickable(isActive);\n"
        "        rippleView.setVisibility(isActive ? VISIBLE : GONE);\n"
        "        textView.setText(text);\n"
        "        textView.setTextColor(textColor);\n"
        "        buttonColor = color;\n"
        "        buttonColorThemed = false;\n"
        "        backgroundColor = ColorUtils.blendARGB(Theme.getColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);\n"
        "        rippleView.setBackground(Theme.createSelectorDrawable(BotWebViewContainer.getMainButtonRippleColor(buttonColor), 2));\n"
        "        invalidate();"
    )
    if _bwv_134_anchor in _bwv_norm or "COLGRAM_CG39_BOT_WEBVIEW_COLORS = 1" in _bwv_norm:
        changed |= _patch_variants(
            path,
            [_bwv_134_anchor],
            (
                "    private boolean progressWasVisible;\n"
                "    private BotCommandsMenuView menuButton;\n"
                "    // COLGRAM_CG39_BOT_WEBVIEW_COLORS = 1\n"
                "    private Theme.ResourcesProvider resourcesProvider;\n"
                "    private boolean hasCustomButtonColor;\n"
                "\n"
                "    public ChatActivityBotWebViewButton(Context context) {\n"
                "        super(context);\n"
                "\n"
                "        textView = new TextView(context);\n"
                "        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);\n"
                "        textView.setSingleLine();\n"
                "        textView.setAlpha(0f);\n"
                "        textView.setGravity(Gravity.CENTER);\n"
                "        textView.setTypeface(AndroidUtilities.bold());\n"
                "        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
                "\n"
                "        progressView = new RadialProgressView(context);\n"
                "        progressView.setSize(AndroidUtilities.dp(18));\n"
                "        progressView.setAlpha(0f);\n"
                "        progressView.setScaleX(0);\n"
                "        progressView.setScaleY(0);\n"
                "        addView(progressView, LayoutHelper.createFrame(28, 28, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 12, 0));\n"
                "\n"
                "        rippleView = new View(context);\n"
                "        addView(rippleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
                "\n"
                "        setWillNotDraw(false);\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    public void setResourcesProvider(Theme.ResourcesProvider resourcesProvider) {\n"
                "        this.resourcesProvider = resourcesProvider;\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    private int getThemedColor(int key) {\n"
                "        return Theme.getColor(key, resourcesProvider);\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    public void updateColors() {\n"
                "        try {\n"
                "            int baseVoice = getThemedColor(Theme.key_chat_messagePanelVoiceBackground);\n"
                "            if (!hasCustomButtonColor || buttonColorThemed) {\n"
                "                buttonColor = getThemedColor(Theme.key_featuredStickers_addButton);\n"
                "            }\n"
                "            backgroundColor = ColorUtils.blendARGB(baseVoice, buttonColor, progress);\n"
                "            int rippleColor = hasCustomButtonColor\n"
                "                    ? BotWebViewContainer.getMainButtonRippleColor(buttonColor)\n"
                "                    : org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
                "                            buttonColor, getThemedColor(Theme.key_featuredStickers_addButtonPressed));\n"
                "            if (rippleView != null) {\n"
                "                org.telegram.ui.ActionBar.ThemeBind.clear(rippleView);\n"
                "                rippleView.setBackground(Theme.createSelectorDrawable(rippleColor, 2));\n"
                "            }\n"
                "            if (menuButton != null) {\n"
                "                menuButton.updateColors();\n"
                "            }\n"
                "            invalidate();\n"
                "        } catch (Exception e) {\n"
                "            FileLog.e(e);\n"
                "        }\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    public void addColorKeys(HashSet<Integer> colors) {\n"
                "        colors.add(Theme.key_chat_messagePanelVoiceBackground);\n"
                "        colors.add(Theme.key_featuredStickers_addButton);\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    protected void onAttachedToWindow() {\n"
                "        super.onAttachedToWindow();\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    public void setBotMenuButton(BotCommandsMenuView menuButton) {\n"
                "        this.menuButton = menuButton;\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    public void setupButtonParams(boolean isActive, String text, int color, int textColor, boolean isProgressVisible) {\n"
                "        setClickable(isActive);\n"
                "        rippleView.setVisibility(isActive ? VISIBLE : GONE);\n"
                "        textView.setText(text);\n"
                "        textView.setTextColor(textColor);\n"
                "        hasCustomButtonColor = color != 0;\n"
                "        buttonColorThemed = !hasCustomButtonColor;\n"
                "        buttonColor = hasCustomButtonColor ? color : getThemedColor(Theme.key_featuredStickers_addButton);\n"
                "        backgroundColor = ColorUtils.blendARGB(getThemedColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);\n"
                "        int rippleColor = hasCustomButtonColor\n"
                "                ? BotWebViewContainer.getMainButtonRippleColor(buttonColor)\n"
                "                : org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
                "                        buttonColor, getThemedColor(Theme.key_featuredStickers_addButtonPressed));\n"
                "        org.telegram.ui.ActionBar.ThemeBind.clear(rippleView);\n"
                "        rippleView.setBackground(Theme.createSelectorDrawable(rippleColor, 2));\n"
                "        invalidate();"
            ),
            "ChatActivityBotWebViewButton add updateColors() & theme-coherent pressed ripple (CG39)",
            marker="COLGRAM_CG39_BOT_WEBVIEW_COLORS = 1",
            eol_patch_fn=eol_patch_fn,
        )
    else:
        changed |= _patch_variants(
            path,
            [
                (
                    "    private boolean progressWasVisible;\n"
                    "    private BotCommandsMenuView menuButton;\n"
                    "\n"
                    "    public ChatActivityBotWebViewButton(Context context) {\n"
                    "        super(context);\n"
                    "\n"
                    "        textView = new TextView(context);\n"
                    "        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);\n"
                    "        textView.setSingleLine();\n"
                    "        textView.setAlpha(0f);\n"
                    "        textView.setGravity(Gravity.CENTER);\n"
                    "        textView.setTypeface(AndroidUtilities.bold());\n"
                    "        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
                    "\n"
                    "        progressView = new RadialProgressView(context);\n"
                    "        progressView.setSize(AndroidUtilities.dp(18));\n"
                    "        progressView.setAlpha(0f);\n"
                    "        progressView.setScaleX(0);\n"
                    "        progressView.setScaleY(0);\n"
                    "        addView(progressView, LayoutHelper.createFrame(28, 28, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 12, 0));\n"
                    "\n"
                    "        rippleView = new View(context);\n"
                    "        rippleView.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_featuredStickers_addButtonPressed), 2));\n"
                    "        addView(rippleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
                    "\n"
                    "        setWillNotDraw(false);\n"
                    "    }\n"
                    "\n"
                    "    public void setBotMenuButton(BotCommandsMenuView menuButton) {\n"
                    "        this.menuButton = menuButton;\n"
                    "        invalidate();\n"
                    "    }\n"
                    "\n"
                    "    public void setupButtonParams(boolean isActive, String text, int color, int textColor, boolean isProgressVisible) {\n"
                    "        setClickable(isActive);\n"
                    "        rippleView.setVisibility(isActive ? VISIBLE : GONE);\n"
                    "        textView.setText(text);\n"
                    "        textView.setTextColor(textColor);\n"
                    "        buttonColor = color;\n"
                    "        backgroundColor = ColorUtils.blendARGB(Theme.getColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);\n"
                    "        rippleView.setBackground(Theme.createSelectorDrawable(BotWebViewContainer.getMainButtonRippleColor(buttonColor), 2));\n"
                    "        invalidate();"
                ),
            ],
            (
                "    private boolean progressWasVisible;\n"
                "    private BotCommandsMenuView menuButton;\n"
                "    // COLGRAM_CG39_BOT_WEBVIEW_COLORS = 1\n"
                "    private Theme.ResourcesProvider resourcesProvider;\n"
                "    private boolean hasCustomButtonColor;\n"
                "\n"
                "    public ChatActivityBotWebViewButton(Context context) {\n"
                "        super(context);\n"
                "\n"
                "        textView = new TextView(context);\n"
                "        textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);\n"
                "        textView.setSingleLine();\n"
                "        textView.setAlpha(0f);\n"
                "        textView.setGravity(Gravity.CENTER);\n"
                "        textView.setTypeface(AndroidUtilities.bold());\n"
                "        addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
                "\n"
                "        progressView = new RadialProgressView(context);\n"
                "        progressView.setSize(AndroidUtilities.dp(18));\n"
                "        progressView.setAlpha(0f);\n"
                "        progressView.setScaleX(0);\n"
                "        progressView.setScaleY(0);\n"
                "        addView(progressView, LayoutHelper.createFrame(28, 28, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 12, 0));\n"
                "\n"
                "        rippleView = new View(context);\n"
                "        addView(rippleView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.LEFT, 0, 0, 0, 0));\n"
                "\n"
                "        setWillNotDraw(false);\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    public void setResourcesProvider(Theme.ResourcesProvider resourcesProvider) {\n"
                "        this.resourcesProvider = resourcesProvider;\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    private int getThemedColor(int key) {\n"
                "        return Theme.getColor(key, resourcesProvider);\n"
                "    }\n"
                "\n"
                "    public void updateColors() {\n"
                "        int baseVoice = getThemedColor(Theme.key_chat_messagePanelVoiceBackground);\n"
                "        if (!hasCustomButtonColor) {\n"
                "            buttonColor = getThemedColor(Theme.key_featuredStickers_addButton);\n"
                "        }\n"
                "        backgroundColor = ColorUtils.blendARGB(baseVoice, buttonColor, progress);\n"
                "        int rippleColor = hasCustomButtonColor\n"
                "                ? BotWebViewContainer.getMainButtonRippleColor(buttonColor)\n"
                "                : org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
                "                        buttonColor, getThemedColor(Theme.key_featuredStickers_addButtonPressed));\n"
                "        if (rippleView != null) {\n"
                "            rippleView.setBackground(Theme.createSelectorDrawable(rippleColor, 2));\n"
                "        }\n"
                "        if (menuButton != null) {\n"
                "            menuButton.updateColors();\n"
                "        }\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    @Override\n"
                "    protected void onAttachedToWindow() {\n"
                "        super.onAttachedToWindow();\n"
                "        updateColors();\n"
                "    }\n"
                "\n"
                "    public void setBotMenuButton(BotCommandsMenuView menuButton) {\n"
                "        this.menuButton = menuButton;\n"
                "        invalidate();\n"
                "    }\n"
                "\n"
                "    public void setupButtonParams(boolean isActive, String text, int color, int textColor, boolean isProgressVisible) {\n"
                "        setClickable(isActive);\n"
                "        rippleView.setVisibility(isActive ? VISIBLE : GONE);\n"
                "        textView.setText(text);\n"
                "        textView.setTextColor(textColor);\n"
                "        hasCustomButtonColor = color != 0;\n"
                "        buttonColor = hasCustomButtonColor ? color : getThemedColor(Theme.key_featuredStickers_addButton);\n"
                "        backgroundColor = ColorUtils.blendARGB(getThemedColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);\n"
                "        int rippleColor = hasCustomButtonColor\n"
                "                ? BotWebViewContainer.getMainButtonRippleColor(buttonColor)\n"
                "                : org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
                "                        buttonColor, getThemedColor(Theme.key_featuredStickers_addButtonPressed));\n"
                "        rippleView.setBackground(Theme.createSelectorDrawable(rippleColor, 2));\n"
                "        invalidate();"
            ),
            "ChatActivityBotWebViewButton add updateColors() & theme-coherent pressed ripple (CG39)",
            marker="COLGRAM_CG39_BOT_WEBVIEW_COLORS = 1",
            eol_patch_fn=eol_patch_fn,
        )

    changed |= _patch_variants(
        path,
        [
            (
                "    public void setProgress(float progress) {\n"
                "        this.progress = progress;\n"
                "        backgroundColor = ColorUtils.blendARGB(Theme.getColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);"
            ),
        ],
        (
            "    public void setProgress(float progress) {\n"
            "        this.progress = progress;\n"
            "        // COLGRAM_CG39_BOT_WEBVIEW_PROGRESS_COLOR = 1\n"
            "        backgroundColor = ColorUtils.blendARGB(getThemedColor(Theme.key_chat_messagePanelVoiceBackground), buttonColor, progress);"
        ),
        "ChatActivityBotWebViewButton.setProgress use resourcesProvider theme color (CG39)",
        marker="COLGRAM_CG39_BOT_WEBVIEW_PROGRESS_COLOR = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_chat_activity_enter_view(repo_str: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_str,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components",
        "ChatActivityEnterView.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    changed |= _patch_variants(
        path,
        [
            (
                "        botCommandsMenuButton = new BotCommandsMenuView(getContext());\n"
                "        botCommandsMenuButton.setOnClickListener(view -> {"
            ),
        ],
        (
            "        botCommandsMenuButton = new BotCommandsMenuView(getContext());\n"
            "        // COLGRAM_CG39_BOT_MENU_PROVIDER = 1\n"
            "        botCommandsMenuButton.setResourcesProvider(resourcesProvider);\n"
            "        botCommandsMenuButton.setOnClickListener(view -> {"
        ),
        "ChatActivityEnterView pass resourcesProvider to BotCommandsMenuView (CG39)",
        marker="COLGRAM_CG39_BOT_MENU_PROVIDER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            (
                "        botWebViewButton = new ChatActivityBotWebViewButton(getContext());\n"
                "        botWebViewButton.setVisibility(GONE);"
            ),
        ],
        (
            "        botWebViewButton = new ChatActivityBotWebViewButton(getContext());\n"
            "        // COLGRAM_CG39_BOT_WEBVIEW_PROVIDER = 1\n"
            "        botWebViewButton.setResourcesProvider(resourcesProvider);\n"
            "        botWebViewButton.setVisibility(GONE);"
        ),
        "ChatActivityEnterView pass resourcesProvider to ChatActivityBotWebViewButton (CG39)",
        marker="COLGRAM_CG39_BOT_WEBVIEW_PROVIDER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            (
                "        if (botCommandsMenuContainer != null) {\n"
                "            botCommandsMenuContainer.updateColors();\n"
                "        }\n"
                "        if (botKeyboardView != null) {\n"
                "            botKeyboardView.updateColors();\n"
                "        }"
            ),
        ],
        (
            "        // COLGRAM_CG39_ENTER_BOT_UPDATE_COLORS = 1\n"
            "        if (botCommandsMenuButton != null) {\n"
            "            botCommandsMenuButton.updateColors();\n"
            "        }\n"
            "        if (botWebViewButton != null) {\n"
            "            botWebViewButton.updateColors();\n"
            "        }\n"
            "        if (botCommandsMenuContainer != null) {\n"
            "            botCommandsMenuContainer.updateColors();\n"
            "        }\n"
            "        if (botKeyboardView != null) {\n"
            "            botKeyboardView.updateColors();\n"
            "        }"
        ),
        "ChatActivityEnterView.updateColors refresh botCommandsMenuButton & botWebViewButton (CG39)",
        marker="COLGRAM_CG39_ENTER_BOT_UPDATE_COLORS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            (
                "        textFieldContainer.addView(aiButton, LayoutHelper.createFrame(DEFAULT_HEIGHT, DEFAULT_HEIGHT, Gravity.TOP | Gravity.LEFT, 0, 1, 0, 0));"
            ),
        ],
        (
            "        // COLGRAM_CG62_AI_EMOJI_CLEARANCE = 1\n"
            "        textFieldContainer.addView(aiButton, LayoutHelper.createFrame(DEFAULT_HEIGHT, DEFAULT_HEIGHT, Gravity.TOP | Gravity.LEFT, 2, 1, 0, 0));"
        ),
        "ChatActivityEnterView align aiButton left margin with emojiButton (CG62)",
        marker="COLGRAM_CG62_AI_EMOJI_CLEARANCE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    _ev_norm, _ = _read_norm(path)
    _ev_ai_cond = (
        "        final boolean show = (show_ || richDraftActive) && parentFragment != null && !parentFragment.isSecretChat() && (dictation == null || !dictation.isActive()); // [DICTATION] the styles island replaces it\n\n"
        if "&& (dictation == null || !dictation.isActive()); // [DICTATION] the styles island replaces it" in _ev_norm
        else (
            "        final boolean show = (show_ || richDraftActive) && parentFragment != null && !parentFragment.isSecretChat() && (dictation == null || !dictation.isActive()) // [DICTATION] the styles island replaces it\n"
            "            && !isAgentModelBarShown(); // [AGENT-MODEL] the text goes over the whole field\n\n"
            if "isAgentModelBarShown()" in _ev_norm
            else "        final boolean show = (show_ || richDraftActive) && parentFragment != null && !parentFragment.isSecretChat();\n\n"
        )
    )
    changed |= _patch_variants(
        path,
        [
            (
                "    private boolean shownAiButton;\n"
                "    private void showAiButton(boolean show_) {\n"
                + _ev_ai_cond
                + "        if (shownAiButton == show) return;\n"
                "        if (show) {\n"
                "            MessagesController.getInstance(currentAccount).getTonesController().load();\n"
                "        }\n"
                "        shownAiButton = show;"
            ),
        ],
        (
            "    private void colgramSyncTopButtonsClearance() {\n"
            "        // COLGRAM_CG62_AI_BTN_MIN_HEIGHT = 1\n"
            "        if (messageEditTextContainer == null) return;\n"
            "        final int wantMin = (shownAiButton || shownRichButton) ? dp(DEFAULT_HEIGHT * 2 + 4) : 0;\n"
            "        if (messageEditTextContainer.getMinimumHeight() != wantMin) {\n"
            "            messageEditTextContainer.setMinimumHeight(wantMin);\n"
            "            messageEditTextContainer.requestLayout();\n"
            "        }\n"
            "    }\n\n"
            "    private boolean shownAiButton;\n"
            "    private void showAiButton(boolean show_) {\n"
            + _ev_ai_cond
            + "        if (shownAiButton == show) return;\n"
            "        if (show) {\n"
            "            MessagesController.getInstance(currentAccount).getTonesController().load();\n"
            "        }\n"
            "        shownAiButton = show;\n"
            "        colgramSyncTopButtonsClearance();"
        ),
        "ChatActivityEnterView reserve vertical clearance so aiButton never overlaps emojiButton (CG62)",
        marker="COLGRAM_CG62_AI_BTN_MIN_HEIGHT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_variants(
        path,
        [
            (
                "        if (shownRichButton == show) return;\n"
                "        shownRichButton = show;\n"
                "        richButton.setVisibility(View.VISIBLE);"
            ),
        ],
        (
            "        if (shownRichButton == show) return;\n"
            "        shownRichButton = show;\n"
            "        // COLGRAM_CG62_RICH_BTN_MIN_HEIGHT = 1\n"
            "        colgramSyncTopButtonsClearance();\n"
            "        richButton.setVisibility(View.VISIBLE);"
        ),
        "ChatActivityEnterView reserve vertical clearance for richButton above attach/send button (CG62)",
        marker="COLGRAM_CG62_RICH_BTN_MIN_HEIGHT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_theme_java(repo_str: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_str,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar",
        "Theme.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 1. Expand colgramGuardImpl customAccent != 0 mapping to cover all pressed/voice/bot/dialog/tab/panel keys
    changed |= _patch_variants(
        path,
        [
            (
                "        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();\n"
                "        if (customAccent != 0) {\n"
                "            if (key == key_actionBarTabActiveText\n"
                "                    || key == key_actionBarTabLine\n"
                "                    || key == key_chats_actionBackground\n"
                "                    || key == key_chats_unreadCounter\n"
                "                    || key == key_switchTrackChecked\n"
                "                    || key == key_switch2TrackChecked\n"
                "                    || key == key_checkbox\n"
                "                    || key == key_radioBackgroundChecked\n"
                "                    || key == key_featuredStickers_addButton\n"
                "                    || key == key_dialogFloatingButton\n"
                "                    || key == key_chat_messagePanelSend\n"
                "                    || key == key_chat_goDownButtonCounterBackground) {\n"
                "                int bgKey = (key == key_dialogFloatingButton) ? key_dialogBackground : key_windowBackgroundWhite;\n"
                "                int winBg = colgramEffectiveColor(bgKey, colgramCyber, provider);\n"
                "                color = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
                "                        customAccent, winBg, 0xff7ec8ff, 0xff1565c0, 3.0);\n"
                "            } else if (key == key_windowBackgroundWhiteBlueText\n"
                "                    || key == key_windowBackgroundWhiteBlueText2\n"
                "                    || key == key_windowBackgroundWhiteBlueText4\n"
                "                    || key == key_windowBackgroundWhiteBlueHeader\n"
                "                    || key == key_windowBackgroundWhiteValueText) {\n"
                "                color = customAccent;\n"
                "            } else if (key == key_actionBarDefaultTitle) {\n"
                "                if (colgramDarkSurface) {\n"
                "                    color = customAccent;\n"
                "                }\n"
                "            } else if (key == key_chat_outBubble || key == key_chat_outBubbleGradient1) {\n"
                "                if (colgramDarkSurface) {\n"
                "                    color = colgramCustomDarkOutBubble(customAccent);\n"
                "                }\n"
                "            }\n"
                "        }"
            ),
        ],
        (
            "        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();\n"
            "        // COLGRAM_CG39_CUSTOM_ACCENT_COMPLETE = 1\n"
            "        if (customAccent != 0) {\n"
            "            if (key == key_actionBarTabActiveText\n"
            "                    || key == key_actionBarTabLine\n"
            "                    || key == key_chats_actionBackground\n"
            "                    || key == key_chats_unreadCounter\n"
            "                    || key == key_chats_tabUnreadActiveBackground\n"
            "                    || key == key_topics_unreadCounter\n"
            "                    || key == key_featuredStickers_unread\n"
            "                    || key == key_picker_badge\n"
            "                    || key == key_switchTrackChecked\n"
            "                    || key == key_switch2TrackChecked\n"
            "                    || key == key_switchTrackBlueChecked\n"
            "                    || key == key_checkbox\n"
            "                    || key == key_checkboxSquareBackground\n"
            "                    || key == key_dialogRoundCheckBox\n"
            "                    || key == key_chat_attachCheckBoxBackground\n"
            "                    || key == key_chat_attachActiveTab\n"
            "                    || key == key_radioBackgroundChecked\n"
            "                    || key == key_featuredStickers_addButton\n"
            "                    || key == key_featuredStickers_addButton2\n"
            "                    || key == key_dialogFloatingButton\n"
            "                    || key == key_chat_messagePanelSend\n"
            "                    || key == key_chat_messagePanelVoiceBackground\n"
            "                    || key == key_botKeyboard_button_primary\n"
            "                    || key == key_chat_recordedVoiceBackground\n"
            "                    || key == key_chat_goDownButtonCounterBackground\n"
            "                    || key == key_telegram_color\n"
            "                    || key == key_telegram_color_text\n"
            "                    || key == key_telegram_color_dialogsLogo\n"
            "                    || key == key_glass_tabSelected\n"
            "                    || key == key_glass_tabSelectedText\n"
            "                    || key == key_chat_emojiPanelIconSelected\n"
            "                    || key == key_chat_replyPanelLine\n"
            "                    || key == key_chat_topPanelLine\n"
            "                    || key == key_windowBackgroundChecked\n"
            "                    || key == key_progressCircle\n"
            "                    || key == key_dialog_inlineProgress\n"
            "                    || key == key_dialogLineProgress\n"
            "                    || key == key_chat_inQuote\n"
            "                    || key == key_chat_msgIvButtonPrimaryIn\n"
            "                    || key == key_chat_msgIvButtonPrimaryOut) {\n"
            "                int bgKey = (key == key_dialogFloatingButton || key == key_dialogRoundCheckBox\n"
            "                        || key == key_dialog_inlineProgress || key == key_dialogLineProgress)\n"
            "                        ? key_dialogBackground\n"
            "                        : (key == key_chat_messagePanelVoiceBackground || key == key_chat_messagePanelSend\n"
            "                                || key == key_chat_replyPanelLine)\n"
            "                                ? key_chat_messagePanelBackground\n"
            "                                : (key == key_chat_topPanelLine)\n"
            "                                        ? key_chat_topPanelBackground\n"
            "                                        : (key == key_chat_emojiPanelIconSelected)\n"
            "                                                ? key_chat_emojiPanelBackground\n"
            "                                                : key_windowBackgroundWhite;\n"
            "                int winBg = colgramEffectiveColor(bgKey, colgramCyber, provider);\n"
            "                int darkPressedFb = org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(customAccent);\n"
            "                color = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
            "                        customAccent, winBg, 0xffffffff, darkPressedFb != 0 ? darkPressedFb : 0xff101418, 3.0);\n"
            "            } else if (key == key_featuredStickers_addButtonPressed\n"
            "                    || key == key_chats_actionPressedBackground\n"
            "                    || key == key_chat_recordedVoiceDarkerBackground\n"
            "                    || key == key_chat_msgIvButtonPrimaryInPressed\n"
            "                    || key == key_chat_msgIvButtonPrimaryOutPressed) {\n"
            "                int winBg = colgramEffectiveColor(key_windowBackgroundWhite, colgramCyber, provider);\n"
            "                int darkPressedFb = org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(customAccent);\n"
            "                int baseAcc = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
            "                        customAccent, winBg, 0xffffffff, darkPressedFb != 0 ? darkPressedFb : 0xff101418, 3.0);\n"
            "                color = org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(baseAcc);\n"
            "            } else if (key == key_windowBackgroundWhiteBlueText\n"
            "                    || key == key_windowBackgroundWhiteBlueText2\n"
            "                    || key == key_windowBackgroundWhiteBlueText3\n"
            "                    || key == key_windowBackgroundWhiteBlueText4\n"
            "                    || key == key_windowBackgroundWhiteBlueText5\n"
            "                    || key == key_windowBackgroundWhiteBlueText6\n"
            "                    || key == key_windowBackgroundWhiteBlueText7\n"
            "                    || key == key_windowBackgroundWhiteBlueHeader\n"
            "                    || key == key_windowBackgroundWhiteBlueIcon\n"
            "                    || key == key_windowBackgroundWhiteBlueButton\n"
            "                    || key == key_windowBackgroundWhiteLinkText\n"
            "                    || key == key_windowBackgroundWhiteValueText\n"
            "                    || key == key_profile_tabSelectedText\n"
            "                    || key == key_chat_recordVoiceCancel\n"
            "                    || key == key_chat_replyPanelName\n"
            "                    || key == key_chat_topPanelTitle\n"
            "                    || key == key_dialogButton\n"
            "                    || key == key_dialogTextBlue\n"
            "                    || key == key_dialogTextBlue2\n"
            "                    || key == key_dialogTextBlue4\n"
            "                    || key == key_dialogTextLink\n"
            "                    || key == key_featuredStickers_addedIcon\n"
            "                    || key == key_featuredStickers_removeButtonText\n"
            "                    || key == key_chat_botSwitchToInlineText) {\n"
            "                color = customAccent;\n"
            "            } else if (key == key_actionBarDefaultTitle) {\n"
            "                if (colgramDarkSurface) {\n"
            "                    color = customAccent;\n"
            "                }\n"
            "            } else if (key == key_chat_outBubble || key == key_chat_outBubbleGradient1) {\n"
            "                if (colgramDarkSurface) {\n"
            "                    color = colgramCustomDarkOutBubble(customAccent);\n"
            "                }\n"
            "            }\n"
            "        }"
        ),
        "Theme.colgramGuardImpl map all missing pressed/voice/bot/dialog/tab/panel keys for customAccent (CG39)",
        marker="COLGRAM_CG39_CUSTOM_ACCENT_COMPLETE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 2. Universal Pressed-Hue Guard inside colgramGuardImpl (runs for ALL themes including Cyber & .attheme)
    changed |= _patch_variants(
        path,
        [
            (
                "        if (key == key_checkboxCheck) {\n"
                "            int rawCircle = colgramEffectiveColor(key_checkbox, colgramCyber, provider);\n"
                "            int circleFill = colgramResolveSelectionCircle(rawCircle, colgramCyber, colgramDarkSurface, customAccent, provider);\n"
                "            return org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(color, circleFill);\n"
                "        }\n"
                "        boolean colgramSmartContrast = org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() || colgramCyber;"
            ),
        ],
        (
            "        if (key == key_checkboxCheck) {\n"
            "            int rawCircle = colgramEffectiveColor(key_checkbox, colgramCyber, provider);\n"
            "            int circleFill = colgramResolveSelectionCircle(rawCircle, colgramCyber, colgramDarkSurface, customAccent, provider);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(color, circleFill);\n"
            "        }\n"
            "        // COLGRAM_CG39_PRESSED_HUE_GUARD = 1\n"
            "        if (key == key_featuredStickers_addButtonPressed) {\n"
            "            int baseAcc = colgramEffectiveColor(key_featuredStickers_addButton, colgramCyber, provider);\n"
            "            if (baseAcc == 0) {\n"
            "                baseAcc = colgramEffectiveColor(key_chat_messagePanelVoiceBackground, colgramCyber, provider);\n"
            "            }\n"
            "            return org.colgram.core.ColgramThemePolicy.resolvePressedAccent(baseAcc, color);\n"
            "        }\n"
            "        if (key == key_chats_actionPressedBackground) {\n"
            "            int baseAcc = colgramEffectiveColor(key_chats_actionBackground, colgramCyber, provider);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolvePressedAccent(baseAcc, color);\n"
            "        }\n"
            "        if (key == key_chat_recordedVoiceDarkerBackground) {\n"
            "            int baseAcc = colgramEffectiveColor(key_chat_recordedVoiceBackground, colgramCyber, provider);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolvePressedAccent(baseAcc, color);\n"
            "        }\n"
            "        if (key == key_chat_msgIvButtonPrimaryInPressed) {\n"
            "            int baseAcc = colgramEffectiveColor(key_chat_msgIvButtonPrimaryIn, colgramCyber, provider);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolvePressedAccent(baseAcc, color);\n"
            "        }\n"
            "        if (key == key_chat_msgIvButtonPrimaryOutPressed) {\n"
            "            int baseAcc = colgramEffectiveColor(key_chat_msgIvButtonPrimaryOut, colgramCyber, provider);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolvePressedAccent(baseAcc, color);\n"
            "        }\n"
            "        boolean colgramSmartContrast = org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() || colgramCyber;"
        ),
        "Theme.colgramGuardImpl add Universal Pressed-Hue Guard via ColgramThemePolicy.resolvePressedAccent (CG39)",
        marker="COLGRAM_CG39_PRESSED_HUE_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 3. Expand colgramEffectiveColor so pressed-hue guard sees customAccent for voice/bot/IV base keys
    changed |= _patch_variants(
        path,
        [
            (
                "        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();\n"
                "        if (customAccent != 0) {\n"
                "            if (key == key_chats_unreadCounter || key == key_chats_actionBackground\n"
                "                    || key == key_featuredStickers_addButton || key == key_dialogFloatingButton) {\n"
                "                int bgKey = (key == key_dialogFloatingButton) ? key_dialogBackground : key_windowBackgroundWhite;\n"
                "                int winBg = colgramEffectiveColor(bgKey, cyber, provider);\n"
                "                return org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
                "                        customAccent, winBg, 0xff7ec8ff, 0xff1565c0, 3.0);\n"
                "            }"
            ),
        ],
        (
            "        int customAccent = org.colgram.core.ColgramDesignConfig.getAccentColor();\n"
            "        // COLGRAM_CG39_EFFECTIVE_ACCENT = 1\n"
            "        if (customAccent != 0) {\n"
            "            if (key == key_chats_unreadCounter || key == key_chats_actionBackground\n"
            "                    || key == key_featuredStickers_addButton || key == key_dialogFloatingButton\n"
            "                    || key == key_chat_messagePanelVoiceBackground\n"
            "                    || key == key_botKeyboard_button_primary\n"
            "                    || key == key_chat_recordedVoiceBackground\n"
            "                    || key == key_chat_msgIvButtonPrimaryIn\n"
            "                    || key == key_chat_msgIvButtonPrimaryOut) {\n"
            "                int bgKey = (key == key_dialogFloatingButton) ? key_dialogBackground : key_windowBackgroundWhite;\n"
            "                int winBg = colgramEffectiveColor(bgKey, cyber, provider);\n"
            "                int darkPressedFb = org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(customAccent);\n"
            "                return org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
            "                        customAccent, winBg, 0xffffffff, darkPressedFb != 0 ? darkPressedFb : 0xff101418, 3.0);\n"
            "            }"
        ),
        "Theme.colgramEffectiveColor include voice/bot/IV base accent keys for customAccent (CG39)",
        marker="COLGRAM_CG39_EFFECTIVE_ACCENT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. Per-chat ThemeDelegate pressed-hue & customAccent guard inside colgramEnforceSmartContrast
    changed |= _patch_variants(
        path,
        [
            (
                "        colors.put(key_checkbox, selCircle);\n"
                "        colors.put(key_checkboxCheck, org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(\n"
                "                colgramMapColor(colors, key_checkboxCheck), selCircle));\n"
                "        if (!org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() && !cyber) {\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "        colors.put(key_checkbox, selCircle);\n"
            "        colors.put(key_checkboxCheck, org.colgram.core.ColgramThemePolicy.resolveSelectionCheckmarkInk(\n"
            "                colgramMapColor(colors, key_checkboxCheck), selCircle));\n"
            "        // COLGRAM_CG39_DELEGATE_PRESSED_GUARD = 1\n"
            "        if (selCustomAccent != 0) {\n"
            "            int darkPressedFb = org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(selCustomAccent);\n"
            "            int accFill = org.colgram.core.ColgramThemePolicy.ensureAccentReadable(\n"
            "                    selCustomAccent, selWinBg, 0xffffffff, darkPressedFb != 0 ? darkPressedFb : 0xff101418, 3.0);\n"
            "            int accPressed = org.colgram.core.ColgramThemePolicy.darkenAccentForPressed(accFill);\n"
            "            colors.put(key_featuredStickers_addButton, accFill);\n"
            "            colors.put(key_featuredStickers_addButton2, accFill);\n"
            "            colors.put(key_featuredStickers_addButtonPressed, accPressed);\n"
            "            colors.put(key_chats_actionBackground, accFill);\n"
            "            colors.put(key_chats_actionPressedBackground, accPressed);\n"
            "            colors.put(key_chat_messagePanelVoiceBackground, accFill);\n"
            "            colors.put(key_botKeyboard_button_primary, accFill);\n"
            "            colors.put(key_chat_recordedVoiceBackground, accFill);\n"
            "            colors.put(key_chat_recordedVoiceDarkerBackground, accPressed);\n"
            "            colors.put(key_chat_recordVoiceCancel, selCustomAccent);\n"
            "            colors.put(key_chat_msgIvButtonPrimaryIn, accFill);\n"
            "            colors.put(key_chat_msgIvButtonPrimaryOut, accFill);\n"
            "            colors.put(key_chat_msgIvButtonPrimaryInPressed, accPressed);\n"
            "            colors.put(key_chat_msgIvButtonPrimaryOutPressed, accPressed);\n"
            "        } else {\n"
            "            int addBase = cyber ? COLGRAM_CYBER_ACCENT : colgramMapColor(colors, key_featuredStickers_addButton);\n"
            "            if (addBase == 0) {\n"
            "                addBase = colgramMapColor(colors, key_chat_messagePanelVoiceBackground);\n"
            "            }\n"
            "            colors.put(key_featuredStickers_addButtonPressed,\n"
            "                    org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
            "                            addBase, colgramMapColor(colors, key_featuredStickers_addButtonPressed)));\n"
            "            int fabBase = cyber ? COLGRAM_CYBER_ACCENT : colgramMapColor(colors, key_chats_actionBackground);\n"
            "            colors.put(key_chats_actionPressedBackground,\n"
            "                    org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
            "                            fabBase, colgramMapColor(colors, key_chats_actionPressedBackground)));\n"
            "            int recBase = cyber ? COLGRAM_CYBER_ACCENT : colgramMapColor(colors, key_chat_recordedVoiceBackground);\n"
            "            colors.put(key_chat_recordedVoiceDarkerBackground,\n"
            "                    org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
            "                            recBase, colgramMapColor(colors, key_chat_recordedVoiceDarkerBackground)));\n"
            "            int ivInBase = cyber ? COLGRAM_CYBER_ACCENT : colgramMapColor(colors, key_chat_msgIvButtonPrimaryIn);\n"
            "            colors.put(key_chat_msgIvButtonPrimaryInPressed,\n"
            "                    org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
            "                            ivInBase, colgramMapColor(colors, key_chat_msgIvButtonPrimaryInPressed)));\n"
            "            int ivOutBase = cyber ? COLGRAM_CYBER_ACCENT : colgramMapColor(colors, key_chat_msgIvButtonPrimaryOut);\n"
            "            colors.put(key_chat_msgIvButtonPrimaryOutPressed,\n"
            "                    org.colgram.core.ColgramThemePolicy.resolvePressedAccent(\n"
            "                            ivOutBase, colgramMapColor(colors, key_chat_msgIvButtonPrimaryOutPressed)));\n"
            "            if (cyber) {\n"
            "                colors.put(key_chat_messagePanelVoiceBackground, COLGRAM_CYBER_ACCENT);\n"
            "                colors.put(key_botKeyboard_button_primary, COLGRAM_CYBER_ACCENT);\n"
            "            }\n"
            "        }\n"
            "        if (!org.colgram.core.ColgramDesignConfig.isSmartColorContrastEnabled() && !cyber) {\n"
            "            return;\n"
            "        }"
        ),
        "Theme.colgramEnforceSmartContrast guard pressed & bot/voice accent keys for per-chat ThemeDelegates (CG39)",
        marker="COLGRAM_CG39_DELEGATE_PRESSED_GUARD = 1",
        eol_patch_fn=eol_patch_fn,
    )

    # 5. Close all missing Cyber Red (#FF3344) stock-blue leaks in colgramCyberOverride
    changed |= _patch_variants(
        path,
        [
            (
                "        if (key == key_switchTrackBlue || key == key_switch2Track) {\n"
                "            return COLGRAM_CYBER_DIVIDER;\n"
                "        }\n"
                "        return 0;\n"
                "    }\n"
                "\n"
                "    private static boolean colgramIsReadableKey(int key) {"
            ),
        ],
        (
            "        if (key == key_switchTrackBlue || key == key_switch2Track) {\n"
            "            return COLGRAM_CYBER_DIVIDER;\n"
            "        }\n"
            "        // COLGRAM_CG39_CYBER_BLUE_LEAKS = 1\n"
            "        if (key == key_chat_messagePanelVoiceBackground\n"
            "                || key == key_botKeyboard_button_primary\n"
            "                || key == key_chat_recordedVoiceBackground\n"
            "                || key == key_chat_recordVoiceCancel\n"
            "                || key == key_radioBackgroundChecked\n"
            "                || key == key_checkboxSquareBackground\n"
            "                || key == key_dialogRoundCheckBox\n"
            "                || key == key_chat_attachCheckBoxBackground\n"
            "                || key == key_chat_attachActiveTab\n"
            "                || key == key_featuredStickers_addedIcon\n"
            "                || key == key_featuredStickers_removeButtonText\n"
            "                || key == key_windowBackgroundChecked\n"
            "                || key == key_windowBackgroundWhiteBlueButton\n"
            "                || key == key_progressCircle\n"
            "                || key == key_chat_inQuote\n"
            "                || key == key_chat_msgIvButtonPrimaryIn\n"
            "                || key == key_chat_msgIvButtonPrimaryOut) {\n"
            "            return COLGRAM_CYBER_ACCENT;\n"
            "        }\n"
            "        if (key == key_chat_recordedVoiceDarkerBackground\n"
            "                || key == key_chat_msgIvButtonPrimaryInPressed\n"
            "                || key == key_chat_msgIvButtonPrimaryOutPressed) {\n"
            "            return COLGRAM_CYBER_ACCENT_DARK;\n"
            "        }\n"
            "        if (key == key_chat_recordedVoiceProgress) {\n"
            "            return 0xffff9aa3;\n"
            "        }\n"
            "        if (key == key_chat_recordedVoiceProgressInner\n"
            "                || key == key_chat_recordedVoicePlayPause\n"
            "                || key == key_dialogRoundCheckBoxCheck\n"
            "                || key == key_checkboxSquareCheck\n"
            "                || key == key_chat_attachCheckBoxCheck) {\n"
            "            return 0xffffffff;\n"
            "        }\n"
            "        return 0;\n"
            "    }\n"
            "\n"
            "    private static boolean colgramIsReadableKey(int key) {"
        ),
        "Theme.colgramCyberOverride close all missing Cyber Red (#FF3344) stock-blue leaks (CG39)",
        marker="COLGRAM_CG39_CYBER_BLUE_LEAKS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def apply(repo_path: pathlib.Path, eol_patch_fn=None) -> bool:
    repo_str = os.fspath(repo_path)
    changed = False
    changed |= _patch_bot_commands_menu_view(repo_str, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity_bot_webview_button(repo_str, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity_enter_view(repo_str, eol_patch_fn=eol_patch_fn)
    changed |= _patch_theme_java(repo_str, eol_patch_fn=eol_patch_fn)
    return changed
