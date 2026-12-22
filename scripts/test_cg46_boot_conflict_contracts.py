#!/usr/bin/env python3
"""CG46 Boot, Background Persistence, Internal Receiver Split & Stock-TG Isolation Contracts."""
from __future__ import annotations

import os
import pathlib
import unittest

REPO = pathlib.Path(__file__).resolve().parents[1]
CORE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
SINGBOX = REPO / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
WIREGUARD = REPO / "vendor" / "colgram-wireguard" / "src" / "main" / "java" / "com" / "wireguard" / "android" / "backend"
TEMPLATES = REPO / "scripts" / "templates"
JAVA_TESTS = REPO / "tests" / "java" / "org" / "colgram" / "core"

LF_FILES = (
    CORE / "ColgramForegroundService.java",
    CORE / "ColgramBootJobService.java",
    CORE / "ColgramBootReceiver.java",
    CORE / "ColgramInternalReceiver.java",
    CORE / "ColgramMasqueVpnService.java",
    SINGBOX / "ColgramVpnService.java",
    JAVA_TESTS / "ColgramCg46BootHardeningTest.java",
    pathlib.Path(__file__).resolve(),
)

CRLF_FILES = (
    TEMPLATES / "ColgramNotificationListenerService.java",
    TEMPLATES / "ColgramSettingsActivity.java",
    TEMPLATES / "ColgramNativeColemailerBridge.java",
)


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


class TestCg46BootConflictContracts(unittest.TestCase):

    def test_01_eols_strictly_preserved(self) -> None:
        for p in LF_FILES:
            self.assertTrue(p.is_file(), f"Missing LF file: {p}")
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), 0, f"{p.name} must be pure LF (0 CR)")
            self.assertGreater(raw.count(b"\n"), 0, f"{p.name} appears empty")

        for p in CRLF_FILES:
            self.assertTrue(p.is_file(), f"Missing CRLF template: {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf > 0 and bare_lf > 0, f"Mixed EOL in {p.name}: crlf={crlf}, bare_lf={bare_lf}")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{p.name} must be pure CRLF on Windows")
                self.assertEqual(bare_lf, 0, f"{p.name} must have 0 bare LF on Windows")

    def test_02_foreground_service_hardening(self) -> None:
        fgs = _read_norm(CORE / "ColgramForegroundService.java")
        for sym in (
            "setUncaughtExceptionHandler(",
            "private static final java.util.concurrent.atomic.AtomicLong startInFlightUntilMs =",
            "startInFlightUntilMs.compareAndSet(",
            "static boolean shouldBypassFgsCooldown(boolean inForeground)",
            "ColgramBootJobService.scheduleRecoveryJob(this, 4_000L);",
            "ColgramBootJobService.scheduleRecoveryJob(context, delayMs);",
            "ensureTelegramApplicationInitedOnMainThread(cachedAppContext, 0L);",
            "new Intent(app, ColgramInternalReceiver.class);",
            "computeDozeKeepaliveIntervalMs(hasBots, broadcastActive, powerThrottled, ecoUltra)",
            "fgsCooldownUntilMs = 0L;",
        ):
            self.assertIn(sym, fgs, f"ColgramForegroundService missing {sym}")

        # API 34+ branch must return false instead of falling through to untyped startForeground()
        tsf_idx = fgs.index("private boolean tryStartForegroundWithNotification(")
        tsf = fgs[tsf_idx : fgs.index("private Notification buildServiceNotification(", tsf_idx)]
        self.assertIn("Build.VERSION.SDK_INT >= 34", tsf)
        self.assertIn("return false;", tsf.split("catch (Throwable typed)")[1].split("}")[0])

        # onTaskRemoved must not schedule PendingIntent.getForegroundService alarm
        otr_idx = fgs.index("public void onTaskRemoved(Intent rootIntent)")
        otr = fgs[otr_idx : fgs.index("static final long BG_SCREEN_ON_HEARTBEAT_MS", otr_idx)]
        self.assertNotIn("getForegroundService(", otr)
        self.assertIn("ColgramBootJobService.scheduleRecoveryJob(", otr)

        # onCreate must call ensureForeground(-1) BEFORE creating workerThread
        oc_idx = fgs.index("public void onCreate()")
        oc = fgs[oc_idx : fgs.index("public void onTrimMemory(", oc_idx)]
        self.assertLess(oc.index("ensureForeground(-1);"), oc.index("ensureWorkerThread();"))

        # scheduleDozeKeepalive must not cancel on transient throttle / ECO_ULTRA
        sdk_idx = fgs.index("public static void scheduleDozeKeepalive(Context context)")
        sdk = fgs[sdk_idx : fgs.index("private static void finishDozeKeepalivePulse(", sdk_idx)]
        self.assertIn("shouldCancelDozeKeepalive(alwaysBg, hasBots, broadcastActive)", sdk)
        self.assertNotIn("if (!urgentBg && (ColgramPowerGuard.shouldThrottle", sdk)

    def test_03_boot_job_and_receiver_split(self) -> None:
        job = _read_norm(CORE / "ColgramBootJobService.java")
        for sym in (
            "ACTIVE_FINISH_GUARDS",
            "public static void scheduleRecoveryJob(Context context, long delayMs)",
            "static final int NO_EXEMPT_FALLBACK_JOB_ID = 8805;",
            "public static void scheduleNoExemptFallbackJob(Context context)",
            "shouldKeepProxyRefreshJob(allowMetered, ColgramConfig.isAlwaysBackgroundEnabled(), broadcastActive)",
            "shouldRestartFgsFromPeriodicJob(",
            "ColgramForegroundService.ensureTelegramApplicationInitedOnMainThread(app, 2_000L);",
            "isUserUnlocked(app)",
        ):
            self.assertIn(sym, job, f"ColgramBootJobService missing {sym}")

        br = _read_norm(CORE / "ColgramBootReceiver.java")
        self.assertIn("ACTION_USER_UNLOCKED", br)
        self.assertIn("ColgramBootJobService.isUserUnlocked(app)", br)
        self.assertNotIn("ACTION_ENABLE_BYPASS", br)
        self.assertNotIn("ACTION_DOZE_KEEPALIVE", br)
        self.assertNotIn("dispatchBroadcastTick(", br)

        ir = _read_norm(CORE / "ColgramInternalReceiver.java")
        for sym in (
            "ACTION_DOZE_KEEPALIVE",
            "ACTION_BROADCAST_TICK",
            "ACTION_ENABLE_BYPASS",
            "ColgramBootJobService.isUserUnlocked(app)",
        ):
            self.assertIn(sym, ir, f"ColgramInternalReceiver missing {sym}")

        bridge = _read_norm(TEMPLATES / "ColgramNativeColemailerBridge.java")
        self.assertIn("new Intent(ctx, ColgramInternalReceiver.class);", bridge)
        self.assertNotIn("new Intent(ctx, ColgramBootReceiver.class);", bridge)

    def test_04_vpn_and_settings_isolation(self) -> None:
        masque = _read_norm(CORE / "ColgramMasqueVpnService.java")
        for sym in (
            "VpnService.SERVICE_INTERFACE",
            "shouldRestoreFromAlwaysOn(",
            "return START_NOT_STICKY;",
            "ColgramConfig.isExcludeStockTelegramFromVpn()",
            'addDisallowedApplication(STOCK_TELEGRAM_PACKAGE)',
            "NameNotFoundException",
        ):
            self.assertIn(sym, masque, f"ColgramMasqueVpnService missing {sym}")
        self.assertNotIn("builder.addDisallowedApplication(getPackageName())", masque)

        for manifest_path in (
            REPO / "colgram-core" / "src" / "main" / "AndroidManifest.xml",
            REPO / "vendor" / "colgram-wireguard" / "src" / "main" / "AndroidManifest.xml",
        ):
            manifest = _read_norm(manifest_path)
            self.assertIn("android.net.VpnService.SUPPORTS_ALWAYS_ON", manifest, f"Missing SUPPORTS_ALWAYS_ON in {manifest_path}")
            self.assertIn('android:value="false"', manifest, f"SUPPORTS_ALWAYS_ON must be false in {manifest_path}")

        sing = _read_norm(SINGBOX / "ColgramVpnService.java")
        for sym in (
            "isUserUnlocked(this)",
            "closeActiveSystemDpiListenerViaCore();",
            "isExcludeStockTelegramFromVpn",
            'builder.addDisallowedApplication("org.telegram.messenger");',
            "NameNotFoundException",
        ):
            self.assertIn(sym, sing, f"ColgramVpnService missing {sym}")

        nls = _read_norm(TEMPLATES / "ColgramNotificationListenerService.java")
        self.assertIn("ColgramConfig.isFilterOtherTelegramAppsEnabled()", nls)
        self.assertIn("ColgramNotificationFilter.supportsPackage(pkg, filterOtherTg)", nls)
        self.assertIn("filterOtherTg))", nls)

        settings = _read_norm(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS",
            "com.hihonor.systemmanager",
            "com.realme.securitycenter",
            "com.oneplus.security",
            "excludeStockTgFromVpnRow",
            "filterOtherTgAppsRow",
            "isExcludeStockTelegramFromVpn()",
            "isFilterOtherTelegramAppsEnabled()",
            "if (batteryAutostartRow >= 0) listAdapter.notifyItemChanged(batteryAutostartRow);",
            "int networkAdvCount = 16;",
        ):
            self.assertIn(sym, settings, f"ColgramSettingsActivity missing {sym}")

    def test_05_cg643_no_passive_vpn_prepare_or_appops(self) -> None:
        runtime_files = (
            CORE / "ColgramProxyManager.java",
            CORE / "ColgramHookHandler.java",
            CORE / "ColgramWarpTunnel.java",
            CORE / "ColgramWarpMasqueTunnel.java",
            CORE / "ColgramMasqueVpnService.java",
            CORE / "ColgramCallSocksTunnel.java",
            CORE / "ColgramAiAgentTools.java",
            SINGBOX / "ColgramVpnService.java",
            SINGBOX / "ColgramPlatformInterface.java",
            WIREGUARD / "GoBackend.java",
        )
        for path in runtime_files:
            self.assertTrue(path.is_file(), f"Missing runtime file: {path}")
            src = _read_norm(path)
            self.assertNotIn("VpnService.prepare(", src, f"Forbidden passive VpnService.prepare( in {path.name}")
            if "unsafeCheckOpNoThrow" in src:
                self.assertNotIn("activate_vpn", src.lower(), f"Forbidden unsafeCheckOpNoThrow activate_vpn in {path.name}")
            self.assertNotIn("activate_vpn", src.lower(), f"Forbidden activate_vpn AppOps probe in {path.name}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
