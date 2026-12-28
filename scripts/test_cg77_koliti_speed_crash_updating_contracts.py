# -*- coding: utf-8 -*-
"""Contract tests for CG77: Koliti UI crash & lifecycle races, Masque updating loop, Pure-NEXUS v33 ARM64 speed."""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SHEET = ROOT / "scripts" / "templates" / "ColgramAiSheet.java"
ORB_CTRL = ROOT / "scripts" / "templates" / "ColgramGlobalOrbController.java"
AI_ENGINE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramAiEngine.java"
CHAT_STORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramAiChatStore.java"
CARRIER = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "net" / "MasqueH2Carrier.java"
MASQUE_ENG = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "net" / "MasqueH2Engine.java"
PROXY_MGR = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramProxyManager.java"
IO_HPP = ROOT / "vendor" / "colgram-llama" / "cpp" / "nexus" / "nexus_io_portable.hpp"
GEMM_CPP = ROOT / "vendor" / "colgram-llama" / "cpp" / "nexus" / "nexus_gemm_ext.cpp"
NEXUS_CPP = ROOT / "vendor" / "colgram-llama" / "cpp" / "nexus" / "nexus_engine.cpp"
TOK_HPP = ROOT / "vendor" / "colgram-llama" / "cpp" / "nexus" / "nexus_bpe_tokenizer.hpp"
SO_ROOT = ROOT / "vendor" / "colgram-llama" / "src" / "main" / "jniLibs"


def _read_lf(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


class TestCg77KolitiSpeedCrashUpdatingContracts(unittest.TestCase):
    def test_01_track1_koliti_crash_and_lifecycle_fixes(self):
        # Pure LF in colgram-core
        for p in (AI_ENGINE, CHAT_STORE):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")
            mirror = ROOT / "Telegram-Src" / p.relative_to(ROOT)
            if mirror.is_file():
                self.assertEqual(p.read_bytes(), mirror.read_bytes(), f"{p.name} mirror mismatch")

        # Pure CRLF (no mixing) in templates
        for p in (SHEET, ORB_CTRL):
            raw = p.read_bytes()
            self.assertEqual(raw.count(b"\r"), raw.count(b"\r\n"), f"{p.name} must not have stray CR")
            self.assertIn(raw.count(b"\r\n"), (0, raw.count(b"\n")), f"{p.name} must not mix CRLF/LF")

        sheet = _read_lf(SHEET)
        self.assertIn("activeSheetRef", sheet)
        self.assertIn("if (sendButton != null)", sheet)
        self.assertIn("if (liveDot != null && liveDot.getBackground() instanceof GradientDrawable)", sheet)
        show_idx = sheet.find("activeSheetRef = new java.lang.ref.WeakReference<>(this);")
        render_idx = sheet.find("renderActiveSessionMessages();", show_idx)
        self.assertGreater(show_idx, 0, "ColgramAiSheet must assign activeSheetRef after show()")
        self.assertGreater(render_idx, show_idx, "renderActiveSessionMessages() must run strictly after show()")
        self.assertLess(render_idx - show_idx, 200)
        self.assertIn("preSubmitTurns", sheet)

        orb = _read_lf(ORB_CTRL)
        self.assertNotIn("ColgramBuildFlags.KOLITI_ENABLED && chat == null", orb)
        self.assertGreaterEqual(orb.count("syncOrbWithEngineState();"), 3)
        self.assertEqual(1, orb.count("Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()"))

        eng = _read_lf(AI_ENGINE)
        self.assertIn("cancelledReqId", eng)
        self.assertIn("busy.get() || (snap != null && snap.running)", eng)
        self.assertIn("if (busy.get() || warmingUp.get())", eng)
        self.assertIn("if (isBusy() || isGeneratingForSession(normId))", eng)

        store = _read_lf(CHAT_STORE)
        self.assertIn("if (sessionId != null && !sessionId.isEmpty())", store)

    def test_02_track2_masque_infinite_updating_fixes(self):
        for p in (CARRIER, MASQUE_ENG, PROXY_MGR):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")
            mirror = ROOT / "Telegram-Src" / p.relative_to(ROOT)
            if mirror.is_file():
                self.assertEqual(p.read_bytes(), mirror.read_bytes(), f"{p.name} mirror mismatch")

        carrier = _read_lf(CARRIER)
        self.assertIn("PING_TIMEOUT_MS = 3_500L;", carrier)
        self.assertIn("ACTIVE_RX_SILENCE_PING_MS = 3_500L;", carrier)
        self.assertIn("isReplyExpectingPacket(", carrier)
        self.assertIn("payloadRxBytes.get() < 16_384L", carrier)
        self.assertIn("if (wroteReplyExpectingData)", carrier)

        meng = _read_lf(MASQUE_ENG)
        self.assertIn("isForegroundOrLaunching()", meng)
        self.assertIn("public static void setPhysicalNetworkIpv6Available(", meng)
        self.assertIn("boolean wantBgReconnect =", meng)
        self.assertIn("nudgeV2OverlayWatchdogFast()", meng)
        self.assertIn("boolean stallOrTimeout =", meng)
        p2_idx = meng.find("private List<DialLeg> buildPhase2Legs(")
        p2_body = meng[p2_idx : p2_idx + 2500]
        self.assertLess(
            p2_body.find("List<String> nextV4"),
            p2_body.find('"2606:4700:103::"'),
            "buildPhase2Legs must try IPv4 edges before 2606:4700:103::",
        )
        mch_idx = meng.find("private void markCarrierHealthyIfVerified(")
        mch_body = meng[mch_idx : mch_idx + 1800]
        self.assertNotIn("notifyConnected = true;", mch_body)

        pm = _read_lf(PROXY_MGR)
        self.assertIn("public static void nudgeV2OverlayWatchdogFast()", pm)
        self.assertIn("setPhysicalNetworkIpv6Available(", pm)
        fg_idx = pm.find("public static void onAppForegrounded()")
        fg_body = pm[fg_idx : fg_idx + 900]
        self.assertLess(
            fg_body.find("MasqueH2Engine.onForeground();"),
            fg_body.find("ColgramWarpTunnel.onForegroundOrWake(ctx);"),
            "onAppForegrounded must call MasqueH2Engine.onForeground() before slow WARP check",
        )

    def test_03_track3_pure_nexus_v33_arm64_speed_contracts(self):
        for p in (IO_HPP, GEMM_CPP, NEXUS_CPP, TOK_HPP):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")

        io_h = _read_lf(IO_HPP)
        self.assertIn("kBarrierSpinIters = 16384u;", io_h)
        self.assertIn("kDefaultIdleSpinIters = 8192u;", io_h)
        self.assertIn("struct SpinPoolActiveGuard", io_h)
        self.assertIn("is_big_pinned()", io_h)
        self.assertIn("is_homogeneous_active()", io_h)
        self.assertIn("park_cv_", io_h)
        self.assertIn("gen_state_", io_h)
        self.assertIn("little_cores_", io_h)

        tok_h = _read_lf(TOK_HPP)
        self.assertIn("struct FlatSvMap", tok_h)

        gemm = _read_lf(GEMM_CPP)
        self.assertNotIn("static const int8x16_t kZero", gemm)
        self.assertIn("sum_q8", gemm)
        self.assertIn("vcvt_f32_f16", gemm)
        self.assertIn("vshlq_n_s32", gemm)
        self.assertIn("dot_q4_0_q8_0_4x4(", gemm)
        self.assertIn("dot_q4_1_q8_0_4x4(", gemm)
        self.assertIn("dot_q4_0_gate_up_nr4(", gemm)
        self.assertIn("dot_q5_k_q8_k_nr4(", gemm)
        self.assertIn("dot_q4_1_q8_0_nr4(", gemm)
        q6_idx = gemm.find("inline void dot_q6_k_q8_k_nr4(")
        q6_end = gemm.find("inline void dot_q6_k_q8_k_mr4(", q6_idx)
        self.assertNotIn("vaddvq_s32", gemm[q6_idx:q6_end], "dot_q6_k_q8_k_nr4 must not emit vaddvq_s32 stalls")

        nx = _read_lf(NEXUS_CPP)
        self.assertIn("NEXUS-v33", nx)
        self.assertIn("SpinPoolActiveGuard spin_guard;", nx)
        self.assertNotIn("MADV_SEQUENTIAL", nx)
        self.assertNotIn("MADV_WILLNEED", nx)
        self.assertIn("rope_inv_freq_", nx)
        wu_idx = nx.find("int32_t NexusEngine::warm_up_prompt(")
        wu_body = nx[wu_idx : wu_idx + 500]
        self.assertIn("sys_prefix.find(tok_.turn_end_marker())", wu_body)
        self.assertNotIn("sys_prefix.rfind(", wu_body)

        for abi in ("arm64-v8a", "x86_64"):
            so = SO_ROOT / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            self.assertLess(so.stat().st_size, 3_000_000)
            self.assertNotIn(b"llama_model_load", so.read_bytes())
            self.assertNotIn(b"ggml_backend", so.read_bytes())
            mirror = ROOT / "Telegram-Src" / "colgram-llama" / "src" / "main" / "jniLibs" / abi / "libcolgram_llama.so"
            if mirror.is_file():
                self.assertEqual(so.read_bytes(), mirror.read_bytes(), f"{abi} .so mirror mismatch")


if __name__ == "__main__":
    unittest.main()
