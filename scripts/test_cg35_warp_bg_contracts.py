"""Contract tests for Colgram CG35 Final Stability Track (WARP/MASQUE + Android 12-15 background stability)."""
from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
CORE_MANIFEST = ROOT / "colgram-core/src/main/AndroidManifest.xml"
SINGBOX_VPN = ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"
WG_BACKEND = ROOT / "vendor/colgram-wireguard/src/main/java/com/wireguard/android/backend/GoBackend.java"
APPLY_PATCHES = ROOT / "scripts/apply-patches.py"
PROXY_WARP_UI = ROOT / "scripts/templates/ProxyListWarpControls.java.inc"
SETTINGS_UI = ROOT / "scripts/templates/ColgramSettingsActivity.java"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


def _extract_method(source: str, signature_prefix: str) -> str:
    idx = source.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace = source.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for pos in range(brace, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unbalanced braces for: {signature_prefix}")


class Cg35WarpBgStabilityContractsTest(unittest.TestCase):
    def test_android_12_to_15_fgs_and_vpn_service_guards(self):
        # 1. Manifest foregroundServiceType + specialUse subtype property + BIND_VPN_SERVICE
        manifest = _read(CORE_MANIFEST)
        self.assertIn("org.colgram.core.ColgramMasqueVpnService", manifest)
        self.assertIn('android:foregroundServiceType="specialUse"', manifest)
        self.assertIn("PROPERTY_SPECIAL_USE_FGS_SUBTYPE", manifest)
        self.assertIn("android.permission.BIND_VPN_SERVICE", manifest)

        ap = _read(APPLY_PATCHES)
        self.assertIn("org.colgram.singbox.ColgramVpnService", ap)
        self.assertIn("org.colgram.core.ColgramForegroundService", ap)
        self.assertGreaterEqual(ap.count('android:foregroundServiceType="specialUse"'), 2)
        self.assertGreaterEqual(ap.count("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"), 2)

        # 2. ColgramMasqueVpnService guards startForegroundService, onTimeout, onTaskRemoved, onRevoke
        masque = _read(CORE / "ColgramMasqueVpnService.java")
        self.assertIn("ForegroundServiceStartNotAllowedException", masque)
        self.assertIn("SecurityException", masque)
        self.assertIn("FOREGROUND_SERVICE_TYPE_SPECIAL_USE", masque)
        self.assertIn("public void onTimeout(int startId)", masque)
        self.assertIn("public void onTimeout(int startId, int fgsType)", masque)
        self.assertIn("public void onTaskRemoved(Intent rootIntent)", masque)
        self.assertIn("public void onRevoke()", masque)
        start_body = _extract_method(masque, "public static Intent start(Context context, String bind, String edge, String socks, ResultReceiver receiver)")
        self.assertIn("catch (RuntimeException", start_body)
        self.assertIn("isFgsStartRestricted(", start_body)

        # 3. ColgramVpnService guards ForegroundServiceStartNotAllowedException, onCreate, onTimeout, onTaskRemoved, onRevoke
        vpn = _read(SINGBOX_VPN)
        self.assertIn("ForegroundServiceStartNotAllowedException", vpn)
        self.assertIn("FGS_BG_RESTRICTED", vpn)
        self.assertIn("public void onCreate()", vpn)
        self.assertIn("public void onTimeout(int startId)", vpn)
        self.assertIn("public void onTimeout(int startId, int fgsType)", vpn)
        self.assertIn("public void onTaskRemoved(Intent rootIntent)", vpn)
        self.assertIn("public void onRevoke()", vpn)
        self.assertIn("FOREGROUND_SERVICE_TYPE_SPECIAL_USE", vpn)

        # 4. ColgramForegroundService has safe onDestroy notification cleanup + onTaskRemoved + API 31+ FGS guard
        fgs = _read(CORE / "ColgramForegroundService.java")
        self.assertIn("public void onTaskRemoved(Intent rootIntent)", fgs)
        on_destroy = _extract_method(fgs, "public void onDestroy()")
        self.assertIn("stopForeground(", on_destroy)
        self.assertIn("FOREGROUND_SERVICE_TYPE_SPECIAL_USE", fgs)
        self.assertIn("START_STICKY", fgs)

        # 5. WireGuard GoBackend VpnService implements safe onRevoke and catches RuntimeException on startService
        wg = _read(WG_BACKEND)
        self.assertIn("public void onRevoke()", wg)
        self.assertIn("catch (final RuntimeException e)", wg)

    def test_warp_multi_endpoint_doh_registration_keepalive_and_zero_crash_failover(self):
        warp = _read(CORE / "ColgramWarp.java")
        for subnet in ("162.159.192.", "162.159.193.", "162.159.195.", "162.159.198.", "188.114.96.", "188.114.97."):
            self.assertIn(subnet, warp, f"Missing WARP fallback subnet {subnet}")
        for port in ("2408", "500", "4500", "1701", "854", "859", "894", "908", "939", "987", "1074", "2371", "4198", "7156", "8854"):
            self.assertIn(port, warp, f"Missing WARP alternate port {port}")
        self.assertIn("isPlausibleCloudflareWarpIp(", warp)
        self.assertIn("buildMasqueEdgeCandidates(", warp)
        reg = _extract_method(warp, "public static synchronized void register(Context ctx)")
        self.assertIn("prepareBypassForRegistration()", reg)
        prep = _extract_method(warp, "private static void prepareBypassForRegistration()")
        self.assertIn("ColgramDpiBypass.startImmediately()", prep)
        self.assertIn('ColgramDohResolver.resolve("api.cloudflareclient.com")', prep)

        # MASQUE heartbeat clamped to 20-25s (never multiplied by intervalFactor above 65s TTL!)
        masque = _read(CORE / "ColgramMasqueVpnService.java")
        self.assertIn("ACTIVE_HEARTBEAT_INTERVAL_MS = 20_000L;", masque)
        self.assertIn("DOZE_HEARTBEAT_INTERVAL_MS = 25_000L;", masque)
        self.assertIn("computeHeartbeatIntervalMs(", masque)
        self.assertIn("selectEdgeForAttempt(", masque)
        self.assertIn("ACTION_PING", masque)
        self.assertNotIn("baseMs * factor", masque)

        # Zero-crash failover + network-change auto-recovery wired across tunnel, hook handler, and UI
        tunnel = _read(CORE / "ColgramWarpTunnel.java")
        self.assertIn("public static void engageBypassFailover(", tunnel)
        self.assertIn("public static void onForegroundOrWake(", tunnel)
        self.assertIn("public static void onNetworkAvailableForAutoRecovery(", tunnel)
        self.assertIn("systemResolvesToCloudflare(", tunnel)
        self.assertIn("PersistentKeepalive = 25", tunnel)

        masque_tunnel = _read(CORE / "ColgramWarpMasqueTunnel.java")
        self.assertIn("refreshHeartbeatIfActive(", masque_tunnel)
        self.assertIn("ColgramWarpTunnel.onBackgroundWarpDropped(", masque_tunnel)

        hh = _read(CORE / "ColgramHookHandler.java")
        self.assertIn("ColgramWarpTunnel.engageBypassFailover(", hh)
        can_restart = _extract_method(hh, "public static boolean canAutoRestartDpiBypass()")
        self.assertIn("!ColgramWarpTunnel.isUp()", can_restart)

        for ui_path in (PROXY_WARP_UI, SETTINGS_UI):
            ui_txt = _read(ui_path)
            self.assertIn("ColgramWarpTunnel.engageBypassFailover(", ui_txt)
            self.assertIn("ColgramWarpTunnel.isFailoverBypassActive()", ui_txt)

    def test_every_loopback_server_socket_sets_reuse_address_before_bind(self):
        bare_bound_re = re.compile(r"new\s+(?:java\.net\.)?ServerSocket\s*\(\s*[^)\s]")
        checked_files = 0
        for java_file in sorted(CORE.rglob("*.java")):
            text = _read(java_file)
            if "ServerSocket" not in text:
                continue
            checked_files += 1
            bad = bare_bound_re.findall(text)
            self.assertEqual(
                bad,
                [],
                f"{java_file.name} binds ServerSocket without setReuseAddress(true): {bad}",
            )
            if "new ServerSocket()" in text or "new java.net.ServerSocket()" in text:
                self.assertIn(
                    ".setReuseAddress(true)",
                    text,
                    f"{java_file.name} constructs ServerSocket without setReuseAddress(true)",
                )
        self.assertGreaterEqual(checked_files, 9)

    def test_fast_proxy_failover_and_ordinary_bypass_wake_self_heal(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        is_bound = _extract_method(dpi, "public static boolean isBound()")
        self.assertIn("!ss.isClosed()", is_bound)
        start_imm = _extract_method(dpi, "public static synchronized void startImmediately()")
        self.assertIn("if (isRunning && isBound()) return;", start_imm)

        pm = _read(CORE / "ColgramProxyManager.java")
        self.assertIn("FAST_WAKE_PROXY_PROBE_TIMEOUT_MS = 1_200;", pm)
        self.assertIn("isLoopbackFrontAlive(", pm)
        self.assertIn("isActiveRemoteProxyReachableFast(", pm)
        self.assertIn("selectFastFailoverTarget(", pm)
        self.assertIn("checkAndFailoverActiveProxyFast(", pm)

        wd = _extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertIn("ColgramConfig.isWarpEnabled() && ColgramWarpTunnel.isUp()", wd)

        fg = _extract_method(pm, "public static void onAppForegrounded()")
        self.assertIn("ColgramWarpTunnel.onForegroundOrWake(appContext)", fg)
        self.assertIn("ColgramDpiBypass.restartIfDeadAndWait(", fg)
        self.assertIn('checkAndFailoverActiveProxyFast("foreground-resume")', fg)

        scr = _extract_method(pm, "public static void onScreenTurnedOn()")
        self.assertIn("ColgramWarpTunnel.onForegroundOrWake(appContext)", scr)
        self.assertIn("ColgramDpiBypass.restartIfDeadAndWait(", scr)
        self.assertIn('checkAndFailoverActiveProxyFast("screen-on")', scr)

        self.assertIn("ColgramWarpTunnel.onNetworkAvailableForAutoRecovery(appContext)", pm)
        self.assertIn('checkAndFailoverActiveProxyFast("network-available")', pm)


if __name__ == "__main__":
    unittest.main()
