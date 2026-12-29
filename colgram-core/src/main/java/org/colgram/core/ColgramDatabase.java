package org.colgram.core;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * ColgramDatabase — Secure local SQLite storage for preserving deleted messages,
 * edit history, collapsed spam tombstones, and Lazy Shadow Vault metadata across all chats.
 */
public class ColgramDatabase extends SQLiteOpenHelper {
    private static final String DATABASE_NAME = "colgram_vault.db";
    private static final int DATABASE_VERSION = 10;

    public static final int MAX_COLLAPSED_SPAM_ROWS = 2000;
    public static final int MAX_SHADOW_MESSAGES_ROWS = 15000;
    public static final int SQLITE_BUSY_TIMEOUT_MS = 500;
    public static final int MAX_DB_RETRY_ATTEMPTS = 3;
    public static final long[] DB_RETRY_BACKOFF_ACTIVE_MS = new long[]{15L, 40L, 100L};
    public static final long[] DB_RETRY_BACKOFF_MS = new long[]{15L, 40L, 100L, 250L};

    // Shared account isolation column across all 7 vault tables (CG28)
    public static final String COL_ACCOUNT = "account";

    // Table: Deleted Messages
    public static final String TABLE_DELETED = "deleted_messages";
    public static final String COL_DEL_DIALOG_ID = "dialog_id";
    public static final String COL_DEL_MSG_ID = "message_id";
    public static final String COL_DEL_TIMESTAMP = "deleted_at";

    // Table: Deleted / Cleared Dialogs
    public static final String TABLE_DELETED_DIALOGS = "deleted_dialogs";
    public static final String COL_DEL_DLG_ID = "dialog_id";
    public static final String COL_DEL_DLG_TIMESTAMP = "deleted_at";
    public static final String COL_DEL_DLG_TITLE = "title";

    // Table: Message Edit History
    public static final String TABLE_EDITS = "message_edits";
    public static final String COL_EDIT_ID = "id";
    public static final String COL_EDIT_DIALOG_ID = "dialog_id";
    public static final String COL_EDIT_MSG_ID = "message_id";
    public static final String COL_EDIT_TIMESTAMP = "edit_timestamp";
    public static final String COL_EDIT_PREV_TEXT = "previous_text";
    public static final String COL_EDIT_ENTITIES = "entities";

    // Table: Per-user notification blocks
    public static final String TABLE_BLOCKED_USERS = "blocked_notify_users";
    public static final String COL_BLOCK_USER_ID = "user_id";
    public static final String COL_BLOCK_ADDED_AT = "added_at";

    // Table: Media revisions of an edited (or replaced) message.
    //
    // Telegram has no concept of media edit history: TL_updateEditMessage carries only
    // the NEW document/photo, and once the MessageObject is rebuilt the previous
    // file reference is gone. Caption edits are covered by TABLE_EDITS, but photo /
    // video / document *replacement* is not. This table records the previous
    // attachment so the user can open the older revision and re-save it.
    //
    // We deliberately store the LOCAL FILE PATH rather than re-downloading: the old
    // media is normally already on disk in Telegram's own cache, and copying it into
    // the sandbox means the revision survives even after Telegram evicts the cache
    // entry. colgramCopyRevisionFile() does that copy at capture time.
    public static final String TABLE_MEDIA = "media_revisions";
    public static final String COL_MEDIA_ID = "id";
    public static final String COL_MEDIA_DIALOG_ID = "dialog_id";
    public static final String COL_MEDIA_MSG_ID = "message_id";
    public static final String COL_MEDIA_TIMESTAMP = "captured_at";
    public static final String COL_MEDIA_TYPE = "media_type";     // 1=photo 2=video 3=doc
    public static final String COL_MEDIA_PATH = "local_path";     // sandbox copy, may be null
    public static final String COL_MEDIA_FILE_NAME = "file_name"; // display name
    public static final String COL_MEDIA_SIZE = "file_size";
    public static final String COL_MEDIA_MIME = "mime_type";
    public static final String COL_MEDIA_REMOTE_ID = "remote_id";  // document/photo id, for the "original" hint
    public static final String COL_MEDIA_TL = "media_tl";          // Base64 serialized TLRPC.MessageMedia for on-demand fetch

    // Table: Collapsed Spam Pings (bounded 2,000 rows LRU)
    public static final String TABLE_COLLAPSED_SPAM = "collapsed_spam_messages";
    public static final String COL_SPAM_DIALOG_ID = "dialog_id";
    public static final String COL_SPAM_MSG_ID = "message_id";
    public static final String COL_SPAM_SENDER_ID = "sender_id";
    public static final String COL_SPAM_REASON = "reason";
    public static final String COL_SPAM_AT = "collapsed_at";

    // Table: Traffic-Saving Lazy Shadow Vault (bounded 15,000 rows LRU + zlib metadata)
    public static final String TABLE_SHADOW_MESSAGES = "shadow_messages";
    public static final String COL_SHADOW_DIALOG_ID = "dialog_id";
    public static final String COL_SHADOW_MSG_ID = "message_id";
    public static final String COL_SHADOW_SENDER_ID = "sender_id";
    public static final String COL_SHADOW_DATE_SEC = "date_sec";
    public static final String COL_SHADOW_MEDIA_TYPE = "media_type";
    public static final String COL_SHADOW_MEDIA_SIZE = "media_size";
    public static final String COL_SHADOW_META_ZLIB = "compressed_meta";
    public static final String COL_SHADOW_PREVIEW_PATH = "preview_path";
    public static final String COL_SHADOW_DEHYDRATED = "dehydrated";
    public static final String COL_SHADOW_CAPTURED_AT = "captured_at";

    // Table: Peer Profile History (avatar / name / username / bio changes)
    public static final String TABLE_PROFILE_HISTORY = "profile_history";
    public static final String COL_PROF_ID = "id";
    public static final String COL_PROF_PEER_ID = "peer_id";
    public static final String COL_PROF_NAME = "name";
    public static final String COL_PROF_USERNAME = "username";
    public static final String COL_PROF_ABOUT = "about";
    public static final String COL_PROF_PHOTO_ID = "photo_id";
    public static final String COL_PROF_CAPTURED_AT = "captured_at";

    public static final class ProfileHistoryEntry {
        public final int account;
        public final long peerId;
        public final String name;
        public final String username;
        public final String about;
        public final long photoId;
        public final long capturedAtMs;

        public ProfileHistoryEntry(int account, long peerId, String name, String username,
                                   String about, long photoId, long capturedAtMs) {
            this.account = normAccount(account);
            this.peerId = peerId;
            this.name = name == null ? "" : name;
            this.username = username == null ? "" : username;
            this.about = about == null ? "" : about;
            this.photoId = photoId;
            this.capturedAtMs = capturedAtMs;
        }
    }

    /**
     * Coalesced pending peer profile update for batched SQLite persistence.
     * Nullable string fields and {@code photoId < 0L} inherit the previously persisted value.
     */
    public static final class ProfileSnapshot {
        public final int account;
        public final long peerId;
        public final String name;
        public final String username;
        public final String about;
        public final long photoId;
        public final long capturedAtMs;

        public ProfileSnapshot(int account, long peerId, String name, String username,
                               String about, long photoId, long capturedAtMs) {
            this.account = normAccount(account);
            this.peerId = peerId;
            this.name = name;
            this.username = username;
            this.about = about;
            this.photoId = photoId;
            this.capturedAtMs = capturedAtMs;
        }
    }

    public static final class ShadowMessageRecord {
        public final int account;
        public final long dialogId;
        public final int messageId;
        public final long senderId;
        public final int dateSec;
        public final int mediaType;
        public final long mediaSize;
        public final String metaJson;
        public final String previewPath;
        public final boolean dehydrated;
        public final long capturedAtMs;

        public ShadowMessageRecord(long dialogId, int messageId, long senderId, int dateSec,
                                   int mediaType, long mediaSize, String metaJson,
                                   String previewPath, boolean dehydrated, long capturedAtMs) {
            this(0, dialogId, messageId, senderId, dateSec, mediaType, mediaSize,
                    metaJson, previewPath, dehydrated, capturedAtMs);
        }

        public ShadowMessageRecord(int account, long dialogId, int messageId, long senderId, int dateSec,
                                   int mediaType, long mediaSize, String metaJson,
                                   String previewPath, boolean dehydrated, long capturedAtMs) {
            this.account = normAccount(account);
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.senderId = senderId;
            this.dateSec = dateSec;
            this.mediaType = mediaType;
            this.mediaSize = mediaSize;
            this.metaJson = metaJson == null ? "" : metaJson;
            this.previewPath = previewPath == null ? "" : previewPath;
            this.dehydrated = dehydrated;
            this.capturedAtMs = capturedAtMs;
        }
    }

    /**
     * Coordinates singleton open/preload/compaction with backup DB replacement in
     * {@link ColgramPersistentBackup} so close()+file-replace never races live SQLite queries.
     * Lock ordering: {@code ColgramPersistentBackup.BACKUP_LOCK} -> {@code LIFECYCLE_LOCK}
     * -> {@code blockedCacheLock} / {@code cacheLoadLock}. Never hold across network or UI calls.
     */
    public static final Object LIFECYCLE_LOCK = new Object();

    private static volatile ColgramDatabase instance;
    private volatile boolean closedForReplace = false;

    private static final int ACCOUNT_SLOTS = 16;

    /**
     * Zero-allocation lock-free primitive int set for 120Hz UI bind/draw lookups.
     * Uses open addressing with linear probing; key 0 is forbidden (messageId != 0).
     * Mutating operations synchronize on this instance and publish immutable/volatile table swaps.
     */
    private static final class PrimitiveIntSet {
        private volatile int[] table = new int[16];
        private int size = 0;

        private static int mix(int k) {
            int h = k * 0x9E3779B9;
            return h ^ (h >>> 16);
        }

        boolean contains(int key) {
            if (key == 0) return false;
            int[] t = table;
            int mask = t.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                int cur = t[idx];
                if (cur == key) return true;
                if (cur == 0) return false;
                idx = (idx + 1) & mask;
            }
        }

        boolean isEmpty() {
            return size == 0;
        }

        synchronized boolean add(int key) {
            if (key == 0) return false;
            int[] t = table;
            int mask = t.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                int cur = t[idx];
                if (cur == key) return false;
                if (cur == 0) break;
                idx = (idx + 1) & mask;
            }
            if ((size + 1) * 10 >= t.length * 7) {
                rehash(t.length << 1);
                t = table;
                mask = t.length - 1;
                idx = mix(key) & mask;
                while (t[idx] != 0) {
                    idx = (idx + 1) & mask;
                }
            }
            t[idx] = key;
            size++;
            return true;
        }

        synchronized boolean remove(int key) {
            if (key == 0 || size == 0) return false;
            int[] t = table;
            int mask = t.length - 1;
            int idx = mix(key) & mask;
            int found = -1;
            while (true) {
                int cur = t[idx];
                if (cur == key) {
                    found = idx;
                    break;
                }
                if (cur == 0) return false;
                idx = (idx + 1) & mask;
            }
            // Rebuild compact copy so concurrent lock-free readers never observe broken probe chains.
            int[] next = new int[t.length];
            int nMask = next.length - 1;
            int nextSize = 0;
            for (int i = 0; i < t.length; i++) {
                if (i == found) continue;
                int v = t[i];
                if (v != 0) {
                    int ni = mix(v) & nMask;
                    while (next[ni] != 0) ni = (ni + 1) & nMask;
                    next[ni] = v;
                    nextSize++;
                }
            }
            table = next;
            size = nextSize;
            return true;
        }

        synchronized void copyTo(List<Integer> out) {
            int[] t = table;
            for (int i = 0; i < t.length; i++) {
                int v = t[i];
                if (v != 0) out.add(v);
            }
        }

        private void rehash(int newCap) {
            int[] old = table;
            int[] next = new int[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < old.length; i++) {
                int v = old[i];
                if (v != 0) {
                    int idx = mix(v) & mask;
                    while (next[idx] != 0) idx = (idx + 1) & mask;
                    next[idx] = v;
                }
            }
            table = next;
        }
    }

    /** Zero-allocation lock-free primitive long set (key 0 forbidden: dialogId != 0). */
    private static final class PrimitiveLongSet {
        private volatile long[] table = new long[16];
        private int size = 0;

        private static int mix(long k) {
            long h = k * 0x9E3779B97F4A7C15L;
            return (int) (h ^ (h >>> 32));
        }

        boolean contains(long key) {
            if (key == 0L) return false;
            long[] t = table;
            int mask = t.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                long cur = t[idx];
                if (cur == key) return true;
                if (cur == 0L) return false;
                idx = (idx + 1) & mask;
            }
        }

        boolean isEmpty() {
            return size == 0;
        }

        synchronized boolean add(long key) {
            if (key == 0L) return false;
            long[] t = table;
            int mask = t.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                long cur = t[idx];
                if (cur == key) return false;
                if (cur == 0L) break;
                idx = (idx + 1) & mask;
            }
            if ((size + 1) * 10 >= t.length * 7) {
                rehash(t.length << 1);
                t = table;
                mask = t.length - 1;
                idx = mix(key) & mask;
                while (t[idx] != 0L) idx = (idx + 1) & mask;
            }
            t[idx] = key;
            size++;
            return true;
        }

        synchronized boolean remove(long key) {
            if (key == 0L || size == 0) return false;
            long[] t = table;
            int mask = t.length - 1;
            int idx = mix(key) & mask;
            int found = -1;
            while (true) {
                long cur = t[idx];
                if (cur == key) {
                    found = idx;
                    break;
                }
                if (cur == 0L) return false;
                idx = (idx + 1) & mask;
            }
            long[] next = new long[t.length];
            int nMask = next.length - 1;
            int nextSize = 0;
            for (int i = 0; i < t.length; i++) {
                if (i == found) continue;
                long v = t[i];
                if (v != 0L) {
                    int ni = mix(v) & nMask;
                    while (next[ni] != 0L) ni = (ni + 1) & nMask;
                    next[ni] = v;
                    nextSize++;
                }
            }
            table = next;
            size = nextSize;
            return true;
        }

        private void rehash(int newCap) {
            long[] old = table;
            long[] next = new long[newCap];
            int mask = newCap - 1;
            for (int i = 0; i < old.length; i++) {
                long v = old[i];
                if (v != 0L) {
                    int idx = mix(v) & mask;
                    while (next[idx] != 0L) idx = (idx + 1) & mask;
                    next[idx] = v;
                }
            }
            table = next;
        }
    }

    /** Zero-allocation lock-free primitive long -> Object map (key 0 forbidden: dialogId != 0). */
    private static final class PrimitiveLongObjMap<V> {
        private static final class Table {
            final long[] keys;
            final Object[] vals;
            Table(int cap) {
                this.keys = new long[cap];
                this.vals = new Object[cap];
            }
        }

        private volatile Table table = new Table(16);
        private int size = 0;

        private static int mix(long k) {
            long h = k * 0x9E3779B97F4A7C15L;
            return (int) (h ^ (h >>> 32));
        }

        @SuppressWarnings("unchecked")
        V get(long key) {
            if (key == 0L) return null;
            Table t = table;
            long[] ks = t.keys;
            int mask = ks.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                long cur = ks[idx];
                if (cur == key) return (V) t.vals[idx];
                if (cur == 0L) return null;
                idx = (idx + 1) & mask;
            }
        }

        int size() {
            return size;
        }

        synchronized V getOrCreate(long key, java.util.function.Supplier<V> factory) {
            if (key == 0L) return null;
            Table t = table;
            long[] ks = t.keys;
            int mask = ks.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                long cur = ks[idx];
                if (cur == key) {
                    @SuppressWarnings("unchecked")
                    V existing = (V) t.vals[idx];
                    return existing;
                }
                if (cur == 0L) break;
                idx = (idx + 1) & mask;
            }
            V created = factory.get();
            if ((size + 1) * 10 >= ks.length * 7) {
                rehash(ks.length << 1);
                t = table;
                ks = t.keys;
                mask = ks.length - 1;
                idx = mix(key) & mask;
                while (ks[idx] != 0L) idx = (idx + 1) & mask;
            }
            t.vals[idx] = created;
            t.keys[idx] = key;
            size++;
            return created;
        }

        synchronized void removeIfValue(long key, V expected) {
            if (key == 0L || size == 0) return;
            Table t = table;
            long[] ks = t.keys;
            int mask = ks.length - 1;
            int idx = mix(key) & mask;
            int found = -1;
            while (true) {
                long cur = ks[idx];
                if (cur == key) {
                    if (expected == null || t.vals[idx] == expected) {
                        found = idx;
                    }
                    break;
                }
                if (cur == 0L) return;
                idx = (idx + 1) & mask;
            }
            if (found < 0) return;
            Table next = new Table(ks.length);
            int nMask = ks.length - 1;
            int nextSize = 0;
            for (int i = 0; i < ks.length; i++) {
                if (i == found) continue;
                long k = ks[i];
                if (k != 0L) {
                    int ni = mix(k) & nMask;
                    while (next.keys[ni] != 0L) ni = (ni + 1) & nMask;
                    next.vals[ni] = t.vals[i];
                    next.keys[ni] = k;
                    nextSize++;
                }
            }
            table = next;
            size = nextSize;
        }

        synchronized void evictFirstIfFull(int maxSize) {
            if (size < maxSize) return;
            Table t = table;
            for (int i = 0; i < t.keys.length; i++) {
                long k = t.keys[i];
                if (k != 0L) {
                    removeIfValue(k, null);
                    return;
                }
            }
        }

        synchronized void clear() {
            table = new Table(16);
            size = 0;
        }

        private void rehash(int newCap) {
            Table old = table;
            Table next = new Table(newCap);
            int mask = newCap - 1;
            for (int i = 0; i < old.keys.length; i++) {
                long k = old.keys[i];
                if (k != 0L) {
                    int idx = mix(k) & mask;
                    while (next.keys[idx] != 0L) idx = (idx + 1) & mask;
                    next.vals[idx] = old.vals[i];
                    next.keys[idx] = k;
                }
            }
            table = next;
        }
    }

    /** Zero-allocation lock-free primitive int -> Object map (key 0 forbidden: messageId != 0). */
    private static final class PrimitiveIntObjMap<V> {
        private static final class Table {
            final int[] keys;
            final Object[] vals;
            Table(int cap) {
                this.keys = new int[cap];
                this.vals = new Object[cap];
            }
        }

        private volatile Table table = new Table(16);
        private int size = 0;

        private static int mix(int k) {
            int h = k * 0x9E3779B9;
            return h ^ (h >>> 16);
        }

        @SuppressWarnings("unchecked")
        V get(int key) {
            if (key == 0) return null;
            Table t = table;
            int[] ks = t.keys;
            int mask = ks.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                int cur = ks[idx];
                if (cur == key) return (V) t.vals[idx];
                if (cur == 0) return null;
                idx = (idx + 1) & mask;
            }
        }

        boolean containsKey(int key) {
            return get(key) != null;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int size() {
            return size;
        }

        synchronized void put(int key, V value) {
            if (key == 0 || value == null) return;
            Table t = table;
            int[] ks = t.keys;
            int mask = ks.length - 1;
            int idx = mix(key) & mask;
            while (true) {
                int cur = ks[idx];
                if (cur == key) {
                    t.vals[idx] = value;
                    return;
                }
                if (cur == 0) break;
                idx = (idx + 1) & mask;
            }
            if ((size + 1) * 10 >= ks.length * 7) {
                rehash(ks.length << 1);
                t = table;
                ks = t.keys;
                mask = ks.length - 1;
                idx = mix(key) & mask;
                while (ks[idx] != 0) idx = (idx + 1) & mask;
            }
            t.vals[idx] = value;
            t.keys[idx] = key;
            size++;
        }

        synchronized void evictFirstIfFull(int maxSize) {
            if (size < maxSize) return;
            Table t = table;
            for (int i = 0; i < t.keys.length; i++) {
                int k = t.keys[i];
                if (k != 0) {
                    remove(k);
                    return;
                }
            }
        }

        synchronized void remove(int key) {
            if (key == 0 || size == 0) return;
            Table t = table;
            int[] ks = t.keys;
            int mask = ks.length - 1;
            int idx = mix(key) & mask;
            int found = -1;
            while (true) {
                int cur = ks[idx];
                if (cur == key) {
                    found = idx;
                    break;
                }
                if (cur == 0) return;
                idx = (idx + 1) & mask;
            }
            Table next = new Table(ks.length);
            int nMask = ks.length - 1;
            int nextSize = 0;
            for (int i = 0; i < ks.length; i++) {
                if (i == found) continue;
                int k = ks[i];
                if (k != 0) {
                    int ni = mix(k) & nMask;
                    while (next.keys[ni] != 0) ni = (ni + 1) & nMask;
                    next.vals[ni] = t.vals[i];
                    next.keys[ni] = k;
                    nextSize++;
                }
            }
            table = next;
            size = nextSize;
        }

        synchronized void clear() {
            table = new Table(16);
            size = 0;
        }

        private void rehash(int newCap) {
            Table old = table;
            Table next = new Table(newCap);
            int mask = newCap - 1;
            for (int i = 0; i < old.keys.length; i++) {
                int k = old.keys[i];
                if (k != 0) {
                    int idx = mix(k) & mask;
                    while (next.keys[idx] != 0) idx = (idx + 1) & mask;
                    next.vals[idx] = old.vals[i];
                    next.keys[idx] = k;
                }
            }
            table = next;
        }
    }

    @SuppressWarnings("unchecked")
    private volatile PrimitiveLongObjMap<PrimitiveIntSet>[] deletedMessagesFast = createLongObjMapArray();
    private volatile boolean hasAnyDeletedMessages = false;
    private volatile PrimitiveLongSet[] deletedDialogsFast = createLongSetArray();
    private volatile boolean hasAnyDeletedDialogs = false;
    @SuppressWarnings("unchecked")
    private volatile PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] collapsedSpamFast = createLongObjMapArray();
    private volatile boolean hasAnyCollapsedSpam = false;
    @SuppressWarnings("unchecked")
    private volatile PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] shadowPreviewFast = createLongObjMapArray();
    private volatile boolean hasAnyShadowPreview = false;

    @SuppressWarnings("unchecked")
    private PrimitiveLongObjMap<PrimitiveIntSet>[] ensureDeletedMessagesFast() {
        PrimitiveLongObjMap<PrimitiveIntSet>[] arr = deletedMessagesFast;
        if (arr == null) {
            arr = createLongObjMapArray();
            deletedMessagesFast = arr;
        }
        return arr;
    }

    private PrimitiveLongSet[] ensureDeletedDialogsFast() {
        PrimitiveLongSet[] arr = deletedDialogsFast;
        if (arr == null) {
            arr = createLongSetArray();
            deletedDialogsFast = arr;
        }
        return arr;
    }

    @SuppressWarnings("unchecked")
    private PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] ensureCollapsedSpamFast() {
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] arr = collapsedSpamFast;
        if (arr == null) {
            arr = createLongObjMapArray();
            collapsedSpamFast = arr;
        }
        return arr;
    }

    @SuppressWarnings("unchecked")
    private PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] ensureShadowPreviewFast() {
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] arr = shadowPreviewFast;
        if (arr == null) {
            arr = createLongObjMapArray();
            shadowPreviewFast = arr;
        }
        return arr;
    }

    @SuppressWarnings("rawtypes")
    private static PrimitiveLongObjMap[] createLongObjMapArray() {
        PrimitiveLongObjMap[] arr = new PrimitiveLongObjMap[ACCOUNT_SLOTS];
        for (int i = 0; i < ACCOUNT_SLOTS; i++) {
            arr[i] = new PrimitiveLongObjMap();
        }
        return arr;
    }

    private static PrimitiveLongSet[] createLongSetArray() {
        PrimitiveLongSet[] arr = new PrimitiveLongSet[ACCOUNT_SLOTS];
        for (int i = 0; i < ACCOUNT_SLOTS; i++) {
            arr[i] = new PrimitiveLongSet();
        }
        return arr;
    }

    private final ConcurrentHashMap<String, Set<Integer>> deletedMessagesByDialog = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<Integer, String>> collapsedSpamByDialog = new ConcurrentHashMap<>();
    private static final int MAX_SHADOW_PREVIEW_CACHE_RAM = 4096;
    private final java.util.Map<String, String> shadowPreviewCache =
            Collections.synchronizedMap(new java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
                    return size() > MAX_SHADOW_PREVIEW_CACHE_RAM;
                }
            });
    private final java.util.Map<String, Boolean> shadowPreviewKnownMissing =
            Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_SHADOW_PREVIEW_CACHE_RAM;
                }
            });
    private final Set<String> shadowPreviewInFlight = ConcurrentHashMap.newKeySet();
    public static final int MAX_PROFILE_SNAPSHOT_CACHE_RAM = 10_000;
    private final java.util.Map<String, ProfileHistoryEntry> latestProfileCache =
            Collections.synchronizedMap(new java.util.LinkedHashMap<String, ProfileHistoryEntry>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, ProfileHistoryEntry> eldest) {
                    return size() > MAX_PROFILE_SNAPSHOT_CACHE_RAM;
                }
            });
    private volatile boolean profileCacheWarmed = false;
    private static final int MAX_COLLAPSED_SPAM_DIALOGS_RAM = 256;
    private static final int MAX_COLLAPSED_SPAM_PER_DIALOG_RAM = 128;
    private static final int MAX_PENDING_PURGES_LOAD = 4096;
    private static final int MAX_MEDIA_REV_PROBE_CACHE = 2048;
    private final java.util.Map<String, Boolean> mediaRevisionProbeCache =
            new java.util.LinkedHashMap<String, Boolean>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_MEDIA_REV_PROBE_CACHE;
                }
            };
    private final AtomicInteger collapsedInsertTick = new AtomicInteger(0);
    private final AtomicInteger shadowInsertTick = new AtomicInteger(0);
    private final AtomicInteger shadowRowCount = new AtomicInteger(-1);
    private final AtomicInteger collapsedSpamRowCount = new AtomicInteger(-1);
    private final Set<String> deletedDialogsCache = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> blockedUsersCache = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> blockedUsersAddedAt = new ConcurrentHashMap<>();
    private final Set<String> pendingPurgesDuringLoad = ConcurrentHashMap.newKeySet();
    private final Object cacheLoadLock = new Object();
    private final Object blockedCacheLock = new Object();
    private volatile boolean deletedCachesLoaded = false;
    private volatile boolean deletedCacheLoadStarted = false;
    private volatile boolean blockedUsersLoaded = false;
    private volatile boolean mediaLocalPathIndexEnsured = false;

    // Cached prepared statements bound to the currently open writable SQLiteDatabase instance (CG64).
    private final Object stmtCacheLock = new Object();
    private SQLiteDatabase cachedStmtDb;
    private SQLiteStatement stmtShadowInsertIgnore;
    private SQLiteStatement stmtShadowUpdateWithPreview;
    private SQLiteStatement stmtShadowUpdateKeepPreview;
    private SQLiteStatement stmtDeleteMsgInsertIgnore;
    private SQLiteStatement stmtDeleteDlgReplace;
    private SQLiteStatement stmtEditInsert;
    private SQLiteStatement stmtSpamReplace;
    private SQLiteStatement stmtProfileInsert;
    private SQLiteStatement stmtShadowClearPreview;
    private SQLiteStatement stmtMediaClearPath;

    private void closeCachedStatementsLocked() {
        closeStmtQuietly(stmtShadowInsertIgnore); stmtShadowInsertIgnore = null;
        closeStmtQuietly(stmtShadowUpdateWithPreview); stmtShadowUpdateWithPreview = null;
        closeStmtQuietly(stmtShadowUpdateKeepPreview); stmtShadowUpdateKeepPreview = null;
        closeStmtQuietly(stmtDeleteMsgInsertIgnore); stmtDeleteMsgInsertIgnore = null;
        closeStmtQuietly(stmtDeleteDlgReplace); stmtDeleteDlgReplace = null;
        closeStmtQuietly(stmtEditInsert); stmtEditInsert = null;
        closeStmtQuietly(stmtSpamReplace); stmtSpamReplace = null;
        closeStmtQuietly(stmtProfileInsert); stmtProfileInsert = null;
        closeStmtQuietly(stmtShadowClearPreview); stmtShadowClearPreview = null;
        closeStmtQuietly(stmtMediaClearPath); stmtMediaClearPath = null;
        cachedStmtDb = null;
    }

    private static void closeStmtQuietly(SQLiteStatement s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void ensureStatementCacheForDbLocked(SQLiteDatabase db) {
        if (cachedStmtDb != db) {
            closeCachedStatementsLocked();
            cachedStmtDb = db;
        }
    }

    private SQLiteStatement getShadowInsertIgnoreStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtShadowInsertIgnore == null) {
            stmtShadowInsertIgnore = db.compileStatement("INSERT OR IGNORE INTO " + TABLE_SHADOW_MESSAGES + " ("
                    + COL_ACCOUNT + ", " + COL_SHADOW_DIALOG_ID + ", " + COL_SHADOW_MSG_ID + ", "
                    + COL_SHADOW_SENDER_ID + ", " + COL_SHADOW_DATE_SEC + ", "
                    + COL_SHADOW_MEDIA_TYPE + ", " + COL_SHADOW_MEDIA_SIZE + ", "
                    + COL_SHADOW_META_ZLIB + ", " + COL_SHADOW_PREVIEW_PATH + ", "
                    + COL_SHADOW_DEHYDRATED + ", " + COL_SHADOW_CAPTURED_AT
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)");
        }
        return stmtShadowInsertIgnore;
    }

    private SQLiteStatement getShadowUpdateWithPreviewStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtShadowUpdateWithPreview == null) {
            stmtShadowUpdateWithPreview = db.compileStatement("UPDATE " + TABLE_SHADOW_MESSAGES + " SET "
                    + COL_SHADOW_SENDER_ID + "=?, " + COL_SHADOW_DATE_SEC + "=?, "
                    + COL_SHADOW_MEDIA_TYPE + "=?, " + COL_SHADOW_MEDIA_SIZE + "=?, "
                    + COL_SHADOW_META_ZLIB + "=COALESCE(?, " + COL_SHADOW_META_ZLIB + "), "
                    + COL_SHADOW_PREVIEW_PATH + "=?, "
                    + COL_SHADOW_DEHYDRATED + "=?, " + COL_SHADOW_CAPTURED_AT + "=? "
                    + "WHERE " + COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?");
        }
        return stmtShadowUpdateWithPreview;
    }

    private SQLiteStatement getShadowUpdateKeepPreviewStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtShadowUpdateKeepPreview == null) {
            stmtShadowUpdateKeepPreview = db.compileStatement("UPDATE " + TABLE_SHADOW_MESSAGES + " SET "
                    + COL_SHADOW_SENDER_ID + "=?, " + COL_SHADOW_DATE_SEC + "=?, "
                    + COL_SHADOW_MEDIA_TYPE + "=?, " + COL_SHADOW_MEDIA_SIZE + "=?, "
                    + COL_SHADOW_META_ZLIB + "=COALESCE(?, " + COL_SHADOW_META_ZLIB + "), "
                    + COL_SHADOW_DEHYDRATED + "=?, " + COL_SHADOW_CAPTURED_AT + "=? "
                    + "WHERE " + COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?");
        }
        return stmtShadowUpdateKeepPreview;
    }

    private SQLiteStatement getDeleteMsgInsertStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtDeleteMsgInsertIgnore == null) {
            stmtDeleteMsgInsertIgnore = db.compileStatement("INSERT OR IGNORE INTO " + TABLE_DELETED + " ("
                    + COL_ACCOUNT + ", " + COL_DEL_DIALOG_ID + ", " + COL_DEL_MSG_ID + ", " + COL_DEL_TIMESTAMP
                    + ") VALUES (?, ?, ?, ?)");
        }
        return stmtDeleteMsgInsertIgnore;
    }

    private SQLiteStatement getDeleteDlgReplaceStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtDeleteDlgReplace == null) {
            stmtDeleteDlgReplace = db.compileStatement("INSERT OR REPLACE INTO " + TABLE_DELETED_DIALOGS + " ("
                    + COL_ACCOUNT + ", " + COL_DEL_DLG_ID + ", " + COL_DEL_DLG_TIMESTAMP + ", " + COL_DEL_DLG_TITLE
                    + ") VALUES (?, ?, ?, ?)");
        }
        return stmtDeleteDlgReplace;
    }

    private SQLiteStatement getEditInsertStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtEditInsert == null) {
            stmtEditInsert = db.compileStatement("INSERT INTO " + TABLE_EDITS + " ("
                    + COL_ACCOUNT + ", " + COL_EDIT_DIALOG_ID + ", " + COL_EDIT_MSG_ID + ", "
                    + COL_EDIT_PREV_TEXT + ", " + COL_EDIT_TIMESTAMP + ", " + COL_EDIT_ENTITIES
                    + ") VALUES (?, ?, ?, ?, ?, ?)");
        }
        return stmtEditInsert;
    }

    private SQLiteStatement getSpamReplaceStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtSpamReplace == null) {
            stmtSpamReplace = db.compileStatement("INSERT OR REPLACE INTO " + TABLE_COLLAPSED_SPAM + " ("
                    + COL_ACCOUNT + ", " + COL_SPAM_DIALOG_ID + ", " + COL_SPAM_MSG_ID + ", "
                    + COL_SPAM_SENDER_ID + ", " + COL_SPAM_REASON + ", " + COL_SPAM_AT
                    + ") VALUES (?, ?, ?, ?, ?, ?)");
        }
        return stmtSpamReplace;
    }

    private SQLiteStatement getProfileInsertStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtProfileInsert == null) {
            stmtProfileInsert = db.compileStatement("INSERT INTO " + TABLE_PROFILE_HISTORY + " ("
                    + COL_ACCOUNT + ", " + COL_PROF_PEER_ID + ", " + COL_PROF_NAME + ", "
                    + COL_PROF_USERNAME + ", " + COL_PROF_ABOUT + ", " + COL_PROF_PHOTO_ID + ", "
                    + COL_PROF_CAPTURED_AT + ") VALUES (?, ?, ?, ?, ?, ?, ?)");
        }
        return stmtProfileInsert;
    }

    private SQLiteStatement getShadowClearPreviewStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtShadowClearPreview == null) {
            stmtShadowClearPreview = db.compileStatement("UPDATE " + TABLE_SHADOW_MESSAGES
                    + " SET " + COL_SHADOW_PREVIEW_PATH + " = NULL WHERE "
                    + COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?");
        }
        return stmtShadowClearPreview;
    }

    private SQLiteStatement getMediaClearPathStmtLocked(SQLiteDatabase db) {
        ensureStatementCacheForDbLocked(db);
        if (stmtMediaClearPath == null) {
            stmtMediaClearPath = db.compileStatement("UPDATE " + TABLE_MEDIA
                    + " SET " + COL_MEDIA_PATH + " = NULL WHERE " + COL_MEDIA_PATH + "=?");
        }
        return stmtMediaClearPath;
    }

    @Override
    public synchronized void close() {
        synchronized (stmtCacheLock) {
            closeCachedStatementsLocked();
        }
        super.close();
    }

    private void putShadowPreviewRam(int acc, long dialogId, int messageId, String path) {
        if (dialogId == 0L || messageId == 0 || path == null || path.isEmpty()) return;
        int a = normAccount(acc);
        PrimitiveIntObjMap<String> perMsg = ensureShadowPreviewFast()[a].getOrCreate(dialogId, PrimitiveIntObjMap::new);
        if (perMsg != null) {
            perMsg.put(messageId, path);
            hasAnyShadowPreview = true;
        }
        String key = accountMsgKey(a, dialogId, messageId);
        if (shadowPreviewCache != null) {
            shadowPreviewCache.put(key, path);
        }
        if (shadowPreviewKnownMissing != null) {
            shadowPreviewKnownMissing.remove(key);
        }
    }

    private void removeShadowPreviewRam(int acc, long dialogId, int messageId, boolean markKnownMissing) {
        if (dialogId == 0L || messageId == 0) return;
        int a = normAccount(acc);
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastArr = shadowPreviewFast;
        if (fastArr != null) {
            PrimitiveIntObjMap<String> perMsg = fastArr[a].get(dialogId);
            if (perMsg != null) {
                perMsg.remove(messageId);
                if (perMsg.isEmpty()) {
                    fastArr[a].removeIfValue(dialogId, perMsg);
                }
            }
        }
        String key = accountMsgKey(a, dialogId, messageId);
        if (shadowPreviewCache != null) {
            shadowPreviewCache.remove(key);
        }
        if (shadowPreviewKnownMissing != null) {
            if (markKnownMissing) {
                shadowPreviewKnownMissing.put(key, Boolean.TRUE);
            } else {
                shadowPreviewKnownMissing.remove(key);
            }
        }
    }

    private void ensureMediaLocalPathIndexOnce(SQLiteDatabase db) {
        if (mediaLocalPathIndexEnsured || db == null || db.isReadOnly()) return;
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_local_path ON " + TABLE_MEDIA
                    + " (" + COL_MEDIA_PATH + ");");
            mediaLocalPathIndexEnsured = true;
        } catch (Throwable ignored) {}
    }

    private int ensureShadowRowCountSeeded(SQLiteDatabase db) {
        int cur = shadowRowCount.get();
        if (cur >= 0) return cur;
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_SHADOW_MESSAGES, null)) {
            if (c != null && c.moveToFirst()) {
                int cnt = Math.max(0, c.getInt(0));
                shadowRowCount.compareAndSet(-1, cnt);
                return shadowRowCount.get();
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private int ensureCollapsedSpamRowCountSeeded(SQLiteDatabase db) {
        int cur = collapsedSpamRowCount.get();
        if (cur >= 0) return cur;
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_COLLAPSED_SPAM, null)) {
            if (c != null && c.moveToFirst()) {
                int cnt = Math.max(0, c.getInt(0));
                collapsedSpamRowCount.compareAndSet(-1, cnt);
                return collapsedSpamRowCount.get();
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    public static ColgramDatabase getInstance(Context context) {
        ColgramDatabase cur = instance;
        if (cur != null && !cur.closedForReplace) {
            return cur;
        }
        synchronized (LIFECYCLE_LOCK) {
            if (instance == null && context != null) {
                instance = new ColgramDatabase(context.getApplicationContext());
                instance.startPreloadDeletedCachesAsync();
            }
            return instance;
        }
    }

    /**
     * Closes and clears the active singleton under {@link #LIFECYCLE_LOCK} prior to replacing
     * {@code colgram_vault.db} on disk (e.g. during backup restore).
     */
    public static void closeAndResetInstanceForReplace() {
        synchronized (LIFECYCLE_LOCK) {
            ColgramDatabase cur = instance;
            if (cur != null) {
                cur.closedForReplace = true;
                instance = null;
                try {
                    cur.close();
                } catch (Throwable ignored) {}
            }
        }
    }

    public ColgramDatabase(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
    }

    private static void execPragmaQuiet(SQLiteDatabase db, String sql) {
        if (db == null) return;
        try (Cursor c = db.rawQuery(sql, null)) {
            if (c != null) {
                c.moveToFirst();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        try {
            db.enableWriteAheadLogging();
        } catch (Throwable ignored) {}
        execPragmaQuiet(db, "PRAGMA synchronous=NORMAL");
        execPragmaQuiet(db, "PRAGMA temp_store=MEMORY");
        execPragmaQuiet(db, "PRAGMA cache_size=-4096");
        // Disable SQLite mmap (CG57) to prevent native SIGBUS on truncated/corrupt DB or concurrent restore.
        execPragmaQuiet(db, "PRAGMA mmap_size=0");
        execPragmaQuiet(db, "PRAGMA busy_timeout=500");
    }

    /**
     * Reclaims free SQLite pages and truncates the WAL journal on Colgram's own colgram_vault.db.
     * Strictly touches only ColgramDatabase, never Telegram databases.
     */
    public void compactOwnDatabase() {
        synchronized (LIFECYCLE_LOCK) {
            if (closedForReplace) return;
            try {
                SQLiteDatabase db = getWritableDatabase();
                try (Cursor c1 = db.rawQuery("PRAGMA incremental_vacuum(200)", null)) {
                    if (c1 != null) c1.moveToFirst();
                }
                try (Cursor c2 = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)) {
                    if (c2 != null) c2.moveToFirst();
                }
            } catch (Throwable ignored) {}
        }
    }

    private static int normAccount(int account) {
        return account >= 0 && account < 16 ? account : 0;
    }

    private static String accountDialogKey(int account, long dialogId) {
        return normAccount(account) + ":" + dialogId;
    }

    private static String accountMsgKey(int account, long dialogId, int messageId) {
        return normAccount(account) + ":" + dialogId + ":" + messageId;
    }

    /** Normalizes Unix timestamps in seconds or milliseconds to epoch milliseconds. */
    public static long normalizeEpochMillis(long ts) {
        return ColgramHookHandler.normalizeEpochMillis(ts);
    }

    private static boolean isMainThreadSafe() {
        try {
            Looper main = Looper.getMainLooper();
            return main != null && Looper.myLooper() == main;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void startPreloadDeletedCachesAsync() {
        if (closedForReplace || (deletedCachesLoaded && blockedUsersLoaded) || deletedCacheLoadStarted) return;
        synchronized (cacheLoadLock) {
            if (closedForReplace || (deletedCachesLoaded && blockedUsersLoaded) || deletedCacheLoadStarted) return;
            deletedCacheLoadStarted = true;
        }
        Thread t = new Thread(() -> {
            try {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {}
                if (closedForReplace) return;
                ensureBlockedUsersLoadedSync();
                if (closedForReplace) return;
                ensureDeletedCachesLoadedSync();
            } finally {
                synchronized (cacheLoadLock) {
                    if (!(deletedCachesLoaded && blockedUsersLoaded)) {
                        deletedCacheLoadStarted = false;
                    }
                }
            }
        }, "colgram-vault-preload");
        t.setDaemon(true);
        t.start();
    }

    private void ensureBlockedUsersLoadedSync() {
        if (blockedUsersLoaded || closedForReplace) return;
        synchronized (LIFECYCLE_LOCK) {
            if (blockedUsersLoaded || closedForReplace) return;
            synchronized (blockedCacheLock) {
                if (blockedUsersLoaded || closedForReplace) return;
                try {
                    SQLiteDatabase db = getReadableDatabase();
                    try (Cursor blockCur = db.query(TABLE_BLOCKED_USERS,
                            new String[]{COL_ACCOUNT, COL_BLOCK_USER_ID, COL_BLOCK_ADDED_AT},
                            null, null, null, null, null)) {
                        if (blockCur != null) {
                            while (blockCur.moveToNext()) {
                                int acc = normAccount(blockCur.getInt(0));
                                long uid = blockCur.getLong(1);
                                long addedAt = blockCur.isNull(2) ? 0L : blockCur.getLong(2);
                                if (uid != 0L) {
                                    String k = accountDialogKey(acc, uid);
                                    blockedUsersCache.add(k);
                                    if (blockedUsersAddedAt != null) {
                                        blockedUsersAddedAt.putIfAbsent(k, addedAt);
                                    }
                                }
                            }
                        }
                    }
                    blockedUsersLoaded = true;
                } catch (Exception ignored) {
                }
            }
        }
    }

    public interface DeletedCacheRefreshListener {
        void onDeletedCacheReady();
    }

    private final java.util.concurrent.CopyOnWriteArrayList<DeletedCacheRefreshListener> deletedCacheListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public void addDeletedCacheRefreshListener(DeletedCacheRefreshListener listener) {
        if (listener != null) {
            deletedCacheListeners.addIfAbsent(listener);
        }
    }

    public void removeDeletedCacheRefreshListener(DeletedCacheRefreshListener listener) {
        if (listener != null) {
            deletedCacheListeners.remove(listener);
        }
    }

    private void notifyDeletedCacheReady() {
        for (DeletedCacheRefreshListener listener : deletedCacheListeners) {
            try {
                listener.onDeletedCacheReady();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Validates messageId for dialogId: positive IDs always valid; negative IDs valid for Secret Chats. */
    public static boolean isValidMessageIdForDialog(long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return false;
        return messageId > 0 || ColgramHookHandler.isEncryptedDialogId(dialogId);
    }

    /**
     * Non-destructively peeks poisoned non-positive message_id tombstones (mid == 0, or mid < 0
     * for non-encrypted dialogs) so every Telegram account database (accounts 0..4) can scrub its
     * own messages_v2 / messages_topics without touching legitimate Secret Chat negative IDs.
     */
    public java.util.List<long[]> peekPoisonedNonPositiveEntries() {
        java.util.List<long[]> poisoned = new java.util.ArrayList<>();
        synchronized (LIFECYCLE_LOCK) {
            if (closedForReplace) return poisoned;
            synchronized (cacheLoadLock) {
                try {
                    SQLiteDatabase db = getReadableDatabase();
                    try (Cursor c = db.query(TABLE_DELETED,
                            new String[]{COL_DEL_DIALOG_ID, COL_DEL_MSG_ID},
                            COL_DEL_MSG_ID + " <= 0",
                            null, null, null, null)) {
                        while (c != null && c.moveToNext()) {
                            long did = c.getLong(0);
                            int mid = c.getInt(1);
                            if (!isValidMessageIdForDialog(did, mid)) {
                                poisoned.add(new long[]{did, mid});
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return poisoned;
    }

    /** Deletes poisoned non-positive tombstones from TABLE_DELETED while preserving Secret Chat negative IDs. */
    public void purgePoisonedNonPositiveEntries() {
        synchronized (LIFECYCLE_LOCK) {
            if (closedForReplace) return;
            synchronized (cacheLoadLock) {
                try {
                    SQLiteDatabase db = getWritableDatabase();
                    // Encrypted dialog IDs have bit 62 set and bit 63 clear (>= 0x4000000000000000L).
                    db.delete(TABLE_DELETED,
                            COL_DEL_MSG_ID + " = 0 OR (" + COL_DEL_MSG_ID + " < 0 AND " + COL_DEL_DIALOG_ID + " < ?)",
                            new String[]{String.valueOf(0x4000000000000000L)});
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Drains and removes poisoned non-positive message_id tombstones (excluding Secret Chat negative IDs).
     */
    public java.util.List<long[]> drainPoisonedNonPositiveEntries() {
        java.util.List<long[]> poisoned = peekPoisonedNonPositiveEntries();
        if (!poisoned.isEmpty()) {
            purgePoisonedNonPositiveEntries();
        }
        return poisoned;
    }

    private void ensureDeletedCachesLoadedSync() {
        if (deletedCachesLoaded || closedForReplace) return;
        boolean shouldWarmProfiles = false;
        boolean loadedOk = false;
        synchronized (LIFECYCLE_LOCK) {
            if (deletedCachesLoaded || closedForReplace) return;
            synchronized (cacheLoadLock) {
                if (deletedCachesLoaded || closedForReplace) return;
                try {
                SQLiteDatabase db = getReadableDatabase();
                java.util.Map<String, Set<Integer>> tmpMsgs = new ConcurrentHashMap<>();
                Cursor msgCur = db.query(TABLE_DELETED,
                        new String[]{COL_ACCOUNT, COL_DEL_DIALOG_ID, COL_DEL_MSG_ID},
                        null, null, null, null, null);
                if (msgCur != null) {
                    try {
                        while (msgCur.moveToNext()) {
                            int acc = normAccount(msgCur.getInt(0));
                            long did = msgCur.getLong(1);
                            int mid = msgCur.getInt(2);
                            if (!isValidMessageIdForDialog(did, mid)) {
                                continue;
                            }
                            if (!pendingPurgesDuringLoad.isEmpty()
                                    && pendingPurgesDuringLoad.contains(accountMsgKey(acc, did, mid))) {
                                continue;
                            }
                            tmpMsgs.computeIfAbsent(accountDialogKey(acc, did), k -> ConcurrentHashMap.newKeySet()).add(mid);
                            PrimitiveIntSet fastSet = ensureDeletedMessagesFast()[acc].getOrCreate(did, PrimitiveIntSet::new);
                            if (fastSet != null) {
                                fastSet.add(mid);
                                hasAnyDeletedMessages = true;
                            }
                        }
                    } finally {
                        msgCur.close();
                    }
                }
                for (java.util.Map.Entry<String, Set<Integer>> entry : tmpMsgs.entrySet()) {
                    String accDidKey = entry.getKey();
                    Set<Integer> liveSet = deletedMessagesByDialog
                            .computeIfAbsent(accDidKey, k -> ConcurrentHashMap.newKeySet());
                    for (Integer midVal : entry.getValue()) {
                        if (midVal != null && midVal != 0
                                && (pendingPurgesDuringLoad.isEmpty()
                                        || !pendingPurgesDuringLoad.contains(accDidKey + ":" + midVal))) {
                            liveSet.add(midVal);
                        }
                    }
                }

                Set<String> tmpDialogs = ConcurrentHashMap.newKeySet();
                Cursor dlgCur = db.query(TABLE_DELETED_DIALOGS,
                        new String[]{COL_ACCOUNT, COL_DEL_DLG_ID},
                        null, null, null, null, null);
                if (dlgCur != null) {
                    try {
                        while (dlgCur.moveToNext()) {
                            int acc = normAccount(dlgCur.getInt(0));
                            long did = dlgCur.getLong(1);
                            if (did != 0L) {
                                tmpDialogs.add(accountDialogKey(acc, did));
                                ensureDeletedDialogsFast()[acc].add(did);
                                hasAnyDeletedDialogs = true;
                            }
                        }
                    } finally {
                        dlgCur.close();
                    }
                }
                deletedDialogsCache.addAll(tmpDialogs);

                // Preload collapsed spam pings for O(1) UI bind check and seed exact row count.
                int loadedSpamCount = 0;
                try (Cursor spamCur = db.query(TABLE_COLLAPSED_SPAM,
                        new String[]{COL_ACCOUNT, COL_SPAM_DIALOG_ID, COL_SPAM_MSG_ID, COL_SPAM_REASON},
                        null, null, null, null, null)) {
                    while (spamCur != null && spamCur.moveToNext()) {
                        loadedSpamCount++;
                        int acc = normAccount(spamCur.getInt(0));
                        long sd = spamCur.getLong(1);
                        int sm = spamCur.getInt(2);
                        String sr = spamCur.isNull(3) ? "spam" : spamCur.getString(3);
                        if (sd != 0L && sm != 0) {
                            collapsedSpamByDialog
                                    .computeIfAbsent(accountDialogKey(acc, sd), k -> new ConcurrentHashMap<>())
                                    .put(sm, sr);
                            PrimitiveIntObjMap<String> fastSpam =
                                    ensureCollapsedSpamFast()[acc].getOrCreate(sd, PrimitiveIntObjMap::new);
                            if (fastSpam != null) {
                                fastSpam.put(sm, sr);
                                hasAnyCollapsedSpam = true;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                collapsedSpamRowCount.compareAndSet(-1, loadedSpamCount);

                // Preload Shadow Micro-Vault preview paths using single directory-list HashSet checks
                // instead of up to 15,000 individual File.isFile() stat() syscalls, and clear stale rows in 1 tx.
                java.util.List<long[]> stalePreviews = null;
                java.util.HashMap<String, java.util.HashSet<String>> dirListingCache = new java.util.HashMap<>(4);
                try (Cursor shadowCur = db.query(TABLE_SHADOW_MESSAGES,
                        new String[]{COL_ACCOUNT, COL_SHADOW_DIALOG_ID, COL_SHADOW_MSG_ID, COL_SHADOW_PREVIEW_PATH},
                        COL_SHADOW_PREVIEW_PATH + " IS NOT NULL AND " + COL_SHADOW_PREVIEW_PATH + " != ''",
                        null, null, null, null)) {
                    while (shadowCur != null && shadowCur.moveToNext()) {
                        int acc = normAccount(shadowCur.getInt(0));
                        long xd = shadowCur.getLong(1);
                        int xm = shadowCur.getInt(2);
                        String xp = shadowCur.getString(3);
                        if (xd != 0L && xm != 0 && xp != null && !xp.isEmpty()) {
                            boolean existsOnDisk = false;
                            int sep = Math.max(xp.lastIndexOf('/'), xp.lastIndexOf('\\'));
                            if (sep > 0 && sep + 1 < xp.length()) {
                                String dirPath = xp.substring(0, sep);
                                String fileName = xp.substring(sep + 1);
                                java.util.HashSet<String> names = dirListingCache.get(dirPath);
                                if (names == null) {
                                    names = new java.util.HashSet<>();
                                    String[] listed = new java.io.File(dirPath).list();
                                    if (listed != null) {
                                        for (int li = 0; li < listed.length; li++) {
                                            if (listed[li] != null) names.add(listed[li]);
                                        }
                                    }
                                    dirListingCache.put(dirPath, names);
                                }
                                existsOnDisk = names.contains(fileName);
                            } else {
                                existsOnDisk = new java.io.File(xp).isFile();
                            }
                            if (existsOnDisk) {
                                putShadowPreviewRam(acc, xd, xm, xp);
                            } else {
                                if (stalePreviews == null) stalePreviews = new ArrayList<>();
                                stalePreviews.add(new long[]{acc, xd, xm});
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (stalePreviews != null && !stalePreviews.isEmpty()) {
                    clearShadowPreviewPathsBatch(stalePreviews);
                }

                pendingPurgesDuringLoad.clear();
                deletedCachesLoaded = true;
                loadedOk = true;
                shouldWarmProfiles = true;
            } catch (Exception e) {
                deletedCacheLoadStarted = false;
                try {
                    android.util.Log.w("ColgramDatabase", "ensureDeletedCachesLoadedSync retryable failure", e);
                } catch (Throwable ignored) {
                }
            }
            }
        }
        if (loadedOk && !closedForReplace) {
            notifyDeletedCacheReady();
        }
        if (shouldWarmProfiles && !closedForReplace && !isMainThreadSafe()) {
            preloadLatestProfilesOffThread();
        }
    }

    private void prepareCacheForLookup() {
        if (deletedCachesLoaded) return;
        // Never block the main/UI thread on SQLite during ChatMessageCell/DialogCell bind/draw.
        if (isMainThreadSafe()) {
            startPreloadDeletedCachesAsync();
        } else {
            ensureDeletedCachesLoadedSync();
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        try {
            db.execSQL("PRAGMA auto_vacuum = INCREMENTAL;");
        } catch (Throwable ignored) {}
        // Table storing IDs of deleted messages
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_DELETED + " ("
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_DEL_DIALOG_ID + " INTEGER, "
                + COL_DEL_MSG_ID + " INTEGER, "
                + COL_DEL_TIMESTAMP + " INTEGER, "
                + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_DEL_DIALOG_ID + ", " + COL_DEL_MSG_ID + ")"
                + ");");

        // Table storing prior versions of edited messages
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_EDITS + " ("
                + COL_EDIT_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_EDIT_DIALOG_ID + " INTEGER, "
                + COL_EDIT_MSG_ID + " INTEGER, "
                + COL_EDIT_TIMESTAMP + " INTEGER, "
                + COL_EDIT_PREV_TEXT + " TEXT, "
                + COL_EDIT_ENTITIES + " TEXT"
                + ");");

        // Covering index for fast lookup + newest-row ORDER BY id DESC without table scan/sort
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_edits_lookup ON " + TABLE_EDITS
                + " (" + COL_ACCOUNT + ", " + COL_EDIT_DIALOG_ID + ", " + COL_EDIT_MSG_ID + ", " + COL_EDIT_ID + ");");

        // Users whose group pings should not reach this device at all.
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_BLOCKED_USERS + " ("
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_BLOCK_USER_ID + " INTEGER, "
                + COL_BLOCK_ADDED_AT + " INTEGER, "
                + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_BLOCK_USER_ID + ")"
                + ");");

        // Media revisions of an edited message (photo/video/document replacement).
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_MEDIA + " ("
                + COL_MEDIA_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_MEDIA_DIALOG_ID + " INTEGER, "
                + COL_MEDIA_MSG_ID + " INTEGER, "
                + COL_MEDIA_TIMESTAMP + " INTEGER, "
                + COL_MEDIA_TYPE + " INTEGER, "
                + COL_MEDIA_PATH + " TEXT, "
                + COL_MEDIA_FILE_NAME + " TEXT, "
                + COL_MEDIA_SIZE + " INTEGER, "
                + COL_MEDIA_MIME + " TEXT, "
                + COL_MEDIA_REMOTE_ID + " INTEGER, "
                + COL_MEDIA_TL + " TEXT"
                + ");");

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_lookup ON " + TABLE_MEDIA
                + " (" + COL_ACCOUNT + ", " + COL_MEDIA_DIALOG_ID + ", " + COL_MEDIA_MSG_ID + ", " + COL_MEDIA_ID + ");");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_local_path ON " + TABLE_MEDIA
                + " (" + COL_MEDIA_PATH + ");");

        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_DELETED_DIALOGS + " ("
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_DEL_DLG_ID + " INTEGER, "
                + COL_DEL_DLG_TIMESTAMP + " INTEGER, "
                + COL_DEL_DLG_TITLE + " TEXT, "
                + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_DEL_DLG_ID + ")"
                + ");");

        createV7Tables(db);
        createV10Tables(db);
    }

    private static void createV10Tables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_PROFILE_HISTORY + " ("
                + COL_PROF_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_PROF_PEER_ID + " INTEGER NOT NULL, "
                + COL_PROF_NAME + " TEXT, "
                + COL_PROF_USERNAME + " TEXT, "
                + COL_PROF_ABOUT + " TEXT, "
                + COL_PROF_PHOTO_ID + " INTEGER NOT NULL DEFAULT 0, "
                + COL_PROF_CAPTURED_AT + " INTEGER NOT NULL"
                + ");");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_profile_history_lookup ON " + TABLE_PROFILE_HISTORY
                + " (" + COL_ACCOUNT + ", " + COL_PROF_PEER_ID + ", " + COL_PROF_ID + ");");
    }

    private static void createV7Tables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_COLLAPSED_SPAM + " ("
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_SPAM_DIALOG_ID + " INTEGER, "
                + COL_SPAM_MSG_ID + " INTEGER, "
                + COL_SPAM_SENDER_ID + " INTEGER, "
                + COL_SPAM_REASON + " TEXT, "
                + COL_SPAM_AT + " INTEGER, "
                + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_SPAM_DIALOG_ID + ", " + COL_SPAM_MSG_ID + ")"
                + ");");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_collapsed_spam_at ON " + TABLE_COLLAPSED_SPAM
                + " (" + COL_SPAM_AT + ");");

        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_SHADOW_MESSAGES + " ("
                + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                + COL_SHADOW_DIALOG_ID + " INTEGER, "
                + COL_SHADOW_MSG_ID + " INTEGER, "
                + COL_SHADOW_SENDER_ID + " INTEGER, "
                + COL_SHADOW_DATE_SEC + " INTEGER, "
                + COL_SHADOW_MEDIA_TYPE + " INTEGER, "
                + COL_SHADOW_MEDIA_SIZE + " INTEGER, "
                + COL_SHADOW_META_ZLIB + " BLOB, "
                + COL_SHADOW_PREVIEW_PATH + " TEXT, "
                + COL_SHADOW_DEHYDRATED + " INTEGER DEFAULT 0, "
                + COL_SHADOW_CAPTURED_AT + " INTEGER, "
                + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_SHADOW_DIALOG_ID + ", " + COL_SHADOW_MSG_ID + ")"
                + ");");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_shadow_captured_at ON " + TABLE_SHADOW_MESSAGES
                + " (" + COL_SHADOW_CAPTURED_AT + ");");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // v1 -> v2: per-user notification blocks
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_BLOCKED_USERS + " ("
                    + COL_BLOCK_USER_ID + " INTEGER PRIMARY KEY, "
                    + COL_BLOCK_ADDED_AT + " INTEGER"
                    + ");");
        }
        // v2 -> v3: media revision history for edited messages
        if (oldVersion < 3) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_MEDIA + " ("
                    + COL_MEDIA_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + COL_MEDIA_DIALOG_ID + " INTEGER, "
                    + COL_MEDIA_MSG_ID + " INTEGER, "
                    + COL_MEDIA_TIMESTAMP + " INTEGER, "
                    + COL_MEDIA_TYPE + " INTEGER, "
                    + COL_MEDIA_PATH + " TEXT, "
                    + COL_MEDIA_FILE_NAME + " TEXT, "
                    + COL_MEDIA_SIZE + " INTEGER, "
                    + COL_MEDIA_MIME + " TEXT, "
                    + COL_MEDIA_REMOTE_ID + " INTEGER"
                    + ");");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_lookup ON " + TABLE_MEDIA
                    + " (" + COL_MEDIA_DIALOG_ID + ", " + COL_MEDIA_MSG_ID + ", " + COL_MEDIA_ID + ");");
        }
        // v3 -> v4: retained deleted/cleared dialogs
        if (oldVersion < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_DELETED_DIALOGS + " ("
                    + COL_DEL_DLG_ID + " INTEGER PRIMARY KEY, "
                    + COL_DEL_DLG_TIMESTAMP + " INTEGER, "
                    + COL_DEL_DLG_TITLE + " TEXT"
                    + ");");
        }
        // v4 -> v5: store Telegram entities (custom emoji + formatting) with each text edit revision
        if (oldVersion < 5) {
            try {
                db.execSQL("ALTER TABLE " + TABLE_EDITS + " ADD COLUMN " + COL_EDIT_ENTITIES + " TEXT");
            } catch (Exception ignored) {}
        }
        // v5 -> v6: covering indices (dialog_id, message_id, id) on TABLE_EDITS and TABLE_MEDIA
        if (oldVersion < 6) {
            try {
                db.execSQL("DROP INDEX IF EXISTS idx_edits_lookup;");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_edits_lookup ON " + TABLE_EDITS
                        + " (" + COL_EDIT_DIALOG_ID + ", " + COL_EDIT_MSG_ID + ", " + COL_EDIT_ID + ");");
                db.execSQL("DROP INDEX IF EXISTS idx_media_lookup;");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_lookup ON " + TABLE_MEDIA
                        + " (" + COL_MEDIA_DIALOG_ID + ", " + COL_MEDIA_MSG_ID + ", " + COL_MEDIA_ID + ");");
            } catch (Exception ignored) {}
        }
        // v6 -> v7: collapsed_spam_messages + Lazy Shadow Vault shadow_messages
        if (oldVersion < 7) {
            createV7Tables(db);
        }
        // v7 -> v8: serialized TLRPC.MessageMedia (media_tl) on media_revisions for hot/on-demand recovery
        if (oldVersion < 8) {
            ensureColumnExists(db, TABLE_MEDIA, COL_MEDIA_TL, "TEXT");
        }
        // v8 -> v9: strict per-account isolation across all 7 vault tables (CG28)
        if (oldVersion < 9) {
            migrateToV9AccountScoped(db);
        }
        // v9 -> v10: peer profile change history table (name/username/about/avatar)
        if (oldVersion < 10) {
            createV10Tables(db);
        }
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_local_path ON " + TABLE_MEDIA
                    + " (" + COL_MEDIA_PATH + ");");
            mediaLocalPathIndexEnsured = true;
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        try {
            android.util.Log.w("ColgramDatabase",
                    "onDowngrade " + oldVersion + " -> " + newVersion + "; preserving existing vault tables");
        } catch (Throwable ignored) {}
        if (db == null || db.isReadOnly()) {
            return;
        }
        try {
            onCreate(db);
        } catch (Throwable ignored) {}
    }

    private static boolean tableExists(SQLiteDatabase db, String table) {
        if (db == null || table == null) return false;
        try (Cursor c = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1",
                new String[]{table})) {
            return c != null && c.moveToFirst();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String column) {
        if (db == null || table == null || column == null) return false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            if (c != null) {
                int nameIdx = c.getColumnIndex("name");
                while (c.moveToNext()) {
                    if (nameIdx >= 0 && column.equalsIgnoreCase(c.getString(nameIdx))) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void ensureColumnExists(SQLiteDatabase db, String table, String column, String sqlType) {
        if (db == null) return;
        if (!hasColumn(db, table, column)) {
            try {
                db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column + " " + sqlType);
            } catch (Throwable ignored) {}
        }
    }

    private static void migrateToV9AccountScoped(SQLiteDatabase db) {
        if (db == null) return;
        // 1. deleted_messages: rebuild PK -> (account, dialog_id, message_id)
        if (tableExists(db, TABLE_DELETED) && !hasColumn(db, TABLE_DELETED, COL_ACCOUNT)) {
            try {
                db.execSQL("DROP TABLE IF EXISTS deleted_messages_v9_tmp;");
                db.execSQL("CREATE TABLE deleted_messages_v9_tmp ("
                        + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + COL_DEL_DIALOG_ID + " INTEGER, "
                        + COL_DEL_MSG_ID + " INTEGER, "
                        + COL_DEL_TIMESTAMP + " INTEGER, "
                        + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_DEL_DIALOG_ID + ", " + COL_DEL_MSG_ID + "));");
                db.execSQL("INSERT OR IGNORE INTO deleted_messages_v9_tmp ("
                        + COL_ACCOUNT + ", " + COL_DEL_DIALOG_ID + ", " + COL_DEL_MSG_ID + ", " + COL_DEL_TIMESTAMP
                        + ") SELECT 0, " + COL_DEL_DIALOG_ID + ", " + COL_DEL_MSG_ID + ", " + COL_DEL_TIMESTAMP
                        + " FROM " + TABLE_DELETED + ";");
                db.execSQL("DROP TABLE " + TABLE_DELETED + ";");
                db.execSQL("ALTER TABLE deleted_messages_v9_tmp RENAME TO " + TABLE_DELETED + ";");
            } catch (Throwable ignored) {}
        }
        // 2. deleted_dialogs: rebuild PK -> (account, dialog_id)
        if (tableExists(db, TABLE_DELETED_DIALOGS) && !hasColumn(db, TABLE_DELETED_DIALOGS, COL_ACCOUNT)) {
            try {
                db.execSQL("DROP TABLE IF EXISTS deleted_dialogs_v9_tmp;");
                db.execSQL("CREATE TABLE deleted_dialogs_v9_tmp ("
                        + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + COL_DEL_DLG_ID + " INTEGER, "
                        + COL_DEL_DLG_TIMESTAMP + " INTEGER, "
                        + COL_DEL_DLG_TITLE + " TEXT, "
                        + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_DEL_DLG_ID + "));");
                db.execSQL("INSERT OR IGNORE INTO deleted_dialogs_v9_tmp ("
                        + COL_ACCOUNT + ", " + COL_DEL_DLG_ID + ", " + COL_DEL_DLG_TIMESTAMP + ", " + COL_DEL_DLG_TITLE
                        + ") SELECT 0, " + COL_DEL_DLG_ID + ", " + COL_DEL_DLG_TIMESTAMP + ", " + COL_DEL_DLG_TITLE
                        + " FROM " + TABLE_DELETED_DIALOGS + ";");
                db.execSQL("DROP TABLE " + TABLE_DELETED_DIALOGS + ";");
                db.execSQL("ALTER TABLE deleted_dialogs_v9_tmp RENAME TO " + TABLE_DELETED_DIALOGS + ";");
            } catch (Throwable ignored) {}
        }
        // 3. blocked_notify_users: rebuild PK -> (account, user_id)
        if (tableExists(db, TABLE_BLOCKED_USERS) && !hasColumn(db, TABLE_BLOCKED_USERS, COL_ACCOUNT)) {
            try {
                db.execSQL("DROP TABLE IF EXISTS blocked_notify_users_v9_tmp;");
                db.execSQL("CREATE TABLE blocked_notify_users_v9_tmp ("
                        + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + COL_BLOCK_USER_ID + " INTEGER, "
                        + COL_BLOCK_ADDED_AT + " INTEGER, "
                        + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_BLOCK_USER_ID + "));");
                db.execSQL("INSERT OR IGNORE INTO blocked_notify_users_v9_tmp ("
                        + COL_ACCOUNT + ", " + COL_BLOCK_USER_ID + ", " + COL_BLOCK_ADDED_AT
                        + ") SELECT 0, " + COL_BLOCK_USER_ID + ", " + COL_BLOCK_ADDED_AT
                        + " FROM " + TABLE_BLOCKED_USERS + ";");
                db.execSQL("DROP TABLE " + TABLE_BLOCKED_USERS + ";");
                db.execSQL("ALTER TABLE blocked_notify_users_v9_tmp RENAME TO " + TABLE_BLOCKED_USERS + ";");
            } catch (Throwable ignored) {}
        }
        // 4. message_edits: add account column + update covering index
        if (tableExists(db, TABLE_EDITS)) {
            ensureColumnExists(db, TABLE_EDITS, COL_ACCOUNT, "INTEGER NOT NULL DEFAULT 0");
            try {
                db.execSQL("DROP INDEX IF EXISTS idx_edits_lookup;");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_edits_lookup ON " + TABLE_EDITS
                        + " (" + COL_ACCOUNT + ", " + COL_EDIT_DIALOG_ID + ", " + COL_EDIT_MSG_ID + ", " + COL_EDIT_ID + ");");
            } catch (Throwable ignored) {}
        }
        // 5. media_revisions: add account column + update covering index
        if (tableExists(db, TABLE_MEDIA)) {
            ensureColumnExists(db, TABLE_MEDIA, COL_ACCOUNT, "INTEGER NOT NULL DEFAULT 0");
            try {
                db.execSQL("DROP INDEX IF EXISTS idx_media_lookup;");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_media_lookup ON " + TABLE_MEDIA
                        + " (" + COL_ACCOUNT + ", " + COL_MEDIA_DIALOG_ID + ", " + COL_MEDIA_MSG_ID + ", " + COL_MEDIA_ID + ");");
            } catch (Throwable ignored) {}
        }
        // 6. collapsed_spam_messages: rebuild PK -> (account, dialog_id, message_id)
        if (tableExists(db, TABLE_COLLAPSED_SPAM) && !hasColumn(db, TABLE_COLLAPSED_SPAM, COL_ACCOUNT)) {
            try {
                db.execSQL("DROP TABLE IF EXISTS collapsed_spam_messages_v9_tmp;");
                db.execSQL("CREATE TABLE collapsed_spam_messages_v9_tmp ("
                        + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + COL_SPAM_DIALOG_ID + " INTEGER, "
                        + COL_SPAM_MSG_ID + " INTEGER, "
                        + COL_SPAM_SENDER_ID + " INTEGER, "
                        + COL_SPAM_REASON + " TEXT, "
                        + COL_SPAM_AT + " INTEGER, "
                        + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_SPAM_DIALOG_ID + ", " + COL_SPAM_MSG_ID + "));");
                db.execSQL("INSERT OR IGNORE INTO collapsed_spam_messages_v9_tmp ("
                        + COL_ACCOUNT + ", " + COL_SPAM_DIALOG_ID + ", " + COL_SPAM_MSG_ID + ", "
                        + COL_SPAM_SENDER_ID + ", " + COL_SPAM_REASON + ", " + COL_SPAM_AT
                        + ") SELECT 0, " + COL_SPAM_DIALOG_ID + ", " + COL_SPAM_MSG_ID + ", "
                        + COL_SPAM_SENDER_ID + ", " + COL_SPAM_REASON + ", " + COL_SPAM_AT
                        + " FROM " + TABLE_COLLAPSED_SPAM + ";");
                db.execSQL("DROP TABLE " + TABLE_COLLAPSED_SPAM + ";");
                db.execSQL("ALTER TABLE collapsed_spam_messages_v9_tmp RENAME TO " + TABLE_COLLAPSED_SPAM + ";");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_collapsed_spam_at ON " + TABLE_COLLAPSED_SPAM
                        + " (" + COL_SPAM_AT + ");");
            } catch (Throwable ignored) {}
        }
        // 7. shadow_messages: rebuild PK -> (account, dialog_id, message_id)
        if (tableExists(db, TABLE_SHADOW_MESSAGES) && !hasColumn(db, TABLE_SHADOW_MESSAGES, COL_ACCOUNT)) {
            try {
                db.execSQL("DROP TABLE IF EXISTS shadow_messages_v9_tmp;");
                db.execSQL("CREATE TABLE shadow_messages_v9_tmp ("
                        + COL_ACCOUNT + " INTEGER NOT NULL DEFAULT 0, "
                        + COL_SHADOW_DIALOG_ID + " INTEGER, "
                        + COL_SHADOW_MSG_ID + " INTEGER, "
                        + COL_SHADOW_SENDER_ID + " INTEGER, "
                        + COL_SHADOW_DATE_SEC + " INTEGER, "
                        + COL_SHADOW_MEDIA_TYPE + " INTEGER, "
                        + COL_SHADOW_MEDIA_SIZE + " INTEGER, "
                        + COL_SHADOW_META_ZLIB + " BLOB, "
                        + COL_SHADOW_PREVIEW_PATH + " TEXT, "
                        + COL_SHADOW_DEHYDRATED + " INTEGER DEFAULT 0, "
                        + COL_SHADOW_CAPTURED_AT + " INTEGER, "
                        + "PRIMARY KEY (" + COL_ACCOUNT + ", " + COL_SHADOW_DIALOG_ID + ", " + COL_SHADOW_MSG_ID + "));");
                db.execSQL("INSERT OR IGNORE INTO shadow_messages_v9_tmp ("
                        + COL_ACCOUNT + ", " + COL_SHADOW_DIALOG_ID + ", " + COL_SHADOW_MSG_ID + ", "
                        + COL_SHADOW_SENDER_ID + ", " + COL_SHADOW_DATE_SEC + ", " + COL_SHADOW_MEDIA_TYPE + ", "
                        + COL_SHADOW_MEDIA_SIZE + ", " + COL_SHADOW_META_ZLIB + ", " + COL_SHADOW_PREVIEW_PATH + ", "
                        + COL_SHADOW_DEHYDRATED + ", " + COL_SHADOW_CAPTURED_AT
                        + ") SELECT 0, " + COL_SHADOW_DIALOG_ID + ", " + COL_SHADOW_MSG_ID + ", "
                        + COL_SHADOW_SENDER_ID + ", " + COL_SHADOW_DATE_SEC + ", " + COL_SHADOW_MEDIA_TYPE + ", "
                        + COL_SHADOW_MEDIA_SIZE + ", " + COL_SHADOW_META_ZLIB + ", " + COL_SHADOW_PREVIEW_PATH + ", "
                        + COL_SHADOW_DEHYDRATED + ", " + COL_SHADOW_CAPTURED_AT
                        + " FROM " + TABLE_SHADOW_MESSAGES + ";");
                db.execSQL("DROP TABLE " + TABLE_SHADOW_MESSAGES + ";");
                db.execSQL("ALTER TABLE shadow_messages_v9_tmp RENAME TO " + TABLE_SHADOW_MESSAGES + ";");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_shadow_captured_at ON " + TABLE_SHADOW_MESSAGES
                        + " (" + COL_SHADOW_CAPTURED_AT + ");");
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Suppress notifications originating from this user id.
     *
     * Applies to pings in groups and channels: the message is still delivered and readable
     * on opening the chat, it is only kept quiet — no notification, no badge, no sound.
     */
    public void blockNotificationsFrom(long userId) {
        blockNotificationsFrom(0, userId);
    }

    public void blockNotificationsFrom(int account, long userId) {
        if (userId == 0) return;
        blockNotificationsFromMemoryOnly(account, userId);
        blockNotificationsFromDiskOnly(account, userId);
    }

    public void blockNotificationsFromMemoryOnly(int account, long userId) {
        if (userId == 0) return;
        String k = accountDialogKey(account, userId);
        blockedUsersCache.add(k);
        if (blockedUsersAddedAt != null) {
            blockedUsersAddedAt.put(k, System.currentTimeMillis());
        }
    }

    public void blockNotificationsFromDiskOnly(int account, long userId) {
        if (userId == 0) return;
        int acc = normAccount(account);
        synchronized (blockedCacheLock) {
            runWithDbRetry("db_block_notify", () -> {
                SQLiteDatabase db = getWritableDatabase();
                ContentValues values = new ContentValues();
                values.put(COL_ACCOUNT, acc);
                values.put(COL_BLOCK_USER_ID, userId);
                values.put(COL_BLOCK_ADDED_AT, System.currentTimeMillis());
                db.insertWithOnConflict(TABLE_BLOCKED_USERS, null, values, SQLiteDatabase.CONFLICT_REPLACE);
                return Boolean.TRUE;
            }, Boolean.FALSE);
        }
    }

    public void unblockNotificationsFrom(long userId) {
        unblockNotificationsFrom(0, userId);
    }

    public void unblockNotificationsFrom(int account, long userId) {
        if (userId == 0) return;
        unblockNotificationsFromMemoryOnly(account, userId);
        unblockNotificationsFromDiskOnly(account, userId);
    }

    public void unblockNotificationsFromMemoryOnly(int account, long userId) {
        if (userId == 0) return;
        String k = accountDialogKey(account, userId);
        blockedUsersCache.remove(k);
        if (blockedUsersAddedAt != null) {
            blockedUsersAddedAt.remove(k);
        }
    }

    public void unblockNotificationsFromDiskOnly(int account, long userId) {
        if (userId == 0) return;
        int acc = normAccount(account);
        synchronized (blockedCacheLock) {
            runWithDbRetry("db_unblock_notify", () -> {
                getWritableDatabase().delete(TABLE_BLOCKED_USERS,
                        COL_ACCOUNT + "=? AND " + COL_BLOCK_USER_ID + "=?",
                        new String[]{String.valueOf(acc), String.valueOf(userId)});
                return Boolean.TRUE;
            }, Boolean.FALSE);
        }
    }

    public boolean isNotificationsBlockedFrom(long userId) {
        return isNotificationsBlockedFrom(0, userId);
    }

    public boolean isNotificationsBlockedFrom(int account, long userId) {
        if (userId == 0) return false;
        if (!blockedUsersLoaded) {
            if (isMainThreadSafe()) {
                startPreloadDeletedCachesAsync();
            } else {
                ensureBlockedUsersLoadedSync();
            }
        }
        return blockedUsersCache.contains(accountDialogKey(account, userId));
    }

    public List<Long> getBlockedNotifyUsers() {
        return getBlockedNotifyUsers(0);
    }

    public List<Long> getBlockedNotifyUsers(int account) {
        if (!blockedUsersLoaded) {
            if (isMainThreadSafe()) {
                startPreloadDeletedCachesAsync();
            } else {
                ensureBlockedUsersLoadedSync();
            }
        }
        String prefix = normAccount(account) + ":";
        List<long[]> entries = new ArrayList<>();
        for (String key : blockedUsersCache) {
            if (key == null || !key.startsWith(prefix)) continue;
            try {
                long uid = Long.parseLong(key.substring(prefix.length()));
                if (uid != 0L) {
                    Long tsObj = blockedUsersAddedAt != null ? blockedUsersAddedAt.get(key) : null;
                    entries.add(new long[]{uid, tsObj == null ? 0L : tsObj.longValue()});
                }
            } catch (NumberFormatException ignored) {}
        }
        if (entries.isEmpty()) {
            return new ArrayList<>();
        }
        entries.sort((a, b) -> {
            int cmp = Long.compare(a[1], b[1]);
            return cmp != 0 ? cmp : Long.compare(a[0], b[0]);
        });
        List<Long> out = new ArrayList<>(entries.size());
        for (long[] pair : entries) {
            out.add(pair[0]);
        }
        return out;
    }

    /**
     * Records a message as deleted by the other party.
     * Requires a concrete non-zero dialogId so tombstones never leak across private chats / Saved Messages.
     */
    public void markMessageDeleted(long dialogId, int messageId) {
        markMessageDeleted(0, dialogId, messageId);
    }

    public void markMessageDeleted(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        markMessageDeletedMemoryOnly(account, dialogId, messageId);
        markMessageDeletedDiskOnly(account, dialogId, messageId);
    }

    public void markMessageDeletedMemoryOnly(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        int acc = normAccount(account);
        PrimitiveIntSet fastSet = ensureDeletedMessagesFast()[acc].getOrCreate(dialogId, PrimitiveIntSet::new);
        if (fastSet != null) {
            fastSet.add(messageId);
            hasAnyDeletedMessages = true;
        }
        deletedMessagesByDialog
                .computeIfAbsent(accountDialogKey(acc, dialogId), k -> ConcurrentHashMap.newKeySet())
                .add(messageId);
    }

    public void markMessageDeletedDiskOnly(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        int acc = normAccount(account);
        runWithDbRetry("db_mark_msg_deleted", () -> {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put(COL_ACCOUNT, acc);
            values.put(COL_DEL_DIALOG_ID, dialogId);
            values.put(COL_DEL_MSG_ID, messageId);
            values.put(COL_DEL_TIMESTAMP, System.currentTimeMillis());
            db.insertWithOnConflict(TABLE_DELETED, null, values, SQLiteDatabase.CONFLICT_IGNORE);
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    @FunctionalInterface
    private interface DbAction<T> {
        T run() throws Exception;
    }

    private static boolean isRetryableSqliteFailure(Throwable t) {
        if (t == null) return false;
        if (t instanceof android.database.sqlite.SQLiteDatabaseLockedException
                || t instanceof android.database.sqlite.SQLiteTableLockedException) {
            return true;
        }
        String clsName = t.getClass().getSimpleName();
        if (clsName != null && (clsName.contains("Locked") || clsName.contains("Busy"))) {
            return true;
        }
        String msg = t.getMessage();
        if (msg != null) {
            String lower = msg.toLowerCase(java.util.Locale.ROOT);
            return lower.contains("locked") || lower.contains("busy");
        }
        return false;
    }

    private static boolean retrySleepWithBackoff(long delayMs) {
        if (isMainThreadSafe()) {
            return false;
        }
        if (delayMs <= 0L) {
            return true;
        }
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private <T> T runWithDbRetry(String errorTag, DbAction<T> action, T fallback) {
        Throwable lastErr = null;
        long[] schedule = DB_RETRY_BACKOFF_ACTIVE_MS;
        int maxAttempts = Math.min(MAX_DB_RETRY_ATTEMPTS, schedule.length);
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                return action.run();
            } catch (Throwable t) {
                lastErr = t;
                boolean canRetry = (attempt + 1 < maxAttempts)
                        && (isRetryableSqliteFailure(t) || attempt == 0)
                        && retrySleepWithBackoff(schedule[attempt]);
                if (!canRetry) {
                    break;
                }
            }
        }
        if (lastErr != null) {
            ColgramCrashGuard.recordNonFatal(errorTag, lastErr);
        }
        return fallback;
    }

    /** Pure-JVM testable exponential-backoff retry executor (default 3 attempts: 15/40/100ms, never sleeps on main thread). */
    static <T> T executeWithBackoffForTest(long[] backoffsMs, java.util.concurrent.Callable<T> action) throws Exception {
        long[] schedule = (backoffsMs != null && backoffsMs.length > 0) ? backoffsMs : DB_RETRY_BACKOFF_ACTIVE_MS;
        Exception lastErr = null;
        for (int attempt = 0; attempt < schedule.length; attempt++) {
            try {
                return action.call();
            } catch (Exception e) {
                lastErr = e;
                boolean canRetry = (attempt + 1 < schedule.length)
                        && isRetryableSqliteFailure(e)
                        && retrySleepWithBackoff(schedule[attempt]);
                if (!canRetry) {
                    throw e;
                }
            }
        }
        if (lastErr != null) throw lastErr;
        return null;
    }

    /** Worst-case off-UI retry ceiling in milliseconds (busy_timeout * attempts + backoff sleeps). */
    static long worstCaseDbRetryCeilingMsForTest() {
        int attempts = Math.min(MAX_DB_RETRY_ATTEMPTS, DB_RETRY_BACKOFF_ACTIVE_MS.length);
        long total = (long) attempts * SQLITE_BUSY_TIMEOUT_MS;
        for (int i = 0; i < attempts - 1; i++) {
            total += DB_RETRY_BACKOFF_ACTIVE_MS[i];
        }
        return total;
    }

    /**
     * Batched insert for recording bulk deleted messages in a single SQLite transaction
     * with a compiled SQLiteStatement.
     */
    public void markMessagesDeleted(long dialogId, Collection<Integer> messageIds) {
        markMessagesDeleted(0, dialogId, messageIds);
    }

    public void markMessagesDeleted(int account, long dialogId, Collection<Integer> messageIds) {
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return;
        if (!markMessagesDeletedMemoryOnly(account, dialogId, messageIds)) return;
        markMessagesDeletedDiskOnly(account, dialogId, messageIds);
    }

    public boolean markMessagesDeletedMemoryOnly(int account, long dialogId, Collection<Integer> messageIds) {
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return false;
        int acc = normAccount(account);
        String accDidKey = accountDialogKey(acc, dialogId);
        Set<Integer> dialogSet = null;
        PrimitiveIntSet fastSet = null;
        boolean hasAny = false;
        for (Integer id : messageIds) {
            if (id == null || !isValidMessageIdForDialog(dialogId, id)) continue;
            if (dialogSet == null) {
                dialogSet = deletedMessagesByDialog.computeIfAbsent(accDidKey, k -> ConcurrentHashMap.newKeySet());
                fastSet = ensureDeletedMessagesFast()[acc].getOrCreate(dialogId, PrimitiveIntSet::new);
            }
            dialogSet.add(id);
            if (fastSet != null) {
                fastSet.add(id);
                hasAnyDeletedMessages = true;
            }
            hasAny = true;
        }
        return hasAny;
    }

    public void markMessagesDeletedDiskOnly(int account, long dialogId, Collection<Integer> messageIds) {
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return;
        int acc = normAccount(account);
        runWithDbRetry("db_mark_msgs_deleted", () -> {
            SQLiteDatabase db = null;
            SQLiteStatement stmt = null;
            boolean inTx = false;
            try {
                db = getWritableDatabase();
                long now = System.currentTimeMillis();
                stmt = db.compileStatement("INSERT OR IGNORE INTO " + TABLE_DELETED + " ("
                        + COL_ACCOUNT + ", " + COL_DEL_DIALOG_ID + ", " + COL_DEL_MSG_ID + ", " + COL_DEL_TIMESTAMP
                        + ") VALUES (?, ?, ?, ?)");
                db.beginTransaction();
                inTx = true;
                for (Integer id : messageIds) {
                    if (id == null || !isValidMessageIdForDialog(dialogId, id)) continue;
                    stmt.clearBindings();
                    stmt.bindLong(1, acc);
                    stmt.bindLong(2, dialogId);
                    stmt.bindLong(3, id);
                    stmt.bindLong(4, now);
                    stmt.executeInsert();
                }
                db.setTransactionSuccessful();
                return Boolean.TRUE;
            } finally {
                if (stmt != null) {
                    try { stmt.close(); } catch (Throwable ignored) {}
                }
                if (db != null && inTx) {
                    try { db.endTransaction(); } catch (Throwable ignored) {}
                }
            }
        }, Boolean.FALSE);
    }

    /** Removes a message from the deleted tombstone cache and DB (e.g. local self-delete or double-delete purge). */
    public void removeMessageDeleted(long dialogId, int messageId) {
        removeMessageDeleted(0, dialogId, messageId);
    }

    public void removeMessageDeleted(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return;
        removeMessageDeletedMemoryOnly(account, dialogId, messageId);
        removeMessageDeletedDiskOnly(account, dialogId, messageId);
    }

    public void removeMessageDeletedMemoryOnly(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return;
        int acc = normAccount(account);
        if (!deletedCachesLoaded && pendingPurgesDuringLoad.size() < MAX_PENDING_PURGES_LOAD) {
            pendingPurgesDuringLoad.add(accountMsgKey(acc, dialogId, messageId));
        }
        PrimitiveLongObjMap<PrimitiveIntSet>[] fastArr = deletedMessagesFast;
        if (fastArr != null) {
            PrimitiveIntSet fastSet = fastArr[acc].get(dialogId);
            if (fastSet != null) {
                fastSet.remove(messageId);
                if (fastSet.isEmpty()) {
                    fastArr[acc].removeIfValue(dialogId, fastSet);
                }
            }
        }
        String key = accountDialogKey(acc, dialogId);
        Set<Integer> dialogSet = deletedMessagesByDialog.get(key);
        if (dialogSet != null) {
            dialogSet.remove(messageId);
            if (dialogSet.isEmpty()) {
                deletedMessagesByDialog.remove(key, dialogSet);
            }
        }
    }

    public void removeMessageDeletedDiskOnly(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return;
        int acc = normAccount(account);
        runWithDbRetry("db_remove_deleted", () -> {
            getWritableDatabase().delete(TABLE_DELETED,
                    COL_ACCOUNT + "=? AND " + COL_DEL_DIALOG_ID + "=? AND " + COL_DEL_MSG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)});
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    /**
     * Permanently removes all local Colgram records (deleted tombstones, edit history, and media
     * revisions) for a batch of messages in one transaction so a user-requested full local delete
     * leaves zero preserved trace in ColgramDatabase.
     */
    public void purgeMessagesCompletely(long dialogId, Collection<Integer> messageIds) {
        purgeMessagesCompletely(0, dialogId, messageIds);
    }

    public void purgeMessagesCompletely(int account, long dialogId, Collection<Integer> messageIds) {
        purgeMessagesMemoryOnly(account, dialogId, messageIds);
        purgeMessagesFromDiskOnly(account, dialogId, messageIds);
    }

    /** Synchronously clears local tombstones from in-memory caches without touching SQLite on caller thread. */
    public void purgeMessagesMemoryOnly(long dialogId, Collection<Integer> messageIds) {
        purgeMessagesMemoryOnly(0, dialogId, messageIds);
    }

    public void purgeMessagesMemoryOnly(int account, long dialogId, Collection<Integer> messageIds) {
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return;
        int acc = normAccount(account);
        String accDidKey = accountDialogKey(acc, dialogId);
        Set<Integer> dialogSet = deletedMessagesByDialog != null ? deletedMessagesByDialog.get(accDidKey) : null;
        PrimitiveLongObjMap<PrimitiveIntSet>[] fastDelArr = deletedMessagesFast;
        PrimitiveIntSet fastDelSet = fastDelArr != null ? fastDelArr[acc].get(dialogId) : null;
        ConcurrentHashMap<Integer, String> spamMap = collapsedSpamByDialog != null ? collapsedSpamByDialog.get(accDidKey) : null;
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastSpamArr = collapsedSpamFast;
        PrimitiveIntObjMap<String> fastSpamMap = fastSpamArr != null ? fastSpamArr[acc].get(dialogId) : null;
        for (Integer id : messageIds) {
            if (id == null || id == 0) continue;
            int mid = id.intValue();
            String msgKey = accountMsgKey(acc, dialogId, mid);
            if (!deletedCachesLoaded && pendingPurgesDuringLoad != null
                    && pendingPurgesDuringLoad.size() < MAX_PENDING_PURGES_LOAD) {
                pendingPurgesDuringLoad.add(msgKey);
            }
            if (dialogSet != null) {
                dialogSet.remove(id);
            }
            if (fastDelSet != null) {
                fastDelSet.remove(mid);
            }
            if (spamMap != null) {
                spamMap.remove(id);
            }
            if (fastSpamMap != null) {
                fastSpamMap.remove(mid);
            }
            removeShadowPreviewRam(acc, dialogId, mid, false);
            if (mediaRevisionProbeCache != null) {
                synchronized (mediaRevisionProbeCache) {
                    mediaRevisionProbeCache.put(msgKey, Boolean.FALSE);
                }
            }
        }
        if (dialogSet != null && dialogSet.isEmpty()) {
            deletedMessagesByDialog.remove(accDidKey, dialogSet);
        }
        if (fastDelSet != null && fastDelSet.isEmpty() && fastDelArr != null) {
            fastDelArr[acc].removeIfValue(dialogId, fastDelSet);
        }
        if (spamMap != null && spamMap.isEmpty()) {
            collapsedSpamByDialog.remove(accDidKey, spamMap);
        }
        if (fastSpamMap != null && fastSpamMap.isEmpty() && fastSpamArr != null) {
            fastSpamArr[acc].removeIfValue(dialogId, fastSpamMap);
        }
    }

    /** Executes SQLite DELETE statements and shadow-preview file cleanup for purged messages; safe on background I/O thread. */
    public void purgeMessagesFromDiskOnly(long dialogId, Collection<Integer> messageIds) {
        purgeMessagesFromDiskOnly(0, dialogId, messageIds);
    }

    public void purgeMessagesFromDiskOnly(int account, long dialogId, Collection<Integer> messageIds) {
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return;
        int acc = normAccount(account);
        List<String> previewPathsToDelete = new ArrayList<>();
        runWithDbRetry("db_purge_disk", () -> {
            previewPathsToDelete.clear();
            SQLiteDatabase db = null;
            SQLiteStatement delStmt = null;
            SQLiteStatement editStmt = null;
            SQLiteStatement mediaStmt = null;
            SQLiteStatement spamStmt = null;
            SQLiteStatement shadowStmt = null;
            boolean inTx = false;
            try {
                db = getWritableDatabase();
                for (Integer id : messageIds) {
                    if (id == null || id == 0) continue;
                    try (Cursor c = db.query(TABLE_SHADOW_MESSAGES,
                            new String[]{COL_SHADOW_PREVIEW_PATH},
                            COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?",
                            new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(id)},
                            null, null, null, "1")) {
                        if (c != null && c.moveToFirst() && !c.isNull(0)) {
                            String p = c.getString(0);
                            if (p != null && !p.isEmpty()) {
                                previewPathsToDelete.add(p);
                            }
                        }
                    } catch (Throwable ignored) {}
                    try (Cursor mc = db.query(TABLE_MEDIA,
                            new String[]{COL_MEDIA_PATH},
                            COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?",
                            new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(id)},
                            null, null, null)) {
                        if (mc != null) {
                            while (mc.moveToNext()) {
                                if (!mc.isNull(0)) {
                                    String mp = mc.getString(0);
                                    if (mp != null && !mp.isEmpty()) {
                                        previewPathsToDelete.add(mp);
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                delStmt = db.compileStatement("DELETE FROM " + TABLE_DELETED + " WHERE "
                        + COL_ACCOUNT + "=? AND " + COL_DEL_DIALOG_ID + "=? AND " + COL_DEL_MSG_ID + "=?");
                editStmt = db.compileStatement("DELETE FROM " + TABLE_EDITS + " WHERE "
                        + COL_ACCOUNT + "=? AND " + COL_EDIT_DIALOG_ID + "=? AND " + COL_EDIT_MSG_ID + "=?");
                mediaStmt = db.compileStatement("DELETE FROM " + TABLE_MEDIA + " WHERE "
                        + COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?");
                spamStmt = db.compileStatement("DELETE FROM " + TABLE_COLLAPSED_SPAM + " WHERE "
                        + COL_ACCOUNT + "=? AND " + COL_SPAM_DIALOG_ID + "=? AND " + COL_SPAM_MSG_ID + "=?");
                shadowStmt = db.compileStatement("DELETE FROM " + TABLE_SHADOW_MESSAGES + " WHERE "
                        + COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?");
                db.beginTransaction();
                inTx = true;
                int spamRemoved = 0;
                int shadowRemoved = 0;
                for (Integer id : messageIds) {
                    if (id == null || id == 0) continue;
                    delStmt.clearBindings();
                    delStmt.bindLong(1, acc);
                    delStmt.bindLong(2, dialogId);
                    delStmt.bindLong(3, id);
                    delStmt.executeUpdateDelete();

                    editStmt.clearBindings();
                    editStmt.bindLong(1, acc);
                    editStmt.bindLong(2, dialogId);
                    editStmt.bindLong(3, id);
                    editStmt.executeUpdateDelete();

                    mediaStmt.clearBindings();
                    mediaStmt.bindLong(1, acc);
                    mediaStmt.bindLong(2, dialogId);
                    mediaStmt.bindLong(3, id);
                    mediaStmt.executeUpdateDelete();

                    spamStmt.clearBindings();
                    spamStmt.bindLong(1, acc);
                    spamStmt.bindLong(2, dialogId);
                    spamStmt.bindLong(3, id);
                    spamRemoved += spamStmt.executeUpdateDelete();

                    shadowStmt.clearBindings();
                    shadowStmt.bindLong(1, acc);
                    shadowStmt.bindLong(2, dialogId);
                    shadowStmt.bindLong(3, id);
                    shadowRemoved += shadowStmt.executeUpdateDelete();
                }
                db.setTransactionSuccessful();
                if (spamRemoved > 0) {
                    int sRem = spamRemoved;
                    collapsedSpamRowCount.updateAndGet(v -> v >= 0 ? Math.max(0, v - sRem) : v);
                }
                if (shadowRemoved > 0) {
                    int shRem = shadowRemoved;
                    shadowRowCount.updateAndGet(v -> v >= 0 ? Math.max(0, v - shRem) : v);
                }
                return Boolean.TRUE;
            } finally {
                if (delStmt != null) try { delStmt.close(); } catch (Throwable ignored) {}
                if (editStmt != null) try { editStmt.close(); } catch (Throwable ignored) {}
                if (mediaStmt != null) try { mediaStmt.close(); } catch (Throwable ignored) {}
                if (spamStmt != null) try { spamStmt.close(); } catch (Throwable ignored) {}
                if (shadowStmt != null) try { shadowStmt.close(); } catch (Throwable ignored) {}
                if (db != null && inTx) try { db.endTransaction(); } catch (Throwable ignored) {}
            }
        }, Boolean.FALSE);
        for (String p : previewPathsToDelete) {
            deleteShadowPreviewFileSafe(p);
        }
    }

    /**
     * Checks if a message was marked as deleted in O(1) memory without blocking the UI thread.
     * Strictly scoped to the exact (account, dialogId, messageId) tuple — never wildcard-matches dialogId=0.
     */
    public boolean isMessageDeleted(long dialogId, int messageId) {
        return isMessageDeleted(0, dialogId, messageId);
    }

    public boolean isMessageDeleted(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return false;
        prepareCacheForLookup();
        // colgram-cg50-db-empty-fastpath (zero-alloc primitive lookup on 120Hz bind/draw)
        if (!hasAnyDeletedMessages) return false;
        PrimitiveLongObjMap<PrimitiveIntSet>[] fastArr = deletedMessagesFast;
        if (fastArr == null) return false;
        PrimitiveIntSet dialogSet = fastArr[normAccount(account)].get(dialogId);
        return dialogSet != null && dialogSet.contains(messageId);
    }

    /** Returns all preserved deleted message IDs for a dialog so SQLite sync/reload never wipes them. */
    public java.util.List<Integer> getDeletedMessageIdsForDialog(long dialogId) {
        return getDeletedMessageIdsForDialog(0, dialogId);
    }

    public java.util.List<Integer> getDeletedMessageIdsForDialog(int account, long dialogId) {
        if (dialogId == 0) return new java.util.ArrayList<>();
        int acc = normAccount(account);
        if (deletedCachesLoaded) {
            if (deletedMessagesByDialog.isEmpty()) return new java.util.ArrayList<>();
            Set<Integer> cached = deletedMessagesByDialog.get(accountDialogKey(acc, dialogId));
            return (cached == null || cached.isEmpty())
                    ? new java.util.ArrayList<>()
                    : new java.util.ArrayList<>(cached);
        }
        java.util.List<Integer> ids = new java.util.ArrayList<>();
        try {
            android.database.Cursor c = getReadableDatabase().query(
                    false,
                    TABLE_DELETED,
                    new String[]{COL_DEL_MSG_ID},
                    COL_ACCOUNT + "=? AND " + COL_DEL_DIALOG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId)},
                    null, null, null, null);
            if (c != null) {
                try {
                    while (c.moveToNext()) {
                        int mid = c.getInt(0);
                        if (isValidMessageIdForDialog(dialogId, mid)) {
                            ids.add(mid);
                        }
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable ignored) {}
        return ids;
    }

    /** Records a dialog whose history was remotely deleted/cleared but preserved locally. */
    public void markDialogDeleted(long dialogId, String title) {
        markDialogDeleted(0, dialogId, title);
    }

    public void markDialogDeleted(int account, long dialogId, String title) {
        if (dialogId == 0) return;
        markDialogDeletedMemoryOnly(account, dialogId, title);
        markDialogDeletedDiskOnly(account, dialogId, title);
    }

    public void markDialogDeletedMemoryOnly(int account, long dialogId, String title) {
        if (dialogId == 0) return;
        int acc = normAccount(account);
        ensureDeletedDialogsFast()[acc].add(dialogId);
        hasAnyDeletedDialogs = true;
        deletedDialogsCache.add(accountDialogKey(acc, dialogId));
    }

    public void markDialogDeletedDiskOnly(int account, long dialogId, String title) {
        if (dialogId == 0) return;
        int acc = normAccount(account);
        runWithDbRetry("db_mark_dlg_deleted", () -> {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put(COL_ACCOUNT, acc);
            values.put(COL_DEL_DLG_ID, dialogId);
            values.put(COL_DEL_DLG_TIMESTAMP, System.currentTimeMillis());
            values.put(COL_DEL_DLG_TITLE, title == null ? "" : title);
            db.insertWithOnConflict(TABLE_DELETED_DIALOGS, null, values, SQLiteDatabase.CONFLICT_REPLACE);
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    /** Clears the preserved-deleted marker from a dialog when the user dismisses it locally. */
    public void clearDialogDeleted(long dialogId) {
        clearDialogDeleted(0, dialogId);
    }

    public void clearDialogDeleted(int account, long dialogId) {
        if (dialogId == 0) return;
        clearDialogDeletedMemoryOnly(account, dialogId);
        clearDialogDeletedDiskOnly(account, dialogId);
    }

    public void clearDialogDeletedMemoryOnly(int account, long dialogId) {
        if (dialogId == 0 || !hasAnyDeletedDialogs) return;
        int acc = normAccount(account);
        PrimitiveLongSet[] fastArr = deletedDialogsFast;
        if (fastArr != null) {
            fastArr[acc].remove(dialogId);
        }
        deletedDialogsCache.remove(accountDialogKey(acc, dialogId));
    }

    public void clearDialogDeletedDiskOnly(int account, long dialogId) {
        if (dialogId == 0) return;
        int acc = normAccount(account);
        runWithDbRetry("db_clear_dlg_deleted", () -> {
            getWritableDatabase().delete(TABLE_DELETED_DIALOGS,
                    COL_ACCOUNT + "=? AND " + COL_DEL_DLG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId)});
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    /** Returns true if this dialog is preserved locally after remote deletion in O(1) memory. */
    public boolean isDialogDeleted(long dialogId) {
        return isDialogDeleted(0, dialogId);
    }

    public boolean isDialogDeleted(int account, long dialogId) {
        if (dialogId == 0) return false;
        prepareCacheForLookup();
        // colgram-cg50-db-empty-fastpath (zero-alloc primitive lookup on 120Hz bind/draw)
        if (!hasAnyDeletedDialogs) return false;
        PrimitiveLongSet[] fastArr = deletedDialogsFast;
        if (fastArr == null) return false;
        return fastArr[normAccount(account)].contains(dialogId);
    }

    /**
     * Stores a prior version of a message before it was edited.
     * Skips duplicates so repeated update packets do not inflate the history.
     */
    public void saveMessageEdit(long dialogId, int messageId, String previousText, long editTimestamp) {
        saveMessageEdit(0, dialogId, messageId, previousText, null, editTimestamp);
    }

    public void saveMessageEdit(long dialogId, int messageId, String previousText, String previousEntitiesJson, long editTimestamp) {
        saveMessageEdit(0, dialogId, messageId, previousText, previousEntitiesJson, editTimestamp);
    }

    public void saveMessageEdit(int account, long dialogId, int messageId, String previousText, long editTimestamp) {
        saveMessageEdit(account, dialogId, messageId, previousText, null, editTimestamp);
    }

    public void saveMessageEdit(int account, long dialogId, int messageId, String previousText, String previousEntitiesJson, long editTimestamp) {
        // Allow blank previousText (e.g. "") so first caption additions on media messages record timestamps cleanly.
        if (dialogId == 0L || messageId == 0 || previousText == null) return;
        int acc = normAccount(account);

        runWithDbRetry("db_save_edit", () -> {
            SQLiteDatabase db = getWritableDatabase();
            long tsMs = normalizeEpochMillis(editTimestamp);
            String normEntities = previousEntitiesJson == null ? "" : previousEntitiesJson;

            // Deduplicate against the newest inserted row by _id DESC (not timestamp, which can tie within <1s).
            try (Cursor last = db.query(TABLE_EDITS,
                    new String[]{COL_EDIT_PREV_TEXT, COL_EDIT_TIMESTAMP, COL_EDIT_ENTITIES},
                    COL_ACCOUNT + "=? AND " + COL_EDIT_DIALOG_ID + "=? AND " + COL_EDIT_MSG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                    null, null, COL_EDIT_ID + " DESC", "1")) {
                if (last != null && last.moveToFirst()) {
                    String existing = last.getString(0);
                    long lastTs = normalizeEpochMillis(last.getLong(1));
                    String existingEnt = last.isNull(2) ? "" : last.getString(2);
                    if (previousText.equals(existing) && normEntities.equals(existingEnt)) {
                        return Boolean.TRUE;
                    }
                    if (tsMs <= lastTs) {
                        tsMs = lastTs + 1L;
                    }
                }
            }

            ContentValues values = new ContentValues();
            values.put(COL_ACCOUNT, acc);
            values.put(COL_EDIT_DIALOG_ID, dialogId);
            values.put(COL_EDIT_MSG_ID, messageId);
            values.put(COL_EDIT_PREV_TEXT, previousText);
            values.put(COL_EDIT_TIMESTAMP, tsMs);
            if (!normEntities.isEmpty()) {
                values.put(COL_EDIT_ENTITIES, normEntities);
            }
            db.insert(TABLE_EDITS, null, values);
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    public static class MessageEditEntry {
        public final long timestamp;
        public final String text;
        public final String entitiesJson;

        public MessageEditEntry(long timestamp, String text) {
            this(timestamp, text, null);
        }

        public MessageEditEntry(long timestamp, String text, String entitiesJson) {
            this.timestamp = timestamp;
            this.text = text;
            this.entitiesJson = entitiesJson;
        }
    }

    /** A previously-attached photo / video / document that was replaced by an edit. */
    public static class MediaRevision {
        public static final int TYPE_PHOTO = 1;
        public static final int TYPE_VIDEO = 2;
        public static final int TYPE_DOCUMENT = 3;

        public final long timestamp;
        public final int mediaType;
        /** Sandbox copy of the file. May be null if the copy failed at capture time. */
        public final String localPath;
        public final String fileName;
        public final long fileSize;
        public final String mimeType;
        public final long remoteId;
        public final String mediaTlB64;

        public MediaRevision(long timestamp, int mediaType, String localPath,
                             String fileName, long fileSize, String mimeType) {
            this(timestamp, mediaType, localPath, fileName, fileSize, mimeType, 0L, null);
        }

        public MediaRevision(long timestamp, int mediaType, String localPath,
                             String fileName, long fileSize, String mimeType,
                             long remoteId, String mediaTlB64) {
            this.timestamp = timestamp;
            this.mediaType = mediaType;
            this.localPath = localPath;
            this.fileName = fileName;
            this.fileSize = fileSize;
            this.mimeType = mimeType;
            this.remoteId = remoteId;
            this.mediaTlB64 = (mediaTlB64 != null && !mediaTlB64.isEmpty()) ? mediaTlB64 : null;
        }

        /** True when we actually hold a usable local copy the user can open or re-save. */
        public boolean isRetrievable() {
            return localPath != null && !localPath.isEmpty() && new java.io.File(localPath).exists();
        }

        /** True when localPath only holds an inline low-res stripped preview awaiting HD backfill. */
        public boolean isPreviewThumbOnly() {
            return localPath != null && localPath.contains("_thumb_");
        }

        /** True when serialized TLRPC.MessageMedia is available for on-demand Telegram download. */
        public boolean canDownloadFromTelegram() {
            return mediaTlB64 != null && !mediaTlB64.isEmpty();
        }

        public boolean isVideo() { return mediaType == TYPE_VIDEO; }
        public boolean isPhoto() { return mediaType == TYPE_PHOTO; }
    }

    /**
     * Records a media attachment that is being replaced by an edit.
     *
     * Deduplicates on (dialog, message, remoteId) so a repeated update packet does not
     * stack identical revisions — the same reason TABLE_EDITS dedupes on text.
     */
    public void saveMediaRevision(long dialogId, int messageId, int mediaType,
                                  String localPath, String fileName, long fileSize,
                                  String mimeType, long remoteId, long capturedAt) {
        saveMediaRevision(0, dialogId, messageId, mediaType, localPath, fileName, fileSize,
                mimeType, remoteId, capturedAt, null);
    }

    public void saveMediaRevision(long dialogId, int messageId, int mediaType,
                                  String localPath, String fileName, long fileSize,
                                  String mimeType, long remoteId, long capturedAt,
                                  String mediaTlB64) {
        saveMediaRevision(0, dialogId, messageId, mediaType, localPath, fileName, fileSize,
                mimeType, remoteId, capturedAt, mediaTlB64);
    }

    public void saveMediaRevision(int account, long dialogId, int messageId, int mediaType,
                                  String localPath, String fileName, long fileSize,
                                  String mimeType, long remoteId, long capturedAt,
                                  String mediaTlB64) {
        saveMediaRevision(account, dialogId, messageId, mediaType, localPath, fileName, fileSize,
                mimeType, remoteId, capturedAt, mediaTlB64, localPath != null && !localPath.isEmpty());
    }

    public void saveMediaRevision(int account, long dialogId, int messageId, int mediaType,
                                  String localPath, String fileName, long fileSize,
                                  String mimeType, long remoteId, long capturedAt,
                                  String mediaTlB64, boolean incomingFileVerified) {
        if (messageId == 0 || dialogId == 0) return;
        int acc = normAccount(account);

        runWithDbRetry("db_save_media_rev", () -> {
            SQLiteDatabase db = getWritableDatabase();
            long tsMs = normalizeEpochMillis(capturedAt);
            String cleanTl = (mediaTlB64 != null && !mediaTlB64.isEmpty()) ? mediaTlB64 : null;

            // Dedupe against the newest inserted revision by _id DESC so rapid <1s media swaps preserve order,
            // while allowing local_path / media_tl backfill without filesystem File.isFile() inside SQLite write path.
            try (Cursor last = db.query(TABLE_MEDIA,
                    new String[]{COL_MEDIA_ID, COL_MEDIA_REMOTE_ID, COL_MEDIA_FILE_NAME,
                            COL_MEDIA_TIMESTAMP, COL_MEDIA_PATH, COL_MEDIA_TL},
                    COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                    null, null, COL_MEDIA_ID + " DESC", "1")) {
                if (last != null && last.moveToFirst()) {
                    long existingRowId = last.getLong(0);
                    long existingRemote = last.getLong(1);
                    String existingName = last.isNull(2) ? null : last.getString(2);
                    long lastTs = normalizeEpochMillis(last.getLong(3));
                    String existingPath = last.isNull(4) ? null : last.getString(4);
                    String existingTl = last.isNull(5) ? null : last.getString(5);

                    boolean sameRemote = (remoteId != 0 && existingRemote == remoteId)
                            || (remoteId == 0 && existingName != null && existingName.equals(fileName));
                    if (sameRemote) {
                        ContentValues patch = new ContentValues();
                        boolean existingValidFile = existingPath != null && !existingPath.isEmpty();
                        boolean existingThumbOnly = existingValidFile && existingPath.contains("_thumb_");
                        boolean incomingValidFile = incomingFileVerified && localPath != null && !localPath.isEmpty();
                        boolean incomingFullFile = incomingValidFile && !localPath.contains("_thumb_");
                        if ((!existingValidFile && incomingValidFile) || (existingThumbOnly && incomingFullFile)) {
                            patch.put(COL_MEDIA_PATH, localPath);
                            if (fileSize > 0) {
                                patch.put(COL_MEDIA_SIZE, fileSize);
                            }
                        }
                        if ((existingTl == null || existingTl.isEmpty()) && cleanTl != null) {
                            patch.put(COL_MEDIA_TL, cleanTl);
                        }
                        if (patch.size() > 0) {
                            db.update(TABLE_MEDIA, patch, COL_MEDIA_ID + "=?",
                                    new String[]{String.valueOf(existingRowId)});
                        }
                        return Boolean.TRUE;
                    }
                    if (tsMs <= lastTs) {
                        tsMs = lastTs + 1L;
                    }
                }
            }

            ContentValues values = new ContentValues();
            values.put(COL_ACCOUNT, acc);
            values.put(COL_MEDIA_DIALOG_ID, dialogId);
            values.put(COL_MEDIA_MSG_ID, messageId);
            values.put(COL_MEDIA_TIMESTAMP, tsMs);
            values.put(COL_MEDIA_TYPE, mediaType);
            values.put(COL_MEDIA_PATH, localPath);
            values.put(COL_MEDIA_FILE_NAME, fileName);
            values.put(COL_MEDIA_SIZE, fileSize);
            values.put(COL_MEDIA_MIME, mimeType);
            values.put(COL_MEDIA_REMOTE_ID, remoteId);
            if (cleanTl != null) {
                values.put(COL_MEDIA_TL, cleanTl);
            }
            db.insert(TABLE_MEDIA, null, values);
            if (mediaRevisionProbeCache != null) {
                synchronized (mediaRevisionProbeCache) {
                    mediaRevisionProbeCache.put(accountMsgKey(acc, dialogId, messageId), Boolean.TRUE);
                }
            }
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    /** Backfills local_path (and file_size) once hot pre-fetch or on-demand download completes. */
    public boolean updateMediaRevisionLocalPath(long dialogId, int messageId, long remoteId,
                                                String localPath, long fileSize) {
        return updateMediaRevisionLocalPath(0, dialogId, messageId, remoteId, localPath, fileSize);
    }

    public boolean updateMediaRevisionLocalPath(int account, long dialogId, int messageId, long remoteId,
                                                String localPath, long fileSize) {
        if (dialogId == 0L || messageId == 0 || localPath == null || localPath.isEmpty()) {
            return false;
        }
        int acc = normAccount(account);
        return Boolean.TRUE.equals(runWithDbRetry("db_update_media_path", () -> {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put(COL_MEDIA_PATH, localPath);
            if (fileSize > 0L) {
                cv.put(COL_MEDIA_SIZE, fileSize);
            }
            if (remoteId != 0L) {
                int updated = db.update(TABLE_MEDIA, cv,
                        COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=? AND " + COL_MEDIA_REMOTE_ID + "=?",
                        new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId), String.valueOf(remoteId)});
                return updated > 0;
            } else {
                int updated = db.update(TABLE_MEDIA, cv,
                        COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=? AND (" + COL_MEDIA_PATH + " IS NULL OR " + COL_MEDIA_PATH + "='')",
                        new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)});
                return updated > 0;
            }
        }, Boolean.FALSE));
    }

    /** All stored media revisions for a message, oldest first. */
    public List<MediaRevision> getMediaRevisions(long dialogId, int messageId) {
        return getMediaRevisions(0, dialogId, messageId);
    }

    public List<MediaRevision> getMediaRevisions(int account, long dialogId, int messageId) {
        List<MediaRevision> out = new ArrayList<>();
        if (dialogId == 0L || messageId == 0) return out;
        int acc = normAccount(account);
        try (Cursor cursor = getReadableDatabase().query(TABLE_MEDIA,
                new String[]{COL_MEDIA_TIMESTAMP, COL_MEDIA_TYPE, COL_MEDIA_PATH,
                        COL_MEDIA_FILE_NAME, COL_MEDIA_SIZE, COL_MEDIA_MIME,
                        COL_MEDIA_REMOTE_ID, COL_MEDIA_TL},
                COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, COL_MEDIA_TIMESTAMP + " ASC, " + COL_MEDIA_ID + " ASC")) {
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    out.add(new MediaRevision(
                            normalizeEpochMillis(cursor.getLong(0)),
                            cursor.getInt(1),
                            cursor.isNull(2) ? null : cursor.getString(2),
                            cursor.isNull(3) ? null : cursor.getString(3),
                            cursor.getLong(4),
                            cursor.isNull(5) ? null : cursor.getString(5),
                            cursor.isNull(6) ? 0L : cursor.getLong(6),
                            cursor.isNull(7) ? null : cursor.getString(7)));
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_get_media_rev", t);
        }
        return out;
    }

    /** True when at least one revision exists — cheap existence probe for menu gating (LRU cached). */
    public boolean hasMediaRevisions(long dialogId, int messageId) {
        return hasMediaRevisions(0, dialogId, messageId);
    }

    public boolean hasMediaRevisions(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return false;
        int acc = normAccount(account);
        String probeKey = accountMsgKey(acc, dialogId, messageId);
        if (mediaRevisionProbeCache != null) {
            synchronized (mediaRevisionProbeCache) {
                Boolean cached = mediaRevisionProbeCache.get(probeKey);
                if (cached != null) return cached;
            }
        }
        boolean found = false;
        try (Cursor cursor = getReadableDatabase().query(TABLE_MEDIA,
                new String[]{COL_MEDIA_ID},
                COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, null, "1")) {
            found = cursor != null && cursor.getCount() > 0;
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_has_media_rev", t);
            return false;
        }
        if (mediaRevisionProbeCache != null) {
            synchronized (mediaRevisionProbeCache) {
                mediaRevisionProbeCache.put(probeKey, found);
            }
        }
        return found;
    }

    /** Drops the sandbox copies of a message's media revisions and their rows. */
    public void deleteMediaRevisions(long dialogId, int messageId) {
        deleteMediaRevisions(0, dialogId, messageId);
    }

    public void deleteMediaRevisions(int account, long dialogId, int messageId) {
        int acc = normAccount(account);
        if (mediaRevisionProbeCache != null) {
            synchronized (mediaRevisionProbeCache) {
                mediaRevisionProbeCache.put(accountMsgKey(acc, dialogId, messageId), Boolean.FALSE);
            }
        }
        try {
            List<MediaRevision> revs = getMediaRevisions(acc, dialogId, messageId);
            for (MediaRevision r : revs) {
                if (r.localPath != null && !r.localPath.isEmpty()) {
                    try { new java.io.File(r.localPath).delete(); } catch (Throwable ignore) {}
                }
            }
            runWithDbRetry("db_del_media_rev", () -> {
                getWritableDatabase().delete(TABLE_MEDIA,
                        COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?",
                        new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)});
                return Boolean.TRUE;
            }, Boolean.FALSE);
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_del_media_rev", t);
        }
    }

    /** Clears local_path on evicted media_history files while preserving revision metadata rows. */
    public void clearMediaRevisionLocalPaths(java.util.Collection<String> paths) {
        if (paths == null || paths.isEmpty()) return;
        runWithDbRetry("db_clear_media_rev_paths", () -> {
            SQLiteDatabase db = getWritableDatabase();
            boolean inTx = false;
            synchronized (stmtCacheLock) {
                try {
                    ensureMediaLocalPathIndexOnce(db);
                    SQLiteStatement stmt = getMediaClearPathStmtLocked(db);
                    db.beginTransaction();
                    inTx = true;
                    for (String p : paths) {
                        if (p == null || p.isEmpty()) continue;
                        stmt.clearBindings();
                        stmt.bindString(1, p);
                        stmt.executeUpdateDelete();
                    }
                    db.setTransactionSuccessful();
                    return Boolean.TRUE;
                } finally {
                    if (db != null && inTx) {
                        try { db.endTransaction(); } catch (Throwable ignored) {}
                    }
                }
            }
        }, Boolean.FALSE);
    }

    /**
     * Retrieves all recorded previous revisions of an edited message in chronological order.
     */
    public List<MessageEditEntry> getEditHistory(long dialogId, int messageId) {
        return getEditHistory(0, dialogId, messageId);
    }

    public List<MessageEditEntry> getEditHistory(int account, long dialogId, int messageId) {
        List<MessageEditEntry> history = new ArrayList<>();
        if (dialogId == 0L || messageId == 0) return history;
        int acc = normAccount(account);
        try (Cursor cursor = getReadableDatabase().query(TABLE_EDITS,
                new String[]{COL_EDIT_TIMESTAMP, COL_EDIT_PREV_TEXT, COL_EDIT_ENTITIES},
                COL_ACCOUNT + "=? AND " + COL_EDIT_DIALOG_ID + "=? AND " + COL_EDIT_MSG_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, COL_EDIT_TIMESTAMP + " ASC, " + COL_EDIT_ID + " ASC")) {
            if (cursor != null) {
                while (cursor.moveToNext()) {
                    long ts = normalizeEpochMillis(cursor.getLong(0));
                    String text = cursor.getString(1);
                    String entJson = cursor.isNull(2) ? null : cursor.getString(2);
                    history.add(new MessageEditEntry(ts, text, entJson));
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_get_edit_hist", t);
        }
        return history;
    }

    public void recordCollapsedSpam(long dialogId, int messageId, long senderId, String reason) {
        recordCollapsedSpam(0, dialogId, messageId, senderId, reason);
    }

    public void recordCollapsedSpam(int account, long dialogId, int messageId, long senderId, String reason) {
        if (dialogId == 0L || messageId == 0) return;
        recordCollapsedSpamMemoryOnly(account, dialogId, messageId, reason);
        recordCollapsedSpamDiskOnly(account, dialogId, messageId, senderId, reason);
    }

    public void recordCollapsedSpamMemoryOnly(int account, long dialogId, int messageId, String reason) {
        if (dialogId == 0L || messageId == 0) return;
        int acc = normAccount(account);
        String safeReason = (reason == null || reason.isEmpty()) ? "spam" : reason;
        String dKey = accountDialogKey(acc, dialogId);
        if (collapsedSpamByDialog.size() >= MAX_COLLAPSED_SPAM_DIALOGS_RAM && !collapsedSpamByDialog.containsKey(dKey)) {
            java.util.Iterator<String> it = collapsedSpamByDialog.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        ConcurrentHashMap<Integer, String> inner = collapsedSpamByDialog
                .computeIfAbsent(dKey, k -> new ConcurrentHashMap<>());
        if (inner.size() >= MAX_COLLAPSED_SPAM_PER_DIALOG_RAM && !inner.containsKey(messageId)) {
            java.util.Iterator<Integer> it = inner.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        inner.put(messageId, safeReason);

        PrimitiveLongObjMap<PrimitiveIntObjMap<String>> accMap = ensureCollapsedSpamFast()[acc];
        PrimitiveIntObjMap<String> fastInner = accMap.get(dialogId);
        if (fastInner == null) {
            if (accMap.size() >= MAX_COLLAPSED_SPAM_DIALOGS_RAM) {
                accMap.evictFirstIfFull(MAX_COLLAPSED_SPAM_DIALOGS_RAM);
            }
            fastInner = accMap.getOrCreate(dialogId, PrimitiveIntObjMap::new);
        }
        if (fastInner != null) {
            if (fastInner.size() >= MAX_COLLAPSED_SPAM_PER_DIALOG_RAM && !fastInner.containsKey(messageId)) {
                fastInner.evictFirstIfFull(MAX_COLLAPSED_SPAM_PER_DIALOG_RAM);
            }
            fastInner.put(messageId, safeReason);
            hasAnyCollapsedSpam = true;
        }
    }

    public void recordCollapsedSpamDiskOnly(int account, long dialogId, int messageId, long senderId, String reason) {
        if (dialogId == 0L || messageId == 0) return;
        int acc = normAccount(account);
        String safeReason = (reason == null || reason.isEmpty()) ? "spam" : reason;
        runWithDbRetry("db_record_spam", () -> {
            SQLiteDatabase db = getWritableDatabase();
            synchronized (stmtCacheLock) {
                int prevCount = ensureCollapsedSpamRowCountSeeded(db);
                SQLiteStatement stmt = getSpamReplaceStmtLocked(db);
                stmt.clearBindings();
                stmt.bindLong(1, acc);
                stmt.bindLong(2, dialogId);
                stmt.bindLong(3, messageId);
                stmt.bindLong(4, senderId);
                stmt.bindString(5, safeReason);
                stmt.bindLong(6, System.currentTimeMillis());
                stmt.executeInsert();
                int updatedCount = collapsedSpamRowCount.incrementAndGet();
                if (prevCount >= MAX_COLLAPSED_SPAM_ROWS
                        || updatedCount > MAX_COLLAPSED_SPAM_ROWS
                        || (collapsedInsertTick.incrementAndGet() & 63) == 0) {
                    pruneCollapsedSpamOverflow(db);
                }
            }
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    private void pruneCollapsedSpamOverflow(SQLiteDatabase db) {
        if (db == null) return;
        int currentRows = -1;
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_COLLAPSED_SPAM, null)) {
            if (c != null && c.moveToFirst()) {
                currentRows = Math.max(0, c.getInt(0));
            }
        } catch (Throwable ignored) {}
        if (currentRows < 0) {
            return;
        }
        collapsedSpamRowCount.set(currentRows);
        if (currentRows <= MAX_COLLAPSED_SPAM_ROWS) {
            return;
        }
        int excess = currentRows - MAX_COLLAPSED_SPAM_ROWS;
        List<Long> evictRowIds = new ArrayList<>(Math.min(excess, 256));
        List<long[]> evicted = new ArrayList<>(Math.min(excess, 256));
        // Evict oldest rows using indexed ASC + LIMIT excess (zero OFFSET scan!).
        try (Cursor c = db.rawQuery(
                "SELECT rowid, " + COL_ACCOUNT + ", " + COL_SPAM_DIALOG_ID + ", " + COL_SPAM_MSG_ID
                        + " FROM " + TABLE_COLLAPSED_SPAM
                        + " ORDER BY " + COL_SPAM_AT + " ASC LIMIT " + excess,
                null)) {
            while (c != null && c.moveToNext()) {
                evictRowIds.add(c.getLong(0));
                evicted.add(new long[]{c.getInt(1), c.getLong(2), c.getInt(3)});
            }
        } catch (Throwable ignored) {}
        if (evictRowIds.isEmpty()) {
            // Reconcile cached row count if table actually has fewer rows than estimated.
            collapsedSpamRowCount.set(-1);
            ensureCollapsedSpamRowCountSeeded(db);
            return;
        }
        SQLiteStatement delStmt = null;
        boolean inTx = false;
        int deleted = 0;
        try {
            delStmt = db.compileStatement("DELETE FROM " + TABLE_COLLAPSED_SPAM + " WHERE rowid=?");
            db.beginTransaction();
            inTx = true;
            for (int i = 0, n = evictRowIds.size(); i < n; i++) {
                delStmt.clearBindings();
                delStmt.bindLong(1, evictRowIds.get(i));
                deleted += delStmt.executeUpdateDelete();
            }
            db.setTransactionSuccessful();
        } catch (Throwable ignored) {
            return;
        } finally {
            if (delStmt != null) try { delStmt.close(); } catch (Throwable ignored) {}
            if (inTx) try { db.endTransaction(); } catch (Throwable ignored) {}
        }
        if (deleted > 0) {
            int d = deleted;
            collapsedSpamRowCount.updateAndGet(v -> v >= 0 ? Math.max(0, v - d) : v);
        }
        for (long[] triple : evicted) {
            int acc = normAccount((int) triple[0]);
            long did = triple[1];
            int mid = (int) triple[2];
            String dKey = accountDialogKey(acc, did);
            ConcurrentHashMap<Integer, String> m = collapsedSpamByDialog.get(dKey);
            if (m != null) {
                m.remove(mid);
                if (m.isEmpty()) {
                    collapsedSpamByDialog.remove(dKey, m);
                }
            }
            PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastSpamArr = collapsedSpamFast;
            if (fastSpamArr != null) {
                PrimitiveIntObjMap<String> fm = fastSpamArr[acc].get(did);
                if (fm != null) {
                    fm.remove(mid);
                    if (fm.isEmpty()) {
                        fastSpamArr[acc].removeIfValue(did, fm);
                    }
                }
            }
        }
    }

    public boolean isCollapsedSpam(long dialogId, int messageId) {
        return isCollapsedSpam(0, dialogId, messageId);
    }

    public boolean isCollapsedSpam(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return false;
        prepareCacheForLookup();
        // colgram-cg50-db-empty-fastpath (zero-alloc primitive lookup on 120Hz bind/draw)
        if (!hasAnyCollapsedSpam) return false;
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastSpamArr = collapsedSpamFast;
        if (fastSpamArr == null) return false;
        PrimitiveIntObjMap<String> m = fastSpamArr[normAccount(account)].get(dialogId);
        return m != null && m.containsKey(messageId);
    }

    public String getCollapsedSpamReason(long dialogId, int messageId) {
        return getCollapsedSpamReason(0, dialogId, messageId);
    }

    public String getCollapsedSpamReason(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return null;
        prepareCacheForLookup();
        if (!hasAnyCollapsedSpam) return null;
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastSpamArr = collapsedSpamFast;
        if (fastSpamArr == null) return null;
        PrimitiveIntObjMap<String> m = fastSpamArr[normAccount(account)].get(dialogId);
        return m != null ? m.get(messageId) : null;
    }

    public void removeCollapsedSpam(long dialogId, int messageId) {
        removeCollapsedSpam(0, dialogId, messageId);
    }

    public void removeCollapsedSpam(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return;
        int acc = normAccount(account);
        if (hasAnyCollapsedSpam && collapsedSpamFast != null) {
            PrimitiveIntObjMap<String> fm = collapsedSpamFast[acc].get(dialogId);
            if (fm != null) {
                fm.remove(messageId);
                if (fm.isEmpty()) {
                    collapsedSpamFast[acc].removeIfValue(dialogId, fm);
                }
            }
        }
        if (!collapsedSpamByDialog.isEmpty()) {
            ConcurrentHashMap<Integer, String> m = collapsedSpamByDialog.get(accountDialogKey(acc, dialogId));
            if (m != null) m.remove(messageId);
        }
        try {
            int removed = getWritableDatabase().delete(TABLE_COLLAPSED_SPAM,
                    COL_ACCOUNT + "=? AND " + COL_SPAM_DIALOG_ID + "=? AND " + COL_SPAM_MSG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)});
            if (removed > 0) {
                collapsedSpamRowCount.updateAndGet(v -> v >= 0 ? Math.max(0, v - removed) : v);
            }
        } catch (Throwable ignored) {}
    }

    /** Purges all rows in collapsed_spam_messages (used by one-time false-positive cleanup migration). */
    public void clearAllCollapsedSpam() {
        clearAllCollapsedSpamMemoryOnly();
        clearAllCollapsedSpamDiskOnly();
    }

    public void clearAllCollapsedSpamMemoryOnly() {
        hasAnyCollapsedSpam = false;
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastSpamArr = collapsedSpamFast;
        if (fastSpamArr != null) {
            for (int i = 0; i < ACCOUNT_SLOTS; i++) {
                fastSpamArr[i].clear();
            }
        }
        collapsedSpamByDialog.clear();
    }

    public void clearAllCollapsedSpamDiskOnly() {
        try {
            getWritableDatabase().delete(TABLE_COLLAPSED_SPAM, null, null);
            collapsedSpamRowCount.set(0);
        } catch (Throwable ignored) {}
    }

    public void clearAllCollapsedSpam(int account) {
        clearAllCollapsedSpamMemoryOnly(account);
        clearAllCollapsedSpamDiskOnly(account);
    }

    public void clearAllCollapsedSpamMemoryOnly(int account) {
        int acc = normAccount(account);
        PrimitiveLongObjMap<PrimitiveIntObjMap<String>>[] fastSpamArr = collapsedSpamFast;
        if (fastSpamArr != null) {
            fastSpamArr[acc].clear();
        }
        String prefix = acc + ":";
        collapsedSpamByDialog.keySet().removeIf(k -> k != null && k.startsWith(prefix));
    }

    public void clearAllCollapsedSpamDiskOnly(int account) {
        int acc = normAccount(account);
        try {
            int removed = getWritableDatabase().delete(TABLE_COLLAPSED_SPAM,
                    COL_ACCOUNT + "=?", new String[]{String.valueOf(acc)});
            if (removed > 0) {
                collapsedSpamRowCount.updateAndGet(v -> v >= 0 ? Math.max(0, v - removed) : v);
            }
        } catch (Throwable ignored) {}
    }

    public void upsertShadowMessage(long dialogId, int messageId, long senderId, int dateSec,
                                    int mediaType, long mediaSize, String metaJson,
                                    String previewPath, boolean dehydrated) {
        upsertShadowMessage(0, dialogId, messageId, senderId, dateSec, mediaType, mediaSize,
                metaJson, previewPath, dehydrated);
    }

    public void upsertShadowMessage(int account, long dialogId, int messageId, long senderId, int dateSec,
                                    int mediaType, long mediaSize, String metaJson,
                                    String previewPath, boolean dehydrated) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        upsertShadowMessagesBatch(Collections.singletonList(new ShadowMessageRecord(
                account, dialogId, messageId, senderId, dateSec, mediaType, mediaSize,
                metaJson, previewPath, dehydrated, System.currentTimeMillis())));
    }

    /**
     * Batched API-24-safe shadow vault upsert (CG64): tries cached {@code INSERT OR IGNORE} first
     * (1 B-tree op for the 95% new-message case) and falls back to cached {@code UPDATE} only on
     * conflict, preserving existing {@code preview_path} when incoming {@code previewPath} is empty.
     */
    public void upsertShadowMessagesBatch(List<ShadowMessageRecord> records) {
        if (records == null || records.isEmpty()) return;
        for (int i = 0; i < records.size(); i++) {
            ShadowMessageRecord r = records.get(i);
            if (r != null && isValidMessageIdForDialog(r.dialogId, r.messageId)
                    && r.previewPath != null && !r.previewPath.isEmpty()) {
                putShadowPreviewRam(r.account, r.dialogId, r.messageId, r.previewPath);
            }
        }
        int insertedNew = runWithDbRetry("db_upsert_shadow_batch", () -> {
            SQLiteDatabase db = getWritableDatabase();
            synchronized (stmtCacheLock) {
                boolean inTx = false;
                try {
                    ensureShadowRowCountSeeded(db);
                    db.beginTransaction();
                    inTx = true;
                    int added = writeShadowRecordsInTxLocked(db, records);
                    db.setTransactionSuccessful();
                    return added;
                } finally {
                    if (db != null && inTx) try { db.endTransaction(); } catch (Throwable ignored) {}
                }
            }
        }, 0);
        if (insertedNew > 0) {
            int totalRows = shadowRowCount.addAndGet(insertedNew);
            if (totalRows > MAX_SHADOW_MESSAGES_ROWS) {
                try {
                    pruneShadowOverflow(getWritableDatabase());
                } catch (Throwable ignored) {}
            }
        }
    }

    private int writeShadowRecordsInTxLocked(SQLiteDatabase db, List<ShadowMessageRecord> records) {
        if (db == null || records == null || records.isEmpty()) return 0;
        SQLiteStatement insStmt = getShadowInsertIgnoreStmtLocked(db);
        SQLiteStatement updWithPreview = getShadowUpdateWithPreviewStmtLocked(db);
        SQLiteStatement updKeepPreview = getShadowUpdateKeepPreviewStmtLocked(db);
        long defaultNow = System.currentTimeMillis();
        int insertedNew = 0;
        for (int i = 0, n = records.size(); i < n; i++) {
            ShadowMessageRecord r = records.get(i);
            if (r == null || !isValidMessageIdForDialog(r.dialogId, r.messageId)) continue;
            int acc = normAccount(r.account);
            byte[] metaBytes = (r.metaJson != null && !r.metaJson.isEmpty())
                    ? zlibCompressBytes(r.metaJson.getBytes(StandardCharsets.UTF_8))
                    : null;
            boolean hasPreview = r.previewPath != null && !r.previewPath.isEmpty();
            long capTs = r.capturedAtMs > 0L ? r.capturedAtMs : defaultNow;
            int dehyd = r.dehydrated ? 1 : 0;

            insStmt.clearBindings();
            insStmt.bindLong(1, acc);
            insStmt.bindLong(2, r.dialogId);
            insStmt.bindLong(3, r.messageId);
            insStmt.bindLong(4, r.senderId);
            insStmt.bindLong(5, r.dateSec);
            insStmt.bindLong(6, r.mediaType);
            insStmt.bindLong(7, r.mediaSize);
            if (metaBytes != null && metaBytes.length > 0) insStmt.bindBlob(8, metaBytes);
            else insStmt.bindNull(8);
            if (hasPreview) insStmt.bindString(9, r.previewPath);
            else insStmt.bindNull(9);
            insStmt.bindLong(10, dehyd);
            insStmt.bindLong(11, capTs);
            long rowId = insStmt.executeInsert();
            if (rowId != -1L) {
                insertedNew++;
                continue;
            }
            if (hasPreview) {
                updWithPreview.clearBindings();
                updWithPreview.bindLong(1, r.senderId);
                updWithPreview.bindLong(2, r.dateSec);
                updWithPreview.bindLong(3, r.mediaType);
                updWithPreview.bindLong(4, r.mediaSize);
                if (metaBytes != null && metaBytes.length > 0) updWithPreview.bindBlob(5, metaBytes);
                else updWithPreview.bindNull(5);
                updWithPreview.bindString(6, r.previewPath);
                updWithPreview.bindLong(7, dehyd);
                updWithPreview.bindLong(8, capTs);
                updWithPreview.bindLong(9, acc);
                updWithPreview.bindLong(10, r.dialogId);
                updWithPreview.bindLong(11, r.messageId);
                updWithPreview.executeUpdateDelete();
            } else {
                updKeepPreview.clearBindings();
                updKeepPreview.bindLong(1, r.senderId);
                updKeepPreview.bindLong(2, r.dateSec);
                updKeepPreview.bindLong(3, r.mediaType);
                updKeepPreview.bindLong(4, r.mediaSize);
                if (metaBytes != null && metaBytes.length > 0) updKeepPreview.bindBlob(5, metaBytes);
                else updKeepPreview.bindNull(5);
                updKeepPreview.bindLong(6, dehyd);
                updKeepPreview.bindLong(7, capTs);
                updKeepPreview.bindLong(8, acc);
                updKeepPreview.bindLong(9, r.dialogId);
                updKeepPreview.bindLong(10, r.messageId);
                updKeepPreview.executeUpdateDelete();
            }
        }
        return insertedNew;
    }

    private void pruneShadowOverflow(SQLiteDatabase db) {
        if (db == null) return;
        int currentRows = ensureShadowRowCountSeeded(db);
        if (currentRows <= MAX_SHADOW_MESSAGES_ROWS) {
            return;
        }
        int excess = currentRows - MAX_SHADOW_MESSAGES_ROWS;
        int fetchLimit = Math.min(2048, excess + 64);
        List<Long> evictRowIds = new ArrayList<>(Math.min(excess, 256));
        List<long[]> evictedKeys = new ArrayList<>(Math.min(excess, 256));
        List<String> evictedPaths = new ArrayList<>();
        // NEVER evict shadow rows belonging to deleted messages (TABLE_DELETED) or Anti-Delete pinned previews!
        // Uses indexed ORDER BY captured_at ASC LIMIT fetchLimit (zero OFFSET 15000 scan!).
        try (Cursor c = db.rawQuery(
                "SELECT s.rowid, s." + COL_ACCOUNT + ", s." + COL_SHADOW_DIALOG_ID + ", s." + COL_SHADOW_MSG_ID
                        + ", s." + COL_SHADOW_PREVIEW_PATH
                        + " FROM " + TABLE_SHADOW_MESSAGES + " s"
                        + " WHERE NOT EXISTS ("
                        + "   SELECT 1 FROM " + TABLE_DELETED + " d"
                        + "   WHERE d." + COL_ACCOUNT + " = s." + COL_ACCOUNT
                        + "     AND d." + COL_DEL_DIALOG_ID + " = s." + COL_SHADOW_DIALOG_ID
                        + "     AND d." + COL_DEL_MSG_ID + " = s." + COL_SHADOW_MSG_ID
                        + " )"
                        + " ORDER BY s." + COL_SHADOW_CAPTURED_AT + " ASC LIMIT " + fetchLimit,
                null)) {
            while (c != null && c.moveToNext() && evictRowIds.size() < excess) {
                long rowId = c.getLong(0);
                int acc = normAccount(c.getInt(1));
                long did = c.getLong(2);
                int mid = c.getInt(3);
                String p = c.isNull(4) ? "" : c.getString(4);
                if (isMessageDeleted(acc, did, mid)) {
                    continue;
                }
                if (p != null && !p.isEmpty() && ColgramInfiniteStorage.isAntiDeletePinned(p)) {
                    continue;
                }
                evictRowIds.add(rowId);
                evictedKeys.add(new long[]{acc, did, mid});
                if (p != null && !p.isEmpty()) {
                    evictedPaths.add(p);
                }
            }
        } catch (Throwable ignored) {}
        if (evictRowIds.isEmpty()) return;
        SQLiteStatement delStmt = null;
        boolean inTx = false;
        int deleted = 0;
        try {
            delStmt = db.compileStatement("DELETE FROM " + TABLE_SHADOW_MESSAGES + " WHERE rowid=?");
            db.beginTransaction();
            inTx = true;
            for (int i = 0; i < evictRowIds.size(); i++) {
                delStmt.clearBindings();
                delStmt.bindLong(1, evictRowIds.get(i));
                deleted += delStmt.executeUpdateDelete();
            }
            db.setTransactionSuccessful();
        } catch (Throwable ignored) {
            return;
        } finally {
            if (delStmt != null) try { delStmt.close(); } catch (Throwable ignored) {}
            if (inTx) try { db.endTransaction(); } catch (Throwable ignored) {}
        }
        if (deleted > 0) {
            int d = deleted;
            shadowRowCount.updateAndGet(v -> v >= 0 ? Math.max(0, v - d) : v);
        }
        for (long[] triple : evictedKeys) {
            removeShadowPreviewRam((int) triple[0], triple[1], (int) triple[2], false);
        }
        for (String p : evictedPaths) {
            deleteShadowPreviewFileSafe(p);
        }
    }

    private static void deleteShadowPreviewFileSafe(String previewPath) {
        if (previewPath == null || previewPath.isEmpty()) return;
        try {
            if (!previewPath.contains("shadow_previews")) return;
            if (ColgramInfiniteStorage.isAntiDeletePinned(previewPath)) return;
            java.io.File f = new java.io.File(previewPath);
            if (f.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    public void clearShadowPreviewPath(long dialogId, int messageId) {
        clearShadowPreviewPath(0, dialogId, messageId);
    }

    public void clearShadowPreviewPath(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        int acc = normAccount(account);
        removeShadowPreviewRam(acc, dialogId, messageId, true);
        runWithDbRetry("db_clear_shadow_preview", () -> {
            SQLiteDatabase db = getWritableDatabase();
            synchronized (stmtCacheLock) {
                SQLiteStatement stmt = getShadowClearPreviewStmtLocked(db);
                stmt.clearBindings();
                stmt.bindLong(1, acc);
                stmt.bindLong(2, dialogId);
                stmt.bindLong(3, messageId);
                stmt.executeUpdateDelete();
            }
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    /** Clears {@code preview_path} for a batch of evicted shadow previews in ONE SQLite transaction. */
    public void clearShadowPreviewPathsBatch(List<long[]> accountDialogMsgTriples) {
        if (accountDialogMsgTriples == null || accountDialogMsgTriples.isEmpty()) return;
        for (int i = 0, n = accountDialogMsgTriples.size(); i < n; i++) {
            long[] t = accountDialogMsgTriples.get(i);
            if (t == null || t.length < 3) continue;
            int acc = normAccount((int) t[0]);
            long did = t[1];
            int mid = (int) t[2];
            if (did != 0L && mid != 0) {
                removeShadowPreviewRam(acc, did, mid, true);
            }
        }
        runWithDbRetry("db_clear_shadow_preview_batch", () -> {
            SQLiteDatabase db = getWritableDatabase();
            synchronized (stmtCacheLock) {
                boolean inTx = false;
                try {
                    SQLiteStatement stmt = getShadowClearPreviewStmtLocked(db);
                    db.beginTransaction();
                    inTx = true;
                    for (int i = 0, n = accountDialogMsgTriples.size(); i < n; i++) {
                        long[] t = accountDialogMsgTriples.get(i);
                        if (t == null || t.length < 3) continue;
                        int acc = normAccount((int) t[0]);
                        long did = t[1];
                        int mid = (int) t[2];
                        if (did == 0L || mid == 0) continue;
                        stmt.clearBindings();
                        stmt.bindLong(1, acc);
                        stmt.bindLong(2, did);
                        stmt.bindLong(3, mid);
                        stmt.executeUpdateDelete();
                    }
                    db.setTransactionSuccessful();
                    return Boolean.TRUE;
                } finally {
                    if (db != null && inTx) try { db.endTransaction(); } catch (Throwable ignored) {}
                }
            }
        }, Boolean.FALSE);
    }

    public void markShadowDehydrated(long dialogId, int messageId, boolean dehydrated) {
        markShadowDehydrated(0, dialogId, messageId, dehydrated);
    }

    public void markShadowDehydrated(int account, long dialogId, int messageId, boolean dehydrated) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        int acc = normAccount(account);
        runWithDbRetry("db_mark_shadow_dehyd", () -> {
            ContentValues v = new ContentValues();
            v.put(COL_SHADOW_DEHYDRATED, dehydrated ? 1 : 0);
            getWritableDatabase().update(TABLE_SHADOW_MESSAGES, v,
                    COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)});
            return Boolean.TRUE;
        }, Boolean.FALSE);
    }

    /** O(1) UI-safe access-order LRU lookup for Lazy Shadow Vault WebP micro-preview path with SQLite fallback on miss. */
    public String getShadowPreviewPath(long dialogId, int messageId) {
        return getShadowPreviewPath(0, dialogId, messageId);
    }

    public String getShadowPreviewPath(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return null;
        prepareCacheForLookup();
        int acc = normAccount(account);
        if (hasAnyShadowPreview && shadowPreviewFast != null) {
            PrimitiveIntObjMap<String> perMsg = shadowPreviewFast[acc].get(dialogId);
            if (perMsg != null) {
                String fastHit = perMsg.get(messageId);
                if (fastHit != null) {
                    return fastHit.isEmpty() ? null : fastHit;
                }
            }
        }
        String key = accountMsgKey(acc, dialogId, messageId);
        String cached = shadowPreviewCache != null ? shadowPreviewCache.get(key) : null;
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        if (shadowPreviewKnownMissing != null && Boolean.TRUE.equals(shadowPreviewKnownMissing.get(key))) {
            return null;
        }
        if (isMainThreadSafe()) {
            // Never block UI thread on SQLite; deduplicate in-flight async lookups so
            // ChatMessageCell bind/draw bursts never flood hookIoExecutor with duplicate queries.
            runDeduplicatedInFlight(shadowPreviewInFlight, key, ColgramHookHandler::runOnHookIo,
                    () -> lookupShadowPreviewFromSqlite(acc, dialogId, messageId, key));
            return null;
        }
        return lookupShadowPreviewFromSqlite(acc, dialogId, messageId, key);
    }

    static boolean runDeduplicatedInFlight(Set<String> inFlight, String key,
                                           java.util.function.Function<Runnable, Boolean> dispatcher,
                                           Runnable task) {
        if (inFlight == null || key == null || key.isEmpty() || dispatcher == null || task == null) {
            return false;
        }
        if (!inFlight.add(key)) {
            return false;
        }
        boolean submitted = false;
        try {
            submitted = Boolean.TRUE.equals(dispatcher.apply(() -> {
                try {
                    task.run();
                } finally {
                    inFlight.remove(key);
                }
            }));
        } catch (Throwable ignored) {
            submitted = false;
        }
        if (!submitted) {
            inFlight.remove(key);
        }
        return submitted;
    }

    /** Bulk IN (...) lookup of shadow preview paths for a dialog's message batch (1 query per 450 IDs). */
    public java.util.Map<Integer, String> getShadowPreviewPathsBatch(int account, long dialogId, List<Integer> messageIds) {
        java.util.Map<Integer, String> result = new java.util.HashMap<>();
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return result;
        int acc = normAccount(account);
        List<Integer> missingIds = new ArrayList<>();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>(messageIds.size());
        for (int i = 0, n = messageIds.size(); i < n; i++) {
            Integer midObj = messageIds.get(i);
            if (midObj == null || !isValidMessageIdForDialog(dialogId, midObj.intValue())) continue;
            if (!seen.add(midObj)) continue;
            int mid = midObj.intValue();
            String key = accountMsgKey(acc, dialogId, mid);
            String cached = shadowPreviewCache != null ? shadowPreviewCache.get(key) : null;
            if (cached != null) {
                if (!cached.isEmpty()) result.put(mid, cached);
                continue;
            }
            if (shadowPreviewKnownMissing != null && Boolean.TRUE.equals(shadowPreviewKnownMissing.get(key))) {
                continue;
            }
            missingIds.add(mid);
        }
        if (missingIds.isEmpty()) return result;
        final int chunkSize = 450;
        try {
            SQLiteDatabase db = getReadableDatabase();
            for (int start = 0, total = missingIds.size(); start < total; start += chunkSize) {
                int end = Math.min(total, start + chunkSize);
                int count = end - start;
                StringBuilder placeholders = new StringBuilder(count * 2);
                String[] args = new String[count + 2];
                args[0] = String.valueOf(acc);
                args[1] = String.valueOf(dialogId);
                for (int j = 0; j < count; j++) {
                    if (j > 0) placeholders.append(',');
                    placeholders.append('?');
                    args[j + 2] = String.valueOf(missingIds.get(start + j));
                }
                java.util.HashSet<Integer> foundInChunk = new java.util.HashSet<>();
                String sql = "SELECT " + COL_SHADOW_MSG_ID + ", " + COL_SHADOW_PREVIEW_PATH
                        + " FROM " + TABLE_SHADOW_MESSAGES
                        + " WHERE " + COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND "
                        + COL_SHADOW_MSG_ID + " IN (" + placeholders + ") AND "
                        + COL_SHADOW_PREVIEW_PATH + " IS NOT NULL AND " + COL_SHADOW_PREVIEW_PATH + " != ''";
                try (Cursor c = db.rawQuery(sql, args)) {
                    while (c != null && c.moveToNext()) {
                        int mid = c.getInt(0);
                        String path = c.isNull(1) ? null : c.getString(1);
                        if (path != null && !path.isEmpty() && new java.io.File(path).isFile()) {
                            putShadowPreviewRam(acc, dialogId, mid, path);
                            result.put(mid, path);
                            foundInChunk.add(mid);
                        }
                    }
                }
                if (shadowPreviewKnownMissing != null) {
                    for (int j = start; j < end; j++) {
                        int mid = missingIds.get(j);
                        if (!foundInChunk.contains(mid)) {
                            shadowPreviewKnownMissing.put(accountMsgKey(acc, dialogId, mid), Boolean.TRUE);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_get_shadow_batch", t);
        }
        return result;
    }

    /** Bulk IN (...) lookup of stored media revision local paths for a dialog's message batch (1 query per 450 IDs). */
    public java.util.Map<Integer, List<String>> getMediaRevisionPathsBatch(int account, long dialogId, List<Integer> messageIds) {
        java.util.Map<Integer, List<String>> result = new java.util.HashMap<>();
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) return result;
        int acc = normAccount(account);
        List<Integer> uniqueIds = new ArrayList<>(messageIds.size());
        java.util.HashSet<Integer> seen = new java.util.HashSet<>(messageIds.size());
        for (int i = 0, n = messageIds.size(); i < n; i++) {
            Integer midObj = messageIds.get(i);
            if (midObj != null && isValidMessageIdForDialog(dialogId, midObj.intValue()) && seen.add(midObj)) {
                uniqueIds.add(midObj);
            }
        }
        if (uniqueIds.isEmpty()) return result;
        final int chunkSize = 450;
        try {
            SQLiteDatabase db = getReadableDatabase();
            for (int start = 0, total = uniqueIds.size(); start < total; start += chunkSize) {
                int end = Math.min(total, start + chunkSize);
                int count = end - start;
                StringBuilder placeholders = new StringBuilder(count * 2);
                String[] args = new String[count + 2];
                args[0] = String.valueOf(acc);
                args[1] = String.valueOf(dialogId);
                for (int j = 0; j < count; j++) {
                    if (j > 0) placeholders.append(',');
                    placeholders.append('?');
                    args[j + 2] = String.valueOf(uniqueIds.get(start + j));
                }
                String sql = "SELECT " + COL_MEDIA_MSG_ID + ", " + COL_MEDIA_PATH
                        + " FROM " + TABLE_MEDIA
                        + " WHERE " + COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND "
                        + COL_MEDIA_MSG_ID + " IN (" + placeholders + ") AND "
                        + COL_MEDIA_PATH + " IS NOT NULL AND " + COL_MEDIA_PATH + " != ''";
                try (Cursor c = db.rawQuery(sql, args)) {
                    while (c != null && c.moveToNext()) {
                        int mid = c.getInt(0);
                        String path = c.isNull(1) ? null : c.getString(1);
                        if (path != null && !path.isEmpty()) {
                            result.computeIfAbsent(mid, k -> new ArrayList<>(2)).add(path);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_get_media_paths_batch", t);
        }
        return result;
    }

    private String lookupShadowPreviewFromSqlite(int acc, long dialogId, int messageId, String key) {
        try (Cursor c = getReadableDatabase().query(TABLE_SHADOW_MESSAGES,
                new String[]{COL_SHADOW_PREVIEW_PATH},
                COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, null, "1")) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                String path = c.getString(0);
                if (path != null && !path.isEmpty() && new java.io.File(path).isFile()) {
                    putShadowPreviewRam(acc, dialogId, messageId, path);
                    return path;
                }
            }
            if (shadowPreviewKnownMissing != null) shadowPreviewKnownMissing.put(key, Boolean.TRUE);
        } catch (Throwable ignored) {}
        return null;
    }

    public ShadowMessageRecord getShadowMessageRecord(long dialogId, int messageId) {
        return getShadowMessageRecord(0, dialogId, messageId);
    }

    public ShadowMessageRecord getShadowMessageRecord(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return null;
        int acc = normAccount(account);
        try (Cursor c = getReadableDatabase().query(TABLE_SHADOW_MESSAGES,
                new String[]{COL_SHADOW_SENDER_ID, COL_SHADOW_DATE_SEC, COL_SHADOW_MEDIA_TYPE,
                        COL_SHADOW_MEDIA_SIZE, COL_SHADOW_META_ZLIB, COL_SHADOW_PREVIEW_PATH,
                        COL_SHADOW_DEHYDRATED, COL_SHADOW_CAPTURED_AT},
                COL_ACCOUNT + "=? AND " + COL_SHADOW_DIALOG_ID + "=? AND " + COL_SHADOW_MSG_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, null, "1")) {
            if (c != null && c.moveToFirst()) {
                byte[] blob = c.isNull(4) ? null : c.getBlob(4);
                String meta = "";
                if (blob != null && blob.length > 0) {
                    byte[] raw = zlibDecompressBytes(blob);
                    if (raw != null) {
                        meta = new String(raw, StandardCharsets.UTF_8);
                    }
                }
                return new ShadowMessageRecord(
                        acc, dialogId, messageId, c.getLong(0), c.getInt(1), c.getInt(2), c.getLong(3),
                        meta, c.isNull(5) ? "" : c.getString(5), c.getInt(6) != 0,
                        normalizeEpochMillis(c.getLong(7)));
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // --- Peer Profile History (name / username / bio / avatar diffs) ---

    /** Lazily warms latestProfileCache and ColgramHookHandler.LIVE_PROFILE_SNAPSHOTS off main thread. */
    public void preloadLatestProfilesOffThread() {
        if (profileCacheWarmed || closedForReplace || isMainThreadSafe()) return;
        java.util.Map<String, ProfileHistoryEntry> warmed = new java.util.HashMap<>();
        synchronized (LIFECYCLE_LOCK) {
            if (profileCacheWarmed || closedForReplace) return;
            try {
                SQLiteDatabase db = getReadableDatabase();
                String sql = "SELECT p." + COL_ACCOUNT + ", p." + COL_PROF_PEER_ID + ", p." + COL_PROF_NAME
                        + ", p." + COL_PROF_USERNAME + ", p." + COL_PROF_ABOUT + ", p." + COL_PROF_PHOTO_ID
                        + ", p." + COL_PROF_CAPTURED_AT
                        + " FROM " + TABLE_PROFILE_HISTORY + " p"
                        + " INNER JOIN ("
                        + "   SELECT " + COL_ACCOUNT + ", " + COL_PROF_PEER_ID + ", MAX(" + COL_PROF_ID + ") AS max_id"
                        + "   FROM " + TABLE_PROFILE_HISTORY
                        + "   GROUP BY " + COL_ACCOUNT + ", " + COL_PROF_PEER_ID
                        + " ) latest ON p." + COL_PROF_ID + " = latest.max_id"
                        + " ORDER BY p." + COL_PROF_ID + " DESC LIMIT " + MAX_PROFILE_SNAPSHOT_CACHE_RAM;
                try (Cursor c = db.rawQuery(sql, null)) {
                    while (c != null && c.moveToNext()) {
                        int acc = normAccount(c.getInt(0));
                        long peerId = c.getLong(1);
                        if (peerId == 0L) continue;
                        String name = c.isNull(2) ? "" : c.getString(2);
                        String user = c.isNull(3) ? "" : c.getString(3);
                        String about = c.isNull(4) ? "" : c.getString(4);
                        long photoId = c.getLong(5);
                        long ts = normalizeEpochMillis(c.getLong(6));
                        String key = accountDialogKey(acc, peerId);
                        ProfileHistoryEntry entry = new ProfileHistoryEntry(acc, peerId, name, user, about, photoId, ts);
                        warmed.put(key, entry);
                        if (latestProfileCache != null) {
                            latestProfileCache.put(key, entry);
                        }
                    }
                }
                profileCacheWarmed = true;
            } catch (Throwable ignored) {}
        }
        if (!warmed.isEmpty() && !closedForReplace) {
            ColgramHookHandler.seedLiveProfileSnapshotsIfAbsent(warmed);
        }
    }

    /**
     * Persists a coalesced batch of peer profile snapshots inside a SINGLE SQLite transaction,
     * skipping unchanged entries via {@code latestProfileCache} and SQLite fallback so startup
     * sync bursts never trigger per-peer autocommit writes.
     */
    public int recordPeerProfileSnapshotsBatch(List<ProfileSnapshot> batch) {
        if (batch == null || batch.isEmpty()) return 0;
        List<ProfileSnapshot> candidates = null;
        for (int i = 0, n = batch.size(); i < n; i++) {
            ProfileSnapshot snap = batch.get(i);
            if (snap == null || snap.peerId == 0L) continue;
            int acc = normAccount(snap.account);
            String key = accountDialogKey(acc, snap.peerId);
            ProfileHistoryEntry cached = latestProfileCache != null ? latestProfileCache.get(key) : null;
            if (cached != null) {
                String effName = snap.name != null ? snap.name : cached.name;
                String effUser = snap.username != null ? snap.username : cached.username;
                String effAbout = snap.about != null ? snap.about : cached.about;
                long effPhoto = snap.photoId >= 0L ? snap.photoId : cached.photoId;
                if (effName.equals(cached.name)
                        && effUser.equals(cached.username)
                        && effAbout.equals(cached.about)
                        && effPhoto == cached.photoId) {
                    continue;
                }
            }
            if (candidates == null) {
                candidates = new ArrayList<>(batch.size() - i);
            }
            candidates.add(snap);
        }
        if (candidates == null || candidates.isEmpty()) return 0;
        final List<ProfileSnapshot> toWrite = candidates;
        return runWithDbRetry("db_record_profile_hist_batch", () -> {
            SQLiteDatabase db = null;
            SQLiteStatement insStmt = null;
            boolean inTx = false;
            int inserted = 0;
            java.util.Map<String, ProfileHistoryEntry> committedCacheUpdates = new java.util.HashMap<>(toWrite.size());
            try {
                db = getWritableDatabase();
                insStmt = db.compileStatement("INSERT INTO " + TABLE_PROFILE_HISTORY + " ("
                        + COL_ACCOUNT + ", " + COL_PROF_PEER_ID + ", " + COL_PROF_NAME + ", "
                        + COL_PROF_USERNAME + ", " + COL_PROF_ABOUT + ", " + COL_PROF_PHOTO_ID + ", "
                        + COL_PROF_CAPTURED_AT + ") VALUES (?, ?, ?, ?, ?, ?, ?)");
                db.beginTransaction();
                inTx = true;
                for (int i = 0, n = toWrite.size(); i < n; i++) {
                    ProfileSnapshot snap = toWrite.get(i);
                    int acc = normAccount(snap.account);
                    String key = accountDialogKey(acc, snap.peerId);
                    ProfileHistoryEntry prevEntry = committedCacheUpdates.get(key);
                    if (prevEntry == null && latestProfileCache != null) {
                        prevEntry = latestProfileCache.get(key);
                    }
                    String prevName = "";
                    String prevUser = "";
                    String prevAbout = "";
                    long prevPhoto = 0L;
                    boolean hasPrev = prevEntry != null;
                    if (hasPrev) {
                        prevName = prevEntry.name;
                        prevUser = prevEntry.username;
                        prevAbout = prevEntry.about;
                        prevPhoto = prevEntry.photoId;
                    } else {
                        try (Cursor c = db.query(TABLE_PROFILE_HISTORY,
                                new String[]{COL_PROF_NAME, COL_PROF_USERNAME, COL_PROF_ABOUT, COL_PROF_PHOTO_ID},
                                COL_ACCOUNT + "=? AND " + COL_PROF_PEER_ID + "=?",
                                new String[]{String.valueOf(acc), String.valueOf(snap.peerId)},
                                null, null, COL_PROF_ID + " DESC", "1")) {
                            if (c != null && c.moveToFirst()) {
                                hasPrev = true;
                                prevName = c.isNull(0) ? "" : c.getString(0);
                                prevUser = c.isNull(1) ? "" : c.getString(1);
                                prevAbout = c.isNull(2) ? "" : c.getString(2);
                                prevPhoto = c.getLong(3);
                            }
                        }
                    }
                    String effName = snap.name != null ? snap.name : (hasPrev ? prevName : "");
                    String effUser = snap.username != null ? snap.username : (hasPrev ? prevUser : "");
                    String effAbout = snap.about != null ? snap.about : (hasPrev ? prevAbout : "");
                    long effPhoto = snap.photoId >= 0L ? snap.photoId : (hasPrev ? prevPhoto : 0L);
                    long tsMs = normalizeEpochMillis(snap.capturedAtMs);
                    if (hasPrev
                            && effName.equals(prevName)
                            && effUser.equals(prevUser)
                            && effAbout.equals(prevAbout)
                            && effPhoto == prevPhoto) {
                        committedCacheUpdates.put(key, new ProfileHistoryEntry(
                                acc, snap.peerId, prevName, prevUser, prevAbout, prevPhoto, tsMs));
                        continue;
                    }
                    insStmt.clearBindings();
                    insStmt.bindLong(1, acc);
                    insStmt.bindLong(2, snap.peerId);
                    insStmt.bindString(3, effName);
                    insStmt.bindString(4, effUser);
                    insStmt.bindString(5, effAbout);
                    insStmt.bindLong(6, effPhoto);
                    insStmt.bindLong(7, tsMs);
                    insStmt.executeInsert();
                    inserted++;
                    committedCacheUpdates.put(key, new ProfileHistoryEntry(
                            acc, snap.peerId, effName, effUser, effAbout, effPhoto, tsMs));
                }
                db.setTransactionSuccessful();
            } finally {
                if (insStmt != null) {
                    try { insStmt.close(); } catch (Throwable ignored) {}
                }
                if (db != null && inTx) {
                    try { db.endTransaction(); } catch (Throwable ignored) {}
                }
            }
            if (latestProfileCache != null && !committedCacheUpdates.isEmpty()) {
                latestProfileCache.putAll(committedCacheUpdates);
            }
            return inserted;
        }, 0);
    }

    public boolean recordPeerProfileSnapshot(int account, long peerId, String name,
                                             String username, String about, long photoId) {
        return recordPeerProfileSnapshot(account, peerId, name, username, about, photoId, System.currentTimeMillis());
    }

    /**
     * Records a peer profile snapshot into {@link #TABLE_PROFILE_HISTORY} ONLY when at least one
     * tracked field (name, username, about, photoId) changed from the newest stored snapshot.
     * Null string fields inherit the previous snapshot's value (partial Telegram updates).
     */
    public boolean recordPeerProfileSnapshot(int account, long peerId, String name,
                                             String username, String about, long photoId, long capturedAtMs) {
        if (peerId == 0L) return false;
        int acc = normAccount(account);
        String key = accountDialogKey(acc, peerId);
        ProfileHistoryEntry cached = latestProfileCache != null ? latestProfileCache.get(key) : null;
        if (cached != null) {
            String effName = name != null ? name : cached.name;
            String effUser = username != null ? username : cached.username;
            String effAbout = about != null ? about : cached.about;
            long effPhoto = photoId >= 0L ? photoId : cached.photoId;
            if (effName.equals(cached.name)
                    && effUser.equals(cached.username)
                    && effAbout.equals(cached.about)
                    && effPhoto == cached.photoId) {
                return false;
            }
        }
        return Boolean.TRUE.equals(runWithDbRetry("db_record_profile_hist", () -> {
            SQLiteDatabase db = getWritableDatabase();
            String prevName = "";
            String prevUser = "";
            String prevAbout = "";
            long prevPhoto = 0L;
            boolean hasPrev = false;
            try (Cursor c = db.query(TABLE_PROFILE_HISTORY,
                    new String[]{COL_PROF_NAME, COL_PROF_USERNAME, COL_PROF_ABOUT, COL_PROF_PHOTO_ID},
                    COL_ACCOUNT + "=? AND " + COL_PROF_PEER_ID + "=?",
                    new String[]{String.valueOf(acc), String.valueOf(peerId)},
                    null, null, COL_PROF_ID + " DESC", "1")) {
                if (c != null && c.moveToFirst()) {
                    hasPrev = true;
                    prevName = c.isNull(0) ? "" : c.getString(0);
                    prevUser = c.isNull(1) ? "" : c.getString(1);
                    prevAbout = c.isNull(2) ? "" : c.getString(2);
                    prevPhoto = c.getLong(3);
                }
            }
            String effName = name != null ? name : (hasPrev ? prevName : "");
            String effUser = username != null ? username : (hasPrev ? prevUser : "");
            String effAbout = about != null ? about : (hasPrev ? prevAbout : "");
            long effPhoto = photoId >= 0L ? photoId : (hasPrev ? prevPhoto : 0L);

            if (hasPrev
                    && effName.equals(prevName)
                    && effUser.equals(prevUser)
                    && effAbout.equals(prevAbout)
                    && effPhoto == prevPhoto) {
                if (latestProfileCache != null) {
                    latestProfileCache.put(key, new ProfileHistoryEntry(
                            acc, peerId, prevName, prevUser, prevAbout, prevPhoto, normalizeEpochMillis(capturedAtMs)));
                }
                return Boolean.FALSE;
            }
            long tsMs = normalizeEpochMillis(capturedAtMs);
            ContentValues cv = new ContentValues();
            cv.put(COL_ACCOUNT, acc);
            cv.put(COL_PROF_PEER_ID, peerId);
            cv.put(COL_PROF_NAME, effName);
            cv.put(COL_PROF_USERNAME, effUser);
            cv.put(COL_PROF_ABOUT, effAbout);
            cv.put(COL_PROF_PHOTO_ID, effPhoto);
            cv.put(COL_PROF_CAPTURED_AT, tsMs);
            db.insert(TABLE_PROFILE_HISTORY, null, cv);
            if (latestProfileCache != null) {
                latestProfileCache.put(key, new ProfileHistoryEntry(
                        acc, peerId, effName, effUser, effAbout, effPhoto, tsMs));
            }
            return Boolean.TRUE;
        }, Boolean.FALSE));
    }

    public List<ProfileHistoryEntry> getPeerProfileHistory(long peerId) {
        return getPeerProfileHistory(0, peerId);
    }

    public List<ProfileHistoryEntry> getPeerProfileHistory(int account, long peerId) {
        List<ProfileHistoryEntry> out = new ArrayList<>();
        if (peerId == 0L) return out;
        int acc = normAccount(account);
        try (Cursor c = getReadableDatabase().query(TABLE_PROFILE_HISTORY,
                new String[]{COL_PROF_NAME, COL_PROF_USERNAME, COL_PROF_ABOUT, COL_PROF_PHOTO_ID, COL_PROF_CAPTURED_AT},
                COL_ACCOUNT + "=? AND " + COL_PROF_PEER_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(peerId)},
                null, null, COL_PROF_CAPTURED_AT + " ASC, " + COL_PROF_ID + " ASC")) {
            if (c != null) {
                while (c.moveToNext()) {
                    out.add(new ProfileHistoryEntry(
                            acc,
                            peerId,
                            c.isNull(0) ? "" : c.getString(0),
                            c.isNull(1) ? "" : c.getString(1),
                            c.isNull(2) ? "" : c.getString(2),
                            c.getLong(3),
                            normalizeEpochMillis(c.getLong(4))));
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("db_get_profile_hist", t);
        }
        return out;
    }

    /**
     * Unified single-WAL-transaction flush entry point for {@link ColgramCryoWriteCoalescer} (CG64).
     * Persists immediate anti-delete tombstones, dialog tombstones, edits, media revisions, media
     * path backfills, collapsed spam, AND piggybacked shadow records + profile snapshots inside ONE
     * {@code BEGIN IMMEDIATE ... COMMIT} transaction using cached {@link SQLiteStatement}s.
     */
    void flushCoalescedVaultBatch(
            List<ColgramCryoWriteCoalescer.PendingDeleteMsg> delMsgs,
            List<ColgramCryoWriteCoalescer.PendingDeleteDlg> delDlgs,
            List<ColgramCryoWriteCoalescer.PendingEdit> edits,
            List<ColgramCryoWriteCoalescer.PendingMediaRev> mediaRevs,
            List<ColgramCryoWriteCoalescer.PendingMediaBackfill> mediaBackfills,
            List<ColgramCryoWriteCoalescer.PendingSpam> spams,
            List<ShadowMessageRecord> shadows,
            List<ProfileSnapshot> profiles) {
        if (closedForReplace) return;
        if (shadows != null && !shadows.isEmpty()) {
            for (int i = 0, n = shadows.size(); i < n; i++) {
                ShadowMessageRecord r = shadows.get(i);
                if (r != null && isValidMessageIdForDialog(r.dialogId, r.messageId)
                        && r.previewPath != null && !r.previewPath.isEmpty()) {
                    putShadowPreviewRam(r.account, r.dialogId, r.messageId, r.previewPath);
                }
            }
        }
        int[] addedCounts = new int[2]; // [0] = addedShadows, [1] = addedSpams
        runWithDbRetry("db_cryo_coalesced_batch", () -> {
            addedCounts[0] = 0;
            addedCounts[1] = 0;
            java.util.Map<String, ProfileHistoryEntry> committedProfileCache =
                    (profiles != null && !profiles.isEmpty()) ? new java.util.HashMap<>(profiles.size()) : null;
            SQLiteDatabase db = getWritableDatabase();
            synchronized (stmtCacheLock) {
                boolean inTx = false;
                try {
                    if (shadows != null && !shadows.isEmpty()) {
                        ensureShadowRowCountSeeded(db);
                    }
                    if (spams != null && !spams.isEmpty()) {
                        ensureCollapsedSpamRowCountSeeded(db);
                    }
                    db.beginTransaction();
                    inTx = true;

                    if (delMsgs != null && !delMsgs.isEmpty()) {
                        SQLiteStatement delStmt = getDeleteMsgInsertStmtLocked(db);
                        long defaultNow = System.currentTimeMillis();
                        for (int i = 0, n = delMsgs.size(); i < n; i++) {
                            ColgramCryoWriteCoalescer.PendingDeleteMsg m = delMsgs.get(i);
                            if (m == null || !isValidMessageIdForDialog(m.dialogId, m.messageId)) continue;
                            delStmt.clearBindings();
                            delStmt.bindLong(1, normAccount(m.account));
                            delStmt.bindLong(2, m.dialogId);
                            delStmt.bindLong(3, m.messageId);
                            delStmt.bindLong(4, m.deletedAtMs > 0L ? m.deletedAtMs : defaultNow);
                            delStmt.executeInsert();
                        }
                    }

                    if (delDlgs != null && !delDlgs.isEmpty()) {
                        SQLiteStatement dlgStmt = getDeleteDlgReplaceStmtLocked(db);
                        long defaultNow = System.currentTimeMillis();
                        for (int i = 0, n = delDlgs.size(); i < n; i++) {
                            ColgramCryoWriteCoalescer.PendingDeleteDlg d = delDlgs.get(i);
                            if (d == null || d.dialogId == 0L) continue;
                            dlgStmt.clearBindings();
                            dlgStmt.bindLong(1, normAccount(d.account));
                            dlgStmt.bindLong(2, d.dialogId);
                            dlgStmt.bindLong(3, d.deletedAtMs > 0L ? d.deletedAtMs : defaultNow);
                            dlgStmt.bindString(4, d.title == null ? "" : d.title);
                            dlgStmt.executeInsert();
                        }
                    }

                    if (edits != null && !edits.isEmpty()) {
                        SQLiteStatement editStmt = getEditInsertStmtLocked(db);
                        for (int i = 0, n = edits.size(); i < n; i++) {
                            ColgramCryoWriteCoalescer.PendingEdit e = edits.get(i);
                            if (e == null || e.dialogId == 0L || e.messageId == 0 || e.prevText == null) continue;
                            int acc = normAccount(e.account);
                            long tsMs = normalizeEpochMillis(e.editTimestampMs);
                            String normEntities = e.prevEntitiesJson == null ? "" : e.prevEntitiesJson;
                            boolean duplicate = false;
                            try (Cursor last = db.query(TABLE_EDITS,
                                    new String[]{COL_EDIT_PREV_TEXT, COL_EDIT_TIMESTAMP, COL_EDIT_ENTITIES},
                                    COL_ACCOUNT + "=? AND " + COL_EDIT_DIALOG_ID + "=? AND " + COL_EDIT_MSG_ID + "=?",
                                    new String[]{String.valueOf(acc), String.valueOf(e.dialogId), String.valueOf(e.messageId)},
                                    null, null, COL_EDIT_ID + " DESC", "1")) {
                                if (last != null && last.moveToFirst()) {
                                    String existing = last.getString(0);
                                    long lastTs = normalizeEpochMillis(last.getLong(1));
                                    String existingEnt = last.isNull(2) ? "" : last.getString(2);
                                    if (e.prevText.equals(existing) && normEntities.equals(existingEnt)) {
                                        duplicate = true;
                                    } else if (tsMs <= lastTs) {
                                        tsMs = lastTs + 1L;
                                    }
                                }
                            }
                            if (duplicate) continue;
                            editStmt.clearBindings();
                            editStmt.bindLong(1, acc);
                            editStmt.bindLong(2, e.dialogId);
                            editStmt.bindLong(3, e.messageId);
                            editStmt.bindString(4, e.prevText);
                            editStmt.bindLong(5, tsMs);
                            if (!normEntities.isEmpty()) editStmt.bindString(6, normEntities);
                            else editStmt.bindNull(6);
                            editStmt.executeInsert();
                        }
                    }

                    if (mediaRevs != null && !mediaRevs.isEmpty()) {
                        for (int i = 0, n = mediaRevs.size(); i < n; i++) {
                            ColgramCryoWriteCoalescer.PendingMediaRev mr = mediaRevs.get(i);
                            if (mr == null || mr.dialogId == 0L || mr.messageId == 0) continue;
                            saveMediaRevisionInTx(db, normAccount(mr.account), mr.dialogId, mr.messageId,
                                    mr.mediaType, mr.localPath, mr.fileName, mr.fileSize, mr.mimeType,
                                    mr.remoteId, mr.capturedAtMs, mr.mediaTlB64, mr.incomingFileVerified);
                        }
                    }

                    if (mediaBackfills != null && !mediaBackfills.isEmpty()) {
                        for (int i = 0, n = mediaBackfills.size(); i < n; i++) {
                            ColgramCryoWriteCoalescer.PendingMediaBackfill bf = mediaBackfills.get(i);
                            if (bf == null || bf.dialogId == 0L || bf.messageId == 0
                                    || bf.localPath == null || bf.localPath.isEmpty()) continue;
                            int acc = normAccount(bf.account);
                            ContentValues cv = new ContentValues();
                            cv.put(COL_MEDIA_PATH, bf.localPath);
                            if (bf.fileSize > 0L) {
                                cv.put(COL_MEDIA_SIZE, bf.fileSize);
                            }
                            if (bf.remoteId != 0L) {
                                db.update(TABLE_MEDIA, cv,
                                        COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND "
                                                + COL_MEDIA_MSG_ID + "=? AND " + COL_MEDIA_REMOTE_ID + "=?",
                                        new String[]{String.valueOf(acc), String.valueOf(bf.dialogId),
                                                String.valueOf(bf.messageId), String.valueOf(bf.remoteId)});
                            } else {
                                db.update(TABLE_MEDIA, cv,
                                        COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND "
                                                + COL_MEDIA_MSG_ID + "=? AND (" + COL_MEDIA_PATH + " IS NULL OR " + COL_MEDIA_PATH + "='')",
                                        new String[]{String.valueOf(acc), String.valueOf(bf.dialogId), String.valueOf(bf.messageId)});
                            }
                        }
                    }

                    if (spams != null && !spams.isEmpty()) {
                        SQLiteStatement spamStmt = getSpamReplaceStmtLocked(db);
                        long defaultNow = System.currentTimeMillis();
                        for (int i = 0, n = spams.size(); i < n; i++) {
                            ColgramCryoWriteCoalescer.PendingSpam s = spams.get(i);
                            if (s == null || s.dialogId == 0L || s.messageId == 0) continue;
                            String safeReason = (s.reason == null || s.reason.isEmpty()) ? "spam" : s.reason;
                            spamStmt.clearBindings();
                            spamStmt.bindLong(1, normAccount(s.account));
                            spamStmt.bindLong(2, s.dialogId);
                            spamStmt.bindLong(3, s.messageId);
                            spamStmt.bindLong(4, s.senderId);
                            spamStmt.bindString(5, safeReason);
                            spamStmt.bindLong(6, s.collapsedAtMs > 0L ? s.collapsedAtMs : defaultNow);
                            spamStmt.executeInsert();
                            addedCounts[1]++;
                        }
                    }

                    if (shadows != null && !shadows.isEmpty()) {
                        addedCounts[0] = writeShadowRecordsInTxLocked(db, shadows);
                    }

                    if (profiles != null && !profiles.isEmpty()) {
                        SQLiteStatement profStmt = getProfileInsertStmtLocked(db);
                        for (int i = 0, n = profiles.size(); i < n; i++) {
                            ProfileSnapshot snap = profiles.get(i);
                            if (snap == null || snap.peerId == 0L) continue;
                            int acc = normAccount(snap.account);
                            String key = accountDialogKey(acc, snap.peerId);
                            ProfileHistoryEntry prevEntry = committedProfileCache.get(key);
                            if (prevEntry == null && latestProfileCache != null) {
                                prevEntry = latestProfileCache.get(key);
                            }
                            String prevName = "";
                            String prevUser = "";
                            String prevAbout = "";
                            long prevPhoto = 0L;
                            boolean hasPrev = prevEntry != null;
                            if (hasPrev) {
                                prevName = prevEntry.name;
                                prevUser = prevEntry.username;
                                prevAbout = prevEntry.about;
                                prevPhoto = prevEntry.photoId;
                            } else {
                                try (Cursor c = db.query(TABLE_PROFILE_HISTORY,
                                        new String[]{COL_PROF_NAME, COL_PROF_USERNAME, COL_PROF_ABOUT, COL_PROF_PHOTO_ID},
                                        COL_ACCOUNT + "=? AND " + COL_PROF_PEER_ID + "=?",
                                        new String[]{String.valueOf(acc), String.valueOf(snap.peerId)},
                                        null, null, COL_PROF_ID + " DESC", "1")) {
                                    if (c != null && c.moveToFirst()) {
                                        hasPrev = true;
                                        prevName = c.isNull(0) ? "" : c.getString(0);
                                        prevUser = c.isNull(1) ? "" : c.getString(1);
                                        prevAbout = c.isNull(2) ? "" : c.getString(2);
                                        prevPhoto = c.getLong(3);
                                    }
                                }
                            }
                            String effName = snap.name != null ? snap.name : (hasPrev ? prevName : "");
                            String effUser = snap.username != null ? snap.username : (hasPrev ? prevUser : "");
                            String effAbout = snap.about != null ? snap.about : (hasPrev ? prevAbout : "");
                            long effPhoto = snap.photoId >= 0L ? snap.photoId : (hasPrev ? prevPhoto : 0L);
                            long tsMs = normalizeEpochMillis(snap.capturedAtMs);
                            if (hasPrev
                                    && effName.equals(prevName)
                                    && effUser.equals(prevUser)
                                    && effAbout.equals(prevAbout)
                                    && effPhoto == prevPhoto) {
                                committedProfileCache.put(key, new ProfileHistoryEntry(
                                        acc, snap.peerId, prevName, prevUser, prevAbout, prevPhoto, tsMs));
                                continue;
                            }
                            profStmt.clearBindings();
                            profStmt.bindLong(1, acc);
                            profStmt.bindLong(2, snap.peerId);
                            profStmt.bindString(3, effName);
                            profStmt.bindString(4, effUser);
                            profStmt.bindString(5, effAbout);
                            profStmt.bindLong(6, effPhoto);
                            profStmt.bindLong(7, tsMs);
                            profStmt.executeInsert();
                            committedProfileCache.put(key, new ProfileHistoryEntry(
                                    acc, snap.peerId, effName, effUser, effAbout, effPhoto, tsMs));
                        }
                    }

                    db.setTransactionSuccessful();
                } finally {
                    if (db != null && inTx) try { db.endTransaction(); } catch (Throwable ignored) {}
                }
            }
            if (latestProfileCache != null && committedProfileCache != null && !committedProfileCache.isEmpty()) {
                latestProfileCache.putAll(committedProfileCache);
            }
            return Boolean.TRUE;
        }, Boolean.FALSE);

        if (addedCounts[0] > 0) {
            int totalShadows = shadowRowCount.addAndGet(addedCounts[0]);
            if (totalShadows > MAX_SHADOW_MESSAGES_ROWS) {
                try { pruneShadowOverflow(getWritableDatabase()); } catch (Throwable ignored) {}
            }
        }
        if (addedCounts[1] > 0) {
            int totalSpam = collapsedSpamRowCount.addAndGet(addedCounts[1]);
            if (totalSpam > MAX_COLLAPSED_SPAM_ROWS) {
                try { pruneCollapsedSpamOverflow(getWritableDatabase()); } catch (Throwable ignored) {}
            }
        }
    }

    private void saveMediaRevisionInTx(SQLiteDatabase db, int acc, long dialogId, int messageId, int mediaType,
                                       String localPath, String fileName, long fileSize,
                                       String mimeType, long remoteId, long capturedAt,
                                       String mediaTlB64, boolean incomingFileVerified) {
        long tsMs = normalizeEpochMillis(capturedAt);
        String cleanTl = (mediaTlB64 != null && !mediaTlB64.isEmpty()) ? mediaTlB64 : null;
        try (Cursor last = db.query(TABLE_MEDIA,
                new String[]{COL_MEDIA_ID, COL_MEDIA_REMOTE_ID, COL_MEDIA_FILE_NAME,
                        COL_MEDIA_TIMESTAMP, COL_MEDIA_PATH, COL_MEDIA_TL},
                COL_ACCOUNT + "=? AND " + COL_MEDIA_DIALOG_ID + "=? AND " + COL_MEDIA_MSG_ID + "=?",
                new String[]{String.valueOf(acc), String.valueOf(dialogId), String.valueOf(messageId)},
                null, null, COL_MEDIA_ID + " DESC", "1")) {
            if (last != null && last.moveToFirst()) {
                long existingRowId = last.getLong(0);
                long existingRemote = last.getLong(1);
                String existingName = last.isNull(2) ? null : last.getString(2);
                long lastTs = normalizeEpochMillis(last.getLong(3));
                String existingPath = last.isNull(4) ? null : last.getString(4);
                String existingTl = last.isNull(5) ? null : last.getString(5);
                boolean sameRemote = (remoteId != 0 && existingRemote == remoteId)
                        || (remoteId == 0 && existingName != null && existingName.equals(fileName));
                if (sameRemote) {
                    ContentValues patch = new ContentValues();
                    boolean existingValidFile = existingPath != null && !existingPath.isEmpty();
                    boolean existingThumbOnly = existingValidFile && existingPath.contains("_thumb_");
                    boolean incomingValidFile = incomingFileVerified && localPath != null && !localPath.isEmpty();
                    boolean incomingFullFile = incomingValidFile && !localPath.contains("_thumb_");
                    if ((!existingValidFile && incomingValidFile) || (existingThumbOnly && incomingFullFile)) {
                        patch.put(COL_MEDIA_PATH, localPath);
                        if (fileSize > 0) {
                            patch.put(COL_MEDIA_SIZE, fileSize);
                        }
                    }
                    if ((existingTl == null || existingTl.isEmpty()) && cleanTl != null) {
                        patch.put(COL_MEDIA_TL, cleanTl);
                    }
                    if (patch.size() > 0) {
                        db.update(TABLE_MEDIA, patch, COL_MEDIA_ID + "=?",
                                new String[]{String.valueOf(existingRowId)});
                    }
                    return;
                }
                if (tsMs <= lastTs) {
                    tsMs = lastTs + 1L;
                }
            }
        }
        ContentValues values = new ContentValues();
        values.put(COL_ACCOUNT, acc);
        values.put(COL_MEDIA_DIALOG_ID, dialogId);
        values.put(COL_MEDIA_MSG_ID, messageId);
        values.put(COL_MEDIA_TIMESTAMP, tsMs);
        values.put(COL_MEDIA_TYPE, mediaType);
        values.put(COL_MEDIA_PATH, localPath);
        values.put(COL_MEDIA_FILE_NAME, fileName);
        values.put(COL_MEDIA_SIZE, fileSize);
        values.put(COL_MEDIA_MIME, mimeType);
        values.put(COL_MEDIA_REMOTE_ID, remoteId);
        if (cleanTl != null) {
            values.put(COL_MEDIA_TL, cleanTl);
        }
        db.insert(TABLE_MEDIA, null, values);
        if (mediaRevisionProbeCache != null) {
            synchronized (mediaRevisionProbeCache) {
                mediaRevisionProbeCache.put(accountMsgKey(acc, dialogId, messageId), Boolean.TRUE);
            }
        }
    }

    public int getShadowMessageCount() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM " + TABLE_SHADOW_MESSAGES, null)) {
            if (c != null && c.moveToFirst()) return c.getInt(0);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static final class ZlibDeflateScratch {
        final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        final byte[] buf = new byte[2048];
        final ByteArrayOutputStream bos = new ByteArrayOutputStream(512);
    }

    private static final class ZlibInflateScratch {
        final Inflater inflater = new Inflater();
        final byte[] buf = new byte[2048];
        final ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
    }

    private static final ThreadLocal<ZlibDeflateScratch> ZLIB_DEFLATE_LOCAL =
            ThreadLocal.withInitial(ZlibDeflateScratch::new);
    private static final ThreadLocal<ZlibInflateScratch> ZLIB_INFLATE_LOCAL =
            ThreadLocal.withInitial(ZlibInflateScratch::new);

    public static byte[] zlibCompressBytes(byte[] raw) {
        if (raw == null || raw.length == 0) return new byte[0];
        ZlibDeflateScratch scratch = ZLIB_DEFLATE_LOCAL.get();
        Deflater deflater = scratch.deflater;
        try {
            deflater.reset();
            scratch.bos.reset();
            deflater.setInput(raw);
            deflater.finish();
            byte[] buf = scratch.buf;
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n <= 0) break;
                scratch.bos.write(buf, 0, n);
            }
            return scratch.bos.toByteArray();
        } catch (Throwable ignored) {
            return raw;
        } finally {
            try { deflater.reset(); } catch (Throwable ignored) {}
        }
    }

    public static byte[] zlibDecompressBytes(byte[] compressed) {
        if (compressed == null || compressed.length == 0) return new byte[0];
        ZlibInflateScratch scratch = ZLIB_INFLATE_LOCAL.get();
        Inflater inflater = scratch.inflater;
        try {
            inflater.reset();
            scratch.bos.reset();
            inflater.setInput(compressed);
            byte[] buf = scratch.buf;
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n <= 0) break;
                scratch.bos.write(buf, 0, n);
            }
            return scratch.bos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { inflater.reset(); } catch (Throwable ignored) {}
        }
    }
}
