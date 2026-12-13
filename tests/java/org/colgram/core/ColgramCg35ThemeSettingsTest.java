package org.colgram.core;

import java.util.ArrayList;

/**
 * Pure JVM unit tests for CG35 Track 4:
 * - Green message selection circle elimination across Day/Night/DarkBlue/Cyber/Custom themes
 * - Selection circle color modes & JSON backup round-trip in ColgramDesignConfig
 * - Checkmark contrast guard (fixing Cyber red-on-green / bright-fill contrast)
 * - Bulk anti-delete cleanup dialog-key normalization (PM / group / channel) & Russian plurals
 */
public final class ColgramCg35ThemeSettingsTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) {
        testLegacyGreenDetection();
        testSelectionCheckboxResolution();
        testCheckmarkInkContrast();
        testDesignConfigSelectionCircleMode();
        testDeletedCleanupDialogKeysAndPlurals();
        System.out.println("ColgramCg35ThemeSettingsTest: PASS");
    }

    private static void testLegacyGreenDetection() {
        for (int g : new int[]{0xff5ec245, 0xff4fae4e, 0xff52ba4c, 0xff4caf50, 0xff52c41a, 0xff45b649, 0x00000000}) {
            check(ColgramThemePolicy.isLegacyGreenCheckbox(g),
                    "Legacy green or zero must be detected: " + String.format("#%08x", g));
        }
        for (int ok : new int[]{0xff229af0, 0xff52a8ff, 0xffff3344, 0xff7c3aed, 0xffe11d48, 0xff0891b2, 0xffd97706}) {
            check(!ColgramThemePolicy.isLegacyGreenCheckbox(ok),
                    "Non-green accent must NOT be misclassified as legacy green: " + String.format("#%08x", ok));
        }
    }

    private static void testSelectionCheckboxResolution() {
        // 1. Default Day theme (raw = stock green 0xff5ec245, theme accent = Telegram blue) -> never green
        int dayCircle = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0xff229af0, 0,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, false);
        check(!ColgramThemePolicy.isLegacyGreenCheckbox(dayCircle), "Day theme selection circle must not be green");
        check(dayCircle == 0xff229af0, "Day theme selection circle should follow Telegram blue accent");

        // 2. Default Night theme (raw = stock green 0xff5ec245, theme accent = dark blue) -> never green
        int nightCircle = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0xff52a8ff, 0,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, true);
        check(!ColgramThemePolicy.isLegacyGreenCheckbox(nightCircle), "Night theme selection circle must not be green");
        check(nightCircle == 0xff52a8ff, "Night theme selection circle should follow night theme accent");

        // 3. Custom Telegram purple theme accent with legacy green raw -> follows purple accent
        int purpleTheme = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0xff8b5cf6, 0,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, true);
        check(purpleTheme == 0xff8b5cf6, "Custom theme accent should be inherited when raw checkbox is legacy green");

        // 4. Cyber theme -> Cyber red accent (fixes old Cyber green circle bug!)
        int cyberCircle = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0xff229af0, 0,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, true, true);
        check(cyberCircle == 0xffff3344, "Cyber theme selection circle must be Cyber crimson 0xffff3344");

        // 5. Explicit Colgram custom accent overrides theme accent cleanly
        int customAcc = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0xff229af0, 0xffec4899,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, true);
        check(customAcc == 0xffec4899, "Colgram custom accent must apply to selection circle");

        // 6. Fallback when both raw and theme accent are green/zero -> crisp Telegram blue
        int fallbackLight = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0xff4caf50, 0,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, false);
        int fallbackDark = ColgramThemePolicy.resolveSelectionCheckboxColor(
                0xff5ec245, 0, 0,
                ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT, false, true);
        check(fallbackLight == 0xff229af0, "Light fallback must be Telegram blue");
        check(fallbackDark == 0xff52a8ff, "Dark fallback must be Night Telegram blue");

        // 7. Explicit selection modes 1..5 never return green on light or dark themes
        int[] modes = {
                ColgramDesignConfig.SELECTION_CIRCLE_TELEGRAM_BLUE,
                ColgramDesignConfig.SELECTION_CIRCLE_VIOLET,
                ColgramDesignConfig.SELECTION_CIRCLE_CRIMSON,
                ColgramDesignConfig.SELECTION_CIRCLE_CYAN,
                ColgramDesignConfig.SELECTION_CIRCLE_AMBER
        };
        for (int mode : modes) {
            int lightC = ColgramThemePolicy.resolveSelectionCheckboxColor(0xff5ec245, 0xff229af0, 0, mode, false, false);
            int darkC = ColgramThemePolicy.resolveSelectionCheckboxColor(0xff5ec245, 0xff52a8ff, 0, mode, false, true);
            check(!ColgramThemePolicy.isLegacyGreenCheckbox(lightC), "Mode " + mode + " light must not be green");
            check(!ColgramThemePolicy.isLegacyGreenCheckbox(darkC), "Mode " + mode + " dark must not be green");
        }
    }

    private static void testCheckmarkInkContrast() {
        // Cyber red circle with mistakenly red raw check -> must return crisp WHITE!
        int cyberCheck = ColgramThemePolicy.resolveSelectionCheckmarkInk(0xffff3344, 0xffff3344);
        check(cyberCheck == 0xffffffff, "Cyber checkmark inside red circle must be crisp WHITE");

        // Telegram blue & violet circles -> crisp white checkmark
        check(ColgramThemePolicy.resolveSelectionCheckmarkInk(0xffffffff, 0xff229af0) == 0xffffffff,
                "Telegram blue circle should use crisp white checkmark");
        check(ColgramThemePolicy.resolveSelectionCheckmarkInk(0xffffffff, 0xff7c3aed) == 0xffffffff,
                "Violet circle should use crisp white checkmark");

        // Ultra-bright pastel yellow circle -> dark charcoal ink with >= 4.5 contrast
        int brightCheck = ColgramThemePolicy.resolveSelectionCheckmarkInk(0xffffffff, 0xfffef08a);
        check(brightCheck == 0xff101418, "Bright pastel circle must switch checkmark to dark ink");
        check(ColgramThemePolicy.contrast(brightCheck, 0xfffef08a) >= 4.5,
                "Dark checkmark on bright circle must meet WCAG AA >= 4.5:1");
    }

    private static void testDesignConfigSelectionCircleMode() {
        ColgramDesignConfig.resetAll();
        check(ColgramDesignConfig.getSelectionCircleMode() == ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT,
                "Default selectionCircleMode must be THEME_ACCENT (0)");
        long rev0 = ColgramDesignConfig.getRevision();
        ColgramDesignConfig.setSelectionCircleMode(ColgramDesignConfig.SELECTION_CIRCLE_VIOLET);
        check(ColgramDesignConfig.getSelectionCircleMode() == ColgramDesignConfig.SELECTION_CIRCLE_VIOLET,
                "setSelectionCircleMode must persist in-memory");
        check(ColgramDesignConfig.getRevision() > rev0, "setSelectionCircleMode must bump Theme cache revision");

        String json = ColgramDesignConfig.exportJson();
        check(json.contains("\"selectionCircleMode\": 2"), "exportJson must include selectionCircleMode");

        ColgramDesignConfig.resetAll();
        check(ColgramDesignConfig.getSelectionCircleMode() == ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT,
                "resetAll must restore selectionCircleMode to THEME_ACCENT");
        check(ColgramDesignConfig.importJson(json), "importJson must succeed");
        check(ColgramDesignConfig.getSelectionCircleMode() == ColgramDesignConfig.SELECTION_CIRCLE_VIOLET,
                "importJson must restore selectionCircleMode");

        // Clamp out-of-range values
        ColgramDesignConfig.setSelectionCircleMode(999);
        check(ColgramDesignConfig.getSelectionCircleMode() == ColgramDesignConfig.SELECTION_CIRCLE_AMBER,
                "Out-of-range high selectionCircleMode must clamp to AMBER");
        ColgramDesignConfig.setSelectionCircleMode(-5);
        check(ColgramDesignConfig.getSelectionCircleMode() == ColgramDesignConfig.SELECTION_CIRCLE_THEME_ACCENT,
                "Out-of-range low selectionCircleMode must clamp to THEME_ACCENT");
        ColgramDesignConfig.resetAll();
    }

    private static void testDeletedCleanupDialogKeysAndPlurals() {
        // PM dialog
        ArrayList<Long> pmKeys = ColgramHookHandler.buildCleanupDialogKeys(7771234L, 0L);
        check(pmKeys.size() == 1 && pmKeys.get(0) == 7771234L, "PM dialog must produce single positive key");

        // Basic group dialog
        ArrayList<Long> grpKeys = ColgramHookHandler.buildCleanupDialogKeys(-987654L, 0L);
        check(grpKeys.size() == 1 && grpKeys.get(0) == -987654L, "Group dialog must produce single negative key");

        // Channel / supergroup dialog: both canonical negative and legacy positive key, zero duplicates
        ArrayList<Long> chKeys = ColgramHookHandler.buildCleanupDialogKeys(-1001234567L, 1001234567L);
        check(chKeys.size() == 2 && chKeys.contains(-1001234567L) && chKeys.contains(1001234567L),
                "Channel dialog must include canonical negative and legacy positive keys");
        check(!chKeys.contains(0L), "Cleanup keys must never include 0");

        // Zero dialog returns empty
        check(ColgramHookHandler.buildCleanupDialogKeys(0L, 0L).isEmpty(), "Zero dialog must return empty keys");

        // Russian plurals
        check("1 удалённое сообщение".equals(ColgramHookHandler.formatDeletedCleanupCountRu(1)), "plural 1");
        check("2 удалённых сообщения".equals(ColgramHookHandler.formatDeletedCleanupCountRu(2)), "plural 2");
        check("4 удалённых сообщения".equals(ColgramHookHandler.formatDeletedCleanupCountRu(4)), "plural 4");
        check("5 удалённых сообщений".equals(ColgramHookHandler.formatDeletedCleanupCountRu(5)), "plural 5");
        check("11 удалённых сообщений".equals(ColgramHookHandler.formatDeletedCleanupCountRu(11)), "plural 11");
        check("14 удалённых сообщений".equals(ColgramHookHandler.formatDeletedCleanupCountRu(14)), "plural 14");
        check("21 удалённое сообщение".equals(ColgramHookHandler.formatDeletedCleanupCountRu(21)), "plural 21");
        check("23 удалённых сообщения".equals(ColgramHookHandler.formatDeletedCleanupCountRu(23)), "plural 23");
        check("105 удалённых сообщений".equals(ColgramHookHandler.formatDeletedCleanupCountRu(105)), "plural 105");
    }
}
