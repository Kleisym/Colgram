package org.colgram.core;

import android.os.PowerManager;

import java.util.Arrays;
import java.util.List;

/**
 * Pure-JVM verification suite for CG44 Engineer 2 (Unified Adaptive Optimizer & Smart Traffic Saver):
 *  1. ColgramPowerGuard thermal level classification (COOL / WARM >= 38C / HOT >= 40C)
 *     and shouldThrottle fix (Power Saver / Thermal / Doze even while charging).
 *  2. ColgramOptimizer profiles (ECO_OFF / ECO_SMART / ECO_ULTRA) & pinned policies
 *     (shouldThrottleBackgroundWork, shouldUseLowPowerUiMotion, getUiMotionFrameIntervalMs,
 *     shouldKeepBackgroundNetwork).
 *  3. ColgramTrafficSaver <-> ColgramOptimizer <-> ColgramShieldConfig split-brain fix & non-recursive sync.
 *  4. ColgramTrafficSaver GIF cap fix (512 KB Wi-Fi / 256 KB LTE), cellular channel video tightening
 *     (1.5 MB), cellular low-priority speed boost suppression, and Anti-Delete / visible media preservation.
 *  5. Core radio/DNS/VPN/ForegroundService/BotSync savings policies.
 */
public final class ColgramCg44OptimizerTrafficTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg44OptimizerTrafficTest FAIL [" + checks + "]: " + msg);
        }
    }

    private static void checkEq(long expected, long actual, String msg) {
        checks++;
        if (expected != actual) {
            throw new AssertionError("ColgramCg44OptimizerTrafficTest FAIL [" + checks + "]: "
                    + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void resetAll() {
        ColgramPowerGuard.resetForTest();
        ColgramOptimizer.resetForTest();
        ColgramTrafficSaver.resetForTest();
        ColgramShieldConfig.resetForTest();
        ColgramWarpTunnel.resetFailoverStateForTest();
    }

    public static void main(String[] args) {
        try {
            test1PowerGuardThermalLevelsAndThrottle();
            test2OptimizerProfilesAndPinnedPolicies();
            test3TrafficSaverOptimizerBidirectionalSync();
            test4TrafficSaverMediaThresholdsAndSpeedBoost();
            test5RadioDnsMasqueFgsAndBotSyncSavings();
        } finally {
            resetAll();
        }
        System.out.println("ColgramCg44OptimizerTrafficTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void test1PowerGuardThermalLevelsAndThrottle() {
        resetAll();
        checkEq(0, ColgramPowerGuard.THERMAL_COOL, "THERMAL_COOL == 0");
        checkEq(1, ColgramPowerGuard.THERMAL_WARM, "THERMAL_WARM == 1");
        checkEq(2, ColgramPowerGuard.THERMAL_HOT, "THERMAL_HOT == 2");

        checkEq(ColgramPowerGuard.THERMAL_COOL,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_NONE, 350),
                "35.0 C + NONE must be COOL");
        checkEq(ColgramPowerGuard.THERMAL_WARM,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_NONE, 380),
                "38.0 C must be WARM");
        checkEq(ColgramPowerGuard.THERMAL_WARM,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_LIGHT, 310),
                "THERMAL_STATUS_LIGHT must be WARM");
        checkEq(ColgramPowerGuard.THERMAL_HOT,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_NONE, 400),
                "40.0 C must be HOT");
        checkEq(ColgramPowerGuard.THERMAL_HOT,
                ColgramPowerGuard.classifyThermalLevel(PowerManager.THERMAL_STATUS_MODERATE, 330),
                "THERMAL_STATUS_MODERATE must be HOT");

        // Thermal, Power Saver, and Doze MUST throttle even while charging!
        check(ColgramPowerGuard.evaluateShouldThrottle(true, false, false, true, 90),
                "PowerSave while charging must throttle");
        check(ColgramPowerGuard.evaluateShouldThrottle(false, true, false, true, 90),
                "ThermalThrottled while charging must throttle");
        check(ColgramPowerGuard.evaluateShouldThrottle(false, false, true, true, 90),
                "DeviceIdle (Doze) while charging must throttle");
        check(!ColgramPowerGuard.evaluateShouldThrottle(false, false, false, true, 15),
                "Low battery <=20% while charging without thermal/Doze/PowerSave does not throttle");
        check(ColgramPowerGuard.evaluateShouldThrottle(false, false, false, false, 20),
                "Low battery <=20% on battery must throttle");
        check(!ColgramPowerGuard.evaluateShouldThrottle(false, false, false, false, 60),
                "Healthy cool active phone must not throttle");

        // Null-context safety
        checkEq(ColgramPowerGuard.THERMAL_COOL, ColgramPowerGuard.getThermalLevel(null), "null ctx -> COOL");
        check(!ColgramPowerGuard.isWarmOrHotThermal(null), "null ctx -> not warm/hot");
        check(!ColgramPowerGuard.isThermalThrottled(null), "null ctx -> not thermal throttled");
        check(!ColgramPowerGuard.shouldThrottle(null), "null ctx -> not throttled");
        checkEq(1, ColgramPowerGuard.intervalFactor(null), "null ctx -> intervalFactor 1");
    }

    private static void test2OptimizerProfilesAndPinnedPolicies() {
        resetAll();
        checkEq(0, ColgramOptimizer.ECO_OFF, "ECO_OFF == 0");
        checkEq(1, ColgramOptimizer.ECO_SMART, "ECO_SMART == 1");
        checkEq(2, ColgramOptimizer.ECO_ULTRA, "ECO_ULTRA == 2");
        checkEq(ColgramOptimizer.ECO_SMART, ColgramOptimizer.getEcoMode(), "Default eco mode is ECO_SMART");

        // shouldThrottleBackgroundWork kernel
        check(!ColgramOptimizer.shouldThrottleBackgroundWork(ColgramOptimizer.ECO_OFF, true, false, true),
                "ECO_OFF disables adaptive bg throttling");
        check(!ColgramOptimizer.shouldThrottleBackgroundWork(ColgramOptimizer.ECO_SMART, false, true, false),
                "ECO_SMART active cool screen-on must not throttle bg work");
        check(ColgramOptimizer.shouldThrottleBackgroundWork(ColgramOptimizer.ECO_SMART, false, false, false),
                "ECO_SMART screen-off must throttle bg work");
        check(ColgramOptimizer.shouldThrottleBackgroundWork(ColgramOptimizer.ECO_SMART, false, true, true),
                "ECO_SMART warm/hot thermal must throttle bg work");
        check(ColgramOptimizer.shouldThrottleBackgroundWork(ColgramOptimizer.ECO_ULTRA, true, true, false),
                "ECO_ULTRA power-throttled must throttle bg work");

        // shouldUseLowPowerUiMotion kernel
        check(!ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_OFF, false, false, true),
                "ECO_OFF only throttles motion at HOT or PowerSave, not mild WARM");
        check(ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_OFF, false, true, true),
                "ECO_OFF still throttles motion when thermally throttled (HOT)");
        check(ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_OFF, true, false, false),
                "ECO_OFF still throttles motion under OS PowerSave");
        check(!ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_SMART, false, false, false),
                "ECO_SMART cool must run full-rate UI motion");
        check(ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_SMART, false, false, true),
                "ECO_SMART WARM must switch to low-power UI motion");
        check(ColgramOptimizer.shouldUseLowPowerUiMotion(ColgramOptimizer.ECO_ULTRA, false, false, false),
                "ECO_ULTRA always uses low-power UI motion");

        // Context frame interval API
        ColgramOptimizer.setEcoMode(null, ColgramOptimizer.ECO_SMART);
        check(!ColgramOptimizer.shouldUseLowPowerUiMotion(null), "ECO_SMART null ctx -> normal motion");
        checkEq(16L, ColgramOptimizer.getUiMotionFrameIntervalMs(null), "ECO_SMART normal frame interval 16ms");
        ColgramOptimizer.setEcoMode(null, ColgramOptimizer.ECO_ULTRA);
        check(ColgramOptimizer.shouldUseLowPowerUiMotion(null), "ECO_ULTRA -> low-power UI motion");
        checkEq(33L, ColgramOptimizer.getUiMotionFrameIntervalMs(null), "ECO_ULTRA frame interval 33ms");

        // shouldKeepBackgroundNetwork kernel
        check(ColgramOptimizer.shouldKeepBackgroundNetwork(true, false, false, true),
                "Active broadcast MUST keep background network even when throttled");
        check(!ColgramOptimizer.shouldKeepBackgroundNetwork(true, true, true, false),
                "Throttled non-broadcast background work must pause generic bg network");
        check(ColgramOptimizer.shouldKeepBackgroundNetwork(false, true, false, false),
                "Unthrottled alwaysBackgroundEnabled keeps network");
        check(ColgramOptimizer.shouldKeepBackgroundNetwork(false, false, true, false),
                "Unthrottled bot account keeps network");
        check(!ColgramOptimizer.shouldKeepBackgroundNetwork(false, false, false, false),
                "AlwaysBg OFF + 0 bots + 0 broadcast must NOT keep background network");
    }

    private static void test3TrafficSaverOptimizerBidirectionalSync() {
        resetAll();
        // Default: MODE_SMART / ECO_SMART ON, strict Data Saver OFF (so 1-slot Main-DC prewarm remains live!)
        checkEq(ColgramTrafficSaver.MODE_SMART, ColgramTrafficSaver.getMode(), "TrafficSaver defaults to MODE_SMART");
        check(ColgramTrafficSaver.isSmartOrUltraSaverActive(), "isSmartOrUltraSaverActive must be true by default");
        check(ColgramTrafficSaver.isSmartOrUltraSaverActive(null), "isSmartOrUltraSaverActive(ctx) must be true by default");
        check(!ColgramTrafficSaver.isStrictDataSaverActive(), "isStrictDataSaverActive defaults to false");
        check(!ColgramShieldConfig.isDataSaverModeEnabled(), "ColgramShieldConfig.isDataSaverModeEnabled defaults to false");
        check(ColgramShieldConfig.isSmartOrStrictDataSaverActive(), "isSmartOrStrictDataSaverActive true out-of-box");

        // Optimizer -> TrafficSaver -> ShieldConfig
        ColgramOptimizer.setEcoMode(null, ColgramOptimizer.ECO_ULTRA);
        checkEq(ColgramTrafficSaver.MODE_ULTRA, ColgramTrafficSaver.getMode(), "ECO_ULTRA syncs TrafficSaver to MODE_ULTRA");
        check(ColgramTrafficSaver.isStrictDataSaverActive(), "MODE_ULTRA makes isStrictDataSaverActive true");
        check(ColgramShieldConfig.isDataSaverModeEnabled(), "MODE_ULTRA sets ShieldConfig strict flag true");

        // TrafficSaver -> Optimizer -> ShieldConfig
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);
        checkEq(ColgramOptimizer.ECO_SMART, ColgramOptimizer.getEcoMode(), "MODE_SMART syncs Optimizer to ECO_SMART");
        check(ColgramTrafficSaver.isSmartOrUltraSaverActive(), "MODE_SMART keeps Smart saver active");
        check(!ColgramTrafficSaver.isStrictDataSaverActive(), "MODE_SMART keeps strict saver false");
        check(!ColgramShieldConfig.isDataSaverModeEnabled(), "MODE_SMART clears ShieldConfig strict flag");

        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_OFF);
        checkEq(ColgramOptimizer.ECO_OFF, ColgramOptimizer.getEcoMode(), "MODE_OFF syncs Optimizer to ECO_OFF");
        check(!ColgramTrafficSaver.isSmartOrUltraSaverActive(), "MODE_OFF clears isSmartOrUltraSaverActive");
        check(!ColgramShieldConfig.isSmartOrStrictDataSaverActive(), "MODE_OFF clears isSmartOrStrictDataSaverActive");

        // Legacy strict Data Saver flag still engages Smart/Strict savers
        ColgramShieldConfig.setDataSaverModeEnabled(true);
        check(ColgramTrafficSaver.isSmartOrUltraSaverActive(), "Legacy dataSaverModeEnabled engages Smart saver");
        check(ColgramTrafficSaver.isStrictDataSaverActive(), "Legacy dataSaverModeEnabled engages Strict saver");
    }

    private static void test4TrafficSaverMediaThresholdsAndSpeedBoost() {
        resetAll();
        ColgramTrafficSaver.setMode(null, ColgramTrafficSaver.MODE_SMART);

        // GIF :380 bug fix (512 KB Wi-Fi, 256 KB cellular instead of hardcoded 1 MB)
        check(ColgramTrafficSaver.shouldBlockAutoDownload(
                        ColgramTrafficSaver.MEDIA_GIF, 700L * 1024L, true, true, false, false, true),
                "MODE_SMART must block 700 KB GIF on Wi-Fi (> 512 KB)");
        check(ColgramTrafficSaver.shouldBlockAutoDownload(
                        ColgramTrafficSaver.MEDIA_GIF, 300L * 1024L, false, true, false, false, true),
                "MODE_SMART must block 300 KB GIF on cellular (> 256 KB)");
        check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                        ColgramTrafficSaver.MEDIA_GIF, 200L * 1024L, false, true, false, false, true),
                "MODE_SMART allows compact 200 KB GIF on cellular");

        // Channel video tightening on cellular (> 1.5 MB deferred) while preserving PM Anti-Delete (20 MB) & visible media
        check(ColgramTrafficSaver.shouldBlockAutoDownload(
                        ColgramTrafficSaver.MEDIA_VIDEO, 2L * 1024L * 1024L, false, true, false, false, true),
                "MODE_SMART defers 2 MB non-PM channel video auto-download on cellular");
        check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                        ColgramTrafficSaver.MEDIA_VIDEO, 1024L * 1024L, false, true, false, false, true),
                "MODE_SMART allows 1 MB compact channel clip on cellular");
        check(!ColgramTrafficSaver.shouldBlockAutoDownload(
                        ColgramTrafficSaver.MEDIA_VIDEO, 18L * 1024L * 1024L, false, false, true, false, true),
                "Anti-Delete PM video <= 20 MB remains exempt in background on cellular");
        check(!ColgramTrafficSaver.shouldBlockVisibleUserMedia(
                        ColgramTrafficSaver.MEDIA_VIDEO, 50L * 1024L * 1024L, false),
                "Tap-to-play visible user media is NEVER blocked");

        // Speed boost suppression: suppress cellular low-priority & video preload, keep tapped foreground media fast
        check(!ColgramTrafficSaver.shouldSuppressSpeedBoost(false, false, false),
                "User-tapped cellular foreground media keeps full speed boost");
        check(ColgramTrafficSaver.shouldSuppressSpeedBoost(false, false, true),
                "Cellular low-priority auto-download suppresses multi-stream boost in MODE_SMART");
        check(!ColgramTrafficSaver.shouldSuppressSpeedBoost(false, true, true),
                "Wi-Fi non-preload download keeps full speed boost");
        check(ColgramTrafficSaver.shouldSuppressSpeedBoost(true, true, true),
                "Background video preload always suppresses boost");
    }

    private static void test5RadioDnsMasqueFgsAndBotSyncSavings() {
        resetAll();
        // 1. WireGuard WARP adaptive keepalive & 15s -> 45s counter poll
        checkEq(25, ColgramWarpTunnel.computeAdaptiveKeepaliveSec(true, false, false),
                "Interactive cool WireGuard keeps 25s keepalive");
        checkEq(25, ColgramWarpTunnel.computeAdaptiveKeepaliveSec(false, true, true),
                "Active call/transfer keeps 25s keepalive even with screen off");
        checkEq(180, ColgramWarpTunnel.computeAdaptiveKeepaliveSec(true, true, false),
                "Warm/throttled screen-on stretches keepalive to 180s");
        checkEq(0, ColgramWarpTunnel.computeAdaptiveKeepaliveSec(false, false, false),
                "Screen-off pocket idle disables keepalive (0)");

        checkEq(15_000L, ColgramWarpTunnel.computeCounterPollIntervalMs(true, false, false, false),
                "Interactive cool counter poll stays 15s");
        checkEq(180_000L, ColgramWarpTunnel.computeCounterPollIntervalMs(false, false, false, false),
                "Screen-off idle counter poll stretches to 180s");
        checkEq(180_000L, ColgramWarpTunnel.computeCounterPollIntervalMs(true, false, true, false),
                "Warm idle counter poll stretches to 180s");
        checkEq(15_000L, ColgramWarpTunnel.computeCounterPollIntervalMs(false, true, true, true),
                "Recent traffic keeps counter poll responsive at 15s");

        // 2. Local DNS Proxy <= 5 core Telegram prewarm hosts & SYN probe gating
        List<String> prewarm = Arrays.asList(ColgramLocalDnsProxy.prewarmDomainsForTest());
        check(prewarm.size() <= 5 && prewarm.size() >= 3,
                "PREWARM_DOMAINS must be trimmed to <= 5 core Telegram hosts, got " + prewarm.size());
        check(prewarm.contains("telegram.org") && prewarm.contains("t.me")
                        && prewarm.contains("kws2.web.telegram.org"),
                "Core Telegram domains must remain in PREWARM_DOMAINS");
        for (String banned : new String[]{"youtube", "discord", "twitch", "roblox", "steam", "instagram"}) {
            for (String host : prewarm) {
                check(!host.contains(banned), "Third-party domain must not be prewarmed: " + host);
            }
        }
        check(ColgramLocalDnsProxy.shouldSkipPopRttProbe(true, true, false, false, false),
                "Cellular SmartSaver without system-wide VPN must skip TCP SYN POP probes");
        check(ColgramLocalDnsProxy.shouldSkipPopRttProbe(true, true, false, true, false),
                "CG64: Cellular skips speculative TCP SYN POP probes even with system-wide VPN");
        check(!ColgramLocalDnsProxy.shouldSkipPopRttProbe(false, false, false, false, false),
                "CG64: Cool unmetered Wi-Fi still permits bounded POP probes");
        check(ColgramLocalDnsProxy.shouldSkipPopRttProbe(true, true, true, true, false),
                "Cellular UltraSaver skips POP probes even with system-wide VPN");
        check(ColgramLocalDnsProxy.shouldSkipPopRttProbe(false, true, false, true, true),
                "Throttled background work skips POP probes");

        // 3. MASQUE VPN service 90s (< 150s TTL) idle screen-off heartbeat (CG64)
        checkEq(20_000L, ColgramMasqueVpnService.computeHeartbeatIntervalMs(true, false, true),
                "Screen-on active heartbeat remains 20s");
        checkEq(25_000L, ColgramMasqueVpnService.computeHeartbeatIntervalMs(false, false, false),
                "Screen-off with traffic delta remains 25s");
        long idleDozeMs = ColgramMasqueVpnService.computeHeartbeatIntervalMs(false, false, true);
        checkEq(90_000L, idleDozeMs, "CG64: Screen-off with 0 delta stretched to 90s");
        check(idleDozeMs < ColgramWarpState.HEARTBEAT_TTL_MS,
                "90s idle heartbeat must remain strictly < 150s HEARTBEAT_TTL_MS");

        // 4. ForegroundService adaptive heartbeat stretching without breaking active broadcasts
        check(ColgramForegroundService.computeAdaptiveHeartbeatDelayMs(
                        600_000L, 1, false, false, true, false) >= 3_600_000L,
                "Warm background heartbeat stretches >= 6x");
        checkEq(90_000L,
                ColgramForegroundService.computeAdaptiveHeartbeatDelayMs(
                        30_000L, 1, true, false, true, true),
                "Warm foreground heartbeat stretches 3x (90s)");
        checkEq(30_000L,
                ColgramForegroundService.computeAdaptiveHeartbeatDelayMs(
                        30_000L, 1, true, true, true, true),
                "Active broadcast heartbeat stays unthrottled");

        // 5. BotSync metered LTE full-pack sticker background pull gating
        checkEq(4, ColgramBotSync.computeMaxEagerBotStickers(true, false, true, false),
                "Metered cellular SmartSaver caps eager custom emoji stickers at 4");
        checkEq(6, ColgramBotSync.computeMaxEagerBotStickers(false, false, true, false),
                "Metered cellular SmartSaver caps eager regular stickers at 6");
        checkEq(0, ColgramBotSync.computeMaxEagerBotStickers(false, false, true, true),
                "Metered cellular StrictSaver skips eager sticker downloads");
        checkEq(16, ColgramBotSync.computeMaxEagerBotStickers(true, true, true, false),
                "Wi-Fi keeps full 16 eager custom emoji stickers");
        check(ColgramBotSync.shouldDeferBotStickerBackgroundPull(false, true, false),
                "Metered cellular SmartSaver defers full-pack background sticker pulls");
        check(!ColgramBotSync.shouldDeferBotStickerBackgroundPull(true, true, false),
                "Unmetered Wi-Fi cool allows deferred sticker pull");
        check(ColgramBotSync.shouldDeferBotStickerBackgroundPull(true, false, true),
                "Throttled background work defers sticker pull even on Wi-Fi");
    }
}
