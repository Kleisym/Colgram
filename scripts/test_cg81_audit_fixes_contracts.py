#!/usr/bin/env python3
"""CG81 regression contract tests covering all 6 audit fix tracks (A-F)."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


def read_text(rel: str) -> str:
    return (ROOT / rel).read_text(encoding="utf-8")


class Cg81AuditFixesContractsTest(unittest.TestCase):
    def test_track_a_antiping_v2_core_and_bridge(self):
        sg = read_text("colgram-core/src/main/java/org/colgram/core/ColgramSpamGuard.java")
        br = read_text("scripts/templates/ColgramNativeColemailerBridge.java")
        self.assertIn("COLD_AD_OUTREACH_RE", sg)
        self.assertIn("ZAZYVALA_RE", sg)
        self.assertIn("TG_RESOLVE_DOMAIN_RE", sg)
        self.assertIn("isSelfDomainUrl(", sg)
        self.assertIn("boolean isBotSender", sg)
        self.assertIn("matchesAnySignature(", sg)
        self.assertIn("!PING_PHANTOM.equals(pingKind)", sg)
        # Bridge fixes: Ghost Read per-message clear, Ghost Online read-only scan, 40-dialog queue, 5-arg overload
        self.assertIn("runAllowingSpamMentionClear", br)
        self.assertIn("MAX_RECONCILE_DIALOGS_PER_PASS", br)
        self.assertIn("resetMentionsCount(", br)
        self.assertIn("boolean isSupergroup", br)
        self.assertIn("TL_messageEntityBlockquote", br)
        self.assertIn("reply_to_peer_id", br)

    def test_track_b_network_proxy_vpn(self):
        pb = read_text("colgram-core/src/main/java/org/colgram/core/ColgramProfileBuilder.java")
        pm = read_text("colgram-core/src/main/java/org/colgram/core/ColgramProxyManager.java")
        me = read_text("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Engine.java")
        mc = read_text("colgram-core/src/main/java/org/colgram/core/net/MasqueH2Carrier.java")
        mv = read_text("colgram-core/src/main/java/org/colgram/core/ColgramMasqueVpnService.java")
        sb = read_text("vendor/colgram-singbox/src/main/java/org/colgram/singbox/ColgramVpnService.java")
        self.assertIn('"hijack-dns"', pb)
        self.assertIn('"dns-bootstrap"', pb)
        self.assertIn('"default_domain_resolver"', pb)
        self.assertIn("ColgramDpiBypass.isSubscriptionVpnActive()", pm)
        self.assertIn("nextReconnectAtMs > 0L", me)
        self.assertIn("MAX_IO_WORKERS = MAX_WORKERS * 2", me)
        self.assertIn("ver == 6", mc)
        self.assertIn("reloadingOwnTun", sb)
        self.assertNotIn("builder.excludeRoute(new android.net.IpPrefix(edgeAddr, 32));\n      }\n      v4EdgeExcluded = true;", mv)
        # v4EdgeExcluded must be inside API >= 33 block
        idx = mv.indexOf("v4EdgeExcluded = true;") if hasattr(mv, "indexOf") else mv.index("v4EdgeExcluded = true;")
        self.assertIn("SDK_INT >= 33", mv[max(0, idx - 260):idx])

    def test_track_c_privacy_backup_lifecycle(self):
        db = read_text("colgram-core/src/main/java/org/colgram/core/ColgramDatabase.java")
        hh = read_text("colgram-core/src/main/java/org/colgram/core/ColgramHookHandler.java")
        pw = read_text("colgram-core/src/main/java/org/colgram/core/ColgramPresenceWatchlistStore.java")
        ck = read_text("colgram-core/src/main/java/org/colgram/core/ColgramCloak.java")
        bk = read_text("colgram-core/src/main/java/org/colgram/core/ColgramPersistentBackup.java")
        fg = read_text("colgram-core/src/main/java/org/colgram/core/ColgramForegroundService.java")
        ub = read_text("colgram-core/src/main/java/org/colgram/core/ColgramUiBridge.java")
        cg = read_text("colgram-core/src/main/java/org/colgram/core/ColgramCrashGuard.java")
        self.assertIn("SELECT COUNT(*) FROM \" + TABLE_COLLAPSED_SPAM", db)
        self.assertIn("isMessageMarkedDeleted(", hh)
        self.assertIn("continuingOnlineSession", pw)
        import json as _json
        _pinned_ver = _json.loads(read_text("config/telegram-native.json"))["telegram_version"]
        self.assertNotIn('"12.10.6"', ck)
        self.assertIn(f'"{_pinned_ver}"', ck)
        self.assertIn("ColgramStorageOptimizer.atomicReplaceFile(", bk)
        self.assertIn("isBatteryExemptionGranted(", fg)
        self.assertIn("scheduleKolitiGraceUnloadIfEnabled", ub)
        self.assertNotIn("import org.colgram.core.ColgramAi", ub)
        self.assertIn("executeHousekeeping(", cg)

    def test_track_d_koliti_ai_and_nexus(self):
        eng = read_text("colgram-core/src/main/java/org/colgram/core/ColgramAiEngine.java")
        tools = read_text("colgram-core/src/main/java/org/colgram/core/ColgramAiAgentTools.java")
        ctx = read_text("colgram-core/src/main/java/org/colgram/core/ColgramAiContextEngine.java")
        ws = read_text("colgram-core/src/main/java/org/colgram/core/ColgramAiWebSearch.java")
        mem = read_text("colgram-core/src/main/java/org/colgram/core/ColgramAiMemoryStore.java")
        voice = read_text("colgram-core/src/main/java/org/colgram/core/ColgramKolitiVoice.java")
        mm = read_text("colgram-core/src/main/java/org/colgram/core/ColgramAiModelManager.java")
        ne = read_text("vendor/colgram-llama/cpp/nexus/nexus_engine.cpp")
        ge = read_text("vendor/colgram-llama/cpp/nexus/nexus_gemm_ext.cpp")
        vi = read_text("vendor/colgram-llama/cpp/nexus/nexus_qwen3vl_vision.cpp")
        jni = read_text("vendor/colgram-llama/cpp/colgram_llama_jni.cpp")
        self.assertIn("messagingActionExecuted", eng)
        self.assertIn("isTemporalQuery", eng)
        self.assertIn("warmUpCancelled", eng)
        self.assertIn("queryHasMemoryIntent", tools)
        self.assertIn("NATIVE_PARAM_SELF_CLOSE_EQ", tools)
        self.assertIn("IN_CHAT_SEND", tools)
        self.assertIn("public static boolean isTemporalQuery", ctx)
        self.assertIn("boolean anyRate", ws)
        self.assertIn("parseFactsJsonArray", mem)
        self.assertIn("deleteRecursive(File f)", voice)
        self.assertIn("isMaxAnonymityEnabled()", voice)
        self.assertIn("src.renameTo(dst)", mm)
        self.assertIn("trim_thread_local_scratch()", ne)
        self.assertIn("encode_user_turn_safe", ne)
        self.assertIn("trim_thread_local_scratch()", ge)
        self.assertNotIn("k_means.resize", ne)
        self.assertNotIn("k_mins.resize", ne)
        self.assertNotIn("k_maxs.resize", ne)
        self.assertIn("if (!read_f32_vec(", vi)
        self.assertIn("minP >= 0.0f", jni)

    def test_track_e_ui_templates_and_boundary(self):
        fake = read_text("scripts/templates/ColgramFakeChatActivity.java")
        ai_act = read_text("scripts/templates/ColgramAiActivity.java")
        sheet = read_text("scripts/templates/ColgramAiSheet.java")
        orb = read_text("scripts/templates/ColgramGlobalOrbController.java")
        uikit = read_text("scripts/templates/ColgramUiKit.java")
        gs = read_text("scripts/templates/ColgramGuideSheet.java")
        gsv = read_text("scripts/templates/ColgramGuideStageView.java")
        self.assertIn("showDialog(dialog, false, dismissListener)", fake)
        self.assertIn("StagedUri", fake)
        self.assertIn("onViewDetachedFromWindow", ai_act)
        self.assertIn("HISTORY_PAGE_SIZE = 40", sheet)
        self.assertIn("STREAM_UI_THROTTLE_MS", sheet)
        self.assertIn("mediaThumbCache", sheet)
        self.assertIn("lastAppliedOrbState", orb)
        self.assertIn("ColgramAeroStyler.applyKolitiAvatar(", uikit)
        self.assertIn("ColgramBuildFlags.KOLITI_ENABLED", uikit)
        self.assertIn("ColgramAeroStyler.applyKolitiAvatar(", gs)
        self.assertIn("ColgramAeroStyler.loadKolitiAvatarBitmap(", gsv)

    def test_track_f_patcher_cg81_and_cg71(self):
        p81 = read_text("scripts/cg81_audit_fixes_patches.py")
        p71 = read_text("scripts/cg71_presence_power_patches.py")
        ap = read_text("scripts/apply-patches.py")
        self.assertIn("cg81_audit_fixes_patches", ap)
        self.assertIn("shouldBypassFlagSecure", p81)
        self.assertIn("QrShareServer", p81)
        self.assertIn("isValidMessageIdForDialog", p81)
        self.assertIn("shouldPreserveDeletedForDialog", p81)
        self.assertIn("shouldPauseDecorativeAnimations", p71)
        self.assertEqual(ap.count("_cg28_short_poll_miss ="), 1)

    def test_pure_lf_on_new_and_core_files(self):
        for rel in (
            "scripts/cg81_audit_fixes_patches.py",
            "scripts/test_cg81_audit_fixes_contracts.py",
            "tests/java/org/colgram/core/ColgramCg81AuditFixesTest.java",
            "colgram-core/src/main/java/org/colgram/core/ColgramKolitiVoice.java",
            "vendor/colgram-llama/cpp/nexus/nexus_engine.cpp",
            "vendor/colgram-llama/cpp/nexus/nexus_gemm_ext.cpp",
            "vendor/colgram-llama/cpp/nexus/nexus_io_portable.hpp",
            "vendor/colgram-llama/cpp/nexus/nexus_qwen3vl_vision.cpp",
            "vendor/colgram-llama/cpp/colgram_llama_jni.cpp",
        ):
            data = (ROOT / rel).read_bytes()
            self.assertNotIn(b"\r", data, f"CR found in LF-required file: {rel}")


if __name__ == "__main__":
    unittest.main()
