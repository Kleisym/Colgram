package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM unit tests for CG28 Track 4 (ColgramLocalProfileStore):
 * - Cross-track contract checks (PREFS_NAME, default OFF, reloadFromDisk, initForTest/resetForTests)
 * - 24 authentic Telegram backdrop palettes & 12 offline fallback model presets
 * - Full CosmeticsSpec & LocalGiftSpec CRUD, pin toggle, reorder, moveGift, unlimited gift counts
 * - Pure-Java RFC 8259 JSON exportAccountJson / importAccountJson round-trip + malformed guard
 * - Strict per-account isolation & resetAccount
 */
public final class ColgramCg28LocalProfileTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg28LocalProfileTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg28LocalProfileTest FAILED [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static SharedPreferences createInMemoryPrefs(final Map<String, Object> store) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("putBoolean".equals(name) || "putInt".equals(name)
                            || "putLong".equals(name) || "putFloat".equals(name)
                            || "putString".equals(name) || "putStringSet".equals(name)) {
                        store.put((String) args[0], args[1]);
                        return proxy;
                    }
                    if ("remove".equals(name)) {
                        store.remove(args[0]);
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) {
                        return Boolean.TRUE;
                    }
                    return null;
                });

        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getAll".equals(name)) return new HashMap<>(store);
                    if ("contains".equals(name)) return store.containsKey(args[0]);
                    if ("edit".equals(name)) return editor;
                    if ("getBoolean".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    return null;
                });
    }

    private static void testPresetsAndContracts() {
        checkEq("colgram_local_profile", ColgramLocalProfileStore.PREFS_NAME, "PREFS_NAME contract");

        // 24 authentic backdrop palettes
        checkEq(24, ColgramLocalProfileStore.BACKDROP_PRESETS.size(), "24 backdrop presets");
        Set<Integer> backdropIds = new HashSet<>();
        for (ColgramLocalProfileStore.BackdropPreset bp : ColgramLocalProfileStore.BACKDROP_PRESETS) {
            check(bp.backdropId > 0, "backdropId positive");
            check(backdropIds.add(bp.backdropId), "unique backdropId " + bp.backdropId);
            check(bp.name != null && !bp.name.isEmpty(), "backdrop name non-empty");
            check(bp.displayNameRu != null && !bp.displayNameRu.isEmpty(), "backdrop ru name non-empty");
            check((bp.centerRgb & 0xFF000000) == 0, "centerRgb 24-bit");
            check((bp.edgeRgb & 0xFF000000) == 0, "edgeRgb 24-bit");
            check((bp.patternRgb & 0xFF000000) == 0, "patternRgb 24-bit");
            check((bp.textRgb & 0xFF000000) == 0, "textRgb 24-bit");
        }

        // 12 offline fallback model presets
        checkEq(12, ColgramLocalProfileStore.FALLBACK_MODEL_PRESETS.size(), "12 offline fallback models");
        List<String> expectedKeys = Arrays.asList(
                "gift", "premium_gift", "gift_upgrade", "cake",
                "star_premium_2", "emoji_stars", "fire_on", "stars_topup",
                "stars_send", "email_setup_heart", "msg_emoji_cat", "star_fill"
        );
        Set<String> actualKeys = new HashSet<>();
        for (ColgramLocalProfileStore.FallbackModelPreset mp : ColgramLocalProfileStore.FALLBACK_MODEL_PRESETS) {
            actualKeys.add(mp.key);
            check(mp.title != null && !mp.title.isEmpty(), "fallback model title non-empty");
            check(mp.defaultBackdropIndex >= 0 && mp.defaultBackdropIndex < 24, "valid defaultBackdropIndex");
        }
        for (String key : expectedKeys) {
            check(actualKeys.contains(key), "contains fallback raw key: " + key);
        }

        // HEX helpers
        checkEq(0x7C3AED, ColgramLocalProfileStore.parseHexRgb("#7C3AED", 0), "parse #RRGGBB");
        checkEq(0x10B981, ColgramLocalProfileStore.parseHexRgb("10b981", 0), "parse lowercase RRGGBB");
        checkEq(0x123456, ColgramLocalProfileStore.parseHexRgb("invalid", 0x123456), "parse invalid fallback");
        checkEq("#0A1B2C", ColgramLocalProfileStore.formatHexRgb(0x0A1B2C), "format hex");
    }

    private static void testDefaultsAndPerAccountIsolation() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));

        // Master toggle defaults to OFF
        check(!ColgramLocalProfileStore.isEnabled(0), "account 0 default OFF");
        check(!ColgramLocalProfileStore.isEnabled(1), "account 1 default OFF");
        check(!ColgramLocalProfileStore.hasActiveLocalGifts(0), "no active local gifts initially");

        ColgramLocalProfileStore.CosmeticsSpec defCos = ColgramLocalProfileStore.getCosmetics(0);
        check(!defCos.premiumBadge, "premiumBadge default false");
        checkEq(ColgramLocalProfileStore.VERIFIED_NONE, defCos.verifiedMode, "verifiedMode default none");
        check(defCos.showProfileMenuShortcut, "showProfileMenuShortcut default true");
        checkEq(ColgramLocalProfileStore.PROFILE_COLOR_UNSET, defCos.profileColorId, "profileColorId default -1");
        checkEq(ColgramLocalProfileStore.ACCENT_COLOR_UNSET, defCos.accentColorId, "accentColorId default -1");

        // Enable account 0 only
        ColgramLocalProfileStore.setEnabled(0, true);
        check(ColgramLocalProfileStore.isEnabled(0), "account 0 enabled");
        check(!ColgramLocalProfileStore.isEnabled(1), "account 1 isolated OFF");

        // Cosmetics isolation
        ColgramLocalProfileStore.CosmeticsSpec c0 = new ColgramLocalProfileStore.CosmeticsSpec();
        c0.premiumBadge = true;
        c0.verifiedMode = ColgramLocalProfileStore.VERIFIED_CUSTOM;
        c0.customBadgeDocId = 543210987654L;
        c0.customBadgeText = "Проверено «Colgram»\nСтрока 2";
        c0.emojiStatusDocId = 987654321012L;
        c0.profileColorId = ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM;
        c0.profileCustomCenterRgb = 0x9E6CE0;
        c0.profileCustomEdgeRgb = 0x3C176E;
        c0.profilePatternDocId = 111222333444L;
        c0.accentColorId = 5;
        c0.accentPatternDocId = 555666777888L;
        c0.starRatingEnabled = true;
        c0.starRatingLevel = 42;
        c0.starRatingStars = 123456L;
        c0.bioOverride = "Тест \"Bio\" \\ локально 🌟";
        c0.showProfileMenuShortcut = false;
        ColgramLocalProfileStore.setCosmetics(0, c0);

        ColgramLocalProfileStore.CosmeticsSpec r0 = ColgramLocalProfileStore.getCosmetics(0);
        check(r0.premiumBadge, "acc0 premiumBadge saved");
        checkEq(ColgramLocalProfileStore.VERIFIED_CUSTOM, r0.verifiedMode, "acc0 verifiedMode saved");
        checkEq(543210987654L, r0.customBadgeDocId, "acc0 customBadgeDocId saved");
        checkEq("Проверено «Colgram»\nСтрока 2", r0.customBadgeText, "acc0 customBadgeText escaped/unescaped");
        checkEq(987654321012L, r0.emojiStatusDocId, "acc0 emojiStatusDocId");
        checkEq(ColgramLocalProfileStore.PROFILE_COLOR_CUSTOM, r0.profileColorId, "acc0 custom profileColorId");
        checkEq(0x9E6CE0, r0.profileCustomCenterRgb, "acc0 custom center rgb");
        checkEq(0x3C176E, r0.profileCustomEdgeRgb, "acc0 custom edge rgb");
        checkEq(111222333444L, r0.profilePatternDocId, "acc0 profilePatternDocId");
        checkEq(5, r0.accentColorId, "acc0 accentColorId");
        checkEq(555666777888L, r0.accentPatternDocId, "acc0 accentPatternDocId");
        check(r0.starRatingEnabled && r0.starRatingLevel == 42 && r0.starRatingStars == 123456L, "acc0 starRating");
        checkEq("Тест \"Bio\" \\ локально 🌟", r0.bioOverride, "acc0 bioOverride JSON escapes + emoji");
        check(!r0.showProfileMenuShortcut, "acc0 showProfileMenuShortcut false");

        // Account 1 remains untouched
        ColgramLocalProfileStore.CosmeticsSpec r1 = ColgramLocalProfileStore.getCosmetics(1);
        check(!r1.premiumBadge, "acc1 isolated cosmetics");
        checkEq("", r1.bioOverride, "acc1 bio empty");

        ColgramLocalProfileStore.resetForTests();
    }

    private static void testGiftCrudPinReorderAndUnlimited() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));
        ColgramLocalProfileStore.setEnabled(0, true);

        // Add 15 gifts (unlimited > 6 and > 12)
        for (int i = 0; i < 15; i++) {
            ColgramLocalProfileStore.LocalGiftSpec g = new ColgramLocalProfileStore.LocalGiftSpec();
            g.isUnique = (i % 3 != 0);
            g.title = "Gift #" + (i + 1);
            g.modelName = "Model " + (i + 1);
            g.fallbackRawKey = ColgramLocalProfileStore.FALLBACK_MODEL_PRESETS.get(i % 12).key;
            g.applyBackdropPreset(ColgramLocalProfileStore.BACKDROP_PRESETS.get(i % 24));
            g.num = (i == 0) ? 0 : (i == 14 ? 9999999 : (i + 1) * 10);
            g.availabilityIssued = 500;
            g.availabilityTotal = 200; // store must clamp total >= issued
            g.pinnedToTop = (i < 8);
            g.rarityKind = (i % 2 == 0) ? ColgramLocalProfileStore.RARITY_LEGENDARY : ColgramLocalProfileStore.RARITY_PERMILLE;
            g.rarityPermille = 5;
            g.senderAnonymous = (i % 2 == 0);
            g.senderName = (i % 2 == 0) ? "" : "МиниДроп";
            g.message = "Заметка " + i;
            ColgramLocalProfileStore.LocalGiftSpec saved = ColgramLocalProfileStore.addGift(0, g);
            checkEq(Long.valueOf(i + 1L), Long.valueOf(saved.localId), "monotonic localId");
        }

        checkEq(15, ColgramLocalProfileStore.getGiftCount(0), "15 unlimited gifts stored");
        check(ColgramLocalProfileStore.hasActiveLocalGifts(0), "hasActiveLocalGifts true when enabled");
        checkEq(8, ColgramLocalProfileStore.getPinnedGifts(0).size(), "8 pinned gifts stored");

        // Clamping checks
        ColgramLocalProfileStore.LocalGiftSpec first = ColgramLocalProfileStore.getGiftById(0, 1L);
        ColgramLocalProfileStore.LocalGiftSpec last = ColgramLocalProfileStore.getGiftById(0, 15L);
        checkEq(1, first.num, "num clamped min 1");
        checkEq(999999, last.num, "num clamped max 999999");
        checkEq(500, first.availabilityTotal, "availabilityTotal clamped >= availabilityIssued");

        // Update gift
        first.title = "Updated Crystal";
        first.modelDocB64 = "QUJDREVGRw==";
        check(ColgramLocalProfileStore.updateGift(0, first), "updateGift returns true");
        checkEq("Updated Crystal", ColgramLocalProfileStore.getGiftById(0, 1L).title, "updated title persisted");
        checkEq("QUJDREVGRw==", ColgramLocalProfileStore.getGiftById(0, 1L).modelDocB64, "modelDocB64 persisted");

        // Toggle pin
        boolean nowPinned = ColgramLocalProfileStore.togglePin(0, 1L);
        check(!nowPinned, "togglePin flipped true -> false");
        checkEq(7, ColgramLocalProfileStore.getPinnedGifts(0).size(), "pinned count dropped to 7");
        check(ColgramLocalProfileStore.togglePin(0, 1L), "togglePin flipped false -> true");

        // Move gift down / up
        check(!ColgramLocalProfileStore.moveGift(0, 1L, -1), "cannot move index 0 up");
        check(ColgramLocalProfileStore.moveGift(0, 1L, +1), "move index 0 down to index 1");
        List<ColgramLocalProfileStore.LocalGiftSpec> afterMove = ColgramLocalProfileStore.getGifts(0);
        checkEq(2L, afterMove.get(0).localId, "gift 2 now at index 0");
        checkEq(1L, afterMove.get(1).localId, "gift 1 now at index 1");
        check(ColgramLocalProfileStore.moveGift(0, 1L, -1), "move gift 1 back up");
        checkEq(1L, ColgramLocalProfileStore.getGifts(0).get(0).localId, "gift 1 restored to index 0");

        // Explicit reorderGifts
        check(ColgramLocalProfileStore.reorderGifts(0, Arrays.asList(3L, 2L, 1L)), "reorderGifts");
        List<ColgramLocalProfileStore.LocalGiftSpec> reordered = ColgramLocalProfileStore.getGifts(0);
        checkEq(3L, reordered.get(0).localId, "reordered[0] == 3");
        checkEq(2L, reordered.get(1).localId, "reordered[1] == 2");
        checkEq(1L, reordered.get(2).localId, "reordered[2] == 1");

        // Removing worn collectible gift clears emojiStatusCollectibleGiftId
        ColgramLocalProfileStore.CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(0);
        c.emojiStatusCollectibleGiftId = 3L;
        ColgramLocalProfileStore.setCosmetics(0, c);
        check(ColgramLocalProfileStore.removeGift(0, 3L), "removeGift(3) succeeded");
        checkEq(14, ColgramLocalProfileStore.getGiftCount(0), "gift count now 14");
        checkEq(0L, ColgramLocalProfileStore.getCosmetics(0).emojiStatusCollectibleGiftId, "worn gift id cleared on remove");

        // Disabling master toggle disables hasActiveLocalGifts without deleting data
        ColgramLocalProfileStore.setEnabled(0, false);
        check(!ColgramLocalProfileStore.hasActiveLocalGifts(0), "hasActiveLocalGifts false when disabled");
        checkEq(14, ColgramLocalProfileStore.getGiftCount(0), "gifts retained when disabled");

        ColgramLocalProfileStore.resetForTests();
    }

    private static void testJsonExportImportReloadAndReset() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));

        ColgramLocalProfileStore.setEnabled(0, true);
        ColgramLocalProfileStore.CosmeticsSpec c0 = new ColgramLocalProfileStore.CosmeticsSpec();
        c0.premiumBadge = true;
        c0.verifiedMode = ColgramLocalProfileStore.VERIFIED_OFFICIAL;
        c0.profileColorId = 7;
        c0.bioOverride = "Export/Import\tCheck\nLine2";
        ColgramLocalProfileStore.setCosmetics(0, c0);

        ColgramLocalProfileStore.LocalGiftSpec g = new ColgramLocalProfileStore.LocalGiftSpec();
        g.title = "Cyber Gem";
        g.modelName = "Prism";
        g.num = 777;
        g.pinnedToTop = true;
        g.rarityKind = ColgramLocalProfileStore.RARITY_EPIC;
        g.senderAnonymous = false;
        g.senderName = "Drop";
        g.message = "Привет, \"MiniDrop\"!";
        g.applyBackdropPreset(ColgramLocalProfileStore.findBackdropById(9));
        ColgramLocalProfileStore.addGift(0, g);

        // Export account 0 and import into account 2
        String exported = ColgramLocalProfileStore.exportAccountJson(0);
        check(exported != null && exported.startsWith("{") && exported.contains("Cyber Gem"), "exportAccountJson non-empty");
        check(ColgramLocalProfileStore.importAccountJson(2, exported), "importAccountJson valid -> true");

        check(ColgramLocalProfileStore.isEnabled(2), "acc2 imported enabled");
        ColgramLocalProfileStore.CosmeticsSpec c2 = ColgramLocalProfileStore.getCosmetics(2);
        check(c2.premiumBadge && ColgramLocalProfileStore.VERIFIED_OFFICIAL.equals(c2.verifiedMode), "acc2 imported cosmetics");
        checkEq("Export/Import\tCheck\nLine2", c2.bioOverride, "acc2 imported bio escapes");
        List<ColgramLocalProfileStore.LocalGiftSpec> g2 = ColgramLocalProfileStore.getGifts(2);
        checkEq(1, g2.size(), "acc2 imported 1 gift");
        checkEq(777, g2.get(0).num, "acc2 gift num preserved");
        checkEq("Привет, \"MiniDrop\"!", g2.get(0).message, "acc2 gift message escapes preserved");
        checkEq(9, g2.get(0).backdropId, "acc2 gift backdropId preserved");

        // Malformed JSON must return false and NOT corrupt account 2
        check(!ColgramLocalProfileStore.importAccountJson(2, ""), "empty json rejected");
        check(!ColgramLocalProfileStore.importAccountJson(2, "{broken"), "malformed json rejected");
        check(!ColgramLocalProfileStore.importAccountJson(2, "{\"unrelated\":1}"), "unknown json rejected");
        checkEq(1, ColgramLocalProfileStore.getGiftCount(2), "acc2 state preserved after failed import");

        // External SharedPreferences write + reloadFromDisk(null)
        backing.put("enabled_a1", Boolean.TRUE);
        backing.put("cosmetics_a1", "{\"premiumBadge\":true,\"verifiedMode\":\"official\",\"profileColorId\":3}");
        backing.put("gifts_a1", "[{\"localId\":5,\"title\":\"Restored\",\"num\":42,\"pinnedToTop\":true}]");
        ColgramLocalProfileStore.reloadFromDisk(null);
        check(ColgramLocalProfileStore.isEnabled(1), "reloadFromDisk picks up enabled_a1");
        check(ColgramLocalProfileStore.getCosmetics(1).premiumBadge, "reloadFromDisk picks up cosmetics_a1");
        checkEq(1, ColgramLocalProfileStore.getGiftCount(1), "reloadFromDisk picks up gifts_a1");
        checkEq("Restored", ColgramLocalProfileStore.getGiftById(1, 5L).title, "reloadFromDisk gift title");

        // resetAccount clears only target account
        ColgramLocalProfileStore.resetAccount(0);
        check(!ColgramLocalProfileStore.isEnabled(0), "acc0 reset disabled");
        checkEq(0, ColgramLocalProfileStore.getGiftCount(0), "acc0 reset gifts cleared");
        check(ColgramLocalProfileStore.isEnabled(2) && ColgramLocalProfileStore.getGiftCount(2) == 1, "acc2 unaffected by acc0 reset");

        ColgramLocalProfileStore.resetForTests();
    }

    public static void main(String[] args) {
        testPresetsAndContracts();
        testDefaultsAndPerAccountIsolation();
        testGiftCrudPinReorderAndUnlimited();
        testJsonExportImportReloadAndReset();
        System.out.println("ColgramCg28LocalProfileTest: ALL " + checks + " CHECKS PASSED");
    }
}
