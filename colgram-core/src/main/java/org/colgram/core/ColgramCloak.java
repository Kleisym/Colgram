package org.colgram.core;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * ColgramCloak — Hardware and OS identity spoofing layer.
 * Intercepts Telegram's MTProto initConnection call and enforces strict Android wire
 * format invariants via ColgramSessionHygiene.
 */
public class ColgramCloak {

    public static class DeviceProfile {
        public final String manufacturer;
        public final String model;
        public final String systemVersion;
        public final String appVersion;
        public final String langCode;

        public DeviceProfile(String model, String systemVersion, String appVersion, String langCode) {
            this(inferManufacturer(model), model, systemVersion, appVersion, langCode);
        }

        public DeviceProfile(String manufacturer, String model, String systemVersion, String appVersion, String langCode) {
            this.manufacturer = manufacturer;
            this.model = model;
            this.systemVersion = ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
            this.appVersion = appVersion;
            this.langCode = langCode;
        }
    }

    // Hardware-authentic Android Build.MANUFACTURER + Build.MODEL profiles with upstream "SDK <N>" format.
    private static final DeviceProfile[] PRESET_PROFILES = new DeviceProfile[] {
        new DeviceProfile("Google", "Google Pixel 8 Pro", "SDK 34", "12.10.6", "en"),
        new DeviceProfile("Google", "Google Pixel 9 Pro", "SDK 35", "12.10.6", "en"),
        new DeviceProfile("samsung", "samsung SM-S928B", "SDK 34", "12.10.6", "en"),
        new DeviceProfile("Xiaomi", "Xiaomi 24030PN60G", "SDK 34", "12.10.6", "en"),
        new DeviceProfile("Nothing", "Nothing A065", "SDK 34", "12.10.6", "en"),
        new DeviceProfile("OnePlus", "OnePlus CPH2581", "SDK 34", "12.10.6", "en"),
        new DeviceProfile("Google", "Google Pixel 7a", "SDK 33", "12.10.6", "en"),
        new DeviceProfile("Sony", "Sony XQ-DQ72", "SDK 34", "12.10.6", "en"),
        new DeviceProfile("samsung", "samsung SM-S938B", "SDK 35", "12.10.6", "en")
    };

    private static final Map<String, String> LEGACY_MODEL_ALIASES = buildLegacyAliases();

    private static Map<String, String> buildLegacyAliases() {
        Map<String, String> m = new HashMap<>();
        m.put("samsung galaxy s24 ultra", "samsung SM-S928B");
        m.put("sm-s928b", "samsung SM-S928B");
        m.put("samsung galaxy s25 ultra", "samsung SM-S938B");
        m.put("sm-s938b", "samsung SM-S938B");
        m.put("xiaomi 14 ultra", "Xiaomi 24030PN60G");
        m.put("24030pn60g", "Xiaomi 24030PN60G");
        m.put("nothing phone (2)", "Nothing A065");
        m.put("a065", "Nothing A065");
        m.put("oneplus 12", "OnePlus CPH2581");
        m.put("cph2581", "OnePlus CPH2581");
        m.put("sony xperia 1 v", "Sony XQ-DQ72");
        m.put("xq-dq72", "Sony XQ-DQ72");
        return m;
    }

    private static String inferManufacturer(String model) {
        if (model == null) return "Google";
        String lower = model.toLowerCase(Locale.US);
        if (lower.contains("samsung") || lower.startsWith("sm-")) return "samsung";
        if (lower.contains("xiaomi") || lower.contains("redmi") || lower.contains("poco") || lower.contains("24030")) return "Xiaomi";
        if (lower.contains("nothing") || lower.contains("a065")) return "Nothing";
        if (lower.contains("oneplus") || lower.contains("cph2581")) return "OnePlus";
        if (lower.contains("sony") || lower.contains("xperia") || lower.contains("xq-")) return "Sony";
        if (lower.contains("motorola") || lower.contains("moto")) return "motorola";
        return "Google";
    }

    public static DeviceProfile findPresetForModel(String model) {
        if (model == null) return null;
        String needle = model.trim();
        String alias = LEGACY_MODEL_ALIASES.get(needle.toLowerCase(Locale.US));
        String resolved = alias != null ? alias : needle;
        for (DeviceProfile p : PRESET_PROFILES) {
            if (p.model.equalsIgnoreCase(resolved)) {
                return p;
            }
        }
        return null;
    }

    public static String getSystemVersionForModel(String model, String configuredSysVersion) {
        DeviceProfile preset = findPresetForModel(model);
        if (preset != null) {
            if (configuredSysVersion == null || configuredSysVersion.trim().isEmpty()) {
                return preset.systemVersion;
            }
            String sysLower = configuredSysVersion.toLowerCase(Locale.US);
            if (sysLower.contains("ios")) {
                return preset.systemVersion;
            }
            if ((preset.model.equalsIgnoreCase("Google Pixel 9 Pro")
                    || preset.model.equalsIgnoreCase("samsung SM-S938B"))
                    && sysLower.contains("android 14")) {
                return preset.systemVersion;
            }
            return ColgramSessionHygiene.normalizeAndroidSystemVersion(configuredSysVersion);
        }
        if (configuredSysVersion == null || configuredSysVersion.trim().isEmpty()
                || configuredSysVersion.toLowerCase(Locale.US).contains("ios")) {
            return ColgramSessionHygiene.normalizeAndroidSystemVersion(ColgramConfig.DEFAULT_SYSTEM_VERSION);
        }
        return ColgramSessionHygiene.normalizeAndroidSystemVersion(configuredSysVersion);
    }

    public static String getEffectiveDeviceModel() {
        String m = ColgramConfig.getSpoofDeviceModel();
        if (m == null || m.trim().isEmpty()) {
            return ColgramConfig.DEFAULT_MODEL;
        }
        String trimmed = m.trim();
        String lower = trimmed.toLowerCase(Locale.US);
        // Never send iOS/iPhone identifiers under Android APP_ID — fall back cleanly to coherent Android profile.
        if (lower.contains("iphone") || lower.contains("ipad") || lower.contains("ios")) {
            return ColgramConfig.DEFAULT_MODEL;
        }
        DeviceProfile preset = findPresetForModel(trimmed);
        return preset != null ? preset.model : trimmed;
    }

    public static String getEffectiveSystemVersion() {
        return getSystemVersionForModel(getEffectiveDeviceModel(), ColgramConfig.getSpoofSystemVersion());
    }

    public static String getEffectiveManufacturer() {
        String model = getEffectiveDeviceModel();
        DeviceProfile preset = findPresetForModel(model);
        return preset != null ? preset.manufacturer : inferManufacturer(model);
    }

    /**
     * Intercepts and transforms connection parameters before MTProto initialization.
     * Always strips "-colgram.*" build suffixes (preserving "(versionCode)") and enforces
     * upstream "SDK <N>" formatting even when spoofing is disabled.
     */
    public static Map<String, String> getCloakedConnectionParams(
            String originalModel,
            String originalSysVersion,
            String originalAppVersion,
            String originalLang) {

        Map<String, String> params = new HashMap<>();
        String cleanAppVersion = stripColgramSuffix(originalAppVersion);

        if (!ColgramConfig.isCloakEnabled()) {
            params.put("device_model", originalModel);
            params.put("system_version", ColgramSessionHygiene.normalizeAndroidSystemVersion(originalSysVersion));
            params.put("app_version", cleanAppVersion);
            params.put("lang_code", originalLang);
            params.put("system_lang_code", originalLang);
            return params;
        }

        // Apply coherent configured spoof profile
        String model = getEffectiveDeviceModel();
        String sysVersion = getEffectiveSystemVersion();
        String lang = ColgramConfig.getSpoofLang();
        if (lang == null || lang.trim().isEmpty()) {
            lang = ColgramConfig.DEFAULT_LANG;
        }

        params.put("device_model", model);
        params.put("system_version", sysVersion);
        params.put("manufacturer", getEffectiveManufacturer());
        params.put("app_version", cleanAppVersion);
        params.put("lang_code", lang);
        params.put("system_lang_code", lang);

        return params;
    }

    /**
     * Strips Colgram build suffix (e.g. "-colgram.2026...") while preserving "(versionCode)"
     * so MTProto sees a vanilla app version.
     */
    public static String stripColgramSuffix(String version) {
        return ColgramSessionHygiene.stripColgramVersionPreservingBuild(version);
    }

    /**
     * Generates a random realistic fingerprint profile.
     */
    public static DeviceProfile getRandomProfile() {
        int index = new Random().nextInt(PRESET_PROFILES.length);
        return PRESET_PROFILES[index];
    }
}
