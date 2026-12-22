package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ColgramFolderMetaStore — Per-account local overlay store for Telegram Folder Premium locks:
 * - Local folder tags toggle (persists across remote sync when !isPremium)
 * - Local folder tag colors (0..7)
 * - Local rich folder titles (custom/animated emoji entities + title_noanimate)
 * - Local folder order (allowing "All Chats" id=0 to live at any tab position)
 *
 * SharedPreferences file name is fixed at "colgram_folder_meta" for .colgram-settings v2 backup.
 */
public final class ColgramFolderMetaStore {

    public static final String PREFS_NAME = "colgram_folder_meta";

    private static final String PREFIX_TAGS_ENABLED = "tags_enabled_a";
    private static final String PREFIX_ORDER = "order_a";
    private static final String PREFIX_COLOR = "color_a";
    private static final String PREFIX_TITLE_TEXT = "rtitle_text_a";
    private static final String PREFIX_TITLE_ENTITIES = "rtitle_ent_a";
    private static final String PREFIX_TITLE_NOANIMATE = "rtitle_noanim_a";

    private static final Object LOCK = new Object();
    private static volatile SharedPreferences prefs;
    private static volatile Object prefListener;
    private static volatile boolean internalWrite = false;

    private static final ConcurrentHashMap<Integer, Boolean> tagsEnabledCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, List<Integer>> orderCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> colorCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, RichTitle> richTitleCache = new ConcurrentHashMap<>();

    /** Immutable rich folder title metadata for local re-hydration. */
    public static final class RichTitle {
        public final String text;
        public final String entitiesJson;
        public final boolean noAnimate;

        public RichTitle(String text, String entitiesJson, boolean noAnimate) {
            this.text = text == null ? "" : text;
            this.entitiesJson = entitiesJson == null ? "" : entitiesJson;
            this.noAnimate = noAnimate;
        }

        public boolean hasCustomEntities() {
            return entitiesJson != null && !entitiesJson.isEmpty() && !"[]".equals(entitiesJson);
        }
    }

    /** Pure-Java custom emoji entity span metadata. */
    public static final class CustomEmojiEntity {
        public final int offset;
        public final int length;
        public final long documentId;

        public CustomEmojiEntity(int offset, int length, long documentId) {
            this.offset = Math.max(0, offset);
            this.length = Math.max(0, length);
            this.documentId = documentId;
        }
    }

    private ColgramFolderMetaStore() {}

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

    /** Cross-track contract: forcefully reloads all cached folder metadata from SharedPreferences. */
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
        tagsEnabledCache.clear();
        orderCache.clear();
        colorCache.clear();
        richTitleCache.clear();
        if (sp == null) return;

        Map<String, ?> all;
        try {
            all = sp.getAll();
        } catch (Throwable t) {
            return;
        }
        if (all == null || all.isEmpty()) return;

        Map<String, String> titleTexts = new HashMap<>();
        Map<String, String> titleEnts = new HashMap<>();
        Map<String, Boolean> titleNoAnim = new HashMap<>();

        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (key == null || val == null) continue;

            if (key.startsWith(PREFIX_TAGS_ENABLED)) {
                int acc = parseIntSafe(key.substring(PREFIX_TAGS_ENABLED.length()), -1);
                if (acc >= 0 && val instanceof Boolean) {
                    tagsEnabledCache.put(acc, (Boolean) val);
                }
            } else if (key.startsWith(PREFIX_ORDER)) {
                int acc = parseIntSafe(key.substring(PREFIX_ORDER.length()), -1);
                if (acc >= 0 && val instanceof String) {
                    List<Integer> parsed = parseOrderCsv((String) val);
                    if (!parsed.isEmpty()) {
                        orderCache.put(acc, parsed);
                    }
                }
            } else if (key.startsWith(PREFIX_COLOR)) {
                String suffix = key.substring(PREFIX_COLOR.length());
                if (val instanceof Integer) {
                    int color = ((Integer) val).intValue();
                    if (color >= 0) {
                        colorCache.put(suffix, color);
                    }
                }
            } else if (key.startsWith(PREFIX_TITLE_TEXT)) {
                String suffix = key.substring(PREFIX_TITLE_TEXT.length());
                if (val instanceof String) {
                    titleTexts.put(suffix, (String) val);
                }
            } else if (key.startsWith(PREFIX_TITLE_ENTITIES)) {
                String suffix = key.substring(PREFIX_TITLE_ENTITIES.length());
                if (val instanceof String) {
                    titleEnts.put(suffix, (String) val);
                }
            } else if (key.startsWith(PREFIX_TITLE_NOANIMATE)) {
                String suffix = key.substring(PREFIX_TITLE_NOANIMATE.length());
                if (val instanceof Boolean) {
                    titleNoAnim.put(suffix, (Boolean) val);
                }
            }
        }

        Set<String> allRichKeys = new HashSet<>();
        allRichKeys.addAll(titleTexts.keySet());
        allRichKeys.addAll(titleEnts.keySet());
        allRichKeys.addAll(titleNoAnim.keySet());
        for (String suffix : allRichKeys) {
            String t = titleTexts.get(suffix);
            String e = titleEnts.get(suffix);
            boolean na = Boolean.TRUE.equals(titleNoAnim.get(suffix));
            if ((t != null && !t.isEmpty()) || (e != null && !e.isEmpty()) || na) {
                richTitleCache.put(suffix, new RichTitle(t, e, na));
            }
        }
    }

    private static int normAccount(int account) {
        return account < 0 ? 0 : account;
    }

    private static String filterSuffix(int account, int filterId) {
        return normAccount(account) + "_f" + filterId;
    }

    // -------------------------------------------------------------------------
    // Folder Tags Toggle
    // -------------------------------------------------------------------------

    public static boolean isLocalFolderTagsEnabled(int account) {
        Boolean v = tagsEnabledCache.get(normAccount(account));
        return v != null && v.booleanValue();
    }

    public static boolean hasLocalFolderTagsPreference(int account) {
        return tagsEnabledCache.containsKey(normAccount(account));
    }

    private static void applyInternal(SharedPreferences.Editor ed) {
        if (ed == null) return;
        internalWrite = true;
        try {
            ed.apply();
        } finally {
            internalWrite = false;
        }
    }

    public static void setLocalFolderTagsEnabled(int account, boolean enabled) {
        int acc = normAccount(account);
        tagsEnabledCache.put(acc, enabled);
        SharedPreferences sp = prefs;
        if (sp != null) {
            applyInternal(sp.edit().putBoolean(PREFIX_TAGS_ENABLED + acc, enabled));
        }
    }

    /**
     * Resolves effective folder tags visibility:
     * - Premium accounts use server state unless user enabled local override.
     * - Non-Premium accounts use Colgram's local folder tags overlay.
     */
    public static boolean getEffectiveFolderTags(int account, boolean serverTagsEnabled, boolean isPremium) {
        if (isPremium) {
            return hasLocalFolderTagsPreference(account)
                    ? isLocalFolderTagsEnabled(account)
                    : serverTagsEnabled;
        }
        return serverTagsEnabled || isLocalFolderTagsEnabled(account);
    }

    // -------------------------------------------------------------------------
    // Folder Tag Colors
    // -------------------------------------------------------------------------

    /** Returns local tag color index (0..7) or -1 if unset. */
    public static int getFilterColor(int account, int filterId) {
        if (filterId <= 0) return -1;
        Integer c = colorCache.get(filterSuffix(account, filterId));
        return c != null ? c.intValue() : -1;
    }

    public static void setFilterColor(int account, int filterId, int color) {
        if (filterId <= 0) return;
        String suffix = filterSuffix(account, filterId);
        SharedPreferences sp = prefs;
        if (color < 0) {
            colorCache.remove(suffix);
            if (sp != null) {
                applyInternal(sp.edit().remove(PREFIX_COLOR + suffix));
            }
        } else {
            colorCache.put(suffix, color);
            if (sp != null) {
                applyInternal(sp.edit().putInt(PREFIX_COLOR + suffix, color));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Rich Folder Titles (Custom / Animated Emoji + noanimate)
    // -------------------------------------------------------------------------

    public static RichTitle getRichTitle(int account, int filterId) {
        if (filterId <= 0) return null;
        return richTitleCache.get(filterSuffix(account, filterId));
    }

    public static void setRichTitle(int account, int filterId, String text, String entitiesJson, boolean noAnimate) {
        if (filterId <= 0) return;
        String suffix = filterSuffix(account, filterId);
        String safeText = text == null ? "" : text;
        String safeEnt = entitiesJson == null ? "" : entitiesJson.trim();
        SharedPreferences sp = prefs;
        if (safeText.isEmpty() || (safeEnt.isEmpty() && !noAnimate)) {
            richTitleCache.remove(suffix);
            if (sp != null) {
                applyInternal(sp.edit()
                        .remove(PREFIX_TITLE_TEXT + suffix)
                        .remove(PREFIX_TITLE_ENTITIES + suffix)
                        .remove(PREFIX_TITLE_NOANIMATE + suffix));
            }
            return;
        }
        RichTitle rt = new RichTitle(safeText, safeEnt, noAnimate);
        richTitleCache.put(suffix, rt);
        if (sp != null) {
            applyInternal(sp.edit()
                    .putString(PREFIX_TITLE_TEXT + suffix, safeText)
                    .putString(PREFIX_TITLE_ENTITIES + suffix, safeEnt)
                    .putBoolean(PREFIX_TITLE_NOANIMATE + suffix, noAnimate));
        }
    }

    public static void clearRichTitle(int account, int filterId) {
        setRichTitle(account, filterId, null, null, false);
    }

    public static void removeFilterMeta(int account, int filterId) {
        if (filterId <= 0) return;
        setFilterColor(account, filterId, -1);
        clearRichTitle(account, filterId);
    }

    /** Encodes a list of CustomEmojiEntity items into a compact pure-Java JSON array. */
    public static String encodeCustomEmojiEntities(List<CustomEmojiEntity> entities) {
        if (entities == null || entities.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (CustomEmojiEntity e : entities) {
            if (e == null || e.length <= 0 || e.documentId == 0L) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"o\":").append(e.offset)
                    .append(",\"l\":").append(e.length)
                    .append(",\"d\":").append(e.documentId)
                    .append('}');
        }
        if (first) return "";
        sb.append(']');
        return sb.toString();
    }

    /** Decodes compact JSON produced by {@link #encodeCustomEmojiEntities(List)}. */
    public static List<CustomEmojiEntity> decodeCustomEmojiEntities(String json) {
        if (json == null || json.isEmpty()) return Collections.emptyList();
        List<CustomEmojiEntity> out = new ArrayList<>();
        int idx = 0;
        int len = json.length();
        while (idx < len) {
            int objStart = json.indexOf('{', idx);
            if (objStart < 0) break;
            int objEnd = json.indexOf('}', objStart);
            if (objEnd < 0) break;
            String chunk = json.substring(objStart + 1, objEnd);
            int offset = extractJsonInt(chunk, "\"o\":", -1);
            int length = extractJsonInt(chunk, "\"l\":", -1);
            long docId = extractJsonLong(chunk, "\"d\":", 0L);
            if (offset >= 0 && length > 0 && docId != 0L) {
                out.add(new CustomEmojiEntity(offset, length, docId));
            }
            idx = objEnd + 1;
        }
        return out;
    }

    private static int extractJsonInt(String chunk, String key, int def) {
        long v = extractJsonLong(chunk, key, def);
        return (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) ? (int) v : def;
    }

    private static long extractJsonLong(String chunk, String key, long def) {
        int p = chunk.indexOf(key);
        if (p < 0) return def;
        int s = p + key.length();
        while (s < chunk.length() && chunk.charAt(s) == ' ') s++;
        int e = s;
        if (e < chunk.length() && chunk.charAt(e) == '-') e++;
        while (e < chunk.length() && Character.isDigit(chunk.charAt(e))) e++;
        if (e <= s) return def;
        try {
            return Long.parseLong(chunk.substring(s, e));
        } catch (Throwable ignored) {
            return def;
        }
    }

    // -------------------------------------------------------------------------
    // Local Folder Order (allows moving "All Chats" id=0 anywhere)
    // -------------------------------------------------------------------------

    public static List<Integer> getLocalOrder(int account) {
        List<Integer> list = orderCache.get(normAccount(account));
        if (list == null || list.isEmpty()) return Collections.emptyList();
        return new ArrayList<>(list);
    }

    public static void setLocalOrder(int account, List<Integer> order) {
        int acc = normAccount(account);
        SharedPreferences sp = prefs;
        if (order == null || order.isEmpty()) {
            orderCache.remove(acc);
            if (sp != null) {
                applyInternal(sp.edit().remove(PREFIX_ORDER + acc));
            }
            return;
        }
        List<Integer> deduped = new ArrayList<>(order.size());
        Set<Integer> seen = new HashSet<>();
        StringBuilder csv = new StringBuilder();
        for (Integer id : order) {
            if (id == null) continue;
            if (seen.add(id)) {
                deduped.add(id);
                if (csv.length() > 0) csv.append(',');
                csv.append(id.intValue());
            }
        }
        orderCache.put(acc, deduped);
        if (sp != null) {
            applyInternal(sp.edit().putString(PREFIX_ORDER + acc, csv.toString()));
        }
    }

    /**
     * Merges a server-provided folder ID order with Colgram's local order overlay:
     * keeps local positions (including id=0 "All Chats" at any non-zero slot) for all
     * existing IDs, and appends any newly created remote IDs at the end in server order.
     */
    public static List<Integer> applyLocalOrder(int account, List<Integer> serverOrder) {
        if (serverOrder == null || serverOrder.isEmpty()) {
            return Collections.emptyList();
        }
        List<Integer> local = orderCache.get(normAccount(account));
        if (local == null || local.isEmpty()) {
            return new ArrayList<>(serverOrder);
        }
        Set<Integer> serverSet = new HashSet<>(serverOrder);
        List<Integer> result = new ArrayList<>(serverOrder.size());
        Set<Integer> added = new HashSet<>();
        for (Integer id : local) {
            if (id != null && serverSet.contains(id) && added.add(id)) {
                result.add(id);
            }
        }
        for (Integer id : serverOrder) {
            if (id != null && added.add(id)) {
                result.add(id);
            }
        }
        return result;
    }

    private static List<Integer> parseOrderCsv(String csv) {
        if (csv == null || csv.trim().isEmpty()) return Collections.emptyList();
        String[] parts = csv.split(",");
        List<Integer> out = new ArrayList<>(parts.length);
        Set<Integer> seen = new HashSet<>();
        for (String p : parts) {
            if (p == null) continue;
            String t = p.trim();
            if (t.isEmpty()) continue;
            try {
                int id = Integer.parseInt(t);
                if (seen.add(id)) {
                    out.add(id);
                }
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static int parseIntSafe(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            return def;
        }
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

    public static void resetForTest() {
        synchronized (LOCK) {
            prefs = null;
            prefListener = null;
            internalWrite = false;
            tagsEnabledCache.clear();
            orderCache.clear();
            colorCache.clear();
            richTitleCache.clear();
        }
    }
}
