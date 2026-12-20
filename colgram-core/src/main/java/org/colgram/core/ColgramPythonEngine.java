package org.colgram.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ColgramPythonEngine — Mobile CPython (Chaquopy) Runtime & Telegram Bridge.
 * 
 * Embeds full Python 3.11 with:
 * 1. Standard library (os, sys, math, json, re, urllib, collections, etc.).
 * 2. Telegram API reflection bridge (sendMessage, deleteLastMessages, markRead).
 * 3. Real stdout/stderr capture and expression evaluation.
 * 4. Resilient fallback to Java-based evaluator if native runtime is unavailable.
 */
public class ColgramPythonEngine {

    private static final String TAG = "ColgramPythonEngine";
    private static final ExecutorService pyExecutor = createBoundedPyExecutor();

    private static ExecutorService createBoundedPyExecutor() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, "colgram-py-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static boolean runPyTask(Runnable task) {
        try {
            pyExecutor.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException rex) {
            Log.w(TAG, "pyExecutor rejected task: " + rex.getMessage());
            return false;
        }
    }
    private static volatile Handler mainHandler;

    private static void postToMain(Runnable r) {
        if (r == null) return;
        Handler h = mainHandler;
        if (h == null) {
            try {
                Looper mainLooper = Looper.getMainLooper();
                if (mainLooper != null) {
                    h = new Handler(mainLooper);
                    mainHandler = h;
                }
            } catch (Throwable ignored) {
                h = null;
            }
        }
        if (h != null) {
            h.post(r);
        } else {
            r.run();
        }
    }
    private static Context appContext = null;
    private static volatile boolean pythonInitialized = false;
    /** Guards against two concurrent ensureInitialized() calls both starting the runtime. */
    private static volatile boolean pythonStarting = false;
    /**
     * Delay applied before the interpreter actually boots. Long enough for the
     * native MTProto connection pool to finish its own socket setup, so the two
     * descriptor tables never overlap.
     */
    private static final long STARTUP_SETTLE_MS = 5000L;

    // Reflection handles for Chaquopy
    private static Class<?> pythonClass = null;
    private static Object pythonInstance = null;
    private static Method getModuleMethod = null;
    private static Method getAttrMethod = null;
    private static Method callAttrMethod = null;

    // Serializes CPython _execute_code calls so global sys.stdout/sys.stderr capture cannot race
    private static final Object PY_EXEC_LOCK = new Object();

    // Active environment fallback variables
    private static final Map<String, Object> fallbackScope = new ConcurrentHashMap<>();

    /**
     * Registers the application context only. The CPython runtime is deliberately
     * NOT started here.
     *
     * Why: Chaquopy's CPython links its own libssl/libcrypto/libsqlite3 and its
     * _socket module opens file descriptors outside Android's fdsan bookkeeping.
     * Starting it while Telegram's native MTProto stack (libtmessages.so,
     * tgnet::ConnectionSocket) is still establishing its own sockets makes both
     * stacks race over the same fd numbers. bionic's fdsan then aborts the
     * process with:
     *
     *     fdsan: attempted to close file descriptor N,
     *     expected to be unowned, actually owned by SocketImpl 0x...
     *
     * which surfaces as a SIGABRT inside libtmessages.49.so about two seconds
     * after launch. The runtime is therefore started lazily, via
     * ensureInitialized(), from the points that actually need Python.
     */
    public static synchronized void init(Context context) {
        if (context == null) return;
        appContext = context.getApplicationContext();
        fallbackScope.put("version", "3.11-colgram-cpython");
        fallbackScope.put("client", "Colgram");
    }

    /** Application context for callers that need to reach the UI thread (toasts, dialogs). */
    public static Context appContext() {
        return appContext;
    }

    /**
     * Starts the embedded CPython runtime if it is not already running.
     * Safe to call from any thread; the first caller wins and later callers
     * simply observe pythonInitialized == true.
     *
     * Callers must be genuine Python entry points (plugin execution, the
     * antispam screen, script console). Never call this from app startup.
     */
    public static synchronized void ensureInitialized() {
        if (pythonInitialized || pythonStarting) return;
        if (appContext == null) return;
        pythonStarting = true;

        if (!runPyTask(() -> {
            try {
                // Settle delay: keep the interpreter out of the window in which
                // the MTProto socket layer is still bringing its connections up.
                try {
                    Thread.sleep(STARTUP_SETTLE_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                // Initialize Chaquopy AndroidPlatform & Python
                Class<?> platformClass = Class.forName("com.chaquo.python.android.AndroidPlatform");
                pythonClass = Class.forName("com.chaquo.python.Python");

                Method isStartedMethod = pythonClass.getMethod("isStarted");
                boolean isStarted = (boolean) isStartedMethod.invoke(null);

                if (!isStarted) {
                    Object platform = platformClass.getConstructor(Context.class).newInstance(appContext);
                    Method startMethod = pythonClass.getMethod("start", Class.forName("com.chaquo.python.Python$Platform"));
                    startMethod.invoke(null, platform);
                }

                Method getInstanceMethod = pythonClass.getMethod("getInstance");
                pythonInstance = getInstanceMethod.invoke(null);

                getModuleMethod = pythonClass.getMethod("getModule", String.class);
                Class<?> pyObjectClass = Class.forName("com.chaquo.python.PyObject");
                getAttrMethod = pyObjectClass.getMethod("get", Object.class);
                callAttrMethod = pyObjectClass.getMethod("callAttr", String.class, Object[].class);

                // Setup Python runner and Telegram bridge
                setupPythonEnvironment();

                // Apply sys.path entries that were registered while the runtime
                // was still dormant (plugin directories from ColgramPluginManager.init).
                applyPendingPaths();

                wireShimBridge();
                pythonInitialized = true;
                ColgramPluginManager.syncActiveExteraPlugins();
                Log.d(TAG, "Full Mobile CPython 3.11 (Chaquopy) initialized successfully!");

            } catch (Throwable t) {
                Log.w(TAG, "Chaquopy CPython initialization deferred or falling back: " + t.getMessage());
                pythonInitialized = false;
            } finally {
                // Always release the in-flight latch: on success the interpreter is
                // live and later calls short-circuit on pythonInitialized; on failure
                // we allow a future entry point to retry.
                pythonStarting = false;
            }
        })) {
            pythonStarting = false;
        }
    }

    /** True once the embedded interpreter is live and usable. */
    public static boolean isPythonReady() {
        return pythonInitialized;
    }

    private static void setupPythonEnvironment() {
        try {
            String bootstrap = 
                "import sys, io, builtins, threading\n" +
                "_colgram_globals = {'__name__': '__main__'}\n" +
                "_colgram_exec_lock = threading.Lock()\n" +
                "\n" +
                "def _execute_code(code_str):\n" +
                "    with _colgram_exec_lock:\n" +
                "        old_stdout = sys.stdout\n" +
                "        old_stderr = sys.stderr\n" +
                "        captured_out = sys.stdout = io.StringIO()\n" +
                "        captured_err = sys.stderr = io.StringIO()\n" +
                "        try:\n" +
                "            try:\n" +
                "                code_obj = compile(code_str, '<colgram>', 'eval')\n" +
                "                res = eval(code_obj, _colgram_globals)\n" +
                "                out = captured_out.getvalue()\n" +
                "                if res is not None:\n" +
                "                    return f\"{out}{repr(res)}\" if out else repr(res)\n" +
                "                return out if out else 'None'\n" +
                "            except SyntaxError:\n" +
                "                code_obj = compile(code_str, '<colgram>', 'exec')\n" +
                "                exec(code_obj, _colgram_globals)\n" +
                "                out = captured_out.getvalue()\n" +
                "                err = captured_err.getvalue()\n" +
                "                if err:\n" +
                "                    return f\"{out}\\nError: {err}\" if out else f\"Error: {err}\"\n" +
                "                return out if out else 'Executed successfully.'\n" +
                "        except Exception as e:\n" +
                "            return f\"{type(e).__name__}: {e}\"\n" +
                "        finally:\n" +
                "            sys.stdout = old_stdout\n" +
                "            sys.stderr = old_stderr\n" +
                "\n" +
                "builtins._execute_code = _execute_code\n" +
                "\n" +
                "# Install the exteraGram compatibility shim as `exteraPlugins` before any\n" +
                "# plugin is imported, so a plugin doing `import exteraPlugins` resolves to\n" +
                "# Colgram's partial implementation instead of failing at import time.\n" +
                "# The shim raises a clear UnsupportedFeature for APIs it cannot provide,\n" +
                "# rather than silently no-op'ing.\n" +
                "#\n" +
                "# The location comes from `_colgram_plugins_dir`, injected below as a\n" +
                "# Python global — os.environ cannot see a Java system property.\n" +
                "_colgram_shim_error = None\n" +
                "try:\n" +
                "    import types as _types, os as _os\n" +
                "    _shim_path = _os.path.join(_colgram_plugins_dir, 'extera_compat.py') if _colgram_plugins_dir else ''\n" +
                "    if _shim_path and _os.path.isfile(_shim_path):\n" +
                "        with open(_shim_path, 'r', encoding='utf-8') as _fh:\n" +
                "            _shim_src = _fh.read()\n" +
                "        _ext = _types.ModuleType('exteraPlugins')\n" +
                "        _ext.__file__ = _shim_path\n" +
                "        sys.modules['exteraPlugins'] = _ext\n" +
                "        try:\n" +
                "            exec(compile(_shim_src, _shim_path, 'exec'), _ext.__dict__)\n" +
                "        except Exception:\n" +
                "            sys.modules.pop('exteraPlugins', None)\n" +
                "            raise\n" +
                "except Exception as _e:\n" +
                "    _colgram_shim_error = repr(_e)\n";

            // Inject the plugins directory as a Python global before the bootstrap runs,
            // so the shim loader above can find extera_compat.py.
            String pluginsDir = System.getProperty("COLGRAM_PLUGINS_DIR", "");
            String prelude = "_colgram_plugins_dir = " + pyStr(pluginsDir) + "\n";

            Object builtinsMod = getModuleMethod.invoke(pythonInstance, "builtins");
            // Run the prelude first so `_colgram_plugins_dir` exists as a global, then the
            // bootstrap that consumes it.
            callAttrMethod.invoke(builtinsMod, "exec", new Object[]{ prelude });
            callAttrMethod.invoke(builtinsMod, "exec", new Object[]{ bootstrap });
            try {
                Object shimErr = getAttrMethod.invoke(builtinsMod, "_colgram_shim_error");
                if (shimErr != null && !"None".equals(String.valueOf(shimErr))) {
                    Log.e(TAG, "Failed to load extera_compat.py: " + shimErr);
                }
            } catch (Throwable ignored) {}

        } catch (Throwable t) {
            Log.e(TAG, "Failed to bootstrap Python runner", t);
        }
    }

    /** Render a Java string as a safe single-quoted Python literal. */
    private static String pyStr(String s) {
        if (s == null) return "''";
        StringBuilder sb = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '\'') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else {
                sb.append(c);
            }
        }
        return sb.append('\'').toString();
    }

    /**
     * Appends a filesystem path to Python's sys.path (e.g. for plugins directory).
     */
    public static void addPythonPath(String path) {
        if (path == null || path.isEmpty()) return;
        // The interpreter may not be up yet (startup registration happens before
        // the lazy runtime boots). Remember the path and apply it on start.
        if (!pythonInitialized || pythonInstance == null) {
            synchronized (pendingPaths) {
                if (!pendingPaths.contains(path)) pendingPaths.add(path);
            }
            return;
        }
        appendToSysPath(path);
    }

    private static void appendToSysPath(String path) {
        if (path == null || path.isEmpty() || pythonInstance == null || getModuleMethod == null || getAttrMethod == null) {
            return;
        }
        try {
            Object builtinsMod = getModuleMethod.invoke(pythonInstance, "builtins");
            if (builtinsMod != null) {
                String code = "import sys\n_p = " + pyStr(path) + "\nif _p not in sys.path:\n    sys.path.append(_p)\n";
                callAttrMethod.invoke(builtinsMod, "exec", new Object[]{ code });
                return;
            }
            Object sysMod = getModuleMethod.invoke(pythonInstance, "sys");
            if (sysMod == null) return;
            Object pathObj = getAttrMethod.invoke(sysMod, "path");
            if (pathObj != null) {
                Object contains = callAttrMethod.invoke(pathObj, "__contains__", new Object[]{ path });
                if (!Boolean.parseBoolean(String.valueOf(contains))) {
                    callAttrMethod.invoke(pathObj, "append", new Object[]{ path });
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "appendToSysPath failed for " + path + ": " + t.getMessage());
        }
    }

    /** sys.path entries registered before the interpreter finished booting. */
    private static final java.util.List<String> pendingPaths = new java.util.ArrayList<>();

    /** Flush deferred sys.path registrations once the interpreter is live. */
    private static void applyPendingPaths() {
        java.util.List<String> copy;
        synchronized (pendingPaths) {
            if (pendingPaths.isEmpty()) return;
            copy = new java.util.ArrayList<>(pendingPaths);
            pendingPaths.clear();
        }
        for (String p : copy) {
            appendToSysPath(p);
        }
    }

    /**
     * Is `cmd` registered by a plugin through the exteraGram compatibility shim?
     *
     * exteraGram plugins register commands with exteraPlugins.add_command() instead of
     * Colgram's header-comment convention, so they never appear in the Java-side command
     * map. This asks the shim directly.
     */
    public static boolean isShimCommandRegistered(String cmd) {
        if (!pythonInitialized || pythonInstance == null || cmd == null) return false;
        String needle = cmd.trim().toLowerCase(java.util.Locale.ROOT);
        if (needle.isEmpty()) return false;
        try {
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            if (mod == null) return false;
            Object commands = callAttrMethod.invoke(mod, "list_commands", new Object[]{});
            if (commands == null) return false;
            // Exact command token matching (never substring match on Python repr like "['weather']" matching ".a" or ".e"!)
            String rendered = commands.toString();
            if (rendered == null || rendered.isEmpty()) return false;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("['\"]([^'\"]+)['\"]").matcher(rendered);
            while (m.find()) {
                if (needle.equals(m.group(1).trim().toLowerCase(java.util.Locale.ROOT))) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Status of the exteraGram compatibility shim: "active", "loaded" or "missing".
     *
     * Used by the plugins screen so the user can tell whether the shim that lets
     * exteraGram plugins run is actually installed in this build.
     */
    public static String getShimStatus() {
        if (!pythonInitialized || pythonInstance == null) return "missing";
        try {
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            return mod == null ? "missing" : "active";
        } catch (Throwable t) {
            return "missing";
        }
    }

    /**
     * Number of dot-commands registered through the exteraGram shim.
     * Returns -1 when the shim is not present.
     */
    public static int getShimCommandCount() {
        if (!pythonInitialized || pythonInstance == null) return -1;
        try {
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            if (mod == null) return -1;
            Object commands = callAttrMethod.invoke(mod, "list_commands", new Object[]{});
            if (commands == null) return 0;
            Object len = callAttrMethod.invoke(commands, "__len__", new Object[]{});
            return len == null ? 0 : Integer.parseInt(len.toString());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Thread-local active account while a Python shim callback executes so send/edit/delete never leak across accounts. */
    private static final ThreadLocal<Integer> activeBridgeAccount = new ThreadLocal<>();

    public static int resolveSelectedAccount() {
        try {
            Class<?> ucClass = Class.forName("org.telegram.messenger.UserConfig");
            int acc = (int) ucClass.getField("selectedAccount").get(null);
            return acc >= 0 && acc < 5 ? acc : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Invoke a command registered through the exteraGram shim.
     * Returns the handler's string result, or null if the command is unknown.
     */
    public static String runShimCommand(long dialogId, String cmd, String args) {
        return runShimCommand(resolveSelectedAccount(), dialogId, cmd, args);
    }

    public static String runShimCommand(int account, long dialogId, String cmd, String args) {
        if (cmd == null || dialogId == 0L) return null;
        int safeAcc = account >= 0 && account < 5 ? account : resolveSelectedAccount();
        // Real execution path: bring the interpreter up on demand.
        ensureInitialized();
        if (!pythonInitialized || pythonInstance == null) return null;
        Integer prevAcc = activeBridgeAccount.get();
        activeBridgeAccount.set(safeAcc);
        try {
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            // Wire the real bridge actions and the dialog context, so a plugin calling
            // exteraPlugins.send_message() reaches an actual chat instead of raising
            // UnsupportedFeature.
            callAttrMethod.invoke(mod, "set_bridge",
                    new Object[]{ makeCallback("send"), makeCallback("edit"), makeCallback("delete") });
            Object out = callAttrMethod.invoke(mod, "run_command",
                    new Object[]{ cmd, args == null ? "" : args, dialogId });
            return out == null ? null : out.toString();
        } catch (Throwable t) {
            Log.w(TAG, "shim command ." + cmd + " failed: " + t.getMessage());
            return null;
        } finally {
            if (prevAcc == null) activeBridgeAccount.remove();
            else activeBridgeAccount.set(prevAcc);
        }
    }

    private static void wireShimBridge() {
        if (pythonInstance == null) return;
        try {
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            if (mod != null) {
                callAttrMethod.invoke(mod, "set_bridge",
                        new Object[]{ makeCallback("send"), makeCallback("edit"), makeCallback("delete") });
            }
        } catch (Throwable ignored) {}
    }

    /** Synchronize active ExteraGram BasePlugin instances on the current background/Python thread. */
    public static void syncExteraPluginsAsync(final java.util.List<String> enabledModules) {
        runPyTask(() -> {
            ensureInitialized();
            if (!pythonInitialized || pythonInstance == null) return;
            try {
                wireShimBridge();
                Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
                if (mod == null) return;
                String[] arr = enabledModules != null ? enabledModules.toArray(new String[0]) : new String[0];
                callAttrMethod.invoke(mod, "sync_all_plugins", new Object[]{ arr });
            } catch (Throwable t) {
                Log.w(TAG, "syncExteraPluginsAsync failed: " + t.getMessage());
            }
        });
    }

    /** Trigger on_plugin_unload() and evict a disabled or deleted ExteraGram module. */
    public static void unloadExteraPluginAsync(final String moduleName) {
        if (moduleName == null || moduleName.isEmpty() || !pythonInitialized || pythonInstance == null) return;
        pyExecutor.execute(() -> {
            try {
                Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
                if (mod != null) {
                    callAttrMethod.invoke(mod, "unload_extera_plugin", new Object[]{ moduleName });
                }
            } catch (Throwable t) {
                Log.w(TAG, "unloadExteraPluginAsync(" + moduleName + ") failed: " + t.getMessage());
            }
        });
    }

    /** Query JSON-serialized ui.settings items for an ExteraGram plugin (must be called off main thread). */
    public static String getExteraSettingsJson(final String moduleName) {
        if (moduleName == null || moduleName.isEmpty() || Looper.myLooper() == Looper.getMainLooper()) {
            return "[]";
        }
        ensureInitialized();
        long deadline = android.os.SystemClock.elapsedRealtime() + 8000L;
        while (!pythonInitialized && pythonStarting && android.os.SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "[]";
            }
        }
        if (!pythonInitialized || pythonInstance == null) return "[]";
        try {
            wireShimBridge();
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            if (mod == null) return "[]";
            Object res = callAttrMethod.invoke(mod, "get_plugin_settings_json", new Object[]{ moduleName });
            return res != null ? res.toString() : "[]";
        } catch (Throwable t) {
            Log.w(TAG, "getExteraSettingsJson(" + moduleName + ") failed: " + t.getMessage());
            return "[]";
        }
    }

    /** Update an ExteraGram plugin setting (must be called off main thread). */
    public static boolean updateExteraSetting(final String moduleName, final String key, final String valueJson) {
        if (moduleName == null || key == null || !pythonInitialized || pythonInstance == null) return false;
        try {
            Object mod = getModuleMethod.invoke(pythonInstance, "exteraPlugins");
            if (mod == null) return false;
            Object res = callAttrMethod.invoke(mod, "apply_plugin_setting_json",
                    new Object[]{ moduleName, key, valueJson == null ? "null" : valueJson });
            return res != null && Boolean.parseBoolean(res.toString());
        } catch (Throwable t) {
            Log.w(TAG, "updateExteraSetting(" + moduleName + "." + key + ") failed: " + t.getMessage());
            return false;
        }
    }

    /**
     * Executes arbitrary Python code or plugin script asynchronously.
     */
    public static void executeScript(final String script, final ScriptCallback callback) {
        if (!runPyTask(() -> {
            try {
                final String result = runPythonCode(script);
                if (callback != null) {
                    postToMain(() -> callback.onSuccess(result));
                }
            } catch (final Throwable t) {
                if (callback != null) {
                    postToMain(() -> callback.onError(t.getMessage()));
                }
            }
        })) {
            if (callback != null) {
                postToMain(() -> callback.onError("Python executor queue is full"));
            }
        }
    }

    /**
     * Executes a command prefixed with '.' (e.g. .ping, .eval <expr>, .id, .del <n>)
     * Returns true if the command was intercepted and handled.
     */
    public static boolean handleCommand(final long dialogId, final int replyToMsgId, final String text) {
        return handleCommand(resolveSelectedAccount(), dialogId, replyToMsgId, text);
    }

    public static boolean handleCommand(final int account, final long dialogId, final int replyToMsgId, final String text) {
        if (text == null || !text.startsWith(".") || dialogId == 0L) return false;
        final int safeAcc = account >= 0 && account < 5 ? account : resolveSelectedAccount();

        String[] parts = text.trim().split("\\s+", 2);
        String cmd = parts[0].substring(1).toLowerCase();
        String args = parts.length > 1 ? parts[1] : "";

        switch (cmd) {
            case "ping":
                long start = System.currentTimeMillis();
                sendMessage(safeAcc, dialogId, "🏓 Pong! `" + (System.currentTimeMillis() - start) + "ms`");
                return true;

            case "eval":
            case "py":
                if (args.isEmpty()) {
                    sendMessage(safeAcc, dialogId, "⚠️ Usage: `.py <python code>` or `.eval <expr>`");
                } else {
                    executeScript(args, new ScriptCallback() {
                        @Override
                        public void onSuccess(String output) {
                            sendMessage(safeAcc, dialogId, "🐍 **CPython Output:**\n```\n" + output + "\n```");
                        }

                        @Override
                        public void onError(String error) {
                            sendMessage(safeAcc, dialogId, "❌ **CPython Error:**\n```\n" + error + "\n```");
                        }
                    });
                }
                return true;

            case "id":
                sendMessage(safeAcc, dialogId, "🆔 **Chat ID:** `" + dialogId + "`");
                return true;

            case "del":
                int count = 1;
                try {
                    if (!args.isEmpty()) count = Integer.parseInt(args.trim());
                } catch (Exception ignored) {}
                if (count < 1) count = 1;
                if (count > 100) count = 100;
                deleteLastMessages(safeAcc, dialogId, count);
                return true;

            case "help":
                String help = "⚡ **Colgram CPython & Plugin System**\n\n" +
                        "• `.py <code>` — Run mobile CPython 3.11 (with stdlib)\n" +
                        "• `.eval <expr>` — Evaluate Python expression\n" +
                        "• `.ping` — Check client latency\n" +
                        "• `.id` — Get current Chat ID\n" +
                        "• `.del <count>` — Delete own messages in bulk\n" +
                        "• `.plugins` — List installed plugins in `/Documents/Colgram/Plugins/`\n" +
                        "• `.help` — Show this guide";
                sendMessage(safeAcc, dialogId, help);
                return true;

            case "plugins":
                String pluginList = ColgramPluginManager.getLoadedPluginsSummary();
                sendMessage(safeAcc, dialogId, pluginList);
                return true;

            default:
                return ColgramPluginManager.dispatchCommand(safeAcc, dialogId, cmd, args);
        }
    }

    /**
     * Mobile Python Expression & Script Evaluator.
     * Uses real CPython (Chaquopy) if available, or falls back to Java evaluator.
     */
    public static String executeCode(String code) {
        return runPythonCode(code);
    }

    /** Plugin dispatch runs off the UI thread and must not fall through to the toy evaluator
     * while Chaquopy is still starting. That race lost the first command/message every launch. */
    public static String executePluginCode(String code) {
        if (Looper.myLooper() == Looper.getMainLooper()) return null;
        ensureInitialized();
        long deadline = android.os.SystemClock.elapsedRealtime() + 15000L;
        while (!pythonInitialized && pythonStarting
                && android.os.SystemClock.elapsedRealtime() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return pythonInitialized ? runPythonCode(code) : null;
    }

    public static String runPythonCode(String code) {
        if (code == null || code.trim().isEmpty()) return "None";

        // Lazily bring the interpreter up on first real use. This is the single
        // choke point for executeCode()/executeScript()/console input, so the
        // runtime only costs anything once the user actually runs Python.
        ensureInitialized();

        // 1. Try real CPython runtime (serialized to prevent sys.stdout/sys.stderr races)
        if (pythonInitialized && pythonInstance != null) {
            synchronized (PY_EXEC_LOCK) {
                try {
                    Object builtinsMod = getModuleMethod.invoke(pythonInstance, "builtins");
                    Object result = callAttrMethod.invoke(builtinsMod, "_execute_code", new Object[]{ code });
                    if (result != null) {
                        return String.valueOf(result);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "CPython execution error, using fallback", t);
                }
            }
        }

        // 2. Resilient Fallback Evaluator (Arithmetic, Print, Variable assign)
        String trimmed = code.trim();

        if (trimmed.matches("^[0-9\\+\\-\\*/\\%\\(\\)\\s\\.\\^]+$")) {
            try {
                return evaluateArithmetic(trimmed);
            } catch (Exception ignored) {}
        }

        if (trimmed.startsWith("print(") && trimmed.endsWith(")")) {
            String inner = trimmed.substring(6, trimmed.length() - 1);
            return inner.replaceAll("^[\"']|[\"']$", "");
        }

        if (trimmed.contains("=") && !trimmed.contains("==")) {
            String[] kv = trimmed.split("=", 2);
            String var = kv[0].trim();
            String val = kv[1].trim();
            fallbackScope.put(var, val);
            return var + " = " + val;
        }

        if (fallbackScope.containsKey(trimmed)) {
            return String.valueOf(fallbackScope.get(trimmed));
        }

        return "Executed (fallback): " + trimmed;
    }

    private static String evaluateArithmetic(String rawExpr) {
        final String expr = rawExpr.replaceAll("\\s+", "");
        try {
            double result = new Object() {
                int pos = -1, ch;

                void nextChar() {
                    ch = (++pos < expr.length()) ? expr.charAt(pos) : -1;
                }

                boolean eat(int charToEat) {
                    while (ch == ' ') nextChar();
                    if (ch == charToEat) {
                        nextChar();
                        return true;
                    }
                    return false;
                }

                double parse() {
                    nextChar();
                    double x = parseExpression();
                    if (pos < expr.length()) throw new RuntimeException("Unexpected: " + (char) ch);
                    return x;
                }

                double parseExpression() {
                    double x = parseTerm();
                    for (;;) {
                        if (eat('+')) x += parseTerm();
                        else if (eat('-')) x -= parseTerm();
                        else return x;
                    }
                }

                double parseTerm() {
                    double x = parseFactor();
                    for (;;) {
                        if (eat('*')) x *= parseFactor();
                        else if (eat('/')) x /= parseFactor();
                        else return x;
                    }
                }

                double parseFactor() {
                    if (eat('+')) return parseFactor();
                    if (eat('-')) return -parseFactor();
                    double x;
                    int startPos = this.pos;
                    if (eat('(')) {
                        x = parseExpression();
                        eat(')');
                    } else if ((ch >= '0' && ch <= '9') || ch == '.') {
                        while ((ch >= '0' && ch <= '9') || ch == '.') nextChar();
                        x = Double.parseDouble(expr.substring(startPos, this.pos));
                    } else {
                        throw new RuntimeException("Unexpected: " + (char) ch);
                    }
                    return x;
                }
            }.parse();

            if (result == (long) result) return String.valueOf((long) result);
            return String.valueOf(result);
        } catch (Exception e) {
            return "SyntaxError: " + e.getMessage();
        }
    }

    /**
     * Edits an existing message via SendMessagesHelper reflection.
     *
     * SendMessagesHelper.editMessage() requires a BaseFragment, so this uses
     * ColgramUiBridge.reflectionRootFragment() (the activity currently on screen) and
     * bails out silently when there is none — an edit from a background plugin has no
     * UI anchor and would otherwise NPE inside Telegram.
     */
    public static void editMessage(long dialogId, int messageId, String newText) {
        editMessage(resolveSelectedAccount(), dialogId, messageId, newText);
    }

    public static void editMessage(int account, long dialogId, int messageId, String newText) {
        if (dialogId == 0L || messageId <= 0 || account < 0 || account >= 5 || newText == null) return;
        try {
            int currentAccount = account;

            Class<?> storageClass = Class.forName("org.telegram.messenger.MessagesStorage");
            Object storage = storageClass.getMethod("getInstance", int.class).invoke(null, currentAccount);
            Object msg = storageClass
                    .getMethod("getMessage", long.class, long.class)
                    .invoke(storage, dialogId, (long) messageId);
            if (msg == null) return;

            Class<?> msgObjClass = Class.forName("org.telegram.messenger.MessageObject");
            Object messageObject = msgObjClass
                    .getConstructor(int.class,
                            Class.forName("org.telegram.tgnet.TLRPC$Message"),
                            boolean.class, boolean.class)
                    .newInstance(currentAccount, msg, true, false);

            Class<?> smhClass = Class.forName("org.telegram.messenger.SendMessagesHelper");
            Object smh = smhClass.getMethod("getInstance", int.class).invoke(null, currentAccount);

            // SendMessagesHelper.editMessage reads `messageObject.editingMessage` (NOT messageText) and must run on main thread.
            msgObjClass.getField("editingMessage").set(messageObject, newText);
            msgObjClass.getField("messageText").set(messageObject, newText);

            Class<?> photoClass = Class.forName("org.telegram.tgnet.TLRPC$TL_photo");
            Class<?> videoClass = Class.forName("org.telegram.messenger.VideoEditedInfo");
            Class<?> docClass = Class.forName("org.telegram.tgnet.TLRPC$TL_document");
            Class<?> coverClass = Class.forName("org.telegram.tgnet.TLRPC$PhotoSize");
            Class<?> mapClass = Class.forName("java.util.HashMap");
            java.lang.reflect.Method editMethod = smhClass.getMethod("editMessage", msgObjClass, photoClass, videoClass, docClass,
                    String.class, coverClass, mapClass, boolean.class, boolean.class, Object.class);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    editMethod.invoke(smh, messageObject, null, null, null, null, null, null, false, false, reflectionRootFragment());
                } catch (Throwable ignored) {}
            });
        } catch (Throwable t) {
            Log.w(TAG, "editMessage via reflection failed: " + t.getMessage());
        }
    }

    /**
     * Deletes a single message via MessagesController.deleteMessages() reflection.
     */
    public static void deleteMessage(long dialogId, int messageId) {
        deleteMessage(resolveSelectedAccount(), dialogId, messageId);
    }

    public static void deleteMessage(int account, long dialogId, int messageId) {
        if (dialogId == 0L || messageId <= 0 || account < 0 || account >= 5) return;
        try {
            Class<?> mcClass = Class.forName("org.telegram.messenger.MessagesController");
            int currentAccount = account;

            Object mc = mcClass.getMethod("getInstance", int.class).invoke(null, currentAccount);

            java.util.ArrayList<Integer> ids = new java.util.ArrayList<>();
            ids.add(messageId);

            Class<?> encryptedChatClass = Class.forName("org.telegram.tgnet.TLRPC$EncryptedChat");
            // Public overload: (ArrayList, ArrayList, EncryptedChat, long, int, boolean, int)
            // mode 0 == MODE_DEFAULT, forAll=false so it behaves like a normal local delete.
            postToMain(() -> {
                try {
                    mcClass.getMethod("deleteMessages", java.util.ArrayList.class, java.util.ArrayList.class,
                                    encryptedChatClass, long.class, int.class, boolean.class, int.class)
                            .invoke(mc, ids, null, null, dialogId, 0, false, 0);
                } catch (Throwable inner) {
                    Log.w(TAG, "deleteMessage dispatch failed: " + inner.getMessage());
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "deleteMessage via reflection failed: " + t.getMessage());
        }
    }

    /**
     * The BaseFragment Telegram currently has on screen, or null when nothing is open.
     *
     * Needed because SendMessagesHelper.editMessage() demands a fragment — it dereferences
     * fragment.getParentActivity() immediately. The activity tracked by ColgramUiBridge is
     * not a BaseFragment, so this checks whether it is fragment-shaped before handing it
     * back, and returns null rather than a wrong-typed object.
     */
    private static Object reflectionRootFragment() {
        try {
            Class<?> baseFragmentClass;
            try {
                baseFragmentClass = Class.forName("org.telegram.ui.ActionBar.BaseFragment");
            } catch (Throwable t) {
                return null;
            }
            try {
                Class<?> launchCls = Class.forName("org.telegram.ui.LaunchActivity");
                Object safeFrag = launchCls.getMethod("getSafeLastFragment").invoke(null);
                if (safeFrag != null && baseFragmentClass.isInstance(safeFrag)) {
                    return safeFrag;
                }
            } catch (Throwable ignored) {}
            Class<?> bridge = Class.forName("org.colgram.core.ColgramUiBridge");
            Object activity = bridge.getMethod("currentActivity").invoke(null);
            if (activity != null && baseFragmentClass.isInstance(activity)) {
                return activity;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Build a Python-callable that forwards to the matching Java action.
     *
     * Chaquopy wraps a Java object and exposes its public methods to Python by name, so an
     * object exposing {@code __call__(Object...)} becomes callable as {@code fn(a, b)}.
     * This is why the bridge does not need {@code org.python.core} — which colgram-core
     * cannot compile against, since Chaquopy is only on the app module.
     *
     * The returned proxy accepts either two or three positional arguments (Python passes
     * only what the caller supplied), so argument handling is tolerant of both shapes.
     */
    private static Object makeCallback(final String kind) {
        return java.lang.reflect.Proxy.newProxyInstance(
                ColgramPythonEngine.class.getClassLoader(),
                new Class<?>[]{ PyCallable.class },
                (proxy, method, rawArgs) -> {
                    if ("__call__".equals(method.getName())) {
                        Object[] a = (Object[]) rawArgs[0];
                        Integer bound = activeBridgeAccount.get();
                        int acct = bound != null ? bound.intValue() : resolveSelectedAccount();
                        if ("send".equals(kind) && a.length >= 2) {
                            long did = asLong(a[0]);
                            if (did != 0L) {
                                sendMessage(acct, did, String.valueOf(a[1]));
                            }
                        } else if ("edit".equals(kind) && a.length >= 3) {
                            long did = asLong(a[0]);
                            if (did != 0L) {
                                editMessage(acct, did, (int) asLong(a[1]), String.valueOf(a[2]));
                            }
                        } else if ("delete".equals(kind) && a.length >= 2) {
                            long did = asLong(a[0]);
                            if (did != 0L) {
                                deleteMessage(acct, did, (int) asLong(a[1]));
                            }
                        }
                        return null;
                    }
                    if ("toString".equals(method.getName())) return "ColgramPyBridge(" + kind + ")";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == rawArgs[0];
                    return null;
                });
    }

    /** Marker interface so the proxy has a stable, Chaquopy-visible method set. */
    public interface PyCallable {
        Object __call__(Object... args);
    }

    /** Best-effort numeric coercion: Chaquopy may hand back Integer, Long or a String. */
    private static long asLong(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * Sends a message in Telegram via SendMessagesHelper reflection.
     */
    public static void sendMessage(long dialogId, String message) {
        sendMessage(resolveSelectedAccount(), dialogId, message);
    }

    /** Pure validation gate reusable in host JVM tests (blocks zero, encrypted/folder, service, or invalid account). */
    public static boolean isValidSendTarget(int account, long dialogId, String message) {
        return ColgramAutoReplyPolicy.isValidSendTarget(account, dialogId, message);
    }

    public static void sendMessage(int account, long dialogId, String message) {
        if (!isValidSendTarget(account, dialogId, message)) {
            Log.w(TAG, "Blocked unsafe sendMessage(acc=" + account + ", dialogId=" + dialogId + ")");
            return;
        }
        final int safeAccount = account;
        final long targetDialogId = dialogId;
        final String safeMessage = message;
        Runnable dispatch = () -> {
            try {
                Class<?> smhClass = Class.forName("org.telegram.messenger.SendMessagesHelper");
                Method getInstance = smhClass.getMethod("getInstance", int.class);
                Object smh = getInstance.invoke(null, safeAccount);

                Class<?> paramsClass = Class.forName(
                        "org.telegram.messenger.SendMessagesHelper$SendMessageParams");
                Method of = paramsClass.getMethod("of", String.class, long.class);
                Object params = of.invoke(null, safeMessage, targetDialogId);
                smhClass.getMethod("sendMessage", paramsClass).invoke(smh, params);
            } catch (Throwable t) {
                Log.w(TAG, "sendMessage(acc=" + safeAccount + ", " + targetDialogId + ") failed: " + t);
            }
        };
        boolean onMain = false;
        try {
            Looper mainLooper = Looper.getMainLooper();
            onMain = mainLooper != null && Looper.myLooper() == mainLooper;
        } catch (Throwable ignored) {}
        if (onMain) {
            dispatch.run();
        } else {
            postToMain(dispatch);
        }
    }

    /**
     * Deletes the most recent `count` outgoing messages from `dialogId` by querying `messages_v2`
     * on `MessagesStorage.storageQueue` before dispatching `MessagesController.deleteMessages` on main thread.
     */
    public static void deleteLastMessages(long dialogId, int count) {
        deleteLastMessages(resolveSelectedAccount(), dialogId, count);
    }

    public static void deleteLastMessages(int account, long dialogId, int count) {
        if (count <= 0 || dialogId == 0L || account < 0 || account >= 5) return;
        final int safeCount = Math.min(count, 100);
        try {
            final Class<?> mcClass = Class.forName("org.telegram.messenger.MessagesController");
            final Object mc = mcClass.getMethod("getInstance", int.class).invoke(null, account);
            final Class<?> encryptedChatClass = Class.forName("org.telegram.tgnet.TLRPC$EncryptedChat");
            final Class<?> msClass = Class.forName("org.telegram.messenger.MessagesStorage");
            final Object ms = msClass.getMethod("getInstance", int.class).invoke(null, account);
            final Object storageQueue = msClass.getMethod("getStorageQueue").invoke(ms);
            final Method postRunnable = storageQueue.getClass().getMethod("postRunnable", Runnable.class);

            postRunnable.invoke(storageQueue, (Runnable) () -> {
                java.util.ArrayList<Integer> idsToDelete = new java.util.ArrayList<>();
                Object cursor = null;
                try {
                    Object db = msClass.getMethod("getDatabase").invoke(ms);
                    if (db != null) {
                        Method queryFinalized = db.getClass().getMethod("queryFinalized", String.class, Object[].class);
                        cursor = queryFinalized.invoke(db,
                                "SELECT mid FROM messages_v2 WHERE uid = ? AND out = 1 AND mid > 0 ORDER BY mid DESC LIMIT ?",
                                new Object[]{ dialogId, safeCount });
                        if (cursor != null) {
                            Method nextMethod = cursor.getClass().getMethod("next");
                            Method intValueMethod = cursor.getClass().getMethod("intValue", int.class);
                            while (Boolean.TRUE.equals(nextMethod.invoke(cursor))) {
                                int mid = ((Number) intValueMethod.invoke(cursor, 0)).intValue();
                                if (mid > 0) {
                                    idsToDelete.add(mid);
                                }
                            }
                        }
                    }
                } catch (Throwable sqlErr) {
                    Log.w(TAG, "deleteLastMessages SQLite query failed: " + sqlErr.getMessage());
                } finally {
                    if (cursor != null) {
                        try {
                            cursor.getClass().getMethod("dispose").invoke(cursor);
                        } catch (Throwable ignored) {}
                    }
                }

                final java.util.ArrayList<Integer> queriedIds = idsToDelete;
                postToMain(() -> {
                    try {
                        java.util.ArrayList<Integer> finalIds = queriedIds;
                        if (finalIds.isEmpty()) {
                            finalIds = collectOutgoingDialogPreviewIdsOnMain(mcClass, mc, dialogId, safeCount);
                        }
                        if (finalIds.isEmpty()) return;
                        mcClass.getMethod("deleteMessages", java.util.ArrayList.class, java.util.ArrayList.class,
                                        encryptedChatClass, long.class, int.class, boolean.class, int.class)
                                .invoke(mc, finalIds, null, null, dialogId, 0, true, 0);
                    } catch (Throwable inner) {
                        Log.w(TAG, "deleteLastMessages dispatch failed: " + inner.getMessage());
                    }
                });
            });
        } catch (Throwable t) {
            Log.w(TAG, "deleteLastMessages failed: " + t.getMessage());
        }
    }

    private static java.util.ArrayList<Integer> collectOutgoingDialogPreviewIdsOnMain(
            Class<?> mcClass, Object mc, long dialogId, int count) {
        java.util.ArrayList<Integer> idsToDelete = new java.util.ArrayList<>();
        try {
            Object dialogMap = mcClass.getField("dialogMessage").get(mc);
            if (dialogMap == null) return idsToDelete;
            Object listObj = null;
            for (Method m : dialogMap.getClass().getMethods()) {
                if ("get".equals(m.getName()) && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == long.class) {
                    listObj = m.invoke(dialogMap, dialogId);
                    break;
                }
            }
            if (!(listObj instanceof java.util.List)) return idsToDelete;
            java.util.List<?> msgs = (java.util.List<?>) listObj;
            Class<?> msgObjClass = Class.forName("org.telegram.messenger.MessageObject");
            Method isOutMethod = msgObjClass.getMethod("isOut");
            Method getIdMethod = msgObjClass.getMethod("getId");
            for (Object msg : msgs) {
                if (msg == null) continue;
                if (Boolean.TRUE.equals(isOutMethod.invoke(msg))) {
                    int id = ((Number) getIdMethod.invoke(msg)).intValue();
                    if (id > 0) idsToDelete.add(id);
                }
            }
            java.util.Collections.sort(idsToDelete, java.util.Collections.reverseOrder());
            if (idsToDelete.size() > count) {
                return new java.util.ArrayList<>(idsToDelete.subList(0, count));
            }
        } catch (Throwable ignored) {}
        return idsToDelete;
    }

    public interface ScriptCallback {
        void onSuccess(String output);
        void onError(String error);
    }
}


