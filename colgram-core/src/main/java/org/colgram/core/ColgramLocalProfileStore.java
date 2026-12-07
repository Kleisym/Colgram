package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ColgramLocalProfileStore — Per-account local-only storage for CG28 Track 4:
 * Local Profile Gifts & Visual Profile Customization Studio.
 *
 * Strictly local (client-side preview only; visible only on this device).
 * Master switch defaults to OFF ({@code false}) per account.
 * Uses a standalone pure-Java RFC 8259 JSON codec with zero Android framework JSON/Base64
 * dependencies so host JVM unit tests execute cleanly without Android stubs.
 */
public final class ColgramLocalProfileStore {

    public static final String PREFS_NAME = "colgram_local_profile";

    public static final String VERIFIED_NONE = "none";
    public static final String VERIFIED_OFFICIAL = "official";
    public static final String VERIFIED_CUSTOM = "custom";

    public static final int PROFILE_COLOR_UNSET = -1;
    public static final int PROFILE_COLOR_CUSTOM = -2;
    public static final int ACCENT_COLOR_UNSET = -1;

    public static final String RARITY_PERMILLE = "permille";
    public static final String RARITY_UNCOMMON = "uncommon";
    public static final String RARITY_RARE = "rare";
    public static final String RARITY_EPIC = "epic";
    public static final String RARITY_LEGENDARY = "legendary";

    public static final String SOURCE_CATALOG = "catalog";
    public static final String SOURCE_COLLECTIBLE = "collectible";
    public static final String SOURCE_STICKER = "sticker";
    public static final String SOURCE_OFFLINE = "offline";

    public static final int MIN_GIFT_NUM = 1;
    public static final int MAX_GIFT_NUM = 999999;

    private static final String PREFIX_ENABLED = "enabled_a";
    private static final String PREFIX_COSMETICS = "cosmetics_a";
    private static final String PREFIX_GIFTS = "gifts_a";

    private static final int EXPORT_SCHEMA_VERSION = 1;

    private static final Object LOCK = new Object();
    private static volatile SharedPreferences prefs;
    private static volatile Object prefListener;
    private static volatile boolean internalWrite;

    private static final ConcurrentHashMap<Integer, Boolean> enabledCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, CosmeticsSpec> cosmeticsCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, List<LocalGiftSpec>> giftsCache = new ConcurrentHashMap<>();
    private static final CosmeticsSpec EMPTY_COSMETICS_READ_ONLY = new CosmeticsSpec();

    /** Authentic Telegram Star Gift collectible backdrop preset (24-bit RGB channels). */
    public static final class BackdropPreset {
        public final int backdropId;
        public final String name;
        public final String displayNameRu;
        public final int centerRgb;
        public final int edgeRgb;
        public final int patternRgb;
        public final int textRgb;

        public BackdropPreset(int backdropId, String name, String displayNameRu,
                              int centerRgb, int edgeRgb, int patternRgb, int textRgb) {
            this.backdropId = backdropId;
            this.name = name;
            this.displayNameRu = displayNameRu;
            this.centerRgb = centerRgb & 0x00FFFFFF;
            this.edgeRgb = edgeRgb & 0x00FFFFFF;
            this.patternRgb = patternRgb & 0x00FFFFFF;
            this.textRgb = textRgb & 0x00FFFFFF;
        }
    }

    /** Offline built-in Lottie raw model preset for zero-network gift creation. */
    public static final class FallbackModelPreset {
        public final String key;
        public final String title;
        public final String modelName;
        public final int defaultBackdropIndex;

        public FallbackModelPreset(String key, String title, String modelName, int defaultBackdropIndex) {
            this.key = key;
            this.title = title;
            this.modelName = modelName;
            this.defaultBackdropIndex = defaultBackdropIndex;
        }
    }

    public static final List<BackdropPreset> BACKDROP_PRESETS = Collections.unmodifiableList(Arrays.asList(
            new BackdropPreset(1,  "Midnight Blue",  "Полночный синий",   0x5B7DA6, 0x344B6E, 0x162640, 0xD5E6FA),
            new BackdropPreset(2,  "Sapphire",       "Сапфир",            0x5C95D6, 0x3664A8, 0x163466, 0xD4E8FF),
            new BackdropPreset(3,  "Electric Purple","Электрик фиолет",   0x9E6CE0, 0x6B3CA8, 0x3C176E, 0xEAD8FF),
            new BackdropPreset(4,  "Onyx Black",     "Чёрный оникс",      0x474B52, 0x22252A, 0x0C0E11, 0xD4D8E0),
            new BackdropPreset(5,  "Mystic Pearl",   "Мистический жемчуг",0xC998B0, 0x8F5E78, 0x572B42, 0xFFE4F2),
            new BackdropPreset(6,  "Amber",          "Янтарь",            0xE39B44, 0xB5641A, 0x6E3505, 0xFFE7C2),
            new BackdropPreset(7,  "Emerald",        "Изумруд",           0x50B37C, 0x277D4E, 0x0C4A28, 0xCFFAE0),
            new BackdropPreset(8,  "Crimson",        "Багровый",          0xD95965, 0x9E2B38, 0x5E0D17, 0xFFD6DA),
            new BackdropPreset(9,  "Cyber Violet",   "Кибер-фиолет",      0x8266E3, 0x4B34A3, 0x231263, 0xDFD6FF),
            new BackdropPreset(10, "Marine Blue",    "Морская волна",     0x4C98B8, 0x256582, 0x0B384F, 0xCCEFFF),
            new BackdropPreset(11, "Rose Gold",      "Розовое золото",    0xD48C86, 0x9C5550, 0x5C2420, 0xFFE0DD),
            new BackdropPreset(12, "Pure Gold",      "Чистое золото",     0xE5BE4E, 0xB08319, 0x6B4A04, 0xFFF1C2),
            new BackdropPreset(13, "Turquoise",      "Бирюза",            0x47BDB5, 0x1F827D, 0x084A47, 0xC7FFF9),
            new BackdropPreset(14, "Lavender",       "Лаванда",           0x9D8AD9, 0x6755A6, 0x37276E, 0xE8E1FF),
            new BackdropPreset(15, "Burnt Sienna",   "Терракота",         0xCC7052, 0x8F3F26, 0x541B0B, 0xFFDCD0),
            new BackdropPreset(16, "Jade Green",     "Нефрит",            0x5CB88A, 0x317D58, 0x124A2F, 0xD4FFE8),
            new BackdropPreset(17, "Raspberry",      "Малиновый",         0xD45B8E, 0x962C59, 0x570E2E, 0xFFD4E8),
            new BackdropPreset(18, "Steel Grey",     "Стальной серый",    0x778899, 0x485869, 0x23303D, 0xDCE7F2),
            new BackdropPreset(19, "Cobalt Blue",    "Кобальт",           0x5478D6, 0x2B49A1, 0x102463, 0xD4E0FF),
            new BackdropPreset(20, "Coral Red",      "Коралловый",        0xE06E63, 0xA63C32, 0x631912, 0xFFDAD6),
            new BackdropPreset(21, "Deep Plum",      "Сливовый",          0x8C5278, 0x572848, 0x2E0D24, 0xF2D4E8),
            new BackdropPreset(22, "Mint Frost",     "Мятный иней",       0x6CC4A8, 0x3B8A72, 0x165240, 0xD9FFF2),
            new BackdropPreset(23, "Bronze",         "Бронза",            0xB88256, 0x7D4F2B, 0x4A290F, 0xF7DFC8),
            new BackdropPreset(24, "Obsidian Rose",  "Обсидиан-роза",     0x7A4B5C, 0x452230, 0x210B14, 0xF0D1DC)
    ));

    public static final List<FallbackModelPreset> FALLBACK_MODEL_PRESETS = Collections.unmodifiableList(Arrays.asList(
            new FallbackModelPreset("gift",              "Classic Gift",     "Gift Box",         0),
            new FallbackModelPreset("premium_gift",      "Premium Box",      "Premium Ribbon",   2),
            new FallbackModelPreset("gift_upgrade",      "Upgrade Crystal",  "Collectible Gem",  8),
            new FallbackModelPreset("cake",              "Birthday Cake",    "Celebration Cake", 10),
            new FallbackModelPreset("star_premium_2",    "Premium Star",     "Radiant Star",     11),
            new FallbackModelPreset("emoji_stars",       "Starlight",        "Sparkling Stars",  1),
            new FallbackModelPreset("fire_on",           "Eternal Flame",    "Blazing Fire",     7),
            new FallbackModelPreset("stars_topup",       "Golden Coin",      "Star Vault",       5),
            new FallbackModelPreset("stars_send",        "Shooting Star",    "Comet Trail",      12),
            new FallbackModelPreset("email_setup_heart", "Crystal Heart",    "Neon Heart",       16),
            new FallbackModelPreset("msg_emoji_cat",     "Lucky Cat",        "Smiling Cat",      6),
            new FallbackModelPreset("star_fill",         "Nova Emblem",      "Solid Star",       3)
    ));

    /** Authentic Telegram-style Collectible NFT showcase starter templates. */
    public static final class CollectibleShowcasePreset {
        public final String title;
        public final String modelName;
        public final String fallbackRawKey;
        public final int backdropId;
        public final int sampleNum;
        public final int availabilityIssued;
        public final int availabilityTotal;
        public final long starsCost;
        public final String rarityKind;
        public final int modelRarityPermille;
        public final int backdropRarityPermille;

        public CollectibleShowcasePreset(String title, String modelName, String fallbackRawKey,
                                         int backdropId, int sampleNum, int availabilityIssued,
                                         int availabilityTotal, long starsCost, String rarityKind,
                                         int modelRarityPermille, int backdropRarityPermille) {
            this.title = title;
            this.modelName = modelName;
            this.fallbackRawKey = fallbackRawKey;
            this.backdropId = backdropId;
            this.sampleNum = sampleNum;
            this.availabilityIssued = availabilityIssued;
            this.availabilityTotal = availabilityTotal;
            this.starsCost = starsCost;
            this.rarityKind = rarityKind;
            this.modelRarityPermille = modelRarityPermille;
            this.backdropRarityPermille = backdropRarityPermille;
        }
    }

    public static final List<CollectibleShowcasePreset> COLLECTIBLE_SHOWCASE_PRESETS = Collections.unmodifiableList(Arrays.asList(
            new CollectibleShowcasePreset("Astral Shard",     "Obsidian Prism",   "gift_upgrade",      9,  1,    2140, 3000,  5000L,  RARITY_PERMILLE, 5,  15),
            new CollectibleShowcasePreset("Plush Pepe",       "Onyx Frog",        "msg_emoji_cat",     4,  7,    1950, 2000,  10000L, RARITY_LEGENDARY, 5, 10),
            new CollectibleShowcasePreset("Durov's Cap",      "Midnight Silk",    "star_fill",         1,  42,   4800, 5000,  2500L,  RARITY_EPIC,     10, 15),
            new CollectibleShowcasePreset("Eternal Rose",     "Crimson Bloom",    "email_setup_heart", 8,  777,  14200,20000, 500L,   RARITY_PERMILLE, 15, 20),
            new CollectibleShowcasePreset("Golden Vault",     "Pure Bullion",     "stars_topup",       12, 1337, 8500, 10000, 1000L,  RARITY_RARE,     10, 15),
            new CollectibleShowcasePreset("Ion Gem",          "Sapphire Core",    "emoji_stars",       2,  88,   3200, 5000,  1500L,  RARITY_PERMILLE, 8,  12),
            new CollectibleShowcasePreset("Eternal Flame",    "Amber Blaze",      "fire_on",           6,  101,  6400, 10000, 750L,   RARITY_PERMILLE, 12, 18),
            new CollectibleShowcasePreset("Loot Bag",         "Emerald Stash",    "premium_gift",      7,  555,  11000,15000, 1000L,  RARITY_PERMILLE, 15, 20),
            new CollectibleShowcasePreset("Star Nova",        "Radiant Crown",    "star_premium_2",    3,  99,   4100, 5000,  2000L,  RARITY_EPIC,     10, 15),
            new CollectibleShowcasePreset("Comet Trail",      "Turquoise Spark",  "stars_send",        13, 2025, 9200, 12000, 500L,   RARITY_UNCOMMON, 20, 25),
            new CollectibleShowcasePreset("Royal Cake",       "Rose Velvet",      "cake",              11, 365,  18500,25000, 250L,   RARITY_PERMILLE, 25, 20),
            new CollectibleShowcasePreset("Vintage Box",      "Bronze Edition",   "gift",              23, 12,   7500, 10000, 100L,   RARITY_PERMILLE, 20, 25)
    ));

    /** Per-account local visual profile customization specification. */
    public static final class CosmeticsSpec {
        public boolean premiumBadge;
        public String verifiedMode = VERIFIED_NONE;
        public long customBadgeDocId;
        public String customBadgeText = "";
        public long emojiStatusDocId;
        public long emojiStatusCollectibleGiftId;
        public int profileColorId = PROFILE_COLOR_UNSET;
        public int profileCustomCenterRgb;
        public int profileCustomEdgeRgb;
        public long profilePatternDocId;
        public int accentColorId = ACCENT_COLOR_UNSET;
        public long accentPatternDocId;
        public boolean starRatingEnabled;
        public int starRatingLevel = 1;
        public long starRatingStars = 100L;
        public String bioOverride = "";
        public boolean showProfileMenuShortcut = true;

        public CosmeticsSpec() {}

        public CosmeticsSpec copy() {
            CosmeticsSpec c = new CosmeticsSpec();
            c.premiumBadge = this.premiumBadge;
            c.verifiedMode = sanitizeVerifiedMode(this.verifiedMode);
            c.customBadgeDocId = this.customBadgeDocId;
            c.customBadgeText = nonNull(this.customBadgeText);
            c.emojiStatusDocId = this.emojiStatusDocId;
            c.emojiStatusCollectibleGiftId = this.emojiStatusCollectibleGiftId;
            c.profileColorId = this.profileColorId;
            c.profileCustomCenterRgb = this.profileCustomCenterRgb & 0x00FFFFFF;
            c.profileCustomEdgeRgb = this.profileCustomEdgeRgb & 0x00FFFFFF;
            c.profilePatternDocId = this.profilePatternDocId;
            c.accentColorId = this.accentColorId;
            c.accentPatternDocId = this.accentPatternDocId;
            c.starRatingEnabled = this.starRatingEnabled;
            c.starRatingLevel = this.starRatingLevel;
            c.starRatingStars = this.starRatingStars;
            c.bioOverride = nonNull(this.bioOverride);
            c.showProfileMenuShortcut = this.showProfileMenuShortcut;
            return c;
        }
    }

    /** Per-account local Star Gift / Collectible specification. */
    public static final class LocalGiftSpec {
        public long localId;
        public boolean isUnique = true;
        public long catalogGiftId;
        public String title = "Classic Gift";
        public String slug = "";
        public String modelName = "Gift Box";
        public long modelDocId;
        public String modelDocB64 = "";
        public String fallbackRawKey = "gift";
        public int num = 1;
        public int availabilityIssued = 1000;
        public int availabilityTotal = 10000;
        public long starsCost = 50L;
        public int backdropId = 1;
        public String backdropName = "Midnight Blue";
        public int centerRgb = 0x5B7DA6;
        public int edgeRgb = 0x344B6E;
        public int patternRgb = 0x162640;
        public int textRgb = 0xD5E6FA;
        public String patternName = "";
        public long patternDocId;
        public String patternDocB64 = "";
        public String rarityKind = RARITY_PERMILLE;
        public int rarityPermille = 15;
        public int backdropRarityPermille = 15;
        public int patternRarityPermille = 15;
        public boolean limited = true;
        public boolean senderAnonymous = true;
        public String senderName = "";
        public long senderUserId;
        public String message = "";
        public int dateSec;
        public boolean pinnedToTop;
        public boolean wearAsTheme;
        public boolean hiddenOnProfile;
        public String sourceKind = SOURCE_OFFLINE;
        public int orderIndex;

        public LocalGiftSpec() {}

        public LocalGiftSpec copy() {
            LocalGiftSpec g = new LocalGiftSpec();
            g.localId = this.localId;
            g.isUnique = this.isUnique;
            g.catalogGiftId = this.catalogGiftId;
            g.title = nonNull(this.title);
            g.slug = nonNull(this.slug);
            g.modelName = nonNull(this.modelName);
            g.modelDocId = this.modelDocId;
            g.modelDocB64 = nonNull(this.modelDocB64);
            g.fallbackRawKey = sanitizeFallbackKey(this.fallbackRawKey);
            g.num = clampInt(this.num, MIN_GIFT_NUM, MAX_GIFT_NUM);
            g.availabilityIssued = Math.max(1, this.availabilityIssued);
            g.availabilityTotal = Math.max(g.availabilityIssued, this.availabilityTotal);
            g.starsCost = Math.max(0L, this.starsCost);
            g.backdropId = this.backdropId;
            g.backdropName = nonNull(this.backdropName);
            g.centerRgb = this.centerRgb & 0x00FFFFFF;
            g.edgeRgb = this.edgeRgb & 0x00FFFFFF;
            g.patternRgb = this.patternRgb & 0x00FFFFFF;
            g.textRgb = this.textRgb & 0x00FFFFFF;
            g.patternName = nonNull(this.patternName);
            g.patternDocId = this.patternDocId;
            g.patternDocB64 = nonNull(this.patternDocB64);
            g.rarityKind = sanitizeRarityKind(this.rarityKind);
            g.rarityPermille = clampInt(this.rarityPermille, 1, 1000);
            g.backdropRarityPermille = clampInt(this.backdropRarityPermille > 0 ? this.backdropRarityPermille : g.rarityPermille, 1, 1000);
            g.patternRarityPermille = clampInt(this.patternRarityPermille > 0 ? this.patternRarityPermille : g.rarityPermille, 1, 1000);
            g.limited = this.limited;
            g.senderAnonymous = this.senderAnonymous;
            g.senderName = nonNull(this.senderName);
            g.senderUserId = Math.max(0L, this.senderUserId);
            g.message = nonNull(this.message);
            g.dateSec = this.dateSec;
            g.pinnedToTop = this.pinnedToTop;
            g.wearAsTheme = this.wearAsTheme;
            g.hiddenOnProfile = this.hiddenOnProfile;
            g.sourceKind = sanitizeSourceKind(this.sourceKind);
            g.orderIndex = Math.max(0, this.orderIndex);
            return g;
        }

        public void applyBackdropPreset(BackdropPreset preset) {
            if (preset == null) return;
            this.backdropId = preset.backdropId;
            this.backdropName = preset.name;
            this.centerRgb = preset.centerRgb;
            this.edgeRgb = preset.edgeRgb;
            this.patternRgb = preset.patternRgb;
            this.textRgb = preset.textRgb;
        }

        public void applyShowcasePreset(CollectibleShowcasePreset preset) {
            if (preset == null) return;
            this.isUnique = true;
            this.catalogGiftId = 0L;
            this.modelDocId = 0L;
            this.modelDocB64 = "";
            this.title = preset.title;
            this.modelName = preset.modelName;
            this.fallbackRawKey = sanitizeFallbackKey(preset.fallbackRawKey);
            this.num = clampInt(preset.sampleNum, MIN_GIFT_NUM, MAX_GIFT_NUM);
            this.availabilityIssued = Math.max(1, preset.availabilityIssued);
            this.availabilityTotal = Math.max(this.availabilityIssued, preset.availabilityTotal);
            this.starsCost = Math.max(0L, preset.starsCost);
            this.rarityKind = sanitizeRarityKind(preset.rarityKind);
            this.rarityPermille = clampInt(preset.modelRarityPermille, 1, 1000);
            this.backdropRarityPermille = clampInt(preset.backdropRarityPermille, 1, 1000);
            this.patternRarityPermille = clampInt(preset.backdropRarityPermille, 1, 1000);
            this.limited = true;
            this.sourceKind = SOURCE_COLLECTIBLE;
            applyBackdropPreset(findBackdropById(preset.backdropId));
        }
    }

    private ColgramLocalProfileStore() {}

    // -------------------------------------------------------------------------
    // Lifecycle & SharedPreferences Sync
    // -------------------------------------------------------------------------

    public static void init(Context ctx) {
        if (ctx == null) return;
        if (prefs != null) return;
        synchronized (LOCK) {
            if (prefs != null) return;
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            loadAllLocked(sp);
            prefs = sp;
            registerListenerLocked(sp);
        }
    }

    public static void reloadFromDisk(Context ctx) {
        synchronized (LOCK) {
            SharedPreferences sp = prefs;
            if (ctx != null) {
                Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
                sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
            if (sp != null) {
                loadAllLocked(sp);
                prefs = sp;
                registerListenerLocked(sp);
            }
        }
    }

    private static void registerListenerLocked(SharedPreferences sp) {
        if (sp == null) return;
        if (prefListener == null) {
            prefListener = (SharedPreferences.OnSharedPreferenceChangeListener) (sharedPreferences, key) -> {
                if (internalWrite || sharedPreferences == null) return;
                synchronized (LOCK) {
                    loadAllLocked(sharedPreferences);
                }
            };
        }
        try {
            sp.registerOnSharedPreferenceChangeListener(
                    (SharedPreferences.OnSharedPreferenceChangeListener) prefListener);
        } catch (Throwable ignored) {}
    }

    private static void loadAllLocked(SharedPreferences sp) {
        enabledCache.clear();
        cosmeticsCache.clear();
        giftsCache.clear();
        if (sp == null) return;

        Map<String, ?> all;
        try {
            all = sp.getAll();
        } catch (Throwable t) {
            return;
        }
        if (all == null || all.isEmpty()) return;

        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (key == null || val == null) continue;

            if (key.startsWith(PREFIX_ENABLED)) {
                int acc = parseIntSafe(key.substring(PREFIX_ENABLED.length()), -1);
                if (acc >= 0 && val instanceof Boolean) {
                    enabledCache.put(acc, (Boolean) val);
                }
            } else if (key.startsWith(PREFIX_COSMETICS)) {
                int acc = parseIntSafe(key.substring(PREFIX_COSMETICS.length()), -1);
                if (acc >= 0 && val instanceof String) {
                    CosmeticsSpec spec = decodeCosmeticsJson((String) val);
                    if (spec != null) {
                        cosmeticsCache.put(acc, spec);
                    }
                }
            } else if (key.startsWith(PREFIX_GIFTS)) {
                int acc = parseIntSafe(key.substring(PREFIX_GIFTS.length()), -1);
                if (acc >= 0 && val instanceof String) {
                    List<LocalGiftSpec> parsed = decodeGiftsJson((String) val);
                    normalizeGiftOrder(parsed);
                    giftsCache.put(acc, parsed);
                }
            }
        }
    }

    private static int normAccount(int account) {
        return account < 0 ? 0 : account;
    }

    // -------------------------------------------------------------------------
    // Master Toggle (OFF by default)
    // -------------------------------------------------------------------------

    public static boolean isEnabled(int account) {
        Boolean v = enabledCache.get(normAccount(account));
        return v != null && v.booleanValue();
    }

    public static void setEnabled(int account, boolean enabled) {
        int acc = normAccount(account);
        synchronized (LOCK) {
            enabledCache.put(acc, enabled);
            SharedPreferences sp = prefs;
            if (sp != null) {
                internalWrite = true;
                try {
                    sp.edit().putBoolean(PREFIX_ENABLED + acc, enabled).apply();
                } finally {
                    internalWrite = false;
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Cosmetics Spec CRUD
    // -------------------------------------------------------------------------

    /**
     * Zero-allocation read-only snapshot for hot UI bind/draw paths ({@code DialogCell},
     * {@code ProfileActivity}). Callers MUST NOT mutate the returned instance; use
     * {@link #getCosmetics(int)} when a mutable copy is needed.
     */
    public static CosmeticsSpec getCosmeticsReadOnly(int account) {
        CosmeticsSpec spec = cosmeticsCache.get(normAccount(account));
        return spec != null ? spec : EMPTY_COSMETICS_READ_ONLY;
    }

    public static CosmeticsSpec getCosmetics(int account) {
        CosmeticsSpec spec = cosmeticsCache.get(normAccount(account));
        return spec != null ? spec.copy() : new CosmeticsSpec();
    }

    public static void setCosmetics(int account, CosmeticsSpec spec) {
        int acc = normAccount(account);
        CosmeticsSpec safe = spec != null ? spec.copy() : new CosmeticsSpec();
        synchronized (LOCK) {
            CosmeticsSpec prev = cosmeticsCache.get(acc);
            long prevWornId = prev != null ? prev.emojiStatusCollectibleGiftId : 0L;
            cosmeticsCache.put(acc, safe);
            persistCosmeticsLocked(acc, safe);
            if (prevWornId != safe.emojiStatusCollectibleGiftId) {
                syncGiftWearFlagsFromCosmeticsLocked(acc, safe.emojiStatusCollectibleGiftId);
            }
        }
    }

    private static void persistCosmeticsLocked(int acc, CosmeticsSpec spec) {
        SharedPreferences sp = prefs;
        if (sp == null) return;
        String json = encodeCosmeticsJson(spec);
        internalWrite = true;
        try {
            sp.edit().putString(PREFIX_COSMETICS + acc, json).apply();
        } finally {
            internalWrite = false;
        }
    }

    // -------------------------------------------------------------------------
    // Local Gifts CRUD (Unlimited)
    // -------------------------------------------------------------------------

    public static List<LocalGiftSpec> getGifts(int account) {
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(normAccount(account));
            if (list == null || list.isEmpty()) {
                return new ArrayList<>();
            }
            List<LocalGiftSpec> out = new ArrayList<>(list.size());
            for (LocalGiftSpec g : list) {
                if (g != null) out.add(g.copy());
            }
            return out;
        }
    }

    public static List<LocalGiftSpec> getPinnedGifts(int account) {
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(normAccount(account));
            if (list == null || list.isEmpty()) {
                return new ArrayList<>();
            }
            List<LocalGiftSpec> out = new ArrayList<>();
            for (LocalGiftSpec g : list) {
                if (g != null && g.pinnedToTop && !g.hiddenOnProfile) {
                    out.add(g.copy());
                }
            }
            return out;
        }
    }

    public static LocalGiftSpec getGiftById(int account, long localId) {
        if (localId <= 0L) return null;
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(normAccount(account));
            if (list == null) return null;
            for (LocalGiftSpec g : list) {
                if (g != null && g.localId == localId) {
                    return g.copy();
                }
            }
            return null;
        }
    }

    /** Zero-copy read-only lookup for hot UI render paths. Callers MUST NOT mutate returned spec. */
    public static LocalGiftSpec getGiftByIdReadOnly(int account, long localId) {
        if (localId <= 0L) return null;
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(normAccount(account));
            if (list == null) return null;
            for (LocalGiftSpec g : list) {
                if (g != null && g.localId == localId) {
                    return g;
                }
            }
            return null;
        }
    }

    /** Returns a copy of the currently worn collectible gift (wearAsTheme=true), or null if none. */
    public static LocalGiftSpec getWornThemeGift(int account) {
        LocalGiftSpec g = getWornThemeGiftReadOnly(account);
        return g != null ? g.copy() : null;
    }

    /** Zero-copy lookup of the currently worn collectible gift. Callers MUST NOT mutate returned spec. */
    public static LocalGiftSpec getWornThemeGiftReadOnly(int account) {
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null || list.isEmpty()) return null;
            for (LocalGiftSpec g : list) {
                if (g != null && g.wearAsTheme) {
                    return g;
                }
            }
            CosmeticsSpec cos = cosmeticsCache.get(acc);
            if (cos != null && cos.emojiStatusCollectibleGiftId > 0L) {
                for (LocalGiftSpec g : list) {
                    if (g != null && g.localId == cos.emojiStatusCollectibleGiftId) {
                        return g;
                    }
                }
            }
            return null;
        }
    }

    public static int getGiftCount(int account) {
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(normAccount(account));
            return list == null ? 0 : list.size();
        }
    }

    public static boolean hasActiveLocalGifts(int account) {
        return isEnabled(account) && getGiftCount(account) > 0;
    }

    public static LocalGiftSpec addGift(int account, LocalGiftSpec spec) {
        int acc = normAccount(account);
        LocalGiftSpec item = spec != null ? spec.copy() : new LocalGiftSpec();
        if (item.dateSec <= 0) {
            item.dateSec = (int) (System.currentTimeMillis() / 1000L);
        }
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) {
                list = new ArrayList<>();
                giftsCache.put(acc, list);
            }
            long maxId = 0L;
            for (LocalGiftSpec existing : list) {
                if (existing != null && existing.localId > maxId) {
                    maxId = existing.localId;
                }
            }
            if (item.localId <= 0L || containsGiftId(list, item.localId)) {
                item.localId = maxId + 1L;
            }
            item.orderIndex = list.size();
            if (item.wearAsTheme) {
                for (LocalGiftSpec existing : list) {
                    if (existing != null) existing.wearAsTheme = false;
                }
            }
            list.add(item);
            normalizeGiftOrder(list);
            persistGiftsLocked(acc, list);
            if (item.wearAsTheme) {
                syncCosmeticsWornGiftLocked(acc, item.localId, item.modelDocId);
            }
            return item.copy();
        }
    }

    public static boolean updateGift(int account, LocalGiftSpec spec) {
        if (spec == null || spec.localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            for (int i = 0; i < list.size(); i++) {
                LocalGiftSpec cur = list.get(i);
                if (cur != null && cur.localId == spec.localId) {
                    LocalGiftSpec updated = spec.copy();
                    updated.orderIndex = cur.orderIndex;
                    if (updated.dateSec <= 0) {
                        updated.dateSec = cur.dateSec > 0 ? cur.dateSec : (int) (System.currentTimeMillis() / 1000L);
                    }
                    if (updated.wearAsTheme) {
                        for (LocalGiftSpec other : list) {
                            if (other != null && other.localId != updated.localId) {
                                other.wearAsTheme = false;
                            }
                        }
                    }
                    list.set(i, updated);
                    normalizeGiftOrder(list);
                    persistGiftsLocked(acc, list);
                    if (updated.wearAsTheme) {
                        syncCosmeticsWornGiftLocked(acc, updated.localId, updated.modelDocId);
                    } else if (cur.wearAsTheme) {
                        clearCosmeticsWornGiftIfMatchesLocked(acc, updated.localId);
                    }
                    return true;
                }
            }
            return false;
        }
    }

    public static boolean removeGift(int account, long localId) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            for (int i = 0; i < list.size(); i++) {
                LocalGiftSpec cur = list.get(i);
                if (cur != null && cur.localId == localId) {
                    list.remove(i);
                    normalizeGiftOrder(list);
                    persistGiftsLocked(acc, list);
                    clearCosmeticsWornGiftIfMatchesLocked(acc, localId);
                    return true;
                }
            }
            return false;
        }
    }

    public static LocalGiftSpec duplicateGift(int account, long localId) {
        LocalGiftSpec orig = getGiftById(account, localId);
        if (orig == null) return null;
        orig.localId = 0L;
        orig.wearAsTheme = false;
        orig.num = clampInt(orig.num + 1, MIN_GIFT_NUM, MAX_GIFT_NUM);
        orig.dateSec = (int) (System.currentTimeMillis() / 1000L);
        return addGift(account, orig);
    }

    public static void clearGifts(int account) {
        int acc = normAccount(account);
        synchronized (LOCK) {
            giftsCache.remove(acc);
            SharedPreferences sp = prefs;
            if (sp != null) {
                internalWrite = true;
                try {
                    sp.edit().remove(PREFIX_GIFTS + acc).apply();
                } finally {
                    internalWrite = false;
                }
            }
            CosmeticsSpec cos = cosmeticsCache.get(acc);
            if (cos != null && cos.emojiStatusCollectibleGiftId > 0L) {
                CosmeticsSpec updated = cos.copy();
                updated.emojiStatusCollectibleGiftId = 0L;
                cosmeticsCache.put(acc, updated);
                persistCosmeticsLocked(acc, updated);
            }
        }
    }

    public static boolean setWearAsTheme(int account, long localId, boolean wear) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            LocalGiftSpec target = null;
            for (LocalGiftSpec g : list) {
                if (g != null && g.localId == localId) {
                    target = g;
                    break;
                }
            }
            if (target == null) return false;
            for (LocalGiftSpec g : list) {
                if (g != null) {
                    g.wearAsTheme = wear && g.localId == localId;
                }
            }
            persistGiftsLocked(acc, list);
            if (wear) {
                syncCosmeticsWornGiftLocked(acc, localId, target.modelDocId);
            } else {
                clearCosmeticsWornGiftIfMatchesLocked(acc, localId);
            }
            return true;
        }
    }

    public static boolean toggleWearAsTheme(int account, long localId) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            LocalGiftSpec worn = getWornThemeGiftReadOnly(acc);
            boolean nextWear = worn == null || worn.localId != localId;
            setWearAsTheme(acc, localId, nextWear);
            return nextWear;
        }
    }

    public static boolean setHidden(int account, long localId, boolean hidden) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            for (LocalGiftSpec cur : list) {
                if (cur != null && cur.localId == localId) {
                    if (cur.hiddenOnProfile != hidden) {
                        cur.hiddenOnProfile = hidden;
                        if (hidden) {
                            cur.pinnedToTop = false;
                        }
                        persistGiftsLocked(acc, list);
                    }
                    return true;
                }
            }
            return false;
        }
    }

    public static boolean toggleHidden(int account, long localId) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            for (LocalGiftSpec cur : list) {
                if (cur != null && cur.localId == localId) {
                    cur.hiddenOnProfile = !cur.hiddenOnProfile;
                    if (cur.hiddenOnProfile) {
                        cur.pinnedToTop = false;
                    }
                    persistGiftsLocked(acc, list);
                    return cur.hiddenOnProfile;
                }
            }
            return false;
        }
    }

    private static void syncCosmeticsWornGiftLocked(int acc, long localId, long modelDocId) {
        CosmeticsSpec cur = cosmeticsCache.get(acc);
        CosmeticsSpec next = cur != null ? cur.copy() : new CosmeticsSpec();
        next.emojiStatusCollectibleGiftId = localId;
        if (modelDocId != 0L) {
            next.emojiStatusDocId = modelDocId;
        }
        cosmeticsCache.put(acc, next);
        persistCosmeticsLocked(acc, next);
    }

    private static void clearCosmeticsWornGiftIfMatchesLocked(int acc, long localId) {
        CosmeticsSpec cur = cosmeticsCache.get(acc);
        if (cur != null && cur.emojiStatusCollectibleGiftId == localId) {
            CosmeticsSpec updated = cur.copy();
            updated.emojiStatusCollectibleGiftId = 0L;
            cosmeticsCache.put(acc, updated);
            persistCosmeticsLocked(acc, updated);
        }
    }

    private static void syncGiftWearFlagsFromCosmeticsLocked(int acc, long wornLocalId) {
        List<LocalGiftSpec> list = giftsCache.get(acc);
        if (list == null || list.isEmpty()) return;
        boolean changed = false;
        for (LocalGiftSpec g : list) {
            if (g == null) continue;
            boolean shouldWear = wornLocalId > 0L && g.localId == wornLocalId;
            if (g.wearAsTheme != shouldWear) {
                g.wearAsTheme = shouldWear;
                changed = true;
            }
        }
        if (changed) {
            persistGiftsLocked(acc, list);
        }
    }

    public static boolean togglePin(int account, long localId) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            for (LocalGiftSpec cur : list) {
                if (cur != null && cur.localId == localId) {
                    cur.pinnedToTop = !cur.pinnedToTop;
                    if (cur.pinnedToTop) {
                        cur.hiddenOnProfile = false;
                    }
                    persistGiftsLocked(acc, list);
                    return cur.pinnedToTop;
                }
            }
            return false;
        }
    }

    public static boolean setPinned(int account, long localId, boolean pinned) {
        if (localId <= 0L) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null) return false;
            for (LocalGiftSpec cur : list) {
                if (cur != null && cur.localId == localId) {
                    boolean changed = cur.pinnedToTop != pinned || (pinned && cur.hiddenOnProfile);
                    if (changed) {
                        cur.pinnedToTop = pinned;
                        if (pinned) {
                            cur.hiddenOnProfile = false;
                        }
                        persistGiftsLocked(acc, list);
                    }
                    return true;
                }
            }
            return false;
        }
    }

    /** Moves gift by {@code delta} steps (negative = up/earlier, positive = down/later). */
    public static boolean moveGift(int account, long localId, int delta) {
        if (localId <= 0L || delta == 0) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null || list.size() < 2) return false;
            int idx = -1;
            for (int i = 0; i < list.size(); i++) {
                LocalGiftSpec cur = list.get(i);
                if (cur != null && cur.localId == localId) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) return false;
            int target = clampInt(idx + delta, 0, list.size() - 1);
            if (target == idx) return false;
            LocalGiftSpec moved = list.remove(idx);
            list.add(target, moved);
            reindexGiftOrder(list);
            persistGiftsLocked(acc, list);
            return true;
        }
    }

    /** Applies an explicit localId ordering (e.g. after drag-reorder in ProfileGiftsContainer). */
    public static boolean reorderGifts(int account, List<Long> orderedLocalIds) {
        if (orderedLocalIds == null || orderedLocalIds.isEmpty()) return false;
        int acc = normAccount(account);
        synchronized (LOCK) {
            List<LocalGiftSpec> list = giftsCache.get(acc);
            if (list == null || list.size() < 2) return false;
            Map<Long, LocalGiftSpec> byId = new LinkedHashMap<>();
            for (LocalGiftSpec g : list) {
                if (g != null) byId.put(g.localId, g);
            }
            List<LocalGiftSpec> reordered = new ArrayList<>(list.size());
            for (Long id : orderedLocalIds) {
                if (id == null) continue;
                LocalGiftSpec g = byId.remove(id);
                if (g != null) reordered.add(g);
            }
            for (LocalGiftSpec rem : byId.values()) {
                reordered.add(rem);
            }
            reindexGiftOrder(reordered);
            giftsCache.put(acc, reordered);
            persistGiftsLocked(acc, reordered);
            return true;
        }
    }

    public static void resetAccount(int account) {
        int acc = normAccount(account);
        synchronized (LOCK) {
            enabledCache.remove(acc);
            cosmeticsCache.remove(acc);
            giftsCache.remove(acc);
            SharedPreferences sp = prefs;
            if (sp != null) {
                internalWrite = true;
                try {
                    sp.edit()
                            .remove(PREFIX_ENABLED + acc)
                            .remove(PREFIX_COSMETICS + acc)
                            .remove(PREFIX_GIFTS + acc)
                            .apply();
                } finally {
                    internalWrite = false;
                }
            }
        }
    }

    private static void persistGiftsLocked(int acc, List<LocalGiftSpec> list) {
        SharedPreferences sp = prefs;
        if (sp == null) return;
        String json = encodeGiftsJson(list);
        internalWrite = true;
        try {
            sp.edit().putString(PREFIX_GIFTS + acc, json).apply();
        } finally {
            internalWrite = false;
        }
    }

    private static boolean containsGiftId(List<LocalGiftSpec> list, long localId) {
        for (LocalGiftSpec g : list) {
            if (g != null && g.localId == localId) return true;
        }
        return false;
    }

    private static void reindexGiftOrder(List<LocalGiftSpec> list) {
        if (list == null) return;
        for (int i = 0; i < list.size(); i++) {
            LocalGiftSpec g = list.get(i);
            if (g != null) g.orderIndex = i;
        }
    }

    private static void normalizeGiftOrder(List<LocalGiftSpec> list) {
        if (list == null) return;
        Collections.sort(list, new Comparator<LocalGiftSpec>() {
            @Override
            public int compare(LocalGiftSpec a, LocalGiftSpec b) {
                int oa = a != null ? a.orderIndex : Integer.MAX_VALUE;
                int ob = b != null ? b.orderIndex : Integer.MAX_VALUE;
                if (oa != ob) return Integer.compare(oa, ob);
                long ia = a != null ? a.localId : Long.MAX_VALUE;
                long ib = b != null ? b.localId : Long.MAX_VALUE;
                return Long.compare(ia, ib);
            }
        });
        reindexGiftOrder(list);
    }

    // -------------------------------------------------------------------------
    // Account JSON Export / Import
    // -------------------------------------------------------------------------

    public static String exportAccountJson(int account) {
        int acc = normAccount(account);
        synchronized (LOCK) {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("schema", Long.valueOf(EXPORT_SCHEMA_VERSION));
            root.put("enabled", Boolean.valueOf(isEnabled(acc)));
            root.put("cosmetics", cosmeticsToMap(getCosmetics(acc)));
            List<LocalGiftSpec> gifts = getGifts(acc);
            List<Object> giftMaps = new ArrayList<>(gifts.size());
            for (LocalGiftSpec g : gifts) {
                giftMaps.add(giftToMap(g));
            }
            root.put("gifts", giftMaps);
            return writeJson(root);
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean importAccountJson(int account, String json) {
        if (json == null || json.trim().isEmpty()) return false;
        int acc = normAccount(account);
        try {
            Object parsed = new JsonParser(json).parseRoot();
            if (!(parsed instanceof Map<?, ?>)) return false;
            Map<String, Object> root = (Map<String, Object>) parsed;
            boolean hasKnownField = root.containsKey("enabled")
                    || root.containsKey("cosmetics")
                    || root.containsKey("gifts");
            if (!hasKnownField) return false;

            boolean enabled = asBool(root.get("enabled"), isEnabled(acc));
            CosmeticsSpec cosmetics = root.get("cosmetics") instanceof Map<?, ?>
                    ? cosmeticsFromMap((Map<String, Object>) root.get("cosmetics"))
                    : new CosmeticsSpec();
            List<LocalGiftSpec> gifts = new ArrayList<>();
            if (root.get("gifts") instanceof List<?>) {
                List<Object> rawList = (List<Object>) root.get("gifts");
                long nextId = 1L;
                for (Object item : rawList) {
                    if (item instanceof Map<?, ?>) {
                        LocalGiftSpec g = giftFromMap((Map<String, Object>) item);
                        if (g.localId <= 0L || containsGiftId(gifts, g.localId)) {
                            while (containsGiftId(gifts, nextId)) nextId++;
                            g.localId = nextId++;
                        } else if (g.localId >= nextId) {
                            nextId = g.localId + 1L;
                        }
                        gifts.add(g);
                    }
                }
            }
            normalizeGiftOrder(gifts);

            synchronized (LOCK) {
                enabledCache.put(acc, enabled);
                cosmeticsCache.put(acc, cosmetics);
                giftsCache.put(acc, gifts);
                SharedPreferences sp = prefs;
                if (sp != null) {
                    internalWrite = true;
                    try {
                        sp.edit()
                                .putBoolean(PREFIX_ENABLED + acc, enabled)
                                .putString(PREFIX_COSMETICS + acc, encodeCosmeticsJson(cosmetics))
                                .putString(PREFIX_GIFTS + acc, encodeGiftsJson(gifts))
                                .apply();
                    } finally {
                        internalWrite = false;
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Preset Lookups & Helpers
    // -------------------------------------------------------------------------

    public static BackdropPreset findBackdropById(int backdropId) {
        for (BackdropPreset p : BACKDROP_PRESETS) {
            if (p.backdropId == backdropId) return p;
        }
        return BACKDROP_PRESETS.get(0);
    }

    public static FallbackModelPreset findFallbackModel(String key) {
        if (key != null) {
            for (FallbackModelPreset p : FALLBACK_MODEL_PRESETS) {
                if (p.key.equals(key)) return p;
            }
        }
        return FALLBACK_MODEL_PRESETS.get(0);
    }

    /** Parses `#RRGGBB` or `RRGGBB` hex color into 24-bit RGB, or returns {@code fallbackRgb}. */
    public static int parseHexRgb(String hex, int fallbackRgb) {
        if (hex == null) return fallbackRgb & 0x00FFFFFF;
        String s = hex.trim();
        if (s.startsWith("#")) s = s.substring(1);
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        if (s.length() == 8) s = s.substring(2);
        if (s.length() != 6) return fallbackRgb & 0x00FFFFFF;
        try {
            return Integer.parseInt(s, 16) & 0x00FFFFFF;
        } catch (NumberFormatException ignored) {
            return fallbackRgb & 0x00FFFFFF;
        }
    }

    public static String formatHexRgb(int rgb) {
        return String.format(Locale.US, "#%06X", rgb & 0x00FFFFFF);
    }

    // -------------------------------------------------------------------------
    // Pure-JVM Test Helpers
    // -------------------------------------------------------------------------

    public static void initForTest(SharedPreferences sp) {
        synchronized (LOCK) {
            loadAllLocked(sp);
            prefs = sp;
        }
    }

    public static void resetForTests() {
        synchronized (LOCK) {
            prefs = null;
            prefListener = null;
            internalWrite = false;
            enabledCache.clear();
            cosmeticsCache.clear();
            giftsCache.clear();
        }
    }

    public static void resetForTest() {
        resetForTests();
    }

    // -------------------------------------------------------------------------
    // Pure-Java RFC 8259 JSON Serialization & Parsing
    // -------------------------------------------------------------------------

    private static Map<String, Object> cosmeticsToMap(CosmeticsSpec c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("premiumBadge", Boolean.valueOf(c.premiumBadge));
        m.put("verifiedMode", sanitizeVerifiedMode(c.verifiedMode));
        m.put("customBadgeDocId", Long.valueOf(c.customBadgeDocId));
        m.put("customBadgeText", nonNull(c.customBadgeText));
        m.put("emojiStatusDocId", Long.valueOf(c.emojiStatusDocId));
        m.put("emojiStatusCollectibleGiftId", Long.valueOf(c.emojiStatusCollectibleGiftId));
        m.put("profileColorId", Long.valueOf(c.profileColorId));
        m.put("profileCustomCenterRgb", Long.valueOf(c.profileCustomCenterRgb & 0x00FFFFFF));
        m.put("profileCustomEdgeRgb", Long.valueOf(c.profileCustomEdgeRgb & 0x00FFFFFF));
        m.put("profilePatternDocId", Long.valueOf(c.profilePatternDocId));
        m.put("accentColorId", Long.valueOf(c.accentColorId));
        m.put("accentPatternDocId", Long.valueOf(c.accentPatternDocId));
        m.put("starRatingEnabled", Boolean.valueOf(c.starRatingEnabled));
        m.put("starRatingLevel", Long.valueOf(c.starRatingLevel));
        m.put("starRatingStars", Long.valueOf(c.starRatingStars));
        m.put("bioOverride", nonNull(c.bioOverride));
        m.put("showProfileMenuShortcut", Boolean.valueOf(c.showProfileMenuShortcut));
        return m;
    }

    private static CosmeticsSpec cosmeticsFromMap(Map<String, Object> m) {
        CosmeticsSpec c = new CosmeticsSpec();
        if (m == null) return c;
        c.premiumBadge = asBool(m.get("premiumBadge"), false);
        c.verifiedMode = sanitizeVerifiedMode(asString(m.get("verifiedMode"), VERIFIED_NONE));
        c.customBadgeDocId = asLong(m.get("customBadgeDocId"), 0L);
        c.customBadgeText = asString(m.get("customBadgeText"), "");
        c.emojiStatusDocId = asLong(m.get("emojiStatusDocId"), 0L);
        c.emojiStatusCollectibleGiftId = asLong(m.get("emojiStatusCollectibleGiftId"), 0L);
        c.profileColorId = asInt(m.get("profileColorId"), PROFILE_COLOR_UNSET);
        c.profileCustomCenterRgb = asInt(m.get("profileCustomCenterRgb"), 0) & 0x00FFFFFF;
        c.profileCustomEdgeRgb = asInt(m.get("profileCustomEdgeRgb"), 0) & 0x00FFFFFF;
        c.profilePatternDocId = asLong(m.get("profilePatternDocId"), 0L);
        c.accentColorId = asInt(m.get("accentColorId"), ACCENT_COLOR_UNSET);
        c.accentPatternDocId = asLong(m.get("accentPatternDocId"), 0L);
        c.starRatingEnabled = asBool(m.get("starRatingEnabled"), false);
        c.starRatingLevel = asInt(m.get("starRatingLevel"), 1);
        c.starRatingStars = asLong(m.get("starRatingStars"), 100L);
        c.bioOverride = asString(m.get("bioOverride"), "");
        c.showProfileMenuShortcut = asBool(m.get("showProfileMenuShortcut"), true);
        return c;
    }

    private static Map<String, Object> giftToMap(LocalGiftSpec g) {
        Map<String, Object> m = new LinkedHashMap<>();
        int baseRarity = clampInt(g.rarityPermille, 1, 1000);
        int bdRarity = clampInt(g.backdropRarityPermille > 0 ? g.backdropRarityPermille : baseRarity, 1, 1000);
        int patRarity = clampInt(g.patternRarityPermille > 0 ? g.patternRarityPermille : baseRarity, 1, 1000);
        m.put("localId", Long.valueOf(g.localId));
        m.put("isUnique", Boolean.valueOf(g.isUnique));
        m.put("catalogGiftId", Long.valueOf(g.catalogGiftId));
        m.put("title", nonNull(g.title));
        m.put("slug", nonNull(g.slug));
        m.put("modelName", nonNull(g.modelName));
        m.put("modelDocId", Long.valueOf(g.modelDocId));
        m.put("modelDocB64", nonNull(g.modelDocB64));
        m.put("fallbackRawKey", sanitizeFallbackKey(g.fallbackRawKey));
        m.put("num", Long.valueOf(clampInt(g.num, MIN_GIFT_NUM, MAX_GIFT_NUM)));
        m.put("availabilityIssued", Long.valueOf(Math.max(1, g.availabilityIssued)));
        m.put("availabilityTotal", Long.valueOf(Math.max(Math.max(1, g.availabilityIssued), g.availabilityTotal)));
        m.put("starsCost", Long.valueOf(Math.max(0L, g.starsCost)));
        m.put("backdropId", Long.valueOf(g.backdropId));
        m.put("backdropName", nonNull(g.backdropName));
        m.put("centerRgb", Long.valueOf(g.centerRgb & 0x00FFFFFF));
        m.put("edgeRgb", Long.valueOf(g.edgeRgb & 0x00FFFFFF));
        m.put("patternRgb", Long.valueOf(g.patternRgb & 0x00FFFFFF));
        m.put("textRgb", Long.valueOf(g.textRgb & 0x00FFFFFF));
        m.put("patternName", nonNull(g.patternName));
        m.put("patternDocId", Long.valueOf(g.patternDocId));
        m.put("patternDocB64", nonNull(g.patternDocB64));
        m.put("rarityKind", sanitizeRarityKind(g.rarityKind));
        m.put("rarityPermille", Long.valueOf(baseRarity));
        m.put("backdropRarityPermille", Long.valueOf(bdRarity));
        m.put("patternRarityPermille", Long.valueOf(patRarity));
        m.put("limited", Boolean.valueOf(g.limited));
        m.put("senderAnonymous", Boolean.valueOf(g.senderAnonymous));
        m.put("senderName", nonNull(g.senderName));
        m.put("senderUserId", Long.valueOf(Math.max(0L, g.senderUserId)));
        m.put("message", nonNull(g.message));
        m.put("dateSec", Long.valueOf(g.dateSec));
        m.put("pinnedToTop", Boolean.valueOf(g.pinnedToTop));
        m.put("wearAsTheme", Boolean.valueOf(g.wearAsTheme));
        m.put("hiddenOnProfile", Boolean.valueOf(g.hiddenOnProfile));
        m.put("sourceKind", sanitizeSourceKind(g.sourceKind));
        m.put("orderIndex", Long.valueOf(Math.max(0, g.orderIndex)));
        return m;
    }

    private static LocalGiftSpec giftFromMap(Map<String, Object> m) {
        LocalGiftSpec g = new LocalGiftSpec();
        if (m == null) return g;
        g.localId = asLong(m.get("localId"), 0L);
        g.isUnique = asBool(m.containsKey("isUnique") ? m.get("isUnique") : m.get("uniqueCollectible"), true);
        g.catalogGiftId = asLong(m.containsKey("catalogGiftId") ? m.get("catalogGiftId") : m.get("giftId"), 0L);
        g.title = asString(m.get("title"), "Classic Gift");
        g.slug = asString(m.get("slug"), "");
        g.modelName = asString(m.get("modelName"), "Gift Box");
        g.modelDocId = asLong(m.containsKey("modelDocId") ? m.get("modelDocId") : m.get("stickerDocId"), 0L);
        g.modelDocB64 = asString(m.get("modelDocB64"), "");
        g.fallbackRawKey = sanitizeFallbackKey(asString(m.get("fallbackRawKey"), "gift"));
        g.num = clampInt(asInt(m.containsKey("num") ? m.get("num") : m.get("collectibleNum"), 1), MIN_GIFT_NUM, MAX_GIFT_NUM);
        g.availabilityIssued = Math.max(1, asInt(m.get("availabilityIssued"), 1000));
        g.availabilityTotal = Math.max(g.availabilityIssued, asInt(
                m.containsKey("availabilityTotal") ? m.get("availabilityTotal") : m.get("totalIssued"), 10000));
        g.starsCost = Math.max(0L, asLong(m.get("starsCost"), 50L));
        g.backdropId = asInt(m.get("backdropId"), 1);
        g.backdropName = asString(m.get("backdropName"), "Midnight Blue");
        g.centerRgb = asInt(m.containsKey("centerRgb") ? m.get("centerRgb") : m.get("backdropCenterColor"), 0x5B7DA6) & 0x00FFFFFF;
        g.edgeRgb = asInt(m.containsKey("edgeRgb") ? m.get("edgeRgb") : m.get("backdropEdgeColor"), 0x344B6E) & 0x00FFFFFF;
        g.patternRgb = asInt(m.containsKey("patternRgb") ? m.get("patternRgb") : m.get("backdropPatternColor"), 0x162640) & 0x00FFFFFF;
        g.textRgb = asInt(m.containsKey("textRgb") ? m.get("textRgb") : m.get("backdropTextColor"), 0xD5E6FA) & 0x00FFFFFF;
        g.patternName = asString(m.get("patternName"), "");
        g.patternDocId = asLong(m.get("patternDocId"), 0L);
        g.patternDocB64 = asString(m.get("patternDocB64"), "");
        g.rarityKind = sanitizeRarityKind(asString(m.get("rarityKind"), RARITY_PERMILLE));
        g.rarityPermille = clampInt(asInt(m.containsKey("rarityPermille") ? m.get("rarityPermille") : m.get("modelRarityPermille"), 15), 1, 1000);
        g.backdropRarityPermille = clampInt(asInt(m.get("backdropRarityPermille"), g.rarityPermille), 1, 1000);
        g.patternRarityPermille = clampInt(asInt(m.get("patternRarityPermille"), g.rarityPermille), 1, 1000);
        g.limited = asBool(m.get("limited"), true);
        g.senderAnonymous = asBool(m.containsKey("senderAnonymous") ? m.get("senderAnonymous") : m.get("anonymous"), true);
        g.senderName = asString(m.get("senderName"), "");
        g.senderUserId = Math.max(0L, asLong(m.get("senderUserId"), 0L));
        g.message = asString(m.get("message"), "");
        g.dateSec = asInt(m.get("dateSec"), 0);
        g.pinnedToTop = asBool(m.get("pinnedToTop"), false);
        g.wearAsTheme = asBool(m.get("wearAsTheme"), false);
        g.hiddenOnProfile = asBool(m.get("hiddenOnProfile"), false);
        String rawSource = asString(m.get("sourceKind"), "");
        if (rawSource.isEmpty()) {
            if (g.catalogGiftId != 0L) rawSource = SOURCE_CATALOG;
            else if (g.modelDocId > 0L || !g.modelDocB64.isEmpty()) rawSource = SOURCE_STICKER;
            else rawSource = SOURCE_OFFLINE;
        }
        g.sourceKind = sanitizeSourceKind(rawSource);
        g.orderIndex = Math.max(0, asInt(m.get("orderIndex"), 0));
        return g;
    }

    public static String encodeCosmeticsJson(CosmeticsSpec c) {
        return writeJson(cosmeticsToMap(c != null ? c : new CosmeticsSpec()));
    }

    @SuppressWarnings("unchecked")
    public static CosmeticsSpec decodeCosmeticsJson(String json) {
        if (json == null || json.trim().isEmpty()) return new CosmeticsSpec();
        try {
            Object parsed = new JsonParser(json).parseRoot();
            if (parsed instanceof Map<?, ?>) {
                return cosmeticsFromMap((Map<String, Object>) parsed);
            }
        } catch (Throwable ignored) {}
        return new CosmeticsSpec();
    }

    public static String encodeGiftsJson(List<LocalGiftSpec> gifts) {
        List<Object> arr = new ArrayList<>();
        if (gifts != null) {
            for (LocalGiftSpec g : gifts) {
                if (g != null) arr.add(giftToMap(g));
            }
        }
        return writeJson(arr);
    }

    @SuppressWarnings("unchecked")
    public static List<LocalGiftSpec> decodeGiftsJson(String json) {
        List<LocalGiftSpec> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object parsed = new JsonParser(json).parseRoot();
            if (parsed instanceof List<?>) {
                for (Object item : (List<Object>) parsed) {
                    if (item instanceof Map<?, ?>) {
                        out.add(giftFromMap((Map<String, Object>) item));
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static String sanitizeVerifiedMode(String mode) {
        if (VERIFIED_OFFICIAL.equals(mode)) return VERIFIED_OFFICIAL;
        if (VERIFIED_CUSTOM.equals(mode)) return VERIFIED_CUSTOM;
        return VERIFIED_NONE;
    }

    private static String sanitizeRarityKind(String kind) {
        if (RARITY_UNCOMMON.equals(kind)) return RARITY_UNCOMMON;
        if (RARITY_RARE.equals(kind)) return RARITY_RARE;
        if (RARITY_EPIC.equals(kind)) return RARITY_EPIC;
        if (RARITY_LEGENDARY.equals(kind)) return RARITY_LEGENDARY;
        return RARITY_PERMILLE;
    }

    private static String sanitizeSourceKind(String kind) {
        if (SOURCE_CATALOG.equals(kind)) return SOURCE_CATALOG;
        if (SOURCE_COLLECTIBLE.equals(kind)) return SOURCE_COLLECTIBLE;
        if (SOURCE_STICKER.equals(kind)) return SOURCE_STICKER;
        return SOURCE_OFFLINE;
    }

    private static String sanitizeFallbackKey(String key) {
        if (key != null) {
            for (FallbackModelPreset p : FALLBACK_MODEL_PRESETS) {
                if (p.key.equals(key)) return key;
            }
        }
        return "gift";
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int parseIntSafe(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static boolean asBool(Object v, boolean def) {
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        return def;
    }

    private static int asInt(Object v, int def) {
        if (v instanceof Number) return ((Number) v).intValue();
        return def;
    }

    private static long asLong(Object v, long def) {
        if (v instanceof Number) return ((Number) v).longValue();
        return def;
    }

    private static String asString(Object v, String def) {
        if (v instanceof String) return (String) v;
        return def;
    }

    private static String writeJson(Object value) {
        StringBuilder sb = new StringBuilder();
        appendJson(sb, value);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void appendJson(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean) {
            sb.append(((Boolean) value).booleanValue() ? "true" : "false");
        } else if (value instanceof Number) {
            sb.append(value.toString());
        } else if (value instanceof String) {
            appendJsonString(sb, (String) value);
        } else if (value instanceof Map<?, ?>) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                appendJsonString(sb, String.valueOf(entry.getKey()));
                sb.append(':');
                appendJson(sb, entry.getValue());
            }
            sb.append('}');
        } else if (value instanceof List<?>) {
            sb.append('[');
            List<Object> list = (List<Object>) value;
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                appendJson(sb, list.get(i));
            }
            sb.append(']');
        } else {
            appendJsonString(sb, String.valueOf(value));
        }
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"':  sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                        break;
                }
            }
        }
        sb.append('"');
    }

    /** Minimal strict RFC 8259 JSON parser (pure Java, zero external dependencies). */
    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s == null ? "" : s;
            this.pos = 0;
        }

        Object parseRoot() {
            skipWs();
            Object v = parseValue();
            skipWs();
            if (pos != s.length()) {
                throw new IllegalArgumentException("Unexpected trailing JSON at " + pos);
            }
            return v;
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object parseValue() {
            skipWs();
            if (pos >= s.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't') return parseLiteral("true", Boolean.TRUE);
            if (c == 'f') return parseLiteral("false", Boolean.FALSE);
            if (c == 'n') return parseLiteral("null", null);
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
            throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos >= s.length()) {
                    throw new IllegalArgumentException("Unterminated object");
                }
                char c = s.charAt(pos);
                if (c == '}') {
                    pos++;
                    return map;
                }
                if (c == ',') {
                    pos++;
                } else {
                    throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
                }
            }
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos >= s.length()) {
                    throw new IllegalArgumentException("Unterminated array");
                }
                char c = s.charAt(pos);
                if (c == ']') {
                    pos++;
                    return list;
                }
                if (c == ',') {
                    pos++;
                } else {
                    throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
                }
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"':  sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/'); break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u': {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("Truncated unicode escape");
                            }
                            String hex = s.substring(pos, pos + 4);
                            pos += 4;
                            sb.append((char) Integer.parseInt(hex, 16));
                            break;
                        }
                        default:
                            throw new IllegalArgumentException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Object parseLiteral(String lit, Object value) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Invalid literal at " + pos);
            }
            pos += lit.length();
            return value;
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E') {
                    isFloat = true;
                    pos++;
                    if ((c == 'e' || c == 'E') && pos < s.length()
                            && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                        pos++;
                    }
                } else {
                    break;
                }
            }
            String token = s.substring(start, pos);
            try {
                if (isFloat) {
                    return Double.valueOf(Double.parseDouble(token));
                }
                return Long.valueOf(Long.parseLong(token));
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("Invalid number '" + token + "'", nfe);
            }
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at " + pos);
            }
            pos++;
        }
    }
}
