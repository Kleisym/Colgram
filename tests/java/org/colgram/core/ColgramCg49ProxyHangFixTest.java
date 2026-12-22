package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CG49 regression tests for infinite "Подключение к прокси..." fixes (#1650 / #1653):
 *   1. P0: LocalMasqueH2Bridge open & unwedged carrier with failStreak == 4 is NOT recycled
 *      by maybeStartAutoWarpMasqueH2LocalBridge(), remains usable via activeWarpMasqueLocalRelay(),
 *      enqueues an immediate async H2 PING on install without blindly zeroing failStreak,
 *      rate-limits unhealthy recycles to >= 10s, and escapes failStreak >= 12 pause cleanly.
 *   2. P1: ColgramTelegramWsBridge.performPeriodicUptimeHygieneAt() uses poolNowMs() for all
 *      socket pools (including MASQUE_DIRECT_POOL) and wallNowMs for deprioritized/cooldown maps.
 *   3. P1: Responsive strict-L3 recovery constants (cache 30s/45s, harvest 48, probers 16,
 *      cooldown 15s->30s->60s->90s).
 *   4. P2: Dial pool sizes (24/36/6), Main-DC keepalive idle cap <= 45s in ECO/Doze while
 *      preserving secondary DC 90s/120s, and lastAppliedLocalDpiPort = -1 resets on every
 *      currentActiveProxy = null assignment.
 */
public final class ColgramCg49ProxyHangFixTest {
    private static int checks = 0;

    private ColgramCg49ProxyHangFixTest() {}

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        test1P0OpenUnwedgedCarrierNotRecycledAndUsable();
        test2P0EnsureCarrierEnqueuesPingOnHighFailStreak();
        test3P0UnhealthyRecycleCooldownAndStreak12Escape();
        test4P1HygieneMixedClockDomainsPreserveFreshPools();
        test5P1ResponsiveL3RecoveryConstantsAndCooldown();
        test6P2DialPoolsMainDcKeepaliveAndLocalDpiPortResets();
        System.out.println("ColgramCg49ProxyHangFixTest: ALL " + checks + " CHECKS PASSED");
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

    private static ColgramWarpMasqueTunnel.MasqueIdentity makeIdentity() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        return new ColgramWarpMasqueTunnel.MasqueIdentity(
                kp.getPrivate(), kp.getPublic().getEncoded(), new byte[32],
                new byte[]{(byte) 172, 16, 0, 2});
    }

    private static void test1P0OpenUnwedgedCarrierNotRecycledAndUsable() throws Exception {
        AtomicInteger recycleCalls = new AtomicInteger(0);
        boolean prevAutoProxy = ColgramConfig.isAutoProxyEnabled();
        boolean prevWarp = ColgramConfig.isWarpEnabled();
        Field lostF = ColgramProxyManager.class.getDeclaredField("defaultNetworkLost");
        lostF.setAccessible(true);
        boolean prevLost = lostF.getBoolean(null);
        Field appCtxF = ColgramProxyManager.class.getDeclaredField("appContext");
        appCtxF.setAccessible(true);
        Object prevCtx = appCtxF.get(null);

        try (ServerSocket dummySs = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
            try {
                OpenDummySocket rawSock = new OpenDummySocket();
                ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier carrier =
                        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                                bridge, rawSock,
                                new ByteArrayInputStream(new byte[0]),
                                new ByteArrayOutputStream(),
                                pkt -> {},
                                false);
                bridge.setBoundForTest(dummySs);
                bridge.setCarrierForTest(carrier);
                bridge.setConsecutiveCarrierFailStreakForTest(4);

                long now = System.nanoTime() / 1_000_000L;
                check(!bridge.isHealthyAt(now),
                        "isHealthyAt() contract must stay false while failStreak == 4");
                check(bridge.isOpenAndUnwedgedAt(now),
                        "isOpenAndUnwedgedAt() must be true for open, unwedged carrier even when failStreak == 4");

                ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
                ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
                ColgramWarpMasqueTunnel.setActiveLocalBridgeForTest(bridge);
                ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
                ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(r -> recycleCalls.incrementAndGet());

                ColgramDpiBypass.setStrictL3WhitelistForTest(true);
                ColgramConfig.setAutoProxyEnabled(true);
                ColgramConfig.setWarpEnabled(false);
                lostF.setBoolean(null, false);
                appCtxF.set(null, null);

                check(ColgramWarpMasqueTunnel.isLocalSocksBridgeOpenAndUnwedged(),
                        "Static isLocalSocksBridgeOpenAndUnwedged() must be true");
                check(ColgramProxyManager.maybeStartAutoWarpMasqueH2LocalBridge(null),
                        "maybeStartAutoWarpMasqueH2LocalBridge() keeps active bridge");
                checkEq(0, recycleCalls.get(),
                        "Freshly opened unwedged carrier with failStreak == 4 must NOT be recycled");
                check(bridge.interactiveCarrierForTest() == carrier && carrier.isOpen(),
                        "Interactive carrier must remain open and untouched");

                ColgramProxyChain.Relay relay = ColgramProxyManager.activeWarpMasqueLocalRelayForTest();
                check(relay != null && "127.0.0.1".equals(relay.host) && relay.port == dummySs.getLocalPort(),
                        "activeWarpMasqueLocalRelay() must allow open, unwedged carrier when failStreak == 4");

                // Wedging the carrier must flip isOpenAndUnwedgedAt() to false and block relay use.
                Field wField = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.class
                        .getDeclaredField("writeInFlightSinceMs");
                wField.setAccessible(true);
                wField.setLong(carrier, now - 9_000L);
                check(!bridge.isOpenAndUnwedgedAt(now),
                        "Wedged carrier (>8s write stall) must report isOpenAndUnwedgedAt() == false");
                check(ColgramProxyManager.activeWarpMasqueLocalRelayForTest() == null,
                        "Wedged carrier must NOT be returned by activeWarpMasqueLocalRelay()");
                check(ColgramProxyManager.maybeStartAutoWarpMasqueH2LocalBridge(null),
                        "maybeStartAutoWarpMasqueH2LocalBridge() handles wedged bridge");
                checkEq(1, recycleCalls.get(),
                        "Wedged carrier MUST trigger a rate-limited unhealthy recycle");
            } finally {
                ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(null);
                ColgramWarpMasqueTunnel.setActiveLocalBridgeForTest(null);
                ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
                ColgramDpiBypass.setStrictL3WhitelistForTest(false);
                ColgramConfig.setAutoProxyEnabled(prevAutoProxy);
                ColgramConfig.setWarpEnabled(prevWarp);
                lostF.setBoolean(null, prevLost);
                appCtxF.set(null, prevCtx);
                bridge.setCarrierForTest(null);
                bridge.close();
            }
        }
    }

    private static void test2P0EnsureCarrierEnqueuesPingOnHighFailStreak() throws Exception {
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
        try {
            bridge.setConsecutiveCarrierFailStreakForTest(4);
            AtomicLong openedCount = new AtomicLong(0);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(
                    (owner, id, edgeIp, port, timeoutMs) -> {
                        if (openedCount.compareAndSet(0, 1)) {
                            return ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                                    owner, new OpenDummySocket(),
                                    new ByteArrayInputStream(new byte[0]),
                                    new ByteArrayOutputStream(),
                                    pkt -> {},
                                    false);
                        }
                        throw new java.io.IOException("secondary racer skipped");
                    });
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier installed =
                    bridge.ensureCarrierForTest(3_000L);
            check(installed != null && installed.isOpen(), "ensureCarrier installed carrier");
            checkEq(4, bridge.consecutiveCarrierFailStreakForTest(),
                    "ensureCarrier must NOT blindly zero failStreak before PING ACK / DATA / 10s stability");
            check(installed.pingSentAtMs() > 0L && installed.queuedTxCount() >= 1,
                    "ensureCarrier with failStreak >= 4 must immediately enqueue an async liveness PING");
        } finally {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(null);
            bridge.close();
        }
    }

    private static void test3P0UnhealthyRecycleCooldownAndStreak12Escape() throws Exception {
        ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
        try {
            check(ColgramWarpMasqueTunnel.tryAcquireUnhealthyRecycleWindow(1_000L),
                    "First unhealthy recycle window must be acquired");
            check(!ColgramWarpMasqueTunnel.tryAcquireUnhealthyRecycleWindow(5_000L),
                    "Second unhealthy recycle inside 10s cooldown must be suppressed");
            check(!ColgramWarpMasqueTunnel.tryAcquireUnhealthyRecycleWindow(10_999L),
                    "Recycle at +9.999s must still be suppressed");
            check(ColgramWarpMasqueTunnel.tryAcquireUnhealthyRecycleWindow(11_000L),
                    "Recycle at +10.000s cooldown boundary must be allowed");
            check(!ColgramWarpMasqueTunnel.shouldRecycleUnhealthyLocalBridge(true, false, true),
                    "Unhealthy-only bridge with open & unwedged carrier must NOT recycle");
            check(ColgramWarpMasqueTunnel.shouldRecycleUnhealthyLocalBridge(true, false, false),
                    "Unhealthy bridge with dead/wedged/null carrier MUST recycle");
        } finally {
            ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
        }

        try (ServerSocket dummySs = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(makeIdentity());
            try {
                bridge.setBoundForTest(dummySs);
                bridge.setConsecutiveCarrierFailStreakForTest(12);
                ColgramWarpMasqueTunnel.setActiveLocalBridgeForTest(bridge);
                ColgramProxyManager.setNetworkOfflineForTest(true);
                check(ColgramWarpMasqueTunnel.isLocalBridgeReconnectPaused(),
                        "failStreak == 12 must report reconnect paused");
                ColgramWarpMasqueTunnel.resetLocalBridgeFailStreak("cooldown-escape");
                checkEq(0, bridge.consecutiveCarrierFailStreakForTest(),
                        "Recovery reset must clear failStreak from 12 to 0");
                check(!ColgramWarpMasqueTunnel.isLocalBridgeReconnectPaused(),
                        "Bridge must no longer report reconnect paused after reset");
            } finally {
                ColgramProxyManager.setNetworkOfflineForTest(false);
                ColgramWarpMasqueTunnel.setActiveLocalBridgeForTest(null);
                bridge.close();
            }
        }
    }

    private static void test4P1HygieneMixedClockDomainsPreserveFreshPools() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
        ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> true);
        int masquePort = 44987;
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(masquePort);
        try {
            long poolNow = 500_000L; // Simulated Android SystemClock.elapsedRealtime()
            long wallNow = 1_797_000_000_000L; // Simulated System.currentTimeMillis()

            ColgramTelegramWsBridge.WsSession prewarm = makeWsSession(2, 2, "kws2.web.telegram.org");
            ColgramTelegramWsBridge.WsSession hotMain = makeWsSession(2, 2, "kws2.web.telegram.org");
            ColgramTelegramWsBridge.WsSession hotMedia = makeWsSession(2, -2, "kws2-1.web.telegram.org");
            ColgramTelegramWsBridge.WsSession l3Hot = makeWsSession(2, 2, "kws2.web.telegram.org");
            OpenDummySocket masqueDirectSock = new OpenDummySocket();

            check(ColgramTelegramWsBridge.offerPrewarmedAtForTest(prewarm, poolNow, poolNow, false),
                    "offer prewarm at poolNow");
            check(ColgramTelegramWsBridge.offerHotMainAtForTest(hotMain, poolNow, poolNow),
                    "offer hotMain at poolNow");
            check(ColgramTelegramWsBridge.offerHotMediaAtForTest(hotMedia, poolNow, poolNow),
                    "offer hotMedia at poolNow");
            check(ColgramTelegramWsBridge.offerL3HotForTest(2, masquePort, l3Hot, poolNow),
                    "offer l3Hot at poolNow");
            check(ColgramTelegramWsBridge.offerMasqueDirectForTest(
                    "149.154.167.51", 443, masquePort, masqueDirectSock, poolNow),
                    "offer masqueDirect at poolNow");

            ColgramTelegramWsBridge.setDeprioritizedForTest("expired-ep|kws2.web.telegram.org", wallNow - 1_000L);
            ColgramTelegramWsBridge.setDeprioritizedForTest("active-ep|kws2.web.telegram.org", wallNow + 30_000L);
            ColgramTelegramWsBridge.setDc135DeadStreakForTest(1, false, 3, wallNow - 1_000L);

            int cleaned = ColgramTelegramWsBridge.performPeriodicUptimeHygieneAt(poolNow + 5_000L, wallNow);
            check(cleaned >= 2, "Hygiene must scrub expired wall-clock penalty & dead streak, cleaned=" + cleaned);
            checkEq(1, ColgramTelegramWsBridge.prewarmedPoolSizeForTest(2, false),
                    "Fresh PREWARMED_POOL entry must survive divergent wallNow");
            checkEq(1, ColgramTelegramWsBridge.hotMainPoolSizeForTest(2),
                    "Fresh HOT_MAIN_POOL entry must survive divergent wallNow");
            checkEq(1, ColgramTelegramWsBridge.hotMediaPoolSizeForTest(2),
                    "Fresh HOT_MEDIA_POOL entry must survive divergent wallNow");
            checkEq(1, ColgramTelegramWsBridge.l3HotPoolSizeForTest(),
                    "Fresh L3_HOT_POOL entry must survive divergent wallNow");
            checkEq(0, ColgramTelegramWsBridge.masqueDirectPoolSizeForTest(),
                    "MASQUE_DIRECT_POOL stays disabled (TTL=0ms) and evicted on hygiene tick");
            check(!prewarm.isClosed() && !hotMain.isClosed() && !hotMedia.isClosed()
                            && !l3Hot.isClosed(),
                    "No fresh pooled socket may be closed by hygiene tick");
            checkEq(1, ColgramTelegramWsBridge.deprioritizedCountForTest(),
                    "Only expired deprioritizedUntil entry must be removed; active one must remain");
            checkEq(0, ColgramTelegramWsBridge.dc135DeadStreakForTest(1, false),
                    "Expired dc135DeadStreak must reset to 0");

            // Advancing poolNow past TTL must still evict every stale pooled socket cleanly.
            ColgramTelegramWsBridge.performPeriodicUptimeHygieneAt(poolNow + 120_000L, wallNow);
            checkEq(0, ColgramTelegramWsBridge.prewarmedPoolSizeForTest(2, false),
                    "Stale PREWARMED_POOL entry must evict once poolNow advances past TTL");
            checkEq(0, ColgramTelegramWsBridge.hotMainPoolSizeForTest(2),
                    "Stale HOT_MAIN_POOL entry must evict once poolNow advances past TTL");
            checkEq(0, ColgramTelegramWsBridge.hotMediaPoolSizeForTest(2),
                    "Stale HOT_MEDIA_POOL entry must evict once poolNow advances past TTL");
            checkEq(0, ColgramTelegramWsBridge.l3HotPoolSizeForTest(),
                    "Stale L3_HOT_POOL entry must evict once poolNow advances past TTL");
            // Also verify offerMasqueDirectForTest stays evicted at poolNow == createdAtMs when TTL=0ms.
            check(masqueDirectSock.isClosed(), "Disabled MASQUE_DIRECT_POOL socket must be closed on eviction");
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramTelegramWsBridge.drainPrewarmedPool();
            ColgramTelegramWsBridge.drainL3HotPool();
            ColgramTelegramWsBridge.drainMasqueDirectPool();
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
            ColgramTelegramWsBridge.resetNetworkState(false);
        }
    }

    private static ColgramTelegramWsBridge.WsSession makeWsSession(int dcId, int rawDcId, String sni) {
        return new ColgramTelegramWsBridge.WsSession(
                dcId, rawDcId, "149.154.167.220", sni,
                new OpenDummySocket(), new OpenDummySocket(),
                new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
    }

    private static void test5P1ResponsiveL3RecoveryConstantsAndCooldown() throws Exception {
        Field baseF = ColgramDpiBypass.class.getDeclaredField("L3_WHITELIST_CACHE_MS");
        baseF.setAccessible(true);
        Field detF = ColgramDpiBypass.class.getDeclaredField("L3_WHITELIST_DETECTED_CACHE_MS");
        detF.setAccessible(true);
        checkEq(30_000L, baseF.getLong(null), "L3_WHITELIST_CACHE_MS must be 30s");
        checkEq(45_000L, detF.getLong(null), "L3_WHITELIST_DETECTED_CACHE_MS must be 45s");

        checkEq(48, ColgramProxyManager.MAX_L3_HARVEST_RELAYS_PER_PASS,
                "MAX_L3_HARVEST_RELAYS_PER_PASS must be 48");
        Field probersF = ColgramProxyManager.class.getDeclaredField("l3RelayProbers");
        probersF.setAccessible(true);
        ThreadPoolExecutor probers = (ThreadPoolExecutor) probersF.get(null);
        checkEq(16, probers.getMaximumPoolSize(), "l3RelayProbers must be 16");

        Field streakF = ColgramProxyManager.class.getDeclaredField("l3ZeroRelayStreak");
        streakF.setAccessible(true);
        int prev = streakF.getInt(null);
        try {
            streakF.setInt(null, 0);
            checkEq(15_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "streak=0 -> 15s");
            streakF.setInt(null, 1);
            checkEq(30_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "streak=1 -> 30s");
            streakF.setInt(null, 2);
            checkEq(60_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "streak=2 -> 60s");
            streakF.setInt(null, 3);
            checkEq(90_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "streak=3 -> 90s cap");
            streakF.setInt(null, 12);
            checkEq(90_000L, ColgramProxyManager.l3RelayRefreshCooldownMs(), "streak=12 -> 90s cap");
        } finally {
            streakF.setInt(null, prev);
        }
    }

    private static void test6P2DialPoolsMainDcKeepaliveAndLocalDpiPortResets() throws Exception {
        checkEq(24, ColgramTelegramWsBridge.racePoolMaxThreadsForTest(), "RACE_POOL must be 24");
        checkEq(36, ColgramTelegramWsBridge.tcpRacePoolMaxThreadsForTest(), "TCP_RACE_POOL must be 36");
        checkEq(6, ColgramTelegramWsBridge.prewarmMediaPoolMaxThreadsForTest(), "PREWARM_MEDIA_POOL must be 6");

        checkEq(180, ColgramDpiBypass.ECO_KEEPALIVE_IDLE_SEC, "Secondary DC ECO keepalive is 180s");
        checkEq(300, ColgramDpiBypass.DOZE_KEEPALIVE_IDLE_SEC, "Secondary DC Doze keepalive is 300s");
        checkEq(180, ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO, false)[0],
                "Secondary DC keeps 180s ECO keepalive");
        checkEq(300, ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE, false)[0],
                "Secondary DC keeps 300s Doze keepalive");
        check(ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO, true)[0] <= 180,
                "CG64.4: Main-DC ECO keepalive idle must be <= 180s");
        check(ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE, true)[0] == 300,
                "CG64.4: Main-DC Doze keepalive idle stretched to 300s");
        checkEq(24, ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE, true)[0],
                "Main-DC ACTIVE keepalive stays 24s");

        // Verify every `currentActiveProxy = null;` site in ColgramProxyManager resets lastAppliedLocalDpiPort = -1;
        Path pmPath = Paths.get("colgram-core", "src", "main", "java", "org", "colgram", "core",
                "ColgramProxyManager.java");
        String src = new String(Files.readAllBytes(pmPath), StandardCharsets.UTF_8);
        String[] lines = src.split("\n", -1);
        int nullAssigns = 0;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if ("currentActiveProxy = null;".equals(trimmed)) {
                nullAssigns++;
                String next = (i + 1 < lines.length) ? lines[i + 1].trim() : "";
                check("lastAppliedLocalDpiPort = -1;".equals(next),
                        "Line " + (i + 1) + " assigning currentActiveProxy = null must reset lastAppliedLocalDpiPort = -1");
            }
        }
        check(nullAssigns >= 6, "Expected >= 6 currentActiveProxy = null sites, found " + nullAssigns);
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
        public java.io.InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
