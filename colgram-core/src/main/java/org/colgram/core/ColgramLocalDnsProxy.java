package org.colgram.core;

import android.net.VpnService;
import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local loopback UDP DNS forwarder for whole-device DPI bypass TUN.
 *
 * Replaces sing-box's single-provider `final: "sys-dns-adguard"` (which suffers total DNS blackout
 * on any mobile carrier that blocks/throttles 94.140.14.14) with a resilient multi-provider
 * protected DoH racer (AdGuard, Google, Quad9, Cloudflare, Mullvad, ControlD, DNS.SB over native
 * ByeDPI desynced sockets + protected UDP/53 last-resort fallback) backed by a fast TTL cache,
 * stale-while-revalidate, singleflight query coalescing, and fast domestic UDP/53 bypass.
 */
final class ColgramLocalDnsProxy implements Closeable {

    private static final String TAG = "ColgramLocalDns";
    private static final int MAX_PACKET = 4096;
    private static final int MAX_CACHE = 4096;
    private static final long CACHE_TTL_MS = 300_000L;
    private static final long GOOGLEVIDEO_CACHE_TTL_MS = 120_000L;
    private static final long STALE_GRACE_MS = 300_000L;
    private static final long GOOGLEVIDEO_STALE_GRACE_MS = 30_000L;
    private static final long COALESCE_WAIT_MS = 4_500L;
    private static final long UPSTREAM_WAIT_TIMEOUT_MS = 4_500L;
    private static final String[] PREWARM_DOMAINS = {
            "telegram.org",
            "api.telegram.org",
            "t.me",
            "kws2.web.telegram.org",
            "kws4.web.telegram.org"
    };

    static String[] prewarmDomainsForTest() {
        return PREWARM_DOMAINS.clone();
    }

    /** NetPulse v6.7 8-POP lowest-RTT DNS ranking constants (CG64: Wi-Fi probe capped at 3 IPs, disabled on cellular). */
    static final int MAX_POP_CANDIDATES = 8;
    static final int WIFI_MAX_POP_PROBES = 3;
    private static final int POP_TCP_PROBE_TIMEOUT_MS = 300;
    private static final long POP_RTT_POSITIVE_TTL_MS = 300_000L;
    private static final long POP_RTT_NEGATIVE_TTL_MS = 5L * 60_000L;
    private static final int MAX_RTT_CACHE_ENTRIES = 2048;

    private static final class RttCacheEntry {
        final int rttMs;
        final long expiresAtMs;

        RttCacheEntry(int rttMs, long expiresAtMs) {
            this.rttMs = rttMs;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final ConcurrentHashMap<Integer, RttCacheEntry> tcpReachableRttV4 =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, RttCacheEntry> tcpSubnetRttV4 =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Integer> popPenaltyCounts =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> popProbeInFlight =
            new ConcurrentHashMap<>();

    interface WireForwarder {
        byte[] forward(byte[] wireQuery);
    }

    private static final class CacheEntry {
        volatile byte[] reply;
        final long expiresAt;
        final long staleUntil;

        CacheEntry(byte[] reply, long expiresAt, long staleUntil) {
            this.reply = reply;
            this.expiresAt = expiresAt;
            this.staleUntil = staleUntil;
        }
    }

    private final DatagramSocket socket;
    private volatile boolean ipv4Only;
    private final WireForwarder customForwarder;
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<byte[]>> inflightByKey =
            new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong networkEpoch =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private final Semaphore inflight = new Semaphore(64);
    private final Semaphore popProbeHosts = new Semaphore(4);
    private final ExecutorService workers;
    private final ExecutorService popProbePool;
    private final Thread acceptThread;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile VpnService vpn;
    private final byte[] fastReplyScratch = new byte[MAX_PACKET];
    private final DatagramPacket fastReplyPacket = new DatagramPacket(fastReplyScratch, fastReplyScratch.length);

    ColgramLocalDnsProxy(boolean ipv4Only) throws IOException {
        this(ipv4Only, null, null);
    }

    ColgramLocalDnsProxy(boolean ipv4Only, WireForwarder customForwarder) throws IOException {
        this(ipv4Only, customForwarder, null);
    }

    ColgramLocalDnsProxy(boolean ipv4Only, WireForwarder customForwarder, ExecutorService customWorkers)
            throws IOException {
        this.ipv4Only = ipv4Only;
        this.customForwarder = customForwarder;
        this.workers = customWorkers != null ? customWorkers : new java.util.concurrent.ThreadPoolExecutor(
                0, 128, 30L, TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        ColgramDpiBypass.setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_DEFAULT);
                        r.run();
                    }, "colgram-local-dns");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) -> safeLogW("local dns worker err: " + ex));
                    return t;
                });
        this.popProbePool = new java.util.concurrent.ThreadPoolExecutor(
                0, 16, 20L, TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        ColgramDpiBypass.setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        r.run();
                    }, "colgram-dns-pop-rtt");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((th, ex) -> {});
                    return t;
                },
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        this.socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        this.acceptThread = new Thread(this::serveLoop, "colgram-local-dns-loop");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    private static void safeLogW(String msg) {
        try {
            Log.w(TAG, msg);
        } catch (Throwable ignored) {}
    }

    int maxWorkerPoolThreadsForTest() {
        return workers instanceof java.util.concurrent.ThreadPoolExecutor
                ? ((java.util.concurrent.ThreadPoolExecutor) workers).getMaximumPoolSize()
                : -1;
    }

    static long coalesceWaitMsForTest() {
        return COALESCE_WAIT_MS;
    }

    int port() {
        return socket.getLocalPort();
    }

    void setIpv4Only(boolean ipv4Only) {
        this.ipv4Only = ipv4Only;
    }

    boolean isEffectiveIpv4Only() {
        if (customForwarder != null) return ipv4Only;
        return ipv4Only || !ColgramDohResolver.hasGlobalRoutableIpv6();
    }

    void attach(VpnService service) {
        this.vpn = service;
        if (customForwarder == null && service != null && !closed.get()) {
            try {
                workers.execute(this::prewarmHotDomains);
            } catch (java.util.concurrent.RejectedExecutionException ignored) {}
        }
    }

    private void prewarmHotDomains() {
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (ctx != null && (ColgramPowerGuard.shouldThrottle(ctx)
                || !ColgramPowerGuard.isScreenInteractive(ctx)
                || ColgramOptimizer.shouldThrottleBackgroundWork(ctx))) {
            return;
        }
        for (String host : PREWARM_DOMAINS) {
            if (closed.get() || vpn == null) return;
            String key = host + "|1";
            CacheEntry existing = cache.get(key);
            long now = System.currentTimeMillis();
            if (existing != null && now < existing.expiresAt) continue;
            byte[] q = buildSimpleAQuery(host);
            if (q != null) {
                resolveCoalesced(key, new Question(host, 1), q);
            }
        }
    }

    private static byte[] buildSimpleAQuery(String hostname) {
        if (hostname == null || hostname.isEmpty()) return null;
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream(64);
        int id = (int) (System.nanoTime() & 0xFFFF);
        body.write(id >> 8);
        body.write(id & 0xFF);
        body.write(0x01);
        body.write(0x00);
        body.write(0x00);
        body.write(0x01);
        body.write(0x00);
        body.write(0x00);
        body.write(0x00);
        body.write(0x00);
        body.write(0x00);
        body.write(0x00);
        for (String label : hostname.split("\\.")) {
            byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0 || bytes.length > 63) return null;
            body.write(bytes.length);
            body.write(bytes, 0, bytes.length);
        }
        body.write(0x00);
        body.write(0x00);
        body.write(0x01);
        body.write(0x00);
        body.write(0x01);
        return body.toByteArray();
    }

    private void serveLoop() {
        byte[] buf = new byte[MAX_PACKET];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (!closed.get() && !socket.isClosed()) {
            try {
                pkt.setLength(buf.length);
                socket.receive(pkt);
                final int len = pkt.getLength();
                if (len < 12) continue;
                final InetAddress clientAddr = pkt.getAddress();
                final int clientPort = pkt.getPort();
                final Question q = parseQuestion(buf, len);
                if (tryReplyFastInPlace(buf, len, q, clientAddr, clientPort)) {
                    continue;
                }
                final byte[] query = Arrays.copyOf(buf, len);
                final String inflightKey = (q != null) ? (q.name + "|" + q.qtype) : null;
                final CompletableFuture<byte[]> existingLeader =
                        inflightKey != null ? inflightByKey.get(inflightKey) : null;
                if (existingLeader != null) {
                    // Coalesced followers wait on the leader's future without consuming inflight permits.
                    try {
                        workers.execute(() -> {
                            try {
                                awaitFollowerReply(existingLeader, query, clientAddr, clientPort);
                            } catch (Throwable err) {
                                sendReply(buildServFailReply(query), clientAddr, clientPort);
                            }
                        });
                    } catch (Throwable rejected) {
                        sendReply(buildServFailReply(query), clientAddr, clientPort);
                    }
                    continue;
                }
                if (!inflight.tryAcquire()) {
                    CompletableFuture<byte[]> raceLeader =
                            inflightKey != null ? inflightByKey.get(inflightKey) : null;
                    if (raceLeader != null) {
                        try {
                            workers.execute(() -> {
                                try {
                                    awaitFollowerReply(raceLeader, query, clientAddr, clientPort);
                                } catch (Throwable err) {
                                    sendReply(buildServFailReply(query), clientAddr, clientPort);
                                }
                            });
                        } catch (Throwable rejected) {
                            sendReply(buildServFailReply(query), clientAddr, clientPort);
                        }
                        continue;
                    }
                    sendReply(buildServFailReply(query), clientAddr, clientPort);
                    continue;
                }
                final AtomicBoolean permitReleased = new AtomicBoolean(false);
                final Runnable releaseOnce = () -> {
                    if (permitReleased.compareAndSet(false, true)) {
                        inflight.release();
                    }
                };
                try {
                    workers.execute(() -> {
                        try {
                            handleUncachedQuery(q, query, clientAddr, clientPort, releaseOnce);
                        } catch (Throwable err) {
                            sendReply(buildServFailReply(query), clientAddr, clientPort);
                        } finally {
                            releaseOnce.run();
                        }
                    });
                } catch (Throwable rejected) {
                    releaseOnce.run();
                    sendReply(buildServFailReply(query), clientAddr, clientPort);
                }
            } catch (IOException ignored) {
                if (closed.get() || socket.isClosed()) break;
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean tryReplyFastInPlace(byte[] buf, int len, Question q, InetAddress clientAddr, int clientPort) {
        if (q != null && (q.qtype == 65 || q.qtype == 64 || (isEffectiveIpv4Only() && q.qtype == 28))) {
            sendReply(buildEmptyNoErrorReply(Arrays.copyOf(buf, len)), clientAddr, clientPort);
            return true;
        }
        String key = q != null ? (q.name + "|" + q.qtype) : null;
        if (key != null) {
            CacheEntry hit = cache.get(key);
            if (hit != null) {
                byte[] cached = hit.reply;
                if (cached != null && cached.length >= 12) {
                    if (q.qtype == 1 && (cached[3] & 0x0F) == 0) {
                        byte[] ranked = reorderDnsWireARecordsByRtt(cached);
                        if (ranked != cached) {
                            hit.reply = ranked;
                            cached = ranked;
                        }
                    }
                    long now = System.currentTimeMillis();
                    if (now < hit.expiresAt) {
                        sendCachedReplyZeroAlloc(cached, buf[0], buf[1], clientAddr, clientPort);
                        return true;
                    }
                    if (now < hit.staleUntil) {
                        sendCachedReplyZeroAlloc(cached, buf[0], buf[1], clientAddr, clientPort);
                        triggerBackgroundRefresh(key, q, Arrays.copyOf(buf, len));
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean tryReplyFast(byte[] query, Question q, InetAddress clientAddr, int clientPort) {
        return tryReplyFastInPlace(query, query != null ? query.length : 0, q, clientAddr, clientPort);
    }

    private void sendCachedReplyZeroAlloc(byte[] cachedReply, byte id0, byte id1,
                                          InetAddress addr, int port) {
        if (cachedReply == null || closed.get() || socket.isClosed()) return;
        int len = cachedReply.length;
        if (len > fastReplyScratch.length) {
            byte[] patched = cachedReply.clone();
            patched[0] = id0;
            patched[1] = id1;
            sendReply(patched, addr, port);
            return;
        }
        synchronized (fastReplyScratch) {
            System.arraycopy(cachedReply, 0, fastReplyScratch, 0, len);
            fastReplyScratch[0] = id0;
            fastReplyScratch[1] = id1;
            fastReplyPacket.setData(fastReplyScratch, 0, len);
            fastReplyPacket.setAddress(addr);
            fastReplyPacket.setPort(port);
            try {
                socket.send(fastReplyPacket);
            } catch (IOException ignored) {}
        }
    }

    private void awaitFollowerReply(CompletableFuture<byte[]> leader, byte[] query,
                                    InetAddress clientAddr, int clientPort) {
        byte[] reply = null;
        try {
            reply = leader.get(COALESCE_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }
        if (reply == null || reply.length < 12) {
            sendReply(buildServFailReply(query), clientAddr, clientPort);
            return;
        }
        byte[] out = reply.clone();
        out[0] = query[0];
        out[1] = query[1];
        sendReply(out, clientAddr, clientPort);
    }

    private void handleUncachedQuery(Question q, byte[] query, InetAddress clientAddr, int clientPort,
                                     Runnable releaseLeaderPermit) {
        if (tryReplyFast(query, q, clientAddr, clientPort)) {
            return;
        }
        String key = q != null ? (q.name + "|" + q.qtype) : null;
        byte[] reply = resolveCoalesced(key, q, query, releaseLeaderPermit);
        if (reply == null || reply.length < 12) {
            sendReply(buildServFailReply(query), clientAddr, clientPort);
            return;
        }
        byte[] out = reply.clone();
        out[0] = query[0];
        out[1] = query[1];
        sendReply(out, clientAddr, clientPort);
    }

    static boolean shouldSkipBackgroundSwrRefresh(boolean powerThrottled) {
        return powerThrottled;
    }

    private void triggerBackgroundRefresh(final String key, final Question q, final byte[] queryCopy) {
        if (key == null || closed.get() || inflightByKey.containsKey(key)) return;
        if (customForwarder == null) {
            android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
            if (ctx != null && shouldSkipBackgroundSwrRefresh(
                    ColgramPowerGuard.shouldThrottle(ctx)
                    || ColgramOptimizer.shouldThrottleBackgroundWork(ctx))) {
                return;
            }
        }
        try {
            workers.execute(() -> {
                ColgramDpiBypass.setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                try {
                    if (!closed.get()) {
                        resolveCoalesced(key, q, queryCopy);
                    }
                } catch (Throwable ignored) {
                } finally {
                    ColgramDpiBypass.setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_DEFAULT);
                }
            });
        } catch (Throwable ignored) {}
    }

    private byte[] resolveCoalesced(String key, Question q, byte[] query) {
        return resolveCoalesced(key, q, query, null);
    }

    private byte[] resolveCoalesced(String key, Question q, byte[] query, Runnable releaseLeaderPermit) {
        if (key == null) {
            return lookupUpstream(q, query);
        }
        final long startEpoch = networkEpoch.get();
        CompletableFuture<byte[]> created = new CompletableFuture<>();
        CompletableFuture<byte[]> existing = inflightByKey.putIfAbsent(key, created);
        if (existing != null) {
            // Lost the singleflight leader race: release the semaphore permit immediately before waiting.
            if (releaseLeaderPermit != null) releaseLeaderPermit.run();
            try {
                return existing.get(COALESCE_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            byte[] result = lookupUpstream(q, query);
            if (result != null && result.length >= 12 && (result[3] & 0x0F) == 0) {
                if (q != null && q.qtype == 1) {
                    result = reorderDnsWireARecordsByRtt(result);
                }
                if (startEpoch == networkEpoch.get()) {
                    cacheReply(key, q, result);
                    if (q != null && q.qtype == 1 && customForwarder == null) {
                        triggerAsyncPopRttProbeAndMerge(key, q.name, result, startEpoch);
                    }
                }
            }
            created.complete(result);
            return result;
        } catch (Throwable t) {
            created.complete(null);
            return null;
        } finally {
            inflightByKey.remove(key, created);
        }
    }

    static boolean isCaptiveOrLocalDomain(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return false;
        if (h.indexOf('.') < 0) return true;
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")
                || h.endsWith(".internal") || h.endsWith(".localhost")) {
            return true;
        }
        return h.equals("connectivitycheck.gstatic.com")
                || h.equals("connectivitycheck.android.com")
                || h.equals("clients3.google.com")
                || h.equals("captive.apple.com")
                || h.equals("www.msftconnecttest.com")
                || h.equals("www.msftncsi.com")
                || h.equals("detectportal.firefox.com")
                || h.equals("nmcheck.gnome.org")
                || h.startsWith("captiveportal.");
    }

    private static java.util.List<InetAddress> findCaptivePortalDnsServers(android.content.Context ctx) {
        if (ctx == null) return java.util.Collections.emptyList();
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return java.util.Collections.emptyList();
            android.net.Network[] all = cm.getAllNetworks();
            if (all == null) return java.util.Collections.emptyList();
            for (android.net.Network net : all) {
                if (net == null) continue;
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                    continue;
                }
                android.net.LinkProperties lp = cm.getLinkProperties(net);
                if (lp == null || lp.getDnsServers() == null || lp.getDnsServers().isEmpty()) {
                    continue;
                }
                java.util.List<InetAddress> out = new java.util.ArrayList<>(lp.getDnsServers().size());
                for (InetAddress dns : lp.getDnsServers()) {
                    if (dns == null || dns.isLoopbackAddress() || dns.isAnyLocalAddress()) continue;
                    String ip = dns.getHostAddress();
                    if (ip == null || ip.startsWith("198.18.0.") || ip.startsWith("172.19.0.")
                            || ip.startsWith("fdfe:dcba:9876:")) {
                        continue;
                    }
                    out.add(dns);
                }
                if (!out.isEmpty()) return out;
            }
        } catch (Throwable ignored) {}
        return java.util.Collections.emptyList();
    }

    private byte[] queryPhysicalLinkDnsServers(byte[] wireQuery, VpnService owner,
                                               java.util.List<InetAddress> dnsServers) {
        if (wireQuery == null || wireQuery.length < 12 || dnsServers == null || dnsServers.isEmpty()) {
            return null;
        }
        for (InetAddress target : dnsServers) {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket();
                if (owner != null && !owner.protect(sock)) {
                    continue;
                }
                sock.setSoTimeout(1_500);
                sock.send(new DatagramPacket(wireQuery, wireQuery.length, target, 53));
                byte[] buf = new byte[MAX_PACKET];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                sock.receive(resp);
                int len = resp.getLength();
                if (len >= 12) {
                    return Arrays.copyOf(buf, len);
                }
            } catch (Throwable ignored) {
            } finally {
                if (sock != null) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private byte[] lookupUpstream(Question q, byte[] query) {
        if (customForwarder != null) {
            return customForwarder.forward(query);
        }
        VpnService owner = vpn;
        if (owner == null || closed.get()) return null;
        if (q != null && isCaptiveOrLocalDomain(q.name)
                && !ColgramNetworkPolicy.isFailClosedPrivacyActive()) {
            java.util.List<InetAddress> captiveDns =
                    findCaptivePortalDnsServers(ColgramDpiBypass.resolveAppContext());
            if (!captiveDns.isEmpty()) {
                byte[] captiveReply = queryPhysicalLinkDnsServers(query, owner, captiveDns);
                if (captiveReply != null && captiveReply.length >= 12) {
                    return captiveReply;
                }
            }
        }
        if (q != null && ColgramDpiBypass.isDomesticDirectHost(q.name)
                && !ColgramNetworkPolicy.mustForbidSystemDns()) {
            byte[] fastUdp = ColgramDohResolver.queryFastDomesticUdp(query, owner::protect);
            if (fastUdp != null && fastUdp.length >= 12) {
                return fastUdp;
            }
        }
        return ColgramDohResolver.queryRawWireProtected(
                query, owner::protect, owner::protect, owner::protect, UPSTREAM_WAIT_TIMEOUT_MS);
    }

    private void cacheReply(String key, Question q, byte[] reply) {
        long putNow = System.currentTimeMillis();
        if (cache.size() >= MAX_CACHE) {
            cache.entrySet().removeIf(entry -> putNow >= entry.getValue().staleUntil);
            if (cache.size() >= MAX_CACHE) {
                cache.clear();
            }
        }
        boolean gv = q != null && isGoogleVideoHost(q.name);
        long ttlMs = gv ? GOOGLEVIDEO_CACHE_TTL_MS : CACHE_TTL_MS;
        long staleMs = gv ? GOOGLEVIDEO_STALE_GRACE_MS : STALE_GRACE_MS;
        cache.put(key, new CacheEntry(reply.clone(), putNow + ttlMs, putNow + ttlMs + staleMs));
        if (q != null && q.name != null && !q.name.isEmpty()) {
            recordIpHintsFromReply(q.name, reply);
        }
    }

    /** CG68: Seed ColgramDpiBypass IP->SNI hints immediately upon caching A/AAAA DNS answers. */
    private static void recordIpHintsFromReply(String host, byte[] reply) {
        if (reply == null || reply.length < 12) return;
        try {
            int anCount = ((reply[6] & 0xFF) << 8) | (reply[7] & 0xFF);
            if (anCount <= 0) return;
            int qdCount = ((reply[4] & 0xFF) << 8) | (reply[5] & 0xFF);
            int off = 12;
            for (int i = 0; i < qdCount && off < reply.length; i++) {
                off = skipDnsName(reply, off);
                if (off < 0 || off + 4 > reply.length) return;
                off += 4;
            }
            for (int i = 0; i < anCount && off < reply.length; i++) {
                off = skipDnsName(reply, off);
                if (off < 0 || off + 10 > reply.length) return;
                int type = ((reply[off] & 0xFF) << 8) | (reply[off + 1] & 0xFF);
                int rdLen = ((reply[off + 8] & 0xFF) << 8) | (reply[off + 9] & 0xFF);
                off += 10;
                if (off + rdLen > reply.length) return;
                if (type == 1 && rdLen == 4) {
                    String ip = (reply[off] & 0xFF) + "." + (reply[off + 1] & 0xFF) + "."
                            + (reply[off + 2] & 0xFF) + "." + (reply[off + 3] & 0xFF);
                    ColgramDpiBypass.recordIpToSniHint(ip, host);
                } else if (type == 28 && rdLen == 16) {
                    byte[] raw = new byte[16];
                    System.arraycopy(reply, off, raw, 0, 16);
                    ColgramDpiBypass.recordIpToSniHint(java.net.InetAddress.getByAddress(raw).getHostAddress(), host);
                }
                off += rdLen;
            }
        } catch (Throwable ignored) {}
    }

    private static int skipDnsName(byte[] buf, int off) {
        int pos = off;
        int guard = 0;
        while (pos < buf.length && guard++ < 64) {
            int len = buf[pos] & 0xFF;
            if (len == 0) return pos + 1;
            if ((len & 0xC0) == 0xC0) return pos + 2;
            pos += 1 + len;
        }
        return -1;
    }

    /** Matches GoogleVideo / YouTube CDN hosts (e.g. redirector.googlevideo.com) for shorter TTL. */
    private static boolean isGoogleVideoHost(String name) {
        return name != null && (name.equals("googlevideo.com") || name.endsWith(".googlevideo.com"));
    }

    // =========================================================================
    // NetPulse v6.7 8-POP Lowest-RTT DNS Ranking (ECS + CF merge & wire reorder)
    // =========================================================================

    static void recordPopHealthFeedback(int ipv4BigEndian, int rttMs, boolean failed) {
        long now = System.currentTimeMillis();
        if (tcpReachableRttV4.size() >= MAX_RTT_CACHE_ENTRIES) {
            evictHalfRttEntries(tcpReachableRttV4, now);
        }
        if (failed || rttMs <= 0) {
            if (popPenaltyCounts.size() >= MAX_RTT_CACHE_ENTRIES && !popPenaltyCounts.containsKey(ipv4BigEndian)) {
                int drop = popPenaltyCounts.size() / 2;
                for (Integer k : popPenaltyCounts.keySet()) {
                    if (drop-- <= 0) break;
                    popPenaltyCounts.remove(k);
                }
            }
            int pen = popPenaltyCounts.merge(ipv4BigEndian, 1, Integer::sum);
            tcpReachableRttV4.put(ipv4BigEndian, new RttCacheEntry(-pen, now + POP_RTT_NEGATIVE_TTL_MS));
            return;
        }
        popPenaltyCounts.remove(ipv4BigEndian);
        int clamped = Math.max(1, Math.min(10_000, rttMs));
        RttCacheEntry existing = tcpReachableRttV4.get(ipv4BigEndian);
        int ema = (existing != null && existing.rttMs > 0 && now < existing.expiresAtMs)
                ? ((existing.rttMs * 3 + clamped) / 4) : clamped;
        tcpReachableRttV4.put(ipv4BigEndian, new RttCacheEntry(Math.max(1, ema), now + POP_RTT_POSITIVE_TTL_MS));

        int subnet24 = ipv4BigEndian & 0xFFFFFF00;
        if (tcpSubnetRttV4.size() >= MAX_RTT_CACHE_ENTRIES) {
            evictHalfRttEntries(tcpSubnetRttV4, now);
        }
        RttCacheEntry subEx = tcpSubnetRttV4.get(subnet24);
        int subEma = (subEx != null && subEx.rttMs > 0 && now < subEx.expiresAtMs)
                ? ((subEx.rttMs * 3 + clamped) / 4) : clamped;
        tcpSubnetRttV4.put(subnet24, new RttCacheEntry(Math.max(1, subEma), now + POP_RTT_POSITIVE_TTL_MS));
    }

    static void recordPopStallFeedback(String ipv4Literal) {
        int ip = parseIpv4ToBigEndianInt(ipv4Literal);
        if (ip != 0) {
            recordPopHealthFeedback(ip, 0, true);
        }
    }

    static void recordPopRttForTest(String ipv4Literal, int rttMs) {
        int ip = parseIpv4ToBigEndianInt(ipv4Literal);
        if (ip != 0) {
            recordPopHealthFeedback(ip, rttMs, rttMs <= 0);
        }
    }

    static void clearPopRttCacheForTest() {
        tcpReachableRttV4.clear();
        tcpSubnetRttV4.clear();
        popPenaltyCounts.clear();
        popProbeInFlight.clear();
    }

    static int getCachedReachabilityRankV4(int ipv4BigEndian) {
        long now = System.currentTimeMillis();
        RttCacheEntry entry = tcpReachableRttV4.get(ipv4BigEndian);
        if (entry != null) {
            if (now < entry.expiresAtMs) {
                if (entry.rttMs > 0) return entry.rttMs;
                int pen = Math.max(1, -entry.rttMs);
                return 100_000 + (pen - 1) * 10_000;
            }
            tcpReachableRttV4.remove(ipv4BigEndian, entry);
            if (entry.rttMs <= 0) {
                popPenaltyCounts.remove(ipv4BigEndian);
                return 5000;
            }
        }
        if (popPenaltyCounts.containsKey(ipv4BigEndian)) {
            return 5000;
        }
        int subnet24 = ipv4BigEndian & 0xFFFFFF00;
        RttCacheEntry sub = tcpSubnetRttV4.get(subnet24);
        if (sub != null && now < sub.expiresAtMs && sub.rttMs > 0) {
            return sub.rttMs + 10;
        }
        return 5000;
    }

    private static void evictHalfRttEntries(ConcurrentHashMap<Integer, RttCacheEntry> map, long now) {
        map.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue().expiresAtMs);
        if (map.size() < MAX_RTT_CACHE_ENTRIES) return;
        int targetRemove = map.size() / 2;
        int removed = 0;
        for (Integer k : map.keySet()) {
            if (removed++ >= targetRemove) break;
            map.remove(k);
        }
    }

    static int parseIpv4ToBigEndianInt(String ipv4) {
        if (ipv4 == null || ipv4.isEmpty()) return 0;
        String[] parts = ipv4.trim().split("\\.");
        if (parts.length != 4) return 0;
        int res = 0;
        try {
            for (int i = 0; i < 4; i++) {
                int octet = Integer.parseInt(parts[i]);
                if (octet < 0 || octet > 255) return 0;
                res = (res << 8) | octet;
            }
            return res;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static String formatBigEndianIpv4(int ip) {
        return ((ip >>> 24) & 0xFF) + "." + ((ip >>> 16) & 0xFF) + "."
                + ((ip >>> 8) & 0xFF) + "." + (ip & 0xFF);
    }

    private static int skipDnsNameForRanker(byte[] msg, int offset) {
        int p = offset;
        int hops = 0;
        while (p < msg.length && hops++ < 128) {
            int l = msg[p] & 0xFF;
            if (l == 0) return p + 1;
            if ((l & 0xC0) == 0xC0) return (p + 2 <= msg.length) ? (p + 2) : -1;
            p += 1 + l;
        }
        return -1;
    }

    static int[] extractWireARecordIps(byte[] wireResp) {
        if (wireResp == null || wireResp.length < 28) return new int[0];
        if ((wireResp[3] & 0x0F) != 0) return new int[0];
        int qdCount = ((wireResp[4] & 0xFF) << 8) | (wireResp[5] & 0xFF);
        int anCount = ((wireResp[6] & 0xFF) << 8) | (wireResp[7] & 0xFF);
        if (anCount <= 0 || anCount > 64) return new int[0];
        int p = 12;
        for (int i = 0; i < qdCount; i++) {
            p = skipDnsNameForRanker(wireResp, p);
            if (p < 0 || p + 4 > wireResp.length) return new int[0];
            p += 4;
        }
        int[] tmp = new int[Math.min(anCount, 16)];
        int count = 0;
        for (int i = 0; i < anCount && count < tmp.length; i++) {
            p = skipDnsNameForRanker(wireResp, p);
            if (p < 0 || p + 10 > wireResp.length) break;
            int rtype = ((wireResp[p] & 0xFF) << 8) | (wireResp[p + 1] & 0xFF);
            int rclass = ((wireResp[p + 2] & 0xFF) << 8) | (wireResp[p + 3] & 0xFF);
            int rdlen = ((wireResp[p + 8] & 0xFF) << 8) | (wireResp[p + 9] & 0xFF);
            p += 10;
            if (p + rdlen > wireResp.length) break;
            if (rtype == 1 && rclass == 1 && rdlen == 4) {
                tmp[count++] = ((wireResp[p] & 0xFF) << 24)
                        | ((wireResp[p + 1] & 0xFF) << 16)
                        | ((wireResp[p + 2] & 0xFF) << 8)
                        | (wireResp[p + 3] & 0xFF);
            }
            p += rdlen;
        }
        return count == tmp.length ? tmp : Arrays.copyOf(tmp, count);
    }

    /**
     * Deduplicates and merges primary (e.g. Google ECS) and secondary (e.g. Cloudflare) candidate
     * IPv4 POPs up to {@code maxCount} (default 8) while preserving priority order.
     */
    static int[] mergeUniqueCandidateIps(int[] primary, int[] secondary, int maxCount) {
        int cap = Math.max(1, Math.min(maxCount, 16));
        int[] merged = new int[cap];
        int n = 0;
        if (primary != null) {
            for (int ip : primary) {
                if (n >= cap) break;
                if (ip != 0 && !containsInt(merged, n, ip)) merged[n++] = ip;
            }
        }
        if (secondary != null) {
            for (int ip : secondary) {
                if (n >= cap) break;
                if (ip != 0 && !containsInt(merged, n, ip)) merged[n++] = ip;
            }
        }
        return n == merged.length ? merged : Arrays.copyOf(merged, n);
    }

    private static boolean containsInt(int[] arr, int len, int val) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == val) return true;
        }
        return false;
    }

    /**
     * Appends extra unique candidate IPv4 A records (e.g. Cloudflare POPs merged into a Google ECS
     * wire reply) cleanly when no Authority/Additional records exist, then ranks by lowest RTT.
     */
    static byte[] buildMergedWireAReply(byte[] primaryWire, int[] mergedIpv4s) {
        if (primaryWire == null || primaryWire.length < 28 || mergedIpv4s == null || mergedIpv4s.length == 0) {
            return primaryWire;
        }
        if ((primaryWire[3] & 0x0F) != 0) return primaryWire;
        int nsCount = ((primaryWire[8] & 0xFF) << 8) | (primaryWire[9] & 0xFF);
        int arCount = ((primaryWire[10] & 0xFF) << 8) | (primaryWire[11] & 0xFF);
        if (nsCount != 0 || arCount != 0) {
            return reorderDnsWireARecordsByRtt(primaryWire);
        }
        int[] existing = extractWireARecordIps(primaryWire);
        int[] toAppend = new int[Math.min(MAX_POP_CANDIDATES, mergedIpv4s.length)];
        int extraCount = 0;
        for (int ip : mergedIpv4s) {
            if (ip == 0 || containsInt(existing, existing.length, ip) || containsInt(toAppend, extraCount, ip)) {
                continue;
            }
            if (existing.length + extraCount >= MAX_POP_CANDIDATES) break;
            if (primaryWire.length + (extraCount + 1) * 16 > 512) break;
            toAppend[extraCount++] = ip;
        }
        if (extraCount == 0) {
            return reorderDnsWireARecordsByRtt(primaryWire);
        }
        int anCount = ((primaryWire[6] & 0xFF) << 8) | (primaryWire[7] & 0xFF);
        int newAnCount = anCount + extraCount;
        byte[] expanded = new byte[primaryWire.length + extraCount * 16];
        System.arraycopy(primaryWire, 0, expanded, 0, primaryWire.length);
        expanded[6] = (byte) ((newAnCount >>> 8) & 0xFF);
        expanded[7] = (byte) (newAnCount & 0xFF);
        int pos = primaryWire.length;
        for (int i = 0; i < extraCount; i++) {
            int ip = toAppend[i];
            expanded[pos++] = (byte) 0xC0;
            expanded[pos++] = 0x0C; // Compression pointer to question QNAME at offset 12
            expanded[pos++] = 0x00; expanded[pos++] = 0x01; // TYPE=A
            expanded[pos++] = 0x00; expanded[pos++] = 0x01; // CLASS=IN
            expanded[pos++] = 0x00; expanded[pos++] = 0x00; expanded[pos++] = 0x00; expanded[pos++] = 0x78; // TTL=120s
            expanded[pos++] = 0x00; expanded[pos++] = 0x04; // RDLENGTH=4
            expanded[pos++] = (byte) ((ip >>> 24) & 0xFF);
            expanded[pos++] = (byte) ((ip >>> 16) & 0xFF);
            expanded[pos++] = (byte) ((ip >>> 8) & 0xFF);
            expanded[pos++] = (byte) (ip & 0xFF);
        }
        return reorderDnsWireARecordsByRtt(expanded);
    }

    /**
     * In-place safe RFC 1035 DNS wire A-record reorder: locates all TYPE=A (1) CLASS=IN (1)
     * RDLENGTH=4 answer RDATA offsets and sorts ONLY their 4-byte IPv4 values by lowest cached
     * TCP SYN RTT / /24 subnet prior / quarantine rank, preserving every compression pointer,
     * TTL, and section byte intact (<5 us hot-path cost; zero allocation when already sorted!).
     */
    static byte[] reorderDnsWireARecordsByRtt(byte[] wireResp) {
        if (wireResp == null || wireResp.length < 28) return wireResp;
        if ((wireResp[3] & 0x0F) != 0) return wireResp;
        int qdCount = ((wireResp[4] & 0xFF) << 8) | (wireResp[5] & 0xFF);
        int anCount = ((wireResp[6] & 0xFF) << 8) | (wireResp[7] & 0xFF);
        if (anCount < 2 || anCount > 64) return wireResp;

        int p = 12;
        for (int i = 0; i < qdCount; i++) {
            p = skipDnsNameForRanker(wireResp, p);
            if (p < 0 || p + 4 > wireResp.length) return wireResp;
            p += 4;
        }

        int cap = Math.min(anCount, 16);
        int[] offsets = new int[cap];
        int[] ips = new int[cap];
        int[] ranks = new int[cap];
        int n = 0;

        for (int i = 0; i < anCount && n < cap; i++) {
            p = skipDnsNameForRanker(wireResp, p);
            if (p < 0 || p + 10 > wireResp.length) break;
            int rtype = ((wireResp[p] & 0xFF) << 8) | (wireResp[p + 1] & 0xFF);
            int rclass = ((wireResp[p + 2] & 0xFF) << 8) | (wireResp[p + 3] & 0xFF);
            int rdlen = ((wireResp[p + 8] & 0xFF) << 8) | (wireResp[p + 9] & 0xFF);
            p += 10;
            if (p + rdlen > wireResp.length) break;
            if (rtype == 1 && rclass == 1 && rdlen == 4) {
                int ipV4 = ((wireResp[p] & 0xFF) << 24)
                        | ((wireResp[p + 1] & 0xFF) << 16)
                        | ((wireResp[p + 2] & 0xFF) << 8)
                        | (wireResp[p + 3] & 0xFF);
                offsets[n] = p;
                ips[n] = ipV4;
                ranks[n] = getCachedReachabilityRankV4(ipV4);
                n++;
            }
            p += rdlen;
        }
        if (n < 2) return wireResp;

        boolean alreadySorted = true;
        for (int i = 1; i < n; i++) {
            if (ranks[i] < ranks[i - 1]) {
                alreadySorted = false;
                break;
            }
        }
        if (alreadySorted) return wireResp;

        // Insertion sort (stable, zero boxed Integer allocations for n <= 16!)
        int[] order = new int[n];
        for (int i = 0; i < n; i++) order[i] = i;
        for (int i = 1; i < n; i++) {
            int keyIdx = order[i];
            int keyRank = ranks[keyIdx];
            int j = i - 1;
            while (j >= 0 && ranks[order[j]] > keyRank) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = keyIdx;
        }

        byte[] reordered = wireResp.clone();
        for (int i = 0; i < n; i++) {
            int sortedIp = ips[order[i]];
            int dstOff = offsets[i];
            reordered[dstOff] = (byte) ((sortedIp >>> 24) & 0xFF);
            reordered[dstOff + 1] = (byte) ((sortedIp >>> 16) & 0xFF);
            reordered[dstOff + 2] = (byte) ((sortedIp >>> 8) & 0xFF);
            reordered[dstOff + 3] = (byte) (sortedIp & 0xFF);
        }
        return reordered;
    }

    static boolean shouldSkipPopRttProbe(boolean cellular, boolean smartOrUltraSaverActive,
                                         boolean strictDataSaverActive, boolean systemWideVpnActive,
                                         boolean throttleBgWork) {
        if (throttleBgWork) return true;
        // CG64 [TOP-5]: Never fire speculative TCP:443 SYN POP probes on cellular/metered networks,
        // even under System-Wide VPN, to avoid cellular radio wake & SYN storms.
        if (cellular) return true;
        return false;
    }

    private static boolean isMeteredOrCellularNetwork(android.content.Context ctx) {
        if (ColgramDpiBypass.isCellularNetwork()) {
            return true;
        }
        if (ctx != null) {
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.isActiveNetworkMetered()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private void triggerAsyncPopRttProbeAndMerge(final String cacheKey, final String host,
                                                 final byte[] initialWire, final long startEpoch) {
        if (host == null || host.isEmpty() || closed.get()) return;
        if (ColgramDpiBypass.isDomesticDirectHost(host)) return;
        android.content.Context ctx = ColgramDpiBypass.resolveAppContext();
        if (shouldSkipPopRttProbe(
                isMeteredOrCellularNetwork(ctx),
                ColgramTrafficSaver.isSmartOrUltraSaverActive(ctx),
                ColgramTrafficSaver.isStrictDataSaverActive(ctx),
                ColgramDpiBypass.activeSystemDpiVpn() != null,
                ctx != null && (ColgramOptimizer.shouldThrottleBackgroundWork(ctx)
                        || ColgramPowerGuard.isWarmOrHotThermal(ctx)
                        || ColgramPowerGuard.isCoolLockActive(ctx)))) {
            return;
        }
        final int[] initialIps = extractWireARecordIps(initialWire);
        if (initialIps.length == 0) return;
        final boolean shouldEnrichSecondary = initialIps.length < 4 && !isGoogleVideoHost(host);
        if (initialIps.length < 2 && !shouldEnrichSecondary) return;
        if (popProbeInFlight.putIfAbsent(host, Boolean.TRUE) != null) return;
        if (!popProbeHosts.tryAcquire()) {
            popProbeInFlight.remove(host);
            return;
        }

        final VpnService owner = vpn;
        try {
            popProbePool.execute(() -> {
                try {
                    if (closed.get() || startEpoch != networkEpoch.get()) return;
                    int[] probeCandidates = initialIps;
                    if (shouldEnrichSecondary && owner != null) {
                        try {
                            InetAddress[] altAddrs = ColgramDohResolver.resolveProtectedAll(
                                    host, owner::protect, owner::protect, false);
                            if (altAddrs != null && altAddrs.length > 0) {
                                int[] altV4 = new int[Math.min(altAddrs.length, MAX_POP_CANDIDATES)];
                                int k = 0;
                                for (InetAddress a : altAddrs) {
                                    if (a != null && a.getAddress() != null && a.getAddress().length == 4 && k < altV4.length) {
                                        byte[] b = a.getAddress();
                                        altV4[k++] = ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16)
                                                | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
                                    }
                                }
                                if (k > 0) {
                                    probeCandidates = mergeUniqueCandidateIps(
                                            initialIps, Arrays.copyOf(altV4, k), MAX_POP_CANDIDATES);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (probeCandidates.length < 2 || closed.get() || startEpoch != networkEpoch.get()) {
                        return;
                    }
                    int count = Math.min(probeCandidates.length, WIFI_MAX_POP_PROBES);
                    java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(count);
                    for (int i = 0; i < count; i++) {
                        final int candidateIp = probeCandidates[i];
                        try {
                            popProbePool.execute(() -> {
                                try {
                                    probeSinglePopTcpSynRtt(candidateIp, owner);
                                } finally {
                                    latch.countDown();
                                }
                            });
                        } catch (Throwable rejected) {
                            latch.countDown();
                        }
                    }
                    latch.await(POP_TCP_PROBE_TIMEOUT_MS + 60L, TimeUnit.MILLISECONDS);
                    if (closed.get() || startEpoch != networkEpoch.get()) return;
                    CacheEntry ce = cache.get(cacheKey);
                    if (ce != null && ce.reply != null) {
                        byte[] updated = (probeCandidates.length > initialIps.length)
                                ? buildMergedWireAReply(ce.reply, probeCandidates)
                                : reorderDnsWireARecordsByRtt(ce.reply);
                        ce.reply = updated;
                    }
                } catch (Throwable ignored) {
                } finally {
                    popProbeHosts.release();
                    popProbeInFlight.remove(host);
                }
            });
        } catch (Throwable rejected) {
            popProbeHosts.release();
            popProbeInFlight.remove(host);
        }
    }

    private void probeSinglePopTcpSynRtt(int ipv4BigEndian, VpnService owner) {
        if (closed.get() || ipv4BigEndian == 0) return;
        String ipStr = formatBigEndianIpv4(ipv4BigEndian);
        java.net.Socket s = new java.net.Socket(java.net.Proxy.NO_PROXY);
        long startNs = System.nanoTime();
        try {
            if (owner != null) {
                owner.protect(s);
            }
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(ipStr, 443), POP_TCP_PROBE_TIMEOUT_MS);
            int rttMs = (int) Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
            recordPopHealthFeedback(ipv4BigEndian, rttMs, false);
        } catch (Throwable failed) {
            recordPopHealthFeedback(ipv4BigEndian, 0, true);
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void sendReply(byte[] reply, InetAddress addr, int port) {
        if (reply == null || closed.get() || socket.isClosed()) return;
        try {
            socket.send(new DatagramPacket(reply, reply.length, addr, port));
        } catch (IOException ignored) {
        }
    }

    private static int questionSectionEndOffset(byte[] msg) {
        if (msg == null || msg.length < 12) return msg == null ? 0 : msg.length;
        int qdCount = ((msg[4] & 0xFF) << 8) | (msg[5] & 0xFF);
        int pos = 12;
        for (int q = 0; q < qdCount; q++) {
            while (pos < msg.length) {
                int labelLen = msg[pos++] & 0xFF;
                if (labelLen == 0) break;
                if ((labelLen & 0xC0) == 0xC0) {
                    if (pos >= msg.length) return msg.length;
                    pos++;
                    break;
                }
                if ((labelLen & 0xC0) != 0 || pos + labelLen > msg.length) {
                    return msg.length;
                }
                pos += labelLen;
            }
            if (pos + 4 > msg.length) return msg.length;
            pos += 4; // QTYPE (2) + QCLASS (2)
        }
        return pos;
    }

    static byte[] buildEmptyNoErrorReply(byte[] query) {
        if (query == null || query.length < 12) return null;
        int end = questionSectionEndOffset(query);
        byte[] resp = java.util.Arrays.copyOf(query, end);
        resp[2] = (byte) ((query[2] & 0x01) | 0x81); // QR=1, RD preserved
        resp[3] = (byte) 0x80; // RA=1, RCODE=0 (NOERROR)
        resp[6] = 0; resp[7] = 0; // ANCOUNT=0
        resp[8] = 0; resp[9] = 0; // NSCOUNT=0
        resp[10] = 0; resp[11] = 0; // ARCOUNT=0
        return resp;
    }

    static byte[] buildServFailReply(byte[] query) {
        if (query == null || query.length < 12) return null;
        int end = questionSectionEndOffset(query);
        byte[] resp = java.util.Arrays.copyOf(query, end);
        resp[2] = (byte) ((query[2] & 0x01) | 0x81);
        resp[3] = (byte) 0x82; // RA=1, RCODE=2 (SERVFAIL)
        resp[6] = 0; resp[7] = 0;
        resp[8] = 0; resp[9] = 0;
        resp[10] = 0; resp[11] = 0;
        return resp;
    }

    static final class Question {
        final String name;
        final int qtype;

        Question(String name, int qtype) {
            this.name = name;
            this.qtype = qtype;
        }
    }

    static Question parseQuestion(byte[] msg) {
        return parseQuestion(msg, msg != null ? msg.length : 0);
    }

    static Question parseQuestion(byte[] msg, int len) {
        if (msg == null || len < 17 || len > msg.length) return null;
        int qdCount = ((msg[4] & 0xFF) << 8) | (msg[5] & 0xFF);
        if (qdCount < 1) return null;
        int pos = 12;
        StringBuilder name = new StringBuilder(64);
        while (pos < len) {
            int labelLen = msg[pos++] & 0xFF;
            if (labelLen == 0) break;
            if ((labelLen & 0xC0) != 0 || pos + labelLen > len) return null;
            if (name.length() > 0) name.append('.');
            for (int i = 0; i < labelLen; i++) {
                name.append((char) (msg[pos++] & 0xFF));
            }
        }
        if (pos + 4 > len) return null;
        int qtype = ((msg[pos] & 0xFF) << 8) | (msg[pos + 1] & 0xFF);
        return new Question(name.toString().toLowerCase(Locale.ROOT), qtype);
    }

    /** Flushes cached/inflight DNS answers, 8-POP RTT state, and DoH state on physical network transitions. */
    void onNetworkChanged() {
        networkEpoch.incrementAndGet();
        cache.clear();
        tcpReachableRttV4.clear();
        tcpSubnetRttV4.clear();
        popPenaltyCounts.clear();
        popProbeInFlight.clear();
        for (CompletableFuture<byte[]> f : inflightByKey.values()) {
            f.complete(null);
        }
        inflightByKey.clear();
        if (customForwarder == null) {
            ColgramDohResolver.onNetworkChanged();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        vpn = null;
        cache.clear();
        for (CompletableFuture<byte[]> f : inflightByKey.values()) {
            f.complete(null);
        }
        inflightByKey.clear();
        ColgramDohResolver.clearConnectionPool();
        try {
            socket.close();
        } catch (Throwable ignored) {
        }
        try {
            workers.shutdownNow();
        } catch (Throwable ignored) {
        }
        try {
            popProbePool.shutdownNow();
        } catch (Throwable ignored) {
        }
    }
}
