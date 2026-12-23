package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * ColgramShieldConfig — Volatile-cached configuration for Track 2 storage cap,
 * 3-tier Virtual Infinite Storage, Lazy Shadow Vault, Malware/Huge-File Download Shield,
 * and strict Anti-Ping / Spam-Collapse controls (Contract B).
 */
public final class ColgramShieldConfig {

    private static final String PREFS_NAME = "colgram_shield_config";

    private static final String KEY_STORAGE_HARD_CAP_MB = "storage_hard_cap_mb";
    private static final String KEY_STORAGE_CAP_ENABLED = "storage_cap_enabled";
    private static final String KEY_INFINITE_VIRTUAL_STORAGE = "infinite_virtual_storage_enabled";
    private static final String KEY_LAZY_SHADOW_VAULT = "lazy_shadow_vault_enabled";
    private static final String KEY_MALWARE_SHIELD = "malware_download_shield_enabled";
    private static final String KEY_AUTODOWNLOAD_MOBILE_MB = "autodownload_max_mobile_mb";
    private static final String KEY_AUTODOWNLOAD_WIFI_MB = "autodownload_max_wifi_mb";
    private static final String KEY_ANTIPING_STRANGERS_BIG_GROUPS = "anti_ping_strangers_big_groups";
    private static final String KEY_COLLAPSE_SPAM_PINGS = "collapse_spam_pings_enabled";
    private static final String KEY_AUTOCLEAR_SERVER_MENTIONS = "anti_ping_auto_clear_server_mentions";
    private static final String KEY_DATA_SAVER_MODE = "data_saver_mode_enabled";
    private static final String KEY_SHIELD_SINGULAR_V5_MIGRATED = "colgram_shield_singular_v5_migrated";
    private static final String KEY_SHIELD_SINGULAR_V6_MIGRATED = "colgram_shield_singular_v6_migrated";
    private static final String KEY_SHIELD_CG30_CAP_1536_MIGRATED = "colgram_shield_cg30_cap_1536_v1";
    private static final String KEY_CG27_SILENT_ANTIPING_MIGRATED = "shield_cg27_silent_antiping_v1";
    private static final String KEY_CG27_PURGE_FALSE_COLLAPSED = "shield_cg27_purge_false_collapsed_v1";

    public static final int DEFAULT_STORAGE_HARD_CAP_MB = 1536;
    public static final int DEFAULT_AUTODOWNLOAD_MOBILE_MB = 15;
    public static final int DEFAULT_AUTODOWNLOAD_WIFI_MB = 50;
    public static final boolean DEFAULT_ANTI_PING_STRANGERS_BIG_GROUPS = true;
    public static final boolean DEFAULT_COLLAPSE_SPAM_PINGS = false;
    public static final boolean DEFAULT_ANTI_PING_AUTO_CLEAR_SERVER_MENTIONS = true;

    private static volatile SharedPreferences prefs;
    private static volatile Object prefChangeListener;

    private static volatile int storageHardCapMb = DEFAULT_STORAGE_HARD_CAP_MB;
    private static volatile boolean storageCapEnabled = true;
    private static volatile boolean needsInitialSingularVacuum = false;
    private static volatile boolean infiniteVirtualStorageEnabled = true;
    private static volatile boolean lazyShadowVaultEnabled = true;
    private static volatile boolean malwareDownloadShieldEnabled = true;
    private static volatile int autoDownloadMaxMobileMb = DEFAULT_AUTODOWNLOAD_MOBILE_MB;
    private static volatile int autoDownloadMaxWifiMb = DEFAULT_AUTODOWNLOAD_WIFI_MB;
    private static volatile boolean antiPingStrangersBigGroupsEnabled = DEFAULT_ANTI_PING_STRANGERS_BIG_GROUPS;
    private static volatile boolean collapseSpamPingsEnabled = DEFAULT_COLLAPSE_SPAM_PINGS;
    private static volatile boolean antiPingAutoClearServerMentionsEnabled = DEFAULT_ANTI_PING_AUTO_CLEAR_SERVER_MENTIONS;
    private static volatile boolean dataSaverModeEnabled = false;
    private static final java.util.concurrent.atomic.AtomicLong antiPingConfigVersion =
            new java.util.concurrent.atomic.AtomicLong(1L);

    /** Monotonic version bumped whenever Anti-Ping toggles reload or change (for verdict cache invalidation). */
    public static long getAntiPingConfigVersion() {
        return antiPingConfigVersion.get();
    }

    private ColgramShieldConfig() {
    }

    public static void init(Context ctx) {
        if (ctx == null) return;
        if (prefs != null) return;
        synchronized (ColgramShieldConfig.class) {
            if (prefs != null) return;
            Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            SharedPreferences sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            applyStorageCapMigration(appCtx, sp);
            loadAll(sp);
            prefs = sp;
            if (prefChangeListener == null) {
                prefChangeListener = (SharedPreferences.OnSharedPreferenceChangeListener) (p, key) -> {
                    if (p == null) return;
                    try {
                        if (key == null) {
                            loadAll(p);
                        } else {
                            updateKey(p, key);
                        }
                    } catch (Throwable ignored) {}
                };
            }
            try {
                sp.registerOnSharedPreferenceChangeListener((SharedPreferences.OnSharedPreferenceChangeListener) prefChangeListener);
            } catch (Throwable ignored) {}
        }
    }

    /** Cross-track contract: forces reload of all cached shield preferences from disk after restore. */
    public static void reloadFromDisk(Context ctx) {
        synchronized (ColgramShieldConfig.class) {
            SharedPreferences sp = prefs;
            Context appCtx = null;
            if (ctx != null) {
                appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
                sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
            if (sp != null) {
                applyStorageCapMigration(appCtx, sp);
                loadAll(sp);
                prefs = sp;
                if (prefChangeListener == null) {
                    prefChangeListener = (SharedPreferences.OnSharedPreferenceChangeListener) (p, key) -> {
                        if (p == null) return;
                        try {
                            if (key == null) {
                                loadAll(p);
                            } else {
                                updateKey(p, key);
                            }
                        } catch (Throwable ignored) {}
                    };
                }
                try {
                    sp.registerOnSharedPreferenceChangeListener((SharedPreferences.OnSharedPreferenceChangeListener) prefChangeListener);
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void loadAll(SharedPreferences p) {
        if (p == null) return;
        storageHardCapMb = Math.max(0, ColgramConfig.safeGetInt(p, KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB));
        storageCapEnabled = ColgramConfig.safeGetBoolean(p, KEY_STORAGE_CAP_ENABLED, true);
        infiniteVirtualStorageEnabled = ColgramConfig.safeGetBoolean(p, KEY_INFINITE_VIRTUAL_STORAGE, true);
        lazyShadowVaultEnabled = ColgramConfig.safeGetBoolean(p, KEY_LAZY_SHADOW_VAULT, true);
        malwareDownloadShieldEnabled = ColgramConfig.safeGetBoolean(p, KEY_MALWARE_SHIELD, true);
        autoDownloadMaxMobileMb = clampMobileMb(ColgramConfig.safeGetInt(p, KEY_AUTODOWNLOAD_MOBILE_MB, DEFAULT_AUTODOWNLOAD_MOBILE_MB));
        autoDownloadMaxWifiMb = clampWifiMb(ColgramConfig.safeGetInt(p, KEY_AUTODOWNLOAD_WIFI_MB, DEFAULT_AUTODOWNLOAD_WIFI_MB));
        antiPingStrangersBigGroupsEnabled = ColgramConfig.safeGetBoolean(p, KEY_ANTIPING_STRANGERS_BIG_GROUPS, DEFAULT_ANTI_PING_STRANGERS_BIG_GROUPS);
        collapseSpamPingsEnabled = ColgramConfig.safeGetBoolean(p, KEY_COLLAPSE_SPAM_PINGS, DEFAULT_COLLAPSE_SPAM_PINGS);
        antiPingAutoClearServerMentionsEnabled = ColgramConfig.safeGetBoolean(p, KEY_AUTOCLEAR_SERVER_MENTIONS, DEFAULT_ANTI_PING_AUTO_CLEAR_SERVER_MENTIONS);
        dataSaverModeEnabled = ColgramConfig.safeGetBoolean(p, KEY_DATA_SAVER_MODE, false);
        antiPingConfigVersion.incrementAndGet();
    }

    private static void updateKey(SharedPreferences p, String key) {
        switch (key) {
            case KEY_STORAGE_HARD_CAP_MB:
                storageHardCapMb = Math.max(0, ColgramConfig.safeGetInt(p, KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB));
                break;
            case KEY_STORAGE_CAP_ENABLED:
                storageCapEnabled = ColgramConfig.safeGetBoolean(p, KEY_STORAGE_CAP_ENABLED, true);
                break;
            case KEY_INFINITE_VIRTUAL_STORAGE:
                infiniteVirtualStorageEnabled = ColgramConfig.safeGetBoolean(p, KEY_INFINITE_VIRTUAL_STORAGE, true);
                break;
            case KEY_LAZY_SHADOW_VAULT:
                lazyShadowVaultEnabled = ColgramConfig.safeGetBoolean(p, KEY_LAZY_SHADOW_VAULT, true);
                break;
            case KEY_MALWARE_SHIELD:
                malwareDownloadShieldEnabled = ColgramConfig.safeGetBoolean(p, KEY_MALWARE_SHIELD, true);
                break;
            case KEY_AUTODOWNLOAD_MOBILE_MB:
                autoDownloadMaxMobileMb = clampMobileMb(ColgramConfig.safeGetInt(p, KEY_AUTODOWNLOAD_MOBILE_MB, DEFAULT_AUTODOWNLOAD_MOBILE_MB));
                break;
            case KEY_AUTODOWNLOAD_WIFI_MB:
                autoDownloadMaxWifiMb = clampWifiMb(ColgramConfig.safeGetInt(p, KEY_AUTODOWNLOAD_WIFI_MB, DEFAULT_AUTODOWNLOAD_WIFI_MB));
                break;
            case KEY_ANTIPING_STRANGERS_BIG_GROUPS:
                antiPingStrangersBigGroupsEnabled = ColgramConfig.safeGetBoolean(p, KEY_ANTIPING_STRANGERS_BIG_GROUPS, DEFAULT_ANTI_PING_STRANGERS_BIG_GROUPS);
                antiPingConfigVersion.incrementAndGet();
                break;
            case KEY_COLLAPSE_SPAM_PINGS:
                collapseSpamPingsEnabled = ColgramConfig.safeGetBoolean(p, KEY_COLLAPSE_SPAM_PINGS, DEFAULT_COLLAPSE_SPAM_PINGS);
                antiPingConfigVersion.incrementAndGet();
                break;
            case KEY_AUTOCLEAR_SERVER_MENTIONS:
                antiPingAutoClearServerMentionsEnabled = ColgramConfig.safeGetBoolean(p, KEY_AUTOCLEAR_SERVER_MENTIONS, DEFAULT_ANTI_PING_AUTO_CLEAR_SERVER_MENTIONS);
                antiPingConfigVersion.incrementAndGet();
                break;
            case KEY_DATA_SAVER_MODE:
                dataSaverModeEnabled = ColgramConfig.safeGetBoolean(p, KEY_DATA_SAVER_MODE, false);
                break;
            default:
                break;
        }
    }

    private static int clampMobileMb(int mb) {
        return Math.max(1, Math.min(50, mb));
    }

    private static int clampWifiMb(int mb) {
        return Math.max(1, Math.min(150, mb));
    }

    public static int getStorageHardCapMb() {
        return storageHardCapMb;
    }

    public static void setStorageHardCapMb(int mb) {
        int val = Math.max(0, mb);
        storageHardCapMb = val;
        if (val == 0) {
            storageCapEnabled = false;
            ColgramConfig.setExplicitUncappedLocalV5(true);
        }
        SharedPreferences sp = prefs;
        if (sp != null) {
            SharedPreferences.Editor ed = sp.edit().putInt(KEY_STORAGE_HARD_CAP_MB, val);
            if (val == 0) {
                ed.putBoolean(KEY_STORAGE_CAP_ENABLED, false);
            }
            ed.apply();
        }
    }

    public static boolean isStorageCapEnabled() {
        return storageCapEnabled && storageHardCapMb > 0;
    }

    /** True when the user explicitly disabled the hard storage cap or selected 0 ("Без лимита"). */
    public static boolean isExplicitlyUncapped() {
        return !storageCapEnabled || storageHardCapMb <= 0 || ColgramConfig.isUnlimitedMemoryEnabled();
    }

    public static void setStorageCapEnabled(boolean v) {
        storageCapEnabled = v;
        if (!v) {
            ColgramConfig.setExplicitUncappedLocalV5(true);
        }
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_STORAGE_CAP_ENABLED, v).apply();
        }
    }

    public static long getStorageHardCapBytes() {
        if (!storageCapEnabled || storageHardCapMb <= 0 || ColgramConfig.isUnlimitedMemoryEnabled()) {
            return 0L;
        }
        return (long) storageHardCapMb * 1024L * 1024L;
    }

    public static boolean isInfiniteVirtualStorageEnabled() {
        return infiniteVirtualStorageEnabled;
    }

    public static void setInfiniteVirtualStorageEnabled(boolean v) {
        infiniteVirtualStorageEnabled = v;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_INFINITE_VIRTUAL_STORAGE, v).apply();
        }
    }

    public static boolean isLazyShadowVaultEnabled() {
        return lazyShadowVaultEnabled;
    }

    public static void setLazyShadowVaultEnabled(boolean v) {
        lazyShadowVaultEnabled = v;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_LAZY_SHADOW_VAULT, v).apply();
        }
    }

    public static boolean isMalwareDownloadShieldEnabled() {
        return malwareDownloadShieldEnabled;
    }

    public static void setMalwareDownloadShieldEnabled(boolean v) {
        malwareDownloadShieldEnabled = v;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_MALWARE_SHIELD, v).apply();
        }
    }

    public static int getAutoDownloadMaxMobileMb() {
        return autoDownloadMaxMobileMb;
    }

    public static void setAutoDownloadMaxMobileMb(int mb) {
        int val = clampMobileMb(mb);
        autoDownloadMaxMobileMb = val;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putInt(KEY_AUTODOWNLOAD_MOBILE_MB, val).apply();
        }
    }

    public static int getAutoDownloadMaxWifiMb() {
        return autoDownloadMaxWifiMb;
    }

    public static void setAutoDownloadMaxWifiMb(int mb) {
        int val = clampWifiMb(mb);
        autoDownloadMaxWifiMb = val;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putInt(KEY_AUTODOWNLOAD_WIFI_MB, val).apply();
        }
    }

    public static boolean isAntiPingStrangersBigGroupsEnabled() {
        return antiPingStrangersBigGroupsEnabled;
    }

    /**
     * Resolves effective participant count for Anti-Ping big-group evaluation:
     * Telegram lightweight TL_channel megagroups frequently report participants_count == 0
     * until ChatFull is fetched. Treat megagroups with unknown count (<= 0) as eligible (50)
     * instead of silently bypassing Anti-Ping.
     */
    public static int resolveEffectiveGroupParticipants(int rawParticipantsCount, boolean isMegagroup) {
        if (rawParticipantsCount > 0) {
            return rawParticipantsCount;
        }
        return isMegagroup ? 50 : 0;
    }

    public static void setAntiPingStrangersBigGroupsEnabled(boolean v) {
        antiPingStrangersBigGroupsEnabled = v;
        antiPingConfigVersion.incrementAndGet();
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_ANTIPING_STRANGERS_BIG_GROUPS, v).apply();
        }
    }

    public static boolean isCollapseSpamPingsEnabled() {
        return collapseSpamPingsEnabled;
    }

    public static void setCollapseSpamPingsEnabled(boolean v) {
        collapseSpamPingsEnabled = v;
        antiPingConfigVersion.incrementAndGet();
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_COLLAPSE_SPAM_PINGS, v).apply();
        }
    }

    public static boolean isAntiPingAutoClearServerMentionsEnabled() {
        return antiPingAutoClearServerMentionsEnabled;
    }

    public static void setAntiPingAutoClearServerMentionsEnabled(boolean v) {
        antiPingAutoClearServerMentionsEnabled = v;
        antiPingConfigVersion.incrementAndGet();
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_AUTOCLEAR_SERVER_MENTIONS, v).apply();
        }
    }

    public static boolean isDataSaverModeEnabled() {
        return dataSaverModeEnabled;
    }

    /** True when either strict Data Saver or Smart/Ultra Traffic Saver is active. */
    public static boolean isSmartOrStrictDataSaverActive() {
        return dataSaverModeEnabled || ColgramTrafficSaver.isSmartOrUltraSaverActive();
    }

    public static void setDataSaverModeEnabled(boolean v) {
        dataSaverModeEnabled = v;
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(KEY_DATA_SAVER_MODE, v).apply();
        }
    }

    /** One-time v5 Singular Storage rescue migration: enforces 512 MB cap unless explicitly uncapped after v5. */
    public static void applyStorageCapMigration(Context appCtx, SharedPreferences sp) {
        if (sp == null) return;
        try {
            if (appCtx != null) {
                ColgramConfig.init(appCtx);
            }
            if (!ColgramConfig.safeGetBoolean(sp, KEY_SHIELD_SINGULAR_V5_MIGRATED, false)) {
                boolean explicitUncappedV5 = ColgramConfig.isExplicitUncappedLocalV5();
                boolean preV4Unlimited = ColgramConfig.wasPreV4UnlimitedOptIn();
                boolean prevCapDisabled = sp.contains(KEY_STORAGE_CAP_ENABLED)
                        && !ColgramConfig.safeGetBoolean(sp, KEY_STORAGE_CAP_ENABLED, true);
                int prevMb = ColgramConfig.safeGetInt(sp, KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                SharedPreferences.Editor ed = sp.edit()
                        .putBoolean(KEY_SHIELD_SINGULAR_V5_MIGRATED, true);
                if (!explicitUncappedV5) {
                    boolean legacyUncapped = prevCapDisabled || preV4Unlimited
                            || ColgramConfig.isUnlimitedMemoryEnabled();
                    if (legacyUncapped) {
                        ed.putBoolean(KEY_STORAGE_CAP_ENABLED, true);
                        ed.putInt(KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                        needsInitialSingularVacuum = true;
                    } else if (!sp.contains(KEY_STORAGE_CAP_ENABLED)) {
                        ed.putBoolean(KEY_STORAGE_CAP_ENABLED, true);
                        if (!sp.contains(KEY_STORAGE_HARD_CAP_MB) || prevMb <= 0) {
                            ed.putInt(KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                        }
                    } else if (prevMb <= 0) {
                        ed.putInt(KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                    }
                }
                ed.apply();
            }
            // One-time v6 alignment + CG30 1536 MB cache-thrash prevention migration:
            // upgrades legacy 512 MB default to 1536 MB once so viewed media isn't evicted and re-downloaded over LTE.
            if (!ColgramConfig.safeGetBoolean(sp, KEY_SHIELD_SINGULAR_V6_MIGRATED, false)) {
                boolean explicitUncappedV5 = ColgramConfig.isExplicitUncappedLocalV5();
                int curMb = ColgramConfig.safeGetInt(sp, KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                SharedPreferences.Editor edV6 = sp.edit()
                        .putBoolean(KEY_SHIELD_SINGULAR_V6_MIGRATED, true);
                if (!explicitUncappedV5 && (curMb > DEFAULT_STORAGE_HARD_CAP_MB || curMb <= 0 || ColgramConfig.isUnlimitedMemoryEnabled())) {
                    edV6.putBoolean(KEY_STORAGE_CAP_ENABLED, true);
                    edV6.putInt(KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                    needsInitialSingularVacuum = true;
                }
                edV6.apply();
            }
            if (!ColgramConfig.safeGetBoolean(sp, KEY_SHIELD_CG30_CAP_1536_MIGRATED, false)) {
                boolean explicitUncappedV5 = ColgramConfig.isExplicitUncappedLocalV5();
                int curMb = ColgramConfig.safeGetInt(sp, KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                SharedPreferences.Editor edCg30 = sp.edit()
                        .putBoolean(KEY_SHIELD_CG30_CAP_1536_MIGRATED, true);
                if (!explicitUncappedV5 && curMb == 512) {
                    edCg30.putInt(KEY_STORAGE_HARD_CAP_MB, DEFAULT_STORAGE_HARD_CAP_MB);
                }
                edCg30.apply();
            }
            // One-time CG27 Silent Anti-Ping migration: legacy builds defaulted collapse_spam_pings
            // to true, hiding message text behind tap-to-reveal. Reset to false once while keeping
            // silent Anti-Ping & server mention auto-clear enabled; future manual opt-in persists.
            if (!ColgramConfig.safeGetBoolean(sp, KEY_CG27_SILENT_ANTIPING_MIGRATED, false)) {
                sp.edit()
                        .putBoolean(KEY_COLLAPSE_SPAM_PINGS, false)
                        .putBoolean(KEY_CG27_SILENT_ANTIPING_MIGRATED, true)
                        .apply();
            }
            // One-time CG27 false-positive collapsed-spam cleanup: purges legacy non-ping / hyperlink
            // / clean-stranger rows so enabling "Скрывать текст спам-пингов" starts clean.
            if (!ColgramConfig.safeGetBoolean(sp, KEY_CG27_PURGE_FALSE_COLLAPSED, false)) {
                if (appCtx != null) {
                    try {
                        ColgramDatabase.getInstance(appCtx).clearAllCollapsedSpam();
                    } catch (Throwable ignored) {}
                }
                sp.edit()
                        .putBoolean(KEY_CG27_PURGE_FALSE_COLLAPSED, true)
                        .apply();
            }
        } catch (Throwable ignored) {}
    }

    public static boolean consumeNeedsInitialSingularVacuum() {
        boolean shieldNeed = needsInitialSingularVacuum;
        needsInitialSingularVacuum = false;
        boolean cfgNeed = ColgramConfig.consumeSingularStorageV5InitialVacuumNeeded();
        return shieldNeed || cfgNeed;
    }

    /** Pure-JVM test helper executing storage cap upgrade migration and loading volatile caches. */
    public static void initForTest(SharedPreferences sp) {
        if (sp == null) return;
        applyStorageCapMigration(null, sp);
        loadAll(sp);
        prefs = sp;
    }

    /** Resets volatile defaults for isolated JVM unit tests. */
    public static void resetForTest() {
        prefs = null;
        storageHardCapMb = DEFAULT_STORAGE_HARD_CAP_MB;
        storageCapEnabled = true;
        needsInitialSingularVacuum = false;
        infiniteVirtualStorageEnabled = true;
        lazyShadowVaultEnabled = true;
        malwareDownloadShieldEnabled = true;
        autoDownloadMaxMobileMb = DEFAULT_AUTODOWNLOAD_MOBILE_MB;
        autoDownloadMaxWifiMb = DEFAULT_AUTODOWNLOAD_WIFI_MB;
        antiPingStrangersBigGroupsEnabled = DEFAULT_ANTI_PING_STRANGERS_BIG_GROUPS;
        collapseSpamPingsEnabled = DEFAULT_COLLAPSE_SPAM_PINGS;
        antiPingAutoClearServerMentionsEnabled = DEFAULT_ANTI_PING_AUTO_CLEAR_SERVER_MENTIONS;
        dataSaverModeEnabled = false;
        antiPingConfigVersion.incrementAndGet();
    }
}
