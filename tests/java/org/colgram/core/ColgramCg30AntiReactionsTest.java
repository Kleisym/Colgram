package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM unit tests for CG30 Anti-Reactions ({@link ColgramAntiReactionsStore}):
 *   - Complete 8-row truth table for shouldHideReactions(global, chatMuted, folderMuted)
 *   - Global toggle, toggleGlobal(), revision bumping, and no-op revision stability
 *   - Per-folder toggles (custom filter IDs + Archive FILTER_ID_ARCHIVE = 1 + invalid <= 0 guard)
 *   - Per-chat toggles (positive user IDs, negative group/channel IDs, 0L guard)
 *   - Strict multi-account isolation and clearAccount/clearMutedFolders/clearMutedChats/clearAll
 *   - Unmodifiable set contracts for getMutedFolderIds() and getMutedChatIds()
 *   - Deterministic sorted CSV persistence + reloadFromDisk(null) + resetForTest()
 *   - Live summary formatting ("Везде" / "Папок: N · Чатов: M" / "Папок: N" / "Чатов: M" / "Выкл")
 */
public final class ColgramCg30AntiReactionsTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg30AntiReactionsTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg30AntiReactionsTest FAILED [" + checks + "]: "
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
                        store.remove(args[0]);
                        return proxy;
                    }
                    if ("clear".equals(name)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(name)) {
                        return Boolean.TRUE;
                    }
                    return null;
                });

        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getAll".equals(name)) return new HashMap<>(store);
                    if ("contains".equals(name)) return store.containsKey(args[0]);
                    if ("edit".equals(name)) return editor;
                    if ("getBoolean".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    return null;
                });
    }

    private static void testPrecedenceTruthTable() {
        check(!ColgramAntiReactionsStore.shouldHideReactions(false, false, false),
                "global=F, chat=F, folder=F -> SHOW");
        check(ColgramAntiReactionsStore.shouldHideReactions(false, false, true),
                "global=F, chat=F, folder=T -> HIDE");
        check(ColgramAntiReactionsStore.shouldHideReactions(false, true, false),
                "global=F, chat=T, folder=F -> HIDE");
        check(ColgramAntiReactionsStore.shouldHideReactions(false, true, true),
                "global=F, chat=T, folder=T -> HIDE");
        check(ColgramAntiReactionsStore.shouldHideReactions(true, false, false),
                "global=T, chat=F, folder=F -> HIDE");
        check(ColgramAntiReactionsStore.shouldHideReactions(true, false, true),
                "global=T, chat=F, folder=T -> HIDE");
        check(ColgramAntiReactionsStore.shouldHideReactions(true, true, false),
                "global=T, chat=T, folder=F -> HIDE");
        check(ColgramAntiReactionsStore.shouldHideReactions(true, true, true),
                "global=T, chat=T, folder=T -> HIDE");
    }

    private static void testAccountKeyAndDefaults() {
        ColgramAntiReactionsStore.resetForTest();
        checkEq(123456L, ColgramAntiReactionsStore.resolveAccountKey(123456L, 0),
                "positive clientUserId used directly as accountKey");
        checkEq(-1L, ColgramAntiReactionsStore.resolveAccountKey(0L, 0),
                "slot 0 fallback when userId == 0");
        checkEq(-4L, ColgramAntiReactionsStore.resolveAccountKey(0L, 3),
                "slot 3 fallback when userId == 0");
        check(!ColgramAntiReactionsStore.isGlobalEnabled(), "global disabled by default");
        checkEq(0, ColgramAntiReactionsStore.getMutedFolderCount(123456L), "0 muted folders by default");
        checkEq(0, ColgramAntiReactionsStore.getMutedChatCount(123456L), "0 muted chats by default");
        checkEq("Выкл", ColgramAntiReactionsStore.formatSummary(123456L), "default summary is Выкл");
    }

    private static void testGlobalFolderChatAndMultiAccountIsolation() {
        ColgramAntiReactionsStore.resetForTest();
        Map<String, Object> backing = new HashMap<>();
        SharedPreferences sp = createInMemoryPrefs(backing);
        ColgramAntiReactionsStore.initForTest(sp);

        long accA = 100010001L;
        long accB = 200020002L;

        // Global toggle + revision bump + no-op stability
        long rev0 = ColgramAntiReactionsStore.getRevision();
        ColgramAntiReactionsStore.setGlobalEnabled(false);
        checkEq(rev0, ColgramAntiReactionsStore.getRevision(), "redundant setGlobalEnabled(false) must not bump rev");

        ColgramAntiReactionsStore.setGlobalEnabled(true);
        long rev1 = ColgramAntiReactionsStore.getRevision();
        check(rev1 > rev0, "setGlobalEnabled(true) bumps revision");
        check(ColgramAntiReactionsStore.isGlobalEnabled(), "global is now enabled");
        checkEq("Везде", ColgramAntiReactionsStore.formatSummary(accA), "summary shows Везде when global ON");

        boolean toggled = ColgramAntiReactionsStore.toggleGlobal();
        check(!toggled && !ColgramAntiReactionsStore.isGlobalEnabled(), "toggleGlobal turns OFF");
        check(ColgramAntiReactionsStore.getRevision() > rev1, "toggleGlobal bumps revision");

        // Per-folder toggles (custom filter IDs + Archive + invalid <= 0 rejection)
        long revF0 = ColgramAntiReactionsStore.getRevision();
        ColgramAntiReactionsStore.setFolderEnabled(accA, 0, true);
        ColgramAntiReactionsStore.setFolderEnabled(accA, -3, true);
        checkEq(0, ColgramAntiReactionsStore.getMutedFolderCount(accA), "invalid folder IDs <= 0 ignored");
        checkEq(revF0, ColgramAntiReactionsStore.getRevision(), "invalid folder IDs do not bump revision");

        ColgramAntiReactionsStore.setFolderEnabled(accA, 7, true);
        ColgramAntiReactionsStore.setFolderEnabled(accA, 2, true);
        ColgramAntiReactionsStore.setFolderEnabled(accA, ColgramAntiReactionsStore.FILTER_ID_ARCHIVE, true);
        check(ColgramAntiReactionsStore.isFolderEnabled(accA, 2), "folder 2 muted on accA");
        check(ColgramAntiReactionsStore.isFolderEnabled(accA, 7), "folder 7 muted on accA");
        check(ColgramAntiReactionsStore.isFolderEnabled(accA, ColgramAntiReactionsStore.FILTER_ID_ARCHIVE),
                "Archive folder muted on accA");
        checkEq(3, ColgramAntiReactionsStore.getMutedFolderCount(accA), "3 muted folders on accA");
        checkEq("Папок: 3", ColgramAntiReactionsStore.formatSummary(accA), "summary with folders only");
        checkEq("1,2,7", backing.get(ColgramAntiReactionsStore.KEY_MUTED_FOLDERS_PREFIX + accA),
                "folders persisted as sorted CSV");

        // Multi-account isolation: accB must NOT inherit accA's muted folders
        check(!ColgramAntiReactionsStore.isFolderEnabled(accB, 2), "accB isolated from accA folder 2");
        checkEq(0, ColgramAntiReactionsStore.getMutedFolderCount(accB), "accB has 0 muted folders");
        checkEq("Выкл", ColgramAntiReactionsStore.formatSummary(accB), "accB summary still Выкл");

        // Per-chat toggles (positive user ID + negative channel/group ID + 0L guard)
        long dmId = 555111222L;
        long groupId = -1001999888777L;
        ColgramAntiReactionsStore.setChatEnabled(accA, 0L, true);
        checkEq(0, ColgramAntiReactionsStore.getMutedChatCount(accA), "dialogId 0L ignored");

        ColgramAntiReactionsStore.setChatEnabled(accA, dmId, true);
        ColgramAntiReactionsStore.setChatEnabled(accA, groupId, true);
        check(ColgramAntiReactionsStore.isChatEnabled(accA, dmId), "DM muted on accA");
        check(ColgramAntiReactionsStore.isChatEnabled(accA, groupId), "Supergroup muted on accA");
        checkEq(2, ColgramAntiReactionsStore.getMutedChatCount(accA), "2 muted chats on accA");
        checkEq("Папок: 3 · Чатов: 2", ColgramAntiReactionsStore.formatSummary(accA),
                "combined folders + chats summary");
        checkEq(groupId + "," + dmId, backing.get(ColgramAntiReactionsStore.KEY_MUTED_CHATS_PREFIX + accA),
                "chats persisted as sorted CSV");

        // Global overrides summary to "Везде" while preserving underlying folder & chat counts
        ColgramAntiReactionsStore.setGlobalEnabled(true);
        checkEq("Везде", ColgramAntiReactionsStore.formatSummary(accA), "global precedence in summary");
        ColgramAntiReactionsStore.setGlobalEnabled(false);
        checkEq("Папок: 3 · Чатов: 2", ColgramAntiReactionsStore.formatSummary(accA),
                "underlying counts preserved after disabling global");

        // Toggle chat OFF & verify accB independent chat
        ColgramAntiReactionsStore.setChatEnabled(accB, dmId, true);
        check(!ColgramAntiReactionsStore.toggleChat(accA, dmId), "toggleChat turns DM off on accA");
        check(!ColgramAntiReactionsStore.isChatEnabled(accA, dmId), "DM unmuted on accA");
        check(ColgramAntiReactionsStore.isChatEnabled(accB, dmId), "accB DM stays muted");
        checkEq("Чатов: 1", ColgramAntiReactionsStore.formatSummary(accB), "accB summary with 1 chat");

        // Unmodifiable sets contract
        boolean folderSetImmutable = false;
        try {
            Set<Integer> fids = ColgramAntiReactionsStore.getMutedFolderIds(accA);
            fids.add(99);
        } catch (UnsupportedOperationException expected) {
            folderSetImmutable = true;
        }
        check(folderSetImmutable, "getMutedFolderIds() must return unmodifiable set");

        boolean chatSetImmutable = false;
        try {
            Set<Long> cids = ColgramAntiReactionsStore.getMutedChatIds(accA);
            cids.add(999L);
        } catch (UnsupportedOperationException expected) {
            chatSetImmutable = true;
        }
        check(chatSetImmutable, "getMutedChatIds() must return unmodifiable set");

        // clearAccount(accA) clears only accA
        long revBeforeClear = ColgramAntiReactionsStore.getRevision();
        ColgramAntiReactionsStore.clearAccount(accA);
        check(ColgramAntiReactionsStore.getRevision() > revBeforeClear, "clearAccount bumps revision");
        checkEq(0, ColgramAntiReactionsStore.getMutedFolderCount(accA), "accA folders cleared");
        checkEq(0, ColgramAntiReactionsStore.getMutedChatCount(accA), "accA chats cleared");
        check(ColgramAntiReactionsStore.isChatEnabled(accB, dmId), "accB untouched by clearAccount(accA)");
    }

    private static void testReloadFromDiskAndClearAll() {
        ColgramAntiReactionsStore.resetForTest();
        Map<String, Object> backing = new HashMap<>();
        SharedPreferences sp = createInMemoryPrefs(backing);
        ColgramAntiReactionsStore.initForTest(sp);

        long acc = 7770001L;
        backing.put(ColgramAntiReactionsStore.KEY_GLOBAL_ENABLED, Boolean.TRUE);
        backing.put(ColgramAntiReactionsStore.KEY_MUTED_FOLDERS_PREFIX + acc, "3, 12, bad, 0");
        backing.put(ColgramAntiReactionsStore.KEY_MUTED_CHATS_PREFIX + acc, "-10042, 888, 0");

        long revBefore = ColgramAntiReactionsStore.getRevision();
        ColgramAntiReactionsStore.reloadFromDisk(null);
        check(ColgramAntiReactionsStore.getRevision() > revBefore, "reloadFromDisk bumps revision");
        check(ColgramAntiReactionsStore.isGlobalEnabled(), "reloadFromDisk restores global=true");
        check(ColgramAntiReactionsStore.isFolderEnabled(acc, 3), "reloadFromDisk restores folder 3");
        check(ColgramAntiReactionsStore.isFolderEnabled(acc, 12), "reloadFromDisk restores folder 12");
        checkEq(2, ColgramAntiReactionsStore.getMutedFolderCount(acc), "invalid folder tokens skipped on reload");
        check(ColgramAntiReactionsStore.isChatEnabled(acc, -10042L), "reloadFromDisk restores channel -10042");
        check(ColgramAntiReactionsStore.isChatEnabled(acc, 888L), "reloadFromDisk restores user 888");
        checkEq(2, ColgramAntiReactionsStore.getMutedChatCount(acc), "0L skipped on reload");

        // clearAll wipes RAM + backing store
        ColgramAntiReactionsStore.clearAll();
        check(!ColgramAntiReactionsStore.isGlobalEnabled(), "clearAll resets global");
        checkEq(0, ColgramAntiReactionsStore.getMutedFolderCount(acc), "clearAll resets folders");
        checkEq(0, ColgramAntiReactionsStore.getMutedChatCount(acc), "clearAll resets chats");
        check(backing.isEmpty(), "clearAll clears SharedPreferences");

        // resetForTest restores clean slate
        ColgramAntiReactionsStore.setGlobalEnabled(true);
        ColgramAntiReactionsStore.setFolderEnabled(acc, 4, true);
        ColgramAntiReactionsStore.resetForTest();
        check(!ColgramAntiReactionsStore.isGlobalEnabled(), "resetForTest resets global");
        checkEq(0, ColgramAntiReactionsStore.getMutedFolderCount(acc), "resetForTest resets folders");
    }

    public static void main(String[] args) {
        testPrecedenceTruthTable();
        testAccountKeyAndDefaults();
        testGlobalFolderChatAndMultiAccountIsolation();
        testReloadFromDiskAndClearAll();
        System.out.println("ColgramCg30AntiReactionsTest PASSED (" + checks + " checks)");
    }
}
