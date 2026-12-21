package org.colgram.core;

import java.io.File;

/**
 * NativeCrashSignal — the Java half of the native crash handler.
 *
 * Disabled (CG57): the prebuilt {@code libcolgramcrash.so} calls {@code sigaction(sig, &sa, NULL)}
 * with {@code SA_SIGINFO | SA_RESETHAND}, no {@code SA_ONSTACK}, and {@code oldact == NULL}
 * (discarding Android {@code debuggerd} / ART {@code libsigchain} handlers so native crashes die
 * silently without tombstones), lacks {@code armeabi-v7a}, and is 4KB-aligned ({@code 0x1000}),
 * which fails {@code dlopen} on 16KB page-size Android 15 devices.
 *
 * {@link #install(File)} is intentionally a safe no-op until rebuilt from checked-in C++ source
 * with {@code SA_ONSTACK} + {@code sigaltstack}, chained {@code oldact}, and 16KB alignment.
 */
final class NativeCrashSignal {

    private static volatile boolean installed;

    private NativeCrashSignal() {}

    static boolean isInstalled() {
        return installed;
    }

    static void install(File reportFile) {
        // Safe no-op: do not load or install legacy libcolgramcrash.so (see class Javadoc).
        // Keeping installed = false lets Android debuggerd / ART libsigchain capture real tombstones.
        installed = false;
    }

    /**
     * Installs the handlers, in colgram_crash_signal.cpp.
     *
     * Retained for ABI compatibility while disabled; never invoked by {@link #install(File)}.
     */
    @SuppressWarnings("unused")
    private static native void nativeInstall(String path);
}
