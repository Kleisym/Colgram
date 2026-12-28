# -*- coding: utf-8 -*-
"""Contract tests for CG75: Koliti/NEXUS performance, zero-copy mmap, L2 async vault, and background reply UX."""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE_DIR = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
JNI_CPP = ROOT / "vendor" / "colgram-llama" / "cpp" / "colgram_llama_jni.cpp"
SO_ROOT = ROOT / "vendor" / "colgram-llama" / "src" / "main" / "jniLibs"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg75KolitiPerfBgContracts(unittest.TestCase):
    def test_01_native_cpp_cg75_perf_fixes(self):
        cpp = _read(JNI_CPP)
        self.assertEqual(0, JNI_CPP.read_bytes().count(b"\r"), "colgram_llama_jni.cpp must stay pure LF")
        # Zero-copy mmap weights (stop KleidiAI Q6_K->Q8_0 expansion)
        self.assertIn("mparams.use_extra_bufts = false;", cpp)
        # SAM disabled by default + n_rs_seq gated on SAM
        self.assertRegex(cpp, r"g_nexus_sam_enabled\s*=\s*false\s*;")
        self.assertIn("cparams.n_ubatch = 512;", cpp)
        self.assertIn("setpriority(PRIO_PROCESS, 0, -4)", cpp)
        self.assertIn("NiceBoostGuard", cpp)
        # Raw v2 async L2 vault (no ZEXP BF16 encode or fsync blocking TTFT)
        self.assertNotIn("nexus_zexp_compact_encode_bf16(", cpp)
        self.assertNotIn("::fsync(", cpp)
        self.assertIn("g_vault_writer_thread", cpp)
        self.assertIn("g_sys_snapshots", cpp)
        # Preserve CG20 JNI contract markers
        for tok in (
            "nativeInitFromFd",
            "fdopen(",
            "fseeko(",
            "llama_model_load_from_file_ptr(g_model_fp",
            "% 32",
            "std::fclose(g_model_fp)",
            "std::call_once(g_backend_once",
            "const bool hadVision = !rawBitmaps.empty();",
            "if (!hadVision)",
            "0x10FFFFu",
            "native_init_impl",
        ):
            self.assertIn(tok, cpp, f"Missing CG20 JNI token: {tok}")

    def test_02_rebuilt_native_libs_present_and_mirrored(self):
        for abi in ("arm64-v8a", "x86_64"):
            so = SO_ROOT / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            self.assertGreater(so.stat().st_size, 5_000_000, f"Unexpectedly small {so}")
            mirror = ROOT / "Telegram-Src" / "colgram-llama" / "src" / "main" / "jniLibs" / abi / "libcolgram_llama.so"
            if mirror.is_file():
                self.assertEqual(so.read_bytes(), mirror.read_bytes(), f"Mirror mismatch for {abi}")

    def test_03_shared_core_zero_koliti_imports_and_mirrors(self):
        for name in ("ColgramForegroundService.java", "ColgramNotificationCenter.java"):
            p = CORE_DIR / name
            txt = _read(p)
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{name} must stay pure LF")
            for forbidden in ("ColgramAiEngine", "ColgramAiChatStore", "ColgramAiConfig", "ColgramAiModels"):
                self.assertNotIn(f"import org.colgram.core.{forbidden}", txt, f"{name} must not import {forbidden}")
            mirror = ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / name
            if mirror.is_file():
                self.assertEqual(p.read_bytes(), mirror.read_bytes(), f"Mirror mismatch for {name}")

    def test_04_engine_sheet_orb_and_split_patch_contracts(self):
        cfg = _read(CORE_DIR / "ColgramAiConfig.java")
        self.assertIn("KEY_NEXUS_SAM_DRAFT, false", cfg)

        eng = _read(CORE_DIR / "ColgramAiEngine.java")
        for sym in (
            "class ActiveGenerationSnapshot",
            "interface GenerationObserver",
            "detachSheetUi(",
            "attachSheetUi(",
            "markReplyPersisted(",
            "setHistoryForSession(",
            "onAppPausedWhileGenerating(",
            "scheduleBackgroundGraceUnload(",
            "nativeRenderedTurns",
            "warmingUp",
        ):
            self.assertIn(sym, eng, sym)

        sheet = _read(SCRIPTS / "templates" / "ColgramAiSheet.java")
        self.assertIn("showForSession(", sheet)
        self.assertIn("detachSheetUi(", sheet)
        self.assertIn("attachToLiveGeneration(", sheet)
        self.assertIn("markReplyPersisted(", sheet)
        self.assertIn("setHistoryForSession(", sheet)
        self.assertIn("postOnAnimation(", sheet)
        self.assertNotIn("AlertDialog.Builder", sheet)

        orb = _read(SCRIPTS / "templates" / "ColgramAiOrbView.java")
        self.assertIn("setUnreadCount(", orb)

        ctrl = _read(SCRIPTS / "templates" / "ColgramGlobalOrbController.java")
        self.assertIn("addGenerationObserver(", ctrl)
        self.assertIn("onAppPausedWhileGenerating(", ctrl)
        self.assertIn("showForSession(", ctrl)
        self.assertEqual(
            1,
            ctrl.count("Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()"),
            "ColgramGlobalOrbController animators check count locked at 1",
        )

        split = _read(SCRIPTS / "koliti_split_patches.py")
        self.assertIn("colgram-cg75-open-koliti-extra", split)
        self.assertIn("colgram-cg75-trim-grace-koliti", split)
        self.assertIn("scheduleBackgroundGraceUnload", split)


if __name__ == "__main__":
    unittest.main()
