package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM regression tests for CG46 hardening:
 *   1. ColgramDpiBypass: tightened thread pools, cancelable speculative WSS dials, TLS prefix
 *      detection, off-relay health callback with immediate cooldown, all-Main-DC idle gate,
 *      control RX vs app RX separation, closed WsSession pruning.
 *   2. ColgramTelegramWsBridge: cold prewarm primary-first ordering, cellular pool cap <= 7,
 *      48s idle refresh (< 57s /apiws cutoff), pre-cancelled dialSignedDc abort.
 *   3. ColgramWarpMasqueTunnel: bulkCarrier independent epoch counter, interactive fallback,
 *      exponential bulkIdentity enrolment backoff (30s -> 5m).
 *   4. ColgramProfileBuilder / ColgramWarpProfileBuilder: dynamic localhost port fallback.
 *   5. ColgramNotificationFilter / ColgramConfig: own-package default + opt-in prefs (default false).
 *   6. ColgramLocalReadStore / ColgramStorageSandbox: non-blocking async init & monotonic merge.
 */
public final class ColgramCg46HardeningTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static final class StubSocket extends Socket {
        private volatile boolean closed;

        @Override
        public synchronized void close() {
            closed = true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }
    }

    private static final class BlockingPrefs implements SharedPreferences {
        private final Map<String, Object> data;
        private final CountDownLatch enteredGetAll;
        private final CountDownLatch releaseGetAll;
        private final AtomicReference<String> getAllThreadName = new AtomicReference<>("");

        BlockingPrefs(Map<String, Object> initial, CountDownLatch entered, CountDownLatch release) {
            this.data = new HashMap<>(initial);
            this.enteredGetAll = entered;
            this.releaseGetAll = release;
        }

        @Override
        public Map<String, ?> getAll() {
            getAllThreadName.set(Thread.currentThread().getName());
            if (enteredGetAll != null) enteredGetAll.countDown();
            if (releaseGetAll != null) {
                try {
                    releaseGetAll.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            return new HashMap<>(data);
        }

        @Override
        public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }

        @Override
        public Set<String> getStringSet(String key, Set<String> defValues) {
            return defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Number ? ((Number) v).intValue() : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Number ? ((Number) v).longValue() : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Number ? ((Number) v).floatValue() : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }

        @Override
        public boolean contains(String key) {
            return data.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> pending = new HashMap<>();

                @Override public Editor putString(String key, String value) { pending.put(key, value); return this; }
                @Override public Editor putStringSet(String key, Set<String> values) { pending.put(key, values); return this; }
                @Override public Editor putInt(String key, int value) { pending.put(key, value); return this; }
                @Override public Editor putLong(String key, long value) { pending.put(key, value); return this; }
                @Override public Editor putFloat(String key, float value) { pending.put(key, value); return this; }
                @Override public Editor putBoolean(String key, boolean value) { pending.put(key, value); return this; }
                @Override public Editor remove(String key) { pending.put(key, null); return this; }
                @Override public Editor clear() { data.clear(); pending.clear(); return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    for (Map.Entry<String, Object> e : pending.entrySet()) {
                        if (e.getValue() == null) data.remove(e.getKey());
                        else data.put(e.getKey(), e.getValue());
                    }
                    pending.clear();
                }
            };
        }

        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
    }

    private static final class PrefsContext extends android.content.ContextWrapper {
        SharedPreferences sp;
        File filesDir;
        File cacheDir;

        PrefsContext() {
            super(null);
        }

        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return sp; }
        @Override public File getFilesDir() { return filesDir; }
        @Override public File getCacheDir() { return cacheDir; }
        @Override public File getExternalFilesDir(String type) { return filesDir; }
    }

    private static Context allocatePrefsContext(SharedPreferences sp, File filesDir, File cacheDir) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        java.lang.reflect.Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        PrefsContext ctx = (PrefsContext) alloc.invoke(unsafe, PrefsContext.class);
        ctx.sp = sp;
        ctx.filesDir = filesDir;
        ctx.cacheDir = cacheDir;
        return ctx;
    }

    public static void main(String[] args) throws Exception {
        testDpiPoolsHeadroomAndTlsPrefix();
        testSpeculativeCancelFlag();
        testHealthCallbackOffThreadCooldownAllIdleAndControlRx();
        testWsBridgePrewarmOrderingIdleRefreshAndCancel();
        testMasqueBulkEpochFallbackAndBackoff();
        testDynamicMixedInboundPortFallback();
        testNotificationFilterAndConfigDefaults();
        testAsyncLocalReadStoreAndSandboxInit();
        System.out.println("ColgramCg46HardeningTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void testDpiPoolsHeadroomAndTlsPrefix() {
        checkEq(24, ColgramDpiBypass.maxWorkerPoolThreadsForTest(), "workerPool=24");
        checkEq(24, ColgramDpiBypass.overflowWorkerPoolCapacityForTest(), "overflowWorkerPool=24");
        checkEq(384, ColgramDpiBypass.maxSystemWideWorkerThreadsForTest(), "sysWideWorkerPool=384");
        checkEq(32, ColgramDpiBypass.maxHandshakePoolThreadsForTest(), "CG50: handshakePool=32 (8 reserved Main-DC)");
        checkEq(32, ColgramDpiBypass.handshakeSlotsCapForTest(), "CG50: HANDSHAKE_SLOTS==32");
        checkEq(96, ColgramDpiBypass.maxDialRaceThreadsForTest(), "dialRacePool=96");
        checkEq(8, ColgramDpiBypass.maxL3ProbeThreadsForTest(), "l3ProbePool=8");
        checkEq(48, ColgramDpiBypass.SYSTEM_WIDE_NON_TG_HANDSHAKE_CAP, "non-TG hs cap reserves 16 TG slots out of 64");
        checkEq(32, ColgramDpiBypass.SYSTEM_WIDE_TELEGRAM_RESERVED_CLIENTS, "CallListener reserves 32 TG client slots");
        checkEq(40, ColgramDpiBypass.AMBIGUOUS_HOST_PEEK_TIMEOUT_MS, "fast initial peek stays 40ms");
        checkEq(150, ColgramDpiBypass.AMBIGUOUS_HOST_FIRST_BYTE_TIMEOUT_MS, "first-byte cellular peek cap=150ms");

        check(ColgramDpiBypass.looksLikeTlsPrefixOrClientHello(new byte[]{0x16}), "single 0x16 byte detected as TLS");
        check(ColgramDpiBypass.looksLikeTlsPrefixOrClientHello(new byte[]{0x16, 0x03, 0x01}), "partial TLS prefix detected");
        check(!ColgramDpiBypass.looksLikeTlsPrefixOrClientHello(new byte[]{0x16, 0x04, 0x01}), "non-0x03 second byte not TLS");
        check(!ColgramDpiBypass.looksLikeTlsPrefixOrClientHello(new byte[0]), "empty peek not TLS");
    }

    private static void testSpeculativeCancelFlag() throws Exception {
        CompletableFuture<ColgramTelegramWsBridge.WsSession> fut = new CompletableFuture<>();
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        ColgramDpiBypass.registerSpeculativeCancelFlag(fut, cancelFlag);
        java.lang.reflect.Method discard = ColgramDpiBypass.class.getDeclaredMethod(
                "discardSpeculativeWsFuture", CompletableFuture.class);
        discard.setAccessible(true);
        discard.invoke(null, fut);
        check(cancelFlag.get(), "discardSpeculativeWsFuture must flip cancelFlag=true");
        check(fut.isCancelled(), "discardSpeculativeWsFuture must cancel future");
    }

    private static void testHealthCallbackOffThreadCooldownAllIdleAndControlRx() throws Exception {
        ColgramDpiBypass.resetMainDcHealthCallbackStateForTest();
        Thread caller = Thread.currentThread();
        AtomicInteger cbCount = new AtomicInteger(0);
        AtomicReference<Thread> cbThread = new AtomicReference<>();
        CountDownLatch firstCb = new CountDownLatch(1);
        ColgramDpiBypass.setMainDcHealthCallback(() -> {
            cbThread.set(Thread.currentThread());
            cbCount.incrementAndGet();
            firstCb.countDown();
        });

        ColgramTelegramWsBridge.WsSession ws1 = new ColgramTelegramWsBridge.WsSession(
                2, 2, "149.154.167.220", "kws2.web.telegram.org",
                null, null, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
        ColgramTelegramWsBridge.WsSession ws2 = new ColgramTelegramWsBridge.WsSession(
                4, 4, "149.154.167.220", "kws4.web.telegram.org",
                null, null, new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
        StubSocket cli1 = new StubSocket();
        StubSocket cli2 = new StubSocket();
        ColgramDpiBypass.ActiveSession s1 = ColgramDpiBypass.registerActiveSession(cli1, ws1, true, true, false);
        ColgramDpiBypass.ActiveSession s2 = ColgramDpiBypass.registerActiveSession(cli2, ws2, true, true, false);
        try {
            long base = Math.max(Math.max(s1.createdAtMs, ws1.createdAtMs), Math.max(s2.createdAtMs, ws2.createdAtMs));
            s1.lastTxAtMs = base; s1.lastRxAtMs = base; ws1.lastTxAtMs = base; ws1.lastRxAtMs = base;
            // s2 received activity 1s before base + 42_000 -> NOT all idle!
            s2.lastTxAtMs = base + 41_000L; s2.lastRxAtMs = base + 41_000L;
            ws2.lastTxAtMs = base + 41_000L; ws2.lastRxAtMs = base + 41_000L;

            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 42_000L, true),
                    "1 idle + 1 fresh Main-DC session must NOT trigger idle keepalive");

            // Now both idle >= 42s -> fires off-thread!
            check(ColgramDpiBypass.checkIdleMainDcKeepaliveAt(base + 83_000L, true),
                    "ALL Main-DC sessions idle >= 42s MUST fire keepalive");
            check(firstCb.await(2, TimeUnit.SECONDS), "callback must run asynchronously");
            check(cbThread.get() != null && cbThread.get() != caller,
                    "mainDcHealthCallback must dispatch off the calling/relay thread");

            // Control RX must NOT mask missing app RX in hasRecentMainDcOrPushRxWithin / AppRx
            ColgramDpiBypass.recordMainDcRxForTest(0L);
            ColgramDpiBypass.recordMainDcOrPushRxForTest(0L);
            long ctrlNow = Math.max(base + 90_000L, System.nanoTime() / 1_000_000L);
            s1.onUpstreamControlRx(ColgramDpiBypass.safeElapsedRealtime());
            check(ColgramDpiBypass.hasRecentMainDcControlRxWithin(5_000L),
                    "onUpstreamControlRx must update control RX tracker");
            check(!ColgramDpiBypass.hasRecentMainDcOrPushRxWithin(5_000L),
                    "WS PING/PONG control RX must NOT bump hasRecentMainDcOrPushRxWithin");
            check(!ColgramDpiBypass.hasRecentMainDcAppRxWithin(5_000L),
                    "WS PING/PONG control RX must NOT bump hasRecentMainDcAppRxWithin");

            // Immediate callback enforces 2.5s cooldown against flap/RST storms
            check(ColgramDpiBypass.notifyMainDcHealthCallback(true, ctrlNow),
                    "first immediate callback allowed");
            check(!ColgramDpiBypass.notifyMainDcHealthCallback(true, ctrlNow + 1_000L),
                    "immediate callback inside 2.5s cooldown must be coalesced");
            check(ColgramDpiBypass.notifyMainDcHealthCallback(true, ctrlNow + 2_500L),
                    "immediate callback after 2.5s cooldown allowed");
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (cbCount.get() < 3 && System.nanoTime() < waitDeadline) {
                Thread.sleep(5L);
            }
            checkEq(3, cbCount.get(), "exactly 3 callbacks delivered before closed-WsSession prune check");

            // Closed WsSession is pruned/ignored instead of spamming immediate callback every tick
            ws1.close();
            ws2.close();
            int beforePrune = cbCount.get();
            check(!ColgramDpiBypass.checkIdleMainDcKeepaliveAt(ctrlNow + 200_000L, true),
                    "closed WsSessions must be pruned without triggering callback");
            Thread.sleep(50L);
            checkEq(beforePrune, cbCount.get(), "no callback emitted for closed WsSessions");
        } finally {
            ColgramDpiBypass.unregisterActiveSession(s1);
            ColgramDpiBypass.unregisterActiveSession(s2);
            cli1.close();
            cli2.close();
            ws1.close();
            ws2.close();
            ColgramDpiBypass.setMainDcHealthCallback(null);
            ColgramDpiBypass.resetMainDcHealthCallbackStateForTest();
        }
    }

    private static void testWsBridgePrewarmOrderingIdleRefreshAndCancel() {
        check(Arrays.equals(new int[]{2, -2}, ColgramTelegramWsBridge.coldPrewarmTargetOrder(2)),
                "cold prewarm order starts with DC2 Main + Media (-2)");
        check(Arrays.equals(new int[]{4, 1, 3, 5, -4}, ColgramTelegramWsBridge.secondaryPrewarmOrder(true)),
                "cellular secondary stagger covers 4,1,3,5,-4");
        check(Arrays.equals(new int[]{4, 1, 3, 5, -4, -5, -1, -3}, ColgramTelegramWsBridge.secondaryPrewarmOrder(false)),
                "wifi secondary stagger covers 4,1,3,5,-4,-5,-1,-3");
        checkEq(7, ColgramTelegramWsBridge.CELLULAR_HOT_POOL_MAX_TOTAL, "cellular hot pool cap <= 7");
        checkEq(45_000L, ColgramTelegramWsBridge.HOT_POOL_IDLE_REFRESH_MS, "CG64: idle refresh = 45s (< 54s TTL)");
        checkEq(24_000L, ColgramTelegramWsBridge.HOT_POOL_CELLULAR_REFRESH_MS, "CG50: cellular idle refresh = 24s");
        check(ColgramTelegramWsBridge.HOT_POOL_IDLE_TTL_MS < 57_000L, "idle TTL < 57s /apiws cutoff");
        check(ColgramTelegramWsBridge.HOT_POOL_IDLE_TTL_MS >= ColgramTelegramWsBridge.HOT_POOL_IDLE_REFRESH_MS + 6_000L,
                "CG64: idle TTL leaves >= 6s slack past idle refresh");

        AtomicBoolean cancelled = new AtomicBoolean(true);
        check(ColgramTelegramWsBridge.dialSignedDc(2, null, null, true, cancelled) == null,
                "pre-cancelled dialSignedDc returns null immediately");
    }

    private static void testMasqueBulkEpochFallbackAndBackoff() throws Exception {
        // Exponential backoff: 30s -> 60s -> 120s -> 240s -> 300s (5m cap)
        checkEq(30_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeBulkEnrolBackoffMs(1), "backoff #1 = 30s");
        checkEq(60_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeBulkEnrolBackoffMs(2), "backoff #2 = 60s");
        checkEq(120_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeBulkEnrolBackoffMs(3), "backoff #3 = 120s");
        checkEq(240_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeBulkEnrolBackoffMs(4), "backoff #4 = 240s");
        checkEq(300_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeBulkEnrolBackoffMs(5), "backoff #5 capped 5m");
        checkEq(300_000L, ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.computeBulkEnrolBackoffMs(9), "backoff #9 capped 5m");

        byte[] primaryIp = new byte[]{(byte) 172, 16, 0, 2};
        byte[] bulkIp = new byte[]{(byte) 172, 16, 0, 3};
        ColgramWarpMasqueTunnel.MasqueIdentity primaryId =
                new ColgramWarpMasqueTunnel.MasqueIdentity(null, new byte[]{1}, new byte[]{2}, primaryIp);
        ColgramWarpMasqueTunnel.MasqueIdentity bulkId =
                new ColgramWarpMasqueTunnel.MasqueIdentity(null, new byte[]{3}, new byte[]{4}, bulkIp);
        ColgramWarpMasqueTunnel.LocalMasqueH2Bridge bridge =
                new ColgramWarpMasqueTunnel.LocalMasqueH2Bridge(primaryId, bulkId, null);
        try {
            bridge.recordBulkEnrolFailureAt(1_000L);
            check(bridge.isBulkEnrolBackoffActiveAt(30_999L), "backoff active inside 30s window");
            check(!bridge.isBulkEnrolBackoffActiveAt(31_000L), "backoff expires at 30s");
            bridge.resetBulkEnrolBackoff();
            check(!bridge.isBulkEnrolBackoffActiveAt(1_000L), "reset clears backoff");

            // Diverge interactive carrierEpoch vs bulkCarrierEpoch!
            Field intEpochF = ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.class.getDeclaredField("carrierEpoch");
            intEpochF.setAccessible(true);
            ((AtomicLong) intEpochF.get(bridge)).set(7L);

            OutputStream sinkInt = new ByteArrayOutputStream();
            OutputStream sinkBulk = new ByteArrayOutputStream();
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier cInt =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]), sinkInt, null, false);
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier cBulk =
                    ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier.createForTest(
                            bridge, null, new ByteArrayInputStream(new byte[0]), sinkBulk, null, false);
            bridge.setCarrierForTest(cInt);

            // 1) Even with carrierEpoch=7 != bulkCarrierEpoch=0, bulk dial MUST succeed!
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest((b, id, ip, port, timeoutMs) -> {
                if (id == bulkId) return cBulk;
                throw new IOException("unexpected interactive dial");
            });
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier pickedBulk =
                    bridge.selectCarrierForDestination(false, 1_500L);
            check(pickedBulk == cBulk, "bulkCarrier must succeed despite diverged interactive carrierEpoch");

            // 2) If bulk carrier dial fails, selectCarrierForDestination(false, ...) must fall back to interactiveCarrier!
            bridge.recycleBulkCarrier("force-fail");
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest((b, id, ip, port, timeoutMs) -> {
                throw new IOException("bulk edge down");
            });
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.H2Carrier fallback =
                    bridge.selectCarrierForDestination(false, 1_500L);
            check(fallback == cInt, "bulk dial failure must fall back to interactiveCarrier");
        } finally {
            ColgramWarpMasqueTunnel.LocalMasqueH2Bridge.setEdgeOpenerForTest(null);
            bridge.close();
        }
    }

    private static void testDynamicMixedInboundPortFallback() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(false);
            occupied.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            int busyPort = occupied.getLocalPort();
            int resolved = ColgramProfileBuilder.resolveAvailableLocalPort(busyPort);
            check(resolved > 0 && resolved != busyPort,
                    "occupied localhost port must dynamically fall back, busy=" + busyPort + " resolved=" + resolved);
        }
        int mixedPort = ColgramProfileBuilder.resolveLocalMixedInboundPort();
        check(mixedPort > 0, "resolveLocalMixedInboundPort must return positive port");
    }

    private static void testNotificationFilterAndConfigDefaults() {
        ColgramConfig.resetForTest();
        check(!ColgramConfig.isExcludeStockTelegramFromVpn(), "excludeStockTelegramFromVpn defaults false");
        check(!ColgramConfig.isFilterOtherTelegramAppsEnabled(), "filterOtherTelegramAppsEnabled defaults false");
        ColgramConfig.setExcludeStockTelegramFromVpn(true);
        ColgramConfig.setFilterOtherTelegramAppsEnabled(true);
        check(ColgramConfig.isExcludeStockTelegramFromVpn(), "excludeStockTelegramFromVpn toggles true");
        check(ColgramConfig.isFilterOtherTelegramAppsEnabled(), "filterOtherTelegramAppsEnabled toggles true");
        ColgramConfig.resetForTest();
        check(!ColgramConfig.isExcludeStockTelegramFromVpn(), "reset clears excludeStockTelegramFromVpn");
        check(!ColgramConfig.isFilterOtherTelegramAppsEnabled(), "reset clears filterOtherTelegramAppsEnabled");

        check(ColgramNotificationFilter.supportsPackage("org.colgram.messenger"), "own pkg supported");
        check(ColgramNotificationFilter.supportsPackage("org.colgram.messenger.web"), "own .web supported");
        check(!ColgramNotificationFilter.supportsPackage("org.telegram.messenger"),
                "stock TG excluded by default");
        check(ColgramNotificationFilter.supportsPackage("org.telegram.messenger", true),
                "stock TG included when opt-in true");
        String[] adBundle = new String[]{"#реклама Купить @shopbot 100$"};
        check(!ColgramNotificationFilter.shouldDismiss("org.telegram.messenger", true, false, false, true, adBundle),
                "default shouldDismiss must NEVER cancel stock TG notifications");
        check(ColgramNotificationFilter.shouldDismiss("org.telegram.messenger", true, false, false, true, adBundle, true),
                "opt-in shouldDismiss cancels stock TG ad bundles");
    }

    private static void testAsyncLocalReadStoreAndSandboxInit() throws Exception {
        ColgramLocalReadStore.resetForTests();
        Map<String, Object> seed = new HashMap<>();
        seed.put("wm_0_777", 500);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BlockingPrefs bp = new BlockingPrefs(seed, entered, release);
        File tmpDir = Files.createTempDirectory("colgram-cg46-hardening").toFile();
        File cacheDir = new File(tmpDir, "cache");
        cacheDir.mkdirs();
        try {
            Context ctx = allocatePrefsContext(bp, tmpDir, cacheDir);
            long t0 = System.nanoTime();
            ColgramLocalReadStore.init(ctx);
            long initElapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            check(initElapsedMs < 500L, "ColgramLocalReadStore.init must return immediately without blocking on getAll()");
            check(entered.await(2, TimeUnit.SECONDS), "background warm thread entered getAll()");
            check("colgram-localread-init".equals(bp.getAllThreadName.get()),
                    "getAll() must execute on colgram-localread-init daemon thread, got " + bp.getAllThreadName.get());
            // Concurrent higher write before disk warm completes must NOT be overwritten by older disk value 500
            ColgramLocalReadStore.recordLocalRead(null, 0, 777L, 650);
            release.countDown();
            check(ColgramLocalReadStore.awaitInitForTest(2_000L), "async warm completes");
            checkEq(650, ColgramLocalReadStore.getLocalReadMax(0, 777L),
                    "monotonic merge keeps newer in-memory watermark 650 over older disk 500");

            // ColgramStorageSandbox.init returns immediately with deterministic root before bg probe finishes
            ColgramStorageSandbox.init(ctx);
            check(ColgramStorageSandbox.getSandboxRootDir(ctx) != null, "sandbox root immediately available");
        } finally {
            ColgramLocalReadStore.resetForTests();
            release.countDown();
            deleteRec(tmpDir);
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRec(c);
        }
        f.delete();
    }
}
