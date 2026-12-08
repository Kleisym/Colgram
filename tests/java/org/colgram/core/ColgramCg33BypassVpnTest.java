package org.colgram.core;

import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG33 Bypass Cold-Start Speed & Core System-DPI VPN Stability:
 *  1. Isolated bounded l3ProbePool (max 12), bounded <=2 edge/DC SYN targets, and losing-socket cancellation.
 *  2. ColgramUiBridge.isForegroundOrLaunching() decoupled from onActivityStarted() while staying false in bg.
 *  3. Cold-start onAppForegrounded() 10s L3 cache guard + onSystemDpiTransition() active-dial preservation.
 *  4. Non-initializing ConnectionsManager peek (no nice +10 background instantiation/priority inversion).
 *  5. recordWssL3RelaySuccess() persists cellular strict-L3 hint + instant debounced UI push on 0 -> >0 RX.
 *  6. Tightened cold cellular WSS race delays ({0, 60, 140}, edge {0, 60}, persisted {0, 80} x 2 modes).
 *  7. System-wide worker pool (512), dialRacePool (96), 4s systemWide half-close drain, and CallListener cap.
 *  8. SYSTEM_WIDE_SESSIONS stale/idle (>180s)/stalled reaper + eager reap at >=160 sessions.
 *  9. Full-SNI multi-tenant CDN bounded LRU cache (512 entries, 30m TTL) without polluting hostStrategies.
 * 10. STRATEGY_PLAIN_TLS fallback in Wi-Fi/Cellular/Java ladders, zero OOB in cellular Wave 1, single-write plain send.
 * 11. Physical Wi-Fi preference over standby cellular, overlay transport prefix fix, VPN handover anti-double-wipe,
 *     1800ms Wi-Fi onLost debounce, and ColgramConfig.isSystemDpiVpnEnabled() persistence.
 * 12. Native colgram_desync.c steady-state 25000ms POLLOUT vs 5000ms initial desync write contract.
 */
public final class ColgramCg33BypassVpnTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg33BypassVpnTest failed [" + checks + "]: " + msg);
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

    private static SharedPreferences createSimplePrefs(final Map<String, Object> backing) {
        final Class<?> spClass = SharedPreferences.class;
        final Class<?> edClass = SharedPreferences.Editor.class;
        return (SharedPreferences) Proxy.newProxyInstance(
                spClass.getClassLoader(),
                new Class<?>[]{spClass},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("contains".equals(name)) return backing.containsKey(args[0]);
                    if ("getAll".equals(name)) return new HashMap<>(backing);
                    if ("getString".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof String ? (String) v : (String) args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof Integer ? (Integer) v : (Integer) args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof Long ? (Long) v : (Long) args[1];
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof Boolean ? (Boolean) v : (Boolean) args[1];
                    }
                    if ("edit".equals(name)) {
                        final Map<String, Object> staged = new HashMap<>();
                        return Proxy.newProxyInstance(
                                edClass.getClassLoader(),
                                new Class<?>[]{edClass},
                                (ep, em, eargs) -> {
                                    String en = em.getName();
                                    if ("putString".equals(en) || "putInt".equals(en)
                                            || "putLong".equals(en) || "putBoolean".equals(en)) {
                                        staged.put((String) eargs[0], eargs[1]);
                                        return ep;
                                    }
                                    if ("remove".equals(en)) {
                                        staged.remove((String) eargs[0]);
                                        backing.remove((String) eargs[0]);
                                        return ep;
                                    }
                                    if ("clear".equals(en)) {
                                        staged.clear();
                                        backing.clear();
                                        return ep;
                                    }
                                    if ("commit".equals(en)) {
                                        backing.putAll(staged);
                                        return true;
                                    }
                                    if ("apply".equals(en)) {
                                        backing.putAll(staged);
                                        return null;
                                    }
                                    return ep;
                                });
                    }
                    return null;
                });
    }

    public static void main(String[] args) throws Exception {
        try {
            testIsolatedL3ProbePoolAndBoundedTargets();
            testForegroundOrLaunchingAndColdStartGuards();
            testTightenedColdCellularWsRaceAndPersistedHint();
            testWssL3RelayHintPersistenceAndInstantUiPush();
            testSystemWidePoolsHalfCloseReaperAndCallListenerCap();
            testMultiTenantSniLruCacheAndIsolation();
            testPlainTlsFallbackAndZeroOobCellularWave1();
            testNetworkCallbackGuardsOverlayPrefixAndConfigPersistence();
            testNativeDesyncSteadyWriteTimeoutContract();
            testNonWssEndpointCacheAndBadHeaderFallbackContract();
            System.out.println("ColgramCg33BypassVpnTest PASSED (" + checks + " checks)");
        } finally {
            ColgramUiBridge.setForegroundOrLaunchingOverrideForTest(null);
            ColgramDpiBypass.setUiStatusNotifyHookForTest(null);
            ColgramDpiBypass.setTcpStallProbeForTest(null);
            ColgramDpiBypass.closeAllActiveSessions();
            ColgramDpiBypass.closeAllSystemWideSessions();
            ColgramDpiBypass.resetStrategyStateForTest(false, ColgramDpiBypass.STRATEGY_SPLIT_1);
            ColgramDpiBypass.resetForTest();
            ColgramTelegramWsBridge.setCellularNetwork(false);
            ColgramTelegramWsBridge.resetNetworkState(false);
            ColgramProxyManager.resetTransportStateForTest();
            ColgramConfig.resetForTest();
        }
    }

    private static void testIsolatedL3ProbePoolAndBoundedTargets() throws Exception {
        check(ColgramDpiBypass.maxL3ProbeThreadsForTest() == 12,
                "Dedicated l3ProbePool must be bounded to 12 threads");
        CountDownLatch ran = new CountDownLatch(1);
        check(ColgramDpiBypass.executeL3Probe(ran::countDown), "executeL3Probe must accept tasks");
        check(ran.await(2, TimeUnit.SECONDS), "l3ProbePool task must execute promptly");

        List<String> fullDualEdges = ColgramDpiBypass.buildL3ProbeEdgeIps(true);
        List<String> boundedDualEdges = ColgramDpiBypass.selectBoundedL3ProbeIps(fullDualEdges, true, 2);
        check(boundedDualEdges.size() == 2, "Dual-stack bounded edge targets must be capped at 2");
        check(boundedDualEdges.get(0).indexOf(':') < 0 && boundedDualEdges.get(1).indexOf(':') >= 0,
                "Dual-stack bounded selection picks 1 IPv4 + 1 IPv6: " + boundedDualEdges);

        List<String> boundedV4Edges = ColgramDpiBypass.selectBoundedL3ProbeIps(
                ColgramDpiBypass.buildL3ProbeEdgeIps(false), false, 2);
        check(boundedV4Edges.size() == 2 && boundedV4Edges.get(0).indexOf(':') < 0
                        && boundedV4Edges.get(1).indexOf(':') < 0,
                "IPv4-only bounded edge selection picks 2 IPv4 targets: " + boundedV4Edges);

        List<String> boundedDcs = ColgramDpiBypass.selectBoundedL3ProbeIps(
                ColgramDpiBypass.buildL3ProbeDcIps(true), true, 2);
        check(boundedDcs.size() == 2, "Bounded DC probe targets must be capped at 2");

        // Verify probeAnyTcpSyn succeeds immediately when one loopback target answers and closes losers
        try (ServerSocket fastSrv = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread acceptOne = new Thread(() -> {
                try (Socket s = fastSrv.accept()) {
                    Thread.sleep(20L);
                } catch (Throwable ignored) {}
            }, "cg33-syn-probe-srv");
            acceptOne.setDaemon(true);
            acceptOne.start();
            Method probeAny = ColgramDpiBypass.class.getDeclaredMethod(
                    "probeAnyTcpSyn", List.class, int.class, int.class);
            probeAny.setAccessible(true);
            long t0 = System.nanoTime();
            boolean ok = (Boolean) probeAny.invoke(null,
                    Arrays.asList("127.0.0.1", "203.0.113.1"), fastSrv.getLocalPort(), 1_200);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            acceptOne.join(1_000L);
            check(ok, "probeAnyTcpSyn must return true when fast target connects");
            check(elapsedMs < 700L, "probeAnyTcpSyn must return & cancel losers without waiting full timeout, took " + elapsedMs + "ms");
        }
    }

    private static void testForegroundOrLaunchingAndColdStartGuards() throws Exception {
        ColgramUiBridge.setForegroundOrLaunchingOverrideForTest(null);
        check(!ColgramUiBridge.isAppInForeground(), "isAppInForeground is false in host JVM without Activity");
        check(!ColgramUiBridge.isForegroundOrLaunching(),
                "isForegroundOrLaunching stays false in background/headless state (MY_PACKAGE_REPLACED safe)");

        ColgramUiBridge.setForegroundOrLaunchingOverrideForTest(Boolean.TRUE);
        check(ColgramUiBridge.isForegroundOrLaunching(), "isForegroundOrLaunching reflects launching foreground");
        check(!ColgramUiBridge.isAppInForeground(), "isAppInForeground remains strict UI-anchor check");
        ColgramUiBridge.setForegroundOrLaunchingOverrideForTest(Boolean.FALSE);
        check(!ColgramUiBridge.isForegroundOrLaunching(), "isForegroundOrLaunching honors false override");
        ColgramUiBridge.setForegroundOrLaunchingOverrideForTest(null);

        // Cold-start onAppForegrounded 10s L3 cache guard
        check(!ColgramProxyManager.shouldResetL3CacheOnForeground(false, 10_000L, 10_300L, true),
                "Must NOT reset L3 cache within first 10s of cold start when probe is in-flight or fresh");
        check(ColgramProxyManager.shouldResetL3CacheOnForeground(false, 10_000L, 10_300L, false),
                "May reset L3 cache if no probe is in-flight or fresh");
        check(ColgramProxyManager.shouldResetL3CacheOnForeground(false, 10_000L, 21_000L, true),
                "May reset L3 cache after 10s cold-start window elapses");
        check(!ColgramProxyManager.shouldResetL3CacheOnForeground(true, 10_000L, 30_000L, false),
                "Must never reset confirmed strictL3Detected cache via foreground guard");

        // onSystemDpiTransition(true) preserves active cold-start dials
        check(ColgramProxyManager.shouldSkipSystemDpiTeardown(true, false, true),
                "onSystemDpiTransition(true) must skip teardown while dials/handshakes are active");
        check(ColgramProxyManager.shouldSkipSystemDpiTeardown(false, true, false),
                "onSystemDpiTransition(false) skips teardown when already connected");
        check(!ColgramProxyManager.shouldSkipSystemDpiTeardown(false, false, true),
                "onSystemDpiTransition(false) still flushes when disconnected");

        // Non-initializing ConnectionsManager peek never throws or instantiates in JVM
        Method peek = ColgramProxyManager.class.getDeclaredMethod("peekConnectionsManagerInstance", int.class);
        peek.setAccessible(true);
        check(peek.invoke(null, 0) == null, "peekConnectionsManagerInstance returns null when uninited");
        check(!ColgramProxyManager.isTelegramConnected(), "isTelegramConnected returns false cleanly without instantiating");
    }

    private static void testTightenedColdCellularWsRaceAndPersistedHint() {
        check(Arrays.equals(ColgramTelegramWsBridge.buildColdRaceDelaysMs(true), new long[]{0L, 60L, 140L}),
                "Cold cellular WSS race delays must be {0, 60, 140}ms");
        check(Arrays.equals(ColgramTelegramWsBridge.connectEdgeRaceDelaysMs(true), new long[]{0L, 60L}),
                "Cold cellular edge race delays must be {0, 60}ms");
        check(Arrays.equals(ColgramTelegramWsBridge.buildColdRaceDelaysMs(true, true), new long[]{0L, 80L}),
                "Persisted cell_ws_frag cold delays must be {0, 80}ms");
        int[] persistedModes = ColgramTelegramWsBridge.buildColdRaceModes(
                ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC, true, true, true);
        check(persistedModes.length == 2
                        && persistedModes[0] == ColgramTelegramWsBridge.FRAG_SPOOF_SNI_TLSREC
                        && persistedModes[1] != persistedModes[0],
                "Persisted cell_ws_frag launches persisted mode at 0ms + 1 distinct backup at 80ms: "
                        + Arrays.toString(persistedModes));
    }

    private static void testWssL3RelayHintPersistenceAndInstantUiPush() throws Exception {
        ColgramDpiBypass.setCellularNetwork(true);
        ColgramDpiBypass.setCellularStrictL3HintAtForTest(0L);
        check(!ColgramDpiBypass.hasRecentPersistedStrictL3Hint(), "Strict L3 hint starts cleared");

        final AtomicInteger uiPushes = new AtomicInteger(0);
        ColgramDpiBypass.setUiStatusNotifyHookForTest(uiPushes::incrementAndGet);
        ColgramDpiBypass.resetCarriageCounters();

        // First bytesFromTarget 0 -> >0 triggers immediate UI push once
        ColgramDpiBypass.addFromTargetBytes(64L);
        check(uiPushes.get() == 1, "First 0 -> >0 bytesFromTarget must push UI status immediately");
        ColgramDpiBypass.addFromTargetBytes(128L);
        check(uiPushes.get() == 1, "Subsequent bytesFromTarget chunks must not spam UI notifications");

        // recordWssL3RelaySuccess must persist cellular strict-L3 hint
        Method recWss = ColgramDpiBypass.class.getDeclaredMethod(
                "recordWssL3RelaySuccess", ColgramProxyChain.Relay.class, String.class, int.class, boolean.class);
        recWss.setAccessible(true);
        ColgramProxyChain.Relay relay = new ColgramProxyChain.Relay("198.51.100.77", 1080, true);
        recWss.invoke(null, relay, "kws2.web.telegram.org", 2, false);
        check(ColgramDpiBypass.hasRecentPersistedStrictL3Hint(),
                "recordWssL3RelaySuccess on cellular MUST persist cellularStrictL3Hint");

        // onDirectLayer1Success clears strict-L3 hint and notifies UI cleanly
        ColgramDpiBypass.resetCarriageCounters();
        int beforeDirect = uiPushes.get();
        ColgramDpiBypass.onDirectLayer1Success();
        check(!ColgramDpiBypass.hasRecentPersistedStrictL3Hint(),
                "onDirectLayer1Success must clear cellular strict-L3 hint");
        check(uiPushes.get() > beforeDirect, "onDirectLayer1Success must push UI status transition");

        ColgramDpiBypass.setUiStatusNotifyHookForTest(null);
        ColgramDpiBypass.setCellularNetwork(false);
    }

    private static void testSystemWidePoolsHalfCloseReaperAndCallListenerCap() throws Exception {
        check(ColgramDpiBypass.maxSystemWideWorkerThreadsForTest() == 512,
                "MAX_SYSTEM_WIDE_WORKER_THREADS must be 512 (2x SYSTEM_WIDE_CLIENT_CAP)");
        check(ColgramDpiBypass.maxDialRaceThreadsForTest() == 96,
                "MAX_DIAL_RACE_THREADS must be 96");
        check(ColgramDpiBypass.postHalfCloseTimeoutMs(true) == 4_000,
                "systemWide half-close drain timeout must be 4000ms");
        check(ColgramDpiBypass.postHalfCloseTimeoutMs(false) == 15_000,
                "non-systemWide half-close drain timeout stays 15000ms");
        check(ColgramDpiBypass.canAcceptSystemWideWorkerPair(),
                "canAcceptSystemWideWorkerPair must allow admissions when pool is healthy");

        // Package-private CallListener(clientCap, backlog) for Subscription VPN uplink (no activeSystemDpiVpn side effect)
        try (ColgramDpiBypass.CallListener uplink = new ColgramDpiBypass.CallListener(256, 128)) {
            check(uplink.clientCapForTest() == 256, "Custom CallListener clientCap must be 256");
            check(ColgramDpiBypass.activeSystemDpiVpn() == null,
                    "Non-systemWide custom CallListener must NOT set activeSystemDpiVpn");
        }

        // SYSTEM_WIDE_SESSIONS reaper: evicts dead, stalled, 45s pending, and >180s idle; spares healthy
        ColgramDpiBypass.closeAllSystemWideSessions();
        long t0 = 5_000_000L;
        DummySocket deadCli = new DummySocket();
        deadCli.close();
        DummyCloseable deadUp = new DummyCloseable();
        ColgramDpiBypass.registerActiveSessionAt(deadCli, deadUp, false, false, true, t0);

        DummySocket stalledCli = new DummySocket();
        DummyCloseable stalledUp = new DummyCloseable();
        ColgramDpiBypass.registerActiveSessionAt(stalledCli, stalledUp, false, false, true, t0);

        DummySocket idleCli = new DummySocket();
        DummyCloseable idleUp = new DummyCloseable();
        ColgramDpiBypass.registerActiveSessionAt(idleCli, idleUp, false, false, true, t0);

        DummySocket healthyCli = new DummySocket();
        DummyCloseable healthyUp = new DummyCloseable();
        ColgramDpiBypass.ActiveSession healthy =
                ColgramDpiBypass.registerActiveSessionAt(healthyCli, healthyUp, false, false, true, t0);
        healthy.onUpstreamRx(t0 + 150_000L);

        ColgramDpiBypass.setTcpStallProbeForTest(u -> u == stalledUp);
        int reaped = ColgramDpiBypass.reapStaleSystemWideSessionsAt(t0 + 185_000L, ColgramDpiBypass.SYSTEM_WIDE_IDLE_REAP_MS);
        ColgramDpiBypass.setTcpStallProbeForTest(null);
        check(reaped == 3, "reapStaleSystemWideSessionsAt must evict dead + stalled + >180s idle (got " + reaped + ")");
        check(deadUp.closed.get() && stalledUp.closed.get() && idleUp.closed.get(),
                "Dead, stalled, and idle >180s system-wide sessions must be closed");
        check(!healthyUp.closed.get() && ColgramDpiBypass.systemWideSessionCountForTest() == 1,
                "Healthy active system-wide session must survive reap");
        ColgramDpiBypass.closeAllSystemWideSessions();
    }

    private static void testMultiTenantSniLruCacheAndIsolation() {
        ColgramDpiBypass.resetStrategyStateForTest(true, ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC);
        long t0 = 1_000_000L;
        String tenantA = "d111111abcdef8.cloudfront.net";
        String tenantB = "d222222abcdef8.cloudfront.net";

        // Caching tenantA in SNI LRU must NOT leak into tenantB or pollute hostStrategies
        ColgramDpiBypass.reportSniStrategyResultAt(tenantA, ColgramDpiBypass.STRATEGY_TLS_2REC_SNI, true, -1L, t0);
        check(ColgramDpiBypass.isSniStrategyConfirmedAt(tenantA, true, t0 + 1_000L),
                "Full SNI multi-tenant subdomain must be confirmed in sniHostStrategies");
        check(!ColgramDpiBypass.isSniStrategyConfirmedAt(tenantB, true, t0 + 1_000L),
                "Sibling multi-tenant subdomain must remain isolated");
        check(!ColgramDpiBypass.isHostStrategyConfirmed(tenantA, true),
                "hostStrategies must remain unpolluted for multi-tenant domains");

        // Bare multi-tenant suffix must NEVER be cached
        ColgramDpiBypass.reportSniStrategyResultAt("cloudfront.net", ColgramDpiBypass.STRATEGY_SPLIT_1, true, -1L, t0);
        check(!ColgramDpiBypass.isSniStrategyConfirmedAt("cloudfront.net", true, t0 + 1_000L),
                "Bare multi-tenant suffix must never be cached");

        // 30m TTL expiration
        check(!ColgramDpiBypass.isSniStrategyConfirmedAt(tenantA, true,
                        t0 + ColgramDpiBypass.SNI_HOST_STRATEGY_TTL_MS + 1L),
                "SNI strategy cache entry must expire after 30m TTL");

        // buildReplayPlanForSni promotes cached tenantA strategy to slot 0
        long tNow = System.currentTimeMillis();
        ColgramDpiBypass.reportSniStrategyResultAt(tenantA, ColgramDpiBypass.STRATEGY_PLAIN_TLS, true, -1L, tNow);
        int[] planA = ColgramDpiBypass.buildReplayPlanForSni("cloudfront.net", tenantA, true, true, 6);
        check(planA.length == 6 && planA[0] == ColgramDpiBypass.STRATEGY_PLAIN_TLS,
                "buildReplayPlanForSni must prioritize tenantA's cached SNI strategy at plan[0]");

        // Bounded LRU cap at 512 entries
        ColgramDpiBypass.clearSniHostStrategies();
        for (int i = 0; i < 600; i++) {
            ColgramDpiBypass.reportSniStrategyResultAt(
                    "tenant" + i + ".googleapis.com", ColgramDpiBypass.STRATEGY_SPLIT_1, true, -1L, tNow + i);
        }
        check(ColgramDpiBypass.sniHostStrategyCountForTest() == ColgramDpiBypass.MAX_SNI_HOST_STRATEGIES,
                "sniHostStrategies must stay bounded at LRU cap 512, got "
                        + ColgramDpiBypass.sniHostStrategyCountForTest());
        check(!ColgramDpiBypass.isSniStrategyConfirmedAt("tenant0.googleapis.com", true, tNow + 700),
                "Oldest LRU entry must be evicted once >512 entries inserted");
        check(ColgramDpiBypass.isSniStrategyConfirmedAt("tenant599.googleapis.com", true, tNow + 700),
                "Newest LRU entry must remain cached");
        ColgramDpiBypass.clearSniHostStrategies();
    }

    private static void testPlainTlsFallbackAndZeroOobCellularWave1() throws Exception {
        int[] cellLadder = ColgramDpiBypass.activeLadderFor(true, true);
        int[] wifiLadder = ColgramDpiBypass.activeLadderFor(false, true);
        int[] javaLadder = ColgramDpiBypass.activeLadderFor(true, false);

        int cellPlainIdx = -1, cellOobIdx = -1;
        for (int i = 0; i < cellLadder.length; i++) {
            if (cellLadder[i] == ColgramDpiBypass.STRATEGY_PLAIN_TLS) cellPlainIdx = i;
            if (cellLadder[i] == ColgramDpiBypass.STRATEGY_NATIVE_OOB1_ONLY_TLSREC) cellOobIdx = i;
        }
        check(cellPlainIdx >= 0 && cellPlainIdx < 9,
                "CELLULAR_LADDER must include STRATEGY_PLAIN_TLS within cellular maxAttempts=9, idx=" + cellPlainIdx);
        check(cellOobIdx >= 3,
                "STRATEGY_NATIVE_OOB1_ONLY_TLSREC must be moved OUT of Wave 1 cellular (idx >= 3), got " + cellOobIdx);

        int wifiPlainIdx = -1;
        for (int i = 0; i < wifiLadder.length; i++) {
            if (wifiLadder[i] == ColgramDpiBypass.STRATEGY_PLAIN_TLS) wifiPlainIdx = i;
        }
        check(wifiPlainIdx >= 0 && wifiPlainIdx < 6,
                "WIFI_LADDER must include STRATEGY_PLAIN_TLS within Wi-Fi maxAttempts=6, idx=" + wifiPlainIdx);

        boolean javaHasPlain = false;
        for (int s : javaLadder) {
            if (s == ColgramDpiBypass.STRATEGY_PLAIN_TLS) javaHasPlain = true;
        }
        check(javaHasPlain, "JAVA_ONLY_LADDER must include STRATEGY_PLAIN_TLS");

        // STRATEGY_PLAIN_TLS writes exact unmodified ClientHello bytes in a single write() call
        byte[] sampleTls = new byte[]{0x16, 0x03, 0x01, 0x00, 0x10, 0x01, 0x00, 0x00, 0x0c,
                0x03, 0x03, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        final AtomicInteger writeCalls = new AtomicInteger(0);
        ByteArrayOutputStream capture = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                writeCalls.incrementAndGet();
                super.write(b, off, len);
            }
        };
        ColgramDpiBypass.sendDesynced(null, capture, sampleTls, sampleTls.length, ColgramDpiBypass.STRATEGY_PLAIN_TLS);
        check(writeCalls.get() == 1 && Arrays.equals(sampleTls, capture.toByteArray()),
                "STRATEGY_PLAIN_TLS must send exact unmodified bytes in a single write without TLS split/OOB");

        // STRATEGY_PLAIN_TLS must never overwrite global preferred strategy
        ColgramDpiBypass.resetStrategyStateForTest(true, ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC);
        ColgramDpiBypass.reportHostStrategyResult("bank.example.com", ColgramDpiBypass.STRATEGY_PLAIN_TLS, true, true);
        check(ColgramDpiBypass.preferredStrategyForTest(true) == ColgramDpiBypass.STRATEGY_NATIVE_MULTI_SPLIT_TLSREC,
                "STRATEGY_PLAIN_TLS must stay host-scoped and never disable global cellular desync");
    }

    private static void testNetworkCallbackGuardsOverlayPrefixAndConfigPersistence() {
        // Active Wi-Fi with link/routes beats standby validated Cellular
        check(ColgramProxyManager.selectPreferredPhysicalTransport(false, true, true, true, true) == 1,
                "Unvalidated Wi-Fi with link/routes must beat standby validated Cellular");
        check(ColgramProxyManager.selectPreferredPhysicalTransport(true, false, true, true, true) == 1,
                "Validated Wi-Fi wins immediately");
        check(ColgramProxyManager.selectPreferredPhysicalTransport(false, false, true, true, true) == 2,
                "When Wi-Fi has no link/routes, validated Cellular wins");

        // overlay transport changed:<trigger> prefix bug fix
        check(ColgramProxyManager.isTransportSwitchReason("cellular transport changed"),
                "cellular transport changed recognized as transport switch");
        check(ColgramProxyManager.isTransportSwitchReason("overlay transport changed"),
                "exact overlay transport changed recognized");
        check(ColgramProxyManager.isTransportSwitchReason("overlay transport changed:available"),
                "prefixed overlay transport changed:available recognized");
        check(ColgramProxyManager.isTransportSwitchReason("overlay transport changed:capabilities"),
                "prefixed overlay transport changed:capabilities recognized");
        check(ColgramProxyManager.isTransportSwitchReason("overlay transport changed:lost"),
                "prefixed overlay transport changed:lost recognized");
        check(!ColgramProxyManager.isTransportSwitchReason("link properties changed"),
                "link properties changed is not a transport switch");

        // Wi-Fi onLost debounce constant & VPN recovery double-wipe suppression
        check(ColgramProxyManager.WIFI_LOST_DEBOUNCE_MS == 1_800L,
                "Wi-Fi onLost debounce must be 1800ms");
        check(ColgramProxyManager.shouldSkipDoubleWipeOnVpnRecovery(false, true, 50_000L, 51_500L),
                "Brief <5s same-transport VPN handover recovery must skip second session wipe");
        check(!ColgramProxyManager.shouldSkipDoubleWipeOnVpnRecovery(true, true, 50_000L, 51_500L),
                "Cross-transport VPN recovery must NOT skip full reset");
        check(!ColgramProxyManager.shouldSkipDoubleWipeOnVpnRecovery(false, true, 50_000L, 56_000L),
                "Extended >=5s outage recovery must NOT skip full reset");

        // ColgramConfig.isSystemDpiVpnEnabled() / setSystemDpiVpnEnabled(boolean)
        ColgramConfig.resetForTest();
        Map<String, Object> backing = new HashMap<>();
        SharedPreferences sp = createSimplePrefs(backing);
        ColgramConfig.migrateAndLoadForTest(sp);
        check(!ColgramConfig.isSystemDpiVpnEnabled(), "isSystemDpiVpnEnabled defaults to false");
        ColgramConfig.setSystemDpiVpnEnabled(true);
        check(ColgramConfig.isSystemDpiVpnEnabled(), "isSystemDpiVpnEnabled reflects setter true");
        check(Boolean.TRUE.equals(backing.get("system_dpi_vpn_enabled")),
                "setSystemDpiVpnEnabled(true) persists to SharedPreferences");
        ColgramConfig.resetForTest();
        check(!ColgramConfig.isSystemDpiVpnEnabled(), "resetForTest clears systemDpiVpnEnabled");
        ColgramConfig.migrateAndLoadForTest(sp);
        check(ColgramConfig.isSystemDpiVpnEnabled(),
                "isSystemDpiVpnEnabled restores persisted true state after reload");
    }

    private static void testNativeDesyncSteadyWriteTimeoutContract() throws Exception {
        Path cPath = Paths.get("colgram-core/src/main/cpp/colgram_desync.c");
        String src = Files.readString(cPath, StandardCharsets.UTF_8);
        check(src.contains("send_all_timeout(DesyncConn *conn, const uint8_t *buf, size_t len,"),
                "colgram_desync.c must define send_all_timeout");
        check(src.contains("return send_all_timeout(conn, buf, len, flags, 5000);"),
                "Initial desync ClientHello writes via send_all must keep 5000ms POLLOUT timeout");
        check(src.contains("rc = send_all_timeout(conn, tmp, (size_t)len, 0, 25000);"),
                "Steady-state nativeWrite must use 25000ms POLLOUT timeout");
    }

    private static void testNonWssEndpointCacheAndBadHeaderFallbackContract() throws Exception {
        ColgramDpiBypass.clearNonWssEndpointsForTest();
        check(!ColgramDpiBypass.isNonWssEndpoint("194.221.250.50", 443),
                "Empty non-WSS endpoint map starts clean");
        ColgramDpiBypass.markNonWssEndpoint("194.221.250.50", 443);
        check(ColgramDpiBypass.isNonWssEndpoint("194.221.250.50", 443),
                "Marked secreted-DC endpoint 194.221.250.50:443 must stay excluded from WSS");
        check(!ColgramDpiBypass.isNonWssEndpoint("194.221.250.50", 80),
                "Non-WSS exclusion must be port-scoped");
        check(!ColgramDpiBypass.isNonWssEndpoint("149.154.167.91", 443),
                "Marking 194.221.250.50:443 must not poison primary DC4 149.154.167.91:443");
        ColgramDpiBypass.resetForTest();
        check(!ColgramDpiBypass.isNonWssEndpoint("194.221.250.50", 443),
                "resetForTest must clear non-WSS endpoint exclusions");

        // Instant external-VPN transition priming + system-dpi hard reconnect
        ColgramDpiBypass.primeOverlayVpnHint(true);
        check(ColgramDpiBypass.isOverlayVpnActive(),
                "primeOverlayVpnHint(true) must immediately report overlayActive=true");
        ColgramDpiBypass.primeOverlayVpnHint(false);
        check(!ColgramDpiBypass.isOverlayVpnActive(),
                "primeOverlayVpnHint(false) must immediately clear overlayActive=false without 1s stale window");
        check(ColgramProxyManager.isHardNetworkChangeReason("system-dpi-transition"),
                "system-dpi-transition must count as a fast hard network change for tgnetForceReconnect");
    }
}
