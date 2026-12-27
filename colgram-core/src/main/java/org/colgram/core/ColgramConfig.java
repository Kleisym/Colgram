package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * ColgramConfig — Central configuration management for privacy, cloaking,
 * storage sandboxing, ghost mode, and proxy bypass settings.
 */
public class ColgramConfig {
    private static final String PREFS_NAME = "colgram_secure_config";
    /** Non-backed-up telemetry file isolating high-frequency defender counter churn from auto-backup fingerprints. */
    public static final String TELEMETRY_PREFS_NAME = "colgram_defender_stats";
    private static final long DEFENDER_STATS_FLUSH_DEBOUNCE_MS = 60_000L;

    // Cloaking
    private static final String KEY_CLOAK_ENABLED = "cloak_enabled";
    private static final String KEY_CLOAK_USER_EXPLICIT = "cloak_user_explicit";
    private static final String KEY_CLOAK_V3_DEFAULT_ON_MIGRATED = "colgram_cloak_v3_default_on";
    private static final String KEY_SPOOF_MODEL = "spoof_device_model";
    private static final String KEY_SPOOF_SYSTEM_VERSION = "spoof_system_version";
    private static final String KEY_SPOOF_LANG = "spoof_system_lang";
    private static final String KEY_CLOAK_INIT_BUMP = "cloak_init_version_bump";
    private static final String KEY_CLOAK_REINIT_MIGRATED = "colgram_cloak_reinit_v2";

    // Message Vault
    private static final String KEY_ANTI_DELETE_ENABLED = "anti_delete_enabled";
    private static final String KEY_EDIT_HISTORY_ENABLED = "edit_history_enabled";
    private static final String KEY_CHAT_WALLPAPER_ENABLED = "chat_wallpaper_enabled";
    private static final String KEY_PRESERVE_MEDIA = "preserve_deleted_media";
    private static final String KEY_ANTI_DELETE_WIPE = "anti_delete_wipe_row";
    private static final String KEY_ANTI_DELETE_HIGHLIGHT = "anti_delete_highlight";
    private static final String KEY_ANTI_DELETE_MAX_MEDIA_MB = "anti_delete_max_media_mb";
    private static final String KEY_AUTO_PIN_NEVER_EXPIRE = "anti_delete_auto_pin_never_expire";
    private static final String KEY_ANTI_DELETE_GROUPS_CHANNELS_MEDIA = "anti_delete_groups_channels_media";

    public static final int DEFAULT_ANTI_DELETE_MAX_MEDIA_MB = 50;
    public static final int MAX_ANTI_DELETE_MAX_MEDIA_MB = 2048;

    // Always-On Background & OTA Throttle (declared here for init/load clarity)
    private static final String KEY_ALWAYS_BACKGROUND = "always_background_enabled";
    private static final String KEY_PINNED_BG_NOTIFICATION = "pinned_bg_notification_enabled";
    private static final String KEY_PINNED_BG_NOTIF_CG73_MIGRATED = "pinned_bg_notif_cg73_migrated";

    // Ghost Mode
    private static final String KEY_GHOST_READ = "ghost_read_receipts";
    private static final String KEY_GHOST_AUTO_FLUSH_ON_DISABLE = "ghost_auto_flush_on_disable";
    private static final String KEY_GHOST_TYPING = "ghost_typing_indicator";
    private static final String KEY_GHOST_ONLINE = "ghost_offline_mode";
    private static final String KEY_ALWAYS_ONLINE = "always_online_mode";
    private static final String KEY_BYPASS_FLAG_SECURE = "bypass_flag_secure";

    // Contact Sync & Per-User Muted DM Anti-Delete
    private static final String KEY_CONTACT_SYNC_OPT_IN = "contact_sync_opt_in";
    private static final String KEY_KEEP_DELETED_MUTED_DM_PREFIX = "keep_del_muted_dm_";
    private static final String KEY_ALLOW_DELETE_DIALOG_PREFIX = "anti_delete_bypass_dialog_";
    private static final String KEY_COLEMAILER_COMMANDS = "colemailer_commands_enabled";
    private static final String KEY_DEFENDER_BG_HEAL = "defender_bg_heal_enabled";
    private static final String KEY_MAX_ANON_PREV_SAVED = "max_anon_prev_saved";
    private static final String KEY_MAX_ANON_PREV_GHOST_READ = "max_anon_prev_ghost_read";
    private static final String KEY_MAX_ANON_PREV_GHOST_TYPING = "max_anon_prev_ghost_typing";
    private static final String KEY_MAX_ANON_PREV_GHOST_ONLINE = "max_anon_prev_ghost_online";
    private static final String KEY_MAX_ANON_PREV_STEALTH_STORIES = "max_anon_prev_stealth_stories";
    private static final String KEY_MAX_ANON_PREV_ALWAYS_ONLINE = "max_anon_prev_always_online";
    private static final String KEY_MAX_ANON_PREV_BYPASS_FLAG_SECURE = "max_anon_prev_bypass_flag_secure";
    private static final String KEY_MAX_ANON_PREV_HIDE_SCREENSHOT_NOTIFY = "max_anon_prev_hide_screenshot_notify";
    private static final String KEY_MAX_ANON_PREV_CLOAK_ENABLED = "max_anon_prev_cloak_enabled";
    private static final String KEY_MAX_ANON_PREV_AUTO_HIDE_PHONE = "max_anon_prev_auto_hide_phone";
    private static final String KEY_MAX_ANON_PREV_HIDE_PHONE_LOCAL = "max_anon_prev_hide_phone_local";
    private static final String KEY_MAX_ANON_PREV_STRICT_PROXY_SECURITY = "max_anon_prev_strict_proxy_security";
    private static final String KEY_MAX_ANON_PREV_DOH_ENABLED = "max_anon_prev_doh_enabled";
    private static final String KEY_MAX_ANON_PREV_AUTO_PROXY = "max_anon_prev_auto_proxy";
    private static final String KEY_MAX_ANON_PREV_FORWARD_NO_QUOTE = "max_anon_prev_forward_no_quote";
    private static final String KEY_MAX_ANON_PREV_CONFIRM_CALLS = "max_anon_prev_confirm_calls";
    private static final String KEY_MAX_ANON_PREV_CONFIRM_LINKS = "max_anon_prev_confirm_links";
    private static final String KEY_OBSERVED_LAST_SEEN = "observed_last_seen";

    // Storage Sandbox
    private static final String KEY_SANDBOX_STORAGE_ENABLED = "sandbox_storage_enabled";
    private static final String KEY_CUSTOM_STORAGE_DIR = "custom_storage_dir";

    // Privacy on login
    private static final String KEY_AUTO_HIDE_PHONE = "auto_hide_phone_number";

    // Network & Proxies
    private static final String KEY_BUILTIN_PROXY_ENABLED = "builtin_proxy_enabled";
    private static final String KEY_DOH_ENABLED = "doh_resolver_enabled";
    private static final String KEY_PROXY_BROWSER_ENABLED = "proxy_browser_enabled";
    private static final String KEY_SYSTEM_DPI_VPN_ENABLED = "system_dpi_vpn_enabled";
    private static final String KEY_NETPULSE_MOBILE_V2 = "netpulse_mobile_v2_enabled";
    private static final String KEY_CUSTOM_MASQUE_EDGE = "custom_masque_edge_host_port";
    private static final String KEY_UPDATE_REPO = "github_update_repo";
    private static final String KEY_AUTO_UPDATE_ENABLED = "auto_update_enabled";

    // Theme
    private static final String KEY_CYBER_THEME_ENABLED = "cyber_theme_enabled";

    // Version switching
    private static final String KEY_PENDING_UPSTREAM_TAG = "pending_upstream_tag";

    // Mini-app floating windows
    private static final String KEY_MINIAPP_PIP_ENABLED = "miniapp_pip_enabled";
    private static final String KEY_MINIAPP_PIP_MAX = "miniapp_pip_max_windows";
    private static final String KEY_MINIAPP_PIP_POS_PREFIX = "miniapp_pip_pos_";

    // Local Fake Chat Sandbox (CG28)
    private static final String KEY_FAKE_CHAT_ENABLED = "fake_chat_enabled";

    // Defaults
    public static final String DEFAULT_MODEL = "Google Pixel 8 Pro";
    public static final String DEFAULT_SYSTEM_VERSION = "SDK 34";
    public static final String DEFAULT_LANG = "en";
    public static final String DEFAULT_STORAGE_FOLDER = "Colgram";
    public static final String DEFAULT_UPDATE_REPO = "Kleisym/Colgram";
    public static final String DEFAULT_AUTO_REPLY_TEXT =
            "Привет, {first_name}! Сейчас занят, отвечу позже. ({time})";
    public static final String DEFAULT_AUTO_REPLY_AWAY_TEXT =
            "Сейчас не в сети (нерабочее время), {first_name}. Отвечу утром!";
    public static final String DEFAULT_QUICK_BAR_ITEMS = ColgramBuildFlags.KOLITI_ENABLED
            ? "ghost,proxy,koliti,saved,theme"
            : "ghost,proxy,saved,theme";

    private static final Object INIT_LOCK = new Object();
    private static volatile boolean initialized = false;
    private static volatile Context appContextRef;
    private static volatile SharedPreferences prefs;
    private static volatile SharedPreferences telemetryPrefs;
    private static volatile boolean defenderStatsDirty = false;
    private static final Object TELEMETRY_FLUSH_LOCK = new Object();
    private static volatile java.util.concurrent.ScheduledExecutorService configPersistExecutor;
    private static volatile java.util.concurrent.ScheduledFuture<?> pendingDefenderStatsFlush;

    // In-memory volatile caches populated in init() and kept synchronized via setters +
    // SharedPreferences.OnSharedPreferenceChangeListener so UI/network threads never block
    // on SharedPreferencesImpl locks during hot calls.
    private static volatile boolean cloakEnabled = true;
    private static volatile boolean cloakUserExplicit = false;
    private static volatile String spoofDeviceModel = DEFAULT_MODEL;
    private static volatile String spoofSystemVersion = DEFAULT_SYSTEM_VERSION;
    private static volatile String spoofLang = DEFAULT_LANG;
    private static volatile int cloakInitVersionBump = 0;
    private static volatile boolean antiDeleteEnabled = true;
    private static volatile boolean editHistoryEnabled = true;
    private static volatile boolean antiDeleteHighlightEnabled = true;
    private static volatile boolean antiDeleteWipeEnabled = false;
    private static volatile boolean chatWallpaperEnabled = true;
    private static volatile boolean preserveMediaEnabled = true;
    private static volatile int antiDeleteMaxMediaMb = DEFAULT_ANTI_DELETE_MAX_MEDIA_MB;
    private static volatile boolean autoPinNeverExpire = true;
    private static volatile boolean antiDeleteGroupsChannelsMediaEnabled = false;
    private static volatile boolean ghostReadEnabled = false;
    private static volatile boolean ghostAutoFlushOnDisableEnabled = false;
    private static volatile boolean ghostTypingEnabled = false;
    private static volatile boolean ghostOnlineEnabled = false;
    private static volatile boolean alwaysOnlineEnabled = false;
    private static volatile boolean observedLastSeenEnabled = true;
    private static volatile boolean maxAnonPrevSavedMem = false;
    private static volatile boolean maxAnonPrevGhostReadMem = false;
    private static volatile boolean maxAnonPrevGhostTypingMem = false;
    private static volatile boolean maxAnonPrevGhostOnlineMem = false;
    private static volatile boolean maxAnonPrevAlwaysOnlineMem = false;
    private static volatile boolean maxAnonPrevStealthStoriesMem = false;
    private static volatile boolean maxAnonPrevBypassFlagSecureMem = true;
    private static volatile boolean maxAnonPrevHideScreenshotNotifyMem = true;
    private static volatile boolean maxAnonPrevCloakEnabledMem = true;
    private static volatile boolean maxAnonPrevAutoHidePhoneMem = false;
    private static volatile boolean maxAnonPrevHidePhoneLocalMem = false;
    private static volatile boolean maxAnonPrevStrictProxySecurityMem = true;
    private static volatile boolean maxAnonPrevDohEnabledMem = true;
    private static volatile boolean maxAnonPrevAutoProxyMem = false;
    private static volatile boolean maxAnonPrevForwardNoQuoteMem = false;
    private static volatile boolean maxAnonPrevConfirmCallsMem = false;
    private static volatile boolean maxAnonPrevConfirmLinksMem = false;
    private static volatile boolean bypassFlagSecureEnabled = true;
    private static volatile boolean contactSyncOptInEnabled = false;
    private static volatile boolean colemailerCommandsEnabled = true;
    private static volatile boolean defenderBackgroundHealEnabled = true;
    private static volatile boolean autoHidePhoneEnabled = false;
    private static volatile boolean sandboxStorageEnabled = true;
    private static volatile String customStorageDir = DEFAULT_STORAGE_FOLDER;
    private static volatile boolean builtinProxyEnabled = true;
    private static volatile boolean dohEnabled = true;
    private static volatile boolean proxyBrowserEnabled = true;
    private static volatile boolean systemDpiVpnEnabled = false;
    private static volatile boolean netPulseMobileV2Enabled = true;
    private static volatile String customMasqueEdge = "";
    private static volatile String updateRepo = DEFAULT_UPDATE_REPO;
    private static volatile boolean autoUpdateEnabled = true;
    private static volatile boolean cyberThemeEnabled = false;
    private static volatile String pendingUpstreamTag = null;
    private static volatile boolean miniAppPipEnabled = true;
    private static volatile int miniAppPipMaxWindows = 0;
    private static volatile boolean autoReplyEnabled = false;
    private static volatile String autoReplyText = DEFAULT_AUTO_REPLY_TEXT;
    private static volatile boolean autoReplyInGroups = false;
    private static volatile int autoReplyCooldownSec = 300;
    private static volatile boolean autoReplyScheduleEnabled = false;
    private static volatile boolean autoReplyOnlyWhenAway = false;
    private static volatile int autoReplyStartMin = 22 * 60;
    private static volatile int autoReplyEndMin = 9 * 60;
    private static volatile String autoReplyAwayText = DEFAULT_AUTO_REPLY_AWAY_TEXT;
    private static volatile int autoReplyAudience = ColgramAutoReplyPolicy.AUDIENCE_ALL;
    private static volatile boolean autoReplyToBots = false;
    private static volatile String autoReplyBlacklist = "";
    private static volatile int liveWallpaperStyle = ColgramLiveWallpaper.STYLE_AURORA;
    private static volatile boolean keywordAlertsEnabled = false;
    private static volatile String keywordAlertsList = "";
    private static volatile String[] keywordAlertsTokens = new String[0];
    private static volatile boolean messageLoggerEnabled = false;
    private static final String WARP_DESIRED_MARKER_FILE = "colgram_warp_desired";
    private static final Object WARP_DESIRED_MARKER_LOCK = new Object();
    private static volatile java.io.File markerDirRef;
    private static volatile boolean warpEnabled = false;
    private static volatile String botTokenPrefill = "";
    private static volatile boolean autoProxyEnabled = false;
    private static volatile boolean strictProxySecurityEnabled = true;
    private static volatile String browserRouteMode = "LOCAL_DPI";
    private static volatile String browserRouteSocks = "";
    private static volatile boolean maxAnonymityEnabled = false;
    private static volatile boolean saveOneTimeMediaEnabled = true;
    private static volatile boolean hideScreenshotNotifyEnabled = true;
    private static volatile boolean stealthStoriesEnabled = false;
    private static volatile boolean forwardNoQuoteEnabled = false;
    private static volatile boolean hidePhoneLocalEnabled = false;
    private static volatile boolean antiDeleteSelfEnabled = true;
    private static volatile boolean confirmCallsEnabled = false;
    private static volatile boolean confirmStickersEnabled = false;
    private static volatile boolean confirmLinksEnabled = false;
    private static volatile boolean tlsMimicEnabled = true;
    private static volatile boolean ipv6BypassEnabled = false;
    private static volatile boolean dcRemapEnabled = false;
    private static volatile boolean dcRemapLoaded = false;
    private static volatile String relayUrl = "";
    private static volatile boolean spamGuardEnabled = true;
    private static volatile boolean notificationAdFilterEnabled = false;
    private static volatile boolean saveLeadsEnabled = false;
    private static volatile boolean broadcasterEnabled = false;
    private static volatile boolean autoSubEnabled = false;
    private static volatile String defaultMuteMode = "silent";
    private static volatile String helperBotToken = "";
    private static volatile String colemailerState = "";
    private static volatile boolean unlimitedMemoryConfigured = false;
    private static volatile boolean unlimitedMemoryEnabled = false;
    private static volatile boolean preV4UnlimitedOptIn = false;
    private static volatile boolean explicitUncappedLocalV5 = false;
    private static volatile boolean singularStorageV5NeedsInitialVacuum = false;
    private static volatile boolean autoCompressStorageEnabled = true;
    private static volatile boolean alwaysBackgroundEnabled = true;
    private static volatile boolean pinnedBackgroundNotificationEnabled = true;
    private static volatile long lastAutoUpdateCheckMs = 0L;
    private static volatile boolean showMessageSecondsEnabled = false;
    private static volatile boolean showMessageIdEnabled = true;
    private static volatile boolean defenderEnabled = true;
    private static volatile boolean defenderAutoCloseEnabled = true;
    private static volatile boolean defenderBlockVoipP2pEnabled = true;
    private static volatile boolean defenderBlockBotLocationEnabled = true;
    private static volatile boolean defenderStripTrackersEnabled = true;
    private static volatile boolean defenderWebViewHardeningEnabled = true;
    private static volatile long defenderLastScanMs = 0L;
    private static volatile int defenderFixedTotal = 0;
    private static volatile int defenderTrackersStripped = 0;
    private static volatile int defenderP2pBlocked = 0;
    private static volatile boolean quickBarEnabled = true;
    private static volatile java.util.List<String> quickBarItems = parseQuickBarItems(DEFAULT_QUICK_BAR_ITEMS);
    private static volatile boolean fakeChatEnabled = false;
    private static volatile boolean excludeStockTelegramFromVpn = false;
    private static volatile boolean filterOtherTelegramAppsEnabled = false;

    private static final String NULL_SENTINEL = new String("");
    private static final Object DEFENDER_COUNTER_LOCK = new Object();
    private static final java.util.concurrent.ConcurrentHashMap<String, String> pinnedEndpointsCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, String> miniAppPipPosCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, String> chatVideoWallpapersCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, String> chatImageWallpapersCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, Boolean> keepDeletedMutedDmCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, Boolean> allowDeleteDialogCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static volatile Object prefChangeListener;

    /** Type-safe {@link SharedPreferences#getBoolean} that strips corrupted wrong-type entries instead of throwing. */
    public static boolean safeGetBoolean(SharedPreferences sp, String key, boolean def) {
        if (sp == null || key == null) return def;
        try {
            return sp.getBoolean(key, def);
        } catch (ClassCastException e) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return def;
        }
    }

    /** Type-safe {@link SharedPreferences#getInt} that strips corrupted wrong-type entries instead of throwing. */
    public static int safeGetInt(SharedPreferences sp, String key, int def) {
        if (sp == null || key == null) return def;
        try {
            return sp.getInt(key, def);
        } catch (ClassCastException e) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return def;
        }
    }

    /** Type-safe {@link SharedPreferences#getLong} that strips corrupted wrong-type entries instead of throwing. */
    public static long safeGetLong(SharedPreferences sp, String key, long def) {
        if (sp == null || key == null) return def;
        try {
            return sp.getLong(key, def);
        } catch (ClassCastException e) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return def;
        }
    }

    /** Type-safe {@link SharedPreferences#getFloat} that strips corrupted wrong-type entries instead of throwing. */
    public static float safeGetFloat(SharedPreferences sp, String key, float def) {
        if (sp == null || key == null) return def;
        try {
            return sp.getFloat(key, def);
        } catch (ClassCastException e) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return def;
        }
    }

    /** Type-safe {@link SharedPreferences#getString} that strips corrupted wrong-type entries instead of throwing. */
    public static String safeGetString(SharedPreferences sp, String key, String def) {
        if (sp == null || key == null) return def;
        try {
            return sp.getString(key, def);
        } catch (ClassCastException e) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return def;
        }
    }

    /** Type-safe {@link SharedPreferences#getStringSet} that strips corrupted wrong-type entries instead of throwing. */
    public static java.util.Set<String> safeGetStringSet(SharedPreferences sp, String key, java.util.Set<String> def) {
        if (sp == null || key == null) return def;
        try {
            return sp.getStringSet(key, def);
        } catch (ClassCastException e) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored) {}
            return def;
        }
    }

    public static void init(Context context) {
        if (!initialized && context != null) {
            synchronized (INIT_LOCK) {
                if (!initialized) {
                    Context appCtx = context.getApplicationContext();
                    if (appCtx == null) appCtx = context;
                    appContextRef = appCtx;
                    SharedPreferences sp = null;
                    try {
                        sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                        prefs = sp;
                        try {
                            telemetryPrefs = appCtx.getSharedPreferences(TELEMETRY_PREFS_NAME, Context.MODE_PRIVATE);
                        } catch (Throwable ignored) {}
                        applyStartupMigrations(sp);
                    } catch (Throwable migErr) {
                        logInitFailure("startup migration failed", migErr);
                    }
                    if (sp != null) {
                        try {
                            loadAllCachedPrefs(sp);
                        } catch (Throwable loadErr) {
                            logInitFailure("loadAllCachedPrefs failed", loadErr);
                        }
                        try {
                            if (prefChangeListener == null) {
                                prefChangeListener = (SharedPreferences.OnSharedPreferenceChangeListener) (sharedPreferences, key) -> {
                                    if (sharedPreferences == null) return;
                                    try {
                                        if (key == null) {
                                            loadAllCachedPrefs(sharedPreferences);
                                        } else {
                                            updateCachedKey(sharedPreferences, key);
                                        }
                                    } catch (Throwable listenerErr) {
                                        logInitFailure("prefChangeListener failed for key=" + key, listenerErr);
                                    }
                                };
                            }
                            sp.registerOnSharedPreferenceChangeListener((SharedPreferences.OnSharedPreferenceChangeListener) prefChangeListener);
                        } catch (Throwable regErr) {
                            logInitFailure("registerOnSharedPreferenceChangeListener failed", regErr);
                        }
                        initialized = true;
                    }
                }
            }
        }
        // The WARP row's gate asks whether the MASQUE client exists without loading it, and needs a
        // Context to answer from the package. ColgramConfig.init is the one initialiser every entry
        // point already calls, so it is where that Context is available.
        if (context != null) {
            Context probeCtx = context.getApplicationContext();
            if (probeCtx == null) probeCtx = context;
            appContextRef = probeCtx;
            resolveMarkerDir(probeCtx);
            ColgramMasqueNative.setProbeContext(probeCtx);
            try {
                ColgramDesignConfig.init(probeCtx);
            } catch (Throwable t) {
                logInitFailure("ColgramDesignConfig.init failed", t);
            }
            try {
                ColgramLocalProfileStore.init(probeCtx);
            } catch (Throwable t) {
                logInitFailure("ColgramLocalProfileStore.init failed", t);
            }
        }
    }

    /** Re-runs migrations and refreshes in-memory caches after external disk restoration. */
    public static void reloadFromDisk(Context context) {
        if (context != null) {
            Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            synchronized (INIT_LOCK) {
                appContextRef = appCtx;
                resolveMarkerDir(appCtx);
                try {
                    prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                } catch (Throwable t) {
                    logInitFailure("reloadFromDisk getSharedPreferences failed", t);
                }
            }
        }
        reloadFromDisk();
    }

    /** Re-runs migrations and refreshes in-memory caches after external disk restoration. */
    public static void reloadFromDisk() {
        synchronized (INIT_LOCK) {
            SharedPreferences sp = prefs;
            if (sp == null && appContextRef != null) {
                try {
                    sp = appContextRef.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                } catch (Throwable t) {
                    logInitFailure("reloadFromDisk getSharedPreferences failed", t);
                }
            }
            if (sp != null) {
                try {
                    applyStartupMigrations(sp);
                } catch (Throwable migErr) {
                    logInitFailure("reloadFromDisk migration failed", migErr);
                }
                try {
                    loadAllCachedPrefs(sp);
                } catch (Throwable loadErr) {
                    logInitFailure("reloadFromDisk loadAllCachedPrefs failed", loadErr);
                }
                prefs = sp;
                initialized = true;
                syncWarpDesiredMarker(appContextRef);
            }
        }
    }

    /** Executes one-time preference migrations safely before cached reads or dependent configs run. */
    public static void applyStartupMigrations(SharedPreferences sp) {
        if (sp == null) return;
        final boolean upgradingPreHygiene = safeGetBoolean(sp, "colgram_defaults_v3_migrated", false);
        // Upgrade defaults once so anti-delete self-preserve & auto-compress storage are ON by default.
        if (!safeGetBoolean(sp, "colgram_defaults_v3_migrated", false)) {
            SharedPreferences.Editor v3Ed = sp.edit()
                    .putBoolean(KEY_ANTI_DELETE_ENABLED, true)
                    .putBoolean(KEY_ANTI_DELETE_SELF, true)
                    .putBoolean(KEY_ANTI_DELETE_WIPE, false)
                    .putBoolean(KEY_ANTI_DELETE_HIGHLIGHT, true)
                    .putBoolean("auto_compress_storage_enabled", true)
                    .putBoolean("colgram_defaults_v3_migrated", true);
            if (!sp.contains(KEY_UNLIMITED_MEMORY)) {
                v3Ed.putBoolean(KEY_UNLIMITED_MEMORY, false);
            }
            v3Ed.apply();
        }
        // Record any pre-v4 Unlimited Memory opt-in BEFORE applying v4 hard-cap defaults so upgrades preserve it.
        if (!safeGetBoolean(sp, "colgram_defaults_v4_cap_migrated", false)) {
            boolean prevUnlimited = sp.contains(KEY_UNLIMITED_MEMORY)
                    && safeGetBoolean(sp, KEY_UNLIMITED_MEMORY, false);
            sp.edit()
                    .putBoolean(KEY_PRE_V4_UNLIMITED_OPTIN, prevUnlimited)
                    .putBoolean(KEY_UNLIMITED_MEMORY, prevUnlimited)
                    .putBoolean("auto_compress_storage_enabled", true)
                    .putBoolean("colgram_defaults_v4_cap_migrated", true)
                    .apply();
        }
        // One-time v5 Singular Infinite Cloud Storage rescue migration:
        // legacy ci183/v4 unlimited_memory_enabled=true left phones uncapped at 0L cap (3 GB+ bloat).
        // Rescue to Singular 512 MB cap unless explicitly set uncapped AFTER v5 migration.
        if (!safeGetBoolean(sp, KEY_SINGULAR_STORAGE_V5_MIGRATED, false)) {
            boolean explicitUncapped = safeGetBoolean(sp, KEY_EXPLICIT_UNCAPPED_LOCAL_V5, false);
            boolean wasUnlimited = safeGetBoolean(sp, KEY_UNLIMITED_MEMORY, false);
            SharedPreferences.Editor v5Ed = sp.edit()
                    .putBoolean(KEY_SINGULAR_STORAGE_V5_MIGRATED, true)
                    .putBoolean("auto_compress_storage_enabled", true);
            if (!explicitUncapped) {
                v5Ed.putBoolean(KEY_UNLIMITED_MEMORY, false);
                if (wasUnlimited) {
                    singularStorageV5NeedsInitialVacuum = true;
                }
            }
            v5Ed.apply();
        }
        // One-time v6 CG20 storage cap alignment alongside ColgramShieldConfig v6 migration
        if (!safeGetBoolean(sp, "colgram_singular_storage_v6_migrated", false)) {
            boolean explicitUncapped = safeGetBoolean(sp, KEY_EXPLICIT_UNCAPPED_LOCAL_V5, false);
            boolean wasUnlimited = safeGetBoolean(sp, KEY_UNLIMITED_MEMORY, false);
            SharedPreferences.Editor v6Ed = sp.edit()
                    .putBoolean("colgram_singular_storage_v6_migrated", true);
            if (!explicitUncapped && wasUnlimited) {
                v6Ed.putBoolean(KEY_UNLIMITED_MEMORY, false);
                singularStorageV5NeedsInitialVacuum = true;
            }
            v6Ed.apply();
        }
        // One-time safety migration: lead auto-forwarding to Saved Messages must be strictly opt-in
        // so messages from other chats are NEVER silently forwarded into Saved Messages by default.
        if (!safeGetBoolean(sp, "colgram_save_leads_optin_v1", false)) {
            sp.edit()
                    .putBoolean(KEY_COLEMAILER_SAVE_LEADS, false)
                    .putBoolean("colgram_save_leads_optin_v1", true)
                    .apply();
        }
        if (!safeGetBoolean(sp, KEY_LIVE_WALLPAPER_WAVES_MIGRATED, false)) {
            SharedPreferences.Editor lwEd = sp.edit()
                    .putBoolean(KEY_LIVE_WALLPAPER_WAVES_MIGRATED, true);
            if (!sp.contains(KEY_LIVE_WALLPAPER_STYLE)) {
                lwEd.putInt(KEY_LIVE_WALLPAPER_STYLE, ColgramLiveWallpaper.STYLE_AURORA);
            }
            lwEd.apply();
        }
        if (!safeGetBoolean(sp, KEY_CLOAK_REINIT_MIGRATED, false)) {
            sp.edit()
                    .putBoolean(KEY_CLOAK_REINIT_MIGRATED, true)
                    .apply();
        }
        // One-time session hygiene migration: eliminate auto-fired phone privacy RPCs,
        // normalize legacy "SDK N (Android M)" strings to "SDK N", strip raw bot_token_prefill
        // duplicate, and seal helper_bot_token.
        if (!safeGetBoolean(sp, "colgram_session_hygiene_v1", false)) {
            SharedPreferences.Editor hygEd = sp.edit();
            hygEd.remove("bot_token_prefill");
            hygEd.putBoolean("colgram_session_hygiene_v1", true);
            if (sp.contains(KEY_SPOOF_SYSTEM_VERSION)) {
                String rawSys = safeGetString(sp, KEY_SPOOF_SYSTEM_VERSION, DEFAULT_SYSTEM_VERSION);
                hygEd.putString(KEY_SPOOF_SYSTEM_VERSION,
                        ColgramSessionHygiene.normalizeAndroidSystemVersion(rawSys));
            }
            String existingHelperTok = safeGetString(sp, KEY_COLEMAILER_BOT_TOKEN, "");
            if (existingHelperTok != null && !existingHelperTok.isEmpty()
                    && !existingHelperTok.startsWith(BOT_SECRET_PREFIX)) {
                String sealedTok = sealBotSecret(existingHelperTok);
                if (!sealedTok.isEmpty()) {
                    hygEd.putString(KEY_COLEMAILER_BOT_TOKEN, sealedTok);
                }
            }
            if (upgradingPreHygiene && !safeGetBoolean(sp, KEY_MAX_ANONYMITY, false)) {
                hygEd.putBoolean(KEY_AUTO_HIDE_PHONE, false);
                hygEd.putBoolean(KEY_STEALTH_STORIES, false);
            }
            hygEd.apply();
        }
        // One-time v3 default-ON Device Cloak migration:
        // - Fresh installs and users downgraded by v1 get Cloak ON by default (unless explicit toggle saved)
        // - Fresh installs select one stable random hardware profile via SecureRandom (anti-monoculture)
        // - Legacy marketing model aliases are canonicalized to hardware Build.MANUFACTURER + Build.MODEL
        if (!safeGetBoolean(sp, KEY_CLOAK_V3_DEFAULT_ON_MIGRATED, false)) {
            SharedPreferences.Editor v3CloakEd = sp.edit();
            v3CloakEd.putBoolean(KEY_CLOAK_V3_DEFAULT_ON_MIGRATED, true);
            boolean userExplicit = safeGetBoolean(sp, KEY_CLOAK_USER_EXPLICIT, false);
            if (!userExplicit) {
                v3CloakEd.putBoolean(KEY_CLOAK_ENABLED, true);
            }
            if (!sp.contains(KEY_SPOOF_MODEL)) {
                ColgramCloak.DeviceProfile rnd = ColgramCloak.getRandomProfile();
                v3CloakEd.putString(KEY_SPOOF_MODEL, rnd.model);
                v3CloakEd.putString(KEY_SPOOF_SYSTEM_VERSION, rnd.systemVersion);
            } else {
                String rawModel = safeGetString(sp, KEY_SPOOF_MODEL, DEFAULT_MODEL);
                String canonicalModel = ColgramCloak.canonicalizeModel(rawModel);
                String canonicalSys = ColgramCloak.getSystemVersionForModel(
                        canonicalModel, safeGetString(sp, KEY_SPOOF_SYSTEM_VERSION, ""));
                v3CloakEd.putString(KEY_SPOOF_MODEL, canonicalModel);
                v3CloakEd.putString(KEY_SPOOF_SYSTEM_VERSION, canonicalSys);
            }
            v3CloakEd.apply();
        }
        // One-time CG73 migration: default pinned background notification ON when always-background
        // is enabled so Android 12-16 keepalive works reliably out of the box. Explicit subsequent
        // opt-outs (setPinnedBackgroundNotificationEnabled(false)) are honored permanently.
        if (!safeGetBoolean(sp, KEY_PINNED_BG_NOTIF_CG73_MIGRATED, false)) {
            SharedPreferences.Editor pbnEd = sp.edit();
            pbnEd.putBoolean(KEY_PINNED_BG_NOTIF_CG73_MIGRATED, true);
            boolean alwaysBgNow = safeGetBoolean(sp, KEY_ALWAYS_BACKGROUND, true);
            if (!sp.contains(KEY_PINNED_BG_NOTIFICATION) || alwaysBgNow) {
                pbnEd.putBoolean(KEY_PINNED_BG_NOTIFICATION, true);
            }
            pbnEd.apply();
        }
    }

    /** Pure-JVM test helper executing startup migrations and loading volatile caches from a SharedPreferences double. */
    public static void migrateAndLoadForTest(SharedPreferences sp) {
        if (sp == null) return;
        synchronized (INIT_LOCK) {
            applyStartupMigrations(sp);
            loadAllCachedPrefs(sp);
            prefs = sp;
            initialized = true;
        }
    }

    /** Resets volatile test state for isolated JVM migration tests. */
    public static void resetForTest() {
        synchronized (INIT_LOCK) {
            initialized = false;
            prefs = null;
            telemetryPrefs = null;
            synchronized (TELEMETRY_FLUSH_LOCK) {
                if (pendingDefenderStatsFlush != null) {
                    pendingDefenderStatsFlush.cancel(false);
                    pendingDefenderStatsFlush = null;
                }
                defenderStatsDirty = false;
            }
            appContextRef = null;
            synchronized (WARP_DESIRED_MARKER_LOCK) {
                markerDirRef = null;
            }
            cloakEnabled = true;
            cloakUserExplicit = false;
            spoofDeviceModel = DEFAULT_MODEL;
            spoofSystemVersion = DEFAULT_SYSTEM_VERSION;
            spoofLang = DEFAULT_LANG;
            cloakInitVersionBump = 0;
            autoHidePhoneEnabled = false;
            stealthStoriesEnabled = false;
            maxAnonymityEnabled = false;
            antiDeleteEnabled = true;
            antiDeleteMaxMediaMb = DEFAULT_ANTI_DELETE_MAX_MEDIA_MB;
            autoPinNeverExpire = true;
            antiDeleteGroupsChannelsMediaEnabled = false;
            ghostReadEnabled = false;
            ghostAutoFlushOnDisableEnabled = false;
            ghostTypingEnabled = false;
            ghostOnlineEnabled = false;
            alwaysOnlineEnabled = false;
            observedLastSeenEnabled = true;
            maxAnonPrevSavedMem = false;
            bypassFlagSecureEnabled = true;
            hideScreenshotNotifyEnabled = true;
            hidePhoneLocalEnabled = false;
            strictProxySecurityEnabled = true;
            dohEnabled = true;
            autoProxyEnabled = false;
            forwardNoQuoteEnabled = false;
            confirmCallsEnabled = false;
            confirmLinksEnabled = false;
            contactSyncOptInEnabled = false;
            colemailerCommandsEnabled = true;
            defenderBackgroundHealEnabled = true;
            excludeStockTelegramFromVpn = false;
            filterOtherTelegramAppsEnabled = false;
            keepDeletedMutedDmCache.clear();
            allowDeleteDialogCache.clear();
            botTokenPrefill = DEFAULT_BOT_TOKEN;
            helperBotToken = "";
            unlimitedMemoryConfigured = false;
            unlimitedMemoryEnabled = false;
            preV4UnlimitedOptIn = false;
            explicitUncappedLocalV5 = false;
            singularStorageV5NeedsInitialVacuum = false;
            autoCompressStorageEnabled = true;
            alwaysBackgroundEnabled = true;
            pinnedBackgroundNotificationEnabled = true;
            systemDpiVpnEnabled = false;
            netPulseMobileV2Enabled = true;
            customMasqueEdge = "";
            fakeChatEnabled = false;
        }
    }

    private static void loadAllCachedPrefs(SharedPreferences p) {
        if (p == null) return;
        cloakEnabled = safeGetBoolean(p, KEY_CLOAK_ENABLED, true);
        cloakUserExplicit = safeGetBoolean(p, KEY_CLOAK_USER_EXPLICIT, false);
        spoofDeviceModel = ColgramCloak.canonicalizeModel(safeGetString(p, KEY_SPOOF_MODEL, DEFAULT_MODEL));
        spoofSystemVersion = ColgramCloak.getSystemVersionForModel(
                spoofDeviceModel,
                safeGetString(p, KEY_SPOOF_SYSTEM_VERSION, DEFAULT_SYSTEM_VERSION));
        spoofLang = safeGetString(p, KEY_SPOOF_LANG, DEFAULT_LANG);
        cloakInitVersionBump = safeGetInt(p, KEY_CLOAK_INIT_BUMP, 0);
        antiDeleteEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_ENABLED, true);
        editHistoryEnabled = safeGetBoolean(p, KEY_EDIT_HISTORY_ENABLED, true);
        antiDeleteHighlightEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_HIGHLIGHT, true);
        antiDeleteWipeEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_WIPE, false);
        chatWallpaperEnabled = safeGetBoolean(p, KEY_CHAT_WALLPAPER_ENABLED, true);
        preserveMediaEnabled = safeGetBoolean(p, KEY_PRESERVE_MEDIA, true);
        antiDeleteMaxMediaMb = clampAntiDeleteMaxMediaMb(safeGetInt(p, KEY_ANTI_DELETE_MAX_MEDIA_MB, DEFAULT_ANTI_DELETE_MAX_MEDIA_MB));
        autoPinNeverExpire = safeGetBoolean(p, KEY_AUTO_PIN_NEVER_EXPIRE, true);
        antiDeleteGroupsChannelsMediaEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_GROUPS_CHANNELS_MEDIA, false);
        ghostReadEnabled = safeGetBoolean(p, KEY_GHOST_READ, false);
        ghostAutoFlushOnDisableEnabled = safeGetBoolean(p, KEY_GHOST_AUTO_FLUSH_ON_DISABLE, false);
        ghostTypingEnabled = safeGetBoolean(p, KEY_GHOST_TYPING, false);
        ghostOnlineEnabled = safeGetBoolean(p, KEY_GHOST_ONLINE, false);
        alwaysOnlineEnabled = !ghostOnlineEnabled && safeGetBoolean(p, KEY_ALWAYS_ONLINE, false);
        observedLastSeenEnabled = safeGetBoolean(p, KEY_OBSERVED_LAST_SEEN, true);
        bypassFlagSecureEnabled = safeGetBoolean(p, KEY_BYPASS_FLAG_SECURE, true);
        contactSyncOptInEnabled = safeGetBoolean(p, KEY_CONTACT_SYNC_OPT_IN, false);
        colemailerCommandsEnabled = safeGetBoolean(p, KEY_COLEMAILER_COMMANDS, true);
        defenderBackgroundHealEnabled = safeGetBoolean(p, KEY_DEFENDER_BG_HEAL, true);
        autoHidePhoneEnabled = safeGetBoolean(p, KEY_AUTO_HIDE_PHONE, false);
        sandboxStorageEnabled = safeGetBoolean(p, KEY_SANDBOX_STORAGE_ENABLED, true);
        customStorageDir = safeGetString(p, KEY_CUSTOM_STORAGE_DIR, DEFAULT_STORAGE_FOLDER);
        builtinProxyEnabled = safeGetBoolean(p, KEY_BUILTIN_PROXY_ENABLED, true);
        dohEnabled = safeGetBoolean(p, KEY_DOH_ENABLED, true);
        proxyBrowserEnabled = safeGetBoolean(p, KEY_PROXY_BROWSER_ENABLED, true);
        systemDpiVpnEnabled = safeGetBoolean(p, KEY_SYSTEM_DPI_VPN_ENABLED, false);
        netPulseMobileV2Enabled = safeGetBoolean(p, KEY_NETPULSE_MOBILE_V2, true);
        customMasqueEdge = safeGetString(p, KEY_CUSTOM_MASQUE_EDGE, "");
        updateRepo = safeGetString(p, KEY_UPDATE_REPO, DEFAULT_UPDATE_REPO);
        autoUpdateEnabled = safeGetBoolean(p, KEY_AUTO_UPDATE_ENABLED, true);
        cyberThemeEnabled = safeGetBoolean(p, KEY_CYBER_THEME_ENABLED, false);
        pendingUpstreamTag = safeGetString(p, KEY_PENDING_UPSTREAM_TAG, null);
        miniAppPipEnabled = safeGetBoolean(p, KEY_MINIAPP_PIP_ENABLED, true);
        miniAppPipMaxWindows = safeGetInt(p, KEY_MINIAPP_PIP_MAX, 0);
        autoReplyEnabled = safeGetBoolean(p, KEY_AUTO_REPLY_ENABLED, false);
        autoReplyText = safeGetString(p, KEY_AUTO_REPLY_TEXT, DEFAULT_AUTO_REPLY_TEXT);
        autoReplyInGroups = safeGetBoolean(p, KEY_AUTO_REPLY_GROUPS, false);
        autoReplyCooldownSec = safeGetInt(p, KEY_AUTO_REPLY_COOLDOWN, 300);
        autoReplyScheduleEnabled = safeGetBoolean(p, KEY_AUTO_REPLY_SCHEDULE, false);
        autoReplyOnlyWhenAway = safeGetBoolean(p, KEY_AUTO_REPLY_ONLY_AWAY, false);
        autoReplyStartMin = safeGetInt(p, KEY_AUTO_REPLY_START_MIN, 22 * 60);
        autoReplyEndMin = safeGetInt(p, KEY_AUTO_REPLY_END_MIN, 9 * 60);
        autoReplyAwayText = safeGetString(p, KEY_AUTO_REPLY_AWAY_TEXT, DEFAULT_AUTO_REPLY_AWAY_TEXT);
        autoReplyAudience = safeGetInt(p, KEY_AUTO_REPLY_AUDIENCE, ColgramAutoReplyPolicy.AUDIENCE_ALL);
        autoReplyToBots = safeGetBoolean(p, KEY_AUTO_REPLY_BOTS, false);
        autoReplyBlacklist = safeGetString(p, KEY_AUTO_REPLY_BLACKLIST, "");
        liveWallpaperStyle = safeGetInt(p, KEY_LIVE_WALLPAPER_STYLE, ColgramLiveWallpaper.STYLE_AURORA);
        keywordAlertsEnabled = safeGetBoolean(p, KEY_KEYWORD_ALERTS, false);
        keywordAlertsList = safeGetString(p, KEY_KEYWORD_ALERTS_LIST, "");
        keywordAlertsTokens = parseKeywordAlertTokens(keywordAlertsList);
        messageLoggerEnabled = safeGetBoolean(p, KEY_MESSAGE_LOGGER, false);
        warpEnabled = safeGetBoolean(p, KEY_WARP_ENABLED, false);
        botTokenPrefill = DEFAULT_BOT_TOKEN;
        autoProxyEnabled = safeGetBoolean(p, KEY_AUTO_PROXY, false);
        strictProxySecurityEnabled = safeGetBoolean(p, KEY_STRICT_PROXY_SECURITY, true);
        browserRouteMode = safeGetString(p, KEY_BROWSER_ROUTE, "LOCAL_DPI");
        browserRouteSocks = safeGetString(p, KEY_BROWSER_ROUTE_SOCKS, "");
        maxAnonymityEnabled = safeGetBoolean(p, KEY_MAX_ANONYMITY, false);
        saveOneTimeMediaEnabled = safeGetBoolean(p, KEY_SAVE_ONETIME_MEDIA, true);
        hideScreenshotNotifyEnabled = safeGetBoolean(p, KEY_HIDE_SCREENSHOT_NOTIFY, true);
        stealthStoriesEnabled = safeGetBoolean(p, KEY_STEALTH_STORIES, false);
        forwardNoQuoteEnabled = safeGetBoolean(p, KEY_FORWARD_NO_QUOTE, false);
        hidePhoneLocalEnabled = safeGetBoolean(p, KEY_HIDE_PHONE_LOCAL, false);
        antiDeleteSelfEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_SELF, true);
        confirmCallsEnabled = safeGetBoolean(p, KEY_CONFIRM_CALLS, false);
        confirmStickersEnabled = safeGetBoolean(p, KEY_CONFIRM_STICKERS, false);
        confirmLinksEnabled = safeGetBoolean(p, KEY_CONFIRM_LINKS, false);
        tlsMimicEnabled = safeGetBoolean(p, KEY_TLS_MIMIC, true);
        ipv6BypassEnabled = safeGetBoolean(p, KEY_IPV6_BYPASS, false);
        dcRemapEnabled = safeGetBoolean(p, KEY_DC_REMAP, false);
        dcRemapLoaded = true;
        relayUrl = safeGetString(p, KEY_RELAY_URL, "");
        spamGuardEnabled = safeGetBoolean(p, KEY_SPAM_GUARD, true);
        notificationAdFilterEnabled = safeGetBoolean(p, KEY_COLEMAILER_NOTIF_FILTER, false);
        saveLeadsEnabled = safeGetBoolean(p, KEY_COLEMAILER_SAVE_LEADS, false);
        broadcasterEnabled = safeGetBoolean(p, KEY_COLEMAILER_BROADCASTER, false);
        autoSubEnabled = safeGetBoolean(p, KEY_COLEMAILER_AUTOSUB, false);
        defaultMuteMode = safeGetString(p, KEY_COLEMAILER_MUTE_MODE, "silent");
        helperBotToken = unsealBotSecret(safeGetString(p, KEY_COLEMAILER_BOT_TOKEN, ""));
        colemailerState = safeGetString(p, KEY_COLEMAILER_STATE, "");
        unlimitedMemoryConfigured = p.contains(KEY_UNLIMITED_MEMORY);
        unlimitedMemoryEnabled = safeGetBoolean(p, KEY_UNLIMITED_MEMORY, false);
        preV4UnlimitedOptIn = safeGetBoolean(p, KEY_PRE_V4_UNLIMITED_OPTIN, false);
        explicitUncappedLocalV5 = safeGetBoolean(p, KEY_EXPLICIT_UNCAPPED_LOCAL_V5, false);
        autoCompressStorageEnabled = safeGetBoolean(p, "auto_compress_storage_enabled", true);
        alwaysBackgroundEnabled = safeGetBoolean(p, KEY_ALWAYS_BACKGROUND, true);
        pinnedBackgroundNotificationEnabled = safeGetBoolean(p, KEY_PINNED_BG_NOTIFICATION, true);
        lastAutoUpdateCheckMs = safeGetLong(p, KEY_LAST_UPDATE_CHECK_MS, 0L);
        showMessageSecondsEnabled = safeGetBoolean(p, KEY_SHOW_MESSAGE_SECONDS, false);
        showMessageIdEnabled = safeGetBoolean(p, KEY_SHOW_MESSAGE_ID, true);
        defenderEnabled = safeGetBoolean(p, KEY_DEFENDER_ENABLED, true);
        defenderAutoCloseEnabled = safeGetBoolean(p, KEY_DEFENDER_AUTO_CLOSE, true);
        defenderBlockVoipP2pEnabled = safeGetBoolean(p, KEY_DEFENDER_BLOCK_VOIP_P2P, true);
        defenderBlockBotLocationEnabled = safeGetBoolean(p, KEY_DEFENDER_BLOCK_BOT_LOCATION, true);
        defenderStripTrackersEnabled = safeGetBoolean(p, KEY_DEFENDER_STRIP_TRACKERS, true);
        defenderWebViewHardeningEnabled = safeGetBoolean(p, KEY_DEFENDER_WEBVIEW_HARDENING, true);
        SharedPreferences tp = telemetryPrefs;
        defenderLastScanMs = Math.max(
                safeGetLong(p, KEY_DEFENDER_LAST_SCAN_MS, 0L),
                tp != null ? safeGetLong(tp, KEY_DEFENDER_LAST_SCAN_MS, 0L) : 0L);
        defenderFixedTotal = Math.max(
                safeGetInt(p, KEY_DEFENDER_FIXED_TOTAL, 0),
                tp != null ? safeGetInt(tp, KEY_DEFENDER_FIXED_TOTAL, 0) : 0);
        defenderTrackersStripped = Math.max(
                safeGetInt(p, KEY_DEFENDER_TRACKERS_STRIPPED, 0),
                tp != null ? safeGetInt(tp, KEY_DEFENDER_TRACKERS_STRIPPED, 0) : 0);
        defenderP2pBlocked = Math.max(
                safeGetInt(p, KEY_DEFENDER_P2P_BLOCKED, 0),
                tp != null ? safeGetInt(tp, KEY_DEFENDER_P2P_BLOCKED, 0) : 0);
        quickBarEnabled = safeGetBoolean(p, KEY_QUICK_BAR_ENABLED, true);
        quickBarItems = parseQuickBarItems(safeGetString(p, KEY_QUICK_BAR_ITEMS, DEFAULT_QUICK_BAR_ITEMS));
        fakeChatEnabled = safeGetBoolean(p, KEY_FAKE_CHAT_ENABLED, false);
        excludeStockTelegramFromVpn = safeGetBoolean(p, KEY_EXCLUDE_STOCK_TG_FROM_VPN, false);
        filterOtherTelegramAppsEnabled = safeGetBoolean(p, KEY_FILTER_OTHER_TG_APPS, false);
        pinnedEndpointsCache.clear();
        miniAppPipPosCache.clear();
        chatVideoWallpapersCache.clear();
        chatImageWallpapersCache.clear();
        keepDeletedMutedDmCache.clear();
        allowDeleteDialogCache.clear();
        try {
            java.util.Map<String, ?> all = p.getAll();
            if (all != null) {
                for (java.util.Map.Entry<String, ?> entry : all.entrySet()) {
                    String k = entry.getKey();
                    if (k != null && k.startsWith(KEY_KEEP_DELETED_MUTED_DM_PREFIX) && entry.getValue() instanceof Boolean) {
                        try {
                            long did = Long.parseLong(k.substring(KEY_KEEP_DELETED_MUTED_DM_PREFIX.length()));
                            if (did > 0L) {
                                keepDeletedMutedDmCache.put(did, (Boolean) entry.getValue());
                            }
                        } catch (NumberFormatException ignored) {}
                    } else if (k != null && k.startsWith(KEY_ALLOW_DELETE_DIALOG_PREFIX) && entry.getValue() instanceof Boolean) {
                        try {
                            long did = Long.parseLong(k.substring(KEY_ALLOW_DELETE_DIALOG_PREFIX.length()));
                            if (did != 0L) {
                                allowDeleteDialogCache.put(did, (Boolean) entry.getValue());
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void updateCachedKey(SharedPreferences p, String key) {
        switch (key) {
            case KEY_CLOAK_ENABLED: cloakEnabled = safeGetBoolean(p, KEY_CLOAK_ENABLED, true); break;
            case KEY_CLOAK_USER_EXPLICIT: cloakUserExplicit = safeGetBoolean(p, KEY_CLOAK_USER_EXPLICIT, false); break;
            case KEY_SPOOF_MODEL: spoofDeviceModel = ColgramCloak.canonicalizeModel(safeGetString(p, KEY_SPOOF_MODEL, DEFAULT_MODEL)); break;
            case KEY_SPOOF_SYSTEM_VERSION:
                spoofSystemVersion = ColgramSessionHygiene.normalizeAndroidSystemVersion(
                        safeGetString(p, KEY_SPOOF_SYSTEM_VERSION, DEFAULT_SYSTEM_VERSION));
                break;
            case KEY_SPOOF_LANG: spoofLang = safeGetString(p, KEY_SPOOF_LANG, DEFAULT_LANG); break;
            case KEY_CLOAK_INIT_BUMP: cloakInitVersionBump = safeGetInt(p, KEY_CLOAK_INIT_BUMP, 0); break;
            case KEY_ANTI_DELETE_ENABLED: antiDeleteEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_ENABLED, true); break;
            case KEY_EDIT_HISTORY_ENABLED: editHistoryEnabled = safeGetBoolean(p, KEY_EDIT_HISTORY_ENABLED, true); break;
            case KEY_ANTI_DELETE_HIGHLIGHT: antiDeleteHighlightEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_HIGHLIGHT, true); break;
            case KEY_ANTI_DELETE_WIPE: antiDeleteWipeEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_WIPE, false); break;
            case KEY_CHAT_WALLPAPER_ENABLED: chatWallpaperEnabled = safeGetBoolean(p, KEY_CHAT_WALLPAPER_ENABLED, true); break;
            case KEY_PRESERVE_MEDIA: preserveMediaEnabled = safeGetBoolean(p, KEY_PRESERVE_MEDIA, true); break;
            case KEY_ANTI_DELETE_MAX_MEDIA_MB:
                antiDeleteMaxMediaMb = clampAntiDeleteMaxMediaMb(safeGetInt(p, KEY_ANTI_DELETE_MAX_MEDIA_MB, DEFAULT_ANTI_DELETE_MAX_MEDIA_MB));
                break;
            case KEY_AUTO_PIN_NEVER_EXPIRE:
                autoPinNeverExpire = safeGetBoolean(p, KEY_AUTO_PIN_NEVER_EXPIRE, true);
                break;
            case KEY_ANTI_DELETE_GROUPS_CHANNELS_MEDIA:
                antiDeleteGroupsChannelsMediaEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_GROUPS_CHANNELS_MEDIA, false);
                break;
            case KEY_GHOST_READ: ghostReadEnabled = safeGetBoolean(p, KEY_GHOST_READ, false); break;
            case KEY_GHOST_AUTO_FLUSH_ON_DISABLE: ghostAutoFlushOnDisableEnabled = safeGetBoolean(p, KEY_GHOST_AUTO_FLUSH_ON_DISABLE, false); break;
            case KEY_GHOST_TYPING: ghostTypingEnabled = safeGetBoolean(p, KEY_GHOST_TYPING, false); break;
            case KEY_GHOST_ONLINE:
                ghostOnlineEnabled = safeGetBoolean(p, KEY_GHOST_ONLINE, false);
                if (ghostOnlineEnabled) alwaysOnlineEnabled = false;
                break;
            case KEY_ALWAYS_ONLINE:
                alwaysOnlineEnabled = !ghostOnlineEnabled && safeGetBoolean(p, KEY_ALWAYS_ONLINE, false);
                break;
            case KEY_PINNED_BG_NOTIFICATION:
                pinnedBackgroundNotificationEnabled = safeGetBoolean(p, KEY_PINNED_BG_NOTIFICATION, true);
                break;
            case KEY_OBSERVED_LAST_SEEN:
                observedLastSeenEnabled = safeGetBoolean(p, KEY_OBSERVED_LAST_SEEN, true);
                break;
            case KEY_CONTACT_SYNC_OPT_IN: contactSyncOptInEnabled = safeGetBoolean(p, KEY_CONTACT_SYNC_OPT_IN, false); break;
            case KEY_COLEMAILER_COMMANDS: colemailerCommandsEnabled = safeGetBoolean(p, KEY_COLEMAILER_COMMANDS, true); break;
            case KEY_DEFENDER_BG_HEAL: defenderBackgroundHealEnabled = safeGetBoolean(p, KEY_DEFENDER_BG_HEAL, true); break;
            case KEY_BYPASS_FLAG_SECURE: bypassFlagSecureEnabled = safeGetBoolean(p, KEY_BYPASS_FLAG_SECURE, true); break;
            case KEY_AUTO_HIDE_PHONE: autoHidePhoneEnabled = safeGetBoolean(p, KEY_AUTO_HIDE_PHONE, false); break;
            case KEY_SANDBOX_STORAGE_ENABLED: sandboxStorageEnabled = safeGetBoolean(p, KEY_SANDBOX_STORAGE_ENABLED, true); break;
            case KEY_CUSTOM_STORAGE_DIR: customStorageDir = safeGetString(p, KEY_CUSTOM_STORAGE_DIR, DEFAULT_STORAGE_FOLDER); break;
            case KEY_BUILTIN_PROXY_ENABLED: builtinProxyEnabled = safeGetBoolean(p, KEY_BUILTIN_PROXY_ENABLED, true); break;
            case KEY_DOH_ENABLED: dohEnabled = safeGetBoolean(p, KEY_DOH_ENABLED, true); break;
            case KEY_PROXY_BROWSER_ENABLED: proxyBrowserEnabled = safeGetBoolean(p, KEY_PROXY_BROWSER_ENABLED, true); break;
            case KEY_SYSTEM_DPI_VPN_ENABLED: systemDpiVpnEnabled = safeGetBoolean(p, KEY_SYSTEM_DPI_VPN_ENABLED, false); break;
            case KEY_NETPULSE_MOBILE_V2: netPulseMobileV2Enabled = safeGetBoolean(p, KEY_NETPULSE_MOBILE_V2, true); break;
            case KEY_CUSTOM_MASQUE_EDGE: customMasqueEdge = safeGetString(p, KEY_CUSTOM_MASQUE_EDGE, ""); break;
            case KEY_UPDATE_REPO: updateRepo = safeGetString(p, KEY_UPDATE_REPO, DEFAULT_UPDATE_REPO); break;
            case KEY_AUTO_UPDATE_ENABLED: autoUpdateEnabled = safeGetBoolean(p, KEY_AUTO_UPDATE_ENABLED, true); break;
            case KEY_CYBER_THEME_ENABLED: cyberThemeEnabled = safeGetBoolean(p, KEY_CYBER_THEME_ENABLED, false); break;
            case KEY_PENDING_UPSTREAM_TAG: pendingUpstreamTag = safeGetString(p, KEY_PENDING_UPSTREAM_TAG, null); break;
            case KEY_MINIAPP_PIP_ENABLED: miniAppPipEnabled = safeGetBoolean(p, KEY_MINIAPP_PIP_ENABLED, true); break;
            case KEY_MINIAPP_PIP_MAX: miniAppPipMaxWindows = safeGetInt(p, KEY_MINIAPP_PIP_MAX, 0); break;
            case KEY_AUTO_REPLY_ENABLED: autoReplyEnabled = safeGetBoolean(p, KEY_AUTO_REPLY_ENABLED, false); break;
            case KEY_AUTO_REPLY_TEXT: autoReplyText = safeGetString(p, KEY_AUTO_REPLY_TEXT, DEFAULT_AUTO_REPLY_TEXT); break;
            case KEY_AUTO_REPLY_GROUPS: autoReplyInGroups = safeGetBoolean(p, KEY_AUTO_REPLY_GROUPS, false); break;
            case KEY_AUTO_REPLY_COOLDOWN: autoReplyCooldownSec = safeGetInt(p, KEY_AUTO_REPLY_COOLDOWN, 300); break;
            case KEY_AUTO_REPLY_SCHEDULE: autoReplyScheduleEnabled = safeGetBoolean(p, KEY_AUTO_REPLY_SCHEDULE, false); break;
            case KEY_AUTO_REPLY_ONLY_AWAY: autoReplyOnlyWhenAway = safeGetBoolean(p, KEY_AUTO_REPLY_ONLY_AWAY, false); break;
            case KEY_AUTO_REPLY_START_MIN: autoReplyStartMin = safeGetInt(p, KEY_AUTO_REPLY_START_MIN, 22 * 60); break;
            case KEY_AUTO_REPLY_END_MIN: autoReplyEndMin = safeGetInt(p, KEY_AUTO_REPLY_END_MIN, 9 * 60); break;
            case KEY_AUTO_REPLY_AWAY_TEXT: autoReplyAwayText = safeGetString(p, KEY_AUTO_REPLY_AWAY_TEXT, DEFAULT_AUTO_REPLY_AWAY_TEXT); break;
            case KEY_AUTO_REPLY_AUDIENCE: autoReplyAudience = safeGetInt(p, KEY_AUTO_REPLY_AUDIENCE, ColgramAutoReplyPolicy.AUDIENCE_ALL); break;
            case KEY_AUTO_REPLY_BOTS: autoReplyToBots = safeGetBoolean(p, KEY_AUTO_REPLY_BOTS, false); break;
            case KEY_AUTO_REPLY_BLACKLIST: autoReplyBlacklist = safeGetString(p, KEY_AUTO_REPLY_BLACKLIST, ""); break;
            case KEY_LIVE_WALLPAPER_STYLE: liveWallpaperStyle = safeGetInt(p, KEY_LIVE_WALLPAPER_STYLE, ColgramLiveWallpaper.STYLE_AURORA); break;
            case KEY_KEYWORD_ALERTS: keywordAlertsEnabled = safeGetBoolean(p, KEY_KEYWORD_ALERTS, false); break;
            case KEY_KEYWORD_ALERTS_LIST:
                keywordAlertsList = safeGetString(p, KEY_KEYWORD_ALERTS_LIST, "");
                keywordAlertsTokens = parseKeywordAlertTokens(keywordAlertsList);
                break;
            case KEY_MESSAGE_LOGGER: messageLoggerEnabled = safeGetBoolean(p, KEY_MESSAGE_LOGGER, false); break;
            case KEY_WARP_ENABLED: warpEnabled = safeGetBoolean(p, KEY_WARP_ENABLED, false); break;
            case "bot_token_prefill": break;
            case KEY_AUTO_PROXY: autoProxyEnabled = safeGetBoolean(p, KEY_AUTO_PROXY, false); break;
            case KEY_STRICT_PROXY_SECURITY: strictProxySecurityEnabled = safeGetBoolean(p, KEY_STRICT_PROXY_SECURITY, true); break;
            case KEY_BROWSER_ROUTE: browserRouteMode = safeGetString(p, KEY_BROWSER_ROUTE, "LOCAL_DPI"); break;
            case KEY_BROWSER_ROUTE_SOCKS: browserRouteSocks = safeGetString(p, KEY_BROWSER_ROUTE_SOCKS, ""); break;
            case KEY_MAX_ANONYMITY: maxAnonymityEnabled = safeGetBoolean(p, KEY_MAX_ANONYMITY, false); break;
            case KEY_SAVE_ONETIME_MEDIA: saveOneTimeMediaEnabled = safeGetBoolean(p, KEY_SAVE_ONETIME_MEDIA, true); break;
            case KEY_HIDE_SCREENSHOT_NOTIFY: hideScreenshotNotifyEnabled = safeGetBoolean(p, KEY_HIDE_SCREENSHOT_NOTIFY, true); break;
            case KEY_STEALTH_STORIES: stealthStoriesEnabled = safeGetBoolean(p, KEY_STEALTH_STORIES, false); break;
            case KEY_FORWARD_NO_QUOTE: forwardNoQuoteEnabled = safeGetBoolean(p, KEY_FORWARD_NO_QUOTE, false); break;
            case KEY_HIDE_PHONE_LOCAL: hidePhoneLocalEnabled = safeGetBoolean(p, KEY_HIDE_PHONE_LOCAL, false); break;
            case KEY_ANTI_DELETE_SELF: antiDeleteSelfEnabled = safeGetBoolean(p, KEY_ANTI_DELETE_SELF, true); break;
            case KEY_CONFIRM_CALLS: confirmCallsEnabled = safeGetBoolean(p, KEY_CONFIRM_CALLS, false); break;
            case KEY_CONFIRM_STICKERS: confirmStickersEnabled = safeGetBoolean(p, KEY_CONFIRM_STICKERS, false); break;
            case KEY_CONFIRM_LINKS: confirmLinksEnabled = safeGetBoolean(p, KEY_CONFIRM_LINKS, false); break;
            case KEY_TLS_MIMIC: tlsMimicEnabled = safeGetBoolean(p, KEY_TLS_MIMIC, true); break;
            case KEY_IPV6_BYPASS: ipv6BypassEnabled = safeGetBoolean(p, KEY_IPV6_BYPASS, false); break;
            case KEY_DC_REMAP:
                dcRemapEnabled = safeGetBoolean(p, KEY_DC_REMAP, false);
                dcRemapLoaded = true;
                break;
            case KEY_EXCLUDE_STOCK_TG_FROM_VPN:
                excludeStockTelegramFromVpn = safeGetBoolean(p, KEY_EXCLUDE_STOCK_TG_FROM_VPN, false);
                break;
            case KEY_FILTER_OTHER_TG_APPS:
                filterOtherTelegramAppsEnabled = safeGetBoolean(p, KEY_FILTER_OTHER_TG_APPS, false);
                break;
            case KEY_RELAY_URL: relayUrl = safeGetString(p, KEY_RELAY_URL, ""); break;
            case KEY_SPAM_GUARD: spamGuardEnabled = safeGetBoolean(p, KEY_SPAM_GUARD, true); break;
            case KEY_COLEMAILER_NOTIF_FILTER: notificationAdFilterEnabled = safeGetBoolean(p, KEY_COLEMAILER_NOTIF_FILTER, false); break;
            case KEY_COLEMAILER_SAVE_LEADS: saveLeadsEnabled = safeGetBoolean(p, KEY_COLEMAILER_SAVE_LEADS, false); break;
            case KEY_COLEMAILER_BROADCASTER: broadcasterEnabled = safeGetBoolean(p, KEY_COLEMAILER_BROADCASTER, false); break;
            case KEY_COLEMAILER_AUTOSUB: autoSubEnabled = safeGetBoolean(p, KEY_COLEMAILER_AUTOSUB, false); break;
            case KEY_COLEMAILER_MUTE_MODE: defaultMuteMode = safeGetString(p, KEY_COLEMAILER_MUTE_MODE, "silent"); break;
            case KEY_COLEMAILER_BOT_TOKEN: helperBotToken = unsealBotSecret(safeGetString(p, KEY_COLEMAILER_BOT_TOKEN, "")); break;
            case KEY_COLEMAILER_STATE: colemailerState = safeGetString(p, KEY_COLEMAILER_STATE, ""); break;
            case KEY_UNLIMITED_MEMORY:
                unlimitedMemoryConfigured = p.contains(KEY_UNLIMITED_MEMORY);
                unlimitedMemoryEnabled = safeGetBoolean(p, KEY_UNLIMITED_MEMORY, false);
                break;
            case KEY_PRE_V4_UNLIMITED_OPTIN:
                preV4UnlimitedOptIn = safeGetBoolean(p, KEY_PRE_V4_UNLIMITED_OPTIN, false);
                break;
            case KEY_EXPLICIT_UNCAPPED_LOCAL_V5:
                explicitUncappedLocalV5 = safeGetBoolean(p, KEY_EXPLICIT_UNCAPPED_LOCAL_V5, false);
                break;
            case "auto_compress_storage_enabled":
                autoCompressStorageEnabled = safeGetBoolean(p, "auto_compress_storage_enabled", true);
                break;
            case KEY_ALWAYS_BACKGROUND: alwaysBackgroundEnabled = safeGetBoolean(p, KEY_ALWAYS_BACKGROUND, true); break;
            case KEY_LAST_UPDATE_CHECK_MS: lastAutoUpdateCheckMs = safeGetLong(p, KEY_LAST_UPDATE_CHECK_MS, 0L); break;
            case KEY_SHOW_MESSAGE_SECONDS: showMessageSecondsEnabled = safeGetBoolean(p, KEY_SHOW_MESSAGE_SECONDS, false); break;
            case KEY_SHOW_MESSAGE_ID: showMessageIdEnabled = safeGetBoolean(p, KEY_SHOW_MESSAGE_ID, true); break;
            case KEY_DEFENDER_ENABLED: defenderEnabled = safeGetBoolean(p, KEY_DEFENDER_ENABLED, true); break;
            case KEY_DEFENDER_AUTO_CLOSE: defenderAutoCloseEnabled = safeGetBoolean(p, KEY_DEFENDER_AUTO_CLOSE, true); break;
            case KEY_DEFENDER_BLOCK_VOIP_P2P: defenderBlockVoipP2pEnabled = safeGetBoolean(p, KEY_DEFENDER_BLOCK_VOIP_P2P, true); break;
            case KEY_DEFENDER_BLOCK_BOT_LOCATION: defenderBlockBotLocationEnabled = safeGetBoolean(p, KEY_DEFENDER_BLOCK_BOT_LOCATION, true); break;
            case KEY_DEFENDER_STRIP_TRACKERS: defenderStripTrackersEnabled = safeGetBoolean(p, KEY_DEFENDER_STRIP_TRACKERS, true); break;
            case KEY_DEFENDER_WEBVIEW_HARDENING: defenderWebViewHardeningEnabled = safeGetBoolean(p, KEY_DEFENDER_WEBVIEW_HARDENING, true); break;
            case KEY_DEFENDER_LAST_SCAN_MS: defenderLastScanMs = safeGetLong(p, KEY_DEFENDER_LAST_SCAN_MS, 0L); break;
            case KEY_DEFENDER_FIXED_TOTAL: defenderFixedTotal = safeGetInt(p, KEY_DEFENDER_FIXED_TOTAL, 0); break;
            case KEY_DEFENDER_TRACKERS_STRIPPED: defenderTrackersStripped = safeGetInt(p, KEY_DEFENDER_TRACKERS_STRIPPED, 0); break;
            case KEY_DEFENDER_P2P_BLOCKED: defenderP2pBlocked = safeGetInt(p, KEY_DEFENDER_P2P_BLOCKED, 0); break;
            case KEY_QUICK_BAR_ENABLED: quickBarEnabled = safeGetBoolean(p, KEY_QUICK_BAR_ENABLED, true); break;
            case KEY_QUICK_BAR_ITEMS:
                quickBarItems = parseQuickBarItems(safeGetString(p, KEY_QUICK_BAR_ITEMS, DEFAULT_QUICK_BAR_ITEMS));
                break;
            case KEY_FAKE_CHAT_ENABLED:
                fakeChatEnabled = safeGetBoolean(p, KEY_FAKE_CHAT_ENABLED, false);
                break;
            default:
                if (key.startsWith("pin_")) {
                    pinnedEndpointsCache.put(key.substring(4), safeGetString(p, key, ""));
                } else if (key.startsWith(KEY_MINIAPP_PIP_POS_PREFIX)) {
                    try {
                        int slot = Integer.parseInt(key.substring(KEY_MINIAPP_PIP_POS_PREFIX.length()));
                        String val = safeGetString(p, key, null);
                        miniAppPipPosCache.put(slot, val != null ? val : NULL_SENTINEL);
                    } catch (NumberFormatException ignored) {}
                } else if (key.startsWith("colgram_video_wp_")) {
                    try {
                        long dialogId = Long.parseLong(key.substring("colgram_video_wp_".length()));
                        chatVideoWallpapersCache.put(dialogId, safeGetString(p, key, ""));
                    } catch (NumberFormatException ignored) {}
                } else if (key.startsWith("colgram_img_wp_")) {
                    try {
                        long dialogId = Long.parseLong(key.substring("colgram_img_wp_".length()));
                        chatImageWallpapersCache.put(dialogId, safeGetString(p, key, ""));
                    } catch (NumberFormatException ignored) {}
                } else if (key.startsWith(KEY_KEEP_DELETED_MUTED_DM_PREFIX)) {
                    try {
                        long dialogId = Long.parseLong(key.substring(KEY_KEEP_DELETED_MUTED_DM_PREFIX.length()));
                        if (dialogId > 0L) {
                            keepDeletedMutedDmCache.put(dialogId, safeGetBoolean(p, key, true));
                        }
                    } catch (NumberFormatException ignored) {}
                } else if (key.startsWith(KEY_ALLOW_DELETE_DIALOG_PREFIX)) {
                    try {
                        long dialogId = Long.parseLong(key.substring(KEY_ALLOW_DELETE_DIALOG_PREFIX.length()));
                        if (dialogId != 0L) {
                            allowDeleteDialogCache.put(dialogId, safeGetBoolean(p, key, false));
                        }
                    } catch (NumberFormatException ignored) {}
                }
                break;
        }
    }

    // --- Cloaking ---
    public static int getCloakInitVersionBump() {
        return cloakInitVersionBump;
    }

    private static int nextCloakInitVersionBump() {
        int next = (cloakInitVersionBump + 1) % 90000;
        return next <= 0 ? 1 : next;
    }

    public static void bumpCloakInitVersion() {
        int next = nextCloakInitVersionBump();
        cloakInitVersionBump = next;
        if (prefs != null) {
            prefs.edit().putInt(KEY_CLOAK_INIT_BUMP, next).apply();
        }
    }

    public static boolean isCloakEnabled() {
        return cloakEnabled;
    }

    public static boolean isCloakUserExplicit() {
        return cloakUserExplicit;
    }

    public static void setCloakEnabled(boolean enabled) {
        boolean changed = cloakEnabled != enabled;
        cloakEnabled = enabled;
        cloakUserExplicit = true;
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit()
                    .putBoolean(KEY_CLOAK_ENABLED, enabled)
                    .putBoolean(KEY_CLOAK_USER_EXPLICIT, true);
            if (changed) {
                int next = nextCloakInitVersionBump();
                cloakInitVersionBump = next;
                ed.putInt(KEY_CLOAK_INIT_BUMP, next);
            }
            ed.apply();
        } else if (changed) {
            bumpCloakInitVersion();
        }
    }

    public static String getSpoofDeviceModel() {
        return spoofDeviceModel;
    }

    public static void setSpoofDeviceModel(String model) {
        if (model == null || model.trim().isEmpty()) return;
        String canonical = ColgramCloak.canonicalizeModel(model.trim());
        boolean changed = !canonical.equals(spoofDeviceModel);
        spoofDeviceModel = canonical;
        ColgramCloak.DeviceProfile preset = ColgramCloak.findPresetForModel(canonical);
        if (preset != null) {
            if (!preset.systemVersion.equals(spoofSystemVersion)) {
                changed = true;
            }
            spoofSystemVersion = preset.systemVersion;
        }
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit().putString(KEY_SPOOF_MODEL, canonical);
            if (preset != null) {
                ed.putString(KEY_SPOOF_SYSTEM_VERSION, preset.systemVersion);
            }
            if (changed) {
                int next = nextCloakInitVersionBump();
                cloakInitVersionBump = next;
                ed.putInt(KEY_CLOAK_INIT_BUMP, next);
            }
            ed.apply();
        } else if (changed) {
            bumpCloakInitVersion();
        }
    }

    public static String getSpoofSystemVersion() {
        return spoofSystemVersion;
    }

    public static void setSpoofSystemVersion(String version) {
        if (version == null || version.trim().isEmpty()) return;
        String normalized = ColgramSessionHygiene.normalizeAndroidSystemVersion(version.trim());
        boolean changed = !normalized.equals(spoofSystemVersion);
        spoofSystemVersion = normalized;
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit().putString(KEY_SPOOF_SYSTEM_VERSION, normalized);
            if (changed) {
                int next = nextCloakInitVersionBump();
                cloakInitVersionBump = next;
                ed.putInt(KEY_CLOAK_INIT_BUMP, next);
            }
            ed.apply();
        } else if (changed) {
            bumpCloakInitVersion();
        }
    }

    public static String getSpoofLang() {
        return spoofLang;
    }

    public static void setSpoofLang(String lang) {
        if (lang == null || lang.trim().isEmpty()) return;
        String trimmed = lang.trim();
        boolean changed = !trimmed.equals(spoofLang);
        spoofLang = trimmed;
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit().putString(KEY_SPOOF_LANG, trimmed);
            if (changed) {
                int next = nextCloakInitVersionBump();
                cloakInitVersionBump = next;
                ed.putInt(KEY_CLOAK_INIT_BUMP, next);
            }
            ed.apply();
        } else if (changed) {
            bumpCloakInitVersion();
        }
    }

    // --- Message Vault ---
    public static boolean isAntiDeleteEnabled() {
        return antiDeleteEnabled;
    }

    public static void setAntiDeleteEnabled(boolean enabled) {
        antiDeleteEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ANTI_DELETE_ENABLED, enabled).apply();
        }
    }

    public static boolean isKeepDeletedForMutedDm(long dialogId) {
        if (dialogId <= 0L) {
            return true;
        }
        Boolean cached = keepDeletedMutedDmCache.get(dialogId);
        if (cached != null) {
            return cached;
        }
        SharedPreferences p = prefs;
        if (p == null) {
            return true;
        }
        boolean val = safeGetBoolean(p, KEY_KEEP_DELETED_MUTED_DM_PREFIX + dialogId, true);
        keepDeletedMutedDmCache.put(dialogId, val);
        return val;
    }

    public static void setKeepDeletedForMutedDm(long dialogId, boolean keep) {
        if (dialogId <= 0L) {
            return;
        }
        keepDeletedMutedDmCache.put(dialogId, keep);
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_KEEP_DELETED_MUTED_DM_PREFIX + dialogId, keep).apply();
        }
    }

    /**
     * Per-dialog (DM / group / channel) anti-delete bypass toggle.
     * When {@code true}, deleted posts/messages in {@code dialogId} disappear completely
     * from UI and SQLite instead of being preserved with a deleted tombstone.
     */
    public static boolean isAllowDeleteForDialog(long dialogId) {
        if (dialogId == 0L) {
            return false;
        }
        Boolean cached = allowDeleteDialogCache.get(dialogId);
        if (cached != null) {
            return cached;
        }
        SharedPreferences p = prefs;
        if (p == null) {
            return false;
        }
        boolean val = safeGetBoolean(p, KEY_ALLOW_DELETE_DIALOG_PREFIX + dialogId, false);
        allowDeleteDialogCache.put(dialogId, val);
        return val;
    }

    public static void setAllowDeleteForDialog(long dialogId, boolean allow) {
        if (dialogId == 0L) {
            return;
        }
        allowDeleteDialogCache.put(dialogId, allow);
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ALLOW_DELETE_DIALOG_PREFIX + dialogId, allow).apply();
        }
    }

    public static boolean isEditHistoryEnabled() {
        return editHistoryEnabled;
    }

    public static void setEditHistoryEnabled(boolean enabled) {
        editHistoryEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_EDIT_HISTORY_ENABLED, enabled).apply();
        }
    }

    /**
     * Whether a retained (anti-deleted) message is tinted so it reads as "this was deleted
     * by the other side". Purely `contentDescription`-style metadata — it never changes
     * message state. On by default; turn off for a completely invisible interception.
     */
    public static boolean isAntiDeleteHighlightEnabled() {
        return antiDeleteHighlightEnabled;
    }

    public static void setAntiDeleteHighlightEnabled(boolean enabled) {
        antiDeleteHighlightEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ANTI_DELETE_HIGHLIGHT, enabled).apply();
        }
    }

    /**
     * Whether the tombstoned row is also blanked in SQLite.
     *
     * ON  — the message text is wiped locally but the row survives, so the message stays in
     *       place after a reload and still cannot be read (AyuGram-style tombstone).
     * OFF — the message is kept in full, text and all. This is the behaviour to use when
     *       what you actually want is a permanent local archive of everything the other
     *       side tried to retract.
     */
    public static boolean isAntiDeleteWipeEnabled() {
        return antiDeleteWipeEnabled;
    }

    public static void setAntiDeleteWipeEnabled(boolean enabled) {
        antiDeleteWipeEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ANTI_DELETE_WIPE, enabled).apply();
        }
    }

    public static boolean isChatWallpaperEnabled() {
        return chatWallpaperEnabled;
    }

    public static void setChatWallpaperEnabled(boolean enabled) {
        chatWallpaperEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_CHAT_WALLPAPER_ENABLED, enabled).apply();
        }
    }

    public static boolean isPreserveMediaEnabled() {
        return preserveMediaEnabled;
    }

    public static void setPreserveMediaEnabled(boolean enabled) {
        preserveMediaEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_PRESERVE_MEDIA, enabled).apply();
        }
    }

    private static int clampAntiDeleteMaxMediaMb(int mb) {
        if (mb <= 0) return 0;
        return Math.min(MAX_ANTI_DELETE_MAX_MEDIA_MB, mb);
    }

    /** Max size (MB) for Anti-Delete automatic media caching (default 50 MB; 0 = unlimited). */
    public static int getAntiDeleteMaxMediaMb() {
        return antiDeleteMaxMediaMb;
    }

    public static void setAntiDeleteMaxMediaMb(int mb) {
        int clamped = clampAntiDeleteMaxMediaMb(mb);
        antiDeleteMaxMediaMb = clamped;
        if (prefs != null) {
            prefs.edit().putInt(KEY_ANTI_DELETE_MAX_MEDIA_MB, clamped).apply();
        }
    }

    /** Convenience byte representation of {@link #getAntiDeleteMaxMediaMb()} (0 = unlimited). */
    public static long getAntiDeleteMaxMediaBytes() {
        int mb = antiDeleteMaxMediaMb;
        return mb <= 0 ? 0L : ((long) mb * 1024L * 1024L);
    }

    /**
     * When true (default), auto-pinned friend/PM Anti-Delete media never silently expires after 7d
     * or 256 MB (subject to low-disk StatFs safety floor). Promoted/deleted/replaced pins are always
     * permanent regardless of this setting.
     */
    public static boolean isAutoPinNeverExpire() {
        return autoPinNeverExpire;
    }

    public static void setAutoPinNeverExpire(boolean enabled) {
        autoPinNeverExpire = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_PIN_NEVER_EXPIRE, enabled).apply();
        }
    }

    /** Opt-in toggle (default false) extending Anti-Delete auto-media caching to groups & channels. */
    public static boolean isAntiDeleteGroupsChannelsMediaEnabled() {
        return antiDeleteGroupsChannelsMediaEnabled;
    }

    public static void setAntiDeleteGroupsChannelsMediaEnabled(boolean enabled) {
        antiDeleteGroupsChannelsMediaEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ANTI_DELETE_GROUPS_CHANNELS_MEDIA, enabled).apply();
        }
    }

    private static void logInitFailure(String message, Throwable err) {
        try {
            android.util.Log.e("ColgramConfig", message, err);
        } catch (Throwable ignored) {}
    }

    private static java.util.concurrent.ScheduledExecutorService getConfigPersistExecutor() {
        java.util.concurrent.ScheduledExecutorService ex = configPersistExecutor;
        if (ex == null || ex.isShutdown()) {
            synchronized (TELEMETRY_FLUSH_LOCK) {
                ex = configPersistExecutor;
                if (ex == null || ex.isShutdown()) {
                    java.util.concurrent.ScheduledThreadPoolExecutor ste =
                            new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                                Thread t = new Thread(() -> {
                                    try {
                                        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                    } catch (Throwable ignored) {}
                                    r.run();
                                }, "colgram-config-persist");
                                t.setDaemon(true);
                                return t;
                            });
                    ste.setKeepAliveTime(30L, java.util.concurrent.TimeUnit.SECONDS);
                    ste.allowCoreThreadTimeOut(true);
                    ste.setRemoveOnCancelPolicy(true);
                    ex = ste;
                    configPersistExecutor = ex;
                }
            }
        }
        return ex;
    }

    private static boolean isOnMainThreadSafe() {
        try {
            android.os.Looper main = android.os.Looper.getMainLooper();
            return main != null && main == android.os.Looper.myLooper();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void persistSync(SharedPreferences.Editor ed) {
        if (ed == null) return;
        // On Android UI thread, offload the synchronous fsync commit onto a dedicated idle-expiring
        // single-thread writer so rapid Ghost/Stealth toggles never jank/ANR frames while staying
        // immediately durable; on background threads & pure-JVM tests (Looper.getMainLooper()==null),
        // commit synchronously directly.
        final Runnable commitTask = () -> {
            try {
                ed.commit();
            } catch (Throwable ignored) {}
        };
        if (isOnMainThreadSafe()) {
            try {
                getConfigPersistExecutor().execute(commitTask);
                return;
            } catch (Throwable ignored) {
                try {
                    ed.apply();
                } catch (Throwable ignored2) {}
                return;
            }
        }
        commitTask.run();
    }

    // --- Ghost Mode & Presence ---
    public static boolean isGhostReadEnabled() {
        return ghostReadEnabled;
    }

    public static void setGhostReadEnabled(boolean enabled) {
        ghostReadEnabled = enabled;
        if (prefs != null) {
            persistSync(prefs.edit().putBoolean(KEY_GHOST_READ, enabled));
        }
    }

    public static boolean isGhostAutoFlushOnDisableEnabled() {
        return ghostAutoFlushOnDisableEnabled;
    }

    public static void setGhostAutoFlushOnDisableEnabled(boolean enabled) {
        ghostAutoFlushOnDisableEnabled = enabled;
        if (prefs != null) {
            persistSync(prefs.edit().putBoolean(KEY_GHOST_AUTO_FLUSH_ON_DISABLE, enabled));
        }
    }

    public static boolean isGhostTypingEnabled() {
        return ghostTypingEnabled;
    }

    public static void setGhostTypingEnabled(boolean enabled) {
        ghostTypingEnabled = enabled;
        if (prefs != null) {
            persistSync(prefs.edit().putBoolean(KEY_GHOST_TYPING, enabled));
        }
    }

    public static boolean isGhostOnlineEnabled() {
        return ghostOnlineEnabled;
    }

    public static void setGhostOnlineEnabled(boolean enabled) {
        ghostOnlineEnabled = enabled;
        if (enabled) {
            alwaysOnlineEnabled = false;
        }
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit().putBoolean(KEY_GHOST_ONLINE, enabled);
            if (enabled) {
                ed.putBoolean(KEY_ALWAYS_ONLINE, false);
            }
            persistSync(ed);
        }
    }

    public static boolean isAlwaysOnlineEnabled() {
        return alwaysOnlineEnabled && !ghostOnlineEnabled;
    }

    public static void setAlwaysOnlineEnabled(boolean enabled) {
        alwaysOnlineEnabled = enabled;
        if (enabled) {
            ghostOnlineEnabled = false;
        }
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit().putBoolean(KEY_ALWAYS_ONLINE, enabled);
            if (enabled) {
                ed.putBoolean(KEY_GHOST_ONLINE, false);
            }
            persistSync(ed);
        }
    }

    public static boolean isContactSyncOptInEnabled() {
        return contactSyncOptInEnabled;
    }

    public static void setContactSyncOptInEnabled(boolean enabled) {
        contactSyncOptInEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_CONTACT_SYNC_OPT_IN, enabled).apply();
        }
    }

    public static boolean isColemailerCommandsEnabled() {
        return colemailerCommandsEnabled;
    }

    public static void setColemailerCommandsEnabled(boolean enabled) {
        colemailerCommandsEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_COLEMAILER_COMMANDS, enabled).apply();
        }
    }

    public static boolean isDefenderBackgroundHealEnabled() {
        return defenderBackgroundHealEnabled;
    }

    public static void setDefenderBackgroundHealEnabled(boolean enabled) {
        defenderBackgroundHealEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_BG_HEAL, enabled).apply();
        }
    }

    public static boolean isBypassFlagSecureEnabled() {
        return bypassFlagSecureEnabled;
    }

    public static void setBypassFlagSecureEnabled(boolean enabled) {
        bypassFlagSecureEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_BYPASS_FLAG_SECURE, enabled).apply();
        }
    }

    // --- Privacy on login ---

    /**
     * Whether the account's phone number is forced to "Nobody" the first time the account
     * syncs after sign-in.
     *
     * Telegram's stock default is "visible to everybody". For an account signed in with a
     * phone number that means the number is enumerable by anyone who has it. The request
     * is issued once per account by the patched MessagesController, driven by
     * ColgramHookHandler.shouldAutoHidePhoneNumber(), which persists a per-account latch
     * so it never re-sends. Turning this off leaves the number exactly as Telegram left it.
     */
    public static boolean isAutoHidePhoneEnabled() {
        return autoHidePhoneEnabled;
    }

    public static void setAutoHidePhoneEnabled(boolean enabled) {
        autoHidePhoneEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_HIDE_PHONE, enabled).apply();
        }
    }

    // --- Storage Sandbox ---
    public static boolean isSandboxStorageEnabled() {
        return sandboxStorageEnabled;
    }

    public static void setSandboxStorageEnabled(boolean enabled) {
        sandboxStorageEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SANDBOX_STORAGE_ENABLED, enabled).apply();
        }
    }

    public static String getCustomStorageDir() {
        return customStorageDir;
    }

    // --- Network & Proxies ---
    /** Mandatory local base; availability is reported separately from Telegram connectivity. */
    private static final String KEY_DPI_BYPASS_ENABLED = "dpi_bypass_enabled";

    public static boolean isDpiBypassEnabled() {
        return true; // The local base is mandatory; old persisted false values do not disable it.
    }

    public static void setDpiBypassEnabled(boolean enabled) {
        if (prefs != null) prefs.edit().putBoolean(KEY_DPI_BYPASS_ENABLED, true).apply();
    }

    public static boolean isBuiltinProxyEnabled() {
        return builtinProxyEnabled;
    }

    public static void setBuiltinProxyEnabled(boolean enabled) {
        builtinProxyEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_BUILTIN_PROXY_ENABLED, enabled).apply();
        }
    }

    public static boolean isDohEnabled() {
        return dohEnabled;
    }

    public static void setDohEnabled(boolean enabled) {
        dohEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DOH_ENABLED, enabled).apply();
        }
    }

    public static boolean isProxyBrowserEnabled() {
        return proxyBrowserEnabled;
    }

    public static void setProxyBrowserEnabled(boolean enabled) {
        proxyBrowserEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_PROXY_BROWSER_ENABLED, enabled).apply();
        }
    }

    public static boolean isSystemDpiVpnEnabled() {
        return systemDpiVpnEnabled;
    }

    public static void setSystemDpiVpnEnabled(boolean enabled) {
        systemDpiVpnEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SYSTEM_DPI_VPN_ENABLED, enabled).apply();
        }
    }

    public static boolean isNetPulseMobileV2Enabled() {
        return netPulseMobileV2Enabled;
    }

    public static void setNetPulseMobileV2Enabled(boolean enabled) {
        netPulseMobileV2Enabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_NETPULSE_MOBILE_V2, enabled).apply();
        }
    }

    public static String getCustomMasqueEdge() {
        String edge = customMasqueEdge;
        return edge == null ? "" : edge;
    }

    public static void setCustomMasqueEdge(String hostPort) {
        String clean = hostPort == null ? "" : hostPort.trim();
        customMasqueEdge = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_CUSTOM_MASQUE_EDGE, clean).apply();
        }
    }

    public static String getUpdateRepo() {
        return updateRepo;
    }

    private static final java.util.regex.Pattern VALID_UPDATE_REPO_RE =
            java.util.regex.Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,38}/[A-Za-z0-9][A-Za-z0-9._-]{0,99}$");

    public static boolean isValidUpdateRepo(String repo) {
        if (repo == null) return false;
        String clean = repo.trim();
        if (clean.isEmpty() || clean.contains("..")) return false;
        return VALID_UPDATE_REPO_RE.matcher(clean).matches();
    }

    public static void setUpdateRepo(String repo) {
        String clean = repo != null ? repo.trim() : "";
        if (clean.isEmpty()) {
            updateRepo = DEFAULT_UPDATE_REPO;
            if (prefs != null) {
                prefs.edit().remove(KEY_UPDATE_REPO).apply();
            }
            return;
        }
        if (!isValidUpdateRepo(clean)) {
            try {
                android.util.Log.w("ColgramConfig", "Rejected invalid OTA update repo format");
            } catch (Throwable ignored) {}
            return;
        }
        updateRepo = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_UPDATE_REPO, clean).apply();
        }
    }

    public static boolean isAutoUpdateEnabled() {
        return autoUpdateEnabled;
    }

    public static void setAutoUpdateEnabled(boolean enabled) {
        autoUpdateEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_UPDATE_ENABLED, enabled).apply();
        }
    }

    /**
     * Whether to force Colgram's red/near-black palette over the user's own theme.
     *
     * Defaults to FALSE. It used to default to true, and came up true whenever prefs had
     * not finished initialising, which meant a stock dark install (Night / Dark Blue) had
     * its backgrounds rewritten to 0xff0e0f12 and its action bar to 0xff16181e while the
     * icon and text keys were NOT covered by the same override list. Those fell through to
     * the user's palette, which for a partial dark theme resolves to 0 - so backgrounds,
     * icons and labels all rendered as the same near-black rectangle. That was the
     * "everything merges" report.
     *
     * A cosmetic override must be opted into, so an unreadable UI can never be the default
     * state of a fresh install.
     */
    public static boolean isCyberThemeEnabled() {
        return cyberThemeEnabled;
    }

    public static void setCyberThemeEnabled(boolean enabled) {
        cyberThemeEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_CYBER_THEME_ENABLED, enabled).apply();
        }
    }

    // --- Version switching ---

    /**
     * The upstream DrKLO/Telegram tag the user picked in the version switcher.
     *
     * Switching Telegram versions cannot happen on-device — it requires re-cloning the
     * tag, re-applying every patch and rebuilding. We persist the choice so the CI
     * pipeline (or a local build) can consume it, and the UI sends the user to the run
     * that performs the rebuild.
     */
    public static String getPendingUpstreamTag() {
        return pendingUpstreamTag;
    }

    public static void setPendingUpstreamTag(String tag) {
        pendingUpstreamTag = tag;
        if (prefs != null) {
            prefs.edit().putString(KEY_PENDING_UPSTREAM_TAG, tag).apply();
        }
    }

    public static void clearPendingUpstreamTag() {
        if (prefs != null) {
            pendingUpstreamTag = null;
            prefs.edit().remove(KEY_PENDING_UPSTREAM_TAG).apply();
        }
    }

    // --- Mini-app floating windows ---

    /**
     * Whether a mini-app can be pinned into an Android picture-in-picture floating
     * window. Enabled by default; the UI reads this before offering the action.
     */
    public static boolean isMiniAppPipEnabled() {
        return miniAppPipEnabled;
    }

    public static void setMiniAppPipEnabled(boolean enabled) {
        miniAppPipEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_MINIAPP_PIP_ENABLED, enabled).apply();
        }
    }

    /**
     * How many mini-apps may float at the same time.
     *
     * Android's own PiP mode allows exactly one window per task, so simultaneous windows
     * are only possible through the draw-over-other-apps path
     * (WindowManager TYPE_APPLICATION_OVERLAY), where each window is an independent
     * addView. Telegram's PipVideoOverlay already uses exactly that mechanism.
     *
     * 0 means unlimited. The cap exists only so a runaway loop cannot stack windows
     * forever; the UI surfaces the real count.
     */
    public static int getMiniAppPipMaxWindows() {
        return miniAppPipMaxWindows;
    }

    public static void setMiniAppPipMaxWindows(int max) {
        miniAppPipMaxWindows = max;
        if (prefs != null) {
            prefs.edit().putInt(KEY_MINIAPP_PIP_MAX, max).apply();
        }
    }

    /**
     * Remembered on-screen position of the nth floating mini-app window, as "x,y".
     * Windows are draggable, so there is no sensible default beyond a cascade.
     */
    public static String getMiniAppPipPosition(int slot) {
        SharedPreferences p = prefs;
        if (p == null) return null;
        String cached = miniAppPipPosCache.get(slot);
        if (cached != null) {
            return cached == NULL_SENTINEL ? null : cached;
        }
        String val = safeGetString(p, KEY_MINIAPP_PIP_POS_PREFIX + slot, null);
        miniAppPipPosCache.put(slot, val != null ? val : NULL_SENTINEL);
        return val;
    }

    public static void setMiniAppPipPosition(int slot, int x, int y) {
        String val = x + "," + y;
        miniAppPipPosCache.put(slot, val);
        if (prefs != null) {
            prefs.edit().putString(KEY_MINIAPP_PIP_POS_PREFIX + slot, val).apply();
        }
    }

    // --- Auto-reply (Business Responder) ---
    private static final String KEY_AUTO_REPLY_ENABLED = "auto_reply_enabled";
    private static final String KEY_AUTO_REPLY_TEXT = "auto_reply_text";
    private static final String KEY_AUTO_REPLY_GROUPS = "auto_reply_groups";
    private static final String KEY_AUTO_REPLY_COOLDOWN = "auto_reply_cooldown_sec";
    private static final String KEY_AUTO_REPLY_SCHEDULE = "auto_reply_schedule_enabled";
    private static final String KEY_AUTO_REPLY_ONLY_AWAY = "auto_reply_only_when_away";
    private static final String KEY_AUTO_REPLY_START_MIN = "auto_reply_start_min";
    private static final String KEY_AUTO_REPLY_END_MIN = "auto_reply_end_min";
    private static final String KEY_AUTO_REPLY_AWAY_TEXT = "auto_reply_away_text";
    private static final String KEY_AUTO_REPLY_AUDIENCE = "auto_reply_audience";
    private static final String KEY_AUTO_REPLY_BOTS = "auto_reply_to_bots";
    private static final String KEY_AUTO_REPLY_BLACKLIST = "auto_reply_blacklist_csv";
    private static final String KEY_LIVE_WALLPAPER_STYLE = "live_wallpaper_style";

    public static boolean isAutoReplyEnabled() {
        return autoReplyEnabled;
    }

    public static void setAutoReplyEnabled(boolean enabled) {
        autoReplyEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_REPLY_ENABLED, enabled).apply();
        }
    }

    public static String getAutoReplyText() {
        return autoReplyText;
    }

    public static void setAutoReplyText(String text) {
        autoReplyText = text != null ? text : DEFAULT_AUTO_REPLY_TEXT;
        if (prefs != null) {
            prefs.edit().putString(KEY_AUTO_REPLY_TEXT, text).apply();
        }
    }

    /** When off, the reply only answers private chats; groups stay quiet. */
    public static boolean isAutoReplyInGroups() {
        return autoReplyInGroups;
    }

    public static void setAutoReplyInGroups(boolean enabled) {
        autoReplyInGroups = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_REPLY_GROUPS, enabled).apply();
        }
    }

    /** Minimum seconds between two replies to the same dialog; 0 answers every message. */
    public static int getAutoReplyCooldownSec() {
        return autoReplyCooldownSec;
    }

    public static void setAutoReplyCooldownSec(int seconds) {
        autoReplyCooldownSec = seconds;
        if (prefs != null) {
            prefs.edit().putInt(KEY_AUTO_REPLY_COOLDOWN, seconds).apply();
        }
    }

    public static boolean isAutoReplyScheduleEnabled() {
        return autoReplyScheduleEnabled;
    }

    public static void setAutoReplyScheduleEnabled(boolean enabled) {
        autoReplyScheduleEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_REPLY_SCHEDULE, enabled).apply();
        }
    }

    public static boolean isAutoReplyOnlyWhenAway() {
        return autoReplyOnlyWhenAway;
    }

    public static void setAutoReplyOnlyWhenAway(boolean enabled) {
        autoReplyOnlyWhenAway = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_REPLY_ONLY_AWAY, enabled).apply();
        }
    }

    public static int getAutoReplyStartMin() {
        return autoReplyStartMin;
    }

    public static void setAutoReplyStartMin(int minutes) {
        autoReplyStartMin = minutes;
        if (prefs != null) {
            prefs.edit().putInt(KEY_AUTO_REPLY_START_MIN, minutes).apply();
        }
    }

    public static int getAutoReplyEndMin() {
        return autoReplyEndMin;
    }

    public static void setAutoReplyEndMin(int minutes) {
        autoReplyEndMin = minutes;
        if (prefs != null) {
            prefs.edit().putInt(KEY_AUTO_REPLY_END_MIN, minutes).apply();
        }
    }

    public static String getAutoReplyAwayText() {
        return autoReplyAwayText;
    }

    public static void setAutoReplyAwayText(String text) {
        autoReplyAwayText = text != null ? text : DEFAULT_AUTO_REPLY_AWAY_TEXT;
        if (prefs != null) {
            prefs.edit().putString(KEY_AUTO_REPLY_AWAY_TEXT, text).apply();
        }
    }

    public static int getAutoReplyAudience() {
        return autoReplyAudience;
    }

    public static void setAutoReplyAudience(int mode) {
        autoReplyAudience = mode;
        if (prefs != null) {
            prefs.edit().putInt(KEY_AUTO_REPLY_AUDIENCE, mode).apply();
        }
    }

    public static boolean isAutoReplyToBots() {
        return autoReplyToBots;
    }

    public static void setAutoReplyToBots(boolean enabled) {
        autoReplyToBots = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_REPLY_BOTS, enabled).apply();
        }
    }

    public static String getAutoReplyBlacklist() {
        return autoReplyBlacklist;
    }

    public static void setAutoReplyBlacklist(String csv) {
        String clean = csv == null ? "" : csv;
        autoReplyBlacklist = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_AUTO_REPLY_BLACKLIST, clean).apply();
        }
    }

    private static final String KEY_LIVE_WALLPAPER_WAVES_MIGRATED = "live_wallpaper_waves_v2";

    public static int getLiveWallpaperStyle() {
        return liveWallpaperStyle;
    }

    public static void setLiveWallpaperStyle(int style) {
        int clamped = Math.max(0, Math.min(4, style));
        liveWallpaperStyle = clamped;
        if (prefs != null) {
            prefs.edit()
                    .putInt(KEY_LIVE_WALLPAPER_STYLE, clamped)
                    .putBoolean(KEY_LIVE_WALLPAPER_WAVES_MIGRATED, true)
                    .apply();
        }
    }

    // --- Keyword alerts (built-in, was plugins/keyword_alerts.py) ---

    public static boolean isKeywordAlertsEnabled() {
        return keywordAlertsEnabled;
    }

    public static void setKeywordAlertsEnabled(boolean enabled) {
        keywordAlertsEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_KEYWORD_ALERTS, enabled).apply();
        }
    }

    /** Comma-separated keyword list; matching is case-insensitive substring. */
    public static String getKeywordAlertsList() {
        return keywordAlertsList;
    }

    public static void setKeywordAlertsList(String keywords) {
        String clean = keywords == null ? "" : keywords;
        keywordAlertsList = clean;
        keywordAlertsTokens = parseKeywordAlertTokens(clean);
        if (prefs != null) {
            prefs.edit().putString(KEY_KEYWORD_ALERTS_LIST, clean).apply();
        }
    }

    private static String[] parseKeywordAlertTokens(String raw) {
        if (raw == null || raw.isEmpty()) return new String[0];
        java.util.ArrayList<String> out = null;
        int len = raw.length();
        int start = 0;
        while (start <= len) {
            int comma = raw.indexOf(',', start);
            int end = comma < 0 ? len : comma;
            String tok = raw.substring(start, end).trim().toLowerCase(java.util.Locale.ROOT);
            if (!tok.isEmpty()) {
                if (out == null) out = new java.util.ArrayList<>(4);
                out.add(tok);
            }
            if (comma < 0) break;
            start = comma + 1;
        }
        return out == null ? new String[0] : out.toArray(new String[0]);
    }

    /** True when any comma-separated keyword occurs in the text (zero-alloc, zero-regex scan). */
    public static boolean keywordAlertMatches(String text) {
        String[] tokens = keywordAlertsTokens;
        if (tokens == null || tokens.length == 0 || text == null || text.isEmpty()) return false;
        int textLen = text.length();
        for (int t = 0; t < tokens.length; t++) {
            String needle = tokens[t];
            int nLen = needle.length();
            if (nLen == 0 || nLen > textLen) continue;
            if (containsLowerNeedle(text, textLen, needle, nLen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsLowerNeedle(String haystack, int hLen, String lowerNeedle, int nLen) {
        char first = lowerNeedle.charAt(0);
        int limit = hLen - nLen;
        for (int i = 0; i <= limit; i++) {
            if (Character.toLowerCase(haystack.charAt(i)) != first) continue;
            int j = 1;
            while (j < nLen && Character.toLowerCase(haystack.charAt(i + j)) == lowerNeedle.charAt(j)) {
                j++;
            }
            if (j == nLen) return true;
        }
        return false;
    }

    // --- Message logger (built-in, was plugins/message_logger.py) ---

    public static boolean isMessageLoggerEnabled() {
        return messageLoggerEnabled;
    }

    public static void setMessageLoggerEnabled(boolean enabled) {
        messageLoggerEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_MESSAGE_LOGGER, enabled).apply();
        }
    }

    // --- Bot token prefill ---
    // Pre-filled in the bot login dialog so the token does not have to be re-typed after
    // reinstall or data clear. Typed-in tokens still override it per account, and clearing
    // app data restores exactly this default. Keep in mind a token shipped in an APK is
    // readable by anyone who unpacks it - rotate it in @BotFather if the APK ever leaves
    // this machine.
    public static final String DEFAULT_BOT_TOKEN =
            "";

    // --- WARP toggle state -------------------------------------------------------
    // The switch reflects the USER'S CHOICE, not the live tunnel state: the tunnel comes
    // up asynchronously, and binding the row to isUp() made the toggle flip itself back
    // to grey until the screen was reopened.
    private static final String KEY_WARP_ENABLED = "warp_enabled";

    private static java.io.File resolveMarkerDir(Context ctx) {
        if (ctx != null) {
            try {
                if (!ColgramBootJobService.isUserUnlocked(ctx)) {
                    return null;
                }
            } catch (Throwable ignored) {}
            java.io.File dir = null;
            try {
                if (android.os.Build.VERSION.SDK_INT >= 21) {
                    dir = ctx.getNoBackupFilesDir();
                }
            } catch (Throwable ignored) {}
            if (dir == null) {
                try {
                    dir = ctx.getFilesDir();
                } catch (Throwable ignored) {}
            }
            if (dir != null) {
                markerDirRef = dir;
                return dir;
            }
            return null;
        }
        return markerDirRef;
    }

    private static void syncWarpDesiredMarker(Context ctx) {
        synchronized (WARP_DESIRED_MARKER_LOCK) {
            try {
                java.io.File dir = resolveMarkerDir(ctx != null ? ctx : appContextRef);
                if (dir == null) return;
                boolean desired = warpEnabled;
                java.io.File marker = new java.io.File(dir, WARP_DESIRED_MARKER_FILE);
                if (desired) {
                    if (!dir.exists()) {
                        dir.mkdirs();
                    }
                    if (!marker.exists()) {
                        marker.createNewFile();
                    }
                } else if (marker.exists()) {
                    marker.delete();
                }
            } catch (Throwable ignored) {}
        }
    }

    /** Zero-cache cross-process read of desired WARP state (falls back to cached pref if storage unavailable). */
    public static boolean isWarpDesiredCrossProcess(Context context) {
        synchronized (WARP_DESIRED_MARKER_LOCK) {
            try {
                java.io.File dir = resolveMarkerDir(context);
                if (dir != null) {
                    return new java.io.File(dir, WARP_DESIRED_MARKER_FILE).exists();
                }
            } catch (Throwable ignored) {}
            return isWarpEnabled();
        }
    }

    public static boolean isWarpEnabled() {
        return warpEnabled;
    }

    public static void setWarpEnabled(boolean enabled) {
        setWarpEnabled(appContextRef, enabled);
    }

    public static void setWarpEnabled(Context ctx, boolean enabled) {
        Context targetCtx = ctx;
        if (targetCtx != null) {
            try {
                Context app = targetCtx.getApplicationContext();
                if (app != null) targetCtx = app;
            } catch (Throwable ignored) {}
        }
        synchronized (WARP_DESIRED_MARKER_LOCK) {
            warpEnabled = enabled;
            SharedPreferences sp = prefs;
            if (sp == null && targetCtx != null) {
                try {
                    sp = targetCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                } catch (Throwable ignored) {}
            }
            if (sp != null) {
                sp.edit().putBoolean(KEY_WARP_ENABLED, enabled).apply();
            }
            syncWarpDesiredMarker(targetCtx);
        }
    }

    public static String getBotTokenPrefill() {
        return botTokenPrefill;
    }

    public static void setBotTokenPrefill(String token) {
        String clean = token == null ? "" : token.trim();
        botTokenPrefill = clean;
        if (prefs != null) {
            // Never persist raw bot token duplicate in colgram_secure_config.xml.
            prefs.edit().remove("bot_token_prefill").apply();
        }
    }

    // --- Unlimited memory ---
    private static final String KEY_UNLIMITED_MEMORY = "unlimited_memory_enabled";
    private static final String KEY_PRE_V4_UNLIMITED_OPTIN = "colgram_pre_v4_unlimited_optin";
    private static final String KEY_SINGULAR_STORAGE_V5_MIGRATED = "colgram_singular_storage_v5_migrated";
    private static final String KEY_EXPLICIT_UNCAPPED_LOCAL_V5 = "colgram_explicit_uncapped_local_v5";

    // --- Built-in spam guard & Colemailer suite ---
    private static final String KEY_SPAM_GUARD = "spam_guard_enabled";
    private static final String KEY_COLEMAILER_NOTIF_FILTER = "colemailer_notif_filter_enabled";
    private static final String KEY_COLEMAILER_SAVE_LEADS = "colemailer_save_leads_enabled";
    private static final String KEY_COLEMAILER_BROADCASTER = "colemailer_broadcaster_enabled";
    private static final String KEY_COLEMAILER_AUTOSUB = "colemailer_autosub_enabled";
    private static final String KEY_COLEMAILER_MUTE_MODE = "colemailer_mute_mode";
    private static final String KEY_COLEMAILER_BOT_TOKEN = "colemailer_bot_token";
    private static final String KEY_COLEMAILER_STATE = "colemailer_state_v1";

    // --- Fetch relay ---
    private static final String KEY_RELAY_URL = "relay_url";

    // --- Built-in features that used to be Python plugins ---
    private static final String KEY_KEYWORD_ALERTS = "keyword_alerts_enabled";
    private static final String KEY_KEYWORD_ALERTS_LIST = "keyword_alerts_list";
    private static final String KEY_MESSAGE_LOGGER = "message_logger_enabled";

    // --- Auto proxy & strict proxy security ---
    private static final String KEY_AUTO_PROXY = "auto_proxy_enabled";
    private static final String KEY_IPV6_BYPASS = "ipv6_bypass_enabled";
    private static final String KEY_DC_REMAP = "dc_remap_enabled";
    private static final String KEY_TLS_MIMIC = "tls_mimic_enabled";
    private static final String KEY_STRICT_PROXY_SECURITY = "strict_proxy_security_enabled";
    private static final String KEY_BROWSER_ROUTE = "browser_route_mode";
    private static final String KEY_BROWSER_ROUTE_SOCKS = "browser_route_socks";

    // --- Max anonymity & AyuGram+ privacy controls ---
    private static final String KEY_MAX_ANONYMITY = "max_anonymity_enabled";
    private static final String KEY_SAVE_ONETIME_MEDIA = "save_onetime_media_enabled";
    private static final String KEY_HIDE_SCREENSHOT_NOTIFY = "hide_screenshot_notify_enabled";
    private static final String KEY_STEALTH_STORIES = "stealth_stories_enabled";
    private static final String KEY_FORWARD_NO_QUOTE = "forward_no_quote_enabled";
    private static final String KEY_HIDE_PHONE_LOCAL = "hide_phone_local_enabled";
    private static final String KEY_ANTI_DELETE_SELF = "anti_delete_self_enabled";
    private static final String KEY_CONFIRM_CALLS = "confirm_calls_enabled";
    private static final String KEY_CONFIRM_STICKERS = "confirm_stickers_enabled";
    private static final String KEY_CONFIRM_LINKS = "confirm_links_enabled";

    /**
     * Whether Colgram may switch to a third-party public proxy when direct local bypass is cut.
     *
     * Off by default: the local DPI bypass stays strictly on the user's own internet without
     * routing traffic through third-party proxies unless explicitly opted into.
     */
    public static boolean isAutoProxyEnabled() {
        return autoProxyEnabled;
    }

    public static void setAutoProxyEnabled(boolean enabled) {
        autoProxyEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_AUTO_PROXY, enabled).apply();
        }
    }

    /** Enforce DoH-first resolution, remote SOCKS5 DNS, no plaintext HTTP over third-party proxies, and no WebRTC P2P IP leaks. */
    public static boolean isStrictProxySecurityEnabled() {
        return strictProxySecurityEnabled;
    }

    public static void setStrictProxySecurityEnabled(boolean enabled) {
        strictProxySecurityEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_STRICT_PROXY_SECURITY, enabled).apply();
        }
    }

    public static String getBrowserRouteMode() {
        return browserRouteMode;
    }

    public static void setBrowserRouteMode(String mode) {
        String clean = mode == null || mode.trim().isEmpty() ? "LOCAL_DPI" : mode.trim();
        browserRouteMode = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_BROWSER_ROUTE, clean).apply();
        }
    }

    public static String getBrowserRouteSocks() {
        return browserRouteSocks;
    }

    public static void setBrowserRouteSocks(String socksIdentity) {
        String clean = socksIdentity == null ? "" : socksIdentity.trim();
        browserRouteSocks = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_BROWSER_ROUTE_SOCKS, clean).apply();
        }
    }

    public static boolean isMaxAnonymityEnabled() {
        return maxAnonymityEnabled;
    }

    /** Apply or clear the one-tap maximum anonymity preset across ghost mode, stealth, cloaking, and proxy hardening. */
    public static void setMaxAnonymityEnabled(boolean enabled) {
        boolean prevMaxAnon = maxAnonymityEnabled;
        maxAnonymityEnabled = enabled;
        if (enabled) {
            boolean prevRead = ghostReadEnabled;
            boolean prevTyping = ghostTypingEnabled;
            boolean prevOnline = ghostOnlineEnabled;
            boolean prevStealth = stealthStoriesEnabled;
            boolean prevAlwaysOnline = alwaysOnlineEnabled;
            boolean prevBypassFlagSecure = bypassFlagSecureEnabled;
            boolean prevHideScreenshotNotify = hideScreenshotNotifyEnabled;
            boolean prevCloak = cloakEnabled;
            boolean prevAutoHidePhone = autoHidePhoneEnabled;
            boolean prevHidePhoneLocal = hidePhoneLocalEnabled;
            boolean prevStrictProxy = strictProxySecurityEnabled;
            boolean prevDoh = dohEnabled;
            boolean prevAutoProxy = autoProxyEnabled;
            boolean prevForwardNoQuote = forwardNoQuoteEnabled;
            boolean prevConfirmCalls = confirmCallsEnabled;
            boolean prevConfirmLinks = confirmLinksEnabled;
            boolean cloakChanged = !cloakEnabled;
            if (!prevMaxAnon) {
                maxAnonPrevSavedMem = true;
                maxAnonPrevGhostReadMem = prevRead;
                maxAnonPrevGhostTypingMem = prevTyping;
                maxAnonPrevGhostOnlineMem = prevOnline;
                maxAnonPrevAlwaysOnlineMem = prevAlwaysOnline;
                maxAnonPrevStealthStoriesMem = prevStealth;
                maxAnonPrevBypassFlagSecureMem = prevBypassFlagSecure;
                maxAnonPrevHideScreenshotNotifyMem = prevHideScreenshotNotify;
                maxAnonPrevCloakEnabledMem = prevCloak;
                maxAnonPrevAutoHidePhoneMem = prevAutoHidePhone;
                maxAnonPrevHidePhoneLocalMem = prevHidePhoneLocal;
                maxAnonPrevStrictProxySecurityMem = prevStrictProxy;
                maxAnonPrevDohEnabledMem = prevDoh;
                maxAnonPrevAutoProxyMem = prevAutoProxy;
                maxAnonPrevForwardNoQuoteMem = prevForwardNoQuote;
                maxAnonPrevConfirmCallsMem = prevConfirmCalls;
                maxAnonPrevConfirmLinksMem = prevConfirmLinks;
            }
            ghostReadEnabled = true;
            ghostTypingEnabled = true;
            ghostOnlineEnabled = true;
            alwaysOnlineEnabled = false;
            stealthStoriesEnabled = true;
            bypassFlagSecureEnabled = true;
            hideScreenshotNotifyEnabled = true;
            cloakEnabled = true;
            autoHidePhoneEnabled = true;
            hidePhoneLocalEnabled = true;
            strictProxySecurityEnabled = true;
            dohEnabled = true;
            autoProxyEnabled = false;
            forwardNoQuoteEnabled = true;
            confirmCallsEnabled = true;
            confirmLinksEnabled = true;
            if (cloakChanged && prefs == null) {
                cloakInitVersionBump = nextCloakInitVersionBump();
            }
            if (prefs != null) {
                SharedPreferences.Editor ed = prefs.edit().putBoolean(KEY_MAX_ANONYMITY, true);
                if (!prevMaxAnon) {
                    ed.putBoolean(KEY_MAX_ANON_PREV_SAVED, true)
                            .putBoolean(KEY_MAX_ANON_PREV_GHOST_READ, prevRead)
                            .putBoolean(KEY_MAX_ANON_PREV_GHOST_TYPING, prevTyping)
                            .putBoolean(KEY_MAX_ANON_PREV_GHOST_ONLINE, prevOnline)
                            .putBoolean(KEY_MAX_ANON_PREV_STEALTH_STORIES, prevStealth)
                            .putBoolean(KEY_MAX_ANON_PREV_ALWAYS_ONLINE, prevAlwaysOnline)
                            .putBoolean(KEY_MAX_ANON_PREV_BYPASS_FLAG_SECURE, prevBypassFlagSecure)
                            .putBoolean(KEY_MAX_ANON_PREV_HIDE_SCREENSHOT_NOTIFY, prevHideScreenshotNotify)
                            .putBoolean(KEY_MAX_ANON_PREV_CLOAK_ENABLED, prevCloak)
                            .putBoolean(KEY_MAX_ANON_PREV_AUTO_HIDE_PHONE, prevAutoHidePhone)
                            .putBoolean(KEY_MAX_ANON_PREV_HIDE_PHONE_LOCAL, prevHidePhoneLocal)
                            .putBoolean(KEY_MAX_ANON_PREV_STRICT_PROXY_SECURITY, prevStrictProxy)
                            .putBoolean(KEY_MAX_ANON_PREV_DOH_ENABLED, prevDoh)
                            .putBoolean(KEY_MAX_ANON_PREV_AUTO_PROXY, prevAutoProxy)
                            .putBoolean(KEY_MAX_ANON_PREV_FORWARD_NO_QUOTE, prevForwardNoQuote)
                            .putBoolean(KEY_MAX_ANON_PREV_CONFIRM_CALLS, prevConfirmCalls)
                            .putBoolean(KEY_MAX_ANON_PREV_CONFIRM_LINKS, prevConfirmLinks);
                }
                ed.putBoolean(KEY_GHOST_READ, true)
                        .putBoolean(KEY_GHOST_TYPING, true)
                        .putBoolean(KEY_GHOST_ONLINE, true)
                        .putBoolean(KEY_ALWAYS_ONLINE, false)
                        .putBoolean(KEY_STEALTH_STORIES, true)
                        .putBoolean(KEY_BYPASS_FLAG_SECURE, true)
                        .putBoolean(KEY_HIDE_SCREENSHOT_NOTIFY, true)
                        .putBoolean(KEY_CLOAK_ENABLED, true)
                        .putBoolean(KEY_AUTO_HIDE_PHONE, true)
                        .putBoolean(KEY_HIDE_PHONE_LOCAL, true)
                        .putBoolean(KEY_STRICT_PROXY_SECURITY, true)
                        .putBoolean(KEY_DOH_ENABLED, true)
                        .putBoolean(KEY_AUTO_PROXY, false)
                        .putBoolean(KEY_FORWARD_NO_QUOTE, true)
                        .putBoolean(KEY_CONFIRM_CALLS, true)
                        .putBoolean(KEY_CONFIRM_LINKS, true);
                if (cloakChanged) {
                    int next = nextCloakInitVersionBump();
                    cloakInitVersionBump = next;
                    ed.putInt(KEY_CLOAK_INIT_BUMP, next);
                }
                persistSync(ed);
            }
        } else {
            boolean restoredRead = false;
            boolean restoredTyping = false;
            boolean restoredOnline = false;
            boolean restoredStealth = false;
            boolean restoredAlwaysOnline = false;
            boolean restoredBypassFlagSecure = true;
            boolean restoredHideScreenshotNotify = true;
            boolean restoredCloak = true;
            boolean restoredAutoHidePhone = false;
            boolean restoredHidePhoneLocal = false;
            boolean restoredStrictProxy = true;
            boolean restoredDoh = true;
            boolean restoredAutoProxy = false;
            boolean restoredForwardNoQuote = false;
            boolean restoredConfirmCalls = false;
            boolean restoredConfirmLinks = false;
            if (prefs != null && safeGetBoolean(prefs, KEY_MAX_ANON_PREV_SAVED, false)) {
                restoredRead = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_GHOST_READ, false);
                restoredTyping = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_GHOST_TYPING, false);
                restoredOnline = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_GHOST_ONLINE, false);
                restoredStealth = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_STEALTH_STORIES, false);
                restoredAlwaysOnline = !restoredOnline && safeGetBoolean(prefs, KEY_MAX_ANON_PREV_ALWAYS_ONLINE, false);
                restoredBypassFlagSecure = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_BYPASS_FLAG_SECURE, true);
                restoredHideScreenshotNotify = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_HIDE_SCREENSHOT_NOTIFY, true);
                restoredCloak = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_CLOAK_ENABLED, true);
                restoredAutoHidePhone = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_AUTO_HIDE_PHONE, false);
                restoredHidePhoneLocal = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_HIDE_PHONE_LOCAL, false);
                restoredStrictProxy = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_STRICT_PROXY_SECURITY, true);
                restoredDoh = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_DOH_ENABLED, true);
                restoredAutoProxy = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_AUTO_PROXY, false);
                restoredForwardNoQuote = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_FORWARD_NO_QUOTE, false);
                restoredConfirmCalls = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_CONFIRM_CALLS, false);
                restoredConfirmLinks = safeGetBoolean(prefs, KEY_MAX_ANON_PREV_CONFIRM_LINKS, false);
            } else if (maxAnonPrevSavedMem) {
                restoredRead = maxAnonPrevGhostReadMem;
                restoredTyping = maxAnonPrevGhostTypingMem;
                restoredOnline = maxAnonPrevGhostOnlineMem;
                restoredStealth = maxAnonPrevStealthStoriesMem;
                restoredAlwaysOnline = !restoredOnline && maxAnonPrevAlwaysOnlineMem;
                restoredBypassFlagSecure = maxAnonPrevBypassFlagSecureMem;
                restoredHideScreenshotNotify = maxAnonPrevHideScreenshotNotifyMem;
                restoredCloak = maxAnonPrevCloakEnabledMem;
                restoredAutoHidePhone = maxAnonPrevAutoHidePhoneMem;
                restoredHidePhoneLocal = maxAnonPrevHidePhoneLocalMem;
                restoredStrictProxy = maxAnonPrevStrictProxySecurityMem;
                restoredDoh = maxAnonPrevDohEnabledMem;
                restoredAutoProxy = maxAnonPrevAutoProxyMem;
                restoredForwardNoQuote = maxAnonPrevForwardNoQuoteMem;
                restoredConfirmCalls = maxAnonPrevConfirmCallsMem;
                restoredConfirmLinks = maxAnonPrevConfirmLinksMem;
            }
            maxAnonPrevSavedMem = false;
            boolean cloakChanged = cloakEnabled != restoredCloak;
            ghostReadEnabled = restoredRead;
            ghostTypingEnabled = restoredTyping;
            ghostOnlineEnabled = restoredOnline;
            stealthStoriesEnabled = restoredStealth;
            alwaysOnlineEnabled = restoredAlwaysOnline;
            bypassFlagSecureEnabled = restoredBypassFlagSecure;
            hideScreenshotNotifyEnabled = restoredHideScreenshotNotify;
            cloakEnabled = restoredCloak;
            autoHidePhoneEnabled = restoredAutoHidePhone;
            hidePhoneLocalEnabled = restoredHidePhoneLocal;
            strictProxySecurityEnabled = restoredStrictProxy;
            dohEnabled = restoredDoh;
            autoProxyEnabled = restoredAutoProxy;
            forwardNoQuoteEnabled = restoredForwardNoQuote;
            confirmCallsEnabled = restoredConfirmCalls;
            confirmLinksEnabled = restoredConfirmLinks;
            if (cloakChanged && prefs == null) {
                cloakInitVersionBump = nextCloakInitVersionBump();
            }
            if (prefs != null) {
                SharedPreferences.Editor ed = prefs.edit()
                        .putBoolean(KEY_MAX_ANONYMITY, false)
                        .putBoolean(KEY_GHOST_READ, restoredRead)
                        .putBoolean(KEY_GHOST_TYPING, restoredTyping)
                        .putBoolean(KEY_GHOST_ONLINE, restoredOnline)
                        .putBoolean(KEY_STEALTH_STORIES, restoredStealth)
                        .putBoolean(KEY_ALWAYS_ONLINE, restoredAlwaysOnline)
                        .putBoolean(KEY_BYPASS_FLAG_SECURE, restoredBypassFlagSecure)
                        .putBoolean(KEY_HIDE_SCREENSHOT_NOTIFY, restoredHideScreenshotNotify)
                        .putBoolean(KEY_CLOAK_ENABLED, restoredCloak)
                        .putBoolean(KEY_AUTO_HIDE_PHONE, restoredAutoHidePhone)
                        .putBoolean(KEY_HIDE_PHONE_LOCAL, restoredHidePhoneLocal)
                        .putBoolean(KEY_STRICT_PROXY_SECURITY, restoredStrictProxy)
                        .putBoolean(KEY_DOH_ENABLED, restoredDoh)
                        .putBoolean(KEY_AUTO_PROXY, restoredAutoProxy)
                        .putBoolean(KEY_FORWARD_NO_QUOTE, restoredForwardNoQuote)
                        .putBoolean(KEY_CONFIRM_CALLS, restoredConfirmCalls)
                        .putBoolean(KEY_CONFIRM_LINKS, restoredConfirmLinks)
                        .remove(KEY_MAX_ANON_PREV_SAVED)
                        .remove(KEY_MAX_ANON_PREV_GHOST_READ)
                        .remove(KEY_MAX_ANON_PREV_GHOST_TYPING)
                        .remove(KEY_MAX_ANON_PREV_GHOST_ONLINE)
                        .remove(KEY_MAX_ANON_PREV_STEALTH_STORIES)
                        .remove(KEY_MAX_ANON_PREV_ALWAYS_ONLINE)
                        .remove(KEY_MAX_ANON_PREV_BYPASS_FLAG_SECURE)
                        .remove(KEY_MAX_ANON_PREV_HIDE_SCREENSHOT_NOTIFY)
                        .remove(KEY_MAX_ANON_PREV_CLOAK_ENABLED)
                        .remove(KEY_MAX_ANON_PREV_AUTO_HIDE_PHONE)
                        .remove(KEY_MAX_ANON_PREV_HIDE_PHONE_LOCAL)
                        .remove(KEY_MAX_ANON_PREV_STRICT_PROXY_SECURITY)
                        .remove(KEY_MAX_ANON_PREV_DOH_ENABLED)
                        .remove(KEY_MAX_ANON_PREV_AUTO_PROXY)
                        .remove(KEY_MAX_ANON_PREV_FORWARD_NO_QUOTE)
                        .remove(KEY_MAX_ANON_PREV_CONFIRM_CALLS)
                        .remove(KEY_MAX_ANON_PREV_CONFIRM_LINKS);
                if (cloakChanged) {
                    int next = nextCloakInitVersionBump();
                    cloakInitVersionBump = next;
                    ed.putInt(KEY_CLOAK_INIT_BUMP, next);
                }
                persistSync(ed);
            }
        }
    }

    public static boolean isSaveOneTimeMediaEnabled() {
        return saveOneTimeMediaEnabled;
    }

    public static void setSaveOneTimeMediaEnabled(boolean enabled) {
        saveOneTimeMediaEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SAVE_ONETIME_MEDIA, enabled).apply();
        }
    }

    public static boolean isHideScreenshotNotifyEnabled() {
        return hideScreenshotNotifyEnabled;
    }

    public static void setHideScreenshotNotifyEnabled(boolean enabled) {
        hideScreenshotNotifyEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_HIDE_SCREENSHOT_NOTIFY, enabled).apply();
        }
    }

    public static boolean isStealthStoriesEnabled() {
        return stealthStoriesEnabled;
    }

    public static void setStealthStoriesEnabled(boolean enabled) {
        stealthStoriesEnabled = enabled;
        if (prefs != null) {
            persistSync(prefs.edit().putBoolean(KEY_STEALTH_STORIES, enabled));
        }
    }

    public static boolean isForwardNoQuoteEnabled() {
        return forwardNoQuoteEnabled;
    }

    public static void setForwardNoQuoteEnabled(boolean enabled) {
        forwardNoQuoteEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_FORWARD_NO_QUOTE, enabled).apply();
        }
    }

    public static boolean isHidePhoneLocalEnabled() {
        return hidePhoneLocalEnabled;
    }

    public static void setHidePhoneLocalEnabled(boolean enabled) {
        hidePhoneLocalEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_HIDE_PHONE_LOCAL, enabled).apply();
        }
    }

    public static boolean isAntiDeleteSelfEnabled() {
        return antiDeleteSelfEnabled;
    }

    public static void setAntiDeleteSelfEnabled(boolean enabled) {
        antiDeleteSelfEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ANTI_DELETE_SELF, enabled).apply();
        }
    }

    public static boolean isConfirmCallsEnabled() {
        return confirmCallsEnabled;
    }

    public static void setConfirmCallsEnabled(boolean enabled) {
        confirmCallsEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_CONFIRM_CALLS, enabled).apply();
        }
    }

    public static boolean isConfirmStickersEnabled() {
        return confirmStickersEnabled;
    }

    public static void setConfirmStickersEnabled(boolean enabled) {
        confirmStickersEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_CONFIRM_STICKERS, enabled).apply();
        }
    }

    public static boolean isConfirmLinksEnabled() {
        return confirmLinksEnabled;
    }

    public static void setConfirmLinksEnabled(boolean enabled) {
        confirmLinksEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_CONFIRM_LINKS, enabled).apply();
        }
    }

    /**
     * Rewrite FakeTLS ClientHellos into browser fingerprints on the local mimic front.
     * TSPU recognises tgnet's fixed hello byte-for-byte, which is how public MTProto proxies
     * die on Russian networks even with a live TCP route. The rewriting only changes what a
     * DPI sees - the proxy server's own handshake math is preserved.
     */
    public static boolean isTlsMimicEnabled() {
        return tlsMimicEnabled;
    }

    public static void setTlsMimicEnabled(boolean enabled) {
        tlsMimicEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_TLS_MIMIC, enabled).apply();
        }
    }

    /**
     * Route Telegram over IPv6 only. Off by default: on a network whose IPv6 cannot reach
     * Telegram this breaks a connection IPv4 was carrying, so it is a choice, not a guess.
     * Where IPv6 does work it is the only bypass with no proxy and no third party in the path.
     */
    public static boolean isIpv6BypassEnabled() {
        return ipv6BypassEnabled;
    }

    public static void setIpv6BypassEnabled(boolean enabled) {
        ipv6BypassEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_IPV6_BYPASS, enabled).apply();
        }
    }

    /**
     * Dial whichever of Telegram's own DC addresses answers instead of the one tgnet hardcodes.
     *
     * Not a proxy: the traffic still goes straight to Telegram, only the address is chosen better,
     * and nothing in between can read it. Off by default because it works only where some DC
     * address is reachable at all - on a network that drops every one of them it changes nothing.
     */
    public static boolean isDcRemapEnabled() {
        if (dcRemapLoaded) {
            return dcRemapEnabled;
        }
        SharedPreferences p = prefs;
        if (p == null) {
            return false;
        }
        boolean val = safeGetBoolean(p, KEY_DC_REMAP, false);
        dcRemapEnabled = val;
        dcRemapLoaded = true;
        return val;
    }

    public static void setDcRemapEnabled(boolean enabled) {
        dcRemapEnabled = enabled;
        dcRemapLoaded = true;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DC_REMAP, enabled).apply();
        }
    }

    /**
     * Optional user-supplied HTTPS forwarder (a Cloudflare Worker URL). It carries the Bot API,
     * the mail providers and the proxy-list fetches on networks where those IPs are dropped and
     * no public SOCKS relay answers. Empty means "no relay configured".
     */
    public static String getRelayUrl() {
        return relayUrl;
    }

    public static void setRelayUrl(String url) {
        String clean = url == null ? "" : url.trim();
        relayUrl = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_RELAY_URL, clean).apply();
        }
    }

    /**
     * The address that last answered for a hostname. Persisted because a cold start should not
     * have to re-probe the whole address pool before it can reach the Bot API.
     */
    public static String getPinnedEndpoint(String host) {
        SharedPreferences p = prefs;
        if (p == null || host == null) return "";
        String cached = pinnedEndpointsCache.get(host);
        if (cached != null) return cached;
        String val = safeGetString(p, "pin_" + host, "");
        pinnedEndpointsCache.put(host, val);
        return val;
    }

    public static void setPinnedEndpoint(String host, String address) {
        if (prefs != null && host != null && address != null && !address.isEmpty()) {
            pinnedEndpointsCache.put(host, address);
            prefs.edit().putString("pin_" + host, address).apply();
        }
    }

    /** On by default: it only ever silences strangers who score as advertising. */
    public static boolean isSpamGuardEnabled() {
        return spamGuardEnabled;
    }

    public static void setSpamGuardEnabled(boolean enabled) {
        spamGuardEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SPAM_GUARD, enabled).apply();
        }
    }

    public static boolean isNotificationAdFilterEnabled() {
        return notificationAdFilterEnabled;
    }

    public static void setNotificationAdFilterEnabled(boolean enabled) {
        notificationAdFilterEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_COLEMAILER_NOTIF_FILTER, enabled).apply();
        }
    }

    /** Strictly opt-in (OFF by default): never forward messages from other chats into Saved Messages unless enabled. */
    public static boolean isSaveLeadsEnabled() {
        return saveLeadsEnabled;
    }

    public static void setSaveLeadsEnabled(boolean enabled) {
        saveLeadsEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_COLEMAILER_SAVE_LEADS, enabled).apply();
        }
    }

    public static boolean isBroadcasterEnabled() {
        return broadcasterEnabled;
    }

    public static void setBroadcasterEnabled(boolean enabled) {
        broadcasterEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_COLEMAILER_BROADCASTER, enabled).apply();
        }
    }

    public static boolean isAutoSubEnabled() {
        return autoSubEnabled;
    }

    public static void setAutoSubEnabled(boolean enabled) {
        autoSubEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_COLEMAILER_AUTOSUB, enabled).apply();
        }
    }

    public static String getDefaultMuteMode() {
        return defaultMuteMode;
    }

    public static void setDefaultMuteMode(String mode) {
        if (prefs == null) return;
        String clean = mode == null ? "silent" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!clean.equals("silent") && !clean.equals("delete") && !clean.equals("warn") && !clean.equals("ban")) {
            clean = "silent";
        }
        defaultMuteMode = clean;
        prefs.edit().putString(KEY_COLEMAILER_MUTE_MODE, clean).apply();
    }

    public static String getHelperBotToken() {
        return helperBotToken;
    }

    public static void setHelperBotToken(String token) {
        String clean = token == null ? "" : token.trim();
        helperBotToken = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_COLEMAILER_BOT_TOKEN, clean.isEmpty() ? "" : sealBotSecret(clean)).apply();
        }
    }

    private static final String BOT_SECRET_PREFIX = "enc_v1:";
    private static final String BOT_KEYSTORE_ALIAS = "colgram_config_bot_key";

    static String sealBotSecret(String plain) {
        return sealBotSecretWithKey(plain, getOrCreateBotConfigKey());
    }

    static String sealBotSecretWithKey(String plain, javax.crypto.SecretKey key) {
        if (plain == null || plain.isEmpty()) return "";
        if (plain.startsWith(BOT_SECRET_PREFIX)) return plain;
        if (key == null) return "";
        try {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, key);
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] combined = new byte[1 + iv.length + ct.length];
            combined[0] = (byte) iv.length;
            System.arraycopy(iv, 0, combined, 1, iv.length);
            System.arraycopy(ct, 0, combined, 1 + iv.length, ct.length);
            return BOT_SECRET_PREFIX + ColgramBase64.encodeToString(combined);
        } catch (Throwable ignored) {}
        return "";
    }

    static String unsealBotSecret(String stored) {
        return unsealBotSecretWithKey(stored, getOrCreateBotConfigKey());
    }

    static String unsealBotSecretWithKey(String stored, javax.crypto.SecretKey key) {
        if (stored == null || stored.isEmpty()) return "";
        if (!stored.startsWith(BOT_SECRET_PREFIX)) return stored;
        if (key == null) return "";
        try {
            byte[] raw = ColgramBase64.decode(stored.substring(BOT_SECRET_PREFIX.length()));
            if (raw != null && raw.length > 17) {
                int ivLen = raw[0] & 0xFF;
                if (ivLen > 0 && 1 + ivLen < raw.length) {
                    javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(javax.crypto.Cipher.DECRYPT_MODE, key,
                            new javax.crypto.spec.GCMParameterSpec(128, raw, 1, ivLen));
                    byte[] pt = c.doFinal(raw, 1 + ivLen, raw.length - 1 - ivLen);
                    return new String(pt, java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static javax.crypto.SecretKey getOrCreateBotConfigKey() {
        try {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(BOT_KEYSTORE_ALIAS)) {
                java.security.Key existing = ks.getKey(BOT_KEYSTORE_ALIAS, null);
                if (existing instanceof javax.crypto.SecretKey) {
                    return (javax.crypto.SecretKey) existing;
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance(
                        android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                kg.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                        BOT_KEYSTORE_ALIAS,
                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                                | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build());
                return kg.generateKey();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String getColemailerState() {
        return colemailerState;
    }

    public static void setColemailerState(String serialized) {
        String clean = serialized == null ? "" : serialized;
        colemailerState = clean;
        if (prefs != null) {
            prefs.edit().putString(KEY_COLEMAILER_STATE, clean).apply();
        }
    }

    /**
     * "Unlimited memory" means the media cache is never auto-evicted: Telegram's own
     * AutoDeleteMediaTask reads the cache_limit preference and defaults it to 300 MB, which is
     * what makes old videos and photos silently disappear. With this on the limit is raised to
     * the integer maximum, so everything already viewed stays viewable, and it lives in the app's
     * own storage instead of the gallery, which is the "not cluttering the phone" half.
     */
    public static boolean isUnlimitedMemoryConfigured() {
        return prefs != null && unlimitedMemoryConfigured;
    }

    public static boolean isUnlimitedMemoryEnabled() {
        return unlimitedMemoryEnabled;
    }

    public static boolean wasPreV4UnlimitedOptIn() {
        return preV4UnlimitedOptIn;
    }

    public static boolean isExplicitUncappedLocalV5() {
        return explicitUncappedLocalV5;
    }

    public static void setExplicitUncappedLocalV5(boolean explicit) {
        explicitUncappedLocalV5 = explicit;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_EXPLICIT_UNCAPPED_LOCAL_V5, explicit).apply();
        }
    }

    public static boolean consumeSingularStorageV5InitialVacuumNeeded() {
        boolean needed = singularStorageV5NeedsInitialVacuum;
        singularStorageV5NeedsInitialVacuum = false;
        return needed;
    }

    public static void setUnlimitedMemoryEnabled(boolean enabled) {
        unlimitedMemoryConfigured = true;
        unlimitedMemoryEnabled = enabled;
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit().putBoolean(KEY_UNLIMITED_MEMORY, enabled);
            if (safeGetBoolean(prefs, KEY_SINGULAR_STORAGE_V5_MIGRATED, false)) {
                explicitUncappedLocalV5 = enabled;
                ed.putBoolean(KEY_EXPLICIT_UNCAPPED_LOCAL_V5, enabled);
            }
            ed.apply();
        }
    }

    public static boolean isAutoCompressStorageEnabled() {
        return autoCompressStorageEnabled;
    }

    public static void setAutoCompressStorageEnabled(boolean enabled) {
        autoCompressStorageEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean("auto_compress_storage_enabled", enabled).apply();
        }
    }

    /** Per-chat (dialogId != 0) or global (dialogId == 0) local Video Wallpaper path (.mp4/.webm/.gif). */
    public static String getChatVideoWallpaper(long dialogId) {
        if (prefs == null) return "";
        if (dialogId != 0L) {
            String specific = getExactChatVideoWallpaper(dialogId);
            if (!specific.isEmpty()) return specific;
            if (!getExactChatImageWallpaper(dialogId).isEmpty()) return "";
        }
        return getExactChatVideoWallpaper(0L);
    }

    public static String getExactChatVideoWallpaper(long dialogId) {
        SharedPreferences p = prefs;
        if (p == null) return "";
        String cached = chatVideoWallpapersCache.get(dialogId);
        if (cached != null) return cached;
        String val = safeGetString(p, "colgram_video_wp_" + dialogId, "");
        chatVideoWallpapersCache.put(dialogId, val);
        return val;
    }

    public static void setChatVideoWallpaper(long dialogId, String path) {
        if (path == null || path.trim().isEmpty()) {
            chatVideoWallpapersCache.put(dialogId, "");
            if (prefs != null) {
                prefs.edit().remove("colgram_video_wp_" + dialogId).apply();
            }
        } else {
            String clean = path.trim();
            chatVideoWallpapersCache.put(dialogId, clean);
            if (prefs != null) {
                prefs.edit().putString("colgram_video_wp_" + dialogId, clean).apply();
            }
        }
    }

    /** Per-chat or global (dialogId == 0) local gallery image wallpaper path (persists across restarts on all accounts). */
    public static String getChatImageWallpaper(long dialogId) {
        if (prefs == null) return "";
        if (dialogId != 0L) {
            String exact = getExactChatImageWallpaper(dialogId);
            if (!exact.isEmpty()) return exact;
            if (!getExactChatVideoWallpaper(dialogId).isEmpty()) return "";
        }
        return getExactChatImageWallpaper(0L);
    }

    public static String getExactChatImageWallpaper(long dialogId) {
        SharedPreferences p = prefs;
        if (p == null) return "";
        String cached = chatImageWallpapersCache.get(dialogId);
        if (cached != null) return cached;
        String val = safeGetString(p, "colgram_img_wp_" + dialogId, "");
        chatImageWallpapersCache.put(dialogId, val);
        return val;
    }

    public static void setChatImageWallpaper(long dialogId, String path) {
        if (path == null || path.trim().isEmpty()) {
            chatImageWallpapersCache.put(dialogId, "");
            if (prefs != null) {
                prefs.edit().remove("colgram_img_wp_" + dialogId).apply();
            }
        } else {
            String clean = path.trim();
            chatImageWallpapersCache.put(dialogId, clean);
            if (prefs != null) {
                prefs.edit().putString("colgram_img_wp_" + dialogId, clean).apply();
            }
        }
    }

    // --- Always-On Background & OTA Throttle ---
    private static final String KEY_LAST_UPDATE_CHECK_MS = "last_auto_update_check_ms";
    private static final String KEY_SHOW_MESSAGE_SECONDS = "show_message_seconds";
    private static final String KEY_SHOW_MESSAGE_ID = "show_message_id_menu";

    public static boolean isAlwaysBackgroundEnabled() {
        return alwaysBackgroundEnabled;
    }

    public static void setAlwaysBackgroundEnabled(boolean enabled) {
        alwaysBackgroundEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_ALWAYS_BACKGROUND, enabled).apply();
        }
        Context ctx = appContextRef;
        if (ctx != null) {
            try {
                if (!enabled) {
                    ColgramForegroundService.cancelDozeKeepalive(ctx);
                }
                ColgramBootJobService.scheduleProxyRefresh(ctx);
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isPinnedBackgroundNotificationEnabled() {
        return pinnedBackgroundNotificationEnabled;
    }

    public static void setPinnedBackgroundNotificationEnabled(boolean enabled) {
        pinnedBackgroundNotificationEnabled = enabled;
        if (prefs != null) {
            persistSync(prefs.edit()
                    .putBoolean(KEY_PINNED_BG_NOTIFICATION, enabled)
                    .putBoolean(KEY_PINNED_BG_NOTIF_CG73_MIGRATED, true));
        }
        Context ctx = appContextRef;
        if (ctx != null) {
            try {
                ColgramForegroundService.syncNotificationPolicy(ctx);
            } catch (Throwable ignored) {}
        }
    }

    public static long getLastAutoUpdateCheckMs() {
        return lastAutoUpdateCheckMs;
    }

    public static void setLastAutoUpdateCheckMs(long tsMs) {
        lastAutoUpdateCheckMs = tsMs;
        if (prefs != null) {
            prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, tsMs).apply();
        }
    }

    public static boolean isShowMessageSecondsEnabled() {
        return showMessageSecondsEnabled;
    }

    public static void setShowMessageSecondsEnabled(boolean enabled) {
        showMessageSecondsEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SHOW_MESSAGE_SECONDS, enabled).apply();
        }
    }

    public static boolean isShowMessageIdEnabled() {
        return showMessageIdEnabled;
    }

    public static void setShowMessageIdEnabled(boolean enabled) {
        showMessageIdEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_SHOW_MESSAGE_ID, enabled).apply();
        }
    }

    // --- Built-in Defender Bot ("Бот-защитник Colgram") & Update Helpers ---
    private static final String KEY_DEFENDER_ENABLED = "defender_enabled";
    private static final String KEY_DEFENDER_AUTO_CLOSE = "defender_auto_close";
    private static final String KEY_DEFENDER_BLOCK_VOIP_P2P = "defender_block_voip_p2p";
    private static final String KEY_DEFENDER_BLOCK_BOT_LOCATION = "defender_block_bot_location";
    private static final String KEY_DEFENDER_STRIP_TRACKERS = "defender_strip_trackers";
    private static final String KEY_DEFENDER_WEBVIEW_HARDENING = "defender_webview_hardening";
    private static final String KEY_DEFENDER_LAST_SCAN_MS = "defender_last_scan_ms";
    private static final String KEY_DEFENDER_FIXED_TOTAL = "defender_fixed_total";
    private static final String KEY_DEFENDER_TRACKERS_STRIPPED = "defender_trackers_stripped";
    private static final String KEY_DEFENDER_P2P_BLOCKED = "defender_p2p_blocked";

    public static boolean isDefenderEnabled() {
        return defenderEnabled;
    }

    public static void setDefenderEnabled(boolean enabled) {
        defenderEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_ENABLED, enabled).apply();
        }
    }

    public static boolean isDefenderAutoCloseEnabled() {
        return defenderAutoCloseEnabled;
    }

    public static void setDefenderAutoCloseEnabled(boolean enabled) {
        defenderAutoCloseEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_AUTO_CLOSE, enabled).apply();
        }
    }

    public static boolean isDefenderBlockVoipP2pEnabled() {
        return defenderBlockVoipP2pEnabled;
    }

    public static void setDefenderBlockVoipP2pEnabled(boolean enabled) {
        defenderBlockVoipP2pEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_BLOCK_VOIP_P2P, enabled).apply();
        }
    }

    public static boolean isDefenderBlockBotLocationEnabled() {
        return defenderBlockBotLocationEnabled;
    }

    public static void setDefenderBlockBotLocationEnabled(boolean enabled) {
        defenderBlockBotLocationEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_BLOCK_BOT_LOCATION, enabled).apply();
        }
    }

    public static boolean isDefenderStripTrackersEnabled() {
        return defenderStripTrackersEnabled;
    }

    public static void setDefenderStripTrackersEnabled(boolean enabled) {
        defenderStripTrackersEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_STRIP_TRACKERS, enabled).apply();
        }
    }

    public static boolean isDefenderWebViewHardeningEnabled() {
        return defenderWebViewHardeningEnabled;
    }

    public static void setDefenderWebViewHardeningEnabled(boolean enabled) {
        defenderWebViewHardeningEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_DEFENDER_WEBVIEW_HARDENING, enabled).apply();
        }
    }

    public static long getDefenderLastScanMs() {
        return defenderLastScanMs;
    }

    public static void setDefenderLastScanMs(long tsMs) {
        defenderLastScanMs = tsMs;
        scheduleDefenderStatsFlush();
    }

    public static int getDefenderFixedTotal() {
        return defenderFixedTotal;
    }

    public static void addDefenderFixedCount(int delta) {
        if (delta > 0) {
            synchronized (DEFENDER_COUNTER_LOCK) {
                defenderFixedTotal = defenderFixedTotal + delta;
            }
            scheduleDefenderStatsFlush();
        }
    }

    public static int getDefenderTrackersStripped() {
        return defenderTrackersStripped;
    }

    public static void addDefenderTrackersStripped(int delta) {
        if (delta > 0) {
            synchronized (DEFENDER_COUNTER_LOCK) {
                defenderTrackersStripped = defenderTrackersStripped + delta;
            }
            scheduleDefenderStatsFlush();
        }
    }

    public static int getDefenderP2pBlocked() {
        return defenderP2pBlocked;
    }

    public static void incrementDefenderP2pBlocked() {
        synchronized (DEFENDER_COUNTER_LOCK) {
            defenderP2pBlocked = defenderP2pBlocked + 1;
        }
        scheduleDefenderStatsFlush();
    }

    private static void scheduleDefenderStatsFlush() {
        SharedPreferences target = telemetryPrefs != null ? telemetryPrefs : prefs;
        if (target == null) return;
        defenderStatsDirty = true;
        synchronized (TELEMETRY_FLUSH_LOCK) {
            if (pendingDefenderStatsFlush != null && !pendingDefenderStatsFlush.isDone()) {
                return;
            }
            try {
                pendingDefenderStatsFlush = getConfigPersistExecutor().schedule(
                        ColgramConfig::flushDefenderStatsNow,
                        DEFENDER_STATS_FLUSH_DEBOUNCE_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                pendingDefenderStatsFlush = null;
            }
        }
    }

    /** Flushes debounced defender telemetry counters to the dedicated non-backed-up stats file. */
    public static void flushDefenderStatsNow() {
        SharedPreferences target = telemetryPrefs != null ? telemetryPrefs : prefs;
        if (target == null || !defenderStatsDirty) return;
        synchronized (TELEMETRY_FLUSH_LOCK) {
            if (pendingDefenderStatsFlush != null) {
                pendingDefenderStatsFlush.cancel(false);
                pendingDefenderStatsFlush = null;
            }
            if (!defenderStatsDirty) return;
            defenderStatsDirty = false;
        }
        final long scanMs;
        final int fixed;
        final int stripped;
        final int p2p;
        synchronized (DEFENDER_COUNTER_LOCK) {
            scanMs = defenderLastScanMs;
            fixed = defenderFixedTotal;
            stripped = defenderTrackersStripped;
            p2p = defenderP2pBlocked;
        }
        try {
            target.edit()
                    .putLong(KEY_DEFENDER_LAST_SCAN_MS, scanMs)
                    .putInt(KEY_DEFENDER_FIXED_TOTAL, fixed)
                    .putInt(KEY_DEFENDER_TRACKERS_STRIPPED, stripped)
                    .putInt(KEY_DEFENDER_P2P_BLOCKED, p2p)
                    .apply();
        } catch (Throwable ignored) {
            defenderStatsDirty = true;
        }
    }

    // --- Quick Access Panel & 1-Tap Ghost Mode ---
    private static final String KEY_QUICK_BAR_ENABLED = "quick_bar_enabled";
    private static final String KEY_QUICK_BAR_ITEMS = "quick_bar_items";

    public static boolean isQuickBarEnabled() {
        return quickBarEnabled;
    }

    public static void setQuickBarEnabled(boolean enabled) {
        quickBarEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_QUICK_BAR_ENABLED, enabled).apply();
        }
    }

    private static java.util.List<String> parseQuickBarItems(String raw) {
        java.util.ArrayList<String> list = new java.util.ArrayList<>();
        if (raw != null && !raw.trim().isEmpty()) {
            for (String part : raw.split(",")) {
                String clean = part.trim();
                if (!ColgramBuildFlags.KOLITI_ENABLED
                        && ("koliti".equalsIgnoreCase(clean) || "voice".equalsIgnoreCase(clean))) {
                    continue;
                }
                if (!clean.isEmpty() && !list.contains(clean)) {
                    list.add(clean);
                }
            }
        }
        return java.util.Collections.unmodifiableList(list);
    }

    public static java.util.List<String> getQuickBarItems() {
        if (ColgramBuildFlags.KOLITI_ENABLED) {
            return new java.util.ArrayList<>(quickBarItems);
        }
        java.util.ArrayList<String> filtered = new java.util.ArrayList<>(quickBarItems.size());
        for (String item : quickBarItems) {
            if (!"koliti".equalsIgnoreCase(item) && !"voice".equalsIgnoreCase(item)) {
                filtered.add(item);
            }
        }
        return filtered;
    }

    public static void setQuickBarItems(java.util.List<String> items) {
        if (prefs == null) return;
        StringBuilder sb = new StringBuilder();
        if (items != null) {
            for (String item : items) {
                if (item == null) continue;
                String clean = item.trim();
                if (clean.isEmpty()) continue;
                if (!ColgramBuildFlags.KOLITI_ENABLED
                        && ("koliti".equalsIgnoreCase(clean) || "voice".equalsIgnoreCase(clean))) {
                    continue;
                }
                if (sb.length() > 0) sb.append(',');
                sb.append(clean);
            }
        }
        String raw = sb.toString();
        quickBarItems = parseQuickBarItems(raw);
        prefs.edit().putString(KEY_QUICK_BAR_ITEMS, raw).apply();
    }

    public static boolean isObservedLastSeenEnabled() {
        return observedLastSeenEnabled;
    }

    public static void setObservedLastSeenEnabled(boolean enabled) {
        observedLastSeenEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_OBSERVED_LAST_SEEN, enabled).apply();
        }
    }

    public static boolean isFakeChatEnabled() {
        return fakeChatEnabled;
    }

    public static void setFakeChatEnabled(boolean enabled) {
        fakeChatEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_FAKE_CHAT_ENABLED, enabled).apply();
        }
    }

    private static final String KEY_EXCLUDE_STOCK_TG_FROM_VPN = "exclude_stock_tg_from_vpn";
    private static final String KEY_FILTER_OTHER_TG_APPS = "filter_other_tg_apps";

    public static boolean isExcludeStockTelegramFromVpn() {
        return excludeStockTelegramFromVpn;
    }

    public static void setExcludeStockTelegramFromVpn(boolean enabled) {
        excludeStockTelegramFromVpn = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_EXCLUDE_STOCK_TG_FROM_VPN, enabled).apply();
        }
    }

    public static boolean isFilterOtherTelegramAppsEnabled() {
        return filterOtherTelegramAppsEnabled;
    }

    public static void setFilterOtherTelegramAppsEnabled(boolean enabled) {
        filterOtherTelegramAppsEnabled = enabled;
        if (prefs != null) {
            prefs.edit().putBoolean(KEY_FILTER_OTHER_TG_APPS, enabled).apply();
        }
    }

    public static boolean isQuickGhostActive() {
        return isGhostOnlineEnabled()
                || isGhostReadEnabled()
                || isGhostTypingEnabled()
                || isStealthStoriesEnabled();
    }

    /** True only when online-status hiding itself is active (so UI never misleads on partial Ghost). */
    public static boolean isGhostOnlineActive() {
        return isGhostOnlineEnabled();
    }

    public static void setQuickGhostMode(boolean enabled) {
        ghostReadEnabled = enabled;
        ghostOnlineEnabled = enabled;
        ghostTypingEnabled = enabled;
        stealthStoriesEnabled = enabled;
        if (enabled) {
            alwaysOnlineEnabled = false;
        }
        if (prefs != null) {
            SharedPreferences.Editor ed = prefs.edit()
                    .putBoolean(KEY_GHOST_READ, enabled)
                    .putBoolean(KEY_GHOST_ONLINE, enabled)
                    .putBoolean(KEY_GHOST_TYPING, enabled)
                    .putBoolean(KEY_STEALTH_STORIES, enabled);
            if (enabled) {
                ed.putBoolean(KEY_ALWAYS_ONLINE, false);
            }
            persistSync(ed);
        }
    }
}
