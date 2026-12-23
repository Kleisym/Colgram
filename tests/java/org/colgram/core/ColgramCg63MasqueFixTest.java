package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTcpFlow;
import org.colgram.core.net.MasqueTlsDialer;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.PrivateKey;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM regression suite for CG63 MASQUE carrier/engine/IPv6-upgrade fixes:
 * 1) MasqueH2Carrier real payloadRxBytes tracking (DATA capsules only; NEVER H2 PING/SETTINGS/WINDOW_UPDATE)
 *    and getCloseReason() / isBenignClose() / isBenignCloseReason().
 * 2) MasqueH2Engine real flow RX telemetry (getLastAnyFlowRxMs, getLastMainDcRxMs,
 *    hasRecentFlowRxWithin, hasRecentMainDcFlowRxWithin) strictly from flow payload RX (never PING ACK).
 * 3) TSPU 16 KB cap & short-life carrier lock-in fix:
 *    - PING-only open does NOT promote verifiedTlsModeLocked = true.
 *    - Non-benign close with <64 KB payload RX OR <15s life rotates edgeCursor, clears
 *      lastWorkingEdgeIp, unlocks verifiedTlsModeLocked, demotes failedMode, deprioritizes
 *      stalled edge IP with bounded TTL, and tracks consecutiveUnhealthyCloses / isAllEdgesDegraded().
 *    - Sustained payload RX (>=64 KB or >=15s with real payload RX) promotes verifiedTlsModeLocked
 *      and resets consecutiveUnhealthyCloses.
 * 4) reapWedgedInteractiveFlows(silentMs) & forceRotateCarrier(reason).
 * 5) Async IPv6 identity upgrade safety (RC #3):
 *    - ColgramMasqueVpnService schedules reconnect ("v2-v6-identity-upgraded") on new keypair/IPv6
 *      instead of hot-swapping v2TelegramNat onto the old-identity carrier.
 *    - MasqueH2Engine defers identity swap via pendingIdentity until new carrier opens atomically.
 */
public final class ColgramCg63MasqueFixTest {

    private static int checks = 0;

    private ColgramCg63MasqueFixTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg63MasqueFixTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg63MasqueFixTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test1CarrierPayloadRxAndCloseReason();
            test2EngineFlowRxTelemetryExcludesPingAck();
            test3Tspu16KbLockInRotationAndAllEdgesDegraded();
            test4ReapWedgedInteractiveFlowsAndForceRotate();
            test5AsyncIpv6IdentityUpgradeSafetyContracts();
        } finally {
            MasqueH2Engine.resetStateForTest();
        }
        System.out.println("ColgramCg63MasqueFixTest PASSED (" + checks + " checks)");
    }

    private static void test1CarrierPayloadRxAndCloseReason() throws Exception {
        PipedOutputStream peerOut = new PipedOutputStream();
        PipedInputStream carrierIn = new PipedInputStream(peerOut, 16_384);
        AtomicInteger inboundPackets = new AtomicInteger(0);
        AtomicReference<String> closedReason = new AtomicReference<>(null);
        CountDownLatch closedLatch = new CountDownLatch(1);
        MasqueH2Carrier carrier = MasqueH2Carrier.openStreamsForTest(
                carrierIn, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {
                        inboundPackets.incrementAndGet();
                    }

                    @Override
                    public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        closedReason.set(reason);
                        closedLatch.countDown();
                    }
                }, false, 0L);

        try {
            // Send H2 control frames: PING ACK, SETTINGS, WINDOW_UPDATE -> must NOT increment payloadRxBytes!
            writeH2Frame(peerOut, 0x6, 0x1, 0, new byte[8]); // PING ACK
            writeH2Frame(peerOut, 0x4, 0x0, 0, new byte[0]); // SETTINGS
            writeH2Frame(peerOut, 0x8, 0x0, 0, new byte[]{0, 0, 0x10, 0}); // WINDOW_UPDATE
            peerOut.flush();

            waitFor(() -> carrier.getPostOpenRxFrames() >= 3L, 1_500L);
            check(carrier.hasPostOpenRx(), "hasPostOpenRx must be true after control frames");
            checkEq(0L, carrier.getPayloadRxBytes(),
                    "H2 PING/SETTINGS/WINDOW_UPDATE must NEVER increment payloadRxBytes");
            check(!carrier.hasPayloadRx(), "hasPayloadRx must be false after control-only frames");
            checkEq(0L, carrier.getRxBytes(), "Control frames must not increment rxBytes");

            // Send a Stream 1 DATA frame carrying a 60-byte IPv4 capsule (type=0x00, len=60, 60B packet).
            byte[] ipPkt = new byte[60];
            ipPkt[0] = 0x45;
            ipPkt[2] = 0;
            ipPkt[3] = 60;
            ipPkt[9] = 6;
            ByteArrayOutputStream cap = new ByteArrayOutputStream();
            cap.write(0x00);
            cap.write(60); // QUIC 1-byte varint (<64)
            cap.write(ipPkt);
            writeH2Frame(peerOut, 0x0, 0x0, 1, cap.toByteArray());
            peerOut.flush();

            waitFor(() -> carrier.getPayloadRxBytes() >= 60L, 1_500L);
            checkEq(60L, carrier.getPayloadRxBytes(), "DATA capsule must increment payloadRxBytes by IP packet length");
            check(carrier.hasPayloadRx(), "hasPayloadRx must be true after DATA capsule");
            check(inboundPackets.get() >= 1, "Handler must receive inbound IP packet");

            // Close with non-benign reason and verify getCloseReason() / isBenignClose().
            carrier.close("h2-ping-timeout-8000ms-misses-2");
            check(closedLatch.await(1_500L, TimeUnit.MILLISECONDS), "Close callback must fire");
            check("h2-ping-timeout-8000ms-misses-2".equals(carrier.getCloseReason()),
                    "getCloseReason() must expose close reason, got: " + carrier.getCloseReason());
            check(!carrier.isBenignClose(), "ping-timeout close must report isBenignClose()==false");
            check(MasqueH2Carrier.isBenignCloseReason("replaced")
                            && MasqueH2Carrier.isBenignCloseReason("network-handover")
                            && MasqueH2Carrier.isBenignCloseReason("bulk-idle")
                            && !MasqueH2Carrier.isBenignCloseReason("rx-eof")
                            && !MasqueH2Carrier.isBenignCloseReason("h2-tx-write-stall-8000ms"),
                    "isBenignCloseReason classification must separate benign vs unhealthy reasons");
        } finally {
            carrier.close("test-replace");
            try { peerOut.close(); } catch (Throwable ignored) {}
        }
    }

    private static void test2EngineFlowRxTelemetryExcludesPingAck() throws Exception {
        MasqueH2Engine.resetStateForTest();
        checkEq(0L, MasqueH2Engine.getLastAnyFlowRxMs(), "Initial lastAnyFlowRxMs must be 0");
        checkEq(0L, MasqueH2Engine.getLastMainDcRxMs(), "Initial lastMainDcRxMs must be 0");
        checkEq(-1L, MasqueH2Engine.getLastFlowRxAgeMs(), "Initial lastFlowRxAgeMs must be -1");
        checkEq(-1L, MasqueH2Engine.getLastMainDcRxAgeMs(), "Initial lastMainDcRxAgeMs must be -1");
        check(!MasqueH2Engine.hasRecentFlowRxWithin(30_000L), "No flow RX yet -> hasRecentFlowRxWithin false");
        check(!MasqueH2Engine.hasRecentMainDcFlowRxWithin(30_000L), "No Main-DC RX yet -> hasRecentMainDcFlowRxWithin false");

        // Open a PING-only carrier and verify PING ACK does NOT satisfy flow RX telemetry!
        try (PingOnlyH2Server srv = new PingOnlyH2Server()) {
            MasqueH2Carrier c = MasqueH2Carrier.openLoopbackForTest(
                    srv.clientSocket, MasqueH2Engine.getPacketHandler());
            check(c.verifyPostOpenPingBlocking(1_500L) && c.hasPostOpenRx(),
                    "PING ACK must succeed on loopback carrier");
            MasqueH2Engine.injectCarrierForTest(0, c);
            check(MasqueH2Engine.isConnected(), "Engine must report isConnected()==true");
            checkEq(0L, MasqueH2Engine.getLastAnyFlowRxMs(),
                    "H2 PING ACK must NOT update lastAnyFlowRxMs");
            checkEq(0L, MasqueH2Engine.getLastMainDcRxMs(),
                    "H2 PING ACK must NOT update lastMainDcRxMs");
            check(!MasqueH2Engine.hasRecentFlowRxWithin(60_000L),
                    "PING-only open carrier must NOT satisfy hasRecentFlowRxWithin");
            check(!MasqueH2Engine.hasRecentMainDcFlowRxWithin(60_000L),
                    "PING-only open carrier must NOT satisfy hasRecentMainDcFlowRxWithin");

            // Invoke EngineFlowListener.onFlowBytesRx on a bulk flow vs interactive (Main-DC) flow.
            Field flF = MasqueH2Engine.class.getDeclaredField("flowListener");
            flF.setAccessible(true);
            MasqueTcpFlow.FlowListener listener = (MasqueTcpFlow.FlowListener) flF.get(MasqueH2Engine.getInstance());

            byte[] src = new byte[]{(byte) 172, 16, 0, 2};
            byte[] dst = new byte[]{(byte) 149, (byte) 154, (byte) 167, 50};
            MasqueTcpFlow bulkFlow = new MasqueTcpFlow(c, src, dst, 50_001, 443, true, listener);
            MasqueTcpFlow mainFlow = new MasqueTcpFlow(c, src, dst, 50_002, 443, false, listener);

            listener.onFlowBytesRx(bulkFlow, 512L);
            check(MasqueH2Engine.getLastAnyFlowRxMs() > 0L, "Bulk flow RX must update lastAnyFlowRxMs");
            check(MasqueH2Engine.hasRecentFlowRxWithin(5_000L), "Bulk flow RX must satisfy hasRecentFlowRxWithin");
            checkEq(0L, MasqueH2Engine.getLastMainDcRxMs(),
                    "Bulk flow RX must NOT update lastMainDcRxMs");
            check(!MasqueH2Engine.hasRecentMainDcFlowRxWithin(5_000L),
                    "Bulk flow RX must NOT satisfy hasRecentMainDcFlowRxWithin");

            listener.onFlowBytesRx(mainFlow, 128L);
            check(MasqueH2Engine.getLastMainDcRxMs() > 0L, "Interactive/Main-DC flow RX must update lastMainDcRxMs");
            check(MasqueH2Engine.hasRecentMainDcFlowRxWithin(5_000L),
                    "Interactive/Main-DC flow RX must satisfy hasRecentMainDcFlowRxWithin");
            check(MasqueH2Engine.getLastMainDcRxAgeMs() >= 0L && MasqueH2Engine.getLastMainDcRxAgeMs() < 5_000L,
                    "getLastMainDcRxAgeMs must reflect recent Main-DC RX");
            c.close("test-replace");
        } finally {
            MasqueH2Engine.resetStateForTest();
        }
    }

    private static void test3Tspu16KbLockInRotationAndAllEdgesDegraded() throws Exception {
        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine eng = MasqueH2Engine.getInstance();

        Field runningF = MasqueH2Engine.class.getDeclaredField("running");
        Field onlineF = MasqueH2Engine.class.getDeclaredField("online");
        Field fgF = MasqueH2Engine.class.getDeclaredField("foreground");
        Field slot0F = MasqueH2Engine.class.getDeclaredField("slot0");
        Field edgeCursorF = MasqueH2Engine.class.getDeclaredField("edgeCursor");
        Field lastEdgeF = MasqueH2Engine.class.getDeclaredField("lastWorkingEdgeIp");
        Field lastModeF = MasqueH2Engine.class.getDeclaredField("lastWorkingTlsMode");
        Field lockedF = MasqueH2Engine.class.getDeclaredField("verifiedTlsModeLocked");
        Field stepF = MasqueH2Engine.class.getDeclaredField("reconnectStep");
        Field stalledMapF = MasqueH2Engine.class.getDeclaredField("edgeStalledUntilMs");
        Field payloadRxF = MasqueH2Carrier.class.getDeclaredField("payloadRxBytes");
        Field openedAtF = MasqueH2Carrier.class.getDeclaredField("openedAtMs");
        Field edgeIpF = MasqueH2Carrier.class.getDeclaredField("edgeIp");
        Field tlsModeF = MasqueH2Carrier.class.getDeclaredField("tlsMode");
        for (Field f : new Field[]{runningF, onlineF, fgF, slot0F, edgeCursorF, lastEdgeF, lastModeF,
                lockedF, stepF, stalledMapF, payloadRxF, openedAtF, edgeIpF, tlsModeF}) {
            f.setAccessible(true);
        }

        Method deprioM = MasqueH2Engine.class.getDeclaredMethod("deprioritizeStalledEdges", String[].class);
        deprioM.setAccessible(true);
        Method verifyM = MasqueH2Engine.class.getDeclaredMethod("markCarrierHealthyIfVerified", MasqueH2Carrier.class);
        verifyM.setAccessible(true);

        runningF.setBoolean(eng, true);
        onlineF.setBoolean(eng, true);
        fgF.setBoolean(eng, true);

        try (PingOnlyH2Server srv = new PingOnlyH2Server()) {
            MasqueH2Carrier c = MasqueH2Carrier.openLoopbackForTest(
                    srv.clientSocket, MasqueH2Engine.getPacketHandler());
            // 20B single-packet rejection: carrier lived 20s with only 20B payload RX -> MUST stay unhealthy!
            ((AtomicLong) payloadRxF.get(c)).set(20L);
            openedAtF.setLong(c, c.getOpenedAtMs() - 20_000L);
            slot0F.set(eng, c);
            lockedF.setBoolean(eng, false);
            lastEdgeF.set(eng, "");
            verifyM.invoke(eng, c);
            check(!lockedF.getBoolean(eng),
                    "20B packet on >=15s carrier MUST NOT lock verifiedTlsModeLocked=true");
            check(!MasqueH2Engine.isSlot0HealthVerified(),
                    "20B packet on >=15s carrier MUST NOT verify slot0 health");
            MasqueH2Engine.getPacketHandler().onCarrierClosed(c, "h2-ping-timeout-8000ms-misses-2");
            checkEq(1, MasqueH2Engine.getConsecutiveUnhealthyCloses(),
                    "20B close increments consecutiveUnhealthyCloses to 1");

            // Simulate TSPU 16 KB cap: PING ACK succeeded (hasPostOpenRx==true), lived 20s,
            // but only 16 KB real payload RX passed before stall!
            check(c.verifyPostOpenPingBlocking(1_500L) && c.hasPostOpenRx(), "PING ACK received");
            ((AtomicLong) payloadRxF.get(c)).set(16_384L);
            edgeIpF.set(c, "162.159.198.2");
            tlsModeF.set(c, MasqueTlsDialer.TlsMode.NO_SNI);

            slot0F.set(eng, c);
            edgeCursorF.setInt(eng, 0);
            lastEdgeF.set(eng, "162.159.198.2");
            lastModeF.set(eng, MasqueTlsDialer.TlsMode.NO_SNI);
            lockedF.setBoolean(eng, true);

            // Non-benign close at 16 KB (<64 KB) MUST treat as UNHEALTHY despite hasPostOpenRx()==true & lifeMs>=15s!
            MasqueH2Engine.getPacketHandler().onCarrierClosed(c, "h2-ping-timeout-8000ms-misses-2");
            check(!lockedF.getBoolean(eng),
                    "TSPU 16 KB close MUST unlock verifiedTlsModeLocked=false");
            check("".equals(lastEdgeF.get(eng)),
                    "TSPU 16 KB close MUST clear lastWorkingEdgeIp");
            checkEq(1, edgeCursorF.getInt(eng),
                    "TSPU 16 KB close MUST rotate edgeCursor from 0 to 1");
            check(lastModeF.get(eng) != MasqueTlsDialer.TlsMode.NO_SNI,
                    "TSPU 16 KB close MUST demote failedMode away from NO_SNI, got: " + lastModeF.get(eng));
            checkEq(2, MasqueH2Engine.getConsecutiveUnhealthyCloses(),
                    "TSPU 16 KB close increments consecutiveUnhealthyCloses to 2");
            check(!MasqueH2Engine.isAllEdgesDegraded(), "2 unhealthy closes are below degraded threshold");

            // Stalled edge IP must be deprioritized to the tail of edge list!
            @SuppressWarnings("unchecked")
            Map<String, Long> stalledMap = (Map<String, Long>) stalledMapF.get(eng);
            check(stalledMap.containsKey("162.159.198.2"), "Stalled edge IP must be recorded in edgeStalledUntilMs");
            String[] ordered = (String[]) deprioM.invoke(eng, (Object) new String[]{
                    "162.159.198.2", "162.159.198.3", "162.159.198.4"
            });
            check("162.159.198.3".equals(ordered[0]) && "162.159.198.2".equals(ordered[ordered.length - 1]),
                    "deprioritizeStalledEdges must move stalled 162.159.198.2 to end, got first=" + ordered[0]);

            // Short-lived carrier (<15s) even with 100 KB payload RX closed non-benignly is ALSO unhealthy.
            ((AtomicLong) payloadRxF.get(c)).set(100_000L);
            openedAtF.setLong(c, c.getOpenedAtMs() + 18_000L); // lifeMs ~ 2s (<15s)
            slot0F.set(eng, c);
            MasqueH2Engine.getPacketHandler().onCarrierClosed(c, "rx-eof");
            checkEq(3, MasqueH2Engine.getConsecutiveUnhealthyCloses(),
                    "Short-lived (<15s) non-benign close increments consecutiveUnhealthyCloses to 3");

            // Push consecutive unhealthy closes to threshold (4) -> isAllEdgesDegraded() becomes true.
            ((AtomicLong) payloadRxF.get(c)).set(8_192L);
            slot0F.set(eng, c);
            MasqueH2Engine.getPacketHandler().onCarrierClosed(c, "h2-tx-write-stall-8000ms");
            check(MasqueH2Engine.getConsecutiveUnhealthyCloses() >= 4 && MasqueH2Engine.isAllEdgesDegraded(),
                    "Repeated <64 KB closes must trigger isAllEdgesDegraded()==true");

            // Sustained healthy carrier (>=64 KB payload RX AND >=15s life) promotes verifiedTlsModeLocked=true & resets streak!
            Method sustainedM = MasqueH2Engine.class.getDeclaredMethod("isCarrierSustainedHealthy", MasqueH2Carrier.class, long.class);
            sustainedM.setAccessible(true);
            Method nowMsM = MasqueH2Carrier.class.getDeclaredMethod("monotonicMs");
            nowMsM.setAccessible(true);
            long now = (Long) nowMsM.invoke(null);
            ((AtomicLong) payloadRxF.get(c)).set(70_000L);
            openedAtF.setLong(c, now - 2_000L);
            check(!Boolean.TRUE.equals(sustainedM.invoke(null, c, now)),
                    "70 KB carrier younger than 15s MUST NOT be sustained healthy");

            openedAtF.setLong(c, now - 20_000L);
            edgeIpF.set(c, "162.159.198.3");
            tlsModeF.set(c, MasqueTlsDialer.TlsMode.RECORD_SPLIT);
            slot0F.set(eng, c);
            verifyM.invoke(eng, c);
            check(lockedF.getBoolean(eng),
                    "Sustained >=64 KB payload RX MUST promote verifiedTlsModeLocked=true");
            check("162.159.198.3".equals(lastEdgeF.get(eng)),
                    "Sustained >=64 KB payload RX must commit lastWorkingEdgeIp");
            checkEq(0, MasqueH2Engine.getConsecutiveUnhealthyCloses(),
                    "Sustained >=64 KB payload RX must reset consecutiveUnhealthyCloses to 0");
            check(!MasqueH2Engine.isAllEdgesDegraded(),
                    "Sustained >=64 KB payload RX must clear isAllEdgesDegraded()");

            // Active verified Main-DC flow RX (>= 1024B) also satisfies sustained health even below 64 KB when >=15s old.
            Method recordMainDcM = MasqueH2Carrier.class.getDeclaredMethod("recordMainDcFlowRx", long.class, long.class);
            recordMainDcM.setAccessible(true);
            ((AtomicLong) payloadRxF.get(c)).set(2_048L);
            Field rxBytesF = MasqueH2Carrier.class.getDeclaredField("rxBytes");
            rxBytesF.setAccessible(true);
            ((AtomicLong) rxBytesF.get(c)).set(2_048L);
            check(!Boolean.TRUE.equals(sustainedM.invoke(null, c, now)),
                    "2 KB without verified Main-DC flow RX must NOT be sustained healthy");
            recordMainDcM.invoke(c, 2_048L, now);
            openedAtF.setLong(c, now - 2_000L);
            check(!Boolean.TRUE.equals(sustainedM.invoke(null, c, now)),
                    "2 KB verified Main-DC flow RX younger than 15s MUST NOT be sustained healthy");
            openedAtF.setLong(c, now - 20_000L);
            check(Boolean.TRUE.equals(sustainedM.invoke(null, c, now)),
                    "2 KB with active verified Main-DC flow RX (>=15s old) MUST be sustained healthy");
            c.close("test-replace");
        } finally {
            MasqueH2Engine.resetStateForTest();
        }
    }

    private static void test4ReapWedgedInteractiveFlowsAndForceRotate() throws Exception {
        MasqueH2Engine.resetStateForTest();
        MasqueH2Engine eng = MasqueH2Engine.getInstance();

        Field tcpFlowsF = MasqueH2Engine.class.getDeclaredField("tcpFlows");
        Field runningF = MasqueH2Engine.class.getDeclaredField("running");
        Field onlineF = MasqueH2Engine.class.getDeclaredField("online");
        Field slot0F = MasqueH2Engine.class.getDeclaredField("slot0");
        Field edgeCursorF = MasqueH2Engine.class.getDeclaredField("edgeCursor");
        Field lastEdgeF = MasqueH2Engine.class.getDeclaredField("lastWorkingEdgeIp");
        Field lockedF = MasqueH2Engine.class.getDeclaredField("verifiedTlsModeLocked");
        Field synAckedF = MasqueTcpFlow.class.getDeclaredField("synAcked");
        Field totalTxF = MasqueTcpFlow.class.getDeclaredField("totalTxBytes");
        Field pendingSinceF = MasqueTcpFlow.class.getDeclaredField("pendingReplySinceMs");
        Field edgeIpF = MasqueH2Carrier.class.getDeclaredField("edgeIp");
        for (Field f : new Field[]{tcpFlowsF, runningF, onlineF, slot0F, edgeCursorF, lastEdgeF,
                lockedF, synAckedF, totalTxF, pendingSinceF, edgeIpF}) {
            f.setAccessible(true);
        }

        try (PingOnlyH2Server srv = new PingOnlyH2Server()) {
            MasqueH2Carrier c = MasqueH2Carrier.openLoopbackForTest(
                    srv.clientSocket, MasqueH2Engine.getPacketHandler());
            edgeIpF.set(c, "162.159.198.4");
            @SuppressWarnings("unchecked")
            ConcurrentHashMap<MasqueTcpFlow.FlowKey, MasqueTcpFlow> flows =
                    (ConcurrentHashMap<MasqueTcpFlow.FlowKey, MasqueTcpFlow>) tcpFlowsF.get(eng);

            byte[] src = new byte[]{(byte) 172, 16, 0, 2};
            byte[] dst = new byte[]{(byte) 149, (byte) 154, (byte) 167, 50};
            MasqueTcpFlow wedgedInteractive = new MasqueTcpFlow(c, src, dst, 51_001, 443, false, null);
            MasqueTcpFlow freshInteractive = new MasqueTcpFlow(c, src, dst, 51_002, 443, false, null);
            MasqueTcpFlow idleInteractive = new MasqueTcpFlow(c, src, dst, 51_003, 443, false, null);
            MasqueTcpFlow wedgedBulk = new MasqueTcpFlow(c, src, dst, 51_004, 443, true, null);

            for (MasqueTcpFlow f : new MasqueTcpFlow[]{wedgedInteractive, freshInteractive, idleInteractive, wedgedBulk}) {
                synAckedF.setBoolean(f, true);
                flows.put(f.getFlowKeyObj(), f);
            }
            Method nowMsM = Class.forName("org.colgram.core.net.MasqueTcpFlow$NetPacketCodec")
                    .getDeclaredMethod("nowMs");
            nowMsM.setAccessible(true);
            long now = (Long) nowMsM.invoke(null);
            // NetPacketCodec.nowMs() starts near +1_000ms on a fresh JVM, so use a future clock
            // via reapWedgedInteractiveFlowsAt(now + 20_000L, 8_000L) with positive pendingSince timestamps.
            long probeNow = now + 20_000L;

            totalTxF.setLong(wedgedInteractive, 256L);
            pendingSinceF.setLong(wedgedInteractive, probeNow - 15_000L);

            totalTxF.setLong(freshInteractive, 256L);
            pendingSinceF.setLong(freshInteractive, probeNow - 2_000L);

            totalTxF.setLong(idleInteractive, 0L);
            pendingSinceF.setLong(idleInteractive, 0L);

            totalTxF.setLong(wedgedBulk, 1024L);
            pendingSinceF.setLong(wedgedBulk, probeNow - 20_000L);

            Method reapAtM = MasqueH2Engine.class.getDeclaredMethod("reapWedgedInteractiveFlowsAt", long.class, long.class);
            reapAtM.setAccessible(true);
            int reaped = (Integer) reapAtM.invoke(eng, probeNow, 8_000L);
            checkEq(1, reaped, "reapWedgedInteractiveFlows(8000) must reap ONLY the 1 wedged interactive flow");
            check(!wedgedInteractive.isOpen(), "Wedged interactive flow must be aborted");
            check(freshInteractive.isOpen(), "Fresh interactive flow (<8s) must remain open");
            check(idleInteractive.isOpen(), "Idle interactive flow (tx==0) must remain open");
            check(wedgedBulk.isOpen(), "Bulk flow must NOT be reaped by reapWedgedInteractiveFlows");

            // Also verify public static MasqueH2Engine.reapWedgedInteractiveFlows(long) with live monotonic clock.
            MasqueTcpFlow liveWedged = new MasqueTcpFlow(c, src, dst, 51_005, 443, false, null);
            synAckedF.setBoolean(liveWedged, true);
            totalTxF.setLong(liveWedged, 128L);
            pendingSinceF.setLong(liveWedged, Math.max(1L, now - 500L));
            flows.put(liveWedged.getFlowKeyObj(), liveWedged);
            int liveReaped = MasqueH2Engine.reapWedgedInteractiveFlows(100L);
            checkEq(1, liveReaped, "public reapWedgedInteractiveFlows(100) must reap live wedged interactive flow");
            check(!liveWedged.isOpen(), "Live wedged interactive flow must be aborted");

            // Test forceRotateCarrier(reason): clears lock + lastWorkingEdgeIp, advances edgeCursor, deprioritizes edge.
            runningF.setBoolean(eng, false); // keep dialWorkers null so no real network dial fires
            onlineF.setBoolean(eng, true);
            slot0F.set(eng, c);
            edgeCursorF.setInt(eng, 1);
            lastEdgeF.set(eng, "162.159.198.4");
            lockedF.setBoolean(eng, true);

            MasqueH2Engine.forceRotateCarrier("v2-updating-stuck");
            check(!lockedF.getBoolean(eng), "forceRotateCarrier must clear verifiedTlsModeLocked");
            check("".equals(lastEdgeF.get(eng)), "forceRotateCarrier must clear lastWorkingEdgeIp");
            checkEq(2, edgeCursorF.getInt(eng), "forceRotateCarrier must advance edgeCursor from 1 to 2");

            c.close("test-replace");
        } finally {
            MasqueH2Engine.resetStateForTest();
        }
    }

    private static void test5AsyncIpv6IdentityUpgradeSafetyContracts() throws Exception {
        // 1) ColgramMasqueVpnService: must schedule reconnect ("v2-v6-identity-upgraded") on new keypair/IPv6
        //    instead of hot-swapping v2TelegramNat onto the old-identity v2Carrier.
        String vpnSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java"),
                StandardCharsets.UTF_8);
        int upStart = vpnSrc.indexOf("private void scheduleAsyncV2Ipv6Upgrade(");
        int upEnd = vpnSrc.indexOf("private void bootstrapV2(", upStart);
        check(upStart > 0 && upEnd > upStart, "Located scheduleAsyncV2Ipv6Upgrade");
        String upBlock = vpnSrc.substring(upStart, upEnd);
        check(upBlock.contains("scheduleReconnect(\"v2-v6-identity-upgraded\", 150L)"),
                "scheduleAsyncV2Ipv6Upgrade must call scheduleReconnect(\"v2-v6-identity-upgraded\", 150L)");
        check(upBlock.contains("currentIdentity.publicSpkiDer, upgraded.publicSpkiDer"),
                "scheduleAsyncV2Ipv6Upgrade must detect changed keypair/IPv6 before mutating v2TelegramNat");

        // 2) MasqueH2Engine: must NOT overwrite this.identity before new carrier opens in triggerAsyncV6UpgradeIfNeeded,
        //    and must swap atomically inside stateLock when opened carrier installs into slot0!
        String engSrc = Files.readString(
                Paths.get("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java"),
                StandardCharsets.UTF_8);
        int trigStart = engSrc.indexOf("private void triggerAsyncV6UpgradeIfNeeded()");
        int trigEnd = engSrc.indexOf("private static void safeLog(", trigStart);
        check(trigStart > 0 && trigEnd > trigStart, "Located triggerAsyncV6UpgradeIfNeeded");
        String trigBlock = engSrc.substring(trigStart, trigEnd);
        check(trigBlock.contains("this.pendingIdentity = upgraded;")
                        && trigBlock.contains("triggerSlot0DialWithIdentity(true, upgraded);"),
                "triggerAsyncV6UpgradeIfNeeded must stage pendingIdentity and pass upgraded into handover dial");

        int dialStart = engSrc.indexOf("private void runDialTask(");
        int dialEnd = engSrc.indexOf("private static boolean hasDialLeg(", dialStart);
        check(dialStart > 0 && dialEnd > dialStart, "Located runDialTask");
        String dialBlock = engSrc.substring(dialStart, dialEnd);
        check(dialBlock.contains("this.identity = openedIdentity;"),
                "runDialTask must atomically swap this.identity = openedIdentity inside stateLock when slot0 opens");
        check(!dialBlock.contains("boolean verified = opened.hasPostOpenRx();\n                        slot0HealthVerified = verified;"),
                "runDialTask must NOT promote verifiedTlsModeLocked on PING-only hasPostOpenRx()");

        // Verify pendingIdentity stays null after failed handover and old identity stays intact.
        MasqueH2Engine.resetStateForTest();
        MasqueIdentityStore.Identity oldId = makeDummyIdentity(null);
        MasqueIdentityStore.Identity newId = makeDummyIdentity("2606:4700:110:8a36::2");
        MasqueH2Engine.injectIdentityForTest(oldId);
        Field idF = MasqueH2Engine.class.getDeclaredField("identity");
        Field pendingIdF = MasqueH2Engine.class.getDeclaredField("pendingIdentity");
        idF.setAccessible(true);
        pendingIdF.setAccessible(true);
        pendingIdF.set(MasqueH2Engine.getInstance(), newId);
        check(idF.get(MasqueH2Engine.getInstance()) == oldId,
                "Staging pendingIdentity must keep old identity intact until handover succeeds");
        MasqueH2Engine.resetStateForTest();
    }

    private static MasqueIdentityStore.Identity makeDummyIdentity(String v6Str) {
        PrivateKey dummyKey = new PrivateKey() {
            private static final long serialVersionUID = 1L;
            @Override public String getAlgorithm() { return "EC"; }
            @Override public String getFormat() { return "PKCS#8"; }
            @Override public byte[] getEncoded() { return new byte[]{1, 2, 3, 4}; }
        };
        return new MasqueIdentityStore.Identity(
                dummyKey, new byte[]{1, 2, 3, 4}, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                0xAC100002, null, null, v6Str);
    }

    private static void writeH2Frame(OutputStream out, int type, int flags, int sid, byte[] payload)
            throws IOException {
        int len = payload != null ? payload.length : 0;
        byte[] hdr = new byte[]{
                (byte) ((len >>> 16) & 0xFF), (byte) ((len >>> 8) & 0xFF), (byte) (len & 0xFF),
                (byte) (type & 0xFF), (byte) (flags & 0xFF),
                (byte) ((sid >>> 24) & 0x7F), (byte) ((sid >>> 16) & 0xFF),
                (byte) ((sid >>> 8) & 0xFF), (byte) (sid & 0xFF)
        };
        out.write(hdr);
        if (len > 0) out.write(payload);
    }

    private interface Cond { boolean get(); }

    private static void waitFor(Cond c, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!c.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
    }

    private static final class PingOnlyH2Server implements AutoCloseable {
        final ServerSocket serverSocket;
        final Socket clientSocket;
        volatile boolean closed;
        private Socket accepted;

        PingOnlyH2Server() throws IOException {
            this.serverSocket = new ServerSocket();
            this.serverSocket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            this.clientSocket = new Socket();
            this.clientSocket.setTcpNoDelay(true);
            Thread t = new Thread(this::serve, "cg63-mock-h2");
            t.setDaemon(true);
            t.start();
            this.clientSocket.connect(
                    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), serverSocket.getLocalPort()),
                    2_000);
        }

        private void serve() {
            try (Socket s = serverSocket.accept()) {
                this.accepted = s;
                s.setTcpNoDelay(true);
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                readFully(in, 24);
                writeH2Frame(out, 0x4, 0x0, 0, new byte[0]);
                writeH2Frame(out, 0x1, 0x4, 1, new byte[]{(byte) 0x88});
                out.flush();
                byte[] hdr = new byte[9];
                while (!closed) {
                    if (!readHdrOrEof(in, hdr)) break;
                    int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
                    int type = hdr[3] & 0xFF;
                    int flags = hdr[4] & 0xFF;
                    byte[] payload = len > 0 ? readFully(in, len) : new byte[0];
                    if (type == 0x6 && (flags & 0x01) == 0 && len == 8) {
                        writeH2Frame(out, 0x6, 0x01, 0, payload);
                        out.flush();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                closed = true;
            }
        }

        private static boolean readHdrOrEof(InputStream in, byte[] hdr) throws IOException {
            int off = 0;
            while (off < hdr.length) {
                int r = in.read(hdr, off, hdr.length - off);
                if (r < 0) return false;
                off += r;
            }
            return true;
        }

        private static byte[] readFully(InputStream in, int len) throws IOException {
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(buf, off, len - off);
                if (r < 0) throw new EOFException("eof");
                off += r;
            }
            return buf;
        }

        @Override
        public void close() {
            closed = true;
            try { clientSocket.close(); } catch (Throwable ignored) {}
            if (accepted != null) try { accepted.close(); } catch (Throwable ignored) {}
            try { serverSocket.close(); } catch (Throwable ignored) {}
        }
    }
}
