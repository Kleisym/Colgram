#!/usr/bin/env python3
"""CG19 Workstream D tests: mtime-preserving sync_utils, local build speedups, and 4-job parallel CI."""

import hashlib
import importlib.util
import os
from pathlib import Path
import re
import sys
import tempfile
import unittest

try:
    import yaml
except ImportError:
    yaml = None

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import koliti_split_patches as ksp  # noqa: E402
import sync_utils  # noqa: E402


def _load_apply_patches():
    spec = importlib.util.spec_from_file_location("apply_patches_cg19", SCRIPTS / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class SyncUtilsTest(unittest.TestCase):
    def test_sync_file_if_changed_preserves_mtime_when_identical(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "src.txt"
            dst = tmp_dir / "sub" / "dst.txt"
            src.write_bytes(b"hello colgram")

            self.assertTrue(sync_utils.sync_file_if_changed(src, dst))
            old_ns = dst.stat().st_mtime_ns - 60_000_000_000
            os.utime(dst, ns=(old_ns, old_ns))
            recorded_ns = dst.stat().st_mtime_ns

            self.assertFalse(sync_utils.sync_file_if_changed(src, dst))
            self.assertEqual(dst.stat().st_mtime_ns, recorded_ns)

            src.write_bytes(b"hello world!!")
            self.assertTrue(sync_utils.sync_file_if_changed(src, dst))
            self.assertEqual(dst.read_bytes(), b"hello world!!")

    def test_sync_file_if_changed_large_fast_path_and_sha256(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "big.bin"
            dst = tmp_dir / "big_dst.bin"
            payload = b"A" * (1_048_576 + 128)
            src.write_bytes(payload)
            self.assertEqual(sync_utils.file_sha256(src), hashlib.sha256(payload).hexdigest())

            self.assertTrue(sync_utils.sync_file_if_changed(src, dst))
            self.assertEqual(src.stat().st_mtime_ns, dst.stat().st_mtime_ns)
            self.assertFalse(sync_utils.sync_file_if_changed(src, dst))

    def test_write_text_if_changed_preserves_eol_and_mtime(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "props.txt"
            self.assertTrue(sync_utils.write_text_if_changed(target, "a=1\nb=2\n", newline="\n"))
            old_ns = target.stat().st_mtime_ns - 60_000_000_000
            os.utime(target, ns=(old_ns, old_ns))

            self.assertFalse(sync_utils.write_text_if_changed(target, "a=1\nb=2\n"))
            self.assertEqual(target.stat().st_mtime_ns, old_ns)
            self.assertEqual(target.read_bytes(), b"a=1\nb=2\n")

            self.assertTrue(sync_utils.write_text_if_changed(target, "a=1\nb=3\n"))
            self.assertEqual(target.read_bytes(), b"a=1\nb=3\n")

            crlf_file = Path(tmp) / "crlf.txt"
            crlf_file.write_bytes(b"x=1\r\ny=2\r\n")
            self.assertFalse(sync_utils.write_text_if_changed(crlf_file, "x=1\ny=2\n"))
            self.assertTrue(sync_utils.write_text_if_changed(crlf_file, "x=1\ny=3\n"))
            self.assertEqual(crlf_file.read_bytes(), b"x=1\r\ny=3\r\n")

    def test_sync_tree_if_changed_prunes_and_ignores_defpackage(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            src = tmp_dir / "src"
            dst = tmp_dir / "dst"
            (src / "a").mkdir(parents=True)
            (src / "a" / "keep.java").write_text("class Keep {}", encoding="utf-8")
            (src / "a" / "skip.pyc").write_bytes(b"pyc")
            (src / "defpackage").mkdir(parents=True)
            (src / "defpackage" / "Noise.java").write_text("class Noise {}", encoding="utf-8")

            (dst / "defpackage").mkdir(parents=True)
            (dst / "defpackage" / "OldNoise.java").write_text("class OldNoise {}", encoding="utf-8")
            (dst / "stale_dir").mkdir(parents=True)
            (dst / "stale_dir" / "old.txt").write_text("stale", encoding="utf-8")

            copied, removed = sync_utils.sync_tree_if_changed(src, dst, ignore_names=("defpackage",))
            self.assertEqual(copied, 1)
            self.assertEqual(removed, 1)
            self.assertTrue((dst / "a" / "keep.java").is_file())
            self.assertFalse((dst / "a" / "skip.pyc").exists())
            self.assertFalse((dst / "stale_dir").exists())
            self.assertTrue((dst / "defpackage" / "OldNoise.java").is_file())
            self.assertFalse((dst / "defpackage" / "Noise.java").exists())

            keep_path = dst / "a" / "keep.java"
            old_ns = keep_path.stat().st_mtime_ns - 60_000_000_000
            os.utime(keep_path, ns=(old_ns, old_ns))
            copied2, removed2 = sync_utils.sync_tree_if_changed(src, dst, ignore_names=("defpackage",))
            self.assertEqual((copied2, removed2), (0, 0))
            self.assertEqual(keep_path.stat().st_mtime_ns, old_ns)


class PatcherMtimeAndSpeedTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.patcher = _load_apply_patches()

    def _make_minimal_repo(self, root: Path) -> None:
        (root / "TMessagesProj/src/main/java/org/telegram/ui").mkdir(parents=True)
        (root / "TMessagesProj/src/main/java/org/telegram/messenger").mkdir(parents=True)
        (root / "TMessagesProj/src/main/res/values-v31").mkdir(parents=True)
        (root / "TMessagesProj/src/main/res/drawable").mkdir(parents=True)
        (root / "TMessagesProj/src/main/res/drawable-nodpi").mkdir(parents=True)
        (root / "TMessagesProj/src/main/res/mipmap-xxhdpi").mkdir(parents=True)
        (root / "TMessagesProj_AppStandalone/src/main/res/drawable").mkdir(parents=True)
        (root / "TMessagesProj_AppStandalone/src/main/res/drawable-nodpi").mkdir(parents=True)
        (root / "TMessagesProj_AppStandalone/src/main/res/mipmap-xxhdpi").mkdir(parents=True)

        (root / "gradle.properties").write_text(
            "APP_VERSION_CODE=7112\nAPP_VERSION_NAME=12.10.6\nAPP_PACKAGE=org.telegram.messenger\n",
            encoding="utf-8",
        )
        (root / "settings.gradle").write_text("include ':TMessagesProj'\n", encoding="utf-8")
        (root / "build.gradle").write_text("buildscript {\n    repositories {\n    }\n    dependencies {\n    }\n}\n", encoding="utf-8")
        (root / "TMessagesProj/build.gradle").write_text(
            "android {\n    minSdkVersion 21\n    buildTypes {\n        release {\n            ndk.debugSymbolLevel = 'FULL'\n        }\n    }\n}\ndependencies {\n}\n",
            encoding="utf-8",
        )
        (root / "TMessagesProj/proguard-rules.pro").write_text("-keep class org.telegram.** { *; }\n", encoding="utf-8")
        (root / "TMessagesProj_AppStandalone/build.gradle").write_text(
            "apply plugin: 'com.android.application'\nandroid {\n"
            "    defaultConfig.applicationId = APP_PACKAGE\n    minSdkVersion 21\n"
            "    androidResources {\n        noCompress += \"pack\"\n    }\n"
            "    signingConfigs {\n        release {}\n    }\n"
            "    buildTypes {\n        standalone {}\n    }\n"
            "    sourceSets.standalone {\n        manifest.srcFile '../TMessagesProj/config/release/AndroidManifest_standalone.xml'\n    }\n"
            "    productFlavors {\n        afat {\n            ndk {\n                abiFilters \"armeabi-v7a\", \"arm64-v8a\", \"x86\", \"x86_64\"\n            }\n        }\n    }\n"
            "}\ndependencies {\n}\n",
            encoding="utf-8",
        )
        (root / "TMessagesProj/src/main/AndroidManifest.xml").write_text(
            '<manifest><uses-permission android:name="android.permission.INTERNET" />\n'
            '<application android:name="org.telegram.messenger.ApplicationLoader">\n    </application></manifest>\n',
            encoding="utf-8",
        )
        (root / "TMessagesProj_AppStandalone/src/main/AndroidManifest.xml").write_text(
            '<manifest><application android:name="org.telegram.messenger.ApplicationLoaderImpl" tools:replace="name"></application></manifest>\n',
            encoding="utf-8",
        )
        (root / "TMessagesProj/src/main/res/values-v31/styles.xml").write_text(
            '<resources><style name="Theme.TMessages.Start">'
            '<item name="android:windowSplashScreenAnimatedIcon">@drawable/tg_splash_320</item>'
            '<item name="android:windowSplashScreenBackground">#ffffff</item>'
            '</style></resources>\n',
            encoding="utf-8",
        )
        (root / "TMessagesProj/src/main/res/drawable/icon_background.xml").write_text("<shape/>", encoding="utf-8")
        (root / "TMessagesProj/src/main/res/drawable/icon_background_sa.xml").write_text("<shape/>", encoding="utf-8")

    def test_stamp_build_version_is_stable_when_env_unset(self):
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            props = repo / "gradle.properties"
            props.write_text("APP_VERSION_NAME=12.10.6\n", encoding="utf-8")
            old_env = os.environ.pop("COLGRAM_BUILD_STAMP", None)
            try:
                self.patcher.stamp_build_version(str(repo))
                first_text = props.read_text(encoding="utf-8")
                self.assertEqual(first_text, "APP_VERSION_NAME=12.10.6-colgram.local\n")
                old_ns = props.stat().st_mtime_ns - 60_000_000_000
                os.utime(props, ns=(old_ns, old_ns))

                self.patcher.stamp_build_version(str(repo))
                self.assertEqual(props.read_text(encoding="utf-8"), first_text)
                self.assertEqual(props.stat().st_mtime_ns, old_ns)

                props.write_text("APP_VERSION_NAME=12.10.6-colgram.ci210\n", encoding="utf-8")
                os.utime(props, ns=(old_ns, old_ns))
                self.patcher.stamp_build_version(str(repo))
                self.assertEqual(props.read_text(encoding="utf-8"), "APP_VERSION_NAME=12.10.6-colgram.ci210\n")
                self.assertEqual(props.stat().st_mtime_ns, old_ns)
            finally:
                if old_env is not None:
                    os.environ["COLGRAM_BUILD_STAMP"] = old_env

    def test_second_sync_pass_rewrites_zero_files_in_both_modes(self):
        for koliti in (True, False):
            with self.subTest(koliti=koliti), tempfile.TemporaryDirectory() as tmp:
                repo = Path(tmp)
                self._make_minimal_repo(repo)
                old_env = os.environ.pop("COLGRAM_BUILD_STAMP", None)
                try:
                    def run_pass():
                        self.patcher.configure_package_and_branding(str(repo))
                        self.patcher.stamp_build_version(str(repo))
                        self.patcher.apply_custom_app_icon(str(repo), str(ROOT / "assets/app_icon.png"))
                        self.patcher.inject_core(str(repo), str(ROOT / "colgram-core"), koliti_enabled=koliti)
                        self.patcher.sync_colgram_extra_templates_and_assets(str(repo), str(ROOT), koliti_enabled=koliti)
                        self.patcher.configure_chaquopy_build(str(repo))
                        self.patcher.configure_build_performance(str(repo))
                        ksp.apply(str(repo), lambda *a, **kw: True, lambda *a, **kw: True, koliti)

                    run_pass()
                    # Seed fake Gradle intermediates to verify same-mode run does NOT delete them
                    core_build = repo / "colgram-core/build"
                    core_build.mkdir(parents=True)
                    (core_build / "marker.txt").write_text("cached", encoding="utf-8")
                    merged_libs = repo / "TMessagesProj_AppStandalone/build/intermediates/merged_native_libs/afatRelease/out/lib/arm64-v8a"
                    merged_libs.mkdir(parents=True)
                    (merged_libs / "libtmessages.49.so").write_bytes(b"so")

                    tracked = [
                        repo / "gradle.properties",
                        repo / "TMessagesProj/build.gradle",
                        repo / "TMessagesProj_AppStandalone/build.gradle",
                        repo / "TMessagesProj/src/main/AndroidManifest.xml",
                        repo / "colgram-core/src/main/java/org/colgram/core/ColgramBuildFlags.java",
                        repo / "colgram-core/src/main/java/org/colgram/core/ColgramConfig.java",
                        repo / "TMessagesProj/src/main/java/org/telegram/ui/ColgramSettingsActivity.java",
                        repo / "TMessagesProj/src/main/java/org/telegram/ui/ColgramAiActivity.java",
                        repo / "TMessagesProj/src/main/res/mipmap-xxhdpi/icon_2_launcher.png",
                    ]
                    # icon_3_launcher.png is only generated when Pillow (PIL) is installed.
                    icon3 = repo / "TMessagesProj/src/main/res/mipmap-xxhdpi/icon_3_launcher.png"
                    if icon3.is_file():
                        tracked.append(icon3)
                    before_mtimes = {}
                    for p in tracked:
                        old_ns = p.stat().st_mtime_ns - 60_000_000_000
                        os.utime(p, ns=(old_ns, old_ns))
                        before_mtimes[p] = old_ns

                    run_pass()

                    for p, prev_ns in before_mtimes.items():
                        self.assertEqual(p.stat().st_mtime_ns, prev_ns, f"Second run touched {p} (koliti={koliti})")
                    self.assertTrue((core_build / "marker.txt").is_file(), "Same-mode run deleted colgram-core/build")
                    self.assertTrue((merged_libs / "libtmessages.49.so").is_file())
                    self.assertIn("ndk.debugSymbolLevel = 'NONE'", (repo / "TMessagesProj/build.gradle").read_text(encoding="utf-8"))
                    self.assertIn("ndk.debugSymbolLevel = 'NONE'", (repo / "TMessagesProj_AppStandalone/build.gradle").read_text(encoding="utf-8"))

                    if not koliti:
                        # Stale libcolgram_llama.so in merged_native_libs triggers defensive cleanup even on same mode
                        (merged_libs / "libcolgram_llama.so").write_bytes(b"stale")
                        ksp._sync_koliti_assets_and_native(str(repo), False)
                        self.assertFalse(core_build.exists())
                finally:
                    if old_env is not None:
                        os.environ["COLGRAM_BUILD_STAMP"] = old_env

    def test_apply_patches_easter_eggs_removed_and_ui_polish_wired(self):
        ap = (SCRIPTS / "apply-patches.py").read_text(encoding="utf-8")
        self.assertNotIn("ColgramEasterEggs.handleDialogsTitleTap", ap)
        for removed in ("ColgramEasterEggs", "ColgramColaSlideView", "ColgramConfettiView"):
            self.assertNotIn(removed, ap)
        self.assertIn("ColgramMenuChrome.attachDynamicListAnimations(viewPage.listView);", ap)
        self.assertIn("from ui_polish_patches import apply as inject_ui_polish_patches", ap)
        self.assertIn("inject_ui_polish_patches(target_repo)", ap)

        ksp_src = (SCRIPTS / "koliti_split_patches.py").read_text(encoding="utf-8")
        self.assertIn("ndk.debugSymbolLevel = 'NONE'", ksp_src)
        self.assertNotIn("f\"{ind}    ndk.debugSymbolLevel = 'FULL'", ksp_src)


def _extract_workflow_jobs(yml_text):
    m = re.search(r"(?m)^jobs:\s*\n", yml_text)
    if not m:
        return {}
    tail = yml_text[m.end():]
    next_top = re.search(r"(?m)^[^\s#]", tail)
    if next_top:
        tail = tail[:next_top.start()]
    matches = list(re.finditer(r"(?m)^  ([a-zA-Z0-9_-]+):\s*\n", tail))
    jobs = {}
    for idx, jm in enumerate(matches):
        start = jm.end()
        end = matches[idx + 1].start() if idx + 1 < len(matches) else len(tail)
        jobs[jm.group(1)] = tail[start:end]
    return jobs


class CiWorkflowAndLocalScriptsTest(unittest.TestCase):
    def test_parallel_4_job_dag_and_all_regression_locks(self):
        yml_path = ROOT / ".github/workflows/build-colgram.yml"
        yml_text = yml_path.read_text(encoding="utf-8")

        jobs = _extract_workflow_jobs(yml_text)
        self.assertEqual(set(jobs.keys()), {"host-verify", "build-main", "build-koliti", "publish-release"})
        self.assertIsNone(re.search(r"(?m)^    needs:", jobs["host-verify"]))
        self.assertRegex(jobs["build-main"], r"(?m)^    needs:\s*host-verify\s*$")
        self.assertRegex(jobs["build-koliti"], r"(?m)^    needs:\s*host-verify\s*$")
        self.assertRegex(jobs["publish-release"], r"(?m)^    needs:\s*\[\s*host-verify\s*,\s*build-main\s*,\s*build-koliti\s*\]\s*$")

        self.assertRegex(yml_text, r"(?m)^concurrency:\s*$")
        self.assertIn("!startsWith(github.ref, 'refs/tags/v') && github.event_name != 'workflow_dispatch'", yml_text)
        self.assertNotIn("github.event_name == 'schedule'", yml_text)

        # host-verify cold-cache Maven seed + strictly Telegram-Src-free gates + android-34 guard
        hv_body = jobs["host-verify"]
        self.assertIn("modules-2/files-2.1", hv_body)
        self.assertIn("androidx.core", hv_body)
        self.assertIn("colgram-core/build.gradle", hv_body)
        self.assertIn("eol-check.py", hv_body)
        self.assertIn("verify-privacy.py --strict colgram-core", hv_body)
        self.assertIn("verify-privacy.py --strict scripts", hv_body)
        self.assertIn("colgram-check.py --syntax --core --all-templates", hv_body)
        self.assertIn("scripts/test_cg19_ci_speed.py", hv_body)
        self.assertNotIn("unittest discover", hv_body)
        self.assertIn("platforms/android-34/android.jar", hv_body)
        self.assertIn("sdkmanager", hv_body)
        self.assertIn("host_verify.py --jvm-tests", hv_body)

        # Parallel build jobs: caches, setup-gradle@v4, compression-level: 0, parallel curl, ci194 locks
        for jname in ("build-main", "build-koliti"):
            jbody = jobs[jname]
            self.assertIn("gradle/actions/setup-gradle@v4", jbody)
            self.assertIn("/tmp/telegram-src-pristine", jbody)
            self.assertIn(".native-cache", jbody)
            self.assertIn("--build-cache --parallel --max-workers=4", jbody)
            self.assertIn("-Xmx6144m", jbody)
            self.assertIn("COLGRAM_API_ID: ${{ secrets.COLGRAM_API_ID }}", yml_text)
            self.assertIn("COLGRAM_API_HASH: ${{ secrets.COLGRAM_API_HASH }}", yml_text)
            upload_blocks = re.findall(
                r"(?s)uses:\s*actions/upload-artifact@v4\b.*?(?=\n      - |\n  [a-zA-Z0-9_-]+:|\Z)",
                jbody,
            )
            self.assertEqual(len(upload_blocks), 1)
            self.assertRegex(upload_blocks[0], r"(?m)^\s+compression-level:\s*0\s*$")

        koliti_body = jobs["build-koliti"]
        self.assertIn("koliti-models-v3", koliti_body)
        self.assertIn('wait "$p1"\n', koliti_body)
        self.assertIn('wait "$p2"\n', koliti_body)
        self.assertIn('wait "$p3"\n', koliti_body)
        self.assertNotIn('wait "$p1" "$p2" "$p3"', koliti_body)
        patch_idx = koliti_body.index("apply-patches.py Telegram-Src --koliti")
        priv_idx = koliti_body.index("verify-privacy.py Telegram-Src", patch_idx)
        test_idx = koliti_body.index("scripts/test_cg87_tg1350_autoupdate_contracts.py", priv_idx)
        gradle_idx = koliti_body.index("./gradlew", test_idx)
        self.assertLess(patch_idx, priv_idx)
        self.assertLess(priv_idx, test_idx)
        self.assertLess(test_idx, gradle_idx)
        self.assertIn("rm -rf Telegram-Src/TMessagesProj_AppStandalone/build Telegram-Src/colgram-core/build", yml_text)

        if yaml is not None:
            doc = yaml.safe_load(yml_text)
            doc_jobs = doc["jobs"]
            self.assertEqual(set(doc_jobs.keys()), {"host-verify", "build-main", "build-koliti", "publish-release"})
            self.assertIsNone(doc_jobs["host-verify"].get("needs"))
            self.assertEqual(doc_jobs["build-main"]["needs"], "host-verify")
            self.assertEqual(doc_jobs["build-koliti"]["needs"], "host-verify")
            self.assertEqual(doc_jobs["publish-release"]["needs"], ["host-verify", "build-main", "build-koliti"])
            self.assertIn("!startsWith(github.ref, 'refs/tags/v') && github.event_name != 'workflow_dispatch'", str(doc["concurrency"]["cancel-in-progress"]))
            for jname in ("build-main", "build-koliti"):
                uploads = [s for s in doc_jobs[jname]["steps"] if str(s.get("uses", "")).startswith("actions/upload-artifact@v4")]
                self.assertEqual(len(uploads), 1)
                self.assertEqual(uploads[0]["with"].get("compression-level"), 0)

        # All ci194 / koliti-split / update_upstream locks
        self.assertGreaterEqual(yml_text.count(r"^go\.(Seq|Universe|error)"), 2)
        for token in (
            "paths-ignore:",
            "Free Runner Disk Space",
            "merged_native_libs",
            "stripped_native_libs",
            "lib/armeabi-v7a/",
            'COLGRAM_KOLITI: "0"',
            'COLGRAM_KOLITI: "1"',
            "-PcolgramAbis=arm64-v8a,x86_64",
            '"$ZIPALIGN" -f -P 16 4',
            '"$ZIPALIGN" -c -P 16 4 "$MAIN_OUT"',
            '"$ZIPALIGN" -c -P 16 4 "$KOLITI_OUT"',
            "3c5326960d586b6906a7ab09f7f3039f2385c0c5f8190527614569169e132d41",
            "2147483648",
            "Colgram-${{ env.UPSTREAM_TAG }}.apk",
            "Colgram-${{ env.UPSTREAM_TAG }}-Koliti.apk",
            "if: startsWith(github.ref, 'refs/tags/v') || github.event_name == 'workflow_dispatch' || github.event_name == 'workflow_call' || (github.event_name == 'push' && github.ref == 'refs/heads/main')",
            "telegram_version:",
            "APP_VERSION_NAME=",
            "verify-privacy.py",
            "--notes-file /tmp/release_notes.md",
            "SHA256SUMS.txt",
        ):
            self.assertIn(token, yml_text, f"Missing CI lock token: {token}")

    def test_local_build_scripts_updated(self):
        ps1 = (SCRIPTS / "build-apk.ps1").read_text(encoding="utf-8")
        self.assertIn("--build-cache", ps1)
        self.assertIn("[switch]$NoDaemon", ps1)
        self.assertNotIn("--no-build-cache", ps1)

        prebuild = (SCRIPTS / "prebuild-clean.py").read_text(encoding="utf-8")
        self.assertNotIn(r"C:\Colgram", prebuild)
        self.assertIn("Path(__file__).resolve().parents[1]", prebuild)

    def test_colgram_check_cross_platform_paths(self):
        cc_path = SCRIPTS / "colgram-check.py"
        cc_src = cc_path.read_text(encoding="utf-8")
        self.assertIn('os.environ.get("JAVA_HOME")', cc_src)
        self.assertIn('os.environ.get("ANDROID_HOME")', cc_src)
        self.assertIn('os.environ.get("ANDROID_SDK_ROOT")', cc_src)
        self.assertIn('shutil.which("javac")', cc_src)
        self.assertIn("os.pathsep.join(existing_roots)", cc_src)
        self.assertNotIn('JAVAC = os.path.join(JAVA_HOME, "bin", "javac.exe")', cc_src)

        spec = importlib.util.spec_from_file_location("colgram_check_under_test", str(cc_path))
        mod = importlib.util.module_from_spec(spec)
        with tempfile.TemporaryDirectory() as td:
            fake_jdk = Path(td) / "jdk"
            fake_sdk = Path(td) / "sdk"
            javac_name = "javac.exe" if os.name == "nt" else "javac"
            fake_javac = fake_jdk / "bin" / javac_name
            fake_javac.parent.mkdir(parents=True)
            fake_javac.write_text("", encoding="utf-8")
            fake_jar = fake_sdk / "platforms" / "android-34" / "android.jar"
            fake_jar.parent.mkdir(parents=True)
            fake_jar.write_bytes(b"PK")
            saved = {k: os.environ.get(k) for k in ("JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT")}
            try:
                os.environ["JAVA_HOME"] = str(fake_jdk)
                os.environ["ANDROID_HOME"] = str(fake_sdk)
                os.environ["ANDROID_SDK_ROOT"] = str(fake_sdk)
                spec.loader.exec_module(mod)
                self.assertEqual(Path(mod.JAVAC), fake_javac)
                self.assertEqual(Path(mod.ANDROID_JAR), fake_jar)
            finally:
                for k, v in saved.items():
                    if v is None:
                        os.environ.pop(k, None)
                    else:
                        os.environ[k] = v

    def test_colgram_check_syntax_sorts_targets_and_filters_static_import_noise(self):
        cc_path = SCRIPTS / "colgram-check.py"
        spec = importlib.util.spec_from_file_location("colgram_check_syntax_test", str(cc_path))
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)

        tfs = mod.template_files()
        cfs = mod.core_files()
        self.assertEqual(tfs, sorted(tfs))
        self.assertEqual(cfs, sorted(cfs))

        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td) / "out"
            ok_java = Path(td) / "StaticImportDeviceTest.java"
            ok_java.write_text(
                "package org.colgram.core;\n"
                "import static org.junit.Assert.assertTrue;\n"
                "public class StaticImportDeviceTest {\n"
                "    public void ok() { assertTrue(true); }\n"
                "}\n",
                encoding="utf-8",
            )
            rc, msg = mod.syntax_only_check([str(ok_java)], str(out_dir))
            self.assertEqual(rc, 0, msg)
            argfile = (out_dir / "syntax-args.txt").read_text(encoding="utf-8")
            self.assertIn('-sourcepath\n""\n', argfile)

            bad_java = Path(td) / "BrokenSyntax.java"
            bad_java.write_text("package p;\npublic class BrokenSyntax { void f( { }\n", encoding="utf-8")
            rc_bad, msg_bad = mod.syntax_only_check([str(bad_java)], str(out_dir))
            self.assertEqual(rc_bad, 1)
            self.assertIn("error:", msg_bad)

    def test_application_loader_turbo1_marker_requires_api24_gate(self):
        patcher = _load_apply_patches()
        marker = patcher._SUPERSEDED_TURBO_MARKERS["ApplicationLoader.java turbo #1"]
        self.assertNotEqual(marker.strip(), "cm.resumeNetworkMaybe();")
        self.assertIn("Build.VERSION.SDK_INT < Build.VERSION_CODES.N", marker)
        self.assertIn("networkStateReceiver", marker)
        with tempfile.TemporaryDirectory() as td:
            app_loader = Path(td) / "ApplicationLoader.java"
            # refreshNetworkAndNotify already has cm.resumeNetworkMaybe(), but networkStateReceiver is still pristine
            app_loader.write_text(
                "BroadcastReceiver networkStateReceiver = new BroadcastReceiver() {};\n"
                "private static void refreshNetworkAndNotify() { cm.resumeNetworkMaybe(); }\n",
                encoding="utf-8",
            )
            self.assertFalse(
                patcher._has_superseded_marker(
                    str(app_loader), "ApplicationLoader.java turbo #1", patcher._SUPERSEDED_TURBO_MARKERS
                )
            )
            app_loader.write_text(
                "if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {\n"
                "                BroadcastReceiver networkStateReceiver = new BroadcastReceiver() {\n",
                encoding="utf-8",
            )
            self.assertTrue(
                patcher._has_superseded_marker(
                    str(app_loader), "ApplicationLoader.java turbo #1", patcher._SUPERSEDED_TURBO_MARKERS
                )
            )


if __name__ == "__main__":
    unittest.main()
