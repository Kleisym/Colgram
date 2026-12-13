package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ColgramNetworkWinnerCache — Per-network-fingerprint sticky winner cache for Colgram's
 * universal polymorphic bypass engine.
 *
 * Keyed by a privacy-safe network fingerprint (e.g. "wifi:<iface>:<hash>" or "cell:<iface>:<hash>"),
 * remembering the proven fastest transport (WSS vs Raw Desync), winning WSS fragmentation mode,
 * winning edge IP, winning polymorphic SNI index, and winning native ByeDPI desync strategy.
 *
 * Eliminates repeated cold-start probe storms and reconnect flapping whenever the user stays on
 * or returns to a known Wi-Fi / LTE / VPN network, while supporting instant (<250ms) demotion
 * on RST/blackhole.
 */
public final class ColgramNetworkWinnerCache {

    public static final int TRANSPORT_UNKNOWN = 0;
    public static final int TRANSPORT_WSS = 1;
    public static final int TRANSPORT_RAW_DESYNC = 2;
    public static final int TRANSPORT_RELAY = 3;

    private static final int MAX_ENTRIES = 32;
    private static final long WINNER_TTL_MS = 14L * 24L * 3600_000L; // 14 days
    private static final String PREFS_NAME = "colgram_net_winner_cache";
    private static final String KEY_SERIALIZED = "winners_v1";

    public static final class Winner {
        public final String fingerprint;
        public final int transport;
        public final int wsFragMode;
        public final int wsSniIdx;
        public final String wsEdgeIp;
        public final int desyncStrategy;
        public final int rttMs;
        public final long verifiedAtMs;
        public final int successes;

        public Winner(String fingerprint, int transport, int wsFragMode, int wsSniIdx,
                      String wsEdgeIp, int desyncStrategy, int rttMs,
                      long verifiedAtMs, int successes) {
            this.fingerprint = fingerprint;
            this.transport = transport;
            this.wsFragMode = wsFragMode;
            this.wsSniIdx = wsSniIdx;
            this.wsEdgeIp = wsEdgeIp != null ? wsEdgeIp : "";
            this.desyncStrategy = desyncStrategy;
            this.rttMs = rttMs;
            this.verifiedAtMs = verifiedAtMs;
            this.successes = successes;
        }

        public boolean isFresh(long nowMs) {
            return verifiedAtMs > 0L && (nowMs - verifiedAtMs) < WINNER_TTL_MS;
        }

        public boolean hasWssWin() {
            return wsFragMode >= 0;
        }
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Winner> CACHE = new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true);
    private static volatile SharedPreferences prefs;
    private static volatile String activeFingerprint = "default";

    private ColgramNetworkWinnerCache() {}

    public static void init(Context ctx) {
        if (ctx == null || prefs != null) return;
        synchronized (LOCK) {
            if (prefs != null) return;
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs = sp;
            loadLocked(sp);
        }
    }

    /** Builds a privacy-safe non-PII fingerprint from transport class, interface name, and link hash. */
    public static String buildFingerprint(boolean cellular, boolean vpnActive,
                                          String ifaceName, String linkToken) {
        String kind = vpnActive ? "vpn" : (cellular ? "cell" : "wifi");
        String iface = (ifaceName != null && !ifaceName.trim().isEmpty())
                ? ifaceName.trim().toLowerCase(java.util.Locale.ROOT)
                : "any";
        int hash = fnv1a32((linkToken == null ? "" : linkToken.trim()));
        return kind + ":" + iface + ":" + Integer.toHexString(hash);
    }

    public static String buildFingerprint(boolean cellular, String ifaceName, boolean vpnActive) {
        return buildFingerprint(cellular, vpnActive, ifaceName, "");
    }

    public static String getActiveFingerprint() {
        return activeFingerprint;
    }

    /** Switches the active network fingerprint and returns any cached sticky Winner for instant warm-start. */
    public static Winner setActiveFingerprint(String fingerprint) {
        String norm = normalizeFp(fingerprint);
        activeFingerprint = norm;
        return getWinner(norm);
    }

    public static Winner setActiveFingerprint(Context ctx, String fingerprint) {
        init(ctx);
        return setActiveFingerprint(fingerprint);
    }

    public static Winner getActiveWinner() {
        return getWinner(activeFingerprint);
    }

    public static Winner getWinner(String fingerprint) {
        String norm = normalizeFp(fingerprint);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            Winner w = CACHE.get(norm);
            if (w == null) return null;
            if (!w.isFresh(now)) {
                CACHE.remove(norm);
                return null;
            }
            return w;
        }
    }

    public static void recordWssWin(Context ctx, int wsFragMode, int wsSniIdx,
                                    String wsEdgeIp, int rttMs) {
        init(ctx);
        recordWssWin(activeFingerprint, wsFragMode, wsSniIdx, wsEdgeIp, rttMs);
    }

    public static void recordWssWin(String fingerprint, int wsFragMode, int wsSniIdx,
                                    String wsEdgeIp, int rttMs) {
        String norm = normalizeFp(fingerprint);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            Winner prev = CACHE.get(norm);
            int desync = prev != null ? prev.desyncStrategy : -1;
            int wins = (prev != null && prev.transport == TRANSPORT_WSS && prev.wsFragMode == wsFragMode)
                    ? Math.min(prev.successes + 1, 10000) : 1;
            putLocked(new Winner(norm, TRANSPORT_WSS, wsFragMode, wsSniIdx,
                    wsEdgeIp, desync, rttMs, now, wins));
            persistLocked();
        }
    }

    public static void recordDesyncWin(Context ctx, int desyncStrategy) {
        init(ctx);
        recordDesyncWin(activeFingerprint, desyncStrategy, 0);
    }

    public static void recordDesyncWin(String fingerprint, int desyncStrategy, int rttMs) {
        String norm = normalizeFp(fingerprint);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            Winner prev = CACHE.get(norm);
            int transport = (prev != null && prev.transport == TRANSPORT_WSS)
                    ? TRANSPORT_WSS : TRANSPORT_RAW_DESYNC;
            int wsFrag = prev != null ? prev.wsFragMode : -1;
            int wsSni = prev != null ? prev.wsSniIdx : -1;
            String edge = prev != null ? prev.wsEdgeIp : "";
            int wins = (prev != null && prev.desyncStrategy == desyncStrategy)
                    ? Math.min(prev.successes + 1, 10000) : 1;
            putLocked(new Winner(norm, transport, wsFrag, wsSni, edge, desyncStrategy, rttMs, now, wins));
            persistLocked();
        }
    }

    /** Instant demotion on RST/blackhole so the next attempt rotates immediately (<250ms failover). */
    public static void demoteActiveWssFragMode(int failedFragMode) {
        String norm = activeFingerprint;
        synchronized (LOCK) {
            Winner prev = CACHE.get(norm);
            if (prev == null || prev.wsFragMode != failedFragMode) return;
            putLocked(new Winner(norm, prev.transport, -1, -1, "",
                    prev.desyncStrategy, prev.rttMs, prev.verifiedAtMs, 0));
            persistLocked();
        }
    }

    public static void demoteActiveDesyncStrategy(int failedStrategy) {
        String norm = activeFingerprint;
        synchronized (LOCK) {
            Winner prev = CACHE.get(norm);
            if (prev == null || prev.desyncStrategy != failedStrategy) return;
            putLocked(new Winner(norm, prev.transport, prev.wsFragMode, prev.wsSniIdx,
                    prev.wsEdgeIp, -1, prev.rttMs, prev.verifiedAtMs, 0));
            persistLocked();
        }
    }

    public static int size() {
        synchronized (LOCK) {
            return CACHE.size();
        }
    }

    private static void putLocked(Winner w) {
        CACHE.put(w.fingerprint, w);
        while (CACHE.size() > MAX_ENTRIES) {
            Iterator<String> it = CACHE.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    private static void loadLocked(SharedPreferences sp) {
        if (sp == null) return;
        String raw = sp.getString(KEY_SERIALIZED, "");
        if (raw == null || raw.isEmpty()) return;
        long now = System.currentTimeMillis();
        String[] lines = raw.split("\n");
        for (String line : lines) {
            if (line.isEmpty()) continue;
            String[] p = line.split("\\|", -1);
            if (p.length < 9) continue;
            try {
                Winner w = new Winner(
                        p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                        Integer.parseInt(p[3]), p[4], Integer.parseInt(p[5]),
                        Integer.parseInt(p[6]), Long.parseLong(p[7]), Integer.parseInt(p[8]));
                if (w.isFresh(now)) putLocked(w);
            } catch (Throwable ignored) {}
        }
    }

    private static void persistLocked() {
        SharedPreferences sp = prefs;
        if (sp == null) return;
        StringBuilder sb = new StringBuilder(512);
        for (Map.Entry<String, Winner> e : CACHE.entrySet()) {
            Winner w = e.getValue();
            if (w == null) continue;
            sb.append(w.fingerprint.replace('|', '_').replace('\n', '_')).append('|')
              .append(w.transport).append('|')
              .append(w.wsFragMode).append('|')
              .append(w.wsSniIdx).append('|')
              .append(w.wsEdgeIp.replace('|', '_')).append('|')
              .append(w.desyncStrategy).append('|')
              .append(w.rttMs).append('|')
              .append(w.verifiedAtMs).append('|')
              .append(w.successes).append('\n');
        }
        try {
            sp.edit().putString(KEY_SERIALIZED, sb.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private static String normalizeFp(String fp) {
        return (fp == null || fp.trim().isEmpty()) ? "default" : fp.trim();
    }

    private static int fnv1a32(String s) {
        int h = 0x811c9dc5;
        for (int i = 0; i < s.length(); i++) {
            h ^= (s.charAt(i) & 0xFF);
            h *= 0x01000193;
        }
        return h;
    }

    public static void resetForTest() {
        synchronized (LOCK) {
            CACHE.clear();
            prefs = null;
            activeFingerprint = "default";
        }
    }
}
