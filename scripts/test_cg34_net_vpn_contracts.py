# -*- coding: utf-8 -*-
"""Contract and 2-pass idempotency tests for CG34 Networking, VPN, Contrast & Battery fixes."""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
SINGBOX = ROOT / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
SCRIPTS = ROOT / "scripts"
TG_SRC = ROOT / "Telegram-Src"

sys.path.insert(0, str(SCRIPTS))
import cg34_net_theme_patches  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _extract_method_body(src: str, signature_prefix: str) -> str:
    idx = src.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method signature not found: {signature_prefix}")
    brace = src.find("{", idx)
    if brace < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for i in range(brace, len(src)):
        ch = src[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[brace : i + 1]
    raise AssertionError(f"Closing brace not found for: {signature_prefix}")


def _make_eol_recorder(misses: list[str], rewrites: list[str]):
    def _eol_patch(path: str, old: str, new: str, label: str = "") -> bool:
        p = Path(path)
        if not p.is_file():
            misses.append(f"MISSING {label} ({p.name})")
            return False
        raw = p.read_bytes()
        use_crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_norm = old.replace("\r\n", "\n")
        new_norm = new.replace("\r\n", "\n")
        if new_norm and new_norm in norm:
            return False
        if old_norm not in norm:
            misses.append(f"ANCHOR MISS: {label} ({p.name})")
            return False
        updated = norm.replace(old_norm, new_norm, 1)
        out = updated.replace("\n", "\r\n") if use_crlf else updated
        p.write_bytes(out.encode("utf-8"))
        rewrites.append(f"{p.name}: {label}")
        return True

    return _eol_patch


class Cg34NetVpnContractsTest(unittest.TestCase):
    def test_vpn_service_teardown_order_and_zombie_escape(self):
        vpn = _read(SINGBOX / "ColgramVpnService.java")
        for sym in (
            "teardownExecutor",
            "public static synchronized void forceStopAll(Context context)",
            "public static void notifySystemDpiListenerClosed(VpnService owner)",
            "public static synchronized boolean hasLiveTun()",
            "public static synchronized boolean isSystemDpiLiveOrStopping()",
            "EXTRA_FORCE_STOP",
            "\"Отключить\"",
            "public void onTimeout(int startId, int fgsType)",
            "VPN_IPV6_RELOAD_FAILED",
            "SYSTEM_DPI_LISTENER_DIED",
            "markLastProfileInactive(context)",
            "boolean lastActive = sp.getBoolean(KEY_LAST_ACTIVE, false);",
        ):
            self.assertIn(sym, vpn, f"Missing symbol in ColgramVpnService.java: {sym}")

        # Inside releaseResources(), platform.closeTun() MUST occur before serverToClose.closeService()
        rel = vpn.split("private void releaseResources()", 1)[1].split("public void onTimeout(", 1)[0]
        self.assertLess(
            rel.index("platform.closeTun()"),
            rel.index("serverToClose.closeService()"),
            "TUN fd must close BEFORE libbox closeService() to prevent teardown deadlock",
        )

    def test_platform_interface_seeds_all_physical_networks(self):
        pif = _read(SINGBOX / "ColgramPlatformInterface.java")
        body = pif.split("public synchronized void startDefaultInterfaceMonitor(", 1)[1].split(
            "public synchronized void closeDefaultInterfaceMonitor(", 1
        )[0]
        self.assertIn("if (trackedNetworks.isEmpty())", body)
        self.assertIn("manager.getAllNetworks()", body)
        self.assertIn("NET_CAPABILITY_NOT_VPN", body)

    def test_call_socks_tunnel_exports_settings_contract(self):
        cst = _read(CORE / "ColgramCallSocksTunnel.java")
        self.assertIn("public static boolean isSystemDpiActiveOrStopping(Context context)", cst)
        self.assertIn("public static void forceStopSystemDpi(Context context)", cst)
        self.assertIn("forceStopAll", cst)
        self.assertIn("closeActiveSystemDpiListener()", cst)

    def test_dpi_bypass_and_ws_bridge_hardening_locks(self):
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "MAX_WORKER_POOL_THREADS = 24;",
            "MAX_OVERFLOW_WORKER_THREADS = 24;",
            "overflowWorkerPool",
            "MEDIA_DC_STALLED_REAP_QUIET_RX_MS = 8_000L;",
            "hasActiveSystemDpiListener()",
            "closeActiveSystemDpiListener()",
            "notifySystemDpiVpnListenerDied(",
            "call.untrackUpstream(targetSocket);",
            "replayWaveWidth(",
        ):
            self.assertIn(sym, dpi, f"Missing symbol in ColgramDpiBypass.java: {sym}")

        # Self-excluded Colgram traffic (call == null) must NOT force activeSystemDpiVpn.protect
        self.assertIn("android.net.VpnService activeProtVpn = (call != null) ? call.vpn : null;", dpi)
        self.assertIn("final android.net.VpnService retryVpn = (call != null) ? call.vpn : null;", dpi)

        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("preserveValidSameDcSign", ws)
        self.assertIn("final boolean wantProtected = false;", ws)

        dc = _read(CORE / "ColgramTelegramDcAddresses.java")
        self.assertIn("public static boolean isCdnHost(String host)", dc)

    def test_battery_throttles_and_defender_prefs_isolation(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        for sym in (
            "shouldSuppressPassiveCatalogWorkWhenLocalHealthy(",
            "isPassiveCatalogWorkSuppressedWhenLocalHealthy()",
            "shouldDedupeNetworkTransition(",
            "NETWORK_TRANSITION_DEDUPE_MS = 2_500L;",
        ):
            self.assertIn(sym, pm, f"Missing symbol in ColgramProxyManager.java: {sym}")

        doh = _read(CORE / "ColgramDohResolver.java")
        self.assertIn("computeDohWaveWidth(", doh)
        self.assertIn("computeDohMaxWaves(", doh)

        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        self.assertIn("shouldSkipBackgroundSwrRefresh(", dns)

        fg = _read(CORE / "ColgramForegroundService.java")
        self.assertIn("BG_SCREEN_ON_HEARTBEAT_MS = 180_000L;", fg)
        self.assertIn("shouldSkipIdleBackgroundHeartbeatWork(", fg)

        sd = _read(CORE / "ColgramSecurityDefender.java")
        self.assertIn('PREFS_DEFENDER = "colgram_defender_prefs"', sd)
        self.assertIn("STARTUP_AUDIT_COOLDOWN_MS = 24L * 60L * 60L * 1000L;", sd)
        self.assertIn("shouldSkipStartupAutoHeal(", sd)

    def test_theme_policy_media_loader_helpers(self):
        tp = _read(CORE / "ColgramThemePolicy.java")
        self.assertIn("public static int resolveMediaLoaderCircle(", tp)
        self.assertIn("public static int resolveMediaLoaderIcon(", tp)

    def test_cg34_net_theme_patches_two_pass_idempotent_and_eol_clean(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src workspace not present")

        targets = [
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Stories/DarkThemeResourceProvider.java",
            "TMessagesProj/src/main/java/org/telegram/ui/WrappedResourceProvider.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
        ]

        with tempfile.TemporaryDirectory(prefix="cg34-net-patch-test-") as tmp:
            tmp_root = Path(tmp)
            orig_eols = {}
            for rel in targets:
                src = TG_SRC / rel
                self.assertTrue(src.is_file(), f"Missing target file in Telegram-Src: {rel}")
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                raw = src.read_bytes()
                orig_eols[rel] = b"\r\n" in raw

            # Pass 1: apply cleanly on live tree (0 misses/errors; already converged if Telegram-Src is patched)
            misses1: list[str] = []
            rewrites1: list[str] = []
            cg34_net_theme_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses1, rewrites1))
            self.assertEqual(misses1, [], f"Pass 1 misses on live tree: {misses1}")

            # Verify markers, CDN gate placement inside colgramIsCdnAllowed(), and zero mixed EOLs
            after_pass1 = {}
            sha_pass1 = {}
            expected_markers = {
                targets[0]: [
                    "COLGRAM_CG34_CDN_WSS_GATE = 1",
                    "ColgramDpiBypass.isOverlayVpnActive()",
                    "req.cdn_supported = colgramIsCdnAllowed();",
                ],
                targets[1]: [
                    "COLGRAM_CG34_SYSVPN_ROW_SYNC = 1",
                    "COLGRAM_CG34_SYSVPN_FORCE_STOP = 1",
                    "COLGRAM_CG34_SYSVPN_BIND = 1",
                    "COLGRAM_CG34_SYSVPN_PAYLOAD = 1",
                    "COLGRAM_CG34_SYSVPN_ATTACH = 1",
                    "forceStopSystemDpi(app)",
                    "isSystemDpiActiveOrStopping(",
                ],
                targets[2]: [
                    "COLGRAM_CG34_MEDIA_LOADER_CONTRAST = 1",
                    "COLGRAM_CG34_OUT_SECONDARY_SPLIT = 1",
                    "COLGRAM_CG34_CYBER_LOADER_CONTRAST = 1",
                    "resolveMediaLoaderCircle(",
                    "resolveMediaLoaderIcon(",
                ],
                targets[3]: [
                    "COLGRAM_CG34_LINK_RADIAL_CONTRAST_1 = 1",
                    "COLGRAM_CG34_LINK_RADIAL_CONTRAST_2 = 1",
                    "COLGRAM_CG34_LINK_RADIAL_CONTRAST_3 = 1",
                    "ColgramThemePolicy.resolveMediaLoaderIcon(",
                ],
                targets[4]: ["COLGRAM_CG34_STATIC_COLOR_CACHE = 1", "colgramSupportsStaticColorCache()"],
                targets[5]: ["COLGRAM_CG34_STATIC_COLOR_CACHE = 1", "colgramSupportsStaticColorCache()"],
                targets[6]: ["COLGRAM_CG34_STATIC_COLOR_CACHE = 1", "colgramSupportsStaticColorCache()"],
            }
            for rel in targets:
                p = tmp_root / rel
                raw = p.read_bytes()
                after_pass1[rel] = raw
                sha_pass1[rel] = _sha256(p)
                has_crlf = b"\r\n" in raw
                has_bare_lf = b"\n" in raw.replace(b"\r\n", b"")
                self.assertFalse(has_crlf and has_bare_lf, f"Mixed CRLF/LF in patched {rel}")
                self.assertEqual(has_crlf, orig_eols[rel], f"EOL style changed in {rel}")
                text = raw.decode("utf-8")
                for marker in expected_markers[rel]:
                    self.assertIn(marker, text, f"Missing marker {marker} in {rel}")

            flo_text = after_pass1[targets[0]].decode("utf-8").replace("\r\n", "\n")
            cdn_body = _extract_method_body(flo_text, "private static boolean colgramIsCdnAllowed()")
            for sym in (
                "// COLGRAM_CG34_CDN_WSS_GATE = 1",
                "// COLGRAM_CG84_CDN_ALLOW_NETPULSE_V2 = 1",
                "org.colgram.core.ColgramDpiBypass.isBound()",
                "!org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()",
                "!org.colgram.core.ColgramDpiBypass.isNetPulseV2Active()",
                "return false;",
            ):
                self.assertIn(sym, cdn_body, f"colgramIsCdnAllowed() missing CG34 CDN gate token: {sym}")

            # Pass 2: strictly idempotent (zero rewrites, identical SHA-256, clean EOL)
            misses2: list[str] = []
            rewrites2: list[str] = []
            changed2 = cg34_net_theme_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses2, rewrites2))
            self.assertFalse(changed2, "Pass 2 must be strictly idempotent (changed == False)")
            self.assertEqual(misses2, [], f"Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pass 2 must perform 0 rewrites, got: {rewrites2}")
            for rel in targets:
                p = tmp_root / rel
                self.assertEqual(_sha256(p), sha_pass1[rel], f"Pass 2 SHA-256 drifted on {rel}")
                self.assertEqual(p.read_bytes(), after_pass1[rel], f"Pass 2 altered bytes of {rel}")

    def test_cg34_net_theme_patches_real_anchor_rewrite_from_pre_cg34_fixture(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src workspace not present")

        targets = [
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoadOperation.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Stories/DarkThemeResourceProvider.java",
            "TMessagesProj/src/main/java/org/telegram/ui/WrappedResourceProvider.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
        ]

        strip_pairs = {
            targets[0]: [
                (
                    "    private static boolean colgramIsCdnAllowed() {\n"
                    "        // COLGRAM_CG34_CDN_WSS_GATE = 1\n"
                    "        // COLGRAM_CG84_CDN_ALLOW_NETPULSE_V2 = 1\n"
                    "        if (org.colgram.core.ColgramDpiBypass.isBound()\n"
                    "                && !org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()\n"
                    "                && !org.colgram.core.ColgramDpiBypass.isNetPulseV2Active()) {\n"
                    "            return false;\n"
                    "        }\n"
                    "        long until = colgramCdnFailedUntilMs;",
                    "    private static boolean colgramIsCdnAllowed() {\n"
                    "        long until = colgramCdnFailedUntilMs;",
                    "// COLGRAM_CG34_CDN_WSS_GATE = 1",
                ),
            ],
            targets[1]: [
                (
                    "                    if (colgramSystemDpiRow == position) {\n"
                    "                        // COLGRAM_CG34_SYSVPN_ROW_SYNC = 1\n"
                    "                        boolean sysActive = colgramSystemDpiPending\n"
                    "                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());",
                    "                    if (colgramSystemDpiRow == position) {\n"
                    "                        boolean sysActive = colgramSystemDpiPending\n"
                    "                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                    "                                || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));",
                    "// COLGRAM_CG34_SYSVPN_ROW_SYNC = 1",
                ),
                (
                    "    // COLGRAM_CG34_SYSVPN_FORCE_STOP = 1\n"
                    "    private String colgramSystemDpiStatus() {\n"
                    "        Context ctx = getContext();\n"
                    "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);\n"
                    "        if (\"running\".equals(st)) {\n"
                    "            return \"Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)\";\n"
                    "        }\n"
                    "        if (\"stopping\".equals(st)) {\n"
                    "            return \"Остановка системного обхода… · нажмите для сброса\";\n"
                    "        }\n"
                    "        if (\"starting\".equals(st) || colgramSystemDpiPending) {\n"
                    "            return \"Запуск системного локального обхода…\";\n"
                    "        }\n"
                    "        // colgram-cg54-sysdpi-status-unified\n"
                    "        if (org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx)) {\n"
                    "            return \"Системный VPN-туннель завис в фоне · нажмите для отключения\";\n"
                    "        }\n"
                    "        if (\"failed\".equals(st)) {\n"
                    "            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);\n"
                    "            return (err != null && !err.isEmpty())\n"
                    "                    ? (\"Ошибка запуска (\" + err + \") · нажмите для повтора\")\n"
                    "                    : \"Не удалось запустить · нажмите для повтора\";\n"
                    "        }\n"
                    "        // COLGRAM_CG86_SYSDPI_COPY = 1\n"
                    "        return \"YouTube, Discord, браузеры и звонки · для L3-блокировок (например, AnyDesk) работает встроенный авто-переход на WARP MASQUE\";\n"
                    "    }\n"
                    "\n"
                    "    private void toggleSystemDpiFromProxyScreen() {\n"
                    "        Context ctx = getContext();\n"
                    "        if (ctx == null || getParentActivity() == null) return;\n"
                    "        Context app = ctx.getApplicationContext();\n"
                    "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);\n"
                    "        if (\"running\".equals(st) || \"starting\".equals(st) || \"stopping\".equals(st)\n"
                    "                || colgramSystemDpiPending\n"
                    "                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {\n"
                    "            // COLGRAM_CG36_SYSDPI_CONSENT_CANCEL = 1\n"
                    "            colgramWaitingSystemDpiConsent = false;\n"
                    "            colgramSystemDpiPending = false;\n"
                    "            // colgram-cg54-sysdpi-poll-cancel-toggle\n"
                    "            if (colgramSystemDpiPollRunnable != null) {\n"
                    "                colgramRouteHandler.removeCallbacks(colgramSystemDpiPollRunnable);\n"
                    "                colgramSystemDpiPollRunnable = null;\n"
                    "            }\n"
                    "            org.colgram.core.ColgramRouteEpoch.next();\n"
                    "            warpOperations.execute(() -> {\n"
                    "                org.colgram.core.ColgramCallSocksTunnel.forceStopSystemDpi(app);\n"
                    "                org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 2500L);\n"
                    "                refreshWarpState();\n"
                    "            });\n"
                    "            refreshWarpState();\n"
                    "            return;\n"
                    "        }",
                    "    private String colgramSystemDpiStatus() {\n"
                    "        Context ctx = getContext();\n"
                    "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);\n"
                    "        if (\"running\".equals(st)) {\n"
                    "            return \"Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)\";\n"
                    "        }\n"
                    "        if (\"starting\".equals(st) || colgramSystemDpiPending) {\n"
                    "            return \"Запуск системного локального обхода…\";\n"
                    "        }\n"
                    "        if (\"failed\".equals(st)) {\n"
                    "            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);\n"
                    "            return (err != null && !err.isEmpty())\n"
                    "                    ? (\"Ошибка запуска (\" + err + \") · нажмите для повтора\")\n"
                    "                    : \"Не удалось запустить · нажмите для повтора\";\n"
                    "        }\n"
                    "        return \"YouTube, Discord, браузеры и звонки • без внешнего VPN\";\n"
                    "    }\n"
                    "\n"
                    "    private void toggleSystemDpiFromProxyScreen() {\n"
                    "        Context ctx = getContext();\n"
                    "        if (ctx == null || getParentActivity() == null) return;\n"
                    "        Context app = ctx.getApplicationContext();\n"
                    "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);\n"
                    "        if (\"running\".equals(st) || \"starting\".equals(st) || colgramSystemDpiPending) {\n"
                    "            colgramSystemDpiPending = false;\n"
                    "            org.colgram.core.ColgramRouteEpoch.next();\n"
                    "            warpOperations.execute(() -> {\n"
                    "                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(app);\n"
                    "                refreshWarpState();\n"
                    "            });\n"
                    "            refreshWarpState();\n"
                    "            return;\n"
                    "        }",
                    "// COLGRAM_CG34_SYSVPN_FORCE_STOP = 1",
                ),
                (
                    "                    } else if (position == colgramSystemDpiRow) {\n"
                    "                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);\n"
                    "                        // COLGRAM_CG34_SYSVPN_BIND = 1\n"
                    "                        boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());",
                    "                    } else if (position == colgramSystemDpiRow) {\n"
                    "                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);\n"
                    "                        boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                    "                                || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));",
                    "// COLGRAM_CG34_SYSVPN_BIND = 1",
                ),
                (
                    "                } else if (position == colgramSystemDpiRow) {\n"
                    "                    // COLGRAM_CG34_SYSVPN_PAYLOAD = 1\n"
                    "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());\n"
                    "                    checkCell.setChecked(sysActive);\n"
                    "                } else if (position == rotationRow) {\n"
                    "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                    "                }\n"
                    "            } else {\n"
                    "                super.onBindViewHolder(holder, position, payloads);",
                    "                } else if (position == colgramSystemDpiRow) {\n"
                    "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                    "                            || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));\n"
                    "                    checkCell.setChecked(sysActive);\n"
                    "                } else if (position == rotationRow) {\n"
                    "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                    "                }\n"
                    "            } else {\n"
                    "                super.onBindViewHolder(holder, position, payloads);",
                    "// COLGRAM_CG34_SYSVPN_PAYLOAD = 1",
                ),
                (
                    "                } else if (position == colgramSystemDpiRow) {\n"
                    "                    // COLGRAM_CG34_SYSVPN_ATTACH = 1\n"
                    "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());\n"
                    "                    checkCell.setChecked(sysActive);\n"
                    "                } else if (position == rotationRow) {\n"
                    "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                    "                }\n"
                    "            }\n"
                    "        }\n"
                    "\n"
                    "        @Override\n"
                    "        public boolean isEnabled",
                    "                } else if (position == colgramSystemDpiRow) {\n"
                    "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                    "                            || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));\n"
                    "                    checkCell.setChecked(sysActive);\n"
                    "                } else if (position == rotationRow) {\n"
                    "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                    "                }\n"
                    "            }\n"
                    "        }\n"
                    "\n"
                    "        @Override\n"
                    "        public boolean isEnabled",
                    "// COLGRAM_CG34_SYSVPN_ATTACH = 1",
                ),
            ],
            targets[2]: [
                (
                    "        // COLGRAM_CG34_MEDIA_LOADER_CONTRAST = 1\n"
                    "        if (key == key_chat_inLoader || key == key_chat_inLoaderSelected\n"
                    "                || key == key_chat_outLoader || key == key_chat_outLoaderSelected) {\n"
                    "            boolean outKey = (key == key_chat_outLoader || key == key_chat_outLoaderSelected);\n"
                    "            boolean selKey = (key == key_chat_inLoaderSelected || key == key_chat_outLoaderSelected);\n"
                    "            int bubbleBg = outKey\n"
                    "                    ? (selKey ? colgramEffectiveOutBubbleSelected(colgramCyber, provider)\n"
                    "                              : colgramEffectiveOutBubble(colgramCyber, provider))\n"
                    "                    : (selKey ? colgramEffectiveColor(key_chat_inBubbleSelected, colgramCyber, provider)\n"
                    "                              : colgramEffectiveInBubble(colgramCyber, provider));\n"
                    "            return org.colgram.core.ColgramThemePolicy.resolveMediaLoaderCircle(color, bubbleBg, colgramCyber, outKey);\n"
                    "        }\n"
                    "        if (key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
                    "                || key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
                    "                || key == key_chat_inAudioProgress || key == key_chat_inAudioSelectedProgress\n"
                    "                || key == key_chat_outAudioProgress || key == key_chat_outAudioSelectedProgress\n"
                    "                || key == key_chat_inFileProgress || key == key_chat_inFileProgressSelected\n"
                    "                || key == key_chat_outFileProgress || key == key_chat_outFileProgressSelected) {\n"
                    "            boolean outKey = (key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
                    "                    || key == key_chat_outAudioProgress || key == key_chat_outAudioSelectedProgress\n"
                    "                    || key == key_chat_outFileProgress || key == key_chat_outFileProgressSelected);\n"
                    "            boolean selKey = (key == key_chat_inMediaIconSelected || key == key_chat_outMediaIconSelected\n"
                    "                    || key == key_chat_inAudioSelectedProgress || key == key_chat_outAudioSelectedProgress\n"
                    "                    || key == key_chat_inFileProgressSelected || key == key_chat_outFileProgressSelected);\n"
                    "            int loaderKey = outKey\n"
                    "                    ? (selKey ? key_chat_outLoaderSelected : key_chat_outLoader)\n"
                    "                    : (selKey ? key_chat_inLoaderSelected : key_chat_inLoader);\n"
                    "            int bubbleBg = outKey\n"
                    "                    ? (selKey ? colgramEffectiveOutBubbleSelected(colgramCyber, provider)\n"
                    "                              : colgramEffectiveOutBubble(colgramCyber, provider))\n"
                    "                    : (selKey ? colgramEffectiveColor(key_chat_inBubbleSelected, colgramCyber, provider)\n"
                    "                              : colgramEffectiveInBubble(colgramCyber, provider));\n"
                    "            int rawLoader = colgramEffectiveColor(loaderKey, colgramCyber, provider);\n"
                    "            int circleBg = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderCircle(rawLoader, bubbleBg, colgramCyber, outKey);\n"
                    "            return org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(color, circleBg);\n"
                    "        }\n"
                    "        // Incoming bubbles\n"
                    "        if (key == key_chat_messageTextIn\n"
                    "                || key == key_chat_inReplyMessageText\n"
                    "                || key == key_chat_inContactNameText || key == key_chat_inAudioTitleText\n"
                    "                || key == key_chat_inFileNameText || key == key_chat_inPreviewInstantText) {\n"
                    "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
                    "            return colgramMemoPolicy(COLGRAM_OP_READABLE_1,\n"
                    "                    color, inBg, 0xffffffff, 0xff14181e, 70, 0);\n"
                    "        }\n"
                    "        if (key == key_chat_inReplyNameText || key == key_chat_inReplyLine\n"
                    "                || key == key_chat_inForwardedNameText || key == key_chat_inViaBotNameText\n"
                    "                || key == key_chat_inSiteNameText) {\n"
                    "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
                    "            return colgramMemoPolicy(COLGRAM_OP_ACCENT_1,\n"
                    "                    color, inBg, 0xff8dc8ff, 0xff15528a, 45, 0);\n"
                    "        }\n"
                    "        if (key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
                    "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
                    "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
                    "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
                    "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
                    "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
                    "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
                    "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
                    "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
                    "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText\n"
                    "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
                    "                || key == key_chat_inInstant || key == key_chat_inInstantSelected) {",
                    "        // Incoming bubbles\n"
                    "        if (key == key_chat_messageTextIn\n"
                    "                || key == key_chat_inReplyMessageText\n"
                    "                || key == key_chat_inContactNameText || key == key_chat_inAudioTitleText\n"
                    "                || key == key_chat_inFileNameText || key == key_chat_inPreviewInstantText) {\n"
                    "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
                    "            return colgramMemoPolicy(COLGRAM_OP_READABLE_1,\n"
                    "                    color, inBg, 0xffffffff, 0xff14181e, 70, 0);\n"
                    "        }\n"
                    "        if (key == key_chat_inReplyNameText || key == key_chat_inReplyLine\n"
                    "                || key == key_chat_inForwardedNameText || key == key_chat_inViaBotNameText\n"
                    "                || key == key_chat_inSiteNameText) {\n"
                    "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
                    "            return colgramMemoPolicy(COLGRAM_OP_ACCENT_1,\n"
                    "                    color, inBg, 0xff8dc8ff, 0xff15528a, 45, 0);\n"
                    "        }\n"
                    "        if (key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
                    "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
                    "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
                    "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
                    "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
                    "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
                    "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
                    "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
                    "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
                    "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText\n"
                    "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
                    "                || key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
                    "                || key == key_chat_inInstant || key == key_chat_inInstantSelected\n"
                    "                || key == key_chat_inLoader || key == key_chat_inLoaderSelected) {",
                    "// COLGRAM_CG34_MEDIA_LOADER_CONTRAST = 1",
                ),
                (
                    "    // COLGRAM_CG34_OUT_SECONDARY_SPLIT = 1\n"
                    "    private static boolean colgramIsOutSecondaryWhiteKey(int key) {\n"
                    "        return key == key_chat_outTimeText || key == key_chat_outTimeSelectedText\n"
                    "                || key == key_chat_outViews || key == key_chat_outViewsSelected\n"
                    "                || key == key_chat_outAudioDurationText || key == key_chat_outAudioDurationSelectedText\n"
                    "                || key == key_chat_outReplyMessageText\n"
                    "                || key == key_chat_outReplyMediaMessageText || key == key_chat_outReplyMediaMessageSelectedText\n"
                    "                || key == key_chat_outAudioPerformerText || key == key_chat_outAudioPerformerSelectedText\n"
                    "                || key == key_chat_outFileInfoText || key == key_chat_outFileInfoSelectedText\n"
                    "                || key == key_chat_outContactPhoneText || key == key_chat_outContactPhoneSelectedText\n"
                    "                || key == key_chat_outVenueInfoText || key == key_chat_outVenueInfoSelectedText\n"
                    "                || key == key_chat_outViaBotNameText || key == key_chat_outSiteNameText\n"
                    "                || key == key_chat_outPreviewInstantText\n"
                    "                || key == key_chat_outInstant || key == key_chat_outInstantSelected\n"
                    "                || key == key_chat_outAdminText || key == key_chat_outAdminSelectedText;\n"
                    "    }",
                    "    private static boolean colgramIsOutSecondaryWhiteKey(int key) {\n"
                    "        return key == key_chat_outTimeText || key == key_chat_outTimeSelectedText\n"
                    "                || key == key_chat_outViews || key == key_chat_outViewsSelected\n"
                    "                || key == key_chat_outAudioDurationText || key == key_chat_outAudioDurationSelectedText\n"
                    "                || key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
                    "                || key == key_chat_outReplyMessageText\n"
                    "                || key == key_chat_outReplyMediaMessageText || key == key_chat_outReplyMediaMessageSelectedText\n"
                    "                || key == key_chat_outAudioPerformerText || key == key_chat_outAudioPerformerSelectedText\n"
                    "                || key == key_chat_outFileInfoText || key == key_chat_outFileInfoSelectedText\n"
                    "                || key == key_chat_outContactPhoneText || key == key_chat_outContactPhoneSelectedText\n"
                    "                || key == key_chat_outVenueInfoText || key == key_chat_outVenueInfoSelectedText\n"
                    "                || key == key_chat_outViaBotNameText || key == key_chat_outSiteNameText\n"
                    "                || key == key_chat_outPreviewInstantText\n"
                    "                || key == key_chat_outInstant || key == key_chat_outInstantSelected\n"
                    "                || key == key_chat_outLoader || key == key_chat_outLoaderSelected\n"
                    "                || key == key_chat_outAdminText || key == key_chat_outAdminSelectedText;\n"
                    "    }",
                    "// COLGRAM_CG34_OUT_SECONDARY_SPLIT = 1",
                ),
                (
                    "        if (colgramIsOutSecondaryWhiteKey(key)) {\n"
                    "            return 0xe6ffffff;\n"
                    "        }\n"
                    "        // COLGRAM_CG34_CYBER_LOADER_CONTRAST = 1\n"
                    "        if (key == key_chat_inLoader || key == key_chat_inLoaderSelected) {\n"
                    "            return 0xffd92638;\n"
                    "        }\n"
                    "        if (key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
                    "                || key == key_chat_inAudioProgress || key == key_chat_inAudioSelectedProgress\n"
                    "                || key == key_chat_inFileProgress || key == key_chat_inFileProgressSelected) {\n"
                    "            return 0xffffffff;\n"
                    "        }\n"
                    "        if (key == key_chat_outLoader || key == key_chat_outLoaderSelected) {\n"
                    "            return 0xffffffff;\n"
                    "        }\n"
                    "        if (key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
                    "                || key == key_chat_outAudioProgress || key == key_chat_outAudioSelectedProgress\n"
                    "                || key == key_chat_outFileProgress || key == key_chat_outFileProgressSelected) {\n"
                    "            return 0xff101418;\n"
                    "        }\n"
                    "        if (key == key_chats_message || key == key_chats_messageArchived\n"
                    "                || key == key_chats_message_threeLines || key == key_chats_attachMessage\n"
                    "                || key == key_chats_date || key == key_chats_date_bold || key == key_chats_pinnedIcon\n"
                    "                || key == key_chats_muteIcon || key == key_chats_sentClock || key == key_chats_menuItemIcon\n"
                    "                || key == key_chats_menuPhone || key == key_chats_mentionIcon\n"
                    "                || key == key_chat_messagePanelIcons || key == key_chat_replyPanelIcons\n"
                    "                || key == key_chat_replyPanelClose || key == key_chat_searchPanelIcons\n"
                    "                || key == key_chat_topPanelMessage || key == key_chat_topPanelClose\n"
                    "                || key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
                    "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
                    "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
                    "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
                    "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
                    "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
                    "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
                    "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
                    "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
                    "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
                    "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText",
                    "        if (colgramIsOutSecondaryWhiteKey(key)) {\n"
                    "            return 0xe6ffffff;\n"
                    "        }\n"
                    "        if (key == key_chats_message || key == key_chats_messageArchived\n"
                    "                || key == key_chats_message_threeLines || key == key_chats_attachMessage\n"
                    "                || key == key_chats_date || key == key_chats_date_bold || key == key_chats_pinnedIcon\n"
                    "                || key == key_chats_muteIcon || key == key_chats_sentClock || key == key_chats_menuItemIcon\n"
                    "                || key == key_chats_menuPhone || key == key_chats_mentionIcon\n"
                    "                || key == key_chat_messagePanelIcons || key == key_chat_replyPanelIcons\n"
                    "                || key == key_chat_replyPanelClose || key == key_chat_searchPanelIcons\n"
                    "                || key == key_chat_topPanelMessage || key == key_chat_topPanelClose\n"
                    "                || key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
                    "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
                    "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
                    "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
                    "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
                    "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
                    "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
                    "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
                    "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
                    "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
                    "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText\n"
                    "                || key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
                    "                || key == key_chat_inLoader || key == key_chat_inLoaderSelected",
                    "// COLGRAM_CG34_CYBER_LOADER_CONTRAST = 1",
                ),
            ],
            targets[3]: [
                (
                    "                    } else if (linkLine != null && hasLinkPreview) {\n"
                    "                        // COLGRAM_CG34_LINK_RADIAL_CONTRAST_1 = 1\n"
                    "                        int colgramLinkCircle = linkLine.getColor();\n"
                    "                        int colgramLinkIcon = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, colgramLinkCircle);\n"
                    "                        radialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);\n"
                    "                        radialProgress.setProgressColor(colgramLinkIcon);\n"
                    "                        videoRadialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);\n"
                    "                        videoRadialProgress.setProgressColor(colgramLinkIcon);",
                    "                    } else if (linkLine != null && hasLinkPreview) {\n"
                    "                        radialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));\n"
                    "                        radialProgress.setProgressColor(Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)));\n"
                    "                        videoRadialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));\n"
                    "                        videoRadialProgress.setProgressColor(Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)));",
                    "// COLGRAM_CG34_LINK_RADIAL_CONTRAST_1 = 1",
                ),
                (
                    "        } else if (documentAttachType == DOCUMENT_ATTACH_TYPE_AUDIO || documentAttachType == DOCUMENT_ATTACH_TYPE_MUSIC) {\n"
                    "            if (currentMessageObject.isOutOwner()) {\n"
                    "                radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
                    "            } else if (linkLine != null && hasLinkPreview) {\n"
                    "                // COLGRAM_CG34_LINK_RADIAL_CONTRAST_2 = 1\n"
                    "                int colgramLinkCircle = linkLine.getColor();\n"
                    "                int colgramLinkIcon = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, colgramLinkCircle);\n"
                    "                radialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);",
                    "        } else if (documentAttachType == DOCUMENT_ATTACH_TYPE_AUDIO || documentAttachType == DOCUMENT_ATTACH_TYPE_MUSIC) {\n"
                    "            if (currentMessageObject.isOutOwner()) {\n"
                    "                radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
                    "            } else if (linkLine != null && hasLinkPreview) {\n"
                    "                radialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));",
                    "// COLGRAM_CG34_LINK_RADIAL_CONTRAST_2 = 1",
                ),
                (
                    "            if (documentAttachType == DOCUMENT_ATTACH_TYPE_DOCUMENT && !drawPhotoImage) {\n"
                    "                if (currentMessageObject.isOutOwner()) {\n"
                    "                    radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
                    "                } else if (linkLine != null && hasLinkPreview) {\n"
                    "                    // COLGRAM_CG34_LINK_RADIAL_CONTRAST_3 = 1\n"
                    "                    int colgramLinkCircle = linkLine.getColor();\n"
                    "                    int colgramLinkIcon = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, colgramLinkCircle);\n"
                    "                    radialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);",
                    "            if (documentAttachType == DOCUMENT_ATTACH_TYPE_DOCUMENT && !drawPhotoImage) {\n"
                    "                if (currentMessageObject.isOutOwner()) {\n"
                    "                    radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
                    "                } else if (linkLine != null && hasLinkPreview) {\n"
                    "                    radialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));",
                    "// COLGRAM_CG34_LINK_RADIAL_CONTRAST_3 = 1",
                ),
            ],
            targets[4]: [
                (
                    "    // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
                    "    @Override\n"
                    "    public boolean colgramSupportsStaticColorCache() {\n"
                    "        return true;\n"
                    "    }\n"
                    "\n"
                    "    @Override\n"
                    "    public int getColor(int key) {",
                    "    @Override\n    public int getColor(int key) {",
                    "// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
                ),
            ],
            targets[5]: [
                (
                    "    // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
                    "    @Override\n"
                    "    public boolean colgramSupportsStaticColorCache() {\n"
                    "        return resourcesProvider == null\n"
                    "                || resourcesProvider.colgramSupportsStaticColorCache()\n"
                    "                || resourcesProvider.colgramDelegatesToGlobalTheme();\n"
                    "    }\n"
                    "\n"
                    "    @Override\n"
                    "    public int getColor(int key) {",
                    "    @Override\n    public int getColor(int key) {",
                    "// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
                ),
            ],
            targets[6]: [
                (
                    "        @Override\n"
                    "        public boolean colgramReturnsGuardedColor() {\n"
                    "            return true;\n"
                    "        }\n"
                    "\n"
                    "        // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
                    "        @Override\n"
                    "        public boolean colgramSupportsStaticColorCache() {\n"
                    "            return animatingColors == null;\n"
                    "        }",
                    "        @Override\n"
                    "        public boolean colgramReturnsGuardedColor() {\n"
                    "            return true;\n"
                    "        }",
                    "// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
                ),
            ],
        }

        with tempfile.TemporaryDirectory(prefix="cg34-net-pre-fixture-") as tmp:
            tmp_root = Path(tmp)
            live_shas = {}
            orig_eols = {}
            for rel in targets:
                src = TG_SRC / rel
                self.assertTrue(src.is_file(), f"Missing target file in Telegram-Src: {rel}")
                raw = src.read_bytes()
                live_shas[rel] = hashlib.sha256(raw).hexdigest()
                use_crlf = b"\r\n" in raw
                orig_eols[rel] = use_crlf
                norm = raw.decode("utf-8").replace("\r\n", "\n")
                for patched_blk, pre_blk, marker in strip_pairs[rel]:
                    self.assertIn(patched_blk, norm, f"Live {rel} missing expected CG34 block for {marker}")
                    norm = norm.replace(patched_blk, pre_blk, 1)
                    self.assertNotIn(marker, norm, f"Strip failed to remove {marker} from {rel}")
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                out = norm.replace("\n", "\r\n") if use_crlf else norm
                dst.write_bytes(out.encode("utf-8"))

            misses1: list[str] = []
            rewrites1: list[str] = []
            fn1 = _make_eol_recorder(misses1, rewrites1)
            changed1 = cg34_net_theme_patches.apply(str(tmp_root), eol_patch_fn=fn1)
            import cg36_warp_ui_patches  # noqa: E402
            cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=fn1)
            import cg86_network_warp_ui_patches  # noqa: E402
            cg86_network_warp_ui_patches._patch_proxy_list_activity(
                str(tmp_root / "TMessagesProj/src/main/java/org/telegram/ui"), eol_patch_fn=fn1
            )
            self.assertTrue(changed1, "Pass 1 on pre-CG34 fixture must rewrite targets")
            self.assertEqual(misses1, [], f"Pre-CG34 Pass 1 misses: {misses1}")
            self.assertGreaterEqual(len(rewrites1), 15, f"Expected >=15 real-anchor rewrites on Pass 1, got {len(rewrites1)}: {rewrites1}")

            for rel in targets:
                p = tmp_root / rel
                raw = p.read_bytes()
                has_crlf = b"\r\n" in raw
                has_bare_lf = b"\n" in raw.replace(b"\r\n", b"")
                self.assertFalse(has_crlf and has_bare_lf, f"Mixed CRLF/LF in pre-CG34 Pass 1 {rel}")
                self.assertEqual(has_crlf, orig_eols[rel], f"EOL style changed in pre-CG34 Pass 1 {rel}")
                self.assertEqual(_sha256(p), live_shas[rel], f"Pre-CG34 Pass 1 did not converge identically to live {rel}")

            misses2: list[str] = []
            rewrites2: list[str] = []
            changed2 = cg34_net_theme_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses2, rewrites2))
            self.assertFalse(changed2, "Pass 2 on pre-CG34 fixture must be strictly idempotent")
            self.assertEqual(misses2, [], f"Pre-CG34 Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pre-CG34 Pass 2 must perform 0 rewrites, got: {rewrites2}")
            for rel in targets:
                self.assertEqual(_sha256(tmp_root / rel), live_shas[rel], f"Pre-CG34 Pass 2 SHA-256 drifted on {rel}")


if __name__ == "__main__":
    unittest.main()
