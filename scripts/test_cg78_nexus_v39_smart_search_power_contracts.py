# -*- coding: utf-8 -*-
"""Contract tests for CG78: NEXUS v39.0 ECLIPSE, anti-repetition, smart live web search, and 0% BG power."""
from __future__ import annotations

import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
VENDOR_CPP = ROOT / "vendor" / "colgram-llama" / "cpp"
CMAKE = VENDOR_CPP / "CMakeLists.txt"
JNI_CPP = VENDOR_CPP / "colgram_llama_jni.cpp"
IO_HPP = VENDOR_CPP / "nexus" / "nexus_io_portable.hpp"
GEMM_CPP = VENDOR_CPP / "nexus" / "nexus_gemm_ext.cpp"
TOK_CPP = VENDOR_CPP / "nexus" / "nexus_bpe_tokenizer.cpp"
ENGINE_CPP = VENDOR_CPP / "nexus" / "nexus_engine.cpp"
VIS_CPP = VENDOR_CPP / "nexus" / "nexus_qwen3vl_vision.cpp"
SO_ROOT = ROOT / "vendor" / "colgram-llama" / "src" / "main" / "jniLibs"

CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
NATIVE_JAVA = CORE / "ColgramNativeLlama.java"
AI_CFG = CORE / "ColgramAiConfig.java"
AI_CTX = CORE / "ColgramAiContextEngine.java"
AI_TOOLS = CORE / "ColgramAiAgentTools.java"
AI_STORE = CORE / "ColgramAiChatStore.java"
AI_WEB = CORE / "ColgramAiWebSearch.java"
AI_ENGINE = CORE / "ColgramAiEngine.java"
UI_BRIDGE = CORE / "ColgramUiBridge.java"
FG_SVC = CORE / "ColgramForegroundService.java"
VOICE = CORE / "ColgramKolitiVoice.java"
SPLIT = ROOT / "scripts" / "koliti_split_patches.py"
SHEET = ROOT / "scripts" / "templates" / "ColgramAiSheet.java"
ORB_CTRL = ROOT / "scripts" / "templates" / "ColgramGlobalOrbController.java"


def _read_lf(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8").replace("\r\n", "\n")


class TestCg78NexusV39SmartSearchPowerContracts(unittest.TestCase):
    def test_01_track1_nexus_v39_eclipse_and_jni_order(self):
        for p in (CMAKE, JNI_CPP, IO_HPP, GEMM_CPP, ENGINE_CPP, VIS_CPP, TOK_CPP):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")
            mirror = ROOT / "Telegram-Src" / "colgram-llama" / "cpp" / p.relative_to(VENDOR_CPP)
            if mirror.is_file():
                self.assertEqual(p.read_bytes(), mirror.read_bytes(), f"{p.name} mirror mismatch")

        cmake = _read_lf(CMAKE)
        self.assertIn("VERSION 59.0.0", cmake)
        self.assertIn("nexus/nexus_sam.cpp", cmake)
        self.assertIn("nexus/nexus_quant_i8mm.cpp", cmake)
        self.assertIn("NEXUS_ENABLE_I8MM_KERNELS=1", cmake)
        self.assertIn("-Wl,--gc-sections", cmake)
        self.assertIn("-Wl,--exclude-libs,ALL", cmake)

        self.assertTrue((VENDOR_CPP / "nexus" / "nexus_sam.cpp").is_file())
        self.assertTrue((VENDOR_CPP / "nexus" / "nexus_quant_i8mm.cpp").is_file())

        jni = _read_lf(JNI_CPP)
        self.assertIn("NEXUS v59.0 FRONTIER", jni)
        self.assertIn("jfloat minP,\n    jint topK,", jni.replace("jfloat minP, jint topK,", "jfloat minP,\n    jint topK,"))
        self.assertIn("sp.presence_penalty = presencePenalty >= 0.0f", jni)
        self.assertIn(": 0.85f;", jni)
        self.assertIn("sp.dry_multiplier = dryMultiplier >= 0.0f", jni)
        self.assertIn(": 0.65f;", jni)

        io_h = _read_lf(IO_HPP)
        self.assertIn("refresh_affinity_and_priority(", io_h)
        self.assertIn("shutdown_idle_workers()", io_h)
        self.assertIn("setpriority(PRIO_PROCESS, 0,", io_h)
        self.assertIn("kPoolFlagGuided", io_h)
        self.assertIn("caller_pinned_linux_", io_h)

        gemm = _read_lf(GEMM_CPP)
        self.assertIn("dot_q4_0_q8_0_nr8(", gemm)
        self.assertIn("kGateSparseEps", gemm)
        self.assertIn("dot_q4_0_q8_0_nr4_sparse(", gemm)
        self.assertIn("eval_q6k_head_certified_topk(", gemm)
        self.assertIn("build_q6k_head_index(", gemm)
        self.assertIn("NXHD", gemm)
        self.assertIn("const uint32_t tile = (rows >= 65536u) ? 256u", gemm)

        eng_cpp = _read_lf(ENGINE_CPP)
        self.assertIn("NEXUS-v59", eng_cpp)
        self.assertIn("const bool use_head_v2 = false;", eng_cpp)
        self.assertIn("build_head_index_sync(", eng_cpp)
        self.assertIn("sample_from_head_topk(", eng_cpp)
        self.assertIn("stop_vault_writer(", eng_cpp)
        self.assertIn("shutdown_idle_workers()", eng_cpp)
        self.assertIn("M_PURGE", eng_cpp)

        for abi in ("arm64-v8a", "x86_64"):
            so = SO_ROOT / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing {so}")
            self.assertLess(so.stat().st_size, 3_000_000, f"{abi} .so >= 3 MB")
            mirror = ROOT / "Telegram-Src" / "colgram-llama" / "src" / "main" / "jniLibs" / abi / "libcolgram_llama.so"
            if mirror.is_file():
                self.assertEqual(so.read_bytes(), mirror.read_bytes(), f"{abi} .so mirror mismatch")

    def test_02_track2_anti_repetition_thinking_template_and_ui_hygiene(self):
        tok_cpp = _read_lf(TOK_CPP)
        self.assertIn("<think>\\n\\n</think>\\n\\n", tok_cpp)

        eng_cpp = _read_lf(ENGINE_CPP)
        self.assertIn("DryPenaltyMap", eng_cpp)
        self.assertIn("build_assistant_penalties", eng_cpp)

        ctx_j = _read_lf(AI_CTX)
        self.assertIn("[Справка автопоиска", ctx_j)
        self.assertIn("TEMPORAL_QUERY_PAT", ctx_j)
        self.assertIn("CASUAL_FILLER_WORD_BOUNDARY", ctx_j)

        store_j = _read_lf(AI_STORE)
        self.assertIn("public static boolean removeTrailingUnansweredUserMessage(", store_j)
        self.assertIn("60_000L", store_j)

        sheet = _read_lf(SHEET)
        self.assertIn("lastSendClickElapsedMs", sheet)
        self.assertEqual(1, sheet.count("if (nowClick - lastSendClickElapsedMs < 350L)"), "Debounce must run once in submitComposerPrompt")
        self.assertIn("removeTrailingUnansweredUserMessage(", sheet)
        self.assertIn("submitPromptInternal(retryPrompt, false);", sheet)
        self.assertIn("if (busyGenerating || ColgramAiEngine.getInstance().isBusy()) return;", sheet)

    def test_03_track3_smart_web_search_and_live_resolvers(self):
        web = _read_lf(AI_WEB)
        for token in (
            "NON_CRYPTO_TON_PHRASE",
            "api.binance.com/api/v3/ticker/24hr",
            "okx.com/api/v5/market/ticker",
            "cbr-xml-daily.ru/daily_json.js",
            "open-meteo.com",
            "looksLikeWeatherQuery(",
            "formatAdaptivePrice(",
            "filterAndRankHits(",
            "detkisait.ru",
            "ColgramDpiBypass.activeSystemDpiVpn()",
            "news.google.com/rss/search",
        ):
            self.assertIn(token, web, f"Missing smart search token: {token}")
        conn_idx = web.find("ColgramPinnedConnection.create((HttpsURLConnection)")
        self.assertGreater(conn_idx, 0)
        pre_conn = web[max(0, conn_idx - 1200) : conn_idx]
        self.assertIn("setConnectTimeout(", pre_conn)
        self.assertIn("setReadTimeout(", pre_conn)

    def test_04_track4_zero_background_power_and_memory_release(self):
        for p in (NATIVE_JAVA, AI_CFG, AI_ENGINE, UI_BRIDGE, FG_SVC, VOICE):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")
            mirror = ROOT / "Telegram-Src" / p.relative_to(ROOT)
            if mirror.is_file():
                self.assertEqual(p.read_bytes(), mirror.read_bytes(), f"{p.name} mirror mismatch")

        nat = _read_lf(NATIVE_JAVA)
        self.assertNotIn('System.loadLibrary("omp")', nat)
        self.assertTrue((SO_ROOT / "arm64-v8a" / "libomp.so").is_file(), "libomp.so must stay packaged on disk")

        cfg = _read_lf(AI_CFG)
        self.assertIn("DEFAULT_IDLE_UNLOAD_SEC = 180;", cfg)
        self.assertIn("KEY_IDLE_UNLOAD_MIGRATED_V7", cfg)

        eng = _read_lf(AI_ENGINE)
        self.assertIn("t.setDaemon(true);", eng)
        self.assertNotIn("Math.max(sec, 240)", eng)
        self.assertIn("public void onSheetDismissed(", eng)
        self.assertIn("pendingUnloadAfterBgGen", eng)
        self.assertIn("idleUnloadDeadlineElapsedMs", eng)
        self.assertIn("ColgramCryoPulse.addTierListener(", eng)
        self.assertIn("T4_CRYO_LIGHT_SLEEP", eng)
        self.assertIn("if (graceMs <= 0L)", eng)
        self.assertIn("0.45f", eng)
        self.assertIn("0.35f", eng)

        ui_b = _read_lf(UI_BRIDGE)
        self.assertIn("unloadKolitiIfEnabled()", ui_b)
        self.assertNotIn("import org.colgram.core.ColgramAi", ui_b)
        self.assertNotIn("import org.colgram.core.ColgramKolitiVoice", ui_b)

        fg = _read_lf(FG_SVC)
        catch_idx = fg.find("updateKolitiNotification start refused")
        self.assertGreater(catch_idx, 0)
        catch_pre = fg[max(0, catch_idx - 400) : catch_idx]
        self.assertIn("releaseKolitiWakeLock();", catch_pre)
        self.assertIn("kolitiNotificationActive = false;", catch_pre)
        self.assertIn("ColgramKolitiVoice", fg)

        voice = _read_lf(VOICE)
        self.assertIn("voiceEpoch", voice)

        split = _read_lf(SPLIT)
        self.assertIn('invoke(engine, 0L);', split)

        sheet = _read_lf(SHEET)
        self.assertIn("createMediaThumbExecutor()", sheet)
        self.assertIn("pool.allowCoreThreadTimeOut(true);", sheet)
        self.assertIn("ColgramAiEngine.getInstance().onSheetDismissed(", sheet)
        self.assertEqual(1, sheet.count("ColgramAiEngine.getInstance().warmUpAsync("),
                         "Only lazy on-type warmUpAsync should remain in ColgramAiSheet.java")

        orb = _read_lf(ORB_CTRL)
        ctor_idx = orb.find("private ColgramGlobalOrbController(")
        ctor_body = orb[ctor_idx : ctor_idx + 500]
        self.assertNotIn("ColgramAiChatStore.initAsync(", ctor_body)
        open_idx = orb.find("public void openAssistantSheet()")
        open_body = orb[open_idx : open_idx + 700]
        self.assertIn("ColgramAiChatStore.initAsync(", open_body)

    def test_05_track5_pin_drop_hardening(self):
        cg30 = ROOT / "scripts" / "cg30_archive_pin_patches.py"
        cg30_txt = _read_lf(cg30)
        mc_path = ROOT / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "messenger" / "MessagesController.java"
        ms_path = ROOT / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "messenger" / "MessagesStorage.java"
        mc_txt = _read_lf(mc_path) if mc_path.is_file() else ""
        ms_txt = _read_lf(ms_path) if ms_path.is_file() else ""
        markers = (
            ("COLGRAM_CG78_KEEP_SQLITE_PIN", ms_txt),
            ("COLGRAM_CG78_FOLDER_PIN_CAP", mc_txt),
            ("COLGRAM_CG78_FOLDER_CAP_CHATS", mc_txt),
            ("COLGRAM_CG78_REORDER_PROMOTE", mc_txt),
            ("COLGRAM_CG78_REAPPLY_NO_WIPE", mc_txt),
            ("COLGRAM_CG78_FOLDER_APPLY_NO_PRUNE", mc_txt),
            ("COLGRAM_CG78_LOAD_PINNED_NO_WIPE", mc_txt),
            ("COLGRAM_CG78_UNDO_RESTORE_PIN", mc_txt),
            ("COLGRAM_CG78_REAPPLY_PINS_BEFORE_PAUSE", mc_txt),
            ("COLGRAM_CG78_PROC_DIALOGS_KEEP_PIN", mc_txt),
            ("COLGRAM_CG78_FILTERS_KEEP_PIN", mc_txt),
        )
        for marker, live_txt in markers:
            self.assertIn(marker, cg30_txt, f"Missing {marker} in cg30_archive_pin_patches.py")
            if live_txt:
                self.assertIn(marker, live_txt, f"Missing {marker} in live Telegram-Src")

    def test_06_track6_proxy_bypass_hardening_and_idempotency(self):
        import shutil
        import sys
        import tempfile

        dpi = CORE / "ColgramDpiBypass.java"
        front = CORE / "ColgramLocalTcpFront.java"
        probe = CORE / "ColgramGuestProxyProbe.java"
        pm = CORE / "ColgramProxyManager.java"
        vpn = ROOT / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox" / "ColgramVpnService.java"
        sub = ROOT / "scripts" / "templates" / "ColgramSubscriptionControls.java"
        settings = ROOT / "scripts" / "templates" / "ColgramSettingsActivity.java"
        patcher = ROOT / "scripts" / "cg78_pin_and_proxy_patches.py"

        for p in (dpi, front, probe, pm, vpn, patcher):
            self.assertEqual(0, p.read_bytes().count(b"\r"), f"{p.name} must stay pure LF")

        mirror_map = (
            (dpi, ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramDpiBypass.java"),
            (front, ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramLocalTcpFront.java"),
            (probe, ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramGuestProxyProbe.java"),
            (pm, ROOT / "Telegram-Src" / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramProxyManager.java"),
            (vpn, ROOT / "Telegram-Src" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox" / "ColgramVpnService.java"),
        )
        for src, dst in mirror_map:
            if dst.is_file():
                self.assertEqual(src.read_bytes(), dst.read_bytes(), f"{src.name} mirror mismatch")

        dpi_txt = _read_lf(dpi)
        for tok in ("subscriptionVpnActive", "setSubscriptionVpnActive", "isSubscriptionVpnActive"):
            self.assertIn(tok, dpi_txt)
        self.assertIn("ColgramDohResolver.resolveOrNull", _read_lf(front))
        self.assertIn("canUseLocalBypassForProxy", _read_lf(probe))
        pm_txt = _read_lf(pm)
        for tok in (
            "onSubscriptionVpnStateChanged",
            "persistProxyEnabledStateAllAccounts",
            "canPreferLocalBypassOnly",
            "proxy.type == 2",
            "if (ColgramDpiBypass.isSubscriptionVpnActive()) {\n                return true;\n            }",
            "!defaultNetworkLost, ColgramDpiBypass.isCellularNetwork(), true",
        ):
            self.assertIn(tok, pm_txt)
        self.assertNotIn("NetworkCallbackBridge.defaultNetworkLost", pm_txt)

        vpn_txt = _read_lf(vpn)
        for tok in ("notifySubscriptionVpnStateChangedViaCore", "subscriptionTunActive"):
            self.assertIn(tok, vpn_txt)
        self.assertIn("setSubscriptionVpnActive(true)", _read_lf(sub))
        self.assertIn("disableProxySync", _read_lf(settings))

        patcher_txt = _read_lf(patcher)
        for tok in (
            "COLGRAM_CG78_WARP_UI_RESET = 1",
            "COLGRAM_CG78_USE_PROXY_SAVED = 1",
            "COLGRAM_CG78_ROTATION_GUARD = 1",
            "COLGRAM_CG78_NODE_WARP_RESET = 1",
            "COLGRAM_CG78_SYSDPI_DISABLE_PROXY = 1",
            "COLGRAM_CG78_DELETE_PROXY_ALL_ACCOUNTS = 1",
            "COLGRAM_CG78_PROXY_ALERT_TIMEOUT = 1",
        ):
            self.assertIn(tok, patcher_txt)

        scripts_dir = str(ROOT / "scripts")
        if scripts_dir not in sys.path:
            sys.path.insert(0, scripts_dir)
        import cg78_pin_and_proxy_patches as cg78_mod

        with tempfile.TemporaryDirectory(prefix="cg78-idemp-") as tmp:
            troot = pathlib.Path(tmp)
            ui_dir = troot / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "ui"
            msg_dir = troot / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "messenger"
            ui_dir.mkdir(parents=True)
            msg_dir.mkdir(parents=True)

            # Live Telegram-Src copies must be converged (0 changes).
            live_src = ROOT / "Telegram-Src" / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram"
            if (live_src / "ui" / "ProxyListActivity.java").is_file():
                shutil.copy2(live_src / "ui" / "ProxyListActivity.java", ui_dir / "ProxyListActivity.java")
                shutil.copy2(live_src / "messenger" / "SharedConfig.java", msg_dir / "SharedConfig.java")
                shutil.copy2(live_src / "messenger" / "AndroidUtilities.java", msg_dir / "AndroidUtilities.java")
                self.assertEqual(0, cg78_mod.apply(str(troot)))

            # Unpatched anchor fixtures: Pass 1 returns 7, Pass 2 returns 0.
            (ui_dir / "ProxyListActivity.java").write_text(
                "class ProxyListActivity {\n"
                "    private void cancelWarpFromProxyScreen() {\n"
                "    }\n"
                "                } else {\n"
                "                    colgramSubscription.stopForAlternativeRoute(getContext());\n"
                "                    if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {\n"
                "                        cancelWarpFromProxyScreen();\n"
                "                    }\n"
                "                    org.colgram.core.ColgramProxyManager.selectPublicProxy(getContext());\n"
                "                }\n"
                "            } else if (position == rotationRow) {\n"
                "                SharedConfig.proxyRotationEnabled = !SharedConfig.proxyRotationEnabled;\n"
                "                TextCheckCell textCheckCell = (TextCheckCell) view;\n"
                "                textCheckCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                "                SharedConfig.saveConfig();\n\n"
                "                updateRows(true);\n"
                "                SharedConfig.ProxyInfo info = proxyList.get(position - proxyStartRow);\n"
                "                colgramSubscription.stopForAlternativeRoute(getContext());\n"
                "                if (org.colgram.core.ColgramConfig.isWarpEnabled() || warpOperationsGate.isPending()) {\n"
                "                    cancelWarpFromProxyScreen();\n"
                "                }\n"
                "                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {\n"
                '                    err = "VPN_TEARDOWN_TIMEOUT";\n'
                "                } else if (org.colgram.core.ColgramRouteEpoch.isCurrent(startEpoch)) {\n"
                "                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);\n"
                "                }\n"
                "}\n",
                encoding="utf-8",
            )
            (msg_dir / "SharedConfig.java").write_text(
                "class SharedConfig {\n"
                "    public static void deleteProxy(ProxyInfo proxyInfo) {\n"
                "        if (currentProxy == proxyInfo) {\n"
                "            currentProxy = null;\n"
                "            SharedPreferences preferences = MessagesController.getGlobalMainSettings();\n"
                '            boolean enabled = preferences.getBoolean("proxy_enabled", false);\n'
                "            SharedPreferences.Editor editor = preferences.edit();\n"
                '            editor.putString("proxy_ip", "");\n'
                '            editor.putString("proxy_pass", "");\n'
                '            editor.putString("proxy_user", "");\n'
                '            editor.putString("proxy_secret", "");\n'
                '            editor.putInt("proxy_type", 0);\n'
                '            editor.putInt("proxy_port", 1080);\n'
                '            editor.putBoolean("proxy_enabled", false);\n'
                "            editor.apply();\n"
                "            if (enabled) {\n"
                "                ConnectionsManager.setProxySettings(false, null);\n"
                "                org.colgram.core.ColgramProxyManager.onTelegramProxyCleared();\n"
                "            }\n"
                "        }\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            (msg_dir / "AndroidUtilities.java").write_text(
                "class AndroidUtilities {\n"
                "                checking[0] = true;\n"
                '                statusTextView[0].setText(getString(R.string.ProxyBottomSheetChecking) + "...");\n'
                "                statusTextView[0].clear();\n"
                "                try {\n"
                "                    ConnectionsManager.getInstance(UserConfig.selectedAccount).checkProxy(settings, time -> AndroidUtilities.runOnUIThread(() -> {\n"
                "                        checking[0] = false;\n"
                "                        if (time == -1) {\n"
                "                            statusTextView[0].setText(getString(R.string.Unavailable));\n"
                "                            ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);\n"
                "                        } else {\n"
                "                            statusTextView[0].setText(LocaleController.formatString(R.string.Ping2, time));\n"
                "                            ThemeBind.textColor(statusTextView[0], Theme.key_windowBackgroundWhiteGreenText);\n"
                "                        }\n"
                "                    }));\n"
                "                } catch (NumberFormatException ignored) {\n"
                "                    checking[0] = false;\n"
                "                    statusTextView[0].setText(getString(R.string.Unavailable));\n"
                "                    ThemeBind.textColor(statusTextView[0], Theme.key_text_RedRegular);\n"
                "                }\n"
                "}\n",
                encoding="utf-8",
            )
            self.assertEqual(7, cg78_mod.apply(str(troot)))
            self.assertEqual(0, cg78_mod.apply(str(troot)))


if __name__ == "__main__":
    unittest.main()
