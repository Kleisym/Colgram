package org.colgram.core;

import android.app.Activity;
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
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ColgramUpdater — In-app OTA & upstream Telegram update checker.
 * Checks GitHub Releases via ColgramHttp (with proxy/relay support, /releases/latest redirect
 * & Atom rate-limit fallback), verifies semantic versions + CI build numbers + strict Main vs
 * Koliti flavor matching, downloads via 4-connection parallel HTTP Range streams (256 KB I/O
 * with per-chunk resume and single-stream fallback), verifies SHA-256 digests, and launches
 * Android PackageInstaller cleanly via FileProvider.
 */
public class ColgramUpdater {

    private static final String UPSTREAM_REPO = "DrKLO/Telegram";
    private static final String PREFS_NAME = "colgram_updater_prefs";
    private static final String KEY_PENDING_APK_PATH = "pending_install_apk_path";
    private static final String KEY_PENDING_APK_SHA256 = "pending_install_sha256";
    private static final String KEY_PENDING_APK_TS = "pending_install_ts";
    private static final String KEY_LAST_AUTO_CHECK_MS = "last_auto_check_ms";
    private static final String KEY_LAST_AUTO_ERROR_MS = "last_auto_error_ms";
    private static final String KEY_LATEST_RELEASE_ETAG = "latest_release_etag";
    private static final String KEY_LATEST_RELEASE_REPO = "latest_release_etag_repo";
    private static final String KEY_LATEST_RELEASE_VERSION = "latest_release_etag_ver";
    public static final String EXTRA_OPEN_OTA_INSTALL = "colgram_open_ota_install";
    private static final String OTA_DIR_NAME = "colgram_ota";
    private static final String OTA_CHANNEL_ID = "colgram_ota_updates";
    private static final int OTA_NOTIFICATION_ID = 49107;
    private static final int MAX_OTA_ATTEMPTS = 5;
    private static final int BUFFER_BYTES = 65536;
    private static final int PARALLEL_STREAMS = ColgramParallelDownloader.DEFAULT_CHUNKS;
    private static final long PENDING_INSTALL_MAX_AGE_MS = 24L * 60L * 60L * 1000L;
    static final long AUTO_UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L;
    static final long AUTO_UPDATE_ERROR_BACKOFF_MS = 2L * 60L * 60L * 1000L;
    static final long AUTO_UPDATE_METERED_STALE_MS = 24L * 60L * 60L * 1000L;

    private static ExecutorService createIdleExpiringUpdaterExecutor(String name) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(() -> {
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                        } catch (Throwable ignored) {}
                        r.run();
                    }, name);
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static final ExecutorService executor = createIdleExpiringUpdaterExecutor("colgram-updater");
    private static final ExecutorService downloadExecutor = createIdleExpiringUpdaterExecutor("colgram-ota-dl");
    private static volatile Handler mainHandler;
    private static volatile long cachedLastAutoCheckMs = 0L;
    private static volatile long cachedLastAutoErrorMs = 0L;
    private static volatile String cachedLatestEtag = "";
    private static volatile String cachedLatestEtagRepo = "";
    private static volatile String cachedLatestEtagVersion = "";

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
    private static final Map<String, Long> EXPECTED_SIZE_BY_URL = new ConcurrentHashMap<>();
    private static final AtomicBoolean DOWNLOAD_ACTIVE = new AtomicBoolean(false);
    private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean(false);
    private static final AtomicBoolean PENDING_INSTALL_VERIFYING = new AtomicBoolean(false);
    private static final AtomicReference<ColgramParallelDownloader.CancelToken> ACTIVE_CANCEL_TOKEN =
            new AtomicReference<>();
    private static volatile DownloadProgressListener activeProgressListener;
    private static volatile DownloadSnapshot activeSnapshot;
    private static volatile PendingUpdate pendingUpdate;

    public static final class PendingUpdate {
        public final String version;
        public final String releaseNotes;
        public final String downloadUrl;
        public final String expectedSha256;
        public final long expectedSizeBytes;
        public final String sha256Url;

        public PendingUpdate(String version, String releaseNotes, String downloadUrl, String expectedSha256) {
            this(version, releaseNotes, downloadUrl, expectedSha256, -1L, null);
        }

        public PendingUpdate(String version, String releaseNotes, String downloadUrl,
                             String expectedSha256, long expectedSizeBytes, String sha256Url) {
            this.version = version;
            this.releaseNotes = releaseNotes == null ? "" : releaseNotes;
            this.downloadUrl = downloadUrl;
            this.expectedSha256 = expectedSha256;
            this.expectedSizeBytes = expectedSizeBytes > 0L ? expectedSizeBytes : -1L;
            this.sha256Url = sha256Url;
        }
    }

    public static final class DownloadSnapshot {
        public final boolean active;
        public final String version;
        public final int percent;
        public final long downloadedBytes;
        public final long totalBytes;
        public final long bytesPerSec;
        public final int streams;
        public final String primaryText;
        public final String secondaryText;
        public final String apkUrl;
        public final String expectedSha256;
        public final String sha256Url;

        public DownloadSnapshot(boolean active, String version, int percent,
                                long downloadedBytes, long totalBytes, long bytesPerSec,
                                int streams, String primaryText, String secondaryText,
                                String apkUrl, String expectedSha256, String sha256Url) {
            this.active = active;
            this.version = version == null ? "" : version;
            this.percent = percent;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
            this.bytesPerSec = bytesPerSec;
            this.streams = streams;
            this.primaryText = primaryText == null ? "" : primaryText;
            this.secondaryText = secondaryText == null ? "" : secondaryText;
            this.apkUrl = apkUrl;
            this.expectedSha256 = expectedSha256;
            this.sha256Url = sha256Url;
        }
    }

    public interface UpdateCheckCallback {
        void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl);
        void onUpToDate();
        void onError(String error);
        default void onSkipped(String reason) {}
    }

    public interface UpstreamCheckCallback {
        void onResult(String latestUpstreamTag, boolean newerThanBase, String error);
    }

    public interface DownloadProgressListener {
        void onProgress(int percent, long downloadedBytes, long totalBytes, String statusText);
        void onComplete(boolean success, File apkFile, String message);
    }

    public interface ExtendedDownloadProgressListener extends DownloadProgressListener {
        void onDetailedProgress(int percent, long downloadedBytes, long totalBytes,
                                long bytesPerSec, int streams, String primaryLine, String secondaryLine);
    }

    public static PendingUpdate getPendingUpdate() {
        return pendingUpdate;
    }

    public static PendingUpdate consumePendingUpdate() {
        PendingUpdate current = pendingUpdate;
        pendingUpdate = null;
        return current;
    }

    public static DownloadSnapshot getActiveDownloadSnapshot() {
        return activeSnapshot;
    }

    public static boolean isDownloadActive() {
        return DOWNLOAD_ACTIVE.get();
    }

    public static void cancelActiveDownload() {
        CANCEL_REQUESTED.set(true);
        ColgramParallelDownloader.CancelToken token = ACTIVE_CANCEL_TOKEN.get();
        if (token != null) {
            token.cancel();
        }
    }

    public static void attachProgressListener(DownloadProgressListener listener) {
        activeProgressListener = listener;
        DownloadSnapshot snap = activeSnapshot;
        if (listener != null && snap != null && snap.active) {
            postToMain(() -> {
                try {
                    if (listener instanceof ExtendedDownloadProgressListener) {
                        ((ExtendedDownloadProgressListener) listener).onDetailedProgress(
                                snap.percent, snap.downloadedBytes, snap.totalBytes,
                                snap.bytesPerSec, snap.streams, snap.primaryText, snap.secondaryText);
                    }
                    String combined = snap.secondaryText.isEmpty()
                            ? snap.primaryText
                            : (snap.primaryText + " · " + snap.secondaryText);
                    listener.onProgress(snap.percent, snap.downloadedBytes, snap.totalBytes, combined);
                } catch (Throwable ignored) {}
            });
        }
    }

    private static boolean isRunningKolitiFlavor() {
        return ColgramBuildFlags.KOLITI_ENABLED && ColgramUpdatePolicy.detectKolitiEdition();
    }

    private static Context resolveAppContextQuiet() {
        try {
            Class<?> al = Class.forName("org.telegram.messenger.ApplicationLoader");
            Object c = al.getField("applicationContext").get(null);
            if (c instanceof Context) {
                Context ctx = (Context) c;
                return ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static SharedPreferences getUpdaterPrefsQuiet() {
        try {
            Context app = resolveAppContextQuiet();
            if (app != null) {
                return app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static boolean shouldRunAutoUpdateCheck(long nowMs,
                                            long lastCheckMs,
                                            long lastErrorMs,
                                            boolean throttled,
                                            boolean coolLock,
                                            boolean unmeteredOrCharging) {
        if (throttled || coolLock) {
            return false;
        }
        if (lastErrorMs > 0L && nowMs >= lastErrorMs && (nowMs - lastErrorMs) < AUTO_UPDATE_ERROR_BACKOFF_MS) {
            return false;
        }
        if (lastCheckMs > 0L && nowMs >= lastCheckMs) {
            long ageMs = nowMs - lastCheckMs;
            if (ageMs < AUTO_UPDATE_CHECK_INTERVAL_MS) {
                return false;
            }
            if (!unmeteredOrCharging && ageMs < AUTO_UPDATE_METERED_STALE_MS) {
                return false;
            }
        }
        return true;
    }

    private static final class EtagReleaseFetch {
        final int code;
        final String body;
        final String etag;

        EtagReleaseFetch(int code, String body, String etag) {
            this.code = code;
            this.body = body;
            this.etag = etag;
        }
    }

    /** Conditional GET using ETag / If-None-Match (HTTP 304 avoids JSON download & GitHub API quota burn). */
    private static EtagReleaseFetch fetchGithubLatestWithEtag(String urlStr, String ifNoneMatch) {
        HttpURLConnection conn = null;
        try {
            conn = ColgramHttp.openBinaryStream(urlStr, 10_000, 12_000, false);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
                conn.setRequestProperty("If-None-Match", ifNoneMatch);
            }
            int code = conn.getResponseCode();
            String respEtag = conn.getHeaderField("ETag");
            if (code == 304) {
                return new EtagReleaseFetch(304, null, respEtag != null ? respEtag : ifNoneMatch);
            }
            if (code == 200) {
                java.io.InputStream is = conn.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = is.read(buf)) > 0 && total < 2 * 1024 * 1024) {
                    bos.write(buf, 0, n);
                    total += n;
                }
                return new EtagReleaseFetch(200, bos.toString("UTF-8"), respEtag != null ? respEtag : "");
            }
            return new EtagReleaseFetch(code, null, respEtag != null ? respEtag : "");
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void saveAutoCheckTimestamp(long nowMs, boolean isError) {
        if (isError) {
            cachedLastAutoErrorMs = nowMs;
        } else {
            cachedLastAutoCheckMs = nowMs;
            cachedLastAutoErrorMs = 0L;
        }
        SharedPreferences sp = getUpdaterPrefsQuiet();
        if (sp != null) {
            try {
                if (isError) {
                    sp.edit().putLong(KEY_LAST_AUTO_ERROR_MS, nowMs).apply();
                } else {
                    sp.edit().putLong(KEY_LAST_AUTO_CHECK_MS, nowMs).putLong(KEY_LAST_AUTO_ERROR_MS, 0L).apply();
                }
            } catch (Throwable ignored) {}
        }
    }

    /** Checks updates only when auto-update is enabled, respecting 6h Wi-Fi/charging (24h metered) cadence, 2h error backoff, thermal & cool-lock gates. */
    public static void checkForUpdatesIfEnabled(final String currentVersion, final UpdateCheckCallback callback) {
        if (!ColgramConfig.isAutoUpdateEnabled()) {
            if (callback != null) {
                postToMain(() -> callback.onSkipped("disabled"));
            }
            return;
        }
        Context app = resolveAppContextQuiet();
        boolean throttled = app != null && ColgramPowerGuard.shouldThrottle(app);
        boolean coolLock = app != null && ColgramPowerGuard.isCoolLockActive(app);
        ColgramCryoPulse.CryoSnapshot snap = app != null ? ColgramCryoPulse.snapshot(app) : ColgramCryoPulse.snapshot();
        boolean unmeteredOrCharging = snap.unmeteredNetwork || snap.charging;
        long nowMs = System.currentTimeMillis();
        long lastCheckMs = cachedLastAutoCheckMs;
        long lastErrorMs = cachedLastAutoErrorMs;
        SharedPreferences sp = getUpdaterPrefsQuiet();
        if (sp != null) {
            if (lastCheckMs == 0L) lastCheckMs = ColgramConfig.safeGetLong(sp, KEY_LAST_AUTO_CHECK_MS, 0L);
            if (lastErrorMs == 0L) lastErrorMs = ColgramConfig.safeGetLong(sp, KEY_LAST_AUTO_ERROR_MS, 0L);
        }
        if (!shouldRunAutoUpdateCheck(nowMs, lastCheckMs, lastErrorMs, throttled, coolLock, unmeteredOrCharging)) {
            if (callback != null) {
                final String reason = (throttled || coolLock) ? "throttled" : "cadence";
                postToMain(() -> callback.onSkipped(reason));
            }
            return;
        }
        UpdateCheckCallback wrapped = new UpdateCheckCallback() {
            @Override
            public void onUpdateAvailable(String newVersion, String releaseNotes, String downloadUrl) {
                saveAutoCheckTimestamp(System.currentTimeMillis(), false);
                if (callback != null) callback.onUpdateAvailable(newVersion, releaseNotes, downloadUrl);
            }

            @Override
            public void onUpToDate() {
                saveAutoCheckTimestamp(System.currentTimeMillis(), false);
                if (callback != null) callback.onUpToDate();
            }

            @Override
            public void onError(String error) {
                saveAutoCheckTimestamp(System.currentTimeMillis(), true);
                if (callback != null) callback.onError(error);
            }
        };
        checkForUpdatesInternal(currentVersion, wrapped, true);
    }

    /** Checks if a new Colgram release exists on GitHub, matching installed Main vs Koliti flavor strictly. */
    public static void checkForUpdates(final String currentVersion, final UpdateCheckCallback callback) {
        checkForUpdatesInternal(currentVersion, callback, false);
    }

    private static void checkForUpdatesInternal(final String currentVersion,
                                                final UpdateCheckCallback callback,
                                                final boolean allowEtagShortCircuit) {
        if (callback == null) return;
        executor.execute(() -> {
            try {
                final String repo = ColgramConfig.getUpdateRepo();
                final boolean wantKoliti = isRunningKolitiFlavor();
                final String safeCurrentVer = currentVersion == null ? "" : currentVersion.trim();
                SharedPreferences sp = getUpdaterPrefsQuiet();
                String savedEtag = cachedLatestEtag;
                String savedRepo = cachedLatestEtagRepo;
                String savedVer = cachedLatestEtagVersion;
                if ((savedEtag == null || savedEtag.isEmpty()) && sp != null) {
                    savedEtag = ColgramConfig.safeGetString(sp, KEY_LATEST_RELEASE_ETAG, "");
                    savedRepo = ColgramConfig.safeGetString(sp, KEY_LATEST_RELEASE_REPO, "");
                    savedVer = ColgramConfig.safeGetString(sp, KEY_LATEST_RELEASE_VERSION, "");
                }
                String ifNoneMatch = (allowEtagShortCircuit
                        && savedEtag != null && !savedEtag.isEmpty()
                        && repo.equals(savedRepo)
                        && safeCurrentVer.equals(savedVer)
                        && pendingUpdate == null)
                        ? savedEtag
                        : null;
                JSONObject release = null;
                int lastHttpCode = 0;
                try {
                    String latestUrl = "https://api.github.com/repos/" + repo + "/releases/latest";
                    EtagReleaseFetch etagFetch = fetchGithubLatestWithEtag(latestUrl, ifNoneMatch);
                    if (etagFetch != null) {
                        lastHttpCode = etagFetch.code;
                        if (etagFetch.code == 304) {
                            postToMain(callback::onUpToDate);
                            return;
                        }
                        if (etagFetch.code == 200 && etagFetch.body != null) {
                            JSONObject cand = new JSONObject(etagFetch.body);
                            if (!cand.optBoolean("draft", false)
                                    && ColgramUpdatePolicy.isColgramAppReleaseTag(cand.optString("tag_name", ""))
                                    && hasMatchingEditionApkAsset(cand.optJSONArray("assets"), wantKoliti)) {
                                release = cand;
                                if (etagFetch.etag != null && !etagFetch.etag.isEmpty()
                                        && !isNewerTag(cand.optString("tag_name", "").trim(), safeCurrentVer)) {
                                    cachedLatestEtag = etagFetch.etag;
                                    cachedLatestEtagRepo = repo;
                                    cachedLatestEtagVersion = safeCurrentVer;
                                    if (sp != null) {
                                        sp.edit()
                                                .putString(KEY_LATEST_RELEASE_ETAG, etagFetch.etag)
                                                .putString(KEY_LATEST_RELEASE_REPO, repo)
                                                .putString(KEY_LATEST_RELEASE_VERSION, safeCurrentVer)
                                                .apply();
                                    }
                                }
                            }
                        }
                    } else {
                        ColgramHttp.Response resp = ColgramHttp.get(latestUrl);
                        lastHttpCode = resp.code;
                        if (resp.code == 200 && resp.body != null) {
                            JSONObject cand = new JSONObject(resp.body);
                            if (!cand.optBoolean("draft", false)
                                    && ColgramUpdatePolicy.isColgramAppReleaseTag(cand.optString("tag_name", ""))
                                    && hasMatchingEditionApkAsset(cand.optJSONArray("assets"), wantKoliti)) {
                                release = cand;
                            }
                        }
                    }
                } catch (Throwable ignored) {}

                if (release == null) {
                    try {
                        ColgramHttp.Response listResp = ColgramHttp.get(
                                "https://api.github.com/repos/" + repo + "/releases?per_page=15");
                        lastHttpCode = listResp.code;
                        if (listResp.code == 200 && listResp.body != null) {
                            JSONArray arr = new JSONArray(listResp.body);
                            String bestTag = null;
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject cand = arr.optJSONObject(i);
                                if (cand == null || cand.optBoolean("draft", false)) continue;
                                String candTag = cand.optString("tag_name", "").trim();
                                if (!ColgramUpdatePolicy.isColgramAppReleaseTag(candTag)) continue;
                                JSONArray assets = cand.optJSONArray("assets");
                                if (assets != null && hasMatchingEditionApkAsset(assets, wantKoliti)) {
                                    if (release == null || ColgramUpdatePolicy.compareReleaseTags(candTag, bestTag) > 0) {
                                        release = cand;
                                        bestTag = candTag;
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }

                if (release == null) {
                    // Rate-limit (403/429) or API outage fallback #1: /releases/latest HTTP redirect -> tag name
                    String resolvedTag = null;
                    String resolvedTitle = "";
                    try {
                        String loc = ColgramHttp.resolveRedirectLocation(
                                "https://github.com/" + repo + "/releases/latest", 12_000, 12_000);
                        String redirectTag = ColgramUpdatePolicy.extractTagFromReleaseLocation(loc);
                        if (ColgramUpdatePolicy.isColgramAppReleaseTag(redirectTag)) {
                            resolvedTag = redirectTag;
                            resolvedTitle = "Colgram " + redirectTag;
                        }
                    } catch (Throwable ignored) {}

                    // Rate-limit fallback #2: GitHub releases.atom (pick highest valid app release tag)
                    if (resolvedTag == null) {
                        try {
                            ColgramHttp.Response atomResp = ColgramHttp.get(
                                    "https://github.com/" + repo + "/releases.atom");
                            if (atomResp.code >= 200 && atomResp.code < 300 && atomResp.body != null) {
                                List<ColgramUpdatePolicy.AtomReleaseEntry> entries =
                                        ColgramUpdatePolicy.parseGithubAtomEntries(atomResp.body);
                                for (ColgramUpdatePolicy.AtomReleaseEntry entry : entries) {
                                    if (!ColgramUpdatePolicy.isColgramAppReleaseTag(entry.tag)) continue;
                                    if (resolvedTag == null
                                            || ColgramUpdatePolicy.compareReleaseTags(entry.tag, resolvedTag) > 0) {
                                        resolvedTag = entry.tag;
                                        resolvedTitle = entry.title;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }

                    if (resolvedTag != null) {
                        String apkName = ColgramUpdatePolicy.expectedReleaseApkName(resolvedTag, wantKoliti);
                        String apkUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, resolvedTag, apkName);
                        if (!apkUrl.isEmpty() && isNewerTag(resolvedTag, currentVersion)) {
                            long probedSize = -1L;
                            try {
                                ColgramHttp.BinaryStreamProbe p = ColgramHttp.probeBinaryStream(
                                        apkUrl, 12_000, 12_000, false);
                                if (p.httpCode >= 200 && p.httpCode < 300 && p.totalBytes > 0L) {
                                    probedSize = p.totalBytes;
                                } else if (p.httpCode == 404) {
                                    // Matching flavor APK missing from this release -> never pull wrong flavor!
                                    postToMain(callback::onUpToDate);
                                    return;
                                }
                            } catch (Throwable ignored) {}

                            String shaUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(
                                    repo, resolvedTag, apkName + ".sha256");
                            String expectedSha = resolveExpectedSha256(shaUrl, "", apkName);
                            if (expectedSha == null) {
                                String sumsUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(
                                        repo, resolvedTag, "SHA256SUMS.txt");
                                expectedSha = resolveExpectedSha256(sumsUrl, "", apkName);
                                if (expectedSha != null) shaUrl = sumsUrl;
                            }
                            if (expectedSha != null) {
                                EXPECTED_SHA256_BY_URL.put(apkUrl, expectedSha);
                            }
                            if (probedSize > 0L) {
                                EXPECTED_SIZE_BY_URL.put(apkUrl, probedSize);
                            }
                            pendingUpdate = new PendingUpdate(
                                    resolvedTag, resolvedTitle, apkUrl, expectedSha, probedSize, shaUrl);
                            ColgramNotificationCenter.notifyOtaEvent(
                                    "Доступно обновление Colgram " + resolvedTag,
                                    "Нажмите, чтобы открыть Colgram и установить новую версию.");
                            final String fTag = resolvedTag;
                            final String fTitle = resolvedTitle;
                            final String fApkUrl = apkUrl;
                            postToMain(() -> callback.onUpdateAvailable(fTag, fTitle, fApkUrl));
                            return;
                        }
                        postToMain(callback::onUpToDate);
                        return;
                    }

                    if (lastHttpCode != 0 && lastHttpCode != 200 && lastHttpCode != 404) {
                        final int errCode = lastHttpCode;
                        String msg = (errCode == 403 || errCode == 429)
                                ? "Лимит GitHub API (HTTP " + errCode + ") — повторите чуть позже"
                                : ("Сервер вернул код " + errCode);
                        postToMain(() -> callback.onError(msg));
                        return;
                    }
                    postToMain(callback::onUpToDate);
                    return;
                }

                String tagName = release.optString("tag_name", "").trim();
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
                            apkAssets.add(new ColgramUpdatePolicy.ApkAsset(name, dl, asset.optLong("size", -1L)));
                        } else if (low.endsWith(".sha256")) {
                            shaByName.put(low, dl);
                        } else if ("sha256sums.txt".equals(low)) {
                            shaSumsUrl = dl;
                        }
                    }
                }

                ColgramUpdatePolicy.ApkAsset bestApk = ColgramUpdatePolicy.pickBestApkAsset(
                        apkAssets, Build.SUPPORTED_ABIS, wantKoliti);
                String shaAssetUrl = null;
                if (bestApk != null) {
                    String exactKey = (bestApk.name + ".sha256").toLowerCase(Locale.US);
                    shaAssetUrl = shaByName.containsKey(exactKey) ? shaByName.get(exactKey) : shaSumsUrl;
                }
                String apkDownloadUrl = bestApk != null ? bestApk.downloadUrl : null;
                long apkSizeBytes = bestApk != null ? bestApk.sizeBytes : -1L;

                if (apkDownloadUrl != null && isNewerTag(tagName, currentVersion)) {
                    String expectedSha = resolveExpectedSha256(shaAssetUrl, body, bestApk.name);
                    if (expectedSha == null && shaSumsUrl != null && !shaSumsUrl.equals(shaAssetUrl)) {
                        expectedSha = resolveExpectedSha256(shaSumsUrl, body, bestApk.name);
                    }
                    if (expectedSha != null) {
                        EXPECTED_SHA256_BY_URL.put(apkDownloadUrl, expectedSha);
                    }
                    if (apkSizeBytes > 0L) {
                        EXPECTED_SIZE_BY_URL.put(apkDownloadUrl, apkSizeBytes);
                    }
                    pendingUpdate = new PendingUpdate(
                            tagName, body, apkDownloadUrl, expectedSha, apkSizeBytes,
                            shaAssetUrl != null ? shaAssetUrl : shaSumsUrl);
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

    /** Queries upstream DrKLO/Telegram (gradle.properties, recent commits, tags, and tags.atom). */
    public static void checkUpstreamTelegramUpdate(final String currentVersion, final UpstreamCheckCallback callback) {
        if (callback == null) return;
        executor.execute(() -> {
            try {
                String bestTag = null;
                int lastCode = 0;
                // 1. Direct gradle.properties on master (zero GitHub API rate limit, works even when tags stop!)
                try {
                    ColgramHttp.Response propsResp = ColgramHttp.get(
                            "https://raw.githubusercontent.com/" + UPSTREAM_REPO + "/master/gradle.properties");
                    lastCode = propsResp.code;
                    if (propsResp.code >= 200 && propsResp.code < 300 && propsResp.body != null) {
                        String ver = ColgramUpdatePolicy.parseUpstreamVersionFromGradleProperties(propsResp.body);
                        if (ver != null && (bestTag == null || ColgramUpdatePolicy.compareSemver(ver, bestTag) > 0)) {
                            bestTag = ver;
                        }
                    }
                } catch (Throwable ignored) {}

                // 2. Recent commits ("update to 13.4.6 (7412)")
                try {
                    ColgramHttp.Response commitsResp = ColgramHttp.get(
                            "https://api.github.com/repos/" + UPSTREAM_REPO + "/commits?per_page=20");
                    lastCode = commitsResp.code;
                    if (commitsResp.code >= 200 && commitsResp.code < 300 && commitsResp.body != null) {
                        JSONArray arr = new JSONArray(commitsResp.body);
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject item = arr.optJSONObject(i);
                            if (item == null) continue;
                            JSONObject c = item.optJSONObject("commit");
                            String msg = c != null ? c.optString("message", "") : "";
                            String ver = ColgramUpdatePolicy.parseCommitUpdateVersion(msg);
                            if (ver != null && (bestTag == null || ColgramUpdatePolicy.compareSemver(ver, bestTag) > 0)) {
                                bestTag = ver;
                            }
                        }
                    }
                } catch (Throwable ignored) {}

                // 3. Git tags API
                try {
                    ColgramHttp.Response resp = ColgramHttp.get(
                            "https://api.github.com/repos/" + UPSTREAM_REPO + "/tags?per_page=15");
                    if (lastCode == 0) lastCode = resp.code;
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

                // 4. tags.atom fallback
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

    private static boolean hasMatchingEditionApkAsset(JSONArray assets, boolean wantKoliti) {
        if (assets == null) return false;
        List<ColgramUpdatePolicy.ApkAsset> apks = new ArrayList<>();
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            String dl = asset.optString("browser_download_url", "");
            if (name.toLowerCase(Locale.US).endsWith(".apk") && !dl.isEmpty()) {
                apks.add(new ColgramUpdatePolicy.ApkAsset(name, dl, asset.optLong("size", -1L)));
            }
        }
        return ColgramUpdatePolicy.pickBestApkAsset(apks, Build.SUPPORTED_ABIS, wantKoliti) != null;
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

    private static String deriveSiblingAssetUrl(String apkUrl, String siblingName) {
        if (apkUrl == null || siblingName == null || siblingName.isEmpty()) return null;
        int q = apkUrl.indexOf('?');
        String clean = q >= 0 ? apkUrl.substring(0, q) : apkUrl;
        int slash = clean.lastIndexOf('/');
        if (slash <= 8) return null;
        return clean.substring(0, slash + 1) + siblingName;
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

    public static String extractSha256FromText(String text, String assetName) {
        return ColgramUpdatePolicy.extractSha256FromText(text, assetName);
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
        long cachedSize = cachedSizeFor(apkUrl);
        downloadAndInstall(context, apkUrl, versionName, cachedSha, null, cachedSize, null);
    }

    /** Downloads the APK file through ColgramHttp bypass routes, verifies SHA-256, and launches installer. */
    public static void downloadAndInstall(final Context context, final String apkUrl,
                                          final String versionName, final String expectedSha256) {
        long cachedSize = cachedSizeFor(apkUrl);
        downloadAndInstall(context, apkUrl, versionName, expectedSha256, null, cachedSize, null);
    }

    /** Downloads the APK resumably into {@code colgram_ota}, publishing progress to listener & Notification. */
    public static void downloadAndInstall(
            final Context context,
            final String apkUrl,
            final String versionName,
            final String expectedSha256,
            final DownloadProgressListener listener
    ) {
        long cachedSize = cachedSizeFor(apkUrl);
        downloadAndInstall(context, apkUrl, versionName, expectedSha256, null, cachedSize, listener);
    }

    /** Full OTA entrypoint resolving optional .sha256 asset URL before parallel resumable download. */
    public static void downloadAndInstall(
            final Context context,
            final String apkUrl,
            final String versionName,
            final String expectedSha256,
            final String sha256Url,
            final DownloadProgressListener listener
    ) {
        long cachedSize = cachedSizeFor(apkUrl);
        downloadAndInstall(context, apkUrl, versionName, expectedSha256, sha256Url, cachedSize, listener);
    }

    /** Full OTA entrypoint with known expectedTotalBytes for immediate determinate progress bar. */
    public static void downloadAndInstall(
            final Context context,
            final String apkUrl,
            final String versionName,
            final String expectedSha256,
            final String sha256Url,
            final long expectedTotalBytes,
            final DownloadProgressListener listener
    ) {
        if (context == null || apkUrl == null || apkUrl.trim().isEmpty()) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        final String displayVersion = versionName == null || versionName.trim().isEmpty() ? "Colgram" : versionName.trim();
        final long effectiveHintSize = expectedTotalBytes > 0L ? expectedTotalBytes : cachedSizeFor(apkUrl);
        if (effectiveHintSize > 0L) {
            EXPECTED_SIZE_BY_URL.put(apkUrl, effectiveHintSize);
        }
        if (!DOWNLOAD_ACTIVE.compareAndSet(false, true)) {
            if (listener != null) {
                attachProgressListener(listener);
            }
            return;
        }
        resetProgressNotificationThrottle();
        activeProgressListener = listener;
        CANCEL_REQUESTED.set(false);
        final ColgramParallelDownloader.CancelToken cancelToken = new ColgramParallelDownloader.CancelToken();
        ACTIVE_CANCEL_TOKEN.set(cancelToken);

        String initPrimary = effectiveHintSize > 0L
                ? ColgramUpdatePolicy.formatSizeAndPercent(0L, effectiveHintSize)
                : "Подключение к серверу…";
        activeSnapshot = new DownloadSnapshot(
                true, displayVersion, effectiveHintSize > 0L ? 0 : -1,
                0L, effectiveHintSize, 0L, PARALLEL_STREAMS,
                initPrimary, "Подключение к каналу загрузки…",
                apkUrl, expectedSha256, sha256Url);
        notifyListenerDetailedProgress(
                effectiveHintSize > 0L ? 0 : -1, 0L, effectiveHintSize, 0L, PARALLEL_STREAMS,
                initPrimary, "Подключение к каналу загрузки…");

        if (listener == null) {
            postToMain(() -> Toast.makeText(
                    appCtx, "Загрузка " + displayVersion + " через защищённый канал...", Toast.LENGTH_SHORT).show());
        }
        updateProgressNotification(appCtx, displayVersion, effectiveHintSize > 0L ? 0 : -1,
                "Подключение к каналу загрузки…", true);
        downloadViaColgramHttpResumable(
                appCtx, apkUrl, displayVersion, expectedSha256, sha256Url, effectiveHintSize, cancelToken);
    }

    private static long cachedSizeFor(String apkUrl) {
        if (apkUrl == null) return -1L;
        Long v = EXPECTED_SIZE_BY_URL.get(apkUrl);
        return v != null && v > 0L ? v : -1L;
    }

    public static boolean isFailClosedIntegrityEnforced() {
        return true;
    }

    public static boolean isValidSha256Hex(String sha) {
        if (sha == null || sha.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = sha.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    @SuppressWarnings("deprecation")
    private static java.util.Set<String> extractSigningCertDigests(android.content.pm.PackageInfo pi) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (pi == null) return out;
        try {
            android.content.pm.Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
                sigs = pi.signingInfo.hasMultipleSigners()
                        ? pi.signingInfo.getApkContentsSigners()
                        : pi.signingInfo.getSigningCertificateHistory();
            }
            if ((sigs == null || sigs.length == 0) && pi.signatures != null) {
                sigs = pi.signatures;
            }
            if (sigs == null) return out;
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (android.content.pm.Signature sig : sigs) {
                if (sig == null) continue;
                byte[] digest = md.digest(sig.toByteArray());
                md.reset();
                StringBuilder hex = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    hex.append(String.format(java.util.Locale.US, "%02x", b & 0xFF));
                }
                out.add(hex.toString());
            }
        } catch (Throwable ignored) {}
        return out;
    }

    @SuppressWarnings("deprecation")
    static boolean verifyApkSignerMatchesInstalled(Context ctx, File apkFile) {
        if (ctx == null || apkFile == null || !apkFile.isFile()) return false;
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                    ? (android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                            | android.content.pm.PackageManager.GET_SIGNATURES)
                    : android.content.pm.PackageManager.GET_SIGNATURES;
            android.content.pm.PackageInfo installed = pm.getPackageInfo(ctx.getPackageName(), flags);
            android.content.pm.PackageInfo archive = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), flags);
            if (installed == null || archive == null) return false;
            if (archive.packageName != null && !archive.packageName.equals(ctx.getPackageName())) {
                return false;
            }
            java.util.Set<String> installedDigests = extractSigningCertDigests(installed);
            java.util.Set<String> archiveDigests = extractSigningCertDigests(archive);
            if (installedDigests.isEmpty() || archiveDigests.isEmpty()) return false;
            for (String d : archiveDigests) {
                if (installedDigests.contains(d)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            try {
                android.util.Log.w("ColgramUpdater", "verifyApkSignerMatchesInstalled failed: " + t.getMessage());
            } catch (Throwable ignored) {}
            return false;
        }
    }

    public static boolean hasUnverifiedPendingApk(Context ctx) {
        if (ctx == null) return false;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String path = sp.getString(KEY_PENDING_APK_PATH, null);
            if (path == null || path.isEmpty()) return false;
            String sha = sp.getString(KEY_PENDING_APK_SHA256, null);
            return !isValidSha256Hex(sha);
        } catch (Throwable ignored) {
            return false;
        }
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
            if (!isValidSha256Hex(expectedSha)) {
                // Fail closed: never launch PackageInstaller for an unverified APK.
                //noinspection ResultOfMethodCallIgnored
                apk.delete();
                clearPendingInstallPrefs(sp);
                return false;
            }
            if (!PENDING_INSTALL_VERIFYING.compareAndSet(false, true)) {
                return false;
            }
            try {
                executor.execute(() -> {
                    try {
                        String actual = sha256Hex(apk);
                        if (actual == null || !actual.equalsIgnoreCase(expectedSha)
                                || !verifyApkSignerMatchesInstalled(appCtx, apk)) {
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
        return cleanupStaleUpdateApksInternal(context, maxAgeMs, false);
    }

    private static long cleanupStaleUpdateApksInternal(Context context, long maxAgeMs, boolean allowDuringActiveDownload) {
        if (context == null || (!allowDuringActiveDownload && DOWNLOAD_ACTIVE.get())) return 0L;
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
                boolean isOtaFile = name.endsWith(".apk")
                        || name.endsWith(".apk.tmp")
                        || name.endsWith(".apk.part")
                        || name.endsWith(".apk.part.state")
                        || name.endsWith(".apk.part.state.tmp");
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
            final String sha256Url,
            final long expectedTotalBytes,
            final ColgramParallelDownloader.CancelToken cancelToken
    ) {
        downloadExecutor.execute(() -> {
            // Run stale APK cleanup off the UI thread before staging new OTA chunks.
            try {
                cleanupStaleUpdateApksInternal(ctx, 0L, true);
            } catch (Throwable ignored) {}
            File otaDir = resolveOtaDir(ctx);
            String assetName = deriveAssetFileName(apkUrl);
            File finalApk = new File(otaDir, assetName);
            File partFile = new File(otaDir, derivePartFileName(assetName, versionName, apkUrl));
            File stateFile = ColgramParallelDownloader.stateFileFor(partFile);
            // Remove stale .apk.part / .state files belonging to other versions so partial bytes never mix.
            try {
                File[] existing = otaDir.listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        if (f == null || !f.isFile()) continue;
                        String n = f.getName();
                        boolean otherPart = n.endsWith(".apk.part") && !n.equals(partFile.getName());
                        boolean otherState = (n.endsWith(".apk.part.state") || n.endsWith(".apk.part.state.tmp"))
                                && !n.equals(stateFile.getName());
                        if (otherPart || otherState) {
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
                if (expectedSha == null || expectedSha.isEmpty()) {
                    String exactShaUrl = deriveSiblingAssetUrl(apkUrl, assetName + ".sha256");
                    expectedSha = resolveExpectedSha256(exactShaUrl, null, assetName);
                }
                if (expectedSha == null || expectedSha.isEmpty()) {
                    String sumsUrl = deriveSiblingAssetUrl(apkUrl, "SHA256SUMS.txt");
                    expectedSha = resolveExpectedSha256(sumsUrl, null, assetName);
                }
                if (!isValidSha256Hex(expectedSha)) {
                    // Fail closed before downloading: refuse to fetch an APK without a valid SHA-256 digest.
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    stateFile.delete();
                    updateProgressNotification(ctx, versionName, 0, "Отклонено: отсутствует SHA-256", false);
                    ColgramNotificationCenter.notifyOtaEvent(
                            "Обновление Colgram " + versionName + " отклонено",
                            "Релиз не содержит контрольной суммы SHA-256");
                    boolean hadListener = notifyListenerComplete(false, null,
                            "Обновление отклонено: отсутствует контрольная сумма SHA-256");
                    if (!hadListener) {
                        postToMain(() -> Toast.makeText(
                                ctx, "Обновление отклонено: отсутствует SHA-256", Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                EXPECTED_SHA256_BY_URL.put(apkUrl, expectedSha);

                if (finalApk.isFile()) {
                    long len = finalApk.length();
                    String donePrimary = ColgramUpdatePolicy.formatSizeAndPercent(len, len);
                    notifyListenerDetailedProgress(100, len, len, 0L, 1, donePrimary, "Проверка целостности SHA-256…");
                    String existingSha = sha256Hex(finalApk);
                    if (existingSha != null && existingSha.equalsIgnoreCase(expectedSha)) {
                        notifyListenerDetailedProgress(100, len, len, 0L, 1, donePrimary, "Файл проверен");
                        finishDownloadSuccess(ctx, finalApk, versionName, expectedSha);
                        return;
                    }
                    //noinspection ResultOfMethodCallIgnored
                    finalApk.delete();
                }

                ColgramParallelDownloader.Options opts = new ColgramParallelDownloader.Options();
                opts.maxChunks = PARALLEL_STREAMS;
                opts.minParallelBytes = ColgramUpdatePolicy.MIN_PARALLEL_BYTES;
                opts.hintTotalBytes = expectedTotalBytes;
                opts.connectTimeoutMs = 20_000;
                opts.readTimeoutMs = 45_000;
                opts.perChunkRetries = 4;
                opts.singleStreamRetries = MAX_OTA_ATTEMPTS;
                opts.allowDirectFallback = !ColgramConfig.isMaxAnonymityEnabled();
                opts.preferDirectFirst = false;

                ColgramParallelDownloader.StreamOpener opener = new ColgramParallelDownloader.StreamOpener() {
                    @Override
                    public ColgramHttp.BinaryStreamProbe probe(
                            String url, int connectMs, int readMs, boolean directOnly) throws IOException {
                        return ColgramHttp.probeBinaryStream(url, connectMs, readMs, directOnly);
                    }

                    @Override
                    public HttpURLConnection open(
                            String url, int connectMs, int readMs, boolean directOnly, String rangeHeader) throws IOException {
                        return ColgramHttp.openConnectedBinaryStream(url, connectMs, readMs, directOnly, rangeHeader);
                    }
                };

                final String finalExpectedSha = expectedSha;
                ColgramParallelDownloader.Result result = ColgramParallelDownloader.download(
                        apkUrl,
                        partFile,
                        opts,
                        opener,
                        cancelToken,
                        (pct, downloaded, total, bytesPerSec, streams, routeLabel) -> {
                            String primaryLine = ColgramUpdatePolicy.formatSizeAndPercent(downloaded, total);
                            String speedEta = ColgramUpdatePolicy.formatSpeedAndEta(downloaded, total, bytesPerSec);
                            String streamTag = streams > 1 ? (streams + " потока") : routeLabel;
                            String secondaryLine = speedEta.isEmpty()
                                    ? streamTag
                                    : (speedEta + " · " + streamTag);
                            activeSnapshot = new DownloadSnapshot(
                                    true, versionName, pct, downloaded, total, bytesPerSec,
                                    streams, primaryLine, secondaryLine, apkUrl, finalExpectedSha, sha256Url);
                            notifyListenerDetailedProgress(
                                    pct, downloaded, total, bytesPerSec, streams, primaryLine, secondaryLine);
                            String notifText = ColgramUpdatePolicy.formatDownloadProgressWithEta(
                                    downloaded, total, bytesPerSec);
                            updateProgressNotification(ctx, versionName, pct, notifText, true);
                        }
                );

                if (CANCEL_REQUESTED.get() || cancelToken.isCancelled()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    stateFile.delete();
                    updateProgressNotification(ctx, versionName, 0, "Загрузка отменена", false);
                    notifyListenerComplete(false, null, "Загрузка отменена");
                    return;
                }

                long doneSize = result.totalBytes > 0L ? result.totalBytes : partFile.length();
                String verifyPrimary = ColgramUpdatePolicy.formatSizeAndPercent(doneSize, doneSize);
                notifyListenerDetailedProgress(100, doneSize, doneSize, 0L, result.streamCount,
                        verifyPrimary, "Проверка целостности SHA-256…");
                updateProgressNotification(ctx, versionName, 100, "Проверка SHA-256…", true);
                String actual = sha256Hex(partFile);
                if (actual == null || !actual.equalsIgnoreCase(expectedSha)) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    stateFile.delete();
                    updateProgressNotification(ctx, versionName, 0, "Ошибка SHA-256: файл повреждён", false);
                    ColgramNotificationCenter.notifyOtaEvent(
                            "Ошибка обновления Colgram " + versionName,
                            "Контрольная сумма SHA-256 не совпала");
                    boolean hadListener = notifyListenerComplete(false, null, "Контрольная сумма SHA-256 не совпала");
                    if (!hadListener) {
                        postToMain(() -> Toast.makeText(
                                ctx, "Ошибка SHA-256: файл обновления повреждён", Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                if (!verifyApkSignerMatchesInstalled(ctx, partFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    stateFile.delete();
                    updateProgressNotification(ctx, versionName, 0, "Ошибка подписи APK", false);
                    ColgramNotificationCenter.notifyOtaEvent(
                            "Ошибка обновления Colgram " + versionName,
                            "Подпись загруженного APK не совпадает с установленным приложением");
                    boolean hadListener = notifyListenerComplete(false, null,
                            "Подпись APK не совпадает с установленным приложением");
                    if (!hadListener) {
                        postToMain(() -> Toast.makeText(
                                ctx, "Ошибка безопасности: подпись APK не совпадает", Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                if (finalApk.exists() && !finalApk.delete()) {
                    throw new IOException("Не удалось заменить " + finalApk.getName());
                }
                if (!partFile.renameTo(finalApk)) {
                    throw new IOException("Не удалось переименовать " + partFile.getName());
                }
                //noinspection ResultOfMethodCallIgnored
                stateFile.delete();
                finishDownloadSuccess(ctx, finalApk, versionName, expectedSha);
            } catch (Throwable t) {
                if (CANCEL_REQUESTED.get() || cancelToken.isCancelled()) {
                    //noinspection ResultOfMethodCallIgnored
                    partFile.delete();
                    //noinspection ResultOfMethodCallIgnored
                    stateFile.delete();
                    updateProgressNotification(ctx, versionName, 0, "Загрузка отменена", false);
                    notifyListenerComplete(false, null, "Загрузка отменена");
                } else {
                    String msg = t.getMessage() != null ? t.getMessage() : t.toString();
                    updateProgressNotification(ctx, versionName, 0, "Ошибка: " + msg, false);
                    ColgramNotificationCenter.notifyOtaEvent(
                            "Ошибка обновления Colgram " + versionName,
                            "Загрузка не завершилась: " + msg);
                    boolean hadListener = notifyListenerComplete(false, null, "Загрузка не завершилась: " + msg);
                    if (!hadListener) {
                        postToMain(() -> Toast.makeText(
                                ctx, "Загрузка обновления не завершилась: " + msg, Toast.LENGTH_LONG).show());
                    }
                }
            } finally {
                ACTIVE_CANCEL_TOKEN.compareAndSet(cancelToken, null);
                activeSnapshot = null;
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
        postDownloadReadyNotification(ctx, versionName);
        notifyListenerComplete(true, finalApk, "Готово к установке");
        postToMain(() -> installApk(ctx, finalApk));
    }

    private static void postDownloadReadyNotification(Context ctx, String versionName) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                if (OTA_CHANNEL_CREATED.compareAndSet(false, true)) {
                    try {
                        NotificationChannel ch = new NotificationChannel(
                                OTA_CHANNEL_ID, "Обновления Colgram", NotificationManager.IMPORTANCE_LOW);
                        nm.createNotificationChannel(ch);
                    } catch (Throwable channelErr) {
                        OTA_CHANNEL_CREATED.set(false);
                    }
                }
                b = new Notification.Builder(ctx, OTA_CHANNEL_ID);
            } else {
                //noinspection deprecation
                b = new Notification.Builder(ctx);
            }
            Intent openIntent = new Intent();
            openIntent.setClassName(ctx.getPackageName(), "org.telegram.ui.LaunchActivity");
            openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            openIntent.putExtra(EXTRA_OPEN_OTA_INSTALL, true);
            int piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                piFlags |= android.app.PendingIntent.FLAG_IMMUTABLE;
            }
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                    ctx, OTA_NOTIFICATION_ID, openIntent, piFlags);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Colgram " + versionName + " готово к установке")
                    .setContentText("Нажмите, чтобы установить загруженное обновление.")
                    .setContentIntent(pi)
                    .setOnlyAlertOnce(true)
                    .setOngoing(false)
                    .setAutoCancel(true);
            nm.notify(OTA_NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {}
    }

    private static void notifyListenerDetailedProgress(
            int pct, long done, long total, long bytesPerSec, int streams,
            String primaryLine, String secondaryLine) {
        DownloadProgressListener l = activeProgressListener;
        if (l == null) return;
        final String combined = (secondaryLine == null || secondaryLine.isEmpty())
                ? primaryLine
                : (primaryLine + "\n" + secondaryLine);
        postToMain(() -> {
            try {
                if (l instanceof ExtendedDownloadProgressListener) {
                    ((ExtendedDownloadProgressListener) l).onDetailedProgress(
                            pct, done, total, bytesPerSec, streams, primaryLine, secondaryLine);
                }
                l.onProgress(pct, done, total, combined);
            } catch (Throwable ignored) {}
        });
    }

    private static boolean notifyListenerComplete(boolean success, File apk, String msg) {
        DownloadProgressListener l = activeProgressListener;
        activeProgressListener = null;
        if (l == null) return false;
        postToMain(() -> {
            try {
                l.onComplete(success, apk, msg);
            } catch (Throwable ignored) {}
        });
        return true;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean OTA_CHANNEL_CREATED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Object OTA_NOTIFY_LOCK = new Object();
    private static final long PROGRESS_NOTIFY_MIN_INTERVAL_MS = 250L;
    private static final int PROGRESS_NOTIFY_MIN_PCT_DELTA = 2;
    private static long lastProgressNotifyMs = 0L;
    private static int lastProgressNotifyPct = Integer.MIN_VALUE;
    private static boolean lastProgressNotifyOngoing = false;

    private static void resetProgressNotificationThrottle() {
        synchronized (OTA_NOTIFY_LOCK) {
            lastProgressNotifyMs = 0L;
            lastProgressNotifyPct = Integer.MIN_VALUE;
            lastProgressNotifyOngoing = false;
        }
    }

    static boolean shouldDispatchProgressNotification(
            long nowMs,
            int pct,
            boolean ongoing,
            long prevNotifyMs,
            int prevPct,
            boolean prevOngoing) {
        if (!ongoing || !prevOngoing || pct < 0 || pct >= 100 || prevPct < 0) {
            return true;
        }
        if (prevNotifyMs <= 0L || nowMs < prevNotifyMs) {
            return true;
        }
        if ((nowMs - prevNotifyMs) >= PROGRESS_NOTIFY_MIN_INTERVAL_MS) {
            return true;
        }
        return Math.abs(pct - prevPct) >= PROGRESS_NOTIFY_MIN_PCT_DELTA;
    }

    private static long nowElapsedSafeMs() {
        try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static void updateProgressNotification(
            Context ctx, String versionName, int pct, String status, boolean ongoing) {
        try {
            int clampedPct = pct < 0 ? -1 : Math.max(0, Math.min(100, pct));
            long nowMs = nowElapsedSafeMs();
            synchronized (OTA_NOTIFY_LOCK) {
                if (!shouldDispatchProgressNotification(
                        nowMs, clampedPct, ongoing,
                        lastProgressNotifyMs, lastProgressNotifyPct, lastProgressNotifyOngoing)) {
                    return;
                }
                lastProgressNotifyMs = nowMs;
                lastProgressNotifyPct = clampedPct;
                lastProgressNotifyOngoing = ongoing;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                if (OTA_CHANNEL_CREATED.compareAndSet(false, true)) {
                    try {
                        NotificationChannel ch = new NotificationChannel(
                                OTA_CHANNEL_ID, "Обновления Colgram", NotificationManager.IMPORTANCE_LOW);
                        nm.createNotificationChannel(ch);
                    } catch (Throwable channelErr) {
                        OTA_CHANNEL_CREATED.set(false);
                    }
                }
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
                b.setProgress(100, Math.max(0, Math.min(100, clampedPct)), clampedPct < 0);
            } else {
                b.setProgress(0, 0, false);
            }
            nm.notify(OTA_NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {}
    }

    private static void cancelProgressNotification(Context ctx) {
        resetProgressNotificationThrottle();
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
                Activity fg = ColgramUiBridge.currentActivity();
                if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
                    fg.startActivity(perm);
                } else {
                    context.startActivity(perm);
                }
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
            Activity fg = ColgramUiBridge.currentActivity();
            Context launchCtx = (fg != null && !fg.isFinishing() && !fg.isDestroyed()) ? fg : context;
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (!(launchCtx instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Uri contentUri = resolveFileProviderUri(context, apkFile);
                intent.setDataAndType(contentUri, "application/vnd.android.package-archive");
            } else {
                intent.setDataAndType(Uri.fromFile(apkFile), "application/vnd.android.package-archive");
            }
            launchCtx.startActivity(intent);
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
