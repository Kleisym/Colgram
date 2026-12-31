package org.colgram.core.net;

import org.colgram.core.ColgramTelegramDcAddresses;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Raw IPv4/UDP ({@code proto=17}) transport over {@link MasqueH2Carrier}:
 * <ul>
 *   <li>In-tunnel DNS {@code A} resolver against {@code 1.1.1.1:53} with 5-minute LRU cache (max 256),
 *       static Telegram DC domain map, and Telegram IPv6 DC prefix to IPv4 DC1-5 mapping.</li>
 *   <li>RFC 1928 SOCKS5 {@code CMD=0x03 UDP ASSOCIATE} relay for VoIP/STUN/MTProto UDP with
 *       180 s idle timeout and clean teardown when the TCP control socket closes.</li>
 * </ul>
 */
public final class MasqueUdpSession {

    public static final long DNS_CACHE_TTL_MS = 300_000L;
    public static final long DNS_NEG_CACHE_TTL_MS = 30_000L;
    public static final long DNS_PER_FAMILY_TIMEOUT_CAP_MS = 4_500L;
    public static final int DNS_CACHE_MAX_ENTRIES = 256;
    public static final long DEFAULT_UDP_IDLE_MS = 180_000L;
    private static final int MAX_ACTIVE_UDP_SESSIONS = 64;
    private static final int MAX_UDP_PAYLOAD = 65_507;
    private static final byte[] DNS_SERVER_1111 = {1, 1, 1, 1};
    private static final int DNS_PORT = 53;

    private static final AtomicInteger NEXT_UDP_PORT = new AtomicInteger(49_152);
    private static final ConcurrentHashMap<Integer, DnsWaiter> DNS_WAITERS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, UdpAssociateRelay> UDP_RELAYS = new ConcurrentHashMap<>();
    private static volatile int defaultTunnelIpv4HostOrder;

    private static final byte[] TG_V6_DC1_MAIN = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0xF0, 0x01,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A
    };
    private static final byte[] TG_V6_DC1_MEDIA = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0xF0, 0x01,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B
    };
    private static final byte[] TG_V6_DC2_MAIN = {
            0x20, 0x01, 0x06, 0x7C, 0x04, (byte) 0xE8, (byte) 0xF0, 0x02,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A
    };
    private static final byte[] TG_V6_DC2_MEDIA = {
            0x20, 0x01, 0x06, 0x7C, 0x04, (byte) 0xE8, (byte) 0xF0, 0x02,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B
    };
    private static final byte[] TG_V6_DC3_MAIN = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0xF0, 0x03,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A
    };
    private static final byte[] TG_V6_DC3_MEDIA = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0xF0, 0x03,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B
    };
    private static final byte[] TG_V6_DC4_MAIN = {
            0x20, 0x01, 0x06, 0x7C, 0x04, (byte) 0xE8, (byte) 0xF0, 0x04,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A
    };
    private static final byte[] TG_V6_DC4_MEDIA = {
            0x20, 0x01, 0x06, 0x7C, 0x04, (byte) 0xE8, (byte) 0xF0, 0x04,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B
    };
    private static final byte[] TG_V6_DC4_API = {
            0x20, 0x01, 0x06, 0x7C, 0x04, (byte) 0xE8, (byte) 0xF0, 0x04,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x09
    };
    private static final byte[] TG_V6_WSS_DC1_DC3 = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3D, (byte) 0x80, 0x05,
            0x00, 0x07, 0x00, 0x00, 0x01, 0x09, 0x03, 0x37
    };
    private static final byte[] TG_V6_WSS_DC5 = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3F, 0x00, 0x09,
            0x00, 0x00, 0x00, 0x00, 0x08, 0x52, 0x04, 0x37
    };
    private static final byte[] TG_V6_DC5_MAIN = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3F, (byte) 0xF0, 0x05,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0A
    };
    private static final byte[] TG_V6_DC5_MEDIA = {
            0x20, 0x01, 0x0B, 0x28, (byte) 0xF2, 0x3F, (byte) 0xF0, 0x05,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x0B
    };

    private static final Map<String, byte[]> STATIC_TG_DOMAINS = buildStaticTgDomains();
    private static final Map<String, byte[]> STATIC_TG_DOMAINS_V6 = buildStaticTgDomainsV6();

    private static final Map<String, DnsCacheEntry> DNS_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, DnsCacheEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, DnsCacheEntry> eldest) {
                    return size() > DNS_CACHE_MAX_ENTRIES;
                }
            });

    private static final Map<String, DnsCacheEntry> DNS_CACHE_V6 =
            Collections.synchronizedMap(new LinkedHashMap<String, DnsCacheEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, DnsCacheEntry> eldest) {
                    return size() > DNS_CACHE_MAX_ENTRIES;
                }
            });

    public interface CarrierProvider {
        MasqueH2Carrier getCarrier();
    }

    private MasqueUdpSession() {}

    static void setDefaultTunnelIpv4(int hostOrder) {
        if (hostOrder != 0) {
            defaultTunnelIpv4HostOrder = hostOrder;
        }
    }

    /** Resolves {@code host} to an IPv4 address (4 bytes) through {@code carrier} via in-tunnel UDP DNS. */
    public static byte[] resolveIpv4(String host, long timeoutMs, MasqueH2Carrier carrier) {
        return resolveIpv4(host, timeoutMs, carrier, defaultTunnelIpv4HostOrder);
    }

    /** Resolves {@code host} to an IPv4 address (4 bytes) using {@code tunnelIpv4HostOrder} as IPv4 source. */
    public static byte[] resolveIpv4(String host, long timeoutMs, MasqueH2Carrier carrier,
                                     int tunnelIpv4HostOrder) {
        if (host == null) return null;
        String clean = stripBrackets(host.trim()).toLowerCase(Locale.US);
        if (clean.isEmpty()) return null;

        byte[] literal = MasqueTcpFlow.NetPacketCodec.parseIpv4Literal(clean);
        if (literal != null) return literal;

        byte[] mappedV6 = mapIpv6TelegramDcToIpv4(clean);
        if (mappedV6 != null) return mappedV6;
        if (clean.indexOf(':') >= 0) return null;

        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        byte[] staticIp = STATIC_TG_DOMAINS.get(clean);
        if (staticIp != null) {
            return new byte[]{staticIp[0], staticIp[1], staticIp[2], staticIp[3]};
        }

        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        DnsCacheEntry cached = DNS_CACHE.get(clean);
        if (cached != null) {
            if (now >= cached.expiresAtMs) {
                DNS_CACHE.remove(clean);
            } else if (cached.ip == null) {
                return null;
            } else {
                byte[] ip = cached.ip;
                return new byte[]{ip[0], ip[1], ip[2], ip[3]};
            }
        }

        if (carrier == null || !carrier.isOpen()) return null;

        byte[] srcIp = MasqueTcpFlow.NetPacketCodec.intToIpv4Bytes(tunnelIpv4HostOrder);
        int srcPort = allocUdpPort();
        int txId = (srcPort ^ (int) System.nanoTime()) & 0xFFFF;
        byte[] query = buildDnsAQuery(clean, txId);
        if (query == null) return null;
        byte[] pkt = MasqueTcpFlow.NetPacketCodec.buildIpv4UdpPacket(
                srcIp, DNS_SERVER_1111, srcPort, DNS_PORT, query, 0, query.length);

        DnsWaiter waiter = new DnsWaiter();
        DNS_WAITERS.put(srcPort, waiter);
        try {
            if (!carrier.enqueueOwnedIpPacket(pkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                return null;
            }
            long waitMs = Math.max(100L, Math.min(timeoutMs, DNS_PER_FAMILY_TIMEOUT_CAP_MS));
            byte[] resp = awaitDnsWithOneRetry(waiter, pkt, waitMs, carrier);
            if (resp == null) {
                // Never negative-cache on timeout — packet loss/high-RTT is NOT NXDOMAIN.
                return null;
            }
            byte[] resolved = parseFirstDnsARecord(resp, txId);
            if (resolved != null) {
                DNS_CACHE.put(clean, new DnsCacheEntry(
                        new byte[]{resolved[0], resolved[1], resolved[2], resolved[3]},
                        MasqueTcpFlow.NetPacketCodec.nowMs() + DNS_CACHE_TTL_MS));
            } else if (isValidDnsNegativeResponse(resp, txId)) {
                DNS_CACHE.put(clean, new DnsCacheEntry(
                        null, MasqueTcpFlow.NetPacketCodec.nowMs() + DNS_NEG_CACHE_TTL_MS));
            }
            return resolved;
        } finally {
            DNS_WAITERS.remove(srcPort, waiter);
        }
    }

    /**
     * Resolves {@code host} to an IPv6 address (16 bytes) via static Telegram v6 map or an
     * in-tunnel DNS {@code AAAA} (QTYPE=28) query to {@code 1.1.1.1:53} over IPv4 UDP.
     */
    public static byte[] resolveIpv6(String host, long timeoutMs, MasqueH2Carrier carrier,
                                     int tunnelIpv4HostOrder) {
        if (host == null) return null;
        String clean = stripBrackets(host.trim()).toLowerCase(Locale.US);
        if (clean.isEmpty()) return null;

        if (clean.indexOf(':') >= 0) {
            return MasqueIdentityStore.parseIpv6Bytes(clean);
        }
        if (MasqueTcpFlow.NetPacketCodec.parseIpv4Literal(clean) != null) {
            return null;
        }
        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
            if (clean.isEmpty()) return null;
        }

        byte[] staticV6 = STATIC_TG_DOMAINS_V6.get(clean);
        if (staticV6 != null) {
            return Arrays.copyOf(staticV6, 16);
        }

        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        DnsCacheEntry cached = DNS_CACHE_V6.get(clean);
        if (cached != null) {
            if (now >= cached.expiresAtMs) {
                DNS_CACHE_V6.remove(clean);
            } else if (cached.ip == null) {
                return null;
            } else if (cached.ip.length == 16) {
                return Arrays.copyOf(cached.ip, 16);
            }
        }

        if (carrier == null || !carrier.isOpen()) return null;

        byte[] srcIp = MasqueTcpFlow.NetPacketCodec.intToIpv4Bytes(tunnelIpv4HostOrder);
        int srcPort = allocUdpPort();
        int txId = (srcPort ^ (int) System.nanoTime()) & 0xFFFF;
        byte[] query = buildDnsAaaaQuery(clean, txId);
        if (query == null) return null;
        byte[] pkt = MasqueTcpFlow.NetPacketCodec.buildIpv4UdpPacket(
                srcIp, DNS_SERVER_1111, srcPort, DNS_PORT, query, 0, query.length);

        DnsWaiter waiter = new DnsWaiter();
        DNS_WAITERS.put(srcPort, waiter);
        try {
            if (!carrier.enqueueOwnedIpPacket(pkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                return null;
            }
            long waitMs = Math.max(100L, Math.min(timeoutMs, DNS_PER_FAMILY_TIMEOUT_CAP_MS));
            byte[] resp = awaitDnsWithOneRetry(waiter, pkt, waitMs, carrier);
            if (resp == null) {
                // Never negative-cache on timeout — packet loss/high-RTT is NOT NXDOMAIN.
                return null;
            }
            byte[] resolved = parseFirstDnsAaaaRecord(resp, txId);
            if (resolved != null && resolved.length == 16) {
                DNS_CACHE_V6.put(clean, new DnsCacheEntry(
                        Arrays.copyOf(resolved, 16),
                        MasqueTcpFlow.NetPacketCodec.nowMs() + DNS_CACHE_TTL_MS));
                return resolved;
            }
            if (isValidDnsNegativeResponse(resp, txId)) {
                DNS_CACHE_V6.put(clean, new DnsCacheEntry(
                        null, MasqueTcpFlow.NetPacketCodec.nowMs() + DNS_NEG_CACHE_TTL_MS));
            }
            return null;
        } finally {
            DNS_WAITERS.remove(srcPort, waiter);
        }
    }

    private static byte[] awaitDnsWithOneRetry(DnsWaiter waiter, byte[] pkt, long waitMs,
                                               MasqueH2Carrier carrier) {
        if (waitMs >= 1_200L && carrier != null && carrier.isOpen()) {
            long halfMs = Math.max(400L, Math.min(1_500L, waitMs / 2L));
            byte[] first = waiter.await(halfMs);
            if (first != null) return first;
            if (carrier.isOpen()) {
                carrier.enqueueOwnedIpPacket(pkt, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS);
            }
            long remainMs = Math.max(100L, waitMs - halfMs);
            return waiter.await(remainMs);
        }
        return waiter.await(waitMs);
    }

    /**
     * Dual-stack resolver returning either 4-byte IPv4 or 16-byte IPv6.
     * Telegram domains prefer IPv6 when {@code tunnelV6} is present; general domains prefer IPv4
     * with automatic {@code AAAA} fallback when {@code tunnelV6} is present.
     */
    public static byte[] resolveIp(String host, long timeoutMs, MasqueH2Carrier carrier,
                                   int tunnelV4, byte[] tunnelV6) {
        if (host == null) return null;
        String clean = stripBrackets(host.trim()).toLowerCase(Locale.US);
        if (clean.isEmpty()) return null;

        byte[] literalV4 = MasqueTcpFlow.NetPacketCodec.parseIpv4Literal(clean);
        if (literalV4 != null) {
            return literalV4;
        }

        boolean hasV6 = (tunnelV6 != null && tunnelV6.length == 16);
        if (clean.indexOf(':') >= 0) {
            byte[] literalV6 = MasqueIdentityStore.parseIpv6Bytes(clean);
            if (literalV6 != null) {
                return hasV6 ? literalV6 : mapIpv6TelegramDcToIpv4(literalV6);
            }
            return null;
        }

        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
            if (clean.isEmpty()) return null;
        }

        long perFamilyMs = Math.max(100L, Math.min(
                timeoutMs > 0L ? timeoutMs : DNS_PER_FAMILY_TIMEOUT_CAP_MS,
                DNS_PER_FAMILY_TIMEOUT_CAP_MS));
        if (isTelegramDomain(clean) && hasV6) {
            byte[] staticV6 = STATIC_TG_DOMAINS_V6.get(clean);
            if (staticV6 != null) {
                return Arrays.copyOf(staticV6, 16);
            }
            byte[] v6 = resolveIpv6(clean, perFamilyMs, carrier, tunnelV4);
            if (v6 != null) {
                return v6;
            }
            byte[] v4 = resolveIpv4(clean, perFamilyMs, carrier, tunnelV4);
            if (v4 != null) {
                byte[] upgraded = mapTelegramIpv4ToIpv6(v4);
                return upgraded != null ? upgraded : v4;
            }
            return null;
        }

        byte[] v4 = resolveIpv4(clean, perFamilyMs, carrier, tunnelV4);
        if (v4 != null) {
            return v4;
        }
        if (hasV6) {
            return resolveIpv6(clean, perFamilyMs, carrier, tunnelV4);
        }
        return null;
    }

    /** True when {@code host} belongs to Telegram core, web, API, media, or link domains. */
    public static boolean isTelegramDomain(String host) {
        if (host == null || host.isEmpty()) return false;
        String clean = stripBrackets(host.trim()).toLowerCase(Locale.US);
        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.isEmpty()) return false;
        return clean.equals("telegram.org") || clean.endsWith(".telegram.org")
                || clean.equals("t.me") || clean.endsWith(".t.me")
                || clean.equals("telegram.me") || clean.endsWith(".telegram.me")
                || clean.equals("tg.dev") || clean.endsWith(".tg.dev")
                || clean.equals("telegra.ph") || clean.endsWith(".telegra.ph")
                || clean.equals("telegram-cdn.org") || clean.endsWith(".telegram-cdn.org")
                || clean.equals("telesco.pe") || clean.endsWith(".telesco.pe");
    }

    /**
     * Maps live-verified Telegram IPv4 DC1..5 and API/Web endpoints to their reachable IPv6
     * counterparts inside Cloudflare WARP MASQUE {@code cf-connect-ip}. Returns {@code null}
     * for non-Telegram or CDN IPv4 addresses.
     */
    public static byte[] mapTelegramIpv4ToIpv6(byte[] ipv4) {
        if (ipv4 == null || ipv4.length != 4) return null;
        byte[] shared = mapTelegramIpv4ToIpv6Shared(
                ipv4[0] & 0xFF, ipv4[1] & 0xFF, ipv4[2] & 0xFF, ipv4[3] & 0xFF);
        return shared != null ? Arrays.copyOf(shared, 16) : null;
    }

    /**
     * CryoRadio (CG64) zero-allocation IPv4 -&gt; immutable 16-byte Telegram DC IPv6 lookup.
     * Callers MUST NOT mutate the returned byte array.
     */
    static byte[] mapTelegramIpv4ToIpv6Shared(int a, int b, int c, int d) {
        int dynSigned = ColgramTelegramDcAddresses.dynamicSignedDcIdForIpv4(a, b, c, d);
        if (dynSigned == 0) {
            return null; // Live TL_config CDN IPv4: never rewrite to DC main/media
        }
        int signedDc;
        if (dynSigned != Integer.MIN_VALUE) {
            signedDc = dynSigned;
        } else {
            // Must check Telegram Web/Bot API IPv4 endpoints (incl. shared DC2/DC4 /apiws .220) BEFORE DC lookup.
            if (a == 149 && b == 154 && ((c == 167 && (d == 99 || d == 220)) || (c == 166 && d == 110))) {
                return TG_V6_DC4_API;
            }
            signedDc = signedTelegramDcIdFast(a, b, c, d);
        }
        if (signedDc == 0) {
            return null;
        }
        byte[] dynV6 = ColgramTelegramDcAddresses.dynamicIpv6ForSignedDc(signedDc);
        if (dynV6 != null && dynV6.length == 16) {
            return dynV6;
        }
        switch (signedDc) {
            case 1:  return TG_V6_DC1_MAIN;
            case -1: return TG_V6_DC1_MEDIA;
            case 2:  return TG_V6_DC2_MAIN;
            case -2: return TG_V6_DC2_MEDIA;
            case 3:  return TG_V6_DC3_MAIN;
            case -3: return TG_V6_DC3_MEDIA;
            case 4:  return TG_V6_DC4_MAIN;
            case -4: return TG_V6_DC4_MEDIA;
            case 5:  return TG_V6_DC5_MAIN;
            case -5: return TG_V6_DC5_MEDIA;
            default: return null;
        }
    }

    /**
     * Zero-allocation fast-path equivalent of {@link ColgramTelegramDcAddresses#signedDcIdFor(String)}
     * for known Telegram IPv4 ranges; exact cold-start media/generic IPs matched in integer arithmetic
     * with zero {@code String}/{@code StringBuilder} formatting.
     */
    private static int signedTelegramDcIdFast(int a, int b, int c, int d) {
        if (a == 149 && b == 154) {
            if (c == 167) {
                if (d == 222 || d == 151) return -2;
                if (d == 43 || d == 92) return -4;
                if (d == 41 || d == 50 || d == 51 || d == 40) return 2;
                if (d == 91) return 4;
                if (d == 9 || (d >= 90 && d <= 99)) return 4;
                return 2;
            }
            if (c == 175) {
                if (d == 54) return -1;
                if (d == 118) return -3;
                if (d == 50 || d == 53 || d == 56 || d == 40) return 1;
                if (d == 100 || d == 117) return 3;
                if (d == 10 || d == 11 || (d >= 100 && d <= 119)) return 3;
                return 1;
            }
            if (c == 165) {
                if (d == 120) return -4;
                return 4;
            }
            if (c == 174) return 3;
            if (c >= 160 && c <= 166) return 4;
            if (c >= 168 && c <= 169) return 2;
            if (c >= 170 && c <= 171) return 5;
            if (c >= 172 && c <= 173) return 1;
            return 0;
        }
        if (a == 91 && b == 108) {
            if (c == 56) {
                if (d == 131 || d == 140 || d == 170) return -5;
                return 5;
            }
            if (c >= 4 && c <= 11) return 4;
            if ((c >= 12 && c <= 15) || (c >= 20 && c <= 23)) return 2;
            if ((c >= 16 && c <= 19) || (c >= 57 && c <= 59)) return 5;
            return 0;
        }
        if (a == 95 && b == 161) {
            if (c >= 64 && c <= 79) return 2;
            return 0;
        }
        if (a == 185 && b == 76 && c == 151) return 2;
        if (a == 194 && b == 221 && c == 250) return 4;
        return 0;
    }

    /**
     * Maps known Telegram IPv6 DC literals ({@code 2001:b28:f23d:f001::..f005::},
     * {@code 2001:67c:4e8:f002::}, {@code 2001:67c:4e8:f004::}, {@code 2001:b28:f23f:f005::})
     * to their canonical IPv4 DC1-5 endpoints (respecting {@code ::b}/{@code ::e} media suffixes).
     */
    public static byte[] mapIpv6TelegramDcToIpv4(String host) {
        if (host == null || host.isEmpty()) return null;
        String clean = stripBrackets(host.trim()).toLowerCase(Locale.US);
        if (clean.indexOf(':') < 0) return null;
        byte[] raw = MasqueIdentityStore.parseIpv6Bytes(clean);
        if (raw != null && raw.length == 16) {
            return mapIpv6TelegramDcToIpv4(raw);
        }
        return null;
    }

    /** Maps a 16-byte raw IPv6 address to canonical Telegram IPv4 DC1-5 (or DC4 /apiws for ::9). */
    public static byte[] mapIpv6TelegramDcToIpv4(byte[] ipv6) {
        if (ipv6 == null || ipv6.length != 16) return null;
        if ((ipv6[0] & 0xFF) != 0x20 || (ipv6[1] & 0xFF) != 0x01) return null;
        int b2 = ipv6[2] & 0xFF;
        int b3 = ipv6[3] & 0xFF;
        int b4 = ipv6[4] & 0xFF;
        int b5 = ipv6[5] & 0xFF;
        int group3 = ((ipv6[6] & 0xFF) << 8) | (ipv6[7] & 0xFF);
        int dc = 0;
        if (b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && b5 == 0x3D) {
            if (group3 == 0xF001) dc = 1;
            else if (group3 == 0xF002) dc = 2;
            else if (group3 == 0xF003) dc = 3;
            else if (group3 == 0xF004) dc = 4;
            else if (group3 == 0xF005) dc = 5;
        } else if (b2 == 0x06 && b3 == 0x7C && b4 == 0x04 && b5 == 0xE8) {
            if (group3 == 0xF002) dc = 2;
            else if (group3 == 0xF004) dc = 4;
        } else if (b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && b5 == 0x3F) {
            if (group3 == 0xF005) dc = 5;
        }
        if (dc == 0) return null;
        boolean zeroMid = ((ipv6[8] | ipv6[9] | ipv6[10] | ipv6[11]
                | ipv6[12] | ipv6[13] | ipv6[14]) == 0);
        int tail = ipv6[15] & 0xFF;
        if (zeroMid && dc == 4 && tail == 0x09) {
            return new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 220};
        }
        boolean media = zeroMid && (tail == 0x0B || tail == 0x0E);
        return dcIpv4(dc, media);
    }

    /** Demuxes an inbound raw IPv4/UDP packet to a waiting DNS query or active UDP ASSOCIATE relay. */
    public static boolean dispatchInboundUdp(byte[] pkt, int off, int len) {
        if (pkt == null || off < 0 || len < 28 || off + len > pkt.length) return false;
        int ihl = (pkt[off] & 0x0F) * 4;
        if (ihl < 20 || len < ihl + 8) return false;
        int udpOff = off + ihl;
        int srcPort = ((pkt[udpOff] & 0xFF) << 8) | (pkt[udpOff + 1] & 0xFF);
        int dstPort = ((pkt[udpOff + 2] & 0xFF) << 8) | (pkt[udpOff + 3] & 0xFF);
        int udpLen = ((pkt[udpOff + 4] & 0xFF) << 8) | (pkt[udpOff + 5] & 0xFF);
        int payOff = udpOff + 8;
        int maxPayLen = len - (ihl + 8);
        int payLen = (udpLen >= 8) ? Math.min(maxPayLen, udpLen - 8) : maxPayLen;
        if (payLen < 0) return false;

        DnsWaiter waiter = DNS_WAITERS.get(dstPort);
        if (waiter != null) {
            waiter.complete(Arrays.copyOfRange(pkt, payOff, payOff + payLen));
            return true;
        }
        UdpAssociateRelay relay = UDP_RELAYS.get(dstPort);
        if (relay != null) {
            relay.deliverFromTunnel(pkt, off + 12, srcPort, pkt, payOff, payLen);
            return true;
        }
        return false;
    }

    /**
     * Runs an RFC 1928 SOCKS5 {@code CMD=0x03 UDP ASSOCIATE} relay on the caller's control thread.
     * Replies with the loopback bound UDP address, forwards encapsulated datagrams on
     * {@link MasqueH2Carrier#TX_PRIO_CTRL_UDP_DNS}, and tears down cleanly on control-socket EOF
     * or {@code idleTimeoutMs} inactivity.
     */
    public static void startUdpAssociate(Socket controlSocket,
                                         InputStream ctrlIn,
                                         OutputStream ctrlOut,
                                         byte[] clientHintAddr,
                                         int clientHintPort,
                                         int tunnelIpv4HostOrder,
                                         CarrierProvider carrierProvider,
                                         long idleTimeoutMs) throws IOException {
        if (UDP_RELAYS.size() >= MAX_ACTIVE_UDP_SESSIONS) {
            ctrlOut.write(new byte[]{5, 1, 0, 1, 0, 0, 0, 0, 0, 0});
            ctrlOut.flush();
            return;
        }
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        DatagramSocket udpSock = new DatagramSocket(0, loopback);
        int bndPort = udpSock.getLocalPort();
        int tunnelPort = allocUdpPort();
        long effectiveIdleMs = idleTimeoutMs > 0L ? idleTimeoutMs : DEFAULT_UDP_IDLE_MS;
        // CryoRadio (CG64): eliminate 1Hz setSoTimeout(1_000) idle CPU polling on UDP relays;
        // use effectiveIdleMs directly + reapIdleRelays() from MasqueH2Engine.onTimerTick().
        int soTimeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1_000L, effectiveIdleMs));
        udpSock.setSoTimeout(soTimeoutMs);

        InetAddress expectedAddr = null;
        int expectedPort = 0;
        if (clientHintAddr != null && clientHintAddr.length == 4 && clientHintPort > 0) {
            boolean allZero = (clientHintAddr[0] | clientHintAddr[1] | clientHintAddr[2] | clientHintAddr[3]) == 0;
            if (!allZero) {
                InetAddress candidate = InetAddress.getByAddress(clientHintAddr);
                if (candidate.isLoopbackAddress()) {
                    expectedAddr = candidate;
                    expectedPort = clientHintPort;
                }
            }
        }

        UdpAssociateRelay relay = new UdpAssociateRelay(
                udpSock,
                controlSocket,
                MasqueTcpFlow.NetPacketCodec.intToIpv4Bytes(tunnelIpv4HostOrder),
                tunnelPort,
                carrierProvider,
                expectedAddr,
                expectedPort,
                effectiveIdleMs);
        UDP_RELAYS.put(tunnelPort, relay);

        Thread pumpThread = null;
        try {
            ctrlOut.write(new byte[]{
                    5, 0, 0, 1,
                    127, 0, 0, 1,
                    (byte) (bndPort >>> 8), (byte) bndPort
            });
            ctrlOut.flush();

            pumpThread = new Thread(relay::runClientPump, "masque-udp-" + tunnelPort);
            pumpThread.setDaemon(true);
            pumpThread.start();

            // CryoRadio (CG64): block on control socket with effectiveIdleMs (not 1s polling);
            // relay.close() or engine reap closes controlSocket / udpSock cleanly on idle expiry.
            controlSocket.setSoTimeout(soTimeoutMs);
            byte[] drain = new byte[64];
            while (!relay.isClosed()) {
                if (relay.isIdleExpired()) {
                    break;
                }
                try {
                    int n = ctrlIn.read(drain);
                    if (n < 0) break;
                } catch (SocketTimeoutException ignored) {
                    if (relay.isIdleExpired()) {
                        break;
                    }
                }
            }
        } finally {
            relay.close();
            UDP_RELAYS.remove(tunnelPort, relay);
            if (pumpThread != null && pumpThread != Thread.currentThread()) {
                try {
                    pumpThread.join(500L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Closes all active UDP ASSOCIATE relays and wakes pending DNS queries. */
    public static void closeAll() {
        for (Map.Entry<Integer, UdpAssociateRelay> entry : UDP_RELAYS.entrySet()) {
            entry.getValue().close();
            UDP_RELAYS.remove(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<Integer, DnsWaiter> entry : DNS_WAITERS.entrySet()) {
            entry.getValue().complete(null);
            DNS_WAITERS.remove(entry.getKey(), entry.getValue());
        }
    }

    public static int getActiveRelayCount() {
        return UDP_RELAYS.size();
    }

    /**
     * CryoRadio (CG64): reaps idle UDP ASSOCIATE relays from {@link MasqueH2Engine}'s single
     * maintenance timer and returns the minimum ms until the next relay could expire (or
     * {@link Long#MAX_VALUE} when no relays are active).
     */
    static long reapIdleRelaysAndNextDelayMs(long nowMs) {
        if (UDP_RELAYS.isEmpty()) return Long.MAX_VALUE;
        long minDelay = Long.MAX_VALUE;
        for (Map.Entry<Integer, UdpAssociateRelay> entry : UDP_RELAYS.entrySet()) {
            UdpAssociateRelay relay = entry.getValue();
            if (relay == null || relay.isClosed()) {
                UDP_RELAYS.remove(entry.getKey(), relay);
                continue;
            }
            long rem = relay.remainingIdleMs(nowMs);
            if (rem <= 0L) {
                relay.close();
                UDP_RELAYS.remove(entry.getKey(), relay);
            } else if (rem < minDelay) {
                minDelay = rem;
            }
        }
        return minDelay;
    }

    static void clearCacheForTest() {
        DNS_CACHE.clear();
        DNS_CACHE_V6.clear();
    }

    static void putCacheForTest(String host, byte[] ipv4, long ttlMs) {
        DNS_CACHE.put(host.toLowerCase(Locale.US), new DnsCacheEntry(
                new byte[]{ipv4[0], ipv4[1], ipv4[2], ipv4[3]},
                MasqueTcpFlow.NetPacketCodec.nowMs() + ttlMs));
    }

    private static int allocUdpPort() {
        for (int tries = 0; tries < 256; tries++) {
            int p = NEXT_UDP_PORT.getAndIncrement();
            if (p > 64_500) {
                NEXT_UDP_PORT.compareAndSet(p + 1, 49_152);
                p = 49_152 + Math.floorMod(p, 15_000);
            }
            if (!DNS_WAITERS.containsKey(p) && !UDP_RELAYS.containsKey(p)) {
                return p;
            }
        }
        return 49_152 + Math.floorMod(NEXT_UDP_PORT.getAndIncrement(), 15_000);
    }

    private static String stripBrackets(String s) {
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static byte[] dcIpv4(int dc, boolean media) {
        switch (dc) {
            case 1:
                return media ? new byte[]{(byte) 149, (byte) 154, (byte) 175, 54}
                        : new byte[]{(byte) 149, (byte) 154, (byte) 175, 50};
            case 2:
                return media ? new byte[]{(byte) 149, (byte) 154, (byte) 167, (byte) 222}
                        : new byte[]{(byte) 149, (byte) 154, (byte) 167, 51};
            case 3:
                return media ? new byte[]{(byte) 149, (byte) 154, (byte) 175, 118}
                        : new byte[]{(byte) 149, (byte) 154, (byte) 175, 100};
            case 4:
                return media ? new byte[]{(byte) 149, (byte) 154, (byte) 167, 43}
                        : new byte[]{(byte) 149, (byte) 154, (byte) 167, 91};
            case 5:
                return media ? new byte[]{91, 108, 56, (byte) 131}
                        : new byte[]{(byte) 149, (byte) 154, (byte) 171, 5};
            default:
                return null;
        }
    }

    private static Map<String, byte[]> buildStaticTgDomains() {
        Map<String, byte[]> m = new HashMap<>();
        putDc(m, "pluto.web.telegram.org", 1, false);
        putDc(m, "kws1.web.telegram.org", 1, false);
        putDc(m, "zws1.web.telegram.org", 1, false);
        putDc(m, "pluto-1.web.telegram.org", 1, true);
        putDc(m, "kws1-1.web.telegram.org", 1, true);

        putDc(m, "venus.web.telegram.org", 2, false);
        putDc(m, "kws2.web.telegram.org", 2, false);
        putDc(m, "zws2.web.telegram.org", 2, false);
        putDc(m, "venus-1.web.telegram.org", 2, true);
        putDc(m, "kws2-1.web.telegram.org", 2, true);

        putDc(m, "aurora.web.telegram.org", 3, false);
        putDc(m, "kws3.web.telegram.org", 3, false);
        putDc(m, "zws3.web.telegram.org", 3, false);
        putDc(m, "aurora-1.web.telegram.org", 3, true);
        putDc(m, "kws3-1.web.telegram.org", 3, true);

        putDc(m, "vesta.web.telegram.org", 4, false);
        putDc(m, "kws4.web.telegram.org", 4, false);
        putDc(m, "zws4.web.telegram.org", 4, false);
        putDc(m, "vesta-1.web.telegram.org", 4, true);
        putDc(m, "kws4-1.web.telegram.org", 4, true);

        putDc(m, "flora.web.telegram.org", 5, false);
        putDc(m, "kws5.web.telegram.org", 5, false);
        putDc(m, "zws5.web.telegram.org", 5, false);
        putDc(m, "flora-1.web.telegram.org", 5, true);
        putDc(m, "kws5-1.web.telegram.org", 5, true);
        return Collections.unmodifiableMap(m);
    }

    private static Map<String, byte[]> buildStaticTgDomainsV6() {
        Map<String, byte[]> m = new HashMap<>();
        String[] apiHosts = {
                "api.telegram.org",
                "telegram.org",
                "t.me",
                "core.telegram.org",
                "web.telegram.org"
        };
        for (String h : apiHosts) {
            m.put(h, TG_V6_DC4_API);
        }

        // Verified WSS/HTTPS IPv6 edges matching ColgramTelegramWsBridge (never raw MTProto ::a/::b).
        m.put("pluto.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("kws1.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("zws1.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("pluto-1.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("kws1-1.web.telegram.org", TG_V6_WSS_DC1_DC3);

        m.put("venus.web.telegram.org", TG_V6_DC4_API);
        m.put("kws2.web.telegram.org", TG_V6_DC4_API);
        m.put("zws2.web.telegram.org", TG_V6_DC4_API);
        m.put("venus-1.web.telegram.org", TG_V6_DC4_API);
        m.put("kws2-1.web.telegram.org", TG_V6_DC4_API);

        m.put("aurora.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("kws3.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("zws3.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("aurora-1.web.telegram.org", TG_V6_WSS_DC1_DC3);
        m.put("kws3-1.web.telegram.org", TG_V6_WSS_DC1_DC3);

        m.put("vesta.web.telegram.org", TG_V6_DC4_API);
        m.put("kws4.web.telegram.org", TG_V6_DC4_API);
        m.put("zws4.web.telegram.org", TG_V6_DC4_API);
        m.put("vesta-1.web.telegram.org", TG_V6_DC4_API);
        m.put("kws4-1.web.telegram.org", TG_V6_DC4_API);

        m.put("flora.web.telegram.org", TG_V6_WSS_DC5);
        m.put("kws5.web.telegram.org", TG_V6_WSS_DC5);
        m.put("zws5.web.telegram.org", TG_V6_WSS_DC5);
        m.put("flora-1.web.telegram.org", TG_V6_WSS_DC5);
        m.put("kws5-1.web.telegram.org", TG_V6_WSS_DC5);
        return Collections.unmodifiableMap(m);
    }

    private static void putDc(Map<String, byte[]> m, String host, int dc, boolean media) {
        byte[] ip = dcIpv4(dc, media);
        if (ip != null) m.put(host, ip);
    }

    static byte[] buildDnsAQuery(String host, int txId) {
        return buildDnsQuery(host, txId, 1);
    }

    static byte[] buildDnsAaaaQuery(String host, int txId) {
        return buildDnsQuery(host, txId, 28);
    }

    private static byte[] buildDnsQuery(String host, int txId, int qtype) {
        if (host == null || host.isEmpty() || host.length() > 253) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write((txId >>> 8) & 0xFF);
        out.write(txId & 0xFF);
        out.write(0x01);
        out.write(0x00); // RD=1
        out.write(0x00);
        out.write(0x01); // QDCOUNT=1
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        int labels = 0;
        for (String label : host.split("\\.")) {
            if (label.isEmpty()) continue;
            byte[] lb = label.getBytes(StandardCharsets.US_ASCII);
            if (lb.length > 63) return null;
            out.write(lb.length & 0x3F);
            out.write(lb, 0, lb.length);
            labels++;
        }
        if (labels == 0) return null;
        out.write(0x00);
        out.write((qtype >>> 8) & 0xFF);
        out.write(qtype & 0xFF);
        out.write(0x00);
        out.write(0x01); // QCLASS=IN
        return out.toByteArray();
    }

    static byte[] parseFirstDnsARecord(byte[] msg, int expectedTxId) {
        return parseFirstDnsRecord(msg, expectedTxId, 1, 4);
    }

    static byte[] parseFirstDnsAaaaRecord(byte[] msg, int expectedTxId) {
        return parseFirstDnsRecord(msg, expectedTxId, 28, 16);
    }

    private static boolean isValidDnsNegativeResponse(byte[] msg, int expectedTxId) {
        if (msg == null || msg.length < 12) return false;
        int txId = ((msg[0] & 0xFF) << 8) | (msg[1] & 0xFF);
        if (txId != expectedTxId) return false;
        int flags = ((msg[2] & 0xFF) << 8) | (msg[3] & 0xFF);
        if ((flags & 0x8000) == 0) return false;
        int rcode = flags & 0x000F;
        return rcode == 0 || rcode == 3;
    }

    private static byte[] parseFirstDnsRecord(byte[] msg, int expectedTxId,
                                              int expectedType, int expectedRdLen) {
        if (msg == null || msg.length < 12) return null;
        int txId = ((msg[0] & 0xFF) << 8) | (msg[1] & 0xFF);
        if (txId != expectedTxId) return null;
        int flags = ((msg[2] & 0xFF) << 8) | (msg[3] & 0xFF);
        if ((flags & 0x8000) == 0 || (flags & 0x000F) != 0) return null;
        int qd = ((msg[4] & 0xFF) << 8) | (msg[5] & 0xFF);
        int an = ((msg[6] & 0xFF) << 8) | (msg[7] & 0xFF);
        int p = 12;
        for (int q = 0; q < qd; q++) {
            p = skipDnsName(msg, p);
            if (p < 0 || p + 4 > msg.length) return null;
            p += 4;
        }
        for (int a = 0; a < an; a++) {
            p = skipDnsName(msg, p);
            if (p < 0 || p + 10 > msg.length) return null;
            int type = ((msg[p] & 0xFF) << 8) | (msg[p + 1] & 0xFF);
            int cls = ((msg[p + 2] & 0xFF) << 8) | (msg[p + 3] & 0xFF);
            int rdLen = ((msg[p + 8] & 0xFF) << 8) | (msg[p + 9] & 0xFF);
            p += 10;
            if (p + rdLen > msg.length) return null;
            if (type == expectedType && cls == 1 && rdLen == expectedRdLen) {
                return Arrays.copyOfRange(msg, p, p + expectedRdLen);
            }
            p += rdLen;
        }
        return null;
    }

    private static int skipDnsName(byte[] msg, int p) {
        int steps = 0;
        while (p < msg.length && steps < 64) {
            int len = msg[p] & 0xFF;
            if (len == 0) return p + 1;
            if ((len & 0xC0) == 0xC0) {
                return (p + 2 <= msg.length) ? (p + 2) : -1;
            }
            if ((len & 0xC0) != 0) return -1;
            p += 1 + len;
            steps++;
        }
        return -1;
    }

    private static final class DnsCacheEntry {
        final byte[] ip;
        final long expiresAtMs;

        DnsCacheEntry(byte[] ip, long expiresAtMs) {
            this.ip = ip;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class DnsWaiter {
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile byte[] reply;

        void complete(byte[] data) {
            reply = data;
            latch.countDown();
        }

        byte[] await(long timeoutMs) {
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return reply;
        }
    }

    private static final class UdpAssociateRelay {
        private final DatagramSocket socket;
        private final Socket controlSocket;
        private final byte[] srcIp;
        private final int tunnelPort;
        private final CarrierProvider carrierProvider;
        private final long idleTimeoutMs;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicLong lastActivityMs = new AtomicLong(MasqueTcpFlow.NetPacketCodec.nowMs());
        private final byte[] txDstIpScratch = new byte[4];
        private final Object deliverLock = new Object();
        private byte[] deliverBuf = new byte[2_048];
        private final DatagramPacket deliverPacket = new DatagramPacket(deliverBuf, deliverBuf.length);
        private volatile InetAddress clientAddr;
        private volatile int clientPort;

        UdpAssociateRelay(DatagramSocket socket,
                          Socket controlSocket,
                          byte[] srcIp,
                          int tunnelPort,
                          CarrierProvider carrierProvider,
                          InetAddress clientAddr,
                          int clientPort,
                          long idleTimeoutMs) {
            this.socket = socket;
            this.controlSocket = controlSocket;
            this.srcIp = srcIp;
            this.tunnelPort = tunnelPort;
            this.carrierProvider = carrierProvider;
            this.clientAddr = clientAddr;
            this.clientPort = clientPort;
            this.idleTimeoutMs = idleTimeoutMs;
        }

        boolean isClosed() {
            return closed.get() || socket.isClosed();
        }

        boolean isIdleExpired() {
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            long last = lastActivityMs.get();
            return now >= last && (now - last) >= idleTimeoutMs;
        }

        long remainingIdleMs(long nowMs) {
            long last = lastActivityMs.get();
            if (nowMs < last) return idleTimeoutMs;
            return (last + idleTimeoutMs) - nowMs;
        }

        void runClientPump() {
            byte[] buf = new byte[65_535];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            while (!closed.get()) {
                try {
                    pkt.setLength(buf.length);
                    socket.receive(pkt);
                    InetAddress sender = pkt.getAddress();
                    int senderPort = pkt.getPort();
                    if (sender == null || !sender.isLoopbackAddress()) continue;

                    InetAddress expected = clientAddr;
                    int expectedPort = clientPort;
                    if (expected == null || expectedPort <= 0) {
                        clientAddr = sender;
                        clientPort = senderPort;
                    } else if (expectedPort != senderPort) {
                        continue;
                    }

                    int len = pkt.getLength();
                    if (len < 10) continue;
                    int frag = buf[2] & 0xFF;
                    if (frag != 0) continue; // RFC 1928 §7: drop fragmented UDP datagrams
                    int atyp = buf[3] & 0xFF;
                    int pos = 4;
                    byte[] dstIp = null;
                    if (atyp == 1) {
                        if (pos + 4 + 2 > len) continue;
                        txDstIpScratch[0] = buf[pos];
                        txDstIpScratch[1] = buf[pos + 1];
                        txDstIpScratch[2] = buf[pos + 2];
                        txDstIpScratch[3] = buf[pos + 3];
                        dstIp = txDstIpScratch;
                        pos += 4;
                    } else if (atyp == 3) {
                        if (pos + 1 > len) continue;
                        int hLen = buf[pos++] & 0xFF;
                        if (hLen <= 0 || pos + hLen + 2 > len) continue;
                        String host = new String(buf, pos, hLen, StandardCharsets.US_ASCII);
                        pos += hLen;
                        MasqueH2Carrier c = carrierProvider != null ? carrierProvider.getCarrier() : null;
                        dstIp = resolveIpv4(host, 2_500L, c,
                                ((srcIp[0] & 0xFF) << 24) | ((srcIp[1] & 0xFF) << 16)
                                        | ((srcIp[2] & 0xFF) << 8) | (srcIp[3] & 0xFF));
                        if (dstIp == null) continue;
                    } else if (atyp == 4) {
                        if (pos + 16 + 2 > len) continue;
                        byte[] v6 = Arrays.copyOfRange(buf, pos, pos + 16);
                        pos += 16;
                        dstIp = mapIpv6TelegramDcToIpv4(v6);
                        if (dstIp == null) continue;
                    } else {
                        continue;
                    }
                    int dstPort = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
                    pos += 2;
                    int payLen = len - pos;
                    if (dstPort <= 0 || payLen < 0 || payLen > MAX_UDP_PAYLOAD) continue;

                    MasqueH2Carrier c = carrierProvider != null ? carrierProvider.getCarrier() : null;
                    if (c == null || !c.isOpen()) continue;
                    int totalIpLen = 28 + payLen;
                    if (totalIpLen <= MasqueTcpFlow.TX_SLAB_BYTES) {
                        byte[] slab = MasqueTcpFlow.rentTxSlab();
                        MasqueTcpFlow.NetPacketCodec.buildIpv4UdpPacketInto(
                                slab, srcIp, dstIp, tunnelPort, dstPort, buf, pos, payLen);
                        if (c.enqueueOwnedIpPacket(slab, totalIpLen, true, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                            lastActivityMs.set(MasqueTcpFlow.NetPacketCodec.nowMs());
                        } else {
                            MasqueTcpFlow.releaseTxSlab(slab);
                        }
                    } else {
                        byte[] rawIp = MasqueTcpFlow.NetPacketCodec.buildIpv4UdpPacket(
                                srcIp, dstIp, tunnelPort, dstPort, buf, pos, payLen);
                        if (c.enqueueOwnedIpPacket(rawIp, MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS)) {
                            lastActivityMs.set(MasqueTcpFlow.NetPacketCodec.nowMs());
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                    if (isIdleExpired()) {
                        close();
                        break;
                    }
                } catch (IOException ignored) {
                    if (closed.get()) break;
                } catch (Throwable ignored) {
                    if (closed.get()) break;
                }
            }
        }

        void deliverFromTunnel(byte[] ipHdr, int srcIpOff, int srcPort,
                               byte[] payload, int payOff, int payLen) {
            if (closed.get()) return;
            InetAddress targetAddr = clientAddr;
            int targetPort = clientPort;
            if (targetAddr == null || targetPort <= 0 || payLen < 0 || payLen > MAX_UDP_PAYLOAD) return;

            int frameLen = 10 + payLen;
            synchronized (deliverLock) {
                if (closed.get()) return;
                if (deliverBuf.length < frameLen) {
                    deliverBuf = new byte[Math.min(10 + MAX_UDP_PAYLOAD, Math.max(frameLen, deliverBuf.length * 2))];
                }
                byte[] out = deliverBuf;
                out[0] = 0;
                out[1] = 0;
                out[2] = 0;
                out[3] = 0x01; // ATYP=IPv4
                out[4] = ipHdr[srcIpOff];
                out[5] = ipHdr[srcIpOff + 1];
                out[6] = ipHdr[srcIpOff + 2];
                out[7] = ipHdr[srcIpOff + 3];
                out[8] = (byte) (srcPort >>> 8);
                out[9] = (byte) srcPort;
                if (payLen > 0) {
                    System.arraycopy(payload, payOff, out, 10, payLen);
                }
                deliverPacket.setData(out, 0, frameLen);
                deliverPacket.setAddress(targetAddr);
                deliverPacket.setPort(targetPort);
                try {
                    socket.send(deliverPacket);
                    lastActivityMs.set(MasqueTcpFlow.NetPacketCodec.nowMs());
                } catch (IOException ignored) {
                    if (socket.isClosed()) {
                        close();
                    }
                }
            }
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket.close();
                } catch (Throwable ignored) {}
                if (controlSocket != null) {
                    try {
                        controlSocket.close();
                    } catch (Throwable ignored) {}
                }
            }
        }
    }
}
