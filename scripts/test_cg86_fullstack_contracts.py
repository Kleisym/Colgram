# -*- coding: utf-8 -*-
"""CG86 full-stack contracts: Hotspot/WARP/AnyDesk/YouTube/NEXUS v59/Privacy/CI/OTA."""
from __future__ import annotations

import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg86_network_warp_ui_patches as cg86_net  # noqa: E402
import cg86_ota_updater_patches as cg86_ota  # noqa: E402
import cg86_privacy_hardening_patches as cg86_priv  # noqa: E402

TG_SRC = ROOT / "Telegram-Src"
MSG_REL = "TMessagesProj/src/main/java/org/telegram/messenger"
UI_REL = "TMessagesProj/src/main/java/org/telegram/ui"
TGNET_REL = "TMessagesProj/src/main/java/org/telegram/tgnet"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class TestCg86FullStackContracts(unittest.TestCase):
    def test_01_core_and_ci_contracts(self):
        # Shared network policy
        pol = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramNetworkPolicy.java")
        for sym in (
            "isFailClosedPrivacyActive()",
            "mustForbidSystemDns()",
            "mustForbidDirectClearnet()",
            "isSystemTunnelActive(",
            "isDirectFallbackAllowed(",
        ):
            self.assertIn(sym, pol, sym)

        # WARP & Hotspot fixes
        wmt = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramWarpMasqueTunnel.java")
        for sym in ("markReconnectingUntil(", "isReconnectingMarkerActive(", "setRevokedMarkerForGeneration(", "onCapabilitiesChanged("):
            self.assertIn(sym, wmt, sym)
        wt = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramWarpTunnel.java")
        self.assertIn("ColgramNetworkPolicy.isFailClosedPrivacyActive()", wt)

        # System bypass fixes
        dpi = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramDpiBypass.java")
        self.assertIn("MAX_SYSTEM_WIDE_WORKER_THREADS = 512;", dpi)
        self.assertIn("SYSTEM_WIDE_NON_TG_HANDSHAKE_CAP = 96;", dpi)
        self.assertIn("shouldProactivelyRouteViaMasque(", dpi)
        self.assertIn("recordMasqueL3Failover(", dpi)
        self.assertIn("MasqueH2Engine.isHealthyForUserUi()", dpi)
        nd = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramNativeDesync.java")
        self.assertIn("if (isPq && origSldMid > 0)", nd)
        self.assertNotIn("origSldMid > 1800", nd)
        pb = _read(ROOT / "colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java")
        self.assertIn("masque-udp", pb)
        self.assertIn("anydesk.com", pb)
        self.assertNotIn("enableIpv6 ? 1280 : 4096", pb)

        # Connection settings UI
        orb = _read(SCRIPTS / "templates/ColgramGlobalOrbController.java")
        self.assertIn("ProxyListActivity", orb)

        # Dynamic CI build-colgram.yml & automated upstream-check.yml
        bc = _read(ROOT / ".github/workflows/build-colgram.yml")
        self.assertNotIn('lib/arm64-v8a/libtmessages.49.so', bc.split("entries")[0] if False else bc.replace("config/telegram-native.json", ""))
        self.assertIn("next_ci", bc)
        self.assertIn("needs: [host-verify, build-main, build-koliti]", bc)
        self.assertNotIn("cron:", bc)
        uc = _read(ROOT / ".github/workflows/upstream-check.yml")
        self.assertIn("scripts/rebase_upstream.py", uc)
        self.assertIn("COLGRAM_CONSOLIDATED_PATCH", uc)
        self.assertIn("compileAfatReleaseJavaWithJavac", uc)

        # apply-patches.py wiring
        ap = _read(SCRIPTS / "apply-patches.py")
        for sym in (
            "COLGRAM_CONSOLIDATED_PATCH",
            "cg86_network_warp_ui_patches",
            "cg86_privacy_hardening_patches",
            "cg86_ota_updater_patches",
            "optional_missed",
        ):
            self.assertIn(sym, ap, sym)

    def test_02_nexus_v59_frontier_and_native_binaries(self):
        cmake = _read(ROOT / "vendor/colgram-llama/cpp/CMakeLists.txt")
        self.assertIn("VERSION 59.0.0", cmake)
        self.assertIn("-march=armv8-a", cmake)
        self.assertIn("nexus_quant_i8mm.cpp", cmake)
        jni = _read(ROOT / "vendor/colgram-llama/cpp/colgram_llama_jni.cpp")
        self.assertIn("NEXUS v59.0 FRONTIER", jni)
        eng = _read(ROOT / "vendor/colgram-llama/cpp/nexus/nexus_engine.cpp")
        self.assertIn("MADV_SEQUENTIAL", eng)
        self.assertIn("inject_think_close_inpass", eng)

        libomp = ROOT / "vendor/colgram-llama/src/main/jniLibs/arm64-v8a/libomp.so"
        self.assertTrue(libomp.is_file(), "libomp.so must stay packaged")
        for abi in ("arm64-v8a", "x86_64"):
            so = ROOT / "vendor/colgram-llama/src/main/jniLibs" / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            data = so.read_bytes()
            self.assertEqual(data[:4], b"\x7fELF", f"Not ELF: {so}")
            self.assertIn(b"NEXUS v59.0 FRONTIER", data, f"Stale .so banner in {abi}")
            self.assertNotIn(b"libllama.so", data, f"Unexpected libllama ref in {abi}")
            self.assertNotIn(b"libggml.so", data, f"Unexpected libggml ref in {abi}")

    def test_03_eol_discipline_and_rebase_cli(self):
        for rel in (
            "colgram-core/src/main/java/org/colgram/core/ColgramNetworkPolicy.java",
            "scripts/cg86_network_warp_ui_patches.py",
            "scripts/cg86_privacy_hardening_patches.py",
            "scripts/cg86_ota_updater_patches.py",
            "scripts/rebase_upstream.py",
            "scripts/test_cg86_fullstack_contracts.py",
            "tests/java/org/colgram/core/ColgramCg86FullStackTest.java",
            ".github/workflows/upstream-check.yml",
            ".github/workflows/build-colgram.yml",
        ):
            self.assertNotIn(b"\r", (ROOT / rel).read_bytes(), f"CR found in LF file: {rel}")

        if os.name == "nt":
            for rel in (
                "scripts/templates/ColgramNativeColemailerBridge.java",
                "scripts/templates/ColgramUiKit.java",
                "scripts/templates/ColgramGlobalOrbController.java",
                "scripts/templates/ColgramGuestProxyService.java",
                "scripts/templates/ColgramAiActivity.java",
                "scripts/templates/ColgramAiSheet.java",
                "scripts/templates/ColgramVersionsActivity.java",
            ):
                raw = (ROOT / rel).read_bytes()
                crlf = raw.count(b"\r\n")
                bare = raw.count(b"\n") - crlf
                self.assertGreater(crlf, 0, f"Expected CRLF template: {rel}")
                self.assertEqual(0, bare, f"Bare LF in Windows CRLF template: {rel}")

        res = subprocess.run(
            [sys.executable, str(SCRIPTS / "rebase_upstream.py"), "--help"],
            capture_output=True, text=True, check=False,
        )
        self.assertEqual(0, res.returncode, res.stderr)
        for flag in ("--old-commit", "--new-commit", "--patch", "--out-patch", "--report-json"):
            self.assertIn(flag, res.stdout)

    def test_04_cg86_patchers_two_pass_idempotency(self):
        rels = (
            f"{UI_REL}/ProxyListActivity.java",
            f"{UI_REL}/LaunchActivity.java",
            f"{MSG_REL}/ApplicationLoader.java",
            f"{MSG_REL}/voip/VoIPService.java",
            f"{TGNET_REL}/ConnectionsManager.java",
            "TMessagesProj/src/main/AndroidManifest.xml",
            "TMessagesProj_AppStandalone/src/main/AndroidManifest.xml",
        )
        if not TG_SRC.is_dir() or not all((TG_SRC / rel).is_file() for rel in rels):
            self.skipTest("Telegram-Src target files absent")

        with tempfile.TemporaryDirectory(prefix="cg86-idemp-") as tmp:
            work = pathlib.Path(tmp)
            for rel in rels:
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            misses: list[str] = []

            def _strict_eol_patcher(filepath, target, replacement, desc=""):
                if not os.path.isfile(filepath):
                    misses.append(f"MISSING:{desc}")
                    return False
                with open(filepath, "r", encoding="utf-8", errors="ignore", newline="") as fh:
                    raw = fh.read()
                eol = "\r\n" if "\r\n" in raw else "\n"
                norm = raw.replace("\r\n", "\n")
                old_n = target.replace("\r\n", "\n")
                new_n = replacement.replace("\r\n", "\n")
                if new_n == old_n or new_n in norm:
                    return False
                if old_n not in norm:
                    misses.append(desc)
                    return False
                with open(filepath, "w", encoding="utf-8", newline="") as fh:
                    fh.write(norm.replace(old_n, new_n, 1).replace("\n", eol))
                return True

            for mod in (cg86_net, cg86_priv, cg86_ota):
                mod.apply(str(work), eol_patch_fn=_strict_eol_patcher)
            self.assertEqual([], misses, f"CG86 pass-1 misses: {misses}")
            shas_p1 = {rel: _sha256(work / rel) for rel in rels}

            for mod in (cg86_net, cg86_priv, cg86_ota):
                c2 = mod.apply(str(work), eol_patch_fn=_strict_eol_patcher)
                self.assertEqual(0, c2, f"Pass-2 mutated files in {mod.__name__}")
            self.assertEqual([], misses, f"CG86 pass-2 misses: {misses}")
            for rel in rels:
                self.assertEqual(shas_p1[rel], _sha256(work / rel), f"Pass-2 SHA drifted on {rel}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
