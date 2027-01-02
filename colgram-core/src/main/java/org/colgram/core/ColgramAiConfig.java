package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Persistent preferences for the Colgram on-device & hybrid AI assistant.
 */
public final class ColgramAiConfig {

    private static final String PREFS = "colgram_ai_prefs";
    private static final String KEY_ORB_ENABLED = "orb_enabled";
    private static final String KEY_ORB_OFFSET_Y_DP = "orb_offset_y_dp";
    private static final String KEY_MODEL_ID = "active_model_id";
    private static final String KEY_CUSTOM_MODEL_PATH = "custom_model_path";
    private static final String KEY_CUSTOM_MMPROJ_PATH = "custom_mmproj_path";
    private static final String KEY_WEB_SEARCH = "web_search_enabled";
    private static final String KEY_CROSS_CHAT_RAG = "cross_chat_rag_enabled";
    private static final String KEY_ENABLE_THINKING = "enable_thinking";
    private static final String KEY_KV_QUANT_BITS = "kv_quant_bits";
    private static final String KEY_CTX_OVERRIDE = "ctx_override";
    private static final String KEY_THREADS_OVERRIDE = "threads_override";
    private static final String KEY_THREADS_MIGRATED_V2 = "threads_migrated_v2";
    private static final String KEY_FLASH_ATTN = "flash_attn";
    private static final String KEY_IDLE_UNLOAD_SEC = "idle_unload_sec";
    private static final String KEY_IDLE_UNLOAD_MIGRATED_V2 = "idle_unload_migrated_v2";
    private static final String KEY_IDLE_UNLOAD_MIGRATED_V3 = "idle_unload_migrated_v3";
    private static final String KEY_IDLE_UNLOAD_MIGRATED_V4 = "idle_unload_migrated_v4";
    private static final String KEY_IDLE_UNLOAD_MIGRATED_V5 = "idle_unload_migrated_v5";
    private static final String KEY_IDLE_UNLOAD_MIGRATED_V6 = "idle_unload_migrated_v6";
    private static final String KEY_IDLE_UNLOAD_MIGRATED_V7 = "idle_unload_migrated_v7";
    private static final int DEFAULT_IDLE_UNLOAD_SEC = 180;
    private static final String KEY_TEMPERATURE_PCT = "temperature_pct";
    private static final String KEY_KV_MIGRATED_Q8 = "kv_migrated_q8_v1";
    private static final String KEY_VOICE_OVER_ENABLED = "voice_over_enabled";
    private static final String KEY_VOICE_CLONE_ENDPOINT = "voice_clone_endpoint";
    private static final String KEY_VOICE_CLONE_API_KEY = "voice_clone_api_key";
    private static final String VOICE_KEY_KS_ALIAS = "colgram_ai_voice_key_v1";
    private static final String VOICE_KEY_ENC_PREFIX = "enc_v1:";
    private static final String KEY_VOICE_CLONE_VOICE_ID = "voice_clone_voice_id";
    private static final String KEY_VOICE_REFERENCE_PATH = "voice_reference_path";
    private static final String KEY_VOICE_SPEECH_RATE = "voice_speech_rate";
    private static final String KEY_VOICE_PITCH = "voice_pitch";
    private static final String KEY_EMBEDDED_CORE_REV = "embedded_core_rev";
    private static final String KEY_NEXUS_SAM_DRAFT = "nexus_sam_draft_enabled";
    private static final String KEY_NEXUS_DISK_VAULT = "nexus_disk_vault_enabled";
    private static final String KEY_NEXUS_GUARD = "nexus_guard_enabled";
    private static final String KEY_LONG_TERM_MEMORY = "long_term_memory_enabled";
    private static final String DEFAULT_MODEL_ID = "koliti-core-ultra";

    private ColgramAiConfig() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isOrbEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_ORB_ENABLED, true);
    }

    public static void setOrbEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_ORB_ENABLED, enabled).apply();
    }

    public static float getOrbExtraOffsetDp(Context ctx) {
        return ctx == null ? 0f : ColgramConfig.safeGetFloat(prefs(ctx), KEY_ORB_OFFSET_Y_DP, 0f);
    }

    public static void setOrbExtraOffsetDp(Context ctx, float dpOffset) {
        if (ctx != null) prefs(ctx).edit().putFloat(KEY_ORB_OFFSET_Y_DP, dpOffset).apply();
    }

    public static String getActiveModelId(Context ctx) {
        if (ctx == null) return DEFAULT_MODEL_ID;
        String saved = ColgramConfig.safeGetString(prefs(ctx), KEY_MODEL_ID, DEFAULT_MODEL_ID);
        if (!ColgramBuildFlags.KOLITI_ENABLED) {
            return saved != null && !saved.isEmpty() ? saved : DEFAULT_MODEL_ID;
        }
        try {
            Object spec = Class.forName("org.colgram.core.ColgramAiModels")
                    .getMethod("findById", String.class)
                    .invoke(null, saved);
            if (spec != null) {
                Object id = spec.getClass().getField("id").get(spec);
                if (id instanceof String && !((String) id).isEmpty()) {
                    return (String) id;
                }
            }
        } catch (Throwable ignored) {}
        return saved != null && !saved.isEmpty() ? saved : DEFAULT_MODEL_ID;
    }

    public static void setActiveModelId(Context ctx, String modelId) {
        if (ctx != null && modelId != null) {
            prefs(ctx).edit().putString(KEY_MODEL_ID, modelId).apply();
        }
    }

    public static String getCustomModelPath(Context ctx) {
        return ctx == null ? "" : ColgramConfig.safeGetString(prefs(ctx), KEY_CUSTOM_MODEL_PATH, "");
    }

    public static void setCustomModelPath(Context ctx, String path) {
        if (ctx != null) {
            prefs(ctx).edit().putString(KEY_CUSTOM_MODEL_PATH, path == null ? "" : path).apply();
        }
    }

    public static String getCustomMmprojPath(Context ctx) {
        return ctx == null ? "" : ColgramConfig.safeGetString(prefs(ctx), KEY_CUSTOM_MMPROJ_PATH, "");
    }

    public static void setCustomMmprojPath(Context ctx, String path) {
        if (ctx != null) {
            prefs(ctx).edit().putString(KEY_CUSTOM_MMPROJ_PATH, path == null ? "" : path).apply();
        }
    }

    public static boolean isWebSearchEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_WEB_SEARCH, true);
    }

    public static void setWebSearchEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_WEB_SEARCH, enabled).apply();
    }

    public static boolean isCrossChatRagEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_CROSS_CHAT_RAG, true);
    }

    public static void setCrossChatRagEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_CROSS_CHAT_RAG, enabled).apply();
    }

    public static boolean isThinkingEnabled(Context ctx) {
        return ctx != null && ColgramConfig.safeGetBoolean(prefs(ctx), KEY_ENABLE_THINKING, false);
    }

    public static void setThinkingEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_ENABLE_THINKING, enabled).apply();
    }

    public static int getKvQuantBits(Context ctx) {
        if (ctx == null) return 8;
        SharedPreferences p = prefs(ctx);
        if (!ColgramConfig.safeGetBoolean(p, KEY_KV_MIGRATED_Q8, false)) {
            int cur = ColgramConfig.safeGetInt(p, KEY_KV_QUANT_BITS, 8);
            if (cur == 4) {
                p.edit().putInt(KEY_KV_QUANT_BITS, 8).putBoolean(KEY_KV_MIGRATED_Q8, true).apply();
                return 8;
            }
            p.edit().putBoolean(KEY_KV_MIGRATED_Q8, true).apply();
        }
        int v = ColgramConfig.safeGetInt(p, KEY_KV_QUANT_BITS, 8);
        return (v == 4 || v == 8 || v == 16) ? v : 8;
    }

    public static void setKvQuantBits(Context ctx, int bits) {
        if (ctx != null) prefs(ctx).edit().putInt(KEY_KV_QUANT_BITS, bits).putBoolean(KEY_KV_MIGRATED_Q8, true).apply();
    }

    /** 0 = auto scaled to device free RAM (4096..32768). */
    public static int getContextSizeOverride(Context ctx) {
        return ctx == null ? 0 : ColgramConfig.safeGetInt(prefs(ctx), KEY_CTX_OVERRIDE, 0);
    }

    public static void setContextSizeOverride(Context ctx, int nCtx) {
        if (ctx != null) prefs(ctx).edit().putInt(KEY_CTX_OVERRIDE, Math.max(0, nCtx)).apply();
    }

    /** 0 = auto big.LITTLE performance-core allocation (recommended for NEXUS v59). */
    public static int getThreadsOverride(Context ctx) {
        if (ctx == null) return 0;
        SharedPreferences p = prefs(ctx);
        if (!ColgramConfig.safeGetBoolean(p, KEY_THREADS_MIGRATED_V2, false)) {
            int cur = ColgramConfig.safeGetInt(p, KEY_THREADS_OVERRIDE, 0);
            if (cur > 0) {
                p.edit().putInt(KEY_THREADS_OVERRIDE, 0)
                        .putBoolean(KEY_THREADS_MIGRATED_V2, true).apply();
                return 0;
            }
            p.edit().putBoolean(KEY_THREADS_MIGRATED_V2, true).apply();
        }
        return ColgramConfig.safeGetInt(p, KEY_THREADS_OVERRIDE, 0);
    }

    public static void setThreadsOverride(Context ctx, int nThreads) {
        if (ctx != null) prefs(ctx).edit()
                .putInt(KEY_THREADS_OVERRIDE, Math.max(0, nThreads))
                .putBoolean(KEY_THREADS_MIGRATED_V2, true).apply();
    }

    public static boolean isFlashAttentionEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_FLASH_ATTN, true);
    }

    public static void setFlashAttentionEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_FLASH_ATTN, enabled).apply();
    }

    public static int getIdleUnloadSeconds(Context ctx) {
        if (ctx == null) return DEFAULT_IDLE_UNLOAD_SEC;
        SharedPreferences p = prefs(ctx);
        if (!ColgramConfig.safeGetBoolean(p, KEY_IDLE_UNLOAD_MIGRATED_V7, false)) {
            int cur = ColgramConfig.safeGetInt(p, KEY_IDLE_UNLOAD_SEC, DEFAULT_IDLE_UNLOAD_SEC);
            if (cur == 45 || cur == 600 || cur == 900 || cur == 90) {
                p.edit().putInt(KEY_IDLE_UNLOAD_SEC, DEFAULT_IDLE_UNLOAD_SEC)
                        .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V4, true)
                        .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V5, true)
                        .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V6, true)
                        .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V7, true).apply();
                return DEFAULT_IDLE_UNLOAD_SEC;
            }
            p.edit().putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V4, true)
                    .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V5, true)
                    .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V6, true)
                    .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V7, true).apply();
        }
        return ColgramConfig.safeGetInt(p, KEY_IDLE_UNLOAD_SEC, DEFAULT_IDLE_UNLOAD_SEC);
    }

    public static void setIdleUnloadSeconds(Context ctx, int seconds) {
        if (ctx != null) prefs(ctx).edit().putInt(KEY_IDLE_UNLOAD_SEC, Math.max(0, seconds))
                .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V4, true)
                .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V5, true)
                .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V6, true)
                .putBoolean(KEY_IDLE_UNLOAD_MIGRATED_V7, true).apply();
    }

    public static float getTemperature(Context ctx) {
        int pct = ctx == null ? 65 : ColgramConfig.safeGetInt(prefs(ctx), KEY_TEMPERATURE_PCT, 65);
        return Math.max(0.15f, Math.min(1.10f, pct / 100.0f));
    }

    public static void setTemperaturePct(Context ctx, int pct) {
        if (ctx != null) prefs(ctx).edit().putInt(KEY_TEMPERATURE_PCT, Math.max(15, Math.min(110, pct))).apply();
    }

    public static boolean isVoiceOverEnabled(Context ctx) {
        return ctx != null && ColgramConfig.safeGetBoolean(prefs(ctx), KEY_VOICE_OVER_ENABLED, false);
    }

    public static void setVoiceOverEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_VOICE_OVER_ENABLED, enabled).apply();
    }

    public static String getVoiceCloneEndpoint(Context ctx) {
        return ctx == null ? "" : ColgramConfig.safeGetString(prefs(ctx), KEY_VOICE_CLONE_ENDPOINT, "");
    }

    public static void setVoiceCloneEndpoint(Context ctx, String url) {
        if (ctx != null) prefs(ctx).edit().putString(KEY_VOICE_CLONE_ENDPOINT, url == null ? "" : url.trim()).apply();
    }

    public static String getVoiceCloneApiKey(Context ctx) {
        if (ctx == null) return "";
        SharedPreferences p = prefs(ctx);
        String raw = ColgramConfig.safeGetString(p, KEY_VOICE_CLONE_API_KEY, "");
        if (raw == null || raw.isEmpty()) return "";
        if (raw.startsWith(VOICE_KEY_ENC_PREFIX)) {
            return unsealVoiceCloneSecret(raw);
        }
        // Transparent migration from legacy plaintext preference into KeyStore-sealed format.
        String trimmed = raw.trim();
        if (!trimmed.isEmpty()) {
            String sealed = sealVoiceCloneSecret(trimmed);
            if (sealed != null) {
                p.edit().putString(KEY_VOICE_CLONE_API_KEY, sealed).apply();
            }
        }
        return trimmed;
    }

    public static void setVoiceCloneApiKey(Context ctx, String apiKey) {
        if (ctx == null) return;
        String trimmed = apiKey == null ? "" : apiKey.trim();
        if (trimmed.isEmpty()) {
            prefs(ctx).edit().remove(KEY_VOICE_CLONE_API_KEY).apply();
            return;
        }
        String sealed = sealVoiceCloneSecret(trimmed);
        if (sealed == null) {
            // Fail closed: never persist new voice-clone API keys in plaintext.
            Log.w("ColgramAiConfig", "AndroidKeyStore unavailable; refusing to store voice_clone_api_key in plaintext");
            return;
        }
        prefs(ctx).edit().putString(KEY_VOICE_CLONE_API_KEY, sealed).apply();
    }

    private static SecretKey loadOrCreateVoiceKey() {
        if (Build.VERSION.SDK_INT < 23) return null;
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(VOICE_KEY_KS_ALIAS)) {
                KeyStore.Entry entry = ks.getEntry(VOICE_KEY_KS_ALIAS, null);
                if (entry instanceof KeyStore.SecretKeyEntry) {
                    return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                }
            }
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(
                    VOICE_KEY_KS_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return kg.generateKey();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String sealVoiceCloneSecret(String plain) {
        try {
            SecretKey key = loadOrCreateVoiceKey();
            if (key == null) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length == 0) return null;
            return VOICE_KEY_ENC_PREFIX
                    + ColgramBase64.encodeToString(iv)
                    + ":"
                    + ColgramBase64.encodeToString(ct);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String unsealVoiceCloneSecret(String sealed) {
        try {
            if (sealed == null || !sealed.startsWith(VOICE_KEY_ENC_PREFIX)) return "";
            String rest = sealed.substring(VOICE_KEY_ENC_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep <= 0 || sep + 1 >= rest.length()) return "";
            SecretKey key = loadOrCreateVoiceKey();
            if (key == null) return "";
            byte[] iv = ColgramBase64.decode(rest.substring(0, sep));
            byte[] ct = ColgramBase64.decode(rest.substring(sep + 1));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(ct);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static String getVoiceCloneVoiceId(Context ctx) {
        return ctx == null ? "" : ColgramConfig.safeGetString(prefs(ctx), KEY_VOICE_CLONE_VOICE_ID, "");
    }

    public static void setVoiceCloneVoiceId(Context ctx, String voiceId) {
        if (ctx != null) prefs(ctx).edit().putString(KEY_VOICE_CLONE_VOICE_ID, voiceId == null ? "" : voiceId.trim()).apply();
    }

    public static String getVoiceReferencePath(Context ctx) {
        return ctx == null ? "" : ColgramConfig.safeGetString(prefs(ctx), KEY_VOICE_REFERENCE_PATH, "");
    }

    public static void setVoiceReferencePath(Context ctx, String path) {
        if (ctx != null) prefs(ctx).edit().putString(KEY_VOICE_REFERENCE_PATH, path == null ? "" : path.trim()).apply();
    }

    public static float getVoiceSpeechRate(Context ctx) {
        float v = ctx == null ? 1.0f : ColgramConfig.safeGetFloat(prefs(ctx), KEY_VOICE_SPEECH_RATE, 1.0f);
        return Math.max(0.6f, Math.min(1.6f, v));
    }

    public static void setVoiceSpeechRate(Context ctx, float rate) {
        if (ctx != null) prefs(ctx).edit().putFloat(KEY_VOICE_SPEECH_RATE, Math.max(0.6f, Math.min(1.6f, rate))).apply();
    }

    public static float getVoicePitch(Context ctx) {
        float v = ctx == null ? 1.0f : ColgramConfig.safeGetFloat(prefs(ctx), KEY_VOICE_PITCH, 1.0f);
        return Math.max(0.7f, Math.min(1.4f, v));
    }

    public static void setVoicePitch(Context ctx, float pitch) {
        if (ctx != null) prefs(ctx).edit().putFloat(KEY_VOICE_PITCH, Math.max(0.7f, Math.min(1.4f, pitch))).apply();
    }

    public static boolean hasVoiceCloneServer(Context ctx) {
        if (ctx == null) return false;
        return !getVoiceCloneEndpoint(ctx).isEmpty() || !getVoiceCloneApiKey(ctx).isEmpty();
    }

    public static int getEmbeddedCoreRevision(Context ctx) {
        return ctx == null ? 0 : ColgramConfig.safeGetInt(prefs(ctx), KEY_EMBEDDED_CORE_REV, 0);
    }

    public static void setEmbeddedCoreRevision(Context ctx, int rev) {
        if (ctx != null) prefs(ctx).edit().putInt(KEY_EMBEDDED_CORE_REV, rev).apply();
    }

    public static boolean isNexusSamDraftEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_NEXUS_SAM_DRAFT, true);
    }

    public static void setNexusSamDraftEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_NEXUS_SAM_DRAFT, enabled).apply();
    }

    public static boolean isNexusDiskVaultEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_NEXUS_DISK_VAULT, true);
    }

    public static void setNexusDiskVaultEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_NEXUS_DISK_VAULT, enabled).apply();
    }

    public static boolean isNexusGuardEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_NEXUS_GUARD, true);
    }

    public static void setNexusGuardEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_NEXUS_GUARD, enabled).apply();
    }

    public static boolean isLongTermMemoryEnabled(Context ctx) {
        return ctx == null || ColgramConfig.safeGetBoolean(prefs(ctx), KEY_LONG_TERM_MEMORY, true);
    }

    public static void setLongTermMemoryEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_LONG_TERM_MEMORY, enabled).apply();
    }
}
