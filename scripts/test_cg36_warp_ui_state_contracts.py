"""Contract tests for Colgram CG36 Final WARP State-Machine & UI Control Fix.

Verifies:
1. Zombie "Подключено" prevention across ColgramWarpState, ColgramMasqueVpnService,
   ColgramWarpMasqueTunnel, and ColgramWarpTunnel (process PID liveness, VPN permission &
   TRANSPORT_VPN liveness, heartbeat TTL, data-plane TX-without-RX blackout detection,
   RECONNECTING transition, pump EOF handling, offline network loss handling).
2. Stuck/disabled WARP button prevention across ProxyListWarpControls.java.inc,
   ColgramSettingsActivity.java, and cg36_warp_ui_patches.py (zero disabled/greyed lock,
   explicit setEnabled(true)/setAlpha(1.0f), 250ms debounce, unconditional cancel on tap
   in active/connecting/reconnecting/zombie states, off-queue daemon stop thread, and
   warpOperationsGate.finish(token) cleanup on early exits).
3. Real 2-pass idempotent, EOL-preserving dry-run of cg36_warp_ui_patches.py on TEMP copies
   of BOTH pinned 12.10.6 ProxyListActivity.java and pristine HEAD + patch_proxylist_warp.py.
"""
from __future__ import annotations

import contextlib
import hashlib
import importlib.util
import io
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
TEMPLATES = ROOT / "scripts/templates"
TG_SRC = ROOT / "Telegram-Src"
PROXY_REL = "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg34_settings_patches  # noqa: E402
import cg36_warp_ui_patches  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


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


def _make_eol_recorder(misses: list[str], rewrites: list[str]):
    def _patch_eol(path: str, old: str, new: str, label: str) -> bool:
        raw = Path(path).read_bytes()
        eol = "\r\n" if b"\r\n" in raw else "\n"
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        old_n = old.replace("\r\n", "\n")
        new_n = new.replace("\r\n", "\n")
        if new_n in norm:
            return False
        if old_n not in norm:
            misses.append(label)
            return False
        updated = norm.replace(old_n, new_n, 1).replace("\n", eol)
        Path(path).write_bytes(updated.encode("utf-8"))
        rewrites.append(label)
        return True

    return _patch_eol


class Cg36WarpUiStateContractsTest(unittest.TestCase):
    def test_core_warp_state_and_liveness_contracts(self) -> None:
        state_src = _read(CORE / "ColgramWarpState.java")
        for sym in (
            "RECONNECTING = 4",
            "BLACKOUT_MIN_TX_DELTA = 6L",
            "BLACKOUT_IMMEDIATE_TX_DELTA = 20L",
            "BLACKOUT_STRIKE_LIMIT = 2",
            "UI_CLICK_DEBOUNCE_MS = 250L",
            "public synchronized void recordServicePid(",
            "public synchronized boolean invalidateIfUnhealthy(",
            "public static int evaluateDataPlaneHealth(",
            "public static boolean isControlEnabledForState(",
            "public static boolean shouldIgnoreRapidTap(",
            "public static boolean shouldCancelOnTap(",
        ):
            self.assertIn(sym, state_src, f"Missing ColgramWarpState symbol: {sym}")

        svc_src = _read(CORE / "ColgramMasqueVpnService.java")
        for sym in (
            "static long[] parseNativeCapsuleCounters(",
            "private boolean isTunAlive()",
            "hasAuthoritativeExternalVpn()",
            "isRevokedMarkerSet()",
            "android.net.Network bestPhys = cm != null ? findBestPhysicalNetwork(cm) : null;",
            "if (cm != null && bestPhys == null)",
            "ColgramWarpState.evaluateDataPlaneHealth(",
            "ColgramWarpState.RECONNECTING",
            "cleanupScheduled.getAndSet(false)",
            "data.putInt(\"pid\", android.os.Process.myPid())",
            "throw new java.io.EOFException(\"VPN-интерфейс WARP закрыт\")",
        ):
            self.assertIn(sym, svc_src, f"Missing ColgramMasqueVpnService liveness fix: {sym}")
        # Old silent drop bug on dialing during reconnect must be gone!
        self.assertNotIn('if ("dialing".equals(stage) && !"enrolling".equals(startupStage)) return;', svc_src)
        self.assertNotIn("VpnService.prepare(", svc_src)

        masque_tun = _read(CORE / "ColgramWarpMasqueTunnel.java")
        for sym in (
            "static boolean isMasqueProcessAlive(",
            "static boolean isAndroidVpnInterfaceLive(",
            "public static boolean verifyLiveState(",
            "public static boolean isReconnecting()",
            "handleZombieUpCleared(",
            "NetworkCapabilities.TRANSPORT_VPN",
            "hasAuthoritativeExternalVpn(ctx)",
            "hasRevokedMarker(",
            "code == ColgramWarpState.RECONNECTING",
        ):
            self.assertIn(sym, masque_tun, f"Missing ColgramWarpMasqueTunnel liveness check: {sym}")
        self.assertNotIn("VpnService.prepare(", masque_tun)

        warp_tun = _read(CORE / "ColgramWarpTunnel.java")
        for sym in (
            "public static void verifyLiveState(Context ctx)",
            "public static void stop(Context ctx)",
            "public static boolean isReconnecting()",
            "static boolean hasWireguardRxMovement(",
            "static boolean isWireguardBlackoutSample(",
        ):
            self.assertIn(sym, warp_tun, f"Missing ColgramWarpTunnel fix: {sym}")
        failover_body = _extract_method(warp_tun, "public static void engageBypassFailover(")
        self.assertIn("ColgramWarpMasqueTunnel.cancelPendingStart()", failover_body)
        self.assertIn("masqueSession = false;", failover_body)
        self.assertIn("ColgramConfig.setWarpEnabled(false);", failover_body)

    def test_ui_warp_controls_never_disable_and_reconcile_live_state(self) -> None:
        inc_src = _read(TEMPLATES / "ProxyListWarpControls.java.inc")
        for sym in (
            "private long colgramLastWarpTapMs;",
            "ColgramWarpTunnel.verifyLiveState(getContext())",
            "ColgramWarpState.shouldIgnoreRapidTap(",
            "ColgramWarpState.shouldCancelOnTap(",
            "private void toggleWarpFromProxyScreen()",
            "checkCell.setEnabled(true);",
            "checkCell.setAlpha(1.0f);",
            "ColgramWarpTunnel.stop(context);",
            "ColgramProxyManager.ensureLocalBaseRoute(context);",
            "ColgramWarpTunnel.isReconnecting()",
        ):
            self.assertIn(sym, inc_src, f"Missing ProxyListWarpControls invariant: {sym}")
        self.assertNotIn("setEnabled(false)", inc_src)

        settings_src = _read(TEMPLATES / "ColgramSettingsActivity.java")
        for sym in (
            "private long lastWarpTapElapsedMs;",
            "ColgramWarpTunnel.verifyLiveState(",
            "ColgramWarpState.shouldIgnoreRapidTap(lastWarpTapElapsedMs, now)",
            "ColgramWarpState.shouldCancelOnTap(",
            "ColgramWarpTunnel.stop(application);",
            "ColgramProxyManager.ensureLocalBaseRoute(application);",
            "ColgramWarpTunnel.isReconnecting()",
            "detailCell.setEnabled(true);",
            "detailCell.setAlpha(1.0f);",
        ):
            self.assertIn(sym, settings_src, f"Missing ColgramSettingsActivity invariant: {sym}")
        # Verify onResume refreshes cloudflareWarpRow & reconciles live state via buildVisibleNetworkState()
        on_resume = _extract_method(settings_src, "public void onResume()")
        self.assertIn("buildVisibleNetworkState()", on_resume)
        self.assertTrue(
            "if (cloudflareWarpRow >= 0) safeNotifyItemChanged(cloudflareWarpRow);" in on_resume
            or "if (cloudflareWarpRow >= 0) listAdapter.notifyItemChanged(cloudflareWarpRow);" in on_resume,
            "onResume must refresh cloudflareWarpRow",
        )

        # Ensure cg34_settings_patches (invoked unconditionally by apply-patches.py after
        # cg34_net_theme_patches, even on pinned 12.10.6 builds) invokes cg36_warp_ui_patches
        cg34_src = _read(SCRIPTS / "cg34_settings_patches.py")
        self.assertIn("from cg36_warp_ui_patches import apply as apply_cg36_warp_ui_patches", cg34_src)
        self.assertIn("apply_cg36_warp_ui_patches(repo_path, eol_patch_fn=eol_patch_fn)", cg34_src)

    def test_cg36_warp_ui_patches_two_pass_idempotent_on_pinned_and_legacy_proxylist(self) -> None:
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src workspace not present")
        live_proxy = TG_SRC / PROXY_REL
        self.assertTrue(live_proxy.is_file(), "Missing live ProxyListActivity.java")

        # 1. Pinned 12.10.6 ProxyListActivity.java temp-copy dry-run (Pass 1 + Pass 2)
        with tempfile.TemporaryDirectory(prefix="cg36-warp-pinned-") as tmp:
            tmp_root = Path(tmp)
            dst = tmp_root / PROXY_REL
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(live_proxy, dst)
            orig_crlf = b"\r\n" in dst.read_bytes()

            misses1: list[str] = []
            rewrites1: list[str] = []
            cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses1, rewrites1))
            self.assertEqual(misses1, [], f"Pinned Pass 1 misses: {misses1}")

            raw1 = dst.read_bytes()
            sha1 = _sha256(dst)
            has_crlf = b"\r\n" in raw1
            has_bare_lf = b"\n" in raw1.replace(b"\r\n", b"")
            self.assertFalse(has_crlf and has_bare_lf, "Pinned Pass 1 introduced mixed EOLs")
            self.assertEqual(has_crlf, orig_crlf, "Pinned Pass 1 changed EOL style")

            text1 = raw1.decode("utf-8").replace("\r\n", "\n")
            for marker in (
                "// COLGRAM_CG36_WARP_POLL_SYNC = 1",
                "// COLGRAM_CG36_WARP_SEED_SYNC = 1",
                "// COLGRAM_CG36_WARP_ROW_SYNC = 1",
                "// COLGRAM_CG36_WARP_CONTROLS = 1",
                "// COLGRAM_CG36_WARP_CLICK = 1",
                "// COLGRAM_CG36_WARP_BIND = 1",
                "// COLGRAM_CG36_WARP_PAYLOAD = 1",
                "// COLGRAM_CG36_WARP_ATTACH = 1",
                "toggleWarpFromProxyScreen();",
                "ColgramWarpTunnel.verifyLiveState(getContext());",
                "// COLGRAM_CG36_WARP_NO_AUTO_RECOVER = 1",
                "ColgramWarpTunnel.engageBypassFailover(context, error, false);",
                "checkCell.setEnabled(true);",
                "checkCell.setAlpha(1.0f);",
            ):
                self.assertIn(marker, text1, f"Missing pinned CG36 marker/fix: {marker}")

            misses2: list[str] = []
            rewrites2: list[str] = []
            changed2 = cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses2, rewrites2))
            self.assertFalse(changed2, "Pinned Pass 2 must be strictly idempotent")
            self.assertEqual(misses2, [], f"Pinned Pass 2 misses: {misses2}")
            self.assertEqual(rewrites2, [], f"Pinned Pass 2 rewrites: {rewrites2}")
            self.assertEqual(_sha256(dst), sha1, "Pinned Pass 2 SHA-256 drifted")

        # 2. Legacy pristine HEAD ProxyListActivity.java -> patch_proxylist_warp -> cg36_warp_ui_patches
        spec = importlib.util.spec_from_file_location("patch_proxylist_warp_cg36", SCRIPTS / "patch_proxylist_warp.py")
        ppw = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(ppw)
        pristine = subprocess.check_output(
            ["git", "-C", str(TG_SRC), "show", "HEAD:" + PROXY_REL]
        ).decode("utf-8")
        pristine_voip = subprocess.check_output(
            ["git", "-C", str(TG_SRC), "show", "HEAD:TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java"]
        ).decode("utf-8")
        with tempfile.TemporaryDirectory(prefix="cg36-warp-legacy-") as tmp:
            tmp_root = Path(tmp)
            p_proxy = tmp_root / PROXY_REL
            p_voip = tmp_root / "TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java"
            p_proxy.parent.mkdir(parents=True, exist_ok=True)
            p_voip.parent.mkdir(parents=True, exist_ok=True)
            p_proxy.write_text(pristine, encoding="utf-8", newline="\n")
            p_voip.write_text(pristine_voip, encoding="utf-8", newline="\n")
            with contextlib.redirect_stdout(io.StringIO()):
                ppw.apply(str(tmp_root))
            misses_leg1: list[str] = []
            rewrites_leg1: list[str] = []
            cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses_leg1, rewrites_leg1))
            self.assertEqual(misses_leg1, [], f"Legacy Pass 1 misses: {misses_leg1}")
            sha_leg1 = _sha256(p_proxy)
            misses_leg2: list[str] = []
            rewrites_leg2: list[str] = []
            changed_leg2 = cg36_warp_ui_patches.apply(str(tmp_root), eol_patch_fn=_make_eol_recorder(misses_leg2, rewrites_leg2))
            self.assertFalse(changed_leg2, "Legacy Pass 2 must be strictly idempotent")
            self.assertEqual(misses_leg2, [], f"Legacy Pass 2 misses: {misses_leg2}")
            self.assertEqual(rewrites_leg2, [], f"Legacy Pass 2 rewrites: {rewrites_leg2}")
            self.assertEqual(_sha256(p_proxy), sha_leg1, "Legacy Pass 2 SHA-256 drifted")

    def test_eol_purity_on_all_cg36_warp_files(self) -> None:
        for lf_path in (
            CORE / "ColgramWarpState.java",
            CORE / "ColgramMasqueVpnService.java",
            CORE / "ColgramWarpTunnel.java",
            CORE / "ColgramWarpMasqueTunnel.java",
            CORE / "ColgramWarp.java",
            SCRIPTS / "cg36_warp_ui_patches.py",
            SCRIPTS / "cg34_settings_patches.py",
            Path(__file__).resolve(),
            ROOT / "tests/java/org/colgram/core/ColgramCg35WarpBgStabilityTest.java",
        ):
            raw = lf_path.read_bytes()
            self.assertNotIn(b"\r\n", raw, f"Expected pure LF in {lf_path.name}")
        for crlf_path in (
            TEMPLATES / "ProxyListWarpControls.java.inc",
            TEMPLATES / "ColgramSettingsActivity.java",
        ):
            raw = crlf_path.read_bytes()
            has_crlf = b"\r\n" in raw
            has_bare_lf = b"\n" in raw.replace(b"\r\n", b"")
            self.assertFalse(has_crlf and has_bare_lf, f"Mixed CRLF/LF in {crlf_path.name}")


if __name__ == "__main__":
    unittest.main()
