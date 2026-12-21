package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * ColgramHookHandler — Central hook router.
 * All surgical hooks injected into Telegram's original classes call
 * into this static bridge, maintaining separation of concerns and
 * clean compatibility across upstream Telegram updates.
 */
public class ColgramHookHandler {

    private static final String PREFS_NAME = "colgram_prefs";
    private static Context appContext;
    private static volatile android.os.Handler cachedMainHandler;
    private static final Boolean[] phoneHiddenCache = new Boolean[5];

    private static android.os.Handler getMainHandlerSafe() {
        android.os.Handler h = cachedMainHandler;
        if (h != null) return h;
        try {
            android.os.Looper looper = android.os.Looper.getMainLooper();
            if (looper != null) {
                h = new android.os.Handler(looper);
                cachedMainHandler = h;
                return h;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isMainThreadSafe() {
        try {
            android.os.Looper main = android.os.Looper.getMainLooper();
            return main != null && android.os.Looper.myLooper() == main;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void init(Context context) {
        if (context == null || ColgramProcess.isMasqueProcess(context)) return;
        appContext = context.getApplicationContext();
        try {
            ColgramCrashGuard.install(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramCrashGuard init failed", t);
        }
        try {
            ColgramOptimizer.optimizeStartup(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramOptimizer init failed", t);
        }
        try {
            ColgramConfig.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramConfig init failed", t);
        }
        try {
            ColgramNotificationPrefs.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramNotificationPrefs init failed", t);
        }
        try {
            ColgramShieldConfig.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramShieldConfig init failed", t);
        }
        try {
            ColgramFolderMetaStore.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramFolderMetaStore init failed", t);
        }
        try {
            hookIoExecutor.execute(() -> {
                try {
                    java.io.File cacheDir = appContext.getCacheDir();
                    if (cacheDir != null) {
                        ColgramNativeDesync.setTempDir(cacheDir.getAbsolutePath());
                    }
                    ColgramNativeDesync.runSelfTest();
                } catch (Throwable ignored) {}
            });
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramNativeDesync warmup failed", t);
        }
        try {
            ColgramUnlimitedMemory.restore(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramUnlimitedMemory restore failed", t);
        }
        try {
            ColgramStorageSandbox.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramStorageSandbox init failed", t);
        }
        try {
            ColgramDatabase.getInstance(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramDatabase init failed", t);
        }
        try {
            // Registers the context only. The CPython runtime itself is started
            // lazily by ColgramPythonEngine.ensureInitialized() on first real use:
            // booting an interpreter (with its own libssl/libsqlite3 sockets) inside
            // the application-startup window makes it race Telegram's native MTProto
            // ConnectionSocket over the process descriptor table, which fdsan turns
            // into a SIGABRT in libtmessages.49.so.
            ColgramPythonEngine.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramPythonEngine init failed", t);
        }
        try {
            ColgramPluginManager.init(appContext);
            ColgramPluginManager.addReloadListener(ON_MESSAGE_PLUGIN_RELOAD_LISTENER);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramPluginManager init failed", t);
        }

        // Cross-Track Contract: built-in proxy activation MUST always run regardless of earlier subsystem failures.
        try {
            // Proxy / DPI-bypass work is socket-heavy (local listener + TCP probes
            // + Telegram proxy reconfiguration). ColgramProxyManager defers it
            // internally; starting the bypass engine again here would defeat that,
            // so this method no longer calls ColgramDpiBypass.start() directly.
            ColgramProxyManager.activateBuiltinProxy(appContext);
        } catch (Throwable t) {
            android.util.Log.e("ColgramHookHandler", "ColgramProxyManager activate failed", t);
        }
        try {
            ColgramProxyDoctor.init(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramProxyDoctor init failed", t);
        }
        try {
            ColgramSecurityDefender.runStartupAutoHeal(appContext);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "ColgramSecurityDefender init failed", t);
        }
        try {
            ColgramOptimizer.scheduleAfterStartup(ColgramHookHandler::invokeBridgeStartScheduler);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "Bridge scheduler init failed", t);
        }
        try {
            ColgramOptimizer.scheduleAfterStartup(ColgramHookHandler::drainPersistentSpoolAsync);
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "Spool drain schedule failed", t);
        }
        try {
            // WARP that was left on: re-establish it on every start (consent is already
            // granted system-wide after the first dialog; prepare() returns null then).
            if (ColgramConfig.isWarpEnabled()) {
                final long restoreEpoch = ColgramRouteEpoch.snapshot();
                Thread restoreThread = new Thread(() -> {
                    try {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        if (!ColgramRouteEpoch.isCurrent(restoreEpoch) || !ColgramConfig.isWarpEnabled()) return;
                        try {
                            ColgramWarpTunnel.bringUp(appContext, restoreEpoch);
                        } catch (Throwable t) {
                            try {
                                ColgramRouteEpoch.runIfCurrent(restoreEpoch, () -> {
                                    ColgramWarpTunnel.engageBypassFailover(appContext, t.getMessage(), true);
                                });
                            } catch (Throwable failoverErr) {
                                android.util.Log.w("ColgramHookHandler", "WARP failover engagement failed", failoverErr);
                            }
                            android.util.Log.w("ColgramHookHandler", "WARP restore failed (bypass failover active): " + t.getMessage());
                        }
                    } catch (Throwable outer) {
                        android.util.Log.w("ColgramHookHandler", "WARP restore thread error", outer);
                    }
                }, "colgram-warp-restore");
                restoreThread.setDaemon(true);
                restoreThread.setUncaughtExceptionHandler((t, e) ->
                        android.util.Log.w("ColgramHookHandler",
                                "uncaught in " + (t != null ? t.getName() : "colgram-warp-restore"), e));
                restoreThread.start();
            }
        } catch (Throwable t) {
            android.util.Log.w("ColgramHookHandler", "WARP restore launch failed", t);
        }
    }

    /** True when built-in DPI bypass may be auto-restarted (not actively carried by WARP and not explicitly stopped). */
    public static boolean canAutoRestartDpiBypass() {
        return ColgramConfig.isBuiltinProxyEnabled()
                && (!ColgramConfig.isWarpEnabled() || !ColgramWarpTunnel.isUp())
                && !ColgramDpiBypass.wasExplicitlyStopped();
    }

    /**
     * HOOK: Called from SendMessagesHelper before dispatching an outgoing message.
     * @return true if the message was handled as a plugin command and should NOT be sent.
     */
    public static boolean hookOnSendMessage(long dialogId, int replyToMsgId, String text) {
        return hookOnSendMessage(resolveSelectedAccount(), dialogId, replyToMsgId, text, 0L);
    }

    /** Same hook with the replied-to message's author, so reply-targeted commands work. */
    public static boolean hookOnSendMessage(long dialogId, int replyToMsgId, String text, long replySenderId) {
        return hookOnSendMessage(resolveSelectedAccount(), dialogId, replyToMsgId, text, replySenderId);
    }

    private static char firstNonWhitespaceChar(String text) {
        if (text == null) return '\0';
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c > ' ') {
                return c;
            }
        }
        return '\0';
    }

    /** Zero-allocation fast check whether outgoing text starts with a command prefix ('.' or '/'). */
    public static boolean startsWithCommandPrefix(String text) {
        char first = firstNonWhitespaceChar(text);
        return first == '.' || first == '/';
    }

    /** Zero-allocation fast check whether outgoing text starts with a dot command ('.'). */
    public static boolean startsWithDotCommand(String text) {
        return firstNonWhitespaceChar(text) == '.';
    }

    /** Exact match to Telegram's DialogObject.isEncryptedDialog(long): bit 62 set, sign bit 63 clear. */
    public static boolean isEncryptedDialogId(long dialogId) {
        return (dialogId & 0x4000000000000000L) != 0L && (dialogId & 0x8000000000000000L) == 0L;
    }

    /** Positive message IDs are valid for all dialogs; negative temp IDs are valid for Secret Chats. */
    public static boolean isValidMessageIdForDialog(long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return false;
        return messageId > 0 || isEncryptedDialogId(dialogId);
    }

    static boolean runOnHookIo(Runnable task) {
        if (task == null) return false;
        try {
            hookIoExecutor.execute(task);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Account-scoped outgoing hook so commands never cross accounts when selectedAccount changes. */
    public static boolean hookOnSendMessage(int account, long dialogId, int replyToMsgId, String text, long replySenderId) {
        char first = firstNonWhitespaceChar(text);
        if (first != '.' && first != '/') {
            return false;
        }
        int resolvedAcc = resolveAccountOrSelected(account);
        if (invokeBridgeChatCommand(resolvedAcc, dialogId, replyToMsgId, text, replySenderId)) {
            return true;
        }
        if (first != '.') {
            return false;
        }
        return ColgramPluginManager.hookOnSendMessage(resolvedAcc, dialogId, replyToMsgId, text, replySenderId);
    }

    /** Routes fresh incoming MTProto messages into native Colemailer counters, mute rules, leads, and Auto-Sub. */
    public static void notifyColemailerIncoming(int account, Object tlMessage) {
        if (tlMessage == null) return;
        try {
            initBridgeHandles();
            if (cachedBridgeOnIncomingMethod != null) {
                cachedBridgeOnIncomingMethod.invoke(null, account, tlMessage);
            }
        } catch (Throwable ignored) {}
    }

    private static void invokeBridgeStartScheduler() {
        if (!ColgramConfig.isBroadcasterEnabled()) {
            return;
        }
        try {
            initBridgeHandles();
            if (cachedBridgeStartSchedulerMethod != null) {
                cachedBridgeStartSchedulerMethod.invoke(null);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean invokeBridgeChatCommand(int account, long dialogId, int replyToMsgId, String text, long replySenderId) {
        char first = firstNonWhitespaceChar(text);
        if (first != '.' && first != '/') return false;
        String trimmed = text.trim();
        if (first == '/') {
            String cmdToken = extractCommandToken(trimmed);
            if ("/defender".equalsIgnoreCase(cmdToken)
                    || "/audit".equalsIgnoreCase(cmdToken)
                    || "/scan".equalsIgnoreCase(cmdToken)
                    || "/fix".equalsIgnoreCase(cmdToken)
                    || "/clean".equalsIgnoreCase(cmdToken)) {
                dispatchDefenderCommand(trimmed);
                return true;
            }
            return false;
        }
        String dotToken = extractCommandToken(trimmed);
        if (".defender".equalsIgnoreCase(dotToken) || ".защита".equalsIgnoreCase(dotToken)
                || ".audit".equalsIgnoreCase(dotToken) || ".scan".equalsIgnoreCase(dotToken)
                || ".fix".equalsIgnoreCase(dotToken) || ".clean".equalsIgnoreCase(dotToken)) {
            dispatchDefenderCommand(trimmed);
            return true;
        }
        try {
            initBridgeHandles();
            if (cachedBridgeHandleCmd5Method != null) {
                Object res = cachedBridgeHandleCmd5Method.invoke(null, account, dialogId, replyToMsgId, text, replySenderId);
                return Boolean.TRUE.equals(res);
            }
            if (cachedBridgeHandleCmd4Method != null) {
                Object res = cachedBridgeHandleCmd4Method.invoke(null, dialogId, replyToMsgId, text, replySenderId);
                return Boolean.TRUE.equals(res);
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String extractCommandToken(String trimmed) {
        if (trimmed == null || trimmed.isEmpty()) return "";
        int space = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= ' ' || c == '@') {
                space = i;
                break;
            }
        }
        return space > 0 ? trimmed.substring(0, space) : trimmed;
    }

    private static volatile java.lang.reflect.Method cachedUiKitShowNoticeMethod;
    private static volatile boolean uiKitInitAttempted = false;

    private static void showNoticeSafe(Context ctx, String text) {
        if (ctx == null || text == null || text.isEmpty()) return;
        try {
            if (!uiKitInitAttempted) {
                synchronized (REFLECTION_LOCK) {
                    if (!uiKitInitAttempted) {
                        try {
                            Class<?> uiKit = Class.forName("org.telegram.ui.ColgramUiKit");
                            cachedUiKitShowNoticeMethod = uiKit.getMethod(
                                    "showNotice", Context.class, CharSequence.class, boolean.class);
                        } catch (Throwable ignored) {
                        } finally {
                            uiKitInitAttempted = true;
                        }
                    }
                }
            }
            if (cachedUiKitShowNoticeMethod != null) {
                cachedUiKitShowNoticeMethod.invoke(null, ctx, text, Boolean.FALSE);
            }
        } catch (Throwable ignored) {}
    }

    private static void dispatchDefenderCommand(String trimmed) {
        final Context ctx = appContext;
        hookIoExecutor.execute(() -> {
            String report = ColgramSecurityDefender.handleCommand(ctx, trimmed);
            if (ctx != null && report != null && !report.isEmpty()) {
                android.os.Handler mh = getMainHandlerSafe();
                if (mh != null) {
                    mh.post(() -> showNoticeSafe(ctx, report));
                }
            }
        });
    }

    /**
     * Built-in spam verdict for one inbound message. No api_id, no userbot: the score is computed
     * in-process and the caller only has to act on it.
     */
    public static int colgramSpamVerdict(long dialogId, long senderId, String text, boolean isGroup) {
        return colgramSpamVerdict(0, dialogId, senderId, text, isGroup);
    }

    public static int colgramSpamVerdict(int account, long dialogId, long senderId, String text, boolean isGroup) {
        try {
            // Never score 1-on-1 private chats, Saved Messages, self, or system dialogs.
            if (!isGroup || dialogId >= 0L || senderId == 0L) {
                return ColgramSpamGuard.VERDICT_OK;
            }
            long selfId = resolveSelfUserId(account);
            if (selfId > 0L && (dialogId == selfId || senderId == selfId)) {
                return ColgramSpamGuard.VERDICT_OK;
            }
            if (ColgramColemailerEngine.getInstance().isWhitelisted(senderId)) {
                return ColgramSpamGuard.VERDICT_OK;
            }
            boolean isContact = isTelegramContact(account, senderId);
            return ColgramSpamGuard.judge(dialogId, senderId, text, isContact, isGroup);
        } catch (Throwable t) {
            return ColgramSpamGuard.VERDICT_OK;
        }
    }

    private static final Object REFLECTION_LOCK = new Object();
    private static volatile boolean bridgeInitAttempted = false;
    private static volatile java.lang.reflect.Method cachedBridgeOnIncomingMethod;
    private static volatile java.lang.reflect.Method cachedBridgeStartSchedulerMethod;
    private static volatile java.lang.reflect.Method cachedBridgeHandleCmd5Method;
    private static volatile java.lang.reflect.Method cachedBridgeHandleCmd4Method;

    private static volatile boolean userConfigInitAttempted = false;
    private static volatile java.lang.reflect.Field cachedUcSelectedAccountField;
    private static volatile java.lang.reflect.Method cachedUcGetInstanceMethod;
    private static volatile java.lang.reflect.Method cachedUcGetClientUserIdMethod;

    private static volatile boolean contactsInitAttempted = false;
    private static volatile java.lang.reflect.Method cachedCcGetInstanceMethod;
    private static volatile java.lang.reflect.Method cachedCcIsContactMethod;

    private static volatile boolean messagesInitAttempted = false;
    private static volatile java.lang.reflect.Method cachedMcGetInstanceMethod;
    private static volatile java.lang.reflect.Method cachedMcGetUserMethod;
    private static volatile java.lang.reflect.Method cachedMcGetChatMethod;
    private static volatile java.lang.reflect.Method cachedMcIsDialogMuted2Method;
    private static volatile java.lang.reflect.Method cachedMcIsDialogMuted1Method;

    private static volatile boolean tlInitAttempted = false;
    private static volatile java.lang.reflect.Field cachedUserFirstNameField;
    private static volatile java.lang.reflect.Field cachedUserLastNameField;
    private static volatile java.lang.reflect.Field cachedUserUsernameField;
    private static volatile java.lang.reflect.Field cachedUserBotField;
    private static volatile java.lang.reflect.Field cachedChatTitleField;
    private static volatile java.lang.reflect.Field cachedChatBroadcastField;
    private static volatile java.lang.reflect.Field cachedChatMegagroupField;

    private static void initBridgeHandles() {
        if (bridgeInitAttempted) return;
        synchronized (REFLECTION_LOCK) {
            if (bridgeInitAttempted) return;
            try {
                Class<?> bridge = Class.forName("org.telegram.messenger.ColgramNativeColemailerBridge");
                try {
                    Class<?> msgCls = Class.forName("org.telegram.tgnet.TLRPC$Message");
                    cachedBridgeOnIncomingMethod = bridge.getMethod("onIncomingMessage", int.class, msgCls);
                } catch (Throwable ignored) {}
                try {
                    cachedBridgeStartSchedulerMethod = bridge.getMethod("startScheduler");
                } catch (Throwable ignored) {}
                try {
                    cachedBridgeHandleCmd5Method = bridge.getMethod("handleChatCommand", int.class, long.class, int.class, String.class, long.class);
                } catch (Throwable ignored) {}
                try {
                    cachedBridgeHandleCmd4Method = bridge.getMethod("handleChatCommand", long.class, int.class, String.class, long.class);
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
            } finally {
                bridgeInitAttempted = true;
            }
        }
    }

    private static void initUserConfigHandles() {
        if (userConfigInitAttempted) return;
        synchronized (REFLECTION_LOCK) {
            if (userConfigInitAttempted) return;
            try {
                Class<?> ucClass = Class.forName("org.telegram.messenger.UserConfig");
                cachedUcSelectedAccountField = ucClass.getField("selectedAccount");
                cachedUcGetInstanceMethod = ucClass.getMethod("getInstance", int.class);
                cachedUcGetClientUserIdMethod = ucClass.getMethod("getClientUserId");
            } catch (Throwable ignored) {
            } finally {
                userConfigInitAttempted = true;
            }
        }
    }

    private static void initContactsHandles() {
        if (contactsInitAttempted) return;
        synchronized (REFLECTION_LOCK) {
            if (contactsInitAttempted) return;
            try {
                Class<?> ccClass = Class.forName("org.telegram.messenger.ContactsController");
                cachedCcGetInstanceMethod = ccClass.getMethod("getInstance", int.class);
                cachedCcIsContactMethod = ccClass.getMethod("isContact", long.class);
            } catch (Throwable ignored) {
            } finally {
                contactsInitAttempted = true;
            }
        }
    }

    private static void initMessagesHandles() {
        if (messagesInitAttempted) return;
        synchronized (REFLECTION_LOCK) {
            if (messagesInitAttempted) return;
            try {
                Class<?> mcClass = Class.forName("org.telegram.messenger.MessagesController");
                cachedMcGetInstanceMethod = mcClass.getMethod("getInstance", int.class);
                cachedMcGetUserMethod = mcClass.getMethod("getUser", Long.class);
                cachedMcGetChatMethod = mcClass.getMethod("getChat", Long.class);
                try {
                    cachedMcIsDialogMuted2Method = mcClass.getMethod("isDialogMuted", long.class, long.class);
                } catch (Throwable ignored) {}
                try {
                    cachedMcIsDialogMuted1Method = mcClass.getMethod("isDialogMuted", long.class);
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {
            } finally {
                messagesInitAttempted = true;
            }
        }
    }

    private static void initTlHandles() {
        if (tlInitAttempted) return;
        synchronized (REFLECTION_LOCK) {
            if (tlInitAttempted) return;
            try {
                Class<?> userClass = Class.forName("org.telegram.tgnet.TLRPC$User");
                cachedUserFirstNameField = userClass.getField("first_name");
                cachedUserLastNameField = userClass.getField("last_name");
                cachedUserUsernameField = userClass.getField("username");
                cachedUserBotField = userClass.getField("bot");
            } catch (Throwable ignored) {}
            try {
                Class<?> chatClass = Class.forName("org.telegram.tgnet.TLRPC$Chat");
                cachedChatTitleField = chatClass.getField("title");
                cachedChatBroadcastField = chatClass.getField("broadcast");
                cachedChatMegagroupField = chatClass.getField("megagroup");
            } catch (Throwable ignored) {}
            tlInitAttempted = true;
        }
    }

    private static boolean isTelegramContact(int account, long userId) {
        try {
            initContactsHandles();
            if (cachedCcGetInstanceMethod != null && cachedCcIsContactMethod != null) {
                Object cc = cachedCcGetInstanceMethod.invoke(null, account);
                if (cc != null) {
                    return Boolean.TRUE.equals(cachedCcIsContactMethod.invoke(cc, userId));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static volatile int testSelectedAccount = -1;

    static void setSelectedAccountForTest(int account) {
        testSelectedAccount = account;
    }

    private static int resolveSelectedAccount() {
        int testAcc = testSelectedAccount;
        if (testAcc >= 0 && testAcc < 16) {
            return testAcc;
        }
        try {
            initUserConfigHandles();
            if (cachedUcSelectedAccountField != null) {
                int acc = cachedUcSelectedAccountField.getInt(null);
                return acc >= 0 && acc < 16 ? acc : 0;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int resolveAccountOrSelected(int account) {
        return account >= 0 && account < 16 ? account : resolveSelectedAccount();
    }

    private static String accountMsgKey(int account, long dialogId, int messageId) {
        return resolveAccountOrSelected(account) + ":" + dialogId + ":" + messageId;
    }

    private static final long SELF_USER_ID_CACHE_TTL_MS = 30_000L;
    private static final long[] cachedSelfUserIds = new long[16];
    private static final long[] cachedSelfUserIdAtMs = new long[16];

    private static final int DLG_FLAG_KNOWN = 1;
    private static final int DLG_FLAG_MUTED = 2;
    private static final int DLG_FLAG_BROADCAST_CHANNEL = 4;
    private static final int DLG_FLAG_MEGAGROUP = 8;
    private static final int DLG_FLAG_TEST_OVERRIDE = 16;
    private static final int DIALOG_CACHE_SETS = 256;
    private static final int DIALOG_CACHE_SLOTS = DIALOG_CACHE_SETS * 2;
    private static final long DIALOG_FLAGS_CACHE_TTL_MS = 30_000L;
    private static final Object DIALOG_FLAGS_LOCK = new Object();
    private static final int[] dialogFlagsCacheAcc = new int[DIALOG_CACHE_SLOTS];
    private static final long[] dialogFlagsCacheDid = new long[DIALOG_CACHE_SLOTS];
    private static final byte[] dialogFlagsCacheBits = new byte[DIALOG_CACHE_SLOTS];
    private static final String[] dialogFlagsCacheTitle = new String[DIALOG_CACHE_SLOTS];
    private static final long[] dialogFlagsCacheAtMs = new long[DIALOG_CACHE_SLOTS];
    private static final boolean[] dialogFlagsCacheSlotAlt = new boolean[DIALOG_CACHE_SETS];

    private static final long PLUGIN_HOOK_CACHE_TTL_MS = 5_000L;
    private static volatile boolean cachedHasOnMessagePlugin = false;
    private static volatile long cachedHasOnMessagePluginAtMs = 0L;
    private static final ColgramPluginManager.ReloadListener ON_MESSAGE_PLUGIN_RELOAD_LISTENER = plugins -> {
        boolean any = false;
        if (plugins != null) {
            for (int i = 0, n = plugins.size(); i < n; i++) {
                ColgramPluginManager.PluginInfo p = plugins.get(i);
                if (p != null && p.isEnabled && p.hasOnMessageHook
                        && p.fileName != null && p.fileName.endsWith(".py")) {
                    any = true;
                    break;
                }
            }
        }
        cachedHasOnMessagePlugin = any;
        cachedHasOnMessagePluginAtMs = System.currentTimeMillis();
    };

    static boolean hasAnyEnabledOnMessagePluginFast() {
        long now = System.currentTimeMillis();
        long at = cachedHasOnMessagePluginAtMs;
        if (at != 0L && (now - at) < PLUGIN_HOOK_CACHE_TTL_MS) {
            return cachedHasOnMessagePlugin;
        }
        boolean any = false;
        try {
            List<ColgramPluginManager.PluginInfo> plugins = ColgramPluginManager.getLoadedPlugins();
            if (plugins != null) {
                for (int i = 0, n = plugins.size(); i < n; i++) {
                    ColgramPluginManager.PluginInfo p = plugins.get(i);
                    if (p != null && p.isEnabled && p.hasOnMessageHook
                            && p.fileName != null && p.fileName.endsWith(".py")) {
                        any = true;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        cachedHasOnMessagePlugin = any;
        cachedHasOnMessagePluginAtMs = now;
        return any;
    }

    private static int dialogCacheSetIndex(int acc, long dialogId) {
        long mix = dialogId ^ ((long) acc * 0x9E3779B97F4A7C15L);
        mix ^= (mix >>> 33);
        return ((int) mix) & (DIALOG_CACHE_SETS - 1);
    }

    static void setDialogFlagsForTest(int account, long dialogId,
                                      boolean isMuted, boolean isBroadcastChannel, boolean isMegagroup) {
        setDialogFlagsForTest(account, dialogId, isMuted, isBroadcastChannel, isMegagroup, null);
    }

    static void setDialogFlagsForTest(int account, long dialogId,
                                      boolean isMuted, boolean isBroadcastChannel, boolean isMegagroup,
                                      String chatTitle) {
        int acc = resolveAccountOrSelected(account);
        int bits = DLG_FLAG_KNOWN | DLG_FLAG_TEST_OVERRIDE;
        if (isMuted) bits |= DLG_FLAG_MUTED;
        if (isBroadcastChannel) bits |= DLG_FLAG_BROADCAST_CHANNEL;
        if (isMegagroup) bits |= DLG_FLAG_MEGAGROUP;
        putCachedDialogFlags(acc, dialogId, bits, chatTitle, System.currentTimeMillis());
    }

    private static void putCachedDialogFlags(int acc, long dialogId, int bits, String title, long nowMs) {
        int set = dialogCacheSetIndex(acc, dialogId);
        int base = set << 1;
        synchronized (DIALOG_FLAGS_LOCK) {
            int target = -1;
            for (int w = 0; w < 2; w++) {
                int idx = base + w;
                if (dialogFlagsCacheBits[idx] != 0
                        && dialogFlagsCacheAcc[idx] == acc
                        && dialogFlagsCacheDid[idx] == dialogId) {
                    target = idx;
                    break;
                }
            }
            if (target < 0) {
                if (dialogFlagsCacheBits[base] == 0) {
                    target = base;
                } else if (dialogFlagsCacheBits[base + 1] == 0) {
                    target = base + 1;
                } else {
                    boolean alt = dialogFlagsCacheSlotAlt[set];
                    dialogFlagsCacheSlotAlt[set] = !alt;
                    target = base + (alt ? 1 : 0);
                }
            }
            dialogFlagsCacheAcc[target] = acc;
            dialogFlagsCacheDid[target] = dialogId;
            dialogFlagsCacheBits[target] = (byte) bits;
            dialogFlagsCacheTitle[target] = (title != null && !title.trim().isEmpty()) ? title.trim() : null;
            dialogFlagsCacheAtMs[target] = nowMs;
        }
    }

    private static int lookupCachedDialogFlagsLocked(int acc, long dialogId, long nowMs, String[] titleOut) {
        int base = dialogCacheSetIndex(acc, dialogId) << 1;
        for (int w = 0; w < 2; w++) {
            int idx = base + w;
            int bits = dialogFlagsCacheBits[idx] & 0xFF;
            if (bits != 0 && dialogFlagsCacheAcc[idx] == acc && dialogFlagsCacheDid[idx] == dialogId) {
                if ((bits & DLG_FLAG_TEST_OVERRIDE) != 0
                        || (nowMs - dialogFlagsCacheAtMs[idx]) < DIALOG_FLAGS_CACHE_TTL_MS) {
                    if (titleOut != null && titleOut.length > 0) {
                        titleOut[0] = dialogFlagsCacheTitle[idx];
                    }
                    return bits;
                }
                return 0;
            }
        }
        return 0;
    }

    /** Zero-allocation on cache hit; resolves muted/broadcast/megagroup flags with a 30s TTL cache. */
    static int getCachedDialogFlags(int account, long dialogId) {
        return resolveDialogFlagsAndTitle(account, dialogId, null, false);
    }

    private static int resolveDialogFlagsAndTitle(int account, long dialogId, String[] titleOut, boolean needTitle) {
        if (dialogId == 0L) return 0;
        int acc = resolveAccountOrSelected(account);
        long now = System.currentTimeMillis();
        synchronized (DIALOG_FLAGS_LOCK) {
            int cached = lookupCachedDialogFlagsLocked(acc, dialogId, now, titleOut);
            if (cached != 0) {
                return cached;
            }
        }
        initMessagesHandles();
        if (cachedMcGetInstanceMethod == null) {
            return 0;
        }
        initTlHandles();
        int bits = DLG_FLAG_KNOWN;
        String resolvedTitle = null;
        try {
            Object mc = cachedMcGetInstanceMethod.invoke(null, acc);
            if (mc != null) {
                boolean muted = false;
                if (cachedMcIsDialogMuted2Method != null) {
                    Object r = cachedMcIsDialogMuted2Method.invoke(mc, dialogId, 0L);
                    if (r instanceof Boolean) muted = ((Boolean) r).booleanValue();
                } else if (cachedMcIsDialogMuted1Method != null) {
                    Object r = cachedMcIsDialogMuted1Method.invoke(mc, dialogId);
                    if (r instanceof Boolean) muted = ((Boolean) r).booleanValue();
                }
                if (muted) bits |= DLG_FLAG_MUTED;
                if (dialogId < 0L && cachedMcGetChatMethod != null) {
                    Object chat = cachedMcGetChatMethod.invoke(mc, Long.valueOf(-dialogId));
                    if (chat != null) {
                        boolean broadcast = cachedChatBroadcastField != null && cachedChatBroadcastField.getBoolean(chat);
                        boolean megagroup = cachedChatMegagroupField != null && cachedChatMegagroupField.getBoolean(chat);
                        if (broadcast && !megagroup) bits |= DLG_FLAG_BROADCAST_CHANNEL;
                        if (megagroup) bits |= DLG_FLAG_MEGAGROUP;
                        if (cachedChatTitleField != null) {
                            Object tObj = cachedChatTitleField.get(chat);
                            if (tObj instanceof String && !((String) tObj).trim().isEmpty()) {
                                resolvedTitle = ((String) tObj).trim();
                            }
                        }
                    }
                } else if (dialogId > 0L && needTitle && cachedMcGetUserMethod != null) {
                    Object user = cachedMcGetUserMethod.invoke(mc, Long.valueOf(dialogId));
                    if (user != null) {
                        String fn = cachedUserFirstNameField != null ? (String) cachedUserFirstNameField.get(user) : null;
                        String ln = cachedUserLastNameField != null ? (String) cachedUserLastNameField.get(user) : null;
                        String un = cachedUserUsernameField != null ? (String) cachedUserUsernameField.get(user) : null;
                        StringBuilder sb = new StringBuilder();
                        if (fn != null && !fn.trim().isEmpty()) sb.append(fn.trim());
                        if (ln != null && !ln.trim().isEmpty()) {
                            if (sb.length() > 0) sb.append(' ');
                            sb.append(ln.trim());
                        }
                        if (sb.length() == 0 && un != null && !un.trim().isEmpty()) {
                            sb.append('@').append(un.trim());
                        }
                        if (sb.length() > 0) {
                            resolvedTitle = sb.toString();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        putCachedDialogFlags(acc, dialogId, bits, resolvedTitle, now);
        if (titleOut != null && titleOut.length > 0) {
            titleOut[0] = resolvedTitle;
        }
        return bits;
    }

    private static long resolveSelfUserId(int account) {
        if (account < 0 || account >= 16) return 0L;
        long now = System.currentTimeMillis();
        long cached = cachedSelfUserIds[account];
        if (cached > 0L && (now - cachedSelfUserIdAtMs[account]) < SELF_USER_ID_CACHE_TTL_MS) {
            return cached;
        }
        try {
            initUserConfigHandles();
            if (cachedUcGetInstanceMethod != null && cachedUcGetClientUserIdMethod != null) {
                Object uc = cachedUcGetInstanceMethod.invoke(null, account);
                if (uc != null) {
                    Object id = cachedUcGetClientUserIdMethod.invoke(uc);
                    if (id instanceof Long) {
                        long v = ((Long) id).longValue();
                        if (v > 0L) {
                            cachedSelfUserIds[account] = v;
                            cachedSelfUserIdAtMs[account] = now;
                        }
                        return v;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    /**
     * HOOK: Called from MessagesController / MessagesStorage when a new message is received or created.
     *
     * Deduplicated on (account, dialog, message id) because more than one transport can report the same
     * arrival: the bot synchroniser dispatches a batch it injected itself, and Telegram's own
     * update path stores the same dialog through MessagesStorage. Without this a plugin - and an
     * auto-reply is a plugin that answers - would fire twice for one message.
     */
    public static void hookOnMessageReceived(long dialogId, int messageId, String text, boolean isOut) {
        hookOnMessageReceived(resolveSelectedAccount(), dialogId, messageId, text, 0L, isOut);
    }

    public static void hookOnMessageReceived(int account, long dialogId, int messageId, String text, boolean isOut) {
        hookOnMessageReceived(account, dialogId, messageId, text, 0L, isOut);
    }

    public static void hookOnMessageReceived(int account, long dialogId, int messageId, String text, long senderId, boolean isOut) {
        try {
            if (dialogId == 0L) return;
            boolean isEncrypted = isEncryptedDialogId(dialogId);
            if (!isEncrypted && ColgramAutoReplyPolicy.isEncryptedOrFolderDialog(dialogId)) return;
            boolean logEnabled = ColgramConfig.isMessageLoggerEnabled() && appContext != null;
            if (!isOut && !logEnabled) {
                // Zero-allocation hot fast-path: skip dedupe, reflection, and locks when all inbound hooks are off.
                if (isEncrypted) return;
                boolean arEnabled = ColgramConfig.isAutoReplyEnabled();
                boolean kwEnabled = ColgramConfig.isKeywordAlertsEnabled();
                boolean hasPlugins = hasAnyEnabledOnMessagePluginFast();
                if (!arEnabled && !kwEnabled && !hasPlugins) return;
                if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) return;
                if (dialogId < 0L && !kwEnabled && !hasPlugins) {
                    if (!ColgramConfig.isAutoReplyInGroups()) return;
                }
                if (kwEnabled && !arEnabled && !hasPlugins && (text == null || text.isEmpty())) return;
                int resolvedAcc = resolveAccountOrSelected(account);
                if (dialogId < 0L && !kwEnabled && !hasPlugins
                        && (getCachedDialogFlags(resolvedAcc, dialogId) & DLG_FLAG_BROADCAST_CHANNEL) != 0) {
                    return;
                }
                if (!colgramRememberDispatch(resolvedAcc, dialogId, messageId)) return;
                long selfUserId = resolveSelfUserId(resolvedAcc);
                if (selfUserId <= 0L || dialogId == selfUserId
                        || (senderId != 0L && senderId == selfUserId)) {
                    return;
                }
                if (hasPlugins) {
                    ColgramPluginManager.hookOnMessageReceived(resolvedAcc, dialogId, messageId, text, false);
                }
                if (arEnabled) {
                    colgramAutoReply(resolvedAcc, selfUserId, dialogId, senderId);
                }
                if (kwEnabled) {
                    colgramKeywordAlerts(resolvedAcc, selfUserId, dialogId, text, false);
                }
                return;
            }
            int resolvedAcc = resolveAccountOrSelected(account);
            if (isOut && isValidMessageIdForDialog(dialogId, messageId)) {
                recordLiveOutgoingMessage(resolvedAcc, dialogId, messageId, true);
            }
            if (logEnabled) {
                colgramMessageLog(resolvedAcc, dialogId, messageId, text, isOut);
            }
            // Secret chats participate in outgoing tracking & optional JSONL logging,
            // while remaining strictly isolated from inbound plugins, auto-reply, and keyword alerts.
            if (isOut || isEncrypted) return;
            boolean arEnabled = ColgramConfig.isAutoReplyEnabled();
            boolean kwEnabled = ColgramConfig.isKeywordAlertsEnabled();
            boolean hasPlugins = hasAnyEnabledOnMessagePluginFast();
            if (!arEnabled && !kwEnabled && !hasPlugins) return;
            if (ColgramAutoReplyPolicy.isProtectedSystemOrSpecialDialog(dialogId)) return;
            if (dialogId < 0L && !kwEnabled && !hasPlugins) {
                if (!ColgramConfig.isAutoReplyInGroups()
                        || (getCachedDialogFlags(resolvedAcc, dialogId) & DLG_FLAG_BROADCAST_CHANNEL) != 0) {
                    return;
                }
            }
            if (!colgramRememberDispatch(resolvedAcc, dialogId, messageId)) return;
            // Strict Saved Messages / self-sender / system dialog isolation: never dispatch inbound
            // plugins, auto-reply, or keyword alerts on Saved Messages, own messages, or Telegram system chats.
            long selfUserId = resolveSelfUserId(resolvedAcc);
            if (selfUserId <= 0L || dialogId == selfUserId
                    || (senderId != 0L && senderId == selfUserId)) {
                return;
            }
            if (hasPlugins) {
                ColgramPluginManager.hookOnMessageReceived(resolvedAcc, dialogId, messageId, text, false);
            }
            if (arEnabled) {
                colgramAutoReply(resolvedAcc, selfUserId, dialogId, senderId);
            }
            if (kwEnabled) {
                colgramKeywordAlerts(resolvedAcc, selfUserId, dialogId, text, false);
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("hook_msg_recv", t);
        }
    }

    /** Per-(account, dialog) bounded LRU timestamp map of the last automatic answer. */
    private static final int MAX_AUTO_REPLY_ENTRIES = 256;
    private static final java.util.LinkedHashMap<String, Long> colgramAutoReplyAt =
            new java.util.LinkedHashMap<>(64, 0.75f, true);
    private static final java.util.concurrent.ScheduledExecutorService hookIoExecutor = createIdleExpiringHookIoExecutor();

    private static java.util.concurrent.ScheduledExecutorService createIdleExpiringHookIoExecutor() {
        java.util.concurrent.ScheduledThreadPoolExecutor exec =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-hook-io");
                    t.setDaemon(true);
                    return t;
                });
        exec.setKeepAliveTime(30, java.util.concurrent.TimeUnit.SECONDS);
        exec.allowCoreThreadTimeOut(true);
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static final java.util.concurrent.ExecutorService editHistoryExecutor = createIdleExpiringEditExecutor();
    private static final java.util.concurrent.ExecutorService mediaCopyExecutor = createIdleExpiringMediaCopyExecutor();
    private static final int MAX_OVERFLOW_EDIT_TASKS = 2048;
    private static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> overflowEditTasks =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger overflowEditCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean overflowDrainScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicLong droppedEditTasksCount =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final int MAX_OVERFLOW_MEDIA_COPY_TASKS = 1024;
    private static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> overflowMediaCopyTasks =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger overflowMediaCopyCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean overflowMediaCopyDrainScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicLong droppedMediaCopyTasksCount =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.atomic.AtomicLong spooledTasksCount =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final Object SPOOL_IO_LOCK = new Object();
    private static final String SPOOL_FILE_NAME = "colgram_pending_tasks_v1.spool";
    private static final long MAX_SPOOL_FILE_BYTES = 8L * 1024L * 1024L;
    private static volatile File spoolDirOverrideForTest;
    private static final java.util.concurrent.atomic.AtomicBoolean spoolDrainRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static final int MAX_PENDING_SPOOL_LINES = 4096;
    private static final java.util.concurrent.ConcurrentLinkedQueue<java.util.function.Supplier<String>> pendingSpoolQueue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger pendingSpoolCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean spoolFlushScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicLong syncSpoolWritesCountForTest =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static volatile java.util.concurrent.ExecutorService spoolWriterExecutor;

    private static java.util.concurrent.ExecutorService getSpoolWriterExecutor() {
        java.util.concurrent.ExecutorService exec = spoolWriterExecutor;
        if (exec != null) return exec;
        synchronized (SPOOL_IO_LOCK) {
            exec = spoolWriterExecutor;
            if (exec == null) {
                java.util.concurrent.ThreadPoolExecutor created = new java.util.concurrent.ThreadPoolExecutor(
                        1,
                        1,
                        30L,
                        java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<>(64),
                        r -> {
                            Thread t = new Thread(() -> {
                                try {
                                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST);
                                } catch (Throwable ignored) {}
                                r.run();
                            }, "colgram-spool-writer");
                            t.setDaemon(true);
                            return t;
                        },
                        new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
                created.allowCoreThreadTimeOut(true);
                spoolWriterExecutor = created;
                exec = created;
            }
            return exec;
        }
    }

    private static final class SpoolableTask implements Runnable {
        final String spoolLine;
        final java.util.function.Supplier<String> spoolLineSupplier;
        final Runnable delegate;

        SpoolableTask(String spoolLine, Runnable delegate) {
            this.spoolLine = spoolLine;
            this.spoolLineSupplier = null;
            this.delegate = delegate;
        }

        SpoolableTask(java.util.function.Supplier<String> spoolLineSupplier, Runnable delegate) {
            this.spoolLine = null;
            this.spoolLineSupplier = spoolLineSupplier;
            this.delegate = delegate;
        }

        String resolveSpoolLine() {
            if (spoolLine != null) return spoolLine;
            if (spoolLineSupplier != null) {
                try {
                    return spoolLineSupplier.get();
                } catch (Throwable ignored) {}
            }
            return null;
        }

        @Override
        public void run() {
            if (delegate != null) {
                delegate.run();
            }
        }
    }

    private static File resolveSpoolFile() {
        File dir = spoolDirOverrideForTest;
        if (dir == null && appContext != null) {
            dir = new File(appContext.getFilesDir(), "colgram_vault");
        }
        if (dir == null) return null;
        return new File(dir, SPOOL_FILE_NAME);
    }

    private static String b64Field(String s) {
        if (s == null || s.isEmpty()) return "";
        return ColgramBase64.encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String unb64Field(String encoded) {
        if (encoded == null || encoded.isEmpty()) return "";
        try {
            byte[] raw = ColgramBase64.decode(encoded);
            return raw != null ? new String(raw, java.nio.charset.StandardCharsets.UTF_8) : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String formatEditSpoolLine(int acc, long dialogId, int messageId,
                                              String prevText, String prevEnt, long ts) {
        return "EDIT\t" + acc + '\t' + dialogId + '\t' + messageId + '\t' + ts + '\t'
                + b64Field(prevText) + '\t' + b64Field(prevEnt);
    }

    private static String formatMediaSpoolLine(int acc, long dialogId, int messageId, int mediaType,
                                               String sourcePath, String fileName, long fileSize,
                                               String mimeType, long remoteId, long ts, String mediaTlB64) {
        return "MEDIA\t" + acc + '\t' + dialogId + '\t' + messageId + '\t' + mediaType + '\t'
                + b64Field(sourcePath) + '\t' + b64Field(fileName) + '\t' + fileSize + '\t'
                + b64Field(mimeType) + '\t' + remoteId + '\t' + ts + '\t' + b64Field(mediaTlB64);
    }

    private static String formatProfileSpoolLine(int acc, long peerId, String name, String username,
                                                 String about, long photoId, long ts) {
        return "PROFILE\t" + acc + '\t' + peerId + '\t' + ts + '\t'
                + b64Field(name) + '\t' + b64Field(username) + '\t' + b64Field(about) + '\t' + photoId;
    }

    private static String formatDeleteMsgSpoolLine(int acc, long dialogId, int messageId, String livePath) {
        return "DEL_MSG\t" + acc + '\t' + dialogId + '\t' + messageId + '\t' + b64Field(livePath);
    }

    private static String formatDeleteBatchSpoolLine(int acc, long dialogId,
                                                     java.util.List<Integer> messageIds,
                                                     String[] livePaths) {
        StringBuilder ids = new StringBuilder(messageIds.size() * 8);
        StringBuilder paths = new StringBuilder();
        boolean first = true;
        for (int i = 0, n = messageIds.size(); i < n; i++) {
            Integer midObj = messageIds.get(i);
            if (midObj == null) continue;
            if (!first) {
                ids.append(',');
                paths.append(',');
            }
            first = false;
            ids.append(midObj.intValue());
            String lp = (livePaths != null && i < livePaths.length) ? livePaths[i] : null;
            paths.append(b64Field(lp));
        }
        return "DEL_BATCH\t" + acc + '\t' + dialogId + '\t' + ids + '\t' + paths;
    }

    private static String formatDeleteDialogSpoolLine(int acc, long dialogId, String title) {
        return "DEL_DLG\t" + acc + '\t' + dialogId + '\t' + b64Field(title);
    }

    private static boolean enqueueSpoolTaskAsync(SpoolableTask task) {
        if (task == null) return false;
        return enqueueSpoolSupplierAsync(task::resolveSpoolLine);
    }

    private static boolean enqueueSpoolLineAsync(String line) {
        if (line == null || line.isEmpty()) return false;
        return enqueueSpoolSupplierAsync(() -> line);
    }

    private static boolean enqueueSpoolSupplierAsync(java.util.function.Supplier<String> supplier) {
        if (supplier == null) return false;
        int cur = pendingSpoolCount.incrementAndGet();
        if (cur > MAX_PENDING_SPOOL_LINES) {
            pendingSpoolCount.decrementAndGet();
            return false;
        }
        pendingSpoolQueue.add(supplier);
        schedulePendingSpoolFlush();
        return true;
    }

    private static void schedulePendingSpoolFlush() {
        if (!spoolFlushScheduled.compareAndSet(false, true)) return;
        try {
            getSpoolWriterExecutor().execute(ColgramHookHandler::flushPendingSpoolBatchOnWriter);
        } catch (Throwable t) {
            spoolFlushScheduled.set(false);
            ColgramCrashGuard.recordNonFatal("spool_flush_sched", t);
        }
    }

    private static void flushPendingSpoolBatchOnWriter() {
        try {
            File f = resolveSpoolFile();
            if (f == null) {
                // No destination file configured yet; drain bounded queue to avoid leak.
                while (pendingSpoolQueue.poll() != null) {
                    pendingSpoolCount.decrementAndGet();
                }
                return;
            }
            java.util.ArrayList<String> lines = new java.util.ArrayList<>(64);
            while (lines.size() < 256) {
                java.util.function.Supplier<String> sup = pendingSpoolQueue.poll();
                if (sup == null) break;
                pendingSpoolCount.decrementAndGet();
                try {
                    String line = sup.get();
                    if (line != null && !line.isEmpty()) {
                        lines.add(line);
                    }
                } catch (Throwable ignored) {}
            }
            if (!lines.isEmpty()) {
                appendSpoolLinesBatchDisk(f, lines);
            }
        } finally {
            spoolFlushScheduled.set(false);
            if (!pendingSpoolQueue.isEmpty()) {
                schedulePendingSpoolFlush();
            }
        }
    }

    private static int appendSpoolLinesBatchDisk(File f, java.util.List<String> lines) {
        if (f == null || lines == null || lines.isEmpty()) return 0;
        synchronized (SPOOL_IO_LOCK) {
            try {
                File parent = f.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                long currentLen = f.isFile() ? f.length() : 0L;
                if (currentLen >= MAX_SPOOL_FILE_BYTES) {
                    return 0;
                }
                int written = 0;
                try (java.io.BufferedOutputStream bos = new java.io.BufferedOutputStream(
                        new java.io.FileOutputStream(f, true), 16384)) {
                    for (int i = 0, n = lines.size(); i < n; i++) {
                        String line = lines.get(i);
                        if (line == null || line.isEmpty()) continue;
                        byte[] bytes = line.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        if (currentLen + bytes.length + 1L > MAX_SPOOL_FILE_BYTES) {
                            break;
                        }
                        bos.write(bytes);
                        bos.write('\n');
                        currentLen += bytes.length + 1L;
                        written++;
                    }
                    bos.flush();
                }
                if (written > 0) {
                    spooledTasksCount.addAndGet(written);
                }
                return written;
            } catch (Throwable t) {
                ColgramCrashGuard.recordNonFatal("spool_append_batch", t);
                return 0;
            }
        }
    }

    private static boolean appendSpoolLine(String line) {
        if (line == null || line.isEmpty()) return false;
        // NEVER perform synchronous disk I/O on the main/UI thread.
        if (isMainThreadSafe()) {
            return enqueueSpoolLineAsync(line);
        }
        File f = resolveSpoolFile();
        if (f == null) return false;
        syncSpoolWritesCountForTest.incrementAndGet();
        return appendSpoolLinesBatchDisk(f, java.util.Collections.singletonList(line)) > 0;
    }

    /** Drains persisted overflow edit/media/profile tasks off-thread on startup or when queues go idle. */
    public static void drainPersistentSpoolAsync() {
        File f = resolveSpoolFile();
        if (f == null || !f.isFile() || f.length() <= 0L) return;
        hookIoExecutor.execute(() -> drainPersistentSpoolSync(appContext, f.getParentFile()));
    }

    public static int drainPersistentSpoolSync(Context ctx, File spoolDir) {
        if (!spoolDrainRunning.compareAndSet(false, true)) return 0;
        try {
            File dir = spoolDir != null ? spoolDir
                    : (spoolDirOverrideForTest != null ? spoolDirOverrideForTest
                    : (ctx != null ? new File(ctx.getFilesDir(), "colgram_vault") : null));
            if (dir == null) return 0;
            File spool = new File(dir, SPOOL_FILE_NAME);
            File draining = new File(dir, SPOOL_FILE_NAME + ".draining");
            synchronized (SPOOL_IO_LOCK) {
                if (!draining.isFile()) {
                    if (!spool.isFile() || spool.length() <= 0L) {
                        return 0;
                    }
                    if (!spool.renameTo(draining)) {
                        return 0;
                    }
                }
            }
            int replayed = 0;
            ColgramDatabase db = ctx != null ? ColgramDatabase.getInstance(ctx) : null;
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(draining), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    if (replaySpoolLine(ctx, db, line)) {
                        replayed++;
                    }
                }
            } catch (Throwable t) {
                ColgramCrashGuard.recordNonFatal("spool_drain_read", t);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                draining.delete();
            }
            return replayed;
        } finally {
            spoolDrainRunning.set(false);
        }
    }

    private static boolean replaySpoolLine(Context ctx, ColgramDatabase db, String line) {
        try {
            String[] p = line.split("\t", -1);
            if (p.length < 2) return false;
            String kind = p[0];
            if ("EDIT".equals(kind) && p.length >= 7) {
                int acc = Integer.parseInt(p[1]);
                long did = Long.parseLong(p[2]);
                int mid = Integer.parseInt(p[3]);
                long ts = Long.parseLong(p[4]);
                String prevText = unb64Field(p[5]);
                String prevEnt = unb64Field(p[6]);
                if (db != null) {
                    db.saveMessageEdit(acc, did, mid, prevText, prevEnt.isEmpty() ? null : prevEnt, ts);
                }
                return true;
            } else if ("MEDIA".equals(kind) && p.length >= 12) {
                int acc = Integer.parseInt(p[1]);
                long did = Long.parseLong(p[2]);
                int mid = Integer.parseInt(p[3]);
                int mType = Integer.parseInt(p[4]);
                String srcPath = unb64Field(p[5]);
                String fileName = unb64Field(p[6]);
                long fileSize = Long.parseLong(p[7]);
                String mimeType = unb64Field(p[8]);
                long remoteId = Long.parseLong(p[9]);
                long ts = Long.parseLong(p[10]);
                String tlB64 = unb64Field(p[11]);
                String copied = (!srcPath.isEmpty() && ctx != null)
                        ? colgramCopyRevisionFile(srcPath, fileName) : null;
                String finalPath = copied != null ? copied : (srcPath.isEmpty() ? null : srcPath);
                if (finalPath != null && !finalPath.isEmpty()) {
                    ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, did, mid, finalPath);
                }
                if (db != null) {
                    db.saveMediaRevision(acc, did, mid, mType, finalPath, fileName, fileSize,
                            mimeType, remoteId, ts, tlB64.isEmpty() ? null : tlB64, copied != null);
                }
                return true;
            } else if ("PROFILE".equals(kind) && p.length >= 8) {
                int acc = Integer.parseInt(p[1]);
                long peerId = Long.parseLong(p[2]);
                long ts = Long.parseLong(p[3]);
                String name = unb64Field(p[4]);
                String username = unb64Field(p[5]);
                String about = unb64Field(p[6]);
                long photoId = Long.parseLong(p[7]);
                if (db != null) {
                    db.recordPeerProfileSnapshot(acc, peerId, name, username, about, photoId, ts);
                }
                return true;
            } else if ("DEL_MSG".equals(kind) && p.length >= 5) {
                int acc = Integer.parseInt(p[1]);
                long did = Long.parseLong(p[2]);
                int mid = Integer.parseInt(p[3]);
                if (!isValidMessageIdForDialog(did, mid) || isForcePurged(acc, did, mid)) {
                    return true;
                }
                String livePath = unb64Field(p[4]);
                if (db != null) {
                    db.markMessageDeletedDiskOnly(acc, did, mid);
                }
                promoteDeletedMessageMediaNow(ctx, db, acc, did, mid, livePath.isEmpty() ? null : livePath);
                return true;
            } else if ("DEL_BATCH".equals(kind) && p.length >= 5) {
                int acc = Integer.parseInt(p[1]);
                long did = Long.parseLong(p[2]);
                if (did == 0L || p[3].isEmpty()) return false;
                String[] idParts = p[3].split(",", -1);
                String[] pathParts = p[4].isEmpty() ? new String[0] : p[4].split(",", -1);
                java.util.ArrayList<Integer> ids = new java.util.ArrayList<>(idParts.length);
                java.util.ArrayList<String> paths = new java.util.ArrayList<>(idParts.length);
                for (int i = 0; i < idParts.length; i++) {
                    int mid = Integer.parseInt(idParts[i]);
                    if (!isValidMessageIdForDialog(did, mid) || isForcePurged(acc, did, mid)) {
                        continue;
                    }
                    ids.add(mid);
                    paths.add(i < pathParts.length ? unb64Field(pathParts[i]) : "");
                }
                if (!ids.isEmpty()) {
                    if (db != null) {
                        db.markMessagesDeletedDiskOnly(acc, did, ids);
                    }
                    promoteDeletedMessagesMediaNow(ctx, db, acc, did, ids, paths.toArray(new String[0]));
                }
                return true;
            } else if ("DEL_DLG".equals(kind) && p.length >= 4) {
                int acc = Integer.parseInt(p[1]);
                long did = Long.parseLong(p[2]);
                if (did == 0L) return false;
                String title = unb64Field(p[3]);
                if (db != null) {
                    db.markDialogDeletedDiskOnly(acc, did, title.isEmpty() ? null : title);
                }
                ColgramInfiniteStorage.promotePinnedDialogToPermanent(ctx, acc, did);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void setSpoolDirForTest(File dir) {
        spoolDirOverrideForTest = dir;
    }

    public static long getSpooledTasksCountForTest() {
        return spooledTasksCount.get();
    }

    static boolean spoolEditTaskForTest(int acc, long dialogId, int messageId, String prevText, String prevEnt, long ts) {
        return appendSpoolLine(formatEditSpoolLine(acc, dialogId, messageId, prevText, prevEnt, ts));
    }

    static boolean spoolMediaTaskForTest(int acc, long dialogId, int messageId, int mediaType,
                                         String srcPath, String fileName, long fileSize,
                                         String mimeType, long remoteId, long ts, String tlB64) {
        return appendSpoolLine(formatMediaSpoolLine(
                acc, dialogId, messageId, mediaType, srcPath, fileName, fileSize, mimeType, remoteId, ts, tlB64));
    }

    static int getPendingSpoolLineCountForTest() {
        File f = resolveSpoolFile();
        if (f == null || !f.isFile()) return 0;
        int lines = 0;
        synchronized (SPOOL_IO_LOCK) {
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), java.nio.charset.StandardCharsets.UTF_8))) {
                while (br.readLine() != null) lines++;
            } catch (Throwable ignored) {}
        }
        return lines;
    }

    private static java.util.concurrent.ExecutorService createIdleExpiringMediaCopyExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec = new java.util.concurrent.ThreadPoolExecutor(
                1,
                1,
                30L,
                java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(256),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                        if (overflowMediaCopyCount.get() > 0) {
                            scheduleOverflowMediaCopyDrain();
                        }
                    }, "colgram-media-copy");
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> enqueueMediaCopyOverflowWithRetry(r, ex));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static void enqueueMediaCopyOverflowWithRetry(Runnable task, java.util.concurrent.ThreadPoolExecutor ex) {
        if (task == null || ex == null || ex.isShutdown()) return;
        // Strictly non-blocking: NEVER call offer(..., 15ms) or sync disk spool on caller/UI/stageQueue/hookIoExecutor!
        int cur = overflowMediaCopyCount.incrementAndGet();
        if (cur <= MAX_OVERFLOW_MEDIA_COPY_TASKS) {
            overflowMediaCopyTasks.add(task);
            scheduleOverflowMediaCopyDrain(50L);
        } else {
            overflowMediaCopyCount.decrementAndGet();
            if (task instanceof SpoolableTask && enqueueSpoolTaskAsync((SpoolableTask) task)) {
                return;
            }
            droppedMediaCopyTasksCount.incrementAndGet();
            ColgramCrashGuard.recordNonFatal("media_copy_queue_full",
                    new java.util.concurrent.RejectedExecutionException("mediaCopyExecutor + overflow buffer full"));
        }
    }

    private static void scheduleOverflowMediaCopyDrain() {
        scheduleOverflowMediaCopyDrain(50L);
    }

    private static void scheduleOverflowMediaCopyDrain(long delayMs) {
        if (!overflowMediaCopyDrainScheduled.compareAndSet(false, true)) return;
        try {
            hookIoExecutor.schedule(() -> {
                overflowMediaCopyDrainScheduled.set(false);
                java.util.concurrent.ThreadPoolExecutor tpe =
                        (mediaCopyExecutor instanceof java.util.concurrent.ThreadPoolExecutor)
                                ? (java.util.concurrent.ThreadPoolExecutor) mediaCopyExecutor : null;
                if (tpe == null || tpe.isShutdown()) return;
                int remaining = tpe.getQueue().remainingCapacity();
                if (remaining <= 0) {
                    if (overflowMediaCopyCount.get() > 0) {
                        scheduleOverflowMediaCopyDrain(100L);
                    }
                    return;
                }
                int limit = Math.min(32, remaining);
                int drained = 0;
                boolean backedOff = false;
                while (drained < limit) {
                    if (tpe.getQueue().remainingCapacity() <= 0) {
                        backedOff = true;
                        break;
                    }
                    Runnable next = overflowMediaCopyTasks.poll();
                    if (next == null) break;
                    overflowMediaCopyCount.decrementAndGet();
                    if (tpe.getQueue().offer(next)) {
                        try {
                            tpe.prestartCoreThread();
                        } catch (Throwable ignored) {}
                        drained++;
                    } else {
                        int cur = overflowMediaCopyCount.incrementAndGet();
                        if (cur <= MAX_OVERFLOW_MEDIA_COPY_TASKS) {
                            overflowMediaCopyTasks.add(next);
                        } else {
                            overflowMediaCopyCount.decrementAndGet();
                            if (next instanceof SpoolableTask) {
                                enqueueSpoolTaskAsync((SpoolableTask) next);
                            } else {
                                droppedMediaCopyTasksCount.incrementAndGet();
                            }
                        }
                        backedOff = true;
                        break;
                    }
                }
                if (overflowMediaCopyCount.get() > 0) {
                    scheduleOverflowMediaCopyDrain(backedOff ? 100L : 50L);
                } else {
                    drainPersistentSpoolAsync();
                }
            }, Math.max(25L, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            overflowMediaCopyDrainScheduled.set(false);
            ColgramCrashGuard.recordNonFatal("media_copy_drain_sched", t);
        }
    }

    public static long getDroppedMediaCopyTasksCountForTest() {
        return droppedMediaCopyTasksCount.get();
    }

    private static java.util.concurrent.ExecutorService createIdleExpiringEditExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec = new java.util.concurrent.ThreadPoolExecutor(
                1,
                1,
                30L,
                java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(1024),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                        if (overflowEditCount.get() > 0) {
                            scheduleOverflowEditDrain();
                        }
                    }, "colgram-edit-history");
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> enqueueEditOverflowWithRetry(r, ex));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static void enqueueEditOverflowWithRetry(Runnable task, java.util.concurrent.ThreadPoolExecutor ex) {
        if (task == null || ex == null || ex.isShutdown()) return;
        // Strictly non-blocking: NEVER call offer(..., 15ms) or sync disk spool on caller/UI/stageQueue/hookIoExecutor!
        int cur = overflowEditCount.incrementAndGet();
        if (cur <= MAX_OVERFLOW_EDIT_TASKS) {
            overflowEditTasks.add(task);
            scheduleOverflowEditDrain(50L);
        } else {
            overflowEditCount.decrementAndGet();
            if (task instanceof SpoolableTask && enqueueSpoolTaskAsync((SpoolableTask) task)) {
                return;
            }
            droppedEditTasksCount.incrementAndGet();
            ColgramCrashGuard.recordNonFatal("edit_history_overflow",
                    new java.util.concurrent.RejectedExecutionException("editHistoryExecutor + overflow buffer full"));
        }
    }

    private static void scheduleOverflowEditDrain() {
        scheduleOverflowEditDrain(50L);
    }

    private static void scheduleOverflowEditDrain(long delayMs) {
        if (!overflowDrainScheduled.compareAndSet(false, true)) return;
        try {
            hookIoExecutor.schedule(() -> {
                overflowDrainScheduled.set(false);
                java.util.concurrent.ThreadPoolExecutor tpe =
                        (editHistoryExecutor instanceof java.util.concurrent.ThreadPoolExecutor)
                                ? (java.util.concurrent.ThreadPoolExecutor) editHistoryExecutor : null;
                if (tpe == null || tpe.isShutdown()) return;
                int remaining = tpe.getQueue().remainingCapacity();
                if (remaining <= 0) {
                    if (overflowEditCount.get() > 0) {
                        scheduleOverflowEditDrain(100L);
                    }
                    return;
                }
                int limit = Math.min(32, remaining);
                int drained = 0;
                boolean backedOff = false;
                while (drained < limit) {
                    if (tpe.getQueue().remainingCapacity() <= 0) {
                        backedOff = true;
                        break;
                    }
                    Runnable next = overflowEditTasks.poll();
                    if (next == null) break;
                    overflowEditCount.decrementAndGet();
                    if (tpe.getQueue().offer(next)) {
                        try {
                            tpe.prestartCoreThread();
                        } catch (Throwable ignored) {}
                        drained++;
                    } else {
                        int cur = overflowEditCount.incrementAndGet();
                        if (cur <= MAX_OVERFLOW_EDIT_TASKS) {
                            overflowEditTasks.add(next);
                        } else {
                            overflowEditCount.decrementAndGet();
                            if (next instanceof SpoolableTask) {
                                enqueueSpoolTaskAsync((SpoolableTask) next);
                            } else {
                                droppedEditTasksCount.incrementAndGet();
                            }
                        }
                        backedOff = true;
                        break;
                    }
                }
                if (overflowEditCount.get() > 0) {
                    scheduleOverflowEditDrain(backedOff ? 100L : 50L);
                } else {
                    drainPersistentSpoolAsync();
                }
            }, Math.max(25L, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            overflowDrainScheduled.set(false);
            ColgramCrashGuard.recordNonFatal("edit_history_drain_sched", t);
        }
    }

    public static long getDroppedEditTasksCountForTest() {
        return droppedEditTasksCount.get();
    }

    static long getSyncSpoolWritesCountForTest() {
        return syncSpoolWritesCountForTest.get();
    }

    static void invokeEditOverflowForTest(Runnable task, java.util.concurrent.ThreadPoolExecutor fullExecutor) {
        enqueueEditOverflowWithRetry(task, fullExecutor);
    }

    static void invokeMediaCopyOverflowForTest(Runnable task, java.util.concurrent.ThreadPoolExecutor fullExecutor) {
        enqueueMediaCopyOverflowWithRetry(task, fullExecutor);
    }

    static int getOverflowEditCountForTest() {
        return overflowEditCount.get();
    }

    static int getOverflowMediaCopyCountForTest() {
        return overflowMediaCopyCount.get();
    }

    static void clearOverflowQueuesForTest() {
        while (overflowEditTasks.poll() != null) {
            overflowEditCount.decrementAndGet();
        }
        overflowEditCount.set(0);
        overflowDrainScheduled.set(false);
        while (overflowMediaCopyTasks.poll() != null) {
            overflowMediaCopyCount.decrementAndGet();
        }
        overflowMediaCopyCount.set(0);
        overflowMediaCopyDrainScheduled.set(false);
        while (pendingSpoolQueue.poll() != null) {
            pendingSpoolCount.decrementAndGet();
        }
        pendingSpoolCount.set(0);
        spoolFlushScheduled.set(false);
        syncSpoolWritesCountForTest.set(0L);
    }

    /**
     * Built-in keyword alerts (was plugins/keyword_alerts.py).
     *
     * A keyword configured in settings that shows up in any message raises a heads-up
     * notification-style toast with the dialog it came from. Outgoing messages are skipped:
     * the point is to catch other people talking about the things you watch for.
     */
    static boolean shouldDispatchKeywordAlert(int account, long selfUserId, String text, boolean isOut) {
        if (isOut || !ColgramConfig.isKeywordAlertsEnabled()) return false;
        int acct = resolveAccountOrSelected(account);
        if (!ColgramNotificationPrefs.shouldAllowAccountNotifications(acct, resolveSelectedAccount(), selfUserId)) {
            return false;
        }
        return ColgramConfig.keywordAlertMatches(text);
    }

    private static void colgramKeywordAlerts(int account, long preResolvedSelfUserId, long dialogId, String text, boolean isOut) {
        if (isOut || text == null || text.isEmpty() || !ColgramConfig.isKeywordAlertsEnabled()) return;
        final int acct = resolveAccountOrSelected(account);
        final long selfUserId = preResolvedSelfUserId > 0L ? preResolvedSelfUserId : resolveSelfUserId(acct);
        if (!ColgramNotificationPrefs.shouldAllowAccountNotifications(acct, resolveSelectedAccount(), selfUserId)) {
            return;
        }
        if (!ColgramConfig.keywordAlertMatches(text)) return;
        final String message = text;
        final long dialog = dialogId;
        hookIoExecutor.execute(() -> {
            String title = "🔔 Ключевое слово";
            String who = Long.toString(dialog);
            try {
                String[] cachedTitle = new String[1];
                resolveDialogFlagsAndTitle(acct, dialog, cachedTitle, true);
                if (cachedTitle[0] != null && !cachedTitle[0].isEmpty()) {
                    who = cachedTitle[0];
                } else {
                    initMessagesHandles();
                    initTlHandles();
                    if (cachedMcGetInstanceMethod != null) {
                        Object mc = cachedMcGetInstanceMethod.invoke(null, acct);
                        if (mc != null) {
                            if (dialog > 0 && cachedMcGetUserMethod != null) {
                                Object user = cachedMcGetUserMethod.invoke(mc, dialog);
                                if (user != null && cachedUserFirstNameField != null && cachedUserUsernameField != null) {
                                    who = (String) firstNonNull(
                                            cachedUserFirstNameField.get(user),
                                            cachedUserUsernameField.get(user),
                                            "чат " + dialog);
                                }
                            } else if (dialog <= 0 && cachedMcGetChatMethod != null) {
                                Object chat = cachedMcGetChatMethod.invoke(mc, -dialog);
                                if (chat != null && cachedChatTitleField != null) {
                                    who = String.valueOf(cachedChatTitleField.get(chat));
                                }
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                who = Long.toString(dialog);
            }
            String body = who + ": " + (message.length() > 120 ? message.substring(0, 120) + "…" : message);
            final String line = title + "\n" + body;
            android.os.Handler h = getMainHandlerSafe();
            if (h != null) {
                h.post(() -> {
                    try {
                        android.content.Context ctx = appContext;
                        if (ctx == null) return;
                        android.widget.Toast.makeText(ctx, line, android.widget.Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {}
                });
            }
        });
    }

    private static Object firstNonNull(Object... values) {
        for (Object v : values) {
            if (v != null && !String.valueOf(v).isEmpty()) return v;
        }
        return null;
    }

    /** One buffered JSONL writer for the built-in message log with coalesced batch draining. */
    private static final class PendingMessageLogEntry {
        final int acc;
        final long dialogId;
        final int msgId;
        final String text;
        final boolean isOut;
        final long tsSec;

        PendingMessageLogEntry(int acc, long dialogId, int msgId, String text, boolean isOut, long tsSec) {
            this.acc = acc;
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.text = text;
            this.isOut = isOut;
            this.tsSec = tsSec;
        }
    }

    private static final int MAX_PENDING_MESSAGE_LOGS = 1024;
    private static final java.util.concurrent.ConcurrentLinkedQueue<PendingMessageLogEntry> pendingMessageLogs =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger pendingMessageLogCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean messageLogDrainScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Object messageLogLock = new Object();
    private static java.io.BufferedWriter messageLogWriter = null;
    private static File messageLogFile = null;
    private static int messageLogPendingWrites = 0;
    private static int messageLogTotalWrites = 0;
    private static long messageLogLastFlushMs = 0L;
    private static java.util.concurrent.ScheduledFuture<?> messageLogFlushTask = null;

    private static void closeMessageLogWriterLocked() {
        if (messageLogWriter != null) {
            try { messageLogWriter.close(); } catch (Throwable ignored) {}
            messageLogWriter = null;
        }
        messageLogPendingWrites = 0;
    }

    private static void flushMessageLogSafe() {
        synchronized (messageLogLock) {
            messageLogFlushTask = null;
            if (messageLogWriter != null && messageLogPendingWrites > 0) {
                try {
                    messageLogWriter.flush();
                    messageLogPendingWrites = 0;
                    messageLogLastFlushMs = System.currentTimeMillis();
                } catch (Throwable ignored) {
                    closeMessageLogWriterLocked();
                }
            }
        }
    }

    private static void writeJsonEscapedLog(java.io.BufferedWriter out, String raw) throws java.io.IOException {
        if (raw == null || raw.isEmpty()) return;
        int len = raw.length();
        int segStart = 0;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '\\' || c == '"' || c == '\n' || c == '\r' || c == '\t' || c < 0x20) {
                if (i > segStart) {
                    out.write(raw, segStart, i - segStart);
                }
                if (c == '\\') out.write("\\\\");
                else if (c == '"') out.write("\\\"");
                else if (c == '\n') out.write("\\n");
                else if (c == '\r') out.write("\\r");
                else if (c == '\t') out.write("\\t");
                else {
                    out.write("\\u00");
                    out.write(Character.forDigit((c >>> 4) & 0xF, 16));
                    out.write(Character.forDigit(c & 0xF, 16));
                }
                segStart = i + 1;
            }
        }
        if (segStart < len) {
            out.write(raw, segStart, len - segStart);
        }
    }

    /**
     * Built-in message log (was plugins/message_logger.py).
     *
     * Coalesces entries in a bounded queue off caller/storageQueue threads (zero caller-thread JSON escaping
     * or per-message Runnable churn) and drains them in batches onto {@code hookIoExecutor}.
     */
    private static void colgramMessageLog(int account, long dialogId, int messageId, String text, boolean isOut) {
        if (!ColgramConfig.isMessageLoggerEnabled() || appContext == null) return;
        int cur = pendingMessageLogCount.incrementAndGet();
        if (cur > MAX_PENDING_MESSAGE_LOGS) {
            pendingMessageLogCount.decrementAndGet();
            return;
        }
        pendingMessageLogs.add(new PendingMessageLogEntry(
                account, dialogId, messageId, text, isOut, System.currentTimeMillis() / 1000L));
        if (messageLogDrainScheduled.compareAndSet(false, true)) {
            long delayMs = cur >= 32 ? 0L : 250L;
            try {
                if (delayMs == 0L) {
                    hookIoExecutor.execute(ColgramHookHandler::drainMessageLogBatchOnHookIo);
                } else {
                    hookIoExecutor.schedule(
                            ColgramHookHandler::drainMessageLogBatchOnHookIo,
                            delayMs,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                }
            } catch (Throwable ignored) {
                messageLogDrainScheduled.set(false);
            }
        }
    }

    private static void drainMessageLogBatchOnHookIo() {
        try {
            Context ctx = appContext;
            if (ctx == null) {
                while (pendingMessageLogs.poll() != null) {
                    pendingMessageLogCount.decrementAndGet();
                }
                return;
            }
            synchronized (messageLogLock) {
                try {
                    if (messageLogFile == null) {
                        java.io.File dir = new java.io.File(ctx.getFilesDir(), "Colgram");
                        if (!dir.exists()) dir.mkdirs();
                        messageLogFile = new java.io.File(dir, "messages_log.jsonl");
                    } else if (messageLogWriter != null && (messageLogTotalWrites & 63) == 0 && !messageLogFile.exists()) {
                        closeMessageLogWriterLocked();
                    }
                    if (messageLogFile.isFile()
                            && messageLogFile.length() >= ColgramStorageCapEnforcer.MESSAGES_LOG_ROTATE_BYTES) {
                        closeMessageLogWriterLocked();
                        ColgramStorageCapEnforcer.rotateMessagesLogIfNeeded(messageLogFile.getParentFile());
                    }
                    if (messageLogWriter == null) {
                        java.io.File parent = messageLogFile.getParentFile();
                        if (parent != null && !parent.exists()) parent.mkdirs();
                        messageLogWriter = new java.io.BufferedWriter(
                                new java.io.OutputStreamWriter(
                                        new java.io.FileOutputStream(messageLogFile, true),
                                        java.nio.charset.StandardCharsets.UTF_8),
                                8192);
                    }
                    int written = 0;
                    while (written < 256) {
                        PendingMessageLogEntry e = pendingMessageLogs.poll();
                        if (e == null) break;
                        pendingMessageLogCount.decrementAndGet();
                        messageLogWriter.write("{\"ts\":");
                        messageLogWriter.write(Long.toString(e.tsSec));
                        messageLogWriter.write(",\"account\":");
                        messageLogWriter.write(Integer.toString(e.acc));
                        messageLogWriter.write(",\"dialog\":");
                        messageLogWriter.write(Long.toString(e.dialogId));
                        messageLogWriter.write(",\"id\":");
                        messageLogWriter.write(Integer.toString(e.msgId));
                        messageLogWriter.write(",\"out\":");
                        messageLogWriter.write(Boolean.toString(e.isOut));
                        messageLogWriter.write(",\"text\":\"");
                        writeJsonEscapedLog(messageLogWriter, e.text);
                        messageLogWriter.write("\"}\n");
                        messageLogPendingWrites++;
                        messageLogTotalWrites++;
                        written++;
                    }
                    long now = System.currentTimeMillis();
                    if (messageLogPendingWrites >= 16 || (now - messageLogLastFlushMs) >= 2000L) {
                        messageLogWriter.flush();
                        messageLogPendingWrites = 0;
                        messageLogLastFlushMs = now;
                        if (messageLogFlushTask != null) {
                            messageLogFlushTask.cancel(false);
                            messageLogFlushTask = null;
                        }
                    } else if (messageLogPendingWrites > 0 && (messageLogFlushTask == null || messageLogFlushTask.isDone())) {
                        messageLogFlushTask = hookIoExecutor.schedule(
                                ColgramHookHandler::flushMessageLogSafe,
                                2000L,
                                java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                } catch (Throwable ignored) {
                    closeMessageLogWriterLocked();
                }
            }
        } finally {
            messageLogDrainScheduled.set(false);
            if (!pendingMessageLogs.isEmpty() && messageLogDrainScheduled.compareAndSet(false, true)) {
                try {
                    hookIoExecutor.schedule(
                            ColgramHookHandler::drainMessageLogBatchOnHookIo,
                            100L,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {
                    messageLogDrainScheduled.set(false);
                }
            }
        }
    }

    /**
     * Native auto-reply: answer an inbound message with the configured text.
     *
     * It rides the same dispatch that feeds plugins, so it sees exactly the messages a plugin
     * would, and the dedupe above guarantees one answer per arrival. The cooldown is what keeps
     * this from becoming a spam cannon in a busy chat: five minutes per dialog by default.
     */
    private static void colgramAutoReply(int accountArg, long preResolvedSelfUserId, long dialogId, long senderId) {
        if (!ColgramConfig.isAutoReplyEnabled()) return;
        if (dialogId < 0L && !ColgramConfig.isAutoReplyInGroups()) return;
        final int account = resolveAccountOrSelected(accountArg);
        final long selfUserId = preResolvedSelfUserId > 0L ? preResolvedSelfUserId : resolveSelfUserId(account);
        if (selfUserId <= 0L || dialogId == selfUserId || (senderId != 0L && senderId == selfUserId)) {
            return;
        }
        final long now = System.currentTimeMillis();
        final String arKey = account + ":" + dialogId;
        final int cooldownSec = ColgramConfig.getAutoReplyCooldownSec();
        final long cooldownMs = Math.max(0L, (long) cooldownSec * 1000L);
        // Fast cooldown bail-out BEFORE MessagesController reflection and Calendar allocation!
        if (cooldownMs > 0L) {
            synchronized (colgramAutoReplyAt) {
                Long prev = colgramAutoReplyAt.get(arKey);
                if (prev != null && (now - prev.longValue()) < cooldownMs) {
                    return;
                }
            }
        }
        boolean isBotPeer = false;
        boolean isChannel = false;
        boolean isContact = false;
        String peerName = "";
        String peerUsername = "";

        if (dialogId < 0L) {
            String[] cachedTitle = new String[1];
            int flags = resolveDialogFlagsAndTitle(account, dialogId, cachedTitle, true);
            if ((flags & DLG_FLAG_BROADCAST_CHANNEL) != 0) {
                return;
            }
            if (cachedTitle[0] != null) {
                peerName = cachedTitle[0];
            }
        } else {
            try {
                initMessagesHandles();
                initTlHandles();
                Object mc = cachedMcGetInstanceMethod != null ? cachedMcGetInstanceMethod.invoke(null, account) : null;
                if (mc != null && cachedMcGetUserMethod != null) {
                    Object user = cachedMcGetUserMethod.invoke(mc, dialogId);
                    if (user != null) {
                        if (cachedUserBotField != null) {
                            isBotPeer = cachedUserBotField.getBoolean(user);
                        }
                        if (isBotPeer && !ColgramConfig.isAutoReplyToBots()) {
                            return;
                        }
                        Object fn = cachedUserFirstNameField != null ? cachedUserFirstNameField.get(user) : null;
                        Object ln = cachedUserLastNameField != null ? cachedUserLastNameField.get(user) : null;
                        Object un = cachedUserUsernameField != null ? cachedUserUsernameField.get(user) : null;
                        StringBuilder sb = new StringBuilder();
                        if (fn != null) sb.append(fn);
                        if (ln != null && !String.valueOf(ln).isEmpty()) {
                            if (sb.length() > 0) sb.append(' ');
                            sb.append(ln);
                        }
                        peerName = sb.toString();
                        peerUsername = un != null ? String.valueOf(un) : "";
                    }
                    isContact = isTelegramContact(account, dialogId);
                }
            } catch (Throwable ignored) {}
        }

        java.util.Calendar cal = java.util.Calendar.getInstance();
        int hour = cal.get(java.util.Calendar.HOUR_OF_DAY);
        int minute = cal.get(java.util.Calendar.MINUTE);
        int nowMin = hour * 60 + minute;

        String rawTemplate = ColgramAutoReplyPolicy.selectReplyText(
                ColgramConfig.isAutoReplyScheduleEnabled(),
                ColgramConfig.isAutoReplyOnlyWhenAway(),
                ColgramConfig.getAutoReplyStartMin(),
                ColgramConfig.getAutoReplyEndMin(),
                nowMin,
                ColgramConfig.getAutoReplyText(),
                ColgramConfig.getAutoReplyAwayText());
        if (rawTemplate == null || rawTemplate.trim().isEmpty()) {
            return;
        }

        synchronized (colgramAutoReplyAt) {
            long last = 0L;
            Long prev = colgramAutoReplyAt.get(arKey);
            if (prev != null) {
                last = prev;
            }
            if (!ColgramAutoReplyPolicy.shouldReply(
                    ColgramConfig.isAutoReplyEnabled(),
                    dialogId,
                    selfUserId,
                    false,
                    isBotPeer,
                    ColgramConfig.isAutoReplyToBots(),
                    isChannel,
                    ColgramConfig.isAutoReplyInGroups(),
                    isContact,
                    ColgramConfig.getAutoReplyAudience(),
                    ColgramConfig.getAutoReplyBlacklist(),
                    now,
                    last,
                    cooldownSec)) {
                return;
            }
            colgramAutoReplyAt.put(arKey, now);
            pruneAutoReplyCooldownMapLocked(now, cooldownMs);
        }
        final int targetAccount = account;
        final String finalText = ColgramAutoReplyPolicy.renderTemplate(rawTemplate, peerName, peerUsername, hour, minute);
        hookIoExecutor.execute(() -> ColgramPythonEngine.sendMessage(targetAccount, dialogId, finalText));
    }

    static void pruneAutoReplyCooldownMapLocked(long nowMs, long cooldownMs) {
        if (colgramAutoReplyAt.size() <= MAX_AUTO_REPLY_ENTRIES) {
            return;
        }
        if (cooldownMs > 0L) {
            java.util.Iterator<java.util.Map.Entry<String, Long>> it = colgramAutoReplyAt.entrySet().iterator();
            while (it.hasNext() && colgramAutoReplyAt.size() > MAX_AUTO_REPLY_ENTRIES) {
                java.util.Map.Entry<String, Long> e = it.next();
                Long ts = e.getValue();
                if (ts == null || (nowMs - ts) >= cooldownMs) {
                    it.remove();
                }
            }
        }
        java.util.Iterator<java.util.Map.Entry<String, Long>> eldestIt = colgramAutoReplyAt.entrySet().iterator();
        while (eldestIt.hasNext() && colgramAutoReplyAt.size() > MAX_AUTO_REPLY_ENTRIES) {
            eldestIt.next();
            eldestIt.remove();
        }
    }

    /** Zero-allocation bounded 512-slot (128x4) primitive dedupe table for inbound dispatches. */
    private static final int DISPATCH_DEDUPE_SETS = 128;
    private static final int DISPATCH_DEDUPE_WAYS = 4;
    private static final int DISPATCH_DEDUPE_SLOTS = DISPATCH_DEDUPE_SETS * DISPATCH_DEDUPE_WAYS;
    private static final Object DISPATCH_DEDUPE_LOCK = new Object();
    private static final byte[] dispatchDedupeAcc = new byte[DISPATCH_DEDUPE_SLOTS];
    private static final long[] dispatchDedupeDid = new long[DISPATCH_DEDUPE_SLOTS];
    private static final int[] dispatchDedupeMid = new int[DISPATCH_DEDUPE_SLOTS];
    private static final long[] dispatchDedupeTs = new long[DISPATCH_DEDUPE_SLOTS];
    private static final long COLGRAM_DISPATCH_DEDUPE_MS = 5 * 60 * 1000L;

    static boolean colgramRememberDispatch(int account, long dialogId, int messageId) {
        long now = System.currentTimeMillis();
        long mix = dialogId ^ ((long) messageId * 0x9E3779B97F4A7C15L) ^ ((long) account * 0xBF58476D1CE4E5B9L);
        mix ^= (mix >>> 33);
        int base = (((int) mix) & (DISPATCH_DEDUPE_SETS - 1)) * DISPATCH_DEDUPE_WAYS;
        byte accByte = (byte) account;
        synchronized (DISPATCH_DEDUPE_LOCK) {
            int oldestIdx = base;
            long oldestTs = Long.MAX_VALUE;
            for (int w = 0; w < DISPATCH_DEDUPE_WAYS; w++) {
                int idx = base + w;
                long ts = dispatchDedupeTs[idx];
                if (ts != 0L && dispatchDedupeAcc[idx] == accByte
                        && dispatchDedupeDid[idx] == dialogId
                        && dispatchDedupeMid[idx] == messageId) {
                    if ((now - ts) < COLGRAM_DISPATCH_DEDUPE_MS) {
                        return false;
                    }
                    dispatchDedupeTs[idx] = now;
                    return true;
                }
                if (ts < oldestTs) {
                    oldestTs = ts;
                    oldestIdx = idx;
                }
            }
            dispatchDedupeAcc[oldestIdx] = accByte;
            dispatchDedupeDid[oldestIdx] = dialogId;
            dispatchDedupeMid[oldestIdx] = messageId;
            dispatchDedupeTs[oldestIdx] = now;
        }
        return true;
    }

    /**
     * HOOK: Called from ConnectionsManager before native initConnection.
     * Enforces wire identity coherence via ColgramSessionHygiene / ColgramCloak.
     */
    public static Map<String, String> hookInitConnection(
            String model,
            String sysVersion,
            String appVersion,
            String lang) {
        Map<String, String> params = ColgramCloak.getCloakedConnectionParams(model, sysVersion, appVersion, lang);
        if (params != null) {
            if (params.containsKey("app_version")) {
                params.put("app_version",
                        ColgramSessionHygiene.stripColgramVersionPreservingBuild(params.get("app_version")));
            }
            if (params.containsKey("system_version")) {
                params.put("system_version",
                        ColgramSessionHygiene.normalizeAndroidSystemVersion(params.get("system_version")));
            }
        }
        return params;
    }

    /**
     * Determines whether deleted messages/history should be preserved locally for {@code dialogId}.
     * Honors the per-dialog (DM / group / channel) {@link ColgramConfig#isAllowDeleteForDialog(long)}
     * bypass toggle first (default {@code false}), and for 1-on-1 user DMs ({@code dialogId > 0L})
     * that are currently muted, honors {@link ColgramConfig#isKeepDeletedForMutedDm(long)}.
     */
    public static boolean shouldPreserveDeletedForDialog(long dialogId, boolean isDialogMuted) {
        if (dialogId == 0L || !ColgramConfig.isAntiDeleteEnabled()) {
            return false;
        }
        if (ColgramConfig.isAllowDeleteForDialog(dialogId)) {
            return false;
        }
        if (dialogId > 0L && isDialogMuted && !ColgramConfig.isKeepDeletedForMutedDm(dialogId)) {
            return false;
        }
        return true;
    }

    /**
     * HOOK: Called from MessagesController when UpdateDeleteMessages or
     * UpdateDeleteChannelMessages arrives.
     *
     * @return true if deletion should be BLOCKED (message preserved locally).
     */
    public static boolean hookShouldPreventDelete(long dialogId, int messageId) {
        return hookShouldPreventDelete(resolveSelectedAccount(), dialogId, messageId, false);
    }

    public static boolean hookShouldPreventDelete(long dialogId, int messageId, boolean isDialogMuted) {
        return hookShouldPreventDelete(resolveSelectedAccount(), dialogId, messageId, isDialogMuted);
    }

    private static boolean shouldDispatchNotificationCategory(int category) {
        return ColgramNotificationPrefs.isMasterEnabled()
                && ColgramNotificationPrefs.isCategoryEnabled(category);
    }

    private static boolean isMutedGiantChannelOrGroupWithoutMediaArchive(int acc, long dialogId) {
        if (dialogId >= 0L || isEncryptedDialogId(dialogId)) return false;
        if (ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled()) return false;
        int flags = getCachedDialogFlags(acc, dialogId);
        return (flags & DLG_FLAG_MUTED) != 0
                && (flags & (DLG_FLAG_BROADCAST_CHANNEL | DLG_FLAG_MEGAGROUP)) != 0;
    }

    private static final class PendingDeleteBatch {
        final Context ctx;
        final ColgramDatabase db;
        final int acc;
        final long dialogId;
        final java.util.ArrayList<Integer> ids = new java.util.ArrayList<>(8);
        final java.util.ArrayList<String> livePaths = new java.util.ArrayList<>(8);

        PendingDeleteBatch(Context ctx, ColgramDatabase db, int acc, long dialogId) {
            this.ctx = ctx;
            this.db = db;
            this.acc = acc;
            this.dialogId = dialogId;
        }
    }

    private static final int DELETE_MICRO_BATCH_IMMEDIATE = 32;
    private static final int MAX_PENDING_DELETE_ITEMS = 2048;
    private static final long DELETE_MICRO_BATCH_DELAY_MS = 150L;
    private static final Object PENDING_DELETE_LOCK = new Object();
    private static final java.util.LinkedHashMap<String, PendingDeleteBatch> pendingDeleteBatches =
            new java.util.LinkedHashMap<>(16);
    private static int pendingDeleteTotalItems = 0;
    private static final java.util.concurrent.atomic.AtomicBoolean deleteMicroBatchScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void enqueueDeleteTombstoneDiskFlush(Context ctx, ColgramDatabase db, int acc,
                                                        long dialogId, int messageId, String livePath) {
        PendingDeleteBatch immediateBatch = null;
        boolean overflowDirect = false;
        String key = acc + ":" + dialogId;
        synchronized (PENDING_DELETE_LOCK) {
            if (pendingDeleteTotalItems >= MAX_PENDING_DELETE_ITEMS) {
                overflowDirect = true;
            } else {
                PendingDeleteBatch b = pendingDeleteBatches.get(key);
                if (b == null) {
                    b = new PendingDeleteBatch(ctx, db, acc, dialogId);
                    pendingDeleteBatches.put(key, b);
                }
                b.ids.add(messageId);
                b.livePaths.add(livePath);
                pendingDeleteTotalItems++;
                if (b.ids.size() >= DELETE_MICRO_BATCH_IMMEDIATE) {
                    immediateBatch = pendingDeleteBatches.remove(key);
                    pendingDeleteTotalItems = Math.max(0, pendingDeleteTotalItems - immediateBatch.ids.size());
                }
            }
        }
        if (overflowDirect) {
            editHistoryExecutor.execute(new SpoolableTask(
                    () -> formatDeleteMsgSpoolLine(acc, dialogId, messageId, livePath),
                    () -> {
                        if (!isForcePurged(acc, dialogId, messageId)) {
                            db.markMessageDeletedDiskOnly(acc, dialogId, messageId);
                            promoteDeletedMessageMediaNow(ctx, db, acc, dialogId, messageId, livePath);
                        }
                    }));
            return;
        }
        if (immediateBatch != null) {
            submitPendingDeleteBatchToEditExecutor(immediateBatch);
            return;
        }
        if (deleteMicroBatchScheduled.compareAndSet(false, true)) {
            try {
                hookIoExecutor.schedule(
                        ColgramHookHandler::flushPendingDeleteBatchesToEditExecutor,
                        DELETE_MICRO_BATCH_DELAY_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                deleteMicroBatchScheduled.set(false);
                flushPendingDeleteBatchesToEditExecutor();
            }
        }
    }

    private static void flushPendingDeleteBatchesToEditExecutor() {
        java.util.ArrayList<PendingDeleteBatch> drained = null;
        synchronized (PENDING_DELETE_LOCK) {
            deleteMicroBatchScheduled.set(false);
            if (!pendingDeleteBatches.isEmpty()) {
                drained = new java.util.ArrayList<>(pendingDeleteBatches.values());
                pendingDeleteBatches.clear();
                pendingDeleteTotalItems = 0;
            }
        }
        if (drained == null) return;
        for (int i = 0, n = drained.size(); i < n; i++) {
            submitPendingDeleteBatchToEditExecutor(drained.get(i));
        }
    }

    private static void submitPendingDeleteBatchToEditExecutor(PendingDeleteBatch batch) {
        if (batch == null || batch.ids.isEmpty()) return;
        final Context ctx = batch.ctx;
        final ColgramDatabase db = batch.db;
        final int acc = batch.acc;
        final long dialogId = batch.dialogId;
        final java.util.ArrayList<Integer> idsSnapshot = batch.ids;
        final String[] pathsSnapshot = batch.livePaths.toArray(new String[0]);
        editHistoryExecutor.execute(new SpoolableTask(
                () -> formatDeleteBatchSpoolLine(acc, dialogId, idsSnapshot, pathsSnapshot),
                () -> {
                    java.util.ArrayList<Integer> remaining = new java.util.ArrayList<>(idsSnapshot.size());
                    java.util.ArrayList<String> remainingPaths = new java.util.ArrayList<>(idsSnapshot.size());
                    for (int i = 0, n = idsSnapshot.size(); i < n; i++) {
                        int mid = idsSnapshot.get(i);
                        if (!isForcePurged(acc, dialogId, mid)) {
                            remaining.add(mid);
                            remainingPaths.add(pathsSnapshot[i]);
                        }
                    }
                    if (!remaining.isEmpty()) {
                        db.markMessagesDeletedDiskOnly(acc, dialogId, remaining);
                        promoteDeletedMessagesMediaNow(ctx, db, acc, dialogId, remaining,
                                remainingPaths.toArray(new String[0]));
                    }
                }));
    }

    private static void removePendingDeleteTombstone(int acc, long dialogId, int messageId) {
        String key = acc + ":" + dialogId;
        synchronized (PENDING_DELETE_LOCK) {
            PendingDeleteBatch b = pendingDeleteBatches.get(key);
            if (b == null) return;
            for (int i = b.ids.size() - 1; i >= 0; i--) {
                if (b.ids.get(i) == messageId) {
                    b.ids.remove(i);
                    b.livePaths.remove(i);
                    pendingDeleteTotalItems = Math.max(0, pendingDeleteTotalItems - 1);
                }
            }
            if (b.ids.isEmpty()) {
                pendingDeleteBatches.remove(key);
            }
        }
    }

    public static boolean hookShouldPreventDelete(int account, long dialogId, int messageId, boolean isDialogMuted) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) {
            return false;
        }
        int acc = resolveAccountOrSelected(account);
        if (isForcePurged(acc, dialogId, messageId)) {
            unmarkMessageDeleted(acc, dialogId, messageId);
            return false;
        }
        if (!shouldPreserveDeletedForDialog(dialogId, isDialogMuted)) {
            return false;
        }

        final Context ctx = appContext;
        final String livePath = getLiveMediaPath(acc, dialogId, messageId);
        if (ctx != null) {
            final ColgramDatabase db = ColgramDatabase.getInstance(ctx);
            db.markMessageDeletedMemoryOnly(acc, dialogId, messageId);
            // Coalesce rapid single-message tombstones off UI thread AND storageQueue into batched SQLite writes!
            enqueueDeleteTombstoneDiskFlush(ctx, db, acc, dialogId, messageId, livePath);
        } else {
            promoteDeletedMessageMediaNow(null, null, acc, dialogId, messageId, livePath);
        }
        if (shouldDispatchNotificationCategory(ColgramNotificationPrefs.CAT_DELETED)) {
            try {
                DialogNotificationMeta meta = resolveDialogNotificationMeta(
                        acc, dialogId, messageId, isDialogMuted ? Boolean.TRUE : null, null, null);
                ColgramNotificationCenter.notifyDeletedMessage(
                        acc, dialogId, 1, meta.isMuted, meta.isChannel, meta.isSelfAction, meta.chatTitle, null);
            } catch (Throwable ignored) {}
        }

        // Return true to tell Telegram's storage layer NOT to delete the row
        return true;
    }

    public static boolean hookShouldPreventDelete(long dialogId, int messageId, boolean isDialogMuted,
                                                  boolean isSelfAction, String chatTitle) {
        return hookShouldPreventDelete(resolveSelectedAccount(), dialogId, messageId, isDialogMuted, isSelfAction, chatTitle);
    }

    public static boolean hookShouldPreventDelete(int account, long dialogId, int messageId, boolean isDialogMuted,
                                                  boolean isSelfAction, String chatTitle) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) {
            return false;
        }
        int acc = resolveAccountOrSelected(account);
        if (isForcePurged(acc, dialogId, messageId)) {
            unmarkMessageDeleted(acc, dialogId, messageId);
            return false;
        }
        if (!shouldPreserveDeletedForDialog(dialogId, isDialogMuted)) {
            return false;
        }
        final Context ctx = appContext;
        final String livePath = getLiveMediaPath(acc, dialogId, messageId);
        if (ctx != null) {
            final ColgramDatabase db = ColgramDatabase.getInstance(ctx);
            db.markMessageDeletedMemoryOnly(acc, dialogId, messageId);
            // Coalesce rapid single-message tombstones off UI thread AND storageQueue into batched SQLite writes!
            enqueueDeleteTombstoneDiskFlush(ctx, db, acc, dialogId, messageId, livePath);
        } else {
            promoteDeletedMessageMediaNow(null, null, acc, dialogId, messageId, livePath);
        }
        if (shouldDispatchNotificationCategory(ColgramNotificationPrefs.CAT_DELETED)) {
            try {
                DialogNotificationMeta meta = resolveDialogNotificationMeta(
                        acc, dialogId, messageId, isDialogMuted ? Boolean.TRUE : null, isSelfAction, chatTitle);
                ColgramNotificationCenter.notifyDeletedMessage(
                        acc, dialogId, 1, meta.isMuted, meta.isChannel, meta.isSelfAction, meta.chatTitle, null);
            } catch (Throwable ignored) {}
        }
        return true;
    }

    /**
     * Batched anti-delete check + tombstone write so bulk deletes/clears run in ONE SQLite transaction.
     *
     * @return set of messageIds whose deletion MUST be prevented.
     */
    public static java.util.Set<Integer> hookShouldPreventDeleteBatch(
            long dialogId, java.util.Collection<Integer> messageIds) {
        return hookShouldPreventDeleteBatch(resolveSelectedAccount(), dialogId, messageIds, false);
    }

    public static java.util.Set<Integer> hookShouldPreventDeleteBatch(
            long dialogId, java.util.Collection<Integer> messageIds, boolean isDialogMuted) {
        return hookShouldPreventDeleteBatch(resolveSelectedAccount(), dialogId, messageIds, isDialogMuted);
    }

    public static java.util.Set<Integer> hookShouldPreventDeleteBatch(
            int account, long dialogId, java.util.Collection<Integer> messageIds, boolean isDialogMuted) {
        if (dialogId == 0L || messageIds == null || messageIds.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        if (!shouldPreserveDeletedForDialog(dialogId, isDialogMuted)) {
            return java.util.Collections.emptySet();
        }
        int acc = resolveAccountOrSelected(account);
        java.util.ArrayList<Integer> toPreserve = null;
        java.util.HashSet<Integer> prevented = null;
        for (Integer midObj : messageIds) {
            if (midObj == null) continue;
            int mid = midObj.intValue();
            if (!isValidMessageIdForDialog(dialogId, mid)) continue;
            if (isForcePurged(acc, dialogId, mid)) {
                unmarkMessageDeleted(acc, dialogId, mid);
                continue;
            }
            if (toPreserve == null) {
                toPreserve = new java.util.ArrayList<>(messageIds.size());
                prevented = new java.util.HashSet<>(messageIds.size());
            }
            if (prevented.add(mid)) {
                toPreserve.add(mid);
            }
        }
        if (toPreserve != null && !toPreserve.isEmpty()) {
            final Context ctx = appContext;
            final java.util.ArrayList<Integer> preserveSnapshot = toPreserve;
            final String[] livePathsSnapshot = new String[preserveSnapshot.size()];
            for (int i = 0, n = preserveSnapshot.size(); i < n; i++) {
                livePathsSnapshot[i] = getLiveMediaPath(acc, dialogId, preserveSnapshot.get(i));
            }
            if (ctx != null) {
                final ColgramDatabase db = ColgramDatabase.getInstance(ctx);
                db.markMessagesDeletedMemoryOnly(acc, dialogId, preserveSnapshot);
                // Always offload SQLite batch tombstone + bulk IN (...) promotion off UI thread AND storageQueue!
                editHistoryExecutor.execute(new SpoolableTask(
                        () -> formatDeleteBatchSpoolLine(acc, dialogId, preserveSnapshot, livePathsSnapshot),
                        () -> {
                            java.util.ArrayList<Integer> remaining = new java.util.ArrayList<>(preserveSnapshot.size());
                            java.util.ArrayList<String> remainingPaths = new java.util.ArrayList<>(preserveSnapshot.size());
                            for (int i = 0, n = preserveSnapshot.size(); i < n; i++) {
                                int mid = preserveSnapshot.get(i);
                                if (!isForcePurged(acc, dialogId, mid)) {
                                    remaining.add(mid);
                                    remainingPaths.add(livePathsSnapshot[i]);
                                }
                            }
                            if (!remaining.isEmpty()) {
                                db.markMessagesDeletedDiskOnly(acc, dialogId, remaining);
                                promoteDeletedMessagesMediaNow(ctx, db, acc, dialogId, remaining,
                                        remainingPaths.toArray(new String[0]));
                            }
                        }));
            } else {
                promoteDeletedMessagesMediaNow(null, null, acc, dialogId, preserveSnapshot, livePathsSnapshot);
            }
            if (shouldDispatchNotificationCategory(ColgramNotificationPrefs.CAT_DELETED)) {
                try {
                    boolean allOut = !toPreserve.isEmpty();
                    for (Integer mid : toPreserve) {
                        if (!isRecordedOutgoingMessage(acc, dialogId, mid != null ? mid.intValue() : 0)) {
                            allOut = false;
                            break;
                        }
                    }
                    DialogNotificationMeta meta = resolveDialogNotificationMeta(
                            acc, dialogId, toPreserve.get(0), isDialogMuted ? Boolean.TRUE : null,
                            allOut ? Boolean.TRUE : null, null);
                    ColgramNotificationCenter.notifyDeletedMessage(
                            acc, dialogId, toPreserve.size(), meta.isMuted, meta.isChannel, meta.isSelfAction, meta.chatTitle, null);
                } catch (Throwable ignored) {}
            }
        }
        return prevented != null ? prevented : java.util.Collections.emptySet();
    }

    /**
     * HOOK: Called when a chat/dialog clear or remote delete arrives (or when
     * preserving an entire chat history locally).
     *
     * @return true if local dialog history should be preserved and badged.
     */
    public static boolean hookShouldPreventDialogDelete(long dialogId, String title) {
        return hookShouldPreventDialogDelete(resolveSelectedAccount(), dialogId, title, false);
    }

    public static boolean hookShouldPreventDialogDelete(long dialogId, String title, boolean isDialogMuted) {
        return hookShouldPreventDialogDelete(resolveSelectedAccount(), dialogId, title, isDialogMuted);
    }

    public static boolean hookShouldPreventDialogDelete(int account, long dialogId, String title, boolean isDialogMuted) {
        if (!shouldPreserveDeletedForDialog(dialogId, isDialogMuted)) {
            return false;
        }
        int acc = resolveAccountOrSelected(account);
        final Context ctx = appContext;
        if (ctx != null) {
            final ColgramDatabase db = ColgramDatabase.getInstance(ctx);
            db.markDialogDeletedMemoryOnly(acc, dialogId, title);
            // Always offload SQLite dialog tombstone + pin promotion off UI thread AND storageQueue!
            editHistoryExecutor.execute(new SpoolableTask(
                    () -> formatDeleteDialogSpoolLine(acc, dialogId, title),
                    () -> {
                        db.markDialogDeletedDiskOnly(acc, dialogId, title);
                        ColgramInfiniteStorage.promotePinnedDialogToPermanent(ctx, acc, dialogId);
                    }));
        } else {
            ColgramInfiniteStorage.promotePinnedDialogToPermanent(null, acc, dialogId);
        }
        if (shouldDispatchNotificationCategory(ColgramNotificationPrefs.CAT_DELETED)) {
            try {
                DialogNotificationMeta meta = resolveDialogNotificationMeta(
                        acc, dialogId, 0, isDialogMuted ? Boolean.TRUE : null, null, title);
                ColgramNotificationCenter.notifyDeletedMessage(
                        acc, dialogId, 1, meta.isMuted, meta.isChannel, meta.isSelfAction, meta.chatTitle, null);
            } catch (Throwable ignored) {}
        }
        return true;
    }

    private static void promoteDeletedMessageMediaNow(Context ctx, ColgramDatabase db, int acc,
                                                       long dialogId, int messageId, String livePath) {
        try {
            if (livePath != null && !livePath.isEmpty()) {
                ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, livePath);
            }
            ColgramInfiniteStorage.promotePinnedMessageToPermanent(ctx, acc, dialogId, messageId);
            if (db != null && !isMutedGiantChannelOrGroupWithoutMediaArchive(acc, dialogId)) {
                String shadowPath = db.getShadowPreviewPath(acc, dialogId, messageId);
                if (shadowPath != null && !shadowPath.isEmpty()) {
                    ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, shadowPath);
                }
                List<ColgramDatabase.MediaRevision> revs = db.getMediaRevisions(acc, dialogId, messageId);
                if (revs != null) {
                    for (int i = 0, n = revs.size(); i < n; i++) {
                        ColgramDatabase.MediaRevision rev = revs.get(i);
                        if (rev != null && rev.localPath != null && !rev.localPath.isEmpty()) {
                            ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, rev.localPath);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("promote_deleted_media", t);
        }
    }

    private static void promoteDeletedMessagesMediaNow(Context ctx, ColgramDatabase db, int acc,
                                                        long dialogId, java.util.List<Integer> messageIds,
                                                        String[] livePaths) {
        try {
            ColgramInfiniteStorage.promotePinnedMessagesToPermanent(ctx, acc, dialogId, messageIds);
            java.util.ArrayList<Integer> validIds = new java.util.ArrayList<>(messageIds.size());
            for (int i = 0, n = messageIds.size(); i < n; i++) {
                Integer midObj = messageIds.get(i);
                if (midObj == null || !isValidMessageIdForDialog(dialogId, midObj.intValue())) continue;
                int mid = midObj.intValue();
                validIds.add(midObj);
                String liveLp = (livePaths != null && i < livePaths.length) ? livePaths[i] : null;
                if (liveLp != null && !liveLp.isEmpty()) {
                    ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, mid, liveLp);
                }
            }
            if (db != null && !validIds.isEmpty() && !isMutedGiantChannelOrGroupWithoutMediaArchive(acc, dialogId)) {
                // Bulk IN (...) lookups (2 queries total for 200+ msgs instead of 2*N individual SELECTs).
                java.util.Map<Integer, String> shadowPaths = db.getShadowPreviewPathsBatch(acc, dialogId, validIds);
                if (shadowPaths != null && !shadowPaths.isEmpty()) {
                    for (java.util.Map.Entry<Integer, String> e : shadowPaths.entrySet()) {
                        String sp = e.getValue();
                        if (sp != null && !sp.isEmpty()) {
                            ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, e.getKey(), sp);
                        }
                    }
                }
                java.util.Map<Integer, java.util.List<String>> revPaths = db.getMediaRevisionPathsBatch(acc, dialogId, validIds);
                if (revPaths != null && !revPaths.isEmpty()) {
                    for (java.util.Map.Entry<Integer, java.util.List<String>> e : revPaths.entrySet()) {
                        int mid = e.getKey();
                        java.util.List<String> paths = e.getValue();
                        if (paths != null) {
                            for (int r = 0, rn = paths.size(); r < rn; r++) {
                                String rp = paths.get(r);
                                if (rp != null && !rp.isEmpty()) {
                                    ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, mid, rp);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("promote_deleted_media_batch", t);
        }
    }

    /** Removes the local deleted-message tombstone (for local-only deletion). */
    public static void unmarkMessageDeleted(long dialogId, int messageId) {
        unmarkMessageDeleted(resolveSelectedAccount(), dialogId, messageId);
    }

    public static void unmarkMessageDeleted(int account, long dialogId, int messageId) {
        final int acc = resolveAccountOrSelected(account);
        removePendingDeleteTombstone(acc, dialogId, messageId);
        if (appContext != null) {
            try {
                final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
                db.removeMessageDeletedMemoryOnly(acc, dialogId, messageId);
                editHistoryExecutor.execute(() -> db.removeMessageDeletedDiskOnly(acc, dialogId, messageId));
            } catch (Throwable t) {
                ColgramCrashGuard.recordNonFatal("hook_unmark_msg", t);
            }
        }
    }

    /** Removes the local deleted-dialog marker when the user dismisses it manually. */
    public static void unmarkDialogDeleted(long dialogId) {
        unmarkDialogDeleted(resolveSelectedAccount(), dialogId);
    }

    public static void unmarkDialogDeleted(int account, long dialogId) {
        if (appContext != null) {
            try {
                final int acc = resolveAccountOrSelected(account);
                final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
                db.clearDialogDeletedMemoryOnly(acc, dialogId);
                editHistoryExecutor.execute(() -> db.clearDialogDeletedDiskOnly(acc, dialogId));
            } catch (Throwable t) {
                ColgramCrashGuard.recordNonFatal("hook_unmark_dlg", t);
            }
        }
    }

    /**
     * HOOK: Called from MessagesController / DialogCell when rendering a dialog.
     */
    public static boolean isDialogMarkedDeleted(long dialogId) {
        return isDialogMarkedDeleted(resolveSelectedAccount(), dialogId);
    }

    public static boolean isDialogMarkedDeleted(int account, long dialogId) {
        if (!ColgramConfig.isAntiDeleteEnabled() || appContext == null || dialogId == 0) {
            return false;
        }
        try {
            return ColgramDatabase.getInstance(appContext).isDialogDeleted(resolveAccountOrSelected(account), dialogId);
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("hook_is_dlg_del", t);
            return false;
        }
    }

    /**
     * HOOK: Called from MessagesController when UpdateEditMessage arrives,
     * BEFORE the new revision overwrites the stored message.
     *
     * The incoming update carries only the NEW text. The caller is expected to
     * have read the PREVIOUS revision out of local storage and pass it here as
     * oldText. A null or blank oldText means "nothing recoverable" and is skipped
     * so we never pollute the history with empty or duplicate rows.
     *
     * @param oldText previous revision text, or null if unavailable
     * @param editDate timestamp of the edit
     */
    public static final int LIVE_SNAPSHOT_CAP = 10_000;
    private static final java.util.Map<String, String> LIVE_TEXT_SNAPSHOTS =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
                    return size() > LIVE_SNAPSHOT_CAP;
                }
            });

    public static final class LiveMediaSnapshot {
        public final int mediaType;
        public final String localPath;
        public final String fileName;
        public final long fileSize;
        public final String mimeType;
        public final long remoteId;
        public final String mediaTlB64;

        public LiveMediaSnapshot(int mediaType, String localPath, String fileName,
                                 long fileSize, String mimeType, long remoteId) {
            this(mediaType, localPath, fileName, fileSize, mimeType, remoteId, null);
        }

        public LiveMediaSnapshot(int mediaType, String localPath, String fileName,
                                 long fileSize, String mimeType, long remoteId, String mediaTlB64) {
            this.mediaType = mediaType;
            this.localPath = localPath;
            this.fileName = fileName;
            this.fileSize = fileSize;
            this.mimeType = mimeType;
            this.remoteId = remoteId;
            this.mediaTlB64 = (mediaTlB64 != null && !mediaTlB64.isEmpty()) ? mediaTlB64 : null;
        }
    }

    private static final java.util.Map<String, LiveMediaSnapshot> LIVE_MEDIA_SNAPSHOTS =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, LiveMediaSnapshot>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, LiveMediaSnapshot> eldest) {
                    return size() > LIVE_SNAPSHOT_CAP;
                }
            });

    private static final java.util.Map<String, String> LIVE_ENTITIES_SNAPSHOTS =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, String> eldest) {
                    return size() > LIVE_SNAPSHOT_CAP;
                }
            });

    private static final java.util.Map<String, Boolean> LIVE_OUTGOING_KEYS =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > LIVE_SNAPSHOT_CAP;
                }
            });

    private static final java.util.Map<String, ColgramDatabase.ProfileHistoryEntry> LIVE_PROFILE_SNAPSHOTS =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, ColgramDatabase.ProfileHistoryEntry>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, ColgramDatabase.ProfileHistoryEntry> eldest) {
                    return size() > LIVE_SNAPSHOT_CAP;
                }
            });

    private static final int MAX_PENDING_PROFILE_SNAPSHOTS = LIVE_SNAPSHOT_CAP;
    private static final int PROFILE_FLUSH_BATCH_THRESHOLD = 256;
    private static final int PROFILE_FLUSH_CHUNK_SIZE = 512;
    private static final long PROFILE_FLUSH_DELAY_MS = 6_000L;
    private static final long PROFILE_FLUSH_DELAY_ECO_MS = 15_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, ColgramDatabase.ProfileSnapshot> pendingProfileSnapshots =
            new java.util.concurrent.ConcurrentHashMap<>(256);
    private static final java.util.concurrent.atomic.AtomicBoolean profileFlushScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean profileFlushQueued =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile java.util.function.Consumer<java.util.List<ColgramDatabase.ProfileSnapshot>> profileBatchSinkForTest;

    private static boolean isEcoOrCoolLockBackoffActive() {
        if (ColgramOptimizer.getEcoMode() == ColgramOptimizer.ECO_ULTRA) return true;
        Context ctx = appContext;
        if (ctx == null) return false;
        return ColgramPowerGuard.isCoolLockActive(ctx)
                || ColgramPowerGuard.isThermalThrottled(ctx)
                || !ColgramPowerGuard.isScreenInteractive(ctx);
    }

    private static long resolveProfileFlushDelayMs() {
        return isEcoOrCoolLockBackoffActive() ? PROFILE_FLUSH_DELAY_ECO_MS : PROFILE_FLUSH_DELAY_MS;
    }

    /** Seeds LIVE_PROFILE_SNAPSHOTS lazily from ColgramDatabase off main thread without overwriting fresher live entries. */
    static void seedLiveProfileSnapshotsIfAbsent(java.util.Map<String, ColgramDatabase.ProfileHistoryEntry> entries) {
        if (entries == null || entries.isEmpty()) return;
        synchronized (LIVE_PROFILE_SNAPSHOTS) {
            for (java.util.Map.Entry<String, ColgramDatabase.ProfileHistoryEntry> e : entries.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && !LIVE_PROFILE_SNAPSHOTS.containsKey(e.getKey())) {
                    LIVE_PROFILE_SNAPSHOTS.put(e.getKey(), e.getValue());
                }
            }
        }
    }

    /**
     * Records a peer profile snapshot (name, username, about/bio, avatar photoId).
     * Strictly O(1) non-blocking on caller/UI thread: deduplicates against {@code LIVE_PROFILE_SNAPSHOTS},
     * coalesces dirty updates per {@code (account, peerId)} in {@code pendingProfileSnapshots} (zero
     * per-peer executor task, zero Base64 spool allocation), and flushes in batched SQLite transactions
     * on an adaptive 6s/15s idle timer (or immediately when >= 256 dirty entries accumulate).
     */
    public static void recordPeerProfileSnapshot(int account, long peerId, String name,
                                                 String username, String about, long photoId) {
        if (peerId == 0L) return;
        final int acc = resolveAccountOrSelected(account);
        final String key = acc + ":" + peerId;
        final boolean hadPrev;
        final ColgramDatabase.ProfileHistoryEntry next;
        final long nowMs;
        synchronized (LIVE_PROFILE_SNAPSHOTS) {
            ColgramDatabase.ProfileHistoryEntry prev = LIVE_PROFILE_SNAPSHOTS.get(key);
            hadPrev = prev != null;
            String effName = name != null ? name : (hadPrev ? prev.name : "");
            String effUser = username != null ? username : (hadPrev ? prev.username : "");
            String effAbout = about != null ? about : (hadPrev ? prev.about : "");
            long effPhoto = photoId >= 0L ? photoId : (hadPrev ? prev.photoId : 0L);
            if (hadPrev
                    && effName.equals(prev.name)
                    && effUser.equals(prev.username)
                    && effAbout.equals(prev.about)
                    && effPhoto == prev.photoId) {
                return;
            }
            nowMs = System.currentTimeMillis();
            next = new ColgramDatabase.ProfileHistoryEntry(acc, peerId, effName, effUser, effAbout, effPhoto, nowMs);
            LIVE_PROFILE_SNAPSHOTS.put(key, next);
        }
        final Context ctx = appContext;
        final java.util.function.Consumer<java.util.List<ColgramDatabase.ProfileSnapshot>> testSink = profileBatchSinkForTest;
        if (ctx == null && testSink == null) {
            return;
        }
        // Preserve nullable fields on first cold-start sight so SQLite batch inherits stored bio/fields instead of overwriting.
        final String pendingName = hadPrev ? next.name : name;
        final String pendingUser = hadPrev ? next.username : username;
        final String pendingAbout = hadPrev ? next.about : about;
        final long pendingPhoto = hadPrev ? next.photoId : photoId;
        if (pendingProfileSnapshots.size() < MAX_PENDING_PROFILE_SNAPSHOTS || pendingProfileSnapshots.containsKey(key)) {
            pendingProfileSnapshots.compute(key, (k, existing) -> {
                if (existing == null) {
                    return new ColgramDatabase.ProfileSnapshot(
                            acc, peerId, pendingName, pendingUser, pendingAbout, pendingPhoto, nowMs);
                }
                String mName = pendingName != null ? pendingName : existing.name;
                String mUser = pendingUser != null ? pendingUser : existing.username;
                String mAbout = pendingAbout != null ? pendingAbout : existing.about;
                long mPhoto = pendingPhoto >= 0L ? pendingPhoto : existing.photoId;
                return new ColgramDatabase.ProfileSnapshot(acc, peerId, mName, mUser, mAbout, mPhoto, nowMs);
            });
        }
        if (pendingProfileSnapshots.size() >= PROFILE_FLUSH_BATCH_THRESHOLD) {
            dispatchPendingProfileBatchFlush();
        } else {
            schedulePendingProfileBatchFlush(resolveProfileFlushDelayMs());
        }
    }

    private static void schedulePendingProfileBatchFlush(long delayMs) {
        if (!profileFlushScheduled.compareAndSet(false, true)) return;
        try {
            hookIoExecutor.schedule(() -> {
                profileFlushScheduled.set(false);
                if (!pendingProfileSnapshots.isEmpty()) {
                    dispatchPendingProfileBatchFlush();
                }
            }, Math.max(25L, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            profileFlushScheduled.set(false);
            ColgramCrashGuard.recordNonFatal("profile_flush_sched", t);
        }
    }

    private static void dispatchPendingProfileBatchFlush() {
        if (pendingProfileSnapshots.isEmpty()) return;
        if (!profileFlushQueued.compareAndSet(false, true)) return;
        java.util.concurrent.ThreadPoolExecutor tpe =
                (editHistoryExecutor instanceof java.util.concurrent.ThreadPoolExecutor)
                        ? (java.util.concurrent.ThreadPoolExecutor) editHistoryExecutor : null;
        if (tpe != null) {
            if (tpe.isShutdown()) {
                profileFlushQueued.set(false);
                return;
            }
            if (tpe.getQueue().offer(ColgramHookHandler::flushPendingProfileBatchOnWorker)) {
                try {
                    tpe.prestartCoreThread();
                } catch (Throwable ignored) {}
                return;
            }
            profileFlushQueued.set(false);
            if (!pendingProfileSnapshots.isEmpty()) {
                schedulePendingProfileBatchFlush(250L);
            }
            return;
        }
        try {
            editHistoryExecutor.execute(ColgramHookHandler::flushPendingProfileBatchOnWorker);
        } catch (Throwable t) {
            profileFlushQueued.set(false);
            if (!pendingProfileSnapshots.isEmpty()) {
                schedulePendingProfileBatchFlush(PROFILE_FLUSH_DELAY_MS);
            }
        }
    }

    private static void flushPendingProfileBatchOnWorker() {
        try {
            drainOneProfileBatchChunk();
        } finally {
            profileFlushQueued.set(false);
            if (!pendingProfileSnapshots.isEmpty()) {
                schedulePendingProfileBatchFlush(100L);
            }
        }
    }

    private static int drainOneProfileBatchChunk() {
        if (pendingProfileSnapshots.isEmpty()) return 0;
        java.util.ArrayList<ColgramDatabase.ProfileSnapshot> batch =
                new java.util.ArrayList<>(Math.min(PROFILE_FLUSH_CHUNK_SIZE, pendingProfileSnapshots.size()));
        java.util.Iterator<java.util.Map.Entry<String, ColgramDatabase.ProfileSnapshot>> it =
                pendingProfileSnapshots.entrySet().iterator();
        while (it.hasNext() && batch.size() < PROFILE_FLUSH_CHUNK_SIZE) {
            java.util.Map.Entry<String, ColgramDatabase.ProfileSnapshot> entry = it.next();
            String k = entry.getKey();
            ColgramDatabase.ProfileSnapshot v = entry.getValue();
            if (k != null && v != null && pendingProfileSnapshots.remove(k, v)) {
                batch.add(v);
            }
        }
        if (batch.isEmpty()) return 0;
        java.util.function.Consumer<java.util.List<ColgramDatabase.ProfileSnapshot>> testSink = profileBatchSinkForTest;
        if (testSink != null) {
            try {
                testSink.accept(batch);
            } catch (Throwable ignored) {}
            return batch.size();
        }
        Context ctx = appContext;
        if (ctx != null) {
            try {
                ColgramDatabase.getInstance(ctx).recordPeerProfileSnapshotsBatch(batch);
            } catch (Throwable t) {
                ColgramCrashGuard.recordNonFatal("profile_batch_flush", t);
            }
        }
        return batch.size();
    }

    static int getPendingProfileSnapshotCountForTest() {
        return pendingProfileSnapshots.size();
    }

    static void setProfileBatchSinkForTest(
            java.util.function.Consumer<java.util.List<ColgramDatabase.ProfileSnapshot>> sink) {
        profileBatchSinkForTest = sink;
    }

    static int flushPendingProfileSnapshotsSyncForTest() {
        int total = 0;
        while (!pendingProfileSnapshots.isEmpty()) {
            int n = drainOneProfileBatchChunk();
            if (n <= 0) break;
            total += n;
        }
        return total;
    }

    public static ColgramDatabase.ProfileHistoryEntry peekLiveProfileSnapshot(int account, long peerId) {
        if (peerId == 0L) return null;
        return LIVE_PROFILE_SNAPSHOTS.get(resolveAccountOrSelected(account) + ":" + peerId);
    }

    public static java.util.List<ColgramDatabase.ProfileHistoryEntry> getPeerProfileHistory(long peerId) {
        return getPeerProfileHistory(resolveSelectedAccount(), peerId);
    }

    public static java.util.List<ColgramDatabase.ProfileHistoryEntry> getPeerProfileHistory(int account, long peerId) {
        if (appContext == null || peerId == 0L) return new java.util.ArrayList<>();
        return ColgramDatabase.getInstance(appContext).getPeerProfileHistory(resolveAccountOrSelected(account), peerId);
    }

    public static void recordLiveOutgoingMessage(long dialogId, int messageId, boolean isOut) {
        recordLiveOutgoingMessage(resolveSelectedAccount(), dialogId, messageId, isOut);
    }

    public static void recordLiveOutgoingMessage(int account, long dialogId, int messageId, boolean isOut) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return;
        String key = accountMsgKey(account, dialogId, messageId);
        if (isOut) {
            LIVE_OUTGOING_KEYS.put(key, Boolean.TRUE);
        } else {
            LIVE_OUTGOING_KEYS.remove(key);
        }
    }

    public static boolean isRecordedOutgoingMessage(long dialogId, int messageId) {
        return isRecordedOutgoingMessage(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean isRecordedOutgoingMessage(int account, long dialogId, int messageId) {
        if (!isValidMessageIdForDialog(dialogId, messageId)) return false;
        return Boolean.TRUE.equals(LIVE_OUTGOING_KEYS.get(accountMsgKey(account, dialogId, messageId)));
    }

    /** Resolved dialog metadata for accurate ColgramNotificationCenter filtering (CG27). */
    public static final class DialogNotificationMeta {
        public final boolean isMuted;
        public final boolean isChannel;
        public final boolean isSelfAction;
        public final String chatTitle;

        public DialogNotificationMeta(boolean isMuted, boolean isChannel, boolean isSelfAction, String chatTitle) {
            this.isMuted = isMuted;
            this.isChannel = isChannel;
            this.isSelfAction = isSelfAction;
            this.chatTitle = (chatTitle != null && !chatTitle.trim().isEmpty()) ? chatTitle.trim() : null;
        }
    }

    /** Optional hook allowing pure-JVM tests to inject deterministic dialog metadata. */
    public interface DialogMetaResolver {
        DialogNotificationMeta resolve(long dialogId, int messageId, Boolean explicitMuted,
                                       Boolean explicitSelfAction, String explicitTitle);
    }

    private static volatile DialogMetaResolver testDialogMetaResolver;

    public static void setDialogMetaResolverForTest(DialogMetaResolver resolver) {
        testDialogMetaResolver = resolver;
    }

    /**
     * Accurately resolves (isMuted, isChannel, isSelfAction, chatTitle) from Telegram's
     * MessagesController without using the broken Bot-API `-1000000000000L` heuristic.
     * On Android Telegram, channel & supergroup dialogIds are `-peer.channel_id`; broadcast
     * channels are distinguished by `TLRPC.Chat.broadcast && !TLRPC.Chat.megagroup`.
     */
    public static DialogNotificationMeta resolveDialogNotificationMeta(
            long dialogId, int messageId,
            Boolean explicitMuted, Boolean explicitSelfAction, String explicitTitle) {
        return resolveDialogNotificationMeta(
                resolveSelectedAccount(), dialogId, messageId, explicitMuted, explicitSelfAction, explicitTitle);
    }

    public static DialogNotificationMeta resolveDialogNotificationMeta(
            int account, long dialogId, int messageId,
            Boolean explicitMuted, Boolean explicitSelfAction, String explicitTitle) {
        DialogMetaResolver custom = testDialogMetaResolver;
        if (custom != null) {
            DialogNotificationMeta res = custom.resolve(dialogId, messageId, explicitMuted, explicitSelfAction, explicitTitle);
            if (res != null) return res;
        }
        boolean isMuted = Boolean.TRUE.equals(explicitMuted);
        boolean isChannel = false;
        boolean isSelfAction = Boolean.TRUE.equals(explicitSelfAction);
        String chatTitle = (explicitTitle != null && !explicitTitle.trim().isEmpty()) ? explicitTitle.trim() : null;

        int acc = resolveAccountOrSelected(account);
        long selfId = resolveSelfUserId(acc);
        if (!isSelfAction) {
            if ((selfId > 0L && dialogId == selfId) || isRecordedOutgoingMessage(acc, dialogId, messageId)) {
                isSelfAction = true;
            }
        }

        try {
            String[] cachedTitle = chatTitle == null ? new String[1] : null;
            int flags = resolveDialogFlagsAndTitle(acc, dialogId, cachedTitle, chatTitle == null);
            if ((flags & DLG_FLAG_KNOWN) != 0) {
                if (explicitMuted == null) {
                    isMuted = (flags & DLG_FLAG_MUTED) != 0;
                }
                if (dialogId < 0L) {
                    isChannel = (flags & DLG_FLAG_BROADCAST_CHANNEL) != 0;
                }
                if (chatTitle == null && cachedTitle != null && cachedTitle[0] != null) {
                    chatTitle = cachedTitle[0];
                }
            }
        } catch (Throwable ignored) {}

        return new DialogNotificationMeta(isMuted, isChannel, isSelfAction, chatTitle);
    }

    public static void recordLiveMessageSnapshot(long dialogId, int messageId, String text) {
        recordLiveMessageSnapshot(resolveSelectedAccount(), dialogId, messageId, text, null);
    }

    public static void recordLiveMessageSnapshot(long dialogId, int messageId, String text, String entitiesJson) {
        recordLiveMessageSnapshot(resolveSelectedAccount(), dialogId, messageId, text, entitiesJson);
    }

    public static void recordLiveMessageSnapshot(int account, long dialogId, int messageId, String text, String entitiesJson) {
        if (dialogId == 0 || messageId == 0 || text == null) return;
        String key = accountMsgKey(account, dialogId, messageId);
        LIVE_TEXT_SNAPSHOTS.put(key, text);
        if (entitiesJson != null && !entitiesJson.isEmpty()) {
            LIVE_ENTITIES_SNAPSHOTS.put(key, entitiesJson);
        } else {
            LIVE_ENTITIES_SNAPSHOTS.remove(key);
        }
    }

    public static boolean hasLiveMessageSnapshot(long dialogId, int messageId) {
        return hasLiveMessageSnapshot(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean hasLiveMessageSnapshot(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return false;
        return LIVE_TEXT_SNAPSHOTS.containsKey(accountMsgKey(account, dialogId, messageId));
    }

    public static void recordLiveMediaSnapshot(long dialogId, int messageId, int mediaType,
                                               String localPath, String fileName, long fileSize,
                                               String mimeType, long remoteId) {
        recordLiveMediaSnapshot(resolveSelectedAccount(), dialogId, messageId, mediaType, localPath, fileName, fileSize, mimeType, remoteId, null);
    }

    public static void recordLiveMediaSnapshot(long dialogId, int messageId, int mediaType,
                                               String localPath, String fileName, long fileSize,
                                               String mimeType, long remoteId, String mediaTlB64) {
        recordLiveMediaSnapshot(resolveSelectedAccount(), dialogId, messageId, mediaType, localPath, fileName, fileSize, mimeType, remoteId, mediaTlB64);
    }

    public static void recordLiveMediaSnapshot(int account, long dialogId, int messageId, int mediaType,
                                               String localPath, String fileName, long fileSize,
                                               String mimeType, long remoteId, String mediaTlB64) {
        if (dialogId == 0 || messageId == 0 || remoteId == 0) return;
        String key = accountMsgKey(account, dialogId, messageId);
        LiveMediaSnapshot prev = LIVE_MEDIA_SNAPSHOTS.get(key);
        String mergedPath = localPath;
        long mergedSize = fileSize;
        String mergedTl = mediaTlB64;
        if (prev != null && prev.remoteId == remoteId) {
            if ((mergedPath == null || mergedPath.isEmpty()) && prev.localPath != null && !prev.localPath.isEmpty()) {
                mergedPath = prev.localPath;
                if (mergedSize <= 0) mergedSize = prev.fileSize;
            }
            if ((mergedTl == null || mergedTl.isEmpty()) && prev.mediaTlB64 != null) {
                mergedTl = prev.mediaTlB64;
            }
        }
        LIVE_MEDIA_SNAPSHOTS.put(key,
                new LiveMediaSnapshot(mediaType, mergedPath, fileName, mergedSize, mimeType, remoteId, mergedTl));
        if (appContext != null && mergedPath != null && !mergedPath.isEmpty()
                && isMessageMarkedDeleted(account, dialogId, messageId)) {
            ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(
                    appContext, resolveAccountOrSelected(account), dialogId, messageId, mergedPath);
        }
    }

    public static LiveMediaSnapshot peekLiveMediaSnapshot(long dialogId, int messageId) {
        return peekLiveMediaSnapshot(resolveSelectedAccount(), dialogId, messageId);
    }

    public static LiveMediaSnapshot peekLiveMediaSnapshot(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return null;
        return LIVE_MEDIA_SNAPSHOTS.get(accountMsgKey(account, dialogId, messageId));
    }

    public static boolean hasLiveMediaSnapshot(long dialogId, int messageId) {
        return hasLiveMediaSnapshot(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean hasLiveMediaSnapshot(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return false;
        return LIVE_MEDIA_SNAPSHOTS.containsKey(accountMsgKey(account, dialogId, messageId));
    }

    public static String getLiveMediaPath(long dialogId, int messageId) {
        return getLiveMediaPath(resolveSelectedAccount(), dialogId, messageId);
    }

    public static String getLiveMediaPath(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return null;
        LiveMediaSnapshot snap = LIVE_MEDIA_SNAPSHOTS.get(accountMsgKey(account, dialogId, messageId));
        return snap != null ? snap.localPath : null;
    }

    /**
     * Captures rapid (<1s) sequential edits accurately by reading the live in-memory previous
     * revision BEFORE falling back to SQLite (which lags behind async storageQueue writes).
     */
    public static void hookOnMessageEditedWithNew(long dialogId, int messageId,
                                                  String fallbackStoredText, String newText,
                                                  long editTimestampMs) {
        hookOnMessageEditedWithNew(resolveSelectedAccount(), dialogId, messageId, fallbackStoredText, null, newText, null, editTimestampMs);
    }

    public static void hookOnMessageEditedWithNew(long dialogId, int messageId,
                                                  String fallbackStoredText, String fallbackEntitiesJson,
                                                  String newText, String newEntitiesJson,
                                                  long editTimestampMs) {
        processMessageEditWithNew(
                resolveSelectedAccount(), dialogId, messageId, fallbackStoredText, fallbackEntitiesJson,
                newText, newEntitiesJson, editTimestampMs, false);
    }

    public static void hookOnMessageEditedWithNew(int account, long dialogId, int messageId,
                                                  String fallbackStoredText, String fallbackEntitiesJson,
                                                  String newText, String newEntitiesJson,
                                                  long editTimestampMs) {
        processMessageEditWithNew(
                account, dialogId, messageId, fallbackStoredText, fallbackEntitiesJson,
                newText, newEntitiesJson, editTimestampMs, false);
    }

    /**
     * Captures live text snapshots synchronously in FIFO order while offloading SQLite
     * deduplication/insert onto the background edit-history executor.
     */
    public static void hookOnMessageEditedWithNewAsync(long dialogId, int messageId,
                                                       String fallbackStoredText, String fallbackEntitiesJson,
                                                       String newText, String newEntitiesJson,
                                                       long editTimestampMs) {
        processMessageEditWithNew(
                resolveSelectedAccount(), dialogId, messageId, fallbackStoredText, fallbackEntitiesJson,
                newText, newEntitiesJson, editTimestampMs, true);
    }

    public static void hookOnMessageEditedWithNewAsync(int account, long dialogId, int messageId,
                                                       String fallbackStoredText, String fallbackEntitiesJson,
                                                       String newText, String newEntitiesJson,
                                                       long editTimestampMs) {
        processMessageEditWithNew(
                account, dialogId, messageId, fallbackStoredText, fallbackEntitiesJson,
                newText, newEntitiesJson, editTimestampMs, true);
    }

    private static void processMessageEditWithNew(int account, long dialogId, int messageId,
                                                  String fallbackStoredText, String fallbackEntitiesJson,
                                                  String newText, String newEntitiesJson,
                                                  long editTimestampMs, boolean asyncPersist) {
        if (!ColgramConfig.isEditHistoryEnabled() || appContext == null) {
            return;
        }
        if (dialogId == 0 || messageId == 0) {
            return;
        }
        final int acc = resolveAccountOrSelected(account);
        String key = accountMsgKey(acc, dialogId, messageId);
        String livePrev = LIVE_TEXT_SNAPSHOTS.get(key);
        String livePrevEnt = LIVE_ENTITIES_SNAPSHOTS.get(key);
        String prevText = livePrev != null ? livePrev : fallbackStoredText;
        String prevEnt = livePrev != null ? livePrevEnt : fallbackEntitiesJson;
        String safeNew = newText == null ? "" : newText;
        String safeNewEnt = newEntitiesJson == null ? "" : newEntitiesJson;
        String safePrevEnt = prevEnt == null ? "" : prevEnt;
        boolean textChanged = prevText != null && !prevText.equals(safeNew);
        boolean entChanged = prevText != null && !safePrevEnt.equals(safeNewEnt);
        if (prevText != null && (textChanged || entChanged)
                && (!prevText.trim().isEmpty() || !safeNew.trim().isEmpty())) {
            final long ts = editTimestampMs > 0 ? editTimestampMs : System.currentTimeMillis();
            final Context ctx = appContext;
            if (asyncPersist) {
                editHistoryExecutor.execute(new SpoolableTask(
                        () -> formatEditSpoolLine(acc, dialogId, messageId, prevText, prevEnt, ts),
                        () -> ColgramDatabase.getInstance(ctx).saveMessageEdit(acc, dialogId, messageId, prevText, prevEnt, ts)));
            } else {
                ColgramDatabase.getInstance(ctx).saveMessageEdit(acc, dialogId, messageId, prevText, prevEnt, ts);
            }
            if (shouldDispatchNotificationCategory(ColgramNotificationPrefs.CAT_EDITED)) {
                try {
                    DialogNotificationMeta meta = resolveDialogNotificationMeta(acc, dialogId, messageId, null, null, null);
                    ColgramNotificationCenter.notifyEditedMessage(
                            acc, dialogId, meta.isMuted, meta.isChannel, meta.isSelfAction, meta.chatTitle, prevText, safeNew);
                } catch (Throwable ignored) {}
            }
        }
        LIVE_TEXT_SNAPSHOTS.put(key, safeNew);
        if (!safeNewEnt.isEmpty()) {
            LIVE_ENTITIES_SNAPSHOTS.put(key, safeNewEnt);
        } else {
            LIVE_ENTITIES_SNAPSHOTS.remove(key);
        }
    }

    public static void hookOnMediaChangedWithNew(long dialogId, int messageId,
                                                 String oldMediaKind, String oldMediaId, String oldLocalPath,
                                                 String newMediaKind, String newMediaId, String newLocalPath,
                                                 long editTimestampMs) {
        int acc = resolveSelectedAccount();
        int oldType = mediaTypeFromKind(oldMediaKind);
        int newType = mediaTypeFromKind(newMediaKind);
        long oldRem = oldMediaId != null ? (Math.abs((long) oldMediaId.hashCode()) + 1L) : 1L;
        long newRem = newMediaId != null ? (Math.abs((long) newMediaId.hashCode()) + 1L) : (oldRem + 1L);
        if (oldLocalPath != null && !oldLocalPath.isEmpty()) {
            File fOld = new File(oldLocalPath);
            recordLiveMediaSnapshot(acc, dialogId, messageId, oldType, oldLocalPath, fOld.getName(),
                    fOld.isFile() ? fOld.length() : 0L, "", oldRem, null);
        }
        File fNew = newLocalPath != null ? new File(newLocalPath) : null;
        hookOnMediaChangedWithNew(acc, dialogId, messageId, newType, newLocalPath,
                fNew != null ? fNew.getName() : newMediaKind,
                (fNew != null && fNew.isFile()) ? fNew.length() : 0L, "", newRem, editTimestampMs);
    }

    private static int mediaTypeFromKind(String kind) {
        if (kind == null) return 0;
        String k = kind.toLowerCase(java.util.Locale.US);
        if (k.contains("photo") || k.contains("image")) return 1;
        if (k.contains("video")) return 2;
        if (k.contains("anim") || k.contains("gif")) return 3;
        if (k.contains("voice") || k.contains("audio")) return 4;
        return 5;
    }

    public static void hookOnMediaChangedWithNew(long dialogId, int messageId,
                                                 int newMediaType, String newLocalPath, String newFileName,
                                                 long newFileSize, String newMimeType, long newRemoteId,
                                                 long editTimestampMs) {
        hookOnMediaChangedWithNew(resolveSelectedAccount(), dialogId, messageId, newMediaType,
                newLocalPath, newFileName, newFileSize, newMimeType, newRemoteId, editTimestampMs);
    }

    public static void hookOnMediaChangedWithNew(int account, long dialogId, int messageId,
                                                 int newMediaType, String newLocalPath, String newFileName,
                                                 long newFileSize, String newMimeType, long newRemoteId,
                                                 long editTimestampMs) {
        hookOnMediaChangedWithNew(account, dialogId, messageId, newMediaType, newLocalPath, newFileName,
                newFileSize, newMimeType, newRemoteId, null, editTimestampMs);
    }

    public static String getLiveMediaTlB64ForTest(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return null;
        LiveMediaSnapshot snap = LIVE_MEDIA_SNAPSHOTS.get(accountMsgKey(account, dialogId, messageId));
        return snap != null ? snap.mediaTlB64 : null;
    }

    public static void hookOnMediaChangedWithNew(int account, long dialogId, int messageId,
                                                 int newMediaType, String newLocalPath, String newFileName,
                                                 long newFileSize, String newMimeType, long newRemoteId,
                                                 String newMediaTlB64, long editTimestampMs) {
        if (!ColgramConfig.isEditHistoryEnabled()) {
            return;
        }
        if (dialogId == 0 || messageId == 0) return;
        final int acc = resolveAccountOrSelected(account);
        String key = accountMsgKey(acc, dialogId, messageId);
        LiveMediaSnapshot prev = LIVE_MEDIA_SNAPSHOTS.get(key);
        if (appContext != null && prev != null && prev.remoteId != 0 && prev.remoteId != newRemoteId) {
            final long ts = editTimestampMs > 0 ? editTimestampMs : System.currentTimeMillis();
            final Context ctx = appContext;
            final java.util.function.Supplier<String> spoolSupplier = () -> formatMediaSpoolLine(
                    acc, dialogId, messageId, prev.mediaType, prev.localPath,
                    prev.fileName, prev.fileSize, prev.mimeType, prev.remoteId, ts, prev.mediaTlB64);
            // Offload heavy revision file copy + SHA-256 + fsync onto mediaCopyExecutor (never stall editHistoryExecutor!).
            mediaCopyExecutor.execute(new SpoolableTask(spoolSupplier, () -> {
                String sandboxCopy = prev.localPath != null
                        ? colgramCopyRevisionFile(prev.localPath, prev.fileName)
                        : null;
                boolean copiedOk = sandboxCopy != null;
                if (sandboxCopy == null) sandboxCopy = prev.localPath;
                if (sandboxCopy != null && !sandboxCopy.isEmpty()) {
                    ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, sandboxCopy);
                }
                final String finalCopy = sandboxCopy;
                editHistoryExecutor.execute(new SpoolableTask(spoolSupplier, () ->
                        ColgramDatabase.getInstance(ctx).saveMediaRevision(
                                acc, dialogId, messageId, prev.mediaType, finalCopy, prev.fileName,
                                prev.fileSize, prev.mimeType, prev.remoteId, ts, prev.mediaTlB64, copiedOk)));
            }));
        }
        if (newRemoteId != 0) {
            String preservedTl = (newMediaTlB64 != null && !newMediaTlB64.isEmpty())
                    ? newMediaTlB64
                    : ((prev != null && prev.remoteId == newRemoteId) ? prev.mediaTlB64 : null);
            LIVE_MEDIA_SNAPSHOTS.put(key, new LiveMediaSnapshot(
                    newMediaType, newLocalPath, newFileName, newFileSize, newMimeType, newRemoteId, preservedTl));
        }
    }

    public static void hookOnMessageEdited(long dialogId, int messageId, String oldText, long editDate) {
        hookOnMessageEdited(resolveSelectedAccount(), dialogId, messageId, oldText, editDate);
    }

    public static void hookOnMessageEdited(int account, long dialogId, int messageId, String oldText, long editDate) {
        if (!ColgramConfig.isEditHistoryEnabled() || appContext == null) {
            return;
        }
        if (dialogId == 0 || messageId == 0 || oldText == null || oldText.trim().isEmpty()) {
            return;
        }
        int acc = resolveAccountOrSelected(account);
        ColgramDatabase.getInstance(appContext).saveMessageEdit(acc, dialogId, messageId, oldText, editDate);
        if (shouldDispatchNotificationCategory(ColgramNotificationPrefs.CAT_EDITED)) {
            try {
                DialogNotificationMeta meta = resolveDialogNotificationMeta(acc, dialogId, messageId, null, null, null);
                ColgramNotificationCenter.notifyEditedMessage(
                        acc, dialogId, meta.isMuted, meta.isChannel, meta.isSelfAction, meta.chatTitle, oldText, null);
            } catch (Throwable ignored) {}
        }
    }

    private static final long FORCE_PURGE_TTL_MS = 30_000L;
    public static final int MAX_FORCE_PURGED_KEYS = 1024;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> FORCE_PURGED_KEYS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void markForcePurged(long dialogId, int messageId) {
        markForcePurged(resolveSelectedAccount(), dialogId, messageId);
    }

    public static void markForcePurged(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return;
        long now = System.currentTimeMillis();
        FORCE_PURGED_KEYS.put(accountMsgKey(account, dialogId, messageId), now);
        if (FORCE_PURGED_KEYS.size() > 512) {
            FORCE_PURGED_KEYS.entrySet().removeIf(e -> e.getValue() == null || (now - e.getValue()) > FORCE_PURGE_TTL_MS);
            if (FORCE_PURGED_KEYS.size() > MAX_FORCE_PURGED_KEYS) {
                int toDrop = FORCE_PURGED_KEYS.size() - MAX_FORCE_PURGED_KEYS;
                java.util.Iterator<String> it = FORCE_PURGED_KEYS.keySet().iterator();
                while (toDrop > 0 && it.hasNext()) {
                    it.next();
                    it.remove();
                    toDrop--;
                }
            }
        }
    }

    public static int getForcePurgedCacheSizeForTest() {
        return FORCE_PURGED_KEYS.size();
    }

    /** Completely removes deleted tombstones and saved edit/media revisions for a message batch. */
    public static void purgeMessagesCompletely(long dialogId, java.util.Collection<Integer> messageIds) {
        purgeMessagesCompletely(resolveSelectedAccount(), dialogId, messageIds);
    }

    public static void purgeMessagesCompletely(int account, long dialogId, java.util.Collection<Integer> messageIds) {
        if (dialogId == 0 || messageIds == null || messageIds.isEmpty()) return;
        final int acc = resolveAccountOrSelected(account);
        java.util.ArrayList<Integer> validIds = null;
        for (Integer id : messageIds) {
            if (id != null && id != 0) {
                markForcePurged(acc, dialogId, id);
                if (isValidMessageIdForDialog(dialogId, id)) {
                    if (validIds == null) {
                        validIds = new java.util.ArrayList<>(messageIds.size());
                    }
                    validIds.add(id);
                }
            }
        }
        if (validIds != null && appContext != null) {
            final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
            final java.util.ArrayList<Integer> toPurge = validIds;
            db.purgeMessagesMemoryOnly(acc, dialogId, toPurge);
            editHistoryExecutor.execute(() -> db.purgeMessagesFromDiskOnly(acc, dialogId, toPurge));
        }
    }

    public static boolean isForcePurged(long dialogId, int messageId) {
        return isForcePurged(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean isForcePurged(int account, long dialogId, int messageId) {
        if (dialogId == 0 || messageId == 0) return false;
        long now = System.currentTimeMillis();
        Long ts = FORCE_PURGED_KEYS.get(accountMsgKey(account, dialogId, messageId));
        return ts != null && now - ts <= FORCE_PURGE_TTL_MS;
    }

    /**
     * TTL-backed check so local deletion + asynchronous server TL_updateDeleteMessages echo both
     * recognize the intentional double-delete purge without premature single-use consumption!
     */
    public static boolean consumeForcePurged(long dialogId, int messageId) {
        return isForcePurged(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean consumeForcePurged(int account, long dialogId, int messageId) {
        return isForcePurged(account, dialogId, messageId);
    }

    /**
     * HOOK: Called from ChatMessageCell when drawing or binding a message bubble.
     */
    public static boolean isMessageMarkedDeleted(long dialogId, int messageId) {
        return isMessageMarkedDeleted(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean isMessageMarkedDeleted(int account, long dialogId, int messageId) {
        if (!ColgramConfig.isAntiDeleteEnabled() || appContext == null || !isValidMessageIdForDialog(dialogId, messageId)) {
            return false;
        }
        try {
            return ColgramDatabase.getInstance(appContext).isMessageDeleted(resolveAccountOrSelected(account), dialogId, messageId);
        } catch (Throwable t) {
            ColgramCrashGuard.recordNonFatal("hook_is_msg_del", t);
            return false;
        }
    }

    /**
     * Returns all locally preserved deleted message IDs for a dialog so storage cleanup/sync
     * never wipes anti-deleted messages or their attached media rows from SQLite.
     */
    public static java.util.List<Integer> getPreservedDeletedMessageIds(long dialogId) {
        return getPreservedDeletedMessageIds(resolveSelectedAccount(), dialogId);
    }

    public static java.util.List<Integer> getPreservedDeletedMessageIds(int account, long dialogId) {
        if (!ColgramConfig.isAntiDeleteEnabled() || appContext == null || dialogId == 0
                || ColgramConfig.isAllowDeleteForDialog(dialogId)) {
            return new java.util.ArrayList<>();
        }
        return ColgramDatabase.getInstance(appContext).getDeletedMessageIdsForDialog(resolveAccountOrSelected(account), dialogId);
    }

    /**
     * Builds the canonical set of dialog keys (PM, group, or channel negative + legacy positive ID)
     * for bulk-cleaning locally preserved deleted messages without touching any other dialog.
     */
    public static java.util.ArrayList<Long> buildCleanupDialogKeys(long dialogId, long channelId) {
        java.util.ArrayList<Long> keys = new java.util.ArrayList<>(3);
        if (channelId > 0L) {
            long negChan = -channelId;
            keys.add(negChan);
            if (dialogId != 0L && dialogId != negChan) {
                keys.add(dialogId);
            }
            if (channelId != dialogId) {
                keys.add(channelId);
            }
        } else if (dialogId != 0L) {
            keys.add(dialogId);
        }
        return keys;
    }

    /**
     * Collects ALL locally saved deleted message IDs for the given chat/group/channel regardless
     * of whether anti-delete is currently toggled on/off for that dialog.
     */
    public static java.util.ArrayList<Integer> collectSavedDeletedMessageIdsForCleanup(
            int account, long dialogId, long channelId) {
        java.util.ArrayList<Integer> result = new java.util.ArrayList<>();
        if (appContext == null) return result;
        java.util.ArrayList<Long> keys = buildCleanupDialogKeys(dialogId, channelId);
        if (keys.isEmpty()) return result;
        int acc = resolveAccountOrSelected(account);
        ColgramDatabase db = ColgramDatabase.getInstance(appContext);
        java.util.LinkedHashSet<Integer> seen = new java.util.LinkedHashSet<>();
        for (int i = 0; i < keys.size(); i++) {
            java.util.List<Integer> ids = db.getDeletedMessageIdsForDialog(acc, keys.get(i));
            if (ids == null) continue;
            for (int j = 0; j < ids.size(); j++) {
                Integer mid = ids.get(j);
                if (mid != null && isValidMessageIdForDialog(keys.get(i), mid)) {
                    seen.add(mid);
                }
            }
        }
        result.addAll(seen);
        return result;
    }

    /**
     * Permanently purges a confirmed batch of locally saved deleted messages from ColgramDatabase
     * (in-memory tombstones synchronously + SQLite/preview files asynchronously) across canonical
     * and legacy channel dialog keys without touching real non-deleted messages or other dialogs.
     */
    public static int purgeSavedDeletedMessagesBatch(
            int account, long dialogId, long channelId, java.util.Collection<Integer> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) return 0;
        java.util.ArrayList<Long> keys = buildCleanupDialogKeys(dialogId, channelId);
        if (keys.isEmpty()) return 0;
        java.util.LinkedHashSet<Integer> uniqueValid = new java.util.LinkedHashSet<>();
        for (Integer mid : messageIds) {
            if (mid != null && isValidMessageIdForDialog(dialogId, mid)) {
                uniqueValid.add(mid);
            }
        }
        if (uniqueValid.isEmpty()) return 0;
        java.util.ArrayList<Integer> batch = new java.util.ArrayList<>(uniqueValid);
        int acc = resolveAccountOrSelected(account);
        for (int i = 0; i < keys.size(); i++) {
            long key = keys.get(i);
            purgeMessagesCompletely(acc, key, batch);
            if (appContext != null) {
                try {
                    ColgramInfiniteStorage.unpinAntiDeleteMessages(appContext, acc, key, batch);
                } catch (Throwable ignored) {}
            }
        }
        return batch.size();
    }

    /** Formats a Russian pluralized count for bulk-cleared deleted messages (e.g. "5 удалённых сообщений"). */
    public static String formatDeletedCleanupCountRu(int count) {
        int abs = Math.abs(count);
        int mod100 = abs % 100;
        int mod10 = mod100 % 10;
        if (mod100 >= 11 && mod100 <= 14) {
            return count + " удалённых сообщений";
        }
        if (mod10 == 1) {
            return count + " удалённое сообщение";
        }
        if (mod10 >= 2 && mod10 <= 4) {
            return count + " удалённых сообщения";
        }
        return count + " удалённых сообщений";
    }

    /**
     * HOOK: Called when user clicks "История правок" in context menu.
     *
     * NOTE ON MODULE BOUNDARIES: colgram-core compiles BEFORE TMessagesProj, so it
     * cannot reference org.telegram.ui.* classes. The Telegram-native BottomSheet
     * (ColgramEditHistorySheet) is therefore invoked directly by the patched
     * ChatActivity, which lives inside TMessagesProj. This method exists only as a
     * context/data accessor and a fallback dialog host.
     */
    public static void showEditHistory(Context context, long dialogId, int messageId) {
        // Fallback path only — the primary UI is the Telegram-native sheet invoked
        // from the patched ChatActivity.
        ColgramEditHistoryDialog.show(context, dialogId, messageId);
    }

    /**
     * Returns the edit history entries for a message, for use by the Telegram-native
     * history sheet that lives inside TMessagesProj.
     */
    public static java.util.List<ColgramDatabase.MessageEditEntry> getEditHistory(long dialogId, int messageId) {
        return getEditHistory(resolveSelectedAccount(), dialogId, messageId);
    }

    public static java.util.List<ColgramDatabase.MessageEditEntry> getEditHistory(int account, long dialogId, int messageId) {
        if (appContext == null) return new java.util.ArrayList<>();
        return ColgramDatabase.getInstance(appContext).getEditHistory(resolveAccountOrSelected(account), dialogId, messageId);
    }

    // --- Media revision history -------------------------------------------------
    //
    // Telegram does not version attachments. When a message's photo/video/document is
    // replaced by an edit, the old file reference is destroyed and only the caption
    // change would be recorded by hookOnMessageEdited. These three methods let the
    // patched MessagesController capture the outgoing attachment before it is lost,
    // and let the UI list / open the old revision afterwards.
    //
    // Module-boundary note: TMessagesProj resolves the actual local path (it owns
    // FileLoader / MessageObject) and passes it in as a plain String. colgram-core
    // never touches TLRPC or FileLoader.

    /**
     * Records an attachment that is about to be replaced by an edit.
     *
     * @param localPath path to a SANDBOX COPY of the old file, or null if the caller
     *                  could not produce one. A null path still records the revision
     *                  (name/size/type) so the history shows what used to be there;
     *                  {@link ColgramDatabase.MediaRevision#isRetrievable()} then
     *                  reports false and the UI offers no "open" action.
     */
    public static void hookOnMediaReplaced(long dialogId, int messageId, int mediaType,
                                           String localPath, String fileName, long fileSize,
                                           String mimeType, long remoteId, long editDate) {
        hookOnMediaReplaced(resolveSelectedAccount(), dialogId, messageId, mediaType, localPath, fileName, fileSize,
                mimeType, remoteId, editDate, null);
    }

    public static void hookOnMediaReplaced(long dialogId, int messageId, int mediaType,
                                           String localPath, String fileName, long fileSize,
                                           String mimeType, long remoteId, long editDate,
                                           String mediaTlB64) {
        hookOnMediaReplaced(resolveSelectedAccount(), dialogId, messageId, mediaType, localPath, fileName, fileSize,
                mimeType, remoteId, editDate, mediaTlB64);
    }

    public static void hookOnMediaReplaced(int account, long dialogId, int messageId, int mediaType,
                                           String localPath, String fileName, long fileSize,
                                           String mimeType, long remoteId, long editDate,
                                           String mediaTlB64) {
        if (!ColgramConfig.isEditHistoryEnabled() || appContext == null) return;
        if (dialogId == 0 || messageId == 0) return;
        int acc = resolveAccountOrSelected(account);
        if (localPath != null && !localPath.isEmpty()) {
            ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(appContext, acc, dialogId, messageId, localPath);
        }
        ColgramDatabase.getInstance(appContext).saveMediaRevision(
                acc, dialogId, messageId, mediaType, localPath, fileName, fileSize,
                mimeType, remoteId, editDate, mediaTlB64);
    }

    /**
     * Offloads revision sandbox copy (SHA-256/fsync/dedup) AND SQLite persistence onto
     * editHistoryExecutor so neither the UI thread nor Telegram's message loop ever ANRs.
     */
    public static void hookOnMediaReplacedAsync(long dialogId, int messageId, int mediaType,
                                                String sourcePath, String fileName, long fileSize,
                                                String mimeType, long remoteId, long editDate) {
        hookOnMediaReplacedAsync(resolveSelectedAccount(), dialogId, messageId, mediaType, sourcePath, fileName, fileSize,
                mimeType, remoteId, editDate, null);
    }

    public static void hookOnMediaReplacedAsync(long dialogId, int messageId, int mediaType,
                                                String sourcePath, String fileName, long fileSize,
                                                String mimeType, long remoteId, long editDate,
                                                String mediaTlB64) {
        hookOnMediaReplacedAsync(resolveSelectedAccount(), dialogId, messageId, mediaType, sourcePath, fileName, fileSize,
                mimeType, remoteId, editDate, mediaTlB64);
    }

    public static void hookOnMediaReplacedAsync(int account, long dialogId, int messageId, int mediaType,
                                                String sourcePath, String fileName, long fileSize,
                                                String mimeType, long remoteId, long editDate,
                                                String mediaTlB64) {
        if (!ColgramConfig.isEditHistoryEnabled() || appContext == null) return;
        if (dialogId == 0 || messageId == 0) return;
        final Context ctx = appContext;
        final int acc = resolveAccountOrSelected(account);
        final java.util.function.Supplier<String> spoolSupplier = () -> formatMediaSpoolLine(
                acc, dialogId, messageId, mediaType, sourcePath,
                fileName, fileSize, mimeType, remoteId, editDate, mediaTlB64);
        mediaCopyExecutor.execute(new SpoolableTask(spoolSupplier, () -> {
            String finalPath = null;
            boolean verifiedFile = false;
            if (sourcePath != null && !sourcePath.isEmpty()) {
                try {
                    File src = new File(sourcePath);
                    File histDir = new File(ctx.getFilesDir(), "media_history");
                    if (src.isFile() && src.length() > 0) {
                        if (src.getAbsolutePath().startsWith(histDir.getAbsolutePath())) {
                            finalPath = src.getAbsolutePath();
                            verifiedFile = true;
                        } else {
                            finalPath = colgramCopyRevisionFile(sourcePath, fileName);
                            verifiedFile = finalPath != null;
                        }
                    }
                } catch (Throwable t) {
                    ColgramCrashGuard.recordNonFatal("media_rev_copy", t);
                }
            }
            long actualSize = fileSize;
            if (finalPath != null && actualSize <= 0L) {
                try {
                    long len = new File(finalPath).length();
                    if (len > 0L) actualSize = len;
                } catch (Throwable ignored) {}
            }
            final String fp = finalPath;
            final long sz = actualSize;
            final boolean vf = verifiedFile;
            if (fp != null && !fp.isEmpty()) {
                ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, fp);
            } else if (sourcePath != null && !sourcePath.isEmpty()) {
                ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, sourcePath);
            }
            editHistoryExecutor.execute(new SpoolableTask(spoolSupplier, () -> ColgramDatabase.getInstance(ctx).saveMediaRevision(
                    acc, dialogId, messageId, mediaType, fp, fileName, sz,
                    mimeType, remoteId, editDate, mediaTlB64, vf)));
        }));
    }

    /** Persists inline stripped/cached JPEG bytes into media_history as an instant preview fallback. */
    public static String colgramWriteRevisionBytes(byte[] bytes, String suggestedName) {
        if (appContext == null || bytes == null || bytes.length == 0) return null;
        try {
            File dir = new File(appContext.getFilesDir(), "media_history");
            if (!dir.exists() && !dir.mkdirs()) return null;
            ColgramStorageSandbox.ensureDirWithNoMedia(dir);
            String name = (suggestedName == null || suggestedName.trim().isEmpty())
                    ? "preview.jpg" : suggestedName.trim();
            name = name.replace('/', '_').replace('\\', '_').replace("..", "_");
            File out = new File(dir, System.currentTimeMillis() + "_thumb_" + name);
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            return out.isFile() && out.length() > 0 ? out.getAbsolutePath() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Offloads FileLoader media_history copy + TABLE_MEDIA.local_path backfill onto editHistoryExecutor (zero main-thread I/O). */
    public static void backfillMediaRevisionFileAsync(long dialogId, int messageId, long remoteId,
                                                      String downloadedSourcePath, String fileName, long fileSize) {
        backfillMediaRevisionFileAsync(resolveSelectedAccount(), dialogId, messageId, remoteId,
                downloadedSourcePath, fileName, fileSize);
    }

    public static void backfillMediaRevisionFileAsync(int account, long dialogId, int messageId, long remoteId,
                                                      String downloadedSourcePath, String fileName, long fileSize) {
        if (appContext == null || dialogId == 0L || messageId == 0
                || downloadedSourcePath == null || downloadedSourcePath.isEmpty()) {
            return;
        }
        final Context ctx = appContext;
        final int acc = resolveAccountOrSelected(account);
        mediaCopyExecutor.execute(() -> {
            String sandbox = colgramCopyRevisionFile(downloadedSourcePath, fileName);
            if (sandbox != null) {
                ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, sandbox);
                long sz = fileSize;
                try {
                    long len = new File(sandbox).length();
                    if (len > 0L) sz = len;
                } catch (Throwable ignored) {}
                final long finalSz = sz;
                editHistoryExecutor.execute(() -> ColgramDatabase.getInstance(ctx).updateMediaRevisionLocalPath(
                        acc, dialogId, messageId, remoteId, sandbox, finalSz));
            }
        });
    }

    /** All stored media revisions of a message, oldest first. */
    public static java.util.List<ColgramDatabase.MediaRevision> getMediaRevisions(long dialogId, int messageId) {
        return getMediaRevisions(resolveSelectedAccount(), dialogId, messageId);
    }

    public static java.util.List<ColgramDatabase.MediaRevision> getMediaRevisions(int account, long dialogId, int messageId) {
        if (appContext == null) return new java.util.ArrayList<>();
        return ColgramDatabase.getInstance(appContext).getMediaRevisions(resolveAccountOrSelected(account), dialogId, messageId);
    }

    /**
     * Copies a file into the Colgram sandbox so a revision survives Telegram's own
     * cache eviction. Returns the destination path, or null on any failure.
     *
     * Deliberately tolerant: a revision whose copy failed is still worth recording,
     * so the caller must handle null rather than treat it as an error.
     */
    private static final class CachedRevisionCopy {
        final String dstPath;
        final long srcLen;
        final long srcMtime;

        CachedRevisionCopy(String dstPath, long srcLen, long srcMtime) {
            this.dstPath = dstPath;
            this.srcLen = srcLen;
            this.srcMtime = srcMtime;
        }
    }

    private static final java.util.Map<String, CachedRevisionCopy> RECENT_REVISION_COPIES =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, CachedRevisionCopy>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, CachedRevisionCopy> eldest) {
                    return size() > 256;
                }
            });

    private static String canonicalPathOrAbs(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Throwable ignored) {
            return f.getAbsolutePath();
        }
    }

    public static String colgramCopyRevisionFile(String sourcePath, String suggestedName) {
        if (appContext == null || sourcePath == null || sourcePath.isEmpty()) return null;
        try {
            File src = new File(sourcePath);
            if (!src.isFile()) return null;
            long srcLen = src.length();
            if (srcLen <= 0L) return null;
            long srcMtime = src.lastModified();

            File dir = new File(appContext.getFilesDir(), "media_history");
            if (!dir.exists() && !dir.mkdirs()) return null;
            String dirCanon = canonicalPathOrAbs(dir);
            String srcCanon = canonicalPathOrAbs(src);
            String dirPrefix = dirCanon.endsWith(File.separator) ? dirCanon : (dirCanon + File.separator);
            if (srcCanon.startsWith(dirPrefix) && !src.getName().endsWith(".cgtmp")) {
                return src.getAbsolutePath();
            }

            String cacheKey = dirCanon + "\n" + srcCanon;
            CachedRevisionCopy cached = RECENT_REVISION_COPIES.get(cacheKey);
            if (cached != null && srcMtime > 0L && cached.srcLen == srcLen && cached.srcMtime == srcMtime) {
                File existingDst = new File(cached.dstPath);
                if (existingDst.isFile() && existingDst.length() == srcLen) {
                    return existingDst.getAbsolutePath();
                }
                RECENT_REVISION_COPIES.remove(cacheKey);
            }

            ColgramStorageSandbox.ensureDirWithNoMedia(dir);

            String name = (suggestedName == null || suggestedName.trim().isEmpty())
                    ? src.getName() : suggestedName.trim();
            // Strip anything path-like so a crafted name cannot escape the sandbox.
            name = name.replace('/', '_').replace('\\', '_').replace("..", "_");
            if (name.length() > 120) {
                String ext = "";
                int dot = name.lastIndexOf('.');
                if (dot > 0) ext = name.substring(dot);
                name = name.substring(0, Math.max(1, 120 - ext.length())) + ext;
            }

            File dst = ColgramStorageOptimizer.copyOrDeduplicateToDir(
                    src, dir, System.currentTimeMillis() + "_" + name);
            if (dst != null && dst.isFile() && dst.length() > 0L) {
                String dstPath = dst.getAbsolutePath();
                if (srcMtime > 0L) {
                    RECENT_REVISION_COPIES.put(cacheKey, new CachedRevisionCopy(dstPath, srcLen, srcMtime));
                }
                return dstPath;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Moves live-snapshot revision file copying off the caller thread (e.g. MessagesController
     * stageQueue / UI thread) onto {@code mediaCopyExecutor}. Immediately records {@code sourcePath}
     * in {@code LIVE_MEDIA_SNAPSHOTS}, then replaces it with the deduplicated sandbox copy once done.
     */
    public static void copyRevisionFileAsync(int account, long dialogId, int messageId, int mediaType,
                                             String sourcePath, String fileName, long fileSize,
                                             String mimeType, long remoteId, String mediaTlB64) {
        if (dialogId == 0L || messageId == 0 || remoteId == 0L) return;
        final int acc = resolveAccountOrSelected(account);
        recordLiveMediaSnapshot(acc, dialogId, messageId, mediaType, sourcePath, fileName, fileSize, mimeType, remoteId, mediaTlB64);
        if (appContext == null || sourcePath == null || sourcePath.isEmpty()) return;
        final Context ctx = appContext;
        mediaCopyExecutor.execute(() -> {
            String copied = colgramCopyRevisionFile(sourcePath, fileName);
            if (copied == null || copied.isEmpty()) return;
            long resolvedSize = fileSize;
            if (resolvedSize <= 0L) {
                try {
                    long len = new File(copied).length();
                    if (len > 0L) resolvedSize = len;
                } catch (Throwable ignored) {}
            }
            String key = accountMsgKey(acc, dialogId, messageId);
            synchronized (LIVE_MEDIA_SNAPSHOTS) {
                LiveMediaSnapshot cur = LIVE_MEDIA_SNAPSHOTS.get(key);
                if (cur != null && cur.remoteId == remoteId) {
                    String mergedTl = (cur.mediaTlB64 != null && !cur.mediaTlB64.isEmpty())
                            ? cur.mediaTlB64 : mediaTlB64;
                    LIVE_MEDIA_SNAPSHOTS.put(key, new LiveMediaSnapshot(
                            cur.mediaType, copied, cur.fileName,
                            resolvedSize > 0L ? resolvedSize : cur.fileSize,
                            cur.mimeType, cur.remoteId, mergedTl));
                }
            }
            if (isMessageMarkedDeleted(acc, dialogId, messageId)) {
                ColgramInfiniteStorage.promoteDeletedMediaToPermanentPin(ctx, acc, dialogId, messageId, copied);
            }
        });
    }

    /** Generic async revision-file copy onto {@code mediaCopyExecutor} with optional completion callback. */
    public static void copyRevisionFileAsync(String sourcePath, String suggestedName,
                                             java.util.function.Consumer<String> onCopied) {
        if (sourcePath == null || sourcePath.isEmpty()) {
            if (onCopied != null) onCopied.accept(null);
            return;
        }
        mediaCopyExecutor.execute(() -> {
            String copied = colgramCopyRevisionFile(sourcePath, suggestedName);
            if (onCopied != null) {
                try {
                    onCopied.accept(copied);
                } catch (Throwable ignored) {}
            }
        });
    }

    /** Existence probe used to gate the "Media History" menu entry. */
    public static boolean hasMediaRevisions(long dialogId, int messageId) {
        return hasMediaRevisions(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean hasMediaRevisions(int account, long dialogId, int messageId) {
        if (appContext == null) return false;
        return ColgramDatabase.getInstance(appContext).hasMediaRevisions(resolveAccountOrSelected(account), dialogId, messageId);
    }

    /**
     * HOOK: Called from FileLoader and AndroidUtilities when resolving storage paths.
     */
    public static File hookGetDirectory(int type) {
        if (!ColgramConfig.isSandboxStorageEnabled() || appContext == null) {
            return null; // Let Telegram handle default path
        }
        return ColgramStorageSandbox.getSandboxedDirectory(appContext, type);
    }

    /**
     * HOOK: Called from FileLoader when deleting media files.
     * Prevents unlinking media for preserved messages.
     */
    public static boolean shouldPreventMediaDeletion(File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        if (ColgramInfiniteStorage.isAntiDeletePinned(file)) {
            return true;
        }
        if (!ColgramConfig.isPreserveMediaEnabled()) {
            return false;
        }
        // Only protect preserved revision archives, wallpapers, and explicitly vaulted media —
        // never block Telegram's Clear Cache / LRU eviction on ordinary temporary cache files.
        String p = file.getAbsolutePath().replace('\\', '/').toLowerCase(java.util.Locale.US);
        return p.contains("/media_history/")
                || p.contains("/colgram_wallpapers/")
                || p.contains("/colgram_vault/")
                || p.contains("/colgram_preserved/")
                || p.contains("/.colgram_cas/");
    }

    /**
     * HOOK: Called from MessagesController before sending messages.readHistory / channels.readHistory.
     */
    public static boolean shouldPreventReadReceipt(long dialogId) {
        return ColgramGhostMode.shouldPreventReadReceipt(dialogId);
    }

    /**
     * HOOK: Called from MessagesController before sending messages.setTyping.
     */
    public static boolean shouldPreventTypingStatus(long dialogId) {
        return ColgramGhostMode.shouldPreventTypingStatus(dialogId);
    }

    /**
     * HOOK: Called from ConnectionsManager / AccountInstance before sending online status ping.
     */
    public static boolean shouldStayOffline() {
        return ColgramGhostMode.shouldStayOffline();
    }

    /**
     * HOOK: Called from MessagesController / ConnectionsManager to keep account online periodically.
     */
    public static boolean shouldStayAlwaysOnline() {
        return ColgramGhostMode.shouldStayAlwaysOnline();
    }

    /**
     * HOOK: Called from BaseFragment / ChatActivity window setup.
     */
    public static boolean shouldBypassFlagSecure() {
        return ColgramGhostMode.shouldBypassFlagSecure();
    }

    /** Suppresses outgoing screenshot notification packets in private & secret chats. */
    public static boolean shouldHideScreenshotNotify() {
        return ColgramConfig.isHideScreenshotNotifyEnabled();
    }

    /** Allows viewing, re-opening, saving, and forwarding view-once / TTL media without expiry. */
    public static boolean shouldUnlockOneTimeMedia() {
        return ColgramConfig.isSaveOneTimeMediaEnabled();
    }

    /** Unified noforwards / save-restricted bypass gate across ChatActivity, PhotoViewer, ProfileActivity, and Stories. */
    public static boolean shouldBypassNoForwards() {
        return ColgramPremiumConfig.isBypassNoForwardsEnabled() || shouldUnlockOneTimeMedia();
    }

    /** Views stories anonymously without reporting stories.readStories to Telegram servers. */
    public static boolean shouldUseStealthStories() {
        return ColgramConfig.isStealthStoriesEnabled();
    }

    /** Strips original sender attribution ("Forwarded from") by default when forwarding. */
    public static boolean shouldForwardNoQuote() {
        return ColgramConfig.isForwardNoQuoteEnabled();
    }

    /** Masks the user's own phone number inside local UI surfaces (drawer/settings/profile). */
    public static boolean shouldHidePhoneLocally() {
        return ColgramConfig.isHidePhoneLocalEnabled();
    }

    /** Formats a phone string safely when local phone hiding is enabled. */
    public static String maskLocalPhone(String phone) {
        if (!shouldHidePhoneLocally() || phone == null || phone.isEmpty()) {
            return phone;
        }
        return "••••••••";
    }

    /** Requires confirmation before starting an outgoing voice/video call. */
    public static boolean shouldConfirmCalls() {
        return ColgramConfig.isConfirmCallsEnabled();
    }

    /** Requires confirmation before sending a sticker or GIF tap. */
    public static boolean shouldConfirmStickers() {
        return ColgramConfig.isConfirmStickersEnabled();
    }

    /** Prompts before opening an external hyperlink from chat or profile. */
    public static boolean shouldConfirmLinks() {
        return ColgramConfig.isConfirmLinksEnabled();
    }

    // --- Per-user notification blocking -----------------------------------------

    /**
     * HOOK: Called when a message arrives, to decide whether this sender's message should
     * be kept silent.
     *
     * Scope, deliberately: this suppresses NOTIFICATIONS only. The message is still stored,
     * still appears in the chat, and I can still reply normally. The point is that a
     * specific user pinging me inside a group does not produce a buzz, a badge or a
     * notification row.
     *
     * @param senderUserId the author of the incoming message, 0 when unknown
     */
    public static boolean shouldSilenceNotificationsFrom(long senderUserId) {
        return shouldSilenceNotificationsFrom(resolveSelectedAccount(), senderUserId);
    }

    public static boolean shouldSilenceNotificationsFrom(int account, long senderUserId) {
        if (senderUserId == 0 || appContext == null) return false;
        // MessageObject.getFromChatId() resolves from_id, which for a channel post is the
        // CHANNEL id, not a user. Restrict this to the user id space so a muted user can
        // never accidentally collide with a channel.
        if (senderUserId < 0) return false;
        return ColgramDatabase.getInstance(appContext).isNotificationsBlockedFrom(resolveAccountOrSelected(account), senderUserId);
    }

    public static void setNotificationsBlocked(long userId, boolean blocked) {
        setNotificationsBlocked(resolveSelectedAccount(), userId, blocked);
    }

    public static void setNotificationsBlocked(int account, long userId, boolean blocked) {
        if (userId == 0 || appContext == null) return;
        final int acc = resolveAccountOrSelected(account);
        final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
        if (blocked) {
            db.blockNotificationsFromMemoryOnly(acc, userId);
            hookIoExecutor.execute(() -> db.blockNotificationsFromDiskOnly(acc, userId));
        } else {
            db.unblockNotificationsFromMemoryOnly(acc, userId);
            hookIoExecutor.execute(() -> db.unblockNotificationsFromDiskOnly(acc, userId));
        }
    }

    public static boolean isNotificationsBlocked(long userId) {
        return isNotificationsBlocked(resolveSelectedAccount(), userId);
    }

    public static boolean isNotificationsBlocked(int account, long userId) {
        if (userId == 0 || appContext == null) return false;
        return ColgramDatabase.getInstance(appContext).isNotificationsBlockedFrom(resolveAccountOrSelected(account), userId);
    }

    // NOTE: the settings / plugins screens are the Telegram-native BaseFragment
    // implementation deployed from scripts/templates/ into org.telegram.ui. The old
    // Activity-based colgram-core versions were deleted because they hardcoded a dark
    // palette (white-on-dark text that was unreadable in the light theme) and had
    // drifted out of sync with the themed screens. Entry points live in the patcher,
    // which calls presentFragment(new ColgramSettingsActivity()) etc.

    // --- Phone number auto-hide -------------------------------------------------

    /**
     * HOOK: called from MessagesController after privacy rules are first synced.
     *
     * Returns true exactly once per account, so the caller issues a single
     * account.setPrivacy(phone -> nobody) request instead of repeating it on every
     * rules update. Once marked, this returns false forever for that account.
     */
    public static boolean shouldAutoHidePhoneNumber(int account) {
        if (appContext == null) return false;
        // Respect the user-level toggle: if the feature is off, never fire.
        if (!ColgramConfig.isAutoHidePhoneEnabled()) return false;
        if (account >= 0 && account < phoneHiddenCache.length) {
            Boolean cached = phoneHiddenCache[account];
            if (cached != null) return !cached;
        }
        try {
            SharedPreferences p = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            boolean alreadyHidden = p.getBoolean("phone_hidden_" + account, false);
            if (account >= 0 && account < phoneHiddenCache.length) {
                phoneHiddenCache[account] = alreadyHidden;
            }
            return !alreadyHidden;
        } catch (Throwable t) {
            return false;
        }
    }

    public static long normalizeEpochMillis(long ts) {
        if (ts <= 0L) return System.currentTimeMillis();
        return ts < 100_000_000_000L ? ts * 1000L : ts;
    }

    /** HOOK: records that the phone-number privacy request has been accepted. */
    public static void markPhoneNumberHidden(int account) {
        if (account >= 0 && account < phoneHiddenCache.length) {
            phoneHiddenCache[account] = Boolean.TRUE;
        }
        if (appContext == null) return;
        try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean("phone_hidden_" + account, true).apply();
        } catch (Throwable ignored) {}
    }

    // --- Built-in Defender Bot hooks ("Бот-защитник Colgram") -----------------

    /** True when WebRTC direct P2P / STUN IP negotiation must be blocked to prevent IP leaks in calls. */
    public static boolean shouldBlockVoipP2p() {
        return ColgramConfig.isDefenderBlockVoipP2pEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()
                || ColgramConfig.isStrictProxySecurityEnabled();
    }

    /** True when Mini App / WebView geolocation access must be denied unconditionally. */
    public static boolean shouldBlockBotLocation() {
        return ColgramConfig.isDefenderBlockBotLocationEnabled() || ColgramConfig.isMaxAnonymityEnabled();
    }

    /** True when WebView file access, mixed HTTP content, and 3rd-party cookies must be blocked. */
    public static boolean shouldHardenWebView() {
        return ColgramConfig.isDefenderWebViewHardeningEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()
                || ColgramConfig.isStrictProxySecurityEnabled();
    }

    /** Blocks foreign upstream Telegram APK popups signed by DrKLO/Telegram's incompatible keystore. */
    public static boolean shouldBlockForeignAppUpdate() {
        return true;
    }

    /** Strips UTM/fbclid/yclid/ref tracking parameters from external links when enabled. */
    public static String sanitizeOutgoingOrOpenedUrl(String rawUrl) {
        if (rawUrl == null || !ColgramConfig.isDefenderStripTrackersEnabled()) {
            return rawUrl;
        }
        ColgramSecurityPolicy.SanitizedUrlResult result = ColgramSecurityPolicy.sanitizeTrackingUrl(rawUrl);
        if (result.strippedCount > 0) {
            ColgramConfig.addDefenderTrackersStripped(result.strippedCount);
        }
        return result.url;
    }

    /** Replaces real Build.MODEL / manufacturer inside WebView and Mini App User-Agents only when cloaking is active. */
    public static String cloakWebViewUserAgent(String originalUa, boolean isBot, String appVersionName, String perfClass) {
        boolean cloak = ColgramConfig.isCloakEnabled() || ColgramConfig.isMaxAnonymityEnabled();
        return ColgramSecurityPolicy.buildCloakedWebViewUserAgent(
                originalUa,
                ColgramCloak.getEffectiveDeviceModel(),
                ColgramCloak.getEffectiveSystemVersion(),
                cloak,
                isBot,
                appVersionName,
                perfClass);
    }

    /** Returns JS shim spoofing Client Hints / navigator / WebGL renderer and blocking WebRTC for WebViews. */
    public static String buildWebViewSpoofJs() {
        boolean cloak = ColgramConfig.isCloakEnabled() || ColgramConfig.isMaxAnonymityEnabled();
        boolean blockWebRtc = ColgramConfig.isDefenderWebViewHardeningEnabled()
                || ColgramConfig.isMaxAnonymityEnabled()
                || shouldHardenWebView();
        return ColgramSecurityPolicy.buildWebViewSpoofJs(
                ColgramCloak.getEffectiveDeviceModel(),
                ColgramCloak.getEffectiveSystemVersion(),
                cloak,
                ColgramConfig.isMaxAnonymityEnabled(),
                blockWebRtc);
    }

    // --- Anti-Ping Collapsed Stubs, Interaction Cache, Shadow Vault & Hard Cap hooks ---

    public static final int MAX_EXPANDED_SPAM_SESSION_KEYS = 512;
    private static final java.util.Map<String, Boolean> expandedSpamSessionKeys =
            new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_EXPANDED_SPAM_SESSION_KEYS;
                }
            };
    private static volatile boolean hasExpandedSpamSessionKeys = false;

    public static void recordCollapsedSpam(long dialogId, int messageId, long senderId, String reason) {
        recordCollapsedSpam(resolveSelectedAccount(), dialogId, messageId, senderId, reason);
    }

    public static void recordCollapsedSpam(int account, long dialogId, int messageId, long senderId, String reason) {
        if (appContext == null || dialogId == 0L || messageId == 0) return;
        final int acc = resolveAccountOrSelected(account);
        final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
        db.recordCollapsedSpamMemoryOnly(acc, dialogId, messageId, reason);
        hookIoExecutor.execute(() -> db.recordCollapsedSpamDiskOnly(acc, dialogId, messageId, senderId, reason));
    }

    public static boolean isMessageCollapsedSpam(long dialogId, int messageId) {
        return isMessageCollapsedSpam(resolveSelectedAccount(), dialogId, messageId);
    }

    public static boolean isMessageCollapsedSpam(int account, long dialogId, int messageId) {
        if (appContext == null || dialogId == 0L || messageId == 0) return false;
        if (!ColgramShieldConfig.isCollapseSpamPingsEnabled()) return false;
        int acc = resolveAccountOrSelected(account);
        // colgram-cg50-spam-expanded-fastpath
        if (hasExpandedSpamSessionKeys) {
            synchronized (expandedSpamSessionKeys) {
                if (expandedSpamSessionKeys.containsKey(accountMsgKey(acc, dialogId, messageId))) return false;
            }
        }
        return ColgramDatabase.getInstance(appContext).isCollapsedSpam(acc, dialogId, messageId);
    }

    public static String getCollapsedSpamReason(long dialogId, int messageId) {
        return getCollapsedSpamReason(resolveSelectedAccount(), dialogId, messageId);
    }

    public static String getCollapsedSpamReason(int account, long dialogId, int messageId) {
        if (appContext == null || dialogId == 0L || messageId == 0) return null;
        return ColgramDatabase.getInstance(appContext).getCollapsedSpamReason(resolveAccountOrSelected(account), dialogId, messageId);
    }

    public static void toggleExpandCollapsedSpam(long dialogId, int messageId) {
        toggleExpandCollapsedSpam(resolveSelectedAccount(), dialogId, messageId);
    }

    public static void toggleExpandCollapsedSpam(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId == 0) return;
        String key = accountMsgKey(account, dialogId, messageId);
        synchronized (expandedSpamSessionKeys) {
            if (expandedSpamSessionKeys.remove(key) == null) {
                expandedSpamSessionKeys.put(key, Boolean.TRUE);
            }
            hasExpandedSpamSessionKeys = !expandedSpamSessionKeys.isEmpty();
        }
    }

    static boolean isSpamExpandedInSessionForTest(int account, long dialogId, int messageId) {
        synchronized (expandedSpamSessionKeys) {
            return expandedSpamSessionKeys.containsKey(accountMsgKey(account, dialogId, messageId));
        }
    }

    public static int getExpandedSpamSessionSizeForTest() {
        synchronized (expandedSpamSessionKeys) {
            return expandedSpamSessionKeys.size();
        }
    }

    public static void clearCollapsedSpamHistory() {
        synchronized (expandedSpamSessionKeys) {
            expandedSpamSessionKeys.clear();
            hasExpandedSpamSessionKeys = false;
        }
        if (appContext == null) return;
        try {
            final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
            db.clearAllCollapsedSpamMemoryOnly();
            hookIoExecutor.execute(db::clearAllCollapsedSpamDiskOnly);
        } catch (Throwable ignored) {}
    }

    public static void clearCollapsedSpamHistory(int account) {
        final int acc = resolveAccountOrSelected(account);
        String prefix = acc + ":";
        synchronized (expandedSpamSessionKeys) {
            expandedSpamSessionKeys.keySet().removeIf(k -> k != null && k.startsWith(prefix));
            hasExpandedSpamSessionKeys = !expandedSpamSessionKeys.isEmpty();
        }
        if (appContext == null) return;
        try {
            final ColgramDatabase db = ColgramDatabase.getInstance(appContext);
            db.clearAllCollapsedSpamMemoryOnly(acc);
            hookIoExecutor.execute(() -> db.clearAllCollapsedSpamDiskOnly(acc));
        } catch (Throwable ignored) {}
    }

    public static void recordOutgoingUserInteraction(long userId) {
        ColgramSpamGuard.recordOutgoingInteraction(userId);
    }

    private static final int MAX_PENDING_SHADOW_RECORDS = 1024;
    private static final int SHADOW_FLUSH_IMMEDIATE_THRESHOLD = 128;
    private static final int SHADOW_FLUSH_CHUNK_SIZE = 256;
    private static final long SHADOW_FLUSH_DELAY_COOL_MS = 1_500L;
    private static final long SHADOW_FLUSH_DELAY_WARM_MS = 4_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, ColgramDatabase.ShadowMessageRecord> pendingShadowRecords =
            new java.util.concurrent.ConcurrentHashMap<>(128);
    private static final java.util.concurrent.atomic.AtomicBoolean shadowFlushScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean shadowFlushQueued =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static volatile java.util.function.Consumer<java.util.List<ColgramDatabase.ShadowMessageRecord>> shadowBatchSinkForTest;

    private static final ThreadLocal<java.util.List<ColgramDatabase.ShadowMessageRecord>> shadowBatchLocal =
            new ThreadLocal<>();

    /**
     * Zero-waste gate deciding whether an incoming message should be stored in Lazy Shadow Vault.
     * Always preserves PMs, Secret Chats, explicit previews, and dialogs when group/channel media
     * archival is enabled; skips muted broadcast channels / giant megagroups (and non-PM metadata
     * during thermal throttling or broadcast channels in Ultra Eco) to prevent SQLite/zlib storms.
     */
    public static boolean shouldCaptureShadowMetadata(int account, long dialogId, String previewPath) {
        if (dialogId == 0L) return false;
        if (!ColgramShieldConfig.isLazyShadowVaultEnabled()) return false;
        if (ColgramConfig.isAllowDeleteForDialog(dialogId)) return false;
        if (dialogId > 0L || isEncryptedDialogId(dialogId)) return true;
        if (previewPath != null && !previewPath.isEmpty()) return true;
        if (ColgramConfig.isAntiDeleteGroupsChannelsMediaEnabled()) return true;
        int acc = resolveAccountOrSelected(account);
        if (appContext != null && ColgramPowerGuard.isThermalThrottled(appContext)) {
            return false;
        }
        int flags = getCachedDialogFlags(acc, dialogId);
        if ((flags & DLG_FLAG_MUTED) != 0
                && (flags & (DLG_FLAG_BROADCAST_CHANNEL | DLG_FLAG_MEGAGROUP)) != 0) {
            return false;
        }
        if (ColgramOptimizer.getEcoMode() == ColgramOptimizer.ECO_ULTRA
                && (flags & DLG_FLAG_BROADCAST_CHANNEL) != 0) {
            return false;
        }
        return true;
    }

    private static long resolveShadowFlushDelayMs() {
        return isEcoOrCoolLockBackoffActive() ? SHADOW_FLUSH_DELAY_WARM_MS : SHADOW_FLUSH_DELAY_COOL_MS;
    }

    private static void enqueuePendingShadowRecord(ColgramDatabase.ShadowMessageRecord rec) {
        if (rec == null) return;
        String key = rec.account + ":" + rec.dialogId + ":" + rec.messageId;
        if (pendingShadowRecords.size() < MAX_PENDING_SHADOW_RECORDS || pendingShadowRecords.containsKey(key)) {
            pendingShadowRecords.compute(key, (k, existing) -> {
                if (existing == null) return rec;
                boolean incomingHasPreview = rec.previewPath != null && !rec.previewPath.isEmpty();
                boolean existingHasPreview = existing.previewPath != null && !existing.previewPath.isEmpty();
                if (!incomingHasPreview && existingHasPreview) {
                    return new ColgramDatabase.ShadowMessageRecord(
                            rec.account, rec.dialogId, rec.messageId, rec.senderId, rec.dateSec,
                            rec.mediaType, rec.mediaSize, rec.metaJson, existing.previewPath,
                            rec.dehydrated || existing.dehydrated, rec.capturedAtMs);
                }
                return rec;
            });
        }
        if (pendingShadowRecords.size() >= SHADOW_FLUSH_IMMEDIATE_THRESHOLD) {
            dispatchPendingShadowBatchFlush();
        } else {
            schedulePendingShadowBatchFlush(resolveShadowFlushDelayMs());
        }
    }

    private static void schedulePendingShadowBatchFlush(long delayMs) {
        if (!shadowFlushScheduled.compareAndSet(false, true)) return;
        try {
            hookIoExecutor.schedule(() -> {
                shadowFlushScheduled.set(false);
                if (!pendingShadowRecords.isEmpty()) {
                    dispatchPendingShadowBatchFlush();
                }
            }, Math.max(50L, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            shadowFlushScheduled.set(false);
            ColgramCrashGuard.recordNonFatal("shadow_flush_sched", t);
        }
    }

    private static void dispatchPendingShadowBatchFlush() {
        if (pendingShadowRecords.isEmpty()) return;
        if (!shadowFlushQueued.compareAndSet(false, true)) return;
        try {
            hookIoExecutor.execute(ColgramHookHandler::flushPendingShadowBatchOnHookIo);
        } catch (Throwable t) {
            shadowFlushQueued.set(false);
            if (!pendingShadowRecords.isEmpty()) {
                schedulePendingShadowBatchFlush(resolveShadowFlushDelayMs());
            }
        }
    }

    private static void flushPendingShadowBatchOnHookIo() {
        try {
            drainOneShadowBatchChunk();
        } finally {
            shadowFlushQueued.set(false);
            if (!pendingShadowRecords.isEmpty()) {
                long nextDelay = pendingShadowRecords.size() >= SHADOW_FLUSH_IMMEDIATE_THRESHOLD
                        ? 100L
                        : resolveShadowFlushDelayMs();
                schedulePendingShadowBatchFlush(nextDelay);
            }
        }
    }

    private static int drainOneShadowBatchChunk() {
        if (pendingShadowRecords.isEmpty()) return 0;
        java.util.ArrayList<ColgramDatabase.ShadowMessageRecord> batch =
                new java.util.ArrayList<>(Math.min(SHADOW_FLUSH_CHUNK_SIZE, pendingShadowRecords.size()));
        java.util.Iterator<java.util.Map.Entry<String, ColgramDatabase.ShadowMessageRecord>> it =
                pendingShadowRecords.entrySet().iterator();
        while (it.hasNext() && batch.size() < SHADOW_FLUSH_CHUNK_SIZE) {
            java.util.Map.Entry<String, ColgramDatabase.ShadowMessageRecord> entry = it.next();
            String k = entry.getKey();
            ColgramDatabase.ShadowMessageRecord v = entry.getValue();
            if (k != null && v != null && pendingShadowRecords.remove(k, v)) {
                batch.add(v);
            }
        }
        if (batch.isEmpty()) return 0;
        java.util.function.Consumer<java.util.List<ColgramDatabase.ShadowMessageRecord>> testSink = shadowBatchSinkForTest;
        if (testSink != null) {
            try {
                testSink.accept(batch);
            } catch (Throwable ignored) {}
            return batch.size();
        }
        Context ctx = appContext;
        if (ctx != null) {
            try {
                ColgramDatabase.getInstance(ctx).upsertShadowMessagesBatch(batch);
            } catch (Throwable ignored) {}
        }
        return batch.size();
    }

    static void setShadowBatchSinkForTest(
            java.util.function.Consumer<java.util.List<ColgramDatabase.ShadowMessageRecord>> sink) {
        shadowBatchSinkForTest = sink;
    }

    static int getPendingShadowRecordCountForTest() {
        return pendingShadowRecords.size();
    }

    static int flushPendingShadowRecordsSyncForTest() {
        int total = 0;
        while (!pendingShadowRecords.isEmpty()) {
            int n = drainOneShadowBatchChunk();
            if (n <= 0) break;
            total += n;
        }
        return total;
    }

    public static void beginShadowCaptureBatch() {
        if (shadowBatchLocal.get() == null) {
            shadowBatchLocal.set(new java.util.ArrayList<>());
        }
    }

    public static void flushShadowCaptureBatch() {
        java.util.List<ColgramDatabase.ShadowMessageRecord> batch = shadowBatchLocal.get();
        shadowBatchLocal.remove();
        if (batch == null || batch.isEmpty() || (appContext == null && shadowBatchSinkForTest == null)) return;
        for (int i = 0, n = batch.size(); i < n; i++) {
            ColgramDatabase.ShadowMessageRecord rec = batch.get(i);
            if (rec == null) continue;
            String key = rec.account + ":" + rec.dialogId + ":" + rec.messageId;
            if (pendingShadowRecords.size() < MAX_PENDING_SHADOW_RECORDS || pendingShadowRecords.containsKey(key)) {
                pendingShadowRecords.compute(key, (k, existing) -> {
                    if (existing == null) return rec;
                    boolean incomingHasPreview = rec.previewPath != null && !rec.previewPath.isEmpty();
                    boolean existingHasPreview = existing.previewPath != null && !existing.previewPath.isEmpty();
                    if (!incomingHasPreview && existingHasPreview) {
                        return new ColgramDatabase.ShadowMessageRecord(
                                rec.account, rec.dialogId, rec.messageId, rec.senderId, rec.dateSec,
                                rec.mediaType, rec.mediaSize, rec.metaJson, existing.previewPath,
                                rec.dehydrated || existing.dehydrated, rec.capturedAtMs);
                    }
                    return rec;
                });
            }
        }
        if (pendingShadowRecords.size() >= SHADOW_FLUSH_IMMEDIATE_THRESHOLD) {
            dispatchPendingShadowBatchFlush();
        } else {
            schedulePendingShadowBatchFlush(resolveShadowFlushDelayMs());
        }
    }

    /** Captures zlib-compressed metadata into Lazy Shadow Vault without network traffic. */
    public static void captureShadowMessageMetadata(long dialogId, int messageId, long senderId,
                                                  int dateSec, int mediaType, long mediaSize,
                                                  String metaJson, String previewPath) {
        captureShadowMessageMetadata(resolveSelectedAccount(), dialogId, messageId, senderId,
                dateSec, mediaType, mediaSize, metaJson, previewPath);
    }

    public static void captureShadowMessageMetadata(int account, long dialogId, int messageId, long senderId,
                                                  int dateSec, int mediaType, long mediaSize,
                                                  String metaJson, String previewPath) {
        if ((appContext == null && shadowBatchSinkForTest == null) || !isValidMessageIdForDialog(dialogId, messageId)) return;
        if (appContext != null) {
            ColgramShieldConfig.init(appContext);
        }
        final int acc = resolveAccountOrSelected(account);
        if (!shouldCaptureShadowMetadata(acc, dialogId, previewPath)) return;
        ColgramDatabase.ShadowMessageRecord rec = new ColgramDatabase.ShadowMessageRecord(
                acc, dialogId, messageId, senderId, dateSec, mediaType, mediaSize,
                metaJson, previewPath, false, System.currentTimeMillis());
        java.util.List<ColgramDatabase.ShadowMessageRecord> batch = shadowBatchLocal.get();
        if (batch != null) {
            if (batch.size() < MAX_PENDING_SHADOW_RECORDS) {
                batch.add(rec);
            }
            return;
        }
        enqueuePendingShadowRecord(rec);
    }

    /** Creates an offline <=480px WebP micro-preview ONLY from an already-loaded local image file. */
    public static void captureLazyShadowPhotoPreviewFromLoadedFile(long dialogId, int messageId,
                                                                   long senderId, int dateSec,
                                                                   long origSize, String metaJson,
                                                                   File alreadyLoadedImage) {
        captureLazyShadowPhotoPreviewFromLoadedFile(resolveSelectedAccount(), dialogId, messageId,
                senderId, dateSec, origSize, metaJson, alreadyLoadedImage);
    }

    public static void captureLazyShadowPhotoPreviewFromLoadedFile(int account, long dialogId, int messageId,
                                                                   long senderId, int dateSec,
                                                                   long origSize, String metaJson,
                                                                   File alreadyLoadedImage) {
        if (appContext == null || !isValidMessageIdForDialog(dialogId, messageId)) return;
        if (alreadyLoadedImage == null || !alreadyLoadedImage.isFile() || alreadyLoadedImage.length() <= 0L) return;
        ColgramShieldConfig.init(appContext);
        final int acc = resolveAccountOrSelected(account);
        if (!shouldCaptureShadowMetadata(acc, dialogId, null)) return;
        final long did = dialogId;
        final int mid = messageId;
        final long sid = senderId;
        final int dt = dateSec;
        final long os = origSize > 0L ? origSize : alreadyLoadedImage.length();
        final String mj = metaJson;
        final File src = alreadyLoadedImage;
        mediaCopyExecutor.execute(() -> {
            try {
                File dir = ColgramStorageSandbox.getShadowPreviewsDir(appContext);
                if (dir == null) return;
                String baseName = acc == 0 ? (did + "_" + mid) : ("a" + acc + "_" + did + "_" + mid);
                File dest = new File(dir, baseName + ".webp");
                if (!dest.isFile() || dest.length() <= 512L) {
                    File tmp = new File(dir, baseName + ".webp.cgtmp");
                    try {
                        ColgramStorageOptimizer.ImageTranscoder transcoder =
                                ColgramUnlimitedMemory.createWebpTranscoder(65, 480);
                        boolean ok = transcoder.transcode(src, tmp, ColgramStorageOptimizer.PRESET_BALANCED);
                        if (ok && tmp.isFile() && tmp.length() > 256L) {
                            ColgramStorageOptimizer.atomicReplaceFile(tmp, dest);
                        }
                    } finally {
                        if (tmp.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                        }
                    }
                }
                final String path = dest.isFile() ? dest.getAbsolutePath() : "";
                enqueuePendingShadowRecord(new ColgramDatabase.ShadowMessageRecord(
                        acc, did, mid, sid, dt, 1, os, mj, path, false, System.currentTimeMillis()));
            } catch (Throwable t) {
                ColgramCrashGuard.recordNonFatal("shadow_preview_transcode", t);
            }
        });
    }

    private static final java.util.Map<String, Boolean> verifiedShadowPreviewKeys =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > 2048;
                }
            });

    public static String getShadowPreviewPath(long dialogId, int messageId) {
        return getShadowPreviewPath(resolveSelectedAccount(), dialogId, messageId);
    }

    public static String getShadowPreviewPath(int account, long dialogId, int messageId) {
        if (appContext == null || !isValidMessageIdForDialog(dialogId, messageId)) return null;
        final int acc = resolveAccountOrSelected(account);
        final String p = ColgramDatabase.getInstance(appContext).getShadowPreviewPath(acc, dialogId, messageId);
        if (p == null || p.isEmpty()) {
            return null;
        }
        final String key = accountMsgKey(acc, dialogId, messageId);
        if (verifiedShadowPreviewKeys.put(key, Boolean.TRUE) == null) {
            final Context ctx = appContext;
            mediaCopyExecutor.execute(() -> {
                try {
                    if (!new File(p).isFile()) {
                        verifiedShadowPreviewKeys.remove(key);
                        ColgramDatabase.getInstance(ctx).clearShadowPreviewPath(acc, dialogId, messageId);
                    }
                } catch (Throwable t) {
                    ColgramCrashGuard.recordNonFatal("shadow_preview_verify", t);
                }
            });
        }
        return p;
    }

    static void clearLiveCachesForTest() {
        LIVE_TEXT_SNAPSHOTS.clear();
        LIVE_MEDIA_SNAPSHOTS.clear();
        LIVE_ENTITIES_SNAPSHOTS.clear();
        LIVE_OUTGOING_KEYS.clear();
        LIVE_PROFILE_SNAPSHOTS.clear();
        pendingProfileSnapshots.clear();
        profileBatchSinkForTest = null;
        profileFlushScheduled.set(false);
        profileFlushQueued.set(false);
        pendingShadowRecords.clear();
        shadowBatchSinkForTest = null;
        shadowFlushScheduled.set(false);
        shadowFlushQueued.set(false);
        shadowBatchLocal.remove();
        synchronized (PENDING_DELETE_LOCK) {
            pendingDeleteBatches.clear();
            pendingDeleteTotalItems = 0;
            deleteMicroBatchScheduled.set(false);
        }
        while (pendingMessageLogs.poll() != null) {
            pendingMessageLogCount.decrementAndGet();
        }
        pendingMessageLogCount.set(0);
        messageLogDrainScheduled.set(false);
        synchronized (DISPATCH_DEDUPE_LOCK) {
            java.util.Arrays.fill(dispatchDedupeTs, 0L);
            java.util.Arrays.fill(dispatchDedupeDid, 0L);
            java.util.Arrays.fill(dispatchDedupeMid, 0);
            java.util.Arrays.fill(dispatchDedupeAcc, (byte) 0);
        }
        java.util.Arrays.fill(cachedSelfUserIds, 0L);
        java.util.Arrays.fill(cachedSelfUserIdAtMs, 0L);
        synchronized (DIALOG_FLAGS_LOCK) {
            java.util.Arrays.fill(dialogFlagsCacheBits, (byte) 0);
            java.util.Arrays.fill(dialogFlagsCacheTitle, null);
            java.util.Arrays.fill(dialogFlagsCacheAtMs, 0L);
        }
        cachedHasOnMessagePlugin = false;
        cachedHasOnMessagePluginAtMs = 0L;
        FORCE_PURGED_KEYS.clear();
        synchronized (expandedSpamSessionKeys) {
            expandedSpamSessionKeys.clear();
            hasExpandedSpamSessionKeys = false;
        }
        verifiedShadowPreviewKeys.clear();
        clearOverflowQueuesForTest();
        spoolDirOverrideForTest = null;
        testSelectedAccount = -1;
    }

    public static void notifyMediaFileLoaded(File file) {
        if (appContext == null || file == null) return;
        ColgramStorageCapEnforcer.onFileWritten(appContext, file, file.isFile() ? file.length() : 0L);
    }

    public static void notifyMediaFileDirty() {
        ColgramStorageCapEnforcer.markDiskDirty();
    }

    public static void notifyMediaFileDeleted(File file, long sizeBytes) {
        ColgramStorageCapEnforcer.onFileDeleted(file, sizeBytes);
    }
}
