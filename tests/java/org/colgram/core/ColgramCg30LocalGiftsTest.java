package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM unit tests for CG30 Local Profile Gifts & Zero-Copy Cosmetics:
 * - Zero-copy getCosmeticsReadOnly(int) identity + copy-on-write thread-safety
 * - Extended LocalGiftSpec attributes (starsCost, independent model/backdrop/pattern rarities,
 *   senderUserId, slug, sourceKind, wearAsTheme, hiddenOnProfile, COLLECTIBLE_SHOWCASE_PRESETS)
 * - Exclusive wearAsTheme <-> CosmeticsSpec.emojiStatusCollectibleGiftId sync & clear semantics
 * - Hide/Show vs Pin-to-Top state transitions
 * - duplicateGift & clearGifts
 * - Full CG30 JSON round-trip, CG28 legacy migration, and alias-key import compatibility
 */
public final class ColgramCg30LocalGiftsTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg30LocalGiftsTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg30LocalGiftsTest FAILED [" + checks + "]: "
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

    private static void testZeroCopyCosmeticsReadOnly() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));

        // Unset account returns shared singleton read-only instance (zero allocations)
        ColgramLocalProfileStore.CosmeticsSpec empty1 = ColgramLocalProfileStore.getCosmeticsReadOnly(0);
        ColgramLocalProfileStore.CosmeticsSpec empty2 = ColgramLocalProfileStore.getCosmeticsReadOnly(0);
        check(empty1 == empty2, "unset getCosmeticsReadOnly returns identical singleton");
        check(!empty1.premiumBadge, "empty read-only default premiumBadge=false");

        // After setCosmetics, repeated read-only calls return the exact cached instance
        ColgramLocalProfileStore.CosmeticsSpec mut = new ColgramLocalProfileStore.CosmeticsSpec();
        mut.premiumBadge = true;
        mut.verifiedMode = ColgramLocalProfileStore.VERIFIED_OFFICIAL;
        mut.bioOverride = "ZeroCopyBio";
        ColgramLocalProfileStore.setCosmetics(0, mut);

        ColgramLocalProfileStore.CosmeticsSpec ro1 = ColgramLocalProfileStore.getCosmeticsReadOnly(0);
        ColgramLocalProfileStore.CosmeticsSpec ro2 = ColgramLocalProfileStore.getCosmeticsReadOnly(0);
        check(ro1 == ro2, "cached getCosmeticsReadOnly returns identical reference (zero copy)");
        check(ro1 != mut, "setCosmetics defensively copied input");
        checkEq("ZeroCopyBio", ro1.bioOverride, "ro bio matches");

        // Mutating caller's input after setCosmetics does NOT corrupt cached snapshot
        mut.bioOverride = "MutatedOutside";
        checkEq("ZeroCopyBio", ColgramLocalProfileStore.getCosmeticsReadOnly(0).bioOverride, "defensive copy on write");

        // Subsequent setCosmetics replaces cached reference (copy-on-write)
        ColgramLocalProfileStore.CosmeticsSpec next = ColgramLocalProfileStore.getCosmetics(0);
        check(next != ro1, "getCosmetics returns mutable copy");
        next.bioOverride = "UpdatedBio";
        ColgramLocalProfileStore.setCosmetics(0, next);
        ColgramLocalProfileStore.CosmeticsSpec ro3 = ColgramLocalProfileStore.getCosmeticsReadOnly(0);
        check(ro3 != ro1, "copy-on-write produces fresh snapshot");
        checkEq("ZeroCopyBio", ro1.bioOverride, "previous snapshot remained untouched");
        checkEq("UpdatedBio", ro3.bioOverride, "new snapshot reflects update");

        ColgramLocalProfileStore.resetForTests();
    }

    private static void testShowcasePresetsAndCollectibleAttributes() {
        check(ColgramLocalProfileStore.COLLECTIBLE_SHOWCASE_PRESETS.size() >= 10, "at least 10 collectible showcase presets");
        for (ColgramLocalProfileStore.CollectibleShowcasePreset sp : ColgramLocalProfileStore.COLLECTIBLE_SHOWCASE_PRESETS) {
            check(sp.title != null && !sp.title.isEmpty(), "showcase title non-empty");
            check(sp.modelName != null && !sp.modelName.isEmpty(), "showcase modelName non-empty");
            check(sp.sampleNum >= ColgramLocalProfileStore.MIN_GIFT_NUM, "showcase sampleNum valid");
            check(sp.starsCost > 0L, "showcase starsCost positive");
            check(ColgramLocalProfileStore.findBackdropById(sp.backdropId).backdropId == sp.backdropId,
                    "showcase backdropId resolves: " + sp.backdropId);
            checkEq(sp.fallbackRawKey, ColgramLocalProfileStore.findFallbackModel(sp.fallbackRawKey).key,
                    "showcase fallbackRawKey resolves: " + sp.fallbackRawKey);
        }

        ColgramLocalProfileStore.LocalGiftSpec draft = new ColgramLocalProfileStore.LocalGiftSpec();
        draft.applyShowcasePreset(ColgramLocalProfileStore.COLLECTIBLE_SHOWCASE_PRESETS.get(0));
        check(draft.isUnique, "showcase sets isUnique");
        checkEq(ColgramLocalProfileStore.SOURCE_COLLECTIBLE, draft.sourceKind, "showcase sets SOURCE_COLLECTIBLE");
        checkEq("Astral Shard", draft.title, "showcase title applied");
        checkEq(9, draft.backdropId, "showcase backdropId applied");
        checkEq(5000L, draft.starsCost, "showcase starsCost applied");
        checkEq(5, draft.rarityPermille, "showcase model rarity applied");
        checkEq(15, draft.backdropRarityPermille, "showcase backdrop rarity applied");
    }

    private static void testWearAsThemeHideDuplicateAndClear() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));
        ColgramLocalProfileStore.setEnabled(0, true);

        ColgramLocalProfileStore.LocalGiftSpec g1 = new ColgramLocalProfileStore.LocalGiftSpec();
        g1.isUnique = true;
        g1.title = "Plush Pepe";
        g1.modelName = "Onyx Frog";
        g1.modelDocId = 123456789L;
        g1.num = 7;
        g1.starsCost = 10000L;
        g1.rarityPermille = 5;
        g1.backdropRarityPermille = 10;
        g1.patternRarityPermille = 20;
        g1.pinnedToTop = true;
        g1.wearAsTheme = true;
        g1.senderAnonymous = false;
        g1.senderName = "Durov";
        g1.senderUserId = 100500L;
        g1.sourceKind = ColgramLocalProfileStore.SOURCE_COLLECTIBLE;
        g1.applyBackdropPreset(ColgramLocalProfileStore.findBackdropById(4));
        ColgramLocalProfileStore.LocalGiftSpec s1 = ColgramLocalProfileStore.addGift(0, g1);

        checkEq(1L, s1.localId, "g1 localId=1");
        check(s1.wearAsTheme, "g1 wearAsTheme persisted");
        checkEq(1L, ColgramLocalProfileStore.getCosmeticsReadOnly(0).emojiStatusCollectibleGiftId,
                "adding worn gift syncs cosmetics emojiStatusCollectibleGiftId");
        checkEq(123456789L, ColgramLocalProfileStore.getCosmeticsReadOnly(0).emojiStatusDocId,
                "adding worn gift syncs cosmetics emojiStatusDocId");
        check(ColgramLocalProfileStore.getWornThemeGiftReadOnly(0) != null
                && ColgramLocalProfileStore.getWornThemeGiftReadOnly(0).localId == 1L,
                "getWornThemeGiftReadOnly returns g1");

        // Adding second gift with wearAsTheme=true exclusively transfers wear from g1 -> g2
        ColgramLocalProfileStore.LocalGiftSpec g2 = new ColgramLocalProfileStore.LocalGiftSpec();
        g2.isUnique = true;
        g2.title = "Astral Shard";
        g2.num = 1;
        g2.starsCost = 5000L;
        g2.pinnedToTop = true;
        g2.wearAsTheme = true;
        g2.sourceKind = ColgramLocalProfileStore.SOURCE_CATALOG;
        ColgramLocalProfileStore.LocalGiftSpec s2 = ColgramLocalProfileStore.addGift(0, g2);

        checkEq(2L, s2.localId, "g2 localId=2");
        check(!ColgramLocalProfileStore.getGiftById(0, 1L).wearAsTheme, "g1 wearAsTheme cleared exclusively");
        check(ColgramLocalProfileStore.getGiftById(0, 2L).wearAsTheme, "g2 wearAsTheme active");
        checkEq(2L, ColgramLocalProfileStore.getCosmeticsReadOnly(0).emojiStatusCollectibleGiftId,
                "cosmetics worn id moved to 2");

        // Toggle wear off on g2
        check(!ColgramLocalProfileStore.toggleWearAsTheme(0, 2L), "toggleWearAsTheme turns OFF worn gift");
        check(ColgramLocalProfileStore.getWornThemeGiftReadOnly(0) == null, "no worn gift after toggle off");
        checkEq(0L, ColgramLocalProfileStore.getCosmeticsReadOnly(0).emojiStatusCollectibleGiftId,
                "cosmetics worn id cleared on toggle off");

        // Toggle wear back ON for g1
        check(ColgramLocalProfileStore.toggleWearAsTheme(0, 1L), "toggleWearAsTheme turns ON g1");
        checkEq(1L, ColgramLocalProfileStore.getWornThemeGift(0).localId, "g1 worn again");

        // Copy-on-write: unrelated setCosmetics preserves g1.wearAsTheme when emojiStatusCollectibleGiftId unchanged
        ColgramLocalProfileStore.CosmeticsSpec c = ColgramLocalProfileStore.getCosmetics(0);
        c.premiumBadge = true;
        ColgramLocalProfileStore.setCosmetics(0, c);
        check(ColgramLocalProfileStore.getGiftById(0, 1L).wearAsTheme, "unrelated cosmetics edit preserves wearAsTheme");

        // Hide g1 -> automatically unpins & excludes from getPinnedGifts
        checkEq(2, ColgramLocalProfileStore.getPinnedGifts(0).size(), "2 pinned before hide");
        check(ColgramLocalProfileStore.toggleHidden(0, 1L), "toggleHidden hides g1");
        ColgramLocalProfileStore.LocalGiftSpec hiddenG1 = ColgramLocalProfileStore.getGiftById(0, 1L);
        check(hiddenG1.hiddenOnProfile, "g1 marked hiddenOnProfile");
        check(!hiddenG1.pinnedToTop, "hiding unpins g1");
        checkEq(1, ColgramLocalProfileStore.getPinnedGifts(0).size(), "only 1 pinned after hiding g1");

        // Pinning a hidden gift automatically un-hides it (1:1 Telegram behavior)
        check(ColgramLocalProfileStore.togglePin(0, 1L), "togglePin pins g1");
        ColgramLocalProfileStore.LocalGiftSpec unhiddenG1 = ColgramLocalProfileStore.getGiftById(0, 1L);
        check(unhiddenG1.pinnedToTop && !unhiddenG1.hiddenOnProfile, "pinning un-hides g1");
        checkEq(2, ColgramLocalProfileStore.getPinnedGifts(0).size(), "2 pinned after re-pin");

        // Duplicate gift
        ColgramLocalProfileStore.LocalGiftSpec dup = ColgramLocalProfileStore.duplicateGift(0, 1L);
        check(dup != null, "duplicateGift succeeded");
        checkEq(3L, dup.localId, "dup got localId=3");
        checkEq(8, dup.num, "dup incremented num 7 -> 8");
        check(!dup.wearAsTheme, "dup does not steal wearAsTheme");
        checkEq(10000L, dup.starsCost, "dup preserves starsCost");
        checkEq(10, dup.backdropRarityPermille, "dup preserves backdropRarityPermille");
        checkEq(20, dup.patternRarityPermille, "dup preserves patternRarityPermille");
        checkEq(3, ColgramLocalProfileStore.getGiftCount(0), "3 gifts total");

        // clearGifts clears gifts + worn gift id while keeping cosmetics (premiumBadge=true)
        ColgramLocalProfileStore.clearGifts(0);
        checkEq(0, ColgramLocalProfileStore.getGiftCount(0), "clearGifts emptied gifts");
        checkEq(0L, ColgramLocalProfileStore.getCosmeticsReadOnly(0).emojiStatusCollectibleGiftId,
                "clearGifts cleared emojiStatusCollectibleGiftId");
        check(ColgramLocalProfileStore.getCosmeticsReadOnly(0).premiumBadge,
                "clearGifts preserved unrelated cosmetics");

        ColgramLocalProfileStore.resetForTests();
    }

    private static void testJsonRoundTripAndLegacyMigration() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));
        ColgramLocalProfileStore.setEnabled(0, true);

        ColgramLocalProfileStore.LocalGiftSpec g = new ColgramLocalProfileStore.LocalGiftSpec();
        g.isUnique = true;
        g.catalogGiftId = 5170145012310081615L;
        g.title = "Eternal Rose";
        g.slug = "EternalRose-777";
        g.modelName = "Crimson Bloom";
        g.modelDocId = 5222111000999L;
        g.num = 777;
        g.starsCost = 2500L;
        g.rarityKind = ColgramLocalProfileStore.RARITY_PERMILLE;
        g.rarityPermille = 5;
        g.backdropRarityPermille = 12;
        g.patternRarityPermille = 25;
        g.senderAnonymous = false;
        g.senderName = "MiniDrop";
        g.senderUserId = 777000L;
        g.message = "1-в-1 Telegram NFT!";
        g.pinnedToTop = true;
        g.wearAsTheme = true;
        g.hiddenOnProfile = false;
        g.sourceKind = ColgramLocalProfileStore.SOURCE_CATALOG;
        g.applyBackdropPreset(ColgramLocalProfileStore.findBackdropById(8));
        ColgramLocalProfileStore.addGift(0, g);

        // Full CG30 JSON round-trip to account 1
        String json = ColgramLocalProfileStore.exportAccountJson(0);
        check(json.contains("\"starsCost\":2500"), "JSON emits starsCost");
        check(json.contains("\"backdropRarityPermille\":12"), "JSON emits backdropRarityPermille");
        check(json.contains("\"patternRarityPermille\":25"), "JSON emits patternRarityPermille");
        check(json.contains("\"wearAsTheme\":true"), "JSON emits wearAsTheme");
        check(json.contains("\"sourceKind\":\"catalog\""), "JSON emits sourceKind");

        check(ColgramLocalProfileStore.importAccountJson(1, json), "import CG30 JSON into acc1");
        List<ColgramLocalProfileStore.LocalGiftSpec> acc1Gifts = ColgramLocalProfileStore.getGifts(1);
        checkEq(1, acc1Gifts.size(), "acc1 has 1 gift");
        ColgramLocalProfileStore.LocalGiftSpec r = acc1Gifts.get(0);
        checkEq(5170145012310081615L, r.catalogGiftId, "catalogGiftId round-tripped");
        checkEq("EternalRose-777", r.slug, "slug round-tripped");
        checkEq(2500L, r.starsCost, "starsCost round-tripped");
        checkEq(5, r.rarityPermille, "rarityPermille round-tripped");
        checkEq(12, r.backdropRarityPermille, "backdropRarityPermille round-tripped");
        checkEq(25, r.patternRarityPermille, "patternRarityPermille round-tripped");
        checkEq(777000L, r.senderUserId, "senderUserId round-tripped");
        check(r.wearAsTheme, "wearAsTheme round-tripped");
        check(!r.hiddenOnProfile, "hiddenOnProfile round-tripped");
        checkEq(ColgramLocalProfileStore.SOURCE_CATALOG, r.sourceKind, "sourceKind round-tripped");

        // Legacy CG28 JSON (missing all CG30 fields) migrates cleanly with safe defaults
        String legacyCg28Json = "{\"schema\":1,\"enabled\":true,\"cosmetics\":{\"premiumBadge\":false},"
                + "\"gifts\":[{\"localId\":4,\"isUnique\":false,\"title\":\"Legacy Bear\",\"num\":42,"
                + "\"rarityPermille\":8,\"limited\":true,\"pinnedToTop\":true}]}";
        check(ColgramLocalProfileStore.importAccountJson(2, legacyCg28Json), "import legacy CG28 JSON");
        ColgramLocalProfileStore.LocalGiftSpec leg = ColgramLocalProfileStore.getGiftById(2, 4L);
        check(leg != null, "legacy gift loaded");
        check(!leg.isUnique, "legacy non-unique preserved");
        checkEq(50L, leg.starsCost, "legacy starsCost defaults to 50");
        checkEq(8, leg.backdropRarityPermille, "legacy backdropRarityPermille inherits rarityPermille");
        checkEq(8, leg.patternRarityPermille, "legacy patternRarityPermille inherits rarityPermille");
        check(!leg.wearAsTheme, "legacy wearAsTheme defaults false");
        check(!leg.hiddenOnProfile, "legacy hiddenOnProfile defaults false");
        checkEq(ColgramLocalProfileStore.SOURCE_OFFLINE, leg.sourceKind, "legacy sourceKind inferred");

        // Alias-key JSON import support
        String aliasJson = "{\"enabled\":true,\"gifts\":[{\"uniqueCollectible\":true,\"giftId\":999,"
                + "\"title\":\"Alias Gem\",\"collectibleNum\":1337,\"totalIssued\":5000,"
                + "\"stickerDocId\":888777,\"modelRarityPermille\":5,\"backdropCenterColor\":11141120,"
                + "\"anonymous\":false,\"senderName\":\"Alice\"}]}";
        check(ColgramLocalProfileStore.importAccountJson(3, aliasJson), "import alias JSON");
        ColgramLocalProfileStore.LocalGiftSpec al = ColgramLocalProfileStore.getGifts(3).get(0);
        check(al.isUnique, "alias uniqueCollectible -> isUnique");
        checkEq(999L, al.catalogGiftId, "alias giftId -> catalogGiftId");
        checkEq(1337, al.num, "alias collectibleNum -> num");
        checkEq(5000, al.availabilityTotal, "alias totalIssued -> availabilityTotal");
        checkEq(888777L, al.modelDocId, "alias stickerDocId -> modelDocId");
        checkEq(5, al.rarityPermille, "alias modelRarityPermille -> rarityPermille");
        checkEq(11141120, al.centerRgb, "alias backdropCenterColor -> centerRgb");
        check(!al.senderAnonymous && "Alice".equals(al.senderName), "alias anonymous -> senderAnonymous");

        ColgramLocalProfileStore.resetForTests();
    }

    private static void testDraftZeroSentinelDoesNotCollideWithGiftOne() {
        ColgramLocalProfileStore.resetForTests();
        Map<String, Object> backing = new HashMap<>();
        ColgramLocalProfileStore.initForTest(createInMemoryPrefs(backing));
        ColgramLocalProfileStore.setEnabled(0, true);

        ColgramLocalProfileStore.LocalGiftSpec g1 = new ColgramLocalProfileStore.LocalGiftSpec();
        g1.isUnique = true;
        g1.title = "Protected Gift #1";
        g1.pinnedToTop = true;
        g1.wearAsTheme = true;
        ColgramLocalProfileStore.LocalGiftSpec saved1 = ColgramLocalProfileStore.addGift(0, g1);
        checkEq(1L, saved1.localId, "first saved gift gets localId=1");

        // Unsaved draft keeps localId == 0L across copy() and must NEVER look up or mutate Gift #1
        ColgramLocalProfileStore.LocalGiftSpec draft = new ColgramLocalProfileStore.LocalGiftSpec();
        checkEq(0L, draft.localId, "new draft defaults to localId=0");
        ColgramLocalProfileStore.LocalGiftSpec draftCopy = draft.copy();
        checkEq(0L, draftCopy.localId, "draft copy preserves localId=0");
        check(ColgramLocalProfileStore.getGiftById(0, 0L) == null, "localId=0 must not resolve Gift #1");
        check(ColgramLocalProfileStore.getGiftByIdReadOnly(0, 0L) == null, "readOnly localId=0 must not resolve Gift #1");
        check(!ColgramLocalProfileStore.togglePin(0, 0L), "togglePin(0L) must no-op");
        check(!ColgramLocalProfileStore.toggleWearAsTheme(0, 0L), "toggleWearAsTheme(0L) must no-op");
        check(!ColgramLocalProfileStore.toggleHidden(0, 0L), "toggleHidden(0L) must no-op");
        check(ColgramLocalProfileStore.duplicateGift(0, 0L) == null, "duplicateGift(0L) must no-op");
        check(!ColgramLocalProfileStore.removeGift(0, 0L), "removeGift(0L) must not delete Gift #1");

        ColgramLocalProfileStore.LocalGiftSpec stillG1 = ColgramLocalProfileStore.getGiftById(0, 1L);
        check(stillG1 != null && "Protected Gift #1".equals(stillG1.title) && stillG1.pinnedToTop && stillG1.wearAsTheme,
                "Gift #1 remains completely intact after all localId=0 operations");

        ColgramLocalProfileStore.resetForTests();
    }

    public static void main(String[] args) {
        testZeroCopyCosmeticsReadOnly();
        testShowcasePresetsAndCollectibleAttributes();
        testWearAsThemeHideDuplicateAndClear();
        testJsonRoundTripAndLegacyMigration();
        testDraftZeroSentinelDoesNotCollideWithGiftOne();
        System.out.println("ColgramCg30LocalGiftsTest: ALL " + checks + " CHECKS PASSED");
    }
}
