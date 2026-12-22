package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ColgramAntiReactionsStore — Pure-JVM-testable, lock-free-read settings store for CG30 Anti-Reactions
 * (global, per-folder, and per-chat reaction/badge/notification suppression).
 *
 * Hot-path reads ({@link #isGlobalEnabled()}, {@link #isChatEnabled(long, long)},
 * {@link #isFolderEnabled(long, int)}, {@link #getMutedFolderCount(long)}) perform only volatile
 * references and O(1) immutable HashSet lookups with zero locking and zero allocations, keeping
 * {@code ChatMessageCell} measure/layout/draw free of frame-time overhead.
 */
public final class ColgramAntiReactionsStore {

    public static final String PREFS_NAME = "colgram_anti_reactions";
    public static final String KEY_GLOBAL_ENABLED = "global_enabled";
    public static final String KEY_KNOWN_ACCOUNTS = "known_accounts";
    public static final String KEY_MUTED_FOLDERS_PREFIX = "muted_folders_";
    public static final String KEY_MUTED_CHATS_PREFIX = "muted_chats_";

    /** Reserved filter ID representing Telegram's Archive folder ({@code dialog.folder_id == 1}). */
    public static final int FILTER_ID_ARCHIVE = 1;

    private static final Object LOCK = new Object();
    private static final AtomicLong REVISION = new AtomicLong(1L);

    private static volatile SharedPreferences prefs;
    private static volatile Object prefChangeListener;
    private static volatile boolean internalWrite = false;

    private static volatile boolean globalEnabled = false;
    private static volatile boolean anyMutedFolders = false;
    private static volatile boolean anyMutedChats = false;
    private static volatile Map<Long, Set<Integer>> mutedFoldersByAccount = Collections.emptyMap();
    private static volatile Map<Long, Set<Long>> mutedChatsByAccount = Collections.emptyMap();

    private ColgramAntiReactionsStore() {
    }

    /**
     * Resolves a stable per-account storage key from Telegram's clientUserId with a negative
     * slot fallback when userId is not yet loaded during early boot.
     */
    public static long resolveAccountKey(long clientUserId, int accountSlot) {
        if (clientUserId > 0L) {
            return clientUserId;
        }
        return -(Math.max(0, accountSlot) + 1L);
    }

    public static void init(Context context) {
        if (context == null) return;
        if (prefs != null) return;
        synchronized (LOCK) {
            if (prefs != null) return;
            Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            SharedPreferences sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            loadAllLocked(sp);
            prefs = sp;
            registerListenerLocked(sp);
        }
    }

    public static void reloadFromDisk(Context context) {
        synchronized (LOCK) {
            SharedPreferences sp = prefs;
            if (context != null) {
                Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
                sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
            if (sp != null) {
                loadAllLocked(sp);
                prefs = sp;
                registerListenerLocked(sp);
                REVISION.incrementAndGet();
            }
        }
    }

    public static void initForTest(SharedPreferences sp) {
        if (sp == null) return;
        synchronized (LOCK) {
            loadAllLocked(sp);
            prefs = sp;
            REVISION.incrementAndGet();
        }
    }

    public static void resetForTest() {
        synchronized (LOCK) {
            prefs = null;
            prefChangeListener = null;
            internalWrite = false;
            globalEnabled = false;
            anyMutedFolders = false;
            anyMutedChats = false;
            mutedFoldersByAccount = Collections.emptyMap();
            mutedChatsByAccount = Collections.emptyMap();
            REVISION.incrementAndGet();
        }
    }

    private static void registerListenerLocked(SharedPreferences sp) {
        if (sp == null) return;
        if (prefChangeListener == null) {
            prefChangeListener = (SharedPreferences.OnSharedPreferenceChangeListener) (p, key) -> {
                if (internalWrite || p == null) return;
                synchronized (LOCK) {
                    if (p != prefs) return;
                    try {
                        loadAllLocked(p);
                        REVISION.incrementAndGet();
                    } catch (Throwable ignored) {}
                }
            };
        }
        try {
            sp.registerOnSharedPreferenceChangeListener(
                    (SharedPreferences.OnSharedPreferenceChangeListener) prefChangeListener);
        } catch (Throwable ignored) {
        }
    }

    private static void loadAllLocked(SharedPreferences sp) {
        if (sp == null) return;
        globalEnabled = ColgramConfig.safeGetBoolean(sp, KEY_GLOBAL_ENABLED, false);

        Set<Long> accountKeys = new HashSet<>();
        parseLongCsvInto(ColgramConfig.safeGetString(sp, KEY_KNOWN_ACCOUNTS, ""), accountKeys);

        Map<String, ?> all = null;
        try {
            all = sp.getAll();
        } catch (Throwable ignored) {
        }
        if (all != null) {
            for (String k : all.keySet()) {
                if (k == null) continue;
                if (k.startsWith(KEY_MUTED_FOLDERS_PREFIX)) {
                    Long parsed = tryParseLong(k.substring(KEY_MUTED_FOLDERS_PREFIX.length()));
                    if (parsed != null) accountKeys.add(parsed);
                } else if (k.startsWith(KEY_MUTED_CHATS_PREFIX)) {
                    Long parsed = tryParseLong(k.substring(KEY_MUTED_CHATS_PREFIX.length()));
                    if (parsed != null) accountKeys.add(parsed);
                }
            }
        }

        Map<Long, Set<Integer>> nextFolders = new HashMap<>();
        Map<Long, Set<Long>> nextChats = new HashMap<>();

        for (Long accountKey : accountKeys) {
            if (accountKey == null) continue;
            Set<Integer> folders = parseIntCsv(ColgramConfig.safeGetString(sp, KEY_MUTED_FOLDERS_PREFIX + accountKey, ""));
            if (!folders.isEmpty()) {
                nextFolders.put(accountKey, Collections.unmodifiableSet(folders));
            }
            Set<Long> chats = new HashSet<>();
            parseLongCsvInto(ColgramConfig.safeGetString(sp, KEY_MUTED_CHATS_PREFIX + accountKey, ""), chats);
            chats.remove(0L);
            if (!chats.isEmpty()) {
                nextChats.put(accountKey, Collections.unmodifiableSet(chats));
            }
        }

        mutedFoldersByAccount = nextFolders.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(nextFolders);
        mutedChatsByAccount = nextChats.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(nextChats);
        anyMutedFolders = !nextFolders.isEmpty();
        anyMutedChats = !nextChats.isEmpty();
    }

    public static long getRevision() {
        return REVISION.get();
    }

    /**
     * Pure precedence evaluator: reactions are suppressed if global Anti-Reactions is ON,
     * or the chat itself is muted, or any folder containing the chat is muted.
     */
    public static boolean shouldHideReactions(boolean globalEnabled, boolean chatMuted, boolean anyContainingFolderMuted) {
        return globalEnabled || chatMuted || anyContainingFolderMuted;
    }

    // -------------------------------------------------------------------------
    // Global Toggle
    // -------------------------------------------------------------------------

    public static boolean isGlobalEnabled() {
        return globalEnabled;
    }

    private static void applyInternalLocked(SharedPreferences.Editor ed) {
        if (ed == null) return;
        internalWrite = true;
        try {
            ed.apply();
        } finally {
            internalWrite = false;
        }
    }

    public static void setGlobalEnabled(boolean enabled) {
        synchronized (LOCK) {
            if (globalEnabled == enabled) return;
            globalEnabled = enabled;
            SharedPreferences sp = prefs;
            if (sp != null) {
                applyInternalLocked(sp.edit().putBoolean(KEY_GLOBAL_ENABLED, enabled));
            }
            REVISION.incrementAndGet();
        }
    }

    public static boolean toggleGlobal() {
        synchronized (LOCK) {
            boolean next = !globalEnabled;
            globalEnabled = next;
            SharedPreferences sp = prefs;
            if (sp != null) {
                applyInternalLocked(sp.edit().putBoolean(KEY_GLOBAL_ENABLED, next));
            }
            REVISION.incrementAndGet();
            return next;
        }
    }

    // -------------------------------------------------------------------------
    // Per-Folder Toggles
    // -------------------------------------------------------------------------

    public static boolean isFolderEnabled(long accountKey, int filterId) {
        if (filterId <= 0 || !anyMutedFolders) {
            return false;
        }
        Set<Integer> set = mutedFoldersByAccount.get(accountKey);
        return set != null && set.contains(filterId);
    }

    public static void setFolderEnabled(long accountKey, int filterId, boolean enabled) {
        if (filterId <= 0) return;
        synchronized (LOCK) {
            Set<Integer> current = mutedFoldersByAccount.get(accountKey);
            boolean already = current != null && current.contains(filterId);
            if (already == enabled) return;

            Map<Long, Set<Integer>> nextMap = new HashMap<>(mutedFoldersByAccount);
            Set<Integer> nextSet = current == null ? new HashSet<>() : new HashSet<>(current);
            if (enabled) {
                nextSet.add(filterId);
            } else {
                nextSet.remove(filterId);
            }
            if (nextSet.isEmpty()) {
                nextMap.remove(accountKey);
            } else {
                nextMap.put(accountKey, Collections.unmodifiableSet(nextSet));
            }
            mutedFoldersByAccount = nextMap.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(nextMap);
            anyMutedFolders = !nextMap.isEmpty();

            persistAccountFoldersLocked(accountKey, nextSet);
            REVISION.incrementAndGet();
        }
    }

    public static boolean toggleFolder(long accountKey, int filterId) {
        if (filterId <= 0) return false;
        synchronized (LOCK) {
            boolean next = !isFolderEnabled(accountKey, filterId);
            setFolderEnabled(accountKey, filterId, next);
            return next;
        }
    }

    public static Set<Integer> getMutedFolderIds(long accountKey) {
        if (!anyMutedFolders) return Collections.emptySet();
        Set<Integer> set = mutedFoldersByAccount.get(accountKey);
        return set == null ? Collections.emptySet() : set;
    }

    public static int getMutedFolderCount(long accountKey) {
        if (!anyMutedFolders) return 0;
        Set<Integer> set = mutedFoldersByAccount.get(accountKey);
        return set == null ? 0 : set.size();
    }

    public static void clearMutedFolders(long accountKey) {
        synchronized (LOCK) {
            if (!mutedFoldersByAccount.containsKey(accountKey)) return;
            Map<Long, Set<Integer>> nextMap = new HashMap<>(mutedFoldersByAccount);
            nextMap.remove(accountKey);
            mutedFoldersByAccount = nextMap.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(nextMap);
            anyMutedFolders = !nextMap.isEmpty();
            persistAccountFoldersLocked(accountKey, Collections.emptySet());
            REVISION.incrementAndGet();
        }
    }

    // -------------------------------------------------------------------------
    // Per-Chat Toggles
    // -------------------------------------------------------------------------

    public static boolean isChatEnabled(long accountKey, long dialogId) {
        if (dialogId == 0L || !anyMutedChats) {
            return false;
        }
        Set<Long> set = mutedChatsByAccount.get(accountKey);
        return set != null && set.contains(dialogId);
    }

    public static void setChatEnabled(long accountKey, long dialogId, boolean enabled) {
        if (dialogId == 0L) return;
        synchronized (LOCK) {
            Set<Long> current = mutedChatsByAccount.get(accountKey);
            boolean already = current != null && current.contains(dialogId);
            if (already == enabled) return;

            Map<Long, Set<Long>> nextMap = new HashMap<>(mutedChatsByAccount);
            Set<Long> nextSet = current == null ? new HashSet<>() : new HashSet<>(current);
            if (enabled) {
                nextSet.add(dialogId);
            } else {
                nextSet.remove(dialogId);
            }
            if (nextSet.isEmpty()) {
                nextMap.remove(accountKey);
            } else {
                nextMap.put(accountKey, Collections.unmodifiableSet(nextSet));
            }
            mutedChatsByAccount = nextMap.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(nextMap);
            anyMutedChats = !nextMap.isEmpty();

            persistAccountChatsLocked(accountKey, nextSet);
            REVISION.incrementAndGet();
        }
    }

    public static boolean toggleChat(long accountKey, long dialogId) {
        if (dialogId == 0L) return false;
        synchronized (LOCK) {
            boolean next = !isChatEnabled(accountKey, dialogId);
            setChatEnabled(accountKey, dialogId, next);
            return next;
        }
    }

    public static Set<Long> getMutedChatIds(long accountKey) {
        if (!anyMutedChats) return Collections.emptySet();
        Set<Long> set = mutedChatsByAccount.get(accountKey);
        return set == null ? Collections.emptySet() : set;
    }

    public static int getMutedChatCount(long accountKey) {
        if (!anyMutedChats) return 0;
        Set<Long> set = mutedChatsByAccount.get(accountKey);
        return set == null ? 0 : set.size();
    }

    public static void clearMutedChats(long accountKey) {
        synchronized (LOCK) {
            if (!mutedChatsByAccount.containsKey(accountKey)) return;
            Map<Long, Set<Long>> nextMap = new HashMap<>(mutedChatsByAccount);
            nextMap.remove(accountKey);
            mutedChatsByAccount = nextMap.isEmpty()
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(nextMap);
            anyMutedChats = !nextMap.isEmpty();
            persistAccountChatsLocked(accountKey, Collections.emptySet());
            REVISION.incrementAndGet();
        }
    }

    public static void clearAccount(long accountKey) {
        synchronized (LOCK) {
            boolean changed = false;
            if (mutedFoldersByAccount.containsKey(accountKey)) {
                Map<Long, Set<Integer>> nextFolders = new HashMap<>(mutedFoldersByAccount);
                nextFolders.remove(accountKey);
                mutedFoldersByAccount = nextFolders.isEmpty()
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(nextFolders);
                anyMutedFolders = !nextFolders.isEmpty();
                persistAccountFoldersLocked(accountKey, Collections.emptySet());
                changed = true;
            }
            if (mutedChatsByAccount.containsKey(accountKey)) {
                Map<Long, Set<Long>> nextChats = new HashMap<>(mutedChatsByAccount);
                nextChats.remove(accountKey);
                mutedChatsByAccount = nextChats.isEmpty()
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(nextChats);
                anyMutedChats = !nextChats.isEmpty();
                persistAccountChatsLocked(accountKey, Collections.emptySet());
                changed = true;
            }
            if (changed) {
                REVISION.incrementAndGet();
            }
        }
    }

    public static void clearAll() {
        synchronized (LOCK) {
            boolean hadState = globalEnabled || anyMutedFolders || anyMutedChats;
            globalEnabled = false;
            anyMutedFolders = false;
            anyMutedChats = false;
            mutedFoldersByAccount = Collections.emptyMap();
            mutedChatsByAccount = Collections.emptyMap();
            SharedPreferences sp = prefs;
            if (sp != null) {
                applyInternalLocked(sp.edit().clear());
            }
            if (hadState) {
                REVISION.incrementAndGet();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Summary Formatter
    // -------------------------------------------------------------------------

    public static String formatSummary(long accountKey) {
        if (globalEnabled) {
            return "Везде";
        }
        int folders = getMutedFolderCount(accountKey);
        int chats = getMutedChatCount(accountKey);
        if (folders > 0 && chats > 0) {
            return "Папок: " + folders + " · Чатов: " + chats;
        }
        if (folders > 0) {
            return "Папок: " + folders;
        }
        if (chats > 0) {
            return "Чатов: " + chats;
        }
        return "Выкл";
    }

    // -------------------------------------------------------------------------
    // Persistence Helpers
    // -------------------------------------------------------------------------

    private static void persistAccountFoldersLocked(long accountKey, Set<Integer> folders) {
        SharedPreferences sp = prefs;
        if (sp == null) return;
        SharedPreferences.Editor ed = sp.edit();
        if (folders == null || folders.isEmpty()) {
            ed.remove(KEY_MUTED_FOLDERS_PREFIX + accountKey);
        } else {
            ed.putString(KEY_MUTED_FOLDERS_PREFIX + accountKey, formatIntCsv(folders));
        }
        writeKnownAccountsLocked(ed);
        applyInternalLocked(ed);
    }

    private static void persistAccountChatsLocked(long accountKey, Set<Long> chats) {
        SharedPreferences sp = prefs;
        if (sp == null) return;
        SharedPreferences.Editor ed = sp.edit();
        if (chats == null || chats.isEmpty()) {
            ed.remove(KEY_MUTED_CHATS_PREFIX + accountKey);
        } else {
            ed.putString(KEY_MUTED_CHATS_PREFIX + accountKey, formatLongCsv(chats));
        }
        writeKnownAccountsLocked(ed);
        applyInternalLocked(ed);
    }

    private static void writeKnownAccountsLocked(SharedPreferences.Editor ed) {
        TreeSet<Long> known = new TreeSet<>();
        known.addAll(mutedFoldersByAccount.keySet());
        known.addAll(mutedChatsByAccount.keySet());
        if (known.isEmpty()) {
            ed.remove(KEY_KNOWN_ACCOUNTS);
        } else {
            ed.putString(KEY_KNOWN_ACCOUNTS, formatLongCsv(known));
        }
    }

    private static String formatIntCsv(Set<Integer> values) {
        TreeSet<Integer> sorted = new TreeSet<>(values);
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Integer v : sorted) {
            if (v == null || v <= 0) continue;
            if (!first) sb.append(',');
            sb.append(v);
            first = false;
        }
        return sb.toString();
    }

    private static String formatLongCsv(Set<Long> values) {
        TreeSet<Long> sorted = new TreeSet<>(values);
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Long v : sorted) {
            if (v == null) continue;
            if (!first) sb.append(',');
            sb.append(v);
            first = false;
        }
        return sb.toString();
    }

    private static Set<Integer> parseIntCsv(String raw) {
        Set<Integer> out = new HashSet<>();
        if (raw == null || raw.isEmpty()) return out;
        String[] parts = raw.split(",");
        for (String p : parts) {
            if (p == null) continue;
            String t = p.trim();
            if (t.isEmpty()) continue;
            try {
                int v = Integer.parseInt(t);
                if (v > 0) out.add(v);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static void parseLongCsvInto(String raw, Set<Long> out) {
        if (raw == null || raw.isEmpty()) return;
        String[] parts = raw.split(",");
        for (String p : parts) {
            if (p == null) continue;
            Long v = tryParseLong(p.trim());
            if (v != null) out.add(v);
        }
    }

    private static Long tryParseLong(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            return Long.valueOf(Long.parseLong(s));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
