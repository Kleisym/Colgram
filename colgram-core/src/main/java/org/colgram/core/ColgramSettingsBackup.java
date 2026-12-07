package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Portable JSON backup and restore for Colgram settings (schema v2, {@code .colgram-settings}).
 * <p>
 * Covers all 12 portable configuration stores by default, supports opt-in network links
 * (VPN subscription, manual proxies, MASQUE edge override), enforces per-store allowlists and
 * secret/path blocklists on both export and import, verifies SHA-256 integrity over canonical
 * {@code stores} JSON before mutating any preferences, and keeps full backward compatibility
 * with v1 and {@code COLGRAM_ENC1:} AES-256-GCM encrypted payloads.
 * <p>
 * Uses a self-contained RFC 8259 JSON codec so serialization, canonical hashing, and validation
 * behave identically on Android ART and bare host JVMs without relying on {@code org.json} stubs.
 */
public final class ColgramSettingsBackup {
    public static final int SCHEMA_VERSION = 2;
    public static final String FORMAT_ID = "colgram-settings";
    public static final String FILE_EXTENSION = ".colgram-settings";

    private static final String PREFS_SECURE = "colgram_secure_config";
    private static final String PREFS_DESIGN = "colgram_design_studio";
    private static final String PREFS_BOTTOM_BAR = "colgram_prefs";
    private static final String PREFS_PREMIUM = "colgram_premium_config";
    private static final String PREFS_NOTIFICATIONS = "colgram_notification_prefs";
    private static final String PREFS_SHIELD = "colgram_shield_config";
    private static final String PREFS_AI = "colgram_ai_prefs";
    private static final String PREFS_PLUGINS = "colgram_plugins_prefs";
    private static final String PREFS_POST_BUTTONS = "colgram_post_buttons_prefs";
    private static final String PREFS_TEMPMAIL = "colgram_tempmail";
    private static final String PREFS_FOLDER_META = "colgram_folder_meta";
    private static final String PREFS_LOCAL_PROFILE = "colgram_local_profile";

    private static final String PREFS_SUBSCRIPTION = "colgram_subscription";
    private static final String PREFS_PROXIES = "colgram_proxies";
    private static final String PREFS_WARP_MASQUE = "colgram_warp_masque";

    public static final String[] PORTABLE_STORES = {
            PREFS_SECURE,
            PREFS_DESIGN,
            PREFS_BOTTOM_BAR,
            PREFS_PREMIUM,
            PREFS_NOTIFICATIONS,
            PREFS_SHIELD,
            PREFS_AI,
            PREFS_PLUGINS,
            PREFS_POST_BUTTONS,
            PREFS_TEMPMAIL,
            PREFS_FOLDER_META,
            PREFS_LOCAL_PROFILE
    };

    public static final String[] OPT_IN_NETWORK_STORES = {
            PREFS_SUBSCRIPTION,
            PREFS_PROXIES,
            PREFS_WARP_MASQUE
    };

    private static final Set<String> PORTABLE_STORE_SET =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(PORTABLE_STORES)));
    private static final Set<String> NETWORK_STORE_SET =
            Collections.unmodifiableSet(new HashSet<>(Arrays.asList(OPT_IN_NETWORK_STORES)));

    private static final Set<String> BLOCKED_EXACT_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "colemailer_bot_token",
            "voice_clone_api_key",
            "custom_storage_dir",
            "koliti_avatar_path",
            "custom_model_path",
            "custom_mmproj_path",
            "voice_reference_path",
            "embedded_core_rev",
            "pending_upstream_tag",
            "last_auto_update_check_ms",
            "defender_last_scan_ms",
            "defender_fixed_total",
            "defender_trackers_stripped",
            "defender_p2p_blocked",
            "private_key_b64",
            "registration_json",
            "relay_preshared_key"
    )));

    private static final String[] BLOCKED_KEY_PREFIXES = {
            "antispam_api_",
            "antispam_phone_",
            "antispam_password_",
            "antispam_enabled_",
            "phone_hidden_",
            "colgram_img_wp_",
            "colgram_video_wp_"
    };

    private ColgramSettingsBackup() {}

    /** Returns true if a key is strictly blocked as a secret, token, credential, local path, or migration marker. */
    public static boolean isBlockedKey(String key) {
        if (key == null || key.trim().isEmpty()) {
            return true;
        }
        String k = key.trim().toLowerCase(Locale.ROOT);
        if (BLOCKED_EXACT_KEYS.contains(k)) {
            return true;
        }
        for (String prefix : BLOCKED_KEY_PREFIXES) {
            if (k.startsWith(prefix)) {
                return true;
            }
        }
        if (k.endsWith("_path")) {
            return true;
        }
        if (k.contains("_migrated") || k.contains("bot_token") || k.contains("api_key") || k.contains("api_hash")) {
            return true;
        }
        return false;
    }

    /** Enforces both per-store allowlist and global secret/path blocklist on export and import. */
    public static boolean isAllowedStoreKey(String storeName, String key, boolean includeNetworkLinks) {
        if (storeName == null || key == null || key.trim().isEmpty()) {
            return false;
        }
        boolean isPortable = PORTABLE_STORE_SET.contains(storeName);
        boolean isNetwork = NETWORK_STORE_SET.contains(storeName);
        if (!isPortable && !(includeNetworkLinks && isNetwork)) {
            return false;
        }
        if (isBlockedKey(key)) {
            return false;
        }
        switch (storeName) {
            case PREFS_BOTTOM_BAR:
                return key.startsWith("bottom_bar_");
            case PREFS_PLUGINS:
                return "catalog_url".equals(key) || key.startsWith("plugin_enabled_");
            case PREFS_POST_BUTTONS:
                return "saved_presets_v1".equals(key);
            case PREFS_TEMPMAIL:
                return "auto_refresh".equals(key) || "custom_provider_seeds".equals(key);
            case PREFS_SUBSCRIPTION:
                return "link".equals(key)
                        || "node_index".equals(key)
                        || "node_name".equals(key)
                        || "node_protocol".equals(key);
            case PREFS_PROXIES:
                return "manual_proxy_identities".equals(key);
            case PREFS_WARP_MASQUE:
                return "edge_override".equals(key);
            default:
                return true;
        }
    }

    /** Exports all 12 portable Colgram settings stores (excluding VPN/proxy links) into v2 JSON. */
    public static String exportToJson(Context context) {
        return exportToJson(context, false);
    }

    /** Exports portable stores (plus optional VPN/proxy network links when {@code includeNetworkLinks} is true). */
    public static String exportToJson(Context context, boolean includeNetworkLinks) {
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        Context app = context.getApplicationContext();
        Context prefsCtx = app != null ? app : context;
        Map<String, Map<String, ?>> storeMaps = new LinkedHashMap<>();
        for (String store : PORTABLE_STORES) {
            SharedPreferences sp = prefsCtx.getSharedPreferences(store, Context.MODE_PRIVATE);
            if (sp != null) {
                storeMaps.put(store, sp.getAll());
            }
        }
        if (includeNetworkLinks) {
            for (String store : OPT_IN_NETWORK_STORES) {
                SharedPreferences sp = prefsCtx.getSharedPreferences(store, Context.MODE_PRIVATE);
                if (sp != null) {
                    storeMaps.put(store, sp.getAll());
                }
            }
        }
        return serializeStores(storeMaps, System.currentTimeMillis(), includeNetworkLinks);
    }

    /** Serializes a single {@code colgram_secure_config} map into v2 JSON (host-test compatible). */
    public static String serializeEntries(Map<String, ?> all, long exportedAtMillis) {
        Map<String, Map<String, ?>> single = new LinkedHashMap<>();
        single.put(PREFS_SECURE, all != null ? all : Collections.<String, Object>emptyMap());
        return serializeStores(single, exportedAtMillis, false);
    }

    /** Serializes multi-store maps into schema v2 JSON with allowlist/blocklist filtering and SHA-256 digest. */
    public static String serializeStores(Map<String, Map<String, ?>> storeMaps,
                                         long exportedAtMillis,
                                         boolean includeNetworkLinks) {
        try {
            Map<String, Object> stores = new LinkedHashMap<>();
            if (storeMaps != null) {
                for (String storeName : PORTABLE_STORES) {
                    Map<String, ?> raw = storeMaps.get(storeName);
                    if (raw != null) {
                        Map<String, Object> filtered = encodeStoreEntries(storeName, raw, includeNetworkLinks);
                        if (!filtered.isEmpty()) {
                            stores.put(storeName, filtered);
                        }
                    }
                }
                if (includeNetworkLinks) {
                    for (String storeName : OPT_IN_NETWORK_STORES) {
                        Map<String, ?> raw = storeMaps.get(storeName);
                        if (raw != null) {
                            Map<String, Object> filtered = encodeStoreEntries(storeName, raw, true);
                            if (!filtered.isEmpty()) {
                                stores.put(storeName, filtered);
                            }
                        }
                    }
                }
            }

            String sha256 = sha256Hex(canonicalJson(stores));

            Map<String, Object> root = new LinkedHashMap<>();
            root.put("app", "Colgram");
            root.put("format", FORMAT_ID);
            root.put("schema", Long.valueOf(SCHEMA_VERSION));
            root.put("exported_at", Long.valueOf(exportedAtMillis));
            root.put("includes_network_links", Boolean.valueOf(includeNetworkLinks));
            root.put("sha256", sha256);
            root.put("stores", stores);
            return prettyJson(root, 0);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize Colgram settings backup", e);
        }
    }

    private static Map<String, Object> encodeStoreEntries(String storeName, Map<String, ?> raw, boolean includeNetworkLinks) {
        Map<String, Object> entries = new LinkedHashMap<>();
        TreeSet<String> sortedKeys = new TreeSet<>();
        for (String key : raw.keySet()) {
            if (key != null) {
                sortedKeys.add(key);
            }
        }
        for (String key : sortedKeys) {
            if (!isAllowedStoreKey(storeName, key, includeNetworkLinks)) {
                continue;
            }
            Object value = raw.get(key);
            if (value == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            if (value instanceof Boolean) {
                item.put("type", "bool");
                item.put("value", value);
            } else if (value instanceof Integer) {
                item.put("type", "int");
                item.put("value", Long.valueOf(((Integer) value).longValue()));
            } else if (value instanceof Long) {
                item.put("type", "long");
                item.put("value", value);
            } else if (value instanceof Float) {
                float f = (Float) value;
                if (Float.isNaN(f) || Float.isInfinite(f)) continue;
                item.put("type", "float");
                item.put("value", Double.valueOf(f));
            } else if (value instanceof String) {
                item.put("type", "string");
                item.put("value", value);
            } else if (value instanceof Set<?>) {
                item.put("type", "string_set");
                TreeSet<String> sortedElements = new TreeSet<>();
                for (Object element : (Set<?>) value) {
                    if (element != null) sortedElements.add(String.valueOf(element));
                }
                item.put("value", new ArrayList<>(sortedElements));
            } else {
                continue;
            }
            entries.put(key, item);
        }
        return entries;
    }

    /**
     * Parses, validates (including SHA-256 verification for v2), and sanitizes a v1 or v2 backup
     * into a map of {@code storeName -> (key -> typedValue)} without mutating any preferences.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Map<String, Object>> parseAndValidateForImport(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty settings backup JSON");
        }
        try {
            Object parsed = new JsonParser(json).parseRoot();
            if (!(parsed instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("Settings backup root must be a JSON object");
            }
            Map<String, Object> root = (Map<String, Object>) parsed;
            int schema = asInt(root.get("schema"), -1);
            if (schema <= 0 || schema > SCHEMA_VERSION) {
                throw new IllegalArgumentException("Unsupported backup schema: " + schema);
            }

            Map<String, Map<String, Object>> result = new LinkedHashMap<>();
            if (schema == 1) {
                Object entriesObj = root.get("entries");
                if (!(entriesObj instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException("Missing 'entries' object in v1 backup JSON");
                }
                Map<String, Object> decoded = decodeStoreEntries(PREFS_SECURE, (Map<String, Object>) entriesObj, false);
                result.put(PREFS_SECURE, decoded);
                return result;
            }

            // Schema v2: mandatory SHA-256 integrity verification before any mutation.
            Object storesObj = root.get("stores");
            if (!(storesObj instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("Missing 'stores' object in v2 backup JSON");
            }
            Object shaObj = root.get("sha256");
            String claimedSha = shaObj instanceof String ? ((String) shaObj).trim() : "";
            if (claimedSha.isEmpty()) {
                throw new IllegalArgumentException("Missing SHA-256 checksum in v2 settings backup");
            }
            String computedSha = sha256Hex(canonicalJson(storesObj));
            if (!computedSha.equalsIgnoreCase(claimedSha)) {
                throw new IllegalArgumentException("Settings backup checksum mismatch (corrupted or tampered file)");
            }

            boolean allowNetwork = Boolean.TRUE.equals(root.get("includes_network_links"));
            Map<String, Object> stores = (Map<String, Object>) storesObj;
            for (Map.Entry<String, Object> se : stores.entrySet()) {
                String storeName = se.getKey();
                if (storeName == null) continue;
                boolean permittedStore = PORTABLE_STORE_SET.contains(storeName)
                        || (allowNetwork && NETWORK_STORE_SET.contains(storeName));
                if (!permittedStore) {
                    continue;
                }
                if (!(se.getValue() instanceof Map<?, ?>)) continue;
                Map<String, Object> decoded = decodeStoreEntries(storeName, (Map<String, Object>) se.getValue(), allowNetwork);
                if (!decoded.isEmpty()) {
                    result.put(storeName, decoded);
                }
            }
            return result;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid settings backup JSON: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decodeStoreEntries(String storeName,
                                                          Map<String, Object> entries,
                                                          boolean allowNetwork) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : entries.entrySet()) {
            String key = entry.getKey();
            if (!isAllowedStoreKey(storeName, key, allowNetwork)) {
                continue;
            }
            if (!(entry.getValue() instanceof Map<?, ?>)) continue;
            Map<String, Object> item = (Map<String, Object>) entry.getValue();
            Object typeObj = item.get("type");
            Object valObj = item.get("value");
            if (!(typeObj instanceof String) || valObj == null) continue;
            String type = (String) typeObj;
            switch (type) {
                case "bool":
                    if (valObj instanceof Boolean) {
                        out.put(key, valObj);
                    }
                    break;
                case "int":
                    if (valObj instanceof Number) {
                        out.put(key, Integer.valueOf(((Number) valObj).intValue()));
                    }
                    break;
                case "long":
                    if (valObj instanceof Number) {
                        out.put(key, Long.valueOf(((Number) valObj).longValue()));
                    }
                    break;
                case "float":
                    if (valObj instanceof Number) {
                        out.put(key, Float.valueOf(((Number) valObj).floatValue()));
                    }
                    break;
                case "string":
                    if (valObj instanceof String) {
                        out.put(key, valObj);
                    }
                    break;
                case "string_set":
                    if (valObj instanceof List<?>) {
                        Set<String> set = new HashSet<>();
                        for (Object el : (List<?>) valObj) {
                            if (el != null) set.add(String.valueOf(el));
                        }
                        out.put(key, set);
                    }
                    break;
                default:
                    break;
            }
        }
        return out;
    }

    /**
     * Imports settings from a v1 or v2 JSON backup string into all matched Colgram stores and
     * reloads all in-memory config caches from disk. Returns the count of restored entries.
     */
    public static int importFromJson(Context context, String json) {
        if (context == null) {
            throw new IllegalArgumentException("Context must not be null");
        }
        // Validate completely (including SHA-256) BEFORE touching any SharedPreferences!
        Map<String, Map<String, Object>> validated = parseAndValidateForImport(json);
        Context app = context.getApplicationContext();
        Context prefsCtx = app != null ? app : context;

        int totalRestored = 0;
        for (Map.Entry<String, Map<String, Object>> storeEntry : validated.entrySet()) {
            String storeName = storeEntry.getKey();
            Map<String, Object> values = storeEntry.getValue();
            if (values == null || values.isEmpty()) continue;
            SharedPreferences sp = prefsCtx.getSharedPreferences(storeName, Context.MODE_PRIVATE);
            if (sp == null) continue;
            SharedPreferences.Editor editor = sp.edit();
            int written = writeMapToEditor(values, editor);
            if (written > 0) {
                if (!editor.commit()) {
                    editor.apply();
                }
                totalRestored += written;
            }
        }
        reloadAllCoreStores(prefsCtx);
        return totalRestored;
    }

    /** Applies a validated backup into an explicit store map (used by pure-JVM tests without Android Context). */
    static int applyBackupToPrefsMap(String json, Map<String, SharedPreferences> targetStores) {
        Map<String, Map<String, Object>> validated = parseAndValidateForImport(json);
        if (targetStores == null) return 0;
        int totalRestored = 0;
        for (Map.Entry<String, Map<String, Object>> storeEntry : validated.entrySet()) {
            SharedPreferences sp = targetStores.get(storeEntry.getKey());
            if (sp == null) continue;
            SharedPreferences.Editor editor = sp.edit();
            int written = writeMapToEditor(storeEntry.getValue(), editor);
            if (written > 0) {
                if (!editor.commit()) {
                    editor.apply();
                }
                totalRestored += written;
            }
        }
        return totalRestored;
    }

    private static int writeMapToEditor(Map<String, Object> values, SharedPreferences.Editor editor) {
        int restored = 0;
        for (Map.Entry<String, Object> e : values.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            if (key == null || v == null) continue;
            if (v instanceof Boolean) {
                editor.putBoolean(key, (Boolean) v);
                restored++;
            } else if (v instanceof Integer) {
                editor.putInt(key, (Integer) v);
                restored++;
            } else if (v instanceof Long) {
                editor.putLong(key, (Long) v);
                restored++;
            } else if (v instanceof Float) {
                editor.putFloat(key, (Float) v);
                restored++;
            } else if (v instanceof String) {
                editor.putString(key, (String) v);
                restored++;
            } else if (v instanceof Set<?>) {
                @SuppressWarnings("unchecked")
                Set<String> set = (Set<String>) v;
                editor.putStringSet(key, set);
                restored++;
            }
        }
        return restored;
    }

    /** Reloads every core static config cache from disk immediately after restore. */
    public static void reloadAllCoreStores(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Context ctx = app != null ? app : context;
        try {
            ColgramConfig.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
        try {
            ColgramDesignConfig.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
        try {
            ColgramPremiumConfig.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
        try {
            ColgramShieldConfig.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
        try {
            ColgramNotificationPrefs.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
        try {
            ColgramFolderMetaStore.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
        try {
            ColgramLocalProfileStore.reloadFromDisk(ctx);
        } catch (Throwable ignored) {}
    }

    /** Legacy single-editor staging helper (applies secret/path blocklist on v1 or v2 secure store). */
    static int applyJsonToEditor(String json, SharedPreferences.Editor editor) {
        Map<String, Map<String, Object>> validated = parseAndValidateForImport(json);
        Map<String, Object> secure = validated.get(PREFS_SECURE);
        if (secure == null || secure.isEmpty()) {
            return 0;
        }
        return writeMapToEditor(secure, editor);
    }

    /** Deterministic canonical JSON serializer used for SHA-256 digest computation across JVMs. */
    static String canonicalJson(Object val) {
        StringBuilder sb = new StringBuilder();
        appendCanonical(val, sb);
        return sb.toString();
    }

    private static void appendCanonical(Object val, StringBuilder sb) {
        if (val == null) {
            sb.append("null");
            return;
        }
        if (val instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) val;
            TreeSet<String> keys = new TreeSet<>();
            for (Object k : map.keySet()) {
                if (k != null) keys.add(String.valueOf(k));
            }
            sb.append('{');
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                appendQuoted(k, sb);
                sb.append(':');
                appendCanonical(map.get(k), sb);
            }
            sb.append('}');
            return;
        }
        if (val instanceof List<?>) {
            List<?> list = (List<?>) val;
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                appendCanonical(list.get(i), sb);
            }
            sb.append(']');
            return;
        }
        if (val instanceof String) {
            appendQuoted((String) val, sb);
            return;
        }
        if (val instanceof Boolean) {
            sb.append(((Boolean) val) ? "true" : "false");
            return;
        }
        if (val instanceof Integer || val instanceof Long) {
            sb.append(((Number) val).longValue());
            return;
        }
        if (val instanceof Number) {
            sb.append(((Number) val).doubleValue());
            return;
        }
        appendQuoted(String.valueOf(val), sb);
    }

    private static String prettyJson(Object val, int depth) {
        StringBuilder sb = new StringBuilder();
        appendPretty(val, depth, sb);
        return sb.toString();
    }

    private static void appendIndent(int depth, StringBuilder sb) {
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
    }

    private static void appendPretty(Object val, int depth, StringBuilder sb) {
        if (val == null) {
            sb.append("null");
            return;
        }
        if (val instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) val;
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int i = 0;
            int n = map.size();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                appendIndent(depth + 1, sb);
                appendQuoted(String.valueOf(e.getKey()), sb);
                sb.append(": ");
                appendPretty(e.getValue(), depth + 1, sb);
                if (++i < n) sb.append(',');
                sb.append('\n');
            }
            appendIndent(depth, sb);
            sb.append('}');
            return;
        }
        if (val instanceof List<?>) {
            List<?> list = (List<?>) val;
            if (list.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                appendIndent(depth + 1, sb);
                appendPretty(list.get(i), depth + 1, sb);
                if (i + 1 < list.size()) sb.append(',');
                sb.append('\n');
            }
            appendIndent(depth, sb);
            sb.append(']');
            return;
        }
        appendCanonical(val, sb);
    }

    private static void appendQuoted(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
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
        sb.append('"');
    }

    private static int asInt(Object v, int fallback) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        return fallback;
    }

    static String sha256Hex(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        char[] hexChars = "0123456789abcdef".toCharArray();
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int b = digest[i] & 0xFF;
            out[i * 2] = hexChars[b >>> 4];
            out[i * 2 + 1] = hexChars[b & 0x0F];
        }
        return new String(out);
    }

    /** Minimal strict RFC 8259 JSON parser (pure Java, zero Android org.json stub dependency). */
    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s;
            this.pos = 0;
        }

        Object parseRoot() {
            skipWs();
            Object v = parseValue();
            skipWs();
            if (pos != s.length()) {
                throw new IllegalArgumentException("Unexpected trailing JSON content at pos " + pos);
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
            throw new IllegalArgumentException("Unexpected JSON char '" + c + "' at pos " + pos);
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
                    throw new IllegalArgumentException("Unterminated JSON object");
                }
                char c = s.charAt(pos);
                if (c == '}') {
                    pos++;
                    return map;
                }
                if (c == ',') {
                    pos++;
                } else {
                    throw new IllegalArgumentException("Expected ',' or '}' at pos " + pos);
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
                    throw new IllegalArgumentException("Unterminated JSON array");
                }
                char c = s.charAt(pos);
                if (c == ']') {
                    pos++;
                    return list;
                }
                if (c == ',') {
                    pos++;
                } else {
                    throw new IllegalArgumentException("Expected ',' or ']' at pos " + pos);
                }
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("Unterminated JSON escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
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
                            throw new IllegalArgumentException("Invalid JSON escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Object parseLiteral(String lit, Object value) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Invalid JSON literal at pos " + pos);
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
                throw new IllegalArgumentException("Invalid JSON number '" + token + "'", nfe);
            }
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at pos " + pos);
            }
            pos++;
        }
    }

    /** Writes backup JSON cleanly to {@code target} in UTF-8. */
    public static File exportToFile(Context context, File target) throws IOException {
        return exportToFile(context, target, false);
    }

    public static File exportToFile(Context context, File target, boolean includeNetworkLinks) throws IOException {
        if (target == null) {
            throw new IOException("Backup target file is null");
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create backup directory: " + parent);
        }
        String json = exportToJson(context, includeNetworkLinks);
        File tmp = new File(parent != null ? parent : target.getAbsoluteFile().getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(json.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        if (target.exists() && !target.delete()) {
            // Fall back to direct overwrite if delete fails.
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            } finally {
                if (tmp.exists()) tmp.delete();
            }
        }
        return target;
    }

    private static final String ENC_PREFIX = "COLGRAM_ENC1:";
    private static final byte[] BACKUP_AAD = "ColgramBackupV1".getBytes(StandardCharsets.UTF_8);

    public static boolean isEncryptedBackup(String payload) {
        return payload != null && payload.trim().startsWith(ENC_PREFIX);
    }

    /** Exports settings wrapped in AES-256-GCM using PBKDF2-HMAC-SHA256 from {@code passphrase}. */
    public static String exportEncrypted(Context context, char[] passphrase) throws IOException {
        return exportEncrypted(context, passphrase, false);
    }

    public static String exportEncrypted(Context context, char[] passphrase, boolean includeNetworkLinks) throws IOException {
        if (passphrase == null || passphrase.length == 0) {
            return exportToJson(context, includeNetworkLinks);
        }
        try {
            byte[] plain = exportToJson(context, includeNetworkLinks).getBytes(StandardCharsets.UTF_8);
            byte[] salt = ColgramCryptoVault.newSalt();
            byte[] key = ColgramCryptoVault.deriveKey(passphrase, salt);
            try {
                byte[] sealed = ColgramCryptoVault.encryptWithAad(key, plain, BACKUP_AAD);
                byte[] combined = new byte[salt.length + sealed.length];
                System.arraycopy(salt, 0, combined, 0, salt.length);
                System.arraycopy(sealed, 0, combined, salt.length, sealed.length);
                return ENC_PREFIX + android.util.Base64.encodeToString(combined, android.util.Base64.NO_WRAP);
            } finally {
                ColgramCryptoVault.zeroize(key);
                ColgramCryptoVault.zeroize(plain);
            }
        } catch (Exception e) {
            throw new IOException("Encrypted backup failed: " + e.getMessage(), e);
        }
    }

    /** Decrypts and imports either an encrypted backup payload or plain v1/v2 JSON. */
    public static int importAuto(Context context, String payload, char[] passphrase) throws IOException {
        if (isEncryptedBackup(payload)) {
            if (passphrase == null || passphrase.length == 0) {
                throw new IOException("Passphrase required for encrypted backup");
            }
            try {
                String b64 = payload.trim().substring(ENC_PREFIX.length()).trim();
                byte[] combined = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
                if (combined.length < 16 + 30) {
                    throw new IOException("Corrupt encrypted backup");
                }
                byte[] salt = Arrays.copyOfRange(combined, 0, 16);
                byte[] sealed = Arrays.copyOfRange(combined, 16, combined.length);
                byte[] key = ColgramCryptoVault.deriveKey(passphrase, salt);
                byte[] plain = null;
                try {
                    plain = ColgramCryptoVault.decryptWithAad(key, sealed, BACKUP_AAD);
                    return importFromJson(context, new String(plain, StandardCharsets.UTF_8));
                } finally {
                    ColgramCryptoVault.zeroize(key);
                    ColgramCryptoVault.zeroize(plain);
                }
            } catch (IOException ioe) {
                throw ioe;
            } catch (IllegalArgumentException iae) {
                throw iae;
            } catch (Exception e) {
                throw new IOException("Wrong passphrase or corrupt encrypted backup", e);
            }
        }
        return importFromJson(context, payload);
    }

    /** Reads backup JSON from {@code source} and restores settings into Colgram config. */
    public static int importFromFile(Context context, File source) throws IOException {
        if (source == null || !source.isFile()) {
            throw new IOException("Backup file not found");
        }
        byte[] data;
        try (FileInputStream fis = new FileInputStream(source);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            data = bos.toByteArray();
        }
        return importFromJson(context, new String(data, StandardCharsets.UTF_8));
    }
}
