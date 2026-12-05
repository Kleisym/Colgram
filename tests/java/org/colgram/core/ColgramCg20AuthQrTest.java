package org.colgram.core;

/**
 * Pure-JVM tests for CG20 Workstream C auth/QR policy logic (QR refresh delay without 30s
 * same-token deadlock, countdown calculation, official-only Google Sign-In package gate,
 * Play Integrity / Firebase SMS challenge gating, and error/generation guards).
 */
public final class ColgramCg20AuthQrTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void testRefreshDelayComputation() {
        // Primary deadlock fix: sameToken returned <= 5s before server expiry must NEVER clamp to 30s.
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1005, 1000, true) == 6000L,
                "sameToken with 5s remaining must cap at 6000ms, never 30s");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1004, 1000, true) == 6000L,
                "sameToken with 4s remaining -> 6000ms");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1003, 1000, true) == 5000L,
                "sameToken with 3s remaining -> 5000ms");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1001, 1000, true) == 3000L,
                "sameToken with 1s remaining -> 3000ms");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1000, 1000, true) == 2000L,
                "sameToken at exact expiry -> 2000ms");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(995, 1000, true) == 1500L,
                "sameToken past expiry -> 1500ms floor");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1030, 1000, true) == 6000L,
                "sameToken with large rem -> 6000ms cap");

        // Fresh token schedules 1s AFTER server expiry so server always rotates on next export.
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1030, 1000, false) == 31000L,
                "new token with 30s TTL -> 31000ms (1s after expiry)");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1003, 1000, false) == 11000L,
                "new token clamped min 10s + 1s -> 11000ms");
        check(ColgramQrAuthPolicy.computeNextRefreshDelayMs(1090, 1000, false) == 56000L,
                "new token clamped max 55s + 1s -> 56000ms");
    }

    private static void testCountdownTicker() {
        check(ColgramQrAuthPolicy.computeCountdownRemainingSec(30_000L, 1_000L, 1_000L) == 30,
                "initial countdown = 30s");
        check(ColgramQrAuthPolicy.computeCountdownRemainingSec(30_000L, 1_000L, 1_500L) == 30,
                "ceil rounding at 29.5s -> 30s");
        check(ColgramQrAuthPolicy.computeCountdownRemainingSec(30_000L, 1_000L, 2_000L) == 29,
                "after 1s -> 29s");
        check(ColgramQrAuthPolicy.computeCountdownRemainingSec(30_000L, 1_000L, 31_000L) == 0,
                "at expiry -> 0s");
        check(ColgramQrAuthPolicy.computeCountdownRemainingSec(30_000L, 1_000L, 35_000L) == 0,
                "past expiry -> 0s");
        check(ColgramQrAuthPolicy.computeCountdownRemainingSec(0L, 1_000L, 1_000L) == 0,
                "zero TTL -> 0s");
    }

    private static void testGoogleSignInPackageGate() {
        check(ColgramQrAuthPolicy.isOfficialGoogleSignInPackage("org.telegram.messenger"),
                "official release package supported");
        check(ColgramQrAuthPolicy.isOfficialGoogleSignInPackage("org.telegram.messenger.web"),
                "official direct/web package supported");
        check(ColgramQrAuthPolicy.isOfficialGoogleSignInPackage("org.telegram.messenger.beta"),
                "official beta package supported");

        check(!ColgramQrAuthPolicy.isOfficialGoogleSignInPackage("org.colgram.messenger"),
                "colgram package must disable dead Google OAuth button");
        check(!ColgramQrAuthPolicy.isOfficialGoogleSignInPackage("org.telegram.messenger.colgram"),
                "fork suffix must not match");
        check(!ColgramQrAuthPolicy.isOfficialGoogleSignInPackage(""),
                "empty package must not match");
        check(!ColgramQrAuthPolicy.isOfficialGoogleSignInPackage(null),
                "null package must not match");
    }

    private static void testFirebaseSmsChallengeGate() {
        check(ColgramQrAuthPolicy.shouldAllowFirebaseSmsChallenge(false, true),
                "Play Integrity / Firebase SMS allowed when !maxAnonymity and Play Services present");
        check(!ColgramQrAuthPolicy.shouldAllowFirebaseSmsChallenge(true, true),
                "maxAnonymity must block Firebase SMS challenge");
        check(!ColgramQrAuthPolicy.shouldAllowFirebaseSmsChallenge(false, false),
                "absent Play Services must disable Firebase SMS challenge");
        check(!ColgramQrAuthPolicy.shouldAllowFirebaseSmsChallenge(true, false),
                "both false -> false");
    }

    private static void testErrorAndGenerationGuards() {
        check(ColgramQrAuthPolicy.isExpiredTokenError("AUTH_TOKEN_EXPIRED"),
                "AUTH_TOKEN_EXPIRED detected");
        check(!ColgramQrAuthPolicy.isExpiredTokenError("SESSION_PASSWORD_NEEDED"),
                "non-expired error rejected");
        check(!ColgramQrAuthPolicy.isExpiredTokenError(null),
                "null error safe");

        check(ColgramQrAuthPolicy.isTwoFactorError("SESSION_PASSWORD_NEEDED"),
                "2FA error detected");
        check(!ColgramQrAuthPolicy.isTwoFactorError("AUTH_TOKEN_EXPIRED"),
                "non-2FA error rejected");

        check(ColgramQrAuthPolicy.isRequestGenerationCurrent(3, 3, false),
                "matching active generation is current");
        check(!ColgramQrAuthPolicy.isRequestGenerationCurrent(2, 3, false),
                "stale generation rejected");
        check(!ColgramQrAuthPolicy.isRequestGenerationCurrent(3, 3, true),
                "dismissed sheet rejects callback");
    }

    private static void testForeignEgressWarningPolicy() {
        check(!ColgramQrAuthPolicy.shouldShowForeignEgressWarning(true, true, false, false, false),
                "local DPI active & bound without external proxy -> false");
        check(!ColgramQrAuthPolicy.shouldShowForeignEgressWarning(true, true, false, false, true),
                "local DPI ON & bound + L3 cascade active -> false (never nag user when local bypass already ON)");
        check(ColgramQrAuthPolicy.shouldShowForeignEgressWarning(true, true, false, true, false),
                "local DPI ON & bound + remote user proxy -> true");
        check(ColgramQrAuthPolicy.shouldShowForeignEgressWarning(true, true, true, false, false),
                "local DPI ON & bound + WARP VPN -> true");
        check(ColgramQrAuthPolicy.shouldShowForeignEgressWarning(false, false, false, false, true),
                "local DPI OFF + L3 relay active -> true");
        check(ColgramQrAuthPolicy.shouldShowForeignEgressWarning(true, false, false, false, true),
                "local DPI enabled in config but NOT bound + L3 relay -> true");
        check(ColgramQrAuthPolicy.shouldShowForeignEgressWarning(false, true, false, false, true),
                "local DPI disabled in config + L3 relay -> true");
        check(!ColgramQrAuthPolicy.shouldShowForeignEgressWarning(false, false, false, false, false),
                "direct connection with nothing external active -> false");
    }

    public static void main(String[] args) {
        testRefreshDelayComputation();
        testCountdownTicker();
        testGoogleSignInPackageGate();
        testFirebaseSmsChallengeGate();
        testErrorAndGenerationGuards();
        testForeignEgressWarningPolicy();
        System.out.println("ColgramCg20AuthQrTest: ALL 6 TEST GROUPS PASSED");
    }
}
