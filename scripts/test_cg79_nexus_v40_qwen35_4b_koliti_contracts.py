# -*- coding: utf-8 -*-
"""Contract tests for CG79: NEXUS v40.0 CHRONOS + Qwen3.5-4B Koliti overhaul."""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
VENDOR_CPP = ROOT / "vendor" / "colgram-llama" / "cpp"
CMAKE = VENDOR_CPP / "CMakeLists.txt"
JNI_CPP = VENDOR_CPP / "colgram_llama_jni.cpp"
GEMM_HPP = VENDOR_CPP / "nexus" / "nexus_gemm_ext.hpp"
GEMM_CPP = VENDOR_CPP / "nexus" / "nexus_gemm_ext.cpp"
ENGINE_CPP = VENDOR_CPP / "nexus" / "nexus_engine.cpp"
GGUF_HPP = VENDOR_CPP / "nexus" / "nexus_gguf_reader.hpp"
SO_ROOT = ROOT / "vendor" / "colgram-llama" / "src" / "main" / "jniLibs"

CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
MODELS = CORE / "ColgramAiModels.java"
MODEL_MGR = CORE / "ColgramAiModelManager.java"
AI_CFG = CORE / "ColgramAiConfig.java"
AI_CTX = CORE / "ColgramAiContextEngine.java"
AI_TOOLS = CORE / "ColgramAiAgentTools.java"
AI_ENGINE = CORE / "ColgramAiEngine.java"
AI_WEB = CORE / "ColgramAiWebSearch.java"

TPL = ROOT / "scripts" / "templates"
SHEET = TPL / "ColgramAiSheet.java"
AI_ACT = TPL / "ColgramAiActivity.java"
VERSIONS = TPL / "ColgramVersionsActivity.java"
SETTINGS = TPL / "ColgramSettingsActivity.java"
WORKFLOW = ROOT / ".github" / "workflows" / "build-colgram.yml"


def _read_lf(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


class TestCg79NexusV40Qwen35_4bKolitiContracts(unittest.TestCase):
    def test_01_nexus_v40_and_q2k_q3k_iq4xs_kernels(self):
        for p in (CMAKE, JNI_CPP, GEMM_HPP, GEMM_CPP, ENGINE_CPP, GGUF_HPP):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")

        cmake = _read_lf(CMAKE)
        self.assertIn("VERSION 59.0.0", cmake)
        self.assertIn("nexus/nexus_vision.cpp", cmake)
        self.assertTrue((VENDOR_CPP / "nexus" / "nexus_vision.cpp").is_file())

        self.assertIn("using GgufFile = NexusGgufReader;", _read_lf(GGUF_HPP))
        self.assertIn("NEXUS v59.0 FRONTIER", _read_lf(JNI_CPP))
        self.assertIn("NEXUS-v59", _read_lf(ENGINE_CPP))

        gemm_h = _read_lf(GEMM_HPP)
        self.assertIn("QT_Q2_K   = 10,", gemm_h)
        self.assertIn("QT_Q3_K   = 11,", gemm_h)
        self.assertIn("QT_IQ4_XS = 23,", gemm_h)

        gemm = _read_lf(GEMM_CPP)
        for token in (
            "struct blk_q2_K",
            "struct blk_q3_K",
            "struct blk_iq4_xs",
            "unpack_q3_k_scales(",
            "dot_q2_k_q8_k(",
            "dot_q2_k_q8_k_nr4(",
            "dot_q2_k_q8_k_mr4(",
            "dot_q3_k_q8_k(",
            "dot_q3_k_q8_k_nr4(",
            "dot_q3_k_q8_k_mr4(",
            "dot_iq4_xs_q8_k(",
            "dot_iq4_xs_q8_k_nr4(",
            "dot_iq4_xs_q8_k_mr4(",
            "qtype_gate == QT_Q2_K && qtype_up == QT_Q2_K",
            "qtype_gate == QT_Q3_K && qtype_up == QT_Q3_K",
        ):
            self.assertIn(token, gemm, f"Missing kernel symbol: {token}")

        for abi in ("arm64-v8a", "x86_64"):
            so = SO_ROOT / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            self.assertLess(so.stat().st_size, 3_000_000, f"{abi} .so >= 3 MB")

    def test_02_koliti_4b_catalog_revision_and_threads_migration(self):
        for p in (MODELS, MODEL_MGR, AI_CFG, AI_CTX, AI_TOOLS, AI_ENGINE, AI_WEB):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")

        models = _read_lf(MODELS)
        for token in (
            '"koliti-core-v3.gguf"',
            '"koliti-vision-v3.gguf"',
            '"koliti-pro-v3.gguf"',
            "1_214_873_856L",
            "233_624_736L",
            "1_466_687_744L",
            "Qwen3.5-2B",
            "NEXUS v40",
        ):
            self.assertIn(token, models, f"Missing model token: {token}")

        self.assertIn("EMBEDDED_CORE_REVISION = 5;", _read_lf(MODEL_MGR))
        cfg = _read_lf(AI_CFG)
        self.assertIn("KEY_THREADS_MIGRATED_V2", cfg)

    def test_03_prompts_dates_tools_and_context(self):
        ctx = _read_lf(AI_CTX)
        self.assertNotIn("Привет! Чем помочь?", ctx)
        self.assertNotIn("Приветствую, коллега!", ctx)
        self.assertIn("[Текущая дата и время: ", ctx)
        self.assertIn("dd.MM HH:mm", ctx)
        self.assertIn("<tools>", ctx)
        self.assertIn("<tool_call><function=NAME>", ctx)
        self.assertIn("GET_DATETIME()", ctx)
        # Date header must always be prepended (not gated behind narrow casual bypass).
        self.assertNotIn("if (!hasExtra && !TEMPORAL_QUERY_PAT.matcher(cleanQuery).find())", ctx)

        tools = _read_lf(AI_TOOLS)
        self.assertIn("parseJsonToolCall(", tools)
        self.assertIn("buildArgFromParamMap(", tools)
        self.assertIn('"GET_DATETIME"', tools)
        self.assertIn("stripStreamingToolTail(", tools)

        eng = _read_lf(AI_ENGINE)
        self.assertIn("buildSystemPrompt(plan.resolvedMode, hasChatCtx, hasWebCtx, standardChatMode)", eng)
        self.assertIn("Math.min(5200,", eng)
        self.assertIn("selectRelevantContext(req.activeChatMessages, req.userQuery, 48,", eng)
        self.assertIn("<tool_response>", eng)
        self.assertIn('"GET_DATETIME".equals(ta)', eng)

        engine_cpp = _read_lf(ENGINE_CPP)
        self.assertIn("kNxkvVersion = 4u", engine_cpp)
        self.assertIn("128ULL * 1024ULL * 1024ULL", engine_cpp)
        self.assertIn("majflt=", engine_cpp)
        self.assertIn("stop=", engine_cpp)

        web = _read_lf(AI_WEB)
        self.assertIn("int minOverlap = qTerms.size() >= 2 ? 2 : 1;", web)

    def test_04_ui_templates_crlf_and_main_apk_upgrade(self):
        for p in (SHEET, AI_ACT, VERSIONS, SETTINGS):
            raw = p.read_bytes()
            has_crlf = b"\r\n" in raw
            has_bare_lf = b"\n" in raw.replace(b"\r\n", b"")
            self.assertFalse(has_crlf and has_bare_lf, f"{p.name} must not mix CRLF and LF")

        sheet = _read_lf(SHEET)
        idx = sheet.find("private void maybeSendWelcomeGreeting(")
        self.assertGreater(idx, 0)
        body = sheet[idx : idx + 600]
        self.assertNotIn("ColgramAiChatStore.appendMessage(", body)
        self.assertNotIn("addKolitiAudioBubble(", body)
        self.assertIn("attachActiveChatContext = (this.chatActivity != null);", sheet)
        self.assertIn("activeSnippetsMem.size() < 25", sheet)
        self.assertIn("collectActiveChatSnippets(chatRef, 80, true)", sheet)
        self.assertIn(">= 320L", sheet)
        self.assertIn('"NEXUS v59"', sheet)
        self.assertNotIn('"NEXUS v33"', sheet)
        self.assertEqual(1, sheet.count("ColgramAiEngine.getInstance().warmUpAsync("))

        ai_act = _read_lf(AI_ACT)
        self.assertIn("Qwen3.5-2B", ai_act)
        self.assertIn("NEXUS v59.0 FRONTIER", ai_act)
        self.assertNotIn("Toast.makeText(", ai_act)

        versions = _read_lf(VERSIONS)
        self.assertNotIn("import org.colgram.core.ColgramAi", versions)
        self.assertIn("ACTION_DOWNLOAD_KOLITI", versions)
        self.assertIn("downloadLatestKolitiEdition()", versions)
        self.assertIn("Скачать Koliti AI (Qwen3.5-2B)", versions)

        settings = _read_lf(SETTINGS)
        self.assertNotIn("import org.colgram.core.ColgramAi", settings)
        self.assertIn("downloadKolitiRow", settings)
        self.assertIn("!ColgramBuildFlags.KOLITI_ENABLED", settings)
        self.assertIn("Скачать Koliti AI (Qwen3.5-2B)", settings)

    def test_05_ci_workflow_v4_models(self):
        wf = _read_lf(WORKFLOW)
        self.assertIn("koliti-models-v3-v2", wf)
        self.assertIn("koliti-models-v3", wf)
        self.assertIn("koliti-core-v3.gguf", wf)
        self.assertIn("koliti-vision-v3.gguf", wf)
        self.assertIn("Qwen3.5-2B Q4_0 + NEXUS v40", wf)


if __name__ == "__main__":
    unittest.main()
