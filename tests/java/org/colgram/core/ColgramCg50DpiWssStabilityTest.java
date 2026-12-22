package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CG50 regression tests for ColgramDpiBypass + ColgramTelegramWsBridge connect-drop-long-reconnect
 * fixes (#1670 / #1672 / #1673 / #1679):
 *   1. P0-1: Established Main-DC / Push / Media sessions with txBytesSinceReply >= 88B (TL_msgs_ack)
 *      and kernelStalled == false MUST NOT be RST'd at 6s / 8s / 9s / 10.5s (nor by
 *      reapWedgedUpdatingMainDcSessionsAt at 8s or reapStaleSessionsAt at 4s/10s), while
 *      kernelStalled == true and unestablished handshakes still reap fast.
 *   2. P0-2: HOT_POOL_IDLE_TTL_MS == 35_000L, HOT_POOL_CELLULAR_TTL_MS == 35_000L (refresh == 24_000L),
 *      IDLE_MAIN_DC_SCREEN_OFF_THRESHOLD_MS == 45_000L (alwaysBackground) + screen-off
 *      isInteractiveOrAlwaysBackgroundActive() returns true when alwaysBackground == true,
 *      keepaliveParamsForMode(..., mainDc=true) <= 45s and USER_TIMEOUT >= 45_000ms.
 *   3. P0-3: L3 double-WSS guard (shouldFallbackToWssOverL3 / triedWss), HANDSHAKE_SLOTS=32 with
 *      NON_MAIN_HANDSHAKE_CAP=24 (8 reserved for Main-DC/Push), greeting timeout=5s,
 *      BULK_MEDIA_DIAL_WAIT_MS=2.5s, and hard per-handleClient wall budget (6s Wi-Fi / 8s cellular).
 *   4. P1/P2: Non-.220 2-strike deprioritization with 10s monotonic TTL, BG_DIAL_BACKOFF_STEPS_MS
 *      capped <= 15_000L, L3_ZERO_RELAY_PACE_BG_MS == 1_500L, per-bucket strategyCycleSteps,
 *      onBackgroundPause preserving 1 HOT_MAIN + 1 L3_HOT slot when alwaysBackground=true, and
 *      deferred onDirectMtprotoRxConfirmed() / workedOnNetwork.
 */
public final class ColgramCg50DpiWssStabilityTest {
    private static int checks = 0;

    private ColgramCg50DpiWssStabilityTest() {}

    public static void main(String[] args) throws Exception {
        test1P01EstablishedQuietSessionsNeverRstedWhenNotStalled();
        test2P02Pre57sApiwsHygieneKeepaliveAndScreenOffAlwaysBg();
        test3P03HandshakeSlotsReservationDoubleWssGuardAndDeadlines();
        test4P1Non220TwoStrike10sDeprioritizeBackoffAndBgHotPools();
        System.out.println("ColgramCg50DpiWssStabilityTest: ALL " + checks + " CHECKS PASSED");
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

    private static Socket[] openLoopbackPair() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            Socket client = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
            Socket server = ss.accept();
            return new Socket[]{client, server};
        }
    }

    private static final class NoOpCloseable implements Closeable {
        volatile boolean closed = false;
        @Override public void close() { closed = true; }
    }

    private static final class OpenDummySocket extends Socket {
        private volatile boolean closed = false;
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isConnected() { return !closed; }
        @Override public boolean isInputShutdown() { return closed; }
        @Override public boolean isOutputShutdown() { return closed; }
        @Override public void close() { closed = true; }
    }

    private static void resetState() {
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.setTcpStallProbeForTest(null);
        ColgramDpiBypass.setSilentWritePreReapProbeHookForTest(null);
        ColgramDpiBypass.setSilentWriteReplenishHookForTest(null);
        ColgramDpiBypass.primeOverlayVpnHint(false);
        ColgramDpiBypass.setScreenInteractiveForKeepalive(true);
        ColgramConfig.resetForTest();
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
        ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
        ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
    }

    private static void test1P01EstablishedQuietSessionsNeverRstedWhenNotStalled() throws Exception {
        resetState();
        check(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_DIRECT_MS >= 65_000L,
                "Established non-stalled direct Main-DC ceiling must be >= 65s");
        check(ColgramDpiBypass.SILENT_WRITE_MAIN_DC_L3_MS >= 90_000L,
                "Established non-stalled L3 Main-DC ceiling must be >= 90s");
        check(ColgramDpiBypass.SILENT_WRITE_MEDIA_DC_MS >= 65_000L,
                "Established non-stalled Media-DC ceiling must be >= 65s");
        check(ColgramDpiBypass.UPDATING_WEDGED_MAIN_DC_SILENT_RX_MS >= 25_000L,
                "UPDATING_WEDGED_MAIN_DC_SILENT_RX_MS non-stalled floor must be >= 25s");

        // Verify silentWriteThresholdMs matrix
        check(ColgramDpiBypass.silentWriteThresholdMs(true, false, true, false) >= 65_000L,
                "Established non-stalled direct Main-DC threshold >= 65s");
        check(ColgramDpiBypass.silentWriteThresholdMs(true, true, true, false) >= 90_000L,
                "Established non-stalled L3 Main-DC threshold >= 90s");
        check(ColgramDpiBypass.silentWriteThresholdMs(false, false, true, false) >= 65_000L,
                "Established non-stalled Media-DC threshold >= 65s");
        check(ColgramDpiBypass.silentWriteThresholdMs(true, false, true, true) <= 9_000L,
                "Kernel-stalled direct Main-DC must still reap fast (<= 9s)");
        check(ColgramDpiBypass.silentWriteThresholdMs(true, true, true, true) <= 9_000L,
                "Kernel-stalled L3 Main-DC must still reap fast (<= 9s)");
        check(ColgramDpiBypass.silentWriteThresholdMs(false, false, true, true) <= 9_000L,
                "Kernel-stalled Media-DC must still reap fast (<= 9s)");
        check(ColgramDpiBypass.silentWriteThresholdMs(true, false, false, false) <= 9_000L,
                "Unestablished direct Main-DC initial handshake stall must still reap fast (<= 9s)");

        Socket[] mainDirectPair = openLoopbackPair();
        Socket[] mainL3Pair = openLoopbackPair();
        Socket[] mediaPair = openLoopbackPair();
        Socket[] stalledMainPair = openLoopbackPair();
        Socket[] unestMainPair = openLoopbackPair();
        NoOpCloseable upMainDirect = new NoOpCloseable();
        NoOpCloseable upMainL3 = new NoOpCloseable();
        NoOpCloseable upMedia = new NoOpCloseable();
        NoOpCloseable upStalledMain = new NoOpCloseable();
        NoOpCloseable upUnestMain = new NoOpCloseable();

        try {
            long t0 = 20_000_000L;
            ColgramDpiBypass.ActiveSession sMainDirect =
                    ColgramDpiBypass.registerActiveSessionAt(mainDirectPair[1], upMainDirect, true, true, t0);
            sMainDirect.onUpstreamRx(t0 + 50L);
            sMainDirect.onClientTx(t0 + 100L, 128); // MTProto TL_msgs_ack (>= 88B)

            ColgramDpiBypass.ActiveSession sMainL3 =
                    ColgramDpiBypass.registerActiveSessionAt(mainL3Pair[1], upMainL3, true, true, t0);
            sMainL3.viaL3Relay = true;
            sMainL3.onUpstreamRx(t0 + 50L);
            sMainL3.onClientTx(t0 + 100L, 128);

            ColgramDpiBypass.ActiveSession sMedia =
                    ColgramDpiBypass.registerActiveSessionAt(mediaPair[1], upMedia, true, false, t0);
            sMedia.onUpstreamRx(t0 + 50L);
            sMedia.onClientTx(t0 + 100L, 128);

            ColgramDpiBypass.ActiveSession sStalledMain =
                    ColgramDpiBypass.registerActiveSessionAt(stalledMainPair[1], upStalledMain, true, true, t0);
            sStalledMain.onUpstreamRx(t0 + 50L);
            sStalledMain.onClientTx(t0 + 100L, 128);

            ColgramDpiBypass.ActiveSession sUnestMain =
                    ColgramDpiBypass.registerActiveSessionAt(unestMainPair[1], upUnestMain, true, true, t0);
            sUnestMain.onClientTx(t0 + 100L, 128);

            AtomicInteger tcpProbeCalls = new AtomicInteger(0);
            ColgramDpiBypass.setTcpStallProbeForTest(u -> {
                tcpProbeCalls.incrementAndGet();
                return u == upStalledMain;
            });

            // CG50 #1679 P0-2: computeNextSilentWriteCheckDelayMs must NOT call TCP_INFO probe!
            long beforeProbeCount = tcpProbeCalls.get();
            long nextDelay = ColgramDpiBypass.computeNextSilentWriteCheckDelayMs(t0 + 100L);
            check(nextDelay > 0L, "computeNextSilentWriteCheckDelayMs returns positive delay");
            checkEq(beforeProbeCount, tcpProbeCalls.get(),
                    "computeNextSilentWriteCheckDelayMs MUST NOT invoke TCP_INFO stall probe on TX path");

            boolean[] reapedMain = new boolean[1];
            // At 2.5s: ONLY kernelStalled sStalledMain reaps!
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 2_500L, reapedMain),
                    "Kernel-stalled Main-DC reaps at 2.5s");
            check(upStalledMain.closed && !upMainDirect.closed && !upMainL3.closed
                            && !upMedia.closed && !upUnestMain.closed,
                    "Healthy established Main-DC/L3/Media survive 2.5s");

            // At 6.0s: Media-DC with 128B msgs_ack and !kernelStalled MUST survive!
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 6_000L, reapedMain),
                    "Established non-stalled Media-DC MUST NOT reap at 6.0s");
            check(!upMedia.closed, "Media-DC remains open at 6.0s");

            // At 7.5s: Unestablished Main-DC initial handshake stall reaps; established sessions survive!
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 7_500L, reapedMain),
                    "Unestablished Main-DC handshake stall reaps at 7.5s");
            check(upUnestMain.closed && !upMainDirect.closed && !upMainL3.closed && !upMedia.closed,
                    "Established sessions survive 7.5s");

            // At 9.0s & 10.5s: Established quiet Main-DC direct, L3, and Media MUST ALL survive!
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 9_000L, reapedMain),
                    "Established non-stalled Main-DC MUST NOT reap at 9.0s");
            checkEq(0, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 10_500L, reapedMain),
                    "Established non-stalled L3 Main-DC MUST NOT reap at 10.5s");
            check(!upMainDirect.closed && !upMainL3.closed && !upMedia.closed,
                    "All 3 healthy established sessions stay open past 10.5s");

            // reapWedgedUpdatingMainDcSessionsAt(8_000L) MUST NOT reap healthy non-stalled sessions at 10.5s!
            checkEq(0, ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(t0 + 100L + 10_500L, 8_000L),
                    "reapWedgedUpdatingMainDcSessionsAt MUST NOT reap non-stalled established Main-DC at 10.5s");
            check(!upMainDirect.closed && !upMainL3.closed,
                    "Healthy established Main-DC survives 8s Updating check at 10.5s");

            // reapStaleSessionsAt with 4s / 10s MUST NOT kill healthy established sessions at 10.5s!
            checkEq(0, ColgramDpiBypass.reapStaleSessionsAt(t0 + 100L + 10_500L, 4_000L, 0L),
                    "reapStaleSessionsAt(4s) MUST NOT kill non-stalled established sessions at 10.5s");
            checkEq(0, ColgramDpiBypass.reapStaleSessionsAt(t0 + 100L + 10_500L, 10_000L, 0L),
                    "reapStaleSessionsAt(10s) MUST NOT kill non-stalled established sessions at 10.5s");
            check(!upMainDirect.closed && !upMainL3.closed && !upMedia.closed,
                    "All 3 established sessions survive 4s/10s reapStaleSessionsAt when !kernelStalled");

            // At 25.0s: reapWedgedUpdatingMainDcSessionsAt reaps the 2 Main-DC sessions cleanly (Media untouched)
            checkEq(2, ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(t0 + 100L + 25_000L, 8_000L),
                    "reapWedgedUpdatingMainDcSessionsAt reaps non-stalled wedged Main-DC at >= 25s");
            check(upMainDirect.closed && upMainL3.closed && !upMedia.closed,
                    "Only Main-DC reaped at 25s Updating ceiling; Media stays open until 65s");
            checkEq(1, ColgramDpiBypass.reapSilentWriteDeadSessionsAt(t0 + 100L + 65_000L, reapedMain),
                    "Non-stalled Media-DC hits 65s safety ceiling");
            check(upMedia.closed, "Media-DC closed at 65s safety ceiling");
        } finally {
            resetState();
            for (Socket[] p : new Socket[][]{mainDirectPair, mainL3Pair, mediaPair, stalledMainPair, unestMainPair}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void test2P02Pre57sApiwsHygieneKeepaliveAndScreenOffAlwaysBg() throws Exception {
        resetState();
        // Pre-57s /apiws hot-pool TTL & refresh hygiene
        checkEq(54_000L, ColgramTelegramWsBridge.HOT_POOL_IDLE_TTL_MS,
                "CG64: HOT_POOL_IDLE_TTL_MS must be 54_000L (< 57s /apiws cutoff)");
        checkEq(45_000L, ColgramTelegramWsBridge.HOT_POOL_IDLE_REFRESH_MS,
                "CG64: HOT_POOL_IDLE_REFRESH_MS must be 45_000L");
        checkEq(35_000L, ColgramTelegramWsBridge.HOT_POOL_CELLULAR_TTL_MS,
                "HOT_POOL_CELLULAR_TTL_MS must be 35_000L");
        checkEq(24_000L, ColgramTelegramWsBridge.HOT_POOL_CELLULAR_REFRESH_MS,
                "HOT_POOL_CELLULAR_REFRESH_MS must be 24_000L");

        // CG64.4: Screen-off idle Main-DC threshold = 180s for both alwaysBackground=true and false
        checkEq(180_000L, ColgramDpiBypass.IDLE_MAIN_DC_SCREEN_OFF_THRESHOLD_MS,
                "IDLE_MAIN_DC_SCREEN_OFF_THRESHOLD_MS must be 180_000L");
        checkEq(180_000L, ColgramDpiBypass.effectiveIdleMainDcThresholdMs(false, false, true),
                "Screen-off threshold with alwaysBackground=true must be 180s");
        checkEq(180_000L, ColgramDpiBypass.effectiveIdleMainDcThresholdMs(false, false, false),
                "Screen-off threshold with alwaysBackground=false must be 180s");

        // CG64.4: isInteractiveOrAlwaysBackgroundActive() returns false when screen is off
        // even with alwaysBackground=true (OS SO_KEEPALIVE + TL_updatesTooLong handle wake).
        ColgramConfig.setAlwaysBackgroundEnabled(true);
        ColgramDpiBypass.setScreenInteractiveForKeepalive(false);
        check(!ColgramDpiBypass.isInteractiveOrAlwaysBackgroundActive(),
                "CG64.4: isInteractiveOrAlwaysBackgroundActive() MUST return false when screen-off + alwaysBackground=true");
        ColgramConfig.setAlwaysBackgroundEnabled(false);
        check(!ColgramDpiBypass.isInteractiveOrAlwaysBackgroundActive(),
                "isInteractiveOrAlwaysBackgroundActive() MUST return false when screen-off + alwaysBackground=false");
        ColgramDpiBypass.setScreenInteractiveForKeepalive(true);

        // Keepalive params: Main-DC <= 180s ACTIVE/ECO, 300s DOZE & USER_TIMEOUT == 45_000ms for brief LTE fades
        int[] cellActiveMain = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE, true);
        int[] cellEcoMain = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO, true);
        int[] cellDozeMain = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE, true);
        int[] wifiMain = ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE, true);
        check(cellActiveMain[0] <= 45 && cellEcoMain[0] <= 180 && cellDozeMain[0] == 300 && wifiMain[0] <= 45,
                "CG64.4: keepaliveParamsForMode(..., mainDc=true) <= 45s ACTIVE, <= 180s ECO, and 300s DOZE");
        checkEq(45_000, cellActiveMain[3], "ACTIVE_KEEPALIVE_USER_TIMEOUT_MS must be 45_000ms");
        checkEq(45_000, wifiMain[3], "WIFI_KEEPALIVE_USER_TIMEOUT_MS must be 45_000ms");
        checkEq(45_000, cellEcoMain[3], "ECO_KEEPALIVE_USER_TIMEOUT_MS must be 45_000ms");
        checkEq(45_000, cellDozeMain[3], "DOZE_KEEPALIVE_USER_TIMEOUT_MS must be 45_000ms");
    }

    private static void test3P03HandshakeSlotsReservationDoubleWssGuardAndDeadlines() throws Exception {
        resetState();
        // HANDSHAKE_SLOTS=32, NON_MAIN_HANDSHAKE_CAP=24, MAIN_DC_RESERVED=8
        checkEq(32, ColgramDpiBypass.handshakeSlotsCapForTest(),
                "MAX_HANDSHAKE_POOL_THREADS / HANDSHAKE_SLOTS must be 32");
        checkEq(24, ColgramDpiBypass.nonMainHandshakeCapForTest(),
                "NON_MAIN_HANDSHAKE_CAP must be 24");
        checkEq(8, ColgramDpiBypass.mainDcReservedHandshakeSlotsForTest(),
                "MAIN_DC_RESERVED_HANDSHAKE_SLOTS must be 8");
        checkEq(5_000, ColgramDpiBypass.CLIENT_SOCKS_GREETING_TIMEOUT_MS,
                "SOCKS5 greeting timeout must be 5_000ms");
        checkEq(2_500L, ColgramDpiBypass.BULK_MEDIA_DIAL_WAIT_MS,
                "BULK_MEDIA_DIAL_WAIT_MS must be 2_500L");
        checkEq(6_000L, ColgramDpiBypass.handleClientDialBudgetMs(false),
                "Wi-Fi handleClient wall budget must be 6_000L");
        checkEq(8_000L, ColgramDpiBypass.handleClientDialBudgetMs(true),
                "Cellular handleClient wall budget must be 8_000L");

        // Verify draining all 24 non-Main slots leaves 8 HANDSHAKE_SLOTS intact for Main-DC
        int acquired = 0;
        try {
            while (ColgramDpiBypass.tryAcquireNonMainHandshakeSlotForTest()) {
                acquired++;
                if (acquired > 40) break;
            }
            checkEq(24, acquired, "NON_MAIN_HANDSHAKE_SLOTS must cap at exactly 24");
            check(!ColgramDpiBypass.tryAcquireNonMainHandshakeSlotForTest(),
                    "25th non-Main slot must be rejected");
            check(ColgramDpiBypass.availableHandshakeSlotsForTest() >= 8,
                    "At least 8 HANDSHAKE_SLOTS remain free for Main-DC / Push");
        } finally {
            for (int i = 0; i < acquired; i++) {
                ColgramDpiBypass.releaseNonMainHandshakeSlotForTest();
            }
        }

        // L3 double-WSS guard (triedWss)
        check(ColgramDpiBypass.shouldFallbackToWssOverL3(true, false, false),
                "WSS-over-L3 fallback allowed when triedWss==false and no session yet");
        check(!ColgramDpiBypass.shouldFallbackToWssOverL3(true, true, false),
                "WSS-over-L3 MUST NOT run twice when triedWss==true");
        check(!ColgramDpiBypass.shouldFallbackToWssOverL3(true, false, true),
                "WSS-over-L3 MUST NOT run when a session already succeeded");

        // Hard monotonic deadline enforcement (no floor past expired deadline!)
        long now = ColgramDpiBypass.safeElapsedRealtime();
        check(!ColgramDpiBypass.hasRemainingDialBudget(now - 10L),
                "Expired deadline must report hasRemainingDialBudget==false");
        checkEq(0, ColgramDpiBypass.boundedDialTimeoutMs(now - 10L, 4_000),
                "Expired deadline must return 0 timeout (no floor)");
        check(ColgramDpiBypass.boundedDialTimeoutMs(now + 1_200L, 4_000) <= 1_200,
                "Remaining timeout must be clamped to deadline");
    }

    private static void test4P1Non220TwoStrike10sDeprioritizeBackoffAndBgHotPools() throws Exception {
        resetState();
        // BG_DIAL_BACKOFF_STEPS_MS max <= 15s & L3_ZERO_RELAY_PACE_BG_MS == 1_500L
        long maxBgBackoff = 0L;
        for (long step : ColgramDpiBypass.BG_DIAL_BACKOFF_STEPS_MS) {
            if (step > maxBgBackoff) maxBgBackoff = step;
        }
        check(maxBgBackoff <= 15_000L,
                "BG_DIAL_BACKOFF_STEPS_MS max must be <= 15_000L, got " + maxBgBackoff);
        checkEq(1_500L, ColgramDpiBypass.L3_ZERO_RELAY_PACE_BG_MS,
                "L3_ZERO_RELAY_PACE_BG_MS must be 1_500L");

        // Non-.220 2-strike deprioritization with 10s TTL (monotonic clock)
        checkEq(10_000L, ColgramTelegramWsBridge.DEPRIORITIZE_TTL_MS,
                "Non-.220 DEPRIORITIZE_TTL_MS must be 10_000L");
        checkEq(2, ColgramTelegramWsBridge.NON_DEFAULT_EDGE_DEPRIORITIZE_STRIKES,
                "Non-.220 deprioritize strikes must be 2");
        ColgramTelegramWsBridge.clearCooldowns();
        ColgramTelegramWsBridge.WsSession nonDefault = new ColgramTelegramWsBridge.WsSession(
                1, "149.154.174.100", "kws1.web.telegram.org", null, null, null);
        ColgramTelegramWsBridge.deprioritizeEndpoint(nonDefault);
        check(!ColgramTelegramWsBridge.isDeprioritizedForTest("149.154.174.100", "kws1.web.telegram.org"),
                "1st failure on non-.220 edge must NOT deprioritize yet");
        checkEq(1, ColgramTelegramWsBridge.endpointFailStrikesForTest("149.154.174.100", "kws1.web.telegram.org"),
                "1st failure records strike=1");
        ColgramTelegramWsBridge.deprioritizeEndpoint(nonDefault);
        check(ColgramTelegramWsBridge.isDeprioritizedForTest("149.154.174.100", "kws1.web.telegram.org"),
                "2nd failure on non-.220 edge MUST deprioritize for 10s");
        long monoNow = ColgramDpiBypass.safeElapsedRealtime();
        ColgramTelegramWsBridge.performPeriodicUptimeHygieneAt(monoNow + 10_500L, monoNow + 10_500L);
        check(!ColgramTelegramWsBridge.isDeprioritizedForTest("149.154.174.100", "kws1.web.telegram.org"),
                "Non-.220 deprioritization must expire after 10s (not 45s)");

        // Deferred workedOnNetwork until onDirectMtprotoRxConfirmed()
        ColgramTelegramWsBridge.resetNetworkState(false);
        check(!ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork(),
                "workedOnNetwork starts false after reset");
        ColgramTelegramWsBridge.onDirectMtprotoRxConfirmed(nonDefault);
        check(ColgramTelegramWsBridge.hasWorkedOnCurrentNetwork(),
                "workedOnNetwork flips true on first MTProto RX confirmation");

        // onBackgroundPause preserves 1 HOT_MAIN + 1 L3_HOT slot when alwaysBackground=true
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
        ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> true);
        ColgramConfig.setAlwaysBackgroundEnabled(true);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(43123);
        try {
            long now = ColgramDpiBypass.safeElapsedRealtime();
            ColgramTelegramWsBridge.WsSession main1 = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    new OpenDummySocket(), new OpenDummySocket(),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            ColgramTelegramWsBridge.WsSession l3Main2 = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "127.0.0.1:43123", "kws2.web.telegram.org",
                    new OpenDummySocket(), new OpenDummySocket(),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            ColgramTelegramWsBridge.WsSession l3Main4 = new ColgramTelegramWsBridge.WsSession(
                    4, 4, "127.0.0.1:43123", "kws4.web.telegram.org",
                    new OpenDummySocket(), new OpenDummySocket(),
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            check(ColgramTelegramWsBridge.offerHotMainAtForTest(main1, now, now), "offer HOT_MAIN DC2");
            check(ColgramTelegramWsBridge.offerL3HotAtForTest(l3Main2, 2, 43123, now, now), "offer L3_HOT DC2");
            check(ColgramTelegramWsBridge.offerL3HotAtForTest(l3Main4, 4, 43123, now, now), "offer L3_HOT DC4");
            ColgramTelegramWsBridge.onBackgroundPause();
            checkEq(1, ColgramTelegramWsBridge.hotMainPoolSizeForTest(2),
                    "onBackgroundPause keeps 1 warm HOT_MAIN slot when alwaysBackground=true");
            checkEq(1, ColgramTelegramWsBridge.l3HotPoolSizeForTest(2),
                    "onBackgroundPause keeps 1 warm L3_HOT primary slot when alwaysBackground=true");
            checkEq(0, ColgramTelegramWsBridge.l3HotPoolSizeForTest(4),
                    "onBackgroundPause trims secondary L3_HOT slots");
        } finally {
            resetState();
        }
    }
}
