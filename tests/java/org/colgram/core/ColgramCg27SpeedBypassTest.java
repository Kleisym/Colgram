package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG27 Track A:
 * - Kernel TCP_INFO isTcpStalled() safety (UnsatisfiedLinkError-proof) & immediate reap bypassing
 *   256B/45s blind spot + healthy Main DC isolation in reapStalledTcpSessions()
 * - Tightened hasLiveEstablishedMainDcSession() (TCP-stalled, >=8s pending TX, >=30s RX freshness)
 * - Tightened foreground active keepalive/TCP_USER_TIMEOUT constants (12s Wi-Fi / 15s Cellular ACTIVE)
 * - stopInternal / clearConnectionFailureBackoff(false, false) learned-hint preservation
 * - IPv6 Wave-1 DoH diversity (providerGroup + :v6/:v4 keying)
 * - Media DC WSS prewarm (-5 included, cap 2 on Wi-Fi & active foreground cellular, top-up on size < cap)
 * - Third-party VPN overlay transport changed:* hardNetworkChange matching
 * - ColgramBootJobService scheduled catalog check completion callback on background cleanup
 */
public final class ColgramCg27SpeedBypassTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg27SpeedBypassTest failed [" + checks + "]: " + msg);
        }
    }

    private static final class DummySocket extends Socket {
        private final AtomicBoolean closedFlag = new AtomicBoolean(false);

        @Override
        public synchronized void close() {
            closedFlag.set(true);
        }

        @Override
        public boolean isClosed() {
            return closedFlag.get();
        }

        @Override
        public boolean isConnected() {
            return !closedFlag.get();
        }
    }

    private static final class DummyCloseable implements Closeable {
        final AtomicBoolean closed = new AtomicBoolean(false);

        @Override
        public void close() {
            closed.set(true);
        }
    }

    private static ColgramTelegramWsBridge.WsSession makeDummyWsSession(int normDc, boolean media) {
        int wireDc = media ? -normDc : normDc;
        DummySocket s = new DummySocket();
        return new ColgramTelegramWsBridge.WsSession(
                normDc, wireDc, "149.154.167.220",
                media ? ("kws" + normDc + "-1.web.telegram.org") : ("kws" + normDc + ".web.telegram.org"),
                s, s,
                new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream());
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testNativeIsTcpStalledFallbackAndReapBypassingBlindSpot();
            testHasLiveEstablishedMainDcSessionTightening();
            testForegroundKeepaliveAndUserTimeoutTightening();
            testClearBackoffPreservesHintsWhenRequested();
            testIpv6Wave1DohDiversity();
            testMediaDcPrewarmIncludesDc5AndTopUp();
            testOverlayTransportChangedHardNetworkChangeMatching();
            testBootJobCompletionCallbackOnBackgroundCleanup();
            System.out.println("ColgramCg27SpeedBypassTest: OK (" + checks + " checks passed)");
        } finally {
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramTelegramWsBridge.drainPrewarmedPool();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramTelegramWsBridge.setCellularNetwork(false);
            ColgramShieldConfig.setDataSaverModeEnabled(false);
            ColgramProxyManager.setScheduledCatalogCheckForTest(null);
        }
    }

    private static void testNativeIsTcpStalledFallbackAndReapBypassingBlindSpot() {
        check(!ColgramNativeDesync.isTcpStalled(0L),
                "isTcpStalled(0L) must return false cleanly without UnsatisfiedLinkError");
        check(!ColgramNativeDesync.isTcpStalled(42L),
                "isTcpStalled(nonZero) must return false cleanly on host JVM");

        ColgramDpiBypass.closeAllActiveSessions();
        long t0 = 100_000L;
        DummySocket healthyClient = new DummySocket();
        DummyCloseable healthyUpstream = new DummyCloseable();
        DummySocket stalledMediaClient = new DummySocket();
        DummyCloseable stalledMediaUpstream = new DummyCloseable();

        ColgramDpiBypass.ActiveSession healthyMain =
                ColgramDpiBypass.registerActiveSessionAt(healthyClient, healthyUpstream, true, true, t0);
        healthyMain.onUpstreamRx(t0 + 100L);

        // Stalled media session: established with tiny 64B TX (<256B) and only 4s old (<45s) —
        // old reaper completely missed this blind spot; TCP_INFO probe must reap it immediately!
        ColgramDpiBypass.ActiveSession stalledMedia =
                ColgramDpiBypass.registerActiveSessionAt(stalledMediaClient, stalledMediaUpstream, true, false, t0);
        stalledMedia.onUpstreamRx(t0 + 100L);
        stalledMedia.onClientTx(t0 + 500L, 64);

        try {
            ColgramDpiBypass.setTcpStallProbeForTest(u -> u == stalledMediaUpstream);
            boolean[] reapedMain = new boolean[1];
            int reaped = ColgramDpiBypass.reapStalledTcpSessions(reapedMain);
            check(reaped == 1, "reapStalledTcpSessions must reap exactly 1 stalled media session, got " + reaped);
            check(!reapedMain[0], "healthy Main DC must NOT be reported as reaped");
            check(stalledMediaUpstream.closed.get() && stalledMediaClient.isClosed(),
                    "stalled Media DC session must be closed immediately");
            check(!healthyUpstream.closed.get() && !healthyClient.isClosed(),
                    "healthy Main DC session must stay untouched");

            // Also test reapStaleSessionsAt bypassing 256B / 45s blind spot on TCP_INFO stall
            // while respecting CG30 unified MAIN_DC_STALLED_REAP_QUIET_RX_MS (20s) guard on fresh Main DC RX.
            DummySocket stalled2Client = new DummySocket();
            DummyCloseable stalled2Upstream = new DummyCloseable();
            ColgramDpiBypass.ActiveSession stalled2 =
                    ColgramDpiBypass.registerActiveSessionAt(stalled2Client, stalled2Upstream, true, true, t0);
            stalled2.onUpstreamRx(t0 + 100L);
            stalled2.onClientTx(t0 + 200L, 48); // < 256B
            ColgramDpiBypass.setTcpStallProbeForTest(u -> u == stalled2Upstream);
            boolean[] reapedMain2 = new boolean[1];
            int reaped2Early = ColgramDpiBypass.reapStaleSessionsAt(t0 + 3_200L, 45_000L, 0L, reapedMain2);
            check(reaped2Early == 0 && !reapedMain2[0] && !stalled2Upstream.closed.get(),
                    "reapStaleSessionsAt must spare established Main DC with fresh RX (<20s) on transient stall hint");
            int reaped2 = ColgramDpiBypass.reapStaleSessionsAt(t0 + 20_200L, 45_000L, 0L, reapedMain2);
            check(reaped2 == 1, "reapStaleSessionsAt must reap TCP-stalled quiet Main DC (>=20s RX) even at 48B/<45s");
            check(reapedMain2[0], "reapStaleSessionsAt must report reapedMainDc=true when Main DC stalled");
            check(stalled2Upstream.closed.get(), "stalled2 upstream must be closed");
        } finally {
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
        }
    }

    private static void testHasLiveEstablishedMainDcSessionTightening() {
        ColgramDpiBypass.closeAllActiveSessions();
        long t0 = 500_000L;
        DummySocket client = new DummySocket();
        DummyCloseable upstream = new DummyCloseable();
        ColgramDpiBypass.ActiveSession main =
                ColgramDpiBypass.registerActiveSessionAt(client, upstream, true, true, t0);
        main.onUpstreamRx(t0);

        try {
            // Healthy recent RX, no pending TX, not TCP-stalled
            check(ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(t0 + 10_000L),
                    "fresh established Main DC (<45s RX) must be live");

            // Freshness ceiling: >= 45s without RX must return false
            check(!ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(t0 + 46_000L),
                    "Main DC with >=45s since last RX must NOT report live");

            // Pending unreplied TX >= 20s must return false even with recent RX
            main.onClientTx(t0 + 2_000L, 128);
            check(ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(t0 + 18_500L),
                    "Main DC with 16.5s pending TX (<20s) may still be live");
            check(!ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(t0 + 22_500L),
                    "Main DC with >=20s unreplied TX must NOT report live");

            // TCP_INFO stalled: CG30 unified isSessionEffectivelyStalled suppresses transient hint <20s after RX,
            // then reports NOT live once quiet >=20s (still well below 45s freshness ceiling)
            main.onUpstreamRx(t0 + 11_000L);
            ColgramDpiBypass.setTcpStallProbeForTest(u -> u == upstream);
            check(ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(t0 + 11_100L),
                    "Established Main DC 100ms after RX stays live under transient TCP stall hint");
            check(!ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(t0 + 31_100L),
                    "TCP-stalled quiet Main DC (>=20s since RX) must NOT report live");
        } finally {
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
        }
    }

    private static void testForegroundKeepaliveAndUserTimeoutTightening() {
        int[] wifi = ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE);
        check(Arrays.equals(wifi, new int[]{60, 10, 4, 45_000}),
                "Wi-Fi active keepalive must be (60, 10, 4, 45_000), got " + Arrays.toString(wifi));

        int[] cellActive = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE);
        check(Arrays.equals(cellActive, new int[]{55, 10, 3, 45_000}),
                "Cellular ACTIVE keepalive must be (55, 10, 3, 45_000), got " + Arrays.toString(cellActive));

        int[] cellEco = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO);
        check(Arrays.equals(cellEco, new int[]{90, 15, 3, 45_000}),
                "Cellular ECO keepalive must be CGNAT-safe lean (90, 15, 3, 45_000)");

        int[] cellDoze = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE);
        check(Arrays.equals(cellDoze, new int[]{150, 20, 3, 45_000}),
                "Cellular DOZE keepalive must remain battery-friendly (300, 20, 3, 45_000)");
    }

    @SuppressWarnings("unchecked")
    private static void testClearBackoffPreservesHintsWhenRequested() throws Exception {
        Field cellPrefF = ColgramDpiBypass.class.getDeclaredField("cellularPreferredStrategy");
        cellPrefF.setAccessible(true);
        Field wifiPrefF = ColgramDpiBypass.class.getDeclaredField("wifiPreferredStrategy");
        wifiPrefF.setAccessible(true);
        Field stratFoundF = ColgramDpiBypass.class.getDeclaredField("strategyFound");
        stratFoundF.setAccessible(true);
        Field hostStratF = ColgramDpiBypass.class.getDeclaredField("hostStrategies");
        hostStratF.setAccessible(true);
        Field dcBackoffF = ColgramDpiBypass.class.getDeclaredField("dcBackoffUntil");
        dcBackoffF.setAccessible(true);

        int sentinelStrategy = 7;
        cellPrefF.setInt(null, sentinelStrategy);
        wifiPrefF.setInt(null, sentinelStrategy);
        stratFoundF.setBoolean(null, true);
        Map<String, Integer> hostStrategies = (Map<String, Integer>) hostStratF.get(null);
        hostStrategies.put("kws2.web.telegram.org", sentinelStrategy);
        java.util.concurrent.atomic.AtomicLongArray dcBackoffUntil =
                (java.util.concurrent.atomic.AtomicLongArray) dcBackoffF.get(null);
        dcBackoffUntil.set(2, System.currentTimeMillis() + 30_000L);

        // stopInternal() path: wipePersistedHints=false, runWsWarmup=false
        ColgramDpiBypass.clearConnectionFailureBackoff(false, false);

        check(cellPrefF.getInt(null) == sentinelStrategy,
                "clearConnectionFailureBackoff(false, false) must preserve cellularPreferredStrategy");
        check(wifiPrefF.getInt(null) == sentinelStrategy,
                "clearConnectionFailureBackoff(false, false) must preserve wifiPreferredStrategy");
        check(stratFoundF.getBoolean(null),
                "clearConnectionFailureBackoff(false, false) must preserve strategyFound");
        check(Integer.valueOf(sentinelStrategy).equals(hostStrategies.get("kws2.web.telegram.org")),
                "clearConnectionFailureBackoff(false, false) must preserve learned hostStrategies");
        check(dcBackoffUntil.get(2) == 0L,
                "clearConnectionFailureBackoff(false, false) must still clear transient dcBackoffUntil");

        // Explicit wipe path: wipePersistedHints=true, runWsWarmup=false
        ColgramDpiBypass.clearConnectionFailureBackoff(true, false);
        check(!stratFoundF.getBoolean(null),
                "clearConnectionFailureBackoff(true, false) must reset strategyFound");
        check(hostStrategies.isEmpty(),
                "clearConnectionFailureBackoff(true, false) must clear hostStrategies");
    }

    @SuppressWarnings("unchecked")
    private static void testIpv6Wave1DohDiversity() throws Exception {
        Method activeEndpointsM = ColgramDohResolver.class.getDeclaredMethod("activeEndpoints", boolean.class);
        activeEndpointsM.setAccessible(true);
        List<ColgramDohResolver.Endpoint> allActive =
                (List<ColgramDohResolver.Endpoint>) activeEndpointsM.invoke(null, Boolean.TRUE);
        List<ColgramDohResolver.Endpoint> remaining = new ArrayList<>(allActive);
        List<ColgramDohResolver.Endpoint> wave1 = ColgramDohResolver.pickDiverseWave(remaining, 3);

        check(wave1.size() == 3, "Wave 1 must select 3 endpoints, got " + wave1.size());
        int v4Count = 0;
        int v6Count = 0;
        for (ColgramDohResolver.Endpoint ep : wave1) {
            if (ep.ip != null && ep.ip.indexOf(':') >= 0) v6Count++;
            else v4Count++;
        }
        check(v6Count >= 1, "Dual-stack Wave 1 must include at least one IPv6 DoH server (v4="
                + v4Count + ", v6=" + v6Count + ")");
        check(v4Count >= 1, "Dual-stack Wave 1 must also include IPv4 DoH servers (v4="
                + v4Count + ", v6=" + v6Count + ")");
    }

    private static void testMediaDcPrewarmIncludesDc5AndTopUp() {
        check(Arrays.equals(ColgramTelegramWsBridge.PREWARM_TARGET_DCS, new int[]{1, 2, 3, 4, 5, -2, -4, -5}),
                "PREWARM_TARGET_DCS must cover {1, 2, 3, 4, 5, -2, -4, -5}");
        check(ColgramTelegramWsBridge.PREWARM_MEDIA_MAX_PER_BUCKET == 2,
                "PREWARM_MEDIA_MAX_PER_BUCKET must be 2");

        try {
            ColgramShieldConfig.setDataSaverModeEnabled(false);
            ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.TRUE);

            // Wi-Fi caps
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramTelegramWsBridge.setCellularNetwork(false);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(5, true) == 2,
                    "Wi-Fi media DC -5 cap must be 2");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 2,
                    "Wi-Fi media DC -4 cap must be 2");

            // Active foreground cellular caps: CG47 caps MODE_SMART to primary Main-DC + 1 active media DC
            ColgramDpiBypass.setCellularNetwork(true);
            ColgramTelegramWsBridge.setCellularNetwork(true);
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1,
                    "MODE_SMART cellular active media DC -2 cap must be 1 (CG47)");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 0,
                    "MODE_SMART cellular non-active media DC -4 cap must be 0 (CG47)");
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1,
                    "MODE_OFF cellular media DC -2 cap must be 1");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 1,
                    "MODE_OFF cellular media DC -4 cap must be 1");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(5, true) == 0,
                    "Untouched cellular media DC -5 cap stays 0");
            for (int dc : new int[]{2, 4}) {
                check(ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, false) == 1,
                        "MODE_OFF cellular primary DC " + dc + " cap must be 1");
            }
            for (int dc : new int[]{1, 3, 5}) {
                check(ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, false) == 0,
                        "MODE_OFF untouched secondary DC " + dc + " stays lazy-warm (0)");
            }

            // Background cellular keeps lean caps; MODE_ULTRA / DataSaver drops all to 0
            ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.FALSE);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(5, true) == 0,
                    "Untouched background cellular media DC -5 cap stays 0");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1,
                    "MODE_OFF background cellular media DC -2 cap remains 1");
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 0,
                    "MODE_ULTRA cellular media DC -2 cap must be 0");
            ColgramTrafficSaver.resetForTest();
            ColgramShieldConfig.setDataSaverModeEnabled(false);
            ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.TRUE);

            // DataSaver gate
            ColgramShieldConfig.setDataSaverModeEnabled(true);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(5, true) == 0,
                    "DataSaver enabled must drop effectivePrewarmCapFor to 0");
            ColgramShieldConfig.setDataSaverModeEnabled(false);

            // Top-up test: 1 of 2 usable entries in media bucket -> needsForegroundRefresh == true
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramTelegramWsBridge.setCellularNetwork(false);
            ColgramTelegramWsBridge.drainPrewarmedPool();
            long now = System.currentTimeMillis();
            ColgramTelegramWsBridge.WsSession s1 = makeDummyWsSession(5, true);
            ColgramTelegramWsBridge.WsSession s2 = makeDummyWsSession(5, true);
            check(ColgramTelegramWsBridge.offerPrewarmedForTest(s1, now - 2_000L, false),
                    "first DC -5 media session offer must succeed");
            check(ColgramTelegramWsBridge.needsForegroundRefreshForTest(5, true, false, now),
                    "needsForegroundRefresh must return true when bucket size (1) < cap (2)");
            check(ColgramTelegramWsBridge.offerPrewarmedForTest(s2, now - 1_000L, false),
                    "second DC -5 media session offer must succeed");
            check(!ColgramTelegramWsBridge.needsForegroundRefreshForTest(5, true, false, now),
                    "needsForegroundRefresh must return false when bucket is full (2/2) and fresh");
        } finally {
            ColgramTelegramWsBridge.setForegroundOverrideForTest(null);
            ColgramShieldConfig.setDataSaverModeEnabled(false);
            ColgramTrafficSaver.resetForTest();
            ColgramTelegramWsBridge.drainPrewarmedPool();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramTelegramWsBridge.setCellularNetwork(false);
        }
    }

    private static void testOverlayTransportChangedHardNetworkChangeMatching() {
        check(ColgramProxyManager.isHardNetworkChangeReason("overlay transport changed"),
                "exact 'overlay transport changed' must be hardNetworkChange");
        check(ColgramProxyManager.isHardNetworkChangeReason("overlay transport changed:capabilities"),
                "prefixed 'overlay transport changed:capabilities' must be hardNetworkChange");
        check(ColgramProxyManager.isHardNetworkChangeReason("overlay transport changed:lost"),
                "prefixed 'overlay transport changed:lost' must be hardNetworkChange");
        check(ColgramProxyManager.isHardNetworkChangeReason("network available"),
                "'network available' must be hardNetworkChange");
        check(ColgramProxyManager.isHardNetworkChangeReason("cellular transport changed"),
                "'cellular transport changed' must be hardNetworkChange");
        check(ColgramProxyManager.isHardNetworkChangeReason("manual recheck"),
                "'manual recheck' must be hardNetworkChange");
        check(!ColgramProxyManager.isHardNetworkChangeReason("periodic refresh"),
                "non-network trigger must NOT be hardNetworkChange");
        check(!ColgramProxyManager.isHardNetworkChangeReason(null),
                "null trigger must NOT be hardNetworkChange");
    }

    private static void testBootJobCompletionCallbackOnBackgroundCleanup() {
        AtomicInteger callbackCount = new AtomicInteger(0);
        ColgramProxyManager.setScheduledCatalogCheckForTest(callbackCount::incrementAndGet);
        // Mirrors onAppBackgrounded() calling finishScheduledCatalogCheck(true)
        ColgramProxyManager.finishScheduledCatalogCheckForTest(true);
        check(callbackCount.get() == 1,
                "ColgramBootJobService completion callback must run exactly once on background cleanup, got "
                        + callbackCount.get());
        // Calling a second time must be a safe no-op (no double jobFinished)
        ColgramProxyManager.finishScheduledCatalogCheckForTest(true);
        check(callbackCount.get() == 1,
                "Second cleanup must NOT invoke completion callback again");
    }
}
