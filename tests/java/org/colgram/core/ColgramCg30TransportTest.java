package org.colgram.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-JVM verification suite for CG30 transport fixes:
 *  1. ColgramInitialPacketReader instant SOCKS5 greeting/auth/CONNECT framing + Stage 3 short idle.
 *  2. ColgramDpiBypass unified isSessionEffectivelyStalled, proxyHop ports, forcePatch DC,
 *     2x3 raw MTProto replay cap, catalog caps, relaxed keepalive, and right-sized pools.
 *  3. ColgramTelegramWsBridge rawSocket prewarm health inspection, cellular prewarm TTL/refresh/caps,
 *     staggered cold cellular waves, cellular DNS primary hosts + 60s->300s backoff, and pools.
 *  4. ColgramSocketConnectRace 180ms cellular head-start.
 *  5. ColgramDohResolver Mode A catalog prefetch eligibility.
 *  6. ColgramHttp gzip request header + gzip/chunked/fallback response decoding.
 *  7. ColgramProfileBuilder urltest interval=10m, tolerance=150, interrupt_exist_connections=false, no direct hijack.
 */
public final class ColgramCg30TransportTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        testSocks5FramingInstantBreakAndPreservedProtocols();
        testDpiBypassStallProxyHopForcePatchCapsAndPools();
        testWsBridgeRawSocketPrewarmCellularWavesAndDns();
        testSocketConnectRaceCellularHeadStart();
        testDohModeACatalogPrefetch();
        testHttpGzipRequestAndDecoding();
        testProfileBuilderUrltestConfig();
        System.out.println("ColgramCg30TransportTest: ALL " + passed + " CHECKS PASSED");
    }

    private static byte[] buildSyntheticTlsClientHello(String sni) {
        byte[] hostBytes = sni.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        ext.write(0x00);
        ext.write(0x00); // server_name extension
        int listLen = 3 + hostBytes.length;
        int extLen = 2 + listLen;
        ext.write((extLen >>> 8) & 0xFF);
        ext.write(extLen & 0xFF);
        ext.write((listLen >>> 8) & 0xFF);
        ext.write(listLen & 0xFF);
        ext.write(0x00); // host_name
        ext.write((hostBytes.length >>> 8) & 0xFF);
        ext.write(hostBytes.length & 0xFF);
        ext.write(hostBytes, 0, hostBytes.length);
        byte[] extBytes = ext.toByteArray();

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x03);
        body.write(0x03); // TLS 1.2
        for (int i = 0; i < 32; i++) body.write((byte) (i + 1)); // random
        body.write(0x00); // session_id len
        body.write(0x00);
        body.write(0x02); // cipher suites len
        body.write(0x13);
        body.write(0x01); // TLS_AES_128_GCM_SHA256
        body.write(0x01);
        body.write(0x00); // compression
        body.write((extBytes.length >>> 8) & 0xFF);
        body.write(extBytes.length & 0xFF);
        body.write(extBytes, 0, extBytes.length);
        byte[] bodyBytes = body.toByteArray();

        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        int hsLen = 4 + bodyBytes.length;
        rec.write(0x16); // Handshake
        rec.write(0x03);
        rec.write(0x01); // TLS 1.0 record layer
        rec.write((hsLen >>> 8) & 0xFF);
        rec.write(hsLen & 0xFF);
        rec.write(0x01); // ClientHello
        rec.write((bodyBytes.length >>> 16) & 0xFF);
        rec.write((bodyBytes.length >>> 8) & 0xFF);
        rec.write(bodyBytes.length & 0xFF);
        rec.write(bodyBytes, 0, bodyBytes.length);
        return rec.toByteArray();
    }

    private static long readOverLoopback(byte[] firstChunk, byte[] secondChunk, long secondDelayMs,
                                         int firstTimeoutMs, int nonTlsShortIdleMs,
                                         AtomicReference<byte[]> outCaptured) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        final long[] elapsedMs = {0L};
        try (ServerSocket srv = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread t = new Thread(() -> {
                try (Socket cli = srv.accept()) {
                    long t0 = System.nanoTime();
                    byte[] pkt = ColgramInitialPacketReader.readInitialPacket(
                            cli, 2048, 8192, firstTimeoutMs, 220, nonTlsShortIdleMs);
                    elapsedMs[0] = (System.nanoTime() - t0) / 1_000_000L;
                    outCaptured.set(pkt);
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "cg30-init-reader-srv");
            t.setDaemon(true);
            t.start();

            try (Socket client = new Socket("127.0.0.1", srv.getLocalPort())) {
                client.setTcpNoDelay(true);
                OutputStream os = client.getOutputStream();
                os.write(firstChunk);
                os.flush();
                if (secondChunk != null && secondChunk.length > 0) {
                    if (secondDelayMs > 0) Thread.sleep(secondDelayMs);
                    os.write(secondChunk);
                    os.flush();
                }
                check(done.await(4, TimeUnit.SECONDS), "readInitialPacket loopback test timed out");
            }
        }
        return elapsedMs[0];
    }

    private static void testSocks5FramingInstantBreakAndPreservedProtocols() throws Exception {
        // 1. SOCKS5 Greeting (3 bytes: 05 01 00) -> breaks immediately without stalling 2000ms
        byte[] greeting = new byte[]{0x05, 0x01, 0x00};
        AtomicReference<byte[]> cap = new AtomicReference<>();
        long ms = readOverLoopback(greeting, null, 0, 2_000, 0, cap);
        check(Arrays.equals(greeting, cap.get()), "SOCKS5 3B greeting must be captured exactly");
        check(ms < 500L, "SOCKS5 3B greeting must break immediately, took " + ms + "ms");

        // 2. SOCKS5 2-method Greeting (4 bytes: 05 02 00 02)
        byte[] greeting2 = new byte[]{0x05, 0x02, 0x00, 0x02};
        ms = readOverLoopback(greeting2, null, 0, 2_000, 0, cap);
        check(Arrays.equals(greeting2, cap.get()), "SOCKS5 4B greeting must be captured exactly");
        check(ms < 500L, "SOCKS5 4B greeting must break immediately, took " + ms + "ms");

        // 3. SOCKS5 RFC 1929 Auth (01 04 user 04 pass)
        byte[] auth = new byte[]{0x01, 0x04, 'u', 's', 'e', 'r', 0x04, 'p', 'a', 's', 's'};
        ms = readOverLoopback(auth, null, 0, 2_000, 0, cap);
        check(Arrays.equals(auth, cap.get()), "SOCKS5 RFC 1929 auth must be captured exactly");
        check(ms < 500L, "SOCKS5 RFC 1929 auth must break immediately, took " + ms + "ms");

        // 4. SOCKS5 CONNECT IPv4 (10 bytes)
        byte[] connV4 = new byte[]{0x05, 0x01, 0x00, 0x01, (byte) 149, (byte) 154, (byte) 167, 51, 0x01, (byte) 0xBB};
        ms = readOverLoopback(connV4, null, 0, 2_500, 0, cap);
        check(Arrays.equals(connV4, cap.get()), "SOCKS5 IPv4 CONNECT must be captured exactly");
        check(ms < 500L, "SOCKS5 IPv4 CONNECT must break immediately, took " + ms + "ms");

        // 5. SOCKS5 CONNECT Domain (28 bytes) split across two writes (must NOT break at 6 bytes!)
        byte[] host = "kws2.web.telegram.org".getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream connDomOut = new ByteArrayOutputStream();
        connDomOut.write(new byte[]{0x05, 0x01, 0x00, 0x03, (byte) host.length});
        connDomOut.write(host);
        connDomOut.write(new byte[]{0x01, (byte) 0xBB});
        byte[] connDom = connDomOut.toByteArray();
        byte[] part1 = Arrays.copyOfRange(connDom, 0, 6);
        byte[] part2 = Arrays.copyOfRange(connDom, 6, connDom.length);
        ms = readOverLoopback(part1, part2, 35L, 2_500, 0, cap);
        check(Arrays.equals(connDom, cap.get()), "Fragmented SOCKS5 domain CONNECT must wait for full 28 bytes");
        check(ms < 600L, "Fragmented SOCKS5 domain CONNECT must break right after completion, took " + ms + "ms");

        // 6. SOCKS5 CONNECT IPv6 (22 bytes)
        byte[] connV6 = new byte[22];
        connV6[0] = 0x05;
        connV6[1] = 0x01;
        connV6[2] = 0x00;
        connV6[3] = 0x04;
        connV6[20] = 0x01;
        connV6[21] = (byte) 0xBB;
        ms = readOverLoopback(Arrays.copyOfRange(connV6, 0, 8), Arrays.copyOfRange(connV6, 8, 22), 25L, 2_500, 0, cap);
        check(Arrays.equals(connV6, cap.get()), "SOCKS5 IPv6 CONNECT must capture all 22 bytes");
        check(ms < 600L, "SOCKS5 IPv6 CONNECT must break immediately at 22B, took " + ms + "ms");

        // 7. Stage 3 nonTlsShortIdleMs = 60ms breaks promptly on short non-TLS bytes
        byte[] shortNonTls = "PING-1234567".getBytes(StandardCharsets.US_ASCII);
        ms = readOverLoopback(shortNonTls, null, 0, 1_500, 60, cap);
        check(Arrays.equals(shortNonTls, cap.get()), "Stage 3 short non-TLS bytes must be returned intact");
        check(ms < 450L, "Stage 3 nonTlsShortIdleMs=60 must break well before 1500ms, took " + ms + "ms");

        // 8. TLS ClientHello (split in 2 chunks) stays 100% intact
        byte[] hello = buildSyntheticTlsClientHello("kws2.web.telegram.org");
        ms = readOverLoopback(Arrays.copyOfRange(hello, 0, 20), Arrays.copyOfRange(hello, 20, hello.length),
                30L, 1_500, 60, cap);
        check(Arrays.equals(hello, cap.get()), "Split TLS ClientHello must still be read completely");

        // 9. HTTP GET breaks immediately
        byte[] httpGet = "GET /index.html HTTP/1.1\r\nHost: example.com\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        ms = readOverLoopback(httpGet, null, 0, 1_500, 0, cap);
        check(Arrays.equals(httpGet, cap.get()), "HTTP GET must be captured completely");
        check(ms < 500L, "HTTP GET must break immediately, took " + ms + "ms");

        // 10. 64B MTProto obfuscated2 breaks immediately
        byte[] mtp = new byte[64];
        for (int i = 0; i < 64; i++) mtp[i] = (byte) (0x40 + i);
        ms = readOverLoopback(mtp, null, 0, 1_500, 0, cap);
        check(Arrays.equals(mtp, cap.get()), "64B MTProto init must be captured completely");
        check(ms < 500L, "64B MTProto init must break immediately, took " + ms + "ms");
    }

    private static void testDpiBypassStallProxyHopForcePatchCapsAndPools() throws Exception {
        // 1. Unified isSessionEffectivelyStalled across reapStalledTcpSessionsAt, hasLiveEstablishedMainDcSessionAt, reapStaleSessionsAt
        check(ColgramDpiBypass.MAIN_DC_STALLED_REAP_QUIET_RX_MS == 20_000L,
                "MAIN_DC_STALLED_REAP_QUIET_RX_MS must be 20_000L");

        ColgramDpiBypass.closeAllActiveSessions();
        final boolean[] mainClosed = {false};
        final boolean[] mediaClosed = {false};
        Socket mainCli = new Socket();
        Socket mediaCli = new Socket();
        Closeable mainUp = () -> mainClosed[0] = true;
        Closeable mediaUp = () -> mediaClosed[0] = true;
        try {
            ColgramDpiBypass.setTcpStallProbeForTest(u -> u == mainUp || u == mediaUp);
            ColgramDpiBypass.ActiveSession mainSess =
                    ColgramDpiBypass.registerActiveSessionAt(mainCli, mainUp, true, true, false, 1_000L);
            mainSess.onUpstreamRx(10_000L);
            ColgramDpiBypass.ActiveSession mediaSess =
                    ColgramDpiBypass.registerActiveSessionAt(mediaCli, mediaUp, true, false, false, 1_000L);
            mediaSess.onUpstreamRx(10_000L);

            // At t=25_000 (15s since RX < 20s): Main DC must NOT be effectively stalled; Media DC IS stalled.
            check(!ColgramDpiBypass.isSessionEffectivelyStalled(mainSess, 25_000L),
                    "Main DC with 15s RX age (<20s) must NOT be effectively stalled");
            check(ColgramDpiBypass.isSessionEffectivelyStalled(mediaSess, 25_000L),
                    "Media DC with stall hint must be effectively stalled immediately");
            check(ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(25_000L),
                    "hasLiveEstablishedMainDcSessionAt must respect MAIN_DC_STALLED_REAP_QUIET_RX_MS (20s)");

            boolean[] reapedMain = {false};
            int reapedStale = ColgramDpiBypass.reapStaleSessionsAt(25_000L, 45_000L, 0L, reapedMain);
            check(reapedStale == 1 && mediaClosed[0] && !mainClosed[0] && !reapedMain[0],
                    "reapStaleSessionsAt must reap stalled media but spare Main DC with <20s RX");

            reapedMain[0] = false;
            int reapedStalled = ColgramDpiBypass.reapStalledTcpSessionsAt(28_000L, reapedMain);
            check(reapedStalled == 0 && !mainClosed[0] && !reapedMain[0],
                    "reapStalledTcpSessionsAt must still spare Main DC at 18s RX age (<20s)");

            // At t=31_000 (21s since RX >= 20s): Main DC IS effectively stalled and reaped cleanly.
            check(ColgramDpiBypass.isSessionEffectivelyStalled(mainSess, 31_000L),
                    "Main DC with >=20s quiet RX + stall must be effectively stalled");
            check(!ColgramDpiBypass.hasLiveEstablishedMainDcSessionAt(31_000L),
                    "hasLiveEstablishedMainDcSessionAt must return false once >=20s quiet + stalled");
            reapedMain[0] = false;
            int reapedQuietMain = ColgramDpiBypass.reapStaleSessionsAt(31_000L, 45_000L, 0L, reapedMain);
            check(reapedQuietMain == 1 && mainClosed[0] && reapedMain[0],
                    "reapStaleSessionsAt must reap Main DC once >=20s quiet + stalled");
        } finally {
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            try { mainCli.close(); } catch (Throwable ignored) {}
            try { mediaCli.close(); } catch (Throwable ignored) {}
        }

        // 2. proxyHop == true initialPacketWaitMs & extractLateInitialDesyncPayload on non-standard ports
        for (int port : new int[]{1080, 2096, 4443, 10808, 9050}) {
            check(ColgramDpiBypass.initialPacketWaitMs(port, true) == 1500,
                    "proxyHop on port " + port + " must wait 1500ms");
            check(ColgramDpiBypass.initialPacketWaitMs(port, false) == 80,
                    "non-proxyHop on port " + port + " must stay 80ms");
        }
        byte[] socksGreeting = new byte[]{0x05, 0x01, 0x00};
        check(ColgramDpiBypass.extractLateInitialDesyncPayload(null, null, socksGreeting, 3, 1080, true) != null,
                "extractLateInitialDesyncPayload must return SOCKS5 greeting when proxyHop=true on port 1080");
        check(ColgramDpiBypass.extractLateInitialDesyncPayload(null, null, socksGreeting, 3, 1080, false) == null,
                "extractLateInitialDesyncPayload must stay null for non-TLS/non-HTTP non-proxyHop port 1080");
        byte[] mtp64 = new byte[64];
        for (int i = 0; i < 64; i++) mtp64[i] = (byte) (0x21 + i);
        byte[] lateMtp = ColgramDpiBypass.extractLateInitialDesyncPayload(null, null, mtp64, 64, 2096, true);
        check(lateMtp != null && lateMtp.length == 64,
                "extractLateInitialDesyncPayload must return 64B MTProto when proxyHop=true on port 2096");

        // 3. resolveHandoffHeaderDc ignores random-byte rawDc when forcePatch == true
        check(ColgramDpiBypass.resolveHandoffHeaderDc(true, true, -5, 2, 2, false) == 2,
                "forcePatch=true must use ws.rawDcId instead of random-byte rawDc");
        check(ColgramDpiBypass.resolveHandoffHeaderDc(true, true, 3, 0, 4, true) == -4,
                "forcePatch=true with ws.rawDcId=0 must use media-signed ws.dcId");
        check(ColgramDpiBypass.resolveHandoffHeaderDc(false, true, -4, 2, 2, false) == -4,
                "forcePatch=false must preserve valid rawDc");

        // 4. Cold-start fast-skip when persisted wsPreferredOnTransport == true
        check(ColgramDpiBypass.shouldSkipRawForWsFast(false, true, false, false, true, false, false, false, 0, 0, true),
                "Persisted wsPreferredOnTransport=true must skip raw-first wait");

        // 5. replayRawMtprotoMultiLane strictly capped to <= 2 lanes x <= 3 targets (max 6 sockets)
        int[] lanes = ColgramDpiBypass.selectRawMtprotoReplayLanes(0, 7L);
        check(lanes.length == 2 && lanes[0] != lanes[1],
                "Raw MTProto replay must use at most 2 distinct lanes, got " + lanes.length);
        String[] manyAliases = {
                "149.154.167.50", "149.154.167.51", "149.154.167.41",
                "149.154.167.91", "2001:67c:4e8:f002::a", "2001:67c:4e8:f002::e"
        };
        List<InetSocketAddress> targets = ColgramDpiBypass.selectRawMtprotoReplayTargets(
                "149.154.167.51", 443, manyAliases, true);
        check(targets.size() == 3, "Raw MTProto replay targets must cap at 3, got " + targets.size());

        // 6. Catalog bypass caps
        check(ColgramDpiBypass.CATALOG_BYPASS_MANUAL_CAP == 12, "CATALOG_BYPASS_MANUAL_CAP must be 12");
        check(ColgramDpiBypass.CATALOG_BYPASS_PASSIVE_CAP == 6, "CATALOG_BYPASS_PASSIVE_CAP must be 6");

        // 7. Relaxed cellular keepalive
        int[] active = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE);
        int[] eco = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO);
        int[] doze = ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE);
        check(active[0] == 28 && active[1] == 10 && active[2] == 3 && active[3] == 45_000,
                "Cellular ACTIVE keepalive must be 28/10/3/45000, got " + Arrays.toString(active));
        check(eco[0] == 90 && eco[3] == 45_000, "Cellular ECO keepalive must be 90s / 45000ms");
        check(doze[0] == 150 && doze[3] == 45_000, "Cellular DOZE keepalive must be 150s / 45000ms");

        // 8. Right-sized thread pools (CG50: worker=24, handshake=32 == HANDSHAKE_SLOTS w/ 8 Main-DC reserved, dialRace=32, sysWide=128)
        check(ColgramDpiBypass.maxWorkerPoolThreadsForTest() == 24, "workerPool cap must be 24");
        check(ColgramDpiBypass.maxHandshakePoolThreadsForTest() == 32, "handshakePool cap must be 32");
        check(ColgramDpiBypass.maxDialRaceThreadsForTest() == 96, "dialRacePool cap must be 96");
        check(ColgramDpiBypass.maxSystemWideWorkerThreadsForTest() == 512, "systemWideWorkerPool cap must be 512 (CG86)");
    }

    private static final class OpenDummySocket extends Socket {
        private volatile boolean closed = false;

        @Override public boolean isConnected() { return !closed; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isInputShutdown() { return closed; }
        @Override public boolean isOutputShutdown() { return closed; }
        @Override public void close() { closed = true; }
    }

    private static void testWsBridgeRawSocketPrewarmCellularWavesAndDns() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        try {
            // 1. isPrewarmUsable inspects session.rawSocket (NOT just session.socket!)
            OpenDummySocket fakeSsl = new OpenDummySocket();
            OpenDummySocket fakeRaw = new OpenDummySocket();
            ColgramTelegramWsBridge.WsSession sess = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    fakeSsl, fakeRaw, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());

            final Socket[] probedSocket = {null};
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> {
                probedSocket[0] = s;
                return true;
            });
            check(ColgramTelegramWsBridge.isPrewarmUsable(sess), "Healthy rawSocket must pass isPrewarmUsable");
            check(probedSocket[0] == fakeRaw, "isPrewarmUsable MUST inspect session.rawSocket, not outer ssl socket");

            // Unhealthy rawSocket fails isPrewarmUsable even while outer ssl socket looks open
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> false);
            check(!ColgramTelegramWsBridge.isPrewarmUsable(sess),
                    "Unhealthy/stalled rawSocket must be rejected by isPrewarmUsable");

            // Closed rawSocket fails isPrewarmUsable even with no probe hook
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
            fakeRaw.close();
            check(!ColgramTelegramWsBridge.isPrewarmUsable(sess),
                    "Closed rawSocket must be rejected even when outer socket is still open");

            // 2. Cellular prewarm TTL=90s, Refresh=120s, CG46 all-5 DCs + -2/-4 media, max 1/bucket
            Field ttlF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_PREWARM_TTL_MS");
            ttlF.setAccessible(true);
            check(ttlF.getLong(null) == 90_000L, "CELLULAR_PREWARM_TTL_MS must be 90_000L");
            Field refF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_PREWARM_REFRESH_MS");
            refF.setAccessible(true);
            check(refF.getLong(null) == 120_000L, "CELLULAR_PREWARM_REFRESH_MS must be 120_000L");

            check(Arrays.equals(ColgramTelegramWsBridge.activePrewarmTargetDcs(true), new int[]{1, 2, 3, 4, 5, -2, -4}),
                    "Cellular prewarm targets must be {1, 2, 3, 4, 5, -2, -4}");
            ColgramTelegramWsBridge.setCellularNetwork(true);
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, false) == 1, "MODE_SMART Cell primary DC2 control cap == 1");
            for (int dc : new int[]{1, 3, 4, 5}) {
                check(ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, false) == 0, "MODE_SMART Cell non-primary DC" + dc + " control cap == 0");
            }
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1, "MODE_SMART Cell active DC2 media cap == 1");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 0, "MODE_SMART Cell non-active DC4 media cap == 0");
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1, "MODE_OFF Cell DC2 media cap == 1");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, false) == 1, "MODE_OFF Cell DC4 control cap == 1");
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 1, "MODE_OFF Cell DC4 media cap == 1");
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 0, "MODE_ULTRA Cell DC2 media cap == 0");
            ColgramTrafficSaver.resetForTest();
            ColgramShieldConfig.setDataSaverModeEnabled(false);
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(5, true) == 0, "Cell DC5 media cap == 0 unless touched");

            // Verify 80s-old cellular prewarm is NOT expired (< 90s TTL) and does NOT refresh (< 120s)
            ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
            ColgramTelegramWsBridge.drainPrewarmedPool();
            OpenDummySocket ssl80 = new OpenDummySocket();
            OpenDummySocket raw80 = new OpenDummySocket();
            ColgramTelegramWsBridge.WsSession s80 = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org",
                    ssl80, raw80, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            long now = System.currentTimeMillis();
            check(ColgramTelegramWsBridge.offerPrewarmedForTest(s80, now - 80_000L, false),
                    "80s-old cellular prewarmed session must remain usable under 90s TTL");
            check(!ColgramTelegramWsBridge.needsForegroundRefreshForTest(2, false, false, now),
                    "80s-old cellular prewarmed session must NOT trigger refresh under 120s refresh");
            check(ColgramTelegramWsBridge.evictExpiredPrewarmedForTest(now + 15_000L) == 1,
                    "95s-old cellular prewarmed session must evict (> 90s TTL)");

            // 3. Staggered cold cellular WSS waves & 2-endpoint connectEdgeRace cap (CG33 tightened delays)
            check(Arrays.equals(ColgramTelegramWsBridge.buildColdRaceDelaysMs(true), new long[]{0L, 60L, 140L}),
                    "Cellular cold delays must be {0, 60, 140}ms");
            int[] cellColdModes = ColgramTelegramWsBridge.buildColdRaceModes(
                    ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, true, true);
            check(cellColdModes.length == 3, "Cellular cold wave must cap at 3 modes, got " + cellColdModes.length);
            check(Arrays.equals(ColgramTelegramWsBridge.connectEdgeRaceDelaysMs(true), new long[]{0L, 60L}),
                    "Cellular connectEdgeRace delays must be {0, 60}ms");
            List<ColgramTelegramWsBridge.EdgeEndpoint> eps = Arrays.asList(
                    new ColgramTelegramWsBridge.EdgeEndpoint("149.154.167.220", "kws2.web.telegram.org"),
                    new ColgramTelegramWsBridge.EdgeEndpoint("2001:67c:4e8:f004::9", "kws2.web.telegram.org"),
                    new ColgramTelegramWsBridge.EdgeEndpoint("149.154.174.100", "kws2.web.telegram.org"),
                    new ColgramTelegramWsBridge.EdgeEndpoint("149.154.170.100", "kws2.web.telegram.org"));
            check(ColgramTelegramWsBridge.buildUniqueEdgeRacePlan(eps, 2).size() == 2,
                    "Cellular connectEdgeRace plan must cap at 2 unique endpoints");

            // 4. Cellular primary DNS hosts (5 vs 20) & 60s -> 300s failure backoff
            check(ColgramTelegramWsBridge.edgeHostsForDnsRefresh(true).length == 5,
                    "Cellular DNS refresh must resolve only 5 primary hosts");
            check(ColgramTelegramWsBridge.edgeHostsForDnsRefresh(false).length == 20,
                    "Wi-Fi DNS refresh retains all 20 edge hosts");
            check(ColgramTelegramWsBridge.dnsFailureBackoffMs(true, 1) == 60_000L, "Cell DNS backoff #1 == 60s");
            check(ColgramTelegramWsBridge.dnsFailureBackoffMs(true, 2) == 120_000L, "Cell DNS backoff #2 == 120s");
            check(ColgramTelegramWsBridge.dnsFailureBackoffMs(true, 3) == 240_000L, "Cell DNS backoff #3 == 240s");
            check(ColgramTelegramWsBridge.dnsFailureBackoffMs(true, 4) == 300_000L, "Cell DNS backoff #4 == 300s cap");
            check(ColgramTelegramWsBridge.dnsFailureBackoffMs(true, 9) == 300_000L, "Cell DNS backoff #9 == 300s cap");

            // 5. Right-sized pools (CG49: RACE_POOL=24, TCP_RACE_POOL=36 with bounded queues)
            check(ColgramTelegramWsBridge.racePoolMaxThreadsForTest() == 24, "RACE_POOL must be 24");
            check(ColgramTelegramWsBridge.tcpRacePoolMaxThreadsForTest() == 36, "TCP_RACE_POOL must be 36");
            check(ColgramTelegramWsBridge.prewarmPoolMaxThreadsForTest() == 4, "PREWARM_POOL must be 4");
        } finally {
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
            ColgramTelegramWsBridge.setCellularNetwork(false);
            ColgramTelegramWsBridge.resetNetworkState(false);
            ColgramTrafficSaver.resetForTest();
        }
    }

    private static void testSocketConnectRaceCellularHeadStart() {
        check(ColgramSocketConnectRace.primaryHeadStartMs(true) == 180,
                "Cellular primaryHeadStartMs must be 180ms");
        check(ColgramSocketConnectRace.primaryHeadStartMs(false) == 35,
                "Wi-Fi primaryHeadStartMs must stay 35ms");
    }

    private static void testDohModeACatalogPrefetch() {
        check(ColgramDohResolver.shouldPrefetchCriticalHost("github.com", false),
                "Mode A must allow github.com warm prefetch for catalog feeds");
        check(ColgramDohResolver.shouldPrefetchCriticalHost("raw.githubusercontent.com", false),
                "Mode A must allow raw.githubusercontent.com warm prefetch");
        check(ColgramDohResolver.shouldPrefetchCriticalHost("kws2.web.telegram.org", false),
                "Mode A must allow Telegram hosts");
        check(!ColgramDohResolver.shouldPrefetchCriticalHost("www.youtube.com", false),
                "Mode A must NOT prefetch YouTube when system-wide DPI is OFF");
        check(!ColgramDohResolver.shouldPrefetchCriticalHost("discord.com", false),
                "Mode A must NOT prefetch Discord when system-wide DPI is OFF");
        check(ColgramDohResolver.shouldPrefetchCriticalHost("www.youtube.com", true),
                "Mode B (system-wide DPI) must prefetch YouTube");
    }

    private static byte[] gzipBytes(String text) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(bos)) {
            gos.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return bos.toByteArray();
    }

    private static void testHttpGzipRequestAndDecoding() throws Exception {
        // 1. writeHttp11Request sends Accept-Encoding: gzip
        ByteArrayOutputStream reqOut = new ByteArrayOutputStream();
        ColgramHttp.writeHttp11Request(reqOut, "api.github.com", "/repos/Kleisym/Colgram/releases",
                "https://api.github.com/repos/Kleisym/Colgram/releases", null, null);
        String reqStr = reqOut.toString("UTF-8");
        check(reqStr.contains("Accept-Encoding: gzip\r\n"),
                "writeHttp11Request must send Accept-Encoding: gzip");
        check(!reqStr.contains("Accept-Encoding: identity"),
                "writeHttp11Request must no longer hardcode Accept-Encoding: identity");

        // 2. Content-Encoding: gzip (identity transfer) decodes cleanly
        String payload = "{\"ok\":true,\"proxies\":[\"1.2.3.4:1080\",\"5.6.7.8:443\"]}";
        byte[] gz = gzipBytes(payload);
        ByteArrayOutputStream resp1 = new ByteArrayOutputStream();
        resp1.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: " + gz.length + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        resp1.write(gz);
        ColgramHttp.HttpParsedResult parsed1 =
                ColgramHttp.readHttp11Response(new ByteArrayInputStream(resp1.toByteArray()), 65536);
        check(parsed1.code == 200 && payload.equals(parsed1.body),
                "Gzip HTTP/1.1 response must decode to exact payload");

        // 3. Transfer-Encoding: chunked + Content-Encoding: gzip decodes cleanly
        ByteArrayOutputStream resp2 = new ByteArrayOutputStream();
        resp2.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Encoding: gzip\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII));
        int split = gz.length / 2;
        resp2.write((Integer.toHexString(split) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        resp2.write(gz, 0, split);
        resp2.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        resp2.write((Integer.toHexString(gz.length - split) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        resp2.write(gz, split, gz.length - split);
        resp2.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        ColgramHttp.HttpParsedResult parsed2 =
                ColgramHttp.readHttp11Response(new ByteArrayInputStream(resp2.toByteArray()), 65536);
        check(parsed2.code == 200 && payload.equals(parsed2.body),
                "Chunked + gzip HTTP/1.1 response must decode to exact payload");

        // 4. Mislabeled Content-Encoding: gzip on uncompressed body falls back safely to raw bytes
        ByteArrayOutputStream resp3 = new ByteArrayOutputStream();
        resp3.write(("HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n\r\n" + payload)
                .getBytes(StandardCharsets.UTF_8));
        ColgramHttp.HttpParsedResult parsed3 =
                ColgramHttp.readHttp11Response(new ByteArrayInputStream(resp3.toByteArray()), 65536);
        check(parsed3.code == 200 && payload.equals(parsed3.body),
                "Uncompressed body with Content-Encoding: gzip header must fall back safely to raw bytes");
    }

    private static void testProfileBuilderUrltestConfig() throws Exception {
        ColgramSubscription.Node n1 = new ColgramSubscription.Node(
                ColgramSubscription.SHADOWSOCKS, "198.51.100.10", 8388, true);
        n1.name = "EU-1";
        n1.method = "aes-256-gcm";
        n1.password = "secret1";
        ColgramSubscription.Node n2 = new ColgramSubscription.Node(
                ColgramSubscription.SHADOWSOCKS, "198.51.100.20", 8388, true);
        n2.name = "EU-2";
        n2.method = "aes-256-gcm";
        n2.password = "secret2";

        try {
            String json = ColgramProfileBuilder.forNodes(Arrays.asList(n1, n2));
            JSONObject root = new JSONObject(json);
            JSONArray outbounds = root.getJSONArray("outbounds");
            JSONObject urltest = null;
            boolean hasDirectOutbound = false;
            for (int i = 0; i < outbounds.length(); i++) {
                JSONObject ob = outbounds.getJSONObject(i);
                String type = ob.optString("type");
                if ("urltest".equals(type)) urltest = ob;
                if ("direct".equals(type) && "direct".equals(ob.optString("tag"))) hasDirectOutbound = true;
            }
            check(hasDirectOutbound, "Declared direct outbound must still exist in outbounds");
            check(urltest != null, "forNodes profile must contain urltest outbound");
            check("10m".equals(urltest.getString("interval")),
                    "urltest interval must be 10m, got " + urltest.getString("interval"));
            check(urltest.getInt("tolerance") == 150,
                    "urltest tolerance must be 150, got " + urltest.getInt("tolerance"));
            check(!urltest.getBoolean("interrupt_exist_connections"),
                    "urltest interrupt_exist_connections must be false");

            JSONArray members = urltest.getJSONArray("outbounds");
            check(members.length() == 2, "urltest members must contain only the 2 proxy nodes, got " + members.length());
            for (int i = 0; i < members.length(); i++) {
                check(!"direct".equals(members.getString(i)),
                        "direct must NOT be inside urltest members (prevents blocked-ISP hijack)");
            }
        } catch (RuntimeException androidStub) {
            if (!"Stub!".equals(androidStub.getMessage())) {
                throw androidStub;
            }
            // Host JVM runs against android.jar org.json stubs; verify assemble() urltest contract directly from source.
            java.nio.file.Path pb = java.nio.file.Paths.get(
                    "colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java");
            String src = java.nio.file.Files.readString(pb, StandardCharsets.UTF_8);
            int fn = src.indexOf("private static String assemble(JSONArray outbounds)");
            check(fn > 0, "assemble(JSONArray) definition present");
            int nextFn = src.indexOf("private static JSONObject outboundFor(", fn);
            String body = src.substring(fn, nextFn > fn ? nextFn : Math.min(src.length(), fn + 2500));
            int iMembersLoop = body.indexOf("members.put(outbounds.getJSONObject(i).getString(\"tag\"))");
            int iDirectDecl = body.indexOf("outbounds.put(new JSONObject().put(\"type\", \"direct\").put(\"tag\", \"direct\"))");
            int iUrltest = body.indexOf(".put(\"type\", \"urltest\")");
            check(iMembersLoop > 0 && iDirectDecl > iMembersLoop && iUrltest > iDirectDecl,
                    "assemble() must collect proxy tags into members before declaring top-level direct outbound and urltest");
            check(!body.contains("members.put(\"direct\")"),
                    "direct must NOT be added to urltest members");
            check(body.contains(".put(\"outbounds\", members)"),
                    "urltest must reference members array");
            check(body.contains(".put(\"interval\", \"10m\")"),
                    "urltest interval must be 10m");
            check(body.contains(".put(\"tolerance\", 150)"),
                    "urltest tolerance must be 150");
            check(body.contains(".put(\"interrupt_exist_connections\", false)"),
                    "urltest interrupt_exist_connections must be false");
        }
    }
}
