package org.colgram.core;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.File;

/**
 * ColgramStorageSandbox — Isolates Telegram's storage and file handling
 * into a dedicated, app-scoped sandboxed folder, preventing MediaStore scanning
 * of device media or leaks of user files into the phone Gallery / Downloads.
 */
public class ColgramStorageSandbox {

    private static final String TAG = "ColgramStorageSandbox";
    private static final String[] SANDBOX_SUBDIRS = new String[]{
            "Images",
            "Audio",
            "Video",
            "Documents",
            "Cache",
            "Files",
            "Stories",
            "Plugins",
            "Images" + File.separator + "Public",
            "Video" + File.separator + "Public",
            ".colgram_cas"
    };

    private static volatile File sandboxRoot;
    private static volatile File cacheRoot;
    private static volatile boolean rootResolved;
    private static volatile String resolvedConfigKey;
    private static final java.util.concurrent.ConcurrentHashMap<Integer, File> sandboxedDirCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile File sandboxedDirCacheRoot;
    private static volatile File ensuredCacheRootFile;
    private static volatile File cachedCasDir;
    private static volatile File cachedCasDirRoot;
    private static volatile File cachedShadowPreviewsDir;
    private static volatile File cachedShadowPreviewsFilesDir;
    private static volatile String lastWritableProbePath;
    private static volatile boolean lastWritableProbeResult;

    private static void invalidateResolvedDirCaches() {
        sandboxedDirCache.clear();
        sandboxedDirCacheRoot = null;
        ensuredCacheRootFile = null;
        cachedCasDir = null;
        cachedCasDirRoot = null;
        cachedShadowPreviewsDir = null;
        cachedShadowPreviewsFilesDir = null;
    }

    private static boolean isExternalStorageMounted(File externalBase) {
        if (externalBase == null) return false;
        try {
            String state = android.os.Build.VERSION.SDK_INT >= 21
                    ? Environment.getExternalStorageState(externalBase)
                    : Environment.getExternalStorageState();
            return state == null || Environment.MEDIA_MOUNTED.equals(state);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static File resolveEffectiveRootLocked(Context appCtx, boolean sandboxOn, String name) {
        File externalBase = null;
        try {
            externalBase = appCtx.getExternalFilesDir(null);
        } catch (Throwable ignored) {}
        File externalCandidate = externalBase != null
                ? (sandboxOn ? new File(externalBase, name) : externalBase)
                : null;
        if (externalCandidate != null
                && isExternalStorageMounted(externalBase)
                && canUseRootFast(externalCandidate)) {
            return externalCandidate;
        }

        File internalBase = null;
        try {
            internalBase = appCtx.getFilesDir();
        } catch (Throwable ignored) {}
        File internalCandidate = internalBase != null
                ? (sandboxOn ? new File(internalBase, name) : internalBase)
                : null;
        if (internalCandidate != null && canUseRootFast(internalCandidate)) {
            return internalCandidate;
        }
        return internalCandidate != null ? internalCandidate : externalCandidate;
    }

    public static void init(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;

        // Deterministic, single-root binding resolved once under lock before any caller receives a path:
        // never flip mid-startup between external storage and internal filesDir, and never fall back
        // to public Environment.DIRECTORY_DOCUMENTS (which leaked cached media into MediaStore).
        final String rawName = ColgramConfig.getCustomStorageDir();
        final String name = (rawName == null || rawName.trim().isEmpty()) ? "Colgram" : rawName.trim();
        final boolean sandboxOn = ColgramConfig.isSandboxStorageEnabled();
        final String configKey = (sandboxOn ? "1:" : "0:") + name;

        final File effectiveRoot;
        final File effectiveCache;
        synchronized (ColgramStorageSandbox.class) {
            if (rootResolved && sandboxRoot != null && cacheRoot != null && configKey.equals(resolvedConfigKey)) {
                return;
            }
            effectiveRoot = resolveEffectiveRootLocked(appCtx, sandboxOn, name);
            effectiveCache = effectiveRoot != null
                    ? new File(effectiveRoot, "Cache")
                    : new File(appCtx.getCacheDir(), "Colgram");
            boolean changed = !samePath(sandboxRoot, effectiveRoot) || !samePath(cacheRoot, effectiveCache);
            if (changed) {
                invalidateResolvedDirCaches();
            }
            sandboxRoot = effectiveRoot;
            cacheRoot = effectiveCache;
            sandboxedDirCacheRoot = effectiveRoot;
            resolvedConfigKey = configKey;
            rootResolved = effectiveRoot != null && effectiveCache != null;
        }

        // Run .nomedia creation, storage index init & MediaScanner silencing strictly off the UI thread.
        // Background setup must never mutate sandboxRoot or cacheRoot after publication.
        Thread t = new Thread(() -> {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {}
            try {
                ensureDirWithNoMedia(effectiveRoot);
                ensureDirWithNoMedia(effectiveCache);
                if (effectiveCache != null && cacheRoot == effectiveCache) {
                    ensuredCacheRootFile = effectiveCache;
                }
                if (effectiveRoot != null) {
                    ensureAllSubdirsWithNoMedia(effectiveRoot);
                }
                ColgramStorageIndex.init(appCtx.getFilesDir());
                silenceLegacyPublicDocumentsDir(appCtx, name);
                if (effectiveCache != null) {
                    Log.i(TAG, "media sandbox=" + (effectiveRoot != null ? effectiveRoot.getAbsolutePath() : "null")
                            + " cache=" + effectiveCache.getAbsolutePath());
                }
            } catch (Throwable ignored) {}
        }, "colgram-sandbox-init");
        t.setDaemon(true);
        t.start();
    }

    private static boolean samePath(File a, File b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.getAbsolutePath().equals(b.getAbsolutePath());
    }

    /** Cached background root readiness check; only writes a probe file if the directory had to be created. */
    private static boolean canUseRootFast(File dir) {
        if (dir == null) return false;
        try {
            String path = dir.getAbsolutePath();
            if (path.equals(lastWritableProbePath)) {
                return lastWritableProbeResult;
            }
            boolean ok;
            if (dir.exists()) {
                ok = dir.isDirectory() && dir.canWrite();
            } else {
                ok = isWritable(dir);
            }
            lastWritableProbePath = path;
            lastWritableProbeResult = ok;
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Ensures directory exists and contains a .nomedia marker so Android MediaStore never indexes it. */
    public static void ensureDirWithNoMedia(File dir) {
        ensureDirWithNoMediaCreated(dir);
    }

    /**
     * Ensures {@code dir} exists with a {@code .nomedia} marker.
     * @return {@code true} ONLY when a brand-new {@code .nomedia} file was created on this call.
     */
    private static boolean ensureDirWithNoMediaCreated(File dir) {
        if (dir == null) return false;
        try {
            if (!dir.exists()) {
                dir.mkdirs();
            }
            if (dir.isDirectory()) {
                File noMedia = new File(dir, ".nomedia");
                if (!noMedia.exists()) {
                    try {
                        if (noMedia.createNewFile()) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(noMedia)) {
                            // empty marker
                            return true;
                        } catch (Throwable ignored2) {}
                    }
                    return noMedia.exists();
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static void ensureAllSubdirsWithNoMedia(File root) {
        if (root == null) return;
        ensureDirWithNoMedia(root);
        for (String sub : SANDBOX_SUBDIRS) {
            ensureDirWithNoMedia(new File(root, sub));
        }
    }

    /**
     * Non-destructively drops .nomedia into legacy /sdcard/Documents/<name> and any existing
     * subdirectories if a prior install wrote there, then triggers MediaScannerConnection.scanFile
     * so Android's MediaProvider immediately unindexes those directories from Gallery/Downloads.
     */
    private static void silenceLegacyPublicDocumentsDir(Context appCtx, String name) {
        try {
            java.util.LinkedHashSet<String> scanPaths = new java.util.LinkedHashSet<>();
            File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            if (documentsDir != null) {
                File legacy = new File(documentsDir, name);
                if (legacy.exists() && legacy.isDirectory()) {
                    collectNoMediaScanPaths(legacy, scanPaths);
                    for (String sub : SANDBOX_SUBDIRS) {
                        File subDir = new File(legacy, sub);
                        if (subDir.exists() && subDir.isDirectory()) {
                            collectNoMediaScanPaths(subDir, scanPaths);
                        }
                    }
                    File[] children = legacy.listFiles();
                    if (children != null) {
                        for (File child : children) {
                            if (child != null && child.isDirectory()) {
                                collectNoMediaScanPaths(child, scanPaths);
                            }
                        }
                    }
                }
            }
            if (appCtx != null && ColgramConfig.isSandboxStorageEnabled()
                    && android.os.Build.VERSION.SDK_INT >= 21) {
                try {
                    File[] mediaDirs = appCtx.getExternalMediaDirs();
                    if (mediaDirs != null) {
                        for (File md : mediaDirs) {
                            if (md == null || !md.exists()) continue;
                            collectNoMediaScanPaths(md, scanPaths);
                            File tgDir = new File(md, "Telegram");
                            if (tgDir.exists() && tgDir.isDirectory()) {
                                collectNoMediaScanPaths(tgDir, scanPaths);
                                File[] tgChildren = tgDir.listFiles();
                                if (tgChildren != null) {
                                    for (File tc : tgChildren) {
                                        if (tc != null && tc.isDirectory()) {
                                            collectNoMediaScanPaths(tc, scanPaths);
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (appCtx != null && !scanPaths.isEmpty()) {
                android.media.MediaScannerConnection.scanFile(
                        appCtx,
                        scanPaths.toArray(new String[0]),
                        null,
                        null);
            }
        } catch (Throwable ignored) {}
    }

    private static void collectNoMediaScanPaths(File dir, java.util.Set<String> scanPaths) {
        if (dir == null) return;
        // Only wake Android MediaScannerConnection when a NEW .nomedia marker was actually created (CG64).
        if (!ensureDirWithNoMediaCreated(dir)) {
            return;
        }
        scanPaths.add(dir.getAbsolutePath());
        File noMedia = new File(dir, ".nomedia");
        if (noMedia.exists()) {
            scanPaths.add(noMedia.getAbsolutePath());
        }
    }

    /**
     * Does this directory exist (or can it be created) and accept a write?
     */
    private static boolean isWritable(File dir) {
        if (dir == null) return false;
        try {
            if (!dir.exists() && !dir.mkdirs()) return false;
            if (!dir.isDirectory()) return false;
            File probe = new File(dir, ".colgram-write-probe");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(probe)) {
                out.write(1);
            } catch (Throwable t) {
                return false;
            } finally {
                //noinspection ResultOfMethodCallIgnored
                probe.delete();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static File getSandboxRootDir(Context context) {
        File root = sandboxRoot;
        if (root == null && context != null) {
            init(context);
            root = sandboxRoot;
        }
        return root;
    }

    public static File getCacheRootDir(Context context) {
        File c = cacheRoot;
        if (c == null && context != null) {
            init(context);
            c = cacheRoot;
        }
        if (c != null && ensuredCacheRootFile != c) {
            ensureDirWithNoMedia(c);
            if (cacheRoot == c) {
                ensuredCacheRootFile = c;
            }
        }
        return c;
    }

    public static File getCasDirectory(Context context) {
        File root = getSandboxRootDir(context);
        if (root == null) return null;
        if (root == cachedCasDirRoot && cachedCasDir != null) {
            return cachedCasDir;
        }
        File cas = new File(root, ".colgram_cas");
        ensureDirWithNoMedia(cas);
        if (sandboxRoot == root) {
            cachedCasDirRoot = root;
            cachedCasDir = cas;
        }
        return cas;
    }

    /** Dedicated preview store inside files/colgram_vault/shadow_previews protected from cache eviction (cached). */
    public static File getShadowPreviewsDir(Context context) {
        if (context == null) return null;
        File filesDir = context.getFilesDir();
        if (filesDir == null) return null;
        File cached = cachedShadowPreviewsDir;
        if (cached != null && filesDir.equals(cachedShadowPreviewsFilesDir)) {
            return cached;
        }
        File vault = new File(filesDir, "colgram_vault");
        ensureDirWithNoMedia(vault);
        File previews = new File(vault, "shadow_previews");
        ensureDirWithNoMedia(previews);
        cachedShadowPreviewsFilesDir = filesDir;
        cachedShadowPreviewsDir = previews;
        return previews;
    }

    /** Returns all active non-overlapping sandbox and cache roots for unified disk cap scanning. */
    public static java.util.List<File> getAllSandboxDirectories(Context context) {
        java.util.List<File> dirs = new java.util.ArrayList<>();
        File root = getSandboxRootDir(context);
        String rootCanon = null;
        if (root != null) {
            dirs.add(root);
            try {
                rootCanon = root.getCanonicalPath();
            } catch (Throwable ignored) {
                rootCanon = root.getAbsolutePath();
            }
        }
        File cache = getCacheRootDir(context);
        if (cache != null) {
            String cacheCanon;
            try {
                cacheCanon = cache.getCanonicalPath();
            } catch (Throwable ignored) {
                cacheCanon = cache.getAbsolutePath();
            }
            boolean insideRoot = rootCanon != null
                    && (cacheCanon.equals(rootCanon) || cacheCanon.startsWith(rootCanon + File.separator));
            if (!insideRoot && !dirs.contains(cache)) {
                dirs.add(cache);
            }
        }
        return dirs;
    }

    /** Absolute path of the folder actually in effect, for display. */
    public static String getRootPath(Context context) {
        File root = getSandboxRootDir(context);
        return root != null ? root.getAbsolutePath() : "";
    }

    /**
     * Redirects Telegram's media directory lookup to the isolated sandbox folder.
     * Matches FileLoader.MEDIA_DIR_* constants accurately:
     * 0 = Images, 1 = Audio, 2 = Video, 3 = Documents, 4 = Cache, 5 = Files,
     * 6 = Stories, 100 = Images/Public, 101 = Video/Public.
     */
    public static File getSandboxedDirectory(Context context, int type) {
        File root = getSandboxRootDir(context);
        if (root == null) return null;
        if (type == 4) {
            return getCacheRootDir(context);
        }

        if (root != sandboxedDirCacheRoot) {
            sandboxedDirCache.clear();
            sandboxedDirCacheRoot = root;
        }
        File cached = sandboxedDirCache.get(type);
        if (cached != null) {
            return cached;
        }

        String subFolder;
        switch (type) {
            case 0:
                subFolder = "Images";
                break;
            case 1:
                subFolder = "Audio";
                break;
            case 2:
                subFolder = "Video";
                break;
            case 3:
                subFolder = "Documents";
                break;
            case 5:
                subFolder = "Files";
                break;
            case 6:
                subFolder = "Stories";
                break;
            case 100:
                subFolder = "Images" + File.separator + "Public";
                break;
            case 101:
                subFolder = "Video" + File.separator + "Public";
                break;
            default:
                subFolder = "Cache";
                break;
        }

        File dir = new File(root, subFolder);
        ensureDirWithNoMedia(dir);
        if (sandboxRoot == root && sandboxedDirCacheRoot == root) {
            File existing = sandboxedDirCache.putIfAbsent(type, dir);
            if (existing != null) {
                return existing;
            }
        }
        return dir;
    }

    /** Computes [fileCount, totalBytes] for a folder recursively (bounded depth) for UI display. */
    public static long[] computeDirStats(File dir) {
        long[] stats = new long[]{0L, 0L};
        accumulateStats(dir, stats, 0);
        return stats;
    }

    private static void accumulateStats(File dir, long[] stats, int depth) {
        if (dir == null || !dir.exists() || depth > 8) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child == null) continue;
            String name = child.getName();
            if (name.startsWith(".colgram-write-probe") || ".nomedia".equals(name)) continue;
            if (child.isDirectory()) {
                accumulateStats(child, stats, depth + 1);
            } else {
                stats[0]++;
                stats[1] += Math.max(0L, child.length());
            }
        }
    }

    /**
     * Checks if a requested path falls within the permitted sandbox boundary.
     * Prevents directory traversal attacks or unauthorized file indexing.
     */
    public static boolean isPathPermitted(Context context, String path) {
        if (!ColgramConfig.isSandboxStorageEnabled()) return true;
        if (path == null) return false;

        File root = getSandboxRootDir(context);
        if (root == null) return false;

        try {
            String canonicalRoot = root.getCanonicalPath();
            String canonicalPath = new File(path).getCanonicalPath();
            boolean inRoot = canonicalPath.equals(canonicalRoot)
                    || canonicalPath.startsWith(canonicalRoot + File.separator);
            File c = cacheRoot;
            if (c == null) return inRoot;
            String canonicalCache = c.getCanonicalPath();
            return inRoot || canonicalPath.equals(canonicalCache)
                    || canonicalPath.startsWith(canonicalCache + File.separator);
        } catch (Exception e) {
            return false;
        }
    }
}
