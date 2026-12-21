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

    private static volatile int lastSkippedCount = 0;

    private ColgramSettingsBackup() {}

    /** Number of entries skipped due to type conflicts during the most recent import call. */
    public static int getLastSkippedCount() {
        return lastSkippedCount;
    }

    /**
     * Returns the expected preference value type ({@code "bool"}, {@code "int"}, {@code "long"},
     * {@code "float"}, {@code "string"}, {@code "string_set"}) for known keys across all 15
     * backup stores, or {@code null} for unknown/dynamic keys (checked against live store on import).
     */
    public static String expectedTypeForKey(String storeName, String key) {
        if (storeName == null || key == null) return null;
        switch (storeName) {
            case PREFS_SECURE:
                if (key.startsWith("anti_delete_bypass_dialog_") || key.startsWith("keep_del_muted_dm_")) {
                    return "bool";
                }
                if (key.startsWith("miniapp_pip_pos_") || key.startsWith("pin_")
                        || key.startsWith("colgram_img_wp_") || key.startsWith("colgram_video_wp_")) {
                    return "string";
                }
                switch (key) {
                    case "anti_delete_max_media_mb":
                    case "auto_reply_audience":
                    case "auto_reply_cooldown_sec":
                    case "auto_reply_end_min":
                    case "auto_reply_start_min":
                    case "cloak_init_version_bump":
                    case "defender_fixed_total":
                    case "defender_p2p_blocked":
                    case "defender_trackers_stripped":
                    case "live_wallpaper_style":
                    case "miniapp_pip_max_windows":
                        return "int";
                    case "defender_last_scan_ms":
                    case "last_auto_update_check_ms":
                        return "long";
                    case "auto_reply_away_text":
                    case "auto_reply_blacklist_csv":
                    case "auto_reply_text":
                    case "browser_route_mode":
                    case "browser_route_socks":
                    case "colemailer_bot_token":
                    case "colemailer_mute_mode":
                    case "colemailer_state_v1":
                    case "custom_masque_edge_host_port":
                    case "custom_storage_dir":
                    case "github_update_repo":
                    case "keyword_alerts_list":
                    case "pending_upstream_tag":
                    case "quick_bar_items":
                    case "relay_url":
                    case "spoof_device_model":
                    case "spoof_system_lang":
                    case "spoof_system_version":
                        return "string";
                    case "always_background_enabled":
                    case "always_online_mode":
                    case "anti_delete_auto_pin_never_expire":
                    case "anti_delete_enabled":
                    case "anti_delete_groups_channels_media":
                    case "anti_delete_highlight":
                    case "anti_delete_self_enabled":
                    case "anti_delete_wipe_row":
                    case "auto_compress_storage_enabled":
                    case "auto_hide_phone_number":
                    case "auto_proxy_enabled":
                    case "auto_reply_enabled":
                    case "auto_reply_groups":
                    case "auto_reply_only_when_away":
                    case "auto_reply_schedule_enabled":
                    case "auto_reply_to_bots":
                    case "auto_update_enabled":
                    case "builtin_proxy_enabled":
                    case "bypass_flag_secure":
                    case "chat_wallpaper_enabled":
                    case "cloak_enabled":
                    case "cloak_user_explicit":
                    case "colemailer_autosub_enabled":
                    case "colemailer_broadcaster_enabled":
                    case "colemailer_commands_enabled":
                    case "colemailer_notif_filter_enabled":
                    case "colemailer_save_leads_enabled":
                    case "colgram_cloak_reinit_v2":
                    case "colgram_cloak_v3_default_on":
                    case "colgram_defaults_v3_migrated":
                    case "colgram_defaults_v4_cap_migrated":
                    case "colgram_explicit_uncapped_local_v5":
                    case "colgram_pre_v4_unlimited_optin":
                    case "colgram_save_leads_optin_v1":
                    case "colgram_session_hygiene_v1":
                    case "colgram_singular_storage_v5_migrated":
                    case "colgram_singular_storage_v6_migrated":
                    case "confirm_calls_enabled":
                    case "confirm_links_enabled":
                    case "confirm_stickers_enabled":
                    case "contact_sync_opt_in":
                    case "cyber_theme_enabled":
                    case "dc_remap_enabled":
                    case "defender_auto_close":
                    case "defender_bg_heal_enabled":
                    case "defender_block_bot_location":
                    case "defender_block_voip_p2p":
                    case "defender_enabled":
                    case "defender_strip_trackers":
                    case "defender_webview_hardening":
                    case "doh_resolver_enabled":
                    case "dpi_bypass_enabled":
                    case "edit_history_enabled":
                    case "exclude_stock_tg_from_vpn":
                    case "fake_chat_enabled":
                    case "filter_other_tg_apps":
                    case "forward_no_quote_enabled":
                    case "ghost_offline_mode":
                    case "ghost_read_receipts":
                    case "ghost_typing_indicator":
                    case "hide_phone_local_enabled":
                    case "hide_screenshot_notify_enabled":
                    case "ipv6_bypass_enabled":
                    case "keyword_alerts_enabled":
                    case "live_wallpaper_waves_v2":
                    case "max_anon_prev_always_online":
                    case "max_anon_prev_auto_hide_phone":
                    case "max_anon_prev_auto_proxy":
                    case "max_anon_prev_bypass_flag_secure":
                    case "max_anon_prev_cloak_enabled":
                    case "max_anon_prev_confirm_calls":
                    case "max_anon_prev_confirm_links":
                    case "max_anon_prev_doh_enabled":
                    case "max_anon_prev_forward_no_quote":
                    case "max_anon_prev_ghost_online":
                    case "max_anon_prev_ghost_read":
                    case "max_anon_prev_ghost_typing":
                    case "max_anon_prev_hide_phone_local":
                    case "max_anon_prev_hide_screenshot_notify":
                    case "max_anon_prev_saved":
                    case "max_anon_prev_stealth_stories":
                    case "max_anon_prev_strict_proxy_security":
                    case "max_anonymity_enabled":
                    case "message_logger_enabled":
                    case "miniapp_pip_enabled":
                    case "netpulse_mobile_v2_enabled":
                    case "observed_last_seen":
                    case "pinned_bg_notification_enabled":
                    case "preserve_deleted_media":
                    case "proxy_browser_enabled":
                    case "quick_bar_enabled":
                    case "sandbox_storage_enabled":
                    case "save_onetime_media_enabled":
                    case "show_message_id_menu":
                    case "show_message_seconds":
                    case "spam_guard_enabled":
                    case "stealth_stories_enabled":
                    case "strict_proxy_security_enabled":
                    case "system_dpi_vpn_enabled":
                    case "tls_mimic_enabled":
                    case "unlimited_memory_enabled":
                    case "warp_enabled":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_DESIGN:
                switch (key) {
                    case "accent_color":
                    case "card_style":
                    case "chat_density":
                    case "corner_radius_dp":
                    case "custom_surface_color":
                    case "koliti_orb_alpha_pct":
                    case "koliti_orb_dock":
                    case "koliti_orb_size_dp":
                    case "neon_intensity":
                    case "quick_bar_placement":
                    case "selection_circle_mode":
                    case "surface_preset":
                        return "int";
                    case "custom_header_title":
                    case "koliti_avatar_path":
                    case "koliti_custom_name":
                        return "string";
                    case "download_speed_boost":
                    case "hide_dividers":
                    case "menu_effects_enabled":
                    case "show_header_shield":
                    case "smart_color_contrast":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_BOTTOM_BAR:
                switch (key) {
                    case "bottom_bar_extra_buttons":
                    case "bottom_bar_disabled_native_tabs":
                    case "bottom_bar_discovered_native_tabs":
                        return "string";
                    case "bottom_bar_user_customized":
                    case "bottom_bar_cg29_default_migrated":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_PREMIUM:
                switch (key) {
                    case "default_start_folder_id":
                        return "int";
                    case "local_double_tap_reaction":
                        return "string";
                    case "auto_hide_archive":
                    case "block_sponsored_ads":
                    case "bypass_noforwards":
                    case "hide_premium_upsells":
                    case "hide_stories":
                    case "local_translator":
                    case "local_voice_transcribe":
                    case "local_voice_transcribe_first":
                    case "saved_tags":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_NOTIFICATIONS:
                switch (key) {
                    case "chat_scope":
                    case "cooldown_seconds":
                    case "display_style":
                    case "lockscreen_mode":
                    case "quiet_end_hour":
                    case "quiet_start_hour":
                    case "vibration_mode":
                        return "int";
                    case "muted_account_keys":
                        return "string";
                    case "all_accounts_notifications":
                    case "cat_bypass":
                    case "cat_colemailer":
                    case "cat_defender":
                    case "cat_deleted":
                    case "cat_edited":
                    case "cat_ota":
                    case "cat_storage":
                    case "defender_critical_only":
                    case "group_notifications":
                    case "ignore_muted_chats":
                    case "ignore_self_actions":
                    case "master_enabled":
                    case "quiet_hours_enabled":
                    case "quiet_suppress_completely":
                    case "show_content_preview":
                    case "sound_enabled":
                    case "suppress_active_chat":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_SHIELD:
                switch (key) {
                    case "autodownload_max_mobile_mb":
                    case "autodownload_max_wifi_mb":
                    case "storage_hard_cap_mb":
                        return "int";
                    case "anti_ping_auto_clear_server_mentions":
                    case "anti_ping_strangers_big_groups":
                    case "colgram_shield_cg30_cap_1536_v1":
                    case "colgram_shield_singular_v5_migrated":
                    case "colgram_shield_singular_v6_migrated":
                    case "collapse_spam_pings_enabled":
                    case "data_saver_mode_enabled":
                    case "infinite_virtual_storage_enabled":
                    case "lazy_shadow_vault_enabled":
                    case "malware_download_shield_enabled":
                    case "shield_cg27_purge_false_collapsed_v1":
                    case "shield_cg27_silent_antiping_v1":
                    case "storage_cap_enabled":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_AI:
                switch (key) {
                    case "ctx_override":
                    case "embedded_core_rev":
                    case "idle_unload_sec":
                    case "kv_quant_bits":
                    case "temperature_pct":
                    case "threads_override":
                        return "int";
                    case "orb_offset_y_dp":
                    case "voice_pitch":
                    case "voice_speech_rate":
                        return "float";
                    case "active_model_id":
                    case "custom_mmproj_path":
                    case "custom_model_path":
                    case "voice_clone_api_key":
                    case "voice_clone_endpoint":
                    case "voice_clone_voice_id":
                    case "voice_reference_path":
                        return "string";
                    case "cross_chat_rag_enabled":
                    case "enable_thinking":
                    case "flash_attn":
                    case "idle_unload_migrated_v4":
                    case "kv_migrated_q8_v1":
                    case "orb_enabled":
                    case "voice_over_enabled":
                    case "web_search_enabled":
                        return "bool";
                    default:
                        return null;
                }
            case PREFS_PLUGINS:
                if ("catalog_url".equals(key)) return "string";
                if (key.startsWith("plugin_enabled_")) return "bool";
                return null;
            case PREFS_POST_BUTTONS:
                if ("saved_presets_v1".equals(key) || "bot_record_global".equals(key)
                        || key.startsWith("bot_record_dialog_")) {
                    return "string";
                }
                return null;
            case PREFS_TEMPMAIL:
                if ("auto_refresh".equals(key)) return "bool";
                if ("custom_provider_seeds".equals(key)) return "string";
                return null;
            case PREFS_FOLDER_META:
                if (key.startsWith("tags_enabled_a") || key.startsWith("rtitle_noanim_a")) return "bool";
                if (key.startsWith("color_a")) return "int";
                if (key.startsWith("order_a") || key.startsWith("rtitle_text_a")
                        || key.startsWith("rtitle_ent_a")) {
                    return "string";
                }
                return null;
            case PREFS_LOCAL_PROFILE:
                if (key.startsWith("enabled_a")) return "bool";
                if (key.startsWith("cosmetics_a") || key.startsWith("gifts_a")) return "string";
                return null;
            case PREFS_SUBSCRIPTION:
                if ("node_index".equals(key) || "node_total".equals(key)) return "int";
                if ("link".equals(key) || "node_name".equals(key)
                        || "node_protocol".equals(key) || "source_url".equals(key)) {
                    return "string";
                }
                return null;
            case PREFS_PROXIES:
                if ("manual_proxy_identities".equals(key)) return "string_set";
                return null;
            case PREFS_WARP_MASQUE:
                if ("edge_override".equals(key)) return "string";
                return null;
            default:
                return null;
        }
    }

    private static boolean matchesExistingType(Object existingVal, Object newVal) {
        if (existingVal == null || newVal == null) return true;
        if (existingVal instanceof Boolean) return newVal instanceof Boolean;
        if (existingVal instanceof Integer) return newVal instanceof Integer;
        if (existingVal instanceof Long) return newVal instanceof Long;
        if (existingVal instanceof Float) return newVal instanceof Float;
        if (existingVal instanceof String) return newVal instanceof String;
        if (existingVal instanceof Set<?>) return newVal instanceof Set<?>;
        return false;
    }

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
        return parseAndValidateForImportInternal(json, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> parseAndValidateForImportInternal(String json, int[] skippedOut) {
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
                Map<String, Object> decoded = decodeStoreEntries(
                        PREFS_SECURE, (Map<String, Object>) entriesObj, false, skippedOut);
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
                Map<String, Object> decoded = decodeStoreEntries(
                        storeName, (Map<String, Object>) se.getValue(), allowNetwork, skippedOut);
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
                                                          boolean allowNetwork,
                                                          int[] skippedOut) {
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
            String expectedType = expectedTypeForKey(storeName, key);
            if (expectedType != null && !expectedType.equals(type)) {
                if (skippedOut != null && skippedOut.length > 0) skippedOut[0]++;
                continue;
            }
            switch (type) {
                case "bool":
                    if (valObj instanceof Boolean) {
                        out.put(key, valObj);
                    } else if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
                    break;
                case "int":
                    if (valObj instanceof Number) {
                        out.put(key, Integer.valueOf(((Number) valObj).intValue()));
                    } else if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
                    break;
                case "long":
                    if (valObj instanceof Number) {
                        out.put(key, Long.valueOf(((Number) valObj).longValue()));
                    } else if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
                    break;
                case "float":
                    if (valObj instanceof Number) {
                        out.put(key, Float.valueOf(((Number) valObj).floatValue()));
                    } else if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
                    break;
                case "string":
                    if (valObj instanceof String) {
                        out.put(key, valObj);
                    } else if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
                    break;
                case "string_set":
                    if (valObj instanceof List<?>) {
                        Set<String> set = new HashSet<>();
                        for (Object el : (List<?>) valObj) {
                            if (el != null) set.add(String.valueOf(el));
                        }
                        out.put(key, set);
                    } else if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
                    break;
                default:
                    if (skippedOut != null && skippedOut.length > 0) {
                        skippedOut[0]++;
                    }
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
        int[] skipped = new int[]{0};
        // Validate completely (including SHA-256 and known key types) BEFORE touching any SharedPreferences!
        Map<String, Map<String, Object>> validated = parseAndValidateForImportInternal(json, skipped);
        Context app = context.getApplicationContext();
        Context prefsCtx = app != null ? app : context;

        int totalRestored = 0;
        for (Map.Entry<String, Map<String, Object>> storeEntry : validated.entrySet()) {
            String storeName = storeEntry.getKey();
            Map<String, Object> values = storeEntry.getValue();
            if (values == null || values.isEmpty()) continue;
            SharedPreferences sp = prefsCtx.getSharedPreferences(storeName, Context.MODE_PRIVATE);
            if (sp == null) continue;
            Map<String, ?> existing = null;
            try {
                existing = sp.getAll();
            } catch (Throwable ignored) {}
            SharedPreferences.Editor editor = sp.edit();
            int written = writeMapToEditor(values, editor, existing, skipped);
            if (written > 0) {
                if (!editor.commit()) {
                    editor.apply();
                }
                totalRestored += written;
            }
        }
        lastSkippedCount = skipped[0];
        reloadAllCoreStores(prefsCtx);
        return totalRestored;
    }

    /** Applies a validated backup into an explicit store map (used by pure-JVM tests without Android Context). */
    static int applyBackupToPrefsMap(String json, Map<String, SharedPreferences> targetStores) {
        int[] skipped = new int[]{0};
        Map<String, Map<String, Object>> validated = parseAndValidateForImportInternal(json, skipped);
        if (targetStores == null) {
            lastSkippedCount = skipped[0];
            return 0;
        }
        int totalRestored = 0;
        for (Map.Entry<String, Map<String, Object>> storeEntry : validated.entrySet()) {
            SharedPreferences sp = targetStores.get(storeEntry.getKey());
            if (sp == null) continue;
            Map<String, ?> existing = null;
            try {
                existing = sp.getAll();
            } catch (Throwable ignored) {}
            SharedPreferences.Editor editor = sp.edit();
            int written = writeMapToEditor(storeEntry.getValue(), editor, existing, skipped);
            if (written > 0) {
                if (!editor.commit()) {
                    editor.apply();
                }
                totalRestored += written;
            }
        }
        lastSkippedCount = skipped[0];
        return totalRestored;
    }

    private static int writeMapToEditor(Map<String, Object> values, SharedPreferences.Editor editor) {
        return writeMapToEditor(values, editor, null, null);
    }

    private static int writeMapToEditor(Map<String, Object> values,
                                        SharedPreferences.Editor editor,
                                        Map<String, ?> existing,
                                        int[] skippedOut) {
        int restored = 0;
        for (Map.Entry<String, Object> e : values.entrySet()) {
            String key = e.getKey();
            Object v = e.getValue();
            if (key == null || v == null) continue;
            if (existing != null) {
                Object existingVal = existing.get(key);
                if (existingVal != null && !matchesExistingType(existingVal, v)) {
                    if (skippedOut != null && skippedOut.length > 0) skippedOut[0]++;
                    continue;
                }
            }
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
