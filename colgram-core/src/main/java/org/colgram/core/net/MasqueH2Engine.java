package org.colgram.core.net;

import android.content.Context;

import org.colgram.core.ColgramPowerGuard;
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
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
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
    private static final int MAX_WORKERS = 128;
    private static final int MAX_IO_WORKERS = MAX_WORKERS * 2;
    private static final long WORKER_IDLE_TIMEOUT_S = 30L;
    private static final int MAX_DIAL_WORKERS = 24;
    private static final long ENROL_BUDGET_MS = 8_000L;
    private static final int EDGE_DIAL_TIMEOUT_MS = 5_000;
    private static final int PER_MODE_DIAL_CAP_MS = 4_500;
    private static final long PHASE1_RACE_TIMEOUT_MS = 6_500L;
    private static final long PHASE2_RACE_TIMEOUT_MS = 7_500L;
    private static final long[] DUAL_STACK_STAGGER_MS = {0L, 40L, 80L, 160L, 350L, 650L};
    private static final long[] SINGLE_EDGE_STAGGER_MS = {0L, 80L, 200L, 350L};
    private static final long[] BACKOFF_FG_MS = {1_000L, 4_000L, 5_000L, 6_000L, 8_000L};
    private static final long[] DIAL_FAIL_BACKOFF_FG_MS = {1_000L, 2_500L, 5_000L, 10_000L, 20_000L};
    private static final long[] BACKOFF_BG_MS = {
            5_000L, 15_000L, 30_000L, 60_000L, 120_000L
    };
    private static final long BACKOFF_BG_MAX_MS = 120_000L;
    private static final long CARRIER_FAIL_COOLDOWN_MS = 1_000L;
    private static final long VERIFIED_CARRIER_MIN_LIFE_MS = 15_000L;
    private static final long SUSTAINED_PAYLOAD_RX_BYTES = 65_536L;
    private static final long MIN_VERIFIED_MAIN_DC_PAYLOAD_RX_BYTES = 1_024L;
    private static final long STALLED_EDGE_DEPRIORITIZE_TTL_MS = 90_000L;
    private static final int ALL_EDGES_DEGRADED_THRESHOLD = 4;
    private static final int PERSISTENT_DIAL_FAIL_THRESHOLD = 2;
    private static final int MISSING_V6_DC24_ZERO_RX_THRESHOLD = 2;
    private static final long NETWORK_SWAP_DEBOUNCE_MS = 600L;
    // CryoRadio (CG64/CG64.4): tighten idle bulk carrier teardown & suppress 305ms churn
    static final long BULK_CARRIER_IDLE_CLOSE_CELL_MS = 30_000L;
    static final long BULK_CARRIER_IDLE_CLOSE_WIFI_MS = 60_000L;
    private static final long BULK_CARRIER_IDLE_CLOSE_MS = BULK_CARRIER_IDLE_CLOSE_WIFI_MS;
    private static final long SLOT1_BULK_BURST_WINDOW_MS = 10_000L;
    private static final long SLOT1_DEMAND_FRESH_MS = 10_000L;
    private static final long SLOT1_REDIAL_COOLDOWN_MS = 5_000L;
    private static final long WAKE_PING_QUIET_MS = 30_000L;
    private static final long FAST_TIMER_MS = 125L;
    private static final long WAKE_TIMER_FAST_DEBOUNCE_MS = 50L;
    private static final long ACTIVE_QUIET_TIMER_MS = 1_000L;
    private static final int COPY_BUF_BYTES = 32_768;
    private static final int COPY_BUF_POOL_CAP = 24;
    private static final ConcurrentLinkedQueue<byte[]> COPY_BUF_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger POOLED_COPY_BUF_COUNT = new AtomicInteger(0);
    // CryoRadio adaptive keepalive tier constants (invariant: tcpIdleSec >= h2PingMs/1000 + 15)
    static final int KEEPALIVE_FG_IDLE_SEC = 40;
    static final int KEEPALIVE_FG_INTVL_SEC = 10;
    static final int KEEPALIVE_FG_CNT = 3;
    static final int KEEPALIVE_FG_USER_TIMEOUT_MS = 18_000;
    static final int KEEPALIVE_BG_IDLE_SEC = 70;
    static final int KEEPALIVE_BG_INTVL_SEC = 15;
    static final int KEEPALIVE_BG_CNT = 3;
    static final int KEEPALIVE_BG_USER_TIMEOUT_MS = 20_000;
    static final int KEEPALIVE_OFF_IDLE_SEC = 105;
    static final int KEEPALIVE_DOZE_IDLE_SEC = 195;
    static final int KEEPALIVE_OFF_INTVL_SEC = 20;
    static final int KEEPALIVE_OFF_CNT = 3;
    static final int KEEPALIVE_OFF_USER_TIMEOUT_MS = 20_000;
    private static final long[] KEEPALIVE_TIER_FG = {
            KEEPALIVE_FG_IDLE_SEC, KEEPALIVE_FG_INTVL_SEC, KEEPALIVE_FG_CNT,
            KEEPALIVE_FG_USER_TIMEOUT_MS, MasqueH2Carrier.PING_INTERVAL_FG_MS
    };
    private static final long[] KEEPALIVE_TIER_BG = {
            KEEPALIVE_BG_IDLE_SEC, KEEPALIVE_BG_INTVL_SEC, KEEPALIVE_BG_CNT,
            KEEPALIVE_BG_USER_TIMEOUT_MS, MasqueH2Carrier.PING_INTERVAL_BG_MS
    };
    private static final long[] KEEPALIVE_TIER_SCREEN_OFF = {
            KEEPALIVE_OFF_IDLE_SEC, KEEPALIVE_OFF_INTVL_SEC, KEEPALIVE_OFF_CNT,
            KEEPALIVE_OFF_USER_TIMEOUT_MS, MasqueH2Carrier.PING_INTERVAL_SCREEN_OFF_MS
    };
    private static final long[] KEEPALIVE_TIER_DOZE = {
            KEEPALIVE_DOZE_IDLE_SEC, KEEPALIVE_OFF_INTVL_SEC, KEEPALIVE_OFF_CNT,
            KEEPALIVE_OFF_USER_TIMEOUT_MS, MasqueH2Carrier.PING_INTERVAL_DOZE_MS
    };
    private static final long FLOW_HANDSHAKE_TIMEOUT_MS = 7_500L;
    private static final long CARRIER_WAIT_TIMEOUT_MS = 7_500L;
    private static final long FIRST_LAUNCH_CARRIER_WAIT_TIMEOUT_MS = 9_000L;
    private static final String PREFS_MASQUE = "colgram_warp_masque";
    private static final String KEY_LAST_EDGE_PREFIX = "h2_last_edge_";
    private static final String KEY_LAST_MODE_PREFIX = "h2_last_mode_";
    private static final long UNREACHABLE_CARRIER_WAIT_MS = 400L;
    static final long BULK_WEDGED_SILENT_RX_MS = 20_000L;
    private static final long V6_UPGRADE_BACKOFF_MS = 10_000L;
    private static final long V6_UPGRADE_PROMPT_BACKOFF_MS = 5_000L;
    private static final long PIN_MISMATCH_NEG_CACHE_TTL_MS = 8L * 60_000L;
    private static final int DEFAULT_TUNNEL_IPV4 = 0xAC100002; // 172.16.0.2

    private static final String STATUS_CONNECTING = "\u041f\u043e\u0434\u043a\u043b\u044e\u0447\u0435\u043d\u0438\u0435 \u043a WARP MASQUE\u2026";
    private static final String STATUS_OFFLINE = "\u041d\u0435\u0442 \u0441\u0435\u0442\u0438";
    private static final String STATUS_UNREACHABLE = "\u0421\u0435\u0440\u0432\u0435\u0440 WARP \u043d\u0435\u0434\u043e\u0441\u0442\u0443\u043f\u0435\u043d";
    private static final String STATUS_STOPPED = "\u041e\u0441\u0442\u0430\u043d\u043e\u0432\u043b\u0435\u043d\u043e";

    private static final MasqueH2Engine INSTANCE = new MasqueH2Engine();
    private static volatile Runnable onConnectedListener;

    private final Object stateLock = new Object();
    private final Object carrierReadyLock = new Object();
    private final ConcurrentHashMap<MasqueTcpFlow.FlowKey, MasqueTcpFlow> tcpFlows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> edgePinMismatchUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> edgeStalledUntilMs = new ConcurrentHashMap<>();
    private final ThreadLocal<FlowKeyScratch> flowKeyScratch = ThreadLocal.withInitial(FlowKeyScratch::new);
    private final AtomicInteger nextEphemeralPort = new AtomicInteger(49_152);
    private final AtomicLong bytesToTarget = new AtomicLong(0L);
    private final AtomicLong bytesFromTarget = new AtomicLong(0L);
    private final AtomicLong relayedConnections = new AtomicLong(0L);
    private final AtomicLong lastAnyFlowRxMs = new AtomicLong(0L);
    private final AtomicLong lastSlot0FlowRxMs = new AtomicLong(0L);
    private final AtomicLong lastMainDcRxMs = new AtomicLong(0L);
    private final AtomicInteger consecutiveUnhealthyCloses = new AtomicInteger(0);
    private final AtomicInteger slot1ConsecutiveUnhealthyCloses = new AtomicInteger(0);
    private final AtomicInteger consecutiveDialFailures = new AtomicInteger(0);
    private final AtomicInteger missingV6Dc24ZeroRxStreak = new AtomicInteger(0);
    private final AtomicLong unreachableSinceMs = new AtomicLong(0L);
    private final AtomicLong timerGen = new AtomicLong(0L);
    private final AtomicLong swapGen = new AtomicLong(0L);

    private volatile Context appContext;
    private volatile boolean running;
    private volatile boolean bound;
    private volatile int boundPort;
    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile ScheduledExecutorService timer;
    private volatile ThreadPoolExecutor ioWorkers;
    private volatile Semaphore ioFlowSlots;
    private volatile ThreadPoolExecutor dialWorkers;

    private volatile State state = State.STOPPED;
    private volatile boolean online = true;
    private volatile boolean cellular;
    private volatile boolean foreground = safeIsAppInForeground();
    private volatile boolean screenOn = true;
    private volatile boolean suspendedForWarpTun;
    private static volatile boolean suspendedForExternalVpn;
    private volatile boolean v6UnreachableForNetwork;

    private volatile MasqueIdentityStore.Identity identity;
    private volatile MasqueIdentityStore.Identity pendingIdentity;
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
    private volatile long slot1DemandAtMs;
    private volatile long slot1ClosedBulkIdleAtMs;
    private volatile String slot1AvoidEdgeIp = "";
    private volatile long slot1AvoidEdgeUntilMs;
    private final AtomicInteger slot1MediaStallStreak = new AtomicInteger(0);
    private volatile long slot1MediaStallLastAtMs;
    private volatile long slot1BypassUntilMs;
    private static final long SLOT1_MEDIA_STALL_WINDOW_MS = 45_000L;
    private static final long SLOT1_MEDIA_BYPASS_TTL_MS = 60_000L;
    private volatile MasqueH2Carrier lastKeepaliveSlot0Carrier;
    private volatile long[] lastKeepaliveSlot0Tier;
    private volatile MasqueH2Carrier lastKeepaliveSlot1Carrier;
    private volatile long[] lastKeepaliveSlot1Tier;
    private long lastCarrierFailMs;
    private volatile int reconnectStep;
    private volatile long nextReconnectAtMs;
    private volatile long dialEpoch;
    private long slot0DialEpoch;
    private long slot1DialEpoch;
    private AtomicBoolean dialEpochCancel = new AtomicBoolean(false);
    private Set<Socket> dialEpochSockets = ConcurrentHashMap.newKeySet();
    private Set<Runnable> dialEpochAbortHooks = ConcurrentHashMap.newKeySet();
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

    public static synchronized boolean start(Context ctx, boolean initialCellular) {
        INSTANCE.seedInitialTransportInternal(initialCellular);
        return INSTANCE.startInternal(ctx, DEFAULT_LOCAL_PORT);
    }

    public static synchronized boolean start(Context ctx, int preferredPort) {
        return INSTANCE.startInternal(ctx, preferredPort);
    }

    public static void seedInitialTransport(boolean isCellular) {
        INSTANCE.seedInitialTransportInternal(isCellular);
    }

    private void seedInitialTransportInternal(boolean isCellular) {
        synchronized (stateLock) {
            this.cellular = isCellular;
            MasqueTlsDialer.setCellularHint(isCellular);
            if (this.lastWorkingEdgeIp == null || this.lastWorkingEdgeIp.isEmpty()) {
                loadPersistedWorkingEdgeLocked(isCellular);
            }
        }
    }

    private static boolean safeIsAppInForeground() {
        try {
            return org.colgram.core.ColgramUiBridge.isAppInForeground()
                    || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void setPhysicalNetworkIpv6Available(Boolean available) {
        if (available == null) return;
        synchronized (INSTANCE.stateLock) {
            if (Boolean.FALSE.equals(available)) {
                INSTANCE.v6UnreachableForNetwork = true;
            } else {
                INSTANCE.v6UnreachableForNetwork = false;
            }
        }
    }

    private static boolean safeIsAlwaysBackgroundEnabled() {
        try {
            return org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String transportPrefSuffix(boolean isCellular) {
        return isCellular ? "cell" : "wifi";
    }

    private void loadPersistedWorkingEdgeLocked(boolean isCellular) {
        Context ctx = this.appContext;
        if (ctx == null) return;
        try {
            android.content.SharedPreferences prefs =
                    ctx.getSharedPreferences(PREFS_MASQUE, Context.MODE_PRIVATE);
            if (prefs == null) return;
            String suffix = transportPrefSuffix(isCellular);
            String edge = org.colgram.core.ColgramConfig.safeGetString(
                    prefs, KEY_LAST_EDGE_PREFIX + suffix, "");
            String modeStr = org.colgram.core.ColgramConfig.safeGetString(
                    prefs, KEY_LAST_MODE_PREFIX + suffix, "");
            if (edge != null && !edge.trim().isEmpty()) {
                this.lastWorkingEdgeIp = edge.trim();
            }
            if (modeStr != null && !modeStr.trim().isEmpty()) {
                try {
                    this.lastWorkingTlsMode = MasqueTlsDialer.TlsMode.valueOf(modeStr.trim());
                } catch (IllegalArgumentException ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private void persistWorkingEdgeAndMode(boolean isCellular, String edgeIp, MasqueTlsDialer.TlsMode mode) {
        Context ctx = this.appContext;
        if (ctx == null || edgeIp == null || edgeIp.isEmpty() || mode == null) return;
        try {
            android.content.SharedPreferences prefs =
                    ctx.getSharedPreferences(PREFS_MASQUE, Context.MODE_PRIVATE);
            if (prefs == null) return;
            String suffix = transportPrefSuffix(isCellular);
            prefs.edit()
                    .putString(KEY_LAST_EDGE_PREFIX + suffix, edgeIp)
                    .putString(KEY_LAST_MODE_PREFIX + suffix, mode.name())
                    .apply();
        } catch (Throwable ignored) {}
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

    public static int getBoundPort() {
        return INSTANCE.boundPort;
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

    /** Monotonic ms timestamp of the last real application-payload RX on any TCP flow (0 if none). */
    public static long getLastAnyFlowRxMs() {
        return INSTANCE.lastAnyFlowRxMs.get();
    }

    /** Monotonic ms timestamp of the last real application-payload RX on an interactive/Main-DC TCP flow (0 if none). */
    public static long getLastMainDcRxMs() {
        return INSTANCE.lastMainDcRxMs.get();
    }

    /** Milliseconds elapsed since the last real TCP flow payload RX, or {@code -1L} if never observed. */
    public static long getLastFlowRxAgeMs() {
        long last = INSTANCE.lastAnyFlowRxMs.get();
        if (last <= 0L) return -1L;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        return now >= last ? (now - last) : 0L;
    }

    /** Milliseconds elapsed since the last real interactive/Main-DC TCP flow payload RX, or {@code -1L} if never observed. */
    public static long getLastMainDcRxAgeMs() {
        long last = INSTANCE.lastMainDcRxMs.get();
        if (last <= 0L) return -1L;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        return now >= last ? (now - last) : 0L;
    }

    /**
     * CryoRadio (CG64): milliseconds elapsed since the most recent H2 PING ACK on any open
     * carrier ({@code slot0} or {@code slot1}), or {@code -1L} if no PING ACK has been observed
     * on the active carrier(s). Distinct from {@link #getLastFlowRxAgeMs()} (which strictly tracks
     * real TCP flow payload RX for CG63 {@code Updating...} detection).
     */
    public static long getLastPingAckAgeMs() {
        long newest = 0L;
        MasqueH2Carrier c0 = INSTANCE.slot0;
        if (c0 != null && c0.isOpen()) {
            long ack = c0.getLastPingAckMs();
            if (ack > newest) newest = ack;
        }
        MasqueH2Carrier c1 = INSTANCE.slot1;
        if (c1 != null && c1.isOpen()) {
            long ack = c1.getLastPingAckMs();
            if (ack > newest) newest = ack;
        }
        if (newest <= 0L) return -1L;
        long now = MasqueH2Carrier.monotonicMs();
        return now >= newest ? (now - newest) : 0L;
    }

    /** True iff real TCP flow payload RX occurred within {@code windowMs} (never satisfied by H2 PING). */
    public static boolean hasRecentFlowRxWithin(long windowMs) {
        if (windowMs <= 0L) return false;
        long age = getLastFlowRxAgeMs();
        return age >= 0L && age <= windowMs;
    }

    /** True iff any TCP flow currently riding {@code slot0} received payload RX within {@code windowMs}. */
    public static boolean hasRecentSlot0FlowRxWithin(long windowMs) {
        if (windowMs <= 0L) return false;
        MasqueH2Carrier c0 = INSTANCE.slot0;
        if (c0 == null || !c0.isOpen()) return false;
        long last = INSTANCE.lastSlot0FlowRxMs.get();
        if (last <= 0L) return false;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        long age = now >= last ? (now - last) : 0L;
        return age <= windowMs;
    }

    /** True iff missing {@code srcV6} has caused repeated DC2/DC4 IPv4 zero-RX failures. */
    public static boolean isMissingTunnelIpv6Degraded() {
        MasqueIdentityStore.Identity id = INSTANCE.identity;
        return INSTANCE.running && INSTANCE.online && !INSTANCE.isSuspended()
                && id != null && !id.hasTunnelIpv6()
                && INSTANCE.missingV6Dc24ZeroRxStreak.get() >= MISSING_V6_DC24_ZERO_RX_THRESHOLD;
    }

    public static int getMissingV6Dc24ZeroRxStreak() {
        return INSTANCE.missingV6Dc24ZeroRxStreak.get();
    }

    /** True iff real interactive/Main-DC TCP flow payload RX occurred within {@code windowMs} (never satisfied by H2 PING). */
    public static boolean hasRecentMainDcFlowRxWithin(long windowMs) {
        if (windowMs <= 0L) return false;
        long age = getLastMainDcRxAgeMs();
        return age >= 0L && age <= windowMs;
    }

    public static int getConsecutiveUnhealthyCloses() {
        return INSTANCE.consecutiveUnhealthyCloses.get();
    }

    public static boolean isAllEdgesDegraded() {
        return INSTANCE.consecutiveUnhealthyCloses.get() >= ALL_EDGES_DEGRADED_THRESHOLD;
    }

    public static int getConsecutiveDialFailures() {
        return INSTANCE.consecutiveDialFailures.get();
    }

    /**
     * Monotonic ms timestamp (same clock as {@link #getLastAnyFlowRxMs()}) when {@code slot=0}
     * first failed a full dial cycle while online and not suspended (0 if healthy/offline/suspended).
     */
    public static long getUnreachableSinceMs() {
        return INSTANCE.unreachableSinceMs.get();
    }

    /** Milliseconds elapsed since {@link #getUnreachableSinceMs()}, or {@code 0L} when not unreachable. */
    public static long getUnreachableDurationMs() {
        long since = INSTANCE.unreachableSinceMs.get();
        if (since <= 0L) return 0L;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        return now >= since ? (now - since) : 0L;
    }

    /**
     * CG64.5 RC-A/RC-B: True when MASQUE has either hit repeated unhealthy short/low-RX carrier
     * closes ({@link #isAllEdgesDegraded()}) OR failed {@code >= 2} full {@code slot=0} dial cycles
     * while online and not suspended. Cleared only on sustained healthy payload RX or
     * offline/suspended/network-change transitions (never on H2 PING-only open).
     */
    public static boolean isPersistentFailure() {
        return isAllEdgesDegraded()
                || INSTANCE.consecutiveDialFailures.get() >= PERSISTENT_DIAL_FAIL_THRESHOLD;
    }

    /**
     * CG64.5 RC-B: Read-only getter distinguishing a verified sustained {@code slot=0} carrier
     * (payload RX >= 64 KB or >= 15s with payload RX) from a brief H2 PING-only flicker.
     */
    public static boolean isSlot0HealthVerified() {
        MasqueH2Carrier c0 = INSTANCE.slot0;
        return c0 != null && c0.isOpen() && INSTANCE.slot0HealthVerified;
    }

    /**
     * UI health check for idle chats: true when slot0 is open with an ACKed H2 PING,
     * not in persistent failure, and either verified/recently receiving OR Telegram is connected
     * (without demanding a 64 KB bulk download on idle chats).
     */
    public static boolean isHealthyForUserUi() {
        MasqueH2Carrier c0 = INSTANCE.slot0;
        if (c0 == null || !c0.isOpen()) return false;
        if (isPersistentFailure()) return false;
        if (isSlot0HealthVerified() || hasRecentFlowRxWithin(60_000L)) return true;
        if (c0.getLastPingAckMs() <= 0L) return false;
        try {
            return org.colgram.core.ColgramProxyManager.isTelegramConnected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Aborts open interactive (non-bulk) flows that have sent application TX bytes without
     * receiving any subsequent application RX bytes for at least {@code silentMs}.
     */
    public static int reapWedgedInteractiveFlows(long silentMs) {
        return INSTANCE.reapWedgedInteractiveFlowsAt(MasqueTcpFlow.NetPacketCodec.nowMs(), silentMs);
    }

    /**
     * Forces immediate carrier rotation: clears {@code verifiedTlsModeLocked} and
     * {@code lastWorkingEdgeIp}, deprioritizes the currently active edge IP with bounded TTL,
     * advances {@code edgeCursor}, and schedules immediate handover/reconnect.
     */
    public static void forceRotateCarrier(String reason) {
        INSTANCE.handleForceRotateCarrier(reason);
    }

    /**
     * Rotates ONLY the bulk {@code slot1} carrier without disturbing a healthy {@code slot0}.
     */
    public static void forceRotateBulkCarrier(String reason) {
        INSTANCE.handleForceRotateBulkCarrier(reason);
    }

    /** Returns true when {@code slot1} is open or any bulk TCP flow is currently active. */
    public static boolean hasActiveBulkOrSlot1() {
        return isCarrierOpen(INSTANCE.slot1) || INSTANCE.hasAnyBulkFlow();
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

    /** Alias exposing latest positive observed H2 PING RTT across open carriers (0 if none). */
    public static long getObservedPingRttMs() {
        return getLastRttMs();
    }

    /**
     * Records a stalled small/avatar/media download so a degraded bulk {@code slot1}
     * temporarily yields media flows to a healthy {@code slot0} while rotating cleanly.
     */
    public static void onMediaDownloadStalled(int dcId) {
        INSTANCE.handleMediaDownloadStalled(dcId);
    }

    private static final long BULK_CARRIER_FG_IDLE_CLOSE_CELL_MS = 90_000L;
    private static final long BULK_CARRIER_FG_IDLE_CLOSE_WIFI_MS = 180_000L;
    private volatile long lastWarmBulkRequestAtMs = 0L;

    static long effectiveBulkIdleCloseMs(boolean cellular, boolean fgScreenOn) {
        if (fgScreenOn) {
            return cellular ? BULK_CARRIER_FG_IDLE_CLOSE_CELL_MS : BULK_CARRIER_FG_IDLE_CLOSE_WIFI_MS;
        }
        return cellular ? BULK_CARRIER_IDLE_CLOSE_CELL_MS : BULK_CARRIER_IDLE_CLOSE_WIFI_MS;
    }

    /** Proactively warms bulk carrier slot1 when opening sticker/emoji packs in foreground. */
    public static void warmBulkCarrierIfForeground() {
        INSTANCE.handleWarmBulkCarrierIfForeground();
    }

    private void handleWarmBulkCarrierIfForeground() {
        try {
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            if (now < slot1BypassUntilMs) return;
            long prev = lastWarmBulkRequestAtMs;
            if (prev > 0L && now >= prev && (now - prev) < 10_000L) return;
            Context ctx = this.appContext;
            if (ctx != null && org.colgram.core.ColgramPowerGuard.shouldThrottle(ctx)) return;
            synchronized (stateLock) {
                if (!running || !online || isSuspended() || !foreground || !screenOn) return;
                if (isCarrierOpen(slot1) || slot1DialInFlight) return;
                lastWarmBulkRequestAtMs = now;
                slot1DemandAtMs = now;
            }
            triggerSlot1LazyDial();
        } catch (Throwable ignored) {}
    }

    private void handleMediaDownloadStalled(int dcId) {
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        MasqueH2Carrier c0 = slot0;
        MasqueH2Carrier c1 = slot1;
        if (!isCarrierOpen(c1) || !hasBulkFlowOnCarrier(c1)) {
            return;
        }
        long prev = slot1MediaStallLastAtMs;
        if (prev > 0L && now >= prev && (now - prev) > SLOT1_MEDIA_STALL_WINDOW_MS) {
            slot1MediaStallStreak.set(0);
        }
        slot1MediaStallLastAtMs = now;
        int streak = slot1MediaStallStreak.incrementAndGet();
        boolean slot0Healthy = isCarrierOpen(c0) && (c0.hasPostOpenRx() || hasRecentSlot0FlowRxWithin(15_000L));
        if (streak >= 2 && isCarrierOpen(c1) && slot0Healthy) {
            slot1MediaStallStreak.set(0);
            slot1BypassUntilMs = now + SLOT1_MEDIA_BYPASS_TTL_MS;
            safeLog("slot=1 media stall dc=" + dcId + " streak=" + streak + " -> bypass to slot0 for 60s & rotate");
            handleForceRotateBulkCarrier("media-download-stall-dc" + dcId);
        }
    }

    private boolean hasBulkFlowOnCarrier(MasqueH2Carrier carrier) {
        if (carrier == null) return false;
        for (MasqueTcpFlow flow : tcpFlows.values()) {
            if (flow != null && flow.getCarrier() == carrier) {
                return true;
            }
        }
        return false;
    }

    boolean isSlot1BypassedForMediaForTest(long nowMs) {
        return nowMs < slot1BypassUntilMs;
    }

    void resetSlot1MediaStallForTest() {
        slot1MediaStallStreak.set(0);
        slot1MediaStallLastAtMs = 0L;
        slot1BypassUntilMs = 0L;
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

    public static String getLastWorkingEdgeIp() {
        String active = getActiveEdgeIp();
        if (active != null && !active.isEmpty()) {
            return active;
        }
        String last = INSTANCE.lastWorkingEdgeIp;
        return last != null ? last : "";
    }

    public static MasqueTlsDialer.TlsMode getLastWorkingTlsMode() {
        MasqueH2Carrier c0 = INSTANCE.slot0;
        if (c0 != null && c0.isOpen() && c0.getTlsMode() != null) {
            return c0.getTlsMode();
        }
        MasqueH2Carrier c1 = INSTANCE.slot1;
        if (c1 != null && c1.isOpen() && c1.getTlsMode() != null) {
            return c1.getTlsMode();
        }
        return INSTANCE.lastWorkingTlsMode;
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

    static boolean isForegroundScreenOn() {
        return INSTANCE.foreground && INSTANCE.screenOn;
    }

    public static void setCustomEdgeEndpoint(String hostPort) {
        INSTANCE.updateCustomEdgeEndpoint(hostPort);
    }

    public static void setOnConnectedListener(Runnable listener) {
        onConnectedListener = listener;
    }

    private static void notifyConnectedListener() {
        Runnable r = onConnectedListener;
        if (r != null) {
            try {
                r.run();
            } catch (Throwable ignored) {}
        }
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

    public static void setSuspendedForExternalVpn(boolean suspended) {
        INSTANCE.handleSuspendedForExternalVpn(suspended);
    }

    public static boolean isSuspendedForExternalVpn() {
        return suspendedForExternalVpn;
    }

    private boolean isSuspended() {
        return suspendedForWarpTun || suspendedForExternalVpn;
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
            if (id.hasTunnelIpv6()) {
                INSTANCE.missingV6Dc24ZeroRxStreak.set(0);
            }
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
            if (!isSuspended()) {
                triggerSlot0DialIfNeeded(false);
            }
            return true;
        }

        ServerSocket ss = bindLoopbackOnce(preferredPort);
        if (ss == null) {
            return false;
        }

        ThreadPoolExecutor io = newWorkerPool("masque-io", MAX_IO_WORKERS);
        Semaphore slots = new Semaphore(MAX_WORKERS);
        ThreadPoolExecutor dial = newWorkerPool("masque-dial", MAX_DIAL_WORKERS);
        ScheduledThreadPoolExecutor sched = new ScheduledThreadPoolExecutor(
                1, daemonFactory("masque-h2-timer"));
        sched.setRemoveOnCancelPolicy(true);

        synchronized (stateLock) {
            this.serverSocket = ss;
            this.boundPort = ss.getLocalPort();
            this.ioWorkers = io;
            this.ioFlowSlots = slots;
            this.dialWorkers = dial;
            this.timer = sched;
            this.bound = true;
            this.running = true;
            this.lastCarrierFailMs = 0L;
            this.reconnectStep = 0;
            this.nextReconnectAtMs = 0L;
            this.consecutiveUnhealthyCloses.set(0);
            this.consecutiveDialFailures.set(0);
            this.unreachableSinceMs.set(0L);
            this.slot1LastActivityMs = MasqueTcpFlow.NetPacketCodec.nowMs();
            this.slot1DemandAtMs = 0L;
            this.slot1ClosedBulkIdleAtMs = 0L;
            this.lastKeepaliveSlot0Carrier = null;
            this.lastKeepaliveSlot0Tier = null;
            this.lastKeepaliveSlot1Carrier = null;
            this.lastKeepaliveSlot1Tier = null;
            if (this.lastWorkingEdgeIp == null || this.lastWorkingEdgeIp.isEmpty()) {
                loadPersistedWorkingEdgeLocked(this.cellular);
            }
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
        accept.setUncaughtExceptionHandler((t, e) -> safeLog(
                "uncaught in " + (t != null ? t.getName() : "masque-h2-accept")
                        + ": " + (e != null ? e.getClass().getSimpleName() + ": " + e.getMessage() : "unknown")));
        this.acceptThread = accept;
        accept.start();

        if (online && !isSuspended()) {
            scheduleTimerTick(currentAdaptivePingIntervalMs());
            if (!isCarrierOpen(slot0)) {
                triggerSlot0DialIfNeeded(false);
            }
        }
        return true;
    }

    private void stopInternal() {
        ServerSocket ss;
        MasqueH2Carrier c0;
        MasqueH2Carrier c1;
        ScheduledExecutorService sched;
        ThreadPoolExecutor io;
        ThreadPoolExecutor dial;
        Thread accept;
        DetachedDialEpoch detachedEpoch;

        synchronized (stateLock) {
            running = false;
            bound = false;
            boundPort = 0;
            detachedEpoch = bumpDialEpochAndDetachLocked();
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
            lastKeepaliveSlot0Carrier = null;
            lastKeepaliveSlot0Tier = null;
            lastKeepaliveSlot1Carrier = null;
            lastKeepaliveSlot1Tier = null;
            sched = timer;
            timer = null;
            io = ioWorkers;
            ioWorkers = null;
            ioFlowSlots = null;
            dial = dialWorkers;
            dialWorkers = null;
            accept = acceptThread;
            acceptThread = null;
            activeEdgeIp = "";
            consecutiveDialFailures.set(0);
            unreachableSinceMs.set(0L);
            state = State.STOPPED;
        }

        abortDetachedDialEpoch(detachedEpoch);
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
        if (io != null) io.shutdownNow();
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
        lastAnyFlowRxMs.set(0L);
        lastSlot0FlowRxMs.set(0L);
        lastMainDcRxMs.set(0L);
        consecutiveUnhealthyCloses.set(0);
        slot1ConsecutiveUnhealthyCloses.set(0);
        consecutiveDialFailures.set(0);
        missingV6Dc24ZeroRxStreak.set(0);
        unreachableSinceMs.set(0L);
        synchronized (stateLock) {
            online = true;
            cellular = false;
            foreground = true;
            screenOn = true;
            suspendedForWarpTun = false;
            suspendedForExternalVpn = false;
            v6UnreachableForNetwork = false;
            identity = null;
            pendingIdentity = null;
            lastV6UpgradeAttemptMs = 0L;
            v6UpgradeInFlight.set(false);
            socketProtector = null;
            customEdgeHost = "";
            customEdgePort = 443;
            edgeCursor = 0;
            slot1LastActivityMs = 0L;
            slot1DemandAtMs = 0L;
            slot1ClosedBulkIdleAtMs = 0L;
            slot1AvoidEdgeIp = "";
            slot1AvoidEdgeUntilMs = 0L;
            lastKeepaliveSlot0Carrier = null;
            lastKeepaliveSlot0Tier = null;
            lastKeepaliveSlot1Carrier = null;
            lastKeepaliveSlot1Tier = null;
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
        edgeStalledUntilMs.clear();
        MasqueTlsDialer.clearSslContextCache();
        MasqueTlsDialer.setCellularHint(false);
        appContext = null;
        MasqueUdpSession.closeAll();
        MasqueUdpSession.clearCacheForTest();
        MasqueTcpFlow.clearRxRingPoolForTest();
        MasqueTcpFlow.clearTxSlabPoolForTest();
        clearCopyBufPoolForTest();
    }

    private void injectCarrierInternalForTest(int slot, MasqueH2Carrier carrier) {
        MasqueH2Carrier old;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        synchronized (stateLock) {
            if (slot == 0) {
                old = slot0;
                slot0 = carrier;
                if (carrier != null && carrier.isOpen()) {
                    slot0HealthVerified = isCarrierSustainedHealthy(carrier, now);
                    if (slot0HealthVerified) {
                        lastCarrierFailMs = 0L;
                        reconnectStep = 0;
                        nextReconnectAtMs = 0L;
                        consecutiveDialFailures.set(0);
                        unreachableSinceMs.set(0L);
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
                slot1HealthVerified = carrier != null && carrier.isOpen() && isCarrierSustainedHealthy(carrier, now);
                slot1LastActivityMs = now;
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
        DetachedDialEpoch detachedEpoch = null;
        boolean needWake = false;
        boolean changed;
        synchronized (stateLock) {
            changed = (this.suspendedForWarpTun != suspended);
            if (suspended) {
                this.suspendedForWarpTun = true;
                consecutiveDialFailures.set(0);
                unreachableSinceMs.set(0L);
                detachedEpoch = bumpDialEpochAndDetachLocked();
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
                boolean idleWedgedConnecting = running && online && !isSuspended()
                        && !isCarrierOpen(slot0) && !isCarrierOpen(slot1)
                        && !slot0DialInFlight && state == State.CONNECTING;
                if (wasSuspended || idleWedgedConnecting) {
                    lastCarrierFailMs = 0L;
                    reconnectStep = 0;
                    nextReconnectAtMs = 0L;
                    v6UnreachableForNetwork = false;
                    needWake = running && online && !isSuspended();
                }
            }
        }
        if (changed) {
            safeLog("suspendedForWarpTun=" + suspended + " extVpn=" + suspendedForExternalVpn
                    + " running=" + running + " online=" + online + " needWake=" + needWake);
        }
        abortDetachedDialEpoch(detachedEpoch);
        if (suspended) {
            synchronized (carrierReadyLock) {
                carrierReadyLock.notifyAll();
            }
        }
        if (idleC0 != null) {
            idleC0.close("warp-tun-suspended");
        }
        if (idleC1 != null && idleC1 != idleC0) {
            idleC1.close("warp-tun-suspended");
        }
        if (suspended && running) {
            // Event-driven: stop timer when suspended with no live carriers/flows.
            if (isCarrierOpen(slot0) || isCarrierOpen(slot1) || !tcpFlows.isEmpty()
                    || MasqueUdpSession.getActiveRelayCount() > 0) {
                scheduleTimerTick(currentAdaptivePingIntervalMs());
            } else {
                cancelTimerTickLockedSafe();
            }
        } else if (needWake) {
            handleWakePulse();
        }
    }

    private void handleSuspendedForExternalVpn(boolean suspended) {
        MasqueH2Carrier closeC0 = null;
        MasqueH2Carrier closeC1 = null;
        DetachedDialEpoch detachedEpoch = null;
        boolean needWake = false;
        boolean changed;
        synchronized (stateLock) {
            changed = (suspendedForExternalVpn != suspended);
            if (suspended) {
                suspendedForExternalVpn = true;
                consecutiveDialFailures.set(0);
                unreachableSinceMs.set(0L);
                detachedEpoch = bumpDialEpochAndDetachLocked();
                swapGen.incrementAndGet();
                if (pendingSwapFuture != null) {
                    pendingSwapFuture.cancel(false);
                    pendingSwapFuture = null;
                }
                closeC0 = slot0;
                slot0 = null;
                slot0HealthVerified = false;
                closeC1 = slot1;
                slot1 = null;
                slot1HealthVerified = false;
                activeEdgeIp = "";
                if (running) {
                    state = online ? State.CONNECTING : State.OFFLINE;
                }
            } else {
                boolean wasSuspended = suspendedForExternalVpn;
                suspendedForExternalVpn = false;
                boolean idleWedgedConnecting = running && online && !isSuspended()
                        && !isCarrierOpen(slot0) && !isCarrierOpen(slot1)
                        && !slot0DialInFlight && state == State.CONNECTING;
                if (wasSuspended || idleWedgedConnecting) {
                    lastCarrierFailMs = 0L;
                    reconnectStep = 0;
                    nextReconnectAtMs = 0L;
                    v6UnreachableForNetwork = false;
                    needWake = running && online && !isSuspended();
                }
            }
        }
        if (changed) {
            safeLog("suspendedForExternalVpn=" + suspended + " warpTun=" + suspendedForWarpTun
                    + " running=" + running + " online=" + online + " needWake=" + needWake);
        }
        abortDetachedDialEpoch(detachedEpoch);
        if (suspended) {
            synchronized (carrierReadyLock) {
                carrierReadyLock.notifyAll();
            }
            abortAllFlows("external-vpn-suspended");
            MasqueUdpSession.closeAll();
        }
        if (closeC0 != null) {
            closeC0.close("external-vpn-suspended");
        }
        if (closeC1 != null && closeC1 != closeC0) {
            closeC1.close("external-vpn-suspended");
        }
        if (suspended && running) {
            cancelTimerTickLockedSafe();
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
        ScheduledExecutorService sched = null;
        long mySwapGen = 0L;
        boolean needImmediateDial = false;
        DetachedDialEpoch detachedEpoch = null;
        MasqueH2Carrier deadC0 = null;
        MasqueH2Carrier deadC1 = null;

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
                detachedEpoch = bumpDialEpochAndDetachLocked();
                swapGen.incrementAndGet();
                consecutiveDialFailures.set(0);
                unreachableSinceMs.set(0L);
                if (running) state = State.OFFLINE;
            } else {
                boolean transportChanged = (wasCellular != isCellular);
                // Fresh online transition or new network handle aborts stale dials and clears
                // backoff & edge negative cache. Flipping only NOT_METERED on the same handle
                // (networkHandleChanged == false) must NOT trigger destructive carrier teardown.
                if (!wasOnline || networkHandleChanged) {
                    lastCarrierFailMs = 0L;
                    reconnectStep = 0;
                    nextReconnectAtMs = 0L;
                    lastZeroRxTlsMode = null;
                    v6UnreachableForNetwork = false;
                    edgePinMismatchUntilMs.clear();
                    edgeStalledUntilMs.clear();
                    consecutiveUnhealthyCloses.set(0);
                    consecutiveDialFailures.set(0);
                    missingV6Dc24ZeroRxStreak.set(0);
                    unreachableSinceMs.set(0L);
                    MasqueIdentityStore.resetOobDemotion();
                    detachedEpoch = bumpDialEpochAndDetachLocked();
                }
                if (networkHandleChanged) {
                    verifiedTlsModeLocked = false;
                    lastZeroRxTlsMode = null;
                    if (transportChanged) {
                        lastWorkingEdgeIp = "";
                        loadPersistedWorkingEdgeLocked(isCellular);
                    }
                }
                if (running && !isSuspended()) {
                    if (networkHandleChanged) {
                        // Trigger immediate handover/teardown on ANY networkHandleChanged (even if
                        // wasCellular == isCellular, fixing Hotspot <-> Cellular blackholes!).
                        swapGen.incrementAndGet();
                        deadC0 = slot0;
                        slot0 = null;
                        slot0HealthVerified = false;
                        deadC1 = slot1;
                        slot1 = null;
                        slot1HealthVerified = false;
                        activeEdgeIp = "";
                        needImmediateDial = true;
                        state = State.CONNECTING;
                    } else if (!isCarrierOpen(slot0)) {
                        needImmediateDial = true;
                        state = State.CONNECTING;
                    }
                }
            }
        }

        abortDetachedDialEpoch(detachedEpoch);
        if (deadC0 != null) {
            deadC0.close("network-handover");
        }
        if (deadC1 != null && deadC1 != deadC0) {
            deadC1.close("network-handover");
        }
        if (!isOnline) {
            synchronized (carrierReadyLock) {
                carrierReadyLock.notifyAll();
            }
            cancelTimerTickLockedSafe();
            return;
        }

        if (sched != null && mySwapGen > 0L) {
            final long expectedGen = mySwapGen;
            try {
                ScheduledFuture<?> f = sched.schedule(() -> {
                    if (!running || !online || isSuspended() || swapGen.get() != expectedGen) return;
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
            scheduleTimerTick(currentAdaptivePingIntervalMs());
        }
    }

    private void handleForeground() {
        synchronized (stateLock) {
            foreground = true;
            lastCarrierFailMs = 0L;
            reconnectStep = 0;
            nextReconnectAtMs = 0L;
        }
        retuneLiveCarriersKeepalive();
        handleWakePulse();
    }

    private void handleBackground() {
        MasqueH2Carrier emptySlot1 = null;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        synchronized (stateLock) {
            foreground = false;
            MasqueH2Carrier c1 = slot1;
            if (c1 != null && c1 != slot0 && !hasFlowsOnCarrier(c1)) {
                slot1 = null;
                slot1HealthVerified = false;
                slot1ClosedBulkIdleAtMs = now;
                emptySlot1 = c1;
            }
        }
        if (emptySlot1 != null) {
            emptySlot1.close("bulk-idle");
        }
        retuneLiveCarriersKeepalive();
        if (running) {
            boolean keepConnectingTimer = safeIsAlwaysBackgroundEnabled()
                    && online && !isSuspended()
                    && (slot0DialInFlight || state == State.CONNECTING);
            if (online && !isSuspended() && (isCarrierOpen(slot0) || isCarrierOpen(slot1)
                    || !tcpFlows.isEmpty() || MasqueUdpSession.getActiveRelayCount() > 0
                    || keepConnectingTimer)) {
                scheduleTimerTick(currentAdaptivePingIntervalMs());
            } else if (!slot0DialInFlight && !slot1DialInFlight) {
                cancelTimerTickLockedSafe();
            }
        }
    }

    private void handleScreenStateChanged(boolean isScreenOn) {
        MasqueH2Carrier emptySlot1 = null;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        synchronized (stateLock) {
            screenOn = isScreenOn;
            if (isScreenOn) {
                lastCarrierFailMs = 0L;
                reconnectStep = 0;
                nextReconnectAtMs = 0L;
            } else {
                MasqueH2Carrier c1 = slot1;
                if (c1 != null && c1 != slot0 && !hasFlowsOnCarrier(c1)) {
                    slot1 = null;
                    slot1HealthVerified = false;
                    slot1ClosedBulkIdleAtMs = now;
                    emptySlot1 = c1;
                }
            }
        }
        if (emptySlot1 != null) {
            emptySlot1.close("bulk-idle");
        }
        retuneLiveCarriersKeepalive();
        if (isScreenOn) {
            handleWakePulse();
        } else if (running) {
            if (online && !isSuspended() && (isCarrierOpen(slot0) || isCarrierOpen(slot1)
                    || !tcpFlows.isEmpty() || MasqueUdpSession.getActiveRelayCount() > 0)) {
                scheduleTimerTick(currentAdaptivePingIntervalMs());
            } else if (!slot0DialInFlight && !slot1DialInFlight) {
                cancelTimerTickLockedSafe();
            }
        }
    }

    /**
     * CryoRadio (CG64/CG64.4) adaptive keepalive tier selector (returns {@code [tcpIdleSec,
     * tcpIntvlSec, tcpCnt, userTimeoutMs, h2PingMs]}):
     * <ul>
     *   <li>FG active (screen-ON, cool, non-throttled): H2 PING 25s, TCP_KEEPIDLE 45s, USER_TIMEOUT 18s</li>
     *   <li>BG screen-ON / FG quiet or warm/throttled: H2 PING 55s, TCP_KEEPIDLE 75s, USER_TIMEOUT 20s</li>
     *   <li>Screen-OFF (normal): H2 PING 240s, TCP_KEEPIDLE 270s, USER_TIMEOUT 20s</li>
     *   <li>Screen-OFF + Doze / Cool-Lock / Power Saver: H2 PING 480s, TCP_KEEPIDLE 510s, USER_TIMEOUT 20s</li>
     * </ul>
     * Invariant: {@code tcpIdleSec >= (h2PingMs / 1000) + 15} across all tiers.
     */
    public static long[] computeCryoRadioKeepaliveTier(boolean foreground, boolean screenOn,
                                                       boolean dozeOrCoolLock, boolean fgQuiet) {
        if (!screenOn) {
            long pingMs = dozeOrCoolLock
                    ? MasqueH2Carrier.PING_INTERVAL_DOZE_MS
                    : MasqueH2Carrier.PING_INTERVAL_SCREEN_OFF_MS;
            long idleSec = dozeOrCoolLock
                    ? KEEPALIVE_DOZE_IDLE_SEC
                    : KEEPALIVE_OFF_IDLE_SEC;
            return new long[]{
                    idleSec,
                    KEEPALIVE_OFF_INTVL_SEC,
                    KEEPALIVE_OFF_CNT,
                    KEEPALIVE_OFF_USER_TIMEOUT_MS,
                    pingMs
            };
        }
        if (!foreground || fgQuiet || dozeOrCoolLock) {
            return new long[]{
                    KEEPALIVE_BG_IDLE_SEC,
                    KEEPALIVE_BG_INTVL_SEC,
                    KEEPALIVE_BG_CNT,
                    KEEPALIVE_BG_USER_TIMEOUT_MS,
                    MasqueH2Carrier.PING_INTERVAL_BG_MS
            };
        }
        return new long[]{
                KEEPALIVE_FG_IDLE_SEC,
                KEEPALIVE_FG_INTVL_SEC,
                KEEPALIVE_FG_CNT,
                KEEPALIVE_FG_USER_TIMEOUT_MS,
                MasqueH2Carrier.PING_INTERVAL_FG_MS
        };
    }

    private long[] currentKeepaliveTier() {
        Context ctx = appContext;
        boolean dozeOrCool = false;
        if (ctx != null) {
            try {
                dozeOrCool = ColgramPowerGuard.isDeviceIdle(ctx)
                        || ColgramPowerGuard.isCoolLockActive(ctx)
                        || ColgramPowerGuard.shouldThrottle(ctx);
            } catch (Throwable ignored) {}
        }
        if (!screenOn) {
            return dozeOrCool ? KEEPALIVE_TIER_DOZE : KEEPALIVE_TIER_SCREEN_OFF;
        }
        if (!foreground || dozeOrCool) {
            return KEEPALIVE_TIER_BG;
        }
        return KEEPALIVE_TIER_FG;
    }

    private long currentAdaptivePingIntervalMs() {
        return currentKeepaliveTier()[4];
    }

    private long currentBulkIdleCloseMs() {
        return effectiveBulkIdleCloseMs(cellular, foreground && screenOn);
    }

    private void applyKeepaliveTierToCarrier(MasqueH2Carrier carrier, long[] tier) {
        if (carrier == null || !carrier.isOpen() || tier == null || tier.length < 5) return;
        boolean isSlot0 = (carrier == slot0);
        boolean isSlot1 = (!isSlot0 && carrier == slot1);
        if (isSlot0 && lastKeepaliveSlot0Carrier == carrier && lastKeepaliveSlot0Tier == tier) {
            return;
        }
        if (isSlot1 && lastKeepaliveSlot1Carrier == carrier && lastKeepaliveSlot1Tier == tier) {
            return;
        }
        carrier.retuneKeepalive(
                (int) tier[0], (int) tier[1], (int) tier[2], (int) tier[3], tier[4]);
        if (isSlot0) {
            lastKeepaliveSlot0Carrier = carrier;
            lastKeepaliveSlot0Tier = tier;
        } else if (isSlot1) {
            lastKeepaliveSlot1Carrier = carrier;
            lastKeepaliveSlot1Tier = tier;
        }
    }

    /** Public trigger allowing power/thermal state buses to push keepalive retunes immediately. */
    public static void retuneKeepaliveForCurrentState() {
        INSTANCE.retuneLiveCarriersKeepalive();
    }

    private void retuneLiveCarriersKeepalive() {
        long[] tier = currentKeepaliveTier();
        applyKeepaliveTierToCarrier(slot0, tier);
        MasqueH2Carrier c1 = slot1;
        if (c1 != null && c1 != slot0) {
            applyKeepaliveTierToCarrier(c1, tier);
        }
    }

    private boolean hasAnyPendingUnrepliedTxOnCarrier(MasqueH2Carrier c) {
        if (c == null) return false;
        if (!c.hasPostOpenRx() && c.getTxBytes() > 0L) return true;
        for (MasqueTcpFlow f : tcpFlows.values()) {
            if (f != null && f.getCarrier() == c && f.isOpen() && f.getPendingReplySinceMs() > 0L) {
                return true;
            }
        }
        return false;
    }

    private void handleWakePulse() {
        if (!running || !online || isSuspended()) return;
        MasqueH2Carrier c0 = slot0;
        if (c0 != null && c0.isOpen()) {
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            long lastRx = c0.getLastRxMs();
            boolean pendingTx = hasAnyPendingUnrepliedTxOnCarrier(c0);
            if (pendingTx || lastRx <= 0L || (now >= lastRx && (now - lastRx) >= WAKE_PING_QUIET_MS)) {
                c0.sendPingNow();
            }
            long adaptivePingMs = currentAdaptivePingIntervalMs();
            long nextMs = c0.hasPendingPing()
                    ? Math.min(adaptivePingMs, c0.nextWatchdogDelayMs(now, foreground && screenOn, true))
                    : adaptivePingMs;
            MasqueH2Carrier c1 = slot1;
            if (c1 != null && c1 != c0 && c1.isOpen() && hasFlowsOnCarrier(c1)) {
                long lastRx1 = c1.getLastRxMs();
                boolean pendingTx1 = hasAnyPendingUnrepliedTxOnCarrier(c1);
                if (pendingTx1 || lastRx1 <= 0L || (now >= lastRx1 && (now - lastRx1) >= WAKE_PING_QUIET_MS)) {
                    c1.sendPingNow();
                }
                if (c1.hasPendingPing()) {
                    nextMs = Math.min(nextMs, c1.nextWatchdogDelayMs(now, foreground && screenOn, true));
                }
            }
            scheduleTimerTick(nextMs);
            return;
        }
        triggerSlot0DialIfNeeded(false);
        scheduleTimerTick(currentAdaptivePingIntervalMs());
    }

    int reapWedgedInteractiveFlowsAt(long nowMs, long silentMs) {
        if (silentMs <= 0L) return 0;
        int reaped = 0;
        for (Map.Entry<MasqueTcpFlow.FlowKey, MasqueTcpFlow> e : tcpFlows.entrySet()) {
            MasqueTcpFlow f = e.getValue();
            if (f == null || f.isBulk() || !f.isOpen()) continue;
            if (f.isWedgedSilentRxAt(nowMs, silentMs)) {
                if (!f.isIpv6() && f.getTotalRxBytes() == 0L && isTelegramDc2OrDc4Ipv4(f.copyDstIp())) {
                    MasqueIdentityStore.Identity curId = this.identity;
                    if (curId != null && !curId.hasTunnelIpv6()) {
                        missingV6Dc24ZeroRxStreak.incrementAndGet();
                        triggerAsyncV6UpgradeIfNeeded(true);
                    }
                }
                f.abort("wedged-silent-rx");
                tcpFlows.remove(e.getKey(), f);
                reaped++;
            }
        }
        if (reaped > 0) {
            safeLog("reapWedgedInteractiveFlows reaped=" + reaped + " silentMs=" + silentMs
                    + " remaining=" + tcpFlows.size());
        }
        return reaped;
    }

    int reapWedgedBulkFlowsAt(long nowMs, long silentMs) {
        if (silentMs <= 0L) return 0;
        MasqueH2Carrier c1 = slot1;
        int reaped = 0;
        int reapedOnSlot1 = 0;
        boolean hasHealthyFlowOnSlot1 = false;
        for (Map.Entry<MasqueTcpFlow.FlowKey, MasqueTcpFlow> e : tcpFlows.entrySet()) {
            MasqueTcpFlow f = e.getValue();
            if (f == null || !f.isOpen()) continue;
            if (!f.isBulk()) {
                if (c1 != null && f.getCarrier() == c1) {
                    hasHealthyFlowOnSlot1 = true;
                }
                continue;
            }
            if (f.isWedgedSilentRxAt(nowMs, silentMs)) {
                if (!f.isIpv6() && f.getTotalRxBytes() == 0L && isTelegramDc2OrDc4Ipv4(f.copyDstIp())) {
                    MasqueIdentityStore.Identity curId = this.identity;
                    if (curId != null && !curId.hasTunnelIpv6()) {
                        if (missingV6Dc24ZeroRxStreak.incrementAndGet() >= MISSING_V6_DC24_ZERO_RX_THRESHOLD) {
                            triggerAsyncV6UpgradeIfNeeded(true);
                        }
                    }
                }
                MasqueH2Carrier fc = f.getCarrier();
                f.abort("wedged-bulk-silent-rx");
                tcpFlows.remove(e.getKey(), f);
                reaped++;
                if (c1 != null && fc == c1) {
                    reapedOnSlot1++;
                }
            } else if (c1 != null && f.getCarrier() == c1) {
                hasHealthyFlowOnSlot1 = true;
            }
        }
        MasqueH2Carrier stalledSlot1 = null;
        if (reapedOnSlot1 > 0 && !hasHealthyFlowOnSlot1 && c1 != null && c1 != slot0
                && c1.isOpen() && isCarrierOpen(slot0)) {
            synchronized (stateLock) {
                if (slot1 == c1 && !hasFlowsOnCarrier(c1)) {
                    slot1 = null;
                    slot1HealthVerified = false;
                    slot1ClosedBulkIdleAtMs = 0L;
                    stalledSlot1 = c1;
                }
            }
        }
        if (stalledSlot1 != null) {
            stalledSlot1.close("bulk-carrier-stalled");
            safeLog("reapWedgedBulkFlows closed stalled slot1 edge=" + stalledSlot1.getEdgeIp()
                    + " reapedOnSlot1=" + reapedOnSlot1);
        }
        if (reaped > 0) {
            safeLog("reapWedgedBulkFlows reaped=" + reaped + " onSlot1=" + reapedOnSlot1
                    + " silentMs=" + silentMs + " remaining=" + tcpFlows.size());
        }
        return reaped;
    }

    private void handleForceRotateCarrier(String reason) {
        String why = (reason != null && !reason.isEmpty()) ? reason : "force-rotate";
        DetachedDialEpoch detachedEpoch = null;
        boolean hasOpenSlot0;
        boolean canDial;
        String currentEdge;
        synchronized (stateLock) {
            MasqueH2Carrier c0 = slot0;
            currentEdge = (c0 != null && c0.getEdgeIp() != null && !c0.getEdgeIp().isEmpty())
                    ? c0.getEdgeIp()
                    : activeEdgeIp;
            if (currentEdge != null && !currentEdge.isEmpty()) {
                recordStalledEdgeDeprioritize(currentEdge);
            }
            MasqueTlsDialer.TlsMode failedMode = (c0 != null) ? c0.getTlsMode() : lastWorkingTlsMode;
            if (failedMode != null) {
                lastZeroRxTlsMode = failedMode;
                MasqueIdentityStore.ProtectSocket p = socketProtector;
                boolean nativeOk = (p == null || p.supportsFdProtect())
                        && MasqueTlsDialer.isNativeDesyncAvailable();
                lastWorkingTlsMode = nextTlsModeAfterFailure(failedMode, nativeOk);
            }
            verifiedTlsModeLocked = false;
            lastWorkingEdgeIp = "";
            edgeCursor = (edgeCursor + 1) & 3;
            lastCarrierFailMs = 0L;
            nextReconnectAtMs = 0L;
            hasOpenSlot0 = isCarrierOpen(slot0);
            canDial = running && online && !isSuspended();
            if (canDial) {
                detachedEpoch = bumpDialEpochAndDetachLocked();
            }
        }
        abortDetachedDialEpoch(detachedEpoch);
        safeLog("forceRotateCarrier reason=" + why + " prevEdge=" + currentEdge
                + " hasOpenSlot0=" + hasOpenSlot0 + " canDial=" + canDial);
        if (canDial) {
            triggerSlot0DialIfNeeded(hasOpenSlot0);
            scheduleTimerTick(currentAdaptivePingIntervalMs());
        }
    }

    private void handleForceRotateBulkCarrier(String reason) {
        String why = (reason != null && !reason.isEmpty()) ? reason : "bulk-force-rotate";
        MasqueH2Carrier toClose = null;
        String avoidedEdge = null;
        boolean shouldRedial;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        synchronized (stateLock) {
            MasqueH2Carrier c1 = slot1;
            if (c1 != null && c1 != slot0) {
                avoidedEdge = c1.getEdgeIp();
                if (avoidedEdge != null && !avoidedEdge.isEmpty()) {
                    slot1AvoidEdgeIp = avoidedEdge;
                    slot1AvoidEdgeUntilMs = now + STALLED_EDGE_DEPRIORITIZE_TTL_MS;
                }
                slot1 = null;
                slot1HealthVerified = false;
                slot1ClosedBulkIdleAtMs = 0L;
                if (lastKeepaliveSlot1Carrier == c1) {
                    lastKeepaliveSlot1Carrier = null;
                    lastKeepaliveSlot1Tier = null;
                }
                toClose = c1;
            }
            slot1ConsecutiveUnhealthyCloses.incrementAndGet();
            shouldRedial = running && online && !isSuspended() && now >= slot1BypassUntilMs && hasAnyBulkFlow();
        }
        if (toClose != null) {
            toClose.close("bulk-force-rotate:" + why);
        }
        safeLog("forceRotateBulkCarrier reason=" + why + " prevSlot1Edge=" + avoidedEdge
                + " redial=" + shouldRedial);
        if (shouldRedial) {
            triggerSlot1LazyDial();
        }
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
            needSwap = changed && running && online && !isSuspended();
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

    private DetachedDialEpoch bumpDialEpochAndDetachLocked() {
        dialEpoch++;
        AtomicBoolean oldCancel = dialEpochCancel;
        Set<Socket> oldSockets = dialEpochSockets;
        Set<Runnable> oldAbortHooks = dialEpochAbortHooks;
        oldCancel.set(true);
        dialEpochCancel = new AtomicBoolean(false);
        dialEpochSockets = ConcurrentHashMap.newKeySet();
        dialEpochAbortHooks = ConcurrentHashMap.newKeySet();
        slot0DialInFlight = false;
        slot1DialInFlight = false;
        return new DetachedDialEpoch(oldSockets, oldAbortHooks);
    }

    private static void abortDetachedDialEpoch(DetachedDialEpoch detached) {
        if (detached == null) return;
        if (detached.abortHooks != null) {
            for (Runnable hook : detached.abortHooks) {
                if (hook != null) {
                    try {
                        hook.run();
                    } catch (Throwable ignored) {}
                }
            }
            detached.abortHooks.clear();
        }
        closeSocketsQuietly(detached.sockets);
    }

    private void triggerSlot0DialIfNeeded(boolean makeBeforeBreak) {
        ThreadPoolExecutor dial;
        int cursor;
        long epoch;
        AtomicBoolean epochCancel;
        Set<Socket> epochSockets;
        Set<Runnable> epochAbortHooks;
        synchronized (stateLock) {
            if (!running || !online || isSuspended() || slot0DialInFlight) return;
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
            slot0DialEpoch = epoch;
            epochCancel = dialEpochCancel;
            epochSockets = dialEpochSockets;
            epochAbortHooks = dialEpochAbortHooks;
            if (!makeBeforeBreak && !isCarrierOpen(slot1)) {
                state = State.CONNECTING;
            }
        }
        if (dial == null) {
            synchronized (stateLock) {
                if (epoch == slot0DialEpoch) slot0DialInFlight = false;
            }
            return;
        }
        try {
            dial.execute(() -> runDialTask(0, cursor, makeBeforeBreak, epoch,
                    epochCancel, epochSockets, epochAbortHooks, null));
        } catch (RejectedExecutionException ignored) {
            synchronized (stateLock) {
                if (epoch == slot0DialEpoch) slot0DialInFlight = false;
            }
        }
    }

    private void triggerSlot0DialWithIdentity(boolean makeBeforeBreak, MasqueIdentityStore.Identity overrideIdentity) {
        ThreadPoolExecutor dial;
        int cursor;
        long epoch;
        AtomicBoolean epochCancel;
        Set<Socket> epochSockets;
        Set<Runnable> epochAbortHooks;
        synchronized (stateLock) {
            if (!running || !online || isSuspended() || slot0DialInFlight) return;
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
            slot0DialEpoch = epoch;
            epochCancel = dialEpochCancel;
            epochSockets = dialEpochSockets;
            epochAbortHooks = dialEpochAbortHooks;
            if (!makeBeforeBreak && !isCarrierOpen(slot1)) {
                state = State.CONNECTING;
            }
        }
        if (dial == null) {
            synchronized (stateLock) {
                if (epoch == slot0DialEpoch) slot0DialInFlight = false;
            }
            return;
        }
        try {
            dial.execute(() -> runDialTask(0, cursor, makeBeforeBreak, epoch,
                    epochCancel, epochSockets, epochAbortHooks, overrideIdentity));
        } catch (RejectedExecutionException ignored) {
            synchronized (stateLock) {
                if (epoch == slot0DialEpoch) slot0DialInFlight = false;
            }
        }
    }

    private void triggerSlot1LazyDial() {
        triggerSlot1Dial(false, null);
    }

    private void triggerSlot1Dial(boolean makeBeforeBreak) {
        triggerSlot1Dial(makeBeforeBreak, null);
    }

    private void triggerSlot1Dial(boolean makeBeforeBreak, MasqueIdentityStore.Identity overrideIdentity) {
        ThreadPoolExecutor dial;
        int cursor;
        long epoch;
        AtomicBoolean epochCancel;
        Set<Socket> epochSockets;
        Set<Runnable> epochAbortHooks;
        synchronized (stateLock) {
            if (!running || !online || isSuspended() || slot1DialInFlight) return;
            if (!makeBeforeBreak) {
                if (!foreground || !screenOn) return;
                if (isCarrierOpen(slot1)) return;
                long now = MasqueTcpFlow.NetPacketCodec.nowMs();
                long prevClose = slot1ClosedBulkIdleAtMs;
                if (prevClose > 0L && now >= prevClose && (now - prevClose) < SLOT1_REDIAL_COOLDOWN_MS) {
                    return;
                }
            }
            slot1DialInFlight = true;
            dial = dialWorkers;
            cursor = (edgeCursor + 1) & 3;
            epoch = dialEpoch;
            slot1DialEpoch = epoch;
            epochCancel = dialEpochCancel;
            epochSockets = dialEpochSockets;
            epochAbortHooks = dialEpochAbortHooks;
        }
        if (dial == null) {
            synchronized (stateLock) {
                if (epoch == slot1DialEpoch) slot1DialInFlight = false;
            }
            return;
        }
        try {
            dial.execute(() -> runDialTask(1, cursor, makeBeforeBreak, epoch,
                    epochCancel, epochSockets, epochAbortHooks, overrideIdentity));
        } catch (RejectedExecutionException ignored) {
            synchronized (stateLock) {
                if (epoch == slot1DialEpoch) slot1DialInFlight = false;
            }
        }
    }

    private void runDialTask(int slot,
                             int cursor,
                             boolean makeBeforeBreak,
                             long epoch,
                             AtomicBoolean epochCancel,
                             Set<Socket> epochSockets,
                             Set<Runnable> epochAbortHooks,
                             MasqueIdentityStore.Identity overrideIdentity) {
        MasqueH2Carrier opened = null;
        MasqueIdentityStore.Identity openedIdentity = null;
        AtomicBoolean sawPrimaryAuthFailure = new AtomicBoolean(false);
        AtomicBoolean allAuthFailures = new AtomicBoolean(true);
        AtomicBoolean v6TcpUnreachable = new AtomicBoolean(this.v6UnreachableForNetwork);
        try {
            if (!shouldContinueDial(epoch) || (epochCancel != null && epochCancel.get())) {
                return;
            }
            if (slot == 1 && !makeBeforeBreak && (!foreground || !screenOn) && isCarrierOpen(slot0)) {
                return;
            }
            MasqueIdentityStore.Identity pending = (overrideIdentity != null) ? overrideIdentity : this.pendingIdentity;
            MasqueIdentityStore.Identity id = (pending != null) ? pending : ensureIdentity();
            if (id == null || !shouldContinueDial(epoch) || (epochCancel != null && epochCancel.get())) {
                return;
            }
            openedIdentity = id;
            String customHost = this.customEdgeHost;
            int customPort = this.customEdgePort;
            String preferredEdge = this.lastWorkingEdgeIp;
            if (slot == 0) {
                MasqueH2Carrier c1 = this.slot1;
                if (c1 != null && c1.isOpen() && isCarrierSustainedHealthy(c1, MasqueTcpFlow.NetPacketCodec.nowMs())) {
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
            edges = deprioritizeStalledEdges(edges);

            if (!foreground && safeIsAppInForeground()) {
                foreground = true;
            }
            boolean bgDial = (!foreground || !screenOn);
            int bgStep = bgDialRotationStep();
            String[] phase1Edges = selectPhase1Edges(edges);
            // CG64.4/CG64.5: Avoid parallel IPv4+IPv6 race in background or secondary slot=1 when
            // primary endpoint recently succeeded (eliminates wasted TLS handshakes & race-lost),
            // while rotating BG leg across IPv4/IPv6 + TLS modes so blocked endpoints never pin retries.
            List<DialLeg> phase1Legs = selectEffectivePhase1Legs(
                    slot, bgDial, phase1Edges, customHost, customPort);
            opened = raceDialLegs(phase1Legs, id, epoch, epochCancel, epochSockets, epochAbortHooks,
                    sawPrimaryAuthFailure, allAuthFailures, PHASE1_RACE_TIMEOUT_MS, v6TcpUnreachable);

            // Phase 2: fallback race (1 rotated leg in BG for battery; never skipped when Phase 1 had <= 1 leg).
            if (opened == null && shouldContinueDial(epoch) && !(slot == 0 && isCarrierOpen(slot1))
                    && !(bgDial && reconnectStep > 0 && phase1Legs.size() > 1)
                    && !(slot == 1 && !makeBeforeBreak && (!foreground || !screenOn) && isCarrierOpen(slot0))) {
                List<DialLeg> phase2Legs = buildPhase2Legs(edges, phase1Edges, customHost, customPort,
                        v6TcpUnreachable);
                if (bgDial && phase2Legs.size() > 1) {
                    DialLeg avoidPhase1 = phase1Legs.size() == 1 ? phase1Legs.get(0) : null;
                    phase2Legs = selectBgSingleLeg(phase2Legs, bgStep, avoidPhase1);
                }
                if (!phase2Legs.isEmpty()) {
                    opened = raceDialLegs(phase2Legs, id, epoch, epochCancel, epochSockets, epochAbortHooks,
                            sawPrimaryAuthFailure, allAuthFailures, PHASE2_RACE_TIMEOUT_MS, v6TcpUnreachable);
                }
            }

            if (opened == null && shouldContinueDial(epoch)
                    && sawPrimaryAuthFailure.get() && allAuthFailures.get()) {
                synchronized (stateLock) {
                    if (pending == null) {
                        identity = null;
                    } else if (pendingIdentity == pending) {
                        pendingIdentity = null;
                    }
                }
                edgePinMismatchUntilMs.clear();
                MasqueTlsDialer.clearSslContextCache();
                if (pending == null) {
                    try {
                        MasqueIdentityStore.clearCached(appContext);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable err) {
            safeLog("runDialTask error slot=" + slot + ": "
                    + err.getClass().getSimpleName() + ": " + err.getMessage());
        } finally {
            boolean slot1PreVerified = false;
            if (slot == 1 && opened != null && !opened.hasPostOpenRx()
                    && running && online && !isSuspended() && epoch == dialEpoch
                    && isCarrierOpen(slot0)) {
                boolean pingOk = false;
                try {
                    long prePingBudget = Math.max(3_500L, Math.min(7_000L, (long) PER_MODE_DIAL_CAP_MS * 2L));
                    if (cellular || getObservedPingRttMs() > 400L) {
                        opened.setInitialRttHintMs(Math.max(500L, getObservedPingRttMs()));
                    }
                    pingOk = opened.verifyPostOpenPingBlocking(prePingBudget);
                } catch (Throwable ignored) {}
                slot1PreVerified = true;
                safeLog("slot=1 pre-install-ping " + opened.getEdgeIp()
                        + ":" + opened.getEdgePort() + " mode=" + opened.getTlsMode()
                        + " pingOk=" + pingOk + " rttMs=" + opened.getLastPingRttMs());
                if (!pingOk && !opened.hasPostOpenRx()) {
                    String failedS1Edge = opened.getEdgeIp();
                    if (failedS1Edge != null && !failedS1Edge.isEmpty()) {
                        slot1AvoidEdgeIp = failedS1Edge;
                        slot1AvoidEdgeUntilMs = MasqueTcpFlow.NetPacketCodec.nowMs()
                                + STALLED_EDGE_DEPRIORITIZE_TTL_MS;
                    }
                    slot1ConsecutiveUnhealthyCloses.incrementAndGet();
                    opened.close("zero-rx-probe-failed");
                    opened = null;
                }
            }
            MasqueH2Carrier toCloseOld = null;
            boolean closeOpenedUnused = false;
            boolean promotedSlot1ToSlot0 = false;
            boolean notifyConnected = false;
            boolean notifyMediaRecovered = false;
            boolean logDialFail = false;
            boolean identitySwapped = false;
            boolean needSlot1IdentityHandover = false;
            MasqueIdentityStore.Identity swappedIdForSlot1 = null;
            DetachedDialEpoch abortedSlot0Epoch = null;
            String persistEdge = null;
            MasqueTlsDialer.TlsMode persistMode = null;
            boolean persistCellular = this.cellular;
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            synchronized (stateLock) {
                if (slot == 0) {
                    if (epoch == slot0DialEpoch) slot0DialInFlight = false;
                } else {
                    if (epoch == slot1DialEpoch) slot1DialInFlight = false;
                }

                if (opened != null) {
                    String openedEdgeIp = opened.getEdgeIp();
                    if (openedEdgeIp != null && openedEdgeIp.indexOf(':') >= 0) {
                        v6UnreachableForNetwork = false;
                    }
                    if (!running || !online || isSuspended() || epoch != dialEpoch) {
                        closeOpenedUnused = true;
                    } else if (slot == 0) {
                        opened.setBulkCarrier(false);
                        toCloseOld = slot0;
                        slot0 = opened;
                        if (openedIdentity != null && openedIdentity != this.identity) {
                            this.identity = openedIdentity;
                            MasqueUdpSession.setDefaultTunnelIpv4(openedIdentity.tunnelIpv4());
                            if (openedIdentity.hasTunnelIpv6()) {
                                missingV6Dc24ZeroRxStreak.set(0);
                            }
                            identitySwapped = true;
                            if (this.pendingIdentity == openedIdentity) {
                                this.pendingIdentity = null;
                            }
                            if (isCarrierOpen(slot1)) {
                                needSlot1IdentityHandover = true;
                                swappedIdForSlot1 = openedIdentity;
                            }
                        } else if (openedIdentity != null && this.pendingIdentity == openedIdentity) {
                            this.pendingIdentity = null;
                        }
                        // CG63 RC #1: Do NOT lock verifiedTlsModeLocked on PING-only open!
                        // Lock is promoted ONLY after sustained real payload RX (>= 64 KB or >= 15s with payload RX).
                        boolean sustained = isCarrierSustainedHealthy(opened, now);
                        slot0HealthVerified = sustained;
                        if (sustained) {
                            int prevUnhealthy = consecutiveUnhealthyCloses.getAndSet(0);
                            if (prevUnhealthy > 0) {
                                notifyMediaRecovered = true;
                            }
                            lastCarrierFailMs = 0L;
                            reconnectStep = 0;
                            nextReconnectAtMs = 0L;
                            lastZeroRxTlsMode = null;
                            consecutiveDialFailures.set(0);
                            unreachableSinceMs.set(0L);
                            String edge = opened.getEdgeIp();
                            if (edge != null && !edge.isEmpty()) {
                                lastWorkingEdgeIp = edge;
                                persistEdge = edge;
                                persistCellular = this.cellular;
                            }
                            if (opened.getTlsMode() != null) {
                                lastWorkingTlsMode = opened.getTlsMode();
                                persistMode = opened.getTlsMode();
                                verifiedTlsModeLocked = true;
                            }
                        }
                        activeEdgeIp = opened.getEdgeIp();
                        state = State.CONNECTED;
                        notifyConnected = true;
                    } else if (!isCarrierOpen(slot0) && opened.hasPostOpenRx()) {
                        opened.setBulkCarrier(false);
                        toCloseOld = slot0;
                        slot0 = opened;
                        if (openedIdentity != null && openedIdentity != this.identity) {
                            this.identity = openedIdentity;
                            MasqueUdpSession.setDefaultTunnelIpv4(openedIdentity.tunnelIpv4());
                            if (openedIdentity.hasTunnelIpv6()) {
                                missingV6Dc24ZeroRxStreak.set(0);
                            }
                            identitySwapped = true;
                            if (this.pendingIdentity == openedIdentity) {
                                this.pendingIdentity = null;
                            }
                        } else if (openedIdentity != null && this.pendingIdentity == openedIdentity) {
                            this.pendingIdentity = null;
                        }
                        boolean sustained = isCarrierSustainedHealthy(opened, now);
                        slot0HealthVerified = sustained;
                        if (sustained) {
                            int prevUnhealthy = consecutiveUnhealthyCloses.getAndSet(0);
                            if (prevUnhealthy > 0) {
                                notifyMediaRecovered = true;
                            }
                            lastCarrierFailMs = 0L;
                            reconnectStep = 0;
                            nextReconnectAtMs = 0L;
                            lastZeroRxTlsMode = null;
                            consecutiveDialFailures.set(0);
                            unreachableSinceMs.set(0L);
                            String edge = opened.getEdgeIp();
                            if (edge != null && !edge.isEmpty()) {
                                lastWorkingEdgeIp = edge;
                                persistEdge = edge;
                                persistCellular = this.cellular;
                            }
                            if (opened.getTlsMode() != null) {
                                lastWorkingTlsMode = opened.getTlsMode();
                                persistMode = opened.getTlsMode();
                                verifiedTlsModeLocked = true;
                            }
                        }
                        activeEdgeIp = opened.getEdgeIp();
                        state = State.CONNECTED;
                        promotedSlot1ToSlot0 = true;
                        notifyConnected = true;
                        if (slot0DialInFlight) {
                            abortedSlot0Epoch = bumpDialEpochAndDetachLocked();
                        }
                    } else {
                        // CG64.4: Do not install slot1 if app moved to BG/screen-off or bulk demand
                        // already ended before dial completed (prevents 305ms OPEN->bulk-idle churn).
                        long demandAt = slot1DemandAtMs;
                        boolean demandEnded = !makeBeforeBreak
                                && (!foreground || !screenOn
                                        || (!hasAnyBulkFlow() && (demandAt <= 0L
                                                || (now >= demandAt && (now - demandAt) >= SLOT1_DEMAND_FRESH_MS))));
                        if (demandEnded && isCarrierOpen(slot0)) {
                            closeOpenedUnused = true;
                        } else if (openedIdentity != null && this.identity != null
                                && openedIdentity != this.identity && isCarrierOpen(slot0)) {
                            closeOpenedUnused = true;
                        } else {
                            toCloseOld = slot1;
                            opened.setBulkCarrier(true);
                            slot1 = opened;
                            boolean sustained = isCarrierSustainedHealthy(opened, now);
                            slot1HealthVerified = sustained;
                            slot1LastActivityMs = now;
                            if (slot1PreVerified || opened.hasPostOpenRx()) {
                                notifyMediaRecovered = true;
                            }
                            if (sustained) {
                                slot1ConsecutiveUnhealthyCloses.set(0);
                                String edge = opened.getEdgeIp();
                                if (edge != null && !edge.isEmpty()) {
                                    lastWorkingEdgeIp = edge;
                                    persistEdge = edge;
                                    persistCellular = this.cellular;
                                }
                                if (opened.getTlsMode() != null) {
                                    lastWorkingTlsMode = opened.getTlsMode();
                                    persistMode = opened.getTlsMode();
                                    verifiedTlsModeLocked = true;
                                }
                            }
                            if (!isCarrierOpen(slot0)) {
                                activeEdgeIp = opened.getEdgeIp();
                            }
                            state = State.CONNECTED;
                        }
                    }
                } else if (slot == 0 && epoch == dialEpoch) {
                    if (makeBeforeBreak && isCarrierOpen(slot0)) {
                        // Keep the live carrier & old identity intact when a handover probe fails.
                        if (openedIdentity != null && this.pendingIdentity == openedIdentity) {
                            this.pendingIdentity = null;
                        }
                        state = State.CONNECTED;
                    } else {
                        logDialFail = true;
                        lastCarrierFailMs = now;
                        long[] steps = foreground ? DIAL_FAIL_BACKOFF_FG_MS : BACKOFF_BG_MS;
                        int step = Math.min(reconnectStep, steps.length - 1);
                        long waitMs = steps[step];
                        if (!foreground && reconnectStep >= 2) {
                            waitMs = Math.max(30_000L, Math.min(BACKOFF_BG_MAX_MS, waitMs));
                        }
                        reconnectStep = Math.min(reconnectStep + 1, steps.length - 1);
                        nextReconnectAtMs = now + waitMs;
                        verifiedTlsModeLocked = false;
                        if (lastWorkingEdgeIp != null && !lastWorkingEdgeIp.isEmpty()) {
                            recordStalledEdgeDeprioritize(lastWorkingEdgeIp);
                            lastWorkingEdgeIp = "";
                        }
                        edgeCursor = (edgeCursor + 1) & 3;
                        if (!running) {
                            state = State.STOPPED;
                        } else if (!online) {
                            state = State.OFFLINE;
                        } else if (isCarrierOpen(slot1)) {
                            state = State.CONNECTED;
                        } else {
                            if (!isSuspended() && !(epochCancel != null && epochCancel.get())) {
                                consecutiveDialFailures.incrementAndGet();
                                unreachableSinceMs.compareAndSet(0L, now > 0L ? now : 1L);
                            }
                            state = State.UNREACHABLE;
                        }
                    }
                }
            }
            if (persistEdge != null && persistMode != null) {
                persistWorkingEdgeAndMode(persistCellular, persistEdge, persistMode);
            }
            abortDetachedDialEpoch(abortedSlot0Epoch);
            if (opened != null && !closeOpenedUnused) {
                applyKeepaliveTierToCarrier(opened, currentKeepaliveTier());
                safeLog((promotedSlot1ToSlot0 ? "slot=1->0 PROMOTED " : ("slot=" + slot + " OPEN "))
                        + opened.getEdgeIp() + ":" + opened.getEdgePort()
                        + " mode=" + opened.getTlsMode()
                        + (makeBeforeBreak ? " (handover)" : "")
                        + (identitySwapped ? " (identity-swapped)" : ""));
            } else if (opened == null && slot == 0 && logDialFail) {
                safeLog("slot=0 FAIL state=" + state + " dialFails=" + consecutiveDialFailures.get()
                        + " nextRetryMs=" + (nextReconnectAtMs - now));
                try { org.colgram.core.ColgramProxyManager.nudgeV2OverlayWatchdogFast(); } catch (Throwable ignored) {}
            }
            if (closeOpenedUnused && opened != null) {
                opened.close("dial-cancelled");
            }
            if (toCloseOld != null && toCloseOld != opened) {
                toCloseOld.close(makeBeforeBreak ? "network-handover" : "replaced");
            }
            if (needSlot1IdentityHandover && swappedIdForSlot1 != null && running && online && !isSuspended()) {
                triggerSlot1Dial(true, swappedIdForSlot1);
            }
            synchronized (carrierReadyLock) {
                carrierReadyLock.notifyAll();
            }
            if (notifyConnected) {
                notifyConnectedListener();
            }
            if (notifyMediaRecovered) {
                notifyMediaTransportRecoveredSafe();
            }
            if (!slot1PreVerified && opened != null && !closeOpenedUnused && !opened.hasPostOpenRx()) {
                final MasqueH2Carrier toVerify = opened;
                final int verifySlot = promotedSlot1ToSlot0 ? 0 : slot;
                ThreadPoolExecutor verifyPool = this.dialWorkers;
                if (verifyPool != null && !verifyPool.isShutdown()) {
                    try {
                        verifyPool.execute(() -> {
                            try {
                                if (!toVerify.isOpen() || !running || !online || isSuspended()) {
                                    return;
                                }
                                long asyncPingBudget = Math.max(3_500L, Math.min(7_000L, (long) PER_MODE_DIAL_CAP_MS * 2L));
                                boolean pingOk = (cellular || getObservedPingRttMs() > 400L)
                                        ? toVerify.verifyPostOpenPingBlocking(asyncPingBudget)
                                        : toVerify.verifyPostOpenPingBlocking(2_500L);
                                safeLog("async-ping slot=" + verifySlot + " " + toVerify.getEdgeIp()
                                        + ":" + toVerify.getEdgePort() + " mode=" + toVerify.getTlsMode()
                                        + " pingOk=" + pingOk + " rttMs=" + toVerify.getLastPingRttMs());
                                if (!pingOk && toVerify.isOpen() && !toVerify.hasPostOpenRx()) {
                                    toVerify.close("zero-rx-probe-failed");
                                }
                            } catch (Throwable ignored) {}
                        });
                    } catch (RejectedExecutionException ignored) {}
                }
            }
            if (running) {
                boolean wantBgReconnect = (safeIsAlwaysBackgroundEnabled() || safeIsAppInForeground())
                        && state == State.UNREACHABLE && nextReconnectAtMs > now;
                if (!online || isSuspended()
                        || (!isCarrierOpen(slot0) && !isCarrierOpen(slot1)
                                && tcpFlows.isEmpty() && MasqueUdpSession.getActiveRelayCount() == 0
                                && !foreground && !wantBgReconnect && !slot0DialInFlight && !slot1DialInFlight)) {
                    cancelTimerTickLockedSafe();
                } else if (opened == null && slot == 0 && logDialFail && nextReconnectAtMs > now) {
                    scheduleTimerTick(Math.max(250L, nextReconnectAtMs - now));
                } else {
                    scheduleTimerTick(currentAdaptivePingIntervalMs());
                }
            }
        }
    }

    private static boolean hasDialLeg(List<DialLeg> legs, String edge, MasqueTlsDialer.TlsMode mode) {
        for (int i = 0; i < legs.size(); i++) {
            DialLeg l = legs.get(i);
            if (l.mode == mode && edge.equalsIgnoreCase(l.edge)) {
                return true;
            }
        }
        return false;
    }

    private static void addUniqueDialLeg(List<DialLeg> legs, String edge, int port,
                                         MasqueTlsDialer.TlsMode mode, long delayMs, boolean ipv6) {
        if (edge == null || edge.isEmpty() || mode == null) return;
        if (isSniRequiredEdge(edge) && mode == MasqueTlsDialer.TlsMode.NO_SNI) return;
        if (hasDialLeg(legs, edge, mode)) return;
        legs.add(new DialLeg(edge, port, mode, delayMs, ipv6));
    }

    private List<DialLeg> selectEffectivePhase1Legs(int slot,
                                                    boolean bgDial,
                                                    String[] phase1Edges,
                                                    String customHost,
                                                    int customPort) {
        if (slot == 1) {
            long nowMs = MasqueTcpFlow.NetPacketCodec.nowMs();
            String avoidEdge = this.slot1AvoidEdgeIp;
            boolean avoidActive = avoidEdge != null && !avoidEdge.isEmpty()
                    && nowMs < this.slot1AvoidEdgeUntilMs;
            boolean slot1Degraded = this.slot1ConsecutiveUnhealthyCloses.get() > 0;
            MasqueH2Carrier primary = this.slot0;
            String provenEdge = null;
            int provenPort = 443;
            MasqueTlsDialer.TlsMode provenMode = null;
            if (!slot1Degraded) {
                if (primary != null && primary.isOpen()) {
                    String e = primary.getEdgeIp();
                    if (e != null && !e.isEmpty() && !isEdgeNegativelyCached(e)
                            && !isEdgeStalledDeprioritized(e)
                            && !(avoidActive && e.equalsIgnoreCase(avoidEdge))) {
                        provenEdge = e;
                        provenPort = primary.getEdgePort() > 0 ? primary.getEdgePort() : 443;
                        provenMode = primary.getTlsMode();
                    }
                }
                if (provenEdge == null) {
                    String working = this.lastWorkingEdgeIp;
                    if (working != null && !working.isEmpty()
                            && !isEdgeNegativelyCached(working) && !isEdgeStalledDeprioritized(working)
                            && !(avoidActive && working.equalsIgnoreCase(avoidEdge))
                            && !(this.v6UnreachableForNetwork && working.indexOf(':') >= 0)) {
                        provenEdge = working;
                        provenPort = portForEdge(working, customHost, customPort);
                        provenMode = this.lastWorkingTlsMode;
                    }
                }
                if (provenEdge != null && provenMode != null) {
                    if (isSniRequiredEdge(provenEdge) && provenMode == MasqueTlsDialer.TlsMode.NO_SNI) {
                        provenMode = MasqueTlsDialer.TlsMode.RECORD_SPLIT;
                    }
                    return Collections.singletonList(
                            new DialLeg(provenEdge, provenPort, provenMode, 0L, provenEdge.indexOf(':') >= 0));
                }
            }
            if ((slot1Degraded || avoidActive) && phase1Edges != null && phase1Edges.length > 0) {
                List<DialLeg> full = buildPhase1Legs(phase1Edges, customHost, customPort);
                List<DialLeg> alt = new ArrayList<>(full.size() + 2);
                List<DialLeg> deferred = new ArrayList<>(full.size());
                String slot0Edge = (primary != null && primary.isOpen()) ? primary.getEdgeIp() : null;
                MasqueTlsDialer.TlsMode slot0Mode = (primary != null && primary.isOpen())
                        ? primary.getTlsMode() : null;
                for (int i = 0; i < full.size(); i++) {
                    DialLeg leg = full.get(i);
                    boolean isAvoided = (avoidActive && avoidEdge.equalsIgnoreCase(leg.edge))
                            || (slot0Edge != null && slot0Edge.equalsIgnoreCase(leg.edge)
                                    && leg.mode == slot0Mode);
                    if (isAvoided) {
                        deferred.add(leg);
                    } else {
                        alt.add(leg);
                    }
                }
                MasqueIdentityStore.ProtectSocket p = this.socketProtector;
                boolean nativeOk = (p == null || p.supportsFdProtect())
                        && MasqueTlsDialer.isNativeDesyncAvailable();
                for (int i = 0; i < phase1Edges.length; i++) {
                    String e = phase1Edges[i];
                    if (e == null || e.isEmpty() || isEdgeNegativelyCached(e)) continue;
                    if (avoidActive && e.equalsIgnoreCase(avoidEdge)) continue;
                    if (this.v6UnreachableForNetwork && e.indexOf(':') >= 0) continue;
                    MasqueTlsDialer.TlsMode altMode = slot0Mode != null
                            ? nextTlsModeAfterFailure(slot0Mode, nativeOk)
                            : MasqueTlsDialer.TlsMode.RECORD_SPLIT;
                    addUniqueDialLeg(alt, e, portForEdge(e, customHost, customPort), altMode,
                            DUAL_STACK_STAGGER_MS[Math.min(alt.size(), DUAL_STACK_STAGGER_MS.length - 1)],
                            e.indexOf(':') >= 0);
                }
                alt.addAll(deferred);
                if (!alt.isEmpty()) {
                    return alt;
                }
            }
        }
        List<DialLeg> full = buildPhase1Legs(phase1Edges, customHost, customPort);
        if (bgDial && full.size() > 1) {
            return selectBgSingleLeg(full, bgDialRotationStep(), null);
        }
        return full;
    }

    private int bgDialRotationStep() {
        int step = Math.max(0, this.reconnectStep);
        int dialFails = Math.max(0, consecutiveDialFailures.get());
        int unhealthy = Math.max(0, consecutiveUnhealthyCloses.get());
        return Math.max(step, Math.max(dialFails, unhealthy));
    }

    private static List<DialLeg> selectBgSingleLeg(List<DialLeg> legs, int step, DialLeg avoid) {
        if (legs == null || legs.isEmpty()) {
            return legs;
        }
        List<DialLeg> distinct = new ArrayList<>(legs.size());
        for (int i = 0; i < legs.size(); i++) {
            DialLeg cand = legs.get(i);
            if (cand == null) continue;
            if (!hasDialLeg(distinct, cand.edge, cand.mode)) {
                distinct.add(cand);
            }
        }
        if (distinct.isEmpty()) {
            return Collections.emptyList();
        }
        List<DialLeg> pool = distinct;
        if (avoid != null && distinct.size() > 1) {
            List<DialLeg> diffEdge = new ArrayList<>(distinct.size());
            List<DialLeg> diffPair = new ArrayList<>(distinct.size());
            for (int i = 0; i < distinct.size(); i++) {
                DialLeg cand = distinct.get(i);
                boolean sameEdge = cand.edge != null && cand.edge.equalsIgnoreCase(avoid.edge);
                if (!sameEdge) {
                    diffEdge.add(cand);
                }
                if (!sameEdge || cand.mode != avoid.mode) {
                    diffPair.add(cand);
                }
            }
            if (!diffEdge.isEmpty()) {
                pool = diffEdge;
            } else if (!diffPair.isEmpty()) {
                pool = diffPair;
            }
        }
        DialLeg chosen = pool.get(Math.floorMod(step, pool.size()));
        return Collections.singletonList(
                new DialLeg(chosen.edge, chosen.port, chosen.mode, 0L, chosen.ipv6));
    }

    private boolean hasAnyBulkFlow() {
        for (MasqueTcpFlow f : tcpFlows.values()) {
            if (f != null && f.isBulk() && f.isOpen()) {
                return true;
            }
        }
        return false;
    }

    private List<DialLeg> buildPhase1Legs(String[] phase1Edges, String customHost, int customPort) {
        List<DialLeg> legs = new ArrayList<>(6);
        if (phase1Edges == null || phase1Edges.length == 0) {
            return legs;
        }
        MasqueIdentityStore.ProtectSocket protector = this.socketProtector;
        boolean preferNativeOob = (protector == null || protector.supportsFdProtect())
                && MasqueTlsDialer.isNativeDesyncAvailable();
        boolean hasCustom = customHost != null && !customHost.isEmpty();

        String v6Edge = null;
        String v4Edge = null;
        if (!hasCustom) {
            for (String e : phase1Edges) {
                if (e == null || e.isEmpty()) continue;
                if ("2606:4700:103::".equalsIgnoreCase(e)) {
                    if (v6Edge == null) v6Edge = e;
                } else if (e.indexOf(':') < 0) {
                    if (v4Edge == null) v4Edge = e;
                }
            }
        }

        boolean v6Blocked = this.v6UnreachableForNetwork;
        boolean preferSplitOverOob = this.cellular || MasqueTlsDialer.getCellularHint()
                || MasqueIdentityStore.isOobDemoted()
                || this.lastZeroRxTlsMode == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT;
        MasqueTlsDialer.TlsMode effectiveZeroRx = this.lastZeroRxTlsMode != null
                ? this.lastZeroRxTlsMode
                : (MasqueIdentityStore.isOobDemoted() ? MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT : null);
        MasqueTlsDialer.TlsMode lockedMode = this.lastWorkingTlsMode;
        if (!hasCustom && this.verifiedTlsModeLocked && lockedMode != null) {
            String workingEdge = this.lastWorkingEdgeIp;
            boolean workingIsV6 = workingEdge != null && workingEdge.indexOf(':') >= 0;
            String primaryEdge = null;
            if (workingEdge != null && !workingEdge.isEmpty()
                    && !isEdgeNegativelyCached(workingEdge)
                    && !(v6Blocked && workingIsV6)) {
                primaryEdge = workingEdge;
            } else if (!v6Blocked && v6Edge != null) {
                primaryEdge = v6Edge;
            } else if (v4Edge != null) {
                primaryEdge = v4Edge;
            } else {
                primaryEdge = phase1Edges[0];
            }
            boolean primaryIsV6 = primaryEdge != null && primaryEdge.indexOf(':') >= 0;
            MasqueTlsDialer.TlsMode effectiveLocked = lockedMode;
            if (effectiveLocked == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT && !preferNativeOob) {
                effectiveLocked = MasqueTlsDialer.TlsMode.RECORD_SPLIT;
            }
            if (effectiveLocked == MasqueTlsDialer.TlsMode.NO_SNI && isSniRequiredEdge(primaryEdge)) {
                effectiveLocked = MasqueTlsDialer.TlsMode.RECORD_SPLIT;
            }
            String altEdge = primaryIsV6 ? v4Edge : (!v6Blocked ? v6Edge : null);
            if (altEdge == null && !primaryIsV6 && phase1Edges != null) {
                for (String pe : phase1Edges) {
                    if (pe != null && !pe.isEmpty() && pe.indexOf(':') < 0
                            && !pe.equalsIgnoreCase(primaryEdge) && !isEdgeNegativelyCached(pe)) {
                        altEdge = pe;
                        break;
                    }
                }
            }
            boolean altIsV6 = altEdge != null && altEdge.indexOf(':') >= 0;

            MasqueTlsDialer.TlsMode[] primaryModes = orderedTlsModesForEdge(
                    primaryEdge, effectiveLocked, preferNativeOob, effectiveZeroRx);
            // Cap parallel dial legs to 2 once a verified TLS mode exists (full race stays on cold unverified mode).
            addUniqueDialLeg(legs, primaryEdge, 443, primaryModes[0], DUAL_STACK_STAGGER_MS[0], primaryIsV6);
            if (altEdge != null && !altEdge.equalsIgnoreCase(primaryEdge)) {
                MasqueTlsDialer.TlsMode altFirst = (effectiveLocked == MasqueTlsDialer.TlsMode.NO_SNI
                        && isSniRequiredEdge(altEdge))
                        ? MasqueTlsDialer.TlsMode.RECORD_SPLIT : effectiveLocked;
                addUniqueDialLeg(legs, altEdge, 443, altFirst,
                        DUAL_STACK_STAGGER_MS[Math.min(legs.size(), DUAL_STACK_STAGGER_MS.length - 1)], altIsV6);
            } else if (primaryModes.length > 1) {
                addUniqueDialLeg(legs, primaryEdge, 443, primaryModes[1],
                        DUAL_STACK_STAGGER_MS[Math.min(legs.size(), DUAL_STACK_STAGGER_MS.length - 1)], primaryIsV6);
            }
            if (!legs.isEmpty()) {
                return legs;
            }
        }

        String persistedEdge = this.lastWorkingEdgeIp;
        if (!hasCustom && persistedEdge != null && !persistedEdge.isEmpty()
                && !isEdgeNegativelyCached(persistedEdge)
                && !(v6Blocked && persistedEdge.indexOf(':') >= 0)) {
            boolean persistedIsV6 = persistedEdge.indexOf(':') >= 0;
            MasqueTlsDialer.TlsMode persistedMode = this.lastWorkingTlsMode != null
                    ? this.lastWorkingTlsMode : MasqueTlsDialer.TlsMode.NO_SNI;
            MasqueTlsDialer.TlsMode[] pModes = orderedTlsModesForEdge(
                    persistedEdge, persistedMode, preferNativeOob, effectiveZeroRx);
            addUniqueDialLeg(legs, persistedEdge, 443, pModes[0], 0L, persistedIsV6);
            String fbEdge = persistedIsV6 ? v4Edge : (!v6Blocked ? v6Edge : null);
            if (fbEdge == null && phase1Edges.length > 1) {
                fbEdge = persistedEdge.equalsIgnoreCase(phase1Edges[0]) ? phase1Edges[1] : phase1Edges[0];
            }
            if (fbEdge != null && !fbEdge.equalsIgnoreCase(persistedEdge)
                    && !(v6Blocked && fbEdge.indexOf(':') >= 0)) {
                boolean fbIsV6 = fbEdge.indexOf(':') >= 0;
                MasqueTlsDialer.TlsMode fbMode = isSniRequiredEdge(fbEdge) && pModes[0] == MasqueTlsDialer.TlsMode.NO_SNI
                        ? MasqueTlsDialer.TlsMode.RECORD_SPLIT : pModes[0];
                addUniqueDialLeg(legs, fbEdge, 443, fbMode, 120L, fbIsV6);
            } else if (pModes.length > 1) {
                addUniqueDialLeg(legs, persistedEdge, 443, pModes[1], 120L, persistedIsV6);
            }
            if (!v6Blocked && v6Edge != null && v4Edge != null) {
                addUniqueDialLeg(legs, v6Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 240L, true);
                addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 280L, false);
                if (preferNativeOob) {
                    if (preferSplitOverOob) {
                        addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 350L, false);
                        addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 450L, false);
                    } else {
                        addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 350L, false);
                        addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 450L, false);
                    }
                } else {
                    addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 450L, false);
                }
                addUniqueDialLeg(legs, v4Edge, 443, MasqueTlsDialer.TlsMode.PLAIN, 650L, false);
            }
            if (!legs.isEmpty()) {
                return legs;
            }
        }

        if (!hasCustom && v6Edge != null && v4Edge != null && !v6Blocked) {
            legs.add(new DialLeg(v6Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 0L, true));
            legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 40L, false));
            if (preferNativeOob) {
                if (preferSplitOverOob) {
                    legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 80L, false));
                    legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 140L, false));
                } else {
                    legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 80L, false));
                    legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 160L, false));
                }
                legs.add(new DialLeg(v6Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 350L, true));
                legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.PLAIN, 650L, false));
            } else {
                legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 80L, false));
                legs.add(new DialLeg(v4Edge, 443, MasqueTlsDialer.TlsMode.PLAIN, 160L, false));
                legs.add(new DialLeg(v6Edge, 443, MasqueTlsDialer.TlsMode.NO_SNI, 350L, true));
                legs.add(new DialLeg(v6Edge, 443, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 650L, true));
            }
            return legs;
        }

        String edge = (!hasCustom && v6Blocked && v4Edge != null) ? v4Edge : phase1Edges[0];
        int port = portForEdge(edge, customHost, customPort);
        MasqueTlsDialer.TlsMode preferred = this.lastWorkingTlsMode;
        if (preferred == null) preferred = MasqueTlsDialer.TlsMode.NO_SNI;
        MasqueTlsDialer.TlsMode[] modes = orderedTlsModesForEdge(
                edge, preferred, preferNativeOob, effectiveZeroRx);
        boolean isV6 = edge != null && edge.indexOf(':') >= 0;
        for (int i = 0; i < modes.length; i++) {
            long delayMs = SINGLE_EDGE_STAGGER_MS[Math.min(i, SINGLE_EDGE_STAGGER_MS.length - 1)];
            legs.add(new DialLeg(edge, port, modes[i], delayMs, isV6));
        }
        return legs;
    }

    private List<DialLeg> buildPhase2Legs(String[] edges,
                                          String[] phase1Edges,
                                          String customHost,
                                          int customPort,
                                          AtomicBoolean v6TcpUnreachable) {
        List<DialLeg> legs = new ArrayList<>(6);
        if (edges == null || edges.length == 0) {
            return legs;
        }
        List<String> nextV4 = new ArrayList<>(2);
        for (String edge : edges) {
            if (edge == null || edge.isEmpty() || edge.indexOf(':') >= 0) continue;
            if (containsEdge(phase1Edges, edge)) continue;
            if (isEdgeNegativelyCached(edge)) continue;
            nextV4.add(edge);
            if (nextV4.size() >= 2) break;
        }
        if (nextV4.isEmpty()) {
            for (String edge : edges) {
                if (edge == null || edge.isEmpty() || edge.indexOf(':') >= 0) continue;
                if (isEdgeNegativelyCached(edge)) continue;
                nextV4.add(edge);
                break;
            }
        }
        if (!nextV4.isEmpty()) {
            String v4a = nextV4.get(0);
            int portA = portForEdge(v4a, customHost, customPort);
            if (!isSniRequiredEdge(v4a)) {
                legs.add(new DialLeg(v4a, portA, MasqueTlsDialer.TlsMode.NO_SNI, 0L, false));
            }
            if (nextV4.size() >= 2) {
                String v4b = nextV4.get(1);
                int portB = portForEdge(v4b, customHost, customPort);
                MasqueTlsDialer.TlsMode modeB = isSniRequiredEdge(v4b)
                        ? MasqueTlsDialer.TlsMode.RECORD_SPLIT
                        : MasqueTlsDialer.TlsMode.NO_SNI;
                legs.add(new DialLeg(v4b, portB, modeB, 80L, false));
            }
            legs.add(new DialLeg(v4a, portA, MasqueTlsDialer.TlsMode.RECORD_SPLIT, 120L, false));
            legs.add(new DialLeg(v4a, portA, MasqueTlsDialer.TlsMode.PLAIN, 240L, false));
        }
        if (!this.v6UnreachableForNetwork && (v6TcpUnreachable == null || !v6TcpUnreachable.get())) {
            for (String edge : edges) {
                if ("2606:4700:103::".equalsIgnoreCase(edge) && !isEdgeNegativelyCached(edge)) {
                    int port = portForEdge(edge, customHost, customPort);
                    long v6Delay = legs.isEmpty() ? 0L : 120L;
                    legs.add(new DialLeg(edge, port, MasqueTlsDialer.TlsMode.NO_SNI, v6Delay, true));
                    legs.add(new DialLeg(edge, port, MasqueTlsDialer.TlsMode.RECORD_SPLIT, v6Delay + 100L, true));
                    break;
                }
            }
        }
        return legs;
    }

    private static int portForEdge(String edge, String customHost, int customPort) {
        return (customHost != null && !customHost.isEmpty() && customHost.equalsIgnoreCase(edge))
                ? customPort
                : 443;
    }

    private static boolean isDialCancelled(AtomicBoolean raceCancel, AtomicBoolean epochCancel) {
        return (raceCancel != null && raceCancel.get()) || (epochCancel != null && epochCancel.get());
    }

    private MasqueH2Carrier raceDialLegs(List<DialLeg> legs,
                                         MasqueIdentityStore.Identity id,
                                         long epoch,
                                         AtomicBoolean epochCancel,
                                         Set<Socket> epochSockets,
                                         Set<Runnable> epochAbortHooks,
                                         AtomicBoolean sawPrimaryAuthFailure,
                                         AtomicBoolean allAuthFailures,
                                         long raceCapMs,
                                         AtomicBoolean v6TcpUnreachable) {
        if (legs == null || legs.isEmpty()) return null;
        ThreadPoolExecutor dial = this.dialWorkers;
        if (dial == null || !shouldContinueDial(epoch) || (epochCancel != null && epochCancel.get())) {
            return null;
        }

        final AtomicReference<MasqueH2Carrier> winner = new AtomicReference<>(null);
        final AtomicBoolean raceCancel = new AtomicBoolean(false);
        final Set<Socket> raceSockets = ConcurrentHashMap.newKeySet();
        final Object raceThreadLock = new Object();
        final Set<Thread> raceThreads = ConcurrentHashMap.newKeySet();
        final CountDownLatch done = new CountDownLatch(legs.size());
        final Runnable abortRace = () -> {
            synchronized (raceThreadLock) {
                raceCancel.set(true);
                Thread cur = Thread.currentThread();
                for (Thread t : raceThreads) {
                    if (t != null && t != cur) {
                        t.interrupt();
                    }
                }
            }
            while (done.getCount() > 0L) {
                done.countDown();
            }
        };

        if (epochAbortHooks != null) {
            epochAbortHooks.add(abortRace);
            if (!shouldContinueDial(epoch) || (epochCancel != null && epochCancel.get())) {
                epochAbortHooks.remove(abortRace);
                abortRace.run();
                return null;
            }
        }

        final long raceDeadlineNs = System.nanoTime() + Math.max(500L, raceCapMs) * 1_000_000L;
        for (DialLeg leg : legs) {
            try {
                dial.execute(() -> {
                    Thread self = Thread.currentThread();
                    boolean registered = false;
                    synchronized (raceThreadLock) {
                        if (!isDialCancelled(raceCancel, epochCancel)
                                && winner.get() == null
                                && shouldContinueDial(epoch)) {
                            raceThreads.add(self);
                            registered = true;
                        }
                    }
                    if (!registered) {
                        done.countDown();
                        return;
                    }
                    try {
                        if (leg.ipv6 && v6TcpUnreachable != null && v6TcpUnreachable.get()) {
                            return;
                        }
                        if (leg.delayMs > 0L) {
                            try {
                                Thread.sleep(leg.delayMs);
                            } catch (InterruptedException ie) {
                                return;
                            }
                        }
                        if (isDialCancelled(raceCancel, epochCancel)
                                || winner.get() != null
                                || !shouldContinueDial(epoch)) {
                            return;
                        }
                        if (leg.ipv6 && v6TcpUnreachable != null && v6TcpUnreachable.get()) {
                            return;
                        }
                        long remMs = (raceDeadlineNs - System.nanoTime()) / 1_000_000L;
                        if (remMs < 250L) {
                            return;
                        }
                        int legBudgetMs = (int) Math.min(PER_MODE_DIAL_CAP_MS, Math.max(500L, remMs));
                        boolean primaryEdge = MasqueTlsDialer.isPrimaryConsumerEdge(leg.edge);
                        MasqueH2Carrier c = trySingleEdgeMode(
                                leg.edge, leg.port, leg.mode, id, legBudgetMs, primaryEdge,
                                sawPrimaryAuthFailure, allAuthFailures,
                                raceCancel, epochCancel, raceSockets, epochSockets, v6TcpUnreachable);
                        if (c == null) {
                            return;
                        }
                        boolean wonRace = false;
                        synchronized (raceThreadLock) {
                            if (!isDialCancelled(raceCancel, epochCancel)
                                    && shouldContinueDial(epoch)
                                    && winner.compareAndSet(null, c)) {
                                raceCancel.set(true);
                                wonRace = true;
                            }
                        }
                        if (wonRace) {
                            abortRace.run();
                            closeSocketsQuietly(raceSockets);
                        } else {
                            c.close("race-lost");
                        }
                    } catch (Throwable err) {
                        safeLog("raceDialLegs leg error edge=" + leg.edge + ": "
                                + err.getClass().getSimpleName() + ": " + err.getMessage());
                    } finally {
                        synchronized (raceThreadLock) {
                            raceThreads.remove(self);
                        }
                        Thread.interrupted();
                        done.countDown();
                    }
                });
            } catch (RejectedExecutionException ignored) {
                done.countDown();
            }
        }

        try {
            done.await(Math.max(500L, raceCapMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            if (epochAbortHooks != null) {
                epochAbortHooks.remove(abortRace);
            }
            abortRace.run();
            closeSocketsQuietly(raceSockets);
        }
        MasqueH2Carrier won = winner.get();
        if (won != null && (!shouldContinueDial(epoch) || (epochCancel != null && epochCancel.get()))) {
            won.close("dial-cancelled");
            return null;
        }
        return won;
    }

    private MasqueH2Carrier trySingleEdgeMode(String edge,
                                              int port,
                                              MasqueTlsDialer.TlsMode mode,
                                              MasqueIdentityStore.Identity id,
                                              int legBudgetMs,
                                              boolean primaryEdge,
                                              AtomicBoolean sawPrimaryAuthFailure,
                                              AtomicBoolean allAuthFailures,
                                              AtomicBoolean raceCancel,
                                              AtomicBoolean epochCancel,
                                              Set<Socket> raceSockets,
                                              Set<Socket> epochSockets,
                                              AtomicBoolean v6TcpUnreachable) {
        if (isDialCancelled(raceCancel, epochCancel) || !running || !online || isSuspended()) {
            return null;
        }
        boolean isIpv6 = edge != null && edge.indexOf(':') >= 0;
        if (isIpv6 && v6TcpUnreachable != null && v6TcpUnreachable.get()) {
            return null;
        }
        MasqueIdentityStore.ProtectSocket protector = this.socketProtector;
        int effectiveCapMs = Math.max(500, legBudgetMs);
        long legDeadlineNs = System.nanoTime() + effectiveCapMs * 1_000_000L;
        DualSocketSet dualSockets = new DualSocketSet(raceSockets, epochSockets);
        Socket regRaw = null;
        Socket regTls = null;
        String phase = "tls";
        try {
            MasqueTlsDialer.DialResult dialed = MasqueTlsDialer.dialEdge(
                    edge, port, id, mode, effectiveCapMs, protector,
                    this.cellular, raceCancel, dualSockets);
            regRaw = dialed.rawSocket;
            regTls = dialed.tlsSocket;
            if (regRaw != null) {
                if (raceSockets != null) raceSockets.add(regRaw);
                if (epochSockets != null) epochSockets.add(regRaw);
            }
            if (regTls != null) {
                if (raceSockets != null) raceSockets.add(regTls);
                if (epochSockets != null) epochSockets.add(regTls);
            }
            if (isDialCancelled(raceCancel, epochCancel) || !running || !online || isSuspended()) {
                closeQuietly(regTls);
                closeQuietly(regRaw);
                return null;
            }
            phase = "h2-open";
            long h2DeadlineNs = Math.max(System.nanoTime() + 600_000_000L, legDeadlineNs);
            MasqueH2Carrier carrier = MasqueH2Carrier.open(dialed, packetHandler, h2DeadlineNs);
            if (isDialCancelled(raceCancel, epochCancel) || !running || !online || isSuspended()) {
                if (carrier != null) carrier.close("race-lost");
                return null;
            }
            if (carrier != null && carrier.isOpen()) {
                // Non-blocking post-open H2 PING: install slot0 and wake carrierReadyLock immediately
                // after HTTP/2 CONNECT 200 OK; runDialTask schedules async PING verification.
                if (isDialCancelled(raceCancel, epochCancel) || !running || !online || isSuspended()) {
                    carrier.close("race-lost");
                    return null;
                }
                if (regRaw != null) {
                    if (raceSockets != null) raceSockets.remove(regRaw);
                    if (epochSockets != null) epochSockets.remove(regRaw);
                }
                if (regTls != null) {
                    if (raceSockets != null) raceSockets.remove(regTls);
                    if (epochSockets != null) epochSockets.remove(regTls);
                }
                regRaw = null;
                regTls = null;
                return carrier;
            }
            if (carrier != null) carrier.close("open-failed");
            if (primaryEdge) {
                allAuthFailures.set(false);
            }
            safeLog(edge + ":" + port + " mode=" + mode + " phase=" + phase + " -> not-open");
            return null;
        } catch (Throwable ex) {
            if (isDialCancelled(raceCancel, epochCancel)) {
                return null;
            }
            boolean pinMismatch = MasqueTlsDialer.isSpkiPinMismatch(ex);
            if (pinMismatch) {
                recordPinMismatchNegativeCache(edge);
            }
            if (isIpv6 && isTcpPhaseError(ex)) {
                if (v6TcpUnreachable != null) {
                    v6TcpUnreachable.set(true);
                }
                v6UnreachableForNetwork = true;
            }
            if (mode == MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT && !isTcpPhaseError(ex)) {
                MasqueIdentityStore.markOobDemoted();
                lastZeroRxTlsMode = MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT;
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
            return null;
        } finally {
            if (regRaw != null) {
                if (raceSockets != null) raceSockets.remove(regRaw);
                if (epochSockets != null) epochSockets.remove(regRaw);
            }
            if (regTls != null) {
                if (raceSockets != null) raceSockets.remove(regTls);
                if (epochSockets != null) epochSockets.remove(regTls);
            }
        }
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

    private void recordStalledEdgeDeprioritize(String edge) {
        if (edge == null || edge.isEmpty()) return;
        edgeStalledUntilMs.put(normalizeEdgeKey(edge),
                MasqueTcpFlow.NetPacketCodec.nowMs() + STALLED_EDGE_DEPRIORITIZE_TTL_MS);
    }

    private boolean isEdgeStalledDeprioritized(String edge) {
        if (edge == null || edge.isEmpty()) return false;
        String key = normalizeEdgeKey(edge);
        Long until = edgeStalledUntilMs.get(key);
        if (until == null) return false;
        if (MasqueTcpFlow.NetPacketCodec.nowMs() >= until.longValue()) {
            edgeStalledUntilMs.remove(key, until);
            return false;
        }
        return true;
    }

    private String[] deprioritizeStalledEdges(String[] edges) {
        if (edges == null || edges.length <= 1 || edgeStalledUntilMs.isEmpty()) return edges;
        List<String> healthy = new ArrayList<>(edges.length);
        List<String> stalled = new ArrayList<>(edges.length);
        for (String edge : edges) {
            if (isEdgeStalledDeprioritized(edge)) {
                stalled.add(edge);
            } else {
                healthy.add(edge);
            }
        }
        if (stalled.isEmpty() || healthy.isEmpty()) {
            return edges;
        }
        healthy.addAll(stalled);
        return healthy.toArray(new String[0]);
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
        if (ex == null || ex.getMessage() == null) return false;
        if (ex.getCause() instanceof org.colgram.core.ColgramNativeDesync.ProtectRejectedException) {
            return false;
        }
        String msg = ex.getMessage();
        return msg.contains("phase=tcp ") || msg.contains("phase=native-oob ");
    }

    private static boolean isBenignCloseReason(String reason) {
        return MasqueH2Carrier.isBenignCloseReason(reason);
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
        return running && online && !isSuspended() && epoch == dialEpoch;
    }

    private MasqueIdentityStore.Identity ensureIdentity() {
        MasqueIdentityStore.Identity existing = this.identity;
        if (existing != null) {
            MasqueUdpSession.setDefaultTunnelIpv4(existing.tunnelIpv4());
            if (!existing.hasTunnelIpv6() && online && !isSuspended()) {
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
                if (!cached.hasTunnelIpv6() && online && !isSuspended()) {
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
        triggerAsyncV6UpgradeIfNeeded(false);
    }

    private void triggerAsyncV6UpgradeIfNeeded(boolean prompt) {
        MasqueIdentityStore.Identity cur = this.identity;
        if (!running || !online || isSuspended() || cur == null || cur.hasTunnelIpv6()) return;
        long nowMs = MasqueTcpFlow.NetPacketCodec.nowMs();
        long prev = lastV6UpgradeAttemptMs;
        long minGapMs = prompt ? V6_UPGRADE_PROMPT_BACKOFF_MS : V6_UPGRADE_BACKOFF_MS;
        if (prev > 0L && nowMs >= prev && (nowMs - prev) < minGapMs) {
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
                        // CG63 RC #3: Do NOT overwrite this.identity before the new carrier succeeds!
                        // Keep old srcV6/identity intact while handover dials, and swap atomically
                        // inside stateLock only when the new carrier opens.
                        synchronized (stateLock) {
                            if (this.identity == null) {
                                this.identity = upgraded;
                                MasqueUdpSession.setDefaultTunnelIpv4(upgraded.tunnelIpv4());
                            } else {
                                this.pendingIdentity = upgraded;
                            }
                            this.missingV6Dc24ZeroRxStreak.set(0);
                        }
                        safeLog("async v6-upgrade OK v6=" + upgraded.tunnelIpv6Str
                                + "; scheduling make-before-break handover (deferred identity swap)");
                        if (running && online && !isSuspended()) {
                            triggerSlot0DialWithIdentity(true, upgraded);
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
        if (ss == null) return;
        while (running && !ss.isClosed()) {
            Socket client = null;
            try {
                client = ss.accept();
                ThreadPoolExecutor pool = this.ioWorkers;
                Semaphore slots = this.ioFlowSlots;
                if (!running || pool == null || slots == null) {
                    closeQuietly(client);
                    break;
                }
                boolean acquired = false;
                try {
                    acquired = slots.tryAcquire(1_500L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                if (!acquired || !running) {
                    if (acquired) {
                        slots.release();
                    }
                    closeQuietly(client);
                    client = null;
                    if (!running) break;
                    continue;
                }
                final Socket accepted = client;
                final Semaphore acquiredSlots = slots;
                try {
                    pool.execute(() -> {
                        try {
                            handleSocksClient(accepted);
                        } finally {
                            acquiredSlots.release();
                        }
                    });
                    client = null;
                } catch (RejectedExecutionException ignored) {
                    acquiredSlots.release();
                    closeQuietly(accepted);
                    client = null;
                }
            } catch (IOException ignored) {
                closeQuietly(client);
                if (!running || ss.isClosed()) break;
            } catch (Throwable err) {
                closeQuietly(client);
                safeLog("runAcceptLoop error: " + err.getClass().getSimpleName() + ": " + err.getMessage());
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
                if (isSuspended()) {
                    sendSocksReply(out, 0x04);
                    return;
                }
                if (timerNextFireAtMs == 0L) {
                    scheduleTimerTick(currentAdaptivePingIntervalMs());
                }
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

            if (suspendedForExternalVpn) {
                sendSocksReply(out, 0x04);
                return;
            }
            long carrierWaitMs = MasqueIdentityStore.hasCachedIdentity(appContext)
                    ? CARRIER_WAIT_TIMEOUT_MS
                    : FIRST_LAUNCH_CARRIER_WAIT_TIMEOUT_MS;
            MasqueH2Carrier readyCarrier = pickInteractiveCarrier();
            boolean waitedForCarrier = false;
            if (readyCarrier == null) {
                if (!running || !online || isSuspended()) {
                    sendSocksReply(out, 0x04);
                    return;
                }
                if (state == State.UNREACHABLE) {
                    long now = MasqueTcpFlow.NetPacketCodec.nowMs();
                    if (!slot0DialInFlight && now >= nextReconnectAtMs) {
                        triggerSlot0DialIfNeeded(false);
                    }
                    if (slot0DialInFlight) {
                        readyCarrier = awaitAnyCarrier(UNREACHABLE_CARRIER_WAIT_MS);
                    }
                    if (readyCarrier == null || !readyCarrier.isOpen()) {
                        sendSocksReply(out, 0x04);
                        return;
                    }
                } else {
                    waitedForCarrier = true;
                    triggerSlot0DialIfNeeded(false);
                    readyCarrier = awaitAnyCarrier(carrierWaitMs);
                    if (readyCarrier == null || !readyCarrier.isOpen()) {
                        sendSocksReply(out, 0x04);
                        return;
                    }
                }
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
            dstPort = normalizeSocksTargetPort(dstIp, dstPort);

            MasqueH2Carrier carrier = pickCarrierForFlow(bulk);
            if (carrier == null && running && online && !isSuspended()) {
                if (state == State.UNREACHABLE) {
                    if (slot0DialInFlight) {
                        carrier = awaitAnyCarrier(UNREACHABLE_CARRIER_WAIT_MS);
                    }
                } else if (!waitedForCarrier) {
                    triggerSlot0DialIfNeeded(false);
                    carrier = awaitAnyCarrier(carrierWaitMs);
                }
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
                    if (!flow.isIpv6() && srcV6 == null && isTelegramDc2OrDc4Ipv4(dstIp)) {
                        missingV6Dc24ZeroRxStreak.incrementAndGet();
                        triggerAsyncV6UpgradeIfNeeded(true);
                    }
                    flow.abort("handshake-timeout");
                }
                sendSocksReply(out, 0x04);
                return;
            }

            sendSocksReply(out, 0x00);
            client.setSoTimeout(0);
            relayedConnections.incrementAndGet();
            if (timerNextFireAtMs == 0L) {
                scheduleTimerTick(currentAdaptivePingIntervalMs());
            }

            final MasqueTcpFlow activeFlow = flow;
            final CountDownLatch done = new CountDownLatch(1);
            ThreadPoolExecutor rxPool = this.ioWorkers;
            if (rxPool == null) {
                activeFlow.abort("engine-stop");
                return;
            }
            try {
                rxPool.execute(() -> {
                    byte[] rxBuf = rentCopyBuf32k();
                    try {
                        InputStream fIn = activeFlow.getInputStream();
                        while (true) {
                            int n = fIn.read(rxBuf, 0, rxBuf.length);
                            if (n < 0) break;
                            if (n > 0) {
                                out.write(rxBuf, 0, n);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        returnCopyBuf32k(rxBuf);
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
            } catch (RejectedExecutionException rej) {
                activeFlow.abort("rx-rejected");
                return;
            }

            OutputStream fOut = activeFlow.getOutputStream();
            byte[] txBuf = rentCopyBuf32k();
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
            } catch (Throwable ignored) {
            } finally {
                returnCopyBuf32k(txBuf);
            }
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
            if (!isSuspended() && now >= nextReconnectAtMs) {
                triggerSlot0DialIfNeeded(false);
            }
            return c1;
        }
        return null;
    }

    private MasqueH2Carrier pickCarrierForFlow(boolean bulk) {
        if (bulk) {
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            if (now < slot1BypassUntilMs) {
                MasqueH2Carrier c0Bypass = slot0;
                if (c0Bypass != null && c0Bypass.isOpen()) {
                    return c0Bypass;
                }
            }
            MasqueH2Carrier c1 = slot1;
            if (c1 != null && c1.isOpen()) {
                synchronized (stateLock) {
                    slot1LastActivityMs = now;
                }
                slot1DemandAtMs = now;
                return c1;
            }
            // CG64.4: Only lazy-dial slot1 while FG+screen-ON AND sustained bulk demand exists
            // (concurrent active bulk flow or 2nd bulk request within 10s), preventing 305ms
            // OPEN->bulk-idle churn on stray single requests or background flows.
            if (foreground && screenOn) {
                long prevDemand = slot1DemandAtMs;
                slot1DemandAtMs = now;
                boolean multiBulkDemand = hasAnyBulkFlow()
                        || (prevDemand > 0L && now >= prevDemand && (now - prevDemand) <= SLOT1_BULK_BURST_WINDOW_MS);
                if (multiBulkDemand) {
                    triggerSlot1LazyDial();
                }
            }
            MasqueH2Carrier c0 = slot0;
            if (c0 != null && c0.isOpen()) return c0;
            return null;
        }
        return pickInteractiveCarrier();
    }

    private MasqueH2Carrier awaitAnyCarrier(long timeoutMs) {
        long deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L;
        synchronized (carrierReadyLock) {
            while (running && online && !isSuspended()) {
                MasqueH2Carrier c0 = slot0;
                if (c0 != null && c0.isOpen()) return c0;
                MasqueH2Carrier c1 = slot1;
                if (c1 != null && c1.isOpen()) return c1;
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) break;
                try {
                    carrierReadyLock.wait(remNs / 1_000_000L, (int) (remNs % 1_000_000L));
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

    public static int normalizeSocksTargetPort(byte[] dstIp, int dstPort) {
        if (dstPort == 5222 && MasqueTelegramNat64.isTelegramDcIpv6(dstIp)) {
            return 443;
        }
        return dstPort;
    }

    public static boolean isBulkDestination(byte[] dstIp, String host, int dstPort) {
        if (dstPort == 53 || dstPort == 123 || dstPort == 3478) return false;
        if (host != null && !host.isEmpty()) {
            String h = host.toLowerCase(Locale.US);
            if (h.equals("api.telegram.org") || h.endsWith(".telegram.org")) {
                return h.contains("-1.") || h.contains("cdn");
            }
            if (h.contains("telegram-cdn.org") || h.contains("cdn")) return true;
            if (h.equals("googlevideo.com") || h.endsWith(".googlevideo.com")
                    || h.equals("ytimg.com") || h.endsWith(".ytimg.com")
                    || h.equals("gvt1.com") || h.endsWith(".gvt1.com")
                    || h.equals("ggpht.com") || h.endsWith(".ggpht.com")
                    || h.equals("youtube.com") || h.endsWith(".youtube.com")
                    || h.equals("youtu.be") || h.endsWith(".youtu.be")
                    || h.equals("nflxvideo.net") || h.endsWith(".nflxvideo.net")
                    || h.equals("ttvnw.net") || h.endsWith(".ttvnw.net")
                    || h.equals("akamaized.net") || h.endsWith(".akamaized.net")
                    || h.equals("fastly.net") || h.endsWith(".fastly.net")
                    || h.equals("cloudfront.net") || h.endsWith(".cloudfront.net")) {
                return true;
            }
        }
        if (dstIp != null && (dstIp.length == 4 || dstIp.length == 16)) {
            String ip = MasqueTcpFlow.NetPacketCodec.formatIp(dstIp, 0, dstIp.length);
            if (ColgramTelegramDcAddresses.isCdnHost(ip)) return true;
            int signedDc = ColgramTelegramDcAddresses.signedDcIdFor(ip);
            if (signedDc > 0) return false;
            if (signedDc < 0) return true;
        }
        return false;
    }

    private void onTimerTick(long gen) {
        if (!running || gen != timerGen.get()) return;
        boolean rescheduled = false;
        try {
            timerNextFireAtMs = 0L;
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        if (!foreground && safeIsAppInForeground()) {
            foreground = true;
        }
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
            if (f.isBulk()) {
                long pSince = f.getPendingReplySinceMs();
                if (pSince > 0L) {
                    long bulkWake = Math.max(250L, (pSince + BULK_WEDGED_SILENT_RX_MS) - now);
                    if (bulkWake < minFlowDelayMs) {
                        minFlowDelayMs = bulkWake;
                    }
                }
            }
            if (flowDelay <= FAST_TIMER_MS) {
                hasFastFlow = true;
            }
            MasqueH2Carrier fc = f.getCarrier();
            if (fc == c0) hasSlot0Flow = true;
            else if (fc == c1) hasSlot1Flow = true;
        }

        if (fgActive && hasAnyBulkFlow()) {
            if (reapWedgedBulkFlowsAt(now, BULK_WEDGED_SILENT_RX_MS) > 0) {
                c1 = slot1;
                hasSlot1Flow = hasFlowsOnCarrier(c1);
                hasSlot0Flow = hasFlowsOnCarrier(c0);
            }
        }

        long minUdpDelayMs = MasqueUdpSession.reapIdleRelaysAndNextDelayMs(now);
        if (minUdpDelayMs < minFlowDelayMs) {
            minFlowDelayMs = minUdpDelayMs;
        }
        boolean hasUdpRelays = MasqueUdpSession.getActiveRelayCount() > 0;
        boolean hasAnyFlow = hasSlot0Flow || hasSlot1Flow || hasUdpRelays;
        boolean suspended = isSuspended();
        String suspendedReason = suspendedForExternalVpn ? "external-vpn-suspended" : "warp-tun-suspended";
        long[] activeTier = currentKeepaliveTier();
        long bulkIdleCloseMs = currentBulkIdleCloseMs();

        MasqueH2Carrier closeIdleC0 = null;
        MasqueH2Carrier closeIdleC1 = null;
        String closeIdleC1Reason = null;

        if (c0 != null && c0.isOpen()) {
            if (suspended && (suspendedForExternalVpn || (!hasSlot0Flow && !hasUdpRelays))) {
                synchronized (stateLock) {
                    if (slot0 == c0 && isSuspended()) {
                        slot0 = null;
                        slot0HealthVerified = false;
                        closeIdleC0 = c0;
                    }
                }
            } else {
                applyKeepaliveTierToCarrier(c0, activeTier);
                if (!slot0HealthVerified && isCarrierSustainedHealthy(c0, now)) {
                    markCarrierHealthyIfVerified(c0);
                }
                c0.checkWatchdog(now, fgActive, hasSlot0Flow || hasUdpRelays, true);
            }
        }
        if (c1 != null && c1 != c0 && c1.isOpen()) {
            if (suspended && (suspendedForExternalVpn || !hasSlot1Flow)) {
                synchronized (stateLock) {
                    if (slot1 == c1 && isSuspended()) {
                        slot1 = null;
                        slot1HealthVerified = false;
                        closeIdleC1 = c1;
                        closeIdleC1Reason = suspendedReason;
                    }
                }
            } else {
                if (!slot1HealthVerified && isCarrierSustainedHealthy(c1, now)) {
                    markCarrierHealthyIfVerified(c1);
                }
                if (hasSlot1Flow) {
                    applyKeepaliveTierToCarrier(c1, activeTier);
                }
                // CryoRadio (CG64): never send idle H2 PINGs on an empty slot1 bulk carrier.
                c1.checkWatchdog(now, fgActive, hasSlot1Flow, hasSlot1Flow);
                if (!hasSlot1Flow) {
                    synchronized (stateLock) {
                        boolean shedImmediately = (!foreground || !screenOn);
                        boolean idleExpired = shedImmediately
                                || (slot1LastActivityMs > 0L
                                        && now >= slot1LastActivityMs
                                        && (now - slot1LastActivityMs) >= bulkIdleCloseMs);
                        if (idleExpired && slot1 == c1) {
                            slot1 = null;
                            slot1HealthVerified = false;
                            slot1ClosedBulkIdleAtMs = now;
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
            closeIdleC0.close(suspendedReason);
        }
        if (closeIdleC1 != null) {
            closeIdleC1.close(closeIdleC1Reason);
        }

        long minCarrierDelayMs = Long.MAX_VALUE;
        MasqueH2Carrier live0 = slot0;
        MasqueH2Carrier live1 = slot1;
        if (live0 != null && live0.isOpen()) {
            minCarrierDelayMs = Math.min(minCarrierDelayMs, live0.nextWatchdogDelayMs(now, fgActive, true));
        }
        if (live1 != null && live1 != live0 && live1.isOpen()) {
            minCarrierDelayMs = Math.min(minCarrierDelayMs, live1.nextWatchdogDelayMs(now, fgActive, hasSlot1Flow));
        }

        boolean needDial = false;
        boolean promotedSlot1ToSlot0 = false;
        String promotedEdge = null;
        DetachedDialEpoch abortedSlot0Epoch = null;
        long nextDelayMs = -1L;
        synchronized (stateLock) {
            if (!running || gen != timerGen.get()) return;
            boolean c0Open = isCarrierOpen(slot0);
            if (!c0Open && isCarrierOpen(slot1) && slot1.hasPostOpenRx() && online && !isSuspended()) {
                MasqueH2Carrier promoted = slot1;
                promoted.setBulkCarrier(false);
                slot0 = promoted;
                boolean sustained = isCarrierSustainedHealthy(promoted, now);
                slot0HealthVerified = sustained;
                slot1 = null;
                slot1HealthVerified = false;
                activeEdgeIp = promoted.getEdgeIp();
                promotedEdge = activeEdgeIp;
                if (sustained) {
                    String pEdge = promoted.getEdgeIp();
                    if (pEdge != null && !pEdge.isEmpty()) {
                        lastWorkingEdgeIp = pEdge;
                    }
                    if (promoted.getTlsMode() != null) {
                        lastWorkingTlsMode = promoted.getTlsMode();
                        verifiedTlsModeLocked = true;
                    }
                    consecutiveUnhealthyCloses.set(0);
                    consecutiveDialFailures.set(0);
                    missingV6Dc24ZeroRxStreak.set(0);
                    unreachableSinceMs.set(0L);
                }
                lastCarrierFailMs = 0L;
                reconnectStep = 0;
                nextReconnectAtMs = 0L;
                lastZeroRxTlsMode = null;
                state = State.CONNECTED;
                c0Open = true;
                promotedSlot1ToSlot0 = true;
                if (slot0DialInFlight) {
                    abortedSlot0Epoch = bumpDialEpochAndDetachLocked();
                }
            }
            boolean c1Open = isCarrierOpen(slot1);
            boolean wantBgReconnect = (safeIsAlwaysBackgroundEnabled() || safeIsAppInForeground())
                    && state == State.UNREACHABLE && nextReconnectAtMs > 0L;
            if (!c0Open && online && !isSuspended() && (foreground || hasAnyFlow || wantBgReconnect) && !slot0DialInFlight) {
                boolean cooldownOk = lastCarrierFailMs == 0L
                        || (now >= lastCarrierFailMs && (now - lastCarrierFailMs) >= CARRIER_FAIL_COOLDOWN_MS);
                if (cooldownOk && now >= nextReconnectAtMs) {
                    needDial = true;
                }
            }
            if (!hasSlot1Flow && c1Open && slot1LastActivityMs > 0L) {
                long bulkIdleRem = Math.max(250L, (slot1LastActivityMs + bulkIdleCloseMs) - now);
                minCarrierDelayMs = Math.min(minCarrierDelayMs, bulkIdleRem);
            }
            // CryoRadio (CG64) event-driven idle timer: stop rescheduling completely when there is
            // nothing to monitor (offline/suspended/no-carrier/no-flows-in-BG); wakes immediately on
            // handleForeground / handleWakePulse / handleNetworkChanged / new SOCKS client / dial finish.
            boolean canParkTimer = !hasFastFlow && !slot0DialInFlight && !slot1DialInFlight && !needDial
                    && (!online || isSuspended()
                            || (!c0Open && !c1Open && !hasAnyFlow && !foreground && !wantBgReconnect));
            if (canParkTimer) {
                nextDelayMs = -1L;
            } else if (hasFastFlow) {
                nextDelayMs = Math.max(50L, Math.min(minFlowDelayMs, FAST_TIMER_MS));
            } else if (slot0DialInFlight || slot1DialInFlight) {
                long capMs = activeTier[4];
                nextDelayMs = Math.max(FAST_TIMER_MS, Math.min(Math.min(minFlowDelayMs, minCarrierDelayMs), capMs));
            } else {
                long deadlineMs = Math.min(minFlowDelayMs, minCarrierDelayMs);
                if (!c0Open && online && !isSuspended() && (foreground || hasAnyFlow || wantBgReconnect)) {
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
                long capMs = activeTier[4];
                nextDelayMs = Math.max(FAST_TIMER_MS, Math.min(deadlineMs, capMs));
            }
        }

        abortDetachedDialEpoch(abortedSlot0Epoch);
        if (promotedSlot1ToSlot0) {
            safeLog("slot=1->0 PROMOTED " + promotedEdge + " (timer)");
            synchronized (carrierReadyLock) {
                carrierReadyLock.notifyAll();
            }
            notifyConnectedListener();
        }
        if (needDial) {
            triggerSlot0DialIfNeeded(false);
        }
        if (nextDelayMs > 0L) {
            scheduleTimerTick(nextDelayMs);
        }
        rescheduled = true;
        } catch (Throwable err) {
            safeLog("onTimerTick error: " + err.getClass().getSimpleName() + ": " + err.getMessage());
            if (!rescheduled && running && gen == timerGen.get()) {
                try {
                    scheduleTimerTick(ACTIVE_QUIET_TIMER_MS);
                } catch (Throwable ignored) {}
            }
        }
    }

    private void wakeTimerFast() {
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        long nextAt = this.timerNextFireAtMs;
        // CryoRadio (CG64): debounce fast-timer rescheduling so bursts of TX frames don't cancel &
        // reallocate ScheduledFuture + lambda on every segment.
        if (nextAt > 0L && nextAt <= now + WAKE_TIMER_FAST_DEBOUNCE_MS) {
            return;
        }
        scheduleTimerTick(FAST_TIMER_MS);
    }

    private void cancelTimerTickLockedSafe() {
        synchronized (stateLock) {
            timerGen.incrementAndGet();
            if (timerFuture != null) {
                timerFuture.cancel(false);
                timerFuture = null;
            }
            timerNextFireAtMs = 0L;
        }
    }

    private static byte[] rentCopyBuf32k() {
        byte[] buf = COPY_BUF_POOL.poll();
        if (buf != null) {
            POOLED_COPY_BUF_COUNT.decrementAndGet();
            return buf;
        }
        return new byte[COPY_BUF_BYTES];
    }

    private static void returnCopyBuf32k(byte[] buf) {
        if (buf == null || buf.length != COPY_BUF_BYTES) return;
        while (true) {
            int cur = POOLED_COPY_BUF_COUNT.get();
            if (cur >= COPY_BUF_POOL_CAP) return;
            if (POOLED_COPY_BUF_COUNT.compareAndSet(cur, cur + 1)) {
                COPY_BUF_POOL.offer(buf);
                return;
            }
        }
    }

    static void clearCopyBufPoolForTest() {
        while (COPY_BUF_POOL.poll() != null) {
            POOLED_COPY_BUF_COUNT.decrementAndGet();
        }
        POOLED_COPY_BUF_COUNT.set(0);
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

    private static boolean isTelegramDc2OrDc4Ipv4(byte[] ip) {
        if (ip == null || ip.length != 4) return false;
        int signed = ColgramTelegramDcAddresses.signedDcIdFor(
                MasqueTcpFlow.NetPacketCodec.formatIp(ip, 0, 4));
        int abs = Math.abs(signed);
        return abs == 2 || abs == 4;
    }

    private static boolean isCarrierSustainedHealthy(MasqueH2Carrier carrier, long nowMs) {
        if (carrier == null) return false;
        long lifeMs = Math.max(0L, nowMs - carrier.getOpenedAtMs());
        if (lifeMs < VERIFIED_CARRIER_MIN_LIFE_MS) {
            return false;
        }
        long payloadRx = effectiveCarrierPayloadRxBytes(carrier);
        if (payloadRx >= SUSTAINED_PAYLOAD_RX_BYTES) {
            return true;
        }
        return carrier.getVerifiedMainDcRxBytes() >= MIN_VERIFIED_MAIN_DC_PAYLOAD_RX_BYTES
                && carrier.hasActiveVerifiedMainDcFlowRxWithin(VERIFIED_CARRIER_MIN_LIFE_MS, nowMs);
    }

    private static long effectiveCarrierPayloadRxBytes(MasqueH2Carrier carrier) {
        if (carrier == null) return 0L;
        long payloadRx = carrier.getPayloadRxBytes();
        // Also cover unit-test carriers where rxBytes (Stream 1 DATA) is injected directly.
        return Math.max(payloadRx, carrier.getRxBytes());
    }

    private void markCarrierHealthyIfVerified(MasqueH2Carrier carrier) {
        if (carrier == null) return;
        long now = MasqueTcpFlow.NetPacketCodec.nowMs();
        long payloadRx = effectiveCarrierPayloadRxBytes(carrier);
        if (payloadRx <= 0L) return;
        boolean sustained = isCarrierSustainedHealthy(carrier, now);
        boolean notifyConnected = false;
        boolean notifyMediaRecovered = false;
        String persistEdge = null;
        MasqueTlsDialer.TlsMode persistMode = null;
        boolean persistCellular = this.cellular;
        synchronized (stateLock) {
            boolean verifySlot0 = (slot0 == carrier && !slot0HealthVerified);
            boolean verifySlot1 = (slot1 == carrier && !slot1HealthVerified);
            if (!verifySlot0 && !verifySlot1) return;
            if (verifySlot0) {
                lastCarrierFailMs = 0L;
                reconnectStep = 0;
                nextReconnectAtMs = 0L;
                lastZeroRxTlsMode = null;
                if (sustained) {
                    slot0HealthVerified = true;
                    if (consecutiveUnhealthyCloses.getAndSet(0) > 0) {
                        notifyMediaRecovered = true;
                    }
                    consecutiveDialFailures.set(0);
                    missingV6Dc24ZeroRxStreak.set(0);
                    unreachableSinceMs.set(0L);
                }
            }
            if (verifySlot1 && sustained) {
                slot1HealthVerified = true;
                slot1ConsecutiveUnhealthyCloses.set(0);
                if (!isCarrierOpen(slot0)) {
                    lastZeroRxTlsMode = null;
                }
            }
            String edge = carrier.getEdgeIp();
            if (edge != null && !edge.isEmpty()) {
                lastWorkingEdgeIp = edge;
                if (sustained) {
                    persistEdge = edge;
                    persistCellular = this.cellular;
                }
            }
            if (sustained && carrier.getTlsMode() != null) {
                lastWorkingTlsMode = carrier.getTlsMode();
                persistMode = carrier.getTlsMode();
                verifiedTlsModeLocked = true;
            }
        }
        if (persistEdge != null && persistMode != null) {
            persistWorkingEdgeAndMode(persistCellular, persistEdge, persistMode);
        }
        if (notifyConnected) {
            notifyConnectedListener();
        }
        if (notifyMediaRecovered) {
            notifyMediaTransportRecoveredSafe();
        }
    }

    private static void notifyMediaTransportRecoveredSafe() {
        try {
            org.colgram.core.ColgramProxyManager.notifyMediaTransportRecovered();
        } catch (Throwable ignored) {}
    }

    private static boolean carrierNeedsZeroRxTick(MasqueH2Carrier c) {
        return c != null && c.isOpen() && ((!c.hasPostOpenRx() && c.getTxBytes() > 0L) || c.hasPendingPing());
    }

    private static boolean isCarrierOpen(MasqueH2Carrier c) {
        return c != null && c.isOpen();
    }

    private static ServerSocket bindLoopbackOnce(int preferredPort) {
        int port = preferredPort > 0 ? preferredPort : DEFAULT_LOCAL_PORT;
        ServerSocket ss = null;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), SERVER_BACKLOG);
            return ss;
        } catch (BindException busy) {
            if (ss != null) { try { ss.close(); } catch (Throwable ignored) {} }
            ServerSocket fallback = null;
            try {
                fallback = new ServerSocket();
                fallback.setReuseAddress(true);
                fallback.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), SERVER_BACKLOG);
                return fallback;
            } catch (IOException ignored) {
                if (fallback != null) { try { fallback.close(); } catch (Throwable ignored2) {} }
                return null;
            }
        } catch (IOException ignored) {
            if (ss != null) { try { ss.close(); } catch (Throwable ignored2) {} }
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
                0,
                maxThreads,
                WORKER_IDLE_TIMEOUT_S,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                daemonFactory(prefix));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger idx = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + idx.getAndIncrement());
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, err) -> safeLog(
                    "uncaught in " + (thread != null ? thread.getName() : prefix)
                            + ": " + (err != null ? err.getClass().getSimpleName() + ": " + err.getMessage() : "unknown")));
            return t;
        };
    }

    private static final class DialLeg {
        final String edge;
        final int port;
        final MasqueTlsDialer.TlsMode mode;
        final long delayMs;
        final boolean ipv6;

        DialLeg(String edge, int port, MasqueTlsDialer.TlsMode mode, long delayMs, boolean ipv6) {
            this.edge = edge;
            this.port = port;
            this.mode = mode;
            this.delayMs = delayMs;
            this.ipv6 = ipv6;
        }
    }

    private static final class DetachedDialEpoch {
        final Set<Socket> sockets;
        final Set<Runnable> abortHooks;

        DetachedDialEpoch(Set<Socket> sockets, Set<Runnable> abortHooks) {
            this.sockets = sockets;
            this.abortHooks = abortHooks;
        }
    }

    private static final class DualSocketSet extends AbstractSet<Socket> {
        private final Set<Socket> primary;
        private final Set<Socket> secondary;

        DualSocketSet(Set<Socket> primary, Set<Socket> secondary) {
            this.primary = primary;
            this.secondary = secondary;
        }

        @Override
        public boolean add(Socket s) {
            if (s == null) return false;
            boolean added = false;
            if (primary != null) added |= primary.add(s);
            if (secondary != null) added |= secondary.add(s);
            return added;
        }

        @Override
        public boolean remove(Object o) {
            if (o == null) return false;
            boolean removed = false;
            if (primary != null) removed |= primary.remove(o);
            if (secondary != null) removed |= secondary.remove(o);
            return removed;
        }

        @Override
        public Iterator<Socket> iterator() {
            return primary != null ? primary.iterator() : Collections.emptyIterator();
        }

        @Override
        public int size() {
            return primary != null ? primary.size() : 0;
        }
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
                    && isCarrierSustainedHealthy(carrier, MasqueTcpFlow.NetPacketCodec.nowMs())) {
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
            boolean promotedSlot1ToSlot0 = false;
            String promotedEdge = null;
            long backoffWaitMs = 0L;
            long now = MasqueTcpFlow.NetPacketCodec.nowMs();
            long lifeMs = Math.max(0L, now - carrier.getOpenedAtMs());
            long rxB = carrier.getRxBytes();
            long payloadRxB = effectiveCarrierPayloadRxBytes(carrier);
            boolean hasRx = carrier.hasPostOpenRx();
            boolean benign = isBenignCloseReason(reason);
            // CG63 RC #1: A non-benign close with < 64 KB real payload RX (classic TSPU 16 KB cap)
            // OR short lifetime (< 15s) is UNHEALTHY — even if H2 PING ACKs made hasPostOpenRx()==true!
            boolean activeMainDcVerified = carrier.getVerifiedMainDcRxBytes() >= MIN_VERIFIED_MAIN_DC_PAYLOAD_RX_BYTES
                    && carrier.hasActiveVerifiedMainDcFlowRxWithin(VERIFIED_CARRIER_MIN_LIFE_MS, now);
            boolean sustainedHealthy = (payloadRxB >= SUSTAINED_PAYLOAD_RX_BYTES || activeMainDcVerified)
                    && lifeMs >= VERIFIED_CARRIER_MIN_LIFE_MS;
            boolean unhealthyClose = !benign && !sustainedHealthy;
            int unhealthyStreakAfter = consecutiveUnhealthyCloses.get();
            synchronized (stateLock) {
                if (slot0 == carrier) {
                    slot0 = null;
                    slot0HealthVerified = false;
                    if (lastKeepaliveSlot0Carrier == carrier) {
                        lastKeepaliveSlot0Carrier = null;
                        lastKeepaliveSlot0Tier = null;
                    }
                    wasSlot0 = true;
                }
                if (slot1 == carrier) {
                    slot1 = null;
                    slot1HealthVerified = false;
                    if (lastKeepaliveSlot1Carrier == carrier) {
                        lastKeepaliveSlot1Carrier = null;
                        lastKeepaliveSlot1Tier = null;
                    }
                    wasSlot1 = true;
                }
                if (wasSlot1 && running && online && !benign && sustainedHealthy) {
                    slot1ConsecutiveUnhealthyCloses.set(0);
                    String edge = carrier.getEdgeIp();
                    if (edge != null && !edge.isEmpty()) {
                        lastWorkingEdgeIp = edge;
                    }
                    if (carrier.getTlsMode() != null) {
                        lastWorkingTlsMode = carrier.getTlsMode();
                        verifiedTlsModeLocked = true;
                    }
                } else if (wasSlot1 && running && online && !benign && unhealthyClose) {
                    int s1Streak = slot1ConsecutiveUnhealthyCloses.incrementAndGet();
                    String failedS1Edge = carrier.getEdgeIp();
                    if (failedS1Edge != null && !failedS1Edge.isEmpty()) {
                        slot1AvoidEdgeIp = failedS1Edge;
                        slot1AvoidEdgeUntilMs = now + STALLED_EDGE_DEPRIORITIZE_TTL_MS;
                    }
                    if (s1Streak >= 2) {
                        edgeCursor = (edgeCursor + 1) & 3;
                    }
                } else if (wasSlot1 && benign) {
                    slot1ConsecutiveUnhealthyCloses.set(0);
                }
                if (wasSlot0 && running && online && !benign) {
                    if (sustainedHealthy) {
                        lastCarrierFailMs = 0L;
                        reconnectStep = 0;
                        nextReconnectAtMs = 0L;
                        lastZeroRxTlsMode = null;
                        consecutiveUnhealthyCloses.set(0);
                        consecutiveDialFailures.set(0);
                        unreachableSinceMs.set(0L);
                        unhealthyStreakAfter = 0;
                        boolean stallOrTimeout = reason != null
                                && (reason.contains("timeout") || reason.contains("stall") || reason.contains("zero-rx"));
                        String edge = carrier.getEdgeIp();
                        if (stallOrTimeout) {
                            verifiedTlsModeLocked = false;
                            edgeCursor = (edgeCursor + 1) & 3;
                            if (edge != null && !edge.isEmpty()) {
                                recordStalledEdgeDeprioritize(edge);
                                lastWorkingEdgeIp = "";
                            }
                        } else {
                            if (edge != null && !edge.isEmpty()) {
                                lastWorkingEdgeIp = edge;
                            }
                            if (carrier.getTlsMode() != null) {
                                lastWorkingTlsMode = carrier.getTlsMode();
                                verifiedTlsModeLocked = true;
                            }
                        }
                    } else if (unhealthyClose) {
                        unhealthyStreakAfter = consecutiveUnhealthyCloses.incrementAndGet();
                        lastCarrierFailMs = now;
                        long[] steps = foreground ? BACKOFF_FG_MS : BACKOFF_BG_MS;
                        int step = Math.min(reconnectStep, steps.length - 1);
                        backoffWaitMs = steps[step];
                        if (!foreground && reconnectStep >= 2) {
                            backoffWaitMs = Math.max(30_000L, Math.min(BACKOFF_BG_MAX_MS, backoffWaitMs));
                        }
                        reconnectStep = Math.min(reconnectStep + 1, steps.length - 1);
                        nextReconnectAtMs = now + backoffWaitMs;
                        edgeCursor = (edgeCursor + 1) & 3;
                        String failedEdge = carrier.getEdgeIp();
                        if (failedEdge != null && !failedEdge.isEmpty()) {
                            recordStalledEdgeDeprioritize(failedEdge);
                        }
                        MasqueH2Carrier liveSlot1 = slot1;
                        if (liveSlot1 != null && liveSlot1.isOpen() && isCarrierSustainedHealthy(liveSlot1, now)) {
                            String s1Edge = liveSlot1.getEdgeIp();
                            if (s1Edge != null && !s1Edge.isEmpty()) {
                                lastWorkingEdgeIp = s1Edge;
                            }
                            if (liveSlot1.getTlsMode() != null && liveSlot1.getTlsMode() != carrier.getTlsMode()) {
                                lastWorkingTlsMode = liveSlot1.getTlsMode();
                                verifiedTlsModeLocked = true;
                            } else {
                                verifiedTlsModeLocked = false;
                            }
                            if (foreground && backoffWaitMs > 8_000L) {
                                backoffWaitMs = 8_000L;
                                nextReconnectAtMs = now + backoffWaitMs;
                            }
                        } else {
                            verifiedTlsModeLocked = false;
                            lastWorkingEdgeIp = "";
                            MasqueTlsDialer.TlsMode failedMode = carrier.getTlsMode();
                            if (failedMode != null) {
                                lastZeroRxTlsMode = failedMode;
                                if (lastWorkingTlsMode == failedMode) {
                                    MasqueIdentityStore.ProtectSocket p = socketProtector;
                                    boolean nativeOk = (p == null || p.supportsFdProtect())
                                            && MasqueTlsDialer.isNativeDesyncAvailable();
                                    lastWorkingTlsMode = nextTlsModeAfterFailure(failedMode, nativeOk);
                                }
                            }
                        }
                    }
                }
                if (wasSlot0 && running && online && !isSuspended() && !isCarrierOpen(slot0)) {
                    MasqueH2Carrier liveSlot1 = slot1;
                    if (liveSlot1 != null && liveSlot1.isOpen() && liveSlot1.hasPostOpenRx()) {
                        liveSlot1.setBulkCarrier(false);
                        slot0 = liveSlot1;
                        boolean s1Sustained = isCarrierSustainedHealthy(liveSlot1, now);
                        slot0HealthVerified = s1Sustained;
                        slot1 = null;
                        slot1HealthVerified = false;
                        activeEdgeIp = liveSlot1.getEdgeIp();
                        promotedEdge = activeEdgeIp;
                        if (s1Sustained) {
                            String s1Edge = liveSlot1.getEdgeIp();
                            if (s1Edge != null && !s1Edge.isEmpty()) {
                                lastWorkingEdgeIp = s1Edge;
                            }
                            if (liveSlot1.getTlsMode() != null
                                    && (sustainedHealthy || liveSlot1.getTlsMode() != carrier.getTlsMode())) {
                                lastWorkingTlsMode = liveSlot1.getTlsMode();
                                verifiedTlsModeLocked = true;
                            }
                            consecutiveUnhealthyCloses.set(0);
                            consecutiveDialFailures.set(0);
                            unreachableSinceMs.set(0L);
                            unhealthyStreakAfter = 0;
                        }
                        lastCarrierFailMs = 0L;
                        reconnectStep = 0;
                        nextReconnectAtMs = 0L;
                        lastZeroRxTlsMode = null;
                        backoffWaitMs = 0L;
                        state = State.CONNECTED;
                        promotedSlot1ToSlot0 = true;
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
                } else if (wasSlot0 && unhealthyClose && backoffWaitMs > 0L) {
                    activeEdgeIp = "";
                    state = State.UNREACHABLE;
                } else {
                    activeEdgeIp = "";
                    state = State.CONNECTING;
                }
                if (wasSlot0 && running && online && !isSuspended() && !isCarrierOpen(slot0)) {
                    needReconnect = true;
                }
            }
            int slotIdx = wasSlot0 ? 0 : (wasSlot1 ? 1 : -1);
            safeLog("slot=" + slotIdx + " CLOSED " + carrier.getEdgeIp() + ":" + carrier.getEdgePort()
                    + " mode=" + carrier.getTlsMode() + " reason=" + reason
                    + " lifeMs=" + lifeMs + " rxB=" + rxB + " payloadRxB=" + payloadRxB
                    + " rxF=" + carrier.getPostOpenRxFrames()
                    + " txB=" + carrier.getTxBytes() + " rttMs=" + carrier.getLastPingRttMs()
                    + (unhealthyClose ? (" unhealthyStreak=" + unhealthyStreakAfter) : "")
                    + (backoffWaitMs > 0L ? (" nextBackoffMs=" + backoffWaitMs) : ""));
            if (promotedSlot1ToSlot0) {
                safeLog("slot=1->0 PROMOTED " + promotedEdge + " (after slot0 close)");
                synchronized (carrierReadyLock) {
                    carrierReadyLock.notifyAll();
                }
                notifyConnectedListener();
            }
            for (Map.Entry<MasqueTcpFlow.FlowKey, MasqueTcpFlow> e : tcpFlows.entrySet()) {
                MasqueTcpFlow f = e.getValue();
                if (f.getCarrier() == carrier) {
                    f.abort("carrier-closed");
                    tcpFlows.remove(e.getKey(), f);
                }
            }
            if (needReconnect) {
                long delayMs;
                if (!foreground && tcpFlows.isEmpty() && !isCarrierOpen(slot1)) {
                    delayMs = Math.max(backoffWaitMs, Math.min(BACKOFF_BG_MAX_MS, currentAdaptivePingIntervalMs()));
                } else if (backoffWaitMs > 0L && tcpFlows.isEmpty() && !isCarrierOpen(slot1)) {
                    delayMs = Math.max(250L, backoffWaitMs);
                } else if (backoffWaitMs > 0L) {
                    delayMs = Math.min(currentAdaptivePingIntervalMs(), Math.max(250L, backoffWaitMs));
                } else {
                    delayMs = foreground ? CARRIER_FAIL_COOLDOWN_MS : Math.min(BACKOFF_BG_MAX_MS, currentAdaptivePingIntervalMs());
                }
                scheduleTimerTick(delayMs);
            } else if (running && (!online || isSuspended())) {
                cancelTimerTickLockedSafe();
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
            if (count > 0L) {
                bytesFromTarget.addAndGet(count);
                long now = MasqueTcpFlow.NetPacketCodec.nowMs();
                lastAnyFlowRxMs.set(now);
            }
        }

        @Override
        public void onFlowBytesRx(MasqueTcpFlow flow, long count) {
            if (count > 0L) {
                bytesFromTarget.addAndGet(count);
                long now = MasqueTcpFlow.NetPacketCodec.nowMs();
                lastAnyFlowRxMs.set(now);
                MasqueH2Carrier fc = flow != null ? flow.getCarrier() : null;
                if (fc != null && fc == slot0) {
                    lastSlot0FlowRxMs.set(now);
                }
                if (flow != null && !flow.isBulk()) {
                    lastMainDcRxMs.set(now);
                    if (fc != null) {
                        fc.recordMainDcFlowRx(count, now);
                    }
                    if (!flow.isIpv6() && isTelegramDc2OrDc4Ipv4(flow.copyDstIp())) {
                        missingV6Dc24ZeroRxStreak.set(0);
                    }
                }
                if (fc != null && ((!slot0HealthVerified && fc == slot0)
                        || (!slot1HealthVerified && fc == slot1))
                        && isCarrierSustainedHealthy(fc, now)) {
                    markCarrierHealthyIfVerified(fc);
                }
            }
        }

        @Override
        public void onTxQueued() {
            wakeTimerFast();
        }
    }
}
