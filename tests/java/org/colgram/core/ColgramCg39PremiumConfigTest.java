package org.colgram.core;

import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM verification suite for CG39 Grand Finale: ColgramPremiumConfig.
 * Covers defaults, SharedPreferences persistence & reloadFromDisk, hidePremiumUpsells,
 * and live getActiveFeatureCount() / cross-config overload accuracy.
 */
public final class ColgramCg39PremiumConfigTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg39PremiumConfigTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg39PremiumConfigTest FAILED: " + msg
                    + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) { Object v = data.get(key); return v instanceof String ? (String) v : defValue; }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String key, Set<String> defValues) { Object v = data.get(key); return v instanceof Set ? (Set<String>) v : defValues; }
        @Override public int getInt(String key, int defValue) { Object v = data.get(key); return v instanceof Integer ? (Integer) v : defValue; }
        @Override public long getLong(String key, long defValue) { Object v = data.get(key); return v instanceof Long ? (Long) v : defValue; }
        @Override public float getFloat(String key, float defValue) { Object v = data.get(key); return v instanceof Float ? (Float) v : defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { Object v = data.get(key); return v instanceof Boolean ? (Boolean) v : defValue; }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private final Set<String> removals = new HashSet<>();
                private boolean clearAll = false;

                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); return this; }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                @Override public Editor remove(String k) { removals.add(k); return this; }
                @Override public Editor clear() { clearAll = true; return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (clearAll) data.clear();
                    for (String k : removals) data.remove(k);
                    data.putAll(staged);
                }
            };
        }
    }

    private static void testDefaults() {
        ColgramPremiumConfig.resetForTests();
        check(ColgramPremiumConfig.isBlockSponsoredAdsEnabled(), "ads block default true");
        check(ColgramPremiumConfig.isLocalVoiceTranscribeEnabled(), "local voice transcribe default true");
        check(!ColgramPremiumConfig.isLocalVoiceTranscribeLocalFirst(), "local voice transcribe local-first default false");
        check(ColgramPremiumConfig.isLocalTranslatorEnabled(), "local translator default true");
        check(ColgramPremiumConfig.isBypassNoForwardsEnabled(), "bypass noforwards default true");
        check(ColgramPremiumConfig.isSavedTagsEnabled(), "saved tags default true");
        check(ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), "hidePremiumUpsells default true");
        check(!ColgramPremiumConfig.isHideStoriesEnabled(), "hideStories default false");
        check(!ColgramPremiumConfig.isAutoHideArchiveEnabled(), "autoHideArchive default false");
        checkEq(0, ColgramPremiumConfig.getDefaultStartFolderId(), "defaultStartFolderId default 0");
        checkEq("", ColgramPremiumConfig.getLocalDoubleTapReaction(), "localDoubleTapReaction default empty");

        // Default active count: ads, stt, translator, noforwards, savedTags, hidePremiumUpsells = 6
        checkEq(6, ColgramPremiumConfig.getActiveFeatureCount(), "default active feature count must be 6");
        checkEq(8, ColgramPremiumConfig.getActiveFeatureCount(true, true), "combined count with stickers+speed must be 8");
        checkEq(7, ColgramPremiumConfig.getActiveFeatureCount(true, false), "combined count with stickers only must be 7");
        checkEq(6, ColgramPremiumConfig.getActiveFeatureCount(false, false), "combined count with neither must match base");
    }

    private static void testHidePremiumUpsellsPersistenceAndReload() {
        ColgramPremiumConfig.resetForTests();
        InMemoryPrefs sp = new InMemoryPrefs();
        ColgramPremiumConfig.initForTest(sp);
        check(ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), "fresh prefs hidePremiumUpsells must default true");

        ColgramPremiumConfig.setHidePremiumUpsellsEnabled(false);
        check(!ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), "setHidePremiumUpsellsEnabled(false) updates cache");
        check(!sp.getBoolean("hide_premium_upsells", true), "setHidePremiumUpsellsEnabled(false) persists to prefs");
        checkEq(5, ColgramPremiumConfig.getActiveFeatureCount(), "disabling hidePremiumUpsells decrements active count to 5");

        // Simulate process restart by resetting memory and re-initializing from same SharedPreferences
        ColgramPremiumConfig.resetForTests();
        check(ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), "resetForTests restores volatile default true");
        ColgramPremiumConfig.initForTest(sp);
        check(!ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), "persisted false must survive initForTest reload");
        checkEq(5, ColgramPremiumConfig.getActiveFeatureCount(), "reloaded active count reflects persisted false");

        // External write + reloadFromDisk(null)
        sp.edit().putBoolean("hide_premium_upsells", true).apply();
        ColgramPremiumConfig.reloadFromDisk(null);
        check(ColgramPremiumConfig.isHidePremiumUpsellsEnabled(), "reloadFromDisk picks up updated hide_premium_upsells");
        checkEq(6, ColgramPremiumConfig.getActiveFeatureCount(), "active count returns to 6 after reload");

        ColgramPremiumConfig.resetForTests();
    }

    private static void testActiveFeatureCountBoundaries() {
        ColgramPremiumConfig.resetForTests();
        InMemoryPrefs sp = new InMemoryPrefs();
        ColgramPremiumConfig.initForTest(sp);

        // Turn OFF every default-on toggle -> count reaches 0
        ColgramPremiumConfig.setBlockSponsoredAdsEnabled(false);
        ColgramPremiumConfig.setLocalVoiceTranscribeEnabled(false);
        ColgramPremiumConfig.setLocalTranslatorEnabled(false);
        ColgramPremiumConfig.setBypassNoForwardsEnabled(false);
        ColgramPremiumConfig.setSavedTagsEnabled(false);
        ColgramPremiumConfig.setHidePremiumUpsellsEnabled(false);
        checkEq(0, ColgramPremiumConfig.getActiveFeatureCount(), "all disabled must yield 0");
        checkEq(0, ColgramPremiumConfig.getActiveFeatureCount(false, false), "combined all disabled must yield 0");
        checkEq(2, ColgramPremiumConfig.getActiveFeatureCount(true, true), "combined with only stickers+speed must yield 2");

        // Turn ON every optional toggle + core toggle -> max count 10 (12 with cross-config)
        ColgramPremiumConfig.setBlockSponsoredAdsEnabled(true);
        ColgramPremiumConfig.setLocalVoiceTranscribeEnabled(true);
        ColgramPremiumConfig.setLocalTranslatorEnabled(true);
        ColgramPremiumConfig.setBypassNoForwardsEnabled(true);
        ColgramPremiumConfig.setSavedTagsEnabled(true);
        ColgramPremiumConfig.setHidePremiumUpsellsEnabled(true);
        ColgramPremiumConfig.setHideStoriesEnabled(true);
        ColgramPremiumConfig.setAutoHideArchiveEnabled(true);
        ColgramPremiumConfig.setDefaultStartFolderId(3);
        ColgramPremiumConfig.setLocalDoubleTapReaction("  \uD83D\uDD25  ");
        checkEq("\uD83D\uDD25", ColgramPremiumConfig.getLocalDoubleTapReaction(), "double tap reaction trimmed");
        checkEq(10, ColgramPremiumConfig.getActiveFeatureCount(), "all 10 ColgramPremiumConfig features active");
        checkEq(12, ColgramPremiumConfig.getActiveFeatureCount(true, true), "all 12 combined local Premium features active");

        // Negative folder ID clamped to 0 and whitespace reaction normalized to empty
        ColgramPremiumConfig.setDefaultStartFolderId(-5);
        ColgramPremiumConfig.setLocalDoubleTapReaction("   ");
        checkEq(0, ColgramPremiumConfig.getDefaultStartFolderId(), "negative folder ID clamped to 0");
        checkEq("", ColgramPremiumConfig.getLocalDoubleTapReaction(), "blank reaction normalized to empty");
        checkEq(8, ColgramPremiumConfig.getActiveFeatureCount(), "active count decrements by 2 when folder & reaction cleared");

        ColgramPremiumConfig.resetForTests();
    }

    public static void main(String[] args) {
        testDefaults();
        testHidePremiumUpsellsPersistenceAndReload();
        testActiveFeatureCountBoundaries();
        System.out.println("ColgramCg39PremiumConfigTest: ALL " + passed + " CHECKS PASSED");
    }
}
