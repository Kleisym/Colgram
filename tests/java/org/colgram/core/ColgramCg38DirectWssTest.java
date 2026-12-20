package org.colgram.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JVM regression suite for Colgram CG38 Engineer 1 (RC2, RC4, RC6):
 * 1. RC2: clearConnectionFailureBackoff() and onTransportSwitch() never poison
 *    lastDirectLayer1SuccessEpoch / lock out strict-L3 relay rescue.
 * 2. RC4: strictL3WhitelistDetected == true with 0 relays suppresses the 26-socket WSS + 18-socket
 *    raw connectWithBackoff SYN storm, rate-limits direct recovery probe to 1x/15s, keeps
 *    awaitL3RelayReady re-armable, and paces cleanly without saturating DIAL_GROUPS.
 * 3. RC6a: Obfuscated2FrameSplitter preserves Main-DC +4 on ambiguous media-candidate IPs like
 *    149.154.167.92 even with dcId=-4, forcePatchDc=true, and ActiveSession.mainDc updates from
 *    the parsed client header so reapWedgedUpdatingMainDcSessions reaps silent Main-DC sessions.
 * 4. RC6b: buildColdRaceModes() places NetPulse #1 winner FRAG_SPOOF_SNI_PLAIN (11) in slot 0/1
 *    across Wi-Fi and cellular cold waves.
 */
public final class ColgramCg38DirectWssTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg38DirectWssTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static final class NoOpCloseable implements Closeable {
        volatile boolean closed = false;
        @Override public void close() { closed = true; }
    }

    private static byte[] buildObfuscated2HeaderWithDc(long seed, int rawDc) throws Exception {
        byte[] hdr = new byte[64];
        new Random(seed).nextBytes(hdr);
        hdr[0] = 0x17;
        byte[] key = Arrays.copyOfRange(hdr, 8, 40);
        byte[] iv = Arrays.copyOfRange(hdr, 40, 56);
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] ks = ctr.update(new byte[64]);
        for (int i = 56; i < 60; i++) {
            hdr[i] = (byte) (0xef ^ (ks[i] & 0xff));
        }
        hdr[60] = (byte) ((rawDc & 0xff) ^ (ks[60] & 0xff));
        hdr[61] = (byte) (((rawDc >> 8) & 0xff) ^ (ks[61] & 0xff));
        return hdr;
    }

    private static boolean containsModeInSlots01(int[] modes, int target) {
        return modes != null && ((modes.length > 0 && modes[0] == target)
                || (modes.length > 1 && modes[1] == target));
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testClearBackoffNeverPoisonsDirectEpoch();
            testStrictL3ZeroRelaysDoesNotLaunchRawSynStorm();
            testObfuscated2PreservesMainDcOnMediaCandidateIp();
            testColdWssRaceIncludesSpoofSniPlain();
            System.out.println("ColgramCg38DirectWssTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramDpiBypass.stop();
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.clearConnectionFailureBackoff(true, false);
            ColgramProxyManager.clearPoolsForTest();
            ColgramProxyManager.setNetworkOfflineForTest(false);
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testClearBackoffNeverPoisonsDirectEpoch() {
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramTelegramWsBridge.resetNetworkState(false);

        // First establish a genuine direct Layer-1 success on the current epoch
        ColgramDpiBypass.onDirectLayer1Success();
        long epochBefore = ColgramDpiBypass.currentNetworkEpoch();
        check(ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(epochBefore),
                "Explicit onDirectLayer1Success must mark current epoch as direct-working");

        // Now mark strict-L3 and run clearConnectionFailureBackoff() -> MUST bump epoch and NOT poison it!
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramDpiBypass.clearConnectionFailureBackoff(true, false);
        long epochAfterClear = ColgramDpiBypass.currentNetworkEpoch();
        check(epochAfterClear > epochBefore,
                "clearConnectionFailureBackoff must increment networkEpoch");
        check(!ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(epochAfterClear),
                "clearConnectionFailureBackoff MUST NEVER poison lastDirectLayer1SuccessEpoch");
        check(!ColgramDpiBypass.isStrictL3WhitelistDetected(),
                "clearConnectionFailureBackoff must reset stale strictL3WhitelistDetected cache");
        check(ColgramDpiBypass.shouldAttemptL3RelayCascadeInDial(
                        true, false,
                        ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(epochAfterClear),
                        false, false),
                "L3 relay cascade must stay permitted after clearConnectionFailureBackoff when strictL3 is detected");

        // Non-wiping overload clearConnectionFailureBackoff(false, false) must also never poison epoch
        ColgramDpiBypass.onDirectLayer1Success();
        ColgramDpiBypass.clearConnectionFailureBackoff(false, false);
        long epochAfterSoftClear = ColgramDpiBypass.currentNetworkEpoch();
        check(!ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(epochAfterSoftClear),
                "clearConnectionFailureBackoff(false, false) must not poison lastDirectLayer1SuccessEpoch");

        // onTransportSwitch(false) (Cellular -> Wi-Fi) and onTransportSwitch(true) must NEVER poison epoch
        ColgramDpiBypass.onTransportSwitch(true);
        check(!ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(ColgramDpiBypass.currentNetworkEpoch()),
                "onTransportSwitch(true) must not poison lastDirectLayer1SuccessEpoch");
        ColgramDpiBypass.onTransportSwitch(false);
        check(!ColgramDpiBypass.isDirectAlreadyWorkingOnEpoch(ColgramDpiBypass.currentNetworkEpoch()),
                "onTransportSwitch(false) must not poison lastDirectLayer1SuccessEpoch");
    }

    private static void testStrictL3ZeroRelaysDoesNotLaunchRawSynStorm() throws Exception {
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramProxyManager.clearPoolsForTest();
        ColgramProxyManager.setNetworkOfflineForTest(false);
        ColgramTelegramWsBridge.resetNetworkState(false);

        // 1. Anti-storm predicate + timing constants
        check(ColgramDpiBypass.shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                        true, false, true, false, false),
                "Strict L3 with 0 relays on Telegram target MUST suppress direct SYN storm");
        check(!ColgramDpiBypass.shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                        true, true, true, false, false),
                "Strict L3 WITH usable relays must not short-circuit relay path");
        check(!ColgramDpiBypass.shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                        false, false, true, false, false),
                "Normal non-L3 network must keep direct Layer-1 path active");
        check(!ColgramDpiBypass.shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                        true, false, true, true, false),
                "Active overlay VPN must not short-circuit");
        check(!ColgramDpiBypass.shouldSuppressDirectSynStormForStrictL3ZeroRelays(
                        true, false, true, false, true),
                "proxyHop connections must not short-circuit");

        check(ColgramDpiBypass.L3_ZERO_RELAY_DIRECT_PROBE_INTERVAL_MS == 15_000L,
                "Direct recovery probe rate-limit must be 15_000ms");
        check(ColgramDpiBypass.L3_ZERO_RELAY_AWAIT_MS == 2_500L,
                "Strict-L3 relay readiness await must be 2_500ms");
        check(ColgramDpiBypass.L3_AWAIT_REARM_COOLDOWN_MS == 4_000L,
                "awaitL3RelayReady re-arm cooldown must be 4_000ms (not permanent whole-epoch lockout)");
        check(ColgramDpiBypass.L3_ZERO_RELAY_PACE_FG_MS == 1_500L
                        && ColgramDpiBypass.L3_ZERO_RELAY_PACE_BG_MS == 1_500L,
                "CG50: Strict-L3 zero-relay reject pacing must be 1500ms fg / 1500ms bg");

        // 2. Single-flight 15s direct recovery probe rate-limit window
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        ColgramDpiBypass.setStrictL3LastDirectProbeAtForTest(100_000L);
        check(!ColgramDpiBypass.shouldRunStrictL3DirectRecoveryProbe(100_000L),
                "Direct recovery probe suppressed immediately after last probe");
        check(!ColgramDpiBypass.shouldRunStrictL3DirectRecoveryProbe(114_999L),
                "Direct recovery probe suppressed inside 15s rate-limit window");
        check(ColgramDpiBypass.shouldRunStrictL3DirectRecoveryProbe(115_000L),
                "Direct recovery probe permitted once 15s rate-limit window elapses");

        // 3. Re-armable awaitL3RelayReady wakes cleanly after notifyL3RelayReady()
        ColgramDpiBypass.resetL3AwaitCooldownForTest();
        CountDownLatch started = new CountDownLatch(1);
        Thread notifier = new Thread(() -> {
            try {
                started.await(1, TimeUnit.SECONDS);
                Thread.sleep(30L);
            } catch (InterruptedException ignored) {}
            ColgramDpiBypass.notifyL3RelayReady();
        }, "cg38-l3-ready-test");
        notifier.setDaemon(true);
        notifier.start();
        started.countDown();
        check(ColgramDpiBypass.awaitL3RelayReady(1_000L),
                "awaitL3RelayReady must wake on notifyL3RelayReady()");
        notifier.join(1_000L);

        // 4. End-to-end loopback handleClient proof: 6 concurrent Telegram DC2 dials under strict-L3
        //    with 0 relays launch ZERO connectWithBackoff raw SYN races and ZERO DIAL_GROUPS saturation!
        try {
            ColgramDpiBypass.startImmediately();
            long bindDeadline = System.currentTimeMillis() + 2_000L;
            while (!ColgramDpiBypass.isBound() && System.currentTimeMillis() < bindDeadline) {
                Thread.sleep(10L);
            }
            int port = ColgramDpiBypass.activePort();
            check(ColgramDpiBypass.isBound() && port > 0, "Local DPI bypass listener must bind on loopback");

            ColgramDpiBypass.setStrictL3WhitelistForTest(true);
            ColgramDpiBypass.rawBackoffDialCallsForTest.set(0);
            ColgramDpiBypass.strictL3StormSuppressedForTest.set(0);
            ColgramDpiBypass.strictL3DirectProbeCallsForTest.set(0);
            // Put await cooldown active (simulating steady-state 0-relay strict-L3 after initial miss)
            // so all 6 requests enter paced rejection promptly without blocking 2.5s in this unit test.
            int burst = 6;
            ExecutorService pool = Executors.newFixedThreadPool(burst);
            CountDownLatch done = new CountDownLatch(burst);
            AtomicInteger rejected04 = new AtomicInteger(0);
            try {
                for (int i = 0; i < burst; i++) {
                    pool.execute(() -> {
                        try (Socket s = new Socket()) {
                            s.connect(new InetSocketAddress("127.0.0.1", port), 1_500);
                            s.setSoTimeout(5_000);
                            s.getOutputStream().write(new byte[]{0x05, 0x01, 0x00});
                            s.getOutputStream().flush();
                            byte[] greet = new byte[2];
                            if (s.getInputStream().read(greet) == 2 && greet[0] == 0x05) {
                                // CONNECT 149.154.167.51:443 (Telegram Main DC2)
                                s.getOutputStream().write(new byte[]{
                                        0x05, 0x01, 0x00, 0x01,
                                        (byte) 149, (byte) 154, (byte) 167, 51,
                                        0x01, (byte) 0xBB
                                });
                                s.getOutputStream().flush();
                                byte[] rep = new byte[10];
                                int n = s.getInputStream().read(rep);
                                if (n >= 2 && rep[0] == 0x05 && rep[1] == 0x04) {
                                    rejected04.incrementAndGet();
                                }
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            done.countDown();
                        }
                    });
                }

                // Wait until all 6 handlers reach the anti-storm gate, then wake them cleanly via notifyL3RelayReady
                long waitDeadline = System.currentTimeMillis() + 1_500L;
                while (ColgramDpiBypass.strictL3StormSuppressedForTest.get() < burst
                        && System.currentTimeMillis() < waitDeadline) {
                    Thread.sleep(20L);
                }
                check(ColgramDpiBypass.availableDialGroupPermitsForTest() == ColgramDpiBypass.DIAL_GROUPS_TOTAL,
                        "Strict-L3 zero-relays MUST NOT saturate DIAL_GROUPS (available="
                                + ColgramDpiBypass.availableDialGroupPermitsForTest() + "/"
                                + ColgramDpiBypass.DIAL_GROUPS_TOTAL + ")");
                // Wake any in-flight awaitL3RelayReady and paced sleeps immediately
                ColgramDpiBypass.notifyL3RelayReady();
                Thread.sleep(40L);
                ColgramDpiBypass.notifyL3RelayReady();

                check(done.await(4, TimeUnit.SECONDS),
                        "All 6 strict-L3 zero-relay SOCKS5 dials must finish cleanly");
                check(ColgramDpiBypass.rawBackoffDialCallsForTest.get() == 0,
                        "Strict-L3 zero-relays MUST launch 0 raw connectWithBackoff SYN storms, got "
                                + ColgramDpiBypass.rawBackoffDialCallsForTest.get());
                check(ColgramDpiBypass.strictL3DirectProbeCallsForTest.get() == 0,
                        "Within 15s cooldown window, 0 redundant direct SYN probes should fire, got "
                                + ColgramDpiBypass.strictL3DirectProbeCallsForTest.get());
                check(ColgramDpiBypass.strictL3StormSuppressedForTest.get() >= burst - 1,
                        "Strict-L3 anti-storm short-circuit must handle burst requests, got "
                                + ColgramDpiBypass.strictL3StormSuppressedForTest.get());
                check(rejected04.get() == burst,
                        "All 6 strict-L3 zero-relay requests must return clean SOCKS5 0x04, got " + rejected04.get());
            } finally {
                pool.shutdownNow();
            }
        } finally {
            ColgramDpiBypass.stop();
            ColgramDpiBypass.resetL3WhitelistCache();
        }
    }

    private static void testObfuscated2PreservesMainDcOnMediaCandidateIp() throws Exception {
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
        try {
            // 1. Ambiguous IP detection and header-authoritative signed DC resolution for 149.154.167.92
            check(ColgramTelegramDcAddresses.isAmbiguousMediaCandidateHost("149.154.167.92"),
                    "149.154.167.92 must be flagged as ambiguous media-candidate host");
            check(ColgramTelegramDcAddresses.resolveEffectiveSignedDc("149.154.167.92", 4) == 4,
                    "Client Obfuscated2 +4 on 149.154.167.92 must resolve to Main DC +4 (kws4)");
            check(ColgramTelegramDcAddresses.resolveEffectiveSignedDc("149.154.167.92", -4) == -4,
                    "Client Obfuscated2 -4 on 149.154.167.92 must resolve to Media DC -4 (kws4-1)");
            check(ColgramTelegramDcAddresses.resolveEffectiveSignedDc("149.154.167.92", 0x3377) == -4,
                    "Garbage stock-TG bytes on 149.154.167.92 fall back to static -4");

            // 2. Obfuscated2FrameSplitter.initAndPatch NEVER corrupts +4 to -4 when forcePatchDc=true
            byte[] mainDc4Hdr = buildObfuscated2HeaderWithDc(3801L, 4);
            ColgramTelegramWsBridge.Obfuscated2FrameSplitter splitter =
                    ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(mainDc4Hdr, 64, -4, true);
            check(splitter != null, "Obfuscated2FrameSplitter must accept Main-DC +4 header");
            check(splitter.rawDcId() == 4 && !splitter.isMediaSession(),
                    "Main-DC +4 MUST NEVER be corrupted to -4 on media-candidate IP (got rawDcId="
                            + splitter.rawDcId() + ")");
            check(ColgramTelegramWsBridge.extractRawDcFromObfuscated2(mainDc4Hdr, 64) == 4,
                    "Encrypted wire bytes [60..61] must stay +4 bit-exact");

            // Symmetric check: Media-DC -4 also preserved when dcId=+4, forcePatchDc=true
            byte[] mediaDc4Hdr = buildObfuscated2HeaderWithDc(3802L, -4);
            ColgramTelegramWsBridge.Obfuscated2FrameSplitter mediaSplitter =
                    ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(mediaDc4Hdr, 64, 4, true);
            check(mediaSplitter != null && mediaSplitter.rawDcId() == -4 && mediaSplitter.isMediaSession(),
                    "Media-DC -4 must also stay preserved when dcId=+4, forcePatchDc=true");

            // Different DC (-2 vs +4) with forcePatchDc=true still patches cleanly
            byte[] diffDcHdr = buildObfuscated2HeaderWithDc(3803L, -2);
            ColgramTelegramWsBridge.Obfuscated2FrameSplitter diffSplitter =
                    ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(diffDcHdr, 64, 4, true);
            check(diffSplitter != null && diffSplitter.rawDcId() == 4,
                    "Cross-DC mismatch (-2 vs +4) with forcePatchDc=true must still patch to +4");

            // 3. ActiveSession.mainDc updated from parsed client header -> reapWedgedUpdatingMainDcSessions reaps it!
            check(ColgramDpiBypass.classifyMainDcFromObfuscated2(4, false),
                    "classifyMainDcFromObfuscated2(+4, false) must be true");
            check(!ColgramDpiBypass.classifyMainDcFromObfuscated2(-4, true),
                    "classifyMainDcFromObfuscated2(-4, true) must be false");
            check(!ColgramDpiBypass.classifyMainDcFromObfuscated2(0x3377, false),
                    "classifyMainDcFromObfuscated2(garbage, false) falls back to false");

            ColgramDpiBypass.closeAllActiveSessions();
            try (ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
                 Socket cli = new Socket("127.0.0.1", ss.getLocalPort());
                 Socket srv = ss.accept()) {
                cli.setSoTimeout(500);
                long now = 900_000L;
                NoOpCloseable up = new NoOpCloseable();
                // Initially registered with mainDc=false (simulating static 149.154.167.92 -> -4 assumption)
                ColgramDpiBypass.ActiveSession tracked =
                        ColgramDpiBypass.registerActiveSessionAt(srv, up, true, false, now - 10_000L);
                check(!tracked.mainDc, "Session starts with static mainDc=false before header parse");

                // Update from actual parsed 64-byte Obfuscated2 header (splitter.rawDcId() == +4)
                tracked.updateMainDcFromObfuscated2RawDc(splitter.rawDcId());
                check(tracked.mainDc,
                        "ActiveSession.mainDc MUST become true once +4 Obfuscated2 header is parsed");

                // CG50: Non-stalled established Main-DC wedged silent >= 25s (UPDATING_WEDGED_MAIN_DC_SILENT_RX_MS)
                tracked.onUpstreamRx(now - 26_000L);
                tracked.onClientTx(now - 25_500L);
                long t0 = System.nanoTime();
                int reaped = ColgramDpiBypass.reapWedgedUpdatingMainDcSessionsAt(now, 8_000L);
                check(reaped == 1,
                        "reapWedgedUpdatingMainDcSessions MUST reap header-promoted Main-DC session, got " + reaped);
                check(srv.isClosed() && up.closed,
                        "Reaped wedged Main-DC session sockets must be closed immediately");

                boolean peerWoke = false;
                try {
                    int r = cli.getInputStream().read();
                    peerWoke = (r == -1);
                } catch (IOException rst) {
                    peerWoke = true;
                }
                long wakeMs = (System.nanoTime() - t0) / 1_000_000L;
                check(peerWoke && wakeMs < 250L,
                        "Client peer must wake immediately via SO_LINGER=0 RST (elapsed=" + wakeMs + "ms)");
            } finally {
                ColgramDpiBypass.closeAllActiveSessions();
            }
        } finally {
            ColgramTelegramDcAddresses.clearDynamicMapForTest();
        }
    }

    private static void testColdWssRaceIncludesSpoofSniPlain() {
        check(ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN == 11,
                "FRAG_SPOOF_SNI_PLAIN constant must equal 11");

        int[] defaultModes = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, true);
        check(defaultModes.length == 4, "Wi-Fi cold race must keep 4 lanes, got " + defaultModes.length);
        check(containsModeInSlots01(defaultModes, ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN),
                "Default cold race must place FRAG_SPOOF_SNI_PLAIN (11) in slot 0/1: "
                        + Arrays.toString(defaultModes));
        check(defaultModes[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC
                        && defaultModes[1] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN
                        && defaultModes[2] == ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI
                        && defaultModes[3] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                "Default cold race order must be [SPOOF_TLSREC, SPOOF_PLAIN, REAL_TLSREC, NO_SNI]: "
                        + Arrays.toString(defaultModes));

        int[] realPrefModes = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, true);
        check(containsModeInSlots01(realPrefModes, ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN),
                "Real-SNI cold race must place FRAG_SPOOF_SNI_PLAIN (11) in slot 0/1: "
                        + Arrays.toString(realPrefModes));
        check(realPrefModes[2] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                "Real-SNI cold race must keep FRAG_SPOOF_SNI_TLSREC at 0ms slot 2: "
                        + Arrays.toString(realPrefModes));

        int[] plainPrefModes = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN, false);
        check(plainPrefModes[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN,
                "Preferred FRAG_SPOOF_SNI_PLAIN must occupy slot 0: " + Arrays.toString(plainPrefModes));

        int[] cellDefaultModes = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, true, true);
        check(cellDefaultModes.length == 3
                        && containsModeInSlots01(cellDefaultModes, ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN),
                "Cellular 3-mode cold wave must include FRAG_SPOOF_SNI_PLAIN (11) in slot 0/1: "
                        + Arrays.toString(cellDefaultModes));

        int[] cellPersistedModes = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, true, true, true);
        check(cellPersistedModes.length == 2
                        && containsModeInSlots01(cellPersistedModes, ColgramTelegramWsBridge.FRAG_SPOOF_SNI_PLAIN),
                "Cellular persisted 2-mode wave must pair persisted mode with FRAG_SPOOF_SNI_PLAIN (11): "
                        + Arrays.toString(cellPersistedModes));
    }
}
