package org.colgram.core;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.InetAddress;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** The fallback and dynamic socket addresses Telegram assigns to each production DC (generic & media_only). */
public final class ColgramTelegramDcAddresses {

    private static final String PREFS_NAME = "colgram_dc_map";
    private static final String KEY_SIGNED_DC_MAP = "signed_dc_map_v1";
    private static final String KEY_PRIMARY_IPV6_MAP = "primary_ipv6_map_v1";
    private static final String FILE_NAME_DC_MAP = "colgram_dc_map_v2.dat";

    /** Generic (non-media_only) DC endpoints for production DC 1..5. Never includes media_only IPs. */
    private static final String[][] DC_ADDRESSES = {
            {"149.154.175.50", "149.154.175.53", "149.154.175.56", "149.154.175.40", "2001:b28:f23d:f001:0:0:0:a"},
            {"149.154.167.51", "95.161.76.100", "149.154.167.41", "149.154.167.50", "149.154.167.40", "2001:67c:4e8:f002:0:0:0:a"},
            {"149.154.175.100", "149.154.174.100", "149.154.175.117", "2001:b28:f23d:f003:0:0:0:a"},
            {"149.154.167.91", "2001:67c:4e8:f004:0:0:0:a"},
            {"149.154.171.5", "91.108.56.100", "91.108.56.112", "91.108.56.130", "149.154.170.96", "2001:b28:f23f:f005:0:0:0:a"}
    };

    /** Known media_only DC endpoints for production DC 1..5 (signed DC -1..-5). Never includes generic IPs or test ::e addresses. */
    private static final String[][] MEDIA_DC_ADDRESSES = {
            {"149.154.175.54", "2001:b28:f23d:f001:0:0:0:b"},
            {"149.154.167.222", "149.154.167.151", "2001:67c:4e8:f002:0:0:0:b"},
            {"149.154.175.118", "2001:b28:f23d:f003:0:0:0:b"},
            {"149.154.167.43", "149.154.167.92", "149.154.165.120", "2001:67c:4e8:f004:0:0:0:b"},
            {"91.108.56.131", "91.108.56.140", "91.108.56.170", "2001:b28:f23f:f005:0:0:0:b"}
    };

    /** Dynamic signed DC map learned from live TL_config.dc_options (+1..+5 generic, -1..-5 media_only, 0 CDN). */
    private static final ConcurrentHashMap<String, Integer> DYNAMIC_SIGNED_DC = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Integer> DYNAMIC_IPV4_SIGNED_DC = new ConcurrentHashMap<>();
    private static final Set<String> DYNAMIC_CLEAN_IPS = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile boolean hasDynamicIpv4 = false;
    private static final java.util.concurrent.atomic.AtomicReferenceArray<byte[]> DYNAMIC_IPV6_BY_SIGNED_DC =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(11);
    private static final java.util.concurrent.atomic.AtomicReferenceArray<String> DYNAMIC_PRIMARY_IPV6_TEXT =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(11);
    private static volatile boolean hasDynamicIpv6 = false;
    private static volatile long lastLoadedFileMtime = -1L;
    private static final AtomicBoolean prefsLoaded = new AtomicBoolean(false);

    /** Built-in cold-start exact IP -> signed DC map, checked before prefix heuristics. */
    private static final Map<String, Integer> COLD_START_SIGNED_DC = buildColdStartSignedDcMap();
    private static final Set<String> HARDCODED_GENERIC_IPS = buildHardcodedGenericIps();

    private static Set<String> buildHardcodedGenericIps() {
        Set<String> set = new LinkedHashSet<>();
        for (String[] row : DC_ADDRESSES) {
            for (String ip : row) {
                String norm = normalizeAddress(ip);
                if (!norm.isEmpty()) set.add(norm);
            }
        }
        return Collections.unmodifiableSet(set);
    }

    private static Map<String, Integer> buildColdStartSignedDcMap() {
        Map<String, Integer> m = new HashMap<>();
        // Media-only (< 0)
        putCold(m, "149.154.167.222", -2);
        putCold(m, "149.154.167.151", -2);
        putCold(m, "149.154.167.43", -4);
        putCold(m, "149.154.167.92", -4);
        putCold(m, "149.154.165.120", -4);
        putCold(m, "149.154.175.54", -1);
        putCold(m, "91.108.56.131", -5);
        putCold(m, "91.108.56.140", -5);
        putCold(m, "91.108.56.170", -5);
        // IPv6 media-only equivalents
        putCold(m, "2001:b28:f23d:f001::b", -1);
        putCold(m, "2001:b28:f23d:f001::e", -1);
        putCold(m, "2001:67c:4e8:f002::b", -2);
        putCold(m, "2001:67c:4e8:f002::e", -2);
        putCold(m, "149.154.175.118", -3);
        putCold(m, "2001:b28:f23d:f003::b", -3);
        putCold(m, "2001:b28:f23d:f003::e", -3);
        putCold(m, "2001:67c:4e8:f004::b", -4);
        putCold(m, "2001:67c:4e8:f004::e", -4);
        putCold(m, "2001:b28:f23f:f005::b", -5);
        putCold(m, "2001:b28:f23f:f005::e", -5);

        // Generic (> 0)
        putCold(m, "149.154.175.50", 1);
        putCold(m, "149.154.175.53", 1);
        putCold(m, "149.154.175.56", 1);
        putCold(m, "149.154.175.40", 1);
        putCold(m, "149.154.167.41", 2);
        putCold(m, "149.154.167.50", 2);
        putCold(m, "149.154.167.51", 2);
        putCold(m, "149.154.167.40", 2);
        putCold(m, "95.161.76.100", 2);
        putCold(m, "149.154.175.100", 3);
        putCold(m, "149.154.174.100", 3);
        putCold(m, "149.154.175.117", 3);
        putCold(m, "149.154.167.91", 4);
        putCold(m, "91.108.56.112", 5);
        putCold(m, "91.108.56.130", 5);
        putCold(m, "91.108.56.100", 5);
        putCold(m, "149.154.171.5", 5);
        putCold(m, "149.154.170.96", 5);
        // IPv6 generic equivalents
        putCold(m, "2001:b28:f23d:f001::a", 1);
        putCold(m, "2001:67c:4e8:f002::a", 2);
        putCold(m, "2001:b28:f23d:f003::a", 3);
        putCold(m, "2001:67c:4e8:f004::a", 4);
        putCold(m, "2001:b28:f23f:f005::a", 5);
        return Collections.unmodifiableMap(m);
    }

    private static void putCold(Map<String, Integer> map, String host, int signedDc) {
        String norm = normalizeAddress(host);
        if (!norm.isEmpty()) map.put(norm, signedDc);
    }

    private ColgramTelegramDcAddresses() {}

    /** Isolated Android SharedPreferences & atomic cross-process file helper so host-JVM tests never load Android classes. */
    private static final class PrefsStore {
        private static java.io.File mapFile(Context context) {
            Context app = context.getApplicationContext();
            if (app == null) app = context;
            return new java.io.File(app.getFilesDir(), FILE_NAME_DC_MAP);
        }

        private static void applySignedEntry(String rawHost, String rawVal) {
            String host = normalizeAddress(rawHost);
            if (host.isEmpty()) return;
            try {
                int val = Integer.parseInt(rawVal.trim());
                if (val >= -5 && val <= 5) {
                    DYNAMIC_SIGNED_DC.put(host, val);
                    if (val != 0) {
                        DYNAMIC_CLEAN_IPS.add(host);
                    }
                    long packed = parseIpv4Packed(host);
                    if (packed >= 0L) {
                        DYNAMIC_IPV4_SIGNED_DC.put((int) packed, val);
                        hasDynamicIpv4 = true;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }

        private static void applyPrimaryV6Entry(String rawSigned, String rawHost) {
            String host = normalizeAddress(rawHost);
            if (host.isEmpty() || host.indexOf(':') < 0 || !isEligiblePrimaryIpv6(host, false, 0)) return;
            try {
                int signed = Integer.parseInt(rawSigned.trim());
                if (signed != 0 && signed >= -5 && signed <= 5) {
                    byte[] v6 = parseIpv6Bytes16(host);
                    if (v6 != null) {
                        int slot = signed + 5;
                        DYNAMIC_IPV6_BY_SIGNED_DC.set(slot, v6);
                        DYNAMIC_PRIMARY_IPV6_TEXT.set(slot, host);
                        hasDynamicIpv6 = true;
                    }
                }
            } catch (NumberFormatException ignored) {
            }
        }

        private static boolean loadFromFile(java.io.File f) {
            if (f == null || !f.isFile()) return false;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(f);
                 java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[1024];
                int r;
                while ((r = fis.read(buf)) > 0) {
                    bos.write(buf, 0, r);
                    if (bos.size() > 65536) break;
                }
                String blob = new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                for (String line : blob.split("\n")) {
                    if (line.startsWith("S|")) {
                        int sep = line.indexOf('|', 2);
                        if (sep > 2 && sep + 1 < line.length()) {
                            applySignedEntry(line.substring(2, sep), line.substring(sep + 1));
                        }
                    } else if (line.startsWith("V6|")) {
                        int sep = line.indexOf('|', 3);
                        if (sep > 3 && sep + 1 < line.length()) {
                            applyPrimaryV6Entry(line.substring(3, sep), line.substring(sep + 1));
                        }
                    }
                }
                lastLoadedFileMtime = f.lastModified();
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        static void load(Context context) {
            try {
                java.io.File f = mapFile(context);
                if (loadFromFile(f)) {
                    return;
                }
                Context app = context.getApplicationContext();
                if (app == null) app = context;
                SharedPreferences prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                String blob = prefs.getString(KEY_SIGNED_DC_MAP, "");
                if (blob != null && !blob.isEmpty()) {
                    for (String line : blob.split("\n")) {
                        int sep = line.indexOf('|');
                        if (sep <= 0 || sep + 1 >= line.length()) continue;
                        applySignedEntry(line.substring(0, sep), line.substring(sep + 1));
                    }
                }
                String v6Blob = prefs.getString(KEY_PRIMARY_IPV6_MAP, "");
                if (v6Blob != null && !v6Blob.isEmpty()) {
                    for (String line : v6Blob.split("\n")) {
                        int sep = line.indexOf('|');
                        if (sep <= 0 || sep + 1 >= line.length()) continue;
                        applyPrimaryV6Entry(line.substring(0, sep), line.substring(sep + 1));
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        static void reloadIfStale(Context context) {
            try {
                java.io.File f = mapFile(context);
                if (!f.isFile()) return;
                long mtime = f.lastModified();
                if (mtime > 0L && mtime != lastLoadedFileMtime) {
                    loadFromFile(f);
                }
            } catch (Throwable ignored) {
            }
        }

        static void save(Context context) {
            try {
                Context app = context.getApplicationContext();
                if (app == null) app = context;
                StringBuilder signedSb = new StringBuilder();
                StringBuilder v6Sb = new StringBuilder();
                StringBuilder fileSb = new StringBuilder();
                int count = 0;
                for (Map.Entry<String, Integer> e : DYNAMIC_SIGNED_DC.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    if (count > 0) signedSb.append('\n');
                    signedSb.append(e.getKey()).append('|').append(e.getValue());
                    fileSb.append("S|").append(e.getKey()).append('|').append(e.getValue()).append('\n');
                    if (++count >= 512) break;
                }
                int v6Count = 0;
                for (int slot = 0; slot < DYNAMIC_PRIMARY_IPV6_TEXT.length(); slot++) {
                    int signed = slot - 5;
                    if (signed == 0) continue;
                    String v6 = DYNAMIC_PRIMARY_IPV6_TEXT.get(slot);
                    if (v6 == null || v6.isEmpty()) continue;
                    if (v6Count++ > 0) v6Sb.append('\n');
                    v6Sb.append(signed).append('|').append(v6);
                    fileSb.append("V6|").append(signed).append('|').append(v6).append('\n');
                }
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putString(KEY_SIGNED_DC_MAP, signedSb.toString())
                        .putString(KEY_PRIMARY_IPV6_MAP, v6Sb.toString())
                        .apply();
                java.io.File target = mapFile(app);
                java.io.File tmp = new java.io.File(target.getParentFile(), FILE_NAME_DC_MAP + ".tmp");
                byte[] bytes = fileSb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp, false)) {
                    fos.write(bytes);
                    fos.getFD().sync();
                }
                if (tmp.renameTo(target)) {
                    lastLoadedFileMtime = target.lastModified();
                } else {
                    try {
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target, false)) {
                            fos.write(bytes);
                        }
                        lastLoadedFileMtime = target.lastModified();
                    } finally {
                        try { tmp.delete(); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Loads persisted dynamic DC mapping on app startup when Context is available. */
    public static void init(Context context) {
        if (context == null) return;
        if (prefsLoaded.compareAndSet(false, true)) {
            PrefsStore.load(context);
        }
    }

    /** Reloads cross-process {@code colgram_dc_map_v2.dat} when updated by the main process. */
    public static void reloadIfStale(Context context) {
        if (context == null) return;
        if (!prefsLoaded.get()) {
            init(context);
            return;
        }
        PrefsStore.reloadIfStale(context);
    }

    /**
     * Updates the dynamic signed DC map from live Telegram {@code TL_config.dc_options}.
     * CDN entries are explicitly stored as {@code 0} (never WSS-bridged); production DC 1..5
     * entries are stored as {@code -dcId} when {@code mediaOnly} and {@code +dcId} otherwise.
     */
    public static void updateFromDcOptions(Context context, int[] ids, String[] ips,
                                           boolean[] mediaOnly, boolean[] cdn, boolean[] ipv6) {
        updateFromDcOptions(context, ids, ips, mediaOnly, cdn, ipv6, null, null);
    }

    /** Filtered overload that excludes {@code tcpo_only}, non-443, and test-backend {@code ::e} IPv6s from primary selection. */
    public static void updateFromDcOptions(Context context, int[] ids, String[] ips,
                                           boolean[] mediaOnly, boolean[] cdn, boolean[] ipv6,
                                           boolean[] tcpoOnly, int[] ports) {
        updateFromDcOptions(context, ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports, null, null);
    }

    /** Full overload that also honors {@code hasSecret} and prefers {@code isStatic} primary IPv6s. */
    public static void updateFromDcOptions(Context context, int[] ids, String[] ips,
                                           boolean[] mediaOnly, boolean[] cdn, boolean[] ipv6,
                                           boolean[] tcpoOnly, int[] ports,
                                           boolean[] hasSecret, boolean[] isStatic) {
        if (context != null) init(context);
        boolean changed = applyDcOptions(ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports, hasSecret, isStatic);
        if (changed && context != null) {
            PrefsStore.save(context);
        }
    }

    /** Pure-JVM core of {@link #updateFromDcOptions} without Android {@code Context} persistence. */
    public static boolean applyDcOptions(int[] ids, String[] ips,
                                         boolean[] mediaOnly, boolean[] cdn, boolean[] ipv6) {
        return applyDcOptions(ids, ips, mediaOnly, cdn, ipv6, null, null, null, null);
    }

    /** Pure-JVM filtered core of {@link #updateFromDcOptions} without Android {@code Context} persistence. */
    public static boolean applyDcOptions(int[] ids, String[] ips,
                                         boolean[] mediaOnly, boolean[] cdn, boolean[] ipv6,
                                         boolean[] tcpoOnly, int[] ports) {
        return applyDcOptions(ids, ips, mediaOnly, cdn, ipv6, tcpoOnly, ports, null, null);
    }

    /** Pure-JVM full core of {@link #updateFromDcOptions} honoring {@code hasSecret} and {@code isStatic}. */
    public static boolean applyDcOptions(int[] ids, String[] ips,
                                         boolean[] mediaOnly, boolean[] cdn, boolean[] ipv6,
                                         boolean[] tcpoOnly, int[] ports,
                                         boolean[] hasSecret, boolean[] isStatic) {
        if (ids == null || ips == null) return false;
        int n = Math.min(ids.length, ips.length);
        boolean changed = false;
        boolean[] updatedV6ThisBatch = new boolean[11];
        boolean[] updatedV6IsStaticThisBatch = new boolean[11];
        Set<String> mediaThisBatch = new LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
            String rawIp = ips[i];
            if (rawIp == null || rawIp.isEmpty()) continue;
            String norm = normalizeAddress(rawIp);
            if (norm.isEmpty()) continue;
            boolean isCdn = cdn != null && i < cdn.length && cdn[i];
            long packed = parseIpv4Packed(norm);
            if (isCdn) {
                Integer prev = DYNAMIC_SIGNED_DC.put(norm, 0);
                DYNAMIC_CLEAN_IPS.remove(norm);
                if (prev == null || prev != 0) changed = true;
                if (packed >= 0L) {
                    DYNAMIC_IPV4_SIGNED_DC.put((int) packed, 0);
                    hasDynamicIpv4 = true;
                }
                continue;
            }
            int dcId = ids[i];
            if (dcId >= 1 && dcId <= 5) {
                boolean isMedia = mediaOnly != null && i < mediaOnly.length && mediaOnly[i];
                boolean isTcpo = tcpoOnly != null && i < tcpoOnly.length && tcpoOnly[i];
                boolean entryHasSecret = hasSecret != null && i < hasSecret.length && hasSecret[i];
                boolean isEntryStatic = isStatic != null && i < isStatic.length && isStatic[i];
                boolean isSpecialOnly = isTcpo || entryHasSecret;
                int signed = isMedia ? -dcId : dcId;

                boolean skipOverwriteForSpecial = isSpecialOnly
                        && DYNAMIC_SIGNED_DC.containsKey(norm)
                        && DYNAMIC_CLEAN_IPS.contains(norm);
                boolean skipOverwriteMediaToGeneric = !isMedia && mediaThisBatch.contains(norm);
                if (!skipOverwriteForSpecial && !skipOverwriteMediaToGeneric) {
                    Integer prev = DYNAMIC_SIGNED_DC.put(norm, signed);
                    if (!isSpecialOnly) {
                        DYNAMIC_CLEAN_IPS.add(norm);
                    }
                    if (isMedia) {
                        mediaThisBatch.add(norm);
                    }
                    if (prev == null || prev != signed) changed = true;
                    if (packed >= 0L) {
                        DYNAMIC_IPV4_SIGNED_DC.put((int) packed, signed);
                        hasDynamicIpv4 = true;
                    }
                }
                if (packed < 0L) {
                    boolean entryIsV6 = (ipv6 != null && i < ipv6.length && ipv6[i]) || norm.indexOf(':') >= 0;
                    int port = (ports != null && i < ports.length) ? ports[i] : 0;
                    int slot = signed + 5;
                    boolean canWriteV6 = !updatedV6ThisBatch[slot]
                            || (isEntryStatic && !updatedV6IsStaticThisBatch[slot]);
                    if (entryIsV6 && canWriteV6 && isEligiblePrimaryIpv6(norm, isTcpo, port, entryHasSecret)) {
                        byte[] v6 = parseIpv6Bytes16(norm);
                        if (v6 != null) {
                            String prevV6 = DYNAMIC_PRIMARY_IPV6_TEXT.getAndSet(slot, norm);
                            DYNAMIC_IPV6_BY_SIGNED_DC.set(slot, v6);
                            updatedV6ThisBatch[slot] = true;
                            updatedV6IsStaticThisBatch[slot] = isEntryStatic;
                            hasDynamicIpv6 = true;
                            if (!norm.equals(prevV6)) changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    private static boolean isTestBackendIpv6(String norm) {
        byte[] raw = parseIpv6Bytes16(norm);
        if (raw == null) return false;
        if ((raw[0] & 0xFF) != 0x20 || (raw[1] & 0xFF) != 0x01) return false;
        boolean zeroMid = ((raw[8] | raw[9] | raw[10] | raw[11] | raw[12] | raw[13] | raw[14]) == 0);
        if (!zeroMid || (raw[15] & 0xFF) != 0x0E) return false;
        int b2 = raw[2] & 0xFF;
        int b3 = raw[3] & 0xFF;
        int b4 = raw[4] & 0xFF;
        int b5 = raw[5] & 0xFF;
        if (b2 == 0x06 && b3 == 0x7C && b4 == 0x04 && b5 == 0xE8) return true;
        return b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && (b5 == 0x3D || b5 == 0x3F);
    }

    private static boolean isEligiblePrimaryIpv6(String norm, boolean isTcpoOnly, int port) {
        return isEligiblePrimaryIpv6(norm, isTcpoOnly, port, false);
    }

    private static boolean isEligiblePrimaryIpv6(String norm, boolean isTcpoOnly, int port, boolean hasSecret) {
        if (isTcpoOnly || hasSecret) return false;
        if (port > 0 && port != 443) return false;
        return !isTestBackendIpv6(norm);
    }

    /** Zero-allocation lookup of live {@code TL_config} signed DC for an IPv4 address ({@code Integer.MIN_VALUE} if absent). */
    public static int dynamicSignedDcIdForIpv4(int a, int b, int c, int d) {
        if (!hasDynamicIpv4) return Integer.MIN_VALUE;
        int packed = ((a & 0xFF) << 24) | ((b & 0xFF) << 16) | ((c & 0xFF) << 8) | (d & 0xFF);
        Integer v = DYNAMIC_IPV4_SIGNED_DC.get(packed);
        return v != null ? v : Integer.MIN_VALUE;
    }

    /** Zero-allocation lookup of primary live {@code TL_config} 16-byte IPv6 address for signed DC ({@code -5..-1, +1..+5}). */
    public static byte[] dynamicIpv6ForSignedDc(int signedDc) {
        if (!hasDynamicIpv6 || signedDc == 0 || signedDc < -5 || signedDc > 5) return null;
        return DYNAMIC_IPV6_BY_SIGNED_DC.get(signedDc + 5);
    }

    private static long parseIpv4Packed(String host) {
        if (host == null || host.isEmpty() || host.indexOf(':') >= 0) return -1L;
        int octet = 0;
        int digits = 0;
        int dots = 0;
        long packed = 0L;
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            if (ch >= '0' && ch <= '9') {
                octet = octet * 10 + (ch - '0');
                digits++;
                if (digits > 3 || octet > 255) return -1L;
            } else if (ch == '.') {
                if (digits == 0 || dots >= 3) return -1L;
                packed = (packed << 8) | octet;
                octet = 0;
                digits = 0;
                dots++;
            } else {
                return -1L;
            }
        }
        if (dots != 3 || digits == 0) return -1L;
        return ((packed << 8) | octet) & 0xFFFFFFFFL;
    }

    private static byte[] parseIpv6Bytes16(String norm) {
        if (norm == null || norm.indexOf(':') < 0 || !isIpv6LiteralChars(norm)) return null;
        try {
            byte[] raw = InetAddress.getByName(norm).getAddress();
            return (raw != null && raw.length == 16) ? raw : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static void clearDynamicMapForTest() {
        DYNAMIC_SIGNED_DC.clear();
        DYNAMIC_IPV4_SIGNED_DC.clear();
        DYNAMIC_CLEAN_IPS.clear();
        hasDynamicIpv4 = false;
        for (int i = 0; i < DYNAMIC_IPV6_BY_SIGNED_DC.length(); i++) {
            DYNAMIC_IPV6_BY_SIGNED_DC.set(i, null);
            DYNAMIC_PRIMARY_IPV6_TEXT.set(i, null);
        }
        hasDynamicIpv6 = false;
        lastLoadedFileMtime = -1L;
        prefsLoaded.set(false);
    }

    static byte[] bootstrapIpv4() {
        String[] octets = DC_ADDRESSES[1][0].split("\\.");
        byte[] address = new byte[4];
        for (int i = 0; i < address.length; i++) address[i] = (byte) Integer.parseInt(octets[i]);
        return address;
    }

    /**
     * Return signed Telegram production DC id:
     * {@code +1..+5} for generic DCs, {@code -1..-5} for {@code media_only} DCs, or {@code 0}
     * for CDN / unknown addresses.
     */
    public static int signedDcIdFor(String host) {
        if (host == null || host.isEmpty()) return 0;
        String norm = normalizeAddress(host);
        if (norm.isEmpty()) return 0;

        Integer dynamic = DYNAMIC_SIGNED_DC.get(norm);
        if (dynamic != null) return dynamic;

        Integer exact = COLD_START_SIGNED_DC.get(norm);
        if (exact != null) return exact;

        String lower = norm;
        if (lower.startsWith("149.154.175.10") || lower.startsWith("149.154.175.11")) return 3;
        if (lower.startsWith("149.154.175.")) return 1;
        if (lower.startsWith("149.154.174.")) return 3;
        if (lower.startsWith("149.154.167.9")) return 4;
        if (lower.startsWith("149.154.167.") || lower.startsWith("95.161.76.") || lower.startsWith("185.76.151.")) return 2;
        if (lower.startsWith("194.221.250.") || lower.startsWith("149.154.162.") || lower.startsWith("149.154.163.")
                || lower.startsWith("149.154.164.") || lower.startsWith("149.154.165.")
                || lower.startsWith("149.154.166.")) return 4;
        if (lower.startsWith("149.154.170.") || lower.startsWith("149.154.171.")
                || lower.startsWith("91.108.56.")) return 5;
        int cidrDc = dcIdForIpv4Ranges(lower);
        if (cidrDc > 0) return cidrDc;
        if (lower.startsWith("2001:b28:f23d:f001:")) return 1;
        if (lower.startsWith("2001:67c:4e8:f002:")) return 2;
        if (lower.startsWith("2001:b28:f23d:f003:")) return 3;
        if (lower.startsWith("2001:67c:4e8:f004:")) return 4;
        if (lower.startsWith("2001:b28:f23f:f005:")) return 5;
        int ipv6Dc = dcIdForIpv6Ranges(lower);
        if (ipv6Dc > 0) return ipv6Dc;
        return 0;
    }

    /** True when {@code host} is a known Telegram {@code media_only} DC endpoint. */
    public static boolean isMediaOnlyHost(String host) {
        return signedDcIdFor(host) < 0;
    }

    /**
     * True when {@code host} is strictly mapped to a negative (media-only) signed DC and is NOT
     * listed as a generic/dual-use main-DC IP in either the dynamic map or hardcoded DC list.
     */
    public static boolean isKnownUnambiguousMediaIp(String host) {
        if (host == null || host.isEmpty()) return false;
        String norm = normalizeAddress(host);
        if (norm.isEmpty()) return false;
        if ("149.154.167.92".equals(norm) || HARDCODED_GENERIC_IPS.contains(norm)) return false;
        Integer dyn = DYNAMIC_SIGNED_DC.get(norm);
        if (dyn != null) return dyn < 0;
        Integer cold = COLD_START_SIGNED_DC.get(norm);
        return cold != null && cold < 0;
    }

    /**
     * True when {@code host} is a media-candidate DC IP (such as {@code 149.154.167.92}) that
     * {@code tgnet} may also dial for Main-DC ({@code +dc}) traffic, so the gateway should inspect
     * the client's 64-byte Obfuscated2 header before locking {@code kws{dc}} vs {@code kws{dc}-1}
     * and {@code ActiveSession.mainDc}.
     */
    public static boolean isAmbiguousMediaCandidateHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String norm = normalizeAddress(host);
        if (norm.isEmpty()) return false;
        if ("149.154.167.92".equals(norm)) return true;
        return signedDcIdFor(norm) < 0;
    }

    /**
     * Resolves the authoritative signed Telegram DC id ({@code +1..+5} Main DC vs {@code -1..-5}
     * Media DC) by honoring the client's 64-byte Obfuscated2 header {@code clientObfuscated2RawDc}
     * whenever it carries a valid signed DC for the same normalized DC, falling back to
     * {@link #signedDcIdFor(String)}.
     */
    public static int resolveEffectiveSignedDc(String destHost, int clientObfuscated2RawDc) {
        int staticSigned = signedDcIdFor(destHost);
        int clientNorm = ColgramTelegramWsBridge.Obfuscated2FrameSplitter.normalizeDcId(clientObfuscated2RawDc);
        if (clientNorm > 0) {
            int staticNorm = Math.abs(staticSigned);
            if (staticNorm == 0 || clientNorm == staticNorm) {
                return ColgramTelegramWsBridge.Obfuscated2FrameSplitter.isMediaDcId(clientObfuscated2RawDc)
                        ? -clientNorm : clientNorm;
            }
        }
        return staticSigned;
    }

    /** True when {@code host} was explicitly reported as a Telegram CDN endpoint in {@code TL_config}. */
    public static boolean isCdnHost(String host) {
        if (host == null || host.isEmpty()) return false;
        String norm = normalizeAddress(host);
        if (norm.isEmpty()) return false;
        Integer dynamic = DYNAMIC_SIGNED_DC.get(norm);
        return dynamic != null && dynamic == 0;
    }

    /** Return 1-based Telegram production DC id (1..5), or 0 for CDN/unknown. */
    public static int dcIdFor(String host) {
        return Math.abs(signedDcIdFor(host));
    }

    private static int dcIdForIpv4Ranges(String host) {
        if (host == null || host.indexOf(':') >= 0) return 0;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return 0;
        int[] oct = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return 0;
            int v = 0;
            for (int j = 0; j < parts[i].length(); j++) {
                char ch = parts[i].charAt(j);
                if (ch < '0' || ch > '9') return 0;
                v = v * 10 + (ch - '0');
            }
            if (v > 255) return 0;
            oct[i] = v;
        }
        int a = oct[0], b = oct[1], c = oct[2];
        // Full 149.154.160.0/20 Telegram DC block (149.154.160.0 .. 149.154.175.255)
        if (a == 149 && b == 154 && c >= 160 && c <= 175) {
            if (c <= 166) return 4;
            if (c <= 169) return 2;
            if (c <= 171) return 5;
            if (c <= 173) return 1;
            return 3;
        }
        // 95.161.64.0/20 -> DC2
        if (a == 95 && b == 161 && c >= 64 && c <= 79) return 2;
        // 91.108.4.0/22 + 91.108.8.0/22 -> DC4; 91.108.12.0/22 + 91.108.20.0/22 -> DC2;
        // 91.108.16.0/22 + 91.108.56.0/22 -> DC5
        if (a == 91 && b == 108) {
            if (c >= 4 && c <= 11) return 4;
            if ((c >= 12 && c <= 15) || (c >= 20 && c <= 23)) return 2;
            if ((c >= 16 && c <= 19) || (c >= 56 && c <= 59)) return 5;
        }
        return 0;
    }

    private static int dcIdForIpv6Ranges(String normIpv6) {
        if (normIpv6 == null || normIpv6.indexOf(':') < 0 || !isIpv6LiteralChars(normIpv6)) return 0;
        try {
            InetAddress addr = InetAddress.getByName(normIpv6);
            byte[] raw = addr.getAddress();
            if (raw == null || raw.length != 16) return 0;
            if ((raw[0] & 0xFF) != 0x20 || (raw[1] & 0xFF) != 0x01) return 0;
            int b2 = raw[2] & 0xFF;
            int b3 = raw[3] & 0xFF;
            int b4 = raw[4] & 0xFF;
            int b5 = raw[5] & 0xFF;
            // 2001:67c:4e8::/48 -> European Telegram DC2/DC4
            if (b2 == 0x06 && b3 == 0x7C && b4 == 0x04 && b5 == 0xE8) {
                int group3 = ((raw[6] & 0xFF) << 8) | (raw[7] & 0xFF);
                return group3 == 0xF004 ? 4 : 2;
            }
            // 2001:b28:f23c::/47 (f23c + f23d) -> US Telegram DC1/DC3
            if (b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && (b5 & 0xFE) == 0x3C) {
                int group3 = ((raw[6] & 0xFF) << 8) | (raw[7] & 0xFF);
                return group3 == 0xF003 ? 3 : 1;
            }
            // 2001:b28:f23f::/48 -> Singapore Telegram DC5
            if (b2 == 0x0B && b3 == 0x28 && b4 == 0xF2 && b5 == 0x3F) {
                return 5;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    /**
     * Return only configured aliases for the same DC and same class (generic vs media_only).
     * Generic and media_only IPs are NEVER mixed; unknown or CDN addresses stay on their own.
     */
    public static String[] candidatesFor(String host) {
        if (host == null || host.isEmpty()) return new String[0];
        String trimmed = host.trim();
        String norm = normalizeAddress(trimmed);
        int signed = signedDcIdFor(trimmed);
        if (signed == 0) return new String[]{trimmed};

        if (signed < 0) {
            int idx = Math.abs(signed) - 1;
            Set<String> out = new LinkedHashSet<>();
            Set<String> seenNorm = new LinkedHashSet<>();
            seenNorm.add(norm);
            out.add(trimmed);
            for (Map.Entry<String, Integer> e : DYNAMIC_SIGNED_DC.entrySet()) {
                Integer val = e.getValue();
                if (val != null && val == signed && seenNorm.add(e.getKey())) {
                    out.add(e.getKey());
                }
            }
            if (idx >= 0 && idx < MEDIA_DC_ADDRESSES.length) {
                for (String address : MEDIA_DC_ADDRESSES[idx]) {
                    String addrNorm = normalizeAddress(address);
                    Integer dyn = DYNAMIC_SIGNED_DC.get(addrNorm);
                    if (dyn != null && dyn != signed) continue;
                    if (seenNorm.add(addrNorm)) {
                        out.add(address);
                    }
                }
            }
            return out.toArray(new String[0]);
        }

        // Generic DC (+1..+5): only expand configured/known generic addresses, never prefix-only guesses
        int idx = signed - 1;
        boolean knownGeneric = false;
        Integer dynSelf = DYNAMIC_SIGNED_DC.get(norm);
        Integer coldSelf = COLD_START_SIGNED_DC.get(norm);
        if ((dynSelf != null && dynSelf == signed) || (coldSelf != null && coldSelf == signed)) {
            knownGeneric = true;
        } else if (idx >= 0 && idx < DC_ADDRESSES.length) {
            for (String address : DC_ADDRESSES[idx]) {
                if (sameAddress(trimmed, address)) {
                    knownGeneric = true;
                    break;
                }
            }
        }
        if (!knownGeneric) return new String[]{trimmed};

        Set<String> out = new LinkedHashSet<>();
        Set<String> seenNorm = new LinkedHashSet<>();
        seenNorm.add(norm);
        out.add(trimmed);
        for (Map.Entry<String, Integer> e : DYNAMIC_SIGNED_DC.entrySet()) {
            Integer val = e.getValue();
            if (val != null && val == signed && seenNorm.add(e.getKey())) {
                out.add(e.getKey());
            }
        }
        if (idx >= 0 && idx < DC_ADDRESSES.length) {
            for (String address : DC_ADDRESSES[idx]) {
                String addrNorm = normalizeAddress(address);
                Integer dyn = DYNAMIC_SIGNED_DC.get(addrNorm);
                if (dyn != null && dyn != signed) continue;
                Integer cold = COLD_START_SIGNED_DC.get(addrNorm);
                if (cold != null && cold < 0) continue;
                if (seenNorm.add(addrNorm)) {
                    out.add(address);
                }
            }
        }
        return out.toArray(new String[0]);
    }

    public static boolean isKnownAddress(String host) {
        if (host == null || host.isEmpty()) return false;
        if (dcIdFor(host) > 0) return true;
        String lower = normalizeAddress(host);
        if (lower.isEmpty()) return false;
        return lower.startsWith("149.154.")
                || lower.startsWith("91.108.")
                || lower.startsWith("185.76.151.")
                || lower.startsWith("2001:67c:4e8:")
                || lower.startsWith("2001:b28:f23c:")
                || lower.startsWith("2001:b28:f23d:")
                || lower.startsWith("2001:b28:f23f:");
    }

    private static boolean isIpv6LiteralChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeAddress(String host) {
        if (host == null) return "";
        String s = host.trim();
        if (s.isEmpty()) return "";
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1).trim();
        }
        String lower = s.toLowerCase(Locale.US);
        if (lower.indexOf(':') >= 0 && isIpv6LiteralChars(lower)) {
            try {
                return InetAddress.getByName(lower).getHostAddress().toLowerCase(Locale.US);
            } catch (Exception ignored) {
            }
        }
        return lower;
    }

    private static boolean sameAddress(String first, String second) {
        if (first.equalsIgnoreCase(second)) return true;
        if (first.indexOf(':') < 0 || second.indexOf(':') < 0) return false;
        try {
            byte[] firstBytes = InetAddress.getByName(first).getAddress();
            byte[] secondBytes = InetAddress.getByName(second).getAddress();
            if (firstBytes.length != 16 || secondBytes.length != 16) return false;
            for (int i = 0; i < firstBytes.length; i++) {
                if (firstBytes[i] != secondBytes[i]) return false;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
