package org.colgram.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM verification suite for CG19 Workstream A:
 * - Cross-transport handoff preserves persisted hints while resetting runtime trackers, L3 state, and sessions
 * - closeAllActiveSessions preserves System-Wide isolation while onTransportSwitch & VPN handoff tear down both
 * - ColgramLocalDnsProxy, ColgramDohResolver, and ColgramCallUdpRelay flush caches/inflight/UDP on network change
 * - reapStaleSessionsAt reaps small periodic keepalive pings without delaying 60s while protecting bulk uploads
 * - Adaptive cellular keepalive modes, live socket retuning, screen-off hook, and cellular prewarm cadence
 */
public final class ColgramCg19HandoffBatteryTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static final class TrackingSocket extends Socket {
        final AtomicBoolean closed = new AtomicBoolean(false);

        @Override
        public synchronized void close() {
            closed.set(true);
        }

        @Override
        public boolean isClosed() {
            return closed.get();
        }

        @Override
        public boolean isConnected() {
            return !closed.get();
        }
    }

    private static final class TrackingCloseable implements Closeable {
        final AtomicBoolean closed = new AtomicBoolean(false);

        @Override
        public void close() {
            closed.set(true);
        }
    }

    private static void cleanupAll() {
        ColgramDpiBypass.closeAllActiveSessions();
        ColgramDpiBypass.closeAllSystemWideSessions();
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramDpiBypass.resetPersistedHintsForTest();
        ColgramDpiBypass.resetL3WhitelistCache();
        ColgramDpiBypass.setScreenInteractiveForKeepalive(true);
        ColgramProxyManager.resetTransportStateForTest();
        ColgramDohResolver.onNetworkChanged();
        ColgramCallUdpRelay.onNetworkChanged();
        ColgramTelegramWsBridge.setPrewarmEnabledForTest(false);
        ColgramTelegramWsBridge.drainPrewarmedPool();
    }

    private static void testTransportSwitchPreservesHintsAndClosesBothPools() {
        cleanupAll();
        try {
            ColgramDpiBypass.persistDesyncStrategyHint(true, 4);
            ColgramDpiBypass.persistDesyncStrategyHint(false, 2);
            ColgramDpiBypass.persistWssHint(true, 3, 1);
            ColgramDpiBypass.persistWssHint(false, 1, 2);
            ColgramDpiBypass.setStrictL3WhitelistForTest(true);
            check(ColgramDpiBypass.isStrictL3WhitelistDetected(), "strict L3 flag must be set before handoff");

            TrackingSocket tgClient = new TrackingSocket();
            TrackingCloseable tgUp = new TrackingCloseable();
            TrackingSocket sysClient = new TrackingSocket();
            TrackingCloseable sysUp = new TrackingCloseable();
            ColgramDpiBypass.registerActiveSession(tgClient, tgUp, true, true, false);
            ColgramDpiBypass.registerActiveSession(sysClient, sysUp, false, false, true);

            // CG18 lock: closeAllActiveSessions MUST stay Telegram-only
            ColgramDpiBypass.closeAllActiveSessions();
            check(tgUp.closed.get(), "closeAllActiveSessions must close Telegram session");
            check(!sysUp.closed.get(), "closeAllActiveSessions must NOT close System-Wide session");
            check(ColgramDpiBypass.systemWideSessionCountForTest() == 1, "System-Wide session count stays 1");

            // Now simulate cross-transport Wi-Fi -> Cellular handoff
            TrackingSocket tgClient2 = new TrackingSocket();
            TrackingCloseable tgUp2 = new TrackingCloseable();
            ColgramDpiBypass.registerActiveSession(tgClient2, tgUp2, true, true, false);
            long epochBefore = ColgramDpiBypass.currentNetworkEpochForTest();

            ColgramDpiBypass.onTransportSwitch(true);

            check(ColgramDpiBypass.isCellularNetwork(), "onTransportSwitch(true) must set cellular=true");
            check(ColgramTelegramWsBridge.isCellularNetwork(), "WsBridge cellular must follow onTransportSwitch");
            check(ColgramDpiBypass.currentNetworkEpochForTest() > epochBefore, "networkEpoch must increment");
            check(tgUp2.closed.get() && tgClient2.isClosed(), "onTransportSwitch must close Telegram session");
            check(sysUp.closed.get() && sysClient.isClosed(), "onTransportSwitch must close System-Wide session");
            check(ColgramDpiBypass.activeSessionCountForTest() == 0, "ACTIVE_SESSIONS must be empty");
            check(ColgramDpiBypass.systemWideSessionCountForTest() == 0, "SYSTEM_WIDE_SESSIONS must be empty");
            check(!ColgramDpiBypass.isStrictL3WhitelistDetected(), "onTransportSwitch must reset stale L3 detection");

            // Persisted per-transport hints MUST survive onTransportSwitch
            check(ColgramDpiBypass.preferredStrategyForTest(true) == 4, "cell_strat hint must survive onTransportSwitch");
            check(ColgramDpiBypass.preferredStrategyForTest(false) == 2, "wifi_strat hint must survive onTransportSwitch");
            check(ColgramDpiBypass.wssFragHintForTest(true) == 3, "cell_ws_frag hint must survive onTransportSwitch");
            check(ColgramDpiBypass.wssFragHintForTest(false) == 1, "wifi_ws_frag hint must survive onTransportSwitch");

            // Switching back to Wi-Fi must also clear L3 cache & work cleanly
            ColgramDpiBypass.setStrictL3WhitelistForTest(true);
            ColgramDpiBypass.onTransportSwitch(false);
            check(!ColgramDpiBypass.isCellularNetwork(), "onTransportSwitch(false) must clear cellular=false");
            check(!ColgramDpiBypass.isStrictL3WhitelistDetected(), "CELLULAR->WIFI switch must clear strict L3 immediately");

            // clearConnectionFailureBackoff remains full reset for benchmark compatibility
            ColgramDpiBypass.clearConnectionFailureBackoff();
            check(ColgramDpiBypass.wssFragHintForTest(true) == -1, "clearConnectionFailureBackoff still clears WSS hint");
        } finally {
            cleanupAll();
        }
    }

    private static void testVpnPhysicalNetworkChanged() {
        cleanupAll();
        try {
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramDpiBypass.persistDesyncStrategyHint(true, 4);
            ColgramDpiBypass.persistDesyncStrategyHint(false, 2);

            TrackingSocket tgClient = new TrackingSocket();
            TrackingCloseable tgUp = new TrackingCloseable();
            TrackingSocket sysClient = new TrackingSocket();
            TrackingCloseable sysUp = new TrackingCloseable();
            ColgramDpiBypass.registerActiveSession(tgClient, tgUp, true, true, false);
            ColgramDpiBypass.registerActiveSession(sysClient, sysUp, false, false, true);

            long epochBefore = ColgramDpiBypass.currentNetworkEpochForTest();
            ColgramProxyManager.onVpnPhysicalNetworkChanged(false, true);
            ColgramProxyManager.onVpnPhysicalNetworkChanged(true, true);

            check(ColgramDpiBypass.isCellularNetwork(), "VPN physical transition to cellular must flip flag");
            check(ColgramDpiBypass.currentNetworkEpochForTest() > epochBefore, "VPN handoff must bump epoch");
            check(tgUp.closed.get(), "VPN handoff must close active Telegram session");
            check(sysUp.closed.get(), "VPN handoff must close active System-Wide session");
            check(ColgramDpiBypass.preferredStrategyForTest(true) == 4, "VPN handoff preserves persisted cellular hint");

            // Physical link loss under VPN must tear down live sessions immediately
            TrackingSocket sysClient2 = new TrackingSocket();
            TrackingCloseable sysUp2 = new TrackingCloseable();
            ColgramDpiBypass.registerActiveSession(sysClient2, sysUp2, false, false, true);
            ColgramProxyManager.onVpnPhysicalNetworkChanged(true, false);
            check(sysUp2.closed.get(), "VPN physical drop (hasNetwork=false) must close System-Wide session");
        } finally {
            cleanupAll();
        }
    }

    @SuppressWarnings("unchecked")
    private static void testDnsDohAndUdpFlush() throws Exception {
        cleanupAll();
        ColgramLocalDnsProxy dnsProxy = new ColgramLocalDnsProxy(true);
        try {
            // 1) ColgramLocalDnsProxy: cache & inflight aborted + epoch incremented on onNetworkChanged()
            Field cacheF = ColgramLocalDnsProxy.class.getDeclaredField("cache");
            cacheF.setAccessible(true);
            Map<String, Object> localCache = (Map<String, Object>) cacheF.get(dnsProxy);

            Class<?> cacheEntryCls = Class.forName("org.colgram.core.ColgramLocalDnsProxy$CacheEntry");
            Constructor<?> ceCtor = cacheEntryCls.getDeclaredConstructor(byte[].class, long.class, long.class);
            ceCtor.setAccessible(true);
            long nowMs = System.currentTimeMillis();
            localCache.put("cdn.example:1", ceCtor.newInstance(new byte[]{1, 2, 3, 4}, nowMs + 60_000L, nowMs + 120_000L));

            Field inflightF = ColgramLocalDnsProxy.class.getDeclaredField("inflightByKey");
            inflightF.setAccessible(true);
            Map<String, CompletableFuture<byte[]>> inflight =
                    (Map<String, CompletableFuture<byte[]>>) inflightF.get(dnsProxy);
            CompletableFuture<byte[]> pending = new CompletableFuture<>();
            inflight.put("cdn.example:1", pending);

            Field dnsEpochF = ColgramLocalDnsProxy.class.getDeclaredField("networkEpoch");
            dnsEpochF.setAccessible(true);
            long beforeDnsEpoch = ((AtomicLong) dnsEpochF.get(dnsProxy)).get();

            dnsProxy.onNetworkChanged();

            check(localCache.isEmpty(), "LocalDnsProxy cache must be cleared on onNetworkChanged");
            check(inflight.isEmpty(), "LocalDnsProxy inflightByKey must be cleared on onNetworkChanged");
            check(pending.isDone() && pending.getNow(new byte[]{1}) == null,
                    "pending inflight lookup must complete with null immediately on network change");
            check(((AtomicLong) dnsEpochF.get(dnsProxy)).get() > beforeDnsEpoch, "LocalDnsProxy networkEpoch must advance");

            // 2) ColgramDohResolver: cache, aaaaCache, IPv6 timestamps, and stale-epoch guard
            Field dohEpochF = ColgramDohResolver.class.getDeclaredField("dohEpoch");
            dohEpochF.setAccessible(true);
            long staleDohEpoch = ((AtomicLong) dohEpochF.get(null)).get();

            Method cacheRecM = ColgramDohResolver.class.getDeclaredMethod(
                    "cacheAndConvertRecords", String.class, int.class, String[].class, long.class);
            cacheRecM.setAccessible(true);
            InetAddress[] validWrite = (InetAddress[]) cacheRecM.invoke(
                    null, "api.telegram.org", 1, new String[]{"149.154.167.91"}, staleDohEpoch);
            check(validWrite != null && validWrite.length == 1, "current-epoch cache write must succeed");
            check(ColgramDohResolver.dnsCacheSizeForTest() >= 1, "DoH cache populated before flush");

            Field aaaaF = ColgramDohResolver.class.getDeclaredField("aaaaCache");
            aaaaF.setAccessible(true);
            Map<String, Object> aaaaCache = (Map<String, Object>) aaaaF.get(null);
            Class<?> dohEntryCls = Class.forName("org.colgram.core.ColgramDohResolver$DnsCacheEntry");
            Constructor<?> deCtor = dohEntryCls.getDeclaredConstructor(long.class, InetAddress[].class);
            deCtor.setAccessible(true);
            aaaaCache.put("api.telegram.org", deCtor.newInstance(System.currentTimeMillis(), new InetAddress[0]));

            Field ipv6AtF = ColgramDohResolver.class.getDeclaredField("lastIpv6CheckAt");
            ipv6AtF.setAccessible(true);
            ipv6AtF.setLong(null, 999_999L);
            Field vpnIpv6AtF = ColgramDohResolver.class.getDeclaredField("lastVpnIpv6CheckAt");
            vpnIpv6AtF.setAccessible(true);
            vpnIpv6AtF.setLong(null, 999_999L);

            ColgramDohResolver.onNetworkChanged();

            check(ColgramDohResolver.dnsCacheSizeForTest() == 0, "DoH v4 cache must clear on onNetworkChanged");
            check(aaaaCache.isEmpty(), "DoH AAAA cache must clear on onNetworkChanged");
            check(ipv6AtF.getLong(null) == 0L, "lastIpv6CheckAt must reset to 0 on onNetworkChanged");
            check(vpnIpv6AtF.getLong(null) == 0L, "lastVpnIpv6CheckAt must reset to 0 on onNetworkChanged");

            // Stale-epoch result from before network change must NOT re-populate cache
            InetAddress[] staleWrite = (InetAddress[]) cacheRecM.invoke(
                    null, "stale.example", 1, new String[]{"9.9.9.9"}, staleDohEpoch);
            check(staleWrite == null || staleWrite.length == 0 || ColgramDohResolver.dnsCacheSizeForTest() == 0,
                    "stale-epoch DoH cache write must be dropped cleanly");
            check(ColgramDohResolver.dnsCacheSizeForTest() == 0, "stale-epoch DoH write must leave cache empty");

            // 3) ColgramCallUdpRelay: HOST_DNS_CACHE + tracked live upstream UDP sockets closed
            Field hostDnsF = ColgramCallUdpRelay.class.getDeclaredField("HOST_DNS_CACHE");
            hostDnsF.setAccessible(true);
            Map<String, Object> hostDnsCache = (Map<String, Object>) hostDnsF.get(null);
            Class<?> udpEntryCls = Class.forName("org.colgram.core.ColgramCallUdpRelay$DnsCacheEntry");
            Constructor<?> ueCtor = udpEntryCls.getDeclaredConstructor(InetAddress.class, long.class);
            ueCtor.setAccessible(true);
            hostDnsCache.put("voice.example", ueCtor.newInstance(InetAddress.getLoopbackAddress(), System.currentTimeMillis() + 60_000L));

            Map<InetSocketAddress, DatagramSocket> fakeUpstreams = new ConcurrentHashMap<>();
            DatagramSocket udpSock = new DatagramSocket(0);
            fakeUpstreams.put(new InetSocketAddress(InetAddress.getLoopbackAddress(), 443), udpSock);
            ColgramCallUdpRelay.registerUpstreamMapForTest(fakeUpstreams);
            try {
                int closedUdp = ColgramCallUdpRelay.onNetworkChanged();
                check(closedUdp == 1, "onNetworkChanged must close 1 live UDP upstream socket, got " + closedUdp);
                check(udpSock.isClosed(), "tracked UDP upstream DatagramSocket must be closed immediately");
                check(fakeUpstreams.isEmpty(), "tracked upstream map must be cleared");
                check(hostDnsCache.isEmpty(), "ColgramCallUdpRelay HOST_DNS_CACHE must clear on network change");
            } finally {
                ColgramCallUdpRelay.unregisterUpstreamMapForTest(fakeUpstreams);
                if (!udpSock.isClosed()) udpSock.close();
            }
        } finally {
            dnsProxy.close();
            cleanupAll();
        }
    }

    private static void testReapStaleSessionsSmallPingVsBulkUpload() {
        cleanupAll();
        try {
            long t0 = 10_000L;

            // 1) Dead socket receiving only small 64B periodic keepalive pings MUST be reaped at maxPendingReplyMs (46s)
            TrackingSocket pingClient = new TrackingSocket();
            TrackingCloseable pingUp = new TrackingCloseable();
            ColgramDpiBypass.ActiveSession pingSession =
                    ColgramDpiBypass.registerActiveSessionAt(pingClient, pingUp, true, t0);
            pingSession.onClientTx(t0, 64);
            pingSession.onClientTx(t0 + 20_000L, 64);
            pingSession.onClientTx(t0 + 40_000L, 64);

            // 2) Active bulk upload (>= 2KB unacked chunks) MUST be protected at 46s, reaped at 61s ceiling
            TrackingSocket uploadClient = new TrackingSocket();
            TrackingCloseable uploadUp = new TrackingCloseable();
            ColgramDpiBypass.ActiveSession uploadSession =
                    ColgramDpiBypass.registerActiveSessionAt(uploadClient, uploadUp, true, t0);
            uploadSession.onClientTx(t0, 16_384);
            uploadSession.onClientTx(t0 + 30_000L, 16_384);

            // 3) Legacy 1-arg onClientTx caller must stay compatible with existing tests
            TrackingSocket legacyClient = new TrackingSocket();
            TrackingCloseable legacyUp = new TrackingCloseable();
            ColgramDpiBypass.ActiveSession legacySession =
                    ColgramDpiBypass.registerActiveSessionAt(legacyClient, legacyUp, true, t0);
            legacySession.onClientTx(t0);
            legacySession.onClientTx(t0 + 30_000L);

            int reapedAt46s = ColgramDpiBypass.reapStaleSessionsAt(t0 + 46_000L, 45_000L, 0L);
            check(reapedAt46s == 1, "only ping-only dead session should reap at 46s, got " + reapedAt46s);
            check(pingUp.closed.get(), "small-ping unreplied session must reap at 46s instead of hanging 60s");
            check(!uploadUp.closed.get(), "bulk upload >= 2KB must stay protected at 46s");
            check(!legacyUp.closed.get(), "legacy 1-arg onClientTx session must stay protected at 46s");

            int reapedAt61s = ColgramDpiBypass.reapStaleSessionsAt(t0 + 61_000L, 45_000L, 0L);
            check(reapedAt61s == 2, "both remaining sessions exceed 60s hard ceiling at 61s, got " + reapedAt61s);
            check(uploadUp.closed.get() && legacyUp.closed.get(), "60s hard ceiling must reap stalled uploads");
        } finally {
            cleanupAll();
        }
    }

    private static void testAdaptiveKeepaliveAndPrewarmCadence() throws Exception {
        cleanupAll();
        try {
            // 1) Verify keepalive mode matrix
            check(ColgramDpiBypass.computeCellularKeepaliveMode(true, true, false, false)
                    == ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE, "screen ON + fg/sysWide -> ACTIVE");
            check(ColgramDpiBypass.computeCellularKeepaliveMode(false, true, false, false)
                    == ColgramDpiBypass.KEEPALIVE_MODE_ECO, "screen OFF + fg/sysWide -> ECO");
            check(ColgramDpiBypass.computeCellularKeepaliveMode(true, false, false, false)
                    == ColgramDpiBypass.KEEPALIVE_MODE_ECO, "screen ON + background (non-syswide) -> ECO");
            check(ColgramDpiBypass.computeCellularKeepaliveMode(true, true, true, false)
                    == ColgramDpiBypass.KEEPALIVE_MODE_ECO, "throttled/powersave -> ECO");
            check(ColgramDpiBypass.computeCellularKeepaliveMode(true, true, false, true)
                    == ColgramDpiBypass.KEEPALIVE_MODE_DOZE, "device idle -> DOZE");

            // 2) Verify screen-off hook and live retuning state transitions
            ColgramDpiBypass.setCellularNetwork(true);
            check(ColgramDpiBypass.isScreenInteractiveForKeepalive(), "screen interactive starts true");
            ColgramProxyManager.onScreenTurnedOff();
            check(!ColgramDpiBypass.isScreenInteractiveForKeepalive(),
                    "onScreenTurnedOff must immediately switch keepalive interactive state to false");
            ColgramDpiBypass.retuneLiveSocketsKeepalive(true, true);
            check(ColgramDpiBypass.isScreenInteractiveForKeepalive(),
                    "retuneLiveSocketsKeepalive(true, true) must restore interactive=true");

            // 3) Verify cellular prewarm constants & TTL expiration vs 120s refresh cadence
            Field ttlF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_PREWARM_TTL_MS");
            ttlF.setAccessible(true);
            check(ttlF.getLong(null) == 90_000L, "CELLULAR_PREWARM_TTL_MS must be 90_000L");

            Field refreshF = ColgramTelegramWsBridge.class.getDeclaredField("CELLULAR_PREWARM_REFRESH_MS");
            refreshF.setAccessible(true);
            check(refreshF.getLong(null) == 120_000L, "CELLULAR_PREWARM_REFRESH_MS must be 120_000L");

            ColgramTelegramWsBridge.setPrewarmEnabledForTest(true);
            ColgramTelegramWsBridge.setCellularNetwork(true);
            ColgramTelegramWsBridge.drainPrewarmedPool();
            TrackingSocket dummySock = new TrackingSocket();
            ColgramTelegramWsBridge.WsSession fresh = new ColgramTelegramWsBridge.WsSession(
                    2, "149.154.167.220", "kws2.web.telegram.org", dummySock,
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            long now = System.currentTimeMillis();
            ColgramTelegramWsBridge.offerPrewarmedForTest(fresh, now - 10_000L, false);
            check(ColgramTelegramWsBridge.prewarmedPoolSizeForTest() == 1, "10s-old prewarmed entry offered");
            check(!ColgramTelegramWsBridge.needsForegroundRefreshForTest(2, false, false, now),
                    "10s-old cellular prewarm must not refresh yet under 90s TTL / 120s refresh");

            ColgramTelegramWsBridge.resetNetworkState(false);
            check(dummySock.isClosed(), "resetNetworkState(false) must close pooled sockets immediately");
            check(ColgramTelegramWsBridge.prewarmedPoolSizeForTest() == 0,
                    "resetNetworkState(false) must leave prewarm pool empty");
        } finally {
            cleanupAll();
        }
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        testTransportSwitchPreservesHintsAndClosesBothPools();
        testVpnPhysicalNetworkChanged();
        testDnsDohAndUdpFlush();
        testReapStaleSessionsSmallPingVsBulkUpload();
        testAdaptiveKeepaliveAndPrewarmCadence();
        System.out.println("ColgramCg19HandoffBatteryTest: " + checks + " checks PASS");
    }
}
