package org.colgram.core;

/**
 * Pure JVM unit tests for CG39 Bot Red->Blue Press Bug Fix & Universal Pressed-Hue Guard:
 * - Stock Telegram blue detection (without false positives on red/crimson/cyber/purple/green/amber)
 * - {@link ColgramThemePolicy#darkenAccentForPressed(int)} hue preservation, darkening, and dark-base lift
 * - {@link ColgramThemePolicy#resolvePressedAccent(int, int)} on Red, Crimson, Cyber, Purple, Green,
 *   Amber, Pink, Teal, Monochrome, and Stock Blue accents + WCAG >= 4.5:1 ink contrast verification
 */
public final class ColgramCg39ThemePolicyTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) {
        testStockTelegramBlueDetection();
        testDarkenAccentForPressed();
        testResolvePressedAccentNonBlueAccents();
        testResolvePressedAccentBlueAndNeutralPreservation();
        testResolvePressedAccentEdgeCases();
        System.out.println("ColgramCg39ThemePolicyTest: PASS");
    }

    private static void testStockTelegramBlueDetection() {
        int[] stockBlues = {
                0xff229af0, 0xff2288d1, 0xff569dd6, 0xff52a8ff,
                0xff3390ec, 0xff2481cc, 0xff3799e7, 0xff448ccc,
                0xff5dade8, 0xff1f89db, 0xff3a95d4, 0xff1c93e3,
                0xff1e88d3, 0xff298acf, 0xff50a8eb, 0xff64b5ef,
                0xff1565c0, 0xff7ec8ff, 0xff2a8fe0
        };
        for (int b : stockBlues) {
            check(ColgramThemePolicy.isStockTelegramBlue(b),
                    "Stock Telegram blue must be detected: " + hex(b));
        }

        int[] nonBlues = {
                0xffff3344, // Cyber Red
                0xffcc2233, // Cyber Red dark
                0xffe11d48, // Crimson
                0xffe53935, // Material Red
                0xff7c3aed, // Purple / Violet
                0xff8b5cf6, // Lavender
                0xff22c55e, // Emerald Green
                0xff4caf50, // Green
                0xfff59e0b, // Amber
                0xffec4899, // Pink
                0xff14b8a6, // Teal
                0xff555555, // Neutral grey
                0xffffffff, // White
                0xff0e0f12, // Obsidian
                0x16ffffff, // Low-alpha white ripple
                0x12000000, // Low-alpha black ripple
                0x00000000  // Transparent
        };
        for (int c : nonBlues) {
            check(!ColgramThemePolicy.isStockTelegramBlue(c),
                    "Non-blue color must NOT be classified as stock Telegram blue: " + hex(c));
        }
    }

    private static void testDarkenAccentForPressed() {
        check(ColgramThemePolicy.darkenAccentForPressed(0) == 0, "Zero must return zero");

        int[] accents = {
                0xffff3344, // Cyber Red
                0xffe11d48, // Crimson
                0xffe53935, // Red
                0xff7c3aed, // Purple
                0xff22c55e, // Green
                0xfff59e0b, // Amber
                0xff229af0  // Stock Blue
        };
        for (int base : accents) {
            int pressed = ColgramThemePolicy.darkenAccentForPressed(base);
            check(pressed != base, "Pressed shade must differ visually from base: " + hex(base));
            check((pressed >>> 24) == 0xff, "Opaque base must yield opaque pressed: " + hex(pressed));
            check(ColgramThemePolicy.relativeLuminance(pressed) < ColgramThemePolicy.relativeLuminance(base),
                    "Normal accent must darken on press: base=" + hex(base) + " pressed=" + hex(pressed));
            if (!ColgramThemePolicy.isStockTelegramBlue(base)) {
                check(!ColgramThemePolicy.isStockTelegramBlue(pressed),
                        "Darkened non-blue accent must NEVER become stock blue: " + hex(pressed));
            }
            int ink = ColgramThemePolicy.contrastInkOn(pressed);
            check(ColgramThemePolicy.contrast(ink, pressed) >= 4.5,
                    "WCAG AA ink contrast >= 4.5:1 required on darkened press fill " + hex(pressed));
        }

        // Red stays strongly red-dominant on press
        int cyberPressed = ColgramThemePolicy.darkenAccentForPressed(0xffff3344);
        int cr = (cyberPressed >>> 16) & 255;
        int cg = (cyberPressed >>> 8) & 255;
        int cb = cyberPressed & 255;
        check(cr > cg + 100 && cr > cb + 100, "Cyber Red press shade must remain strongly red: " + hex(cyberPressed));

        // Ultra-dark base lifts slightly toward white so press state remains distinguishable
        int ultraDark = 0xff14080a;
        int lifted = ColgramThemePolicy.darkenAccentForPressed(ultraDark);
        check(lifted != ultraDark, "Ultra-dark accent must produce visible press state");
        check(ColgramThemePolicy.relativeLuminance(lifted) > ColgramThemePolicy.relativeLuminance(ultraDark),
                "Ultra-dark accent must lift luminance on press: " + hex(lifted));

        // Preserves translucency alpha
        int translucent = ColgramThemePolicy.darkenAccentForPressed(0x80ff3344);
        check((translucent >>> 24) == 0x80, "Must preserve non-zero alpha: " + hex(translucent));
    }

    private static void testResolvePressedAccentNonBlueAccents() {
        int[] stockBlueLeaks = {
                0xff2288d1, // key_featuredStickers_addButtonPressed default
                0xff569dd6, // key_chats_actionPressedBackground default
                0xff229af0, // TELEGRAM_COLOR
                0xff3799e7,
                0xff448ccc,
                0xff1f89db
        };
        int[] nonBlueAccents = {
                0xffff3344, // Cyber Red
                0xffe11d48, // Crimson
                0xffe53935, // Material Red
                0xff7c3aed, // Purple
                0xff22c55e, // Green
                0xfff59e0b, // Amber
                0xffec4899, // Pink
                0xff14b8a6, // Teal
                0xff555555  // Neutral graphite
        };

        for (int base : nonBlueAccents) {
            int expected = ColgramThemePolicy.darkenAccentForPressed(base);
            for (int blueLeak : stockBlueLeaks) {
                int resolved = ColgramThemePolicy.resolvePressedAccent(base, blueLeak);
                check(!ColgramThemePolicy.isStockTelegramBlue(resolved),
                        "Pressed accent leaked stock blue for base=" + hex(base)
                                + " raw=" + hex(blueLeak) + " -> " + hex(resolved));
                check(resolved == expected,
                        "Expected hue-coherent darkened press shade " + hex(expected)
                                + " for base=" + hex(base) + " raw=" + hex(blueLeak)
                                + ", got " + hex(resolved));
                int ink = ColgramThemePolicy.contrastInkOn(resolved);
                check(ColgramThemePolicy.contrast(ink, resolved) >= 4.5,
                        "WCAG AA ink contrast >= 4.5:1 failed on resolved pressed fill " + hex(resolved));
            }
        }

        // Exact Cyber Red dark press shade is already hue-coherent and preserved verbatim
        int cyberExplicit = ColgramThemePolicy.resolvePressedAccent(0xffff3344, 0xffcc2233);
        check(cyberExplicit == 0xffcc2233,
                "Coherent Cyber Red dark press shade must be preserved, got " + hex(cyberExplicit));
        check(ColgramThemePolicy.contrast(0xffffffff, cyberExplicit) >= 4.5,
                "White ink on Cyber Red dark press shade must exceed 4.5:1");
    }

    private static void testResolvePressedAccentBlueAndNeutralPreservation() {
        // Stock Telegram Blue Day theme keeps stock blue pressed shade
        int dayBlue = ColgramThemePolicy.resolvePressedAccent(0xff229af0, 0xff2288d1);
        check(dayBlue == 0xff2288d1,
                "Stock blue accent must preserve stock blue pressed shade, got " + hex(dayBlue));

        // Night Telegram Blue keeps night blue pressed shade
        int nightBlue = ColgramThemePolicy.resolvePressedAccent(0xff52a8ff, 0xff3a8ad8);
        check(nightBlue == 0xff3a8ad8,
                "Night blue accent must preserve blue pressed shade, got " + hex(nightBlue));

        // Hue-neutral translucent ripples (like WebView main button overlays) stay untouched
        check(ColgramThemePolicy.resolvePressedAccent(0xffff3344, 0x16ffffff) == 0x16ffffff,
                "Low-alpha white ripple must pass through unchanged");
        check(ColgramThemePolicy.resolvePressedAccent(0xffff3344, 0x12000000) == 0x12000000,
                "Low-alpha black ripple must pass through unchanged");
        check(ColgramThemePolicy.resolvePressedAccent(0xffff3344, 0x33000000) == 0x33000000,
                "Neutral dark ripple overlay must pass through unchanged");
    }

    private static void testResolvePressedAccentEdgeCases() {
        // Translucent stock blue leak on Cyber Red keeps alpha but shifts RGB to darkened red
        int semiBlueLeak = ColgramThemePolicy.resolvePressedAccent(0xffff3344, 0x602288d1);
        check((semiBlueLeak >>> 24) == 0x60, "Translucent leak must keep original alpha: " + hex(semiBlueLeak));
        check(!ColgramThemePolicy.isStockTelegramBlue(semiBlueLeak | 0xff000000),
                "Translucent blue leak must not remain blue: " + hex(semiBlueLeak));

        // Zero / transparent rawPressed derives darkened base
        int fromZero = ColgramThemePolicy.resolvePressedAccent(0xffe11d48, 0);
        check(fromZero == ColgramThemePolicy.darkenAccentForPressed(0xffe11d48),
                "Missing rawPressed must derive darkened base");

        // Identical opaque base and rawPressed darkens so tap gives visible feedback
        int sameAsBase = ColgramThemePolicy.resolvePressedAccent(0xffff3344, 0xffff3344);
        check(sameAsBase == ColgramThemePolicy.darkenAccentForPressed(0xffff3344),
                "Identical base and pressed must darken for visible press feedback");

        // Zero base falls back to rawPressed safely
        check(ColgramThemePolicy.resolvePressedAccent(0, 0xff2288d1) == 0xff2288d1,
                "Zero base must safely return rawPressed");
    }

    private static String hex(int color) {
        return String.format("#%08x", color);
    }
}
