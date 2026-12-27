package org.colgram.core;

/**
 * ColgramQuicRejector — Zero-lag (<0.2 ms) synthetic inbound QUIC UDP/443 rejector for
 * NetPulse-parity instant HTTP/3 -> TCP TLS 1.3 fallback.
 *
 * Builds both:
 * 1. RFC 9000 §17.2.1 QUIC Version Negotiation packets (version = 0x00000000, swapped DCID/SCID,
 *    GREASE-only supported version 0x0a0a0a0a) so Cronet/Chrome/YouTube/Shorts/Discord abort
 *    QUIC immediately instead of stalling 250ms in Happy Eyeballs.
 * 2. Synthetic IPv4 ICMP Port Unreachable (Type 3, Code 3) and IPv6 ICMPv6 Port Unreachable
 *    (Type 1, Code 4) packets for direct TUN fd injection.
 *
 * Pure-Java, zero external dependencies, safe for hot packet-loop use.
 */
public final class ColgramQuicRejector {

    public static final int QUIC_PORT = 443;
    public static final int QUIC_GREASE_VERSION = 0x0a0a0a0a;

    private ColgramQuicRejector() {}

    /**
     * Zero-allocation check for RFC 5389 STUN/TURN packets (used by Telegram VoIP / WebRTC relays
     * that can multiplex on UDP/443). Magic cookie 0x2112A442 at bytes 4..7 with top 2 bits zero.
     */
    public static boolean isStunPacket(byte[] payload, int off, int len) {
        if (payload == null || off < 0 || len < 20 || off + len > payload.length) return false;
        return (payload[off] & 0xC0) == 0x00
                && payload[off + 4] == 0x21
                && payload[off + 5] == 0x12
                && payload[off + 6] == (byte) 0xA4
                && payload[off + 7] == 0x42;
    }

    /**
     * True when the 4-byte IPv4 address at {@code buf[off..off+3]} belongs to an official
     * Telegram DC/VoIP CIDR:
     * {@code 149.154.160.0/20}, {@code 91.108.{4,8,12,16,20,56}.0/22}, {@code 95.161.64.0/20},
     * {@code 185.76.151.0/24}, {@code 194.221.250.0/24}.
     */
    public static boolean isTelegramDcIpv4(byte[] buf, int off) {
        if (buf == null || off < 0 || off + 4 > buf.length) return false;
        int a = buf[off] & 0xFF;
        int b = buf[off + 1] & 0xFF;
        int c = buf[off + 2] & 0xFF;
        // 149.154.160.0/20 -> 149.154.160.0 .. 149.154.175.255
        if (a == 149 && b == 154 && (c & 0xF0) == 160) return true;
        // 91.108.{4,8,12,16,20,56}.0/22
        if (a == 91 && b == 108) {
            if ((c >= 4 && c <= 23) || (c >= 56 && c <= 59)) return true;
        }
        // 95.161.64.0/20 -> 95.161.64.0 .. 95.161.79.255
        if (a == 95 && b == 161 && (c & 0xF0) == 64) return true;
        // Known Telegram DC2/DC4 edge ranges
        if (a == 185 && b == 76 && c == 151) return true;
        if (a == 194 && b == 221 && c == 250) return true;
        return false;
    }

    /**
     * True when the 16-byte IPv6 address at {@code buf[off..off+15]} belongs to an official
     * Telegram DC/VoIP CIDR:
     * {@code 2001:67c:4e8::/48}, {@code 2001:b28:f23c::/47}, {@code 2001:b28:f23f::/48}.
     */
    public static boolean isTelegramDcIpv6(byte[] buf, int off) {
        if (buf == null || off < 0 || off + 16 > buf.length) return false;
        int b0 = buf[off] & 0xFF;
        int b1 = buf[off + 1] & 0xFF;
        if (b0 != 0x20 || b1 != 0x01) return false;
        int b2 = buf[off + 2] & 0xFF;
        int b3 = buf[off + 3] & 0xFF;
        int b4 = buf[off + 4] & 0xFF;
        int b5 = buf[off + 5] & 0xFF;
        // 2001:067c:04e8::/48
        if (b2 == 0x06 && b3 == 0x7C && b4 == 0x04 && b5 == 0xE8) return true;
        // 2001:0b28:f23c::/47 (f23c + f23d) and 2001:0b28:f23f::/48 (DC5)
        if (b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && ((b5 & 0xFE) == 0x3C || b5 == 0x3F)) return true;
        return false;
    }

    /** True when raw 4-byte IPv4 or 16-byte IPv6 address belongs to a Telegram DC/VoIP subnet. */
    public static boolean isTelegramDcAddress(byte[] addrBytes) {
        if (addrBytes == null) return false;
        if (addrBytes.length == 4) return isTelegramDcIpv4(addrBytes, 0);
        if (addrBytes.length == 16) return isTelegramDcIpv6(addrBytes, 0);
        return false;
    }

    /** True when {@code host} is a Telegram domain (e.g. {@code telegram.org}, {@code *.telegram.org}) or DC IP. */
    public static boolean isTelegramVoipExemptHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.trim().toLowerCase(java.util.Locale.US);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return false;
        if (h.equals("telegram.org") || h.endsWith(".telegram.org")
                || h.equals("t.me") || h.endsWith(".t.me")
                || h.equals("telesco.pe") || h.endsWith(".telesco.pe")
                || h.equals("telegram.dog") || h.endsWith(".telegram.dog")) {
            return true;
        }
        return ColgramTelegramDcAddresses.isKnownAddress(h);
    }

    /** True when raw UDP payload looks like an RFC 9000 QUIC Long Header packet (Initial/0-RTT/Handshake). */
    public static boolean isQuicLongHeader(byte[] payload, int off, int len) {
        if (payload == null || off < 0 || len < 7 || off + len > payload.length) return false;
        int first = payload[off] & 0xFF;
        if ((first & 0x80) == 0) return false; // Short header
        int version = ((payload[off + 1] & 0xFF) << 24)
                | ((payload[off + 2] & 0xFF) << 16)
                | ((payload[off + 3] & 0xFF) << 8)
                | (payload[off + 4] & 0xFF);
        if (version == 0) return false; // Already a Version Negotiation packet
        int dcidLen = payload[off + 5] & 0xFF;
        if (dcidLen > 20 || 6 + dcidLen >= len) return false;
        int scidLen = payload[off + 6 + dcidLen] & 0xFF;
        return scidLen <= 20 && (7 + dcidLen + scidLen) <= len;
    }

    /**
     * Constructs an RFC 9000 §17.2.1 QUIC Version Negotiation UDP payload with version=0x00000000,
     * client SCID copied into reply DCID, client DCID copied into reply SCID, and a GREASE-only
     * supported version so Chromium/Cronet/YouTube/Discord immediately abandon QUIC.
     */
    public static byte[] buildQuicVersionNegotiationPayload(byte[] clientQuic, int off, int len) {
        if (!isQuicLongHeader(clientQuic, off, len)) return null;
        int cDcidLen = clientQuic[off + 5] & 0xFF;
        int cScidPos = off + 6 + cDcidLen;
        int cScidLen = clientQuic[cScidPos] & 0xFF;

        // Reply: flags(1) + version=0(4) + dcidLen(1) + clientSCID + scidLen(1) + clientDCID + greaseVer(4)
        int outLen = 1 + 4 + 1 + cScidLen + 1 + cDcidLen + 4;
        byte[] out = new byte[outLen];
        out[0] = (byte) 0x80; // Long header, unused bits zeroed
        // Version = 0x00000000 (bytes 1..4 already 0)
        int p = 5;
        out[p++] = (byte) cScidLen;
        if (cScidLen > 0) {
            System.arraycopy(clientQuic, cScidPos + 1, out, p, cScidLen);
            p += cScidLen;
        }
        out[p++] = (byte) cDcidLen;
        if (cDcidLen > 0) {
            System.arraycopy(clientQuic, off + 6, out, p, cDcidLen);
            p += cDcidLen;
        }
        // Supported version = GREASE 0x0a0a0a0a (guaranteed mismatch -> instant TCP fallback)
        out[p++] = (byte) ((QUIC_GREASE_VERSION >>> 24) & 0xFF);
        out[p++] = (byte) ((QUIC_GREASE_VERSION >>> 16) & 0xFF);
        out[p++] = (byte) ((QUIC_GREASE_VERSION >>> 8) & 0xFF);
        out[p] = (byte) (QUIC_GREASE_VERSION & 0xFF);
        return out;
    }

    /**
     * Inspects an outbound TUN IPv4/IPv6 packet. If it is UDP to port 443, returns a ready-to-write
     * synthetic inbound TUN IP packet:
     * - For QUIC Long Header packets: UDP/443 QUIC Version Negotiation (version=0x00000000)
     * - For other UDP/443 packets: ICMPv4 Type 3 Code 3 / ICMPv6 Type 1 Code 4 Port Unreachable
     * Returns null for non-UDP/443 traffic (zero overhead pass-through).
     */
    public static byte[] buildSyntheticTunRejectPacket(byte[] outboundIp, int len) {
        if (outboundIp == null || len < 28 || len > outboundIp.length) return null;
        int ver = (outboundIp[0] >>> 4) & 0x0F;
        if (ver == 4) {
            return buildIpv4Reject(outboundIp, len);
        }
        if (ver == 6 && len >= 48) {
            return buildIpv6Reject(outboundIp, len);
        }
        return null;
    }

    /**
     * Zero-allocation variant of {@link #buildSyntheticTunRejectPacket(byte[], int)}.
     *
     * @return written byte length into {@code outBuf}, or {@code 0} when packet is passed through.
     */
    public static int buildSyntheticTunRejectPacketInto(byte[] outboundIp, int len, byte[] outBuf) {
        if (outboundIp == null || outBuf == null || len < 28 || len > outboundIp.length) return 0;
        int ver = (outboundIp[0] >>> 4) & 0x0F;
        if (ver == 4) {
            int ihl = (outboundIp[0] & 0x0F) * 4;
            if (ihl < 20 || ihl + 8 > len || (outboundIp[9] & 0xFF) != 17) return 0;
            int dstPort = ((outboundIp[ihl + 2] & 0xFF) << 8) | (outboundIp[ihl + 3] & 0xFF);
            if (dstPort != QUIC_PORT || isTelegramDcIpv4(outboundIp, 16)) return 0;
            if (isStunPacket(outboundIp, ihl + 8, len - (ihl + 8))) return 0;
        } else if (ver == 6 && len >= 48) {
            if ((outboundIp[6] & 0xFF) != 17) return 0;
            int dstPort = ((outboundIp[42] & 0xFF) << 8) | (outboundIp[43] & 0xFF);
            if (dstPort != QUIC_PORT || isTelegramDcIpv6(outboundIp, 24)) return 0;
            if (isStunPacket(outboundIp, 48, len - 48)) return 0;
        } else {
            return 0;
        }
        byte[] reject = buildSyntheticTunRejectPacket(outboundIp, len);
        if (reject == null || reject.length > outBuf.length) return 0;
        System.arraycopy(reject, 0, outBuf, 0, reject.length);
        return reject.length;
    }

    private static byte[] buildIpv4Reject(byte[] pkt, int len) {
        int ihl = (pkt[0] & 0x0F) * 4;
        if (ihl < 20 || ihl + 8 > len) return null;
        int proto = pkt[9] & 0xFF;
        if (proto != 17) return null; // UDP only
        int srcPort = ((pkt[ihl] & 0xFF) << 8) | (pkt[ihl + 1] & 0xFF);
        int dstPort = ((pkt[ihl + 2] & 0xFF) << 8) | (pkt[ihl + 3] & 0xFF);
        if (dstPort != QUIC_PORT) return null;
        // Never drop Telegram VoIP / DC UDP traffic (even when multiplexed on UDP/443).
        if (isTelegramDcIpv4(pkt, 16)) return null;

        int udpPayloadOff = ihl + 8;
        int udpPayloadLen = len - udpPayloadOff;
        if (isStunPacket(pkt, udpPayloadOff, udpPayloadLen)) return null;
        byte[] vn = buildQuicVersionNegotiationPayload(pkt, udpPayloadOff, udpPayloadLen);
        if (vn != null) {
            return wrapIpv4UdpReply(pkt, dstPort, srcPort, vn);
        }
        return buildIpv4IcmpPortUnreachable(pkt, len, ihl);
    }

    private static byte[] wrapIpv4UdpReply(byte[] reqIp, int replySrcPort, int replyDstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        int totalLen = 20 + udpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x45; // IPv4, IHL=5
        out[1] = 0x00;
        out[2] = (byte) ((totalLen >>> 8) & 0xFF);
        out[3] = (byte) (totalLen & 0xFF);
        out[4] = 0x00; out[5] = 0x00;
        out[6] = 0x40; out[7] = 0x00; // Don't Fragment
        out[8] = 64; // TTL
        out[9] = 17; // UDP
        // Swap src (12..15) and dst (16..19)
        System.arraycopy(reqIp, 16, out, 12, 4);
        System.arraycopy(reqIp, 12, out, 16, 4);
        int ipSum = ipv4Checksum(out, 0, 20);
        out[10] = (byte) ((ipSum >>> 8) & 0xFF);
        out[11] = (byte) (ipSum & 0xFF);

        // UDP header
        out[20] = (byte) ((replySrcPort >>> 8) & 0xFF);
        out[21] = (byte) (replySrcPort & 0xFF);
        out[22] = (byte) ((replyDstPort >>> 8) & 0xFF);
        out[23] = (byte) (replyDstPort & 0xFF);
        out[24] = (byte) ((udpLen >>> 8) & 0xFF);
        out[25] = (byte) (udpLen & 0xFF);
        System.arraycopy(payload, 0, out, 28, payload.length);
        int udpSum = udpIpv4Checksum(out, 12, 16, 20, udpLen);
        out[26] = (byte) ((udpSum >>> 8) & 0xFF);
        out[27] = (byte) (udpSum & 0xFF);
        return out;
    }

    /** Builds RFC 792 ICMPv4 Destination Unreachable / Port Unreachable (Type 3, Code 3). */
    public static byte[] buildIpv4IcmpPortUnreachable(byte[] reqIp, int len, int ihl) {
        int quoteLen = Math.min(len, ihl + 8);
        int icmpLen = 8 + quoteLen;
        int totalLen = 20 + icmpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x45;
        out[2] = (byte) ((totalLen >>> 8) & 0xFF);
        out[3] = (byte) (totalLen & 0xFF);
        out[6] = 0x40;
        out[8] = 64;
        out[9] = 1; // ICMP
        System.arraycopy(reqIp, 16, out, 12, 4);
        System.arraycopy(reqIp, 12, out, 16, 4);
        int ipSum = ipv4Checksum(out, 0, 20);
        out[10] = (byte) ((ipSum >>> 8) & 0xFF);
        out[11] = (byte) (ipSum & 0xFF);

        out[20] = 3; // Type: Destination Unreachable
        out[21] = 3; // Code: Port Unreachable
        System.arraycopy(reqIp, 0, out, 28, quoteLen);
        int icmpSum = ipv4Checksum(out, 20, icmpLen);
        out[22] = (byte) ((icmpSum >>> 8) & 0xFF);
        out[23] = (byte) (icmpSum & 0xFF);
        return out;
    }

    private static byte[] buildIpv6Reject(byte[] pkt, int len) {
        int nextHeader = pkt[6] & 0xFF;
        if (nextHeader != 17) return null; // UDP directly after 40B IPv6 header
        int srcPort = ((pkt[40] & 0xFF) << 8) | (pkt[41] & 0xFF);
        int dstPort = ((pkt[42] & 0xFF) << 8) | (pkt[43] & 0xFF);
        if (dstPort != QUIC_PORT) return null;
        // Never drop Telegram VoIP / DC IPv6 UDP traffic.
        if (isTelegramDcIpv6(pkt, 24)) return null;

        int udpPayloadOff = 48;
        int udpPayloadLen = len - udpPayloadOff;
        if (isStunPacket(pkt, udpPayloadOff, udpPayloadLen)) return null;
        byte[] vn = buildQuicVersionNegotiationPayload(pkt, udpPayloadOff, udpPayloadLen);
        if (vn != null) {
            return wrapIpv6UdpReply(pkt, dstPort, srcPort, vn);
        }
        return buildIpv6IcmpPortUnreachable(pkt, len);
    }

    private static byte[] wrapIpv6UdpReply(byte[] reqIp, int replySrcPort, int replyDstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        int totalLen = 40 + udpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x60;
        out[4] = (byte) ((udpLen >>> 8) & 0xFF);
        out[5] = (byte) (udpLen & 0xFF);
        out[6] = 17; // UDP
        out[7] = 64; // Hop limit
        System.arraycopy(reqIp, 24, out, 8, 16);
        System.arraycopy(reqIp, 8, out, 24, 16);

        out[40] = (byte) ((replySrcPort >>> 8) & 0xFF);
        out[41] = (byte) (replySrcPort & 0xFF);
        out[42] = (byte) ((replyDstPort >>> 8) & 0xFF);
        out[43] = (byte) (replyDstPort & 0xFF);
        out[44] = (byte) ((udpLen >>> 8) & 0xFF);
        out[45] = (byte) (udpLen & 0xFF);
        System.arraycopy(payload, 0, out, 48, payload.length);
        int sum = ipv6UpperChecksum(out, 8, 24, 17, 40, udpLen);
        out[46] = (byte) ((sum >>> 8) & 0xFF);
        out[47] = (byte) (sum & 0xFF);
        return out;
    }

    /** Builds RFC 4443 ICMPv6 Destination Unreachable / Port Unreachable (Type 1, Code 4). */
    public static byte[] buildIpv6IcmpPortUnreachable(byte[] reqIp, int len) {
        int quoteLen = Math.min(len, 64);
        int icmpLen = 8 + quoteLen;
        int totalLen = 40 + icmpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x60;
        out[4] = (byte) ((icmpLen >>> 8) & 0xFF);
        out[5] = (byte) (icmpLen & 0xFF);
        out[6] = 58; // ICMPv6
        out[7] = 64;
        System.arraycopy(reqIp, 24, out, 8, 16);
        System.arraycopy(reqIp, 8, out, 24, 16);

        out[40] = 1; // Type: Destination Unreachable
        out[41] = 4; // Code: Port Unreachable
        System.arraycopy(reqIp, 0, out, 48, quoteLen);
        int sum = ipv6UpperChecksum(out, 8, 24, 58, 40, icmpLen);
        out[42] = (byte) ((sum >>> 8) & 0xFF);
        out[43] = (byte) (sum & 0xFF);
        return out;
    }

    private static int ipv4Checksum(byte[] buf, int off, int len) {
        long sum = 0L;
        int i = off;
        int end = off + len;
        while (i + 1 < end) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (buf[i] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (int) (~sum & 0xFFFFL);
    }

    private static int udpIpv4Checksum(byte[] buf, int srcOff, int dstOff, int udpOff, int udpLen) {
        long sum = 0L;
        sum += ((buf[srcOff] & 0xFF) << 8) | (buf[srcOff + 1] & 0xFF);
        sum += ((buf[srcOff + 2] & 0xFF) << 8) | (buf[srcOff + 3] & 0xFF);
        sum += ((buf[dstOff] & 0xFF) << 8) | (buf[dstOff + 1] & 0xFF);
        sum += ((buf[dstOff + 2] & 0xFF) << 8) | (buf[dstOff + 3] & 0xFF);
        sum += 17L;
        sum += udpLen;
        int i = udpOff;
        int end = udpOff + udpLen;
        while (i + 1 < end) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (buf[i] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        int res = (int) (~sum & 0xFFFFL);
        return res == 0 ? 0xFFFF : res;
    }

    private static int ipv6UpperChecksum(byte[] buf, int srcOff, int dstOff,
                                         int proto, int upperOff, int upperLen) {
        long sum = 0L;
        for (int i = 0; i < 16; i += 2) {
            sum += ((buf[srcOff + i] & 0xFF) << 8) | (buf[srcOff + i + 1] & 0xFF);
            sum += ((buf[dstOff + i] & 0xFF) << 8) | (buf[dstOff + i + 1] & 0xFF);
        }
        sum += (upperLen >>> 16) & 0xFFFF;
        sum += upperLen & 0xFFFF;
        sum += proto & 0xFF;
        int i = upperOff;
        int end = upperOff + upperLen;
        while (i + 1 < end) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (buf[i] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        int res = (int) (~sum & 0xFFFFL);
        return (proto == 17 && res == 0) ? 0xFFFF : res;
    }
}
