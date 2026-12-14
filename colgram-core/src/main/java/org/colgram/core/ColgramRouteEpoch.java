package org.colgram.core;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared process-local ownership for asynchronous network-mode selections.
 * Lock-free via {@link AtomicLong} so blocking route actions never stall UI-thread
 * {@link #next()} / {@link #snapshot()} calls with lock-inversion ANRs.
 */
public final class ColgramRouteEpoch {
    private static final AtomicLong GENERATION = new AtomicLong(0L);
    private ColgramRouteEpoch() { }
    public static long next() { return GENERATION.incrementAndGet(); }
    public static long snapshot() { return GENERATION.get(); }
    public static boolean isCurrent(long token) { return GENERATION.get() == token; }
    /** Runs {@code action} without holding a global lock if {@code token} is still current. */
    public static boolean runIfCurrent(long token, Runnable action) {
        if (GENERATION.get() != token) return false;
        if (action != null) {
            action.run();
        }
        return true;
    }
}
