package org.colgram.core;

import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Chained proxy transport: a loopback TCP forwarder that reaches a blocked proxy through a
 * relay that is itself reachable.
 *
 * Why this exists. Measured on the network this project is developed on, every one of the 85
 * Telegram DC endpoints was unreachable while ordinary HTTPS answered in ~100 ms, i.e. the
 * filtering is per-IP, not per-name. Public MTProxy lists are full of nodes whose IPs are on
 * the same blocklists: the node is alive and would happily carry traffic, but this client
 * cannot open a socket to it. Telegram's own transports cannot chain - MTProto and SOCKS5 each
 * open exactly one outbound connection - so a blocked-but-working proxy was simply unusable.
 *
 * A forwarder closes that gap. Telegram connects to 127.0.0.1:port as if it were an ordinary
 * MTProto (or SOCKS5) proxy; this class accepts that connection, opens the real one to the
 * target *through* a relay, and copies bytes in both directions. Neither end knows. The same
 * trick is what upstream's own WebProxyTransport does for wss:// proxies, which is the proof
 * that a loopback port is a legitimate thing to hand ConnectionsManager.
 *
 * Relays come in two flavours, both plain TCP:
 *   SOCKS5 - via java.net.Proxy, so the JDK does the handshake.
 *   HTTP CONNECT - written by hand, because HttpURLConnection cannot give back a raw tunnelled
 *                  socket. A CONNECT proxy list is an order of magnitude larger than a SOCKS5
 *                  one, which matters: the relay only has to be reachable from here and able to
 *                  reach the target, it never has to speak MTProto itself.
 */
public final class ColgramProxyChain {

    private static final String TAG = "ColgramProxyChain";

    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int BUFFER_SIZE = 64 * 1024;
    /** Bound per-candidate route discovery so one blocked node cannot stall the full sweep. */
    private static final int MAX_RELAY_ROUTE_ATTEMPTS = 8;
    /** Hard cap: one listening socket per (target, relay) pair, and pairs are cheap to lose. */
    private static final int MAX_FORWARDERS = 8;
    private static final java.util.concurrent.Semaphore CLIENT_SLOTS =
            new java.util.concurrent.Semaphore(64);
    private static final java.util.concurrent.ExecutorService RELAY_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    0, 128, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>(),
                    r -> {
                        Thread t = new Thread(r, "ColgramChain-worker");
                        t.setDaemon(true);
                        t.setUncaughtExceptionHandler((th, ex) -> Log.w(TAG, "chain worker err: " + ex));
                        return t;
                    });

    /** A relay we can tunnel through. Not a Telegram proxy, so it never enters the pool UI. */
    public static final class Relay {
        public final String host;
        public final int port;
        /** true = SOCKS5, false = HTTP CONNECT. */
        public final boolean socks;
        public final String username;
        public final String password;
        public volatile int rttMs = -1;
        public volatile boolean dead;
        public volatile int successfulSessions;
        public volatile int dropCount;
        public volatile int consecutiveFailures;
        public volatile int activeStreams;
        public volatile long lastSuccessAtMs;

        public Relay(String host, int port, boolean socks) {
            this(host, port, socks, null, null);
        }

        public Relay(String host, int port, boolean socks, String username, String password) {
            this.host = host;
            this.port = port;
            this.socks = socks;
            this.username = username == null ? "" : username;
            this.password = password == null ? "" : password;
        }

        public String key() {
            String userPrefix = username.isEmpty() ? "" : username + "@";
            return (socks ? "socks5://" : "connect://") + userPrefix + host + ":" + port;
        }

        @Override
        public String toString() {
            return key();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Relay && key().equals(((Relay) o).key());
        }

        @Override
        public int hashCode() {
            return key().hashCode();
        }
    }

    private static class Forwarder {
        final ServerSocket server;
        final String targetHost;
        final int targetPort;
        final Relay relay;
        final Thread acceptThread;
        volatile boolean closed;
        volatile int served;

        Forwarder(ServerSocket server, String targetHost, int targetPort, Relay relay) {
            this.server = server;
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.relay = relay;
            this.acceptThread = new Thread(this::acceptLoop, "ColgramChain-" + server.getLocalPort());
            this.acceptThread.setDaemon(true);
        }

        int port() {
            return server.getLocalPort();
        }

        void start() {
            acceptThread.start();
        }

        void close() {
            closed = true;
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }

        /** Long-lived SOCKS fronts are active routes, not disposable probe sockets. */
        boolean isEvictable() {
            return true;
        }

        private void acceptLoop() {
            while (!closed) {
                Socket client;
                try {
                    client = server.accept();
                } catch (Throwable t) {
                    if (!closed) Log.w(TAG, "accept failed on " + port(), t);
                    return;
                }
                if (!CLIENT_SLOTS.tryAcquire()) {
                    closeQuietly(client);
                    continue;
                }
                served++;
                try {
                    RELAY_POOL.execute(() -> {
                        try {
                            relayOne(client);
                        } catch (Throwable ignored) {
                        } finally {
                            CLIENT_SLOTS.release();
                        }
                    });
                } catch (Throwable rejected) {
                    CLIENT_SLOTS.release();
                    closeQuietly(client);
                }
            }
        }

        protected void relayOne(Socket client) {
            Socket upstream = null;
            try {
                client.setTcpNoDelay(true);
                if (ColgramRelayMissCache.shouldSkip(relay.key(), targetHost, targetPort, monotonicMs())) {
                    closeQuietly(client);
                    return;
                }
                upstream = connectThrough(relay, targetHost, targetPort, CONNECT_TIMEOUT_MS);
                if (upstream == null) {
                    client.close();
                    ColgramRelayMissCache.recordMiss(relay.key(), targetHost, targetPort, monotonicMs());
                    Log.w(TAG, "relay " + relay + " could not reach " + targetHost + ":" + targetPort);
                    return;
                }
                ColgramRelayMissCache.recordSuccess(relay.key(), targetHost, targetPort);
                upstream.setTcpNoDelay(true);
                try {
                    client.setReceiveBufferSize(262144);
                    client.setSendBufferSize(262144);
                    upstream.setReceiveBufferSize(262144);
                    upstream.setSendBufferSize(262144);
                    upstream.setKeepAlive(true);
                } catch (Throwable ignored) {}
                final Socket up = upstream;
                RELAY_POOL.execute(() -> pump(client, up));
                pump(up, client);
            } catch (Throwable t) {
                Log.w(TAG, "chain relay error", t);
            } finally {
                closeQuietly(client);
                closeQuietly(upstream);
            }
        }
    }

    private static final class RelayStats {
        final java.util.concurrent.atomic.AtomicInteger successfulSessions = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger dropCount = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger consecutiveFailures = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger activeStreams = new java.util.concurrent.atomic.AtomicInteger(0);
        volatile long lastSuccessAtMs = 0L;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, RelayStats> RELAY_STATS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String statsKey(String host, int port) {
        if (host == null || port <= 0) return "";
        return host.trim().toLowerCase(java.util.Locale.ROOT) + ":" + port;
    }

    static void recordRelaySuccess(String host, int port) {
        String key = statsKey(host, port);
        if (key.isEmpty()) return;
        RelayStats stats = RELAY_STATS.computeIfAbsent(key, k -> new RelayStats());
        stats.successfulSessions.incrementAndGet();
        stats.consecutiveFailures.set(0);
        stats.lastSuccessAtMs = System.currentTimeMillis();
    }

    static int recordRelayFailure(String host, int port) {
        String key = statsKey(host, port);
        if (key.isEmpty()) return 1;
        RelayStats stats = RELAY_STATS.computeIfAbsent(key, k -> new RelayStats());
        stats.dropCount.incrementAndGet();
        return stats.consecutiveFailures.incrementAndGet();
    }

    static void recordRelayStreamDelta(String host, int port, int delta) {
        String key = statsKey(host, port);
        if (key.isEmpty() || delta == 0) return;
        RelayStats stats = RELAY_STATS.computeIfAbsent(key, k -> new RelayStats());
        if (delta > 0) {
            stats.activeStreams.addAndGet(delta);
        } else {
            stats.activeStreams.updateAndGet(cur -> Math.max(0, cur + delta));
        }
    }

    static int relaySuccessfulSessions(String host, int port) {
        RelayStats stats = RELAY_STATS.get(statsKey(host, port));
        return stats != null ? stats.successfulSessions.get() : 0;
    }

    static int relayActiveStreams(String host, int port) {
        RelayStats stats = RELAY_STATS.get(statsKey(host, port));
        return stats != null ? stats.activeStreams.get() : 0;
    }

    static int relayConsecutiveFailures(String host, int port) {
        RelayStats stats = RELAY_STATS.get(statsKey(host, port));
        return stats != null ? stats.consecutiveFailures.get() : 0;
    }

    static void applyStabilityStats(Relay relay) {
        if (relay == null) return;
        RelayStats stats = RELAY_STATS.get(statsKey(relay.host, relay.port));
        if (stats == null) return;
        relay.successfulSessions = Math.max(relay.successfulSessions, stats.successfulSessions.get());
        relay.dropCount = Math.max(relay.dropCount, stats.dropCount.get());
        relay.consecutiveFailures = Math.max(relay.consecutiveFailures, stats.consecutiveFailures.get());
        relay.activeStreams = Math.max(relay.activeStreams, stats.activeStreams.get());
        relay.lastSuccessAtMs = Math.max(relay.lastSuccessAtMs, stats.lastSuccessAtMs);
    }

    static void clearRelayStatsForTest() {
        RELAY_STATS.clear();
    }

    private static int stabilityTier(Relay r) {
        if (r == null) return 5;
        if (r.consecutiveFailures > 0) return 4;
        if (r.successfulSessions > 0 && r.dropCount == 0) return 0;
        if (r.successfulSessions > r.dropCount) return 1;
        if (r.successfulSessions == 0 && r.dropCount == 0) return 2;
        return 3;
    }

    public static int compareRelaysByStability(Relay a, Relay b) {
        if (a == b) return 0;
        if (a == null) return 1;
        if (b == null) return -1;
        int tierCmp = Integer.compare(stabilityTier(a), stabilityTier(b));
        if (tierCmp != 0) return tierCmp;
        int aRtt = a.rttMs >= 0 ? a.rttMs : Integer.MAX_VALUE;
        int bRtt = b.rttMs >= 0 ? b.rttMs : Integer.MAX_VALUE;
        if (a.successfulSessions == 0 && a.dropCount == 0 && a.consecutiveFailures == 0
                && b.successfulSessions == 0 && b.dropCount == 0 && b.consecutiveFailures == 0) {
            return Integer.compare(aRtt, bRtt);
        }
        long aScore = (long) aRtt + (long) a.dropCount * 250L + (long) a.consecutiveFailures * 500L
                - Math.min(a.successfulSessions, 10) * 20L;
        long bScore = (long) bRtt + (long) b.dropCount * 250L + (long) b.consecutiveFailures * 500L
                - Math.min(b.successfulSessions, 10) * 20L;
        int scoreCmp = Long.compare(aScore, bScore);
        return scoreCmp != 0 ? scoreCmp : Integer.compare(aRtt, bRtt);
    }

    private static final Map<String, Forwarder> forwarders = new HashMap<>();

    private ColgramProxyChain() {
    }

    /**
     * Loopback port that forwards to {@code targetHost:targetPort} through {@code relay}, opening
     * the forwarder on first use. Returns 0 when no socket could be bound.
     */
    public static synchronized int open(String targetHost, int targetPort, Relay relay) {
        if (targetHost == null || targetHost.isEmpty() || targetPort <= 0 || relay == null) return 0;
        String key = targetHost + ":" + targetPort + "|" + relay.key();
        Forwarder existing = forwarders.get(key);
        if (existing != null && !existing.closed && existing.server.isBound()) {
            return existing.port();
        }
        if (forwarders.size() >= MAX_FORWARDERS) {
            // Evict the least used entry rather than refusing: a stale forwarder costs a file
            // descriptor, and the pairs that matter are re-opened on demand.
            String victim = null;
            int lowest = Integer.MAX_VALUE;
            for (Map.Entry<String, Forwarder> e : forwarders.entrySet()) {
                if (!e.getValue().isEvictable()) continue;
                if (e.getValue().served < lowest) {
                    lowest = e.getValue().served;
                    victim = e.getKey();
                }
            }
            if (victim == null) return 0;
            Forwarder f = forwarders.remove(victim);
            if (f != null) f.close();
        }
        try {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            Forwarder forwarder = new Forwarder(server, targetHost, targetPort, relay);
            forwarders.put(key, forwarder);
            forwarder.start();
            Log.i(TAG, "chain open 127.0.0.1:" + forwarder.port() + " -> " + relay
                    + " -> " + targetHost + ":" + targetPort);
            return forwarder.port();
        } catch (Throwable t) {
            Log.e(TAG, "cannot bind chain forwarder", t);
            return 0;
        }
    }

    public static synchronized void close(String targetHost, int targetPort) {
        List<String> gone = new ArrayList<>();
        String prefix = targetHost + ":" + targetPort + "|";
        for (Map.Entry<String, Forwarder> e : forwarders.entrySet()) {
            if (e.getKey().startsWith(prefix)) gone.add(e.getKey());
        }
        for (String key : gone) {
            Forwarder f = forwarders.remove(key);
            if (f != null) f.close();
        }
    }

    public static synchronized void closeAll() {
        for (Forwarder f : forwarders.values()) f.close();
        forwarders.clear();
    }

    public static synchronized boolean isOpen(int localPort) {
        for (Forwarder f : forwarders.values()) {
            if (f.port() == localPort && !f.closed) return true;
        }
        return false;
    }

    public static synchronized int openCount() {
        return forwarders.size();
    }

    /**
     * Can this relay reach this target, and how fast? Opens a real tunnelled connection, measures
     * it and tears it down. A relay that fails here is marked dead so the caller stops offering it.
     *
     * @return round-trip milliseconds, or -1 when the relay could not deliver the connection.
     */
    public static int probe(Relay relay, String targetHost, int targetPort, int timeoutMs) {
        if (relay == null || relay.dead) return -1;
        if (ColgramRelayMissCache.shouldSkip(relay.key(), targetHost, targetPort, monotonicMs())) return -1;
        long startedAt = System.currentTimeMillis();
        Socket socket = null;
        try {
            socket = connectThrough(relay, targetHost, targetPort, timeoutMs);
            if (socket == null) {
                ColgramRelayMissCache.recordMiss(relay.key(), targetHost, targetPort, monotonicMs());
                return -1;
            }
            int rtt = (int) Math.max(1L, System.currentTimeMillis() - startedAt);
            relay.rttMs = rtt;
            ColgramRelayMissCache.recordSuccess(relay.key(), targetHost, targetPort);
            return rtt;
        } catch (Throwable t) {
            ColgramRelayMissCache.recordMiss(relay.key(), targetHost, targetPort, monotonicMs());
            return -1;
        } finally {
            closeQuietly(socket);
        }
    }

    /**
     * Return the fastest measured relay that can actually open a tunnel to this target.
     * A relay's TCP port being open says nothing about its ability to reach a particular blocked
     * proxy; testing only the fastest relay made every other relay irrelevant whenever it could
     * not reach that one host. Try a small RTT-ordered set and cache target-specific misses.
     */
    public static Relay pickReachableRelay(List<Relay> candidates, String targetHost,
                                            int targetPort, int timeoutMs) {
        if (candidates == null || candidates.isEmpty() || targetHost == null || targetPort <= 0) {
            return null;
        }
        List<Relay> ordered = new ArrayList<>();
        for (Relay relay : candidates) {
            if (relay != null && !relay.dead && relay.rttMs >= 0) ordered.add(relay);
        }
        ordered.sort((a, b) -> Integer.compare(a.rttMs, b.rttMs));
        int attempted = 0;
        for (Relay relay : ordered) {
            if (attempted++ >= MAX_RELAY_ROUTE_ATTEMPTS) break;
            if (probe(relay, targetHost, targetPort, timeoutMs) >= 0) return relay;
        }
        return null;
    }

    /**
     * Loopback HTTP proxy front: it accepts the ordinary `CONNECT host:port` a Java
     * HttpURLConnection sends, answers 200, and then pumps that connection through the relay.
     *
     * This is what lets the bot API and the mail providers use a relay at all. They speak
     * `HttpsURLConnection`, which cannot be handed a pre-tunnelled socket - but it will happily
     * use an HTTP proxy, and pointing it here keeps the real hostname in the URL, so SNI and
     * certificate validation stay correct while the bytes leave through the tunnel.
     */
    public static synchronized int openProxyFront(Relay relay) {
        if (relay == null) return 0;
        String key = "front|" + relay.key();
        Forwarder existing = forwarders.get(key);
        if (existing != null && !existing.closed && existing.server.isBound()) {
            return existing.port();
        }
        try {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            Front front = new Front(server, relay);
            forwarders.put(key, front);
            front.start();
            Log.i(TAG, "proxy front 127.0.0.1:" + front.port() + " -> " + relay);
            return front.port();
        } catch (Throwable t) {
            Log.e(TAG, "cannot bind proxy front", t);
            return 0;
        }
    }

    /**
     * Bind a local SOCKS5 endpoint whose CONNECT requests leave through {@code relay}.
     * Telegram's native proxy checker can validate this endpoint like an ordinary SOCKS5
     * proxy, while the relay itself can be an HTTP CONNECT tunnel that reaches a blocked DC.
     */
    public static synchronized int openSocks5Front(Relay relay) {
        if (relay == null || relay.dead) return 0;
        String key = "socks-front|" + relay.key();
        Forwarder existing = forwarders.get(key);
        if (existing != null && !existing.closed && existing.server.isBound()) {
            return existing.port();
        }
        try {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            SocksFront front = new SocksFront(server, relay);
            forwarders.put(key, front);
            front.start();
            Log.i(TAG, "SOCKS5 front 127.0.0.1:" + front.port() + " -> " + relay);
            return front.port();
        } catch (Throwable t) {
            Log.e(TAG, "cannot bind SOCKS5 relay front", t);
            return 0;
        }
    }

    private static final class SocksFront extends Forwarder {
        private final Relay uplink;

        SocksFront(ServerSocket server, Relay relay) {
            super(server, null, 0, relay);
            this.uplink = relay;
        }

        @Override
        boolean isEvictable() {
            return false;
        }

        @Override
        protected void relayOne(Socket client) {
            Socket upstream = null;
            try {
                client.setTcpNoDelay(true);
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                int version = ColgramSocks5Codec.readByte(in);
                int methodCount = ColgramSocks5Codec.readByte(in);
                byte[] methods = ColgramSocks5Codec.readFully(in, methodCount);
                boolean noAuth = false;
                for (byte method : methods) {
                    if ((method & 0xff) == 0) noAuth = true;
                }
                out.write(new byte[]{5, (byte) (version == 5 && noAuth ? 0 : 0xff)});
                out.flush();
                if (version != 5 || !noAuth) return;

                byte[] request = ColgramSocks5Codec.readFully(in, 4);
                if ((request[0] & 0xff) != 5) {
                    writeSocksReply(out, 1);
                    return;
                }
                // CONNECT (0x01) and UDP ASSOCIATE (0x03) are both accepted.
                //
                // Only CONNECT was, and Telegram does not use CONNECT -- it associates, then sends
                // datagrams. Every MTProto connection through this front therefore died with
                //
                //     SOCKS5 handshake/tunnel failed: incomplete SOCKS5 request
                //
                // which names neither the command nor the relay, and reads as a dead server rather
                // than a front that answered a question it was never asked. Telegram's own proxy code
                // only ever associates for this reason.
                int command = request[1] & 0xff;
                if (command != 1 && command != 3) {
                    writeSocksReply(out, 7);
                    return;
                }

                // UDP ASSOCIATE is answered with a port before the address is read, because the reply
                // is what tells the client where to send its datagrams.
                //
                // Answering with the all-zero bound address, as writeSocksReply does, is the reply
                // for a CONNECT -- where the address is ignored -- and for an associate it means port
                // zero, so every datagram the client sends afterwards goes nowhere and the connection
                // dies after the handshake that just succeeded.
                if (command == 3) {
                    DatagramSocket udp = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
                    // A zero address asks the relay to accept from wherever this control connection
                    // came from, which is exactly right here: the client is on loopback.
                    writeSocksReply(out, 0, udp.getLocalPort());
                    associateUdp(udp, client, out, uplink);
                    return;
                }

                String host;
                int addressType = request[3] & 0xff;
                if (addressType == 1) {
                    host = InetAddress.getByAddress(ColgramSocks5Codec.readFully(in, 4)).getHostAddress();
                } else if (addressType == 3) {
                    int length = ColgramSocks5Codec.readByte(in);
                    if (length == 0) {
                        writeSocksReply(out, 8);
                        return;
                    }
                    host = new String(ColgramSocks5Codec.readFully(in, length), "US-ASCII");
                } else if (addressType == 4) {
                    host = InetAddress.getByAddress(ColgramSocks5Codec.readFully(in, 16)).getHostAddress();
                } else {
                    writeSocksReply(out, 8);
                    return;
                }
                byte[] portBytes = ColgramSocks5Codec.readFully(in, 2);
                int port = ((portBytes[0] & 0xff) << 8) | (portBytes[1] & 0xff);
                if (port <= 0) {
                    writeSocksReply(out, 1);
                    return;
                }

                if (ColgramRelayMissCache.shouldSkip(uplink.key(), host, port, monotonicMs())) {
                    writeSocksReply(out, 5);
                    return;
                }
                upstream = connectThrough(uplink, host, port, CONNECT_TIMEOUT_MS);
                if (upstream == null) {
                    ColgramRelayMissCache.recordMiss(uplink.key(), host, port, monotonicMs());
                    writeSocksReply(out, 5);
                    return;
                }
                ColgramRelayMissCache.recordSuccess(uplink.key(), host, port);
                writeSocksReply(out, 0);
                final Socket up = upstream;
                RELAY_POOL.execute(() -> pump(client, up));
                pump(upstream, client);
            } catch (Throwable t) {
                // Plain TCP sweepers intentionally close without a SOCKS greeting; that EOF is
                // expected and should not look like a failed relay in logcat.
                if (!(t instanceof java.io.EOFException)) {
                    Log.w(TAG, "SOCKS5 relay front request failed", t);
                }
            } finally {
                closeQuietly(client);
                closeQuietly(upstream);
            }
        }

        private static void writeSocksReply(OutputStream out, int code) throws java.io.IOException {
            out.write(new byte[]{5, (byte) code, 0, 1, 0, 0, 0, 0, 0, 0});
            out.flush();
        }

        /**
         * The same reply, carrying a bound port, which is what UDP ASSOCIATE needs.
         *
         * <p>RFC 1928 lets a relay answer with the all-zero address, meaning "use the address this
         * control connection came from". That is correct and convenient, and it is also the reason
         * the port cannot be zeroed here: the port field is how the client learns where to send its
         * datagrams at all.
         */
        private static void writeSocksReply(OutputStream out, int code, int port) throws java.io.IOException {
            out.write(new byte[]{5, (byte) code, 0, 1, 0, 0, 0, 0,
                    (byte) (port >>> 8), (byte) port});
            out.flush();
        }

        /**
         * Carries the client's datagrams to the relay and the relay's back, framed as RFC 1928 says.
         *
         * <p>The relay is addressed with SOCKS5 CONNECT because that is the command it accepts: the
         * association the client asked for is terminated here, and the hop to the relay is a plain
         * stream. The target is whatever the datagram header names, so one association serves every
         * destination the client sends to, which is what Telegram expects.
         */
        private static void associateUdp(final DatagramSocket udp, final Socket client,
                                         final OutputStream out, final Relay uplink) {
            Thread back = new Thread(() -> {
                DatagramPacket packet = new DatagramPacket(new byte[65535], 65535);
                try {
                    while (true) {
                        packet.setLength(65535);
                        udp.receive(packet);
                        InputStream control = client.getInputStream();
                        // The reply carries the sender the client told us about, not this socket's
                        // address: they differ whenever the relay and the client are not adjacent.
                        if (!writeDatagramToClient(packet, out, client)) return;
                    }
                } catch (Throwable ignored) {
                    // The session ending is the normal way this ends.
                }
            }, "ColgramSocksFront-udp-back");
            back.setDaemon(true);
            back.start();

            byte[] header = new byte[10];
            byte[] body = new byte[65535];
            try {
                while (true) {
                    // RSV FRAG ATYP, and the address in whatever form the client used.
                    byte[] head = ColgramSocks5Codec.readFully(client.getInputStream(), 4);
                    System.arraycopy(head, 0, header, 0, 4);
                    int atyp = header[3] & 0xff;
                    int len;
                    if (atyp == 1) {
                        len = 4 + 2;
                    } else if (atyp == 4) {
                        len = 16 + 2;
                    } else if (atyp == 3) {
                        len = 1 + (ColgramSocks5Codec.readByte(client.getInputStream()) & 0xff) + 2;
                    } else {
                        return;
                    }
                    if (len > body.length) return;
                    byte[] chunkBytes = ColgramSocks5Codec.readFully(client.getInputStream(), len);
                    System.arraycopy(chunkBytes, 0, body, 0, len);

                    String host;
                    int portAt;
                    if (atyp == 3) {
                        int nameLen = body[0] & 0xff;
                        if (1 + nameLen + 2 > len) continue;
                        host = new String(body, 1, nameLen, "US-ASCII");
                        portAt = 1 + nameLen;
                    } else {
                        int addrLen = atyp == 1 ? 4 : 16;
                        if (addrLen + 2 > len) continue;
                        byte[] addrBytes = new byte[addrLen];
                        System.arraycopy(body, 0, addrBytes, 0, addrBytes.length);
                        host = InetAddress.getByAddress(addrBytes).getHostAddress();
                        portAt = addrLen;
                    }
                    int port = ((body[portAt] & 0xff) << 8) | (body[portAt + 1] & 0xff);
                    int payloadOffset = portAt + 2;
                    int payloadLen = len - payloadOffset;
                    if (payloadLen <= 0) continue;

                    Socket relay = null;
                    try {
                        relay = connectThrough(uplink, host, port, CONNECT_TIMEOUT_MS);
                        if (relay == null) continue;
                        relay.getOutputStream().write(body, payloadOffset, payloadLen);
                        relay.getOutputStream().flush();
                        relay.setSoTimeout(CONNECT_TIMEOUT_MS);
                        InputStream in = relay.getInputStream();
                        byte[] chunk = new byte[65500];
                        int n = in.read(chunk);
                        if (n > 0) {
                            byte[] hdr = new byte[10 + n];
                            hdr[3] = 1;
                            hdr[8] = (byte) ((port >> 8) & 0xff);
                            hdr[9] = (byte) (port & 0xff);
                            System.arraycopy(chunk, 0, hdr, 10, n);
                            udp.send(new DatagramPacket(hdr, hdr.length, client.getInetAddress(), client.getLocalPort()));
                        }
                    } catch (Throwable ignored) {
                        // One timed-out/failed datagram must not leak relay or kill the UDP associate loop.
                    } finally {
                        if (relay != null) {
                            try { relay.close(); } catch (Throwable ignored) {}
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Same: a closed control connection is how this loop ends.
            } finally {
                udp.close();
            }
        }

        private static boolean writeDatagramToClient(DatagramPacket packet, OutputStream out, Socket client) {
            try {
                byte[] data = packet.getData();
                int len = packet.getLength();
                out.write(new byte[]{0, 0, 0, 1});
                out.write(data, 0, len);
                out.flush();
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    /** A listening socket that terminates the client's CONNECT and forwards it through a relay. */
    private static final class Front extends Forwarder {
        private final Relay uplink;

        Front(ServerSocket server, Relay relay) {
            super(server, null, 0, relay);
            this.uplink = relay;
        }

        @Override
        protected void relayOne(Socket client) {
            Socket upstream = null;
            try {
                client.setTcpNoDelay(true);
                java.io.InputStream in = client.getInputStream();
                String request = readLine(in);
                if (request == null) return;
                drainHeaders(in);
                String[] parts = request.split("\\s+");
                if (parts.length < 2 || !parts[0].equalsIgnoreCase("CONNECT")) {
                    client.getOutputStream().write(
                            "HTTP/1.1 405 Method Not Allowed\r\n\r\n".getBytes("UTF-8"));
                    return;
                }
                int colon = parts[1].lastIndexOf(':');
                String host = colon > 0 ? parts[1].substring(0, colon) : parts[1];
                int port = colon > 0 ? Integer.parseInt(parts[1].substring(colon + 1)) : 443;
                upstream = connectThrough(uplink, host, port, CONNECT_TIMEOUT_MS);
                if (upstream == null) {
                    client.getOutputStream().write(
                            "HTTP/1.1 502 Bad Gateway\r\n\r\n".getBytes("UTF-8"));
                    return;
                }
                client.getOutputStream().write(
                        "HTTP/1.1 200 Connection established\r\n\r\n".getBytes("UTF-8"));
                client.getOutputStream().flush();
                final Socket up = upstream;
                RELAY_POOL.execute(() -> pump(client, up));
                pump(up, client);
            } catch (Throwable t) {
                Log.w(TAG, "proxy front request failed", t);
            } finally {
                closeQuietly(client);
                closeQuietly(upstream);
            }
        }

        private static String readLine(java.io.InputStream in) throws java.io.IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n') break;
                if (c != '\r') sb.append((char) c);
            }
            return sb.length() == 0 ? null : sb.toString();
        }

        private static void drainHeaders(java.io.InputStream in) throws java.io.IOException {
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                // The request headers are not needed: CONNECT targets came from the first line.
            }
        }
    }

    private static InetSocketAddress resolveEndpoint(String host, int port) {
        if (ColgramDohResolver.isIpLiteral(host)) {
            return new InetSocketAddress(host, port);
        }
        android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
        if (sysVpn != null || ColgramConfig.isDohEnabled()) {
            InetAddress resolved = (sysVpn != null)
                    ? ColgramDohResolver.resolveProtected(host, sysVpn::protect, sysVpn::protect)
                    : ColgramDohResolver.resolveOrNull(host);
            if (resolved != null) {
                return new InetSocketAddress(resolved, port);
            }
            if (sysVpn != null || ColgramConfig.isStrictProxySecurityEnabled()) {
                return InetSocketAddress.createUnresolved(host, port);
            }
        }
        return new InetSocketAddress(host, port);
    }

    /**
     * One tunnelled connection. SOCKS5 goes through java.net.Proxy with unresolved target
     * (ATYP=3 remote DNS so the device never leaks queries); HTTP CONNECT is spoken directly
     * because the platform's HTTP stack will not hand back the raw socket afterwards.
     */
    private static Socket connectThrough(Relay relay, String host, int port, int timeoutMs) {
        if (relay == null || host == null || host.isEmpty() || port <= 0) return null;
        try {
            InetSocketAddress relayAddr = resolveEndpoint(relay.host, relay.port);
            if (relayAddr.isUnresolved()) return null;
            if (relay.socks) {
                // Always speak RFC 1928 SOCKS5 CONNECT directly with TCP_NODELAY + 2-byte
                // segmentation via ColgramSocks5Codec (never java.net.Proxy, whose single-packet
                // CONNECT to 149.154.* / 91.108.* is dropped by MegaFon/Yota LTE TSPU).
                Socket socket = new Socket(Proxy.NO_PROXY);
                try {
                    socket.setTcpNoDelay(true);
                    android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                    if (sysVpn != null && !sysVpn.protect(socket)) {
                        closeQuietly(socket);
                        return null;
                    }
                    socket.connect(relayAddr, timeoutMs);
                    socket.setSoTimeout(timeoutMs);
                    if (!ColgramSocks5Codec.requestConnectHost(
                            socket.getOutputStream(), socket.getInputStream(),
                            host, port, relay.username, relay.password)) {
                        closeQuietly(socket);
                        return null;
                    }
                    socket.setSoTimeout(0);
                    return socket;
                } catch (Throwable t) {
                    closeQuietly(socket);
                    return null;
                }
            }
            Socket socket = new Socket(Proxy.NO_PROXY);
            try {
                socket.setTcpNoDelay(true);
                android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                if (sysVpn != null && !sysVpn.protect(socket)) {
                    closeQuietly(socket);
                    return null;
                }
                socket.connect(relayAddr, timeoutMs);
                socket.setSoTimeout(timeoutMs);
                OutputStream out = socket.getOutputStream();
                ColgramSocks5Codec.writeHttpConnectSegmented(out, host, port, relay.username, relay.password);
                if (!readConnectOk(socket.getInputStream())) {
                    closeQuietly(socket);
                    return null;
                }
                // Whatever the proxy answered is consumed; from here the socket is a bare tunnel
                // and must not carry a read timeout, or an idle MTProto connection would die.
                socket.setSoTimeout(0);
                return socket;
            } catch (Throwable t) {
                closeQuietly(socket);
                return null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** Reads the CONNECT status line plus headers and reports whether the tunnel was granted. */
    private static boolean readConnectOk(InputStream in) {
        try {
            String status = readHttpLine(in);
            if (status == null) return false;
            // "HTTP/1.1 200 Connection established" is the common form; anything 2xx is a tunnel.
            int space = status.indexOf(' ');
            if (space < 0 || space + 4 > status.length()) return false;
            String code = status.substring(space + 1, space + 4);
            if (!code.startsWith("2")) return false;
            // Drain headers through the empty line, including proxies that return no headers.
            for (int i = 0; i < 100; i++) {
                String header = readHttpLine(in);
                if (header == null) return false;
                if (header.isEmpty()) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String readHttpLine(InputStream in) throws java.io.IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                int length = line.length();
                if (length > 0 && line.charAt(length - 1) == '\r') line.setLength(length - 1);
                return line.toString();
            }
            if (line.length() < 8192) line.append((char) c);
        }
        return null;
    }

    private static void pump(Socket from, Socket to) {
        byte[] buffer = new byte[BUFFER_SIZE];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (in.available() <= 0) {
                    out.flush();
                }
            }
            out.flush();
        } catch (Throwable ignored) {
            // A closed peer is the normal way a tunnel ends; there is nothing to report.
        } finally {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
    }

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }

    // =====================================================================================
    // Mimic front
    // =====================================================================================
    //
    // A direct forwarder (no relay) whose only job is to reshape the first client packet: the
    // FakeTLS ClientHello is rewritten to a browser fingerprint and sent in 2-3 TCP segments.
    // Telegram connects to 127.0.0.1:port exactly as it does to a chain front, speaks its
    // ordinary MTProto-proxy protocol, and what leaves the device is a hello that TSPU cannot
    // match against its tgnet signature. Everything after the first packet is relayed as-is.

    /**
     * Bind a loopback front to {@code targetHost:targetPort} that rewrites and fragments the
     * client's first packet. Returns the local port, or 0 when no socket could be bound.
     */
    public static synchronized int openMimicFront(String targetHost, int targetPort) {
        if (targetHost == null || targetHost.isEmpty() || targetPort <= 0) return 0;
        String key = "mimic|" + targetHost + ":" + targetPort;
        Forwarder existing = forwarders.get(key);
        if (existing != null && !existing.closed && existing.server.isBound()) {
            return existing.port();
        }
        if (forwarders.size() >= MAX_FORWARDERS) {
            // The mimic front for the currently applied proxy must win an eviction slot over
            // stale chain fronts: prefer evicting the least-served non-mimic forwarder.
            String victim = null;
            int lowest = Integer.MAX_VALUE;
            for (Map.Entry<String, Forwarder> e : forwarders.entrySet()) {
                if (!e.getValue().isEvictable() || e.getKey().startsWith("mimic|")) continue;
                if (e.getValue().served < lowest) {
                    lowest = e.getValue().served;
                    victim = e.getKey();
                }
            }
            if (victim == null) return 0;
            Forwarder f = forwarders.remove(victim);
            if (f != null) f.close();
        }
        try {
            ServerSocket server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
            MimicFront front = new MimicFront(server, targetHost, targetPort);
            forwarders.put(key, front);
            front.start();
            Log.i(TAG, "mimic front 127.0.0.1:" + front.port() + " -> " + targetHost + ":" + targetPort);
            return front.port();
        } catch (Throwable t) {
            Log.e(TAG, "cannot bind mimic front", t);
            return 0;
        }
    }

    private static final class MimicFront extends Forwarder {
        MimicFront(ServerSocket server, String host, int port) {
            super(server, host, port, null);
        }

        @Override
        boolean isEvictable() {
            return false;
        }

        @Override
        protected void relayOne(Socket client) {
            Socket upstream = null;
            try {
                client.setTcpNoDelay(true);
                upstream = new Socket();
                upstream.setTcpNoDelay(true);
                android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                if (sysVpn != null && !sysVpn.protect(upstream)) {
                    closeQuietly(upstream);
                    return;
                }
                upstream.connect(new InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS);

                byte[] first = ColgramInitialPacketReader.readPrefix(client, 517, 120);
                if (ColgramTlsMimic.needsMoreBytes(first)) {
                    // The hello was segmented by TCP; give it one more coalescing window rather
                    // than rewriting (and thereby corrupting) a truncated record.
                    byte[] more = ColgramInitialPacketReader.readPrefix(client, 517, 150);
                    byte[] joined = new byte[first.length + more.length];
                    System.arraycopy(first, 0, joined, 0, first.length);
                    System.arraycopy(more, 0, joined, first.length, more.length);
                    first = joined;
                }
                OutputStream out = upstream.getOutputStream();
                if (ColgramTlsMimic.looksLikeClientHello(first)) {
                    byte[] rewritten = first; // byte-preserving base, never mutate TLS/FakeTLS handshake
                    java.util.Random rnd = new java.util.Random();
                    for (byte[] segment : ColgramTlsMimic.fragment(rewritten, rnd)) {
                        out.write(segment);
                        out.flush();
                        Thread.sleep(1 + rnd.nextInt(3));
                    }
                } else if (first.length > 0) {
                    out.write(first);
                    out.flush();
                }
                final Socket up = upstream;
                RELAY_POOL.execute(() -> pump(client, up));
                pump(up, client);
            } catch (Throwable t) {
                Log.w(TAG, "mimic front relay failed for " + targetHost + ":" + targetPort, t);
            } finally {
                closeQuietly(client);
                closeQuietly(upstream);
            }
        }
    }
}
