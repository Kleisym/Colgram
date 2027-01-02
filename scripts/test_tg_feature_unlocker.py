#!/usr/bin/env python3
"""Unit and temp-copy integration tests for scripts/tg_feature_unlocker.py."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPTS_DIR.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import tg_feature_unlocker as unlocker  # noqa: E402
import update_upstream  # noqa: E402


def _write_java(root: Path, rel_path: str, content: str, eol: str = "\n") -> Path:
    path = root / rel_path
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="") as f:
        f.write(content.replace("\r\n", "\n").replace("\n", eol))
    return path


def _analyze_eol(path: Path) -> tuple[int, int]:
    data = path.read_bytes()
    crlf = data.count(b"\r\n")
    bare_lf = data.count(b"\n") - crlf
    return crlf, bare_lf


class TgFeatureUnlockerTest(unittest.TestCase):
    def _base_manifest(self) -> dict:
        return {
            "schema_version": 1,
            "baseline_version": "12.10.6",
            "denylist": unlocker.load_manifest()["denylist"],
            "server_enforced_registry": unlocker.load_manifest()["server_enforced_registry"],
            "auto_unlock_rules": [],
            "known_gates": [],
        }

    def test_scan_detects_new_is_premium_gate_and_rpc_context(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            _write_java(
                src,
                "TMessagesProj/src/main/java/org/telegram/ui/FutureFeatureActivity.java",
                """package org.telegram.ui;
public class FutureFeatureActivity {
    private void openLockedTab() {
        if (!UserConfig.getInstance(0).isPremium()) {
            showDialog(new PremiumFeatureBottomSheet(null, 1, true));
            return;
        }
        sendRequest(req, (res, err) -> {
            if (err != null && "PREMIUM_ACCOUNT_REQUIRED".equals(err.text)) {
                return;
            }
        });
    }
}
""",
            )
            # Colgram's own file must be skipped completely.
            _write_java(
                src,
                "TMessagesProj/src/main/java/org/telegram/ui/ColgramCustomActivity.java",
                """public class ColgramCustomActivity {
    void f() { if (!UserConfig.getInstance(0).isPremium()) {} }
}
""",
            )
            scan = unlocker.scan_telegram_source(str(src))
            paths = {g["rel_path"] for g in scan["gates"]}
            self.assertIn("TMessagesProj/src/main/java/org/telegram/ui/FutureFeatureActivity.java", paths)
            self.assertFalse(any("ColgramCustomActivity" in p for p in paths))

            prem_gates = [g for g in scan["gates"] if g["gate_kind"] == "is_premium_gate"]
            self.assertEqual(len(prem_gates), 1)
            self.assertEqual(prem_gates[0]["symbol_or_key"], "openLockedTab")
            self.assertIn("PremiumFeatureBottomSheet", prem_gates[0]["signals"])
            self.assertIn("PREMIUM_ACCOUNT_REQUIRED", prem_gates[0]["rpc_errors"])

            manifest = self._base_manifest()
            diff = unlocker.diff_scan_with_baseline(scan, manifest)
            self.assertEqual(len(diff["new_gates"]), 2)
            by_kind = {g["gate_kind"]: g for g in diff["new_gates"]}
            self.assertEqual(by_kind["is_premium_gate"]["classification"], "SERVER_ENFORCED")
            self.assertEqual(by_kind["upsell_suppression"]["classification"], "NEEDS_REVIEW")

    def test_app_global_config_diff_tracks_new_changed_disappeared_and_ignores_line_shifts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src_v1 = Path(tmp) / "v1"
            src_v2 = Path(tmp) / "v2"
            _write_java(
                src_v1,
                "TMessagesProj/src/main/java/org/telegram/messenger/AppGlobalConfig.java",
                """package org.telegram.messenger;
public class AppGlobalConfig {
    public final ConfigBoolean alphaFlag = ofBoolean("alpha_flag_enabled", false);
    public final ConfigBoolean goneFlag = ofBoolean("gone_flag_enabled", false);
    public final ConfigInt stableCap = ofInt("stable_cap_limit", 10);
}
""",
            )
            _write_java(
                src_v1,
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                """package org.telegram.messenger;
public class MessagesController {
    private void applyAppConfig(Object o) {
        switch (k) {
            case "legacy_news_tab":
                break;
        }
    }
}
""",
            )
            scan_v1 = unlocker.scan_telegram_source(str(src_v1))
            manifest = self._base_manifest()
            manifest["known_gates"] = unlocker.seed_known_gates_from_scan(scan_v1, manifest)

            # v2 shifts lines, changes alphaFlag default, removes goneFlag, adds betaFlag.
            _write_java(
                src_v2,
                "TMessagesProj/src/main/java/org/telegram/messenger/AppGlobalConfig.java",
                """package org.telegram.messenger;
public class AppGlobalConfig {
    // Extra header line 1
    // Extra header line 2
    // Extra header line 3
    public final ConfigBoolean alphaFlag = ofBoolean("alpha_flag_enabled", true);
    public final ConfigInt stableCap = ofInt("stable_cap_limit", 10);
    public final ConfigBoolean betaFlag = ofBoolean("future_feed_tab_enabled", false);
}
""",
            )
            _write_java(
                src_v2,
                "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                """package org.telegram.messenger;
public class MessagesController {
    // shifted
    private void applyAppConfig(Object o) {
        switch (k) {
            case "legacy_news_tab":
                break;
            case "new_posts_feed_enabled":
                break;
        }
    }
}
""",
            )
            scan_v2 = unlocker.scan_telegram_source(str(src_v2))
            diff = unlocker.diff_scan_with_baseline(scan_v2, manifest)

            new_syms = {g["symbol_or_key"] for g in diff["new_gates"]}
            changed_syms = {g["symbol_or_key"] for g in diff["changed_gates"]}
            gone_syms = {g["symbol_or_key"] for g in diff["disappeared_gates"]}

            self.assertEqual(new_syms, {"future_feed_tab_enabled", "new_posts_feed_enabled"})
            self.assertEqual(changed_syms, {"alpha_flag_enabled"})
            self.assertEqual(gone_syms, {"gone_flag_enabled"})
            # stableCap and legacy_news_tab only shifted lines -> unchanged!
            self.assertEqual(diff["unchanged_count"], 2)

    def test_debug_gate_ignores_filelog_and_diagnostics_but_catches_real_gates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            _write_java(
                src,
                "TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java",
                """public class BuildVars {
    public static boolean DEBUG_VERSION = false;
    public static boolean DEBUG_PRIVATE_VERSION = false;
}
""",
            )
            _write_java(
                src,
                "TMessagesProj/src/main/java/org/telegram/ui/SampleFlags.java",
                """public class SampleFlags {
    void noisyOne() {
        if (BuildVars.DEBUG_VERSION) FileLog.d("hi");
        if (BuildVars.DEBUG_VERSION) {
            FileLog.e("multi");
        }
        if (BuildVars.DEBUG_VERSION) Log.i("tag", "msg");
    }
    void dumpCanvas() {
        if (BuildVars.DEBUG_PRIVATE_VERSION) drawDebugBox();
    }
    boolean futureHiddenFeatureAvailable() {
        return BuildVars.DEBUG_VERSION;
    }
}
""",
            )
            scan = unlocker.scan_telegram_source(str(src))
            debug_gates = [g for g in scan["gates"] if g["gate_kind"] == "debug_gate"]
            self.assertEqual(len(debug_gates), 1)
            self.assertEqual(debug_gates[0]["symbol_or_key"], "futureHiddenFeatureAvailable")

    def test_hidden_tl_class_regex_avoids_edit_chat_about_false_positive(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            _write_java(
                src,
                "TMessagesProj/src/main/java/org/telegram/tgnet/TLRPC.java",
                """public class TLRPC {
    public static class TL_messages_editChatAbout {}
    public static class TL_channels_searchPosts {}
    public static class TL_profileTabPosts {}
    public static class TL_channels_getChannelRecommendations {}
}
""",
            )
            scan = unlocker.scan_telegram_source(str(src))
            syms = {g["symbol_or_key"] for g in scan["gates"] if g["gate_kind"] == "hidden_tab_or_ui"}
            self.assertEqual(
                syms,
                {"TL_channels_searchPosts", "TL_profileTabPosts", "TL_channels_getChannelRecommendations"},
            )

    def test_strict_denylist_blocks_even_with_empty_manifest_denylist(self) -> None:
        forbidden_rules = [
            {
                "id": "spoof_user_config",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java",
                "symbols": ["isPremium"],
                "target": "    public boolean isPremium() { return user.premium; }",
                "replacement": "    public boolean isPremium() { return true; }",
            },
            {
                "id": "stars_hack",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarsController.java",
                "symbols": ["getBalance"],
                "target": "return balance;",
                "replacement": "return 999999;",
            },
            {
                "id": "contact_premium",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                "symbols": ["contact_require_premium"],
                "target": "contact_require_premium = true;",
                "replacement": "contact_require_premium = false;",
            },
            {
                "id": "flood_wait",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
                "symbols": ["checkPremiumFloodWait"],
                "target": "checkPremiumFloodWait();",
                "replacement": "// skipped",
            },
            {
                "id": "max_accounts",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/messenger/SharedConfig.java",
                "symbols": ["MAX_ACCOUNT_COUNT"],
                "target": "public static final int MAX_ACCOUNT_COUNT = 5;",
                "replacement": "public static final int MAX_ACCOUNT_COUNT = 10;",
            },
            {
                "id": "connections_mgr",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
                "symbols": ["sendRequest"],
                "target": "foo();",
                "replacement": "bar();",
            },
            {
                "id": "freeze_bypass",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
                "symbols": ["freeze_since_date"],
                "target": "freeze_since_date = 1;",
                "replacement": "freeze_since_date = 0;",
            },
            {
                "id": "file_loader_4gb",
                "rel_path": "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
                "symbols": ["upload"],
                "target": "int max = 2000;",
                "replacement": "int max = 4000;",
            },
        ]
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            # Even when the manifest's denylist is wiped, hardcoded safety floor MUST refuse every rule.
            by_file: dict[str, list[str]] = {}
            for r in forbidden_rules:
                by_file.setdefault(r["rel_path"], []).append(r["target"])
            for rel, targets in by_file.items():
                _write_java(src, rel, "class X {\n" + "\n".join(targets) + "\n}\n")
            manifest_path = src / "malicious_manifest.json"
            manifest_path.write_text(
                json.dumps(
                    {
                        "schema_version": 1,
                        "baseline_version": "12.10.6",
                        "denylist": [],
                        "server_enforced_registry": [],
                        "auto_unlock_rules": forbidden_rules,
                        "known_gates": [],
                    },
                    indent=2,
                ),
                encoding="utf-8",
            )
            res = unlocker.apply_auto_unlocks(str(src), manifest_path=str(manifest_path))
            self.assertFalse(res["ok"])
            self.assertEqual(res["applied"], [])
            self.assertEqual(len(res["denied_refused"]), len(forbidden_rules))
            # Confirm zero files were modified.
            for r in forbidden_rules:
                content = (src / r["rel_path"]).read_text(encoding="utf-8")
                self.assertIn(r["target"], content)

    def test_server_enforced_registry_requires_explicit_shell_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            rel = "TMessagesProj/src/main/java/org/telegram/ui/Components/PostsSearchContainer.java"
            _write_java(src, rel, "class PostsSearchContainer {\n    void load() { req.flags |= 2; }\n}\n")
            manifest_path = src / "manifest.json"
            manifest = self._base_manifest()
            manifest["auto_unlock_rules"] = [
                {
                    "id": "bad_rpc_rule",
                    "rel_path": rel,
                    "symbols": ["load"],
                    "target": "req.flags |= 2;",
                    "replacement": "req.flags |= 0;",
                }
            ]
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            res = unlocker.apply_auto_unlocks(str(src), manifest_path=str(manifest_path))
            self.assertFalse(res["ok"])
            self.assertEqual(res["applied"], [])
            self.assertEqual(len(res["denied_refused"]), 1)

    def test_two_pass_eol_preserving_idempotency_and_custom_eol_fn(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            lf_rel = "TMessagesProj/src/main/java/org/telegram/ui/LfDemo.java"
            crlf_rel = "TMessagesProj/src/main/java/org/telegram/ui/CrlfDemo.java"
            lf_file = _write_java(src, lf_rel, "class LfDemo {\n    boolean locked = true;\n}\n", eol="\n")
            crlf_file = _write_java(src, crlf_rel, "class CrlfDemo {\n    boolean locked = true;\n}\n", eol="\r\n")

            manifest = self._base_manifest()
            manifest["auto_unlock_rules"] = [
                {
                    "id": "lf_unlock",
                    "rel_path": lf_rel,
                    "symbols": ["locked"],
                    "marker": "/* colgram-unlock: lf_unlock */",
                    "target": "    boolean locked = true;",
                    "replacement": "    boolean locked = false; /* colgram-unlock: lf_unlock */",
                },
                {
                    "id": "crlf_unlock",
                    "rel_path": crlf_rel,
                    "symbols": ["locked"],
                    "marker": "/* colgram-unlock: crlf_unlock */",
                    "target": "    boolean locked = true;",
                    "replacement": "    boolean locked = false; /* colgram-unlock: crlf_unlock */",
                },
            ]
            manifest_path = src / "manifest.json"
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")

            calls: list[str] = []

            def fake_eol_patch_fn(filepath: str, target: str, replacement: str, description: str = "") -> bool:
                calls.append(description)
                return unlocker._builtin_patch_file_eol(filepath, target, replacement, description)

            r1 = unlocker.apply_auto_unlocks(str(src), manifest_path=str(manifest_path), eol_patch_fn=fake_eol_patch_fn)
            self.assertTrue(r1["ok"])
            self.assertEqual(r1["applied"], ["lf_unlock", "crlf_unlock"])
            self.assertEqual(r1["already_applied"], [])
            self.assertEqual(len(calls), 2)

            lf_bytes_p1 = lf_file.read_bytes()
            crlf_bytes_p1 = crlf_file.read_bytes()
            self.assertEqual(_analyze_eol(lf_file)[0], 0)
            self.assertGreater(_analyze_eol(lf_file)[1], 0)
            self.assertGreater(_analyze_eol(crlf_file)[0], 0)
            self.assertEqual(_analyze_eol(crlf_file)[1], 0)

            r2 = unlocker.apply_auto_unlocks(str(src), manifest_path=str(manifest_path), eol_patch_fn=fake_eol_patch_fn)
            self.assertTrue(r2["ok"])
            self.assertEqual(r2["applied"], [])
            self.assertEqual(r2["already_applied"], ["lf_unlock", "crlf_unlock"])
            self.assertEqual(len(calls), 2)  # Pass 2 must not re-invoke patcher on already-applied rules.
            self.assertEqual(lf_file.read_bytes(), lf_bytes_p1)
            self.assertEqual(crlf_file.read_bytes(), crlf_bytes_p1)

    def test_strict_report_exit_code_and_update_upstream_scan_gates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            _write_java(src, "gradle.properties", "APP_VERSION_NAME=12.10.6\n")
            _write_java(
                src,
                "TMessagesProj/src/main/java/org/telegram/messenger/AppGlobalConfig.java",
                """public class AppGlobalConfig {
    public final ConfigBoolean surprise = ofBoolean("brand_new_news_tab_enabled", false);
}
""",
            )
            empty_manifest = src / "empty_manifest.json"
            empty_manifest.write_text(json.dumps(self._base_manifest()), encoding="utf-8")

            proc = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(SCRIPTS_DIR / "tg_feature_unlocker.py"),
                    "--scan",
                    str(src),
                    "--diff-baseline",
                    str(empty_manifest),
                    "--strict-report",
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 2)
            self.assertIn("brand_new_news_tab_enabled", proc.stdout)

            report = update_upstream.inspect_upstream_status(
                repo_root=str(REPO_ROOT),
                telegram_dir=str(src),
                override_remote_tag="release-12.11.0_6000",
                scan_gates=True,
                gates_manifest=str(empty_manifest),
            )
            self.assertTrue(report["feature_gates_ok"])
            self.assertEqual(len(report["feature_gates"]["new_gates"]), 1)
            md = update_upstream.format_markdown_report(report)
            self.assertIn("Newly Discovered TG Feature Gates", md)

    def test_real_telegram_src_temp_copy_two_pass_idempotency(self) -> None:
        tg_src = REPO_ROOT / "Telegram-Src"
        if not tg_src.is_dir():
            self.skipTest("Local Telegram-Src not present")
        manifest = unlocker.load_manifest(str(REPO_ROOT / "config" / "tg_feature_gates.json"))
        rules = manifest["auto_unlock_rules"]
        rel_paths = sorted({r["rel_path"] for r in rules})
        self.assertGreaterEqual(len(rules), 10)

        with tempfile.TemporaryDirectory() as tmp:
            dst = Path(tmp)
            orig_eols: dict[str, tuple[int, int]] = {}
            for rel in rel_paths:
                src_file = tg_src / rel
                self.assertTrue(src_file.is_file(), f"Missing target file: {src_file}")
                dst_file = dst / rel
                dst_file.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src_file, dst_file)
                orig_eols[rel] = _analyze_eol(src_file)
            for meta_rel in ("Tools/old_method_names.txt", "TMessagesProj/src/main/tlgen/methods.tlgen"):
                meta_src = tg_src / meta_rel
                if meta_src.is_file():
                    meta_dst = dst / meta_rel
                    meta_dst.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(meta_src, meta_dst)

            r1 = unlocker.apply_auto_unlocks(str(dst), manifest_path=str(REPO_ROOT / "config" / "tg_feature_gates.json"))
            self.assertTrue(r1["ok"], f"Pass 1 failed: {r1}")
            # Live Telegram-Src may already have CG47 auto-unlocks applied; require every rule either applied or already_applied.
            self.assertEqual(len(r1["applied"]) + len(r1["already_applied"]), len(rules))
            self.assertEqual(r1["missed"], [])
            self.assertEqual(r1["denied_refused"], [])

            p1_bytes: dict[str, bytes] = {}
            for rel in rel_paths:
                dst_file = dst / rel
                p1_bytes[rel] = dst_file.read_bytes()
                orig_crlf, orig_lf = orig_eols[rel]
                new_crlf, new_lf = _analyze_eol(dst_file)
                if orig_crlf > 0 and orig_lf == 0:
                    self.assertEqual(new_lf, 0, f"CRLF file got bare LF: {rel}")
                    self.assertGreater(new_crlf, 0)
                elif orig_lf > 0 and orig_crlf == 0:
                    self.assertEqual(new_crlf, 0, f"LF file got CRLF: {rel}")
                    self.assertGreater(new_lf, 0)

            # Verify key functional invariants on patched temp files.
            posts = (dst / "TMessagesProj/src/main/java/org/telegram/ui/Components/PostsSearchContainer.java").read_text(encoding="utf-8")
            self.assertIn("colgramPremiumRequired = true;", posts)
            self.assertIn("colgramPremiumRequired = false;", posts)
            self.assertNotIn('new PremiumPreviewFragment("search")', posts)

            rec = (dst / "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChannelRecommendationsCell.java").read_text(encoding="utf-8")
            self.assertIn("final boolean isPremium = true; /* colgram-unlock: channel_recommendations_cell_unlock */", rec)
            self.assertIn("isLock = true;", rec)

            r2 = unlocker.apply_auto_unlocks(str(dst), manifest_path=str(REPO_ROOT / "config" / "tg_feature_gates.json"))
            self.assertTrue(r2["ok"], f"Pass 2 failed: {r2}")
            self.assertEqual(r2["applied"], [])
            self.assertEqual(len(r2["already_applied"]), len(rules))
            for rel in rel_paths:
                self.assertEqual((dst / rel).read_bytes(), p1_bytes[rel], f"Pass 2 mutated {rel}")


if __name__ == "__main__":
    unittest.main()
