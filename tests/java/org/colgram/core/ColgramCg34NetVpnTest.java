package org.colgram.core;

import java.io.Closeable;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-JVM verification suite for CG34 Networking, System-Wide VPN Lifecycle,
 * Audio Loader Contrast, and Battery/CPU Throttling fixes (RC-1B..1E, RC-2A..2F,
 * RC-3A..3B, RC-4B..4E).
 */
public final class ColgramCg34NetVpnTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg34NetVpnTest failed [" + checks + "]: " + msg);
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
    }

    private static final class DummyCloseable implements Closeable {
        final AtomicBoolean closed = new AtomicBoolean(false);

        @Override
        public void close() {
            closed.set(true);
        }
    }

    public static void main(String[] args) throws Exception {
        testWorkerOverflowPoolAndReplayWaveWidth();
        testMediaAndSystemWideStallGraceReaper();
        testObfuscated2PreserveValidMediaDcAndCdnHost();
        testSystemDpiOrphanListenerForceStop();
        testAudioLoaderCircleAndIconContrastMatrix();
        testBatteryProxyDohLocalDnsForegroundAndDefenderPolicies();
        System.out.println("ColgramCg34NetVpnTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void testWorkerOverflowPoolAndReplayWaveWidth() throws Exception {
        check(ColgramDpiBypass.maxWorkerPoolThreadsForTest() == 96,
                "MAX_WORKER_POOL_THREADS regression lock must stay 96");
        check(ColgramDpiBypass.overflowWorkerPoolCapacityForTest() == 160,
                "MAX_OVERFLOW_WORKER_THREADS must provide 160 burst threads");

        CountDownLatch ran = new CountDownLatch(1);
        check(ColgramDpiBypass.executeWorker(ran::countDown),
                "executeWorker must accept normal runnable");
        check(ran.await(3, TimeUnit.SECONDS), "executeWorker task must complete");

        check(ColgramDpiBypass.replayWaveWidth(false, null) == 3,
                "Unthrottled Wi-Fi replay wave width must stay 3");
    }

    private static void testMediaAndSystemWideStallGraceReaper() throws Exception {
        check(ColgramDpiBypass.MEDIA_DC_STALLED_REAP_QUIET_RX_MS == 8_000L,
                "MEDIA_DC_STALLED_REAP_QUIET_RX_MS must be 8_000L");

        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.closeAllSystemWideSessions();
        DummySocket mediaCli = new DummySocket();
        DummyCloseable mediaUp = new DummyCloseable();
        DummySocket sysFreshCli = new DummySocket();
        DummyCloseable sysFreshUp = new DummyCloseable();
        DummySocket sysStaleCli = new DummySocket();
        DummyCloseable sysStaleUp = new DummyCloseable();
        try {
            ColgramDpiBypass.setTcpStallProbeForTest(u -> u == mediaUp || u == sysFreshUp || u == sysStaleUp);

            // Media DC with fresh RX (4s old < 8s grace) is spared during brief LTE retransmit
            ColgramDpiBypass.ActiveSession media =
                    ColgramDpiBypass.registerActiveSessionAt(mediaCli, mediaUp, true, false, false, 1_000L);
            media.onUpstreamRx(20_000L);
            check(!ColgramDpiBypass.isSessionEffectivelyStalled(media, 24_000L),
                    "Active Media DC with 4s RX age (<8s) must NOT be falsely killed as stalled");
            check(ColgramDpiBypass.isSessionEffectivelyStalled(media, 29_000L),
                    "Media DC with 9s quiet RX (>=8s) and TCP stall MUST be reaped");

            // System-wide active stream with fresh RX (3s old) survives reap; never-replied stalled stream is reaped
            ColgramDpiBypass.ActiveSession sysFresh =
                    ColgramDpiBypass.registerActiveSessionAt(sysFreshCli, sysFreshUp, false, false, true, 1_000L);
            sysFresh.onUpstreamRx(21_000L);
            ColgramDpiBypass.registerActiveSessionAt(sysStaleCli, sysStaleUp, false, false, true, 1_000L);

            int reaped = ColgramDpiBypass.reapStaleSystemWideSessionsAt(24_000L, ColgramDpiBypass.SYSTEM_WIDE_IDLE_REAP_MS);
            check(reaped == 1 && sysStaleUp.closed.get() && !sysFreshUp.closed.get(),
                    "reapStaleSystemWideSessionsAt must spare <8s fresh-RX stream and reap zero-RX stalled stream (reaped=" + reaped + ")");
        } finally {
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.closeAllSystemWideSessions();
        }
    }

    private static byte[] buildObfuscated2Header(int rawDcId) throws Exception {
        byte[] hdr = new byte[64];
        new SecureRandom().nextBytes(hdr);
        byte[] key = new byte[32];
        byte[] iv = new byte[16];
        System.arraycopy(hdr, 8, key, 0, 32);
        System.arraycopy(hdr, 40, iv, 0, 16);
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] ks = ctr.update(new byte[64]);
        for (int i = 56; i < 60; i++) {
            hdr[i] = (byte) (0xef ^ (ks[i] & 0xff));
        }
        hdr[60] = (byte) ((rawDcId & 0xff) ^ (ks[60] & 0xff));
        hdr[61] = (byte) (((rawDcId >> 8) & 0xff) ^ (ks[61] & 0xff));
        return hdr;
    }

    private static void testObfuscated2PreserveValidMediaDcAndCdnHost() throws Exception {
        // 1. Valid negative media DC (-4) MUST be preserved when heuristic passes positive +4 with forcePatchDc=true
        byte[] mediaDc4 = buildObfuscated2Header(-4);
        ColgramTelegramWsBridge.Obfuscated2FrameSplitter s1 =
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(mediaDc4, 64, 4, true);
        check(s1 != null && s1.rawDcId() == -4 && s1.isMediaSession(),
                "forcePatchDc=true with +4 must preserve valid existing media DC -4");

        // 2. Valid positive Main-DC +4 MUST ALSO be preserved when ambiguous media-candidate IP
        //    heuristic passes -4 with forcePatchDc=true (CG38 RC6: prevents infinite "Обновление...")
        byte[] genericDc4 = buildObfuscated2Header(4);
        ColgramTelegramWsBridge.Obfuscated2FrameSplitter s2 =
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(genericDc4, 64, -4, true);
        check(s2 != null && s2.rawDcId() == 4 && !s2.isMediaSession(),
                "forcePatchDc=true with -4 must preserve valid existing Main-DC +4");

        // 3. Different DC (-2 vs +4) MUST still overwrite to target +4
        byte[] mediaDc2 = buildObfuscated2Header(-2);
        ColgramTelegramWsBridge.Obfuscated2FrameSplitter s3 =
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(mediaDc2, 64, 4, true);
        check(s3 != null && s3.rawDcId() == 4,
                "forcePatchDc=true across different DCs must overwrite -2 with +4");

        // 4. Invalid/garbage existing DC MUST be patched
        byte[] garbageDc = buildObfuscated2Header(0x3377);
        ColgramTelegramWsBridge.Obfuscated2FrameSplitter s4 =
                ColgramTelegramWsBridge.Obfuscated2FrameSplitter.create(garbageDc, 64, -5, false);
        check(s4 != null && s4.rawDcId() == -5,
                "Invalid existing DC bytes must be patched to target -5");

        // 5. CDN detection in ColgramTelegramDcAddresses
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
        try {
            ColgramTelegramDcAddresses.applyDcOptions(
                    new int[]{203, 4},
                    new String[]{"91.105.192.100", "149.154.167.92"},
                    new boolean[]{false, true},
                    new boolean[]{true, false},
                    new boolean[]{false, false});
            check(ColgramTelegramDcAddresses.isCdnHost("91.105.192.100"),
                    "CDN DC 203 IP must be identified by isCdnHost");
            check(ColgramTelegramDcAddresses.signedDcIdFor("91.105.192.100") == 0,
                    "CDN DC 203 IP must remain signedDc=0");
            check(!ColgramTelegramDcAddresses.isCdnHost("149.154.167.92"),
                    "Production media DC4 IP must NOT be flagged as CDN");
        } finally {
            ColgramTelegramDcAddresses.clearDynamicMapForTest();
        }
    }

    private static void testSystemDpiOrphanListenerForceStop() throws Exception {
        ColgramDpiBypass.setActiveSystemDpiVpn(null);
        ColgramDpiBypass.closeActiveSystemDpiListener();
        check(!ColgramDpiBypass.hasActiveSystemDpiListener(),
                "No active system-dpi listener initially");
        check(!ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(null),
                "isSystemDpiActiveOrStopping(null) false when clean");

        // Allocate a real loopback CallListener and register it as activeSystemDpiListener (simulating zombie state)
        ColgramDpiBypass.CallListener zombie = new ColgramDpiBypass.CallListener(true);
        try {
            java.lang.reflect.Field f = ColgramDpiBypass.class.getDeclaredField("activeSystemDpiListener");
            f.setAccessible(true);
            f.set(null, zombie);
            check(ColgramDpiBypass.hasActiveSystemDpiListener(),
                    "hasActiveSystemDpiListener must detect live loopback listener");
            check(ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(null),
                    "isSystemDpiActiveOrStopping must return true when orphan CallListener is alive");

            ColgramCallSocksTunnel.forceStopSystemDpi(null);
            check(!ColgramDpiBypass.hasActiveSystemDpiListener(),
                    "forceStopSystemDpi must close orphan activeSystemDpiListener");
            check(!ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(null),
                    "isSystemDpiActiveOrStopping must return false after forceStopSystemDpi");
        } finally {
            zombie.close();
            ColgramDpiBypass.closeActiveSystemDpiListener();
            ColgramDpiBypass.setActiveSystemDpiVpn(null);
        }
    }

    private static void testAudioLoaderCircleAndIconContrastMatrix() {
        int[][] cases = {
                // {rawCircle, rawIcon, bubbleBg, cyber(1/0), outgoing(1/0)}
                {0xffb8cae0, 0xffb8cae0, 0xff16181e, 1, 0}, // Cyber incoming broken same-color
                {0xe6ffffff, 0xe6ffffff, 0xffc82032, 1, 1}, // Cyber outgoing broken same-color
                {0xffd92638, 0xffffffff, 0xff16181e, 1, 0}, // Cyber incoming fixed
                {0xffffffff, 0xff101418, 0xffc82032, 1, 1}, // Cyber outgoing fixed
                {0xffd8e4f4, 0xffd8e4f4, 0xff18222d, 0, 0}, // Dark incoming broken same-color
                {0xebffffff, 0xebffffff, 0xff2b5278, 0, 1}, // Dark outgoing broken same-color
                {0xff3b4350, 0xff3b4350, 0xffffffff, 0, 0}, // Light incoming broken same-color
                {0xff0a0d12, 0xff0a0d12, 0xffeeffde, 0, 1}, // Light green outgoing broken same-color
                {0xff4ea4f6, 0xffffffff, 0xff18222d, 0, 0}, // Dark blue incoming accent
                {0xff2474d6, 0xffffffff, 0xffffffff, 0, 0}, // Light blue incoming accent
                {0xff7d5fff, 0xff7d5fff, 0xff6c47d9, 0, 1}, // Saturated purple bubble
        };
        for (int i = 0; i < cases.length; i++) {
            int rawCircle = cases[i][0];
            int rawIcon = cases[i][1];
            int bubble = cases[i][2];
            boolean cyber = cases[i][3] == 1;
            boolean out = cases[i][4] == 1;

            int circle = ColgramThemePolicy.resolveMediaLoaderCircle(rawCircle, bubble, cyber, out);
            int icon = ColgramThemePolicy.resolveMediaLoaderIcon(rawIcon, circle);
            double circleVsBubble = ColgramThemePolicy.contrast(circle, bubble);
            double iconVsCircle = ColgramThemePolicy.contrast(icon, circle);
            check(circleVsBubble >= 3.0,
                    "Case " + i + ": circle vs bubble contrast must be >= 3.0, got " + circleVsBubble);
            check(iconVsCircle >= 4.5,
                    "Case " + i + ": icon vs circle contrast must be >= 4.5, got " + iconVsCircle);
        }

        // Bright linkLine preview accent (e.g. yellow / cyan / white) must NOT keep invisible white icon
        for (int linkBg : new int[]{0xffffeb3b, 0xff80deea, 0xffffffff, 0xff1e88e5, 0xff12161c}) {
            int icon = ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, linkBg);
            double c = ColgramThemePolicy.contrast(icon, linkBg);
            check(c >= 4.5, "linkLine circle 0x" + Integer.toHexString(linkBg) + " icon contrast >= 4.5, got " + c);
        }
    }

    private static void testBatteryProxyDohLocalDnsForegroundAndDefenderPolicies() {
        // RC-4B: passive proxy catalog suppression when local DPI is healthy & connected
        check(ColgramProxyManager.shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                        true, true, false, false, false, false),
                "Passive catalog work must be suppressed when local DPI bound & TG connected");
        check(!ColgramProxyManager.shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                        true, true, true, false, false, false),
                "Proxy screen visible must still allow catalog work");
        check(!ColgramProxyManager.shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                        true, true, false, true, false, false),
                "Manual scan must still allow catalog work");
        check(!ColgramProxyManager.shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                        true, true, false, false, true, false),
                "Auto-proxy enabled must still allow catalog work");
        check(!ColgramProxyManager.shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                        true, true, false, false, false, true),
                "Strict L3 whitelist must still allow catalog work");
        check(!ColgramProxyManager.shouldSuppressPassiveCatalogWorkWhenLocalHealthy(
                        true, false, false, false, false, false),
                "Disconnected Telegram must still allow catalog work");

        // RC-4C: dual network transition dedupe window (2.5s)
        check(ColgramProxyManager.shouldDedupeNetworkTransition(2, 2, 10_000L, 11_200L),
                "Same-transport transition within 2.5s must be deduped");
        check(!ColgramProxyManager.shouldDedupeNetworkTransition(2, 1, 10_000L, 11_200L),
                "Cross-transport transition must NOT be deduped");
        check(!ColgramProxyManager.shouldDedupeNetworkTransition(2, 2, 10_000L, 12_600L),
                "Transition after 2.5s window must NOT be deduped");

        // RC-4D: DoH wave fan-out & LocalDnsProxy SWR throttling
        check(ColgramDohResolver.computeDohWaveWidth(false, false, true) == 3,
                "Foreground unthrottled Wi-Fi DoH wave width == 3");
        check(ColgramDohResolver.computeDohWaveWidth(true, false, true) == 2,
                "Cellular DoH wave width capped to 2");
        check(ColgramDohResolver.computeDohWaveWidth(false, true, true) == 2,
                "Throttled DoH wave width capped to 2");
        check(ColgramDohResolver.computeDohWaveWidth(false, false, false) == 2,
                "Background DoH wave width capped to 2");
        check(ColgramDohResolver.computeDohMaxWaves(false, true) == 3,
                "Foreground unthrottled DoH max waves == 3");
        check(ColgramDohResolver.computeDohMaxWaves(true, true) == 2,
                "Throttled DoH max waves capped to 2");
        check(ColgramDohResolver.computeDohMaxWaves(false, false) == 2,
                "Background DoH max waves capped to 2");
        check(ColgramLocalDnsProxy.shouldSkipBackgroundSwrRefresh(true),
                "LocalDnsProxy must skip speculative SWR refresh when power throttled");
        check(!ColgramLocalDnsProxy.shouldSkipBackgroundSwrRefresh(false),
                "LocalDnsProxy keeps SWR refresh when unthrottled");

        // RC-4E: ForegroundService background heartbeat & SecurityDefender 24h startup cooldown
        check(ColgramForegroundService.BG_SCREEN_ON_HEARTBEAT_MS == 180_000L,
                "BG_SCREEN_ON_HEARTBEAT_MS must be 180_000L");
        check(ColgramForegroundService.computeBackgroundHeartbeatMs(false, true) == 180_000L,
                "Background screen-on heartbeat must be 180s");
        check(ColgramForegroundService.computeBackgroundHeartbeatMs(false, false) == 600_000L,
                "Background screen-off heartbeat must remain 600s");
        check(ColgramForegroundService.shouldSkipIdleBackgroundHeartbeatWork(false, false, true, true),
                "Background connected non-bot heartbeat must skip idle pollers/kicks");
        check(!ColgramForegroundService.shouldSkipIdleBackgroundHeartbeatWork(false, true, true, true),
                "Bot accounts must still run background heartbeat pollers");
        check(!ColgramForegroundService.shouldSkipIdleBackgroundHeartbeatWork(false, false, false, true),
                "Disconnected background account must still run recovery pollers");

        check(ColgramSecurityDefender.STARTUP_AUDIT_COOLDOWN_MS == 24L * 60L * 60L * 1000L,
                "SecurityDefender startup audit cooldown must be 24h");
        long t0 = 1_700_000_000_000L;
        check(ColgramSecurityDefender.shouldSkipStartupAutoHeal(t0, t0 + 3_600_000L),
                "Startup audit within 24h must be skipped");
        check(!ColgramSecurityDefender.shouldSkipStartupAutoHeal(t0, t0 + 24L * 60L * 60L * 1000L),
                "Startup audit at >= 24h must run");
        check(!ColgramSecurityDefender.shouldSkipStartupAutoHeal(0L, t0),
                "First-ever startup audit (last=0) must run");
    }
}
