package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

/**
 * CryoDisplay LTPO Adaptive Refresh Rate Controller (API 30+/35+, safe fallback below API 30).
 *
 * - 0ms instant boost to max display Hz (90/120/144Hz) on ACTION_DOWN, scroll/fling,
 *   transitions, typing, and video > 30fps.
 * - After ~450ms quiescent idle, steps down to 60Hz while CG62 live stickers/emoji animate,
 *   video-matched 24/30Hz for video wallpapers <= 30fps, or lowest supported LTPO mode (24/30Hz)
 *   for pure static reading.
 * - Preserves physical resolution strictly; zero Binder IPC on steady-state touch moves; zero
 *   Activity/Window leaks (WeakHashMap + WeakReference).
 */
public final class ColgramAdaptiveHz {

    public static final long BOOST_TOUCH_MS = 450L;
    public static final long BOOST_SCROLL_MS = 450L;
    public static final long BOOST_TRANSITION_MS = 600L;
    private static final long LIVE_ANIM_WINDOW_MS = 180L;
    private static final long LIVE_ANIM_RECHECK_MS = 320L;
    private static final long MOVE_EXTEND_DEBOUNCE_MS = 120L;
    private static final float MIN_LIVE_ANIM_HZ_FPS = 30f;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Window, WindowState> STATES = new WeakHashMap<>();
    private static volatile long lastLiveAnimMs;

    private static final class ModeEntry {
        final int id;
        final float hz;

        ModeEntry(int id, float hz) {
            this.id = id;
            this.hz = hz;
        }
    }

    private static final class ModeProfile {
        final int displayId;
        final int physicalWidth;
        final int physicalHeight;
        final int rawModeCount;
        final ModeEntry[] modesAsc;
        final ModeEntry maxMode;
        final ModeEntry mid60Mode;
        final ModeEntry idleMode;
        final boolean hasVariableRates;

        ModeProfile(
                int displayId,
                int physicalWidth,
                int physicalHeight,
                int rawModeCount,
                ModeEntry[] modesAsc,
                ModeEntry maxMode,
                ModeEntry mid60Mode,
                ModeEntry idleMode
        ) {
            this.displayId = displayId;
            this.physicalWidth = physicalWidth;
            this.physicalHeight = physicalHeight;
            this.rawModeCount = rawModeCount;
            this.modesAsc = modesAsc;
            this.maxMode = maxMode;
            this.mid60Mode = mid60Mode;
            this.idleMode = idleMode;
            this.hasVariableRates = maxMode != null && idleMode != null
                    && Math.abs(maxMode.hz - idleMode.hz) > 1.0f;
        }

        ModeEntry pickForVideoFps(float fps) {
            if (modesAsc == null || modesAsc.length == 0) {
                return maxMode;
            }
            for (int i = 0; i < modesAsc.length; i++) {
                if (modesAsc[i].hz >= fps - 0.5f) {
                    return modesAsc[i];
                }
            }
            return maxMode;
        }
    }

    private static final class WindowState {
        final WeakReference<Window> windowRef;
        ModeProfile profile;
        boolean paused;
        boolean scrolling;
        float activeVideoFps;
        long boostUntilMs;
        long lastMoveExtendMs;
        int appliedModeId = -1;
        float appliedHz = -1f;
        float appliedRequestedHz = -1f;
        boolean dropScheduled;
        long scheduledFireAtMs;

        final Runnable dropRunnable = new Runnable() {
            @Override
            public void run() {
                dropScheduled = false;
                Window w = windowRef.get();
                if (w == null || paused) {
                    return;
                }
                applyTargetRate(w, WindowState.this);
            }
        };

        WindowState(Window window) {
            this.windowRef = new WeakReference<>(window);
        }

        void cancelDrop() {
            if (dropScheduled) {
                MAIN_HANDLER.removeCallbacks(dropRunnable);
                dropScheduled = false;
            }
        }

        void scheduleDrop(long delayMs) {
            long safeDelay = Math.max(16L, delayMs);
            long fireAt = SystemClock.uptimeMillis() + safeDelay;
            if (dropScheduled && fireAt <= scheduledFireAtMs) {
                return;
            }
            cancelDrop();
            dropScheduled = true;
            scheduledFireAtMs = fireAt;
            MAIN_HANDLER.postDelayed(dropRunnable, safeDelay);
        }
    }

    private ColgramAdaptiveHz() {}

    /** Ultra-cheap heartbeat called when Choreographer60FpsContent dispatches persistent >=30fps anim work. */
    public static void notifyLiveAnimationTick() {
        notifyLiveAnimationTick(60);
    }

    /** Only pins LTPO above idle for visible foreground animations running at >=30fps (not slow emoji particles). */
    public static void notifyLiveAnimationTick(int effectiveFps) {
        if (effectiveFps >= MIN_LIVE_ANIM_HZ_FPS) {
            lastLiveAnimMs = SystemClock.uptimeMillis();
        }
    }

    public static void onTouchEvent(@Nullable Window window, @Nullable MotionEvent ev) {
        if (window == null || ev == null || !isMainThread()) {
            return;
        }
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            boostInternal(window, BOOST_TOUCH_MS, true);
        } else if (action == MotionEvent.ACTION_MOVE) {
            WindowState st = STATES.get(window);
            if (st == null || st.paused) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (now - st.lastMoveExtendMs >= MOVE_EXTEND_DEBOUNCE_MS) {
                st.lastMoveExtendMs = now;
                long newUntil = now + BOOST_TOUCH_MS;
                if (newUntil > st.boostUntilMs) {
                    st.boostUntilMs = newUntil;
                }
                if (st.profile != null && st.profile.hasVariableRates) {
                    st.scheduleDrop(BOOST_TOUCH_MS);
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            WindowState st = STATES.get(window);
            if (st == null || st.paused || st.profile == null || !st.profile.hasVariableRates) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            long targetUntil = now + BOOST_TOUCH_MS;
            if (targetUntil > st.boostUntilMs) {
                st.boostUntilMs = targetUntil;
            }
            st.scheduleDrop(st.boostUntilMs - now);
        }
    }

    public static void onScrollActivity(@Nullable Window window) {
        if (window == null || !isMainThread()) {
            return;
        }
        boostInternal(window, BOOST_SCROLL_MS, false);
    }

    public static void onScrollStateChanged(@Nullable Window window, boolean scrolling) {
        if (window == null || !isMainThread()) {
            return;
        }
        WindowState st = getOrCreateState(window);
        if (st.scrolling == scrolling) {
            return;
        }
        st.scrolling = scrolling;
        if (scrolling) {
            st.cancelDrop();
            applyTargetRate(window, st);
        } else {
            long now = SystemClock.uptimeMillis();
            long until = now + BOOST_SCROLL_MS;
            if (until > st.boostUntilMs) {
                st.boostUntilMs = until;
            }
            if (!st.paused) {
                applyTargetRate(window, st);
            }
        }
    }

    public static void onTransitionActive(@Nullable Window window, long durationMs) {
        if (window == null || !isMainThread()) {
            return;
        }
        long dur = Math.max(BOOST_TOUCH_MS, Math.min(2500L, durationMs));
        boostInternal(window, dur, false);
    }

    /** Replaces permanent max-Hz pinning with a transient boost followed by quiescent LTPO drop. */
    public static void requestMaxRate(@Nullable Window window) {
        if (window == null || !isMainThread()) {
            return;
        }
        boostInternal(window, BOOST_TRANSITION_MS, false);
    }

    public static void setActiveVideoFps(@Nullable Window window, float fps) {
        if (window == null || !isMainThread()) {
            return;
        }
        float clamped = fps > 0f ? Math.min(144f, fps) : 0f;
        WindowState st = getOrCreateState(window);
        if (Math.abs(st.activeVideoFps - clamped) < 0.5f) {
            return;
        }
        st.activeVideoFps = clamped;
        if (!st.paused) {
            applyTargetRate(window, st);
        }
    }

    public static void onConfigurationChanged(@Nullable Window window) {
        if (window == null || !isMainThread()) {
            return;
        }
        WindowState st = getOrCreateState(window);
        st.profile = null;
        st.appliedModeId = -1;
        st.appliedHz = -1f;
        st.appliedRequestedHz = -1f;
        boostInternal(window, BOOST_TRANSITION_MS, false);
    }

    public static void onHostResumed(@Nullable Window window) {
        if (window == null || !isMainThread()) {
            return;
        }
        WindowState st = getOrCreateState(window);
        st.paused = false;
        boostInternal(window, BOOST_TRANSITION_MS, false);
    }

    public static void onHostPaused(@Nullable Window window) {
        if (window == null || !isMainThread()) {
            return;
        }
        WindowState st = STATES.get(window);
        if (st == null) {
            return;
        }
        st.paused = true;
        st.scrolling = false;
        st.cancelDrop();
    }

    public static void clearWindow(@Nullable Window window) {
        if (window == null || !isMainThread()) {
            return;
        }
        WindowState st = STATES.remove(window);
        if (st != null) {
            st.paused = true;
            st.cancelDrop();
        }
    }

    @Nullable
    public static Window resolveWindow(@Nullable View view) {
        if (view == null) {
            return null;
        }
        Context ctx = view.getContext();
        while (ctx instanceof ContextWrapper) {
            if (ctx instanceof Activity) {
                return ((Activity) ctx).getWindow();
            }
            Context next = ((ContextWrapper) ctx).getBaseContext();
            if (next == ctx) {
                break;
            }
            ctx = next;
        }
        return null;
    }

    /** Calls Surface.setFrameRate on API 30+ to match video wallpaper / media cadence. */
    public static boolean applySurfaceFrameRate(@Nullable Surface surface, float fps, boolean fixedSource) {
        if (surface == null || !surface.isValid() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false;
        }
        float safeFps = fps > 0f ? Math.min(144f, fps) : 0f;
        int compat = (fixedSource && safeFps > 0f)
                ? Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                : Surface.FRAME_RATE_COMPATIBILITY_DEFAULT;
        try {
            surface.setFrameRate(safeFps, compat);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void boostInternal(Window window, long durationMs, boolean fromTouch) {
        WindowState st = getOrCreateState(window);
        if (st.paused) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long until = now + durationMs;
        if (until > st.boostUntilMs) {
            st.boostUntilMs = until;
        }
        if (fromTouch) {
            st.lastMoveExtendMs = now;
        }
        applyTargetRate(window, st);
    }

    private static WindowState getOrCreateState(Window window) {
        WindowState st = STATES.get(window);
        if (st == null) {
            st = new WindowState(window);
            STATES.put(window, st);
        }
        return st;
    }

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    private static void applyTargetRate(Window window, WindowState st) {
        if (st.paused) {
            return;
        }
        View decor = window.getDecorView();
        if (decor == null) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            float fallbackHz = Math.max(60f, AndroidUtilities.screenMaxRefreshRate);
            applyLegacyWindowRate(window, st, fallbackHz);
            return;
        }
        Display display = decor.getDisplay();
        if (display == null) {
            try {
                WindowManager wm = window.getWindowManager();
                if (wm != null) {
                    display = wm.getDefaultDisplay();
                }
            } catch (Throwable ignored) {}
        }
        if (display == null) {
            return;
        }
        ModeProfile profile = ensureProfile(display, st);
        if (profile == null || profile.maxMode == null) {
            return;
        }
        if (!profile.hasVariableRates) {
            st.cancelDrop();
            applyModeToWindow(window, decor, st, profile.maxMode);
            return;
        }

        long now = SystemClock.uptimeMillis();
        boolean boosted = st.scrolling || now < st.boostUntilMs;
        boolean liveAnim = (now - lastLiveAnimMs) < LIVE_ANIM_WINDOW_MS;

        ModeEntry target;
        if (boosted) {
            target = profile.maxMode;
            if (!st.scrolling && st.boostUntilMs > now) {
                st.scheduleDrop(st.boostUntilMs - now);
            }
        } else if (st.activeVideoFps > 31f) {
            target = profile.pickForVideoFps(st.activeVideoFps);
            st.cancelDrop();
        } else if (liveAnim) {
            ModeEntry baseMid = profile.mid60Mode != null ? profile.mid60Mode : profile.maxMode;
            if (st.activeVideoFps > 0f) {
                ModeEntry vidMode = profile.pickForVideoFps(st.activeVideoFps);
                target = (vidMode != null && vidMode.hz > baseMid.hz) ? vidMode : baseMid;
            } else {
                target = baseMid;
            }
            if (profile.idleMode != null && target.hz > profile.idleMode.hz + 1.0f) {
                st.scheduleDrop(LIVE_ANIM_RECHECK_MS);
            } else {
                st.cancelDrop();
            }
        } else if (st.activeVideoFps > 0f) {
            target = profile.pickForVideoFps(st.activeVideoFps);
            st.cancelDrop();
        } else {
            target = profile.idleMode != null ? profile.idleMode : profile.maxMode;
            st.cancelDrop();
        }

        applyModeToWindow(window, decor, st, target);
    }

    private static ModeProfile ensureProfile(Display display, WindowState st) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null;
        }
        Display.Mode current = display.getMode();
        if (current == null) {
            return null;
        }
        Display.Mode[] rawModes = display.getSupportedModes();
        int count = rawModes != null ? rawModes.length : 0;
        ModeProfile cached = st.profile;
        if (cached != null
                && cached.displayId == display.getDisplayId()
                && cached.physicalWidth == current.getPhysicalWidth()
                && cached.physicalHeight == current.getPhysicalHeight()
                && cached.rawModeCount == count) {
            return cached;
        }
        if (rawModes == null || rawModes.length == 0) {
            return null;
        }
        int physW = current.getPhysicalWidth();
        int physH = current.getPhysicalHeight();
        int matchingCount = 0;
        for (int i = 0; i < rawModes.length; i++) {
            Display.Mode m = rawModes[i];
            if (m != null && m.getPhysicalWidth() == physW && m.getPhysicalHeight() == physH && m.getRefreshRate() >= 23.5f) {
                matchingCount++;
            }
        }
        if (matchingCount == 0) {
            ModeEntry fallback = new ModeEntry(current.getModeId(), current.getRefreshRate());
            ModeProfile p = new ModeProfile(display.getDisplayId(), physW, physH, count,
                    new ModeEntry[]{fallback}, fallback, fallback, fallback);
            st.profile = p;
            return p;
        }
        ModeEntry[] entries = new ModeEntry[matchingCount];
        int idx = 0;
        for (int i = 0; i < rawModes.length; i++) {
            Display.Mode m = rawModes[i];
            if (m != null && m.getPhysicalWidth() == physW && m.getPhysicalHeight() == physH && m.getRefreshRate() >= 23.5f) {
                entries[idx++] = new ModeEntry(m.getModeId(), m.getRefreshRate());
            }
        }
        // Small insertion sort (typically 2-6 display modes)
        for (int i = 1; i < entries.length; i++) {
            ModeEntry key = entries[i];
            int j = i - 1;
            while (j >= 0 && entries[j].hz > key.hz) {
                entries[j + 1] = entries[j];
                j--;
            }
            entries[j + 1] = key;
        }
        ModeEntry idle = entries[0];
        ModeEntry max = entries[entries.length - 1];
        ModeEntry mid60 = null;
        float bestMidDiff = Float.MAX_VALUE;
        for (int i = 0; i < entries.length; i++) {
            ModeEntry e = entries[i];
            if (e.hz >= 58.5f && e.hz <= 62.5f) {
                float d = Math.abs(e.hz - 60f);
                if (d < bestMidDiff) {
                    bestMidDiff = d;
                    mid60 = e;
                }
            }
        }
        if (mid60 == null) {
            for (int i = 0; i < entries.length; i++) {
                if (entries[i].hz >= 58.5f) {
                    mid60 = entries[i];
                    break;
                }
            }
        }
        if (mid60 == null) {
            mid60 = max;
        }
        ModeProfile profile = new ModeProfile(display.getDisplayId(), physW, physH, count, entries, max, mid60, idle);
        st.profile = profile;
        return profile;
    }

    private static void applyModeToWindow(Window window, View decor, WindowState st, ModeEntry target) {
        if (target == null) {
            return;
        }
        boolean modeChanged = st.appliedModeId != target.id || Math.abs(st.appliedHz - target.hz) > 0.4f;
        if (modeChanged) {
            WindowManager.LayoutParams params = window.getAttributes();
            if (params.preferredDisplayModeId != target.id || Math.abs(params.preferredRefreshRate - target.hz) > 0.4f) {
                params.preferredDisplayModeId = target.id;
                params.preferredRefreshRate = target.hz;
                try {
                    window.setAttributes(params);
                } catch (Throwable ignored) {
                    return;
                }
            }
            st.appliedModeId = target.id;
            st.appliedHz = target.hz;
        }
        if (Build.VERSION.SDK_INT >= 35 && Math.abs(st.appliedRequestedHz - target.hz) > 0.4f) {
            try {
                decor.setRequestedFrameRate(target.hz);
                st.appliedRequestedHz = target.hz;
            } catch (Throwable ignored) {}
        }
    }

    private static void applyLegacyWindowRate(Window window, WindowState st, float targetHz) {
        if (Math.abs(st.appliedHz - targetHz) <= 0.4f) {
            return;
        }
        WindowManager.LayoutParams params = window.getAttributes();
        if (Math.abs(params.preferredRefreshRate - targetHz) <= 0.4f) {
            st.appliedHz = targetHz;
            return;
        }
        params.preferredRefreshRate = targetHz;
        try {
            window.setAttributes(params);
            st.appliedHz = targetHz;
        } catch (Throwable ignored) {}
    }
}
