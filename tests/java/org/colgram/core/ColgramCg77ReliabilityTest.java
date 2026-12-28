package org.colgram.core;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM regression tests for CG77:
 * 1) ColgramAiChatStore.appendMessage ignores deleted explicit sessionId (never dumps into another chat).
 * 2) ColgramAiEngine.isBusy() includes activeGeneration.running, setHistoryForSession protects live gen,
 *    and cancelCurrent() cancels queued requests via cancelledReqId.
 * 3) MasqueH2Carrier pure TCP ACK vs payload/SYN/FIN isReplyExpectingPacket() + established carrier survives 1st missed PING.
 * 4) MasqueH2Engine.setPhysicalNetworkIpv6Available(false), buildPhase2Legs IPv4-before-IPv6, and no duplicate
 *    notifyConnectedListener from markCarrierHealthyIfVerified().
 */
public final class ColgramCg77ReliabilityTest {

    private static int checks = 0;

    private ColgramCg77ReliabilityTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg77ReliabilityTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    public static void main(String[] args) throws Exception {
        try {
            test1DeletedSessionDoesNotDumpIntoOtherChat();
            test2EngineBusySnapshotAndCancelQueuedRequest();
            test3CarrierAckFilterAndEstablishedPingTolerance();
            test4EngineIpv6FlagPhase2OrderAndNoDupConnected();
        } finally {
            MasqueH2Engine.setOnConnectedListener(null);
            MasqueH2Engine.resetStateForTest();
        }
        System.out.println("ColgramCg77ReliabilityTest PASSED (" + checks + " checks)");
    }

    private static void test1DeletedSessionDoesNotDumpIntoOtherChat() throws Exception {
        File tmpDir = Files.createTempDirectory("cg77_chatstore_").toFile();
        try {
            ColgramAiChatStore.init(tmpDir);
            ColgramAiChatStore.ChatSession keep = ColgramAiChatStore.createNewSession("Keep", 0L, "");
            ColgramAiChatStore.ChatSession del = ColgramAiChatStore.createNewSession("DeleteMe", 0L, "");
            String delId = del.id;
            int beforeCount = keep.messages.size();
            ColgramAiChatStore.deleteSession(delId);
            ColgramAiChatStore.appendMessage(delId, "assistant", "ghost reply", "footer");
            ColgramAiChatStore.ChatSession refreshed = null;
            for (ColgramAiChatStore.ChatSession s : ColgramAiChatStore.listSessions()) {
                if (keep.id.equals(s.id)) refreshed = s;
            }
            check(refreshed != null, "surviving session still present");
            check(refreshed.messages.size() == beforeCount,
                    "appendMessage with deleted explicit sessionId must not fall back into another session");
        } finally {
            File[] children = tmpDir.listFiles();
            if (children != null) {
                for (File f : children) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    private static void test2EngineBusySnapshotAndCancelQueuedRequest() throws Exception {
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        ColgramAiEngine engine = (ColgramAiEngine) unsafe.getClass()
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, ColgramAiEngine.class);

        AtomicBoolean busy = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicLong requestSeq = new AtomicLong(7L);
        AtomicLong cancelledReqId = new AtomicLong(0L);
        AtomicReference<ColgramAiEngine.ActiveGenerationSnapshot> activeGen = new AtomicReference<>(null);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            setField(engine, "busy", busy);
            setField(engine, "cancelled", cancelled);
            setField(engine, "requestSeq", requestSeq);
            setField(engine, "cancelledReqId", cancelledReqId);
            setField(engine, "activeGeneration", activeGen);
            setField(engine, "activeGenLock", new Object());
            setField(engine, "worker", worker);
            setField(engine, "conversationMemory", new java.util.ArrayList<>());
            setField(engine, "nativeRenderedTurns", new java.util.ArrayList<>());
            setField(engine, "activeNativeSessionId", "sess_A");
            setField(engine, "activeNativeSysPrompt", "sys");
            setField(engine, "lastReferencedChatTarget", "");

            ColgramAiEngine.ActiveGenerationSnapshot snap = new ColgramAiEngine.ActiveGenerationSnapshot(
                    7L, "sess_A", 0L, "A", "hi", "thinking", "", false, true, false, 100L, "THINKING");
            activeGen.set(snap);

            check(engine.isBusy(), "isBusy() must be true while activeGeneration.running=true even when busy=false");

            engine.setHistoryForSession("sess_B", Collections.singletonList(
                    new ColgramAiContextEngine.ConversationTurn("other", "reply")));
            check("sess_A".equals(getField(engine, "activeNativeSessionId")),
                    "setHistoryForSession must not wipe sess_A while sess_A is queued/running");

            engine.cancelCurrent();
            check(cancelledReqId.get() == 7L, "cancelCurrent must record cancelledReqId == requestSeq");
            check(cancelled.get(), "cancelCurrent must set cancelled=true");
        } finally {
            worker.shutdownNow();
        }
    }

    private static byte[] buildIpv4TcpPacket(int tcpFlags, int payloadLen) {
        int totalLen = 20 + 20 + payloadLen;
        byte[] pkt = new byte[totalLen];
        pkt[0] = 0x45; // IPv4, IHL=5 (20B)
        pkt[2] = (byte) ((totalLen >>> 8) & 0xFF);
        pkt[3] = (byte) (totalLen & 0xFF);
        pkt[9] = 6; // TCP
        pkt[20 + 12] = 0x50; // data offset=5 (20B)
        pkt[20 + 13] = (byte) (tcpFlags & 0xFF);
        return pkt;
    }

    private static void test3CarrierAckFilterAndEstablishedPingTolerance() throws Exception {
        Method isReply = MasqueH2Carrier.class.getDeclaredMethod(
                "isReplyExpectingPacket", byte[].class, int.class, int.class);
        isReply.setAccessible(true);

        byte[] pureAck = buildIpv4TcpPacket(0x10, 0);
        byte[] synPkt = buildIpv4TcpPacket(0x02, 0);
        byte[] finAck = buildIpv4TcpPacket(0x11, 0);
        byte[] dataAck = buildIpv4TcpPacket(0x18, 64);

        check(!((Boolean) isReply.invoke(null, pureAck, 0, pureAck.length)), "pure TCP ACK must NOT arm silence ping");
        check((Boolean) isReply.invoke(null, synPkt, 0, synPkt.length), "TCP SYN MUST arm silence ping");
        check((Boolean) isReply.invoke(null, finAck, 0, finAck.length), "TCP FIN MUST arm silence ping");
        check((Boolean) isReply.invoke(null, dataAck, 0, dataAck.length), "TCP payload MUST arm silence ping");

        PipedOutputStream peerOut = new PipedOutputStream();
        PipedInputStream carrierIn = new PipedInputStream(peerOut, 8_192);
        CountDownLatch closed = new CountDownLatch(1);
        MasqueH2Carrier established = MasqueH2Carrier.openStreamsForTest(
                carrierIn, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override
                    public void onCarrierClosed(MasqueH2Carrier c, String reason) { closed.countDown(); }
                }, false, 0L);
        try {
            peerOut.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
            peerOut.flush();
            long dl = System.currentTimeMillis() + 1_500L;
            while (!established.hasPostOpenRx() && System.currentTimeMillis() < dl) {
                Thread.sleep(10L);
            }
            check(established.hasPostOpenRx(), "established carrier saw SETTINGS");

            Field payloadRxF = MasqueH2Carrier.class.getDeclaredField("payloadRxBytes");
            payloadRxF.setAccessible(true);
            ((AtomicLong) payloadRxF.get(established)).set(65_536L);

            Method markUnreplied = MasqueH2Carrier.class.getDeclaredMethod("markUnrepliedTxSinceForTest", long.class);
            markUnreplied.setAccessible(true);
            Field pingSentF = MasqueH2Carrier.class.getDeclaredField("pingSentAtMs");
            pingSentF.setAccessible(true);

            long t0 = established.getLastRxMs();
            markUnreplied.invoke(established, t0);
            pingSentF.setLong(established, t0);

            established.checkWatchdog(t0 + MasqueH2Carrier.PING_TIMEOUT_MS, true, true, true);
            check(established.isOpen(), "established carrier (>=16 KB RX) must survive 1st missed PING");
            established.checkWatchdog(t0 + MasqueH2Carrier.PING_TIMEOUT_MS * 2L + 10L, true, true, true);
            check(!established.isOpen(), "established carrier must close on 2nd missed PING");
        } finally {
            established.close("test-done");
            closed.await(500L, TimeUnit.MILLISECONDS);
            try { peerOut.close(); } catch (Throwable ignored) {}
        }
    }

    private static void test4EngineIpv6FlagPhase2OrderAndNoDupConnected() throws Exception {
        MasqueH2Engine.resetStateForTest();
        Field instF = MasqueH2Engine.class.getDeclaredField("INSTANCE");
        instF.setAccessible(true);
        MasqueH2Engine inst = (MasqueH2Engine) instF.get(null);

        MasqueH2Engine.setPhysicalNetworkIpv6Available(Boolean.FALSE);
        Field v6BlockedF = MasqueH2Engine.class.getDeclaredField("v6UnreachableForNetwork");
        v6BlockedF.setAccessible(true);
        check(v6BlockedF.getBoolean(inst), "setPhysicalNetworkIpv6Available(false) must set v6UnreachableForNetwork=true");

        MasqueH2Engine.setPhysicalNetworkIpv6Available(Boolean.TRUE);
        check(!v6BlockedF.getBoolean(inst), "setPhysicalNetworkIpv6Available(true) must clear v6UnreachableForNetwork");

        Method buildP2 = MasqueH2Engine.class.getDeclaredMethod(
                "buildPhase2Legs", String[].class, String[].class, String.class, int.class, AtomicBoolean.class);
        buildP2.setAccessible(true);
        String[] edges = {"162.159.198.2", "2606:4700:103::", "162.159.198.3", "162.159.198.4"};
        String[] phase1 = {"162.159.198.2"};
        @SuppressWarnings("unchecked")
        List<?> legs = (List<?>) buildP2.invoke(inst, edges, phase1, "", 443, new AtomicBoolean(false));
        check(!legs.isEmpty(), "buildPhase2Legs returned non-empty list");
        Field ipv6F = legs.get(0).getClass().getDeclaredField("ipv6");
        ipv6F.setAccessible(true);
        check(!ipv6F.getBoolean(legs.get(0)), "buildPhase2Legs must order fresh IPv4 edge before IPv6");

        // Verify markCarrierHealthyIfVerified() does not emit duplicate notifyConnectedListener().
        AtomicInteger connectedCalls = new AtomicInteger(0);
        MasqueH2Engine.setOnConnectedListener(connectedCalls::incrementAndGet);
        PipedOutputStream peerOut = new PipedOutputStream();
        PipedInputStream carrierIn = new PipedInputStream(peerOut, 8_192);
        MasqueH2Carrier c = MasqueH2Carrier.openStreamsForTest(
                carrierIn, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier cr, byte[] pkt, int off, int len) {}
                    @Override
                    public void onCarrierClosed(MasqueH2Carrier cr, String reason) {}
                }, false, 0L);
        try {
            Field slot0F = MasqueH2Engine.class.getDeclaredField("slot0");
            slot0F.setAccessible(true);
            slot0F.set(inst, c);
            Field rxF = MasqueH2Carrier.class.getDeclaredField("rxBytes");
            rxF.setAccessible(true);
            ((AtomicLong) rxF.get(c)).set(128_000L);
            Field openedF = MasqueH2Carrier.class.getDeclaredField("openedAtMs");
            openedF.setAccessible(true);
            openedF.setLong(c, c.getOpenedAtMs() - 20_000L);

            Method markHealthy = MasqueH2Engine.class.getDeclaredMethod("markCarrierHealthyIfVerified", MasqueH2Carrier.class);
            markHealthy.setAccessible(true);
            markHealthy.invoke(inst, c);
            check(connectedCalls.get() == 0,
                    "markCarrierHealthyIfVerified must not fire duplicate notifyConnectedListener (got " + connectedCalls.get() + ")");
        } finally {
            c.close("test-done");
            try { peerOut.close(); } catch (Throwable ignored) {}
        }
    }
}
