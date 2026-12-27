package org.colgram.core;

/**
 * JNI bridge to Colgram's bundled native llama.cpp + mtmd (vision projector) engine.
 * Supports Gated DeltaNet + Attention hybrid architectures (Qwen3.5), mmap weight streaming,
 * FlashAttention, Q8_0/Q4_0 KV cache quantization, and multimodal image/video frame encoding.
 */
public final class ColgramNativeLlama {

    public interface TokenCallback {
        boolean onToken(String piece);
    }

    private static volatile boolean libraryLoaded = false;
    private static volatile String loadError = "";

    static {
        try {
            // ARM64 libcolgram_llama.so links OpenMP (libomp.so); preload explicitly on older Android linkers.
            try {
                System.loadLibrary("omp");
            } catch (UnsatisfiedLinkError | SecurityException ignored) {
                // x86_64 builds do not require libomp.so
            }
            System.loadLibrary("colgram_llama");
            libraryLoaded = true;
        } catch (UnsatisfiedLinkError | SecurityException t) {
            libraryLoaded = false;
            loadError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        }
    }

    private ColgramNativeLlama() {}

    public static boolean isLoaded() {
        return libraryLoaded;
    }

    public static String getLoadError() {
        return loadError;
    }

    public static String getSystemInfoSafe() {
        if (!libraryLoaded) {
            return "native-unavailable: " + loadError;
        }
        try {
            return nativeGetSystemInfo();
        } catch (Throwable t) {
            return "native-error: " + t.getMessage();
        }
    }

    /**
     * Safely configures the native NEXUS v31 acceleration engines (Suffix Automaton drafter,
     * DegenerationGuard, and compressed zero-RAM disk KV context vault).
     */
    public static void configureNexusSafe(
            String vaultDir,
            boolean samEnabled,
            boolean guardEnabled,
            boolean diskVaultEnabled,
            int maxVaultMb
    ) {
        if (!libraryLoaded) {
            return;
        }
        try {
            nativeConfigureNexus(
                    vaultDir == null ? "" : vaultDir,
                    samEnabled,
                    guardEnabled,
                    diskVaultEnabled,
                    Math.max(0, maxVaultMb)
            );
        } catch (Throwable ignored) {}
    }

    /** Safely clears all persisted NEXUS disk context vault files. */
    public static void clearNexusVaultSafe() {
        if (!libraryLoaded) {
            return;
        }
        try {
            nativeClearNexusVault();
        } catch (Throwable ignored) {}
    }

    /** Safely queries compact native NEXUS v31 telemetry (ISA, SAM accept ratio, guard triggers, vault hits/size). */
    public static String getNexusStatsSafe() {
        if (!libraryLoaded) {
            return "NEXUS offline";
        }
        try {
            String stats = nativeGetNexusStats();
            return stats != null ? stats : "";
        } catch (Throwable t) {
            return "NEXUS unavailable";
        }
    }

    public static native String nativeGetSystemInfo();

    public static native void nativeConfigureNexus(
            String vaultDir,
            boolean samEnabled,
            boolean guardEnabled,
            boolean diskVaultEnabled,
            int maxVaultMb
    );

    public static native void nativeClearNexusVault();

    public static native String nativeGetNexusStats();

    public static native int nativeInit(
            String modelPath,
            String mmprojPath,
            int nCtx,
            int nThreads,
            int kvQuantBits,
            boolean flashAttn
    );

    public static native int nativeInitFromFd(
            int fd,
            long offset,
            long length,
            String mmprojPath,
            int nCtx,
            int nThreads,
            int kvQuantBits,
            boolean flashAttn
    );

    public static native int nativeWarmUpPrompt(String systemPrompt);

    public static native String nativeGetModelInfo();

    public static native int nativeGenerate(
            String systemPrompt,
            String userPrompt,
            String[] imagePaths,
            int maxTokens,
            float temperature,
            float topP,
            int repeatPenalty100,
            boolean enableThinking,
            TokenCallback callback
    );

    public static native int nativeGenerateWithHistory(
            String systemPrompt,
            String[] historyPairs,
            String userPrompt,
            String[] imagePaths,
            int maxTokens,
            float temperature,
            float topP,
            int repeatPenalty100,
            boolean enableThinking,
            TokenCallback callback
    );

    /**
     * Extended generation entrypoint supporting per-session NEXUS disk KV vaulting,
     * dynamic reasoning budgets, and fine-grained sampling parameters (min_p, top_k,
     * presence penalty, DRY multiplier). Pass negative values for {@code thinkSoftLimit},
     * {@code thinkHardLimit}, {@code topK}, {@code minP}, {@code presencePenalty}, or
     * {@code dryMultiplier} to use engine defaults.
     */
    public static native int nativeGenerateEx(
            String sessionId,
            String systemPrompt,
            String[] historyPairs,
            String userPrompt,
            String[] imagePaths,
            int maxTokens,
            int thinkSoftLimit,
            int thinkHardLimit,
            float temperature,
            float topP,
            float minP,
            int topK,
            int repeatPenalty100,
            float presencePenalty,
            float dryMultiplier,
            boolean enableThinking,
            TokenCallback callback
    );

    public static native void nativeClearMemory();

    public static native void nativeCancel();

    public static native void nativeUnload();

    public static native String nativeGetLastError();

    public static native String nativeGetLastTimings();
}
