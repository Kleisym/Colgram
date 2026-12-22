"""CG22 Unified Bypass, System-Wide VPN Safety, Clean Unified UX, and Zero-Nag Contracts."""
import importlib.util
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
VENDOR = ROOT / "vendor/colgram-singbox/src/main/java/org/colgram/singbox"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class Cg22UnifiedContractsTest(unittest.TestCase):
    def test_pillar1_unified_transport_engine_contracts(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "CELLULAR_FIRST_REPLY_TIMEOUT_MS = 1800;",
            "CELLULAR_TELEGRAM_DIAL_BUDGET_MS = 2400;",
            "int minRawFailures = cellularNetwork ? 3 : 1;",
            "long wsHeadStartMs = (rawFailed < 3) ? 150L : (cellularNetwork ? 0L : 25L);",
            "public static String unifiedUserStatus(",
            "private static final java.util.concurrent.atomic.AtomicBoolean l3AwaitInFlight",
            "static final long L3_AWAIT_REARM_COOLDOWN_MS = 4_000L;",
            "private static volatile long l3AwaitCooldownUntilMs = 0L;",
            "static java.util.List<String> buildL3ProbeDcIps(boolean includeIpv6)",
            "private static boolean isSessionListenerAlive(CallListener call, long generation)",
            "skipDcBackoffSleep, wsHeadStartMs, call, clientDeadlineMs);",
            "static boolean isL3RelayEligibleForRequest(",
            "replayRawMtprotoMultiLane(",
            "ColgramNativeDesync.MODE_SPLIT_BYTE1",
        ):
            self.assertIn(sym, dpi, f"ColgramDpiBypass.java missing CG22 Pillar 1 token: {sym}")

    def test_pillar2_all_apps_vpn_and_dns_leak_plugs(self):
        pb = _read(CORE / "ColgramProfileBuilder.java")
        self.assertIn("public static java.util.List<String> computeComplementaryIpv4Routes(String[] excludeCidrs)", pb)
        self.assertIn("public static java.util.List<String> subtractIpv4Cidrs(", pb)
        self.assertIn("public static java.util.List<String> subtractIpv6Cidrs(", pb)
        self.assertIn('.put("stack", "gvisor")', pb)

        chain = _read(CORE / "ColgramProxyChain.java")
        self.assertIn("android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();", chain)

        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "public static void invalidateSystemVpnCache()",
            "public static void onSystemDpiTransition(final boolean active)",
            "boolean loopback = isLoopbackHost(host);",
            "if (!loopback && sysVpn != null && !sysVpn.protect(socket)) {",
            "if (targetAddr == null && sysVpn == null && !ColgramConfig.isStrictProxySecurityEnabled()) {",
            "classifyVpnOwnerUid(capabilities)",
            "hasOwnLiveNonRevokedTun(context)",
            "ColgramWarpMasqueTunnel.hasRevokedMarker(ctx)",
        ):
            self.assertIn(sym, pm, f"ColgramProxyManager.java missing CG22 Pillar 2 token: {sym}")

        tun = _read(CORE / "ColgramCallSocksTunnel.java")
        self.assertIn("boolean ownSystemDpi = isSystemDpiActiveOrStopping(app);", tun)
        self.assertIn('"starting".equals(st) || "running".equals(st) || "stopping".equals(st)', tun)
        self.assertIn("ColgramProxyManager.invalidateSystemVpnCache();", tun)

        vpn = _read(VENDOR / "ColgramVpnService.java")
        for sym in (
            "subtractIpv4CidrsViaCore(",
            "subtractIpv6CidrsViaCore(",
            'builder.addRoute("0.0.0.0", 0);',
            "Build.VERSION.SDK_INT < 33",
            "notifySystemDpiTransitionViaCore(",
            "syncSystemDpiIpv6State(",
            "SYSTEM_DPI_IPV6_DEBOUNCE_MS",
            "invalidateSystemVpnCachesViaCore()",
            "systemDpiTransitionEnded",
            "builder.addRoute(dnsIp, 32);",
        ):
            self.assertIn(sym, vpn, f"ColgramVpnService.java missing CG22 Pillar 2 token: {sym}")

        dpi = _read(CORE / "ColgramDpiBypass.java")
        self.assertIn("winningRawStrategy = rawOutcome.winningStrategy;", dpi)
        self.assertIn("reportHostStrategyResult(hostKey, winningRawStrategy, true, false, startEpoch);", dpi)
        self.assertIn("return systemWide && dualStack;", dpi)
        self.assertIn("latch.await(Math.min((long) dialBudget + laneReadMs + 250L, 3200L)", dpi)
        self.assertIn("tgRelayTarget = !proxyHop && (call == null || call.systemWide) && isTelegramDcIp(destHost);", dpi)

    def test_pillar3_and_pillar4_ui_and_zero_nag_contracts(self):
        kit = _read(TEMPLATES / "ColgramUiKit.java")
        self.assertIn('"Универсальный обход Colgram"', kit)
        self.assertIn("ColgramDpiBypass.unifiedUserStatus(", kit)

        settings = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "private int systemDpiRow;",
            "REQ_SYSTEM_DPI_VPN = 9184;",
            '"Обход для всех приложений"',
            "private void toggleSystemDpiFromSettings()",
            "ColgramDpiBypass.unifiedUserStatus(",
            "!org.colgram.core.ColgramPowerGuard.isBatteryExemptionGranted(ctx)",
            "ColgramDpiBypass.activeSystemDpiVpn() != null",
        ):
            self.assertIn(sym, settings, f"ColgramSettingsActivity.java missing CG22 token: {sym}")

        pg = _read(CORE / "ColgramPowerGuard.java")
        self.assertIn("public static void offerBatteryExemptionOnce(Context context)", pg)
        self.assertNotIn("ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", pg.split("offerBatteryExemptionOnce", 1)[1].split("}", 1)[0])

        bj = _read(CORE / "ColgramBootJobService.java")
        self.assertIn("ColgramDpiBypass.restartIfDeadAndWait(1500L)", bj)
        self.assertIn("PROXY_REFRESH_JOB_ID", bj)

        bridge = _read(CORE / "ColgramUiBridge.java")
        self.assertIn("onActivityStarted(", bridge)
        self.assertIn("isForeground = true;", bridge)

    def test_mirrors_byte_identical_with_telegram_src(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            return
        pairs = [
            (CORE / "ColgramDpiBypass.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java"),
            (CORE / "ColgramProfileBuilder.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java"),
            (CORE / "ColgramProxyChain.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProxyChain.java"),
            (CORE / "ColgramCallSocksTunnel.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramCallSocksTunnel.java"),
            (CORE / "ColgramProxyManager.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java"),
            (CORE / "ColgramPowerGuard.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramPowerGuard.java"),
            (CORE / "ColgramBootJobService.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramBootJobService.java"),
            (CORE / "ColgramUiBridge.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramUiBridge.java"),
            (VENDOR / "ColgramVpnService.java", TG_SRC / "colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java"),
            (TEMPLATES / "ColgramUiKit.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramUiKit.java"),
            (TEMPLATES / "ColgramSettingsActivity.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramSettingsActivity.java"),
        ]
        for a, b in pairs:
            self.assertEqual(a.read_bytes(), b.read_bytes(), f"Mirror mismatch: {a} vs {b}")

    def test_cg22_patches_two_pass_idempotent_from_live_and_pre_cg22(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            return
        sys.path.insert(0, str(SCRIPTS))
        import bypass_bg_patches
        import koliti_split_patches
        from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS

        ap_spec = importlib.util.spec_from_file_location("apply_patches_cg22", SCRIPTS / "apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        cm_rel = "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"
        launch_rel = "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java"
        dialogs_rel = "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java"
        proxy_rel = "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"
        extra_rels = list(dict.fromkeys(list(TRACK_A_TELEGRAM_RELS) + [cm_rel, launch_rel, dialogs_rel, proxy_rel]))

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            for rel in extra_rels:
                dst = tmp_path / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            # Revert target files to pre-CG22 state to verify upgrade idempotency
            la = tmp_path / launch_rel
            la_src = _read(la).replace(
                "        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {\n"
                "            try {\n"
                "                org.colgram.core.ColgramForegroundService.start(this);\n"
                "                org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);\n"
                "            } catch (Throwable ignored) {}\n"
                "        }",
                "        if (org.colgram.core.ColgramConfig.isAlwaysBackgroundEnabled()) {\n"
                "            try {\n"
                "                org.colgram.core.ColgramForegroundService.start(this);\n"
                "                org.colgram.core.ColgramForegroundService.scheduleDozeKeepalive(this);\n"
                "            } catch (Throwable ignored) {}\n"
                "            AndroidUtilities.runOnUIThread(() -> {\n"
                "                if (!isFinishing() && !isDestroyed()) {\n"
                "                    org.colgram.core.ColgramPowerGuard.offerBatteryExemptionOnce(LaunchActivity.this);\n"
                "                }\n"
                "            }, 3000L);\n"
                "        }",
                1,
            )
            la.write_text(la_src, encoding="utf-8", newline="\n")

            da = tmp_path / dialogs_rel
            da_src = _read(da).replace(
                "else if (false && !onlySelect && folderId == 0 && communityId == 0 && XiaomiUtilities.isMIUI()",
                "else if (!onlySelect && folderId == 0 && communityId == 0 && XiaomiUtilities.isMIUI()",
                1,
            ).replace(
                "else if (false && folderId == 0 && communityId == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE",
                "else if (folderId == 0 && communityId == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE",
                1,
            )
            da.write_text(da_src, encoding="utf-8", newline="\n")

            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            koliti_split_patches._configure_proxy_list_telemetry(str(tmp_path), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"CG22 Pass 1 misses: {ap.PATCH_MISSES}")

            snap1 = {rel: _read(tmp_path / rel) for rel in extra_rels}
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            koliti_split_patches._configure_proxy_list_telemetry(str(tmp_path), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"CG22 Pass 2 misses: {ap.PATCH_MISSES}")

            for rel in extra_rels:
                self.assertEqual(_read(tmp_path / rel), snap1[rel], f"Pass 2 drift on {rel}")

            self.assertNotIn("offerBatteryExemptionOnce(LaunchActivity.this)", snap1[launch_rel])
            self.assertIn("false && !onlySelect && folderId == 0 && communityId == 0 && XiaomiUtilities.isMIUI()", snap1[dialogs_rel])
            self.assertIn("false && folderId == 0 && communityId == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE", snap1[dialogs_rel])
            self.assertIn("sysVpn::protect", snap1[cm_rel])
            self.assertIn("Универсальный обход Colgram", snap1[proxy_rel])
            self.assertIn("unifiedUserStatus(", snap1[proxy_rel])


if __name__ == "__main__":
    unittest.main()
