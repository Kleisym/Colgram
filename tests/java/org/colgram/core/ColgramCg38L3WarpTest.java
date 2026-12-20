package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Pure-JVM regression suite for Colgram CG38 Engineer 2 (RC1, RC3, RC5 + Auto WARP MASQUE H2 Rescue):
 * 1. RC1: Watchdog local-stall / reconnect while OS is online NEVER calls native_setNetworkAvailable(false)
 *    (killing the "Подключение прокси" <-> 5s "Ожидание сети" loop), instead resetting wedged local
 *    sessions + tgnetSoftResume(); real OS offline still toggles network unavailable.
 * 2. RC3: RELAY_SOURCES_SOCKS is deduplicated with fast curated feeds first (no duplicate proxifly
 *    mirrors in wave 0), harvest budget raised to 96 relays / 2500ms SOCKS5 / 2800ms HTTP / 6500ms wave
 *    gate, httpGetL3Fast skips 127.0.0.1:9876 under strictL3, cooldown scales 10s->20s->45s->60s, and
 *    ForegroundService disconnected refresh is allowed.
 * 3. RC5: ColgramWarpMasqueTunnel.resolveActiveInternetIpv4 / selectBindAddressForDial skips MediaTek
 *    VoLTE IMS ccmni0 and rmnet_ims/ims/epdg/v4-* interfaces, prefers ConnectivityManager active Internet
 *    IPv4, returns wildcard "" on real non-emulator cellular, and hints 162.159.198.1:443 on strict-L3 LTE.
 * 4. Universal Zero-Churn Auto WARP MASQUE H2 Rescue: spins up local SOCKS5 bridge 127.0.0.1:<port>
 *    on strict-L3 carriers, injects it as slot-0 priority relay without persisting loopback to disk,
 *    and cleanly returns to direct WSS on Wi-Fi switch.
 */
public final class ColgramCg38L3WarpTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg38L3WarpTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static String extractFeedRepoKey(String url) {
        if (url == null) return "";
        String lower = url.toLowerCase();
        if (lower.contains("proxifly")) return "proxifly";
        if (lower.contains("monosans")) return "monosans";
        if (lower.contains("openproxylist")) return "openproxylist";
        if (lower.contains("proxyscrape")) return "proxyscrape";
        if (lower.contains("geonode")) return "geonode";
        if (lower.contains("hookzof")) return "hookzof";
        if (lower.contains("thespeedx")) return "thespeedx";
        if (lower.contains("vakhov")) return "vakhov";
        if (lower.contains("zloi-user")) return "zloi-user";
        if (lower.contains("roosterkid")) return "roosterkid";
        if (lower.contains("jetkai")) return "jetkai";
        return lower;
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        try {
            testWatchdogLocalStallNeverTogglesNetworkUnavailable();
            testL3RelayHarvestFeedsDeduplicatedAndBudgeted();
            testWarpMasqueLocalAddressSkipsImsInterface();
            testStrictL3AutoWarpMasqueLocalBridgeTriggerAndWifiReturn();
            testMasqueH2CryptoAndHpackPrimitives();
            System.out.println("ColgramCg38L3WarpTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeStarterForTest(null);
            ColgramWarpMasqueTunnel.stopLocalSocksBridge();
            ColgramDpiBypass.stop();
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramProxyManager.clearPoolsForTest();
            ColgramProxyManager.setNetworkOfflineForTest(false);
            ColgramProxyManager.resetReconnectCountersForTest(null);
            ColgramConfig.resetForTest();
            ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        }
    }

    private static void testWatchdogLocalStallNeverTogglesNetworkUnavailable() {
        check(!ColgramProxyManager.shouldToggleNetworkUnavailableOnReconnect(false, true),
                "Online OS (!defaultNetworkLost && online) must NEVER toggle native_setNetworkAvailable(false)");
        check(ColgramProxyManager.shouldToggleNetworkUnavailableOnReconnect(true, true),
                "defaultNetworkLost==true must toggle native_setNetworkAvailable(false)");
        check(ColgramProxyManager.shouldToggleNetworkUnavailableOnReconnect(false, false),
                "ConnectivityManager offline (!online) must toggle native_setNetworkAvailable(false)");
        check(ColgramProxyManager.shouldToggleNetworkUnavailableOnReconnect(true, false),
                "Both offline must toggle native_setNetworkAvailable(false)");

        // Online local stall reconnect -> RST local sessions + soft resume, ZERO setNetworkAvailable(false)
        ColgramProxyManager.setNetworkOfflineForTest(false);
        ColgramProxyManager.resetReconnectCountersForTest(Boolean.TRUE);
        ColgramProxyManager.invokeForceReconnectForTest("local base stalled");
        check(ColgramProxyManager.getTestSetNetworkUnavailableCount() == 0,
                "Online local base stalled must NEVER call native_setNetworkAvailable(false)");
        check(ColgramProxyManager.getTestResetLocalSessionsCount() == 1,
                "Online local base stalled must reset wedged local sessions via RST");
        check(ColgramProxyManager.getTestSoftResumeCount() == 1,
                "Online local base stalled must invoke tgnetSoftResume");

        // Second stall type ("updating") while online -> still ZERO setNetworkAvailable(false)
        ColgramProxyManager.resetReconnectCountersForTest(Boolean.TRUE);
        ColgramProxyManager.invokeForceReconnectForTest("local base updating stalled");
        check(ColgramProxyManager.getTestSetNetworkUnavailableCount() == 0,
                "Online updating stall must NEVER call native_setNetworkAvailable(false)");
        check(ColgramProxyManager.getTestResetLocalSessionsCount() == 1,
                "Online updating stall must reap wedged updating local sessions");
        check(ColgramProxyManager.getTestSoftResumeCount() == 1,
                "Online updating stall must invoke tgnetSoftResume");

        // Hard network change while online -> still ZERO setNetworkAvailable(false)
        ColgramProxyManager.resetReconnectCountersForTest(Boolean.TRUE);
        ColgramProxyManager.invokeForceReconnectForTest("cellular transport changed");
        check(ColgramProxyManager.getTestSetNetworkUnavailableCount() == 0,
                "Online cellular handoff must NEVER flash WaitingForNetwork via setNetworkAvailable(false)");
        check(ColgramProxyManager.getTestResetLocalSessionsCount() == 1,
                "Online cellular handoff must RST stale local sessions");

        // Real OS offline -> MUST still execute setNetworkAvailable(false) path
        ColgramProxyManager.setNetworkOfflineForTest(true);
        ColgramProxyManager.resetReconnectCountersForTest(Boolean.FALSE);
        ColgramProxyManager.invokeForceReconnectForTest("network available");
        check(ColgramProxyManager.getTestSetNetworkUnavailableCount() == 1,
                "Real OS offline (defaultNetworkLost==true) must retain native_setNetworkAvailable(false)");

        ColgramProxyManager.setNetworkOfflineForTest(false);
        ColgramProxyManager.resetReconnectCountersForTest(null);
    }

    private static void testL3RelayHarvestFeedsDeduplicatedAndBudgeted() throws Exception {
        String[] socksFeeds = ColgramProxyManager.RELAY_SOURCES_SOCKS;
        check(socksFeeds != null && socksFeeds.length >= 8,
                "RELAY_SOURCES_SOCKS must contain >= 8 distinct sources");

        // Fast curated feeds FIRST (monosans, openproxylist, proxyscrape, geonode); NO proxifly in top 4
        check(socksFeeds[0].toLowerCase().contains("monosans"),
                "RELAY_SOURCES_SOCKS[0] must be fast curated monosans feed");
        check(socksFeeds[1].toLowerCase().contains("openproxylist"),
                "RELAY_SOURCES_SOCKS[1] must be fast curated openproxylist feed");
        check(socksFeeds[2].toLowerCase().contains("proxyscrape"),
                "RELAY_SOURCES_SOCKS[2] must be fast curated proxyscrape feed");
        check(socksFeeds[3].toLowerCase().contains("geonode"),
                "RELAY_SOURCES_SOCKS[3] must be fast curated geonode feed");

        // Zero duplicate proxifly mirrors anywhere in RELAY_SOURCES_SOCKS
        int proxiflyCount = 0;
        for (String url : socksFeeds) {
            if ("proxifly".equals(extractFeedRepoKey(url))) proxiflyCount++;
        }
        check(proxiflyCount <= 1,
                "RELAY_SOURCES_SOCKS must NEVER contain duplicate proxifly mirrors (found " + proxiflyCount + ")");

        // Wave 0 feed indices must all resolve to distinct upstream repos
        List<Integer> wave0 = ColgramProxyPolicy.feedIndices(socksFeeds.length, 3, 0);
        Set<String> wave0Repos = new HashSet<>();
        for (int idx : wave0) {
            String repo = extractFeedRepoKey(socksFeeds[idx]);
            check(wave0Repos.add(repo), "Wave 0 feed repo duplicated: " + repo);
            check(!"proxifly".equals(repo), "Wave 0 must not spend a slot on 6500-line proxifly dump");
        }

        // Harvest budget capped to 48 relays/pass (CG49 responsive strict-L3 recovery)
        check(ColgramProxyManager.MAX_L3_HARVEST_RELAYS_PER_PASS == 48,
                "MAX_L3_HARVEST_RELAYS_PER_PASS must be 48");
        check(ColgramProxyManager.relayProbeTimeoutMs(true) == 2_500,
                "SOCKS5 probe timeout must be 2500ms");
        check(ColgramProxyManager.relayProbeTimeoutMs(false) == 2_800,
                "HTTP CONNECT probe timeout must be 2800ms");
        check(ColgramProxyManager.L3_HARVEST_WAVE_AWAIT_MS == 6_500L,
                "L3 harvest wave gate must be 6500ms");

        // httpGetL3Fast loopback bridge bypass under strictL3
        check(!ColgramProxyManager.shouldUseLoopbackBridgeInL3FastFetch(true, true, false, false),
                "strictL3WhitelistDetected==true must NEVER route httpGetL3Fast through 127.0.0.1:9876");
        check(ColgramProxyManager.shouldUseLoopbackBridgeInL3FastFetch(false, true, false, false),
                "Non-strict-L3 with local bypass bound may use loopback bridge in httpGetL3Fast");
        check(!ColgramProxyManager.shouldUseLoopbackBridgeInL3FastFetch(false, true, true, false),
                "System VPN active must not use loopback bridge in httpGetL3Fast");

        // Exponential cooldown 15s -> 30s -> 60s -> 90s cap (CG49 responsive strict-L3 recovery)
        Field streakField = ColgramProxyManager.class.getDeclaredField("l3ZeroRelayStreak");
        streakField.setAccessible(true);
        int prev = streakField.getInt(null);
        try {
            streakField.setInt(null, 0);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 15_000L, "streak=0 -> 15s");
            streakField.setInt(null, 1);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 30_000L, "streak=1 -> 30s");
            streakField.setInt(null, 2);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 60_000L, "streak=2 -> 60s");
            streakField.setInt(null, 3);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 90_000L, "streak=3 -> 90s cap");
            streakField.setInt(null, 12);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 90_000L, "streak=12 must remain capped at 90s");
        } finally {
            streakField.setInt(null, prev);
        }

        // ForegroundService running + disconnected must be allowed to refresh L3 relays
        check(ColgramProxyManager.shouldAllowL3RelayRefresh(false, false, true, false),
                "ColgramForegroundService running while disconnected must allow L3 relay refresh");
        check(!ColgramProxyManager.shouldAllowL3RelayRefresh(false, false, true, true),
                "Background ForegroundService while already connected must not churn L3 relay refresh");
        check(ColgramProxyManager.shouldAllowL3RelayRefresh(true, false, false, true),
                "Foreground UI activity must allow L3 relay refresh");
    }

    private static void testWarpMasqueLocalAddressSkipsImsInterface() {
        // Disallowed interface filter
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("lo"), "lo disallowed");
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("tun0"), "tun0 disallowed");
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("wg0"), "wg0 disallowed");
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("rmnet_ims0"), "rmnet_ims0 disallowed");
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("ims0"), "ims0 disallowed");
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("epdg0"), "epdg0 disallowed");
        check(ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("v4-ccmni2"), "v4-ccmni2 disallowed");
        check(!ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("ccmni2"), "ccmni2 allowed");
        check(!ColgramWarpMasqueTunnel.isDisallowedBindInterfaceName("wlan0"), "wlan0 allowed");

        check(ColgramWarpMasqueTunnel.isFallbackSuspectImsInterface("ccmni0"),
                "MediaTek ccmni0 must be flagged as fallback suspect IMS interface");
        check(!ColgramWarpMasqueTunnel.isFallbackSuspectImsInterface("ccmni2"),
                "ccmni2 must not be flagged as suspect IMS");

        // Exact TECNO LI6 Android 15 YOTA LTE interface snapshot from #1280
        List<ColgramWarpMasqueTunnel.InterfaceCandidate> tecnoCandidates = Arrays.asList(
                new ColgramWarpMasqueTunnel.InterfaceCandidate("lo", "127.0.0.1"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("ccmni0", "12.97.159.248"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("rmnet_ims0", "10.200.0.5"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("ims0", "10.200.0.6"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("epdg0", "10.200.0.7"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("v4-ccmni2", "192.0.0.4"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("tun0", "10.0.0.2"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("ccmni2", "10.164.164.30")
        );

        // Active CM network ccmni2 -> resolves 10.164.164.30, NEVER ccmni0 12.97.159.248
        String activeResolved = ColgramWarpMasqueTunnel.resolveActiveInternetIpv4(
                "ccmni2", Collections.singletonList("10.164.164.30"), tecnoCandidates);
        check("10.164.164.30".equals(activeResolved),
                "Active Internet ccmni2 must resolve 10.164.164.30, got: " + activeResolved);

        // Fallback enumeration without CM active network -> STILL skips ccmni0 + IMS and picks ccmni2
        String fallbackResolved = ColgramWarpMasqueTunnel.resolveActiveInternetIpv4(
                null, null, tecnoCandidates);
        check("10.164.164.30".equals(fallbackResolved),
                "Fallback enumeration must skip ccmni0/IMS and pick 10.164.164.30, got: " + fallbackResolved);

        // Only IMS interfaces present -> returns "" (wildcard), NEVER binds ccmni0!
        List<ColgramWarpMasqueTunnel.InterfaceCandidate> onlyIms = Arrays.asList(
                new ColgramWarpMasqueTunnel.InterfaceCandidate("ccmni0", "12.97.159.248"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("rmnet_ims0", "10.200.0.5"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("epdg0", "10.200.0.7")
        );
        check("".equals(ColgramWarpMasqueTunnel.resolveActiveInternetIpv4(null, null, onlyIms)),
                "Only-IMS interface list must fall back to empty wildcard bind, never ccmni0");

        // Real non-emulator cellular device without conflicting VPN -> wildcard "" for Android netd fwmark
        String realCellBind = ColgramWarpMasqueTunnel.selectBindAddressForDial(
                "ccmni2", Collections.singletonList("10.164.164.30"),
                true, false, false, tecnoCandidates);
        check("".equals(realCellBind),
                "Real non-emulator cellular must return wildcard \"\" for netd fwmark table routing, got: " + realCellBind);

        // Emulator cellular -> explicit ccmni2 IPv4
        String emuCellBind = ColgramWarpMasqueTunnel.selectBindAddressForDial(
                "ccmni2", Collections.singletonList("10.164.164.30"),
                true, false, true, tecnoCandidates);
        check("10.164.164.30".equals(emuCellBind),
                "Emulator cellular must bind active IPv4 10.164.164.30, got: " + emuCellBind);

        // Wi-Fi -> resolves wlan0 IPv4
        List<ColgramWarpMasqueTunnel.InterfaceCandidate> wifiCandidates = Arrays.asList(
                new ColgramWarpMasqueTunnel.InterfaceCandidate("ccmni0", "12.97.159.248"),
                new ColgramWarpMasqueTunnel.InterfaceCandidate("wlan0", "192.168.1.50")
        );
        String wifiBind = ColgramWarpMasqueTunnel.selectBindAddressForDial(
                "wlan0", Collections.singletonList("192.168.1.50"),
                false, false, false, wifiCandidates);
        check("192.168.1.50".equals(wifiBind),
                "Wi-Fi must bind wlan0 192.168.1.50, got: " + wifiBind);

        // Strict-L3 cellular edge hint -> 162.159.198.1:443 (skips dead UDP/:4500 retry in prebuilt .so)
        ColgramDpiBypass.setCellularNetwork(true);
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        check("162.159.198.1:443".equals(ColgramWarpMasqueTunnel.effectiveEdgeForDial(null)),
                "Strict-L3 cellular must pass 162.159.198.1:443 edge hint");
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramDpiBypass.resetL3WhitelistCache();
        check(ColgramWarpMasqueTunnel.effectiveEdgeForDial(null) == null,
                "Non-strict-L3 Wi-Fi must leave default edge null");
    }

    private static void testStrictL3AutoWarpMasqueLocalBridgeTriggerAndWifiReturn() throws Exception {
        // Predicate truth table
        check(ColgramProxyManager.shouldAutoStartWarpMasqueLocalBridge(
                true, false, false, false, false, false, true),
                "strictL3 + !directWorked + !userWarp + !extVpn + !overlay + online + rescueAllowed => true");
        check(!ColgramProxyManager.shouldAutoStartWarpMasqueLocalBridge(
                false, false, false, false, false, false, true),
                "Non-strict-L3 Wi-Fi must NOT auto-start WARP MASQUE local bridge");
        check(!ColgramProxyManager.shouldAutoStartWarpMasqueLocalBridge(
                true, true, false, false, false, false, true),
                "Direct Layer-1 already working on epoch must NOT auto-start WARP MASQUE local bridge");
        check(!ColgramProxyManager.shouldAutoStartWarpMasqueLocalBridge(
                true, false, true, false, false, false, true),
                "User WARP already enabled must NOT auto-start duplicate local bridge");
        check(!ColgramProxyManager.shouldAutoStartWarpMasqueLocalBridge(
                true, false, false, true, false, false, true),
                "External system VPN active must NOT auto-start local bridge");
        check(!ColgramProxyManager.shouldAutoStartWarpMasqueLocalBridge(
                true, false, false, false, false, true, true),
                "OS offline must NOT auto-start local bridge");

        // End-to-end trigger + slot-0 priority + never persisted + Wi-Fi return teardown
        ColgramConfig.resetForTest();
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramProxyManager.clearPoolsForTest();
        ColgramProxyManager.setNetworkOfflineForTest(false);
        ColgramWarpMasqueTunnel.stopLocalSocksBridge();
        ColgramDpiBypass.clearConnectionFailureBackoff(true, false);
        ColgramDpiBypass.setCellularNetwork(true);
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);

        CountDownLatch startedLatch = new CountDownLatch(1);
        ColgramWarpMasqueTunnel.setLocalBridgeStarterForTest((ctx, timeoutMs) -> {
            startedLatch.countDown();
            return 43210;
        });
        try {
            boolean triggered = ColgramProxyManager.maybeStartAutoWarpMasqueH2LocalBridge(null);
            check(triggered, "Strict-L3 cellular with no direct success must trigger auto WARP MASQUE H2 local bridge");
            check(startedLatch.await(3, TimeUnit.SECONDS), "Local bridge starter must be invoked asynchronously");
            // Wait briefly for startLocalSocksBridgeAsync thread to record override port
            long deadline = System.currentTimeMillis() + 2_000L;
            while (ColgramWarpMasqueTunnel.activeLocalSocksPort() != 43210
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            check(ColgramWarpMasqueTunnel.activeLocalSocksPort() == 43210,
                    "Local WARP MASQUE SOCKS5 bridge must report active port 43210");

            // Add a slower public relay and verify local WARP MASQUE sits at slot 0 ahead of public relays
            ColgramProxyChain.Relay pub = new ColgramProxyChain.Relay("198.51.100.7", 1080, true);
            pub.rttMs = 350;
            pub.dead = false;
            ColgramProxyManager.addRelayForTest(pub);

            check(ColgramProxyManager.hasReachableRelays(),
                    "hasReachableRelays must return true when local WARP MASQUE bridge is active");
            List<ColgramProxyChain.Relay> relays = ColgramProxyManager.getReachableRelays();
            check(relays.size() >= 2, "Expected local WARP bridge + public relay, got " + relays.size());
            check("127.0.0.1".equals(relays.get(0).host) && relays.get(0).port == 43210 && relays.get(0).socks,
                    "Slot 0 reachable relay must be 127.0.0.1:43210 SOCKS5 WARP MASQUE bridge");
            check(relays.get(0).rttMs == 1, "Local WARP MASQUE bridge priority rttMs must be 1");
            check("198.51.100.7".equals(relays.get(1).host),
                    "Public relay must remain available as fallback in slot 1");

            // Loopback WARP relay must NEVER be persisted into relayPool/provenRelayKeys
            ColgramProxyManager.rememberProvenL3Relay(relays.get(0));
            Field relayPoolField = ColgramProxyManager.class.getDeclaredField("relayPool");
            relayPoolField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<ColgramProxyChain.Relay> pool = (List<ColgramProxyChain.Relay>) relayPoolField.get(null);
            boolean foundLoopbackInPool = false;
            synchronized (pool) {
                for (ColgramProxyChain.Relay r : pool) {
                    if (r != null && "127.0.0.1".equals(r.host)) foundLoopbackInPool = true;
                }
            }
            check(!foundLoopbackInPool, "rememberProvenL3Relay must NEVER add loopback 127.0.0.1 to relayPool");

            // Return to Wi-Fi (non-strict-L3): WARP local bridge stops and disappears from getReachableRelays()
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramWarpMasqueTunnel.stopLocalSocksBridge();
            check(ColgramWarpMasqueTunnel.activeLocalSocksPort() == 0,
                    "stopLocalSocksBridge must clear active port on return to Wi-Fi");
            List<ColgramProxyChain.Relay> afterWifi = ColgramProxyManager.getReachableRelays();
            for (ColgramProxyChain.Relay r : afterWifi) {
                check(!"127.0.0.1".equals(r.host),
                        "Loopback WARP MASQUE relay must NOT remain in getReachableRelays after Wi-Fi return");
            }
        } finally {
            ColgramWarpMasqueTunnel.setLocalBridgeStarterForTest(null);
            ColgramWarpMasqueTunnel.stopLocalSocksBridge();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramDpiBypass.resetL3WhitelistCache();
            ColgramProxyManager.clearPoolsForTest();
        }
    }

    private static void testMasqueH2CryptoAndHpackPrimitives() throws Exception {
        // 1. Bare X.509v3 P-256 certificate minting matching Cloudflare MASQUE requirement
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        byte[] der = ColgramWarpMasqueTunnel.mintBareSelfSignedCertDer(
                kp.getPrivate(), kp.getPublic().getEncoded());
        check(der != null && der.length > 100, "mintBareSelfSignedCertDer must produce non-empty DER");
        X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        check(cert.getVersion() == 3, "Bare MASQUE cert must be X.509v3");
        check("CN=warp".equals(cert.getSubjectX500Principal().getName()), "MASQUE cert subject must be CN=warp");
        check("CN=warp".equals(cert.getIssuerX500Principal().getName()), "MASQUE cert issuer must be CN=warp");
        cert.verify(kp.getPublic());
        checks++;

        // 2. HPACK :status parser (RFC 7541 indexed & literal forms)
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.parseHpackStatusCode(
                new byte[]{(byte) 0x88}) == 200, "HPACK indexed 0x88 -> 200");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.parseHpackStatusCode(
                new byte[]{(byte) 0x8c}) == 400, "HPACK indexed 0x8c -> 400");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.parseHpackStatusCode(
                new byte[]{(byte) 0x8d}) == 404, "HPACK indexed 0x8d -> 404");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.parseHpackStatusCode(
                new byte[]{0x08, 0x03, '2', '0', '0'}) == 200, "HPACK literal without indexing :status 200 -> 200");
        check(ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.parseHpackStatusCode(
                new byte[]{0x48, 0x03, '2', '0', '0'}) == 200, "HPACK literal incremental :status 200 -> 200");
    }
}
