package org.colgram.core;

import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.ResultReceiver;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;

/** Owns the only MASQUE runtime, its encrypted carrier and both TUN directions. */
public final class ColgramMasqueVpnService extends VpnService {
    private static final String TAG = "ColgramMasqueVpn";
    private static final String ACTION_START = "org.colgram.core.masque.START";
    private static final String ACTION_STOP = "org.colgram.core.masque.STOP";
    private static final String ACTION_PING = "org.colgram.core.masque.PING";
    private static final String PREFS_ALWAYS_ON = "colgram_masque_always_on";
    private static final String KEY_ALWAYS_ON_ACTIVE = "warp_active";
    private static final String KEY_ALWAYS_ON_BIND = "bind";
    private static final String KEY_ALWAYS_ON_EDGE = "edge";
    private static final String KEY_ALWAYS_ON_SOCKS = "socks";
    private static final String STOCK_TELEGRAM_PACKAGE = "org.telegram.messenger";
    private static final String CHANNEL = "colgram_warp";
    private static final int FOREGROUND_ID = 0x4302;
    /** Doze-aware NAT keepalive / heartbeat cadence (45s active, 90s screen-off/Doze, 180s idle screen-off 0-delta). */
    static final long ACTIVE_HEARTBEAT_INTERVAL_MS = 45_000L;
    static final long DOZE_HEARTBEAT_INTERVAL_MS = 90_000L;
    static final long IDLE_DOZE_HEARTBEAT_INTERVAL_MS = 180_000L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static volatile ColgramMasqueVpnService activeServiceInstance;
    private static final java.util.concurrent.atomic.AtomicLong OWNERS = new java.util.concurrent.atomic.AtomicLong();
    private final long nativeOwner = OWNERS.incrementAndGet();
    private final java.util.concurrent.atomic.AtomicBoolean cleanupScheduled = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile ParcelFileDescriptor tun;
    private volatile Thread worker;
    private volatile Thread receiver;
    private volatile boolean running;
    private volatile long generation;
    private volatile int lastStartId = -1;
    private volatile long packetsHandled, repliesWritten, syntheticRejects;
    private volatile long v2TcpPacketsHandled;
    private volatile long lastHeartbeatTx, lastHeartbeatRx, lastHeartbeatTcpTx;
    private volatile long lastNativeSent = -1L, lastNativeRecv = -1L;
    private volatile long v2EstablishedBaselineReplies, v2EstablishedBaselineRxBytes;
    private volatile long lastV2PayloadRxBytes;
    private volatile long v2PayloadStallSinceMs;
    private volatile int v2PayloadStallStrikes;
    private volatile boolean v2RealRxObserved;
    private volatile int consecutiveBlackoutChecks;
    private volatile boolean lastHeartbeatZeroTrafficDelta;
    private volatile boolean terminalReported;
    private volatile String warpVerdict;
    private volatile String lastTrace = "";
    private volatile String startupStage;
    private volatile ResultReceiver statusReceiver;
    private volatile String activeBind;
    private volatile String activeEdge;
    private volatile String explicitEdgeOverride;
    private volatile String[] edgeCandidates;
    private volatile String activeSocks;
    private volatile Boolean intentExcludeStockTelegram;
    private volatile Boolean intentV2Mode;
    private volatile boolean userStopped;
    private volatile boolean lastStartExplicit;
    private volatile long serviceSessionGen;
    private volatile boolean foregroundPromoted;
    private volatile boolean everPromotedInCycle;
    private volatile int consecutiveHeartbeatMisses;
    private volatile int reconnectFailures;
    private volatile boolean sessionEverReachedUp;
    private volatile int midBootstrapTopologyRestarts;
    private volatile long lastMidBootstrapTopologyRestartMs;
    private volatile long lastPhysicalHandle = -1L;
    private volatile boolean physicalMonitorHasNetwork;
    private volatile String lastV2WorkingEdgeIp;
    private volatile org.colgram.core.net.MasqueTlsDialer.TlsMode lastV2WorkingTlsMode;
    private volatile String v2ActiveEdgeIp;
    private volatile org.colgram.core.net.MasqueTlsDialer.TlsMode v2ActiveTlsMode;
    private volatile org.colgram.core.net.MasqueTlsDialer.TlsMode v2DemotedTlsMode;
    static final long V2_STALLED_EDGE_MODE_TTL_MS = 10L * 60_000L;
    static final long V2_PIN_CONFIRM_PAYLOAD_BYTES = 65_536L;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> v2StalledEdgeModes =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int V2_TUN_TX_QUEUE_CAP = 512;
    private static final TunTxItem V2_TUN_TX_POISON = new TunTxItem(null, false);
    private volatile java.util.concurrent.ArrayBlockingQueue<TunTxItem> v2TunTxQueue;
    private volatile Thread v2TunTxThread;
    private volatile org.colgram.core.net.MasqueH2Carrier v2Carrier;
    private volatile java.io.FileOutputStream v2TunOut;
    private final Object v2TunWriteLock = new Object();

    static final class TunTxItem {
        final byte[] data;
        final boolean synthetic;
        TunTxItem(byte[] data, boolean synthetic) {
            this.data = data;
            this.synthetic = synthetic;
        }
    }

    static String v2EdgeModeKey(String edgeIp, org.colgram.core.net.MasqueTlsDialer.TlsMode mode) {
        String e = edgeIp == null ? "" : edgeIp.trim().toLowerCase(java.util.Locale.US);
        String m = mode == null ? "" : mode.name();
        return e + "|" + m;
    }

    private void markV2EdgeModeStalled(String edgeIp, org.colgram.core.net.MasqueTlsDialer.TlsMode mode) {
        if (edgeIp == null || edgeIp.isEmpty() || mode == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        v2StalledEdgeModes.entrySet().removeIf(e -> e.getValue() == null || now >= e.getValue());
        v2StalledEdgeModes.put(v2EdgeModeKey(edgeIp, mode), now + V2_STALLED_EDGE_MODE_TTL_MS);
    }

    private boolean isV2EdgeModeStalled(String edgeIp, org.colgram.core.net.MasqueTlsDialer.TlsMode mode) {
        if (edgeIp == null || edgeIp.isEmpty() || mode == null) return false;
        String key = v2EdgeModeKey(edgeIp, mode);
        Long exp = v2StalledEdgeModes.get(key);
        if (exp == null) return false;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now >= exp) {
            v2StalledEdgeModes.remove(key, exp);
            return false;
        }
        return true;
    }

    private static void offerV2TunTx(java.util.concurrent.ArrayBlockingQueue<TunTxItem> q,
                                     byte[] src, int off, int len, boolean synthetic) {
        if (q == null || src == null || len <= 0) return;
        byte[] copy = java.util.Arrays.copyOfRange(src, off, off + len);
        TunTxItem item = new TunTxItem(copy, synthetic);
        if (!q.offer(item)) {
            q.poll();
            q.offer(item);
        }
    }

    private void stopV2TunTxWriter() {
        java.util.concurrent.ArrayBlockingQueue<TunTxItem> q = v2TunTxQueue;
        Thread t = v2TunTxThread;
        v2TunTxQueue = null;
        v2TunTxThread = null;
        if (q != null) {
            q.clear();
            q.offer(V2_TUN_TX_POISON);
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
    }

    static int computeV2TunMtu(boolean physicalMetered, boolean physicalHasIpv6) {
        return (!physicalMetered && !physicalHasIpv6) ? 1380 : 1280;
    }

    private static boolean hasPhysicalGlobalIpv6(android.net.ConnectivityManager cm,
                                                 android.net.Network physical) {
        if (cm == null || physical == null) return false;
        try {
            android.net.LinkProperties lp = cm.getLinkProperties(physical);
            if (lp == null || lp.getLinkAddresses() == null) return false;
            for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                if (la == null) continue;
                java.net.InetAddress addr = la.getAddress();
                if (!(addr instanceof java.net.Inet6Address)) continue;
                if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress() || addr.isMulticastAddress()
                        || addr.isAnyLocalAddress()) {
                    continue;
                }
                byte[] b = addr.getAddress();
                if (b != null && b.length == 16 && (b[0] & 0xFE) != 0xFC) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }
    private final java.util.concurrent.atomic.AtomicBoolean v2WatchdogInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.ThreadPoolExecutor v2WatchdogExecutor = createV2WatchdogExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean v2Ipv6UpgradeInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final org.colgram.core.net.MasqueTelegramNat64 v2TelegramNat =
            new org.colgram.core.net.MasqueTelegramNat64();
    private volatile long lastV2NatLogMs;
    private volatile long lastDcMapReloadMs;
    private volatile java.util.concurrent.atomic.AtomicBoolean activeDialCancelled;
    private volatile java.util.concurrent.atomic.AtomicBoolean activeRaceCancelled;
    private volatile java.util.Set<java.net.Socket> activeRaceSockets;
    private final java.util.Set<java.net.Socket> activeDialSockets =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<java.net.Socket, Boolean>());
    private static final ThreadLocal<String> START_HINT_EDGE = new ThreadLocal<>();
    private static final ThreadLocal<String> START_HINT_MODE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> START_EXPLICIT_USER = new ThreadLocal<>();
    private static final ThreadLocal<Long> START_SESSION_GEN = new ThreadLocal<>();
    private static final long V2_ENROL_BUDGET_MS = 8_000L;
    private static final long V2_BOOTSTRAP_DIAL_BUDGET_MS = 10_000L;
    private static final int V2_EDGE_DIAL_TIMEOUT_MS = 2_500;
    private static final long V2_POST_OPEN_PING_TIMEOUT_MS = 1_800L;
    private static final long V2_POST_TUN_PING_TIMEOUT_MS = 3_500L;
    private static final long V2_PHASE1_RACE_BUDGET_MS = 4_500L;
    private static final long V2_PHASE2_RACE_BUDGET_MS = 3_600L;
    private static final long V2_INITIAL_HANDSHAKE_HEARTBEAT_MS = 8_000L;
    private static final String EXTRA_EXCLUDE_STOCK_TG = "exclude_stock_tg";
    private static final String EXTRA_V2_MODE = "v2_mode";
    static final String EXTRA_HINT_EDGE_IP = "extra_hint_edge_ip";
    static final String EXTRA_HINT_TLS_MODE = "extra_hint_tls_mode";
    static final String EXTRA_EXPLICIT_USER_START = "explicit_user_start";
    static final String EXTRA_SESSION_GEN = "session_gen";
    private android.net.ConnectivityManager.NetworkCallback physicalCallback;
    private Runnable pendingNetworkReconnect;
    private Runnable pendingNetworkProbe;
    private Runnable pendingTopologyEvent;
    private static final long TOPOLOGY_EVENT_DEBOUNCE_MS = 1_500L;
    private static final int MAX_INITIAL_STARTUP_RETRIES = 1;
    private static final int MAX_RECONNECT_FAILURES = 6;
    private static final int MAX_MID_BOOTSTRAP_TOPOLOGY_RESTARTS = 2;
    private static final long MID_BOOTSTRAP_TOPOLOGY_DEBOUNCE_MS = 1_500L;
    private static final long NETWORK_RECONNECT_DEBOUNCE_MS = 1_500L;
    static final long NETWORK_PROBE_DEBOUNCE_MS = 3_000L;
    static final long OFFLINE_HEARTBEAT_INTERVAL_MS = 8_000L;
    static final int RECEIVE_EMPTY_RECONNECT_THRESHOLD = 20;

    /**
     * Computes the Doze-aware MASQUE heartbeat / NAT keepalive delay in milliseconds.
     * Uses 45s active / 90s Doze so NAT mappings stay warm and {@link ColgramWarpState#HEARTBEAT_TTL_MS}
     * (360s) never expires in the background even when {@link ColgramPowerGuard#intervalFactor} is high.
     */
    static long computeHeartbeatIntervalMs(boolean screenInteractive, boolean powerThrottled) {
        if (!screenInteractive || powerThrottled) {
            return DOZE_HEARTBEAT_INTERVAL_MS;
        }
        return ACTIVE_HEARTBEAT_INTERVAL_MS;
    }

    /** Stretches idle background heartbeat to 180s (half of 360s HEARTBEAT_TTL_MS) when screen OFF and 0 packet deltas. */
    static long computeHeartbeatIntervalMs(boolean screenInteractive, boolean powerThrottled,
                                           boolean zeroTrafficDelta) {
        if (!screenInteractive && zeroTrafficDelta) {
            return IDLE_DOZE_HEARTBEAT_INTERVAL_MS;
        }
        return computeHeartbeatIntervalMs(screenInteractive, powerThrottled);
    }

    /**
     * Selects the MASQUE edge for a given connection/retry attempt.
     * Explicit user overrides are preserved verbatim; attempt 0 lets the native client run its
     * built-in primary H3 + H2/TCP fallback sequence; retries rotate across diverse Cloudflare
     * WARP/MASQUE subnets and alternate ports.
     */
    static String selectEdgeForAttempt(String[] candidates, int attemptIndex, String explicitOverride) {
        if (explicitOverride != null && !explicitOverride.trim().isEmpty()) {
            return explicitOverride.trim();
        }
        if (attemptIndex <= 0 || candidates == null || candidates.length == 0) {
            return null;
        }
        int idx = Math.floorMod(attemptIndex - 1, candidates.length);
        return candidates[idx];
    }

    static boolean isFgsStartRestricted(Throwable t) {
        if (t == null) return false;
        if (android.os.Build.VERSION.SDK_INT >= 31
                && t instanceof android.app.ForegroundServiceStartNotAllowedException) {
            return true;
        }
        if (t instanceof SecurityException) return true;
        String name = t.getClass().getSimpleName();
        return name != null && name.contains("ForegroundServiceStartNotAllowed");
    }

    private long nextHeartbeatDelayMs() {
        boolean screenOn = ColgramPowerGuard.isScreenInteractive(ColgramMasqueVpnService.this);
        boolean throttled = ColgramPowerGuard.shouldThrottleNetwork(ColgramMasqueVpnService.this)
                || ColgramOptimizer.shouldThrottleBackgroundNetwork(ColgramMasqueVpnService.this);
        return computeHeartbeatIntervalMs(screenOn, throttled, lastHeartbeatZeroTrafficDelta);
    }

    /** Parses native {@code colgram_masque_capsule_stats} ("sent=X received=Y ...") into {sent, recv}. */
    static long[] parseNativeCapsuleCounters(String stats) {
        if (stats == null || stats.isEmpty()) return new long[]{-1L, -1L};
        long sent = -1L;
        long recv = -1L;
        for (String token : stats.split("\\s+")) {
            if (token.startsWith("sent=")) {
                try { sent = Long.parseLong(token.substring(5)); } catch (NumberFormatException ignored) {}
            } else if (token.startsWith("received=")) {
                try { recv = Long.parseLong(token.substring(9)); } catch (NumberFormatException ignored) {}
            }
        }
        return new long[]{sent, recv};
    }

    private boolean isTunAlive() {
        ParcelFileDescriptor fd = tun;
        try {
            return fd != null && fd.getFileDescriptor() != null && fd.getFileDescriptor().valid();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isV2Mode() {
        Boolean extra = intentV2Mode;
        if (extra != null) return extra.booleanValue();
        try {
            return ColgramConfig.isNetPulseMobileV2Enabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private boolean isExcludeStockTelegramEnabled() {
        Boolean extra = intentExcludeStockTelegram;
        if (extra != null) return extra.booleanValue();
        try {
            ColgramConfig.init(getApplicationContext());
            return ColgramConfig.isExcludeStockTelegramFromVpn();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private org.colgram.core.net.MasqueIdentityStore.ProtectSocket createVpnSocketProtector() {
        return new org.colgram.core.net.MasqueIdentityStore.ProtectSocket() {
            @Override
            public boolean protect(java.net.Socket s) {
                boolean ok = ColgramMasqueVpnService.this.protect(s);
                if (!ok) {
                    Log.w(TAG, "VpnService.protect(Socket) returned false");
                }
                return ok;
            }

            @Override
            public boolean protectFd(int fd) {
                boolean ok = ColgramMasqueVpnService.this.protect(fd);
                if (!ok) {
                    Log.w(TAG, "VpnService.protect(fd=" + fd + ") returned false");
                }
                return ok;
            }

            @Override
            public boolean supportsFdProtect() {
                return true;
            }
        };
    }

    private static void closeSocketsQuietly(java.util.Set<java.net.Socket> sockets) {
        if (sockets == null || sockets.isEmpty()) return;
        for (java.net.Socket s : sockets) {
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
        }
        sockets.clear();
    }

    private void abortActiveDialSockets() {
        java.util.concurrent.atomic.AtomicBoolean flag = activeDialCancelled;
        if (flag != null) {
            flag.set(true);
        }
        java.util.concurrent.atomic.AtomicBoolean raceFlag = activeRaceCancelled;
        if (raceFlag != null) {
            raceFlag.set(true);
        }
        closeSocketsQuietly(activeDialSockets);
        closeSocketsQuietly(activeRaceSockets);
    }

    static java.util.List<String> subtractIpv4HostCidrs(byte[] ipv4) {
        java.util.List<String> routes = new java.util.ArrayList<>(32);
        if (ipv4 == null || ipv4.length != 4) {
            routes.add("0.0.0.0/0");
            return routes;
        }
        long host = ((ipv4[0] & 0xFFL) << 24)
                | ((ipv4[1] & 0xFFL) << 16)
                | ((ipv4[2] & 0xFFL) << 8)
                | (ipv4[3] & 0xFFL);
        long prefixBase = 0L;
        for (int prefixLen = 1; prefixLen <= 32; prefixLen++) {
            long bit = 1L << (32 - prefixLen);
            long sibling = ((host & bit) != 0L) ? prefixBase : (prefixBase | bit);
            routes.add(((sibling >>> 24) & 0xFFL) + "."
                    + ((sibling >>> 16) & 0xFFL) + "."
                    + ((sibling >>> 8) & 0xFFL) + "."
                    + (sibling & 0xFFL) + "/" + prefixLen);
            prefixBase |= (host & bit);
        }
        return routes;
    }

    static boolean shouldForwardV2TunPacket(byte[] buf, int len) {
        if (buf == null || len < 20) return false;
        int ver = (buf[0] >>> 4) & 0x0F;
        if (ver == 4) {
            int d0 = buf[16] & 0xFF;
            if ((d0 & 0xF0) == 0xE0) return false; // 224.0.0.0/4 multicast
            if (d0 == 255 && (buf[17] & 0xFF) == 255
                    && (buf[18] & 0xFF) == 255 && (buf[19] & 0xFF) == 255) {
                return false; // 255.255.255.255 limited broadcast
            }
            if (d0 == 169 && (buf[17] & 0xFF) == 254) return false; // 169.254.0.0/16 link-local
            return true;
        }
        if (ver == 6) {
            if (len < 40) return false;
            int b0 = buf[24] & 0xFF;
            int b1 = buf[25] & 0xFF;
            if (b0 == 0xFF) return false; // ff00::/8 multicast (RS/MLD/mDNS)
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return false; // fe80::/10 link-local
            return true;
        }
        return false;
    }

    private static boolean isTcpPhaseError(Throwable ex) {
        if (ex == null || ex.getMessage() == null) return false;
        String msg = ex.getMessage();
        if (msg.contains("phase=tcp ")) return true;
        return msg.contains("phase=native-oob ")
                && !msg.contains("ProtectRejected")
                && !msg.contains("NetworkBind");
    }

    private static boolean isAuthOrPinFailure(Throwable ex) {
        if (org.colgram.core.net.MasqueTlsDialer.isSpkiPinMismatch(ex)) return true;
        if (ex == null || ex.getMessage() == null) return false;
        String msg = ex.getMessage().toLowerCase(java.util.Locale.US);
        return msg.contains("401") || msg.contains("403")
                || msg.contains("spki") || msg.contains("pin");
    }

    private static boolean isPrimaryConsumerMasqueEdge(String edgeIp) {
        if (edgeIp == null || edgeIp.isEmpty()) return false;
        for (String primary : org.colgram.core.net.MasqueTlsDialer.PRIMARY_EDGE_IPS) {
            if (primary.equalsIgnoreCase(edgeIp)) return true;
        }
        return "2606:4700:103::".equalsIgnoreCase(edgeIp);
    }

    private org.colgram.core.net.MasqueIdentityStore.ProtectSocket createSoftPreEstablishSocketProtector() {
        return new org.colgram.core.net.MasqueIdentityStore.ProtectSocket() {
            @Override
            public boolean protect(java.net.Socket s) {
                boolean ok = ColgramMasqueVpnService.this.protect(s);
                if (!ok) {
                    Log.w(TAG, "pre-establish VpnService.protect(Socket) returned false (API<33); continuing");
                }
                return true;
            }

            @Override
            public boolean protectFd(int fd) {
                boolean ok = ColgramMasqueVpnService.this.protect(fd);
                if (!ok) {
                    Log.w(TAG, "pre-establish VpnService.protect(fd=" + fd + ") returned false (API<33); continuing");
                }
                return true;
            }

            @Override
            public boolean supportsFdProtect() {
                return true;
            }
        };
    }

    private static boolean isPhysicalNetworkCellular(android.net.ConnectivityManager cm,
                                                     android.net.Network physical) {
        if (cm == null || physical == null) return false;
        try {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(physical);
            if (caps == null) return false;
            boolean meteredWifiHotspot = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                    && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            return (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                    && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                    || meteredWifiHotspot;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isIpv4OrIpv6TcpPacket(byte[] buf, int len) {
        if (buf == null || len < 20) return false;
        int ver = (buf[0] >>> 4) & 0x0F;
        if (ver == 4) return (buf[9] & 0xFF) == 6;
        if (ver == 6 && len >= 40) return (buf[6] & 0xFF) == 6;
        return false;
    }

    private void postGuardedStopSelf(final long expectedGeneration, final int startIdSnapshot) {
        handler.post(() -> {
            if (generation != expectedGeneration) return;
            try {
                if (startIdSnapshot > 0) {
                    stopSelfResult(startIdSnapshot);
                } else {
                    stopSelf();
                }
            } catch (Throwable ignored) {}
        });
    }

    private boolean isNativeSessionHealthy() {
        if (isV2Mode()) {
            org.colgram.core.net.MasqueH2Carrier c = v2Carrier;
            return c != null && c.isOpen();
        }
        if (!ColgramMasqueNative.isLoadedInThisProcess()) return false;
        String stage = ColgramMasqueNative.sessionProgress();
        return stage != null && !stage.startsWith("failed") && !stage.startsWith("none");
    }

    private long[] currentSessionCapsuleCounters() {
        if (isV2Mode()) {
            org.colgram.core.net.MasqueH2Carrier c = v2Carrier;
            if (c == null) return new long[]{-1L, -1L};
            return new long[]{c.getTxBytes(), c.getRxBytes()};
        }
        return parseNativeCapsuleCounters(ColgramMasqueNative.capsuleStats());
    }

    static int classifyTunPacketPriority(byte[] buf, int len) {
        if (buf == null || len < 20) return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE;
        int ver = (buf[0] >>> 4) & 0x0F;
        if (ver == 4) {
            int proto = buf[9] & 0xFF;
            if (proto == 17 || proto == 1) {
                return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS;
            }
            if (proto == 6) {
                int ihl = (buf[0] & 0x0F) * 4;
                if (ihl >= 20 && len >= ihl + 20) {
                    int dataOff = ((buf[ihl + 12] & 0xFF) >>> 4) * 4;
                    int tcpFlags = buf[ihl + 13] & 0xFF;
                    int ipTotal = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                    int effectiveLen = ipTotal >= ihl + 20 ? Math.min(len, ipTotal) : len;
                    if (dataOff >= 20 && effectiveLen == ihl + dataOff && (tcpFlags & 0x1F) == 0x10) {
                        return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE;
                    }
                }
                if (len <= 128) {
                    return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS;
                }
                return len <= 1_024
                        ? org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE
                        : org.colgram.core.net.MasqueH2Carrier.TX_PRIO_BULK;
            }
            return len <= 1_024
                    ? org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE
                    : org.colgram.core.net.MasqueH2Carrier.TX_PRIO_BULK;
        }
        if (ver == 6 && len >= 40) {
            int nh = buf[6] & 0xFF;
            if (nh == 17 || nh == 58) {
                return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS;
            }
            if (nh == 6) {
                if (len >= 60) {
                    int dataOff = ((buf[52] & 0xFF) >>> 4) * 4;
                    int tcpFlags = buf[53] & 0xFF;
                    int payloadLen = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
                    int effectiveLen = payloadLen > 0 ? Math.min(len, 40 + payloadLen) : len;
                    if (dataOff >= 20 && effectiveLen == 40 + dataOff && (tcpFlags & 0x1F) == 0x10) {
                        return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE;
                    }
                }
                if (len <= 148) {
                    return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_CTRL_UDP_DNS;
                }
                return len <= 1_024
                        ? org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE
                        : org.colgram.core.net.MasqueH2Carrier.TX_PRIO_BULK;
            }
            return len <= 1_024
                    ? org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE
                    : org.colgram.core.net.MasqueH2Carrier.TX_PRIO_BULK;
        }
        return org.colgram.core.net.MasqueH2Carrier.TX_PRIO_INTERACTIVE;
    }

    private static void closeResourcesAsync(final org.colgram.core.net.MasqueH2Carrier carrier,
                                            final java.io.FileOutputStream tunOut,
                                            final ParcelFileDescriptor tunFd,
                                            final String reason) {
        if (carrier == null && tunOut == null && tunFd == null) return;
        Thread closer = new Thread(() -> {
            if (tunFd != null) {
                try { tunFd.close(); } catch (Throwable ignored) {}
            }
            if (tunOut != null) {
                try { tunOut.close(); } catch (Throwable ignored) {}
            }
            if (carrier != null) {
                try { carrier.close(reason); } catch (Throwable ignored) {}
            }
        }, "colgram-masque-v2-close");
        closer.setDaemon(true);
        closer.start();
    }

    private static java.util.concurrent.ThreadPoolExecutor createV2WatchdogExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<Runnable>(4),
                new java.util.concurrent.ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "colgram-masque-v2-wd");
                        t.setDaemon(true);
                        return t;
                    }
                });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private void offloadV2Watchdog(final org.colgram.core.net.MasqueH2Carrier target,
                                   final long wdAttempt,
                                   final boolean screenOn,
                                   final boolean activeFlows,
                                   final boolean dozeOrCoolLock) {
        if (target == null || !v2WatchdogInFlight.compareAndSet(false, true)) return;
        Runnable task = () -> {
            try {
                long[] tier = org.colgram.core.net.MasqueH2Engine.computeCryoRadioKeepaliveTier(
                        screenOn, screenOn, dozeOrCoolLock, false);
                target.retuneKeepalive(
                        (int) tier[0], (int) tier[1], (int) tier[2], (int) tier[3], tier[4]);
                target.checkWatchdogNow(screenOn, activeFlows);
            } catch (Throwable ignored) {
            } finally {
                v2WatchdogInFlight.set(false);
            }
            if (!target.isOpen() && v2Carrier == target && running
                    && generation == wdAttempt && !userStopped && !cleanupScheduled.get()) {
                handler.post(() -> {
                    if (v2Carrier != target || !running || generation != wdAttempt
                            || userStopped || cleanupScheduled.get()) {
                        return;
                    }
                    if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                        scheduleReconnect("v2-watchdog", 500L);
                    } else {
                        fail("Соединение WARP потеряно (нет ответа от шлюза)");
                    }
                });
            }
        };
        try {
            v2WatchdogExecutor.execute(task);
        } catch (Throwable rejected) {
            v2WatchdogInFlight.set(false);
        }
    }

    private void handleV2TunWriteError(org.colgram.core.net.MasqueH2Carrier carrier,
                                       long attempt,
                                       java.io.IOException ioe) {
        if (v2Carrier == carrier && running && generation == attempt
                && !userStopped && !cleanupScheduled.get()) {
            Log.w(TAG, "WARP V2 TUN write failed (" + ioe.getMessage() + "); reconnecting");
            running = false;
            if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                scheduleReconnect("v2-tun-write:" + ioe.getClass().getSimpleName(), 250L);
            } else {
                fail("Ошибка записи в VPN-интерфейс WARP");
            }
        }
    }

    static long remainingDialBudgetMs(long deadlineNs, long nowNs, int perAttemptCapMs) {
        long remMs = (deadlineNs - nowNs) / 1_000_000L;
        if (remMs < 500L) return 0L;
        return Math.min(perAttemptCapMs, remMs);
    }

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!running || userStopped || cleanupScheduled.get()) return;
            if (hasAuthoritativeExternalVpn()) {
                stopForExternalVpn("Активен другой Android VPN");
                return;
            }
            if (isRevokedMarkerSet()) {
                stopRevoked("Разрешение Android VPN отозвано");
                return;
            }
            if (!isTunAlive()) {
                if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                    scheduleReconnect("tun-closed", 250L);
                    return;
                }
                fail("VPN-интерфейс WARP закрыт системой");
                return;
            }
            long dcNow = android.os.SystemClock.elapsedRealtime();
            if (lastDcMapReloadMs == 0L || dcNow < lastDcMapReloadMs || (dcNow - lastDcMapReloadMs) >= 60_000L) {
                lastDcMapReloadMs = dcNow;
                try { ColgramTelegramDcAddresses.reloadIfStale(getApplicationContext()); } catch (Throwable ignored) {}
            }
            // CG64 [TOP-3]: Avoid per-heartbeat cm.getAllNetworks() Binder scan when physicalCallback
            // is actively tracking topology and confirms a live physical handle.
            boolean needPhysicalPoll = (physicalCallback == null || !physicalMonitorHasNetwork || lastPhysicalHandle == -1L);
            if (needPhysicalPoll) {
                android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                android.net.Network bestPhys = cm != null ? findBestPhysicalNetwork(cm) : null;
                if (cm != null && bestPhys == null) {
                    lastPhysicalHandle = -1L;
                    physicalMonitorHasNetwork = false;
                    report(ColgramWarpState.RECONNECTING, "Нет подключения к сети · ожидание…", "offline");
                    foregroundSafe("WARP: ожидание сети…");
                    handler.removeCallbacks(this);
                    handler.postDelayed(this, OFFLINE_HEARTBEAT_INTERVAL_MS);
                    return;
                } else if (bestPhys != null) {
                    lastPhysicalHandle = networkHandleOf(bestPhys);
                    physicalMonitorHasNetwork = true;
                }
            }
            if (isV2Mode()) {
                org.colgram.core.net.MasqueH2Carrier c = v2Carrier;
                if (c == null || !c.isOpen()) {
                    if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                        scheduleReconnect("v2-carrier-closed", 500L);
                        return;
                    }
                    fail("Соединение WARP прервано");
                    return;
                }
                long curTx = packetsHandled;
                long curRx = repliesWritten;
                long curTcpTx = v2TcpPacketsHandled;
                long tunTxDelta = Math.max(0L, curTx - lastHeartbeatTx);
                long tunRxDelta = Math.max(0L, curRx - lastHeartbeatRx);
                long tcpTxDelta = Math.max(0L, curTcpTx - lastHeartbeatTcpTx);
                long txDelta = tunTxDelta;
                long rxDelta = tunRxDelta;
                lastHeartbeatTx = curTx;
                lastHeartbeatRx = curRx;
                lastHeartbeatTcpTx = curTcpTx;
                long nativeRxDelta = 0L;
                long[] cStats = currentSessionCapsuleCounters();
                if (cStats[0] >= 0L && cStats[1] >= 0L) {
                    if (lastNativeSent >= 0L && lastNativeRecv >= 0L) {
                        txDelta = Math.max(txDelta, Math.max(0L, cStats[0] - lastNativeSent));
                        nativeRxDelta = Math.max(0L, cStats[1] - lastNativeRecv);
                        rxDelta = Math.max(rxDelta, nativeRxDelta);
                    }
                    lastNativeSent = cStats[0];
                    lastNativeRecv = cStats[1];
                }
                if (!v2RealRxObserved
                        && (curRx > v2EstablishedBaselineReplies
                                || (cStats[1] >= 0L && cStats[1] > v2EstablishedBaselineRxBytes))) {
                    v2RealRxObserved = true;
                    reconnectFailures = 0;
                    Log.i(TAG, "WARP V2 first real inbound RX observed (replies=" + curRx
                            + ", carrierRxBytes=" + cStats[1] + ")");
                }
                final boolean screenOn = ColgramPowerGuard.isScreenInteractive(ColgramMasqueVpnService.this);
                final boolean dozeOrCoolLock = ColgramPowerGuard.isDeviceIdle(ColgramMasqueVpnService.this)
                        || ColgramPowerGuard.isCoolLockActive(ColgramMasqueVpnService.this);
                final boolean activeFlows = (txDelta > 0L || rxDelta > 0L);
                offloadV2Watchdog(c, generation, screenOn, activeFlows, dozeOrCoolLock);
                long effectiveRxPkts = nativeRxDelta > 0L ? Math.max(tunRxDelta, 1L) : tunRxDelta;
                int health = ColgramWarpState.evaluateDataPlaneHealth(
                        tunTxDelta, effectiveRxPkts, consecutiveBlackoutChecks, !c.isOpen());
                if (health == ColgramWarpState.DATA_PLANE_SUSPECT) {
                    consecutiveBlackoutChecks++;
                    Log.i(TAG, "WARP V2 heartbeat suspect (strike=" + consecutiveBlackoutChecks
                            + ", tunTxDelta=" + tunTxDelta + ", tunRxDelta=" + tunRxDelta
                            + ", nativeRxDelta=" + nativeRxDelta + ", syntheticRejects=" + syntheticRejects + ")");
                    handler.removeCallbacks(this);
                    handler.postDelayed(this, 5_000L);
                    return;
                }
                if (health == ColgramWarpState.DATA_PLANE_BLACKOUT) {
                    consecutiveBlackoutChecks = 0;
                    Log.i(TAG, "WARP V2 heartbeat blackout (tunTxDelta=" + tunTxDelta
                            + ", tunRxDelta=" + tunRxDelta + ", nativeRxDelta=" + nativeRxDelta
                            + ", syntheticRejects=" + syntheticRejects + ", failures=" + reconnectFailures
                            + "); triggering reconnect");
                    if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                        scheduleReconnect("v2-data-plane-blackout", 250L);
                        return;
                    }
                    fail("Соединение WARP потеряно (нет ответа от туннеля)");
                    return;
                }
                long curPayloadRx = Math.max(0L, c.getPayloadRxBytes());
                long payloadRxDelta = curPayloadRx >= lastV2PayloadRxBytes
                        ? (curPayloadRx - lastV2PayloadRxBytes) : 0L;
                lastV2PayloadRxBytes = curPayloadRx;
                long nowElapsedStall = android.os.SystemClock.elapsedRealtime();
                long lastPingAckMs = c.getLastPingAckMs();
                long pingAckAgeMs = lastPingAckMs > 0L
                        ? Math.max(0L, org.colgram.core.net.MasqueH2Carrier.monotonicMs() - lastPingAckMs)
                        : Long.MAX_VALUE;
                // Require active TCP flow zero-RX >=20s OR H2 PING timeout (>=20s); never kill idle WARP on stray UDP.
                if (tcpTxDelta > 0L && payloadRxDelta == 0L) {
                    if (v2PayloadStallSinceMs <= 0L || nowElapsedStall < v2PayloadStallSinceMs) {
                        v2PayloadStallSinceMs = nowElapsedStall;
                    }
                    v2PayloadStallStrikes++;
                    long stallAgeMs = Math.max(0L, nowElapsedStall - v2PayloadStallSinceMs);
                    if (v2PayloadStallStrikes >= 2 && (pingAckAgeMs >= 20_000L || stallAgeMs >= 20_000L)) {
                        v2PayloadStallStrikes = 0;
                        v2PayloadStallSinceMs = 0L;
                        Log.i(TAG, "WARP V2 16KB payload stall detected (curPayloadRx=" + curPayloadRx
                                + ", tcpTxDelta=" + tcpTxDelta + ", pingAckAgeMs=" + pingAckAgeMs
                                + ", stallAgeMs=" + stallAgeMs + "); rotating carrier");
                        if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                            scheduleReconnect("v2-16kb-payload-stall", 250L);
                            return;
                        }
                        fail("Соединение WARP потеряно (блокировка потока)");
                        return;
                    }
                    handler.removeCallbacks(this);
                    handler.postDelayed(this, 5_000L);
                    return;
                } else if (payloadRxDelta > 0L || tcpTxDelta == 0L) {
                    v2PayloadStallStrikes = 0;
                    v2PayloadStallSinceMs = 0L;
                }
                if (curPayloadRx >= V2_PIN_CONFIRM_PAYLOAD_BYTES
                        && v2ActiveEdgeIp != null && v2ActiveTlsMode != null
                        && !isV2EdgeModeStalled(v2ActiveEdgeIp, v2ActiveTlsMode)) {
                    lastV2WorkingEdgeIp = v2ActiveEdgeIp;
                    lastV2WorkingTlsMode = v2ActiveTlsMode;
                    if (v2DemotedTlsMode == v2ActiveTlsMode) {
                        v2DemotedTlsMode = null;
                    }
                }
                consecutiveBlackoutChecks = 0;
                consecutiveHeartbeatMisses = 0;
                if (v2RealRxObserved) {
                    reconnectFailures = 0;
                }
                lastHeartbeatZeroTrafficDelta = (txDelta == 0L && rxDelta == 0L);
                report(ColgramWarpState.UP, null);
                // Drive active heartbeat via carrier watchdog cadence (2-8s when active/screen-on,
                // 45-180s when idle/screen-off).
                long nextDelay = nextHeartbeatDelayMs();
                long wdDelay = c.nextWatchdogDelayMs(
                        org.colgram.core.net.MasqueH2Carrier.monotonicMs(),
                        screenOn,
                        activeFlows || screenOn);
                if (screenOn && (activeFlows || wdDelay < 15_000L)) {
                    nextDelay = Math.min(nextDelay, Math.max(2_000L, Math.min(8_000L, wdDelay)));
                }
                handler.postDelayed(this, nextDelay);
                return;
            }
            String stage = ColgramMasqueNative.sessionProgress();
            if (stage == null || stage.startsWith("failed") || stage.startsWith("none")) {
                int misses = ++consecutiveHeartbeatMisses;
                boolean fatalStage = stage != null && stage.startsWith("failed");
                if (!fatalStage && misses < 2) {
                    handler.postDelayed(this, 3_000L);
                    return;
                }
                if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                    scheduleReconnect("heartbeat:" + stage, 500L);
                    return;
                }
                fail("Соединение WARP прервано: " + stage);
                return;
            }
            long curTx = packetsHandled;
            long curRx = repliesWritten;
            long tunTxDelta = Math.max(0L, curTx - lastHeartbeatTx);
            long tunRxDelta = Math.max(0L, curRx - lastHeartbeatRx);
            lastHeartbeatTx = curTx;
            lastHeartbeatRx = curRx;

            long nativeTxDelta = 0L;
            long nativeRxDelta = 0L;
            long[] nativeCounters = parseNativeCapsuleCounters(ColgramMasqueNative.capsuleStats());
            if (nativeCounters[0] >= 0L && nativeCounters[1] >= 0L) {
                if (lastNativeSent >= 0L && lastNativeRecv >= 0L) {
                    nativeTxDelta = Math.max(0L, nativeCounters[0] - lastNativeSent);
                    nativeRxDelta = Math.max(0L, nativeCounters[1] - lastNativeRecv);
                }
                lastNativeSent = nativeCounters[0];
                lastNativeRecv = nativeCounters[1];
            }

            long txDelta = Math.max(tunTxDelta, nativeTxDelta);
            long rxDelta = Math.max(tunRxDelta, nativeRxDelta);
            boolean sessionFailed = stage.startsWith("failed") || stage.startsWith("none");
            int health = ColgramWarpState.evaluateDataPlaneHealth(
                    txDelta, rxDelta, consecutiveBlackoutChecks, sessionFailed);
            if (health == ColgramWarpState.DATA_PLANE_SUSPECT) {
                consecutiveBlackoutChecks++;
                handler.removeCallbacks(this);
                handler.postDelayed(this, 5_000L);
                return;
            }
            if (health == ColgramWarpState.DATA_PLANE_BLACKOUT) {
                consecutiveBlackoutChecks = 0;
                Log.w(TAG, "WARP data-plane blackout (txDelta=" + txDelta + ", rxDelta=" + rxDelta + "); triggering reconnect");
                if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                    scheduleReconnect("data-plane-blackout", 250L);
                    return;
                }
                fail("Соединение WARP потеряно (нет ответа от туннеля)");
                return;
            }
            consecutiveBlackoutChecks = 0;
            consecutiveHeartbeatMisses = 0;
            reconnectFailures = 0;
            lastHeartbeatZeroTrafficDelta = (txDelta == 0L && rxDelta == 0L);
            report(ColgramWarpState.UP, null);
            handler.postDelayed(this, nextHeartbeatDelayMs());
        }
    };

    public static Intent start(Context context, String bind, String edge) {
        return start(context, bind, edge, null);
    }

    public static Intent start(Context context, String bind, String edge, String socks) {
        return start(context, bind, edge, socks, null);
    }

    private static final class NonRecoverableBootstrapException extends IllegalStateException {
        NonRecoverableBootstrapException(String message) {
            super(message);
        }

        NonRecoverableBootstrapException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static boolean isRecoverableBootstrapError(Throwable error) {
        if (error == null) return false;
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (cur instanceof NonRecoverableBootstrapException) return false;
            if (cur instanceof SecurityException) return false;
            if (cur instanceof UnsatisfiedLinkError) return false;
            if (cur instanceof NoClassDefFoundError) return false;
        }
        return true;
    }

    private boolean isVpnPreparedSafe() {
        return !userStopped && !isRevokedMarkerSet();
    }

    private boolean isBlockedByRevoke(boolean allowStaleMarkerBeforeEstablish) {
        if (userStopped) return true;
        if (allowStaleMarkerBeforeEstablish && !sessionEverReachedUp) {
            return false;
        }
        return isRevokedMarkerSet();
    }

    public static Intent startWithSessionGen(Context context, String bind, String edge, String socks,
                                             ResultReceiver receiver, String hintEdgeIp, String hintTlsMode,
                                             boolean explicitUserStart, long sessionGen) {
        START_SESSION_GEN.set(sessionGen);
        try {
            return start(context, bind, edge, socks, receiver, hintEdgeIp, hintTlsMode, explicitUserStart);
        } finally {
            START_SESSION_GEN.remove();
        }
    }

    public static Intent start(Context context, String bind, String edge, String socks,
                               ResultReceiver receiver, String hintEdgeIp, String hintTlsMode) {
        return start(context, bind, edge, socks, receiver, hintEdgeIp, hintTlsMode, false);
    }

    public static Intent start(Context context, String bind, String edge, String socks,
                               ResultReceiver receiver, String hintEdgeIp, String hintTlsMode,
                               boolean explicitUserStart) {
        START_HINT_EDGE.set(hintEdgeIp);
        START_HINT_MODE.set(hintTlsMode);
        START_EXPLICIT_USER.set(explicitUserStart);
        try {
            return start(context, bind, edge, socks, receiver);
        } finally {
            START_HINT_EDGE.remove();
            START_HINT_MODE.remove();
            START_EXPLICIT_USER.remove();
        }
    }

    public static Intent start(Context context, String bind, String edge, String socks, ResultReceiver receiver) {
        if (context == null) {
            throw new IllegalStateException("Нет контекста приложения");
        }
        final boolean explicitUser = Boolean.TRUE.equals(START_EXPLICIT_USER.get());
        // Passive external-VPN & revoke checks ONLY: never invoke prepareVpn() automatically here
        // because AOSP immediately revokes any active third-party VPN when prior consent is sticky.
        // UI consent is obtained on explicit user tap; missing consent fails closed when establish() returns null.
        if (ColgramWarpMasqueTunnel.hasAuthoritativeExternalVpn(context)) {
            String msg = "Активен другой Android VPN";
            if (receiver != null) {
                try {
                    Bundle data = new Bundle();
                    data.putString("error", msg);
                    receiver.send(ColgramWarpState.STOPPED, data);
                } catch (Throwable ignored) {}
            }
            throw new IllegalStateException(msg);
        }
        if (!explicitUser && ColgramWarpMasqueTunnel.hasRevokedMarker(context)) {
            String msg = "Разрешение Android VPN отозвано";
            if (receiver != null) {
                try {
                    Bundle data = new Bundle();
                    data.putString("error", msg);
                    receiver.send(ColgramWarpState.STOPPED, data);
                } catch (Throwable ignored) {}
            }
            throw new IllegalStateException(msg);
        }
        Intent intent = new Intent(context, ColgramMasqueVpnService.class).setAction(ACTION_START);
        intent.putExtra("bind", bind).putExtra("edge", edge).putExtra("socks", socks);
        try {
            intent.putExtra(EXTRA_EXCLUDE_STOCK_TG, ColgramConfig.isExcludeStockTelegramFromVpn());
            intent.putExtra(EXTRA_V2_MODE, ColgramConfig.isNetPulseMobileV2Enabled());
        } catch (Throwable ignored) {}
        String hintEdge = START_HINT_EDGE.get();
        if (hintEdge != null && !hintEdge.trim().isEmpty()) {
            intent.putExtra(EXTRA_HINT_EDGE_IP, hintEdge.trim());
        }
        String hintMode = START_HINT_MODE.get();
        if (hintMode != null && !hintMode.trim().isEmpty()) {
            intent.putExtra(EXTRA_HINT_TLS_MODE, hintMode.trim());
        }
        if (Boolean.TRUE.equals(START_EXPLICIT_USER.get())) {
            intent.putExtra(EXTRA_EXPLICIT_USER_START, true);
        }
        Long sessGen = START_SESSION_GEN.get();
        if (sessGen != null && sessGen > 0L) {
            intent.putExtra(EXTRA_SESSION_GEN, sessGen.longValue());
        }
        if (receiver != null) intent.putExtra("status_receiver", receiver);
        android.content.ComponentName component;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) component = context.startForegroundService(intent);
            else component = context.startService(intent);
        } catch (RuntimeException restricted) {
            String msg = isFgsStartRestricted(restricted)
                    ? "Запуск WARP в фоне ограничен Android; работает авто-обход"
                    : ("Запуск сервиса WARP: " + restricted.getMessage());
            Log.w(TAG, "startForegroundService guarded failure: " + restricted.getClass().getSimpleName()
                    + ": " + restricted.getMessage());
            if (receiver != null) {
                try {
                    Bundle data = new Bundle();
                    data.putString("error", msg);
                    receiver.send(ColgramWarpState.FAILED, data);
                } catch (Throwable ignored) {}
            }
            throw new IllegalStateException(msg, restricted);
        }
        if (component == null) throw new IllegalStateException("Сервис WARP отсутствует в сборке");
        return null;
    }

    /** Lightweight non-FGS wake ping so :colgram_masque immediately refreshes UI heartbeat after Doze. */
    public static void ping(Context context) {
        if (context == null) return;
        try {
            Intent pingIntent = new Intent(context, ColgramMasqueVpnService.class).setAction(ACTION_PING);
            context.startService(pingIntent);
        } catch (Throwable ignored) {}
    }

    public static void stop(Context context) {
        if (context == null) return;
        // Android may still hold the VpnService binding. stopService alone defers
        // onDestroy until that binding disappears, leaving the TUN routing packets.
        // The explicit command closes the TUN immediately, before stopSelf/unbind.
        Intent stopIntent = new Intent(context, ColgramMasqueVpnService.class).setAction(ACTION_STOP);
        try {
            context.startService(stopIntent);
        } catch (Throwable ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        activeServiceInstance = this;
        try { ColgramConfig.init(getApplicationContext()); } catch (Throwable ignored) {}
        try { ColgramTelegramDcAddresses.init(getApplicationContext()); } catch (Throwable ignored) {}
        cleanupScheduled.set(false);
        userStopped = false;
        ensureNotificationChannel();
    }

    static boolean shouldRestoreFromAlwaysOn(String action, boolean nullIntent,
                                               boolean userUnlocked, boolean warpWasActive) {
        if (!userUnlocked || !warpWasActive) {
            return false;
        }
        return VpnService.SERVICE_INTERFACE.equals(action) || nullIntent;
    }

    /** Pure decision gate: never call builder.establish() if consent was revoked or another VPN holds the slot. */
    static boolean shouldAbortForExternalVpnOrRevoke(boolean vpnPrepared, boolean externalVpnActive,
                                                      boolean api30Plus, boolean reconnectingOwnSession) {
        if (!vpnPrepared) {
            return true;
        }
        return externalVpnActive && (api30Plus || !reconnectingOwnSession);
    }

    private boolean hasAuthoritativeExternalVpn() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            return hasActiveExternalVpn(cm);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isRevokedMarkerSet() {
        return ColgramWarpMasqueTunnel.hasRevokedMarker(this);
    }

    private void persistAlwaysOnState(boolean active, String bind, String edge, String socks) {
        if (!ColgramBootJobService.isUserUnlocked(this)) {
            return;
        }
        try {
            android.content.SharedPreferences.Editor ed =
                    getSharedPreferences(PREFS_ALWAYS_ON, MODE_PRIVATE).edit()
                            .putBoolean(KEY_ALWAYS_ON_ACTIVE, active);
            if (active) {
                ed.putString(KEY_ALWAYS_ON_BIND, bind);
                ed.putString(KEY_ALWAYS_ON_EDGE, edge);
                ed.putString(KEY_ALWAYS_ON_SOCKS, socks);
            }
            ed.apply();
        } catch (Throwable ignored) {}
    }

    private boolean isAlwaysOnWarpActive() {
        if (!ColgramBootJobService.isUserUnlocked(this)) {
            return false;
        }
        try {
            return ColgramConfig.safeGetBoolean(
                    getSharedPreferences(PREFS_ALWAYS_ON, MODE_PRIVATE),
                    KEY_ALWAYS_ON_ACTIVE, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        String action = intent == null ? null : intent.getAction();
        Log.i(TAG, "onStartCommand action=" + action + " startId=" + startId
                + " running=" + running + " v2=" + isV2Mode());
        if (ACTION_PING.equals(action)) {
            if (running && isTunAlive() && !userStopped && !cleanupScheduled.get()) {
                handler.removeCallbacks(heartbeat);
                handler.post(heartbeat);
            } else if (!running && (worker == null || !worker.isAlive())) {
                if (!terminalReported) {
                    report(ColgramWarpState.STOPPED, null);
                }
                if (!foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()) {
                    foregroundSafe("WARP: остановка");
                }
                stopForegroundSafe();
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            userStopped = true;
            persistAlwaysOnState(false, null, null, null);
            if (cleanupScheduled.get()) {
                stopForegroundSafe();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            // Android 12-15 FGS contract: if ACTION_STOP is queued behind startForegroundService(ACTION_START),
            // promote briefly once before stopForeground/stopSelf so ForegroundServiceDidNotStartInTimeException never fires.
            if (!foregroundPromoted && !everPromotedInCycle) {
                foregroundSafe("WARP: завершение работы");
            }
            stopTunnel(); stopSelf(startId); return START_NOT_STICKY;
        }
        boolean alwaysOnRestore = shouldRestoreFromAlwaysOn(
                action, intent == null, ColgramBootJobService.isUserUnlocked(this), isAlwaysOnWarpActive());
        if (intent == null && !alwaysOnRestore) {
            userStopped = true;
            if (!foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()) {
                stopForegroundSafe();
            }
            stopTunnel(); stopSelf(startId); return START_NOT_STICKY;
        }
        if (VpnService.SERVICE_INTERFACE.equals(action) && !alwaysOnRestore) {
            if (!running) {
                if (!foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()) {
                    foregroundSafe("WARP: остановка");
                }
                stopForegroundSafe();
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action) && !alwaysOnRestore) {
            if (!running) {
                if (!foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()) {
                    foregroundSafe("WARP: остановка");
                }
                stopForegroundSafe();
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (alwaysOnRestore) {
            boolean extVpn = hasAuthoritativeExternalVpn();
            boolean revoked = isRevokedMarkerSet();
            boolean warpDesired = true;
            try {
                warpDesired = ColgramConfig.isWarpDesiredCrossProcess(this);
            } catch (Throwable ignored) {}
            if (extVpn || revoked || !warpDesired) {
                Log.i(TAG, "Always-On WARP restore skipped: extVpn=" + extVpn
                        + " revoked=" + revoked + " warpDesired=" + warpDesired);
                persistAlwaysOnState(false, null, null, null);
                if (!foregroundPromoted && !everPromotedInCycle && !cleanupScheduled.get()) {
                    if (intent != null) {
                        foregroundSafe("WARP: остановка");
                    } else {
                        stopForegroundSafe();
                    }
                }
                stopForegroundSafe();
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        if (intent != null && intent.hasExtra(EXTRA_EXCLUDE_STOCK_TG)) {
            intentExcludeStockTelegram = intent.getBooleanExtra(EXTRA_EXCLUDE_STOCK_TG, false);
        } else if (!alwaysOnRestore) {
            intentExcludeStockTelegram = null;
        }
        if (intent != null && intent.hasExtra(EXTRA_V2_MODE)) {
            intentV2Mode = intent.getBooleanExtra(EXTRA_V2_MODE, true);
        } else if (!alwaysOnRestore) {
            intentV2Mode = null;
        }
        boolean hadPriorCleanup = cleanupScheduled.getAndSet(false);
        everPromotedInCycle = false;
        userStopped = false;
        terminalReported = false;
        consecutiveHeartbeatMisses = 0;
        consecutiveBlackoutChecks = 0;
        reconnectFailures = 0;
        lastHeartbeatZeroTrafficDelta = false;
        statusReceiver = intent != null ? intent.getParcelableExtra("status_receiver") : null;
        try {
            foreground(alwaysOnRestore
                    ? "WARP: восстановление Always-On канала"
                    : "WARP: подключение и проверка защищённого канала");
        } catch (Throwable error) {
            fail("Запуск сервиса WARP: " + error.getMessage());
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        final boolean explicitUserStart = !alwaysOnRestore && intent != null
                && intent.getBooleanExtra(EXTRA_EXPLICIT_USER_START, false);
        long intentSessionGen = (intent != null) ? intent.getLongExtra(EXTRA_SESSION_GEN, 0L) : 0L;
        serviceSessionGen = intentSessionGen > 0L
                ? intentSessionGen
                : ColgramWarpMasqueTunnel.currentSessionGeneration(this);
        if (!hadPriorCleanup && running && isTunAlive() && isNativeSessionHealthy()
                && !hasAuthoritativeExternalVpn() && isVpnPreparedSafe()) {
            if (explicitUserStart && !userStopped) {
                ColgramWarpMasqueTunnel.setRevokedMarker(this, false);
            }
            handler.removeCallbacks(heartbeat);
            handler.post(heartbeat);
            return START_NOT_STICKY;
        }
        if (hasAuthoritativeExternalVpn()) {
            stopForExternalVpn("Активен другой Android VPN");
            return START_NOT_STICKY;
        }
        if (!explicitUserStart && isRevokedMarkerSet()) {
            stopRevoked("Разрешение Android VPN отозвано");
            return START_NOT_STICKY;
        }
        lastPhysicalHandle = -1L;
        sessionEverReachedUp = false;
        midBootstrapTopologyRestarts = 0;
        lastMidBootstrapTopologyRestartMs = 0L;
        try {
            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
        } catch (Throwable ignored) {}
        if (intent != null) {
            String hintEdge = intent.getStringExtra(EXTRA_HINT_EDGE_IP);
            if (hintEdge != null && !hintEdge.trim().isEmpty()) {
                lastV2WorkingEdgeIp = hintEdge.trim();
            }
            String hintModeRaw = intent.getStringExtra(EXTRA_HINT_TLS_MODE);
            if (hintModeRaw != null && !hintModeRaw.trim().isEmpty()) {
                try {
                    lastV2WorkingTlsMode = org.colgram.core.net.MasqueTlsDialer.TlsMode.valueOf(hintModeRaw.trim());
                } catch (IllegalArgumentException ignored) {}
            }
        }
        boolean hadPreviousSession = hadPriorCleanup || running || tun != null
                || (worker != null && worker.isAlive());
        if (hadPreviousSession) {
            org.colgram.core.net.MasqueH2Carrier oldV2;
            java.io.FileOutputStream oldTunOut;
            ParcelFileDescriptor oldTun;
            synchronized (this) {
                if (pendingNetworkReconnect != null) {
                    handler.removeCallbacks(pendingNetworkReconnect);
                    pendingNetworkReconnect = null;
                }
                if (pendingNetworkProbe != null) {
                    handler.removeCallbacks(pendingNetworkProbe);
                    pendingNetworkProbe = null;
                }
                handler.removeCallbacks(heartbeat);
                running = false;
                oldV2 = v2Carrier;
                v2Carrier = null;
                oldTunOut = v2TunOut;
                v2TunOut = null;
                oldTun = tun;
                tun = null;
                abortActiveDialSockets();
                if (worker != null) worker.interrupt();
                if (receiver != null) receiver.interrupt();
                worker = null;
                receiver = null;
                stopV2TunTxWriter();
            }
            // Write cross-process reconnecting_until marker BEFORE closing oldTun so UI never reports false drop.
            ColgramWarpMasqueTunnel.markReconnectingUntil(this, System.currentTimeMillis() + 18_000L);
            if (oldTun != null) {
                try { oldTun.close(); } catch (Throwable ignored) {}
            }
            closeResourcesAsync(oldV2, null, null, "reconnect");
        }
        final long attempt = ++generation;
        final String bind;
        final String edge;
        final String socks;
        if (alwaysOnRestore) {
            android.content.SharedPreferences sp = getSharedPreferences(PREFS_ALWAYS_ON, MODE_PRIVATE);
            bind = ColgramConfig.safeGetString(sp, KEY_ALWAYS_ON_BIND, null);
            edge = ColgramConfig.safeGetString(sp, KEY_ALWAYS_ON_EDGE, null);
            socks = ColgramConfig.safeGetString(sp, KEY_ALWAYS_ON_SOCKS, null);
        } else {
            bind = intent.getStringExtra("bind");
            edge = intent.getStringExtra("edge");
            socks = intent.getStringExtra("socks");
        }
        activeBind = bind;
        explicitEdgeOverride = (edge == null || edge.trim().isEmpty()) ? null : edge.trim();
        // CG41 P0 #3: Never resolve WARP/MASQUE edge DNS/DoH on the main thread inside
        // onStartCommand() — resolve candidates lazily on the bootstrap() worker thread!
        edgeCandidates = explicitEdgeOverride != null ? new String[]{explicitEdgeOverride} : null;
        activeEdge = explicitEdgeOverride;
        activeSocks = socks;
        lastStartExplicit = explicitUserStart;
        registerPhysicalNetworkMonitor();
        launchBootstrapWorker(attempt, bind, activeEdge, socks, "enrolling", hadPreviousSession, alwaysOnRestore, 0);
        return START_NOT_STICKY;
    }

    private void launchBootstrapWorker(final long attempt, final String bind, final String edge,
                                       final String socks, final String initialStage,
                                       final boolean closePrevious, final boolean reconnecting,
                                       final int retryAttempt) {
        report(reconnecting ? ColgramWarpState.RECONNECTING : ColgramWarpState.STARTING,
                reconnecting ? "Переподключение WARP…" : null, initialStage);
        worker = new Thread(() -> bootstrap(attempt, bind, edge, socks, closePrevious, retryAttempt), "colgram-masque-start");
        worker.setDaemon(true);
        worker.setUncaughtExceptionHandler((th, ex) -> Log.e(TAG, "Uncaught in " + th.getName(), ex));
        worker.start();
        // Native starts on its worker. Relay only progress from this attempt, and
        // stop polling as soon as the service owns an established TUN.
        if (!isV2Mode()) {
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (generation != attempt || running || worker == null || !worker.isAlive()) return;
                    if ("enrolling".equals(startupStage) && ColgramMasqueNative.isLoadedInThisProcess()) {
                        String progress = ColgramMasqueNative.sessionProgress();
                        if (progress != null && progress.startsWith("dialing")) {
                            reportDialingFromPoll(attempt);
                        }
                    }
                    if ("enrolling".equals(startupStage)) handler.postDelayed(this, 350L);
                }
            }, 350L);
        }
    }

    private synchronized void scheduleReconnect(String reason, long delayMs) {
        if (userStopped || cleanupScheduled.get()) return;
        if (shouldAbortForExternalVpnOrRevoke(
                true, hasAuthoritativeExternalVpn(),
                android.os.Build.VERSION.SDK_INT >= 30, false)) {
            stopForExternalVpn("Активен другой Android VPN");
            return;
        }
        if (isBlockedByRevoke(lastStartExplicit)) {
            stopRevoked("Разрешение Android VPN отозвано");
            return;
        }
        running = false;
        handler.removeCallbacks(heartbeat);
        report(ColgramWarpState.RECONNECTING, "Переподключение WARP…", "reconnecting");
        foregroundSafe("WARP: переподключение…");
        if (pendingNetworkReconnect != null) {
            handler.removeCallbacks(pendingNetworkReconnect);
        }
        Runnable task = () -> {
            if (shouldAbortForExternalVpnOrRevoke(
                    true, hasAuthoritativeExternalVpn(),
                    android.os.Build.VERSION.SDK_INT >= 30, false)) {
                stopForExternalVpn("Активен другой Android VPN");
                return;
            }
            if (isBlockedByRevoke(lastStartExplicit)) {
                stopRevoked("Разрешение Android VPN отозвано");
                return;
            }
            org.colgram.core.net.MasqueH2Carrier oldV2;
            java.io.FileOutputStream oldTunOut;
            ParcelFileDescriptor oldTun;
            final long nextAttempt;
            final int failuresSnapshot;
            final String nextEdge;
            synchronized (ColgramMasqueVpnService.this) {
                pendingNetworkReconnect = null;
                if (userStopped || cleanupScheduled.get()) return;
                if ("v2-data-plane-blackout".equals(reason)
                        || "v2-16kb-payload-stall".equals(reason)
                        || reason.contains("zero-rx")
                        || reason.contains("post-tun-ping")) {
                    markV2EdgeModeStalled(v2ActiveEdgeIp, v2ActiveTlsMode);
                    if (v2ActiveTlsMode != null) {
                        v2DemotedTlsMode = v2ActiveTlsMode;
                    }
                    lastV2WorkingEdgeIp = null;
                    lastV2WorkingTlsMode = null;
                }
                stopV2TunTxWriter();
                if ("bootstrap-network-changed".equals(reason)
                        || "v2-v6-identity-upgraded".equals(reason)) {
                    // Mid-bootstrap topology switch or clean IPv6 identity upgrade: do not burn reconnectFailures.
                } else if (!reason.startsWith("network")) {
                    reconnectFailures++;
                } else if (sessionEverReachedUp) {
                    reconnectFailures = 0;
                }
                failuresSnapshot = reconnectFailures;
                nextAttempt = ++generation;
                running = false;
                handler.removeCallbacks(heartbeat);
                oldV2 = v2Carrier;
                v2Carrier = null;
                oldTunOut = v2TunOut;
                v2TunOut = null;
                oldTun = tun;
                tun = null;
                abortActiveDialSockets();
                if (worker != null && worker != Thread.currentThread()) worker.interrupt();
                if (receiver != null && receiver != Thread.currentThread()) receiver.interrupt();
                worker = null;
                receiver = null;
                nextEdge = selectEdgeForAttempt(edgeCandidates, failuresSnapshot, explicitEdgeOverride);
                activeEdge = nextEdge;
            }
            // Write cross-process reconnecting_until marker BEFORE closing oldTun so UI never reports false drop.
            ColgramWarpMasqueTunnel.markReconnectingUntil(this, System.currentTimeMillis() + 18_000L);
            // Close oldTun synchronously BEFORE launching next bootstrap worker so routes/TUN are clean.
            if (oldTun != null) {
                try { oldTun.close(); } catch (Throwable ignored) {}
            }
            closeResourcesAsync(oldV2, null, null, "reconnect");
            synchronized (ColgramMasqueVpnService.this) {
                if (userStopped || cleanupScheduled.get() || generation != nextAttempt) return;
                Log.i(TAG, "reconnecting WARP tunnel (" + reason + ", attempt=" + failuresSnapshot
                        + ", edge=" + (nextEdge == null ? "default-h3-h2" : nextEdge) + ")");
                launchBootstrapWorker(nextAttempt, activeBind, nextEdge, activeSocks, "dialing", true, true, failuresSnapshot);
            }
        };
        pendingNetworkReconnect = task;
        handler.postDelayed(task, Math.max(0L, delayMs));
    }

    private boolean current(long attempt) { return generation == attempt && !Thread.currentThread().isInterrupted(); }

    private void bootstrap(long attempt, String bind, String edge, String socks,
                           boolean closePrevious, int retryAttempt) {
        try {
            if (shouldAbortForExternalVpnOrRevoke(
                    true, hasAuthoritativeExternalVpn(),
                    android.os.Build.VERSION.SDK_INT >= 30, false)) {
                stopForExternalVpn("Активен другой Android VPN");
                return;
            }
            if (isBlockedByRevoke(lastStartExplicit)) {
                stopRevoked("Разрешение Android VPN отозвано");
                return;
            }
            if (isV2Mode()) {
                bootstrapV2(attempt, retryAttempt);
                return;
            }
            if (!ColgramMasqueNative.isAvailable()) throw new NonRecoverableBootstrapException(ColgramMasqueNative.unavailableReason());
            // CG41 P0 #3: Resolve MASQUE edge candidates off the main thread, passing this Service context.
            String[] candidates = edgeCandidates;
            if (candidates == null) {
                try {
                    candidates = ColgramWarp.masqueEdgeCandidates(this, explicitEdgeOverride);
                } catch (Throwable ignored) {
                    candidates = ColgramWarp.buildMasqueEdgeCandidates(null, explicitEdgeOverride);
                }
                edgeCandidates = candidates;
            }
            String effectiveEdge = (edge != null && !edge.trim().isEmpty())
                    ? edge.trim()
                    : selectEdgeForAttempt(candidates, retryAttempt, explicitEdgeOverride);
            activeEdge = effectiveEdge;
            if (closePrevious && ColgramMasqueNative.isLoadedInThisProcess()) {
                ColgramMasqueNative.closeSessionOwned(nativeOwner);
                if (!current(attempt)) return;
            }
            // Bootstrap happens BEFORE installing any routes. The carrier's existing
            // socket stays on the physical network, without broad resolver exclusions.
            ColgramMasqueNative.setVpnService(this);
            ColgramMasqueNative.setSocksFront(socks);
            ColgramMasqueNative.openSessionOwned(bind, effectiveEdge, nativeOwner);
            if (!current(attempt)) return;
            String address = ColgramMasqueNative.tunnelAddress();
            if (address == null || address.isEmpty()) throw new IllegalStateException(nativeFailure());
            InetAddress ip = InetAddress.getByName(address);
            if (!(ip instanceof Inet4Address)) throw new IllegalStateException("WARP не выдал IPv4-адрес");
            report(retryAttempt > 0 ? ColgramWarpState.RECONNECTING : ColgramWarpState.STARTING,
                    retryAttempt > 0 ? "Переподключение WARP…" : null, "trace");
            String trace = ColgramMasqueNative.trace(); // The SAME session, not a second measurement.
            if (!current(attempt)) return;
            if (!ColgramMasqueNative.traceIsWarpOn(trace)) {
                String detail = ColgramMasqueNative.lastError();
                throw new IllegalStateException(detail == null
                        ? "Cloudflare не подтвердил, что трафик идёт через WARP"
                        : describeStartupFailure(detail));
            }
            lastTrace = trace;
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.Network physical = findBestPhysicalNetwork(cm);
            if (physical != null) {
                lastPhysicalHandle = networkHandleOf(physical);
                physicalMonitorHasNetwork = true;
            }
            Builder builder = new Builder().setSession("Colgram WARP").setMtu(1280)
                    .addAddress(ip, 32).addRoute("0.0.0.0", 0).addDnsServer("1.1.1.1").setBlocking(true);
            // CG40: Keep Colgram's own package INCLUDED in WARP TUN so tgnet routes directly
            // through WARP (libcolgrammasque.so protects every native fd via VpnService.protect(fd)).
            // Stock Telegram is excluded ONLY when the user explicitly opts into exclude_stock_tg_from_vpn.
            try {
                if (isExcludeStockTelegramEnabled()) {
                    try {
                        builder.addDisallowedApplication(STOCK_TELEGRAM_PACKAGE);
                        Log.i(TAG, "excluded " + STOCK_TELEGRAM_PACKAGE + " from WARP TUN per user setting");
                    } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
                }
            } catch (Throwable ignored) {}
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                try {
                    builder.setMetered(isPhysicalNetworkMetered(cm, physical));
                } catch (Throwable ignored) {}
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1
                    && physical != null) {
                try {
                    builder.setUnderlyingNetworks(new android.net.Network[]{physical});
                } catch (Throwable ignored) {}
            }
            // No IPv6 address/allowFamily: Android blocks IPv6 for this IPv4-only
            // transport rather than leaking it over the physical network.
            if (shouldAbortForExternalVpnOrRevoke(
                    true, hasAuthoritativeExternalVpn(),
                    android.os.Build.VERSION.SDK_INT >= 30, false)) {
                stopForExternalVpn("Активен другой Android VPN");
                return;
            }
            if (isBlockedByRevoke(lastStartExplicit)) {
                stopRevoked("Разрешение Android VPN отозвано");
                return;
            }
            ParcelFileDescriptor descriptor = builder.establish();
            if (descriptor == null) {
                if (hasAuthoritativeExternalVpn()) {
                    stopForExternalVpn("Активен другой Android VPN");
                } else {
                    stopRevoked("Разрешение Android VPN отозвано");
                }
                return;
            }
            final boolean allowClearRevoked = lastStartExplicit
                    && !userStopped && !hasAuthoritativeExternalVpn();
            synchronized (this) {
                if (userStopped || !current(attempt)) { descriptor.close(); return; }
                tun = descriptor;
                running = true;
                sessionEverReachedUp = true;
                midBootstrapTopologyRestarts = 0;
                lastMidBootstrapTopologyRestartMs = 0L;
                consecutiveHeartbeatMisses = 0;
                consecutiveBlackoutChecks = 0;
                reconnectFailures = 0;
                lastHeartbeatZeroTrafficDelta = false;
                lastHeartbeatTx = packetsHandled;
                lastHeartbeatRx = repliesWritten;
                long[] initialCounters = parseNativeCapsuleCounters(ColgramMasqueNative.capsuleStats());
                lastNativeSent = initialCounters[0];
                lastNativeRecv = initialCounters[1];
                warpVerdict = "warp=on";
                if (!userStopped && current(attempt)) {
                    persistAlwaysOnState(true, activeBind, explicitEdgeOverride, activeSocks);
                    if (allowClearRevoked) {
                        ColgramWarpMasqueTunnel.setRevokedMarker(this, false);
                    }
                }
            }
            if (userStopped || !current(attempt)) return;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1) {
                try {
                    setUnderlyingNetworks(physical != null ? new android.net.Network[]{physical} : null);
                } catch (Throwable ignored) {}
            }
            receiver = new Thread(() -> receive(attempt, descriptor), "colgram-masque-receive");
            receiver.setDaemon(true);
            receiver.setUncaughtExceptionHandler((th, ex) -> Log.e(TAG, "Uncaught in " + th.getName(), ex));
            receiver.start();
            report(ColgramWarpState.UP, null);
            handler.post(() -> {
                if (generation == attempt && running) {
                    foregroundSafe("WARP: защищённый канал подключён");
                    handler.removeCallbacks(heartbeat);
                    handler.postDelayed(heartbeat, nextHeartbeatDelayMs());
                }
            });
            pump(attempt, descriptor);
            if (current(attempt) && !userStopped && !cleanupScheduled.get()) {
                running = false;
                throw new java.io.EOFException("VPN-интерфейс WARP закрыт");
            }
        } catch (Throwable error) {
            if (current(attempt)) {
                running = false;
                int retryLimit = sessionEverReachedUp ? MAX_RECONNECT_FAILURES : MAX_INITIAL_STARTUP_RETRIES;
                if (!userStopped && !cleanupScheduled.get()
                        && isRecoverableBootstrapError(error)
                        && reconnectFailures < retryLimit) {
                    scheduleReconnect("bootstrap:" + error.getClass().getSimpleName(), 1_000L);
                    return;
                }
                fail(error.getMessage() == null ? "Ошибка запуска WARP" : error.getMessage());
            }
        } finally {
            int finalRetryLimit = sessionEverReachedUp ? MAX_RECONNECT_FAILURES : MAX_INITIAL_STARTUP_RETRIES;
            if (generation == attempt && (userStopped || cleanupScheduled.get() || terminalReported
                    || reconnectFailures >= finalRetryLimit)) {
                final int stopId = lastStartId;
                stopTunnel();
                postGuardedStopSelf(generation, stopId);
            }
        }
    }

    static String[] selectV2Phase1Edges(String[] edges, String customHost) {
        if (edges == null || edges.length == 0) return new String[0];
        if (customHost != null && !customHost.isEmpty()) {
            return new String[]{edges[0]};
        }
        if (edges.length == 1) return edges;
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
        if (second == null) second = edges[1];
        return new String[]{first, second};
    }

    private static boolean containsEdgeIgnoreCase(String[] arr, String target) {
        if (arr == null || target == null) return false;
        for (String s : arr) {
            if (target.equalsIgnoreCase(s)) return true;
        }
        return false;
    }

    private static final class V2DialLeg {
        final String edgeIp;
        final int port;
        final org.colgram.core.net.MasqueTlsDialer.TlsMode mode;
        final long delayMs;
        final boolean ipv6;

        V2DialLeg(String edgeIp, int port, org.colgram.core.net.MasqueTlsDialer.TlsMode mode,
                  long delayMs, boolean ipv6) {
            this.edgeIp = edgeIp;
            this.port = port;
            this.mode = mode;
            this.delayMs = delayMs;
            this.ipv6 = ipv6;
        }
    }

    private static boolean isIpv6Edge(String edge) {
        return edge != null && edge.indexOf(':') >= 0;
    }

    private static boolean isSniRequiredV2Edge(String edge) {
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

    private static boolean hasMode(org.colgram.core.net.MasqueTlsDialer.TlsMode[] modes,
                                   org.colgram.core.net.MasqueTlsDialer.TlsMode target) {
        if (modes == null || target == null) return false;
        for (org.colgram.core.net.MasqueTlsDialer.TlsMode m : modes) {
            if (m == target) return true;
        }
        return false;
    }

    private static void interruptOtherRacers(Thread[] racers, Thread except) {
        if (racers == null) return;
        for (Thread t : racers) {
            if (t != null && t != except) {
                try { t.interrupt(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void addV2LegUnique(java.util.List<V2DialLeg> legs,
                                       String edgeIp,
                                       int port,
                                       org.colgram.core.net.MasqueTlsDialer.TlsMode mode,
                                       long delayMs) {
        if (legs == null || edgeIp == null || edgeIp.isEmpty() || mode == null) return;
        if (mode == org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI && isSniRequiredV2Edge(edgeIp)) {
            return;
        }
        for (int i = 0; i < legs.size(); i++) {
            V2DialLeg cur = legs.get(i);
            if (cur.port == port && cur.mode == mode && edgeIp.equalsIgnoreCase(cur.edgeIp)) {
                return;
            }
        }
        legs.add(new V2DialLeg(edgeIp, port, mode, delayMs, isIpv6Edge(edgeIp)));
    }

    private org.colgram.core.net.MasqueH2Carrier raceV2Edges(
            final String[] allEdges,
            final String[] phase1Edges,
            final String customHost,
            final int customPort,
            final String hintEdgeIp,
            final org.colgram.core.net.MasqueTlsDialer.TlsMode hintTlsMode,
            final org.colgram.core.net.MasqueIdentityStore.Identity identity,
            final org.colgram.core.net.MasqueTlsDialer.TlsMode[] modes,
            final org.colgram.core.net.MasqueIdentityStore.ProtectSocket preDialProtect,
            final boolean cellular,
            final long dialDeadlineNs,
            final long attempt,
            final java.util.concurrent.atomic.AtomicBoolean dialCancelled,
            final org.colgram.core.net.MasqueH2Carrier.PacketHandler handlerBridge,
            final java.util.concurrent.atomic.AtomicReference<Throwable> lastErrRef,
            final java.util.concurrent.atomic.AtomicBoolean primaryAuthOrPinFailure,
            final java.util.concurrent.atomic.AtomicBoolean v6TcpUnreachable) {
        if (phase1Edges == null || phase1Edges.length == 0) return null;
        final boolean nativeOobAvail = hasMode(modes, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT);
        String v6Edge = null;
        String v4Edge1 = null;
        String v4Edge2 = null;
        for (String e : phase1Edges) {
            if (e == null || e.isEmpty()) continue;
            if (isIpv6Edge(e)) {
                if (v6Edge == null) v6Edge = e;
            } else {
                if (v4Edge1 == null) v4Edge1 = e;
                else if (v4Edge2 == null && !v4Edge1.equalsIgnoreCase(e)) v4Edge2 = e;
            }
        }
        if (allEdges != null && (customHost == null || customHost.isEmpty())) {
            for (String e : allEdges) {
                if (e == null || e.isEmpty()) continue;
                if (isIpv6Edge(e)) {
                    if (v6Edge == null) v6Edge = e;
                } else {
                    if (v4Edge1 == null) v4Edge1 = e;
                    else if (v4Edge2 == null && !v4Edge1.equalsIgnoreCase(e)) v4Edge2 = e;
                }
            }
        }
        final java.util.List<V2DialLeg> legs = new java.util.ArrayList<>(8);
        final org.colgram.core.net.MasqueTlsDialer.TlsMode demotedMode = v2DemotedTlsMode;
        final boolean noSniDemoted = (demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI);
        if (customHost == null || customHost.isEmpty()) {
            boolean hintAdded = false;
            if (hintEdgeIp != null && !hintEdgeIp.isEmpty() && hintTlsMode != null
                    && !isV2EdgeModeStalled(hintEdgeIp, hintTlsMode)
                    && (hintTlsMode != org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT || nativeOobAvail)
                    && !(hintTlsMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI && isSniRequiredV2Edge(hintEdgeIp))) {
                addV2LegUnique(legs, hintEdgeIp, 443, hintTlsMode,
                        hintTlsMode == demotedMode ? 300L : 0L);
                hintAdded = !legs.isEmpty();
            }
            if (v6Edge != null) {
                long d = (hintAdded ? 25L : 0L)
                        + ((isV2EdgeModeStalled(v6Edge, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI) || noSniDemoted) ? 300L : 0L);
                addV2LegUnique(legs, v6Edge, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI, d);
            }
            if (v4Edge1 != null) {
                long noSniPenalty = (isV2EdgeModeStalled(v4Edge1, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI) || noSniDemoted) ? 300L : 0L;
                long recPenalty = (isV2EdgeModeStalled(v4Edge1, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT)
                        || demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT) ? 300L : 0L;
                long oobPenalty = (isV2EdgeModeStalled(v4Edge1, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT)
                        || demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT) ? 300L : 0L;
                long plainPenalty = (isV2EdgeModeStalled(v4Edge1, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN)
                        || demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN) ? 300L : 0L;
                if (noSniDemoted) {
                    addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT, recPenalty);
                    if (nativeOobAvail) {
                        addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 30L + oobPenalty);
                    }
                    addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI, 30L + noSniPenalty);
                } else {
                    addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI,
                            ((v6Edge == null && !hintAdded) ? 0L : 30L) + noSniPenalty);
                    addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT, 60L + recPenalty);
                    if (nativeOobAvail) {
                        addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, 90L + oobPenalty);
                    }
                }
                addV2LegUnique(legs, v4Edge1, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN, 180L + plainPenalty);
            }
            if (v6Edge != null && nativeOobAvail) {
                long d = 120L + ((isV2EdgeModeStalled(v6Edge, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT)
                        || demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT) ? 300L : 0L);
                addV2LegUnique(legs, v6Edge, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, d);
            }
            if (v4Edge2 != null) {
                long recPenalty = (isV2EdgeModeStalled(v4Edge2, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT)
                        || demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT) ? 300L : 0L;
                long noSniPenalty = (isV2EdgeModeStalled(v4Edge2, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI) || noSniDemoted) ? 300L : 0L;
                addV2LegUnique(legs, v4Edge2, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT,
                        (noSniDemoted ? 60L : 120L) + recPenalty);
                addV2LegUnique(legs, v4Edge2, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI, 150L + noSniPenalty);
                if (!nativeOobAvail) {
                    long plainPenalty = (isV2EdgeModeStalled(v4Edge2, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN)
                            || demotedMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN) ? 300L : 0L;
                    addV2LegUnique(legs, v4Edge2, 443, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN, 210L + plainPenalty);
                }
            }
        } else {
            String edgeIp = phase1Edges[0];
            int port = customHost.equalsIgnoreCase(edgeIp) ? customPort : 443;
            boolean sniRequired = isSniRequiredV2Edge(edgeIp);
            if (hintTlsMode != null && edgeIp.equalsIgnoreCase(hintEdgeIp)
                    && !isV2EdgeModeStalled(edgeIp, hintTlsMode)
                    && (hintTlsMode != org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT || nativeOobAvail)
                    && !(sniRequired && hintTlsMode == org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI)) {
                addV2LegUnique(legs, edgeIp, port, hintTlsMode, hintTlsMode == demotedMode ? 300L : 0L);
            }
            long[] singleDelays = {0L, 60L, 150L, 240L};
            for (org.colgram.core.net.MasqueTlsDialer.TlsMode m : modes) {
                if (sniRequired && m == org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI) continue;
                long baseDelay = legs.size() < singleDelays.length ? singleDelays[legs.size()] : 240L;
                long penalty = (isV2EdgeModeStalled(edgeIp, m) || m == demotedMode) ? 300L : 0L;
                addV2LegUnique(legs, edgeIp, port, m, baseDelay + penalty);
            }
        }
        return runV2LegRace(legs, identity, preDialProtect, cellular, dialDeadlineNs, attempt,
                dialCancelled, handlerBridge, lastErrRef, primaryAuthOrPinFailure,
                V2_PHASE1_RACE_BUDGET_MS, v6TcpUnreachable);
    }

    private org.colgram.core.net.MasqueH2Carrier raceV2FallbackLegs(
            final String[] allEdges,
            final String[] phase1Edges,
            final String customHost,
            final int customPort,
            final org.colgram.core.net.MasqueTlsDialer.TlsMode[] modes,
            final org.colgram.core.net.MasqueIdentityStore.Identity identity,
            final org.colgram.core.net.MasqueIdentityStore.ProtectSocket preDialProtect,
            final boolean cellular,
            final long dialDeadlineNs,
            final long attempt,
            final java.util.concurrent.atomic.AtomicBoolean dialCancelled,
            final org.colgram.core.net.MasqueH2Carrier.PacketHandler handlerBridge,
            final java.util.concurrent.atomic.AtomicReference<Throwable> lastErrRef,
            final java.util.concurrent.atomic.AtomicBoolean primaryAuthOrPinFailure,
            final java.util.concurrent.atomic.AtomicBoolean v6TcpUnreachable,
            final long raceBudgetMs) {
        if (allEdges == null || allEdges.length == 0) return null;
        final boolean nativeOobAvail = hasMode(modes, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT);
        String v6Edge = null;
        String primaryV4 = null;
        if (phase1Edges != null) {
            for (String e : phase1Edges) {
                if (e != null && !e.isEmpty() && !isIpv6Edge(e)) {
                    primaryV4 = e;
                    break;
                }
            }
        }
        java.util.List<String> otherV4 = new java.util.ArrayList<>(4);
        int maxEdges = Math.min(allEdges.length, 6);
        for (int i = 0; i < maxEdges; i++) {
            String e = allEdges[i];
            if (e == null || e.isEmpty()) continue;
            if (isIpv6Edge(e)) {
                if (v6Edge == null) v6Edge = e;
            } else {
                if (primaryV4 == null) {
                    primaryV4 = e;
                } else if (!primaryV4.equalsIgnoreCase(e) && !otherV4.contains(e)) {
                    otherV4.add(e);
                }
            }
        }
        final java.util.List<V2DialLeg> legs = new java.util.ArrayList<>(8);
        if (v6Edge != null && (v6TcpUnreachable == null || !v6TcpUnreachable.get())) {
            int v6Port = (customHost != null && !customHost.isEmpty() && customHost.equalsIgnoreCase(v6Edge))
                    ? customPort : 443;
            addV2LegUnique(legs, v6Edge, v6Port, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT, 0L);
            addV2LegUnique(legs, v6Edge, v6Port, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN, 120L);
        }
        // Prioritize remaining IPv4 edges (including .4 and .5, which Phase 1 didn't try).
        int startIdx = (otherV4.size() >= 3) ? 1 : 0;
        long delay = 0L;
        for (int i = startIdx; i < otherV4.size(); i++) {
            String e = otherV4.get(i);
            int port = (customHost != null && !customHost.isEmpty() && customHost.equalsIgnoreCase(e))
                    ? customPort : 443;
            addV2LegUnique(legs, e, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT, delay);
            addV2LegUnique(legs, e, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI, delay + 60L);
            addV2LegUnique(legs, e, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN, delay + 120L);
            if (nativeOobAvail && i == startIdx) {
                addV2LegUnique(legs, e, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT, delay + 180L);
            }
            delay += 60L;
        }
        if (startIdx > 0 && !otherV4.isEmpty()) {
            String secondV4 = otherV4.get(0);
            int port = (customHost != null && !customHost.isEmpty() && customHost.equalsIgnoreCase(secondV4))
                    ? customPort : 443;
            addV2LegUnique(legs, secondV4, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN, 180L);
        }
        if (legs.isEmpty() && primaryV4 != null) {
            int port = (customHost != null && !customHost.isEmpty() && customHost.equalsIgnoreCase(primaryV4))
                    ? customPort : 443;
            addV2LegUnique(legs, primaryV4, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT, 0L);
            addV2LegUnique(legs, primaryV4, port, org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN, 90L);
        }
        return runV2LegRace(legs, identity, preDialProtect, cellular, dialDeadlineNs, attempt,
                dialCancelled, handlerBridge, lastErrRef, primaryAuthOrPinFailure,
                raceBudgetMs, v6TcpUnreachable);
    }

    private org.colgram.core.net.MasqueH2Carrier runV2LegRace(
            final java.util.List<V2DialLeg> legs,
            final org.colgram.core.net.MasqueIdentityStore.Identity identity,
            final org.colgram.core.net.MasqueIdentityStore.ProtectSocket preDialProtect,
            final boolean cellular,
            final long dialDeadlineNs,
            final long attempt,
            final java.util.concurrent.atomic.AtomicBoolean dialCancelled,
            final org.colgram.core.net.MasqueH2Carrier.PacketHandler handlerBridge,
            final java.util.concurrent.atomic.AtomicReference<Throwable> lastErrRef,
            final java.util.concurrent.atomic.AtomicBoolean primaryAuthOrPinFailure,
            final long raceBudgetMs,
            final java.util.concurrent.atomic.AtomicBoolean v6TcpUnreachable) {
        if (legs == null || legs.isEmpty() || !current(attempt) || dialCancelled.get()) {
            return null;
        }
        if ((dialDeadlineNs - System.nanoTime()) / 1_000_000L < 500L) {
            return null;
        }
        final java.util.concurrent.atomic.AtomicBoolean raceCancelled =
                new java.util.concurrent.atomic.AtomicBoolean(dialCancelled.get());
        final java.util.concurrent.atomic.AtomicReference<org.colgram.core.net.MasqueH2Carrier> winner =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        final Object winnerLock = new Object();
        final boolean[] raceClosed = new boolean[]{false};
        final java.util.concurrent.CountDownLatch done =
                new java.util.concurrent.CountDownLatch(legs.size());
        final java.util.Set<java.net.Socket> raceSockets =
                java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<java.net.Socket, Boolean>());
        activeRaceCancelled = raceCancelled;
        activeRaceSockets = raceSockets;
        if (dialCancelled.get() || !current(attempt)) {
            raceCancelled.set(true);
            if (activeRaceCancelled == raceCancelled) activeRaceCancelled = null;
            if (activeRaceSockets == raceSockets) activeRaceSockets = null;
            return null;
        }
        final Thread[] racers = new Thread[legs.size()];
        for (int idx = 0; idx < legs.size(); idx++) {
            final V2DialLeg leg = legs.get(idx);
            Thread racer = new Thread(() -> {
                try {
                    if (leg.delayMs > 0L) {
                        if (raceCancelled.get() || dialCancelled.get() || !current(attempt) || winner.get() != null) {
                            return;
                        }
                        try {
                            Thread.sleep(leg.delayMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    if (leg.ipv6 && v6TcpUnreachable != null && v6TcpUnreachable.get()) {
                        return;
                    }
                    if (raceCancelled.get() || dialCancelled.get() || !current(attempt) || winner.get() != null) {
                        return;
                    }
                    org.colgram.core.net.MasqueH2Carrier wonCarrier = tryV2SingleLeg(
                            leg, identity, preDialProtect, cellular, dialDeadlineNs, attempt,
                            dialCancelled, raceCancelled, raceSockets, winner, winnerLock, raceClosed,
                            handlerBridge, lastErrRef, primaryAuthOrPinFailure, v6TcpUnreachable);
                    if (wonCarrier != null) {
                        closeSocketsQuietly(raceSockets);
                        interruptOtherRacers(racers, Thread.currentThread());
                        while (done.getCount() > 1L) {
                            done.countDown();
                        }
                    }
                } catch (Throwable err) {
                    lastErrRef.compareAndSet(null, err);
                    Log.w(TAG, "v2 race leg failed: " + err.getClass().getSimpleName());
                } finally {
                    done.countDown();
                }
            }, "colgram-masque-v2-race-" + idx);
            racer.setDaemon(true);
            racer.setUncaughtExceptionHandler((t, e) ->
                    Log.w(TAG, "uncaught in " + (t != null ? t.getName() : "colgram-masque-v2-race")
                            + ": " + (e != null ? e.getClass().getSimpleName() : "unknown"), e));
            racers[idx] = racer;
        }
        for (int idx = 0; idx < racers.length; idx++) {
            if (raceCancelled.get() || dialCancelled.get() || !current(attempt) || winner.get() != null) {
                done.countDown();
                continue;
            }
            racers[idx].start();
        }
        try {
            long remBudgetMs = Math.max(0L, (dialDeadlineNs - System.nanoTime()) / 1_000_000L);
            long waitMs = Math.min(remBudgetMs, raceBudgetMs);
            if (waitMs > 0L) {
                done.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (winnerLock) {
                raceClosed[0] = true;
                raceCancelled.set(true);
            }
            interruptOtherRacers(racers, null);
            closeSocketsQuietly(raceSockets);
            if (activeRaceCancelled == raceCancelled) {
                activeRaceCancelled = null;
            }
            if (activeRaceSockets == raceSockets) {
                activeRaceSockets = null;
            }
        }
        return winner.get();
    }

    private org.colgram.core.net.MasqueH2Carrier tryV2SingleLeg(
            V2DialLeg leg,
            org.colgram.core.net.MasqueIdentityStore.Identity identity,
            org.colgram.core.net.MasqueIdentityStore.ProtectSocket preDialProtect,
            boolean cellular,
            long dialDeadlineNs,
            long attempt,
            java.util.concurrent.atomic.AtomicBoolean dialCancelled,
            java.util.concurrent.atomic.AtomicBoolean raceCancelled,
            java.util.Set<java.net.Socket> raceSockets,
            java.util.concurrent.atomic.AtomicReference<org.colgram.core.net.MasqueH2Carrier> winner,
            Object winnerLock,
            boolean[] raceClosed,
            org.colgram.core.net.MasqueH2Carrier.PacketHandler handlerBridge,
            java.util.concurrent.atomic.AtomicReference<Throwable> lastErrRef,
            java.util.concurrent.atomic.AtomicBoolean primaryAuthOrPinFailure,
            java.util.concurrent.atomic.AtomicBoolean v6TcpUnreachable) {
        if (leg.ipv6 && v6TcpUnreachable != null && v6TcpUnreachable.get()) {
            return null;
        }
        if (!current(attempt) || dialCancelled.get() || raceCancelled.get()) {
            return null;
        }
        long dialBudgetMs = remainingDialBudgetMs(dialDeadlineNs, System.nanoTime(), V2_EDGE_DIAL_TIMEOUT_MS);
        if (dialBudgetMs <= 0L) {
            Log.w(TAG, "WARP V2 bootstrap dial budget exhausted (" + V2_BOOTSTRAP_DIAL_BUDGET_MS + "ms)");
            return null;
        }
        org.colgram.core.net.MasqueTlsDialer.DialResult dialed = null;
        org.colgram.core.net.MasqueH2Carrier carrier = null;
        boolean socketsRegistered = false;
        boolean handedOffToWinner = false;
        String closeReason = "v2-cancelled";
        try {
            dialed = org.colgram.core.net.MasqueTlsDialer.dialEdge(
                    leg.edgeIp, leg.port, identity, leg.mode, (int) dialBudgetMs, preDialProtect,
                    cellular, raceCancelled, raceSockets);
            if (dialed.rawSocket != null) {
                raceSockets.add(dialed.rawSocket);
            }
            if (dialed.tlsSocket != null) {
                raceSockets.add(dialed.tlsSocket);
            }
            socketsRegistered = true;
            if (!current(attempt) || dialCancelled.get() || raceCancelled.get()) {
                return null;
            }
            long h2BudgetMs = remainingDialBudgetMs(dialDeadlineNs, System.nanoTime(), V2_EDGE_DIAL_TIMEOUT_MS);
            if (h2BudgetMs <= 0L) {
                Log.w(TAG, "WARP V2 bootstrap H2 budget exhausted (" + V2_BOOTSTRAP_DIAL_BUDGET_MS + "ms)");
                return null;
            }
            long h2DeadlineNs = System.nanoTime() + (h2BudgetMs * 1_000_000L);
            carrier = org.colgram.core.net.MasqueH2Carrier.open(dialed, handlerBridge, h2DeadlineNs);
            if (carrier != null && carrier.isOpen()) {
                if (!current(attempt) || dialCancelled.get() || raceCancelled.get()) {
                    closeReason = "v2-race-lost";
                    return null;
                }
                boolean live = carrier.verifyPostOpenPingBlocking(V2_POST_OPEN_PING_TIMEOUT_MS);
                Log.i(TAG, "bootstrapV2 probe " + leg.edgeIp + ":" + leg.port + " mode=" + leg.mode
                        + " pingOk=" + live + " rttMs=" + carrier.getLastPingRttMs());
                if (live && carrier.isOpen() && current(attempt) && !dialCancelled.get()
                        && !raceCancelled.get()) {
                    boolean claimed = false;
                    synchronized (winnerLock) {
                        if (!raceClosed[0] && winner.get() == null && carrier.isOpen()
                                && current(attempt) && !dialCancelled.get() && !raceCancelled.get()) {
                            if (dialed.rawSocket != null) raceSockets.remove(dialed.rawSocket);
                            if (dialed.tlsSocket != null) raceSockets.remove(dialed.tlsSocket);
                            socketsRegistered = false;
                            if (winner.compareAndSet(null, carrier)) {
                                claimed = true;
                                handedOffToWinner = true;
                                raceCancelled.set(true);
                            }
                        }
                    }
                    if (claimed) {
                        Log.i(TAG, "WARP V2 OPEN " + leg.edgeIp + ":" + leg.port + " mode=" + leg.mode
                                + " v6=" + identity.hasTunnelIpv6());
                        return carrier;
                    }
                    closeReason = "v2-race-lost";
                    return null;
                }
                if (!dialCancelled.get() && !raceCancelled.get() && current(attempt)) {
                    lastErrRef.set(new java.io.IOException("phase=probe edge=" + leg.edgeIp + ":" + leg.port
                            + " mode=" + leg.mode + " post-open PING failed"));
                }
                closeReason = live ? "v2-race-lost" : "v2-ping-probe-failed";
                return null;
            }
            closeReason = "v2-not-open";
            return null;
        } catch (Throwable ex) {
            boolean cancelledNow = dialCancelled.get() || raceCancelled.get() || !current(attempt);
            if (!cancelledNow) {
                lastErrRef.set(ex);
                if (leg.ipv6 && isTcpPhaseError(ex) && v6TcpUnreachable != null) {
                    v6TcpUnreachable.set(true);
                }
                boolean authOrPin = isAuthOrPinFailure(ex);
                if (authOrPin && isPrimaryConsumerMasqueEdge(leg.edgeIp)) {
                    primaryAuthOrPinFailure.set(true);
                }
                Log.w(TAG, "WARP V2 dial " + leg.edgeIp + ":" + leg.port + " mode=" + leg.mode
                        + " -> " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            } else if (lastErrRef.get() == null) {
                lastErrRef.set(ex);
            }
            return null;
        } finally {
            if (socketsRegistered && dialed != null) {
                if (dialed.rawSocket != null) raceSockets.remove(dialed.rawSocket);
                if (dialed.tlsSocket != null) raceSockets.remove(dialed.tlsSocket);
            }
            if (!handedOffToWinner) {
                if (carrier != null) {
                    carrier.close(closeReason);
                } else if (dialed != null) {
                    if (dialed.tlsSocket != null) {
                        try { dialed.tlsSocket.close(); } catch (Throwable ignored) {}
                    }
                    if (dialed.rawSocket != null) {
                        try { dialed.rawSocket.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        }
    }

    private void scheduleAsyncV2Ipv6Upgrade(final org.colgram.core.net.MasqueIdentityStore.ProtectSocket vpnProtect,
                                            final org.colgram.core.net.MasqueIdentityStore.Identity currentIdentity) {
        if (!v2Ipv6UpgradeInFlight.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                if (!running || userStopped || cleanupScheduled.get()) return;
                long deadlineNs = System.nanoTime() + (V2_ENROL_BUDGET_MS * 1_000_000L);
                org.colgram.core.net.MasqueIdentityStore.Identity upgraded =
                        org.colgram.core.net.MasqueIdentityStore.loadOrUpgradeIpv6(
                                getApplicationContext(), deadlineNs, vpnProtect);
                if (upgraded != null && upgraded.hasTunnelIpv6()) {
                    boolean keyOrIpChanged = currentIdentity == null
                            || !java.util.Arrays.equals(currentIdentity.publicSpkiDer, upgraded.publicSpkiDer)
                            || !java.util.Arrays.equals(currentIdentity.tunnelIpv6, upgraded.tunnelIpv6);
                    if (keyOrIpChanged) {
                        // CG63 RC #3: Never hot-swap a new identity's tunnel IPv6 onto a live v2Carrier
                        // authenticated with the old keypair (Cloudflare MASQUE drops 100% of mismatched
                        // src IPv6 packets). Reconnect so bootstrapV2 dials & binds with the new identity.
                        Log.i(TAG, "WARP V2 async IPv6 identity upgrade OK v6=" + upgraded.tunnelIpv6Str
                                + "; scheduling reconnect for new keypair/IPv6");
                        if (running && !userStopped && !cleanupScheduled.get()) {
                            scheduleReconnect("v2-v6-identity-upgraded", 150L);
                        }
                    } else {
                        v2TelegramNat.setTunnelIpv6(upgraded.tunnelIpv6());
                        Log.i(TAG, "WARP V2 async IPv6 identity upgrade OK (same keypair) v6=" + upgraded.tunnelIpv6Str);
                    }
                }
            } catch (Throwable ex) {
                Log.w(TAG, "WARP V2 async IPv6 upgrade deferred: " + ex.getMessage());
            } finally {
                v2Ipv6UpgradeInFlight.set(false);
            }
        }, "colgram-masque-v6-upgrade");
        t.setDaemon(true);
        t.setUncaughtExceptionHandler((th, e) ->
                Log.w(TAG, "uncaught in colgram-masque-v6-upgrade: " + e.getClass().getSimpleName()));
        t.start();
    }

    private void bootstrapV2(long attempt, int retryAttempt) throws Exception {
        // CG54 P0: When tun == null (cold start or after oldTun.close()), netd/FwmarkServer has NOT
        // authorized VpnService.protect() yet (it returns false until builder.establish() succeeds!).
        // Enrol and dial unprotected while tun == null, then add /32 (or /128) host-exclude route
        // for the chosen MASQUE edge IP on the VpnService.Builder AND call protect(raw) right after
        // builder.establish() so the carrier NEVER loops into tun0 even with zero pre-establish protect.
        // Pass this::protect (preDialProtect) on API < 33 before connect() even when tun == null;
        // on API 33+, excludeRoute(edgePrefix) handles pre-establish routing when tun == null.
        final org.colgram.core.net.MasqueIdentityStore.ProtectSocket preDialProtect =
                (tun != null)
                        ? createVpnSocketProtector()
                        : (android.os.Build.VERSION.SDK_INT < 33 ? createSoftPreEstablishSocketProtector() : null);
        final org.colgram.core.net.MasqueIdentityStore.ProtectSocket vpnProtect = createVpnSocketProtector();
        final java.util.concurrent.atomic.AtomicBoolean dialCancelled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        activeDialCancelled = dialCancelled;

        android.net.ConnectivityManager cmPre =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        android.net.Network physicalPre = findBestPhysicalNetwork(cmPre);
        boolean thirdPartyVpnPre = (tun == null) && hasActiveExternalVpn(cmPre);
        if (thirdPartyVpnPre) {
            stopForExternalVpn("Активен другой Android VPN");
            return;
        }
        if (physicalPre != null) {
            if (lastPhysicalHandle == -1L) {
                lastPhysicalHandle = networkHandleOf(physicalPre);
            }
        }
        if (physicalPre != null && !thirdPartyVpnPre) {
            try {
                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(
                        physicalPre, networkHandleOf(physicalPre));
            } catch (Throwable ignored) {}
        } else {
            try {
                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
            } catch (Throwable ignored) {}
        }
        boolean cellular = isPhysicalNetworkCellular(cmPre, physicalPre);
        boolean nativeDesyncAvail = false;
        try {
            nativeDesyncAvail = ColgramNativeDesync.isAvailable();
        } catch (Throwable ignored) {}

        Log.i(TAG, "bootstrapV2 start gen=" + attempt + " retry=" + retryAttempt
                + " preProtect=" + (preDialProtect != null ? "socket+fd" : "route-exclude+post-establish")
                + " nativeOob=" + nativeDesyncAvail + " cellular=" + cellular
                + " extVpn=" + thirdPartyVpnPre
                + " hint=" + (lastV2WorkingEdgeIp == null ? "none" : (lastV2WorkingEdgeIp + "/" + lastV2WorkingTlsMode))
                + " override=" + (explicitEdgeOverride == null ? "none" : explicitEdgeOverride));

        long enrolDeadlineNs = System.nanoTime() + (V2_ENROL_BUDGET_MS * 1_000_000L);
        org.colgram.core.net.MasqueIdentityStore.Identity identity =
                org.colgram.core.net.MasqueIdentityStore.loadOrEnrol(
                        getApplicationContext(), enrolDeadlineNs, preDialProtect,
                        dialCancelled, activeDialSockets);
        if (identity == null) {
            throw new IllegalStateException("Не удалось получить ключ WARP MASQUE");
        }
        if (!current(attempt) || dialCancelled.get()) return;

        report(retryAttempt > 0 ? ColgramWarpState.RECONNECTING : ColgramWarpState.STARTING,
                retryAttempt > 0 ? "Переподключение WARP…" : null, "dialing");
        String customHost = "";
        int customPort = 443;
        if (explicitEdgeOverride != null && !explicitEdgeOverride.trim().isEmpty()) {
            String raw = explicitEdgeOverride.trim();
            if (raw.startsWith("[")) {
                int close = raw.indexOf(']');
                if (close > 1) {
                    customHost = raw.substring(1, close).trim();
                    if (close + 2 < raw.length() && raw.charAt(close + 1) == ':') {
                        try {
                            int p = Integer.parseInt(raw.substring(close + 2).trim());
                            customPort = (p >= 1 && p <= 65_535) ? p : 443;
                        } catch (NumberFormatException ignored) {}
                    }
                }
            } else {
                int colon = raw.lastIndexOf(':');
                if (colon > 0 && raw.indexOf(':') == colon) {
                    customHost = raw.substring(0, colon).trim();
                    try {
                        int p = Integer.parseInt(raw.substring(colon + 1).trim());
                        customPort = (p >= 1 && p <= 65_535) ? p : 443;
                    } catch (NumberFormatException ignored) {}
                } else {
                    customHost = raw;
                }
            }
        }
        String[] edges = org.colgram.core.net.MasqueTlsDialer.orderedEdges(customHost, retryAttempt);
        // Prefer NO_SNI first: live-verified ~350ms TLS + 87ms PING on native IPv6 2606:4700:103::,
        // before trying NATIVE_OOB_SPLIT / RECORD_SPLIT / PLAIN.
        final org.colgram.core.net.MasqueTlsDialer.TlsMode[] modes = nativeDesyncAvail
                ? new org.colgram.core.net.MasqueTlsDialer.TlsMode[]{
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI,
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.NATIVE_OOB_SPLIT,
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT,
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN
                }
                : new org.colgram.core.net.MasqueTlsDialer.TlsMode[]{
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.NO_SNI,
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.RECORD_SPLIT,
                        org.colgram.core.net.MasqueTlsDialer.TlsMode.PLAIN
                };
        org.colgram.core.net.MasqueH2Carrier opened = null;
        final java.util.concurrent.atomic.AtomicReference<Throwable> lastErrRef =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        final String finalCustomHost = customHost;
        final int finalCustomPort = customPort;
        final org.colgram.core.net.MasqueH2Carrier.PacketHandler handlerBridge =
                new org.colgram.core.net.MasqueH2Carrier.PacketHandler() {
                    private final byte[] natInScratch = new byte[32767];
                    @Override
                    public void onInboundIpPacket(org.colgram.core.net.MasqueH2Carrier carrier,
                                                  byte[] pkt, int offset, int length) {
                        if (!running || v2Carrier != carrier || pkt == null || length < 20) return;
                        java.util.concurrent.ArrayBlockingQueue<TunTxItem> q = v2TunTxQueue;
                        if (q == null) return;
                        int natInLen = v2TelegramNat.translateInboundInto(pkt, offset, length, natInScratch);
                        byte[] writeBuf = (natInLen > 0) ? natInScratch : pkt;
                        int writeOff = (natInLen > 0) ? 0 : offset;
                        int writeLen = (natInLen > 0) ? natInLen : length;
                        offerV2TunTx(q, writeBuf, writeOff, writeLen, false);
                    }

                    @Override
                    public void onCarrierClosed(org.colgram.core.net.MasqueH2Carrier carrier, String reason) {
                        if (v2Carrier == carrier && running && generation == attempt
                                && !userStopped && !cleanupScheduled.get()) {
                            Log.w(TAG, "WARP V2 carrier closed (" + reason + "); reconnecting");
                            running = false;
                            if (reconnectFailures < MAX_RECONNECT_FAILURES) {
                                scheduleReconnect("v2-closed:" + reason, 350L);
                            } else {
                                fail("Соединение WARP прервано (" + reason + ")");
                            }
                        }
                    }
                };

        boolean reEnrolledOnce = false;
        for (int pass = 0; pass < 2 && opened == null; pass++) {
            final long dialDeadlineNs = System.nanoTime() + (V2_BOOTSTRAP_DIAL_BUDGET_MS * 1_000_000L);
            final java.util.concurrent.atomic.AtomicBoolean primaryAuthOrPinFailure =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicBoolean v6TcpUnreachable =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            final org.colgram.core.net.MasqueIdentityStore.Identity curId = identity;

            // Phase 1: parallel mode×edge Happy Eyeballs race across warm hint, native IPv6,
            // and >=2 IPv4 edges with NO_SNI + RECORD_SPLIT + NATIVE_OOB_SPLIT + PLAIN.
            String[] phase1Edges = selectV2Phase1Edges(edges, finalCustomHost);
            if (phase1Edges.length > 0 && current(attempt) && !dialCancelled.get()) {
                opened = raceV2Edges(edges, phase1Edges, finalCustomHost, finalCustomPort,
                        lastV2WorkingEdgeIp, lastV2WorkingTlsMode, curId, modes,
                        preDialProtect, cellular, dialDeadlineNs, attempt, dialCancelled,
                        handlerBridge, lastErrRef, primaryAuthOrPinFailure, v6TcpUnreachable);
            }

            // Phase 2: parallel fallback race across remaining edges + alternate TLS modes.
            if (opened == null && current(attempt) && !dialCancelled.get()) {
                opened = raceV2FallbackLegs(edges, phase1Edges, finalCustomHost, finalCustomPort,
                        modes, curId, preDialProtect, cellular, dialDeadlineNs, attempt, dialCancelled,
                        handlerBridge, lastErrRef, primaryAuthOrPinFailure, v6TcpUnreachable,
                        V2_PHASE2_RACE_BUDGET_MS);
            }
            if (opened != null) {
                activeEdge = opened.getEdgeIp() + ":" + opened.getEdgePort();
                break;
            }
            if (!reEnrolledOnce && primaryAuthOrPinFailure.get()
                    && current(attempt) && !dialCancelled.get()) {
                reEnrolledOnce = true;
                Log.i(TAG, "bootstrapV2 primary edge SPKI/401/403; clearing cached identity and re-enrolling 1x");
                org.colgram.core.net.MasqueIdentityStore.clearCached(getApplicationContext());
                long reEnrolDeadlineNs = System.nanoTime() + (V2_ENROL_BUDGET_MS * 1_000_000L);
                identity = org.colgram.core.net.MasqueIdentityStore.loadOrEnrol(
                        getApplicationContext(), reEnrolDeadlineNs, preDialProtect,
                        dialCancelled, activeDialSockets);
                if (identity == null) {
                    throw new IllegalStateException("Не удалось обновить ключ WARP MASQUE");
                }
            } else {
                break;
            }
        }
        if (activeDialCancelled == dialCancelled) {
            activeDialCancelled = null;
        }
        Throwable lastErr = lastErrRef.get();
        if (opened == null) {
            if (dialCancelled.get() || !current(attempt)) {
                Log.i(TAG, "bootstrapV2 exited early (cancelled) gen=" + attempt);
                return;
            }
            throw new IllegalStateException(lastErr != null && lastErr.getMessage() != null
                    ? ("WARP шлюз недоступен: " + lastErr.getMessage())
                    : "WARP шлюз недоступен");
        }
        if (!current(attempt) || dialCancelled.get()) {
            opened.close("v2-cancelled");
            return;
        }

        int v4Host = identity.tunnelIpv4();
        byte[] v4Bytes = new byte[]{
                (byte) (v4Host >>> 24), (byte) (v4Host >>> 16), (byte) (v4Host >>> 8), (byte) v4Host
        };
        InetAddress ipV4 = InetAddress.getByAddress(v4Bytes);
        byte[] v6Bytes = identity.tunnelIpv6();
        try { ColgramTelegramDcAddresses.reloadIfStale(getApplicationContext()); } catch (Throwable ignored) {}
        v2TelegramNat.clear();
        v2TelegramNat.setTunnelIpv6(v6Bytes);
        lastV2NatLogMs = 0L;
        lastTrace = "warp=on\nedge=" + opened.getEdgeIp() + "\nmode=" + opened.getTlsMode();

        android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        android.net.Network physical = findBestPhysicalNetwork(cm);
        if (physical != null) {
            lastPhysicalHandle = networkHandleOf(physical);
            physicalMonitorHasNetwork = true;
        }
        boolean physMetered = isPhysicalNetworkMetered(cm, physical);
        boolean physHasV6 = hasPhysicalGlobalIpv6(cm, physical);
        int tunMtu = computeV2TunMtu(physMetered, physHasV6);
        Builder builder = new Builder().setSession("Colgram WARP").setMtu(tunMtu)
                .addAddress(ipV4, 32).addDnsServer("1.1.1.1").setBlocking(true);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            String[] lanExcludes = {"10.0.0.0", "192.168.0.0", "169.254.0.0", "127.0.0.0"};
            int[] lanPrefixLens = {8, 16, 16, 8};
            for (int i = 0; i < lanExcludes.length; i++) {
                try {
                    builder.excludeRoute(new android.net.IpPrefix(
                            InetAddress.getByName(lanExcludes[i]), lanPrefixLens[i]));
                } catch (Throwable ignored) {}
            }
        }
        boolean v4EdgeExcluded = false;
        boolean v4DefaultRouteAdded = false;
        boolean v6EdgeExcluded = false;
        boolean edgeIsIpv6 = false;
        boolean edgeOnUncapturedV6 = false;
        String edgeIpStr = opened.getEdgeIp();
        if (edgeIpStr != null && !edgeIpStr.isEmpty()) {
            try {
                java.net.InetAddress edgeAddr = InetAddress.getByName(edgeIpStr);
                if (edgeAddr instanceof java.net.Inet4Address) {
                    builder.addRoute("0.0.0.0", 0);
                    v4DefaultRouteAdded = true;
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        builder.excludeRoute(new android.net.IpPrefix(edgeAddr, 32));
                        v4EdgeExcluded = true;
                    }
                    // CG68: On API < 33 keep 0.0.0.0/0 (edge carrier socket is protected via VpnService.protect);
                    // fragmented subtractIpv4HostCidrs routes can break NET_CAPABILITY_INTERNET on Android <= 12.
                } else if (edgeAddr instanceof java.net.Inet6Address) {
                    edgeIsIpv6 = true;
                    if (v6Bytes != null && v6Bytes.length == 16) {
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            builder.addRoute("::", 0);
                            builder.excludeRoute(new android.net.IpPrefix(edgeAddr, 128));
                            v6EdgeExcluded = true;
                        }
                    } else {
                        edgeOnUncapturedV6 = true;
                    }
                }
            } catch (Throwable ex) {
                Log.w(TAG, "bootstrapV2 edge excludeRoute failed for " + edgeIpStr + ": " + ex.getMessage());
            }
        }
        if (!v4DefaultRouteAdded) {
            builder.addRoute("0.0.0.0", 0);
        }
        if (v6Bytes != null && v6Bytes.length == 16) {
            try {
                boolean ipv4OnlyHomeWifi = !physMetered && !physHasV6 && !edgeIsIpv6;
                boolean legacyV6EdgeNeedsUncaptured = edgeIsIpv6
                        && android.os.Build.VERSION.SDK_INT < 33;
                if (legacyV6EdgeNeedsUncaptured) {
                    // SDK < 33 lacks excludeRoute(IpPrefix): do NOT call addAddress(v6) or addDnsServer(v6)
                    // or install unexcluded ::/0 on an IPv6 carrier edge (prevents IPv6 leak).
                    edgeOnUncapturedV6 = true;
                } else if (!ipv4OnlyHomeWifi) {
                    builder.addAddress(InetAddress.getByAddress(v6Bytes), 128)
                            .addDnsServer("2606:4700:4700::1111");
                    if (!v6EdgeExcluded) {
                        builder.addRoute("::", 0);
                    }
                }
            } catch (Throwable ignored) {}
        }
        try {
            if (isExcludeStockTelegramEnabled()) {
                try {
                    builder.addDisallowedApplication(STOCK_TELEGRAM_PACKAGE);
                    Log.i(TAG, "excluded " + STOCK_TELEGRAM_PACKAGE + " from WARP TUN per user setting");
                } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
            }
        } catch (Throwable ignored) {}
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                builder.setMetered(isPhysicalNetworkMetered(cm, physical));
            } catch (Throwable ignored) {}
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1
                && physical != null) {
            try {
                builder.setUnderlyingNetworks(new android.net.Network[]{physical});
            } catch (Throwable ignored) {}
        }
        if (shouldAbortForExternalVpnOrRevoke(
                true, hasAuthoritativeExternalVpn(),
                android.os.Build.VERSION.SDK_INT >= 30, false)) {
            opened.close("v2-external-vpn");
            stopForExternalVpn("Активен другой Android VPN");
            return;
        }
        if (isBlockedByRevoke(lastStartExplicit)) {
            opened.close("v2-vpn-revoked");
            stopRevoked("Разрешение Android VPN отозвано");
            return;
        }
        ParcelFileDescriptor descriptor = builder.establish();
        if (descriptor == null) {
            opened.close("v2-tun-null");
            if (hasAuthoritativeExternalVpn()) {
                stopForExternalVpn("Активен другой Android VPN");
            } else {
                stopRevoked("Разрешение Android VPN отозвано");
            }
            return;
        }
        // Now that builder.establish() succeeded, netd/FwmarkServer allows protect() for our UID.
        // Note: on native OOB sockets (no Java Socket fd), host-exclude route on API 33+ already
        // bypasses tun0 directly; also protect non-native Java raw socket if present.
        boolean postProtected = opened.tryProtectRawSocket(vpnProtect);
        boolean edgeRouteSafe = edgeIsIpv6
                ? (v6EdgeExcluded || edgeOnUncapturedV6)
                : v4EdgeExcluded;
        if (!postProtected && !edgeRouteSafe) {
            Log.w(TAG, "bootstrapV2 post-establish protect=false and edge route not excluded; closing carrier to prevent tun0 loop");
            try { descriptor.close(); } catch (Throwable ignored) {}
            opened.close("v2-post-protect-failed");
            if (hasAuthoritativeExternalVpn()) {
                stopForExternalVpn("Активен другой Android VPN");
                return;
            }
            if (isBlockedByRevoke(lastStartExplicit)) {
                stopRevoked("Разрешение Android VPN отозвано");
                return;
            }
            throw new IllegalStateException("Не удалось защитить сокет WARP от петли VPN");
        }
        // Verify carrier still answers H2 PING *through* the live tun0 route (catches any loop/drop instantly!).
        boolean postTunPing = opened.verifyPostOpenPingBlocking(V2_POST_TUN_PING_TIMEOUT_MS);
        Log.i(TAG, "bootstrapV2 established TUN mtu=" + tunMtu + " v4=" + ipV4.getHostAddress()
                + " v6=" + (v6Bytes != null && v6Bytes.length == 16 && (physHasV6 || physMetered || edgeIsIpv6))
                + " edge=" + opened.getEdgeIp() + ":" + opened.getEdgePort()
                + " mode=" + opened.getTlsMode() + " edgeExcl=" + (v4EdgeExcluded || v6EdgeExcluded)
                + " postProt=" + postProtected + " postTunPing=" + postTunPing
                + " physHandle=" + lastPhysicalHandle + " physMetered=" + physMetered
                + " physV6=" + physHasV6);
        if (!postTunPing) {
            markV2EdgeModeStalled(opened.getEdgeIp(), opened.getTlsMode());
            lastV2WorkingEdgeIp = null;
            lastV2WorkingTlsMode = null;
            try { descriptor.close(); } catch (Throwable ignored) {}
            opened.close("v2-post-tun-ping-failed");
            if (hasAuthoritativeExternalVpn()) {
                stopForExternalVpn("Активен другой Android VPN");
                return;
            }
            if (isBlockedByRevoke(lastStartExplicit)) {
                stopRevoked("Разрешение Android VPN отозвано");
                return;
            }
            throw new java.io.IOException("phase=probe post-TUN PING failed (possible routing loop)");
        }
        v2ActiveEdgeIp = opened.getEdgeIp();
        v2ActiveTlsMode = opened.getTlsMode();
        if (physical != null) {
            try {
                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(
                        physical, networkHandleOf(physical));
            } catch (Throwable ignored) {}
        }
        final org.colgram.core.net.MasqueH2Carrier openedFinal = opened;
        FileOutputStream tunOut = new FileOutputStream(descriptor.getFileDescriptor());
        final java.util.concurrent.ArrayBlockingQueue<TunTxItem> tunTxQueue =
                new java.util.concurrent.ArrayBlockingQueue<>(V2_TUN_TX_QUEUE_CAP);
        final Thread tunTxThread = new Thread(() -> {
            try {
                while (running && current(attempt)) {
                    TunTxItem item;
                    try {
                        item = tunTxQueue.take();
                    } catch (InterruptedException ie) {
                        break;
                    }
                    if (item == V2_TUN_TX_POISON || item.data == null) break;
                    if (!running || !current(attempt) || v2Carrier != openedFinal) break;
                    FileOutputStream out = v2TunOut;
                    if (out == null) break;
                    try {
                        out.write(item.data);
                        if (item.synthetic) {
                            syntheticRejects++;
                        } else {
                            repliesWritten++;
                        }
                    } catch (java.io.IOException ioe) {
                        handleV2TunWriteError(openedFinal, attempt, ioe);
                        break;
                    } catch (Throwable ignored) {}
                }
            } finally {
                tunTxQueue.clear();
            }
        }, "colgram-warp-tun-tx");
        tunTxThread.setDaemon(true);
        final boolean allowClearRevoked = lastStartExplicit
                && !userStopped && !hasAuthoritativeExternalVpn();
        synchronized (this) {
            if (userStopped || !current(attempt) || dialCancelled.get()) {
                try { descriptor.close(); } catch (Throwable ignored) {}
                opened.close("v2-cancelled");
                return;
            }
            tun = descriptor;
            v2Carrier = opened;
            v2TunOut = tunOut;
            v2TunTxQueue = tunTxQueue;
            v2TunTxThread = tunTxThread;
            running = true;
            sessionEverReachedUp = true;
            midBootstrapTopologyRestarts = 0;
            lastMidBootstrapTopologyRestartMs = 0L;
            consecutiveHeartbeatMisses = 0;
            consecutiveBlackoutChecks = 0;
            lastHeartbeatZeroTrafficDelta = false;
            lastHeartbeatTx = packetsHandled;
            lastHeartbeatRx = repliesWritten;
            v2EstablishedBaselineReplies = repliesWritten;
            v2EstablishedBaselineRxBytes = opened.getRxBytes();
            lastV2PayloadRxBytes = Math.max(0L, opened.getPayloadRxBytes());
            v2PayloadStallStrikes = 0;
            v2RealRxObserved = false;
            lastNativeSent = opened.getTxBytes();
            lastNativeRecv = opened.getRxBytes();
            warpVerdict = "warp=on";
            if (!userStopped && current(attempt)) {
                persistAlwaysOnState(true, activeBind, explicitEdgeOverride, activeSocks);
                if (allowClearRevoked) {
                    ColgramWarpMasqueTunnel.setRevokedMarker(this, false);
                }
            }
        }
        if (userStopped || !current(attempt)) return;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1) {
            try {
                setUnderlyingNetworks(physical != null ? new android.net.Network[]{physical} : null);
            } catch (Throwable ignored) {}
        }
        report(ColgramWarpState.UP, null);
        tunTxThread.start();
        if (!identity.hasTunnelIpv6()) {
            scheduleAsyncV2Ipv6Upgrade(vpnProtect, identity);
        }
        handler.post(() -> {
            if (generation == attempt && running) {
                foregroundSafe("WARP: защищённый канал подключён");
                handler.removeCallbacks(heartbeat);
                handler.postDelayed(heartbeat, V2_INITIAL_HANDSHAKE_HEARTBEAT_MS);
            }
        });
        // Single fd owner: ParcelFileDescriptor descriptor owns closing the TUN fd; never close
        // raw FileInputStream/FileOutputStream wrappers built from descriptor.getFileDescriptor().
        try {
            FileInputStream in = new FileInputStream(descriptor.getFileDescriptor());
            byte[] buffer = new byte[32767];
            byte[] quicRejectBuf = new byte[2048];
            byte[] natOutBuf = new byte[32767];
            int idleReads = 0;
            while (running && current(attempt) && opened.isOpen()) {
                int read = in.read(buffer);
                if (read < 0) break;
                if (read == 0) {
                    idleReads = Math.min(10, idleReads + 1);
                    Thread.sleep(Math.min(1_000L, 25L + (idleReads * idleReads * 10L)));
                    continue;
                }
                idleReads = 0;
                if (!shouldForwardV2TunPacket(buffer, read)) {
                    continue;
                }
                int quicRejectLen = ColgramQuicRejector.buildSyntheticTunRejectPacketInto(buffer, read, quicRejectBuf);
                if (quicRejectLen > 0) {
                    java.util.concurrent.ArrayBlockingQueue<TunTxItem> q = v2TunTxQueue;
                    if (q != null) {
                        offerV2TunTx(q, quicRejectBuf, 0, quicRejectLen, true);
                        continue;
                    }
                }
                int natOutLen = v2TelegramNat.translateOutboundInto(buffer, 0, read, natOutBuf);
                if (natOutLen > 0) {
                    if (org.colgram.core.net.MasqueTelegramNat64.isTcpSyn(natOutBuf, 0, natOutLen)) {
                        long nowMs = android.os.SystemClock.elapsedRealtime();
                        long prevMs = lastV2NatLogMs;
                        if (prevMs == 0L || nowMs < prevMs || (nowMs - prevMs) >= 30_000L) {
                            lastV2NatLogMs = nowMs;
                            byte[] natDesc = java.util.Arrays.copyOf(natOutBuf, natOutLen);
                            Log.i(TAG, "WARP V2 NAT64 Telegram DC: "
                                    + org.colgram.core.net.MasqueTelegramNat64.describeTranslation(
                                            buffer, 0, read, natDesc));
                        }
                    }
                    int prio = classifyTunPacketPriority(natOutBuf, natOutLen);
                    if (opened.tryEnqueueIpPacket(natOutBuf, 0, natOutLen, prio)) {
                        packetsHandled++;
                        if (isIpv4OrIpv6TcpPacket(natOutBuf, natOutLen)) v2TcpPacketsHandled++;
                    }
                } else {
                    int prio = classifyTunPacketPriority(buffer, read);
                    if (opened.tryEnqueueIpPacket(buffer, 0, read, prio)) {
                        packetsHandled++;
                        if (isIpv4OrIpv6TcpPacket(buffer, read)) v2TcpPacketsHandled++;
                    }
                }
            }
        } finally {
            stopV2TunTxWriter();
            synchronized (v2TunWriteLock) {
                if (v2TunOut == tunOut) {
                    v2TunOut = null;
                    v2TelegramNat.clear();
                }
            }
            Log.i(TAG, "bootstrapV2 TUN loop exit gen=" + attempt + " running=" + running
                    + " carrierOpen=" + opened.isOpen() + " tx=" + packetsHandled
                    + " rx=" + repliesWritten + " synthRej=" + syntheticRejects);
        }
        if (current(attempt) && !userStopped && !cleanupScheduled.get()) {
            running = false;
            throw new java.io.EOFException("VPN-интерфейс WARP закрыт");
        }
    }

    private static String nativeFailure() {
        String detail = ColgramMasqueNative.lastError();
        return detail == null ? "Транспорт WARP не запущен" : describeStartupFailure(detail);
    }

    static String describeStartupFailure(String detail) {
        String[] parts = detail.split(":", 3);
        if (parts.length != 3) return "Транспорт WARP не запущен";
        String stage;
        switch (parts[0]) {
            case "dns": stage = "DNS для API Cloudflare"; break;
            case "api-connect": stage = "TCP к API Cloudflare"; break;
            case "api-tls": stage = "TLS с API Cloudflare"; break;
            case "api-http": stage = "ответ HTTPS API Cloudflare"; break;
            case "register": stage = "регистрация в Cloudflare"; break;
            case "enrol": stage = "регистрация ключа WARP"; break;
            case "edge": stage = "подключение к шлюзу Cloudflare"; break;
            case "connect": stage = "открытие туннеля WARP"; break;
            case "trace-dns": stage = "DNS для проверки WARP"; break;
            case "trace": stage = "проверка трафика WARP"; break;
            default: return "Транспорт WARP не запущен";
        }
        String reason;
        switch (parts[1]) {
            case "timeout": reason = "нет ответа, время ожидания истекло"; break;
            case "tls": reason = "сертификат не прошёл проверку"; break;
            case "http":
                reason = parts[2].matches("[1-5][0-9][0-9]") ? "HTTP " + parts[2] : "ошибка HTTP";
                break;
            case "invalid": reason = "некорректный ответ"; break;
            case "closed": reason = "соединение прервано"; break;
            case "cancelled": reason = "отменено"; break;
            default: reason = "ошибка сети";
        }
        return stage + " — " + reason;
    }

    /**
     * CG40: Neither Colgram's own package nor stock Telegram is disallowed from WARP TUN.
     * Native libcolgrammasque.so protects every carrier/enrolment/UDP fd via VpnService.protect(fd),
     * so Colgram's tgnet routes directly through the WARP TUN without routing loops.
     */
    static boolean shouldDisallowPackage(String ownPackage, String candidatePackage) {
        return shouldDisallowPackage(ownPackage, candidatePackage, false);
    }

    static boolean shouldDisallowPackage(String ownPackage, String candidatePackage,
                                         boolean excludeStockTelegram) {
        return excludeStockTelegram && STOCK_TELEGRAM_PACKAGE.equals(candidatePackage);
    }

    static byte[] copyPacketToPooledBuffer(byte[] src, int read, byte[][] exactPool,
                                             byte[][] oversizeSlot) {
        byte[] packet;
        if (read < exactPool.length) {
            packet = exactPool[read];
            if (packet == null) {
                packet = new byte[read];
                exactPool[read] = packet;
            }
        } else {
            packet = oversizeSlot[0];
            if (packet == null || packet.length != read) {
                packet = new byte[read];
                oversizeSlot[0] = packet;
            }
        }
        System.arraycopy(src, 0, packet, 0, read);
        return packet;
    }

    private void pump(long attempt, ParcelFileDescriptor descriptor) throws Exception {
        // Single fd owner: descriptor closes the TUN fd in teardown/reconnect.
        FileInputStream in = new FileInputStream(descriptor.getFileDescriptor());
        FileOutputStream fastRejectOut = new FileOutputStream(descriptor.getFileDescriptor());
        byte[] buffer = new byte[32767];
        byte[][] exactPool = new byte[1504][];
        byte[][] oversizeSlot = new byte[1][];
        int idleReads = 0;
        while (running && current(attempt)) {
            int read = in.read(buffer);
            if (read < 0) break;
            if (read == 0) {
                idleReads = Math.min(10, idleReads + 1);
                Thread.sleep(Math.min(1_000L, 25L + (idleReads * idleReads * 10L)));
                continue;
            }
            idleReads = 0;
            // NetPulse-parity <0.2ms synthetic QUIC UDP/443 rejection inside TUN when blocked
            // apps probe QUIC (skipped if legacy native session speaks HTTP/3 / QUIC).
            String nativeProg = ColgramMasqueNative.sessionProgress();
            String nativeProgLow = nativeProg == null ? "" : nativeProg.toLowerCase(java.util.Locale.US);
            boolean nativeUsesQuic = nativeProgLow.contains("h3")
                    || nativeProgLow.contains("http3")
                    || nativeProgLow.contains("quic");
            if (!nativeUsesQuic) {
                byte[] quicReject = ColgramQuicRejector.buildSyntheticTunRejectPacket(buffer, read);
                if (quicReject != null) {
                    try {
                        fastRejectOut.write(quicReject);
                        syntheticRejects++;
                        continue;
                    } catch (Throwable ignored) {}
                }
            }
            byte[] packet = copyPacketToPooledBuffer(buffer, read, exactPool, oversizeSlot);
            ColgramMasqueNative.exchangeIpPacket(packet, null, null);
            packetsHandled++;
        }
    }

    static long computeReceiveEmptyBackoffMs(int consecutiveEmpty) {
        if (consecutiveEmpty <= 1) return 0L;
        if (consecutiveEmpty == 2) return 2L;
        if (consecutiveEmpty <= 4) return 8L;
        if (consecutiveEmpty <= 8) return 20L;
        if (consecutiveEmpty <= 12) return 50L;
        if (consecutiveEmpty <= 16) return 250L;
        return 1_000L;
    }

    static boolean shouldTriggerReceiveReconnect(int consecutiveRapidNulls) {
        return consecutiveRapidNulls >= RECEIVE_EMPTY_RECONNECT_THRESHOLD;
    }

    static boolean shouldTriggerReceiveReconnect(int consecutiveRapidNulls, boolean nativeSessionHealthy) {
        return !nativeSessionHealthy && consecutiveRapidNulls >= RECEIVE_EMPTY_RECONNECT_THRESHOLD;
    }

    private void receive(long attempt, ParcelFileDescriptor descriptor) {
        try {
            // Single fd owner: descriptor closes the TUN fd in teardown/reconnect.
            FileOutputStream out = new FileOutputStream(descriptor.getFileDescriptor());
            int emptyReads = 0;
            while (running && current(attempt)) {
                long beforeNs = System.nanoTime();
                byte[] packet = ColgramMasqueNative.receiveIpPacket();
                if (packet == null || packet.length == 0) {
                    // Guard against tight CPU spin if native wait returns immediately while idle/errored.
                    long elapsedMs = (System.nanoTime() - beforeNs) / 1_000_000L;
                    if (elapsedMs < 2L) {
                        emptyReads++;
                        if (shouldTriggerReceiveReconnect(emptyReads)) {
                            if (isNativeSessionHealthy()) {
                                emptyReads = RECEIVE_EMPTY_RECONNECT_THRESHOLD - 1;
                                try { Thread.sleep(1_000L); } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    break;
                                }
                                continue;
                            }
                            Log.w(TAG, "WARP receiveIpPacket returned rapid null " + emptyReads + "x; reconnecting");
                            running = false;
                            if (!userStopped && !cleanupScheduled.get() && reconnectFailures < MAX_RECONNECT_FAILURES) {
                                scheduleReconnect("receive-rapid-nulls", 500L);
                            } else {
                                fail("Приём WARP: поток пустых пакетов");
                            }
                            return;
                        }
                        long sleepMs = computeReceiveEmptyBackoffMs(emptyReads);
                        if (sleepMs > 0L) {
                            try { Thread.sleep(sleepMs); } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    } else {
                        emptyReads = 0;
                    }
                    continue;
                }
                emptyReads = 0;
                out.write(packet);
                repliesWritten++;
            }
        } catch (Throwable error) {
            if (running && current(attempt)) {
                running = false;
                if (!userStopped && !cleanupScheduled.get() && reconnectFailures < MAX_RECONNECT_FAILURES) {
                    scheduleReconnect("receive:" + error.getClass().getSimpleName(), 250L);
                } else {
                    fail("Приём WARP: " + error.getMessage());
                }
            }
        }
    }

    private synchronized void reportDialingFromPoll(long attempt) {
        if (generation != attempt || running || !"enrolling".equals(startupStage)) return;
        report(ColgramWarpState.STARTING, null, "dialing");
    }

    private void report(int code, String error) {
        report(code, error, null);
    }

    private synchronized void report(int code, String error, String stage) {
        startupStage = (code == ColgramWarpState.STARTING || code == ColgramWarpState.RECONNECTING)
                ? stage : null;
        if (code == ColgramWarpState.FAILED || code == ColgramWarpState.STOPPED) {
            terminalReported = true;
        }
        ResultReceiver callback = statusReceiver;
        if (callback == null) return;
        Bundle data = new Bundle();
        data.putInt("pid", android.os.Process.myPid());
        data.putLong("tx", packetsHandled);
        data.putLong("rx", repliesWritten);
        data.putString("trace", lastTrace);
        data.putString("error", error);
        if (code == ColgramWarpState.UP) {
            ColgramWarpMasqueTunnel.clearReconnectingMarker(this);
        }
        if (stage != null) data.putString("stage", stage);
        callback.send(code, data);
    }

    private void stopRevoked(String reason) {
        Log.i(TAG, "VPN consent revoked (" + reason + "); stopping without reconnect");
        synchronized (this) {
            userStopped = true;
            ++generation;
            ColgramWarpMasqueTunnel.setRevokedMarkerForGeneration(this, serviceSessionGen);
            persistAlwaysOnState(false, null, null, null);
        }
        report(ColgramWarpState.STOPPED, reason);
        final int stopId = lastStartId;
        stopTunnel();
        postGuardedStopSelf(generation, stopId);
    }

    private void stopForExternalVpn(String reason) {
        Log.i(TAG, "yielding VPN slot (" + reason + "); stopping without reconnect");
        synchronized (this) {
            userStopped = true;
            ++generation;
            persistAlwaysOnState(false, null, null, null);
        }
        report(ColgramWarpState.STOPPED, reason);
        final int stopId = lastStartId;
        stopTunnel();
        postGuardedStopSelf(generation, stopId);
    }

    private void fail(String error) {
        if (hasAuthoritativeExternalVpn() || ColgramWarpTunnel.isExternalVpnReasonOnly(error)) {
            stopForExternalVpn(error == null ? "Активен другой Android VPN" : error);
            return;
        }
        if (ColgramWarpTunnel.isRevokeReasonOnly(error) || isBlockedByRevoke(lastStartExplicit)) {
            stopRevoked(error == null ? "Разрешение Android VPN отозвано" : error);
            return;
        }
        Log.e(TAG, error);
        persistAlwaysOnState(false, null, null, null);
        report(ColgramWarpState.FAILED, error);
        final int stopId = lastStartId;
        stopTunnel();
        postGuardedStopSelf(generation, stopId);
    }

    private synchronized void registerPhysicalNetworkMonitor() {
        if (physicalCallback != null) return;
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            android.net.ConnectivityManager.NetworkCallback cb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) {
                    try {
                        onPhysicalTopologyEvent(cm);
                    } catch (Throwable t) {
                        Log.w(TAG, "physical onAvailable guarded: " + t.getClass().getSimpleName());
                    }
                }

                @Override public void onLost(android.net.Network network) {
                    try {
                        onPhysicalTopologyEvent(cm);
                    } catch (Throwable t) {
                        Log.w(TAG, "physical onLost guarded: " + t.getClass().getSimpleName());
                    }
                }

                @Override public void onLinkPropertiesChanged(android.net.Network network, android.net.LinkProperties lp) {
                    try {
                        onPhysicalTopologyEvent(cm);
                    } catch (Throwable t) {
                        Log.w(TAG, "physical onLinkPropertiesChanged guarded: " + t.getClass().getSimpleName());
                    }
                }

                @Override public void onCapabilitiesChanged(android.net.Network network, android.net.NetworkCapabilities caps) {
                    try {
                        onPhysicalTopologyEvent(cm);
                    } catch (Throwable t) {
                        Log.w(TAG, "physical onCapabilitiesChanged guarded: " + t.getClass().getSimpleName());
                    }
                }
            };
            cm.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(), cb);
            physicalCallback = cb;
        } catch (Throwable ignored) {}
    }

    private synchronized void unregisterPhysicalNetworkMonitor() {
        android.net.ConnectivityManager.NetworkCallback cb = physicalCallback;
        physicalCallback = null;
        if (pendingNetworkReconnect != null) {
            handler.removeCallbacks(pendingNetworkReconnect);
            pendingNetworkReconnect = null;
        }
        if (pendingNetworkProbe != null) {
            handler.removeCallbacks(pendingNetworkProbe);
            pendingNetworkProbe = null;
        }
        if (cb == null) return;
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Throwable ignored) {}
    }

    private void onPhysicalTopologyEvent(final android.net.ConnectivityManager cm) {
        if (userStopped || cleanupScheduled.get()) return;
        synchronized (this) {
            if (pendingTopologyEvent != null) {
                handler.removeCallbacks(pendingTopologyEvent);
            }
            Runnable task = () -> {
                synchronized (ColgramMasqueVpnService.this) {
                    pendingTopologyEvent = null;
                }
                handlePhysicalTopologyEventNow(cm);
            };
            pendingTopologyEvent = task;
            handler.postDelayed(task, TOPOLOGY_EVENT_DEBOUNCE_MS);
        }
    }

    private void handlePhysicalTopologyEventNow(android.net.ConnectivityManager cm) {
        try {
            if (userStopped || cleanupScheduled.get()) return;
            android.net.Network best = findBestPhysicalNetwork(cm);
            if (best == null) {
                physicalMonitorHasNetwork = false;
                try {
                    org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
                } catch (Throwable ignored) {}
                if (running) {
                    lastPhysicalHandle = -1L;
                    report(ColgramWarpState.RECONNECTING, "Нет подключения к сети · ожидание…", "offline");
                    foregroundSafe("WARP: ожидание сети…");
                    handler.removeCallbacks(heartbeat);
                    handler.postDelayed(heartbeat, OFFLINE_HEARTBEAT_INTERVAL_MS);
                }
                return;
            }
            physicalMonitorHasNetwork = true;
            long nextHandle = networkHandleOf(best);
            long prevHandle = lastPhysicalHandle;
            if (nextHandle == prevHandle) return;
            lastPhysicalHandle = nextHandle;
            try {
                org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(best, nextHandle);
            } catch (Throwable ignored) {}
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1) {
                try {
                    setUnderlyingNetworks(new android.net.Network[]{best});
                } catch (Throwable ignored) {}
            }
            Thread activeWorker = worker;
            if ("offline".equals(startupStage)) {
                scheduleReconnect("network-changed", NETWORK_RECONNECT_DEBOUNCE_MS);
            } else if (prevHandle != -1L && running) {
                scheduleDebouncedNetworkProbe(cm, prevHandle);
            } else if (prevHandle != -1L && !running && activeWorker != null && activeWorker.isAlive()
                    && !terminalReported) {
                long nowMs = android.os.SystemClock.elapsedRealtime();
                boolean canRestart = false;
                synchronized (this) {
                    long sincePrev = nowMs - lastMidBootstrapTopologyRestartMs;
                    if (midBootstrapTopologyRestarts < MAX_MID_BOOTSTRAP_TOPOLOGY_RESTARTS
                            && (lastMidBootstrapTopologyRestartMs == 0L || sincePrev >= MID_BOOTSTRAP_TOPOLOGY_DEBOUNCE_MS)) {
                        midBootstrapTopologyRestarts++;
                        lastMidBootstrapTopologyRestartMs = nowMs;
                        canRestart = true;
                    }
                }
                if (canRestart) {
                    scheduleReconnect("bootstrap-network-changed", MID_BOOTSTRAP_TOPOLOGY_DEBOUNCE_MS);
                } else {
                    Log.i(TAG, "skipping mid-bootstrap topology restart (restarts=" + midBootstrapTopologyRestarts + ")");
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "onPhysicalTopologyEvent guarded: " + t.getClass().getSimpleName());
        }
    }

    private synchronized void scheduleDebouncedNetworkProbe(
            final android.net.ConnectivityManager cm, final long prevHandle) {
        if (userStopped || cleanupScheduled.get() || !running) return;
        if (pendingNetworkProbe != null) {
            handler.removeCallbacks(pendingNetworkProbe);
        }
        final long baseTunTx = packetsHandled;
        final long baseTunRx = repliesWritten;
        long[] initNative = currentSessionCapsuleCounters();
        final long baseNativeSent = initNative[0];
        final long baseNativeRecv = initNative[1];
        Runnable probe = () -> {
            synchronized (ColgramMasqueVpnService.this) {
                pendingNetworkProbe = null;
                if (userStopped || cleanupScheduled.get() || !running) return;
            }
            android.net.Network curBest = findBestPhysicalNetwork(cm);
            if (curBest == null) return;
            if (networkHandleOf(curBest) == prevHandle) {
                return;
            }
            if (!isTunAlive() || !isNativeSessionHealthy()) {
                scheduleReconnect("network-changed", 0L);
                return;
            }
            long tunTxDelta = Math.max(0L, packetsHandled - baseTunTx);
            long tunRxDelta = Math.max(0L, repliesWritten - baseTunRx);
            long nativeTxDelta = 0L;
            long nativeRxDelta = 0L;
            long[] nowNative = currentSessionCapsuleCounters();
            if (baseNativeSent >= 0L && nowNative[0] >= baseNativeSent) {
                nativeTxDelta = nowNative[0] - baseNativeSent;
            }
            if (baseNativeRecv >= 0L && nowNative[1] >= baseNativeRecv) {
                nativeRxDelta = nowNative[1] - baseNativeRecv;
            }
            long rxDelta = Math.max(tunRxDelta, nativeRxDelta);
            long txDelta = Math.max(tunTxDelta, nativeTxDelta);
            if (rxDelta > 0L) {
                return;
            }
            if (txDelta > 0L) {
                scheduleReconnect("network-changed", 0L);
                return;
            }
            handler.removeCallbacks(heartbeat);
            handler.postDelayed(heartbeat, 1_000L);
        };
        pendingNetworkProbe = probe;
        handler.postDelayed(probe, NETWORK_PROBE_DEBOUNCE_MS);
    }

    private static long networkHandleOf(android.net.Network network) {
        if (network == null) return -1L;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            try {
                return network.getNetworkHandle();
            } catch (Throwable ignored) {}
        }
        return network.hashCode();
    }

    private boolean hasLiveNonRevokedTun() {
        return !userStopped && !cleanupScheduled.get() && isTunAlive()
                && !ColgramWarpMasqueTunnel.hasRevokedMarker(this);
    }

    private static boolean hasAnyOwnLiveNonRevokedTun() {
        ColgramMasqueVpnService inst = activeServiceInstance;
        return inst != null && inst.hasLiveNonRevokedTun();
    }

    private static boolean isOwnUidVpnCaps(android.net.NetworkCapabilities caps) {
        if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) {
            return false;
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try {
                int ownerUid = caps.getOwnerUid();
                if (ownerUid > 0) {
                    return ownerUid == android.os.Process.myUid();
                }
            } catch (Throwable ignored) {}
        }
        // Fail-closed when ownerUid <= 0 (API < 30 or Android redacted Process.INVALID_UID = -1):
        // treat as own ONLY when this service holds a live, non-revoked TUN descriptor.
        return hasAnyOwnLiveNonRevokedTun();
    }

    private static boolean hasActiveExternalVpn(android.net.ConnectivityManager cm) {
        if (cm == null) return false;
        try {
            android.net.Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                        && !isOwnUidVpnCaps(caps)) {
                    return true;
                }
            }
            android.net.Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (android.net.Network net : all) {
                    if (net == null) continue;
                    android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                            && !isOwnUidVpnCaps(caps)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static android.net.Network findBestPhysicalNetwork(android.net.ConnectivityManager cm) {
        if (cm == null) return null;
        try {
            android.net.Network active = cm.getActiveNetwork();
            if (active != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null
                        && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                    return active;
                }
            }
            android.net.Network[] all = cm.getAllNetworks();
            if (all == null) return null;
            android.net.Network best = null;
            int bestScore = Integer.MIN_VALUE;
            for (android.net.Network net : all) {
                if (net == null) continue;
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps == null
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    continue;
                }
                android.net.LinkProperties lp = cm.getLinkProperties(net);
                boolean validated = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                boolean nonCaptive = !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
                boolean hasUsableLink = lp != null
                        && lp.getLinkAddresses() != null && !lp.getLinkAddresses().isEmpty()
                        && lp.getRoutes() != null && !lp.getRoutes().isEmpty();
                int score = 0;
                if (validated && nonCaptive) {
                    score += 10_000;
                } else if (nonCaptive) {
                    score += 1_000;
                }
                if (hasUsableLink) {
                    score += 500;
                }
                if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) {
                    score += 300;
                } else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    score += 250;
                } else if (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    score += 150;
                } else {
                    score += 50;
                }
                if (net.equals(active)) {
                    score += 25;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = net;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isPhysicalNetworkMetered(android.net.ConnectivityManager cm,
                                                    android.net.Network physical) {
        if (cm == null) return false;
        try {
            android.net.Network target = physical != null ? physical : findBestPhysicalNetwork(cm);
            if (target != null) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(target);
                if (caps != null) {
                    return !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private synchronized void stopTunnel() {
        if (!cleanupScheduled.compareAndSet(false, true)) return;
        userStopped = true;
        ++generation; running = false;
        sessionEverReachedUp = false;
        midBootstrapTopologyRestarts = 0;
        lastMidBootstrapTopologyRestartMs = 0L;
        lastPhysicalHandle = -1L;
        physicalMonitorHasNetwork = false;
        try {
            org.colgram.core.net.MasqueTlsDialer.setActivePhysicalNetwork(null, 0L);
        } catch (Throwable ignored) {}
        Log.i(TAG, "stopTunnel gen=" + generation + " tx=" + packetsHandled
                + " rx=" + repliesWritten + " synthRej=" + syntheticRejects);
        handler.removeCallbacks(heartbeat);
        if (pendingTopologyEvent != null) {
            handler.removeCallbacks(pendingTopologyEvent);
            pendingTopologyEvent = null;
        }
        ColgramWarpMasqueTunnel.clearReconnectingMarker(this);
        unregisterPhysicalNetworkMonitor();
        abortActiveDialSockets();
        ParcelFileDescriptor descriptor = tun; tun = null;
        if (descriptor != null) try { descriptor.close(); } catch (Exception ignored) { }
        if (worker != null) worker.interrupt();
        if (receiver != null) receiver.interrupt();
        worker = null; receiver = null;
        if (!terminalReported) {
            report(ColgramWarpState.STOPPED, null);
        }
        org.colgram.core.net.MasqueH2Carrier carrierToClose = v2Carrier;
        v2Carrier = null;
        stopV2TunTxWriter();
        synchronized (v2TunWriteLock) {
            v2TunOut = null;
            v2TelegramNat.clear();
        }
        closeResourcesAsync(carrierToClose, null, null, "service-stop");
        // Only this isolated process owns the native library. Teardown never loads
        // a Go runtime into Telegram's UI and never blocks Android's lifecycle thread.
        if (ColgramMasqueNative.isLoadedInThisProcess()) {
            try {
                ColgramMasqueNative.setVpnService(null);
            } catch (Throwable ignored) {}
            Thread cleanup = new Thread(() -> ColgramMasqueNative.closeSessionOwned(nativeOwner), "colgram-masque-close");
            cleanup.setDaemon(true); cleanup.start();
        }
        stopForegroundSafe();
    }

    private void ensureNotificationChannel() {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                android.app.NotificationManager manager = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
                    manager.createNotificationChannel(new android.app.NotificationChannel(CHANNEL, "Colgram WARP", android.app.NotificationManager.IMPORTANCE_LOW));
                }
            } catch (Throwable ignored) {}
        }
    }

    private void stopForegroundSafe() {
        foregroundPromoted = false;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
    }

    private void foregroundSafe(String text) {
        try {
            foreground(text);
        } catch (Throwable t) {
            Log.w(TAG, "foreground update skipped: " + t.getClass().getSimpleName());
        }
    }

    private void foreground(String text) {
        ensureNotificationChannel();
        android.app.Notification.Builder builder = android.os.Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(this, CHANNEL) : new android.app.Notification.Builder(this);
        android.app.Notification notification = builder.setContentTitle("Colgram").setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true).setShowWhen(false).build();
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startForeground(FOREGROUND_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(FOREGROUND_ID, notification);
        }
        foregroundPromoted = true;
        everPromotedInCycle = true;
    }

    public void onTimeout(int startId) {
        handleFgsTimeout(startId, 0);
    }

    /** Android 15 (API 35+) timed FGS callback (no @Override so API 34 host_verify compiles cleanly). */
    public void onTimeout(int startId, int fgsType) {
        handleFgsTimeout(startId, fgsType);
    }

    private void handleFgsTimeout(int startId, int fgsType) {
        Log.w(TAG, "WARP foreground service timeout (startId=" + startId + ", fgsType=" + fgsType + "); stopping cleanly");
        report(ColgramWarpState.FAILED, "Таймаут фонового сервиса WARP (Android); включён авто-обход");
        stopTunnel();
        try { stopSelf(startId); } catch (Throwable ignored) {}
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // Never leave a zombie notification if the tunnel is already stopped or failed;
        // if actively running, keep the user's VPN session alive across recents swipe.
        if (!running || userStopped || cleanupScheduled.get()) {
            stopForegroundSafe();
            try { stopSelf(); } catch (Throwable ignored) {}
        }
    }

    @Override public void onDestroy() {
        Log.i(TAG, "onDestroy gen=" + generation + " running=" + running);
        userStopped = true;
        if (activeServiceInstance == this) {
            activeServiceInstance = null;
        }
        stopTunnel();
        try {
            v2WatchdogExecutor.shutdownNow();
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override public void onRevoke() {
        Log.i(TAG, "onRevoke gen=" + generation + " running=" + running);
        synchronized (this) {
            userStopped = true;
            ++generation;
            ColgramWarpMasqueTunnel.setRevokedMarkerForGeneration(this, serviceSessionGen);
            persistAlwaysOnState(false, null, null, null);
        }
        report(ColgramWarpState.STOPPED, "Разрешение Android VPN отозвано");
        stopTunnel();
        try { stopSelf(); } catch (Throwable ignored) {}
        super.onRevoke();
    }
}
