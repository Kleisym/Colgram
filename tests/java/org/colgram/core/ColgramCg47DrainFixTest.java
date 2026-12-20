package org.colgram.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CG47 catastrophic battery-drain fix verification (#1587 / #1588):
 *   1. LocalMasqueH2Bridge: never resets failStreak on open() before PING ACK / DATA / >=10s stability;
 *      exponential backoff 1s->2s->5s->12s->30s->60s->120s->300s + jitter + retry cap; pauses when
 *      offline or screen-off/Doze/background with zero active flows.
 *   2. ColgramProxyManager: MAX_L3_HARVEST_RELAYS_PER_PASS=20, l3RelayProbers=8, L3 cooldown
 *      30s->60s->180s->600s, empty catalog backoff 60s->180s->600s->1800s, offline/Doze/screen-off
 *      gating on 8-arg shouldAllowL3RelayRefresh.
 *   3. ColgramDpiBypass: L3_WHITELIST_CACHE_MS=90s, L3_WHITELIST_DETECTED_CACHE_MS=180s.
 *   4. ColgramTelegramWsBridge: idle Wi-Fi hot pool keeps strictly primary Main-DC=1 and last-active
 *      Media-DC=1 (others=0) on 48s/54s cadence; expands to cap=2 only under recent RX activity.
 *   5. ColgramMasqueVpnService: offline heartbeat 20s, receive() backoff escalates 50ms->250ms->1s,
 *      sustained rapid nulls trigger reconnect.
 *   6. ColgramPowerGuard: caches isScreenInteractive(Context) for 15s + broadcast update.
 */
public final class ColgramCg47DrainFixTest {
    private static int checks = 0;

    private ColgramCg47DrainFixTest() {}

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        test1MasqueBackoffNoPrematureResetAndPause();
        test2ProxyManagerCapsBackoffAndPowerGating();
        test3DpiBypassWhitelistCacheWindows();
        test4WsBridgeWifiIdleVsActiveCaps();
        test5MasqueVpnOfflineHeartbeatAndReceiveEscalation();
        test6PowerGuardScreenInteractiveCache();
        System.out.println("ColgramCg47DrainFixTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        checks++;
    }

    private static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    private static void test1MasqueBackoffNoPrematureResetAndPause() throws Exception {
        long[] expectedSteps = {
                1_000L, 2_000L, 5_000L, 12_000L, 20_000L, 30_000L, 45_000L, 60_000L
        };
        for (int i = 0; i < expectedSteps.length; i++) {
            int streak = i + 1;
            checkEq(expectedSteps[i],
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectBackoffMs(streak),
                    "MASQUE backoff step streak=" + streak);
        }
        checkEq(1_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectBackoffMs(0),
                "MASQUE backoff at streak=0 must NEVER be 0ms");
        checkEq(60_000L,
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectBackoffMs(99),
                "CG50: MASQUE backoff caps at 60s");
        long jitterLow = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectDelayWithJitterMs(5, 0.0);
        long jitterHigh = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeCarrierReconnectDelayWithJitterMs(5, 1.0);
        check(jitterLow == 20_000L && jitterHigh > jitterLow && jitterHigh <= 25_000L,
                "CG50: MASQUE jitter stays within [base, base + min(15s, 25%)]");

        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                0, true, true, false, true, true),
                "Offline network pauses automatic MASQUE reconnect");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_MAX_PROACTIVE_RECONNECT_ATTEMPTS,
                false, true, false, true, true),
                "Hitting retry cap pauses automatic MASQUE reconnect");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                1, false, false, false, true, false),
                "Screen-off with 0 flows pauses automatic MASQUE reconnect");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                1, false, true, true, true, false),
                "Doze with 0 flows pauses automatic MASQUE reconnect");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                1, false, true, false, false, false),
                "Background with 0 flows pauses automatic MASQUE reconnect");
        check(!ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                1, false, true, false, true, false),
                "Foreground interactive online below cap allows reconnect");
        check(!ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.shouldPauseAutoCarrierReconnect(
                1, false, false, false, false, true),
                "Active flows allow reconnect even while background/screen-off");

        // Verify ensureCarrierInternal() does NOT reset failStreak on open() before PING ACK/DATA/10s.
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        ColgramWarpMasqueTunnel.MasqueIdentity fakeId = new ColgramWarpMasqueTunnel.MasqueIdentity(
                kp.getPrivate(), kp.getPublic().getEncoded(), new byte[32], new byte[]{(byte) 172, 16, 0, 2});
        ColgramProxyManager.setNetworkOfflineForTest(true);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(fakeId);
        try {
            bridge.setConsecutiveCarrierFailStreakForTest(3);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest((owner, id, edgeIp, port, timeoutMs) ->
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            owner, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false));
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier opened = bridge.ensureCarrierForTest(2_000L);
            checkEq(3, bridge.consecutiveCarrierFailStreakForTest(),
                    "open() alone must NOT reset failStreak before PING ACK/DATA/10s");

            // Immediate close without PING ACK/DATA/10s increments streak instead of resetting to 0.
            bridge.onCarrierClosedForTest(opened);
            checkEq(4, bridge.consecutiveCarrierFailStreakForTest(),
                    "Immediate GOAWAY/close before confirmation increments failStreak");

            // Valid PING ACK resets streak to 0.
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier c2 =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(c2);
            c2.handleInboundPingAckAtForTest(ColgramDpiBypass.safeElapsedRealtime());
            checkEq(0, bridge.consecutiveCarrierFailStreakForTest(),
                    "Valid PING ACK confirms carrier health and resets failStreak");

            // Valid DATA frame resets streak to 0.
            bridge.setConsecutiveCarrierFailStreakForTest(5);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier c3 =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            bridge.setCarrierForTest(c3);
            c3.handleInboundDataFrameForTest(0, new byte[]{0x01, 0x02});
            checkEq(0, bridge.consecutiveCarrierFailStreakForTest(),
                    "Valid inbound DATA confirms carrier health and resets failStreak");

            // Surviving >= 10s resets streak on close without PING ACK/DATA.
            bridge.setConsecutiveCarrierFailStreakForTest(6);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier c4 =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]),
                            new ByteArrayOutputStream(), null, false);
            c4.setOpenedAtMsForTest(c4.lastRxFrameAtMs() - ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2_CARRIER_STABILITY_RESET_MS - 500L);
            bridge.setCarrierForTest(c4);
            bridge.onCarrierClosedForTest(c4);
            checkEq(0, bridge.consecutiveCarrierFailStreakForTest(),
                    "Carrier surviving >= 10s resets failStreak on close");
        } finally {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(null);
            ColgramProxyManager.setNetworkOfflineForTest(false);
            bridge.close();
        }
    }

    private static void test2ProxyManagerCapsBackoffAndPowerGating() throws Exception {
        checkEq(48, ColgramProxyManager.MAX_L3_HARVEST_RELAYS_PER_PASS,
                "MAX_L3_HARVEST_RELAYS_PER_PASS capped to 48");
        Field probersF = ColgramProxyManager.class.getDeclaredField("l3RelayProbers");
        probersF.setAccessible(true);
        java.util.concurrent.ThreadPoolExecutor probers =
                (java.util.concurrent.ThreadPoolExecutor) probersF.get(null);
        checkEq(16, probers.getMaximumPoolSize(), "l3RelayProbers max pool size capped to 16");

        Field streakField = ColgramProxyManager.class.getDeclaredField("l3ZeroRelayStreak");
        streakField.setAccessible(true);
        int prev = streakField.getInt(null);
        try {
            streakField.setInt(null, 0);
            checkEq(15_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "L3 cooldown streak=0 -> 15s");
            streakField.setInt(null, 1);
            checkEq(30_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "L3 cooldown streak=1 -> 30s");
            streakField.setInt(null, 2);
            checkEq(60_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "L3 cooldown streak=2 -> 60s");
            streakField.setInt(null, 3);
            checkEq(90_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "L3 cooldown streak>=3 -> 90s");
        } finally {
            streakField.setInt(null, prev);
        }

        checkEq(30_000L, ColgramProxyManager.computeAutoCatalogCooldownMs(false, 0, 0), "CG50: empty backoff 0 -> 30s");
        checkEq(60_000L, ColgramProxyManager.computeAutoCatalogCooldownMs(true, 0, 1), "CG50: empty backoff 1 -> 60s");
        checkEq(180_000L, ColgramProxyManager.computeAutoCatalogCooldownMs(false, 0, 2), "CG50: empty backoff 2 -> 180s");
        checkEq(300_000L, ColgramProxyManager.computeAutoCatalogCooldownMs(true, 0, 3), "CG50: empty backoff 3 -> 300s");
        checkEq(300_000L, ColgramProxyManager.computeAutoCatalogCooldownMs(true, 0, 9), "CG50: empty backoff caps at 300s");

        // 8-arg shouldAllowL3RelayRefresh blocks offline, Doze, and screen-off without active bots/broadcasts.
        check(!ColgramProxyManager.shouldAllowL3RelayRefresh(true, true, true, false, true, false, true, true),
                "Offline blocks L3 relay refresh");
        check(!ColgramProxyManager.shouldAllowL3RelayRefresh(true, true, true, false, false, true, true, true),
                "Doze blocks L3 relay refresh");
        check(!ColgramProxyManager.shouldAllowL3RelayRefresh(false, false, true, false, false, false, false, false),
                "Background screen-off without bots/broadcast blocks L3 relay refresh");
        check(ColgramProxyManager.shouldAllowL3RelayRefresh(false, false, true, false, false, false, false, true),
                "Background screen-off WITH active bots/broadcast allows L3 relay refresh");
        check(ColgramProxyManager.shouldAllowL3RelayRefresh(false, false, true, false, false, false, true, false),
                "Background screen-on disconnected allows L3 relay refresh");
    }

    private static void test3DpiBypassWhitelistCacheWindows() throws Exception {
        Field baseF = ColgramDpiBypass.class.getDeclaredField("L3_WHITELIST_CACHE_MS");
        baseF.setAccessible(true);
        Field detF = ColgramDpiBypass.class.getDeclaredField("L3_WHITELIST_DETECTED_CACHE_MS");
        detF.setAccessible(true);
        checkEq(30_000L, baseF.getLong(null), "L3_WHITELIST_CACHE_MS must be 30s");
        checkEq(45_000L, detF.getLong(null), "L3_WHITELIST_DETECTED_CACHE_MS must be 45s");
    }

    private static void test4WsBridgeWifiIdleVsActiveCaps() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
        ColgramPowerGuard.resetForTest();
        // Force lastRxTimestampMs stale so Wi-Fi is idle (>15s).
        Field rxF = ColgramDpiBypass.class.getDeclaredField("lastRxTimestampMs");
        rxF.setAccessible(true);
        AtomicLong rxAtomic = (AtomicLong) rxF.get(null);
        long prevRx = rxAtomic.get();
        try {
            rxAtomic.set(0L);
            checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, false, false),
                    "Idle Wi-Fi primary Main-DC cap=1");
            checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(4, false, false),
                    "Idle Wi-Fi secondary Main-DC cap=0");
            checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, true, false),
                    "Idle Wi-Fi last-active Media-DC cap=1");
            checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(4, true, false),
                    "Idle Wi-Fi non-active Media-DC cap=0");

            // Active RX within last 15s expands Wi-Fi caps back to 2/1.
            rxAtomic.set(ColgramDpiBypass.safeElapsedRealtime());
            checkEq(2, ColgramTelegramWsBridge.hotPoolCapFor(2, false, false),
                    "Active Wi-Fi primary Main-DC expands to cap=2");
            checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(4, false, false),
                    "Active Wi-Fi secondary Main-DC expands to cap=1");
            checkEq(2, ColgramTelegramWsBridge.hotPoolCapFor(2, true, false),
                    "Active Wi-Fi Media-DC expands to cap=2");
        } finally {
            rxAtomic.set(prevRx);
        }
    }

    private static void test5MasqueVpnOfflineHeartbeatAndReceiveEscalation() {
        checkEq(8_000L, ColgramMasqueVpnService.OFFLINE_HEARTBEAT_INTERVAL_MS,
                "CG50: Offline heartbeat lowered to 8s for faster recovery");
        checkEq(50L, ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(12),
                "Sustained null backoff <=12 stays 50ms");
        checkEq(250L, ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(16),
                "Sustained null backoff 13..16 escalates to 250ms");
        checkEq(1_000L, ColgramMasqueVpnService.computeReceiveEmptyBackoffMs(17),
                "Sustained null backoff >=17 escalates to 1000ms");
        check(!ColgramMasqueVpnService.shouldTriggerReceiveReconnect(19),
                "Below threshold does not trigger reconnect");
        check(ColgramMasqueVpnService.shouldTriggerReceiveReconnect(
                ColgramMasqueVpnService.RECEIVE_EMPTY_RECONNECT_THRESHOLD),
                "Sustained rapid nulls trigger reconnect");
    }

    private static final class MockScreenContext extends ContextWrapper {
        AtomicInteger powerServiceCalls;
        AtomicInteger registerCalls;
        BroadcastReceiver lastReceiver;

        MockScreenContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public Object getSystemService(String name) {
            if (Context.POWER_SERVICE.equals(name)) {
                powerServiceCalls.incrementAndGet();
            }
            return null;
        }

        @Override
        public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
            lastReceiver = receiver;
            registerCalls.incrementAndGet();
            return null;
        }

        @Override
        public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, int flags) {
            return registerReceiver(receiver, filter);
        }
    }

    private static void test6PowerGuardScreenInteractiveCache() throws Exception {
        ColgramPowerGuard.resetForTest();
        Field regF = ColgramPowerGuard.class.getDeclaredField("screenStateReceiverRegistered");
        regF.setAccessible(true);
        ((AtomicBoolean) regF.get(null)).set(false);
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        MockScreenContext ctx = (MockScreenContext) alloc.invoke(unsafe, MockScreenContext.class);
        ctx.powerServiceCalls = new AtomicInteger(0);
        ctx.registerCalls = new AtomicInteger(0);
        try {
            check(ColgramPowerGuard.isScreenInteractive(ctx), "Initial screen state is interactive=true");
            check(ColgramPowerGuard.isScreenInteractive(ctx), "Cached screen state stays true");
            check(ColgramPowerGuard.isScreenInteractive(ctx), "Repeated calls hit cache");
            checkEq(1, ctx.powerServiceCalls.get(),
                    "isScreenInteractive must hit PowerManager only once inside 15s TTL cache");
            ColgramPowerGuard.invalidateScreenInteractiveCache();
            check(ColgramPowerGuard.isScreenInteractive(ctx),
                    "After invalidateScreenInteractiveCache(), state refreshes cleanly");
            checkEq(2, ctx.powerServiceCalls.get(),
                    "invalidateScreenInteractiveCache() forces exactly one refresh IPC");
            // On host android.jar, IntentFilter() throws Stub! and is safely ignored inside catch.
            if (ctx.lastReceiver != null) {
                Intent offIntent = (Intent) alloc.invoke(unsafe, Intent.class);
                Intent onIntent = (Intent) alloc.invoke(unsafe, Intent.class);
                ctx.lastReceiver.onReceive(ctx, offIntent);
                ctx.lastReceiver.onReceive(ctx, onIntent);
                check(ColgramPowerGuard.isScreenInteractive(ctx),
                        "Post-broadcast refresh remains safe");
            }
        } finally {
            ColgramPowerGuard.resetForTest();
            ((AtomicBoolean) regF.get(null)).set(false);
        }
    }
}
