package org.colgram.core;

import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM verification suite for CG20 Workstream B:
 *   1. ColgramUpdatePolicy semver / .6 / -colgram.local build comparison + edition asset & SHA matching
 *   2. ColgramShieldConfig & ColgramConfig v6 512 MB cap migration preserving explicit uncapped opt-ins
 *   3. ColgramStorageCapEnforcer colgram_ota protection, depth-10 traversal, voice/AI breakdown, BG grace
 *   4. Real TCP socket ColgramHttp.openConnectedBinaryStream cross-host 302 redirect + Range resume
 */
public final class ColgramCg20StorageUpdaterTest {

    private static final long MB = 1024L * 1024L;
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg20StorageUpdaterTest FAILED [" + checks + "]: " + msg);
        }
    }

    private static final class MemorySharedPreferences implements SharedPreferences {
        final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String k, String d) {
            Object v = data.get(k);
            return v instanceof String ? (String) v : d;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String k, Set<String> d) {
            Object v = data.get(k);
            return v instanceof Set ? (Set<String>) v : d;
        }
        @Override public int getInt(String k, int d) {
            Object v = data.get(k);
            return v instanceof Number ? ((Number) v).intValue() : d;
        }
        @Override public long getLong(String k, long d) {
            Object v = data.get(k);
            return v instanceof Number ? ((Number) v).longValue() : d;
        }
        @Override public float getFloat(String k, float d) {
            Object v = data.get(k);
            return v instanceof Number ? ((Number) v).floatValue() : d;
        }
        @Override public boolean getBoolean(String k, boolean d) {
            Object v = data.get(k);
            return v instanceof Boolean ? (Boolean) v : d;
        }
        @Override public boolean contains(String k) { return data.containsKey(k); }
        @Override public Editor edit() {
            return new Editor() {
                final Map<String, Object> staged = new HashMap<>();
                final Set<String> removed = new HashSet<>();
                boolean cleared = false;

                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { staged.put(k, v); return this; }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                @Override public Editor remove(String k) { removed.add(k); return this; }
                @Override public Editor clear() { cleared = true; return this; }
                @Override public boolean commit() { apply(); return true; }
                @Override public void apply() {
                    if (cleared) data.clear();
                    for (String rk : removed) data.remove(rk);
                    data.putAll(staged);
                }
            };
        }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    }

    private static File writeFile(File f, int sizeBytes, long mtimeMs) throws Exception {
        if (f.getParentFile() != null && !f.getParentFile().exists()) {
            f.getParentFile().mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            byte[] buf = new byte[Math.min(Math.max(sizeBytes, 1), 32768)];
            for (int i = 0; i < buf.length; i++) buf[i] = (byte) ((i * 17 + 3) & 0xFF);
            int rem = sizeBytes;
            while (rem > 0) {
                int c = Math.min(rem, buf.length);
                fos.write(buf, 0, c);
                rem -= c;
            }
        }
        if (mtimeMs > 0L) {
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(mtimeMs);
        }
        return f;
    }

    private static void testUpdatePolicySemverAndLocalSuffix() {
        // Bug fix: bare "12.10.6" and "12.10.6-colgram.local" must compare as build 0, NOT trailing .6!
        check(ColgramUpdatePolicy.isNewerTag("v12.10.6-ci217", "12.10.6"),
                "CI release v12.10.6-ci217 must be newer than bare 12.10.6");
        check(ColgramUpdatePolicy.isNewerTag("v12.10.6-ci217", "12.10.6-colgram.local"),
                "CI release v12.10.6-ci217 must be newer than 12.10.6-colgram.local");
        check(!ColgramUpdatePolicy.isNewerTag("v12.10.6-ci217", "12.10.6-colgram.ci217"),
                "Equal CI build ci217 must not re-prompt");
        check(!ColgramUpdatePolicy.isNewerTag("v12.10.6", "12.10.6"),
                "Bare v12.10.6 must not be newer than bare 12.10.6");
        check(!ColgramUpdatePolicy.isNewerTag("12.10.6-colgram.local", "v12.10.6"),
                "Local suffix must not beat bare release at same semver");
        // Preserve L10 regression lock: timestamped local builds must not downgrade
        check(!ColgramUpdatePolicy.isNewerTag("colgram-12.10.6-10", "12.10.6-colgram.20261118-1300"),
                "Timestamped local dev build must not downgrade to build 10");
        check(ColgramUpdatePolicy.isNewerTag("colgram-12.11.0-1", "12.10.6-colgram.20261118-1300"),
                "Higher semver 12.11.0 must beat timestamped 12.10.6");

        List<ColgramUpdatePolicy.ApkAsset> assets = Arrays.asList(
                new ColgramUpdatePolicy.ApkAsset("Colgram-12.10.6.apk", "https://example.invalid/Colgram-12.10.6.apk"),
                new ColgramUpdatePolicy.ApkAsset("Colgram-12.10.6-Koliti.apk", "https://example.invalid/Colgram-12.10.6-Koliti.apk")
        );
        ColgramUpdatePolicy.ApkAsset kolitiPick = ColgramUpdatePolicy.pickBestApkAsset(
                assets, new String[]{"arm64-v8a", "x86_64"}, true);
        check(kolitiPick != null && "Colgram-12.10.6-Koliti.apk".equals(kolitiPick.name),
                "Koliti edition must pick Koliti asset");
        ColgramUpdatePolicy.ApkAsset mainPick = ColgramUpdatePolicy.pickBestApkAsset(
                assets, new String[]{"arm64-v8a", "armeabi-v7a"}, false);
        check(mainPick != null && "Colgram-12.10.6.apk".equals(mainPick.name),
                "Main edition must pick Main asset");
    }

    private static void testShieldConfigV6Migration() {
        // Case 1: Legacy upgrader above CG30 default (2048 MB > 1536 MB) with v5=true -> migrates cleanly to 1536 MB!
        ColgramConfig.resetForTest();
        ColgramShieldConfig.resetForTest();
        MemorySharedPreferences spUpgrade = new MemorySharedPreferences();
        spUpgrade.data.put("colgram_shield_singular_v5_migrated", true);
        spUpgrade.data.put("storage_cap_enabled", true);
        spUpgrade.data.put("storage_hard_cap_mb", 2048);
        ColgramShieldConfig.initForTest(spUpgrade);
        check(ColgramShieldConfig.getStorageHardCapMb() == 1536,
                "Legacy 2048 MB over-default cap must migrate down to 1536 MB on v6, got=" + ColgramShieldConfig.getStorageHardCapMb());
        check(ColgramShieldConfig.isStorageCapEnabled(),
                "Storage cap must remain enabled after v6 migration");
        check(ColgramShieldConfig.consumeNeedsInitialSingularVacuum(),
                "v6 migration from 2048->1536 must flag initial singular vacuum");

        // Case 2: Subsequent explicit 2048 MB choice after v6 is migrated -> preserved!
        spUpgrade.data.put("storage_hard_cap_mb", 2048);
        ColgramShieldConfig.initForTest(spUpgrade);
        check(ColgramShieldConfig.getStorageHardCapMb() == 2048,
                "Post-v6 user choice 2048 MB must be preserved");
    }

    private static void testStorageCapOtaProtectionAndBreakdown() throws Exception {
        File tmpRoot = Files.createTempDirectory("colgram_cg20_stor_test").toFile();
        ColgramStorageIndex.resetForTest();
        ColgramStorageIndex.init(tmpRoot);

        long now = System.currentTimeMillis();
        long old26h = now - 26L * 3600_000L;

        File downloads = new File(tmpRoot, "Download");
        File otaPart = writeFile(new File(downloads, "colgram_ota/Colgram-12.10.6-Koliti.apk.part"), 1024 * 1024, old26h);
        File otaApk = writeFile(new File(downloads, "colgram_ota/Colgram-12.10.6-Koliti.apk"), 1024 * 1024, old26h);
        File deepCache = writeFile(new File(tmpRoot, "cache/a/b/c/d/e/f/g/h/deep.bin"), 2 * 1024 * 1024, old26h);
        File ttsEngine = writeFile(new File(tmpRoot, "koliti_tts_engine/v2/voice.onnx"), 3 * 1024 * 1024, old26h);
        File asrEngine = writeFile(new File(tmpRoot, "koliti_asr_engine/v1/encoder.onnx"), 2 * 1024 * 1024, old26h);

        check(ColgramStorageCapEnforcer.isProtectedFile(otaPart, Collections.emptySet(), now, false),
                "colgram_ota/*.apk.part must be protected from Phase C LRU cache eviction");
        check(ColgramStorageCapEnforcer.isProtectedFile(otaApk, Collections.emptySet(), now, false),
                "colgram_ota/*.apk must be protected from Phase C LRU cache eviction");
        check(ColgramStorageCapEnforcer.BG_OVERCAP_YOUNG_GRACE_MS == 15_000L,
                "Background over-cap grace must be 15s");
        check(ColgramStorageCapEnforcer.YOUNG_FILE_GRACE_MS == 5L * 60L * 1000L,
                "Default enforceCapSync young grace must stay 5 min");

        ColgramStorageCapEnforcer.DiskBreakdown bd = ColgramStorageCapEnforcer.computeDiskBreakdown(
                Collections.singletonList(new File(tmpRoot, "cache")), tmpRoot, null, null);
        check(bd.aiModelsBytes >= 5L * MB,
                "DiskBreakdown must account koliti_tts_engine + koliti_asr_engine inside aiModelsBytes, got=" + bd.aiModelsBytes);
        check(bd.cacheStickersStoriesBytes >= 2L * MB,
                "DiskBreakdown must descend to depth >7 (depth 10 limit), got=" + bd.cacheStickersStoriesBytes);

        // Enforce tight 512 KB cap on deepCache + downloads: deepCache evicted, ota files intact!
        ColgramStorageCapEnforcer.enforceCapSync(
                Arrays.asList(new File(tmpRoot, "cache"), downloads),
                tmpRoot, null, 512 * 1024L, Collections.emptySet(), null, false, false, true, now);
        check(!deepCache.exists(), "Depth-9 cache blob must be evicted when cap exceeded");
        check(otaPart.exists() && otaApk.exists(), "colgram_ota files must survive Phase C cap eviction");

        ColgramStorageIndex.resetForTest();
    }

    private static void testHttpConnectedBinaryStreamRedirectAndRange() throws Exception {
        ColgramConfig.resetForTest();

        final AtomicReference<String> receivedRange = new AtomicReference<>("");
        final byte[] fullPayload = "HelloWorld!".getBytes(StandardCharsets.UTF_8);

        try (ServerSocket ssB = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             ServerSocket ssA = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            final int portA = ssA.getLocalPort();
            final int portB = ssB.getLocalPort();

            Thread tA = new Thread(() -> {
                try (Socket client = ssA.accept()) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = r.readLine()) != null && !line.isEmpty()) {}
                    String resp = "HTTP/1.1 302 Found\r\n"
                            + "Location: http://127.0.0.1:" + portB + "/objects/app.apk\r\n"
                            + "Content-Length: 0\r\nConnection: close\r\n\r\n";
                    OutputStream os = client.getOutputStream();
                    os.write(resp.getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                } catch (Throwable ignored) {}
            }, "test-http-redirect-a");
            tA.setDaemon(true);
            tA.start();

            Thread tB = new Thread(() -> {
                try (Socket client = ssB.accept()) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    while ((line = r.readLine()) != null && !line.isEmpty()) {
                        int colon = line.indexOf(':');
                        if (colon > 0 && "range".equalsIgnoreCase(line.substring(0, colon).trim())) {
                            receivedRange.set(line.substring(colon + 1).trim());
                        }
                    }
                    byte[] slice = Arrays.copyOfRange(fullPayload, 5, fullPayload.length);
                    String hdr = "HTTP/1.1 206 Partial Content\r\n"
                            + "Content-Range: bytes 5-" + (fullPayload.length - 1) + "/" + fullPayload.length + "\r\n"
                            + "Content-Length: " + slice.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    OutputStream os = client.getOutputStream();
                    os.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    os.write(slice);
                    os.flush();
                } catch (Throwable ignored) {}
            }, "test-http-target-b");
            tB.setDaemon(true);
            tB.start();

            // Verify 4-arg openBinaryStream returns unconnected connection with caller timeouts & followRedirects=false
            HttpURLConnection rawConn = ColgramHttp.openBinaryStream(
                    "http://127.0.0.1:" + portA + "/release.apk", 4321, 5432, true);
            check(rawConn.getConnectTimeout() == 4321,
                    "openBinaryStream must preserve caller connectTimeoutMs");
            check(rawConn.getReadTimeout() == 5432,
                    "openBinaryStream must preserve caller readTimeoutMs");
            check(!rawConn.getInstanceFollowRedirects(),
                    "openBinaryStream must disable platform auto-redirects so cross-host re-pinning works");

            // Verify openConnectedBinaryStream resolves 302 cross-host hop and preserves Range header
            HttpURLConnection conn = ColgramHttp.openConnectedBinaryStream(
                    "http://127.0.0.1:" + portA + "/release.apk", 5000, 5000, true, "bytes=5-");
            try {
                int code = conn.getResponseCode();
                check(code == 206, "Expected HTTP 206 after redirect+Range, got=" + code);
                check("bytes=5-".equals(receivedRange.get()),
                        "Redirect target must receive Range: bytes=5-, got=" + receivedRange.get());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[128];
                int n;
                try (InputStream is = conn.getInputStream()) {
                    while ((n = is.read(buf)) != -1) out.write(buf, 0, n);
                }
                String body = new String(out.toByteArray(), StandardCharsets.UTF_8);
                check("World!".equals(body), "Expected resumed payload 'World!', got='" + body + "'");
            } finally {
                conn.disconnect();
            }
        }
    }

    private static void testPendingInstallClearBeforeDispatchContract() {
        MemorySharedPreferences sp = new MemorySharedPreferences();
        sp.edit()
                .putString("pending_install_apk_path", "/sdcard/Android/data/org.colgram/files/Download/colgram_ota/update.apk")
                .putString("pending_install_sha256", "0123456789abcdef")
                .putLong("pending_install_ts", System.currentTimeMillis())
                .apply();

        // Permission missing -> must preserve pending keys so LaunchActivity.onResume can resume after grant
        boolean dispatchBlocked = ColgramUpdater.preparePendingInstallDispatch(sp, false);
        check(!dispatchBlocked, "Pending install dispatch must return false when install permission missing");
        check("/sdcard/Android/data/org.colgram/files/Download/colgram_ota/update.apk".equals(
                sp.getString("pending_install_apk_path", "")),
                "Pending APK path must be preserved across ACTION_MANAGE_UNKNOWN_APP_SOURCES redirect");
        check(sp.contains("pending_install_sha256"),
                "Pending APK sha256 must be preserved across permission redirect");

        // Permission granted -> must clear pending keys immediately before launching PackageInstaller
        boolean dispatchAllowed = ColgramUpdater.preparePendingInstallDispatch(sp, true);
        check(dispatchAllowed, "Pending install dispatch must return true when permission granted");
        check(!sp.contains("pending_install_apk_path"),
                "Pending APK path must be cleared before launching PackageInstaller to prevent double loop");
        check(!sp.contains("pending_install_sha256"), "Pending APK sha256 must be cleared");
        check(!sp.contains("pending_install_ts"), "Pending APK timestamp must be cleared");
    }

    public static void main(String[] args) throws Exception {
        testUpdatePolicySemverAndLocalSuffix();
        testShieldConfigV6Migration();
        testStorageCapOtaProtectionAndBreakdown();
        testHttpConnectedBinaryStreamRedirectAndRange();
        testPendingInstallClearBeforeDispatchContract();
        System.out.println("ColgramCg20StorageUpdaterTest: " + checks + " checks PASS");
    }
}
