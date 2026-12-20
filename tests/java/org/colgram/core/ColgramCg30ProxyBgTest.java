package org.colgram.core;

import android.content.SharedPreferences;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure-JVM verification suite for CG30 Proxy Discovery, Watchdog, Traffic & Background Power fixes:
 *  1. Mode A bypass-first protocol probe preference (both SOCKS5 type=0 & MTProto type=1),
 *     grace drain (+6s), and short 60-90s backoff on 0-result scans.
 *  2. Cold-start 8s sweep deferral, monotonic tgUpdatingSinceElapsedMs watchdog (40s soft / 75s hard),
 *     and connected-socket wake reaping protection (no 45s idle reap when connected).
 *  3. Unconditional lastSourceFetchAttemptAt exponential backoff (2m -> 5m -> 15m -> 30m cellular),
 *     strict-L3 harvest backoff (15s -> 60s -> 3m -> 10m, 3 feeds, 20 relays), cellular sweep/check
 *     caps (32 sweep / 15 TCP / 10 guest), auto guest-probe suppression, periodic sweep pause,
 *     and >=1000ms ProxyListActivity-gated postSweepProgress debounce.
 *  4. Background power hygiene: ColgramSecurityDefender NEVER overrides alwaysBackgroundEnabled
 *     and never probes L3 in background; ColgramForegroundService 600s screen-off heartbeat &
 *     >=60m non-Doze-breaking human keepalive with <=1500ms wakelock; ColgramBootJobService 60m
 *     unmetered proxy job & 24h defender job; DEFAULT_STORAGE_HARD_CAP_MB == 1536 + 30m cellular grace.
 */
public final class ColgramCg30ProxyBgTest {

    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("ColgramCg30ProxyBgTest failed [" + checks + "]: " + msg);
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            testModeABypassFirstAndGraceDrain();
            testColdStartDeferralUpdatingWatchdogAndWakeReaping();
            testSourceFetchBackoffL3CapsAndUiDebounce();
            testDefenderRespectsUserBackgroundToggleAndSkipsBgL3();
            testForegroundServiceAndBootJobPowerPolicies();
            testStorageHardCap1536AndCellularGrace();
            System.out.println("ColgramCg30ProxyBgTest PASSED (" + checks + " checks)");
        } finally {
            ColgramProxyManager.resetUpdatingWatchdogForTest();
            ColgramProxyManager.resetSourceFetchBackoffForTest();
            ColgramDpiBypass.setCellularNetwork(false);
            ColgramConfig.resetForTest();
            ColgramShieldConfig.resetForTest();
        }
    }

    private static void testModeABypassFirstAndGraceDrain() throws Exception {
        ColgramProxyManager.ProxyItem mt = new ColgramProxyManager.ProxyItem("198.51.100.10", 443, "ee0011223344", 1);
        mt.reachability = ColgramProxyManager.ProxyItem.Reachability.DIRECT;
        ColgramProxyManager.ProxyItem socks = new ColgramProxyManager.ProxyItem("198.51.100.11", 1080, "", 0);
        socks.reachability = ColgramProxyManager.ProxyItem.Reachability.DIRECT;
        ColgramProxyManager.ProxyItem ws = new ColgramProxyManager.ProxyItem("kws2.web.telegram.org", 443, "", 2);
        ColgramProxyManager.ProxyItem loopback = new ColgramProxyManager.ProxyItem("127.0.0.1", 9876, "", 0);

        long epoch = 777_001L;
        // Mode A: when local DPI bypass is bound & no third-party VPN, BOTH MTProto & SOCKS5 prefer bypass immediately.
        check(ColgramProxyManager.shouldPreferBypassForProtocolProbe(mt, epoch, true),
                "Mode A localBypassReady=true must prefer bypass directly for DIRECT MTProto");
        check(ColgramProxyManager.shouldPreferBypassForProtocolProbe(socks, epoch, true),
                "Mode A localBypassReady=true must prefer bypass directly for DIRECT SOCKS5");
        check(!ColgramProxyManager.shouldPreferBypassForProtocolProbe(ws, epoch, true),
                "WebSocket type=2 must NOT prefer proxy-hop local bypass");
        check(!ColgramProxyManager.shouldPreferBypassForProtocolProbe(loopback, epoch, true),
                "Loopback endpoint must NOT prefer local bypass");

        // When localBypassReady=false, direct failure feedback applies to BOTH MTProto (1) and SOCKS5 (0).
        check(!ColgramProxyManager.shouldPreferBypassForProtocolProbe(mt, epoch, false),
                "Fresh epoch without localBypassReady should start direct-first for MTProto");
        check(!ColgramProxyManager.shouldPreferBypassForProtocolProbe(socks, epoch, false),
                "Fresh epoch without localBypassReady should start direct-first for SOCKS5");
        ColgramProxyManager.recordDirectMtprotoProbeOutcome(epoch, true, false, false, false);
        check(ColgramProxyManager.shouldPreferBypassForProtocolProbe(mt, epoch, false),
                "Direct failure must switch MTProto to bypass-first on same epoch");
        check(ColgramProxyManager.shouldPreferBypassForProtocolProbe(socks, epoch, false),
                "Direct failure must also switch SOCKS5 to bypass-first on same epoch");
        check(!ColgramProxyManager.shouldPreferBypassForProtocolProbe(socks, epoch + 1L, false),
                "Epoch transition must reset bypass-first failure latch");
        ColgramProxyManager.recordDirectMtprotoProbeOutcome(epoch, true, false, true, false);
        check(!ColgramProxyManager.shouldPreferBypassForProtocolProbe(mt, epoch, false),
                "Direct success must clear bypass-first failure latch");

        // ColgramGuestProxyProbe pure helper
        check(ColgramGuestProxyProbe.shouldPreferLocalBypass(true, true),
                "Guest probe uses bypass directly when callerPreferBypass && bypassEligible");
        check(!ColgramGuestProxyProbe.shouldPreferLocalBypass(false, true),
                "Guest probe keeps direct-first when callerPreferBypass=false");
        check(!ColgramGuestProxyProbe.shouldPreferLocalBypass(true, false),
                "Guest probe never uses bypass when bypassEligible=false (e.g. external VPN)");

        // FAST_NATIVE_PARALLEL capped to 4 matching tgnet's 4 physical check connections
        Field fastPar = ColgramProxyManager.class.getDeclaredField("FAST_NATIVE_PARALLEL");
        fastPar.setAccessible(true);
        check(fastPar.getInt(null) == 4, "FAST_NATIVE_PARALLEL must be 4, got " + fastPar.getInt(null));

        // Bounded +6s grace drain when deadline expires with guestInFlight > 0 and 0 proxies found
        check(ColgramProxyManager.shouldExtendBackgroundGraceDrain(24_000L, 24_000L, false, 2, 0),
                "Must grant grace drain when deadline hit, guestInFlight > 0, and 0 selectable proxies");
        check(!ColgramProxyManager.shouldExtendBackgroundGraceDrain(30_000L, 30_000L, true, 2, 0),
                "Grace drain must be granted at most ONCE");
        check(!ColgramProxyManager.shouldExtendBackgroundGraceDrain(24_000L, 24_000L, false, 0, 0),
                "Must NOT extend grace drain when no guest probes are in flight");
        check(!ColgramProxyManager.shouldExtendBackgroundGraceDrain(24_000L, 24_000L, false, 2, 1),
                "Must NOT extend grace drain when >=1 selectable proxy already exists");
        check(!ColgramProxyManager.shouldExtendBackgroundGraceDrain(20_000L, 24_000L, false, 2, 0),
                "Must NOT extend before deadline");

        // 0-result cooldown escalates exponentially 60s -> 180s -> 600s -> 1800s cap
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(false, 0, 0) == 60_000L,
                "0-result streak=0 Wi-Fi scan backoff must be 60s");
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(true, 0, 0) == 60_000L,
                "0-result streak=0 cellular scan backoff must be 60s");
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(false, 0, 1) == 180_000L,
                "0-result streak=1 backoff must be 180s");
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(true, 0, 2) == 600_000L,
                "0-result streak=2 backoff must be 600s");
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(true, 0, 3) == 1_800_000L,
                "0-result streak>=3 backoff must cap at 1800s");
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(false, 3) == 10L * 60_000L,
                "Non-empty Wi-Fi cooldown remains 10m");
        check(ColgramProxyManager.computeAutoCatalogCooldownMs(true, 3) == 20L * 60_000L,
                "Non-empty cellular cooldown remains 20m");
    }

    private static void testColdStartDeferralUpdatingWatchdogAndWakeReaping() {
        // Cold-start 8s grace deferral
        check(ColgramProxyManager.shouldDeferColdStartSweep(false, 1_000L, 2_500L),
                "Cold-start sweep must defer while disconnected within 8s grace");
        check(!ColgramProxyManager.shouldDeferColdStartSweep(true, 1_000L, 2_500L),
                "Cold-start sweep may run as soon as Telegram connects");
        check(!ColgramProxyManager.shouldDeferColdStartSweep(false, 1_000L, 9_000L),
                "Cold-start sweep unblocks once >=8s grace has elapsed");

        // Monotonic TG_STATE_UPDATING watchdog (state == 5)
        ColgramProxyManager.resetUpdatingWatchdogForTest();
        final int STATE_CONNECTED = 3;
        final int STATE_UPDATING = 5;

        check(ColgramProxyManager.evaluateUpdatingWatchdog(STATE_UPDATING, 10_000L)
                        == ColgramProxyManager.UPDATING_WATCHDOG_NONE,
                "Entering TG_STATE_UPDATING starts monotonic timer without firing immediately");
        check(ColgramProxyManager.getTgUpdatingSinceElapsedMsForTest() == 10_000L,
                "tgUpdatingSinceElapsedMs recorded on entry");
        check(ColgramProxyManager.evaluateUpdatingWatchdog(STATE_UPDATING, 49_999L)
                        == ColgramProxyManager.UPDATING_WATCHDOG_NONE,
                "Under 40s continuous Updating must not fire soft recovery");
        check(ColgramProxyManager.evaluateUpdatingWatchdog(STATE_UPDATING, 50_000L)
                        == ColgramProxyManager.UPDATING_WATCHDOG_SOFT_RECOVER,
                "At >=40s continuous Updating must trigger soft recovery even if Push pings flow");
        check(ColgramProxyManager.evaluateUpdatingWatchdog(STATE_UPDATING, 65_000L)
                        == ColgramProxyManager.UPDATING_WATCHDOG_NONE,
                "Soft recovery fires once between 40s and 75s without spamming");
        check(ColgramProxyManager.evaluateUpdatingWatchdog(STATE_UPDATING, 85_000L)
                        == ColgramProxyManager.UPDATING_WATCHDOG_HARD_REFRESH,
                "At >=75s continuous Updating must trigger refreshBypassAfterLocalStall()");
        check(ColgramProxyManager.evaluateUpdatingWatchdog(STATE_CONNECTED, 86_000L)
                        == ColgramProxyManager.UPDATING_WATCHDOG_NONE,
                "Transitioning to CONNECTED resets Updating watchdog");
        check(ColgramProxyManager.getTgUpdatingSinceElapsedMsForTest() == 0L,
                "tgUpdatingSinceElapsedMs must reset to 0 when leaving TG_STATE_UPDATING");

        // Healthy connected sockets must NEVER be idle-reaped on wake/foreground
        check(ColgramProxyManager.computeWakeIdleReapThresholdMs(true, 60_000L) == 0L,
                "Connected sessions must have 0L idle reap threshold (stalled-only reap)");
        check(ColgramProxyManager.computeWakeIdleReapThresholdMs(false, 60_000L) >= 180_000L,
                "Disconnected wake idle reap threshold must be >= 180s");
    }

    private static void testSourceFetchBackoffL3CapsAndUiDebounce() throws Exception {
        ColgramProxyManager.resetSourceFetchBackoffForTest();
        // Existing CG26 contract preserved: shouldStampLastSourceFetchAt(0) remains false
        check(!ColgramProxyManager.shouldStampLastSourceFetchAt(0),
                "shouldStampLastSourceFetchAt(0) remains false for successful-fetch tracking");
        check(ColgramProxyManager.shouldStampLastSourceFetchAt(1),
                "shouldStampLastSourceFetchAt(1) remains true");

        // Unconditional lastSourceFetchAttemptAt + cellular exponential backoff 2m -> 5m -> 15m -> 30m
        ColgramProxyManager.recordSourceFetchAttemptOutcomeForTest(0, 100_000L);
        check(ColgramProxyManager.getLastSourceFetchAttemptAtForTest() == 100_000L,
                "0-available fetch MUST still stamp lastSourceFetchAttemptAt unconditionally");
        check(ColgramProxyManager.getConsecutiveEmptySourceFetchesForTest() == 1,
                "emptyStreak increments to 1 on 0-available fetch");
        check(ColgramProxyManager.computeEmptySourceFetchBackoffMs(1, true) == 2L * 60_000L,
                "Cellular empty streak 1 -> 2m backoff");
        check(ColgramProxyManager.computeEmptySourceFetchBackoffMs(2, true) == 5L * 60_000L,
                "Cellular empty streak 2 -> 5m backoff");
        check(ColgramProxyManager.computeEmptySourceFetchBackoffMs(3, true) == 15L * 60_000L,
                "Cellular empty streak 3 -> 15m backoff");
        check(ColgramProxyManager.computeEmptySourceFetchBackoffMs(4, true) == 30L * 60_000L,
                "Cellular empty streak >=4 -> 30m cap");
        check(ColgramProxyManager.isSourceFetchAttemptRateLimited(100_000L, 100_000L + 90_000L, 1, true, false),
                "Background cellular fetch must be rate-limited within 2m backoff");
        check(!ColgramProxyManager.isSourceFetchAttemptRateLimited(100_000L, 100_000L + 120_000L, 1, true, false),
                "Background cellular fetch unblocks after 2m backoff elapses");
        check(!ColgramProxyManager.isSourceFetchAttemptRateLimited(100_000L, 100_000L + 10_000L, 4, true, true),
                "Explicit foreground/manual fetch bypasses empty-streak backoff");
        ColgramProxyManager.recordSourceFetchAttemptOutcomeForTest(2, 250_000L);
        check(ColgramProxyManager.getConsecutiveEmptySourceFetchesForTest() == 0,
                "Successful feed fetch resets emptyStreak to 0");

        // CG47: Strict-L3 relay harvest backoff: 30s -> 60s -> 180s -> 600s cap + 3 feeds + 20 relays/pass
        Field streakField = ColgramProxyManager.class.getDeclaredField("l3ZeroRelayStreak");
        streakField.setAccessible(true);
        int prevStreak = streakField.getInt(null);
        try {
            streakField.setInt(null, 0);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 30_000L, "L3 streak=0 -> 30s");
            streakField.setInt(null, 1);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 60_000L, "L3 streak=1 -> 60s");
            streakField.setInt(null, 2);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 180_000L, "L3 streak=2 -> 180s");
            streakField.setInt(null, 3);
            check(ColgramProxyManager.l3RelayRefreshCooldownMs() == 600_000L, "L3 streak>=3 -> 600s cap");
        } finally {
            streakField.setInt(null, prevStreak);
        }
        check(ColgramProxyManager.MAX_L3_HARVEST_FEEDS_PER_PASS == 3, "L3 harvest capped to 3 feeds/pass");
        check(ColgramProxyManager.MAX_L3_HARVEST_RELAYS_PER_PASS == 20, "L3 harvest capped to 20 relays/pass");

        // Cellular sweep / background check caps & guest probe spawn gating
        check(ColgramProxyManager.maxSweepCandidates(true, false) == 32,
                "Cellular sweepFast must cap at 32 candidates");
        check(ColgramProxyManager.backgroundTcpCheckLimit(true, false) == 15,
                "Cellular passive runBackgroundProxyCheck TCP cap must be 15");
        check(ColgramProxyManager.backgroundGuestCheckLimit(true, false) == 10,
                "Cellular passive runBackgroundProxyCheck guest cap must be 10");
        check(!ColgramProxyManager.shouldAllowAutoGuestProbeSpawn(false, false, false, false, true, true),
                "Never auto-spawn :colgram_proxy_probe when local bypass is bound+connected and !autoProxy && !manual && !strictL3");
        check(ColgramProxyManager.shouldAllowAutoGuestProbeSpawn(true, false, false, false, true, true),
                "Manual scan may spawn :colgram_proxy_probe");
        check(ColgramProxyManager.shouldAllowAutoGuestProbeSpawn(false, false, true, false, true, true),
                "autoProxyEnabled=true may spawn :colgram_proxy_probe");
        check(ColgramProxyManager.shouldAllowAutoGuestProbeSpawn(false, false, false, true, true, true),
                "strictL3 may spawn :colgram_proxy_probe");

        // Periodic sweep pauses when local DPI is working and ProxyListActivity is not visible
        check(!ColgramProxyManager.shouldRunPeriodicSweep(true, false, true, true, false, false, false),
                "Periodic 5m sweep must pause when local DPI is healthy and ProxyListActivity is hidden");
        check(ColgramProxyManager.shouldRunPeriodicSweep(true, false, true, true, true, false, false),
                "Periodic sweep runs when ProxyListActivity is visible");

        // postSweepProgress debounce >= 1000ms and ProxyListActivity visibility gate
        check(!ColgramProxyManager.shouldPostSweepProgress(false, 10_000L, 0L),
                "postSweepProgress must skip when ProxyListActivity is not visible");
        check(ColgramProxyManager.shouldPostSweepProgress(true, 10_000L, 0L),
                "postSweepProgress fires first update when visible");
        check(!ColgramProxyManager.shouldPostSweepProgress(true, 10_999L, 10_000L),
                "postSweepProgress must debounce updates < 1000ms apart");
        check(ColgramProxyManager.shouldPostSweepProgress(true, 11_000L, 10_000L),
                "postSweepProgress allows update once >= 1000ms elapsed");
    }

    private static void testDefenderRespectsUserBackgroundToggleAndSkipsBgL3() {
        ColgramConfig.resetForTest();
        ColgramConfig.setDefenderEnabled(true);
        ColgramConfig.setDefenderAutoCloseEnabled(true);
        ColgramConfig.setAlwaysBackgroundEnabled(false);

        ColgramSecurityDefender.AuditReport report =
                ColgramSecurityDefender.runFullAuditAndHeal(null, "manual", true);
        check(!ColgramConfig.isAlwaysBackgroundEnabled(),
                "ColgramSecurityDefender MUST NEVER flip user's alwaysBackgroundEnabled=false back to true");

        ColgramSecurityPolicy.AuditFinding bgFinding = null;
        for (ColgramSecurityPolicy.AuditFinding f : report.findings) {
            if ("background_watchdog".equals(f.id)) {
                bgFinding = f;
                break;
            }
        }
        check(bgFinding != null, "Defender report must include background_watchdog finding");
        check(bgFinding.title != null && !bgFinding.title.contains("Фоновый страж 24/7 отключён"),
                "User turning OFF alwaysBackgroundEnabled must NOT be reported as a missing-24/7 warning");

        // L3 SYN probe suppression in background/idle
        check(!ColgramSecurityDefender.shouldProbeL3InDefender(true, true, false, false, "scheduled-bg"),
                "Defender must never probe/reset L3 when backgrounded");
        check(!ColgramSecurityDefender.shouldProbeL3InDefender(true, true, true, false, "periodic-bg"),
                "Defender must never probe/reset L3 on background trigger");
        check(!ColgramSecurityDefender.shouldProbeL3InDefender(true, true, true, false, "auto-startup"),
                "Defender must never probe/reset L3 on auto-startup trigger");
        check(!ColgramSecurityDefender.shouldProbeL3InDefender(true, true, true, true, "manual"),
                "Defender must never probe/reset L3 when power-throttled");
        check(ColgramSecurityDefender.shouldProbeL3InDefender(true, true, true, false, "manual"),
                "Defender may re-probe L3 on explicit foreground manual audit");
    }

    private static void testForegroundServiceAndBootJobPowerPolicies() throws Exception {
        check(ColgramForegroundService.SCREEN_OFF_HEARTBEAT_MS == 600_000L,
                "Screen-off heartbeat must be stretched to 600s");
        check(ColgramForegroundService.computeDozeKeepaliveIntervalMs(false) >= 60L * 60L * 1000L,
                "Non-bot human Doze keepalive interval must be >= 60 min");
        check(!ColgramForegroundService.shouldAllowWhileIdleDozeAlarm(false),
                "Non-bot accounts must NOT use Doze-breaking setAndAllowWhileIdle");
        check(ColgramForegroundService.shouldAllowWhileIdleDozeAlarm(true),
                "Bot accounts retain setAndAllowWhileIdle keepalive");
        check(ColgramForegroundService.shouldSkipDozeWakeForPower(false, true, true, 0L),
                "Human Doze pulse must skip under battery saver / throttling");
        check(ColgramForegroundService.shouldSkipDozeWakeForPower(false, false, false, 30L * 60L * 1000L),
                "Human Doze pulse must skip when screen off >= 30m");
        check(!ColgramForegroundService.shouldSkipDozeWakeForPower(false, false, false, 10L * 60L * 1000L),
                "Human Doze pulse allowed when screen off < 30m and not throttled");
        check(!ColgramForegroundService.shouldSkipDozeWakeForPower(true, true, false, 60L * 60L * 1000L),
                "Bot accounts are not skipped by human screen-off gate");

        Field wlEff = ColgramForegroundService.class.getDeclaredField("DOZE_WAKELOCK_EFFECTIVE_MS");
        wlEff.setAccessible(true);
        check(wlEff.getLong(null) <= 1_500L,
                "DOZE_WAKELOCK_EFFECTIVE_MS must be capped <= 1500ms, got " + wlEff.getLong(null));

        check(ColgramBootJobService.PROXY_REFRESH_INTERVAL_MS >= 60L * 60L * 1000L,
                "PROXY_REFRESH_INTERVAL_MS must be >= 60 min");
        check(ColgramBootJobService.DEFENDER_HEAL_INTERVAL_MS >= 24L * 60L * 60L * 1000L,
                "DEFENDER_HEAL_INTERVAL_MS must be >= 24h");
        check(!ColgramBootJobService.shouldAllowMeteredProxyRefreshJob(false, false, false),
                "Metered LTE proxy refresh job must be skipped unless autoProxy || strictL3 || hasBots");
        check(ColgramBootJobService.shouldAllowMeteredProxyRefreshJob(true, false, false),
                "autoProxyEnabled=true allows metered proxy refresh job");
        check(ColgramBootJobService.shouldAllowMeteredProxyRefreshJob(false, true, false),
                "strictL3 allows metered proxy refresh job");
    }

    private static SharedPreferences createMapPrefs(final Map<String, Object> backing) {
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("contains".equals(name)) return backing.containsKey(args[0]);
                    if ("getInt".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof Integer ? v : args[1];
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof Boolean ? v : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof Long ? v : args[1];
                    }
                    if ("getString".equals(name)) {
                        Object v = backing.get(args[0]);
                        return v instanceof String ? v : args[1];
                    }
                    if ("edit".equals(name)) {
                        final Map<String, Object> staged = new HashMap<>();
                        return Proxy.newProxyInstance(
                                SharedPreferences.Editor.class.getClassLoader(),
                                new Class<?>[]{SharedPreferences.Editor.class},
                                (ep, em, eargs) -> {
                                    String en = em.getName();
                                    if (en.startsWith("put") && eargs != null && eargs.length == 2) {
                                        staged.put((String) eargs[0], eargs[1]);
                                        return ep;
                                    }
                                    if ("apply".equals(en)) {
                                        backing.putAll(staged);
                                        return null;
                                    }
                                    if ("commit".equals(en)) {
                                        backing.putAll(staged);
                                        return true;
                                    }
                                    return ep;
                                });
                    }
                    return null;
                });
    }

    private static void testStorageHardCap1536AndCellularGrace() {
        ColgramConfig.resetForTest();
        ColgramShieldConfig.resetForTest();

        check(ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB == 1536,
                "DEFAULT_STORAGE_HARD_CAP_MB must be 1536 MB, got " + ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB);
        check(ColgramShieldConfig.getStorageHardCapMb() == 1536,
                "Fresh default storageHardCapMb must be 1536 MB");
        check(ColgramShieldConfig.getStorageHardCapBytes() == 1536L * 1024L * 1024L,
                "Fresh default storageHardCapBytes must be 1536 MiB");

        // Legacy CG20 512 MB default migrates cleanly once to 1536 MB
        Map<String, Object> legacy512 = new HashMap<>();
        legacy512.put("colgram_shield_singular_v5_migrated", true);
        legacy512.put("colgram_shield_singular_v6_migrated", true);
        legacy512.put("storage_cap_enabled", true);
        legacy512.put("storage_hard_cap_mb", 512);
        ColgramShieldConfig.initForTest(createMapPrefs(legacy512));
        check(ColgramShieldConfig.getStorageHardCapMb() == 1536,
                "Legacy 512 MB default must migrate once to 1536 MB, got " + ColgramShieldConfig.getStorageHardCapMb());

        // Custom user cap (e.g. 768 MB) is preserved across CG30 migration
        ColgramShieldConfig.resetForTest();
        Map<String, Object> custom768 = new HashMap<>();
        custom768.put("colgram_shield_singular_v5_migrated", true);
        custom768.put("colgram_shield_singular_v6_migrated", true);
        custom768.put("storage_cap_enabled", true);
        custom768.put("storage_hard_cap_mb", 768);
        ColgramShieldConfig.initForTest(createMapPrefs(custom768));
        check(ColgramShieldConfig.getStorageHardCapMb() == 768,
                "Explicit custom cap (768 MB) must be preserved, got " + ColgramShieldConfig.getStorageHardCapMb());

        // Cellular 30-min young file grace vs 5-min Wi-Fi grace
        check(ColgramStorageCapEnforcer.YOUNG_FILE_GRACE_MS == 5L * 60L * 1000L,
                "Base Wi-Fi YOUNG_FILE_GRACE_MS remains 5 min");
        check(ColgramStorageCapEnforcer.CELLULAR_YOUNG_FILE_GRACE_MS == 30L * 60L * 1000L,
                "CELLULAR_YOUNG_FILE_GRACE_MS must be 30 min");
        check(ColgramStorageCapEnforcer.effectiveYoungFileGraceMs(true) == 30L * 60L * 1000L,
                "Cellular effectiveYoungFileGraceMs must be 30 min");
        check(ColgramStorageCapEnforcer.effectiveYoungFileGraceMs(false) == 5L * 60L * 1000L,
                "Wi-Fi effectiveYoungFileGraceMs must be 5 min");
    }
}
