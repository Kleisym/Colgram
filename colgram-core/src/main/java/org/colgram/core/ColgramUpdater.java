package org.colgram.core;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ColgramUpdater — In-app OTA & upstream Telegram update checker.
 * Checks GitHub Releases via ColgramHttp (with proxy/relay support), verifies semantic versions,
 * ABI/edition-matching APKs, and per-asset SHA-256 digests, downloads resumably strictly through
 * ColgramHttp bypass routes into {@code colgram_ota}, and launches PackageInstaller cleanly.
 */
public class ColgramUpdater {

    private static final String UPSTREAM_REPO = "DrKLO/Telegram";
    private static final String PREFS_NAME = "colgram_updater_prefs";
    private static final String KEY_PENDING_APK_PATH = "pending_install_apk_path";
    private static final String KEY_PENDING_APK_SHA256 = "pending_install_sha256";
    private static final String KEY_PENDING_APK_TS = "pending_install_ts";
    private static final String OTA_DIR_NAME = "colgram_ota";
    private static final String OTA_CHANNEL_ID = "colgram_ota_updates";
    private static final int OTA_NOTIFICATION_ID = 49107;
    private static final int MAX_OTA_ATTEMPTS = 5;
    private static final int BUFFER_BYTES = 65536;
    private static final long PENDING_INSTALL_MAX_AGE_MS = 15L * 60_000L;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor();
    private static volatile Handler mainHandler;

    private static void postToMain(Runnable r) {
        if (r == null) return;
        try {
            Handler h = mainHandler;
            if (h == null) {
                Looper lp = Looper.getMainLooper();
                if (lp != null) {
                    h = new Handler(lp);
                    mainHandler = h;
                }
            }
            if (h != null) {
                h.post(r);
                return;
            }
        } catch (Throwable ignored) {}
        r.run();
    }
    private static final Map<String, String> EXPECTED_SHA256_BY_URL = new ConcurrentHashMap<>();
    private static final AtomicBoolean DOWNLOAD_ACTIVE = new AtomicBoolean(false);
    private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean(false);
    private static final AtomicBoolean PENDING_INSTALL_VERIFYING = new AtomicBoolean(false);
    private static volatile DownloadProgressListener activeProgressListener;
    private static volatile PendingUpdate pendingUpdate;

    public static final class PendingUpdate {
        public final String version;
        public final String releaseNotes;
        public final String downloadUrl;
        public final String expectedSha256;

        public PendingUpdate(String version, String releaseNotes, String downloadUrl, String expectedSha256) {
            this.version = version;
            this.releaseNotes = releaseNotes == null ? "" : releaseNotes;
            this.downloadUrl = downloadUrl;
            this.expectedSha256 = expectedSha256;
        }
    }

    public interface UpdateCheckCallback {
        void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl);
        void onUpToDate();
        void onError(String error);
    }

    public interface UpstreamCheckCallback {
        void onResult(String latestUpstreamTag, boolean newerThanBase, String error);
    }

    public interface DownloadProgressListener {
        void onProgress(int percent, long downloadedBytes, long totalBytes, String statusText);
        void onComplete(boolean success, File apkFile, String message);
    }

    public static PendingUpdate getPendingUpdate() {
        return pendingUpdate;
    }

    public static PendingUpdate consumePendingUpdate() {
        PendingUpdate current = pendingUpdate;
        pendingUpdate = null;
        return current;
    }

    public static boolean isDownloadActive() {
        return DOWNLOAD_ACTIVE.get();
    }

    public static void cancelActiveDownload() {
        CANCEL_REQUESTED.set(true);
    }

    public static void attachProgressListener(DownloadProgressListener listener) {
        activeProgressListener = listener;
    }

    /** Checks updates only when auto-update is enabled in ColgramConfig. */
    public static void checkForUpdatesIfEnabled(final String currentVersion, final UpdateCheckCallback callback) {
        if (!ColgramConfig.isAutoUpdateEnabled()) {
            if (callback != null) {
                postToMain(callback::onUpToDate);
            }
            return;
        }
        checkForUpdates(currentVersion, callback);
    }

    /** Checks if a new Colgram release exists on GitHub. */
    public static void checkForUpdates(final String currentVersion, final UpdateCheckCallback callback) {
        if (callback == null) return;
        executor.execute(() -> {
            try {
                String repo = ColgramConfig.getUpdateRepo();
                JSONObject release = null;
                int lastHttpCode = 0;
                try {
                    ColgramHttp.Response resp = ColgramHttp.get(
                            "https://api.github.com/repos/" + repo + "/releases/latest");
                    lastHttpCode = resp.code;
                    if (resp.code == 200 && resp.body != null) {
                        JSONObject cand = new JSONObject(resp.body);
                        if (hasMatchingEditionApkAsset(cand.optJSONArray("assets"))) {
                            release = cand;
                        }
                    }
                } catch (Throwable ignored) {}
                if (release == null) {
                    try {
                        ColgramHttp.Response listResp = ColgramHttp.get(
                                "https://api.github.com/repos/" + repo + "/releases?per_page=10");
                        lastHttpCode = listResp.code;
                        if (listResp.code == 200 && listResp.body != null) {
                            JSONArray arr = new JSONArray(listResp.body);
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject cand = arr.optJSONObject(i);
                                if (cand == null) continue;
                                JSONArray assets = cand.optJSONArray("assets");
                                if (assets != null && hasMatchingEditionApkAsset(assets)) {
                                    release = cand;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                if (release == null) {
                    // Fallback to GitHub releases.atom (no 60 req/hr api.github.com rate limit; works via DPI bypass without VPN)
                    try {
                        ColgramHttp.Response atomResp = ColgramHttp.get(
                                "https://github.com/" + repo + "/releases.atom");
                        if (atomResp.code >= 200 && atomResp.code < 300 && atomResp.body != null) {
                            List<ColgramUpdatePolicy.AtomReleaseEntry> entries =
                                    ColgramUpdatePolicy.parseGithubAtomEntries(atomResp.body);
                            for (ColgramUpdatePolicy.AtomReleaseEntry entry : entries) {
                                if (!ColgramUpdatePolicy.isColgramAppReleaseTag(entry.tag)) continue;
                                String apkName = ColgramUpdatePolicy.expectedReleaseApkName(
                                        entry.tag, ColgramBuildFlags.KOLITI_ENABLED);
                                String apkUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(
                                        repo, entry.tag, apkName);
                                if (apkUrl.isEmpty()) continue;
                                if (isNewerTag(entry.tag, currentVersion)) {
                                    String shaUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(
                                            repo, entry.tag, apkName + ".sha256");
                                    String expectedSha = resolveExpectedSha256(shaUrl, "", apkName);
                                    if (expectedSha == null) {
                                        String sumsUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(
                                                repo, entry.tag, "SHA256SUMS.txt");
                                        expectedSha = resolveExpectedSha256(sumsUrl, "", apkName);
                                    }
                                    if (expectedSha != null) {
                                        EXPECTED_SHA256_BY_URL.put(apkUrl, expectedSha);
                                    }
                                    pendingUpdate = new PendingUpdate(entry.tag, entry.title, apkUrl, expectedSha);
                                    ColgramNotificationCenter.notifyOtaEvent(
                                            "Доступно обновление Colgram " + entry.tag,
                                            "Нажмите, чтобы открыть Colgram и установить новую версию.");
                                    final String fTag = entry.tag;
                                    final String fTitle = entry.title;
                                    final String fApkUrl = apkUrl;
                                    postToMain(() -> callback.onUpdateAvailable(fTag, fTitle, fApkUrl));
                                } else {
                                    postToMain(callback::onUpToDate);
                                }
                                return;
                            }
                            postToMain(callback::onUpToDate);
                            return;
                        }
                    } catch (Throwable ignored) {}
                    if (lastHttpCode != 0 && lastHttpCode != 200 && lastHttpCode != 404) {
                        final int errCode = lastHttpCode;
                        postToMain(() -> callback.onError("Server returned code " + errCode));
                        return;
                    }
                }

                if (release == null) {
                    postToMain(callback::onUpToDate);
                    return;
                }

                String tagName = release.optString("tag_name", "");
                String body = release.optString("body", "");

                List<ColgramUpdatePolicy.ApkAsset> apkAssets = new ArrayList<>();
                java.util.HashMap<String, String> shaByName = new java.util.HashMap<>();
                String shaSumsUrl = null;
                if (release.has("assets")) {
                    JSONArray assets = release.getJSONArray("assets");
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject asset = assets.optJSONObject(i);
                        if (asset == null) continue;
                        String name = asset.optString("name", "");
                        String dl = asset.optString("browser_download_url", "");
                        if (dl.isEmpty()) continue;
                        String low = name.toLowerCase(Locale.US);
                        if (low.endsWith(".apk")) {
                            apkAssets.add(new ColgramUpdatePolicy.ApkAsset(name, dl));
                        } else if (low.endsWith(".sha256")) {
                            shaByName.put(low, dl);
                        } else if ("sha256sums.txt".equals(low)) {
                            shaSumsUrl = dl;
                        }
                    }
                }

                ColgramUpdatePolicy.ApkAsset bestApk = ColgramUpdatePolicy.pickBestApkAsset(
                        apkAssets, Build.SUPPORTED_ABIS, ColgramBuildFlags.KOLITI_ENABLED);
                String shaAssetUrl = null;
                if (bestApk != null) {
                    String exactKey = (bestApk.name + ".sha256").toLowerCase(Locale.US);
                    shaAssetUrl = shaByName.containsKey(exactKey) ? shaByName.get(exactKey) : shaSumsUrl;
                }
                String apkDownloadUrl = bestApk != null ? bestApk.downloadUrl : null;

                if (apkDownloadUrl != null && isNewerTag(tagName, currentVersion)) {
                    String expectedSha = resolveExpectedSha256(shaAssetUrl, body, bestApk.name);
                    if (expectedSha != null) {
                        EXPECTED_SHA256_BY_URL.put(apkDownloadUrl, expectedSha);
                    }
                    pendingUpdate = new PendingUpdate(tagName, body, apkDownloadUrl, expectedSha);
                    ColgramNotificationCenter.notifyOtaEvent(
                            "Доступно обновление Colgram " + tagName,
                            "Нажмите, чтобы открыть Colgram и установить новую версию.");
                    final String finalApkUrl = apkDownloadUrl;
                    postToMain(() -> callback.onUpdateAvailable(tagName, body, finalApkUrl));
                } else {
                    postToMain(callback::onUpToDate);
                }
            } catch (Exception e) {
                postToMain(() -> callback.onError(e.getMessage() != null ? e.getMessage() : e.toString()));
            }
        });
    }

    /** Queries upstream DrKLO/Telegram tags to see if a newer Telegram base release has landed. */
    public static void checkUpstreamTelegramUpdate(final String currentVersion, final UpstreamCheckCallback callback) {
        if (callback == null) return;
        executor.execute(() -> {
            try {
                String bestTag = null;
                int lastCode = 0;
                try {
                    ColgramHttp.Response resp = ColgramHttp.get(
                            "https://api.github.com/repos/" + UPSTREAM_REPO + "/tags?per_page=15");
                    lastCode = resp.code;
                    if (resp.code >= 200 && resp.code < 300 && resp.body != null) {
                        JSONArray arr = new JSONArray(resp.body);
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject item = arr.optJSONObject(i);
                            if (item == null) continue;
                            String tag = item.optString("name", "").trim();
                            if (ColgramUpdatePolicy.parseSemver(tag).length >= 2) {
                                if (bestTag == null || ColgramUpdatePolicy.compareSemver(tag, bestTag) > 0) {
                                    bestTag = tag;
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (bestTag == null) {
                    ColgramHttp.Response atomResp = ColgramHttp.get(
                            "https://github.com/" + UPSTREAM_REPO + "/tags.atom");
                    lastCode = atomResp.code;
                    if (atomResp.code >= 200 && atomResp.code < 300 && atomResp.body != null) {
                        List<ColgramUpdatePolicy.AtomReleaseEntry> entries =
                                ColgramUpdatePolicy.parseGithubAtomEntries(atomResp.body);
                        for (ColgramUpdatePolicy.AtomReleaseEntry entry : entries) {
                            String tag = entry.tag.trim();
                            if (ColgramUpdatePolicy.parseSemver(tag).length >= 2) {
                                if (bestTag == null || ColgramUpdatePolicy.compareSemver(tag, bestTag) > 0) {
                                    bestTag = tag;
                                }
                            }
                        }
                    }
                }
                if (bestTag != null) {
                    final boolean newer = ColgramUpdatePolicy.isUpstreamTelegramNewer(currentVersion, bestTag);
                    final String found = bestTag;
                    postToMain(() -> callback.onResult(found, newer, null));
                } else {
                    final int code = lastCode;
                    postToMain(() -> callback.onResult(null, false,
                            code > 0 ? ("HTTP " + code) : "Не удалось загрузить версии Telegram"));
                }
            } catch (Exception e) {
                final String msg = e.getMessage() != null ? e.getMessage() : e.toString();
                postToMain(() -> callback.onResult(null, false, msg));
            }
        });
    }

    private static boolean hasMatchingEditionApkAsset(JSONArray assets) {
        if (assets == null) return false;
        List<ColgramUpdatePolicy.ApkAsset> apks = new ArrayList<>();
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            String dl = asset.optString("browser_download_url", "");
            if (name.toLowerCase(Locale.US).endsWith(".apk") && !dl.isEmpty()) {
                apks.add(new ColgramUpdatePolicy.ApkAsset(name, dl));
            }
        }
        return ColgramUpdatePolicy.pickBestApkAsset(apks, Build.SUPPORTED_ABIS, ColgramBuildFlags.KOLITI_ENABLED) != null;
    }

    private static String resolveExpectedSha256(String shaAssetUrl, String releaseBody, String assetName) {
        String expectedSha = null;
        if (shaAssetUrl != null && !shaAssetUrl.isEmpty()) {
            try {
                ColgramHttp.Response shaResp = ColgramHttp.get(shaAssetUrl);
                if (shaResp.code >= 200 && shaResp.code < 300) {
                    expectedSha = ColgramUpdatePolicy.extractSha256FromText(shaResp.body, assetName);
                }
            } catch (Throwable ignored) {}
        }
        if (expectedSha == null && releaseBody != null) {
            expectedSha = ColgramUpdatePolicy.extractSha256FromText(releaseBody, assetName);
        }
        return expectedSha;
    }

    public static int[] parseSemver(String version) {
        return ColgramUpdatePolicy.parseSemver(version);
    }

    public static int compareSemver(String a, String b) {
        return ColgramUpdatePolicy.compareSemver(a, b);
    }

    public static boolean isNewerTag(String remoteTag, String currentVersion) {
        return ColgramUpdatePolicy.isNewerTag(remoteTag, currentVersion);
    }

    public static String extractSha256FromText(String text) {
        return ColgramUpdatePolicy.extractSha256FromText(text);
    }

    public static String sha256Hex(byte[] data) {
        return ColgramUpdatePolicy.sha256Hex(data);
    }

    public static String sha256Hex(File file) {
        return ColgramUpdatePolicy.sha256Hex(file);
    }

    /** Downloads the APK file, optionally verifies SHA-256 checksum if known, and launches installer. */
    public static void downloadAndInstall(final Context context, final String apkUrl, final String versionName) {
        String cachedSha = apkUrl != null ? EXPECTED_SHA256_BY_URL.get(apkUrl) : null;
        downloadAndInstall(context, apkUrl, versionName, cachedSha, null, null);
    }

    /** Downloads the APK file through ColgramHttp bypass routes, verifies SHA-256, and launches installer. */
    public static void downloadAndInstall(final Context context, final String apkUrl,
                                          final String versionName, final String expectedSha256) {
        downloadAndInstall(context, apkUrl, versionName, expectedSha256, null, null);
    }

    /** Downloads the APK resumably into {@code colgram_ota}, publishing progress to listener & Notification. */
    public static void downloadAndInstall(
            final Context context,
            final String apkUrl,
            final String versionName,
            final String expectedSha256,
            final DownloadProgressListener listener
    ) {
        downloadAndInstall(context, apkUrl, versionName, expectedSha256, null, listener);
    }

    /** Full OTA entrypoint resolving optional .sha256 asset URL before resumable download. */
    public static void downloadAndInstall(
            final Context context,
            final String apkUrl,
            final String versionName,
            final String expectedSha256,
            final String sha256Url,
            final DownloadProgressListener listener
    ) {
        if (context == null || apkUrl == null || apkUrl.trim().isEmpty()) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        final String displayVersion = versionName == null || versionName.trim().isEmpty() ? "Colgram" : versionName.trim();
        if (!DOWNLOAD_ACTIVE.get()) {
            cleanupStaleUpdateApks(appCtx, 0L);
        }
        if (!DOWNLOAD_ACTIVE.compareAndSet(false, true)) {
            if (listener != null) {
                postToMain(() -> {
                    try {
                        listener.onComplete(false, null, "Загрузка обновления уже выполняется");
                    } catch (Throwable ignored) {}
                });
            }
            return;
        }
        activeProgressListener = listener;
        CANCEL_REQUESTED.set(false);

        if (listener == null) {
            postToMain(() -> Toast.makeText(
                    appCtx, "Загрузка " + displayVersion + " через защищённый канал...", Toast.LENGTH_SHORT).show());
        }
        updateProgressNotification(appCtx, displayVersion, -1, "Подключение к каналу загрузки…", true);
        downloadViaColgramHttpResumable(appCtx, apkUrl, displayVersion, expectedSha256, sha256Url);
    }

    /** Resumes package installation if user just granted unknown-app-sources permission on resume. */
    public static boolean resumePendingInstallIfAllowed(Context context) {
        if (context == null) return false;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            final SharedPreferences sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String path = sp.getString(KEY_PENDING_APK_PATH, "");
            final String expectedSha = sp.getString(KEY_PENDING_APK_SHA256, "");
            long ts = sp.getLong(KEY_PENDING_APK_TS, 0L);
            if (path == null || path.isEmpty()) {
                return false;
            }
            long now = System.currentTimeMillis();
            if (ts > 0L && now > ts && (now - ts) > PENDING_INSTALL_MAX_AGE_MS) {
                clearPendingInstallPrefs(sp);
                return false;
            }
            final File apk = new File(path);
            if (!apk.isFile() || apk.length() < 65536L) {
                clearPendingInstallPrefs(sp);
                return false;
            }
            if (Build.VERSION.SDK_INT >= 26 && !appCtx.getPackageManager().canRequestPackageInstalls()) {
                return false;
            }
            if (expectedSha != null && !expectedSha.isEmpty()) {
                if (!PENDING_INSTALL_VERIFYING.compareAndSet(false, true)) {
                    return false;
                }
                try {
                    executor.execute(() -> {
                        try {
                            String actual = sha256Hex(apk);
                            if (actual == null || !actual.equalsIgnoreCase(expectedSha)) {
                                //noinspection ResultOfMethodCallIgnored
                                apk.delete();
                                clearPendingInstallPrefs(sp);
                                return;
                            }
                            clearPendingInstallPrefs(sp);
                            postToMain(() -> launchApkInstallerIntent(appCtx, apk));
                        } catch (Throwable ignored) {
                        } finally {
                            PENDING_INSTALL_VERIFYING.set(false);
                        }
                    });
                    return true;
                } catch (Throwable ignored) {
                    PENDING_INSTALL_VERIFYING.set(false);
                    return false;
                }
            }
            clearPendingInstallPrefs(sp);
            return launchApkInstallerIntent(appCtx, apk);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void savePendingInstallPrefs(Context appCtx, File apk, String expectedSha) {
        try {
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_PENDING_APK_PATH, apk.getAbsolutePath())
                    .putString(KEY_PENDING_APK_SHA256, expectedSha == null ? "" : expectedSha)
                    .putLong(KEY_PENDING_APK_TS, System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {}
    }

    static boolean preparePendingInstallDispatch(SharedPreferences sp, boolean canInstallPackages) {
        if (!canInstallPackages) {
            return false;
        }
        clearPendingInstallPrefs(sp);
        return true;
    }

    private static void clearPendingInstallPrefs(Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            clearPendingInstallPrefs(appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
        } catch (Throwable ignored) {}
    }

    private static void clearPendingInstallPrefs(SharedPreferences sp) {
        if (sp == null) return;
        try {
            sp.edit()
                    .remove(KEY_PENDING_APK_PATH)
                    .remove(KEY_PENDING_APK_SHA256)
                    .remove(KEY_PENDING_APK_TS)
                    .apply();
        } catch (Throwable ignored) {}
    }

    /** Deletes downloaded OTA APK files when already installed or older than maxAgeMs, unless active/pending. */
    public static long cleanupStaleUpdateApks(Context context, long maxAgeMs) {
        if (context == null || DOWNLOAD_ACTIVE.get()) return 0L;
        Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        long reclaimed = 0L;
        long nowMs = System.currentTimeMillis();
        long appUpdatedMs = 0L;
        String pendingPath = "";
        long pendingTs = 0L;
        try {
            SharedPreferences sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            pendingPath = sp.getString(KEY_PENDING_APK_PATH, "");
            pendingTs = sp.getLong(KEY_PENDING_APK_TS, 0L);
        } catch (Throwable ignored) {}
        try {
            android.content.pm.PackageInfo pi = appCtx.getPackageManager()
                    .getPackageInfo(appCtx.getPackageName(), 0);
            if (pi != null) {
                appUpdatedMs = pi.lastUpdateTime;
            }
        } catch (Throwable ignored) {}

        File dlRoot = appCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        File[] dirs = new File[]{
                dlRoot != null ? new File(dlRoot, OTA_DIR_NAME) : null,
                dlRoot,
                appCtx.getFilesDir() != null ? new File(appCtx.getFilesDir(), "cache") : null,
                appCtx.getCacheDir() != null ? new File(appCtx.getCacheDir(), OTA_DIR_NAME) : null
        };
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            boolean isOtaDir = OTA_DIR_NAME.equals(dir.getName());
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String name = f.getName();
                boolean isOtaFile = name.endsWith(".apk") || name.endsWith(".apk.tmp") || name.endsWith(".apk.part");
                if (!isOtaFile) continue;
                if (!isOtaDir && !name.startsWith("Colgram-Update")) continue;
                if (pendingPath != null && !pendingPath.isEmpty()
                        && f.getAbsolutePath().equals(pendingPath)
                        && (nowMs - pendingTs) < PENDING_INSTALL_MAX_AGE_MS) {
                    continue;
                }
                long mtime = f.lastModified();
                boolean installedAlready = appUpdatedMs > 0L && mtime > 0L && appUpdatedMs >= (mtime + 5000L);
                boolean expired = maxAgeMs <= 0L
                        ? installedAlready
                        : (mtime > 0L && nowMs > mtime && (nowMs - mtime) >= maxAgeMs);
                if (installedAlready || expired) {
                    long len = f.length();
                    if (f.delete()) {
                        reclaimed += len;
                        ColgramStorageCapEnforcer.onFileDeleted(f, len);
                    }
                }
            }
        }
        return reclaimed;
    }

    private static File resolveOtaDir(Context ctx) {
        File dlDir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dlDir == null) dlDir = ctx.getCacheDir();
        if (dlDir == null && ctx.getFilesDir() != null) dlDir = new File(ctx.getFilesDir(), "cache");
        File otaDir = dlDir != null ? new File(dlDir, OTA_DIR_NAME) : new File(OTA_DIR_NAME);
        if (!otaDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            otaDir.mkdirs();
        }
        return otaDir;
    }

    private static String deriveAssetFileName(String apkUrl) {
        String raw = "Colgram-Update.apk";
        try {
            int q = apkUrl.indexOf('?');
            String clean = q >= 0 ? apkUrl.substring(0, q) : apkUrl;
            int slash = clean.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < clean.length()) {
                raw = clean.substring(slash + 1);
            }
        } catch (Throwable ignored) {}
        String safe = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (!safe.toLowerCase(Locale.US).endsWith(".apk")) {
            safe = safe + ".apk";
        }
        return safe;
    }

    static String derivePartFileName(String assetName, String versionTag, String apkUrl) {
        String safeAsset = (assetName == null || assetName.isEmpty()) ? "Colgram-Update.apk" : assetName;
        String stem = safeAsset.toLowerCase(Locale.US).endsWith(".apk")
                ? safeAsset.substring(0, safeAsset.length() - 4)
                : safeAsset;
        String tag = versionTag == null ? "" : versionTag.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (tag.isEmpty() || "Colgram".equalsIgnoreCase(tag)) {
            tag = apkUrl != null ? Integer.toHexString(apkUrl.hashCode()) : "v0";
        }
        if (stem.contains(tag)) {
            return stem + ".apk.part";
        }
        return stem + "-" + tag + ".apk.part";
    }

    private static void downloadViaColgramHttpResumable(
            final Context ctx,
            final String apkUrl,
            final String versionName,
            final String initialExpectedSha256,
            final String sha256Url
    ) {
        downloadExecutor.execute(() -> {
            File otaDir = resolveOtaDir(ctx);
            String assetName = deriveAssetFileName(apkUrl);
            File finalApk = new File(otaDir, assetName);
            File partFile = new File(otaDir, derivePartFileName(assetName, versionName, apkUrl));
            // Remove stale .apk.part files belonging to other versions so partial bytes never mix.
            try {
                File[] existing = otaDir.listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        if (f != null && f.isFile()
                                && f.getName().endsWith(".apk.part")
                                && !f.getName().equals(partFile.getName())) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                String expectedSha = initialExpectedSha256;
                if ((expectedSha == null || expectedSha.isEmpty()) && sha256Url != null && !sha256Url.isEmpty()) {
                    expectedSha = resolveExpectedSha256(sha256Url, null, assetName);
                }
                if ((expectedSha == null || expectedSha.isEmpty()) && EXPECTED_SHA256_BY_URL.containsKey(apkUrl)) {
                    expectedSha = EXPECTED_SHA256_BY_URL.get(apkUrl);
                }

                if (finalApk.isFile() && expectedSha != null && !expectedSha.isEmpty()) {
                    String existingSha = sha256Hex(finalApk);
                    if (existingSha != null && existingSha.equalsIgnoreCase(expectedSha)) {
                        notifyListenerProgress(100, finalApk.length(), finalApk.length(), "Файл проверен");
                        finishDownloadSuccess(ctx, finalApk, versionName, expectedSha);
                        return;
                    }
                    //noinspection ResultOfMethodCallIgnored
                    finalApk.delete();
                }

                Throwable lastErr = null;
                boolean downloadedOk = false;
                for (int attempt = 0; attempt < MAX_OTA_ATTEMPTS && !CANCEL_REQUESTED.get(); attempt++) {
                    boolean directOnly = !ColgramConfig.isMaxAnonymityEnabled() && (attempt % 2 == 1);
                    long existingLen = partFile.isFile() ? Math.max(0L, partFile.length()) : 0L;
                    String rangeHeader = existingLen > 0L ? ("bytes=" + existingLen + "-") : null;
                    String routeLabel = directOnly ? "DoH напрямую" : "канал Colgram";
                    HttpURLConnection conn = null;
                    try {
                        updateProgressNotification(ctx, versionName,
                                -1, "Подключение (" + routeLabel + ", попытка " + (attempt + 1) + "/" + MAX_OTA_ATTEMPTS + ")…",
                                true);
                        conn = ColgramHttp.openConnectedBinaryStream(apkUrl, 20_000, 45_000, directOnly, rangeHeader);
                        int code = conn.getResponseCode();
                        if (code == 416) {
                            //noinspection ResultOfMethodCallIgnored
                            partFile.delete();
                            continue;
                        }
                        if (code < 200 || code >= 300) {
                            throw new IOException("HTTP " + code);
                        }
                        boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existingLen > 0L);
                        long total = append
                                ? parseContentRangeTotal(conn.getHeaderField("Content-Range"), existingLen, conn.getContentLengthLong())
                                : conn.getContentLengthLong();
                        long downloaded = append ? existingLen : 0L;
                        byte[] buf = new byte[BUFFER_BYTES];
                        long lastNotifyMs = 0L;
                        int lastPct = -2;
                        try (InputStream in = conn.getInputStream();
                             FileOutputStream out = new FileOutputStream(partFile, append)) {
                            int n;
                            while ((n = in.read(buf)) != -1) {
                                if (CANCEL_REQUESTED.get()) {
                                    throw new IOException("Загрузка отменена");
                                }
                                out.write(buf, 0, n);
                                downloaded += n;
                                long now = System.currentTimeMillis();
                                int pct = total > 0L ? (int) Math.min(100L, (downloaded * 100L) / total) : -1;
                                if ((now - lastNotifyMs) >= 400L || (pct >= 0 && pct != lastPct && (pct % 2 == 0 || pct == 100))) {
                                    lastNotifyMs = now;
                                    lastPct = pct;
                                    String status = total > 0L
                                            ? formatProgressText(downloaded, total, routeLabel)
                                            : ("Загружено " + (downloaded / (1024L * 1024L)) + " МБ");
                                    notifyListenerProgress(pct, downloaded, total, status);
                                    updateProgressNotification(ctx, versionName, pct, status, true);
                                }
                            }
                            out.flush();
                        }
                        if (total > 0L && downloaded < total) {
                            throw new IOException("Поток оборвался (" + downloaded + "/" + total + ")");
                        }
                        downloadedOk = true;
                        break;
                    } catch (Throwable err) {
                        lastErr = err;
                        if (CANCEL_REQUESTED.get()) {
                            break;
                        }
                        if (attempt + 1 < MAX_OTA_ATTEMPTS) {
                            try {
                                Thread.sleep(1000L * (attempt + 1));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }

                if (CANCEL_REQUESTED.get()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    updateProgressNotification(ctx, versionName, 0, "Загрузка отменена", false);
                    notifyListenerComplete(false, null, "Загрузка отменена");
                    return;
                }
                if (!downloadedOk || !partFile.isFile()) {
                    String errMsg = lastErr != null && lastErr.getMessage() != null
                            ? lastErr.getMessage() : "неизвестная ошибка сети";
                    updateProgressNotification(ctx, versionName, 0, "Ошибка загрузки: " + errMsg, false);
                    ColgramNotificationCenter.notifyOtaEvent(
                            "Ошибка обновления Colgram " + versionName,
                            "Загрузка не завершилась: " + errMsg);
                    notifyListenerComplete(false, null, "Загрузка не завершилась: " + errMsg);
                    if (activeProgressListener == null) {
                        postToMain(() -> Toast.makeText(
                                ctx, "Загрузка обновления не завершилась: " + errMsg, Toast.LENGTH_LONG).show());
                    }
                    return;
                }

                updateProgressNotification(ctx, versionName, 100, "Проверка SHA-256…", true);
                if (expectedSha != null && !expectedSha.isEmpty()) {
                    String actual = sha256Hex(partFile);
                    if (actual == null || !actual.equalsIgnoreCase(expectedSha)) {
                        //noinspection ResultOfMethodCallIgnored
                        partFile.delete();
                        updateProgressNotification(ctx, versionName, 0, "Ошибка SHA-256: файл повреждён", false);
                        ColgramNotificationCenter.notifyOtaEvent(
                                "Ошибка обновления Colgram " + versionName,
                                "Контрольная сумма SHA-256 не совпала");
                        notifyListenerComplete(false, null, "Контрольная сумма SHA-256 не совпала");
                        if (activeProgressListener == null) {
                            postToMain(() -> Toast.makeText(
                                    ctx, "Ошибка SHA-256: файл обновления повреждён", Toast.LENGTH_LONG).show());
                        }
                        return;
                    }
                }
                if (finalApk.exists() && !finalApk.delete()) {
                    throw new IOException("Не удалось заменить " + finalApk.getName());
                }
                if (!partFile.renameTo(finalApk)) {
                    throw new IOException("Не удалось переименовать " + partFile.getName());
                }
                finishDownloadSuccess(ctx, finalApk, versionName, expectedSha);
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                updateProgressNotification(ctx, versionName, 0, "Ошибка: " + msg, false);
                ColgramNotificationCenter.notifyOtaEvent(
                        "Ошибка обновления Colgram " + versionName,
                        "Загрузка не завершилась: " + msg);
                notifyListenerComplete(false, null, "Загрузка не завершилась: " + msg);
                if (activeProgressListener == null) {
                    postToMain(() -> Toast.makeText(
                            ctx, "Загрузка обновления не завершилась: " + msg, Toast.LENGTH_LONG).show());
                }
            } finally {
                DOWNLOAD_ACTIVE.set(false);
            }
        });
    }

    private static void finishDownloadSuccess(Context ctx, File finalApk, String versionName, String expectedSha) {
        ColgramStorageCapEnforcer.markDiskDirty();
        savePendingInstallPrefs(ctx, finalApk, expectedSha);
        cancelProgressNotification(ctx);
        ColgramNotificationCenter.notifyOtaEvent(
                "Обновление Colgram " + versionName + " загружено",
                "Файл проверен и готов к установке.");
        notifyListenerComplete(true, finalApk, "Готово к установке");
        postToMain(() -> installApk(ctx, finalApk));
    }

    private static long parseContentRangeTotal(String contentRange, long existingLen, long contentLength) {
        if (contentRange != null) {
            int slash = contentRange.lastIndexOf('/');
            if (slash > 0 && slash + 1 < contentRange.length()) {
                String tail = contentRange.substring(slash + 1).trim();
                if (!"*".equals(tail)) {
                    try {
                        return Long.parseLong(tail);
                    } catch (Throwable ignored) {}
                }
            }
        }
        return contentLength > 0L ? (existingLen + contentLength) : -1L;
    }

    private static String formatProgressText(long done, long total, String routeLabel) {
        double doneMb = done / (1024.0 * 1024.0);
        double totalMb = total / (1024.0 * 1024.0);
        return String.format(Locale.US, "%.1f / %.1f МБ (%s)", doneMb, totalMb, routeLabel);
    }

    private static void notifyListenerProgress(int pct, long done, long total, String status) {
        DownloadProgressListener l = activeProgressListener;
        if (l == null) return;
        postToMain(() -> {
            try {
                l.onProgress(pct, done, total, status);
            } catch (Throwable ignored) {}
        });
    }

    private static void notifyListenerComplete(boolean success, File apk, String msg) {
        DownloadProgressListener l = activeProgressListener;
        activeProgressListener = null;
        if (l == null) return;
        postToMain(() -> {
            try {
                l.onComplete(success, apk, msg);
            } catch (Throwable ignored) {}
        });
    }

    private static void updateProgressNotification(
            Context ctx, String versionName, int pct, String status, boolean ongoing) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        OTA_CHANNEL_ID, "Обновления Colgram", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
                b = new Notification.Builder(ctx, OTA_CHANNEL_ID);
            } else {
                //noinspection deprecation
                b = new Notification.Builder(ctx);
            }
            b.setSmallIcon(ongoing ? android.R.drawable.stat_sys_download : android.R.drawable.stat_sys_warning)
                    .setContentTitle("Colgram " + versionName)
                    .setContentText(status)
                    .setOnlyAlertOnce(true)
                    .setOngoing(ongoing)
                    .setAutoCancel(!ongoing);
            if (ongoing) {
                b.setProgress(100, Math.max(0, Math.min(100, pct)), pct < 0);
            } else {
                b.setProgress(0, 0, false);
            }
            nm.notify(OTA_NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {}
    }

    private static void cancelProgressNotification(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(OTA_NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {}
    }

    private static void installApk(Context context, File apkFile) {
        try {
            // Android 10-16 Background Activity Launch (BAL) drops background startActivity();
            // keep KEY_PENDING_APK_PATH intact until LaunchActivity resumes in the foreground.
            if (!ColgramUiBridge.isAppInForeground()) {
                return;
            }
            boolean canInstall = Build.VERSION.SDK_INT < 26 || context.getPackageManager().canRequestPackageInstalls();
            SharedPreferences sp = null;
            try {
                Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
                sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            } catch (Throwable ignored) {}
            if (!preparePendingInstallDispatch(sp, canInstall)) {
                Toast.makeText(context, "Разрешите установку обновлений Colgram из неизвестных источников", Toast.LENGTH_LONG).show();
                Intent perm = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + context.getPackageName()));
                perm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(perm);
                return;
            }
            if (sp == null) {
                clearPendingInstallPrefs(context);
            }
            launchApkInstallerIntent(context, apkFile);
        } catch (Throwable t) {
            Toast.makeText(context, "Не удалось запустить установщик: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static boolean launchApkInstallerIntent(Context context, File apkFile) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Uri contentUri = resolveFileProviderUri(context, apkFile);
                intent.setDataAndType(contentUri, "application/vnd.android.package-archive");
            } else {
                intent.setDataAndType(Uri.fromFile(apkFile), "application/vnd.android.package-archive");
            }
            context.startActivity(intent);
            return true;
        } catch (Throwable t) {
            postToMain(() -> Toast.makeText(
                    context, "Не удалось запустить установщик: " + t.getMessage(), Toast.LENGTH_LONG).show());
            return false;
        }
    }

    private static Uri resolveFileProviderUri(Context context, File apkFile) throws Exception {
        try {
            Class<?> fpClass = Class.forName("androidx.core.content.FileProvider");
            java.lang.reflect.Method method = fpClass.getMethod(
                    "getUriForFile", Context.class, String.class, File.class);
            Object uri = method.invoke(null, context, context.getPackageName() + ".provider", apkFile);
            if (!(uri instanceof Uri)) {
                throw new IllegalStateException("FileProvider returned null URI");
            }
            return (Uri) uri;
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable cause = ite.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw ite;
        }
    }
}
