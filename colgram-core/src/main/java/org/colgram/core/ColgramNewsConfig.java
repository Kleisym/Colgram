package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ColgramNewsConfig — Persistent preferences and pure feed-engine logic for
 * Telegram Premium-style "Новости" (ColgramNewsFeedActivity).
 *
 * Strictly zero org.telegram.* imports so colgram-core compiles cleanly before
 * TMessagesProj and pure logic methods can be verified directly on the JVM.
 */
public final class ColgramNewsConfig {

    public static final int TAB_FOR_YOU = 0;
    public static final int TAB_ADDED = 1;

    public static final String PREFS_NAME = "colgram_news_prefs_v1";
    private static final String KEY_COMPACT_MODE = "compact_mode";
    private static final String KEY_DEFAULT_TAB = "default_tab";
    private static final String KEY_AUTO_TRANSLATE = "auto_translate";
    private static final String KEY_TRANSLATE_BANNER_DISMISSED = "translate_banner_dismissed";
    private static final String KEY_SHOW_CHANNEL_STRIP = "show_channel_strip";
    private static final String KEY_ADDED_CHANNELS = "added_channel_ids";
    private static final String KEY_ADDED_FILTER_CUSTOM = "added_filter_custom";
    private static final String KEY_HIDDEN_CHANNELS = "hidden_channel_ids";
    private static final String KEY_BOOKMARKS = "bookmarked_post_keys";
    private static final String KEY_HIDE_MUTED_CHANNELS = "hide_muted_channels";
    private static final String KEY_SHOW_ARCHIVED_CHANNELS = "show_archived_channels";
    private static final String KEY_SELECTED_FOLDER_ID = "selected_folder_id";

    /** Selected folder sentinel values for Sliders / Telegram Folders integration. */
    public static final int FOLDER_ALL = 0;
    public static final int FOLDER_ARCHIVED = -2;

    /** Shared per-account flood-wait deadlines (elapsedRealtime ms) across all News RPC subsystems. */
    private static final ConcurrentHashMap<Integer, Long> ACCOUNT_FLOOD_WAIT_UNTIL_MS = new ConcurrentHashMap<>();

    /** Telegram ConnectionsManager states where RPC requests can succeed immediately. */
    public static final int CONNECTION_STATE_CONNECTED = 3;
    public static final int CONNECTION_STATE_UPDATING = 5;

    private static final String[] RU_MONTHS_SHORT = {
            "янв.", "фев.", "мар.", "апр.", "мая", "июн.",
            "июл.", "авг.", "сен.", "окт.", "ноя.", "дек."
    };

    private static final String[] EN_MONTHS_SHORT = {
            "Jan", "Feb", "Mar", "Apr", "May", "Jun",
            "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    };

    private static final AtomicLong CACHE_EPOCH = new AtomicLong(1L);
    private static volatile SharedPreferences cachedPrefs;
    private static volatile boolean cacheLoaded;
    private static volatile boolean cachedCompactMode = true;
    private static volatile int cachedDefaultTab = TAB_FOR_YOU;
    private static volatile boolean cachedAutoTranslate;
    private static volatile boolean cachedTranslateBannerDismissed;
    private static volatile boolean cachedShowChannelStrip;
    private static volatile boolean cachedAddedFilterCustom;
    private static volatile boolean cachedHideMutedChannels;
    private static volatile boolean cachedShowArchivedChannels;
    private static volatile int cachedSelectedFolderId = FOLDER_ALL;
    private static volatile Set<Long> cachedAddedChannels = Collections.emptySet();
    private static volatile Set<Long> cachedHiddenChannels = Collections.emptySet();
    private static volatile Set<String> cachedBookmarkedKeys = Collections.emptySet();

    private ColgramNewsConfig() {}

    private static SharedPreferences prefs(Context ctx) {
        SharedPreferences cached = cachedPrefs;
        if (cached != null) {
            return cached;
        }
        if (ctx == null) {
            return null;
        }
        synchronized (ColgramNewsConfig.class) {
            if (cachedPrefs != null) {
                return cachedPrefs;
            }
            Context app = ctx.getApplicationContext();
            SharedPreferences sp = (app != null ? app : ctx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (sp != null) {
                loadCacheLocked(sp);
                cachedPrefs = sp;
            }
            return sp;
        }
    }

    private static boolean safeGetBoolean(SharedPreferences sp, String key, boolean defValue) {
        if (sp == null) return defValue;
        try {
            return sp.getBoolean(key, defValue);
        } catch (ClassCastException ignored) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored2) {}
            return defValue;
        }
    }

    private static int safeGetInt(SharedPreferences sp, String key, int defValue) {
        if (sp == null) return defValue;
        try {
            return sp.getInt(key, defValue);
        } catch (ClassCastException ignored) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored2) {}
            return defValue;
        }
    }

    private static String safeGetString(SharedPreferences sp, String key, String defValue) {
        if (sp == null) return defValue;
        try {
            return sp.getString(key, defValue);
        } catch (ClassCastException ignored) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored2) {}
            return defValue;
        }
    }

    private static Set<String> safeGetStringSet(SharedPreferences sp, String key, Set<String> defValue) {
        if (sp == null) return defValue;
        try {
            return sp.getStringSet(key, defValue);
        } catch (ClassCastException ignored) {
            try { sp.edit().remove(key).apply(); } catch (Throwable ignored2) {}
            return defValue;
        }
    }

    private static void loadCacheLocked(SharedPreferences sp) {
        cachedCompactMode = safeGetBoolean(sp, KEY_COMPACT_MODE, true);
        int tab = safeGetInt(sp, KEY_DEFAULT_TAB, TAB_FOR_YOU);
        cachedDefaultTab = tab == TAB_ADDED ? TAB_ADDED : TAB_FOR_YOU;
        cachedAutoTranslate = safeGetBoolean(sp, KEY_AUTO_TRANSLATE, false);
        cachedTranslateBannerDismissed = safeGetBoolean(sp, KEY_TRANSLATE_BANNER_DISMISSED, false);
        cachedShowChannelStrip = safeGetBoolean(sp, KEY_SHOW_CHANNEL_STRIP, false);
        cachedAddedFilterCustom = safeGetBoolean(sp, KEY_ADDED_FILTER_CUSTOM, false);
        cachedHideMutedChannels = safeGetBoolean(sp, KEY_HIDE_MUTED_CHANNELS, false);
        cachedShowArchivedChannels = safeGetBoolean(sp, KEY_SHOW_ARCHIVED_CHANNELS, false);
        cachedSelectedFolderId = safeGetInt(sp, KEY_SELECTED_FOLDER_ID, FOLDER_ALL);
        cachedAddedChannels = Collections.unmodifiableSet(readLongSet(sp, KEY_ADDED_CHANNELS));
        cachedHiddenChannels = Collections.unmodifiableSet(readLongSet(sp, KEY_HIDDEN_CHANNELS));
        Set<String> storedBookmarks = safeGetStringSet(sp, KEY_BOOKMARKS, null);
        cachedBookmarkedKeys = storedBookmarks != null
                ? Collections.unmodifiableSet(new HashSet<>(storedBookmarks))
                : Collections.emptySet();
        cacheLoaded = true;
    }

    private static boolean ensureCache(Context ctx) {
        if (cacheLoaded) {
            return true;
        }
        return prefs(ctx) != null && cacheLoaded;
    }

    /** Pure-JVM test reset for cached SharedPreferences and in-memory preference fields. */
    public static void resetForTest() {
        synchronized (ColgramNewsConfig.class) {
            cachedPrefs = null;
            cacheLoaded = false;
            cachedCompactMode = true;
            cachedDefaultTab = TAB_FOR_YOU;
            cachedAutoTranslate = false;
            cachedTranslateBannerDismissed = false;
            cachedShowChannelStrip = false;
            cachedAddedFilterCustom = false;
            cachedHideMutedChannels = false;
            cachedShowArchivedChannels = false;
            cachedSelectedFolderId = FOLDER_ALL;
            cachedAddedChannels = Collections.emptySet();
            cachedHiddenChannels = Collections.emptySet();
            cachedBookmarkedKeys = Collections.emptySet();
        }
    }

    public static boolean isCompactMode(Context ctx) {
        if (!ensureCache(ctx)) {
            return true;
        }
        return cachedCompactMode;
    }

    public static void setCompactMode(Context ctx, boolean compact) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedCompactMode = compact;
            sp.edit().putBoolean(KEY_COMPACT_MODE, compact).apply();
        }
    }

    public static int getDefaultTab(Context ctx) {
        if (!ensureCache(ctx)) {
            return TAB_FOR_YOU;
        }
        return cachedDefaultTab;
    }

    public static void setDefaultTab(Context ctx, int tab) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            int normalized = tab == TAB_ADDED ? TAB_ADDED : TAB_FOR_YOU;
            cachedDefaultTab = normalized;
            sp.edit().putInt(KEY_DEFAULT_TAB, normalized).apply();
        }
    }

    public static boolean isAutoTranslateEnabled(Context ctx) {
        if (!ensureCache(ctx)) {
            return false;
        }
        return cachedAutoTranslate;
    }

    public static void setAutoTranslateEnabled(Context ctx, boolean enabled) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedAutoTranslate = enabled;
            sp.edit().putBoolean(KEY_AUTO_TRANSLATE, enabled).apply();
        }
    }

    public static boolean isTranslateBannerDismissed(Context ctx) {
        if (!ensureCache(ctx)) {
            return false;
        }
        return cachedTranslateBannerDismissed;
    }

    public static void setTranslateBannerDismissed(Context ctx, boolean dismissed) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedTranslateBannerDismissed = dismissed;
            sp.edit().putBoolean(KEY_TRANSLATE_BANNER_DISMISSED, dismissed).apply();
        }
    }

    public static boolean isChannelStripVisible(Context ctx) {
        if (!ensureCache(ctx)) {
            return false;
        }
        return cachedShowChannelStrip;
    }

    public static void setChannelStripVisible(Context ctx, boolean visible) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedShowChannelStrip = visible;
            sp.edit().putBoolean(KEY_SHOW_CHANNEL_STRIP, visible).apply();
        }
    }

    public static Set<Long> getAddedChannels(Context ctx) {
        if (!ensureCache(ctx)) {
            return new HashSet<>();
        }
        return new HashSet<>(cachedAddedChannels);
    }

    public static boolean isChannelAdded(Context ctx, long dialogId) {
        if (dialogId == 0L || !ensureCache(ctx)) {
            return false;
        }
        return cachedAddedChannels.contains(dialogId);
    }

    public static void setChannelAdded(Context ctx, long dialogId, boolean added) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null || dialogId == 0L) {
            return;
        }
        synchronized (ColgramNewsConfig.class) {
            Set<Long> cur = new HashSet<>(cachedAddedChannels);
            if (added) {
                cur.add(dialogId);
            } else {
                cur.remove(dialogId);
            }
            cachedAddedChannels = cur.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(cur);
            writeLongSet(sp, KEY_ADDED_CHANNELS, cur);
        }
    }

    public static void setAddedChannels(Context ctx, Set<Long> dialogIds) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null) {
            return;
        }
        synchronized (ColgramNewsConfig.class) {
            Set<Long> next = new HashSet<>();
            if (dialogIds != null) {
                for (Long v : dialogIds) {
                    if (v != null && v != 0L) {
                        next.add(v);
                    }
                }
            }
            cachedAddedChannels = next.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(next);
            writeLongSet(sp, KEY_ADDED_CHANNELS, next);
        }
    }

    public static boolean isAddedFilterCustom(Context ctx) {
        if (!ensureCache(ctx)) {
            return false;
        }
        return cachedAddedFilterCustom || !cachedAddedChannels.isEmpty();
    }

    public static void setAddedFilterCustom(Context ctx, boolean custom) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedAddedFilterCustom = custom;
            sp.edit().putBoolean(KEY_ADDED_FILTER_CUSTOM, custom).apply();
        }
    }

    public static Set<Long> getHiddenChannels(Context ctx) {
        if (!ensureCache(ctx)) {
            return new HashSet<>();
        }
        return new HashSet<>(cachedHiddenChannels);
    }

    public static boolean isChannelHidden(Context ctx, long dialogId) {
        if (dialogId == 0L || !ensureCache(ctx)) {
            return false;
        }
        return cachedHiddenChannels.contains(dialogId);
    }

    public static void setChannelHidden(Context ctx, long dialogId, boolean hidden) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null || dialogId == 0L) {
            return;
        }
        synchronized (ColgramNewsConfig.class) {
            Set<Long> cur = new HashSet<>(cachedHiddenChannels);
            if (hidden) {
                cur.add(dialogId);
            } else {
                cur.remove(dialogId);
            }
            cachedHiddenChannels = cur.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(cur);
            writeLongSet(sp, KEY_HIDDEN_CHANNELS, cur);
        }
    }

    public static void clearHiddenChannels(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            synchronized (ColgramNewsConfig.class) {
                cachedHiddenChannels = Collections.emptySet();
                sp.edit().remove(KEY_HIDDEN_CHANNELS).apply();
            }
        }
    }

    public static Set<String> getBookmarkedKeys(Context ctx) {
        if (!ensureCache(ctx)) {
            return new HashSet<>();
        }
        return new HashSet<>(cachedBookmarkedKeys);
    }

    public static boolean isPostBookmarked(Context ctx, String postKey) {
        if (postKey == null || postKey.isEmpty() || !ensureCache(ctx)) {
            return false;
        }
        return cachedBookmarkedKeys.contains(postKey);
    }

    public static boolean togglePostBookmarked(Context ctx, String postKey) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null || postKey == null || postKey.isEmpty()) {
            return false;
        }
        synchronized (ColgramNewsConfig.class) {
            Set<String> cur = new HashSet<>(cachedBookmarkedKeys);
            boolean nowBookmarked;
            if (cur.contains(postKey)) {
                cur.remove(postKey);
                nowBookmarked = false;
            } else {
                if (cur.size() >= 300) {
                    cur.remove(cur.iterator().next());
                }
                cur.add(postKey);
                nowBookmarked = true;
            }
            cachedBookmarkedKeys = cur.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(cur);
            sp.edit().putStringSet(KEY_BOOKMARKS, new HashSet<>(cur)).apply();
            return nowBookmarked;
        }
    }

    public static void clearBookmarks(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            synchronized (ColgramNewsConfig.class) {
                cachedBookmarkedKeys = Collections.emptySet();
                sp.edit().remove(KEY_BOOKMARKS).apply();
            }
        }
    }

    public static boolean isHideMutedChannels(Context ctx) {
        if (!ensureCache(ctx)) {
            return false;
        }
        return cachedHideMutedChannels;
    }

    public static void setHideMutedChannels(Context ctx, boolean hideMuted) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedHideMutedChannels = hideMuted;
            sp.edit().putBoolean(KEY_HIDE_MUTED_CHANNELS, hideMuted).apply();
        }
    }

    public static boolean isShowArchivedChannels(Context ctx) {
        if (!ensureCache(ctx)) {
            return false;
        }
        return cachedShowArchivedChannels;
    }

    public static void setShowArchivedChannels(Context ctx, boolean showArchived) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedShowArchivedChannels = showArchived;
            sp.edit().putBoolean(KEY_SHOW_ARCHIVED_CHANNELS, showArchived).apply();
        }
    }

    public static int getSelectedFolderId(Context ctx) {
        if (!ensureCache(ctx)) {
            return FOLDER_ALL;
        }
        return cachedSelectedFolderId;
    }

    public static void setSelectedFolderId(Context ctx, int folderId) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            cachedSelectedFolderId = folderId;
            sp.edit().putInt(KEY_SELECTED_FOLDER_ID, folderId).apply();
        }
    }

    public static long recordFloodWait(int account, long nowElapsedMs, int floodSeconds) {
        if (floodSeconds <= 0) {
            return getFloodWaitUntilMs(account);
        }
        int clamped = Math.max(1, Math.min(floodSeconds, 300));
        long nextUntil = nowElapsedMs + clamped * 1000L;
        while (true) {
            Long prev = ACCOUNT_FLOOD_WAIT_UNTIL_MS.get(account);
            if (prev != null && prev >= nextUntil) {
                return prev;
            }
            if (prev == null) {
                if (ACCOUNT_FLOOD_WAIT_UNTIL_MS.putIfAbsent(account, nextUntil) == null) {
                    return nextUntil;
                }
            } else if (ACCOUNT_FLOOD_WAIT_UNTIL_MS.replace(account, prev, nextUntil)) {
                return nextUntil;
            }
        }
    }

    public static long getFloodWaitUntilMs(int account) {
        Long until = ACCOUNT_FLOOD_WAIT_UNTIL_MS.get(account);
        return until != null ? until : 0L;
    }

    public static boolean isFloodWaitActive(int account, long nowElapsedMs) {
        return getFloodWaitUntilMs(account) > nowElapsedMs;
    }

    public static void clearFloodWait(int account) {
        ACCOUNT_FLOOD_WAIT_UNTIL_MS.remove(account);
    }

    public static long getCacheEpoch() {
        return CACHE_EPOCH.get();
    }

    public static long bumpCacheEpoch() {
        return CACHE_EPOCH.incrementAndGet();
    }

    private static Set<Long> readLongSet(SharedPreferences sp, String key) {
        Set<Long> out = new HashSet<>();
        if (sp == null) {
            return out;
        }
        String raw = safeGetString(sp, key, "");
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        int start = 0;
        int len = raw.length();
        while (start < len) {
            int comma = raw.indexOf(',', start);
            int end = comma >= 0 ? comma : len;
            if (end > start) {
                try {
                    long v = Long.parseLong(raw.substring(start, end).trim());
                    if (v != 0L) {
                        out.add(v);
                    }
                } catch (NumberFormatException ignored) {}
            }
            start = end + 1;
        }
        return out;
    }

    private static void writeLongSet(SharedPreferences sp, String key, Set<Long> values) {
        if (values == null || values.isEmpty()) {
            sp.edit().remove(key).apply();
            return;
        }
        StringBuilder sb = new StringBuilder(values.size() * 14);
        boolean first = true;
        for (Long v : values) {
            if (v == null || v == 0L) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            sb.append(v.longValue());
            first = false;
        }
        sp.edit().putString(key, sb.toString()).apply();
    }

    /* =========================================================================
       Pure Feed Helpers (JVM-testable, zero Android/Telegram runtime dependency)
       ========================================================================= */

    public static String makePostBookmarkKey(long dialogId, int msgId) {
        return dialogId + ":" + msgId;
    }

    public static boolean isConnectionReadyForSync(int connectionState) {
        return connectionState == CONNECTION_STATE_CONNECTED
                || connectionState == CONNECTION_STATE_UPDATING;
    }

    /**
     * Parses Telegram's FLOOD_WAIT_N error text into clamped seconds [1..300], or 0 if not flood-wait.
     */
    public static int parseFloodWaitSeconds(String errorText) {
        if (errorText == null || errorText.isEmpty()) {
            return 0;
        }
        String upper = errorText.toUpperCase(Locale.ROOT);
        int idx = upper.indexOf("FLOOD_WAIT_");
        if (idx < 0) {
            return 0;
        }
        int pos = idx + "FLOOD_WAIT_".length();
        int end = pos;
        while (end < upper.length() && Character.isDigit(upper.charAt(end))) {
            end++;
        }
        if (end == pos) {
            return 30;
        }
        try {
            int sec = Integer.parseInt(upper.substring(pos, end));
            if (sec < 1) {
                return 1;
            }
            return Math.min(sec, 300);
        } catch (NumberFormatException ignored) {
            return 30;
        }
    }

    /**
     * Parses star price from Telegram's FLOOD_WAIT_X_OR_STARS_Y error text, or 0 if absent.
     */
    public static long parsePaidSearchStars(String errorText) {
        if (errorText == null || errorText.isEmpty()) {
            return 0L;
        }
        String upper = errorText.toUpperCase(Locale.ROOT);
        int idx = upper.indexOf("_OR_STARS_");
        if (idx < 0) {
            return 0L;
        }
        int pos = idx + "_OR_STARS_".length();
        int end = pos;
        while (end < upper.length() && Character.isDigit(upper.charAt(end))) {
            end++;
        }
        if (end == pos) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(upper.substring(pos, end)));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    public static boolean isPremiumRequiredError(String errorText) {
        return errorText != null && "PREMIUM_ACCOUNT_REQUIRED".equalsIgnoreCase(errorText.trim());
    }

    /**
     * Combines ML Kit LanguageDetector BCP-47 language code with the pure script heuristic fallback
     * so mixed RU+EN technical/gaming posts never false-trigger while UK/DE/FR/ES/CJK are detected.
     */
    public static boolean isDetectedLangForeign(String detectedLangCode, String fallbackText, boolean targetRu) {
        if (detectedLangCode != null) {
            String trimmed = detectedLangCode.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty() && !"und".equals(trimmed) && !"unknown".equals(trimmed)) {
                int dash = trimmed.indexOf('-');
                String primary = dash > 0 ? trimmed.substring(0, dash) : trimmed;
                if (targetRu) {
                    return !"ru".equals(primary);
                }
                return !"en".equals(primary);
            }
        }
        return isForeignLanguageText(fallbackText, targetRu);
    }

    /**
     * Detects whether a post's body text is predominantly in a foreign language relative to targetRu.
     * Ignores URLs, @handles, #tags, numbers, emoji, and brand terms embedded inside native posts.
     */
    public static boolean isForeignLanguageText(String text, boolean targetRu) {
        if (text == null || text.length() < 12) {
            return false;
        }
        int cyrillic = 0;
        int latin = 0;
        int otherLetters = 0;

        int len = text.length();
        int i = 0;
        while (i < len) {
            char c = text.charAt(i);
            // Skip URLs, @mentions, #hashtags so links/handles never trigger false foreign detection
            if (c == '@' || c == '#') {
                i++;
                while (i < len && !Character.isWhitespace(text.charAt(i))) {
                    i++;
                }
                continue;
            }
            if ((c == 'h' || c == 'H') && (regionStartsWithIgnoreCase(text, i, "http://")
                    || regionStartsWithIgnoreCase(text, i, "https://"))) {
                while (i < len && !Character.isWhitespace(text.charAt(i))) {
                    i++;
                }
                continue;
            }
            if ((c == 't' || c == 'T') && regionStartsWithIgnoreCase(text, i, "t.me/")) {
                while (i < len && !Character.isWhitespace(text.charAt(i))) {
                    i++;
                }
                continue;
            }
            if (Character.isLetter(c)) {
                if ((c >= '\u0400' && c <= '\u04FF') || (c >= '\u0500' && c <= '\u052F')) {
                    cyrillic++;
                } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                        || (c >= '\u00C0' && c <= '\u024F')) {
                    latin++;
                } else {
                    otherLetters++;
                }
            }
            i++;
        }

        int totalLetters = cyrillic + latin + otherLetters;
        if (totalLetters < 10) {
            return false;
        }
        if (targetRu) {
            int foreign = latin + otherLetters;
            return foreign >= 10 && (cyrillic * 4 < totalLetters);
        } else {
            int foreign = cyrillic + otherLetters;
            return foreign >= 10 && (latin * 3 < totalLetters);
        }
    }

    private static boolean regionStartsWithIgnoreCase(String s, int offset, String prefix) {
        int plen = prefix.length();
        if (offset + plen > s.length()) {
            return false;
        }
        return s.regionMatches(true, offset, prefix, 0, plen);
    }

    public static boolean shouldShowTranslateBanner(boolean hasForeignPosts, boolean autoTranslate, boolean dismissed) {
        return hasForeignPosts && !autoTranslate && !dismissed;
    }

    /**
     * Places the inline translation prompt banner cleanly after the 3rd post (matching Telegram Premium),
     * or right after the available posts when fewer than 3 are visible.
     */
    public static int computeBannerInsertIndex(int visiblePostCount) {
        if (visiblePostCount <= 0) {
            return -1;
        }
        return Math.min(3, visiblePostCount);
    }

    /**
     * Exact Telegram Premium compact relative timestamp:
     *   - < 60s   -> "только что" / "now"
     *   - < 60m   -> "5 мин." / "5m"
     *   - < 24h   -> "20 ч." / "20h"
     *   - 24h..48h or yesterday -> "вчера" / "yesterday"
     *   - same year -> "12 дек." / "12 Dec"
     *   - older year -> "12 дек. 2025" / "12 Dec 2025"
     */
    public static String formatCompactRelativeDate(int dateSec, long nowSec, boolean ru) {
        if (dateSec <= 0) {
            return "";
        }
        long diff = nowSec - (long) dateSec;
        if (diff < 60L) {
            return ru ? "только что" : "now";
        }
        if (diff < 3600L) {
            long mins = Math.max(1L, diff / 60L);
            return ru ? (mins + " мин.") : (mins + "m");
        }
        if (diff < 24L * 3600L) {
            long hours = Math.max(1L, diff / 3600L);
            return ru ? (hours + " ч.") : (hours + "h");
        }
        if (diff < 48L * 3600L) {
            return ru ? "вчера" : "yesterday";
        }

        Calendar nowCal = Calendar.getInstance();
        nowCal.setTimeInMillis(nowSec * 1000L);
        Calendar msgCal = Calendar.getInstance();
        msgCal.setTimeInMillis((long) dateSec * 1000L);

        int day = msgCal.get(Calendar.DAY_OF_MONTH);
        int month = msgCal.get(Calendar.MONTH);
        if (month < 0 || month > 11) {
            month = 0;
        }
        String monthStr = ru ? RU_MONTHS_SHORT[month] : EN_MONTHS_SHORT[month];
        if (msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)) {
            return day + " " + monthStr;
        }
        return day + " " + monthStr + " " + msgCal.get(Calendar.YEAR);
    }

    /**
     * Compact single-paragraph preview text paired with exact UTF-16 index mapping from
     * original message offsets into collapsed compact preview offsets so MessageEntity spans
     * (including TL_messageEntityCustomEmoji) align 1-to-1 without shifting or corrupting offsets.
     */
    public static final class CompactPreviewMap {
        public final String text;
        public final int[] origToCompact;

        CompactPreviewMap(String text, int[] origToCompact) {
            this.text = text;
            this.origToCompact = origToCompact;
        }

        public int mapOffset(int origIndex) {
            if (origToCompact == null || origToCompact.length == 0) {
                return 0;
            }
            if (origIndex <= 0) {
                return origToCompact[0];
            }
            if (origIndex >= origToCompact.length) {
                return origToCompact[origToCompact.length - 1];
            }
            return origToCompact[origIndex];
        }
    }

    public static CompactPreviewMap buildCompactPreviewWithMap(String rawText) {
        if (rawText == null || rawText.isEmpty()) {
            return new CompactPreviewMap("", new int[]{0});
        }
        int len = rawText.length();
        int[] map = new int[len + 1];
        StringBuilder sb = new StringBuilder(Math.min(len, 320));
        boolean prevSpace = true;
        int limit = Math.min(len, 420);
        for (int i = 0; i < limit; i++) {
            char c = rawText.charAt(i);
            map[i] = sb.length();
            if (c == '\r' || c == '\n' || c == '\t' || c == ' ') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        int outLen = sb.length();
        while (outLen > 0 && sb.charAt(outLen - 1) == ' ') {
            outLen--;
        }
        for (int i = 0; i < limit; i++) {
            if (map[i] > outLen) {
                map[i] = outLen;
            }
        }
        for (int i = limit; i <= len; i++) {
            map[i] = outLen;
        }
        return new CompactPreviewMap(sb.substring(0, outLen), map);
    }

    /**
     * Builds a clean compact single-paragraph preview for the 3-line Telegram Premium digest row
     * while preserving emojis and collapsing redundant line breaks cleanly.
     */
    public static String buildCompactPreviewText(String rawText) {
        return buildCompactPreviewWithMap(rawText).text;
    }

    /**
     * Delta-only sync predicate: returns true only if the channel has no cached posts yet or
     * Telegram's dialog top_message is strictly newer than the newest locally cached post.
     */
    public static boolean shouldDeltaFetchChannel(int dialogTopMsgId, int newestCachedMsgId, int cachedPostCount) {
        if (cachedPostCount <= 0) {
            return true;
        }
        return dialogTopMsgId > 0 && dialogTopMsgId > newestCachedMsgId;
    }

    /**
     * Safe chat predicate preventing min=true / TL_channelForbidden / zero-hash chats from
     * poisoning MessagesController/MessagesStorage or breaking ChatActivity opens.
     */
    public static boolean isSafeChannelForCacheOrOpen(
            boolean isNull, boolean isMin, boolean isForbidden, boolean isChannel, long accessHash) {
        return !isNull && !isMin && !isForbidden && (!isChannel || accessHash != 0L);
    }

    /**
     * Returns true iff incoming chat should replace an existing entry in chatCacheById without
     * downgrading a full chat to a min/forbidden/zero-hash shell.
     */
    public static boolean shouldReplaceCachedChat(
            boolean existingNull, boolean existingMin, boolean existingForbidden, long existingHash,
            boolean incomingMin, boolean incomingForbidden, long incomingHash) {
        if (incomingForbidden) {
            return false;
        }
        boolean existingFull = !existingNull && !existingMin && !existingForbidden && existingHash != 0L;
        boolean incomingFull = !incomingMin && incomingHash != 0L;
        if (incomingFull) {
            return true;
        }
        if (existingFull) {
            return false;
        }
        return existingNull || (!incomingMin && existingMin);
    }

    /**
     * Fixes the "Добавить все" checkmark state in the Sliders sheet: when custom filtering is off,
     * all subscribed channels are active in "Добавлены" and display a checkmark.
     */
    public static boolean isChannelSelectedInAddedSheet(long dialogId, boolean addedFilterCustom, Set<Long> addedIds) {
        if (dialogId == 0L) {
            return false;
        }
        if (!addedFilterCustom) {
            return true;
        }
        return addedIds != null && addedIds.contains(dialogId);
    }

    /**
     * Computes aspect-ratio-aware height in dp [160..320] for Expanded card single media previews
     * so portrait infographics aren't aggressively cropped and wide images aren't over-stretched.
     */
    public static int computeExpandedMediaHeightDp(int mediaW, int mediaH, int containerWidthDp) {
        if (mediaW <= 0 || mediaH <= 0 || containerWidthDp <= 0) {
            return 210;
        }
        float ratio = (float) mediaH / (float) mediaW;
        int target = Math.round(containerWidthDp * ratio);
        return Math.max(160, Math.min(320, target));
    }

    /**
     * Determines whether a post belongs in the "Добавлены" (Subscribed & Curated) tab.
     * By default (customFilter == false and addedIds empty), ALL subscribed non-hidden
     * channels appear chronologically so the tab works immediately out of the box.
     */
    public static boolean shouldIncludeInAddedTab(
            long dialogId,
            boolean isSubscribed,
            boolean isHidden,
            boolean customFilter,
            Set<Long> addedIds) {
        if (dialogId == 0L || isHidden) {
            return false;
        }
        boolean hasCustom = customFilter || (addedIds != null && !addedIds.isEmpty());
        if (hasCustom) {
            return addedIds != null && addedIds.contains(dialogId);
        }
        return isSubscribed;
    }

    /**
     * Interleaves subscribed posts with recommended discovery posts for the "Для Вас" tab,
     * matching Telegram Premium News: starts with the freshest subscribed posts and weaves in
     * one recommended discovery post every 3 subscribed posts (or shows recommended directly
     * when the user has no subscribed posts yet).
     */
    public static <T> List<T> interleaveForYouFeed(List<T> subscribed, List<T> recommended, int maxTotal) {
        int cap = Math.max(0, maxTotal);
        if (cap == 0) {
            return Collections.emptyList();
        }
        int sSize = subscribed != null ? subscribed.size() : 0;
        int rSize = recommended != null ? recommended.size() : 0;
        if (sSize == 0 && rSize == 0) {
            return Collections.emptyList();
        }
        List<T> out = new ArrayList<>(Math.min(cap, sSize + rSize));
        if (sSize == 0) {
            for (int i = 0; i < rSize && out.size() < cap; i++) {
                out.add(recommended.get(i));
            }
            return out;
        }
        if (rSize == 0) {
            for (int i = 0; i < sSize && out.size() < cap; i++) {
                out.add(subscribed.get(i));
            }
            return out;
        }
        int si = 0;
        int ri = 0;
        int subRun = 0;
        int firstRecAfter = Math.min(2, sSize);
        while (out.size() < cap && (si < sSize || ri < rSize)) {
            if (si < sSize && (ri >= rSize || (ri == 0 ? subRun < firstRecAfter : subRun < 3))) {
                out.add(subscribed.get(si++));
                subRun++;
            } else if (ri < rSize) {
                out.add(recommended.get(ri++));
                subRun = 0;
            }
        }
        return out;
    }

    public static String normalizeSearchQuery(String query) {
        if (query == null) {
            return "";
        }
        String trimmed = query.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean prevSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(c);
                prevSpace = false;
            }
        }
        return sb.toString();
    }

    public static boolean isHashtagQuery(String query) {
        String q = normalizeSearchQuery(query);
        return q.length() >= 2 && q.charAt(0) == '#' && !Character.isWhitespace(q.charAt(1));
    }

    public static boolean shouldTriggerRemoteSearch(String query) {
        String q = normalizeSearchQuery(query);
        return q.length() >= 2;
    }

    public static boolean shouldRunPublicPostSearch(String query) {
        String q = normalizeSearchQuery(query);
        return isHashtagQuery(q) || q.length() >= 3;
    }

    /**
     * Selects up to batchSize eligible channel indices starting at startOffset with wrap-around,
     * ensuring infinite pagination rotates smoothly across all subscribed channels.
     */
    public static List<Integer> selectPaginationBatchIndices(
            int totalChannels, int startOffset, int batchSize, boolean[] eligibleMask) {
        if (totalChannels <= 0 || batchSize <= 0) {
            return Collections.emptyList();
        }
        int start = ((startOffset % totalChannels) + totalChannels) % totalChannels;
        List<Integer> out = new ArrayList<>(Math.min(batchSize, totalChannels));
        for (int step = 0; step < totalChannels && out.size() < batchSize; step++) {
            int idx = (start + step) % totalChannels;
            if (eligibleMask == null || (idx < eligibleMask.length && eligibleMask[idx])) {
                out.add(idx);
            }
        }
        return out;
    }
}
