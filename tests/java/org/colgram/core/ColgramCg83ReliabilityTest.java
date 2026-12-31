package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueTcpFlow;
import org.colgram.core.net.MasqueUdpSession;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * CG83 standalone JVM regression suite for weak / high-RTT internet resilience:
 *  - MasqueH2Carrier RTT-adaptive ping timeout (preserves 3500ms default)
 *  - MasqueTcpFlow exponential SYN retry backoff, high-RTT TX window cap, MAX_RTO_MS==3500L
 *  - MasqueUdpSession no negative cache on timeout + retry helper + 4500ms cap
 *  - ColgramDohResolver stale-if-error fallback + RTT-scaled tryPooledQuery (<=450ms fast Wi-Fi)
 *  - ColgramTelegramWsBridge cellular race budget ordering + async PONG executor
 *  - ColgramProfileBuilder Hysteria2 adaptive BBR (no hardcoded up_mbps/down_mbps) vs Hysteria v1
 *  - ColgramProxyManager V2 lost debounce, bucketed proxy errors, V2 stall threshold
 */
public final class ColgramCg83ReliabilityTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    private static void testMasqueH2CarrierConstantsAndHighRttAdaptation() throws Exception {
        Field pingTimeoutF = MasqueH2Carrier.class.getDeclaredField("PING_TIMEOUT_MS");
        pingTimeoutF.setAccessible(true);
        Field zeroRxPingF = MasqueH2Carrier.class.getDeclaredField("ZERO_RX_PING_TIMEOUT_MS");
        zeroRxPingF.setAccessible(true);
        Field missLimitF = MasqueH2Carrier.class.getDeclaredField("PING_MISS_LIMIT");
        missLimitF.setAccessible(true);
        check(pingTimeoutF.getLong(null) == 3_500L, "PING_TIMEOUT_MS must stay 3500L");
        check(zeroRxPingF.getLong(null) == 3_500L, "ZERO_RX_PING_TIMEOUT_MS must stay 3500L");
        check(missLimitF.getInt(null) == 2, "PING_MISS_LIMIT must stay 2");

        String src = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Carrier.java"),
                StandardCharsets.UTF_8);
        check(src.contains("boolean highRtt = measuredRtt > 400L;"),
                "MasqueH2Carrier must gate RTT-adaptive timeout on measuredRtt > 400L");
        check(src.contains("Math.min(10_000L, measuredRtt * 4L + 2_000L)"),
                "MasqueH2Carrier must scale effectivePingTimeout up to 10s on high RTT");
        check(src.contains("!highRtt && !bulkCarrier"),
                "MasqueH2Carrier must avoid 1-strike control kill on high RTT");
    }

    private static void testMasqueTcpFlowBackoffAndWindowCap() throws Exception {
        check(MasqueTcpFlow.MAX_RTO_MS == 3_500L, "MAX_RTO_MS must stay 3500L");
        check(MasqueTcpFlow.MAX_RTO_RETRIES == 10, "MAX_RTO_RETRIES must be 10");

        Method backoffM = MasqueTcpFlow.class.getDeclaredMethod("computeSynRetryBackoffMs", int.class, long.class);
        backoffM.setAccessible(true);
        long b0 = (Long) backoffM.invoke(null, 0, 0L);
        long b1 = (Long) backoffM.invoke(null, 1, 0L);
        long b2 = (Long) backoffM.invoke(null, 2, 0L);
        long h0 = (Long) backoffM.invoke(null, 0, 900L);
        long h1 = (Long) backoffM.invoke(null, 1, 900L);
        check(b0 == 400L && b1 == 800L && b2 == 1_600L, "Default SYN backoff must be 400/800/1600, got " + b0 + "/" + b1 + "/" + b2);
        check(h0 == 1_500L && h1 == 3_000L, "High-RTT SYN backoff must seed from carrier RTT capped at 1500/3000, got " + h0 + "/" + h1);

        String tcpSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueTcpFlow.java"),
                StandardCharsets.UTF_8);
        check(tcpSrc.contains("if (rtoRetries >= 2) {") && tcpSrc.contains("32_768L"),
                "MasqueTcpFlow must cap TX window at 32KB when rtoRetries >= 2");
        check(tcpSrc.contains("if (srttMs >= 600.0 || rtoRetries > 0)"),
                "MasqueTcpFlow must cap TX window at 64KB when srttMs >= 600 or rtoRetries > 0");
    }

    private static void testMasqueUdpSessionNoNegCacheOnTimeout() throws Exception {
        check(MasqueUdpSession.DNS_PER_FAMILY_TIMEOUT_CAP_MS == 4_500L,
                "DNS_PER_FAMILY_TIMEOUT_CAP_MS must be 4500L");
        String udpSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueUdpSession.java"),
                StandardCharsets.UTF_8);
        check(udpSrc.contains("awaitDnsWithOneRetry("),
                "MasqueUdpSession must retry UDP DNS query once on lossy links");
        check(!udpSrc.contains("if (resp == null) {\n                if (carrier.isOpen() && carrier.hasPostOpenRx()) {\n                    DNS_CACHE.put("),
                "MasqueUdpSession must NOT put negative cache entry on A timeout");
        check(!udpSrc.contains("if (resp == null) {\n                if (carrier.isOpen() && carrier.hasPostOpenRx()) {\n                    DNS_CACHE_V6.put("),
                "MasqueUdpSession must NOT put negative cache entry on AAAA timeout");
        check(udpSrc.contains("if (isValidDnsNegativeResponse(resp, txId))"),
                "MasqueUdpSession must still negative-cache explicit NXDOMAIN/NODATA");
    }

    private static void testDohStaleIfErrorAndHighRttPoolCap() throws Exception {
        ColgramDohResolver.clearStaleCachesForTest();
        ColgramDohResolver.setLastObservedRttMsForTest(0L);
        check(!ColgramDohResolver.isObservedHighRtt(), "Fresh DoH RTT must not flag high-RTT");

        ColgramDohResolver.setLastObservedRttMsForTest(450L);
        check(ColgramDohResolver.isObservedHighRtt(), "lastObservedRttMs=450 must flag high-RTT");
        ColgramDohResolver.setLastObservedRttMsForTest(0L);

        String dohSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java"),
                StandardCharsets.UTF_8);
        check(dohSrc.contains("long pooledCap = (cellularNetwork || isObservedHighRtt())"),
                "tryPooledQuery must scale cap only on cellular or observed high-RTT");
        check(dohSrc.contains("? (cellularNetwork ? 2_200L : 1_500L)") && dohSrc.contains(": 450L;"),
                "tryPooledQuery must keep <=450ms cap on healthy Wi-Fi");
        check(dohSrc.contains("STALE_IF_ERROR_MAX_MS = 30L * 60_000L"),
                "ColgramDohResolver must define 30m stale-if-error window");
        check(dohSrc.contains("getStaleWireIfError(wireQuery,"),
                "queryRawWireProtected must serve stale wire entry when live lookup fails");
        check(dohSrc.contains("getStaleIfError(qtype == 28 ? staleAaaaCache : staleCache,"),
                "queryEndpointsInternal must serve stale InetAddress entry when live lookup fails");
    }

    private static void testWsBridgeBudgetsAndAsyncPong() throws Exception {
        Field attemptF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_CONNECT_ATTEMPT_TIMEOUT_MS");
        attemptF.setAccessible(true);
        Field raceF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_CONNECT_RACE_BUDGET_MS");
        raceF.setAccessible(true);
        Field hsF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_HANDSHAKE_READ_TIMEOUT_MS");
        hsF.setAccessible(true);
        Field wallF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_MAX_DIAL_WALL_MS");
        wallF.setAccessible(true);
        int cellAttempt = attemptF.getInt(null);
        int cellRace = raceF.getInt(null);
        check(cellRace > cellAttempt,
                "CELLULAR_CONNECT_RACE_BUDGET_MS (" + cellRace + ") must exceed CELLULAR_CONNECT_ATTEMPT_TIMEOUT_MS (" + cellAttempt + ")");
        check(hsF.getInt(null) >= 5_000, "CELLULAR_HANDSHAKE_READ_TIMEOUT_MS must be >=5000ms");
        check(wallF.getLong(null) >= 8_000L, "CELLULAR_MAX_DIAL_WALL_MS must be >=8000ms");

        String wsSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramTelegramWsBridge.java"),
                StandardCharsets.UTF_8);
        check(wsSrc.contains("dispatchPongAsync(session, ctrl, ctrlLen);"),
                "pumpUpstreamFrames must dispatch WS PONG asynchronously off RX thread");
        check(wsSrc.contains("writeLock.tryLock()"),
                "dispatchPongAsync must use non-blocking writeLock.tryLock() fast path");
        check(wsSrc.contains("PONG_EXECUTOR"),
                "ColgramTelegramWsBridge must define bounded PONG_EXECUTOR");
    }

    private static void testProfileBuilderHysteria2AdaptiveBbr() throws Exception {
        try {
            ColgramSubscription.Node hy2 = ColgramSubscription.parse(
                    "hysteria2://secret@example.com:443/?sni=example.com#Hy2").get(0);
            JSONObject hy2Profile = new JSONObject(ColgramProfileBuilder.forSelectedNode(hy2));
            JSONObject hy2Out = hy2Profile.getJSONArray("outbounds").getJSONObject(0);
            check(!hy2Out.has("up_mbps") && !hy2Out.has("down_mbps"),
                    "Hysteria2 must omit hardcoded up_mbps/down_mbps to enable adaptive BBR");

            ColgramSubscription.Node hy1 = ColgramSubscription.parse(
                    "hysteria://example.com:443?auth=secret&peer=example.com#Hy1").get(0);
            JSONObject hy1Profile = new JSONObject(ColgramProfileBuilder.forSelectedNode(hy1));
            JSONObject hy1Out = hy1Profile.getJSONArray("outbounds").getJSONObject(0);
            check(hy1Out.getInt("up_mbps") == 50 && hy1Out.getInt("down_mbps") == 200,
                    "Hysteria v1 must keep required up_mbps/down_mbps");
        } catch (RuntimeException stub) {
            String msg = String.valueOf(stub.getMessage());
            if (msg.contains("Stub!") || msg.contains("org.json")) {
                String pbSrc = Files.readString(
                        Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"),
                        StandardCharsets.UTF_8);
                int hy2Idx = pbSrc.indexOf("ColgramSubscription.HYSTERIA2.equals(node.protocol)");
                int hy1Idx = pbSrc.indexOf("ColgramSubscription.HYSTERIA.equals(node.protocol)");
                check(hy2Idx > 0 && hy1Idx > hy2Idx, "ProfileBuilder HYSTERIA2/HYSTERIA blocks present");
                String hy2Block = pbSrc.substring(hy2Idx, hy1Idx);
                check(!hy2Block.contains("up_mbps") && !hy2Block.contains("down_mbps"),
                        "Hysteria2 block must omit hardcoded up_mbps/down_mbps");
            } else {
                throw stub;
            }
        }
    }

    private static void testProxyManagerAndEngineHelpers() throws Exception {
        Field stallF = ColgramProxyManager.class.getDeclaredField("V2_UNREACHABLE_DIAL_FALLBACK_STALL_MS");
        stallF.setAccessible(true);
        Field probeF = ColgramProxyManager.class.getDeclaredField("FAST_WAKE_PROXY_PROBE_TIMEOUT_MS");
        probeF.setAccessible(true);
        Field debounceF = ColgramProxyManager.class.getDeclaredField("V2_LOST_DEBOUNCE_MS");
        debounceF.setAccessible(true);
        check(stallF.getLong(null) == 12_000L, "V2_UNREACHABLE_DIAL_FALLBACK_STALL_MS must stay 12000L");
        check(probeF.getInt(null) == 1_200, "FAST_WAKE_PROXY_PROBE_TIMEOUT_MS must stay 1200");
        check(debounceF.getLong(null) == 2_000L, "V2_LOST_DEBOUNCE_MS must be 2000L");

        String pmSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java"),
                StandardCharsets.UTF_8);
        check(pmSrc.contains("effectiveV2UnreachableDialFallbackStallMs()"),
                "ColgramProxyManager must scale unreachable stall threshold on slow networks");
        check(pmSrc.contains("lastV2LocalProxyErrorBucketMs"),
                "ColgramProxyManager must bucket V2 local proxy errors per 2s");
        check(pmSrc.contains("scheduleDebouncedLostTask(V2_LOST_DEBOUNCE_MS,"),
                "ColgramProxyManager must debounce V2 onLost");
        check(pmSrc.contains("public static void onV2MediaDownloadStalled(int dcId)"),
                "ColgramProxyManager must forward media download stalls to MasqueH2Engine");
        check(pmSrc.contains("getLinkDownstreamBandwidthKbps()"),
                "queryOnlineNetworkState must inspect real downstream bandwidth");

        long rtt = MasqueH2Engine.getObservedPingRttMs();
        check(rtt >= 0L, "MasqueH2Engine.getObservedPingRttMs() must be non-negative");
        String dpiSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
                StandardCharsets.UTF_8);
        check(dpiSrc.contains("computeColdUnverifiedRawTimeoutMs("),
                "ColgramDpiBypass must compute RTT-adaptive coldUnverifiedRaw timeout");
        check(dpiSrc.contains("&& !isHighRttSlowLink()"),
                "ColgramDpiBypass must suppress DESYNC_STREAM_THROTTLED on high-RTT slow links");
    }

    public static void main(String[] args) throws Exception {
        testMasqueH2CarrierConstantsAndHighRttAdaptation();
        testMasqueTcpFlowBackoffAndWindowCap();
        testMasqueUdpSessionNoNegCacheOnTimeout();
        testDohStaleIfErrorAndHighRttPoolCap();
        testWsBridgeBudgetsAndAsyncPong();
        testProfileBuilderHysteria2AdaptiveBbr();
        testProxyManagerAndEngineHelpers();
        System.out.println("ColgramCg83ReliabilityTest: ALL " + passed + " checks passed");
    }
}
