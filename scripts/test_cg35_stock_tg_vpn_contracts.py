"""CG35 Polish Track A contract tests:
Stock Telegram (org.telegram.messenger*, Nekogram, AyuGram, etc.) working seamlessly under
Colgram's System-Wide Phone Bypass ("обход на все приложения") and WARP VPN.
"""
from __future__ import annotations

import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
SINGBOX = ROOT / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
TESTS_JAVA = ROOT / "tests" / "java" / "org" / "colgram" / "core"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class Cg35StockTgVpnContractsTest(unittest.TestCase):
    def test_vpn_service_compile_fix_and_stock_tg_package_inclusion(self) -> None:
        vpn = _read(SINGBOX / "ColgramVpnService.java")
        # Fix non-static profilePath reference in static isNetPulseZeroLagActive()
        self.assertIn("public static synchronized boolean isNetPulseZeroLagActive()", vpn)
        self.assertIn('"colgram-system-dpi".equals(controlProfile) && hasLiveTun()', vpn)
        self.assertNotIn('"colgram-system-dpi".equals(profilePath) && hasLiveTun()', vpn)
        # Never leak raw exception messages in VPN service
        self.assertNotIn("t.getMessage()", vpn)

        # Keep stock & third-party Telegram INCLUDED in system-wide VPN, disallowing ONLY getPackageName()
        self.assertIn("public static boolean isStockTelegramClientPackage(String packageName)", vpn)
        self.assertIn("public static boolean shouldExcludePackageInSystemDpi(String ownPackage, String candidatePackage)", vpn)
        for pkg in (
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.messenger.beta",
            "org.telegram.plus",
            "tw.nekomimi.nekogram",
            "com.radolyn.ayugram",
        ):
            self.assertIn(f'"{pkg}"', vpn, f"Missing stock/3rd-party TG client guard: {pkg}")
        open_body = vpn.split("public ParcelFileDescriptor open(TunOptions options)", 1)[1].split(
            "private void applyPackage(", 1
        )[0]
        self.assertIn("applyPackage(builder, getPackageName(), false);", open_body)
        self.assertIn("shouldExcludePackageInSystemDpi(getPackageName(), name, excludeStockTg)", open_body)
        self.assertIn("return shouldExcludePackageInSystemDpi(ownPackage, candidatePackage, false);", vpn)

    def test_profile_builder_routes_all_telegram_dc_cidrs_and_domains_to_bridge_and_exempts_voip_udp(self) -> None:
        pb = _read(CORE / "ColgramProfileBuilder.java")
        self.assertIn('TELEGRAM_BRIDGE_OUTBOUND_TAG = "telegram-bridge"', pb)
        for cidr in (
            "149.154.160.0/20",
            "91.108.4.0/22",
            "91.108.8.0/22",
            "91.108.12.0/22",
            "91.108.16.0/22",
            "91.108.20.0/22",
            "91.108.56.0/22",
            "95.161.64.0/20",
            "2001:67c:4e8::/48",
            "2001:b28:f23c::/47",
            "2001:b28:f23f::/48",
        ):
            self.assertIn(f'"{cidr}"', pb, f"Missing Telegram DC CIDR in ColgramProfileBuilder: {cidr}")
        for dom in ("telegram.org", "t.me", "telegra.ph", "telesco.pe", "tdesktop.com", "cdn-telegram.org"):
            self.assertIn(f'"{dom}"', pb, f"Missing Telegram domain in ColgramProfileBuilder: {dom}")

        fn = pb.index("int localDnsPort, boolean enableIpv6, int masqueTelegramPort)")
        body = pb[fn : fn + 5500]
        idx_dns = body.index('.put("port", 53).put("action", "hijack-dns")')
        idx_tg_udp = body.index("appendTelegramVoipUdpRules(rules);")
        idx_quic = body.index('.put("network", "udp").put("port", 443).put("action", "reject")')
        idx_priv = body.index('.put("ip_is_private", true).put("outbound", "direct")')
        idx_tg_tcp = body.index("appendTelegramTcpBridgeRules(rules);")
        idx_udp = body.index('.put("network", "udp").put("outbound", "direct")')
        self.assertTrue(
            idx_dns < idx_tg_udp < idx_quic < idx_priv < idx_tg_tcp < idx_udp,
            "System-DPI sing-box rule order must exempt Telegram VoIP UDP before QUIC reject and forward TG TCP to bridge",
        )
        self.assertIn("buildTelegramBridgeOutbound(\"127.0.0.1\", masqueTelegramPort, null, null)", body)
        self.assertIn("buildTelegramBridgeOutbound(host, port, username, password)", body)

    def test_quic_rejector_and_udp_relays_exempt_telegram_voip_and_stun(self) -> None:
        qr = _read(CORE / "ColgramQuicRejector.java")
        for sym in (
            "public static boolean isStunPacket(",
            "public static boolean isTelegramDcIpv4(",
            "public static boolean isTelegramDcIpv6(",
            "public static boolean isTelegramDcAddress(",
            "public static boolean isTelegramVoipExemptHost(",
            "if (isTelegramDcIpv4(pkt, 16)) return null;",
            "if (isTelegramDcIpv6(pkt, 24)) return null;",
            "if (isStunPacket(pkt, udpPayloadOff, udpPayloadLen)) return null;",
        ):
            self.assertIn(sym, qr, f"Missing QUIC rejector VoIP exemption: {sym}")

        udp_relay = _read(CORE / "ColgramCallUdpRelay.java")
        self.assertIn("ColgramQuicRejector.isTelegramVoipExemptHost(", udp_relay)
        self.assertIn("ColgramQuicRejector.isTelegramDcAddress(", udp_relay)
        self.assertIn("ColgramQuicRejector.isStunPacket(", udp_relay)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        self.assertIn("!ColgramQuicRejector.isTelegramDcAddress(targetAddr.getAddress())", dpi)
        self.assertIn("!ColgramQuicRejector.isStunPacket(data, payloadAt, payloadLen)", dpi)

        masque = _read(CORE / "ColgramMasqueVpnService.java")
        self.assertIn("static boolean shouldDisallowPackage(", masque)
        self.assertNotIn("builder.addDisallowedApplication(getPackageName());", masque)

    def test_dpi_bypass_and_ws_bridge_handle_stock_tg_soft_protect_faketls_and_keepalive(self) -> None:
        dpi = _read(CORE / "ColgramDpiBypass.java")
        for sym in (
            "static boolean isTelegramWebDomain(",
            "static boolean isTelegramWebFrontendIp(",
            "static boolean isTelegramFakeTlsHandshake(",
            "static boolean shouldUseSoftProtectFallback(",
            "static boolean isCoreProductionMtprotoDcIp(",
            "dialFreshForDc(\n                        targetDc, protector, fdProtector, shouldUseSoftProtectFallback(call), redialDeadlineMs);",
            "isTelegramFakeTlsHandshake(telegram, looksTls, sniHost)",
            "dialBudget, 0, 0, sockProt, fdProt, shouldUseSoftProtectFallback(call))",
        ):
            self.assertIn(sym, dpi, f"Missing stock Telegram DPI bypass fix: {sym}")

        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("boolean sysWide = ColgramDpiBypass.activeSystemDpiVpn() != null;", ws)
        self.assertIn("ColgramDpiBypass.cellularKeepaliveMode(sysWide)", ws)

        dc = _read(CORE / "ColgramTelegramDcAddresses.java")
        self.assertIn("private static int dcIdForIpv6Ranges(", dc)
        self.assertIn("if (a == 149 && b == 154 && c >= 160 && c <= 175)", dc)

        dns = _read(CORE / "ColgramLocalDnsProxy.java")
        self.assertIn('"telegram.org"', dns)
        self.assertIn('"t.me"', dns)

    def test_new_files_are_pure_lf(self) -> None:
        for path in (
            TESTS_JAVA / "ColgramCg35StockTgVpnTest.java",
            Path(__file__).resolve(),
        ):
            self.assertTrue(path.is_file(), f"Missing file: {path}")
            self.assertNotIn(b"\r\n", path.read_bytes(), f"File must be pure LF: {path.name}")


if __name__ == "__main__":
    unittest.main()
