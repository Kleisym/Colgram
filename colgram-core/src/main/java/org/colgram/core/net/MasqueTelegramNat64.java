package org.colgram.core.net;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Pure-Java stateful TCP NAT64 + DC2/DC4 {@code :5222 -> :443} port translator for WARP V2
 * ({@code tun0}) Telegram DC traffic.
 *
 * <p>Cloudflare WARP MASQUE {@code cf-connect-ip} blackholes raw IPv4 TCP SYN to Telegram DC2/DC4
 * ({@code 149.154.167.x}) and IPv6 {@code :5222} to DC2/DC4, while IPv6 {@code :443}/{@code :80}
 * succeeds reliably across DC1..DC5. This translator:
 * <ul>
 *   <li>Rejects non-matching packets in O(1) with zero heap allocations and zero locking.</li>
 *   <li>Translates outbound IPv4 TCP packets destined for Telegram DC1..5/media/API endpoints to
 *       IPv6 using {@link MasqueUdpSession#mapTelegramIpv4ToIpv6(byte[])}, clamping SYN MSS to
 *       {@value #MAX_IPV6_TCP_MSS} bytes to fit inside the {@value #MAX_IPV6_PACKET_LEN}-byte
 *       WARP tunnel MTU and rewriting DC2/DC4 {@code :5222} to {@code :443}.</li>
 *   <li>Rewrites outbound native IPv6 TCP packets to DC2/DC4 {@code :5222} to {@code :443}.</li>
 *   <li>Allocates distinct mapped source ports in {@code 61000..65000} (disjoint from Android's
 *       {@code 32768..60999} ephemeral range) so simultaneous flows to aliased IPs and native IPv6
 *       {@code :443} sockets never collide.</li>
 *   <li>Translates matching inbound IPv6 replies back to valid IPv4 (with SYN-ACK MSS clamping)
 *       or original IPv6 {@code :5222}, preserving RFC 791/8200/9293 checksums.</li>
 * </ul>
 */
public final class MasqueTelegramNat64 {

    public static final int MAX_ENTRIES = 512;
    public static final long IDLE_TIMEOUT_MS = 180_000L;
    public static final long CLOSING_TIMEOUT_MS = 20_000L;
    public static final int MAX_IPV6_TCP_MSS = 1220;
    public static final int MAX_IPV6_PACKET_LEN = 1280;

    static final int NAT_PORT_MIN = 61_000;
    static final int NAT_PORT_MAX = 65_000;
    private static final int NAT_PORT_SPAN = NAT_PORT_MAX - NAT_PORT_MIN + 1;
    private static final long LAZY_SWEEP_INTERVAL_MS = 10_000L;

    private static final int PROTO_TCP = 6;
    private static final int PORT_HTTPS = 443;
    private static final int PORT_ALT_MTPROTO = 5222;
    private static final int TCP_FLAG_FIN = 0x01;
    private static final int TCP_FLAG_SYN = 0x02;
    private static final int TCP_FLAG_RST = 0x04;
    private static final int TCP_FLAG_ACK = 0x10;

    private final Object lock = new Object();
    private final LongSupplier clockMs;
    private final HashMap<ForwardKey, NatEntry> forwardMap = new HashMap<>(64);
    private final HashMap<ReverseKey, NatEntry> reverseMap = new HashMap<>(64);
    private final boolean[] usedMappedPorts = new boolean[NAT_PORT_SPAN];
    private final ReverseKey inboundProbe = new ReverseKey();
    private final ForwardKey outboundProbeV4 = new ForwardKey(false);
    private final ForwardKey outboundProbeV6 = new ForwardKey(true);
    private final AtomicInteger nextIpId = new AtomicInteger(1);

    private volatile byte[] tunnelIpv6;
    private volatile int activeEntries;
    private int nextMappedPort = NAT_PORT_MIN;
    private long lastSweepMs;

    public MasqueTelegramNat64() {
        this(MasqueTcpFlow.NetPacketCodec::nowMs);
    }

    public MasqueTelegramNat64(LongSupplier clockMs) {
        this.clockMs = (clockMs != null) ? clockMs : MasqueTcpFlow.NetPacketCodec::nowMs;
    }

    /**
     * Installs or updates the local WARP tunnel IPv6 address (16-byte defensive copy).
     * Passing {@code null} or a non-16-byte array disables IPv4-&gt;IPv6 translation.
     */
    public void setTunnelIpv6(byte[] v6) {
        byte[] copy = (v6 != null && v6.length == 16) ? Arrays.copyOf(v6, 16) : null;
        byte[] prev = this.tunnelIpv6;
        this.tunnelIpv6 = copy;
        if (prev != null && !Arrays.equals(prev, copy)) {
            clear();
        }
    }

    /** True when a valid 16-byte tunnel IPv6 address is configured for IPv4-&gt;IPv6 NAT64. */
    public boolean hasTunnelIpv6() {
        return tunnelIpv6 != null;
    }

    /** Clears all active NAT flow entries while preserving the configured tunnel IPv6 address. */
    public void clear() {
        synchronized (lock) {
            forwardMap.clear();
            reverseMap.clear();
            Arrays.fill(usedMappedPorts, false);
            activeEntries = 0;
            lastSweepMs = 0L;
        }
    }

    /** Returns the current number of tracked NAT flow entries. */
    public int activeEntryCount() {
        return activeEntries;
    }

    /**
     * Translates an outbound TUN IP packet if it targets a Telegram DC IPv4 endpoint (to IPv6)
     * or a Telegram DC2/DC4 IPv6 {@code :5222} endpoint (to {@code :443}).
     *
     * <p>Never mutates {@code pkt}. Returns {@code null} for all non-matching, fragmented,
     * malformed, or oversized packets so callers can forward them untouched.
     */
    public byte[] translateOutbound(byte[] pkt, int off, int len) {
        if (pkt == null || off < 0 || len < 40 || off + len > pkt.length) {
            return null;
        }
        int ver = (pkt[off] >>> 4) & 0x0F;
        if (ver == 4) {
            return translateOutboundIpv4(pkt, off, len, null);
        }
        if (ver == 6) {
            return translateOutboundIpv6(pkt, off, len, null);
        }
        return null;
    }

    /**
     * Zero-allocation variant of {@link #translateOutbound(byte[], int, int)}.
     *
     * @return translated byte length written into {@code outBuf}, or {@code 0} when untouched.
     */
    public int translateOutboundInto(byte[] pkt, int off, int len, byte[] outBuf) {
        if (pkt == null || outBuf == null || off < 0 || len < 40 || off + len > pkt.length) {
            return 0;
        }
        int ver = (pkt[off] >>> 4) & 0x0F;
        if (ver == 4) {
            return translateOutboundIpv4Into(pkt, off, len, outBuf);
        }
        if (ver == 6) {
            return translateOutboundIpv6Into(pkt, off, len, outBuf);
        }
        return 0;
    }

    /**
     * Translates an inbound IPv6 TCP packet from a Telegram DC back to its original IPv4 4-tuple
     * or original IPv6 {@code :5222} port when matched in the active NAT table.
     *
     * <p>Never mutates {@code pkt}. Returns {@code null} in O(1) with zero allocations for all
     * non-matching packets.
     */
    public byte[] translateInbound(byte[] pkt, int off, int len) {
        return translateInboundInternal(pkt, off, len, null) == null ? null : lastInboundAlloc.get();
    }

    private final ThreadLocal<byte[]> lastInboundAlloc = new ThreadLocal<>();

    /**
     * Zero-allocation variant of {@link #translateInbound(byte[], int, int)}.
     *
     * @return translated byte length written into {@code outBuf}, or {@code 0} when untouched.
     */
    public int translateInboundInto(byte[] pkt, int off, int len, byte[] outBuf) {
        if (outBuf == null) {
            return 0;
        }
        Integer n = translateInboundInternal(pkt, off, len, outBuf);
        return n != null ? n.intValue() : 0;
    }

    private Integer translateInboundInternal(byte[] pkt, int off, int len, byte[] outBuf) {
        if (pkt == null || off < 0 || len < 60 || off + len > pkt.length) {
            return null;
        }
        if (activeEntries == 0) {
            return null;
        }
        if (((pkt[off] >>> 4) & 0x0F) != 6) {
            return null;
        }
        if ((pkt[off + 6] & 0xFF) != PROTO_TCP) {
            return null;
        }
        int payloadLen = readUint16(pkt, off + 4);
        if (payloadLen < 20 || 40 + payloadLen > len) {
            return null;
        }
        int tcpOff = off + 40;
        int srcPort = readUint16(pkt, tcpOff);
        int dstPort = readUint16(pkt, tcpOff + 2);
        if (dstPort < NAT_PORT_MIN || dstPort > NAT_PORT_MAX) {
            return null;
        }
        if (!isTelegramDcIpv6(pkt, off + 8)) {
            return null;
        }
        int tcpHdrLen = ((pkt[tcpOff + 12] >>> 4) & 0x0F) * 4;
        if (tcpHdrLen < 20 || tcpHdrLen > payloadLen) {
            return null;
        }
        int tcpFlags = pkt[tcpOff + 13] & 0xFF;

        final boolean ipv6PortRewrite;
        final byte[] origSrcIp;
        final byte[] origDstIp;
        final int origSrcPort;
        final int origDstPort;
        synchronized (lock) {
            inboundProbe.set(dstPort, pkt, off + 8, srcPort);
            NatEntry entry = reverseMap.get(inboundProbe);
            if (entry == null) {
                return null;
            }
            if (!bytesEqual(pkt, off + 24, entry.localTunnelV6, 0, 16)) {
                return null;
            }
            entry.lastSeenMs = clockMs.getAsLong();
            if ((tcpFlags & (TCP_FLAG_FIN | TCP_FLAG_RST)) != 0) {
                entry.closing = true;
            }
            ipv6PortRewrite = entry.ipv6PortRewrite;
            origSrcIp = entry.origSrcIp;
            origDstIp = entry.origDstIp;
            origSrcPort = entry.origSrcPort;
            origDstPort = entry.origDstPort;
        }

        if (ipv6PortRewrite) {
            int outLen = 40 + payloadLen;
            if (outBuf != null && outBuf.length < outLen) {
                return null;
            }
            byte[] out = outBuf != null ? outBuf : new byte[outLen];
            System.arraycopy(pkt, off, out, 0, outLen);
            writeUint16(out, 40, origDstPort);
            writeUint16(out, 42, origSrcPort);
            out[40 + 16] = 0;
            out[40 + 17] = 0;
            int tcpSum = tcpChecksum(out, 8, out, 24, 16, out, 40, payloadLen);
            writeUint16(out, 40 + 16, tcpSum);
            if (outBuf == null) lastInboundAlloc.set(out);
            return outLen;
        }

        int totalLen = 20 + payloadLen;
        if (totalLen > 65_535 || (outBuf != null && outBuf.length < totalLen)) {
            return null;
        }
        byte[] out = outBuf != null ? outBuf : new byte[totalLen];
        int ipId = nextIpId.getAndIncrement() & 0xFFFF;
        out[0] = 0x45; // IPv4, IHL=5 (20 bytes)
        out[1] = 0x00;
        writeUint16(out, 2, totalLen);
        writeUint16(out, 4, ipId);
        out[6] = 0x40; // DF
        out[7] = 0x00;
        out[8] = 64;   // TTL
        out[9] = PROTO_TCP;
        out[10] = 0x00;
        out[11] = 0x00;
        System.arraycopy(origDstIp, 0, out, 12, 4); // src = original Telegram IPv4
        System.arraycopy(origSrcIp, 0, out, 16, 4); // dst = local TUN IPv4
        int ipSum = ipv4HeaderChecksum(out, 0, 20);
        writeUint16(out, 10, ipSum);

        System.arraycopy(pkt, tcpOff, out, 20, payloadLen);
        writeUint16(out, 20, origDstPort);
        writeUint16(out, 22, origSrcPort);
        if ((tcpFlags & TCP_FLAG_SYN) != 0) {
            clampTcpMss(out, 20, tcpHdrLen, MAX_IPV6_TCP_MSS);
        }
        out[20 + 16] = 0;
        out[20 + 17] = 0;
        int tcpSum = tcpChecksum(out, 12, out, 16, 4, out, 20, payloadLen);
        writeUint16(out, 20 + 16, tcpSum);
        if (outBuf == null) lastInboundAlloc.set(out);
        return totalLen;
    }

    private final ThreadLocal<byte[]> lastOutboundAlloc = new ThreadLocal<>();

    private int translateOutboundIpv4Into(byte[] pkt, int off, int len, byte[] outBuf) {
        byte[] r = translateOutboundIpv4(pkt, off, len, outBuf);
        return r != null ? (outBuf != null ? (40 + readUint16(outBuf, 4)) : r.length) : 0;
    }

    private int translateOutboundIpv6Into(byte[] pkt, int off, int len, byte[] outBuf) {
        byte[] r = translateOutboundIpv6(pkt, off, len, outBuf);
        return r != null ? (outBuf != null ? (40 + readUint16(outBuf, 4)) : r.length) : 0;
    }

    private byte[] translateOutboundIpv4(byte[] pkt, int off, int len, byte[] outBuf) {
        int ihl = (pkt[off] & 0x0F) * 4;
        if (ihl < 20 || len < ihl + 20) {
            return null;
        }
        if ((pkt[off + 9] & 0xFF) != PROTO_TCP) {
            return null;
        }
        int totalLen = readUint16(pkt, off + 2);
        if (totalLen < ihl + 20 || totalLen > len) {
            return null;
        }
        int flagsFrag = readUint16(pkt, off + 6);
        if ((flagsFrag & 0x3FFF) != 0) {
            return null; // Fragmented IPv4 (MF or non-zero fragment offset)
        }
        byte[] tV6 = this.tunnelIpv6;
        if (tV6 == null) {
            return null;
        }
        if (!isTelegramDcIpv4(pkt, off + 16)) {
            return null;
        }
        int tcpLen = totalLen - ihl;
        if (40 + tcpLen > MAX_IPV6_PACKET_LEN) {
            return null; // Preserve oversized segment untouched rather than dropping
        }
        int tcpOff = off + ihl;
        int tcpHdrLen = ((pkt[tcpOff + 12] >>> 4) & 0x0F) * 4;
        if (tcpHdrLen < 20 || tcpHdrLen > tcpLen) {
            return null;
        }

        int origSrcPort = readUint16(pkt, tcpOff);
        int origDstPort = readUint16(pkt, tcpOff + 2);
        if (origSrcPort == 0 || origDstPort == 0) {
            return null;
        }
        int tcpFlags = pkt[tcpOff + 13] & 0xFF;
        boolean isSyn = (tcpFlags & TCP_FLAG_SYN) != 0;
        boolean isPureSyn = (tcpFlags & (TCP_FLAG_SYN | TCP_FLAG_ACK)) == TCP_FLAG_SYN;
        boolean isFinOrRst = (tcpFlags & (TCP_FLAG_FIN | TCP_FLAG_RST)) != 0;
        boolean isRst = (tcpFlags & TCP_FLAG_RST) != 0;

        final int outSrcPort;
        final int outDstPort;
        final byte[] outDstV6;
        final byte[] outSrcV6;
        synchronized (lock) {
            long nowMs = clockMs.getAsLong();
            // CryoRadio (CG64): probe forwardMap FIRST with reusable key (0 allocs on steady-state packets).
            outboundProbeV4.set(pkt, off + 12, origSrcPort, pkt, off + 16, origDstPort);
            NatEntry entry = forwardMap.get(outboundProbeV4);
            if (entry != null && !isPureSyn) {
                entry.lastSeenMs = nowMs;
                if (isFinOrRst) {
                    entry.closing = true;
                }
            } else {
                byte[] mappedV6 = MasqueUdpSession.mapTelegramIpv4ToIpv6Shared(
                        pkt[off + 16] & 0xFF, pkt[off + 17] & 0xFF,
                        pkt[off + 18] & 0xFF, pkt[off + 19] & 0xFF);
                if (mappedV6 == null || mappedV6.length != 16) {
                    return null;
                }
                int mappedDstPort = normalizeTelegramDstPort(mappedV6, origDstPort);
                if (entry != null
                        && (entry.closing
                                || !Arrays.equals(entry.mappedDstV6, mappedV6)
                                || entry.mappedDstPort != mappedDstPort
                                || !Arrays.equals(entry.localTunnelV6, tV6))) {
                    removeEntryLocked(entry);
                    entry = null;
                }
                if (entry == null) {
                    if (isRst) {
                        return null;
                    }
                    ensureCapacityLocked(nowMs);
                    int allocatedPort = allocMappedPortLocked();
                    byte[] origSrcV4 = new byte[]{
                            pkt[off + 12], pkt[off + 13], pkt[off + 14], pkt[off + 15]
                    };
                    byte[] origDstV4 = new byte[]{
                            pkt[off + 16], pkt[off + 17], pkt[off + 18], pkt[off + 19]
                    };
                    ForwardKey fwdKey = new ForwardKey(false, origSrcV4, origSrcPort, origDstV4, origDstPort);
                    ReverseKey revKey = new ReverseKey(allocatedPort, mappedV6, mappedDstPort);
                    entry = new NatEntry(
                            false,
                            fwdKey,
                            revKey,
                            origSrcV4,
                            origDstV4,
                            origSrcPort,
                            origDstPort,
                            tV6,
                            mappedV6,
                            allocatedPort,
                            mappedDstPort,
                            nowMs,
                            isFinOrRst);
                    insertEntryLocked(entry);
                } else {
                    entry.lastSeenMs = nowMs;
                    if (isFinOrRst) {
                        entry.closing = true;
                    }
                }
            }
            outSrcPort = entry.mappedSrcPort;
            outDstPort = entry.mappedDstPort;
            outDstV6 = entry.mappedDstV6;
            outSrcV6 = entry.localTunnelV6;
        }

        int outLen = 40 + tcpLen;
        if (outBuf != null && outBuf.length < outLen) {
            return null;
        }
        byte[] out = outBuf != null ? outBuf : new byte[outLen];
        out[0] = 0x60; // IPv6, TC=0, FlowLabel=0
        out[1] = 0x00;
        out[2] = 0x00;
        out[3] = 0x00;
        writeUint16(out, 4, tcpLen);
        out[6] = PROTO_TCP;
        out[7] = 64; // Hop Limit
        System.arraycopy(outSrcV6, 0, out, 8, 16);
        System.arraycopy(outDstV6, 0, out, 24, 16);
        System.arraycopy(pkt, tcpOff, out, 40, tcpLen);
        writeUint16(out, 40, outSrcPort);
        writeUint16(out, 42, outDstPort);
        if (isSyn) {
            clampTcpMss(out, 40, tcpHdrLen, MAX_IPV6_TCP_MSS);
        }
        out[40 + 16] = 0;
        out[40 + 17] = 0;
        int tcpSum = tcpChecksum(out, 8, out, 24, 16, out, 40, tcpLen);
        writeUint16(out, 40 + 16, tcpSum);
        return out;
    }

    private byte[] translateOutboundIpv6(byte[] pkt, int off, int len, byte[] outBuf) {
        if (len < 60) {
            return null;
        }
        if ((pkt[off + 6] & 0xFF) != PROTO_TCP) {
            return null; // Only direct TCP; skips extension/fragment headers
        }
        int payloadLen = readUint16(pkt, off + 4);
        if (payloadLen < 20 || 40 + payloadLen > len) {
            return null;
        }
        int tcpOff = off + 40;
        int origDstPort = readUint16(pkt, tcpOff + 2);
        if (origDstPort != PORT_ALT_MTPROTO) {
            return null;
        }
        if (!isTelegramDcIpv6(pkt, off + 24)) {
            return null;
        }
        int tcpHdrLen = ((pkt[tcpOff + 12] >>> 4) & 0x0F) * 4;
        if (tcpHdrLen < 20 || tcpHdrLen > payloadLen) {
            return null;
        }

        int origSrcPort = readUint16(pkt, tcpOff);
        if (origSrcPort == 0) {
            return null;
        }
        int tcpFlags = pkt[tcpOff + 13] & 0xFF;
        boolean isPureSyn = (tcpFlags & (TCP_FLAG_SYN | TCP_FLAG_ACK)) == TCP_FLAG_SYN;
        boolean isFinOrRst = (tcpFlags & (TCP_FLAG_FIN | TCP_FLAG_RST)) != 0;
        boolean isRst = (tcpFlags & TCP_FLAG_RST) != 0;

        final int outSrcPort;
        synchronized (lock) {
            long nowMs = clockMs.getAsLong();
            outboundProbeV6.set(pkt, off + 8, origSrcPort, pkt, off + 24, origDstPort);
            NatEntry entry = forwardMap.get(outboundProbeV6);
            if (entry != null && isPureSyn && entry.closing) {
                removeEntryLocked(entry);
                entry = null;
            }
            if (entry == null) {
                if (isRst) {
                    return null;
                }
                ensureCapacityLocked(nowMs);
                int allocatedPort = allocMappedPortLocked();
                byte[] origSrcV6 = Arrays.copyOfRange(pkt, off + 8, off + 24);
                byte[] origDstV6 = Arrays.copyOfRange(pkt, off + 24, off + 40);
                ForwardKey fwdKey = new ForwardKey(true, origSrcV6, origSrcPort, origDstV6, origDstPort);
                ReverseKey revKey = new ReverseKey(allocatedPort, origDstV6, PORT_HTTPS);
                entry = new NatEntry(
                        true,
                        fwdKey,
                        revKey,
                        origSrcV6,
                        origDstV6,
                        origSrcPort,
                        origDstPort,
                        origSrcV6,
                        origDstV6,
                        allocatedPort,
                        PORT_HTTPS,
                        nowMs,
                        isFinOrRst);
                insertEntryLocked(entry);
            } else {
                entry.lastSeenMs = nowMs;
                if (isFinOrRst) {
                    entry.closing = true;
                }
            }
            outSrcPort = entry.mappedSrcPort;
        }

        int outLen = 40 + payloadLen;
        if (outBuf != null && outBuf.length < outLen) {
            return null;
        }
        byte[] out = outBuf != null ? outBuf : new byte[outLen];
        System.arraycopy(pkt, off, out, 0, outLen);
        writeUint16(out, 40, outSrcPort);
        writeUint16(out, 42, PORT_HTTPS);
        out[40 + 16] = 0;
        out[40 + 17] = 0;
        int tcpSum = tcpChecksum(out, 8, out, 24, 16, out, 40, payloadLen);
        writeUint16(out, 40 + 16, tcpSum);
        return out;
    }

    private void ensureCapacityLocked(long nowMs) {
        if (forwardMap.size() >= MAX_ENTRIES
                || lastSweepMs == 0L
                || nowMs < lastSweepMs
                || (nowMs - lastSweepMs) >= LAZY_SWEEP_INTERVAL_MS) {
            evictExpiredLocked(nowMs);
        }
        while (forwardMap.size() >= MAX_ENTRIES) {
            NatEntry oldestClosing = null;
            NatEntry oldestAny = null;
            for (NatEntry e : forwardMap.values()) {
                if (oldestAny == null || e.lastSeenMs < oldestAny.lastSeenMs) {
                    oldestAny = e;
                }
                if (e.closing && (oldestClosing == null || e.lastSeenMs < oldestClosing.lastSeenMs)) {
                    oldestClosing = e;
                }
            }
            NatEntry victim = (oldestClosing != null) ? oldestClosing : oldestAny;
            if (victim == null) {
                break;
            }
            removeEntryLocked(victim);
        }
    }

    private void evictExpiredLocked(long nowMs) {
        lastSweepMs = nowMs;
        if (forwardMap.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<ForwardKey, NatEntry>> it = forwardMap.entrySet().iterator();
        while (it.hasNext()) {
            NatEntry e = it.next().getValue();
            long ageMs = nowMs - e.lastSeenMs;
            if (ageMs < 0L) {
                e.lastSeenMs = nowMs;
                continue;
            }
            long limitMs = e.closing ? CLOSING_TIMEOUT_MS : IDLE_TIMEOUT_MS;
            if (ageMs >= limitMs) {
                it.remove();
                reverseMap.remove(e.reverseKey);
                releaseMappedPortLocked(e.mappedSrcPort);
            }
        }
        activeEntries = forwardMap.size();
    }

    private void insertEntryLocked(NatEntry entry) {
        forwardMap.put(entry.forwardKey, entry);
        reverseMap.put(entry.reverseKey, entry);
        usedMappedPorts[entry.mappedSrcPort - NAT_PORT_MIN] = true;
        activeEntries = forwardMap.size();
    }

    private void removeEntryLocked(NatEntry entry) {
        forwardMap.remove(entry.forwardKey);
        reverseMap.remove(entry.reverseKey);
        releaseMappedPortLocked(entry.mappedSrcPort);
        activeEntries = forwardMap.size();
    }

    private void releaseMappedPortLocked(int port) {
        int idx = port - NAT_PORT_MIN;
        if (idx >= 0 && idx < usedMappedPorts.length) {
            usedMappedPorts[idx] = false;
        }
    }

    private int allocMappedPortLocked() {
        for (int tries = 0; tries < NAT_PORT_SPAN; tries++) {
            int port = nextMappedPort++;
            if (nextMappedPort > NAT_PORT_MAX) {
                nextMappedPort = NAT_PORT_MIN;
            }
            if (!usedMappedPorts[port - NAT_PORT_MIN]) {
                return port;
            }
        }
        int fallback = nextMappedPort++;
        if (nextMappedPort > NAT_PORT_MAX) {
            nextMappedPort = NAT_PORT_MIN;
        }
        return fallback;
    }

    /**
     * Rewrites {@code 5222 -> 443} when {@code dstIpv6} belongs to any official Telegram DC IPv6
     * prefix; leaves all other ports and destinations unchanged.
     */
    public static int normalizeTelegramDstPort(byte[] dstIpv6, int dstPort) {
        if (dstPort == PORT_ALT_MTPROTO && isTelegramDcIpv6(dstIpv6)) {
            return PORT_HTTPS;
        }
        return dstPort;
    }

    /** True when the 16-byte IPv6 address belongs to Telegram European DC2 or DC4. */
    public static boolean isDc2OrDc4Ipv6(byte[] addr) {
        return addr != null && addr.length == 16 && isDc2OrDc4Ipv6(addr, 0);
    }

    /** Zero-allocation check whether {@code buf[off..off+15]} is a Telegram DC2/DC4 IPv6 address. */
    public static boolean isDc2OrDc4Ipv6(byte[] buf, int off) {
        if (buf == null || off < 0 || off + 16 > buf.length) {
            return false;
        }
        if ((buf[off] & 0xFF) != 0x20 || (buf[off + 1] & 0xFF) != 0x01) {
            return false;
        }
        int b2 = buf[off + 2] & 0xFF;
        int b3 = buf[off + 3] & 0xFF;
        int b4 = buf[off + 4] & 0xFF;
        int b5 = buf[off + 5] & 0xFF;
        // 2001:067c:04e8::/48 (Telegram DC2 f002:: & DC4 f004::)
        if (b2 == 0x06 && b3 == 0x7C && b4 == 0x04 && b5 == 0xE8) {
            return true;
        }
        // Legacy 2001:0b28:f23d:f002:: / f004::
        if (b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && b5 == 0x3D) {
            int group3 = ((buf[off + 6] & 0xFF) << 8) | (buf[off + 7] & 0xFF);
            return group3 == 0xF002 || group3 == 0xF004;
        }
        return false;
    }

    /** True when the 16-byte IPv6 address belongs to any official Telegram DC IPv6 prefix. */
    public static boolean isTelegramDcIpv6(byte[] addr) {
        return addr != null && addr.length == 16 && isTelegramDcIpv6(addr, 0);
    }

    /** Zero-allocation check whether {@code buf[off..off+15]} is a Telegram DC IPv6 address. */
    public static boolean isTelegramDcIpv6(byte[] buf, int off) {
        if (buf == null || off < 0 || off + 16 > buf.length) {
            return false;
        }
        if ((buf[off] & 0xFF) != 0x20 || (buf[off + 1] & 0xFF) != 0x01) {
            return false;
        }
        int b2 = buf[off + 2] & 0xFF;
        int b3 = buf[off + 3] & 0xFF;
        int b4 = buf[off + 4] & 0xFF;
        int b5 = buf[off + 5] & 0xFF;
        if (b2 == 0x06 && b3 == 0x7C && b4 == 0x04 && b5 == 0xE8) {
            return true;
        }
        return b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && ((b5 & 0xFE) == 0x3C || b5 == 0x3F);
    }

    /** Zero-allocation check whether {@code buf[off..off+3]} is in a Telegram DC IPv4 range. */
    public static boolean isTelegramDcIpv4(byte[] buf, int off) {
        if (buf == null || off < 0 || off + 4 > buf.length) {
            return false;
        }
        int a = buf[off] & 0xFF;
        int b = buf[off + 1] & 0xFF;
        int c = buf[off + 2] & 0xFF;
        if (a == 149 && b == 154 && (c & 0xF0) == 160) {
            return true;
        }
        if (a == 91 && b == 108 && ((c >= 4 && c <= 23) || (c >= 56 && c <= 59))) {
            return true;
        }
        if (a == 95 && b == 161 && (c & 0xF0) == 64) {
            return true;
        }
        if (a == 185 && b == 76 && c == 151) {
            return true;
        }
        return a == 194 && b == 221 && c == 250;
    }

    /** True when {@code pkt[off..off+len-1]} is a TCP packet with the SYN flag set. */
    public static boolean isTcpSyn(byte[] pkt, int off, int len) {
        if (pkt == null || off < 0 || len < 40 || off + len > pkt.length) {
            return false;
        }
        int ver = (pkt[off] >>> 4) & 0x0F;
        if (ver == 6) {
            if (len < 60 || (pkt[off + 6] & 0xFF) != PROTO_TCP) {
                return false;
            }
            return (pkt[off + 40 + 13] & TCP_FLAG_SYN) != 0;
        }
        if (ver == 4) {
            int ihl = (pkt[off] & 0x0F) * 4;
            if (ihl < 20 || len < ihl + 20 || (pkt[off + 9] & 0xFF) != PROTO_TCP) {
                return false;
            }
            return (pkt[off + ihl + 13] & TCP_FLAG_SYN) != 0;
        }
        return false;
    }

    /** Formats a concise single-line summary of an outbound translation for rate-limited logging. */
    public static String describeTranslation(byte[] origPkt, int origOff, int origLen, byte[] natOut) {
        if (origPkt == null || natOut == null || origOff < 0 || origLen < 40
                || origOff + origLen > origPkt.length || natOut.length < 60) {
            return "translated";
        }
        int origVer = (origPkt[origOff] >>> 4) & 0x0F;
        String origDst;
        int origSrcPort;
        int origDstPort;
        if (origVer == 4) {
            int ihl = (origPkt[origOff] & 0x0F) * 4;
            if (ihl < 20 || origLen < ihl + 20) return "translated";
            origDst = MasqueTcpFlow.NetPacketCodec.formatIpv4(origPkt, origOff + 16);
            origSrcPort = readUint16(origPkt, origOff + ihl);
            origDstPort = readUint16(origPkt, origOff + ihl + 2);
        } else if (origVer == 6 && origLen >= 60) {
            origDst = "[" + MasqueTcpFlow.NetPacketCodec.formatIpv6(origPkt, origOff + 24) + "]";
            origSrcPort = readUint16(origPkt, origOff + 40);
            origDstPort = readUint16(origPkt, origOff + 42);
        } else {
            return "translated";
        }
        String newDst = "[" + MasqueTcpFlow.NetPacketCodec.formatIpv6(natOut, 24) + "]";
        int newSrcPort = readUint16(natOut, 40);
        int newDstPort = readUint16(natOut, 42);
        return origDst + ":" + origDstPort + " -> " + newDst + ":" + newDstPort
                + " (sport " + origSrcPort + "->" + newSrcPort + ")";
    }

    /** Clamps any TCP MSS option ({@code kind=2, len=4}) in {@code pkt[tcpOff..tcpOff+tcpHdrLen-1]} to {@code <= maxMss}. */
    static void clampTcpMss(byte[] pkt, int tcpOff, int tcpHdrLen, int maxMss) {
        int end = tcpOff + tcpHdrLen;
        int i = tcpOff + 20;
        while (i < end) {
            int kind = pkt[i] & 0xFF;
            if (kind == 0) {
                return;
            }
            if (kind == 1) {
                i++;
                continue;
            }
            if (i + 1 >= end) {
                return;
            }
            int optLen = pkt[i + 1] & 0xFF;
            if (optLen < 2 || i + optLen > end) {
                return;
            }
            if (kind == 2 && optLen == 4) {
                int origMss = readUint16(pkt, i + 2);
                if (origMss > maxMss) {
                    writeUint16(pkt, i + 2, maxMss);
                }
                return;
            }
            i += optLen;
        }
    }

    /** Computes RFC 791 16-bit one's-complement checksum over {@code buf[off..off+len-1]}. */
    public static int ipv4HeaderChecksum(byte[] buf, int off, int len) {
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

    /**
     * Computes RFC 793 / RFC 8200 TCP checksum over the IPv4 ({@code addrLen=4}) or IPv6
     * ({@code addrLen=16}) pseudo-header and TCP segment {@code tcp[tcpOff..tcpOff+tcpLen-1]}.
     */
    public static int tcpChecksum(byte[] srcIp, int srcOff,
                                  byte[] dstIp, int dstOff,
                                  int addrLen,
                                  byte[] tcp, int tcpOff, int tcpLen) {
        long sum = 0L;
        for (int i = 0; i + 1 < addrLen; i += 2) {
            sum += ((srcIp[srcOff + i] & 0xFF) << 8) | (srcIp[srcOff + i + 1] & 0xFF);
        }
        for (int i = 0; i + 1 < addrLen; i += 2) {
            sum += ((dstIp[dstOff + i] & 0xFF) << 8) | (dstIp[dstOff + i + 1] & 0xFF);
        }
        sum += PROTO_TCP;
        sum += (tcpLen >>> 16) & 0xFFFF;
        sum += tcpLen & 0xFFFF;
        for (int i = 0; i + 1 < tcpLen; i += 2) {
            sum += ((tcp[tcpOff + i] & 0xFF) << 8) | (tcp[tcpOff + i + 1] & 0xFF);
        }
        if ((tcpLen & 1) != 0) {
            sum += (tcp[tcpOff + tcpLen - 1] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0L) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (int) (~sum & 0xFFFFL);
    }

    private static int readUint16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static void writeUint16(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 1] = (byte) (value & 0xFF);
    }

    private static boolean bytesEqual(byte[] a, int aOff, byte[] b, int bOff, int len) {
        for (int i = 0; i < len; i++) {
            if (a[aOff + i] != b[bOff + i]) {
                return false;
            }
        }
        return true;
    }

    private static final class ForwardKey {
        final boolean ipv6;
        final byte[] srcIp;
        int srcPort;
        final byte[] dstIp;
        int dstPort;
        int hash;

        ForwardKey(boolean ipv6) {
            this.ipv6 = ipv6;
            int addrLen = ipv6 ? 16 : 4;
            this.srcIp = new byte[addrLen];
            this.dstIp = new byte[addrLen];
        }

        ForwardKey(boolean ipv6, byte[] srcIp, int srcPort, byte[] dstIp, int dstPort) {
            this.ipv6 = ipv6;
            this.srcIp = srcIp;
            this.srcPort = srcPort;
            this.dstIp = dstIp;
            this.dstPort = dstPort;
            this.hash = computeHash(ipv6, srcIp, srcPort, dstIp, dstPort);
        }

        void set(byte[] srcBuf, int srcOff, int srcPort, byte[] dstBuf, int dstOff, int dstPort) {
            System.arraycopy(srcBuf, srcOff, this.srcIp, 0, this.srcIp.length);
            System.arraycopy(dstBuf, dstOff, this.dstIp, 0, this.dstIp.length);
            this.srcPort = srcPort;
            this.dstPort = dstPort;
            this.hash = computeHash(ipv6, this.srcIp, srcPort, this.dstIp, dstPort);
        }

        private static int computeHash(boolean ipv6, byte[] srcIp, int srcPort, byte[] dstIp, int dstPort) {
            int h = ipv6 ? 1 : 0;
            h = 31 * h + Arrays.hashCode(srcIp);
            h = 31 * h + srcPort;
            h = 31 * h + Arrays.hashCode(dstIp);
            h = 31 * h + dstPort;
            return h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ForwardKey)) return false;
            ForwardKey o = (ForwardKey) obj;
            return hash == o.hash
                    && ipv6 == o.ipv6
                    && srcPort == o.srcPort
                    && dstPort == o.dstPort
                    && Arrays.equals(srcIp, o.srcIp)
                    && Arrays.equals(dstIp, o.dstIp);
        }
    }

    private static final class ReverseKey {
        int mappedSrcPort;
        final byte[] mappedDstV6;
        int mappedDstPort;
        int hash;

        ReverseKey() {
            this.mappedDstV6 = new byte[16];
        }

        ReverseKey(int mappedSrcPort, byte[] mappedDstV6, int mappedDstPort) {
            this.mappedDstV6 = Arrays.copyOf(mappedDstV6, 16);
            this.mappedSrcPort = mappedSrcPort;
            this.mappedDstPort = mappedDstPort;
            this.hash = computeHash(mappedSrcPort, this.mappedDstV6, mappedDstPort);
        }

        void set(int mappedSrcPort, byte[] srcBuf, int srcOff, int mappedDstPort) {
            this.mappedSrcPort = mappedSrcPort;
            System.arraycopy(srcBuf, srcOff, this.mappedDstV6, 0, 16);
            this.mappedDstPort = mappedDstPort;
            this.hash = computeHash(mappedSrcPort, this.mappedDstV6, mappedDstPort);
        }

        private static int computeHash(int mappedSrcPort, byte[] dstV6, int mappedDstPort) {
            int h = mappedSrcPort;
            h = 31 * h + mappedDstPort;
            for (int i = 0; i < 16; i++) {
                h = 31 * h + (dstV6[i] & 0xFF);
            }
            return h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ReverseKey)) return false;
            ReverseKey o = (ReverseKey) obj;
            return mappedSrcPort == o.mappedSrcPort
                    && mappedDstPort == o.mappedDstPort
                    && Arrays.equals(mappedDstV6, o.mappedDstV6);
        }
    }

    private static final class NatEntry {
        final boolean ipv6PortRewrite;
        final ForwardKey forwardKey;
        final ReverseKey reverseKey;
        final byte[] origSrcIp;
        final byte[] origDstIp;
        final int origSrcPort;
        final int origDstPort;
        final byte[] localTunnelV6;
        final byte[] mappedDstV6;
        final int mappedSrcPort;
        final int mappedDstPort;
        long lastSeenMs;
        boolean closing;

        NatEntry(boolean ipv6PortRewrite,
                 ForwardKey forwardKey,
                 ReverseKey reverseKey,
                 byte[] origSrcIp,
                 byte[] origDstIp,
                 int origSrcPort,
                 int origDstPort,
                 byte[] localTunnelV6,
                 byte[] mappedDstV6,
                 int mappedSrcPort,
                 int mappedDstPort,
                 long lastSeenMs,
                 boolean closing) {
            this.ipv6PortRewrite = ipv6PortRewrite;
            this.forwardKey = forwardKey;
            this.reverseKey = reverseKey;
            this.origSrcIp = origSrcIp;
            this.origDstIp = origDstIp;
            this.origSrcPort = origSrcPort;
            this.origDstPort = origDstPort;
            this.localTunnelV6 = localTunnelV6;
            this.mappedDstV6 = mappedDstV6;
            this.mappedSrcPort = mappedSrcPort;
            this.mappedDstPort = mappedDstPort;
            this.lastSeenMs = lastSeenMs;
            this.closing = closing;
        }
    }
}
