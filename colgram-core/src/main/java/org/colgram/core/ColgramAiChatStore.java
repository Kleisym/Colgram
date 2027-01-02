package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Persistent multi-session chat history store for Koliti AI.
 * Supports creating new chats, switching between saved conversations,
 * auto-titling from the first user prompt, renaming, and deleting chats.
 */
public final class ColgramAiChatStore {

    public static final class ChatMessage {
        public final String role; // "user" or "assistant"
        public final String text;
        public final String footer;
        public final long timestampMs;
        public final List<String> mediaPaths;

        public ChatMessage(String role, String text, String footer, long timestampMs) {
            this(role, text, footer, timestampMs, null);
        }

        public ChatMessage(String role, String text, String footer, long timestampMs, List<String> mediaPaths) {
            this.role = role == null ? "assistant" : role;
            this.text = text == null ? "" : text;
            this.footer = footer == null ? "" : footer;
            this.timestampMs = timestampMs;
            if (mediaPaths != null && !mediaPaths.isEmpty()) {
                List<String> clean = new ArrayList<>();
                for (String p : mediaPaths) {
                    if (p != null && !p.trim().isEmpty()) {
                        clean.add(p.trim());
                    }
                }
                this.mediaPaths = Collections.unmodifiableList(clean);
            } else {
                this.mediaPaths = Collections.emptyList();
            }
        }
    }

    public static final class ChatSession {
        public final String id;
        public String title;
        public long boundDialogId; // 0L = independent Koliti chat; != 0L = linked to a specific Telegram chat/channel
        public String boundChatTitle;
        public long createdAtMs;
        public long updatedAtMs;
        public volatile int unreadCount = 0;
        public final List<ChatMessage> messages = new java.util.concurrent.CopyOnWriteArrayList<>();

        public List<ChatMessage> getMessagesSnapshot() {
            return new ArrayList<>(messages);
        }

        private ChatSession snapshotCopy() {
            ChatSession copy = new ChatSession(id, title, boundDialogId, boundChatTitle, createdAtMs, updatedAtMs);
            copy.unreadCount = this.unreadCount;
            copy.messages.addAll(messages);
            return copy;
        }

        public ChatSession(String id, String title, long createdAtMs, long updatedAtMs) {
            this(id, title, 0L, "", createdAtMs, updatedAtMs);
        }

        public ChatSession(String id, String title, long boundDialogId, String boundChatTitle, long createdAtMs, long updatedAtMs) {
            this.id = id;
            this.title = title == null || title.trim().isEmpty() ? "Новый чат" : title.trim();
            this.boundDialogId = boundDialogId;
            this.boundChatTitle = boundChatTitle == null ? "" : boundChatTitle.trim();
            this.createdAtMs = createdAtMs;
            this.updatedAtMs = updatedAtMs;
        }
    }

    public static final int MAX_SESSIONS = 500;
    public static final int MAX_MESSAGES_PER_SESSION = 2000;
    private static final long SAVE_DEBOUNCE_MS = 1800L;
    private static final Object LOCK = new Object();
    private static final java.util.concurrent.ExecutorService SAVE_EXEC = createSaveExecutor();
    private static final java.util.concurrent.ScheduledThreadPoolExecutor SAVE_SCHED = createSaveScheduler();

    private static java.util.concurrent.ExecutorService createSaveExecutor() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                1,
                1,
                30L,
                java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "koliti-chat-store-io");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static java.util.concurrent.ScheduledThreadPoolExecutor createSaveScheduler() {
        java.util.concurrent.ScheduledThreadPoolExecutor sched =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(r, "koliti-chat-store-debounce");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    return t;
                });
        sched.setKeepAliveTime(30L, java.util.concurrent.TimeUnit.SECONDS);
        sched.allowCoreThreadTimeOut(true);
        sched.setRemoveOnCancelPolicy(true);
        return sched;
    }

    private static File storeFile;
    private static File legacyStoreFile;
    private static final List<ChatSession> sessions = new ArrayList<>();
    private static String activeSessionId = "";
    private static boolean loaded = false;
    private static volatile boolean saveDirty = false;
    private static java.util.concurrent.ScheduledFuture<?> pendingSaveFuture;

    private ColgramAiChatStore() {}

    /** Immediately flushes any debounced chat-history write on the background I/O thread. */
    public static void flushPendingSavesAsync() {
        synchronized (LOCK) {
            if (pendingSaveFuture != null) {
                pendingSaveFuture.cancel(false);
                pendingSaveFuture = null;
            }
            if (!saveDirty || storeFile == null) {
                return;
            }
            saveDirty = false;
            enqueueSnapshotWriteLocked();
        }
    }

    private static void flushPendingSaves() {
        synchronized (LOCK) {
            if (pendingSaveFuture != null) {
                pendingSaveFuture.cancel(false);
                pendingSaveFuture = null;
            }
            if (saveDirty && storeFile != null) {
                saveDirty = false;
                enqueueSnapshotWriteLocked();
            }
        }
        try {
            SAVE_EXEC.submit(() -> {}).get(3000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    private static void flushPendingSavesHoldingLock() {
        if (pendingSaveFuture != null) {
            pendingSaveFuture.cancel(false);
            pendingSaveFuture = null;
        }
        if (saveDirty && storeFile != null) {
            saveDirty = false;
            enqueueSnapshotWriteLocked();
        }
        try {
            SAVE_EXEC.submit(() -> {}).get(3000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    public static void init(File baseFilesDir) {
        if (baseFilesDir == null) return;
        synchronized (LOCK) {
            File gzFile = new File(baseFilesDir, "koliti_chat_history_v2.json.gz");
            File oldJson = new File(baseFilesDir, "koliti_chat_history_v1.json");
            if (storeFile != null && storeFile.equals(gzFile) && loaded) {
                return;
            }
            storeFile = gzFile;
            legacyStoreFile = oldJson;
            loadLocked();
        }
    }

    /** Pre-warms chat history store on the background I/O executor without blocking the UI thread. */
    public static void initAsync(android.content.Context context) {
        if (context == null) return;
        final File dir;
        try {
            android.content.Context app = context.getApplicationContext();
            dir = (app != null ? app : context).getFilesDir();
        } catch (Throwable ignored) {
            return;
        }
        initAsync(dir);
    }

    /** Pre-warms chat history store from {@code baseFilesDir} on the background I/O executor. */
    public static void initAsync(final File baseFilesDir) {
        if (baseFilesDir == null) return;
        SAVE_EXEC.execute(() -> {
            try {
                init(baseFilesDir);
            } catch (Throwable ignored) {}
        });
    }

    public static ChatSession getOrCreateActiveSession() {
        synchronized (LOCK) {
            for (ChatSession s : sessions) {
                if (s.id.equals(activeSessionId)) {
                    return s;
                }
            }
            if (!sessions.isEmpty()) {
                activeSessionId = sessions.get(0).id;
                return sessions.get(0);
            }
            return createNewSessionLocked("Новый чат");
        }
    }

    public static ChatSession getOrCreateSessionForDialog(long dialogId, String chatTitle) {
        synchronized (LOCK) {
            if (dialogId != 0L) {
                for (ChatSession s : sessions) {
                    if (s.boundDialogId == dialogId) {
                        activeSessionId = s.id;
                        return s;
                    }
                }
                String title = (chatTitle != null && !chatTitle.trim().isEmpty()) ? chatTitle.trim() : "Чат";
                ChatSession created = createNewSessionLocked(title, dialogId, title);
                saveLocked();
                return created;
            }
            for (ChatSession s : sessions) {
                if (s.id.equals(activeSessionId) && s.boundDialogId == 0L) {
                    return s;
                }
            }
            for (ChatSession s : sessions) {
                if (s.boundDialogId == 0L) {
                    activeSessionId = s.id;
                    return s;
                }
            }
            ChatSession created = createNewSessionLocked("Новый чат", 0L, "");
            saveLocked();
            return created;
        }
    }

    public static ChatSession createNewSession(String title) {
        return createNewSession(title, 0L, "");
    }

    public static ChatSession createNewSession(String title, long boundDialogId, String boundChatTitle) {
        synchronized (LOCK) {
            ChatSession s = createNewSessionLocked(title, boundDialogId, boundChatTitle);
            saveLocked();
            return s;
        }
    }

    private static ChatSession createNewSessionLocked(String title) {
        return createNewSessionLocked(title, 0L, "");
    }

    private static ChatSession createNewSessionLocked(String title, long boundDialogId, String boundChatTitle) {
        long now = System.currentTimeMillis();
        String id = "chat_" + now + "_" + UUID.randomUUID().toString().substring(0, 6);
        ChatSession s = new ChatSession(id, title, boundDialogId, boundChatTitle, now, now);
        sessions.add(0, s);
        activeSessionId = s.id;
        while (sessions.size() > MAX_SESSIONS) {
            sessions.remove(sessions.size() - 1);
        }
        return s;
    }

    public static ChatSession switchSession(String sessionId) {
        synchronized (LOCK) {
            for (ChatSession s : sessions) {
                if (s.id.equals(sessionId)) {
                    activeSessionId = s.id;
                    saveLocked();
                    return s;
                }
            }
            return getOrCreateActiveSession();
        }
    }

    public static void appendMessage(String sessionId, String role, String text, String footer) {
        appendMessage(sessionId, role, text, footer, null);
    }

    public static boolean removeTrailingUnansweredUserMessage(String sessionId, String expectedText) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        String cleanExp = expectedText == null ? "" : expectedText.trim();
        synchronized (LOCK) {
            ChatSession target = null;
            for (ChatSession s : sessions) {
                if (s.id.equals(sessionId)) {
                    target = s;
                    break;
                }
            }
            if (target == null || target.messages.isEmpty()) return false;
            ChatMessage last = target.messages.get(target.messages.size() - 1);
            if (!"user".equals(last.role)) return false;
            if (!cleanExp.isEmpty() && !cleanExp.equals(last.text.trim())) return false;
            target.messages.remove(target.messages.size() - 1);
            target.updatedAtMs = System.currentTimeMillis();
            saveLocked();
            return true;
        }
    }

    public static void appendMessage(String sessionId, String role, String text, String footer, List<String> mediaPaths) {
        boolean hasText = text != null && !text.trim().isEmpty();
        boolean hasMedia = mediaPaths != null && !mediaPaths.isEmpty();
        if (!hasText && !hasMedia) return;
        String cleanText = hasText ? text.trim() : "";
        synchronized (LOCK) {
            ChatSession target = null;
            for (ChatSession s : sessions) {
                if (s.id.equals(sessionId)) {
                    target = s;
                    break;
                }
            }
            if (target == null) {
                if (sessionId != null && !sessionId.isEmpty()) {
                    return;
                }
                target = getOrCreateActiveSession();
            }
            long now = System.currentTimeMillis();
            // Dedup consecutive identical unanswered user messages (prevents double "ку" bubbles on double-tap/retry).
            if ("user".equals(role) && !hasMedia && !target.messages.isEmpty()) {
                ChatMessage last = target.messages.get(target.messages.size() - 1);
                if ("user".equals(last.role)
                        && (last.mediaPaths == null || last.mediaPaths.isEmpty())
                        && cleanText.equals(last.text.trim())
                        && (now - last.timestampMs < 60_000L)) {
                    return;
                }
            }
            if ("user".equals(role) && (target.messages.isEmpty() || "Новый чат".equals(target.title))) {
                target.title = makeAutoTitle(hasText ? cleanText : "Изображение");
            }
            target.messages.add(new ChatMessage(role, cleanText, footer == null ? "" : footer, now, mediaPaths));
            while (target.messages.size() > MAX_MESSAGES_PER_SESSION) {
                target.messages.remove(0);
            }
            target.updatedAtMs = now;
            sortSessionsLocked();
            saveLocked();
        }
    }

    public static void deleteSession(String sessionId) {
        synchronized (LOCK) {
            for (int i = 0; i < sessions.size(); i++) {
                if (sessions.get(i).id.equals(sessionId)) {
                    sessions.remove(i);
                    break;
                }
            }
            if (activeSessionId.equals(sessionId)) {
                activeSessionId = sessions.isEmpty() ? "" : sessions.get(0).id;
            }
            saveLocked();
        }
    }

    public static void clearActiveSessionMessages() {
        synchronized (LOCK) {
            ChatSession cur = getOrCreateActiveSession();
            cur.messages.clear();
            cur.title = "Новый чат";
            cur.unreadCount = 0;
            cur.updatedAtMs = System.currentTimeMillis();
            saveLocked();
        }
    }

    public static int markSessionUnread(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return 0;
        synchronized (LOCK) {
            for (ChatSession s : sessions) {
                if (s.id.equals(sessionId)) {
                    int next = Math.max(0, s.unreadCount) + 1;
                    s.unreadCount = next;
                    s.updatedAtMs = System.currentTimeMillis();
                    sortSessionsLocked();
                    saveLocked();
                    return next;
                }
            }
            return 0;
        }
    }

    public static boolean clearSessionUnread(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        synchronized (LOCK) {
            for (ChatSession s : sessions) {
                if (s.id.equals(sessionId)) {
                    if (s.unreadCount > 0) {
                        s.unreadCount = 0;
                        saveLocked();
                        return true;
                    }
                    return false;
                }
            }
            return false;
        }
    }

    public static int getTotalUnreadCount() {
        synchronized (LOCK) {
            int total = 0;
            for (ChatSession s : sessions) {
                if (s.unreadCount > 0) {
                    total += s.unreadCount;
                }
            }
            return total;
        }
    }

    public static String getLatestUnreadSessionId() {
        synchronized (LOCK) {
            String bestId = "";
            long bestUpdated = Long.MIN_VALUE;
            for (ChatSession s : sessions) {
                if (s.unreadCount > 0 && s.updatedAtMs >= bestUpdated) {
                    bestUpdated = s.updatedAtMs;
                    bestId = s.id;
                }
            }
            return bestId;
        }
    }

    public static List<ChatMessage> getSessionMessages(String sessionId) {
        synchronized (LOCK) {
            if (sessionId != null) {
                for (ChatSession s : sessions) {
                    if (s.id.equals(sessionId)) {
                        return new ArrayList<>(s.messages);
                    }
                }
            }
            return Collections.emptyList();
        }
    }

    public static List<ChatSession> listSessions() {
        synchronized (LOCK) {
            sortSessionsLocked();
            List<ChatSession> out = new ArrayList<>(sessions.size());
            for (ChatSession s : sessions) {
                out.add(s.snapshotCopy());
            }
            return out;
        }
    }

    public static List<ColgramAiContextEngine.ConversationTurn> toConversationTurns(ChatSession session, int maxTurns) {
        List<ColgramAiContextEngine.ConversationTurn> turns = new ArrayList<>();
        if (session == null) return turns;
        synchronized (LOCK) {
            String pendingUser = null;
            for (ChatMessage m : session.messages) {
                if ("user".equals(m.role)) {
                    pendingUser = m.text;
                } else if ("assistant".equals(m.role) && pendingUser != null) {
                    turns.add(new ColgramAiContextEngine.ConversationTurn(pendingUser, m.text));
                    pendingUser = null;
                }
            }
        }
        if (turns.size() > maxTurns) {
            return new ArrayList<>(turns.subList(turns.size() - maxTurns, turns.size()));
        }
        return turns;
    }

    public static String makeAutoTitle(String firstPrompt) {
        if (firstPrompt == null) return "Новый чат";
        String clean = firstPrompt.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return "Новый чат";
        return clean.length() <= 38 ? clean : clean.substring(0, 37).trim() + "…";
    }

    private static void sortSessionsLocked() {
        Collections.sort(sessions, new Comparator<ChatSession>() {
            @Override
            public int compare(ChatSession a, ChatSession b) {
                return Long.compare(b.updatedAtMs, a.updatedAtMs);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void loadLocked() {
        flushPendingSavesHoldingLock();
        List<ChatSession> preInitSessions = new ArrayList<>(sessions);
        String preInitActiveId = activeSessionId;
        sessions.clear();
        activeSessionId = "";
        loaded = true;
        File source = (storeFile != null && storeFile.isFile())
                ? storeFile
                : ((legacyStoreFile != null && legacyStoreFile.isFile()) ? legacyStoreFile : null);
        if (source == null) {
            sessions.addAll(preInitSessions);
            activeSessionId = preInitActiveId;
            return;
        }
        boolean migratedFromLegacy = (source == legacyStoreFile);
        boolean corruptFile = false;
        boolean migratedFromPlain = false;
        try {
            byte[] fileBytes = readFileAllBytes(source);
            byte[] rawBytes = null;
            if (fileBytes != null && fileBytes.length > 0) {
                if (isSealedStorePayload(fileBytes)) {
                    rawBytes = unsealStorePayload(fileBytes);
                } else {
                    rawBytes = ColgramStorageOptimizer.readGzipOrPlainBytes(source);
                    migratedFromPlain = (rawBytes != null && rawBytes.length > 0);
                }
            }
            if (rawBytes == null || rawBytes.length == 0) {
                corruptFile = source.length() > 0L;
            } else {
                String jsonStr = new String(rawBytes, StandardCharsets.UTF_8);
                Object parsed = new MiniJsonParser(jsonStr).parseValue();
                if (!(parsed instanceof Map)) {
                    corruptFile = true;
                } else {
                    Map<String, Object> root = (Map<String, Object>) parsed;
                    activeSessionId = asString(root.get("activeId"), "");
                    Object rawSessions = root.get("sessions");
                    if (rawSessions instanceof List) {
                        for (Object item : (List<Object>) rawSessions) {
                            if (!(item instanceof Map)) continue;
                            Map<String, Object> o = (Map<String, Object>) item;
                            String id = asString(o.get("id"), "");
                            if (id.isEmpty()) continue;
                            ChatSession s = new ChatSession(
                                    id,
                                    asString(o.get("title"), "Чат"),
                                    asLong(o.get("boundDialogId"), 0L),
                                    asString(o.get("boundChatTitle"), ""),
                                    asLong(o.get("createdAt"), 0L),
                                    asLong(o.get("updatedAt"), 0L));
                            s.unreadCount = (int) Math.max(0L, asLong(o.get("u"), 0L));
                            Object rawMsgs = o.get("messages");
                            if (rawMsgs instanceof List) {
                                for (Object mi : (List<Object>) rawMsgs) {
                                    if (!(mi instanceof Map)) continue;
                                    Map<String, Object> mo = (Map<String, Object>) mi;
                                    List<String> loadedMedia = null;
                                    Object rawMedia = mo.get("media");
                                    if (rawMedia instanceof List) {
                                        loadedMedia = new ArrayList<>();
                                        for (Object mp : (List<Object>) rawMedia) {
                                            if (mp instanceof String && !((String) mp).trim().isEmpty()) {
                                                loadedMedia.add(((String) mp).trim());
                                            }
                                        }
                                    }
                                    s.messages.add(new ChatMessage(
                                            asString(mo.get("role"), "assistant"),
                                            asString(mo.get("text"), ""),
                                            asString(mo.get("footer"), ""),
                                            asLong(mo.get("ts"), 0L),
                                            loadedMedia
                                    ));
                                }
                            }
                            while (s.messages.size() > MAX_MESSAGES_PER_SESSION) {
                                s.messages.remove(0);
                            }
                            sessions.add(s);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            corruptFile = true;
        }
        if (corruptFile) {
            backupCorruptFile(source);
        }
        // Merge any pre-init in-memory sessions instead of discarding them.
        if (!preInitSessions.isEmpty()) {
            java.util.Set<String> existingIds = new java.util.HashSet<>();
            for (ChatSession s : sessions) existingIds.add(s.id);
            for (ChatSession pre : preInitSessions) {
                if (pre != null && !existingIds.contains(pre.id)) {
                    sessions.add(pre);
                    existingIds.add(pre.id);
                }
            }
            if (activeSessionId.isEmpty() && preInitActiveId != null && !preInitActiveId.isEmpty()) {
                activeSessionId = preInitActiveId;
            }
        }
        sortSessionsLocked();
        while (sessions.size() > MAX_SESSIONS) {
            sessions.remove(sessions.size() - 1);
        }
        if ((migratedFromLegacy || migratedFromPlain) && !corruptFile) {
            saveLocked(false);
        }
    }

    private static void backupCorruptFile(File source) {
        if (source == null || !source.isFile()) return;
        File parent = source.getParentFile();
        if (parent == null) return;
        File bak = new File(parent, source.getName() + ".bak");
        try {
            if (!source.renameTo(bak)) {
                try (FileInputStream fis = new FileInputStream(source);
                     FileOutputStream fos = new FileOutputStream(bak)) {
                    byte[] buf = new byte[4096];
                    int r;
                    while ((r = fis.read(buf)) != -1) fos.write(buf, 0, r);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void saveLocked() {
        saveLocked(true);
    }

    private static void saveLocked(boolean async) {
        if (storeFile == null) return;
        if (async) {
            saveDirty = true;
            if (pendingSaveFuture == null || pendingSaveFuture.isDone()) {
                try {
                    pendingSaveFuture = SAVE_SCHED.schedule(() -> {
                        synchronized (LOCK) {
                            pendingSaveFuture = null;
                            if (!saveDirty || storeFile == null) {
                                return;
                            }
                            saveDirty = false;
                            enqueueSnapshotWriteLocked();
                        }
                    }, SAVE_DEBOUNCE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    saveDirty = false;
                    enqueueSnapshotWriteLocked();
                }
            }
            return;
        }
        if (pendingSaveFuture != null) {
            pendingSaveFuture.cancel(false);
            pendingSaveFuture = null;
        }
        saveDirty = false;
        final Runnable writeTask = buildSnapshotWriteTaskLocked();
        if (writeTask != null) {
            flushPendingSavesHoldingLock();
            writeTask.run();
        }
    }

    private static void enqueueSnapshotWriteLocked() {
        final Runnable writeTask = buildSnapshotWriteTaskLocked();
        if (writeTask != null) {
            SAVE_EXEC.execute(writeTask);
        }
    }

    private static Runnable buildSnapshotWriteTaskLocked() {
        if (storeFile == null) return null;
        try {
            // Snapshot lightweight immutable refs under LOCK; serialize JSON off the caller thread on SAVE_EXEC.
            final String snapActiveId = activeSessionId;
            final File targetStore = storeFile;
            final File targetLegacy = legacyStoreFile;
            final List<ChatSession> snapSessions = new ArrayList<>(sessions.size());
            for (ChatSession s : sessions) {
                snapSessions.add(s.snapshotCopy());
            }
            return () -> {
                try {
                    File parent = targetStore.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    StringBuilder sb = new StringBuilder(Math.max(1024, snapSessions.size() * 256));
                    sb.append("{\"activeId\":");
                    appendJsonString(sb, snapActiveId);
                    sb.append(",\"sessions\":[");
                    for (int i = 0; i < snapSessions.size(); i++) {
                        if (i > 0) sb.append(',');
                        ChatSession s = snapSessions.get(i);
                        sb.append("{\"id\":");
                        appendJsonString(sb, s.id);
                        sb.append(",\"title\":");
                        appendJsonString(sb, s.title);
                        sb.append(",\"boundDialogId\":").append(s.boundDialogId);
                        sb.append(",\"boundChatTitle\":");
                        appendJsonString(sb, s.boundChatTitle);
                        sb.append(",\"createdAt\":").append(s.createdAtMs);
                        sb.append(",\"updatedAt\":").append(s.updatedAtMs);
                        if (s.unreadCount > 0) {
                            sb.append(",\"u\":").append(s.unreadCount);
                        }
                        sb.append(",\"messages\":[");
                        for (int j = 0; j < s.messages.size(); j++) {
                            if (j > 0) sb.append(',');
                            ChatMessage m = s.messages.get(j);
                            sb.append("{\"role\":");
                            appendJsonString(sb, m.role);
                            sb.append(",\"text\":");
                            appendJsonString(sb, m.text);
                            sb.append(",\"footer\":");
                            appendJsonString(sb, m.footer);
                            sb.append(",\"ts\":").append(m.timestampMs);
                            if (m.mediaPaths != null && !m.mediaPaths.isEmpty()) {
                                sb.append(",\"media\":[");
                                for (int k = 0; k < m.mediaPaths.size(); k++) {
                                    if (k > 0) sb.append(',');
                                    appendJsonString(sb, m.mediaPaths.get(k));
                                }
                                sb.append(']');
                            }
                            sb.append('}');
                        }
                        sb.append("]}");
                    }
                    sb.append("]}");
                    byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
                    byte[] sealed = sealStorePayload(bytes);
                    boolean wrote = (sealed != null)
                            ? writeBytesAtomic(targetStore, sealed)
                            : ColgramStorageOptimizer.writeGzipBytesAtomic(targetStore, bytes);
                    if (wrote) {
                        if (targetLegacy != null && targetLegacy.isFile()) {
                            //noinspection ResultOfMethodCallIgnored
                            targetLegacy.delete();
                        }
                    }
                } catch (Throwable ignored) {}
            };
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final byte[] STORE_ENC_MAGIC = {'C', 'G', 'A', 'I', 'E', '1'};
    private static final String STORE_KS_ALIAS = "colgram_ai_store_aes256_v1";

    private static boolean isSealedStorePayload(byte[] data) {
        if (data == null || data.length <= STORE_ENC_MAGIC.length + 1 + 12 + 16) return false;
        for (int i = 0; i < STORE_ENC_MAGIC.length; i++) {
            if (data[i] != STORE_ENC_MAGIC[i]) return false;
        }
        return true;
    }

    private static javax.crypto.SecretKey getOrCreateStoreKey() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return null;
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(STORE_KS_ALIAS)) {
                java.security.KeyStore.Entry entry = ks.getEntry(STORE_KS_ALIAS, null);
                if (entry instanceof java.security.KeyStore.SecretKeyEntry) {
                    return ((java.security.KeyStore.SecretKeyEntry) entry).getSecretKey();
                }
            }
            javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance(
                    android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new android.security.keystore.KeyGenParameterSpec.Builder(
                    STORE_KS_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                            | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return kg.generateKey();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] sealStorePayload(byte[] plainUtf8) {
        try {
            javax.crypto.SecretKey key = getOrCreateStoreKey();
            if (key == null) return null;
            ByteArrayOutputStream gzOut = new ByteArrayOutputStream(Math.max(128, plainUtf8.length / 2));
            try (java.util.zip.GZIPOutputStream gzos = new java.util.zip.GZIPOutputStream(gzOut)) {
                gzos.write(plainUtf8);
                gzos.finish();
            }
            byte[] gz = gzOut.toByteArray();
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length == 0 || iv.length > 32) return null;
            byte[] ct = cipher.doFinal(gz);
            ByteArrayOutputStream out = new ByteArrayOutputStream(STORE_ENC_MAGIC.length + 1 + iv.length + ct.length);
            out.write(STORE_ENC_MAGIC);
            out.write(iv.length);
            out.write(iv);
            out.write(ct);
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] unsealStorePayload(byte[] sealed) {
        try {
            if (!isSealedStorePayload(sealed)) return null;
            javax.crypto.SecretKey key = getOrCreateStoreKey();
            if (key == null) return null;
            int ivLen = sealed[STORE_ENC_MAGIC.length] & 0xFF;
            int ctOff = STORE_ENC_MAGIC.length + 1 + ivLen;
            if (ivLen <= 0 || ctOff >= sealed.length) return null;
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, sealed, STORE_ENC_MAGIC.length + 1, ivLen));
            byte[] gz = cipher.doFinal(sealed, ctOff, sealed.length - ctOff);
            try (java.util.zip.GZIPInputStream gzis = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz));
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(gz.length * 2)) {
                byte[] buf = new byte[4096];
                int r;
                while ((r = gzis.read(buf)) != -1) baos.write(buf, 0, r);
                return baos.toByteArray();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readFileAllBytes(File file) {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream((int) Math.min(Math.max(256L, file.length()), 1024L * 1024L))) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = fis.read(buf)) != -1) baos.write(buf, 0, r);
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean writeBytesAtomic(File target, byte[] data) {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data);
                fos.flush();
            }
            if (!tmp.renameTo(target)) {
                if (target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                if (!tmp.renameTo(target)) {
                    try (FileInputStream fis = new FileInputStream(tmp);
                         FileOutputStream fos = new FileOutputStream(target)) {
                        byte[] buf = new byte[4096];
                        int r;
                        while ((r = fis.read(buf)) != -1) fos.write(buf, 0, r);
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
            return true;
        } catch (Throwable ignored) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return false;
        }
    }

    private static String asString(Object o, String fallback) {
        return o instanceof String ? (String) o : fallback;
    }

    private static long asLong(Object o, long fallback) {
        if (o instanceof Number) return ((Number) o).longValue();
        return fallback;
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
        }
        sb.append('"');
    }

    private static final class MiniJsonParser {
        private final String s;
        private int pos;

        MiniJsonParser(String s) {
            this.s = s == null ? "" : s;
            this.pos = 0;
        }

        Object parseValue() {
            skipWs();
            if (pos >= s.length()) return null;
            char c = s.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", pos)) { pos += 4; return null; }
            return parseNumber();
        }

        private Map<String, Object> parseObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // '{'
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return map; }
            while (pos < s.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ':') pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < s.length() && s.charAt(pos) == '}') { pos++; break; }
                break;
            }
            return map;
        }

        private List<Object> parseArray() {
            List<Object> list = new ArrayList<>();
            pos++; // '['
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (pos < s.length()) {
                list.add(parseValue());
                skipWs();
                if (pos < s.length() && s.charAt(pos) == ',') { pos++; continue; }
                if (pos < s.length() && s.charAt(pos) == ']') { pos++; break; }
                break;
            }
            return list;
        }

        private String parseString() {
            StringBuilder sb = new StringBuilder();
            if (pos < s.length() && s.charAt(pos) == '"') pos++;
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') break;
                if (c == '\\' && pos < s.length()) {
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            if (pos + 4 <= s.length()) {
                                sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                                pos += 4;
                            }
                            break;
                        default: sb.append(e); break;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private Number parseNumber() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    pos++;
                } else {
                    break;
                }
            }
            String num = s.substring(start, pos);
            if (num.contains(".") || num.contains("e") || num.contains("E")) {
                return Double.parseDouble(num);
            }
            return Long.parseLong(num);
        }

        private void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') pos++;
                else break;
            }
        }
    }

    /** For unit tests only. */
    public static void resetForTest() {
        flushPendingSaves();
        synchronized (LOCK) {
            sessions.clear();
            activeSessionId = "";
            storeFile = null;
            legacyStoreFile = null;
            loaded = false;
        }
    }
}
