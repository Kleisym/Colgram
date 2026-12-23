package org.telegram.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.BitmapDrawable;
import android.media.AudioAttributes;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.util.LruCache;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.widget.Toast;

import androidx.annotation.NonNull;

import org.colgram.core.ColgramConfig;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.Stories.StoryViewer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight, looping, muted center-crop video wallpaper view and local wallpaper storage
 * helper for Colgram chats. Renders directly inside ChatActivity's background layer with
 * automatic lifecycle pause/resume, async MediaPlayer teardown, zero main-thread disk I/O,
 * and zero audio focus interruption.
 */
public final class ColgramVideoWallpaperView extends TextureView implements TextureView.SurfaceTextureListener {

    public interface WallpaperResolveCallback {
        void onResolved(boolean hasVideo, String videoPath, BitmapDrawable drawable, String loadedImagePath);
    }

    private static final int MAX_WALLPAPER_CACHE_KB = Math.min(32 * 1024, Math.max(8 * 1024, (int) (Runtime.getRuntime().maxMemory() / 1024 / 12)));
    private static final LruCache<String, Bitmap> WALLPAPER_BITMAP_CACHE = new LruCache<String, Bitmap>(MAX_WALLPAPER_CACHE_KB) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value == null ? 1 : Math.max(1, value.getByteCount() / 1024);
        }
    };
    private static final int MAX_PATH_META_CACHE = 256;
    private static final ConcurrentHashMap<String, Boolean> FILE_EXISTS_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> VIDEO_POSTER_PATH_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Float> VIDEO_FPS_CACHE = new ConcurrentHashMap<>();
    private static final long OCCLUSION_RECHECK_MS = 5_000L;
    private static final int MAX_OCCLUSION_FALLBACK_RECHECKS = 2;
    private static void cacheFileExists(String key, boolean exists) {
        if (key == null || key.isEmpty()) return;
        if (FILE_EXISTS_CACHE.size() >= MAX_PATH_META_CACHE && !FILE_EXISTS_CACHE.containsKey(key)) {
            FILE_EXISTS_CACHE.clear();
        }
        FILE_EXISTS_CACHE.put(key, exists);
    }
    private static void cachePosterPath(String key, String poster) {
        if (key == null || key.isEmpty() || poster == null || poster.isEmpty()) return;
        if (VIDEO_POSTER_PATH_CACHE.size() >= MAX_PATH_META_CACHE && !VIDEO_POSTER_PATH_CACHE.containsKey(key)) {
            VIDEO_POSTER_PATH_CACHE.clear();
        }
        VIDEO_POSTER_PATH_CACHE.put(key, poster);
    }
    private static void cacheVideoFps(String key, float fps) {
        if (key == null || key.isEmpty() || fps <= 0f) return;
        if (VIDEO_FPS_CACHE.size() >= MAX_PATH_META_CACHE && !VIDEO_FPS_CACHE.containsKey(key)) {
            VIDEO_FPS_CACHE.clear();
        }
        VIDEO_FPS_CACHE.put(key, fps);
    }
    private static final DispatchQueue RELEASE_QUEUE = new DispatchQueue("ColgramVideoReleaseQueue");
    private static final long BACKGROUND_RELEASE_GRACE_MS = 1500L;

    private String videoPath;
    private String activePlayerPath;
    private MediaPlayer mediaPlayer;
    private Surface renderSurface;
    private int videoWidth;
    private int videoHeight;
    private float videoFps;
    private boolean pausedByHost;
    private boolean windowVisible = true;
    private boolean windowFocused = true;
    private boolean hostViewVisible = true;
    private boolean awaitingFirstFrame;
    private boolean occludedPaused;
    private boolean surfaceReady;
    private boolean playerPrepared;
    private boolean firstFrameRendered;
    private int playerGeneration;
    private int pendingFileCheckGen;
    private int errorRetryCount;
    private int stallRecoveryCount;
    private int occlusionFallbackCount;
    private Runnable fallbackCheckRunnable;
    private Runnable watchdogCheckRunnable;
    private Runnable retryRunnable;
    private Runnable delayedReleaseRunnable;
    private Runnable occlusionRecheckRunnable;

    public ColgramVideoWallpaperView(@NonNull Context context) {
        super(context);
        setOpaque(true);
        setSurfaceTextureListener(this);
    }

    public String getVideoPath() {
        return videoPath;
    }

    public void setVideoPath(String path) {
        String clean = path == null ? "" : path.trim();
        pendingFileCheckGen++;
        if (clean.isEmpty()) {
            this.videoPath = "";
            releasePlayer();
            setVisibility(View.GONE);
            return;
        }
        Boolean cachedExists = FILE_EXISTS_CACHE.get(clean);
        if (Boolean.FALSE.equals(cachedExists)) {
            this.videoPath = "";
            releasePlayer();
            setVisibility(View.GONE);
            return;
        }
        if (Boolean.TRUE.equals(cachedExists)) {
            applyValidatedVideoPath(clean);
            return;
        }
        // Unknown on cold process start: never stat disk synchronously on UI thread.
        this.videoPath = clean;
        final int checkGen = pendingFileCheckGen;
        Utilities.globalQueue.postRunnable(() -> {
            boolean exists = new File(clean).isFile();
            cacheFileExists(clean, exists);
            AndroidUtilities.runOnUIThread(() -> {
                if (checkGen != pendingFileCheckGen || !clean.equals(videoPath)) {
                    return;
                }
                if (!exists) {
                    this.videoPath = "";
                    releasePlayer();
                    setVisibility(View.GONE);
                } else {
                    applyValidatedVideoPath(clean);
                }
            });
        });
    }

    private void setAwaitingFirstFrame(boolean waiting) {
        awaitingFirstFrame = waiting;
        int desired = waiting ? View.INVISIBLE : (hostViewVisible ? View.VISIBLE : View.INVISIBLE);
        if (getVisibility() != desired) {
            super.setVisibility(desired);
        }
        if (getAlpha() != 1f) {
            setAlpha(1f);
        }
    }

    private void applyValidatedVideoPath(String clean) {
        if (clean.equals(this.activePlayerPath) && mediaPlayer != null) {
            setVisibility(View.VISIBLE);
            if (shouldBePlaying()) {
                if (renderSurface == null || !renderSurface.isValid()) {
                    if (isAvailable() && getSurfaceTexture() != null) {
                        surfaceReady = true;
                        startPlayer(getSurfaceTexture());
                    }
                } else if (playerPrepared) {
                    // CRITICAL: NEVER call start() while MediaPlayer is still in Preparing state!
                    try {
                        if (!mediaPlayer.isPlaying()) {
                            mediaPlayer.start();
                        }
                        if (firstFrameRendered || mediaPlayer.isPlaying()) {
                            setAwaitingFirstFrame(false);
                        }
                        notifyVideoFrameRate(videoFps);
                        scheduleStartFallbackCheck(playerGeneration);
                    } catch (Throwable ignored) {}
                }
            }
            return;
        }
        this.videoPath = clean;
        errorRetryCount = 0;
        stallRecoveryCount = 0;
        setVisibility(View.VISIBLE);
        if (shouldBePlaying() && isAvailable() && getSurfaceTexture() != null) {
            surfaceReady = true;
            startPlayer(getSurfaceTexture());
        }
    }

    public void setHostPaused(boolean paused) {
        pausedByHost = paused;
        if (paused) {
            pausePlaybackOnly();
            scheduleDelayedRelease();
            return;
        }
        cancelDelayedRelease();
        errorRetryCount = 0;
        stallRecoveryCount = 0;
        resumePlaybackIfReady();
    }

    public void onHostConfigurationChanged() {
        applyCenterCropTransform();
        if (shouldBePlaying()) {
            resumePlaybackIfReady();
        }
    }

    private boolean isAncestorsVisible() {
        ViewParent p = getParent();
        while (p instanceof View) {
            View pv = (View) p;
            if (pv.getVisibility() != View.VISIBLE) {
                return false;
            }
            p = pv.getParent();
        }
        return true;
    }

    private static boolean isCoveringDialog(Dialog d) {
        if (d == null || !d.isShowing()) {
            return false;
        }
        String name = d.getClass().getName();
        if (name.contains("ChatThemeBottomSheet") || name.contains("WallpapersListActivity")) {
            return false;
        }
        if (d instanceof BottomSheet) {
            try {
                ViewGroup sc = ((BottomSheet) d).getSheetContainer();
                int displayH = AndroidUtilities.displaySize.y;
                if (sc != null && displayH > 0 && sc.getHeight() >= Math.round(displayH * 0.80f)) {
                    return true;
                }
            } catch (Throwable ignored) {}
            return false;
        }
        Window w = d.getWindow();
        if (w != null && w.getAttributes() != null) {
            return w.getAttributes().height == ViewGroup.LayoutParams.MATCH_PARENT
                    && w.getAttributes().width == ViewGroup.LayoutParams.MATCH_PARENT;
        }
        return false;
    }

    private boolean isOccludedByOverlay() {
        try {
            if (PhotoViewer.hasInstance() && PhotoViewer.getInstance().isVisible()) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            for (int i = StoryViewer.globalInstances.size() - 1; i >= 0; i--) {
                StoryViewer sv = StoryViewer.globalInstances.get(i);
                if (sv != null && sv.isShown()) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        try {
            BaseFragment top = LaunchActivity.getSafeLastFragment();
            if (top != null) {
                if (BaseFragment.hasFullyVisibleSheets(top)) {
                    return true;
                }
                if (isCoveringDialog(top.visibleDialog)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        if (!windowFocused) {
            return true;
        }
        return false;
    }

    private void cancelOcclusionRecheck() {
        occlusionFallbackCount = 0;
        if (occlusionRecheckRunnable != null) {
            removeCallbacks(occlusionRecheckRunnable);
            occlusionRecheckRunnable = null;
        }
    }

    /**
     * Occlusion recovery is driven by window focus, window visibility, host lifecycle, and view
     * visibility callbacks. At most two coarse 5s fallback checks run during focus transitions
     * so there is no continuous 650ms idle Handler polling loop.
     */
    private void scheduleOcclusionRecheck() {
        if (occlusionRecheckRunnable != null) {
            return;
        }
        if (pausedByHost || !windowVisible || !isAttachedToWindow() || !hostViewVisible
                || videoPath == null || videoPath.isEmpty()) {
            return;
        }
        if (occlusionFallbackCount >= MAX_OCCLUSION_FALLBACK_RECHECKS) {
            return;
        }
        occlusionFallbackCount++;
        occlusionRecheckRunnable = () -> {
            occlusionRecheckRunnable = null;
            if (pausedByHost || !windowVisible || !isAttachedToWindow() || !hostViewVisible
                    || videoPath == null || videoPath.isEmpty()) {
                occludedPaused = false;
                occlusionFallbackCount = 0;
                return;
            }
            if (isOccludedByOverlay()) {
                occludedPaused = true;
                pausePlaybackOnly();
                // Rely on onWindowFocusChanged / onVisibilityChanged / setHostPaused once settled.
                if (occlusionFallbackCount < MAX_OCCLUSION_FALLBACK_RECHECKS) {
                    scheduleOcclusionRecheck();
                }
            } else {
                occludedPaused = false;
                occlusionFallbackCount = 0;
                resumePlaybackIfReady();
            }
        };
        postDelayed(occlusionRecheckRunnable, OCCLUSION_RECHECK_MS);
    }

    private boolean shouldBePlaying() {
        Context ctx = getContext();
        boolean baseAllowed = !pausedByHost
                && windowVisible
                && isAttachedToWindow()
                && hostViewVisible
                && (getVisibility() == View.VISIBLE || awaitingFirstFrame)
                && isAncestorsVisible()
                && videoPath != null
                && !videoPath.isEmpty()
                && org.colgram.core.ColgramOptimizer.snapshotMotionState(ctx);
        if (!baseAllowed) {
            occludedPaused = false;
            cancelOcclusionRecheck();
            return false;
        }
        if (isOccludedByOverlay()) {
            occludedPaused = true;
            scheduleOcclusionRecheck();
            return false;
        }
        occludedPaused = false;
        cancelOcclusionRecheck();
        return true;
    }

    private void cancelDelayedRelease() {
        if (delayedReleaseRunnable != null) {
            removeCallbacks(delayedReleaseRunnable);
            delayedReleaseRunnable = null;
        }
    }

    private void scheduleDelayedRelease() {
        cancelDelayedRelease();
        if (mediaPlayer == null && renderSurface == null) {
            return;
        }
        delayedReleaseRunnable = () -> {
            delayedReleaseRunnable = null;
            if (!shouldBePlaying()) {
                releasePlayer();
            }
        };
        postDelayed(delayedReleaseRunnable, BACKGROUND_RELEASE_GRACE_MS);
    }

    private void cancelScheduledChecks() {
        cancelDelayedRelease();
        if (fallbackCheckRunnable != null) {
            removeCallbacks(fallbackCheckRunnable);
            fallbackCheckRunnable = null;
        }
        if (watchdogCheckRunnable != null) {
            removeCallbacks(watchdogCheckRunnable);
            watchdogCheckRunnable = null;
        }
        if (retryRunnable != null) {
            removeCallbacks(retryRunnable);
            retryRunnable = null;
        }
    }

    private void notifyVideoFrameRate(float fps) {
        Window w = ColgramAdaptiveHz.resolveWindow(this);
        if (w != null) {
            ColgramAdaptiveHz.setActiveVideoFps(w, fps);
        }
    }

    private static float resolveVideoFpsBlocking(File f, String cacheKey) {
        Float cached = VIDEO_FPS_CACHE.get(cacheKey);
        if (cached != null && cached > 0f) {
            return cached;
        }
        float detected = 30f;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            try {
                mmr.setDataSource(cacheKey);
            } catch (Throwable primaryErr) {
                try (FileInputStream fis = new FileInputStream(f)) {
                    mmr.setDataSource(fis.getFD());
                }
            }
            String fpsStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
            if (fpsStr != null && !fpsStr.isEmpty()) {
                float parsed = Float.parseFloat(fpsStr.trim());
                if (parsed >= 1f && parsed <= 144f) {
                    detected = parsed;
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                String frameCountStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
                String durationStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (frameCountStr != null && durationStr != null) {
                    long frames = Long.parseLong(frameCountStr.trim());
                    long durationMs = Long.parseLong(durationStr.trim());
                    if (frames > 0 && durationMs > 0) {
                        float computed = (frames * 1000f) / durationMs;
                        if (computed >= 1f && computed <= 144f) {
                            detected = computed;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        cacheVideoFps(cacheKey, detected);
        return detected;
    }

    private void pausePlaybackOnly() {
        cancelScheduledChecks();
        notifyVideoFrameRate(0f);
        if (mediaPlayer != null && playerPrepared) {
            try {
                if (mediaPlayer.isPlaying()) {
                    mediaPlayer.pause();
                }
            } catch (Throwable ignored) {}
        }
    }

    public void resumePlaybackIfReady() {
        if (!shouldBePlaying()) {
            pausePlaybackOnly();
            return;
        }
        if (Boolean.FALSE.equals(FILE_EXISTS_CACHE.get(videoPath))) {
            this.videoPath = "";
            releasePlayer();
            setVisibility(View.GONE);
            return;
        }
        if (mediaPlayer == null || renderSurface == null || !renderSurface.isValid()) {
            if (isAvailable() && getSurfaceTexture() != null) {
                surfaceReady = true;
                startPlayer(getSurfaceTexture());
            }
        } else if (playerPrepared) {
            try {
                if (!mediaPlayer.isPlaying()) {
                    mediaPlayer.start();
                }
                if (firstFrameRendered || mediaPlayer.isPlaying()) {
                    setAwaitingFirstFrame(false);
                }
                notifyVideoFrameRate(videoFps);
                scheduleStartFallbackCheck(playerGeneration);
            } catch (Throwable ignored) {}
        }
    }

    private void scheduleStartFallbackCheck(final int gen) {
        cancelScheduledChecks();
        fallbackCheckRunnable = () -> {
            fallbackCheckRunnable = null;
            if (gen != playerGeneration || mediaPlayer == null || !playerPrepared || !shouldBePlaying()) {
                return;
            }
            try {
                if (!mediaPlayer.isPlaying()) {
                    mediaPlayer.start();
                }
                if (firstFrameRendered || mediaPlayer.isPlaying()) {
                    setAwaitingFirstFrame(false);
                }
            } catch (Throwable ignored) {}
        };
        watchdogCheckRunnable = () -> {
            watchdogCheckRunnable = null;
            if (gen != playerGeneration || mediaPlayer == null || !playerPrepared || !shouldBePlaying()) {
                return;
            }
            try {
                if (renderSurface == null || !renderSurface.isValid() || (!firstFrameRendered && !mediaPlayer.isPlaying())) {
                    if (stallRecoveryCount < 1 && isAvailable() && getSurfaceTexture() != null) {
                        stallRecoveryCount++;
                        startPlayer(getSurfaceTexture());
                    }
                    return;
                }
                if (!mediaPlayer.isPlaying()) {
                    mediaPlayer.start();
                }
                if (firstFrameRendered || mediaPlayer.isPlaying()) {
                    setAwaitingFirstFrame(false);
                }
            } catch (Throwable ignored) {}
        };
        postDelayed(fallbackCheckRunnable, 120L);
        postDelayed(watchdogCheckRunnable, 900L);
    }

    public void releasePlayer() {
        playerGeneration++;
        activePlayerPath = null;
        playerPrepared = false;
        firstFrameRendered = false;
        awaitingFirstFrame = false;
        videoFps = 0f;
        cancelScheduledChecks();
        cancelOcclusionRecheck();
        notifyVideoFrameRate(0f);
        final MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        if (mp != null) {
            try {
                mp.setOnPreparedListener(null);
                mp.setOnCompletionListener(null);
                mp.setOnErrorListener(null);
                mp.setOnInfoListener(null);
                mp.setOnVideoSizeChangedListener(null);
            } catch (Throwable ignored) {}
            try {
                mp.setSurface(null);
            } catch (Throwable ignored) {}
        }
        Surface s = renderSurface;
        renderSurface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {}
        }
        if (mp != null) {
            RELEASE_QUEUE.postRunnable(() -> {
                try {
                    mp.reset();
                } catch (Throwable ignored) {}
                try {
                    mp.release();
                } catch (Throwable ignored) {}
            });
        }
    }

    private void startPlayer(SurfaceTexture texture) {
        releasePlayer();
        if (texture == null || !shouldBePlaying()) {
            return;
        }
        final String targetPath = videoPath;
        if (targetPath == null || targetPath.isEmpty() || Boolean.FALSE.equals(FILE_EXISTS_CACHE.get(targetPath))) {
            return;
        }
        final int gen = playerGeneration;
        // Keep underlying poster crisp behind INVISIBLE TextureView until MEDIA_INFO_VIDEO_RENDERING_START.
        setAwaitingFirstFrame(true);
        firstFrameRendered = false;
        activePlayerPath = targetPath;
        final Surface surface = new Surface(texture);
        renderSurface = surface;
        Utilities.globalQueue.postRunnable(() -> {
            MediaPlayer mp = null;
            try {
                File f = new File(targetPath);
                if (!f.isFile() || f.length() <= 0L) {
                    FILE_EXISTS_CACHE.put(targetPath, Boolean.FALSE);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (gen == playerGeneration) {
                            handlePlayerFailure();
                        }
                    });
                    return;
                }
                FILE_EXISTS_CACHE.put(targetPath, Boolean.TRUE);
                final float detectedFps = resolveVideoFpsBlocking(f, targetPath);
                mp = new MediaPlayer();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build());
                }
                try (FileInputStream fis = new FileInputStream(f)) {
                    mp.setDataSource(fis.getFD());
                }
                mp.setLooping(true);
                mp.setVolume(0f, 0f);
                final MediaPlayer preparedMp = mp;
                AndroidUtilities.runOnUIThread(() -> {
                    if (gen != playerGeneration || !shouldBePlaying() || renderSurface != surface || !surface.isValid()) {
                        releasePlayerAsync(preparedMp);
                        return;
                    }
                    try {
                        videoFps = detectedFps;
                        ColgramAdaptiveHz.applySurfaceFrameRate(surface, detectedFps, true);
                        preparedMp.setSurface(surface);
                        preparedMp.setOnVideoSizeChangedListener((player, width, height) -> {
                            if (mediaPlayer != player) return;
                            videoWidth = width;
                            videoHeight = height;
                            applyCenterCropTransform();
                        });
                        preparedMp.setOnInfoListener((player, what, extra) -> {
                            if (mediaPlayer == player && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                                firstFrameRendered = true;
                                if (shouldBePlaying()) {
                                    setAwaitingFirstFrame(false);
                                    notifyVideoFrameRate(videoFps);
                                }
                                applyCenterCropTransform();
                            }
                            return false;
                        });
                        preparedMp.setOnCompletionListener(player -> {
                            if (mediaPlayer != player || !shouldBePlaying()) return;
                            try {
                                player.seekTo(0);
                                player.start();
                            } catch (Throwable ignored) {}
                        });
                        preparedMp.setOnPreparedListener(player -> {
                            if (mediaPlayer != player) return;
                            playerPrepared = true;
                            try {
                                player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
                            } catch (Throwable ignored) {}
                            videoWidth = player.getVideoWidth();
                            videoHeight = player.getVideoHeight();
                            applyCenterCropTransform();
                            if (shouldBePlaying()) {
                                try {
                                    player.start();
                                    notifyVideoFrameRate(videoFps);
                                    if (firstFrameRendered) {
                                        setAwaitingFirstFrame(false);
                                    }
                                    scheduleStartFallbackCheck(gen);
                                } catch (Throwable ignored) {}
                            }
                        });
                        preparedMp.setOnErrorListener((player, what, extra) -> {
                            if (mediaPlayer != player) return true;
                            handlePlayerFailure();
                            return true;
                        });
                        mediaPlayer = preparedMp;
                        preparedMp.prepareAsync();
                    } catch (Throwable ignored) {
                        releasePlayerAsync(preparedMp);
                        handlePlayerFailure();
                    }
                });
            } catch (Throwable ignored) {
                releasePlayerAsync(mp);
                AndroidUtilities.runOnUIThread(() -> {
                    if (gen == playerGeneration) {
                        handlePlayerFailure();
                    }
                });
            }
        });
    }

    private static void releasePlayerAsync(final MediaPlayer mp) {
        if (mp == null) return;
        RELEASE_QUEUE.postRunnable(() -> {
            try { mp.reset(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        });
    }

    private void handlePlayerFailure() {
        releasePlayer();
        setAwaitingFirstFrame(true);
        if (shouldBePlaying() && errorRetryCount < 2) {
            errorRetryCount++;
            final int retryGen = playerGeneration;
            retryRunnable = () -> {
                retryRunnable = null;
                if (retryGen == playerGeneration && shouldBePlaying()
                        && isAvailable() && getSurfaceTexture() != null && mediaPlayer == null) {
                    startPlayer(getSurfaceTexture());
                }
            };
            postDelayed(retryRunnable, 250L * errorRetryCount);
        } else {
            setVisibility(View.GONE);
        }
    }

    private void applyCenterCropTransform() {
        int vw = getWidth();
        int vh = getHeight();
        if (vw <= 0 || vh <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            return;
        }
        float viewRatio = (float) vw / (float) vh;
        float videoRatio = (float) videoWidth / (float) videoHeight;
        float scaleX = 1f;
        float scaleY = 1f;
        if (videoRatio > viewRatio) {
            scaleX = videoRatio / viewRatio;
        } else {
            scaleY = viewRatio / videoRatio;
        }
        Matrix m = new Matrix();
        m.setScale(scaleX, scaleY, vw / 2f, vh / 2f);
        setTransform(m);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applyCenterCropTransform();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        windowVisible = getWindowVisibility() == View.VISIBLE;
        if (isAvailable() && getSurfaceTexture() != null) {
            surfaceReady = true;
            if (shouldBePlaying()) {
                resumePlaybackIfReady();
            }
        }
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        windowVisible = visibility == View.VISIBLE;
        if (!windowVisible) {
            pausePlaybackOnly();
            scheduleDelayedRelease();
        } else {
            cancelDelayedRelease();
            errorRetryCount = 0;
            stallRecoveryCount = 0;
            resumePlaybackIfReady();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        windowFocused = hasWindowFocus;
        if (!hasWindowFocus) {
            pausePlaybackOnly();
            occludedPaused = true;
            cancelOcclusionRecheck();
        } else {
            cancelOcclusionRecheck();
            occludedPaused = false;
            resumePlaybackIfReady();
        }
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (changedView == this && awaitingFirstFrame && visibility == View.INVISIBLE) {
            return;
        }
        if (visibility != View.VISIBLE || (!awaitingFirstFrame && !isShown()) || (awaitingFirstFrame && !isAncestorsVisible())) {
            pausePlaybackOnly();
            scheduleDelayedRelease();
        } else if (windowVisible && !pausedByHost) {
            cancelDelayedRelease();
            resumePlaybackIfReady();
        }
    }

    @Override
    public void setVisibility(int visibility) {
        boolean prevHostVisible = hostViewVisible;
        hostViewVisible = (visibility == View.VISIBLE);
        if (visibility != View.VISIBLE) {
            awaitingFirstFrame = false;
            super.setVisibility(visibility);
            pausePlaybackOnly();
            scheduleDelayedRelease();
        } else {
            super.setVisibility(awaitingFirstFrame ? View.INVISIBLE : View.VISIBLE);
            if (!prevHostVisible || !pausedByHost) {
                cancelDelayedRelease();
                resumePlaybackIfReady();
            }
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        surfaceReady = false;
        releasePlayer();
    }

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
        surfaceReady = true;
        if (shouldBePlaying()) {
            startPlayer(surface);
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
        applyCenterCropTransform();
        if (shouldBePlaying() && mediaPlayer == null) {
            startPlayer(surface);
        }
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        surfaceReady = false;
        releasePlayer();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
        // State transitions are driven by host/window/focus/occlusion callbacks, not per-frame polling.
        if (!firstFrameRendered) {
            firstFrameRendered = true;
            if (awaitingFirstFrame && mediaPlayer != null) {
                setAwaitingFirstFrame(false);
                notifyVideoFrameRate(videoFps);
            }
        }
    }

    public static boolean isVideoFileName(String pathOrName) {
        if (pathOrName == null) {
            return false;
        }
        String lower = pathOrName.trim().toLowerCase(Locale.US);
        int q = lower.indexOf('?');
        if (q >= 0) {
            lower = lower.substring(0, q);
        }
        int h = lower.indexOf('#');
        if (h >= 0) {
            lower = lower.substring(0, h);
        }
        return lower.endsWith(".mp4")
                || lower.endsWith(".webm")
                || lower.endsWith(".mkv")
                || lower.endsWith(".mov")
                || lower.endsWith(".m4v")
                || lower.endsWith(".3gp")
                || lower.endsWith(".avi");
    }

    public static boolean isVideoUri(Context ctx, Uri uri) {
        if (uri == null) {
            return false;
        }
        if (isVideoFileName(uri.toString()) || isVideoFileName(uri.getLastPathSegment())) {
            return true;
        }
        Context safeCtx = ctx != null ? ctx.getApplicationContext() : ApplicationLoader.applicationContext;
        if (safeCtx == null) {
            return false;
        }
        try {
            ContentResolver cr = safeCtx.getContentResolver();
            if (cr != null) {
                String mime = cr.getType(uri);
                if (mime != null && mime.toLowerCase(Locale.US).startsWith("video/")) {
                    return true;
                }
                try (Cursor cursor = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        String name = cursor.getString(0);
                        if (isVideoFileName(name)) {
                            return true;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean hasCachedFile(String path) {
        return path != null && !path.isEmpty() && Boolean.TRUE.equals(FILE_EXISTS_CACHE.get(path));
    }

    public static BitmapDrawable getCachedImageDrawable(Context ctx, String path) {
        Context safeCtx = ctx != null ? ctx : ApplicationLoader.applicationContext;
        if (safeCtx == null || path == null || path.isEmpty()) {
            return null;
        }
        Bitmap bmp = WALLPAPER_BITMAP_CACHE.get(path);
        if (bmp != null && !bmp.isRecycled()) {
            return new BitmapDrawable(safeCtx.getResources(), bmp);
        }
        return null;
    }

    public static String getCachedVideoPosterPath(String videoPath) {
        if (videoPath == null || videoPath.isEmpty()) {
            return "";
        }
        String cached = VIDEO_POSTER_PATH_CACHE.get(videoPath);
        return cached != null ? cached : "";
    }

    public static void resolveWallpaperAsync(Context ctx, String videoPath, String imagePath, WallpaperResolveCallback callback) {
        if (callback == null) {
            return;
        }
        final Context appCtx = ctx != null ? ctx.getApplicationContext() : ApplicationLoader.applicationContext;
        final String cleanVid = videoPath == null ? "" : videoPath.trim();
        final String cleanImg = imagePath == null ? "" : imagePath.trim();
        Utilities.globalQueue.postRunnable(() -> {
            boolean hasVid = false;
            BitmapDrawable drawable = null;
            String loadedPath = null;
            if (!cleanVid.isEmpty()) {
                hasVid = new File(cleanVid).isFile();
                cacheFileExists(cleanVid, hasVid);
                if (hasVid) {
                    String posterPath = getOrCreateVideoPosterPath(cleanVid);
                    if (!posterPath.isEmpty()) {
                        drawable = loadScaledImageDrawable(appCtx, posterPath);
                        loadedPath = posterPath;
                    }
                }
            }
            if (!hasVid && !cleanImg.isEmpty()) {
                boolean hasImg = new File(cleanImg).isFile();
                cacheFileExists(cleanImg, hasImg);
                if (hasImg) {
                    drawable = loadScaledImageDrawable(appCtx, cleanImg);
                    if (drawable != null) {
                        loadedPath = cleanImg;
                    }
                }
            }
            final boolean finalHasVid = hasVid;
            final BitmapDrawable finalDrawable = drawable;
            final String finalLoadedPath = loadedPath;
            AndroidUtilities.runOnUIThread(() ->
                    callback.onResolved(finalHasVid, finalHasVid ? cleanVid : "", finalDrawable, finalLoadedPath));
        });
    }

    private static void invalidatePathCaches(String path) {
        if (path == null || path.isEmpty()) {
            return;
        }
        FILE_EXISTS_CACHE.remove(path);
        WALLPAPER_BITMAP_CACHE.remove(path);
        VIDEO_FPS_CACHE.remove(path);
        String poster = VIDEO_POSTER_PATH_CACHE.remove(path);
        if (poster != null && !poster.isEmpty()) {
            FILE_EXISTS_CACHE.remove(poster);
            WALLPAPER_BITMAP_CACHE.remove(poster);
        }
        String fallbackPoster = path + ".poster.jpg";
        FILE_EXISTS_CACHE.remove(fallbackPoster);
        WALLPAPER_BITMAP_CACHE.remove(fallbackPoster);
    }

    public static File getWallpapersDir() {
        File dir = new File(ApplicationLoader.getFilesDirFixed(), "colgram_wallpapers");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /** Copies a gallery photo into persistent local storage and records it for dialogId (0 = global). */
    public static String copyImageAndSaveWallpaper(File src, long dialogId) {
        if (src == null || !src.isFile() || src.length() <= 0) {
            return "";
        }
        File dst = new File(getWallpapersDir(), "img_" + dialogId + "_" + System.currentTimeMillis() + ".jpg");
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
            out.flush();
        } catch (Throwable ignored) {
            return "";
        }
        if (dst.length() <= 0) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            return "";
        }
        String prevImg = ColgramConfig.getExactChatImageWallpaper(dialogId);
        String prevVid = ColgramConfig.getExactChatVideoWallpaper(dialogId);
        String dstPath = dst.getAbsolutePath();
        ColgramConfig.setChatImageWallpaper(dialogId, dstPath);
        ColgramConfig.setChatVideoWallpaper(dialogId, "");
        cacheFileExists(dstPath, true);
        invalidatePathCaches(prevImg);
        invalidatePathCaches(prevVid);
        Utilities.globalQueue.postRunnable(() -> {
            cleanupPreviousWallpaper(prevImg, dstPath);
            cleanupPreviousWallpaper(prevVid, "");
        });
        return dstPath;
    }

    /** Clears saved custom video and/or image wallpaper for dialogId (0 = global) and deletes orphaned files. */
    public static void clearSavedWallpaper(long dialogId, boolean clearVideo, boolean clearImage) {
        final String prevVid = clearVideo ? ColgramConfig.getExactChatVideoWallpaper(dialogId) : "";
        final String prevImg = clearImage ? ColgramConfig.getExactChatImageWallpaper(dialogId) : "";
        if (clearVideo) {
            ColgramConfig.setChatVideoWallpaper(dialogId, "");
            invalidatePathCaches(prevVid);
        }
        if (clearImage) {
            ColgramConfig.setChatImageWallpaper(dialogId, "");
            invalidatePathCaches(prevImg);
        }
        if ((prevVid != null && !prevVid.isEmpty()) || (prevImg != null && !prevImg.isEmpty())) {
            Utilities.globalQueue.postRunnable(() -> {
                if (prevVid != null && !prevVid.isEmpty()) {
                    cleanupPreviousWallpaper(prevVid, "");
                }
                if (prevImg != null && !prevImg.isEmpty()) {
                    cleanupPreviousWallpaper(prevImg, "");
                }
            });
        }
    }

    /** Copies a local video file path directly into persistent wallpaper storage. */
    public static void copyFileAndApplyVideoWallpaper(Context ctx, File src, long dialogId, Runnable onApplied) {
        if (ctx == null || src == null || !src.isFile()) return;
        final Context app = ctx.getApplicationContext();
        Utilities.globalQueue.postRunnable(() -> {
            File dst = new File(getWallpapersDir(), "vid_" + dialogId + "_" + System.currentTimeMillis() + ".mp4");
            try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[32768];
                int r;
                while ((r = in.read(buf)) != -1) {
                    out.write(buf, 0, r);
                }
                out.flush();
            } catch (Throwable e) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
                AndroidUtilities.runOnUIThread(() ->
                        Toast.makeText(app, "Не удалось загрузить видео-обои", Toast.LENGTH_SHORT).show());
                return;
            }
            finishApplyVideoWallpaper(app, dst, dialogId, onApplied);
        });
    }

    /** Copies a SAF content:// video URI into persistent storage and activates looping video wallpaper. */
    public static void copyUriAndApplyVideoWallpaper(Context ctx, Uri uri, long dialogId, Runnable onApplied) {
        if (ctx == null || uri == null) return;
        final Context app = ctx.getApplicationContext();
        Utilities.globalQueue.postRunnable(() -> {
            File dst = new File(getWallpapersDir(), "vid_" + dialogId + "_" + System.currentTimeMillis() + ".mp4");
            try (InputStream in = app.getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(dst)) {
                if (in == null) {
                    throw new IllegalStateException("Empty stream");
                }
                byte[] buf = new byte[32768];
                int r;
                while ((r = in.read(buf)) != -1) {
                    out.write(buf, 0, r);
                }
                out.flush();
            } catch (Throwable e) {
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
                AndroidUtilities.runOnUIThread(() ->
                        Toast.makeText(app, "Не удалось скопировать видео-обои", Toast.LENGTH_SHORT).show());
                return;
            }
            finishApplyVideoWallpaper(app, dst, dialogId, onApplied);
        });
    }

    private static void finishApplyVideoWallpaper(Context app, File dst, long dialogId, Runnable onApplied) {
        if (!dst.isFile() || dst.length() <= 0) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            AndroidUtilities.runOnUIThread(() ->
                    Toast.makeText(app, "Выбранный видеофайл пуст", Toast.LENGTH_SHORT).show());
            return;
        }
        String prevVid = ColgramConfig.getExactChatVideoWallpaper(dialogId);
        String prevImg = ColgramConfig.getExactChatImageWallpaper(dialogId);
        String dstPath = dst.getAbsolutePath();
        // Extract first-frame JPEG poster so re-entering the chat NEVER flashes solid gray while preparing
        String posterPath = getOrCreateVideoPosterPath(dstPath);
        if (!posterPath.isEmpty()) {
            loadScaledImageDrawable(app, posterPath);
        }
        ColgramConfig.setChatVideoWallpaper(dialogId, dstPath);
        ColgramConfig.setChatImageWallpaper(dialogId, "");
        cacheFileExists(dstPath, true);
        invalidatePathCaches(prevVid);
        invalidatePathCaches(prevImg);
        cleanupPreviousWallpaper(prevVid, dstPath);
        cleanupPreviousWallpaper(prevImg, "");
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.didSetNewWallpapper);
            Toast.makeText(app, "Видео-обои применены!", Toast.LENGTH_SHORT).show();
            if (onApplied != null) {
                onApplied.run();
            }
        });
    }

    /** Returns (creating once if absent) a crisp JPEG first-frame poster next to a saved video wallpaper. */
    public static String getOrCreateVideoPosterPath(String videoPath) {
        if (videoPath == null || videoPath.isEmpty()) return "";
        String cached = VIDEO_POSTER_PATH_CACHE.get(videoPath);
        if (cached != null && !cached.isEmpty() && Boolean.TRUE.equals(FILE_EXISTS_CACHE.get(cached))) {
            return cached;
        }
        File vf = new File(videoPath);
        if (!vf.isFile() || vf.length() <= 0) {
            cacheFileExists(videoPath, false);
            return "";
        }
        cacheFileExists(videoPath, true);
        File poster = new File(videoPath + ".poster.jpg");
        if (poster.isFile() && poster.length() > 0) {
            String abs = poster.getAbsolutePath();
            cacheFileExists(abs, true);
            cachePosterPath(videoPath, abs);
            return abs;
        }
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            try {
                mmr.setDataSource(videoPath);
            } catch (Throwable primaryErr) {
                try (FileInputStream fis = new FileInputStream(videoPath)) {
                    mmr.setDataSource(fis.getFD());
                }
            }
            Bitmap frame = mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) {
                frame = mmr.getFrameAtTime(500_000L);
            }
            if (frame != null) {
                try (FileOutputStream fos = new FileOutputStream(poster)) {
                    frame.compress(Bitmap.CompressFormat.JPEG, 86, fos);
                    fos.flush();
                }
                frame.recycle();
                if (poster.isFile() && poster.length() > 0) {
                    String abs = poster.getAbsolutePath();
                    cacheFileExists(abs, true);
                    cachePosterPath(videoPath, abs);
                    return abs;
                }
            }
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            poster.delete();
        } finally {
            try { mmr.release(); } catch (Throwable ignored) {}
        }
        return "";
    }

    private static void cleanupPreviousWallpaper(String prevPath, String keepPath) {
        if (prevPath == null || prevPath.isEmpty() || prevPath.equals(keepPath)) return;
        try {
            File f = new File(prevPath);
            if (f.isFile() && f.getParentFile() != null && "colgram_wallpapers".equals(f.getParentFile().getName())) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                File poster = new File(prevPath + ".poster.jpg");
                if (poster.isFile()) {
                    //noinspection ResultOfMethodCallIgnored
                    poster.delete();
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Loads a memory-safe BitmapDrawable for a saved gallery wallpaper file. */
    public static BitmapDrawable loadScaledImageDrawable(Context ctx, String path) {
        Context safeCtx = ctx != null ? ctx : ApplicationLoader.applicationContext;
        if (safeCtx == null || path == null || path.isEmpty()) return null;
        Bitmap cached = WALLPAPER_BITMAP_CACHE.get(path);
        if (cached != null && !cached.isRecycled()) {
            return new BitmapDrawable(safeCtx.getResources(), cached);
        }
        File f = new File(path);
        if (!f.isFile() || f.length() <= 0) {
            cacheFileExists(path, false);
            return null;
        }
        cacheFileExists(path, true);
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int maxDim = Math.max(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y);
            if (maxDim < 1080) maxDim = 1440;
            int sample = 1;
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                    sample *= 2;
                }
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap bmp = BitmapFactory.decodeFile(path, opts);
            if (bmp == null) return null;
            try {
                androidx.exifinterface.media.ExifInterface exif = new androidx.exifinterface.media.ExifInterface(path);
                int orient = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                        androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL);
                int deg = 0;
                if (orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
                else if (orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
                else if (orient == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
                if (deg != 0) {
                    Matrix m = new Matrix();
                    m.postRotate(deg);
                    Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                    if (rotated != bmp) {
                        bmp.recycle();
                        bmp = rotated;
                    }
                }
            } catch (Throwable ignored) {}
            WALLPAPER_BITMAP_CACHE.put(path, bmp);
            return new BitmapDrawable(safeCtx.getResources(), bmp);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
