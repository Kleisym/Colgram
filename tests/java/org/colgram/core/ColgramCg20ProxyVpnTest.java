package org.colgram.core;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure-JVM verification suite for CG20 Workstream A:
 * - DoH SNI override factory preserves SOCKS5 domain routing (ATYP=3)
 * - Proxy-hop bypass mode is 100% byte-preserving (no TLS 2-record split), >=3500ms first-reply,
 *   3-arg L3 relay eligibility on non-loopback proxy ports, and loopback self-loop protection
 * - ColgramLocalTcpFront 2-arg (direct) vs 3-arg (viaLocalBypass) tunnel & self-loop guard
 * - ProxyItem.Reachability states & strict-L3 stale/overlay/epoch recovery guards
 */
public final class ColgramCg20ProxyVpnTest {

    private static int checks;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg20ProxyVpnTest failed [" + checks + "]: " + msg);
        }
    }

    private static byte[] buildSyntheticTlsClientHello(String sniHost) {
        byte[] host = sniHost.getBytes(StandardCharsets.US_ASCII);
        int serverNameEntryLen = 1 + 2 + host.length;
        int serverNameListLen = serverNameEntryLen;
        int sniExtPayloadLen = 2 + serverNameListLen;
        int sniExtTotalLen = 4 + sniExtPayloadLen;
        int extensionsLen = sniExtTotalLen;

        ByteArrayOutputStream hsBody = new ByteArrayOutputStream();
        // Legacy version TLS 1.2 + 32-byte random
        hsBody.write(0x03);
        hsBody.write(0x03);
        for (int i = 0; i < 32; i++) hsBody.write((i * 7 + 3) & 0xFF);
        // Session ID len = 0
        hsBody.write(0x00);
        // Cipher suites: 1 suite (2 bytes length + 0x13, 0x01)
        hsBody.write(0x00);
        hsBody.write(0x02);
        hsBody.write(0x13);
        hsBody.write(0x01);
        // Compression methods: 1 null
        hsBody.write(0x01);
        hsBody.write(0x00);
        // Extensions total length
        hsBody.write((extensionsLen >>> 8) & 0xFF);
        hsBody.write(extensionsLen & 0xFF);
        // SNI extension (0x0000)
        hsBody.write(0x00);
        hsBody.write(0x00);
        hsBody.write((sniExtPayloadLen >>> 8) & 0xFF);
        hsBody.write(sniExtPayloadLen & 0xFF);
        hsBody.write((serverNameListLen >>> 8) & 0xFF);
        hsBody.write(serverNameListLen & 0xFF);
        hsBody.write(0x00); // host_name type
        hsBody.write((host.length >>> 8) & 0xFF);
        hsBody.write(host.length & 0xFF);
        hsBody.write(host, 0, host.length);

        byte[] body = hsBody.toByteArray();
        int hsTotal = 4 + body.length;
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        rec.write(0x16);
        rec.write(0x03);
        rec.write(0x01);
        rec.write((hsTotal >>> 8) & 0xFF);
        rec.write(hsTotal & 0xFF);
        rec.write(0x01); // ClientHello
        rec.write((body.length >>> 16) & 0xFF);
        rec.write((body.length >>> 8) & 0xFF);
        rec.write(body.length & 0xFF);
        rec.write(body, 0, body.length);
        return rec.toByteArray();
    }

    private static void testDohSniOverridePreservesSocks5DomainAtyp3() throws Exception {
        ColgramDohResolver.resetForTest();
        final AtomicInteger observedAtyp = new AtomicInteger(-1);
        final AtomicInteger observedPort = new AtomicInteger(-1);
        final AtomicReference<String> observedDomain = new AtomicReference<>("");
        final CountDownLatch done = new CountDownLatch(1);

        try (ServerSocket socks = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread server = new Thread(() -> {
                try (Socket client = socks.accept()) {
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    OutputStream out = client.getOutputStream();
                    int ver = in.readUnsignedByte();
                    int nmethods = in.readUnsignedByte();
                    byte[] methods = new byte[nmethods];
                    in.readFully(methods);
                    out.write(new byte[]{0x05, 0x00});
                    out.flush();

                    int rVer = in.readUnsignedByte();
                    int cmd = in.readUnsignedByte();
                    int rsv = in.readUnsignedByte();
                    int atyp = in.readUnsignedByte();
                    observedAtyp.set(atyp);
                    if (atyp == 3 && ver == 5 && rVer == 5 && cmd == 1 && rsv == 0) {
                        int len = in.readUnsignedByte();
                        byte[] hostBytes = new byte[len];
                        in.readFully(hostBytes);
                        observedDomain.set(new String(hostBytes, StandardCharsets.UTF_8));
                    } else if (atyp == 1) {
                        byte[] ipv4 = new byte[4];
                        in.readFully(ipv4);
                    }
                    observedPort.set(in.readUnsignedShort());
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80});
                    out.flush();
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            }, "cg20-test-doh-socks");
            server.setDaemon(true);
            server.start();

            Proxy socksProxy = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", socks.getLocalPort()));
            SSLSocketFactory sf = ColgramDohResolver.createSniOverrideFactory("feeds.example.org", socksProxy);
            try {
                // Deliberately pass resolved loopback InetAddress to prove SNI domain (ATYP=3) is not downgraded.
                Socket s = sf.createSocket(InetAddress.getByName("127.0.0.1"), 443);
                try { s.close(); } catch (Throwable ignored) {}
            } catch (Throwable expectedTlsClosedBeforeServerHello) {
                // Mock SOCKS5 server stops right after CONNECT reply; SOCKS5 request is already verified.
            }

            check(done.await(5, TimeUnit.SECONDS), "Mock SOCKS5 server did not complete handshake");
            check(observedAtyp.get() == 3, "Expected ATYP=3 domain CONNECT, got " + observedAtyp.get());
            check("feeds.example.org".equals(observedDomain.get()),
                    "Expected domain feeds.example.org, got " + observedDomain.get());
            check(observedPort.get() == 443, "Expected port 443, got " + observedPort.get());
        }
    }

    private static void testProxyHopDesyncIsBytePreservingAndNoTlsSplit() throws Exception {
        byte[] hello = buildSyntheticTlsClientHello("proxy.example.net");
        check(ColgramTlsMimic.looksLikeClientHello(hello), "Synthetic packet must parse as TLS ClientHello");
        check(ColgramDpiBypass.firstReplyTimeoutMs(true) >= 3500,
                "Proxy-hop firstReplyTimeoutMs(true) must be >= 3500ms");

        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        final CountDownLatch readDone = new CountDownLatch(1);
        try (ServerSocket peer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread acceptor = new Thread(() -> {
                try (Socket s = peer.accept()) {
                    InputStream in = s.getInputStream();
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        received.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {
                } finally {
                    readDone.countDown();
                }
            }, "cg20-test-desync-peer");
            acceptor.setDaemon(true);
            acceptor.start();

            try (Socket client = new Socket("127.0.0.1", peer.getLocalPort())) {
                client.setTcpNoDelay(true);
                ColgramDpiBypass.sendProxyHopDesynced(client, client.getOutputStream(), hello, hello.length);
                client.shutdownOutput();
                check(readDone.await(5, TimeUnit.SECONDS), "Peer did not finish reading segmented payload");
            }
        }
        byte[] wire = received.toByteArray();
        check(Arrays.equals(hello, wire), "Proxy-hop desync MUST preserve every ClientHello byte identically");
        int tlsHeaders = 0;
        for (int i = 0; i + 2 < wire.length; i++) {
            if (wire[i] == 0x16 && wire[i + 1] == 0x03 && wire[i + 2] == 0x01) {
                tlsHeaders++;
            }
        }
        check(tlsHeaders == 1, "Proxy-hop desync MUST NOT perform TLS 2-record split; headers=" + tlsHeaders);
    }

    private static void testEligibleForL3RelayCascadeOverloadsAndLoopbackGuard() {
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("api.telegram.org", 443),
                "L8 lock: 2-arg isEligibleForL3RelayCascade(api.telegram.org, 443) must be false");
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("proxy.example.net", 1080),
                "2-arg isEligibleForL3RelayCascade rejects arbitrary port 1080");
        check(ColgramDpiBypass.isEligibleForL3RelayCascade("proxy.example.net", 1080, true),
                "3-arg proxy-hop allows non-loopback public host/port 1080");
        check(ColgramDpiBypass.isEligibleForL3RelayCascade("198.51.100.7", 80, true),
                "3-arg proxy-hop allows port 80 on public proxy IP");
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("api.telegram.org", 443, true),
                "3-arg proxy-hop still excludes Bot API host");
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("127.0.0.1", 1080, true),
                "3-arg proxy-hop excludes loopback host");
        check(!ColgramDpiBypass.isEligibleForL3RelayCascade("192.168.1.5", 1080, true),
                "3-arg proxy-hop excludes RFC1918 LAN target");
        check(ColgramDpiBypass.isBlockedLoopbackTarget("127.0.0.1", 1080),
                "Loopback target guard must block 127.0.0.1:1080");
        check(ColgramDpiBypass.isBlockedLoopbackTarget("localhost", ColgramDpiBypass.activePort()),
                "Loopback target guard must block localhost:activePort()");
    }

    private static void testLocalTcpFrontViaLocalBypassTunnelAndSelfLoopGuard() throws Exception {
        ColgramDpiBypass.resetForTest();
        // 1. Verify active port registry + 2-arg direct behavior
        try (ServerSocket echoServer = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread echoThread = new Thread(() -> {
                try (Socket s = echoServer.accept()) {
                    byte[] buf = new byte[64];
                    int n = s.getInputStream().read(buf);
                    if (n > 0) {
                        s.getOutputStream().write(buf, 0, n);
                        s.getOutputStream().flush();
                    }
                } catch (Throwable ignored) {}
            }, "cg20-echo");
            echoThread.setDaemon(true);
            echoThread.start();

            try (ColgramLocalTcpFront directFront = new ColgramLocalTcpFront("127.0.0.1", echoServer.getLocalPort())) {
                check(!directFront.isViaLocalBypass(), "2-arg ctor keeps viaLocalBypass=false");
                check(ColgramLocalTcpFront.isActiveFrontPort(directFront.port()),
                        "Active local front port must be registered in self-loop guard");
                try (Socket c = new Socket("127.0.0.1", directFront.port())) {
                    c.setSoTimeout(3000);
                    c.getOutputStream().write("PING-DIRECT".getBytes(StandardCharsets.US_ASCII));
                    c.getOutputStream().flush();
                    byte[] resp = new byte[11];
                    int got = c.getInputStream().read(resp);
                    check(got == 11 && "PING-DIRECT".equals(new String(resp, StandardCharsets.US_ASCII)),
                            "2-arg direct front must relay bytes");
                }
            }
        }

        // 2. Verify 3-arg viaLocalBypass=true routes through ColgramDpiBypass SOCKS5 CONNECT (ATYP=3 domain)
        final AtomicInteger methodSeen = new AtomicInteger(-1);
        final AtomicInteger atypSeen = new AtomicInteger(-1);
        final AtomicReference<String> domainSeen = new AtomicReference<>("");
        final AtomicInteger targetPortSeen = new AtomicInteger(-1);
        final CountDownLatch bypassHandshakeDone = new CountDownLatch(1);

        try (ServerSocket mockBypass = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            Thread bypassServer = new Thread(() -> {
                try (Socket s = mockBypass.accept()) {
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    OutputStream out = s.getOutputStream();
                    in.readUnsignedByte(); // ver=5
                    int nm = in.readUnsignedByte();
                    boolean sawProxyHopMethod = false;
                    for (int i = 0; i < nm; i++) {
                        int m = in.readUnsignedByte();
                        if ((byte) m == ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD) {
                            sawProxyHopMethod = true;
                        }
                    }
                    methodSeen.set(sawProxyHopMethod ? (ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD & 0xFF) : 0);
                    out.write(new byte[]{0x05, ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD});
                    out.flush();

                    in.readUnsignedByte(); // ver=5
                    in.readUnsignedByte(); // cmd=1
                    in.readUnsignedByte(); // rsv=0
                    int atyp = in.readUnsignedByte();
                    atypSeen.set(atyp);
                    if (atyp == 3) {
                        int len = in.readUnsignedByte();
                        byte[] hb = new byte[len];
                        in.readFully(hb);
                        domainSeen.set(new String(hb, StandardCharsets.UTF_8));
                    }
                    targetPortSeen.set(in.readUnsignedShort());
                    out.write(new byte[]{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80});
                    out.flush();
                    bypassHandshakeDone.countDown();

                    byte[] payload = new byte[64];
                    int n = in.read(payload);
                    if (n > 0) {
                        out.write(payload, 0, n);
                        out.flush();
                    }
                } catch (Throwable ignored) {
                    bypassHandshakeDone.countDown();
                }
            }, "cg20-mock-bypass");
            bypassServer.setDaemon(true);
            bypassServer.start();

            Field boundF = ColgramDpiBypass.class.getDeclaredField("bound");
            Field activePortF = ColgramDpiBypass.class.getDeclaredField("activePort");
            Field runningF = ColgramDpiBypass.class.getDeclaredField("isRunning");
            boundF.setAccessible(true);
            activePortF.setAccessible(true);
            runningF.setAccessible(true);
            boolean oldBound = boundF.getBoolean(null);
            int oldPort = activePortF.getInt(null);
            boolean oldRun = runningF.getBoolean(null);
            try {
                boundF.setBoolean(null, true);
                activePortF.setInt(null, mockBypass.getLocalPort());
                runningF.setBoolean(null, true);

                try (ColgramLocalTcpFront hopFront = new ColgramLocalTcpFront("proxy.example.net", 1080, true);
                     Socket c = new Socket("127.0.0.1", hopFront.port())) {
                    check(hopFront.isViaLocalBypass(), "3-arg ctor keeps viaLocalBypass=true");
                    c.setSoTimeout(4000);
                    byte[] msg = "HOP-PAYLOAD".getBytes(StandardCharsets.US_ASCII);
                    c.getOutputStream().write(msg);
                    c.getOutputStream().flush();
                    check(bypassHandshakeDone.await(4, TimeUnit.SECONDS), "Bypass tunnel handshake timeout");
                    byte[] reply = new byte[msg.length];
                    new DataInputStream(c.getInputStream()).readFully(reply);
                    check(Arrays.equals(msg, reply), "Bypass front must relay upstream response cleanly");
                }
                check(methodSeen.get() == (ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD & 0xFF),
                        "Expected PROXY_HOP_BYPASS_METHOD 0x81 in bypass greeting, got " + methodSeen.get());
                check(atypSeen.get() == 3 && "proxy.example.net".equals(domainSeen.get()),
                        "Expected ATYP=3 domain proxy.example.net, got atyp=" + atypSeen.get() + " host=" + domainSeen.get());
                check(targetPortSeen.get() == 1080, "Expected port 1080, got " + targetPortSeen.get());
            } finally {
                boundF.setBoolean(null, oldBound);
                activePortF.setInt(null, oldPort);
                runningF.setBoolean(null, oldRun);
            }
        }
    }

    private static void testStrictL3RecoveryAndOverlayVpnGuards() throws Exception {
        ColgramDpiBypass.resetForTest();
        ColgramDpiBypass.setStrictL3WhitelistForTest(true);
        check(ColgramDpiBypass.isStrictL3WhitelistDetected(), "strictL3 must be set for test");

        // Fresh zero-relay state (< 15s) should NOT be cleared prematurely
        check(!ColgramDpiBypass.clearStaleL3WhitelistIfRecovered(),
                "Recent strict-L3 probe with 0 relays should not immediately clear before 15s stale window");

        // Simulate >= 15s stale zero-relay duration -> clearStaleL3WhitelistIfRecovered() must recover
        long staleSince = System.nanoTime() / 1_000_000L - 20_000L;
        if (staleSince <= 0L) staleSince = 1L;
        Field zeroSinceF = ColgramDpiBypass.class.getDeclaredField("strictL3ZeroRelaysSinceMs");
        zeroSinceF.setAccessible(true);
        zeroSinceF.setLong(null, staleSince);
        check(ColgramDpiBypass.clearStaleL3WhitelistIfRecovered(),
                "Stale >=15s zero-relay strict-L3 state must clear via clearStaleL3WhitelistIfRecovered()");
        check(!ColgramDpiBypass.isStrictL3WhitelistDetected(),
                "strictL3WhitelistDetected must be false after recovery");

        // Overlay VPN detection vs own system DPI exclusion & shouldSkipRawForWs
        check(ColgramDpiBypass.isOverlayVpnActive(false, false, true),
                "External VPN (non-own system DPI) makes overlay active");
        check(!ColgramDpiBypass.isOverlayVpnActive(false, true, true),
                "Own whole-device system DPI VPN must NEVER set overlay active");
        check(ColgramDpiBypass.isOverlayVpnActive(true, true, false),
                "WARP active must always set overlay active");
        check(!ColgramDpiBypass.shouldSkipRawForWs(false, true, true, false, false, true, false, 1, 0, false),
                "overlayActive=true must not force raw-skip in shouldSkipRawForWs");

        // Epoch & Reachability guards
        ColgramDpiBypass.invalidateOverlayVpnCache();
        ColgramProxyManager.ProxyItem item = new ColgramProxyManager.ProxyItem("203.0.113.9", 1080, "", 0);
        check(item.reachability == ColgramProxyManager.ProxyItem.Reachability.UNKNOWN,
                "Default ProxyItem.reachability must be UNKNOWN");
        item.reachability = ColgramProxyManager.ProxyItem.Reachability.VIA_LOCAL_BYPASS;
        check(ColgramProxyManager.ProxyItem.Reachability.values().length == 4,
                "Reachability must have UNKNOWN, DIRECT, VIA_LOCAL_BYPASS, DEAD");
        check(!ColgramProxyManager.hasExternalSystemVpn(null),
                "hasExternalSystemVpn(null) must safely return false");
        check(!ColgramProxyManager.canUseLocalBypassForProxy(null, "127.0.0.1"),
                "canUseLocalBypassForProxy must reject loopback");
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        testDohSniOverridePreservesSocks5DomainAtyp3();
        testProxyHopDesyncIsBytePreservingAndNoTlsSplit();
        testEligibleForL3RelayCascadeOverloadsAndLoopbackGuard();
        testLocalTcpFrontViaLocalBypassTunnelAndSelfLoopGuard();
        testStrictL3RecoveryAndOverlayVpnGuards();
        System.out.println("ColgramCg20ProxyVpnTest PASSED (" + checks + " checks)");
    }
}
