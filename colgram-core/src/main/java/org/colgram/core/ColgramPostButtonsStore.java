package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 *Encrypted token vault (AndroidKeyStore + AES-256-GCM via ColgramCryptoVault) for global
 * and per-channel @BotFather tokens, plus pure-JVM preset/draft persistence.
 *
 * Tokens are NEVER stored in plaintext, NEVER logged, and NEVER written to non-vault prefs.
 */
public final class ColgramPostButtonsStore {

    private static final String TAG = "ColgramPostButtonsStore";
    static final String KEYSTORE_ALIAS = "colgram_post_bot_vault_key";
    static final String PREFS_VAULT = "colgram_post_buttons_vault";
    static final String PREFS_UI = "colgram_post_buttons_prefs";

    private static final String KEY_WRAPPED_MASTER = "wrapped_master";
    private static final String KEY_WRAPPED_IV = "wrapped_iv";
    private static final String KEY_FALLBACK_SALT = "fallback_salt";
    private static final String KEY_GLOBAL_BOT = "bot_record_global";
    private static final String KEY_GLOBAL_BOT_SCOPED_PREFIX = "bot_record_global_u";
    private static final String KEY_CHANNEL_BOT_PREFIX = "bot_record_dialog_";
    private static final String KEY_CHANNEL_BOT_SCOPED_PREFIX = "bot_record_dialog_u";
    private static final String KEY_SAVED_PRESETS = "saved_presets_v1";

    private static final Object VAULT_LOCK = new Object();
    private static final java.util.concurrent.atomic.AtomicLong PRESET_ID_SEQ =
            new java.util.concurrent.atomic.AtomicLong(1L);
    private static volatile byte[] cachedMasterKey;

    private ColgramPostButtonsStore() {}

    public static final class BotRecord {
        public final String token;
        public final long botId;
        public final String username;
        public final String firstName;
        public final long updatedAtMs;
        public final boolean channelOverride;

        public BotRecord(String token, long botId, String username, String firstName,
                         long updatedAtMs, boolean channelOverride) {
            this.token = token == null ? "" : token.trim();
            this.botId = botId;
            this.username = normalizeUsername(username);
            this.firstName = firstName == null ? "" : firstName.trim();
            this.updatedAtMs = updatedAtMs;
            this.channelOverride = channelOverride;
        }

        public BotRecord asChannelOverride(boolean isOverride) {
            if (this.channelOverride == isOverride) return this;
            return new BotRecord(token, botId, username, firstName, updatedAtMs, isOverride);
        }

        public boolean hasValidToken() {
            return ColgramBotApiPayload.isValidBotToken(token);
        }

        public String displayHandle() {
            if (!username.isEmpty()) return "@" + username;
            if (!firstName.isEmpty()) return firstName;
            return botId > 0 ? "Bot #" + botId : "Bot";
        }
    }

    // --- Pure-JVM helpers (testable on host JVM without Android runtime) ---

    public static String normalizeUsername(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.startsWith("@")) s = s.substring(1).trim();
        return s;
    }

    public static byte[] aadForGlobalBot() {
        return "colgram_post_bot:global".getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] aadForGlobalBot(long userId) {
        if (userId <= 0L) return aadForGlobalBot();
        return ("colgram_post_bot:global:u" + userId).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] aadForChannelBot(long dialogId) {
        return ("colgram_post_bot:dialog:" + dialogId).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] aadForChannelBot(long userId, long dialogId) {
        if (userId <= 0L) return aadForChannelBot(dialogId);
        return ("colgram_post_bot:dialog:u" + userId + ":" + dialogId).getBytes(StandardCharsets.UTF_8);
    }

    public static String globalBotKey(long userId) {
        return userId > 0L ? (KEY_GLOBAL_BOT_SCOPED_PREFIX + userId) : KEY_GLOBAL_BOT;
    }

    public static String channelBotKey(long userId, long dialogId) {
        return userId > 0L
                ? (KEY_CHANNEL_BOT_SCOPED_PREFIX + userId + "_" + dialogId)
                : (KEY_CHANNEL_BOT_PREFIX + dialogId);
    }

    public static String encodeBotRecordJson(BotRecord rec) {
        if (rec == null) return "{}";
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"token\":");
        ColgramPostButtonsModel.appendJsonString(sb, rec.token);
        sb.append(",\"bot_id\":").append(rec.botId);
        sb.append(",\"username\":");
        ColgramPostButtonsModel.appendJsonString(sb, rec.username);
        sb.append(",\"first_name\":");
        ColgramPostButtonsModel.appendJsonString(sb, rec.firstName);
        sb.append(",\"updated_at\":").append(rec.updatedAtMs);
        sb.append('}');
        return sb.toString();
    }

    public static BotRecord decodeBotRecordJson(String json, boolean channelOverride) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            Object parsed = ColgramPostButtonsModel.MiniJson.parse(json);
            if (!(parsed instanceof Map)) return null;
            Map<?, ?> m = (Map<?, ?>) parsed;
            String token = ColgramPostButtonsModel.asString(m.get("token"));
            if (!ColgramBotApiPayload.isValidBotToken(token)) return null;
            long botId = ColgramPostButtonsModel.asLong(m.get("bot_id"), 0L);
            String username = ColgramPostButtonsModel.asString(m.get("username"));
            String firstName = ColgramPostButtonsModel.asString(m.get("first_name"));
            long updatedAt = ColgramPostButtonsModel.asLong(m.get("updated_at"), 0L);
            return new BotRecord(token, botId, username, firstName, updatedAt, channelOverride);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String encryptBotRecord(byte[] masterKey, BotRecord record, byte[] aad)
            throws GeneralSecurityException {
        if (masterKey == null || masterKey.length != 32) {
            throw new GeneralSecurityException("invalid master key");
        }
        if (record == null || !record.hasValidToken()) {
            throw new GeneralSecurityException("invalid bot token");
        }
        byte[] plain = encodeBotRecordJson(record).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] cipherBlob = ColgramCryptoVault.encryptWithAad(masterKey, plain, aad);
            return ColgramPostButtonsModel.encodeBase64(cipherBlob);
        } finally {
            ColgramCryptoVault.zeroize(plain);
        }
    }

    public static BotRecord decryptBotRecord(byte[] masterKey, String encodedBlob,
                                             byte[] aad, boolean channelOverride)
            throws GeneralSecurityException {
        if (masterKey == null || masterKey.length != 32 || encodedBlob == null || encodedBlob.isEmpty()) {
            return null;
        }
        byte[] blob = ColgramPostButtonsModel.decodeBase64(encodedBlob);
        byte[] plain = ColgramCryptoVault.decryptWithAad(masterKey, blob, aad);
        try {
            String json = new String(plain, StandardCharsets.UTF_8);
            return decodeBotRecordJson(json, channelOverride);
        } finally {
            ColgramCryptoVault.zeroize(plain);
        }
    }

    public static String maskTokenForDisplay(String token) {
        if (token == null) return "";
        String t = token.trim();
        int colon = t.indexOf(':');
        if (colon <= 0 || colon + 5 >= t.length()) return "••••••••";
        return t.substring(0, colon + 1) + "••••" + t.substring(t.length() - 4);
    }

    // --- Android encrypted vault & preferences ---

    public static BotRecord getGlobalBot(Context context) {
        return getGlobalBot(context, 0L, true);
    }

    public static BotRecord getGlobalBot(Context context, long userId) {
        return getGlobalBot(context, userId, false);
    }

    public static BotRecord getGlobalBot(Context context, long userId, boolean allowLegacyFallback) {
        if (context == null) return null;
        try {
            SharedPreferences prefs = vaultPrefs(context);
            if (userId > 0L) {
                String scopedBlob = prefs.getString(globalBotKey(userId), null);
                if (scopedBlob != null && !scopedBlob.isEmpty()) {
                    byte[] key = getOrCreateMasterKey(context.getApplicationContext());
                    return decryptBotRecord(key, scopedBlob, aadForGlobalBot(userId), false);
                }
                if (!allowLegacyFallback) {
                    return null;
                }
            }
            String blob = prefs.getString(KEY_GLOBAL_BOT, null);
            if (blob == null || blob.isEmpty()) return null;
            byte[] key = getOrCreateMasterKey(context.getApplicationContext());
            return decryptBotRecord(key, blob, aadForGlobalBot(), false);
        } catch (Throwable t) {
            Log.w(TAG, "getGlobalBot failed: " + safeError(t));
            return null;
        }
    }

    public static BotRecord getChannelBot(Context context, long dialogId) {
        return getChannelBot(context, 0L, dialogId, true);
    }

    public static BotRecord getChannelBot(Context context, long userId, long dialogId) {
        return getChannelBot(context, userId, dialogId, false);
    }

    public static BotRecord getChannelBot(Context context, long userId, long dialogId, boolean allowLegacyFallback) {
        if (context == null || dialogId == 0L) return null;
        try {
            SharedPreferences prefs = vaultPrefs(context);
            if (userId > 0L) {
                String scopedBlob = prefs.getString(channelBotKey(userId, dialogId), null);
                if (scopedBlob != null && !scopedBlob.isEmpty()) {
                    byte[] key = getOrCreateMasterKey(context.getApplicationContext());
                    return decryptBotRecord(key, scopedBlob, aadForChannelBot(userId, dialogId), true);
                }
                if (!allowLegacyFallback) {
                    return null;
                }
            }
            String blob = prefs.getString(KEY_CHANNEL_BOT_PREFIX + dialogId, null);
            if (blob == null || blob.isEmpty()) return null;
            byte[] key = getOrCreateMasterKey(context.getApplicationContext());
            return decryptBotRecord(key, blob, aadForChannelBot(dialogId), true);
        } catch (Throwable t) {
            Log.w(TAG, "getChannelBot failed: " + safeError(t));
            return null;
        }
    }

    public static BotRecord resolveEffectiveBot(Context context, long dialogId) {
        return resolveEffectiveBot(context, 0L, dialogId, true);
    }

    public static BotRecord resolveEffectiveBot(Context context, long userId, long dialogId) {
        return resolveEffectiveBot(context, userId, dialogId, false);
    }

    public static BotRecord resolveEffectiveBot(Context context, long userId, long dialogId, boolean allowLegacyFallback) {
        if (context == null) return null;
        if (dialogId != 0L) {
            BotRecord perChannel = getChannelBot(context, userId, dialogId, allowLegacyFallback);
            if (perChannel != null && perChannel.hasValidToken()) {
                return perChannel;
            }
        }
        return getGlobalBot(context, userId, allowLegacyFallback);
    }

    public static boolean hasChannelOverride(Context context, long dialogId) {
        return hasChannelOverride(context, 0L, dialogId);
    }

    public static boolean hasChannelOverride(Context context, long userId, long dialogId) {
        return hasChannelOverride(context, userId, dialogId, false);
    }

    public static boolean hasChannelOverride(Context context, long userId, long dialogId, boolean allowLegacyFallback) {
        if (context == null || dialogId == 0L) return false;
        SharedPreferences prefs = vaultPrefs(context);
        if (userId > 0L) {
            String scoped = prefs.getString(channelBotKey(userId, dialogId), null);
            if (scoped != null && !scoped.isEmpty()) return true;
            if (!allowLegacyFallback) return false;
        }
        String blob = prefs.getString(KEY_CHANNEL_BOT_PREFIX + dialogId, null);
        return blob != null && !blob.isEmpty();
    }

    public static boolean saveGlobalBot(Context context, BotRecord record) {
        return saveGlobalBot(context, 0L, record);
    }

    public static boolean saveGlobalBot(Context context, long userId, BotRecord record) {
        if (context == null || record == null || !record.hasValidToken()) return false;
        try {
            byte[] key = getOrCreateMasterKey(context.getApplicationContext());
            String enc = encryptBotRecord(key, record.asChannelOverride(false), aadForGlobalBot(userId));
            vaultPrefs(context).edit().putString(globalBotKey(userId), enc).apply();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "saveGlobalBot failed: " + safeError(t));
            return false;
        }
    }

    public static boolean saveChannelBot(Context context, long dialogId, BotRecord record) {
        return saveChannelBot(context, 0L, dialogId, record);
    }

    public static boolean saveChannelBot(Context context, long userId, long dialogId, BotRecord record) {
        if (context == null || dialogId == 0L || record == null || !record.hasValidToken()) return false;
        try {
            byte[] key = getOrCreateMasterKey(context.getApplicationContext());
            String enc = encryptBotRecord(key, record.asChannelOverride(true), aadForChannelBot(userId, dialogId));
            vaultPrefs(context).edit().putString(channelBotKey(userId, dialogId), enc).apply();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "saveChannelBot failed: " + safeError(t));
            return false;
        }
    }

    public static void clearGlobalBot(Context context) {
        clearGlobalBot(context, 0L);
    }

    public static void clearGlobalBot(Context context, long userId) {
        if (context == null) return;
        vaultPrefs(context).edit().remove(globalBotKey(userId)).apply();
    }

    public static void clearChannelBot(Context context, long dialogId) {
        clearChannelBot(context, 0L, dialogId);
    }

    public static void clearChannelBot(Context context, long userId, long dialogId) {
        if (context == null || dialogId == 0L) return;
        vaultPrefs(context).edit().remove(channelBotKey(userId, dialogId)).apply();
    }

    // --- Non-secret presets storage ---

    public static List<ColgramPostButtonsModel.Preset> loadUserPresets(Context context) {
        if (context == null) return new ArrayList<>();
        SharedPreferences prefs = uiPrefs(context);
        return ColgramPostButtonsModel.presetsFromJson(prefs.getString(KEY_SAVED_PRESETS, "[]"));
    }

    public static List<ColgramPostButtonsModel.Preset> loadAllPresets(Context context, boolean ru) {
        List<ColgramPostButtonsModel.Preset> all = new ArrayList<>();
        all.addAll(ColgramPostButtonsModel.builtInPresets(ru));
        all.addAll(loadUserPresets(context));
        return all;
    }

    public static ColgramPostButtonsModel.Preset saveUserPreset(
            Context context, String name, ColgramPostButtonsModel.Grid grid) {
        if (context == null || name == null || name.trim().isEmpty() || grid == null || grid.isEmpty()) {
            return null;
        }
        String cleanName = name.trim();
        List<ColgramPostButtonsModel.Preset> current = loadUserPresets(context);
        List<ColgramPostButtonsModel.Preset> next = new ArrayList<>(current.size() + 1);
        for (ColgramPostButtonsModel.Preset p : current) {
            if (!p.name.equalsIgnoreCase(cleanName)) {
                next.add(p);
            }
        }
        String id = "user_" + System.currentTimeMillis() + "_" + PRESET_ID_SEQ.getAndIncrement();
        ColgramPostButtonsModel.Preset created = new ColgramPostButtonsModel.Preset(
                id, cleanName, grid, System.currentTimeMillis(), false);
        next.add(0, created);
        while (next.size() > 24) {
            next.remove(next.size() - 1);
        }
        uiPrefs(context).edit().putString(KEY_SAVED_PRESETS, ColgramPostButtonsModel.presetsToJson(next)).apply();
        return created;
    }

    public static boolean deleteUserPreset(Context context, String presetId) {
        if (context == null || presetId == null || presetId.isEmpty()) return false;
        List<ColgramPostButtonsModel.Preset> current = loadUserPresets(context);
        List<ColgramPostButtonsModel.Preset> next = new ArrayList<>(current.size());
        boolean removed = false;
        for (ColgramPostButtonsModel.Preset p : current) {
            if (presetId.equals(p.id)) {
                removed = true;
            } else {
                next.add(p);
            }
        }
        if (removed) {
            uiPrefs(context).edit().putString(KEY_SAVED_PRESETS, ColgramPostButtonsModel.presetsToJson(next)).apply();
        }
        return removed;
    }

    // --- Keystore + AES-GCM master key wrapper (mirrors ColgramAccountManager) ---

    private static SharedPreferences vaultPrefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_VAULT, Context.MODE_PRIVATE);
    }

    private static SharedPreferences uiPrefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE);
    }

    private static byte[] getOrCreateMasterKey(Context context) throws GeneralSecurityException {
        if (cachedMasterKey != null) return cachedMasterKey;
        synchronized (VAULT_LOCK) {
            if (cachedMasterKey != null) return cachedMasterKey;
            SharedPreferences prefs = vaultPrefs(context);
            String wrappedB64 = prefs.getString(KEY_WRAPPED_MASTER, null);
            String ivB64 = prefs.getString(KEY_WRAPPED_IV, null);
            boolean hasWrappedMaster = wrappedB64 != null && !wrappedB64.isEmpty()
                    && ivB64 != null && !ivB64.isEmpty();

            SecretKey ksKey = loadOrCreateKeyStoreAesKey();
            if (hasWrappedMaster) {
                if (ksKey == null) {
                    throw new GeneralSecurityException("AndroidKeyStore unavailable for existing post-bot vault");
                }
                try {
                    byte[] iv = ColgramPostButtonsModel.decodeBase64(ivB64);
                    byte[] wrapped = ColgramPostButtonsModel.decodeBase64(wrappedB64);
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.DECRYPT_MODE, ksKey, new GCMParameterSpec(128, iv));
                    cachedMasterKey = c.doFinal(wrapped);
                    return cachedMasterKey;
                } catch (javax.crypto.BadPaddingException
                        | java.security.InvalidKeyException | IllegalArgumentException staleErr) {
                    // KeyStore key was invalidated/lost across reinstall or Auto-Backup restore:
                    // clear stale wrapped master key and unrecoverable old blobs, then re-key cleanly.
                    Log.w(TAG, "Post-bot vault master unwrap failed, re-keying local wrapper: " + staleErr.getMessage());
                    SharedPreferences.Editor ed = prefs.edit()
                            .remove(KEY_WRAPPED_MASTER)
                            .remove(KEY_WRAPPED_IV)
                            .remove(KEY_GLOBAL_BOT);
                    for (String k : prefs.getAll().keySet()) {
                        if (k != null && (k.startsWith(KEY_CHANNEL_BOT_PREFIX) || k.startsWith(KEY_GLOBAL_BOT_SCOPED_PREFIX))) {
                            ed.remove(k);
                        }
                    }
                    ed.apply();
                    ksKey = recreateKeyStoreAesKey();
                }
            }

            if (ksKey != null) {
                byte[] fresh = new byte[32];
                new SecureRandom().nextBytes(fresh);
                byte[] wrapped;
                byte[] iv;
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.ENCRYPT_MODE, ksKey);
                    wrapped = c.doFinal(fresh);
                    iv = c.getIV();
                } catch (java.security.InvalidKeyException invalidKeyErr) {
                    ksKey = recreateKeyStoreAesKey();
                    if (ksKey == null) {
                        throw new GeneralSecurityException("Failed to recreate AndroidKeyStore key", invalidKeyErr);
                    }
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.ENCRYPT_MODE, ksKey);
                    wrapped = c.doFinal(fresh);
                    iv = c.getIV();
                }
                prefs.edit()
                        .putString(KEY_WRAPPED_MASTER, ColgramPostButtonsModel.encodeBase64(wrapped))
                        .putString(KEY_WRAPPED_IV, ColgramPostButtonsModel.encodeBase64(iv))
                        .apply();
                cachedMasterKey = fresh;
                return cachedMasterKey;
            }

            // Software fallback only when hardware KeyStore cannot initialize and no KeyStore-wrapped key exists.
            Log.w(TAG, "AndroidKeyStore unavailable; using software-derived fallback key (not hardware-backed)");
            String saltB64 = prefs.getString(KEY_FALLBACK_SALT, null);
            byte[] salt;
            if (saltB64 == null) {
                salt = ColgramCryptoVault.newSalt();
                prefs.edit().putString(KEY_FALLBACK_SALT,
                        ColgramPostButtonsModel.encodeBase64(salt)).apply();
            } else {
                salt = ColgramPostButtonsModel.decodeBase64(saltB64);
            }
            String material = context.getPackageName() + "|colgram_post_bot_vault_v1";
            cachedMasterKey = ColgramCryptoVault.deriveKey(material.toCharArray(), salt);
            return cachedMasterKey;
        }
    }

    private static SecretKey loadOrCreateKeyStoreAesKey() {
        if (Build.VERSION.SDK_INT < 23) return null;
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(KEYSTORE_ALIAS)) {
                KeyStore.Entry e = ks.getEntry(KEYSTORE_ALIAS, null);
                if (e instanceof KeyStore.SecretKeyEntry) {
                    return ((KeyStore.SecretKeyEntry) e).getSecretKey();
                }
            }
            KeyGenerator kg = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return kg.generateKey();
        } catch (Throwable t) {
            Log.w(TAG, "AndroidKeyStore unavailable: " + safeError(t));
            return null;
        }
    }

    private static SecretKey recreateKeyStoreAesKey() {
        if (Build.VERSION.SDK_INT < 23) return null;
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(KEYSTORE_ALIAS)) {
                ks.deleteEntry(KEYSTORE_ALIAS);
            }
        } catch (Throwable ignored) {}
        return loadOrCreateKeyStoreAesKey();
    }

    private static String safeError(Throwable t) {
        if (t == null) return "unknown";
        String msg = t.getMessage();
        return msg == null ? t.getClass().getSimpleName() : ColgramBotApiPayload.redactBotToken(msg);
    }
}
