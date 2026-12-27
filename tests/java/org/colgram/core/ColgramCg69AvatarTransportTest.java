package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTcpFlow;
import org.colgram.core.net.MasqueTelegramNat64;
import org.colgram.core.net.MasqueUdpSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Pure-JVM regression tests for CG69 avatar transport & recovery fixes:
 * 1) Live TL_config dynamic IPv4 media_only / CDN / IPv6 lookup in ColgramTelegramDcAddresses
 *    and MasqueUdpSession.mapTelegramIpv4ToIpv6 (preserving cold-start defaults when cleared).
 * 2) MasqueH2Carrier silent-RX watchdog firing during active unreplied DATA TX even when
 *    lastTxMs keeps advancing, while leaving idle carriers untouched until PING_INTERVAL_FG_MS.
 * 3) MasqueH2Engine.reapWedgedBulkFlowsAt reaping wedged bulk flows and closing stalled slot1
 *    without affecting healthy bulk flows or reapWedgedInteractiveFlowsAt semantics.
 */
public final class ColgramCg69AvatarTransportTest {

    private static int checks = 0;

    private ColgramCg69AvatarTransportTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg69AvatarTransportTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg69AvatarTransportTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test1DynamicDcOptionsMediaCdnAndIpv6Override();
            test2CarrierSilentRxWatchdogAndIdleBehavior();
            test3EngineReapWedgedBulkFlowsAndStalledSlot1();
            test4Cg70ProdMediaIpv6DcFilterAndPort5222();
        } finally {
            ColgramTelegramDcAddresses.clearDynamicMapForTest();
            MasqueH2Engine.resetStateForTest();
        }
        System.out.println("ColgramCg69AvatarTransportTest PASSED (" + checks + " checks)");
    }

    private static void test1DynamicDcOptionsMediaCdnAndIpv6Override() {
        ColgramTelegramDcAddresses.clearDynamicMapForTest();

        // Cold-start baseline preserved when dynamic map is empty.
        checkEq(Integer.MIN_VALUE, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(91, 108, 4, 55),
                "Dynamic IPv4 lookup must return MIN_VALUE when empty");
        check(ColgramTelegramDcAddresses.dynamicIpv6ForSignedDc(-4) == null,
                "Dynamic IPv6 lookup must return null when empty");
        byte[] coldDc4V4 = new byte[]{91, 108, 4, 55};
        byte[] expectedDc4Main = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::a");
        byte[] expectedDc4Media = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::b");
        byte[] expectedDc2Media = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f002::b");
        check(Arrays.equals(expectedDc4Main, MasqueUdpSession.mapTelegramIpv4ToIpv6(coldDc4V4)),
                "Cold-start 91.108.4.55 maps to DC4 main ::a");

        // Feed live TL_config options: media_only IPv4s, CDN inside Telegram CIDR, and primary IPv6 override.
        int[] ids = {4, 4, 2, 203, 4, 4, 1, 1};
        String[] ips = {
                "91.108.4.55",
                "149.154.166.120",
                "91.108.12.40",
                "149.154.164.77",
                "2001:67c:4e8:f004::c",
                "2001:67c:4e8:f004::d",
                "149.154.175.54",
                "2001:b28:f23d:f001::b"
        };
        boolean[] mediaOnly = {true, true, true, false, true, true, true, true};
        boolean[] cdn = {false, false, false, true, false, false, false, false};
        boolean[] ipv6 = {false, false, false, false, true, true, false, true};

        check(ColgramTelegramDcAddresses.applyDcOptions(ids, ips, mediaOnly, cdn, ipv6),
                "applyDcOptions must report changed=true");
        checkEq(-4, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(91, 108, 4, 55),
                "Live DC4 media_only IPv4 must be stored as -4");
        checkEq(-4, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(149, 154, 166, 120),
                "Live DC4 149.154.166.120 media_only IPv4 must be stored as -4");
        checkEq(-2, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(91, 108, 12, 40),
                "Live DC2 media_only IPv4 must be stored as -2");
        checkEq(0, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(149, 154, 164, 77),
                "Live CDN IPv4 must be stored as 0");

        byte[] overrideDc4Media = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::c");
        byte[] overrideDc1Media = MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f001::b");
        check(Arrays.equals(overrideDc4Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{91, 108, 4, 55})),
                "Live DC4 media_only IPv4 must map to primary live DC4 media IPv6 (not overwritten by ::d)");
        check(Arrays.equals(overrideDc4Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{(byte) 149, (byte) 154, (byte) 166, 120})),
                "Live DC4 149.154.166.120 must map to live DC4 media IPv6");
        check(Arrays.equals(expectedDc2Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{91, 108, 12, 40})),
                "Live DC2 91.108.12.40 media_only must fall back to DC2 media ::b when no live DC2 v6");
        check(Arrays.equals(overrideDc1Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{(byte) 149, (byte) 154, (byte) 175, 54})),
                "Live DC1 media_only IPv6 ::b overrides cold-start ::e");
        check(MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{(byte) 149, (byte) 154, (byte) 164, 77}) == null,
                "Live CDN IPv4 inside Telegram CIDR must return null");

        // Clear restores cold-start defaults cleanly.
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
        checkEq(Integer.MIN_VALUE, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(91, 108, 4, 55),
                "clearDynamicMapForTest must reset IPv4 table");
        check(ColgramTelegramDcAddresses.dynamicIpv6ForSignedDc(-4) == null,
                "clearDynamicMapForTest must reset IPv6 table");
        check(Arrays.equals(expectedDc4Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{(byte) 149, (byte) 154, (byte) 167, 92})),
                "After clear, cold-start DC4 media .92 maps back to ::b");
    }

    private static void test4Cg70ProdMediaIpv6DcFilterAndPort5222() {
        ColgramTelegramDcAddresses.clearDynamicMapForTest();
        byte[] prodDc1Media = MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f001::b");
        byte[] prodDc3Media = MasqueIdentityStore.parseIpv6Bytes("2001:b28:f23d:f003::b");
        check(Arrays.equals(prodDc1Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{(byte) 149, (byte) 154, (byte) 175, 54})),
                "Cold-start DC1 media .54 must map to production ::b (never test ::e)");
        check(Arrays.equals(prodDc3Media, MasqueUdpSession.mapTelegramIpv4ToIpv6(new byte[]{(byte) 149, (byte) 154, (byte) 175, 118})),
                "Cold-start DC3 media .118 must map to production ::b (never test ::e)");

        // Filtered applyDcOptions rejects tcpo_only, non-443, and ::e test-backend IPv6s for primary IPv6,
        // while keeping IPv4 media_only classification intact.
        int[] ids = {4, 4, 4, 4, 3};
        String[] ips = {
                "2001:67c:4e8:f004::e",
                "2001:67c:4e8:f004::d",
                "2001:67c:4e8:f004::c",
                "2001:67c:4e8:f004::b",
                "149.154.175.119"
        };
        boolean[] mediaOnly = {true, true, true, true, true};
        boolean[] cdn = {false, false, false, false, false};
        boolean[] ipv6 = {true, true, true, true, false};
        boolean[] tcpoOnly = {false, true, false, false, true};
        int[] ports = {443, 443, 5222, 443, 443};

        check(ColgramTelegramDcAddresses.applyDcOptions(ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports),
                "Filtered applyDcOptions must report changed=true");
        byte[] expectedDc4Prod = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::b");
        check(Arrays.equals(expectedDc4Prod, ColgramTelegramDcAddresses.dynamicIpv6ForSignedDc(-4)),
                "Primary DC4 media IPv6 must skip ::e, tcpo_only, and port!=443 and pick ::b");
        checkEq(-3, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(149, 154, 175, 119),
                "tcpo_only IPv4 media_only entry must still classify in DYNAMIC_IPV4_SIGNED_DC");

        // All Telegram DC1..DC5 IPv6s rewrite :5222 -> :443; non-Telegram IPv6 stays :5222.
        String[] dcs = {
                "2001:b28:f23d:f001::a",
                "2001:67c:4e8:f002::a",
                "2001:b28:f23d:f003::a",
                "2001:67c:4e8:f004::a",
                "2001:b28:f23f:f005::a"
        };
        for (String dc : dcs) {
            byte[] ip = MasqueIdentityStore.parseIpv6Bytes(dc);
            checkEq(443, MasqueTelegramNat64.normalizeTelegramDstPort(ip, 5222),
                    "MasqueTelegramNat64 must normalize :5222 -> 443 for " + dc);
            checkEq(443, MasqueH2Engine.normalizeSocksTargetPort(ip, 5222),
                    "MasqueH2Engine must normalize :5222 -> 443 for " + dc);
        }
        byte[] nonTg = MasqueIdentityStore.parseIpv6Bytes("2606:4700:4700::1111");
        checkEq(5222, MasqueTelegramNat64.normalizeTelegramDstPort(nonTg, 5222),
                "MasqueTelegramNat64 must leave non-Telegram IPv6 :5222 untouched");
        checkEq(5222, MasqueH2Engine.normalizeSocksTargetPort(nonTg, 5222),
                "MasqueH2Engine must leave non-Telegram IPv6 :5222 untouched");
    }

    private static void test2CarrierSilentRxWatchdogAndIdleBehavior() throws Exception {
        PipedOutputStream peerOut = new PipedOutputStream();
        PipedInputStream carrierIn = new PipedInputStream(peerOut, 8_192);
        CountDownLatch closed = new CountDownLatch(1);
        MasqueH2Carrier carrier = MasqueH2Carrier.openStreamsForTest(
                carrierIn, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override
                    public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        closed.countDown();
                    }
                }, false, 0L);

        try {
            // Send 1 H2 SETTINGS frame so carrier is NOT in zero-RX blackhole mode.
            peerOut.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
            peerOut.flush();
            long deadline = System.currentTimeMillis() + 1_500L;
            while (!carrier.hasPostOpenRx() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            check(carrier.hasPostOpenRx(), "Carrier must observe inbound SETTINGS frame");

            Method markUnreplied = MasqueH2Carrier.class.getDeclaredMethod("markUnrepliedTxSinceForTest", long.class);
            markUnreplied.setAccessible(true);
            Method getUnreplied = MasqueH2Carrier.class.getDeclaredMethod("getUnrepliedTxSinceMs");
            getUnreplied.setAccessible(true);
            Method nextDelayM = MasqueH2Carrier.class.getDeclaredMethod("nextWatchdogDelayMs", long.class, boolean.class, boolean.class);
            nextDelayM.setAccessible(true);
            Field lastTxF = MasqueH2Carrier.class.getDeclaredField("lastTxMs");
            lastTxF.setAccessible(true);

            long t0 = carrier.getLastRxMs();
            checkEq(0L, ((Long) getUnreplied.invoke(carrier)).longValue(),
                    "Control-only inbound frame keeps unrepliedTxSinceMs at 0");

            // Idle carrier with unrepliedTxSinceMs == 0 must NOT send PING before PING_INTERVAL_FG_MS.
            carrier.checkWatchdog(t0 + 20_000L, true, true, true);
            check(!carrier.hasPendingPing(), "Idle carrier must not send PING at +20s");

            // Arm unrepliedTxSinceMs = t0, keep advancing lastTxMs as if TX retries are ongoing.
            markUnreplied.invoke(carrier, t0);
            long probeAt = t0 + Math.max(0L, MasqueH2Carrier.ACTIVE_RX_SILENCE_PING_MS - 1_500L);
            lastTxF.setLong(carrier, t0 + MasqueH2Carrier.ACTIVE_RX_SILENCE_PING_MS - 100L);
            long remBefore = ((Long) nextDelayM.invoke(carrier, probeAt, true, true)).longValue();
            check(remBefore <= 1_600L && remBefore >= 1_400L,
                    "nextWatchdogDelayMs must track ACTIVE_RX_SILENCE_PING_MS (~1500ms left), got=" + remBefore);

            carrier.checkWatchdog(t0 + MasqueH2Carrier.ACTIVE_RX_SILENCE_PING_MS - 1L, true, true, true);
            check(!carrier.hasPendingPing(), "Must not send silent-RX PING before threshold");

            carrier.checkWatchdog(t0 + MasqueH2Carrier.ACTIVE_RX_SILENCE_PING_MS, true, true, true);
            check(carrier.hasPendingPing(),
                    "Must send PING at ACTIVE_RX_SILENCE_PING_MS even when lastTxMs kept advancing");
        } finally {
            carrier.close("test-replace");
            closed.await(1_000L, TimeUnit.MILLISECONDS);
            try { peerOut.close(); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("unchecked")
    private static void test3EngineReapWedgedBulkFlowsAndStalledSlot1() throws Exception {
        MasqueH2Engine.resetStateForTest();
        try (DummyH2Pair srv0 = new DummyH2Pair(); DummyH2Pair srv1 = new DummyH2Pair()) {
            MasqueH2Carrier c0 = MasqueH2Carrier.openLoopbackForTest(srv0.client, MasqueH2Engine.getPacketHandler());
            MasqueH2Carrier c1 = MasqueH2Carrier.openLoopbackForTest(srv1.client, MasqueH2Engine.getPacketHandler());
            MasqueH2Engine.injectCarrierForTest(0, c0);
            MasqueH2Engine.injectCarrierForTest(1, c1);

            Field tcpFlowsF = MasqueH2Engine.class.getDeclaredField("tcpFlows");
            tcpFlowsF.setAccessible(true);
            Map<MasqueTcpFlow.FlowKey, MasqueTcpFlow> flows =
                    (Map<MasqueTcpFlow.FlowKey, MasqueTcpFlow>) tcpFlowsF.get(MasqueH2Engine.getInstance());

            byte[] src = new byte[]{(byte) 172, 16, 0, 2};
            byte[] dst = new byte[]{(byte) 149, (byte) 154, (byte) 167, 92};
            MasqueTcpFlow wedgedBulk1 = new MasqueTcpFlow(c1, src, dst, 51_001, 443, true, null);
            MasqueTcpFlow wedgedBulk2 = new MasqueTcpFlow(c1, src, dst, 51_002, 443, true, null);
            MasqueTcpFlow healthyBulk0 = new MasqueTcpFlow(c0, src, dst, 51_003, 443, true, null);

            long baseMs = 1_000_000L;
            armFlow(wedgedBulk1, baseMs);
            armFlow(wedgedBulk2, baseMs);
            armFlow(healthyBulk0, baseMs + 18_000L);
            flows.put(wedgedBulk1.getFlowKeyObj(), wedgedBulk1);
            flows.put(wedgedBulk2.getFlowKeyObj(), wedgedBulk2);
            flows.put(healthyBulk0.getFlowKeyObj(), healthyBulk0);

            // Confirm reapWedgedInteractiveFlowsAt still skips bulk flows.
            Method reapIntM = MasqueH2Engine.class.getDeclaredMethod("reapWedgedInteractiveFlowsAt", long.class, long.class);
            reapIntM.setAccessible(true);
            int intReaped = ((Integer) reapIntM.invoke(MasqueH2Engine.getInstance(), baseMs + 25_000L, 20_000L)).intValue();
            checkEq(0, intReaped, "reapWedgedInteractiveFlowsAt must NOT reap bulk flows");

            // Now reapWedgedBulkFlowsAt reaps ONLY the two wedged bulk flows on slot1 and closes stalled slot1.
            Method reapBulkM = MasqueH2Engine.class.getDeclaredMethod("reapWedgedBulkFlowsAt", long.class, long.class);
            reapBulkM.setAccessible(true);
            int bulkReaped = ((Integer) reapBulkM.invoke(MasqueH2Engine.getInstance(), baseMs + 25_000L, 20_000L)).intValue();
            checkEq(2, bulkReaped, "reapWedgedBulkFlowsAt must reap both wedged bulk flows on slot1");
            check(!wedgedBulk1.isOpen() && !wedgedBulk2.isOpen(), "Wedged bulk flows must be closed");
            check(healthyBulk0.isOpen(), "Healthy bulk flow on slot0 must remain open");
            check(c0.isOpen(), "Healthy slot0 carrier must remain open");
            check(!c1.isOpen(), "Stalled slot1 carrier with zero healthy flows must be closed");
            check("bulk-carrier-stalled".equals(c1.getCloseReason()),
                    "Stalled slot1 close reason must be bulk-carrier-stalled, got=" + c1.getCloseReason());
        }
    }

    private static void armFlow(MasqueTcpFlow f, long pendingSinceMs) throws Exception {
        Field synAckedF = MasqueTcpFlow.class.getDeclaredField("synAcked");
        synAckedF.setAccessible(true);
        synAckedF.setBoolean(f, true);
        Field txF = MasqueTcpFlow.class.getDeclaredField("totalTxBytes");
        txF.setAccessible(true);
        txF.setLong(f, 512L);
        Field pendF = MasqueTcpFlow.class.getDeclaredField("pendingReplySinceMs");
        pendF.setAccessible(true);
        pendF.setLong(f, pendingSinceMs);
    }

    private static final class DummyH2Pair implements AutoCloseable {
        final ServerSocket ss;
        final Socket client;
        final Socket server;

        DummyH2Pair() throws IOException {
            this.ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            this.client = new Socket();
            final IOException[] err = new IOException[1];
            final Socket[] accepted = new Socket[1];
            Thread accept = new Thread(() -> {
                try {
                    Socket s = ss.accept();
                    accepted[0] = s;
                    byte[] pref = new byte[24];
                    int got = 0;
                    while (got < 24) {
                        int n = s.getInputStream().read(pref, got, 24 - got);
                        if (n < 0) break;
                        got += n;
                    }
                    // SETTINGS (empty)
                    s.getOutputStream().write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
                    // HEADERS on stream 1: indexed :status: 200 (0x88), END_HEADERS (0x4)
                    s.getOutputStream().write(new byte[]{0, 0, 1, 0x1, 0x4, 0, 0, 0, 1, (byte) 0x88});
                    s.getOutputStream().flush();
                } catch (IOException ex) {
                    err[0] = ex;
                }
            }, "cg69-dummy-h2");
            accept.setDaemon(true);
            accept.start();
            this.client.connect(ss.getLocalSocketAddress(), 2_000);
            try {
                accept.join(2_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (err[0] != null) throw err[0];
            this.server = accepted[0];
        }

        @Override
        public void close() {
            try { client.close(); } catch (Throwable ignored) {}
            try { if (server != null) server.close(); } catch (Throwable ignored) {}
            try { ss.close(); } catch (Throwable ignored) {}
        }
    }
}
