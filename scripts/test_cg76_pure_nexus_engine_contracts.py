# -*- coding: utf-8 -*-
"""Contract tests for CG76: 100% Pure-NEXUS v32 native engine and lock-free Koliti Studio ANR fix."""
from __future__ import annotations

import pathlib
import re
import shutil
import subprocess
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
VENDOR_CPP = ROOT / "vendor" / "colgram-llama" / "cpp"
CMAKE = VENDOR_CPP / "CMakeLists.txt"
JNI_CPP = VENDOR_CPP / "colgram_llama_jni.cpp"
ENGINE_CPP = VENDOR_CPP / "nexus" / "nexus_engine.cpp"
SO_ROOT = ROOT / "vendor" / "colgram-llama" / "src" / "main" / "jniLibs"
CORE_ENGINE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramAiEngine.java"
ACTIVITY = ROOT / "scripts" / "templates" / "ColgramAiActivity.java"


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


def _extract_cpp_body(text: str, marker: str) -> str:
    idx = text.find(marker)
    assert idx >= 0, f"Missing marker: {marker}"
    brace = text.find("{", idx)
    assert brace >= 0, f"Missing opening brace after {marker}"
    depth = 0
    for pos in range(brace, len(text)):
        ch = text[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[brace : pos + 1]
    raise AssertionError(f"Unclosed brace for {marker}")


def _find_llvm_nm() -> str | None:
    for cand in (
        shutil.which("llvm-nm"),
        r"C:\android-sdk\ndk\26.1.10909125\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-nm.exe",
        r"C:\android-sdk\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-nm.exe",
    ):
        if cand and pathlib.Path(cand).is_file():
            return str(cand)
    return None


class TestCg76PureNexusEngineContracts(unittest.TestCase):
    def test_01_zero_llama_ggml_mtmd_in_cmake_and_jni(self):
        cmake = "\n".join(line.split("#", 1)[0] for line in _read(CMAKE).splitlines())
        jni = re.sub(r"/\*.*?\*/", "", _read(JNI_CPP), flags=re.S)
        jni = re.sub(r"//.*", "", jni)
        for forbidden in ("llama.cpp", "llama.h", "ggml.h", "mtmd.h", "LLAMA_SRC"):
            self.assertNotIn(forbidden, cmake, f"CMakeLists.txt code must not reference {forbidden}")
            self.assertNotIn(forbidden, jni, f"colgram_llama_jni.cpp code must not reference {forbidden}")
        self.assertIn("nexus_engine.cpp", cmake)
        self.assertIn("nexus_gemm_ext.cpp", cmake)
        self.assertIn("nexus_bpe_tokenizer.cpp", cmake)
        self.assertIn("nexus_qwen3vl_vision.cpp", cmake)
        self.assertIn("-Wl,-z,max-page-size=16384", cmake)

    def test_02_lock_free_telemetry_and_configure_clear_vault(self):
        jni = _read(JNI_CPP)
        eng = _read(ENGINE_CPP)
        for fn in (
            "Java_org_colgram_core_ColgramNativeLlama_nativeGetSystemInfo",
            "Java_org_colgram_core_ColgramNativeLlama_nativeGetNexusStats",
            "Java_org_colgram_core_ColgramNativeLlama_nativeGetModelInfo",
            "Java_org_colgram_core_ColgramNativeLlama_nativeConfigureNexus",
            "Java_org_colgram_core_ColgramNativeLlama_nativeClearNexusVault",
        ):
            body = _extract_cpp_body(jni, fn)
            self.assertNotIn("exec_mutex_", body, f"{fn} must never touch exec_mutex_")
            self.assertNotIn("g_engine_mutex", body, f"{fn} must never reference g_engine_mutex")

        for method in (
            "std::string NexusEngine::get_stats_string() const",
            "std::string NexusEngine::get_model_info_string() const",
            "void NexusEngine::configure_nexus(",
            "void NexusEngine::clear_vault()",
        ):
            body = _extract_cpp_body(eng, method)
            self.assertNotRegex(
                body,
                r"lock_guard\s*<[^>]*>\s*\w+\(\s*exec_mutex_\s*\)",
                f"{method} must never block on exec_mutex_",
            )

    def test_03_native_so_compact_pure_nexus_and_libomp_preserved(self):
        llvm_nm = _find_llvm_nm()
        libomp = SO_ROOT / "arm64-v8a" / "libomp.so"
        self.assertTrue(libomp.is_file(), f"Required by CI build-colgram.yml: {libomp}")

        for abi in ("arm64-v8a", "x86_64"):
            so = SO_ROOT / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            sz = so.stat().st_size
            self.assertGreater(sz, 200_000, f"{abi} .so unexpectedly small: {sz}")
            self.assertLess(sz, 3_000_000, f"{abi} .so unexpectedly large (>= 3 MB): {sz}")
            data = so.read_bytes()
            self.assertTrue(data.startswith(b"\x7fELF"), f"{abi} invalid ELF header")
            self.assertNotIn(b"llama_model_load", data, f"{abi} leaked llama_model_load")
            self.assertNotIn(b"ggml_backend", data, f"{abi} leaked ggml_backend")
            if llvm_nm:
                out = subprocess.check_output([llvm_nm, "-D", str(so)], text=True, encoding="utf-8", errors="replace")
                self.assertIn("Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd", out)
                self.assertNotIn("llama_model_load", out)
                self.assertNotIn("ggml_backend", out)
            mirror = ROOT / "Telegram-Src" / "colgram-llama" / "src" / "main" / "jniLibs" / abi / "libcolgram_llama.so"
            if mirror.is_file():
                self.assertEqual(data, mirror.read_bytes(), f"{abi} mirror mismatch")

    def test_04_java_anr_offload_and_deferred_reload_contracts(self):
        eng_bytes = CORE_ENGINE.read_bytes()
        self.assertEqual(0, eng_bytes.count(b"\r"), "ColgramAiEngine.java must stay pure LF")
        eng = eng_bytes.decode("utf-8")
        self.assertIn("pendingReloadAfterGen", eng)
        self.assertIn("public void unloadModelForceAsync()", eng)
        self.assertRegex(eng, r"public void unloadModelAsync\(\)\s*\{\s*if\s*\(busy\.get\(\)\)")
        mirror = ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramAiEngine.java"
        if mirror.is_file():
            self.assertEqual(eng_bytes, mirror.read_bytes(), "ColgramAiEngine.java mirror mismatch")

        act_bytes = ACTIVITY.read_bytes()
        cr_cnt = act_bytes.count(b"\r")
        crlf_cnt = act_bytes.count(b"\r\n")
        lf_cnt = act_bytes.count(b"\n")
        self.assertEqual(cr_cnt, crlf_cnt, "ColgramAiActivity.java must not have stray CR")
        self.assertIn(crlf_cnt, (0, lf_cnt), "ColgramAiActivity.java must not mix CRLF and LF")
        act = act_bytes.decode("utf-8").replace("\r\n", "\n")
        self.assertNotIn("Toast.makeText", act, "ColgramAiActivity.java must not use Toast.makeText")
        self.assertIn("Utilities.globalQueue.postRunnable(", act)
        self.assertIn("unloadModelForceAsync()", act)
        self.assertIn("Колити сейчас отвечает в фоне", act)
        # Ensure clearNexusVaultSafe is executed inside Utilities.globalQueue callback
        q_idx = act.find("Utilities.globalQueue.postRunnable(() -> {")
        c_idx = act.find("ColgramNativeLlama.clearNexusVaultSafe();")
        self.assertGreater(q_idx, 0)
        self.assertGreater(c_idx, q_idx)
        self.assertLess(c_idx - q_idx, 120, "clearNexusVaultSafe must run inside Utilities.globalQueue")


if __name__ == "__main__":
    unittest.main()
