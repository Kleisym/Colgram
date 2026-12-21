package org.colgram.core;

import android.content.SharedPreferences;

import org.colgram.core.net.MasqueH2Engine;
import org.colgram.core.net.MasqueIdentityStore;
import org.colgram.core.net.MasqueTlsDialer;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.PrivateKey;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM regression suite for CG57 crash-loop hardening:
 * 1) NativeCrashSignal safe no-op (leaves debuggerd / ART libsigchain intact).
 * 2) ColgramSecurityPolicy.redactSensitiveLogs ReDoS guard (<1000ms on 64KB runs) + redaction.
 * 3) ColgramConfig.safeGet* ClassCastException recovery + key eviction, and wallpaper setters with prefs==null.
 * 4) ColgramSettingsBackup type-mismatch rejection in decodeStoreEntries() / import path.
 * 5) Source & behavioral invariants for ColgramMasqueVpnService, MasqueTlsDialer, MasqueH2Engine,
 *    ColgramForegroundService, ColgramDatabase, and colgram_desync.c.
 * 6) Checked IOException handling on malformed network inputs in ColgramWarpMasqueTunnel,
 *    MasqueIdentityStore, and SocksUdpRelay.
 */
public final class ColgramCg57RegressionTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg57RegressionTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        testNativeCrashSignalDisabled();
        testSecurityPolicyRedosAndRedaction();
        testConfigSafeGettersAndWallpaperNullPrefs();
        testSettingsBackupRejectsTypeMismatch();
        testVpnDialerEngineForegroundDbDesyncContracts();
        testMalformedNetworkInputsThrowIoException();
        System.out.println("ColgramCg57RegressionTest PASSED (" + checks + " checks)");
    }

    private static void testNativeCrashSignalDisabled() throws Exception {
        NativeCrashSignal.install(new File("cg57-nonexistent-crash.log"));
        check(!NativeCrashSignal.isInstalled(),
                "NativeCrashSignal.install(file) must leave isInstalled() == false");
        NativeCrashSignal.install(null);
        check(!NativeCrashSignal.isInstalled(),
                "NativeCrashSignal.install(null) must leave isInstalled() == false");

        String src = readText("colgram-core/src/main/java/org/colgram/core/NativeCrashSignal.java");
        check(src.contains("installed = false;"),
                "NativeCrashSignal.java must explicitly keep installed = false");
        check(!src.contains("System.loadLibrary(\"colgramcrash\")"),
                "NativeCrashSignal.java must NOT load legacy libcolgramcrash.so");
    }

    private static void testSecurityPolicyRedosAndRedaction() {
        char[] fill = new char[65_536];
        Arrays.fill(fill, 'a');
        String run64k = new String(fill);

        // Warm up regex engine once, then time 64KB ReDoS-prone alphanumeric inputs.
        ColgramSecurityPolicy.redactSensitiveLogs("warmup");

        long t0 = System.nanoTime();
        String outAlpha = ColgramSecurityPolicy.redactSensitiveLogs(run64k);
        long alphaMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        check(alphaMs < 1_000L, "64KB alphanumeric run must finish in <1000ms, took " + alphaMs + "ms");
        check(run64k.equals(outAlpha), "64KB plain alphanumeric input must pass through unchanged");

        String runWithScheme = "http://" + run64k;
        long t1 = System.nanoTime();
        String outScheme = ColgramSecurityPolicy.redactSensitiveLogs(runWithScheme);
        long schemeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
        check(schemeMs < 1_000L, "64KB http:// run without '@' must finish in <1000ms, took " + schemeMs + "ms");
        check(runWithScheme.equals(outScheme), "64KB http:// run without userinfo must remain unchanged");

        String runWithSchemeAndAt = run64k + " http://user:s3cr3t@host.example/x";
        long t2 = System.nanoTime();
        String outSchemeAt = ColgramSecurityPolicy.redactSensitiveLogs(runWithSchemeAndAt);
        long schemeAtMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2);
        check(schemeAtMs < 1_000L, "64KB run + URI userinfo must finish in <1000ms, took " + schemeAtMs + "ms");
        check(!outSchemeAt.contains("s3cr3t") && outSchemeAt.contains("http://user:<REDACTED_PASS>@host.example/x"),
                "64KB run + URI userinfo must still redact password");

        // Functional redaction checks: URI userinfo, emails, non-loopback IPv4 (keeping loopback).
        String sample = "proxy=http://alice:p4ssw0rd@proxy.example.net:8080/a "
                + "mail=dev.team@example.org peer=8.8.4.4 local=127.0.0.1 any=0.0.0.0";
        String redacted = ColgramSecurityPolicy.redactSensitiveLogs(sample);
        check(!redacted.contains("p4ssw0rd")
                        && redacted.contains("http://alice:<REDACTED_PASS>@proxy.example.net:8080/a"),
                "URI userinfo password must be redacted, got: " + redacted);
        check(!redacted.contains("dev.team@example.org") && redacted.contains("<REDACTED_EMAIL>"),
                "email address must be redacted, got: " + redacted);
        check(!redacted.contains("8.8.4.4") && redacted.contains("peer=<REDACTED_IP>"),
                "non-loopback IPv4 must be redacted, got: " + redacted);
        check(redacted.contains("local=127.0.0.1") && redacted.contains("any=0.0.0.0"),
                "loopback 127.0.0.1 and 0.0.0.0 must be preserved, got: " + redacted);
    }

    private static void testConfigSafeGettersAndWallpaperNullPrefs() throws Exception {
        StrictInMemoryPrefs sp = new StrictInMemoryPrefs();
        sp.putRaw("poison_bool", "not_a_boolean");
        sp.putRaw("poison_int", "not_an_int");
        sp.putRaw("poison_long", Boolean.TRUE);
        sp.putRaw("poison_float", "not_a_float");
        sp.putRaw("poison_string", Integer.valueOf(12345));
        sp.putRaw("poison_set", "not_a_set");

        sp.putRaw("valid_bool", Boolean.TRUE);
        sp.putRaw("valid_int", Integer.valueOf(77));
        sp.putRaw("valid_long", Long.valueOf(9876543210L));
        sp.putRaw("valid_float", Float.valueOf(2.5f));
        sp.putRaw("valid_string", "ok_val");
        sp.putRaw("valid_set", new HashSet<>(Collections.singletonList("elem")));

        // Poisoned keys: recover from ClassCastException, return default, and remove poisoned key.
        check(ColgramConfig.safeGetBoolean(sp, "poison_bool", true),
                "safeGetBoolean must return default on ClassCastException");
        check(!sp.contains("poison_bool"), "safeGetBoolean must remove poisoned key");

        check(ColgramConfig.safeGetInt(sp, "poison_int", 42) == 42,
                "safeGetInt must return default on ClassCastException");
        check(!sp.contains("poison_int"), "safeGetInt must remove poisoned key");

        check(ColgramConfig.safeGetLong(sp, "poison_long", 123L) == 123L,
                "safeGetLong must return default on ClassCastException");
        check(!sp.contains("poison_long"), "safeGetLong must remove poisoned key");

        check(ColgramConfig.safeGetFloat(sp, "poison_float", 3.25f) == 3.25f,
                "safeGetFloat must return default on ClassCastException");
        check(!sp.contains("poison_float"), "safeGetFloat must remove poisoned key");

        check("def_str".equals(ColgramConfig.safeGetString(sp, "poison_string", "def_str")),
                "safeGetString must return default on ClassCastException");
        check(!sp.contains("poison_string"), "safeGetString must remove poisoned key");

        Set<String> defSet = Collections.singleton("fallback");
        check(defSet.equals(ColgramConfig.safeGetStringSet(sp, "poison_set", defSet)),
                "safeGetStringSet must return default on ClassCastException");
        check(!sp.contains("poison_set"), "safeGetStringSet must remove poisoned key");

        // Valid keys: return persisted value and preserve entry.
        check(ColgramConfig.safeGetBoolean(sp, "valid_bool", false) && sp.contains("valid_bool"),
                "safeGetBoolean must preserve valid boolean");
        check(ColgramConfig.safeGetInt(sp, "valid_int", -1) == 77 && sp.contains("valid_int"),
                "safeGetInt must preserve valid int");
        check(ColgramConfig.safeGetLong(sp, "valid_long", -1L) == 9876543210L && sp.contains("valid_long"),
                "safeGetLong must preserve valid long");
        check(ColgramConfig.safeGetFloat(sp, "valid_float", -1f) == 2.5f && sp.contains("valid_float"),
                "safeGetFloat must preserve valid float");
        check("ok_val".equals(ColgramConfig.safeGetString(sp, "valid_string", "")) && sp.contains("valid_string"),
                "safeGetString must preserve valid String");
        check(ColgramConfig.safeGetStringSet(sp, "valid_set", null).contains("elem") && sp.contains("valid_set"),
                "safeGetStringSet must preserve valid StringSet");

        // Null SharedPreferences / null key safety.
        check(ColgramConfig.safeGetBoolean(null, "k", true), "safeGetBoolean(null, ...) must return default");
        check(ColgramConfig.safeGetInt(sp, null, 9) == 9, "safeGetInt(..., null, ...) must return default");
        check(ColgramConfig.safeGetLong(null, "k", 8L) == 8L, "safeGetLong(null, ...) must return default");
        check(ColgramConfig.safeGetFloat(null, "k", 1.5f) == 1.5f, "safeGetFloat(null, ...) must return default");
        check("x".equals(ColgramConfig.safeGetString(null, "k", "x")),
                "safeGetString(null, ...) must return default");

        // Wallpaper setters must NOT throw NPE on null or valid paths when prefs == null,
        // and must persist non-empty paths when prefs != null.
        Field prefsF = ColgramConfig.class.getDeclaredField("prefs");
        Field videoCacheF = ColgramConfig.class.getDeclaredField("chatVideoWallpapersCache");
        Field imageCacheF = ColgramConfig.class.getDeclaredField("chatImageWallpapersCache");
        prefsF.setAccessible(true);
        videoCacheF.setAccessible(true);
        imageCacheF.setAccessible(true);

        SharedPreferences savedPrefs = (SharedPreferences) prefsF.get(null);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<Long, String> videoCache = (ConcurrentHashMap<Long, String>) videoCacheF.get(null);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<Long, String> imageCache = (ConcurrentHashMap<Long, String>) imageCacheF.get(null);
        final long testDialogId = 987654321L;
        try {
            prefsF.set(null, null);
            ColgramConfig.setChatVideoWallpaper(testDialogId, null);
            check("".equals(videoCache.get(testDialogId)),
                    "setChatVideoWallpaper(null) with prefs==null must cache empty string without NPE");
            ColgramConfig.setChatVideoWallpaper(testDialogId, "   ");
            check("".equals(videoCache.get(testDialogId)),
                    "setChatVideoWallpaper(blank) with prefs==null must cache empty string without NPE");
            ColgramConfig.setChatVideoWallpaper(testDialogId, " /tmp/cg57_vid.mp4 ");
            check("/tmp/cg57_vid.mp4".equals(videoCache.get(testDialogId)),
                    "setChatVideoWallpaper(valid) with prefs==null must cache trimmed path without NPE");

            ColgramConfig.setChatImageWallpaper(testDialogId, null);
            check("".equals(imageCache.get(testDialogId)),
                    "setChatImageWallpaper(null) with prefs==null must cache empty string without NPE");
            ColgramConfig.setChatImageWallpaper(testDialogId, "   ");
            check("".equals(imageCache.get(testDialogId)),
                    "setChatImageWallpaper(blank) with prefs==null must cache empty string without NPE");
            ColgramConfig.setChatImageWallpaper(testDialogId, " /tmp/cg57_img.jpg ");
            check("/tmp/cg57_img.jpg".equals(imageCache.get(testDialogId)),
                    "setChatImageWallpaper(valid) with prefs==null must cache trimmed path without NPE");

            // Non-null prefs: verify both save and removal persist cleanly (regression for misplaced brace).
            StrictInMemoryPrefs wpPrefs = new StrictInMemoryPrefs();
            prefsF.set(null, wpPrefs);
            ColgramConfig.setChatVideoWallpaper(testDialogId, " /tmp/saved.mp4 ");
            check("/tmp/saved.mp4".equals(wpPrefs.getString("colgram_video_wp_" + testDialogId, "")),
                    "setChatVideoWallpaper must persist trimmed path to prefs");
            ColgramConfig.setChatVideoWallpaper(testDialogId, null);
            check(!wpPrefs.contains("colgram_video_wp_" + testDialogId),
                    "setChatVideoWallpaper(null) must remove key from prefs");

            ColgramConfig.setChatImageWallpaper(testDialogId, " /tmp/saved.jpg ");
            check("/tmp/saved.jpg".equals(wpPrefs.getString("colgram_img_wp_" + testDialogId, "")),
                    "setChatImageWallpaper must persist trimmed path to prefs");
            ColgramConfig.setChatImageWallpaper(testDialogId, null);
            check(!wpPrefs.contains("colgram_img_wp_" + testDialogId),
                    "setChatImageWallpaper(null) must remove key from prefs");
        } finally {
            prefsF.set(null, savedPrefs);
            videoCache.remove(testDialogId);
            imageCache.remove(testDialogId);
        }
    }

    private static void testSettingsBackupRejectsTypeMismatch() throws Exception {
        check("int".equals(ColgramSettingsBackup.expectedTypeForKey("colgram_design_studio", "accent_color")),
                "expectedTypeForKey(colgram_design_studio, accent_color) must be 'int'");

        // 1) Direct decodeStoreEntries() check via reflection: accent_color as String must be rejected.
        Method decodeMethod = ColgramSettingsBackup.class.getDeclaredMethod(
                "decodeStoreEntries", String.class, Map.class, boolean.class, int[].class);
        decodeMethod.setAccessible(true);

        Map<String, Object> designEntries = new LinkedHashMap<>();
        Map<String, Object> poisonedAccent = new LinkedHashMap<>();
        poisonedAccent.put("type", "string");
        poisonedAccent.put("value", "#FF00FF");
        designEntries.put("accent_color", poisonedAccent);

        Map<String, Object> validTitle = new LinkedHashMap<>();
        validTitle.put("type", "string");
        validTitle.put("value", "SafeTitle");
        designEntries.put("custom_header_title", validTitle);

        int[] skipped = new int[]{0};
        @SuppressWarnings("unchecked")
        Map<String, Object> decoded = (Map<String, Object>) decodeMethod.invoke(
                null, "colgram_design_studio", designEntries, Boolean.FALSE, skipped);
        check(!decoded.containsKey("accent_color"),
                "decodeStoreEntries must reject accent_color when encoded as String");
        check("SafeTitle".equals(decoded.get("custom_header_title")),
                "decodeStoreEntries must preserve valid custom_header_title entry");
        check(skipped[0] == 1, "decodeStoreEntries must increment skipped counter for mismatched type");

        // 2) Full signed v2 backup import path: both schema-level mismatch (accent_color as String)
        //    and live-store type conflict on an unknown key must be skipped with zero poisoned writes.
        String poisonedStores = "{"
                + "\"colgram_design_studio\":{"
                + "\"accent_color\":{\"type\":\"string\",\"value\":\"#FF00FF\"},"
                + "\"custom_header_title\":{\"type\":\"string\",\"value\":\"ColgramOk\"}"
                + "},"
                + "\"colgram_secure_config\":{"
                + "\"anti_delete_enabled\":{\"type\":\"bool\",\"value\":true},"
                + "\"dynamic_custom_counter\":{\"type\":\"string\",\"value\":\"poisoned_string\"}"
                + "}"
                + "}";
        String validSha = ColgramSettingsBackup.sha256Hex(poisonedStores);
        String craftedV2 = "{\"app\":\"Colgram\",\"format\":\"colgram-settings\",\"schema\":2,"
                + "\"exported_at\":1733550000000,\"includes_network_links\":false,\"sha256\":\""
                + validSha + "\",\"stores\":" + poisonedStores + "}";

        Map<String, Map<String, Object>> parsed = ColgramSettingsBackup.parseAndValidateForImport(craftedV2);
        check(!parsed.get("colgram_design_studio").containsKey("accent_color"),
                "parseAndValidateForImport must drop poisoned String accent_color");
        check("ColgramOk".equals(parsed.get("colgram_design_studio").get("custom_header_title")),
                "parseAndValidateForImport must retain valid custom_header_title");

        StrictInMemoryPrefs designPrefs = new StrictInMemoryPrefs();
        designPrefs.putRaw("accent_color", Integer.valueOf(0xFF112233));
        StrictInMemoryPrefs securePrefs = new StrictInMemoryPrefs();
        securePrefs.putRaw("dynamic_custom_counter", Integer.valueOf(7));

        Map<String, SharedPreferences> targetStores = new HashMap<>();
        targetStores.put("colgram_design_studio", designPrefs);
        targetStores.put("colgram_secure_config", securePrefs);

        int restored = ColgramSettingsBackup.applyBackupToPrefsMap(craftedV2, targetStores);
        check(restored == 2, "only the 2 valid entries must be written, got " + restored);
        check(designPrefs.getInt("accent_color", 0) == 0xFF112233,
                "existing int accent_color must NOT be overwritten by String backup entry");
        check("ColgramOk".equals(designPrefs.getString("custom_header_title", "")),
                "valid custom_header_title must be written on import");
        check(securePrefs.getBoolean("anti_delete_enabled", false),
                "valid anti_delete_enabled must be written on import");
        check(securePrefs.getInt("dynamic_custom_counter", -1) == 7,
                "live-store int key must NOT be overwritten by String backup entry");
        check(ColgramSettingsBackup.getLastSkippedCount() == 2,
                "lastSkippedCount must record both schema and live-store rejections, got "
                        + ColgramSettingsBackup.getLastSkippedCount());

        // 3) Source invariant verifying importFromJson uses the exact same validation & live-store type guard.
        String backupSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramSettingsBackup.java");
        String importBlock = sliceBetween(backupSrc,
                "public static int importFromJson(Context context, String json)",
                "static int applyBackupToPrefsMap(");
        check(importBlock.contains("parseAndValidateForImportInternal(json, skipped)"),
                "importFromJson must validate via parseAndValidateForImportInternal");
        check(importBlock.contains("writeMapToEditor(values, editor, existing, skipped)"),
                "importFromJson must pass existing store snapshot into writeMapToEditor");
        check(backupSrc.contains("matchesExistingType(existingVal, v)"),
                "writeMapToEditor must reject live-store type conflicts via matchesExistingType");
    }

    private static void testVpnDialerEngineForegroundDbDesyncContracts() throws Exception {
        // --- ColgramMasqueVpnService.java ---
        String vpnSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java");
        String pingBlock = sliceBetween(vpnSrc,
                "if (ACTION_PING.equals(action))",
                "if (ACTION_STOP.equals(action))");
        int pingFgIdx = pingBlock.indexOf("foregroundSafe(");
        int pingStopFgIdx = pingBlock.indexOf("stopForegroundSafe()");
        int pingStopSelfIdx = pingBlock.indexOf("stopSelf(startId)");
        check(pingFgIdx >= 0 && pingStopFgIdx > pingFgIdx && pingStopSelfIdx > pingStopFgIdx,
                "ACTION_PING early-exit must call foregroundSafe(...) -> stopForegroundSafe() -> stopSelf(startId)");

        check(countOccurrences(vpnSrc, "customPort = (p >= 1 && p <= 65_535) ? p : 443;") >= 2,
                "ColgramMasqueVpnService must clamp customPort to [1, 65_535] in both IPv6 and host:port branches");

        String topoBlock = sliceBetween(vpnSrc,
                "private void onPhysicalTopologyEvent(",
                "private synchronized void scheduleDebouncedNetworkProbe(");
        check(topoBlock.contains("MasqueTlsDialer.setActivePhysicalNetwork(null, 0L)"),
                "onPhysicalTopologyEvent offline branch must clear active physical network");
        check(topoBlock.contains("MasqueTlsDialer.setActivePhysicalNetwork(best, nextHandle)"),
                "onPhysicalTopologyEvent handover branch must update active physical network");

        String raceBlock = sliceBetween(vpnSrc,
                "private org.colgram.core.net.MasqueH2Carrier runV2LegRace(",
                "private org.colgram.core.net.MasqueH2Carrier tryV2SingleLeg(");
        check(raceBlock.contains("catch (Throwable"),
                "runV2LegRace racer runnable must catch Throwable");
        check(raceBlock.contains("setUncaughtExceptionHandler("),
                "runV2LegRace must install setUncaughtExceptionHandler on racer threads");

        // --- MasqueTlsDialer.java (source + behavioral port clamp check) ---
        String dialerSrc = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueTlsDialer.java");
        check(dialerSrc.contains("int effectivePort = (port >= 1 && port <= 65_535) ? port : 443;"),
                "MasqueTlsDialer must clamp effectivePort to [1, 65_535]");
        String sniBlock = sliceBetween(dialerSrc, "boolean omitSni =", "configureTls13Preferred(ssl);");
        check(sniBlock.contains("String createHost;")
                        && sniBlock.contains("if (omitSni)")
                        && sniBlock.contains("raw.getInetAddress()")
                        && sniBlock.contains("cleanEdge")
                        && sniBlock.contains("sf.createSocket(transport, createHost, effectivePort, true)"),
                "MasqueTlsDialer must pass non-null createHost under NO_SNI");
        check(dialerSrc.contains("configureSniAndAlpn(ssl, omitSni ? null : EDGE_SNI, new String[]{\"h2\"});"),
                "MasqueTlsDialer must still suppress SNI extension via configureSniAndAlpn when omitSni=true");

        PrivateKey dummyKey = new PrivateKey() {
            private static final long serialVersionUID = 1L;
            @Override public String getAlgorithm() { return "EC"; }
            @Override public String getFormat() { return "PKCS#8"; }
            @Override public byte[] getEncoded() { return new byte[]{1, 2, 3, 4}; }
        };
        MasqueIdentityStore.Identity dummyId = new MasqueIdentityStore.Identity(
                dummyKey, new byte[]{1, 2, 3}, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", 0xAC100002, null);
        for (int badPort : new int[]{-1, 0, 65_536, 99_999}) {
            IOException err = expectIoException(() -> MasqueTlsDialer.dialEdge(
                    "127.0.0.1", badPort, dummyId, MasqueTlsDialer.TlsMode.NO_SNI,
                    500, null, new AtomicBoolean(true)),
                    "MasqueTlsDialer.dialEdge bad port " + badPort);
            check(err.getMessage() != null && err.getMessage().contains("edge=127.0.0.1:443"),
                    "MasqueTlsDialer must clamp out-of-range port " + badPort + " to 443, got: " + err.getMessage());
        }
        IOException validPortErr = expectIoException(() -> MasqueTlsDialer.dialEdge(
                "127.0.0.1", 8443, dummyId, MasqueTlsDialer.TlsMode.NO_SNI,
                500, null, new AtomicBoolean(true)),
                "MasqueTlsDialer.dialEdge valid port 8443");
        check(validPortErr.getMessage() != null && validPortErr.getMessage().contains("edge=127.0.0.1:8443"),
                "MasqueTlsDialer must keep valid port 8443, got: " + validPortErr.getMessage());

        // --- MasqueH2Engine.java (source + behavioral UEH check) ---
        String h2Src = readText("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java");
        String acceptStartBlock = sliceBetween(h2Src, "\"masque-h2-accept\"", "this.acceptThread = accept;");
        check(acceptStartBlock.contains("setUncaughtExceptionHandler("),
                "MasqueH2Engine accept thread must install setUncaughtExceptionHandler");
        String factoryBlock = sliceBetween(h2Src, "private static ThreadFactory daemonFactory(", "private static final class DialLeg");
        check(factoryBlock.contains("setUncaughtExceptionHandler("),
                "MasqueH2Engine.daemonFactory must install setUncaughtExceptionHandler");
        check(sliceBetween(h2Src, "private void runDialTask(", "private List<DialLeg> buildPhase1Legs(")
                        .contains("catch (Throwable"),
                "MasqueH2Engine.runDialTask must catch Throwable");
        check(sliceBetween(h2Src, "private MasqueH2Carrier raceDialLegs(", "private MasqueH2Carrier trySingleEdgeMode(")
                        .contains("catch (Throwable"),
                "MasqueH2Engine.raceDialLegs worker must catch Throwable");
        check(sliceBetween(h2Src, "private void runAcceptLoop(", "private void handleSocksClient(")
                        .contains("catch (Throwable"),
                "MasqueH2Engine.runAcceptLoop must catch Throwable");
        check(sliceBetween(h2Src, "private void onTimerTick(", "private void wakeTimerFast(")
                        .contains("catch (Throwable"),
                "MasqueH2Engine.onTimerTick must catch Throwable");

        Method daemonFactoryM = MasqueH2Engine.class.getDeclaredMethod("daemonFactory", String.class);
        daemonFactoryM.setAccessible(true);
        ThreadFactory tf = (ThreadFactory) daemonFactoryM.invoke(null, "cg57-probe");
        Thread probeThread = tf.newThread(() -> {});
        check(probeThread.isDaemon(), "MasqueH2Engine.daemonFactory thread must be daemon");
        check(probeThread.getUncaughtExceptionHandler() != null,
                "MasqueH2Engine.daemonFactory thread must have an UncaughtExceptionHandler");

        // --- ColgramForegroundService.java ---
        String fgSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramForegroundService.java");
        String stopFgBlock = sliceBetween(fgSrc,
                "private void stopAndRemoveForeground(",
                "public static void syncNotificationPolicy(");
        check(stopFgBlock.contains("Looper.getMainLooper()")
                        && stopFgBlock.contains("Looper.myLooper() != mainLooper")
                        && stopFgBlock.contains("stopAndRemoveForegroundOnMain(startId)"),
                "ColgramForegroundService.stopAndRemoveForeground must dispatch onto main thread");
        check(stopFgBlock.contains("if (serviceDestroyed)")
                        && stopFgBlock.contains("if (shouldPinNotificationNow(app))")
                        && stopFgBlock.contains("latestStartId > startId")
                        && stopFgBlock.contains("int effectiveStartId = startId > 0 ? startId : latestStartId;")
                        && stopFgBlock.contains("stopSelf(effectiveStartId)"),
                "stopAndRemoveForegroundOnMain must re-check state and call stopSelf(effectiveStartId)");

        // --- ColgramDatabase.java ---
        check(ColgramDatabase.LIFECYCLE_LOCK != null,
                "ColgramDatabase.LIFECYCLE_LOCK must be non-null");
        String dbSrc = readText("colgram-core/src/main/java/org/colgram/core/ColgramDatabase.java");
        check(dbSrc.contains("PRAGMA mmap_size=0") && !dbSrc.contains("PRAGMA mmap_size=16777216"),
                "ColgramDatabase must set PRAGMA mmap_size=0 (never 16777216)");
        check(dbSrc.contains("public static final Object LIFECYCLE_LOCK")
                        && dbSrc.contains("public static void closeAndResetInstanceForReplace()"),
                "ColgramDatabase must expose LIFECYCLE_LOCK and closeAndResetInstanceForReplace()");
        check(dbSrc.contains("public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion)"),
                "ColgramDatabase must override onDowngrade(SQLiteDatabase, int, int)");

        // --- colgram_desync.c ---
        String cSrc = readText("colgram-core/src/main/cpp/colgram_desync.c");
        check(cSrc.contains("#include <android/api-level.h>"),
                "colgram_desync.c must include <android/api-level.h>");
        int memfdCalls = 0;
        int searchFrom = 0;
        while (true) {
            int idx = cSrc.indexOf("syscall(__NR_memfd_create", searchFrom);
            if (idx < 0) break;
            memfdCalls++;
            String window = cSrc.substring(Math.max(0, idx - 180), idx);
            check(window.contains("android_get_device_api_level() >= 30"),
                    "memfd_create call #" + memfdCalls + " must be guarded by android_get_device_api_level() >= 30");
            searchFrom = idx + 1;
        }
        check(memfdCalls == 2, "colgram_desync.c must have 2 guarded memfd_create call sites, found " + memfdCalls);
        check(cSrc.contains("static int write_all_fd("),
                "colgram_desync.c must define write_all_fd helper");
        check(countOccurrences(cSrc, "write_all_fd(") >= 4,
                "colgram_desync.c must use write_all_fd across send_fake_with_ttl and nativeSelfTest");
        check(!cSrc.contains("ftruncate("),
                "colgram_desync.c must NOT use sparse ftruncate() before mmap()");
    }

    private static void testMalformedNetworkInputsThrowIoException() throws Exception {
        // 1) ColgramWarpMasqueTunnel.readHttp1ResponseBody(InputStream)
        Method warpReadHttp = ColgramWarpMasqueTunnel.class.getDeclaredMethod(
                "readHttp1ResponseBody", InputStream.class);
        warpReadHttp.setAccessible(true);

        String[] badWarpChunks = new String[]{
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nZZZZ\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-5\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n50000\r\n"
        };
        for (int i = 0; i < badWarpChunks.length; i++) {
            final byte[] raw = badWarpChunks[i].getBytes(StandardCharsets.US_ASCII);
            expectReflectedIoException(
                    () -> warpReadHttp.invoke(null, new ByteArrayInputStream(raw)),
                    "ColgramWarpMasqueTunnel malformed chunk case #" + i);
        }
        String warpOk = (String) warpReadHttp.invoke(null, new ByteArrayInputStream(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII)));
        check("hello".equals(warpOk), "ColgramWarpMasqueTunnel valid chunked body must decode to 'hello'");

        // 2) MasqueIdentityStore.readHttp1ResponseBody(String, InputStream)
        Method idReadHttp = MasqueIdentityStore.class.getDeclaredMethod(
                "readHttp1ResponseBody", String.class, InputStream.class);
        idReadHttp.setAccessible(true);

        String[] badIdChunks = new String[]{
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nNOTHEX\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1000000\r\n"
        };
        for (int i = 0; i < badIdChunks.length; i++) {
            final byte[] raw = badIdChunks[i].getBytes(StandardCharsets.US_ASCII);
            expectReflectedIoException(
                    () -> idReadHttp.invoke(null, "test", new ByteArrayInputStream(raw)),
                    "MasqueIdentityStore malformed chunk case #" + i);
        }
        String idOk = (String) idReadHttp.invoke(null, "test", new ByteArrayInputStream(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nworld\r\n0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII)));
        check("world".equals(idOk), "MasqueIdentityStore valid chunked body must decode to 'world'");

        // 3) SocksUdpRelay.sendTo(...) with malformed bound address/port
        Constructor<SocksUdpRelay> relayCtor = SocksUdpRelay.class.getDeclaredConstructor(
                Socket.class, DatagramSocket.class, DataInputStream.class, OutputStream.class, String.class);
        relayCtor.setAccessible(true);

        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        byte[] payload = new byte[]{1, 2, 3, 4};
        String[] badBounds = new String[]{
                null,
                "no-colon-at-all",
                ":443",
                "127.0.0.1:",
                "127.0.0.1:notaport",
                "127.0.0.1:0",
                "127.0.0.1:-1",
                "127.0.0.1:65536"
        };
        for (String bound : badBounds) {
            SocksUdpRelay relay = relayCtor.newInstance(null, null, null, null, bound);
            expectIoException(
                    () -> relay.sendTo(payload, 0, payload.length, loopback, 53),
                    "SocksUdpRelay malformed bound=" + bound);
        }
    }

    private static String readText(String relPath) throws IOException {
        return Files.readString(Paths.get(relPath), StandardCharsets.UTF_8);
    }

    private static String sliceBetween(String src, String startMarker, String endMarker) {
        int s = src.indexOf(startMarker);
        check(s >= 0, "start marker not found: " + startMarker);
        int e = src.indexOf(endMarker, s + startMarker.length());
        check(e > s, "end marker not found after '" + startMarker + "': " + endMarker);
        return src.substring(s, e);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static IOException expectIoException(ThrowingRunnable action, String label) {
        try {
            action.run();
        } catch (IOException expected) {
            checks++;
            return expected;
        } catch (Throwable other) {
            throw new AssertionError("ColgramCg57RegressionTest FAIL: " + label
                    + " threw " + other.getClass().getName() + " instead of IOException: " + other.getMessage(), other);
        }
        throw new AssertionError("ColgramCg57RegressionTest FAIL: " + label + " did not throw IOException");
    }

    private static IOException expectReflectedIoException(ThrowingRunnable action, String label) {
        try {
            action.run();
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof IOException) {
                checks++;
                return (IOException) cause;
            }
            throw new AssertionError("ColgramCg57RegressionTest FAIL: " + label
                    + " threw " + (cause != null ? cause.getClass().getName() : "null")
                    + " instead of IOException", cause);
        } catch (Throwable other) {
            throw new AssertionError("ColgramCg57RegressionTest FAIL: " + label
                    + " threw unexpected " + other.getClass().getName(), other);
        }
        throw new AssertionError("ColgramCg57RegressionTest FAIL: " + label + " did not throw IOException");
    }

    /** Strict Android-like SharedPreferences that throws ClassCastException on wrong-type reads. */
    private static final class StrictInMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> data = new HashMap<>();

        void putRaw(String key, Object value) {
            data.put(key, value);
        }

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }

        @Override public String getString(String key, String defValue) {
            if (!data.containsKey(key)) return defValue;
            return (String) data.get(key);
        }

        @Override @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String key, Set<String> defValues) {
            if (!data.containsKey(key)) return defValues;
            Object v = data.get(key);
            if (v == null) return defValues;
            return (Set<String>) v;
        }

        @Override public int getInt(String key, int defValue) {
            if (!data.containsKey(key)) return defValue;
            return ((Integer) data.get(key)).intValue();
        }

        @Override public long getLong(String key, long defValue) {
            if (!data.containsKey(key)) return defValue;
            return ((Long) data.get(key)).longValue();
        }

        @Override public float getFloat(String key, float defValue) {
            if (!data.containsKey(key)) return defValue;
            return ((Float) data.get(key)).floatValue();
        }

        @Override public boolean getBoolean(String key, boolean defValue) {
            if (!data.containsKey(key)) return defValue;
            return ((Boolean) data.get(key)).booleanValue();
        }

        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private final Set<String> removals = new HashSet<>();
                private boolean clearAll = false;

                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); return this; }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                @Override public Editor remove(String k) { removals.add(k); return this; }
                @Override public Editor clear() { clearAll = true; return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (clearAll) data.clear();
                    for (String k : removals) data.remove(k);
                    data.putAll(staged);
                }
            };
        }
    }
}
