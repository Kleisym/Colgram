package org.colgram.core;

import org.colgram.core.net.MasqueTcpFlow;
import org.colgram.core.net.MasqueTelegramNat64;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-JVM tests for CG71 VIP Presence Watchlist, "Recently" freshness guard,
 * notification category preservation, zero-alloc NAT64/QUIC helpers, and battery/timer locks.
 */
public final class ColgramCg71PresenceAndPowerTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg71PresenceAndPowerTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testWatchlistCapCoalesceDurationAndCooldown();
        testObservedPresenceSourceAndFreshnessGuard();
        testNotificationPrefsInvariants();
        testZeroAllocNat64AndQuicRejectorParity();
        testPowerAndTimerContracts();
        System.out.println("ColgramCg71PresenceAndPowerTest: PASS (" + checks + " checks)");
    }

    private static void testWatchlistCapCoalesceDurationAndCooldown() {
        ColgramPresenceWatchlistStore.resetForTest();
        int now = 1_750_000_000;

        // 25-user cap
        for (int i = 1; i <= ColgramPresenceWatchlistStore.MAX_VIP_USERS; i++) {
            check(ColgramPresenceWatchlistStore.addOrEnableVip(null, 1000L + i, now),
                    "Should accept VIP #" + i);
        }
        check(!ColgramPresenceWatchlistStore.addOrEnableVip(null, 9999L, now),
                "Should reject 26th VIP");
        check(ColgramPresenceWatchlistStore.getVipCount() == 25, "Expected 25 VIPs");
        check(ColgramPresenceWatchlistStore.isVip(1001L), "1001L must be VIP");
        check(!ColgramPresenceWatchlistStore.isVip(9999L), "9999L must not be VIP");

        // Remove & re-add
        check(ColgramPresenceWatchlistStore.removeVip(null, 1001L), "Should remove 1001L");
        check(ColgramPresenceWatchlistStore.addOrEnableVip(null, 9999L, now), "Should now fit 9999L");

        // Live event alert, cooldown, and stale-event suppression
        long vip = 9999L;
        ColgramPresenceWatchlistStore.AlertDecision stale =
                ColgramPresenceWatchlistStore.onObservedEvent(
                        null, vip, now - 600, now, ColgramPresenceWatchlistStore.SRC_ONLINE, 0);
        check(!stale.shouldNotify, "Stale event must not trigger live alert");

        ColgramPresenceWatchlistStore.AlertDecision liveOnline =
                ColgramPresenceWatchlistStore.onObservedEvent(
                        null, vip, now, now, ColgramPresenceWatchlistStore.SRC_ONLINE, 0);
        check(liveOnline.shouldNotify, "Live ONLINE event should notify");

        // Within default 300s cooldown -> suppressed
        ColgramPresenceWatchlistStore.AlertDecision cooled =
                ColgramPresenceWatchlistStore.onObservedEvent(
                        null, vip, now + 30, now + 30, ColgramPresenceWatchlistStore.SRC_MESSAGE, 0);
        check(!cooled.shouldNotify, "Event inside cooldown must be suppressed");

        // Online -> Offline duration pairing
        ColgramPresenceWatchlistStore.AlertDecision off =
                ColgramPresenceWatchlistStore.onObservedEvent(
                        null, vip, now + 180, now + 180, ColgramPresenceWatchlistStore.SRC_OFFLINE, 0);
        check(!off.shouldNotify, "OFFLINE event must not notify");

        List<ColgramPresenceWatchlistStore.PresenceEvent> hist =
                ColgramPresenceWatchlistStore.getHistory(null, vip);
        boolean foundOfflineDuration = false;
        for (ColgramPresenceWatchlistStore.PresenceEvent ev : hist) {
            if (ev.source == ColgramPresenceWatchlistStore.SRC_OFFLINE && ev.durationSec == 180) {
                foundOfflineDuration = true;
            }
        }
        check(foundOfflineDuration, "Expected paired OFFLINE durationSec=180");

        // After 300s cooldown expires -> alert fires again
        ColgramPresenceWatchlistStore.AlertDecision afterCooldown =
                ColgramPresenceWatchlistStore.onObservedEvent(
                        null, vip, now + 350, now + 350, ColgramPresenceWatchlistStore.SRC_READ_OUTBOX, 0);
        check(afterCooldown.shouldNotify, "Event after cooldown should notify");

        // Ring buffer cap (25 events) + 60s coalescing on same source
        ColgramPresenceWatchlistStore.clearHistory(null, vip);
        int baseTs = now + 1000;
        ColgramPresenceWatchlistStore.onObservedEvent(
                null, vip, baseTs, baseTs, ColgramPresenceWatchlistStore.SRC_TYPING, 0);
        ColgramPresenceWatchlistStore.onObservedEvent(
                null, vip, baseTs + 20, baseTs + 20, ColgramPresenceWatchlistStore.SRC_TYPING, 0);
        check(ColgramPresenceWatchlistStore.getHistory(null, vip).size() == 1,
                "Same source inside 60s must coalesce");

        for (int i = 0; i < 40; i++) {
            int ts = baseTs + 200 + (i * 120);
            ColgramPresenceWatchlistStore.onObservedEvent(
                    null, vip, ts, ts, ColgramPresenceWatchlistStore.SRC_MESSAGE, 0);
        }
        check(ColgramPresenceWatchlistStore.getHistory(null, vip).size() == ColgramPresenceWatchlistStore.MAX_EVENTS_PER_VIP,
                "History must be capped at 25 events");

        // Toggle typing alert off
        ColgramPresenceWatchlistStore.updateVipOptions(null, vip, true, true, false, 180);
        int t2 = baseTs + 20_000;
        ColgramPresenceWatchlistStore.AlertDecision typOff =
                ColgramPresenceWatchlistStore.onObservedEvent(
                        null, vip, t2, t2, ColgramPresenceWatchlistStore.SRC_TYPING, 0);
        check(!typOff.shouldNotify, "Typing alert disabled must not notify");

        ColgramPresenceWatchlistStore.resetForTest();
    }

    private static void testObservedPresenceSourceAndFreshnessGuard() {
        ColgramObservedPresenceStore.resetForTest();
        int now = 1_750_000_000;
        long uid = 424242L;

        check(ColgramObservedPresenceStore.recordObservedActivityWithSource(
                null, uid, now - 600, now, ColgramPresenceWatchlistStore.SRC_READ_OUTBOX),
                "Should record first observed timestamp");
        check(ColgramObservedPresenceStore.getObservedLastSource(uid)
                        == ColgramPresenceWatchlistStore.SRC_READ_OUTBOX,
                "Source must match SRC_READ_OUTBOX");
        check(!ColgramObservedPresenceStore.isObservedFreshForStatus(
                -100, now - (8 * 86400), now),
                "8-day-old observation must NOT override TL_userStatusRecently (-100)");
        check(!ColgramObservedPresenceStore.isObservedFreshForStatus(
                -1000, now - (8 * 86400), now),
                "8-day-old observation must NOT override by_me TL_userStatusRecently (-1000)");
        check(ColgramObservedPresenceStore.isObservedFreshForStatus(
                -100, now - (2 * 86400), now),
                "2-day-old observation MUST stay valid for TL_userStatusRecently");
        check(ColgramObservedPresenceStore.isObservedFreshForStatus(
                -101, now - (20 * 86400), now),
                "Last-week status (-101) may show older observed activity");
        ColgramObservedPresenceStore.resetForTest();
    }

    private static void testNotificationPrefsInvariants() {
        check(ColgramNotificationPrefs.TOTAL_CATEGORIES == 7,
                "TOTAL_CATEGORIES must stay 7");
        check(ColgramNotificationPrefs.CAT_VIP_PRESENCE == 8,
                "CAT_VIP_PRESENCE must be 8");
    }

    private static void testZeroAllocNat64AndQuicRejectorParity() {
        byte[] localV4 = new byte[]{(byte) 172, 16, 0, 2};
        byte[] dc2V4 = new byte[]{(byte) 149, (byte) 154, (byte) 167, 50};
        byte[] tunV6 = new byte[]{0x26, 0x06, 0x47, 0x00, 0x01, 0x10, 0x00, 0x01, 0, 0, 0, 0, 0, 0, 0, 2};

        AtomicLong clk = new AtomicLong(1000L);
        MasqueTelegramNat64 nat = new MasqueTelegramNat64(clk::get);
        nat.setTunnelIpv6(tunV6);

        byte[] synV4 = buildIpv4TcpSyn(localV4, dc2V4, 51234, 443);
        byte[] outAlloc = nat.translateOutbound(synV4, 0, synV4.length);
        byte[] outBuf = new byte[2048];
        int outLen = nat.translateOutboundInto(synV4, 0, synV4.length, outBuf);
        check(outAlloc != null && outLen == outAlloc.length, "Outbound length mismatch");
        check(Arrays.equals(outAlloc, Arrays.copyOf(outBuf, outLen)),
                "translateOutboundInto must be byte-identical to translateOutbound");

        // Build matching inbound SYN-ACK from translated dst back to translated src
        byte[] inV6 = buildIpv6TcpReplyFrom(outAlloc);
        byte[] inAlloc = nat.translateInbound(inV6, 0, inV6.length);
        byte[] inBuf = new byte[2048];
        int inLen = nat.translateInboundInto(inV6, 0, inV6.length, inBuf);
        check(inAlloc != null && inLen == inAlloc.length, "Inbound length mismatch");
        // Ignore changing IP ID bytes [4..5] when comparing IPv4 headers
        inAlloc[4] = 0; inAlloc[5] = 0; inAlloc[10] = 0; inAlloc[11] = 0;
        byte[] inCopy = Arrays.copyOf(inBuf, inLen);
        inCopy[4] = 0; inCopy[5] = 0; inCopy[10] = 0; inCopy[11] = 0;
        check(Arrays.equals(inAlloc, inCopy),
                "translateInboundInto must match translateInbound");

        // QUIC rejector zero-alloc parity
        byte[] quicPkt = buildIpv4QuicInitial(localV4, new byte[]{1, 1, 1, 1}, 55555, 443);
        byte[] qAlloc = ColgramQuicRejector.buildSyntheticTunRejectPacket(quicPkt, quicPkt.length);
        byte[] qBuf = new byte[2048];
        int qLen = ColgramQuicRejector.buildSyntheticTunRejectPacketInto(quicPkt, quicPkt.length, qBuf);
        check(qAlloc != null && qLen == qAlloc.length, "QUIC reject length mismatch");
        check(Arrays.equals(qAlloc, Arrays.copyOf(qBuf, qLen)),
                "buildSyntheticTunRejectPacketInto must be byte-identical");
    }

    private static void testPowerAndTimerContracts() throws Exception {
        check(MasqueTcpFlow.IDLE_REAP_MS == 600_000L, "IDLE_REAP_MS must stay 600s");
        check(MasqueTcpFlow.TELEGRAM_PUSH_IDLE_REAP_MS == 1_800_000L,
                "TELEGRAM_PUSH_IDLE_REAP_MS must be 1800s");
        String tunSrc = new String(Files.readAllBytes(Paths.get(
                "colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java")));
        check(tunSrc.contains("long rem = Math.max(BRIDGE_TIMER_TICK_MS, dl - now);"),
                "Idle flow timer clamp must be removed");
    }

    private static byte[] buildIpv4TcpSyn(byte[] src, byte[] dst, int srcPort, int dstPort) {
        byte[] p = new byte[40];
        p[0] = 0x45;
        p[2] = 0; p[3] = 40;
        p[8] = 64; p[9] = 6;
        System.arraycopy(src, 0, p, 12, 4);
        System.arraycopy(dst, 0, p, 16, 4);
        p[20] = (byte) ((srcPort >>> 8) & 0xFF); p[21] = (byte) (srcPort & 0xFF);
        p[22] = (byte) ((dstPort >>> 8) & 0xFF); p[23] = (byte) (dstPort & 0xFF);
        p[32] = 0x50; // 20B TCP header
        p[33] = 0x02; // SYN
        return p;
    }

    private static byte[] buildIpv6TcpReplyFrom(byte[] outV6) {
        byte[] p = new byte[60];
        p[0] = 0x60;
        p[4] = 0; p[5] = 20;
        p[6] = 6; p[7] = 64;
        System.arraycopy(outV6, 24, p, 8, 16);
        System.arraycopy(outV6, 8, p, 24, 16);
        p[40] = outV6[42]; p[41] = outV6[43];
        p[42] = outV6[40]; p[43] = outV6[41];
        p[52] = 0x50;
        p[53] = 0x12; // SYN+ACK
        return p;
    }

    private static byte[] buildIpv4QuicInitial(byte[] src, byte[] dst, int srcPort, int dstPort) {
        byte[] p = new byte[20 + 8 + 40];
        p[0] = 0x45;
        int total = p.length;
        p[2] = (byte) ((total >>> 8) & 0xFF); p[3] = (byte) (total & 0xFF);
        p[8] = 64; p[9] = 17;
        System.arraycopy(src, 0, p, 12, 4);
        System.arraycopy(dst, 0, p, 16, 4);
        int udpLen = total - 20;
        p[20] = (byte) ((srcPort >>> 8) & 0xFF); p[21] = (byte) (srcPort & 0xFF);
        p[22] = (byte) ((dstPort >>> 8) & 0xFF); p[23] = (byte) (dstPort & 0xFF);
        p[24] = (byte) ((udpLen >>> 8) & 0xFF); p[25] = (byte) (udpLen & 0xFF);
        // QUIC v1 Long Header Initial
        p[28] = (byte) 0xC3;
        p[29] = 0x00; p[30] = 0x00; p[31] = 0x00; p[32] = 0x01;
        p[33] = 0x08; // DCID len 8
        p[42] = 0x08; // SCID len 8
        return p;
    }
}
