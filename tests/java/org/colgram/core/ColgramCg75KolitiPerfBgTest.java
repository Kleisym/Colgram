package org.colgram.core;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM regression tests for CG75:
 * 1) ColgramAiConfig NEXUS v31 defaults (SAM off, L2 Async Vault on, Guard on, idle unload 90s lock).
 * 2) ColgramAiChatStore unread count increment/clear/total/latest + persistence round-trip.
 * 3) ColgramAiAgentTools tightened queryNeedsDialogDirectory & 1-arg queryAllowsToolCalls.
 * 4) ColgramAiEngine ActiveGenerationSnapshot, detach/attach without cancel, markReplyPersisted dedup,
 *    and setHistoryForSession cache preservation.
 * 5) ColgramForegroundService & ColgramNotificationCenter CG75 constants & safe null-context guards.
 */
public final class ColgramCg75KolitiPerfBgTest {

    private static int checks = 0;

    private ColgramCg75KolitiPerfBgTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg75KolitiPerfBgTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg75KolitiPerfBgTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test1ConfigDefaults();
            test2ChatStoreUnreadRoundTrip();
            test3TightenedToolAndDirectoryRouting();
            test4EngineBackgroundCoordinatorContracts();
            test5ForegroundAndNotificationConstants();
        } finally {
            ColgramAiChatStore.resetForTest();
            ColgramForegroundService.resetStateForTest();
        }
        System.out.println("ColgramCg75KolitiPerfBgTest PASSED (" + checks + " checks)");
    }

    private static void test1ConfigDefaults() {
        check(ColgramAiConfig.isNexusSamDraftEnabled(null), "CG86 SAM drafter defaults ON (active nexus_sam)");
        check(ColgramAiConfig.isNexusDiskVaultEnabled(null), "NEXUS L2 Async Vault must default ON");
        check(ColgramAiConfig.isNexusGuardEnabled(null), "NEXUS DegenerationGuard must default ON");
        checkEq(180L, ColgramAiConfig.getIdleUnloadSeconds(null), "CG86 DEFAULT_IDLE_UNLOAD_SEC is 180s");
    }

    private static void test2ChatStoreUnreadRoundTrip() throws Exception {
        File tmpDir = Files.createTempDirectory("cg75_chat_unread_").toFile();
        try {
            ColgramAiChatStore.resetForTest();
            ColgramAiChatStore.init(tmpDir);
            ColgramAiChatStore.ChatSession s1 = ColgramAiChatStore.getOrCreateSessionForDialog(0L, "");
            ColgramAiChatStore.ChatSession s2 = ColgramAiChatStore.getOrCreateSessionForDialog(12345L, "Dev Chat");
            checkEq(0L, ColgramAiChatStore.getTotalUnreadCount(), "initial unread total == 0");
            check("".equals(ColgramAiChatStore.getLatestUnreadSessionId()), "initial latest unread empty");

            checkEq(1L, ColgramAiChatStore.markSessionUnread(s1.id), "mark s1 unread -> 1");
            Thread.sleep(10L);
            checkEq(1L, ColgramAiChatStore.markSessionUnread(s2.id), "mark s2 unread -> 1");
            checkEq(2L, ColgramAiChatStore.markSessionUnread(s2.id), "mark s2 unread -> 2");
            checkEq(3L, ColgramAiChatStore.getTotalUnreadCount(), "total unread == 3");
            check(s2.id.equals(ColgramAiChatStore.getLatestUnreadSessionId()), "latest unread == s2");

            // Force flush and reload from disk to verify JSON "u" persistence round-trip.
            ColgramAiChatStore.flushPendingSavesAsync();
            Thread.sleep(150L);
            ColgramAiChatStore.resetForTest();
            ColgramAiChatStore.init(tmpDir);
            checkEq(3L, ColgramAiChatStore.getTotalUnreadCount(), "unread total persisted across reload");
            check(s2.id.equals(ColgramAiChatStore.getLatestUnreadSessionId()), "latest unread persisted across reload");

            check(ColgramAiChatStore.clearSessionUnread(s2.id), "clear s2 returns true");
            check(!ColgramAiChatStore.clearSessionUnread(s2.id), "clear s2 twice returns false");
            checkEq(1L, ColgramAiChatStore.getTotalUnreadCount(), "remaining unread == 1");
            check(s1.id.equals(ColgramAiChatStore.getLatestUnreadSessionId()), "latest unread now s1");
            check(ColgramAiChatStore.clearSessionUnread(s1.id), "clear s1 returns true");
            checkEq(0L, ColgramAiChatStore.getTotalUnreadCount(), "total unread back to 0");
        } finally {
            ColgramAiChatStore.resetForTest();
            File[] files = tmpDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    private static void test3TightenedToolAndDirectoryRouting() {
        // Generic coding/creative/factual queries must NOT trigger 22-dialog dump or tool guide.
        check(!ColgramAiAgentTools.queryNeedsDialogDirectory("напиши код на python", ""), "python code != dir");
        check(!ColgramAiAgentTools.queryNeedsDialogDirectory("напиши функцию сортировки", ""), "code fn != dir");
        check(!ColgramAiAgentTools.queryNeedsDialogDirectory("напиши текст про космос", ""), "essay != dir");
        check(!ColgramAiAgentTools.queryNeedsDialogDirectory("скажи что такое фотосинтез", ""), "science q != dir");
        check(!ColgramAiAgentTools.queryAllowsToolCalls("напиши код на python"), "python code != tools");
        check(!ColgramAiAgentTools.queryAllowsToolCalls("привет, как дела?"), "greeting != tools");

        // Actual messaging/recipient/chat queries MUST keep directory & tool routing active.
        check(ColgramAiAgentTools.queryNeedsDialogDirectory("напиши @kleisym привет", ""), "@mention needs dir");
        check(ColgramAiAgentTools.queryNeedsDialogDirectory("отправь сообщение в чат Dev", ""), "send msg needs dir");
        check(ColgramAiAgentTools.queryNeedsDialogDirectory("покажи список чатов", ""), "list chats needs dir");
        check(ColgramAiAgentTools.queryNeedsDialogDirectory("напиши ему привет", "Алексей"), "pronoun + target needs dir");
        check(ColgramAiAgentTools.queryAllowsToolCalls("отправь сообщение в чат Dev"), "send msg allows tools");
    }

    @SuppressWarnings("unchecked")
    private static void test4EngineBackgroundCoordinatorContracts() throws Exception {
        // Allocate ColgramAiEngine without running android.os.Looper.getMainLooper() stub on pure JVM.
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        ColgramAiEngine engine = (ColgramAiEngine) unsafe.getClass()
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, ColgramAiEngine.class);

        setField(engine, "generationObservers", new java.util.concurrent.CopyOnWriteArrayList<>());
        setField(engine, "activeGenLock", new Object());
        AtomicReference<ColgramAiEngine.ActiveGenerationSnapshot> ref = new AtomicReference<>(null);
        setField(engine, "activeGeneration", ref);
        setField(engine, "persistedReplyReqIds", new java.util.LinkedHashSet<>());
        setField(engine, "lastBgNotifUpdateMs", new java.util.concurrent.atomic.AtomicLong(0L));
        java.util.concurrent.atomic.AtomicLong reqSeq = new java.util.concurrent.atomic.AtomicLong(0L);
        setField(engine, "requestSeq", reqSeq);
        setField(engine, "busy", new java.util.concurrent.atomic.AtomicBoolean(false));
        setField(engine, "cancelled", new java.util.concurrent.atomic.AtomicBoolean(false));
        List<ColgramAiContextEngine.ConversationTurn> mem = new java.util.ArrayList<>();
        setField(engine, "conversationMemory", mem);
        setField(engine, "nativeRenderedTurns", new java.util.ArrayList<>());
        setField(engine, "activeNativeSessionId", "");
        setField(engine, "activeNativeSysPrompt", "");

        long testReqId = reqSeq.incrementAndGet();
        ColgramAiEngine.ActiveGenerationSnapshot snap = new ColgramAiEngine.ActiveGenerationSnapshot(
                testReqId, "sess_cg75", 42L, "Test Session", "Привет",
                "Колити отвечает…", "Привет!", false, true, false,
                System.currentTimeMillis(), "THINKING");
        try {
            ref.set(snap);
            check(engine.isGeneratingForSession("sess_cg75"), "isGeneratingForSession true for matching session");
            check(!engine.isGeneratingForSession("other_sess"), "isGeneratingForSession false for other session");

            // Detaching sheet UI must NOT cancel or clear active generation; it marks backgrounded=true.
            engine.detachSheetUi("sess_cg75");
            ColgramAiEngine.ActiveGenerationSnapshot afterDetach = engine.getActiveGeneration();
            check(afterDetach != null && afterDetach.running && afterDetach.backgrounded,
                    "detachSheetUi keeps generation running and marks backgrounded");

            // Re-attaching clears backgrounded while staying running.
            engine.attachSheetUi("sess_cg75");
            ColgramAiEngine.ActiveGenerationSnapshot afterAttach = engine.getActiveGeneration();
            check(afterAttach != null && afterAttach.running && !afterAttach.backgrounded,
                    "attachSheetUi keeps running and clears backgrounded");

            // markReplyPersisted guarantees single-persistence per reqId.
            check(engine.markReplyPersisted(testReqId), "first markReplyPersisted wins");
            check(!engine.markReplyPersisted(testReqId), "second markReplyPersisted rejected");

            // setHistoryForSession while generating for same session must preserve live memory.
            List<ColgramAiContextEngine.ConversationTurn> oneTurn =
                    Collections.singletonList(new ColgramAiContextEngine.ConversationTurn("q1", "a1"));
            mem.clear();
            mem.addAll(oneTurn);
            engine.setHistoryForSession("sess_cg75",
                    Arrays.asList(
                            new ColgramAiContextEngine.ConversationTurn("x", "y"),
                            new ColgramAiContextEngine.ConversationTurn("z", "w")));
            checkEq(1L, mem.size(), "setHistoryForSession must NOT clobber memory while session is generating");

            // Request backwards-compat fields.
            ColgramAiEngine.Request req = new ColgramAiEngine.Request(
                    "hi", ColgramAiContextEngine.AssistantMode.AUTO, "", "",
                    null, null, null, false, false, false, null, "", null, "sess_cg75");
            req.sessionTitle = "My Chat";
            req.boundDialogId = 99L;
            check("My Chat".equals(req.sessionTitle) && req.boundDialogId == 99L, "Request fields writable");
        } finally {
            ref.set(null);
            ColgramForegroundService.updateKolitiNotification(null, false, null, null, null);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void test5ForegroundAndNotificationConstants() {
        check("org.colgram.action.STOP_KOLITI".equals(ColgramForegroundService.ACTION_STOP_KOLITI),
                "ACTION_STOP_KOLITI exact string");
        check("colgram_open_koliti".equals(ColgramNotificationCenter.EXTRA_OPEN_KOLITI),
                "EXTRA_OPEN_KOLITI exact string");
        check("colgram_koliti_session_id".equals(ColgramNotificationCenter.EXTRA_KOLITI_SESSION_ID),
                "EXTRA_KOLITI_SESSION_ID exact string");
        check("colgram_koliti_dialog_id".equals(ColgramNotificationCenter.EXTRA_KOLITI_DIALOG_ID),
                "EXTRA_KOLITI_DIALOG_ID exact string");
        checkEq(772901L, ColgramNotificationCenter.KOLITI_REPLY_NOTIFY_ID, "KOLITI_REPLY_NOTIFY_ID lock");

        // Null-context calls must be completely safe (no throw).
        ColgramForegroundService.updateKolitiNotification(null, false, null, null, null);
        ColgramNotificationCenter.notifyKolitiReply(null, "s1", 0L, "Колити", "Ответ готов");
        ColgramNotificationCenter.cancelKolitiReplyNotification(null);
        check(true, "null-context FGS and notification calls safe");
    }
}
