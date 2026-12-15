"""CG44 Engineer 2 contract tests:
Unified Smart Thermal/Battery/Traffic Optimizer (ColgramPowerGuard, ColgramOptimizer,
ColgramTrafficSaver, ColgramShieldConfig) + radio/DNS/VPN/ForegroundService/BotSync savings
+ strict pure-LF EOL purity.
"""
from __future__ import annotations

import os
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TESTS_JAVA = ROOT / "tests" / "java" / "org" / "colgram" / "core"
SCRIPTS = ROOT / "scripts"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _extract_method(source: str, signature: str) -> str:
    start = source.index(signature)
    open_brace = source.index("{", start)
    depth = 0
    for i in range(open_brace, len(source)):
        if source[i] == "{":
            depth += 1
        elif source[i] == "}":
            depth -= 1
            if depth == 0:
                return source[start:i + 1]
    raise AssertionError(f"Unclosed block for {signature}")


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {path.name}: crlf={crlf} lf_only={lf_only}")
    if expect_crlf and os.name == "nt":
        tc.assertGreater(crlf, 0, f"{path.name} must use CRLF on Windows")
        tc.assertEqual(0, lf_only, f"{path.name} must not have bare LF on Windows")
    elif not expect_crlf:
        tc.assertEqual(0, crlf, f"{path.name} must be pure LF (0 CR)")


class Cg44OptimizerTrafficContractsTest(unittest.TestCase):
    def test_pure_lf_eol_on_all_locked_and_new_files(self) -> None:
        pure_lf_files = [
            CORE / "ColgramPowerGuard.java",
            CORE / "ColgramOptimizer.java",
            CORE / "ColgramTrafficSaver.java",
            CORE / "ColgramShieldConfig.java",
            CORE / "ColgramWarpTunnel.java",
            CORE / "ColgramLocalDnsProxy.java",
            CORE / "ColgramMasqueVpnService.java",
            CORE / "ColgramForegroundService.java",
            CORE / "ColgramBotSync.java",
            TESTS_JAVA / "ColgramCg44OptimizerTrafficTest.java",
            TESTS_JAVA / "ColgramCg36BypassMediaTest.java",
            SCRIPTS / "test_cg44_optimizer_traffic_contracts.py",
        ]
        for path in pure_lf_files:
            self.assertTrue(path.is_file(), f"Missing file: {path}")
            _assert_uniform_eol(self, path, expect_crlf=False)

    def test_power_guard_and_optimizer_unified_governor_contracts(self) -> None:
        pg = _read(CORE / "ColgramPowerGuard.java")
        for sym in (
            "public static final int THERMAL_COOL = 0;",
            "public static final int THERMAL_WARM = 1;",
            "public static final int THERMAL_HOT = 2;",
            "public static int getThermalLevel(Context context)",
            "public static boolean isWarmOrHotThermal(Context context)",
        ):
            self.assertIn(sym, pg, f"ColgramPowerGuard missing {sym}")
        st = _extract_method(pg, "public static boolean shouldThrottle(Context context)")
        self.assertIn("isPowerSaveMode(context)", st)
        self.assertIn("isThermalThrottled(context)", st)
        self.assertIn("isDeviceIdle(context)", st)
        self.assertLess(st.index("isThermalThrottled(context)"), st.index("if (cachedCharging)"))
        self.assertLess(st.index("isDeviceIdle(context)"), st.index("if (cachedCharging)"))

        opt = _read(CORE / "ColgramOptimizer.java")
        for sym in (
            "public static final int ECO_OFF = 0;",
            "public static final int ECO_SMART = 1;",
            "public static final int ECO_ULTRA = 2;",
            "public static void init(Context context)",
            "public static int getEcoMode()",
            "public static int getEcoMode(Context context)",
            "public static void setEcoMode(Context context, int mode)",
            "public static boolean shouldThrottleBackgroundWork(Context ctx)",
            "public static boolean shouldUseLowPowerUiMotion(Context ctx)",
            "public static long getUiMotionFrameIntervalMs(Context ctx)",
            "public static boolean shouldKeepBackgroundNetwork(Context ctx, boolean hasBots, boolean activeBroadcast)",
            "public static void scheduleAfterStartup(Runnable task)",
            "ColgramTrafficSaver.syncModeFromOptimizer(",
        ):
            self.assertIn(sym, opt, f"ColgramOptimizer missing {sym}")

    def test_traffic_saver_split_brain_gif_fix_and_antidelete_contracts(self) -> None:
        ts = _read(CORE / "ColgramTrafficSaver.java")
        for sym in (
            "public static final long SMART_MAX_GIF_BYTES = 512L * 1024L;",
            "public static final long SMART_MAX_GIF_MOBILE_BYTES = 256L * 1024L;",
            "public static final long SMART_MAX_CHANNEL_VIDEO_MOBILE_BYTES = 1_536_000L;",
            "public static final long ANTI_DELETE_MAX_VIDEO_BYTES = 20L * 1024L * 1024L;",
            "public static boolean isSmartOrUltraSaverActive()",
            "public static boolean isSmartOrUltraSaverActive(Context ctx)",
            "public static boolean isStrictDataSaverActive()",
            "ColgramOptimizer.syncEcoModeFromTrafficSaver(",
        ):
            self.assertIn(sym, ts, f"ColgramTrafficSaver missing {sym}")

        auto_dl = _extract_method(
            ts,
            "public static boolean shouldBlockAutoDownload(int mediaType, long sizeBytes,\n"
            "                                                  boolean isWifi, boolean isForeground,\n"
            "                                                  boolean isPmOrSmallChat,",
        )
        self.assertIn("SMART_MAX_GIF_BYTES", auto_dl)
        self.assertIn("SMART_MAX_GIF_MOBILE_BYTES", auto_dl)
        self.assertNotIn(": (1024L * 1024L)", auto_dl)

        boost_fn = _extract_method(ts, "public static boolean shouldSuppressSpeedBoost(")
        self.assertIn("!isWifi && isLowPriority", boost_fn)

        sc = _read(CORE / "ColgramShieldConfig.java")
        self.assertIn("private static volatile boolean dataSaverModeEnabled = false;", sc)
        self.assertIn("public static boolean isSmartOrStrictDataSaverActive()", sc)

    def test_radio_dns_masque_fgs_and_botsync_savings_contracts(self) -> None:
        wt = _read(CORE / "ColgramWarpTunnel.java")
        for sym in (
            "PersistentKeepalive = 25",
            "computeAdaptiveKeepaliveSec(",
            "computeCounterPollIntervalMs(",
            "WG_HEALTH_POLL_IDLE_WARM_MS = 45_000L;",
        ):
            self.assertIn(sym, wt, f"ColgramWarpTunnel missing {sym}")

        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        m = re.search(r"PREWARM_DOMAINS\s*=\s*\{([^}]*)\};", dns, re.S)
        self.assertIsNotNone(m, "PREWARM_DOMAINS array missing")
        domains = re.findall(r'"([^"]+)"', m.group(1))
        self.assertLessEqual(len(domains), 5, f"PREWARM_DOMAINS must be <= 5, got {domains}")
        for third_party in ("youtube", "discord", "twitch", "roblox", "steam", "instagram"):
            self.assertFalse(any(third_party in d for d in domains), f"Unexpected prewarm host for {third_party}: {domains}")
        self.assertIn("shouldSkipPopRttProbe(", dns)
        self.assertIn("ColgramTrafficSaver.isSmartOrUltraSaverActive(", dns)

        masque = _read(CORE / "ColgramMasqueVpnService.java")
        for sym in (
            "ACTIVE_HEARTBEAT_INTERVAL_MS = 20_000L;",
            "DOZE_HEARTBEAT_INTERVAL_MS = 25_000L;",
            "IDLE_DOZE_HEARTBEAT_INTERVAL_MS = 50_000L;",
            "lastHeartbeatZeroTrafficDelta",
        ):
            self.assertIn(sym, masque, f"ColgramMasqueVpnService missing {sym}")

        fgs = _read(CORE / "ColgramForegroundService.java")
        for sym in (
            "private static final long DOZE_WAKELOCK_MS = 1_500L;",
            "computeAdaptiveHeartbeatDelayMs(",
            "ColgramOptimizer.shouldThrottleBackgroundWork(",
            "ColgramPowerGuard.isWarmOrHotThermal(",
        ):
            self.assertIn(sym, fgs, f"ColgramForegroundService missing {sym}")

        bs = _read(CORE / "ColgramBotSync.java")
        for sym in (
            "computeMaxEagerBotStickers(",
            "shouldDeferBotStickerBackgroundPull(",
            "ColgramTrafficSaver.isSmartOrUltraSaverActive(",
            "ColgramPowerGuard.intervalFactor(",
        ):
            self.assertIn(sym, bs, f"ColgramBotSync missing {sym}")


if __name__ == "__main__":
    unittest.main()
