package org.colgram.core;

import android.app.ActivityManager;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Autonomous orchestrator for Koliti:
 * - Single flagship custom-tuned model (Koliti Core v3 (Qwen3.5-2B): Hybrid Gated DeltaNet + Vision)
 * - Zero-manual-choice Intent Planner (web synthesis, chat RAG, vision, draft insertion, in-app actions)
 * - Grounded anti-hallucination sampling + web distillation (never dumps raw scraped junk)
 * - Adaptive RAM, quantized KV cache, FlashAttention & thermal thread governor
 */
public final class ColgramAiEngine {

    public static final class ToolResult {
        public final boolean ok;
        public final boolean isQueryTool;
        public final boolean dismissSheetOnFinish;
        public final String toolName;
        public final String resolvedTarget;
        public final String observation;

        public ToolResult(
                boolean ok,
                boolean isQueryTool,
                boolean dismissSheetOnFinish,
                String toolName,
                String resolvedTarget,
                String observation
        ) {
            this.ok = ok;
            this.isQueryTool = isQueryTool;
            this.dismissSheetOnFinish = dismissSheetOnFinish;
            this.toolName = toolName == null ? "" : toolName;
            this.resolvedTarget = resolvedTarget == null ? "" : resolvedTarget;
            this.observation = observation == null ? "" : observation;
        }
    }

    public interface ToolExecutor {
        ToolResult executeTool(String normalizedToolAction);
    }

    public interface ResponseListener {
        default void onPlanResolved(ColgramAiContextEngine.IntentPlan plan) {}
        default void onDirectUiAction(String uiAction) {}
        default void onToolResult(ToolResult result) {}
        default void onPluginInstalled(ColgramAiAgentTools.InstalledPluginResult plugin) {}
        void onStage(String stageLabel);
        void onWebHits(List<ColgramAiWebSearch.SearchHit> hits);
        void onTokenDelta(String accumulatedVisibleText, boolean isThinking);
        void onFinished(String finalText, String footerInfo, boolean usedLocalModel);
        void onError(String message);
    }

    public static final class ActiveGenerationSnapshot {
        public final long reqId;
        public final String sessionId;
        public final long boundDialogId;
        public final String sessionTitle;
        public final String userQuery;
        public final String stageLabel;
        public final String accumulatedText;
        public final boolean isThinking;
        public final boolean running;
        public final boolean backgrounded;
        public final long startedAtMs;
        public final String orbStateName;

        public ActiveGenerationSnapshot(
                long reqId,
                String sessionId,
                long boundDialogId,
                String sessionTitle,
                String userQuery,
                String stageLabel,
                String accumulatedText,
                boolean isThinking,
                boolean running,
                boolean backgrounded,
                long startedAtMs,
                String orbStateName
        ) {
            this.reqId = reqId;
            this.sessionId = sessionId == null ? "" : sessionId;
            this.boundDialogId = boundDialogId;
            this.sessionTitle = sessionTitle == null ? "" : sessionTitle;
            this.userQuery = userQuery == null ? "" : userQuery;
            this.stageLabel = stageLabel == null ? "" : stageLabel;
            this.accumulatedText = accumulatedText == null ? "" : accumulatedText;
            this.isThinking = isThinking;
            this.running = running;
            this.backgrounded = backgrounded;
            this.startedAtMs = startedAtMs;
            this.orbStateName = orbStateName == null ? "IDLE" : orbStateName;
        }
    }

    public interface GenerationObserver {
        void onGenerationUpdated(ActiveGenerationSnapshot snapshot);
        void onGenerationCompleted(
                String sessionId,
                long boundDialogId,
                String sessionTitle,
                String userQuery,
                String finalText,
                String footerInfo,
                boolean stoppedByUser,
                boolean backgrounded);
        void onGenerationFailed(
                String sessionId,
                long boundDialogId,
                String errorMessage,
                boolean backgrounded);
    }

    public static final class Request {
        public final String userQuery;
        public final ColgramAiContextEngine.AssistantMode mode;
        public final String activeChatTitle;
        public final String activeChatMeta;
        public final List<ColgramAiContextEngine.ChatSnippet> activeChatMessages;
        public final List<ColgramAiContextEngine.ChatSnippet> crossChatMessages;
        public final List<String> mediaPaths;
        public final boolean forceWebSearch;
        public final boolean hasActiveChat;
        public final boolean forceAttachChatContext;
        public final List<String> fallbackChatMediaPaths;
        public final String dialogDirectory;
        public final ToolExecutor toolExecutor;
        public final String sessionId;
        public String sessionTitle = "";
        public long boundDialogId = 0L;
        public List<ColgramAiContextEngine.ConversationTurn> sessionHistory = null;

        public Request(
                String userQuery,
                ColgramAiContextEngine.AssistantMode mode,
                String activeChatTitle,
                List<ColgramAiContextEngine.ChatSnippet> activeChatMessages,
                List<ColgramAiContextEngine.ChatSnippet> crossChatMessages,
                List<String> mediaPaths,
                boolean forceWebSearch
        ) {
            this(userQuery, mode, activeChatTitle, "", activeChatMessages, crossChatMessages,
                    mediaPaths, forceWebSearch,
                    activeChatMessages != null && !activeChatMessages.isEmpty(), false, null, "", null, "");
        }

        public Request(
                String userQuery,
                ColgramAiContextEngine.AssistantMode mode,
                String activeChatTitle,
                List<ColgramAiContextEngine.ChatSnippet> activeChatMessages,
                List<ColgramAiContextEngine.ChatSnippet> crossChatMessages,
                List<String> mediaPaths,
                boolean forceWebSearch,
                boolean hasActiveChat,
                List<String> fallbackChatMediaPaths
        ) {
            this(userQuery, mode, activeChatTitle, "", activeChatMessages, crossChatMessages,
                    mediaPaths, forceWebSearch, hasActiveChat, false, fallbackChatMediaPaths, "", null, "");
        }

        public Request(
                String userQuery,
                ColgramAiContextEngine.AssistantMode mode,
                String activeChatTitle,
                String activeChatMeta,
                List<ColgramAiContextEngine.ChatSnippet> activeChatMessages,
                List<ColgramAiContextEngine.ChatSnippet> crossChatMessages,
                List<String> mediaPaths,
                boolean forceWebSearch,
                boolean hasActiveChat,
                List<String> fallbackChatMediaPaths
        ) {
            this(userQuery, mode, activeChatTitle, activeChatMeta, activeChatMessages, crossChatMessages,
                    mediaPaths, forceWebSearch, hasActiveChat, false, fallbackChatMediaPaths, "", null, "");
        }

        public Request(
                String userQuery,
                ColgramAiContextEngine.AssistantMode mode,
                String activeChatTitle,
                String activeChatMeta,
                List<ColgramAiContextEngine.ChatSnippet> activeChatMessages,
                List<ColgramAiContextEngine.ChatSnippet> crossChatMessages,
                List<String> mediaPaths,
                boolean forceWebSearch,
                boolean hasActiveChat,
                boolean forceAttachChatContext,
                List<String> fallbackChatMediaPaths
        ) {
            this(userQuery, mode, activeChatTitle, activeChatMeta, activeChatMessages, crossChatMessages,
                    mediaPaths, forceWebSearch, hasActiveChat, forceAttachChatContext, fallbackChatMediaPaths, "", null, "");
        }

        public Request(
                String userQuery,
                ColgramAiContextEngine.AssistantMode mode,
                String activeChatTitle,
                String activeChatMeta,
                List<ColgramAiContextEngine.ChatSnippet> activeChatMessages,
                List<ColgramAiContextEngine.ChatSnippet> crossChatMessages,
                List<String> mediaPaths,
                boolean forceWebSearch,
                boolean hasActiveChat,
                boolean forceAttachChatContext,
                List<String> fallbackChatMediaPaths,
                String dialogDirectory,
                ToolExecutor toolExecutor
        ) {
            this(userQuery, mode, activeChatTitle, activeChatMeta, activeChatMessages, crossChatMessages,
                    mediaPaths, forceWebSearch, hasActiveChat, forceAttachChatContext, fallbackChatMediaPaths,
                    dialogDirectory, toolExecutor, "");
        }

        public Request(
                String userQuery,
                ColgramAiContextEngine.AssistantMode mode,
                String activeChatTitle,
                String activeChatMeta,
                List<ColgramAiContextEngine.ChatSnippet> activeChatMessages,
                List<ColgramAiContextEngine.ChatSnippet> crossChatMessages,
                List<String> mediaPaths,
                boolean forceWebSearch,
                boolean hasActiveChat,
                boolean forceAttachChatContext,
                List<String> fallbackChatMediaPaths,
                String dialogDirectory,
                ToolExecutor toolExecutor,
                String sessionId
        ) {
            this.userQuery = userQuery == null ? "" : userQuery.trim();
            this.mode = mode == null ? ColgramAiContextEngine.AssistantMode.AUTO : mode;
            this.activeChatTitle = activeChatTitle == null ? "" : activeChatTitle;
            this.activeChatMeta = activeChatMeta == null ? "" : activeChatMeta.trim();
            this.activeChatMessages = activeChatMessages;
            this.crossChatMessages = crossChatMessages;
            this.mediaPaths = mediaPaths;
            this.forceWebSearch = forceWebSearch;
            this.hasActiveChat = hasActiveChat;
            this.forceAttachChatContext = forceAttachChatContext;
            this.fallbackChatMediaPaths = fallbackChatMediaPaths;
            this.dialogDirectory = dialogDirectory == null ? "" : dialogDirectory.trim();
            this.toolExecutor = toolExecutor;
            this.sessionId = sessionId == null ? "" : sessionId.trim();
        }
    }

    private static final class Holder {
        static final ColgramAiEngine INSTANCE = new ColgramAiEngine();
    }
    private static final int MAX_MEMORY_TURNS = 12;
    private static final int MAX_AGENT_STEPS = 5;

    private final ExecutorService worker = createWorkerExecutor();

    private static ExecutorService createWorkerExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1,
                1,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "colgram-ai-worker");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicLong requestSeq = new AtomicLong(0L);
    private final List<ColgramAiContextEngine.ConversationTurn> conversationMemory = new ArrayList<>();
    private final List<ColgramAiContextEngine.ConversationTurn> nativeRenderedTurns = new ArrayList<>();
    private final List<ColgramAiContextEngine.ConversationTurn> nativeSourceTurns = new ArrayList<>();
    private String activeMemorySessionId = "";
    private String activeNativeSessionId = "";
    private String activeNativeSysPrompt = "";
    private volatile String lastReferencedChatTarget = "";

    private final CopyOnWriteArrayList<GenerationObserver> generationObservers = new CopyOnWriteArrayList<>();
    private final Object activeGenLock = new Object();
    private final AtomicReference<ActiveGenerationSnapshot> activeGeneration = new AtomicReference<>(null);
    private final LinkedHashSet<Long> persistedReplyReqIds = new LinkedHashSet<>();
    private final AtomicLong lastBgNotifUpdateMs = new AtomicLong(0L);

    private volatile String loadedModelKey = "";
    private volatile int loadedCtxBudget = 0;
    private volatile boolean loadedWithVision = false;
    private volatile boolean modelLoaded = false;
    private volatile Context appCtxRef = null;
    private final AtomicBoolean warmUpQueued = new AtomicBoolean(false);
    private final AtomicBoolean warmingUp = new AtomicBoolean(false);
    private final AtomicBoolean warmUpCancelled = new AtomicBoolean(false);
    private final AtomicLong pendingRequestSeq = new AtomicLong(0L);
    private final AtomicBoolean pendingReloadAfterGen = new AtomicBoolean(false);
    private final AtomicBoolean pendingUnloadAfterBgGen = new AtomicBoolean(false);
    private volatile long idleUnloadDeadlineElapsedMs = 0L;
    private volatile boolean cryoListenerRegistered = false;
    private final ColgramCryoPulse.TierListener cryoTierListener = (prev, next) -> {
        if (next != null && (next.tier == ColgramCryoPulse.CryoTier.T4_CRYO_LIGHT_SLEEP
                || next.tier == ColgramCryoPulse.CryoTier.T5_CRYO_DEEP_SLEEP)) {
            unloadIfIdleInBackground();
        }
    };

    private final Runnable idleUnloadTask = () -> {
        idleUnloadDeadlineElapsedMs = 0L;
        unloadModelAsync();
    };

    private ColgramAiEngine() {}

    public static ColgramAiEngine getInstance() {
        return Holder.INSTANCE;
    }

    public boolean isBusy() {
        ActiveGenerationSnapshot snap = activeGeneration.get();
        return busy.get() || (snap != null && snap.running);
    }

    public boolean isModelLoaded() {
        return modelLoaded;
    }

    public void addGenerationObserver(GenerationObserver observer) {
        if (observer != null) {
            generationObservers.addIfAbsent(observer);
        }
    }

    public void removeGenerationObserver(GenerationObserver observer) {
        if (observer != null) {
            generationObservers.remove(observer);
        }
    }

    public ActiveGenerationSnapshot getActiveGeneration() {
        return activeGeneration.get();
    }

    public boolean isGeneratingForSession(String sessionId) {
        ActiveGenerationSnapshot snap = activeGeneration.get();
        if (snap == null || !snap.running) return false;
        if (sessionId == null || sessionId.isEmpty()) return true;
        return sessionId.equals(snap.sessionId);
    }

    public long getCurrentRequestId() {
        return requestSeq.get();
    }

    public void detachSheetUi(String sessionId) {
        final ActiveGenerationSnapshot updated;
        synchronized (activeGenLock) {
            ActiveGenerationSnapshot cur = activeGeneration.get();
            if (cur == null || !cur.running) return;
            if (cancelled.get() && cancelledReqId.get() == cur.reqId) return;
            if (sessionId != null && !sessionId.isEmpty() && !sessionId.equals(cur.sessionId)) return;
            if (cur.backgrounded) {
                updated = cur;
            } else {
                updated = copySnapshot(cur, cur.stageLabel, cur.accumulatedText, cur.isThinking, true, true, cur.orbStateName);
                activeGeneration.set(updated);
            }
        }
        notifyObserversUpdated(updated);
        engageBgNotification(appCtxRef, updated, true);
    }

    public void attachSheetUi(String sessionId) {
        if (pendingUnloadAfterBgGen != null) pendingUnloadAfterBgGen.set(false);
        idleUnloadDeadlineElapsedMs = 0L;
        if (mainHandler != null && idleUnloadTask != null) mainHandler.removeCallbacks(idleUnloadTask);
        final ActiveGenerationSnapshot updated;
        synchronized (activeGenLock) {
            ActiveGenerationSnapshot cur = activeGeneration.get();
            if (cur == null || !cur.running) return;
            if (sessionId != null && !sessionId.isEmpty() && !sessionId.equals(cur.sessionId)) return;
            if (!cur.backgrounded) {
                updated = cur;
            } else {
                updated = copySnapshot(cur, cur.stageLabel, cur.accumulatedText, cur.isThinking, true, false, cur.orbStateName);
                activeGeneration.set(updated);
            }
        }
        notifyObserversUpdated(updated);
        if (safeIsAppInForeground()) {
            releaseBgNotification(appCtxRef);
        }
    }

    public void onAppPausedWhileGenerating(Context ctx) {
        if (ctx != null) {
            try {
                Context app = ctx.getApplicationContext();
                this.appCtxRef = app != null ? app : ctx;
            } catch (Throwable ignored) {}
        }
        if (!busy.get()) {
            if (idleUnloadDeadlineElapsedMs > 0L
                    && SystemClock.elapsedRealtime() >= idleUnloadDeadlineElapsedMs
                    && modelLoaded) {
                unloadModelAsync();
            }
            return;
        }
        final ActiveGenerationSnapshot updated;
        synchronized (activeGenLock) {
            ActiveGenerationSnapshot cur = activeGeneration.get();
            if (cur == null || !cur.running) return;
            updated = cur.backgrounded
                    ? cur
                    : copySnapshot(cur, cur.stageLabel, cur.accumulatedText, cur.isThinking, true, true, cur.orbStateName);
            activeGeneration.set(updated);
        }
        notifyObserversUpdated(updated);
        engageBgNotification(ctx != null ? ctx : appCtxRef, updated, true);
    }

    public boolean markReplyPersisted(long reqId) {
        if (reqId <= 0L) return false;
        synchronized (persistedReplyReqIds) {
            if (reqId < requestSeq.get() - 32L) {
                return false;
            }
            if (persistedReplyReqIds.contains(reqId)) {
                return false;
            }
            persistedReplyReqIds.add(reqId);
            while (persistedReplyReqIds.size() > 32) {
                Iterator<Long> it = persistedReplyReqIds.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
            return true;
        }
    }

    private final java.util.concurrent.atomic.AtomicLong cancelledReqId = new java.util.concurrent.atomic.AtomicLong(0L);

    public synchronized void clearHistory() {
        if (isBusy()) return;
        conversationMemory.clear();
        nativeRenderedTurns.clear();
        nativeSourceTurns.clear();
        activeMemorySessionId = "";
        activeNativeSessionId = "";
        activeNativeSysPrompt = "";
        lastReferencedChatTarget = "";
        clearNativeMemoryAsync();
    }

    public synchronized void setHistory(List<ColgramAiContextEngine.ConversationTurn> turns) {
        if (isBusy()) return;
        applyHistoryLocked("", turns);
    }

    public synchronized void setHistoryForSession(String sessionId, List<ColgramAiContextEngine.ConversationTurn> turns) {
        String normId = sessionId == null ? "" : sessionId.trim();
        if (isBusy() || isGeneratingForSession(normId)) {
            return;
        }
        if (!normId.isEmpty() && normId.equals(activeMemorySessionId) && normId.equals(activeNativeSessionId)
                && historyMatches(conversationMemory, turns)) {
            return;
        }
        applyHistoryLocked(normId, turns);
    }

    private void applyHistoryLocked(String sessionId, List<ColgramAiContextEngine.ConversationTurn> turns) {
        conversationMemory.clear();
        nativeRenderedTurns.clear();
        nativeSourceTurns.clear();
        String normId = sessionId == null ? "" : sessionId;
        activeMemorySessionId = normId;
        activeNativeSessionId = normId;
        activeNativeSysPrompt = "";
        lastReferencedChatTarget = "";
        if (turns != null) {
            int start = Math.max(0, turns.size() - MAX_MEMORY_TURNS);
            for (int i = start; i < turns.size(); i++) {
                ColgramAiContextEngine.ConversationTurn turn = turns.get(i);
                conversationMemory.add(turn);
                if (turn != null && !turn.userQuery.isEmpty()) {
                    ColgramAiAgentTools.NaturalSendIntent ns =
                            ColgramAiAgentTools.parseNaturalMessagingIntent(turn.userQuery, lastReferencedChatTarget, "");
                    if (ns.matched && !ns.target.isEmpty()) {
                        lastReferencedChatTarget = ns.target;
                    } else {
                        ColgramAiAgentTools.DirectCommandResult dc = ColgramAiAgentTools.parseCrossChatDraftCommand(turn.userQuery);
                        if (dc.handled && dc.uiAction.contains(":") && dc.uiAction.contains("|")) {
                            String t = dc.uiAction.substring(dc.uiAction.indexOf(':') + 1, dc.uiAction.indexOf('|')).trim();
                            if (!t.isEmpty()) lastReferencedChatTarget = t;
                        }
                    }
                }
            }
        }
        clearNativeMemoryAsync();
    }

    private static boolean historyMatches(
            List<ColgramAiContextEngine.ConversationTurn> current,
            List<ColgramAiContextEngine.ConversationTurn> incoming
    ) {
        int inSize = incoming == null ? 0 : incoming.size();
        int inStart = Math.max(0, inSize - MAX_MEMORY_TURNS);
        int trimmedSize = inSize - inStart;
        if (current.size() != trimmedSize) return false;
        for (int i = 0; i < trimmedSize; i++) {
            ColgramAiContextEngine.ConversationTurn a = current.get(i);
            ColgramAiContextEngine.ConversationTurn b = incoming.get(inStart + i);
            if (a == null && b == null) continue;
            if (a == null || b == null) return false;
            if (!a.userQuery.equals(b.userQuery) || !a.assistantReply.equals(b.assistantReply)) {
                return false;
            }
        }
        return true;
    }

    private void clearNativeMemoryAsync() {
        worker.execute(() -> {
            if (ColgramNativeLlama.isLoaded() && modelLoaded) {
                try {
                    ColgramNativeLlama.nativeClearMemory();
                } catch (Throwable ignored) {}
            }
        });
    }

    private synchronized List<ColgramAiContextEngine.ConversationTurn> snapshotHistory() {
        return new ArrayList<>(conversationMemory);
    }

    private synchronized List<ColgramAiContextEngine.ConversationTurn> snapshotHistoryForSession(String sessionId) {
        String normId = sessionId == null ? "" : sessionId.trim();
        if (!normId.isEmpty() && !activeMemorySessionId.isEmpty() && !normId.equals(activeMemorySessionId)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(conversationMemory);
    }

    private static boolean historyMatchesPrefix(
            List<ColgramAiContextEngine.ConversationTurn> cached,
            List<ColgramAiContextEngine.ConversationTurn> actual
    ) {
        if (cached.isEmpty() || cached.size() > actual.size()) return false;
        for (int i = 0; i < cached.size(); i++) {
            ColgramAiContextEngine.ConversationTurn a = cached.get(i);
            ColgramAiContextEngine.ConversationTurn b = actual.get(i);
            if (a == null || b == null) return false;
            if (!a.userQuery.equals(b.userQuery) || !a.assistantReply.equals(b.assistantReply)) {
                return false;
            }
        }
        return true;
    }

    private synchronized void recordTurn(String q, String ans) {
        recordTurn(activeMemorySessionId, q, ans);
    }

    private synchronized void recordTurn(String sessionId, String q, String ans) {
        if (q == null || q.isEmpty() || ans == null || ans.isEmpty()) return;
        String normId = sessionId == null ? "" : sessionId.trim();
        if (!normId.isEmpty() && !normId.equals(activeMemorySessionId)) {
            conversationMemory.clear();
            activeMemorySessionId = normId;
        }
        conversationMemory.add(new ColgramAiContextEngine.ConversationTurn(q, ans));
        while (conversationMemory.size() > MAX_MEMORY_TURNS) {
            conversationMemory.remove(0);
        }
    }

    public void cancelCurrent() {
        cancelledReqId.set(requestSeq.get());
        cancelled.set(true);
        if (ColgramNativeLlama.isLoaded()) {
            ColgramNativeLlama.nativeCancel();
        }
    }

    private void registerCryoListenerIfNeeded() {
        if (cryoListenerRegistered) return;
        synchronized (this) {
            if (cryoListenerRegistered) return;
            try {
                ColgramCryoPulse.addTierListener(cryoTierListener);
                cryoListenerRegistered = true;
            } catch (Throwable ignored) {}
        }
    }

    private void unregisterCryoListener() {
        if (!cryoListenerRegistered) return;
        synchronized (this) {
            if (!cryoListenerRegistered) return;
            try {
                ColgramCryoPulse.removeTierListener(cryoTierListener);
            } catch (Throwable ignored) {}
            cryoListenerRegistered = false;
        }
    }

    public void unloadModelAsync() {
        if (busy.get()) {
            pendingReloadAfterGen.set(true);
            return;
        }
        idleUnloadDeadlineElapsedMs = 0L;
        if (mainHandler != null) mainHandler.removeCallbacks(idleUnloadTask);
        worker.execute(() -> {
            if (busy.get()) {
                pendingReloadAfterGen.set(true);
                return;
            }
            if (ColgramNativeLlama.isLoaded() && modelLoaded) {
                ColgramNativeLlama.nativeUnload();
            }
            modelLoaded = false;
            loadedWithVision = false;
            loadedModelKey = "";
            loadedCtxBudget = 0;
            pendingUnloadAfterBgGen.set(false);
            unregisterCryoListener();
            if (appCtxRef != null) {
                ColgramAiModelManager.cleanupLazyVisionCache(appCtxRef);
            }
        });
    }

    public void unloadModelForceAsync() {
        idleUnloadDeadlineElapsedMs = 0L;
        if (mainHandler != null) mainHandler.removeCallbacks(idleUnloadTask);
        pendingReloadAfterGen.set(false);
        pendingUnloadAfterBgGen.set(false);
        cancelCurrent();
        worker.execute(() -> {
            if (ColgramNativeLlama.isLoaded() && modelLoaded) {
                ColgramNativeLlama.nativeUnload();
            }
            modelLoaded = false;
            loadedWithVision = false;
            loadedModelKey = "";
            loadedCtxBudget = 0;
            unregisterCryoListener();
            if (appCtxRef != null) {
                ColgramAiModelManager.cleanupLazyVisionCache(appCtxRef);
            }
        });
    }

    /**
     * Releases idle local GGUF memory when the app goes into deep background or the OS trims memory,
     * keeping background RSS tiny (~80 MB) and 0 native worker threads so Koliti draws 0% standby power.
     */
    public void unloadIfIdleInBackground() {
        warmUpCancelled.set(true);
        ColgramAiChatStore.flushPendingSavesAsync();
        if (modelLoaded && !isBusy() && !warmingUp.get()) {
            unloadModelAsync();
        } else if (modelLoaded && (isBusy() || warmingUp.get())) {
            pendingUnloadAfterBgGen.set(true);
        } else if (!modelLoaded && warmingUp.get()) {
            pendingUnloadAfterBgGen.set(true);
        } else if (!modelLoaded && !isBusy() && appCtxRef != null) {
            unregisterCryoListener();
            worker.execute(() -> ColgramAiModelManager.cleanupLazyVisionCache(appCtxRef));
        }
    }

    public String getNexusStatusSummary() {
        return ColgramNativeLlama.getNexusStatsSafe();
    }

    private void configureNativeNexus(Context ctx) {
        if (ctx == null || !ColgramNativeLlama.isLoaded()) return;
        java.io.File vaultDir = new java.io.File(ctx.getCacheDir(), "nexus_kv_vault");
        ColgramNativeLlama.configureNexusSafe(
                vaultDir.getAbsolutePath(),
                ColgramAiConfig.isNexusSamDraftEnabled(ctx),
                ColgramAiConfig.isNexusGuardEnabled(ctx),
                ColgramAiConfig.isNexusDiskVaultEnabled(ctx),
                96
        );
    }

    private int initNativeModelWithFallback(
            Context ctx,
            ColgramAiModelManager.ResolvedModelPaths paths,
            String mmprojArg,
            int ctxBudget,
            int threads,
            int kvBits,
            boolean flash
    ) {
        int rc;
        if (paths.directApkFd) {
            try (AssetFileDescriptor afd = ColgramAiModelManager.openEmbeddedCoreFd(ctx)) {
                if (afd != null && afd.getParcelFileDescriptor() != null) {
                    try {
                        rc = ColgramNativeLlama.nativeInitFromFd(
                                afd.getParcelFileDescriptor().getFd(),
                                afd.getStartOffset(),
                                afd.getLength(),
                                mmprojArg,
                                ctxBudget,
                                threads,
                                kvBits,
                                flash
                        );
                        if (rc == 0) {
                            ColgramAiModelManager.onDirectApkFdInitSucceeded(ctx);
                            configureNativeNexus(ctx);
                            return 0;
                        }
                        if (rc != -1 && rc != -2 && rc != -4) {
                            return rc;
                        }
                    } catch (UnsatisfiedLinkError ignored) {
                        ColgramAiModelManager.setDirectFdBlocked(true);
                    }
                } else {
                    ColgramAiModelManager.setDirectFdBlocked(true);
                }
            } catch (Throwable ignored) {
                ColgramAiModelManager.setDirectFdBlocked(true);
            }
            ColgramAiModelManager.setDirectFdBlocked(true);
            ColgramAiModelManager.ResolvedModelPaths extracted =
                    ColgramAiModelManager.ensureEmbeddedReadySync(ctx, null);
            if (!extracted.isReady() || extracted.directApkFd) {
                return -1;
            }
            rc = ColgramNativeLlama.nativeInit(extracted.modelPath, mmprojArg, ctxBudget, threads, kvBits, flash);
            if (rc == 0) {
                configureNativeNexus(ctx);
            }
            return rc;
        }
        rc = ColgramNativeLlama.nativeInit(paths.modelPath, mmprojArg, ctxBudget, threads, kvBits, flash);
        if (rc == 0) {
            configureNativeNexus(ctx);
        }
        return rc;
    }

    /**
     * Silently warms the text core AND prefills the static system prompt KV+SSM snapshot in background
     * when the user opens the Koliti sheet so typing time overlaps with initialization and the very
     * first question starts streaming immediately!
     */
    public void warmUpAsync(final Context appCtx) {
        if (appCtx == null || !ColgramNativeLlama.isLoaded() || isBusy()) return;
        if (!warmUpQueued.compareAndSet(false, true)) return;
        final Context ctx = appCtx.getApplicationContext();
        this.appCtxRef = ctx;
        pendingUnloadAfterBgGen.set(false);
        warmUpCancelled.set(false);
        final long warmReqSeq = requestSeq.get();
        worker.execute(() -> {
            warmingUp.set(true);
            try {
                if (warmUpCancelled.get() || requestSeq.get() != warmReqSeq
                        || pendingRequestSeq.get() > warmReqSeq || isBusy()) {
                    return;
                }
                ColgramAiModelManager.ResolvedModelPaths paths = ColgramAiModelManager.resolveActiveModel(ctx);
                if ((!paths.isReady() || ColgramAiModelManager.needsEmbeddedUpgrade(ctx))
                        && (ColgramAiModelManager.hasEmbeddedAssets(ctx) || ColgramAiModelManager.hasEmbeddedVisionAsset(ctx))) {
                    if (modelLoaded) {
                        ColgramNativeLlama.nativeUnload();
                        modelLoaded = false;
                        loadedWithVision = false;
                        loadedModelKey = "";
                        loadedCtxBudget = 0;
                    }
                    paths = ColgramAiModelManager.ensureEmbeddedReadySync(ctx, null);
                }
                if (warmUpCancelled.get() || requestSeq.get() != warmReqSeq
                        || pendingRequestSeq.get() > warmReqSeq || isBusy() || !paths.isReady()) {
                    return;
                }
                int ctxBudget = resolveEffectiveContext(ctx, queryTotalRamMb(ctx), false);
                int kvBits = ColgramAiConfig.getKvQuantBits(ctx);
                boolean flash = ColgramAiConfig.isFlashAttentionEnabled(ctx);
                int threads = resolveThreads(ctx);
                String baseKey = paths.modelPath + "|" + kvBits + "|" + (flash ? 1 : 0) + "|" + threads;
                if (!modelLoaded || !baseKey.equals(loadedModelKey) || loadedCtxBudget < ctxBudget) {
                    int rc = initNativeModelWithFallback(ctx, paths, "", ctxBudget, threads, kvBits, flash);
                    if (rc != 0) return;
                    modelLoaded = true;
                    loadedWithVision = false;
                    loadedModelKey = baseKey;
                    loadedCtxBudget = ctxBudget;
                    registerCryoListenerIfNeeded();
                }
                if (warmUpCancelled.get() || requestSeq.get() != warmReqSeq
                        || pendingRequestSeq.get() > warmReqSeq || isBusy() || !modelLoaded) {
                    return;
                }
                String baseSys = ColgramAiContextEngine.buildSystemPrompt(
                        ColgramAiContextEngine.AssistantMode.CHAT, false, false, true);
                try {
                    ColgramNativeLlama.nativeWarmUpPrompt(baseSys);
                } catch (Throwable ignored) {}
                if (!warmUpCancelled.get() && requestSeq.get() == warmReqSeq
                        && pendingRequestSeq.get() <= warmReqSeq && !isBusy() && modelLoaded) {
                    scheduleIdleUnload(ctx);
                }
            } catch (Throwable ignored) {
            } finally {
                warmingUp.set(false);
                warmUpQueued.set(false);
                if (pendingUnloadAfterBgGen.compareAndSet(true, false) && modelLoaded && !isBusy()) {
                    unloadModelAsync();
                }
            }
        });
    }

    public String buildStatusSummary(Context ctx) {
        ColgramAiModelManager.ResolvedModelPaths paths = ColgramAiModelManager.resolveActiveModel(ctx);
        long totalMb = queryTotalRamMb(ctx);
        int ctxBudget = resolveEffectiveContext(ctx, totalMb, false);
        int kv = ColgramAiConfig.getKvQuantBits(ctx);
        if (paths.isReady()) {
            String modeLbl = ColgramAiConfig.isThinkingEnabled(ctx) ? "Мышление" : "Турбо";
            return "Koliti Core · " + modeLbl + " · " + (ctxBudget / 1024) + "K (Q" + kv + ")";
        }
        if (ColgramAiModelManager.hasEmbeddedAssets(ctx)) {
            return "Koliti Core · Локально";
        }
        String nativeState = ColgramNativeLlama.isLoaded() ? "ядро готово" : "CPU";
        return "Koliti · " + nativeState;
    }

    public void runRequest(final Context appCtx, final Request req, final ResponseListener listener) {
        if (appCtx == null || req == null || listener == null) return;
        final Context safeCtx = appCtx.getApplicationContext();
        this.appCtxRef = safeCtx;
        warmUpCancelled.set(true);
        // Cancel previous request BEFORE incrementing requestSeq so myReqId is never stamped into cancelledReqId.
        if (busy.get() || warmingUp.get()) {
            if (busy.get()) {
                cancelCurrent();
            } else if (ColgramNativeLlama.isLoaded()) {
                try {
                    ColgramNativeLlama.nativeCancel();
                } catch (Throwable ignored) {}
            }
        }
        final long myReqId = requestSeq.incrementAndGet();
        pendingRequestSeq.set(myReqId);
        if (cancelledReqId.get() < myReqId) {
            cancelled.set(false);
        }
        idleUnloadDeadlineElapsedMs = 0L;
        pendingUnloadAfterBgGen.set(false);
        if (mainHandler != null) mainHandler.removeCallbacks(idleUnloadTask);
        final ActiveGenerationSnapshot initSnap = new ActiveGenerationSnapshot(
                myReqId,
                req.sessionId,
                req.boundDialogId,
                req.sessionTitle,
                req.userQuery,
                "Подготовка…",
                "",
                false,
                true,
                false,
                System.currentTimeMillis(),
                "THINKING");
        synchronized (activeGenLock) {
            activeGeneration.set(initSnap);
        }
        notifyObserversUpdated(initSnap);

        worker.execute(() -> {
            if (requestSeq.get() != myReqId || cancelledReqId.get() == myReqId) {
                if (requestSeq.get() == myReqId) {
                    finalizeActiveSnapshot(myReqId, null);
                    busy.set(false);
                    releaseBgNotification(safeCtx);
                }
                return;
            }
            busy.set(true);
            if (cancelledReqId.get() < myReqId) {
                cancelled.set(false);
            }
            try {
                executeInternal(safeCtx, req, listener, myReqId);
            } catch (Throwable t) {
                if (requestSeq.get() == myReqId) {
                    String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    deliverError(safeCtx, req, listener, myReqId, "Ошибка AI: " + msg);
                }
            } finally {
                if (requestSeq.get() == myReqId) {
                    finalizeActiveSnapshot(myReqId, null);
                    busy.set(false);
                    releaseBgNotification(safeCtx);
                    boolean unloadNow = pendingReloadAfterGen.compareAndSet(true, false);
                    boolean unloadBg = pendingUnloadAfterBgGen.compareAndSet(true, false);
                    if (unloadNow || unloadBg) {
                        unloadModelAsync();
                    } else if (modelLoaded && requestSeq.get() == myReqId) {
                        scheduleIdleUnload(safeCtx);
                    }
                }
            }
        });
    }

    private void executeInternal(Context ctx, Request req, ResponseListener listener, final long reqId) {
        // Resolve local Koliti Core Ultra availability FIRST:
        // When the real neural network is available, EVERY message goes to the LLM (ZERO canned replies!).
        // Deterministic command shortcuts only serve as offline fallback when no native model exists.
        ColgramAiModelManager.ResolvedModelPaths paths = ColgramAiModelManager.resolveActiveModel(ctx);
        boolean upgradeEmbedded = ColgramAiModelManager.needsEmbeddedUpgrade(ctx);
        if ((!paths.isReady() || upgradeEmbedded)
                && (ColgramAiModelManager.hasEmbeddedAssets(ctx) || ColgramAiModelManager.hasEmbeddedVisionAsset(ctx))) {
            if (modelLoaded && upgradeEmbedded) {
                ColgramNativeLlama.nativeUnload();
                modelLoaded = false;
                loadedWithVision = false;
                loadedModelKey = "";
                loadedCtxBudget = 0;
            }
            emitStage(reqId, listener, upgradeEmbedded ? "Обновление ядра Koliti…" : "Подготовка ядра Koliti…");
            paths = ColgramAiModelManager.ensureEmbeddedReadySync(ctx, new ColgramAiModelManager.DownloadListener() {
                @Override
                public void onProgress(String phase, long downloadedBytes, long totalBytes, double speedMbPerSec) {
                    int pct = totalBytes > 0 ? (int) Math.min(100L, (downloadedBytes * 100L) / totalBytes) : 0;
                    emitStage(reqId, listener, phase + " • " + pct + "%");
                }
                @Override
                public void onComplete(boolean success, String message) {}
            });
        }
        final boolean nativeAvailable = ColgramNativeLlama.isLoaded() && paths.isReady();

        if (!nativeAvailable) {
            ColgramAiAgentTools.DirectCommandResult direct =
                    ColgramAiAgentTools.tryExecuteDirectCommand(ctx, req.userQuery, snapshotHistory());
            if (direct.handled) {
                recordTurn(req.userQuery, direct.replyMessage);
                if (!direct.uiAction.isEmpty()) {
                    postFor(reqId, () -> listener.onDirectUiAction(direct.uiAction));
                }
                deliverFinished(ctx, req, listener, reqId, direct.replyMessage, "Koliti • Управление Colgram", false, false);
                return;
            }
        }

        boolean hasExplicitMedia = req.mediaPaths != null && !req.mediaPaths.isEmpty();
        ColgramAiContextEngine.IntentPlan plan = ColgramAiContextEngine.planAutonomousIntent(
                req.userQuery,
                req.mode,
                hasExplicitMedia,
                req.hasActiveChat,
                ColgramAiConfig.isWebSearchEnabled(ctx) || req.forceWebSearch
        );
        postFor(reqId, () -> listener.onPlanResolved(plan));
        emitStage(reqId, listener, nativeAvailable ? "Koliti отвечает…" : plan.intentSummary);

        // Only short-circuit bare ACTION labels if native neural model is absent.
        if (!nativeAvailable && plan.resolvedMode == ColgramAiContextEngine.AssistantMode.ACTION && !plan.inAppAction.isEmpty()) {
            String msg = plan.intentSummary;
            recordTurn(req.userQuery, msg);
            deliverFinished(ctx, req, listener, reqId, msg, "Koliti • Действие", false, false);
            return;
        }

        // 1. Live Web Search & Readable Excerpt Fetch (filtered & passed straight to Koliti)
        List<ColgramAiWebSearch.SearchHit> webHits = new ArrayList<>();
        if ((plan.shouldSearchWeb || req.forceWebSearch) && !cancelled.get()) {
            emitStage(reqId, listener, "Ищу и проверяю данные в сети…");
            webHits = ColgramAiWebSearch.search(req.userQuery, 4, true);
            final List<ColgramAiWebSearch.SearchHit> hitsFinal = webHits;
            if (!hitsFinal.isEmpty()) {
                postFor(reqId, () -> listener.onWebHits(hitsFinal));
            }
        }
        if (cancelled.get() || requestSeq.get() != reqId) {
            deliverError(ctx, req, listener, reqId, "Отменено");
            return;
        }

        // 2. Prepare attached OR auto-grabbed chat media (images, video keyframes, PDF pages, text/code/DOCX)
        List<String> rawMedia = new ArrayList<>();
        if (req.mediaPaths != null) rawMedia.addAll(req.mediaPaths);
        if (rawMedia.isEmpty() && plan.shouldAutoGrabMedia && req.fallbackChatMediaPaths != null) {
            rawMedia.addAll(req.fallbackChatMediaPaths);
        }

        List<String> processedImagePaths = new ArrayList<>();
        StringBuilder docTextSb = new StringBuilder();
        List<String> attachmentErrors = new ArrayList<>();
        boolean hasVideoGrid = false;
        if (!rawMedia.isEmpty()) {
            emitStage(reqId, listener, "Подготавливаю вложения…");
            for (String rawPath : rawMedia) {
                if (cancelled.get() || requestSeq.get() != reqId) {
                    if (requestSeq.get() == reqId) {
                        deliverError(ctx, req, listener, reqId, "Отменено");
                    }
                    return;
                }
                ColgramAiVisionProcessor.PreparedAttachment pa = ColgramAiVisionProcessor.prepareAttachment(ctx, rawPath);
                if (pa == null) continue;
                if (pa.kind == ColgramAiVisionProcessor.AttachmentKind.UNSUPPORTED) {
                    if (!pa.errorMessage.isEmpty()) {
                        attachmentErrors.add(pa.errorMessage);
                    }
                    continue;
                }
                if (pa.hasImages()) {
                    for (java.io.File imgFile : pa.imageFiles) {
                        if (imgFile != null && imgFile.isFile() && processedImagePaths.size() < 6) {
                            processedImagePaths.add(imgFile.getAbsolutePath());
                        }
                    }
                    if (pa.isVideoGrid) hasVideoGrid = true;
                }
                if (pa.hasText() && docTextSb.length() < 6500) {
                    if (docTextSb.length() > 0) docTextSb.append("\n\n");
                    int remain = 6500 - docTextSb.length();
                    String chunk = pa.extractedText.length() > remain
                            ? pa.extractedText.substring(0, remain) + "\n… [обрезано]"
                            : pa.extractedText;
                    docTextSb.append(chunk);
                }
            }
        }
        if (cancelled.get() || requestSeq.get() != reqId) {
            deliverError(ctx, req, listener, reqId, "Отменено");
            return;
        }

        if (!rawMedia.isEmpty() && processedImagePaths.isEmpty() && docTextSb.length() == 0 && !attachmentErrors.isEmpty()) {
            final String errText = String.join("\n", attachmentErrors);
            deliverError(ctx, req, listener, reqId, errText);
            return;
        }

        final boolean bundledVisionAvailable = !paths.isCustom && ColgramAiModelManager.hasEmbeddedVisionAsset(ctx);
        final boolean visionCapable = paths.hasVision() || bundledVisionAvailable;
        if (nativeAvailable && !processedImagePaths.isEmpty() && !visionCapable) {
            if (docTextSb.length() == 0) {
                deliverError(ctx, req, listener, reqId,
                        "Модуль Vision для анализа фото, видео и PDF не установлен. "
                                + "Откройте Koliti Studio и загрузите Vision-модуль для активной модели.");
                return;
            }
            processedImagePaths.clear();
            docTextSb.insert(0, "(Примечание: изображения/PDF пропущены, так как Vision-модуль не установлен в Koliti Studio.)\n\n");
        }
        if (!attachmentErrors.isEmpty() && (docTextSb.length() > 0 || !processedImagePaths.isEmpty())) {
            if (docTextSb.length() > 0) docTextSb.append("\n\n");
            docTextSb.append("(Пропущены вложения: ").append(String.join("; ", attachmentErrors)).append(')');
        }
        String docBlock = docTextSb.toString().trim();

        // 3. Focused BM25 + Recency compression — ONLY inject Telegram chat/channel context when asked or explicitly attached!
        long totalRamMb = queryTotalRamMb(ctx);
        boolean needsVision = !processedImagePaths.isEmpty() && visionCapable;
        if (nativeAvailable && needsVision && !paths.hasVision() && bundledVisionAvailable) {
            emitStage(reqId, listener, "Подготовка Vision-модуля…");
            String lazyVis = ColgramAiModelManager.ensureLazyVisionExtracted(ctx);
            if (!lazyVis.isEmpty()) {
                paths = paths.withMmprojPath(lazyVis);
            } else {
                needsVision = false;
            }
        }
        int ctxBudget = resolveEffectiveContext(ctx, totalRamMb, processedImagePaths.size(), docBlock.length());
        int maxChatChars = Math.min(5200, Math.max(1600, (ctxBudget * 3) / 4));

        boolean includeActiveChat = (plan.shouldUseActiveChatContext || req.forceAttachChatContext)
                && plan.resolvedMode != ColgramAiContextEngine.AssistantMode.PLUGIN;
        List<ColgramAiContextEngine.ChatSnippet> activePicked = includeActiveChat
                ? ColgramAiContextEngine.selectRelevantContext(req.activeChatMessages, req.userQuery, 48, maxChatChars)
                : new ArrayList<>();
        boolean wantCross = plan.shouldIncludeCrossChat && ColgramAiConfig.isCrossChatRagEnabled(ctx);
        List<ColgramAiContextEngine.ChatSnippet> crossPicked = wantCross
                ? ColgramAiContextEngine.selectRelevantContext(req.crossChatMessages, req.userQuery, 14, 1800)
                : new ArrayList<>();

        StringBuilder activeSb = new StringBuilder();
        if (includeActiveChat && !req.activeChatMeta.isEmpty()) {
            activeSb.append(req.activeChatMeta).append('\n');
        }
        String msgsFmt = ColgramAiContextEngine.formatChatContext(activePicked, false);
        if (!msgsFmt.isEmpty()) {
            activeSb.append(msgsFmt);
        }
        String activeBlock = activeSb.toString().trim();
        String crossBlock = ColgramAiContextEngine.formatChatContext(crossPicked, true);

        StringBuilder webSb = new StringBuilder();
        if (ColgramAiAgentTools.looksLikeSettingsStatusQuery(req.userQuery)) {
            webSb.append(ColgramAiAgentTools.buildSettingsStatusReport(ctx)).append('\n');
        }
        String verifiedMath = ColgramAiWebSearch.tryEvalMath(req.userQuery);
        if (verifiedMath != null) {
            webSb.append("Точный математический расчёт: ").append(verifiedMath).append('\n');
        }
        String fetchedWeb = ColgramAiWebSearch.formatHitsForPrompt(webHits, 2400);
        if (!fetchedWeb.isEmpty()) {
            webSb.append(fetchedWeb);
        } else if (plan.shouldSearchWeb && verifiedMath == null
                && !ColgramAiAgentTools.looksLikeSettingsStatusQuery(req.userQuery)) {
            webSb.append("Веб-поиск: свежих подтверждённых данных из сети получить не удалось. "
                    + "Не выдумывай цифры, курсы, погоду или даты — честно скажи, что актуальных данных сейчас нет.\n");
        }
        String webBlock = webSb.toString().trim();
        List<ColgramAiContextEngine.ConversationTurn> history = req.sessionHistory != null
                ? new ArrayList<>(req.sessionHistory)
                : snapshotHistoryForSession(req.sessionId);

        // 4. Run built-in local Koliti Core Ultra GGUF + Vision generation via libcolgram_llama.so
        if (nativeAvailable) {
            executeNativePipeline(
                    ctx, req, listener, reqId, paths, plan,
                    processedImagePaths, hasVideoGrid, needsVision, ctxBudget,
                    activeBlock, crossBlock, webBlock, docBlock, verifiedMath, history);
            return;
        }

        // Only reached if native llama library or embedded weights are completely absent
        String answer = ColgramAiContextEngine.synthesizeSmartAnswer(
                plan, req.userQuery, req.activeChatTitle, activePicked, crossPicked, webHits, !processedImagePaths.isEmpty());
        if (answer.isEmpty() && !docBlock.isEmpty()) {
            answer = "Текстовое содержимое документа извлечено. Для анализа файла установите локальное ядро Koliti Core в Koliti Studio.";
        }
        if (answer.isEmpty()) {
            String reason = !ColgramNativeLlama.isLoaded()
                    ? (" (" + ColgramNativeLlama.getLoadError() + ")")
                    : (!paths.isReady() ? " (модель не распакована — проверьте память устройства)" : "");
            deliverError(ctx, req, listener, reqId, "Локальное ядро Koliti не загружено" + reason + ".");
            return;
        }
        recordTurn(req.sessionId, req.userQuery, answer);
        final String finalAnswer = answer;
        final String finalFooter = plan.intentSummary + (webHits.isEmpty() ? "" : " • Источников: " + webHits.size());
        deliverFinished(ctx, req, listener, reqId, finalAnswer, finalFooter, false, false);
    }

    private static final class NativeRunState {
        String sysPrompt;
        String currentStepPrompt;
        String initialStepPrompt = "";
        String[] imgArr;
        int baseMaxTokens;
        int thinkSoftLimit = -1;
        int thinkHardLimit = -1;
        float baseTemp;
        boolean strictGrounded;
        boolean lowTempGrounded;
        boolean baseNativeThinking;
        boolean showThinking;
        boolean allowTools;
        boolean includeDirectory;
        boolean remoteTargetOverride;
        boolean heavyContextTurn;
        boolean hadVision;
        boolean hadToolActions;
        boolean usedMultiStep;
        boolean usedParrotRetry;
        String sessionId = "";
        String rawFinalAnswerForCache = "";
        ColgramAiAgentTools.NaturalSendIntent naturalSend;
        final List<String> initialHistoryPairs = new ArrayList<>();
        final List<ColgramAiContextEngine.ConversationTurn> initialSourceTurns = new ArrayList<>();
        final List<String> agentLoopHistory = new ArrayList<>();
        final List<String> verifiedConfirmations = new ArrayList<>();
        String finalText = "";
        boolean anyActionExecuted = false;
        boolean messagingActionExecuted = false;
        boolean aborted = false;
    }

    private boolean ensureNativeModelInitialized(
            Context ctx,
            Request req,
            ColgramAiModelManager.ResolvedModelPaths paths,
            int ctxBudget,
            boolean needsVision,
            ResponseListener listener,
            final long reqId
    ) {
        int kvBits = ColgramAiConfig.getKvQuantBits(ctx);
        boolean flash = ColgramAiConfig.isFlashAttentionEnabled(ctx);
        int threads = resolveThreads(ctx);
        String targetBaseKey = paths.modelPath + "|" + kvBits + "|" + (flash ? 1 : 0) + "|" + threads;
        boolean alreadySatisfied = modelLoaded
                && targetBaseKey.equals(loadedModelKey)
                && loadedCtxBudget >= ctxBudget
                && (!needsVision || loadedWithVision);
        if (alreadySatisfied) {
            configureNativeNexus(ctx);
            return true;
        }

        emitStage(reqId, listener, needsVision ? "Подключаю модуль Vision…" : "Запуск Koliti Core…");
        String mmprojArg = (needsVision && paths.hasVision()) ? paths.mmprojPath : "";
        int rc = initNativeModelWithFallback(ctx, paths, mmprojArg, ctxBudget, threads, kvBits, flash);
        if (rc != 0) {
            modelLoaded = false;
            loadedWithVision = false;
            loadedModelKey = "";
            loadedCtxBudget = 0;
            String err = ColgramNativeLlama.nativeGetLastError();
            deliverError(ctx, req, listener, reqId, "Не удалось загрузить Koliti Core: " + err);
            return false;
        }
        modelLoaded = true;
        loadedWithVision = !mmprojArg.isEmpty();
        loadedModelKey = targetBaseKey;
        loadedCtxBudget = ctxBudget;
        registerCryoListenerIfNeeded();
        return true;
    }

    private NativeRunState buildNativeRunState(
            Context ctx,
            Request req,
            ColgramAiContextEngine.IntentPlan plan,
            List<String> processedImagePaths,
            boolean hasVideoGrid,
            String activeBlock,
            String crossBlock,
            String webBlock,
            String docBlock,
            String verifiedMath,
            List<ColgramAiContextEngine.ConversationTurn> history
    ) {
        NativeRunState st = new NativeRunState();
        boolean hasChatCtx = !activeBlock.isEmpty() || !crossBlock.isEmpty();
        boolean hasWebCtx = !webBlock.isEmpty();
        boolean hasDocCtx = docBlock != null && !docBlock.isEmpty();

        st.naturalSend = ColgramAiAgentTools.parseNaturalMessagingIntent(
                req.userQuery, lastReferencedChatTarget, req.dialogDirectory);
        if (st.naturalSend.matched && !st.naturalSend.target.isEmpty()) {
            lastReferencedChatTarget = st.naturalSend.target;
        } else {
            ColgramAiAgentTools.DirectCommandResult namedCmd = ColgramAiAgentTools.parseCrossChatDraftCommand(req.userQuery);
            if (namedCmd.handled && namedCmd.uiAction.contains(":") && namedCmd.uiAction.contains("|")) {
                int colonIdx = namedCmd.uiAction.indexOf(':');
                int pipeIdx = namedCmd.uiAction.indexOf('|');
                String t = namedCmd.uiAction.substring(colonIdx + 1, pipeIdx).trim();
                if (!t.isEmpty()) {
                    String resolved = ColgramAiAgentTools.resolveBestTargetFromDirectory(t, req.dialogDirectory);
                    String finalTarget = resolved.isEmpty() ? t : resolved;
                    lastReferencedChatTarget = finalTarget;
                    boolean sendNow = namedCmd.uiAction.startsWith("SEND_TO_CHAT:");
                    String payload = namedCmd.uiAction.substring(pipeIdx + 1).trim();
                    st.naturalSend = new ColgramAiAgentTools.NaturalSendIntent(true, finalTarget, sendNow, false, payload);
                }
            }
        }

        st.remoteTargetOverride = st.naturalSend.matched && !st.naturalSend.target.isEmpty();
        boolean effectiveLocalDraft = plan.shouldDraftIntoInput && !st.remoteTargetOverride;

        st.includeDirectory = !req.dialogDirectory.isEmpty()
                && (st.remoteTargetOverride
                || ColgramAiAgentTools.queryNeedsDialogDirectory(req.userQuery, lastReferencedChatTarget));
        String dirForPrompt = st.includeDirectory ? req.dialogDirectory : "";

        boolean isSongAsk = !st.remoteTargetOverride && !effectiveLocalDraft
                && ColgramKolitiVoice.isSingSongRequest(req.userQuery);
        // Unified concise system prompt ALWAYS includes the compact tool guide for 100% KV+SSM prefix reuse across turns.
        boolean standardChatMode = plan.resolvedMode != ColgramAiContextEngine.AssistantMode.PLUGIN;
        st.allowTools = standardChatMode;
        st.hadVision = !processedImagePaths.isEmpty();
        st.sessionId = req.sessionId != null ? req.sessionId : "";
        st.sysPrompt = ColgramAiContextEngine.buildSystemPrompt(plan.resolvedMode, hasChatCtx, hasWebCtx, standardChatMode);
        String memoryBlock = "";
        if (ColgramAiConfig.isLongTermMemoryEnabled(ctx)) {
            ColgramAiMemoryStore.captureExplicitCue(ctx, req.userQuery);
            memoryBlock = ColgramAiMemoryStore.retrieveRelevantFacts(ctx, req.userQuery, 8, 640);
        }
        String effectiveQuery = req.userQuery;
        if (st.remoteTargetOverride) {
            String toolVerb = st.naturalSend.sendNow ? "SEND_TO_CHAT" : "DRAFT_TO_CHAT";
            String hint = "\n(Задача: реально " + (st.naturalSend.sendNow ? "отправить сообщение" : "подготовить черновик")
                    + " в чат «" + st.naturalSend.target + "». В Telegram сообщения доставляются даже офлайн — не отказывайся."
                    + " Напиши живой естественный текст для собеседника и ОБЯЗАТЕЛЬНО добавь в конце вызов: "
                    + "<tool_call><function=" + toolVerb + "><parameter=target>" + st.naturalSend.target
                    + "</parameter><parameter=text>текст_сообщения</parameter></function></tool_call>.)";
            effectiveQuery = req.userQuery + hint;
        } else if (effectiveLocalDraft) {
            effectiveQuery = req.userQuery + "\n(Выведи ТОЛЬКО готовый текст для отправки в чат, без пояснений.)";
        } else if (isSongAsk) {
            effectiveQuery = req.userQuery
                    + "\n(Пользователь просит спеть. Реши сам по настроению и контексту: "
                    + "либо спой свою фирменную аудио-песню — напиши короткую живую реплику и добавь в самом конце <tool_call><function=SING_SONG></function></tool_call>; "
                    + "либо просто сочини короткий весёлый куплет текстом без тега; "
                    + "либо шутливо откажись / спроси в каком стиле спеть. Без шаблонов!)";
        }

        st.currentStepPrompt = ColgramAiContextEngine.buildUserPrompt(
                effectiveQuery, req.activeChatTitle, activeBlock, crossBlock, webBlock,
                dirForPrompt, docBlock, memoryBlock, processedImagePaths.size(), hasVideoGrid, null);
        st.initialStepPrompt = st.currentStepPrompt;
        st.heavyContextTurn = hasChatCtx || hasWebCtx || hasDocCtx || st.initialStepPrompt.length() > 600;

        List<ColgramAiContextEngine.ConversationTurn> nativeReuse = null;
        List<ColgramAiContextEngine.ConversationTurn> nativeReuseSrc = null;
        synchronized (this) {
            if (!st.sessionId.isEmpty() && !st.sessionId.equals(activeNativeSessionId)) {
                nativeRenderedTurns.clear();
                nativeSourceTurns.clear();
                activeNativeSysPrompt = "";
                activeNativeSessionId = st.sessionId;
            }
            if (plan.resolvedMode != ColgramAiContextEngine.AssistantMode.PLUGIN
                    && !st.sessionId.isEmpty()
                    && st.sessionId.equals(activeNativeSessionId)
                    && !nativeRenderedTurns.isEmpty()
                    && nativeRenderedTurns.size() == nativeSourceTurns.size()
                    && historyMatchesPrefix(nativeSourceTurns, history)
                    && st.sysPrompt.equals(activeNativeSysPrompt)) {
                nativeReuse = new ArrayList<>(nativeRenderedTurns);
                nativeReuseSrc = new ArrayList<>(nativeSourceTurns);
            }
        }
        if (nativeReuse != null) {
            for (ColgramAiContextEngine.ConversationTurn t : nativeReuse) {
                String u = processedImagePaths.isEmpty() ? t.userQuery : ColgramAiContextEngine.sanitizeMediaMarker(t.userQuery);
                String a = processedImagePaths.isEmpty() ? t.assistantReply : ColgramAiContextEngine.sanitizeMediaMarker(t.assistantReply);
                st.agentLoopHistory.add(u);
                st.agentLoopHistory.add(a);
                st.initialHistoryPairs.add(u);
                st.initialHistoryPairs.add(a);
            }
            st.initialSourceTurns.addAll(nativeReuseSrc);
        } else {
            String[] baseHistoryPairs = plan.resolvedMode == ColgramAiContextEngine.AssistantMode.PLUGIN
                    ? null
                    : ColgramAiContextEngine.buildCleanHistoryPairs(history, req.userQuery);
            if (baseHistoryPairs == null && !history.isEmpty()) {
                try {
                    ColgramNativeLlama.nativeClearMemory();
                } catch (Throwable ignored) {}
            }
            if (baseHistoryPairs != null) {
                int pairsCount = baseHistoryPairs.length / 2;
                int srcStart = Math.max(0, history.size() - pairsCount);
                for (int i = 0; i + 1 < baseHistoryPairs.length; i += 2) {
                    String u = processedImagePaths.isEmpty()
                            ? baseHistoryPairs[i]
                            : ColgramAiContextEngine.sanitizeMediaMarker(baseHistoryPairs[i]);
                    String a = processedImagePaths.isEmpty()
                            ? baseHistoryPairs[i + 1]
                            : ColgramAiContextEngine.sanitizeMediaMarker(baseHistoryPairs[i + 1]);
                    st.agentLoopHistory.add(u);
                    st.agentLoopHistory.add(a);
                    st.initialHistoryPairs.add(u);
                    st.initialHistoryPairs.add(a);
                }
                for (int i = srcStart; i < history.size() && st.initialSourceTurns.size() < pairsCount; i++) {
                    st.initialSourceTurns.add(history.get(i));
                }
            }
        }

        st.showThinking = ColgramAiConfig.isThinkingEnabled(ctx);
        boolean adaptiveThink = !isSongAsk
                && ColgramAiContextEngine.shouldUseAdaptiveThinking(
                        req.userQuery, plan, !processedImagePaths.isEmpty());
        st.baseNativeThinking = !effectiveLocalDraft
                && !st.remoteTargetOverride
                && processedImagePaths.isEmpty()
                && (st.showThinking || adaptiveThink);
        st.imgArr = processedImagePaths.isEmpty() ? null : processedImagePaths.toArray(new String[0]);

        int reasoningTier = ColgramAiContextEngine.classifyReasoningTier(req.userQuery);
        int thinkingBudget = reasoningTier <= 1 ? 960 : 1280;
        if (st.baseNativeThinking) {
            st.thinkSoftLimit = reasoningTier <= 1 ? 110 : 160;
            st.thinkHardLimit = reasoningTier <= 1 ? 190 : 260;
        }
        int fastBudget = isSongAsk ? 384
                : ((!processedImagePaths.isEmpty() || hasDocCtx) ? 768
                : (reasoningTier == 0 ? 384 : (reasoningTier == 1 ? 640 : 1024)));
        st.baseMaxTokens = effectiveLocalDraft ? 256
                : (st.remoteTargetOverride ? 384
                : (st.baseNativeThinking ? thinkingBudget
                : (plan.resolvedMode == ColgramAiContextEngine.AssistantMode.PLUGIN ? 1280 : fastBudget)));
        st.baseTemp = ColgramAiConfig.getTemperature(ctx);
        boolean isDateTimeQuery = ColgramAiContextEngine.isTemporalQuery(req.userQuery);
        st.lowTempGrounded = isDateTimeQuery;
        st.strictGrounded = hasChatCtx || hasWebCtx || hasDocCtx || st.includeDirectory || st.remoteTargetOverride
                || isDateTimeQuery
                || plan.resolvedMode == ColgramAiContextEngine.AssistantMode.PLUGIN
                || effectiveLocalDraft || verifiedMath != null;
        return st;
    }

    private boolean executeSingleAgentStep(
            Context ctx,
            Request req,
            ResponseListener listener,
            final long reqId,
            ColgramAiContextEngine.IntentPlan plan,
            List<ColgramAiContextEngine.ConversationTurn> history,
            NativeRunState st,
            int step
    ) {
        if (step > 0) {
            st.usedMultiStep = true;
        }
        boolean useThinkingThisStep = (step == 0) && st.baseNativeThinking;
        String[] stepHistory = st.agentLoopHistory.isEmpty() ? null : st.agentLoopHistory.toArray(new String[0]);
        String[] stepImgs = (step == 0) ? st.imgArr : null;
        int stepMaxTokens = (step == 0) ? st.baseMaxTokens : 640;

        float temp;
        float topP;
        float presencePenalty;
        float dryMultiplier;
        int repPen100;
        float clampedUserTemp = Math.max(0.15f, Math.min(1.10f, st.baseTemp));
        if (useThinkingThisStep) {
            temp = st.strictGrounded ? Math.min(clampedUserTemp, 0.50f) : clampedUserTemp;
            topP = 0.92f;
            presencePenalty = 0.25f;
            dryMultiplier = 0.25f;
            repPen100 = 102;
        } else if (st.strictGrounded || step > 0) {
            temp = Math.min(clampedUserTemp, 0.45f);
            topP = 0.88f;
            presencePenalty = 0.30f;
            dryMultiplier = 0.25f;
            repPen100 = 103;
        } else {
            temp = clampedUserTemp;
            topP = 0.90f;
            presencePenalty = 0.35f;
            dryMultiplier = 0.25f;
            repPen100 = 103;
        }
        if (st.lowTempGrounded) {
            temp = Math.min(temp, 0.25f);
        }
        int softLim = useThinkingThisStep ? st.thinkSoftLimit : -1;
        int hardLim = useThinkingThisStep ? st.thinkHardLimit : -1;

        final boolean[] streamedVisibleThisStep = {false};
        String effectiveStepRaw = runNativeGenerationStep(
                reqId, st.sessionId, st.sysPrompt, stepHistory, st.currentStepPrompt, stepImgs,
                stepMaxTokens, softLim, hardLim, temp, topP, repPen100, presencePenalty, dryMultiplier,
                useThinkingThisStep, st.showThinking,
                listener, streamedVisibleThisStep);
        boolean effectiveUsedThinking = useThinkingThisStep;
        if (cancelled.get() || requestSeq.get() != reqId) {
            if (requestSeq.get() == reqId) {
                String partialClean = effectiveStepRaw == null ? ""
                        : ColgramAiAgentTools.stripToolTags(
                                ColgramAiContextEngine.stripThinkingTags(effectiveStepRaw, st.showThinking, useThinkingThisStep));
                synchronized (this) {
                    nativeRenderedTurns.clear();
                    nativeSourceTurns.clear();
                    activeNativeSysPrompt = "";
                }
                if (!partialClean.isEmpty()) {
                    recordTurn(req.sessionId, req.userQuery, partialClean);
                    deliverFinished(ctx, req, listener, reqId, partialClean, "Koliti • Остановлено", true, true);
                } else {
                    deliverError(ctx, req, listener, reqId, "Генерация остановлена");
                }
            }
            st.aborted = true;
            return false;
        }
        if (effectiveStepRaw == null) {
            String err = ColgramNativeLlama.nativeGetLastError();
            synchronized (this) {
                nativeRenderedTurns.clear();
                nativeSourceTurns.clear();
                activeNativeSysPrompt = "";
            }
            deliverError(ctx, req, listener, reqId, "Ошибка генерации: " + err);
            st.aborted = true;
            return false;
        }

        String stepText = ColgramAiContextEngine.stripThinkingTags(effectiveStepRaw, st.showThinking, useThinkingThisStep);
        if (step == 0 && stepText.isEmpty() && useThinkingThisStep && !cancelled.get()) {
            float retryTemp = st.strictGrounded ? Math.min(clampedUserTemp, 0.45f) : Math.min(clampedUserTemp, 0.55f);
            if (st.lowTempGrounded) retryTemp = Math.min(retryTemp, 0.25f);
            String retryRaw = runNativeGenerationStep(
                    reqId, st.sessionId, st.sysPrompt, stepHistory, st.currentStepPrompt, stepImgs,
                    640, -1, -1, retryTemp,
                    st.strictGrounded ? 0.88f : 0.90f, 103,
                    st.strictGrounded ? 0.30f : 0.35f, 0.25f,
                    false, st.showThinking, listener, streamedVisibleThisStep);
            if (!cancelled.get() && retryRaw != null) {
                effectiveStepRaw = retryRaw;
                effectiveUsedThinking = false;
                stepText = ColgramAiContextEngine.stripThinkingTags(retryRaw, st.showThinking, false);
            }
        }
        if (step == 0 && !cancelled.get() && ColgramAiContextEngine.isParrotRepeatOfHistory(stepText, req.userQuery, history)) {
            st.usedParrotRetry = true;
            try {
                ColgramNativeLlama.nativeClearMemory();
            } catch (Throwable ignored) {}
            String retryRaw = runNativeGenerationStep(
                    reqId, st.sessionId, st.sysPrompt, null, st.currentStepPrompt, stepImgs,
                    640, -1, -1, Math.max(0.65f, Math.min(1.05f, clampedUserTemp + 0.08f)),
                    0.90f, 104, 0.65f, 0.45f, false, st.showThinking, listener, streamedVisibleThisStep);
            if (!cancelled.get() && retryRaw != null) {
                String retried = ColgramAiContextEngine.stripThinkingTags(retryRaw, st.showThinking, false);
                if (!retried.isEmpty()) {
                    effectiveStepRaw = retryRaw;
                    effectiveUsedThinking = false;
                    stepText = retried;
                }
            }
        }

        if (stepText.isEmpty()) {
            if (step == 0) {
                synchronized (this) {
                    nativeRenderedTurns.clear();
                    nativeSourceTurns.clear();
                    activeNativeSysPrompt = "";
                }
                deliverError(ctx, req, listener, reqId, "Модель вернула пустой ответ — попробуй переформулировать запрос.");
                st.aborted = true;
            }
            return false;
        }

        List<String> toolActions = st.allowTools
                ? ColgramAiAgentTools.extractToolActions(stepText)
                : java.util.Collections.emptyList();
        if (!toolActions.isEmpty()) {
            st.hadToolActions = true;
        }
        String visibleProse = ColgramAiAgentTools.stripToolTags(stepText);

        if (toolActions.isEmpty() && st.remoteTargetOverride
                && ColgramAiAgentTools.looksLikeOfflineOrCannotSendRefusal(visibleProse)
                && step < MAX_AGENT_STEPS - 1) {
            emitStage(reqId, listener, "Уточняю отправку в «" + st.naturalSend.target + "»…");
            st.usedMultiStep = true;
            st.agentLoopHistory.add(st.currentStepPrompt);
            st.agentLoopHistory.add(stepText);
            st.currentStepPrompt = "В Telegram сообщения доставляются собеседнику даже если он не в сети. "
                    + "Не отказывайся и не объясняй статус онлайн. Напиши короткое естественное сообщение для «"
                    + st.naturalSend.target + "» по просьбе пользователя («" + req.userQuery + "») и ОБЯЗАТЕЛЬНО "
                    + "добавь в конце вызов: <tool_call><function="
                    + (st.naturalSend.sendNow ? "SEND_TO_CHAT" : "DRAFT_TO_CHAT")
                    + "><parameter=target>" + st.naturalSend.target
                    + "</parameter><parameter=text>текст</parameter></function></tool_call>.";
            return true;
        }

        if (!toolActions.isEmpty()) {
            StringBuilder observationsForNextTurn = new StringBuilder();
            boolean needsNextLlmTurn = false;
            for (String ta : toolActions) {
                if (cancelled.get()) break;
                if (ColgramAiAgentTools.isQueryToolAction(ta)) {
                    ToolResult qRes = executeQueryOrActionTool(ctx, req, ta, listener, reqId);
                    if (qRes != null && !qRes.observation.isEmpty()) {
                        if (observationsForNextTurn.length() > 0) observationsForNextTurn.append('\n');
                        observationsForNextTurn.append("[").append(ta).append("]\n").append(qRes.observation);
                        if (!qRes.resolvedTarget.isEmpty()) {
                            lastReferencedChatTarget = qRes.resolvedTarget;
                        }
                        needsNextLlmTurn = true;
                    }
                } else {
                    ToolResult aRes = executeQueryOrActionTool(ctx, req, ta, listener, reqId);
                    if (aRes != null) {
                        if (aRes.ok) {
                            st.anyActionExecuted = true;
                            if (ta.startsWith("SEND_TO_CHAT:") || ta.startsWith("DRAFT_TO_CHAT:") || ta.startsWith("OPEN_CHAT:")) {
                                st.messagingActionExecuted = true;
                            }
                            if (!aRes.resolvedTarget.isEmpty()) {
                                lastReferencedChatTarget = aRes.resolvedTarget;
                            }
                            if (!aRes.observation.isEmpty()) {
                                st.verifiedConfirmations.add(aRes.observation);
                            }
                            final ToolResult delivered = aRes;
                            postFor(reqId, () -> listener.onToolResult(delivered));
                        } else if (step < MAX_AGENT_STEPS - 1 && !aRes.observation.isEmpty()) {
                            if (observationsForNextTurn.length() > 0) observationsForNextTurn.append('\n');
                            observationsForNextTurn.append("[Ошибка ").append(ta).append("]: ").append(aRes.observation);
                            needsNextLlmTurn = true;
                        } else if (!aRes.observation.isEmpty()) {
                            st.verifiedConfirmations.add("⚠ " + aRes.observation);
                        }
                    }
                }
            }

            if (needsNextLlmTurn && step < MAX_AGENT_STEPS - 1) {
                st.usedMultiStep = true;
                st.agentLoopHistory.add(st.currentStepPrompt);
                st.agentLoopHistory.add(stepText);
                st.currentStepPrompt = "<tool_response>\n" + observationsForNextTurn + "\n</tool_response>\n\n"
                        + "Используй эти реальные данные, чтобы дать точный финальный ответ пользователю"
                        + " (или вызови следующий инструмент, если задача ещё не завершена).";
                emitStage(reqId, listener, "Koliti анализирует данные…");
                return true;
            }
        }

        st.rawFinalAnswerForCache = ColgramAiContextEngine.stripThinkingTags(effectiveStepRaw, false, effectiveUsedThinking);
        st.finalText = visibleProse;
        return false;
    }

    private void executeNativePipeline(
            Context ctx,
            Request req,
            ResponseListener listener,
            final long reqId,
            ColgramAiModelManager.ResolvedModelPaths paths,
            ColgramAiContextEngine.IntentPlan plan,
            List<String> processedImagePaths,
            boolean hasVideoGrid,
            boolean needsVision,
            int ctxBudget,
            String activeBlock,
            String crossBlock,
            String webBlock,
            String docBlock,
            String verifiedMath,
            List<ColgramAiContextEngine.ConversationTurn> history
    ) {
        if (!ensureNativeModelInitialized(ctx, req, paths, ctxBudget, needsVision, listener, reqId)) {
            return;
        }
        emitStage(reqId, listener, "Koliti отвечает…");
        NativeRunState st = buildNativeRunState(
                ctx, req, plan, processedImagePaths, hasVideoGrid,
                activeBlock, crossBlock, webBlock, docBlock, verifiedMath, history);

        for (int step = 0; step < MAX_AGENT_STEPS && !cancelled.get(); step++) {
            boolean keepGoing = executeSingleAgentStep(ctx, req, listener, reqId, plan, history, st, step);
            if (st.aborted) return;
            if (!keepGoing) break;
        }

        if ((!st.anyActionExecuted || (st.remoteTargetOverride && !st.messagingActionExecuted)) && !cancelled.get()) {
            boolean onlyMessaging = st.anyActionExecuted && st.remoteTargetOverride && !st.messagingActionExecuted;
            boolean ranFallback = runFallbackActionSafetyNet(
                    ctx, req, listener, reqId, plan, st.naturalSend, st.remoteTargetOverride,
                    st.finalText, history, st.verifiedConfirmations, onlyMessaging);
            if (ranFallback) {
                st.anyActionExecuted = true;
                if (st.remoteTargetOverride) st.messagingActionExecuted = true;
            }
        }

        String finalText = st.finalText;
        if (!st.verifiedConfirmations.isEmpty()) {
            StringBuilder confSb = new StringBuilder();
            for (String c : st.verifiedConfirmations) {
                if (confSb.length() > 0) confSb.append('\n');
                confSb.append(c.startsWith("⚠") ? c : ("✓ " + c));
            }
            String confBlock = confSb.toString();
            if (finalText.isEmpty() || st.remoteTargetOverride) {
                finalText = confBlock;
            } else if (!finalText.contains(st.verifiedConfirmations.get(0))) {
                finalText = finalText + "\n\n" + confBlock;
            }
        } else if (finalText.isEmpty()) {
            finalText = "Готово.";
        }

        if (plan.resolvedMode == ColgramAiContextEngine.AssistantMode.PLUGIN) {
            ColgramAiAgentTools.InstalledPluginResult installed =
                    ColgramAiAgentTools.extractAndInstallPlugin(finalText, true);
            if (installed.installed) {
                postFor(reqId, () -> listener.onPluginInstalled(installed));
            }
        }
        recordTurn(req.sessionId, req.userQuery, finalText);
        synchronized (this) {
            if (!st.usedMultiStep
                    && !st.hadVision
                    && !st.hadToolActions
                    && !st.heavyContextTurn
                    && plan.resolvedMode != ColgramAiContextEngine.AssistantMode.PLUGIN
                    && !st.sessionId.isEmpty()
                    && !st.rawFinalAnswerForCache.isEmpty()) {
                nativeRenderedTurns.clear();
                nativeSourceTurns.clear();
                if (!st.usedParrotRetry) {
                    for (int i = 0; i + 1 < st.initialHistoryPairs.size(); i += 2) {
                        nativeRenderedTurns.add(new ColgramAiContextEngine.ConversationTurn(
                                st.initialHistoryPairs.get(i),
                                st.initialHistoryPairs.get(i + 1)));
                    }
                    nativeSourceTurns.addAll(st.initialSourceTurns);
                }
                nativeRenderedTurns.add(new ColgramAiContextEngine.ConversationTurn(
                        st.initialStepPrompt,
                        st.rawFinalAnswerForCache));
                nativeSourceTurns.add(new ColgramAiContextEngine.ConversationTurn(
                        req.userQuery,
                        finalText));
                while (nativeRenderedTurns.size() > MAX_MEMORY_TURNS) {
                    nativeRenderedTurns.remove(0);
                    if (!nativeSourceTurns.isEmpty()) nativeSourceTurns.remove(0);
                }
                activeNativeSessionId = st.sessionId;
                activeNativeSysPrompt = st.sysPrompt;
            } else {
                nativeRenderedTurns.clear();
                nativeSourceTurns.clear();
                activeNativeSysPrompt = "";
            }
        }
        String timings = ColgramNativeLlama.nativeGetLastTimings();
        String footer = paths.displayName + (timings.isEmpty() ? "" : " • " + timings);
        final String outFinal = finalText;
        deliverFinished(ctx, req, listener, reqId, outFinal, footer, true, false);
    }

    private boolean runFallbackActionSafetyNet(
            Context ctx,
            Request req,
            ResponseListener listener,
            final long reqId,
            ColgramAiContextEngine.IntentPlan plan,
            ColgramAiAgentTools.NaturalSendIntent naturalSend,
            boolean remoteTargetOverride,
            String finalText,
            List<ColgramAiContextEngine.ConversationTurn> history,
            List<String> verifiedConfirmations,
            boolean onlyMessagingFallback
    ) {
        String fallbackAction = "";
        if (remoteTargetOverride) {
            String msgBody = !naturalSend.literalPayload.isEmpty()
                    ? naturalSend.literalPayload
                    : ColgramAiAgentTools.extractNaturalMessageFromReply(finalText);
            if (msgBody.isEmpty() || ColgramAiAgentTools.looksLikeOfflineOrCannotSendRefusal(msgBody)) {
                if (naturalSend.pronounFollowUp && !history.isEmpty()) {
                    for (int i = history.size() - 1; i >= 0; i--) {
                        String prev = ColgramAiAgentTools.extractNaturalMessageFromReply(history.get(i).assistantReply);
                        if (!prev.isEmpty() && !ColgramAiAgentTools.looksLikeOfflineOrCannotSendRefusal(prev) && prev.length() <= 300) {
                            msgBody = prev;
                            break;
                        }
                    }
                }
            }
            if (!msgBody.isEmpty() && !ColgramAiAgentTools.looksLikeOfflineOrCannotSendRefusal(msgBody)) {
                fallbackAction = (naturalSend.sendNow ? "SEND_TO_CHAT:" : "DRAFT_TO_CHAT:")
                        + naturalSend.target + "|" + msgBody;
            }
        }
        if (!onlyMessagingFallback && fallbackAction.isEmpty()) {
            fallbackAction = ColgramAiAgentTools.resolveGenerativeCrossChatAction(req.userQuery, finalText);
        }
        if (!onlyMessagingFallback && fallbackAction.isEmpty()) {
            ColgramAiAgentTools.DirectCommandResult implicit =
                    ColgramAiAgentTools.tryExecuteDirectCommand(ctx, req.userQuery, history);
            if (implicit.handled && !implicit.uiAction.isEmpty()) {
                fallbackAction = implicit.uiAction;
            } else if (!plan.inAppAction.isEmpty()) {
                fallbackAction = plan.inAppAction;
            }
        }
        if (!fallbackAction.isEmpty()) {
            ToolResult fRes = executeQueryOrActionTool(ctx, req, fallbackAction, listener, reqId);
            if (fRes != null) {
                if (fRes.ok) {
                    if (!fRes.resolvedTarget.isEmpty()) {
                        lastReferencedChatTarget = fRes.resolvedTarget;
                    }
                    if (!fRes.observation.isEmpty()) {
                        verifiedConfirmations.add(fRes.observation);
                    }
                    final ToolResult delivered = fRes;
                    postFor(reqId, () -> listener.onToolResult(delivered));
                    return true;
                } else if (!fRes.observation.isEmpty()) {
                    verifiedConfirmations.add("⚠ " + fRes.observation);
                }
            }
        }
        return false;
    }

    private static final class StreamDelta {
        final String text;
        final boolean thinking;

        StreamDelta(String text, boolean thinking) {
            this.text = text;
            this.thinking = thinking;
        }
    }

    private String runNativeGenerationStep(
            final long reqId,
            String sessionId,
            String sysPrompt,
            String[] historyPairs,
            String userPrompt,
            String[] imgArr,
            int maxTokens,
            int thinkSoftLimit,
            int thinkHardLimit,
            float temp,
            float topP,
            int repPen100,
            float presencePenalty,
            float dryMultiplier,
            boolean useNativeThinking,
            boolean showThinking,
            ResponseListener listener,
            final boolean[] streamedVisibleFlag
    ) {
        final StringBuilder rawAccum = new StringBuilder();
        final long[] lastEmit = {0L};
        final boolean[] announcedThinking = {false};
        final boolean[] announcedAnswering = {false};
        final int[] scanState = {0, -1, 0, 0}; // [lastScanLen, thinkClosedEnd, sawOpenThink, sawAngleAfterClose]
        final int[] toolState = {0, 0}; // [lastToolScanLen, sawToolMarker]
        final AtomicReference<StreamDelta> pendingDelta = new AtomicReference<>();
        final AtomicBoolean drainScheduled = new AtomicBoolean(false);
        final Runnable drainUiTask = () -> {
            drainScheduled.set(false);
            if (cancelled.get() || requestSeq.get() != reqId) return;
            StreamDelta snap = pendingDelta.getAndSet(null);
            if (snap != null) {
                ActiveGenerationSnapshot updated = updateActiveSnapshotText(reqId, snap.text, snap.thinking);
                try {
                    listener.onTokenDelta(snap.text, snap.thinking);
                } catch (Throwable ignored) {}
                if (updated != null) {
                    notifyObserversUpdatedNow(updated);
                    engageBgNotification(appCtxRef, updated, false);
                }
            }
        };

        float minP = useNativeThinking ? 0.02f : 0.04f;
        int genRc = ColgramNativeLlama.nativeGenerateEx(
                sessionId,
                sysPrompt,
                historyPairs,
                userPrompt,
                imgArr,
                maxTokens,
                thinkSoftLimit,
                thinkHardLimit,
                temp,
                topP,
                minP,
                20,
                repPen100,
                presencePenalty,
                dryMultiplier,
                useNativeThinking,
                piece -> {
                    if (cancelled.get() || requestSeq.get() != reqId) return false;
                    rawAccum.append(piece);
                    long now = System.currentTimeMillis();
                    // Emit token #1 immediately (0ms wait) and coalesce subsequent UI ticks at ~24ms
                    // so streaming feels instant while mainHandler never backs up!
                    if (lastEmit[0] == 0L || now - lastEmit[0] >= 24L) {
                        lastEmit[0] = now;
                        int rawLen = rawAccum.length();
                        int scanFrom = Math.max(0, scanState[0] - 8);
                        if (scanState[2] == 0 && rawAccum.indexOf("<think>", scanFrom) >= 0) {
                            scanState[2] = 1;
                        }
                        int prevClosedEnd = scanState[1];
                        int closePos = rawAccum.indexOf("</think>", scanFrom);
                        while (closePos >= 0) {
                            int closeEnd = closePos + 8;
                            if (closeEnd > scanState[1]) {
                                scanState[1] = closeEnd;
                            }
                            closePos = rawAccum.indexOf("</think>", closeEnd);
                        }
                        if (scanState[1] != prevClosedEnd) {
                            scanState[3] = rawAccum.indexOf("<", scanState[1]) >= 0 ? 1 : 0;
                        } else if (scanState[3] == 0 && rawAccum.indexOf("<", scanFrom) >= 0) {
                            scanState[3] = 1;
                        }
                        scanState[0] = rawLen;

                        boolean thinkingNow = (useNativeThinking || scanState[2] != 0) && scanState[1] < 0;
                        if (thinkingNow) {
                            int rawTailFrom = Math.max(0, rawLen - 256);
                            if (hasDegenerateRepetitionLoop(rawAccum.substring(rawTailFrom))) {
                                return false;
                            }
                        }
                        if (thinkingNow && !showThinking) {
                            if (!announcedThinking[0]) {
                                announcedThinking[0] = true;
                                emitStage(reqId, listener, "Размышляю…");
                            }
                            return true;
                        }
                        if (!thinkingNow && announcedThinking[0] && !announcedAnswering[0]) {
                            announcedAnswering[0] = true;
                            emitStage(reqId, listener, "Koliti отвечает…");
                        }

                        String baseVisible;
                        boolean startsWithThink = useNativeThinking;
                        if (!startsWithThink && scanState[1] >= 0 && rawLen >= 7) {
                            int firstNonWs = 0;
                            while (firstNonWs < rawLen && firstNonWs < 16 && rawAccum.charAt(firstNonWs) <= ' ') {
                                firstNonWs++;
                            }
                            startsWithThink = (firstNonWs + 7 <= rawLen)
                                    && "<think>".equals(rawAccum.substring(firstNonWs, firstNonWs + 7));
                        }
                        if (!showThinking && !thinkingNow && scanState[3] == 0 && (scanState[1] < 0 || startsWithThink)) {
                            int ansStart = scanState[1] >= 0 ? scanState[1] : 0;
                            baseVisible = rawAccum.substring(ansStart).trim();
                        } else if (!showThinking && !thinkingNow && scanState[1] >= 0 && startsWithThink) {
                            baseVisible = ColgramAiContextEngine.stripThinkingTags(
                                    rawAccum.substring(scanState[1]), false, false);
                        } else {
                            baseVisible = ColgramAiContextEngine.stripThinkingTags(
                                    rawAccum.toString(), showThinking, useNativeThinking);
                        }

                        if (scanState[1] != prevClosedEnd || baseVisible.length() < toolState[0]) {
                            toolState[0] = 0;
                            toolState[1] = 0;
                        }
                        int toolScanFrom = Math.max(0, toolState[0] - 12);
                        int safeFrom = Math.min(toolScanFrom, baseVisible.length());
                        if (toolState[1] == 0
                                && (baseVisible.indexOf("[[", safeFrom) >= 0
                                || baseVisible.indexOf("<tool_call", safeFrom) >= 0)) {
                            toolState[1] = 1;
                        }
                        toolState[0] = baseVisible.length();

                        String visible;
                        if (toolState[1] != 0) {
                            visible = ColgramAiAgentTools.stripStreamingToolTail(baseVisible);
                        } else if (baseVisible.length() > 256) {
                            int tailIdx = baseVisible.length() - 256;
                            int open = baseVisible.lastIndexOf("[[");
                            int xmlOpen = baseVisible.lastIndexOf("<tool_call");
                            if (open >= tailIdx && open >= baseVisible.length() - 24 && baseVisible.indexOf("]]", open) < 0) {
                                visible = baseVisible.substring(0, open).trim();
                            } else if (xmlOpen >= tailIdx && xmlOpen >= baseVisible.length() - 64 && baseVisible.indexOf("</tool_call>", xmlOpen) < 0) {
                                visible = baseVisible.substring(0, xmlOpen).trim();
                            } else {
                                visible = baseVisible;
                            }
                        } else {
                            visible = baseVisible;
                        }

                        if (!visible.isEmpty()) {
                            // Live loop circuit-breaker: scan only the trailing 256-char window (O(1) per tick).
                            if (!thinkingNow && hasDegenerateRepetitionLoop(
                                    visible.length() > 256 ? visible.substring(visible.length() - 256) : visible)) {
                                return false;
                            }
                            if (streamedVisibleFlag != null && !thinkingNow) {
                                streamedVisibleFlag[0] = true;
                            }
                            pendingDelta.set(new StreamDelta(visible, thinkingNow));
                            if (drainScheduled.compareAndSet(false, true)) {
                                mainHandler.post(drainUiTask);
                            }
                        }
                    }
                    return true;
                }
        );
        if (genRc < 0 && rawAccum.length() == 0) {
            return null;
        }
        return rawAccum.toString();
    }

    private static boolean hasDegenerateRepetitionLoop(String text) {
        if (text == null || text.length() < 96) return false;
        int n = text.length();
        for (int patLen = 18; patLen <= 64; patLen += 6) {
            if (n < patLen * 3) break;
            String tail = text.substring(n - patLen);
            if (tail.trim().length() < 12) continue;
            int idx2 = text.lastIndexOf(tail, n - patLen - 1);
            if (idx2 >= 0 && (n - patLen - idx2) <= patLen + 8) {
                int idx1 = text.lastIndexOf(tail, idx2 - 1);
                if (idx1 >= 0 && (idx2 - idx1) <= patLen + 8) {
                    return true;
                }
            }
        }
        return false;
    }

    private ToolResult executeQueryOrActionTool(Context ctx, Request req, String ta, ResponseListener listener, long reqId) {
        if (ta == null || ta.isEmpty()) return null;
        if (ta.startsWith("WEB_SEARCH:")) {
            String query = ta.substring("WEB_SEARCH:".length()).trim();
            if (query.isEmpty()) return null;
            emitStage(reqId, listener, "Ищу в сети: " + query + "…");
            List<ColgramAiWebSearch.SearchHit> hits = ColgramAiWebSearch.search(query, 4, true);
            if (!hits.isEmpty()) {
                postFor(reqId, () -> listener.onWebHits(hits));
            }
            String formatted = ColgramAiWebSearch.formatHitsForPrompt(hits, 2400);
            return new ToolResult(!formatted.isEmpty(), true, false, "WEB_SEARCH", "",
                    formatted.isEmpty() ? "Ничего релевантного в сети не найдено." : formatted);
        }
        if (ta.startsWith("FETCH_URL:")) {
            String url = ta.substring("FETCH_URL:".length()).trim();
            if (url.isEmpty()) return null;
            emitStage(reqId, listener, "Читаю страницу…");
            String summary = ColgramAiWebSearch.fetchUrlReadableSummary(url, 2400);
            return new ToolResult(!summary.isEmpty(), true, false, "FETCH_URL", "",
                    summary.isEmpty() ? "Не удалось безопасно прочитать указанный URL." : summary);
        }
        if (ta.startsWith("REMEMBER_FACT:")) {
            if (!ColgramAiConfig.isLongTermMemoryEnabled(ctx)) {
                return new ToolResult(false, false, false, "REMEMBER_FACT", "", "Долгосрочная память отключена в настройках.");
            }
            if (!ColgramAiAgentTools.queryHasMemoryIntent(req.userQuery)) {
                return new ToolResult(false, false, false, "REMEMBER_FACT", "", "");
            }
            String payload = ta.substring("REMEMBER_FACT:".length()).trim();
            int sep = payload.indexOf('|');
            String fact = (sep > 0 ? payload.substring(0, sep) : payload).trim();
            String cat = (sep > 0 && sep + 1 < payload.length()) ? payload.substring(sep + 1).trim() : "fact";
            boolean ok = ColgramAiMemoryStore.rememberFact(ctx, fact, cat);
            return new ToolResult(ok, false, false, "REMEMBER_FACT", "",
                    ok ? ("Запомнил: «" + fact + "»") : "Не удалось сохранить факт.");
        }
        if (ta.startsWith("FORGET_FACT:")) {
            if (!ColgramAiAgentTools.queryHasMemoryIntent(req.userQuery)) {
                return new ToolResult(false, false, false, "FORGET_FACT", "", "");
            }
            String query = ta.substring("FORGET_FACT:".length()).trim();
            int removed = ColgramAiMemoryStore.forgetMatching(ctx, query);
            return new ToolResult(removed > 0, false, false, "FORGET_FACT", "",
                    removed > 0 ? ("Удалено из памяти: " + removed) : ("Подходящих фактов по «" + query + "» не найдено."));
        }
        if (ta.startsWith("SEARCH_MESSAGES:")) {
            String p = ta.substring("SEARCH_MESSAGES:".length());
            String qTxt = p.contains("|") ? p.substring(0, p.indexOf('|')).trim() : p.trim();
            emitStage(reqId, listener, "Ищу в сообщениях: " + qTxt + "…");
        }
        if ("GET_SETTINGS".equals(ta)) {
            return new ToolResult(true, true, false, "GET_SETTINGS", "",
                    ColgramAiAgentTools.buildSettingsStatusReport(ctx));
        }
        if ("GET_DATETIME".equals(ta)) {
            String nowStr = new java.text.SimpleDateFormat("EEEE, d MMMM yyyy 'г.', HH:mm:ss (z)", new java.util.Locale("ru", "RU"))
                    .format(new java.util.Date());
            return new ToolResult(true, true, false, "GET_DATETIME", "",
                    "Текущая дата и время: " + nowStr);
        }
        if ("SING_SONG".equals(ta)) {
            return new ToolResult(true, false, false, "SING_SONG", "", "");
        }
        if (ta.startsWith("SET_SETTING:")) {
            String kv = ta.substring("SET_SETTING:".length());
            boolean applied = ColgramAiAgentTools.applySettingTool(ctx, kv);
            if (applied && kv.toLowerCase(java.util.Locale.ROOT).startsWith("cyber=")) {
                if (req.toolExecutor != null) {
                    req.toolExecutor.executeTool("REFRESH_THEME");
                } else {
                    postFor(reqId, () -> listener.onDirectUiAction("REFRESH_THEME"));
                }
            }
            return new ToolResult(applied, false, false, "SET_SETTING", "",
                    applied ? ("Настройка обновлена (" + kv + ").") : ("Неизвестная настройка: " + kv));
        }
        if (ta.startsWith("READ_CHAT:")) {
            String p = ta.substring("READ_CHAT:".length());
            String tName = p.contains("|") ? p.substring(0, p.indexOf('|')).trim() : p.trim();
            emitStage(reqId, listener, "Читаю чат «" + tName + "»…");
        } else if ("LIST_CHATS".equals(ta)) {
            emitStage(reqId, listener, "Проверяю список чатов…");
        } else if (ta.startsWith("SEND_TO_CHAT:")) {
            String p = ta.substring("SEND_TO_CHAT:".length());
            String tName = p.contains("|") ? p.substring(0, p.indexOf('|')).trim() : p.trim();
            emitStage(reqId, listener, "Отправляю сообщение в «" + tName + "»…");
        } else if (ta.startsWith("DRAFT_TO_CHAT:")) {
            String p = ta.substring("DRAFT_TO_CHAT:".length());
            String tName = p.contains("|") ? p.substring(0, p.indexOf('|')).trim() : p.trim();
            emitStage(reqId, listener, "Подготавливаю черновик для «" + tName + "»…");
        }
        if (req.toolExecutor != null) {
            return req.toolExecutor.executeTool(ta);
        }
        final String actionToRun = ta;
        postFor(reqId, () -> listener.onDirectUiAction(actionToRun));
        return new ToolResult(true, false, false, ta, "", "");
    }

    public static int computeVisionContextBudget(int overrideCtx, int imageCount, int docChars) {
        int dynamicBase = 2048;
        if (imageCount > 0) {
            dynamicBase = imageCount >= 3
                    ? 4096
                    : Math.max(3072, 2048 + imageCount * 448);
        }
        if (docChars > 2000) {
            dynamicBase = Math.max(dynamicBase, 4096);
        }
        if (overrideCtx >= 1024) {
            return Math.max(overrideCtx, dynamicBase);
        }
        return dynamicBase;
    }

    private int resolveEffectiveContext(Context ctx, long totalRamMb, boolean needsVision) {
        return resolveEffectiveContext(ctx, totalRamMb, needsVision ? 1 : 0, 0);
    }

    private int resolveEffectiveContext(Context ctx, long totalRamMb, int imageCount, int docChars) {
        int override = ColgramAiConfig.getContextSizeOverride(ctx);
        if (imageCount > 0 || docChars > 2000) {
            int visionBudget = computeVisionContextBudget(override, imageCount, docChars);
            if (modelLoaded && loadedCtxBudget > 0) {
                return Math.max(loadedCtxBudget, visionBudget);
            }
            return visionBudget;
        }
        if (override >= 1024) {
            return override;
        }
        return ColgramAiModels.recommendContextForTotalRamMb(totalRamMb);
    }

    private int resolveThreads(Context ctx) {
        // 0 = auto big.LITTLE performance-core detection & affinity pinning in native C++!
        return Math.max(0, ColgramAiConfig.getThreadsOverride(ctx));
    }

    private long queryTotalRamMb(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.totalMem > 0L) {
                    return mi.totalMem / (1024L * 1024L);
                }
            }
        } catch (Throwable ignored) {}
        return 4096L;
    }

    private void scheduleIdleUnload(Context ctx) {
        int sec = ColgramAiConfig.getIdleUnloadSeconds(ctx);
        if (sec > 0 && modelLoaded) {
            long delayMs = sec * 1000L;
            idleUnloadDeadlineElapsedMs = SystemClock.elapsedRealtime() + delayMs;
            if (mainHandler != null) {
                mainHandler.removeCallbacks(idleUnloadTask);
                mainHandler.postDelayed(idleUnloadTask, delayMs);
            }
        }
    }

    public void onSheetDismissed(Context ctx) {
        if (ctx != null && appCtxRef == null) {
            try {
                Context app = ctx.getApplicationContext();
                appCtxRef = app != null ? app : ctx;
            } catch (Throwable ignored) {}
        }
        if (!modelLoaded) return;
        if (isBusy() || warmingUp.get()) {
            pendingUnloadAfterBgGen.set(true);
            return;
        }
        int sec = ColgramAiConfig.getIdleUnloadSeconds(ctx != null ? ctx : appCtxRef);
        if (sec <= 0) {
            idleUnloadDeadlineElapsedMs = 0L;
            if (mainHandler != null) mainHandler.removeCallbacks(idleUnloadTask);
            return;
        }
        long delayMs = sec * 1000L;
        idleUnloadDeadlineElapsedMs = SystemClock.elapsedRealtime() + delayMs;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(idleUnloadTask);
            mainHandler.postDelayed(idleUnloadTask, delayMs);
        }
    }

    public void scheduleBackgroundGraceUnload(long graceMs) {
        if (!modelLoaded) return;
        if (graceMs <= 0L) {
            unloadIfIdleInBackground();
            return;
        }
        if (busy.get()) {
            pendingUnloadAfterBgGen.set(true);
            return;
        }
        long delay = Math.max(5_000L, graceMs);
        idleUnloadDeadlineElapsedMs = SystemClock.elapsedRealtime() + delay;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(idleUnloadTask);
            mainHandler.postDelayed(idleUnloadTask, delay);
        }
    }

    private static ActiveGenerationSnapshot copySnapshot(
            ActiveGenerationSnapshot base,
            String stageLabel,
            String accumulatedText,
            boolean isThinking,
            boolean running,
            boolean backgrounded,
            String orbStateName
    ) {
        return new ActiveGenerationSnapshot(
                base.reqId,
                base.sessionId,
                base.boundDialogId,
                base.sessionTitle,
                base.userQuery,
                stageLabel,
                accumulatedText,
                isThinking,
                running,
                backgrounded,
                base.startedAtMs,
                orbStateName);
    }

    private static String resolveOrbStateForStage(String stageLabel, boolean thinking, boolean running) {
        if (!running) return "IDLE";
        if (stageLabel != null) {
            if (stageLabel.contains("Ищу") || stageLabel.contains("Читаю страницу")) return "SEARCHING";
            if (stageLabel.contains("Vision") || stageLabel.contains("вложения") || stageLabel.contains("изображ")) return "VISION";
        }
        return thinking ? "THINKING" : "THINKING";
    }

    private static String buildBgTitle(ActiveGenerationSnapshot snap) {
        if (snap != null && snap.sessionTitle != null && !snap.sessionTitle.trim().isEmpty()) {
            return "Koliti · " + snap.sessionTitle.trim();
        }
        return "Koliti готовит ответ";
    }

    private static String buildBgDetail(ActiveGenerationSnapshot snap) {
        if (snap == null) return "Генерация ответа…";
        if (snap.accumulatedText != null && !snap.accumulatedText.isEmpty() && !snap.isThinking) {
            return "Печатает ответ (" + snap.accumulatedText.length() + " симв.)…";
        }
        if (snap.stageLabel != null && !snap.stageLabel.isEmpty()) {
            return snap.stageLabel;
        }
        return "Думает…";
    }

    private static String buildNotificationPreview(String text) {
        if (text == null) return "";
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= 160 ? clean : clean.substring(0, 159).trim() + "…";
    }

    private static boolean safeIsAppInForeground() {
        try {
            return ColgramUiBridge.isAppInForeground();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void engageBgNotification(Context ctx, ActiveGenerationSnapshot snap, boolean force) {
        if (snap == null || !snap.running || !snap.backgrounded) return;
        long now = System.currentTimeMillis();
        long prev = lastBgNotifUpdateMs.get();
        if (!force && now - prev < 1500L) return;
        if (!force && !lastBgNotifUpdateMs.compareAndSet(prev, now)) return;
        if (force) lastBgNotifUpdateMs.set(now);
        Context target = ctx != null ? ctx : appCtxRef;
        try {
            ColgramForegroundService.updateKolitiNotification(
                    target, true, buildBgTitle(snap), buildBgDetail(snap), this::cancelCurrent);
        } catch (Throwable ignored) {}
    }

    private void releaseBgNotification(Context ctx) {
        lastBgNotifUpdateMs.set(0L);
        Context target = ctx != null ? ctx : appCtxRef;
        try {
            ColgramForegroundService.updateKolitiNotification(target, false, null, null, null);
        } catch (Throwable ignored) {}
    }

    private ActiveGenerationSnapshot updateActiveSnapshotText(long reqId, String accumulatedText, boolean isThinking) {
        synchronized (activeGenLock) {
            ActiveGenerationSnapshot cur = activeGeneration.get();
            if (cur == null || cur.reqId != reqId || !cur.running) return null;
            String orb = resolveOrbStateForStage(cur.stageLabel, isThinking, true);
            ActiveGenerationSnapshot updated = copySnapshot(
                    cur, cur.stageLabel, accumulatedText, isThinking, true, cur.backgrounded, orb);
            activeGeneration.set(updated);
            return updated;
        }
    }

    private boolean finalizeActiveSnapshot(long reqId, String finalText) {
        final ActiveGenerationSnapshot updated;
        final boolean wasBackgrounded;
        synchronized (activeGenLock) {
            ActiveGenerationSnapshot cur = activeGeneration.get();
            if (cur == null || cur.reqId != reqId || !cur.running) {
                return cur != null && cur.reqId == reqId && cur.backgrounded;
            }
            wasBackgrounded = cur.backgrounded;
            String textOut = finalText != null ? finalText : cur.accumulatedText;
            updated = copySnapshot(cur, "", textOut, false, false, cur.backgrounded, "IDLE");
            activeGeneration.set(updated);
        }
        notifyObserversUpdated(updated);
        return wasBackgrounded;
    }

    private void emitStage(long reqId, ResponseListener listener, String stageLabel) {
        ActiveGenerationSnapshot updated = null;
        synchronized (activeGenLock) {
            ActiveGenerationSnapshot cur = activeGeneration.get();
            if (cur != null && cur.reqId == reqId && cur.running) {
                String orb = resolveOrbStateForStage(stageLabel, cur.isThinking, true);
                updated = copySnapshot(cur, stageLabel, cur.accumulatedText, cur.isThinking, true, cur.backgrounded, orb);
                activeGeneration.set(updated);
            }
        }
        final ActiveGenerationSnapshot snapForUi = updated;
        postFor(reqId, () -> {
            listener.onStage(stageLabel);
            if (snapForUi != null) {
                notifyObserversUpdatedNow(snapForUi);
            }
        });
        if (updated != null) {
            engageBgNotification(appCtxRef, updated, false);
        }
    }

    private void deliverFinished(
            Context ctx,
            Request req,
            ResponseListener listener,
            long reqId,
            String outFinal,
            String footer,
            boolean usedLocalModel,
            boolean stoppedByUser
    ) {
        final boolean wasBackgrounded = finalizeActiveSnapshot(reqId, outFinal);
        final Context notifCtx = ctx != null ? ctx : appCtxRef;
        mainHandler.post(() -> {
            if (requestSeq.get() == reqId) {
                try {
                    listener.onFinished(outFinal, footer, usedLocalModel);
                } catch (Throwable ignored) {}
            }
            if (markReplyPersisted(reqId)
                    && outFinal != null && !outFinal.trim().isEmpty()
                    && req.sessionId != null && !req.sessionId.isEmpty()) {
                ColgramAiChatStore.appendMessage(req.sessionId, "assistant", outFinal, footer);
                ColgramAiChatStore.flushPendingSavesAsync();
                if (wasBackgrounded && !stoppedByUser) {
                    ColgramAiChatStore.markSessionUnread(req.sessionId);
                    String title = (req.sessionTitle != null && !req.sessionTitle.trim().isEmpty())
                            ? req.sessionTitle.trim() : "Koliti";
                    String preview = buildNotificationPreview(outFinal);
                    try {
                        ColgramNotificationCenter.notifyKolitiReply(
                                notifCtx, req.sessionId, req.boundDialogId, title, preview);
                    } catch (Throwable ignored) {}
                }
            }
            for (GenerationObserver obs : generationObservers) {
                try {
                    obs.onGenerationCompleted(
                            req.sessionId, req.boundDialogId, req.sessionTitle, req.userQuery,
                            outFinal, footer, stoppedByUser, wasBackgrounded);
                } catch (Throwable ignored) {}
            }
        });
    }

    private void deliverError(
            Context ctx,
            Request req,
            ResponseListener listener,
            long reqId,
            String errorMessage
    ) {
        final boolean wasBackgrounded = finalizeActiveSnapshot(reqId, null);
        mainHandler.post(() -> {
            if (requestSeq.get() == reqId) {
                try {
                    listener.onError(errorMessage);
                } catch (Throwable ignored) {}
            }
            for (GenerationObserver obs : generationObservers) {
                try {
                    obs.onGenerationFailed(req.sessionId, req.boundDialogId, errorMessage, wasBackgrounded);
                } catch (Throwable ignored) {}
            }
        });
    }

    private void notifyObserversUpdated(ActiveGenerationSnapshot snap) {
        if (snap == null || generationObservers.isEmpty()) return;
        mainHandler.post(() -> notifyObserversUpdatedNow(snap));
    }

    private void notifyObserversUpdatedNow(ActiveGenerationSnapshot snap) {
        if (snap == null || generationObservers.isEmpty()) return;
        for (GenerationObserver obs : generationObservers) {
            try {
                obs.onGenerationUpdated(snap);
            } catch (Throwable ignored) {}
        }
    }

    private void post(Runnable r) {
        mainHandler.post(r);
    }

    private void postFor(final long reqId, final Runnable r) {
        mainHandler.post(() -> {
            if (requestSeq.get() == reqId) {
                r.run();
            }
        });
    }
}
