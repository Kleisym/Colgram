# -*- coding: utf-8 -*-
"""CG64 CryoDisplay & Koliti Orb Init patch module.

Strictly 2-pass idempotent and EOL-preserving. Preserves 100% visual quality,
120Hz fluidity on touch/scroll/fling/transitions, and CG62 live DM stickers &
Telegram Premium emoji on cool/warm/charging devices.

Patches:
1. [TOP-1] Choreographer60FpsContent.java: demand-driven VSYNC scheduling
   (stops immediately when all callback groups/lists are empty or screen is
   non-interactive/paused; notifies ColgramAdaptiveHz on persistent ticks).
   EditTextBoldCursor.java: keep Android's native 500ms Editor$Blink timer
   on API 29+ instead of forcing Choreographer60FpsContent at 2fps.
2. [TOP-2] AndroidUtilities.java: delegate setPreferredMaxRefreshRate() to
   ColgramAdaptiveHz.requestMaxRate() so windows boost to max Hz on touch/scroll
   and drop gracefully on quiescent idle (safe fallback below API 30).
   LaunchActivity.java: wire ColgramAdaptiveHz touch/resume/pause/config/destroy
   hooks and ColgramVideoWallpaperView occlusion notification hooks.
3. [TOP-3] DownscaleScrollableNoiseSuppressor.java: eliminate duplicate
   renderNodeDownsampled[0] record and skip zero-delta onScrolled updates.
   BlurredBackgroundDrawableRenderNode.java: stop invalidating display lists on
   setAlpha(), fix c.save() -> c.restore() leak, and cache shadowColor before
   calling paintShadow.setShadowLayer().
   ColgramNewsFeedActivity.java: gate frosted/glass source recording to visible
   consumers (skip recording unused surfaces).
4. [TOP-5] RLottieDrawable.java (CG62-safe): set THREAD_PRIORITY_BACKGROUND on
   lottieCacheGenerateQueue, lower PAUSE_AFTER_TICKS 10 -> 3, and pause only
   when occluded by PhotoViewer / StoryViewer / fullscreen sheet (never throttle
   visible DM stickers or TG Premium emoji on cool/warm/charging devices).
   AnimatedEmojiDrawable.java: guard SwapAnimatedEmojiDrawable particle callback
   subscription against paused/occluded/invisible parent state.
5. [TOP-6] DialogCell.java: tighten saveLayerAlpha bounds on gradient-ellipsized
   chat titles from full-row to exact title bounds.
6. [TOP-7] ChatActivity.java: gate skeleton MotionBackgroundDrawable spin with
   ColgramOptimizer.snapshotMotionState() and cap updateAnimation() cadence to
   ~30fps during slow load.
7. [#1977 #15] ChatActivity.java: instantiate local ColgramAiOrbView only when
   useLocalOrb == true (no redundant bitmap decode/BitmapShader when global orb
   is active).
8. [CG64.5] ActionBar clipping & shield truthfulness fixes:
   - DialogsActivity.java: refresh currentConnectionState in updateProxyButton()
     and require ConnectionStateConnected (plus real V2 carrier/VPN/external
     proxy when NetPulse V2 is active) for checked shield state.
   - ActionBarAnimatedSubtitleOverlayContainer.java: single-line + END ellipsis.
   - ActionBar.java: restore textLeft += additionalTextLeft in onMeasure(),
     suppress TitleSetupProxy for Colgram internal loopback bypass, and shrink
     ConnectingToProxyWithDots title to 15dp on narrow widths (<160dp).
   - DialogStoriesCell.java: constrain titleView and subtitleOverlayContainer
     widths cleanly before right menu icons / clipRect, fix setRightPadding,
     scale narrow ConnectingToProxyWithDots title to 15dp, and suppress
     TitleSetupProxy for Colgram internal loopback bypass.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple

MARKER_PREFIX = "COLGRAM_CG64_CRYOCORE"


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_once(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        if old_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, old_norm, new_norm, label))
            return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)
    raise RuntimeError(f"cg64_cryocore_patches: missing anchor for {label} in {path}")


def _patch_if_present(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    """Apply patch only when an anchor is present (for upgrade-only transitions)."""
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        if old_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, old_norm, new_norm, label))
            return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)
    return False


def _patch_choreographer(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "utils",
        "Choreographer60FpsContent.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    changed |= _patch_once(
        path,
        [
            "    /** Current tick in the repeating 60-tick cycle; also used for legacy 30fps drawables. */\n"
            "    private int mCounter;",
            "    /** Counts dispatched 60fps frames; used for legacy 30fps drawable support. */\n"
            "    private int mCounter;",
        ],
        "    // COLGRAM_CG64_CRYOCORE_CHOREO_DEMAND = 1\n"
        "    /** Current tick in the repeating 60-tick cycle; also used for legacy 30fps drawables. */\n"
        "    private int mCounter;\n"
        "    private boolean mFrameCallbackPosted;\n"
        "    private boolean mHostPaused;\n"
        "    private long mLastScreenCheckMs;\n"
        "    private boolean mCachedScreenInteractive = true;\n"
        "\n"
        "    public void setHostPaused(boolean paused) {\n"
        "        checkMainThread();\n"
        "        if (mHostPaused == paused) {\n"
        "            return;\n"
        "        }\n"
        "        mHostPaused = paused;\n"
        "        if (paused) {\n"
        "            stopCallbackIfPosted();\n"
        "        } else {\n"
        "            ensureScheduled();\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private boolean isScreenInteractiveCached() {\n"
        "        long now = android.os.SystemClock.uptimeMillis();\n"
        "        if (now - mLastScreenCheckMs >= 1000L || mLastScreenCheckMs == 0L) {\n"
        "            mLastScreenCheckMs = now;\n"
        "            android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
        "            mCachedScreenInteractive = ctx == null || org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx);\n"
        "        }\n"
        "        return mCachedScreenInteractive;\n"
        "    }\n"
        "\n"
        "    private boolean hasPendingWork() {\n"
        "        if (!mViewsToInvalidate.isEmpty()\n"
        "                || !mDrawablesToInvalidate.isEmpty() || !mDrawablesToInvalidate30fps.isEmpty()) {\n"
        "            return true;\n"
        "        }\n"
        "        for (int i = 0; i < mGroups.size(); i++) {\n"
        "            CallbackGroup group = mGroups.valueAt(i);\n"
        "            if (!group.callbacks.isEmpty() || !group.runnableCallbacks.isEmpty()\n"
        "                    || (group.runnableCallbacksOnce != null && !group.runnableCallbacksOnce.isEmpty())) {\n"
        "                return true;\n"
        "            }\n"
        "        }\n"
        "        return false;\n"
        "    }\n"
        "\n"
        "    // COLGRAM_CG64_CRYOCORE_CHOREO_FPS_FILTER = 1\n"
        "    private boolean hasPersistentGroupWork() {\n"
        "        for (int i = 0; i < mGroups.size(); i++) {\n"
        "            CallbackGroup group = mGroups.valueAt(i);\n"
        "            if (Long.bitCount(group.frameMask) >= 30\n"
        "                    && (!group.callbacks.isEmpty() || !group.runnableCallbacks.isEmpty())) {\n"
        "                return true;\n"
        "            }\n"
        "        }\n"
        "        return false;\n"
        "    }\n"
        "\n"
        "    private void stopCallbackIfPosted() {\n"
        "        if (mFrameCallbackPosted) {\n"
        "            mChoreographer.removeFrameCallback(this);\n"
        "            mFrameCallbackPosted = false;\n"
        "            mLastVsyncNs = 0L;\n"
        "            mAccumulatedNs = 0L;\n"
        "        }\n"
        "    }\n"
        "\n"
        "    private void ensureScheduled() {\n"
        "        if (mHostPaused || org.telegram.messenger.ApplicationLoader.mainInterfacePaused || !isScreenInteractiveCached()) {\n"
        "            stopCallbackIfPosted();\n"
        "            return;\n"
        "        }\n"
        "        if (!mFrameCallbackPosted && hasPendingWork()) {\n"
        "            mFrameCallbackPosted = true;\n"
        "            mLastVsyncNs = 0L;\n"
        "            mChoreographer.postFrameCallback(this);\n"
        "        }\n"
        "    }",
        "Choreographer60FpsContent demand-driven fields & helpers (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_CHOREO_DEMAND = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "    public void postInvalidateDrawable(Drawable drawable) {\n"
            "        checkMainThread();\n"
            "        mDrawablesToInvalidate.add(drawable);\n"
            "    }\n"
            "\n"
            "    public void postInvalidateDrawable30fps(Drawable drawable) {\n"
            "        checkMainThread();\n"
            "        mDrawablesToInvalidate30fps.add(drawable);\n"
            "    }\n"
            "\n"
            "    public void postInvalidateView(View view) {\n"
            "        checkMainThread();\n"
            "        mViewsToInvalidate.add(view);\n"
            "    }",
        ],
        "    public void postInvalidateDrawable(Drawable drawable) {\n"
        "        checkMainThread();\n"
        "        mDrawablesToInvalidate.add(drawable);\n"
        "        ensureScheduled();\n"
        "    }\n"
        "\n"
        "    public void postInvalidateDrawable30fps(Drawable drawable) {\n"
        "        checkMainThread();\n"
        "        mDrawablesToInvalidate30fps.add(drawable);\n"
        "        ensureScheduled();\n"
        "    }\n"
        "\n"
        "    public void postInvalidateView(View view) {\n"
        "        checkMainThread();\n"
        "        mViewsToInvalidate.add(view);\n"
        "        ensureScheduled();\n"
        "    }",
        "Choreographer60FpsContent schedule on post/invalidate (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        group.runnableCallbacksOnce.add(callback);\n"
            "    }\n"
            "\n"
            "\n"
            "    /**\n"
            "     * Subscribes a persistent Runnable callback at the given fps.",
        ],
        "        group.runnableCallbacksOnce.add(callback);\n"
        "        ensureScheduled();\n"
        "    }\n"
        "\n"
        "\n"
        "    /**\n"
        "     * Subscribes a persistent Runnable callback at the given fps.",
        "Choreographer60FpsContent schedule on addFrameCallbackOnce (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        getOrCreateGroup(fps).runnableCallbacks.add(callback);\n"
            "    }\n"
            "\n"
            "    /**\n"
            "     * Subscribes a persistent callback at the given fps.",
        ],
        "        getOrCreateGroup(fps).runnableCallbacks.add(callback);\n"
        "        ensureScheduled();\n"
        "    }\n"
        "\n"
        "    /**\n"
        "     * Subscribes a persistent callback at the given fps.",
        "Choreographer60FpsContent schedule on addFrameCallback(Runnable) (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        getOrCreateGroup(fps).callbacks.add(callback);\n"
            "    }",
        ],
        "        getOrCreateGroup(fps).callbacks.add(callback);\n"
        "        ensureScheduled();\n"
        "    }",
        "Choreographer60FpsContent schedule on addFrameCallback(FrameCallback) (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_if_present(
        path,
        [
            "    private boolean hasPersistentGroupWork() {\n"
            "        for (int i = 0; i < mGroups.size(); i++) {\n"
            "            CallbackGroup group = mGroups.valueAt(i);\n"
            "            if (!group.callbacks.isEmpty() || !group.runnableCallbacks.isEmpty()) {\n"
            "                return true;\n"
            "            }\n"
            "        }\n"
            "        return false;\n"
            "    }",
        ],
        "    // COLGRAM_CG64_CRYOCORE_CHOREO_FPS_FILTER = 1\n"
        "    private boolean hasPersistentGroupWork() {\n"
        "        for (int i = 0; i < mGroups.size(); i++) {\n"
        "            CallbackGroup group = mGroups.valueAt(i);\n"
        "            if (Long.bitCount(group.frameMask) >= 30\n"
        "                    && (!group.callbacks.isEmpty() || !group.runnableCallbacks.isEmpty())) {\n"
        "                return true;\n"
        "            }\n"
        "        }\n"
        "        return false;\n"
        "    }",
        "Choreographer60FpsContent filter persistent LTPO tick to >=30fps (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_CHOREO_FPS_FILTER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_if_present(
        path,
        [
            "    private Choreographer60FpsContent() {\n"
            "        mChoreographer.postFrameCallback(this);\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public void doFrame(long frameTimeNanos) {\n"
            "        if (mLastVsyncNs == 0) {\n"
            "            mLastVsyncNs = frameTimeNanos;\n"
            "        } else {\n"
            "            mAccumulatedNs += frameTimeNanos - mLastVsyncNs;\n"
            "            mLastVsyncNs    = frameTimeNanos;\n"
            "\n"
            "            if (mAccumulatedNs >= FRAME_INTERVAL_NS) {\n"
            "                mAccumulatedNs %= FRAME_INTERVAL_NS;\n"
            "                dispatchFrame(frameTimeNanos);\n"
            "            }\n"
            "        }\n"
            "\n"
            "        mChoreographer.postFrameCallback(this);\n"
            "    }",
        ],
        "    private Choreographer60FpsContent() {\n"
        "        // Demand-driven: do NOT arm VSYNC until work is registered.\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public void doFrame(long frameTimeNanos) {\n"
        "        mFrameCallbackPosted = false;\n"
        "        if (mHostPaused || org.telegram.messenger.ApplicationLoader.mainInterfacePaused || !isScreenInteractiveCached()) {\n"
        "            mLastVsyncNs = 0L;\n"
        "            mAccumulatedNs = 0L;\n"
        "            return;\n"
        "        }\n"
        "        if (!hasPendingWork()) {\n"
        "            mLastVsyncNs = 0L;\n"
        "            mAccumulatedNs = 0L;\n"
        "            return;\n"
        "        }\n"
        "        if (mLastVsyncNs == 0) {\n"
        "            mLastVsyncNs = frameTimeNanos;\n"
        "        } else {\n"
        "            mAccumulatedNs += frameTimeNanos - mLastVsyncNs;\n"
        "            mLastVsyncNs    = frameTimeNanos;\n"
        "\n"
        "            if (mAccumulatedNs >= FRAME_INTERVAL_NS) {\n"
        "                mAccumulatedNs %= FRAME_INTERVAL_NS;\n"
        "                dispatchFrame(frameTimeNanos);\n"
        "            }\n"
        "        }\n"
        "\n"
        "        if (!mHostPaused && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused\n"
        "                && isScreenInteractiveCached() && hasPendingWork()) {\n"
        "            // COLGRAM_CG64_CRYOCORE_CHOREO_NOTIFY_30FPS = 1\n"
        "            // Only keep LTPO above idle for visible >=30fps persistent animations (not slow emoji particles).\n"
        "            if (hasPersistentGroupWork()) {\n"
        "                org.telegram.ui.ColgramAdaptiveHz.notifyLiveAnimationTick(30);\n"
        "            }\n"
        "            if (!mFrameCallbackPosted) {\n"
        "                mFrameCallbackPosted = true;\n"
        "                mChoreographer.postFrameCallback(this);\n"
        "            }\n"
        "        } else {\n"
        "            mLastVsyncNs = 0L;\n"
        "            mAccumulatedNs = 0L;\n"
        "        }\n"
        "    }",
        "Choreographer60FpsContent demand-driven ctor and doFrame (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_CHOREO_NOTIFY_30FPS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_if_present(
        path,
        [
            "            if (hasPersistentGroupWork()) {\n"
            "                org.telegram.ui.ColgramAdaptiveHz.notifyLiveAnimationTick();\n"
            "            }",
        ],
        "            // COLGRAM_CG64_CRYOCORE_CHOREO_NOTIFY_30FPS = 1\n"
        "            // Only keep LTPO above idle for visible >=30fps persistent animations (not slow emoji particles).\n"
        "            if (hasPersistentGroupWork()) {\n"
        "                org.telegram.ui.ColgramAdaptiveHz.notifyLiveAnimationTick(30);\n"
        "            }",
        "Choreographer60FpsContent pass 30fps floor to ColgramAdaptiveHz (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_CHOREO_NOTIFY_30FPS = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        for (int i = 0; i < mGroups.size(); i++) {\n"
            "            CallbackGroup group = mGroups.valueAt(i);\n"
            "            if (group.runnableCallbacks.remove(callback)) {\n"
            "                return;\n"
            "            }\n"
            "        }",
        ],
        "        for (int i = 0; i < mGroups.size(); i++) {\n"
        "            CallbackGroup group = mGroups.valueAt(i);\n"
        "            if (group.runnableCallbacks.remove(callback)) {\n"
        "                if (!hasPendingWork()) stopCallbackIfPosted();\n"
        "                return;\n"
        "            }\n"
        "        }",
        "Choreographer60FpsContent disarm on removeFrameCallback(Runnable) (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        for (int i = 0; i < mGroups.size(); i++) {\n"
            "            CallbackGroup group = mGroups.valueAt(i);\n"
            "            if (group.runnableCallbacksOnce != null && group.runnableCallbacksOnce.remove(callback)) {\n"
            "                return;\n"
            "            }\n"
            "        }",
        ],
        "        for (int i = 0; i < mGroups.size(); i++) {\n"
        "            CallbackGroup group = mGroups.valueAt(i);\n"
        "            if (group.runnableCallbacksOnce != null && group.runnableCallbacksOnce.remove(callback)) {\n"
        "                if (!hasPendingWork()) stopCallbackIfPosted();\n"
        "                return;\n"
        "            }\n"
        "        }",
        "Choreographer60FpsContent disarm on removeFrameCallbackOnce (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        for (int i = 0; i < mGroups.size(); i++) {\n"
            "            CallbackGroup group = mGroups.valueAt(i);\n"
            "            if (group.callbacks.remove(callback)) {\n"
            "                return;\n"
            "            }\n"
            "        }",
        ],
        "        for (int i = 0; i < mGroups.size(); i++) {\n"
        "            CallbackGroup group = mGroups.valueAt(i);\n"
        "            if (group.callbacks.remove(callback)) {\n"
        "                if (!hasPendingWork()) stopCallbackIfPosted();\n"
        "                return;\n"
        "            }\n"
        "        }",
        "Choreographer60FpsContent disarm on removeFrameCallback(FrameCallback) (CG64)",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_edit_text_blink(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components",
        "EditTextBoldCursor.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_once(
        path,
        [
            "    @Override\n"
            "    public boolean postDelayed(Runnable action, long delayMillis) {\n"
            "        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q\n"
            "                && action != null && delayMillis == 500\n"
            "                && BLINK_CLASS.equals(action.getClass().getName())\n"
            "                && Looper.myLooper() == Looper.getMainLooper()) {\n"
            "            Choreographer60FpsContent.getInstance().addFrameCallbackOnce(action, 2);\n"
            "            return true;\n"
            "        }\n"
            "        return super.postDelayed(action, delayMillis);\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public boolean removeCallbacks(Runnable action) {\n"
            "        if (Looper.myLooper() == Looper.getMainLooper()) {\n"
            "            Choreographer60FpsContent.getInstance().removeFrameCallbackOnce(action);\n"
            "        }\n"
            "        return super.removeCallbacks(action);\n"
            "    }",
        ],
        "    // COLGRAM_CG64_CRYOCORE_NATIVE_BLINK = 1\n"
        "    @Override\n"
        "    public boolean postDelayed(Runnable action, long delayMillis) {\n"
        "        return super.postDelayed(action, delayMillis);\n"
        "    }\n"
        "\n"
        "    @Override\n"
        "    public boolean removeCallbacks(Runnable action) {\n"
        "        return super.removeCallbacks(action);\n"
        "    }",
        "EditTextBoldCursor keep native 500ms Editor$Blink (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_NATIVE_BLINK = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_adaptive_hz_hooks(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False
    au_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "AndroidUtilities.java",
    )
    if os.path.isfile(au_path):
        changed |= _patch_once(
            au_path,
            [
                "    public static void setPreferredMaxRefreshRate(Window window) {\n"
                "        setPreferredMaxRefreshRate(window, screenMaxRefreshRate);\n"
                "    }",
            ],
            "    // COLGRAM_CG64_CRYOCORE_ADAPTIVE_HZ = 1\n"
            "    public static void setPreferredMaxRefreshRate(Window window) {\n"
            "        org.telegram.ui.ColgramAdaptiveHz.requestMaxRate(window);\n"
            "    }",
            "AndroidUtilities.setPreferredMaxRefreshRate delegate to ColgramAdaptiveHz (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_ADAPTIVE_HZ = 1",
            eol_patch_fn=eol_patch_fn,
        )

    la_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui",
        "LaunchActivity.java",
    )
    if os.path.isfile(la_path):
        changed |= _patch_once(
            la_path,
            [
                "    @Override\n"
                "    public void onUserInteraction() {\n"
                "        super.onUserInteraction();\n"
                "        voipLaunchedInBackground = false;\n"
                "    }",
            ],
            "    // COLGRAM_CG64_CRYOCORE_LA_TOUCH = 1\n"
            "    @Override\n"
            "    public boolean dispatchTouchEvent(MotionEvent ev) {\n"
            "        ColgramAdaptiveHz.onTouchEvent(getWindow(), ev);\n"
            "        return super.dispatchTouchEvent(ev);\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public void onUserInteraction() {\n"
            "        super.onUserInteraction();\n"
            "        voipLaunchedInBackground = false;\n"
            "    }",
            "LaunchActivity.dispatchTouchEvent hook ColgramAdaptiveHz (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_LA_TOUCH = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            la_path,
            [
                "        if (ColgramGlobalOrbController.getInstance() != null) {\n"
                "            ColgramGlobalOrbController.getInstance().setHostPaused(true);\n"
                "        }",
            ],
            "        if (ColgramGlobalOrbController.getInstance() != null) {\n"
            "            ColgramGlobalOrbController.getInstance().setHostPaused(true);\n"
            "        }\n"
            "        // COLGRAM_CG64_CRYOCORE_LA_PAUSE = 1\n"
            "        ColgramAdaptiveHz.onHostPaused(getWindow());\n"
            "        org.telegram.messenger.utils.Choreographer60FpsContent.getInstance().setHostPaused(true);",
            "LaunchActivity.onPause pause ColgramAdaptiveHz & Choreographer60FpsContent (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_LA_PAUSE = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            la_path,
            [
                "        if (ColgramGlobalOrbController.getInstance() != null) {\n"
                "            ColgramGlobalOrbController.getInstance().setHostPaused(false);\n"
                "        }",
            ],
            "        if (ColgramGlobalOrbController.getInstance() != null) {\n"
            "            ColgramGlobalOrbController.getInstance().setHostPaused(false);\n"
            "        }\n"
            "        // COLGRAM_CG64_CRYOCORE_LA_RESUME = 1\n"
            "        ColgramAdaptiveHz.onHostResumed(getWindow());\n"
            "        org.telegram.messenger.utils.Choreographer60FpsContent.getInstance().setHostPaused(false);",
            "LaunchActivity.onResume resume ColgramAdaptiveHz & Choreographer60FpsContent (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_LA_RESUME = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            la_path,
            [
                "    public void onConfigurationChanged(Configuration newConfig) {\n"
                "        AndroidUtilities.checkDisplaySize(this, newConfig);\n"
                "        orientationController.update();\n"
                "        AndroidUtilities.setPreferredMaxRefreshRate(getWindow());",
                "    public void onConfigurationChanged(Configuration newConfig) {\n"
                "        AndroidUtilities.checkDisplaySize(this, newConfig);\n"
                "        AndroidUtilities.setPreferredMaxRefreshRate(getWindow());",
            ],
            "    public void onConfigurationChanged(Configuration newConfig) {\n"
            "        AndroidUtilities.checkDisplaySize(this, newConfig);\n"
            "        orientationController.update();\n"
            "        // COLGRAM_CG64_CRYOCORE_LA_CONFIG = 1\n"
            "        ColgramAdaptiveHz.onConfigurationChanged(getWindow());",
            "LaunchActivity.onConfigurationChanged notify ColgramAdaptiveHz (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_LA_CONFIG = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            la_path,
            [
                "        super.onDestroy();\n"
                "        onFinish();",
            ],
            "        super.onDestroy();\n"
            "        // COLGRAM_CG64_CRYOCORE_LA_DESTROY = 1\n"
            "        ColgramAdaptiveHz.clearWindow(getWindow());\n"
            "        onFinish();",
            "LaunchActivity.onDestroy clear ColgramAdaptiveHz window (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_LA_DESTROY = 1",
            eol_patch_fn=eol_patch_fn,
        )

    return changed


def _patch_blur3_and_liquid_glass(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False

    ds_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "blur3",
        "DownscaleScrollableNoiseSuppressor.java",
    )
    if os.path.isfile(ds_path):
        changed |= _patch_once(
            ds_path,
            [
                "            renderNodeDownsampled[0].setPosition(0, 0, downsampledWidth, downsampledHeight);\n"
                "            canvas = renderNodeDownsampled[0].beginRecording(downsampledWidth, downsampledHeight);\n"
                "            canvas.scale(scaleX, scaleY);\n"
                "            canvas.drawRenderNode(renderNodeOriginalWithOffset);\n"
                "            renderNodeDownsampled[0].endRecording();\n"
                "\n"
                "            for (int a = 0; a < renderNodeDownsampled.length; a++) {",
            ],
            "            // COLGRAM_CG64_CRYOCORE_BLUR3_DEDUP = 1\n"
            "            for (int a = 0; a < renderNodeDownsampled.length; a++) {",
            "DownscaleScrollableNoiseSuppressor remove duplicate a==0 record (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_BLUR3_DEDUP = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            ds_path,
            [
                "    public void onScrolled(float dx, float dy) {\n"
                "        for (int a = 0; a < rectRenderNodesCount; a++) {\n"
                "            final SourcePart sourcePart = rectRenderNodes.get(a);\n"
                "            sourcePart.renderNodesForBlur.onScrolled(dx, dy);\n"
                "            if (sourcePart.renderNodesForGlass != null) {\n"
                "                sourcePart.renderNodesForGlass.onScrolled(dx, dy);\n"
                "            }\n"
                "        }\n"
                "    }",
            ],
            "    // COLGRAM_CG64_CRYOCORE_BLUR3_SCROLL_DELTA = 1\n"
            "    public void onScrolled(float dx, float dy) {\n"
            "        if (dx == 0f && dy == 0f) {\n"
            "            return;\n"
            "        }\n"
            "        for (int a = 0; a < rectRenderNodesCount; a++) {\n"
            "            final SourcePart sourcePart = rectRenderNodes.get(a);\n"
            "            sourcePart.renderNodesForBlur.onScrolled(dx, dy);\n"
            "            if (sourcePart.renderNodesForGlass != null) {\n"
            "                sourcePart.renderNodesForGlass.onScrolled(dx, dy);\n"
            "            }\n"
            "        }\n"
            "    }",
            "DownscaleScrollableNoiseSuppressor skip zero-delta scroll updates (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_BLUR3_SCROLL_DELTA = 1",
            eol_patch_fn=eol_patch_fn,
        )

    brn_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "blur3",
        "drawable", "BlurredBackgroundDrawableRenderNode.java",
    )
    if os.path.isfile(brn_path):
        changed |= _patch_once(
            brn_path,
            [
                "    private boolean renderNodeInvalidated;",
            ],
            "    // COLGRAM_CG64_CRYOCORE_BRN_SHADOW_CACHE = 1\n"
            "    private boolean renderNodeInvalidated;\n"
            "    private int lastShadowLayerColor;\n"
            "    private float lastShadowLayerRadius = -1f;\n"
            "    private float lastShadowLayerDx;\n"
            "    private float lastShadowLayerDy;",
            "BlurredBackgroundDrawableRenderNode shadow cache fields (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_BRN_SHADOW_CACHE = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            brn_path,
            [
                "        source.draw(c, sL, sT, sR, sB);\n"
                "        c.save();\n"
                "        renderNodeFill.endRecording();",
            ],
            "        // COLGRAM_CG64_CRYOCORE_BRN_RESTORE = 1\n"
            "        source.draw(c, sL, sT, sR, sB);\n"
            "        c.restore();\n"
            "        renderNodeFill.endRecording();",
            "BlurredBackgroundDrawableRenderNode fix c.save() -> c.restore() (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_BRN_RESTORE = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            brn_path,
            [
                "        paintShadow.setShadowLayer(shadowLayerRadius, shadowLayerDx, shadowLayerDy, shadowColor);\n"
                "        paintStrokeTop.setColor(strokeColorTop);",
            ],
            "        lastShadowLayerColor = shadowColor;\n"
            "        lastShadowLayerRadius = shadowLayerRadius;\n"
            "        lastShadowLayerDx = shadowLayerDx;\n"
            "        lastShadowLayerDy = shadowLayerDy;\n"
            "        paintShadow.setShadowLayer(shadowLayerRadius, shadowLayerDx, shadowLayerDy, shadowColor);\n"
            "        paintStrokeTop.setColor(strokeColorTop);",
            "BlurredBackgroundDrawableRenderNode seed shadow cache in updateColors (CG64)",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            brn_path,
            [
                "        if (Color.alpha(color) != 0) {\n"
                "            paintShadow.setShadowLayer(shadowLayerRadius, shadowLayerDx, shadowLayerDy, color);\n"
                "            boundProps.drawShadows(canvas, paintShadow, inAppKeyboardOptimization);\n"
                "        }",
            ],
            "        if (Color.alpha(color) != 0) {\n"
            "            if (lastShadowLayerColor != color\n"
            "                    || lastShadowLayerRadius != shadowLayerRadius\n"
            "                    || lastShadowLayerDx != shadowLayerDx\n"
            "                    || lastShadowLayerDy != shadowLayerDy) {\n"
            "                lastShadowLayerColor = color;\n"
            "                lastShadowLayerRadius = shadowLayerRadius;\n"
            "                lastShadowLayerDx = shadowLayerDx;\n"
            "                lastShadowLayerDy = shadowLayerDy;\n"
            "                paintShadow.setShadowLayer(shadowLayerRadius, shadowLayerDx, shadowLayerDy, color);\n"
            "            }\n"
            "            boundProps.drawShadows(canvas, paintShadow, inAppKeyboardOptimization);\n"
            "        }",
            "BlurredBackgroundDrawableRenderNode cache shadow layer params in draw (CG64)",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            brn_path,
            [
                "    @Override\n"
                "    public void setAlpha(int alpha) {\n"
                "        final int oldAlpha = getAlpha();\n"
                "\n"
                "        super.setAlpha(alpha);\n"
                "        renderNode.setAlpha(alpha / 255f);\n"
                "        renderNodeInvalidated = true;\n"
                "\n"
                "        if (oldAlpha == 0 && alpha > 0) {\n"
                "            source.dispatchOnDrawablesRelativePositionChange();\n"
                "        }\n"
                "    }",
            ],
            "    // COLGRAM_CG64_CRYOCORE_BRN_ALPHA = 1\n"
            "    @Override\n"
            "    public void setAlpha(int alpha) {\n"
            "        final int oldAlpha = getAlpha();\n"
            "        if (oldAlpha == alpha) {\n"
            "            return;\n"
            "        }\n"
            "\n"
            "        super.setAlpha(alpha);\n"
            "        renderNode.setAlpha(alpha / 255f);\n"
            "\n"
            "        if (oldAlpha == 0 && alpha > 0) {\n"
            "            source.dispatchOnDrawablesRelativePositionChange();\n"
            "        }\n"
            "    }",
            "BlurredBackgroundDrawableRenderNode avoid display-list invalidation on setAlpha (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_BRN_ALPHA = 1",
            eol_patch_fn=eol_patch_fn,
        )
    else:
        bbd_path = os.path.join(
            repo_path,
            "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "blur3",
            "drawable", "BlurredBackgroundDrawable.java",
        )
        if os.path.isfile(bbd_path):
            changed |= _patch_once(
                bbd_path,
                [
                    "        private LiquidGlassEffect liquidGlassEffect;\n"
                    "        private boolean invalidated = true;",
                ],
                "        // COLGRAM_CG64_CRYOCORE_BRN_SHADOW_CACHE = 1\n"
                "        private LiquidGlassEffect liquidGlassEffect;\n"
                "        private boolean invalidated = true;\n"
                "        private int lastShadowLayerColor;\n"
                "        private float lastShadowLayerRadius = -1f;\n"
                "        private float lastShadowLayerDx;\n"
                "        private float lastShadowLayerDy;",
                "BlurredBackgroundDrawable.ImplRenderNode shadow cache fields (CG64/13.4.6)",
                marker="COLGRAM_CG64_CRYOCORE_BRN_SHADOW_CACHE = 1",
                eol_patch_fn=eol_patch_fn,
            )

            changed |= _patch_once(
                bbd_path,
                [
                    "        @Override\n"
                    "        void setAlpha(float alpha) {\n"
                    "            renderNode.setAlpha(alpha);\n"
                    "        }",
                ],
                "        // COLGRAM_CG64_CRYOCORE_BRN_ALPHA = 1\n"
                "        @Override\n"
                "        void setAlpha(float alpha) {\n"
                "            if (renderNode.getAlpha() == alpha) {\n"
                "                return;\n"
                "            }\n"
                "            renderNode.setAlpha(alpha);\n"
                "        }",
                "BlurredBackgroundDrawable.ImplRenderNode skip redundant setAlpha (CG64/13.4.6)",
                marker="COLGRAM_CG64_CRYOCORE_BRN_ALPHA = 1",
                eol_patch_fn=eol_patch_fn,
            )

            changed |= _patch_once(
                bbd_path,
                [
                    "            final int color = Theme.multAlpha(shadowColor, renderNode.getAlpha() * shadowAlpha);\n"
                    "            if (Color.alpha(color) != 0) {\n"
                    "                paintShadow.setShadowLayer(shadowLayerRadius, shadowLayerDx, shadowLayerDy, color);\n"
                    "                boundProps.drawShadows(canvas, paintShadow, inAppKeyboardOptimization);\n"
                    "            }\n"
                    "            final int outlineShadow = Theme.multAlpha(outlineShadowColor, renderNode.getAlpha() * shadowAlpha);\n"
                    "            if (Color.alpha(outlineShadow) != 0) {\n"
                    "                paintShadow.setShadowLayer(OUTLINE_SHADOW_RADIUS, 0, 0, outlineShadow);\n"
                    "                boundProps.drawShadows(canvas, paintShadow, inAppKeyboardOptimization);\n"
                    "            }",
                ],
                "            final int color = Theme.multAlpha(shadowColor, renderNode.getAlpha() * shadowAlpha);\n"
                "            if (Color.alpha(color) != 0) {\n"
                "                if (lastShadowLayerColor != color\n"
                "                        || lastShadowLayerRadius != shadowLayerRadius\n"
                "                        || lastShadowLayerDx != shadowLayerDx\n"
                "                        || lastShadowLayerDy != shadowLayerDy) {\n"
                "                    lastShadowLayerColor = color;\n"
                "                    lastShadowLayerRadius = shadowLayerRadius;\n"
                "                    lastShadowLayerDx = shadowLayerDx;\n"
                "                    lastShadowLayerDy = shadowLayerDy;\n"
                "                    paintShadow.setShadowLayer(shadowLayerRadius, shadowLayerDx, shadowLayerDy, color);\n"
                "                }\n"
                "                boundProps.drawShadows(canvas, paintShadow, inAppKeyboardOptimization);\n"
                "            }\n"
                "            final int outlineShadow = Theme.multAlpha(outlineShadowColor, renderNode.getAlpha() * shadowAlpha);\n"
                "            if (Color.alpha(outlineShadow) != 0) {\n"
                "                if (lastShadowLayerColor != outlineShadow\n"
                "                        || lastShadowLayerRadius != OUTLINE_SHADOW_RADIUS\n"
                "                        || lastShadowLayerDx != 0f\n"
                "                        || lastShadowLayerDy != 0f) {\n"
                "                    lastShadowLayerColor = outlineShadow;\n"
                "                    lastShadowLayerRadius = OUTLINE_SHADOW_RADIUS;\n"
                "                    lastShadowLayerDx = 0f;\n"
                "                    lastShadowLayerDy = 0f;\n"
                "                    paintShadow.setShadowLayer(OUTLINE_SHADOW_RADIUS, 0, 0, outlineShadow);\n"
                "                }\n"
                "                boundProps.drawShadows(canvas, paintShadow, inAppKeyboardOptimization);\n"
                "            }",
                "BlurredBackgroundDrawable.ImplRenderNode cache shadow layer params in draw (CG64/13.4.6)",
                eol_patch_fn=eol_patch_fn,
            )

    nf_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui",
        "ColgramNewsFeedActivity.java",
    )
    if os.path.isfile(nf_path):
        changed |= _patch_once(
            nf_path,
            [
                "                                if (iBlur3SourceGlassFrosted != null && !iBlur3SourceGlassFrosted.inRecording()) {\n"
                "                                    final Canvas c = iBlur3SourceGlassFrosted.beginRecording(width, height);\n"
                "                                    c.drawColor(bgColor);\n"
                "                                    scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_FROSTED_GLASS);\n"
                "                                    iBlur3SourceGlassFrosted.endRecording();\n"
                "                                }\n"
                "                                if (iBlur3SourceGlass != null && !iBlur3SourceGlass.inRecording()) {\n"
                "                                    final Canvas c = iBlur3SourceGlass.beginRecording(width, height);\n"
                "                                    c.drawColor(bgColor);\n"
                "                                    scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);\n"
                "                                    iBlur3SourceGlass.endRecording();\n"
                "                                }",
            ],
            "                                // COLGRAM_CG64_CRYOCORE_NEWS_BLUR_GATE = 1\n"
            "                                final boolean frostedVisible = premiumHeaderContainer != null\n"
            "                                        && premiumHeaderContainer.getVisibility() == View.VISIBLE\n"
            "                                        && headerFadeDrawable != null;\n"
            "                                if (frostedVisible && iBlur3SourceGlassFrosted != null && !iBlur3SourceGlassFrosted.inRecording()) {\n"
            "                                    final Canvas c = iBlur3SourceGlassFrosted.beginRecording(width, height);\n"
            "                                    c.drawColor(bgColor);\n"
            "                                    scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_FROSTED_GLASS);\n"
            "                                    iBlur3SourceGlassFrosted.endRecording();\n"
            "                                }\n"
            "                                final boolean glassVisible = (backGlassBtn != null && backGlassBtn.getVisibility() == View.VISIBLE)\n"
            "                                        || (slidersGlassBtn != null && slidersGlassBtn.getVisibility() == View.VISIBLE)\n"
            "                                        || (segmentedCapsule != null && segmentedCapsule.getVisibility() == View.VISIBLE)\n"
            "                                        || (expandGlassBtn != null && expandGlassBtn.getVisibility() == View.VISIBLE);\n"
            "                                if (glassVisible && iBlur3SourceGlass != null && !iBlur3SourceGlass.inRecording()) {\n"
            "                                    final Canvas c = iBlur3SourceGlass.beginRecording(width, height);\n"
            "                                    c.drawColor(bgColor);\n"
            "                                    scrollableViewNoiseSuppressor.draw(c, DownscaleScrollableNoiseSuppressor.DRAW_GLASS);\n"
            "                                    iBlur3SourceGlass.endRecording();\n"
            "                                }",
            "ColgramNewsFeedActivity gate frosted/glass blur records to visible consumers (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_NEWS_BLUR_GATE = 1",
            eol_patch_fn=eol_patch_fn,
        )

    return changed


def _patch_rlottie_and_emoji(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False

    rl_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components",
        "RLottieDrawable.java",
    )
    if os.path.isfile(rl_path):
        changed |= _patch_once(
            rl_path,
            [
                "                lottieCacheGenerateQueue = new DispatchQueue(\"cache generator queue\");",
                "    public static void createCacheGenQueue() {\n"
                "        lottieCacheGenerateQueue = new DispatchQueue(\"cache generator queue\");\n"
                "    }",
                "                // COLGRAM_CG64_CRYOCORE_RLOTTIE_BG_PRIO = 1\n"
                "                lottieCacheGenerateQueue = new DispatchQueue(\"cache generator queue\", true, android.os.Process.THREAD_PRIORITY_BACKGROUND);",
            ],
            "                // COLGRAM_CG64_CRYOCORE_RLOTTIE_BG_PRIO = 1\n"
            "                // COLGRAM_CG84_RLOTTIE_CACHE_PRIO = 1\n"
            "                lottieCacheGenerateQueue = new DispatchQueue(\"cache generator queue\", true, android.os.Process.THREAD_PRIORITY_DEFAULT + 4);",
            "RLottieDrawable lottieCacheGenerateQueue THREAD_PRIORITY_DEFAULT + 4 (CG64/CG84)",
            marker="COLGRAM_CG84_RLOTTIE_CACHE_PRIO = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            rl_path,
            [
                "    private static final int PAUSE_AFTER_TICKS = 10;",
            ],
            "    // COLGRAM_CG64_CRYOCORE_RLOTTIE_TICKS = 1\n"
            "    private static final int PAUSE_AFTER_TICKS = 3;",
            "RLottieDrawable lower PAUSE_AFTER_TICKS 10 -> 3 (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_RLOTTIE_TICKS = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            rl_path,
            [
                "    private boolean colgramShouldPauseDecorativeNow() {\n"
                "        if (!colgramIsDecorativeLoop() || renderingBitmap == null) {\n"
                "            return false;\n"
                "        }\n"
                "        // colgram-cg62-rlottie-interactive-keepalive\n"
                "        android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
                "        if (ctx == null) {\n"
                "            return false;\n"
                "        }\n"
                "        return org.colgram.core.ColgramOptimizer.getEcoMode(ctx) == org.colgram.core.ColgramOptimizer.ECO_ULTRA\n"
                "                || org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)\n"
                "                || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)\n"
                "                || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx);\n"
                "    }",
            ],
            "    // COLGRAM_CG64_CRYOCORE_RLOTTIE_OCCLUDE = 1\n"
            "    private boolean colgramIsOccludedByFullscreenOverlay() {\n"
            "        try {\n"
            "            if (org.telegram.ui.PhotoViewer.hasInstance() && org.telegram.ui.PhotoViewer.getInstance().isVisible()) {\n"
            "                return true;\n"
            "            }\n"
            "            for (int i = org.telegram.ui.Stories.StoryViewer.globalInstances.size() - 1; i >= 0; i--) {\n"
            "                org.telegram.ui.Stories.StoryViewer sv = org.telegram.ui.Stories.StoryViewer.globalInstances.get(i);\n"
            "                if (sv != null && sv.isShown()) {\n"
            "                    return true;\n"
            "                }\n"
            "            }\n"
            "        } catch (Throwable ignored) {}\n"
            "        return false;\n"
            "    }\n"
            "\n"
            "    // COLGRAM_CG68_RLOTTIE_LOCKFREE_DRAW_STAMP = 1\n"
            "    private volatile long colgramLastDrawUptimeMs = 0L;\n"
            "\n"
            "    private boolean colgramHasVisibleParentView() {\n"
            "        long last = colgramLastDrawUptimeMs;\n"
            "        if (last <= 0L) {\n"
            "            return true;\n"
            "        }\n"
            "        long now = android.os.SystemClock.uptimeMillis();\n"
            "        return now < last || (now - last) <= 2000L;\n"
            "    }\n"
            "\n"
            "    private boolean colgramShouldPauseDecorativeNow() {\n"
            "        if (!colgramIsDecorativeLoop() || renderingBitmap == null) {\n"
            "            return false;\n"
            "        }\n"
            "        // colgram-cg62-rlottie-interactive-keepalive\n"
            "        if (org.telegram.messenger.ApplicationLoader.mainInterfacePaused || colgramIsOccludedByFullscreenOverlay()) {\n"
            "            return true;\n"
            "        }\n"
            "        android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
            "        if (ctx == null) {\n"
            "            return false;\n"
            "        }\n"
            "        boolean warmOrCoolLock = org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isCoolLockActive(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isThermalThrottled(ctx);\n"
            "        if (warmOrCoolLock && !colgramHasVisibleParentView()) {\n"
            "            return true;\n"
            "        }\n"
            "        return org.colgram.core.ColgramOptimizer.getEcoMode(ctx) == org.colgram.core.ColgramOptimizer.ECO_ULTRA\n"
            "                || org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)\n"
            "                || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx);\n"
            "    }",
            "RLottieDrawable pause when paused or occluded by fullscreen overlay (CG64 CG62-safe)",
            marker="COLGRAM_CG64_CRYOCORE_RLOTTIE_OCCLUDE = 1",
            eol_patch_fn=eol_patch_fn,
        )

        # Also upgrade already-patched trees (without warm thermal cap / off-screen decorative pause)
        changed |= _patch_if_present(
            rl_path,
            [
                "    private boolean colgramShouldPauseDecorativeNow() {\n"
                "        if (!colgramIsDecorativeLoop() || renderingBitmap == null) {\n"
                "            return false;\n"
                "        }\n"
                "        // colgram-cg62-rlottie-interactive-keepalive\n"
                "        if (org.telegram.messenger.ApplicationLoader.mainInterfacePaused || colgramIsOccludedByFullscreenOverlay()) {\n"
                "            return true;\n"
                "        }\n"
                "        android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
                "        if (ctx == null) {\n"
                "            return false;\n"
                "        }\n"
                "        return org.colgram.core.ColgramOptimizer.getEcoMode(ctx) == org.colgram.core.ColgramOptimizer.ECO_ULTRA\n"
                "                || org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)\n"
                "                || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)\n"
                "                || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx);\n"
                "    }",
            ],
            "    // COLGRAM_CG68_RLOTTIE_LOCKFREE_DRAW_STAMP = 1\n"
            "    private volatile long colgramLastDrawUptimeMs = 0L;\n"
            "\n"
            "    private boolean colgramHasVisibleParentView() {\n"
            "        long last = colgramLastDrawUptimeMs;\n"
            "        if (last <= 0L) {\n"
            "            return true;\n"
            "        }\n"
            "        long now = android.os.SystemClock.uptimeMillis();\n"
            "        return now < last || (now - last) <= 2000L;\n"
            "    }\n"
            "\n"
            "    private boolean colgramShouldPauseDecorativeNow() {\n"
            "        if (!colgramIsDecorativeLoop() || renderingBitmap == null) {\n"
            "            return false;\n"
            "        }\n"
            "        // colgram-cg62-rlottie-interactive-keepalive\n"
            "        if (org.telegram.messenger.ApplicationLoader.mainInterfacePaused || colgramIsOccludedByFullscreenOverlay()) {\n"
            "            return true;\n"
            "        }\n"
            "        android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
            "        if (ctx == null) {\n"
            "            return false;\n"
            "        }\n"
            "        boolean warmOrCoolLock = org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isCoolLockActive(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isThermalThrottled(ctx);\n"
            "        if (warmOrCoolLock && !colgramHasVisibleParentView()) {\n"
            "            return true;\n"
            "        }\n"
            "        return org.colgram.core.ColgramOptimizer.getEcoMode(ctx) == org.colgram.core.ColgramOptimizer.ECO_ULTRA\n"
            "                || org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)\n"
            "                || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx);\n"
            "    }",
            "RLottieDrawable pause off-screen decorative rows when warm/hot (CG64 thermal v2)",
            marker="COLGRAM_CG64_CRYOCORE_RLOTTIE_THERMAL_V2 = 1",
            eol_patch_fn=eol_patch_fn,
        )

        # Upgrade previously patched ReferenceList index loop or CG64.x for-each loop to CG68 lock-free draw stamp
        changed |= _patch_if_present(
            rl_path,
            [
                "    // COLGRAM_CG64_CRYOCORE_RLOTTIE_THERMAL_V2 = 1\n"
                "    // COLGRAM_CG64_CRYOCORE_RLOTTIE_REFLIST_FOREACH = 1\n"
                "    private boolean colgramHasVisibleParentView() {\n"
                "        if (parentViews == null || parentViews.isEmpty()) {\n"
                "            return true;\n"
                "        }\n"
                "        boolean visible = false;\n"
                "        for (org.telegram.messenger.ImageReceiver ir : parentViews) {\n"
                "            if (ir != null) {\n"
                "                android.view.View pv = ir.getParentView();\n"
                "                if (pv != null && pv.isAttachedToWindow() && pv.getVisibility() == android.view.View.VISIBLE && pv.isShown()) {\n"
                "                    visible = true;\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "        return visible;\n"
                "    }",
                "    // COLGRAM_CG64_CRYOCORE_RLOTTIE_REFLIST_FOREACH = 1\n"
                "    private boolean colgramHasVisibleParentView() {\n"
                "        if (parentViews == null || parentViews.isEmpty()) {\n"
                "            return true;\n"
                "        }\n"
                "        boolean visible = false;\n"
                "        for (org.telegram.messenger.ImageReceiver ir : parentViews) {\n"
                "            if (ir != null) {\n"
                "                android.view.View pv = ir.getParentView();\n"
                "                if (pv != null && pv.isAttachedToWindow() && pv.getVisibility() == android.view.View.VISIBLE && pv.isShown()) {\n"
                "                    visible = true;\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "        return visible;\n"
                "    }",
                "    private boolean colgramHasVisibleParentView() {\n"
                "        if (parentViews == null || parentViews.isEmpty()) {\n"
                "            return true;\n"
                "        }\n"
                "        for (int i = 0, n = parentViews.size(); i < n; i++) {\n"
                "            org.telegram.messenger.ImageReceiver ir = parentViews.get(i);\n"
                "            if (ir != null) {\n"
                "                android.view.View pv = ir.getParentView();\n"
                "                if (pv != null && pv.isAttachedToWindow() && pv.getVisibility() == android.view.View.VISIBLE && pv.isShown()) {\n"
                "                    return true;\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "        return false;\n"
                "    }",
            ],
            "    // COLGRAM_CG68_RLOTTIE_LOCKFREE_DRAW_STAMP = 1\n"
            "    private volatile long colgramLastDrawUptimeMs = 0L;\n"
            "\n"
            "    private boolean colgramHasVisibleParentView() {\n"
            "        long last = colgramLastDrawUptimeMs;\n"
            "        if (last <= 0L) {\n"
            "            return true;\n"
            "        }\n"
            "        long now = android.os.SystemClock.uptimeMillis();\n"
            "        return now < last || (now - last) <= 2000L;\n"
            "    }",
            "RLottieDrawable replace parentViews ReferenceList lock with lock-free draw timestamp (CG68)",
            marker="COLGRAM_CG68_RLOTTIE_LOCKFREE_DRAW_STAMP = 1",
            eol_patch_fn=eol_patch_fn,
        )

        changed |= _patch_once(
            rl_path,
            [
                "    public final void drawInternal(Canvas canvas, Paint overridePaint, boolean drawInBackground, long time, int threadIndex) {\n"
                "        if (!canLoadFrames() || destroyWhenDone) {\n"
                "            return;\n"
                "        }",
            ],
            "    public final void drawInternal(Canvas canvas, Paint overridePaint, boolean drawInBackground, long time, int threadIndex) {\n"
            "        if (!canLoadFrames() || destroyWhenDone) {\n"
            "            return;\n"
            "        }\n"
            "        // COLGRAM_CG68_RLOTTIE_STAMP_DRAW = 1\n"
            "        if (!drawInBackground) {\n"
            "            colgramLastDrawUptimeMs = android.os.SystemClock.uptimeMillis();\n"
            "        }",
            "RLottieDrawable stamp colgramLastDrawUptimeMs in drawInternal (CG68 lock-free)",
            marker="COLGRAM_CG68_RLOTTIE_STAMP_DRAW = 1",
            eol_patch_fn=eol_patch_fn,
        ) if "drawInternal(Canvas canvas, Paint overridePaint, boolean drawInBackground" in _read_norm(rl_path)[0] else _patch_once(
            rl_path,
            [
                "    public final void drawInternal(Canvas canvas, Paint overridePaint, long time) {\n"
                "        if (!canLoadFrames() || destroyWhenDone) {\n"
                "            return;\n"
                "        }",
            ],
            "    public final void drawInternal(Canvas canvas, Paint overridePaint, long time) {\n"
            "        if (!canLoadFrames() || destroyWhenDone) {\n"
            "            return;\n"
            "        }\n"
            "        // COLGRAM_CG68_RLOTTIE_STAMP_DRAW = 1\n"
            "        colgramLastDrawUptimeMs = android.os.SystemClock.uptimeMillis();",
            "RLottieDrawable stamp colgramLastDrawUptimeMs in drawInternal (CG68 lock-free)",
            marker="COLGRAM_CG68_RLOTTIE_STAMP_DRAW = 1",
            eol_patch_fn=eol_patch_fn,
        )

        # Restore thermal 20-30fps cap on warm/hot devices (33ms ~30fps warm/Cool-Lock, 50ms ~20fps hot/ultra/powersave)
        changed |= _patch_once(
            rl_path,
            [
                "    private long colgramDecorativeMinIntervalMs() {\n"
                "        if (!colgramIsDecorativeLoop() || renderingBitmap == null) {\n"
                "            return 0L;\n"
                "        }\n"
                "        android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
                "        if (ctx == null) {\n"
                "            return 0L;\n"
                "        }\n"
                "        if (org.colgram.core.ColgramOptimizer.getEcoMode(ctx) == org.colgram.core.ColgramOptimizer.ECO_ULTRA\n"
                "                || org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)\n"
                "                || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)\n"
                "                || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx)) {\n"
                "            long intervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(ctx);\n"
                "            return intervalMs > 16L ? intervalMs : 0L;\n"
                "        }\n"
                "        return 0L;\n"
                "    }",
            ],
            "    // COLGRAM_CG64_CRYOCORE_RLOTTIE_FPS_CAP = 1\n"
            "    private long colgramDecorativeMinIntervalMs() {\n"
            "        if (!colgramIsDecorativeLoop() || renderingBitmap == null) {\n"
            "            return 0L;\n"
            "        }\n"
            "        android.content.Context ctx = org.telegram.messenger.ApplicationLoader.applicationContext;\n"
            "        if (ctx == null) {\n"
            "            return 0L;\n"
            "        }\n"
            "        if (org.colgram.core.ColgramOptimizer.getEcoMode(ctx) == org.colgram.core.ColgramOptimizer.ECO_ULTRA\n"
            "                || org.colgram.core.ColgramPowerGuard.isDeviceIdle(ctx)\n"
            "                || !org.colgram.core.ColgramPowerGuard.isScreenInteractive(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isThermalThrottled(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isWarmOrHotThermal(ctx)\n"
            "                || org.colgram.core.ColgramPowerGuard.isCoolLockActive(ctx)) {\n"
            "            long intervalMs = org.colgram.core.ColgramOptimizer.getRecommendedDecorativeFpsIntervalMs(ctx);\n"
            "            return intervalMs > 16L ? intervalMs : 33L;\n"
            "        }\n"
            "        return 0L;\n"
            "    }",
            "RLottieDrawable restore thermal 20-30fps cap on warm/Cool-Lock/hot devices (CG64)",
            marker="COLGRAM_CG64_CRYOCORE_RLOTTIE_FPS_CAP = 1",
            eol_patch_fn=eol_patch_fn,
        )

    ae_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components",
        "AnimatedEmojiDrawable.java",
    )
    if os.path.isfile(ae_path):
        changed |= _patch_once(
            ae_path,
            [
                "            if (particlesAlpha > 0) {\n"
                "                particles.setBounds(bounds);\n"
                "                particles.process();\n"
                "                particles.draw(canvas, Theme.multAlpha(lastColor == null ? 0xFFFFFFFF : lastColor, particlesAlpha));\n"
                "                Choreographer60FpsContent.getInstance().addFrameCallback(invalidateRunnable, 15);\n"
                "            } else {\n"
                "                Choreographer60FpsContent.getInstance().removeFrameCallback(invalidateRunnable);\n"
                "            }",
            ],
            "            // COLGRAM_CG64_CRYOCORE_EMOJI_PARTICLE_GATE = 1\n"
            "            if (particlesAlpha > 0 && particles != null) {\n"
            "                particles.setBounds(bounds);\n"
            "                particles.process();\n"
            "                particles.draw(canvas, Theme.multAlpha(lastColor == null ? 0xFFFFFFFF : lastColor, particlesAlpha));\n"
            "                boolean colgramCanTick = attached\n"
            "                        && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused\n"
            "                        && (parentView == null || (parentView.isAttachedToWindow() && parentView.getVisibility() == View.VISIBLE && parentView.isShown()));\n"
            "                if (colgramCanTick) {\n"
            "                    Choreographer60FpsContent.getInstance().addFrameCallback(invalidateRunnable, 15);\n"
            "                } else {\n"
            "                    Choreographer60FpsContent.getInstance().removeFrameCallback(invalidateRunnable);\n"
            "                }\n"
            "            } else {\n"
            "                Choreographer60FpsContent.getInstance().removeFrameCallback(invalidateRunnable);\n"
            "            }",
            "AnimatedEmojiDrawable gate SwapAnimatedEmojiDrawable particle callback (CG64 CG62-safe)",
            marker="COLGRAM_CG64_CRYOCORE_EMOJI_PARTICLE_GATE = 1",
            eol_patch_fn=eol_patch_fn,
        )

    return changed


def _patch_dialog_cell_savelayer(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells",
        "DialogCell.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_once(
        path,
        [
            "                    canvas.saveLayerAlpha(0, 0, getMeasuredWidth(), getMeasuredHeight(), 255, Canvas.ALL_SAVE_FLAG);\n"
            "                    canvas.clipRect(nameLeft, 0, nameLeft + nameWidth, getMeasuredHeight());",
        ],
        "                    // COLGRAM_CG64_CRYOCORE_DIALOG_SAVELAYER = 1\n"
        "                    int colgramNameH = Math.max(dp(24), nameLayout.getHeight() + dp(4));\n"
        "                    int colgramSaveTop = Math.max(0, nameTop - dp(2));\n"
        "                    int colgramSaveBottom = Math.min(getMeasuredHeight(), nameTop + colgramNameH);\n"
        "                    int colgramSaveLeft = Math.max(0, nameLeft);\n"
        "                    int colgramSaveRight = Math.min(getMeasuredWidth(), nameLeft + nameWidth);\n"
        "                    canvas.saveLayerAlpha(colgramSaveLeft, colgramSaveTop, colgramSaveRight, colgramSaveBottom, 255, Canvas.ALL_SAVE_FLAG);\n"
        "                    canvas.clipRect(colgramSaveLeft, colgramSaveTop, colgramSaveRight, colgramSaveBottom);",
        "DialogCell tighten saveLayerAlpha bounds on truncated chat titles (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_DIALOG_SAVELAYER = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_chat_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui",
        "ChatActivity.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    # [TOP-7] Gate skeleton MotionBackgroundDrawable indeterminate spin & cap refresh at ~30fps
    changed |= _patch_once(
        path,
        [
            "            if (wallpaper instanceof MotionBackgroundDrawable) {\n"
            "                MotionBackgroundDrawable motion = (MotionBackgroundDrawable) wallpaper;\n"
            "                if (((MotionBackgroundDrawable) wallpaper).isIndeterminateAnimation() != rotate) {\n"
            "                    if (!rotate) {\n"
            "                        motion.generateNextGradient();\n"
            "                    }\n"
            "                    motion.setIndeterminateAnimation(rotate);\n"
            "                    motion.setIndeterminateSpeedScale(rotate ? 1.5f : 1f);\n"
            "                    motion.updateAnimation();\n"
            "                } else if (rotate) {\n"
            "                    motion.updateAnimation();\n"
            "                }\n"
            "            }",
        ],
        "            // COLGRAM_CG64_CRYOCORE_SKELETON_MOTION = 1\n"
        "            if (wallpaper instanceof MotionBackgroundDrawable) {\n"
        "                MotionBackgroundDrawable motion = (MotionBackgroundDrawable) wallpaper;\n"
        "                boolean colgramAllowSkeletonMotion = rotate\n"
        "                        && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused\n"
        "                        && org.colgram.core.ColgramOptimizer.snapshotMotionState(getContext());\n"
        "                if (motion.isIndeterminateAnimation() != colgramAllowSkeletonMotion) {\n"
        "                    if (!colgramAllowSkeletonMotion && motion.isIndeterminateAnimation()) {\n"
        "                        motion.generateNextGradient();\n"
        "                    }\n"
        "                    motion.setIndeterminateAnimation(colgramAllowSkeletonMotion);\n"
        "                    motion.setIndeterminateSpeedScale(colgramAllowSkeletonMotion ? 1.0f : 1f);\n"
        "                    motion.updateAnimation();\n"
        "                } else if (colgramAllowSkeletonMotion) {\n"
        "                    long colgramNowMs = android.os.SystemClock.uptimeMillis();\n"
        "                    if (colgramNowMs - colgramLastSkeletonAnimMs >= 33L) {\n"
        "                        colgramLastSkeletonAnimMs = colgramNowMs;\n"
        "                        motion.updateAnimation();\n"
        "                    }\n"
        "                }\n"
        "            }",
        "ChatActivity gate skeleton MotionBackgroundDrawable spin at <=30fps (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_SKELETON_MOTION = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "    private ColgramAiOrbView colgramAiOrb;",
        ],
        "    private ColgramAiOrbView colgramAiOrb;\n"
        "    private long colgramLastSkeletonAnimMs;",
        "ChatActivity add colgramLastSkeletonAnimMs field (CG64)",
        marker="private long colgramLastSkeletonAnimMs;",
        eol_patch_fn=eol_patch_fn,
    )

    # [#1977 #15] Instantiate local ColgramAiOrbView ONLY when useLocalOrb == true
    changed |= _patch_once(
        path,
        [
            "        if (org.colgram.core.ColgramBuildFlags.KOLITI_ENABLED) {\n"
            "            colgramAiOrb = new ColgramAiOrbView(context);\n"
            "            boolean useLocalOrb = ColgramGlobalOrbController.getInstance() == null;\n"
            "            colgramAiOrb.setVisibility(useLocalOrb && org.colgram.core.ColgramAiConfig.isOrbEnabled(context) && !inPreviewMode && !isInsideContainer ? View.VISIBLE : View.GONE);\n"
            "            colgramAiOrb.setOnOrbClickListener(() -> ColgramAiSheet.show(ChatActivity.this, ChatActivity.this, colgramAiOrb));\n"
            "            contentView.addView(colgramAiOrb, LayoutHelper.createFrame(54, 54, Gravity.LEFT | Gravity.BOTTOM, 10, 0, 0, 0));\n"
            "        }",
        ],
        "        // COLGRAM_CG64_CRYOCORE_LAZY_LOCAL_ORB = 1\n"
        "        if (org.colgram.core.ColgramBuildFlags.KOLITI_ENABLED) {\n"
        "            boolean useLocalOrb = ColgramGlobalOrbController.getInstance() == null;\n"
        "            if (useLocalOrb) {\n"
        "                colgramAiOrb = new ColgramAiOrbView(context);\n"
        "                colgramAiOrb.setVisibility(org.colgram.core.ColgramAiConfig.isOrbEnabled(context) && !inPreviewMode && !isInsideContainer ? View.VISIBLE : View.GONE);\n"
        "                colgramAiOrb.setOnOrbClickListener(() -> ColgramAiSheet.show(ChatActivity.this, ChatActivity.this, colgramAiOrb));\n"
        "                contentView.addView(colgramAiOrb, LayoutHelper.createFrame(54, 54, Gravity.LEFT | Gravity.BOTTOM, 10, 0, 0, 0));\n"
        "            } else {\n"
        "                colgramAiOrb = null;\n"
        "            }\n"
        "        }",
        "ChatActivity instantiate local ColgramAiOrbView only when useLocalOrb (CG64)",
        marker="COLGRAM_CG64_CRYOCORE_LAZY_LOCAL_ORB = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_dialogs_proxy_button(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui",
        "DialogsActivity.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_once(
        path,
        [
            "        final SharedPreferences preferences = ApplicationLoader.applicationContext.getSharedPreferences(\"mainconfig\", Activity.MODE_PRIVATE);\n"
            "        boolean proxyEnabled = preferences.getBoolean(\"proxy_enabled\", false)\n"
            "                || org.colgram.core.ColgramProxyManager.hasActiveRouteForUi();\n"
            "        final boolean connected = currentConnectionState == ConnectionsManager.ConnectionStateConnected || currentConnectionState == ConnectionsManager.ConnectionStateUpdating;\n"
            "        proxyMenuSubItem.setSubtext(getString(proxyEnabled ? (connected ? R.string.MenuProxyConnected : R.string.MenuProxyConnecting) : R.string.MenuProxyDisabled));",
        ],
        "        // COLGRAM_CG64_CRYOCORE_PROXY_SHIELD_TRUTH = 1\n"
        "        currentConnectionState = getConnectionsManager().getConnectionState();\n"
        "        final SharedPreferences preferences = ApplicationLoader.applicationContext.getSharedPreferences(\"mainconfig\", Activity.MODE_PRIVATE);\n"
        "        boolean proxyEnabled = preferences.getBoolean(\"proxy_enabled\", false)\n"
        "                || org.colgram.core.ColgramProxyManager.hasActiveRouteForUi();\n"
        "        final boolean connected = currentConnectionState == ConnectionsManager.ConnectionStateConnected\n"
        "                && (!org.colgram.core.ColgramDpiBypass.isNetPulseV2Active()\n"
        "                        || org.colgram.core.ColgramProxyManager.hasExternalSystemVpn(ApplicationLoader.applicationContext)\n"
        "                        || org.colgram.core.ColgramProxyManager.isExternalRemoteProxyActive()\n"
        "                        || org.colgram.core.net.MasqueH2Engine.isConnected());\n"
        "        proxyMenuSubItem.setSubtext(getString(proxyEnabled ? (connected ? R.string.MenuProxyConnected : R.string.MenuProxyConnecting) : R.string.MenuProxyDisabled));",
        "DialogsActivity.updateProxyButton refresh state and truthful shield (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_PROXY_SHIELD_TRUTH = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_subtitle_overlay_ellipsize(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar",
        "ActionBarAnimatedSubtitleOverlayContainer.java",
    )
    if not os.path.isfile(path):
        return False
    return _patch_once(
        path,
        [
            "        overlayTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);\n"
            "        overlayTextView.setAlpha(0);\n"
            "        overlayTextView.setText(text);",
        ],
        "        overlayTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);\n"
        "        // COLGRAM_CG64_CRYOCORE_SUBTITLE_ELLIPSIZE = 1\n"
        "        overlayTextView.setSingleLine(true);\n"
        "        overlayTextView.setMaxLines(1);\n"
        "        overlayTextView.setEllipsize(android.text.TextUtils.TruncateAt.END);\n"
        "        overlayTextView.setAlpha(0);\n"
        "        overlayTextView.setText(text);",
        "ActionBarAnimatedSubtitleOverlayContainer single-line END ellipsize (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_SUBTITLE_ELLIPSIZE = 1",
        eol_patch_fn=eol_patch_fn,
    )


def _patch_actionbar_header(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar",
        "ActionBar.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    changed |= _patch_once(
        path,
        [
            "        // textLeft += additionalTextLeft;",
        ],
        "        // COLGRAM_CG64_CRYOCORE_AB_TEXTLEFT = 1\n"
        "        textLeft += additionalTextLeft;",
        "ActionBar.onMeasure include additionalTextLeft to match onLayout (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_AB_TEXTLEFT = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "                if (titleTextView[i] != null && titleTextView[i].getVisibility() != GONE) {\n"
            "                    titleTextView[i].measure(MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(24) + titleTextView[i].getPaddingTop() + titleTextView[i].getPaddingBottom(), MeasureSpec.AT_MOST));",
        ],
        "                // COLGRAM_CG64_CRYOCORE_AB_PROXY_SIZE = 1\n"
        "                if (titleOverlayShown\n"
        "                        && overlayTitleToSet[1] instanceof Integer\n"
        "                        && (Integer) overlayTitleToSet[1] == R.string.ConnectingToProxyWithDots\n"
        "                        && availableWidth < dp(160)\n"
        "                        && titleTextView[i] != null\n"
        "                        && titleTextView[i].getVisibility() != GONE) {\n"
        "                    titleTextView[i].setTextSize(15);\n"
        "                }\n"
        "                if (titleTextView[i] != null && titleTextView[i].getVisibility() != GONE) {\n"
        "                    titleTextView[i].measure(MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(dp(24) + titleTextView[i].getPaddingTop() + titleTextView[i].getPaddingBottom(), MeasureSpec.AT_MOST));",
        "ActionBar shrink ConnectingToProxyWithDots title on narrow screens (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_AB_PROXY_SIZE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "    boolean overlayTitleAnimationInProgress;\n"
            "\n"
            "    public void setTitleOverlayText(String title, int titleId, Runnable action) {",
        ],
        "    // COLGRAM_CG64_CRYOCORE_AB_SUPPRESS_HELPER = 1\n"
        "    public static boolean colgramShouldSuppressProxySetupSubtitle() {\n"
        "        if (org.colgram.core.ColgramProxyManager.isExternalRemoteProxyActive()) {\n"
        "            return false;\n"
        "        }\n"
        "        if (org.colgram.core.ColgramProxyManager.isV2LocalLoopbackRouteActive()) {\n"
        "            return true;\n"
        "        }\n"
        "        if (SharedConfig.currentProxy != null && SharedConfig.currentProxy.settings != null) {\n"
        "            final String addr = SharedConfig.currentProxy.settings.getAddress().trim();\n"
        "            return addr.startsWith(\"127.\")\n"
        "                    || \"::1\".equals(addr)\n"
        "                    || \"0:0:0:0:0:0:0:1\".equalsIgnoreCase(addr)\n"
        "                    || \"localhost\".equalsIgnoreCase(addr);\n"
        "        }\n"
        "        return false;\n"
        "    }\n"
        "\n"
        "    boolean overlayTitleAnimationInProgress;\n"
        "\n"
        "    public void setTitleOverlayText(String title, int titleId, Runnable action) {",
        "ActionBar add colgramShouldSuppressProxySetupSubtitle helper (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_AB_SUPPRESS_HELPER = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        if (additionalSubTitleOverlayContainer != null) {\n"
            "            final CharSequence textToSet;\n"
            "            if (titleId == R.string.ConnectingToProxyWithDots) {\n"
            "                textToSet = AndroidUtilities.replaceArrows(getString(R.string.TitleSetupProxy), true, dp(8f / 3f), dp(2));\n"
            "            } else {\n"
            "                textToSet = null;\n"
            "            }\n"
            "            additionalSubTitleOverlayContainer.setText(textToSet, true);\n"
            "        }",
        ],
        "        if (additionalSubTitleOverlayContainer != null) {\n"
        "            // COLGRAM_CG64_CRYOCORE_AB_SUPPRESS_SETUP = 1\n"
        "            final CharSequence textToSet;\n"
        "            if (titleId == R.string.ConnectingToProxyWithDots && !colgramShouldSuppressProxySetupSubtitle()) {\n"
        "                textToSet = AndroidUtilities.replaceArrows(getString(R.string.TitleSetupProxy), true, dp(8f / 3f), dp(2));\n"
        "            } else {\n"
        "                textToSet = null;\n"
        "            }\n"
        "            additionalSubTitleOverlayContainer.setText(textToSet, true);\n"
        "        }",
        "ActionBar suppress TitleSetupProxy on internal loopback bypass (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_AB_SUPPRESS_SETUP = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_dialog_stories_cell_overlay(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Stories",
        "DialogStoriesCell.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False

    changed |= _patch_once(
        path,
        [
            "    private int clipTop;\n"
            "    // COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_FIELDS = 1\n"
            "    private int colgramLastSubtitleMaxW = -1;\n"
            "    private int colgramLastTitleMaxW = -1;",
            "    private int clipTop;",
        ],
        "    private int clipTop;\n"
        "    // COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_FIELDS = 1\n"
        "    // COLGRAM_CG68_DSC_NO_DRAW_MUTATE = 1\n"
        "    private int colgramLastSubtitleMaxW = -1;\n"
        "    private int colgramLastTitleMaxW = -1;\n"
        "    private int colgramPendingTitleMaxW = -1;\n"
        "    private int colgramPendingSubtitleMaxW = -1;\n"
        "    private boolean colgramPendingHasOverlay = false;\n"
        "    private int colgramPendingOverlayTextId = 0;\n"
        "    private boolean colgramOverlayLayoutPosted = false;\n"
        "    private final Runnable colgramOverlayLayoutRunnable = this::colgramApplyDeferredOverlayLayout;\n"
        "\n"
        "    private void colgramApplyDeferredOverlayLayout() {\n"
        "        colgramOverlayLayoutPosted = false;\n"
        "        if (getWidth() <= 0 || titleView == null) {\n"
        "            return;\n"
        "        }\n"
        "        if (colgramPendingHasOverlay && colgramPendingTitleMaxW > 0) {\n"
        "            colgramLastTitleMaxW = colgramPendingTitleMaxW;\n"
        "            final int sz = (colgramPendingOverlayTextId == R.string.ConnectingToProxyWithDots && colgramPendingTitleMaxW < dp(160))\n"
        "                    ? 15\n"
        "                    : (!AndroidUtilities.isTablet() && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 18 : 20);\n"
        "            titleView.setTextSize(dp(sz));\n"
        "            titleView.setMaxWidth(colgramPendingTitleMaxW);\n"
        "            titleView.requestLayout();\n"
        "        } else if (!colgramPendingHasOverlay && colgramLastTitleMaxW != -1) {\n"
        "            colgramLastTitleMaxW = -1;\n"
        "            titleView.setTextSize(dp(!AndroidUtilities.isTablet() && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 18 : 20));\n"
        "            titleView.setMaxWidth(0);\n"
        "            titleView.requestLayout();\n"
        "        }\n"
        "        if (subtitleOverlayContainer != null && colgramPendingSubtitleMaxW > 0\n"
        "                && subtitleOverlayContainer.getTotalVisibility() > 0f\n"
        "                && (subtitleOverlayContainer.getMeasuredWidth() > colgramPendingSubtitleMaxW\n"
        "                        || colgramLastSubtitleMaxW < 0\n"
        "                        || Math.abs(colgramPendingSubtitleMaxW - colgramLastSubtitleMaxW) >= dp(2))) {\n"
        "            colgramLastSubtitleMaxW = colgramPendingSubtitleMaxW;\n"
        "            subtitleOverlayContainer.measure(\n"
        "                    MeasureSpec.makeMeasureSpec(colgramPendingSubtitleMaxW, MeasureSpec.AT_MOST),\n"
        "                    MeasureSpec.makeMeasureSpec(dp(24), MeasureSpec.AT_MOST));\n"
        "            subtitleOverlayContainer.layout(0, 0,\n"
        "                    subtitleOverlayContainer.getMeasuredWidth(),\n"
        "                    subtitleOverlayContainer.getMeasuredHeight());\n"
        "        }\n"
        "    }",
        "DialogStoriesCell overlay width cache fields (CG64.5/CG68)",
        marker="COLGRAM_CG68_DSC_NO_DRAW_MUTATE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "            titleView.setTranslationX(lastViewRight);\n"
            "            // COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_BOUNDS = 1\n"
            "            final float colgramClipRight = Math.max(0f, clipRightPadding);\n"
            "            final float colgramAvailW = Math.max(0f, getWidth() - colgramClipRight - lastViewRight - dp(8));\n"
            "            final int colgramTitleMaxW = (int) colgramAvailW;\n"
            "            if (hasOverlayText && colgramTitleMaxW > 0\n"
            "                    && (titleView.getMeasuredWidth() > colgramTitleMaxW\n"
            "                            || colgramLastTitleMaxW < 0\n"
            "                            || Math.abs(colgramTitleMaxW - colgramLastTitleMaxW) >= dp(2))) {\n"
            "                colgramLastTitleMaxW = colgramTitleMaxW;\n"
            "                final int colgramTitleTextSizeDp = (overlayTextId == R.string.ConnectingToProxyWithDots && colgramTitleMaxW < dp(160))\n"
            "                        ? 15\n"
            "                        : (!AndroidUtilities.isTablet() && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 18 : 20);\n"
            "                titleView.setTextSize(dp(colgramTitleTextSizeDp));\n"
            "                titleView.setMaxWidth(colgramTitleMaxW);\n"
            "                final int colgramTitleH = titleView.getMeasuredHeight() > 0 ? titleView.getMeasuredHeight() : dp(40);\n"
            "                titleView.measure(\n"
            "                        MeasureSpec.makeMeasureSpec(colgramTitleMaxW, MeasureSpec.EXACTLY),\n"
            "                        MeasureSpec.makeMeasureSpec(colgramTitleH, MeasureSpec.EXACTLY));\n"
            "                titleView.layout(0, 0, titleView.getMeasuredWidth(), titleView.getMeasuredHeight());\n"
            "            } else if (!hasOverlayText && colgramLastTitleMaxW != -1) {\n"
            "                colgramLastTitleMaxW = -1;\n"
            "                titleView.setTextSize(dp(!AndroidUtilities.isTablet() && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 18 : 20));\n"
            "                titleView.setMaxWidth(0);\n"
            "                final int colgramTitleH = titleView.getMeasuredHeight() > 0 ? titleView.getMeasuredHeight() : dp(40);\n"
            "                titleView.measure(\n"
            "                        MeasureSpec.makeMeasureSpec(getWidth(), MeasureSpec.EXACTLY),\n"
            "                        MeasureSpec.makeMeasureSpec(colgramTitleH, MeasureSpec.EXACTLY));\n"
            "                titleView.layout(0, 0, titleView.getMeasuredWidth(), titleView.getMeasuredHeight());\n"
            "            }\n"
            "            titleView.getDrawable().setRightPadding(Math.max(0f, lastViewRight + colgramClipRight + dp(4)));\n"
            "\n"
            "            telegramLogoView.setTranslationX(titleView.getTranslationX() + dp(1));\n"
            "            telegramLogoView.setTranslationY(bottomY + dp(14 + FAKE_TOP_PADDING + 4.333f) + translationOffset /*titleView.getTranslationY() + dpf2(37.33f)*/);\n"
            "\n"
            "            emojiStatusView.setTranslationX(titleView.getTranslationX() - dpf2(3.33f) + telegramLogoView.getMeasuredWidth());\n"
            "            emojiStatusView.setTranslationY(bottomY + dp(14 - 11 + FAKE_TOP_PADDING + 4.333f) + translationOffset);\n"
            "\n"
            "            subtitleOverlayContainer.setTranslationX(titleView.getTranslationX());\n"
            "            subtitleOverlayContainer.setTranslationY(bottomY + dp(15 + FAKE_TOP_PADDING + 4.333f + 8));\n"
            "            final int colgramSubtitleMaxW = (int) colgramAvailW;\n"
            "            if (subtitleOverlayContainer.getTotalVisibility() > 0f && colgramSubtitleMaxW > 0\n"
            "                    && (subtitleOverlayContainer.getMeasuredWidth() > colgramSubtitleMaxW\n"
            "                            || colgramLastSubtitleMaxW < 0\n"
            "                            || Math.abs(colgramSubtitleMaxW - colgramLastSubtitleMaxW) >= dp(2))) {\n"
            "                colgramLastSubtitleMaxW = colgramSubtitleMaxW;\n"
            "                subtitleOverlayContainer.measure(\n"
            "                        MeasureSpec.makeMeasureSpec(colgramSubtitleMaxW, MeasureSpec.AT_MOST),\n"
            "                        MeasureSpec.makeMeasureSpec(dp(24), MeasureSpec.AT_MOST));\n"
            "                subtitleOverlayContainer.layout(0, 0,\n"
            "                        subtitleOverlayContainer.getMeasuredWidth(),\n"
            "                        subtitleOverlayContainer.getMeasuredHeight());\n"
            "            }",
            "            titleView.setTranslationX(lastViewRight);\n"
            "            titleView.getDrawable().setRightPadding(lastViewRight - dp(12) + actionBar.menu.getVisibleItemsMeasuredWidthWithAlpha() * progress);\n"
            "\n"
            "            telegramLogoView.setTranslationX(titleView.getTranslationX() + dp(1));\n"
            "            telegramLogoView.setTranslationY(bottomY + dp(14 + FAKE_TOP_PADDING + 4.333f) + translationOffset /*titleView.getTranslationY() + dpf2(37.33f)*/);\n"
            "\n"
            "            emojiStatusView.setTranslationX(titleView.getTranslationX() - dpf2(3.33f) + telegramLogoView.getMeasuredWidth());\n"
            "            emojiStatusView.setTranslationY(bottomY + dp(14 - 11 + FAKE_TOP_PADDING + 4.333f) + translationOffset);\n"
            "\n"
            "            subtitleOverlayContainer.setTranslationX(titleView.getTranslationX());\n"
            "            subtitleOverlayContainer.setTranslationY(bottomY + dp(15 + FAKE_TOP_PADDING + 4.333f + 8));",
            "            titleView.setTranslationX(lastViewRight);\n"
            "            titleView.getDrawable().setRightPadding(lastViewRight - dp(12) + actionBar.menu.getVisibleItemsMeasuredWidthWithAlpha() * progress);\n"
            "\n"
            "            telegramLogoView.setTranslationX(titleView.getTranslationX() + dp(1));\n"
            "            telegramLogoView.setTranslationY(bottomY - barOffset + dp(14 + FAKE_TOP_PADDING + 4.333f) + translationOffset /*titleView.getTranslationY() + dpf2(37.33f)*/);\n"
            "\n"
            "            emojiStatusView.setTranslationX(titleView.getTranslationX() - dpf2(3.33f) + telegramLogoView.getMeasuredWidth());\n"
            "            emojiStatusView.setTranslationY(bottomY - barOffset + dp(14 - 11 + FAKE_TOP_PADDING + 4.333f) + translationOffset);\n"
            "\n"
            "            subtitleOverlayContainer.setTranslationX(titleView.getTranslationX());\n"
            "            subtitleOverlayContainer.setTranslationY(bottomY - barOffset + dp(15 + FAKE_TOP_PADDING + 4.333f + 8));",
        ],
        "            titleView.setTranslationX(lastViewRight);\n"
        "            // COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_BOUNDS = 1\n"
        "            // COLGRAM_CG68_DSC_BOUNDS_POSTED = 1\n"
        "            final float colgramClipRight = Math.max(0f, clipRightPadding);\n"
        "            final int colgramAvailW = Math.max(0, (int) (getWidth() - colgramClipRight - lastViewRight - dp(8)));\n"
        "            titleView.getDrawable().setRightPadding(Math.max(0f, lastViewRight + colgramClipRight + dp(4)));\n"
        "\n"
        "            telegramLogoView.setTranslationX(titleView.getTranslationX() + dp(1));\n"
        "            telegramLogoView.setTranslationY(bottomY - barOffset + dp(14 + FAKE_TOP_PADDING + 4.333f) + translationOffset /*titleView.getTranslationY() + dpf2(37.33f)*/);\n"
        "\n"
        "            emojiStatusView.setTranslationX(titleView.getTranslationX() - dpf2(3.33f) + telegramLogoView.getMeasuredWidth());\n"
        "            emojiStatusView.setTranslationY(bottomY - barOffset + dp(14 - 11 + FAKE_TOP_PADDING + 4.333f) + translationOffset);\n"
        "\n"
        "            subtitleOverlayContainer.setTranslationX(titleView.getTranslationX());\n"
        "            subtitleOverlayContainer.setTranslationY(bottomY - barOffset + dp(15 + FAKE_TOP_PADDING + 4.333f + 8));\n"
        "            boolean colgramNeedPost = false;\n"
        "            if (hasOverlayText && colgramAvailW > 0\n"
        "                    && (colgramLastTitleMaxW < 0 || Math.abs(colgramAvailW - colgramLastTitleMaxW) >= dp(2))) {\n"
        "                colgramNeedPost = true;\n"
        "            } else if (!hasOverlayText && colgramLastTitleMaxW != -1) {\n"
        "                colgramNeedPost = true;\n"
        "            } else if (subtitleOverlayContainer.getTotalVisibility() > 0f && colgramAvailW > 0\n"
        "                    && (subtitleOverlayContainer.getMeasuredWidth() > colgramAvailW\n"
        "                            || colgramLastSubtitleMaxW < 0\n"
        "                            || Math.abs(colgramAvailW - colgramLastSubtitleMaxW) >= dp(2))) {\n"
        "                colgramNeedPost = true;\n"
        "            }\n"
        "            if (colgramNeedPost && !colgramOverlayLayoutPosted) {\n"
        "                colgramPendingHasOverlay = hasOverlayText;\n"
        "                colgramPendingOverlayTextId = overlayTextId;\n"
        "                colgramPendingTitleMaxW = colgramAvailW;\n"
        "                colgramPendingSubtitleMaxW = colgramAvailW;\n"
        "                colgramOverlayLayoutPosted = true;\n"
        "                post(colgramOverlayLayoutRunnable);\n"
        "            }",
        "DialogStoriesCell defer overlay measure/layout out of dispatchDraw (CG68)",
        marker="COLGRAM_CG68_DSC_BOUNDS_POSTED = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
            "        titleView.setTextSize(dp(!AndroidUtilities.isTablet() && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 18 : 20));\n"
            "        currentCellWidth = dp(ITEM_WIDTH);",
        ],
        "    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {\n"
        "        // COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_REMEASURE = 1\n"
        "        colgramLastSubtitleMaxW = -1;\n"
        "        colgramLastTitleMaxW = -1;\n"
        "        titleView.setTextSize(dp(!AndroidUtilities.isTablet() && getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE ? 18 : 20));\n"
        "        currentCellWidth = dp(ITEM_WIDTH);",
        "DialogStoriesCell invalidate cached overlay widths on measure (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_REMEASURE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    changed |= _patch_once(
        path,
        [
            "        final CharSequence subtitleToSet;\n"
            "        if (textId == R.string.ConnectingToProxyWithDots) {\n"
            "            subtitleToSet = AndroidUtilities.replaceArrows(getString(R.string.TitleSetupProxy), true, dp(8f / 3f), dp(2));\n"
            "        } else {\n"
            "            subtitleToSet = null;\n"
            "        }\n"
            "        subtitleOverlayContainer.setText(subtitleToSet, true);",
        ],
        "        // COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_TITLE = 1\n"
        "        final CharSequence subtitleToSet;\n"
        "        if (textId == R.string.ConnectingToProxyWithDots\n"
        "                && !org.telegram.ui.ActionBar.ActionBar.colgramShouldSuppressProxySetupSubtitle()) {\n"
        "            subtitleToSet = AndroidUtilities.replaceArrows(getString(R.string.TitleSetupProxy), true, dp(8f / 3f), dp(2));\n"
        "        } else {\n"
        "            subtitleToSet = null;\n"
        "        }\n"
        "        colgramLastSubtitleMaxW = -1;\n"
        "        colgramLastTitleMaxW = -1;\n"
        "        subtitleOverlayContainer.setText(subtitleToSet, true);",
        "DialogStoriesCell suppress TitleSetupProxy on loopback and reset width cache (CG64.5)",
        marker="COLGRAM_CG64_CRYOCORE_DSC_OVERLAY_TITLE = 1",
        eol_patch_fn=eol_patch_fn,
    )

    return changed


def _patch_short_poll_clamp(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "MessagesController.java",
    )
    if not os.path.isfile(path):
        return False
    changed = False
    changed |= _patch_once(
        path,
        [
            "                        if (colgramDeadSec - colgramNowSec > 12 && !ApplicationLoader.mainInterfacePaused) {\n"
            "                            shortPollChannels.put(chat.id, colgramNowSec + 12);",
        ],
        "                        // COLGRAM_CG64_CRYOCORE_SHORT_POLL_30S = 1\n"
        "                        if (colgramDeadSec - colgramNowSec > 30 && !ApplicationLoader.mainInterfacePaused) {\n"
        "                            shortPollChannels.put(chat.id, colgramNowSec + 30);",
        "MessagesController raise startShortPoll foreground clamp 12s -> 30s (CG64 thermal)",
        marker="COLGRAM_CG64_CRYOCORE_SHORT_POLL_30S = 1",
        eol_patch_fn=eol_patch_fn,
    )
    changed |= _patch_once(
        path,
        [
            "                            if (needShortPollChannels.indexOfKey(channelId) >= 0 && !ApplicationLoader.mainInterfacePaused && colgramTimeout > 12) {\n"
            "                                colgramTimeout = 12;\n"
            "                            }",
        ],
        "                            // COLGRAM_CG64_CRYOCORE_SHORT_POLL_CAP_30S = 1\n"
        "                            if (needShortPollChannels.indexOfKey(channelId) >= 0 && !ApplicationLoader.mainInterfacePaused && colgramTimeout > 30) {\n"
        "                                colgramTimeout = 30;\n"
        "                            }",
        "MessagesController raise getChannelDifference foreground clamp 12s -> 30s (CG64 thermal)",
        marker="COLGRAM_CG64_CRYOCORE_SHORT_POLL_CAP_30S = 1",
        eol_patch_fn=eol_patch_fn,
    )
    return changed


def apply_cg64_cryocore_patches(repo_path: str, eol_patch_fn=None) -> bool:
    """Apply all CG64 CryoDisplay, Koliti orb init, and CG64.5 ActionBar/shield patches idempotently."""
    changed = False
    changed |= _patch_choreographer(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_edit_text_blink(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_adaptive_hz_hooks(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_blur3_and_liquid_glass(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_rlottie_and_emoji(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_short_poll_clamp(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_dialog_cell_savelayer(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_chat_activity(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_dialogs_proxy_button(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_subtitle_overlay_ellipsize(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_actionbar_header(repo_path, eol_patch_fn=eol_patch_fn)
    changed |= _patch_dialog_stories_cell_overlay(repo_path, eol_patch_fn=eol_patch_fn)
    return changed


if __name__ == "__main__":
    import sys

    target = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "Telegram-Src"
    )
    did_change = apply_cg64_cryocore_patches(target)
    print(f"[+] cg64_cryocore_patches applied (changed={did_change})")
