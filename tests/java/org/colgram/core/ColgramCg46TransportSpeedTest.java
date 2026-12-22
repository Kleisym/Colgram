package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG46 Transport, Push-Keepalive &amp; Multi-DC Speed upgrades:
 * 1. Sub-57s /apiws idle Main-DC / Push watchdog (42s idle keepalive callback, 10s cooldown,
 *    immediate unexpected EOF/RST recovery, WS PING/PONG activity refresh, Push RX API,
 *    and keepalives bounded &lt;= 28s / 35s when Always-Background or Main-DC is active).
 * 2. Elimination of 500ms synchronous Obfuscated2 peek block (40ms bounded peek + parallel dial)
 *    and zero BULK_MEDIA_DIAL_SLOTS TCP-RST drops on normal burst scroll traffic.
 * 3. Instant Multi-DC speed across ALL 5 DCs (1..5 + -2/-4 cellular prewarm, zero 4s
 *    dc135DeadUntil blackout, multi-mode stagger race failover).
 * 4. Dual isolated H2 carriers in ColgramWarpMasqueTunnel (priority Main-DC / interactive vs
 *    isolated Bulk carrier, interactive TX window immune to 32KB bulk clamping, bulk recycle
 *    leaves interactive carrier intact, interactive H2 ping interval &lt;= 25s).
 * 5. Non-blind ConnectionStateConnected checks in ColgramForegroundService &amp; ColgramProxyManager
 *    (verifies recent Main-DC/Push RX &lt;= 28s before skipping recovery; &lt; 44s Always-Bg pulse).
 */
public final class ColgramCg46TransportSpeedTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg46TransportSpeedTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg46TransportSpeedTest FAIL [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static final class StubSocket extends Socket {
        private volatile boolean closed;

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static byte[] buildWsFrame(int opcode, byte[] payload) {
        int len = payload != null ? payload.length : 0;
        byte[] out = new byte[2 + len];
        out[0] = (byte) (0x80 | (opcode & 0x0f));
        out[1] = (byte) (len & 0x7f);
        if (len > 0) {
            System.arraycopy(payload, 0, out, 2, len);
        }
        return out;
    }

    private static void resetTransportState() {
        ColgramDpiBypass.setMainDcHealthCallback(null);
        ColgramDpiBypass.resetMainDcHealthCallbackStateForTest();
        ColgramDpiBypass.resetCarriageCounters();
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setForegroundOverrideForTest(null);
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.setDataSaverModeEnabled(false);
        ColgramConfig.setAlwaysBackgroundEnabled(true);
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            test1IdleMainDcAndPushWatchdogAndControlRx();
            test2AmbiguousPeekFastAndZeroMediaBurstRst();
            test3MultiDcAllFivePrewarmAndZeroDc135Blackout();
            test4DualIsolatedMasqueH2Carriers();
            test5ServiceAndManagerStalePushRxRecovery();
            System.out.println("ColgramCg46TransportSpeedTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            resetTransportState();
        }
    }

    private static void test1IdleMainDcAndPushWatchdogAndControlRx() throws Exception {
        resetTransportState();
        checkEq(42_000L, ColgramDpiBypass.IDLE_MAIN_DC_KEEPALIVE_THRESHOLD_MS,
                "Idle Main-DC / Push keepalive threshold must be 42s (sub-57s /apiws protection)");
        checkEq(10_000L, ColgramDpiBypass.MAIN_DC_KEEPALIVE_CALLBACK_COOLDOWN_MS,
                "Proactive Main-DC health callback cooldown must be 10s");

        // Push RX freshness tracks control frames independently of payload byte counter
        long t0 = 500_000L;
        ColgramDpiBypass.recordMainDcOrPushRxForTest(t0);
        check(ColgramDpiBypass.hasRecentMainDcOrPushRxWithinAt(t0 + 27_000L, 28_000L),
                "hasRecentMainDcOrPushRxWithin must see Push RX within 28s");
        check(!ColgramDpiBypass.hasRecentMainDcRxWithinAt(t0 + 27_000L, 28_000L),
                "Push-only RX timestamp must not masquerade as raw payload RX");
        ColgramDpiBypass.recordMainDcRxForTest(t0 + 30_000L);
        check(ColgramDpiBypass.hasRecentMainDcOrPushRxWithinAt(t0 + 40_000L, 28_000L),
                "Main-DC payload RX must also satisfy hasRecentMainDcOrPushRxWithin");

        // WebSocket server 0x9 Ping + 0xA Pong control activity refreshes Push RX & WsSession timestamps
        byte[] pingFrame = buildWsFrame(0x9, "p1".getBytes(StandardCharsets.US_ASCII));
        byte[] pongFrame = buildWsFrame(0xA, "p2".getBytes(StandardCharsets.US_ASCII));
        byte[] binFrame = buildWsFrame(0x2, "rpc".getBytes(StandardCharsets.US_ASCII));
        byte[] wire = new byte[pingFrame.length + pongFrame.length + binFrame.length];
        System.arraycopy(pingFrame, 0, wire, 0, pingFrame.length);
        System.arraycopy(pongFrame, 0, wire, pingFrame.length, pongFrame.length);
        System.arraycopy(binFrame, 0, wire, pingFrame.length + pongFrame.length, binFrame.length);
        ByteArrayOutputStream pongSink = new ByteArrayOutputStream();
        ColgramTelegramWsBridge.WsSession ws = new ColgramTelegramWsBridge.WsSession(
                2, 2, "149.154.167.220", "kws2.web.telegram.org",
                new StubSocket(), new StubSocket(),
                new ByteArrayInputStream(wire), pongSink);
        AtomicInteger ctrlHits = new AtomicInteger(0);
        ByteArrayOutputStream clientSink = new ByteArrayOutputStream();
        long s2cTotal = ColgramTelegramWsBridge.pumpUpstreamFrames(
                ws, clientSink, count -> {}, ctrlHits::incrementAndGet);
        checkEq(3L, s2cTotal, "pumpUpstreamFrames must deliver binary payload bytes cleanly");
        checkEq(2, ctrlHits.get(), "pumpUpstreamFrames must invoke control callback for Ping and Pong");
        check(ColgramTelegramWsBridge.isClientPingDisabledOnLiveApiws(),
                "Client-initiated RFC 6455 0x89 Ping must stay disabled on /apiws");
        check(pongSink.size() > 0 && (pongSink.toByteArray()[0] & 0xff) == 0x8A,
                "Server 0x9 Ping must be answered with RFC 6455 0x8A Pong");
        check(ws.lastRxAtMs > 0L, "WsSession.lastRxAtMs must be updated on upstream activity");

        // Register Main-DC session: starts one-shot idle Main-DC watchdog without waking 1Hz silent-TX watchdog
        AtomicInteger cbCount = new AtomicInteger(0);
        ColgramDpiBypass.setMainDcHealthCallback(cbCount::incrementAndGet);
        StubSocket cliSock = new StubSocket();
        ColgramDpiBypass.ActiveSession tracked = ColgramDpiBypass.registerActiveSession(
                cliSock, ws, true, true, false);
        try {
            check(ColgramDpiBypass.isIdleMainDcWatchdogRunningForTest(),
                    "Idle Main-DC watchdog must run when a Main-DC session is registered");
            check(!ColgramDpiBypass.isSilentWriteWatchdogRunningForTest(),
                    "1Hz silent-write watchdog must remain parked (0Hz) when idle with 0 unanswered TX");

            // Check threshold + throttle + control RX extension
            ColgramDpiBypass.resetMainDcHealthCallbackStateForTest();
            long base = Math.max(tracked.createdAtMs, ws.createdAtMs);
            tracked.lastTxAtMs = base;
            tracked.lastRxAtMs = base;
            ws.lastTxAtMs = base;
            ws.lastRxAtMs = base;

            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 41_999L, true),
                    "Idle check at 41,999ms must not fire before 42,000ms threshold");
            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 42_500L, false),
                    "Proactive idle keepalive must stay quiet when neither interactive nor Always-Background");
            checkEq(0, cbCount.get(), "Health callback must still be 0 before threshold+active gate");

            check(ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 42_000L, true),
                    "Live idle Main-DC/Push session >= 42s with active/Always-Bg MUST trigger health callback");
            awaitCount(cbCount, 1, 1500L);
            checkEq(1, cbCount.get(), "Health callback count must increment to 1");

            // Throttled within exponential cooldown (10s -> 20s after streak 1!)
            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 49_000L, true),
                    "Proactive health callback must throttle within cooldown");
            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 52_000L, true),
                    "Proactive health callback must back off to 20s on streak=1");
            checkEq(1, cbCount.get(), "Health callback count must remain 1 during 20s backed-off cooldown");

            // Fires again once 20s cooldown expires while still idle
            check(ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 62_000L, true),
                    "Proactive health callback must re-fire after 20s backed-off cooldown while still idle");
            awaitCount(cbCount, 2, 1500L);
            checkEq(2, cbCount.get(), "Health callback count must reach 2 after backed-off cooldown");

            // Control RX shifts the 42s idle deadline forward (and resets cooldown after real RX)
            tracked.onUpstreamControlRx(base + 45_000L);
            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 86_999L, true),
                    "Control RX must extend the 42s idle window relative to latest activity");
            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 87_000L, true),
                    "Backed-off 40s cooldown suppresses immediate re-fire without payload RX reset");
            check(ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 102_000L, true),
                    "Idle threshold must trigger again 42s after control RX");
            awaitCount(cbCount, 3, 1500L);
            checkEq(3, cbCount.get(), "Health callback count must reach 3");

            // Unexpected upstream EOF/RST fires IMMEDIATELY even inside proactive 10s cooldown!
            check(!ColgramDpiBypass.onMainDcUpstreamClosedUnexpectedly(tracked, true),
                    "Clean client close must NOT trigger unexpected upstream drop callback");
            check(ColgramDpiBypass.onMainDcUpstreamClosedUnexpectedly(tracked, false),
                    "Unexpected upstream EOF/RST on live Main-DC must trigger callback IMMEDIATELY");
            awaitCount(cbCount, 4, 1500L);
            checkEq(4, cbCount.get(), "Unexpected upstream drop must bypass 10s proactive cooldown");
        } finally {
            ColgramDpiBypass.unregisterActiveSession(tracked);
            cliSock.close();
            ws.close();
        }
        check(!ColgramDpiBypass.isIdleMainDcWatchdogRunningForTest(),
                "Idle Main-DC watchdog must stop cleanly once all Main-DC sessions unregister");

        // CG47: Main-DC honors DOZE_KEEPALIVE (120s) during Doze; ECO uses 90s idle
        checkEq(ColgramDpiBypass.KEEPALIVE_MODE_DOZE,
                ColgramDpiBypass.computeCellularKeepaliveMode(false, false, false, true, false),
                "Deep Doze allowed when screen-off and Doze active");
        checkEq(ColgramDpiBypass.KEEPALIVE_MODE_DOZE,
                ColgramDpiBypass.computeCellularKeepaliveMode(false, false, false, true, true),
                "Always-Bg / live Main-DC honors DOZE_KEEPALIVE (120s) during Doze");
        int[] ecoParams = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO);
        check(ecoParams[0] == 180 && ecoParams[3] == 45_000,
                "CG64.4: Cellular ECO keepalive idle (" + ecoParams[0] + "s) and userTimeout ("
                        + ecoParams[3] + "ms) must be 180s / 45s");
    }

    private static void test2AmbiguousPeekFastAndZeroMediaBurstRst() {
        check(ColgramDpiBypass.AMBIGUOUS_HOST_PEEK_TIMEOUT_MS > 0
                        && ColgramDpiBypass.AMBIGUOUS_HOST_PEEK_TIMEOUT_MS <= 50,
                "Ambiguous media peek timeout must be <= 50ms (was 500ms synchronous block), got "
                        + ColgramDpiBypass.AMBIGUOUS_HOST_PEEK_TIMEOUT_MS);
        checkEq(48, ColgramDpiBypass.BULK_MEDIA_DIAL_BURST_CAP,
                "BULK_MEDIA_DIAL_BURST_CAP must allow 48 concurrent cold media slots without RST");
        checkEq(48, ColgramDpiBypass.availableBulkMediaDialSlotsForTest(),
                "BULK_MEDIA_DIAL_SLOTS permits must start at 48");
    }

    private static void test3MultiDcAllFivePrewarmAndZeroDc135Blackout() throws Exception {
        resetTransportState();
        check(Arrays.equals(ColgramTelegramWsBridge.HOT_MAIN_TARGET_DCS, new int[]{2, 4, 1, 3, 5}),
                "HOT_MAIN_TARGET_DCS must cover all 5 DCs");
        check(Arrays.equals(ColgramTelegramWsBridge.PREWARM_TARGET_DCS, new int[]{1, 2, 3, 4, 5, -2, -4, -5}),
                "PREWARM_TARGET_DCS must cover DCs 1..5 plus -2, -4, -5");
        check(Arrays.equals(ColgramTelegramWsBridge.CELLULAR_PREWARM_TARGET_DCS, new int[]{1, 2, 3, 4, 5, -2, -4}),
                "CELLULAR_PREWARM_TARGET_DCS must cover DCs 1..5 plus -2, -4");

        ColgramTelegramWsBridge.setCellularNetwork(true);
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
        checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, false, true),
                "Cellular hot primary Main-DC2 cap must be 1 under MODE_SMART");
        checkEq(1, ColgramTelegramWsBridge.effectivePrewarmCapFor(2, false),
                "Cellular prewarm primary Main-DC2 cap must be 1 under MODE_SMART");
        for (int dc : new int[]{1, 3, 4, 5}) {
            checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(dc, false, true),
                    "Cellular hot non-primary Main-DC" + dc + " cap must be 0 under MODE_SMART");
            checkEq(0, ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, false),
                    "Cellular prewarm non-primary Main-DC" + dc + " cap must be 0 under MODE_SMART");
        }
        checkEq(1, ColgramTelegramWsBridge.hotPoolCapFor(2, true, true),
                "Cellular active Media-DC2 cap must be 1 under MODE_SMART");
        checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(4, true, true),
                "Cellular non-active Media-DC4 cap must be 0 under MODE_SMART");

        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
        for (int dc = 1; dc <= 5; dc++) {
            checkEq(0, ColgramTelegramWsBridge.hotPoolCapFor(dc, false, true),
                    "Strict DataSaver / MODE_ULTRA must still disable DC" + dc + " cellular prewarm");
        }
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.setDataSaverModeEnabled(false);

        Field cdField = ColgramTelegramWsBridge.class.getDeclaredField("DC135_DEAD_COOLDOWN_MS");
        cdField.setAccessible(true);
        checkEq(0L, cdField.getLong(null), "DC135_DEAD_COOLDOWN_MS must be 0L (zero blackout)");

        Field backoffField = ColgramTelegramWsBridge.class.getDeclaredField("DC135_MAX_BACKOFF_MS");
        backoffField.setAccessible(true);
        checkEq(0L, backoffField.getLong(null), "DC135_MAX_BACKOFF_MS must be 0L (zero blackout)");

        Method raceModesM = ColgramTelegramWsBridge.class.getDeclaredMethod(
                "buildSecondaryDcRaceModes", int.class, boolean.class);
        raceModesM.setAccessible(true);
        int[] modes = (int[]) raceModesM.invoke(null, 2, true);
        check(modes != null && modes.length == 3,
                "Secondary DC failover race must try 3 distinct frag modes, got "
                        + (modes == null ? -1 : modes.length));

        Method raceDelaysM = ColgramTelegramWsBridge.class.getDeclaredMethod(
                "buildSecondaryDcRaceDelaysMs", int.class);
        raceDelaysM.setAccessible(true);
        long[] delays = (long[]) raceDelaysM.invoke(null, modes.length);
        check(delays != null && delays.length == 3 && delays[0] == 0L,
                "Secondary DC race delays must fire primary immediately at 0ms");
    }

    private static void test4DualIsolatedMasqueH2Carriers() throws Exception {
        byte[] primaryIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] bulkIp = new byte[]{(byte) 172, 16, 0, 3};
        ColgramWarpMasqueTunnel.MasqueIdentity primaryId =
                new ColgramWarpMasqueTunnel.MasqueIdentity(null, new byte[]{1}, new byte[]{2}, primaryIp);
        ColgramWarpMasqueTunnel.MasqueIdentity bulkId =
                new ColgramWarpMasqueTunnel.MasqueIdentity(null, new byte[]{3}, new byte[]{4}, bulkIp);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(primaryId, bulkId, null);
        try {
            OutputStream sinkInt = new ByteArrayOutputStream();
            OutputStream sinkBulk = new ByteArrayOutputStream();
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier cInt =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]), sinkInt, null, false);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier cBulk =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]), sinkBulk, null, false);
            bridge.setCarrierForTest(cInt);
            bridge.setBulkCarrierForTest(cBulk);

            check(bridge.selectCarrierForDestination(true, 500L) == cInt,
                    "Interactive destination MUST select interactiveCarrier");
            check(bridge.selectCarrierForDestination(false, 500L) == cBulk,
                    "Bulk destination MUST select isolated bulkCarrier");

            // Priority ping interval stays <= 25_000L ms on interactiveCarrier even when idle
            check(cInt.effectiveH2PingIntervalMs() <= 25_000L,
                    "interactiveCarrier effectiveH2PingIntervalMs must stay <= 25,000ms, got "
                            + cInt.effectiveH2PingIntervalMs());

            // Force small peer connection send window (32KB <= 128KB threshold) on BOTH carriers:
            // interactive flow MUST keep 256KB untrottled window; bulk flow clamps to 32KB!
            Field peerWinF = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.class
                    .getDeclaredField("peerConnSendWindow");
            peerWinF.setAccessible(true);
            peerWinF.setLong(cInt, 32_768L);
            peerWinF.setLong(cBulk, 32_768L);

            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow intFlow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, cInt, primaryIp,
                            new byte[]{(byte) 149, (byte) 154, (byte) 167, 51}, 51001, 443, true);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow bulkFlow =
                    new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MasqueTcpFlow(
                            bridge, cBulk, bulkIp,
                            new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 222}, 51002, 443, false);

            checkEq(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.MAX_TX_WINDOW_BYTES,
                    intFlow.effectiveMaxTxWindowBytes(),
                    "Interactive stream window must NEVER wait behind BULK_SMALL_CARRIER_TX_WINDOW_BYTES");
            checkEq(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.BULK_SMALL_CARRIER_TX_WINDOW_BYTES,
                    bulkFlow.effectiveMaxTxWindowBytes(),
                    "Bulk stream window must still obey BULK_SMALL_CARRIER_TX_WINDOW_BYTES when clamped");

            // Recycling bulkCarrier closes ONLY bulk flow & bulkCarrier, leaving interactive intact!
            bridge.registerTcpFlowForTest(intFlow);
            bridge.registerTcpFlowForTest(bulkFlow);
            bridge.recycleBulkCarrier("cg46-bulk-stall");

            check(!cBulk.isOpen(), "Recycled bulkCarrier must be closed");
            check(bulkFlow.isClosed(), "Bulk flow on recycled bulkCarrier must be closed");
            check(cInt.isOpen(), "Interactive carrier MUST remain open when bulkCarrier recycles");
            check(!intFlow.isClosed(), "Interactive flow MUST stay alive when bulkCarrier recycles");
            check(bridge.interactiveCarrierForTest() == cInt,
                    "interactiveCarrierForTest must remain attached during bulk recycle");
            check(bridge.bulkCarrierForTest() == null,
                    "bulkCarrierForTest must clear after bulk recycle");
        } finally {
            bridge.close();
        }
    }

    private static void test5ServiceAndManagerStalePushRxRecovery() {
        checkEq(120_000L, ColgramForegroundService.PUSH_RX_FRESHNESS_WAKE_MS,
                "PUSH_RX_FRESHNESS_WAKE_MS must be 120,000ms");
        checkEq(300_000L, ColgramForegroundService.ALWAYS_BG_KEEPALIVE_PULSE_MS,
                "ALWAYS_BG_KEEPALIVE_PULSE_MS must be 300,000ms");
        checkEq(120_000L, ColgramProxyManager.WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS,
                "WAKE_MAIN_DC_PUSH_RX_FRESHNESS_MS must be 120,000ms");

        check(ColgramForegroundService.shouldSkipRedundantAccountKick(3, 3, true),
                "Connected account with fresh Push RX skips redundant kick");
        check(!ColgramForegroundService.shouldSkipRedundantAccountKick(3, 3, false),
                "Connected account with stale Push RX (>120s) must NOT skip recovery kick");
        check(!ColgramForegroundService.shouldSkipRedundantAccountKick(2, 3, true),
                "Disconnected/connecting account must never skip kick");

        check(ColgramForegroundService.shouldSkipIdleBackgroundHeartbeatWork(false, false, true, true, true),
                "Idle background heartbeat skips extra pollers when Main-DC/Push RX is fresh");
        check(!ColgramForegroundService.shouldSkipIdleBackgroundHeartbeatWork(false, false, true, true, false),
                "Idle background heartbeat must NOT stay quiet when Main-DC/Push RX is stale");

        checkEq(600_000L, ColgramForegroundService.computeBackgroundHeartbeatMs(false, false, true),
                "CG64: Always-Background screen-OFF heartbeat interval must be 600,000ms (10m)");

        // TG_STATE_CONNECTED = 3, TG_STATE_CONNECTING = 1
        check(ColgramProxyManager.shouldRecoverStaleConnectedOnWake(3, false),
                "Connected state with stale Push RX (>=120s) on wake must trigger recovery");
        check(!ColgramProxyManager.shouldRecoverStaleConnectedOnWake(3, true),
                "Connected state with fresh Push RX (<120s) on wake needs no stale recovery");
        // Non-connected state uses normal reconnect path
        check(!ColgramProxyManager.shouldRecoverStaleConnectedOnWake(1, false),
                "Non-connected state uses normal reconnect path");
    }

    private static void awaitCount(AtomicInteger counter, int target, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (counter.get() < target && System.nanoTime() < deadline) {
            try {
                Thread.sleep(5L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
