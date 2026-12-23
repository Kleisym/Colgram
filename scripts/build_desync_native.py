#!/usr/bin/env python3
"""Build libcolgramdesync.so for all 4 Android ABIs using NDK clang (Windows or Linux)."""
import argparse
import os
import shutil
import subprocess
import sys

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.dirname(SCRIPT_DIR)
DEFAULT_SRC = os.path.join(REPO_ROOT, "colgram-core", "src", "main", "cpp", "colgram_desync.c")
DEFAULT_OUT_ROOT = os.path.join(REPO_ROOT, "colgram-core", "src", "main", "jniLibs")
DEFAULT_MIRROR_ROOT = os.path.join(REPO_ROOT, "Telegram-Src", "colgram-core", "src", "main", "jniLibs")

DEFAULT_NDK_WINDOWS = r"C:\android-sdk\ndk\26.1.10909125"
TARGETS = [
    ("arm64-v8a", "aarch64-linux-android24-clang"),
    ("armeabi-v7a", "armv7a-linux-androideabi24-clang"),
    ("x86", "i686-linux-android24-clang"),
    ("x86_64", "x86_64-linux-android24-clang"),
]


def _resolve_ndk_bin(ndk_arg: str | None) -> str | None:
    candidates: list[str] = []
    if ndk_arg:
        candidates.append(ndk_arg)
    for env_key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME", "NDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            candidates.append(val)
    sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk_root:
        for ver in ("27.2.12479018", "26.1.10909125"):
            candidates.append(os.path.join(sdk_root, "ndk", ver))
        ndk_parent = os.path.join(sdk_root, "ndk")
        if os.path.isdir(ndk_parent):
            for name in sorted(os.listdir(ndk_parent), reverse=True):
                candidates.append(os.path.join(ndk_parent, name))
    if os.name == "nt":
        candidates.append(DEFAULT_NDK_WINDOWS)

    host_tags = ("windows-x86_64", "linux-x86_64", "darwin-x86_64", "darwin-arm64")
    for ndk_dir in candidates:
        if not ndk_dir:
            continue
        if os.path.basename(ndk_dir) == "bin" and os.path.isdir(ndk_dir):
            return ndk_dir
        for tag in host_tags:
            cand = os.path.join(ndk_dir, "toolchains", "llvm", "prebuilt", tag, "bin")
            if os.path.isdir(cand):
                return cand
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", default=None, help="Path to Android NDK root or LLVM bin directory")
    parser.add_argument("--src", default=DEFAULT_SRC, help="Path to colgram_desync.c")
    parser.add_argument("--out-root", default=DEFAULT_OUT_ROOT, help="Primary jniLibs output root")
    parser.add_argument("--debug-logs", action="store_true", help="Keep LOGD/LOGI/LOGW enabled (omit -DNDEBUG)")
    args = parser.parse_args()

    src = os.path.abspath(args.src)
    out_root = os.path.abspath(args.out_root)
    if not os.path.isfile(src):
        print(f"ERROR: source not found: {src}", file=sys.stderr)
        return 1

    ndk_bin = _resolve_ndk_bin(args.ndk)
    if not ndk_bin:
        print("ERROR: Android NDK LLVM bin directory not found. Pass --ndk or set ANDROID_NDK_HOME.", file=sys.stderr)
        return 1
    print(f"[ndk] {ndk_bin}")

    mirror_root = DEFAULT_MIRROR_ROOT if os.path.isdir(os.path.dirname(DEFAULT_MIRROR_ROOT)) else None
    compiler_ext = ".cmd" if os.name == "nt" else ""

    for abi, base_compiler in TARGETS:
        cc = os.path.join(ndk_bin, base_compiler + compiler_ext)
        if not os.path.isfile(cc):
            alt_cc = os.path.join(ndk_bin, base_compiler)
            if os.path.isfile(alt_cc):
                cc = alt_cc
            else:
                print(f"ERROR: compiler not found: {cc}", file=sys.stderr)
                return 1
        primary_dir = os.path.join(out_root, abi)
        os.makedirs(primary_dir, exist_ok=True)
        out_so = os.path.join(primary_dir, "libcolgramdesync.so")
        cmd = [
            cc,
            "-O2",
            "-fPIC",
            "-shared",
            "-std=c11",
            "-Wall",
            "-Wextra",
            "-Werror",
        ]
        if not args.debug_logs:
            cmd.append("-DNDEBUG")
        cmd += [
            "-Wl,-z,max-page-size=16384",
            "-Wl,--build-id=sha1",
            src,
            "-llog",
            "-o",
            out_so,
        ]
        print(f"[build] {abi} -> {out_so}")
        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.returncode != 0:
            if res.stdout:
                print(res.stdout)
            if res.stderr:
                print(res.stderr, file=sys.stderr)
            return res.returncode
        size = os.path.getsize(out_so)
        print(f"  OK ({size} bytes)")
        if mirror_root:
            mirror_dir = os.path.join(mirror_root, abi)
            os.makedirs(mirror_dir, exist_ok=True)
            shutil.copy2(out_so, os.path.join(mirror_dir, "libcolgramdesync.so"))
    if mirror_root:
        print("All 4 ABIs built and mirrored to Telegram-Src/colgram-core.")
    else:
        print("All 4 ABIs built cleanly (Telegram-Src/colgram-core absent; mirror skipped).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
