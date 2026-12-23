package org.colgram.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CG47 Zero-Load & Zero-Flap verification:
 *   1. LocalMasqueH2Bridge kills the 40Hz (25ms) busy timer on idle ESTABLISHED TCP flows and
 *      honors 45s screen-off / 120s Doze H2 PING intervals even with idle flows present.
 *   2. WsBridge activates HOT_POOL_IDLE_TTL_MS=54s (>= 48s refresh), uses monotonic clock,
 *      tightens pools (RACE=16, TCP_RACE=24, MEDIA_PREWARM=4), caps Wi-Fi/cellular prewarm churn,
 *      and preserves 1 primary Main-DC socket on brief background.
 *   3. DpiBypass replaces 1Hz silent-TX polling with one-shot deadline scheduling, gates
 *      always-background override on screen-interactive + power/Doze state, applies exponential
 *      10s->60s callback backoff, raises ECO keepalive idle to 90s, honors 120s Doze on Main-DC,
 *      and tightens worker/overflow pools to 24/24.
 *   4. ProxyManager debounces overlay detach/reattach (>=5s), deduplicates wake recovery (9s),
 *      raises wake Push RX freshness to 120s, and stops getProxySelectionStatus() from calling
 *      markProxyScreenActive().
 *   5. ForegroundService raises ALWAYS_BG_KEEPALIVE_PULSE_MS to 300s (5m).
 *   6. PowerGuard caches isDeviceIdle (15s TTL) & reuses static BATTERY_CHANGED filter;
 *      Optimizer snapshotMotionState / cachedUiMotionFrameIntervalMs cache for 5s with 0 IPCs.
 *   7. NewsConfig caches SharedPreferences + volatile fields across repeated getters.
 */
public final class ColgramCg47ZeroLoadTest {
    private static int checks = 0;

    private ColgramCg47ZeroLoadTest() {}

    public static void main(String[] args) throws Exception {
        test1MasqueIdleTimerAndPingIntervals();
        test2WsBridgeIdleTtlPoolsAndBackgroundTrim();
        test3DpiBypassSilentTxOneShotIdleMainDcAndKeepalive();
        test4ProxyManagerDebounceWakeDedupAndStatusPoll();
        test5ForegroundServicePulseAndMotionSnapshotCache();
        test6NewsConfigInMemoryPrefsCache();
        System.out.println("ColgramCg47ZeroLoadTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        checks++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        check(expected == actual, msg + " (expected=" + expected + ", actual=" + actual + ")");
    }

    private static void test1MasqueIdleTimerAndPingIntervals() throws Exception {
        checkEq(90_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_IDLE_PING_INTERVAL_MS,
                "Screen-off H2 PING interval must be 90s");
        checkEq(180_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_DEEP_DOZE_PING_INTERVAL_MS,
                "CG65: Doze/thermal H2 PING interval must be 180s");
        checkEq(55_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(false, true, false, false),
                "Host-BG cool with flow keeps 55s H2 PING");
        checkEq(90_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(false, false, false, false),
                "Screen-off with idle flow relaxes H2 PING to 90s");
        checkEq(180_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeH2PingIntervalMs(false, false, true, true),
                "CG65: Doze with idle flow sets H2 PING to 180s");

        byte[] primaryIp = new byte[]{(byte) 172, 16, 0, 2};
        ColgramWarpMasqueTunnel.MasqueIdentity primaryId =
                new ColgramWarpMasqueTunnel.MasqueIdentity(null, new byte[]{1}, new byte[]{2}, primaryIp);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(primaryId, null, null);
        try {
            OutputStream sink = new ByteArrayOutputStream();
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]), sink, null, false);
            bridge.setBoundForTest(new java.net.ServerSocket(0));
            bridge.setCarrierForTest(carrier);

            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow flow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, carrier, primaryIp,
                            new byte[]{(byte) 149, (byte) 154, (byte) 167, 51}, 51234, 443, true);
            Field synAckedF = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow.class
                    .getDeclaredField("synAcked");
            synAckedF.setAccessible(true);
            synAckedF.setBoolean(flow, true);

            check(!flow.needsFastTimerTick(),
                    "Idle established TCP flow with 0 unacked TX / 0 pending ACK must NOT need 25ms tick");
            bridge.registerTcpFlowForTest(flow);
            // Wait for wakeRtoTimer single tick to settle into one-shot carrier ping delay.
            Thread.sleep(60L);
            check(!bridge.isFastTimerActiveForTest(),
                    "Idle established TCP flow must NOT hold 40Hz (25ms) busy timer");
            check(bridge.scheduledTimerDelayMsForTest() >= 1_000L,
                    "Idle timer delay must sleep >= 1,000ms one-shot, got " + bridge.scheduledTimerDelayMsForTest());
        } finally {
            bridge.close();
        }
    }

    private static void test2WsBridgeIdleTtlPoolsAndBackgroundTrim() throws Exception {
        checkEq(24, ColgramTelegramWsBridge.racePoolMaxThreadsForTest(), "RACE_POOL=24");
        checkEq(36, ColgramTelegramWsBridge.tcpRacePoolMaxThreadsForTest(), "TCP_RACE_POOL=36");
        checkEq(6, ColgramTelegramWsBridge.prewarmMediaPoolMaxThreadsForTest(), "PREWARM_MEDIA_POOL=6");
        check(ColgramTelegramWsBridge.HOT_POOL_IDLE_TTL_MS >= ColgramTelegramWsBridge.HOT_POOL_IDLE_REFRESH_MS + 6_000L,
                "HOT_POOL_IDLE_TTL_MS must exceed HOT_POOL_IDLE_REFRESH_MS by >= 6s");
        checkEq(2, ColgramTelegramWsBridge.HOT_MEDIA_WIFI_CAP, "Wi-Fi media hot cap=2");
        check(ColgramTelegramWsBridge.SECONDARY_PREWARM_STEP_MS >= 250L
                        && ColgramTelegramWsBridge.SECONDARY_PREWARM_STEP_MS <= 500L,
                "Secondary prewarm stagger must be 250..500ms");

        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
        ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> true);
        try {
            long now = ColgramDpiBypass.safeElapsedRealtime();
            ColgramTelegramWsBridge.WsSession main1 = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    new OpenDummySocket(), new OpenDummySocket(),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            ColgramTelegramWsBridge.WsSession main2 = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    new OpenDummySocket(), new OpenDummySocket(),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            ColgramTelegramWsBridge.WsSession media1 = new ColgramTelegramWsBridge.WsSession(
                    2, -2, "149.154.167.220", "kws2-1.web.telegram.org",
                    new OpenDummySocket(), new OpenDummySocket(),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            check(ColgramTelegramWsBridge.offerHotMainForTest(main1, now), "offer main1");
            check(ColgramTelegramWsBridge.offerHotMainForTest(main2, now), "offer main2");
            check(ColgramTelegramWsBridge.offerHotMediaForTest(media1, now), "offer media1");
            ColgramTelegramWsBridge.onBackgroundPause();
            checkEq(1, ColgramTelegramWsBridge.hotMainPoolSizeForTest(2),
                    "onBackgroundPause keeps strictly 1 primary Main-DC socket warm");
            checkEq(0, ColgramTelegramWsBridge.hotMediaPoolSizeForTest(2),
                    "onBackgroundPause clears Media-DC hot pool");
            check(media1.isClosed(), "Evicted media socket must close");
        } finally {
            ColgramTelegramWsBridge.drainPrewarmedPool();
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
            ColgramTelegramWsBridge.resetNetworkState(false);
        }
    }

    private static void test3DpiBypassSilentTxOneShotIdleMainDcAndKeepalive() {
        checkEq(24, ColgramDpiBypass.maxWorkerPoolThreadsForTest(), "workerPool=24");
        checkEq(24, ColgramDpiBypass.overflowWorkerPoolCapacityForTest(), "overflowWorkerPool=24");
        checkEq(90, ColgramDpiBypass.ECO_KEEPALIVE_IDLE_SEC, "ECO_KEEPALIVE_IDLE_SEC=90");
        checkEq(ColgramDpiBypass.KEEPALIVE_MODE_DOZE,
                ColgramDpiBypass.computeCellularKeepaliveMode(false, false, false, true, true),
                "Main-DC honors DOZE_KEEPALIVE (150s) during Doze instead of downgrading to ECO");
        checkEq(90_000L, ColgramDpiBypass.IDLE_MAIN_DC_SCREEN_OFF_THRESHOLD_MS, "CG65: screen-off idle Main-DC=90s");
        checkEq(90_000L, ColgramDpiBypass.IDLE_MAIN_DC_SCREEN_OFF_ECO_THRESHOLD_MS, "CG65: screen-off eco idle Main-DC=90s");
        checkEq(150_000L, ColgramDpiBypass.IDLE_MAIN_DC_DOZE_THRESHOLD_MS, "CG65: Doze idle Main-DC=150s");
        checkEq(10_000L, ColgramDpiBypass.computeMainDcProactiveCooldownMs(0), "cooldown streak 0 = 10s");
        checkEq(20_000L, ColgramDpiBypass.computeMainDcProactiveCooldownMs(1), "cooldown streak 1 = 20s");
        checkEq(40_000L, ColgramDpiBypass.computeMainDcProactiveCooldownMs(2), "cooldown streak 2 = 40s");
        checkEq(60_000L, ColgramDpiBypass.computeMainDcProactiveCooldownMs(3), "cooldown streak 3 = 60s");
        checkEq(60_000L, ColgramDpiBypass.computeMainDcProactiveCooldownMs(9), "cooldown streak 9 capped 60s");

        ColgramConfig.setAlwaysBackgroundEnabled(true);
        ColgramDpiBypass.setScreenInteractiveForKeepalive(false);
        check(!ColgramDpiBypass.isInteractiveOrAlwaysBackgroundActive(),
                "CG64.4: screen-off BG stops Java/tgnet keepalive wakes even when alwaysBg=true");
        ColgramConfig.setAlwaysBackgroundEnabled(false);
        check(!ColgramDpiBypass.isInteractiveOrAlwaysBackgroundActive(),
                "screen-off with alwaysBg=false disables idle keepalive");
        ColgramConfig.setAlwaysBackgroundEnabled(true);
        ColgramDpiBypass.setScreenInteractiveForKeepalive(true);
        check(ColgramDpiBypass.isInteractiveOrAlwaysBackgroundActive(),
                "alwaysBg remains active when screen is interactive");

        // Verify silent-TX deadline computation schedules exact probe deadline (2500ms direct / 3000ms L3), not 1s!
        ColgramDpiBypass.ActiveSession s = ColgramDpiBypass.registerActiveSession(
                new OpenDummySocket(), new OpenDummySocket(), true, true, false);
        try {
            long t0 = ColgramDpiBypass.safeElapsedRealtime();
            s.hasReceivedUpstreamRx = true;
            s.lastRxAtMs = t0 - 1_000L;
            s.firstUnansweredTxAtMs = t0;
            s.hasExplicitTxSizes = true;
            s.txBytesSinceReply = 128L;
            long delay = ColgramDpiBypass.computeNextSilentWriteCheckDelayMs(t0);
            checkEq(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_PROBE_MS, delay,
                    "One-shot silent-TX deadline must jump straight to 2,500ms probe deadline (not 1,000ms)");
        } finally {
            s.closeNow();
        }
    }

    private static void test4ProxyManagerDebounceWakeDedupAndStatusPoll() throws Exception {
        checkEq(120_000L, ColgramProxyManager.WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS,
                "WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS=120s");
        ColgramProxyManager.resetOverlayDebounceForTest();
        check(!ColgramProxyManager.isOverlayDesiredStateDebounced(true, 10_000L),
                "First overlay transition starts debounce timer");
        check(!ColgramProxyManager.isOverlayDesiredStateDebounced(true, 14_999L),
                "Overlay transition inside 5s debounce must not trigger");
        check(ColgramProxyManager.isOverlayDesiredStateDebounced(true, 15_000L),
                "Overlay transition stable >= 5s triggers");
        check(!ColgramProxyManager.isOverlayDesiredStateDebounced(false, 15_500L),
                "Opposite overlay flap resets debounce window");

        check(ColgramProxyManager.tryAcquireWakeRecoveryWindow(100_000L),
                "First wake recovery acquires 9s flight guard");
        check(!ColgramProxyManager.tryAcquireWakeRecoveryWindow(105_000L),
                "Second wake recovery within 9s is deduplicated");
        check(ColgramProxyManager.tryAcquireWakeRecoveryWindow(109_000L),
                "Wake recovery allowed once 9s window elapses");

        // getProxySelectionStatus() must NOT mark proxy screen visible!
        Field lastVisF = ColgramProxyManager.class.getDeclaredField("lastProxyScreenInteractionAtMs");
        lastVisF.setAccessible(true);
        lastVisF.setLong(null, 0L);
        ColgramProxyManager.getProxySelectionStatus();
        checkEq(0L, lastVisF.getLong(null),
                "getProxySelectionStatus() must NOT call markProxyScreenActive()");
        check(!ColgramProxyManager.isProxyScreenVisible(),
                "isProxyScreenVisible() stays false after getProxySelectionStatus()");
    }

    private static void test5ForegroundServicePulseAndMotionSnapshotCache() {
        checkEq(300_000L, ColgramForegroundService.ALWAYS_BG_KEEPALIVE_PULSE_MS,
                "ALWAYS_BG_KEEPALIVE_PULSE_MS=300s");
        checkEq(120_000L, ColgramForegroundService.PUSH_RX_FRESHNESS_WAKE_MS,
                "PUSH_RX_FRESHNESS_WAKE_MS=120s");

        ColgramPowerGuard.resetForTest();
        ColgramOptimizer.resetForTest();
        check(ColgramOptimizer.evaluateRichMotionAllowed(ColgramOptimizer.ECO_SMART, false, false, false, false),
                "Rich motion allowed when cool, interactive, non-Doze");
        check(!ColgramOptimizer.evaluateRichMotionAllowed(ColgramOptimizer.ECO_SMART, false, false, false, true),
                "Rich motion disabled during Doze");
        check(!ColgramOptimizer.evaluateRichMotionAllowed(ColgramOptimizer.ECO_SMART, false, false, true, false),
                "Rich motion disabled when warm");
        check(!ColgramOptimizer.evaluateRichMotionAllowed(ColgramOptimizer.ECO_SMART, true, false, false, false),
                "Rich motion disabled in Power Saver");
        check(ColgramOptimizer.snapshotMotionState(null), "snapshotMotionState(null) returns true");
        checkEq(16L, ColgramOptimizer.cachedUiMotionFrameIntervalMs(null),
                "cachedUiMotionFrameIntervalMs returns 16ms when rich allowed");
    }

    private static final class MockPrefsContext extends ContextWrapper {
        SharedPreferences sp;
        AtomicInteger getPrefsCalls;

        MockPrefsContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            getPrefsCalls.incrementAndGet();
            return sp;
        }
    }

    private static void test6NewsConfigInMemoryPrefsCache() throws Exception {
        ColgramNewsConfig.resetForTest();
        final AtomicInteger getPrefsCalls = new AtomicInteger(0);
        final AtomicInteger getBoolCalls = new AtomicInteger(0);
        final Map<String, Object> store = new HashMap<>();
        store.put("compact_mode", Boolean.FALSE);
        store.put("default_tab", ColgramNewsConfig.TAB_ADDED);

        final SharedPreferences sp = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getBoolean".equals(name)) {
                        getBoolCalls.incrementAndGet();
                        Object v = store.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Integer ? v : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("getStringSet".equals(name)) {
                        Object v = store.get(args[0]);
                        return v instanceof Set ? v : args[1];
                    }
                    if ("edit".equals(name)) {
                        return Proxy.newProxyInstance(
                                SharedPreferences.Editor.class.getClassLoader(),
                                new Class<?>[]{SharedPreferences.Editor.class},
                                (ep, em, ea) -> {
                                    String en = em.getName();
                                    if ("putBoolean".equals(en) || "putInt".equals(en)
                                            || "putString".equals(en)) {
                                        store.put((String) ea[0], ea[1]);
                                        return ep;
                                    }
                                    if ("putStringSet".equals(en)) {
                                        store.put((String) ea[0], new HashSet<>((Set<?>) ea[1]));
                                        return ep;
                                    }
                                    if ("remove".equals(en)) {
                                        store.remove(ea[0]);
                                        return ep;
                                    }
                                    if ("commit".equals(en)) {
                                        return Boolean.TRUE;
                                    }
                                    return null;
                                });
                    }
                    return null;
                });

        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        MockPrefsContext ctx = (MockPrefsContext) alloc.invoke(unsafe, MockPrefsContext.class);
        ctx.sp = sp;
        ctx.getPrefsCalls = getPrefsCalls;

        check(!ColgramNewsConfig.isCompactMode(ctx), "Loads compact_mode=false from prefs");
        checkEq(ColgramNewsConfig.TAB_ADDED, ColgramNewsConfig.getDefaultTab(ctx), "Loads TAB_ADDED from prefs");
        int initialPrefsCalls = getPrefsCalls.get();
        int initialBoolCalls = getBoolCalls.get();
        for (int i = 0; i < 8; i++) {
            ColgramNewsConfig.isCompactMode(ctx);
            ColgramNewsConfig.getDefaultTab(ctx);
            ColgramNewsConfig.isAutoTranslateEnabled(ctx);
            ColgramNewsConfig.isTranslateBannerDismissed(ctx);
            ColgramNewsConfig.isChannelStripVisible(ctx);
            ColgramNewsConfig.isHideMutedChannels(ctx);
            ColgramNewsConfig.isShowArchivedChannels(ctx);
            ColgramNewsConfig.getSelectedFolderId(ctx);
        }
        checkEq(1, initialPrefsCalls, "SharedPreferences acquired exactly once");
        checkEq(initialPrefsCalls, getPrefsCalls.get(), "Repeated getters perform 0 extra getSharedPreferences calls");
        checkEq(initialBoolCalls, getBoolCalls.get(), "Repeated getters perform 0 extra SharedPreferences.getBoolean calls");
        ColgramNewsConfig.setCompactMode(ctx, true);
        check(ColgramNewsConfig.isCompactMode(ctx), "Write updates in-memory cache immediately");
        checkEq(initialBoolCalls, getBoolCalls.get(), "Read after write hits memory cache");
        ColgramNewsConfig.resetForTest();
    }

    private static final class OpenDummySocket extends Socket {
        private volatile boolean closed;

        @Override
        public boolean isConnected() {
            return !closed;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public boolean isInputShutdown() {
            return closed;
        }

        @Override
        public boolean isOutputShutdown() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
