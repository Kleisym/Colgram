#!/usr/bin/env python3
"""CG87 contract checks for Telegram 13.5.0 migration and tlgen-aware auto-updater."""
from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import tlgen_migrate  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


class TestCg87Tg1350AutoUpdateContracts(unittest.TestCase):
    def test_manifest_and_cloak_pinned_to_1350_or_newer(self):
        manifest_path = ROOT / "config" / "telegram-native.json"
        self.assertEqual(0, manifest_path.read_bytes().count(b"\r"), "manifest must be pure LF")
        data = json.loads(_read(manifest_path))
        ver = str(data["telegram_version"])
        ver_tuple = tuple(int(p) for p in ver.split(".")[:3])
        self.assertGreaterEqual(ver_tuple, (13, 5, 0), f"expected >= 13.5.0, got {ver}")
        self.assertEqual(data.get("required_jni_descriptor"), "(IJIIIZII)V")
        self.assertEqual(len(data.get("entries") or {}), 8)

        cloak_path = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramCloak.java"
        self.assertEqual(0, cloak_path.read_bytes().count(b"\r"), "ColgramCloak.java must be pure LF")
        cloak = _read(cloak_path)
        self.assertIn(f'DEFAULT_APP_VERSION = "{ver}"', cloak)
        self.assertNotIn('"13.4.6"', cloak)

    def test_consolidated_patch_matches_manifest_and_is_lf(self):
        data = json.loads(_read(ROOT / "config" / "telegram-native.json"))
        ver = str(data["telegram_version"])
        patch_path = ROOT / "patches" / f"010-colgram-{ver}-consolidated.patch"
        self.assertTrue(patch_path.is_file(), f"missing {patch_path}")
        raw = patch_path.read_bytes()
        self.assertEqual(0, raw.count(b"\r"), "consolidated patch must be pure LF")
        old_patch = ROOT / "patches" / "010-colgram-13.4.6-consolidated.patch"
        self.assertFalse(old_patch.exists(), "obsolete 13.4.6 consolidated patch must be removed")
        patch_txt = raw.decode("utf-8", errors="replace")
        for ln in patch_txt.splitlines():
            if ln.startswith("+") and not ln.startswith("+++"):
                body = ln[1:]
                self.assertFalse(
                    body.startswith("<<<<<<<") or body.startswith(">>>>>>>"),
                    f"conflict marker leaked into patch: {body[:80]}",
                )

    def test_tlgen_migrate_translation_semantics(self):
        renames = tlgen_migrate.parse_renames_text(
            "TLRPC.TL_messages_getHistory TLMethod_messages_getHistory\n"
            "TLRPC.TL_baseThemeDay TLGen_BaseTheme.baseThemeDay\n"
            "TLRPC.TL_boolTrue TLGen_Bool.boolTrue\n",
            "method auth.importBotAuthorization#67a3ff2c\n",
        )
        self.assertEqual(
            renames["TLRPC.TL_auth_importBotAuthorization"],
            "TLMethod_auth_importBotAuthorization",
        )
        sample = (
            "package org.telegram.example;\n"
            "import org.telegram.tgnet.TLRPC;\n"
            "class Foo {\n"
            "    void bar(Object res, Object theme) {\n"
            "        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();\n"
            "        boolean ok = res instanceof TLRPC.TL_boolTrue;\n"
            "        boolean day = theme instanceof TLRPC.TL_baseThemeDay;\n"
            "        Object t = new TLRPC.TL_baseThemeDay();\n"
            "    }\n"
            "}\n"
        )
        out, count = tlgen_migrate.translate_java_source(sample, renames)
        self.assertGreaterEqual(count, 4)
        self.assertIn("TLMethod_messages_getHistory req = new TLMethod_messages_getHistory();", out)
        self.assertIn("TLGen_Bool.boolTrue.is(res)", out)
        self.assertIn("theme == TLGen_BaseTheme.baseThemeDay", out)
        self.assertIn("Object t = TLGen_BaseTheme.baseThemeDay;", out)
        self.assertIn("import org.telegram.tlgen.*;", out)
        self.assertNotIn("import org.telegram.tgnet.TLRPC;", out)

        out2, count2 = tlgen_migrate.translate_java_source(out, renames)
        self.assertEqual(0, count2)
        self.assertEqual(out, out2)

    def test_rebase_and_workflow_wiring(self):
        rebase = _read(SCRIPTS / "rebase_upstream.py")
        self.assertIn("tlgen_migrate", rebase)
        self.assertIn("tlgen_renames_loaded", rebase)
        self.assertIn("commit-tree", rebase)

        apply_p = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("tlgen_migrate", apply_p)
        self.assertIn("_TLGEN_RENAMES", apply_p)
        self.assertNotIn('"010-colgram-13.4.6-consolidated.patch"', apply_p)

        wf_path = ROOT / ".github" / "workflows" / "upstream-check.yml"
        self.assertEqual(0, wf_path.read_bytes().count(b"\r"), "upstream-check.yml must be pure LF")
        wf = _read(wf_path)
        self.assertIn("cron: '0 */6 * * *'", wf)
        self.assertIn("ColgramCloak.java", wf)
        self.assertIn("scripts/rebase_upstream.py", wf)

    def test_tlgen_migrate_mixed_anchor_marker_and_repo_walk(self):
        import tempfile

        renames = tlgen_migrate.parse_renames_text(
            "TLRPC.TL_messages_readMentions TLMethod_messages_readMentions\n"
            "TLRPC.TL_messages_affectedHistory TLGen_messages_AffectedHistory\n"
            "TLRPC.TL_stories_incrementStoryViews TLMethod_stories_incrementStoryViews\n"
        )
        tlgen_migrate.set_active_renames(renames)
        try:
            mixed_src = (
                "TLMethod_messages_readMentions req = new TLMethod_messages_readMentions();\n"
                "if (resp instanceof TLRPC.TL_messages_affectedHistory) {}\n"
            )
            anchor = (
                "TLRPC.TL_messages_readMentions req = new TLRPC.TL_messages_readMentions();\n"
                "if (resp instanceof TLRPC.TL_messages_affectedHistory) {}\n"
            )
            repl = "TLRPC.TL_messages_readMentions r = new TLRPC.TL_messages_readMentions();\n"
            matched = tlgen_migrate.find_matching_anchor(mixed_src, anchor, repl)
            self.assertIsNotNone(matched)
            self.assertEqual(matched[0], mixed_src)
            self.assertIn("TLMethod_messages_readMentions", matched[1])

            self.assertTrue(
                tlgen_migrate.is_marker_present(
                    "if (obj instanceof TLMethod_stories_incrementStoryViews)",
                    "TLRPC.TL_stories_incrementStoryViews",
                )
            )
            self.assertFalse(
                tlgen_migrate.is_marker_present(
                    "if (obj instanceof TLMethod_messages_readMentions)",
                    "TLRPC.TL_stories_incrementStoryViews",
                )
            )
        finally:
            tlgen_migrate.set_active_renames(None)

        with tempfile.TemporaryDirectory() as tmp:
            troot = Path(tmp)
            app_file = troot / "TMessagesProj" / "src" / "main" / "java" / "Foo.java"
            app_file.parent.mkdir(parents=True, exist_ok=True)
            app_file.write_text(
                "package org.telegram.foo;\n"
                "class Foo {\n"
                "    TLMethod_messages_readMentions r;\n"
                "}\n",
                encoding="utf-8",
            )
            core_file = troot / "colgram-core" / "src" / "main" / "java" / "Bar.java"
            core_file.parent.mkdir(parents=True, exist_ok=True)
            core_orig = (
                "package org.colgram.core;\n"
                "// mentions TLRPC.TL_messages_readMentions in javadoc\n"
                "class Bar {}\n"
            )
            core_file.write_text(core_orig, encoding="utf-8")

            files_changed, mentions = tlgen_migrate.migrate_repo_java(str(troot), names=renames)
            self.assertEqual(files_changed, 1)
            self.assertEqual(mentions, 0)
            self.assertIn("import org.telegram.tlgen.*;", app_file.read_text(encoding="utf-8"))
            self.assertEqual(core_file.read_text(encoding="utf-8"), core_orig)

            # Pass 2 must be a complete no-op.
            files_changed_2, mentions_2 = tlgen_migrate.migrate_repo_java(str(troot), names=renames)
            self.assertEqual((files_changed_2, mentions_2), (0, 0))

    def test_tlgen_migrate_and_rebase_files_are_pure_lf(self):
        for rel in (
            "scripts/tlgen_migrate.py",
            "scripts/rebase_upstream.py",
            "scripts/test_cg87_tg1350_autoupdate_contracts.py",
        ):
            self.assertEqual(0, (ROOT / rel).read_bytes().count(b"\r"), f"{rel} must be pure LF")


if __name__ == "__main__":
    unittest.main()
