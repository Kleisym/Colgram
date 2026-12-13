package org.colgram.core;

import android.net.VpnService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** RFC 1928 UDP relay for the authenticated, call-only local listener. */
final class ColgramCallUdpRelay {
    private static final int MAX_PACKET = 65507;
    private static final int MAX_PEERS = 128;
    private static final int IDLE_MS = 180_000;
    private static final int UDP_SOCKET_BUFFER_BYTES = 262144;
    private static final long VOICE_DECOY_COOLDOWN_MS = 15_000L;
    private static final int MAX_UDP_WORKERS = 64;
    private static final int MAX_POOLED_BUFFERS = 16;
    private static final long HOST_DNS_TTL_MS = 60_000L;
    private static final long HOST_DNS_NEG_TTL_MS = 10_000L;
    private static final int MAX_HOST_DNS_CACHE = 512;

    private static final ExecutorService UDP_EXECUTOR = createUdpExecutor();
    private static final ConcurrentLinkedQueue<byte[]> BUFFER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger POOLED_BUFFERS = new AtomicInteger(0);
    private static final ConcurrentHashMap<String, DnsCacheEntry> HOST_DNS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<InetAddress>> HOST_DNS_INFLIGHT =
            new ConcurrentHashMap<>();
    private static final java.util.Set<Map<InetSocketAddress, DatagramSocket>> ACTIVE_UPSTREAM_MAPS =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final java.util.concurrent.atomic.AtomicLong udpEpoch =
            new java.util.concurrent.atomic.AtomicLong(0L);

    private static ExecutorService createUdpExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                0, MAX_UDP_WORKERS, 30L, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "colgram-call-udp-worker");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) -> {});
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final class DnsCacheEntry {
        final InetAddress address;
        final long expiresAt;

        DnsCacheEntry(InetAddress address, long expiresAt) {
            this.address = address;
            this.expiresAt = expiresAt;
        }
    }

    private static byte[] borrowBuffer() {
        byte[] buf = BUFFER_POOL.poll();
        if (buf != null) {
            POOLED_BUFFERS.decrementAndGet();
            return buf;
        }
        return new byte[MAX_PACKET];
    }

    private static void recycleBuffer(byte[] buf) {
        if (buf == null || buf.length != MAX_PACKET) return;
        if (POOLED_BUFFERS.incrementAndGet() <= MAX_POOLED_BUFFERS) {
            BUFFER_POOL.offer(buf);
        } else {
            POOLED_BUFFERS.decrementAndGet();
        }
    }

    private ColgramCallUdpRelay() { }

    static boolean isDiscordIpDiscovery(byte[] buf, int off, int len) {
        return buf != null && off >= 0 && len == 74 && off + len <= buf.length
                && buf[off] == 0x00 && buf[off + 1] == 0x01
                && buf[off + 2] == 0x00 && buf[off + 3] == 0x46;
    }

    static boolean isStunBindingRequest(byte[] buf, int off, int len) {
        return buf != null && off >= 0 && len >= 20 && off + len <= buf.length
                && buf[off] == 0x00 && buf[off + 1] == 0x01
                && buf[off + 4] == 0x21 && buf[off + 5] == 0x12
                && buf[off + 6] == (byte) 0xA4 && buf[off + 7] == 0x42;
    }

    static int voiceDecoyCount(InetSocketAddress target, byte[] buf, int off, int len) {
        if (len <= 0) return 0;
        if (isDiscordIpDiscovery(buf, off, len)) return 2;
        if (isStunBindingRequest(buf, off, len)
                && target != null && target.getAddress() != null
                && ColgramTelegramDcAddresses.isKnownAddress(target.getAddress().getHostAddress())) {
            return 1;
        }
        return 0;
    }

    private static void tuneUdpBuffers(DatagramSocket sock) {
        try { sock.setReceiveBufferSize(UDP_SOCKET_BUFFER_BYTES); } catch (Throwable ignored) {}
        try { sock.setSendBufferSize(UDP_SOCKET_BUFFER_BYTES); } catch (Throwable ignored) {}
    }

    static void serve(VpnService vpn, Socket control, InputStream in, OutputStream out)
            throws IOException {
        if (vpn == null) throw new IOException("Call VPN has stopped");
        Map<InetSocketAddress, DatagramSocket> upstreams = new ConcurrentHashMap<>();
        ACTIVE_UPSTREAM_MAPS.add(upstreams);
        Map<InetSocketAddress, InetSocketAddress> targetClients = new ConcurrentHashMap<>();
        Map<InetSocketAddress, Long> decoyCooldown = new ConcurrentHashMap<>();
        AtomicReference<InetSocketAddress> activeClient = new AtomicReference<>();
        InetAddress loopback = control.getLocalAddress();
        try (DatagramSocket relay = new DatagramSocket(new InetSocketAddress(loopback, 0))) {
            tuneUdpBuffers(relay);
            // RFC 1928: returned BND.ADDR/BND.PORT is the actual client UDP destination.
            int port = relay.getLocalPort();
            out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, (byte) (port >>> 8), (byte) port});
            out.flush();
            control.setSoTimeout(0);
            relay.setSoTimeout(IDLE_MS);
            Thread guard = new Thread(() -> {
                try {
                    byte[] discard = new byte[128];
                    while (in.read(discard) >= 0) { /* the TCP connection owns the UDP lifetime */ }
                } catch (IOException ignored) {
                } finally {
                    relay.close();
                }
            }, "colgram-call-udp-control");
            guard.setDaemon(true);
            guard.start();

            byte[] bytes = borrowBuffer();
            try {
                DatagramPacket decoyPkt = new DatagramPacket(new byte[1], 1);
                DatagramPacket upstreamSendPkt = new DatagramPacket(bytes, 0, 0);
                DatagramPacket request = new DatagramPacket(bytes, bytes.length);
                while (!relay.isClosed()) {
                    request.setLength(bytes.length);
                    try {
                        relay.receive(request);
                    } catch (SocketTimeoutException idle) {
                        break;
                    }
                    if (!control.getInetAddress().equals(request.getAddress())) continue;
                    InetSocketAddress sender = new InetSocketAddress(request.getAddress(), request.getPort());
                    Frame frame = Frame.parse(bytes, request.getLength());
                    if (frame == null) continue;
                    activeClient.set(sender);
                    int payloadLen = request.getLength() - frame.payloadOffset;
                    if (payloadLen <= 0) continue;

                    // Zero-lag (<0.2 ms) NetPulse-parity synthetic QUIC Version Negotiation (0x00000000)
                    // on UDP/443: forces immediate HTTP/3 -> TCP TLS 1.3 fallback with zero upstream RTT,
                    // while ALWAYS preserving Telegram DC / *.telegram.org VoIP and STUN UDP packets.
                    boolean telegramVoipTarget = frame.hostname
                            ? ColgramQuicRejector.isTelegramVoipExemptHost(frame.hostString())
                            : ColgramQuicRejector.isTelegramDcAddress(frame.address);
                    if (frame.port == ColgramQuicRejector.QUIC_PORT
                            && !telegramVoipTarget
                            && !ColgramQuicRejector.isStunPacket(bytes, frame.payloadOffset, payloadLen)
                            && ColgramQuicRejector.isQuicLongHeader(bytes, frame.payloadOffset, payloadLen)) {
                        byte[] vn = ColgramQuicRejector.buildQuicVersionNegotiationPayload(
                                bytes, frame.payloadOffset, payloadLen);
                        if (vn != null && !frame.hostname) {
                            try {
                                InetSocketAddress srcEp = new InetSocketAddress(
                                        InetAddress.getByAddress(frame.address), frame.port);
                                byte[] hdr = responseHeader(srcEp);
                                byte[] replyBuf = new byte[hdr.length + vn.length];
                                System.arraycopy(hdr, 0, replyBuf, 0, hdr.length);
                                System.arraycopy(vn, 0, replyBuf, hdr.length, vn.length);
                                relay.send(new DatagramPacket(replyBuf, replyBuf.length, sender));
                            } catch (Throwable ignored) {}
                        }
                        continue;
                    }

                    if (frame.hostname) {
                        String host = frame.hostString();
                        if (!ColgramDohResolver.isIpLiteral(host)) {
                            InetAddress cached = lookupCachedHost(host);
                            if (cached == null) {
                                byte[] payloadCopy = Arrays.copyOfRange(bytes, frame.payloadOffset, request.getLength());
                                resolveAndDispatchAsync(vpn, relay, host, frame.port, sender,
                                        payloadCopy, upstreams, targetClients, activeClient, decoyCooldown);
                                continue;
                            }
                            if (isDisallowedAddress(cached)) continue;
                            InetSocketAddress target = new InetSocketAddress(cached, frame.port);
                            dispatchDatagram(vpn, relay, target, sender, bytes, frame.payloadOffset, payloadLen,
                                    upstreams, targetClients, activeClient, decoyCooldown, decoyPkt, upstreamSendPkt);
                            continue;
                        }
                    }

                    try {
                        InetSocketAddress target = frame.destination(vpn);
                        if (target.isUnresolved() || isDisallowedAddress(target.getAddress())) continue;
                        dispatchDatagram(vpn, relay, target, sender, bytes, frame.payloadOffset, payloadLen,
                                upstreams, targetClients, activeClient, decoyCooldown, decoyPkt, upstreamSendPkt);
                    } catch (IOException | RuntimeException unreachable) {
                        // A datagram target failure cannot redirect the association onto another route.
                    }
                }
            } finally {
                recycleBuffer(bytes);
            }
        } finally {
            ACTIVE_UPSTREAM_MAPS.remove(upstreams);
            for (DatagramSocket upstream : upstreams.values()) upstream.close();
        }
    }

    private static boolean isDisallowedAddress(InetAddress addr) {
        return addr == null || addr.isAnyLocalAddress()
                || addr.isLoopbackAddress() || addr.isMulticastAddress();
    }

    private static void dispatchDatagram(VpnService vpn, DatagramSocket relay, InetSocketAddress target,
            InetSocketAddress sender, byte[] payloadBuf, int payloadOffset, int payloadLen,
            Map<InetSocketAddress, DatagramSocket> upstreams,
            Map<InetSocketAddress, InetSocketAddress> targetClients,
            AtomicReference<InetSocketAddress> activeClient,
            Map<InetSocketAddress, Long> decoyCooldown,
            DatagramPacket decoyPkt, DatagramPacket upstreamSendPkt) throws IOException {
        if (relay.isClosed() || target.isUnresolved() || isDisallowedAddress(target.getAddress())) return;
        targetClients.put(target, sender);
        DatagramSocket upstream = getOrCreateUpstream(
                vpn, target, relay, upstreams, targetClients, activeClient);
        if (upstream == null) return;
        int decoyCount = voiceDecoyCount(target, payloadBuf, payloadOffset, payloadLen);
        if (decoyCount > 0) {
            long nowMs = System.currentTimeMillis();
            Long lastBurst = decoyCooldown.get(target);
            if (lastBurst == null || nowMs - lastBurst >= VOICE_DECOY_COOLDOWN_MS) {
                if (decoyCooldown.size() > MAX_PEERS * 2) decoyCooldown.clear();
                decoyCooldown.put(target, nowMs);
                for (int d = 0; d < decoyCount; d++) {
                    byte[] decoy = ColgramPolymorphicStealth.buildPolymorphicVoiceUdpDecoy();
                    decoyPkt.setData(decoy, 0, decoy.length);
                    upstream.send(decoyPkt);
                }
            }
        }
        upstreamSendPkt.setData(payloadBuf, payloadOffset, payloadLen);
        upstream.send(upstreamSendPkt);
    }

    private static void safeLogW(String msg) {
        try {
            android.util.Log.w("ColgramCallUdp", msg);
        } catch (Throwable ignored) {}
    }

    static DatagramSocket openProtectedUpstreamSocket(VpnService vpn) throws IOException {
        DatagramSocket upstream = new DatagramSocket(null);
        try {
            tuneUdpBuffers(upstream);
            if (!vpn.protect(upstream)) {
                boolean selfExcluded = (vpn != null && vpn == ColgramDpiBypass.activeSystemDpiVpn());
                if (!selfExcluded) {
                    throw new IOException("UDP socket protection failed");
                }
                safeLogW("UDP relay protect(upstream) returned false on self-excluded app; continuing unprotected");
            }
            return upstream;
        } catch (IOException | RuntimeException failed) {
            upstream.close();
            throw failed;
        }
    }

    private static DatagramSocket getOrCreateUpstream(VpnService vpn, InetSocketAddress target,
            DatagramSocket relay, Map<InetSocketAddress, DatagramSocket> upstreams,
            Map<InetSocketAddress, InetSocketAddress> targetClients,
            AtomicReference<InetSocketAddress> activeClient) throws IOException {
        DatagramSocket existing = upstreams.get(target);
        if (existing != null && !existing.isClosed()) return existing;
        synchronized (upstreams) {
            existing = upstreams.get(target);
            if (existing != null && !existing.isClosed()) return existing;
            if (upstreams.size() >= MAX_PEERS) return null;
            // Same-socket decoy reuse keeps the exact 5-tuple without raw fd extraction
            // or bionic fdsan / Android hidden-API hazards.
            DatagramSocket upstream = openProtectedUpstreamSocket(vpn);
            try {
                upstream.connect(target);
                upstream.setSoTimeout(IDLE_MS);
            } catch (IOException | RuntimeException failed) {
                upstream.close();
                throw failed;
            }
            upstreams.put(target, upstream);
            if (!readReplies(upstream, target, relay, targetClients, activeClient, upstreams)) {
                upstreams.remove(target, upstream);
                upstream.close();
                return null;
            }
            return upstream;
        }
    }

    private static boolean readReplies(DatagramSocket upstream, InetSocketAddress target,
            DatagramSocket relay, Map<InetSocketAddress, InetSocketAddress> targetClients,
            AtomicReference<InetSocketAddress> activeClient,
            Map<InetSocketAddress, DatagramSocket> upstreams) {
        try {
            UDP_EXECUTOR.execute(() -> {
                byte[] header = responseHeader(target);
                byte[] bytes = borrowBuffer();
                System.arraycopy(header, 0, bytes, 0, header.length);
                final int maxPayload = MAX_PACKET - header.length;
                DatagramPacket reply = new DatagramPacket(bytes, header.length, maxPayload);
                DatagramPacket sendPkt = new DatagramPacket(bytes, 0, 0);
                try {
                    while (!relay.isClosed()) {
                        reply.setData(bytes, header.length, maxPayload);
                        upstream.receive(reply);
                        int payloadLen = reply.getLength();
                        if (payloadLen <= 0 || header.length + payloadLen > MAX_PACKET) continue;
                        InetSocketAddress destClient = targetClients.get(target);
                        if (destClient == null) destClient = activeClient.get();
                        if (destClient == null) continue;
                        sendPkt.setSocketAddress(destClient);
                        sendPkt.setData(bytes, 0, header.length + payloadLen);
                        relay.send(sendPkt);
                    }
                } catch (IOException ended) {
                    // Control close or idle timeout.
                } finally {
                    recycleBuffer(bytes);
                    upstream.close();
                    upstreams.remove(target, upstream);
                }
            });
            return true;
        } catch (RejectedExecutionException poolFull) {
            return false;
        }
    }

    private static void resolveAndDispatchAsync(VpnService vpn, DatagramSocket relay,
            String host, int port, InetSocketAddress sender, byte[] payload,
            Map<InetSocketAddress, DatagramSocket> upstreams,
            Map<InetSocketAddress, InetSocketAddress> targetClients,
            AtomicReference<InetSocketAddress> activeClient,
            Map<InetSocketAddress, Long> decoyCooldown) {
        try {
            UDP_EXECUTOR.execute(() -> {
                try {
                    if (relay.isClosed()) return;
                    InetAddress addr = resolveHostWithCoalesce(host, vpn);
                    if (relay.isClosed() || isDisallowedAddress(addr)) return;
                    InetSocketAddress target = new InetSocketAddress(addr, port);
                    DatagramPacket decoyPkt = new DatagramPacket(new byte[1], 1);
                    DatagramPacket sendPkt = new DatagramPacket(payload, 0, payload.length);
                    dispatchDatagram(vpn, relay, target, sender, payload, 0, payload.length,
                            upstreams, targetClients, activeClient, decoyCooldown, decoyPkt, sendPkt);
                } catch (Throwable ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private static InetAddress lookupCachedHost(String host) {
        if (host == null) return null;
        String key = host.toLowerCase(java.util.Locale.ROOT);
        DnsCacheEntry entry = HOST_DNS_CACHE.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() >= entry.expiresAt) {
            HOST_DNS_CACHE.remove(key, entry);
            return null;
        }
        return entry.address;
    }

    private static void cacheHost(String host, InetAddress address) {
        if (host == null) return;
        long now = System.currentTimeMillis();
        if (HOST_DNS_CACHE.size() >= MAX_HOST_DNS_CACHE) {
            HOST_DNS_CACHE.entrySet().removeIf(e -> now >= e.getValue().expiresAt);
            if (HOST_DNS_CACHE.size() >= MAX_HOST_DNS_CACHE) HOST_DNS_CACHE.clear();
        }
        long ttl = address != null ? HOST_DNS_TTL_MS : HOST_DNS_NEG_TTL_MS;
        HOST_DNS_CACHE.put(host.toLowerCase(java.util.Locale.ROOT), new DnsCacheEntry(address, now + ttl));
    }

    /** Flushes stale host DNS answers and closes protected UDP upstream sockets bound to the prior network. */
    public static int onNetworkChanged() {
        udpEpoch.incrementAndGet();
        HOST_DNS_CACHE.clear();
        for (CompletableFuture<InetAddress> f : HOST_DNS_INFLIGHT.values()) {
            f.complete(null);
        }
        HOST_DNS_INFLIGHT.clear();
        int closed = 0;
        for (Map<InetSocketAddress, DatagramSocket> map : ACTIVE_UPSTREAM_MAPS) {
            for (DatagramSocket sock : map.values()) {
                if (sock != null) {
                    try {
                        sock.close();
                        closed++;
                    } catch (Throwable ignored) {}
                }
            }
            map.clear();
        }
        return closed;
    }

    static void registerUpstreamMapForTest(Map<InetSocketAddress, DatagramSocket> map) {
        if (map != null) ACTIVE_UPSTREAM_MAPS.add(map);
    }

    static void unregisterUpstreamMapForTest(Map<InetSocketAddress, DatagramSocket> map) {
        if (map != null) ACTIVE_UPSTREAM_MAPS.remove(map);
    }

    private static InetAddress resolveHostWithCoalesce(String host, VpnService vpn) {
        InetAddress cached = lookupCachedHost(host);
        if (cached != null) return cached;
        final long startEpoch = udpEpoch.get();
        String key = host.toLowerCase(java.util.Locale.ROOT);
        CompletableFuture<InetAddress> created = new CompletableFuture<>();
        CompletableFuture<InetAddress> existing = HOST_DNS_INFLIGHT.putIfAbsent(key, created);
        if (existing != null) {
            try {
                return existing.get(6000L, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                return null;
            }
        }
        InetAddress resolved = null;
        try {
            if (ColgramConfig.isDohEnabled() && !ColgramDohResolver.isIpLiteral(host)) {
                VpnService protVpn = vpn != null ? vpn : ColgramDpiBypass.activeSystemDpiVpn();
                resolved = protVpn != null
                        ? ColgramDohResolver.resolveProtected(host, protVpn::protect, protVpn::protect)
                        : ColgramDohResolver.resolveOrNull(host);
            }
            if (resolved == null && vpn == null && ColgramDpiBypass.activeSystemDpiVpn() == null
                    && !ColgramConfig.isStrictProxySecurityEnabled()
                    && !ColgramConfig.isMaxAnonymityEnabled()) {
                resolved = InetAddress.getByName(host);
            }
            if (resolved != null && startEpoch == udpEpoch.get()) cacheHost(host, resolved);
            created.complete(resolved);
            return resolved;
        } catch (Throwable ignored) {
            created.complete(null);
            return null;
        } finally {
            HOST_DNS_INFLIGHT.remove(key, created);
        }
    }

    static byte[] responseHeader(InetSocketAddress source) {
        byte[] ip = source.getAddress().getAddress();
        byte[] header = new byte[6 + ip.length];
        header[3] = (byte) (ip.length == 4 ? 1 : 4);
        System.arraycopy(ip, 0, header, 4, ip.length);
        header[header.length - 2] = (byte) (source.getPort() >>> 8);
        header[header.length - 1] = (byte) source.getPort();
        return header;
    }

    static final class Frame {
        final byte[] address;
        final boolean hostname;
        final int port;
        final int payloadOffset;

        Frame(byte[] address, boolean hostname, int port, int payloadOffset) {
            this.address = address;
            this.hostname = hostname;
            this.port = port;
            this.payloadOffset = payloadOffset;
        }

        String hostString() {
            return new String(address, StandardCharsets.US_ASCII);
        }

        InetSocketAddress destination() throws IOException {
            return destination(null);
        }

        InetSocketAddress destination(VpnService vpn) throws IOException {
            if (hostname) {
                String host = hostString();
                if (ColgramDohResolver.isIpLiteral(host)) {
                    return new InetSocketAddress(InetAddress.getByName(host), port);
                }
                InetAddress resolved = resolveHostWithCoalesce(host, vpn);
                if (resolved != null) return new InetSocketAddress(resolved, port);
                if (ColgramConfig.isStrictProxySecurityEnabled()
                        || ColgramConfig.isMaxAnonymityEnabled()
                        || vpn != null
                        || ColgramDpiBypass.activeSystemDpiVpn() != null) {
                    return InetSocketAddress.createUnresolved(host, port);
                }
                return new InetSocketAddress(InetAddress.getByName(host), port);
            }
            return new InetSocketAddress(InetAddress.getByAddress(address), port);
        }

        static Frame parse(byte[] bytes, int length) {
            if (length < 8 || length > bytes.length
                    || bytes[0] != 0 || bytes[1] != 0 || bytes[2] != 0) return null;
            int start = 4;
            int size;
            boolean hostname = false;
            switch (bytes[3] & 0xff) {
                case 1: size = 4; break;
                case 4: size = 16; break;
                case 3:
                    start = 5;
                    size = bytes[4] & 0xff;
                    if (size == 0) return null;
                    hostname = true;
                    break;
                default: return null;
            }
            int end = start + size;
            if (end + 2 > length) return null;
            int port = ((bytes[end] & 0xff) << 8) | (bytes[end + 1] & 0xff);
            return port == 0 ? null : new Frame(Arrays.copyOfRange(bytes, start, end),
                    hostname, port, end + 2);
        }
    }
}
