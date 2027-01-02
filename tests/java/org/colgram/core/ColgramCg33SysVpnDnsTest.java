package org.colgram.core;

import android.net.VpnService;

import org.json.JSONArray;
import org.json.JSONObject;

import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM regression & stability suite for CG33 System-Wide VPN, DNS & WARP MASQUE fixes:
 *  1. Network callback wipe storm elimination (LOST_DEBOUNCE_MS = 2_500L, metered-only ignore,
 *     active Wi-Fi preference over standby Cellular, metered Wi-Fi classification sync, persisted
 *     ColgramConfig System-DPI state).
 *  2. DNS pool & concurrency hardening (POOL_IDLE_TTL_MS = 15_000L, <=450ms tryPooledQuery fallback
 *     preserving fastDeadline without markCut, DOH_RACE_POOL=160 at DEFAULT priority, soft-protect
 *     fallback with explicit protector!=null, LocalDnsProxy 128 workers + SERVFAIL on rejection +
 *     COALESCE_WAIT_MS + 5-min negative UDP/53 domestic cooldown).
 *  3. Active-physical-network IPv6 override, spurious RA reload guard, and 198.18.0.1/30 zero-overlap.
 *  4. Soft-protect fallback in ColgramCallUdpRelay when self-excluded.
 *  5. Subscription VPN hardening (mtu=1280, gvisor, conditional IPv6, RU-safe DoH fallback),
 *     ColgramLocalBaseUplink >=256 cap without systemWide impersonation, and ColgramMasqueVpnService
 *     buffer reuse + exclusion + underlying/metered + clean reconnect contracts.
 */
public final class ColgramCg33SysVpnDnsTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg33SysVpnDnsTest failed [" + checks + "]: " + msg);
        }
    }

    private static class StubVpnService extends VpnService {
        volatile boolean allowProtect;

        @Override
        public boolean protect(Socket socket) {
            return allowProtect;
        }

        @Override
        public boolean protect(DatagramSocket socket) {
            return allowProtect;
        }
    }

    private static StubVpnService allocateStubVpn(boolean allowProtect) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        StubVpnService instance = (StubVpnService) unsafeClass
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubVpnService.class);
        instance.allowProtect = allowProtect;
        return instance;
    }

    private static final class BackingSslSocket extends SSLSocket {
        private final Socket raw;
        volatile int lastTimeout = -1;

        BackingSslSocket(Socket raw) {
            this.raw = raw;
        }

        @Override public void setSoTimeout(int timeout) throws java.net.SocketException {
            lastTimeout = timeout;
            raw.setSoTimeout(timeout);
        }
        @Override public boolean isClosed() { return raw.isClosed(); }
        @Override public synchronized void close() throws IOException { raw.close(); }
        @Override public String[] getSupportedCipherSuites() { return new String[0]; }
        @Override public String[] getEnabledCipherSuites() { return new String[0]; }
        @Override public void setEnabledCipherSuites(String[] suites) {}
        @Override public String[] getSupportedProtocols() { return new String[0]; }
        @Override public String[] getEnabledProtocols() { return new String[0]; }
        @Override public void setEnabledProtocols(String[] protocols) {}
        @Override public SSLSession getSession() { return null; }
        @Override public void addHandshakeCompletedListener(HandshakeCompletedListener l) {}
        @Override public void removeHandshakeCompletedListener(HandshakeCompletedListener l) {}
        @Override public void startHandshake() {}
        @Override public void setUseClientMode(boolean mode) {}
        @Override public boolean getUseClientMode() { return true; }
        @Override public void setNeedClientAuth(boolean need) {}
        @Override public boolean getNeedClientAuth() { return false; }
        @Override public void setWantClientAuth(boolean want) {}
        @Override public boolean getWantClientAuth() { return false; }
        @Override public void setEnableSessionCreation(boolean flag) {}
        @Override public boolean getEnableSessionCreation() { return true; }
    }

    private static byte[] buildAQuery(int txId, String host) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write((txId >>> 8) & 0xFF);
        out.write(txId & 0xFF);
        out.write(0x01); out.write(0x00); // RD=1
        out.write(0x00); out.write(0x01); // QDCOUNT=1
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        for (String label : host.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0x00);
        out.write(0x00); out.write(0x01); // TYPE A
        out.write(0x00); out.write(0x01); // CLASS IN
        return out.toByteArray();
    }

    private static byte[] buildAReply(byte[] query, byte a, byte b, byte c, byte d) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(query[0]);
        out.write(query[1]);
        out.write(0x81); out.write(0x80); // QR=1, RD=1, RA=1, NOERROR
        out.write(0x00); out.write(0x01); // QD=1
        out.write(0x00); out.write(0x01); // AN=1
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        // Copy question from byte 12..end
        out.write(query, 12, query.length - 12);
        // Pointer answer to name at offset 12 (0xC00C)
        out.write(0xC0); out.write(0x0C);
        out.write(0x00); out.write(0x01); // TYPE A
        out.write(0x00); out.write(0x01); // CLASS IN
        out.write(0x00); out.write(0x00); out.write(0x00); out.write(0x3C); // TTL 60
        out.write(0x00); out.write(0x04); // RDLEN 4
        out.write(a & 0xFF); out.write(b & 0xFF); out.write(c & 0xFF); out.write(d & 0xFF);
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        ColgramDohResolver.resetForTest();
        ColgramDpiBypass.setActiveSystemDpiVpn(null);
        try {
            testDohPoolAndFastFallbackWithoutMarkCut();
            testDohConcurrencyAndSoftProtectWithExplicitProtector();
            testDomesticUdpNegativeCooldown();
            testLocalDnsProxyServFailOnRejectionAndWorkers();
            testActivePhysicalIpv6AndSystemDpiCidrZeroOverlap();
            testCallUdpRelaySoftProtect();
            testSubscriptionProfileAndLocalBaseUplink();
            testMasqueBufferReuseAndServiceContracts();
            testPlatformInterfaceAndVpnServiceSourceContracts();
            System.out.println("ColgramCg33SysVpnDnsTest PASSED (" + checks + " checks)");
        } finally {
            ColgramDohResolver.resetForTest();
            ColgramDpiBypass.setActiveSystemDpiVpn(null);
        }
    }

    private static void testDohPoolAndFastFallbackWithoutMarkCut() throws Exception {
        check(ColgramDohResolver.poolIdleTtlMsForTest() == 90_000L,
                "CG64: POOL_IDLE_TTL_MS must be 90_000L, got " + ColgramDohResolver.poolIdleTtlMsForTest());

        ColgramDohResolver.resetForTest();
        ColgramDohResolver.Endpoint pinned = ColgramDohResolver.primaryEndpointForTest();
        byte[] query = buildAQuery(0x1357, "api.telegram.org");

        // Half-dead server accepts TCP sockets and reads query, then stalls without sending reply.
        try (ServerSocket stalledServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread sink = new Thread(() -> {
                for (int i = 0; i < 2; i++) {
                    try {
                        Socket accepted = stalledServer.accept();
                        accepted.setSoTimeout(3_000);
                        // Keep socket open and silent to simulate CGNAT half-open blackhole
                        try { Thread.sleep(2_500L); } catch (InterruptedException ignored) {}
                        accepted.close();
                    } catch (Throwable ignored) {}
                }
            }, "cg33-stalled-pool");
            sink.setDaemon(true);
            sink.start();

            long now = System.currentTimeMillis();
            Socket raw1 = new Socket("127.0.0.1", stalledServer.getLocalPort());
            BackingSslSocket ssl1 = new BackingSslSocket(raw1);
            Socket raw2 = new Socket("127.0.0.1", stalledServer.getLocalPort());
            BackingSslSocket ssl2 = new BackingSslSocket(raw2);

            ColgramDohResolver.injectPooledConnForTest(
                    pinned, true, raw1, ssl1,
                    new BufferedInputStream(raw1.getInputStream()), raw1.getOutputStream(), now);
            ColgramDohResolver.injectPooledConnForTest(
                    pinned, true, raw2, ssl2,
                    new BufferedInputStream(raw2.getInputStream()), raw2.getOutputStream(), now);
            ColgramDohResolver.setLastWorkingEndpointForTest(pinned);

            final AtomicInteger freshCalls = new AtomicInteger(0);
            final AtomicLong freshRemainingMs = new AtomicLong(-1L);
            ColgramDohResolver.singleAttemptHookForTest = (ep, req, prot, fdProt, deadlineAt) -> {
                freshCalls.incrementAndGet();
                freshRemainingMs.set(deadlineAt - System.currentTimeMillis());
                return buildAReply(req, (byte) 149, (byte) 154, (byte) 167, (byte) 51);
            };

            long t0 = System.currentTimeMillis();
            byte[] reply = ColgramDohResolver.queryRawWireProtected(
                    query, s -> true, fd -> true, null);
            long elapsed = System.currentTimeMillis() - t0;

            check(reply != null && reply.length > 12, "Stale pooled fallback must succeed via fresh attempt");
            check(ssl2.lastTimeout > 0 && ssl2.lastTimeout <= 450,
                    "tryPooledQuery (LIFO head ssl2) read timeout must be <= 450ms, was " + ssl2.lastTimeout);
            check(elapsed < 2_200L,
                    "Half-dead pooled fallback must finish promptly via <=450ms cap, took " + elapsed + "ms");
            check(freshCalls.get() == 1, "Fallback must invoke fresh attempt once, got " + freshCalls.get());
            check(freshRemainingMs.get() >= 1_000L,
                    "fastDeadline must NOT be consumed by failed pooled socket; remaining=" + freshRemainingMs.get());
            check(!ColgramDohResolver.isCutForTest(pinned.key()),
                    "Successful fallback after half-dead pooled socket must NOT markCut(" + pinned.key() + ")");
            check(ColgramDohResolver.lastWorkingEndpointForTest() == pinned,
                    "lastWorkingEndpoint must stay pinned on stale-pool fallback");
            check(ColgramDohResolver.tlsPoolTotalSizeForTest() == 0,
                    "Failed poolKey must drain remaining stale pooled sockets (raw2 closed=" + raw2.isClosed() + ")");
        } finally {
            ColgramDohResolver.singleAttemptHookForTest = null;
        }
    }

    private static void testDohConcurrencyAndSoftProtectWithExplicitProtector() throws Exception {
        check(ColgramDohResolver.dohRacePoolMaxThreadsForTest() == 160,
                "DOH_RACE_POOL max must be 160, got " + ColgramDohResolver.dohRacePoolMaxThreadsForTest());

        String dohSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramDohResolver.java"),
                StandardCharsets.UTF_8);
        int poolIdx = dohSrc.indexOf("DOH_RACE_POOL =");
        check(poolIdx > 0, "DOH_RACE_POOL definition found");
        String poolBlock = dohSrc.substring(poolIdx, Math.min(dohSrc.length(), poolIdx + 650));
        check(poolBlock.contains("0, 160,") && poolBlock.contains("THREAD_PRIORITY_DEFAULT"),
                "DOH_RACE_POOL runs 160 max threads at THREAD_PRIORITY_DEFAULT");

        // Soft-protect fallback even when caller supplies explicit protector != null and protect() returns false,
        // as long as Colgram is self-excluded via activeSystemDpiVpn().
        StubVpnService stubVpn = allocateStubVpn(false);
        ColgramDohResolver.SocketProtector failingProtector = s -> false;

        try (ServerSocket tcpSink = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread acceptLoop = new Thread(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket s = tcpSink.accept()) {
                        Thread.sleep(50L);
                    } catch (Throwable ignored) {}
                }
            });
            acceptLoop.setDaemon(true);
            acceptLoop.start();

            // First: WITHOUT activeSystemDpiVpn, explicit failing protector MUST fail closed.
            ColgramDpiBypass.setActiveSystemDpiVpn(null);
            SSLSocketFactory strictFactory = ColgramDohResolver.createSniFragmentingFactory(
                    "127.0.0.1", "localhost", failingProtector);
            boolean strictThrew = false;
            try (Socket s = strictFactory.createSocket("127.0.0.1", tcpSink.getLocalPort())) {
                // expect IOException from openRaw before handshake
            } catch (IOException expected) {
                if (expected.getMessage() != null && expected.getMessage().contains("protection failed")) {
                    strictThrew = true;
                }
            }
            check(strictThrew, "Explicit failing protector MUST fail closed when not self-excluded");

            // Second: WITH activeSystemDpiVpn set, explicit protector!=null returning false soft-falls-back
            // (openRaw succeeds cleanly instead of throwing "DoH socket protection failed").
            ColgramDpiBypass.setActiveSystemDpiVpn(stubVpn);
            SSLSocketFactory softFactory = ColgramDohResolver.createSniFragmentingFactory(
                    "127.0.0.1", "localhost", failingProtector);
            boolean failedAtProtect = false;
            try (Socket s = softFactory.createSocket("127.0.0.1", tcpSink.getLocalPort())) {
                // Connected raw socket; TLS handshake against plain sink fails after openRaw, NOT at protect!
            } catch (IOException ioe) {
                if (ioe.getMessage() != null && ioe.getMessage().contains("protection failed")) {
                    failedAtProtect = true;
                }
            }
            check(!failedAtProtect,
                    "Explicit protector!=null returning false must soft-fall-back when activeSystemDpiVpn!=null");
        } finally {
            ColgramDpiBypass.setActiveSystemDpiVpn(null);
        }
    }

    private static void testDomesticUdpNegativeCooldown() {
        ColgramDohResolver.resetForTest();
        boolean prevStrict = ColgramConfig.isStrictProxySecurityEnabled();
        boolean prevMaxAnon = ColgramConfig.isMaxAnonymityEnabled();
        try {
            byte[] ruQuery = buildAQuery(0x2468, "yandex.ru");
            final AtomicInteger probeAttempts = new AtomicInteger(0);
            ColgramDohResolver.domesticUdpProbeForTest = (dnsIp, wireQuery, protector, selfExcluded) -> {
                probeAttempts.incrementAndGet();
                throw new SocketTimeoutException("simulated carrier UDP/53 timeout to " + dnsIp);
            };

            // Strict encrypted DNS enabled -> domestic plaintext UDP/53 stays blocked
            ColgramConfig.setStrictProxySecurityEnabled(true);
            check(ColgramDohResolver.queryFastDomesticUdp(ruQuery, null) == null
                            && probeAttempts.get() == 0,
                    "Strict encrypted DNS must skip plaintext UDP/53 domestic probe");

            ColgramConfig.setMaxAnonymityEnabled(false);
            ColgramConfig.setStrictProxySecurityEnabled(false);
            byte[] first = ColgramDohResolver.queryFastDomesticUdp(ruQuery, null);
            check(first == null, "Timed-out domestic UDP probe returns null");
            check(probeAttempts.get() == 2,
                    "First attempt must probe both 77.88.8.8 & 77.88.8.1, got " + probeAttempts.get());
            long blockedUntil = ColgramDohResolver.domesticUdpBlockedUntilForTest();
            long now = System.currentTimeMillis();
            check(blockedUntil > now + 240_000L && blockedUntil <= now + 310_000L,
                    "Timeout must arm ~5-minute cooldown; delta=" + (blockedUntil - now));

            // Second lookup during cooldown skips UDP/53 completely
            byte[] second = ColgramDohResolver.queryFastDomesticUdp(ruQuery, null);
            check(second == null, "Cooldown lookup returns null immediately");
            check(probeAttempts.get() == 2,
                    "Cooldown must suppress further UDP/53 probes, got " + probeAttempts.get());

            // Network change clears the negative cooldown
            ColgramDohResolver.onNetworkChanged();
            ColgramDohResolver.queryFastDomesticUdp(ruQuery, null);
            check(probeAttempts.get() == 4,
                    "onNetworkChanged() must clear domestic UDP cooldown so new network probes again");
        } finally {
            ColgramConfig.setMaxAnonymityEnabled(prevMaxAnon);
            ColgramConfig.setStrictProxySecurityEnabled(prevStrict);
        }
    }

    private static void testLocalDnsProxyServFailOnRejectionAndWorkers() throws Exception {
        check(ColgramLocalDnsProxy.coalesceWaitMsForTest() >= 4_500L,
                "COALESCE_WAIT_MS must cover CG86 4500ms upstream timeout cleanly, got "
                        + ColgramLocalDnsProxy.coalesceWaitMsForTest());

        try (ColgramLocalDnsProxy defaultProxy = new ColgramLocalDnsProxy(false, q -> null)) {
            check(defaultProxy.maxWorkerPoolThreadsForTest() == 128,
                    "ColgramLocalDnsProxy workers pool max must be 128, got "
                            + defaultProxy.maxWorkerPoolThreadsForTest());
        }

        AbstractExecutorService alwaysReject = new AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) {
                throw new RejectedExecutionException("saturated");
            }
        };

        try (ColgramLocalDnsProxy rejectedProxy = new ColgramLocalDnsProxy(false, q -> null, alwaysReject);
             DatagramSocket client = new DatagramSocket()) {
            client.setSoTimeout(1_000);
            byte[] query = buildAQuery(0x4242, "example.com");
            client.send(new DatagramPacket(query, query.length,
                    InetAddress.getByName("127.0.0.1"), rejectedProxy.port()));
            byte[] buf = new byte[512];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            client.receive(resp);
            check(resp.getLength() >= 12, "Rejected worker submission must immediately reply (not drop)");
            check(buf[0] == query[0] && buf[1] == query[1], "SERVFAIL reply txid must match query");
            check((buf[2] & 0x80) != 0 && (buf[3] & 0x0F) == 2,
                    "Rejected worker reply must have QR=1 and RCODE=2 (SERVFAIL)");
        }
    }

    private static void testActivePhysicalIpv6AndSystemDpiCidrZeroOverlap() throws Exception {
        ColgramDohResolver.resetForTest();
        ColgramDohResolver.setActivePhysicalNetworkIpv6(Boolean.FALSE);
        check(!ColgramDohResolver.hasGlobalRoutableIpv6(),
                "setActivePhysicalNetworkIpv6(FALSE) must force IPv4-only regardless of standby interfaces");
        ColgramDohResolver.setActivePhysicalNetworkIpv6(Boolean.TRUE);
        check(ColgramDohResolver.hasGlobalRoutableIpv6(),
                "setActivePhysicalNetworkIpv6(TRUE) must report global IPv6 reachable");
        ColgramDohResolver.setActivePhysicalNetworkIpv6(null);
        check(ColgramDohResolver.activePhysicalNetworkIpv6ForTest() == null,
                "setActivePhysicalNetworkIpv6(null) must clear active-network override");

        // System-DPI TUN IPv4 switched to 198.18.0.1/30 -> zero overlap with 172.16.0.0/12 excludes!
        List<String> excludes = Arrays.asList(ColgramProfileBuilder.systemDpiRouteExcludeCidrs(false));
        List<String> disjoint = ColgramProfileBuilder.subtractIpv4Cidrs(
                excludes, Collections.singletonList("198.18.0.0/30"));
        check(disjoint.contains("172.16.0.0/12"),
                "198.18.0.1/30 TUN must leave 172.16.0.0/12 private exclude intact without fragmentation: " + disjoint);

        String pbSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"),
                StandardCharsets.UTF_8);
        int sysFn = pbSrc.indexOf("int localDnsPort, boolean enableIpv6, int masqueTelegramPort)");
        check(sysFn > 0, "forSystemDpiSocks 7-arg signature present");
        String sysBody = pbSrc.substring(sysFn, Math.min(pbSrc.length(), sysFn + 4500));
        check(sysBody.contains("\"198.18.0.1/30\"") && !sysBody.contains("\"172.19.0.1/30\""),
                "forSystemDpiSocks must use 198.18.0.1/30 instead of 172.19.0.1/30");

        try {
            String sysDpiJson = ColgramProfileBuilder.forSystemDpiSocks("127.0.0.1", 19876, "u", "p", 15353, false);
            JSONObject root = new JSONObject(sysDpiJson);
            JSONObject tun = root.getJSONArray("inbounds").getJSONObject(0);
            JSONArray addrs = tun.getJSONArray("address");
            check("198.18.0.1/30".equals(addrs.getString(0)),
                    "System-DPI TUN IPv4 must be 198.18.0.1/30, got " + addrs);
            check(!sysDpiJson.contains("172.19.0.1/30"),
                    "System-DPI profile must no longer contain 172.19.0.1/30");
        } catch (RuntimeException androidStub) {
            if (!"Stub!".equals(androidStub.getMessage())) throw androidStub;
        }
    }

    private static void testCallUdpRelaySoftProtect() throws Exception {
        StubVpnService activeVpn = allocateStubVpn(false);
        StubVpnService unrelatedVpn = allocateStubVpn(false);
        try {
            ColgramDpiBypass.setActiveSystemDpiVpn(activeVpn);
            try (DatagramSocket s = ColgramCallUdpRelay.openProtectedUpstreamSocket(activeVpn)) {
                check(!s.isClosed(), "Self-excluded VpnService allows soft-protect fallback on protect()=false");
            }

            boolean strictThrew = false;
            try (DatagramSocket s = ColgramCallUdpRelay.openProtectedUpstreamSocket(unrelatedVpn)) {
                // must fail closed
            } catch (IOException expected) {
                strictThrew = true;
            }
            check(strictThrew, "Unrelated/non-excluded VpnService MUST fail closed when protect() returns false");
        } finally {
            ColgramDpiBypass.setActiveSystemDpiVpn(null);
        }
    }

    private static void testSubscriptionProfileAndLocalBaseUplink() throws Exception {
        String pbSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"),
                StandardCharsets.UTF_8);
        int tunFn = pbSrc.indexOf("private static JSONObject tunInbound(boolean enableIpv6)");
        check(tunFn > 0, "tunInbound(boolean enableIpv6) method present");
        int dnsEnd = pbSrc.indexOf("private static JSONObject dns(", tunFn);
        String tunBody = pbSrc.substring(tunFn, dnsEnd > tunFn ? dnsEnd : Math.min(pbSrc.length(), tunFn + 4000));
        check(tunBody.contains(".put(\"stack\", \"gvisor\")")
                        && tunBody.contains(".put(\"mtu\", enableIpv6 ? 1280 : 1400)")
                        && !tunBody.contains(".put(\"mtu\", 9000)")
                        && tunBody.contains("if (enableIpv6)"),
                "Subscription tunInbound must set stack=gvisor, mtu=(enableIpv6 ? 1280 : 1400), and conditional IPv6");

        int dnsFn = pbSrc.indexOf("private static JSONObject dns(boolean enableIpv6)");
        check(dnsFn > 0, "dns(boolean enableIpv6) method present");
        int dnsMethodEnd = pbSrc.indexOf("private static JSONObject directOutbound()", dnsFn);
        String dnsBody = pbSrc.substring(dnsFn, dnsMethodEnd > dnsFn ? dnsMethodEnd : pbSrc.length());
        check(dnsBody.contains("1.1.1.1")
                        && dnsBody.contains("94.140.14.14")
                        && dnsBody.contains("dns.google")
                        && dnsBody.contains("common.dot.dns.yandex.net")
                        && dnsBody.contains("doh.dns.sb")
                        && dnsBody.contains("\"domain_resolver\"")
                        && dnsBody.contains("enableIpv6 ? \"prefer_ipv4\" : \"ipv4_only\""),
                "Subscription dns() must include 1.1.1.1 + RU-safe DoH fallbacks with domain_resolver and IPv6 strategy");

        // ColgramLocalBaseUplink >=256 cap without setting activeSystemDpiVpn
        StubVpnService subVpn = allocateStubVpn(true);
        try (ColgramLocalBaseUplink uplink = new ColgramLocalBaseUplink(subVpn)) {
            check(uplink.clientCapForTest() >= 256,
                    "ColgramLocalBaseUplink clientCap must be >=256 for TUN traffic, got "
                            + uplink.clientCapForTest());
            check(ColgramDpiBypass.activeSystemDpiVpn() == null,
                    "ColgramLocalBaseUplink must NOT set activeSystemDpiVpn");
        }

        // Full runtime JSON structure validation (skipped only where host android.jar stubs org.json)
        try {
            ColgramSubscription.Node node = ColgramSubscription.parse(
                    "vless://11111111-1111-1111-1111-111111111111@203.0.113.10:443?security=tls&type=tcp&sni=example.com#Node1")
                    .get(0);

            ColgramDohResolver.setActivePhysicalNetworkIpv6(Boolean.FALSE);
            JSONObject v4Only = new JSONObject(ColgramProfileBuilder.forSelectedNode(node));
            JSONObject v4Tun = v4Only.getJSONArray("inbounds").getJSONObject(0);
            check(v4Tun.getInt("mtu") == 1280, "Subscription TUN mtu must be 1280, got " + v4Tun.getInt("mtu"));
            check("gvisor".equals(v4Tun.getString("stack")),
                    "Subscription TUN stack must be gvisor, got " + v4Tun.optString("stack"));
            check(v4Tun.getJSONArray("address").length() == 1
                            && "172.19.0.1/30".equals(v4Tun.getJSONArray("address").getString(0)),
                    "IPv4-only physical network must omit IPv6 TUN address: " + v4Tun.getJSONArray("address"));
            check(v4Tun.getJSONArray("route_address").length() == 1
                            && "0.0.0.0/0".equals(v4Tun.getJSONArray("route_address").getString(0)),
                    "IPv4-only physical network must omit ::/0 route_address");
            check("ipv4_only".equals(v4Only.getJSONObject("dns").getString("strategy")),
                    "IPv4-only physical network must set dns.strategy=ipv4_only");

            ColgramDohResolver.setActivePhysicalNetworkIpv6(Boolean.TRUE);
            JSONObject dualStack = new JSONObject(ColgramProfileBuilder.forSelectedNode(node));
            JSONObject v6Tun = dualStack.getJSONArray("inbounds").getJSONObject(0);
            check(v6Tun.getJSONArray("address").toString().contains("fdfe:dcba:9876::1/126"),
                    "Dual-stack physical network must include IPv6 TUN address");
            check(v6Tun.getJSONArray("route_address").toString().contains("::/0"),
                    "Dual-stack physical network must include ::/0 route_address");
            check("prefer_ipv4".equals(dualStack.getJSONObject("dns").getString("strategy")),
                    "Dual-stack physical network must set dns.strategy=prefer_ipv4");

            JSONObject dns = dualStack.getJSONObject("dns");
            String dnsStr = dns.toString();
            check(dnsStr.contains("1.1.1.1")
                            && dnsStr.contains("dns.google")
                            && dnsStr.contains("common.dot.dns.yandex.net")
                            && dnsStr.contains("doh.dns.sb"),
                    "Subscription DNS must retain 1.1.1.1 and add RU-safe DoH fallbacks");
            check(!"dns-out".equals(dns.getString("final")),
                    "Subscription DNS final must prefer RU-safe DoH rather than TSPU-throttled 1.1.1.1");
            JSONArray servers = dns.getJSONArray("servers");
            java.util.Set<String> serverTags = new java.util.HashSet<>();
            for (int i = 0; i < servers.length(); i++) {
                serverTags.add(servers.getJSONObject(i).getString("tag"));
            }
            for (int i = 0; i < servers.length(); i++) {
                JSONObject srv = servers.getJSONObject(i);
                String host = srv.getString("server");
                if (!ColgramDohResolver.isIpLiteral(host)) {
                    String dr = srv.optString("domain_resolver", "");
                    check(serverTags.contains(dr),
                            "Domain DNS server " + host + " must specify valid domain_resolver, got " + dr);
                }
            }

            try (ColgramLocalBaseUplink uplink = new ColgramLocalBaseUplink(subVpn)) {
                String routed = uplink.route(dualStack.toString());
                check(routed.contains("\"colgram-local-base\""),
                        "ColgramLocalBaseUplink must detour subscription TCP outbounds cleanly");
            }
        } catch (RuntimeException androidStub) {
            if (!"Stub!".equals(androidStub.getMessage())) throw androidStub;
        } finally {
            ColgramDohResolver.setActivePhysicalNetworkIpv6(null);
        }
    }

    private static void testMasqueBufferReuseAndServiceContracts() throws Exception {
        byte[][] exactPool = new byte[1504][];
        byte[][] oversizeSlot = new byte[1][];
        byte[] src = new byte[3000];
        for (int i = 0; i < 100; i++) src[i] = (byte) (i + 1);

        byte[] p1 = ColgramMasqueVpnService.copyPacketToPooledBuffer(src, 100, exactPool, oversizeSlot);
        src[0] = 99;
        byte[] p2 = ColgramMasqueVpnService.copyPacketToPooledBuffer(src, 100, exactPool, oversizeSlot);
        check(p1.length == 100 && p2 == p1 && p2[0] == 99,
                "pump() pooled packet buffer must reuse exact-length byte[] without reallocating");

        byte[] large1 = ColgramMasqueVpnService.copyPacketToPooledBuffer(src, 2000, exactPool, oversizeSlot);
        byte[] large2 = ColgramMasqueVpnService.copyPacketToPooledBuffer(src, 2000, exactPool, oversizeSlot);
        check(large1.length == 2000 && large2 == large1,
                "Oversize pooled packet buffer must reuse matching-length array");

        String masqueSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        check(!masqueSrc.contains("builder.addDisallowedApplication(getPackageName())")
                        && !ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.colgram.messenger"),
                "CG40: ColgramMasqueVpnService must NOT self-exclude getPackageName() (native sockets use VpnService.protect)");
        check(masqueSrc.contains("setUnderlyingNetworks(") && masqueSrc.contains("setMetered("),
                "ColgramMasqueVpnService must set underlying networks and metered flag from active physical network");
        check(masqueSrc.contains("registerPhysicalNetworkMonitor()") && masqueSrc.contains("scheduleReconnect("),
                "ColgramMasqueVpnService must reconnect cleanly on physical network change / transient heartbeat miss");
        int pumpIdx = masqueSrc.indexOf("private void pump(");
        check(pumpIdx > 0 && !masqueSrc.substring(pumpIdx, pumpIdx + 700).contains("Arrays.copyOf"),
                "ColgramMasqueVpnService.pump() must not call Arrays.copyOf per packet");
    }

    private static void testPlatformInterfaceAndVpnServiceSourceContracts() throws Exception {
        String pif = Files.readString(
                Paths.get("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramPlatformInterface.java"),
                StandardCharsets.UTF_8);
        check(pif.contains("LOST_DEBOUNCE_MS = 2_500L;"),
                "LOST_DEBOUNCE_MS must be raised to 2_500L");
        check(pif.contains("safeName.equals(lastPublishedIface)")
                        && pif.contains("&& ifIndex == lastPublishedIfIndex)")
                        && !pif.contains("&& metered == lastPublishedMetered"),
                "emitDefaultInterfaceIfChanged must ignore metered-only changes");
        check(pif.contains("if (validated || probeReachable) score += 2000;")
                        && pif.contains("if (transportType == 0) score += (nonCaptive && hasUsableLink) ? 300 : 50;"),
                "publishPhysicalNetwork must score validated/probe-confirmed Wi-Fi highest without hijacking to dead Wi-Fi");
        check(pif.contains("setActivePhysicalNetworkIpv6"),
                "ColgramPlatformInterface must publish active-physical-network IPv6 state to ColgramDohResolver");

        String vpn = Files.readString(
                Paths.get("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"),
                StandardCharsets.UTF_8);
        check(vpn.contains("caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)")
                        && vpn.contains("!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)"),
                "ColgramVpnService.isPhysicalNetworkCellular must match metered Wi-Fi hotspot classification");
        check(vpn.contains("setSystemDpiVpnEnabled"),
                "ColgramVpnService must persist System-DPI enabled state via reflection to ColgramConfig");
        check(vpn.contains("probePhysicalIpv6ViaActiveNetwork("),
                "ColgramVpnService must verify IPv6 strictly on active physical network before reload");
        check(!vpn.contains(": 9000;"),
                "ColgramVpnService fallback MTU must be 1280, not 9000");
    }
}
