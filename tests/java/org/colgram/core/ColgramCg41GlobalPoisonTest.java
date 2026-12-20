package org.colgram.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM regression suite for CG41 Engineer 1:
 * Startup crash fixes, thread-safety hardening, and elimination of ALL 3 global
 * chat/channel poisoning bugs + P1 amplifiers across ColgramProxyManager,
 * ColgramDpiBypass, ColgramTelegramWsBridge, ColgramRouteEpoch, and ColgramCallSocksTunnel.
 */
public final class ColgramCg41GlobalPoisonTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg41GlobalPoisonTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static final class NoOpCloseable implements Closeable {
        volatile boolean closed = false;
        @Override public void close() { closed = true; }
    }

    private static Socket[] openLoopbackPair() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Socket cli = new Socket("127.0.0.1", ss.getLocalPort());
            Socket srv = ss.accept();
            return new Socket[]{cli, srv};
        }
    }

    private static byte[] buildObfuscated2Init(int signedDcId) throws Exception {
        byte[] init = new byte[64];
        new SecureRandom().nextBytes(init);
        if (init[0] == (byte) 0xEF) init[0] = 0x11;
        init[56] = (byte) 0xEE;
        init[57] = (byte) 0xEE;
        init[58] = (byte) 0xEE;
        init[59] = (byte) 0xEE;
        init[60] = (byte) (signedDcId & 0xFF);
        init[61] = (byte) ((signedDcId >> 8) & 0xFF);
        byte[] key = new byte[32];
        byte[] iv = new byte[16];
        System.arraycopy(init, 8, key, 0, 32);
        System.arraycopy(init, 40, iv, 0, 16);
        javax.crypto.Cipher aes = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding");
        aes.init(javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.IvParameterSpec(iv));
        byte[] encrypted = aes.doFinal(init);
        System.arraycopy(encrypted, 56, init, 56, 8);
        return init;
    }

    private static void testRouteEpochNonBlocking() throws Exception {
        long e1 = ColgramRouteEpoch.next();
        CountDownLatch insideAction = new CountDownLatch(1);
        CountDownLatch releaseAction = new CountDownLatch(1);
        AtomicBoolean actionRan = new AtomicBoolean(false);

        Thread blockingWorker = new Thread(() -> {
            boolean ok = ColgramRouteEpoch.runIfCurrent(e1, () -> {
                actionRan.set(true);
                insideAction.countDown();
                try {
                    releaseAction.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            check(ok, "runIfCurrent must return true for matching token");
        }, "cg41-epoch-blocker");
        blockingWorker.start();
        check(insideAction.await(2, TimeUnit.SECONDS), "Worker must enter runIfCurrent action");

        // UI thread calling next()/snapshot()/isCurrent() MUST NOT block on runIfCurrent's action!
        long t0 = System.nanoTime();
        long e2 = ColgramRouteEpoch.next();
        long snap = ColgramRouteEpoch.snapshot();
        boolean stale = ColgramRouteEpoch.isCurrent(e1);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        releaseAction.countDown();
        blockingWorker.join(2_000L);

        check(actionRan.get(), "Action must have executed");
        check(e2 > e1 && snap == e2 && !stale, "Epoch must advance atomically while runIfCurrent is executing");
        check(elapsedMs < 200L, "ColgramRouteEpoch.next() MUST NOT lock-invert behind runIfCurrent, took " + elapsedMs + "ms");
    }

    private static void testCallSocksNullSafePasswordAndStatus() throws Exception {
        check("unavailable".equals(ColgramCallSocksTunnel.systemDpiStatus(null)),
                "systemDpiStatus(null) must safely return unavailable");

        // Null password with non-null user MUST NOT throw NullPointerException
        try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            AtomicReference<Throwable> srvErr = new AtomicReference<>();
            AtomicReference<String> seenUser = new AtomicReference<>();
            AtomicInteger seenPassLen = new AtomicInteger(-1);
            Thread srv = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    int v = in.read();
                    int nm = in.read();
                    int m = in.read();
                    if (v != 5 || nm != 1 || m != 2) throw new IOException("bad greeting");
                    out.write(new byte[]{5, 2});
                    out.flush();
                    int av = in.read();
                    int ulen = in.read();
                    byte[] ub = in.readNBytes(ulen);
                    int plen = in.read();
                    byte[] pb = in.readNBytes(plen);
                    if (av != 1) throw new IOException("bad auth version");
                    seenUser.set(new String(ub, StandardCharsets.UTF_8));
                    seenPassLen.set(pb.length);
                    out.write(new byte[]{1, 0});
                    out.flush();
                } catch (Throwable t) {
                    srvErr.set(t);
                }
            }, "cg41-socks-auth-mock");
            srv.start();
            try (Socket cli = new Socket("127.0.0.1", ss.getLocalPort())) {
                cli.setSoTimeout(2_000);
                ColgramCallSocksTunnel.probeAuthentication(cli, "alice", null);
            }
            srv.join(2_000L);
            check(srvErr.get() == null, "Mock SOCKS5 auth server error: " + srvErr.get());
            check("alice".equals(seenUser.get()) && seenPassLen.get() == 0,
                    "Null password must encode cleanly as 0-length UTF-8 secret without NPE");
        }
    }

    private static void testProxyManagerConcurrencyWarpDeadlockAndSelfWarpStop() throws Exception {
        // 1. Scheduler sized to 3 threads
        check(ColgramProxyManager.schedulerCorePoolSizeForTest() >= 3,
                "ColgramProxyManager scheduler must have >= 3 threads, got "
                        + ColgramProxyManager.schedulerCorePoolSizeForTest());

        // 2. Concurrent verifiedPool read/write stress test (zero CME / IOOBE)
        ColgramProxyManager.clearPoolsForTest();
        AtomicReference<Throwable> stressErr = new AtomicReference<>();
        AtomicBoolean stop = new AtomicBoolean(false);
        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < 400 && !stop.get(); i++) {
                    String secret = (i % 2 == 0) ? "ee0102030405060708090a0b0c0d0e0f106578616d706c652e636f6d" : "";
                    ColgramProxyManager.ProxyItem item =
                            new ColgramProxyManager.ProxyItem("198.51.100." + ((i % 200) + 1), 443 + (i % 50), secret, i % 2);
                    item.pingMs = (i % 3 == 0) ? -2 : -1;
                    item.tcpMs = item.pingMs;
                    ColgramProxyManager.addPoolItemForTest(item);
                    if (i % 40 == 39) {
                        ColgramProxyManager.clearPoolsForTest();
                    }
                }
            } catch (Throwable t) {
                stressErr.compareAndSet(null, t);
            }
        }, "cg41-pool-writer");
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            Thread reader = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        ColgramProxyManager.getVerifiedPool();
                        ColgramProxyManager.getAliveCount();
                        ColgramProxyManager.getDeadCount();
                        ColgramProxyManager.getUncheckedCount();
                        ColgramProxyManager.getChainedCount();
                        ColgramProxyManager.getFakeTlsCount();
                        ColgramProxyManager.getPoolSize();
                    }
                } catch (Throwable t) {
                    stressErr.compareAndSet(null, t);
                }
            }, "cg41-pool-reader-" + r);
            readers.add(reader);
            reader.start();
        }
        writer.start();
        writer.join(5_000L);
        stop.set(true);
        for (Thread reader : readers) reader.join(2_000L);
        ColgramProxyManager.clearPoolsForTest();
        check(stressErr.get() == null,
                "Concurrent verifiedPool reads/writes MUST never throw CME/IOOBE: " + stressErr.get());

        // 3. P1 #11: isWarpEnabled()==true with WARP TUN DOWN must NOT detach local base route
        ColgramProxyManager.resetOverlayDetachStateForTest();
        ColgramConfig.resetForTest();
        try {
            ColgramConfig.setWarpEnabled(true);
            check(!ColgramProxyManager.shouldDetachLocalBaseForOverlay(null),
                    "isWarpEnabled()==true while WARP TUN is DOWN MUST NOT detach local base route");
        } finally {
            ColgramConfig.resetForTest();
            ColgramProxyManager.resetOverlayDetachStateForTest();
        }

        // 4. P1 #13: Self-initiated WARP stop suppresses overlay epoch invalidation for active proxy selection
        check(ColgramProxyManager.shouldSuppressNetworkEpochBumpForSelfWarpStop(
                        "overlay transport changed", 42L, 42L, 10_000L, 9_500L),
                "Matching active selection within 5s self-WARP-stop window must suppress epoch bump");
        check(ColgramProxyManager.shouldSuppressNetworkEpochBumpForSelfWarpStop(
                        "overlay transport changed:lost", 42L, 42L, 10_000L, 10_000L),
                "Callback overlay transport changed:lost within window must also suppress epoch bump");
        check(!ColgramProxyManager.shouldSuppressNetworkEpochBumpForSelfWarpStop(
                        "cellular transport changed", 42L, 42L, 10_000L, 9_500L),
                "Real cellular transport change MUST NOT be suppressed");
        check(!ColgramProxyManager.shouldSuppressNetworkEpochBumpForSelfWarpStop(
                        "overlay transport changed", 42L, 42L, 10_000L, 10_001L),
                "Expired suppression window MUST NOT suppress epoch bump");
        check(!ColgramProxyManager.shouldSuppressNetworkEpochBumpForSelfWarpStop(
                        "overlay transport changed", 43L, 42L, 10_000L, 9_500L),
                "Different selection routeEpoch MUST NOT be suppressed");
    }

    private static void testPoisoner1HandshakeAndPools() {
        // CG50 P0-3: HANDSHAKE_SLOTS == MAX_HANDSHAKE_POOL_THREADS (32/32 w/ 8 reserved for Main-DC)
        check(ColgramDpiBypass.maxHandshakePoolThreadsForTest() == 32,
                "MAX_HANDSHAKE_POOL_THREADS must be 32, got " + ColgramDpiBypass.maxHandshakePoolThreadsForTest());
        check(ColgramDpiBypass.handshakeSlotsCapForTest() == ColgramDpiBypass.maxHandshakePoolThreadsForTest(),
                "HANDSHAKE_SLOTS must equal MAX_HANDSHAKE_POOL_THREADS so accepted sockets aren't RST-stormed");

        // CG49: Right-sized bounded thread caps on WsBridge pools
        check(ColgramTelegramWsBridge.racePoolMaxThreadsForTest() == 24
                        && ColgramTelegramWsBridge.racePoolQueueCapacityForTest() == 64,
                "RACE_POOL must be 24 threads / 64 bounded queue");
        check(ColgramTelegramWsBridge.tcpRacePoolMaxThreadsForTest() == 36
                        && ColgramTelegramWsBridge.tcpRacePoolQueueCapacityForTest() == 64,
                "TCP_RACE_POOL must be 36 threads / 64 bounded queue");
        check(ColgramTelegramWsBridge.prewarmMediaPoolMaxThreadsForTest() == 6
                        && ColgramTelegramWsBridge.prewarmMediaPoolQueueCapacityForTest() == 32,
                "PREWARM_MEDIA_POOL must be 6 threads / 32 bounded queue");
        check(ColgramTelegramWsBridge.l3PrewarmPoolMaxThreadsForTest() == 6
                        && ColgramTelegramWsBridge.l3PrewarmPoolQueueCapacityForTest() == 16,
                "L3_PREWARM_POOL must be 6 threads / 16 bounded queue");
    }

    private static void testPoisoner2MasqueRecycleAndPreconnectGuard() throws Exception {
        // P0-2A: Media-DC / CDN / non-Main-DC targets are NOT Main-DC recycle triggers
        check(ColgramDpiBypass.isMainDcRecycleTarget("149.154.167.51", false), "DC2 Main-DC .51 is eligible");
        check(ColgramDpiBypass.isMainDcRecycleTarget("149.154.167.91", false), "DC4 Main-DC .91 is eligible");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("149.154.167.222", false), "Media-DC -2 .222 must NOT recycle carrier");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("149.154.167.92", false), "Ambiguous .92 must NOT recycle carrier");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("149.154.167.43", false), "Media-DC -4 .43 must NOT recycle carrier");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("91.108.56.131", false), "Media-DC -5 .131 must NOT recycle carrier");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("149.154.175.50", false), "DC1 .50 must NOT recycle carrier");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("91.108.56.130", false), "DC5 .130 must NOT recycle carrier");
        check(!ColgramDpiBypass.isMainDcRecycleTarget("149.154.167.51", true), "mediaTarget=true must NOT recycle carrier");

        AtomicInteger recycles = new AtomicInteger(0);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(44111);
        ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(Boolean.FALSE);
        ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
        ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(r -> recycles.incrementAndGet());
        try {
            ColgramDpiBypass.resetCarriageCounters();
            ColgramDpiBypass.resetLoopbackBridgeFailStreak();
            long now = 500_000L;

            // 10 Media-DC / non-Main-DC failures NEVER trigger carrier recycle!
            for (int i = 0; i < 10; i++) {
                check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(now + i * 100L, false),
                        "Media-DC/non-Main-DC failure must never trigger recycleCarrier");
            }
            check(recycles.get() == 0, "Media-DC fail burst must cause 0 carrier recycles");

            // Main-DC failures while Main-DC RX was recent (< 6s ago) NEVER trigger carrier recycle!
            ColgramDpiBypass.recordMainDcRxForTest(now - 2_000L);
            for (int i = 0; i < 5; i++) {
                check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(now + i * 100L, true),
                        "Main-DC fail while recent Main-DC RX (<6s) exists must NOT recycle carrier");
            }
            check(recycles.get() == 0, "Recent Main-DC RX must block carrier recycle");

            // Once Main-DC RX is stale (> 6s ago) and bridge is unhealthy, 2 Main-DC failures within 10s DO recycle carrier! (CG43/CG50)
            long staleNow = now + 10_000L;
            check(!ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(staleNow, true), "1st fail");
            check(ColgramDpiBypass.recordLoopbackBridgeDialFailureAt(staleNow + 500L, true),
                    "2nd Main-DC fail with stale RX (>6s) must trigger carrier recycle");
            check(recycles.get() == 1, "Expected exactly 1 carrier recycle, got " + recycles.get());
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeRecycleHookForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramWarpMasqueTunnel.resetUnhealthyRecycleCooldownForTest();
            ColgramDpiBypass.resetLoopbackBridgeFailStreak();
            ColgramDpiBypass.resetCarriageCounters();
        }

        // P0-2C: Raw-TCP MASQUE_DIRECT_POOL preconnect disabled (zero stale FIN'd sockets handed out)
        check(!ColgramTelegramWsBridge.MASQUE_DIRECT_PRECONNECT_ENABLED,
                "Idle unauth raw-TCP MASQUE_DIRECT_POOL preconnect must be disabled");
        Socket[] pair = openLoopbackPair();
        try {
            ColgramTelegramWsBridge.prewarmMasqueDirectMtprotoAsync(44111);
            check(ColgramTelegramWsBridge.masqueDirectPoolSizeForTest() == 0,
                    "prewarmMasqueDirectMtprotoAsync must not populate raw-TCP preconnect pool");
            ColgramTelegramWsBridge.offerMasqueDirectForTest("149.154.167.51", 443, 44111, pair[0], 1_000L);
            Socket popped = ColgramTelegramWsBridge.takeMasqueDirectMtprotoPrewarmedAt(
                    "149.154.167.51", 443, 44111, 1_500L, false);
            check(popped == null && pair[0].isClosed(),
                    "takeMasqueDirectMtprotoPrewarmedAt must return null and close any stale pooled socket");
        } finally {
            ColgramTelegramWsBridge.drainMasqueDirectPool();
            try { pair[0].close(); } catch (Throwable ignored) {}
            try { pair[1].close(); } catch (Throwable ignored) {}
        }
    }

    private static void testPoisoner3CoreDcNeverTripsSilentCircuit() {
        ColgramDpiBypass.clearNonWssEndpointsForTest();
        try {
            long t0 = 700_000L;
            String[] coreIps = {
                    "149.154.167.51", "149.154.167.91", "149.154.167.92",
                    "149.154.167.222", "149.154.175.50", "91.108.56.130"
            };
            for (String ip : coreIps) {
                for (int i = 0; i < 6; i++) {
                    check(!ColgramDpiBypass.recordSilentNonWssEndpointFailureAt(ip, 443, t0 + i * 500L),
                            "Core MTProto DC IP " + ip + " MUST NEVER trip SILENT_NON_WSS_CIRCUIT_OPEN");
                }
                check(!ColgramDpiBypass.isSilentNonWssEndpointTrippedAt(ip, 443, t0 + 3_000L),
                        "Core MTProto DC IP " + ip + " MUST NEVER report silent circuit tripped");
            }
            // Non-core dead DNS-TXT temp IP still trips cleanly after 3 failures
            check(!ColgramDpiBypass.recordSilentNonWssEndpointFailureAt("194.221.250.50", 443, t0), "temp 1");
            check(!ColgramDpiBypass.recordSilentNonWssEndpointFailureAt("194.221.250.50", 443, t0 + 1_000L), "temp 2");
            check(ColgramDpiBypass.recordSilentNonWssEndpointFailureAt("194.221.250.50", 443, t0 + 2_000L),
                    "Non-core dead temp IP 194.221.250.50 must still trip after 3 silent failures");
        } finally {
            ColgramDpiBypass.clearNonWssEndpointsForTest();
        }
    }

    private static void testReaperIdleGuardAndRemainingBypassFixes() throws Exception {
        // 1. P1-1 + #15: reapWedgedUpdatingMainDcSessionsAt NEVER kills healthy idle Main-DC sessions
        //    and DOES reap sessions wedged in writingUpstream past threshold.
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.primeOverlayVpnHint(false);
        Socket[] idlePair = openLoopbackPair();
        Socket[] freshTxPair = openLoopbackPair();
        Socket[] wedgedPair = openLoopbackPair();
        Socket[] wedgedWritePair = openLoopbackPair();
        Socket[] activeWritePair = openLoopbackPair();
        try {
            long now = 900_000L;
            NoOpCloseable upIdle = new NoOpCloseable();
            NoOpCloseable upFreshTx = new NoOpCloseable();
            NoOpCloseable upWedged = new NoOpCloseable();
            NoOpCloseable upWedgedWrite = new NoOpCloseable();
            NoOpCloseable upActiveWrite = new NoOpCloseable();

            ColgramDpiBypass.ActiveSession sIdle =
                    ColgramDpiBypass.registerActiveSessionAt(idlePair[1], upIdle, true, true, now - 20_000L);
            sIdle.onUpstreamRx(now - 12_000L); // Idle 12s, pendingReplySinceMs == 0!

            ColgramDpiBypass.ActiveSession sFreshTx =
                    ColgramDpiBypass.registerActiveSessionAt(freshTxPair[1], upFreshTx, true, true, now - 20_000L);
            sFreshTx.onUpstreamRx(now - 12_000L);
            sFreshTx.onClientTx(now - 2_000L); // Sent RPC only 2s ago (< 6s threshold)!

            ColgramDpiBypass.ActiveSession sWedged =
                    ColgramDpiBypass.registerActiveSessionAt(wedgedPair[1], upWedged, true, true, now - 30_000L);
            sWedged.onUpstreamRx(now - 26_000L);
            sWedged.onClientTx(now - 25_500L); // CG50: Unreplied TX >= 25s non-stalled ceiling!

            ColgramDpiBypass.ActiveSession sWedgedWrite =
                    ColgramDpiBypass.registerActiveSessionAt(wedgedWritePair[1], upWedgedWrite, true, true, now - 20_000L);
            sWedgedWrite.onUpstreamRx(now - 12_000L);
            sWedgedWrite.onClientTx(now - 7_000L);
            sWedgedWrite.writingUpstream = true; // Wedged in SSLSocket.write() for 7s!

            ColgramDpiBypass.ActiveSession sActiveWrite =
                    ColgramDpiBypass.registerActiveSessionAt(activeWritePair[1], upActiveWrite, true, true, now - 20_000L);
            sActiveWrite.onUpstreamRx(now - 12_000L);
            sActiveWrite.onClientTx(now - 7_000L);
            sActiveWrite.onClientTx(now - 500L); // Still actively making TX progress!
            sActiveWrite.writingUpstream = true;

            int reaped = ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(now, 6_000L);
            check(reaped == 2, "Must reap ONLY sWedged and sWedgedWrite (2 sessions), got " + reaped);
            check(!idlePair[1].isClosed() && !upIdle.closed, "Healthy idle Main-DC session MUST NEVER be reaped");
            check(!freshTxPair[1].isClosed() && !upFreshTx.closed, "Freshly-transmitting Main-DC MUST NOT be reaped");
            check(wedgedPair[1].isClosed() && upWedged.closed, "Wedged unreplied Main-DC MUST be reaped");
            check(wedgedWritePair[1].isClosed() && upWedgedWrite.closed,
                    "Main-DC wedged in writingUpstream >= threshold MUST be reaped");
            check(!activeWritePair[1].isClosed() && !upActiveWrite.closed,
                    "Actively-writing Main-DC with recent lastTxAtMs MUST NOT be reaped");
        } finally {
            ColgramDpiBypass.invalidateOverlayVpnCache();
            ColgramDpiBypass.closeAllActiveSessions();
            for (Socket[] p : new Socket[][]{idlePair, freshTxPair, wedgedPair, wedgedWritePair, activeWritePair}) {
                try { p[0].close(); } catch (Throwable ignored) {}
                try { p[1].close(); } catch (Throwable ignored) {}
            }
        }

        // 2. #15: shouldPreferWssOverL3Relay(true, null) checks isLocalSocksBridgeHealthy()
        ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(2);
        ColgramWarpMasqueTunnel.setLocalBridgePortForTest(44222);
        try {
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(true);
            check(!ColgramDpiBypass.shouldPreferWssOverL3Relay(true, null),
                    "Healthy LocalMasqueH2Bridge returns false (direct raw MTProto)");
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(false);
            check(ColgramDpiBypass.shouldPreferWssOverL3Relay(true, null),
                    "Unhealthy LocalMasqueH2Bridge MUST return true when silent streak > 0 so plaintext relays use WSS");
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeHealthyForTest(null);
            ColgramWarpMasqueTunnel.setLocalBridgePortForTest(0);
            ColgramDpiBypass.setL3RawMtprotoSilentStreakForTest(0);
        }

        // 3. #15: Ambiguous .92 mediaDcHint derived from resolveEffectiveSignedDc (Main +4 != Media -4!)
        byte[] obfPlus4 = buildObfuscated2Init(4);
        byte[] obfMinus4 = buildObfuscated2Init(-4);
        check(!ColgramDpiBypass.resolveReplayMediaDcHint("149.154.167.92", obfPlus4, true),
                "149.154.167.92 carrying Main-DC +4 Obfuscated2 MUST resolve mediaDcHint=false");
        check(ColgramDpiBypass.resolveReplayMediaDcHint("149.154.167.92", obfMinus4, false),
                "149.154.167.92 carrying Media-DC -4 Obfuscated2 MUST resolve mediaDcHint=true");

        // 4. #15: probeClientClosedQuick MUST NOT consume any payload byte from open client stream
        Socket[] probePair = openLoopbackPair();
        try {
            byte[] payload = "MTPROTO_PAYLOAD_INTACT_123456".getBytes(StandardCharsets.US_ASCII);
            probePair[0].getOutputStream().write(payload);
            probePair[0].getOutputStream().flush();
            InputStream srvIn = probePair[1].getInputStream();
            check(!ColgramDpiBypass.probeClientClosedQuick(probePair[1], srvIn),
                    "Open client socket must report closed=false");
            byte[] readBack = srvIn.readNBytes(payload.length);
            check(java.util.Arrays.equals(payload, readBack),
                    "probeClientClosedQuick MUST NOT eat/corrupt any payload byte!");
        } finally {
            try { probePair[0].close(); } catch (Throwable ignored) {}
            try { probePair[1].close(); } catch (Throwable ignored) {}
        }

        // 5. #15: Max-Anonymity gate for internal L3 relay rescue
        ColgramConfig.resetForTest();
        try {
            ColgramConfig.setMaxAnonymityEnabled(true);
            ColgramConfig.setAutoProxyEnabled(false);
            check(!ColgramDpiBypass.isInternalL3RelayRescueAllowed(),
                    "Max-Anonymity ON + autoProxy OFF MUST block internal L3 relay rescue");
        } finally {
            ColgramConfig.resetForTest();
        }
    }

    public static void main(String[] args) throws Exception {
        testRouteEpochNonBlocking();
        testCallSocksNullSafePasswordAndStatus();
        testProxyManagerConcurrencyWarpDeadlockAndSelfWarpStop();
        testPoisoner1HandshakeAndPools();
        testPoisoner2MasqueRecycleAndPreconnectGuard();
        testPoisoner3CoreDcNeverTripsSilentCircuit();
        testReaperIdleGuardAndRemainingBypassFixes();
        System.out.println("ColgramCg41GlobalPoisonTest: " + checks + " checks PASS");
    }
}
