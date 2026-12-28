package org.colgram.core;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-JVM regression tests for CG76:
 * 1) unloadModelAsync() defers cleanly while busy=true (sets pendingReloadAfterGen) and does not block.
 * 2) unloadModelForceAsync() clears pendingReloadAfterGen, sets cancelled=true, and schedules unload.
 */
public final class ColgramCg76PureNexusTest {

    private static int checks = 0;

    private ColgramCg76PureNexusTest() {}

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg76PureNexusTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    public static void main(String[] args) throws Exception {
        Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        ColgramAiEngine engine = (ColgramAiEngine) unsafe.getClass()
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, ColgramAiEngine.class);

        AtomicBoolean busy = new AtomicBoolean(true);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean pendingReload = new AtomicBoolean(false);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            setField(engine, "busy", busy);
            setField(engine, "cancelled", cancelled);
            setField(engine, "pendingReloadAfterGen", pendingReload);
            setField(engine, "pendingUnloadAfterBgGen", new AtomicBoolean(false));
            setField(engine, "requestSeq", new java.util.concurrent.atomic.AtomicLong(0L));
            setField(engine, "cancelledReqId", new java.util.concurrent.atomic.AtomicLong(0L));
            setField(engine, "worker", worker);
            setField(engine, "modelLoaded", true);
            setField(engine, "loadedModelKey", "koliti-core-v3");
            setField(engine, "loadedCtxBudget", 4096);
            setField(engine, "loadedWithVision", true);

            // 1. When busy=true, unloadModelAsync() must defer instead of cancelling or clearing modelLoaded.
            engine.unloadModelAsync();
            check(pendingReload.get(), "pendingReloadAfterGen must be true when unloadModelAsync called while busy");
            check(!cancelled.get(), "unloadModelAsync while busy must not cancel active generation");
            check(engine.isModelLoaded(), "modelLoaded must stay true while generation is still active");

            // 2. Simulate completion -> pendingReloadAfterGen triggers deferred unloadModelAsync().
            busy.set(false);
            if (pendingReload.compareAndSet(true, false)) {
                engine.unloadModelAsync();
            }
            CountDownLatch drained = new CountDownLatch(1);
            worker.execute(drained::countDown);
            check(drained.await(2, TimeUnit.SECONDS), "deferred unload worker must complete promptly");
            check(!engine.isModelLoaded(), "deferred unload must reset modelLoaded=false");
            check("".equals(getField(engine, "loadedModelKey")), "deferred unload must clear loadedModelKey");

            // 3. Re-arm busy=true + pendingReload=true, then call unloadModelForceAsync().
            setField(engine, "modelLoaded", true);
            busy.set(true);
            pendingReload.set(true);
            engine.unloadModelForceAsync();
            check(!pendingReload.get(), "unloadModelForceAsync must clear pendingReloadAfterGen");
            check(cancelled.get(), "unloadModelForceAsync must cancel active generation");
            CountDownLatch drained2 = new CountDownLatch(1);
            worker.execute(drained2::countDown);
            check(drained2.await(2, TimeUnit.SECONDS), "force unload worker must complete promptly");
            check(!engine.isModelLoaded(), "force unload must clear modelLoaded=false");
        } finally {
            worker.shutdownNow();
        }
        System.out.println("ColgramCg76PureNexusTest PASSED (" + checks + " checks)");
    }
}
