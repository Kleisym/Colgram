package org.colgram.core;

/** Pairs local UI paints with the surface they actually draw on. No Android dependency. */
public final class ColgramThemePolicy {
    private static final int BLACK = 0xff000000;
    private static final int WHITE = 0xffffffff;
    private static final int DEEP_DARK_INK = 0xff0a0d12;
    private static final double LIGHT_BUBBLE_LUMINANCE = 0.58;
    private static final int SATURATED_BUBBLE_CHROMA = 40;
    private static final double DARK_NEUTRAL_LUMINANCE = 0.175;
    private static final double TEXT = 4.5;
    private static final double CONTROL = 3.0;

    private ColgramThemePolicy() {}

    public static BotPalette forBotSheet(int window, int sheet, int title, int secondary,
                                         int accent, int onAccent, boolean cyber) {
        int windowSurface = opaque(window, WHITE);
        boolean night = luminance(windowSurface) < .2;
        int surface = opaque(sheet, windowSurface);
        if (cyber) {
            surface = 0xff16181e;
        } else if (night && luminance(surface) > .55) {
            surface = 0xff202c39;
        }
        int brand = opaque(accent, surface);
        if (cyber) {
            brand = 0xffff3344;
        } else if (chroma(brand) < 20) {
            // The global readability guard sometimes returned white instead of the button accent.
            brand = night ? 0xff58aee9 : 0xff2884bf;
        }
        return new BotPalette(surface, title, secondary, brand, onAccent, cyber);
    }

    public static final class BotPalette {
        public final int sheet, title, secondary, handle, accent, error;
        public final int field, fieldText, fieldHint, fieldStroke;
        public final int paste, pastePressed, pasteText;
        public final int button, buttonPressed, buttonText, badge, badgeIcon;

        private BotPalette(int sheet, int title, int secondary, int brand, int onAccent, boolean cyber) {
            this.sheet = sheet;
            this.title = ink(title, sheet, sheet, TEXT);
            this.secondary = ink(secondary, sheet, sheet, TEXT);
            handle = mix(sheet, this.title, .28);
            accent = ink(brand, sheet, sheet, TEXT);
            error = ink(contrast(WHITE, sheet) > contrast(BLACK, sheet)
                    ? 0xffff8290 : 0xffb92038, sheet, sheet, TEXT);

            field = mix(sheet, strongestInk(sheet), .065);
            fieldText = ink(title, field, field, TEXT);
            fieldHint = ink(secondary, field, field, TEXT);
            fieldStroke = ink(brand, field, sheet, CONTROL);

            int pasteEnd = opposite(strongestInk(field));
            paste = mix(field, pasteEnd, .15);
            pastePressed = mix(field, pasteEnd, .30);
            pasteText = ink(brand, paste, pastePressed, TEXT);

            int buttonEnd = luminance(brand) >= luminance(sheet) ? WHITE : BLACK;
            if (contrast(buttonEnd, sheet) < CONTROL) {
                buttonEnd = opposite(buttonEnd);
            }
            int fitted = fitFill(brand, buttonEnd, sheet);
            // Paint the active/pressed states toward the same endpoint so their shared
            // label and spinner never need to switch foreground mid-press.
            button = fitted;
            buttonPressed = mix(fitted, buttonEnd, .16);
            buttonText = ink(onAccent, button, buttonPressed, TEXT);
            badge = mix(sheet, brand, cyber ? .17 : .14);
            badgeIcon = ink(brand, badge, badge, CONTROL);
        }
    }

    public static HintPalette forStoryHint(int window, int fill, int link) {
        int surface = opaque(window, WHITE);
        int background = opaque(fill, surface);
        // The camera asset and close icon are white in the stock hint; honor their ink.
        if (contrast(WHITE, background) < TEXT || contrast(0x7dffffff, background) < CONTROL) {
            background = luminance(surface) < .2 ? 0xff36414f : 0xff272f38;
        }
        int linkInk = contrast(link, background) >= TEXT
                ? opaque(link, background) : ink(0xff85caff, background, background, TEXT);
        return new HintPalette(background, linkInk);
    }

    public static final class HintPalette {
        public final int background, link;
        public final int text = WHITE;

        private HintPalette(int background, int link) {
            this.background = background;
            this.link = link;
        }
    }

    /** Composites a potentially translucent foreground over a solid background. */
    public static int compositeOver(int fgArgb, int bgArgb) {
        int solidBg = solidSurface(bgArgb);
        return opaque(fgArgb, solidBg);
    }

    /**
     * Resolves a surface color to opaque ARGB without bleaching dark translucent surfaces to white.
     * Dark-RGB translucent surfaces composite over charcoal (#16181e); light-RGB surfaces over white.
     */
    public static int solidSurface(int bgArgb) {
        int alpha = bgArgb >>> 24;
        if (alpha >= 0xff) {
            return bgArgb | 0xff000000;
        }
        int fallback = perceivedLuma(bgArgb) < 128 ? 0xff16181e : WHITE;
        return opaque(bgArgb, fallback);
    }

    /** Resolves a translucent surface composited over an explicit underlying backdrop. */
    public static int solidSurfaceOver(int bgArgb, int underlyingBackdropArgb) {
        int solidBackdrop = solidSurface(underlyingBackdropArgb);
        if ((bgArgb >>> 24) >= 0xff) {
            return bgArgb | 0xff000000;
        }
        return opaque(bgArgb, solidBackdrop);
    }

    public static double contrast(int foreground, int background) {
        int solid = solidSurface(background);
        double a = luminance(opaque(foreground, solid));
        double b = luminance(solid);
        return (Math.max(a, b) + .05) / (Math.min(a, b) + .05);
    }

    /** Picks crisp white or dark charcoal ink depending on actual fill contrast (never same-on-same). */
    public static int contrastInkOn(int bgArgb) {
        int solid = solidSurfaceOver(bgArgb, 0xff202b36);
        double whiteContrast = contrast(WHITE, solid);
        double darkContrast = contrast(0xff101418, solid);
        return whiteContrast >= darkContrast ? WHITE : 0xff101418;
    }

    /**
     * Resolves the circular fill color for audio/voice/document download/play RadialProgress2
     * buttons drawn on {@code bubbleBg}. Guarantees >= 3.0:1 circle-vs-bubble contrast and
     * ensures the circle admits a >= 4.5:1 foreground icon via {@link #resolveMediaLoaderIcon}.
     */
    public static int resolveMediaLoaderCircle(int rawCircle, int bubbleBg, boolean cyber, boolean outgoing) {
        int solidBubble = solidSurface(bubbleBg);
        boolean darkBubble = luminance(solidBubble) < 0.25;
        if (!cyber && (rawCircle >>> 24) >= 0x80) {
            int cand = opaque(rawCircle, solidBubble);
            if (contrast(cand, solidBubble) >= CONTROL
                    && Math.max(contrast(WHITE, cand), contrast(DEEP_DARK_INK, cand)) >= TEXT) {
                return cand;
            }
        }
        int[] candidates;
        if (cyber) {
            candidates = outgoing
                    ? new int[]{WHITE, 0xff161c24, 0xffd92638}
                    : new int[]{0xffd92638, WHITE, 0xff161c24};
        } else if (darkBubble) {
            candidates = outgoing
                    ? new int[]{WHITE, 0xff52a8ff, 0xff2474d6}
                    : new int[]{0xff2474d6, 0xff52a8ff, WHITE};
        } else {
            candidates = outgoing
                    ? new int[]{0xff267a34, 0xff2474d6, 0xff161c24}
                    : new int[]{0xff2474d6, 0xff161c24, WHITE};
        }
        for (int cand : candidates) {
            if (contrast(cand, solidBubble) >= CONTROL
                    && Math.max(contrast(WHITE, cand), contrast(DEEP_DARK_INK, cand)) >= TEXT) {
                return cand;
            }
        }
        return contrast(WHITE, solidBubble) >= contrast(0xff161c24, solidBubble) ? WHITE : 0xff161c24;
    }

    /**
     * Resolves the download/play/pause/cancel icon or progress stroke drawn ON TOP of a circular
     * media loader button ({@code loaderCircle}). Guarantees >= 4.5:1 contrast against the circle
     * so the icon never blends into the button background in Cyber, Dark, Light, or custom themes.
     */
    public static int resolveMediaLoaderIcon(int rawIcon, int loaderCircle) {
        int solidCircle = solidSurface(loaderCircle);
        if ((rawIcon >>> 24) >= 0xb0 && contrast(rawIcon, solidCircle) >= TEXT) {
            return opaque(rawIcon, solidCircle);
        }
        return contrastInkOn(solidCircle);
    }

    /** Repairs dark foregrounds on dark surfaces without corrupting saturated accent/button/badge fills or dark scrims. */
    public static boolean shouldTreatAsDarkForeground(int lightDefaultColor,
                                                      boolean explicitForegroundKey,
                                                      boolean explicitFillOrAccentKey) {
        if (explicitFillOrAccentKey) {
            return false;
        }
        if (explicitForegroundKey) {
            return true;
        }
        if ((lightDefaultColor >>> 24) < 0xee) {
            return false;
        }
        return perceivedLuma(lightDefaultColor) < 128 && chroma(lightDefaultColor) < 40;
    }

    /**
     * Identifies genuine neutral light surface holes (white/light-gray backgrounds) so dark themes
     * never leave bright white strips behind white text, WITHOUT erasing saturated status dots,
     * green online circles (#4ecc5e), checkmarks, waveform fills, or sender name colors!
     */
    public static boolean shouldTreatAsLightSurface(int lightDefaultColor,
                                                    boolean explicitForegroundKey,
                                                    boolean explicitFillOrAccentKey) {
        if (explicitFillOrAccentKey || explicitForegroundKey) {
            return false;
        }
        if ((lightDefaultColor >>> 24) < 0x20) {
            return false;
        }
        return perceivedLuma(lightDefaultColor) >= 196 && chroma(lightDefaultColor) < 24;
    }

    /**
     * Guards text/icon paints against BOTH dark-on-dark, white-on-white, AND grey-on-grey on any surface.
     * Boosts low alpha when the original translucency drops contrast below {@code minContrast}, and
     * escalates to crisp white/black on mid-grey surfaces where muted inks cannot meet WCAG AA.
     */
    public static int ensureReadableOnSurface(int fgArgb, int bgArgb, int lightInk, int darkInk, double minContrast) {
        int alpha = fgArgb >>> 24;
        if (alpha < 0x20) {
            return fgArgb;
        }
        int solidBg = solidSurface(bgArgb);
        if (contrast(fgArgb, solidBg) >= minContrast) {
            return fgArgb;
        }
        int chosen = pickCandidateOnSurfaces(solidBg, solidBg, lightInk, darkInk, minContrast);
        return applySafeAlpha(chosen, alpha, solidBg, solidBg, minContrast);
    }

    /**
     * Guards a foreground that may appear on EITHER of two surfaces (e.g. windowWhite or windowGray,
     * dialogBackground or dialogBackgroundGray, messagePanel or glassTopPanel).
     */
    public static int ensureReadableOnSurfaces(int fgArgb, int bgA, int bgB, int lightInk, int darkInk, double minContrast) {
        int alpha = fgArgb >>> 24;
        if (alpha < 0x20) {
            return fgArgb;
        }
        int solidA = solidSurface(bgA);
        int solidB = solidSurface(bgB);
        double curWorst = Math.min(contrast(fgArgb, solidA), contrast(fgArgb, solidB));
        if (curWorst >= minContrast) {
            return fgArgb;
        }
        int chosen = pickCandidateOnSurfaces(solidA, solidB, lightInk, darkInk, minContrast);
        return applySafeAlpha(chosen, alpha, solidA, solidB, minContrast);
    }

    /**
     * Keeps chromatic accent colors (sender names, reply titles, section headers, links, checkmarks)
     * faithful to their hue while smoothly lightening/darkening toward white/black until WCAG contrast
     * reaches {@code minContrast}. Neutral greys fall back to crisp readable inks.
     */
    public static int ensureAccentReadable(int fgArgb, int bgArgb, int fallbackLight, int fallbackDark, double minContrast) {
        int alpha = fgArgb >>> 24;
        if (alpha < 0x20) {
            return fgArgb;
        }
        int solidBg = solidSurface(bgArgb);
        boolean saturatedColoredBg = chroma(solidBg) >= SATURATED_BUBBLE_CHROMA
                && luminance(solidBg) < LIGHT_BUBBLE_LUMINANCE;
        if (saturatedColoredBg) {
            int effFg = opaque(fgArgb, solidBg);
            if (luminance(effFg) > luminance(solidBg) && contrast(fgArgb, solidBg) >= minContrast) {
                return fgArgb;
            }
            int baseOpaque = fgArgb | 0xff000000;
            if (chroma(baseOpaque) >= 18) {
                for (int step = 1; step <= 24; step++) {
                    int candidate = mix(baseOpaque, WHITE, step / 24.0);
                    if (contrast(candidate, solidBg) >= minContrast) {
                        return candidate;
                    }
                }
            }
            return (perceivedLuma(fallbackLight) >= 220) ? fallbackLight : WHITE;
        }
        if (contrast(fgArgb, solidBg) >= minContrast) {
            return fgArgb;
        }
        int baseOpaque = fgArgb | 0xff000000;
        if (chroma(baseOpaque) >= 18) {
            int targetEnd = contrast(WHITE, solidBg) >= contrast(BLACK, solidBg) ? WHITE : BLACK;
            for (int step = 1; step <= 24; step++) {
                int candidate = mix(baseOpaque, targetEnd, step / 24.0);
                if (contrast(candidate, solidBg) >= minContrast) {
                    return candidate;
                }
            }
            return targetEnd;
        }
        return ensureReadableOnSurface(fgArgb, solidBg, fallbackLight, fallbackDark, minContrast);
    }

    /**
     * Resolves readable checkmark / status icon ink (sent, read, clock, mute, pin) on dialog rows
     * or chat surfaces, guaranteeing {@code >= 4.5:1} contrast on dark, light, and mid-grey surfaces.
     */
    public static int resolveCheckmarkInk(int fgArgb, int bgArgb, int lightAccent, int darkAccent) {
        int solidBg = solidSurface(bgArgb);
        if ((fgArgb >>> 24) >= 0x20 && contrast(fgArgb, solidBg) >= TEXT) {
            return fgArgb;
        }
        return ensureAccentReadable(fgArgb, solidBg, lightAccent, darkAccent, TEXT);
    }

    /**
     * Resolves reply panel / glass overlay text and icon ink against the panel background.
     * Guarantees {@code >= 7.0:1} (or max {@code >= 4.58:1} on mid-grey) for primary text and
     * {@code >= 4.5:1} for secondary text / icons even when the panel is translucent or mid-grey.
     */
    public static int resolveReplyPanelInk(int fgArgb, int panelBgArgb, boolean primary) {
        int solidBg = solidSurface(panelBgArgb);
        double minC = primary ? 7.0 : TEXT;
        int lightInk = primary ? 0xfff4f7fb : 0xffdce6f4;
        int darkInk = primary ? 0xff14181e : 0xff222a35;
        return ensureReadableOnSurface(fgArgb, solidBg, lightInk, darkInk, minC);
    }

    /** Relative WCAG luminance [0.0..1.0] of the RGB channels of a color. */
    public static double relativeLuminance(int color) {
        return luminance(color);
    }

    /** Computes the average opaque color across non-zero surface stops (e.g. bubble + gradients). */
    public static int averageSurfaceColor(int base, int g1, int g2, int g3) {
        int r = 0, g = 0, b = 0, count = 0;
        int[] cols = new int[]{base, g1, g2, g3};
        for (int c : cols) {
            if (c == 0 || (c >>> 24) < 0x20) continue;
            int solid = solidSurface(c);
            r += (solid >>> 16) & 255;
            g += (solid >>> 8) & 255;
            b += solid & 255;
            count++;
        }
        if (count == 0) return solidSurface(base);
        return 0xff000000 | ((r / count) << 16) | ((g / count) << 8) | (b / count);
    }

    /**
     * Resolves readable primary or secondary text/icon ink for outgoing or incoming chat bubbles.
     * - ANY colored/saturated bubble (purple, violet, blue, indigo, crimson, teal, dark-green) with
     *   relative luminance {@code < 0.58} ALWAYS receives crisp WHITE ink ({@code onDarkInk}, e.g.
     *   {@code 0xFFFFFFFF} for text/reply/checkmarks and {@code 0xEBFFFFFF} for timestamps/views)
     *   because human perception (Helmholtz-Kohlrausch) reads saturated bubbles as dark even when
     *   pure WCAG 2.0 sRGB luminance scores black marginally higher.
     * - Dark neutral bubbles ({@code L <= 0.175}) receive crisp WHITE ink meeting {@code minContrast}.
     * - Genuinely light/pastel/white bubbles ({@code L >= 0.58}) and mid-light neutral greys use
     *   WCAG contrast selection returning crisp dark ink ({@code 0xFF0A0D12} / {@code onLightInk}).
     */
    public static int resolveBubbleInk(int fgArgb, int bubbleBgArgb, int onDarkInk, int onLightInk, double minContrast) {
        int solidBg = solidSurface(bubbleBgArgb);
        double bgLum = luminance(solidBg);
        int bgChroma = chroma(solidBg);
        int crispLight = (perceivedLuma(onDarkInk) >= 220) ? onDarkInk : WHITE;
        if (bgChroma >= SATURATED_BUBBLE_CHROMA && bgLum < LIGHT_BUBBLE_LUMINANCE) {
            if ((fgArgb >>> 24) >= 0xd8 && perceivedLuma(fgArgb) >= 245 && chroma(fgArgb) < 16
                    && (fgArgb >>> 24) >= (crispLight >>> 24)) {
                return fgArgb;
            }
            return crispLight;
        }
        if (bgLum <= DARK_NEUTRAL_LUMINANCE) {
            if ((fgArgb >>> 24) >= 0x20) {
                int effFg = opaque(fgArgb, solidBg);
                if (luminance(effFg) > bgLum && contrast(fgArgb, solidBg) >= Math.max(minContrast, 6.5)) {
                    return fgArgb;
                }
            }
            if (contrast(crispLight, solidBg) >= minContrast) {
                return crispLight;
            }
            return WHITE;
        }
        return ensureReadableOnSurface(fgArgb, solidBg, WHITE, onLightInk, minContrast);
    }

    /**
     * Resolves crisp text/icon/checkmark ink for no-bubble sticker reply boxes, floating date pills,
     * and media overlays drawn against {@code chat_serviceBackground}. Always returns pure WHITE
     * ({@code 0xFFFFFFFF}) on any translucent, dark, or colored service pill ({@code L < 0.58}),
     * never inheriting dark bubble ink onto dark translucent wallpaper overlays.
     */
    public static int resolveServiceOverlayInk(int serviceBgArgb) {
        int alpha = serviceBgArgb >>> 24;
        if (alpha < 0xd8) {
            return WHITE;
        }
        int solidBg = solidSurfaceOver(serviceBgArgb, 0xff16181e);
        return luminance(solidBg) < LIGHT_BUBBLE_LUMINANCE ? WHITE : DEEP_DARK_INK;
    }

    /**
     * Ensures muted unread badge fill stands apart from the dialog background AND gives white
     * badge text >= 5.5:1 WCAG contrast on both dark and light themes.
     */
    public static int resolveMutedBadgeBackground(int badgeBgArgb, int windowBgArgb, boolean darkSurface) {
        int solidWin = solidSurfaceOver(windowBgArgb, darkSurface ? 0xff16181e : WHITE);
        if (darkSurface) {
            int solid = (badgeBgArgb != 0 && (badgeBgArgb >>> 24) >= 0xd0) ? opaque(badgeBgArgb, solidWin) : 0xff3e536e;
            if (luminance(solid) >= 0.5 || contrast(WHITE, solid) < 5.5 || contrast(solid, solidWin) < 1.85) {
                return 0xff3e536e;
            }
            return solid;
        }
        int solid = (badgeBgArgb != 0 && (badgeBgArgb >>> 24) >= 0xd0) ? opaque(badgeBgArgb, solidWin) : 0xff52647a;
        if (contrast(WHITE, solid) < 5.5 || contrast(solid, solidWin) < 2.2) {
            return 0xff52647a;
        }
        return solid;
    }

    /**
     * Resolves unread counter text color with >= 5.5:1 contrast against both active and muted
     * badge backgrounds (forcing pure white whenever the muted badge or dark theme requires it).
     */
    public static int resolveUnreadCounterText(int currentFgArgb, int activeBadgeBg, int mutedBadgeBg, boolean darkSurface) {
        int solidMuted = solidSurfaceOver(mutedBadgeBg, 0xff3e536e);
        int solidActive = solidSurfaceOver(activeBadgeBg, 0xffe11d48);
        if (darkSurface || luminance(solidMuted) < 0.5) {
            if (contrast(WHITE, solidMuted) >= 5.5 && contrast(WHITE, solidActive) >= 2.5) {
                return WHITE;
            }
        }
        return ensureReadableOnSurfaces(currentFgArgb, solidActive, solidMuted, WHITE, 0xff101418, 5.5);
    }

    /**
     * Detects stock Telegram's legacy green checkbox fill ({@code 0xff5ec245}, {@code 0xff4fae4e},
     * {@code 0xff4caf50}, etc.) or any saturated green checkbox color so message selection circles
     * never render bright green instead of the active Telegram theme accent.
     */
    public static boolean isLegacyGreenCheckbox(int argb) {
        if (argb == 0) {
            return true;
        }
        int rgb = argb & 0x00ffffff;
        if (rgb == 0x5ec245 || rgb == 0x4fae4e || rgb == 0x52ba4c
                || rgb == 0x4caf50 || rgb == 0x52c41a || rgb == 0x45b649
                || rgb == 0x4ecc5e || rgb == 0x34c759 || rgb == 0x2eab4e) {
            return true;
        }
        if ((argb >>> 24) < 0x80) {
            return false;
        }
        int r = (argb >>> 16) & 255;
        int g = (argb >>> 8) & 255;
        int b = argb & 255;
        return g >= 120 && (g - r) >= 35 && (g - b) >= 35;
    }

    /**
     * Resolves the message/dialog selection checkmark circle fill color ({@code Theme.key_checkbox})
     * across Day, Night, Dark Blue, Cyber, and Custom themes.
     *
     * Modes:
     *   0 = Active theme accent (Telegram blue / custom accent / Cyber red — never legacy green)
     *   1 = Telegram Blue
     *   2 = Violet
     *   3 = Crimson / Rose
     *   4 = Cyan / Teal
     *   5 = Amber / Gold
     */
    public static int resolveSelectionCheckboxColor(int rawColor,
                                                    int themeAccent,
                                                    int customAccent,
                                                    int selectionMode,
                                                    boolean cyber,
                                                    boolean darkSurface) {
        switch (selectionMode) {
            case ColgramDesignConfig.SELECTION_CIRCLE_TELEGRAM_BLUE:
                return darkSurface ? 0xff52a8ff : 0xff229af0;
            case ColgramDesignConfig.SELECTION_CIRCLE_VIOLET:
                return darkSurface ? 0xffa78bfa : 0xff7c3aed;
            case ColgramDesignConfig.SELECTION_CIRCLE_CRIMSON:
                return darkSurface ? 0xfff43f5e : 0xffe11d48;
            case ColgramDesignConfig.SELECTION_CIRCLE_CYAN:
                return darkSurface ? 0xff22d3ee : 0xff0891b2;
            case ColgramDesignConfig.SELECTION_CIRCLE_AMBER:
                return darkSurface ? 0xfffbbf24 : 0xffd97706;
            case ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT:
            default:
                break;
        }
        if (customAccent != 0) {
            return customAccent | 0xff000000;
        }
        if (cyber) {
            return 0xffff3344;
        }
        if (!isLegacyGreenCheckbox(rawColor) && (rawColor >>> 24) >= 0xd0 && chroma(rawColor) >= 24) {
            return rawColor | 0xff000000;
        }
        if (!isLegacyGreenCheckbox(themeAccent) && (themeAccent >>> 24) >= 0xd0 && chroma(themeAccent) >= 20) {
            return themeAccent | 0xff000000;
        }
        return darkSurface ? 0xff52a8ff : 0xff229af0;
    }

    /**
     * Resolves the checkmark stroke ink ({@code Theme.key_checkboxCheck}) inside the selection circle.
     * Saturated colored circles (Telegram blue, Cyber crimson, violet, teal, etc. with {@code L < 0.58})
     * and dark circles always receive crisp WHITE ({@code 0xffffffff}) matching native Telegram UI;
     * genuinely light/pastel/yellow fills ({@code L >= 0.58}) switch to dark charcoal ink ({@code 0xff101418})
     * with >= 4.5:1 WCAG contrast (never red-on-red or white-on-yellow).
     */
    public static int resolveSelectionCheckmarkInk(int rawCheck, int circleFill) {
        int solidCircle = solidSurface(circleFill);
        double bgLum = luminance(solidCircle);
        if (bgLum < LIGHT_BUBBLE_LUMINANCE
                && (chroma(solidCircle) >= SATURATED_BUBBLE_CHROMA || bgLum <= DARK_NEUTRAL_LUMINANCE)) {
            return WHITE;
        }
        if ((rawCheck >>> 24) >= 0xe0 && chroma(rawCheck) < 20 && contrast(rawCheck, solidCircle) >= TEXT) {
            return rawCheck | 0xff000000;
        }
        return contrastInkOn(solidCircle);
    }

    /**
     * Detects stock Telegram azure/sky/cobalt blue accent & pressed colors (e.g. {@code 0xff229af0},
     * {@code 0xff2288d1}, {@code 0xff569dd6}, {@code 0xff52a8ff}, {@code 0xff3390ec}) so non-blue
     * themes (Cyber Red, Crimson, Purple, Green, Amber, custom {@code .attheme} accents) never flash
     * stock blue on press.
     */
    public static boolean isStockTelegramBlue(int argb) {
        if ((argb >>> 24) < 0x20) {
            return false;
        }
        int rgb = argb & 0x00ffffff;
        if (rgb == 0x229af0 || rgb == 0x2288d1 || rgb == 0x569dd6 || rgb == 0x52a8ff
                || rgb == 0x3390ec || rgb == 0x2481cc || rgb == 0x3799e7 || rgb == 0x448ccc
                || rgb == 0x5dade8 || rgb == 0x1f89db || rgb == 0x3a95d4 || rgb == 0x1c93e3
                || rgb == 0x1e88d3 || rgb == 0x298acf || rgb == 0x50a8eb || rgb == 0x64b5ef
                || rgb == 0x56baf0 || rgb == 0x459bd8 || rgb == 0x1565c0 || rgb == 0x7ec8ff) {
            return true;
        }
        int r = (argb >>> 16) & 255;
        int g = (argb >>> 8) & 255;
        int b = argb & 255;
        if (chroma(argb) < 28 || b <= r + 24 || b < g) {
            return false;
        }
        double h = hueDegrees(argb);
        return h >= 195.0 && h <= 232.0;
    }

    /**
     * Derives a hue-coherent darkened press shade from {@code baseColor} (or lifts ultra-dark
     * bases slightly toward white) so pressed buttons stay visibly distinct with crisp contrast
     * while preserving exact accent hue and alpha.
     */
    public static int darkenAccentForPressed(int baseColor) {
        if (baseColor == 0) {
            return 0;
        }
        int alpha = baseColor >>> 24;
        if (alpha == 0) {
            alpha = 0xff;
        }
        int solid = baseColor | 0xff000000;
        int shifted = luminance(solid) < 0.045
                ? mix(solid, WHITE, 0.16)
                : mix(solid, BLACK, 0.20);
        return (shifted & 0x00ffffff) | (alpha << 24);
    }

    /**
     * Universal pressed-hue guard: whenever {@code rawPressed} (e.g.
     * {@code key_featuredStickers_addButtonPressed} or {@code key_chats_actionPressedBackground})
     * leaks stock Telegram blue or drifts > 40 deg in hue while {@code baseColor} is a non-blue
     * accent (Cyber Red, Crimson, Purple, Green, Amber, or custom {@code .attheme}), returns a
     * hue-coherent darkened press shade via {@link #darkenAccentForPressed(int)}. Preserves stock
     * blue pressed shades when {@code baseColor} is itself blue, and preserves hue-neutral ripples.
     */
    public static int resolvePressedAccent(int baseColor, int rawPressed) {
        if (baseColor == 0 || (baseColor >>> 24) < 0x20) {
            return rawPressed;
        }
        int solidBase = solidSurface(baseColor);
        int rawAlpha = rawPressed >>> 24;
        if (rawPressed == 0 || rawAlpha == 0) {
            return darkenAccentForPressed(solidBase);
        }
        int solidPressed = rawPressed | 0xff000000;
        int baseChroma = chroma(solidBase);
        int pressedChroma = chroma(solidPressed);

        if (pressedChroma < 20) {
            if (rawAlpha >= 0xe0 && solidPressed == solidBase) {
                return darkenAccentForPressed(solidBase);
            }
            return rawPressed;
        }

        double baseHue = hueDegrees(solidBase);
        double pressedHue = hueDegrees(solidPressed);
        boolean baseIsBlue = baseChroma >= 20 && baseHue >= 190.0 && baseHue <= 245.0;
        boolean pressedIsStockBlue = isStockTelegramBlue(solidPressed);

        if (!baseIsBlue && pressedIsStockBlue) {
            int derived = darkenAccentForPressed(solidBase);
            return rawAlpha >= 0xe0 ? derived : ((derived & 0x00ffffff) | (rawAlpha << 24));
        }
        if (baseChroma >= 24 && baseHue >= 0.0 && pressedHue >= 0.0 && hueDistance(baseHue, pressedHue) > 40.0) {
            int derived = darkenAccentForPressed(solidBase);
            return rawAlpha >= 0xe0 ? derived : ((derived & 0x00ffffff) | (rawAlpha << 24));
        }
        if (rawAlpha >= 0xe0 && solidPressed == solidBase) {
            return darkenAccentForPressed(solidBase);
        }
        return rawPressed;
    }

    private static double hueDegrees(int color) {
        int r = (color >>> 16) & 255;
        int g = (color >>> 8) & 255;
        int b = color & 255;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        int delta = max - min;
        if (delta == 0) {
            return -1.0;
        }
        double h;
        if (max == r) {
            h = 60.0 * (((g - b) / (double) delta) % 6.0);
        } else if (max == g) {
            h = 60.0 * (((b - r) / (double) delta) + 2.0);
        } else {
            h = 60.0 * (((r - g) / (double) delta) + 4.0);
        }
        if (h < 0.0) {
            h += 360.0;
        }
        return h;
    }

    private static double hueDistance(double h1, double h2) {
        double d = Math.abs(h1 - h2);
        return d > 180.0 ? 360.0 - d : d;
    }

    public static int perceivedLuma(int color) {
        int r = (color >>> 16) & 255;
        int g = (color >>> 8) & 255;
        int b = color & 255;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    private static double worstContrast(int fg, int solidA, int solidB) {
        double cA = contrast(fg, solidA);
        if (solidA == solidB) {
            return cA;
        }
        return Math.min(cA, contrast(fg, solidB));
    }

    private static int pickCandidateOnSurfaces(int solidA, int solidB, int lightInk, int darkInk, double minContrast) {
        double lightC = worstContrast(lightInk, solidA, solidB);
        double darkC = worstContrast(darkInk, solidA, solidB);
        int best = lightC >= darkC ? lightInk : darkInk;
        double bestC = Math.max(lightC, darkC);
        if (bestC >= minContrast) {
            return best;
        }
        // Try opaque versions of the preferred light/dark inks before escalating to pure white/black.
        int lightOp = lightInk | 0xff000000;
        int darkOp = darkInk | 0xff000000;
        double lightOpC = worstContrast(lightOp, solidA, solidB);
        double darkOpC = worstContrast(darkOp, solidA, solidB);
        if (lightOpC > bestC) {
            best = lightOp;
            bestC = lightOpC;
        }
        if (darkOpC > bestC) {
            best = darkOp;
            bestC = darkOpC;
        }
        if (bestC >= minContrast) {
            return best;
        }
        // Escalate on mid-grey surfaces to crisp white / deep obsidian / pure black.
        double deepC = worstContrast(DEEP_DARK_INK, solidA, solidB);
        if (deepC > bestC) {
            best = DEEP_DARK_INK;
            bestC = deepC;
        }
        if (bestC >= minContrast) {
            return best;
        }
        double whiteC = worstContrast(WHITE, solidA, solidB);
        double blackC = worstContrast(BLACK, solidA, solidB);
        if (whiteC > bestC) {
            best = WHITE;
            bestC = whiteC;
        }
        if (blackC > bestC) {
            best = BLACK;
        }
        return best;
    }

    private static int applySafeAlpha(int chosenInk, int origAlpha, int solidA, int solidB, double minContrast) {
        int inkAlpha = chosenInk >>> 24;
        if (inkAlpha == 0) {
            inkAlpha = 0xff;
            chosenInk |= 0xff000000;
        }
        if (origAlpha < 0xff && origAlpha < inkAlpha) {
            int withOrigAlpha = (chosenInk & 0x00ffffff) | (origAlpha << 24);
            if (worstContrast(withOrigAlpha, solidA, solidB) >= minContrast) {
                return withOrigAlpha;
            }
        }
        if (worstContrast(chosenInk, solidA, solidB) >= minContrast) {
            return chosenInk;
        }
        return chosenInk | 0xff000000;
    }

    private static int fitFill(int fill, int end, int surface) {
        final int onFill = opposite(end);
        for (int step = 0; step <= 32; step++) {
            int candidate = mix(fill, end, step / 32.0);
            if (contrast(candidate, surface) >= CONTROL && contrast(onFill, candidate) >= TEXT) {
                return candidate;
            }
        }
        return end;
    }

    private static int ink(int candidate, int a, int b, double minimum) {
        int solid = opaque(candidate, a);
        if ((candidate >>> 24) != 0 && Math.min(contrast(solid, a), contrast(solid, b)) >= minimum) {
            return solid;
        }
        return Math.min(contrast(WHITE, a), contrast(WHITE, b))
                > Math.min(contrast(BLACK, a), contrast(BLACK, b)) ? WHITE : BLACK;
    }

    private static int strongestInk(int surface) {
        return contrast(WHITE, surface) > contrast(BLACK, surface) ? WHITE : BLACK;
    }

    private static int opposite(int blackOrWhite) {
        return blackOrWhite == BLACK ? WHITE : BLACK;
    }

    public static boolean isDarkColor(int color) {
        return luminance(solidSurface(color)) < 0.25;
    }

    private static double luminance(int color) {
        return .2126 * linear((color >>> 16) & 255) + .7152 * linear((color >>> 8) & 255)
                + .0722 * linear(color & 255);
    }

    private static double linear(int channel) {
        double s = channel / 255.0;
        return s <= .04045 ? s / 12.92 : Math.pow((s + .055) / 1.055, 2.4);
    }

    private static int chroma(int color) {
        int r = (color >>> 16) & 255, g = (color >>> 8) & 255, b = color & 255;
        return Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
    }

    private static int opaque(int fg, int bg) {
        return mix(bg, fg, (fg >>> 24) / 255.0);
    }

    private static int mix(int base, int tint, double amount) {
        int result = 0xff000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            int a = (base >>> shift) & 255, b = (tint >>> shift) & 255;
            result |= (int) Math.round(a + (b - a) * amount) << shift;
        }
        return result;
    }
}
