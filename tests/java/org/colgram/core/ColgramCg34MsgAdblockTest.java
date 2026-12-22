package org.colgram.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM verification suite for CG34 Messaging, Channel Anti-Delete,
 * Per-Dialog Allow-Delete Toggle, Ghost Read Mention Persistence, and Ad-Disclosure Detection.
 */
public final class ColgramCg34MsgAdblockTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ColgramCg34MsgAdblockTest FAILED: " + msg);
        }
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if ((expected == null && actual != null) || (expected != null && !expected.equals(actual))) {
            throw new AssertionError("ColgramCg34MsgAdblockTest FAILED: " + msg
                    + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static SharedPreferences createMapPrefs(final Map<String, Object> store) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("putBoolean".equals(name) || "putInt".equals(name)
                            || "putLong".equals(name) || "putString".equals(name)) {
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
                    if ("getAll".equals(name)) return new HashMap<>(store);
                    if ("contains".equals(name)) return store.containsKey(args[0]);
                    return null;
                });
    }

    private static final class MockPrefsContext extends ContextWrapper {
        Map<String, Map<String, Object>> prefsByName;

        MockPrefsContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            String prefName = String.valueOf(name);
            synchronized (prefsByName) {
                Map<String, Object> backing = prefsByName.computeIfAbsent(prefName, k -> new HashMap<>());
                return createMapPrefs(backing);
            }
        }

        @Override
        public File getFilesDir() {
            return new File(System.getProperty("java.io.tmpdir"));
        }
    }

    private static Context createMockContext(final Map<String, Map<String, Object>> prefsByName) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        MockPrefsContext ctx = (MockPrefsContext) alloc.invoke(unsafe, MockPrefsContext.class);
        ctx.prefsByName = prefsByName;
        return ctx;
    }

    private static void testPerDialogAllowDeleteToggle() throws Exception {
        ColgramConfig.resetForTest();
        Map<String, Map<String, Object>> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        ColgramConfig.init(ctx);
        ColgramConfig.setAntiDeleteEnabled(true);

        long dmDid = 555123L;
        long groupDid = -900112233L;
        long channelDid = -1001987654321L;

        // Default is false (anti-delete preserves all dialogs)
        check(!ColgramConfig.isAllowDeleteForDialog(0L), "dialogId=0 must never allow-delete");
        check(!ColgramConfig.isAllowDeleteForDialog(dmDid), "DM default allowDelete=false");
        check(!ColgramConfig.isAllowDeleteForDialog(groupDid), "Group default allowDelete=false");
        check(!ColgramConfig.isAllowDeleteForDialog(channelDid), "Channel default allowDelete=false");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(dmDid, false), "DM preserved by default");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(groupDid, false), "Group preserved by default");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(channelDid, false), "Channel preserved by default");

        // Enable allow-delete for channel & DM independently
        ColgramConfig.setAllowDeleteForDialog(channelDid, true);
        ColgramConfig.setAllowDeleteForDialog(dmDid, true);
        check(ColgramConfig.isAllowDeleteForDialog(channelDid), "Channel allowDelete=true after toggle");
        check(ColgramConfig.isAllowDeleteForDialog(dmDid), "DM allowDelete=true after toggle");
        check(!ColgramConfig.isAllowDeleteForDialog(groupDid), "Group remains unaffected");

        check(!ColgramHookHandler.shouldPreserveDeletedForDialog(channelDid, false), "Channel bypasses anti-delete");
        check(!ColgramHookHandler.shouldPreserveDeletedForDialog(channelDid, true), "Muted channel also bypasses anti-delete");
        check(!ColgramHookHandler.shouldPreserveDeletedForDialog(dmDid, false), "DM bypasses anti-delete");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(groupDid, false), "Group still preserved");

        // Survives cold restart (reset + re-init from same SharedPreferences backing map)
        ColgramConfig.resetForTest();
        ColgramConfig.init(ctx);
        check(ColgramConfig.isAllowDeleteForDialog(channelDid), "Channel allowDelete persists across restart");
        check(ColgramConfig.isAllowDeleteForDialog(dmDid), "DM allowDelete persists across restart");
        check(!ColgramConfig.isAllowDeleteForDialog(groupDid), "Group stays false after restart");

        // Toggle back off
        ColgramConfig.setAllowDeleteForDialog(channelDid, false);
        check(!ColgramConfig.isAllowDeleteForDialog(channelDid), "Channel allowDelete toggles back to false");
        check(ColgramHookHandler.shouldPreserveDeletedForDialog(channelDid, false), "Channel anti-delete restored");
        ColgramConfig.resetForTest();
    }

    private static void testGhostMentionReadPersistence() throws Exception {
        ColgramLocalReadStore.resetForTests();
        Map<String, Map<String, Object>> backing = new HashMap<>();
        Context ctx = createMockContext(backing);

        int acc = 0;
        long groupDid = -100555666L;
        long dmDid = 777888L;

        // 1. Single mention read (e.g., newer mention 200 read while older mention 100 remains unread!)
        check(ColgramLocalReadStore.recordLocalMentionRead(ctx, acc, groupDid, 200), "record mention 200");
        check(!ColgramLocalReadStore.recordLocalMentionRead(ctx, acc, groupDid, 200), "duplicate mention 200 ignored");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 200), "mention 200 is locally read");
        check(!ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 100), "older mention 100 stays unread");

        // Server reports 2 unread mentions (100 and 200); local clamp yields 1!
        checkEq(1, ColgramLocalReadStore.clampServerUnreadMentionsCount(ctx, acc, groupDid, 2, 250, 1, false),
                "no-hole clamp with 1 remaining DB mention");
        checkEq(1, ColgramLocalReadStore.clampServerUnreadMentionsCount(ctx, acc, groupDid, 2, 250, -1, true),
                "hole clamp subtracts 1 locally-read mention");

        // 2. Cold restart survival of individual read mention IDs (CG64: 5s debounced, flushNow guarantees durability)
        ColgramLocalReadStore.flushNow();
        ColgramLocalReadStore.resetForTests();
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 200), "mention 200 survives restart");
        check(!ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 100), "mention 100 still unread after restart");
        check(ColgramLocalReadStore.hasPendingMentionReads(ctx, acc), "pending mention flush detected after restart");
        Map<Long, Integer> flushMap = ColgramLocalReadStore.getPendingMentionFlushDialogs(ctx, acc);
        checkEq(0, flushMap.get(groupDid), "individual-ID dialog reports watermark=0 in flush map");
        List<Integer> ids = ColgramLocalReadStore.getLocallyReadMentionIds(ctx, acc, groupDid);
        checkEq(Collections.singletonList(200), ids, "flush IDs snapshot matches [200]");

        // 3. Mark all mentions read up to top_message=250 -> prunes 200, sets watermark=250
        check(ColgramLocalReadStore.recordAllMentionsRead(ctx, acc, groupDid, 250), "recordAllMentionsRead(250)");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 100), "100 covered by watermark 250");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 250), "250 covered by watermark 250");
        check(!ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, groupDid, 251), "new mention 251 not covered");
        checkEq(0, ColgramLocalReadStore.clampServerUnreadMentionsCount(ctx, acc, groupDid, 2, 250, 0, true),
                "server count clamped to 0 when top_message <= mention watermark");

        // 4. Cold restart survival of mention watermark (CG64: 5s debounced, flushNow guarantees durability)
        ColgramLocalReadStore.flushNow();
        ColgramLocalReadStore.resetForTests();
        checkEq(250, ColgramLocalReadStore.getLocalMentionReadMax(ctx, acc, groupDid), "mention watermark survives restart");
        checkEq(0, ColgramLocalReadStore.clampServerUnreadMentionsCount(ctx, acc, groupDid, 3, 250, -1, true),
                "restarted clamp still zeroes stale server mentions");
        Map<Long, Integer> flushMap2 = ColgramLocalReadStore.getPendingMentionFlushDialogs(ctx, acc);
        checkEq(250, flushMap2.get(groupDid), "watermark dialog reports watermark=250 in flush map");

        // 5. Server catches up (serverUnreadMentions == 0) -> clears local mention state
        checkEq(0, ColgramLocalReadStore.clampServerUnreadMentionsCount(ctx, acc, groupDid, 0, 260, 0, false),
                "server catch-up returns 0");
        check(!ColgramLocalReadStore.hasLocalMentionState(ctx, acc, groupDid), "state cleared once server caught up");

        // 6. Bounded cap test (> MAX_READ_MENTION_IDS_PER_DIALOG keeps newest IDs)
        for (int i = 1; i <= ColgramLocalReadStore.MAX_READ_MENTION_IDS_PER_DIALOG + 25; i++) {
            ColgramLocalReadStore.recordLocalMentionRead(ctx, acc, dmDid, i);
        }
        List<Integer> bounded = ColgramLocalReadStore.getLocallyReadMentionIds(ctx, acc, dmDid);
        checkEq(ColgramLocalReadStore.MAX_READ_MENTION_IDS_PER_DIALOG, bounded.size(),
                "read mention IDs strictly bounded to MAX_READ_MENTION_IDS_PER_DIALOG");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, dmDid,
                ColgramLocalReadStore.MAX_READ_MENTION_IDS_PER_DIALOG + 25), "newest mention retained");
        check(!ColgramLocalReadStore.isMentionLocallyRead(ctx, acc, dmDid, 1), "oldest evicted beyond cap");

        ColgramLocalReadStore.resetForTests();
    }

    private static void testExplicitAdDisclosureDetection() {
        ColgramSpamGuard.SpamReport eridPost = ColgramSpamGuard.diagnose(
                "Новый VPN со скидкой 50%! Переходи по ссылке https://example.org erid: 2Vtzqx9abc1",
                "", null, false, false, false, false, false, Collections.emptyList(), false, false, 0, true);
        check(eridPost.isExplicitAd, "erid disclosure must set isExplicitAd=true");
        check(!eridPost.isLead, "erid ad must not be misclassified as buyer lead");

        ColgramSpamGuard.SpamReport hashAd = ColgramSpamGuard.diagnose(
                "Скидка на подписку сегодня! #реклама",
                "", null, false, false, false, false, false, Collections.emptyList(), false, false, 0, false);
        check(hashAd.isExplicitAd, "#реклама must set isExplicitAd=true");

        ColgramSpamGuard.SpamReport normalPost = ColgramSpamGuard.diagnose(
                "Сегодня вечером созвонимся в 19:00, не забудь скинуть презентацию",
                "", null, false, false, false, false, false, Collections.emptyList(), false, false, 0, false);
        check(!normalPost.isExplicitAd, "normal conversation must have isExplicitAd=false");
        check(!normalPost.isSpam, "normal conversation must have isSpam=false");
    }

    public static void main(String[] args) throws Exception {
        testPerDialogAllowDeleteToggle();
        testGhostMentionReadPersistence();
        testExplicitAdDisclosureDetection();
        System.out.println("ColgramCg34MsgAdblockTest: ALL " + passed + " CHECKS PASSED");
    }
}
