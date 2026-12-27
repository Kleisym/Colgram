package org.colgram.core;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import org.colgram.core.net.MasqueH2Carrier;
import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTcpFlow;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM regression tests for CG74:
 * 1) MasqueH2Carrier bulk-carrier PING tolerance & bulkRing drain when interactive/ctrl empty.
 * 2) MasqueH2Engine slot1 unhealthy-close rotation/avoidance, identity guard, and bulk IPv6 upgrade streak.
 * 3) ColgramProxyManager bulk error rotation while Main-DC is healthy + media recovery listener dispatch.
 * 4) ColgramTelegramDcAddresses 10-arg updateFromDcOptions (hasSecret rejection, isStatic preference,
 *    no tcpoOnly/hasSecret/media->generic clobber, isKnownUnambiguousMediaIp).
 * 5) ColgramLocalReadStore ghost-only watermarks, topics, reactions, poll votes, stories, content IDs, flushNow().
 * 6) ColgramStorageCapEnforcer .webm <= 256 KB protection while keeping 110 KB .jpg unprotected.
 */
public final class ColgramCg74MediaGhostTest {

    private static int checks = 0;

    private ColgramCg74MediaGhostTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg74MediaGhostTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg74MediaGhostTest FAIL [" + checks + "]: "
                    + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            test1CarrierBulkWatchdogAndDrain();
            test2EngineSlot1RotationAndV6Upgrade();
            test3ProxyManagerBulkErrorsAndRecoveryListener();
            test4DcAddresses10ArgAndUnambiguousMedia();
            test5LocalReadStoreCg74PersistenceRoundTrip();
            test6StorageCapWebmStickerProtection();
        } finally {
            ColgramTelegramDcAddresses.clearDynamicMapForTest();
            MasqueH2Engine.resetStateForTest();
            ColgramLocalReadStore.resetForTests();
            ColgramConfig.resetForTest();
        }
        System.out.println("ColgramCg74MediaGhostTest PASSED (" + checks + " checks)");
    }

    private static void test1CarrierBulkWatchdogAndDrain() throws Exception {
        checkEq(3_500L, MasqueH2Carrier.PING_TIMEOUT_MS, "PING_TIMEOUT_MS lock preserved");
        checkEq(3_500L, MasqueH2Carrier.ACTIVE_RX_SILENCE_PING_MS, "ACTIVE_RX_SILENCE_PING_MS lock preserved");

        // Bulk carrier must tolerate 1 missed PING (PING_MISS_LIMIT == 2) when unreplied TX is active.
        PipedOutputStream peerOutB = new PipedOutputStream();
        PipedInputStream carrierInB = new PipedInputStream(peerOutB, 8_192);
        CountDownLatch closedB = new CountDownLatch(1);
        MasqueH2Carrier bulk = MasqueH2Carrier.openStreamsForTest(
                carrierInB, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override
                    public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        closedB.countDown();
                    }
                }, false, 0L);

        // Interactive (non-bulk) carrier must still close on 1 missed PING when unreplied TX is active.
        PipedOutputStream peerOutI = new PipedOutputStream();
        PipedInputStream carrierInI = new PipedInputStream(peerOutI, 8_192);
        CountDownLatch closedI = new CountDownLatch(1);
        MasqueH2Carrier inter = MasqueH2Carrier.openStreamsForTest(
                carrierInI, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override
                    public void onCarrierClosed(MasqueH2Carrier c, String reason) {
                        closedI.countDown();
                    }
                }, false, 0L);
        try {
            bulk.setBulkCarrier(true);
            check(bulk.isBulkCarrier(), "bulkCarrier flag getter true");
            check(!inter.isBulkCarrier(), "interactive carrier defaults non-bulk");

            peerOutB.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
            peerOutB.flush();
            peerOutI.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
            peerOutI.flush();
            long dl = System.currentTimeMillis() + 1_500L;
            while ((!bulk.hasPostOpenRx() || !inter.hasPostOpenRx()) && System.currentTimeMillis() < dl) {
                Thread.sleep(10L);
            }
            check(bulk.hasPostOpenRx() && inter.hasPostOpenRx(), "Both carriers observed SETTINGS");

            Method markUnreplied = MasqueH2Carrier.class.getDeclaredMethod("markUnrepliedTxSinceForTest", long.class);
            markUnreplied.setAccessible(true);
            Field pingSentF = MasqueH2Carrier.class.getDeclaredField("pingSentAtMs");
            pingSentF.setAccessible(true);

            long t0 = Math.max(bulk.getLastRxMs(), inter.getLastRxMs());
            markUnreplied.invoke(bulk, t0);
            markUnreplied.invoke(inter, t0);
            pingSentF.setLong(bulk, t0);
            pingSentF.setLong(inter, t0);

            bulk.checkWatchdog(t0 + MasqueH2Carrier.PING_TIMEOUT_MS, true, true, true);
            check(bulk.isOpen(), "Bulk carrier must survive 1st missed PING");
            bulk.checkWatchdog(t0 + MasqueH2Carrier.PING_TIMEOUT_MS * 2L + 10L, true, true, true);
            check(!bulk.isOpen(), "Bulk carrier must close on 2nd missed PING");

            inter.checkWatchdog(t0 + MasqueH2Carrier.PING_TIMEOUT_MS, true, true, true);
            check(!inter.isOpen(), "Interactive carrier must still close on 1st missed PING with unreplied TX");
        } finally {
            bulk.close("test-done");
            inter.close("test-done");
            closedB.await(500L, TimeUnit.MILLISECONDS);
            closedI.await(500L, TimeUnit.MILLISECONDS);
            try { peerOutB.close(); } catch (Throwable ignored) {}
            try { peerOutI.close(); } catch (Throwable ignored) {}
        }

        // Verify bulkRing drains when ctrlRing & interactiveRing are empty and window < HIGH_PRIO_WINDOW_RESERVE.
        PipedOutputStream peerOutD = new PipedOutputStream();
        PipedInputStream carrierInD = new PipedInputStream(peerOutD, 8_192);
        MasqueH2Carrier drainCarrier = MasqueH2Carrier.openStreamsForTest(
                carrierInD, new ByteArrayOutputStream(),
                new MasqueH2Carrier.PacketHandler() {
                    @Override
                    public void onInboundIpPacket(MasqueH2Carrier c, byte[] pkt, int off, int len) {}
                    @Override
                    public void onCarrierClosed(MasqueH2Carrier c, String reason) {}
                }, false, 0L);
        try {
            Field connWndF = MasqueH2Carrier.class.getDeclaredField("peerConnSendWindow");
            connWndF.setAccessible(true);
            Field streamWndF = MasqueH2Carrier.class.getDeclaredField("peerStreamSendWindow");
            streamWndF.setAccessible(true);
            Field txLockF = MasqueH2Carrier.class.getDeclaredField("txLock");
            txLockF.setAccessible(true);
            Method hasWritableM = MasqueH2Carrier.class.getDeclaredMethod("hasWritableDataLocked");
            hasWritableM.setAccessible(true);
            drainCarrier.tryEnqueueIpPacket(new byte[64], 0, 64, MasqueH2Carrier.TX_PRIO_BULK);
            Object txLock = txLockF.get(drainCarrier);
            synchronized (txLock) {
                connWndF.setLong(drainCarrier, 4_096L);
                streamWndF.setLong(drainCarrier, 4_096L);
                boolean writableWhenEmptyHigh = ((Boolean) hasWritableM.invoke(drainCarrier)).booleanValue();
                check(writableWhenEmptyHigh, "bulkRing must be writable below HIGH_PRIO_WINDOW_RESERVE when ctrl/interactive empty");
                drainCarrier.tryEnqueueIpPacket(new byte[32], 0, 32, MasqueH2Carrier.TX_PRIO_INTERACTIVE);
                boolean writableWithInteractive = ((Boolean) hasWritableM.invoke(drainCarrier)).booleanValue();
                check(writableWithInteractive, "interactiveRing remains writable below reserve");
            }
        } finally {
            drainCarrier.close("test-done");
            try { peerOutD.close(); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("unchecked")
    private static void test2EngineSlot1RotationAndV6Upgrade() throws Exception {
        MasqueH2Engine.resetStateForTest();
        try (DummyH2Pair srv0 = new DummyH2Pair(); DummyH2Pair srv1 = new DummyH2Pair()) {
            MasqueH2Carrier c0 = MasqueH2Carrier.openLoopbackForTest(srv0.client, MasqueH2Engine.getPacketHandler());
            MasqueH2Carrier c1 = MasqueH2Carrier.openLoopbackForTest(srv1.client, MasqueH2Engine.getPacketHandler());
            c1.setBulkCarrier(true);
            MasqueH2Engine.injectCarrierForTest(0, c0);
            MasqueH2Engine.injectCarrierForTest(1, c1);

            check(MasqueH2Engine.hasActiveBulkOrSlot1(), "hasActiveBulkOrSlot1 true while slot1 open");
            MasqueH2Engine.forceRotateBulkCarrier("cg74-test-rotate");
            check(c0.isOpen(), "forceRotateBulkCarrier must keep healthy slot0 open");
            check(!c1.isOpen(), "forceRotateBulkCarrier must close slot1");

            MasqueH2Engine eng = MasqueH2Engine.getInstance();
            Field avoidF = MasqueH2Engine.class.getDeclaredField("slot1AvoidEdgeIp");
            avoidF.setAccessible(true);
            Field avoidUntilF = MasqueH2Engine.class.getDeclaredField("slot1AvoidEdgeUntilMs");
            avoidUntilF.setAccessible(true);
            Field streakF = MasqueH2Engine.class.getDeclaredField("slot1ConsecutiveUnhealthyCloses");
            streakF.setAccessible(true);
            check(((AtomicInteger) streakF.get(eng)).get() >= 1, "slot1ConsecutiveUnhealthyCloses bumped on forceRotate");
            check(avoidUntilF.getLong(eng) > 0L, "slot1AvoidEdgeUntilMs set on forceRotate");

            // Check reapWedgedBulkFlowsAt increments missingV6Dc24ZeroRxStreak for non-IPv6 zero-RX DC2/DC4 bulk flow.
            Field idF = MasqueH2Engine.class.getDeclaredField("identity");
            idF.setAccessible(true);
            idF.set(eng, new MasqueIdentityStore.Identity(null, new byte[0], "", 0x0A000002, null));
            Field tcpFlowsF = MasqueH2Engine.class.getDeclaredField("tcpFlows");
            tcpFlowsF.setAccessible(true);
            Map<MasqueTcpFlow.FlowKey, MasqueTcpFlow> flows =
                    (Map<MasqueTcpFlow.FlowKey, MasqueTcpFlow>) tcpFlowsF.get(eng);
            byte[] src = new byte[]{10, 0, 0, 2};
            byte[] dc4 = new byte[]{(byte) 149, (byte) 154, (byte) 167, 92};
            MasqueTcpFlow f1 = new MasqueTcpFlow(c0, src, dc4, 52_001, 443, true, null);
            Field synAckedF = MasqueTcpFlow.class.getDeclaredField("synAcked");
            synAckedF.setAccessible(true);
            synAckedF.setBoolean(f1, true);
            Field txF = MasqueTcpFlow.class.getDeclaredField("totalTxBytes");
            txF.setAccessible(true);
            txF.setLong(f1, 256L);
            Field pendF = MasqueTcpFlow.class.getDeclaredField("pendingReplySinceMs");
            pendF.setAccessible(true);
            long baseMs = 2_000_000L;
            pendF.setLong(f1, baseMs);
            flows.put(f1.getFlowKeyObj(), f1);

            int before = MasqueH2Engine.getMissingV6Dc24ZeroRxStreak();
            Method reapBulkM = MasqueH2Engine.class.getDeclaredMethod("reapWedgedBulkFlowsAt", long.class, long.class);
            reapBulkM.setAccessible(true);
            int reaped = ((Integer) reapBulkM.invoke(eng, baseMs + 25_000L, 20_000L)).intValue();
            checkEq(1, reaped, "reapWedgedBulkFlowsAt reaps wedged DC4 bulk flow");
            check(MasqueH2Engine.getMissingV6Dc24ZeroRxStreak() > before,
                    "reapWedgedBulkFlowsAt must bump missingV6Dc24ZeroRxStreak on 0-RX DC4 IPv4 flow");
        }
    }

    private static void test3ProxyManagerBulkErrorsAndRecoveryListener() throws Exception {
        MasqueH2Engine.resetStateForTest();
        AtomicInteger calls = new AtomicInteger(0);
        Runnable listener = calls::incrementAndGet;
        ColgramProxyManager.registerMediaRecoveryListener(listener);
        ColgramProxyManager.registerMediaRecoveryListener(listener); // dedup

        Field lastNotifyF = ColgramProxyManager.class.getDeclaredField("lastMediaRecoveryNotifyMs");
        lastNotifyF.setAccessible(true);
        lastNotifyF.setLong(null, 0L);

        ColgramProxyManager.notifyMediaTransportRecovered();
        checkEq(1, calls.get(), "Duplicate mediaRecoveryListener must fire once");
        ColgramProxyManager.notifyMediaTransportRecovered();
        checkEq(1, calls.get(), "Rate limit prevents rapid duplicate media recovery notifications");

        try (DummyH2Pair srv0 = new DummyH2Pair(); DummyH2Pair srv1 = new DummyH2Pair()) {
            MasqueH2Carrier c0 = MasqueH2Carrier.openLoopbackForTest(srv0.client, MasqueH2Engine.getPacketHandler());
            MasqueH2Carrier c1 = MasqueH2Carrier.openLoopbackForTest(srv1.client, MasqueH2Engine.getPacketHandler());
            c1.setBulkCarrier(true);
            MasqueH2Engine.injectCarrierForTest(0, c0);
            MasqueH2Engine.injectCarrierForTest(1, c1);

            Field rxMainF = MasqueH2Engine.class.getDeclaredField("lastMainDcRxMs");
            rxMainF.setAccessible(true);
            Class<?> codecCls = Class.forName("org.colgram.core.net.MasqueTcpFlow$NetPacketCodec");
            Method nowMsM = codecCls.getDeclaredMethod("nowMs");
            nowMsM.setAccessible(true);
            long engineNowMs = ((Long) nowMsM.invoke(null)).longValue();
            ((AtomicLong) rxMainF.get(MasqueH2Engine.getInstance())).set(engineNowMs);

            for (int i = 0; i < 4; i++) {
                ColgramProxyManager.onV2LocalProxyError();
            }
            check(c0.isOpen(), "Bulk proxy error rotation must preserve slot0");
            check(!c1.isOpen(), "4 bulk proxy errors with healthy Main-DC must rotate slot1");
        }
    }

    private static void test4DcAddresses10ArgAndUnambiguousMedia() {
        ColgramTelegramDcAddresses.clearDynamicMapForTest();

        int[] ids = {4, 4, 4, 2, 2};
        String[] ips = {
                "2001:67c:4e8:f004::100", // secret-only -> must be rejected as primary IPv6
                "2001:67c:4e8:f004::101", // non-static -> initially selected
                "2001:67c:4e8:f004::102", // static -> must override non-static
                "91.108.12.77",           // media_only clean
                "91.108.12.77"            // generic later in same batch -> must NOT overwrite media_only
        };
        boolean[] mediaOnly = {true, true, true, true, false};
        boolean[] cdn = {false, false, false, false, false};
        boolean[] ipv6 = {true, true, true, false, false};
        boolean[] tcpoOnly = {false, false, false, false, false};
        int[] ports = {443, 443, 443, 443, 443};
        boolean[] hasSecret = {true, false, false, false, false};
        boolean[] isStatic = {false, false, true, false, false};

        check(ColgramTelegramDcAddresses.applyDcOptions(ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports, hasSecret, isStatic),
                "10-arg core applyDcOptions changed=true");

        byte[] expectedStatic = MasqueIdentityStore.parseIpv6Bytes("2001:67c:4e8:f004::102");
        check(Arrays.equals(expectedStatic, ColgramTelegramDcAddresses.dynamicIpv6ForSignedDc(-4)),
                "Static non-secret IPv6 must win over secret-only and non-static IPv6");
        checkEq(-2, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(91, 108, 12, 77),
                "Earlier media_only=true must not be clobbered by later media_only=false in same batch");
        check(ColgramTelegramDcAddresses.isKnownUnambiguousMediaIp("91.108.12.77"),
                "Pure media_only dynamic IP is unambiguous media IP");
        check(!ColgramTelegramDcAddresses.isKnownUnambiguousMediaIp("149.154.167.92"),
                "Shared .92 IP must not be treated as unambiguous media IP");

        // tcpoOnly / hasSecret batch must not clobber clean media_only entry.
        ColgramTelegramDcAddresses.applyDcOptions(
                new int[]{2},
                new String[]{"91.108.12.77"},
                new boolean[]{false},
                new boolean[]{false},
                new boolean[]{false},
                new boolean[]{true},
                new int[]{443},
                new boolean[]{true},
                new boolean[]{false});
        checkEq(-2, ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(91, 108, 12, 77),
                "tcpoOnly/hasSecret must not overwrite clean media_only mapping");
    }

    private static void test5LocalReadStoreCg74PersistenceRoundTrip() throws Exception {
        ColgramLocalReadStore.resetForTests();
        ColgramConfig.resetForTest();
        check(!ColgramConfig.isGhostAutoFlushOnDisableEnabled(),
                "ghostAutoFlushOnDisable defaults to false");
        ColgramConfig.setGhostAutoFlushOnDisableEnabled(true);
        check(ColgramConfig.isGhostAutoFlushOnDisableEnabled(), "ghostAutoFlushOnDisable setter works");
        ColgramConfig.setGhostAutoFlushOnDisableEnabled(false);

        Map<String, Object> backing = new HashMap<>();
        Context mockCtx = createMockContext(backing);
        ColgramLocalReadStore.init(mockCtx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "LocalReadStore init completes");

        long ghostDlg = 111222333L;
        long retryDlg = 444555666L;
        long forumDlg = -100999888777L;
        long topicId = 42L;

        check(ColgramLocalReadStore.recordGhostOnlyRead(mockCtx, 0, ghostDlg, 500), "recordGhostOnlyRead");
        check(ColgramLocalReadStore.isGhostOnlyDialog(mockCtx, 0, ghostDlg), "isGhostOnlyDialog true");
        check(ColgramLocalReadStore.recordLocalRead(mockCtx, 0, retryDlg, 250), "non-ghost retry watermark");
        check(!ColgramLocalReadStore.isGhostOnlyDialog(mockCtx, 0, retryDlg), "retry dialog not ghost-only");

        Map<Long, Integer> nonGhostOnly = ColgramLocalReadStore.getFlushableWatermarksSnapshot(mockCtx, 0, false);
        check(!nonGhostOnly.containsKey(ghostDlg) && Integer.valueOf(250).equals(nonGhostOnly.get(retryDlg)),
                "includeGhostOnly=false excludes ghost-only dialog while preserving retry dialog");
        Map<Long, Integer> allFlushable = ColgramLocalReadStore.getFlushableWatermarksSnapshot(mockCtx, 0, true);
        check(Integer.valueOf(500).equals(allFlushable.get(ghostDlg))
                && Integer.valueOf(250).equals(allFlushable.get(retryDlg)),
                "includeGhostOnly=true includes both dialogs");

        check(ColgramLocalReadStore.recordLocalTopicRead(mockCtx, 0, forumDlg, topicId, 90), "recordLocalTopicRead");
        checkEq(90L, ColgramLocalReadStore.getLocalTopicReadMax(mockCtx, 0, forumDlg, topicId), "topic wm == 90");
        check(!ColgramLocalReadStore.recordLocalTopicRead(mockCtx, 0, forumDlg, topicId, 80), "topic wm monotonic");

        check(ColgramLocalReadStore.recordLocalReactionsRead(mockCtx, 0, ghostDlg, 500), "recordLocalReactionsRead");
        check(ColgramLocalReadStore.shouldClampUnreadReactions(mockCtx, 0, ghostDlg, 500, 3), "clamp reactions <= 500");
        check(!ColgramLocalReadStore.shouldClampUnreadReactions(mockCtx, 0, ghostDlg, 505, 3), "do not clamp reactions > 500");

        check(ColgramLocalReadStore.recordLocalPollVotesRead(mockCtx, 0, forumDlg, 120), "recordLocalPollVotesRead");
        check(ColgramLocalReadStore.shouldClampUnreadPollVotes(mockCtx, 0, forumDlg, 120, 2), "clamp polls <= 120");
        check(!ColgramLocalReadStore.shouldClampUnreadPollVotes(mockCtx, 0, forumDlg, 125, 2), "do not clamp polls > 120");

        check(ColgramLocalReadStore.recordLocalStoryRead(mockCtx, 0, ghostDlg, 77), "recordLocalStoryRead");
        checkEq(77L, ColgramLocalReadStore.getLocalStoryReadMax(mockCtx, 0, ghostDlg), "story wm == 77");

        check(ColgramLocalReadStore.recordLocalContentRead(mockCtx, 0, ghostDlg, 301), "recordLocalContentRead");
        check(ColgramLocalReadStore.isContentLocallyRead(mockCtx, 0, ghostDlg, 301), "content 301 locally read");
        check(!ColgramLocalReadStore.isContentLocallyRead(mockCtx, 0, ghostDlg, 302), "content 302 not read");

        // Flush -> reset in-memory -> reload from SharedPreferences backing map.
        ColgramLocalReadStore.flushNow();
        ColgramLocalReadStore.resetForTests();
        ColgramLocalReadStore.init(mockCtx);
        check(ColgramLocalReadStore.awaitInitForTest(3_000L), "LocalReadStore reload completes");

        check(ColgramLocalReadStore.isGhostOnlyDialog(mockCtx, 0, ghostDlg), "ghost-only survives restart");
        checkEq(500L, ColgramLocalReadStore.getLocalReadMax(mockCtx, 0, ghostDlg), "wm survives restart");
        checkEq(90L, ColgramLocalReadStore.getLocalTopicReadMax(mockCtx, 0, forumDlg, topicId), "topic survives restart");
        check(ColgramLocalReadStore.shouldClampUnreadReactions(mockCtx, 0, ghostDlg, 500, 1), "reactions survive restart");
        check(ColgramLocalReadStore.shouldClampUnreadPollVotes(mockCtx, 0, forumDlg, 120, 1), "polls survive restart");
        checkEq(77L, ColgramLocalReadStore.getLocalStoryReadMax(mockCtx, 0, ghostDlg), "stories survive restart");
        check(ColgramLocalReadStore.isContentLocallyRead(mockCtx, 0, ghostDlg, 301), "content IDs survive restart");

        check(ColgramLocalReadStore.clearTopicIfCaughtUp(mockCtx, 0, forumDlg, topicId, 90), "topic clearIfCaughtUp");
        checkEq(0L, ColgramLocalReadStore.getLocalTopicReadMax(mockCtx, 0, forumDlg, topicId), "topic cleared");
        check(ColgramLocalReadStore.clearIfCaughtUp(mockCtx, 0, ghostDlg, 500), "clearIfCaughtUp clears ghost-only");
        check(!ColgramLocalReadStore.isGhostOnlyDialog(mockCtx, 0, ghostDlg), "ghost-only cleared on catch-up");
    }

    private static void test6StorageCapWebmStickerProtection() throws IOException {
        File tmpRoot = Files.createTempDirectory("cg74-storage-").toFile();
        try {
            File cacheDir = new File(tmpRoot, "Cache");
            File stickersDir = new File(tmpRoot, "Stickers");
            check(cacheDir.mkdirs() && stickersDir.mkdirs(), "temp dirs created");

            File webmSmall = writeBytes(new File(cacheDir, "sticker_1.webm"), 180 * 1024);
            File webmLarge = writeBytes(new File(stickersDir, "video_big.webm"), 320 * 1024);
            File jpgLarge = writeBytes(new File(cacheDir, "big_photo.jpg"), 110 * 1024);

            check(ColgramStorageCapEnforcer.isUiEssentialCacheAsset(webmSmall),
                    ".webm <= 256KB in Cache/ must be protected");
            check(!ColgramStorageCapEnforcer.isUiEssentialCacheAsset(webmLarge),
                    ".webm > 256KB must NOT be treated as UI sticker asset");
            check(!ColgramStorageCapEnforcer.isUiEssentialCacheAsset(jpgLarge),
                    "110KB .jpg lock preserved (not small avatar)");
        } finally {
            deleteRecursive(tmpRoot);
        }
    }

    private static File writeBytes(File f, int len) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[len]);
        }
        return f;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private static final class MockPrefsContext extends ContextWrapper {
        SharedPreferences prefs;
        MockPrefsContext() { super(null); }
        @Override public Context getApplicationContext() { return this; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    }

    private static Context createMockContext(Map<String, Object> backing) throws Exception {
        SharedPreferences sp = new InMemoryPrefs(backing);
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeF = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeF.setAccessible(true);
        Object unsafe = theUnsafeF.get(null);
        MockPrefsContext ctx = (MockPrefsContext) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(unsafe, MockPrefsContext.class);
        ctx.prefs = sp;
        return ctx;
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data;

        InMemoryPrefs(Map<String, Object> data) {
            this.data = data;
        }

        @Override public Map<String, ?> getAll() { synchronized (data) { return new HashMap<>(data); } }
        @Override public String getString(String k, String d) { synchronized (data) { Object v = data.get(k); return v instanceof String ? (String) v : d; } }
        @Override @SuppressWarnings("unchecked") public Set<String> getStringSet(String k, Set<String> d) { synchronized (data) { Object v = data.get(k); return v instanceof Set ? new HashSet<>((Set<String>) v) : d; } }
        @Override public int getInt(String k, int d) { synchronized (data) { Object v = data.get(k); return v instanceof Integer ? (Integer) v : d; } }
        @Override public long getLong(String k, long d) { synchronized (data) { Object v = data.get(k); return v instanceof Long ? (Long) v : d; } }
        @Override public float getFloat(String k, float d) { synchronized (data) { Object v = data.get(k); return v instanceof Float ? (Float) v : d; } }
        @Override public boolean getBoolean(String k, boolean d) { synchronized (data) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : d; } }
        @Override public boolean contains(String k) { synchronized (data) { return data.containsKey(k); } }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> puts = new HashMap<>();
                private final Set<String> removes = new HashSet<>();
                private boolean clear;

                @Override public Editor putString(String k, String v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { puts.put(k, v == null ? null : new HashSet<>(v)); removes.remove(k); return this; }
                @Override public Editor putInt(String k, int v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putLong(String k, long v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putFloat(String k, float v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor putBoolean(String k, boolean v) { puts.put(k, v); removes.remove(k); return this; }
                @Override public Editor remove(String k) { removes.add(k); puts.remove(k); return this; }
                @Override public Editor clear() { clear = true; puts.clear(); removes.clear(); return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    synchronized (data) {
                        if (clear) data.clear();
                        for (String r : removes) data.remove(r);
                        for (Map.Entry<String, Object> e : puts.entrySet()) {
                            if (e.getValue() == null) data.remove(e.getKey());
                            else data.put(e.getKey(), e.getValue());
                        }
                    }
                }
            };
        }
    }

    private static final class DummyH2Pair implements AutoCloseable {
        final ServerSocket ss;
        final Socket client;
        final Socket server;

        DummyH2Pair() throws IOException {
            this.ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            this.client = new Socket();
            final IOException[] err = new IOException[1];
            Thread accept = new Thread(() -> {
                try {
                    Socket s = ss.accept();
                    byte[] pref = new byte[24];
                    int got = 0;
                    while (got < 24) {
                        int n = s.getInputStream().read(pref, got, 24 - got);
                        if (n < 0) break;
                        got += n;
                    }
                    s.getOutputStream().write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
                    s.getOutputStream().write(new byte[]{0, 0, 1, 0x1, 0x4, 0, 0, 0, 1, (byte) 0x88});
                    s.getOutputStream().flush();
                } catch (IOException ex) {
                    err[0] = ex;
                }
            }, "cg74-dummy-h2");
            accept.setDaemon(true);
            accept.start();
            this.client.connect(ss.getLocalSocketAddress(), 2_000);
            try {
                accept.join(2_000L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            if (err[0] != null) throw err[0];
            this.server = null;
        }

        @Override
        public void close() {
            try { client.close(); } catch (Throwable ignored) {}
            try { if (server != null) server.close(); } catch (Throwable ignored) {}
            try { ss.close(); } catch (Throwable ignored) {}
        }
    }
}
