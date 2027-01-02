"""CG16 contract and convergence tests for fast L3 cold-start & ProxyList/TextCheckCell UI polish."""
from __future__ import annotations

import contextlib
import importlib.util
import io
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

import sys

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import bypass_bg_patches  # noqa: E402
import koliti_split_patches  # noqa: E402
from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS  # noqa: E402


CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_CORE = ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = SCRIPTS / "templates"
TG_UI = ROOT / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "ui"
PROXY_REL = Path("TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java")


def _extract_method(source: str, signature: str) -> str:
    start = source.index(signature)
    brace = source.index("{", start)
    depth = 0
    for idx in range(brace, len(source)):
        ch = source[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[start : idx + 1]
    raise AssertionError(f"Unclosed brace for {signature}")


def _eol_patch(filepath: str, old: str, new: str, desc: str, misses: list[str]) -> None:
    p = Path(filepath)
    if not p.is_file():
        return
    raw = p.read_text(encoding="utf-8", errors="ignore")
    eol = "\r\n" if "\r\n" in raw else "\n"
    norm = raw.replace("\r\n", "\n")
    old_n = old.replace("\r\n", "\n")
    new_n = new.replace("\r\n", "\n")
    if old_n != new_n and new_n in norm and old_n not in norm:
        return
    if old_n not in norm:
        misses.append(desc)
        return
    if old_n == new_n:
        return
    updated = norm.replace(old_n, new_n, 1)
    if eol == "\r\n":
        updated = updated.replace("\n", "\r\n")
    p.write_text(updated, encoding="utf-8", newline="")


class Cg16ColgramContractsTest(unittest.TestCase):
    def test_a1_core_mirrors_and_fast_l3_contracts(self):
        for fname in (
            "ColgramDpiBypass.java",
            "ColgramProxyManager.java",
            "ColgramSocks5Codec.java",
            "ColgramTelegramWsBridge.java",
        ):
            self.assertEqual(
                (CORE / fname).read_bytes(),
                (TG_CORE / fname).read_bytes(),
                f"Mirror mismatch for {fname}",
            )

        dpi = (CORE / "ColgramDpiBypass.java").read_text(encoding="utf-8")
        self.assertIn("L3_CELLULAR_SYN_PROBE_TIMEOUT_MS = 1800", dpi)
        self.assertIn("STREAM_COPY_BUFFER_BYTES = 32768", dpi)
        self.assertIn("L3_SEARCH_EXHAUSTED_MS = 10_000L", dpi)
        self.assertNotIn("SOCKET_BUFFER_BYTES", dpi)
        probe_fn = _extract_method(dpi, "public static boolean probeStrictL3WhitelistStatus()")
        self.assertIn("RU_WHITELIST_FALLBACK_IPS", probe_fn)
        race_fn = _extract_method(dpi, "private static ColdRaceResult raceColdRawAndWs(final String destHost, final int destPort,\n"
                                       "                                                   final long generation, final int dcBucket,\n"
                                       "                                                   final boolean isMedia, final boolean skipBackoff,\n"
                                       "                                                   final long wsHeadStartMs, final CallListener call,\n"
                                       "                                                   final long wallDeadlineMs)")
        self.assertIn("triggerL3WhitelistProbeAsync();", race_fn)
        self.assertIn("1_350L", race_fn)
        self.assertIn("strictL3WhitelistDetected", race_fn)
        pipe_fn = _extract_method(dpi, "private static void pipeViaL3Relay(")
        # Inspect full overload taking 10 arguments (boolean mainDc, String targetHost, int targetPort)
        idx = dpi.index("private static void pipeViaL3Relay(final Socket client, final Socket relayDest,\n"
                        "                                       final CallListener call, final long generation,\n"
                        "                                       final byte[] initialPayload, final int initialLen,\n"
                        "                                       final boolean telegramTarget, final boolean mainDc,\n"
                        "                                       final String targetHost, final int targetPort)")
        pipe_full = _extract_method(dpi[idx:], "private static void pipeViaL3Relay(")
        self.assertIn("else if (!telegramTarget)", pipe_full)
        self.assertIn("TCP_IO_BUFFER_BYTES = 262_144", dpi)
        self.assertIn("HIGH_SPEED_TCP_IO_BUFFER_BYTES = 524_288", dpi)
        tune_fn = _extract_method(dpi, "private static void tuneSocketBuffers(Socket s)")
        self.assertIn("setReceiveBufferSize(HIGH_SPEED_TCP_IO_BUFFER_BYTES)", tune_fn)
        self.assertIn("setSendBufferSize(HIGH_SPEED_TCP_IO_BUFFER_BYTES)", tune_fn)

        wss = (CORE / "ColgramTelegramWsBridge.java").read_text(encoding="utf-8")
        edge_fn = _extract_method(wss, "private static DialedTcp connectEdgeRace(")
        self.assertNotIn("setReceiveBufferSize(262144)", edge_fn)
        self.assertNotIn("setSendBufferSize(262144)", edge_fn)
        self.assertIn("WS_STREAM_BUFFER_BYTES = 65_536", wss)
        self.assertIn("new BufferedOutputStream(rawOut, WS_STREAM_BUFFER_BYTES)", wss)

        pm = (CORE / "ColgramProxyManager.java").read_text(encoding="utf-8")
        socks_top = pm.split("private static final String[] PROXY_SOURCES_SOCKS = {", 1)[1].split("};", 1)[0]
        self.assertIn("fastly.jsdelivr.net", socks_top[:160])
        self.assertIn("https://cdn.jsdelivr.net/gh/proxifly/free-proxy-list@main/proxies/protocols/socks5/data.txt", socks_top)
        load_fn = _extract_method(pm, "private static void loadRemembered()")
        self.assertIn("relay.rttMs = -1;", load_fn)
        self.assertIn("p.socksConnectOk = false;", load_fn)

    def test_a2_ui_polish_and_proxylist_contracts(self):
        chrome = (TEMPLATES / "ColgramMenuChrome.java").read_text(encoding="utf-8")
        self.assertIn("public static void applyCheckIcon(TextCheckCell cell, int iconColor, int iconRes, boolean wrapTitle)", chrome)
        self.assertIn("applyCheckIcon(cell, iconColor, iconRes, true);", chrome)
        self.assertIn("setPadding(dp(12), dp(10), dp(12), dp(8));", chrome)

        uikit = (TEMPLATES / "ColgramUiKit.java").read_text(encoding="utf-8")
        self.assertIn("setPadding(dp(12), dp(6), dp(12), dp(8));", uikit)

        csa = (TEMPLATES / "ColgramSettingsActivity.java").read_text(encoding="utf-8")
        self.assertIn("checkCell.setColgramWrapTitle(true);", csa)

        tcc = (TG_UI / "Cells" / "TextCheckCell.java").read_text(encoding="utf-8")
        self.assertIn("// colgram-textcheck-dynamic-layout-v2", tcc)
        self.assertIn("boolean colgramHasValue = !TextUtils.isEmpty(valueTextView.getText());", tcc)
        self.assertIn("AndroidUtilities.dp(64)", tcc)
        self.assertIn("AndroidUtilities.dp(padding)", tcc)

        rp = (SCRIPTS / "release_publish.py").read_text(encoding="utf-8")
        self.assertIn("NetBypass v6.1", rp)
        self.assertNotIn("NetBypass v6.0", rp)

        inc = (TEMPLATES / "ProxyListWarpControls.java.inc").read_text(encoding="utf-8")
        self.assertNotIn("Toast.makeText", inc)
        self.assertNotIn("AlertDialog", inc)
        self.assertIn("useProxyRow == position", inc)
        self.assertIn("colgramSubscriptionShadowRow", inc)

    def test_a2_proxylist_two_pass_convergence_from_010_and_ci206(self):
        tg_src = ROOT / "Telegram-Src"
        if not tg_src.is_dir():
            self.skipTest("Telegram-Src not cloned")
        live_proxy = tg_src / PROXY_REL
        live_text = live_proxy.read_text(encoding="utf-8")
        for sym in (
            "colgramSubscriptionShadowRow = -1;",
            "colgramUseProxySubtitle()",
            "colgramSeedLastRouteState()",
            "useProxyRow == position",
            "boolean turnOff = colgramRemoteProxyEnabled() || org.colgram.core.ColgramProxyManager.isProxySelectionPending();",
            "useProxyShadowRow = -1;",
            "return -27;",
            "cell.updateStatus();",
            "view.setTag(RecyclerListView.TAG_NOT_SECTION);",
            "LiveTelemetryCardView) ch).bindTheme()",
        ):
            self.assertIn(sym, live_text, sym)
        self.assertNotIn("FLAG_CELLBACKGROUNDCOLOR", live_text)
        self.assertNotIn("android.widget.Toast.makeText", live_text)

        ap_spec = importlib.util.spec_from_file_location("apply_patches_cg16", SCRIPTS / "apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        # 1. Clean 010-consolidated baseline + bypass_bg_patches + telemetry -> 2-pass convergence
        import json as _json
        _pinned_ver = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))["telegram_version"]
        patch_010 = (ROOT / "patches" / f"010-colgram-{_pinned_ver}-consolidated.patch").read_text(
            encoding="utf-8", errors="ignore"
        )
        hdr = f"diff --git a/{PROXY_REL.as_posix()} b/{PROXY_REL.as_posix()}"
        start_hunk = patch_010.index(hdr)
        next_diff = patch_010.find("\ndiff --git ", start_hunk + len(hdr))
        proxy_hunk = patch_010[start_hunk : (next_diff + 1 if next_diff >= 0 else len(patch_010))]
        pristine_proxy = subprocess.check_output(
            ["git", "-C", str(tg_src), "show", f"HEAD:{PROXY_REL.as_posix()}"],
        )

        with tempfile.TemporaryDirectory() as tmp010:
            t010 = Path(tmp010)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = t010 / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(tg_src / rel, dst)
            p010 = t010 / PROXY_REL
            p010.write_bytes(pristine_proxy)
            subprocess.run(["git", "-C", str(t010), "init", "-q"], check=True)
            subprocess.run(
                ["git", "-C", str(t010), "apply", "-"],
                input=proxy_hunk.encode("utf-8"),
                check=True,
            )
            ap.PATCH_MISSES.clear()
            import cg29_fixes_patches
            import cg34_guides_patches
            import cg34_net_theme_patches
            import cg36_warp_ui_patches
            with contextlib.redirect_stdout(io.StringIO()):
                bypass_bg_patches.apply(str(t010), ap.patch_file, ap._patch_file_eol)
                koliti_split_patches._configure_proxy_list_telemetry(str(t010), ap._patch_file_eol)
                cg29_fixes_patches._patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg34_net_theme_patches._patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg34_guides_patches.patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg36_warp_ui_patches.apply(str(t010), ap._patch_file_eol)
                import cg78_pin_and_proxy_patches  # noqa: E402
                import cg86_network_warp_ui_patches  # noqa: E402
                cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg86_network_warp_ui_patches._patch_proxy_list_activity(str(t010 / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"010 pass 1 misses: {ap.PATCH_MISSES}")
            pass1_010 = p010.read_text(encoding="utf-8")
            ap.PATCH_MISSES.clear()
            with contextlib.redirect_stdout(io.StringIO()):
                bypass_bg_patches.apply(str(t010), ap.patch_file, ap._patch_file_eol)
                koliti_split_patches._configure_proxy_list_telemetry(str(t010), ap._patch_file_eol)
                cg29_fixes_patches._patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg34_net_theme_patches._patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg34_guides_patches.patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg36_warp_ui_patches.apply(str(t010), ap._patch_file_eol)
                cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(t010), ap._patch_file_eol)
                cg86_network_warp_ui_patches._patch_proxy_list_activity(str(t010 / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"010 pass 2 misses: {ap.PATCH_MISSES}")
            pass2_010 = p010.read_text(encoding="utf-8")
            self.assertEqual(pass1_010, pass2_010)

        # 2. Live ci206 Telegram-Src baseline -> 2-pass convergence & exact match with clean 010 result
        with tempfile.TemporaryDirectory() as tmp206:
            t206 = Path(tmp206)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = t206 / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(tg_src / rel, dst)
            p206 = t206 / PROXY_REL
            ap.PATCH_MISSES.clear()
            with contextlib.redirect_stdout(io.StringIO()):
                bypass_bg_patches.apply(str(t206), ap.patch_file, ap._patch_file_eol)
                koliti_split_patches._configure_proxy_list_telemetry(str(t206), ap._patch_file_eol)
                cg29_fixes_patches._patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg34_net_theme_patches._patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg34_guides_patches.patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg36_warp_ui_patches.apply(str(t206), ap._patch_file_eol)
                cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg86_network_warp_ui_patches._patch_proxy_list_activity(str(t206 / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"ci206 pass 1 misses: {ap.PATCH_MISSES}")
            pass1_206 = p206.read_text(encoding="utf-8")
            with contextlib.redirect_stdout(io.StringIO()):
                bypass_bg_patches.apply(str(t206), ap.patch_file, ap._patch_file_eol)
                koliti_split_patches._configure_proxy_list_telemetry(str(t206), ap._patch_file_eol)
                cg29_fixes_patches._patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg34_net_theme_patches._patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg34_guides_patches.patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg36_warp_ui_patches.apply(str(t206), ap._patch_file_eol)
                cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(t206), ap._patch_file_eol)
                cg86_network_warp_ui_patches._patch_proxy_list_activity(str(t206 / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"ci206 pass 2 misses: {ap.PATCH_MISSES}")
            self.assertEqual(pass1_206, p206.read_text(encoding="utf-8"))
            self.assertEqual(pass1_206, live_text)
            self.assertEqual(
                pass1_010.replace("\r\n", "\n"),
                pass1_206.replace("\r\n", "\n"),
                "010+telemetry and ci206 ProxyListActivity must converge byte-identically",
            )


if __name__ == "__main__":
    unittest.main()
