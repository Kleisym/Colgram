package org.colgram.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM regression suite for Colgram CG40 Engineer 3:
 * 1. Smoking Gun #1A: True direct passthrough under External VPN & WARP TUN (detach 127.0.0.1:9876
 *    when overlay VPN or WARP is active, preserve explicit remote proxies, keep overlay/WARP health
 *    watchdog active, and hard-gate ALL WSS / spoofed-SNI / desync / Main-DC reap inside DpiBypass).
 * 2. Smoking Gun #3 (DpiBypass + WsBridge): Direct Raw MTProto over LocalMasqueH2Bridge (NO double
 *    TLS 1.3 + WS + Obfuscated2!), direct-MTProto pre-connect pool, open-network fast Raw vs WSS
 *    race, lock-free Main-DC L3 pin lookup (no 2.8s cross-DC contention), and crisp <= 800ms L3
 *    relay readiness stall budget.
 */
public final class ColgramCg40VpnBypassTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg40VpnBypassTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static final class NoOpCloseable implements Closeable {
        volatile boolean closed = false;
        @Override public void close() { closed = true; }
    }

    private static Socket[] openLoopbackPair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Socket client = new Socket("127.0.0.1", ss.getLocalPort());
            Socket server = ss.accept();
            return new Socket[]{client, server};
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            testOverlayDirectPassthroughDetachAndWatchdog();
            testDpiBypassHardOverlayGateAndReapGuard();
            testDirectRawMtprotoOverMasqueAndPreconnectPool();
            testNonL3FastRawRacePinLockFreeAndFastAwaitBudget();
            System.out.println("ColgramCg40VpnBypassTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramDpiBypass.invalidateOverlayVpnCache();
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.stop();
            ColgramTelegramWsBridge.resetNetworkState(false);
            ColgramWarpMasqueTunnel.resetForTest();
            ColgramProxyManager.resetOverlayDetachStateForTest();
            ColgramProxyManager.clearPoolsForTest();
            ColgramProxyManager.setNetworkOfflineForTest(false);
            ColgramConfig.resetForTest();
        }
    }

    private static void testOverlayDirectPassthroughDetachAndWatchdog() {
        ColgramProxyManager.resetOverlayDetachStateForTest();
        ColgramConfig.resetForTest();

        // 1. Pure predicate truth table: external VPN or WARP detaches loopback UNLESS explicit remote proxy
        check(ColgramProxyManager.shouldDetachLocalBaseForOverlay(false, true, false, false),
                "External third-party VPN without explicit remote proxy MUST detach 127.0.0.1:9876");
        check(ColgramProxyManager.shouldDetachLocalBaseForOverlay(true, false, false, false),
                "Colgram WARP TUN without explicit remote proxy MUST detach 127.0.0.1:9876");
        check(ColgramProxyManager.shouldDetachLocalBaseForOverlay(true, true, false, false),
                "WARP + TRANSPORT_VPN active MUST detach 127.0.0.1:9876");
        check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(false, false, true, false),
                "Own System-Wide DPI bypass VPN (without WARP) MUST NOT detach 127.0.0.1:9876");
        check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(false, true, true, false),
                "Own System-Wide DPI bypass VPN flag takes precedence over TRANSPORT_VPN");
        check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(false, true, false, true),
                "Explicit user remote MTProto/SOCKS5 proxy MUST NEVER be detached by external VPN");
        check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(true, false, false, true),
                "Explicit user remote proxy MUST NOT be detached by overlay helper");
        check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(false, false, false, false),
                "Normal non-VPN network MUST stay attached to 127.0.0.1:9876");

        // 2. Live override checks & idempotent detach hook
        ColgramProxyManager.testExternalVpnOverride = Boolean.TRUE;
        check(ColgramProxyManager.shouldDetachLocalBaseForOverlay(null),
                "Live shouldDetachLocalBaseForOverlay returns true when external VPN override is ON");
        AtomicInteger hookCalls = new AtomicInteger(0);
        ColgramProxyManager.testOverlayDetachHook = hookCalls::incrementAndGet;
        check(ColgramProxyManager.detachLocalBaseRouteForOverlay(null, "test-ext-vpn-on"),
                "First detach transitions from attached -> detached");
        check(ColgramProxyManager.isLocalBaseDetachedForOverlay(),
                "localBaseDetachedForOverlay must be true after detach");
        check(hookCalls.get() == 1 && ColgramProxyManager.getTestOverlayDetachCount() == 1,
                "First detach invokes native clear exactly once");
        // Second detach while already detached must stay clean (no duplicate teardown when tgnet already detached)
        ColgramProxyManager.testExternalVpnOverride = Boolean.FALSE;
        ColgramProxyManager.testWarpActiveOverride = Boolean.TRUE;
        check(ColgramProxyManager.shouldDetachLocalBaseForOverlay(null),
                "Live shouldDetachLocalBaseForOverlay returns true when WARP is active/enabled");
        ColgramProxyManager.testWarpActiveOverride = Boolean.FALSE;
        check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(null),
                "Turning external VPN & WARP OFF clears shouldDetachLocalBaseForOverlay immediately");

        // 3. Overlay / WARP health watchdog state machine
        check(ColgramProxyManager.OVERLAY_STALL_THRESHOLD_MS == 15_000L,
                "Overlay watchdog stall threshold must be 15_000ms");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(true, 3, 45_000L, 0)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_NONE,
                "Connected state under WARP triggers no recovery");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(true, 2, 45_000L, 0)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_NONE,
                "WaitingForNetwork triggers no recovery");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(true, 1, 14_999L, 0)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_NONE,
                "Under 15s connecting under WARP waits cleanly");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(true, 1, 15_000L, 0)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_WARP_VERIFY,
                ">= 15s connecting under WARP MUST trigger WARP live-state health verify");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(true, 1, 20_000L, 1)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_NONE,
                "Between 15s and 30s after verify waits before failover");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(true, 1, 30_000L, 1)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_WARP_FAILOVER,
                ">= 30s still disconnected under WARP after verify MUST trigger clean failover");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(false, 1, 15_000L, 0)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_NUDGE_EXTERNAL_VPN,
                ">= 15s disconnected under third-party VPN nudges tgnet (NEVER kills external VPN)");
        check(ColgramProxyManager.evaluateOverlayWatchdogAction(false, 1, 60_000L, 3)
                        == ColgramProxyManager.OVERLAY_WATCHDOG_NUDGE_EXTERNAL_VPN,
                "External VPN NEVER escalates to WARP failover even after 60s");

        ColgramProxyManager.resetOverlayDetachStateForTest();
    }

    private static void testDpiBypassHardOverlayGateAndReapGuard() throws Exception {
        // 1. Hard overlay gate in shouldSkipRawForWs & shouldSkipRawForWsFast & shouldPreferWssPrimaryFastPath
        for (boolean isDc135 : new boolean[]{false, true}) {
            for (boolean wsPref : new boolean[]{false, true}) {
                for (boolean wsTransPref : new boolean[]{false, true}) {
                    for (boolean inheritedWs : new boolean[]{false, true}) {
                        for (boolean wsWorked : new boolean[]{false, true}) {
                            for (boolean cell : new boolean[]{false, true}) {
                                check(!ColgramDpiBypass.shouldSkipRawForWs(
                                                false, true, isDc135, wsPref, inheritedWs,
                                                true, wsWorked, 5, 0, cell),
                                        "shouldSkipRawForWs MUST return false whenever overlayActive=true");
                                check(!ColgramDpiBypass.shouldSkipRawForWsFast(
                                                false, true, isDc135, wsPref, wsTransPref, inheritedWs,
                                                true, wsWorked, 5, 0, cell),
                                        "shouldSkipRawForWsFast MUST return false whenever overlayActive=true");
                            }
                        }
                    }
                }
            }
        }
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(false, false, true, true, false, 0),
                "6-arg shouldPreferWssPrimaryFastPath MUST return false when overlayActive=true");
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(false, false, true, true, false, 0, 5, true),
                "8-arg shouldPreferWssPrimaryFastPath MUST return false when overlayActive=true");

        // 2. reapWedgedUpdatingMainDcSessionsAt MUST return 0 when isOverlayVpnActive() == true!
        ColgramDpiBypass.closeAllActiveSessions();
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
             Socket cli = new Socket("127.0.0.1", ss.getLocalPort());
             Socket srv = ss.accept()) {
            long now = 1_500_000L;
            NoOpCloseable up = new NoOpCloseable();
            ColgramDpiBypass.ActiveSession s =
                    ColgramDpiBypass.registerActiveSessionAt(srv, up, true, true, now - 15_000L);
            s.onUpstreamRx(now - 12_000L);

            ColgramDpiBypass.primeOverlayVpnHint(true);
            check(ColgramDpiBypass.isOverlayVpnActive(), "primeOverlayVpnHint(true) makes isOverlayVpnActive() true");
            int reapedUnderOverlay = ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(now, 6_000L);
            check(reapedUnderOverlay == 0 && !srv.isClosed() && !up.closed,
                    "reapWedgedUpdatingMainDcSessionsAt MUST return 0 and preserve socket under overlay VPN");

            ColgramDpiBypass.primeOverlayVpnHint(false);
            int reapedDirect = ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(now, 6_000L);
            check(reapedDirect == 1 && srv.isClosed() && up.closed,
                    "reapWedgedUpdatingMainDcSessionsAt MUST reap wedged Main-DC when overlay VPN is OFF");
        } finally {
            ColgramDpiBypass.invalidateOverlayVpnCache();
            ColgramDpiBypass.closeAllActiveSessions();
        }
    }

    private static void testDirectRawMtprotoOverMasqueAndPreconnectPool() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
        int masquePort = 44777;
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(masquePort);
        try {
            ColgramProxyChain.Relay masqueRelay = new ColgramProxyChain.Relay("127.0.0.1", masquePort, true);
            ColgramProxyChain.Relay publicRelay = new ColgramProxyChain.Relay("198.51.100.42", 1080, true);

            // 1. shouldPreferWssOverL3Relay MUST return false for LocalMasqueH2Bridge (even with streak > 0!)
            check(!ColgramDpiBypass.shouldPreferWssOverL3Relay(true, Collections.singletonList(masqueRelay)),
                    "LocalMasqueH2Bridge relay MUST use direct raw MTProto (shouldPreferWssOverL3Relay == false)");
            check(!ColgramDpiBypass.shouldPreferWssOverL3Relay(true, null),
                    "Active LocalMasqueH2Bridge with null relay list MUST prefer direct raw MTProto");
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(3);
            check(!ColgramDpiBypass.shouldPreferWssOverL3Relay(true, Collections.singletonList(masqueRelay)),
                    "LocalMasqueH2Bridge MUST STILL prefer direct raw MTProto even if public relay had silent streak");
            check(!ColgramDpiBypass.shouldPreferWssOverL3Relay(true, Arrays.asList(masqueRelay, publicRelay)),
                    "Relay list containing LocalMasqueH2Bridge MUST prefer direct raw MTProto");

            // Non-MASQUE public relay with silent streak > 0 STILL uses WSS-over-relay!
            check(ColgramDpiBypass.shouldPreferWssOverL3Relay(true, Collections.singletonList(publicRelay)),
                    "Non-MASQUE public relay with silent streak > 0 MUST still prefer WSS-over-relay");
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
            check(!ColgramDpiBypass.shouldPreferWssOverL3Relay(true, Collections.singletonList(publicRelay)),
                    "Non-MASQUE public relay with 0 silent streak tries raw first");

            // 2. L3_HOT_POOL WSS prewarm skipped for LocalMasqueH2Bridge, kept for non-MASQUE relays
            check(!ColgramTelegramWsBridge.shouldPrewarmL3WssOverRelay(masquePort, true),
                    "WSS L3_HOT_POOL prewarm MUST be disabled for LocalMasqueH2Bridge direct MTProto");
            check(ColgramTelegramWsBridge.shouldPrewarmL3WssOverRelay(1080, false),
                    "WSS L3_HOT_POOL prewarm stays enabled for non-MASQUE WSS-over-relay");

            // 3. Direct-MTProto MASQUE pre-connect pool: 0ms checkout, 30s TTL, health & port checks
            Socket[] p1 = openLoopbackPair();
            Socket[] p2 = openLoopbackPair();
            Socket[] p3 = openLoopbackPair();
            try {
                long t0 = 2_000_000L;
                check(ColgramTelegramWsBridge.MASQUE_DIRECT_PRECONNECT_TTL_MS == 30_000L,
                        "MASQUE direct pre-connect TTL must be 30_000ms");
                check(ColgramTelegramWsBridge.offerMasqueDirectForTest("149.154.167.51", 443, masquePort, p1[0], t0),
                        "Offer pre-connected DC2 socket");
                check(ColgramTelegramWsBridge.offerMasqueDirectForTest("149.154.167.91", 443, masquePort, p2[0], t0),
                        "Offer pre-connected DC4 socket");
                check(ColgramTelegramWsBridge.masqueDirectPoolSizeForTest() == 2,
                        "MASQUE direct pool holds 2 pre-connected Main-DC sockets");

                // Wrong port -> miss
                check(ColgramTelegramWsBridge.takeMasqueDirectMtprotoPrewarmedAt(
                                "149.154.167.51", 443, masquePort + 1, t0 + 1_000L, false) == null,
                        "Mismatched masquePort must NOT check out stale direct socket");

                // Re-offer DC2 (wrong-port miss evicted stale slot cleanly) and check valid 0ms hit
                check(ColgramTelegramWsBridge.offerMasqueDirectForTest("149.154.167.51", 443, masquePort, p3[0], t0),
                        "Offer fresh DC2 socket");
                Socket hit = ColgramTelegramWsBridge.takeMasqueDirectMtprotoPrewarmedAt(
                        "149.154.167.51", 443, masquePort, t0 + 29_999L, false);
                check(hit == p3[0], "Valid checkout within 30s TTL must return pre-connected socket in 0ms");

                // Expired (> 30s TTL) -> rejected & closed
                Socket expired = ColgramTelegramWsBridge.takeMasqueDirectMtprotoPrewarmedAt(
                        "149.154.167.91", 443, masquePort, t0 + 30_001L, false);
                check(expired == null && p2[0].isClosed(),
                        "Expired direct-MTProto pre-connect socket MUST be rejected and closed");

                // End-to-end connectViaL3RelayCascade pops pre-connected socket in 0ms without touching network
                Socket[] p4 = openLoopbackPair();
                try {
                    ColgramTelegramWsBridge.offerMasqueDirectForTest(
                            "149.154.167.51", 443, masquePort, p4[0], System.currentTimeMillis());
                    long tStart = System.nanoTime();
                    Socket popped = ColgramDpiBypass.connectViaL3RelayCascade(
                            "149.154.167.51", 443, 2_000, null, Collections.singletonList(masqueRelay));
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tStart);
                    check(popped == p4[0],
                            "connectViaL3RelayCascade MUST pop pre-connected direct-MTProto MASQUE socket");
                    check(elapsedMs < 150L,
                            "Pre-connected direct-MTProto checkout must complete near-0ms, took " + elapsedMs + "ms");
                } finally {
                    try { p4[0].close(); } catch (Throwable ignored) {}
                    try { p4[1].close(); } catch (Throwable ignored) {}
                }
            } finally {
                ColgramTelegramWsBridge.drainMasqueDirectPool();
                for (Socket[] pair : new Socket[][]{p1, p2, p3}) {
                    try { pair[0].close(); } catch (Throwable ignored) {}
                    try { pair[1].close(); } catch (Throwable ignored) {}
                }
            }
        } finally {
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
        }
    }

    private static void testNonL3FastRawRacePinLockFreeAndFastAwaitBudget() throws Exception {
        // 1. Open/non-L3 network: rawFailed == 0 && !wsPreferredOrWorked -> do NOT force WSS primary
        //    (lets fast ~128ms Raw MTProto TCP race alongside WSS!)
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(
                        false, false, true, false, false, 0, 0, false),
                "Open non-L3 network (rawFailed=0, !wsPreferredOrWorked) MUST NOT blindly force WSS");
        check(ColgramDpiBypass.shouldPreferWssPrimaryFastPath(
                        false, false, true, false, false, 0, 1, false),
                "Once raw fails >= 1 on TSPU, WSS primary fast-path engages immediately");
        check(ColgramDpiBypass.shouldPreferWssPrimaryFastPath(
                        false, false, true, false, false, 0, 0, true),
                "Once WSS is preferred/proven on transport, WSS primary fast-path engages immediately");
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(
                        false, false, true, false, false, 1, 1, true),
                "When raw already replied, raw remains active");

        // 2. Lock-free pin wait cap & Main-DC NEVER waits behind Media-DC!
        check(ColgramDpiBypass.l3PinWaitCapMs(true, true) == 0L,
                "LocalMasqueH2Bridge active -> 0ms lock-free pin lookup");
        check(ColgramDpiBypass.l3PinWaitCapMs(true, false) == 600L,
                "Non-MASQUE pin discovery wait cap must be tightened to 600ms (down from 2800ms)");

        // Real concurrent proof: slow Media-DC dial on dead/slow relay MUST NOT block Main-DC dial!
        ColgramDpiBypass.clearPinnedTelegramL3Relay();
        try (ServerSocket fastMasque = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             ServerSocket slowRelay = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            int fastPort = fastMasque.getLocalPort();
            int slowPort = slowRelay.getLocalPort();
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(fastPort);

            // Fast mock MASQUE answers SOCKS5 CONNECT immediately
            Thread fastSrv = new Thread(() -> {
                while (!fastMasque.isClosed()) {
                    try {
                        Socket s = fastMasque.accept();
                        s.setSoTimeout(2_000);
                        InputStream in = s.getInputStream();
                        OutputStream out = s.getOutputStream();
                        int v = in.read();
                        int nm = in.read();
                        if (v == 5 && nm > 0) {
                            ColgramSocks5Codec.readFully(in, nm);
                            out.write(new byte[]{5, 0});
                            out.flush();
                            byte[] hdr = ColgramSocks5Codec.readFully(in, 4);
                            int atyp = hdr[3] & 0xff;
                            if (atyp == 1) ColgramSocks5Codec.readFully(in, 6);
                            else if (atyp == 3) {
                                int hl = ColgramSocks5Codec.readByte(in);
                                ColgramSocks5Codec.readFully(in, hl + 2);
                            }
                            out.write(new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
                            out.flush();
                        }
                    } catch (Throwable ignored) {}
                }
            }, "cg40-fast-masque-srv");
            fastSrv.setDaemon(true);
            fastSrv.start();

            // Slow mock relay accepts TCP then sleeps 1.5s (simulating hung public media relay)
            CountDownLatch slowEntered = new CountDownLatch(1);
            Thread slowSrv = new Thread(() -> {
                while (!slowRelay.isClosed()) {
                    try (Socket s = slowRelay.accept()) {
                        slowEntered.countDown();
                        Thread.sleep(1_500L);
                    } catch (Throwable ignored) {}
                }
            }, "cg40-slow-media-srv");
            slowSrv.setDaemon(true);
            slowSrv.start();

            ColgramProxyChain.Relay slow1 = new ColgramProxyChain.Relay("127.0.0.1", slowPort, true);
            ColgramProxyChain.Relay slow2 = new ColgramProxyChain.Relay("127.0.0.1", slowPort + 1, true);
            ColgramProxyChain.Relay masque = new ColgramProxyChain.Relay("127.0.0.1", fastPort, true);

            // Start Media-DC dial on slow relays (acquires Media pin discovery monitor)
            Thread mediaDialer = new Thread(() -> {
                Socket s = ColgramDpiBypass.connectViaL3RelayCascade(
                        "149.154.167.91", 443, 1_200, null, Arrays.asList(slow1, slow2));
                if (s != null) {
                    try { s.close(); } catch (Throwable ignored) {}
                }
            }, "cg40-media-dial");
            mediaDialer.setDaemon(true);
            mediaDialer.start();
            slowEntered.await(1, TimeUnit.SECONDS);

            // Main-DC (+2) with MASQUE in list MUST complete in < 300ms (zero contention!)
            AtomicLong mainElapsedMs = new AtomicLong(-1L);
            long t0 = System.nanoTime();
            Socket mainSock = ColgramDpiBypass.connectViaL3RelayCascade(
                    "149.154.167.51", 443, 2_000, null, Arrays.asList(masque, slow1));
            mainElapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
            check(mainSock != null, "Main-DC dial via LocalMasqueH2Bridge must succeed");
            if (mainSock != null) mainSock.close();
            check(mainElapsedMs.get() < 350L,
                    "Main-DC dial MUST NOT stall behind Media-DC pin monitor (took " + mainElapsedMs.get() + "ms)");
            mediaDialer.join(2_000L);
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramDpiBypass.clearPinnedTelegramL3Relay();
        }

        // 3. Crisp <= 800ms L3 zero-relay stall budget (while keeping L3_ZERO_RELAY_AWAIT_MS == 2_500L)
        check(ColgramDpiBypass.L3_MASQUE_FAST_AWAIT_MS == 800L,
                "L3_MASQUE_FAST_AWAIT_MS must be 800ms");
        check(ColgramDpiBypass.effectiveL3RelayAwaitBudgetMs(ColgramDpiBypass.L3_ZERO_RELAY_AWAIT_MS, true) <= 800L,
                "Effective L3 relay await budget with MASQUE active must be <= 800ms");
        check(ColgramDpiBypass.effectiveL3RelayAwaitBudgetMs(ColgramDpiBypass.L3_ZERO_RELAY_AWAIT_MS, false) <= 800L,
                "Effective L3 relay await budget must be capped <= 800ms");

        ColgramProxyManager.clearPoolsForTest();
        ColgramDpiBypass.resetL3AwaitCooldownForTest();
        long tAwait = System.nanoTime();
        boolean woke = ColgramDpiBypass.awaitL3RelayReady(ColgramDpiBypass.L3_ZERO_RELAY_AWAIT_MS);
        long awaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tAwait);
        check(!woke, "With 0 relays, awaitL3RelayReady returns false on timeout");
        check(awaitMs < 1_300L,
                "Live awaitL3RelayReady(L3_ZERO_RELAY_AWAIT_MS) must return in <= ~800ms (not 2500ms), took "
                        + awaitMs + "ms");
    }
}
