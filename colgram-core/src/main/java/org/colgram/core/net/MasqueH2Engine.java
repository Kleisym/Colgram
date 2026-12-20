package org.colgram.core.net;

import android.content.Context;

import org.colgram.core.ColgramTelegramDcAddresses;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single-owner NetPulse-Mobile V2 engine for WARP MASQUE H2 ({@code cf-connect-ip}, RFC 9484).
 *
 * <p>Architecture invariants:
 * <ul>
 *   <li>One permanent loopback SOCKS5 server on {@code 127.0.0.1:9876} (bound once, never rebound
 *       on reconnect or edge rotation).</li>
 *   <li>One state machine ({@link State}), one adaptive maintenance timer, zero competing watchdogs,
 *       zero protocol swapping, zero scraped proxy roulette.</li>
 *   <li>One {@link MasqueIdentityStore.Identity} shared across a 2-slot striped carrier pool:
 *       Slot 0 (Interactive: Main-DC, Push, DNS, UDP, BotAPI) eager on start; Slot 1 (Bulk:
 *       Media-DC, large downloads) lazy on first bulk flow and closed after 180 s idle.</li>
 *   <li>Single scalar {@code lastCarrierFailMs} (4 s cooldown, cleared immediately on carrier open).</li>
 * </ul>
 */
public final class MasqueH2Engine {

    public enum State { STOPPED, CONNECTING, CONNECTED, OFFLINE, UNREACHABLE }

    public static final int DEFAULT_LOCAL_PORT = 9876;

    private static final int SERVER_BACKLOG = 128;
    private static final int MAX_WORKERS = 64;
    private static final int WORKER_QUEUE_CAP = 256;
    private static final long WORKER_IDLE_TIMEOUT_S = 30L;
    private static final int MAX_DIAL_WORKERS = 12;
    private static final long ENROL_BUDGET_MS = 8_000L;
    private static final int EDGE_DIAL_TIMEOUT_MS = 5_000;
    private static final int PER_MODE_DIAL_CAP_MS = 1_800;
    private static final long[] RACE_STAGGER_MS = {0L, 120L};
    private static final long[] BACKOFF_FG_MS = {2_000L, 4_000L, 8_000L, 15_000L, 30_000L};
    private static final long[] BACKOFF_BG_MS = {5_000L, 15_000L, 30_000L, 45_000L, 60_000L};
    private static final long CARRIER_FAIL_COOLDOWN_MS = 2_000L;
    private static final long VERIFIED_CARRIER_MIN_LIFE_MS = 5_000L;
    private static final long NETWORK_SWAP_DEBOUNCE_MS = 600L;
    private static final long BULK_CARRIER_IDLE_CLOSE_MS = 180_000L;
    private static final long WAKE_PING_QUIET_MS = 5_000L;
    private static final long FAST_TIMER_MS = 75L;
    private static final long ACTIVE_QUIET_TIMER_MS = 1_000L;
    private static final long FLOW_HANDSHAKE_TIMEOUT_MS = 4_000L;
    private static final long CARRIER_WAIT_TIMEOUT_MS = 4_500L;
    private static final long V6_UPGRADE_BACKOFF_MS = 30_000L;
    private static final long PIN_MISMATCH_NEG_CACHE_TTL_MS = 8L * 60_000L;
    private static final int DEFAULT_TUNNEL_IPV4 = 0xAC100002; // 172.16.0.2

    private static final String STATUS_CONNECTING = "\u041f\u043e\u0434\u043a\u043b\u044e\u0447\u0435\u043d\u0438\u0435 \u043a WARP MASQUE\u2026";
    private static final String STATUS_OFFLINE = "\u041d\u0435\u0442 \u0441\u0435\u0442\u0438";
    private static final String STATUS_UNREACHABLE = "\u0421\u0435\u0440\u0432\u0435\u0440 WARP \u043d\u0435\u0434\u043e\u0441\u0442\u0443\u043f\u0435\u043d";
    private static final String STATUS_STOPPED = "\u041e\u0441\u0442\u0430\u043d\u043e\u0432\u043b\u0435\u043d\u043e";

    private static final MasqueH2Engine INSTANCE = new MasqueH2Engine();

    private final Object stateLock = new Object();
    private final Object carrierReadyLock = new Object();
    private final ConcurrentHashMap<MasqueTcpFlow.FlowKey, MasqueTcpFlow> tcpFlows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> edgePinMismatchUntilMs = new ConcurrentHashMap<>();
    private final ThreadLocal<FlowKeyScratch> flowKeyScratch = ThreadLocal.withInitial(FlowKeyScratch::new);
    private final AtomicInteger nextEphemeralPort = new AtomicInteger(49_152);
    private final AtomicLong bytesToTarget = new AtomicLong(0L);
    private final AtomicLong bytesFromTarget = new AtomicLong(0L);
    private final AtomicLong relayedConnections = new AtomicLong(0L);
    private final AtomicLong timerGen = new AtomicLong(0L);
    private final AtomicLong swapGen = new AtomicLong(0L);

    private volatile Context appContext;
    private volatile boolean running;
    private volatile boolean bound;
    private volatile int boundPort;
    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile ScheduledExecutorService timer;
    private volatile ThreadPoolExecutor txWorkers;
    private volatile ThreadPoolExecutor rxWorkers;
    private volatile ThreadPoolExecutor dialWorkers;

    private volatile State state = State.STOPPED;
    private volatile boolean online = true;
    private volatile boolean cellular;
    private volatile boolean foreground = true;
    private volatile boolean screenOn = true;
    private volatile boolean suspendedForWarpTun;

    private volatile MasqueIdentityStore.Identity identity;
    private volatile long lastV6UpgradeAttemptMs;
    private final AtomicBoolean v6UpgradeInFlight = new AtomicBoolean(false);
    private volatile MasqueIdentityStore.ProtectSocket socketProtector;
    private volatile String customEdgeHost = "";
    private volatile int customEdgePort = 443;

    private volatile MasqueH2Carrier slot0;
    private volatile MasqueH2Carrier slot1;
    private boolean slot0DialInFlight;
    private boolean slot1DialInFlight;
    private int edgeCursor;
    private long slot1LastActivityMs;
    private long lastCarrierFailMs;
    private int reconnectStep;
    private volatile long nextReconnectAtMs;
    private long dialEpoch;
    private ScheduledFuture<?> timerFuture;
    private volatile long timerNextFireAtMs;
    private ScheduledFuture<?> pendingSwapFuture;
    private volatile String activeEdgeIp = "";
    private volatile String lastWorkingEdgeIp = "";
    private volatile MasqueTlsDialer.TlsMode lastWorkingTlsMode = MasqueTlsDialer.TlsMode.NO_SNI;
    private volatile boolean slot0HealthVerified;
    private volatile boolean slot1HealthVerified;
    private volatile boolean verifiedTlsModeLocked;
    private volatile MasqueTlsDialer.TlsMode lastZeroRxTlsMode;

    private final MasqueH2Carrier.PacketHandler packetHandler = new EnginePacketHandler();
    private final MasqueTcpFlow.FlowListener flowListener = new EngineFlowListener();

    private MasqueH2Engine() {}

    public static MasqueH2Engine getInstance() {
        return INSTANCE;
    }

    public static synchronized boolean start(Context ctx) {
        return INSTANCE.startInternal(ctx, DEFAULT_LOCAL_PORT);
    }

    public static synchronized boolean start(Context ctx, int preferredPort) {
        return INSTANCE.startInternal(ctx, preferredPort);
    }

    public static synchronized void stop() {
        INSTANCE.stopInternal();
    }

    public static boolean isRunning() {
        return INSTANCE.running;
    }

    public static boolean isBound() {
        return INSTANCE.bound && INSTANCE.running;
    }

    public static int activePort() {
        return (INSTANCE.bound && INSTANCE.running) ? INSTANCE.boundPort : 0;
    }

    public static State getState() {
        return INSTANCE.state;
    }

    public static boolean isConnected() {
        MasqueH2Carrier c0 = INSTANCE.slot0;
        MasqueH2Carrier c1 = INSTANCE.slot1;
        return (c0 != null && c0.isOpen()) || (c1 != null && c1.isOpen());
    }

    public static long bytesToTarget() {
        return INSTANCE.bytesToTarget.get();
    }

    public static long bytesFromTarget() {
        return INSTANCE.bytesFromTarget.get();
    }

    public static long relayedConnections() {
        return INSTANCE.relayedConnections.get();
    }

    public static int getActiveSessionCount() {
        return INSTANCE.tcpFlows.size() + MasqueUdpSession.getActiveRelayCount();
    }

    public static long getLastRttMs() {
        MasqueH2Carrier c0 = INSTANCE.slot0;
        if (c0 != null && c0.isOpen()) {
            long rtt = c0.getLastPingRttMs();
            if (rtt > 0L) return rtt;
        }
        MasqueH2Carrier c1 = INSTANCE.slot1;
        if (c1 != null && c1.isOpen()) {
            long rtt = c1.getLastPingRttMs();
            if (rtt > 0L) return rtt;
        }
        return 0L;
    }

    public static String getActiveEdgeIp() {
        MasqueH2Carrier c0 = INSTANCE.slot0;
        if (c0 != null && c0.isOpen()) {
            String edge = c0.getEdgeIp();
            if (edge != null && !edge.isEmpty()) return edge;
        }
        MasqueH2Carrier c1 = INSTANCE.slot1;
        if (c1 != null && c1.isOpen()) {
            String edge = c1.getEdgeIp();
            if (edge != null && !edge.isEmpty()) return edge;
        }
        return INSTANCE.activeEdgeIp;
    }

    public static String unifiedUserStatus() {
        return INSTANCE.formatStatus();
    }

    public static String getLiveModeLabel() {
        return INSTANCE.formatStatus();
    }

    public static void onNetworkChanged(boolean online, boolean cellular, boolean networkHandleChanged) {
        INSTANCE.handleNetworkChanged(online, cellular, networkHandleChanged);
    }

    public static void onForeground() {
        INSTANCE.handleForeground();
    }

    public static void onBackground() {
        INSTANCE.handleBackground();
    }

    public static void onScreenStateChanged(boolean screenOn) {
        INSTANCE.handleScreenStateChanged(screenOn);
    }

    public static void onWakePulse() {
        INSTANCE.handleWakePulse();
    }

    public static void setCustomEdgeEndpoint(String hostPort) {
        INSTANCE.updateCustomEdgeEndpoint(hostPort);
    }

    public static void setSocketProtector(MasqueIdentityStore.ProtectSocket protector) {
        INSTANCE.socketProtector = protector;
    }

    public static void setSuspendedForWarpTun(boolean suspended) {
        INSTANCE.handleSuspendedForWarpTun(suspended);
    }

    public static boolean isSuspendedForWarpTun() {
        return INSTANCE.suspendedForWarpTun;
    }

    public static MasqueH2Carrier.PacketHandler getPacketHandler() {
        return INSTANCE.packetHandler;
    }

    public static void resetStateForTest() {
        INSTANCE.resetInternalForTest();
    }

    public static void injectCarrierForTest(int slot, MasqueH2Carrier carrier) {
        INSTANCE.injectCarrierInternalForTest(slot, carrier);
    }

    public static void injectIdentityForTest(MasqueIdentityStore.Identity id) {
        INSTANCE.identity = id;
        if (id != null) {
            MasqueUdpSession.setDefaultTunnelIpv4(id.tunnelIpv4());
        }
    }

    private boolean startInternal(Context ctx, int preferredPort) {
        if (ctx != null) {
            try {
                Context app = ctx.getApplicationContext();
                this.appContext = app != null ? app : ctx;
            } catch (Throwable ignored) {
                this.appContext = ctx;
            }
        }
        if (running && bound) {
            if (!suspendedForWarpTun) {
                triggerSlot0DialIfNeeded(false);
            }
            return true;
        }

        ServerSocket ss = bindLoopbackOnce(preferredPort);
        if (ss == null) {
            return false;
        }

        ThreadPoolExecutor tx = newWorkerPool("masque-tx", MAX_WORKERS);
        ThreadPoolExecutor rx = newWorkerPool("masque-rx", MAX_WORKERS);
        ThreadPoolExecutor dial = newWorkerPool("masque-dial", MAX_DIAL_WORKERS);
        ScheduledThreadPoolExecutor sched = new ScheduledThreadPoolExecutor(
                1, daemonFactory("masque-h2-timer"));
        sched.setRemoveOnCancelPolicy(true);

        synchronized (stateLock) {
            this.serverSocket = ss;
            this.boundPort = ss.getLocalPort();
            this.txWorkers = tx;
            this.rxWorkers = rx;
            this.dialWorkers = dial;
            this.timer = sched;
            this.bound = true;
            this.running = true;
            this.lastCarrierFailMs = 0L;
            this.reconnectStep = 0;
            this.nextReconnectAtMs = 0L;
            this.slot1LastActivityMs = MasqueTcpFlow.NetPacketCodec.nowMs();
            if (!online) {
                this.state = State.OFFLINE;
            } else if (isConnected()) {
                this.state = State.CONNECTED;
            } else {
                this.state = State.CONNECTING;
            }
        }

        Thread accept = new Thread(() -> runAcceptLoop(ss), "masque-h2-accept");
        accept.setDaemon(true);
        this.acceptThread = accept;
        accept.start();

        scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
        if (online && !suspendedForWarpTun && !isCarrierOpen(slot0)) {
            triggerSlot0DialIfNeeded(false);
        }
        return true;
    }

    private void stopInternal() {
        ServerSocket ss;
        MasqueH2Carrier c0;
        MasqueH2Carrier c1;
        ScheduledExecutorService sched;
        ThreadPoolExecutor tx;
        ThreadPoolExecutor rx;
        ThreadPoolExecutor dial;
        Thread accept;

        synchronized (stateLock) {
            running = false;
            bound = false;
            boundPort = 0;
            dialEpoch++;
            timerGen.incrementAndGet();
            swapGen.incrementAndGet();
            if (timerFuture != null) {
                timerFuture.cancel(false);
                timerFuture = null;
            }
            timerNextFireAtMs = 0L;
            if (pendingSwapFuture != null) {
                pendingSwapFuture.cancel(false);
                pendingSwapFuture = null;
            }
            ss = serverSocket;
            serverSocket = null;
            c0 = slot0;
            slot0 = null;
            slot0HealthVerified = false;
            c1 = slot1;
            slot1 = null;
            slot1HealthVerified = false;
            slot0DialInFlight = false;
            slot1DialInFlight = false;
            sched = timer;
            timer = null;
            tx = txWorkers;
            txWorkers = null;
            rx = rxWorkers;
            rxWorkers = null;
            dial = dialWorkers;
            dialWorkers = null;
            accept = acceptThread;
            acceptThread = null;
            activeEdgeIp = "";
            state = State.STOPPED;
        }

        synchronized (carrierReadyLock) {
            carrierReadyLock.notifyAll();
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {}
        }
        abortAllFlows("engine-stop");
        MasqueUdpSession.closeAll();
        if (c0 != null) c0.close("engine-stop");
        if (c1 != null && c1 != c0) c1.close("engine-stop");
        if (sched != null) sched.shutdownNow();
        if (tx != null) tx.shutdownNow();
        if (rx != null) rx.shutdownNow();
        if (dial != null) dial.shutdownNow();
        if (accept != null && accept != Thread.currentThread()) {
            try {
                accept.join(300L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void resetInternalForTest() {
        stopInternal();
        bytesToTarget.set(0L);
        bytesFromTarget.set(0L);
        relayedConnections.set(0L);
        synchronized (stateLock) {
            online = true;
            cellular = false;
            foreground = true;
            screenOn = true;
            suspendedForWarpTun = false;
            identity = null;
            lastV6UpgradeAttemptMs = 0L;
            v6UpgradeInFlight.set(false);
            socketProtector = null;
            customEdgeHost = "";
            customEdgePort = 443;
            edgeCursor = 0;
            slot1LastActivityMs = 0L;
            lastCarrierFailMs = 0L;
            reconnectStep = 0;
            nextReconnectAtMs = 0L;
            timerNextFireAtMs = 0L;
            activeEdgeIp = "";
            lastWorkingEdgeIp = "";
            lastWorkingTlsMode = MasqueTlsDialer.TlsMode.NO_SNI;
            slot0HealthVerified = false;
            slot1HealthVerified = false;
            verifiedTlsModeLocked = false;
            lastZeroRxTlsMode = null;
            state = State.STOPPED;
        }
        edgePinMismatchUntilMs.clear();
        MasqueTlsDialer.clearSslContextCache();
        MasqueTlsDialer.setCellularHint(false);
        appContext = null;
        MasqueUdpSession.closeAll();
        MasqueUdpSession.clearCacheForTest();
        MasqueTcpFlow.clearRxRingPoolForTest();
    }

    private void injectCarrierInternalForTest(int slot, MasqueH2Carrier carrier) {
        MasqueH2Carrier old;
        synchronized (stateLock) {
            if (slot == 0) {
                old = slot0;
                slot0 = carrier;
                if (carrier != null && carrier.isOpen()) {
                    slot0HealthVerified = carrier.hasPostOpenRx();
                    if (slot0HealthVerified) {
                        lastCarrierFailMs = 0L;
                        reconnectStep = 0;
                        nextReconnectAtMs = 0L;
                    }
                    String edge = carrier.getEdgeIp();
                    if (edge != null && !edge.isEmpty()) activeEdgeIp = edge;
                    state = State.CONNECTED;
                } else if (!isCarrierOpen(slot1)) {
                    slot0HealthVerified = false;
                    state = running ? (online ? State.UNREACHABLE : State.OFFLINE) : State.STOPPED;
                }
            } else {
                old = slot1;
                slot1 = carrier;
                slot1HealthVerified = carrier != null && carrier.isOpen() && carrier.hasPostOpenRx();
                slot1LastActivityMs = MasqueTcpFlow.NetPacketCodec.nowMs();
                if (carrier != null && carrier.isOpen() && !isCarrierOpen(slot0)) {
                    String edge = carrier.getEdgeIp();
                    if (edge != null && !edge.isEmpty()) activeEdgeIp = edge;
                    state = State.CONNECTED;
                }
            }
        }
        synchronized (carrierReadyLock) {
            carrierReadyLock.notifyAll();
        }
        if (old != null && old != carrier) {
            old.close("test-replace");
        }
    }

    private String formatStatus() {
        State s = state;
        if (s == State.CONNECTED || isConnected()) {
            String edge = getActiveEdgeIp();
            long rtt = getLastRttMs();
            if (edge != null && !edge.isEmpty()) {
                return rtt > 0L
                        ? ("WARP MASQUE H2 \u00b7 " + edge + " \u00b7 " + rtt + " \u043c\u0441")
                        : ("WARP MASQUE H2 \u00b7 " + edge);
            }
            return rtt > 0L
                    ? ("WARP MASQUE H2 \u00b7 " + rtt + " \u043c\u0441")
                    : "WARP MASQUE H2";
        }
        if (s == State.OFFLINE) return STATUS_OFFLINE;
        if (s == State.UNREACHABLE) return STATUS_UNREACHABLE;
        if (s == State.CONNECTING) return STATUS_CONNECTING;
        return STATUS_STOPPED;
    }

    private void handleSuspendedForWarpTun(boolean suspended) {
        MasqueH2Carrier idleC0 = null;
        MasqueH2Carrier idleC1 = null;
        boolean needWake = false;
        synchronized (stateLock) {
            if (suspended) {
                this.suspendedForWarpTun = true;
                dialEpoch++;
                swapGen.incrementAndGet();
                if (pendingSwapFuture != null) {
                    pendingSwapFuture.cancel(false);
                    pendingSwapFuture = null;
                }
                MasqueH2Carrier c0 = slot0;
                MasqueH2Carrier c1 = slot1;
                boolean c0Busy = MasqueUdpSession.getActiveRelayCount() > 0 || hasFlowsOnCarrier(c0);
                boolean c1Busy = hasFlowsOnCarrier(c1);
                if (c0 != null && !c0Busy) {
                    idleC0 = c0;
                    slot0 = null;
                    slot0HealthVerified = false;
                }
                if (c1 != null && !c1Busy) {
                    idleC1 = c1;
                    slot1 = null;
                    slot1HealthVerified = false;
                }
                if (!isCarrierOpen(slot0) && !isCarrierOpen(slot1)) {
                    activeEdgeIp = "";
                    if (running) {
                        state = online ? State.CONNECTING : State.OFFLINE;
                    }
                }
            } else {
                boolean wasSuspended = this.suspendedForWarpTun;
                this.suspendedForWarpTun = false;
                if (wasSuspended) {
                    lastCarrierFailMs = 0L;
                    reconnectStep = 0;
                    nextReconnectAtMs = 0L;
                    needWake = running && online;
                }
            }
        }
        if (idleC0 != null) {
            idleC0.close("warp-tun-suspended");
        }
        if (idleC1 != null && idleC1 != idleC0) {
            idleC1.close("warp-tun-suspended");
        }
        if (suspended && running) {
            scheduleTimerTick(MasqueH2Carrier.PING_INTERVAL_BG_MS);
        } else if (needWake) {
            handleWakePulse();
        }
    }

    private boolean hasFlowsOnCarrier(MasqueH2Carrier c) {
        if (c == null) return false;
        for (MasqueTcpFlow f : tcpFlows.values()) {
            if (f.getCarrier() == c && f.isOpen()) {
                return true;
            }
        }
        return false;
    }

    private void handleNetworkChanged(boolean isOnline, boolean isCellular, boolean networkHandleChanged) {
        ScheduledExecutorService sched;
        long mySwapGen = 0L;
        boolean needImmediateDial = false;

        synchronized (stateLock) {
            boolean wasOnline = this.online;
            boolean wasCellular = this.cellular;
            this.online = isOnline;
            this.cellular = isCellular;
            MasqueTlsDialer.setCellularHint(isCellular);
            if (pendingSwapFuture != null) {
                pendingSwapFuture.cancel(false);
                pendingSwapFuture = null;
            }
            if (!isOnline) {
                swapGen.incrementAndGet();
                if (running) state = State.OFFLINE;
                return;
            }
            // Fresh online transition or new network handle clears backoff & edge negative cache.
            if (!wasOnline || networkHandleChanged) {
                lastCarrierFailMs = 0L;
                reconnectStep = 0;
                nextReconnectAtMs = 0L;
                lastZeroRxTlsMode = null;
                edgePinMismatchUntilMs.clear();
            }
            if (wasCellular != isCellular || (networkHandleChanged && isCellular)) {
                verifiedTlsModeLocked = false;
                lastZeroRxTlsMode = null;
            }
            if (!running || suspendedForWarpTun) return;

            if (networkHandleChanged && isCarrierOpen(slot0)) {
                mySwapGen = swapGen.incrementAndGet();
                sched = timer;
            } else {
                sched = null;
                if (!isCarrierOpen(slot0)) {
                    needImmediateDial = true;
                    state = State.CONNECTING;
                }
            }
        }

        if (sched != null && mySwapGen > 0L) {
            final long expectedGen = mySwapGen;
            try {
                ScheduledFuture<?> f = sched.schedule(() -> {
                    if (!running || !online || suspendedForWarpTun || swapGen.get() != expectedGen) return;
                    triggerSlot0DialIfNeeded(true);
                }, NETWORK_SWAP_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
                synchronized (stateLock) {
                    if (swapGen.get() == expectedGen) {
                        pendingSwapFuture = f;
                    } else {
                        f.cancel(false);
                    }
                }
            } catch (RejectedExecutionException ignored) {}
        } else if (needImmediateDial) {
            triggerSlot0DialIfNeeded(false);
            scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
        }
    }

    private void handleForeground() {
        synchronized (stateLock) {
            foreground = true;
            reconnectStep = 0;
            nextReconnectAtMs = 0L;
        }
        handleWakePulse();
    }

    private void handleBackground() {
        synchronized (stateLock) {
            foreground = false;
        }
        if (running) {
            scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
        }
    }

    private void handleScreenStateChanged(boolean isScreenOn) {
        synchronized (stateLock) {
            screenOn = isScreenOn;
        }
        if (isScreenOn) {
            handleWakePulse();
        }
    }

    private void handleWakePulse() {
        if (!running || !online || suspendedForWarpTun) return;
        MasqueH2Carrier c0 = slot0;
        if (c0 != null && c0.isOpen()) {
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            long lastRx = c0.getLastRxMs();
            if (lastRx <= 0L || (now >= lastRx && (now - lastRx) >= WAKE_PING_QUIET_MS)) {
                c0.sendPingNow();
            }
            scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
            return;
        }
        triggerSlot0DialIfNeeded(false);
        scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
    }

    private void updateCustomEdgeEndpoint(String hostPort) {
        String newHost = "";
        int newPort = 443;
        if (hostPort != null && !hostPort.trim().isEmpty()) {
            String raw = hostPort.trim();
            if (raw.startsWith("[")) {
                int close = raw.indexOf(']');
                if (close > 1) {
                    newHost = raw.substring(1, close).trim();
                    if (close + 2 < raw.length() && raw.charAt(close + 1) == ':') {
                        newPort = parsePort(raw.substring(close + 2), 443);
                    }
                }
            } else {
                int colon = raw.lastIndexOf(':');
                if (colon > 0 && raw.indexOf(':') == colon) {
                    newHost = raw.substring(0, colon).trim();
                    newPort = parsePort(raw.substring(colon + 1), 443);
                } else {
                    newHost = raw;
                }
            }
        }
        boolean changed;
        boolean needSwap;
        synchronized (stateLock) {
            changed = !newHost.equals(customEdgeHost) || newPort != customEdgePort;
            customEdgeHost = newHost;
            customEdgePort = newPort;
            needSwap = changed && running && online && !suspendedForWarpTun;
            if (changed) {
                edgePinMismatchUntilMs.clear();
            }
            if (needSwap) {
                lastCarrierFailMs = 0L;
                reconnectStep = 0;
                nextReconnectAtMs = 0L;
            }
        }
        if (needSwap) {
            triggerSlot0DialIfNeeded(isCarrierOpen(slot0));
        }
    }

    private void triggerSlot0DialIfNeeded(boolean makeBeforeBreak) {
        ThreadPoolExecutor dial;
        int cursor;
        long epoch;
        synchronized (stateLock) {
            if (!running || !online || suspendedForWarpTun || slot0DialInFlight) return;
            if (!makeBeforeBreak) {
                if (isCarrierOpen(slot0)) return;
                long now = MasqueTcpFlow.NetPacketCodec.nowMs();
                if (nextReconnectAtMs > 0L && now < nextReconnectAtMs) return;
            }
            slot0DialInFlight = true;
            dial = dialWorkers;
            cursor = edgeCursor;
            edgeCursor = (cursor + 1) & 3;
            epoch = dialEpoch;
            if (!makeBeforeBreak && !isCarrierOpen(slot1)) {
                state = State.CONNECTING;
            }
        }
        if (dial == null) {
            synchronized (stateLock) {
                slot0DialInFlight = false;
            }
            return;
        }
        try {
            dial.execute(() -> runDialTask(0, cursor, makeBeforeBreak, epoch));
        } catch (RejectedExecutionException ignored) {
            synchronized (stateLock) {
                slot0DialInFlight = false;
            }
        }
    }

    private void triggerSlot1LazyDial() {
        triggerSlot1Dial(false);
    }

    private void triggerSlot1Dial(boolean makeBeforeBreak) {
        ThreadPoolExecutor dial;
        int cursor;
        long epoch;
        synchronized (stateLock) {
            if (!running || !online || suspendedForWarpTun || slot1DialInFlight) return;
            if (!makeBeforeBreak && isCarrierOpen(slot1)) return;
            slot1DialInFlight = true;
            dial = dialWorkers;
            cursor = (edgeCursor + 1) & 3;
            epoch = dialEpoch;
        }
        if (dial == null) {
            synchronized (stateLock) {
                slot1DialInFlight = false;
            }
            return;
        }
        try {
            dial.execute(() -> runDialTask(1, cursor, makeBeforeBreak, epoch));
        } catch (RejectedExecutionException ignored) {
            synchronized (stateLock) {
                slot1DialInFlight = false;
            }
        }
    }

    private void runDialTask(int slot, int cursor, boolean makeBeforeBreak, long epoch) {
        MasqueH2Carrier opened = null;
        AtomicBoolean sawPrimaryAuthFailure = new AtomicBoolean(false);
        AtomicBoolean allAuthFailures = new AtomicBoolean(true);
        try {
            MasqueIdentityStore.Identity id = ensureIdentity();
            if (id == null) {
                return;
            }
            String customHost = this.customEdgeHost;
            int customPort = this.customEdgePort;
            String preferredEdge = this.lastWorkingEdgeIp;
            if (slot == 0) {
                MasqueH2Carrier c1 = this.slot1;
                if (c1 != null && c1.isOpen() && c1.hasPostOpenRx()) {
                    String s1Edge = c1.getEdgeIp();
                    if (s1Edge != null && !s1Edge.isEmpty()) {
                        preferredEdge = s1Edge;
                    }
                }
            }
            String[] edges = prioritizeEdges(
                    MasqueTlsDialer.orderedEdges(customHost, cursor), customHost, preferredEdge);
            if (edges == null || edges.length == 0) {
                edges = MasqueTlsDialer.ALL_EDGE_IPS;
            }
            String[] filtered = filterNegativelyCachedEdges(edges);
            if (filtered.length > 0) {
                edges = filtered;
            }

            // Phase 1: staggered parallel race {0, 120} ms across top 2 edges on port 443
            // (preferring 1 primary/verified edge + native IPv6 2606:4700:103::).
            String[] phase1Edges = selectPhase1Edges(edges);
            opened = raceTopEdges(phase1Edges, customHost, customPort, id, epoch,
                    sawPrimaryAuthFailure, allAuthFailures);

            // Phase 2: remaining verified edges on port 443 (skip if slot1 already open for slot0).
            if (opened == null && shouldContinueDial(epoch) && !(slot == 0 && isCarrierOpen(slot1))) {
                for (String edge : edges) {
                    if (containsEdge(phase1Edges, edge)) continue;
                    if (!shouldContinueDial(epoch)) break;
                    if (isEdgeNegativelyCached(edge)) continue;
                    int port = (customHost != null && !customHost.isEmpty()
                            && customHost.equalsIgnoreCase(edge)) ? customPort : 443;
                    opened = trySingleEdge(edge, port, id, sawPrimaryAuthFailure, allAuthFailures, null, null);
                    if (opened != null) break;
                }
            }

            if (opened == null && sawPrimaryAuthFailure.get() && allAuthFailures.get()) {
                synchronized (stateLock) {
                    identity = null;
                }
                edgePinMismatchUntilMs.clear();
                MasqueTlsDialer.clearSslContextCache();
                try {
                    MasqueIdentityStore.clearCached(appContext);
                } catch (Throwable ignored) {}
            }
        } finally {
            MasqueH2Carrier toCloseOld = null;
            boolean closeOpenedUnused = false;
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            synchronized (stateLock) {
                if (slot == 0) slot0DialInFlight = false;
                else slot1DialInFlight = false;

                if (opened != null) {
                    if (!running || !online || suspendedForWarpTun || epoch != dialEpoch) {
                        closeOpenedUnused = true;
                    } else if (slot == 0) {
                        toCloseOld = slot0;
                        slot0 = opened;
                        slot0HealthVerified = false;
                        activeEdgeIp = opened.getEdgeIp();
                        state = State.CONNECTED;
                    } else {
                        toCloseOld = slot1;
                        slot1 = opened;
                        slot1HealthVerified = false;
                        slot1LastActivityMs = now;
                        if (!isCarrierOpen(slot0)) {
                            activeEdgeIp = opened.getEdgeIp();
                        }
                        state = State.CONNECTED;
                    }
                } else if (slot == 0) {
                    if (makeBeforeBreak && isCarrierOpen(slot0)) {
                        // Keep the live carrier intact when a handover probe fails.
                        state = State.CONNECTED;
                    } else {
                        lastCarrierFailMs = now;
                        long[] steps = foreground ? BACKOFF_FG_MS : BACKOFF_BG_MS;
                        int step = Math.min(reconnectStep, steps.length - 1);
                        long waitMs = steps[step];
                        if (!foreground && reconnectStep >= 2) {
                            waitMs = Math.max(30_000L, Math.min(60_000L, waitMs));
                        }
                        reconnectStep = Math.min(reconnectStep + 1, steps.length - 1);
                        nextReconnectAtMs = now + waitMs;
                        if (!running) {
                            state = State.STOPPED;
                        } else if (!online) {
                            state = State.OFFLINE;
                        } else if (isCarrierOpen(slot1)) {
                            state = State.CONNECTED;
                        } else {
                            state = State.UNREACHABLE;
                        }
                    }
                }
            }
            if (opened != null && !closeOpenedUnused) {
                safeLog("slot=" + slot + " OPEN " + opened.getEdgeIp() + ":" + opened.getEdgePort()
                        + " mode=" + opened.getTlsMode()
                        + (makeBeforeBreak ? " (handover)" : ""));
            } else if (opened == null && slot == 0) {
                safeLog("slot=0 FAIL state=" + state + " nextRetryMs=" + (nextReconnectAtMs - now));
            }
            if (closeOpenedUnused && opened != null) {
                opened.close("dial-cancelled");
            }
            if (toCloseOld != null && toCloseOld != opened) {
                toCloseOld.close(makeBeforeBreak ? "network-handover" : "replaced");
            }
            synchronized (carrierReadyLock) {
                carrierReadyLock.notifyAll();
            }
            if (running) {
                scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
            }
        }
    }

    private MasqueH2Carrier raceTopEdges(String[] edges,
                                         String customHost,
                                         int customPort,
                                         MasqueIdentityStore.Identity id,
                                         long epoch,
                                         AtomicBoolean sawAnyAttempt,
                                         AtomicBoolean allAuthFailures) {
        int count = Math.min(RACE_STAGGER_MS.length, edges.length);
        if (count <= 0) return null;
        ScheduledExecutorService sched = this.timer;
        ThreadPoolExecutor dial = this.dialWorkers;
        if (sched == null || dial == null) return null;

        AtomicReference<MasqueH2Carrier> winner = new AtomicReference<>(null);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Set<Socket> activeJavaSockets = ConcurrentHashMap.newKeySet();
        CountDownLatch done = new CountDownLatch(count);
        List<ScheduledFuture<?>> scheduled = new ArrayList<>(count);

        for (int i = 0; i < count; i++) {
            final String edge = edges[i];
            final int port = (customHost != null && !customHost.isEmpty()
                    && customHost.equalsIgnoreCase(edge)) ? customPort : 443;
            final long delayMs = RACE_STAGGER_MS[i];
            try {
                ScheduledFuture<?> f = sched.schedule(() -> {
                    if (cancelled.get() || winner.get() != null || !shouldContinueDial(epoch)) {
                        done.countDown();
                        return;
                    }
                    try {
                        dial.execute(() -> {
                            try {
                                if (cancelled.get() || winner.get() != null || !shouldContinueDial(epoch)) return;
                                MasqueH2Carrier c = trySingleEdge(
                                        edge, port, id, sawAnyAttempt, allAuthFailures,
                                        cancelled, activeJavaSockets);
                                if (c == null) return;
                                if (winner.compareAndSet(null, c)) {
                                    cancelled.set(true);
                                    for (ScheduledFuture<?> sf : scheduled) {
                                        sf.cancel(false);
                                    }
                                    closeSocketsQuietly(activeJavaSockets);
                                    while (done.getCount() > 1L) {
                                        done.countDown();
                                    }
                                } else {
                                    c.close("race-lost");
                                }
                            } finally {
                                done.countDown();
                            }
                        });
                    } catch (RejectedExecutionException ignored) {
                        done.countDown();
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
                scheduled.add(f);
            } catch (RejectedExecutionException ignored) {
                done.countDown();
            }
        }

        try {
            done.await(EDGE_DIAL_TIMEOUT_MS * 2L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            cancelled.set(true);
            for (ScheduledFuture<?> sf : scheduled) {
                sf.cancel(false);
            }
            closeSocketsQuietly(activeJavaSockets);
        }
        return winner.get();
    }

    private MasqueH2Carrier trySingleEdge(String edge,
                                          int port,
                                          MasqueIdentityStore.Identity id,
                                          AtomicBoolean sawPrimaryAuthFailure,
                                          AtomicBoolean allAuthFailures,
                                          AtomicBoolean cancelled,
                                          Set<Socket> activeJavaSockets) {
        MasqueIdentityStore.ProtectSocket protector = this.socketProtector;
        boolean preferNativeOob = (protector == null || protector.supportsFdProtect())
                && MasqueTlsDialer.isNativeDesyncAvailable();
        MasqueTlsDialer.TlsMode preferred = this.lastWorkingTlsMode;
        if (preferred == null) preferred = MasqueTlsDialer.TlsMode.NO_SNI;
        if (preferNativeOob && !verifiedTlsModeLocked && preferred == MasqueTlsDialer.TlsMode.NO_SNI) {
            preferred = MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT;
        }
        MasqueTlsDialer.TlsMode[] order = orderedTlsModesForEdge(
                edge, preferred, preferNativeOob, this.lastZeroRxTlsMode);
        long totalDeadlineNs = System.nanoTime() + EDGE_DIAL_TIMEOUT_MS * 1_000_000L;
        boolean primaryEdge = MasqueTlsDialer.isPrimaryConsumerEdge(edge);

        for (int i = 0; i < order.length; i++) {
            if (cancelled != null && cancelled.get()) return null;
            MasqueTlsDialer.TlsMode mode = order[i];
            long remMs = (totalDeadlineNs - System.nanoTime()) / 1_000_000L;
            if (remMs < 250L || !running || !online || suspendedForWarpTun) return null;
            int modesLeft = order.length - i;
            int modeCap = modesLeft > 1
                    ? (int) Math.min(remMs, PER_MODE_DIAL_CAP_MS)
                    : (int) remMs;
            long modeStartNs = System.nanoTime();
            long modeDeadlineNs = modeStartNs + modeCap * 1_000_000L;
            String phase = "tls";
            try {
                MasqueTlsDialer.DialResult dialed = MasqueTlsDialer.dialEdge(
                        edge, port, id, mode, modeCap, protector,
                        this.cellular, cancelled, activeJavaSockets);
                if (cancelled != null && cancelled.get()) {
                    if (dialed.tlsSocket != null) {
                        try { dialed.tlsSocket.close(); } catch (Throwable ignored) {}
                    }
                    if (dialed.rawSocket != null) {
                        try { dialed.rawSocket.close(); } catch (Throwable ignored) {}
                    }
                    return null;
                }
                phase = "h2-open";
                long h2DeadlineNs = Math.max(System.nanoTime() + 600_000_000L,
                        Math.min(totalDeadlineNs, modeDeadlineNs));
                MasqueH2Carrier carrier = MasqueH2Carrier.open(dialed, packetHandler, h2DeadlineNs);
                if (cancelled != null && cancelled.get()) {
                    if (carrier != null) carrier.close("race-lost");
                    return null;
                }
                if (carrier != null && carrier.isOpen()) {
                    boolean pingOk = carrier.verifyPostOpenPingBlocking(1_200L);
                    safeLog(edge + ":" + port + " mode=" + mode + " pingOk=" + pingOk
                            + " rttMs=" + carrier.getLastPingRttMs());
                    if (cancelled != null && cancelled.get()) {
                        carrier.close("race-lost");
                        return null;
                    }
                    if (pingOk && carrier.isOpen()) {
                        return carrier;
                    }
                    carrier.close("zero-rx-probe-failed");
                    if (primaryEdge) {
                        allAuthFailures.set(false);
                    }
                    continue;
                }
                if (carrier != null) carrier.close("open-failed");
                if (primaryEdge) {
                    allAuthFailures.set(false);
                }
                safeLog(edge + ":" + port + " mode=" + mode + " phase=" + phase + " -> not-open");
            } catch (Throwable ex) {
                if (cancelled != null && cancelled.get()) {
                    return null;
                }
                boolean pinMismatch = MasqueTlsDialer.isSpkiPinMismatch(ex);
                if (pinMismatch) {
                    recordPinMismatchNegativeCache(edge);
                }
                if (primaryEdge) {
                    if (isAuthOrPinFailure(ex)) {
                        sawPrimaryAuthFailure.set(true);
                    } else {
                        allAuthFailures.set(false);
                    }
                }
                safeLog(edge + ":" + port + " mode=" + mode + " phase=" + phase + " -> "
                        + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                if (isTcpPhaseError(ex) || pinMismatch) {
                    break;
                }
            }
        }
        return null;
    }

    private String[] filterNegativelyCachedEdges(String[] edges) {
        if (edges == null || edges.length == 0) return new String[0];
        List<String> kept = new ArrayList<>(edges.length);
        for (String edge : edges) {
            if (!isEdgeNegativelyCached(edge)) {
                kept.add(edge);
            }
        }
        return kept.toArray(new String[0]);
    }

    private void recordPinMismatchNegativeCache(String edge) {
        if (edge == null || edge.isEmpty()) return;
        edgePinMismatchUntilMs.put(normalizeEdgeKey(edge),
                MasqueTcpFlow.NetPacketCodec.nowMs() + PIN_MISMATCH_NEG_CACHE_TTL_MS);
    }

    private boolean isEdgeNegativelyCached(String edge) {
        if (edge == null || edge.isEmpty()) return false;
        String key = normalizeEdgeKey(edge);
        Long until = edgePinMismatchUntilMs.get(key);
        if (until == null) return false;
        if (MasqueTcpFlow.NetPacketCodec.nowMs() >= until.longValue()) {
            edgePinMismatchUntilMs.remove(key, until);
            return false;
        }
        return true;
    }

    private static String normalizeEdgeKey(String edge) {
        return MasqueTlsDialer.stripBrackets(edge).toLowerCase(Locale.US);
    }

    private static String[] prioritizeEdges(String[] edges, String customHost, String preferredEdge) {
        if (edges == null || edges.length == 0) return edges;
        if (preferredEdge == null || preferredEdge.isEmpty()) return edges;
        if (customHost != null && !customHost.isEmpty()) return edges;
        if (preferredEdge.equalsIgnoreCase(edges[0])) return edges;
        int idx = -1;
        for (int i = 1; i < edges.length; i++) {
            if (preferredEdge.equalsIgnoreCase(edges[i])) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return edges;
        String[] out = new String[edges.length];
        out[0] = edges[idx];
        int p = 1;
        for (int i = 0; i < edges.length; i++) {
            if (i != idx) out[p++] = edges[i];
        }
        return out;
    }

    private static String[] selectPhase1Edges(String[] edges) {
        if (edges == null || edges.length <= 1) return edges;
        String first = edges[0];
        String second = null;
        boolean firstIsV6 = first != null && first.indexOf(':') >= 0;
        if (!firstIsV6) {
            for (int i = 1; i < edges.length; i++) {
                String e = edges[i];
                if ("2606:4700:103::".equalsIgnoreCase(e)) {
                    second = e;
                    break;
                }
            }
        }
        if (second == null) {
            second = edges[1];
        }
        return new String[]{first, second};
    }

    private static boolean containsEdge(String[] arr, String target) {
        if (arr == null || target == null) return false;
        for (String s : arr) {
            if (target.equalsIgnoreCase(s)) return true;
        }
        return false;
    }

    private static boolean isSniRequiredEdge(String edge) {
        if (edge == null || edge.isEmpty()) return false;
        String clean = edge.trim();
        if (clean.startsWith("[") && clean.endsWith("]") && clean.length() > 2) {
            clean = clean.substring(1, clean.length() - 1).trim();
        }
        return "162.159.198.1".equals(clean)
                || "162.159.193.10".equals(clean)
                || "162.159.197.4".equals(clean)
                || "2606:4700:103::1".equalsIgnoreCase(clean);
    }

    private static MasqueTlsDialer.TlsMode[] orderedTlsModesForEdge(String edge,
                                                                    MasqueTlsDialer.TlsMode preferred,
                                                                    boolean preferNativeOob,
                                                                    MasqueTlsDialer.TlsMode demotedMode) {
        boolean skipNoSni = isSniRequiredEdge(edge);
        List<MasqueTlsDialer.TlsMode> list = new ArrayList<>(4);
        MasqueTlsDialer.TlsMode[] base = orderedTlsModes(preferred != null ? preferred : MasqueTlsDialer.TlsMode.NO_SNI);
        for (MasqueTlsDialer.TlsMode m : base) {
            if (skipNoSni && m == MasqueTlsDialer.TlsMode.NO_SNI) continue;
            if (!preferNativeOob && m == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT) continue;
            if (demotedMode != null && m == demotedMode) continue;
            list.add(m);
        }
        if (demotedMode != null
                && !(skipNoSni && demotedMode == MasqueTlsDialer.TlsMode.NO_SNI)
                && (preferNativeOob || demotedMode != MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT)
                && !list.contains(demotedMode)) {
            list.add(demotedMode);
        }
        if (list.isEmpty()) {
            list.add(MasqueTlsDialer.TlsMode.RECORD_SPLIT);
            list.add(MasqueTlsDialer.TlsMode.PLAIN);
        }
        return list.toArray(new MasqueTlsDialer.TlsMode[0]);
    }

    private static MasqueTlsDialer.TlsMode nextTlsModeAfterFailure(MasqueTlsDialer.TlsMode failed,
                                                                   boolean nativeOobAvailable) {
        if (failed == MasqueTlsDialer.TlsMode.NO_SNI) {
            return nativeOobAvailable ? MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT : MasqueTlsDialer.TlsMode.RECORD_SPLIT;
        }
        if (failed == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT) {
            return MasqueTlsDialer.TlsMode.RECORD_SPLIT;
        }
        if (failed == MasqueTlsDialer.TlsMode.RECORD_SPLIT) {
            return MasqueTlsDialer.TlsMode.NO_SNI;
        }
        return nativeOobAvailable ? MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT : MasqueTlsDialer.TlsMode.NO_SNI;
    }

    private static boolean isTcpPhaseError(Throwable ex) {
        return ex != null && ex.getMessage() != null && ex.getMessage().contains("phase=tcp ");
    }

    private static boolean isBenignCloseReason(String reason) {
        return "replaced".equals(reason)
                || "network-handover".equals(reason)
                || "bulk-idle".equals(reason)
                || "warp-tun-suspended".equals(reason)
                || "engine-stop".equals(reason)
                || "dial-cancelled".equals(reason)
                || "test-replace".equals(reason);
    }

    private static void closeSocketsQuietly(Set<Socket> sockets) {
        if (sockets == null || sockets.isEmpty()) return;
        for (Socket s : sockets) {
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
        sockets.clear();
    }

    private static MasqueTlsDialer.TlsMode[] orderedTlsModes(MasqueTlsDialer.TlsMode first) {
        MasqueTlsDialer.TlsMode[] all = MasqueTlsDialer.TlsMode.values();
        MasqueTlsDialer.TlsMode[] out = new MasqueTlsDialer.TlsMode[all.length];
        out[0] = first;
        int idx = 1;
        for (MasqueTlsDialer.TlsMode m : all) {
            if (m != first && idx < out.length) {
                out[idx++] = m;
            }
        }
        return out;
    }

    private static boolean isAuthOrPinFailure(Throwable ex) {
        if (ex == null || ex.getMessage() == null) return false;
        String msg = ex.getMessage().toLowerCase(Locale.US);
        return msg.contains("401") || msg.contains("403")
                || msg.contains("spki") || msg.contains("pin");
    }

    private boolean shouldContinueDial(long epoch) {
        return running && online && !suspendedForWarpTun && epoch == dialEpoch;
    }

    private MasqueIdentityStore.Identity ensureIdentity() {
        MasqueIdentityStore.Identity existing = this.identity;
        if (existing != null) {
            MasqueUdpSession.setDefaultTunnelIpv4(existing.tunnelIpv4());
            if (!existing.hasTunnelIpv6() && online && !suspendedForWarpTun) {
                triggerAsyncV6UpgradeIfNeeded();
            }
            return existing;
        }
        Context ctx = this.appContext;
        try {
            MasqueIdentityStore.Identity cached = MasqueIdentityStore.loadCached(ctx);
            if (cached != null) {
                this.identity = cached;
                MasqueUdpSession.setDefaultTunnelIpv4(cached.tunnelIpv4());
                if (!cached.hasTunnelIpv6() && online && !suspendedForWarpTun) {
                    triggerAsyncV6UpgradeIfNeeded();
                }
                return cached;
            }
            long deadlineNs = System.nanoTime() + ENROL_BUDGET_MS * 1_000_000L;
            MasqueIdentityStore.Identity enrolled =
                    MasqueIdentityStore.loadOrUpgradeIpv6(ctx, deadlineNs, socketProtector);
            if (enrolled != null) {
                this.identity = enrolled;
                MasqueUdpSession.setDefaultTunnelIpv4(enrolled.tunnelIpv4());
            }
            return enrolled;
        } catch (Throwable ex) {
            safeLog("enrol FAIL -> " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            return this.identity;
        }
    }

    private void triggerAsyncV6UpgradeIfNeeded() {
        MasqueIdentityStore.Identity cur = this.identity;
        if (!running || !online || suspendedForWarpTun || cur == null || cur.hasTunnelIpv6()) return;
        long nowMs = MasqueTcpFlow.NetPacketCodec.nowMs();
        long prev = lastV6UpgradeAttemptMs;
        if (prev > 0L && nowMs >= prev && (nowMs - prev) < V6_UPGRADE_BACKOFF_MS) {
            return;
        }
        ThreadPoolExecutor dial = this.dialWorkers;
        if (dial == null || !v6UpgradeInFlight.compareAndSet(false, true)) {
            return;
        }
        lastV6UpgradeAttemptMs = nowMs;
        try {
            dial.execute(() -> {
                try {
                    long deadlineNs = System.nanoTime() + ENROL_BUDGET_MS * 1_000_000L;
                    MasqueIdentityStore.Identity upgraded =
                            MasqueIdentityStore.loadOrUpgradeIpv6(appContext, deadlineNs, socketProtector);
                    if (upgraded != null && upgraded.hasTunnelIpv6()) {
                        this.identity = upgraded;
                        MasqueUdpSession.setDefaultTunnelIpv4(upgraded.tunnelIpv4());
                        safeLog("async v6-upgrade OK v6=" + upgraded.tunnelIpv6Str
                                + "; scheduling make-before-break handover");
                        if (running && online) {
                            triggerSlot0DialIfNeeded(true);
                            if (isCarrierOpen(slot1)) {
                                triggerSlot1Dial(true);
                            }
                        }
                    }
                } catch (Throwable ex) {
                    safeLog("async v6-upgrade FAIL -> "
                            + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                } finally {
                    v6UpgradeInFlight.set(false);
                }
            });
        } catch (RejectedExecutionException ignored) {
            v6UpgradeInFlight.set(false);
        }
    }

    private static void safeLog(String msg) {
        try {
            android.util.Log.i("MasqueH2Engine", msg);
        } catch (Throwable ignored) {}
    }

    private int tunnelIpv4() {
        MasqueIdentityStore.Identity id = this.identity;
        return (id != null && id.tunnelIpv4() != 0) ? id.tunnelIpv4() : DEFAULT_TUNNEL_IPV4;
    }

    private void runAcceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                Socket client = ss.accept();
                ThreadPoolExecutor pool = this.txWorkers;
                if (!running || pool == null) {
                    closeQuietly(client);
                    break;
                }
                try {
                    pool.execute(() -> handleSocksClient(client));
                } catch (RejectedExecutionException ignored) {
                    closeQuietly(client);
                }
            } catch (IOException ignored) {
                if (!running || ss.isClosed()) break;
            }
        }
    }

    private void handleSocksClient(Socket client) {
        MasqueTcpFlow flow = null;
        boolean clientEof = false;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(5_000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            int ver = readByte(in);
            int nMethods = readByte(in);
            byte[] methods = readFully(in, nMethods);
            boolean noAuth = false;
            for (byte m : methods) {
                if ((m & 0xFF) == 0) {
                    noAuth = true;
                    break;
                }
            }
            out.write(new byte[]{5, (byte) (ver == 5 && noAuth ? 0 : 0xFF)});
            out.flush();
            if (ver != 5 || !noAuth) return;

            byte[] req = readFully(in, 4);
            if ((req[0] & 0xFF) != 5) return;
            int cmd = req[1] & 0xFF;
            int atyp = req[3] & 0xFF;

            if (cmd == 0x03) { // RFC 1928 UDP ASSOCIATE
                byte[] hintAddr = null;
                if (atyp == 1) {
                    hintAddr = readFully(in, 4);
                } else if (atyp == 3) {
                    int hLen = readByte(in);
                    readFully(in, hLen);
                } else if (atyp == 4) {
                    readFully(in, 16);
                } else {
                    sendSocksReply(out, 0x08);
                    return;
                }
                byte[] portBuf = readFully(in, 2);
                int hintPort = ((portBuf[0] & 0xFF) << 8) | (portBuf[1] & 0xFF);
                MasqueUdpSession.startUdpAssociate(
                        client, in, out, hintAddr, hintPort, tunnelIpv4(),
                        this::pickInteractiveCarrier, MasqueUdpSession.DEFAULT_UDP_IDLE_MS);
                return;
            }

            if (cmd != 0x01) { // Only CONNECT (0x01) and UDP ASSOCIATE (0x03)
                sendSocksReply(out, 0x07);
                return;
            }

            byte[] origIpv4 = null;
            byte[] origIpv6 = null;
            String reqHost = null;
            if (atyp == 1) {
                origIpv4 = readFully(in, 4);
            } else if (atyp == 3) {
                int hLen = readByte(in);
                if (hLen <= 0) {
                    sendSocksReply(out, 0x08);
                    return;
                }
                reqHost = new String(readFully(in, hLen), StandardCharsets.US_ASCII);
            } else if (atyp == 4) {
                origIpv6 = readFully(in, 16);
            } else {
                sendSocksReply(out, 0x08);
                return;
            }

            byte[] portBuf = readFully(in, 2);
            int dstPort = ((portBuf[0] & 0xFF) << 8) | (portBuf[1] & 0xFF);
            if (dstPort <= 0) {
                sendSocksReply(out, 0x01);
                return;
            }

            MasqueH2Carrier readyCarrier = pickInteractiveCarrier();
            if (readyCarrier == null && online && !suspendedForWarpTun) {
                triggerSlot0DialIfNeeded(false);
                readyCarrier = awaitAnyCarrier(CARRIER_WAIT_TIMEOUT_MS);
            }

            MasqueIdentityStore.Identity curId = this.identity;
            if (curId != null && !curId.hasTunnelIpv6() && readyCarrier != null && readyCarrier.isOpen()) {
                triggerAsyncV6UpgradeIfNeeded();
            }
            byte[] srcV4 = MasqueTcpFlow.NetPacketCodec.intToIpv4Bytes(tunnelIpv4());
            byte[] srcV6 = (curId != null) ? curId.tunnelIpv6() : null;

            byte[] dstIp;
            byte[] srcIp;
            boolean bulk;
            if (atyp == 4) {
                if (srcV6 != null) {
                    dstIp = origIpv6;
                    srcIp = srcV6;
                } else {
                    dstIp = MasqueUdpSession.mapIpv6TelegramDcToIpv4(origIpv6);
                    if (dstIp == null) {
                        sendSocksReply(out, 0x08);
                        return;
                    }
                    srcIp = srcV4;
                }
                bulk = isBulkDestination(dstIp, null, dstPort);
            } else if (atyp == 1) {
                bulk = isBulkDestination(origIpv4, null, dstPort);
                byte[] mappedV6 = (srcV6 != null) ? MasqueUdpSession.mapTelegramIpv4ToIpv6(origIpv4) : null;
                if (mappedV6 != null) {
                    dstIp = mappedV6;
                    srcIp = srcV6;
                } else {
                    dstIp = origIpv4;
                    srcIp = srcV4;
                }
            } else {
                byte[] resolved = MasqueUdpSession.resolveIp(
                        reqHost, 4_000L, readyCarrier, tunnelIpv4(), srcV6);
                if (resolved == null) {
                    sendSocksReply(out, 0x04);
                    return;
                }
                if (resolved.length == 4 && srcV6 != null) {
                    byte[] mappedV6 = MasqueUdpSession.mapTelegramIpv4ToIpv6(resolved);
                    if (mappedV6 != null) {
                        resolved = mappedV6;
                    }
                }
                dstIp = resolved;
                srcIp = (dstIp.length == 16 && srcV6 != null) ? srcV6 : srcV4;
                bulk = isBulkDestination(dstIp, reqHost, dstPort);
            }

            MasqueH2Carrier carrier = pickCarrierForFlow(bulk);
            if (carrier == null && online && !suspendedForWarpTun) {
                triggerSlot0DialIfNeeded(false);
                carrier = awaitAnyCarrier(CARRIER_WAIT_TIMEOUT_MS);
            }
            if (carrier == null || !carrier.isOpen()) {
                sendSocksReply(out, 0x04);
                return;
            }

            int srcPort = allocEphemeralTcpPort(dstIp, dstPort);
            flow = new MasqueTcpFlow(carrier, srcIp, dstIp, srcPort, dstPort, bulk, flowListener);
            if (tcpFlows.putIfAbsent(flow.getFlowKeyObj(), flow) != null) {
                sendSocksReply(out, 0x01);
                return;
            }
            if (bulk && carrier == slot1) {
                synchronized (stateLock) {
                    slot1LastActivityMs = MasqueTcpFlow.NetPacketCodec.nowMs();
                }
            }
            boolean hsOk = flow.performHandshake(FLOW_HANDSHAKE_TIMEOUT_MS);
            if (!hsOk && atyp == 3 && dstIp.length == 4 && srcV6 != null
                    && reqHost != null && !MasqueUdpSession.isTelegramDomain(reqHost)
                    && carrier.isOpen()) {
                flow.abort("handshake-timeout-v4");
                tcpFlows.remove(flow.getFlowKeyObj(), flow);
                flow = null;
                MasqueH2Carrier dnsCarrier = pickInteractiveCarrier();
                byte[] fbV6 = MasqueUdpSession.resolveIpv6(
                        reqHost, 3_000L, dnsCarrier != null ? dnsCarrier : carrier, tunnelIpv4());
                if (fbV6 != null && fbV6.length == 16) {
                    MasqueH2Carrier fbCarrier = pickCarrierForFlow(bulk);
                    if (fbCarrier != null && fbCarrier.isOpen()) {
                        int fbPort = allocEphemeralTcpPort(fbV6, dstPort);
                        MasqueTcpFlow fbFlow = new MasqueTcpFlow(
                                fbCarrier, srcV6, fbV6, fbPort, dstPort, bulk, flowListener);
                        if (tcpFlows.putIfAbsent(fbFlow.getFlowKeyObj(), fbFlow) == null) {
                            flow = fbFlow;
                            hsOk = flow.performHandshake(FLOW_HANDSHAKE_TIMEOUT_MS);
                        }
                    }
                }
            }
            if (!hsOk) {
                if (flow != null) {
                    flow.abort("handshake-timeout");
                }
                sendSocksReply(out, 0x04);
                return;
            }

            sendSocksReply(out, 0x00);
            client.setSoTimeout(0);
            relayedConnections.incrementAndGet();
            wakeTimerFast();

            final MasqueTcpFlow activeFlow = flow;
            final CountDownLatch done = new CountDownLatch(1);
            ThreadPoolExecutor rxPool = this.rxWorkers;
            if (rxPool == null) {
                activeFlow.abort("engine-stop");
                return;
            }
            rxPool.execute(() -> {
                try {
                    InputStream fIn = activeFlow.getInputStream();
                    byte[] rxBuf = new byte[32_768];
                    while (true) {
                        int n = fIn.read(rxBuf, 0, rxBuf.length);
                        if (n < 0) break;
                        if (n > 0) {
                            out.write(rxBuf, 0, n);
                            out.flush();
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (!activeFlow.isOpen()) {
                        abortSocketFast(client);
                    } else {
                        try {
                            client.shutdownOutput();
                        } catch (Throwable ignored) {}
                    }
                    done.countDown();
                }
            });

            OutputStream fOut = activeFlow.getOutputStream();
            byte[] txBuf = new byte[32_768];
            try {
                while (true) {
                    int n = in.read(txBuf);
                    if (n < 0) {
                        clientEof = true;
                        break;
                    }
                    if (n > 0) {
                        fOut.write(txBuf, 0, n);
                    }
                }
                activeFlow.sendFinHalfClose();
            } catch (Throwable ignored) {}
            done.await(3_000L, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        } finally {
            if (flow != null) {
                if (clientEof && flow.isOpen()) {
                    flow.closeGraceful();
                } else {
                    flow.abort("client-closed");
                }
                tcpFlows.remove(flow.getFlowKeyObj(), flow);
            }
            closeQuietly(client);
        }
    }

    private MasqueH2Carrier pickInteractiveCarrier() {
        MasqueH2Carrier c0 = slot0;
        if (c0 != null && c0.isOpen()) return c0;
        MasqueH2Carrier c1 = slot1;
        if (c1 != null && c1.isOpen()) {
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            if (!suspendedForWarpTun && now >= nextReconnectAtMs) {
                triggerSlot0DialIfNeeded(false);
            }
            return c1;
        }
        return null;
    }

    private MasqueH2Carrier pickCarrierForFlow(boolean bulk) {
        if (bulk) {
            MasqueH2Carrier c1 = slot1;
            if (c1 != null && c1.isOpen()) {
                synchronized (stateLock) {
                    slot1LastActivityMs = MasqueTcpFlow.NetPacketCodec.nowMs();
                }
                return c1;
            }
            triggerSlot1LazyDial();
            MasqueH2Carrier c0 = slot0;
            if (c0 != null && c0.isOpen()) return c0;
            return null;
        }
        return pickInteractiveCarrier();
    }

    private MasqueH2Carrier awaitAnyCarrier(long timeoutMs) {
        long deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (carrierReadyLock) {
            while (running && online) {
                MasqueH2Carrier c0 = slot0;
                if (c0 != null && c0.isOpen()) return c0;
                MasqueH2Carrier c1 = slot1;
                if (c1 != null && c1.isOpen()) return c1;
                long remMs = (deadlineNs - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) break;
                try {
                    carrierReadyLock.wait(Math.min(remMs, 250L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return null;
    }

    private int allocEphemeralTcpPort(byte[] dstIp, int dstPort) {
        FlowKeyScratch scratch = flowKeyScratch.get();
        MasqueTcpFlow.FlowKey probe = (dstIp.length == 16) ? scratch.v6 : scratch.v4;
        for (int tries = 0; tries < 256; tries++) {
            int p = nextEphemeralPort.getAndIncrement();
            if (p > 64_500) {
                nextEphemeralPort.compareAndSet(p + 1, 49_152);
                p = 49_152 + Math.floorMod(p, 15_000);
            }
            if (!tcpFlows.containsKey(probe.reset(dstIp, 0, dstPort, p))) {
                return p;
            }
        }
        int p = nextEphemeralPort.getAndIncrement();
        return 49_152 + Math.floorMod(p, 15_000);
    }

    public static boolean isBulkDestination(byte[] dstIp, String host, int dstPort) {
        if (dstPort == 53 || dstPort == 123 || dstPort == 3478) return false;
        if (host != null && !host.isEmpty()) {
            String h = host.toLowerCase(Locale.US);
            if (h.equals("api.telegram.org") || h.endsWith(".telegram.org")) {
                return h.contains("-1.") || h.contains("cdn");
            }
            if (h.contains("telegram-cdn.org") || h.contains("cdn")) return true;
        }
        if (dstIp != null && (dstIp.length == 4 || dstIp.length == 16)) {
            String ip = MasqueTcpFlow.NetPacketCodec.formatIp(dstIp, 0, dstIp.length);
            if (ColgramTelegramDcAddresses.isCdnHost(ip)) return true;
            int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(ip);
            if (signedDc > 0) return false;
            if (signedDc < 0) return true;
        }
        return dstPort == 80 || dstPort == 443;
    }

    private void onTimerTick(long gen) {
        if (!running || gen != timerGen.get()) return;
        timerNextFireAtMs = 0L;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        boolean fgActive = foreground && screenOn;

        long minFlowDelayMs = Long.MAX_VALUE;
        boolean hasFastFlow = false;
        boolean hasSlot0Flow = false;
        boolean hasSlot1Flow = false;
        MasqueH2Carrier c0 = slot0;
        MasqueH2Carrier c1 = slot1;

        for (MasqueTcpFlow f : tcpFlows.values()) {
            long flowDelay = f.checkTimerNextDelayMs(now);
            if (!f.isOpen()) {
                tcpFlows.remove(f.getFlowKeyObj(), f);
                continue;
            }
            if (flowDelay < minFlowDelayMs) {
                minFlowDelayMs = flowDelay;
            }
            if (flowDelay <= FAST_TIMER_MS) {
                hasFastFlow = true;
            }
            MasqueH2Carrier fc = f.getCarrier();
            if (fc == c0) hasSlot0Flow = true;
            else if (fc == c1) hasSlot1Flow = true;
        }

        boolean hasUdpRelays = MasqueUdpSession.getActiveRelayCount() > 0;
        boolean hasAnyFlow = hasSlot0Flow || hasSlot1Flow || hasUdpRelays;
        boolean suspended = this.suspendedForWarpTun;

        MasqueH2Carrier closeIdleC0 = null;
        MasqueH2Carrier closeIdleC1 = null;
        String closeIdleC1Reason = null;

        if (c0 != null && c0.isOpen()) {
            if (suspended && !hasSlot0Flow && !hasUdpRelays) {
                synchronized (stateLock) {
                    if (slot0 == c0 && suspendedForWarpTun) {
                        slot0 = null;
                        slot0HealthVerified = false;
                        closeIdleC0 = c0;
                    }
                }
            } else {
                if (!slot0HealthVerified && c0.hasPostOpenRx()) {
                    markCarrierHealthyIfVerified(c0);
                }
                c0.checkWatchdog(now, fgActive, hasSlot0Flow || hasUdpRelays);
            }
        }
        if (c1 != null && c1 != c0 && c1.isOpen()) {
            if (suspended && !hasSlot1Flow) {
                synchronized (stateLock) {
                    if (slot1 == c1 && suspendedForWarpTun) {
                        slot1 = null;
                        slot1HealthVerified = false;
                        closeIdleC1 = c1;
                        closeIdleC1Reason = "warp-tun-suspended";
                    }
                }
            } else {
                if (!slot1HealthVerified && c1.hasPostOpenRx()) {
                    markCarrierHealthyIfVerified(c1);
                }
                c1.checkWatchdog(now, fgActive, hasSlot1Flow);
                if (!hasSlot1Flow) {
                    synchronized (stateLock) {
                        boolean idleExpired = slot1LastActivityMs > 0L
                                && now >= slot1LastActivityMs
                                && (now - slot1LastActivityMs) >= BULK_CARRIER_IDLE_CLOSE_MS;
                        if (idleExpired && slot1 == c1) {
                            slot1 = null;
                            slot1HealthVerified = false;
                            closeIdleC1 = c1;
                            closeIdleC1Reason = "bulk-idle";
                        }
                    }
                } else {
                    synchronized (stateLock) {
                        slot1LastActivityMs = now;
                    }
                }
            }
        }
        if (closeIdleC0 != null) {
            closeIdleC0.close("warp-tun-suspended");
        }
        if (closeIdleC1 != null) {
            closeIdleC1.close(closeIdleC1Reason);
        }

        long minCarrierDelayMs = Long.MAX_VALUE;
        MasqueH2Carrier live0 = slot0;
        MasqueH2Carrier live1 = slot1;
        if (live0 != null && live0.isOpen()) {
            minCarrierDelayMs = Math.min(minCarrierDelayMs, live0.nextWatchdogDelayMs(now, fgActive));
        }
        if (live1 != null && live1 != live0 && live1.isOpen()) {
            minCarrierDelayMs = Math.min(minCarrierDelayMs, live1.nextWatchdogDelayMs(now, fgActive));
        }

        boolean needDial = false;
        long nextDelayMs;
        synchronized (stateLock) {
            if (!running || gen != timerGen.get()) return;
            boolean c0Open = isCarrierOpen(slot0);
            if (!c0Open && online && !suspendedForWarpTun && (foreground || hasAnyFlow) && !slot0DialInFlight) {
                boolean cooldownOk = lastCarrierFailMs == 0L
                        || (now >= lastCarrierFailMs && (now - lastCarrierFailMs) >= CARRIER_FAIL_COOLDOWN_MS);
                if (cooldownOk && now >= nextReconnectAtMs) {
                    needDial = true;
                }
            }
            if (!hasSlot1Flow && isCarrierOpen(slot1) && slot1LastActivityMs > 0L) {
                long bulkIdleRem = Math.max(250L, (slot1LastActivityMs + BULK_CARRIER_IDLE_CLOSE_MS) - now);
                minCarrierDelayMs = Math.min(minCarrierDelayMs, bulkIdleRem);
            }
            if (hasFastFlow) {
                nextDelayMs = FAST_TIMER_MS;
            } else if (slot0DialInFlight || slot1DialInFlight) {
                nextDelayMs = ACTIVE_QUIET_TIMER_MS;
            } else {
                long deadlineMs = Math.min(minFlowDelayMs, minCarrierDelayMs);
                if (!c0Open && online && !suspendedForWarpTun && (foreground || hasAnyFlow)) {
                    long reconnectRem = 0L;
                    if (nextReconnectAtMs > now) {
                        reconnectRem = nextReconnectAtMs - now;
                    }
                    if (lastCarrierFailMs > 0L && now >= lastCarrierFailMs) {
                        long cdRem = (lastCarrierFailMs + CARRIER_FAIL_COOLDOWN_MS) - now;
                        if (cdRem > reconnectRem) reconnectRem = cdRem;
                    }
                    if (needDial) {
                        deadlineMs = Math.min(deadlineMs, ACTIVE_QUIET_TIMER_MS);
                    } else if (reconnectRem > 0L) {
                        deadlineMs = Math.min(deadlineMs, Math.max(250L, reconnectRem));
                    }
                }
                long capMs = (!online || suspendedForWarpTun || (!foreground && !hasAnyFlow))
                        ? MasqueH2Carrier.PING_INTERVAL_BG_MS
                        : (fgActive ? MasqueH2Carrier.PING_INTERVAL_FG_MS : MasqueH2Carrier.PING_INTERVAL_BG_MS);
                nextDelayMs = Math.max(FAST_TIMER_MS, Math.min(deadlineMs, capMs));
            }
        }

        if (needDial) {
            triggerSlot0DialIfNeeded(false);
        }
        scheduleTimerTick(nextDelayMs);
    }

    private void wakeTimerFast() {
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        long nextAt = this.timerNextFireAtMs;
        if (nextAt > 0L && nextAt <= now + FAST_TIMER_MS + 10L) {
            return;
        }
        scheduleTimerTick(FAST_TIMER_MS);
    }

    private void scheduleTimerTick(long delayMs) {
        synchronized (stateLock) {
            ScheduledExecutorService sched = this.timer;
            if (!running || sched == null || sched.isShutdown()) return;
            long effectiveDelay = Math.max(1L, delayMs);
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            long gen = timerGen.incrementAndGet();
            if (timerFuture != null) {
                timerFuture.cancel(false);
            }
            try {
                timerFuture = sched.schedule(() -> onTimerTick(gen),
                        effectiveDelay, TimeUnit.MILLISECONDS);
                timerNextFireAtMs = now + effectiveDelay;
            } catch (RejectedExecutionException ignored) {
                timerNextFireAtMs = 0L;
            }
        }
    }

    private void abortAllFlows(String reason) {
        for (Map.Entry<MasqueTcpFlow.FlowKey, MasqueTcpFlow> e : tcpFlows.entrySet()) {
            MasqueTcpFlow f = e.getValue();
            f.abort(reason);
            tcpFlows.remove(e.getKey(), f);
        }
    }

    private void markCarrierHealthyIfVerified(MasqueH2Carrier carrier) {
        if (carrier == null || !carrier.hasPostOpenRx()) return;
        synchronized (stateLock) {
            boolean verifySlot0 = (slot0 == carrier && !slot0HealthVerified);
            boolean verifySlot1 = (slot1 == carrier && !slot1HealthVerified);
            if (!verifySlot0 && !verifySlot1) return;
            if (verifySlot0) {
                slot0HealthVerified = true;
                lastCarrierFailMs = 0L;
                reconnectStep = 0;
                nextReconnectAtMs = 0L;
                lastZeroRxTlsMode = null;
            }
            if (verifySlot1) {
                slot1HealthVerified = true;
                if (!isCarrierOpen(slot0)) {
                    lastZeroRxTlsMode = null;
                }
            }
            String edge = carrier.getEdgeIp();
            if (edge != null && !edge.isEmpty()) {
                lastWorkingEdgeIp = edge;
            }
            if (carrier.getTlsMode() != null) {
                lastWorkingTlsMode = carrier.getTlsMode();
                verifiedTlsModeLocked = true;
            }
        }
    }

    private static boolean carrierNeedsZeroRxTick(MasqueH2Carrier c) {
        return c != null && c.isOpen() && ((!c.hasPostOpenRx() && c.getTxBytes() > 0L) || c.hasPendingPing());
    }

    private static boolean isCarrierOpen(MasqueH2Carrier c) {
        return c != null && c.isOpen();
    }

    private static ServerSocket bindLoopbackOnce(int preferredPort) {
        int port = preferredPort > 0 ? preferredPort : DEFAULT_LOCAL_PORT;
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), SERVER_BACKLOG);
            return ss;
        } catch (BindException busy) {
            try {
                ServerSocket fallback = new ServerSocket();
                fallback.setReuseAddress(true);
                fallback.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), SERVER_BACKLOG);
                return fallback;
            } catch (IOException ignored) {
                return null;
            }
        } catch (IOException ignored) {
            return null;
        }
    }

    private static int parsePort(String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65_535) ? p : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static void sendSocksReply(OutputStream out, int rep) throws IOException {
        out.write(new byte[]{5, (byte) (rep & 0xFF), 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("socks-eof");
        return b;
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException("socks-eof");
            off += n;
        }
        return buf;
    }

    private static void abortSocketFast(Socket s) {
        if (s == null) return;
        try {
            s.setSoLinger(true, 0);
        } catch (Throwable ignored) {}
        closeQuietly(s);
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {}
    }

    private static ThreadPoolExecutor newWorkerPool(String prefix, int maxThreads) {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                maxThreads,
                maxThreads,
                WORKER_IDLE_TIMEOUT_S,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(WORKER_QUEUE_CAP),
                daemonFactory(prefix));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger idx = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + idx.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    private static final class FlowKeyScratch {
        final MasqueTcpFlow.FlowKey v4 = MasqueTcpFlow.FlowKey.newLookupKey(4);
        final MasqueTcpFlow.FlowKey v6 = MasqueTcpFlow.FlowKey.newLookupKey(16);
    }

    private final class EnginePacketHandler implements MasqueH2Carrier.PacketHandler {
        private final ThreadLocal<ArrayList<MasqueTcpFlow>> batchAckFlows =
                ThreadLocal.withInitial(() -> new ArrayList<>(4));

        @Override
        public void onInboundIpPacket(MasqueH2Carrier carrier, byte[] pkt, int off, int len) {
            if (pkt == null || off < 0 || len < 20 || off + len > pkt.length) return;
            if (((!slot0HealthVerified && carrier == slot0)
                    || (!slot1HealthVerified && carrier == slot1))
                    && carrier.hasPostOpenRx()) {
                markCarrierHealthyIfVerified(carrier);
            }
            int ver = (pkt[off] >>> 4) & 0x0F;
            if (ver == 4) {
                int ihl = (pkt[off] & 0x0F) * 4;
                if (ihl < 20 || len < ihl) return;
                int proto = pkt[off + 9] & 0xFF;
                if (proto == 6 && len >= ihl + 20) {
                    int sport = ((pkt[off + ihl] & 0xFF) << 8) | (pkt[off + ihl + 1] & 0xFF);
                    int dport = ((pkt[off + ihl + 2] & 0xFF) << 8) | (pkt[off + ihl + 3] & 0xFF);
                    MasqueTcpFlow.FlowKey key = flowKeyScratch.get().v4.reset(pkt, off + 12, sport, dport);
                    MasqueTcpFlow flow = tcpFlows.get(key);
                    if (flow != null && flow.getCarrier() == carrier) {
                        if (flow.onInboundPacket(pkt, off, len)) {
                            recordBatchAckFlow(flow);
                        }
                    }
                } else if (proto == 17 && len >= ihl + 8) {
                    MasqueUdpSession.dispatchInboundUdp(pkt, off, len);
                }
            } else if (ver == 6) {
                if (len < 40) return;
                int nextHdr = pkt[off + 6] & 0xFF;
                if (nextHdr == 6 && len >= 60) {
                    int sport = ((pkt[off + 40] & 0xFF) << 8) | (pkt[off + 41] & 0xFF);
                    int dport = ((pkt[off + 42] & 0xFF) << 8) | (pkt[off + 43] & 0xFF);
                    MasqueTcpFlow.FlowKey key = flowKeyScratch.get().v6.reset(pkt, off + 8, sport, dport);
                    MasqueTcpFlow flow = tcpFlows.get(key);
                    if (flow != null && flow.getCarrier() == carrier) {
                        if (flow.onInboundPacket(pkt, off, len)) {
                            recordBatchAckFlow(flow);
                        }
                    }
                }
            }
        }

        private void recordBatchAckFlow(MasqueTcpFlow flow) {
            ArrayList<MasqueTcpFlow> pending = batchAckFlows.get();
            if (!pending.contains(flow)) {
                pending.add(flow);
            }
        }

        @Override
        public void onInboundBatchEnd(MasqueH2Carrier carrier) {
            ArrayList<MasqueTcpFlow> pending = batchAckFlows.get();
            int n = pending.size();
            if (n == 0) return;
            boolean anyStillPending = false;
            try {
                for (int i = 0; i < n; i++) {
                    MasqueTcpFlow f = pending.get(i);
                    f.flushPendingAck();
                    if (f.needsFastTimer()) {
                        anyStillPending = true;
                    }
                }
            } finally {
                pending.clear();
            }
            if (anyStillPending) {
                wakeTimerFast();
            }
        }

        @Override
        public void onCarrierClosed(MasqueH2Carrier carrier, String reason) {
            boolean wasSlot0 = false;
            boolean wasSlot1 = false;
            boolean needReconnect = false;
            long backoffWaitMs = 0L;
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            long lifeMs = Math.max(0L, now - carrier.getOpenedAtMs());
            long rxB = carrier.getRxBytes();
            boolean hasRx = carrier.hasPostOpenRx();
            boolean benign = isBenignCloseReason(reason);
            synchronized (stateLock) {
                if (slot0 == carrier) {
                    slot0 = null;
                    slot0HealthVerified = false;
                    wasSlot0 = true;
                }
                if (slot1 == carrier) {
                    slot1 = null;
                    slot1HealthVerified = false;
                    wasSlot1 = true;
                }
                if (wasSlot1 && running && online && !benign && hasRx && lifeMs >= VERIFIED_CARRIER_MIN_LIFE_MS) {
                    String edge = carrier.getEdgeIp();
                    if (edge != null && !edge.isEmpty()) {
                        lastWorkingEdgeIp = edge;
                    }
                    if (carrier.getTlsMode() != null) {
                        lastWorkingTlsMode = carrier.getTlsMode();
                        verifiedTlsModeLocked = true;
                    }
                }
                if (wasSlot0 && running && online && !benign) {
                    if (hasRx && lifeMs >= VERIFIED_CARRIER_MIN_LIFE_MS) {
                        lastCarrierFailMs = 0L;
                        reconnectStep = 0;
                        nextReconnectAtMs = 0L;
                        lastZeroRxTlsMode = null;
                        String edge = carrier.getEdgeIp();
                        if (edge != null && !edge.isEmpty()) {
                            lastWorkingEdgeIp = edge;
                        }
                        if (carrier.getTlsMode() != null) {
                            lastWorkingTlsMode = carrier.getTlsMode();
                            verifiedTlsModeLocked = true;
                        }
                    } else if (!hasRx) {
                        lastCarrierFailMs = now;
                        long[] steps = foreground ? BACKOFF_FG_MS : BACKOFF_BG_MS;
                        int step = Math.min(reconnectStep, steps.length - 1);
                        backoffWaitMs = steps[step];
                        if (!foreground && reconnectStep >= 2) {
                            backoffWaitMs = Math.max(30_000L, Math.min(60_000L, backoffWaitMs));
                        }
                        reconnectStep = Math.min(reconnectStep + 1, steps.length - 1);
                        nextReconnectAtMs = now + backoffWaitMs;
                        edgeCursor = (edgeCursor + 1) & 3;
                        MasqueH2Carrier liveSlot1 = slot1;
                        if (liveSlot1 != null && liveSlot1.isOpen() && liveSlot1.hasPostOpenRx()) {
                            String s1Edge = liveSlot1.getEdgeIp();
                            if (s1Edge != null && !s1Edge.isEmpty()) {
                                lastWorkingEdgeIp = s1Edge;
                            }
                            if (liveSlot1.getTlsMode() != null && liveSlot1.getTlsMode() != carrier.getTlsMode()) {
                                lastWorkingTlsMode = liveSlot1.getTlsMode();
                                verifiedTlsModeLocked = true;
                            }
                            if (foreground && backoffWaitMs > 8_000L) {
                                backoffWaitMs = 8_000L;
                                nextReconnectAtMs = now + backoffWaitMs;
                            }
                        } else {
                            MasqueTlsDialer.TlsMode failedMode = carrier.getTlsMode();
                            if (failedMode != null) {
                                lastZeroRxTlsMode = failedMode;
                                if (lastWorkingTlsMode == failedMode) {
                                    MasqueIdentityStore.ProtectSocket p = socketProtector;
                                    boolean nativeOk = (p == null || p.supportsFdProtect())
                                            && MasqueTlsDialer.isNativeDesyncAvailable();
                                    lastWorkingTlsMode = nextTlsModeAfterFailure(failedMode, nativeOk);
                                    verifiedTlsModeLocked = false;
                                }
                            }
                            if (lastWorkingEdgeIp != null && lastWorkingEdgeIp.equals(carrier.getEdgeIp())) {
                                lastWorkingEdgeIp = "";
                            }
                        }
                    }
                }
                if (!running) {
                    state = State.STOPPED;
                    activeEdgeIp = "";
                } else if (!online) {
                    state = State.OFFLINE;
                    activeEdgeIp = "";
                } else if (isCarrierOpen(slot0)) {
                    activeEdgeIp = slot0.getEdgeIp();
                    state = State.CONNECTED;
                } else if (isCarrierOpen(slot1)) {
                    activeEdgeIp = slot1.getEdgeIp();
                    state = State.CONNECTED;
                } else if (wasSlot0 && !benign && !hasRx && backoffWaitMs > 0L) {
                    activeEdgeIp = "";
                    state = State.UNREACHABLE;
                } else {
                    activeEdgeIp = "";
                    state = State.CONNECTING;
                }
                if (wasSlot0 && running && online && !suspendedForWarpTun && (foreground || !tcpFlows.isEmpty())) {
                    needReconnect = true;
                }
            }
            int slotIdx = wasSlot0 ? 0 : (wasSlot1 ? 1 : -1);
            safeLog("slot=" + slotIdx + " CLOSED " + carrier.getEdgeIp() + ":" + carrier.getEdgePort()
                    + " mode=" + carrier.getTlsMode() + " reason=" + reason
                    + " lifeMs=" + lifeMs + " rxB=" + rxB
                    + " rxF=" + carrier.getPostOpenRxFrames()
                    + " txB=" + carrier.getTxBytes() + " rttMs=" + carrier.getLastPingRttMs()
                    + (backoffWaitMs > 0L ? (" nextBackoffMs=" + backoffWaitMs) : ""));
            for (Map.Entry<MasqueTcpFlow.FlowKey, MasqueTcpFlow> e : tcpFlows.entrySet()) {
                MasqueTcpFlow f = e.getValue();
                if (f.getCarrier() == carrier) {
                    f.abort("carrier-closed");
                    tcpFlows.remove(e.getKey(), f);
                }
            }
            if (needReconnect) {
                long delayMs = (backoffWaitMs > 0L && tcpFlows.isEmpty() && !isCarrierOpen(slot1))
                        ? Math.min(MasqueH2Carrier.PING_INTERVAL_BG_MS, Math.max(250L, backoffWaitMs))
                        : ACTIVE_QUIET_TIMER_MS;
                scheduleTimerTick(delayMs);
            }
        }
    }

    private final class EngineFlowListener implements MasqueTcpFlow.FlowListener {
        @Override
        public void onFlowClosed(MasqueTcpFlow flow, String reason) {
            tcpFlows.remove(flow.getFlowKeyObj(), flow);
        }

        @Override
        public void onBytesTx(long count) {
            if (count > 0L) bytesToTarget.addAndGet(count);
        }

        @Override
        public void onBytesRx(long count) {
            if (count > 0L) bytesFromTarget.addAndGet(count);
        }

        @Override
        public void onTxQueued() {
            wakeTimerFast();
        }
    }
}
