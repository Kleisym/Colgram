package org.colgram.core;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * ColgramCloak — Hardware and OS identity spoofing layer.
 * Intercepts Telegram's MTProto initConnection call and enforces strict Android wire
 * format invariants via ColgramSessionHygiene.
 */
public class ColgramCloak {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String DEFAULT_APP_VERSION = "13.5.0";
    private static volatile String runtimeAppVersion;

    public static void setRuntimeAppVersion(String version) {
        if (version == null) {
            runtimeAppVersion = null;
            return;
        }
        String sanitized = stripColgramSuffix(version).trim();
        runtimeAppVersion = sanitized.isEmpty() ? null : sanitized;
    }

    public static String getEffectiveAppVersion() {
        String rv = runtimeAppVersion;
        return (rv != null && !rv.isEmpty()) ? rv : DEFAULT_APP_VERSION;
    }

    private static DeviceProfile withRuntimeAppVersion(DeviceProfile profile) {
        String rv = runtimeAppVersion;
        if (profile == null || rv == null || rv.isEmpty() || rv.equals(profile.appVersion)) {
            return profile;
        }
        return new DeviceProfile(
                profile.manufacturer,
                profile.model,
                profile.displayName,
                profile.systemVersion,
                rv,
                profile.langCode);
    }

    public static class DeviceProfile {
        public final String manufacturer;
        public final String model;
        public final String displayName;
        public final String systemVersion;
        public final String appVersion;
        public final String langCode;

        public DeviceProfile(String model, String systemVersion, String appVersion, String langCode) {
            this(inferManufacturer(model), model, model, systemVersion, appVersion, langCode);
        }

        public DeviceProfile(String manufacturer, String model, String systemVersion, String appVersion, String langCode) {
            this(manufacturer, model, model, systemVersion, appVersion, langCode);
        }

        public DeviceProfile(String manufacturer, String model, String displayName, String systemVersion, String appVersion, String langCode) {
            this.manufacturer = manufacturer;
            this.model = model;
            this.displayName = (displayName == null || displayName.trim().isEmpty()) ? model : displayName.trim();
            this.systemVersion = ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
            this.appVersion = appVersion;
            this.langCode = langCode;
        }
    }

    // Hardware-authentic Android Build.MANUFACTURER + Build.MODEL profiles with upstream "SDK <N>" format.
    private static final DeviceProfile[] PRESET_PROFILES = new DeviceProfile[] {
        new DeviceProfile("Google", "Google Pixel 8 Pro", "Google Pixel 8 Pro", "SDK 34", "13.5.0", "en"),
        new DeviceProfile("Google", "Google Pixel 9 Pro", "Google Pixel 9 Pro", "SDK 35", "13.5.0", "en"),
        new DeviceProfile("samsung", "samsung SM-S928B", "Samsung Galaxy S24 Ultra", "SDK 34", "13.5.0", "en"),
        new DeviceProfile("Xiaomi", "Xiaomi 24030PN60G", "Xiaomi 14 Ultra", "SDK 34", "13.5.0", "en"),
        new DeviceProfile("Nothing", "Nothing A065", "Nothing Phone (2)", "SDK 34", "13.5.0", "en"),
        new DeviceProfile("OnePlus", "OnePlus CPH2581", "OnePlus 12", "SDK 34", "13.5.0", "en"),
        new DeviceProfile("Google", "Google Pixel 7a", "Google Pixel 7a", "SDK 33", "13.5.0", "en"),
        new DeviceProfile("Sony", "Sony XQ-DQ72", "Sony Xperia 1 V", "SDK 34", "13.5.0", "en"),
        new DeviceProfile("samsung", "samsung SM-S938B", "Samsung Galaxy S25 Ultra", "SDK 35", "13.5.0", "en"),
        new DeviceProfile("samsung", "samsung SM-S918B", "Samsung Galaxy S23 Ultra", "SDK 34", "13.5.0", "en")
    };

    private static final Map<String, String> LEGACY_MODEL_ALIASES = buildLegacyAliases();

    private static Map<String, String> buildLegacyAliases() {
        Map<String, String> m = new HashMap<>();
        m.put("samsung galaxy s23 ultra", "samsung SM-S918B");
        m.put("sm-s918b", "samsung SM-S918B");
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
                return withRuntimeAppVersion(p);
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

    public static DeviceProfile[] getPresetProfiles() {
        String rv = runtimeAppVersion;
        if (rv == null || rv.isEmpty()) {
            return PRESET_PROFILES.clone();
        }
        DeviceProfile[] out = new DeviceProfile[PRESET_PROFILES.length];
        for (int i = 0; i < PRESET_PROFILES.length; i++) {
            out[i] = withRuntimeAppVersion(PRESET_PROFILES[i]);
        }
        return out;
    }

    public static String canonicalizeModel(String model) {
        if (model == null || model.trim().isEmpty()) {
            return ColgramConfig.DEFAULT_MODEL;
        }
        String trimmed = model.trim();
        String lower = trimmed.toLowerCase(Locale.US);
        // Never send iOS/iPhone identifiers under Android APP_ID — fall back cleanly to coherent Android profile.
        if (lower.contains("iphone") || lower.contains("ipad") || lower.contains("ios")) {
            return ColgramConfig.DEFAULT_MODEL;
        }
        DeviceProfile preset = findPresetForModel(trimmed);
        return preset != null ? preset.model : trimmed;
    }

    public static String getDisplayNameForModel(String model) {
        DeviceProfile preset = findPresetForModel(model);
        return preset != null ? preset.displayName : canonicalizeModel(model);
    }

    public static String getEffectiveDeviceModel() {
        return canonicalizeModel(ColgramConfig.getSpoofDeviceModel());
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
     * Preserves real user/system lang_code so normal Device Cloak never causes locale contradictions.
     */
    public static Map<String, String> getCloakedConnectionParams(
            String originalModel,
            String originalSysVersion,
            String originalAppVersion,
            String originalLang) {

        Map<String, String> params = new HashMap<>();
        String cleanAppVersion = (originalAppVersion == null || originalAppVersion.trim().isEmpty())
                ? getEffectiveAppVersion()
                : stripColgramSuffix(originalAppVersion);
        String safeLang = (originalLang == null || originalLang.trim().isEmpty())
                ? ColgramConfig.DEFAULT_LANG
                : originalLang.trim();

        if (!ColgramConfig.isCloakEnabled()) {
            params.put("device_model", originalModel);
            params.put("system_version", ColgramSessionHygiene.normalizeAndroidSystemVersion(originalSysVersion));
            params.put("app_version", cleanAppVersion);
            params.put("lang_code", safeLang);
            params.put("system_lang_code", safeLang);
            return params;
        }

        // Apply coherent configured spoof profile while keeping real locale intact.
        String model = getEffectiveDeviceModel();
        String sysVersion = getEffectiveSystemVersion();

        params.put("device_model", model);
        params.put("system_version", sysVersion);
        params.put("manufacturer", getEffectiveManufacturer());
        params.put("app_version", cleanAppVersion);
        params.put("lang_code", safeLang);
        params.put("system_lang_code", safeLang);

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
     * Generates a random realistic fingerprint profile using SecureRandom.
     */
    public static DeviceProfile getRandomProfile() {
        int index = SECURE_RANDOM.nextInt(PRESET_PROFILES.length);
        return withRuntimeAppVersion(PRESET_PROFILES[index]);
    }
}
