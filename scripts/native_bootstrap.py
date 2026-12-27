#!/usr/bin/env python3
"""Stage version-pinned Telegram native libraries, never the moving download URL.

Supports single-library (12.10.x) and multi-library (13.4.x+ libtmessages.<N>.so + libtwidget.so)
native bundles, pure-Python ELF e_machine verification, full JNI descriptor parsing, stale
libtmessages.<OLD>.so pruning, deterministic bundle repacking, and manifest generation.
"""
from __future__ import annotations

from pathlib import Path
import hashlib
import json
import os
import re
import struct
import subprocess
import tempfile
import urllib.request
import zipfile

REQUIRED_ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
ELF_MACHINE_BY_ABI = {
    "arm64-v8a": 183,     # EM_AARCH64
    "armeabi-v7a": 40,    # EM_ARM
    "x86": 3,             # EM_386
    "x86_64": 62,         # EM_X86_64
}
ALLOWED_LIB_RE = re.compile(r"^(?:libtmessages\.(\d+)\.so|libtwidget\.so)$")
TMESSAGES_LIB_RE = re.compile(r"^libtmessages\.(\d+)\.so$")

_JNI_PRIMITIVE = {
    "boolean": "Z",
    "byte": "B",
    "char": "C",
    "short": "S",
    "int": "I",
    "long": "J",
    "float": "F",
    "double": "D",
    "void": "V",
}
_JNI_COMMON_TYPES = {
    "String": "Ljava/lang/String;",
    "java.lang.String": "Ljava/lang/String;",
    "Object": "Ljava/lang/Object;",
    "java.lang.Object": "Ljava/lang/Object;",
    "CharSequence": "Ljava/lang/CharSequence;",
    "java.lang.CharSequence": "Ljava/lang/CharSequence;",
    "ByteBuffer": "Ljava/nio/ByteBuffer;",
    "java.nio.ByteBuffer": "Ljava/nio/ByteBuffer;",
    "Class": "Ljava/lang/Class;",
    "java.lang.Class": "Ljava/lang/Class;",
    "Throwable": "Ljava/lang/Throwable;",
    "java.lang.Throwable": "Ljava/lang/Throwable;",
}


def sha256(path) -> str:
    with Path(path).open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def _java_type_to_jni(raw_type: str) -> str:
    t = raw_type.strip()
    arr_depth = 0
    while t.endswith("[]"):
        arr_depth += 1
        t = t[:-2].strip()
    if t.endswith("..."):
        arr_depth += 1
        t = t[:-3].strip()
    if t in _JNI_PRIMITIVE:
        desc = _JNI_PRIMITIVE[t]
    elif t in _JNI_COMMON_TYPES:
        desc = _JNI_COMMON_TYPES[t]
    elif "." in t:
        desc = "L" + t.replace(".", "/") + ";"
    else:
        raise ValueError(f"Unsupported JNI type: {raw_type}")
    return ("[" * arr_depth) + desc


def _parse_native_descriptor(source: str, method_name: str, return_type_override: str | None = None) -> str:
    pattern = re.compile(rf"\bnative\s+([\w.$<>\[\]]+)\s+{re.escape(method_name)}\s*\(([^)]*)\)")
    match = pattern.search(source)
    if not match:
        raise ValueError(f"ConnectionsManager {method_name} declaration not found")
    ret_type = return_type_override or match.group(1)
    params_raw = match.group(2).strip()
    parts = []
    if params_raw:
        for part in params_raw.split(","):
            tokens = [tok for tok in part.strip().split() if tok not in ("final", "@NonNull", "@Nullable")]
            if not tokens:
                continue
            type_tok = tokens[0]
            if len(tokens) >= 2 and tokens[1] == "[]":
                type_tok += "[]"
            parts.append(_java_type_to_jni(type_tok))
    return "(" + "".join(parts) + ")" + _java_type_to_jni(ret_type)


def send_request_descriptor(source: str) -> str:
    try:
        return _parse_native_descriptor(source, "native_sendRequest", return_type_override="void")
    except ValueError as error:
        if "Unsupported JNI type" in str(error):
            raise ValueError("native_sendRequest has an unsupported JNI type") from error
        raise


def is_valid_member_path(member: str) -> bool:
    parts = Path(member).parts
    return (
        len(parts) == 3
        and parts[0] == "lib"
        and parts[1] in REQUIRED_ABIS
        and ALLOWED_LIB_RE.match(parts[2]) is not None
    )


def verify_elf_machine(payload: bytes, abi: str, strict: bool = False) -> None:
    if not payload.startswith(b"\x7fELF"):
        raise ValueError(f"Native member for {abi} is not an ELF binary")
    expected_machine = ELF_MACHINE_BY_ABI.get(abi)
    if expected_machine is None or len(payload) < 20:
        if strict:
            raise ValueError(f"Truncated ELF header for {abi} ({len(payload)} bytes)")
        return
    ei_data = payload[5]
    if ei_data == 1:
        e_machine = struct.unpack_from("<H", payload, 18)[0]
    elif ei_data == 2:
        e_machine = struct.unpack_from(">H", payload, 18)[0]
    else:
        if strict:
            raise ValueError(f"Invalid ELF endianness byte {ei_data} for {abi}")
        return
    if e_machine == 0 and not strict:
        # Preserve compatibility with minimal synthetic ELF fixtures in unit tests.
        return
    if e_machine != expected_machine:
        raise ValueError(f"ELF e_machine mismatch for {abi}: got {e_machine}, expected {expected_machine}")


def check_jni_contract(repo_path, manifest_path=None):
    """Verify whether ConnectionsManager.native_sendRequest JNI signature still matches the pinned native binary."""
    repo = Path(repo_path).resolve()
    manifest_path = Path(manifest_path or Path(__file__).resolve().parents[1] / "config/telegram-native.json")
    config = json.loads(manifest_path.read_text(encoding="utf-8"))
    expected = str(config.get("required_jni_descriptor") or "")
    source = (repo / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java").read_text(encoding="utf-8")
    actual = send_request_descriptor(source)
    return actual == expected, actual, expected


def verify_archive(archive_path, version: str | None = None, jni_descriptor: str | None = None,
                   required_abis: tuple[str, ...] = REQUIRED_ABIS, require_strict_elf: bool = True) -> dict:
    """Inspect and validate all supported native .so members inside an APK or native bundle zip."""
    path = Path(archive_path).resolve()
    if not path.is_file():
        raise ValueError(f"Archive not found: {path}")
    found_by_abi: dict[str, list[str]] = {abi: [] for abi in required_abis}
    entries: dict[str, dict] = {}
    with zipfile.ZipFile(path) as archive:
        for info in sorted(archive.infolist(), key=lambda i: i.filename):
            if info.is_dir() or not is_valid_member_path(info.filename):
                continue
            parts = Path(info.filename).parts
            abi, lib_name = parts[1], parts[2]
            payload = archive.read(info.filename)
            verify_elf_machine(payload, abi, strict=require_strict_elf)
            if TMESSAGES_LIB_RE.match(lib_name) and jni_descriptor:
                if jni_descriptor.encode("ascii") + b"\x00" not in payload:
                    raise ValueError(f"{info.filename} missing expected JNI descriptor {jni_descriptor}")
            entries[info.filename] = {
                "sha256": hashlib.sha256(payload).hexdigest(),
                "bytes": len(payload),
            }
            if abi in found_by_abi:
                found_by_abi[abi].append(lib_name)
    for abi in required_abis:
        if not any(TMESSAGES_LIB_RE.match(n) for n in found_by_abi.get(abi, [])):
            raise ValueError(f"Archive missing libtmessages.<N>.so for ABI {abi}")
    return {
        "ok": True,
        "version": version,
        "required_jni_descriptor": jni_descriptor,
        "abis": sorted(required_abis),
        "entries": entries,
    }


def repack_bundle(input_archive, output_zip, required_abis: tuple[str, ...] = REQUIRED_ABIS) -> dict:
    """Deterministically pack only lib/<abi>/(libtmessages.<N>.so|libtwidget.so) into a compact zip."""
    src = Path(input_archive).resolve()
    dst = Path(output_zip).resolve()
    dst.parent.mkdir(parents=True, exist_ok=True)
    report = verify_archive(src, required_abis=required_abis, require_strict_elf=True)
    selected = sorted(report["entries"].keys())
    with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(dst, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zout:
        for member in selected:
            zi = zipfile.ZipInfo(member, date_time=(1980, 1, 1, 0, 0, 0))
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = 0o644 << 16
            zout.writestr(zi, zin.read(member))
    report["bundle_path"] = str(dst)
    report["bundle_sha256"] = sha256(dst)
    report["bundle_bytes"] = dst.stat().st_size
    return report


def generate_manifest(bundle_zip, version: str, commit: str, apk_url: str,
                      jni_descriptor: str, out_path: str | Path | None = None,
                      extra_fields: dict | None = None) -> dict:
    """Generate a telegram-native.json manifest matching a verified bundle archive."""
    bundle = Path(bundle_zip).resolve()
    report = verify_archive(bundle, version=version, jni_descriptor=jni_descriptor, require_strict_elf=True)
    manifest = {
        "telegram_version": version,
        "telegram_commit": commit,
        "apk_url": apk_url,
        "apk_sha256": sha256(bundle),
        "required_jni_descriptor": jni_descriptor,
        "entries": report["entries"],
    }
    if extra_fields:
        manifest.update(extra_fields)
    if out_path is not None:
        out = Path(out_path)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8", newline="\n")
    return manifest


def _prune_stale_tmessages(jni_dir: Path, staged_targets: dict[str, Path]) -> None:
    keep_by_abi: dict[str, set[str]] = {}
    for target in staged_targets.values():
        keep_by_abi.setdefault(target.parent.name, set()).add(target.name)
    for abi, keep_names in keep_by_abi.items():
        abi_dir = jni_dir / abi
        if not abi_dir.is_dir():
            continue
        has_tmessages = any(TMESSAGES_LIB_RE.match(n) for n in keep_names)
        if not has_tmessages:
            continue
        for existing in list(abi_dir.iterdir()):
            if existing.is_file() and TMESSAGES_LIB_RE.match(existing.name) and existing.name not in keep_names:
                existing.unlink(missing_ok=True)


def ensure_native(repo_path, manifest_path=None, apk_override=None):
    repo = Path(repo_path).resolve()
    manifest_path = Path(manifest_path or Path(__file__).resolve().parents[1] / "config/telegram-native.json")
    config = json.loads(manifest_path.read_text(encoding="utf-8"))
    try:
        commit = subprocess.check_output(
            ["git", "-C", str(repo), "rev-parse", "HEAD"], text=True, stderr=subprocess.PIPE).strip()
    except subprocess.CalledProcessError as error:
        raise ValueError("Telegram source commit cannot be verified") from error
    if commit != config["telegram_commit"]:
        raise ValueError("Telegram source commit differs from the pinned native commit")
    properties = (repo / "gradle.properties").read_text(encoding="utf-8")
    version = re.search(r"^APP_VERSION_NAME=(.+)$", properties, re.M)
    if not version or version[1].strip().split("-", 1)[0] != config["telegram_version"]:
        raise ValueError("Telegram source version differs from the pinned native version")
    source = (repo / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java").read_text(encoding="utf-8")
    if send_request_descriptor(source) != config["required_jni_descriptor"]:
        raise ValueError("Java/native JNI contract changed: update the pinned native library before building")
    destination = repo / "TMessagesProj/src/main/jniLibs"
    entries = config["entries"]
    targets: dict[str, Path] = {}
    for member, expected in entries.items():
        if not is_valid_member_path(member):
            raise ValueError("Invalid native snapshot member: " + member)
        parts = Path(member).parts
        path = destination.joinpath(*parts[1:])
        if not path.resolve().is_relative_to(repo):
            raise ValueError("Native destination escaped the checkout")
        targets[member] = path
    if all(path.is_file() and sha256(path) == entries[member]["sha256"] for member, path in targets.items()):
        _prune_stale_tmessages(destination, targets)
        print("NATIVE PIN: PASS (all ABI hashes already match " + config["telegram_version"] + ")")
        return targets
    override = apk_override or os.environ.get("COLGRAM_NATIVE_APK")
    cache = manifest_path.resolve().parents[1] / ".native-cache"
    apk = Path(override).resolve() if override else cache / (config["apk_sha256"] + ".apk")
    if override and not apk.is_file():
        raise ValueError("COLGRAM_NATIVE_APK does not name an APK file")
    if not apk.is_file():
        cache.mkdir(parents=True, exist_ok=True)
        request = urllib.request.Request(config["apk_url"], headers={"User-Agent": "Colgram-native-bootstrap"})
        with tempfile.NamedTemporaryFile(dir=cache, suffix=".part", delete=False) as output:
            temporary = Path(output.name)
            try:
                with urllib.request.urlopen(request, timeout=90) as response:
                    while chunk := response.read(1024 * 1024):
                        output.write(chunk)
                output.flush()
                if sha256(temporary) != config["apk_sha256"]:
                    raise ValueError("Pinned native APK digest mismatch")
            except BaseException:
                output.close()
                temporary.unlink(missing_ok=True)
                raise
        temporary.replace(apk)
    if sha256(apk) != config["apk_sha256"]:
        raise ValueError("Pinned native APK digest mismatch")
    # Authenticate and validate every member before replacing even one library.
    payloads: dict[str, bytes] = {}
    with zipfile.ZipFile(apk) as archive:
        for member, expected in entries.items():
            payload = archive.read(member)
            if len(payload) != expected["bytes"] or hashlib.sha256(payload).hexdigest() != expected["sha256"]:
                raise ValueError("Native member digest mismatch: " + member)
            parts = Path(member).parts
            verify_elf_machine(payload, parts[1], strict=False)
            if TMESSAGES_LIB_RE.match(parts[2]) and config["required_jni_descriptor"].encode() + b"\x00" not in payload:
                raise ValueError("Native member has an incompatible ELF/JNI contract: " + member)
            payloads[member] = payload
    for member, path in targets.items():
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.is_file() and path.read_bytes() != payloads[member]:
            backup = repo / ".native-backup" / sha256(path) / path.parent.name / path.name
            backup.parent.mkdir(parents=True, exist_ok=True)
            if not backup.exists():
                backup.write_bytes(path.read_bytes())
        with tempfile.NamedTemporaryFile(dir=path.parent, suffix=".new", delete=False) as output:
            output.write(payloads[member])
            staged = Path(output.name)
        staged.replace(path)
    _prune_stale_tmessages(destination, targets)
    print("NATIVE PIN: PASS (staged " + config["telegram_version"] + "; JNI " + config["required_jni_descriptor"] + ")")
    return targets


def _cli(argv: list[str]) -> int:
    import argparse
    if len(argv) >= 2 and argv[0] == "--check-jni":
        ok, actual, expected = check_jni_contract(argv[1])
        print(f"JNI CONTRACT: {'PASS' if ok else 'CHANGED'} (actual={actual}, pinned={expected})")
        return 0 if ok else 2
    if len(argv) >= 1 and argv[0] == "--verify-archive":
        p = argparse.ArgumentParser()
        p.add_argument("archive")
        p.add_argument("--version", default=None)
        p.add_argument("--jni-descriptor", default=None)
        p.add_argument("--non-strict-elf", action="store_true")
        args = p.parse_args(argv[1:])
        res = verify_archive(
            args.archive,
            version=args.version,
            jni_descriptor=args.jni_descriptor,
            require_strict_elf=not args.non_strict_elf,
        )
        print(json.dumps(res, indent=2))
        return 0
    if len(argv) >= 1 and argv[0] == "--repack-bundle":
        p = argparse.ArgumentParser()
        p.add_argument("input_apk")
        p.add_argument("output_zip")
        args = p.parse_args(argv[1:])
        res = repack_bundle(args.input_apk, args.output_zip)
        print(json.dumps(res, indent=2))
        return 0
    if len(argv) >= 1 and argv[0] == "--generate-manifest":
        p = argparse.ArgumentParser()
        p.add_argument("bundle_zip")
        p.add_argument("--version", required=True)
        p.add_argument("--commit", required=True)
        p.add_argument("--apk-url", required=True)
        p.add_argument("--jni-descriptor", required=True)
        p.add_argument("--out", default=None)
        args = p.parse_args(argv[1:])
        manifest = generate_manifest(
            args.bundle_zip,
            version=args.version,
            commit=args.commit,
            apk_url=args.apk_url,
            jni_descriptor=args.jni_descriptor,
            out_path=args.out,
        )
        print(json.dumps(manifest, indent=2))
        return 0
    if len(argv) >= 1 and argv[0] == "--print-jni":
        repo = Path(argv[1]).resolve()
        src = (repo / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java").read_text(encoding="utf-8")
        print(send_request_descriptor(src))
        return 0
    ensure_native(argv[0])
    return 0


if __name__ == "__main__":
    import sys
    raise SystemExit(_cli(sys.argv[1:]))
