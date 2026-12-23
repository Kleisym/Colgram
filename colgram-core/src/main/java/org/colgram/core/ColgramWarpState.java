package org.colgram.core;

/** Generation-checked service verdicts, liveness guards, and UI control invariants. No Android dependencies, I/O or native loads. */
public final class ColgramWarpState {
    public static final int STARTING = 0, UP = 1, FAILED = 2, STOPPED = 3, RECONNECTING = 4;
    public static final long HEARTBEAT_TTL_MS = 360_000L;
    /** Minimum outbound packet delta with 0 inbound replies required to count as a data-plane blackout strike. */
    public static final long BLACKOUT_MIN_TX_DELTA = 6L;
    /** Single-window outbound burst with 0 inbound replies that immediately confirms a data-plane blackout. */
    public static final long BLACKOUT_IMMEDIATE_TX_DELTA = 20L;
    /** Consecutive blackout strikes before forcing reconnect / bypass failover. */
    public static final int BLACKOUT_STRIKE_LIMIT = 2;
    /** Maximum UI tap debounce window so the WARP control never feels stuck or unresponsive. */
    public static final long UI_CLICK_DEBOUNCE_MS = 250L;

    public static final int DATA_PLANE_HEALTHY = 0;
    public static final int DATA_PLANE_SUSPECT = 1;
    public static final int DATA_PLANE_BLACKOUT = 2;

    private long generation;
    private int state = STOPPED;
    private long confirmedAt = -1;
    private long firstUpAt = -1;
    private int servicePid = -1;

    public synchronized long begin() {
        generation++;
        state = STARTING;
        confirmedAt = -1;
        firstUpAt = -1;
        servicePid = -1;
        return generation;
    }

    public synchronized boolean accept(long attempt, int result, long now) {
        if (attempt != generation || result < STARTING || result > RECONNECTING) return false;
        if (state == STOPPED || state == FAILED) return false;
        state = result;
        if (result == UP) {
            if (firstUpAt < 0) firstUpAt = now;
            confirmedAt = now;
        } else {
            confirmedAt = -1;
            if (result == STOPPED || result == FAILED) {
                firstUpAt = -1;
                servicePid = -1;
            }
        }
        return true;
    }

    public synchronized void recordServicePid(long attempt, int pid) {
        if (attempt == generation && pid > 0 && state != STOPPED && state != FAILED) {
            servicePid = pid;
        }
    }

    public synchronized int servicePid() {
        return servicePid;
    }

    public synchronized int state() {
        return state;
    }

    public synchronized long firstUpAt() {
        return firstUpAt;
    }

    public synchronized void stop() {
        generation++;
        state = STOPPED;
        confirmedAt = -1;
        firstUpAt = -1;
        servicePid = -1;
    }

    public synchronized boolean isCurrent(long attempt) { return generation == attempt; }

    public synchronized boolean isUp(long now) {
        long age = now - confirmedAt;
        return state == UP && confirmedAt >= 0 && age >= 0 && age <= HEARTBEAT_TTL_MS;
    }

    public synchronized boolean isReconnecting() {
        return state == RECONNECTING;
    }

    public synchronized boolean isStartingOrReconnecting() {
        return state == STARTING || state == RECONNECTING;
    }

    /**
     * Reconciles a locally cached {@link #UP} verdict against live heartbeat freshness,
     * isolated service process liveness, and Android VPN/TUN interface liveness.
     *
     * @return {@code true} if a stale/zombie {@code UP} state was just detected and cleared to {@link #FAILED}.
     */
    public synchronized boolean invalidateIfUnhealthy(long now, boolean processAlive, boolean vpnActive) {
        if (state != UP) return false;
        if (isUp(now) && processAlive && vpnActive) return false;
        state = FAILED;
        confirmedAt = -1;
        firstUpAt = -1;
        servicePid = -1;
        return true;
    }

    /**
     * Pure data-plane blackout classifier: detects silent MASQUE/WireGuard carrier blackouts
     * where outbound traffic advances while zero inbound replies arrive.
     */
    public static int evaluateDataPlaneHealth(long txDelta, long rxDelta, int priorStrikes) {
        return evaluateDataPlaneHealth(txDelta, rxDelta, priorStrikes, true);
    }

    /**
     * Session-aware blackout classifier: only allows single-window {@link #BLACKOUT_IMMEDIATE_TX_DELTA}
     * fast-path when {@code sessionFailed} is true; otherwise requires {@link #BLACKOUT_STRIKE_LIMIT}
     * consecutive blackout checks so transient LTE bursts never tear down a healthy TUN.
     */
    public static int evaluateDataPlaneHealth(long txDelta, long rxDelta, int priorStrikes,
                                              boolean sessionFailed) {
        if (rxDelta > 0L) return DATA_PLANE_HEALTHY;
        if (sessionFailed && txDelta >= BLACKOUT_IMMEDIATE_TX_DELTA) return DATA_PLANE_BLACKOUT;
        if (txDelta >= BLACKOUT_MIN_TX_DELTA) {
            int strikes = Math.max(0, priorStrikes) + 1;
            return strikes >= BLACKOUT_STRIKE_LIMIT ? DATA_PLANE_BLACKOUT : DATA_PLANE_SUSPECT;
        }
        return DATA_PLANE_HEALTHY;
    }

    /**
     * Iron UI invariant: the WARP button/toggle MUST NEVER lock into a disabled state in ANY phase
     * (DISCONNECTED/STOPPED, STARTING, UP, RECONNECTING, FAILOVER, or FAILED).
     */
    public static boolean isControlEnabledForState(int warpState, boolean failoverActive) {
        return true;
    }

    /** Short click debounce guard (<= 250ms) to filter accidental double-taps without locking UI. */
    public static boolean shouldIgnoreRapidTap(long lastTapElapsedMs, long nowElapsedMs) {
        return lastTapElapsedMs > 0L
                && nowElapsedMs >= lastTapElapsedMs
                && (nowElapsedMs - lastTapElapsedMs) < UI_CLICK_DEBOUNCE_MS;
    }

    /**
     * Determines whether tapping the WARP toggle/button should immediately force-stop/cancel
     * instead of starting a duplicate connection attempt.
     */
    public static boolean shouldCancelOnTap(boolean configWarpEnabled, boolean operationPending,
                                            boolean tunnelUp, boolean reconnecting) {
        return configWarpEnabled || operationPending || tunnelUp || reconnecting;
    }
}
