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

    private ColgramNewsConfig() {}

    private static SharedPreferences prefs(Context ctx) {
        if (ctx == null) {
            return null;
        }
        Context app = ctx.getApplicationContext();
        return (app != null ? app : ctx).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isCompactMode(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp == null || sp.getBoolean(KEY_COMPACT_MODE, true);
    }

    public static void setCompactMode(Context ctx, boolean compact) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().putBoolean(KEY_COMPACT_MODE, compact).apply();
        }
    }

    public static int getDefaultTab(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        int tab = sp != null ? sp.getInt(KEY_DEFAULT_TAB, TAB_FOR_YOU) : TAB_FOR_YOU;
        return tab == TAB_ADDED ? TAB_ADDED : TAB_FOR_YOU;
    }

    public static void setDefaultTab(Context ctx, int tab) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().putInt(KEY_DEFAULT_TAB, tab == TAB_ADDED ? TAB_ADDED : TAB_FOR_YOU).apply();
        }
    }

    public static boolean isAutoTranslateEnabled(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp != null && sp.getBoolean(KEY_AUTO_TRANSLATE, false);
    }

    public static void setAutoTranslateEnabled(Context ctx, boolean enabled) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().putBoolean(KEY_AUTO_TRANSLATE, enabled).apply();
        }
    }

    public static boolean isTranslateBannerDismissed(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp != null && sp.getBoolean(KEY_TRANSLATE_BANNER_DISMISSED, false);
    }

    public static void setTranslateBannerDismissed(Context ctx, boolean dismissed) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().putBoolean(KEY_TRANSLATE_BANNER_DISMISSED, dismissed).apply();
        }
    }

    public static boolean isChannelStripVisible(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp != null && sp.getBoolean(KEY_SHOW_CHANNEL_STRIP, false);
    }

    public static void setChannelStripVisible(Context ctx, boolean visible) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().putBoolean(KEY_SHOW_CHANNEL_STRIP, visible).apply();
        }
    }

    public static Set<Long> getAddedChannels(Context ctx) {
        return readLongSet(prefs(ctx), KEY_ADDED_CHANNELS);
    }

    public static boolean isChannelAdded(Context ctx, long dialogId) {
        return dialogId != 0L && getAddedChannels(ctx).contains(dialogId);
    }

    public static void setChannelAdded(Context ctx, long dialogId, boolean added) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null || dialogId == 0L) {
            return;
        }
        Set<Long> cur = readLongSet(sp, KEY_ADDED_CHANNELS);
        if (added) {
            cur.add(dialogId);
        } else {
            cur.remove(dialogId);
        }
        writeLongSet(sp, KEY_ADDED_CHANNELS, cur);
    }

    public static void setAddedChannels(Context ctx, Set<Long> dialogIds) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null) {
            return;
        }
        writeLongSet(sp, KEY_ADDED_CHANNELS, dialogIds != null ? dialogIds : Collections.<Long>emptySet());
    }

    public static boolean isAddedFilterCustom(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null) {
            return false;
        }
        return sp.getBoolean(KEY_ADDED_FILTER_CUSTOM, false) || !readLongSet(sp, KEY_ADDED_CHANNELS).isEmpty();
    }

    public static void setAddedFilterCustom(Context ctx, boolean custom) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().putBoolean(KEY_ADDED_FILTER_CUSTOM, custom).apply();
        }
    }

    public static Set<Long> getHiddenChannels(Context ctx) {
        return readLongSet(prefs(ctx), KEY_HIDDEN_CHANNELS);
    }

    public static boolean isChannelHidden(Context ctx, long dialogId) {
        return dialogId != 0L && getHiddenChannels(ctx).contains(dialogId);
    }

    public static void setChannelHidden(Context ctx, long dialogId, boolean hidden) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null || dialogId == 0L) {
            return;
        }
        Set<Long> cur = readLongSet(sp, KEY_HIDDEN_CHANNELS);
        if (hidden) {
            cur.add(dialogId);
        } else {
            cur.remove(dialogId);
        }
        writeLongSet(sp, KEY_HIDDEN_CHANNELS, cur);
    }

    public static void clearHiddenChannels(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().remove(KEY_HIDDEN_CHANNELS).apply();
        }
    }

    public static Set<String> getBookmarkedKeys(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null) {
            return new HashSet<>();
        }
        Set<String> stored = sp.getStringSet(KEY_BOOKMARKS, null);
        return stored != null ? new HashSet<>(stored) : new HashSet<>();
    }

    public static boolean isPostBookmarked(Context ctx, String postKey) {
        return postKey != null && !postKey.isEmpty() && getBookmarkedKeys(ctx).contains(postKey);
    }

    public static boolean togglePostBookmarked(Context ctx, String postKey) {
        SharedPreferences sp = prefs(ctx);
        if (sp == null || postKey == null || postKey.isEmpty()) {
            return false;
        }
        Set<String> cur = getBookmarkedKeys(ctx);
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
        sp.edit().putStringSet(KEY_BOOKMARKS, cur).apply();
        return nowBookmarked;
    }

    public static void clearBookmarks(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        if (sp != null) {
            sp.edit().remove(KEY_BOOKMARKS).apply();
        }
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
        String raw = sp.getString(key, "");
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
     * Builds a clean compact single-paragraph preview for the 3-line Telegram Premium digest row
     * while preserving emojis and collapsing redundant line breaks cleanly.
     */
    public static String buildCompactPreviewText(String rawText) {
        if (rawText == null || rawText.isEmpty()) {
            return "";
        }
        int len = rawText.length();
        StringBuilder sb = new StringBuilder(Math.min(len, 320));
        boolean prevSpace = true;
        int limit = Math.min(len, 420);
        for (int i = 0; i < limit; i++) {
            char c = rawText.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else if (c == ' ') {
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
        return sb.substring(0, outLen);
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
