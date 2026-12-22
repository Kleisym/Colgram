package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for Colgram CG36 Track 1:
 * - Zero client-initiated RFC 6455 0x89 WS Ping on live Telegram /apiws (server 0x9 -> 0x8A Pong intact)
 * - Separate hot prewarmed Main-DC & Media-DC WSS pools preferring .220 spoofed-SNI TLS 1.3
 * - 512 KB socket buffers + 64 KB pooled relay buffers + immediate TCP RST on dead upstream
 * - Zero BULK_MEDIA_DIAL_SLOTS leaks under 30+ concurrent media bursts
 * - Non-blocking visible chat photo/video/voice/round-video/sticker/News downloads under Traffic Saver
 * - NetPulse v6.7 8-POP lowest-RTT DNS ranking + Google ECS / Cloudflare candidate merge + live re-sort
 */
public final class ColgramCg36BypassMediaTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg36BypassMediaTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static final class OpenDummySocket extends Socket {
        private volatile boolean closed = false;
        private volatile int rcvBuf = 0;
        private volatile int sndBuf = 0;
        private volatile boolean tcpNoDelay = false;

        @Override public boolean isConnected() { return !closed; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isInputShutdown() { return closed; }
        @Override public boolean isOutputShutdown() { return closed; }
        @Override public void setReceiveBufferSize(int size) { this.rcvBuf = size; }
        @Override public int getReceiveBufferSize() { return rcvBuf; }
        @Override public void setSendBufferSize(int size) { this.sndBuf = size; }
        @Override public int getSendBufferSize() { return sndBuf; }
        @Override public void setTcpNoDelay(boolean on) { this.tcpNoDelay = on; }
        @Override public boolean getTcpNoDelay() { return tcpNoDelay; }
        @Override public void close() { closed = true; }
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        testZeroClientInitiated0x89PingOnLiveApiws();
        testSeparateHotMainAndMediaPoolsAndVpnCompatibility();
        testZeroWaitSpoofedSniWssPrimaryFastPathAndBuffers();
        testBulkMediaDialSlotsZeroLeaksAndFastClientRst();
        testTrafficSaverVisibleChatMediaAndOnDiskDuplicateGuard();
        testLocalDnsProxyEightPopLowestRttRankingAndEcsCfMerge();
        System.out.println("ColgramCg36BypassMediaTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void testZeroClientInitiated0x89PingOnLiveApiws() throws Exception {
        check(ColgramTelegramWsBridge.isClientPingDisabledOnLiveApiws(),
                "Client-initiated 0x89 WS Ping MUST be disabled on live /apiws by default");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OpenDummySocket ssl = new OpenDummySocket();
        OpenDummySocket raw = new OpenDummySocket();
        ColgramTelegramWsBridge.WsSession session = new ColgramTelegramWsBridge.WsSession(
                2, 2, "149.154.167.220", "kws2.web.telegram.org",
                ssl, raw, new ByteArrayInputStream(new byte[0]), out);

        // Calling sendPing() on live /apiws MUST emit 0 bytes (never send 0x89!)
        session.sendPing();
        check(out.size() == 0,
                "sendPing() on live /apiws MUST write 0 bytes to prevent 149.154.167.220 FIN/EOF kill, wrote "
                        + out.size());

        // Server-initiated 0x9 Ping MUST still trigger a valid RFC 6455 masked 0x8A Pong reply!
        byte[] pingPayload = "tg-ping".getBytes(StandardCharsets.US_ASCII);
        byte[] serverFrames = new byte[2 + pingPayload.length + 2];
        serverFrames[0] = (byte) 0x89; // FIN + Ping
        serverFrames[1] = (byte) pingPayload.length;
        System.arraycopy(pingPayload, 0, serverFrames, 2, pingPayload.length);
        // Followed by server Close frame (0x88, len=0) so pump terminates cleanly
        serverFrames[2 + pingPayload.length] = (byte) 0x88;
        serverFrames[2 + pingPayload.length + 1] = 0x00;

        ByteArrayOutputStream wsOut = new ByteArrayOutputStream();
        ByteArrayOutputStream clientOut = new ByteArrayOutputStream();
        ColgramTelegramWsBridge.WsSession pongSess = new ColgramTelegramWsBridge.WsSession(
                2, 2, "149.154.167.220", "kws2.web.telegram.org",
                new OpenDummySocket(), new OpenDummySocket(),
                new ByteArrayInputStream(serverFrames), wsOut);
        ColgramTelegramWsBridge.pumpUpstreamFrames(pongSess, clientOut, null);
        byte[] written = wsOut.toByteArray();
        check(written.length >= 2 + 4 + pingPayload.length,
                "Server 0x9 Ping must elicit masked 0x8A Pong reply");
        check((written[0] & 0xFF) == 0x8A,
                "First client response opcode to server Ping must be 0x8A Pong, got 0x"
                        + Integer.toHexString(written[0] & 0xFF));
        check((written[1] & 0x80) != 0 && (written[1] & 0x7F) == pingPayload.length,
                "Client Pong frame must be masked with exact ping payload length");
        byte[] unmasked = new byte[pingPayload.length];
        for (int i = 0; i < pingPayload.length; i++) {
            unmasked[i] = (byte) (written[6 + i] ^ written[2 + (i & 3)]);
        }
        check(Arrays.equals(unmasked, pingPayload),
                "Unmasked Pong payload must echo server Ping payload byte-for-byte");

        session.close();
        pongSess.close();
    }

    private static void testSeparateHotMainAndMediaPoolsAndVpnCompatibility() throws Exception {
        ColgramTelegramWsBridge.resetNetworkState(false);
        ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
        ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.TRUE);
        ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(s -> true);
        try {
            check(ColgramTelegramWsBridge.isMediaPoolIsolatedFromMain(),
                    "Main-DC and Media-DC hot WSS pools & executors MUST be strictly isolated");
            check(ColgramTelegramWsBridge.HOT_POOL_TTL_MS == 35_000L
                            && ColgramTelegramWsBridge.HOT_POOL_IDLE_TTL_MS == 54_000L
                            && ColgramTelegramWsBridge.HOT_POOL_REFRESH_MS == 24_000L
                            && ColgramTelegramWsBridge.HOT_POOL_IDLE_REFRESH_MS == 45_000L,
                    "CG64: Hot pool rotation must match 24s/35s active and 45s/54s idle pre-57s /apiws hygiene cadence");
            check(ColgramTelegramWsBridge.HOT_MEDIA_WIFI_CAP == 2,
                    "Wi-Fi Media-DC hot pool cap must be 2 to cut idle WSS churn");
            check(ColgramTelegramWsBridge.hotPoolCapFor(2, false, false) == 1
                            && ColgramTelegramWsBridge.hotPoolCapFor(4, false, false) == 0,
                    "Idle Wi-Fi Main-DC hot pool must keep only primary DC2=1 and DC4=0");
            check(ColgramTelegramWsBridge.hotPoolCapFor(2, true, false) == 1
                            && ColgramTelegramWsBridge.hotPoolCapFor(4, true, false) == 0,
                    "Idle Wi-Fi Media-DC hot pool must keep only last-active DC2=1 and DC4=0");
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
            check(ColgramTelegramWsBridge.hotPoolCapFor(2, true, true) == 1
                            && ColgramTelegramWsBridge.hotPoolCapFor(4, true, true) == 0,
                    "MODE_SMART Cellular Media-DC hot pool must cap to 1 active media DC");
            check(ColgramTelegramWsBridge.hotPoolCapFor(2, false, true) == 1,
                    "MODE_SMART Cellular Main-DC hot pool must keep primary DC2");
            for (int dc : new int[]{1, 3, 4, 5}) {
                check(ColgramTelegramWsBridge.hotPoolCapFor(dc, false, true) == 0,
                        "MODE_SMART Cellular Main-DC hot pool must not prewarm non-primary DC" + dc);
            }
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
            check(ColgramTelegramWsBridge.hotPoolCapFor(2, true, true) == 2
                            && ColgramTelegramWsBridge.hotPoolCapFor(4, true, true) == 2,
                    "MODE_OFF Cellular Media-DC hot pool must cover BOTH DC2 & DC4 with cap 2");
            check(ColgramTelegramWsBridge.hotPoolCapFor(4, false, true) == 1,
                    "MODE_OFF Cellular Main-DC hot pool must also cover DC4 with cap 1");
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_ULTRA);
            check(ColgramTelegramWsBridge.hotPoolCapFor(2, true, true) == 0
                            && ColgramTelegramWsBridge.hotPoolCapFor(4, false, true) == 0
                            && ColgramTelegramWsBridge.hotPoolCapFor(2, false, true) == 1,
                    "Strict MODE_ULTRA Cellular drops media & non-primary Main-DC to 0 while keeping 1 fg primary Main-DC slot");
            ColgramTrafficSaver.resetForTest();
            ColgramShieldConfig.setDataSaverModeEnabled(false);

            ColgramTelegramWsBridge.setCellularNetwork(false);
            long now = ColgramDpiBypass.safeElapsedRealtime();
            java.lang.reflect.Field rxField = ColgramDpiBypass.class.getDeclaredField("lastRxTimestampMs");
            rxField.setAccessible(true);
            java.util.concurrent.atomic.AtomicLong rxAtomic =
                    (java.util.concurrent.atomic.AtomicLong) rxField.get(null);
            long prevRx = rxAtomic.get();
            try {
                // Active RX within last 15s expands Wi-Fi hot pools to cap=2 for burst tests.
                rxAtomic.set(now);
                check(ColgramTelegramWsBridge.hotPoolCapFor(2, false, false) == 2
                                && ColgramTelegramWsBridge.hotPoolCapFor(4, false, false) == 1,
                        "Active Wi-Fi Main-DC hot pool must expand to DC2=2 primary and DC4=1 secondary");
                ColgramTelegramWsBridge.WsSession mainSess = new ColgramTelegramWsBridge.WsSession(
                        2, 2, "149.154.167.220", "kws2.web.telegram.org",
                        new OpenDummySocket(), new OpenDummySocket(),
                        new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
                ColgramTelegramWsBridge.WsSession mediaSess1 = new ColgramTelegramWsBridge.WsSession(
                        2, -2, "149.154.167.220", "kws2-1.web.telegram.org",
                        new OpenDummySocket(), new OpenDummySocket(),
                        new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
                ColgramTelegramWsBridge.WsSession mediaSess2 = new ColgramTelegramWsBridge.WsSession(
                        2, -2, "149.154.167.220", "kws2-1.web.telegram.org",
                        new OpenDummySocket(), new OpenDummySocket(),
                        new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());

                check(ColgramTelegramWsBridge.offerHotMainForTest(mainSess, now - 5_000L),
                        "Offer Main-DC hot session");
                check(ColgramTelegramWsBridge.offerHotMediaForTest(mediaSess1, now - 5_000L),
                        "Offer Media-DC hot session #1");
                check(ColgramTelegramWsBridge.offerHotMediaForTest(mediaSess2, now - 4_000L),
                        "Offer Media-DC hot session #2");
                check(ColgramTelegramWsBridge.hotMainPoolSizeForTest(2) == 1,
                        "Main-DC pool holds 1 socket");
                check(ColgramTelegramWsBridge.hotMediaPoolSizeForTest(2) == 2,
                        "Media-DC pool independently holds 2 sockets");

                // Taking BOTH Media-DC sessions must NEVER touch Main-DC hot pool!
                // Also verify wantProtected=true + allowUnprotectedFallback=true (System-Wide VPN active!)
                // succeeds instead of closing and destroying the prewarmed socket!
                ColgramTelegramWsBridge.WsSession mHit1 =
                        ColgramTelegramWsBridge.takePrewarmed(2, true, true, true);
                ColgramTelegramWsBridge.WsSession mHit2 =
                        ColgramTelegramWsBridge.takePrewarmed(2, true, true, true);
                check(mHit1 != null && mHit2 != null && mHit1 != mHit2,
                        "Media-DC burst must claim both hot Media-DC sockets even when System-Wide VPN is active");
                check(ColgramTelegramWsBridge.hotMainPoolSizeForTest(2) == 1,
                        "Draining Media-DC pool must leave Main-DC hot pool 100% untouched");

                ColgramTelegramWsBridge.WsSession mainHit =
                        ColgramTelegramWsBridge.takePrewarmed(2, false, true, true);
                check(mainHit == mainSess,
                        "Main-DC checkout must claim exact Main-DC hot socket even with wantProtected=true");

                // Verify stale >54s idle hot-pool socket evicts cleanly (CG64: 54s < nginx 57s drop!)
                rxAtomic.set(0L);
                ColgramTelegramWsBridge.WsSession staleSess = new ColgramTelegramWsBridge.WsSession(
                        2, -2, "149.154.167.220", "kws2-1.web.telegram.org",
                        new OpenDummySocket(), new OpenDummySocket(),
                        new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
                check(ColgramTelegramWsBridge.offerHotMediaForTest(staleSess, now - 30_000L),
                        "Fresh 30s DC2 Media socket accepted under idle 54s TTL");
                int keptAt40s = ColgramTelegramWsBridge.evictExpiredHotPoolsForTest(now + 10_000L);
                check(keptAt40s == 0 && !staleSess.isClosed(),
                        "CG64: 40s-old Wi-Fi idle hot-pool socket stays live (< 54s HOT_POOL_IDLE_TTL_MS)");
                int evicted = ColgramTelegramWsBridge.evictExpiredHotPoolsForTest(now + 26_000L);
                check(evicted == 1 && staleSess.isClosed(),
                        "CG64: 56s-old Wi-Fi idle hot-pool socket must be evicted (> 54s HOT_POOL_IDLE_TTL_MS)");

                mHit1.close();
                mHit2.close();
                mainHit.close();
            } finally {
                rxAtomic.set(prevRx);
            }
        } finally {
            ColgramTelegramWsBridge.setRawPrewarmHealthProbeForTest(null);
            ColgramTelegramWsBridge.setForegroundOverrideForTest(null);
            ColgramTelegramWsBridge.resetNetworkState(false);
        }
    }

    private static void testZeroWaitSpoofedSniWssPrimaryFastPathAndBuffers() {
        ColgramTelegramWsBridge.resetNetworkState(false);
        check(ColgramTelegramWsBridge.preferredFragModeForTest() == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                "Default WSS frag mode must be FRAG_SPOOF_SNI_TLSREC (spoofed RU-whitelist SNI TLS 1.3 on .220)");

        // 0-wait primary WSS fast-path for BOTH Colgram & System-Wide Stock Telegram when rawReplied == 0
        check(ColgramDpiBypass.shouldPreferWssPrimaryFastPath(false, false, true, false, false, 0),
                "Colgram Main/Media DC must prefer 0-wait WSS primary fast-path when rawReplied == 0");
        check(ColgramDpiBypass.shouldPreferWssPrimaryFastPath(true, true, true, false, false, 0),
                "System-Wide Stock Telegram must prefer 0-wait WSS primary fast-path when rawReplied == 0");
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(false, false, true, true, false, 0),
                "External overlay VPN must NOT force WSS fast-path");
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(true, false, true, false, false, 0),
                "App-scoped VoIP call tunnel must NOT force WSS fast-path");
        check(!ColgramDpiBypass.shouldPreferWssPrimaryFastPath(false, false, true, false, false, 1),
                "When raw MTProto already replied, raw stays available");

        // 512 KB socket buffers + 64 KB pooled high-speed relay buffers
        check(ColgramTelegramWsBridge.WS_SOCKET_BUFFER_BYTES == 524_288,
                "WS_SOCKET_BUFFER_BYTES must be 512 KB");
        check(ColgramTelegramWsBridge.WS_STREAM_BUFFER_BYTES == 65_536,
                "WS_STREAM_BUFFER_BYTES must be 64 KB");
        check(ColgramDpiBypass.HIGH_SPEED_TCP_IO_BUFFER_BYTES == 524_288,
                "ColgramDpiBypass HIGH_SPEED_TCP_IO_BUFFER_BYTES must be 512 KB");
        check(ColgramDpiBypass.HIGH_SPEED_RELAY_BUFFER_BYTES == 65_536,
                "ColgramDpiBypass HIGH_SPEED_RELAY_BUFFER_BYTES must be 64 KB");
        check(ColgramLocalTcpFront.HIGH_SPEED_SOCKET_BUFFER_BYTES == 524_288,
                "ColgramLocalTcpFront HIGH_SPEED_SOCKET_BUFFER_BYTES must be 512 KB");

        byte[] r1 = ColgramDpiBypass.borrowHighSpeedRelayBuffer();
        check(r1 != null && r1.length == 65_536, "borrowHighSpeedRelayBuffer must return 64 KB buffer");
        ColgramDpiBypass.recycleHighSpeedRelayBuffer(r1);
        byte[] r2 = ColgramDpiBypass.borrowHighSpeedRelayBuffer();
        check(r1 == r2, "borrowHighSpeedRelayBuffer must reuse pooled 64 KB array");
        ColgramDpiBypass.recycleHighSpeedRelayBuffer(r2);
    }

    private static void testBulkMediaDialSlotsZeroLeaksAndFastClientRst() throws Exception {
        check(ColgramDpiBypass.BULK_MEDIA_DIAL_BURST_CAP == 48,
                "BULK_MEDIA_DIAL_BURST_CAP must support 48 parallel cold media bursts");
        int initialPermits = ColgramDpiBypass.availableBulkMediaDialSlotsForTest();
        check(initialPermits == 48,
                "BULK_MEDIA_DIAL_SLOTS must start with all 48 permits available, got " + initialPermits);

        // Stress-test 32 concurrent media-DC SOCKS5 requests while network offline (instant fast-fail)
        // to prove ZERO BULK_MEDIA_DIAL_SLOTS permit leaks under burst load!
        ColgramProxyManager.setNetworkOfflineForTest(true);
        try {
            ColgramDpiBypass.startImmediately();
            long bindDeadline = System.currentTimeMillis() + 2_000L;
            while (!ColgramDpiBypass.isBound() && System.currentTimeMillis() < bindDeadline) {
                Thread.sleep(10L);
            }
            int port = ColgramDpiBypass.activePort();
            check(ColgramDpiBypass.isBound() && port > 0, "Local DPI bypass listener must bind on loopback");
            int burstCount = 32;
            ExecutorService pool = Executors.newFixedThreadPool(16);
            CountDownLatch done = new CountDownLatch(burstCount);
            AtomicInteger responded = new AtomicInteger(0);
            try {
                for (int i = 0; i < burstCount; i++) {
                    pool.execute(() -> {
                        try (Socket s = new Socket()) {
                            s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                            s.setSoTimeout(1500);
                            s.getOutputStream().write(new byte[]{0x05, 0x01, 0x00});
                            s.getOutputStream().flush();
                            byte[] greet = new byte[2];
                            if (s.getInputStream().read(greet) == 2 && greet[0] == 0x05) {
                                // Request Media DC2 (149.154.167.222:443)
                                s.getOutputStream().write(new byte[]{
                                        0x05, 0x01, 0x00, 0x01,
                                        (byte) 149, (byte) 154, (byte) 167, (byte) 222,
                                        0x01, (byte) 0xBB
                                });
                                s.getOutputStream().flush();
                                byte[] rep = new byte[10];
                                if (s.getInputStream().read(rep) >= 2 && rep[0] == 0x05) {
                                    responded.incrementAndGet();
                                }
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            done.countDown();
                        }
                    });
                }
                check(done.await(5, TimeUnit.SECONDS), "32 concurrent media SOCKS5 burst must finish cleanly");
                check(responded.get() == burstCount,
                        "All 32 media SOCKS5 requests must receive prompt replies, got " + responded.get());
            } finally {
                pool.shutdownNow();
            }
            // Wait briefly for handler finally blocks to release any acquired slots
            Thread.sleep(60L);
            check(ColgramDpiBypass.availableBulkMediaDialSlotsForTest() == 48,
                    "Zero BULK_MEDIA_DIAL_SLOTS permit leaks after 32 concurrent media bursts, got "
                            + ColgramDpiBypass.availableBulkMediaDialSlotsForTest());
        } finally {
            ColgramProxyManager.setNetworkOfflineForTest(false);
            ColgramDpiBypass.stop();
        }

        // Verify abortClientSocketFast closes loopback peer immediately (TCP RST / instant wakeup)
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
             Socket cli = new Socket("127.0.0.1", ss.getLocalPort());
             Socket srv = ss.accept()) {
            cli.setSoTimeout(1000);
            long t0 = System.nanoTime();
            ColgramDpiBypass.abortClientSocketFast(srv);
            check(srv.isClosed(), "abortClientSocketFast must close socket");
            boolean wokeFast = false;
            try {
                int r = cli.getInputStream().read();
                wokeFast = (r == -1);
            } catch (IOException rstErr) {
                wokeFast = true; // ECONNRESET from SO_LINGER=0!
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            check(wokeFast && elapsedMs < 250L,
                    "Client socket must wake immediately on abortClientSocketFast (elapsed=" + elapsedMs + "ms)");
        }
    }

    private static void testTrafficSaverVisibleChatMediaAndOnDiskDuplicateGuard() {
        ColgramTrafficSaver.resetForTest();
        try {
            ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);

            // 1. Visible / user-requested media MUST ALWAYS be allowed
            check(!ColgramTrafficSaver.shouldBlockVisibleUserMedia(
                            ColgramTrafficSaver.MEDIA_PHOTO, 4L * 1024L * 1024L, false),
                    "Visible photo must NEVER be blocked");
            check(!ColgramTrafficSaver.shouldBlockVisibleUserMedia(
                            ColgramTrafficSaver.MEDIA_VIDEO, 25L * 1024L * 1024L, false),
                    "Visible user-requested video must NEVER be blocked");

            // 2. MODE_SMART foreground chat media (photos, compact <=1.5MB cellular channel clips,
            //    PM/small-chat videos <=20MB, Wi-Fi channel videos <=12MB, voice, кружки, stickers, News thumbs)
            //    MUST NOT be blocked!
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_PHOTO, 3L * 1024L * 1024L, false, true, false, false, false),
                    "MODE_SMART foreground channel photo on cellular must NOT be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_VIDEO, 1024L * 1024L, false, true, false, false, false),
                    "MODE_SMART foreground 1MB channel video on cellular must NOT be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_VIDEO, 6L * 1024L * 1024L, false, true, true, false, true),
                    "MODE_SMART foreground 6MB PM/small-chat video with Anti-Delete must NOT be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_VIDEO, 9L * 1024L * 1024L, true, true, false, false, false),
                    "MODE_SMART foreground 9MB channel video on Wi-Fi must NOT be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_ROUND_VIDEO, 6L * 1024L * 1024L, false, true, false, false, false),
                    "MODE_SMART foreground round video note (кружок) must NOT be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_VOICE_AUDIO, 2L * 1024L * 1024L, false, true, false, false, false),
                    "MODE_SMART foreground voice note must NOT be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_STICKER, 2L * 1024L * 1024L, false, true, false, false, false),
                    "Animated/video stickers (MEDIA_STICKER) must NEVER be blocked");
            check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_NEWS_THUMB, 512L * 1024L, false, true, false, false, false),
                    "News thumbnails must NEVER be blocked");

            // 3. Channel video auto-preloads (>1.5MB mobile) & stories ARE deferred
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_VIDEO, 6L * 1024L * 1024L, false, true, false, false, false),
                    "Non-PM 6MB channel video auto-download on cellular must be deferred in MODE_SMART");
            check(ColgramTrafficSaver.shouldBlockAutoDownload(
                            ColgramTrafficSaver.MEDIA_VIDEO, 15L * 1024L * 1024L, false, true, false, false, false),
                    "Giant 15MB channel video auto-preload on cellular must still be deferred");
            check(ColgramTrafficSaver.shouldBlockStoryPreload(true, 5L * 1024L * 1024L, false),
                    "Unviewed story video preload must still be deferred");

            // 4. MODE_SMART keeps foreground user-tapped cellular media fast while curbing cellular low-priority pulls
            check(!ColgramTrafficSaver.shouldSuppressSpeedBoost(false, false, false),
                    "MODE_SMART must NOT suppress speed boost for foreground user-tapped cellular media");
            check(ColgramTrafficSaver.shouldSuppressSpeedBoost(false, false, true),
                    "MODE_SMART must suppress speed boost for cellular low-priority background pulls");
            check(!ColgramTrafficSaver.shouldSuppressSpeedBoost(false, true, true),
                    "MODE_SMART must NOT suppress speed boost on Wi-Fi");
            check(ColgramTrafficSaver.shouldSuppressSpeedBoost(true, true, true),
                    "Background video prefix preload still suppresses boost");

            // 5. On-disk duplicate transfer guard: missing file MUST NEVER be dropped (no infinite spinner!)
            long t0 = 1_000_000L;
            ColgramTrafficSaver.markTransferCompleted("chat_video_99.mp4", t0);
            check(!ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(
                            "chat_video_99.mp4", 4_000_000L, t0 + 2_000L, false),
                    "Missing file on disk must NEVER be dropped as duplicate (prevents infinite spinner)");
            ColgramTrafficSaver.markTransferCompleted("chat_photo_77.jpg", t0);
            check(ColgramTrafficSaver.isDuplicateRecentTransferIfOnDisk(
                            "chat_photo_77.jpg", 300_000L, t0 + 2_000L, true),
                    "Verified on-disk file within 25s window deduplicates cleanly");
        } finally {
            ColgramTrafficSaver.resetForTest();
        }
    }

    private static byte[] buildDnsAQuery(int txid, String domain) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write((txid >>> 8) & 0xFF);
        out.write(txid & 0xFF);
        out.write(0x01); out.write(0x00); // RD=1
        out.write(0x00); out.write(0x01); // QDCOUNT=1
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        for (String lbl : domain.split("\\.")) {
            byte[] b = lbl.getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0x00);
        out.write(0x00); out.write(0x01); // QTYPE=A
        out.write(0x00); out.write(0x01); // QCLASS=IN
        return out.toByteArray();
    }

    private static byte[] buildDnsAReply(byte[] query, String[] ipv4s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(query.length + ipv4s.length * 16);
        out.write(query, 0, query.length);
        byte[] hdr = out.toByteArray();
        hdr[2] = (byte) 0x81;
        hdr[3] = (byte) 0x80; // NOERROR
        hdr[6] = (byte) ((ipv4s.length >>> 8) & 0xFF);
        hdr[7] = (byte) (ipv4s.length & 0xFF);
        ByteArrayOutputStream resp = new ByteArrayOutputStream(hdr.length + ipv4s.length * 16);
        resp.write(hdr, 0, hdr.length);
        for (String ip : ipv4s) {
            int ipInt = ColgramLocalDnsProxy.parseIpv4ToBigEndianInt(ip);
            resp.write(0xC0); resp.write(0x0C); // pointer to question QNAME
            resp.write(0x00); resp.write(0x01); // TYPE=A
            resp.write(0x00); resp.write(0x01); // CLASS=IN
            resp.write(0x00); resp.write(0x00); resp.write(0x01); resp.write(0x2C); // TTL=300
            resp.write(0x00); resp.write(0x04); // RDLENGTH=4
            resp.write((ipInt >>> 24) & 0xFF);
            resp.write((ipInt >>> 16) & 0xFF);
            resp.write((ipInt >>> 8) & 0xFF);
            resp.write(ipInt & 0xFF);
        }
        return resp.toByteArray();
    }

    private static void testLocalDnsProxyEightPopLowestRttRankingAndEcsCfMerge() throws Exception {
        ColgramLocalDnsProxy.clearPopRttCacheForTest();
        try {
            check(ColgramLocalDnsProxy.MAX_POP_CANDIDATES == 8,
                    "MAX_POP_CANDIDATES must be 8 (NetPulse v6.7 8-POP parity)");

            // 1. 8-POP lowest-RTT wire A-record reorder + quarantine demotion + /24 subnet prior
            String[] eightPops = {
                    "142.250.74.10", // 95ms
                    "142.250.74.11", // failed -> quarantined!
                    "142.250.74.12", // 18ms
                    "198.51.100.20", // unprobed -> 5000
                    "142.250.74.14", // 42ms
                    "142.250.74.15", // 4ms nearest GGC!
                    "142.250.74.99", // unprobed in 142.250.74.0/24 -> inherits /24 subnet EMA + 10ms!
                    "142.250.74.17"  // 60ms
            };
            byte[] q = buildDnsAQuery(0x1234, "rr1.googlevideo.com");
            byte[] rawReply = buildDnsAReply(q, eightPops);

            ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.10", 95);
            ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.11", 0); // failure -> quarantine
            ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.12", 18);
            ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.14", 42);
            ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.15", 4);
            ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.17", 60);

            byte[] ranked = ColgramLocalDnsProxy.reorderDnsWireARecordsByRtt(rawReply);
            check(ranked.length == rawReply.length,
                    "In-place A-record reorder must preserve exact DNS wire byte length");
            int[] orderedIps = ColgramLocalDnsProxy.extractWireARecordIps(ranked);
            check(orderedIps.length == 8, "All 8 POPs preserved after reorder");
            check("142.250.74.15".equals(ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[0])),
                    "Nearest 4ms GGC POP MUST be promoted to index 0, got "
                            + ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[0]));
            check("142.250.74.12".equals(ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[1])),
                    "18ms POP must be index 1, got "
                            + ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[1]));
            check("142.250.74.11".equals(ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[7])),
                    "Failed/quarantined POP MUST be demoted to last index, got "
                            + ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[7]));
            // Verify /24 subnet neighbor (142.250.74.99) ranks ahead of unprobed 198.51.100.20 (5000)
            int posSub = -1, posUnknown = -1;
            for (int i = 0; i < orderedIps.length; i++) {
                String s = ColgramLocalDnsProxy.formatBigEndianIpv4(orderedIps[i]);
                if ("142.250.74.99".equals(s)) posSub = i;
                if ("198.51.100.20".equals(s)) posUnknown = i;
            }
            check(posSub >= 0 && posUnknown >= 0 && posSub < posUnknown,
                    "/24 subnet EMA neighbor must outrank unprobed foreign IP (" + posSub + " vs " + posUnknown + ")");
            // Already-sorted fast path returns exact same array reference (0 allocations!)
            check(ColgramLocalDnsProxy.reorderDnsWireARecordsByRtt(ranked) == ranked,
                    "Already-sorted DNS wire reply must take zero-allocation fast path");

            // 2. Google ECS + Cloudflare candidate merge (dedup + cap 8 + wire expand & rank)
            int[] ecsIps = {
                    ColgramLocalDnsProxy.parseIpv4ToBigEndianInt("142.250.74.10"),
                    ColgramLocalDnsProxy.parseIpv4ToBigEndianInt("142.250.74.14")
            };
            int[] cfIps = {
                    ColgramLocalDnsProxy.parseIpv4ToBigEndianInt("142.250.74.14"), // duplicate
                    ColgramLocalDnsProxy.parseIpv4ToBigEndianInt("142.250.74.15"), // 4ms winner from CF!
                    ColgramLocalDnsProxy.parseIpv4ToBigEndianInt("142.250.74.12")
            };
            int[] merged = ColgramLocalDnsProxy.mergeUniqueCandidateIps(ecsIps, cfIps, 8);
            check(merged.length == 4, "mergeUniqueCandidateIps must deduplicate 2 + 3 (1 dup) -> 4");
            byte[] primaryWire = buildDnsAReply(q, new String[]{"142.250.74.10", "142.250.74.14"});
            byte[] expanded = ColgramLocalDnsProxy.buildMergedWireAReply(primaryWire, merged);
            int[] expIps = ColgramLocalDnsProxy.extractWireARecordIps(expanded);
            check(expIps.length == 4, "buildMergedWireAReply must expand ANCOUNT to 4");
            check("142.250.74.15".equals(ColgramLocalDnsProxy.formatBigEndianIpv4(expIps[0])),
                    "Merged wire reply must promote fastest 4ms POP to index 0, got "
                            + ColgramLocalDnsProxy.formatBigEndianIpv4(expIps[0]));

            // 3. Live loopback ColgramLocalDnsProxy cache-hit re-sort when new RTT arrives!
            ColgramLocalDnsProxy.clearPopRttCacheForTest();
            byte[] qLive = buildDnsAQuery(0x4321, "www.youtube.com");
            byte[] upstreamReply = buildDnsAReply(qLive, new String[]{"142.250.74.10", "142.250.74.15"});
            try (ColgramLocalDnsProxy proxy = new ColgramLocalDnsProxy(true, wq -> upstreamReply);
                 DatagramSocket cli = new DatagramSocket()) {
                cli.setSoTimeout(2000);
                InetSocketAddress dest = new InetSocketAddress("127.0.0.1", proxy.port());

                // Query 1: unprobed -> returns original order (.10 first) and caches reply
                cli.send(new DatagramPacket(qLive, qLive.length, dest));
                byte[] rx1 = new byte[1024];
                DatagramPacket p1 = new DatagramPacket(rx1, rx1.length);
                cli.receive(p1);
                int[] ips1 = ColgramLocalDnsProxy.extractWireARecordIps(Arrays.copyOf(rx1, p1.getLength()));
                check(ips1.length == 2 && "142.250.74.10".equals(ColgramLocalDnsProxy.formatBigEndianIpv4(ips1[0])),
                        "Initial unprobed query preserves upstream order");

                // New RTT measurements arrive: .15 = 4ms, .10 = 85ms
                ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.10", 85);
                ColgramLocalDnsProxy.recordPopRttForTest("142.250.74.15", 4);

                // Query 2 (cache hit!): MUST live-rerank wire reply so 4ms .15 is NOW index 0!
                byte[] qLive2 = buildDnsAQuery(0x4322, "www.youtube.com");
                cli.send(new DatagramPacket(qLive2, qLive2.length, dest));
                byte[] rx2 = new byte[1024];
                DatagramPacket p2 = new DatagramPacket(rx2, rx2.length);
                cli.receive(p2);
                int[] ips2 = ColgramLocalDnsProxy.extractWireARecordIps(Arrays.copyOf(rx2, p2.getLength()));
                check(ips2.length == 2 && "142.250.74.15".equals(ColgramLocalDnsProxy.formatBigEndianIpv4(ips2[0])),
                        "Cache hit MUST live re-rank cached A records to put 4ms POP at index 0, got "
                                + (ips2.length > 0 ? ColgramLocalDnsProxy.formatBigEndianIpv4(ips2[0]) : "empty"));
            }
        } finally {
            ColgramLocalDnsProxy.clearPopRttCacheForTest();
        }
    }
}
