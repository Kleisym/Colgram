package org.colgram.core;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Standalone local SQLite store (`colgram_fake_chats.db`) for Colgram Fake Chat Studio.
 *
 * Isolation guarantees:
 * - Zero touches to Telegram's `cache4.db` or any MTProto/network API.
 * - All local media files live strictly inside `<filesDir>/colgram_fake_chat_media/t_<threadId>/`
 *   and are cleaned automatically on message/thread deletion.
 * - Pure-Java JSON serializer/parser (zero `org.json`) and `ColgramBase64` (zero `java.util.Base64`)
 *   for full Android API 24+ and pure-JVM unit-test compatibility.
 */
public final class ColgramFakeChatStore {

    public static final String DB_NAME = "colgram_fake_chats.db";
    public static final int DB_VERSION = 1;
    public static final String MEDIA_ROOT_DIR = "colgram_fake_chat_media";

    /**
     * Synthetic peer ID base (`9_000_000_000_000L + threadId`) so custom contacts
     * and self-DM sandboxes never collide with `UserConfig.getClientUserId()` and
     * never enter Telegram's Saved Messages rendering branch.
     */
    public static final long SYNTHETIC_PEER_BASE = 9_000_000_000_000L;

    // Status modes for fake peer header
    public static final String STATUS_ONLINE = "online";
    public static final String STATUS_TYPING = "typing";
    public static final String STATUS_RECORDING_VOICE = "recording_voice";
    public static final String STATUS_RECENTLY = "recently";
    public static final String STATUS_LAST_SEEN_CUSTOM = "last_seen_custom";
    public static final String STATUS_OFFLINE_HIDDEN = "offline_hidden";
    public static final String STATUS_REAL_SYNC = "real_sync";

    // Message kinds
    public static final String KIND_MESSAGE = "message";
    public static final String KIND_SERVICE_CALL = "service_call";
    public static final String KIND_SERVICE_PIN = "service_pin";
    public static final String KIND_SERVICE_CUSTOM = "service_custom";
    public static final String KIND_DATE_OVERRIDE = "date_override";

    // Outgoing read/delivery checkmark states
    public static final int READ_SENDING = 0; // clock
    public static final int READ_SENT = 1;    // 1 tick
    public static final int READ_READ = 2;    // 2 ticks
    public static final int READ_ERROR = 3;   // red '!'

    // Local media types
    public static final String MEDIA_NONE = "";
    public static final String MEDIA_PHOTO = "photo";
    public static final String MEDIA_VIDEO = "video";
    public static final String MEDIA_VOICE = "voice";
    public static final String MEDIA_STICKER = "sticker";
    public static final String MEDIA_GIF = "gif";

    // Service event subtypes
    public static final String SERVICE_CALL_INCOMING = "call_in";
    public static final String SERVICE_CALL_OUTGOING = "call_out";
    public static final String SERVICE_CALL_MISSED = "call_missed";
    public static final String SERVICE_CALL_DECLINED = "call_declined";
    public static final String SERVICE_PIN = "pin";
    public static final String SERVICE_CUSTOM = "custom";
    public static final String SERVICE_DATE = "date";

    // Entity types (all 12 supported Telegram rich-text entity types)
    public static final String ENT_BOLD = "bold";
    public static final String ENT_ITALIC = "italic";
    public static final String ENT_UNDERLINE = "underline";
    public static final String ENT_STRIKE = "strike";
    public static final String ENT_SPOILER = "spoiler";
    public static final String ENT_CODE = "code";
    public static final String ENT_PRE = "pre";
    public static final String ENT_BLOCKQUOTE = "blockquote";
    public static final String ENT_TEXT_URL = "text_url";
    public static final String ENT_MENTION = "mention";
    public static final String ENT_MENTION_NAME = "mention_name";
    public static final String ENT_CUSTOM_EMOJI = "custom_emoji";

    public static final Set<String> SUPPORTED_ENTITY_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    ENT_BOLD, ENT_ITALIC, ENT_UNDERLINE, ENT_STRIKE,
                    ENT_SPOILER, ENT_CODE, ENT_PRE, ENT_BLOCKQUOTE,
                    ENT_TEXT_URL, ENT_MENTION, ENT_MENTION_NAME, ENT_CUSTOM_EMOJI
            )));

    public static final Set<String> SUPPORTED_STATUS_MODES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    STATUS_ONLINE, STATUS_TYPING, STATUS_RECORDING_VOICE,
                    STATUS_RECENTLY, STATUS_LAST_SEEN_CUSTOM, STATUS_OFFLINE_HIDDEN, STATUS_REAL_SYNC
            )));

    public interface ChangeListener {
        void onFakeChatsChanged(int account);
    }

    // -------------------------------------------------------------------------
    // Pure-Java Data Models
    // -------------------------------------------------------------------------

    public static final class FakeEntity {
        public String type = "";
        public int offset;
        public int length;
        public String url = "";
        public String language = "";
        public long userId;
        public long documentId;
        public boolean collapsed;

        public FakeEntity() {}

        public FakeEntity(String type, int offset, int length) {
            this.type = type == null ? "" : type;
            this.offset = Math.max(0, offset);
            this.length = Math.max(0, length);
        }

        public static FakeEntity customEmoji(int offset, int length, long documentId) {
            FakeEntity e = new FakeEntity(ENT_CUSTOM_EMOJI, offset, length);
            e.documentId = documentId;
            return e;
        }

        public static FakeEntity textUrl(int offset, int length, String url) {
            FakeEntity e = new FakeEntity(ENT_TEXT_URL, offset, length);
            e.url = url == null ? "" : url;
            return e;
        }

        public static FakeEntity pre(int offset, int length, String language) {
            FakeEntity e = new FakeEntity(ENT_PRE, offset, length);
            e.language = language == null ? "" : language;
            return e;
        }

        public static FakeEntity blockquote(int offset, int length, boolean collapsed) {
            FakeEntity e = new FakeEntity(ENT_BLOCKQUOTE, offset, length);
            e.collapsed = collapsed;
            return e;
        }

        public static FakeEntity mentionName(int offset, int length, long userId) {
            FakeEntity e = new FakeEntity(ENT_MENTION_NAME, offset, length);
            e.userId = userId;
            return e;
        }

        public FakeEntity copy() {
            FakeEntity c = new FakeEntity(type, offset, length);
            c.url = url;
            c.language = language;
            c.userId = userId;
            c.documentId = documentId;
            c.collapsed = collapsed;
            return c;
        }
    }

    public static final class FakeReaction {
        public String emoticon = "";
        public long documentId;
        public int count = 1;
        public boolean chosen = true;
        public int chosenOrder;

        public FakeReaction() {}

        public static FakeReaction unicode(String emoticon, int count, boolean chosen) {
            FakeReaction r = new FakeReaction();
            r.emoticon = emoticon == null ? "" : emoticon;
            r.count = Math.max(1, count);
            r.chosen = chosen;
            return r;
        }

        public static FakeReaction customEmoji(long documentId, int count, boolean chosen) {
            FakeReaction r = new FakeReaction();
            r.documentId = documentId;
            r.count = Math.max(1, count);
            r.chosen = chosen;
            return r;
        }

        public boolean isCustom() {
            return documentId != 0L;
        }

        public String key() {
            return isCustom() ? ("doc:" + documentId) : ("emo:" + (emoticon == null ? "" : emoticon));
        }

        public FakeReaction copy() {
            FakeReaction c = new FakeReaction();
            c.emoticon = emoticon;
            c.documentId = documentId;
            c.count = count;
            c.chosen = chosen;
            c.chosenOrder = chosenOrder;
            return c;
        }
    }

    public static final class FakeThread {
        public long id;
        public int account;
        public long realUserId;
        public String customName = "";
        public String customUsername = "";
        public String customAvatarPath = "";
        public boolean verified;
        public boolean premium;
        public long emojiStatusDocId;
        public String statusMode = STATUS_ONLINE;
        public String statusCustomText = "";
        public String draftText = "";
        public long updatedAt;

        // Summary metadata populated by listThreads()
        public String lastMessagePreview = "";
        public int lastMessageDateSec;
        public boolean lastMessageOut;
        public int messageCount;

        public boolean isRealUser() {
            return realUserId > 0L;
        }

        /**
         * Resolves the Telegram peer_id.user_id used inside synthetic MessageObjects.
         * Enforces Trap #2: custom contacts AND self-DM threads use `SYNTHETIC_PEER_BASE + threadId`
         * so `MessageObject.isOutOwner()` never flips into Saved Messages rendering mode.
         */
        public long resolveSyntheticPeerId(long selfUserId) {
            if (realUserId > 0L && realUserId != selfUserId) {
                return realUserId;
            }
            return SYNTHETIC_PEER_BASE + Math.max(1L, id);
        }

        public String displayName() {
            if (customName != null && !customName.trim().isEmpty()) {
                return customName.trim();
            }
            if (customUsername != null && !customUsername.trim().isEmpty()) {
                String u = customUsername.trim();
                return u.startsWith("@") ? u : ("@" + u);
            }
            return realUserId > 0L ? ("User " + realUserId) : "Собеседник";
        }

        public FakeThread copy() {
            FakeThread c = new FakeThread();
            c.id = id;
            c.account = account;
            c.realUserId = realUserId;
            c.customName = customName;
            c.customUsername = customUsername;
            c.customAvatarPath = customAvatarPath;
            c.verified = verified;
            c.premium = premium;
            c.emojiStatusDocId = emojiStatusDocId;
            c.statusMode = statusMode;
            c.statusCustomText = statusCustomText;
            c.draftText = draftText;
            c.updatedAt = updatedAt;
            c.lastMessagePreview = lastMessagePreview;
            c.lastMessageDateSec = lastMessageDateSec;
            c.lastMessageOut = lastMessageOut;
            c.messageCount = messageCount;
            return c;
        }
    }

    public static final class FakeMessage {
        public long id;
        public long threadId;
        public boolean isOut = true;
        public String msgKind = KIND_MESSAGE;
        public String text = "";
        public String entitiesJson = "[]";
        public int dateSec;
        public int editDateSec;
        public int readState = READ_READ;
        public long replyToMsgId;
        public String fwdFromName = "";
        public long fwdFromUserId;
        public String mediaType = MEDIA_NONE;
        public String mediaPath = "";
        public String thumbPath = "";
        public int mediaW;
        public int mediaH;
        public int mediaDuration;
        public int mediaSize;
        public String waveformB64 = "";
        public byte[] tlDocBlob;
        public String reactionsJson = "[]";
        public String serviceType = "";
        public String serviceMetaJson = "{}";
        public long sortOrder;

        public int getSyntheticMsgId() {
            return toSyntheticMessageId(id);
        }

        /**
         * Trap #1 contract: outgoing synthetic messages use negative IDs (`msg.id = -rowId`),
         * so `MessagesController.isOutboxMessageRead` short-circuits before reading `dialogs_dict`:
         * - `READ_SENDING` -> send_state = 1 (SENDING), unread = true  => clock icon
         * - `READ_SENT`    -> send_state = 0 (SENT),    unread = true  => 1 tick
         * - `READ_READ`    -> send_state = 0 (SENT),    unread = false => 2 ticks
         * - `READ_ERROR`   -> send_state = 2 (ERROR),   unread = true  => red '!'
         */
        public int getTelegramSendState() {
            if (readState == READ_SENDING) return 1; // MessageObject.MESSAGE_SEND_STATE_SENDING
            if (readState == READ_ERROR) return 2;   // MessageObject.MESSAGE_SEND_STATE_SEND_ERROR
            return 0;                                // MessageObject.MESSAGE_SEND_STATE_SENT
        }

        public boolean isTelegramUnread() {
            if (!isOut) return false;
            return readState != READ_READ;
        }

        public List<FakeEntity> getEntities() {
            return deserializeEntities(entitiesJson);
        }

        public void setEntities(List<FakeEntity> list) {
            this.entitiesJson = serializeEntities(list);
        }

        public List<FakeReaction> getReactions() {
            return deserializeReactions(reactionsJson);
        }

        public void setReactions(List<FakeReaction> list) {
            this.reactionsJson = serializeReactions(list);
        }

        public Map<String, String> getServiceMeta() {
            return deserializeServiceMeta(serviceMetaJson);
        }

        public void setServiceMeta(Map<String, String> meta) {
            this.serviceMetaJson = serializeServiceMeta(meta);
        }

        public byte[] getWaveformBytes() {
            return decodeWaveform(waveformB64);
        }

        public void setWaveformBytes(byte[] waveform) {
            this.waveformB64 = encodeWaveform(waveform);
        }

        public FakeMessage copy() {
            FakeMessage c = new FakeMessage();
            c.id = id;
            c.threadId = threadId;
            c.isOut = isOut;
            c.msgKind = msgKind;
            c.text = text;
            c.entitiesJson = entitiesJson;
            c.dateSec = dateSec;
            c.editDateSec = editDateSec;
            c.readState = readState;
            c.replyToMsgId = replyToMsgId;
            c.fwdFromName = fwdFromName;
            c.fwdFromUserId = fwdFromUserId;
            c.mediaType = mediaType;
            c.mediaPath = mediaPath;
            c.thumbPath = thumbPath;
            c.mediaW = mediaW;
            c.mediaH = mediaH;
            c.mediaDuration = mediaDuration;
            c.mediaSize = mediaSize;
            c.waveformB64 = waveformB64;
            c.tlDocBlob = tlDocBlob == null ? null : Arrays.copyOf(tlDocBlob, tlDocBlob.length);
            c.reactionsJson = reactionsJson;
            c.serviceType = serviceType;
            c.serviceMetaJson = serviceMetaJson;
            c.sortOrder = sortOrder;
            return c;
        }
    }

    // -------------------------------------------------------------------------
    // Static State & SQLiteOpenHelper
    // -------------------------------------------------------------------------

    private static final Object DB_LOCK = new Object();
    private static final ConcurrentHashMap<Integer, Integer> THREAD_COUNT_CACHE = new ConcurrentHashMap<>();
    private static final CopyOnWriteArrayList<ChangeListener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile DbHelper dbHelper;
    private static volatile Context appContext;

    private ColgramFakeChatStore() {}

    private static final class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context ctx) {
            super(ctx, DB_NAME, null, DB_VERSION);
        }

        @Override
        public void onConfigure(SQLiteDatabase db) {
            super.onConfigure(db);
            try {
                db.enableWriteAheadLogging();
            } catch (Throwable ignored) {}
            try (Cursor c = db.rawQuery("PRAGMA synchronous=NORMAL", null)) {
                if (c != null) c.moveToFirst();
            } catch (Throwable ignored) {}
            try (Cursor c = db.rawQuery("PRAGMA busy_timeout=5000", null)) {
                if (c != null) c.moveToFirst();
            } catch (Throwable ignored) {}
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS fake_threads ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "account INTEGER NOT NULL,"
                    + "real_user_id INTEGER NOT NULL DEFAULT 0,"
                    + "custom_name TEXT NOT NULL DEFAULT '',"
                    + "custom_username TEXT NOT NULL DEFAULT '',"
                    + "custom_avatar_path TEXT NOT NULL DEFAULT '',"
                    + "verified INTEGER NOT NULL DEFAULT 0,"
                    + "premium INTEGER NOT NULL DEFAULT 0,"
                    + "emoji_status_doc_id INTEGER NOT NULL DEFAULT 0,"
                    + "status_mode TEXT NOT NULL DEFAULT 'online',"
                    + "status_custom_text TEXT NOT NULL DEFAULT '',"
                    + "draft_text TEXT NOT NULL DEFAULT '',"
                    + "updated_at INTEGER NOT NULL DEFAULT 0"
                    + ")");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_fake_threads_acc_updated "
                    + "ON fake_threads(account, updated_at DESC)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_fake_threads_acc_real "
                    + "ON fake_threads(account, real_user_id)");

            db.execSQL("CREATE TABLE IF NOT EXISTS fake_messages ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "thread_id INTEGER NOT NULL,"
                    + "is_out INTEGER NOT NULL DEFAULT 1,"
                    + "msg_kind TEXT NOT NULL DEFAULT 'message',"
                    + "text TEXT NOT NULL DEFAULT '',"
                    + "entities_json TEXT NOT NULL DEFAULT '[]',"
                    + "date_sec INTEGER NOT NULL DEFAULT 0,"
                    + "edit_date_sec INTEGER NOT NULL DEFAULT 0,"
                    + "read_state INTEGER NOT NULL DEFAULT 2,"
                    + "reply_to_msg_id INTEGER NOT NULL DEFAULT 0,"
                    + "fwd_from_name TEXT NOT NULL DEFAULT '',"
                    + "fwd_from_user_id INTEGER NOT NULL DEFAULT 0,"
                    + "media_type TEXT NOT NULL DEFAULT '',"
                    + "media_path TEXT NOT NULL DEFAULT '',"
                    + "thumb_path TEXT NOT NULL DEFAULT '',"
                    + "media_w INTEGER NOT NULL DEFAULT 0,"
                    + "media_h INTEGER NOT NULL DEFAULT 0,"
                    + "media_duration INTEGER NOT NULL DEFAULT 0,"
                    + "media_size INTEGER NOT NULL DEFAULT 0,"
                    + "waveform_b64 TEXT NOT NULL DEFAULT '',"
                    + "tl_doc_blob BLOB,"
                    + "reactions_json TEXT NOT NULL DEFAULT '[]',"
                    + "service_type TEXT NOT NULL DEFAULT '',"
                    + "service_meta_json TEXT NOT NULL DEFAULT '{}',"
                    + "sort_order INTEGER NOT NULL DEFAULT 0"
                    + ")");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_fake_messages_thread_order "
                    + "ON fake_messages(thread_id, sort_order ASC, id ASC)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            onCreate(db);
        }
    }

    public static void init(Context ctx) {
        if (ctx == null) return;
        synchronized (DB_LOCK) {
            if (dbHelper == null) {
                Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
                appContext = app;
                dbHelper = new DbHelper(app);
            }
        }
    }

    private static DbHelper requireHelper(Context ctx) {
        if (dbHelper == null && ctx != null) {
            init(ctx);
        }
        return dbHelper;
    }

    private static Context resolveContext(Context ctx) {
        if (ctx != null) {
            return ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        }
        return appContext;
    }

    public static void addListener(ChangeListener listener) {
        if (listener != null && !LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(ChangeListener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    private static void notifyChanged(int account) {
        for (ChangeListener l : LISTENERS) {
            try {
                l.onFakeChatsChanged(account);
            } catch (Throwable ignored) {}
        }
    }

    // -------------------------------------------------------------------------
    // Public Synthetic ID / Waveform / Preview Helpers (pure JVM testable)
    // -------------------------------------------------------------------------

    /**
     * Converts a positive SQLite `fake_messages.id` rowid into a strictly negative
     * synthetic Telegram `TLRPC.Message.id` (`<= -1`) so checkmarks never collide
     * with real `dialogs_dict` `read_outbox_max_id`.
     */
    public static int toSyntheticMessageId(long rowId) {
        if (rowId <= 0L) {
            return -1;
        }
        if (rowId >= Integer.MAX_VALUE) {
            return -(Integer.MAX_VALUE - 1);
        }
        return -(int) rowId;
    }

    public static long fromSyntheticMessageId(int syntheticId) {
        return syntheticId < 0 ? -(long) syntheticId : 0L;
    }

    public static String normalizeStatusMode(String raw) {
        if (raw == null) return STATUS_ONLINE;
        String trimmed = raw.trim().toLowerCase(Locale.US);
        return SUPPORTED_STATUS_MODES.contains(trimmed) ? trimmed : STATUS_ONLINE;
    }

    public static String normalizeMsgKind(String raw) {
        if (raw == null || raw.trim().isEmpty()) return KIND_MESSAGE;
        String t = raw.trim().toLowerCase(Locale.US);
        switch (t) {
            case KIND_MESSAGE:
            case KIND_SERVICE_CALL:
            case KIND_SERVICE_PIN:
            case KIND_SERVICE_CUSTOM:
            case KIND_DATE_OVERRIDE:
                return t;
            default:
                return KIND_MESSAGE;
        }
    }

    public static int clampReadState(int readState) {
        if (readState < READ_SENDING) return READ_SENDING;
        if (readState > READ_ERROR) return READ_ERROR;
        return readState;
    }

    public static String encodeWaveform(byte[] waveform) {
        if (waveform == null || waveform.length == 0) return "";
        return ColgramBase64.encodeToString(waveform);
    }

    public static byte[] decodeWaveform(String b64) {
        if (b64 == null || b64.trim().isEmpty()) return new byte[0];
        try {
            return ColgramBase64.decode(b64.trim());
        } catch (Throwable ignored) {
            return new byte[0];
        }
    }

    /**
     * Generates a deterministic 63-byte 5-bit-packed Telegram audio waveform
     * (100 bars in [2..31]) for synthetic voice notes.
     */
    public static byte[] generateSyntheticWaveform(int durationSec, long seed) {
        byte[] out = new byte[63];
        long state = seed == 0L ? (0x9E3779B97F4A7C15L ^ (durationSec * 31L)) : seed;
        int bitPos = 0;
        for (int i = 0; i < 100; i++) {
            state ^= (state << 13);
            state ^= (state >>> 7);
            state ^= (state << 17);
            double envelope = Math.sin((i + 1) * Math.PI / 101.0);
            int rnd = (int) (Math.abs(state) % 24L);
            int val = (int) Math.round(3 + (rnd + 4) * (0.35 + 0.65 * envelope));
            if (val < 2) val = 2;
            if (val > 31) val = 31;
            int byteIdx = bitPos / 8;
            int bitOff = bitPos % 8;
            if (byteIdx < out.length) {
                out[byteIdx] |= (byte) ((val << bitOff) & 0xFF);
            }
            if (bitOff > 3 && byteIdx + 1 < out.length) {
                out[byteIdx + 1] |= (byte) ((val >>> (8 - bitOff)) & 0xFF);
            }
            bitPos += 5;
        }
        return out;
    }

    public static String formatDurationMmSs(int sec) {
        int s = Math.max(0, sec);
        int m = s / 60;
        int r = s % 60;
        return String.format(Locale.US, "%d:%02d", m, r);
    }

    public static String formatMessagePreview(FakeMessage m) {
        if (m == null) return "Нет сообщений";
        String kind = normalizeMsgKind(m.msgKind);
        if (KIND_SERVICE_CALL.equals(kind)) {
            if (SERVICE_CALL_MISSED.equals(m.serviceType)) return "Пропущенный звонок";
            if (SERVICE_CALL_DECLINED.equals(m.serviceType)) return "Отклонённый звонок";
            if (m.mediaDuration > 0) return "Звонок · " + formatDurationMmSs(m.mediaDuration);
            return m.isOut ? "Исходящий звонок" : "Входящий звонок";
        }
        if (KIND_SERVICE_PIN.equals(kind)) {
            return "Закреплённое сообщение";
        }
        if (KIND_SERVICE_CUSTOM.equals(kind)) {
            return (m.text != null && !m.text.trim().isEmpty()) ? m.text.trim() : "Системное событие";
        }
        if (KIND_DATE_OVERRIDE.equals(kind)) {
            return (m.text != null && !m.text.trim().isEmpty()) ? m.text.trim() : "Разделитель даты";
        }
        String body = m.text == null ? "" : m.text.replace('\n', ' ').trim();
        if (MEDIA_PHOTO.equals(m.mediaType)) {
            return body.isEmpty() ? "Фото" : ("Фото: " + body);
        }
        if (MEDIA_VIDEO.equals(m.mediaType)) {
            return body.isEmpty() ? "Видео" : ("Видео: " + body);
        }
        if (MEDIA_VOICE.equals(m.mediaType)) {
            return "Голосовое (" + formatDurationMmSs(m.mediaDuration) + ")";
        }
        if (MEDIA_STICKER.equals(m.mediaType)) {
            return body.isEmpty() ? "Стикер" : (body + " Стикер");
        }
        if (MEDIA_GIF.equals(m.mediaType)) {
            return body.isEmpty() ? "GIF" : ("GIF: " + body);
        }
        return body.isEmpty() ? "Пустое сообщение" : body;
    }

    // -------------------------------------------------------------------------
    // Thread-Safe CRUD
    // -------------------------------------------------------------------------

    /**
     * Cross-track contract: thread-safe, fast thread count for `account`.
     */
    public static int getThreadCount(Context ctx, int account) {
        Integer cached = THREAD_COUNT_CACHE.get(account);
        if (cached != null) {
            return cached;
        }
        DbHelper helper = requireHelper(ctx);
        if (helper == null) {
            return 0;
        }
        synchronized (DB_LOCK) {
            Integer recheck = THREAD_COUNT_CACHE.get(account);
            if (recheck != null) {
                return recheck;
            }
            int count = queryThreadCountLocked(helper, account);
            THREAD_COUNT_CACHE.put(account, count);
            return count;
        }
    }

    private static int queryThreadCountLocked(DbHelper helper, int account) {
        Cursor c = null;
        try {
            SQLiteDatabase db = helper.getReadableDatabase();
            c = db.rawQuery("SELECT COUNT(*) FROM fake_threads WHERE account = ?",
                    new String[]{String.valueOf(account)});
            if (c != null && c.moveToFirst()) {
                return Math.max(0, c.getInt(0));
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return 0;
    }

    private static void refreshCountCacheLocked(DbHelper helper, int account) {
        if (helper == null) return;
        THREAD_COUNT_CACHE.put(account, queryThreadCountLocked(helper, account));
    }

    public static FakeThread findThreadByRealUser(Context ctx, int account, long realUserId) {
        if (realUserId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                c = db.rawQuery("SELECT id, account, real_user_id, custom_name, custom_username, custom_avatar_path, "
                                + "verified, premium, emoji_status_doc_id, status_mode, status_custom_text, draft_text, updated_at "
                                + "FROM fake_threads WHERE account = ? AND real_user_id = ? ORDER BY id ASC LIMIT 1",
                        new String[]{String.valueOf(account), String.valueOf(realUserId)});
                if (c != null && c.moveToFirst()) {
                    return readThreadRow(c);
                }
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(c);
            }
            return null;
        }
    }

    public static FakeThread createOrGetThreadForUser(
            Context ctx,
            int account,
            long realUserId,
            String fallbackName,
            String fallbackUsername,
            boolean verified,
            boolean premium,
            long emojiStatusDocId) {
        if (realUserId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            FakeThread existing = findThreadByRealUser(ctx, account, realUserId);
            if (existing != null) {
                return existing;
            }
            long now = System.currentTimeMillis();
            ContentValues cv = new ContentValues();
            cv.put("account", account);
            cv.put("real_user_id", realUserId);
            cv.put("custom_name", nonNull(fallbackName));
            cv.put("custom_username", nonNull(fallbackUsername));
            cv.put("custom_avatar_path", "");
            cv.put("verified", verified ? 1 : 0);
            cv.put("premium", premium ? 1 : 0);
            cv.put("emoji_status_doc_id", emojiStatusDocId);
            cv.put("status_mode", STATUS_REAL_SYNC);
            cv.put("status_custom_text", "");
            cv.put("draft_text", "");
            cv.put("updated_at", now);

            SQLiteDatabase db = helper.getWritableDatabase();
            long id = db.insert("fake_threads", null, cv);
            if (id <= 0L) return null;
            refreshCountCacheLocked(helper, account);
            FakeThread created = getThreadLocked(db, id);
            notifyChanged(account);
            return created;
        }
    }

    public static FakeThread createCustomThread(
            Context ctx,
            int account,
            String customName,
            String customUsername,
            String customAvatarPath,
            boolean verified,
            boolean premium,
            long emojiStatusDocId,
            String statusMode,
            String statusCustomText) {
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            long now = System.currentTimeMillis();
            ContentValues cv = new ContentValues();
            cv.put("account", account);
            cv.put("real_user_id", 0L);
            cv.put("custom_name", nonNull(customName).trim().isEmpty() ? "Собеседник" : customName.trim());
            cv.put("custom_username", normalizeUsername(customUsername));
            cv.put("custom_avatar_path", nonNull(customAvatarPath));
            cv.put("verified", verified ? 1 : 0);
            cv.put("premium", premium ? 1 : 0);
            cv.put("emoji_status_doc_id", emojiStatusDocId);
            cv.put("status_mode", normalizeStatusMode(statusMode));
            cv.put("status_custom_text", nonNull(statusCustomText));
            cv.put("draft_text", "");
            cv.put("updated_at", now);

            SQLiteDatabase db = helper.getWritableDatabase();
            long id = db.insert("fake_threads", null, cv);
            if (id <= 0L) return null;
            refreshCountCacheLocked(helper, account);
            FakeThread created = getThreadLocked(db, id);
            notifyChanged(account);
            return created;
        }
    }

    public static boolean updateThread(Context ctx, FakeThread thread) {
        if (thread == null || thread.id <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("custom_name", nonNull(thread.customName));
            cv.put("custom_username", normalizeUsername(thread.customUsername));
            cv.put("custom_avatar_path", nonNull(thread.customAvatarPath));
            cv.put("verified", thread.verified ? 1 : 0);
            cv.put("premium", thread.premium ? 1 : 0);
            cv.put("emoji_status_doc_id", thread.emojiStatusDocId);
            cv.put("status_mode", normalizeStatusMode(thread.statusMode));
            cv.put("status_custom_text", nonNull(thread.statusCustomText));
            cv.put("draft_text", nonNull(thread.draftText));
            cv.put("updated_at", thread.updatedAt > 0L ? thread.updatedAt : System.currentTimeMillis());
            int rows = db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(thread.id)});
            if (rows > 0) {
                notifyChanged(thread.account);
                return true;
            }
            return false;
        }
    }

    public static boolean updateThreadDraft(Context ctx, long threadId, String draftText) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("draft_text", nonNull(draftText));
            return db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(threadId)}) > 0;
        }
    }

    public static FakeThread getThread(Context ctx, long threadId) {
        if (threadId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            return getThreadLocked(helper.getReadableDatabase(), threadId);
        }
    }

    private static FakeThread getThreadLocked(SQLiteDatabase db, long threadId) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT id, account, real_user_id, custom_name, custom_username, custom_avatar_path, "
                            + "verified, premium, emoji_status_doc_id, status_mode, status_custom_text, draft_text, updated_at "
                            + "FROM fake_threads WHERE id = ? LIMIT 1",
                    new String[]{String.valueOf(threadId)});
            if (c != null && c.moveToFirst()) {
                return readThreadRow(c);
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return null;
    }

    public static List<FakeThread> listThreads(Context ctx, int account) {
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return new ArrayList<>();
        synchronized (DB_LOCK) {
            List<FakeThread> out = new ArrayList<>();
            Cursor c = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                c = db.rawQuery("SELECT id, account, real_user_id, custom_name, custom_username, custom_avatar_path, "
                                + "verified, premium, emoji_status_doc_id, status_mode, status_custom_text, draft_text, updated_at "
                                + "FROM fake_threads WHERE account = ? ORDER BY updated_at DESC, id DESC",
                        new String[]{String.valueOf(account)});
                while (c != null && c.moveToNext()) {
                    FakeThread t = readThreadRow(c);
                    populateThreadSummaryLocked(db, t);
                    out.add(t);
                }
                THREAD_COUNT_CACHE.put(account, out.size());
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(c);
            }
            return out;
        }
    }

    private static void populateThreadSummaryLocked(SQLiteDatabase db, FakeThread t) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COUNT(*) FROM fake_messages WHERE thread_id = ?",
                    new String[]{String.valueOf(t.id)});
            if (c != null && c.moveToFirst()) {
                t.messageCount = c.getInt(0);
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }

        Cursor last = null;
        try {
            last = db.rawQuery("SELECT id, thread_id, is_out, msg_kind, text, entities_json, date_sec, edit_date_sec, "
                            + "read_state, reply_to_msg_id, fwd_from_name, fwd_from_user_id, media_type, media_path, "
                            + "thumb_path, media_w, media_h, media_duration, media_size, waveform_b64, tl_doc_blob, "
                            + "reactions_json, service_type, service_meta_json, sort_order "
                            + "FROM fake_messages WHERE thread_id = ? ORDER BY sort_order DESC, id DESC LIMIT 1",
                    new String[]{String.valueOf(t.id)});
            if (last != null && last.moveToFirst()) {
                FakeMessage m = readMessageRow(last);
                t.lastMessagePreview = formatMessagePreview(m);
                t.lastMessageDateSec = m.dateSec;
                t.lastMessageOut = m.isOut;
            } else {
                t.lastMessagePreview = "";
                t.lastMessageDateSec = (int) (t.updatedAt / 1000L);
                t.lastMessageOut = false;
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(last);
        }
    }

    public static boolean deleteThread(Context ctx, long threadId) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            FakeThread existing = getThreadLocked(db, threadId);
            if (existing == null) return false;
            db.beginTransaction();
            try {
                db.delete("fake_messages", "thread_id = ?", new String[]{String.valueOf(threadId)});
                db.delete("fake_threads", "id = ?", new String[]{String.valueOf(threadId)});
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            refreshCountCacheLocked(helper, existing.account);
            // Automatically clean up isolated thread media dir + owned custom avatar
            if (resolvedCtx != null) {
                deleteDirRecursive(getThreadMediaDir(resolvedCtx, threadId));
                if (!existing.customAvatarPath.isEmpty()
                        && isPathInsideMediaRoot(resolvedCtx, existing.customAvatarPath)) {
                    deleteFileIfUnreferencedLocked(db, resolvedCtx, existing.customAvatarPath);
                }
            }
            notifyChanged(existing.account);
            return true;
        }
    }

    public static FakeMessage insertMessage(Context ctx, FakeMessage msg) {
        if (msg == null || msg.threadId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            FakeThread thread = getThreadLocked(db, msg.threadId);
            if (thread == null) return null;

            long sortOrder = msg.sortOrder;
            if (sortOrder <= 0L) {
                sortOrder = queryNextSortOrderLocked(db, msg.threadId);
            }
            int dateSec = msg.dateSec > 0 ? msg.dateSec : (int) (System.currentTimeMillis() / 1000L);

            ContentValues cv = messageToContentValues(msg, dateSec, sortOrder);
            long id = db.insert("fake_messages", null, cv);
            if (id <= 0L) return null;

            ContentValues tv = new ContentValues();
            tv.put("updated_at", System.currentTimeMillis());
            db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(msg.threadId)});

            FakeMessage inserted = msg.copy();
            inserted.id = id;
            inserted.dateSec = dateSec;
            inserted.sortOrder = sortOrder;
            notifyChanged(thread.account);
            return inserted;
        }
    }

    public static boolean updateMessage(Context ctx, FakeMessage msg) {
        if (msg == null || msg.id <= 0L || msg.threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            FakeThread thread = getThreadLocked(db, msg.threadId);
            int dateSec = msg.dateSec > 0 ? msg.dateSec : (int) (System.currentTimeMillis() / 1000L);
            long sortOrder = msg.sortOrder > 0L ? msg.sortOrder : msg.id;
            ContentValues cv = messageToContentValues(msg, dateSec, sortOrder);
            int rows = db.update("fake_messages", cv, "id = ?", new String[]{String.valueOf(msg.id)});
            if (rows > 0 && thread != null) {
                ContentValues tv = new ContentValues();
                tv.put("updated_at", System.currentTimeMillis());
                db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(msg.threadId)});
                notifyChanged(thread.account);
            }
            return rows > 0;
        }
    }

    public static boolean deleteMessage(Context ctx, long messageId) {
        if (messageId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            FakeMessage existing = getMessageLocked(db, messageId);
            if (existing == null) return false;
            FakeThread thread = getThreadLocked(db, existing.threadId);
            int rows = db.delete("fake_messages", "id = ?", new String[]{String.valueOf(messageId)});
            if (rows > 0) {
                if (resolvedCtx != null) {
                    if (!existing.mediaPath.isEmpty()) {
                        deleteFileIfUnreferencedLocked(db, resolvedCtx, existing.mediaPath);
                    }
                    if (!existing.thumbPath.isEmpty()) {
                        deleteFileIfUnreferencedLocked(db, resolvedCtx, existing.thumbPath);
                    }
                }
                if (thread != null) {
                    notifyChanged(thread.account);
                }
                return true;
            }
            return false;
        }
    }

    public static boolean clearMessages(Context ctx, long threadId) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            FakeThread thread = getThreadLocked(db, threadId);
            if (thread == null) return false;

            List<String> paths = new ArrayList<>();
            Cursor c = null;
            try {
                c = db.rawQuery("SELECT media_path, thumb_path FROM fake_messages WHERE thread_id = ?",
                        new String[]{String.valueOf(threadId)});
                while (c != null && c.moveToNext()) {
                    String mp = c.getString(0);
                    String tp = c.getString(1);
                    if (mp != null && !mp.isEmpty()) paths.add(mp);
                    if (tp != null && !tp.isEmpty()) paths.add(tp);
                }
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(c);
            }

            db.delete("fake_messages", "thread_id = ?", new String[]{String.valueOf(threadId)});
            if (resolvedCtx != null) {
                for (String p : paths) {
                    if (!p.equals(thread.customAvatarPath)) {
                        deleteFileIfUnreferencedLocked(db, resolvedCtx, p);
                    }
                }
            }
            notifyChanged(thread.account);
            return true;
        }
    }

    public static List<FakeMessage> listMessages(Context ctx, long threadId) {
        if (threadId <= 0L) return new ArrayList<>();
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return new ArrayList<>();
        synchronized (DB_LOCK) {
            List<FakeMessage> out = new ArrayList<>();
            Cursor c = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                c = db.rawQuery("SELECT id, thread_id, is_out, msg_kind, text, entities_json, date_sec, edit_date_sec, "
                                + "read_state, reply_to_msg_id, fwd_from_name, fwd_from_user_id, media_type, media_path, "
                                + "thumb_path, media_w, media_h, media_duration, media_size, waveform_b64, tl_doc_blob, "
                                + "reactions_json, service_type, service_meta_json, sort_order "
                                + "FROM fake_messages WHERE thread_id = ? ORDER BY sort_order ASC, id ASC",
                        new String[]{String.valueOf(threadId)});
                while (c != null && c.moveToNext()) {
                    out.add(readMessageRow(c));
                }
            } catch (Throwable ignored) {
            } finally {
                closeQuietly(c);
            }
            return out;
        }
    }

    public static FakeThread duplicateThread(Context ctx, long sourceThreadId) {
        if (sourceThreadId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            SQLiteDatabase db = helper.getWritableDatabase();
            FakeThread src = getThreadLocked(db, sourceThreadId);
            if (src == null) return null;
            List<FakeMessage> srcMessages = listMessages(ctx, sourceThreadId);

            long now = System.currentTimeMillis();
            ContentValues tcv = new ContentValues();
            tcv.put("account", src.account);
            // Keep real_user_id = 0 for custom duplicate if duplicating real user so duplicate doesn't clash
            // with findThreadByRealUser; copy display attributes faithfully.
            tcv.put("real_user_id", 0L);
            String baseName = src.displayName();
            tcv.put("custom_name", baseName + " (копия)");
            tcv.put("custom_username", nonNull(src.customUsername));
            tcv.put("custom_avatar_path", "");
            tcv.put("verified", src.verified ? 1 : 0);
            tcv.put("premium", src.premium ? 1 : 0);
            tcv.put("emoji_status_doc_id", src.emojiStatusDocId);
            tcv.put("status_mode", normalizeStatusMode(src.statusMode));
            tcv.put("status_custom_text", nonNull(src.statusCustomText));
            tcv.put("draft_text", nonNull(src.draftText));
            tcv.put("updated_at", now);

            long newThreadId = db.insert("fake_threads", null, tcv);
            if (newThreadId <= 0L) return null;

            // Clone custom avatar into isolated dir if present
            if (resolvedCtx != null && !src.customAvatarPath.isEmpty()) {
                File srcAv = new File(src.customAvatarPath);
                if (srcAv.isFile()) {
                    String clonedAv = copyFileToThreadMedia(resolvedCtx, newThreadId, srcAv, "avatar");
                    if (!clonedAv.isEmpty()) {
                        ContentValues avCv = new ContentValues();
                        avCv.put("custom_avatar_path", clonedAv);
                        db.update("fake_threads", avCv, "id = ?", new String[]{String.valueOf(newThreadId)});
                    }
                }
            }

            Map<Long, Long> idRemap = new HashMap<>();
            List<FakeMessage> insertedList = new ArrayList<>(srcMessages.size());
            db.beginTransaction();
            try {
                for (int i = 0; i < srcMessages.size(); i++) {
                    FakeMessage sm = srcMessages.get(i);
                    FakeMessage nm = sm.copy();
                    nm.id = 0L;
                    nm.threadId = newThreadId;
                    nm.replyToMsgId = 0L; // patched in second pass once new IDs exist
                    if (resolvedCtx != null && !sm.mediaPath.isEmpty()) {
                        File mf = new File(sm.mediaPath);
                        if (mf.isFile()) {
                            nm.mediaPath = copyFileToThreadMedia(resolvedCtx, newThreadId, mf, "m");
                        }
                    }
                    if (resolvedCtx != null && !sm.thumbPath.isEmpty()) {
                        if (sm.thumbPath.equals(sm.mediaPath)) {
                            nm.thumbPath = nm.mediaPath;
                        } else {
                            File tf = new File(sm.thumbPath);
                            if (tf.isFile()) {
                                nm.thumbPath = copyFileToThreadMedia(resolvedCtx, newThreadId, tf, "t");
                            }
                        }
                    }
                    ContentValues mcv = messageToContentValues(nm, nm.dateSec, i + 1L);
                    long newId = db.insert("fake_messages", null, mcv);
                    if (newId > 0L) {
                        idRemap.put(sm.id, newId);
                        nm.id = newId;
                        nm.replyToMsgId = sm.replyToMsgId; // keep original to remap below
                        insertedList.add(nm);
                    }
                }
                for (FakeMessage nm : insertedList) {
                    if (nm.replyToMsgId > 0L) {
                        Long mapped = idRemap.get(nm.replyToMsgId);
                        if (mapped != null && mapped > 0L) {
                            ContentValues rcv = new ContentValues();
                            rcv.put("reply_to_msg_id", mapped);
                            db.update("fake_messages", rcv, "id = ?", new String[]{String.valueOf(nm.id)});
                        }
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }

            refreshCountCacheLocked(helper, src.account);
            FakeThread created = getThreadLocked(db, newThreadId);
            notifyChanged(src.account);
            return created;
        }
    }

    // -------------------------------------------------------------------------
    // Isolated Local Media Storage Helpers
    // -------------------------------------------------------------------------

    public static File getMediaRootDir(Context ctx) {
        Context app = resolveContext(ctx);
        if (app == null) return null;
        File dir = new File(app.getFilesDir(), MEDIA_ROOT_DIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static File getThreadMediaDir(Context ctx, long threadId) {
        File root = getMediaRootDir(ctx);
        if (root == null) return null;
        File dir = new File(root, "t_" + Math.max(0L, threadId));
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static boolean isPathInsideMediaRoot(Context ctx, String path) {
        if (ctx == null || path == null || path.isEmpty()) return false;
        File root = getMediaRootDir(ctx);
        if (root == null) return false;
        try {
            String rootCanon = root.getCanonicalPath();
            String fileCanon = new File(path).getCanonicalPath();
            return fileCanon.equals(rootCanon) || fileCanon.startsWith(rootCanon + File.separator);
        } catch (IOException ignored) {
            return false;
        }
    }

    public static String copyStreamToThreadMedia(Context ctx, long threadId, InputStream in, String prefix, String ext) {
        if (ctx == null || in == null) return "";
        File dir = getThreadMediaDir(ctx, threadId);
        if (dir == null) return "";
        String safePrefix = sanitizeFileToken(prefix, "media");
        String safeExt = sanitizeFileToken(ext, "bin");
        File outFile = new File(dir, safePrefix + "_" + System.currentTimeMillis() + "_"
                + (Math.abs(System.nanoTime()) % 100000L) + "." + safeExt);
        byte[] buf = new byte[16384];
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
            return outFile.getAbsolutePath();
        } catch (Throwable ignored) {
            try { outFile.delete(); } catch (Throwable ignored2) {}
            return "";
        }
    }

    public static String copyFileToThreadMedia(Context ctx, long threadId, File src, String prefix) {
        if (ctx == null || src == null || !src.isFile()) return "";
        String name = src.getName();
        String ext = "bin";
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot + 1 < name.length()) {
            ext = name.substring(dot + 1);
        }
        try (FileInputStream fis = new FileInputStream(src)) {
            return copyStreamToThreadMedia(ctx, threadId, fis, prefix, ext);
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void deleteDirRecursive(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    deleteDirRecursive(child);
                } else {
                    try { child.delete(); } catch (Throwable ignored) {}
                }
            }
        }
        try { dir.delete(); } catch (Throwable ignored) {}
    }

    private static void deleteFileIfUnreferencedLocked(SQLiteDatabase db, Context ctx, String path) {
        if (path == null || path.isEmpty() || !isPathInsideMediaRoot(ctx, path)) {
            return;
        }
        Cursor c = null;
        try {
            c = db.rawQuery(
                    "SELECT (SELECT COUNT(*) FROM fake_messages WHERE media_path = ? OR thumb_path = ?) "
                            + "+ (SELECT COUNT(*) FROM fake_threads WHERE custom_avatar_path = ?)",
                    new String[]{path, path, path});
            if (c != null && c.moveToFirst() && c.getInt(0) > 0) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        } finally {
            closeQuietly(c);
        }
        try {
            File f = new File(path);
            if (f.isFile()) {
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static String sanitizeFileToken(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 16; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.length() == 0 ? fallback : sb.toString();
    }

    // -------------------------------------------------------------------------
    // Internal SQLite Helpers
    // -------------------------------------------------------------------------

    private static FakeMessage getMessageLocked(SQLiteDatabase db, long messageId) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT id, thread_id, is_out, msg_kind, text, entities_json, date_sec, edit_date_sec, "
                            + "read_state, reply_to_msg_id, fwd_from_name, fwd_from_user_id, media_type, media_path, "
                            + "thumb_path, media_w, media_h, media_duration, media_size, waveform_b64, tl_doc_blob, "
                            + "reactions_json, service_type, service_meta_json, sort_order "
                            + "FROM fake_messages WHERE id = ? LIMIT 1",
                    new String[]{String.valueOf(messageId)});
            if (c != null && c.moveToFirst()) {
                return readMessageRow(c);
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return null;
    }

    private static long queryNextSortOrderLocked(SQLiteDatabase db, long threadId) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM fake_messages WHERE thread_id = ?",
                    new String[]{String.valueOf(threadId)});
            if (c != null && c.moveToFirst()) {
                return Math.max(1L, c.getLong(0));
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return 1L;
    }

    private static ContentValues messageToContentValues(FakeMessage msg, int dateSec, long sortOrder) {
        ContentValues cv = new ContentValues();
        cv.put("thread_id", msg.threadId);
        cv.put("is_out", msg.isOut ? 1 : 0);
        cv.put("msg_kind", normalizeMsgKind(msg.msgKind));
        cv.put("text", nonNull(msg.text));
        cv.put("entities_json", (msg.entitiesJson == null || msg.entitiesJson.isEmpty()) ? "[]" : msg.entitiesJson);
        cv.put("date_sec", dateSec);
        cv.put("edit_date_sec", Math.max(0, msg.editDateSec));
        cv.put("read_state", clampReadState(msg.readState));
        cv.put("reply_to_msg_id", Math.max(0L, msg.replyToMsgId));
        cv.put("fwd_from_name", nonNull(msg.fwdFromName));
        cv.put("fwd_from_user_id", Math.max(0L, msg.fwdFromUserId));
        cv.put("media_type", nonNull(msg.mediaType));
        cv.put("media_path", nonNull(msg.mediaPath));
        cv.put("thumb_path", nonNull(msg.thumbPath));
        cv.put("media_w", Math.max(0, msg.mediaW));
        cv.put("media_h", Math.max(0, msg.mediaH));
        cv.put("media_duration", Math.max(0, msg.mediaDuration));
        cv.put("media_size", Math.max(0, msg.mediaSize));
        cv.put("waveform_b64", nonNull(msg.waveformB64));
        if (msg.tlDocBlob != null && msg.tlDocBlob.length > 0) {
            cv.put("tl_doc_blob", msg.tlDocBlob);
        } else {
            cv.putNull("tl_doc_blob");
        }
        cv.put("reactions_json", (msg.reactionsJson == null || msg.reactionsJson.isEmpty()) ? "[]" : msg.reactionsJson);
        cv.put("service_type", nonNull(msg.serviceType));
        cv.put("service_meta_json", (msg.serviceMetaJson == null || msg.serviceMetaJson.isEmpty()) ? "{}" : msg.serviceMetaJson);
        cv.put("sort_order", sortOrder);
        return cv;
    }

    private static FakeThread readThreadRow(Cursor c) {
        FakeThread t = new FakeThread();
        t.id = c.getLong(0);
        t.account = c.getInt(1);
        t.realUserId = c.getLong(2);
        t.customName = nonNull(c.getString(3));
        t.customUsername = nonNull(c.getString(4));
        t.customAvatarPath = nonNull(c.getString(5));
        t.verified = c.getInt(6) != 0;
        t.premium = c.getInt(7) != 0;
        t.emojiStatusDocId = c.getLong(8);
        t.statusMode = normalizeStatusMode(c.getString(9));
        t.statusCustomText = nonNull(c.getString(10));
        t.draftText = nonNull(c.getString(11));
        t.updatedAt = c.getLong(12);
        return t;
    }

    private static FakeMessage readMessageRow(Cursor c) {
        FakeMessage m = new FakeMessage();
        m.id = c.getLong(0);
        m.threadId = c.getLong(1);
        m.isOut = c.getInt(2) != 0;
        m.msgKind = normalizeMsgKind(c.getString(3));
        m.text = nonNull(c.getString(4));
        m.entitiesJson = nonNull(c.getString(5));
        m.dateSec = c.getInt(6);
        m.editDateSec = c.getInt(7);
        m.readState = clampReadState(c.getInt(8));
        m.replyToMsgId = c.getLong(9);
        m.fwdFromName = nonNull(c.getString(10));
        m.fwdFromUserId = c.getLong(11);
        m.mediaType = nonNull(c.getString(12));
        m.mediaPath = nonNull(c.getString(13));
        m.thumbPath = nonNull(c.getString(14));
        m.mediaW = c.getInt(15);
        m.mediaH = c.getInt(16);
        m.mediaDuration = c.getInt(17);
        m.mediaSize = c.getInt(18);
        m.waveformB64 = nonNull(c.getString(19));
        m.tlDocBlob = c.isNull(20) ? null : c.getBlob(20);
        m.reactionsJson = nonNull(c.getString(21));
        m.serviceType = nonNull(c.getString(22));
        m.serviceMetaJson = nonNull(c.getString(23));
        m.sortOrder = c.getLong(24);
        return m;
    }

    private static String normalizeUsername(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        while (t.startsWith("@")) {
            t = t.substring(1).trim();
        }
        return t;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static void closeQuietly(Cursor c) {
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Java JSON Serialization & Deserialization (zero org.json!)
    // -------------------------------------------------------------------------

    public static String serializeEntities(List<FakeEntity> list) {
        if (list == null || list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder(list.size() * 48);
        sb.append('[');
        boolean first = true;
        for (int i = 0; i < list.size(); i++) {
            FakeEntity e = list.get(i);
            if (e == null || e.type == null || !SUPPORTED_ENTITY_TYPES.contains(e.type) || e.length <= 0) {
                continue;
            }
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"t\":");
            appendJsonString(sb, e.type);
            sb.append(",\"o\":").append(Math.max(0, e.offset));
            sb.append(",\"l\":").append(e.length);
            if (e.url != null && !e.url.isEmpty()) {
                sb.append(",\"u\":");
                appendJsonString(sb, e.url);
            }
            if (e.language != null && !e.language.isEmpty()) {
                sb.append(",\"lang\":");
                appendJsonString(sb, e.language);
            }
            if (e.userId > 0L) {
                sb.append(",\"uid\":").append(e.userId);
            }
            if (e.documentId != 0L) {
                sb.append(",\"did\":").append(e.documentId);
            }
            if (e.collapsed) {
                sb.append(",\"col\":true");
            }
            sb.append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static List<FakeEntity> deserializeEntities(String json) {
        List<FakeEntity> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object parsed = JsonParser.parse(json);
            if (!(parsed instanceof List<?>)) return out;
            List<?> arr = (List<?>) parsed;
            for (Object item : arr) {
                if (!(item instanceof Map<?, ?>)) continue;
                Map<String, Object> map = (Map<String, Object>) item;
                String type = asString(map.get("t"));
                if (!SUPPORTED_ENTITY_TYPES.contains(type)) continue;
                int offset = asInt(map.get("o"), -1);
                int length = asInt(map.get("l"), 0);
                if (offset < 0 || length <= 0) continue;
                FakeEntity e = new FakeEntity(type, offset, length);
                e.url = asString(map.get("u"));
                e.language = asString(map.get("lang"));
                e.userId = asLong(map.get("uid"), 0L);
                e.documentId = asLong(map.get("did"), 0L);
                e.collapsed = asBool(map.get("col"), false);
                out.add(e);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static String serializeReactions(List<FakeReaction> list) {
        if (list == null || list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder(list.size() * 44);
        sb.append('[');
        boolean first = true;
        for (int i = 0; i < list.size(); i++) {
            FakeReaction r = list.get(i);
            if (r == null) continue;
            boolean hasEmoji = r.emoticon != null && !r.emoticon.isEmpty();
            if (!hasEmoji && r.documentId == 0L) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append('{');
            boolean field = false;
            if (hasEmoji) {
                sb.append("\"e\":");
                appendJsonString(sb, r.emoticon);
                field = true;
            }
            if (r.documentId != 0L) {
                if (field) sb.append(',');
                sb.append("\"d\":").append(r.documentId);
                field = true;
            }
            if (field) sb.append(',');
            sb.append("\"c\":").append(Math.max(1, r.count));
            sb.append(",\"ch\":").append(r.chosen ? "true" : "false");
            if (r.chosenOrder != 0) {
                sb.append(",\"o\":").append(r.chosenOrder);
            }
            sb.append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static List<FakeReaction> deserializeReactions(String json) {
        List<FakeReaction> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object parsed = JsonParser.parse(json);
            if (!(parsed instanceof List<?>)) return out;
            List<?> arr = (List<?>) parsed;
            for (Object item : arr) {
                if (!(item instanceof Map<?, ?>)) continue;
                Map<String, Object> map = (Map<String, Object>) item;
                FakeReaction r = new FakeReaction();
                r.emoticon = asString(map.get("e"));
                r.documentId = asLong(map.get("d"), 0L);
                if (r.emoticon.isEmpty() && r.documentId == 0L) continue;
                r.count = Math.max(1, asInt(map.get("c"), 1));
                r.chosen = asBool(map.get("ch"), true);
                r.chosenOrder = asInt(map.get("o"), 0);
                out.add(r);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static String serializeServiceMeta(Map<String, String> meta) {
        if (meta == null || meta.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder(meta.size() * 32);
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, String> entry : meta.entrySet()) {
            if (entry.getKey() == null) continue;
            if (!first) sb.append(',');
            first = false;
            appendJsonString(sb, entry.getKey());
            sb.append(':');
            appendJsonString(sb, entry.getValue() == null ? "" : entry.getValue());
        }
        sb.append('}');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, String> deserializeServiceMeta(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object parsed = JsonParser.parse(json);
            if (!(parsed instanceof Map<?, ?>)) return out;
            Map<String, Object> map = (Map<String, Object>) parsed;
            for (Map.Entry<String, Object> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    out.put(entry.getKey(), asString(entry.getValue()));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"':  sb.append("\\\""); break;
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
        }
        sb.append('"');
    }

    private static String asString(Object o) {
        if (o == null) return "";
        return (o instanceof String) ? (String) o : String.valueOf(o);
    }

    private static boolean asBool(Object o, boolean defVal) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        if (o instanceof String) {
            String s = ((String) o).trim();
            if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
            if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        }
        return defVal;
    }

    private static long asLong(Object o, long defVal) {
        if (o instanceof Number) return ((Number) o).longValue();
        if (o instanceof String) {
            String s = ((String) o).trim();
            if (!s.isEmpty()) {
                try {
                    return Long.parseLong(s);
                } catch (NumberFormatException ignored) {}
            }
        }
        return defVal;
    }

    private static int asInt(Object o, int defVal) {
        return (int) asLong(o, defVal);
    }

    private static final class JsonParser {
        private final String src;
        private int pos;

        private JsonParser(String src) {
            this.src = src;
        }

        static Object parse(String json) {
            JsonParser p = new JsonParser(json);
            p.skipWs();
            Object v = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("trailing json chars at " + p.pos);
            }
            return v;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object readValue() {
            skipWs();
            if (pos >= src.length()) throw new IllegalArgumentException("unexpected eof");
            char c = src.charAt(pos);
            if (c == '{') return readObject();
            if (c == '[') return readArray();
            if (c == '"') return readString();
            if (c == 't') return readLiteral("true", Boolean.TRUE);
            if (c == 'f') return readLiteral("false", Boolean.FALSE);
            if (c == 'n') return readLiteral("null", null);
            if (c == '-' || (c >= '0' && c <= '9')) return readNumber();
            throw new IllegalArgumentException("unexpected char '" + c + "' at " + pos);
        }

        private Map<String, Object> readObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < src.length()) {
                skipWs();
                if (src.charAt(pos) != '"') throw new IllegalArgumentException("expected key string at " + pos);
                String key = readString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':' at " + pos);
                }
                pos++;
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("unterminated object");
                char next = src.charAt(pos++);
                if (next == '}') return map;
                if (next != ',') throw new IllegalArgumentException("expected ',' or '}' at " + (pos - 1));
            }
            throw new IllegalArgumentException("unterminated object");
        }

        private List<Object> readArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < src.length()) {
                list.add(readValue());
                skipWs();
                if (pos >= src.length()) throw new IllegalArgumentException("unterminated array");
                char next = src.charAt(pos++);
                if (next == ']') return list;
                if (next != ',') throw new IllegalArgumentException("expected ',' or ']' at " + (pos - 1));
            }
            throw new IllegalArgumentException("unterminated array");
        }

        private String readString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= src.length()) throw new IllegalArgumentException("unterminated escape");
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"':  sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/':  sb.append('/'); break;
                        case 'b':  sb.append('\b'); break;
                        case 'f':  sb.append('\f'); break;
                        case 'n':  sb.append('\n'); break;
                        case 'r':  sb.append('\r'); break;
                        case 't':  sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > src.length()) throw new IllegalArgumentException("bad unicode escape");
                            int cp = Integer.parseInt(src.substring(pos, pos + 4), 16);
                            sb.append((char) cp);
                            pos += 4;
                            break;
                        default:
                            sb.append(esc);
                            break;
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Object readLiteral(String lit, Object val) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("expected " + lit + " at " + pos);
            }
            pos += lit.length();
            return val;
        }

        private Number readNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') pos++;
            boolean isFloat = false;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    isFloat = true;
                    pos++;
                } else {
                    break;
                }
            }
            String token = src.substring(start, pos);
            if (isFloat) {
                return Double.parseDouble(token);
            }
            return Long.parseLong(token);
        }
    }
}
