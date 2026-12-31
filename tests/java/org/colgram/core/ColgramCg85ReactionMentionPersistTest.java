package org.colgram.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM regression tests for CG85:
 * 1) WeakHashMap dialog-object identity guard prevents double-clamp wipe on WATERMARKS,
 *    MENTIONS, REACTIONS, and POLL_VOTES while fresh server objects still clear cleanly.
 * 2) Reaction suppression survives top_message growth, detects new reactions, supports partial
 *    reads, onServerReactionRemoved, strictLive vs reload semantics, forum topics, and restart.
 * 3) 8-arg clampServerUnreadMentionsCount(..., allowClearCaughtUp) preserves or clears IDs.
 * 4) Forum topic mention watermarks & poll-vote suppression clamp and persist across restarts.
 */
public final class ColgramCg85ReactionMentionPersistTest {

    private static int checks = 0;

    private ColgramCg85ReactionMentionPersistTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg85ReactionMentionPersistTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg85ReactionMentionPersistTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test1DialogObjectClampIdentityGuard();
            test2ReactionSuppressionAndReloadSemantics();
            test3ReactionTopicsFlushAndRestart();
            test4MentionAllowClearCaughtUpAndTopicMentions();
            test5PollVotesSuppressionAndRestart();
            test6LegacyShouldClampCompatibility();
        } finally {
            ColgramLocalReadStore.resetForTests();
        }
        System.out.println("ColgramCg85ReactionMentionPersistTest PASSED (" + checks + " checks)");
    }

    private static void initStore(Context ctx) {
        ColgramLocalReadStore.resetForTests();
        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "LocalReadStore init completed");
    }

    private static void test1DialogObjectClampIdentityGuard() throws Exception {
        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        initStore(ctx);

        long dlg = -100111222333L;
        Object dialogObj1 = new Object();
        Object dialogObj2 = new Object();

        check(ColgramLocalReadStore.recordLocalRead(ctx, 0, dlg, 500), "seed watermark");
        check(ColgramLocalReadStore.recordLocalMentionRead(ctx, 0, dlg, 495), "seed mention");
        check(ColgramLocalReadStore.recordLocalMessageReactionRead(ctx, 0, dlg, 0L, 490, 1_000), "seed reaction");
        check(ColgramLocalReadStore.recordLocalPollVotesCleared(ctx, 0, dlg, 0L, 1, 500), "seed poll vote");

        check(!ColgramLocalReadStore.isDialogObjectClamped(dialogObj1), "fresh dialogObj1 not clamped");
        ColgramLocalReadStore.markDialogObjectClamped(dialogObj1);
        check(ColgramLocalReadStore.isDialogObjectClamped(dialogObj1), "dialogObj1 marked clamped");
        check(!ColgramLocalReadStore.isDialogObjectClamped(dialogObj2), "distinct dialogObj2 not clamped");

        // Double-clamp / putDialogs with allowClearCaughtUp=false must preserve all 4 states.
        boolean allowClear1 = !ColgramLocalReadStore.isDialogObjectClamped(dialogObj1);
        check(!allowClear1, "clamped instance disables allowClearCaughtUp");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadMentionsCount(
                ctx, 0, dlg, 0, 600, -1, true, allowClear1), "mention 0 stays 0");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(
                ctx, 0, dlg, 0L, 0, 600, allowClear1), "reaction 0 stays 0");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(
                ctx, 0, dlg, 0L, 0, 600, allowClear1), "poll 0 stays 0");
        if (allowClear1) {
            ColgramLocalReadStore.clearIfCaughtUp(ctx, 0, dlg, 500);
        }
        checkEq(500L, ColgramLocalReadStore.getLocalReadMax(ctx, 0, dlg), "watermark preserved on clamped object");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, 0, dlg, 495), "mention preserved on clamped object");
        check(ColgramLocalReadStore.hasLocalReactionState(ctx, 0, dlg, 0L), "reaction preserved on clamped object");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(
                ctx, 0, dlg, 0L, 1, 550, false), "poll suppression preserved on clamped object");

        // Brand-new unclamped server dialog object with caught-up zeros clears cleanly.
        boolean allowClear2 = !ColgramLocalReadStore.isDialogObjectClamped(dialogObj2);
        check(allowClear2, "fresh server instance allows catch-up clear");
        if (allowClear2) {
            check(ColgramLocalReadStore.clearIfCaughtUp(ctx, 0, dlg, 500), "watermark cleared on fresh server obj");
        }
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadMentionsCount(
                ctx, 0, dlg, 0, 600, -1, true, allowClear2), "mention cleared on fresh server obj");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(
                ctx, 0, dlg, 0L, 0, 600, allowClear2), "reaction cleared on fresh server obj");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(
                ctx, 0, dlg, 0L, 0, 600, allowClear2), "poll cleared on fresh server obj");

        checkEq(0L, ColgramLocalReadStore.getLocalReadMax(ctx, 0, dlg), "watermark gone");
        check(!ColgramLocalReadStore.isMentionLocallyRead(ctx, 0, dlg, 495), "mention gone");
        check(!ColgramLocalReadStore.hasLocalReactionState(ctx, 0, dlg, 0L), "reaction gone");
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(
                ctx, 0, dlg, 0L, 1, 550, false), "poll suppression gone");
    }

    private static void test2ReactionSuppressionAndReloadSemantics() throws Exception {
        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        initStore(ctx);

        long dlg = -100444555666L;

        // Read single reaction on message 480 at date 1000.
        check(ColgramLocalReadStore.recordLocalMessageReactionRead(ctx, 0, dlg, 0L, 480, 1_000),
                "record single reaction 480");
        // Survives top_message growth (500 -> 550).
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 1, 550, true),
                "single reaction stays clamped after top_message grows");
        // Genuinely new reaction arrives (server 1 -> 2 => 1 visible).
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 2, 550, true),
                "new reaction increments clamped count 2-1=1");
        // Partial read: user reads message 481 => suppressed=2, clamp(2) => 0.
        check(ColgramLocalReadStore.recordLocalMessageReactionRead(ctx, 0, dlg, 0L, 481, 1_100),
                "record second reaction 481");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 2, 560, true),
                "both reactions clamped");
        // Sender removes reaction on 481 => suppressed decrements to 1, so server=2 shows 1.
        check(ColgramLocalReadStore.onServerReactionRemoved(ctx, 0, dlg, 0L, 481),
                "onServerReactionRemoved 481 returns true");
        check(!ColgramLocalReadStore.onServerReactionRemoved(ctx, 0, dlg, 0L, 481),
                "repeat removal is no-op");
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 2, 560, true),
                "after removing 481, suppressed=1 leaves 1");

        // Per-message reaction read check.
        check(ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dlg, 0L, 480, 1_000, true),
                "480@1000 read (strictLive)");
        check(!ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dlg, 0L, 480, 1_001, true),
                "480@1001 is newer reaction");

        // Clear-all up to serverTime=2000 for 3 unread reactions.
        check(ColgramLocalReadStore.recordLocalReactionsCleared(ctx, 0, dlg, 0L, 3, 2_000, 600),
                "recordLocalReactionsCleared");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 3, 650, true),
                "clear-all suppresses 3 even after top_message=650");
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 4, 650, true),
                "clear-all reveals 4th new reaction");
        // strictLive=false strips <= 2000; strictLive=true allows same-second 2000.
        check(ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dlg, 0L, 999, 2_000, false),
                "reload strips reaction at readAllTime=2000");
        check(!ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dlg, 0L, 999, 2_000, true),
                "strictLive allows new same-second reaction at 2000");
        check(ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dlg, 0L, 999, 1_999, true),
                "strictLive still strips 1999 < 2000");
        check(!ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dlg, 0L, 999, 2_001, false),
                "reload keeps newer 2001 > 2000");

        // Recording a message already covered by readAllTime must NOT bump suppressed count beyond 3.
        check(ColgramLocalReadStore.recordLocalMessageReactionRead(ctx, 0, dlg, 0L, 700, 1_500),
                "record msg covered by readAllTime stores msg date");
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dlg, 0L, 4, 710, true),
                "msg covered by readAllTime must not double-increment suppressed");
    }

    private static void test3ReactionTopicsFlushAndRestart() throws Exception {
        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        initStore(ctx);

        long forum = -100777888999L;
        long topicA = 10L;
        long topicB = 20L;
        long dm = 987654321L;

        check(ColgramLocalReadStore.recordLocalMessageReactionRead(ctx, 0, forum, topicA, 101, 5_000),
                "topicA reaction read");
        check(ColgramLocalReadStore.recordLocalReactionsCleared(ctx, 0, dm, 0L, 2, 6_000, 200),
                "dm reaction cleared");
        check(ColgramLocalReadStore.hasPendingReactionReads(ctx, 0), "hasPendingReactionReads true");
        Set<Long> flushDlgs = ColgramLocalReadStore.getPendingReactionFlushDialogs(ctx, 0);
        check(flushDlgs.contains(dm), "flush dialogs includes dm");

        // Topic isolation: topicA suppressed=1, topicB suppressed=0.
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, forum, topicA, 1, 999, true),
                "topicA reaction clamped");
        checkEq(2L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, forum, topicB, 2, 999, true),
                "topicB unaffected");

        // Flush -> reset -> reload and verify persistence.
        ColgramLocalReadStore.flushNow();
        ColgramLocalReadStore.resetForTests();
        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "reload completed");

        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, forum, topicA, 1, 1_500, true),
                "topicA suppression survives restart");
        check(ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, forum, topicA, 101, 5_000, false),
                "msg date map survives restart");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dm, 0L, 2, 400, true),
                "dm suppression survives restart");
        check(ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dm, 0L, 199, 6_000, false),
                "dm readAllTime survives restart");
        check(!ColgramLocalReadStore.isReactionLocallyRead(ctx, 0, dm, 0L, 199, 6_000, true),
                "dm strictLive survives restart");

        // Clearing topicA leaves dm intact.
        check(ColgramLocalReadStore.clearReactionsIfCaughtUp(ctx, 0, forum, topicA, 0),
                "clear topicA reactions");
        check(!ColgramLocalReadStore.hasLocalReactionState(ctx, 0, forum, topicA)
                || ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, forum, topicA, 1, 999, false) == 1,
                "topicA suppression cleared");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadReactionsCount(ctx, 0, dm, 0L, 2, 400, false),
                "dm suppression still intact");
    }

    private static void test4MentionAllowClearCaughtUpAndTopicMentions() throws Exception {
        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        initStore(ctx);

        long dlg = -100123123123L;
        long topic = 42L;
        check(ColgramLocalReadStore.recordLocalMentionRead(ctx, 0, dlg, 300), "record mention 300");
        check(ColgramLocalReadStore.recordLocalMentionRead(ctx, 0, dlg, 305), "record mention 305");
        check(ColgramLocalReadStore.recordLocalTopicMentionsRead(ctx, 0, dlg, topic, 500),
                "recordLocalTopicMentionsRead");

        // allowClearCaughtUp=false must NOT wipe mention IDs or topic mention watermark.
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadMentionsCount(
                ctx, 0, dlg, 0, 400, -1, true, false), "8-arg mention 0 no-clear");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, 0, dlg, 300), "mention 300 kept");
        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, 0, dlg, 305), "mention 305 kept");
        checkEq(0L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 0, 450, false), "topic mention 0 no-clear");
        checkEq(0L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 2, 500, false), "topic mention <= 500 clamped");
        checkEq(2L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 2, 501, false), "topic mention > 500 passes through");

        // Legacy 7-arg still works and subtracts both unread mentions.
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadMentionsCount(
                ctx, 0, dlg, 3, 400, -1, true), "7-arg mention clamp 3-2=1");

        // Persist across restart.
        ColgramLocalReadStore.flushNow();
        ColgramLocalReadStore.resetForTests();
        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "reload completed");

        check(ColgramLocalReadStore.isMentionLocallyRead(ctx, 0, dlg, 305), "mention 305 survived restart");
        checkEq(0L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 2, 500, false), "topic mention wm survived restart");

        // allowClearCaughtUp=true clears both.
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadMentionsCount(
                ctx, 0, dlg, 0, 400, -1, true, true), "8-arg mention 0 clears");
        check(!ColgramLocalReadStore.isMentionLocallyRead(ctx, 0, dlg, 300), "mention 300 cleared");
        checkEq(0L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 0, 500, true), "topic mention 0 clears");
        checkEq(2L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 2, 500, false), "topic mention no longer clamped");
        // Dialog-wide all-mentions watermark DOES clamp topic counts <= wm.
        check(ColgramLocalReadStore.recordAllMentionsRead(ctx, 0, dlg, 550), "recordAllMentionsRead 550");
        checkEq(0L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 2, 550, false), "dialog all-mentions wm clamps topic <= 550");
        checkEq(2L, ColgramLocalReadStore.clampServerTopicUnreadMentionsCount(
                ctx, 0, dlg, topic, 2, 551, false), "topic > dialog all-mentions wm passes through");
    }

    private static void test5PollVotesSuppressionAndRestart() throws Exception {
        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        initStore(ctx);

        long dlg = -100555666777L;
        long topic = 7L;
        check(ColgramLocalReadStore.recordLocalPollVotesCleared(ctx, 0, dlg, 0L, 2, 800), "dialog poll cleared");
        check(ColgramLocalReadStore.recordLocalPollVotesCleared(ctx, 0, dlg, topic, 1, 800), "topic poll cleared");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 2, 950, true),
                "poll suppression survives top_message growth");
        checkEq(1L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 3, 950, true),
                "new poll vote visible");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, topic, 1, 950, true),
                "topic poll vote clamped");

        // allowClearCaughtUp=false keeps suppression.
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 0, 950, false),
                "poll 0 no-clear");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 2, 950, false),
                "poll suppression kept");

        // Persist across restart.
        ColgramLocalReadStore.flushNow();
        ColgramLocalReadStore.resetForTests();
        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "reload completed");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 2, 950, false),
                "dialog poll suppression survives restart");
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, topic, 1, 950, false),
                "topic poll suppression survives restart");

        // Clear on fresh server 0.
        checkEq(0L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 0, 950, true),
                "poll 0 clears");
        checkEq(2L, ColgramLocalReadStore.clampServerUnreadPollVotesCount(ctx, 0, dlg, 0L, 2, 950, false),
                "dialog poll suppression cleared");
    }

    private static void test6LegacyShouldClampCompatibility() throws Exception {
        Map<String, Object> backing = new HashMap<>();
        Context ctx = createMockContext(backing);
        initStore(ctx);

        long dlg = 123456L;
        check(ColgramLocalReadStore.recordLocalReactionsRead(ctx, 0, dlg, 500), "legacy recordLocalReactionsRead");
        check(ColgramLocalReadStore.shouldClampUnreadReactions(ctx, 0, dlg, 500, 3), "legacy clamp <= 500");
        check(!ColgramLocalReadStore.shouldClampUnreadReactions(ctx, 0, dlg, 505, 3),
                "legacy shouldClampUnreadReactions > 500 returns false");
    }

    private static final class MockPrefsContext extends ContextWrapper {
        SharedPreferences prefs;
        MockPrefsContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private static Context createMockContext(Map<String, Object> backing) throws Exception {
        SharedPreferences sp = new InMemoryPrefs(backing);
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        MockPrefsContext ctx = (MockPrefsContext) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, MockPrefsContext.class);
        ctx.prefs = sp;
        return ctx;
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data;

        InMemoryPrefs(Map<String, Object> data) {
            this.data = data;
        }

        @Override public Map<String, ?> getAll() { synchronized (data) { return new HashMap<>(data); } }
        @Override public String getString(String k, String d) { synchronized (data) { Object v = data.get(k); return v instanceof String ? (String) v : d; } }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String k, Set<String> d) { synchronized (data) { Object v = data.get(k); return v instanceof Set ? new HashSet<>((Set<String>) v) : d; } }
        @Override public int getInt(String k, int d) { synchronized (data) { Object v = data.get(k); return v instanceof Integer ? (Integer) v : d; } }
        @Override public long getLong(String k, long d) { synchronized (data) { Object v = data.get(k); return v instanceof Long ? (Long) v : d; } }
        @Override public float getFloat(String k, float d) { synchronized (data) { Object v = data.get(k); return v instanceof Float ? (Float) v : d; } }
        @Override public boolean getBoolean(String k, boolean d) { synchronized (data) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : d; } }
        @Override public boolean contains(String k) { synchronized (data) { return data.containsKey(k); } }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> puts = new HashMap<>();
                private final Set<String> removes = new HashSet<>();
                private boolean clear;

                @Override public Editor putString(String k, String v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { puts.put(k, v == null ? null : new HashSet<>(v)); removes.remove(k); return this; }
                @Override public Editor putInt(String k, int v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putLong(String k, long v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putFloat(String k, float v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putBoolean(String k, boolean v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor remove(String k) { removes.add(k); puts.remove(k); return this; }
                @Override public Editor clear() { clear = true; puts.clear(); removes.clear(); return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    synchronized (data) {
                        if (clear) data.clear();
                        for (String r : removes) data.remove(r);
                        for (Map.Entry<String, Object> e : puts.entrySet()) {
                            if (e.getValue() == null) data.remove(e.getKey());
                            else data.put(e.getKey(), e.getValue());
                        }
                    }
                }
            };
        }
    }
}
