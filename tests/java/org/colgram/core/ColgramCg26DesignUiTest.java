package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure-JVM unit tests for CG26 Bug D1 (ColgramDesignConfig menu effects toggle,
 * SharedPreferences persistence, JSON export/import round-trip, resetAll, and
 * applyCleanTelegramPreset) plus ColgramLiveWallpaper STYLE_OFF label contract.
 */
public final class ColgramCg26DesignUiTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg26DesignUiTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg26DesignUiTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static SharedPreferences createInMemoryPrefs(final Map<String, Object> store) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("putBoolean".equals(name) || "putInt".equals(name) || "putString".equals(name)) {
                        store.put((String) args[0], args[1]);
                        return proxy;
                    }
                    if ("remove".equals(name)) {
                        store.remove((String) args[0]);
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) {
                        return Boolean.TRUE;
                    }
                    if ("apply".equals(name)) {
                        return null;
                    }
                    return proxy;
                }
        );
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("edit".equals(name)) {
                        return editor;
                    }
                    if ("contains".equals(name)) {
                        return store.containsKey((String) args[0]);
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Integer ? v : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getAll".equals(name)) {
                        return new HashMap<>(store);
                    }
                    return null;
                }
        );
    }

    private static void testMenuEffectsToggleJsonAndReset() throws Exception {
        Map<String, Object> store = new HashMap<>();
        SharedPreferences memPrefs = createInMemoryPrefs(store);
        Field prefsField = ColgramDesignConfig.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);
        Object oldPrefs = prefsField.get(null);
        try {
            prefsField.set(null, memPrefs);
            ColgramDesignConfig.resetAll();

            check(ColgramDesignConfig.isMenuEffectsEnabled(), "menuEffectsEnabled must default to true");
            long rev0 = ColgramDesignConfig.getRevision();

            ColgramDesignConfig.setMenuEffectsEnabled(false);
            check(!ColgramDesignConfig.isMenuEffectsEnabled(), "setMenuEffectsEnabled(false) must disable effects");
            check(ColgramDesignConfig.getRevision() > rev0, "setMenuEffectsEnabled(false) must bump revision");
            checkEq(Boolean.FALSE, store.get("menu_effects_enabled"), "menu_effects_enabled key persisted as false");

            String jsonOff = ColgramDesignConfig.exportJson();
            check(jsonOff.contains("\"menuEffectsEnabled\": false"), "exportJson includes menuEffectsEnabled=false");

            long rev1 = ColgramDesignConfig.getRevision();
            ColgramDesignConfig.setMenuEffectsEnabled(true);
            check(ColgramDesignConfig.isMenuEffectsEnabled(), "setMenuEffectsEnabled(true) re-enables effects");
            check(ColgramDesignConfig.getRevision() > rev1, "setMenuEffectsEnabled(true) must bump revision");
            checkEq(Boolean.TRUE, store.get("menu_effects_enabled"), "menu_effects_enabled key persisted as true");

            check(ColgramDesignConfig.importJson(jsonOff), "importJson succeeds for menuEffectsEnabled=false");
            check(!ColgramDesignConfig.isMenuEffectsEnabled(), "importJson restores menuEffectsEnabled=false");

            // Legacy JSON without menuEffectsEnabled must leave current value intact
            check(ColgramDesignConfig.importJson("{\"v\": 1, \"neonIntensity\": 1}"), "legacy importJson succeeds");
            check(!ColgramDesignConfig.isMenuEffectsEnabled(), "legacy importJson preserves menuEffectsEnabled");
            checkEq(1, ColgramDesignConfig.getNeonIntensity(), "legacy importJson sets neonIntensity");

            ColgramDesignConfig.resetAll();
            check(ColgramDesignConfig.isMenuEffectsEnabled(), "resetAll restores menuEffectsEnabled=true");
            checkEq(2, ColgramDesignConfig.getNeonIntensity(), "resetAll restores neonIntensity=2");
            check(store.isEmpty(), "resetAll clears SharedPreferences");
        } finally {
            ColgramDesignConfig.resetAll();
            prefsField.set(null, oldPrefs);
        }
    }

    private static void testCleanTelegramPreset() throws Exception {
        Map<String, Object> store = new HashMap<>();
        SharedPreferences memPrefs = createInMemoryPrefs(store);
        Field prefsField = ColgramDesignConfig.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);
        Object oldPrefs = prefsField.get(null);
        try {
            prefsField.set(null, memPrefs);
            ColgramDesignConfig.resetAll();
            ColgramDesignConfig.setMenuEffectsEnabled(true);
            ColgramDesignConfig.setNeonIntensity(3);
            ColgramDesignConfig.setCardStyle(ColgramDesignConfig.CARD_STYLE_NEON_BORDER);
            ColgramDesignConfig.setAccentColor(0xFFE11D48);
            ColgramDesignConfig.setSurfacePreset(ColgramDesignConfig.SURFACE_CRIMSON_NOIR);

            long revBefore = ColgramDesignConfig.getRevision();
            ColgramDesignConfig.applyCleanTelegramPreset();

            check(!ColgramDesignConfig.isMenuEffectsEnabled(), "clean preset sets menuEffectsEnabled=false");
            checkEq(0, ColgramDesignConfig.getNeonIntensity(), "clean preset sets neonIntensity=0");
            checkEq(ColgramDesignConfig.CARD_STYLE_CLASSIC_FLAT, ColgramDesignConfig.getCardStyle(),
                    "clean preset sets CARD_STYLE_CLASSIC_FLAT");
            checkEq(0, ColgramDesignConfig.getAccentColor(), "clean preset sets accentColor=0");
            checkEq(ColgramDesignConfig.SURFACE_AUTO, ColgramDesignConfig.getSurfacePreset(),
                    "clean preset sets SURFACE_AUTO");
            check(ColgramDesignConfig.getRevision() > revBefore, "clean preset bumps revision");

            checkEq(Boolean.FALSE, store.get("menu_effects_enabled"), "clean preset persists menu_effects_enabled");
            checkEq(0, store.get("neon_intensity"), "clean preset persists neon_intensity");
            checkEq(ColgramDesignConfig.CARD_STYLE_CLASSIC_FLAT, store.get("card_style"),
                    "clean preset persists card_style");
            checkEq(0, store.get("accent_color"), "clean preset persists accent_color");
            checkEq(ColgramDesignConfig.SURFACE_AUTO, store.get("surface_preset"),
                    "clean preset persists surface_preset");
        } finally {
            ColgramDesignConfig.resetAll();
            prefsField.set(null, oldPrefs);
        }
    }

    private static void testLiveWallpaperStyleOffPersistenceAndCleanRoundTrip() throws Exception {
        // STYLE_OFF is a compile-time int constant (0) so referencing it does not trigger android.graphics.Paint clinit.
        checkEq(0, ColgramLiveWallpaper.STYLE_OFF, "STYLE_OFF constant must be 0");

        Map<String, Object> cfgStore = new HashMap<>();
        SharedPreferences cfgPrefs = createInMemoryPrefs(cfgStore);
        Field cfgPrefsField = ColgramConfig.class.getDeclaredField("prefs");
        cfgPrefsField.setAccessible(true);
        Field lwStyleField = ColgramConfig.class.getDeclaredField("liveWallpaperStyle");
        lwStyleField.setAccessible(true);
        Object oldCfgPrefs = cfgPrefsField.get(null);
        int oldStyle = lwStyleField.getInt(null);
        try {
            cfgPrefsField.set(null, cfgPrefs);
            ColgramConfig.setLiveWallpaperStyle(ColgramLiveWallpaper.STYLE_OFF);
            checkEq(ColgramLiveWallpaper.STYLE_OFF, ColgramConfig.getLiveWallpaperStyle(),
                    "explicit STYLE_OFF must stay STYLE_OFF");
            checkEq(0, cfgStore.get("live_wallpaper_style"), "live_wallpaper_style persisted as 0");
            checkEq(Boolean.TRUE, cfgStore.get("live_wallpaper_waves_v2"),
                    "migration flag marked after explicit setLiveWallpaperStyle");
        } finally {
            cfgPrefsField.set(null, oldCfgPrefs);
            lwStyleField.setInt(null, oldStyle);
        }

        // Round-trip clean Telegram preset through exportJson -> resetAll -> importJson
        ColgramDesignConfig.resetAll();
        ColgramDesignConfig.applyCleanTelegramPreset();
        String exported = ColgramDesignConfig.exportJson();
        ColgramDesignConfig.resetAll();
        check(ColgramDesignConfig.isMenuEffectsEnabled(), "reset restores menuEffectsEnabled before import");
        check(ColgramDesignConfig.importJson(exported), "importJson succeeds on clean preset export");
        check(!ColgramDesignConfig.isMenuEffectsEnabled(), "imported clean preset keeps menuEffectsEnabled=false");
        checkEq(0, ColgramDesignConfig.getNeonIntensity(), "imported clean preset keeps neonIntensity=0");
        checkEq(ColgramDesignConfig.CARD_STYLE_CLASSIC_FLAT, ColgramDesignConfig.getCardStyle(),
                "imported clean preset keeps CARD_STYLE_CLASSIC_FLAT");
        checkEq(0, ColgramDesignConfig.getAccentColor(), "imported clean preset keeps accentColor=0");
        checkEq(ColgramDesignConfig.SURFACE_AUTO, ColgramDesignConfig.getSurfacePreset(),
                "imported clean preset keeps SURFACE_AUTO");
        ColgramDesignConfig.resetAll();
    }

    public static void main(String[] args) throws Exception {
        testMenuEffectsToggleJsonAndReset();
        testCleanTelegramPreset();
        testLiveWallpaperStyleOffPersistenceAndCleanRoundTrip();
        System.out.println("ColgramCg26DesignUiTest: " + checks + " checks PASS");
    }
}
