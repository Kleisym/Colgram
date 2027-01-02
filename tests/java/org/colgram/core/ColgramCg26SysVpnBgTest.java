package org.colgram.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM verification suite for CG26-NET-BG:
 * - Part 1: System-Wide Bypass (generic UDP direct rule, soft protect fallback, DNS self-exclusion,
 *           pre-TUN prewarm reuse, pool/permit reservations, Official TG WSS fast-path & redial check,
 *           non-disruptive onVpnPhysicalNetworkChanged)
 * - Part 2: Always-On Local Bypass Proxy Discovery (bounded CATALOG_BYPASS_SLOTS 4/8, 5-arg predicate,
 *           multi-stage SOCKS5 proxy-hop desync including RFC 1929 auth + CONNECT + post-CONNECT payload,
 *           3-accept HTTP CONNECT bridge off DOH_RACE_POOL, lastSourceFetchAt gating)
 * - Part 3: 24/7 Background Connectivity (CGNAT-beating keepalives on cellular & Wi-Fi, un-gated FGS
 *           human background policy, screen-aware local watch cadence, BootJobService skip matrix)
 */
public final class ColgramCg26SysVpnBgTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        ColgramConfig.setNetPulseMobileV2Enabled(false); // colgram-cg51-legacy-v1-path
        testSystemDpiUdpDirectRule();
        testSoftProtectAndSelfDnsFallback();
        testPrewarmUnprotectedFallbackForSelfExcluded();
        testOfficialTelegramFastPathAndReservations();
        testVpnPhysicalNetworkNoSpuriousWipe();
        testCatalogBypassBoundedSlotsAndPredicates();
        testSocks5MultiStageDesyncAndPackets();
        testMultiAcceptFeedBridge();
        testCgnatKeepalivesAndBackgroundPolicies();
        System.out.println("ColgramCg26SysVpnBgTest PASSED (" + checks + " checks)");
    }

    private static void testSystemDpiUdpDirectRule() throws Exception {
        try {
            String json = ColgramProfileBuilder.forSystemDpiSocks("127.0.0.1", 19876, "u", "p", 15353, true);
            JSONObject root = new JSONObject(json);
            JSONObject route = root.getJSONObject("route");
            check("call-socks".equals(route.getString("final")), "route.final stays call-socks");
            JSONArray rules = route.getJSONArray("rules");
            check(rules.length() >= 4, "forSystemDpiSocks must have >= 4 route rules");
            JSONObject r0 = rules.getJSONObject(0);
            check(r0.optInt("port") == 53 && "hijack-dns".equals(r0.optString("action")),
                    "rule 0 must hijack port 53 DNS");
            JSONObject r1 = rules.getJSONObject(1);
            check("udp".equals(r1.optString("network")) && r1.optInt("port") == 443
                            && "reject".equals(r1.optString("action"))
                            && "default".equals(r1.optString("method"))
                            && r1.optBoolean("no_drop"),
                    "rule 1 must reject udp/443 QUIC with method=default and no_drop=true before sniff");
            JSONObject r2 = rules.getJSONObject(2);
            check("tcp".equals(r2.optString("network"))
                            && "sniff".equals(r2.optString("action"))
                            && "100ms".equals(r2.optString("timeout")),
                    "rule 2 must scope sniff strictly to tcp with 100ms timeout");
            JSONObject r3 = rules.getJSONObject(3);
            check(r3.optBoolean("ip_is_private") && "direct".equals(r3.optString("outbound")),
                    "rule 3 must route private IPs direct");
            JSONObject r4 = rules.getJSONObject(4);
            check("udp".equals(r4.optString("network")) && !r4.has("port")
                            && "direct".equals(r4.optString("outbound")),
                    "rule 4 must route remaining non-53/non-443 generic UDP direct");
        } catch (RuntimeException androidStub) {
            if (!"Stub!".equals(androidStub.getMessage())) {
                throw androidStub;
            }
            // Host JVM runs against android.jar org.json stubs; verify rule order directly from source.
            java.nio.file.Path pb = java.nio.file.Paths.get(
                    "colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java");
            String src = java.nio.file.Files.readString(pb, java.nio.charset.StandardCharsets.UTF_8);
            int fn = src.indexOf("int localDnsPort, boolean enableIpv6, int masqueTelegramPort)");
            check(fn > 0, "forSystemDpiSocks 7-arg definition present");
            String body = src.substring(fn, Math.min(src.length(), fn + 4500));
            int iDns = body.indexOf(".put(\"port\", 53).put(\"action\", \"hijack-dns\")");
            int iQuic = body.indexOf(".put(\"network\", \"udp\").put(\"port\", 443).put(\"action\", \"reject\")");
            int iNoDrop = body.indexOf(".put(\"method\", \"default\").put(\"no_drop\", true)");
            int iSniff = body.indexOf(".put(\"network\", \"tcp\")");
            int iSniffPorts = body.indexOf(".put(80).put(443).put(853).put(8443)");
            int iSniffAct = body.indexOf(".put(\"action\", \"sniff\").put(\"timeout\", \"100ms\")");
            int iPriv = body.indexOf(".put(\"ip_is_private\", true).put(\"outbound\", \"direct\")");
            int iUdp = body.indexOf(".put(\"network\", \"udp\").put(\"outbound\", \"direct\")");
            check(iDns > 0 && iQuic > iDns && iNoDrop > iQuic && iSniff > iNoDrop
                            && iSniffPorts > iSniff && iSniffAct > iSniffPorts
                            && iPriv > iSniffAct && iUdp > iPriv,
                    "forSystemDpiSocks orders DNS hijack -> QUIC reject (no_drop) -> TCP sniff (100ms, 80/443/853/8443) -> private direct -> generic UDP direct");
        }
    }

    private static void testSoftProtectAndSelfDnsFallback() {
        ColgramDohResolver.SocketProtector failingProt = s -> false;
        ColgramDohResolver.SocketProtector passingProt = s -> true;
        Socket dummy = new Socket();
        check(!ColgramSocketConnectRace.applySocketProtector(dummy, failingProt, false),
                "Strict socket protector must reject when protect() returns false");
        check(ColgramSocketConnectRace.applySocketProtector(dummy, failingProt, true),
                "Self-excluded soft fallback must allow continuing when protect() returns false");
        check(ColgramSocketConnectRace.applySocketProtector(dummy, passingProt, false),
                "Strict socket protector must succeed when protect() returns true");
        check(ColgramSocketConnectRace.applySocketProtector(dummy, null, false),
                "Null socket protector always succeeds");

        check(ColgramDohResolver.shouldAllowSystemDnsFallbackForSelf(false, false, true),
                "Self-excluded app allows system DNS fallback when systemDpiVpn active and strict/maxAnon OFF");
        check(!ColgramDohResolver.shouldAllowSystemDnsFallbackForSelf(false, true, true),
                "Strict proxy security blocks system DNS fallback when systemDpiVpn active");
        check(!ColgramDohResolver.shouldAllowSystemDnsFallbackForSelf(true, false, true),
                "Max anonymity blocks system DNS fallback when systemDpiVpn active");
        check(!ColgramDohResolver.shouldAllowSystemDnsFallbackForSelf(true, false, false),
                "Max anonymity blocks system DNS fallback even without VPN");
        check(ColgramDohResolver.shouldAllowSystemDnsFallbackForSelf(false, true, false),
                "Without VPN, non-max-anonymity resolveOrSystem retains fallback predicate");
    }

    private static void testPrewarmUnprotectedFallbackForSelfExcluded() throws Exception {
        ColgramTelegramWsBridge.drainPrewarmedPool();
        long now = System.currentTimeMillis();
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             Socket s1 = new Socket("127.0.0.1", ss.getLocalPort());
             Socket srv = ss.accept()) {
            ColgramTelegramWsBridge.WsSession unprotSess = new ColgramTelegramWsBridge.WsSession(
                    2, 2, "149.154.167.220", "kws2.web.telegram.org", s1, s1,
                    new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream());
            check(ColgramTelegramWsBridge.offerPrewarmedForTest(unprotSess, now, false),
                    "Offer unprotected pre-TUN session");
            check(!ColgramTelegramWsBridge.hasPrewarmed(2, false, true, false),
                    "Strict protected caller (CallListener) must NOT see unprotected prewarmed session");
            check(ColgramTelegramWsBridge.hasPrewarmed(2, false, true, true),
                    "Self-excluded caller (call == null) MUST reuse unprotected pre-TUN prewarmed session");
            ColgramTelegramWsBridge.WsSession reused =
                    ColgramTelegramWsBridge.takePrewarmed(2, false, true, true);
            check(reused == unprotSess && reused.fromPrewarm,
                    "Self-excluded takePrewarmed must return the live unprotected pre-TUN session");
            reused.close();
        }
        ColgramTelegramWsBridge.drainPrewarmedPool();
    }

    private static void testOfficialTelegramFastPathAndReservations() throws Exception {
        // When call != null && call.systemWide == true, caller passes isCallTunnel = false!
        for (int dc = 1; dc <= 5; dc++) {
            boolean isDc135 = (dc == 1 || dc == 3 || dc == 5);
            check(ColgramDpiBypass.shouldSkipRawForWsFast(
                            false, true, isDc135, false, true, false, false, false, 0, 0, true),
                    "Official TG (systemWide -> isCallTunnel=false) DC" + dc + " fast-paths when wsPreferredOnTransport");
            check(ColgramDpiBypass.shouldSkipRawForWsFast(
                            false, true, isDc135, false, false, false, false, false, 1, 0, false),
                    "Official TG DC" + dc + " fast-paths after 1 raw failure on Wi-Fi");
            check(!ColgramDpiBypass.shouldSkipRawForWsFast(
                            true, true, isDc135, true, true, true, false, true, 5, 0, true),
                    "Dedicated VoIP call tunnel (call.systemWide=false) stays excluded from WSS fast-path");
        }
        check(ColgramDpiBypass.DIAL_GROUPS_TELEGRAM_RESERVED >= 12,
                "At least 12 DIAL_GROUPS permits must be reserved for Colgram / Telegram");
        check(ColgramDpiBypass.DIAL_GROUPS_TOTAL == 28, "DIAL_GROUPS_TOTAL remains 28");
        check(ColgramDpiBypass.SYSTEM_WIDE_NON_TG_HANDSHAKE_CAP == 96,
                "Non-Telegram system-wide handshake semaphore capped at 96 (CG86 raised from 48)");

        // Verify isSessionListenerAlive checks call.vpn != null and !call.closed even when generation == -1L
        Class<?> clClass = Class.forName("org.colgram.core.ColgramDpiBypass$CallListener");
        Method aliveFn = ColgramDpiBypass.class.getDeclaredMethod(
                "isSessionListenerAlive", clClass, long.class);
        aliveFn.setAccessible(true);
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
        Object cl = alloc.invoke(unsafe, clClass);
        Object stubVpn = alloc.invoke(unsafe, android.net.VpnService.class);
        check(!(Boolean) aliveFn.invoke(null, cl, -1L),
                "CallListener with vpn==null must report not alive before establish()/attach()");
        Field vpnField = clClass.getDeclaredField("vpn");
        vpnField.setAccessible(true);
        vpnField.set(cl, stubVpn);
        check((Boolean) aliveFn.invoke(null, cl, -1L),
                "Attached open CallListener with generation==-1L must report alive for WSS redials");
        Field closedField = clClass.getDeclaredField("closed");
        closedField.setAccessible(true);
        closedField.setBoolean(cl, true);
        check(!(Boolean) aliveFn.invoke(null, cl, -1L),
                "Closed CallListener must report not alive");
    }

    private static void testVpnPhysicalNetworkNoSpuriousWipe() {
        ColgramProxyManager.resetTransportStateForTest();
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramProxyManager.onVpnPhysicalNetworkChanged(false, true); // initial NONE -> WIFI
        long epochBefore = ColgramDpiBypass.currentNetworkEpoch();
        ColgramProxyManager.onVpnPhysicalNetworkChanged(false, true); // same transport, !wasLost
        long epochAfterSame = ColgramDpiBypass.currentNetworkEpoch();
        check(epochAfterSame == epochBefore,
                "Same-transport physical Network handle update (!wasLost) must NOT wipe live sessions");
        ColgramProxyManager.onVpnPhysicalNetworkChanged(true, true); // WIFI -> CELLULAR
        long epochAfterSwitch = ColgramDpiBypass.currentNetworkEpoch();
        check(epochAfterSwitch > epochAfterSame,
                "Genuine WIFI -> CELLULAR transport change must still invalidate probe state");
        ColgramDpiBypass.setCellularNetwork(false);
        ColgramProxyManager.resetTransportStateForTest();
    }

    private static void testCatalogBypassBoundedSlotsAndPredicates() {
        check(ColgramDpiBypass.CATALOG_BYPASS_PASSIVE_CAP == 6, "Passive catalog bypass cap is 6");
        check(ColgramDpiBypass.CATALOG_BYPASS_MANUAL_CAP == 12, "Manual catalog bypass cap is 12");
        int acquiredPassive = 0;
        for (int i = 0; i < 8; i++) {
            if (ColgramDpiBypass.acquireCatalogBypassSlot(true, 10L)) acquiredPassive++;
        }
        check(acquiredPassive == 6, "Passive mode grants exactly 6 permits, got " + acquiredPassive);
        // Manual mode can still claim the remaining 6 permits up to 12 total
        int acquiredManualExtra = 0;
        for (int i = 0; i < 8; i++) {
            if (ColgramDpiBypass.acquireCatalogBypassSlot(false, 10L)) acquiredManualExtra++;
        }
        check(acquiredManualExtra == 6, "Manual mode raises total active permits to 12, got extra=" + acquiredManualExtra);
        for (int i = 0; i < acquiredPassive + acquiredManualExtra; i++) {
            ColgramDpiBypass.releaseCatalogBypassSlot();
        }
        check(ColgramDpiBypass.acquireCatalogBypassSlot(true, 10L), "Permits cleanly released after use");
        ColgramDpiBypass.releaseCatalogBypassSlot();

        check(!ColgramProxyManager.shouldStampLastSourceFetchAt(0),
                "0/N feed fetch must NOT stamp lastSourceFetchAt");
        check(ColgramProxyManager.shouldStampLastSourceFetchAt(1),
                ">= 1 available feed must stamp lastSourceFetchAt");
        check(ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false, true, false, false),
                "Auto catalog scan allowed via local bypass when bound & no VPN");
        check(!ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false, true, true, false),
                "Catalog local bypass blocked when external system VPN active");
        check(!ColgramProxyManager.shouldAllowLocalBypassForCatalogProbe(false, false, true, false, true),
                "Catalog local bypass blocked when overlay VPN active");
    }

    private static void testSocks5MultiStageDesyncAndPackets() throws Exception {
        byte[] greetNoAuth = new byte[]{5, 1, 0};
        byte[] greetBoth = new byte[]{5, 2, 0, 2};
        check(ColgramDpiBypass.isSocks5Greeting(greetNoAuth, greetNoAuth.length), "3B no-auth greeting valid");
        check(ColgramDpiBypass.isSocks5Greeting(greetBoth, greetBoth.length), "4B multi-method greeting valid");
        check(!ColgramDpiBypass.isSocks5Greeting(new byte[]{5, 2, 0}, 3), "Truncated greeting rejected");
        check(!ColgramDpiBypass.isSocks5Greeting(new byte[]{0x16, 0x03, 0x01}, 3), "TLS ClientHello is not SOCKS5 greeting");

        byte[] connV4 = new byte[]{5, 1, 0, 1, (byte) 149, (byte) 154, (byte) 167, 51, 0x01, (byte) 0xBB};
        byte[] connDom = new byte[]{5, 1, 0, 3, 4, 't', '.', 'm', 'e', 0x01, (byte) 0xBB};
        byte[] connV6 = new byte[22];
        connV6[0] = 5; connV6[1] = 1; connV6[2] = 0; connV6[3] = 4;
        check(ColgramDpiBypass.isSocks5ConnectPacket(connV4, connV4.length), "IPv4 SOCKS5 CONNECT valid");
        check(ColgramDpiBypass.isSocks5ConnectPacket(connDom, connDom.length), "Domain SOCKS5 CONNECT valid");
        check(ColgramDpiBypass.isSocks5ConnectPacket(connV6, connV6.length), "IPv6 SOCKS5 CONNECT valid");
        check(!ColgramDpiBypass.isSocks5ConnectPacket(new byte[]{5, 3, 0, 1, 0, 0, 0, 0, 0, 0}, 10),
                "UDP ASSOCIATE is not SOCKS5 CONNECT");

        // Loopback byte-exact check of sendSocks5ConnectDesynced
        try (ServerSocket ss = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            AtomicReference<byte[]> received = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread srv = new Thread(() -> {
                try (Socket s = ss.accept()) {
                    InputStream in = s.getInputStream();
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[64];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                        if (baos.size() >= connV4.length) break;
                    }
                    received.set(baos.toByteArray());
                } catch (Throwable ignored) {
                } finally {
                    done.countDown();
                }
            });
            srv.setDaemon(true);
            srv.start();
            try (Socket cli = new Socket("127.0.0.1", ss.getLocalPort())) {
                ColgramDpiBypass.sendSocks5ConnectDesynced(cli, cli.getOutputStream(), connV4, connV4.length, 0);
                check(done.await(3, TimeUnit.SECONDS), "Loopback SOCKS5 CONNECT read completes");
                check(Arrays.equals(connV4, received.get()),
                        "sendSocks5ConnectDesynced must preserve every SOCKS5 CONNECT byte identically");
            }
        }

        // Loopback end-to-end test of relaySocks5MultiStageDesync (RFC 1929 auth + CONNECT + post-CONNECT payload)
        Method multiStage = ColgramDpiBypass.class.getDeclaredMethod(
                "relaySocks5MultiStageDesync",
                Socket.class, Socket.class, byte[].class, byte[].class, int.class,
                int.class, Class.forName("org.colgram.core.ColgramDpiBypass$CallListener"),
                long.class, boolean.class);
        multiStage.setAccessible(true);
        byte[] authReq = new byte[]{1, 1, 'u', 1, 'p'};
        byte[] authRep = new byte[]{1, 0};
        byte[] connRep = new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0};
        byte[] postPayload = "HELLO_TLS_OR_MTPROTO_64B_PAYLOAD_CHECK_1234567890".getBytes(StandardCharsets.US_ASCII);
        try (ServerSocket cliSrv = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             ServerSocket upSrv = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            AtomicReference<byte[]> upAuth = new AtomicReference<>();
            AtomicReference<byte[]> upConn = new AtomicReference<>();
            AtomicReference<byte[]> upPost = new AtomicReference<>();
            CountDownLatch upDone = new CountDownLatch(1);
            Thread upstreamThread = new Thread(() -> {
                try (Socket us = upSrv.accept()) {
                    us.setSoTimeout(3000);
                    InputStream uin = us.getInputStream();
                    OutputStream uout = us.getOutputStream();
                    upAuth.set(readExact(uin, authReq.length));
                    uout.write(authRep);
                    uout.flush();
                    upConn.set(readExact(uin, connV4.length));
                    uout.write(connRep);
                    uout.flush();
                    upPost.set(readExact(uin, postPayload.length));
                } catch (Throwable ignored) {
                } finally {
                    upDone.countDown();
                }
            });
            upstreamThread.setDaemon(true);
            upstreamThread.start();

            try (Socket clientApp = new Socket("127.0.0.1", cliSrv.getLocalPort());
                 Socket proxyClientSide = cliSrv.accept();
                 Socket proxyUpstreamSide = new Socket("127.0.0.1", upSrv.getLocalPort())) {
                clientApp.setSoTimeout(3000);
                CountDownLatch cliDone = new CountDownLatch(1);
                AtomicReference<byte[]> gotAuthRep = new AtomicReference<>();
                AtomicReference<byte[]> gotConnRep = new AtomicReference<>();
                Thread clientThread = new Thread(() -> {
                    try {
                        OutputStream co = clientApp.getOutputStream();
                        InputStream ci = clientApp.getInputStream();
                        co.write(authReq); co.flush();
                        gotAuthRep.set(readExact(ci, authRep.length));
                        co.write(connV4); co.flush();
                        gotConnRep.set(readExact(ci, connRep.length));
                        co.write(postPayload); co.flush();
                    } catch (Throwable ignored) {
                    } finally {
                        cliDone.countDown();
                    }
                });
                clientThread.setDaemon(true);
                clientThread.start();

                byte[] replyBuf = new byte[256];
                replyBuf[0] = 5; replyBuf[1] = 2; // RFC 1929 auth selected
                multiStage.invoke(null, proxyClientSide, proxyUpstreamSide,
                        greetBoth, replyBuf, 2, 0, null, -1L, false);
                check(cliDone.await(3, TimeUnit.SECONDS), "Client multi-stage completes");
                check(upDone.await(3, TimeUnit.SECONDS), "Upstream multi-stage completes");
                check(Arrays.equals(authReq, upAuth.get()), "RFC 1929 auth forwarded verbatim");
                check(Arrays.equals(authRep, gotAuthRep.get()), "RFC 1929 auth reply returned verbatim");
                check(Arrays.equals(connV4, upConn.get()), "SOCKS5 CONNECT desynced & delivered verbatim");
                check(Arrays.equals(connRep, gotConnRep.get()), "SOCKS5 CONNECT reply returned verbatim");
                check(Arrays.equals(postPayload, upPost.get()), "Post-CONNECT payload desynced & delivered verbatim");
            }
        }
    }

    private static void testMultiAcceptFeedBridge() throws Exception {
        check(ColgramDohResolver.MAX_BRIDGE_ACCEPTS == 3, "HTTP CONNECT bridge allows 3 sequential accepts");
        try (ServerSocket echo = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            Thread echoThread = new Thread(() -> {
                for (int i = 0; i < 3; i++) {
                    try (Socket s = echo.accept()) {
                        s.setSoTimeout(2000);
                        int b = s.getInputStream().read();
                        if (b >= 0) {
                            s.getOutputStream().write(b);
                            s.getOutputStream().flush();
                        }
                    } catch (Throwable ignored) {
                        break;
                    }
                }
            });
            echoThread.setDaemon(true);
            echoThread.start();

            Proxy bridge = ColgramDohResolver.createProtectedConnectProxy(
                    null, Proxy.NO_PROXY, InetAddress.getByName("127.0.0.1"), 2500, 2500);
            InetSocketAddress addr = (InetSocketAddress) bridge.address();
            for (int i = 0; i < 3; i++) {
                try (Socket s = new Socket("127.0.0.1", addr.getPort())) {
                    s.setSoTimeout(2500);
                    String req = "CONNECT 127.0.0.1:" + echo.getLocalPort() + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n";
                    s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                    s.getOutputStream().flush();
                    String hdr = readHeaders(s.getInputStream());
                    check(hdr.startsWith("HTTP/1.1 200"),
                            "Bridge sequential accept #" + (i + 1) + " returned 200, got: " + hdr);
                    s.getOutputStream().write('A' + i);
                    s.getOutputStream().flush();
                    int got = s.getInputStream().read();
                    check(got == ('A' + i), "Bridge sequential accept #" + (i + 1) + " echoed payload");
                }
            }
        }
    }

    private static void testCgnatKeepalivesAndBackgroundPolicies() {
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ACTIVE),
                new int[]{28, 10, 3, 45_000}), "Cellular ACTIVE keepalive is (28, 10, 3, 45_000)");
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_ECO),
                new int[]{90, 15, 3, 45_000}), "Cellular ECO keepalive is (90, 15, 3, 45_000)");
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(true, ColgramDpiBypass.KEEPALIVE_MODE_DOZE),
                new int[]{150, 20, 3, 45_000}), "Cellular DOZE keepalive is (150, 20, 3, 45_000)");
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_ECO),
                new int[]{90, 15, 3, 45_000}), "CG65: Wi-Fi ECO keepalive is (90, 15, 3, 45_000)");
        check(Arrays.equals(ColgramDpiBypass.keepaliveParamsForMode(false, ColgramDpiBypass.KEEPALIVE_MODE_DOZE),
                new int[]{150, 20, 3, 45_000}), "CG65: Wi-Fi DOZE keepalive is (150, 20, 3, 45_000)");

        check(ColgramForegroundService.shouldKeepBackgroundAlive(true, false),
                "Human account with alwaysBackground=true keeps FGS background alive");
        check(ColgramForegroundService.shouldKeepBackgroundAlive(false, true),
                "Bot account keeps FGS background alive");
        check(!ColgramForegroundService.shouldKeepBackgroundAlive(false, false),
                "Human account with alwaysBackground=false and no bots stops heartbeat in background");

        check(ColgramProxyManager.computeLocalWatchPeriodSec(true, true) == 30L, "FG watch period = 30s");
        check(ColgramProxyManager.computeLocalWatchPeriodSec(false, true) == 60L, "BG screen-ON watch period = 60s");
        check(ColgramProxyManager.computeLocalWatchPeriodSec(false, false) == 300L, "BG screen-OFF watch period = 300s");

        // BootJobService: localHealthy MUST NOT skip recovery when !telegramConnected && alwaysBg && !throttled!
        check(!ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, true, true, false, false, false, true, true),
                "BootJobService must NOT skip when disconnected & alwaysBg=true even if localHealthy=true (screen ON)");
        check(!ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, true, true, false, false, false, false, false),
                "BootJobService must NOT skip when disconnected & alwaysBg=true even if localHealthy=true (screen OFF)");
        check(ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, true, true, true, false, false, false, false),
                "BootJobService skips cleanly when Telegram IS connected and no catalog/bot work needed");
        check(ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, true, true, false, true, false, false, false),
                "BootJobService skips cleanly under power throttling");
        check(ColgramBootJobService.shouldSkipBackgroundJob(
                        false, false, false, true, false, false, false, false, false),
                "BootJobService skips when alwaysBg=false and localHealthy=true with screen OFF");
    }

    private static byte[] readExact(InputStream in, int len) throws Exception {
        byte[] out = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(out, off, len - off);
            if (n < 0) throw new java.io.EOFException("Expected " + len + " got " + off);
            off += n;
        }
        return out;
    }

    private static String readHeaders(InputStream in) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int w = 0;
        while (baos.size() < 4096) {
            int b = in.read();
            if (b < 0) break;
            baos.write(b);
            w = (w << 8) | (b & 0xFF);
            if (w == 0x0d0a0d0a) break;
        }
        return baos.toString(StandardCharsets.US_ASCII.name());
    }
}
