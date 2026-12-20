package org.colgram.core;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM verification suite for Colgram CG35 Final Stability Track:
 * - WARP/MASQUE multi-endpoint & multi-port rotation + ISP DNS poisoning rejection
 * - Doze-aware 20-25s MASQUE heartbeat/NAT keepalive staying well below 65s HEARTBEAT_TTL_MS
 * - Zero-crash WARP auto-failover to polymorphic WSS/DPI bypass & network-change auto-recovery gate
 * - Loopback ServerSocket SO_REUSEADDR rapid rebind & ColgramDpiBypass wake self-heal
 * - <300ms dead built-in proxy detection & failover to healthy proxy or local DPI/WSS bridge
 */
public final class ColgramCg35WarpBgStabilityTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg35WarpBgStabilityTest failed [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testWarpMultiEndpointPortRotationAndDnsPoisoningGuard();
        testMasqueDozeAwareHeartbeatNeverExpiresInBackground();
        testWarpZeroCrashBypassFailoverAndAutoRecoveryGate();
        testLoopbackReuseAddressAndDpiBypassWakeSelfHeal();
        testFastBuiltInProxyFailoverUnder300Ms();
        testCg36ZombieConnectedClearedOnStalePidDeadHeartbeatRevokedVpnAndBlackout();
        testCg36WarpButtonNeverLocksAndCancelDuringConnectingResetsCleanly();
        System.out.println("ColgramCg35WarpBgStabilityTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void testWarpMultiEndpointPortRotationAndDnsPoisoningGuard() {
        int[] wgPorts = ColgramWarp.wireguardAlternatePorts();
        Set<Integer> wgPortSet = new HashSet<>();
        for (int p : wgPorts) wgPortSet.add(p);
        int[] requiredPorts = {
                2408, 500, 4500, 1701, 854, 859, 894, 908, 939, 987, 1074, 2371, 4198, 7156, 8854
        };
        for (int port : requiredPorts) {
            check(wgPortSet.contains(port), "Missing required WARP alternate port: " + port);
        }

        String[] fallbackIps = ColgramWarp.fallbackWarpIps();
        String[] requiredPrefixes = {
                "162.159.192.", "162.159.193.", "162.159.195.",
                "162.159.198.", "188.114.96.", "188.114.97."
        };
        for (String prefix : requiredPrefixes) {
            boolean found = false;
            for (String ip : fallbackIps) {
                check(ColgramWarp.isPlausibleCloudflareWarpIp(ip), "Fallback IP must be valid Cloudflare IP: " + ip);
                if (ip.startsWith(prefix)) found = true;
            }
            check(found, "Fallback WARP pool missing Cloudflare subnet: " + prefix);
        }

        // ISP DNS poisoning / sinkhole rejection
        check(!ColgramWarp.isPlausibleCloudflareWarpIp(null), "null IP rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("127.0.0.1"), "loopback rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("0.0.0.0"), "zero IP rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("10.0.0.1"), "RFC1918 10/8 rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("192.168.1.1"), "RFC1918 192.168/16 rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("172.16.5.5"), "RFC1918 172.16/12 rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("100.64.0.1"), "CGNAT 100.64/10 rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("169.254.1.1"), "link-local rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("195.208.131.1"), "ISP sinkhole IP rejected");
        check(!ColgramWarp.isPlausibleCloudflareWarpIp("8.8.8.8"), "non-Cloudflare public IP rejected");
        check(ColgramWarp.isPlausibleCloudflareWarpIp("162.159.192.1"), "162.159.192.1 accepted");
        check(ColgramWarp.isPlausibleCloudflareWarpIp("188.114.96.3"), "188.114.96.3 accepted");

        check(!ColgramWarpTunnel.systemResolvesToCloudflare("127.0.0.1"), "poisoned loopback literal rejected");
        check(!ColgramWarpTunnel.systemResolvesToCloudflare("192.168.0.1"), "poisoned private literal rejected");
        check(ColgramWarpTunnel.systemResolvesToCloudflare("162.159.193.2"), "Cloudflare literal accepted");

        // MASQUE multi-endpoint & multi-port candidate builder filters poisoned IPs and rotates across subnets
        String[] resolvedWithPoison = {"127.0.0.1", "195.208.131.1", "162.159.193.77", "188.114.97.42"};
        String[] candidates = ColgramWarp.buildMasqueEdgeCandidates(resolvedWithPoison, null);
        check(candidates.length >= 25, "Expected >=25 diverse MASQUE candidates, got " + candidates.length);
        boolean sawLive1 = false;
        boolean sawLive2 = false;
        for (String edge : candidates) {
            check(!edge.startsWith("127.0.0.1:") && !edge.startsWith("195.208.131.1:"),
                    "Poisoned IP leaked into MASQUE candidates: " + edge);
            if (edge.equals("162.159.193.77:443")) sawLive1 = true;
            if (edge.equals("188.114.97.42:4500")) sawLive2 = true;
        }
        check(sawLive1 && sawLive2, "Valid DoH-resolved Cloudflare IPs must be included in MASQUE rotation");

        // Explicit user override respected verbatim
        String[] overridden = ColgramWarp.buildMasqueEdgeCandidates(resolvedWithPoison, "203.0.113.5:8443");
        check(overridden.length == 1 && "203.0.113.5:8443".equals(overridden[0]),
                "Explicit MASQUE override must be preserved verbatim");

        // Attempt 0 -> null (native built-in H3 + H2/TCP fallback); retries 1..6 -> distinct rotated edges
        check(ColgramMasqueVpnService.selectEdgeForAttempt(candidates, 0, null) == null,
                "Attempt 0 without override must delegate to native H3+H2/TCP primary sequence");
        Set<String> rotatedEdges = new HashSet<>();
        for (int attempt = 1; attempt <= 6; attempt++) {
            String picked = ColgramMasqueVpnService.selectEdgeForAttempt(candidates, attempt, null);
            check(picked != null && picked.contains(":"), "Retry attempt " + attempt + " must pick host:port");
            rotatedEdges.add(picked);
        }
        check(rotatedEdges.size() == 6, "6 retries must rotate across 6 distinct MASQUE edge:port pairs");
        check("203.0.113.5:8443".equals(
                ColgramMasqueVpnService.selectEdgeForAttempt(candidates, 3, "203.0.113.5:8443")),
                "Explicit override must win on retries");
    }

    private static void testMasqueDozeAwareHeartbeatNeverExpiresInBackground() {
        long activeMs = ColgramMasqueVpnService.computeHeartbeatIntervalMs(true, false);
        long screenOffMs = ColgramMasqueVpnService.computeHeartbeatIntervalMs(false, false);
        long throttledActiveMs = ColgramMasqueVpnService.computeHeartbeatIntervalMs(true, true);
        long dozeMs = ColgramMasqueVpnService.computeHeartbeatIntervalMs(false, true);

        check(activeMs >= 20_000L && activeMs <= 25_000L, "Active heartbeat must be 20-25s: " + activeMs);
        check(screenOffMs >= 20_000L && screenOffMs <= 25_000L, "Screen-off heartbeat must be 20-25s: " + screenOffMs);
        check(throttledActiveMs >= 20_000L && throttledActiveMs <= 25_000L,
                "Throttled heartbeat must be 20-25s: " + throttledActiveMs);
        check(dozeMs >= 20_000L && dozeMs <= 25_000L, "Doze heartbeat must be 20-25s: " + dozeMs);
        check(dozeMs * 2L < ColgramWarpState.HEARTBEAT_TTL_MS,
                "Doze heartbeat must remain strictly < half of 65s HEARTBEAT_TTL_MS");

        // Simulate 5+ minutes of background screen-off Doze ticks with +15s OS handler jitter:
        // ColgramWarpState must stay UP the entire time (fixing the old 65s background drop bug!).
        ColgramWarpState state = new ColgramWarpState();
        long attempt = state.begin();
        long t = 10_000L;
        check(state.accept(attempt, ColgramWarpState.UP, t), "Initial UP accepted");
        for (int tick = 0; tick < 15; tick++) {
            long step = dozeMs + (tick % 2 == 0 ? 0L : 15_000L);
            t += step;
            check(state.isUp(t), "WARP state must remain UP across background Doze tick " + tick);
            check(state.accept(attempt, ColgramWarpState.UP, t), "Heartbeat refresh accepted at tick " + tick);
        }
        // Only genuine silence (> 65s) should expire it
        check(!state.isUp(t + ColgramWarpState.HEARTBEAT_TTL_MS + 1L),
                "State must still expire after genuine >65s dead silence");

        // Guard helper classifies SecurityException as FGS-restricted
        check(ColgramMasqueVpnService.isFgsStartRestricted(new SecurityException("denied")),
                "SecurityException must be classified as FGS-restricted");
        check(!ColgramMasqueVpnService.isFgsStartRestricted(new IllegalArgumentException("bad arg")),
                "Unrelated exception must not be misclassified");
    }

    private static void testWarpZeroCrashBypassFailoverAndAutoRecoveryGate() {
        ColgramWarpTunnel.resetFailoverStateForTest();
        try {
            // Engage zero-crash bypass failover on hard-blocked carrier
            ColgramWarpTunnel.engageBypassFailover(null, "UDP blocked by carrier", true);
            check(!ColgramWarpTunnel.isUp(), "WARP must report down when in bypass failover");
            check(ColgramWarpTunnel.isFailoverBypassActive(), "Failover bypass state must be active");
            check(ColgramWarpTunnel.isAutoRecoverWanted(), "Auto-recovery must be armed after failover");
            String status = ColgramWarpTunnel.failoverStatus();
            check(status != null && status.contains("авто-обход"),
                    "Failover status must explain active bypass cleanly: " + status);

            // Auto-recovery gate: never runs in background (Android 12+ FGS safety), respects 30s cooldown
            check(!ColgramWarpTunnel.shouldAttemptAutoRecovery(true, false, false, 0L, 100_000L),
                    "Auto-recovery must NOT launch FGS from background");
            check(!ColgramWarpTunnel.shouldAttemptAutoRecovery(false, false, true, 0L, 100_000L),
                    "Auto-recovery must not run when not wanted");
            check(!ColgramWarpTunnel.shouldAttemptAutoRecovery(true, true, true, 0L, 100_000L),
                    "Auto-recovery must not run when WARP is already up");
            check(!ColgramWarpTunnel.shouldAttemptAutoRecovery(true, false, true, 90_000L, 100_000L),
                    "Auto-recovery must obey 30s cooldown");
            check(ColgramWarpTunnel.shouldAttemptAutoRecovery(true, false, true, 60_000L, 100_000L),
                    "Auto-recovery must trigger in foreground after cooldown elapses");

            // Clearing failure resets failover state cleanly
            ColgramWarpTunnel.clearFailure();
            check(!ColgramWarpTunnel.isFailoverBypassActive(), "clearFailure clears failover state");
            check(!ColgramWarpTunnel.isAutoRecoverWanted(), "clearFailure clears auto-recover flag");
        } finally {
            ColgramWarpTunnel.resetFailoverStateForTest();
        }
    }

    private static void testLoopbackReuseAddressAndDpiBypassWakeSelfHeal() throws Exception {
        // 1. Rapid close + immediate rebind on same loopback port with SO_REUSEADDR (zero BindException)
        int port;
        try (ServerSocket first = new ServerSocket()) {
            first.setReuseAddress(true);
            first.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            port = first.getLocalPort();
            check(port > 0, "First loopback bind succeeded");
        }
        try (ServerSocket second = new ServerSocket()) {
            second.setReuseAddress(true);
            second.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8);
            check(second.getLocalPort() == port, "Immediate SO_REUSEADDR rebind succeeded without BindException");
        }

        // 2. ColgramLocalTcpFront tracks liveness accurately
        try (ServerSocket dummyTarget = new ServerSocket()) {
            dummyTarget.setReuseAddress(true);
            dummyTarget.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4);
            ColgramLocalTcpFront front = new ColgramLocalTcpFront("127.0.0.1", dummyTarget.getLocalPort(), false);
            int frontPort = front.port();
            check(frontPort > 0 && ColgramLocalTcpFront.isActiveFrontPort(frontPort),
                    "Active front port must be tracked as alive");
            ColgramProxyManager.ProxyItem item = new ColgramProxyManager.ProxyItem("127.0.0.1", dummyTarget.getLocalPort(), "", 0);
            ColgramProxyManager.setBaseFrontForTest(item, front);
            check(ColgramProxyManager.isLoopbackFrontAlive(item), "Live baseFront reports alive");
            front.close();
            check(!ColgramLocalTcpFront.isActiveFrontPort(frontPort), "Closed front port removed");
            check(!ColgramProxyManager.isLoopbackFrontAlive(item), "Closed baseFront detected in 0ms");
        }

        // 3. ColgramDpiBypass bind -> stop -> wake self-heal restartIfDeadAndWait without BindException
        try {
            ColgramDpiBypass.startImmediately();
            check(ColgramDpiBypass.awaitReady(2_000L), "ColgramDpiBypass must bind cleanly");
            check(ColgramDpiBypass.isBound(), "ColgramDpiBypass.isBound() must be true after bind");
            ColgramDpiBypass.stop();
            check(!ColgramDpiBypass.isBound(), "ColgramDpiBypass.isBound() must be false after stop");
            check(ColgramDpiBypass.restartIfDeadAndWait(2_000L),
                    "ColgramDpiBypass.restartIfDeadAndWait must self-heal cleanly");
            check(ColgramDpiBypass.isBound(), "ColgramDpiBypass.isBound() restored true after self-heal");
        } finally {
            ColgramDpiBypass.stop();
        }
    }

    private static void testFastBuiltInProxyFailoverUnder300Ms() throws Exception {
        check(ColgramProxyManager.FAST_WAKE_PROXY_PROBE_TIMEOUT_MS == 1_200,
                "CG50: Fast wake probe timeout raised to 1_200ms for cellular RTT tolerance");

        int ephemeralPort;
        ServerSocket mockProxy = new ServerSocket();
        mockProxy.setReuseAddress(true);
        mockProxy.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4);
        ephemeralPort = mockProxy.getLocalPort();

        ColgramProxyManager.ProxyItem active = new ColgramProxyManager.ProxyItem("127.0.0.1", ephemeralPort, "", 0);
        try {
            long t0 = System.nanoTime();
            boolean alive = ColgramProxyManager.isActiveRemoteProxyReachableFast(
                    active, ColgramProxyManager.FAST_WAKE_PROXY_PROBE_TIMEOUT_MS);
            long aliveMs = (System.nanoTime() - t0) / 1_000_000L;
            check(alive, "Live loopback proxy must probe reachable");
            check(aliveMs < 300L, "Live proxy probe took " + aliveMs + "ms (must be <300ms)");
        } finally {
            mockProxy.close();
        }

        // Now proxy port is closed (simulating proxy dying in background): detection MUST complete in <300ms
        long t1 = System.nanoTime();
        boolean afterClose = ColgramProxyManager.isActiveRemoteProxyReachableFast(
                active, ColgramProxyManager.FAST_WAKE_PROXY_PROBE_TIMEOUT_MS);
        long deadMs = (System.nanoTime() - t1) / 1_000_000L;
        check(!afterClose, "Dead proxy must be detected as unreachable");
        check(deadMs < 300L, "Dead proxy detection took " + deadMs + "ms (must be <300ms)");

        // Pure failover target selection: prefers next healthy verified remote proxy, else local DPI/WSS bridge
        ColgramProxyManager.ProxyItem localDpi = new ColgramProxyManager.ProxyItem("127.0.0.1", 9876, "", 0);
        ColgramProxyManager.ProxyItem deadRemote = new ColgramProxyManager.ProxyItem("198.51.100.10", 443, "ee0011", 1);
        deadRemote.isAvailable = false;
        deadRemote.tcpMs = -2;
        deadRemote.reachability = ColgramProxyManager.ProxyItem.Reachability.DEAD;

        ColgramProxyManager.ProxyItem healthyRemote = new ColgramProxyManager.ProxyItem("198.51.100.20", 443, "ee2233", 1);
        healthyRemote.isAvailable = true;
        healthyRemote.nativeVerified = true;
        healthyRemote.pingMs = 45;
        healthyRemote.tcpMs = 40;
        healthyRemote.reachability = ColgramProxyManager.ProxyItem.Reachability.DIRECT;

        List<ColgramProxyManager.ProxyItem> poolWithHealthy = Arrays.asList(localDpi, active, deadRemote, healthyRemote);
        ColgramProxyManager.ProxyItem picked1 =
                ColgramProxyManager.selectFastFailoverTarget(active, poolWithHealthy, true);
        check(picked1 == healthyRemote, "Must fail over to next healthy verified remote proxy first");

        // When no remote proxy is healthy, fail over cleanly to local DPI/WSS bridge (127.0.0.1:9876)
        List<ColgramProxyManager.ProxyItem> poolOnlyLocal = Arrays.asList(localDpi, active, deadRemote);
        ColgramProxyManager.ProxyItem picked2 =
                ColgramProxyManager.selectFastFailoverTarget(active, poolOnlyLocal, true);
        check(picked2 == localDpi, "Must fall back to local DPI/WSS bridge when all remote proxies are dead");

        ColgramProxyManager.ProxyItem picked3 =
                ColgramProxyManager.selectFastFailoverTarget(active, poolOnlyLocal, false);
        check(picked3 == null, "When local bypass is disabled and no remote is healthy, return null cleanly");
    }

    private static void testCg36ZombieConnectedClearedOnStalePidDeadHeartbeatRevokedVpnAndBlackout() {
        ColgramWarpTunnel.resetFailoverStateForTest();
        try {
            // 1. Stale/dead :colgram_masque PID IMMEDIATELY clears UP/connected and engages bypass failover
            long t = 50_000L;
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t, true, true);
            long attempt1 = ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, t, 4242, null, null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);
            ColgramConfig.setWarpEnabled(true);
            check(ColgramWarpTunnel.isUp() && ColgramWarpTunnel.isConnected(), "Healthy WARP must report UP & connected");

            // Simulate OOM-kill / process death of :colgram_masque (PID gone while heartbeat still fresh)
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t + 5_000L, false, true);
            check(!ColgramWarpTunnel.isUp(), "Dead :colgram_masque PID must IMMEDIATELY clear isUp()");
            check(!ColgramWarpTunnel.isConnected(), "Dead :colgram_masque PID must NEVER report fake connected");
            check(!ColgramConfig.isWarpEnabled(), "Zombie cleanup must clear stale warpEnabled config flag");
            check(ColgramWarpTunnel.isFailoverBypassActive(), "Dead :colgram_masque must engage bypass failover");
            // Late stale heartbeat on the dead attempt MUST be rejected
            check(!ColgramWarpMasqueTunnel.acceptSimulatedEventForTest(
                    attempt1, ColgramWarpState.UP, t + 6_000L, 4242, null, null),
                    "Late UP callback after dead PID invalidation must be rejected");

            // 2. Dead heartbeat (> 65s HEARTBEAT_TTL_MS) IMMEDIATELY clears UP/connected
            ColgramWarpTunnel.resetFailoverStateForTest();
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t, true, true);
            ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, t, 5151, null, null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);
            ColgramConfig.setWarpEnabled(true);
            check(ColgramWarpTunnel.isConnected(), "Fresh heartbeat must report connected");

            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t + ColgramWarpState.HEARTBEAT_TTL_MS + 1L, true, true);
            check(!ColgramWarpTunnel.isUp() && !ColgramWarpTunnel.isConnected(),
                    "Expired heartbeat (>65s) must IMMEDIATELY clear fake connected");
            check(ColgramWarpTunnel.isFailoverBypassActive(), "Expired heartbeat must engage bypass failover");

            // 3. Revoked VPN / vanished TRANSPORT_VPN IMMEDIATELY clears UP/connected
            ColgramWarpTunnel.resetFailoverStateForTest();
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t, true, true);
            ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, t, 6161, null, null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);
            ColgramConfig.setWarpEnabled(true);
            check(ColgramWarpTunnel.isConnected(), "Active VPN must report connected");

            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t + 5_000L, true, false);
            check(!ColgramWarpTunnel.isUp() && !ColgramWarpTunnel.isConnected(),
                    "Revoked VPN / missing TRANSPORT_VPN must IMMEDIATELY clear fake connected");
            check(ColgramWarpTunnel.isFailoverBypassActive(), "Revoked VPN must engage bypass failover");

            // 4. RECONNECTING immediately clears fake connected while preserving recovery on same generation
            ColgramWarpTunnel.resetFailoverStateForTest();
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t, true, true);
            long attemptRec = ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, t, 7171, null, null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);
            check(ColgramWarpTunnel.isConnected(), "Connected before blackout");
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t + 1_000L, true, true);
            check(ColgramWarpMasqueTunnel.acceptSimulatedEventForTest(
                    attemptRec, ColgramWarpState.RECONNECTING, t + 1_000L, 7171, "blackout", "Потерян трафик"),
                    "RECONNECTING transition must be accepted from UP");
            check(!ColgramWarpTunnel.isUp() && !ColgramWarpTunnel.isConnected(),
                    "RECONNECTING must IMMEDIATELY clear fake connected");
            check(ColgramWarpTunnel.isReconnecting(), "Tunnel must report isReconnecting() == true");
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t + 2_000L, true, true);
            check(ColgramWarpMasqueTunnel.acceptSimulatedEventForTest(
                    attemptRec, ColgramWarpState.UP, t + 2_000L, 7171, null, null),
                    "Recovery back to UP from RECONNECTING must succeed on same generation");
            check(ColgramWarpTunnel.isUp() && ColgramWarpTunnel.isConnected(),
                    "Recovered tunnel must report connected again");

            // 5. Data-plane blackout detector (MASQUE TX/RX + native capsule stats + WireGuard stats)
            check(ColgramWarpState.evaluateDataPlaneHealth(0, 0, 0) == ColgramWarpState.DATA_PLANE_HEALTHY,
                    "Idle tunnel (0 TX, 0 RX) must remain healthy");
            check(ColgramWarpState.evaluateDataPlaneHealth(3, 0, 0) == ColgramWarpState.DATA_PLANE_HEALTHY,
                    "Small background chatter (<6 TX) must not false-positive");
            check(ColgramWarpState.evaluateDataPlaneHealth(10, 5, 1) == ColgramWarpState.DATA_PLANE_HEALTHY,
                    "Any RX > 0 must reset blackout to healthy");
            check(ColgramWarpState.evaluateDataPlaneHealth(8, 0, 0) == ColgramWarpState.DATA_PLANE_SUSPECT,
                    "First blackout window (8 TX, 0 RX) must trigger fast suspect check");
            check(ColgramWarpState.evaluateDataPlaneHealth(8, 0, 1) == ColgramWarpState.DATA_PLANE_BLACKOUT,
                    "Second consecutive blackout window must confirm DATA_PLANE_BLACKOUT");
            check(ColgramWarpState.evaluateDataPlaneHealth(24, 0, 0) == ColgramWarpState.DATA_PLANE_BLACKOUT,
                    "Heavy outbound burst (>=20 TX, 0 RX) must immediately confirm DATA_PLANE_BLACKOUT");

            long[] parsed = ColgramMasqueVpnService.parseNativeCapsuleCounters("sent=19 received=0 session=162.159.198.2:443");
            check(parsed[0] == 19L && parsed[1] == 0L, "Native capsule counter parser must decode sent/received");
            long[] bad = ColgramMasqueVpnService.parseNativeCapsuleCounters("no session");
            check(bad[0] == -1L && bad[1] == -1L, "Missing session capsule stats must return {-1, -1}");

            check(!ColgramWarpTunnel.hasWireguardRxMovement(100L, 100L),
                    "Frozen WireGuard RX must NOT count as carrying traffic");
            check(ColgramWarpTunnel.hasWireguardRxMovement(100L, 240L),
                    "Advancing WireGuard RX must count as carrying traffic");
            check(ColgramWarpTunnel.isWireguardBlackoutSample(100L, 200L, 100L, 450L),
                    "WireGuard TX advancing with frozen RX must be flagged as blackout");
            check(!ColgramWarpTunnel.isWireguardBlackoutSample(100L, 200L, 180L, 450L),
                    "WireGuard TX+RX both advancing must NOT be flagged as blackout");
        } finally {
            ColgramWarpTunnel.resetFailoverStateForTest();
            ColgramConfig.setWarpEnabled(false);
        }
    }

    private static void testCg36WarpButtonNeverLocksAndCancelDuringConnectingResetsCleanly() {
        ColgramWarpTunnel.resetFailoverStateForTest();
        try {
            // 1. Iron button enabled invariant holds across ALL WARP states + failover
            int[] allStates = {
                    ColgramWarpState.STOPPED,
                    ColgramWarpState.STARTING,
                    ColgramWarpState.UP,
                    ColgramWarpState.RECONNECTING,
                    ColgramWarpState.FAILED
            };
            for (int st : allStates) {
                check(ColgramWarpState.isControlEnabledForState(st, false),
                        "WARP button MUST stay enabled in state " + st);
                check(ColgramWarpState.isControlEnabledForState(st, true),
                        "WARP button MUST stay enabled during failover in state " + st);
            }

            // 2. Short 250ms tap debounce filters rapid double-taps without locking normal clicks
            check(ColgramWarpState.UI_CLICK_DEBOUNCE_MS == 250L, "UI click debounce must be 250ms");
            check(!ColgramWarpState.shouldIgnoreRapidTap(0L, 1000L), "First tap must never be ignored");
            check(ColgramWarpState.shouldIgnoreRapidTap(1000L, 1100L), "Tap within 100ms must be debounced");
            check(ColgramWarpState.shouldIgnoreRapidTap(1000L, 1249L), "Tap at 249ms must be debounced");
            check(!ColgramWarpState.shouldIgnoreRapidTap(1000L, 1250L), "Tap at 250ms must be accepted");

            // 3. Tap decision: active, connecting, reconnecting, OR zombie UP MUST trigger cancel/force-stop
            check(!ColgramWarpState.shouldCancelOnTap(false, false, false, false),
                    "Fully disconnected state must start WARP on tap");
            check(ColgramWarpState.shouldCancelOnTap(true, false, false, false),
                    "Config enabled state must cancel on tap");
            check(ColgramWarpState.shouldCancelOnTap(false, true, false, false),
                    "Connecting/pending state must cancel on tap");
            check(ColgramWarpState.shouldCancelOnTap(false, false, true, false),
                    "Zombie UP state (even if config flag is false!) must cancel on tap");
            check(ColgramWarpState.shouldCancelOnTap(false, false, false, true),
                    "Reconnecting state must cancel on tap");

            // 4. Cancel-during-connecting cleanly resets gate, tunnel state, config, and rejects late UP
            long t = 90_000L;
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t, true, true);
            long attempt = ColgramWarpMasqueTunnel.simulateStateForTest(
                    ColgramWarpState.STARTING, t, 8181, "Подключение к шлюзу Cloudflare", null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);
            ColgramConfig.setWarpEnabled(true);
            long gateToken = ColgramRouteControl.WARP_GATE.begin();
            check(ColgramRouteControl.WARP_GATE.isPending(), "Gate pending during connect");
            check(ColgramWarpMasqueTunnel.isStartingOrReconnecting(), "MASQUE starting during connect");

            // User taps button during connecting -> cancel immediately!
            ColgramRouteControl.WARP_GATE.cancel();
            ColgramConfig.setWarpEnabled(false);
            ColgramWarpTunnel.cancelPendingStart();
            check(!ColgramRouteControl.WARP_GATE.isPending(), "Cancel must immediately clear WARP_GATE pending");
            check(!ColgramRouteControl.WARP_GATE.isCurrent(gateToken), "Cancel must invalidate old gate token");
            check(!ColgramWarpTunnel.isUp() && !ColgramWarpTunnel.isConnected(),
                    "Cancel during connecting must leave tunnel down");
            check(!ColgramWarpMasqueTunnel.isStartingOrReconnecting(),
                    "Cancel during connecting must clear starting/reconnecting state");
            check(!ColgramWarpMasqueTunnel.acceptSimulatedEventForTest(
                    attempt, ColgramWarpState.UP, t + 500L, 8181, null, null),
                    "Late UP callback after cancel-during-connecting must be ignored");
            check(!ColgramWarpTunnel.isUp() && !ColgramWarpTunnel.isConnected(),
                    "Tunnel must remain down after late UP callback");

            // 5. engageBypassFailover also clears any zombie MASQUE UP state immediately
            ColgramWarpMasqueTunnel.setTestClockAndLiveness(t + 1_000L, true, true);
            ColgramWarpMasqueTunnel.simulateStateForTest(ColgramWarpState.UP, t + 1_000L, 9191, null, null);
            ColgramWarpTunnel.setMasqueSessionForTest(true);
            ColgramConfig.setWarpEnabled(true);
            check(ColgramWarpTunnel.isConnected(), "Connected before failover");
            ColgramWarpTunnel.engageBypassFailover(null, "network blackout", true);
            check(!ColgramWarpTunnel.isUp() && !ColgramWarpTunnel.isConnected(),
                    "engageBypassFailover must immediately clear MASQUE UP/connected (zero zombie)");
            check(!ColgramConfig.isWarpEnabled(), "engageBypassFailover must clear warpEnabled flag");
            check(ColgramWarpTunnel.isFailoverBypassActive(), "engageBypassFailover must activate bypass failover");
        } finally {
            ColgramRouteControl.WARP_GATE.cancel();
            ColgramWarpTunnel.resetFailoverStateForTest();
            ColgramConfig.setWarpEnabled(false);
        }
    }
}
