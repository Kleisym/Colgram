package org.colgram.core.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single TCP-over-IPv4 flow carried inside a {@link MasqueH2Carrier} RFC 9484 {@code cf-connect-ip} tunnel.
 *
 * <p>Implements a clean Java port of the PC {@code MasqueTcpTunnelStream} state machine with:
 * <ul>
 *   <li>MTU 1280 -&gt; MSS 1240, max payload 1228 (12B RFC 7323 Timestamps option), WS=7 (128x).</li>
 *   <li>Pooled lazy circular RX ring (0B before RX, 64 KB initial from bounded pool cap 8, grows up to 512 KB).</li>
 *   <li>256 KB TX in-flight window (64 KB bulk cap when {@code carrier.getPeerConnSendWindow() <= 131_072L}).</li>
 *   <li>RFC 6298 Jacobson/Karels RTO (200..3500 ms) paused while peer H2 send window is stalled at 0.</li>
 *   <li>NewReno fast recovery (3 dup ACKs + partial-ACK retransmit).</li>
 *   <li>Coalesced delayed ACK (every 4 in-order segments, batch-end flush, or 25 ms timer).</li>
 *   <li>Zero-leak close: conditional flow-map removal, single RX ring pool return, enqueue-failure rollback.</li>
 * </ul>
 */
public final class MasqueTcpFlow {

    public static final int ADVERTISED_MSS = 1_240;
    public static final int ADVERTISED_MSS_V6 = 1_220;
    public static final int MAX_TX_SEG = 1_228;
    public static final int MAX_TX_SEG_V6 = 1_208;
    public static final int WINDOW_SCALE_SHIFT = 7;
    public static final int RX_BUF_INITIAL = 65_536;
    public static final int RX_BUF_MAX = 1_048_576;
    public static final int RX_RING_POOL_CAP = 8;
    public static final long MAX_TX_IN_FLIGHT = 262_144L;
    public static final long BULK_SMALL_WINDOW_THRESHOLD = 131_072L;
    public static final long BULK_SMALL_WINDOW_TX_CAP = 65_536L;
    public static final long MIN_RTO_MS = 200L;
    public static final long INITIAL_RTO_MS = 450L;
    public static final long MAX_RTO_MS = 3_500L;
    public static final int MAX_RTO_RETRIES = 10;
    public static final int DELAYED_ACK_SEG_THRESHOLD = 4;
    public static final long DELAYED_ACK_TIMEOUT_MS = 25L;
    public static final long IDLE_REAP_MS = 600_000L;
    public static final long TELEGRAM_PUSH_IDLE_REAP_MS = 1_800_000L;
    public static final long HALF_CLOSED_REAP_MS = 20_000L;
    public static final long ORPHAN_HANDSHAKE_TTL_MS = 15_000L;
    public static final long ZERO_WINDOW_STALL_TIMEOUT_MS = 18_000L;
    private static final long ZERO_WINDOW_STALL_TIMEOUT_NS = ZERO_WINDOW_STALL_TIMEOUT_MS * 1_000_000L;

    private static final int RX_WINDOW_LOW_WATER_FREE = RX_BUF_MAX - 196_608;
    private static final int RX_WINDOW_UPDATE_DELTA = 65_536;
    private static final int MAX_OOO_SEGMENTS = 256;
    private static final int MAX_OOO_BYTES = RX_BUF_MAX;
    private static final int IP_HDR_LEN = 20;
    private static final int IPV6_HDR_LEN = 40;
    private static final int TCP_HDR_LEN = 20;
    private static final int FLAG_FIN = 0x01;
    private static final int FLAG_SYN = 0x02;
    private static final int FLAG_RST = 0x04;
    private static final int FLAG_PSH = 0x08;
    private static final int FLAG_ACK = 0x10;
    private static final long MONOTONIC_ORIGIN_MS = System.nanoTime() / 1_000_000L;
    private static final SecureRandom RNG = new SecureRandom();
    private static final AtomicInteger NEXT_IP_ID = new AtomicInteger(1);

    private static final ConcurrentLinkedQueue<byte[]> RX_RING_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger POOLED_RX_RING_COUNT = new AtomicInteger(0);
    static final int TX_SLAB_BYTES = 1_500;
    static final int TX_SLAB_POOL_CAP = 512;
    private static final ConcurrentLinkedQueue<byte[]> TX_SLAB_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger POOLED_TX_SLAB_COUNT = new AtomicInteger(0);

    static byte[] rentTxSlab() {
        byte[] buf = TX_SLAB_POOL.poll();
        if (buf != null) {
            POOLED_TX_SLAB_COUNT.decrementAndGet();
            return buf;
        }
        return new byte[TX_SLAB_BYTES];
    }

    static void releaseTxSlab(byte[] slab) {
        if (slab == null || slab.length != TX_SLAB_BYTES) return;
        while (true) {
            int cur = POOLED_TX_SLAB_COUNT.get();
            if (cur >= TX_SLAB_POOL_CAP) return;
            if (POOLED_TX_SLAB_COUNT.compareAndSet(cur, cur + 1)) {
                TX_SLAB_POOL.offer(slab);
                return;
            }
        }
    }

    static int getPooledTxSlabCountForTest() {
        return Math.max(0, POOLED_TX_SLAB_COUNT.get());
    }

    static void clearTxSlabPoolForTest() {
        while (TX_SLAB_POOL.poll() != null) {
            POOLED_TX_SLAB_COUNT.decrementAndGet();
        }
        POOLED_TX_SLAB_COUNT.set(0);
    }

    public interface FlowListener {
        void onFlowClosed(MasqueTcpFlow flow, String reason);
        void onBytesTx(long count);
        void onBytesRx(long count);
        default void onFlowBytesRx(MasqueTcpFlow flow, long count) {
            onBytesRx(count);
        }
        default void onTxQueued() {}
    }

    /** Dual-stack (4B IPv4 or 16B IPv6) TCP flow lookup key with exact byte equality. */
    public static final class FlowKey {
        private final byte[] ip;
        private int remotePort;
        private int localPort;
        private int hash;

        public FlowKey(byte[] ip, int remotePort, int localPort) {
            this(ip, 0, ip != null ? ip.length : 0, remotePort, localPort);
        }

        public FlowKey(byte[] ip, int ipOff, int ipLen, int remotePort, int localPort) {
            if (ip == null || (ipLen != 4 && ipLen != 16) || ipOff < 0 || ipOff + ipLen > ip.length) {
                throw new IllegalArgumentException("FlowKey requires 4B IPv4 or 16B IPv6 address");
            }
            this.ip = Arrays.copyOfRange(ip, ipOff, ipOff + ipLen);
            this.remotePort = remotePort & 0xFFFF;
            this.localPort = localPort & 0xFFFF;
            int h = Arrays.hashCode(this.ip);
            h = 31 * h + this.remotePort;
            h = 31 * h + this.localPort;
            this.hash = h;
        }

        private FlowKey(int ipLen) {
            this.ip = new byte[ipLen];
        }

        static FlowKey newLookupKey(int ipLen) {
            return new FlowKey(ipLen);
        }

        FlowKey reset(byte[] src, int ipOff, int remotePort, int localPort) {
            System.arraycopy(src, ipOff, this.ip, 0, this.ip.length);
            this.remotePort = remotePort & 0xFFFF;
            this.localPort = localPort & 0xFFFF;
            int h = Arrays.hashCode(this.ip);
            h = 31 * h + this.remotePort;
            h = 31 * h + this.localPort;
            this.hash = h;
            return this;
        }

        public boolean isIpv6() {
            return ip.length == 16;
        }

        public int getRemotePort() {
            return remotePort;
        }

        public int getLocalPort() {
            return localPort;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FlowKey)) return false;
            FlowKey other = (FlowKey) o;
            return this.hash == other.hash
                    && this.remotePort == other.remotePort
                    && this.localPort == other.localPort
                    && Arrays.equals(this.ip, other.ip);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private final MasqueH2Carrier carrier;
    private final boolean ipv6;
    private final int ipHdrLen;
    private final int advertisedMss;
    private final int maxTxSeg;
    private final byte[] srcIp;
    private final byte[] dstIp;
    private final int srcPort;
    private final int dstPort;
    private final boolean bulk;
    private final long idleReapMs;
    private final FlowKey flowKeyObj;
    private final long flowKey;
    private final FlowListener listener;

    private final Object lock = new Object();
    private final Object writeLock = new Object();
    private final AtomicBoolean closedCallbackFired = new AtomicBoolean(false);
    private final InputStream inputStream = new FlowInputStream();
    private final OutputStream outputStream = new FlowOutputStream();

    private final long createdAtMs;
    private volatile long lastActivityMs;
    private volatile long totalTxBytes;
    private volatile long totalRxBytes;
    private volatile long lastRxBytesAtMs;
    private volatile long pendingReplySinceMs;
    private long halfClosedSinceMs;
    private String closeReason;

    private final long synSeq;
    private long synSentAtMs;
    private int synRetries;
    private long sndNxt;
    private long sndUna;
    private long rcvNxt;
    private int effectiveMaxSeg;
    private int peerTsVal;
    private boolean hasPeerTs;
    private boolean peerHasWndScale;
    private boolean peerSackPermitted;
    private int peerWndScale = 1;
    private long peerAdvWnd = 65_535L;
    private int dupAckCount;
    private boolean inFastRecovery;
    private long recoverSeq;

    private double srttMs = -1.0;
    private double rttvarMs;
    private long rtoMs = INITIAL_RTO_MS;

    private int pendingAckSegs;
    private long pendingAckSinceMs;

    private boolean synAcked;
    private boolean rxEof;
    private boolean finSent;
    private boolean closed;
    private boolean hasFinSeq;
    private long finSeq;

    private byte[] rxRing;
    private int rxHead;
    private int rxTail;
    private int rxCount;
    private int lastAdvertisedFree = RX_BUF_MAX;
    private final List<OooSeg> rxOoo = new ArrayList<>();
    private int rxOooBytes;
    private final ArrayDeque<TxSeg> txUnacked = new ArrayDeque<>();

    public MasqueTcpFlow(MasqueH2Carrier carrier,
                         byte[] srcIp,
                         byte[] dstIp,
                         int srcPort,
                         int dstPort,
                         boolean bulk,
                         FlowListener listener) {
        this.carrier = carrier;
        this.ipv6 = (srcIp != null && dstIp != null && srcIp.length == 16 && dstIp.length == 16);
        if (this.ipv6) {
            this.srcIp = Arrays.copyOf(srcIp, 16);
            this.dstIp = Arrays.copyOf(dstIp, 16);
            this.ipHdrLen = IPV6_HDR_LEN;
            this.advertisedMss = ADVERTISED_MSS_V6;
            this.maxTxSeg = MAX_TX_SEG_V6;
        } else {
            this.srcIp = NetPacketCodec.copyIpv4(srcIp);
            this.dstIp = NetPacketCodec.copyIpv4(dstIp);
            this.ipHdrLen = IP_HDR_LEN;
            this.advertisedMss = ADVERTISED_MSS;
            this.maxTxSeg = MAX_TX_SEG;
        }
        this.effectiveMaxSeg = this.maxTxSeg;
        this.srcPort = srcPort & 0xFFFF;
        this.dstPort = dstPort & 0xFFFF;
        this.bulk = bulk;
        this.idleReapMs = (!this.bulk
                && (this.ipv6
                    ? MasqueTelegramNat64.isTelegramDcIpv6(this.dstIp, 0)
                    : MasqueTelegramNat64.isTelegramDcIpv4(this.dstIp, 0)))
                ? TELEGRAM_PUSH_IDLE_REAP_MS
                : IDLE_REAP_MS;
        this.flowKeyObj = new FlowKey(this.dstIp, 0, this.dstIp.length, this.dstPort, this.srcPort);
        this.flowKey = this.ipv6
                ? (((long) this.flowKeyObj.hashCode() << 32)
                        | ((long) (this.dstPort & 0xFFFF) << 16)
                        | (this.srcPort & 0xFFFFL))
                : NetPacketCodec.flowKey(this.dstIp, 0, this.dstPort, this.srcPort);
        this.listener = listener;
        long now = NetPacketCodec.nowMs();
        this.createdAtMs = now;
        this.lastActivityMs = now;
        long isn = RNG.nextInt() & 0x7FFFFFFFL;
        this.synSeq = isn;
        this.sndUna = isn;
        this.sndNxt = isn;
    }

    public InputStream getInputStream() {
        return inputStream;
    }

    public OutputStream getOutputStream() {
        return outputStream;
    }

    public long getFlowKey() {
        return flowKey;
    }

    public FlowKey getFlowKeyObj() {
        return flowKeyObj;
    }

    public boolean isIpv6() {
        return ipv6;
    }

    public byte[] copyDstIp() {
        return Arrays.copyOf(dstIp, dstIp.length);
    }

    public MasqueH2Carrier getCarrier() {
        return carrier;
    }

    public boolean isOpen() {
        synchronized (lock) {
            return !closed;
        }
    }

    public boolean isBulk() {
        return bulk;
    }

    public int getSrcPort() {
        return srcPort;
    }

    public int getDstPort() {
        return dstPort;
    }

    public long getTotalTxBytes() {
        return totalTxBytes;
    }

    public long getTotalRxBytes() {
        return totalRxBytes;
    }

    public long getLastRxBytesAtMs() {
        return lastRxBytesAtMs;
    }

    public long getPendingReplySinceMs() {
        return pendingReplySinceMs;
    }

    /**
     * True when this open flow has transmitted application payload bytes without receiving any
     * subsequent application RX bytes for at least {@code silentMs} milliseconds.
     */
    boolean isWedgedSilentRxAt(long nowMs, long silentMs) {
        if (silentMs <= 0L) return false;
        long pendingSince = pendingReplySinceMs;
        if (pendingSince <= 0L || totalTxBytes <= 0L) return false;
        if (nowMs < pendingSince || (nowMs - pendingSince) < silentMs) return false;
        synchronized (lock) {
            if (closed || !synAcked) return false;
            return rxCount == 0;
        }
    }

    boolean performHandshake(long timeoutMs) {
        if (carrier == null || !carrier.isOpen()) {
            abort("carrier-closed");
            return false;
        }
        byte[] synPkt;
        long now = NetPacketCodec.nowMs();
        synchronized (lock) {
            if (closed) return false;
            synRetries = 0;
            synSentAtMs = now;
            lastActivityMs = now;
            synPkt = buildSegmentLocked(synSeq, null, 0, 0, FLAG_SYN, true, now);
            sndNxt = (synSeq + 1L) & 0xFFFFFFFFL;
        }
        carrier.enqueueOwnedIpPacket(synPkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS);

        long deadlineNs = System.nanoTime() + Math.max(100L, timeoutMs) * 1_000_000L;
        while (true) {
            byte[] retrySyn = null;
            synchronized (lock) {
                if (synAcked && !closed) return true;
                if (rxEof || closed || !carrier.isOpen()) {
                    break;
                }
                long remMs = (deadlineNs - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) break;
                try {
                    lock.wait(Math.min(remMs, 300L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (synAcked && !closed) return true;
                if (rxEof || closed || !carrier.isOpen()) break;
                if (synRetries < 3) {
                    long retryNow = NetPacketCodec.nowMs();
                    long carrierRtt = carrier != null ? carrier.getLastPingRttMs() : 0L;
                    long synWaitMs = computeSynRetryBackoffMs(synRetries, carrierRtt);
                    if (retryNow - synSentAtMs >= synWaitMs) {
                        synRetries++;
                        synSentAtMs = retryNow;
                        retrySyn = buildSegmentLocked(synSeq, null, 0, 0, FLAG_SYN, true, retryNow);
                    }
                }
            }
            if (retrySyn != null) {
                carrier.enqueueOwnedIpPacket(retrySyn, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS);
            }
        }
        return false;
    }

    public boolean onInboundPacket(byte[] pkt, int off, int len) {
        if (pkt == null || len < IP_HDR_LEN + TCP_HDR_LEN || off < 0 || off + len > pkt.length) {
            return false;
        }
        int ver = (pkt[off] >>> 4) & 0x0F;
        int ihl;
        int effectiveIpLen;
        if (ver == 4) {
            if (ipv6) return false;
            ihl = (pkt[off] & 0x0F) * 4;
            if (ihl < IP_HDR_LEN || len < ihl + TCP_HDR_LEN) {
                return false;
            }
            int totalIpLen = ((pkt[off + 2] & 0xFF) << 8) | (pkt[off + 3] & 0xFF);
            effectiveIpLen = Math.min(len, Math.max(ihl + TCP_HDR_LEN, totalIpLen));
        } else if (ver == 6) {
            if (!ipv6 || len < IPV6_HDR_LEN + TCP_HDR_LEN) {
                return false;
            }
            if ((pkt[off + 6] & 0xFF) != 6) {
                return false;
            }
            ihl = IPV6_HDR_LEN;
            int ipPayloadLen = ((pkt[off + 4] & 0xFF) << 8) | (pkt[off + 5] & 0xFF);
            effectiveIpLen = Math.min(len, IPV6_HDR_LEN + ipPayloadLen);
        } else {
            return false;
        }
        int tcpOff = off + ihl;
        long seq = NetPacketCodec.readUint32(pkt, tcpOff + 4);
        long ack = NetPacketCodec.readUint32(pkt, tcpOff + 8);
        int offFlags = ((pkt[tcpOff + 12] & 0xFF) << 8) | (pkt[tcpOff + 13] & 0xFF);
        int flags = offFlags & 0x1FF;
        int doff = ((offFlags >>> 12) & 0x0F) * 4;
        if (doff < TCP_HDR_LEN || ihl + doff > len) {
            return false;
        }
        int rawWnd = ((pkt[tcpOff + 14] & 0xFF) << 8) | (pkt[tcpOff + 15] & 0xFF);
        if (ver == 4) {
            int totalIpLen = ((pkt[off + 2] & 0xFF) << 8) | (pkt[off + 3] & 0xFF);
            effectiveIpLen = Math.min(len, Math.max(ihl + doff, totalIpLen));
        }
        int payloadOff = tcpOff + doff;
        int payloadLen = Math.max(0, effectiveIpLen - (ihl + doff));

        long now = NetPacketCodec.nowMs();
        boolean needsDelayedAck = false;
        byte[] pktOut1 = null;
        int pktOut1PrevAdvFree = lastAdvertisedFree;
        int pktOut1PrevPending = 0;
        long pktOut1PrevSince = 0L;
        byte[] pktOut2 = null;
        int pktOut2PrevAdvFree = lastAdvertisedFree;
        int pktOut2PrevPending = 0;
        long pktOut2PrevSince = 0L;
        byte[] ringToReturn = null;
        boolean notifyClosed = false;
        String notifyReason = null;

        synchronized (lock) {
            if (closed) return false;
            parseInboundTcpOptionsLocked(pkt, tcpOff + TCP_HDR_LEN, tcpOff + doff, (flags & FLAG_SYN) != 0);

            if ((flags & FLAG_RST) != 0) {
                closeReason = "peer-rst";
                notifyReason = closeReason;
                rxEof = true;
                closed = true;
                clearTxUnackedLocked();
                rxOoo.clear();
                rxOooBytes = 0;
                if (rxCount == 0) {
                    ringToReturn = detachRxRingLocked();
                }
                notifyClosed = true;
                lock.notifyAll();
            } else if ((flags & FLAG_SYN) != 0 && (flags & FLAG_ACK) != 0) {
                lastActivityMs = now;
                if (!synAcked) {
                    long carrierRtt = carrier != null ? carrier.getLastPingRttMs() : 0L;
                    if (synRetries == 0 && synSentAtMs > 0L && now >= synSentAtMs) {
                        long hsRtt = Math.max(now - synSentAtMs, carrierRtt > 0L ? carrierRtt : 0L);
                        updateRttSampleLocked(hsRtt);
                    } else if (carrierRtt > 0L) {
                        updateRttSampleLocked(carrierRtt);
                    }
                    rcvNxt = (seq + 1L) & 0xFFFFFFFFL;
                    sndUna = ack;
                    synAcked = true;
                    // RFC 7323 §2.2: SYN/SYN-ACK window field is never scaled.
                    peerAdvWnd = rawWnd & 0xFFFFL;
                    pktOut1PrevAdvFree = lastAdvertisedFree;
                    pktOut1PrevPending = pendingAckSegs;
                    pktOut1PrevSince = pendingAckSinceMs;
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    pktOut1 = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_ACK, false, now);
                    lock.notifyAll();
                } else {
                    pktOut1PrevAdvFree = lastAdvertisedFree;
                    pktOut1PrevPending = pendingAckSegs;
                    pktOut1PrevSince = pendingAckSinceMs;
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    pktOut1 = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_ACK, false, now);
                }
            } else if (synAcked) {
                if ((flags & FLAG_ACK) != 0) {
                    peerAdvWnd = (long) rawWnd * peerWndScale;
                    int adv = (int) (ack - sndUna);
                    if (adv > 0) {
                        lastActivityMs = now;
                        sndUna = ack;
                        while (!txUnacked.isEmpty()) {
                            TxSeg first = txUnacked.peekFirst();
                            if ((int) (ack - first.endSeq()) >= 0) {
                                txUnacked.removeFirst();
                                if (first.retries == 0 && now >= first.firstSentMs) {
                                    updateRttSampleLocked(now - first.firstSentMs);
                                }
                                releaseTxSegSlab(first);
                            } else {
                                break;
                            }
                        }
                        if (inFastRecovery) {
                            if ((int) (ack - recoverSeq) >= 0 || txUnacked.isEmpty()) {
                                inFastRecovery = false;
                                dupAckCount = 0;
                            } else {
                                // NewReno partial ACK: immediately retransmit next unacked segment.
                                dupAckCount = 0;
                                TxSeg nextLost = txUnacked.peekFirst();
                                if (nextLost != null) {
                                    nextLost.retries++;
                                    nextLost.lastSentMs = now;
                                    int pLen = nextLost.payLen;
                                    pktOut1PrevAdvFree = lastAdvertisedFree;
                                    pktOut1PrevPending = pendingAckSegs;
                                    pktOut1PrevSince = pendingAckSinceMs;
                                    pendingAckSegs = 0;
                                    pendingAckSinceMs = 0L;
                                    pktOut1 = buildSegmentLocked(nextLost.seq, nextLost.buf, nextLost.payOff, pLen,
                                            nextLost.flags, false, now);
                                }
                            }
                        } else {
                            dupAckCount = 0;
                        }
                        lock.notifyAll();
                    } else if (adv == 0 && payloadLen == 0 && !txUnacked.isEmpty()) {
                        if (++dupAckCount == 3) {
                            TxSeg head = txUnacked.peekFirst();
                            if (head != null) {
                                inFastRecovery = true;
                                recoverSeq = sndNxt;
                                head.retries++;
                                head.lastSentMs = now;
                                int pLen = head.payLen;
                                pktOut1PrevAdvFree = lastAdvertisedFree;
                                pktOut1PrevPending = pendingAckSegs;
                                pktOut1PrevSince = pendingAckSinceMs;
                                pendingAckSegs = 0;
                                pendingAckSinceMs = 0L;
                                pktOut1 = buildSegmentLocked(head.seq, head.buf, head.payOff, pLen,
                                        head.flags, false, now);
                            }
                        }
                    }
                }

                boolean fin = (flags & FLAG_FIN) != 0;
                if (payloadLen > 0 || fin) {
                    lastActivityMs = now;
                    long prevRcvNxt = rcvNxt;
                    boolean delivered = pushRxDataLocked(seq, pkt, payloadOff, payloadLen, fin);
                    if (rxEof && halfClosedSinceMs == 0L) {
                        halfClosedSinceMs = now;
                    }
                    boolean outOfOrder = (seq != prevRcvNxt) || !rxOoo.isEmpty()
                            || (payloadLen > 0 && rcvNxt == prevRcvNxt);
                    boolean lowWindow = (RX_BUF_MAX - rxCount) < 16_384;
                    if (pendingAckSegs == 0) {
                        pendingAckSinceMs = now;
                    }
                    pendingAckSegs++;
                    if (fin || outOfOrder || lowWindow || pendingAckSegs >= DELAYED_ACK_SEG_THRESHOLD) {
                        pktOut2PrevAdvFree = lastAdvertisedFree;
                        pktOut2PrevPending = pendingAckSegs;
                        pktOut2PrevSince = pendingAckSinceMs;
                        pendingAckSegs = 0;
                        pendingAckSinceMs = 0L;
                        byte[] ackSlab = rentTxSlab();
                        pktOut2 = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_ACK, false, now, ackSlab);
                        if (pktOut2 != ackSlab) {
                            releaseTxSlab(ackSlab);
                        }
                    } else {
                        needsDelayedAck = true;
                    }
                    if (delivered || rxEof) {
                        lock.notifyAll();
                    }
                }
            }
        }

        if (ringToReturn != null) {
            returnRxRing(ringToReturn);
        }
        if (pktOut1 != null && carrier != null) {
            if (!carrier.enqueueOwnedIpPacket(pktOut1, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                restoreAckState(pktOut1PrevAdvFree, pktOut1PrevPending, pktOut1PrevSince);
            }
        }
        if (pktOut2 != null && carrier != null) {
            boolean pooled2 = (pktOut2.length == TX_SLAB_BYTES);
            int wireLen2 = pooled2 ? wirePacketLen(pktOut2) : pktOut2.length;
            if (!carrier.enqueueOwnedIpPacket(pktOut2, wireLen2, pooled2, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                if (pooled2) releaseTxSlab(pktOut2);
                restoreAckState(pktOut2PrevAdvFree, pktOut2PrevPending, pktOut2PrevSince);
                needsDelayedAck = true;
            }
        }
        if (notifyClosed) {
            fireFlowClosedOnce(notifyReason);
        }
        return needsDelayedAck;
    }

    void flushPendingAck() {
        byte[] ackPkt = null;
        int prevAdvFree = 0;
        int prevPending = 0;
        long prevSince = 0L;
        long rxNow = NetPacketCodec.nowMs();
        synchronized (lock) {
            if (closed || !synAcked || pendingAckSegs <= 0) return;
            prevAdvFree = lastAdvertisedFree;
            prevPending = pendingAckSegs;
            prevSince = pendingAckSinceMs;
            pendingAckSegs = 0;
            pendingAckSinceMs = 0L;
            byte[] slab = rentTxSlab();
            ackPkt = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_ACK, false, rxNow, slab);
            if (ackPkt != slab) {
                releaseTxSlab(slab);
            }
        }
        if (ackPkt != null && carrier != null) {
            boolean pooled = (ackPkt.length == TX_SLAB_BYTES);
            int wireLen = pooled ? (((ackPkt[0] >>> 4) & 0x0F) == 6
                    ? (40 + (((ackPkt[4] & 0xFF) << 8) | (ackPkt[5] & 0xFF)))
                    : (((ackPkt[2] & 0xFF) << 8) | (ackPkt[3] & 0xFF))) : ackPkt.length;
            if (!carrier.enqueueOwnedIpPacket(ackPkt, wireLen, pooled, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                if (pooled) releaseTxSlab(ackPkt);
                restoreAckState(prevAdvFree, prevPending, prevSince);
            }
        }
    }

    public boolean checkTimer(long nowMs) {
        boolean[] fastOut = new boolean[1];
        checkTimerInternal(nowMs, fastOut);
        return fastOut[0];
    }

    /**
     * Runs timer maintenance for this flow and returns the minimum milliseconds until this flow's
     * next timer deadline (or {@link Long#MAX_VALUE} if closed).
     */
    long checkTimerNextDelayMs(long nowMs) {
        return checkTimerInternal(nowMs, null);
    }

    private long checkTimerInternal(long nowMs, boolean[] fastOut) {
        byte[] ackPkt = null;
        int ackPrevAdvFree = 0;
        int ackPrevPending = 0;
        long ackPrevSince = 0L;
        byte[] rtxPkt = null;
        TxSeg retriedSeg = null;
        byte[] ringToReturn = null;
        boolean removeFlow = false;
        String removeReason = null;
        boolean fastNeeded = false;
        long nextDelayMs = Long.MAX_VALUE;

        synchronized (lock) {
            if (closed) {
                if (fastOut != null) fastOut[0] = false;
                return Long.MAX_VALUE;
            }
            if (carrier != null && !carrier.isOpen()) {
                closeReason = "carrier-closed";
                removeReason = closeReason;
                closed = true;
                rxEof = true;
                clearTxUnackedLocked();
                rxOoo.clear();
                rxOooBytes = 0;
                ringToReturn = detachRxRingLocked();
                removeFlow = true;
                lock.notifyAll();
            } else if (!synAcked) {
                if (nowMs >= createdAtMs && (nowMs - createdAtMs) >= ORPHAN_HANDSHAKE_TTL_MS) {
                    closeReason = "orphan-handshake";
                    removeReason = closeReason;
                    closed = true;
                    rxEof = true;
                    clearTxUnackedLocked();
                    rxOoo.clear();
                    rxOooBytes = 0;
                    ringToReturn = detachRxRingLocked();
                    removeFlow = true;
                    lock.notifyAll();
                } else {
                    fastNeeded = true;
                    long rem = (createdAtMs + ORPHAN_HANDSHAKE_TTL_MS) - nowMs;
                    nextDelayMs = Math.max(75L, rem);
                }
            } else if ((nowMs >= lastActivityMs && (nowMs - lastActivityMs) >= idleReapMs)
                    || ((finSent || rxEof) && halfClosedSinceMs > 0L
                    && nowMs >= halfClosedSinceMs && (nowMs - halfClosedSinceMs) >= HALF_CLOSED_REAP_MS)) {
                closeReason = (finSent || rxEof) ? "half-closed-timeout" : "idle-timeout";
                removeReason = closeReason;
                closed = true;
                rxEof = true;
                clearTxUnackedLocked();
                rxOoo.clear();
                rxOooBytes = 0;
                ringToReturn = detachRxRingLocked();
                removeFlow = true;
                lock.notifyAll();
            } else {
                if (pendingAckSegs > 0 && pendingAckSinceMs > 0L
                        && nowMs >= pendingAckSinceMs
                        && (nowMs - pendingAckSinceMs) >= DELAYED_ACK_TIMEOUT_MS) {
                    ackPrevAdvFree = lastAdvertisedFree;
                    ackPrevPending = pendingAckSegs;
                    ackPrevSince = pendingAckSinceMs;
                    pendingAckSegs = 0;
                    pendingAckSinceMs = 0L;
                    ackPkt = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_ACK, false, nowMs);
                }
                if (!txUnacked.isEmpty()) {
                    TxSeg head = txUnacked.peekFirst();
                    // Pause RTO while locally stalled behind peer H2 flow-control window.
                    if (carrier != null && carrier.getPeerConnSendWindow() <= 0L) {
                        if (nowMs > head.lastSentMs) {
                            head.lastSentMs = nowMs;
                        }
                    } else {
                        long segRto = Math.min(MAX_RTO_MS, rtoMs << Math.min(4, head.retries));
                        if (nowMs >= head.lastSentMs && (nowMs - head.lastSentMs) >= segRto) {
                            if (head.retries >= MAX_RTO_RETRIES) {
                                closeReason = "rto-exhausted";
                                removeReason = closeReason;
                                closed = true;
                                rxEof = true;
                                clearTxUnackedLocked();
                                rxOoo.clear();
                                rxOooBytes = 0;
                                ringToReturn = detachRxRingLocked();
                                removeFlow = true;
                                lock.notifyAll();
                            } else {
                                head.retries++;
                                head.lastSentMs = nowMs;
                                inFastRecovery = false;
                                retriedSeg = head;
                                int pLen = head.payLen;
                                rtxPkt = buildSegmentLocked(head.seq, head.buf, head.payOff, pLen,
                                        head.flags, false, nowMs);
                            }
                        }
                    }
                }
                if (!removeFlow) {
                    fastNeeded = !txUnacked.isEmpty() || pendingAckSegs > 0;
                    long idleRem = Math.max(1_000L, (lastActivityMs + idleReapMs) - nowMs);
                    nextDelayMs = idleRem;
                    if ((finSent || rxEof) && halfClosedSinceMs > 0L) {
                        long hcRem = Math.max(250L, (halfClosedSinceMs + HALF_CLOSED_REAP_MS) - nowMs);
                        nextDelayMs = Math.min(nextDelayMs, hcRem);
                    }
                    if (pendingAckSegs > 0) {
                        long ackRem = (pendingAckSinceMs > 0L)
                                ? ((pendingAckSinceMs + DELAYED_ACK_TIMEOUT_MS) - nowMs)
                                : DELAYED_ACK_TIMEOUT_MS;
                        nextDelayMs = Math.min(nextDelayMs, Math.max(25L, ackRem));
                    }
                    if (!txUnacked.isEmpty()) {
                        TxSeg head = txUnacked.peekFirst();
                        if (carrier != null && carrier.getPeerConnSendWindow() <= 0L) {
                            nextDelayMs = Math.min(nextDelayMs, 1_000L);
                        } else if (head != null) {
                            long segRto = Math.min(MAX_RTO_MS, rtoMs << Math.min(4, head.retries));
                            long rtoRem = (head.lastSentMs + segRto) - nowMs;
                            nextDelayMs = Math.min(nextDelayMs, Math.max(75L, rtoRem));
                        }
                    }
                }
            }
        }

        if (ringToReturn != null) {
            returnRxRing(ringToReturn);
        }
        if (removeFlow) {
            fireFlowClosedOnce(removeReason);
            if (fastOut != null) fastOut[0] = false;
            return Long.MAX_VALUE;
        }
        if (ackPkt != null && carrier != null) {
            if (!carrier.enqueueOwnedIpPacket(ackPkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                restoreAckState(ackPrevAdvFree, ackPrevPending, ackPrevSince);
                fastNeeded = true;
                nextDelayMs = Math.min(nextDelayMs, DELAYED_ACK_TIMEOUT_MS);
            }
        }
        if (rtxPkt != null && carrier != null) {
            if (!carrier.enqueueOwnedIpPacket(rtxPkt, dataPriority(retriedSeg.flags))) {
                synchronized (lock) {
                    if (retriedSeg != null && retriedSeg.retries > 0) {
                        retriedSeg.retries--;
                    }
                }
                fastNeeded = true;
                nextDelayMs = Math.min(nextDelayMs, 75L);
            }
        }
        if (fastOut != null) fastOut[0] = fastNeeded;
        return nextDelayMs;
    }

    public void closeGraceful() {
        byte[] finPkt = null;
        byte[] ringToReturn = null;
        long now = NetPacketCodec.nowMs();
        synchronized (lock) {
            if (closed) {
                ringToReturn = detachRxRingLocked();
            } else {
                if (!finSent && synAcked) {
                    finSent = true;
                    if (halfClosedSinceMs == 0L) halfClosedSinceMs = now;
                    long seq = sndNxt;
                    sndNxt = (seq + 1L) & 0xFFFFFFFFL;
                    finPkt = buildSegmentLocked(seq, null, 0, 0, FLAG_FIN | FLAG_ACK, false, now);
                }
                closeReason = "local-close";
                closed = true;
                rxEof = true;
                clearTxUnackedLocked();
                rxOoo.clear();
                rxOooBytes = 0;
                ringToReturn = detachRxRingLocked();
                lock.notifyAll();
            }
        }
        if (finPkt != null && carrier != null && carrier.isOpen()) {
            carrier.enqueueOwnedIpPacket(finPkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS);
        }
        if (ringToReturn != null) {
            returnRxRing(ringToReturn);
        }
        fireFlowClosedOnce("local-close");
    }

    public void sendFinHalfClose() {
        byte[] finPkt = null;
        TxSeg finSeg = null;
        long now = NetPacketCodec.nowMs();
        int prevAdvFree = 0;
        int prevPending = 0;
        long prevSince = 0L;
        synchronized (lock) {
            if (closed || finSent || !synAcked) return;
            finSent = true;
            lastActivityMs = now;
            if (halfClosedSinceMs == 0L) halfClosedSinceMs = now;
            long seq = sndNxt;
            sndNxt = (seq + 1L) & 0xFFFFFFFFL;
            finSeg = new TxSeg(seq, null, FLAG_FIN | FLAG_ACK, now);
            txUnacked.addLast(finSeg);
            prevAdvFree = lastAdvertisedFree;
            prevPending = pendingAckSegs;
            prevSince = pendingAckSinceMs;
            pendingAckSegs = 0;
            pendingAckSinceMs = 0L;
            finPkt = buildSegmentLocked(seq, null, 0, 0, FLAG_FIN | FLAG_ACK, false, now);
        }
        if (finPkt != null && carrier != null && carrier.isOpen()) {
            if (!carrier.enqueueOwnedIpPacket(finPkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                restoreAckState(prevAdvFree, prevPending, prevSince);
            }
            if (listener != null) {
                listener.onTxQueued();
            }
        }
    }

    public void abort(String reason) {
        byte[] rstPkt = null;
        byte[] ringToReturn = null;
        String effectiveReason = (reason == null || reason.isEmpty()) ? "abort" : reason;
        long now = NetPacketCodec.nowMs();
        synchronized (lock) {
            if (!closed) {
                if (synAcked && carrier != null && carrier.isOpen()) {
                    rstPkt = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_RST | FLAG_ACK, false, now);
                }
                closeReason = effectiveReason;
                closed = true;
                rxEof = true;
                clearTxUnackedLocked();
                rxOoo.clear();
                rxOooBytes = 0;
                ringToReturn = detachRxRingLocked();
                lock.notifyAll();
            } else if (rxRing != null) {
                ringToReturn = detachRxRingLocked();
            }
        }
        if (rstPkt != null && carrier != null && carrier.isOpen()) {
            carrier.enqueueOwnedIpPacket(rstPkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS);
        }
        if (ringToReturn != null) {
            returnRxRing(ringToReturn);
        }
        fireFlowClosedOnce(effectiveReason);
    }

    boolean needsFastTimer() {
        synchronized (lock) {
            return !closed && (!txUnacked.isEmpty() || pendingAckSegs > 0 || !synAcked);
        }
    }

    String getCloseReason() {
        synchronized (lock) {
            return closeReason;
        }
    }

    int getRxRingCapacityForTest() {
        synchronized (lock) {
            return rxRing == null ? 0 : rxRing.length;
        }
    }

    int getLastAdvertisedFreeForTest() {
        synchronized (lock) {
            return lastAdvertisedFree;
        }
    }

    long getRtoMsForTest() {
        synchronized (lock) {
            return rtoMs;
        }
    }

    boolean isInFastRecoveryForTest() {
        synchronized (lock) {
            return inFastRecovery;
        }
    }

    long getSynSeqForTest() {
        return synSeq;
    }

    long getSndUnaForTest() {
        synchronized (lock) {
            return sndUna;
        }
    }

    long getRcvNxtForTest() {
        synchronized (lock) {
            return rcvNxt;
        }
    }

    int getHeadRetriesForTest() {
        synchronized (lock) {
            TxSeg h = txUnacked.peekFirst();
            return h != null ? h.retries : 0;
        }
    }

    static int getPooledRxRingCountForTest() {
        return Math.max(0, POOLED_RX_RING_COUNT.get());
    }

    static void clearRxRingPoolForTest() {
        while (RX_RING_POOL.poll() != null) {
            POOLED_RX_RING_COUNT.decrementAndGet();
        }
        POOLED_RX_RING_COUNT.set(0);
    }

    private int dataPriority(int flags) {
        if ((flags & (FLAG_SYN | FLAG_FIN | FLAG_RST)) != 0) {
            return MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS;
        }
        return bulk ? MasqueH2Carrier.TX_PRIO_BULK : MasqueH2Carrier.TX_PRIO_INTERACTIVE;
    }

    static long computeSynRetryBackoffMs(int retryIndex, long carrierRttMs) {
        long base = Math.max(400L, carrierRttMs > 0L ? Math.min(1_500L, carrierRttMs * 2L) : 400L);
        int shift = Math.max(0, Math.min(retryIndex, 3));
        return Math.min(MAX_RTO_MS, base << shift);
    }

    private long effectiveMaxTxWindowLocked() {
        TxSeg head = txUnacked.peekFirst();
        int rtoRetries = head != null ? head.retries : 0;
        if (rtoRetries >= 2) {
            return Math.min(MAX_TX_IN_FLIGHT, 32_768L);
        }
        if (srttMs >= 600.0 || rtoRetries > 0) {
            return Math.min(MAX_TX_IN_FLIGHT, BULK_SMALL_WINDOW_TX_CAP);
        }
        if (!bulk) return MAX_TX_IN_FLIGHT;
        if (carrier != null && carrier.getPeerConnSendWindow() <= BULK_SMALL_WINDOW_THRESHOLD) {
            return BULK_SMALL_WINDOW_TX_CAP;
        }
        return MAX_TX_IN_FLIGHT;
    }

    long effectiveMaxTxWindowForTest() {
        synchronized (lock) {
            return effectiveMaxTxWindowLocked();
        }
    }

    void seedRttAndRetriesForTest(double srtt, int retries) {
        synchronized (lock) {
            this.srttMs = srtt;
            TxSeg head = txUnacked.peekFirst();
            if (head != null) {
                head.retries = retries;
            }
        }
    }

    private void restoreAckState(int prevAdvFree, int prevPending, long prevSince) {
        synchronized (lock) {
            if (closed) return;
            if (lastAdvertisedFree > prevAdvFree) {
                lastAdvertisedFree = prevAdvFree;
            }
            if (prevPending > 0) {
                pendingAckSegs = Math.max(pendingAckSegs, prevPending);
                if (pendingAckSinceMs == 0L) {
                    pendingAckSinceMs = prevSince > 0L ? prevSince : NetPacketCodec.nowMs();
                }
            }
        }
    }

    private void fireFlowClosedOnce(String reason) {
        if (listener != null && closedCallbackFired.compareAndSet(false, true)) {
            listener.onFlowClosed(this, reason);
        }
    }

    private void updateRttSampleLocked(long sampleMs) {
        long clamped = Math.max(1L, Math.min(MAX_RTO_MS, sampleMs));
        if (srttMs < 0.0) {
            srttMs = clamped;
            rttvarMs = clamped / 2.0;
        } else if ((srttMs > 200.0 || rttvarMs > 120.0) && clamped < (rtoMs * 0.25)) {
            srttMs = 0.5 * srttMs + 0.5 * clamped;
            rttvarMs = Math.max(clamped * 0.5, 0.5 * rttvarMs);
        } else {
            double err = Math.abs(srttMs - clamped);
            rttvarMs = 0.75 * rttvarMs + 0.25 * err;
            srttMs = 0.875 * srttMs + 0.125 * clamped;
        }
        long computed = Math.round(srttMs + Math.max(25.0, 4.0 * rttvarMs));
        rtoMs = Math.max(MIN_RTO_MS, Math.min(MAX_RTO_MS, computed));
    }

    private boolean pushRxDataLocked(long seq, byte[] buf, int off, int len, boolean fin) {
        if (rxEof) return false;
        if (fin) {
            long at = (seq + len) & 0xFFFFFFFFL;
            int dist = (int) (at - rcvNxt);
            if (dist >= 0 && dist <= MAX_OOO_BYTES && !hasFinSeq) {
                finSeq = at;
                hasFinSeq = true;
            }
        }
        int before = rxCount;
        if (len > 0) {
            int dist = (int) (seq - rcvNxt);
            if (dist < 0) {
                long trim = -((long) dist);
                if (trim >= len) {
                    len = 0;
                } else {
                    off += (int) trim;
                    len -= (int) trim;
                    seq = rcvNxt;
                    dist = 0;
                }
            }
            if (len > 0 && dist == 0) {
                int written = rxRingWriteLocked(buf, off, len);
                rcvNxt = (rcvNxt + written) & 0xFFFFFFFFL;
            } else if (len > 0 && dist > 0 && dist <= MAX_OOO_BYTES) {
                boolean dup = false;
                for (int i = 0; i < rxOoo.size(); i++) {
                    OooSeg existing = rxOoo.get(i);
                    if (existing.seq == seq && existing.data.length >= len) {
                        dup = true;
                        break;
                    }
                }
                if (!dup && rxOoo.size() < MAX_OOO_SEGMENTS && rxOooBytes + len <= MAX_OOO_BYTES) {
                    byte[] copy = new byte[len];
                    System.arraycopy(buf, off, copy, 0, len);
                    rxOoo.add(new OooSeg(seq, copy));
                    rxOooBytes += len;
                }
            }
        }
        drainRxOooLocked();
        return rxCount > before;
    }

    private void drainRxOooLocked() {
        boolean progressed = true;
        while (progressed && !rxOoo.isEmpty()) {
            progressed = false;
            Iterator<OooSeg> it = rxOoo.iterator();
            while (it.hasNext()) {
                OooSeg seg = it.next();
                int dist = (int) (seg.seq - rcvNxt);
                if (dist > 0) continue;
                int trim = -dist;
                int rem = seg.data.length - trim;
                if (rem <= 0) {
                    it.remove();
                    rxOooBytes -= seg.data.length;
                    progressed = true;
                    break;
                }
                int written = rxRingWriteLocked(seg.data, trim, rem);
                if (written <= 0) {
                    break;
                }
                rcvNxt = (rcvNxt + written) & 0xFFFFFFFFL;
                if (written >= rem) {
                    it.remove();
                    rxOooBytes -= seg.data.length;
                    progressed = true;
                }
                break;
            }
        }
        if (hasFinSeq && finSeq == rcvNxt) {
            rcvNxt = (rcvNxt + 1L) & 0xFFFFFFFFL;
            rxEof = true;
        }
    }

    private int rxRingWriteLocked(byte[] data, int off, int len) {
        int space = RX_BUF_MAX - rxCount;
        int toWrite = Math.min(len, space);
        if (toWrite <= 0) return 0;
        int needed = rxCount + toWrite;
        byte[] oldToReturn = null;
        if (rxRing == null) {
            if (needed <= RX_BUF_INITIAL) {
                rxRing = rentRxRing64k();
            } else {
                int cap = RX_BUF_INITIAL;
                while (cap < needed && cap < RX_BUF_MAX) {
                    cap = Math.min(RX_BUF_MAX, cap * 2);
                }
                rxRing = new byte[cap];
            }
            rxHead = 0;
            rxTail = 0;
        } else if (needed > rxRing.length) {
            int cap = rxRing.length;
            while (cap < needed && cap < RX_BUF_MAX) {
                cap = Math.min(RX_BUF_MAX, cap * 2);
            }
            byte[] grown = new byte[cap];
            if (rxCount > 0) {
                int first = Math.min(rxCount, rxRing.length - rxHead);
                System.arraycopy(rxRing, rxHead, grown, 0, first);
                int second = rxCount - first;
                if (second > 0) {
                    System.arraycopy(rxRing, 0, grown, first, second);
                }
            }
            oldToReturn = rxRing;
            rxRing = grown;
            rxHead = 0;
            rxTail = rxCount;
        }
        int ringLen = rxRing.length;
        int first = Math.min(toWrite, ringLen - rxTail);
        System.arraycopy(data, off, rxRing, rxTail, first);
        int second = toWrite - first;
        if (second > 0) {
            System.arraycopy(data, off + first, rxRing, 0, second);
        }
        rxTail = (rxTail + toWrite) % ringLen;
        rxCount += toWrite;
        if (oldToReturn != null && oldToReturn.length == RX_BUF_INITIAL) {
            returnRxRing(oldToReturn);
        }
        return toWrite;
    }

    private int rxRingReadLocked(byte[] dst, int off, int len, byte[][] shrinkOut) {
        int toRead = Math.min(len, rxCount);
        if (toRead <= 0 || rxRing == null) return 0;
        int ringLen = rxRing.length;
        int first = Math.min(toRead, ringLen - rxHead);
        System.arraycopy(rxRing, rxHead, dst, off, first);
        int second = toRead - first;
        if (second > 0) {
            System.arraycopy(rxRing, 0, dst, off + first, second);
        }
        rxHead = (rxHead + toRead) % ringLen;
        rxCount -= toRead;
        if (rxCount == 0) {
            rxHead = 0;
            rxTail = 0;
        }
        return toRead;
    }

    private byte[] detachRxRingLocked() {
        byte[] detached = rxRing;
        rxRing = null;
        rxHead = 0;
        rxTail = 0;
        rxCount = 0;
        return detached;
    }

    private static byte[] rentRxRing64k() {
        byte[] buf = RX_RING_POOL.poll();
        if (buf != null) {
            POOLED_RX_RING_COUNT.decrementAndGet();
            return buf;
        }
        return new byte[RX_BUF_INITIAL];
    }

    private static void returnRxRing(byte[] ring) {
        if (ring == null || ring.length != RX_BUF_INITIAL) return;
        while (true) {
            int cur = POOLED_RX_RING_COUNT.get();
            if (cur >= RX_RING_POOL_CAP) return;
            if (POOLED_RX_RING_COUNT.compareAndSet(cur, cur + 1)) {
                RX_RING_POOL.offer(ring);
                return;
            }
        }
    }

    private void parseInboundTcpOptionsLocked(byte[] buf, int start, int end, boolean isSyn) {
        for (int i = start; i < end; ) {
            int kind = buf[i] & 0xFF;
            if (kind == 0) break;
            if (kind == 1) {
                i++;
                continue;
            }
            if (i + 1 >= end) break;
            int optLen = buf[i + 1] & 0xFF;
            if (optLen < 2 || i + optLen > end) break;
            if (kind == 8 && optLen >= 10) {
                peerTsVal = (int) NetPacketCodec.readUint32(buf, i + 2);
                hasPeerTs = true;
            } else if (isSyn && kind == 4 && optLen == 2) {
                peerSackPermitted = true;
            } else if (isSyn && kind == 3 && optLen >= 3) {
                int shift = Math.min(14, buf[i + 2] & 0xFF);
                peerHasWndScale = true;
                peerWndScale = 1 << shift;
            } else if (isSyn && kind == 2 && optLen >= 4) {
                int peerMss = ((buf[i + 2] & 0xFF) << 8) | (buf[i + 3] & 0xFF);
                if (peerMss >= 536) {
                    effectiveMaxSeg = Math.min(maxTxSeg, Math.max(500, peerMss - 12));
                }
            }
            i += optLen;
        }
    }

    private void clearTxUnackedLocked() {
        TxSeg s;
        while ((s = txUnacked.pollFirst()) != null) {
            releaseTxSegSlab(s);
        }
    }

    private static void releaseTxSegSlab(TxSeg seg) {
        if (seg != null && seg.pooled && seg.buf != null) {
            releaseTxSlab(seg.buf);
        }
    }

    private static int wirePacketLen(byte[] pkt) {
        if (pkt == null || pkt.length < 20) return pkt == null ? 0 : pkt.length;
        int ver = (pkt[0] >>> 4) & 0x0F;
        if (ver == 6 && pkt.length >= 40) {
            return 40 + (((pkt[4] & 0xFF) << 8) | (pkt[5] & 0xFF));
        }
        return ((pkt[2] & 0xFF) << 8) | (pkt[3] & 0xFF);
    }

    private byte[] buildSegmentLocked(long seq, byte[] payload, int payOff, int payLen,
                                      int flags, boolean synPkt, long nowMs) {
        return buildSegmentLocked(seq, payload, payOff, payLen, flags, synPkt, nowMs, null);
    }

    private byte[] buildSegmentLocked(long seq, byte[] payload, int payOff, int payLen,
                                      int flags, boolean synPkt, long nowMs, byte[] targetBuf) {
        int tsNow = (int) Math.max(1L, nowMs);
        int sackCount = 0;
        long[] sackLeft = null;
        long[] sackRight = null;
        if (!synPkt && payLen == 0 && (flags & FLAG_ACK) != 0 && peerSackPermitted && !rxOoo.isEmpty()) {
            ArrayList<OooSeg> sorted = new ArrayList<>(rxOoo);
            sorted.sort((a, b) -> Integer.compare((int) (a.seq - rcvNxt), (int) (b.seq - rcvNxt)));
            sackLeft = new long[3];
            sackRight = new long[3];
            for (int i = 0; i < sorted.size(); i++) {
                OooSeg seg = sorted.get(i);
                if (seg.data == null || seg.data.length == 0) continue;
                int dist = (int) (seg.seq - rcvNxt);
                if (dist <= 0) continue;
                long sL = seg.seq & 0xFFFFFFFFL;
                long sR = (seg.seq + seg.data.length) & 0xFFFFFFFFL;
                if (sackCount > 0 && (int) (sackRight[sackCount - 1] - sL) >= 0) {
                    if ((int) (sR - sackRight[sackCount - 1]) > 0) {
                        sackRight[sackCount - 1] = sR;
                    }
                    continue;
                }
                if (sackCount >= 3) break;
                sackLeft[sackCount] = sL;
                sackRight[sackCount] = sR;
                sackCount++;
            }
        }
        int sackOptLen = sackCount > 0 ? (4 + sackCount * 8) : 0;
        int optLen = synPkt ? 24 : ((hasPeerTs ? 12 : 0) + sackOptLen);
        int tcpLen = TCP_HDR_LEN + optLen + payLen;
        int ipTotal = ipHdrLen + tcpLen;
        byte[] pkt;
        if (targetBuf != null && targetBuf.length >= ipTotal) {
            pkt = targetBuf;
            Arrays.fill(pkt, 0, ipHdrLen + TCP_HDR_LEN, (byte) 0);
        } else {
            pkt = new byte[ipTotal];
        }

        if (ipv6) {
            pkt[0] = 0x60;
            pkt[1] = 0x00;
            pkt[2] = 0x00;
            pkt[3] = 0x00;
            pkt[4] = (byte) (tcpLen >>> 8);
            pkt[5] = (byte) tcpLen;
            pkt[6] = 6;
            pkt[7] = 63;
            System.arraycopy(srcIp, 0, pkt, 8, 16);
            System.arraycopy(dstIp, 0, pkt, 24, 16);
        } else {
            int ipId = NEXT_IP_ID.getAndIncrement() & 0xFFFF;
            pkt[0] = 0x45;
            pkt[2] = (byte) (ipTotal >>> 8);
            pkt[3] = (byte) ipTotal;
            pkt[4] = (byte) (ipId >>> 8);
            pkt[5] = (byte) ipId;
            pkt[6] = 0x40;
            pkt[8] = 63;
            pkt[9] = 6;
            System.arraycopy(srcIp, 0, pkt, 12, 4);
            System.arraycopy(dstIp, 0, pkt, 16, 4);
            int ipSum = NetPacketCodec.ipChecksum(pkt, 0, IP_HDR_LEN);
            pkt[10] = (byte) (ipSum >>> 8);
            pkt[11] = (byte) ipSum;
        }

        int t = ipHdrLen;
        pkt[t] = (byte) (srcPort >>> 8);
        pkt[t + 1] = (byte) srcPort;
        pkt[t + 2] = (byte) (dstPort >>> 8);
        pkt[t + 3] = (byte) dstPort;
        NetPacketCodec.putUint32(pkt, t + 4, seq);
        NetPacketCodec.putUint32(pkt, t + 8, synPkt ? 0L : rcvNxt);
        pkt[t + 12] = (byte) (((TCP_HDR_LEN + optLen) / 4) << 4);
        pkt[t + 13] = (byte) (flags & 0xFF);

        int free = Math.max(0, RX_BUF_MAX - rxCount);
        lastAdvertisedFree = free;
        int wnd;
        if (synPkt) {
            wnd = 64_240; // Unscaled on SYN per RFC 7323 §2.2
        } else {
            wnd = peerHasWndScale
                    ? Math.min(65_535, free >>> WINDOW_SCALE_SHIFT)
                    : Math.min(65_535, free);
        }
        pkt[t + 14] = (byte) (wnd >>> 8);
        pkt[t + 15] = (byte) wnd;

        if (synPkt) {
            int o = t + TCP_HDR_LEN;
            pkt[o] = 0x02;
            pkt[o + 1] = 0x04;
            pkt[o + 2] = (byte) (advertisedMss >>> 8);
            pkt[o + 3] = (byte) advertisedMss;
            pkt[o + 4] = 0x01;
            pkt[o + 5] = 0x03;
            pkt[o + 6] = 0x03;
            pkt[o + 7] = WINDOW_SCALE_SHIFT;
            pkt[o + 8] = 0x01;
            pkt[o + 9] = 0x01;
            pkt[o + 10] = 0x08;
            pkt[o + 11] = 0x0A;
            NetPacketCodec.putUint32(pkt, o + 12, tsNow);
            NetPacketCodec.putUint32(pkt, o + 16, 0L);
            pkt[o + 20] = 0x01;
            pkt[o + 21] = 0x01;
            pkt[o + 22] = 0x04;
            pkt[o + 23] = 0x02;
        } else {
            int o = t + TCP_HDR_LEN;
            if (hasPeerTs) {
                pkt[o] = 0x01;
                pkt[o + 1] = 0x01;
                pkt[o + 2] = 0x08;
                pkt[o + 3] = 0x0A;
                NetPacketCodec.putUint32(pkt, o + 4, tsNow);
                NetPacketCodec.putUint32(pkt, o + 8, peerTsVal);
                o += 12;
            }
            if (sackCount > 0) {
                pkt[o] = 0x01;
                pkt[o + 1] = 0x01;
                pkt[o + 2] = 0x05;
                pkt[o + 3] = (byte) (2 + sackCount * 8);
                o += 4;
                for (int i = 0; i < sackCount; i++) {
                    NetPacketCodec.putUint32(pkt, o, sackLeft[i]);
                    NetPacketCodec.putUint32(pkt, o + 4, sackRight[i]);
                    o += 8;
                }
            }
        }

        if (payLen > 0 && payload != null) {
            System.arraycopy(payload, payOff, pkt, t + TCP_HDR_LEN + optLen, payLen);
        }
        int tcpSum = NetPacketCodec.transportChecksum(srcIp, dstIp, 6, pkt, t, tcpLen);
        pkt[t + 16] = (byte) (tcpSum >>> 8);
        pkt[t + 17] = (byte) tcpSum;
        return pkt;
    }

    private final class FlowInputStream extends InputStream {
        private final byte[] singleByte = new byte[1];
        private final byte[][] shrinkOut = new byte[1][];

        @Override
        public int read() throws IOException {
            int n = read(singleByte, 0, 1);
            return n < 0 ? -1 : (singleByte[0] & 0xFF);
        }

        @Override
        public int read(byte[] dst, int off, int len) throws IOException {
            if (dst == null) throw new NullPointerException("dst");
            if (off < 0 || len < 0 || off + len > dst.length) throw new IndexOutOfBoundsException();
            if (len == 0) return 0;

            int copied = 0;
            byte[] windowAck = null;
            int prevAdvFree = 0;
            int prevPending = 0;
            long prevSince = 0L;
            byte[] ringToReturn = null;
            byte[] shrunkRing = null;

            synchronized (lock) {
                while (rxCount == 0 && !rxEof && !closed) {
                    if (carrier != null && !carrier.isOpen()) {
                        closed = true;
                        rxEof = true;
                        break;
                    }
                    try {
                        // CryoRadio (CG64) event-driven idle I/O: zero periodic wakeups;
                        // onInboundPacket / closeGraceful / abort / onCarrierClosed always notifyAll().
                        lock.wait();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }
                if (rxCount == 0 || rxRing == null) {
                    ringToReturn = detachRxRingLocked();
                    return -1;
                }
                shrinkOut[0] = null;
                copied = rxRingReadLocked(dst, off, len, shrinkOut);
                shrunkRing = shrinkOut[0];
                shrinkOut[0] = null;
                lastActivityMs = NetPacketCodec.nowMs();
                if (!rxOoo.isEmpty() && !rxEof && !closed) {
                    drainRxOooLocked();
                }
                if (rxCount == 0 && (rxEof || closed)) {
                    ringToReturn = detachRxRingLocked();
                } else if (synAcked && !closed && !rxEof) {
                    int freeNow = RX_BUF_MAX - rxCount;
                    if ((lastAdvertisedFree <= RX_WINDOW_LOW_WATER_FREE
                            && (freeNow - lastAdvertisedFree) >= RX_WINDOW_UPDATE_DELTA)
                            || (freeNow - lastAdvertisedFree) >= 262_144) {
                        prevAdvFree = lastAdvertisedFree;
                        prevPending = pendingAckSegs;
                        prevSince = pendingAckSinceMs;
                        pendingAckSegs = 0;
                        pendingAckSinceMs = 0L;
                        byte[] slab = rentTxSlab();
                        windowAck = buildSegmentLocked(sndNxt, null, 0, 0, FLAG_ACK, false,
                                NetPacketCodec.nowMs(), slab);
                        if (windowAck != slab) {
                            releaseTxSlab(slab);
                        }
                    }
                }
            }

            if (shrunkRing != null) {
                returnRxRing(shrunkRing);
            }
            if (ringToReturn != null) {
                returnRxRing(ringToReturn);
            }
            if (windowAck != null && carrier != null) {
                boolean pooled = (windowAck.length == TX_SLAB_BYTES);
                int wireLen = pooled ? (((windowAck[0] >>> 4) & 0x0F) == 6
                        ? (40 + (((windowAck[4] & 0xFF) << 8) | (windowAck[5] & 0xFF)))
                        : (((windowAck[2] & 0xFF) << 8) | (windowAck[3] & 0xFF))) : windowAck.length;
                if (!carrier.enqueueOwnedIpPacket(windowAck, wireLen, pooled,
                        MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                    if (pooled) releaseTxSlab(windowAck);
                    restoreAckState(prevAdvFree, prevPending, prevSince);
                }
            }
            if (copied > 0) {
                long rxNow = NetPacketCodec.nowMs();
                totalRxBytes += copied;
                lastRxBytesAtMs = rxNow;
                pendingReplySinceMs = 0L;
                if (listener != null) {
                    listener.onFlowBytesRx(MasqueTcpFlow.this, copied);
                }
            }
            return copied;
        }

        @Override
        public void close() {
            closeGraceful();
        }
    }

    private final class FlowOutputStream extends OutputStream {
        private final byte[] singleByte = new byte[1];

        @Override
        public void write(int b) throws IOException {
            singleByte[0] = (byte) b;
            write(singleByte, 0, 1);
        }

        @Override
        public void write(byte[] src, int off, int len) throws IOException {
            if (src == null) throw new NullPointerException("src");
            if (off < 0 || len < 0 || off + len > src.length) throw new IndexOutOfBoundsException();
            if (len == 0) return;

            int pos = off;
            int end = off + len;
            int dataPrio = bulk ? MasqueH2Carrier.TX_PRIO_BULK : MasqueH2Carrier.TX_PRIO_INTERACTIVE;
            synchronized (writeLock) {
                long txRingStallSinceNs = 0L;
                while (pos < end) {
                    if (carrier == null || !carrier.isOpen()) {
                        throw new IOException("MASQUE H2 carrier closed");
                    }
                    if (!carrier.hasTxRingSpace(dataPrio)) {
                        long waitStartNs = System.nanoTime();
                        if (txRingStallSinceNs == 0L) {
                            txRingStallSinceNs = waitStartNs;
                        } else if (waitStartNs - txRingStallSinceNs >= ZERO_WINDOW_STALL_TIMEOUT_NS) {
                            abort("tx-ring-stall");
                            throw new IOException("MASQUE H2 TX ring stall timeout");
                        }
                        try {
                            carrier.awaitTxRingSpace(dataPrio, 50L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted");
                        }
                        if (carrier == null || !carrier.isOpen()) {
                            throw new IOException("MASQUE H2 carrier closed");
                        }
                        synchronized (lock) {
                            if (closed || finSent) {
                                throw new IOException("MASQUE TCP flow closed");
                            }
                        }
                        continue;
                    }
                    txRingStallSinceNs = 0L;
                    byte[] pkt;
                    int pktLen;
                    TxSeg seg;
                    int prevAdvFree;
                    int prevPending;
                    long prevSince;
                    int chunk;
                    int flags;
                    byte[] stallRingToReturn = null;
                    boolean zeroWindowTimedOut = false;

                    synchronized (lock) {
                        long zeroWindowSinceNs = 0L;
                        long lastObservedSndUna = sndUna;
                        while (!closed && !finSent) {
                            if (carrier == null || !carrier.isOpen()) {
                                throw new IOException("MASQUE H2 carrier closed");
                            }
                            long inFlight = (sndNxt - sndUna) & 0xFFFFFFFFL;
                            long limit = Math.max(effectiveMaxSeg * 4L,
                                    Math.min(peerAdvWnd, effectiveMaxTxWindowLocked()));
                            if (inFlight < limit) {
                                break;
                            }
                            long nowNs = System.nanoTime();
                            if (sndUna != lastObservedSndUna) {
                                lastObservedSndUna = sndUna;
                                zeroWindowSinceNs = nowNs;
                            } else if (zeroWindowSinceNs == 0L) {
                                zeroWindowSinceNs = nowNs;
                            } else if (nowNs - zeroWindowSinceNs >= ZERO_WINDOW_STALL_TIMEOUT_NS) {
                                closeReason = "zero-window-stall";
                                closed = true;
                                rxEof = true;
                                clearTxUnackedLocked();
                                rxOoo.clear();
                                rxOooBytes = 0;
                                stallRingToReturn = detachRxRingLocked();
                                lock.notifyAll();
                                zeroWindowTimedOut = true;
                                break;
                            }
                            try {
                                lock.wait(50L);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new IOException("interrupted");
                            }
                        }
                        if (zeroWindowTimedOut) {
                            pkt = null;
                            pktLen = 0;
                            seg = null;
                            prevAdvFree = 0;
                            prevPending = 0;
                            prevSince = 0L;
                            chunk = 0;
                            flags = 0;
                        } else {
                            if (closed || finSent) {
                                throw new IOException("MASQUE TCP flow closed");
                            }
                            long now = NetPacketCodec.nowMs();
                            lastActivityMs = now;
                            chunk = Math.min(effectiveMaxSeg, end - pos);
                            long segSeq = sndNxt;
                            sndNxt = (segSeq + chunk) & 0xFFFFFFFFL;
                            flags = (pos + chunk >= end) ? (FLAG_PSH | FLAG_ACK) : FLAG_ACK;
                            prevAdvFree = lastAdvertisedFree;
                            prevPending = pendingAckSegs;
                            prevSince = pendingAckSinceMs;
                            pendingAckSegs = 0;
                            pendingAckSinceMs = 0L;
                            // CryoRadio (CG64): build IP+TCP segment directly from src into a single
                            // immutable packet buffer owned by TxSeg (zero segCopy alloc, zero 2nd copy).
                            // Control ACKs/TUN packets reuse the bounded 1500B TX_SLAB_POOL inside
                            // packCoalescedDataFrameLocked so pooled slabs are never concurrently aliased.
                            int optLen = hasPeerTs ? 12 : 0;
                            int payStart = ipHdrLen + TCP_HDR_LEN + optLen;
                            pktLen = payStart + chunk;
                            pkt = buildSegmentLocked(segSeq, src, pos, chunk, flags, false, now, null);
                            seg = new TxSeg(segSeq, pkt, payStart, chunk, flags, now, false);
                            txUnacked.addLast(seg);
                        }
                    }
                    if (zeroWindowTimedOut) {
                        if (stallRingToReturn != null) {
                            returnRxRing(stallRingToReturn);
                        }
                        fireFlowClosedOnce("zero-window-stall");
                        throw new IOException("MASQUE TCP zero-window stall timeout");
                    }

                    int prio = dataPriority(flags);
                    if (!carrier.enqueueOwnedIpPacket(pkt, pktLen, false, prio)) {
                        synchronized (lock) {
                            if (txUnacked.peekLast() == seg) {
                                txUnacked.removeLast();
                                sndNxt = seg.seq;
                            }
                            if (!closed) {
                                if (lastAdvertisedFree > prevAdvFree) {
                                    lastAdvertisedFree = prevAdvFree;
                                }
                                if (prevPending > 0) {
                                    pendingAckSegs = Math.max(pendingAckSegs, prevPending);
                                    if (pendingAckSinceMs == 0L) {
                                        pendingAckSinceMs = prevSince;
                                    }
                                }
                            }
                        }
                        if (carrier == null || !carrier.isOpen()) {
                            throw new IOException("MASQUE H2 carrier closed");
                        }
                        try {
                            carrier.awaitTxRingSpace(prio, 50L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("interrupted");
                        }
                        continue;
                    }
                    if (listener != null) {
                        listener.onTxQueued();
                    }
                    pos += chunk;
                }
            }
            if (len > 0) {
                long txNow = NetPacketCodec.nowMs();
                totalTxBytes += len;
                if (pendingReplySinceMs == 0L) {
                    pendingReplySinceMs = txNow;
                }
            }
            if (listener != null) {
                listener.onBytesTx(len);
            }
        }

        @Override
        public void close() {
            sendFinHalfClose();
        }
    }

    private static final class TxSeg {
        final long seq;
        final byte[] buf;
        final int payOff;
        final int payLen;
        final int flags;
        final long firstSentMs;
        final boolean pooled;
        long lastSentMs;
        int retries;

        TxSeg(long seq, byte[] payload, int flags, long sentMs) {
            this(seq, payload, 0, payload != null ? payload.length : 0, flags, sentMs, false);
        }

        TxSeg(long seq, byte[] buf, int payOff, int payLen, int flags, long sentMs, boolean pooled) {
            this.seq = seq;
            this.buf = buf;
            this.payOff = payOff;
            this.payLen = payLen;
            this.flags = flags;
            this.firstSentMs = sentMs;
            this.lastSentMs = sentMs;
            this.pooled = pooled;
        }

        long endSeq() {
            int len = payLen;
            if ((flags & (FLAG_SYN | FLAG_FIN)) != 0) len += 1;
            return (seq + len) & 0xFFFFFFFFL;
        }
    }

    private static final class OooSeg {
        final long seq;
        final byte[] data;

        OooSeg(long seq, byte[] data) {
            this.seq = seq;
            this.data = data;
        }
    }

    /** Package-private IPv4/TCP/UDP packet and checksum helpers shared with {@link MasqueUdpSession}. */
    static final class NetPacketCodec {
        private static final int DEFAULT_TUNNEL_IPV4 = 0xAC100002; // 172.16.0.2

        private NetPacketCodec() {}

        static long nowMs() {
            return (System.nanoTime() / 1_000_000L) - MONOTONIC_ORIGIN_MS + 1_000L;
        }

        static byte[] intToIpv4Bytes(int hostOrder) {
            int ip = hostOrder != 0 ? hostOrder : DEFAULT_TUNNEL_IPV4;
            return new byte[]{
                    (byte) (ip >>> 24),
                    (byte) (ip >>> 16),
                    (byte) (ip >>> 8),
                    (byte) ip
            };
        }

        static byte[] copyIpv4(byte[] ip) {
            if (ip != null && ip.length == 4) {
                return new byte[]{ip[0], ip[1], ip[2], ip[3]};
            }
            return intToIpv4Bytes(DEFAULT_TUNNEL_IPV4);
        }

        static byte[] parseIpv4Literal(String host) {
            if (host == null || host.isEmpty() || host.indexOf(':') >= 0) return null;
            String s = host.trim();
            int oct = 0;
            int val = 0;
            int digits = 0;
            byte[] out = new byte[4];
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9') {
                    val = val * 10 + (c - '0');
                    if (val > 255 || ++digits > 3) return null;
                } else if (c == '.') {
                    if (digits == 0 || oct >= 3) return null;
                    out[oct++] = (byte) val;
                    val = 0;
                    digits = 0;
                } else {
                    return null;
                }
            }
            if (digits == 0 || oct != 3) return null;
            out[3] = (byte) val;
            return out;
        }

        static String formatIpv4(byte[] ip, int off) {
            return (ip[off] & 0xFF) + "." + (ip[off + 1] & 0xFF) + "."
                    + (ip[off + 2] & 0xFF) + "." + (ip[off + 3] & 0xFF);
        }

        static String formatIpv6(byte[] ip, int off) {
            int[] g = new int[8];
            for (int i = 0; i < 8; i++) {
                g[i] = ((ip[off + i * 2] & 0xFF) << 8) | (ip[off + i * 2 + 1] & 0xFF);
            }
            int bestStart = -1;
            int bestLen = 0;
            for (int i = 0; i < 8; ) {
                if (g[i] != 0) {
                    i++;
                    continue;
                }
                int j = i;
                while (j < 8 && g[j] == 0) j++;
                int run = j - i;
                if (run >= 2 && run > bestLen) {
                    bestStart = i;
                    bestLen = run;
                }
                i = j;
            }
            StringBuilder sb = new StringBuilder(39);
            for (int i = 0; i < 8; ) {
                if (i == bestStart) {
                    sb.append("::");
                    i += bestLen;
                    continue;
                }
                if (i > 0 && (bestStart < 0 || i != bestStart + bestLen)) {
                    sb.append(':');
                }
                sb.append(Integer.toHexString(g[i]));
                i++;
            }
            return sb.toString();
        }

        static String formatIp(byte[] ip, int off, int len) {
            if (ip == null || off < 0 || off + len > ip.length) return "";
            if (len == 4) return formatIpv4(ip, off);
            if (len == 16) return formatIpv6(ip, off);
            return "";
        }

        static long flowKey(byte[] ip, int ipOff, int remotePort, int localPort) {
            long ipBits = ((long) (ip[ipOff] & 0xFF) << 24)
                    | ((long) (ip[ipOff + 1] & 0xFF) << 16)
                    | ((long) (ip[ipOff + 2] & 0xFF) << 8)
                    | ((long) (ip[ipOff + 3] & 0xFF));
            return (ipBits << 32) | ((long) (remotePort & 0xFFFF) << 16) | (localPort & 0xFFFFL);
        }

        static long readUint32(byte[] b, int off) {
            return ((long) (b[off] & 0xFF) << 24)
                    | ((long) (b[off + 1] & 0xFF) << 16)
                    | ((long) (b[off + 2] & 0xFF) << 8)
                    | ((long) (b[off + 3] & 0xFF));
        }

        static void putUint32(byte[] b, int off, long v) {
            b[off] = (byte) ((v >>> 24) & 0xFFL);
            b[off + 1] = (byte) ((v >>> 16) & 0xFFL);
            b[off + 2] = (byte) ((v >>> 8) & 0xFFL);
            b[off + 3] = (byte) (v & 0xFFL);
        }

        static int ipChecksum(byte[] buf, int off, int len) {
            long sum = 0L;
            for (int i = 0; i + 1 < len; i += 2) {
                sum += ((buf[off + i] & 0xFF) << 8) | (buf[off + i + 1] & 0xFF);
            }
            if ((len & 1) != 0) {
                sum += (buf[off + len - 1] & 0xFF) << 8;
            }
            while ((sum >>> 16) != 0L) {
                sum = (sum & 0xFFFFL) + (sum >>> 16);
            }
            return (int) (~sum & 0xFFFFL);
        }

        static int transportChecksum(byte[] srcIp, byte[] dstIp, int proto,
                                     byte[] buf, int off, int len) {
            long sum = 0L;
            for (int i = 0; i + 1 < srcIp.length; i += 2) {
                sum += ((srcIp[i] & 0xFF) << 8) | (srcIp[i + 1] & 0xFF);
            }
            for (int i = 0; i + 1 < dstIp.length; i += 2) {
                sum += ((dstIp[i] & 0xFF) << 8) | (dstIp[i + 1] & 0xFF);
            }
            sum += proto & 0xFF;
            sum += (len >>> 16) & 0xFFFF;
            sum += len & 0xFFFF;
            for (int i = 0; i + 1 < len; i += 2) {
                sum += ((buf[off + i] & 0xFF) << 8) | (buf[off + i + 1] & 0xFF);
            }
            if ((len & 1) != 0) {
                sum += (buf[off + len - 1] & 0xFF) << 8;
            }
            while ((sum >>> 16) != 0L) {
                sum = (sum & 0xFFFFL) + (sum >>> 16);
            }
            return (int) (~sum & 0xFFFFL);
        }

        static byte[] buildIpv4UdpPacket(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort,
                                         byte[] payload, int payOff, int payLen) {
            int total = IP_HDR_LEN + 8 + payLen;
            byte[] pkt = new byte[total];
            buildIpv4UdpPacketInto(pkt, srcIp, dstIp, srcPort, dstPort, payload, payOff, payLen);
            return pkt;
        }

        static int buildIpv4UdpPacketInto(byte[] pkt, byte[] srcIp, byte[] dstIp, int srcPort, int dstPort,
                                          byte[] payload, int payOff, int payLen) {
            int udpLen = 8 + payLen;
            int total = IP_HDR_LEN + udpLen;
            int ipId = NEXT_IP_ID.getAndIncrement() & 0xFFFF;
            pkt[0] = 0x45;
            pkt[1] = 0;
            pkt[2] = (byte) (total >>> 8);
            pkt[3] = (byte) total;
            pkt[4] = (byte) (ipId >>> 8);
            pkt[5] = (byte) ipId;
            pkt[6] = 0x40;
            pkt[7] = 0;
            pkt[8] = 63;
            pkt[9] = 17;
            pkt[10] = 0;
            pkt[11] = 0;
            System.arraycopy(srcIp, 0, pkt, 12, 4);
            System.arraycopy(dstIp, 0, pkt, 16, 4);
            int ipSum = ipChecksum(pkt, 0, IP_HDR_LEN);
            pkt[10] = (byte) (ipSum >>> 8);
            pkt[11] = (byte) ipSum;

            pkt[20] = (byte) (srcPort >>> 8);
            pkt[21] = (byte) srcPort;
            pkt[22] = (byte) (dstPort >>> 8);
            pkt[23] = (byte) dstPort;
            pkt[24] = (byte) (udpLen >>> 8);
            pkt[25] = (byte) udpLen;
            pkt[26] = 0;
            pkt[27] = 0;
            if (payLen > 0) {
                System.arraycopy(payload, payOff, pkt, 28, payLen);
            }
            int udpSum = transportChecksum(srcIp, dstIp, 17, pkt, 20, udpLen);
            if (udpSum == 0) udpSum = 0xFFFF; // RFC 768
            pkt[26] = (byte) (udpSum >>> 8);
            pkt[27] = (byte) udpSum;
            return total;
        }
    }
}
