#!/usr/bin/env python3
"""Contract, binary-symbol, APK-alignment, and isolated 2-pass patch idempotency tests for CG20 Workstream B."""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
TEMPLATES = SCRIPTS / "templates"
VENDOR_LLAMA = ROOT / "vendor/colgram-llama"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import align_gguf_apk  # noqa: E402
import spam_storage_patches  # noqa: E402
import update_upstream  # noqa: E402
import updater_patches  # noqa: E402


def _read(p: Path) -> str:
    return p.read_text(encoding="utf-8", errors="replace")


def _find_build_tools_tool(tool_name: str) -> str | None:
    on_path = shutil.which(tool_name)
    if on_path:
        return on_path
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk and os.name == "nt" and Path(r"C:\android-sdk").is_dir():
        sdk = r"C:\android-sdk"
    if not sdk:
        return None
    bt_dir = Path(sdk) / "build-tools"
    if not bt_dir.is_dir():
        return None
    exe = f"{tool_name}.exe" if os.name == "nt" else tool_name
    for vdir in sorted(bt_dir.iterdir(), reverse=True):
        cand = vdir / exe
        if cand.is_file():
            return str(cand)
    return None


def _find_llvm_nm() -> str | None:
    on_path = shutil.which("llvm-nm")
    if on_path:
        return on_path
    ndk_roots: list[Path] = []
    for env_key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
        val = os.environ.get(env_key)
        if val and Path(val).is_dir():
            ndk_roots.append(Path(val))
    for sdk_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_val = os.environ.get(sdk_key)
        if sdk_val and (Path(sdk_val) / "ndk").is_dir():
            ndk_roots.extend(sorted((Path(sdk_val) / "ndk").iterdir(), reverse=True))
    if os.name == "nt" and Path(r"C:\android-sdk\ndk").is_dir():
        ndk_roots.extend(sorted(Path(r"C:\android-sdk\ndk").iterdir(), reverse=True))
    exe = "llvm-nm.exe" if os.name == "nt" else "llvm-nm"
    for ndk_root in ndk_roots:
        for cand in ndk_root.rglob(exe):
            if cand.is_file():
                return str(cand)
    return None


def _find_readelf() -> str | None:
    return shutil.which("llvm-readelf") or shutil.which("readelf")


def _sha256_bytes(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


class Cg20StorageUpdaterContractsTest(unittest.TestCase):
    def test_zero_copy_jni_and_rebuilt_libraries(self):
        cpp = _read(VENDOR_LLAMA / "cpp/colgram_llama_jni.cpp")
        eng_cpp = _read(VENDOR_LLAMA / "cpp/nexus/nexus_engine.cpp")
        self.assertIn("Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd", cpp)
        self.assertIn("load_from_fd(", cpp)
        self.assertIn("::mmap(", eng_cpp)
        self.assertIn("::dup(fd)", eng_cpp)
        self.assertIn("gguf_.parse_memory(", eng_cpp)
        # Preserve L11 JNI locks
        for token in (
            "std::call_once(g_backend_once",
            "const bool hadVision = !rawBitmaps.empty();",
            "if (!hadVision)",
            "0x10FFFFu",
            "native_init_impl",
        ):
            self.assertIn(token, cpp, f"Missing L11 JNI token: {token}")

        native_java = _read(CORE / "ColgramNativeLlama.java")
        self.assertIn("nativeInitFromFd(", native_java)

        llvm_nm = _find_llvm_nm()
        readelf = _find_readelf() if not llvm_nm else None
        for abi in ("arm64-v8a", "x86_64"):
            so = VENDOR_LLAMA / "src/main/jniLibs" / abi / "libcolgram_llama.so"
            self.assertTrue(so.is_file(), f"Missing rebuilt shared library: {so}")
            so_bytes = so.read_bytes()
            self.assertTrue(so_bytes.startswith(b"\x7fELF"), f"{abi} libcolgram_llama.so invalid ELF magic")
            self.assertIn(
                b"Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd\x00",
                so_bytes,
                f"{abi} libcolgram_llama.so missing nativeInitFromFd symbol in ELF",
            )
            if llvm_nm:
                out = subprocess.check_output([llvm_nm, "-D", str(so)], text=True, encoding="utf-8", errors="replace")
                self.assertIn(
                    "Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd",
                    out,
                    f"{abi} libcolgram_llama.so missing exported nativeInitFromFd JNI symbol",
                )
            elif readelf:
                out = subprocess.check_output([readelf, "-Ws", str(so)], text=True, encoding="utf-8", errors="replace")
                self.assertIn(
                    "Java_org_colgram_core_ColgramNativeLlama_nativeInitFromFd",
                    out,
                    f"{abi} libcolgram_llama.so missing exported nativeInitFromFd JNI symbol via readelf",
                )
            mirror_so = TG_SRC / "colgram-llama/src/main/jniLibs" / abi / "libcolgram_llama.so"
            if mirror_so.is_file():
                self.assertEqual(_sha256_bytes(so), _sha256_bytes(mirror_so), f"{abi} mirror mismatch")

    def test_align_gguf_apk_and_zipalign_compatibility(self):
        zipalign = _find_build_tools_tool("zipalign")
        with tempfile.TemporaryDirectory() as tmp:
            raw = Path(tmp) / "raw.apk"
            aligned = Path(tmp) / "aligned.apk"
            with zipfile.ZipFile(raw, "w") as zf:
                zf.writestr("AndroidManifest.xml", b"manifest" * 24, compress_type=zipfile.ZIP_DEFLATED)
                zf.writestr("classes.dex", b"dex" * 400, compress_type=zipfile.ZIP_DEFLATED)
                zf.writestr("resources.arsc", b"ARSC" * 99, compress_type=zipfile.ZIP_STORED)
                zf.writestr("lib/arm64-v8a/libcolgram_llama.so", b"\x7fELF" * 512, compress_type=zipfile.ZIP_STORED)
                zf.writestr("assets/koliti/koliti_core.gguf", b"GGUF" + b"\x01" * 10240, compress_type=zipfile.ZIP_STORED)
                zf.writestr("assets/koliti/koliti_vision.gguf", b"GGUF" + b"\x02" * 5120, compress_type=zipfile.ZIP_STORED)
            if zipalign:
                subprocess.run([zipalign, "-f", "-P", "16", "4", str(raw), str(aligned)], check=True)
            else:
                shutil.copy2(raw, aligned)

            gguf_count, total = align_gguf_apk.align_apk(str(aligned))
            self.assertEqual(gguf_count, 2)
            self.assertEqual(total, 6)
            v_gguf, v_so, _ = align_gguf_apk.verify_apk_alignment(str(aligned), 4096)
            self.assertEqual(v_gguf, 2)
            self.assertEqual(v_so, 1)

            with zipfile.ZipFile(aligned, "r") as zf:
                self.assertIsNone(zf.testzip())

            if zipalign:
                subprocess.run([zipalign, "-c", "-P", "16", "4", str(aligned)], check=True)

            # Second pass must stay idempotent in file size and alignment
            sz1 = aligned.stat().st_size
            align_gguf_apk.align_apk(str(aligned))
            self.assertEqual(aligned.stat().st_size, sz1)

    def test_zero_copy_ai_and_assetmanager_voice_contracts(self):
        mgr = _read(CORE / "ColgramAiModelManager.java")
        for token in (
            "openEmbeddedCoreFd(",
            "canLoadEmbeddedCoreFromApk(",
            "koliti_vision_tmp",
            "ensureLazyVisionExtracted(",
            "cleanupLazyVisionCache(",
            "cleanupLegacyExtractedEmbeddedModels(",
            "hasEmbeddedVisionAsset(Context",
            "needsEmbeddedVisionExtract(Context",
            '"koliti_vision.gguf"',
        ):
            self.assertIn(token, mgr, f"ColgramAiModelManager missing: {token}")

        eng = _read(CORE / "ColgramAiEngine.java")
        self.assertIn("nativeInitFromFd(", eng)
        self.assertIn("ColgramAiModelManager.ensureLazyVisionExtracted(", eng)
        self.assertIn("ColgramAiModelManager.cleanupLazyVisionCache(", eng)
        self.assertIn("ColgramAiModelManager.hasEmbeddedVisionAsset(ctx)", eng)

        voice = _read(CORE / "ColgramKolitiVoice.java")
        self.assertIn(".newInstance(am, cfg)", voice)
        self.assertIn('"koliti_tts/"', voice)
        self.assertIn('"koliti_asr/encoder.int8.onnx"', voice)
        self.assertIn("koliti_tts_espeak", voice)
        self.assertNotIn('new File(app.getFilesDir(), "koliti_tts_engine/v2")', voice)

    def test_storage_cap_v6_and_files_ui_bugfixes(self):
        shield = _read(CORE / "ColgramShieldConfig.java")
        self.assertIn("DEFAULT_STORAGE_HARD_CAP_MB = 1536;", shield)
        self.assertIn("colgram_shield_singular_v6_migrated", shield)
        self.assertIn("colgram_shield_cg30_cap_1536_v1", shield)

        enf = _read(CORE / "ColgramStorageCapEnforcer.java")
        self.assertIn("BG_OVERCAP_YOUNG_GRACE_MS = 15L * 1000L;", enf)
        self.assertIn("app_webview/Default/Code Cache", enf)
        self.assertIn("getExternalMediaDirs()", enf)
        self.assertIn("depth > 10", enf)
        self.assertIn("colgram_ota", enf)
        self.assertIn("ColgramUpdater.isDownloadActive()", enf)
        self.assertIn("koliti_tts_engine", enf)
        self.assertIsNone(re.search(r"koliti\.", enf, re.IGNORECASE), "Must not reference koliti. package")

        files_act = _read(TEMPLATES / "ColgramFilesActivity.java")
        self.assertIn("virtualStats.capBytes = ColgramShieldConfig.isStorageCapEnabled()", files_act)
        self.assertIn("ThemeDescription.ThemeDescriptionDelegate", files_act)
        self.assertIn("ColgramMenuChrome.styleActionBar(actionBar);", files_act)
        self.assertEqual(files_act.count("bgExecutor.execute("), 1)
        self.assertEqual(files_act.count("IMPORT_EXECUTOR.execute("), 1)

        raw_files = (TEMPLATES / "ColgramFilesActivity.java").read_bytes()
        crlf_f = raw_files.count(b"\r\n")
        bare_f = raw_files.count(b"\n") - crlf_f
        self.assertFalse(crlf_f and bare_f, "ColgramFilesActivity must have uniform line endings (no mixed CRLF/LF)")

    def test_http_ota_updater_versions_and_upstream_automation(self):
        pinned = _read(CORE / "ColgramPinnedConnection.java")
        self.assertIn("copy.setInstanceFollowRedirects(false);", pinned)

        http = _read(CORE / "ColgramHttp.java")
        self.assertIn("openConnectedBinaryStream(", http)
        self.assertIn("MAX_REDIRECT_HOPS = 6;", http)

        policy = _read(CORE / "ColgramUpdatePolicy.java")
        self.assertIn(r"-colgram\\.local", policy)

        updater = _read(CORE / "ColgramUpdater.java")
        for token in (
            "public static boolean isDownloadActive()",
            "public static boolean resumePendingInstallIfAllowed(",
            "openConnectedBinaryStream(",
            "colgram_ota",
            'BUFFER_BYTES = 65536',
            'MAX_OTA_ATTEMPTS = 5',
            "NotificationChannel",
            "preparePendingInstallDispatch(",
        ):
            self.assertIn(token, updater, f"ColgramUpdater missing: {token}")
        self.assertLess(
            updater.index("preparePendingInstallDispatch("),
            updater.index("launchApkInstallerIntent(context, apkFile);"),
            "installApk must clear pending install prefs before launching installer",
        )
        self.assertNotIn("DownloadManager", updater)

        versions = _read(TEMPLATES / "ColgramVersionsActivity.java")
        self.assertIn("ColgramUpdatePolicy.pickBestApkAsset(", versions)
        self.assertIn("ColgramBuildFlags.KOLITI_ENABLED", versions)
        self.assertIn("ColgramUpdater.downloadAndInstall(", versions)
        self.assertIn("ThemeDescription.ThemeDescriptionDelegate", versions)
        self.assertIn("ColgramBrowserRoutes.openConnection", versions)
        self.assertEqual(versions.count("executor.execute("), 1)
        raw_versions = (TEMPLATES / "ColgramVersionsActivity.java").read_bytes()
        crlf_v = raw_versions.count(b"\r\n")
        bare_v = raw_versions.count(b"\n") - crlf_v
        self.assertFalse(crlf_v and bare_v, "ColgramVersionsActivity must have uniform line endings (no mixed CRLF/LF)")

        up_yml = ROOT / ".github/workflows/upstream-check.yml"
        self.assertTrue(up_yml.is_file(), "Missing .github/workflows/upstream-check.yml")
        up_txt = _read(up_yml)
        self.assertIn("schedule:", up_txt)
        self.assertIn("scripts/update_upstream.py", up_txt)
        self.assertIn("gh issue", up_txt)
        self.assertIn("gh pr create", up_txt)

        build_yml = _read(ROOT / ".github/workflows/build-colgram.yml")
        self.assertIn("python3 scripts/align_gguf_apk.py /tmp/colgram-koliti-aligned.apk", build_yml)
        self.assertIn("scripts/test_cg20_storage_updater_contracts.py", build_yml)
        self.assertIn("'$ZIPALIGN' -f -P 16 4".replace("'", '"'), build_yml)
        # apksigner re-pads stored entries to 4 B unless --alignment-preserved is set,
        # which silently undoes the 4096 B GGUF alignment (CI Run #226 Step #14).
        koliti_sign = build_yml[build_yml.index("- name: Audit, Zipalign & Sign Koliti APK"):]
        koliti_sign = koliti_sign[: koliti_sign.index("- name: Upload Koliti APK Artifact")]
        sign_idx = koliti_sign.index('"$APKSIGNER" sign')
        self.assertIn("--alignment-preserved true", koliti_sign[sign_idx : koliti_sign.index("--out", sign_idx)])
        self.assertLess(sign_idx, koliti_sign.index("align_gguf_apk.py --check"))
        ps1 = _read(ROOT / "scripts/build-apk.ps1")
        self.assertRegex(ps1, r"\$apksigner sign --alignment-preserved true ")

        report = update_upstream.inspect_upstream_status(
            repo_root=str(ROOT),
            override_remote_tag="release-13.99.0_9999",
            check_syntax=False,
        )
        self.assertTrue(report["update_available"])

    def test_wsb_mirrors_in_sync_when_telegram_src_present(self):
        if not (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java").is_file():
            self.skipTest("Telegram-Src checkout not present")
        pairs = [
            (CORE / "ColgramNativeLlama.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramNativeLlama.java"),
            (CORE / "ColgramAiModelManager.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramAiModelManager.java"),
            (CORE / "ColgramAiEngine.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramAiEngine.java"),
            (CORE / "ColgramKolitiVoice.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramKolitiVoice.java"),
            (CORE / "ColgramStorageCapEnforcer.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramStorageCapEnforcer.java"),
            (CORE / "ColgramUnlimitedMemory.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramUnlimitedMemory.java"),
            (CORE / "ColgramConfig.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramConfig.java"),
            (CORE / "ColgramShieldConfig.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramShieldConfig.java"),
            (CORE / "ColgramHttp.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramHttp.java"),
            (CORE / "ColgramPinnedConnection.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramPinnedConnection.java"),
            (CORE / "ColgramUpdater.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramUpdater.java"),
            (CORE / "ColgramUpdatePolicy.java", TG_SRC / "colgram-core/src/main/java/org/colgram/core/ColgramUpdatePolicy.java"),
            (TEMPLATES / "ColgramFilesActivity.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramFilesActivity.java"),
            (TEMPLATES / "ColgramVersionsActivity.java", TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ColgramVersionsActivity.java"),
        ]
        for src, dst in pairs:
            self.assertTrue(dst.is_file(), f"Missing mirror file: {dst}")
            self.assertEqual(src.read_bytes(), dst.read_bytes(), f"Mirror out of sync: {src} vs {dst}")

    def test_spam_storage_and_updater_patches_two_pass_idempotency(self):
        if not (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java").is_file():
            self.skipTest("Telegram-Src checkout not present")
        rel_targets = [
            "TMessagesProj/src/main/res/xml/provider_paths.xml",
            "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/DataSettingsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/DownloadController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/AutoDeleteMediaTask.java",
            "TMessagesProj/src/main/java/org/telegram/ui/CacheControlActivity.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/AndroidUtilities.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessageObject.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp) / "Telegram-Src"
            copied_paths: list[Path] = []
            for rel in rel_targets:
                src = TG_SRC / rel
                if src.is_file():
                    dst = repo / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(src, dst)
                    copied_paths.append(dst)

            misses: list[str] = []
            rewrites: list[str] = []

            def make_patch_fn(record_rewrites: bool):
                def _eol_patch(filepath: str, target: str, replacement: str, desc: str = "") -> bool:
                    p = Path(filepath)
                    if not p.is_file():
                        misses.append(desc or str(p))
                        return False
                    raw = p.read_text(encoding="utf-8", errors="ignore")
                    nl = "\r\n" if "\r\n" in raw else "\n"
                    norm = raw.replace("\r\n", "\n")
                    t_norm = target.replace("\r\n", "\n")
                    r_norm = replacement.replace("\r\n", "\n")
                    if r_norm and r_norm in norm:
                        return True
                    if (
                        desc == "DownloadController.java harden canDownloadMedia(TLRPC.Message)"
                        and "// colgram-cg47-candl-msg-antidelete" in norm
                    ):
                        return True
                    if (
                        desc == "DownloadController.java harden canDownloadMedia(TLRPC.Message, TLRPC.MessageMedia)"
                        and "// colgram-cg47-candl-media-antidelete" in norm
                    ):
                        return True
                    if (
                        desc == "DownloadController.java pass explicit auto-download flag for documents"
                        and "// colgram-cg47-antidelete-bg-dl-seal" in norm
                    ):
                        return True
                    if t_norm in norm:
                        p.write_text(norm.replace(t_norm, r_norm, 1).replace("\n", nl), encoding="utf-8", newline="")
                        if record_rewrites:
                            rewrites.append(desc or p.name)
                        return True
                    misses.append(desc or p.name)
                    return False

                def _patch_file(filepath: str, pattern: str, replacement: str, desc: str = "") -> bool:
                    return _eol_patch(filepath, pattern, replacement, desc)

                return _patch_file, _eol_patch

            # Pass 1
            p1, ep1 = make_patch_fn(False)
            spam_storage_patches.apply(str(repo), p1, ep1)
            updater_patches.apply(str(repo), p1, ep1)
            self.assertEqual(misses, [], f"Pass 1 misses: {misses}")

            hashes_after_p1 = {p: _sha256_bytes(p) for p in copied_paths}
            mtimes_after_p1 = {p: p.stat().st_mtime_ns for p in copied_paths}

            # Verify expected injections landed
            launch_txt = _read(repo / "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java")
            self.assertIn("ColgramUpdater.resumePendingInstallIfAllowed(this);", launch_txt)
            self.assertIn("Не удалось проверить обновления:", launch_txt)
            pp_txt = _read(repo / "TMessagesProj/src/main/res/xml/provider_paths.xml")
            self.assertIn('<external-files-path name="ext_files" path="."/>', pp_txt)
            ms_txt = _read(repo / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java")
            self.assertIn("PRAGMA wal_checkpoint(PASSIVE)", ms_txt)
            fl_txt = _read(repo / "TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java")
            self.assertIn("saveFilePath(", fl_txt)
            self.assertIn("ColgramHookHandler.notifyMediaFileLoaded(cacheFileFinal);", fl_txt)

            # Pass 2: must produce 0 misses and 0 rewrites (bytes & mtime unchanged)
            p2, ep2 = make_patch_fn(True)
            spam_storage_patches.apply(str(repo), p2, ep2)
            updater_patches.apply(str(repo), p2, ep2)
            self.assertEqual(misses, [], f"Pass 2 misses: {misses}")
            self.assertEqual(rewrites, [], f"Pass 2 unexpected rewrites: {rewrites}")
            for p in copied_paths:
                self.assertEqual(_sha256_bytes(p), hashes_after_p1[p], f"Pass 2 mutated {p.name}")
                self.assertEqual(p.stat().st_mtime_ns, mtimes_after_p1[p], f"Pass 2 modified mtime on {p.name}")


if __name__ == "__main__":
    unittest.main()
