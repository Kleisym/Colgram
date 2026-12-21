package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CG27 Track C pure-JVM unit tests covering:
 * 1. `.colgram-settings` v2 multi-store round-trip (all 11 portable stores + opt-in network links)
 * 2. Secret, API key, bot token, and local file-path stripping on BOTH export and import
 * 3. Mandatory SHA-256 tamper/corruption rejection before mutating any preferences
 * 4. Backward compatibility with v1 single-store JSON (including secret stripping on v1 import)
 * 5. `ColgramDesignConfig.reloadFromDisk()` live RAM cache refresh + revision bump
 * 6. `ColgramBottomBarPolicy` 6-tab classification and simultaneous Calls + Settings coexistence
 */
public final class ColgramCg27UiExportTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg27UiExportTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg27UiExportTest FAILED [" + checks + "]: "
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
                        store.remove((String) args[0]);
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) {
                        return Boolean.TRUE;
                    }
                    if ("apply".equals(name)) {
                        return null;
                    }
                    return proxy;
                }
        );
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("edit".equals(name)) {
                        return editor;
                    }
                    if ("contains".equals(name)) {
                        return store.containsKey((String) args[0]);
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Integer ? v : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Long ? v : args[1];
                    }
                    if ("getFloat".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Float ? v : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getStringSet".equals(name)) {
                        Object v = store.get((String) args[0]);
                        return v instanceof Set<?> ? v : args[1];
                    }
                    if ("getAll".equals(name)) {
                        return new HashMap<>(store);
                    }
                    return null;
                }
        );
    }

    private static void testV2RoundTripAndSecretStripping() {
        checkEq(2, ColgramSettingsBackup.SCHEMA_VERSION, "schema version must be 2");

        Map<String, Map<String, ?>> source = new LinkedHashMap<>();

        Map<String, Object> secure = new LinkedHashMap<>();
        secure.put("anti_delete_enabled", Boolean.TRUE);
        secure.put("quick_bar_items", "ghost,proxy,theme");
        secure.put("colemailer_commands_enabled", Boolean.FALSE);
        secure.put("sample_float", Float.valueOf(1.5f));
        secure.put("sample_long", Long.valueOf(9876543210L));
        secure.put("sample_set", new HashSet<>(Arrays.asList("alpha", "beta")));
        // Secrets / local paths / ephemeral keys that MUST be stripped:
        secure.put("colemailer_bot_token", "123456:SECRET_BOT_TOKEN");
        secure.put("custom_storage_dir", "/storage/emulated/0/ColgramPrivate");
        secure.put("colgram_img_wp_chat_1", "/data/local/wp.png");
        secure.put("colgram_video_wp_chat_2", "/data/local/wp.mp4");
        secure.put("legacy_migrated_v1", Boolean.TRUE);
        source.put("colgram_secure_config", secure);

        Map<String, Object> design = new LinkedHashMap<>();
        design.put("accent_color", Integer.valueOf(0xFF06B6D4));
        design.put("menu_effects_enabled", Boolean.FALSE);
        design.put("koliti_avatar_path", "/data/user/0/avatar.png"); // MUST strip
        source.put("colgram_design_studio", design);

        Map<String, Object> prefs = new LinkedHashMap<>();
        prefs.put("bottom_bar_extra_buttons", "koliti,settings");
        prefs.put("bottom_bar_disabled_native_tabs", "news");
        // Secrets in colgram_prefs MUST be stripped:
        prefs.put("antispam_api_id_0", "99999");
        prefs.put("antispam_api_hash_0", "deadbeefhash");
        prefs.put("antispam_phone_0", "+79990001122");
        prefs.put("antispam_password_0", "SuperSecret2FA");
        source.put("colgram_prefs", prefs);

        source.put("colgram_premium_config", Collections.singletonMap("saved_tags_enabled", Boolean.TRUE));
        source.put("colgram_notification_prefs", Collections.singletonMap("quiet_hours_enabled", Boolean.TRUE));

        Map<String, Object> shield = new LinkedHashMap<>();
        shield.put("anti_ping_strangers_big_groups", Boolean.TRUE);
        shield.put("collapse_spam_pings_enabled", Boolean.FALSE);
        shield.put("shield_cg27_silent_antiping_v1_migrated", Boolean.TRUE); // MUST strip
        source.put("colgram_shield_config", shield);

        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("active_model_id", "qwen3-4b");
        ai.put("voice_clone_api_key", "sk-secret-voice-key"); // MUST strip
        ai.put("custom_model_path", "/sdcard/model.gguf"); // MUST strip
        source.put("colgram_ai_prefs", ai);

        Map<String, Object> plugins = new LinkedHashMap<>();
        plugins.put("catalog_url", "https://example.org/catalog.json");
        plugins.put("plugin_enabled_demo", Boolean.TRUE);
        plugins.put("random_cache_blob", "ignore-me"); // not allowlisted
        source.put("colgram_plugins_prefs", plugins);

        Map<String, Object> postButtons = new LinkedHashMap<>();
        postButtons.put("saved_presets_v1", "[{\"title\":\"Buy\"}]");
        postButtons.put("bot_token_raw", "999:BAD"); // not allowlisted + blocked
        source.put("colgram_post_buttons_prefs", postButtons);

        Map<String, Object> tempmail = new LinkedHashMap<>();
        tempmail.put("auto_refresh", Boolean.TRUE);
        tempmail.put("custom_provider_seeds", "mail.example");
        tempmail.put("mailTmToken", "eyJ-secret-mailbox-jwt"); // not allowlisted
        source.put("colgram_tempmail", tempmail);

        Map<String, Object> folderMeta = new LinkedHashMap<>();
        folderMeta.put("local_folder_tags_enabled", Boolean.TRUE);
        folderMeta.put("filter_color_2", Integer.valueOf(3));
        source.put("colgram_folder_meta", folderMeta);

        // Opt-in network stores:
        Map<String, Object> sub = new LinkedHashMap<>();
        sub.put("link", "https://vpn.example/sub/secret-token");
        sub.put("node_name", "NL-1");
        Map<String, Object> proxies = new LinkedHashMap<>();
        proxies.put("manual_proxy_identities", new HashSet<>(Collections.singletonList("socks5://1.2.3.4:1080")));
        proxies.put("alive_nodes", "transient-ignored");
        Map<String, Object> masque = new LinkedHashMap<>();
        masque.put("edge_override", "162.159.192.1:2408");
        masque.put("last_trace", "transient-trace");
        source.put("colgram_subscription", sub);
        source.put("colgram_proxies", proxies);
        source.put("colgram_warp_masque", masque);

        // Default export (includeNetworkLinks == false): all 11 portable stores, zero secrets, zero network links!
        String jsonDefault = ColgramSettingsBackup.serializeStores(source, 1733550000000L, false);
        check(jsonDefault.contains("\"format\": \"colgram-settings\""), "v2 format header");
        check(jsonDefault.contains("\"schema\": 2"), "v2 schema field");
        check(!jsonDefault.contains("SECRET_BOT_TOKEN"), "colemailer_bot_token stripped on export");
        check(!jsonDefault.contains("ColgramPrivate"), "custom_storage_dir stripped on export");
        check(!jsonDefault.contains("avatar.png"), "koliti_avatar_path stripped on export");
        check(!jsonDefault.contains("SuperSecret2FA"), "antispam_password stripped on export");
        check(!jsonDefault.contains("deadbeefhash"), "antispam_api_hash stripped on export");
        check(!jsonDefault.contains("sk-secret-voice-key"), "voice_clone_api_key stripped on export");
        check(!jsonDefault.contains("model.gguf"), "custom_model_path stripped on export");
        check(!jsonDefault.contains("eyJ-secret-mailbox-jwt"), "mailTmToken stripped on export");
        check(!jsonDefault.contains("colgram_img_wp_"), "image wallpaper path stripped on export");
        check(!jsonDefault.contains("colgram_video_wp_"), "video wallpaper path stripped on export");
        check(!jsonDefault.contains("vpn.example"), "VPN subscription excluded by default");
        check(!jsonDefault.contains("manual_proxy_identities"), "manual proxies excluded by default");
        check(!jsonDefault.contains("edge_override"), "MASQUE edge excluded by default");

        Map<String, Map<String, Object>> parsedDefault = ColgramSettingsBackup.parseAndValidateForImport(jsonDefault);
        checkEq(11, parsedDefault.size(), "all 11 portable stores round-tripped");
        checkEq(Boolean.TRUE, parsedDefault.get("colgram_secure_config").get("anti_delete_enabled"), "bool restored");
        checkEq(Float.valueOf(1.5f), parsedDefault.get("colgram_secure_config").get("sample_float"), "float restored");
        checkEq(Long.valueOf(9876543210L), parsedDefault.get("colgram_secure_config").get("sample_long"), "long restored");
        checkEq(new HashSet<>(Arrays.asList("alpha", "beta")),
                parsedDefault.get("colgram_secure_config").get("sample_set"), "string_set restored");
        checkEq(Integer.valueOf(0xFF06B6D4), parsedDefault.get("colgram_design_studio").get("accent_color"), "design int restored");
        checkEq("koliti,settings", parsedDefault.get("colgram_prefs").get("bottom_bar_extra_buttons"), "bottom bar restored");
        checkEq(Integer.valueOf(3), parsedDefault.get("colgram_folder_meta").get("filter_color_2"), "folder meta restored");
        check(!parsedDefault.get("colgram_plugins_prefs").containsKey("random_cache_blob"), "non-allowlisted plugin key excluded");

        // Opt-in network export (includeNetworkLinks == true): includes ONLY allowlisted network keys!
        String jsonWithNet = ColgramSettingsBackup.serializeStores(source, 1733550000000L, true);
        Map<String, Map<String, Object>> parsedNet = ColgramSettingsBackup.parseAndValidateForImport(jsonWithNet);
        checkEq(14, parsedNet.size(), "11 portable + 3 opt-in network stores");
        checkEq("https://vpn.example/sub/secret-token", parsedNet.get("colgram_subscription").get("link"), "opt-in sub link");
        checkEq(new HashSet<>(Collections.singletonList("socks5://1.2.3.4:1080")),
                parsedNet.get("colgram_proxies").get("manual_proxy_identities"), "opt-in manual proxies");
        check(!parsedNet.get("colgram_proxies").containsKey("alive_nodes"), "transient alive_nodes stripped");
        checkEq("162.159.192.1:2408", parsedNet.get("colgram_warp_masque").get("edge_override"), "opt-in edge_override");
        check(!parsedNet.get("colgram_warp_masque").containsKey("last_trace"), "transient last_trace stripped");
    }

    private static void testSha256TamperRejectionAndImportDefenseInDepth() throws Exception {
        Map<String, Map<String, ?>> src = new LinkedHashMap<>();
        src.put("colgram_secure_config", Collections.singletonMap("anti_delete_enabled", Boolean.TRUE));
        String valid = ColgramSettingsBackup.serializeStores(src, 1733550000000L, false);

        // Tamper with a value without updating sha256 -> MUST fail BEFORE mutating prefs!
        String tampered = valid.replace("true", "false");
        Map<String, Object> liveSecure = new HashMap<>();
        liveSecure.put("existing_pref", "untouched");
        Map<String, SharedPreferences> target = new HashMap<>();
        target.put("colgram_secure_config", createInMemoryPrefs(liveSecure));

        boolean rejected = false;
        try {
            ColgramSettingsBackup.applyBackupToPrefsMap(tampered, target);
        } catch (IllegalArgumentException expected) {
            rejected = expected.getMessage() != null && expected.getMessage().toLowerCase().contains("checksum");
        }
        check(rejected, "tampered v2 backup must be rejected with checksum mismatch");
        checkEq(1, liveSecure.size(), "tampered import must not mutate SharedPreferences");
        checkEq("untouched", liveSecure.get("existing_pref"), "existing pref untouched after tamper rejection");

        // Defense-in-depth: crafted v2 with VALID canonical sha256 attempting to inject blocked secrets on import -> MUST strip!
        String maliciousStores = "{"
                + "\"colgram_prefs\":{"
                + "\"antispam_password_0\":{\"type\":\"string\",\"value\":\"evil-pass\"},"
                + "\"bottom_bar_extra_buttons\":{\"type\":\"string\",\"value\":\"koliti\"}"
                + "},"
                + "\"colgram_secure_config\":{"
                + "\"anti_delete_enabled\":{\"type\":\"bool\",\"value\":true},"
                + "\"colemailer_bot_token\":{\"type\":\"string\",\"value\":\"evil-token\"},"
                + "\"custom_storage_dir\":{\"type\":\"string\",\"value\":\"/evil/path\"}"
                + "}"
                + "}";
        String validSha = ColgramSettingsBackup.sha256Hex(maliciousStores);
        String craftedV2 = "{\"app\":\"Colgram\",\"format\":\"colgram-settings\",\"schema\":2,"
                + "\"exported_at\":1,\"includes_network_links\":false,\"sha256\":\"" + validSha + "\","
                + "\"stores\":" + maliciousStores + "}";
        Map<String, Map<String, Object>> sanitized = ColgramSettingsBackup.parseAndValidateForImport(craftedV2);
        check(!sanitized.get("colgram_secure_config").containsKey("colemailer_bot_token"), "blocked token stripped on import");
        check(!sanitized.get("colgram_secure_config").containsKey("custom_storage_dir"), "blocked path stripped on import");
        check(!sanitized.get("colgram_prefs").containsKey("antispam_password_0"), "blocked 2FA password stripped on import");
        checkEq("koliti", sanitized.get("colgram_prefs").get("bottom_bar_extra_buttons"), "safe key kept on import");
    }

    private static void testV1BackwardCompatibility() {
        String v1 = "{\n"
                + "  \"app\": \"Colgram\",\n"
                + "  \"schema\": 1,\n"
                + "  \"exported_at\": 1700000000000,\n"
                + "  \"entries\": {\n"
                + "    \"anti_delete_enabled\": {\"type\": \"bool\", \"value\": true},\n"
                + "    \"colemailer_bot_token\": {\"type\": \"string\", \"value\": \"legacy-secret\"},\n"
                + "    \"quick_bar_items\": {\"type\": \"string\", \"value\": \"ghost,theme\"}\n"
                + "  }\n"
                + "}";
        Map<String, Map<String, Object>> parsed = ColgramSettingsBackup.parseAndValidateForImport(v1);
        check(parsed.containsKey("colgram_secure_config"), "v1 maps to colgram_secure_config");
        checkEq(Boolean.TRUE, parsed.get("colgram_secure_config").get("anti_delete_enabled"), "v1 bool imported");
        checkEq("ghost,theme", parsed.get("colgram_secure_config").get("quick_bar_items"), "v1 string imported");
        check(!parsed.get("colgram_secure_config").containsKey("colemailer_bot_token"), "v1 secret stripped on import");
    }

    private static void testDesignConfigReloadFromDisk() throws Exception {
        Map<String, Object> diskStore = new HashMap<>();
        SharedPreferences memPrefs = createInMemoryPrefs(diskStore);
        Field prefsField = ColgramDesignConfig.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);
        Object prevPrefs = prefsField.get(null);
        try {
            prefsField.set(null, memPrefs);
            ColgramDesignConfig.resetAll();
            checkEq(0, ColgramDesignConfig.getAccentColor(), "initial accent 0");
            check(ColgramDesignConfig.isMenuEffectsEnabled(), "initial menuEffects true");
            long revBefore = ColgramDesignConfig.getRevision();

            // Simulate backup import mutating SharedPreferences directly on disk (bypassing static RAM mirror)
            diskStore.put("accent_color", Integer.valueOf(0xFFE11D48));
            diskStore.put("menu_effects_enabled", Boolean.FALSE);
            diskStore.put("quick_bar_placement", Integer.valueOf(ColgramDesignConfig.QUICK_BAR_ACTION_BUTTON));
            diskStore.put("custom_header_title", "ImportedCG27");

            // Before reloadFromDisk, RAM mirror still holds old values
            checkEq(0, ColgramDesignConfig.getAccentColor(), "RAM mirror stale before reloadFromDisk");

            ColgramDesignConfig.reloadFromDisk(null);
            check(ColgramDesignConfig.getRevision() > revBefore, "reloadFromDisk bumps revision");
            checkEq(0xFFE11D48, ColgramDesignConfig.getAccentColor(), "reloadFromDisk refreshes accentColor");
            check(!ColgramDesignConfig.isMenuEffectsEnabled(), "reloadFromDisk refreshes menuEffectsEnabled");
            checkEq(ColgramDesignConfig.QUICK_BAR_ACTION_BUTTON, ColgramDesignConfig.getQuickBarPlacement(),
                    "reloadFromDisk refreshes quickBarPlacement");
            checkEq("ImportedCG27", ColgramDesignConfig.getEffectiveHeaderTitle(),
                    "reloadFromDisk refreshes customHeaderTitle");
        } finally {
            ColgramDesignConfig.resetAll();
            prefsField.set(null, prevPrefs);
        }
    }

    private static void testBottomBarSixTabCallsAndSettingsCoexistence() {
        // Non-RU/EN localized 6-tab decoupled layout (maxOriginalPagerPos == 5)
        checkEq("chats", ColgramBottomBarPolicy.classifyNativeTab("Diskussionen", 0, 0, 6, 5, false, false), "6-tab chats");
        checkEq("news", ColgramBottomBarPolicy.classifyNativeTab("Neuigkeiten", 1, 1, 6, 5, false, false), "6-tab news");
        checkEq("contacts", ColgramBottomBarPolicy.classifyNativeTab("Kontakte", 2, 2, 6, 5, false, false), "6-tab contacts");
        checkEq("settings", ColgramBottomBarPolicy.classifyNativeTab("Einstellungen", 3, 3, 6, 5, false, false), "6-tab settings");
        checkEq("calls", ColgramBottomBarPolicy.classifyNativeTab("Anrufe", 4, 4, 6, 5, false, false), "6-tab calls");
        checkEq("profile", ColgramBottomBarPolicy.classifyNativeTab("Profil", 5, 5, 6, 5, false, false), "6-tab profile");

        // Decoupled slots: Settings (pos=3) and Calls (pos=4) MUST BOTH stay active even when showCallsTab == false!
        List<ColgramBottomBarPolicy.LiveTabSlot> decoupledSix = Arrays.asList(
                new ColgramBottomBarPolicy.LiveTabSlot("chats", "Чаты", 0, 0),
                new ColgramBottomBarPolicy.LiveTabSlot("news", "Новости", 1, 1),
                new ColgramBottomBarPolicy.LiveTabSlot("contacts", "Контакты", 2, 2),
                new ColgramBottomBarPolicy.LiveTabSlot("settings", "Настройки", 3, 3),
                new ColgramBottomBarPolicy.LiveTabSlot("calls", "Звонки", 4, 4),
                new ColgramBottomBarPolicy.LiveTabSlot("profile", "Профиль", 5, 5)
        );
        List<ColgramBottomBarPolicy.LiveTabSlot> activeBoth =
                ColgramBottomBarPolicy.resolveActiveSlotsForDuplicatePositions(
                        decoupledSix, null, false, Collections.<String>emptySet());
        checkEq(6, activeBoth.size(), "decoupled 6-tab keeps BOTH Settings and Calls");
        ColgramBottomBarPolicy.TabProjection projBoth =
                ColgramBottomBarPolicy.computeProjection(activeBoth, Collections.<String>emptySet());
        checkEq(6, projBoth.activeCount, "all 6 tabs visible simultaneously");
        checkEq(3, projBoth.findActivePosByKey("settings"), "settings at active 3");
        checkEq(4, projBoth.findActivePosByKey("calls"), "calls at active 4");
        checkEq(5, projBoth.findActivePosByKey("profile"), "profile at active 5");

        // Disabling ONLY calls hides Calls while keeping Settings intact
        Set<String> disableCalls = new LinkedHashSet<>(Collections.singletonList("calls"));
        ColgramBottomBarPolicy.TabProjection projNoCalls =
                ColgramBottomBarPolicy.computeProjection(activeBoth, disableCalls);
        checkEq(5, projNoCalls.activeCount, "hiding calls leaves 5 active tabs");
        checkEq(3, projNoCalls.findActivePosByKey("settings"), "settings stays visible at 3");
        checkEq(-1, projNoCalls.findActivePosByKey("calls"), "calls hidden");
        checkEq(4, projNoCalls.findActivePosByKey("profile"), "profile shifts to 4");
    }

    public static void main(String[] args) throws Exception {
        testV2RoundTripAndSecretStripping();
        testSha256TamperRejectionAndImportDefenseInDepth();
        testV1BackwardCompatibility();
        testDesignConfigReloadFromDisk();
        testBottomBarSixTabCallsAndSettingsCoexistence();
        System.out.println("ColgramCg27UiExportTest: ALL " + checks + " CHECKS PASSED");
    }
}
