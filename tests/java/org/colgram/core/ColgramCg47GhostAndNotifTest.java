package org.colgram.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM tests for CG47 Notification Policy and Leak-Proof Ghost Mode fixes.
 */
public final class ColgramCg47GhostAndNotifTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg47GhostAndNotifTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("ColgramCg47GhostAndNotifTest FAIL [" + checks + "]: " + msg
                    + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static final class MockPrefsContext extends ContextWrapper {
        Map<String, Map<String, Object>> prefsByName;
        AtomicInteger commitCount;
        AtomicInteger applyCount;
        AtomicBoolean throwOnGetPrefs;

        MockPrefsContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            if (throwOnGetPrefs != null && throwOnGetPrefs.get()) {
                throw new RuntimeException("simulated SharedPreferences failure");
            }
            String prefName = String.valueOf(name);
            synchronized (prefsByName) {
                Map<String, Object> backing = prefsByName.computeIfAbsent(prefName, k -> new ConcurrentHashMap<>());
                return createMapPrefs(backing, commitCount, applyCount);
            }
        }

        @Override
        public File getFilesDir() {
            return new File(System.getProperty("java.io.tmpdir"));
        }
    }

    private static MockPrefsContext allocateMockContext(
            Map<String, Map<String, Object>> prefsByName,
            AtomicInteger commitCount,
            AtomicInteger applyCount,
            AtomicBoolean throwOnGetPrefs) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        MockPrefsContext ctx = (MockPrefsContext) alloc.invoke(unsafe, MockPrefsContext.class);
        ctx.prefsByName = prefsByName;
        ctx.commitCount = commitCount;
        ctx.applyCount = applyCount;
        ctx.throwOnGetPrefs = throwOnGetPrefs;
        return ctx;
    }

    private static SharedPreferences createMapPrefs(
            final Map<String, Object> store,
            final AtomicInteger commitCount,
            final AtomicInteger applyCount) {
        final SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.Editor.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.Editor.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("putBoolean".equals(m) || "putInt".equals(m) || "putLong".equals(m)
                            || "putFloat".equals(m) || "putString".equals(m)) {
                        if (args[1] == null) {
                            store.remove((String) args[0]);
                        } else {
                            store.put((String) args[0], args[1]);
                        }
                        return proxy;
                    }
                    if ("remove".equals(m)) {
                        store.remove((String) args[0]);
                        return proxy;
                    }
                    if ("clear".equals(m)) {
                        store.clear();
                        return proxy;
                    }
                    if ("commit".equals(m)) {
                        if (commitCount != null) commitCount.incrementAndGet();
                        return Boolean.TRUE;
                    }
                    if ("apply".equals(m)) {
                        if (applyCount != null) applyCount.incrementAndGet();
                        return null;
                    }
                    return null;
                });

        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("edit".equals(m)) return editor;
                    if ("contains".equals(m)) return store.containsKey(args[0]);
                    if ("getAll".equals(m)) return new HashMap<>(store);
                    if ("getBoolean".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).intValue() : args[1];
                    }
                    if ("getLong".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof Number ? ((Number) v).longValue() : args[1];
                    }
                    if ("getString".equals(m)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("registerOnSharedPreferenceChangeListener".equals(m)
                            || "unregisterOnSharedPreferenceChangeListener".equals(m)) {
                        return null;
                    }
                    return null;
                });
    }

    public static void main(String[] args) throws Exception {
        try {
            testPinnedNotificationPolicyAndText();
            testCg73BootSurvivalAndTransientWarpBypass();
            testConfigGhostSyncCommitAndQuickGhost();
            testConfigInitFailureIsRetryable();
            testLocalReadStoreColdStartBufferingAndReplay();
            testLocalReadStoreClearAllAndPendingClearAll();
            System.out.println("ColgramCg47GhostAndNotifTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramConfig.resetForTest();
            ColgramLocalReadStore.resetForTests();
            ColgramForegroundService.resetStateForTest();
            ColgramWarpTunnel.resetFailoverStateForTest();
        }
    }

    private static void testPinnedNotificationPolicyAndText() {
        ColgramConfig.resetForTest();
        check(ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "CG73: pinned_bg_notification_enabled must default to true");

        Map<String, Object> backing = new ConcurrentHashMap<>();
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger applies = new AtomicInteger();
        SharedPreferences sp = createMapPrefs(backing, commits, applies);
        ColgramConfig.migrateAndLoadForTest(sp);
        check(ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "CG73: empty prefs must default pinned_bg_notification_enabled=true");
        checkEq(Boolean.TRUE, backing.get("pinned_bg_notif_cg73_migrated"),
                "CG73 migration flag persisted");
        checkEq(Boolean.TRUE, backing.get("pinned_bg_notification_enabled"),
                "CG73 migration enables pinned_bg_notification_enabled once");

        ColgramConfig.setPinnedBackgroundNotificationEnabled(false);
        check(!ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "setPinnedBackgroundNotificationEnabled(false) clears cache");
        checkEq(Boolean.FALSE, backing.get("pinned_bg_notification_enabled"),
                "pinned_bg_notification_enabled=false persisted");
        check(commits.get() >= 1, "pinned_bg_notification_enabled persists synchronously via commit()");

        ColgramConfig.resetForTest();
        ColgramConfig.migrateAndLoadForTest(sp);
        check(!ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "CG73: explicit pinned_bg_notification_enabled=false survives reload after migration");

        ColgramConfig.setPinnedBackgroundNotificationEnabled(true);
        check(ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "setPinnedBackgroundNotificationEnabled(true) updates cache");
        checkEq(Boolean.TRUE, backing.get("pinned_bg_notification_enabled"),
                "pinned_bg_notification_enabled=true persisted to SharedPreferences");

        // Pre-CG73 prefs: always_background=true and pinned=false migrates once to true
        ColgramConfig.resetForTest();
        Map<String, Object> preCg73 = new ConcurrentHashMap<>();
        preCg73.put("always_background_enabled", Boolean.TRUE);
        preCg73.put("pinned_bg_notification_enabled", Boolean.FALSE);
        SharedPreferences preCg73Sp = createMapPrefs(preCg73, new AtomicInteger(), new AtomicInteger());
        ColgramConfig.migrateAndLoadForTest(preCg73Sp);
        check(ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "CG73: pre-migration alwaysBg=true & pinned=false upgrades once to true");
        checkEq(Boolean.TRUE, preCg73.get("pinned_bg_notif_cg73_migrated"),
                "CG73 migration marker set on upgrade");

        // Pre-CG73 prefs: always_background=false and pinned=false keeps false
        ColgramConfig.resetForTest();
        Map<String, Object> preCg73BgOff = new ConcurrentHashMap<>();
        preCg73BgOff.put("always_background_enabled", Boolean.FALSE);
        preCg73BgOff.put("pinned_bg_notification_enabled", Boolean.FALSE);
        SharedPreferences preCg73BgOffSp = createMapPrefs(preCg73BgOff, new AtomicInteger(), new AtomicInteger());
        ColgramConfig.migrateAndLoadForTest(preCg73BgOffSp);
        check(!ColgramConfig.isPinnedBackgroundNotificationEnabled(),
                "CG73: pre-migration alwaysBg=false & pinned=false stays false");

        // Legacy 3-arg compatibility
        check(!ColgramForegroundService.shouldRunPinnedForegroundService(false, false, false),
                "Normal human account with no bots/broadcast/opt-in must NOT pin FGS notification");
        check(ColgramForegroundService.shouldRunPinnedForegroundService(true, false, false),
                "Bot account must keep FGS pinned");
        check(ColgramForegroundService.shouldRunPinnedForegroundService(false, true, false),
                "Active broadcast must keep FGS pinned");
        check(ColgramForegroundService.shouldRunPinnedForegroundService(false, false, true),
                "Explicit opt-in must keep FGS pinned");

        // CG73 4-arg policy: (alwaysBg && pinnedOptIn) || hasBots || hasActiveBroadcast
        check(ColgramForegroundService.shouldRunPinnedForegroundService(true, false, false, true),
                "4-arg: alwaysBg && pinnedOptIn starts FGS");
        check(!ColgramForegroundService.shouldRunPinnedForegroundService(false, false, false, true),
                "4-arg: alwaysBg=false suppresses human-only FGS even if pinnedOptIn=true");
        check(!ColgramForegroundService.shouldRunPinnedForegroundService(true, false, false, false),
                "4-arg: explicit pinnedOptIn=false suppresses human-only FGS");
        check(ColgramForegroundService.shouldRunPinnedForegroundService(false, true, false, false),
                "4-arg: bot accounts always pin FGS");
        check(ColgramForegroundService.shouldRunPinnedForegroundService(false, false, true, false),
                "4-arg: active broadcast always pins FGS");

        check(ColgramForegroundService.shouldKeepBackgroundAlive(true, false),
                "Legacy shouldKeepBackgroundAlive(true, false) remains true");
        check(!ColgramForegroundService.shouldKeepBackgroundAlive(false, false),
                "Legacy shouldKeepBackgroundAlive(false, false) remains false");

        String botText = ColgramForegroundService.resolveIdleNotificationText(true);
        String optInText = ColgramForegroundService.resolveIdleNotificationText(false);
        check(botText.contains("бот"), "Bot idle notification mentions bot sync: " + botText);
        check(!botText.contains("Тихий эко-фон 24/7"), "Bot text removes old useless label");
        check(!optInText.contains("Тихий эко-фон 24/7"), "Opt-in text removes old useless label");
        check(optInText.contains("удержание"), "Opt-in text is honest minimal status: " + optInText);
    }

    private static void testCg73BootSurvivalAndTransientWarpBypass() {
        // SmartPulse 10-arg: FGS absent + alwaysBg=true must NEVER choose non-waking ZERO_WAKE
        ColgramForegroundService.SmartPulsePlan noFgsPlan =
                ColgramForegroundService.computeSmartPulsePlan(
                        true, false, false, true, 0L, 0, 5, false, false, false);
        check(noFgsPlan.wakeup && noFgsPlan.allowWhileIdle,
                "CG73: !fgsRunning && alwaysBg must use ELAPSED_REALTIME_WAKEUP with setAndAllowWhileIdle");
        check(!ColgramForegroundService.SMART_PULSE_MODE_ZERO_WAKE.equals(noFgsPlan.mode),
                "CG73: !fgsRunning && alwaysBg must NEVER choose ZERO_WAKE");
        checkEq(20L * 60_000L, noFgsPlan.intervalMs,
                "CG73: !fgsRunning && alwaysBg uses 20m wake cadence");

        // No-exempt fallback interval: 20m when FGS is absent + alwaysBg=true; 6h when healthy & FGS running
        checkEq(20L * 60_000L,
                ColgramBootJobService.computeNoExemptFallbackIntervalMs(0, false, false, true, false),
                "CG73: no-exempt fallback uses 20m when !fgsRunning && alwaysBg");
        checkEq(6L * 60L * 60_000L,
                ColgramBootJobService.computeNoExemptFallbackIntervalMs(0, false, false, true, true),
                "CG73: no-exempt fallback keeps 6h healthy cadence when FGS is running");
        checkEq(6L * 60L * 60_000L,
                ColgramBootJobService.computeNoExemptFallbackIntervalMs(0, false, false),
                "Legacy 3-arg computeNoExemptFallbackIntervalMs keeps 6h");

        // Non-destructive transient boot bypass preserves warp_enabled=true on disk
        ColgramConfig.resetForTest();
        ColgramWarpTunnel.resetFailoverStateForTest();
        Map<String, Object> backing = new ConcurrentHashMap<>();
        backing.put("warp_enabled", Boolean.TRUE);
        SharedPreferences sp = createMapPrefs(backing, new AtomicInteger(), new AtomicInteger());
        ColgramConfig.migrateAndLoadForTest(sp);
        check(ColgramConfig.isWarpEnabled(), "warp_enabled starts true");
        try {
            ColgramDpiBypass.stop();
            ColgramWarpTunnel.engageTransientBootBypass(null);
            check(!ColgramWarpTunnel.isUp(), "WARP reports down during transient boot bypass");
            check(ColgramWarpTunnel.isFailoverBypassActive(), "Transient boot bypass marks failover active");
            check(ColgramWarpTunnel.isPendingForegroundWarpRestore(),
                    "Transient boot bypass arms pendingForegroundWarpRestore");
            check(ColgramWarpTunnel.isAutoRecoverWanted(),
                    "Transient boot bypass arms autoRecoverWanted");
            check(ColgramConfig.isWarpEnabled(),
                    "Transient boot bypass preserves in-memory warp_enabled=true");
            checkEq(Boolean.TRUE, backing.get("warp_enabled"),
                    "Transient boot bypass preserves persisted warp_enabled=true on disk");

            ColgramWarpTunnel.verifyLiveState(null);
            check(ColgramConfig.isWarpEnabled(),
                    "verifyLiveState must NOT clear warp_enabled while pendingForegroundWarpRestore=true");
            checkEq(Boolean.TRUE, backing.get("warp_enabled"),
                    "verifyLiveState keeps persisted warp_enabled=true on disk");
        } finally {
            ColgramWarpTunnel.resetFailoverStateForTest();
        }
    }

    private static void testConfigGhostSyncCommitAndQuickGhost() {
        ColgramConfig.resetForTest();
        Map<String, Object> backing = new ConcurrentHashMap<>();
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger applies = new AtomicInteger();
        SharedPreferences sp = createMapPrefs(backing, commits, applies);
        ColgramConfig.migrateAndLoadForTest(sp);

        check(!ColgramConfig.isQuickGhostActive(), "Quick Ghost starts false");

        ColgramConfig.setGhostTypingEnabled(true);
        check(ColgramConfig.isQuickGhostActive(),
                "isQuickGhostActive() must reflect ghostTypingEnabled=true");
        checkEq(Boolean.TRUE, backing.get("ghost_typing_indicator"), "ghost_typing persisted");
        checkEq(1, commits.get(), "setGhostTypingEnabled commits synchronously");
        ColgramConfig.setGhostTypingEnabled(false);

        ColgramConfig.setStealthStoriesEnabled(true);
        check(ColgramConfig.isQuickGhostActive(),
                "isQuickGhostActive() must reflect stealthStoriesEnabled=true");
        checkEq(Boolean.TRUE, backing.get("stealth_stories_enabled"), "stealth_stories persisted");
        checkEq(3, commits.get(), "setStealthStoriesEnabled commits synchronously");
        ColgramConfig.setStealthStoriesEnabled(false);

        int beforeRead = commits.get();
        ColgramConfig.setGhostReadEnabled(true);
        check(ColgramConfig.isQuickGhostActive(), "isQuickGhostActive() reflects ghostRead");
        checkEq(beforeRead + 1, commits.get(), "setGhostReadEnabled commits synchronously");

        int beforeOnline = commits.get();
        ColgramConfig.setGhostOnlineEnabled(true);
        checkEq(beforeOnline + 1, commits.get(), "setGhostOnlineEnabled commits synchronously");
        checkEq(Boolean.FALSE, backing.get("always_online_mode"), "ghost online clears always_online");

        int beforeQuick = commits.get();
        ColgramConfig.setQuickGhostMode(false);
        checkEq(beforeQuick + 1, commits.get(), "setQuickGhostMode commits synchronously");
        check(!ColgramConfig.isQuickGhostActive(), "Quick Ghost off after setQuickGhostMode(false)");

        int beforeMax = commits.get();
        ColgramConfig.setMaxAnonymityEnabled(true);
        checkEq(beforeMax + 1, commits.get(), "setMaxAnonymityEnabled(true) commits synchronously");
        check(ColgramConfig.isGhostReadEnabled()
                && ColgramConfig.isGhostOnlineEnabled()
                && ColgramConfig.isGhostTypingEnabled()
                && ColgramConfig.isStealthStoriesEnabled(),
                "Max Anonymity enables all 4 ghost/stealth flags");
    }

    private static void testConfigInitFailureIsRetryable() throws Exception {
        ColgramConfig.resetForTest();
        Map<String, Map<String, Object>> byName = new ConcurrentHashMap<>();
        Map<String, Object> secure = new ConcurrentHashMap<>();
        secure.put("ghost_offline_mode", Boolean.TRUE);
        secure.put("ghost_read_receipts", Boolean.TRUE);
        byName.put("colgram_secure_config", secure);

        AtomicBoolean fail = new AtomicBoolean(true);
        MockPrefsContext ctx = allocateMockContext(byName, new AtomicInteger(), new AtomicInteger(), fail);
        ColgramConfig.init(ctx);
        check(!ColgramConfig.isGhostOnlineEnabled(), "Failed init leaves default before retry");

        fail.set(false);
        ColgramConfig.init(ctx);
        check(ColgramConfig.isGhostOnlineEnabled(), "Retry init after failure loads ghost_offline_mode=true");
        check(ColgramConfig.isGhostReadEnabled(), "Retry init after failure loads ghost_read_receipts=true");
    }

    private static void testLocalReadStoreColdStartBufferingAndReplay() throws Exception {
        ColgramLocalReadStore.resetForTests();

        final long dm = 1001L;
        final long ch = -1002002L;
        final long dropDid = 3003L;
        final long diskAheadDid = 4004L;
        final long clearThenLowerDid = 5005L;

        // Simulate cold-start writes arriving BEFORE async init() binds prefs
        check(ColgramLocalReadStore.recordLocalRead(null, 0, dm, 500), "pre-init record dm=500");
        check(ColgramLocalReadStore.recordLocalRead(null, 0, diskAheadDid, 200), "pre-init record ahead=200");
        ColgramLocalReadStore.clearDialog(null, 0, dropDid);
        check(ColgramLocalReadStore.recordLocalMentionRead(null, 0, dm, 42), "pre-init mention id=42");
        check(ColgramLocalReadStore.recordAllMentionsRead(null, 0, ch, 100), "pre-init mention wm=100");
        ColgramLocalReadStore.clearDialog(null, 0, clearThenLowerDid);
        check(ColgramLocalReadStore.recordLocalRead(null, 0, clearThenLowerDid, 250),
                "pre-init clear then record 250");

        Map<String, Map<String, Object>> byName = new ConcurrentHashMap<>();
        Map<String, Object> wmPrefs = new ConcurrentHashMap<>();
        wmPrefs.put("wm_0_" + dm, 300);
        wmPrefs.put("wm_0_" + ch, 900);
        wmPrefs.put("wm_0_" + dropDid, 777);
        wmPrefs.put("wm_0_" + diskAheadDid, 800);
        wmPrefs.put("wm_0_" + clearThenLowerDid, 900);
        byName.put("colgram_local_read_watermarks", wmPrefs);

        MockPrefsContext ctx = allocateMockContext(byName, new AtomicInteger(), new AtomicInteger(), new AtomicBoolean(false));
        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "ColgramLocalReadStore async init completes");

        checkEq(500, wmPrefs.get("wm_0_" + dm), "buffered higher watermark replayed to disk");
        checkEq(500, ColgramLocalReadStore.getLocalReadMax(ctx, 0, dm), "memory keeps 500");
        checkEq(900, ColgramLocalReadStore.getLocalReadMax(ctx, 0, ch), "existing disk watermark loaded");
        check(!wmPrefs.containsKey("wm_0_" + dropDid), "buffered clearDialog removed disk entry");
        checkEq(0, ColgramLocalReadStore.getLocalReadMax(ctx, 0, dropDid), "cleared dialog not resurrected");
        checkEq(800, wmPrefs.get("wm_0_" + diskAheadDid), "disk-ahead monotonic value preserved on disk");
        checkEq(800, ColgramLocalReadStore.getLocalReadMax(ctx, 0, diskAheadDid), "disk-ahead merged into memory");
        checkEq(250, wmPrefs.get("wm_0_" + clearThenLowerDid), "clear-then-record persists 250 over old disk 900");
        checkEq(250, ColgramLocalReadStore.getLocalReadMax(ctx, 0, clearThenLowerDid), "clear-then-record memory is 250");
        checkEq("42", wmPrefs.get("mids_0_" + dm), "buffered mention id persisted to disk");
        checkEq(100, wmPrefs.get("mwm_0_" + ch), "buffered mention watermark persisted to disk");
    }

    private static void testLocalReadStoreClearAllAndPendingClearAll() throws Exception {
        final long dm = 7007L;
        final long ch = -1008008L;

        // First: production clearAll() keeps prefs & initialized intact
        ColgramLocalReadStore.resetForTests();
        Map<String, Map<String, Object>> byName = new ConcurrentHashMap<>();
        Map<String, Object> wmPrefs = new ConcurrentHashMap<>();
        byName.put("colgram_local_read_watermarks", wmPrefs);
        MockPrefsContext ctx = allocateMockContext(byName, new AtomicInteger(), new AtomicInteger(), new AtomicBoolean(false));
        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "init completes");

        check(ColgramLocalReadStore.recordLocalRead(ctx, 0, dm, 510), "record dm=510");
        check(ColgramLocalReadStore.recordLocalMentionRead(ctx, 0, dm, 50), "record mention=50");
        check(ColgramLocalReadStore.hasPendingWatermarks(ctx, 0), "has pending watermarks before clearAll");
        check(ColgramLocalReadStore.hasPendingMentionReads(ctx, 0), "has pending mentions before clearAll");

        ColgramLocalReadStore.clearAll(ctx);
        check(!ColgramLocalReadStore.hasPendingWatermarks(ctx, 0), "clearAll wipes watermarks");
        check(!ColgramLocalReadStore.hasPendingMentionReads(ctx, 0), "clearAll wipes mention reads");
        check(wmPrefs.isEmpty(), "clearAll clears SharedPreferences");

        // prefs must remain bound so writes coalesce and persist cleanly on flushNow() without another init()
        check(ColgramLocalReadStore.recordLocalRead(ctx, 0, dm, 600), "record dm=600 immediately after clearAll");
        ColgramLocalReadStore.flushNow();
        checkEq(600, wmPrefs.get("wm_0_" + dm), "CG64: post-clearAll write persists via debounced store flushNow without re-init");

        // Second: pending clearAll() before init() drops stale disk data while keeping post-clear writes
        ColgramLocalReadStore.resetForTests();
        wmPrefs.clear();
        wmPrefs.put("wm_0_" + dm, 999);
        check(ColgramLocalReadStore.recordLocalRead(null, 0, dm, 100), "pre-clear write");
        ColgramLocalReadStore.clearAll(null);
        check(ColgramLocalReadStore.recordLocalRead(null, 0, ch, 55), "post-clear pre-init write");

        ColgramLocalReadStore.init(ctx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "init after pendingClearAll completes");
        ColgramLocalReadStore.flushNow();
        check(!wmPrefs.containsKey("wm_0_" + dm), "pendingClearAll dropped stale disk entry");
        checkEq(0, ColgramLocalReadStore.getLocalReadMax(ctx, 0, dm), "pendingClearAll keeps cleared entry at 0");
        checkEq(55, wmPrefs.get("wm_0_" + ch), "post-clear pre-init write persisted");
        checkEq(55, ColgramLocalReadStore.getLocalReadMax(ctx, 0, ch), "post-clear pre-init write in memory");
    }
}
