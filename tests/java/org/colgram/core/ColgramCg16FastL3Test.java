package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * CG16 regression suite covering cold-start L3 bypass acceleration & strict relay verification:
 * - {@link ColgramDpiBypass#notifyL3RelayReady()} / {@link ColgramDpiBypass#awaitL3RelayReady(long)}
 * - {@link ColgramProxyManager#probeRelayProtocol} rejecting greeting-only honeypots and verifying CONNECT
 * - {@link ColgramProxyManager#rememberProvenL3Relay} + unprobed cold-boot {@code loadRemembered()} reset
 * - Progressive 0-relay refresh cooldown scaling ({@code 3s -> 8s -> 20s -> 60s})
 * - {@link ColgramSocks5Codec#requestDomainConnectAfterAuth}
 */
public final class ColgramCg16FastL3Test {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    private static SharedPreferences createSimplePrefs(final Map<String, Object> backing) {
        final Class<?> spClass = SharedPreferences.class;
        final Class<?> edClass = SharedPreferences.Editor.class;
        return (SharedPreferences) Proxy.newProxyInstance(
                spClass.getClassLoader(),
                new Class<?>[]{spClass},
                (proxy, method, args) -> {
                    String name = method.getName();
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

    private static final class MockPrefsContext extends android.content.ContextWrapper {
        Map<String, SharedPreferences> stores;

        MockPrefsContext() {
            super(null);
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public SharedPreferences getSharedPreferences(String name, int mode) {
            String prefName = String.valueOf(name);
            synchronized (stores) {
                SharedPreferences sp = stores.get(prefName);
                if (sp == null) {
                    sp = createSimplePrefs(new HashMap<>());
                    stores.put(prefName, sp);
                }
                return sp;
            }
        }
    }

    private static Context createPrefsContext(final Map<String, SharedPreferences> stores) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        Method alloc = unsafeClass.getMethod("allocateInstance", Class.class);
        MockPrefsContext ctx = (MockPrefsContext) alloc.invoke(unsafe, MockPrefsContext.class);
        ctx.stores = stores;
        return ctx;
    }

    public static void main(String[] args) throws Exception {
        testL3RelayReadySignalAndWait();
        testSocks5DomainConnectAfterAuth();
        testProbeRelayProtocolRejectsGreetingOnlyHoneypotAndAcceptsRealConnect();
        testRememberProvenL3RelayAndUnprobedBootReset();
        testProgressiveZeroRelayCooldownScaling();
        System.out.println("ColgramCg16FastL3Test PASSED (" + checks + " checks)");
    }

    private static void testL3RelayReadySignalAndWait() throws Exception {
        long t0 = System.nanoTime();
        boolean timedOut = ColgramDpiBypass.awaitL3RelayReady(35L);
        long elapsedTimeoutMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(!timedOut, "awaitL3RelayReady must return false when not notified within window");
        check(elapsedTimeoutMs >= 20L, "awaitL3RelayReady must wait briefly instead of busy-returning");

        final CountDownLatch started = new CountDownLatch(1);
        Thread notifier = new Thread(() -> {
            try {
                started.await(1, TimeUnit.SECONDS);
                Thread.sleep(35L);
            } catch (InterruptedException ignored) {}
            ColgramDpiBypass.notifyL3RelayReady();
        }, "cg16-notify-test");
        notifier.setDaemon(true);
        notifier.start();

        long t1 = System.nanoTime();
        started.countDown();
        boolean woken = ColgramDpiBypass.awaitL3RelayReady(1_800L);
        long elapsedWakeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
        notifier.join(1_000L);
        check(woken, "awaitL3RelayReady must return true once notifyL3RelayReady fires");
        check(elapsedWakeMs < 800L, "notifyL3RelayReady must wake waiter promptly (elapsed=" + elapsedWakeMs + "ms)");
    }

    private static void testSocks5DomainConnectAfterAuth() throws Exception {
        ByteArrayOutputStream reqOk = new ByteArrayOutputStream();
        ByteArrayInputStream respOk = new ByteArrayInputStream(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 1, (byte) 0xBB});
        boolean ok = ColgramSocks5Codec.requestDomainConnectAfterAuth(reqOk, respOk, "kws2.web.telegram.org", 443);
        check(ok, "requestDomainConnectAfterAuth succeeds on 0x05 0x00 reply");
        byte[] wire = reqOk.toByteArray();
        String host = "kws2.web.telegram.org";
        check(wire.length == 7 + host.length(), "SOCKS5 ATYP=0x03 packet length matches domain");
        check(wire[0] == 5 && wire[1] == 1 && wire[3] == 3 && wire[4] == host.length(),
                "SOCKS5 ATYP=0x03 header fields are exact");
        check(host.equals(new String(wire, 5, host.length(), StandardCharsets.US_ASCII)),
                "SOCKS5 CONNECT domain matches kws2.web.telegram.org");

        ByteArrayOutputStream reqFail = new ByteArrayOutputStream();
        ByteArrayInputStream respFail = new ByteArrayInputStream(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
        check(!ColgramSocks5Codec.requestDomainConnectAfterAuth(reqFail, respFail, "kws2.web.telegram.org", 443),
                "requestDomainConnectAfterAuth rejects REP=0x04 host unreachable");
    }

    private static void testProbeRelayProtocolRejectsGreetingOnlyHoneypotAndAcceptsRealConnect() throws Exception {
        ColgramProxyManager.clearPoolsForTest();
        // 1. Greeting-only honeypot: responds 05 00 to greeting, then rejects CONNECT with REP=0x05
        try (ServerSocket honeypot = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread hpThread = new Thread(() -> {
                try (Socket s = honeypot.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    byte[] g = in.readNBytes(3);
                    if (g.length == 3 && g[0] == 5) {
                        out.write(new byte[]{5, 0});
                        out.flush();
                        byte[] hdr = in.readNBytes(5);
                        if (hdr.length == 5 && hdr[3] == 3) {
                            int domLen = hdr[4] & 0xFF;
                            in.readNBytes(domLen + 2);
                        }
                        out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
                        out.flush();
                    }
                } catch (Throwable ignored) {}
            }, "cg16-honeypot");
            hpThread.setDaemon(true);
            hpThread.start();
            ColgramProxyChain.Relay hpRelay = new ColgramProxyChain.Relay("127.0.0.1", honeypot.getLocalPort(), true);
            int hpRtt = ColgramProxyManager.probeRelayProtocol(hpRelay, 1_500);
            hpThread.join(1_000L);
            check(hpRtt < 0, "probeRelayProtocol must reject greeting-only SOCKS5 honeypot, got rtt=" + hpRtt);
        }

        // 2. Real SOCKS5 relay accepting CONNECT kws2.web.telegram.org:443
        final String[] capturedTarget = new String[1];
        try (ServerSocket realSocks = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread realThread = new Thread(() -> {
                try (Socket s = realSocks.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    byte[] g = in.readNBytes(3);
                    if (g.length == 3 && g[0] == 5 && g[1] == 1 && g[2] == 0) {
                        out.write(new byte[]{5, 0});
                        out.flush();
                        byte[] hdr = in.readNBytes(5);
                        if (hdr.length == 5 && hdr[0] == 5 && hdr[1] == 1 && hdr[3] == 3) {
                            int domLen = hdr[4] & 0xFF;
                            byte[] rest = in.readNBytes(domLen + 2);
                            if (rest.length == domLen + 2) {
                                int p = ((rest[domLen] & 0xFF) << 8) | (rest[domLen + 1] & 0xFF);
                                capturedTarget[0] = new String(rest, 0, domLen, StandardCharsets.US_ASCII) + ":" + p;
                                out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 1, (byte) 0xBB});
                                out.flush();
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }, "cg16-real-socks");
            realThread.setDaemon(true);
            realThread.start();
            ColgramProxyChain.Relay realRelay = new ColgramProxyChain.Relay("127.0.0.1", realSocks.getLocalPort(), true);
            int realRtt = ColgramProxyManager.probeRelayProtocol(realRelay, 1_500);
            realThread.join(1_000L);
            check(realRtt > 0, "probeRelayProtocol must accept working SOCKS5 CONNECT relay, got rtt=" + realRtt);
            check("kws2.web.telegram.org:443".equals(capturedTarget[0]),
                    "probeRelayProtocol must tunnel CONNECT kws2.web.telegram.org:443, got " + capturedTarget[0]);
        }
    }

    private static void testRememberProvenL3RelayAndUnprobedBootReset() throws Exception {
        Map<String, SharedPreferences> stores = new HashMap<>();
        Context mockCtx = createPrefsContext(stores);
        Field appCtxField = ColgramProxyManager.class.getDeclaredField("appContext");
        appCtxField.setAccessible(true);
        Context prevCtx = (Context) appCtxField.get(null);
        Field relayPoolField = ColgramProxyManager.class.getDeclaredField("relayPool");
        relayPoolField.setAccessible(true);
        Method loadRememberedMethod = ColgramProxyManager.class.getDeclaredMethod("loadRemembered");
        loadRememberedMethod.setAccessible(true);

        try {
            ColgramProxyManager.clearPoolsForTest();
            appCtxField.set(null, mockCtx);

            ColgramProxyChain.Relay proven = new ColgramProxyChain.Relay("198.51.100.42", 1080, true);
            proven.rttMs = 142;
            ColgramProxyManager.rememberProvenL3Relay(proven);

            SharedPreferences prefs = mockCtx.getSharedPreferences("colgram_proxies", Context.MODE_PRIVATE);
            String blob = prefs.getString("remembered_relays", "");
            check(blob.startsWith("S|198.51.100.42|1080|142|1|1"),
                    "rememberProvenL3Relay persists proven relay at head of remembered_relays, got: " + blob);

            // Simulate cold boot: pools empty, restore via loadRemembered()
            ColgramProxyManager.clearPoolsForTest();
            loadRememberedMethod.invoke(null);

            List<ColgramProxyChain.Relay> reachable = ColgramProxyManager.getReachableRelays();
            check(reachable.isEmpty(),
                    "loadRemembered must NOT mark unprobed cached relays as immediately reachable at boot, size="
                            + reachable.size());

            @SuppressWarnings("unchecked")
            List<ColgramProxyChain.Relay> pool = (List<ColgramProxyChain.Relay>) relayPoolField.get(null);
            boolean queuedUnprobed;
            synchronized (pool) {
                queuedUnprobed = pool.size() == 1
                        && "198.51.100.42".equals(pool.get(0).host)
                        && pool.get(0).rttMs == -1
                        && !pool.get(0).dead;
            }
            check(queuedUnprobed, "loadRemembered must queue persisted relay with rttMs=-1 for fastProbeCachedRelaysForL3");
        } finally {
            appCtxField.set(null, prevCtx);
            ColgramProxyManager.clearPoolsForTest();
        }
    }

    private static void testProgressiveZeroRelayCooldownScaling() throws Exception {
        Field streakField = ColgramProxyManager.class.getDeclaredField("l3ZeroRelayStreak");
        streakField.setAccessible(true);
        int prev = streakField.getInt(null);
        try {
            streakField.setInt(null, 0);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 15_000L, "streak=0 cooldown must be 15000ms");
            streakField.setInt(null, 1);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 60_000L, "streak=1 cooldown must be 60000ms");
            streakField.setInt(null, 2);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 180_000L, "streak=2 cooldown must be 180000ms");
            streakField.setInt(null, 3);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 600_000L, "streak>=3 cooldown must cap at 600000ms");
        } finally {
            streakField.setInt(null, prev);
        }
    }
}
