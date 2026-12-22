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
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
    public static final int DB_VERSION = 3;
    public static final int BACKUP_SCHEMA_VERSION = 3;
    public static final String MEDIA_ROOT_DIR = "colgram_fake_chat_media";

    // Dialog / peer kinds supported by Fake Chat Studio
    public static final String PEER_TYPE_USER = "user";
    public static final String PEER_TYPE_GROUP = "group";
    public static final String PEER_TYPE_CHANNEL = "channel";

    // Studio meta preference keys stored in `fake_meta`
    public static final String META_STEALTH_MODE = "stealth_mode";
    public static final String META_PLAY_SOUNDS = "play_sounds";
    public static final String META_DIRECTOR_MENU_ITEM = "director_menu_item";

    /**
     * Synthetic peer ID base (`9_000_000_000_000L + threadId`) so custom contacts
     * and self-DM sandboxes never collide with `UserConfig.getClientUserId()` and
     * never enter Telegram's Saved Messages rendering branch.
     */
    public static final long SYNTHETIC_PEER_BASE = 9_000_000_000_000L;

    // Status modes for fake peer header (all native Telegram 12.10.6 statuses)
    public static final String STATUS_ONLINE = "online";
    public static final String STATUS_TYPING = "typing";
    public static final String STATUS_RECORDING_VOICE = "recording_voice";
    public static final String STATUS_RECORDING_VIDEO = "recording_video";
    public static final String STATUS_UPLOADING_PHOTO = "uploading_photo";
    public static final String STATUS_CHOOSING_STICKER = "choosing_sticker";
    public static final String STATUS_RECENTLY = "recently";
    public static final String STATUS_LAST_SEEN_CUSTOM = "last_seen_custom";
    public static final String STATUS_OFFLINE_HIDDEN = "offline_hidden";
    public static final String STATUS_REAL_SYNC = "real_sync";

    // Contact badge types (none / bot / scam / fake)
    public static final String BADGE_NONE = "";
    public static final String BADGE_BOT = "bot";
    public static final String BADGE_SCAM = "scam";
    public static final String BADGE_FAKE = "fake";

    // Message kinds
    public static final String KIND_MESSAGE = "message";
    public static final String KIND_SERVICE_CALL = "service_call";
    public static final String KIND_SERVICE_PIN = "service_pin";
    public static final String KIND_SERVICE_CUSTOM = "service_custom";
    public static final String KIND_DATE_OVERRIDE = "date_override";
    public static final String KIND_UNREAD_DIVIDER = "unread_divider";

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
    public static final String MEDIA_FILE = "file";
    public static final String MEDIA_AUDIO = "audio";
    public static final String MEDIA_LOCATION = "location";
    public static final String MEDIA_POLL = "poll";
    public static final String MEDIA_CONTACT = "contact";
    public static final String MEDIA_DICE = "dice";

    // Service event subtypes
    public static final String SERVICE_CALL_INCOMING = "call_in";
    public static final String SERVICE_CALL_OUTGOING = "call_out";
    public static final String SERVICE_CALL_MISSED = "call_missed";
    public static final String SERVICE_CALL_DECLINED = "call_declined";
    public static final String SERVICE_PIN = "pin";
    public static final String SERVICE_CUSTOM = "custom";
    public static final String SERVICE_DATE = "date";
    public static final String SERVICE_UNREAD = "unread";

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
                    STATUS_RECORDING_VIDEO, STATUS_UPLOADING_PHOTO, STATUS_CHOOSING_STICKER,
                    STATUS_RECENTLY, STATUS_LAST_SEEN_CUSTOM, STATUS_OFFLINE_HIDDEN, STATUS_REAL_SYNC
            )));

    public static final Set<String> SUPPORTED_BADGE_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    BADGE_NONE, BADGE_BOT, BADGE_SCAM, BADGE_FAKE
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
        public long realDialogId;
        public String peerType = PEER_TYPE_USER;
        public int memberCount;
        public String customName = "";
        public String customUsername = "";
        public String customBio = "";
        public String customPhone = "";
        public String customBirthday = "";
        public String customChannel = "";
        public String badgeType = BADGE_NONE;
        public String customAvatarPath = "";
        public boolean verified;
        public boolean premium;
        public long emojiStatusDocId;
        public String statusMode = STATUS_ONLINE;
        public String statusCustomText = "";
        public String draftText = "";
        public long pinnedMsgId;
        public boolean muted;
        public boolean pinnedInList;
        public int unreadCount;
        public boolean profileCustomized;
        public long updatedAt;

        // Summary metadata populated by listThreads()
        public String lastMessagePreview = "";
        public int lastMessageDateSec;
        public boolean lastMessageOut;
        public int messageCount;

        public boolean isRealUser() {
            return realUserId > 0L && !isGroup() && !isChannel();
        }

        public boolean isGroup() {
            return PEER_TYPE_GROUP.equals(peerType);
        }

        public boolean isChannel() {
            return PEER_TYPE_CHANNEL.equals(peerType);
        }

        public boolean isChatDialog() {
            return isGroup() || isChannel();
        }

        public long resolveRealDialogId() {
            if (realDialogId != 0L) return realDialogId;
            return realUserId > 0L ? realUserId : 0L;
        }

        public long resolveRealChatId() {
            long did = resolveRealDialogId();
            return did < 0L ? -did : 0L;
        }

        /**
         * Returns true when tapping the chat header should open the local pixel-identical
         * synthetic profile view (custom contact, or real contact with local profile overrides).
         * Pure real-user / real-chat threads without local profile overrides open native Telegram ProfileActivity.
         */
        public boolean shouldUseSyntheticProfile() {
            return resolveRealDialogId() == 0L || profileCustomized;
        }

        public boolean hasCustomBio() {
            return customBio != null && !customBio.trim().isEmpty();
        }

        public boolean hasCustomPhone() {
            return customPhone != null && !customPhone.trim().isEmpty();
        }

        public boolean hasCustomBirthday() {
            return customBirthday != null && !customBirthday.trim().isEmpty();
        }

        public boolean hasCustomChannel() {
            return customChannel != null && !customChannel.trim().isEmpty();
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
            c.realDialogId = realDialogId;
            c.peerType = peerType;
            c.memberCount = memberCount;
            c.customName = customName;
            c.customUsername = customUsername;
            c.customBio = customBio;
            c.customPhone = customPhone;
            c.customBirthday = customBirthday;
            c.customChannel = customChannel;
            c.badgeType = badgeType;
            c.customAvatarPath = customAvatarPath;
            c.verified = verified;
            c.premium = premium;
            c.emojiStatusDocId = emojiStatusDocId;
            c.statusMode = statusMode;
            c.statusCustomText = statusCustomText;
            c.draftText = draftText;
            c.pinnedMsgId = pinnedMsgId;
            c.muted = muted;
            c.pinnedInList = pinnedInList;
            c.unreadCount = unreadCount;
            c.profileCustomized = profileCustomized;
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
        public long documentId;
        public long accessHash;
        public String fileReferenceB64 = "";
        public int dcId;
        public String mimeType = "";
        public String stickerAlt = "";
        public String reactionsJson = "[]";
        public String serviceType = "";
        public String serviceMetaJson = "{}";
        public long sortOrder;
        public long senderUserId;
        public String senderName = "";
        public int viewsCount;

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

        public static final String META_REPLY_QUOTE = "reply_quote";
        public static final String META_REPLY_DELETED_NAME = "reply_deleted_name";
        public static final String META_DOC_ID = "doc_id";
        public static final String META_DOC_ACCESS_HASH = "doc_access_hash";
        public static final String META_DOC_FILE_REF_B64 = "doc_file_ref_b64";
        public static final String META_DOC_DC_ID = "doc_dc_id";
        public static final String META_DOC_MIME_TYPE = "doc_mime_type";
        public static final String META_STICKER_ALT = "sticker_alt";
        public static final String META_FILE_NAME = "file_name";
        public static final String META_AUDIO_TITLE = "audio_title";
        public static final String META_AUDIO_PERFORMER = "audio_performer";
        public static final String META_GEO_LAT = "geo_lat";
        public static final String META_GEO_LNG = "geo_lng";
        public static final String META_POLL_JSON = "poll_json";
        public static final String META_CONTACT_JSON = "contact_json";
        public static final String META_DICE_JSON = "dice_json";

        public Map<String, String> getServiceMeta() {
            return deserializeServiceMeta(serviceMetaJson);
        }

        public void setServiceMeta(Map<String, String> meta) {
            this.serviceMetaJson = serializeServiceMeta(meta);
        }

        public String getReplyQuoteText() {
            Map<String, String> meta = getServiceMeta();
            String q = meta.get(META_REPLY_QUOTE);
            return q != null ? q : "";
        }

        public void setReplyQuoteText(String quoteText) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            String trimmed = quoteText != null ? quoteText.trim() : "";
            if (trimmed.isEmpty()) {
                meta.remove(META_REPLY_QUOTE);
            } else {
                meta.put(META_REPLY_QUOTE, trimmed);
            }
            setServiceMeta(meta);
        }

        public String getReplyDeletedFallbackName() {
            Map<String, String> meta = getServiceMeta();
            String n = meta.get(META_REPLY_DELETED_NAME);
            return n != null ? n : "";
        }

        public void setReplyDeletedFallbackName(String name) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            String trimmed = name != null ? name.trim() : "";
            if (trimmed.isEmpty()) {
                meta.remove(META_REPLY_DELETED_NAME);
            } else {
                meta.put(META_REPLY_DELETED_NAME, trimmed);
            }
            setServiceMeta(meta);
        }

        public String getFileName() {
            Map<String, String> meta = getServiceMeta();
            String n = meta.get(META_FILE_NAME);
            return n != null ? n : "";
        }

        public void setFileName(String fileName) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            String trimmed = fileName != null ? fileName.trim() : "";
            if (trimmed.isEmpty()) {
                meta.remove(META_FILE_NAME);
            } else {
                meta.put(META_FILE_NAME, trimmed);
            }
            setServiceMeta(meta);
        }

        public String getAudioTitle() {
            Map<String, String> meta = getServiceMeta();
            String n = meta.get(META_AUDIO_TITLE);
            return n != null ? n : "";
        }

        public String getAudioPerformer() {
            Map<String, String> meta = getServiceMeta();
            String n = meta.get(META_AUDIO_PERFORMER);
            return n != null ? n : "";
        }

        public void setAudioMetadata(String title, String performer) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            String t = title != null ? title.trim() : "";
            String p = performer != null ? performer.trim() : "";
            if (t.isEmpty()) meta.remove(META_AUDIO_TITLE);
            else meta.put(META_AUDIO_TITLE, t);
            if (p.isEmpty()) meta.remove(META_AUDIO_PERFORMER);
            else meta.put(META_AUDIO_PERFORMER, p);
            setServiceMeta(meta);
        }

        public double getGeoLat() {
            String raw = getServiceMeta().get(META_GEO_LAT);
            if (raw == null || raw.isEmpty()) return 0.0;
            try { return Double.parseDouble(raw); } catch (NumberFormatException ignored) { return 0.0; }
        }

        public double getGeoLng() {
            String raw = getServiceMeta().get(META_GEO_LNG);
            if (raw == null || raw.isEmpty()) return 0.0;
            try { return Double.parseDouble(raw); } catch (NumberFormatException ignored) { return 0.0; }
        }

        public void setGeoCoords(double lat, double lng) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            meta.put(META_GEO_LAT, String.valueOf(lat));
            meta.put(META_GEO_LNG, String.valueOf(lng));
            setServiceMeta(meta);
        }

        public PollData getPollData() {
            return deserializePollData(getServiceMeta().get(META_POLL_JSON));
        }

        public void setPollData(PollData data) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            if (data == null) {
                meta.remove(META_POLL_JSON);
            } else {
                meta.put(META_POLL_JSON, serializePollData(data));
            }
            setServiceMeta(meta);
        }

        public ContactData getContactData() {
            return deserializeContactData(getServiceMeta().get(META_CONTACT_JSON));
        }

        public void setContactData(ContactData data) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            if (data == null) {
                meta.remove(META_CONTACT_JSON);
            } else {
                meta.put(META_CONTACT_JSON, serializeContactData(data));
            }
            setServiceMeta(meta);
        }

        public DiceData getDiceData() {
            return deserializeDiceData(getServiceMeta().get(META_DICE_JSON));
        }

        public void setDiceData(DiceData data) {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            if (data == null) {
                meta.remove(META_DICE_JSON);
            } else {
                meta.put(META_DICE_JSON, serializeDiceData(data));
            }
            setServiceMeta(meta);
        }

        public byte[] getWaveformBytes() {
            return decodeWaveform(waveformB64);
        }

        public void setWaveformBytes(byte[] waveform) {
            this.waveformB64 = encodeWaveform(waveform);
        }

        public byte[] getFileReferenceBytes() {
            if (fileReferenceB64 == null || fileReferenceB64.isEmpty()) {
                return new byte[0];
            }
            try {
                byte[] decoded = ColgramBase64.decode(fileReferenceB64);
                return decoded != null ? decoded : new byte[0];
            } catch (Throwable ignored) {
                return new byte[0];
            }
        }

        public void setFileReferenceBytes(byte[] ref) {
            if (ref == null || ref.length == 0) {
                this.fileReferenceB64 = "";
            } else {
                this.fileReferenceB64 = ColgramBase64.encodeToString(ref);
            }
        }

        public String getLocalMediaPath() {
            return mediaPath == null ? "" : mediaPath;
        }

        public void setLocalMediaPath(String path) {
            this.mediaPath = path == null ? "" : path;
        }

        public int getMediaWidth() {
            return mediaW;
        }

        public int getMediaHeight() {
            return mediaH;
        }

        public boolean isStickerOrGif() {
            return MEDIA_STICKER.equals(mediaType) || MEDIA_GIF.equals(mediaType);
        }

        public boolean hasDocumentMetadata() {
            return documentId != 0L
                    || (tlDocBlob != null && tlDocBlob.length > 0)
                    || (mimeType != null && !mimeType.isEmpty())
                    || (mediaPath != null && !mediaPath.isEmpty());
        }

        public void applyDocumentMetadata(
                String type,
                long docId,
                long docAccessHash,
                byte[] fileRef,
                int docDcId,
                String docMimeType,
                int width,
                int height,
                int durationSec,
                int sizeBytes,
                String alt,
                String localMediaPath) {
            this.mediaType = MEDIA_GIF.equals(type) ? MEDIA_GIF : MEDIA_STICKER;
            this.documentId = docId;
            this.accessHash = docAccessHash;
            setFileReferenceBytes(fileRef);
            this.dcId = docDcId;
            this.mimeType = normalizeStickerOrGifMime(this.mediaType, docMimeType, localMediaPath);
            if (MEDIA_GIF.equals(this.mediaType)) {
                int[] dims = clampGifDimensions(width, height, 1280);
                this.mediaW = dims[0];
                this.mediaH = dims[1];
            } else {
                this.mediaW = width > 0 ? width : 512;
                this.mediaH = height > 0 ? height : 512;
            }
            this.mediaDuration = Math.max(0, durationSec);
            this.mediaSize = Math.max(0, sizeBytes);
            this.stickerAlt = alt == null ? "" : alt.trim();
            if (localMediaPath != null && !localMediaPath.isEmpty()) {
                this.mediaPath = localMediaPath;
            }
            syncDocumentMetaToServiceMeta();
        }

        public void syncDocumentMetaToServiceMeta() {
            Map<String, String> meta = new LinkedHashMap<>(getServiceMeta());
            if (documentId != 0L) meta.put(META_DOC_ID, String.valueOf(documentId));
            else meta.remove(META_DOC_ID);
            if (accessHash != 0L) meta.put(META_DOC_ACCESS_HASH, String.valueOf(accessHash));
            else meta.remove(META_DOC_ACCESS_HASH);
            if (fileReferenceB64 != null && !fileReferenceB64.isEmpty()) meta.put(META_DOC_FILE_REF_B64, fileReferenceB64);
            else meta.remove(META_DOC_FILE_REF_B64);
            if (dcId != 0) meta.put(META_DOC_DC_ID, String.valueOf(dcId));
            else meta.remove(META_DOC_DC_ID);
            if (mimeType != null && !mimeType.isEmpty()) meta.put(META_DOC_MIME_TYPE, mimeType);
            else meta.remove(META_DOC_MIME_TYPE);
            if (stickerAlt != null && !stickerAlt.isEmpty()) meta.put(META_STICKER_ALT, stickerAlt);
            else meta.remove(META_STICKER_ALT);
            setServiceMeta(meta);
        }

        public void hydrateDocumentMetaFromServiceMeta() {
            Map<String, String> meta = getServiceMeta();
            if (meta.isEmpty()) return;
            if (documentId == 0L) {
                String raw = meta.get(META_DOC_ID);
                if (raw != null && !raw.isEmpty()) {
                    try { documentId = Long.parseLong(raw.trim()); } catch (NumberFormatException ignored) {}
                }
            }
            if (accessHash == 0L) {
                String raw = meta.get(META_DOC_ACCESS_HASH);
                if (raw != null && !raw.isEmpty()) {
                    try { accessHash = Long.parseLong(raw.trim()); } catch (NumberFormatException ignored) {}
                }
            }
            if (fileReferenceB64 == null || fileReferenceB64.isEmpty()) {
                String raw = meta.get(META_DOC_FILE_REF_B64);
                if (raw != null && !raw.isEmpty()) {
                    fileReferenceB64 = raw;
                }
            }
            if (dcId == 0) {
                String raw = meta.get(META_DOC_DC_ID);
                if (raw != null && !raw.isEmpty()) {
                    try { dcId = Integer.parseInt(raw.trim()); } catch (NumberFormatException ignored) {}
                }
            }
            if (mimeType == null || mimeType.isEmpty()) {
                String raw = meta.get(META_DOC_MIME_TYPE);
                if (raw != null && !raw.isEmpty()) {
                    mimeType = raw;
                }
            }
            if (stickerAlt == null || stickerAlt.isEmpty()) {
                String raw = meta.get(META_STICKER_ALT);
                if (raw != null && !raw.isEmpty()) {
                    stickerAlt = raw;
                }
            }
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
            c.documentId = documentId;
            c.accessHash = accessHash;
            c.fileReferenceB64 = fileReferenceB64;
            c.dcId = dcId;
            c.mimeType = mimeType;
            c.stickerAlt = stickerAlt;
            c.reactionsJson = reactionsJson;
            c.serviceType = serviceType;
            c.serviceMetaJson = serviceMetaJson;
            c.sortOrder = sortOrder;
            c.senderUserId = senderUserId;
            c.senderName = senderName;
            c.viewsCount = viewsCount;
            return c;
        }
    }

    /**
     * Pure-Java structured poll payload stored in `serviceMetaJson["poll_json"]`.
     */
    public static final class PollOptionData {
        public String text = "";
        public String optionB64 = "";
        public int voters;
        public boolean chosen;
        public boolean correct;

        public byte[] getOptionBytes() {
            if (optionB64 == null || optionB64.isEmpty()) {
                return new byte[0];
            }
            try {
                byte[] decoded = ColgramBase64.decode(optionB64);
                return decoded != null ? decoded : new byte[0];
            } catch (Throwable ignored) {
                return new byte[0];
            }
        }
    }

    public static final class PollData {
        public long id;
        public String question = "";
        public boolean closed;
        public boolean publicVoters;
        public boolean multipleChoice;
        public boolean quiz;
        public int totalVoters;
        public String solution = "";
        public List<PollOptionData> options = new ArrayList<>();
    }

    public static final class ContactData {
        public String firstName = "";
        public String lastName = "";
        public String phoneNumber = "";
        public String vcard = "";
        public long userId;

        public String displayName() {
            String full = ((firstName == null ? "" : firstName.trim()) + " "
                    + (lastName == null ? "" : lastName.trim())).trim();
            if (!full.isEmpty()) return full;
            return phoneNumber == null ? "" : phoneNumber.trim();
        }
    }

    public static final class DiceData {
        public String emoticon = "";
        public int value;
    }

    /**
     * Pure-Java descriptor for a scheduled simulated auto-reply from the peer
     * (e.g. show "печатает..." or "записывает голосовое..." for 3s/5s/10s then deliver).
     */
    public static final class AutoReplySpec {
        public static final int MIN_DELAY_SEC = 1;
        public static final int MAX_DELAY_SEC = 60;

        public int delaySec = 3;
        public String activityMode = STATUS_TYPING;
        public String text = "";
        public List<FakeEntity> entities = new ArrayList<>();
        public String mediaType = MEDIA_NONE;
        public int voiceDurationSec;
        public boolean playSound = true;

        public static int clampDelaySec(int sec) {
            if (sec < MIN_DELAY_SEC) return MIN_DELAY_SEC;
            if (sec > MAX_DELAY_SEC) return MAX_DELAY_SEC;
            return sec;
        }

        public static String normalizeActivityMode(String mode) {
            if (STATUS_RECORDING_VOICE.equals(mode)) {
                return STATUS_RECORDING_VOICE;
            }
            return STATUS_TYPING;
        }

        public static AutoReplySpec ofText(int delaySec, String text) {
            AutoReplySpec spec = new AutoReplySpec();
            spec.delaySec = clampDelaySec(delaySec);
            spec.activityMode = STATUS_TYPING;
            spec.text = text == null ? "" : text;
            spec.mediaType = MEDIA_NONE;
            spec.playSound = true;
            return spec;
        }

        public static AutoReplySpec ofVoice(int delaySec, int voiceDurationSec) {
            AutoReplySpec spec = new AutoReplySpec();
            spec.delaySec = clampDelaySec(delaySec);
            spec.activityMode = STATUS_RECORDING_VOICE;
            spec.mediaType = MEDIA_VOICE;
            spec.voiceDurationSec = Math.max(1, Math.min(300, voiceDurationSec));
            spec.playSound = true;
            return spec;
        }

        public boolean isVoice() {
            return MEDIA_VOICE.equals(mediaType);
        }

        public boolean isValid() {
            if (isVoice()) {
                return voiceDurationSec > 0;
            }
            return text != null && !text.trim().isEmpty();
        }
    }

    /**
     * Pure-Java portable JSON backup container for a fake chat thread and its messages.
     */
    public static final class ThreadBackupBundle {
        public int schemaVersion = BACKUP_SCHEMA_VERSION;
        public FakeThread thread;
        public List<FakeMessage> messages = new ArrayList<>();
    }

    // -------------------------------------------------------------------------
    // Static State & SQLiteOpenHelper
    // -------------------------------------------------------------------------

    private static final Object DB_LOCK = new Object();
    private static final ConcurrentHashMap<Integer, Integer> THREAD_COUNT_CACHE = new ConcurrentHashMap<>();
    private static final CopyOnWriteArrayList<ChangeListener> LISTENERS = new CopyOnWriteArrayList<>();

    // Global studio preferences (in-memory volatile cache + persisted in fake_meta)
    private static volatile boolean metaLoadedFromDisk = false;
    private static volatile boolean stealthModeEnabled = true; // ON by default (zero giveaway UI!)
    private static volatile boolean soundsEnabled = true;
    private static volatile boolean directorMenuItemEnabled = true; // Stealth controls tucked inside top-right ⋮ by default

    private static final String THREAD_SELECT_COLS =
            "id, account, real_user_id, custom_name, custom_username, custom_avatar_path, "
            + "verified, premium, emoji_status_doc_id, status_mode, status_custom_text, draft_text, updated_at, "
            + "custom_bio, custom_phone, pinned_msg_id, muted, pinned_in_list, unread_count, profile_customized, "
            + "custom_birthday, custom_channel, badge_type, peer_type, real_dialog_id, member_count";

    private static final String MSG_SELECT_COLS =
            "id, thread_id, is_out, msg_kind, text, entities_json, date_sec, edit_date_sec, "
            + "read_state, reply_to_msg_id, fwd_from_name, fwd_from_user_id, media_type, media_path, "
            + "thumb_path, media_w, media_h, media_duration, media_size, waveform_b64, tl_doc_blob, "
            + "reactions_json, service_type, service_meta_json, sort_order, "
            + "sender_user_id, sender_name, views_count";

    private static final String MSG_SUMMARY_COLS =
            "id, thread_id, is_out, msg_kind, text, entities_json, date_sec, edit_date_sec, "
            + "read_state, reply_to_msg_id, fwd_from_name, fwd_from_user_id, media_type, media_path, "
            + "thumb_path, media_w, media_h, media_duration, media_size, waveform_b64, NULL, "
            + "reactions_json, service_type, service_meta_json, sort_order, "
            + "sender_user_id, sender_name, views_count";

    private static volatile DbHelper dbHelper;
    private static volatile Context appContext;

    private ColgramFakeChatStore() {}

    /**
     * Returns ALTER TABLE statements needed to migrate a v1 `fake_threads` table to v2.
     * Pure-JVM testable without Android SQLite.
     */
    public static List<String> getSchemaUpgradeStatements(Set<String> existingThreadColumns) {
        Set<String> cols = existingThreadColumns == null ? Collections.emptySet() : existingThreadColumns;
        List<String> stmts = new ArrayList<>();
        if (!cols.contains("custom_bio")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN custom_bio TEXT NOT NULL DEFAULT ''");
        }
        if (!cols.contains("custom_phone")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN custom_phone TEXT NOT NULL DEFAULT ''");
        }
        if (!cols.contains("pinned_msg_id")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN pinned_msg_id INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("muted")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN muted INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("pinned_in_list")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN pinned_in_list INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("unread_count")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN unread_count INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("profile_customized")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN profile_customized INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("custom_birthday")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN custom_birthday TEXT NOT NULL DEFAULT ''");
        }
        if (!cols.contains("custom_channel")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN custom_channel TEXT NOT NULL DEFAULT ''");
        }
        if (!cols.contains("badge_type")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN badge_type TEXT NOT NULL DEFAULT ''");
        }
        if (!cols.contains("peer_type")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN peer_type TEXT NOT NULL DEFAULT 'user'");
        }
        if (!cols.contains("real_dialog_id")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN real_dialog_id INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("member_count")) {
            stmts.add("ALTER TABLE fake_threads ADD COLUMN member_count INTEGER NOT NULL DEFAULT 0");
        }
        return stmts;
    }

    /** Returns ALTER TABLE statements needed to migrate `fake_messages` to v3. */
    public static List<String> getMessageSchemaUpgradeStatements(Set<String> existingMsgColumns) {
        Set<String> cols = existingMsgColumns == null ? Collections.emptySet() : existingMsgColumns;
        List<String> stmts = new ArrayList<>();
        if (!cols.contains("sender_user_id")) {
            stmts.add("ALTER TABLE fake_messages ADD COLUMN sender_user_id INTEGER NOT NULL DEFAULT 0");
        }
        if (!cols.contains("sender_name")) {
            stmts.add("ALTER TABLE fake_messages ADD COLUMN sender_name TEXT NOT NULL DEFAULT ''");
        }
        if (!cols.contains("views_count")) {
            stmts.add("ALTER TABLE fake_messages ADD COLUMN views_count INTEGER NOT NULL DEFAULT 0");
        }
        return stmts;
    }

    /**
     * Returns the CREATE TABLE IF NOT EXISTS statements for Fake Chat Studio.
     * Pure-JVM testable without Android SQLite.
     */
    public static List<String> getCreateTableStatements() {
        List<String> stmts = new ArrayList<>(3);
        stmts.add("CREATE TABLE IF NOT EXISTS fake_threads ("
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
                + "updated_at INTEGER NOT NULL DEFAULT 0,"
                + "custom_bio TEXT NOT NULL DEFAULT '',"
                + "custom_phone TEXT NOT NULL DEFAULT '',"
                + "pinned_msg_id INTEGER NOT NULL DEFAULT 0,"
                + "muted INTEGER NOT NULL DEFAULT 0,"
                + "pinned_in_list INTEGER NOT NULL DEFAULT 0,"
                + "unread_count INTEGER NOT NULL DEFAULT 0,"
                + "profile_customized INTEGER NOT NULL DEFAULT 0,"
                + "custom_birthday TEXT NOT NULL DEFAULT '',"
                + "custom_channel TEXT NOT NULL DEFAULT '',"
                + "badge_type TEXT NOT NULL DEFAULT '',"
                + "peer_type TEXT NOT NULL DEFAULT 'user',"
                + "real_dialog_id INTEGER NOT NULL DEFAULT 0,"
                + "member_count INTEGER NOT NULL DEFAULT 0"
                + ")");
        stmts.add("CREATE TABLE IF NOT EXISTS fake_messages ("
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
                + "sort_order INTEGER NOT NULL DEFAULT 0,"
                + "sender_user_id INTEGER NOT NULL DEFAULT 0,"
                + "sender_name TEXT NOT NULL DEFAULT '',"
                + "views_count INTEGER NOT NULL DEFAULT 0"
                + ")");
        stmts.add("CREATE TABLE IF NOT EXISTS fake_meta ("
                + "key TEXT PRIMARY KEY,"
                + "value TEXT NOT NULL DEFAULT ''"
                + ")");
        return stmts;
    }

    /**
     * Returns the CREATE INDEX IF NOT EXISTS statements for Fake Chat Studio.
     * Must always run AFTER all ALTER TABLE column migrations are complete.
     */
    public static List<String> getCreateIndexStatements() {
        List<String> stmts = new ArrayList<>(4);
        stmts.add("CREATE INDEX IF NOT EXISTS idx_fake_threads_acc_updated "
                + "ON fake_threads(account, pinned_in_list DESC, updated_at DESC)");
        stmts.add("CREATE INDEX IF NOT EXISTS idx_fake_threads_acc_real "
                + "ON fake_threads(account, real_user_id)");
        stmts.add("CREATE INDEX IF NOT EXISTS idx_fake_threads_acc_dialog "
                + "ON fake_threads(account, real_dialog_id)");
        stmts.add("CREATE INDEX IF NOT EXISTS idx_fake_messages_thread_order "
                + "ON fake_messages(thread_id, sort_order ASC, id ASC)");
        return stmts;
    }

    /**
     * Returns the complete ordered SQL sequence for upgrading from v1/v2 to v3:
     * ALTER TABLE column migrations -> dialog_id backfill -> DROP old index -> CREATE INDEXes.
     */
    public static List<String> buildSchemaUpgradePlan(
            Set<String> existingThreadColumns,
            Set<String> existingMsgColumns) {
        List<String> plan = new ArrayList<>();
        plan.addAll(getSchemaUpgradeStatements(existingThreadColumns));
        plan.addAll(getMessageSchemaUpgradeStatements(existingMsgColumns));
        plan.add("UPDATE fake_threads SET real_dialog_id = real_user_id WHERE real_dialog_id = 0 AND real_user_id > 0");
        plan.add("DROP INDEX IF EXISTS idx_fake_threads_acc_updated");
        plan.addAll(getCreateIndexStatements());
        return plan;
    }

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

        private static void ensureTablesCreated(SQLiteDatabase db) {
            if (db == null) return;
            List<String> tables = getCreateTableStatements();
            for (int i = 0; i < tables.size(); i++) {
                try {
                    db.execSQL(tables.get(i));
                } catch (Throwable err) {
                    logErrorQuietly("ensureTablesCreated", err);
                }
            }
        }

        private static void ensureIndexesCreated(SQLiteDatabase db) {
            if (db == null) return;
            List<String> indexes = getCreateIndexStatements();
            for (int i = 0; i < indexes.size(); i++) {
                try {
                    db.execSQL(indexes.get(i));
                } catch (Throwable err) {
                    logErrorQuietly("ensureIndexesCreated", err);
                }
            }
        }

        private static Set<String> readExistingColumns(SQLiteDatabase db, String tableName) {
            Set<String> existing = new HashSet<>();
            if (db == null || tableName == null) return existing;
            Cursor c = null;
            try {
                c = db.rawQuery("PRAGMA table_info(" + tableName + ")", null);
                while (c != null && c.moveToNext()) {
                    String colName = c.getString(1);
                    if (colName != null) {
                        existing.add(colName.toLowerCase(Locale.US));
                    }
                }
            } catch (Throwable err) {
                logErrorQuietly("readExistingColumns:" + tableName, err);
            } finally {
                closeQuietly(c);
            }
            return existing;
        }

        private static void ensureAllColumnsPresent(SQLiteDatabase db) {
            if (db == null) return;
            Set<String> existingThreads = readExistingColumns(db, "fake_threads");
            List<String> alters = getSchemaUpgradeStatements(existingThreads);
            for (int i = 0; i < alters.size(); i++) {
                try {
                    db.execSQL(alters.get(i));
                } catch (Throwable err) {
                    logErrorQuietly("ensureThreadColumns", err);
                }
            }
            Set<String> existingMsgCols = readExistingColumns(db, "fake_messages");
            List<String> msgAlters = getMessageSchemaUpgradeStatements(existingMsgCols);
            for (int i = 0; i < msgAlters.size(); i++) {
                try {
                    db.execSQL(msgAlters.get(i));
                } catch (Throwable err) {
                    logErrorQuietly("ensureMsgColumns", err);
                }
            }
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            ensureTablesCreated(db);
            ensureIndexesCreated(db);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            ensureTablesCreated(db);
            ensureAllColumnsPresent(db);
            try {
                db.execSQL("UPDATE fake_threads SET real_dialog_id = real_user_id WHERE real_dialog_id = 0 AND real_user_id > 0");
            } catch (Throwable err) {
                logErrorQuietly("onUpgrade backfill", err);
            }
            try {
                db.execSQL("DROP INDEX IF EXISTS idx_fake_threads_acc_updated");
            } catch (Throwable err) {
                logErrorQuietly("onUpgrade dropIndex", err);
            }
            ensureIndexesCreated(db);
        }

        @Override
        public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (db == null || db.isReadOnly()) {
                return;
            }
            ensureTablesCreated(db);
            ensureAllColumnsPresent(db);
            ensureIndexesCreated(db);
        }

        @Override
        public void onOpen(SQLiteDatabase db) {
            super.onOpen(db);
            // Schema DDL / PRAGMA table_info / CREATE INDEX run strictly in onCreate/onUpgrade/onDowngrade (CG64).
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
            if (!metaLoadedFromDisk && dbHelper != null) {
                loadMetaLocked(dbHelper);
            }
        }
    }

    private static void loadMetaLocked(DbHelper helper) {
        if (helper == null) return;
        Cursor c = null;
        try {
            SQLiteDatabase db = helper.getReadableDatabase();
            c = db.rawQuery("SELECT key, value FROM fake_meta", null);
            while (c != null && c.moveToNext()) {
                String k = c.getString(0);
                String v = c.getString(1);
                if (META_STEALTH_MODE.equals(k)) {
                    stealthModeEnabled = !"0".equals(v) && !"false".equalsIgnoreCase(v);
                } else if (META_PLAY_SOUNDS.equals(k)) {
                    soundsEnabled = !"0".equals(v) && !"false".equalsIgnoreCase(v);
                } else if (META_DIRECTOR_MENU_ITEM.equals(k)) {
                    directorMenuItemEnabled = !"0".equals(v) && !"false".equalsIgnoreCase(v);
                }
            }
            metaLoadedFromDisk = true;
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
    }

    private static void saveMetaLocked(DbHelper helper, String key, String value) {
        if (helper == null || key == null) return;
        try {
            SQLiteDatabase db = helper.getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("key", key);
            cv.put("value", value == null ? "" : value);
            db.insertWithOnConflict("fake_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable ignored) {}
    }

    public static boolean isStealthModeEnabled(Context ctx) {
        if (!metaLoadedFromDisk && ctx != null) {
            init(ctx);
        }
        return stealthModeEnabled;
    }

    public static void setStealthModeEnabled(Context ctx, boolean enabled) {
        stealthModeEnabled = enabled;
        DbHelper helper = requireHelper(ctx);
        if (helper != null) {
            synchronized (DB_LOCK) {
                saveMetaLocked(helper, META_STEALTH_MODE, enabled ? "1" : "0");
            }
        }
    }

    public static boolean isSoundsEnabled(Context ctx) {
        if (!metaLoadedFromDisk && ctx != null) {
            init(ctx);
        }
        return soundsEnabled;
    }

    public static void setSoundsEnabled(Context ctx, boolean enabled) {
        soundsEnabled = enabled;
        DbHelper helper = requireHelper(ctx);
        if (helper != null) {
            synchronized (DB_LOCK) {
                saveMetaLocked(helper, META_PLAY_SOUNDS, enabled ? "1" : "0");
            }
        }
    }

    public static boolean isDirectorMenuItemEnabled(Context ctx) {
        if (!metaLoadedFromDisk && ctx != null) {
            init(ctx);
        }
        return directorMenuItemEnabled;
    }

    public static void setDirectorMenuItemEnabled(Context ctx, boolean enabled) {
        directorMenuItemEnabled = enabled;
        DbHelper helper = requireHelper(ctx);
        if (helper != null) {
            synchronized (DB_LOCK) {
                saveMetaLocked(helper, META_DIRECTOR_MENU_ITEM, enabled ? "1" : "0");
            }
        }
    }

    /** Pure-JVM test helper: resets in-memory studio preference defaults. */
    public static void resetPrefsForTest() {
        metaLoadedFromDisk = false;
        stealthModeEnabled = true;
        soundsEnabled = true;
        directorMenuItemEnabled = true;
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

    public static String normalizeBadgeType(String raw) {
        if (raw == null) return BADGE_NONE;
        String t = raw.trim().toLowerCase(Locale.US);
        return SUPPORTED_BADGE_TYPES.contains(t) ? t : BADGE_NONE;
    }

    public static String normalizePeerType(String raw) {
        if (raw == null) return PEER_TYPE_USER;
        String t = raw.trim().toLowerCase(Locale.US);
        if (PEER_TYPE_GROUP.equals(t)) return PEER_TYPE_GROUP;
        if (PEER_TYPE_CHANNEL.equals(t)) return PEER_TYPE_CHANNEL;
        return PEER_TYPE_USER;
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
            case KIND_UNREAD_DIVIDER:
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
        if (KIND_UNREAD_DIVIDER.equals(kind)) {
            return (m.text != null && !m.text.trim().isEmpty()) ? m.text.trim() : "Непрочитанные сообщения";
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
            String alt = m.stickerAlt == null ? "" : m.stickerAlt.trim();
            if (!alt.isEmpty()) {
                return alt + " Стикер";
            }
            return body.isEmpty() ? "Стикер" : (body + " Стикер");
        }
        if (MEDIA_GIF.equals(m.mediaType)) {
            return body.isEmpty() ? "GIF" : ("GIF: " + body);
        }
        if (MEDIA_FILE.equals(m.mediaType)) {
            String fn = m.getFileName();
            if (!fn.isEmpty()) return body.isEmpty() ? fn : (fn + ": " + body);
            return body.isEmpty() ? "Файл" : ("Файл: " + body);
        }
        if (MEDIA_AUDIO.equals(m.mediaType)) {
            String title = m.getAudioTitle();
            String performer = m.getAudioPerformer();
            if (!performer.isEmpty() && !title.isEmpty()) return performer + " — " + title;
            if (!title.isEmpty()) return title;
            return "Музыка (" + formatDurationMmSs(m.mediaDuration) + ")";
        }
        if (MEDIA_LOCATION.equals(m.mediaType)) {
            return body.isEmpty() ? "Геопозиция" : body;
        }
        if (MEDIA_POLL.equals(m.mediaType)) {
            PollData pd = m.getPollData();
            String q = (pd != null && pd.question != null) ? pd.question.trim() : "";
            return q.isEmpty() ? "📊 Опрос" : ("📊 " + q);
        }
        if (MEDIA_CONTACT.equals(m.mediaType)) {
            ContactData cd = m.getContactData();
            String cn = cd != null ? cd.displayName() : "";
            return cn.isEmpty() ? "👤 Контакт" : ("👤 " + cn);
        }
        if (MEDIA_DICE.equals(m.mediaType)) {
            DiceData dd = m.getDiceData();
            String emo = (dd != null && dd.emoticon != null && !dd.emoticon.isEmpty()) ? dd.emoticon : "🎲";
            return dd != null && dd.value > 0 ? (emo + " (" + dd.value + ")") : emo;
        }
        return body.isEmpty() ? "Пустое сообщение" : body;
    }

    /**
     * Clamps GIF dimensions so width and height are always in `[1 .. maxSide]` while preserving aspect ratio
     * (matches Telegram `MessageObject.isNewGifDocument` `w <= 1280 && h <= 1280` requirement).
     */
    public static int[] clampGifDimensions(int width, int height, int maxSide) {
        int limit = Math.max(64, maxSide);
        int w = width > 0 ? width : 320;
        int h = height > 0 ? height : 320;
        if (w > limit || h > limit) {
            double scale = Math.min((double) limit / (double) w, (double) limit / (double) h);
            w = Math.max(1, (int) Math.round(w * scale));
            h = Math.max(1, (int) Math.round(h * scale));
        }
        return new int[]{w, h};
    }

    /**
     * Resolves a canonical Telegram MIME type for Sticker (`image/webp`, `application/x-tgsticker`, `video/webm`)
     * or GIF (`video/mp4`, `image/gif`) messages from explicit MIME or local file path extension.
     */
    public static String normalizeStickerOrGifMime(String mediaType, String rawMime, String localPath) {
        String cleanMime = rawMime == null ? "" : rawMime.trim().toLowerCase(Locale.US);
        if (!cleanMime.isEmpty()) {
            if ("image/webp".equals(cleanMime)
                    || "application/x-tgsticker".equals(cleanMime)
                    || "video/webm".equals(cleanMime)
                    || "video/mp4".equals(cleanMime)
                    || "image/gif".equals(cleanMime)) {
                return cleanMime;
            }
        }
        String lp = localPath == null ? "" : localPath.trim().toLowerCase(Locale.US);
        if (MEDIA_STICKER.equals(mediaType)) {
            if (lp.endsWith(".tgs")) return "application/x-tgsticker";
            if (lp.endsWith(".webm")) return "video/webm";
            return "image/webp";
        }
        if (MEDIA_GIF.equals(mediaType)) {
            if (lp.endsWith(".gif")) return "image/gif";
            return "video/mp4";
        }
        return cleanMime;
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

    public static FakeThread findThreadByRealDialog(Context ctx, int account, long realDialogId) {
        if (realDialogId == 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                c = db.rawQuery("SELECT " + THREAD_SELECT_COLS
                                + " FROM fake_threads WHERE account = ? AND (real_dialog_id = ? OR (real_dialog_id = 0 AND real_user_id = ?)) ORDER BY id ASC LIMIT 1",
                        new String[]{String.valueOf(account), String.valueOf(realDialogId), String.valueOf(realDialogId)});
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

    public static FakeThread createOrGetThreadForDialog(
            Context ctx,
            int account,
            long realDialogId,
            String peerType,
            String fallbackName,
            String fallbackUsername,
            int memberCount,
            boolean verified,
            boolean premium,
            long emojiStatusDocId) {
        if (realDialogId == 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            try {
                FakeThread existing = findThreadByRealDialog(ctx, account, realDialogId);
                if (existing != null) {
                    return existing;
                }
                String normPeer = normalizePeerType(peerType);
                long now = System.currentTimeMillis();
                ContentValues cv = new ContentValues();
                cv.put("account", account);
                cv.put("real_user_id", realDialogId > 0L ? realDialogId : 0L);
                cv.put("real_dialog_id", realDialogId);
                cv.put("peer_type", normPeer);
                cv.put("member_count", Math.max(0, memberCount));
                cv.put("custom_name", nonNull(fallbackName));
                cv.put("custom_username", nonNull(fallbackUsername));
                cv.put("custom_avatar_path", "");
                cv.put("verified", verified ? 1 : 0);
                cv.put("premium", premium ? 1 : 0);
                cv.put("emoji_status_doc_id", emojiStatusDocId);
                cv.put("status_mode", PEER_TYPE_USER.equals(normPeer) ? STATUS_REAL_SYNC : STATUS_ONLINE);
                cv.put("status_custom_text", "");
                cv.put("draft_text", "");
                cv.put("custom_bio", "");
                cv.put("custom_phone", "");
                cv.put("custom_birthday", "");
                cv.put("custom_channel", "");
                cv.put("badge_type", BADGE_NONE);
                cv.put("pinned_msg_id", 0L);
                cv.put("muted", 0);
                cv.put("pinned_in_list", 0);
                cv.put("unread_count", 0);
                cv.put("profile_customized", 0);
                cv.put("updated_at", now);

                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                long id = db.insert("fake_threads", null, cv);
                if (id <= 0L) return null;
                refreshCountCacheLocked(helper, account);
                FakeThread created = getThreadLocked(db, id);
                notifyChanged(account);
                return created;
            } catch (Throwable err) {
                logErrorQuietly("createOrGetThreadForDialog", err);
                return null;
            }
        }
    }

    public static FakeThread createCustomGroupOrChannelThread(
            Context ctx,
            int account,
            String peerType,
            String title,
            String username,
            String avatarPath,
            int memberCount,
            boolean verified,
            String bio) {
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            try {
                String normPeer = normalizePeerType(peerType);
                long now = System.currentTimeMillis();
                ContentValues cv = new ContentValues();
                cv.put("account", account);
                cv.put("real_user_id", 0L);
                cv.put("real_dialog_id", 0L);
                cv.put("peer_type", normPeer);
                cv.put("member_count", Math.max(0, memberCount));
                cv.put("custom_name", nonNull(title).trim().isEmpty()
                        ? (PEER_TYPE_CHANNEL.equals(normPeer) ? "Новый канал" : "Новая группа")
                        : title.trim());
                cv.put("custom_username", normalizeUsername(username));
                cv.put("custom_avatar_path", nonNull(avatarPath));
                cv.put("verified", verified ? 1 : 0);
                cv.put("premium", 0);
                cv.put("emoji_status_doc_id", 0L);
                cv.put("status_mode", STATUS_ONLINE);
                cv.put("status_custom_text", "");
                cv.put("draft_text", "");
                cv.put("custom_bio", nonNull(bio));
                cv.put("custom_phone", "");
                cv.put("custom_birthday", "");
                cv.put("custom_channel", "");
                cv.put("badge_type", BADGE_NONE);
                cv.put("pinned_msg_id", 0L);
                cv.put("muted", 0);
                cv.put("pinned_in_list", 0);
                cv.put("unread_count", 0);
                cv.put("profile_customized", 1);
                cv.put("updated_at", now);

                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                long id = db.insert("fake_threads", null, cv);
                if (id <= 0L) return null;
                refreshCountCacheLocked(helper, account);
                FakeThread created = getThreadLocked(db, id);
                notifyChanged(account);
                return created;
            } catch (Throwable err) {
                logErrorQuietly("createCustomGroupOrChannelThread", err);
                return null;
            }
        }
    }

    public static FakeThread findThreadByRealUser(Context ctx, int account, long realUserId) {
        if (realUserId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                if (db == null) return null;
                c = db.rawQuery("SELECT " + THREAD_SELECT_COLS
                                + " FROM fake_threads WHERE account = ? AND real_user_id = ? ORDER BY id ASC LIMIT 1",
                        new String[]{String.valueOf(account), String.valueOf(realUserId)});
                if (c != null && c.moveToFirst()) {
                    return readThreadRow(c);
                }
            } catch (Throwable err) {
                logErrorQuietly("findThreadByRealUser", err);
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
            try {
                FakeThread existing = findThreadByRealUser(ctx, account, realUserId);
                if (existing != null) {
                    return existing;
                }
                long now = System.currentTimeMillis();
                ContentValues cv = new ContentValues();
                cv.put("account", account);
                cv.put("real_user_id", realUserId);
                cv.put("real_dialog_id", realUserId);
                cv.put("peer_type", PEER_TYPE_USER);
                cv.put("member_count", 0);
                cv.put("custom_name", nonNull(fallbackName));
                cv.put("custom_username", nonNull(fallbackUsername));
                cv.put("custom_avatar_path", "");
                cv.put("verified", verified ? 1 : 0);
                cv.put("premium", premium ? 1 : 0);
                cv.put("emoji_status_doc_id", emojiStatusDocId);
                cv.put("status_mode", STATUS_REAL_SYNC);
                cv.put("status_custom_text", "");
                cv.put("draft_text", "");
                cv.put("custom_bio", "");
                cv.put("custom_phone", "");
                cv.put("custom_birthday", "");
                cv.put("custom_channel", "");
                cv.put("badge_type", BADGE_NONE);
                cv.put("pinned_msg_id", 0L);
                cv.put("muted", 0);
                cv.put("pinned_in_list", 0);
                cv.put("unread_count", 0);
                cv.put("profile_customized", 0);
                cv.put("updated_at", now);

                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                long id = db.insert("fake_threads", null, cv);
                if (id <= 0L) return null;
                refreshCountCacheLocked(helper, account);
                FakeThread created = getThreadLocked(db, id);
                notifyChanged(account);
                return created;
            } catch (Throwable err) {
                logErrorQuietly("createOrGetThreadForUser", err);
                return null;
            }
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
        return createCustomThread(
                ctx, account, customName, customUsername, customAvatarPath,
                verified, premium, emojiStatusDocId, statusMode, statusCustomText,
                "", "", "", "", BADGE_NONE);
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
            String statusCustomText,
            String customBio,
            String customPhone,
            String customBirthday,
            String customChannel,
            String badgeType) {
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            try {
                long now = System.currentTimeMillis();
                ContentValues cv = new ContentValues();
                cv.put("account", account);
                cv.put("real_user_id", 0L);
                cv.put("real_dialog_id", 0L);
                cv.put("peer_type", PEER_TYPE_USER);
                cv.put("member_count", 0);
                cv.put("custom_name", nonNull(customName).trim().isEmpty() ? "Собеседник" : customName.trim());
                cv.put("custom_username", normalizeUsername(customUsername));
                cv.put("custom_avatar_path", nonNull(customAvatarPath));
                cv.put("verified", verified ? 1 : 0);
                cv.put("premium", premium ? 1 : 0);
                cv.put("emoji_status_doc_id", emojiStatusDocId);
                cv.put("status_mode", normalizeStatusMode(statusMode));
                cv.put("status_custom_text", nonNull(statusCustomText));
                cv.put("draft_text", "");
                cv.put("custom_bio", nonNull(customBio));
                cv.put("custom_phone", nonNull(customPhone));
                cv.put("custom_birthday", nonNull(customBirthday));
                cv.put("custom_channel", nonNull(customChannel));
                cv.put("badge_type", normalizeBadgeType(badgeType));
                cv.put("pinned_msg_id", 0L);
                cv.put("muted", 0);
                cv.put("pinned_in_list", 0);
                cv.put("unread_count", 0);
                cv.put("profile_customized", 1);
                cv.put("updated_at", now);

                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                long id = db.insert("fake_threads", null, cv);
                if (id <= 0L) return null;
                refreshCountCacheLocked(helper, account);
                FakeThread created = getThreadLocked(db, id);
                notifyChanged(account);
                return created;
            } catch (Throwable err) {
                logErrorQuietly("createCustomThread", err);
                return null;
            }
        }
    }

    public static boolean updateThread(Context ctx, FakeThread thread) {
        if (thread == null || thread.id <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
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
                cv.put("custom_bio", nonNull(thread.customBio));
                cv.put("custom_phone", nonNull(thread.customPhone));
                cv.put("custom_birthday", nonNull(thread.customBirthday));
                cv.put("custom_channel", nonNull(thread.customChannel));
                cv.put("badge_type", normalizeBadgeType(thread.badgeType));
                cv.put("pinned_msg_id", Math.max(0L, thread.pinnedMsgId));
                cv.put("muted", thread.muted ? 1 : 0);
                cv.put("pinned_in_list", thread.pinnedInList ? 1 : 0);
                cv.put("unread_count", Math.max(0, thread.unreadCount));
                cv.put("profile_customized", thread.profileCustomized ? 1 : 0);
                cv.put("peer_type", normalizePeerType(thread.peerType));
                cv.put("member_count", Math.max(0, thread.memberCount));
                cv.put("updated_at", thread.updatedAt > 0L ? thread.updatedAt : System.currentTimeMillis());
                int rows = db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(thread.id)});
                if (rows > 0) {
                    notifyChanged(thread.account);
                    return true;
                }
            } catch (Throwable err) {
                logErrorQuietly("updateThread", err);
            }
            return false;
        }
    }

    public static boolean setThreadPinnedMessage(Context ctx, long threadId, long pinnedMsgId) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
                FakeThread existing = getThreadLocked(db, threadId);
                if (existing == null) return false;
                ContentValues cv = new ContentValues();
                cv.put("pinned_msg_id", Math.max(0L, pinnedMsgId));
                int rows = db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(threadId)});
                if (rows > 0) {
                    notifyChanged(existing.account);
                    return true;
                }
            } catch (Throwable err) {
                logErrorQuietly("setThreadPinnedMessage", err);
            }
            return false;
        }
    }

    public static boolean setThreadMuted(Context ctx, long threadId, boolean muted) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
                FakeThread existing = getThreadLocked(db, threadId);
                if (existing == null) return false;
                ContentValues cv = new ContentValues();
                cv.put("muted", muted ? 1 : 0);
                int rows = db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(threadId)});
                if (rows > 0) {
                    notifyChanged(existing.account);
                    return true;
                }
            } catch (Throwable err) {
                logErrorQuietly("setThreadMuted", err);
            }
            return false;
        }
    }

    public static boolean setThreadPinnedInList(Context ctx, long threadId, boolean pinned) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
                FakeThread existing = getThreadLocked(db, threadId);
                if (existing == null) return false;
                ContentValues cv = new ContentValues();
                cv.put("pinned_in_list", pinned ? 1 : 0);
                int rows = db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(threadId)});
                if (rows > 0) {
                    notifyChanged(existing.account);
                    return true;
                }
            } catch (Throwable err) {
                logErrorQuietly("setThreadPinnedInList", err);
            }
            return false;
        }
    }

    public static boolean updateThreadDraft(Context ctx, long threadId, String draftText) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
                ContentValues cv = new ContentValues();
                cv.put("draft_text", nonNull(draftText));
                return db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(threadId)}) > 0;
            } catch (Throwable err) {
                logErrorQuietly("updateThreadDraft", err);
                return false;
            }
        }
    }

    public static FakeThread getThread(Context ctx, long threadId) {
        if (threadId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getReadableDatabase();
                return getThreadLocked(db, threadId);
            } catch (Throwable err) {
                logErrorQuietly("getThread", err);
                return null;
            }
        }
    }

    private static FakeThread getThreadLocked(SQLiteDatabase db, long threadId) {
        if (db == null) return null;
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT " + THREAD_SELECT_COLS
                            + " FROM fake_threads WHERE id = ? LIMIT 1",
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
                // Single grouped summary query replacing 2N+1 per-thread COUNT + last-message queries (CG64).
                String sql = "SELECT "
                        + "t.id, t.account, t.real_user_id, t.custom_name, t.custom_username, t.custom_avatar_path, "
                        + "t.verified, t.premium, t.emoji_status_doc_id, t.status_mode, t.status_custom_text, t.draft_text, t.updated_at, "
                        + "t.custom_bio, t.custom_phone, t.pinned_msg_id, t.muted, t.pinned_in_list, t.unread_count, t.profile_customized, "
                        + "t.custom_birthday, t.custom_channel, t.badge_type, t.peer_type, t.real_dialog_id, t.member_count, "
                        + "COALESCE(mc.cnt, 0), "
                        + "lm.id, lm.thread_id, lm.is_out, lm.msg_kind, lm.text, lm.entities_json, lm.date_sec, lm.edit_date_sec, "
                        + "lm.read_state, lm.reply_to_msg_id, lm.fwd_from_name, lm.fwd_from_user_id, lm.media_type, lm.media_path, "
                        + "lm.thumb_path, lm.media_w, lm.media_h, lm.media_duration, lm.media_size, lm.waveform_b64, NULL, "
                        + "lm.reactions_json, lm.service_type, lm.service_meta_json, lm.sort_order, "
                        + "lm.sender_user_id, lm.sender_name, lm.views_count "
                        + "FROM fake_threads t "
                        + "LEFT JOIN (SELECT thread_id, COUNT(*) AS cnt FROM fake_messages GROUP BY thread_id) mc "
                        + "  ON mc.thread_id = t.id "
                        + "LEFT JOIN fake_messages lm ON lm.id = ("
                        + "  SELECT m2.id FROM fake_messages m2 "
                        + "  WHERE m2.thread_id = t.id "
                        + "  ORDER BY m2.date_sec DESC, m2.sort_order DESC, m2.id DESC LIMIT 1"
                        + ") "
                        + "WHERE t.account = ? "
                        + "ORDER BY t.pinned_in_list DESC, t.updated_at DESC, t.id DESC";
                c = db.rawQuery(sql, new String[]{String.valueOf(account)});
                while (c != null && c.moveToNext()) {
                    FakeThread t = readThreadRow(c);
                    t.messageCount = Math.max(0, c.getInt(26));
                    if (!c.isNull(27)) {
                        FakeMessage m = readMessageRowAtOffset(c, 27);
                        t.lastMessagePreview = formatMessagePreview(m);
                        t.lastMessageDateSec = m.dateSec;
                        t.lastMessageOut = m.isOut;
                    } else {
                        t.lastMessagePreview = "";
                        t.lastMessageDateSec = (int) (t.updatedAt / 1000L);
                        t.lastMessageOut = false;
                    }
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

    public static boolean updateThreadAvatarPath(Context ctx, long threadId, String avatarPath) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        Context resolvedCtx = resolveContext(ctx);
        String safePath = nonNull(avatarPath);
        if (!safePath.isEmpty() && resolvedCtx != null && !isPathInsideMediaRoot(resolvedCtx, safePath)) {
            return false;
        }
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
                FakeThread t = getThreadLocked(db, threadId);
                if (t == null) return false;
                ContentValues cv = new ContentValues();
                cv.put("custom_avatar_path", safePath);
                cv.put("updated_at", System.currentTimeMillis());
                int rows = db.update("fake_threads", cv, "id = ?", new String[]{String.valueOf(threadId)});
                if (rows > 0) {
                    notifyChanged(t.account);
                    return true;
                }
                return false;
            } catch (Throwable err) {
                logErrorQuietly("updateThreadAvatarPath", err);
                return false;
            }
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
            last = db.rawQuery("SELECT " + MSG_SUMMARY_COLS
                            + " FROM fake_messages WHERE thread_id = ? ORDER BY date_sec DESC, sort_order DESC, id DESC LIMIT 1",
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
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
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
            } catch (Throwable err) {
                logErrorQuietly("deleteThread", err);
                return false;
            }
        }
    }

    /**
     * Atomically inserts a batch of messages (e.g. imported from a real Telegram chat, group, or channel)
     * and remaps original Telegram `replyToMsgId` references via {@code origIdByIndex} when provided.
     */
    public static int insertImportedMessages(
            Context ctx,
            long threadId,
            List<FakeMessage> messages,
            int[] originalTgMsgIds,
            int[] originalTgReplyToIds) {
        if (threadId <= 0L || messages == null || messages.isEmpty()) return 0;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return 0;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return 0;
                FakeThread thread = getThreadLocked(db, threadId);
                if (thread == null) return 0;
                long baseSort = queryNextSortOrderLocked(db, threadId);
                int maxDateBefore = queryMaxDateSecLocked(db, threadId);
                int minInsertedDate = Integer.MAX_VALUE;
                Map<Integer, Long> origToNewId = new HashMap<>();
                long[] insertedIds = new long[messages.size()];
                int insertedCount = 0;
                db.beginTransaction();
                try {
                    for (int i = 0; i < messages.size(); i++) {
                        FakeMessage src = messages.get(i);
                        if (src == null) continue;
                        FakeMessage nm = src.copy();
                        nm.threadId = threadId;
                        nm.replyToMsgId = 0L;
                        int dateSec = nm.dateSec > 0 ? nm.dateSec : (int) (System.currentTimeMillis() / 1000L);
                        if (dateSec < minInsertedDate) minInsertedDate = dateSec;
                        ContentValues cv = messageToContentValues(nm, dateSec, baseSort + i);
                        long rowId = db.insert("fake_messages", null, cv);
                        if (rowId > 0L) {
                            insertedIds[i] = rowId;
                            insertedCount++;
                            if (originalTgMsgIds != null && i < originalTgMsgIds.length && originalTgMsgIds[i] != 0) {
                                origToNewId.put(originalTgMsgIds[i], rowId);
                            }
                        }
                    }
                    if (originalTgReplyToIds != null && !origToNewId.isEmpty()) {
                        for (int i = 0; i < messages.size() && i < originalTgReplyToIds.length; i++) {
                            long rowId = insertedIds[i];
                            int origRep = originalTgReplyToIds[i];
                            if (rowId > 0L && origRep != 0) {
                                Long mapped = origToNewId.get(origRep);
                                if (mapped != null && mapped > 0L) {
                                    ContentValues rcv = new ContentValues();
                                    rcv.put("reply_to_msg_id", mapped);
                                    db.update("fake_messages", rcv, "id = ?", new String[]{String.valueOf(rowId)});
                                }
                            }
                        }
                    }
                    if (insertedCount > 0 && maxDateBefore > 0 && minInsertedDate < maxDateBefore) {
                        resequenceThreadSortOrdersLocked(db, threadId, 0L);
                    }
                    ContentValues tv = new ContentValues();
                    tv.put("updated_at", System.currentTimeMillis());
                    db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(threadId)});
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                if (insertedCount > 0) {
                    notifyChanged(thread.account);
                }
                return insertedCount;
            } catch (Throwable err) {
                logErrorQuietly("insertImportedMessages", err);
                return 0;
            }
        }
    }

    public static FakeMessage insertMessage(Context ctx, FakeMessage msg) {
        if (msg == null || msg.threadId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                FakeThread thread = getThreadLocked(db, msg.threadId);
                if (thread == null) return null;

                long sortOrder = msg.sortOrder;
                if (sortOrder <= 0L) {
                    sortOrder = queryNextSortOrderLocked(db, msg.threadId);
                }
                int dateSec = msg.dateSec > 0 ? msg.dateSec : (int) (System.currentTimeMillis() / 1000L);
                int maxDateBefore = queryMaxDateSecLocked(db, msg.threadId);

                ContentValues cv = messageToContentValues(msg, dateSec, sortOrder);
                long id = db.insert("fake_messages", null, cv);
                if (id <= 0L) return null;

                if (maxDateBefore > 0 && dateSec < maxDateBefore) {
                    long normalized = resequenceThreadSortOrdersLocked(db, msg.threadId, id);
                    if (normalized > 0L) {
                        sortOrder = normalized;
                    }
                }

                ContentValues tv = new ContentValues();
                tv.put("updated_at", System.currentTimeMillis());
                db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(msg.threadId)});

                FakeMessage inserted = msg.copy();
                inserted.id = id;
                inserted.dateSec = dateSec;
                inserted.sortOrder = sortOrder;
                notifyChanged(thread.account);
                return inserted;
            } catch (Throwable err) {
                logErrorQuietly("insertMessage", err);
                return null;
            }
        }
    }

    public static boolean updateMessage(Context ctx, FakeMessage msg) {
        if (msg == null || msg.id <= 0L || msg.threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
                FakeThread thread = getThreadLocked(db, msg.threadId);
                FakeMessage previous = getMessageLocked(db, msg.id);
                int dateSec = msg.dateSec > 0 ? msg.dateSec : (int) (System.currentTimeMillis() / 1000L);
                long sortOrder = msg.sortOrder > 0L ? msg.sortOrder : msg.id;
                ContentValues cv = messageToContentValues(msg, dateSec, sortOrder);
                int rows = db.update("fake_messages", cv, "id = ?", new String[]{String.valueOf(msg.id)});
                if (rows > 0) {
                    if (previous != null && previous.dateSec != dateSec) {
                        long normalized = resequenceThreadSortOrdersLocked(db, msg.threadId, msg.id);
                        if (normalized > 0L) {
                            msg.sortOrder = normalized;
                        }
                    }
                    if (thread != null) {
                        ContentValues tv = new ContentValues();
                        tv.put("updated_at", System.currentTimeMillis());
                        db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(msg.threadId)});
                        notifyChanged(thread.account);
                    }
                }
                return rows > 0;
            } catch (Throwable err) {
                logErrorQuietly("updateMessage", err);
                return false;
            }
        }
    }

    public static boolean deleteMessage(Context ctx, long messageId) {
        if (messageId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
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
                        if (thread.pinnedMsgId == messageId) {
                            ContentValues pcv = new ContentValues();
                            pcv.put("pinned_msg_id", 0L);
                            db.update("fake_threads", pcv, "id = ?", new String[]{String.valueOf(thread.id)});
                        }
                        notifyChanged(thread.account);
                    }
                    return true;
                }
            } catch (Throwable err) {
                logErrorQuietly("deleteMessage", err);
            }
            return false;
        }
    }

    /**
     * Atomically deletes multiple selected messages in a thread, cleans unreferenced local media files,
     * clears pinned_msg_id if any deleted message was pinned, and notifies listeners once.
     */
    public static int deleteMessagesBulk(Context ctx, long threadId, Collection<Long> messageIds) {
        if (threadId <= 0L || messageIds == null || messageIds.isEmpty()) return 0;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return 0;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return 0;
                FakeThread thread = getThreadLocked(db, threadId);
                List<String> mediaToClean = new ArrayList<>();
                boolean unpin = false;
                int deleted = 0;
                db.beginTransaction();
                try {
                    for (Long idObj : messageIds) {
                        if (idObj == null || idObj <= 0L) continue;
                        long mid = idObj;
                        FakeMessage existing = getMessageLocked(db, mid);
                        if (existing == null || existing.threadId != threadId) continue;
                        int rows = db.delete("fake_messages", "id = ? AND thread_id = ?",
                                new String[]{String.valueOf(mid), String.valueOf(threadId)});
                        if (rows > 0) {
                            deleted += rows;
                            if (!existing.mediaPath.isEmpty()) mediaToClean.add(existing.mediaPath);
                            if (!existing.thumbPath.isEmpty()) mediaToClean.add(existing.thumbPath);
                            if (thread != null && thread.pinnedMsgId == mid) unpin = true;
                        }
                    }
                    if (unpin) {
                        ContentValues pcv = new ContentValues();
                        pcv.put("pinned_msg_id", 0L);
                        db.update("fake_threads", pcv, "id = ?", new String[]{String.valueOf(threadId)});
                    }
                    if (deleted > 0) {
                        ContentValues tv = new ContentValues();
                        tv.put("updated_at", System.currentTimeMillis());
                        db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(threadId)});
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                if (deleted > 0) {
                    if (resolvedCtx != null) {
                        for (int i = 0; i < mediaToClean.size(); i++) {
                            deleteFileIfUnreferencedLocked(db, resolvedCtx, mediaToClean.get(i));
                        }
                    }
                    if (thread != null) {
                        notifyChanged(thread.account);
                    }
                }
                return deleted;
            } catch (Throwable err) {
                logErrorQuietly("deleteMessagesBulk", err);
                return 0;
            }
        }
    }

    /**
     * Atomically flips `is_out` (Я <-> Собеседник) for all selected messages in a thread.
     */
    public static int switchSideBulk(Context ctx, long threadId, Collection<Long> messageIds) {
        if (threadId <= 0L || messageIds == null || messageIds.isEmpty()) return 0;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return 0;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return 0;
                FakeThread thread = getThreadLocked(db, threadId);
                int flipped = 0;
                db.beginTransaction();
                try {
                    for (Long idObj : messageIds) {
                        if (idObj == null || idObj <= 0L) continue;
                        long mid = idObj;
                        FakeMessage existing = getMessageLocked(db, mid);
                        if (existing == null || existing.threadId != threadId) continue;
                        if (KIND_UNREAD_DIVIDER.equals(normalizeMsgKind(existing.msgKind))) continue;
                        ContentValues cv = new ContentValues();
                        cv.put("is_out", existing.isOut ? 0 : 1);
                        int rows = db.update("fake_messages", cv, "id = ? AND thread_id = ?",
                                new String[]{String.valueOf(mid), String.valueOf(threadId)});
                        flipped += rows;
                    }
                    if (flipped > 0) {
                        ContentValues tv = new ContentValues();
                        tv.put("updated_at", System.currentTimeMillis());
                        db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(threadId)});
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
                if (flipped > 0 && thread != null) {
                    notifyChanged(thread.account);
                }
                return flipped;
            } catch (Throwable err) {
                logErrorQuietly("switchSideBulk", err);
                return 0;
            }
        }
    }

    /**
     * Copies selected messages (including isolated media files) into another FakeChat thread,
     * optionally preserving/stamping a "Переслано от" forward header.
     */
    public static int forwardMessagesToThread(
            Context ctx,
            long targetThreadId,
            List<FakeMessage> messages,
            boolean asOut,
            String forwardFromLabel,
            long forwardFromUserId,
            boolean includeForwardHeader) {
        if (targetThreadId <= 0L || messages == null || messages.isEmpty()) return 0;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return 0;
        Context resolvedCtx = resolveContext(ctx);
        // Copy media outside DB_LOCK to prevent blocking UI thread callers during disk I/O.
        List<FakeMessage> prepared = new ArrayList<>(messages.size());
        List<String> copiedFiles = new ArrayList<>();
        int nowSec = (int) (System.currentTimeMillis() / 1000L);
        for (int i = 0; i < messages.size(); i++) {
            FakeMessage src = messages.get(i);
            if (src == null) continue;
            FakeMessage nm = src.copy();
            nm.id = 0L;
            nm.threadId = targetThreadId;
            nm.isOut = asOut;
            nm.replyToMsgId = 0L;
            nm.dateSec = nowSec;
            nm.readState = READ_READ;
            if (includeForwardHeader) {
                if (TextUtilsCompat.isEmpty(nm.fwdFromName) && nm.fwdFromUserId == 0L) {
                    nm.fwdFromName = nonNull(forwardFromLabel).trim();
                    nm.fwdFromUserId = forwardFromUserId;
                }
            } else {
                nm.fwdFromName = "";
                nm.fwdFromUserId = 0L;
            }
            nm.mediaPath = "";
            nm.thumbPath = "";
            if (resolvedCtx != null && !src.mediaPath.isEmpty() && isPathInsideMediaRoot(resolvedCtx, src.mediaPath)) {
                File mf = new File(src.mediaPath);
                if (mf.isFile()) {
                    nm.mediaPath = copyFileToThreadMedia(resolvedCtx, targetThreadId, mf, "fwd_m");
                    if (!nm.mediaPath.isEmpty()) copiedFiles.add(nm.mediaPath);
                }
            }
            if (resolvedCtx != null && !src.thumbPath.isEmpty()) {
                if (src.thumbPath.equals(src.mediaPath)) {
                    nm.thumbPath = nm.mediaPath;
                } else if (isPathInsideMediaRoot(resolvedCtx, src.thumbPath)) {
                    File tf = new File(src.thumbPath);
                    if (tf.isFile()) {
                        nm.thumbPath = copyFileToThreadMedia(resolvedCtx, targetThreadId, tf, "fwd_t");
                        if (!nm.thumbPath.isEmpty()) copiedFiles.add(nm.thumbPath);
                    }
                }
            }
            prepared.add(nm);
        }
        if (prepared.isEmpty()) return 0;

        boolean committed = false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return 0;
                FakeThread target = getThreadLocked(db, targetThreadId);
                if (target == null) return 0;
                long baseSort = queryNextSortOrderLocked(db, targetThreadId);
                int inserted = 0;
                db.beginTransaction();
                try {
                    for (int i = 0; i < prepared.size(); i++) {
                        ContentValues cv = messageToContentValues(prepared.get(i), nowSec, baseSort + i);
                        if (db.insert("fake_messages", null, cv) > 0L) {
                            inserted++;
                        }
                    }
                    if (inserted > 0) {
                        ContentValues tv = new ContentValues();
                        tv.put("updated_at", System.currentTimeMillis());
                        db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(targetThreadId)});
                    }
                    db.setTransactionSuccessful();
                    committed = inserted > 0;
                } finally {
                    db.endTransaction();
                }
                if (inserted > 0) {
                    notifyChanged(target.account);
                }
                return inserted;
            } catch (Throwable err) {
                logErrorQuietly("forwardMessagesToThread", err);
                return 0;
            } finally {
                if (!committed) {
                    for (String p : copiedFiles) {
                        deleteLocalFileIfInsideRoot(resolvedCtx, p);
                    }
                }
            }
        }
    }

    private static final class TextUtilsCompat {
        static boolean isEmpty(String s) {
            return s == null || s.trim().isEmpty();
        }
    }

    public static FakeMessage duplicateMessage(Context ctx, long messageId) {
        if (messageId <= 0L) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        Context resolvedCtx = resolveContext(ctx);
        FakeMessage src;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                src = getMessageLocked(db, messageId);
                if (src == null) return null;
            } catch (Throwable err) {
                logErrorQuietly("duplicateMessage.read", err);
                return null;
            }
        }
        // Copy media outside DB_LOCK with strict containment check.
        FakeMessage copy = src.copy();
        copy.id = 0L;
        copy.mediaPath = "";
        copy.thumbPath = "";
        List<String> copiedFiles = new ArrayList<>(2);
        if (resolvedCtx != null && !src.mediaPath.isEmpty() && isPathInsideMediaRoot(resolvedCtx, src.mediaPath)) {
            File mf = new File(src.mediaPath);
            if (mf.isFile()) {
                copy.mediaPath = copyFileToThreadMedia(resolvedCtx, src.threadId, mf, "m");
                if (!copy.mediaPath.isEmpty()) copiedFiles.add(copy.mediaPath);
            }
        }
        if (resolvedCtx != null && !src.thumbPath.isEmpty()) {
            if (src.thumbPath.equals(src.mediaPath)) {
                copy.thumbPath = copy.mediaPath;
            } else if (isPathInsideMediaRoot(resolvedCtx, src.thumbPath)) {
                File tf = new File(src.thumbPath);
                if (tf.isFile()) {
                    copy.thumbPath = copyFileToThreadMedia(resolvedCtx, src.threadId, tf, "t");
                    if (!copy.thumbPath.isEmpty()) copiedFiles.add(copy.thumbPath);
                }
            }
        }
        boolean committed = false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                FakeThread thread = getThreadLocked(db, src.threadId);
                if (thread == null) return null;
                long sortOrder = queryNextSortOrderLocked(db, src.threadId);
                int dateSec = copy.dateSec > 0 ? copy.dateSec : (int) (System.currentTimeMillis() / 1000L);
                int maxDateBefore = queryMaxDateSecLocked(db, src.threadId);
                ContentValues cv = messageToContentValues(copy, dateSec, sortOrder);
                long newId = db.insert("fake_messages", null, cv);
                if (newId <= 0L) return null;

                if (maxDateBefore > 0 && dateSec < maxDateBefore) {
                    long normalized = resequenceThreadSortOrdersLocked(db, src.threadId, newId);
                    if (normalized > 0L) {
                        sortOrder = normalized;
                    }
                }

                ContentValues tv = new ContentValues();
                tv.put("updated_at", System.currentTimeMillis());
                db.update("fake_threads", tv, "id = ?", new String[]{String.valueOf(src.threadId)});

                copy.id = newId;
                copy.dateSec = dateSec;
                copy.sortOrder = sortOrder;
                committed = true;
                notifyChanged(thread.account);
                return copy;
            } catch (Throwable err) {
                logErrorQuietly("duplicateMessage", err);
                return null;
            } finally {
                if (!committed) {
                    for (String p : copiedFiles) {
                        deleteLocalFileIfInsideRoot(resolvedCtx, p);
                    }
                }
            }
        }
    }

    public static boolean clearMessages(Context ctx, long threadId) {
        if (threadId <= 0L) return false;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return false;
        Context resolvedCtx = resolveContext(ctx);
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return false;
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
                ContentValues resetPin = new ContentValues();
                resetPin.put("pinned_msg_id", 0L);
                db.update("fake_threads", resetPin, "id = ?", new String[]{String.valueOf(threadId)});
                if (resolvedCtx != null) {
                    for (String p : paths) {
                        if (!p.equals(thread.customAvatarPath)) {
                            deleteFileIfUnreferencedLocked(db, resolvedCtx, p);
                        }
                    }
                }
                notifyChanged(thread.account);
                return true;
            } catch (Throwable err) {
                logErrorQuietly("clearMessages", err);
                return false;
            }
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
                if (db == null) return out;
                c = db.rawQuery("SELECT " + MSG_SELECT_COLS
                                + " FROM fake_messages WHERE thread_id = ? ORDER BY date_sec ASC, sort_order ASC, id ASC",
                        new String[]{String.valueOf(threadId)});
                while (c != null && c.moveToNext()) {
                    out.add(readMessageRow(c));
                }
            } catch (Throwable err) {
                logErrorQuietly("listMessages", err);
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
        FakeThread src;
        List<FakeMessage> srcMessages;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                src = getThreadLocked(db, sourceThreadId);
                if (src == null) return null;
                srcMessages = listMessages(ctx, sourceThreadId);
            } catch (Throwable err) {
                logErrorQuietly("duplicateThread.read", err);
                return null;
            }
        }

        // Stage media copies outside DB_LOCK into t_0 with strict media-root containment.
        List<String> stagedFiles = new ArrayList<>();
        String stagedAvatar = "";
        if (resolvedCtx != null && !src.customAvatarPath.isEmpty()
                && isPathInsideMediaRoot(resolvedCtx, src.customAvatarPath)) {
            File srcAv = new File(src.customAvatarPath);
            if (srcAv.isFile()) {
                stagedAvatar = copyFileToThreadMedia(resolvedCtx, 0L, srcAv, "dup_avatar");
                if (!stagedAvatar.isEmpty()) stagedFiles.add(stagedAvatar);
            }
        }
        List<FakeMessage> prepared = new ArrayList<>(srcMessages.size());
        for (int i = 0; i < srcMessages.size(); i++) {
            FakeMessage sm = srcMessages.get(i);
            if (sm == null) continue;
            FakeMessage nm = sm.copy();
            nm.mediaPath = "";
            nm.thumbPath = "";
            if (resolvedCtx != null && !sm.mediaPath.isEmpty() && isPathInsideMediaRoot(resolvedCtx, sm.mediaPath)) {
                File mf = new File(sm.mediaPath);
                if (mf.isFile()) {
                    nm.mediaPath = copyFileToThreadMedia(resolvedCtx, 0L, mf, "dup_m");
                    if (!nm.mediaPath.isEmpty()) stagedFiles.add(nm.mediaPath);
                }
            }
            if (resolvedCtx != null && !sm.thumbPath.isEmpty()) {
                if (sm.thumbPath.equals(sm.mediaPath)) {
                    nm.thumbPath = nm.mediaPath;
                } else if (isPathInsideMediaRoot(resolvedCtx, sm.thumbPath)) {
                    File tf = new File(sm.thumbPath);
                    if (tf.isFile()) {
                        nm.thumbPath = copyFileToThreadMedia(resolvedCtx, 0L, tf, "dup_t");
                        if (!nm.thumbPath.isEmpty()) stagedFiles.add(nm.thumbPath);
                    }
                }
            }
            prepared.add(nm);
        }

        List<String> finalFiles = new ArrayList<>();
        boolean committed = false;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                long now = System.currentTimeMillis();
                long newThreadId;
                db.beginTransaction();
                try {
                    ContentValues tcv = new ContentValues();
                    tcv.put("account", src.account);
                    tcv.put("real_user_id", 0L);
                    tcv.put("real_dialog_id", 0L);
                    tcv.put("peer_type", normalizePeerType(src.peerType));
                    tcv.put("member_count", Math.max(0, src.memberCount));
                    tcv.put("custom_name", src.displayName() + " (копия)");
                    tcv.put("custom_username", nonNull(src.customUsername));
                    tcv.put("custom_avatar_path", "");
                    tcv.put("verified", src.verified ? 1 : 0);
                    tcv.put("premium", src.premium ? 1 : 0);
                    tcv.put("emoji_status_doc_id", src.emojiStatusDocId);
                    tcv.put("status_mode", normalizeStatusMode(src.statusMode));
                    tcv.put("status_custom_text", nonNull(src.statusCustomText));
                    tcv.put("draft_text", nonNull(src.draftText));
                    tcv.put("custom_bio", nonNull(src.customBio));
                    tcv.put("custom_phone", nonNull(src.customPhone));
                    tcv.put("custom_birthday", nonNull(src.customBirthday));
                    tcv.put("custom_channel", nonNull(src.customChannel));
                    tcv.put("badge_type", normalizeBadgeType(src.badgeType));
                    tcv.put("pinned_msg_id", 0L);
                    tcv.put("muted", src.muted ? 1 : 0);
                    tcv.put("pinned_in_list", 0);
                    tcv.put("unread_count", src.unreadCount);
                    tcv.put("profile_customized", 1);
                    tcv.put("updated_at", now);

                    newThreadId = db.insert("fake_threads", null, tcv);
                    if (newThreadId <= 0L) return null;

                    File targetDir = resolvedCtx != null ? getThreadMediaDir(resolvedCtx, newThreadId) : null;
                    if (targetDir != null && !stagedAvatar.isEmpty()) {
                        String movedAv = moveStagedMediaIntoThreadDir(stagedAvatar, targetDir);
                        if (!movedAv.isEmpty()) {
                            finalFiles.add(movedAv);
                            ContentValues avCv = new ContentValues();
                            avCv.put("custom_avatar_path", movedAv);
                            db.update("fake_threads", avCv, "id = ?", new String[]{String.valueOf(newThreadId)});
                        }
                    }

                    Map<Long, Long> idRemap = new HashMap<>();
                    List<FakeMessage> insertedList = new ArrayList<>(prepared.size());
                    for (int i = 0; i < prepared.size(); i++) {
                        FakeMessage sm = prepared.get(i);
                        long origId = sm.id;
                        long origReplyTo = sm.replyToMsgId;
                        FakeMessage nm = sm.copy();
                        nm.id = 0L;
                        nm.threadId = newThreadId;
                        nm.replyToMsgId = 0L;
                        if (targetDir != null && !nm.mediaPath.isEmpty()) {
                            String movedM = moveStagedMediaIntoThreadDir(nm.mediaPath, targetDir);
                            if (sm.thumbPath.equals(sm.mediaPath)) {
                                nm.thumbPath = movedM;
                            }
                            nm.mediaPath = movedM;
                            if (!movedM.isEmpty()) finalFiles.add(movedM);
                        }
                        if (targetDir != null && !nm.thumbPath.isEmpty() && !sm.thumbPath.equals(sm.mediaPath)) {
                            nm.thumbPath = moveStagedMediaIntoThreadDir(nm.thumbPath, targetDir);
                            if (!nm.thumbPath.isEmpty()) finalFiles.add(nm.thumbPath);
                        }
                        ContentValues mcv = messageToContentValues(nm, nm.dateSec, i + 1L);
                        long newId = db.insert("fake_messages", null, mcv);
                        if (newId > 0L) {
                            if (origId > 0L) idRemap.put(origId, newId);
                            nm.id = newId;
                            nm.replyToMsgId = origReplyTo;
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
                    if (src.pinnedMsgId > 0L) {
                        Long mappedPin = idRemap.get(src.pinnedMsgId);
                        if (mappedPin != null && mappedPin > 0L) {
                            ContentValues pcv = new ContentValues();
                            pcv.put("pinned_msg_id", mappedPin);
                            db.update("fake_threads", pcv, "id = ?", new String[]{String.valueOf(newThreadId)});
                        }
                    }
                    db.setTransactionSuccessful();
                    committed = true;
                } finally {
                    db.endTransaction();
                }

                refreshCountCacheLocked(helper, src.account);
                FakeThread created = getThreadLocked(db, newThreadId);
                notifyChanged(src.account);
                return created;
            } catch (Throwable err) {
                logErrorQuietly("duplicateThread", err);
                return null;
            } finally {
                if (!committed) {
                    for (String p : stagedFiles) {
                        deleteLocalFileIfInsideRoot(resolvedCtx, p);
                    }
                    for (String p : finalFiles) {
                        deleteLocalFileIfInsideRoot(resolvedCtx, p);
                    }
                }
            }
        }
    }

    private static String moveStagedMediaIntoThreadDir(String stagedPath, File targetDir) {
        if (stagedPath == null || stagedPath.isEmpty() || targetDir == null) return "";
        File src = new File(stagedPath);
        if (!src.isFile()) return "";
        File dest = new File(targetDir, src.getName());
        if (src.renameTo(dest)) {
            return dest.getAbsolutePath();
        }
        return stagedPath;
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

    private static void deleteLocalFileIfInsideRoot(Context ctx, String path) {
        if (ctx == null || path == null || path.isEmpty() || !isPathInsideMediaRoot(ctx, path)) {
            return;
        }
        try {
            File f = new File(path);
            if (f.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {}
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
            c = db.rawQuery("SELECT " + MSG_SELECT_COLS
                            + " FROM fake_messages WHERE id = ? LIMIT 1",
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

    /**
     * Pure-Java chronological ordering comparator: orders messages by (dateSec ASC, sortOrder ASC, id ASC).
     */
    public static void sortMessagesChronologically(List<FakeMessage> messages) {
        if (messages == null || messages.size() <= 1) return;
        Collections.sort(messages, (a, b) -> {
            if (a == b) return 0;
            if (a == null) return 1;
            if (b == null) return -1;
            int cmpDate = Integer.compare(a.dateSec, b.dateSec);
            if (cmpDate != 0) return cmpDate;
            int cmpSort = Long.compare(a.sortOrder, b.sortOrder);
            if (cmpSort != 0) return cmpSort;
            return Long.compare(a.id, b.id);
        });
    }

    /**
     * Sorts messages chronologically and assigns consecutive 1-based sortOrder values (1..N).
     * Returns true if any message's sortOrder changed.
     */
    public static boolean normalizeChronologicalSortOrders(List<FakeMessage> messages) {
        if (messages == null || messages.isEmpty()) return false;
        sortMessagesChronologically(messages);
        boolean changed = false;
        long nextOrder = 1L;
        for (int i = 0; i < messages.size(); i++) {
            FakeMessage m = messages.get(i);
            if (m == null) continue;
            if (m.sortOrder != nextOrder) {
                m.sortOrder = nextOrder;
                changed = true;
            }
            nextOrder++;
        }
        return changed;
    }

    private static int queryMaxDateSecLocked(SQLiteDatabase db, long threadId) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COALESCE(MAX(date_sec), 0) FROM fake_messages WHERE thread_id = ?",
                    new String[]{String.valueOf(threadId)});
            if (c != null && c.moveToFirst()) {
                return Math.max(0, c.getInt(0));
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return 0;
    }

    private static long resequenceThreadSortOrdersLocked(SQLiteDatabase db, long threadId, long targetId) {
        List<long[]> rows = new ArrayList<>();
        Cursor c = null;
        try {
            c = db.rawQuery(
                    "SELECT id, date_sec, sort_order FROM fake_messages WHERE thread_id = ? "
                            + "ORDER BY date_sec ASC, sort_order ASC, id ASC",
                    new String[]{String.valueOf(threadId)});
            while (c != null && c.moveToNext()) {
                rows.add(new long[]{c.getLong(0), c.getInt(1), c.getLong(2)});
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        if (rows.isEmpty()) return 0L;

        long targetOrder = 0L;
        db.beginTransaction();
        try {
            for (int i = 0; i < rows.size(); i++) {
                long[] r = rows.get(i);
                long rowId = r[0];
                long oldOrder = r[2];
                long newOrder = i + 1L;
                if (rowId == targetId) {
                    targetOrder = newOrder;
                }
                if (oldOrder != newOrder) {
                    ContentValues cv = new ContentValues();
                    cv.put("sort_order", newOrder);
                    db.update("fake_messages", cv, "id = ?", new String[]{String.valueOf(rowId)});
                }
            }
            db.setTransactionSuccessful();
        } catch (Throwable err) {
            logErrorQuietly("resequenceThreadSortOrdersLocked", err);
        } finally {
            db.endTransaction();
        }
        return targetOrder;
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
        String persistedMeta = buildPersistedServiceMetaJson(msg);
        cv.put("service_meta_json", persistedMeta);
        cv.put("sort_order", sortOrder);
        cv.put("sender_user_id", Math.max(0L, msg.senderUserId));
        cv.put("sender_name", nonNull(msg.senderName));
        cv.put("views_count", Math.max(0, msg.viewsCount));
        return cv;
    }

    private static String buildPersistedServiceMetaJson(FakeMessage msg) {
        if (msg == null) return "{}";
        Map<String, String> meta = new LinkedHashMap<>(msg.getServiceMeta());
        if (msg.documentId != 0L) meta.put(FakeMessage.META_DOC_ID, String.valueOf(msg.documentId));
        else meta.remove(FakeMessage.META_DOC_ID);
        if (msg.accessHash != 0L) meta.put(FakeMessage.META_DOC_ACCESS_HASH, String.valueOf(msg.accessHash));
        else meta.remove(FakeMessage.META_DOC_ACCESS_HASH);
        if (msg.fileReferenceB64 != null && !msg.fileReferenceB64.isEmpty()) {
            meta.put(FakeMessage.META_DOC_FILE_REF_B64, msg.fileReferenceB64);
        } else {
            meta.remove(FakeMessage.META_DOC_FILE_REF_B64);
        }
        if (msg.dcId != 0) meta.put(FakeMessage.META_DOC_DC_ID, String.valueOf(msg.dcId));
        else meta.remove(FakeMessage.META_DOC_DC_ID);
        if (msg.mimeType != null && !msg.mimeType.isEmpty()) meta.put(FakeMessage.META_DOC_MIME_TYPE, msg.mimeType);
        else meta.remove(FakeMessage.META_DOC_MIME_TYPE);
        if (msg.stickerAlt != null && !msg.stickerAlt.isEmpty()) meta.put(FakeMessage.META_STICKER_ALT, msg.stickerAlt);
        else meta.remove(FakeMessage.META_STICKER_ALT);
        return serializeServiceMeta(meta);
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
        int count = c.getColumnCount();
        if (count > 13) t.customBio = nonNull(c.getString(13));
        if (count > 14) t.customPhone = nonNull(c.getString(14));
        if (count > 15) t.pinnedMsgId = c.getLong(15);
        if (count > 16) t.muted = c.getInt(16) != 0;
        if (count > 17) t.pinnedInList = c.getInt(17) != 0;
        if (count > 18) t.unreadCount = Math.max(0, c.getInt(18));
        if (count > 19) t.profileCustomized = c.getInt(19) != 0;
        if (count > 20) t.customBirthday = nonNull(c.getString(20));
        if (count > 21) t.customChannel = nonNull(c.getString(21));
        if (count > 22) t.badgeType = normalizeBadgeType(c.getString(22));
        if (count > 23) t.peerType = normalizePeerType(c.getString(23));
        if (count > 24) t.realDialogId = c.getLong(24);
        if (t.realDialogId == 0L && t.realUserId > 0L) t.realDialogId = t.realUserId;
        if (count > 25) t.memberCount = Math.max(0, c.getInt(25));
        return t;
    }

    private static FakeMessage readMessageRow(Cursor c) {
        return readMessageRowAtOffset(c, 0);
    }

    private static FakeMessage readMessageRowAtOffset(Cursor c, int off) {
        FakeMessage m = new FakeMessage();
        m.id = c.getLong(off);
        m.threadId = c.getLong(off + 1);
        m.isOut = c.getInt(off + 2) != 0;
        m.msgKind = normalizeMsgKind(c.getString(off + 3));
        m.text = nonNull(c.getString(off + 4));
        m.entitiesJson = nonNull(c.getString(off + 5));
        m.dateSec = c.getInt(off + 6);
        m.editDateSec = c.getInt(off + 7);
        m.readState = clampReadState(c.getInt(off + 8));
        m.replyToMsgId = c.getLong(off + 9);
        m.fwdFromName = nonNull(c.getString(off + 10));
        m.fwdFromUserId = c.getLong(off + 11);
        m.mediaType = nonNull(c.getString(off + 12));
        m.mediaPath = nonNull(c.getString(off + 13));
        m.thumbPath = nonNull(c.getString(off + 14));
        m.mediaW = c.getInt(off + 15);
        m.mediaH = c.getInt(off + 16);
        m.mediaDuration = c.getInt(off + 17);
        m.mediaSize = c.getInt(off + 18);
        m.waveformB64 = nonNull(c.getString(off + 19));
        m.tlDocBlob = c.isNull(off + 20) ? null : c.getBlob(off + 20);
        m.reactionsJson = nonNull(c.getString(off + 21));
        m.serviceType = nonNull(c.getString(off + 22));
        m.serviceMetaJson = nonNull(c.getString(off + 23));
        m.sortOrder = c.getLong(off + 24);
        int mCount = c.getColumnCount() - off;
        if (mCount > 25) m.senderUserId = c.getLong(off + 25);
        if (mCount > 26) m.senderName = nonNull(c.getString(off + 26));
        if (mCount > 27) m.viewsCount = Math.max(0, c.getInt(off + 27));
        m.hydrateDocumentMetaFromServiceMeta();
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

    private static void logErrorQuietly(String where, Throwable err) {
        try {
            android.util.Log.e("ColgramFakeChatStore", where, err);
        } catch (Throwable ignored) {}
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

    public static String serializePollData(PollData data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"id\":").append(data.id);
        sb.append(",\"q\":"); appendJsonString(sb, data.question == null ? "" : data.question);
        sb.append(",\"cl\":").append(data.closed ? 1 : 0);
        sb.append(",\"pv\":").append(data.publicVoters ? 1 : 0);
        sb.append(",\"mc\":").append(data.multipleChoice ? 1 : 0);
        sb.append(",\"qz\":").append(data.quiz ? 1 : 0);
        sb.append(",\"tv\":").append(Math.max(0, data.totalVoters));
        if (data.solution != null && !data.solution.isEmpty()) {
            sb.append(",\"sol\":"); appendJsonString(sb, data.solution);
        }
        sb.append(",\"opts\":[");
        List<PollOptionData> opts = data.options == null ? Collections.emptyList() : data.options;
        for (int i = 0; i < opts.size(); i++) {
            PollOptionData o = opts.get(i);
            if (o == null) continue;
            if (i > 0) sb.append(',');
            sb.append("{\"t\":"); appendJsonString(sb, o.text == null ? "" : o.text);
            sb.append(",\"b\":"); appendJsonString(sb, o.optionB64 == null ? "" : o.optionB64);
            sb.append(",\"v\":").append(Math.max(0, o.voters));
            if (o.chosen) sb.append(",\"ch\":1");
            if (o.correct) sb.append(",\"ok\":1");
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static PollData deserializePollData(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            Object parsed = JsonParser.parse(json);
            if (!(parsed instanceof Map<?, ?>)) return null;
            Map<String, Object> m = (Map<String, Object>) parsed;
            PollData d = new PollData();
            d.id = asLong(m.get("id"), 0L);
            d.question = asString(m.get("q"));
            d.closed = asBool(m.get("cl"), false);
            d.publicVoters = asBool(m.get("pv"), false);
            d.multipleChoice = asBool(m.get("mc"), false);
            d.quiz = asBool(m.get("qz"), false);
            d.totalVoters = Math.max(0, asInt(m.get("tv"), 0));
            d.solution = asString(m.get("sol"));
            Object optsObj = m.get("opts");
            if (optsObj instanceof List<?>) {
                for (Object item : (List<?>) optsObj) {
                    if (!(item instanceof Map<?, ?>)) continue;
                    Map<String, Object> om = (Map<String, Object>) item;
                    PollOptionData o = new PollOptionData();
                    o.text = asString(om.get("t"));
                    o.optionB64 = asString(om.get("b"));
                    o.voters = Math.max(0, asInt(om.get("v"), 0));
                    o.chosen = asBool(om.get("ch"), false);
                    o.correct = asBool(om.get("ok"), false);
                    d.options.add(o);
                }
            }
            return d;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String serializeContactData(ContactData data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"fn\":"); appendJsonString(sb, data.firstName == null ? "" : data.firstName);
        sb.append(",\"ln\":"); appendJsonString(sb, data.lastName == null ? "" : data.lastName);
        sb.append(",\"ph\":"); appendJsonString(sb, data.phoneNumber == null ? "" : data.phoneNumber);
        if (data.vcard != null && !data.vcard.isEmpty()) {
            sb.append(",\"vc\":"); appendJsonString(sb, data.vcard);
        }
        sb.append(",\"uid\":").append(data.userId).append('}');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static ContactData deserializeContactData(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            Object parsed = JsonParser.parse(json);
            if (!(parsed instanceof Map<?, ?>)) return null;
            Map<String, Object> m = (Map<String, Object>) parsed;
            ContactData d = new ContactData();
            d.firstName = asString(m.get("fn"));
            d.lastName = asString(m.get("ln"));
            d.phoneNumber = asString(m.get("ph"));
            d.vcard = asString(m.get("vc"));
            d.userId = asLong(m.get("uid"), 0L);
            return d;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String serializeDiceData(DiceData data) {
        if (data == null) return "";
        StringBuilder sb = new StringBuilder(48);
        sb.append("{\"e\":"); appendJsonString(sb, data.emoticon == null ? "" : data.emoticon);
        sb.append(",\"v\":").append(Math.max(0, data.value)).append('}');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static DiceData deserializeDiceData(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            Object parsed = JsonParser.parse(json);
            if (!(parsed instanceof Map<?, ?>)) return null;
            Map<String, Object> m = (Map<String, Object>) parsed;
            DiceData d = new DiceData();
            d.emoticon = asString(m.get("e"));
            d.value = Math.max(0, asInt(m.get("v"), 0));
            return d;
        } catch (Throwable ignored) {
            return null;
        }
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

    // -------------------------------------------------------------------------
    // Portable JSON Backup Export & Import (pure-Java, zero org.json!)
    // -------------------------------------------------------------------------

    public static String exportThreadToJson(Context ctx, long threadId) {
        FakeThread t = getThread(ctx, threadId);
        if (t == null) return "";
        List<FakeMessage> msgs = listMessages(ctx, threadId);
        return exportThreadToJson(t, msgs);
    }

    public static String exportThreadToJson(FakeThread thread, List<FakeMessage> messages) {
        if (thread == null) return "";
        List<FakeMessage> list = messages == null ? Collections.emptyList() : messages;
        StringBuilder sb = new StringBuilder(512 + list.size() * 192);
        sb.append("{\"schema\":").append(BACKUP_SCHEMA_VERSION);
        sb.append(",\"thread\":{");
        sb.append("\"realUserId\":").append(thread.realUserId);
        sb.append(",\"realDialogId\":").append(thread.resolveRealDialogId());
        sb.append(",\"peerType\":"); appendJsonString(sb, normalizePeerType(thread.peerType));
        sb.append(",\"memberCount\":").append(Math.max(0, thread.memberCount));
        sb.append(",\"customName\":"); appendJsonString(sb, nonNull(thread.customName));
        sb.append(",\"customUsername\":"); appendJsonString(sb, nonNull(thread.customUsername));
        sb.append(",\"customBio\":"); appendJsonString(sb, nonNull(thread.customBio));
        sb.append(",\"customPhone\":"); appendJsonString(sb, nonNull(thread.customPhone));
        sb.append(",\"customBirthday\":"); appendJsonString(sb, nonNull(thread.customBirthday));
        sb.append(",\"customChannel\":"); appendJsonString(sb, nonNull(thread.customChannel));
        sb.append(",\"badgeType\":"); appendJsonString(sb, normalizeBadgeType(thread.badgeType));
        sb.append(",\"verified\":").append(thread.verified ? "true" : "false");
        sb.append(",\"premium\":").append(thread.premium ? "true" : "false");
        sb.append(",\"emojiStatusDocId\":").append(thread.emojiStatusDocId);
        sb.append(",\"statusMode\":"); appendJsonString(sb, normalizeStatusMode(thread.statusMode));
        sb.append(",\"statusCustomText\":"); appendJsonString(sb, nonNull(thread.statusCustomText));
        sb.append(",\"pinnedMsgId\":").append(thread.pinnedMsgId);
        sb.append(",\"muted\":").append(thread.muted ? "true" : "false");
        sb.append(",\"pinnedInList\":").append(thread.pinnedInList ? "true" : "false");
        sb.append(",\"unreadCount\":").append(Math.max(0, thread.unreadCount));
        sb.append(",\"profileCustomized\":").append(thread.profileCustomized ? "true" : "false");
        sb.append("},\"messages\":[");
        boolean firstMsg = true;
        for (int i = 0; i < list.size(); i++) {
            FakeMessage m = list.get(i);
            if (m == null) continue;
            if (!firstMsg) sb.append(',');
            firstMsg = false;
            sb.append('{');
            sb.append("\"id\":").append(m.id);
            sb.append(",\"isOut\":").append(m.isOut ? "true" : "false");
            sb.append(",\"msgKind\":"); appendJsonString(sb, normalizeMsgKind(m.msgKind));
            sb.append(",\"text\":"); appendJsonString(sb, nonNull(m.text));
            sb.append(",\"entities\":");
            String ej = (m.entitiesJson == null || m.entitiesJson.trim().isEmpty()) ? "[]" : m.entitiesJson.trim();
            sb.append(ej.startsWith("[") ? ej : "[]");
            sb.append(",\"dateSec\":").append(m.dateSec);
            sb.append(",\"editDateSec\":").append(Math.max(0, m.editDateSec));
            sb.append(",\"readState\":").append(clampReadState(m.readState));
            sb.append(",\"replyToMsgId\":").append(Math.max(0L, m.replyToMsgId));
            sb.append(",\"fwdFromName\":"); appendJsonString(sb, nonNull(m.fwdFromName));
            sb.append(",\"fwdFromUserId\":").append(Math.max(0L, m.fwdFromUserId));
            sb.append(",\"mediaType\":"); appendJsonString(sb, nonNull(m.mediaType));
            sb.append(",\"mediaW\":").append(Math.max(0, m.mediaW));
            sb.append(",\"mediaH\":").append(Math.max(0, m.mediaH));
            sb.append(",\"mediaDuration\":").append(Math.max(0, m.mediaDuration));
            sb.append(",\"mediaSize\":").append(Math.max(0, m.mediaSize));
            sb.append(",\"waveformB64\":"); appendJsonString(sb, nonNull(m.waveformB64));
            if (m.tlDocBlob != null && m.tlDocBlob.length > 0) {
                sb.append(",\"tlDocB64\":");
                appendJsonString(sb, ColgramBase64.encodeToString(m.tlDocBlob));
            }
            if (m.documentId != 0L) {
                sb.append(",\"documentId\":").append(m.documentId);
            }
            if (m.accessHash != 0L) {
                sb.append(",\"accessHash\":").append(m.accessHash);
            }
            if (m.fileReferenceB64 != null && !m.fileReferenceB64.isEmpty()) {
                sb.append(",\"fileReferenceB64\":");
                appendJsonString(sb, m.fileReferenceB64);
            }
            if (m.dcId != 0) {
                sb.append(",\"dcId\":").append(m.dcId);
            }
            if (m.mimeType != null && !m.mimeType.isEmpty()) {
                sb.append(",\"mimeType\":");
                appendJsonString(sb, m.mimeType);
            }
            if (m.stickerAlt != null && !m.stickerAlt.isEmpty()) {
                sb.append(",\"stickerAlt\":");
                appendJsonString(sb, m.stickerAlt);
            }
            if (m.mediaPath != null && !m.mediaPath.isEmpty()) {
                sb.append(",\"localMediaPath\":");
                appendJsonString(sb, m.mediaPath);
            }
            sb.append(",\"reactions\":");
            String rj = (m.reactionsJson == null || m.reactionsJson.trim().isEmpty()) ? "[]" : m.reactionsJson.trim();
            sb.append(rj.startsWith("[") ? rj : "[]");
            sb.append(",\"serviceType\":"); appendJsonString(sb, nonNull(m.serviceType));
            sb.append(",\"serviceMeta\":");
            String smj = buildPersistedServiceMetaJson(m).trim();
            sb.append(smj.startsWith("{") ? smj : "{}");
            sb.append(",\"senderUserId\":").append(Math.max(0L, m.senderUserId));
            sb.append(",\"senderName\":"); appendJsonString(sb, nonNull(m.senderName));
            sb.append(",\"viewsCount\":").append(Math.max(0, m.viewsCount));
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static ThreadBackupBundle parseThreadBackupJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            Object parsed = JsonParser.parse(json.trim());
            if (!(parsed instanceof Map<?, ?>)) return null;
            Map<String, Object> root = (Map<String, Object>) parsed;
            Object threadObj = root.get("thread");
            if (!(threadObj instanceof Map<?, ?>)) return null;
            Map<String, Object> tm = (Map<String, Object>) threadObj;

            ThreadBackupBundle bundle = new ThreadBackupBundle();
            int schema = asInt(root.get("schema"), 1);
            if (schema < 1 || schema > BACKUP_SCHEMA_VERSION) {
                return null;
            }
            bundle.schemaVersion = schema;

            FakeThread t = new FakeThread();
            t.realUserId = Math.max(0L, asLong(tm.get("realUserId"), 0L));
            t.realDialogId = asLong(tm.get("realDialogId"), t.realUserId);
            t.peerType = normalizePeerType(asString(tm.get("peerType")));
            t.memberCount = Math.max(0, asInt(tm.get("memberCount"), 0));
            t.customName = asString(tm.get("customName"));
            t.customUsername = normalizeUsername(asString(tm.get("customUsername")));
            t.customBio = asString(tm.get("customBio"));
            t.customPhone = asString(tm.get("customPhone"));
            t.customBirthday = asString(tm.get("customBirthday"));
            t.customChannel = asString(tm.get("customChannel"));
            t.badgeType = normalizeBadgeType(asString(tm.get("badgeType")));
            t.verified = asBool(tm.get("verified"), false);
            t.premium = asBool(tm.get("premium"), false);
            t.emojiStatusDocId = asLong(tm.get("emojiStatusDocId"), 0L);
            t.statusMode = normalizeStatusMode(asString(tm.get("statusMode")));
            t.statusCustomText = asString(tm.get("statusCustomText"));
            t.pinnedMsgId = Math.max(0L, asLong(tm.get("pinnedMsgId"), 0L));
            t.muted = asBool(tm.get("muted"), false);
            t.pinnedInList = asBool(tm.get("pinnedInList"), false);
            t.unreadCount = Math.max(0, asInt(tm.get("unreadCount"), 0));
            t.profileCustomized = asBool(tm.get("profileCustomized"), t.realUserId == 0L);
            bundle.thread = t;

            Object msgsObj = root.get("messages");
            if (msgsObj instanceof List<?>) {
                List<?> arr = (List<?>) msgsObj;
                for (int i = 0; i < arr.size(); i++) {
                    Object item = arr.get(i);
                    if (!(item instanceof Map<?, ?>)) continue;
                    Map<String, Object> mm = (Map<String, Object>) item;
                    FakeMessage m = new FakeMessage();
                    m.id = Math.max(0L, asLong(mm.get("id"), i + 1L));
                    m.isOut = asBool(mm.get("isOut"), true);
                    m.msgKind = normalizeMsgKind(asString(mm.get("msgKind")));
                    m.text = asString(mm.get("text"));
                    m.dateSec = asInt(mm.get("dateSec"), (int) (System.currentTimeMillis() / 1000L));
                    m.editDateSec = Math.max(0, asInt(mm.get("editDateSec"), 0));
                    m.readState = clampReadState(asInt(mm.get("readState"), READ_READ));
                    m.replyToMsgId = Math.max(0L, asLong(mm.get("replyToMsgId"), 0L));
                    m.fwdFromName = asString(mm.get("fwdFromName"));
                    m.fwdFromUserId = Math.max(0L, asLong(mm.get("fwdFromUserId"), 0L));
                    m.mediaType = asString(mm.get("mediaType"));
                    m.mediaW = Math.max(0, asInt(mm.get("mediaW"), 0));
                    m.mediaH = Math.max(0, asInt(mm.get("mediaH"), 0));
                    m.mediaDuration = Math.max(0, asInt(mm.get("mediaDuration"), 0));
                    m.mediaSize = Math.max(0, asInt(mm.get("mediaSize"), 0));
                    m.waveformB64 = asString(mm.get("waveformB64"));
                    String docB64 = asString(mm.get("tlDocB64"));
                    if (!docB64.isEmpty()) {
                        try {
                            m.tlDocBlob = ColgramBase64.decode(docB64);
                        } catch (Throwable ignored) {}
                    }
                    m.documentId = asLong(mm.get("documentId"), 0L);
                    m.accessHash = asLong(mm.get("accessHash"), 0L);
                    m.fileReferenceB64 = asString(mm.get("fileReferenceB64"));
                    m.dcId = asInt(mm.get("dcId"), 0);
                    m.mimeType = asString(mm.get("mimeType"));
                    m.stickerAlt = asString(mm.get("stickerAlt"));
                    String localMedia = asString(mm.get("localMediaPath"));
                    if (!localMedia.isEmpty()) {
                        m.mediaPath = localMedia;
                    }
                    Object entObj = mm.get("entities");
                    if (entObj instanceof List<?>) {
                        List<FakeEntity> parsedEnts = new ArrayList<>();
                        for (Object ei : (List<?>) entObj) {
                            if (!(ei instanceof Map<?, ?>)) continue;
                            Map<String, Object> em = (Map<String, Object>) ei;
                            String et = asString(em.get("t"));
                            if (!SUPPORTED_ENTITY_TYPES.contains(et)) continue;
                            int off = asInt(em.get("o"), -1);
                            int len = asInt(em.get("l"), 0);
                            if (off < 0 || len <= 0) continue;
                            FakeEntity fe = new FakeEntity(et, off, len);
                            fe.url = asString(em.get("u"));
                            fe.language = asString(em.get("lang"));
                            fe.userId = asLong(em.get("uid"), 0L);
                            fe.documentId = asLong(em.get("did"), 0L);
                            fe.collapsed = asBool(em.get("col"), false);
                            parsedEnts.add(fe);
                        }
                        m.setEntities(parsedEnts);
                    }
                    Object reactObj = mm.get("reactions");
                    if (reactObj instanceof List<?>) {
                        List<FakeReaction> parsedReacts = new ArrayList<>();
                        for (Object ri : (List<?>) reactObj) {
                            if (!(ri instanceof Map<?, ?>)) continue;
                            Map<String, Object> rm = (Map<String, Object>) ri;
                            FakeReaction fr = new FakeReaction();
                            fr.emoticon = asString(rm.get("e"));
                            fr.documentId = asLong(rm.get("d"), 0L);
                            if (fr.emoticon.isEmpty() && fr.documentId == 0L) continue;
                            fr.count = Math.max(1, asInt(rm.get("c"), 1));
                            fr.chosen = asBool(rm.get("ch"), true);
                            fr.chosenOrder = asInt(rm.get("o"), 0);
                            parsedReacts.add(fr);
                        }
                        m.setReactions(parsedReacts);
                    }
                    m.serviceType = asString(mm.get("serviceType"));
                    Object metaObj = mm.get("serviceMeta");
                    if (metaObj instanceof Map<?, ?>) {
                        Map<String, String> parsedMeta = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> entry : ((Map<?, ?>) metaObj).entrySet()) {
                            if (entry.getKey() != null) {
                                parsedMeta.put(String.valueOf(entry.getKey()), asString(entry.getValue()));
                            }
                        }
                        m.setServiceMeta(parsedMeta);
                    }
                    m.senderUserId = Math.max(0L, asLong(mm.get("senderUserId"), 0L));
                    m.senderName = asString(mm.get("senderName"));
                    m.viewsCount = Math.max(0, asInt(mm.get("viewsCount"), 0));
                    m.hydrateDocumentMetaFromServiceMeta();
                    if (m.isStickerOrGif() && m.hasDocumentMetadata()) {
                        m.syncDocumentMetaToServiceMeta();
                    }
                    bundle.messages.add(m);
                }
            }
            return bundle;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static FakeThread importThreadFromJson(Context ctx, int account, String json) {
        ThreadBackupBundle bundle = parseThreadBackupJson(json);
        if (bundle == null || bundle.thread == null) return null;
        DbHelper helper = requireHelper(ctx);
        if (helper == null) return null;
        Context resolvedCtx = resolveContext(ctx);
        long now = System.currentTimeMillis();
        int nowSec = (int) (now / 1000L);
        List<FakeMessage> normalized = new ArrayList<>(bundle.messages.size());
        for (FakeMessage sm : bundle.messages) {
            if (sm == null) continue;
            FakeMessage nm = sm.copy();
            if (nm.dateSec <= 0) {
                nm.dateSec = nowSec;
            }
            if (!nm.mediaPath.isEmpty()) {
                if (resolvedCtx == null || !isPathInsideMediaRoot(resolvedCtx, nm.mediaPath)
                        || !new File(nm.mediaPath).isFile()) {
                    nm.mediaPath = "";
                }
            }
            if (!nm.thumbPath.isEmpty()) {
                if (resolvedCtx == null || !isPathInsideMediaRoot(resolvedCtx, nm.thumbPath)
                        || !new File(nm.thumbPath).isFile()) {
                    nm.thumbPath = "";
                }
            }
            normalized.add(nm);
        }
        normalizeChronologicalSortOrders(normalized);
        normalized.sort((a, b) -> {
            int cmp = Integer.compare(a.dateSec, b.dateSec);
            if (cmp != 0) return cmp;
            cmp = Long.compare(a.sortOrder, b.sortOrder);
            if (cmp != 0) return cmp;
            return Long.compare(a.id, b.id);
        });

        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = helper.getWritableDatabase();
                if (db == null) return null;
                FakeThread src = bundle.thread;

                long newThreadId;
                db.beginTransaction();
                try {
                    ContentValues tcv = new ContentValues();
                    tcv.put("account", account);
                    tcv.put("real_user_id", 0L);
                    tcv.put("real_dialog_id", 0L);
                    tcv.put("peer_type", normalizePeerType(src.peerType));
                    tcv.put("member_count", Math.max(0, src.memberCount));
                    tcv.put("custom_name", nonNull(src.customName).trim().isEmpty() ? "Импортированный чат" : src.customName.trim());
                    tcv.put("custom_username", normalizeUsername(src.customUsername));
                    tcv.put("custom_avatar_path", "");
                    tcv.put("verified", src.verified ? 1 : 0);
                    tcv.put("premium", src.premium ? 1 : 0);
                    tcv.put("emoji_status_doc_id", src.emojiStatusDocId);
                    tcv.put("status_mode", normalizeStatusMode(src.statusMode));
                    tcv.put("status_custom_text", nonNull(src.statusCustomText));
                    tcv.put("draft_text", "");
                    tcv.put("custom_bio", nonNull(src.customBio));
                    tcv.put("custom_phone", nonNull(src.customPhone));
                    tcv.put("custom_birthday", nonNull(src.customBirthday));
                    tcv.put("custom_channel", nonNull(src.customChannel));
                    tcv.put("badge_type", normalizeBadgeType(src.badgeType));
                    tcv.put("pinned_msg_id", 0L);
                    tcv.put("muted", src.muted ? 1 : 0);
                    tcv.put("pinned_in_list", src.pinnedInList ? 1 : 0);
                    tcv.put("unread_count", Math.max(0, src.unreadCount));
                    tcv.put("profile_customized", 1);
                    tcv.put("updated_at", now);

                    newThreadId = db.insert("fake_threads", null, tcv);
                    if (newThreadId <= 0L) return null;

                    Map<Long, Long> idRemap = new HashMap<>();
                    Set<Long> duplicateSrcIds = new HashSet<>();
                    List<FakeMessage> insertedList = new ArrayList<>(normalized.size());
                    for (int i = 0; i < normalized.size(); i++) {
                        FakeMessage sm = normalized.get(i);
                        long origId = sm.id;
                        long origReplyTo = sm.replyToMsgId;
                        FakeMessage nm = sm.copy();
                        nm.id = 0L;
                        nm.threadId = newThreadId;
                        nm.replyToMsgId = 0L;
                        ContentValues mcv = messageToContentValues(nm, nm.dateSec, i + 1L);
                        long newId = db.insert("fake_messages", null, mcv);
                        if (newId > 0L) {
                            if (origId > 0L) {
                                if (duplicateSrcIds.contains(origId) || idRemap.containsKey(origId)) {
                                    idRemap.remove(origId);
                                    duplicateSrcIds.add(origId);
                                } else {
                                    idRemap.put(origId, newId);
                                }
                            }
                            nm.id = newId;
                            nm.replyToMsgId = origReplyTo;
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
                    if (src.pinnedMsgId > 0L) {
                        Long mappedPin = idRemap.get(src.pinnedMsgId);
                        if (mappedPin != null && mappedPin > 0L) {
                            ContentValues pcv = new ContentValues();
                            pcv.put("pinned_msg_id", mappedPin);
                            db.update("fake_threads", pcv, "id = ?", new String[]{String.valueOf(newThreadId)});
                        }
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }

                refreshCountCacheLocked(helper, account);
                FakeThread created = getThreadLocked(db, newThreadId);
                notifyChanged(account);
                return created;
            } catch (Throwable err) {
                logErrorQuietly("importThreadFromJson", err);
                return null;
            }
        }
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
                if (pos >= src.length()) throw new IllegalArgumentException("unterminated object");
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
            if (!token.matches("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")) {
                throw new IllegalArgumentException("invalid number token: " + token);
            }
            if (isFloat) {
                return Double.parseDouble(token);
            }
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException nfe) {
                return Double.parseDouble(token);
            }
        }
    }

    // -------------------------------------------------------------------------
    // CG35 Pure-JVM Layout Inset Solver, Selection State Machine & Theme Accent Guard
    // -------------------------------------------------------------------------

    /**
     * Computes the exact bottom translation offset (in pixels) for the floating FakeChat composer bar
     * inside an edge-to-edge (`EdgeToEdgeSupportMode.FULL`) root layout.
     *
     * Invariants:
     * - When the in-app emoji panel is open, returns 0 (emoji container sits at bottom and handles nav inset).
     * - When keyboard is hidden (`imeBottomPx == 0`) and window insets are active, returns ONLY the true
     *   system navigation bar inset (`Math.max(0, navBarBottomPx)`) — NEVER double-applied and NEVER stale.
     * - When keyboard is visible (`imeBottomPx > navBarBottomPx`), returns `imeBottomPx` so the composer
     *   sits directly flush atop the IME.
     */
    public static int computeComposerBottomOffsetPx(
            int imeBottomPx,
            int navBarBottomPx,
            boolean emojiOpen,
            int fallbackKeyboardHeightPx,
            boolean hasWindowInsets,
            int imeThresholdPx) {
        if (emojiOpen) {
            return 0;
        }
        int safeNav = Math.max(0, navBarBottomPx);
        int effectiveIme;
        if (hasWindowInsets) {
            effectiveIme = Math.max(0, imeBottomPx);
        } else {
            int threshold = Math.max(0, imeThresholdPx);
            effectiveIme = fallbackKeyboardHeightPx > threshold ? fallbackKeyboardHeightPx : 0;
        }
        return Math.max(effectiveIme, safeNav);
    }

    /**
     * Detects stock Telegram's legacy green checkbox tint (e.g. #5EC245 / #4FAE4E / #4CAF50)
     * so FakeChat multi-selection circles never render green when the active theme accent is non-green.
     */
    public static boolean isLegacyGreenCheckboxColor(int argb) {
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return g >= 0x60 && (g - r) >= 24 && (g - b) >= 24;
    }

    /**
     * Resolves the FakeChat selection checkmark circle color using the active Telegram theme accent
     * (never legacy green unless the user's active theme accent itself is green).
     */
    public static int resolveSelectionAccentColor(int checkboxColor, int themeAccentColor) {
        boolean cbOpaque = (checkboxColor >>> 24) != 0;
        boolean accentOpaque = (themeAccentColor >>> 24) != 0;
        if (accentOpaque) {
            if (!cbOpaque
                    || (isLegacyGreenCheckboxColor(checkboxColor)
                    && !isLegacyGreenCheckboxColor(themeAccentColor))) {
                return themeAccentColor;
            }
        }
        if (cbOpaque && !isLegacyGreenCheckboxColor(checkboxColor)) {
            return checkboxColor;
        }
        return 0xFF24A1DE;
    }

    /**
     * Formats 1 or more selected FakeChat messages cleanly for clipboard copy,
     * mirroring real Telegram ChatActivity's single- and multi-message copy format.
     */
    public static String formatSelectedMessagesForCopy(
            List<FakeMessage> selected,
            String selfName,
            String peerName,
            boolean isGroup) {
        if (selected == null || selected.isEmpty()) return "";
        if (selected.size() == 1) {
            FakeMessage m = selected.get(0);
            if (m == null) return "";
            String txt = m.text == null ? "" : m.text.trim();
            return txt.isEmpty() ? formatMessagePreview(m) : txt;
        }
        String safeSelf = (selfName == null || selfName.trim().isEmpty()) ? "Я" : selfName.trim();
        String safePeer = (peerName == null || peerName.trim().isEmpty()) ? "Собеседник" : peerName.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < selected.size(); i++) {
            FakeMessage m = selected.get(i);
            if (m == null) continue;
            String body = (m.text == null || m.text.trim().isEmpty())
                    ? formatMessagePreview(m)
                    : m.text.trim();
            if (body.isEmpty()) continue;
            String author;
            if (m.isOut) {
                author = safeSelf;
            } else if (isGroup && m.senderName != null && !m.senderName.trim().isEmpty()) {
                author = m.senderName.trim();
            } else {
                author = safePeer;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(author).append(":\n").append(body);
        }
        return sb.toString();
    }

    /**
     * Pure-JVM multi-selection state machine for FakeChat messages (1:1 real ChatActivity semantics).
     */
    public static final class SelectionState {
        private final LinkedHashSet<Long> selectedIds = new LinkedHashSet<>();

        public boolean isActive() {
            return !selectedIds.isEmpty();
        }

        public int count() {
            return selectedIds.size();
        }

        public boolean isSelected(long messageId) {
            return messageId > 0L && selectedIds.contains(messageId);
        }

        public boolean enterWith(long messageId) {
            selectedIds.clear();
            if (messageId > 0L) {
                selectedIds.add(messageId);
                return true;
            }
            return false;
        }

        public boolean toggle(long messageId) {
            if (messageId <= 0L) return false;
            if (selectedIds.contains(messageId)) {
                selectedIds.remove(messageId);
                return false;
            }
            selectedIds.add(messageId);
            return true;
        }

        public boolean select(long messageId) {
            return messageId > 0L && selectedIds.add(messageId);
        }

        public boolean deselect(long messageId) {
            return messageId > 0L && selectedIds.remove(messageId);
        }

        public void clear() {
            selectedIds.clear();
        }

        public Set<Long> snapshotIds() {
            return Collections.unmodifiableSet(new LinkedHashSet<>(selectedIds));
        }

        public int retainExisting(Collection<Long> existingIds) {
            if (existingIds == null || existingIds.isEmpty()) {
                selectedIds.clear();
                return 0;
            }
            selectedIds.retainAll(existingIds);
            return selectedIds.size();
        }

        public List<FakeMessage> getOrderedSelectedMessages(List<FakeMessage> chronologicalMessages) {
            List<FakeMessage> out = new ArrayList<>();
            if (selectedIds.isEmpty() || chronologicalMessages == null || chronologicalMessages.isEmpty()) {
                return out;
            }
            for (int i = 0; i < chronologicalMessages.size(); i++) {
                FakeMessage m = chronologicalMessages.get(i);
                if (m != null && selectedIds.contains(m.id)) {
                    out.add(m);
                }
            }
            return out;
        }

        public boolean canReplySingle(List<FakeMessage> chronologicalMessages) {
            if (selectedIds.size() != 1) return false;
            List<FakeMessage> list = getOrderedSelectedMessages(chronologicalMessages);
            return list.size() == 1 && KIND_MESSAGE.equals(normalizeMsgKind(list.get(0).msgKind));
        }

        public boolean canEditSingle(List<FakeMessage> chronologicalMessages) {
            return canReplySingle(chronologicalMessages);
        }

        public boolean canSwitchSide(List<FakeMessage> chronologicalMessages) {
            List<FakeMessage> list = getOrderedSelectedMessages(chronologicalMessages);
            for (int i = 0; i < list.size(); i++) {
                if (!KIND_UNREAD_DIVIDER.equals(normalizeMsgKind(list.get(i).msgKind))) {
                    return true;
                }
            }
            return false;
        }

        public boolean canCopy(List<FakeMessage> chronologicalMessages) {
            List<FakeMessage> list = getOrderedSelectedMessages(chronologicalMessages);
            return !list.isEmpty();
        }
    }

    // -------------------------------------------------------------------------
    // CG35 Pure-JVM Left-Swipe-to-Reply Gesture Tracker & VoIP Call Helpers
    // -------------------------------------------------------------------------

    /**
     * Pure-JVM state machine for 1:1 Telegram ChatActivity left-swipe-to-reply.
     *
     * Invariants:
     * - Only left drag (`dx < -touchSlop && |dx| > |dy|`) activates horizontal bubble slide.
     * - Right drag (`dx > +touchSlop && |dx| > |dy|`) immediately cancels tracking so
     *   ActionBarLayout swipe-back works freely without interference.
     * - Vertical drag (`|dy| > touchSlop && |dy| >= |dx|`) immediately yields to RecyclerView scroll.
     * - Active horizontal offset is strictly bounded in `[-maxDragPx .. 0f]` with smooth rubber-band
     *   resistance past `softLimitPx`.
     * - `ACTION_CANCEL` ALWAYS resets offset to `0f` and NEVER triggers reply.
     */
    public static final class SwipeReplyTracker {
        public static final int ACTION_NONE = 0;
        public static final int ACTION_ACTIVATED = 1;
        public static final int ACTION_MOVED = 2;
        public static final int ACTION_CANCELLED = 3;
        public static final int ACTION_TRIGGER_REPLY = 4;
        public static final int ACTION_SNAP_BACK = 5;

        private final float touchSlopPx;
        private final float triggerThresholdPx;
        private final float softLimitPx;
        private final float maxDragPx;

        private boolean tracking;
        private boolean active;
        private boolean hapticFired;
        private int pointerId = -1;
        private long targetMessageId;
        private float downX;
        private float downY;
        private float currentOffsetPx;

        public SwipeReplyTracker(float touchSlopPx, float triggerThresholdPx, float softLimitPx, float maxDragPx) {
            this.touchSlopPx = Math.max(1f, touchSlopPx);
            this.triggerThresholdPx = Math.max(1f, triggerThresholdPx);
            this.softLimitPx = Math.max(this.triggerThresholdPx, softLimitPx);
            this.maxDragPx = Math.max(this.softLimitPx, maxDragPx);
        }

        public boolean onDown(int pointerId, long messageId, float x, float y) {
            reset();
            if (messageId <= 0L) {
                return false;
            }
            this.pointerId = pointerId;
            this.targetMessageId = messageId;
            this.downX = x;
            this.downY = y;
            this.currentOffsetPx = 0f;
            this.tracking = true;
            this.active = false;
            this.hapticFired = false;
            return true;
        }

        public int onMove(int pointerId, float x, float y, boolean listScrollIdle) {
            if (!tracking || pointerId != this.pointerId) {
                return ACTION_NONE;
            }
            float dx = x - downX;
            float dy = y - downY;
            if (!active) {
                if (!listScrollIdle) {
                    reset();
                    return ACTION_CANCELLED;
                }
                float absDx = Math.abs(dx);
                float absDy = Math.abs(dy);
                if (dx > touchSlopPx && absDx > absDy) {
                    reset();
                    return ACTION_CANCELLED;
                }
                if (absDy > touchSlopPx && absDy >= absDx) {
                    reset();
                    return ACTION_CANCELLED;
                }
                if (dx < -touchSlopPx && absDx > absDy) {
                    active = true;
                    currentOffsetPx = computeRubberBandOffsetPx(dx);
                    return ACTION_ACTIVATED;
                }
                return ACTION_NONE;
            }
            currentOffsetPx = computeRubberBandOffsetPx(dx);
            return ACTION_MOVED;
        }

        public float computeRubberBandOffsetPx(float dx) {
            float deadzone = Math.min(touchSlopPx * 0.5f, triggerThresholdPx * 0.2f);
            float rawLeft = Math.max(0f, -dx - deadzone);
            if (rawLeft <= 0f) {
                return 0f;
            }
            float clamped = rawLeft <= softLimitPx
                    ? rawLeft
                    : Math.min(maxDragPx, softLimitPx + (rawLeft - softLimitPx) * 0.25f);
            return -clamped;
        }

        public boolean consumeHapticIfCrossed() {
            if (!active) {
                return false;
            }
            float absOffset = Math.abs(currentOffsetPx);
            if (!hapticFired && absOffset >= triggerThresholdPx) {
                hapticFired = true;
                return true;
            }
            if (hapticFired && absOffset < triggerThresholdPx * 0.85f) {
                hapticFired = false;
            }
            return false;
        }

        public int onUpOrCancel(boolean cancelled) {
            if (!tracking && !active) {
                currentOffsetPx = 0f;
                return ACTION_NONE;
            }
            boolean wasActive = active;
            boolean trigger = !cancelled && wasActive && Math.abs(currentOffsetPx) >= triggerThresholdPx;
            tracking = false;
            active = false;
            hapticFired = false;
            pointerId = -1;
            if (cancelled) {
                currentOffsetPx = 0f;
                targetMessageId = 0L;
                return ACTION_CANCELLED;
            }
            if (!wasActive) {
                currentOffsetPx = 0f;
                targetMessageId = 0L;
                return ACTION_NONE;
            }
            return trigger ? ACTION_TRIGGER_REPLY : ACTION_SNAP_BACK;
        }

        public void reset() {
            tracking = false;
            active = false;
            hapticFired = false;
            pointerId = -1;
            targetMessageId = 0L;
            downX = 0f;
            downY = 0f;
            currentOffsetPx = 0f;
        }

        public void clearOffset() {
            currentOffsetPx = 0f;
        }

        public boolean isTracking() {
            return tracking;
        }

        public boolean isActive() {
            return active;
        }

        public boolean isHapticFired() {
            return hapticFired;
        }

        public int getPointerId() {
            return pointerId;
        }

        public long getTargetMessageId() {
            return targetMessageId;
        }

        public float getCurrentOffsetPx() {
            return currentOffsetPx;
        }
    }

    public static final int VOIP_MODE_OUTGOING = 0;
    public static final int VOIP_MODE_INCOMING = 1;
    public static final int VOIP_MODE_ACTIVE = 2;

    public static final int VOIP_STAGE_RINGING = 0;
    public static final int VOIP_STAGE_CONNECTING = 1;
    public static final int VOIP_STAGE_EXCHANGING_KEYS = 2;
    public static final int VOIP_STAGE_CONNECTED = 3;
    public static final int VOIP_STAGE_INCOMING = 4;

    private static final String[] DEFAULT_VOIP_KEY_EMOJIS = new String[]{
            "\uD83E\uDD8A", "\uD83D\uDE80", "\uD83D\uDC8E", "\u26A1"
    };

    public static String[] defaultVoipKeyEmojis() {
        return Arrays.copyOf(DEFAULT_VOIP_KEY_EMOJIS, DEFAULT_VOIP_KEY_EMOJIS.length);
    }

    /**
     * Parses up to 4 Unicode emoji tokens from user input (whitespace-separated or adjacent),
     * preserving surrogate pairs, variation selectors (FE0F), and ZWJ sequences, and padding
     * any missing slots from the authentic default 4-emoji set.
     */
    public static String[] parseVoipKeyEmojis(String raw) {
        String[] out = defaultVoipKeyEmojis();
        if (raw == null) {
            return out;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return out;
        }
        List<String> tokens = new ArrayList<>(4);
        String[] parts = trimmed.split("\\s+");
        if (parts.length >= 2) {
            for (int i = 0; i < parts.length && tokens.size() < 4; i++) {
                String p = parts[i].trim();
                if (!p.isEmpty()) {
                    tokens.add(p);
                }
            }
        } else {
            int i = 0;
            int len = trimmed.length();
            while (i < len && tokens.size() < 4) {
                int start = i;
                int cp = trimmed.codePointAt(i);
                i += Character.charCount(cp);
                while (i < len) {
                    int nextCp = trimmed.codePointAt(i);
                    if (nextCp == 0xFE0F || nextCp == 0xFE0E
                            || (nextCp >= 0x1F3FB && nextCp <= 0x1F3FF)) {
                        i += Character.charCount(nextCp);
                    } else if (nextCp == 0x200D) {
                        i += Character.charCount(nextCp);
                        if (i < len) {
                            int joined = trimmed.codePointAt(i);
                            i += Character.charCount(joined);
                        }
                    } else {
                        break;
                    }
                }
                String tok = trimmed.substring(start, i).trim();
                if (!tok.isEmpty()) {
                    tokens.add(tok);
                }
            }
        }
        for (int i = 0; i < tokens.size() && i < 4; i++) {
            out[i] = tokens.get(i);
        }
        return out;
    }

    /** Formats a Telegram VoIP call timer identically to `VoIPTimerView` (`00:01`, `12:34`, `1:05:24`). */
    public static String formatVoipTimer(int totalSeconds) {
        int sec = Math.max(0, totalSeconds);
        int h = sec / 3600;
        int m = (sec % 3600) / 60;
        int s = sec % 60;
        if (h > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    /** Parses customizable Fake VoIP start duration from `"95"`, `"05:24"`, or `"1:05:24"`. */
    public static int parseVoipStartDurationSec(String raw) {
        if (raw == null) return 0;
        String s = raw.trim();
        if (s.isEmpty()) return 0;
        try {
            if (!s.contains(":")) {
                int v = Integer.parseInt(s);
                return Math.max(0, Math.min(86399, v));
            }
            String[] p = s.split(":");
            if (p.length == 2) {
                int m = Math.max(0, Integer.parseInt(p[0].trim()));
                int sec = Math.max(0, Integer.parseInt(p[1].trim()));
                return Math.max(0, Math.min(86399, m * 60 + sec));
            }
            if (p.length == 3) {
                int h = Math.max(0, Integer.parseInt(p[0].trim()));
                int m = Math.max(0, Integer.parseInt(p[1].trim()));
                int sec = Math.max(0, Integer.parseInt(p[2].trim()));
                return Math.max(0, Math.min(86399, h * 3600 + m * 60 + sec));
            }
        } catch (NumberFormatException ignored) {}
        return 0;
    }

    public static int clampVoipSignalBars(int bars) {
        if (bars < 1) return 1;
        if (bars > 4) return 4;
        return bars;
    }

    // -------------------------------------------------------------------------
    // CG37 Pure-Java Reaction Toggle, Double-Tap Parsing & Reply Header Helpers
    // -------------------------------------------------------------------------

    public static final String DEFAULT_DOUBLE_TAP_REACTION = "\u2764\uFE0F";

    /**
     * Toggles a reaction (standard Unicode emoji or Telegram custom emoji documentId)
     * on a FakeMessage in place and re-normalizes `chosenOrder` indices.
     *
     * @return {@code true} if the reaction was added, {@code false} if removed or invalid.
     */
    public static boolean toggleReaction(FakeMessage msg, String emoticon, long documentId) {
        if (msg == null) return false;
        String normEmoji = emoticon == null ? "" : emoticon.trim();
        if (documentId == 0L && normEmoji.isEmpty()) return false;
        List<FakeReaction> list = msg.getReactions();
        String targetKey = documentId != 0L ? ("doc:" + documentId) : ("emo:" + normEmoji);
        int foundIdx = -1;
        for (int i = 0; i < list.size(); i++) {
            FakeReaction existing = list.get(i);
            if (existing != null && targetKey.equals(existing.key())) {
                foundIdx = i;
                break;
            }
        }
        boolean added;
        if (foundIdx >= 0) {
            FakeReaction existing = list.get(foundIdx);
            if (existing.chosen) {
                existing.chosen = false;
                existing.count = existing.count - 1;
                if (existing.count <= 0) {
                    list.remove(foundIdx);
                }
                added = false;
            } else {
                existing.chosen = true;
                existing.count = Math.max(1, existing.count + 1);
                added = true;
            }
        } else {
            FakeReaction nr = documentId != 0L
                    ? FakeReaction.customEmoji(documentId, 1, true)
                    : FakeReaction.unicode(normEmoji, 1, true);
            nr.chosen = true;
            nr.count = 1;
            list.add(nr);
            added = true;
        }
        for (int i = 0; i < list.size(); i++) {
            list.get(i).chosenOrder = i;
        }
        msg.setReactions(list);
        return added;
    }

    /**
     * Extracts custom emoji documentId from Telegram's `MediaDataController.getDoubleTapReaction()`
     * format (`"animated_<docId>"`), returning `0L` for standard Unicode emojis or invalid values.
     */
    public static long parseAnimatedReactionDocId(String doubleTapSetting) {
        if (doubleTapSetting == null) return 0L;
        String trimmed = doubleTapSetting.trim();
        if (!trimmed.startsWith("animated_")) return 0L;
        try {
            long id = Long.parseLong(trimmed.substring(9).trim());
            return id > 0L ? id : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    /**
     * Resolves the Unicode emoticon for a double-tap reaction setting, returning `""` when the
     * setting points to a custom emoji (`"animated_<docId>"`) and defaulting to red heart when blank.
     */
    public static String resolveDoubleTapReactionEmoji(String doubleTapSetting) {
        if (parseAnimatedReactionDocId(doubleTapSetting) != 0L) {
            return "";
        }
        if (doubleTapSetting == null || doubleTapSetting.trim().isEmpty()) {
            return DEFAULT_DOUBLE_TAP_REACTION;
        }
        String trimmed = doubleTapSetting.trim();
        if (trimmed.startsWith("animated_")) {
            return DEFAULT_DOUBLE_TAP_REACTION;
        }
        return trimmed;
    }

    /**
     * Returns ONLY the clean sender display name for reply preview bars — never prefixes
     * with AI-slop labels like "Цитата · ", "Ответ · ", or "Ответ (цитата)".
     */
    public static String formatCleanReplyAuthor(String primaryName, String fallbackName) {
        String primary = primaryName == null ? "" : primaryName.trim();
        if (!primary.isEmpty()) return primary;
        String fallback = fallbackName == null ? "" : fallbackName.trim();
        return fallback;
    }
}
