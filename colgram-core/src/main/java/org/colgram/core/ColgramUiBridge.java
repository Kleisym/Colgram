package org.colgram.core;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * Knows which screen is currently on top, without this module depending on Telegram.
 *
 * WHY THIS EXISTS
 * ---------------
 * {@code colgram-core} compiles before {@code TMessagesProj}, so it cannot reference
 * {@code org.telegram.ui.ActionBar.BaseFragment} or {@code LaunchActivity} at compile
 * time. Several Telegram APIs that plugin features need — notably
 * {@code SendMessagesHelper.editMessage()} — demand a live {@code BaseFragment} and
 * silently do nothing (or NPE deep inside Telegram) when handed one that is not
 * attached to a resumed activity.
 *
 * Rather than have every caller re-implement Activity-tracking, this class registers a
 * single {@link Application.ActivityLifecycleCallbacks} and exposes the top activity.
 * Callers reflect on it and pass the result wherever a fragment is required; Telegram's
 * fragments expose {@code getParentActivity()}, so an attached fragment resolves to the
 * same activity.
 *
 * Everything here is defensive: a missing registration is a normal state (the app may
 * not have started an activity yet) and never an exception.
 */
public final class ColgramUiBridge {

    private static final String TAG = "ColgramUiBridge";

    private static volatile WeakReference<Activity> currentActivity = new WeakReference<>(null);
    private static volatile boolean registered = false;
    private static volatile boolean isForeground = false;
    private static final java.util.concurrent.atomic.AtomicInteger startedActivityCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger createdActivityCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile Boolean foregroundOrLaunchingOverrideForTest = null;
    private static volatile NoticeDispatcher noticeDispatcher;

    public interface NoticeDispatcher {
        void showBanner(Context ctx, String title, String subtitle, int iconRes, int accentColor);
    }

    private ColgramUiBridge() {}

    public static void setNoticeDispatcher(NoticeDispatcher dispatcher) {
        noticeDispatcher = dispatcher;
    }

    public static void postNotice(Context ctx, String title, String subtitle, boolean isError) {
        postNotice(ctx, title, subtitle, 0, isError ? 0xFFE11D48 : 0xFF10B981);
    }

    public static void postNotice(Context ctx, String title, String subtitle, int iconRes, int accentColor) {
        final String safeTitle = title == null ? "" : title;
        final String safeSub = subtitle == null ? "" : subtitle;
        if (safeTitle.isEmpty() && safeSub.isEmpty()) {
            return;
        }
        final Context anchor = ctx != null ? ctx : currentActivity.get();
        final NoticeDispatcher dispatcher = noticeDispatcher;
        Runnable task = () -> {
            if (dispatcher != null) {
                try {
                    dispatcher.showBanner(anchor, safeTitle, safeSub, iconRes, accentColor);
                    return;
                } catch (Throwable ignored) {
                }
            }
            if (anchor != null) {
                try {
                    String msg = safeSub.isEmpty() ? safeTitle : (safeTitle.isEmpty() ? safeSub : (safeTitle + " — " + safeSub));
                    Toast.makeText(anchor.getApplicationContext() != null ? anchor.getApplicationContext() : anchor,
                            msg, accentColor == 0xFFE11D48 ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            Looper main = Looper.getMainLooper();
            if (main == null || Looper.myLooper() == main) {
                task.run();
            } else {
                new Handler(main).post(task);
            }
        } catch (Throwable ignored) {
            task.run();
        }
    }

    /**
     * Start tracking the top activity. Safe to call repeatedly.
     *
     * @param app the application instance (usually obtained via reflection from the
     *            calling Telegram class, since this module has no context of its own)
     */
    public static void install(Application app) {
        if (app != null) {
            try {
                ColgramPremiumConfig.init(app);
            } catch (Throwable ignored) {}
            try {
                ColgramSavedTagsStore.init(app);
            } catch (Throwable ignored) {}
        }
        if (app == null || registered) return;
        try {
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                    currentActivity = new WeakReference<>(activity);
                    createdActivityCount.incrementAndGet();
                }

                @Override
                public void onActivityStarted(Activity activity) {
                    currentActivity = new WeakReference<>(activity);
                    int prev = startedActivityCount.getAndIncrement();
                    isForeground = true;
                    if (prev <= 0) {
                        try { ColgramProxyManager.onAppForegrounded(); } catch (Throwable ignored) {}
                        try { ColgramForegroundService.onAppForegrounded(); } catch (Throwable ignored) {}
                    }
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    currentActivity = new WeakReference<>(activity);
                    boolean wasBg = !isForeground;
                    isForeground = true;
                    if (wasBg) {
                        try { ColgramProxyManager.onAppForegrounded(); } catch (Throwable ignored) {}
                        try { ColgramForegroundService.onAppForegrounded(); } catch (Throwable ignored) {}
                    }
                }

                @Override
                public void onActivityPaused(Activity activity) {
                    // Preserve foreground state across transient dialogs, VPN consent prompts, and
                    // child Activities. Actual app backgrounding triggers in onActivityStopped when
                    // startedActivityCount reaches 0.
                    if (startedActivityCount.get() <= 0 && !isForeground && isCurrent(activity)) {
                        try { ColgramStorageCapEnforcer.onAppBackgrounded(activity); } catch (Throwable ignored) {}
                    }
                }

                @Override
                public void onActivityStopped(Activity activity) {
                    int remaining = startedActivityCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
                    if (remaining == 0) {
                        isForeground = false;
                        if (isCurrent(activity)) {
                            currentActivity = new WeakReference<>(null);
                        }
                        try { ColgramProxyManager.onAppBackgrounded(); } catch (Throwable ignored) {}
                        try { ColgramForegroundService.onAppBackgrounded(); } catch (Throwable ignored) {}
                        scheduleKolitiGraceUnloadIfEnabled();
                        triggerBackgroundDurabilityDrain(activity);
                        try { ColgramPersistentBackup.scheduleAutoBackup(activity); } catch (Throwable ignored) {}
                        try { ColgramStorageCapEnforcer.onAppBackgrounded(activity); } catch (Throwable ignored) {}
                    } else if (isCurrent(activity)) {
                        currentActivity = new WeakReference<>(null);
                    }
                }

                @Override
                public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(Activity activity) {
                    createdActivityCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
                    if (isCurrent(activity)) {
                        currentActivity = new WeakReference<>(null);
                    }
                }
            });
            try {
                final Application appRef = app;
                app.registerComponentCallbacks(new ComponentCallbacks2() {
                    @Override
                    public void onTrimMemory(int level) {
                        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
                                || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                            unloadKolitiIfEnabled();
                            triggerBackgroundDurabilityDrain(appRef);
                        } else if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                            scheduleKolitiGraceUnloadIfEnabled();
                            triggerBackgroundDurabilityDrain(appRef);
                        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                            triggerBackgroundDurabilityDrain(appRef);
                        }
                    }

                    @Override
                    public void onConfigurationChanged(Configuration newConfig) {}

                    @Override
                    public void onLowMemory() {
                        unloadKolitiIfEnabled();
                        triggerBackgroundDurabilityDrain(appRef);
                    }
                });
            } catch (Throwable ignored) {}
            registered = true;
        } catch (Throwable t) {
            Log.w(TAG, "could not register activity lifecycle callbacks: " + t.getMessage());
        }
    }

    /** Reflectively schedules a grace unload for idle Koliti LLM weights on UI hide without coupling Main builds. */
    private static void scheduleKolitiGraceUnloadIfEnabled() {
        if (!ColgramBuildFlags.KOLITI_ENABLED) return;
        try {
            Class<?> aiCls = Class.forName("org.colgram.core.ColgramAiEngine");
            Object aiInst = aiCls.getMethod("getInstance").invoke(null);
            if (aiInst != null) {
                aiCls.getMethod("scheduleBackgroundGraceUnload", long.class).invoke(aiInst, 15_000L);
            }
        } catch (Throwable ignored) {}
        try {
            Class.forName("org.colgram.core.ColgramKolitiVoice")
                    .getMethod("unloadOnBackgroundOrTrim")
                    .invoke(null);
        } catch (Throwable ignored) {}
    }

    /** Reflectively releases idle Koliti LLM/voice weights on background/trim without coupling Main builds. */
    private static void unloadKolitiIfEnabled() {
        if (!ColgramBuildFlags.KOLITI_ENABLED) return;
        try {
            Class<?> aiCls = Class.forName("org.colgram.core.ColgramAiEngine");
            Object aiInst = aiCls.getMethod("getInstance").invoke(null);
            if (aiInst != null) {
                aiCls.getMethod("unloadIfIdleInBackground").invoke(aiInst);
            }
        } catch (Throwable ignored) {}
        try {
            Class.forName("org.colgram.core.ColgramKolitiVoice")
                    .getMethod("unloadOnBackgroundOrTrim")
                    .invoke(null);
        } catch (Throwable ignored) {}
    }

    /** Offloads CryoVault coalescer + CryoPrefs durability flush strictly off the UI thread. */
    public static void triggerBackgroundDurabilityDrain(Context ctx) {
        try {
            ColgramCryoWriteCoalescer.drainAllBackgroundAsync(ctx);
        } catch (Throwable ignored) {}
    }

    private static boolean isCurrent(Activity activity) {
        Activity cur = currentActivity.get();
        return cur != null && cur == activity;
    }

    /** The activity currently on top, or null when the app is backgrounded. */
    public static Activity currentActivity() {
        return currentActivity.get();
    }

    /**
     * Whether any Colgram activity is currently resumed.
     * Used to decide whether an operation needs a UI anchor at all.
     */
    public static boolean isAppInForeground() {
        return isForeground && currentActivity.get() != null;
    }

    static void setForegroundOrLaunchingOverrideForTest(Boolean override) {
        foregroundOrLaunchingOverrideForTest = override;
    }

    static boolean isProcessImportanceForeground() {
        try {
            android.app.ActivityManager.RunningAppProcessInfo info =
                    new android.app.ActivityManager.RunningAppProcessInfo();
            android.app.ActivityManager.getMyMemoryState(info);
            return info.importance > 0
                    && info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * True when the app is visibly foregrounded OR actively launching into foreground
     * (Activity created/starting or process importance == IMPORTANCE_FOREGROUND).
     * Remains false for background broadcasts (e.g. MY_PACKAGE_REPLACED) and background push.
     */
    public static boolean isForegroundOrLaunching() {
        Boolean ov = foregroundOrLaunchingOverrideForTest;
        if (ov != null) {
            return ov;
        }
        if (isForeground || startedActivityCount.get() > 0) {
            return true;
        }
        if (createdActivityCount.get() > 0 && currentActivity.get() != null) {
            return true;
        }
        return isProcessImportanceForeground();
    }

    /**
     * Whether the app is still eligible for background work.
     *
     * Colgram keeps its bot-update poller and plugin timers alive when backgrounded, so
     * this is intentionally NOT "is there UI". With no foreground activity there is
     * simply no fragment to hand to UI-bound Telegram APIs.
     */
    public static boolean canRunBackgroundWork() {
        return true;
    }
}
