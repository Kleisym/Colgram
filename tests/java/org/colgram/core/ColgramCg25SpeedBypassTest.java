package org.colgram.core;

import java.io.Closeable;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM verification suite for CG25-1 Waves 1–3:
 * - Wave 1: Transport WSS preference, ALL DCs 1..5 & media -1..-5 fast-path, cold-race 0ms preferredFragMode,
 *   DC1/DC3/DC5 parallel 2/3-mode race + single-failure non-blacklisting, expanded {2,-2,4,-4} + touched DC1/3/5
 *   prewarm, connectEdgeRace unique-IP deduplication, DoH IPv4-only AAAA skip, ColgramSocketConnectRace 192 cap
 * - Wave 2: Active cellular keepalive (60, 15, 4, 60_000), established-session tiny-ack false-reap immunity,
 *   hasLiveEstablishedMainDcSession(), single-epoch-bump onTransportSwitch, widened 12-permit / 400ms backoff
 * - Wave 3: Passive background catalog isolation off 127.0.0.1:9876, 15s post-connect settle delay,
 *   passive concurrency caps (3/4/2), and non-Telegram overflow eviction isolation
 */
public final class ColgramCg25SpeedBypassTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg25SpeedBypassTest failed [" + checks + "]: " + msg);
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
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testWave1TransportWssPreferenceAndAllDcFastPath();
            testWave1ColdRaceAndDc135ParallelModes();
            testWave1ExpandedPrewarmAndTouchedSecondaryDcs();
            testWave1UniqueEdgeRacePlanAndDohIpv4FastPath();
            testWave2ActiveCellularKeepaliveAndWidenedConnectBackoff();
            testWave2EstablishedTinyAckImmunityAndLiveMainDcCheck();
            testWave2SingleEpochBumpAndHintRestoreOnTransportSwitch();
            testWave3PassiveCatalogIsolationSettleAndCaps();
            testWave3NonTelegramOverflowNeverEvictsLiveTelegramSessions();
            System.out.println("ColgramCg25SpeedBypassTest PASSED (" + checks + " checks)");
        } finally {
            ColgramDohResolver.setIpv6RoutableOverrideForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.setWsPreferredForTransportForTest(false, false);
            ColgramDpiBypass.setWsPreferredForTransportForTest(true, false);
            ColgramDpiBypass.resetForTest();
            ColgramTelegramWsBridge.setCellularNetwork(false);
            ColgramTelegramWsBridge.resetNetworkState(false);
            ColgramTrafficSaver.resetForTest();
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testWave1TransportWssPreferenceAndAllDcFastPath() {
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramDpiBypass.setWsPreferredForTransportForTest(false, false);
        ColgramDpiBypass.setWsPreferredForTransportForTest(true, true);
        check(!ColgramDpiBypass.isWsPreferredForCurrentTransport(), "Wi-Fi starts false");
        ColgramDpiBypass.setCellularNetwork(true);
        check(ColgramDpiBypass.isWsPreferredForCurrentTransport(), "Cellular reflects persisted WSS preference");
        check(ColgramDpiBypass.isWsPreferredAnyBucket(), "isWsPreferredAnyBucket includes transport WSS preference");

        // Remove !isDc135 exclusion: when wsPreferredOnTransport || wsWorked, ALL DCs (incl. DC1/3/5) skip raw immediately!
        for (boolean isDc135 : new boolean[]{false, true}) {
            for (boolean cellular : new boolean[]{false, true}) {
                check(ColgramDpiBypass.shouldSkipRawForWsFast(
                                false, true, isDc135, false, true, false, false, false, 0, 0, cellular),
                        "wsPreferredOnTransport must skip raw immediately for isDc135=" + isDc135 + " cell=" + cellular);
                check(ColgramDpiBypass.shouldSkipRawForWsFast(
                                false, true, isDc135, false, false, false, false, true, 0, 0, cellular),
                        "wsWorked must skip raw immediately for isDc135=" + isDc135 + " cell=" + cellular);
                check(ColgramDpiBypass.shouldSkipRawForWsFast(
                                false, true, isDc135, false, false, false, false, false, 1, 0, cellular),
                        "1 raw failure (minRawFailures=1) must skip raw on cell=" + cellular + " isDc135=" + isDc135);
                check(!ColgramDpiBypass.shouldSkipRawForWsFast(
                                false, true, isDc135, false, true, false, true, true, 0, 0, cellular),
                        "External overlayActive=true must not skip raw solely on wsWorked/wsPreferredOnTransport");
                check(!ColgramDpiBypass.shouldSkipRawForWsFast(
                                false, true, isDc135, false, true, false, false, true, 1, 1, cellular),
                        "rawReplied > 0 must keep raw active when bucket is not explicitly wsPreferred");
            }
        }
        ColgramDpiBypass.setWsPreferredForTransportForTest(true, false);
        ColgramDpiBypass.setCellularNetwork(false);
    }

    private static void testWave1ColdRaceAndDc135ParallelModes() {
        long[] coldDelays = ColgramTelegramWsBridge.buildColdRaceDelaysMs();
        check(Arrays.equals(coldDelays, new long[]{0L, 0L, 0L, 150L}),
                "Cold stagger delays must be compressed to [0, 0, 0, 150]");

        // Restored Spoof-SNI hint MUST sit at slot 0 (0ms delay)!
        int[] coldSpoof = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, true);
        check(coldSpoof.length == 4 && coldSpoof[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                "Restored FRAG_SPOOF_SNI_TLSREC must launch at coldModes[0] (0ms)");
        check(coldSpoof[3] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                "FRAG_NO_SNI_TLSREC must occupy the +150ms slot when not preferred");

        // Default Real-SNI cold start still launches Spoof-SNI at t=0ms (slot <= 2)!
        int[] coldDefault = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, true);
        check(coldDefault[0] == ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, "Default starts with real-SNI");
        boolean spoofAtZero = false;
        for (int i = 0; i < 3; i++) {
            if (coldDefault[i] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC && coldDelays[i] == 0L) {
                spoofAtZero = true;
            }
        }
        check(spoofAtZero, "Cold start must launch FRAG_SPOOF_SNI_TLSREC at 0ms alongside real-SNI");

        // DC1/DC3/DC5 parallel race modes: Real-SNI preferred -> includes Spoof-SNI at 120ms & No-SNI at 260ms
        int[] dc135FromReal = ColgramTelegramWsBridge.buildSecondaryDcRaceModes(
                ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI, true);
        long[] dc135DelaysReal = ColgramTelegramWsBridge.buildSecondaryDcRaceDelaysMs(dc135FromReal.length);
        check(dc135FromReal.length == 3
                        && dc135FromReal[0] == ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI
                        && dc135FromReal[1] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC
                        && dc135FromReal[2] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                "DC1/3/5 from Real-SNI must race [Real-SNI, Spoof-SNI, No-SNI]");
        check(dc135DelaysReal[0] == 0L && dc135DelaysReal[1] == 45L,
                "CG46: DC1/3/5 parallel race must stagger fast at 0ms / 45ms");

        // DC1/DC3/DC5 when Spoof-SNI is already network-proven -> [Spoof-SNI, Real-SNI, No-SNI] at [0ms, 45ms, 100ms]
        int[] dc135FromSpoof = ColgramTelegramWsBridge.buildSecondaryDcRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, true);
        check(dc135FromSpoof.length == 3
                        && dc135FromSpoof[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC
                        && dc135FromSpoof[1] == ColgramTelegramWsBridge.FRAG_TLS_RECORD_SNI
                        && dc135FromSpoof[2] == ColgramTelegramWsBridge.FRAG_NO_SNI_TLSREC,
                "CG46: DC1/3/5 with Spoof-SNI preferred must lead with Spoof-SNI and fallback across 3 modes");
    }

    private static void testWave1ExpandedPrewarmAndTouchedSecondaryDcs() {
        ColgramTelegramWsBridge.resetNetworkState(false);
        check(Arrays.equals(ColgramTelegramWsBridge.PREWARM_TARGET_DCS, new int[]{1, 2, 3, 4, 5, -2, -4, -5}),
                "PREWARM_TARGET_DCS must cover {1, 2, 3, 4, 5, -2, -4, -5}");
        check(Arrays.equals(ColgramTelegramWsBridge.CELLULAR_PREWARM_TARGET_DCS, new int[]{1, 2, 3, 4, 5, -2, -4}),
                "CELLULAR_PREWARM_TARGET_DCS must cover {1, 2, 3, 4, 5, -2, -4}");

        ColgramTelegramWsBridge.setCellularNetwork(false);
        for (int dc : new int[]{2, 4}) {
            check(ColgramTelegramWsBridge.prewarmMaxFor(dc, false) == 1,
                    "Base prewarmMaxFor(" + dc + ",false) == 1");
            check(ColgramTelegramWsBridge.prewarmMaxFor(dc, true) == 2,
                    "Base prewarmMaxFor(" + dc + ",true) == 2");
            for (boolean media : new boolean[]{false, true}) {
                check(ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, media) == 2,
                        "Wi-Fi effectivePrewarmCapFor(" + dc + "," + media + ") == 2");
            }
        }
        ColgramTelegramWsBridge.setCellularNetwork(true);
        ColgramTelegramWsBridge.setForegroundOverrideForTest(Boolean.TRUE);
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
        check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, false) == 1,
                "Cellular MODE_SMART primary Main-DC2 effectivePrewarmCapFor(2,false) == 1");
        for (int dc : new int[]{1, 3, 4, 5}) {
            check(ColgramTelegramWsBridge.effectivePrewarmCapFor(dc, false) == 0,
                    "Cellular MODE_SMART non-primary Main-DC" + dc + " effectivePrewarmCapFor == 0");
        }
        check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1,
                "Cellular MODE_SMART active media effectivePrewarmCapFor(2,true) == 1");
        check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 0,
                "Cellular MODE_SMART non-active media effectivePrewarmCapFor(4,true) == 0");
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
        check(ColgramTelegramWsBridge.effectivePrewarmCapFor(2, true) == 1,
                "MODE_OFF cellular foreground media effectivePrewarmCapFor(2,true) == 1");
        check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, false) == 1,
                "MODE_OFF cellular DC4 control effectivePrewarmCapFor(4,false) == 1");
        check(ColgramTelegramWsBridge.effectivePrewarmCapFor(4, true) == 1,
                "MODE_OFF cellular DC4 media effectivePrewarmCapFor(4,true) == 1");
        ColgramTrafficSaver.resetForTest();
        ColgramTelegramWsBridge.setForegroundOverrideForTest(null);
        ColgramTelegramWsBridge.setCellularNetwork(false);

        // DC1/DC3/DC5: Main control 1 across all 5 DCs; secondary media 0 until touched; DC5 media cap 2
        check(ColgramTelegramWsBridge.prewarmMaxFor(5, true) == 2,
                "DC5 media is always prewarmed with cap 2");
        check(ColgramTelegramWsBridge.prewarmMaxFor(5, false) == 1,
                "CG46: Control bucket of DC5 is prewarmed (1)");
        for (int secDc : new int[]{1, 3}) {
            check(ColgramTelegramWsBridge.prewarmMaxFor(secDc, true) == 0,
                    "Untouched DC" + secDc + " media starts at 0");
            ColgramTelegramWsBridge.markSecondaryDcTouched(secDc, true);
            check(ColgramTelegramWsBridge.prewarmMaxFor(secDc, true) == 1,
                    "Touched DC" + secDc + " media allows 1 on-demand standby socket");
            check(ColgramTelegramWsBridge.prewarmMaxFor(secDc, false) == 1,
                    "CG46: Control bucket of DC" + secDc + " is prewarmed (1)");
        }
        ColgramTelegramWsBridge.resetNetworkState(false);
        check(ColgramTelegramWsBridge.prewarmMaxFor(1, true) == 0,
                "resetNetworkState must clear touched secondary media buckets");
        check(ColgramTelegramWsBridge.prewarmMaxFor(1, false) == 1,
                "CG46: Control bucket of DC1 stays prewarmed after resetNetworkState");
    }

    private static void testWave1UniqueEdgeRacePlanAndDohIpv4FastPath() throws Exception {
        List<ColgramTelegramWsBridge.EdgeEndpoint> single = Arrays.asList(
                new ColgramTelegramWsBridge.EdgeEndpoint("149.154.167.220", "kws2.web.telegram.org"),
                new ColgramTelegramWsBridge.EdgeEndpoint("149.154.167.220", "kws4.web.telegram.org"));
        List<ColgramTelegramWsBridge.EdgeEndpoint> plan1 = ColgramTelegramWsBridge.buildUniqueEdgeRacePlan(single);
        check(plan1.size() == 1 && "149.154.167.220".equals(plan1.get(0).ip),
                "Single-IP candidate list must NEVER duplicate ep0 4x in connectEdgeRace");

        List<ColgramTelegramWsBridge.EdgeEndpoint> multi = Arrays.asList(
                new ColgramTelegramWsBridge.EdgeEndpoint("149.154.167.220", "kws2.web.telegram.org"),
                new ColgramTelegramWsBridge.EdgeEndpoint("2001:67c:4e8:f004::9", "kws2.web.telegram.org"),
                new ColgramTelegramWsBridge.EdgeEndpoint("149.154.174.100", "kws2.web.telegram.org"),
                new ColgramTelegramWsBridge.EdgeEndpoint("149.154.170.100", "kws2.web.telegram.org"),
                new ColgramTelegramWsBridge.EdgeEndpoint("149.154.167.220", "kws2-1.web.telegram.org"));
        List<ColgramTelegramWsBridge.EdgeEndpoint> plan4 = ColgramTelegramWsBridge.buildUniqueEdgeRacePlan(multi);
        check(plan4.size() == 4, "4 distinct edge IPs must all remain in race plan");

        // DoH IPv4-only fast path & ColgramSocketConnectRace pool capacity
        ColgramDohResolver.setIpv6RoutableOverrideForTest(Boolean.FALSE);
        check(!ColgramDohResolver.hasRoutableIpv6ForCurrentSocket(false),
                "IPv6 routable override false must report IPv4-only");
        InetAddress[] lit = ColgramDohResolver.resolveWithIpv6("149.154.167.220");
        check(lit != null && lit.length == 1 && "149.154.167.220".equals(lit[0].getHostAddress()),
                "resolveWithIpv6 literal fast-path works cleanly");
        ColgramDohResolver.setIpv6RoutableOverrideForTest(null);

        check(ColgramSocketConnectRace.racePoolMaxThreadsForTest() == 192,
                "ColgramSocketConnectRace pool cap must be raised to 192");
        CountDownLatch ran = new CountDownLatch(1);
        List<Future<?>> futs = new ArrayList<>();
        check(ColgramSocketConnectRace.submitRaceTask(futs, ran::countDown), "submitRaceTask must succeed");
        check(ran.await(2, TimeUnit.SECONDS), "submitted race task must execute");
    }

    private static void testWave2ActiveCellularKeepaliveAndWidenedConnectBackoff() throws Exception {
        int[] ka = ColgramDpiBypass.activeKeepaliveParamsForTest();
        check(Arrays.equals(ka, new int[]{24, 6, 3, 45_000}),
                "Active foreground keepalive must use RU LTE CGNAT-safe (<28s) idle and 45s LTE-fade user timeout: (24, 6, 3, 45_000)");

        Field cfField = ColgramDpiBypass.class.getDeclaredField("connectFailures");
        cfField.setAccessible(true);
        ColgramConnectFailureBackoff cf = (ColgramConnectFailureBackoff) cfField.get(null);
        cf.clear();
        String ep = "149.154.167.51:443";
        long now = 500_000L;
        List<ColgramConnectFailureBackoff.Decision> grants = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ColgramConnectFailureBackoff.Decision d = cf.acquire(ep, now);
            check(d.granted() && !d.coalesced(), "Concurrent DC socket #" + (i + 1) + " must be granted up to 12");
            grants.add(d);
        }
        ColgramConnectFailureBackoff.Decision d13 = cf.acquire(ep, now);
        check(!d13.granted() && d13.coalesced(), "13th simultaneous dial to identical endpoint coalesces");
        long firstBackoffMs = cf.finish(ep, grants.get(0).ticket(), false, now + 5L);
        check(firstBackoffMs == 400L, "Base failure lockout must be tightened to 400ms, got " + firstBackoffMs);
        for (int i = 1; i < grants.size(); i++) {
            cf.release(ep, grants.get(i).ticket());
        }
        cf.clear();
    }

    private static void testWave2EstablishedTinyAckImmunityAndLiveMainDcCheck() {
        ColgramDpiBypass.closeAllActiveSessions();
        long t0 = 1_000_000L;

        // 1) Established main-DC session receives valid MTProto RX, then sends a 32B one-way msgs_ack + 0B flush marker
        DummySocket estClient = new DummySocket();
        DummyCloseable estUp = new DummyCloseable();
        ColgramDpiBypass.ActiveSession estMain =
                ColgramDpiBypass.registerActiveSessionAt(estClient, estUp, true, true, false, t0);
        estMain.onClientTx(t0, 128);
        estMain.onUpstreamRx(t0 + 50L);
        estMain.onClientTx(t0 + 1_000L, 32); // one-way MTProto msgs_ack (< 48B, expects NO server reply!)
        estMain.onClientTx(t0 + 1_001L, 0);

        // 2) Unestablished half-open session (never received RX) sending 68B handshake
        DummySocket halfClient = new DummySocket();
        DummyCloseable halfUp = new DummyCloseable();
        ColgramDpiBypass.ActiveSession halfOpen =
                ColgramDpiBypass.registerActiveSessionAt(halfClient, halfUp, true, false, false, t0);
        halfOpen.onClientTx(t0, 68);

        // Cellular 4s blip reap MUST reap halfOpen, MUST NOT reap estMain!
        int reaped4s = ColgramDpiBypass.reapStaleSessionsAt(t0 + 6_000L, 4_000L, 0L);
        check(reaped4s == 1, "4s cellular blip reap must reap only half-open session, got " + reaped4s);
        check(halfUp.closed.get(), "Unestablished half-open session must close");
        check(!estUp.closed.get() && !estClient.isClosed(),
                "Established session with tiny one-way msgs_ack must survive 4s reap");

        // 25s stall reap and 45s watchdog reap MUST ALSO spare estMain!
        check(ColgramDpiBypass.reapStaleSessionsAt(t0 + 30_000L, 25_000L, 0L) == 0,
                "Established session with one-way ack must survive 25s reap");
        check(ColgramDpiBypass.reapStaleSessionsAt(t0 + 50_000L, 45_000L, 0L) == 0,
                "Established session with one-way ack must survive 45s watchdog reap");

        // Verify live main-DC session detector with current monotonic clock
        ColgramDpiBypass.closeAllActiveSessions();
        long realNow = System.currentTimeMillis();
        DummySocket liveCli = new DummySocket();
        DummyCloseable liveUp = new DummyCloseable();
        ColgramDpiBypass.ActiveSession liveMain =
                ColgramDpiBypass.registerActiveSession(liveCli, liveUp, true, true, false);
        check(!ColgramDpiBypass.hasLiveEstablishedMainDcSession(),
                "Unestablished main-DC session (0 RX) must not report established");
        liveMain.onUpstreamRx(realNow);
        // Refresh with safeElapsedRealtime via a 2nd register+rx check
        ColgramDpiBypass.closeAllActiveSessions();
        DummySocket liveCli2 = new DummySocket();
        DummyCloseable liveUp2 = new DummyCloseable();
        ColgramDpiBypass.ActiveSession liveMain2 =
                ColgramDpiBypass.registerActiveSession(liveCli2, liveUp2, true, true, false);
        liveMain2.onUpstreamRx(liveMain2.createdAtMs);
        check(ColgramDpiBypass.hasLiveEstablishedMainDcSession(),
                "Main-DC session with verified RX must report hasLiveEstablishedMainDcSession() == true");
        ColgramDpiBypass.closeAllActiveSessions();
    }

    private static void testWave2SingleEpochBumpAndHintRestoreOnTransportSwitch() {
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramDpiBypass.persistWssHint(true, ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, 2);
        long beforeEpoch = ColgramDpiBypass.currentNetworkEpoch();
        ColgramDpiBypass.onTransportSwitch(true);
        long afterEpoch = ColgramDpiBypass.currentNetworkEpoch();
        check((afterEpoch - beforeEpoch) == 1L,
                "onTransportSwitch must bump networkEpoch exactly ONCE, delta=" + (afterEpoch - beforeEpoch));
        check(ColgramTelegramWsBridge.preferredFragModeForTest() == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC,
                "onTransportSwitch(true) must restore persisted cellular FRAG_SPOOF_SNI_TLSREC");
        ColgramDpiBypass.resetPersistedHintsForTest();
        ColgramDpiBypass.setCellularNetwork(false);
    }

    private static void testWave3PassiveCatalogIsolationSettleAndCaps() {
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        check(ColgramProxyManager.catalogDiscoveryNeeded(),
                "Passive catalog discovery stays enabled when autoProxyEnabled=false");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false),
                "CG26: automatic catalog scan routes through dedicated bounded CATALOG_BYPASS_SLOTS lane");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(true, false),
                "Manual scan permits 127.0.0.1:9876 bypass probes");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, true),
                "Strict-L3 rescue permits 127.0.0.1:9876 bypass probes");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false, true, false, false),
                "5-arg predicate permits auto local bypass when bound and no external/overlay VPN");
        check(!ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false, false, false, false),
                "5-arg predicate blocks local bypass when 127.0.0.1:9876 is unbound");
        check(!ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(true, false, true, true, false),
                "5-arg predicate blocks local bypass when external system VPN is active");
        check(!ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(true, false, true, false, true),
                "5-arg predicate blocks local bypass when overlay VPN is active");

        check(ColgramProxyManager.shouldThrottlePassiveCatalogForLiveDpi(false, false, false, true),
                "Passive catalog throttles concurrency when local DPI is bound & autoProxy=false");
        check(!ColgramProxyManager.shouldThrottlePassiveCatalogForLiveDpi(true, false, false, true),
                "Manual catalog scan uses full concurrency");
        check(ColgramProxyManager.PASSIVE_FEED_CONCURRENCY == 3
                        && ColgramProxyManager.PASSIVE_SELECTION_TCP_CONCURRENCY == 4
                        && ColgramProxyManager.PASSIVE_GUEST_PROBE_CONCURRENCY == 2,
                "Passive concurrency caps must be 3 feeds / 4 TCP / 2 guest lanes");

        // Connected for only 4s (< 15s settle) -> defers by 11s
        long wait4s = ColgramProxyManager.passiveCatalogDeferDelayMs(
                false, false, false, true, false, 3 /* TG_STATE_CONNECTED */, 10_000L, 5_000L, 14_000L);
        check(wait4s == 11_000L, "Connected 4s ago must defer passive catalog by 11000ms, got " + wait4s);

        // Connected for 16s (>= 15s settled) -> 0ms defer
        long wait16s = ColgramProxyManager.passiveCatalogDeferDelayMs(
                false, false, false, true, false, 3 /* TG_STATE_CONNECTED */, 10_000L, 5_000L, 26_000L);
        check(wait16s == 0L, "Connected >=15s must allow passive catalog immediately, got " + wait16s);

        // Manual or strict-L3 -> 0ms defer even before 15s
        check(ColgramProxyManager.passiveCatalogDeferDelayMs(
                true, false, false, true, false, 3, 10_000L, 5_000L, 11_000L) == 0L,
                "Manual scan must never defer");
        check(ColgramProxyManager.passiveCatalogDeferDelayMs(
                false, true, false, true, false, 1, 0L, 5_000L, 6_000L) == 0L,
                "Strict-L3 rescue must never defer");
    }

    private static void testWave3NonTelegramOverflowNeverEvictsLiveTelegramSessions() {
        ColgramDpiBypass.closeAllActiveSessions();
        long t0 = 2_000_000L;
        List<DummyCloseable> tgUpstreams = new ArrayList<>();
        for (int i = 0; i < ColgramDpiBypass.MAX_ACTIVE_SESSIONS; i++) {
            DummySocket cli = new DummySocket();
            DummyCloseable up = new DummyCloseable();
            tgUpstreams.add(up);
            ColgramDpiBypass.ActiveSession s =
                    ColgramDpiBypass.registerActiveSessionAt(cli, up, true, i == 0, false, t0 + i);
            s.onUpstreamRx(t0 + i);
        }
        check(ColgramDpiBypass.activeSessionCountForTest() == ColgramDpiBypass.MAX_ACTIVE_SESSIONS,
                "160 live Telegram sessions registered");

        // Flood 24 non-Telegram (proxy-hop / feed) sessions past MAX_ACTIVE_SESSIONS:
        // ZERO live Telegram sessions may be evicted!
        int nonTgEvicted = 0;
        List<DummyCloseable> nonTgUpstreams = new ArrayList<>();
        for (int k = 0; k < 24; k++) {
            DummySocket probeCli = new DummySocket();
            DummyCloseable probeUp = new DummyCloseable();
            nonTgUpstreams.add(probeUp);
            ColgramDpiBypass.registerActiveSessionAt(probeCli, probeUp, false, false, false, t0 + 10_000L + k);
        }
        for (DummyCloseable tgUp : tgUpstreams) {
            check(!tgUp.closed.get(), "Live Telegram session must NEVER be evicted by non-Telegram probe session");
        }
        for (DummyCloseable pUp : nonTgUpstreams) {
            if (pUp.closed.get()) nonTgEvicted++;
        }
        check(nonTgEvicted == 24, "All 24 overflow non-Telegram probe sessions must be evicted instead, got " + nonTgEvicted);
        check(ColgramDpiBypass.activeSessionCountForTest() == ColgramDpiBypass.MAX_ACTIVE_SESSIONS,
                "Active session pool stays capped at MAX_ACTIVE_SESSIONS");
        ColgramDpiBypass.closeAllActiveSessions();
    }
}
