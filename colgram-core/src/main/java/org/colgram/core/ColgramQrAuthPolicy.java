package org.colgram.core;

/**
 * Pure-JVM policy helpers for QR login refresh/countdown scheduling, package capability gates
 * for official-only Google Sign-In, and Play Integrity / Firebase SMS challenge gating.
 *
 * Intentionally free of Android/Telegram UI dependencies so every rule executes directly
 * under host JVM unit tests.
 */
public final class ColgramQrAuthPolicy {

    public static final long WATCHDOG_TIMEOUT_MS = 15_000L;
    public static final long SAME_TOKEN_RETRY_MIN_MS = 1_500L;
    public static final long SAME_TOKEN_RETRY_MAX_MS = 6_000L;
    public static final int NEW_TOKEN_WAIT_MIN_SEC = 10;
    public static final int NEW_TOKEN_WAIT_MAX_SEC = 55;

    private ColgramQrAuthPolicy() {
    }

    /**
     * Computes when the next {@code auth.exportLoginToken} should run.
     *
     * <p>When {@code sameToken} is true (the previous refresh fired slightly before server expiry
     * and Telegram returned the exact still-unexpired token), schedules a short bounded retry
     * {@code clamp(1500, (rem + 2) * 1000, 6000)} so the client never deadlocks on a 30s clamp.
     * On a genuinely new token, schedules {@code (clamp(10, rem, 55) + 1) * 1000} (1s after server
     * {@code expires}) so the next refresh lands cleanly after server rotation.
     */
    public static long computeNextRefreshDelayMs(int expiresServerSec, int currentServerSec, boolean sameToken) {
        long rem = (long) expiresServerSec - (long) currentServerSec;
        if (sameToken) {
            long retryMs = (rem + 2L) * 1000L;
            return Math.max(SAME_TOKEN_RETRY_MIN_MS, Math.min(SAME_TOKEN_RETRY_MAX_MS, retryMs));
        }
        long clampedRem = Math.max(NEW_TOKEN_WAIT_MIN_SEC, Math.min(NEW_TOKEN_WAIT_MAX_SEC, rem));
        return (clampedRem + 1L) * 1000L;
    }

    /**
     * Computes remaining display seconds for the monotonic QR countdown ticker.
     */
    public static int computeCountdownRemainingSec(long tokenTtlMs, long tokenFetchedMonoMs, long nowMonoMs) {
        if (tokenTtlMs <= 0L) {
            return 0;
        }
        long elapsedMs = Math.max(0L, nowMonoMs - tokenFetchedMonoMs);
        long remMs = tokenTtlMs - elapsedMs;
        if (remMs <= 0L) {
            return 0;
        }
        return (int) ((remMs + 999L) / 1000L);
    }

    /**
     * Returns true only for official Telegram Android package IDs whose signing key matches
     * Telegram's registered OAuth clients.
     */
    public static boolean isOfficialGoogleSignInPackage(String packageName) {
        return "org.telegram.messenger".equals(packageName)
                || "org.telegram.messenger.web".equals(packageName)
                || "org.telegram.messenger.beta".equals(packageName);
    }

    /**
     * Enables {@code TL_codeSettings.allow_firebase} whenever Play Services are available and
     * Max Anonymity is disabled (modern {@code TL_auth_sentCodeTypeFirebaseSms} uses Play
     * Integrity even when legacy {@code SAFETYNET_KEY} is blank).
     */
    public static boolean shouldAllowFirebaseSmsChallenge(boolean maxAnonymity, boolean hasPlayServices) {
        return !maxAnonymity && hasPlayServices;
    }

    public static boolean isExpiredTokenError(String errorText) {
        return errorText != null && errorText.contains("AUTH_TOKEN_EXPIRED");
    }

    public static boolean isTwoFactorError(String errorText) {
        return errorText != null && errorText.contains("SESSION_PASSWORD_NEEDED");
    }

    public static boolean isRequestGenerationCurrent(int callbackGeneration, int activeGeneration, boolean dismissed) {
        return !dismissed && callbackGeneration == activeGeneration;
    }

    /**
     * Returns true only when pre-login traffic genuinely exits via WARP VPN, a user-configured
     * remote proxy, or an L3 public relay while local DPI bypass is NOT enabled and bound.
     */
    public static boolean shouldShowForeignEgressWarning(
            boolean localDpiEnabled,
            boolean localDpiBound,
            boolean warpEnabled,
            boolean remoteUserProxyEnabled,
            boolean l3RelayActive) {
        if (warpEnabled || remoteUserProxyEnabled) {
            return true;
        }
        return l3RelayActive && !(localDpiEnabled && localDpiBound);
    }
}
