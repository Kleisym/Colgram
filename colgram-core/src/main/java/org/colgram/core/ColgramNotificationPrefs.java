package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * ColgramNotificationPrefs — Volatile-cached, pure-JVM-testable policy & settings store
 * for the Colgram Notification Center.
 *
 * Defaults to master OFF so zero unsolicited notifications appear until the user opts in;
 * once enabled, sensible category defaults and fine-grained delivery/privacy/quiet-hours
 * rules apply with zero placebo switches.
 */
public final class ColgramNotificationPrefs {

    public static final int CAT_DELETED = 1;
    public static final int CAT_EDITED = 2;
    public static final int CAT_DEFENDER = 3;
    public static final int CAT_BYPASS = 4;
    public static final int CAT_COLEMAILER = 5;
    public static final int CAT_STORAGE = 6;
    public static final int CAT_OTA = 7;
    public static final int CAT_VIP_PRESENCE = 8;

    public static final int TOTAL_CATEGORIES = 7;

    public static final int STYLE_HEADS_UP = 0;
    public static final int STYLE_DEFAULT = 1;
    public static final int STYLE_SILENT = 2;

    public static final int VIBRATION_OFF = 0;
    public static final int VIBRATION_SHORT = 1;
    public static final int VIBRATION_DOUBLE = 2;
    public static final int VIBRATION_LONG = 3;

    public static final int LOCKSCREEN_FULL = 0;
    public static final int LOCKSCREEN_TITLE_ONLY = 1;
    public static final int LOCKSCREEN_HIDDEN = 2;

    public static final int CHAT_SCOPE_DM_ONLY = 0;
    public static final int CHAT_SCOPE_DM_AND_GROUPS = 1;
    public static final int CHAT_SCOPE_ALL = 2;

    public static final int[] COOLDOWN_CHOICES = {0, 10, 30, 60, 300};

    private static final String PREFS_NAME = "colgram_notification_prefs";

    private static final String KEY_MASTER_ENABLED = "master_enabled";
    private static final String KEY_CAT_DELETED = "cat_deleted";
    private static final String KEY_CAT_EDITED = "cat_edited";
    private static final String KEY_CAT_DEFENDER = "cat_defender";
    private static final String KEY_CAT_BYPASS = "cat_bypass";
    private static final String KEY_CAT_COLEMAILER = "cat_colemailer";
    private static final String KEY_CAT_STORAGE = "cat_storage";
    private static final String KEY_CAT_OTA = "cat_ota";
    private static final String KEY_DISPLAY_STYLE = "display_style";
    private static final String KEY_SOUND_ENABLED = "sound_enabled";
    private static final String KEY_VIBRATION_MODE = "vibration_mode";
    private static final String KEY_LOCKSCREEN_MODE = "lockscreen_mode";
    private static final String KEY_SHOW_CONTENT_PREVIEW = "show_content_preview";
    private static final String KEY_CHAT_SCOPE = "chat_scope";
    private static final String KEY_IGNORE_MUTED_CHATS = "ignore_muted_chats";
    private static final String KEY_SUPPRESS_ACTIVE_CHAT = "suppress_active_chat";
    private static final String KEY_IGNORE_SELF_ACTIONS = "ignore_self_actions";
    private static final String KEY_DEFENDER_CRITICAL_ONLY = "defender_critical_only";
    private static final String KEY_GROUP_NOTIFICATIONS = "group_notifications";
    private static final String KEY_COOLDOWN_SECONDS = "cooldown_seconds";
    private static final String KEY_QUIET_HOURS_ENABLED = "quiet_hours_enabled";
    private static final String KEY_QUIET_START_HOUR = "quiet_start_hour";
    private static final String KEY_QUIET_END_HOUR = "quiet_end_hour";
    private static final String KEY_QUIET_SUPPRESS_COMPLETELY = "quiet_suppress_completely";
    public static final String KEY_ALL_ACCOUNTS_NOTIFICATIONS = "all_accounts_notifications";
    public static final String KEY_MUTED_ACCOUNT_KEYS = "muted_account_keys";

    private static final int MAX_PREVIEW_CHARS = 280;
    private static final Object MUTED_ACCOUNTS_LOCK = new Object();

    private static volatile SharedPreferences prefs;
    private static volatile Object prefChangeListener;

    private static volatile boolean masterEnabled = false;
    private static volatile boolean catDeleted = true;
    private static volatile boolean catEdited = false;
    private static volatile boolean catDefender = true;
    private static volatile boolean catBypass = true;
    private static volatile boolean catColemailer = true;
    private static volatile boolean catStorage = true;
    private static volatile boolean catOta = true;

    private static volatile int displayStyle = STYLE_DEFAULT;
    private static volatile boolean soundEnabled = true;
    private static volatile int vibrationMode = VIBRATION_SHORT;
    private static volatile int lockscreenMode = LOCKSCREEN_TITLE_ONLY;
    private static volatile boolean showContentPreview = true;

    private static volatile int chatScope = CHAT_SCOPE_DM_AND_GROUPS;
    private static volatile boolean ignoreMutedChats = true;
    private static volatile boolean suppressInActiveChat = true;
    private static volatile boolean ignoreSelfActions = true;
    private static volatile boolean defenderCriticalOnly = false;
    private static volatile boolean groupNotifications = true;
    private static volatile int cooldownSeconds = 10;

    private static volatile boolean quietHoursEnabled = false;
    private static volatile int quietStartHour = 23;
    private static volatile int quietEndHour = 8;
    private static volatile boolean quietSuppressCompletely = false;
    private static volatile boolean allAccountsNotifications = true;
    private static volatile boolean allAccountsExplicitlySet = false;
    private static volatile Set<String> mutedAccountKeys = Collections.emptySet();

    /** Immutable result of evaluating a candidate notification against all active rules. */
    public static final class Decision {
        public final boolean allowed;
        public final int effectiveStyle;
        public final boolean effectiveSound;
        public final int effectiveVibrationMode;
        public final String reason;

        public Decision(boolean allowed, int effectiveStyle, boolean effectiveSound,
                        int effectiveVibrationMode, String reason) {
            this.allowed = allowed;
            this.effectiveStyle = effectiveStyle;
            this.effectiveSound = effectiveSound;
            this.effectiveVibrationMode = effectiveVibrationMode;
            this.reason = reason == null ? "" : reason;
        }

        public static Decision blocked(String reason) {
            return new Decision(false, STYLE_SILENT, false, VIBRATION_OFF, reason);
        }

        public static Decision allow(int effectiveStyle, boolean effectiveSound,
                                     int effectiveVibrationMode, String reason) {
            return new Decision(true, effectiveStyle, effectiveSound, effectiveVibrationMode, reason);
        }
    }

    private ColgramNotificationPrefs() {
    }

    public static void init(Context context) {
        if (context == null) return;
        if (prefs != null) return;
        synchronized (ColgramNotificationPrefs.class) {
            if (prefs != null) return;
            Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            SharedPreferences sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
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
                sp.registerOnSharedPreferenceChangeListener(
                        (SharedPreferences.OnSharedPreferenceChangeListener) prefChangeListener);
            } catch (Throwable ignored) {}
        }
    }

    /** Cross-track contract: forces reload of all cached notification preferences from disk after restore. */
    public static void reloadFromDisk(Context context) {
        synchronized (ColgramNotificationPrefs.class) {
            SharedPreferences sp = prefs;
            if (context != null) {
                Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
                sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
            if (sp != null) {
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
                    sp.registerOnSharedPreferenceChangeListener(
                            (SharedPreferences.OnSharedPreferenceChangeListener) prefChangeListener);
                } catch (Throwable ignored) {}
            }
        }
    }

    public static void initForTest(SharedPreferences sp) {
        if (sp == null) return;
        synchronized (ColgramNotificationPrefs.class) {
            loadAll(sp);
            prefs = sp;
        }
    }

    private static void loadAll(SharedPreferences p) {
        if (p == null) return;
        masterEnabled = ColgramConfig.safeGetBoolean(p, KEY_MASTER_ENABLED, false);
        catDeleted = ColgramConfig.safeGetBoolean(p, KEY_CAT_DELETED, true);
        catEdited = ColgramConfig.safeGetBoolean(p, KEY_CAT_EDITED, false);
        catDefender = ColgramConfig.safeGetBoolean(p, KEY_CAT_DEFENDER, true);
        catBypass = ColgramConfig.safeGetBoolean(p, KEY_CAT_BYPASS, true);
        catColemailer = ColgramConfig.safeGetBoolean(p, KEY_CAT_COLEMAILER, true);
        catStorage = ColgramConfig.safeGetBoolean(p, KEY_CAT_STORAGE, true);
        catOta = ColgramConfig.safeGetBoolean(p, KEY_CAT_OTA, true);
        displayStyle = clampDisplayStyle(ColgramConfig.safeGetInt(p, KEY_DISPLAY_STYLE, STYLE_DEFAULT));
        soundEnabled = ColgramConfig.safeGetBoolean(p, KEY_SOUND_ENABLED, true);
        vibrationMode = clampVibrationMode(ColgramConfig.safeGetInt(p, KEY_VIBRATION_MODE, VIBRATION_SHORT));
        lockscreenMode = clampLockscreenMode(ColgramConfig.safeGetInt(p, KEY_LOCKSCREEN_MODE, LOCKSCREEN_TITLE_ONLY));
        showContentPreview = ColgramConfig.safeGetBoolean(p, KEY_SHOW_CONTENT_PREVIEW, true);
        chatScope = clampChatScope(ColgramConfig.safeGetInt(p, KEY_CHAT_SCOPE, CHAT_SCOPE_DM_AND_GROUPS));
        ignoreMutedChats = ColgramConfig.safeGetBoolean(p, KEY_IGNORE_MUTED_CHATS, true);
        suppressInActiveChat = ColgramConfig.safeGetBoolean(p, KEY_SUPPRESS_ACTIVE_CHAT, true);
        ignoreSelfActions = ColgramConfig.safeGetBoolean(p, KEY_IGNORE_SELF_ACTIONS, true);
        defenderCriticalOnly = ColgramConfig.safeGetBoolean(p, KEY_DEFENDER_CRITICAL_ONLY, false);
        groupNotifications = ColgramConfig.safeGetBoolean(p, KEY_GROUP_NOTIFICATIONS, true);
        cooldownSeconds = clampCooldownSeconds(ColgramConfig.safeGetInt(p, KEY_COOLDOWN_SECONDS, 10));
        quietHoursEnabled = ColgramConfig.safeGetBoolean(p, KEY_QUIET_HOURS_ENABLED, false);
        quietStartHour = clampHour(ColgramConfig.safeGetInt(p, KEY_QUIET_START_HOUR, 23));
        quietEndHour = clampHour(ColgramConfig.safeGetInt(p, KEY_QUIET_END_HOUR, 8));
        quietSuppressCompletely = ColgramConfig.safeGetBoolean(p, KEY_QUIET_SUPPRESS_COMPLETELY, false);
        allAccountsNotifications = ColgramConfig.safeGetBoolean(p, KEY_ALL_ACCOUNTS_NOTIFICATIONS, true);
        allAccountsExplicitlySet = p.contains(KEY_ALL_ACCOUNTS_NOTIFICATIONS);
        mutedAccountKeys = parseMutedAccountKeys(ColgramConfig.safeGetString(p, KEY_MUTED_ACCOUNT_KEYS, ""));
    }

    private static void updateKey(SharedPreferences p, String key) {
        switch (key) {
            case KEY_MASTER_ENABLED:
                masterEnabled = ColgramConfig.safeGetBoolean(p, KEY_MASTER_ENABLED, false);
                break;
            case KEY_CAT_DELETED:
                catDeleted = ColgramConfig.safeGetBoolean(p, KEY_CAT_DELETED, true);
                break;
            case KEY_CAT_EDITED:
                catEdited = ColgramConfig.safeGetBoolean(p, KEY_CAT_EDITED, false);
                break;
            case KEY_CAT_DEFENDER:
                catDefender = ColgramConfig.safeGetBoolean(p, KEY_CAT_DEFENDER, true);
                break;
            case KEY_CAT_BYPASS:
                catBypass = ColgramConfig.safeGetBoolean(p, KEY_CAT_BYPASS, true);
                break;
            case KEY_CAT_COLEMAILER:
                catColemailer = ColgramConfig.safeGetBoolean(p, KEY_CAT_COLEMAILER, true);
                break;
            case KEY_CAT_STORAGE:
                catStorage = ColgramConfig.safeGetBoolean(p, KEY_CAT_STORAGE, true);
                break;
            case KEY_CAT_OTA:
                catOta = ColgramConfig.safeGetBoolean(p, KEY_CAT_OTA, true);
                break;
            case KEY_DISPLAY_STYLE:
                displayStyle = clampDisplayStyle(ColgramConfig.safeGetInt(p, KEY_DISPLAY_STYLE, STYLE_DEFAULT));
                break;
            case KEY_SOUND_ENABLED:
                soundEnabled = ColgramConfig.safeGetBoolean(p, KEY_SOUND_ENABLED, true);
                break;
            case KEY_VIBRATION_MODE:
                vibrationMode = clampVibrationMode(ColgramConfig.safeGetInt(p, KEY_VIBRATION_MODE, VIBRATION_SHORT));
                break;
            case KEY_LOCKSCREEN_MODE:
                lockscreenMode = clampLockscreenMode(ColgramConfig.safeGetInt(p, KEY_LOCKSCREEN_MODE, LOCKSCREEN_TITLE_ONLY));
                break;
            case KEY_SHOW_CONTENT_PREVIEW:
                showContentPreview = ColgramConfig.safeGetBoolean(p, KEY_SHOW_CONTENT_PREVIEW, true);
                break;
            case KEY_CHAT_SCOPE:
                chatScope = clampChatScope(ColgramConfig.safeGetInt(p, KEY_CHAT_SCOPE, CHAT_SCOPE_DM_AND_GROUPS));
                break;
            case KEY_IGNORE_MUTED_CHATS:
                ignoreMutedChats = ColgramConfig.safeGetBoolean(p, KEY_IGNORE_MUTED_CHATS, true);
                break;
            case KEY_SUPPRESS_ACTIVE_CHAT:
                suppressInActiveChat = ColgramConfig.safeGetBoolean(p, KEY_SUPPRESS_ACTIVE_CHAT, true);
                break;
            case KEY_IGNORE_SELF_ACTIONS:
                ignoreSelfActions = ColgramConfig.safeGetBoolean(p, KEY_IGNORE_SELF_ACTIONS, true);
                break;
            case KEY_DEFENDER_CRITICAL_ONLY:
                defenderCriticalOnly = ColgramConfig.safeGetBoolean(p, KEY_DEFENDER_CRITICAL_ONLY, false);
                break;
            case KEY_GROUP_NOTIFICATIONS:
                groupNotifications = ColgramConfig.safeGetBoolean(p, KEY_GROUP_NOTIFICATIONS, true);
                break;
            case KEY_COOLDOWN_SECONDS:
                cooldownSeconds = clampCooldownSeconds(ColgramConfig.safeGetInt(p, KEY_COOLDOWN_SECONDS, 10));
                break;
            case KEY_QUIET_HOURS_ENABLED:
                quietHoursEnabled = ColgramConfig.safeGetBoolean(p, KEY_QUIET_HOURS_ENABLED, false);
                break;
            case KEY_QUIET_START_HOUR:
                quietStartHour = clampHour(ColgramConfig.safeGetInt(p, KEY_QUIET_START_HOUR, 23));
                break;
            case KEY_QUIET_END_HOUR:
                quietEndHour = clampHour(ColgramConfig.safeGetInt(p, KEY_QUIET_END_HOUR, 8));
                break;
            case KEY_QUIET_SUPPRESS_COMPLETELY:
                quietSuppressCompletely = ColgramConfig.safeGetBoolean(p, KEY_QUIET_SUPPRESS_COMPLETELY, false);
                break;
            case KEY_ALL_ACCOUNTS_NOTIFICATIONS:
                allAccountsNotifications = ColgramConfig.safeGetBoolean(p, KEY_ALL_ACCOUNTS_NOTIFICATIONS, true);
                allAccountsExplicitlySet = p.contains(KEY_ALL_ACCOUNTS_NOTIFICATIONS);
                break;
            case KEY_MUTED_ACCOUNT_KEYS:
                mutedAccountKeys = parseMutedAccountKeys(ColgramConfig.safeGetString(p, KEY_MUTED_ACCOUNT_KEYS, ""));
                break;
            default:
                break;
        }
    }

    private static int clampDisplayStyle(int style) {
        if (style < STYLE_HEADS_UP || style > STYLE_SILENT) {
            return STYLE_DEFAULT;
        }
        return style;
    }

    private static int clampVibrationMode(int mode) {
        if (mode < VIBRATION_OFF || mode > VIBRATION_LONG) {
            return VIBRATION_SHORT;
        }
        return mode;
    }

    private static int clampLockscreenMode(int mode) {
        if (mode < LOCKSCREEN_FULL || mode > LOCKSCREEN_HIDDEN) {
            return LOCKSCREEN_TITLE_ONLY;
        }
        return mode;
    }

    private static int clampChatScope(int scope) {
        if (scope < CHAT_SCOPE_DM_ONLY || scope > CHAT_SCOPE_ALL) {
            return CHAT_SCOPE_DM_AND_GROUPS;
        }
        return scope;
    }

    private static int clampCooldownSeconds(int seconds) {
        if (seconds < 0) return 0;
        return Math.min(3600, seconds);
    }

    private static int clampHour(int hour) {
        if (hour < 0) return 0;
        if (hour > 23) return 23;
        return hour;
    }

    private static void putBool(String key, boolean value) {
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putBoolean(key, value).apply();
        }
    }

    private static void putInt(String key, int value) {
        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit().putInt(key, value).apply();
        }
    }

    public static boolean isMasterEnabled() {
        return masterEnabled;
    }

    public static void setMasterEnabled(boolean enabled) {
        masterEnabled = enabled;
        putBool(KEY_MASTER_ENABLED, enabled);
    }

    public static boolean isCategoryEnabled(int category) {
        switch (category) {
            case CAT_DELETED:
                return catDeleted;
            case CAT_EDITED:
                return catEdited;
            case CAT_DEFENDER:
                return catDefender;
            case CAT_BYPASS:
                return catBypass;
            case CAT_COLEMAILER:
                return catColemailer;
            case CAT_STORAGE:
                return catStorage;
            case CAT_OTA:
                return catOta;
            default:
                return false;
        }
    }

    public static void setCategoryEnabled(int category, boolean enabled) {
        switch (category) {
            case CAT_DELETED:
                catDeleted = enabled;
                putBool(KEY_CAT_DELETED, enabled);
                break;
            case CAT_EDITED:
                catEdited = enabled;
                putBool(KEY_CAT_EDITED, enabled);
                break;
            case CAT_DEFENDER:
                catDefender = enabled;
                putBool(KEY_CAT_DEFENDER, enabled);
                break;
            case CAT_BYPASS:
                catBypass = enabled;
                putBool(KEY_CAT_BYPASS, enabled);
                break;
            case CAT_COLEMAILER:
                catColemailer = enabled;
                putBool(KEY_CAT_COLEMAILER, enabled);
                break;
            case CAT_STORAGE:
                catStorage = enabled;
                putBool(KEY_CAT_STORAGE, enabled);
                break;
            case CAT_OTA:
                catOta = enabled;
                putBool(KEY_CAT_OTA, enabled);
                break;
            default:
                break;
        }
    }

    public static int getEnabledCategoryCount() {
        int count = 0;
        for (int cat = CAT_DELETED; cat <= CAT_OTA; cat++) {
            if (isCategoryEnabled(cat)) {
                count++;
            }
        }
        return count;
    }

    public static int getDisplayStyle() {
        return displayStyle;
    }

    public static void setDisplayStyle(int style) {
        int v = clampDisplayStyle(style);
        displayStyle = v;
        putInt(KEY_DISPLAY_STYLE, v);
    }

    public static boolean isSoundEnabled() {
        return soundEnabled;
    }

    public static void setSoundEnabled(boolean enabled) {
        soundEnabled = enabled;
        putBool(KEY_SOUND_ENABLED, enabled);
    }

    public static int getVibrationMode() {
        return vibrationMode;
    }

    public static void setVibrationMode(int mode) {
        int v = clampVibrationMode(mode);
        vibrationMode = v;
        putInt(KEY_VIBRATION_MODE, v);
    }

    /** Returns a fresh vibration pattern array (empty array when mode is VIBRATION_OFF). */
    public static long[] getVibrationPattern(int mode) {
        switch (clampVibrationMode(mode)) {
            case VIBRATION_OFF:
                return new long[0];
            case VIBRATION_DOUBLE:
                return new long[]{0L, 120L, 90L, 120L};
            case VIBRATION_LONG:
                return new long[]{0L, 380L};
            case VIBRATION_SHORT:
            default:
                return new long[]{0L, 120L};
        }
    }

    public static int getLockscreenMode() {
        return lockscreenMode;
    }

    public static void setLockscreenMode(int mode) {
        int v = clampLockscreenMode(mode);
        lockscreenMode = v;
        putInt(KEY_LOCKSCREEN_MODE, v);
    }

    public static boolean isShowContentPreview() {
        return showContentPreview;
    }

    public static void setShowContentPreview(boolean enabled) {
        showContentPreview = enabled;
        putBool(KEY_SHOW_CONTENT_PREVIEW, enabled);
    }

    public static int getChatScope() {
        return chatScope;
    }

    public static void setChatScope(int scope) {
        int v = clampChatScope(scope);
        chatScope = v;
        putInt(KEY_CHAT_SCOPE, v);
    }

    public static boolean isIgnoreMutedChats() {
        return ignoreMutedChats;
    }

    public static void setIgnoreMutedChats(boolean enabled) {
        ignoreMutedChats = enabled;
        putBool(KEY_IGNORE_MUTED_CHATS, enabled);
    }

    public static boolean isSuppressInActiveChat() {
        return suppressInActiveChat;
    }

    public static void setSuppressInActiveChat(boolean enabled) {
        suppressInActiveChat = enabled;
        putBool(KEY_SUPPRESS_ACTIVE_CHAT, enabled);
    }

    public static boolean isIgnoreSelfActions() {
        return ignoreSelfActions;
    }

    public static void setIgnoreSelfActions(boolean enabled) {
        ignoreSelfActions = enabled;
        putBool(KEY_IGNORE_SELF_ACTIONS, enabled);
    }

    public static boolean isDefenderCriticalOnly() {
        return defenderCriticalOnly;
    }

    public static void setDefenderCriticalOnly(boolean enabled) {
        defenderCriticalOnly = enabled;
        putBool(KEY_DEFENDER_CRITICAL_ONLY, enabled);
    }

    public static boolean isGroupNotifications() {
        return groupNotifications;
    }

    public static void setGroupNotifications(boolean enabled) {
        groupNotifications = enabled;
        putBool(KEY_GROUP_NOTIFICATIONS, enabled);
    }

    public static int getCooldownSeconds() {
        return cooldownSeconds;
    }

    public static void setCooldownSeconds(int seconds) {
        int v = clampCooldownSeconds(seconds);
        cooldownSeconds = v;
        putInt(KEY_COOLDOWN_SECONDS, v);
    }

    public static boolean isQuietHoursEnabled() {
        return quietHoursEnabled;
    }

    public static void setQuietHoursEnabled(boolean enabled) {
        quietHoursEnabled = enabled;
        putBool(KEY_QUIET_HOURS_ENABLED, enabled);
    }

    public static int getQuietStartHour() {
        return quietStartHour;
    }

    public static void setQuietStartHour(int hour) {
        int v = clampHour(hour);
        quietStartHour = v;
        putInt(KEY_QUIET_START_HOUR, v);
    }

    public static int getQuietEndHour() {
        return quietEndHour;
    }

    public static void setQuietEndHour(int hour) {
        int v = clampHour(hour);
        quietEndHour = v;
        putInt(KEY_QUIET_END_HOUR, v);
    }

    public static boolean isQuietSuppressCompletely() {
        return quietSuppressCompletely;
    }

    public static void setQuietSuppressCompletely(boolean suppress) {
        quietSuppressCompletely = suppress;
        putBool(KEY_QUIET_SUPPRESS_COMPLETELY, suppress);
    }

    private static Set<String> parseMutedAccountKeys(String csv) {
        if (csv == null) {
            return Collections.emptySet();
        }
        String trimmed = csv.trim();
        if (trimmed.isEmpty()) {
            return Collections.emptySet();
        }
        TreeSet<String> out = new TreeSet<>();
        String[] parts = trimmed.split(",");
        for (String part : parts) {
            String token = part == null ? "" : part.trim();
            if (!token.isEmpty()) {
                out.add(token);
            }
        }
        return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
    }

    private static String serializeMutedAccountKeys(Set<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return "";
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String k : keys) {
            if (k != null) {
                String t = k.trim();
                if (!t.isEmpty()) {
                    sorted.add(t);
                }
            }
        }
        if (sorted.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String k : sorted) {
            if (!first) {
                sb.append(',');
            }
            sb.append(k);
            first = false;
        }
        return sb.toString();
    }

    public static boolean isAllAccountsNotificationsEnabled() {
        return allAccountsNotifications;
    }

    public static void setAllAccountsNotificationsEnabled(boolean enabled) {
        synchronized (ColgramNotificationPrefs.class) {
            allAccountsNotifications = enabled;
            allAccountsExplicitlySet = true;
            putBool(KEY_ALL_ACCOUNTS_NOTIFICATIONS, enabled);
        }
    }

    /**
     * One-time migration from legacy Telegram Notifications.xml "AllAccounts" key.
     * Imports legacy value only if {@link #KEY_ALL_ACCOUNTS_NOTIFICATIONS} has never been stored.
     */
    public static void syncAllAccountsFromLegacy(boolean legacyAllAccounts) {
        synchronized (ColgramNotificationPrefs.class) {
            SharedPreferences sp = prefs;
            if (sp != null) {
                if (!sp.contains(KEY_ALL_ACCOUNTS_NOTIFICATIONS)) {
                    allAccountsNotifications = legacyAllAccounts;
                    allAccountsExplicitlySet = true;
                    sp.edit().putBoolean(KEY_ALL_ACCOUNTS_NOTIFICATIONS, legacyAllAccounts).apply();
                } else {
                    allAccountsNotifications = ColgramConfig.safeGetBoolean(sp, KEY_ALL_ACCOUNTS_NOTIFICATIONS, true);
                    allAccountsExplicitlySet = true;
                }
            } else if (!allAccountsExplicitlySet) {
                allAccountsNotifications = legacyAllAccounts;
                allAccountsExplicitlySet = true;
            }
        }
    }

    public static boolean isAccountNotificationsEnabled(long userId, int slot) {
        String key = ColgramAccountVaultPolicy.stableAccountKey(userId, slot);
        return !mutedAccountKeys.contains(key);
    }

    public static void setAccountNotificationsEnabled(long userId, int slot, boolean enabled) {
        String key = ColgramAccountVaultPolicy.stableAccountKey(userId, slot);
        synchronized (MUTED_ACCOUNTS_LOCK) {
            TreeSet<String> next = new TreeSet<>(mutedAccountKeys);
            if (enabled) {
                next.remove(key);
                if (userId > 0L) {
                    next.remove(ColgramAccountVaultPolicy.stableAccountKey(0L, slot));
                }
            } else {
                next.add(key);
            }
            Set<String> immutable = next.isEmpty()
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(next);
            mutedAccountKeys = immutable;
            SharedPreferences sp = prefs;
            if (sp != null) {
                String serialized = serializeMutedAccountKeys(immutable);
                if (serialized.isEmpty()) {
                    sp.edit().remove(KEY_MUTED_ACCOUNT_KEYS).apply();
                } else {
                    sp.edit().putString(KEY_MUTED_ACCOUNT_KEYS, serialized).apply();
                }
            }
        }
    }

    public static Set<String> getMutedAccountKeys() {
        return mutedAccountKeys;
    }

    public static int getMutedAccountsCount() {
        return mutedAccountKeys.size();
    }

    /**
     * Pure-JVM account notification policy evaluator:
     * individual OFF always wins (strict mute); otherwise allowed when AllAccounts is ON
     * or this account is the currently selected account.
     */
    public static boolean isAccountAllowedToNotify(
            boolean allAccountsEnabled,
            boolean isSelectedAccount,
            boolean accountIndividuallyEnabled) {
        if (!accountIndividuallyEnabled) {
            return false;
        }
        return allAccountsEnabled || isSelectedAccount;
    }

    /** Evaluates whether notifications are permitted for {@code account} against stored preferences. */
    public static boolean shouldAllowAccountNotifications(
            int account,
            int selectedAccount,
            long accountUserId) {
        boolean isSelected = account == selectedAccount;
        boolean accountEnabled = isAccountNotificationsEnabled(accountUserId, account);
        return isAccountAllowedToNotify(allAccountsNotifications, isSelected, accountEnabled);
    }

    /** Concise Russian multi-account notification summary for settings screens. */
    public static String formatAccountsSummary() {
        int muted = getMutedAccountsCount();
        if (!allAccountsNotifications) {
            return muted > 0 ? ("Только текущий · откл: " + muted) : "Только текущий";
        }
        if (muted > 0) {
            return "Откл: " + muted;
        }
        return "Все аккаунты";
    }

    /**
     * Pure-JVM helper checking if {@code hourOfDay} (0..23) falls within the quiet-hours window
     * [startHour, endHour). Handles midnight wraparound (start > end), same-day (start < end),
     * and full 24h quiet window (start == end).
     */
    public static boolean isInQuietHours(int hourOfDay, boolean enabled, int startHour, int endHour) {
        if (!enabled) {
            return false;
        }
        int h = Math.floorMod(hourOfDay, 24);
        int s = Math.floorMod(startHour, 24);
        int e = Math.floorMod(endHour, 24);
        if (s == e) {
            return true;
        }
        if (s < e) {
            return h >= s && h < e;
        }
        return h >= s || h < e;
    }

    public static boolean isChatCategory(int category) {
        return category == CAT_DELETED || category == CAT_EDITED;
    }

    /**
     * Pure-JVM policy evaluator using current stored preferences.
     * Checks master switch, category toggle, Defender critical threshold, chat scope
     * (DM vs group vs channel), muted chats, active dialog suppression, self actions,
     * quiet hours (suppress vs downgrade to silent), and per-category cooldown.
     */
    public static Decision evaluate(
            int category,
            boolean critical,
            long dialogId,
            boolean isMuted,
            boolean isChannel,
            boolean isSelfAction,
            long activeDialogId,
            int hourOfDay,
            long nowMs,
            long lastCategoryPostMs) {
        if (!masterEnabled) {
            return Decision.blocked("master_disabled");
        }
        if (!isCategoryEnabled(category)) {
            return Decision.blocked("category_disabled");
        }
        if (category == CAT_DEFENDER && defenderCriticalOnly && !critical) {
            return Decision.blocked("defender_non_critical");
        }
        if (isChatCategory(category)) {
            if (ignoreSelfActions && isSelfAction) {
                return Decision.blocked("self_action");
            }
            if (suppressInActiveChat && dialogId != 0L && activeDialogId != 0L && dialogId == activeDialogId) {
                return Decision.blocked("active_chat");
            }
            if (ignoreMutedChats && isMuted) {
                return Decision.blocked("muted_chat");
            }
            int scope = clampChatScope(chatScope);
            if (isChannel) {
                if (scope != CHAT_SCOPE_ALL) {
                    return Decision.blocked("chat_scope_channel");
                }
            } else if (dialogId < 0L) {
                if (scope == CHAT_SCOPE_DM_ONLY) {
                    return Decision.blocked("chat_scope_group");
                }
            }
        }
        long cooldownMs = Math.max(0, cooldownSeconds) * 1000L;
        if (cooldownMs > 0L && lastCategoryPostMs > 0L
                && nowMs >= lastCategoryPostMs && (nowMs - lastCategoryPostMs) < cooldownMs) {
            return Decision.blocked("cooldown");
        }
        boolean inQuiet = isInQuietHours(hourOfDay, quietHoursEnabled, quietStartHour, quietEndHour);
        if (inQuiet) {
            if (quietSuppressCompletely) {
                return Decision.blocked("quiet_hours_suppressed");
            }
            return Decision.allow(STYLE_SILENT, false, VIBRATION_OFF, "quiet_hours_silent");
        }
        int style = clampDisplayStyle(displayStyle);
        if (style == STYLE_SILENT) {
            return Decision.allow(STYLE_SILENT, false, VIBRATION_OFF, "style_silent");
        }
        return Decision.allow(style, soundEnabled, clampVibrationMode(vibrationMode), "ok");
    }

    /** Redacts or clips body text according to the user's content-preview privacy preference. */
    public static String redactBodyForPreview(int category, String rawBody, boolean allowPreview) {
        if (!allowPreview) {
            switch (category) {
                case CAT_DELETED:
                    return "Текст удалённого сообщения скрыт настройкой приватности";
                case CAT_EDITED:
                    return "Текст правок скрыт настройкой приватности";
                default:
                    return "Подробности скрыты — откройте Colgram";
            }
        }
        if (rawBody == null) {
            return "";
        }
        String trimmed = rawBody.trim();
        if (trimmed.length() > MAX_PREVIEW_CHARS) {
            return trimmed.substring(0, MAX_PREVIEW_CHARS - 1).trim() + "…";
        }
        return trimmed;
    }

    /** Resolves lockscreen-visible text according to {@code lockscreenMode}. */
    public static String resolvePublicLockscreenText(int mode, String body) {
        switch (clampLockscreenMode(mode)) {
            case LOCKSCREEN_FULL:
                return body == null ? "" : body;
            case LOCKSCREEN_HIDDEN:
                return "";
            case LOCKSCREEN_TITLE_ONLY:
            default:
                return "Новое событие Colgram";
        }
    }

    public static String getDisplayStyleLabel(int style) {
        switch (clampDisplayStyle(style)) {
            case STYLE_HEADS_UP:
                return "Всплывающие";
            case STYLE_SILENT:
                return "Тихие";
            case STYLE_DEFAULT:
            default:
                return "Обычные";
        }
    }

    public static String getVibrationLabel(int mode) {
        switch (clampVibrationMode(mode)) {
            case VIBRATION_OFF:
                return "Выкл";
            case VIBRATION_DOUBLE:
                return "Двойная";
            case VIBRATION_LONG:
                return "Длинная";
            case VIBRATION_SHORT:
            default:
                return "Короткая";
        }
    }

    public static String getLockscreenLabel(int mode) {
        switch (clampLockscreenMode(mode)) {
            case LOCKSCREEN_FULL:
                return "Полный текст";
            case LOCKSCREEN_HIDDEN:
                return "Скрыть";
            case LOCKSCREEN_TITLE_ONLY:
            default:
                return "Только заголовок";
        }
    }

    public static String getChatScopeLabel(int scope) {
        switch (clampChatScope(scope)) {
            case CHAT_SCOPE_DM_ONLY:
                return "Только ЛС";
            case CHAT_SCOPE_ALL:
                return "Все чаты";
            case CHAT_SCOPE_DM_AND_GROUPS:
            default:
                return "ЛС и группы";
        }
    }

    public static String getCooldownLabel(int seconds) {
        int s = clampCooldownSeconds(seconds);
        if (s == 0) return "Без задержки";
        if (s < 60) return s + " сек";
        if (s % 60 == 0) return (s / 60) + " мин";
        return s + " сек";
    }

    public static String formatHour(int hour) {
        return String.format(Locale.US, "%02d:00", Math.floorMod(hour, 24));
    }

    /** Concise Russian status line for settings rows (e.g. "Выкл" or "Вкл · 6/7 · Обычные"). */
    public static String formatSummary() {
        if (!masterEnabled) {
            return "Выкл";
        }
        return "Вкл · " + getEnabledCategoryCount() + "/" + TOTAL_CATEGORIES
                + " · " + getDisplayStyleLabel(displayStyle);
    }

    /** Restores every notification setting back to clean defaults (in memory and SharedPreferences). */
    public static void resetToDefaults() {
        masterEnabled = false;
        catDeleted = true;
        catEdited = false;
        catDefender = true;
        catBypass = true;
        catColemailer = true;
        catStorage = true;
        catOta = true;
        displayStyle = STYLE_DEFAULT;
        soundEnabled = true;
        vibrationMode = VIBRATION_SHORT;
        lockscreenMode = LOCKSCREEN_TITLE_ONLY;
        showContentPreview = true;
        chatScope = CHAT_SCOPE_DM_AND_GROUPS;
        ignoreMutedChats = true;
        suppressInActiveChat = true;
        ignoreSelfActions = true;
        defenderCriticalOnly = false;
        groupNotifications = true;
        cooldownSeconds = 10;
        quietHoursEnabled = false;
        quietStartHour = 23;
        quietEndHour = 8;
        quietSuppressCompletely = false;

        SharedPreferences sp = prefs;
        if (sp != null) {
            sp.edit()
                    .remove(KEY_MASTER_ENABLED)
                    .remove(KEY_CAT_DELETED)
                    .remove(KEY_CAT_EDITED)
                    .remove(KEY_CAT_DEFENDER)
                    .remove(KEY_CAT_BYPASS)
                    .remove(KEY_CAT_COLEMAILER)
                    .remove(KEY_CAT_STORAGE)
                    .remove(KEY_CAT_OTA)
                    .remove(KEY_DISPLAY_STYLE)
                    .remove(KEY_SOUND_ENABLED)
                    .remove(KEY_VIBRATION_MODE)
                    .remove(KEY_LOCKSCREEN_MODE)
                    .remove(KEY_SHOW_CONTENT_PREVIEW)
                    .remove(KEY_CHAT_SCOPE)
                    .remove(KEY_IGNORE_MUTED_CHATS)
                    .remove(KEY_SUPPRESS_ACTIVE_CHAT)
                    .remove(KEY_IGNORE_SELF_ACTIONS)
                    .remove(KEY_DEFENDER_CRITICAL_ONLY)
                    .remove(KEY_GROUP_NOTIFICATIONS)
                    .remove(KEY_COOLDOWN_SECONDS)
                    .remove(KEY_QUIET_HOURS_ENABLED)
                    .remove(KEY_QUIET_START_HOUR)
                    .remove(KEY_QUIET_END_HOUR)
                    .remove(KEY_QUIET_SUPPRESS_COMPLETELY)
                    .apply();
        }
    }

    /** Test-only reset detaching SharedPreferences and restoring default volatile state. */
    public static void resetForTest() {
        synchronized (ColgramNotificationPrefs.class) {
            prefs = null;
            allAccountsNotifications = true;
            allAccountsExplicitlySet = false;
        }
        synchronized (MUTED_ACCOUNTS_LOCK) {
            mutedAccountKeys = Collections.emptySet();
        }
        resetToDefaults();
    }
}
