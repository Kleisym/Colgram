package org.colgram.core;

/** Serial UI route work shared by every screen; an older screen cannot outlive its replacement. */
public final class ColgramRouteControl {
    public static final ColgramOperationGate WARP_GATE = new ColgramOperationGate();
    public static final java.util.concurrent.ExecutorService OPERATIONS =
            java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "colgram-route-control");
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((t, e) -> {
                    try {
                        android.util.Log.w("ColgramRouteControl",
                                "uncaught in " + (t != null ? t.getName() : "colgram-route-control"), e);
                    } catch (Throwable ignored) {}
                });
                return thread;
            });

    private ColgramRouteControl() { }
}
