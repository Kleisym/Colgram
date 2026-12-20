package org.colgram.core;

import android.content.Intent;
import android.net.VpnService;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JVM verification suite for CG46 Boot, Background Persistence, Receiver Split, and
 * Stock-Telegram Isolation hardening.
 */
public final class ColgramCg46BootHardeningTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg46BootHardeningTest FAIL [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            testForegroundCooldownBypassAndAtomicClaim();
            testDozeKeepaliveBackoffAndRestartPolicies();
            testBootJobRecoveryFallbackAndGates();
            testBootAndInternalReceiverSplit();
            testMasqueAlwaysOnAndStockTelegramIsolation();
            testNotificationFilterOptInIsolation();
            System.out.println("ColgramCg46BootHardeningTest: ALL " + checks + " CHECKS PASSED");
        } finally {
            ColgramForegroundService.resetStateForTest();
        }
    }

    private static void testForegroundCooldownBypassAndAtomicClaim() throws Exception {
        ColgramForegroundService.resetStateForTest();
        long now = 100_000L;
        ColgramForegroundService.setFgsCooldownUntilMsForTest(now + 30L * 60L * 1000L);

        check(!ColgramForegroundService.shouldBypassFgsCooldown(false),
                "Background start must respect active FGS cooldown");
        check(ColgramForegroundService.shouldBypassFgsCooldown(true),
                "Foreground start must bypass 30m FGS cooldown");
        check(!ColgramForegroundService.tryClaimStartSlot(now, false),
                "Background tryClaimStartSlot must defer during active cooldown");
        check(ColgramForegroundService.tryClaimStartSlot(now, true),
                "Foreground tryClaimStartSlot must bypass active cooldown");
        check(!ColgramForegroundService.tryClaimStartSlot(now + 500L, true),
                "Second call within START_DEBOUNCE_MS must be debounced");
        check(ColgramForegroundService.tryClaimStartSlot(now + 4_001L, true),
                "Call after START_DEBOUNCE_MS must succeed");

        // Concurrent AtomicLong CAS stress check: exactly 1 of 16 threads claims the slot.
        ColgramForegroundService.resetStateForTest();
        final int threads = 16;
        final CyclicBarrier barrier = new CyclicBarrier(threads);
        final AtomicInteger winners = new AtomicInteger(0);
        final long stressNow = 500_000L;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        if (ColgramForegroundService.tryClaimStartSlot(stressNow, true)) {
                            winners.incrementAndGet();
                        }
                    } catch (Throwable ignored) {}
                });
            }
            pool.shutdown();
            check(pool.awaitTermination(5, TimeUnit.SECONDS), "CAS stress pool must finish promptly");
        } finally {
            pool.shutdownNow();
        }
        check(winners.get() == 1,
                "AtomicLong tryClaimStartSlot must allow exactly 1 concurrent winner, got " + winners.get());
    }

    private static void testDozeKeepaliveBackoffAndRestartPolicies() {
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(true, false, true, true) == 900_000L,
                "Bot keepalive stays 15m even under throttle/ECO_ULTRA");
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, true, true, true) == 900_000L,
                "Active broadcast keepalive stays 15m even under throttle/ECO_ULTRA");
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, false, false, false) == 3_600_000L,
                "Normal human keepalive is 1h");
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, false, true, false) == 7_200_000L,
                "Throttled human keepalive backs off to 2h instead of cancelling");
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, false, false, true) == 14_400_000L,
                "ECO_ULTRA human keepalive backs off to 4h instead of cancelling");
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(false, false, true, true) == 14_400_000L,
                "ECO_ULTRA wins over 2h throttle backoff");

        check(ColgramForegroundService.shouldCancelDozeKeepalive(false, false, false),
                "Cancel Doze keepalive only when alwaysBg, bots, and broadcast are all off");
        check(!ColgramForegroundService.shouldCancelDozeKeepalive(true, false, false),
                "Must not cancel Doze keepalive when alwaysBg is on");
        check(!ColgramForegroundService.shouldCancelDozeKeepalive(false, true, false),
                "Must not cancel Doze keepalive when bots are configured");
        check(!ColgramForegroundService.shouldCancelDozeKeepalive(false, false, true),
                "Must not cancel Doze keepalive when broadcast is active");

        check(ColgramForegroundService.shouldAttemptServiceRestartOnDozePulse(false, true, true),
                "Dead FGS with battery exemption and keepalive need must restart on Doze pulse");
        check(!ColgramForegroundService.shouldAttemptServiceRestartOnDozePulse(true, true, true),
                "Running FGS must not restart redundantly");
        check(!ColgramForegroundService.shouldAttemptServiceRestartOnDozePulse(false, false, true),
                "Doze pulse must not start FGS without battery exemption");
        check(!ColgramForegroundService.shouldAttemptServiceRestartOnDozePulse(false, true, false),
                "Doze pulse must not restart FGS when keepalive is not needed");
    }

    private static void testBootJobRecoveryFallbackAndGates() {
        long[] low = ColgramBootJobService.computeRecoveryJobWindowMs(0L);
        check(low[0] == 1_000L && low[1] > low[0],
                "Recovery job clamps tiny delay to 1000ms with valid overrideDeadline");
        long[] normal = ColgramBootJobService.computeRecoveryJobWindowMs(15_000L);
        check(normal[0] == 15_000L && normal[1] == 75_000L,
                "Recovery job uses exact 15s minLatency and +60s overrideDeadline");
        long[] high = ColgramBootJobService.computeRecoveryJobWindowMs(999_999_999L);
        check(high[0] == ColgramBootJobService.RECOVERY_MAX_DELAY_MS && high[1] > high[0],
                "Recovery job clamps excessive delay to 1h cap");

        check(!ColgramBootJobService.shouldKeepProxyRefreshJob(false, false, false),
                "Proxy refresh job cancelled only when allowMetered, alwaysBg, and broadcastActive are all false");
        check(ColgramBootJobService.shouldKeepProxyRefreshJob(false, false, true),
                "Active broadcast must keep proxy refresh job scheduled");
        check(ColgramBootJobService.shouldKeepProxyRefreshJob(false, true, false),
                "alwaysBg must keep proxy refresh job scheduled");

        check(ColgramBootJobService.shouldRestartFgsFromPeriodicJob(false, true, true, false, false),
                "Periodic job restarts dead FGS when exempt and alwaysBg");
        check(ColgramBootJobService.shouldRestartFgsFromPeriodicJob(false, true, false, true, false),
                "Periodic job restarts dead FGS when exempt and hasBots");
        check(ColgramBootJobService.shouldRestartFgsFromPeriodicJob(false, true, false, false, true),
                "Periodic job restarts dead FGS when exempt and broadcastActive");
        check(!ColgramBootJobService.shouldRestartFgsFromPeriodicJob(true, true, true, true, true),
                "Periodic job skips FGS start when already running");
        check(!ColgramBootJobService.shouldRestartFgsFromPeriodicJob(false, false, true, true, true),
                "Periodic job skips FGS start when not allowed");

        check(ColgramBootJobService.shouldScheduleNoExemptFallback(false, true, false, false),
                "Non-exempt reboot schedules periodic fallback when alwaysBg");
        check(ColgramBootJobService.shouldScheduleNoExemptFallback(false, false, true, false),
                "Non-exempt reboot schedules periodic fallback when hasBots");
        check(!ColgramBootJobService.shouldScheduleNoExemptFallback(true, true, true, true),
                "Battery-exempt device cancels periodic no-exempt fallback");
        check(!ColgramBootJobService.shouldScheduleNoExemptFallback(false, false, false, false),
                "Idle non-exempt device with all modes off does not schedule fallback");

        check(ColgramBootJobService.isUserUnlocked(null),
                "isUserUnlocked(null) returns safe true on pure-JVM host");
    }

    private static void testBootAndInternalReceiverSplit() {
        check(ColgramBootReceiver.isAllowedBootAction(Intent.ACTION_BOOT_COMPLETED),
                "BOOT_COMPLETED allowed on ColgramBootReceiver");
        check(ColgramBootReceiver.isAllowedBootAction(Intent.ACTION_MY_PACKAGE_REPLACED),
                "MY_PACKAGE_REPLACED allowed on ColgramBootReceiver");
        check(ColgramBootReceiver.isAllowedBootAction(ColgramBootReceiver.ACTION_USER_UNLOCKED),
                "USER_UNLOCKED allowed on ColgramBootReceiver");
        check(ColgramBootReceiver.isAllowedBootAction("android.intent.action.QUICKBOOT_POWERON"),
                "QUICKBOOT_POWERON allowed on ColgramBootReceiver");
        check(ColgramBootReceiver.isAllowedBootAction("com.htc.intent.action.QUICKBOOT_POWERON"),
                "HTC QUICKBOOT_POWERON allowed on ColgramBootReceiver");

        check(!ColgramBootReceiver.isAllowedBootAction(ColgramBypassNotice.ACTION_ENABLE_BYPASS),
                "ACTION_ENABLE_BYPASS MUST be rejected by exported ColgramBootReceiver");
        check(!ColgramBootReceiver.isAllowedBootAction(ColgramForegroundService.ACTION_DOZE_KEEPALIVE),
                "ACTION_DOZE_KEEPALIVE MUST be rejected by exported ColgramBootReceiver");
        check(!ColgramBootReceiver.isAllowedBootAction(ColgramBootReceiver.ACTION_BROADCAST_TICK),
                "ACTION_BROADCAST_TICK MUST be rejected by exported ColgramBootReceiver");
        check(!ColgramBootReceiver.isAllowedBootAction(null), "null action rejected by boot receiver");

        check(ColgramInternalReceiver.ACTION_BROADCAST_TICK.equals(ColgramBootReceiver.ACTION_BROADCAST_TICK),
                "Internal receiver ACTION_BROADCAST_TICK mirrors compatibility constant");
        check(ColgramInternalReceiver.isInternalAction(ColgramForegroundService.ACTION_DOZE_KEEPALIVE),
                "DOZE_KEEPALIVE accepted by internal receiver");
        check(ColgramInternalReceiver.isInternalAction(ColgramInternalReceiver.ACTION_BROADCAST_TICK),
                "BROADCAST_TICK accepted by internal receiver");
        check(ColgramInternalReceiver.isInternalAction(ColgramBypassNotice.ACTION_ENABLE_BYPASS),
                "ENABLE_BYPASS accepted by internal receiver");
        check(!ColgramInternalReceiver.isInternalAction(Intent.ACTION_BOOT_COMPLETED),
                "BOOT_COMPLETED rejected by internal receiver");
        check(!ColgramInternalReceiver.isInternalAction(null), "null action rejected by internal receiver");
    }

    private static void testMasqueAlwaysOnAndStockTelegramIsolation() {
        check(ColgramMasqueVpnService.shouldRestoreFromAlwaysOn(
                        VpnService.SERVICE_INTERFACE, false, true, true),
                "Always-On SERVICE_INTERFACE restores when unlocked and WARP was active");
        check(ColgramMasqueVpnService.shouldRestoreFromAlwaysOn(
                        null, true, true, true),
                "STICKY null-intent restart restores when unlocked and WARP was active");
        check(!ColgramMasqueVpnService.shouldRestoreFromAlwaysOn(
                        VpnService.SERVICE_INTERFACE, false, false, true),
                "Always-On must not read CE prefs before user unlock");
        check(!ColgramMasqueVpnService.shouldRestoreFromAlwaysOn(
                        VpnService.SERVICE_INTERFACE, false, true, false),
                "Always-On must stop cleanly when WARP was not active");
        check(!ColgramMasqueVpnService.shouldRestoreFromAlwaysOn(
                        "org.colgram.core.masque.STOP", false, true, true),
                "Explicit ACTION_STOP must never be treated as Always-On restore");

        check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.telegram.messenger"),
                "2-arg shouldDisallowPackage preserves default false");
        check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.telegram.messenger", false),
                "3-arg exclude=false keeps stock TG in WARP");
        check(ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.telegram.messenger", true),
                "3-arg exclude=true excludes org.telegram.messenger");
        check(!ColgramMasqueVpnService.shouldDisallowPackage("org.colgram.messenger", "org.colgram.messenger", true),
                "3-arg exclude=true must never disallow Colgram own package");
    }

    private static void testNotificationFilterOptInIsolation() {
        String[] adPayload = {"Продам рекламу #реклама подробности @promo_bot"};
        check(ColgramNotificationFilter.supportsPackage("org.colgram.messenger", false),
                "Own Colgram package always supported");
        check(!ColgramNotificationFilter.supportsPackage("org.telegram.messenger", false),
                "Stock TG must be excluded when filterOtherTelegramApps=false");
        check(ColgramNotificationFilter.supportsPackage("org.telegram.messenger", true),
                "Stock TG allowed when user explicitly opts in");
        check(!ColgramNotificationFilter.shouldDismiss(
                        "org.telegram.messenger", true, false, false, true, adPayload, false),
                "Stock TG notification must NEVER be dismissed when filterOtherTelegramApps=false");
        check(ColgramNotificationFilter.shouldDismiss(
                        "org.telegram.messenger", true, false, false, true, adPayload, true),
                "Stock TG ad notification dismissed when filterOtherTelegramApps=true");
    }
}
