#!/usr/bin/env python3
"""CG37 Track 1 contract tests: fast 4-stream APK updater, live progress UI, and upstream auto-sync workflows."""
from __future__ import annotations

import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest import mock

try:
    import yaml
except ImportError:
    yaml = None

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
TEMPLATES = SCRIPTS / "templates"
WORKFLOWS = ROOT / ".github/workflows"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import native_bootstrap  # noqa: E402
import update_upstream  # noqa: E402
import updater_patches  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace")


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool | None = None) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    bare_lf = raw.count(b"\n") - crlf
    tc.assertFalse(crlf and bare_lf, f"Mixed CRLF/LF in {path.name}")
    if os.name == "nt" and expect_crlf is not None:
        if expect_crlf:
            tc.assertEqual(bare_lf, 0, f"{path.name} must use pure CRLF on Windows")
        else:
            tc.assertEqual(crlf, 0, f"{path.name} must use pure LF")


class Cg37UpdaterAndSyncContractsTest(unittest.TestCase):
    def test_01_updater_policy_and_parallel_downloader_contracts(self):
        policy_path = CORE / "ColgramUpdatePolicy.java"
        _assert_uniform_eol(self, policy_path, expect_crlf=False)
        policy = _read(policy_path)
        for token in (
            "DEFAULT_PARALLEL_CHUNKS = 4",
            "public final long sizeBytes;",
            "public static final class ChunkRange",
            "public static List<ChunkRange> computeChunkRanges(",
            "public static int compareReleaseTags(",
            "public static boolean isSameReleaseTag(",
            "public static boolean isKolitiRuntimeFlavor(",
            "public static boolean detectKolitiEdition(",
            "public static String extractTagFromReleaseLocation(",
            "public static String parseUpstreamVersionFromGradleProperties(",
            "public static String parseCommitUpdateVersion(",
            "public static String formatSizeAndPercent(",
            "public static String formatSpeedAndEta(",
            "public static String formatDownloadProgress(",
            "public static String formatDownloadProgressWithEta(",
            "SHA_BUFFER_BYTES = 262144",
        ):
            self.assertIn(token, policy, f"ColgramUpdatePolicy missing: {token}")

        par_path = CORE / "ColgramParallelDownloader.java"
        self.assertTrue(par_path.is_file(), "Missing ColgramParallelDownloader.java")
        _assert_uniform_eol(self, par_path, expect_crlf=False)
        par = _read(par_path)
        for token in (
            "STREAM_BUFFER_BYTES = 262144",
            "PROGRESS_THROTTLE_MS = 150L",
            "RandomAccessFile",
            "CancelToken",
            "HTTP_PARTIAL",
            "downloadParallelChunks(",
            "downloadSingleStream(",
            "loadChunkStateIfValid(",
            "saveChunkStateSafe(",
        ):
            self.assertIn(token, par, f"ColgramParallelDownloader missing: {token}")

        http_path = CORE / "ColgramHttp.java"
        _assert_uniform_eol(self, http_path, expect_crlf=False)
        http = _read(http_path)
        for token in (
            'conn.setRequestProperty("Accept-Encoding", "identity");',
            "public static final class BinaryStreamProbe",
            "public static BinaryStreamProbe probeBinaryStream(",
            "public static String resolveRedirectLocation(",
            "ColgramDpiBypass.startImmediately()",
        ):
            self.assertIn(token, http, f"ColgramHttp missing: {token}")

        upd_path = CORE / "ColgramUpdater.java"
        _assert_uniform_eol(self, upd_path, expect_crlf=False)
        upd = _read(upd_path)
        for token in (
            "ColgramParallelDownloader.download(",
            "ColgramUpdatePolicy.detectKolitiEdition()",
            "ColgramHttp.resolveRedirectLocation(",
            "ExtendedDownloadProgressListener",
            "DownloadSnapshot",
            "EXPECTED_SIZE_BY_URL",
            "raw.githubusercontent.com/",
            "gradle.properties",
            "SHA256SUMS.txt",
            "ColgramUpdatePolicy.formatSizeAndPercent(",
            "ColgramUpdatePolicy.formatSpeedAndEta(",
            "ColgramUpdatePolicy.formatDownloadProgressWithEta(",
            "BUFFER_BYTES = 65536",
            "MAX_OTA_ATTEMPTS = 5",
        ):
            self.assertIn(token, upd, f"ColgramUpdater missing: {token}")
        self.assertNotIn("DownloadManager", upd)

    def test_02_live_progress_ui_templates_and_launch_patch_contracts(self):
        kit_path = TEMPLATES / "ColgramUiKit.java"
        _assert_uniform_eol(self, kit_path, expect_crlf=True)
        kit = _read(kit_path)
        for token in (
            "public static ProgressSheetHandle showOtaProgressSheet(",
            "public static ProgressSheetHandle startOtaDownloadWithSheet(",
            "public void setDownloadProgress(",
            "public void showErrorWithRetry(",
            "public void resetForRetry(",
            '"Повторить"',
            "ColgramProgressBarView",
            "ExtendedDownloadProgressListener",
        ):
            self.assertIn(token, kit, f"ColgramUiKit missing: {token}")

        ver_path = TEMPLATES / "ColgramVersionsActivity.java"
        _assert_uniform_eol(self, ver_path, expect_crlf=True)
        ver = _read(ver_path)
        for token in (
            "ColgramUiKit.showOtaProgressSheet(",
            "ExtendedDownloadProgressListener",
            "reattachActiveDownloadSheet(",
            "fetchLatestReleaseRedirectFallback(",
            "isKolitiFlavor()",
            "ColgramUpdatePolicy.isSameReleaseTag(",
            "raw.githubusercontent.com/",
            "gradle.properties",
            "parseCommitUpdateVersion(",
            "ColgramUpdater.downloadAndInstall(",
        ):
            self.assertIn(token, ver, f"ColgramVersionsActivity missing: {token}")
        self.assertEqual(ver.count("executor.execute("), 1)

        up_patch = _read(SCRIPTS / "updater_patches.py")
        self.assertIn("ColgramUiKit.startOtaDownloadWithSheet(", up_patch)
        self.assertIn("pending.expectedSizeBytes", up_patch)

    def test_03_workflows_yaml_valid_and_auto_sync_fixes_present(self):
        for name in ("upstream-check.yml", "build-colgram.yml"):
            p = WORKFLOWS / name
            self.assertTrue(p.is_file(), f"Missing workflow: {p}")
            _assert_uniform_eol(self, p, expect_crlf=False)
            text = _read(p)
            if yaml is not None:
                parsed = yaml.safe_load(text)
                self.assertIsInstance(parsed, dict, f"{name} did not parse to YAML dict")
                self.assertIn("jobs", parsed, f"{name} missing jobs key")

        up_yml = _read(WORKFLOWS / "upstream-check.yml")
        for token in (
            "GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}",
            "REMOTE_SHA=",
            "NATIVE_SYNC_OK=",
            "core.autocrlf=false",
            "--skip-native-pin",
            "native_bootstrap.py --check-jni",
            "config/upstream-pending.json",
            "gh pr create",
            "gh pr edit",
            "TMessagesProj_Modules/media",
        ):
            self.assertIn(token, up_yml, f"upstream-check.yml missing: {token}")

        build_yml = _read(WORKFLOWS / "build-colgram.yml")
        for token in (
            "resolved_ref:",
            "scripts/update_upstream.py --resolve-ref",
            "core.autocrlf=false",
            "scripts/test_cg37_updater_sync_contracts.py",
        ):
            self.assertIn(token, build_yml, f"build-colgram.yml missing: {token}")

        ap = _read(SCRIPTS / "apply-patches.py")
        self.assertIn("--skip-native-pin", ap)
        self.assertIn("COLGRAM_SKIP_NATIVE_PIN", ap)

    def test_04_update_upstream_resolver_auth_and_rate_limit_fallbacks(self):
        # Auth header uses GITHUB_TOKEN when set
        with mock.patch.dict(os.environ, {"GITHUB_TOKEN": "test_dummy_tok"}, clear=False):
            hdrs = update_upstream._github_headers()
            self.assertEqual(hdrs.get("Authorization"), "Bearer test_dummy_tok")

        self.assertEqual(
            update_upstream.parse_gradle_properties_version("APP_VERSION_CODE=7412\nAPP_VERSION_NAME=13.4.6\n"),
            "13.4.6",
        )
        self.assertEqual(
            update_upstream.parse_gradle_properties_version("APP_VERSION_NAME=12.10.6-colgram.ci282\n"),
            "12.10.6",
        )

        # Rate-limit fallback to raw gradle.properties when API throws 403
        with mock.patch.object(update_upstream, "_http_get_json", side_effect=OSError("HTTP 403")), \
             mock.patch.object(update_upstream, "fetch_gradle_properties_version", return_value="13.4.6"), \
             mock.patch.object(update_upstream, "fetch_latest_release_redirect_tag", return_value=None):
            self.assertEqual(update_upstream.fetch_latest_upstream_tag("DrKLO/Telegram"), "13.4.6")

        # resolve_upstream_ref resolves raw SHA, real tag, and commit-derived version string ("13.4.6")
        sha = "4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7"
        res_sha = update_upstream.resolve_upstream_ref(sha)
        self.assertEqual(res_sha["ref_type"], "commit")
        self.assertEqual(res_sha["checkout_ref"], sha)

        with mock.patch.object(update_upstream, "_resolve_git_tag_sha_only", return_value=None), \
             mock.patch.object(update_upstream, "fetch_tag_commit_sha", return_value=sha):
            res_ver = update_upstream.resolve_upstream_ref("13.4.6")
            self.assertEqual(res_ver["ref_type"], "commit")
            self.assertEqual(res_ver["checkout_ref"], sha)

        with mock.patch.object(update_upstream, "_resolve_git_tag_sha_only", return_value=sha):
            res_tag = update_upstream.resolve_upstream_ref("release-12.10.6_5900")
            self.assertEqual(res_tag["ref_type"], "tag")
            self.assertEqual(res_tag["checkout_ref"], "release-12.10.6_5900")

    def test_05_telegram_src_symbols_and_updater_patches_two_pass_idempotency(self):
        if not (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java").is_file():
            self.skipTest("Telegram-Src checkout not present")

        manifest = _read(TG_SRC / "TMessagesProj/src/main/AndroidManifest.xml")
        self.assertIn("android.permission.REQUEST_INSTALL_PACKAGES", manifest)
        self.assertIn("androidx.core.content.FileProvider", manifest)
        self.assertIn("${applicationId}.provider", manifest)

        build_vars = _read(TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java")
        self.assertIn("BUILD_VERSION_STRING", build_vars)

        jni_ok, actual, expected = native_bootstrap.check_jni_contract(TG_SRC)
        self.assertTrue(jni_ok, f"JNI contract mismatch on Telegram-Src: {actual} != {expected}")

        # Isolated 2-pass idempotency check for updater_patches.py on LaunchActivity + provider_paths + DataSettingsActivity
        rel_targets = [
            "TMessagesProj/src/main/res/xml/provider_paths.xml",
            "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/DataSettingsActivity.java",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "Telegram-Src"
            for rel in rel_targets:
                dst = repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            misses: list[str] = []
            rewrites: list[str] = []

            def make_patcher(track_rewrites: bool):
                def _eol(filepath: str, target: str, replacement: str, desc: str = "") -> bool:
                    p = Path(filepath)
                    raw = p.read_text(encoding="utf-8", errors="ignore")
                    nl = "\r\n" if "\r\n" in raw else "\n"
                    norm = raw.replace("\r\n", "\n")
                    t_norm = target.replace("\r\n", "\n")
                    r_norm = replacement.replace("\r\n", "\n")
                    if r_norm and r_norm in norm:
                        return True
                    if t_norm in norm:
                        p.write_text(norm.replace(t_norm, r_norm, 1).replace("\n", nl), encoding="utf-8", newline="")
                        if track_rewrites:
                            rewrites.append(desc or p.name)
                        return True
                    misses.append(desc or p.name)
                    return False

                return _eol, _eol

            p1, ep1 = make_patcher(False)
            updater_patches.apply(str(repo), p1, ep1)
            self.assertEqual(misses, [], f"Pass 1 misses: {misses}")
            launch_after = _read(repo / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java")
            self.assertIn("ColgramUiKit.startOtaDownloadWithSheet(", launch_after)
            self.assertIn("pending.expectedSizeBytes", launch_after)

            p2, ep2 = make_patcher(True)
            updater_patches.apply(str(repo), p2, ep2)
            self.assertEqual(misses, [], f"Pass 2 misses: {misses}")
            self.assertEqual(rewrites, [], f"Pass 2 unexpected rewrites: {rewrites}")


if __name__ == "__main__":
    unittest.main()
