package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG18 Workstream A local stability & System-Wide isolation:
 * - System-Wide session isolation from Telegram watchdog reapers & closeAllActiveSessions
 * - Stability-ranked relays (proven zero-drop > unproven > failing) with pure-RTT equal tie-break
 * - Multi-strike sticky L3 pin hysteresis (3 strikes for proven vs 1 strike for unproven)
 * - clearTransientCooldowns preserves L3 penalties while clearConnectionFailureBackoff clears them
 * - Single-flight L3 relay pinning prevents concurrent auth_key multi-IP scatter
 * - pipeViaL3Relay clientClosedFirst cancellation never poisons silent streak or relay penalty
 * - Cellular confirmed strategy hysteresis requires 3 consecutive drops
 * - IP->SNI strategy hint cache and cellular prewarm age cap
 */
public final class ColgramCg18LocalStabilityTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg18LocalStabilityTest failed [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        testSystemWideSessionIsolationFromReapAndCloseAll();
        testStabilityRankingPrefersProvenZeroDropAndPreservesEqualTieBreak();
        testMultiStrikeStickyPinHysteresisAndCooldownPreservation();
        testSingleFlightPinningPreventsConcurrentScatter();
        testPipeViaL3RelayClientClosedFirstDoesNotPenalize();
        testCellularConfirmedStrategyHysteresisRequiresThreeFailures();
        testIpToSniHintAndCellularPrewarmAgeCap();
        System.out.println("ColgramCg18LocalStabilityTest PASS (" + checks + " assertions)");
    }

    private static void testSystemWideSessionIsolationFromReapAndCloseAll() throws Exception {
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.closeAllSystemWideSessions();
        List<Socket> sockets = new ArrayList<>();
        try {
            Socket cTg = new Socket();
            Socket uTg = new Socket();
            Socket cSys = new Socket();
            Socket uSys = new Socket();
            sockets.addAll(Arrays.asList(cTg, uTg, cSys, uSys));

            long t0 = 50_000L;
            ColgramDpiBypass.ActiveSession tgSess =
                    ColgramDpiBypass.registerActiveSessionAt(cTg, uTg, true, true, false, t0);
            ColgramDpiBypass.ActiveSession sysSess =
                    ColgramDpiBypass.registerActiveSessionAt(cSys, uSys, false, false, true, t0);

            tgSess.onClientTx(t0 + 100L);
            sysSess.onClientTx(t0 + 100L);

            check(ColgramDpiBypass.activeSessionCountForTest() == 1,
                    "TG session registered in ACTIVE_SESSIONS");
            check(ColgramDpiBypass.systemWideSessionCountForTest() == 1,
                    "System-Wide session isolated in SYSTEM_WIDE_SESSIONS");

            int reaped = ColgramDpiBypass.reapStaleSessionsAt(t0 + 30_000L, 12_000L, 0L);
            check(reaped == 1, "reapStaleSessionsAt must reap TG session only, got=" + reaped);
            check(cTg.isClosed() && uTg.isClosed(), "reaped TG sockets closed");
            check(!cSys.isClosed() && !uSys.isClosed(),
                    "System-Wide session MUST survive Telegram watchdog reap");
            check(ColgramDpiBypass.systemWideSessionCountForTest() == 1,
                    "SYSTEM_WIDE_SESSIONS untouched by Telegram reap");

            // Overflowing ACTIVE_SESSIONS (>160) must never evict SYSTEM_WIDE_SESSIONS
            for (int i = 0; i < ColgramDpiBypass.MAX_ACTIVE_SESSIONS + 5; i++) {
                Socket cs = new Socket();
                sockets.add(cs);
                ColgramDpiBypass.registerActiveSessionAt(cs, () -> {}, true, false, false, t0 + i);
            }
            check(ColgramDpiBypass.activeSessionCountForTest() <= ColgramDpiBypass.MAX_ACTIVE_SESSIONS,
                    "ACTIVE_SESSIONS capped at MAX_ACTIVE_SESSIONS");
            check(!cSys.isClosed() && ColgramDpiBypass.systemWideSessionCountForTest() == 1,
                    "ACTIVE_SESSIONS overflow eviction never touches SYSTEM_WIDE_SESSIONS");

            ColgramDpiBypass.closeAllActiveSessions();
            check(ColgramDpiBypass.activeSessionCountForTest() == 0,
                    "closeAllActiveSessions clears ACTIVE_SESSIONS");
            check(!cSys.isClosed() && ColgramDpiBypass.systemWideSessionCountForTest() == 1,
                    "closeAllActiveSessions MUST NOT kill System-Wide VPN sessions");

            int sysClosed = ColgramDpiBypass.closeAllSystemWideSessions();
            check(sysClosed == 1 && ColgramDpiBypass.systemWideSessionCountForTest() == 0,
                    "closeAllSystemWideSessions cleanly closes isolated System-Wide sessions");
            check(cSys.isClosed() && uSys.isClosed(), "System-Wide sockets closed on VPN stop");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.closeAllSystemWideSessions();
            for (Socket s : sockets) {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void testStabilityRankingPrefersProvenZeroDropAndPreservesEqualTieBreak() {
        ColgramProxyManager.clearPoolsForTest();
        ColgramProxyChain.clearRelayStatsForTest();
        try {
            ColgramProxyChain.Relay fastFlaky = new ColgramProxyChain.Relay("198.51.100.1", 1080, true);
            fastFlaky.rttMs = 60;
            ColgramProxyChain.Relay provenMid = new ColgramProxyChain.Relay("198.51.100.2", 1080, true);
            provenMid.rttMs = 150;
            ColgramProxyChain.Relay unprovenSlow = new ColgramProxyChain.Relay("198.51.100.3", 1080, true);
            unprovenSlow.rttMs = 210;

            ColgramProxyManager.addRelayForTest(fastFlaky);
            ColgramProxyManager.addRelayForTest(provenMid);
            ColgramProxyManager.addRelayForTest(unprovenSlow);

            // Equal history (all 0): pure-RTT order preserved
            List<ColgramProxyChain.Relay> equalRank = ColgramProxyManager.getReachableRelays();
            check(equalRank.size() == 3
                            && "198.51.100.1".equals(equalRank.get(0).host)
                            && "198.51.100.2".equals(equalRank.get(1).host)
                            && "198.51.100.3".equals(equalRank.get(2).host),
                    "equal-history relays preserve pure-RTT ascending order: " + equalRank);

            // Record proven zero-drop success on 150ms relay and failure on 60ms relay
            ColgramProxyChain.recordRelaySuccess("198.51.100.2", 1080);
            ColgramProxyChain.recordRelaySuccess("198.51.100.2", 1080);
            ColgramProxyChain.recordRelayFailure("198.51.100.1", 1080);

            List<ColgramProxyChain.Relay> stabilityRank = ColgramProxyManager.getReachableRelays();
            check(stabilityRank.size() == 3
                            && "198.51.100.2".equals(stabilityRank.get(0).host)
                            && "198.51.100.3".equals(stabilityRank.get(1).host)
                            && "198.51.100.1".equals(stabilityRank.get(2).host),
                    "proven zero-drop relay must outrank unproven and flaky relays: " + stabilityRank);
        } finally {
            ColgramProxyManager.clearPoolsForTest();
            ColgramProxyChain.clearRelayStatsForTest();
        }
    }

    private static void testMultiStrikeStickyPinHysteresisAndCooldownPreservation() {
        ColgramDpiBypass.clearPinnedTelegramL3Relay();
        ColgramDpiBypass.clearConnectionFailureBackoff();
        ColgramProxyManager.clearPoolsForTest();
        ColgramProxyChain.clearRelayStatsForTest();
        try {
            // Unproven relay: 1 strike immediately penalizes
            ColgramDpiBypass.markRelayFailed("203.0.113.50", 1080);
            check(ColgramDpiBypass.isL3RelayPenalized("203.0.113.50", 1080),
                    "unproven relay must be penalized after 1 failure");

            // clearTransientCooldowns must NOT wipe active L3 relay penalties
            ColgramDpiBypass.clearTransientCooldowns();
            check(ColgramDpiBypass.isL3RelayPenalized("203.0.113.50", 1080),
                    "clearTransientCooldowns must preserve L3 relay penalty");

            // Proven relay: survives 1 and 2 failures, evicted on 3rd consecutive failure
            ColgramProxyChain.recordRelaySuccess("203.0.113.51", 1080);
            ColgramDpiBypass.markRelayFailed("203.0.113.51", 1080);
            check(!ColgramDpiBypass.isL3RelayPenalized("203.0.113.51", 1080),
                    "proven relay must NOT be penalized on 1st failure");
            ColgramDpiBypass.markRelayFailed("203.0.113.51", 1080);
            check(!ColgramDpiBypass.isL3RelayPenalized("203.0.113.51", 1080),
                    "proven relay must NOT be penalized on 2nd failure");

            // While activeStreams > 0 and fail window < 6s, 3rd strike keeps active relay alive
            ColgramProxyChain.recordRelayStreamDelta("203.0.113.51", 1080, 1);
            ColgramDpiBypass.markRelayFailed("203.0.113.51", 1080);
            check(!ColgramDpiBypass.isL3RelayPenalized("203.0.113.51", 1080),
                    "proven relay with live activeStreams and <6s fail window must not die prematurely");

            // Once activeStreams drops to 0, consecutive failure >= 3 evicts cleanly
            ColgramProxyChain.recordRelayStreamDelta("203.0.113.51", 1080, -1);
            ColgramDpiBypass.markRelayFailed("203.0.113.51", 1080);
            check(ColgramDpiBypass.isL3RelayPenalized("203.0.113.51", 1080),
                    "proven relay must be penalized once >=3 consecutive failures and 0 activeStreams");

            // Genuine network reset (clearConnectionFailureBackoff) clears L3 penalties
            ColgramDpiBypass.clearConnectionFailureBackoff();
            check(!ColgramDpiBypass.isL3RelayPenalized("203.0.113.51", 1080),
                    "clearConnectionFailureBackoff clears L3 penalties on genuine network reset");
        } finally {
            ColgramDpiBypass.clearPinnedTelegramL3Relay();
            ColgramDpiBypass.clearConnectionFailureBackoff();
            ColgramProxyManager.clearPoolsForTest();
            ColgramProxyChain.clearRelayStatsForTest();
        }
    }

    private static void serveQuickSocks5(ServerSocket ss, AtomicInteger hits, AtomicBoolean running, long extraDelayMs) {
        while (running.get() && !ss.isClosed()) {
            try {
                Socket s = ss.accept();
                if (!running.get() || ss.isClosed()) {
                    try { s.close(); } catch (Throwable ignored) {}
                    break;
                }
                hits.incrementAndGet();
                Thread worker = new Thread(() -> {
                    try (Socket sock = s) {
                        sock.setSoTimeout(2000);
                        InputStream in = sock.getInputStream();
                        OutputStream out = sock.getOutputStream();
                        byte[] greet = ColgramSocks5Codec.readFully(in, 3);
                        if (greet[0] != 5) return;
                        if (extraDelayMs > 0L) Thread.sleep(extraDelayMs);
                        out.write(new byte[]{5, 0});
                        out.flush();
                        byte[] head = ColgramSocks5Codec.readFully(in, 4);
                        int atyp = head[3] & 0xFF;
                        if (atyp == 1) ColgramSocks5Codec.readFully(in, 6);
                        else if (atyp == 3) {
                            int len = ColgramSocks5Codec.readByte(in) & 0xFF;
                            ColgramSocks5Codec.readFully(in, len + 2);
                        } else if (atyp == 4) ColgramSocks5Codec.readFully(in, 18);
                        out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 80});
                        out.flush();
                        Thread.sleep(200);
                    } catch (Throwable ignored) {}
                });
                worker.setDaemon(true);
                worker.start();
            } catch (Throwable ignored) {
                break;
            }
        }
    }

    private static void testSingleFlightPinningPreventsConcurrentScatter() throws Exception {
        ColgramDpiBypass.clearPinnedTelegramL3Relay();
        ColgramDpiBypass.clearConnectionFailureBackoff();
        ColgramProxyChain.clearRelayStatsForTest();

        ServerSocket ssA = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        ServerSocket ssB = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        AtomicInteger hitsA = new AtomicInteger(0);
        AtomicInteger hitsB = new AtomicInteger(0);
        AtomicBoolean running = new AtomicBoolean(true);

        Thread tA = new Thread(() -> serveQuickSocks5(ssA, hitsA, running, 140L));
        Thread tB = new Thread(() -> serveQuickSocks5(ssB, hitsB, running, 0L));
        tA.setDaemon(true);
        tB.setDaemon(true);
        tA.start();
        tB.start();
        try {
            ColgramProxyChain.Relay rA = new ColgramProxyChain.Relay("127.0.0.1", ssA.getLocalPort(), true);
            rA.rttMs = 30;
            ColgramProxyChain.Relay rB = new ColgramProxyChain.Relay("127.0.0.1", ssB.getLocalPort(), true);
            rB.rttMs = 35;
            List<ColgramProxyChain.Relay> relays = Arrays.asList(rA, rB);

            int threads = 4;
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicInteger successCount = new AtomicInteger(0);
            for (int i = 0; i < threads; i++) {
                final String dcIp = "149.154.167." + (50 + i);
                Thread t = new Thread(() -> {
                    try {
                        startGate.await(2, TimeUnit.SECONDS);
                        try (Socket s = ColgramDpiBypass.connectViaL3RelayCascade(dcIp, 443, 2500, null, relays)) {
                            if (s != null) successCount.incrementAndGet();
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        done.countDown();
                    }
                });
                t.setDaemon(true);
                t.start();
            }
            startGate.countDown();
            check(done.await(5, TimeUnit.SECONDS), "concurrent L3 dials must complete within 5s");
            check(successCount.get() == threads,
                    "all concurrent L3 dials must succeed via single-flight pin, got=" + successCount.get());
            check(hitsA.get() <= 1 && hitsB.get() == threads,
                    "single-flight pinning must route all " + threads + " sockets through winning relay B "
                            + "(hitsA=" + hitsA.get() + ", hitsB=" + hitsB.get() + ")");
            check(ColgramDpiBypass.pinnedTelegramL3RelayKeyForTest().endsWith(":" + ssB.getLocalPort()),
                    "pinned relay must match fast winner B");
        } finally {
            running.set(false);
            try { ssA.close(); } catch (Throwable ignored) {}
            try { ssB.close(); } catch (Throwable ignored) {}
            ColgramDpiBypass.clearPinnedTelegramL3Relay();
            ColgramDpiBypass.clearConnectionFailureBackoff();
            ColgramProxyChain.clearRelayStatsForTest();
        }
    }

    private static void testPipeViaL3RelayClientClosedFirstDoesNotPenalize() throws Exception {
        ColgramDpiBypass.clearPinnedTelegramL3Relay();
        ColgramDpiBypass.clearConnectionFailureBackoff();
        ColgramProxyChain.clearRelayStatsForTest();
        ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);

        Method pipeL3 = ColgramDpiBypass.class.getDeclaredMethod(
                "pipeViaL3Relay",
                Socket.class,
                Socket.class,
                ColgramDpiBypass.CallListener.class,
                long.class,
                byte[].class,
                int.class,
                boolean.class,
                boolean.class);
        pipeL3.setAccessible(true);

        try (ServerSocket clientListener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
             ServerSocket relayListener = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
             Socket clientEnd = new Socket("127.0.0.1", clientListener.getLocalPort());
             Socket clientProxySide = clientListener.accept();
             Socket relayDest = new Socket("127.0.0.1", relayListener.getLocalPort());
             Socket relayServerSide = relayListener.accept()) {

            ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay(
                    "198.51.100.77", relayListener.getLocalPort(), true);
            java.lang.reflect.Field labelMapField = ColgramDpiBypass.class.getDeclaredField("l3RelayLabelsBySocket");
            labelMapField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<Socket, String> labelMap = (java.util.Map<Socket, String>) labelMapField.get(null);
            labelMap.put(relayDest, relay.host + ":" + relay.port);

            byte[] init = new byte[64];
            Arrays.fill(init, (byte) 0x5A);
            pipeL3.invoke(null, clientProxySide, relayDest, null, 0L, init, init.length, true, true);

            // Client cancels immediately before relay answers
            clientEnd.close();
            // Drain C2S EOF on relay side and close cleanly
            relayServerSide.setSoTimeout(1000);
            try {
                byte[] buf = new byte[128];
                while (relayServerSide.getInputStream().read(buf) != -1) { /* drain */ }
            } catch (Throwable ignored) {}
            relayServerSide.close();

            // Allow worker finally block to finish
            long deadline = System.currentTimeMillis() + 2000L;
            while (System.currentTimeMillis() < deadline && ColgramDpiBypass.activeSessionCountForTest() > 0) {
                Thread.sleep(20L);
            }
            check(ColgramDpiBypass.l3RawMtprotoSilentStreakForTest() == 0,
                    "clientClosedFirst must NOT increment l3RawMtprotoSilentStreak");
            check(!ColgramDpiBypass.isL3RelayPenalized(relay.host, relay.port),
                    "clientClosedFirst must NOT penalize L3 relay");
        } finally {
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
            ColgramProxyChain.clearRelayStatsForTest();
        }
    }

    private static void testCellularConfirmedStrategyHysteresisRequiresThreeFailures() {
        int[] cellLadder = ColgramDpiBypass.activeLadderFor(true, true);
        int strat0 = cellLadder[0];
        try {
            ColgramDpiBypass.resetStrategyStateForTest(true, strat0);
            // Unconfirmed: 1st failure rotates immediately (discovery)
            ColgramDpiBypass.reportStrategyResultWithLadderForTest(strat0, false, 2, cellLadder);
            check(ColgramDpiBypass.cellularPreferredStrategyForTest() == cellLadder[1],
                    "unconfirmed discovery rotates after FAILS_BEFORE_SWITCH=1");

            // Confirm cellLadder[1]
            int confirmed = cellLadder[1];
            ColgramDpiBypass.reportStrategyResultWithLadderForTest(confirmed, true, 2, cellLadder);
            check(ColgramDpiBypass.cellularPreferredStrategyForTest() == confirmed,
                    "carried=true pins confirmed cellular strategy");

            // 1st and 2nd transient failures must NOT rotate confirmed cellular strategy
            ColgramDpiBypass.reportStrategyResultWithLadderForTest(confirmed, false, 2, cellLadder);
            check(ColgramDpiBypass.cellularPreferredStrategyForTest() == confirmed,
                    "confirmed cellular strategy survives 1 failure");
            ColgramDpiBypass.reportStrategyResultWithLadderForTest(confirmed, false, 2, cellLadder);
            check(ColgramDpiBypass.cellularPreferredStrategyForTest() == confirmed,
                    "confirmed cellular strategy survives 2 failures");

            // 3rd consecutive failure rotates
            ColgramDpiBypass.reportStrategyResultWithLadderForTest(confirmed, false, 2, cellLadder);
            check(ColgramDpiBypass.cellularPreferredStrategyForTest() == cellLadder[2],
                    "confirmed cellular strategy rotates on 3rd consecutive failure");
        } finally {
            ColgramDpiBypass.resetStrategyStateForTest(false, ColgramDpiBypass.STRATEGY_SPLIT_1);
        }
    }

    private static void testIpToSniHintAndCellularPrewarmAgeCap() throws Exception {
        ColgramDpiBypass.recordIpToSniHint("142.250.185.78", "www.youtube.com");
        check("www.youtube.com".equals(ColgramDpiBypass.lookupIpToSniHint("142.250.185.78")),
                "IP->SNI hint cache stores IPv4 literal -> SNI");
        ColgramDpiBypass.recordIpToSniHint("www.youtube.com", "bad.example");
        check(ColgramDpiBypass.lookupIpToSniHint("www.youtube.com") == null,
                "IP->SNI hint cache ignores non-IP keys");

        check(ColgramTelegramWsBridge.PREWARM_TTL_MS == 75_000L
                        && ColgramTelegramWsBridge.PREWARM_REFRESH_MS == 60_000L,
                "declared PREWARM_TTL_MS and PREWARM_REFRESH_MS preserved");

        ColgramTelegramWsBridge.setCellularNetwork(true);
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
             Socket clientSock = new Socket("127.0.0.1", ss.getLocalPort());
             Socket serverSock = ss.accept()) {
            ColgramTelegramWsBridge.WsSession dummy = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    clientSock, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            Class<?> poolCls = Class.forName("org.colgram.core.ColgramTelegramWsBridge$PrewarmedWsPool");
            java.lang.reflect.Constructor<?> poolCtor = poolCls.getDeclaredConstructor();
            poolCtor.setAccessible(true);
            Object pool = poolCtor.newInstance();
            Method curGenM = poolCls.getDeclaredMethod("currentGeneration");
            curGenM.setAccessible(true);
            long gen = (Long) curGenM.invoke(pool);

            Class<?> entryCls = Class.forName("org.colgram.core.ColgramTelegramWsBridge$PrewarmedEntry");
            java.lang.reflect.Constructor<?> entryCtor = entryCls.getDeclaredConstructor(
                    ColgramTelegramWsBridge.WsSession.class, long.class, long.class, boolean.class, int.class);
            entryCtor.setAccessible(true);
            Method usableM = poolCls.getDeclaredMethod("isPrewarmUsable", entryCls, long.class);
            usableM.setAccessible(true);

            long now = 200_000L;
            Object fresh = entryCtor.newInstance(dummy, now - 10_000L, gen, false, 2);
            Object staleCell = entryCtor.newInstance(dummy, now - 95_000L, gen, false, 2);
            check((Boolean) usableM.invoke(pool, fresh, now), "10s prewarmed WSS usable on cellular");
            check(!(Boolean) usableM.invoke(pool, staleCell, now),
                    "95s prewarmed WSS expired on cellular (>90s CG30 CELLULAR_PREWARM_TTL_MS)");
            dummy.close();
        } finally {
            ColgramTelegramWsBridge.setCellularNetwork(false);
        }
    }
}
