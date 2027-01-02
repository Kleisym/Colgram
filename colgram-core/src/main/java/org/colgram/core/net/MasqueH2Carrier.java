package org.colgram.core.net;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLSocket;

/**
 * Single-protocol Cloudflare WARP MASQUE HTTP/2 ({@code cf-connect-ip}, RFC 9484) carrier.
 *
 * <p>Faithful Java port of PC {@code WarpMasqueH2Client.H2Carrier}:
 * <ul>
 *   <li>Pipelined H2 preface + SETTINGS ({@code 8 MB} initial window, {@code MAX_FRAME_SIZE=16384},
 *       {@code ENABLE_CONNECT_PROTOCOL=1}) + Stream 0 {@code WINDOW_UPDATE} + Stream 1 extended
 *       {@code CONNECT cf-connect-ip}.</li>
 *   <li>Zero-copy coalescing {@code txLoop} with strict 3+1 priority tiers
 *       ({@link #TX_PRIO_H2_CTRL}, {@link #TX_PRIO_CTRL_UDP_DNS}, {@link #TX_PRIO_INTERACTIVE},
 *       {@link #TX_PRIO_BULK}) and reserved high-priority H2 send-window headroom.</li>
 *   <li>Blocking {@code rxLoop} ({@code soTimeout=0}) with partial-frame-safe reads, RFC 9297/9484
 *       type {@code 0x00} QUIC varint capsule parsing FIRST, batch-end TX flush, and {@code 256 KB}
 *       batched {@code WINDOW_UPDATE} credit replenishment.</li>
 *   <li>PC-parity watchdog: {@code 8s} TX write stall, {@code 12s} H2 send-window stall, and
 *       {@code 18s FG / 45s BG} idle H2 PING with {@code 8s x 2} timeout reset by ANY inbound H2
 *       frame. Zero slow-PING kills and zero fail-streak self-poisoning.</li>
 * </ul>
 */
public final class MasqueH2Carrier {

    public static final int H2_INITIAL_WINDOW = 8_388_608;          // 8 MB
    public static final int H2_RX_CREDIT_BATCH = 524_288;            // 512 KB smoother credit flow
    public static final long WRITE_STALL_MS = 8_000L;
    public static final long SEND_WINDOW_STALL_MS = 12_000L;
    // CryoRadio adaptive H2 PING tiers (always <= TCP_KEEPIDLE - 15s; lean yet below CGNAT/TSPU drop)
    public static final long PING_INTERVAL_FG_MS = 25_000L;
    public static final long PING_INTERVAL_BG_MS = 55_000L;
    public static final long PING_INTERVAL_SCREEN_OFF_MS = 90_000L;
    public static final long PING_INTERVAL_DOZE_MS = 180_000L;
    public static final long PING_TIMEOUT_MS = 3_500L;
    public static final int PING_MISS_LIMIT = 2;
    public static final long ACTIVE_RX_SILENCE_PING_MS = 3_500L;
    public static final long ZERO_RX_PROBE_AFTER_MS = 2_500L;
    public static final long ZERO_RX_PING_TIMEOUT_MS = 3_500L;

    public static final int TX_PRIO_H2_CTRL = 0;
    public static final int TX_PRIO_CTRL_UDP_DNS = 1;
    public static final int TX_PRIO_INTERACTIVE = 2;
    public static final int TX_PRIO_BULK = 3;

    private static final byte[] H2_PREFACE =
            "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int H2_DEFAULT_WINDOW = 65_535;
    private static final int H2_MAX_FRAME_SIZE = 16_384;
    private static final int H2_MAX_HEADER_LIST_SIZE = 10_485_760;
    private static final int MAX_INBOUND_H2_FRAME_PAYLOAD = 1_048_576;
    private static final int MAX_CAPSULE_BUF_BYTES = 524_288;
    private static final int INITIAL_CAPSULE_BUF_BYTES = 32_768;
    private static final long HIGH_PRIO_WINDOW_RESERVE = 8_192L;

    private static final int H2_CTRL_QUEUE_CAP = 256;
    private static final int CTRL_RING_CAP = 1024;
    private static final int INTERACTIVE_RING_CAP = 1024;
    private static final int BULK_RING_CAP = 512;
    private static final int TX_BATCH_BUF_BYTES = 32_768;
    private static final long TX_CREDIT_ONLY_COALESCE_MS = 4L;
    private static final long TX_ACK_COALESCE_MS = 1L;
    private static final long TX_BULK_COALESCE_MS = 2L;
    private static final int BUF_32K_POOL_CAP = 8;
    private static final ConcurrentLinkedQueue<byte[]> BUF_32K_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger BUF_32K_POOL_COUNT = new AtomicInteger(0);
    private static final byte[] H2_SETTINGS_ACK_FRAME = buildSingleH2Frame(0x4, 0x01, 0, null, 0, 0);

    private static byte[] rentBuf32k() {
        byte[] b = BUF_32K_POOL.poll();
        if (b != null) {
            BUF_32K_POOL_COUNT.decrementAndGet();
            return b;
        }
        return new byte[TX_BATCH_BUF_BYTES];
    }

    private static void releaseBuf32k(byte[] b) {
        if (b == null || b.length != TX_BATCH_BUF_BYTES) return;
        while (true) {
            int cur = BUF_32K_POOL_COUNT.get();
            if (cur >= BUF_32K_POOL_CAP) return;
            if (BUF_32K_POOL_COUNT.compareAndSet(cur, cur + 1)) {
                BUF_32K_POOL.offer(b);
                return;
            }
        }
    }

    private static final byte PING_MAGIC_0 = 0x4E; // 'N'
    private static final byte PING_MAGIC_1 = 0x50; // 'P'

    private static final long CLOCK_ORIGIN_MS = resolveSharedClockOriginMs();
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    /** Callback interface for inbound IPv4 packets and carrier closure. */
    public interface PacketHandler {
        void onInboundIpPacket(MasqueH2Carrier carrier, byte[] pkt, int offset, int length);
        void onCarrierClosed(MasqueH2Carrier carrier, String reason);

        /** Optional hook invoked once at the end of each inbound H2 DATA frame capsule batch. */
        default void onInboundBatchEnd(MasqueH2Carrier carrier) {}
    }

    private final Socket rawSocket;
    private final SSLSocket tlsSocket;
    private final BufferedInputStream in;
    private final OutputStream out;
    private final String edgeIp;
    private final int edgePort;
    private final MasqueTlsDialer.TlsMode tlsMode;
    private final PacketHandler handler;

    private final AtomicBoolean open = new AtomicBoolean(true);
    private final AtomicBoolean closedNotified = new AtomicBoolean(false);
    private final AtomicReference<String> firstCloseReason = new AtomicReference<>(null);

    // TX state guarded by txLock (held only for ring push/pop and window arithmetic, never across I/O)
    private final Object txLock = new Object();
    private final AtomicInteger pendingTxWindowUpdateDelta = new AtomicInteger(0);
    private final AtomicInteger pendingTxConnOnlyWindowUpdateDelta = new AtomicInteger(0);
    private final ArrayDeque<byte[]> h2CtrlQueue = new ArrayDeque<>(32);
    private final PacketRing ctrlRing = new PacketRing(CTRL_RING_CAP);
    private final PacketRing interactiveRing = new PacketRing(INTERACTIVE_RING_CAP);
    private final PacketRing bulkRing = new PacketRing(BULK_RING_CAP);
    private int txSpaceWaiters = 0;
    private boolean lastPackWroteReplyExpecting = false;

    private final Object pingWaitLock = new Object();
    private final AtomicLong pingAckCount = new AtomicLong(0L);
    private final AtomicInteger pingWaiters = new AtomicInteger(0);

    private long peerInitialStreamWindow = H2_DEFAULT_WINDOW;
    private volatile long peerConnSendWindow = H2_DEFAULT_WINDOW;
    private long peerStreamSendWindow = H2_DEFAULT_WINDOW;
    private volatile int peerMaxFrameSize = H2_MAX_FRAME_SIZE;
    private volatile long peerWindowStalledSinceMs = 0L;

    // Watchdog & liveness telemetry (monotonic ms aligned with MasqueTcpFlow)
    private final long openedAtMs = monotonicMs();
    private final AtomicLong txBytes = new AtomicLong(0L);
    private final AtomicLong rxBytes = new AtomicLong(0L);
    private final AtomicLong payloadRxBytes = new AtomicLong(0L);
    private final AtomicLong verifiedMainDcRxBytes = new AtomicLong(0L);
    private final AtomicLong lastVerifiedMainDcRxMs = new AtomicLong(0L);
    private final AtomicLong postOpenRxFrames = new AtomicLong(0L);
    private final AtomicLong firstTxAtMs = new AtomicLong(0L);
    private final AtomicLong unrepliedTxSinceMs = new AtomicLong(0L);
    private final AtomicBoolean zeroRxPingSent = new AtomicBoolean(false);
    private volatile long writeInFlightSinceMs = 0L;
    private volatile long lastRxMs;
    private volatile long lastPayloadRxMs = 0L;
    private volatile long lastTxMs;
    private volatile long lastPingAckMs = 0L;
    private volatile long pingSentAtMs = 0L;
    private volatile boolean lastKnownForeground = true;
    private volatile boolean bulkCarrier = false;
    private volatile long initialRttHintMs = 0L;

    public void setInitialRttHintMs(long rttMs) {
        this.initialRttHintMs = Math.max(0L, rttMs);
    }

    private long effectivePingTimeoutMs(boolean zeroRx, long txB) {
        long measuredRtt = lastPingRttMs > 0L ? lastPingRttMs : initialRttHintMs;
        boolean highRtt = measuredRtt > 400L;
        return highRtt
                ? Math.max(PING_TIMEOUT_MS, Math.min(10_000L, measuredRtt * 4L + 2_000L))
                : (zeroRx && txB > 0L ? ZERO_RX_PING_TIMEOUT_MS : PING_TIMEOUT_MS);
    }
    private volatile long lastPingRttMs = -1L;
    private volatile long customPingIntervalMs = 0L;
    private volatile int appliedTcpKeepIdleSec = -1;
    private volatile int appliedTcpKeepIntvlSec = -1;
    private volatile int appliedTcpKeepCnt = -1;
    private volatile int appliedTcpUserTimeoutMs = -1;
    private volatile int lastAttemptedTcpKeepIdleSec = -1;
    private volatile int lastAttemptedTcpKeepIntvlSec = -1;
    private volatile int lastAttemptedTcpKeepCnt = -1;
    private volatile int lastAttemptedTcpUserTimeoutMs = -1;
    private final AtomicInteger consecutiveMissedPings = new AtomicInteger(0);

    // RX-thread-owned buffers & state (single-threaded access)
    private final byte[] rxHdrScratch = new byte[9];
    private final long[] rxVarintScratch1 = new long[2];
    private final long[] rxVarintScratch2 = new long[2];
    private byte[] rxPayloadScratch = rentBuf32k();
    private byte[] capsuleBuf = rentBuf32k();
    private int capsuleOff = 0;
    private int capsuleLen = 0;
    private int pendingRxCredit = 0;
    private boolean seenFramedCapsule = false;
    private boolean rxInBatch = false;
    private boolean rxBatchEnqueuedTx = false;

    private volatile Thread txThread;
    private volatile Thread rxThread;

    private MasqueH2Carrier(Socket rawSocket,
                            SSLSocket tlsSocket,
                            InputStream rawIn,
                            OutputStream rawOut,
                            String edgeIp,
                            int edgePort,
                            MasqueTlsDialer.TlsMode tlsMode,
                            PacketHandler handler) {
        this.rawSocket = rawSocket;
        this.tlsSocket = tlsSocket;
        this.in = (rawIn instanceof BufferedInputStream)
                ? (BufferedInputStream) rawIn
                : new BufferedInputStream(rawIn, 65_536);
        this.out = rawOut;
        this.edgeIp = edgeIp != null ? edgeIp : "";
        this.edgePort = edgePort;
        this.tlsMode = tlsMode != null ? tlsMode : MasqueTlsDialer.TlsMode.PLAIN;
        this.handler = handler;
        this.lastRxMs = monotonicMs();
        this.lastTxMs = this.lastRxMs;
    }

    /**
     * Opens a WARP MASQUE HTTP/2 {@code cf-connect-ip} carrier on an already-dialed TLS 1.3
     * {@code h2} connection, completing SETTINGS + Stream 1 {@code CONNECT} within
     * {@code deadlineNs} and spawning the coalescing TX and blocking RX threads.
     */
    public static MasqueH2Carrier open(MasqueTlsDialer.DialResult dialed,
                                       PacketHandler handler,
                                       long deadlineNs) throws IOException {
        if (dialed == null || dialed.tlsSocket == null) {
            throw new IOException("phase=h2-settings null DialResult");
        }
        boolean ok = false;
        MasqueH2Carrier carrier = null;
        try {
            long effectiveDeadlineNs = normalizeDeadlineNs(deadlineNs, 5_000L);
            carrier = new MasqueH2Carrier(
                    dialed.rawSocket,
                    dialed.tlsSocket,
                    dialed.tlsSocket.getInputStream(),
                    dialed.tlsSocket.getOutputStream(),
                    dialed.edgeIp,
                    dialed.edgePort,
                    dialed.tlsMode,
                    handler);
            carrier.performH2ConnectHandshake(effectiveDeadlineNs);
            try { dialed.tlsSocket.setSoTimeout(0); } catch (Throwable ignored) {}
            if (dialed.rawSocket != null) {
                try { dialed.rawSocket.setSoTimeout(0); } catch (Throwable ignored) {}
            }
            carrier.startIoThreads();
            ok = true;
            return carrier;
        } finally {
            if (!ok) {
                if (carrier != null) {
                    carrier.closeQuietlyNoCallback();
                } else {
                    try { dialed.tlsSocket.close(); } catch (Throwable ignored) {}
                    if (dialed.rawSocket != null) {
                        try { dialed.rawSocket.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        }
    }

    /**
     * Opens a loopback HTTP/2 {@code cf-connect-ip} carrier over a plain {@link Socket} (for
     * pure-JVM loopback H2 tests with a mock H2 server).
     */
    public static MasqueH2Carrier openLoopbackForTest(Socket rawSocket, PacketHandler handler)
            throws IOException {
        return openLoopbackForTest(rawSocket, handler,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5L));
    }

    public static MasqueH2Carrier openLoopbackForTest(Socket rawSocket,
                                                      PacketHandler handler,
                                                      long deadlineNs) throws IOException {
        if (rawSocket == null) {
            throw new IOException("null loopback socket");
        }
        boolean ok = false;
        MasqueH2Carrier carrier = null;
        try {
            long effectiveDeadlineNs = normalizeDeadlineNs(deadlineNs, 5_000L);
            InetAddress remote = rawSocket.getInetAddress();
            String ip = remote != null ? remote.getHostAddress() : "127.0.0.1";
            carrier = new MasqueH2Carrier(
                    rawSocket,
                    null,
                    rawSocket.getInputStream(),
                    rawSocket.getOutputStream(),
                    ip,
                    rawSocket.getPort(),
                    MasqueTlsDialer.TlsMode.PLAIN,
                    handler);
            carrier.performH2ConnectHandshake(effectiveDeadlineNs);
            try { rawSocket.setSoTimeout(0); } catch (Throwable ignored) {}
            carrier.startIoThreads();
            ok = true;
            return carrier;
        } finally {
            if (!ok) {
                if (carrier != null) {
                    carrier.closeQuietlyNoCallback();
                } else {
                    try { rawSocket.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    /**
     * Opens a test carrier directly over arbitrary {@link InputStream}/{@link OutputStream} pairs
     * (optionally performing the HTTP/2 handshake first).
     */
    public static MasqueH2Carrier openStreamsForTest(InputStream in,
                                                     OutputStream out,
                                                     PacketHandler handler,
                                                     boolean performHandshake,
                                                     long deadlineNs) throws IOException {
        if (in == null || out == null) {
            throw new IOException("null stream");
        }
        MasqueH2Carrier carrier = new MasqueH2Carrier(
                null, null, in, out, "127.0.0.1", 443, MasqueTlsDialer.TlsMode.PLAIN, handler);
        if (performHandshake) {
            carrier.performH2ConnectHandshake(normalizeDeadlineNs(deadlineNs, 5_000L));
        }
        carrier.startIoThreads();
        return carrier;
    }

    /**
     * Non-blocking bounded enqueue of an outbound IPv4 packet into one of the 3 IP priority tiers
     * ({@link #TX_PRIO_CTRL_UDP_DNS}, {@link #TX_PRIO_INTERACTIVE}, {@link #TX_PRIO_BULK}).
     * Copies the requested slice so callers may immediately reuse scratch buffers.
     */
    public boolean tryEnqueueIpPacket(byte[] pkt, int offset, int len, int priority) {
        if (!open.get() || pkt == null || offset < 0 || len <= 0 || offset + len > pkt.length) {
            return false;
        }
        if (len > 65_535) {
            return false;
        }
        if (len <= MasqueTcpFlow.TX_SLAB_BYTES) {
            byte[] slab = MasqueTcpFlow.rentTxSlab();
            System.arraycopy(pkt, offset, slab, 0, len);
            if (enqueueOwnedIpPacketInternal(slab, len, true, priority)) {
                return true;
            }
            MasqueTcpFlow.releaseTxSlab(slab);
            return false;
        }
        byte[] copy = Arrays.copyOfRange(pkt, offset, offset + len);
        return enqueueOwnedIpPacketInternal(copy, len, false, priority);
    }

    /**
     * Zero-copy enqueue of a caller-owned IP packet array ({@code pkt} must not be mutated after
     * this call). Intended for freshly allocated packets from {@link MasqueTcpFlow} and
     * {@link MasqueUdpSession}.
     */
    public boolean enqueueOwnedIpPacket(byte[] pkt, int priority) {
        if (!open.get() || pkt == null || pkt.length == 0 || pkt.length > 65_535) {
            return false;
        }
        return enqueueOwnedIpPacketInternal(pkt, pkt.length, false, priority);
    }

    /**
     * Zero-alloc enqueue of a pooled {@link MasqueTcpFlow#TX_SLAB_BYTES} packet slab whose active
     * length is {@code len}; ownership returns to the slab pool inside {@code packCoalescedDataFrameLocked}
     * (or on ring clear) when {@code pooled == true}.
     */
    boolean enqueueOwnedIpPacket(byte[] pkt, int len, boolean pooled, int priority) {
        if (!open.get() || pkt == null || len <= 0 || len > pkt.length || len > 65_535) {
            return false;
        }
        return enqueueOwnedIpPacketInternal(pkt, len, pooled, priority);
    }

    private boolean enqueueOwnedIpPacketInternal(byte[] ownedPkt, int pktLen, boolean pooled, int priority) {
        boolean deferSignal = (Thread.currentThread() == rxThread && rxInBatch);
        synchronized (txLock) {
            if (!open.get()) {
                return false;
            }
            PacketRing ring = ringForPriority(priority);
            if (!ring.offer(ownedPkt, pktLen, pooled)) {
                return false;
            }
            if (deferSignal) {
                rxBatchEnqueuedTx = true;
            } else if (txSpaceWaiters > 0) {
                txLock.notifyAll();
            } else {
                txLock.notify();
            }
            return true;
        }
    }

    boolean hasTxRingSpace(int priority) {
        if (!open.get()) return false;
        synchronized (txLock) {
            return open.get() && !ringForPriority(priority).isFull();
        }
    }

    boolean awaitTxRingSpace(int priority, long timeoutMs) throws InterruptedException {
        long deadlineNs = System.nanoTime() + Math.max(1L, timeoutMs) * 1_000_000L;
        synchronized (txLock) {
            PacketRing ring = ringForPriority(priority);
            while (open.get() && ring.isFull()) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) {
                    return false;
                }
                txSpaceWaiters++;
                try {
                    txLock.wait(remNs / 1_000_000L, (int) (remNs % 1_000_000L));
                } finally {
                    txSpaceWaiters--;
                }
            }
            return open.get() && !ring.isFull();
        }
    }

    private PacketRing ringForPriority(int priority) {
        if (priority <= TX_PRIO_CTRL_UDP_DNS) {
            return ctrlRing;
        }
        if (priority == TX_PRIO_INTERACTIVE) {
            return interactiveRing;
        }
        return bulkRing;
    }

    /**
     * Sends an H2 PING frame and blocks up to {@code timeoutMs} waiting for a PING ACK or
     * post-open RX data. Returns {@code false} cleanly on timeout, close, or interrupt without
     * throwing.
     */
    /**
     * Attempts to protect the underlying raw TCP socket via {@link MasqueIdentityStore.ProtectSocket}
     * after {@code VpnService.Builder.establish()} authorizes {@code VpnService.protect()} in netd.
     * Supports both standard Java sockets ({@code protect(Socket)}) and native desync sockets
     * ({@code NativeSocket.protectFd(FdProtector)}).
     */
    public boolean tryProtectRawSocket(MasqueIdentityStore.ProtectSocket protector) {
        if (protector == null || rawSocket == null || rawSocket.isClosed()) {
            return false;
        }
        if (rawSocket instanceof org.colgram.core.ColgramNativeDesync.NativeSocket) {
            if (!protector.supportsFdProtect()) {
                return false;
            }
            try {
                return ((org.colgram.core.ColgramNativeDesync.NativeSocket) rawSocket)
                        .protectFd(protector::protectFd);
            } catch (Throwable ignored) {
                return false;
            }
        }
        try {
            return protector.protect(rawSocket);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean verifyPostOpenPingBlocking(long timeoutMs) {
        if (!isOpen() || timeoutMs <= 0L) {
            return false;
        }
        long basePingAcks = pingAckCount.get();
        long baseRxBytes = rxBytes.get();
        pingWaiters.incrementAndGet();
        try {
            sendPingAt(monotonicMs());
            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            synchronized (pingWaitLock) {
                while (isOpen()) {
                    if (pingAckCount.get() > basePingAcks || rxBytes.get() > baseRxBytes) {
                        return true;
                    }
                    long remNs = deadlineNs - System.nanoTime();
                    if (remNs <= 0L) {
                        break;
                    }
                    long remMs = remNs / 1_000_000L;
                    int remNanos = (int) (remNs % 1_000_000L);
                    try {
                        pingWaitLock.wait(remMs, remNanos);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            return isOpen() && (pingAckCount.get() > basePingAcks || rxBytes.get() > baseRxBytes);
        } finally {
            pingWaiters.decrementAndGet();
        }
    }

    /**
     * Non-blocking H2 PING enqueue with a monotonic timestamp payload.
     * Never performs slow-PING teardown or fail-streak gating.
     */
    public void sendPingNow() {
        if (!open.get()) return;
        long now = monotonicMs();
        long existing = pingSentAtMs;
        if (existing > 0L && now >= existing && (now - existing) < 1_000L) {
            return;
        }
        sendPingAt(now);
    }

    /**
     * Watchdog checked by the engine's single timer:
     * <ul>
     *   <li>{@link #WRITE_STALL_MS} (8s) TX write stall,</li>
     *   <li>{@link #SEND_WINDOW_STALL_MS} (12s) peer H2 send-window stall,</li>
     *   <li>{@link #PING_INTERVAL_FG_MS} (18s FG) / {@link #PING_INTERVAL_BG_MS} (45s BG) idle
     *       H2 PING with {@link #PING_TIMEOUT_MS} (8s) x {@link #PING_MISS_LIMIT} (2) timeout
     *       reset by ANY inbound H2 frame.</li>
     * </ul>
     */
    /** Runs {@link #checkWatchdog(long, boolean, boolean)} using the carrier's monotonic clock. */
    public void checkWatchdogNow(boolean foreground, boolean hasActiveFlows) {
        checkWatchdog(monotonicMs(), foreground, hasActiveFlows);
    }

    /**
     * CryoRadio (CG64) live keepalive retuning on the underlying carrier socket.
     * Enforces invariant {@code tcpIdleSec >= (h2PingMs / 1000) + 15} so kernel TCP keepalives
     * never preempt adaptive H2 PING epochs.
     */
    public boolean retuneKeepalive(int tcpIdleSec, int tcpIntvlSec, int tcpCnt,
                                   int userTimeoutMs, long h2PingMs) {
        long effectivePingMs = Math.max(PING_INTERVAL_FG_MS, h2PingMs);
        int minIdleSec = (int) ((effectivePingMs / 1_000L) + 15L);
        int effectiveIdleSec = Math.max(minIdleSec, tcpIdleSec);
        int effectiveIntvlSec = Math.max(5, tcpIntvlSec);
        int effectiveCnt = Math.max(2, tcpCnt);
        int effectiveUserTimeoutMs = Math.max(10_000, userTimeoutMs);
        this.customPingIntervalMs = effectivePingMs;
        if (!open.get()) {
            return false;
        }
        if (effectiveIdleSec == appliedTcpKeepIdleSec
                && effectiveIntvlSec == appliedTcpKeepIntvlSec
                && effectiveCnt == appliedTcpKeepCnt
                && effectiveUserTimeoutMs == appliedTcpUserTimeoutMs) {
            return true;
        }
        if (effectiveIdleSec == lastAttemptedTcpKeepIdleSec
                && effectiveIntvlSec == lastAttemptedTcpKeepIntvlSec
                && effectiveCnt == lastAttemptedTcpKeepCnt
                && effectiveUserTimeoutMs == lastAttemptedTcpUserTimeoutMs) {
            return false;
        }
        Socket s = this.rawSocket;
        if (s == null || s.isClosed()) {
            return false;
        }
        boolean applied = false;
        try {
            applied = org.colgram.core.ColgramNativeDesync.applySocketKeepalive(
                    s, effectiveIdleSec, effectiveIntvlSec, effectiveCnt, effectiveUserTimeoutMs);
        } catch (Throwable ignored) {}
        if (applied) {
            lastAttemptedTcpKeepIdleSec = effectiveIdleSec;
            lastAttemptedTcpKeepIntvlSec = effectiveIntvlSec;
            lastAttemptedTcpKeepCnt = effectiveCnt;
            lastAttemptedTcpUserTimeoutMs = effectiveUserTimeoutMs;
            appliedTcpKeepIdleSec = effectiveIdleSec;
            appliedTcpKeepIntvlSec = effectiveIntvlSec;
            appliedTcpKeepCnt = effectiveCnt;
            appliedTcpUserTimeoutMs = effectiveUserTimeoutMs;
        }
        return applied;
    }

    public long getConfiguredPingIntervalMs() {
        return customPingIntervalMs;
    }

    public int getAppliedTcpKeepIdleSec() {
        return appliedTcpKeepIdleSec;
    }

    public void checkWatchdog(long nowMs, boolean foreground, boolean hasActiveFlows) {
        checkWatchdog(nowMs, foreground, hasActiveFlows, true);
    }

    public void checkWatchdog(long nowMs, boolean foreground, boolean hasActiveFlows, boolean allowIdlePing) {
        this.lastKnownForeground = foreground;
        if (!open.get()) return;

        long wStart = writeInFlightSinceMs;
        if (wStart > 0L && nowMs >= wStart && (nowMs - wStart) >= WRITE_STALL_MS) {
            close("h2-tx-write-stall-" + (nowMs - wStart) + "ms");
            return;
        }

        long windowStalledMs = -1L;
        synchronized (txLock) {
            if (hasPendingDataLocked() && !hasWritableDataLocked()) {
                long sStart = peerWindowStalledSinceMs;
                if (sStart == 0L) {
                    peerWindowStalledSinceMs = nowMs;
                } else if (nowMs >= sStart && (nowMs - sStart) >= SEND_WINDOW_STALL_MS) {
                    windowStalledMs = nowMs - sStart;
                }
            } else {
                peerWindowStalledSinceMs = 0L;
            }
        }
        if (windowStalledMs >= 0L) {
            close("h2-send-window-stall-" + windowStalledMs + "ms");
            return;
        }

        long pStart = pingSentAtMs;
        boolean zeroRx = !hasPostOpenRx();
        long txB = txBytes.get();
        long measuredRtt = lastPingRttMs;
        boolean highRtt = measuredRtt > 400L;
        long effectivePingTimeout = highRtt
                ? Math.max(PING_TIMEOUT_MS, Math.min(10_000L, measuredRtt * 4L + 2_000L))
                : (zeroRx && txB > 0L ? ZERO_RX_PING_TIMEOUT_MS : PING_TIMEOUT_MS);
        if (measuredRtt <= 0L && initialRttHintMs > 400L) {
            highRtt = true;
            effectivePingTimeout = effectivePingTimeoutMs(zeroRx, txB);
        }
        if (zeroRx && txB > 0L) {
            long txStart = firstTxAtMs.get();
            if (txStart == 0L) {
                firstTxAtMs.compareAndSet(0L, nowMs);
                txStart = firstTxAtMs.get();
            }
            if (pStart > 0L) {
                if (nowMs >= pStart && (nowMs - pStart) >= effectivePingTimeout) {
                    close("h2-zero-rx-blackhole");
                    return;
                }
                return;
            }
            if (!zeroRxPingSent.get()
                    && nowMs >= txStart
                    && (nowMs - txStart) >= ZERO_RX_PROBE_AFTER_MS
                    && zeroRxPingSent.compareAndSet(false, true)) {
                sendPingAt(nowMs);
            }
            return;
        }

        if (pStart > 0L) {
            if (nowMs >= pStart && (nowMs - pStart) >= effectivePingTimeout) {
                int misses = consecutiveMissedPings.incrementAndGet();
                int missLimit = (!highRtt && !bulkCarrier && unrepliedTxSinceMs.get() > 0L && payloadRxBytes.get() < 16_384L)
                        ? 1 : PING_MISS_LIMIT;
                if (misses >= missLimit) {
                    consecutiveMissedPings.set(0);
                    close("h2-ping-timeout-" + (nowMs - pStart) + "ms-misses-" + misses);
                    return;
                }
                sendPingAt(nowMs);
            }
            return;
        }

        long unrepliedSince = unrepliedTxSinceMs.get();
        if (hasActiveFlows && unrepliedSince > 0L
                && nowMs >= unrepliedSince
                && (nowMs - unrepliedSince) >= ACTIVE_RX_SILENCE_PING_MS) {
            sendPingAt(nowMs);
            return;
        }

        if (!allowIdlePing) {
            return;
        }

        long pingIntervalMs = effectivePingIntervalMs(foreground);
        long lastActivity = Math.max(lastRxMs, lastTxMs);
        if (lastActivity > 0L && nowMs >= lastActivity && (nowMs - lastActivity) >= pingIntervalMs) {
            sendPingAt(nowMs);
        }
    }

    public void setBulkCarrier(boolean bulk) {
        this.bulkCarrier = bulk;
    }

    public boolean isBulkCarrier() {
        return bulkCarrier;
    }

    private long effectivePingIntervalMs(boolean foreground) {
        long custom = customPingIntervalMs;
        if (custom > 0L) {
            return custom;
        }
        return foreground ? PING_INTERVAL_FG_MS : PING_INTERVAL_BG_MS;
    }

    public long nextWatchdogDelayMs(long nowMs, boolean foreground) {
        return nextWatchdogDelayMs(nowMs, foreground, true);
    }

    public long nextWatchdogDelayMs(long nowMs, boolean foreground, boolean allowIdlePing) {
        if (!open.get()) return Long.MAX_VALUE;
        long pingIntervalMs = effectivePingIntervalMs(foreground);
        long minDelay = allowIdlePing ? pingIntervalMs : Long.MAX_VALUE;

        long wStart = writeInFlightSinceMs;
        if (wStart > 0L) {
            long rem = (nowMs >= wStart) ? (WRITE_STALL_MS - (nowMs - wStart)) : WRITE_STALL_MS;
            minDelay = Math.min(minDelay, Math.max(100L, rem));
        }

        long sStart = peerWindowStalledSinceMs;
        if (sStart > 0L) {
            long rem = (nowMs >= sStart) ? (SEND_WINDOW_STALL_MS - (nowMs - sStart)) : SEND_WINDOW_STALL_MS;
            minDelay = Math.min(minDelay, Math.max(100L, rem));
        }

        long pStart = pingSentAtMs;
        boolean zeroRx = !hasPostOpenRx();
        long txB = txBytes.get();
        long effPingTimeout = effectivePingTimeoutMs(zeroRx, txB);
        if (zeroRx && txB > 0L) {
            if (pStart > 0L) {
                long rem = (nowMs >= pStart) ? (effPingTimeout - (nowMs - pStart)) : effPingTimeout;
                minDelay = Math.min(minDelay, Math.max(100L, rem));
            } else {
                long txStart = firstTxAtMs.get();
                long rem = (txStart > 0L && nowMs >= txStart)
                        ? (ZERO_RX_PROBE_AFTER_MS - (nowMs - txStart))
                        : ZERO_RX_PROBE_AFTER_MS;
                minDelay = Math.min(minDelay, Math.max(100L, rem));
            }
            return minDelay;
        }

        if (pStart > 0L) {
            long rem = (nowMs >= pStart) ? (effPingTimeout - (nowMs - pStart)) : effPingTimeout;
            minDelay = Math.min(minDelay, Math.max(100L, rem));
            return minDelay;
        }

        long unrepliedSince = unrepliedTxSinceMs.get();
        if (unrepliedSince > 0L) {
            long rem = (nowMs >= unrepliedSince)
                    ? (ACTIVE_RX_SILENCE_PING_MS - (nowMs - unrepliedSince))
                    : ACTIVE_RX_SILENCE_PING_MS;
            minDelay = Math.min(minDelay, Math.max(100L, rem));
        }

        if (!allowIdlePing) {
            return minDelay;
        }

        long lastActivity = Math.max(lastRxMs, lastTxMs);
        if (lastActivity > 0L && nowMs >= lastActivity) {
            long rem = pingIntervalMs - (nowMs - lastActivity);
            minDelay = Math.min(minDelay, Math.max(100L, rem));
        }
        return minDelay;
    }

    public boolean isOpen() {
        if (!open.get()) return false;
        if (tlsSocket != null && tlsSocket.isClosed()) return false;
        if (rawSocket != null && rawSocket.isClosed()) return false;
        return true;
    }

    public long getLastRxMs() {
        return lastRxMs;
    }

    public long getLastPingAckMs() {
        return lastPingAckMs;
    }

    public long getLastPingRttMs() {
        return lastPingRttMs;
    }

    public String getEdgeIp() {
        return edgeIp;
    }

    public int getEdgePort() {
        return edgePort;
    }

    public MasqueTlsDialer.TlsMode getTlsMode() {
        return tlsMode;
    }

    public long getPeerConnSendWindow() {
        return peerConnSendWindow;
    }

    public long getOpenedAtMs() {
        return openedAtMs;
    }

    public long getTxBytes() {
        return txBytes.get();
    }

    public long getRxBytes() {
        return rxBytes.get();
    }

    /**
     * Real tunneled payload RX bytes received on Stream 1 DATA capsules (IP packet payload bytes;
     * strictly excludes H2 control frames such as PING/SETTINGS/WINDOW_UPDATE).
     */
    public long getPayloadRxBytes() {
        return payloadRxBytes.get();
    }

    public boolean hasPayloadRx() {
        return payloadRxBytes.get() > 0L;
    }

    void recordMainDcFlowRx(long count, long nowMs) {
        if (count <= 0L) return;
        verifiedMainDcRxBytes.addAndGet(count);
        lastVerifiedMainDcRxMs.set(nowMs > 0L ? nowMs : MasqueTcpFlow.NetPacketCodec.nowMs());
    }

    public long getVerifiedMainDcRxBytes() {
        return verifiedMainDcRxBytes.get();
    }

    public boolean hasActiveVerifiedMainDcFlowRxWithin(long windowMs) {
        if (windowMs <= 0L) return false;
        long last = lastVerifiedMainDcRxMs.get();
        if (last <= 0L) return false;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        return now >= last ? (now - last) <= windowMs : true;
    }

    /** Exact check used by MasqueH2Engine to allow quiet Main-DC flows while rejecting tiny packets. */
    public boolean hasActiveVerifiedMainDcFlowRxWithin(long windowMs, long nowMs) {
        if (windowMs <= 0L) return false;
        long last = lastVerifiedMainDcRxMs.get();
        if (last <= 0L) return false;
        return nowMs >= last ? (nowMs - last) <= windowMs : true;
    }

    public long getLastPayloadRxMs() {
        return lastPayloadRxMs;
    }

    public long getPostOpenRxFrames() {
        return postOpenRxFrames.get();
    }

    public boolean hasPostOpenRx() {
        return postOpenRxFrames.get() > 0L || rxBytes.get() > 0L;
    }

    public boolean hasPendingPing() {
        return pingSentAtMs > 0L;
    }

    public String getFirstCloseReason() {
        return firstCloseReason.get();
    }

    public String getCloseReason() {
        return firstCloseReason.get();
    }

    public boolean isBenignClose() {
        return isBenignCloseReason(firstCloseReason.get());
    }

    public static boolean isBenignCloseReason(String reason) {
        return "replaced".equals(reason)
                || "network-handover".equals(reason)
                || "bulk-idle".equals(reason)
                || "warp-tun-suspended".equals(reason)
                || "external-vpn-suspended".equals(reason)
                || "engine-stop".equals(reason)
                || "dial-cancelled".equals(reason)
                || "race-lost".equals(reason)
                || "test-replace".equals(reason)
                || "v2-cancelled".equals(reason)
                || "v2-race-lost".equals(reason)
                || "reconnect".equals(reason);
    }

    /**
     * Idempotently closes this carrier, wakes/stops I/O threads, closes sockets, and invokes
     * {@link PacketHandler#onCarrierClosed(MasqueH2Carrier, String)} exactly once off lock.
     */
    public void close(String reason) {
        String why = (reason != null && !reason.isEmpty()) ? reason : "closed";
        firstCloseReason.compareAndSet(null, why);
        closeTransportInternal();
        if (closedNotified.compareAndSet(false, true)) {
            String effectiveReason = firstCloseReason.get();
            if (effectiveReason == null || effectiveReason.isEmpty()) {
                effectiveReason = why;
            }
            long lifeMs = Math.max(0L, monotonicMs() - openedAtMs);
            safeLogI("CLOSED " + edgeIp + ":" + edgePort
                    + " mode=" + tlsMode
                    + " reason=" + effectiveReason
                    + " lifeMs=" + lifeMs
                    + " txBytes=" + txBytes.get()
                    + " rxBytes=" + rxBytes.get()
                    + " payloadRxBytes=" + payloadRxBytes.get()
                    + " rxFrames=" + postOpenRxFrames.get()
                    + " rttMs=" + lastPingRttMs);
            if (handler != null) {
                try {
                    handler.onCarrierClosed(this, effectiveReason);
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void safeLogI(String msg) {
        try {
            android.util.Log.i("MasqueH2Carrier", msg);
        } catch (Throwable ignored) {}
    }

    private void closeQuietlyNoCallback() {
        firstCloseReason.compareAndSet(null, "closed-quietly");
        closedNotified.set(true);
        closeTransportInternal();
    }

    void markUnrepliedTxSinceForTest(long tsMs) {
        unrepliedTxSinceMs.set(tsMs);
    }

    long getUnrepliedTxSinceMs() {
        return unrepliedTxSinceMs.get();
    }

    private void closeTransportInternal() {
        open.set(false);
        writeInFlightSinceMs = 0L;
        peerWindowStalledSinceMs = 0L;
        unrepliedTxSinceMs.set(0L);
        pingSentAtMs = 0L;
        consecutiveMissedPings.set(0);
        synchronized (txLock) {
            h2CtrlQueue.clear();
            ctrlRing.clear();
            interactiveRing.clear();
            bulkRing.clear();
            txLock.notifyAll();
        }
        if (pingWaiters.get() > 0) {
            synchronized (pingWaitLock) {
                pingWaitLock.notifyAll();
            }
        }
        Thread writer = txThread;
        if (writer != null && writer != Thread.currentThread()) {
            writer.interrupt();
        }
        if (tlsSocket != null) {
            try { tlsSocket.close(); } catch (Throwable ignored) {}
        }
        if (rawSocket != null) {
            try { rawSocket.close(); } catch (Throwable ignored) {}
        }
        try { in.close(); } catch (Throwable ignored) {}
        try { out.close(); } catch (Throwable ignored) {}
    }

    /**
     * Piggybacks an H2 PING into an active TX radio burst when idle RX has crossed 2/3 of the
     * adaptive keepalive interval, avoiding a separate modem wake 15s later.
     */
    boolean maybePiggybackKeepalivePing(long nowMs, boolean foreground) {
        if (!open.get() || pingSentAtMs > 0L) {
            return false;
        }
        long thresholdMs = (effectivePingIntervalMs(foreground) * 2L) / 3L;
        if (thresholdMs <= 0L) {
            return false;
        }
        long lastRx = lastRxMs;
        if (lastRx <= 0L || nowMs < lastRx || (nowMs - lastRx) < thresholdMs) {
            return false;
        }
        long lastAck = lastPingAckMs;
        if (lastAck > 0L && nowMs >= lastAck && (nowMs - lastAck) < thresholdMs) {
            return false;
        }
        return true;
    }

    private static void writePingFrameInto(byte[] dst, int off, long tsMs) {
        long t = Math.max(0L, tsMs);
        writeH2FrameHeader(dst, off, 8, 0x6, 0x0, 0);
        dst[off + 9] = PING_MAGIC_0;
        dst[off + 10] = PING_MAGIC_1;
        dst[off + 11] = (byte) ((t >>> 40) & 0xffL);
        dst[off + 12] = (byte) ((t >>> 32) & 0xffL);
        dst[off + 13] = (byte) ((t >>> 24) & 0xffL);
        dst[off + 14] = (byte) ((t >>> 16) & 0xffL);
        dst[off + 15] = (byte) ((t >>> 8) & 0xffL);
        dst[off + 16] = (byte) (t & 0xffL);
    }

    private void sendPingAt(long tsMs) {
        if (!open.get()) return;
        byte[] frame = new byte[17];
        writePingFrameInto(frame, 0, tsMs);
        pingSentAtMs = tsMs;
        enqueuePrebuiltH2ControlFrame(frame);
    }

    private void signalTx() {
        synchronized (txLock) {
            if (txSpaceWaiters > 0) {
                txLock.notifyAll();
            } else {
                txLock.notify();
            }
        }
    }

    private void enqueuePrebuiltH2ControlFrame(byte[] frame) {
        if (!open.get() || frame == null) return;
        synchronized (txLock) {
            if (!open.get()) return;
            if (h2CtrlQueue.size() < H2_CTRL_QUEUE_CAP) {
                h2CtrlQueue.offer(frame);
                if (txSpaceWaiters > 0) {
                    txLock.notifyAll();
                } else {
                    txLock.notify();
                }
            }
        }
    }

    private void enqueueH2ControlFrame(int type, int flags, int sid, byte[] payload, int off, int len) {
        if (!open.get()) return;
        byte[] frame = (type == 0x4 && flags == 0x01 && sid == 0 && len == 0)
                ? H2_SETTINGS_ACK_FRAME
                : buildSingleH2Frame(type, flags, sid, payload, off, len);
        enqueuePrebuiltH2ControlFrame(frame);
    }

    private void enqueueWindowUpdate(int delta, boolean deferSignal) {
        if (delta <= 0 || !open.get()) return;
        pendingTxWindowUpdateDelta.addAndGet(delta);
        if (!deferSignal) {
            signalTx();
        }
    }

    private void enqueueConnOnlyWindowUpdate(int delta) {
        if (delta <= 0 || !open.get()) return;
        pendingTxConnOnlyWindowUpdateDelta.addAndGet(delta);
        signalTx();
    }

    private void startIoThreads() {
        int id = THREAD_SEQ.getAndIncrement();
        Thread tx = new Thread(this::txLoop, "masque-h2-tx-" + id);
        tx.setDaemon(true);
        tx.setUncaughtExceptionHandler((t, ex) -> close("tx-uncaught-" + ex.getClass().getSimpleName()));
        this.txThread = tx;

        Thread rx = new Thread(this::rxLoop, "masque-h2-rx-" + id);
        rx.setDaemon(true);
        rx.setUncaughtExceptionHandler((t, ex) -> close("rx-uncaught-" + ex.getClass().getSimpleName()));
        this.rxThread = rx;

        tx.start();
        rx.start();
    }

    private void performH2ConnectHandshake(long deadlineNs) throws IOException {
        applyHandshakeTimeout(deadlineNs, "h2-settings");
        byte[] initFlight = buildClientInitialFlight();
        out.write(initFlight, 0, initFlight.length);
        out.flush();

        boolean seenPeerSettings = false;
        ByteArrayOutputStream pendingHeadersBlock = null;
        int pendingHeadersFlags = 0;

        while (true) {
            applyHandshakeTimeout(deadlineNs, seenPeerSettings ? "connect-ip" : "h2-settings");
            int frameLen = readNextH2Frame();
            int type = rxHdrScratch[3] & 0xff;
            int flags = rxHdrScratch[4] & 0xff;
            int sid = ((rxHdrScratch[5] & 0x7f) << 24)
                    | ((rxHdrScratch[6] & 0xff) << 16)
                    | ((rxHdrScratch[7] & 0xff) << 8)
                    | (rxHdrScratch[8] & 0xff);

            if (pendingHeadersBlock != null) {
                if (type != 0x9 || sid != 1) {
                    throw new IOException("phase=connect-ip edge=" + edgeIp + ":" + edgePort
                            + " mode=" + tlsMode + " expected CONTINUATION on stream 1, got type=" + type);
                }
                if (frameLen > 0) {
                    pendingHeadersBlock.write(rxPayloadScratch, 0, frameLen);
                }
                if ((flags & 0x04) != 0) {
                    int status = decodeHeadersBlockStatus(
                            pendingHeadersFlags, pendingHeadersBlock.toByteArray());
                    verifyConnectStatus(status);
                    lastRxMs = monotonicMs();
                    return;
                }
                continue;
            }

            if (type == 0x4) { // SETTINGS
                if ((flags & 0x01) == 0) {
                    seenPeerSettings = true;
                    applyPeerSettings(rxPayloadScratch, frameLen);
                    writeH2FrameDirect(0x4, 0x01, 0, null, 0, 0);
                }
            } else if (type == 0x8) { // WINDOW_UPDATE
                if (frameLen >= 4) {
                    int inc = readUint31Be(rxPayloadScratch, 0);
                    applyPeerWindowUpdate(sid, inc);
                }
            } else if (type == 0x6) { // PING
                if ((flags & 0x01) == 0 && frameLen == 8) {
                    writeH2FrameDirect(0x6, 0x01, 0, rxPayloadScratch, 0, 8);
                }
            } else if (type == 0x1 && sid == 1) { // HEADERS on stream 1
                if ((flags & 0x04) != 0) {
                    int status = decodeHeadersBlockStatus(
                            flags, Arrays.copyOf(rxPayloadScratch, frameLen));
                    verifyConnectStatus(status);
                    lastRxMs = monotonicMs();
                    return;
                }
                pendingHeadersFlags = flags;
                pendingHeadersBlock = new ByteArrayOutputStream(Math.max(64, frameLen));
                if (frameLen > 0) {
                    pendingHeadersBlock.write(rxPayloadScratch, 0, frameLen);
                }
            } else if (type == 0x3 && sid == 1) { // RST_STREAM
                long errCode = (frameLen >= 4) ? readUint32Be(rxPayloadScratch, 0) : -1L;
                throw new IOException("phase=connect-ip edge=" + edgeIp + ":" + edgePort
                        + " mode=" + tlsMode + " MASQUE H2 RST_STREAM err=" + errCode);
            } else if (type == 0x7) { // GOAWAY
                long errCode = (frameLen >= 8) ? readUint32Be(rxPayloadScratch, 4) : -1L;
                throw new IOException("phase=" + (seenPeerSettings ? "connect-ip" : "h2-settings")
                        + " edge=" + edgeIp + ":" + edgePort + " mode=" + tlsMode
                        + " MASQUE H2 GOAWAY err=" + errCode);
            }
        }
    }

    private void verifyConnectStatus(int status) throws IOException {
        if (status != 200) {
            throw new IOException("phase=connect-ip edge=" + edgeIp + ":" + edgePort
                    + " mode=" + tlsMode + " MASQUE H2 CONNECT status=" + status);
        }
    }

    private void applyHandshakeTimeout(long deadlineNs, String phase) throws IOException {
        long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
        if (remMs <= 0L) {
            throw new IOException("phase=" + phase + " edge=" + edgeIp + ":" + edgePort
                    + " mode=" + tlsMode + " H2 handshake timeout");
        }
        int soTimeout = (int) Math.min(Integer.MAX_VALUE, Math.max(50L, remMs));
        if (tlsSocket != null) {
            try { tlsSocket.setSoTimeout(soTimeout); } catch (Throwable ignored) {}
        } else if (rawSocket != null) {
            try { rawSocket.setSoTimeout(soTimeout); } catch (Throwable ignored) {}
        }
    }

    private byte[] buildClientInitialFlight() {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream(256);
        try {
            outBuf.write(H2_PREFACE);

            // SETTINGS frame (30 bytes)
            byte[] settings = new byte[30];
            putH2Setting(settings, 0, 0x2, 0);                       // ENABLE_PUSH = 0
            putH2Setting(settings, 6, 0x4, H2_INITIAL_WINDOW);       // INITIAL_WINDOW_SIZE = 8 MB
            putH2Setting(settings, 12, 0x5, H2_MAX_FRAME_SIZE);      // MAX_FRAME_SIZE = 16 KB
            putH2Setting(settings, 18, 0x6, H2_MAX_HEADER_LIST_SIZE);// MAX_HEADER_LIST_SIZE
            putH2Setting(settings, 24, 0x8, 1);                      // ENABLE_CONNECT_PROTOCOL = 1
            appendH2Frame(outBuf, 0x4, 0x0, 0, settings, 0, settings.length);

            // RFC 7540 Section 6.9.2: raise connection receive window from 65,535 to 8 MB
            byte[] connInc = new byte[4];
            putUint32Be(connInc, 0, H2_INITIAL_WINDOW - H2_DEFAULT_WINDOW);
            appendH2Frame(outBuf, 0x8, 0x0, 0, connInc, 0, 4);

            // Stream 1 extended CONNECT cf-connect-ip (END_HEADERS=0x4, no END_STREAM)
            ByteArrayOutputStream hdrs = new ByteArrayOutputStream(160);
            writeHpackLiteral(hdrs, ":authority", "cloudflareaccess.com:443");
            writeHpackLiteral(hdrs, ":method", "CONNECT");
            writeHpackLiteral(hdrs, "cf-connect-proto", "cf-connect-ip");
            writeHpackLiteral(hdrs, "pq-enabled", "false");
            writeHpackLiteral(hdrs, "accept-encoding", "gzip");
            byte[] hb = hdrs.toByteArray();
            appendH2Frame(outBuf, 0x1, 0x4, 1, hb, 0, hb.length);
        } catch (IOException ignored) {}
        return outBuf.toByteArray();
    }

    private void writeH2FrameDirect(int type, int flags, int sid, byte[] payload, int off, int len)
            throws IOException {
        byte[] frame = buildSingleH2Frame(type, flags, sid, payload, off, len);
        out.write(frame, 0, frame.length);
        out.flush();
    }

    private void txLoop() {
        String closeReason = "tx-loop-exit";
        byte[] batchBuf = rentBuf32k();
        try {
            while (open.get()) {
                int batchPos = 0;
                boolean hasUrgentTx = false;
                boolean wroteDataFrame = false;
                boolean wroteReplyExpectingData = false;
                boolean moreQueuedAfterPack = false;

                synchronized (txLock) {
                    if (!open.get()) break;

                    // Credit-only micro-coalesce: if ONLY WINDOW_UPDATE credit (< 4 MB) is pending
                    // with no control/interactive/bulk data, wait up to 4ms so trailing TCP ACKs
                    // or outbound capsules piggyback into the exact same TLS record & radio packet.
                    int peekWu = pendingTxWindowUpdateDelta.get();
                    int peekConnWu = pendingTxConnOnlyWindowUpdateDelta.get();
                    if ((peekWu > 0 || peekConnWu > 0)
                            && peekWu < (H2_INITIAL_WINDOW >>> 1)
                            && h2CtrlQueue.isEmpty()
                            && !hasWritableDataLocked()) {
                        try {
                            txLock.wait(TX_CREDIT_ONLY_COALESCE_MS);
                        } catch (InterruptedException ie) {
                            if (!open.get()) break;
                        }
                        if (!open.get()) break;
                    }

                    // Tier 0a: Coalesced Stream 0 + Stream 1 WINDOW_UPDATE credit (26 bytes)
                    int wuDelta = pendingTxWindowUpdateDelta.getAndSet(0);
                    if (wuDelta > 0) {
                        writeH2FrameHeader(batchBuf, batchPos, 4, 0x8, 0x0, 0);
                        putUint32Be(batchBuf, batchPos + 9, wuDelta & 0x7fffffff);
                        batchPos += 13;
                        writeH2FrameHeader(batchBuf, batchPos, 4, 0x8, 0x0, 1);
                        putUint32Be(batchBuf, batchPos + 9, wuDelta & 0x7fffffff);
                        batchPos += 13;
                    }

                    // Tier 0b: Connection-only WINDOW_UPDATE for non-stream-1 DATA frames (13 bytes)
                    int connOnlyDelta = pendingTxConnOnlyWindowUpdateDelta.getAndSet(0);
                    if (connOnlyDelta > 0) {
                        writeH2FrameHeader(batchBuf, batchPos, 4, 0x8, 0x0, 0);
                        putUint32Be(batchBuf, batchPos + 9, connOnlyDelta & 0x7fffffff);
                        batchPos += 13;
                    }

                    // Tier 0c: Queued H2 control frames (SETTINGS ACK, PING, PING ACK)
                    while (!h2CtrlQueue.isEmpty()) {
                        byte[] ctrl = h2CtrlQueue.peek();
                        if (ctrl == null) break;
                        if (batchPos > 0 && batchPos + ctrl.length > batchBuf.length) break;
                        h2CtrlQueue.poll();
                        if (ctrl.length <= batchBuf.length - batchPos) {
                            System.arraycopy(ctrl, 0, batchBuf, batchPos, ctrl.length);
                            batchPos += ctrl.length;
                            hasUrgentTx = true;
                        }
                    }

                    // Tier 2 ACK micro-coalesce (1ms): packs bursts of pure TCP ACKs into fewer
                    // TLS records while keeping ctrlRing/UDP/DNS at 0ms.
                    if (batchPos == 0 && h2CtrlQueue.isEmpty() && ctrlRing.isEmpty()
                            && !interactiveRing.isEmpty() && interactiveRing.count < 8) {
                        try {
                            txLock.wait(TX_ACK_COALESCE_MS);
                        } catch (InterruptedException ie) {
                            if (!open.get()) break;
                        }
                        if (!open.get()) break;
                        while (!h2CtrlQueue.isEmpty()) {
                            byte[] ctrl = h2CtrlQueue.peek();
                            if (ctrl == null) break;
                            if (batchPos > 0 && batchPos + ctrl.length > batchBuf.length) break;
                            h2CtrlQueue.poll();
                            if (ctrl.length <= batchBuf.length - batchPos) {
                                System.arraycopy(ctrl, 0, batchBuf, batchPos, ctrl.length);
                                batchPos += ctrl.length;
                                hasUrgentTx = true;
                            }
                        }
                    }

                    // Tiers 1 -> 2 -> 3: Coalesce RFC 9484 DATAGRAM capsules into Stream 1 DATA frame(s)
                    boolean packedUrgent = (!ctrlRing.isEmpty() || !interactiveRing.isEmpty());
                    if (packedUrgent) {
                        hasUrgentTx = true;
                    }
                    // Bulk-only partial-frame micro-coalesce (2ms): lets consecutive bulk segments
                    // pack into one full H2 DATA frame/TLS record while keeping interactive/ctrl 0ms.
                    if (!hasUrgentTx && batchPos == 0 && !bulkRing.isEmpty() && hasWritableDataLocked()
                            && bulkRing.count < 8) {
                        try {
                            txLock.wait(TX_BULK_COALESCE_MS);
                        } catch (InterruptedException ie) {
                            if (!open.get()) break;
                        }
                        if (!open.get()) break;
                        if (!h2CtrlQueue.isEmpty() || !ctrlRing.isEmpty() || !interactiveRing.isEmpty()) {
                            hasUrgentTx = true;
                        }
                        while (!h2CtrlQueue.isEmpty()) {
                            byte[] ctrl = h2CtrlQueue.peek();
                            if (ctrl == null) break;
                            if (batchPos > 0 && batchPos + ctrl.length > batchBuf.length) break;
                            h2CtrlQueue.poll();
                            if (ctrl.length <= batchBuf.length - batchPos) {
                                System.arraycopy(ctrl, 0, batchBuf, batchPos, ctrl.length);
                                batchPos += ctrl.length;
                                hasUrgentTx = true;
                            }
                        }
                    }

                    while (batchBuf.length - batchPos >= 32) {
                        if (!ctrlRing.isEmpty() || !interactiveRing.isEmpty()) {
                            hasUrgentTx = true;
                        }
                        lastPackWroteReplyExpecting = false;
                        int added = packCoalescedDataFrameLocked(batchBuf, batchPos);
                        if (added <= 0) break;
                        wroteDataFrame = true;
                        if (lastPackWroteReplyExpecting) {
                            wroteReplyExpectingData = true;
                        }
                        batchPos += added;
                        // Interleave any newly arrived H2 control frames
                        while (!h2CtrlQueue.isEmpty()) {
                            byte[] ctrl = h2CtrlQueue.peek();
                            if (ctrl == null || batchPos + ctrl.length > batchBuf.length) break;
                            h2CtrlQueue.poll();
                            System.arraycopy(ctrl, 0, batchBuf, batchPos, ctrl.length);
                            batchPos += ctrl.length;
                            hasUrgentTx = true;
                        }
                    }

                    if (batchPos == 0) {
                        if (!open.get()) break;
                        if (pendingTxWindowUpdateDelta.get() > 0
                                || pendingTxConnOnlyWindowUpdateDelta.get() > 0
                                || !h2CtrlQueue.isEmpty()
                                || hasWritableDataLocked()) {
                            continue;
                        }
                        try {
                            txLock.wait();
                        } catch (InterruptedException ie) {
                            if (!open.get()) break;
                        }
                        continue;
                    }
                    moreQueuedAfterPack = !h2CtrlQueue.isEmpty()
                            || pendingTxWindowUpdateDelta.get() > 0
                            || pendingTxConnOnlyWindowUpdateDelta.get() > 0
                            || hasWritableDataLocked();
                }

                long writeStartMs = monotonicMs();
                if (wroteDataFrame && batchPos + 17 <= batchBuf.length
                        && maybePiggybackKeepalivePing(writeStartMs, lastKnownForeground)) {
                    writePingFrameInto(batchBuf, batchPos, writeStartMs);
                    batchPos += 17;
                    pingSentAtMs = writeStartMs;
                }
                writeInFlightSinceMs = writeStartMs;
                try {
                    out.write(batchBuf, 0, batchPos);
                    if (hasUrgentTx || !moreQueuedAfterPack) {
                        out.flush();
                    }
                    txBytes.addAndGet(batchPos);
                    long doneMs = monotonicMs();
                    lastTxMs = doneMs;
                    if (wroteReplyExpectingData) {
                        unrepliedTxSinceMs.compareAndSet(0L, doneMs);
                    }
                    if (firstTxAtMs.get() == 0L) {
                        firstTxAtMs.compareAndSet(0L, doneMs);
                    }
                } finally {
                    writeInFlightSinceMs = 0L;
                }
            }
        } catch (Throwable ex) {
            closeReason = "tx-error-" + ex.getClass().getSimpleName();
        } finally {
            writeInFlightSinceMs = 0L;
            releaseBuf32k(batchBuf);
            close(closeReason);
        }
    }

    /**
     * Packs as many highest-priority RFC 9484 type-0x00 IPv4 capsules as fit within one H2 DATA
     * frame (<=16 KB), available peer connection/stream send windows, and remaining {@code dst}
     * capacity. Caller must hold {@link #txLock}.
     */
    private int packCoalescedDataFrameLocked(byte[] dst, int startPos) {
        int spaceForPayload = dst.length - startPos - 9;
        if (spaceForPayload <= 0) return 0;

        int maxAllowedFrame = Math.min(TX_BATCH_BUF_BYTES - 9, peerMaxFrameSize);
        int frameCap = Math.min(spaceForPayload, maxAllowedFrame);
        long availWnd = Math.min(peerConnSendWindow, peerStreamSendWindow);
        if (availWnd <= 0L) return 0;

        int payloadStart = startPos + 9;
        int outPos = payloadStart;
        int packed = 0;
        boolean polledAny = false;

        while (true) {
            PacketRing chosen = null;
            boolean isBulk = false;
            byte[] next = ctrlRing.peek();
            if (next != null) {
                chosen = ctrlRing;
            } else {
                next = interactiveRing.peek();
                if (next != null) {
                    chosen = interactiveRing;
                } else {
                    next = bulkRing.peek();
                    if (next != null) {
                        chosen = bulkRing;
                        isBulk = true;
                    }
                }
            }
            if (chosen == null) break;

            int pktLen = chosen.peekLen();
            int capLen = 1 + quicVarintSize(pktLen) + pktLen;
            if (capLen > maxAllowedFrame) {
                // Drop inherently oversized invalid IP packet without stalling queue.
                boolean pooledDrop = chosen.peekPooled();
                byte[] dropped = chosen.poll();
                if (pooledDrop) {
                    MasqueTcpFlow.releaseTxSlab(dropped);
                }
                polledAny = true;
                continue;
            }
            if (packed + capLen > frameCap) break;

            long wndAfter = availWnd - capLen;
            if (wndAfter < 0L) break;
            if (isBulk && (!ctrlRing.isEmpty() || !interactiveRing.isEmpty()) && wndAfter < HIGH_PRIO_WINDOW_RESERVE) break;

            boolean isPooled = chosen.peekPooled();
            chosen.poll();
            polledAny = true;
            if (!lastPackWroteReplyExpecting && isReplyExpectingPacket(next, 0, pktLen)) {
                lastPackWroteReplyExpecting = true;
            }
            dst[outPos++] = 0x00; // RFC 9297/9484 DATAGRAM capsule type 0x00
            outPos += encodeQuicVarint(pktLen, dst, outPos);
            System.arraycopy(next, 0, dst, outPos, pktLen);
            if (isPooled) {
                MasqueTcpFlow.releaseTxSlab(next);
            }
            outPos += pktLen;
            packed += capLen;
            availWnd = wndAfter;
        }

        if (polledAny && txSpaceWaiters > 0) {
            txLock.notifyAll();
        }
        if (packed == 0) return 0;

        peerConnSendWindow -= packed;
        peerStreamSendWindow -= packed;
        peerWindowStalledSinceMs = 0L;
        writeH2FrameHeader(dst, startPos, packed, 0x0, 0x0, 1);
        return 9 + packed;
    }

    /** Returns false for pure TCP ACKs (no payload, no SYN/FIN) so download ACKs do not arm silence ping. */
    private static boolean isReplyExpectingPacket(byte[] pkt, int off, int len) {
        if (pkt == null || len < 20 || off < 0 || off + len > pkt.length) return true;
        int ver = (pkt[off] & 0xFF) >>> 4;
        if (ver == 4) {
            int ihl = (pkt[off] & 0x0F) * 4;
            if (ihl < 20 || len < ihl) return true;
            int proto = pkt[off + 9] & 0xFF;
            if (proto != 6) return true;
            if (len < ihl + 14) return true;
            int totalLen = ((pkt[off + 2] & 0xFF) << 8) | (pkt[off + 3] & 0xFF);
            int ipLen = (totalLen >= ihl && totalLen <= len) ? totalLen : len;
            int tcpOff = off + ihl;
            int tcpHdrLen = ((pkt[tcpOff + 12] & 0xF0) >>> 4) * 4;
            if (tcpHdrLen < 20) return true;
            int flags = pkt[tcpOff + 13] & 0xFF;
            if ((flags & 0x03) != 0) return true; // SYN or FIN expects peer reply
            int payloadLen = ipLen - ihl - tcpHdrLen;
            return payloadLen > 0;
        }
        if (ver == 6) {
            if (len < 40) return true;
            int proto = pkt[off + 6] & 0xFF;
            if (proto != 6) return true;
            if (len < 40 + 14) return true;
            int v6Pay = ((pkt[off + 4] & 0xFF) << 8) | (pkt[off + 5] & 0xFF);
            if (v6Pay <= 0) return true;
            int ipPayloadLen = (v6Pay <= len - 40) ? v6Pay : (len - 40);
            int tcpOff = off + 40;
            int tcpHdrLen = ((pkt[tcpOff + 12] & 0xF0) >>> 4) * 4;
            if (tcpHdrLen < 20) return true;
            int flags = pkt[tcpOff + 13] & 0xFF;
            if ((flags & 0x03) != 0) return true; // SYN or FIN expects peer reply
            int payloadLen = ipPayloadLen - tcpHdrLen;
            return payloadLen > 0;
        }
        return true;
    }

    private boolean hasPendingDataLocked() {
        return !ctrlRing.isEmpty() || !interactiveRing.isEmpty() || !bulkRing.isEmpty();
    }

    private boolean hasWritableDataLocked() {
        long avail = Math.min(peerConnSendWindow, peerStreamSendWindow);
        if (!ctrlRing.isEmpty()) {
            int len = ctrlRing.peekLen();
            return avail >= (1L + quicVarintSize(len) + len);
        }
        if (!interactiveRing.isEmpty()) {
            int len = interactiveRing.peekLen();
            return avail >= (1L + quicVarintSize(len) + len);
        }
        if (!bulkRing.isEmpty()) {
            int len = bulkRing.peekLen();
            long need = 1L + quicVarintSize(len) + len;
            boolean hasHighPrio = !ctrlRing.isEmpty() || !interactiveRing.isEmpty();
            return hasHighPrio ? ((avail - need) >= HIGH_PRIO_WINDOW_RESERVE) : (avail >= need);
        }
        return false;
    }

    private void rxLoop() {
        String closeReason = "rx-eof";
        try {
            while (open.get()) {
                int frameLen = readNextH2Frame();
                int type = rxHdrScratch[3] & 0xff;
                int flags = rxHdrScratch[4] & 0xff;
                int sid = ((rxHdrScratch[5] & 0x7f) << 24)
                        | ((rxHdrScratch[6] & 0xff) << 16)
                        | ((rxHdrScratch[7] & 0xff) << 8)
                        | (rxHdrScratch[8] & 0xff);

                long now = monotonicMs();
                lastRxMs = now;
                unrepliedTxSinceMs.set(0L);
                postOpenRxFrames.incrementAndGet();
                if (type == 0x6 && (flags & 0x01) != 0) {
                    long sentAt = pingSentAtMs;
                    pingSentAtMs = 0L;
                    consecutiveMissedPings.set(0);
                    long decodedTs = decodePingPayloadTs(rxPayloadScratch, frameLen);
                    if (decodedTs > 0L && now >= decodedTs) {
                        lastPingRttMs = now - decodedTs;
                    } else if (sentAt > 0L && now >= sentAt) {
                        lastPingRttMs = now - sentAt;
                    }
                    pingAckCount.incrementAndGet();
                    lastPingAckMs = now;
                    if (pingWaiters.get() > 0) {
                        synchronized (pingWaitLock) {
                            pingWaitLock.notifyAll();
                        }
                    }
                    continue;
                } else {
                    // ANY inbound H2 frame proves the carrier is alive and resets PING timeout!
                    pingSentAtMs = 0L;
                    consecutiveMissedPings.set(0);
                }

                switch (type) {
                    case 0x0: // DATA
                        if (sid != 1) {
                            if (frameLen > 0) {
                                enqueueConnOnlyWindowUpdate(frameLen);
                            }
                            break;
                        }
                        String dataErr = handleInboundDataFrame(flags, rxPayloadScratch, frameLen, now);
                        if (dataErr != null) {
                            closeReason = dataErr;
                            return;
                        }
                        if ((flags & 0x01) != 0) {
                            closeReason = "h2-end-stream";
                            return;
                        }
                        break;
                    case 0x4: // SETTINGS
                        if ((flags & 0x01) == 0) {
                            applyPeerSettings(rxPayloadScratch, frameLen);
                            enqueueH2ControlFrame(0x4, 0x01, 0, null, 0, 0);
                        }
                        break;
                    case 0x6: // PING (non-ACK)
                        if (frameLen == 8) {
                            enqueueH2ControlFrame(0x6, 0x01, 0, rxPayloadScratch, 0, 8);
                        }
                        break;
                    case 0x8: // WINDOW_UPDATE
                        if (frameLen >= 4) {
                            int inc = readUint31Be(rxPayloadScratch, 0);
                            applyPeerWindowUpdate(sid, inc);
                        }
                        break;
                    case 0x3: // RST_STREAM
                        if (sid == 1) {
                            long err = (frameLen >= 4) ? readUint32Be(rxPayloadScratch, 0) : -1L;
                            closeReason = "h2-rst-stream-" + err;
                            return;
                        }
                        break;
                    case 0x7: // GOAWAY
                        long goawayErr = (frameLen >= 8) ? readUint32Be(rxPayloadScratch, 4) : -1L;
                        closeReason = "h2-goaway-" + goawayErr;
                        return;
                    default:
                        break;
                }
            }
        } catch (EOFException eof) {
            closeReason = "rx-eof";
        } catch (Throwable ex) {
            closeReason = "rx-error-" + ex.getClass().getSimpleName();
        } finally {
            releaseBuf32k(rxPayloadScratch);
            rxPayloadScratch = null;
            releaseBuf32k(capsuleBuf);
            capsuleBuf = null;
            close(closeReason);
        }
    }

    private int readNextH2Frame() throws IOException {
        readExact(in, rxHdrScratch, 0, 9);
        int len = ((rxHdrScratch[0] & 0xff) << 16)
                | ((rxHdrScratch[1] & 0xff) << 8)
                | (rxHdrScratch[2] & 0xff);
        if (len < 0 || len > MAX_INBOUND_H2_FRAME_PAYLOAD) {
            throw new IOException("H2 frame length out of bounds: " + len);
        }
        if (len == 0) {
            return 0;
        }
        if (rxPayloadScratch.length < len) {
            int nextCap = Math.min(MAX_INBOUND_H2_FRAME_PAYLOAD,
                    Math.max(len, rxPayloadScratch.length * 2));
            rxPayloadScratch = new byte[nextCap];
        }
        readExact(in, rxPayloadScratch, 0, len);
        return len;
    }

    private String handleInboundDataFrame(int flags, byte[] payload, int frameLen, long nowMs) throws IOException {
        if (frameLen == 0) return null;
        rxBytes.addAndGet(frameLen);
        if (pingWaiters.get() > 0) {
            synchronized (pingWaitLock) {
                pingWaitLock.notifyAll();
            }
        }

        int dataOff = 0;
        int dataLen = frameLen;
        if ((flags & 0x08) != 0) { // PADDED
            int padLen = payload[0] & 0xff;
            dataOff = 1;
            dataLen = frameLen - 1 - padLen;
            if (dataLen < 0) {
                return "h2-bad-padding";
            }
        }

        // RFC 7540 Section 6.9.1: flow-control window accounts for full DATA frame payload incl. padding.
        // Defer TX wakeup until drainCapsules() batch-end so WINDOW_UPDATE piggybacks on TCP ACKs.
        boolean queuedCredit = false;
        pendingRxCredit += frameLen;
        if (pendingRxCredit >= H2_RX_CREDIT_BATCH) {
            int credit = pendingRxCredit;
            pendingRxCredit = 0;
            enqueueWindowUpdate(credit, dataLen > 0);
            queuedCredit = (dataLen > 0);
        }

        if (dataLen > 0) {
            appendCapsuleBytes(payload, dataOff, dataLen);
            if (!drainCapsules(nowMs, queuedCredit)) {
                return "h2-bad-capsule-len";
            }
        }
        return null;
    }

    private void appendCapsuleBytes(byte[] src, int off, int len) throws IOException {
        if (capsuleLen == 0) {
            capsuleOff = 0;
        }
        if (capsuleOff + capsuleLen + len > capsuleBuf.length) {
            if (capsuleLen + len <= capsuleBuf.length) {
                if (capsuleLen > 0 && capsuleOff > 0) {
                    System.arraycopy(capsuleBuf, capsuleOff, capsuleBuf, 0, capsuleLen);
                }
                capsuleOff = 0;
            } else {
                if (capsuleLen + len > MAX_CAPSULE_BUF_BYTES) {
                    throw new IOException("MASQUE capsule buffer exceeded cap (" + MAX_CAPSULE_BUF_BYTES + ")");
                }
                int newCap = Math.min(MAX_CAPSULE_BUF_BYTES,
                        Math.max(capsuleBuf.length * 2, capsuleLen + len + 4096));
                byte[] grown = new byte[newCap];
                if (capsuleLen > 0) {
                    System.arraycopy(capsuleBuf, capsuleOff, grown, 0, capsuleLen);
                }
                capsuleBuf = grown;
                capsuleOff = 0;
            }
        }
        System.arraycopy(src, off, capsuleBuf, capsuleOff + capsuleLen, len);
        capsuleLen += len;
    }

    /**
     * Parses RFC 9297/9484 capsules from {@link #capsuleBuf} with zero per-packet buffer copy,
     * ALWAYS parsing capsule type {@code 0x00} (DATAGRAM) FIRST before any legacy bare-IPv4 check.
     * Flushes batch-end ACKs and TX once after draining all complete capsules in the DATA frame.
     */
    private boolean drainCapsules(long nowMs, boolean hasPendingCreditWake) {
        rxInBatch = true;
        rxBatchEnqueuedTx = hasPendingCreditWake;
        boolean desynced = false;
        try {
            while (capsuleLen >= 2) {
                byte[] buf = capsuleBuf;
                int off = capsuleOff;
                int avail = capsuleLen;
                int first = buf[off] & 0xff;

                // 1. Standard RFC 9297/9484 DATAGRAM capsule (type 0x00) strictly FIRST!
                if (first == 0x00) {
                    if (!readQuicVarint(buf, off + 1, off + avail, rxVarintScratch1)) break;
                    long capLenL = rxVarintScratch1[0];
                    int hdrLen = 1 + (int) rxVarintScratch1[1];
                    if (capLenL < 0L || capLenL > 65_535L) {
                        capsuleOff = 0;
                        capsuleLen = 0;
                        desynced = true;
                        return false;
                    }
                    int total = hdrLen + (int) capLenL;
                    if (avail < total) break;
                    seenFramedCapsule = true;
                    int pktOff = off + hdrLen;
                    int pktLen = (int) capLenL;
                    capsuleOff = off + total;
                    capsuleLen = avail - total;
                    if (pktLen >= 20) {
                        payloadRxBytes.addAndGet(pktLen);
                        lastPayloadRxMs = nowMs;
                        if (handler != null) {
                            handler.onInboundIpPacket(this, buf, pktOff, pktLen);
                        }
                    }
                    continue;
                }

                // 2. Legacy bare-IPv4 fallback ONLY if no RFC 9297 framed capsule was ever seen AND
                //    strict IPv4 IHL + length + protocol + header checksum match.
                if (!seenFramedCapsule && looksLikeBareIpv4Packet(buf, off, avail)) {
                    int total = ((buf[off + 2] & 0xff) << 8) | (buf[off + 3] & 0xff);
                    if (avail < total) break;
                    capsuleOff = off + total;
                    capsuleLen = avail - total;
                    payloadRxBytes.addAndGet(total);
                    lastPayloadRxMs = nowMs;
                    if (handler != null) {
                        handler.onInboundIpPacket(this, buf, off, total);
                    }
                    continue;
                }

                // 3. General RFC 9297 QUIC varint capsule (including 2-byte types 0x40..0x7F)
                if (!readQuicVarint(buf, off, off + avail, rxVarintScratch1)) break;
                long capType = rxVarintScratch1[0];
                int typeLen = (int) rxVarintScratch1[1];
                if (!readQuicVarint(buf, off + typeLen, off + avail, rxVarintScratch2)) break;
                int hdrLen = typeLen + (int) rxVarintScratch2[1];
                long capLenL = rxVarintScratch2[0];
                if (capLenL < 0L || capLenL > 65_535L) {
                    capsuleOff = 0;
                    capsuleLen = 0;
                    desynced = true;
                    return false;
                }
                int total = hdrLen + (int) capLenL;
                if (avail < total) break;
                seenFramedCapsule = true;
                int pktOff = off + hdrLen;
                int pktLen = (int) capLenL;
                capsuleOff = off + total;
                capsuleLen = avail - total;
                if (capType == 0L && pktLen >= 20) {
                    payloadRxBytes.addAndGet(pktLen);
                    lastPayloadRxMs = nowMs;
                    if (handler != null) {
                        handler.onInboundIpPacket(this, buf, pktOff, pktLen);
                    }
                }
            }

            if (capsuleLen == 0) {
                capsuleOff = 0;
                if (capsuleBuf.length > 262_144) {
                    capsuleBuf = rentBuf32k();
                }
            } else if (capsuleOff > 0 && capsuleOff >= (capsuleBuf.length >>> 1)) {
                System.arraycopy(capsuleBuf, capsuleOff, capsuleBuf, 0, capsuleLen);
                capsuleOff = 0;
            }
            return true;
        } finally {
            rxInBatch = false;
            if (!desynced) {
                if (handler != null) {
                    try {
                        handler.onInboundBatchEnd(this);
                    } catch (Throwable ignored) {}
                }
                if (rxBatchEnqueuedTx) {
                    rxBatchEnqueuedTx = false;
                    signalTx();
                }
            } else {
                rxBatchEnqueuedTx = false;
            }
        }
    }

    private void applyPeerSettings(byte[] payload, int len) {
        if (payload == null || len < 6) return;
        synchronized (txLock) {
            for (int i = 0; i + 6 <= len; i += 6) {
                int id = ((payload[i] & 0xff) << 8) | (payload[i + 1] & 0xff);
                long val = readUint32Be(payload, i + 2);
                if (id == 0x4) { // SETTINGS_INITIAL_WINDOW_SIZE
                    if (val <= 0x7fffffffL) {
                        long delta = val - peerInitialStreamWindow;
                        peerInitialStreamWindow = val;
                        peerStreamSendWindow = Math.min(0x7fffffffL, peerStreamSendWindow + delta);
                        if (hasWritableDataLocked()) {
                            peerWindowStalledSinceMs = 0L;
                        }
                        txLock.notifyAll();
                    }
                } else if (id == 0x5) { // SETTINGS_MAX_FRAME_SIZE
                    if (val >= 16_384L && val <= 16_777_215L) {
                        peerMaxFrameSize = (int) Math.min(val, 65_536L);
                    }
                }
            }
        }
    }

    private void applyPeerWindowUpdate(int sid, int inc) {
        if (inc <= 0) return;
        synchronized (txLock) {
            if (sid == 0) {
                peerConnSendWindow = Math.min(0x7fffffffL, peerConnSendWindow + inc);
            } else if (sid == 1) {
                peerStreamSendWindow = Math.min(0x7fffffffL, peerStreamSendWindow + inc);
            }
            if (hasWritableDataLocked()) {
                peerWindowStalledSinceMs = 0L;
            }
            txLock.notifyAll();
        }
    }

    private static void readExact(InputStream in, byte[] dst, int off, int len) throws IOException {
        int pos = 0;
        while (pos < len) {
            int n = in.read(dst, off + pos, len - pos);
            if (n < 0) {
                throw new EOFException("EOF reading H2 stream (got " + pos + "/" + len + "B)");
            }
            pos += n;
        }
    }

    private static boolean looksLikeBareIpv4Packet(byte[] buf, int off, int len) {
        if (buf == null || len < 20) return false;
        if (((buf[off] >>> 4) & 0x0f) != 4) return false;
        int ihl = (buf[off] & 0x0f) * 4;
        if (ihl < 20 || ihl > 60 || len < ihl) return false;
        int total = ((buf[off + 2] & 0xff) << 8) | (buf[off + 3] & 0xff);
        if (total < ihl || total > 1500) return false;
        int proto = buf[off + 9] & 0xff;
        if (proto != 6 && proto != 17 && proto != 1) return false;
        return ipv4HeaderChecksum(buf, off, ihl) == 0;
    }

    private static int ipv4HeaderChecksum(byte[] buf, int off, int len) {
        long sum = 0L;
        for (int i = 0; i + 1 < len; i += 2) {
            sum += ((buf[off + i] & 0xff) << 8) | (buf[off + i + 1] & 0xff);
        }
        if ((len & 1) != 0) {
            sum += (buf[off + len - 1] & 0xff) << 8;
        }
        while ((sum >>> 16) != 0L) {
            sum = (sum & 0xffffL) + (sum >>> 16);
        }
        return (int) (~sum & 0xffffL);
    }

    private static byte[] encodePingPayload(long tsMs) {
        long t = Math.max(0L, tsMs);
        return new byte[]{
                PING_MAGIC_0,
                PING_MAGIC_1,
                (byte) ((t >>> 40) & 0xffL),
                (byte) ((t >>> 32) & 0xffL),
                (byte) ((t >>> 24) & 0xffL),
                (byte) ((t >>> 16) & 0xffL),
                (byte) ((t >>> 8) & 0xffL),
                (byte) (t & 0xffL)
        };
    }

    private static long decodePingPayloadTs(byte[] buf, int len) {
        if (buf == null || len != 8) return -1L;
        if (buf[0] != PING_MAGIC_0 || buf[1] != PING_MAGIC_1) return -1L;
        return ((long) (buf[2] & 0xff) << 40)
                | ((long) (buf[3] & 0xff) << 32)
                | ((long) (buf[4] & 0xff) << 24)
                | ((long) (buf[5] & 0xff) << 16)
                | ((long) (buf[6] & 0xff) << 8)
                | (buf[7] & 0xffL);
    }

    private static int quicVarintSize(int v) {
        if (v < 64) return 1;
        if (v < 16_384) return 2;
        if (v < 1_073_741_824) return 4;
        return 8;
    }

    private static int encodeQuicVarint(int v, byte[] dst, int off) {
        if (v < 64) {
            dst[off] = (byte) v;
            return 1;
        }
        if (v < 16_384) {
            dst[off] = (byte) ((v >>> 8) | 0x40);
            dst[off + 1] = (byte) (v & 0xff);
            return 2;
        }
        dst[off] = (byte) ((v >>> 24) | 0x80);
        dst[off + 1] = (byte) ((v >>> 16) & 0xff);
        dst[off + 2] = (byte) ((v >>> 8) & 0xff);
        dst[off + 3] = (byte) (v & 0xff);
        return 4;
    }

    private static boolean readQuicVarint(byte[] b, int off, int end, long[] out) {
        if (off >= end) return false;
        int prefix = (b[off] & 0xff) >>> 6;
        int size = 1 << prefix;
        if (off + size > end) return false;
        long v = b[off] & 0x3f;
        for (int i = 1; i < size; i++) {
            v = (v << 8) | (b[off + i] & 0xffL);
        }
        out[0] = v;
        out[1] = size;
        return true;
    }

    private static void writeH2FrameHeader(byte[] dst, int off, int len, int type, int flags, int sid) {
        dst[off] = (byte) ((len >>> 16) & 0xff);
        dst[off + 1] = (byte) ((len >>> 8) & 0xff);
        dst[off + 2] = (byte) (len & 0xff);
        dst[off + 3] = (byte) (type & 0xff);
        dst[off + 4] = (byte) (flags & 0xff);
        dst[off + 5] = (byte) ((sid >>> 24) & 0x7f);
        dst[off + 6] = (byte) ((sid >>> 16) & 0xff);
        dst[off + 7] = (byte) ((sid >>> 8) & 0xff);
        dst[off + 8] = (byte) (sid & 0xff);
    }

    private static byte[] buildSingleH2Frame(int type, int flags, int sid, byte[] payload, int off, int len) {
        int payLen = (payload != null && len > 0) ? len : 0;
        byte[] frame = new byte[9 + payLen];
        writeH2FrameHeader(frame, 0, payLen, type, flags, sid);
        if (payLen > 0) {
            System.arraycopy(payload, off, frame, 9, payLen);
        }
        return frame;
    }

    private static void appendH2Frame(ByteArrayOutputStream out, int type, int flags, int sid,
                                      byte[] payload, int off, int len) {
        byte[] hdr = new byte[9];
        writeH2FrameHeader(hdr, 0, len, type, flags, sid);
        out.write(hdr, 0, 9);
        if (len > 0 && payload != null) {
            out.write(payload, off, len);
        }
    }

    private static void putH2Setting(byte[] dst, int off, int id, int val) {
        dst[off] = (byte) ((id >>> 8) & 0xff);
        dst[off + 1] = (byte) (id & 0xff);
        putUint32Be(dst, off + 2, val);
    }

    private static void putUint32Be(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 24) & 0xff);
        dst[off + 1] = (byte) ((v >>> 16) & 0xff);
        dst[off + 2] = (byte) ((v >>> 8) & 0xff);
        dst[off + 3] = (byte) (v & 0xff);
    }

    private static int readUint31Be(byte[] src, int off) {
        return ((src[off] & 0x7f) << 24)
                | ((src[off + 1] & 0xff) << 16)
                | ((src[off + 2] & 0xff) << 8)
                | (src[off + 3] & 0xff);
    }

    private static long readUint32Be(byte[] src, int off) {
        return ((long) (src[off] & 0xff) << 24)
                | ((long) (src[off + 1] & 0xff) << 16)
                | ((long) (src[off + 2] & 0xff) << 8)
                | (src[off + 3] & 0xffL);
    }

    private static void writeHpackLiteral(ByteArrayOutputStream out, String name, String value) {
        byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
        byte[] vb = value.getBytes(StandardCharsets.US_ASCII);
        out.write(0x00); // Literal Header Field without Indexing - New Name
        writeHpackInt(out, nb.length, 7, 0);
        out.write(nb, 0, nb.length);
        writeHpackInt(out, vb.length, 7, 0);
        out.write(vb, 0, vb.length);
    }

    private static void writeHpackInt(ByteArrayOutputStream out, int val, int prefixBits, int prefixFlags) {
        int max = (1 << prefixBits) - 1;
        if (val < max) {
            out.write(prefixFlags | val);
            return;
        }
        out.write(prefixFlags | max);
        val -= max;
        while (val >= 128) {
            out.write((val & 0x7f) | 0x80);
            val >>>= 7;
        }
        out.write(val);
    }

    private static int decodeHeadersBlockStatus(int flags, byte[] raw) {
        if (raw == null || raw.length == 0) return 0;
        int off = 0;
        int end = raw.length;
        if ((flags & 0x08) != 0) { // PADDED
            if (off >= end) return 0;
            int padLen = raw[off++] & 0xff;
            end -= padLen;
            if (end < off) return 0;
        }
        if ((flags & 0x20) != 0) { // PRIORITY
            off += 5;
            if (off > end) return 0;
        }
        return parseHpackStatusCode(raw, off, end);
    }

    static int parseHpackStatusCode(byte[] block, int start, int end) {
        int[] pos = new int[]{start};
        while (pos[0] < end) {
            int b = block[pos[0]] & 0xff;
            if ((b & 0x80) != 0) { // Indexed Header Field
                int idx = readHpackInt(block, pos, end, 7);
                if (idx == 8) return 200;
                if (idx == 9) return 204;
                if (idx == 10) return 206;
                if (idx == 11) return 304;
                if (idx == 12) return 400;
                if (idx == 13) return 404;
                if (idx == 14) return 500;
            } else if ((b & 0xe0) == 0x20) { // Dynamic Table Size Update
                readHpackInt(block, pos, end, 5);
            } else {
                int namePrefix = (b & 0x40) != 0 ? 6 : 4;
                int nameIdx = readHpackInt(block, pos, end, namePrefix);
                String name = null;
                if (nameIdx == 0) {
                    if (pos[0] >= end) break;
                    boolean nHuff = (block[pos[0]] & 0x80) != 0;
                    int nLen = readHpackInt(block, pos, end, 7);
                    if (nLen < 0 || pos[0] + nLen > end) break;
                    if (!nHuff) {
                        name = new String(block, pos[0], nLen, StandardCharsets.US_ASCII);
                    }
                    pos[0] += nLen;
                }
                if (pos[0] >= end) break;
                boolean vHuff = (block[pos[0]] & 0x80) != 0;
                int vLen = readHpackInt(block, pos, end, 7);
                if (vLen < 0 || pos[0] + vLen > end) break;
                boolean isStatus = (nameIdx >= 8 && nameIdx <= 14) || ":status".equals(name);
                if (isStatus) {
                    String val = vHuff
                            ? decodeHpackHuffmanDigits(block, pos[0], vLen)
                            : new String(block, pos[0], vLen, StandardCharsets.US_ASCII);
                    int parsed = parsePositiveInt(val);
                    if (parsed > 0) return parsed;
                }
                pos[0] += vLen;
            }
        }
        return 0;
    }

    private static int readHpackInt(byte[] buf, int[] pos, int end, int prefixBits) {
        if (pos[0] >= end) return -1;
        int max = (1 << prefixBits) - 1;
        int val = buf[pos[0]++] & max;
        if (val < max) return val;
        int shift = 0;
        while (pos[0] < end && shift <= 28) {
            int b = buf[pos[0]++] & 0xff;
            val += (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return val;
            shift += 7;
        }
        return val;
    }

    /** Decodes RFC 7541 Appendix B Huffman-encoded ASCII decimal digits ({@code '0'..'9'}). */
    private static String decodeHpackHuffmanDigits(byte[] buf, int off, int len) {
        StringBuilder sb = new StringBuilder(4);
        int bitBuf = 0;
        int bitCount = 0;
        for (int i = 0; i < len; i++) {
            bitBuf = (bitBuf << 8) | (buf[off + i] & 0xff);
            bitCount += 8;
            while (bitCount >= 5) {
                int top5 = (bitBuf >>> (bitCount - 5)) & 0x1f;
                if (top5 <= 0x02) {
                    sb.append((char) ('0' + top5));
                    bitCount -= 5;
                } else if (bitCount >= 6) {
                    int top6 = (bitBuf >>> (bitCount - 6)) & 0x3f;
                    if (top6 >= 0x18 && top6 <= 0x1e) {
                        sb.append((char) ('3' + (top6 - 0x18)));
                        bitCount -= 6;
                    } else if (top6 == 0x3f && i == len - 1) {
                        // Trailing EOS 1-bit padding
                        bitCount = 0;
                        break;
                    } else {
                        return null;
                    }
                } else {
                    break;
                }
            }
        }
        if (bitCount > 0) {
            int mask = (1 << bitCount) - 1;
            if ((bitBuf & mask) != mask) return null;
        }
        return sb.toString();
    }

    private static int parsePositiveInt(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 ? v : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static long normalizeDeadlineNs(long deadlineNs, long defaultMs) {
        return deadlineNs > 0L
                ? deadlineNs
                : (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(defaultMs));
    }

    private static long resolveSharedClockOriginMs() {
        try {
            Class<?> tcpFlow = Class.forName("org.colgram.core.net.MasqueTcpFlow");
            Field f = tcpFlow.getDeclaredField("MONOTONIC_ORIGIN_MS");
            f.setAccessible(true);
            return f.getLong(null);
        } catch (Throwable ignored) {
            return System.nanoTime() / 1_000_000L;
        }
    }

    /** Monotonic millisecond clock aligned with {@code MasqueTcpFlow.NetPacketCodec.nowMs()}. */
    public static long monotonicMs() {
        return (System.nanoTime() / 1_000_000L) - CLOCK_ORIGIN_MS + 1_000L;
    }

    /** Fixed-capacity power-of-two ring buffer for zero-node-allocation TX packet queuing. */
    private static final class PacketRing {
        private final byte[][] items;
        private final int[] lengths;
        private final boolean[] pooled;
        private final int mask;
        private int head = 0;
        private int tail = 0;
        private int count = 0;

        PacketRing(int powerOfTwoCapacity) {
            this.items = new byte[powerOfTwoCapacity][];
            this.lengths = new int[powerOfTwoCapacity];
            this.pooled = new boolean[powerOfTwoCapacity];
            this.mask = powerOfTwoCapacity - 1;
        }

        boolean isEmpty() {
            return count == 0;
        }

        boolean isFull() {
            return count >= items.length;
        }

        boolean offer(byte[] pkt, int len, boolean isPooled) {
            if (count >= items.length) return false;
            items[tail] = pkt;
            lengths[tail] = len;
            pooled[tail] = isPooled;
            tail = (tail + 1) & mask;
            count++;
            return true;
        }

        byte[] peek() {
            return count > 0 ? items[head] : null;
        }

        int peekLen() {
            return count > 0 ? lengths[head] : 0;
        }

        boolean peekPooled() {
            return count > 0 && pooled[head];
        }

        byte[] poll() {
            if (count == 0) return null;
            byte[] pkt = items[head];
            items[head] = null;
            lengths[head] = 0;
            pooled[head] = false;
            head = (head + 1) & mask;
            count--;
            return pkt;
        }

        void clear() {
            while (count > 0) {
                byte[] pkt = items[head];
                boolean isPooled = pooled[head];
                items[head] = null;
                lengths[head] = 0;
                pooled[head] = false;
                head = (head + 1) & mask;
                count--;
                if (isPooled && pkt != null) {
                    MasqueTcpFlow.releaseTxSlab(pkt);
                }
            }
            head = 0;
            tail = 0;
        }
    }
}
