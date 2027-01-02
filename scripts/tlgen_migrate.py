#!/usr/bin/env python3
"""Migrate legacy Telegram TL class/method references to Telegram 13.5.0+ tlgen names.

Follows the exact rewrite semantics of DrKLO/Telegram's Tools/tl_method_names.py,
while preserving line endings, supporting snippet translation for semantic patchers,
and walking untracked/generated Colgram Java/Kotlin files as well as tracked files.
"""
from __future__ import annotations

import argparse
import os
import re
from typing import Dict, Iterable, List, Optional, Set, Tuple

NAMES_REL = os.path.join("Tools", "old_method_names.txt")
METHODS_TLGEN_REL = os.path.join("TMessagesProj", "src", "main", "tlgen", "methods.tlgen")
TLGEN_IMPORT = "import org.telegram.tlgen.*;"
RESPONSE_ENUM = "TLGen_Bool."
RESPONSE_IMPORT = "import org.telegram.tgnet.TLEnumObject;"

EXTRA_METHOD_RENAMES: Dict[str, Tuple[str, str]] = {
    "TLRPC.TL_auth_importBotAuthorization": (
        "auth.importBotAuthorization",
        "TLMethod_auth_importBotAuthorization",
    ),
}

_NAME_PATTERN = r"(?<![\w$.])(?:org\.telegram\.tgnet\.(?:tl\.)?)?(TLRPC|TL_\w+)\.(\w+)\b"
_MENTION_RE = re.compile(_NAME_PATTERN)
_CHECK_TYPE_RE = re.compile(r"\binstanceof\s+" + _NAME_PATTERN)
_CHECK_RESPONSE_RE = re.compile(r"\b([\w.]+)\s+instanceof\s+" + _NAME_PATTERN)
_CREATE_RE = re.compile(r"\bnew\s+" + _NAME_PATTERN + r"\(\)")

_WALK_SKIP_DIRS = {
    ".git",
    ".gradle",
    ".native-cache",
    "build",
    "buildSrc",
    "__pycache__",
    "node_modules",
    "colgram-core",
    "colgram-llama",
    "colgram-singbox",
    "colgram-wireguard",
}


def parse_renames_text(text: str, methods_tlgen_text: Optional[str] = None) -> Dict[str, str]:
    """Parse Tools/old_method_names.txt text into {old_fq_name: new_name}."""
    names: Dict[str, str] = {}
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) >= 2:
            names[parts[0]] = parts[1]
    if methods_tlgen_text:
        for old_name, (tl_sig, new_name) in EXTRA_METHOD_RENAMES.items():
            if old_name not in names and re.search(
                r"(?m)^\s*(?:method\s+)?" + re.escape(tl_sig) + r"(?:#[0-9a-fA-F]+)?\b",
                methods_tlgen_text,
            ):
                names[old_name] = new_name
    return names


def load_renames(repo_path: str) -> Dict[str, str]:
    """Load TLGen rename mappings from a Telegram 13.5.0+ repository checkout."""
    names_path = os.path.join(repo_path, NAMES_REL)
    if not os.path.isfile(names_path):
        return {}
    with open(names_path, "r", encoding="utf-8", errors="ignore") as f:
        names_text = f.read()
    methods_text: Optional[str] = None
    methods_path = os.path.join(repo_path, METHODS_TLGEN_REL)
    if os.path.isfile(methods_path):
        with open(methods_path, "r", encoding="utf-8", errors="ignore") as f:
            methods_text = f.read()
    return parse_renames_text(names_text, methods_text)


def _add_import(lines: List[str], name: str = TLGEN_IMPORT) -> None:
    if name in lines:
        return
    imports = [
        i
        for i, line in enumerate(lines)
        if line.startswith("import ") and not line.startswith("import static ")
    ]
    before = [i for i in imports if lines[i] < name]
    if before and imports:
        tgnet = [i for i in imports if lines[i].startswith("import org.telegram.tgnet.")]
        at = (tgnet or before)[-1] + 1
    elif imports:
        at = imports[0]
    else:
        pkg_idx = next((i for i, line in enumerate(lines) if line.startswith("package ")), -1)
        if pkg_idx < 0:
            lines.insert(0, name)
            return
        at = pkg_idx + 1
        lines.insert(at, "")
        at += 1
    lines.insert(at, name)


def _drop_unused_imports(lines: List[str], outers: Set[str]) -> None:
    for outer in sorted(outers):
        pat = re.compile(r"import org\.telegram\.tgnet\.(?:tl\.)?" + re.escape(outer) + r";")
        own = [i for i, line in enumerate(lines) if pat.fullmatch(line)]
        if len(own) == 1:
            rest = "\n".join(line for line in lines if not re.fullmatch(r"import [\w.]+;", line))
            if not re.search(r"\b" + re.escape(outer) + r"\b", rest):
                del lines[own[0]]


def _translate_body(text: str, names: Dict[str, str]) -> Tuple[str, int, Set[str]]:
    if not text or not names:
        return text, 0, set()
    outers: Set[str] = set()
    count = 0

    def replace(m: re.Match[str]) -> str:
        nonlocal count
        new = names.get(m.group(1) + "." + m.group(2))
        if new is None:
            return m.group(0)
        count += 1
        outers.add(m.group(1))
        return new

    def replace_response(m: re.Match[str]) -> str:
        if not names.get(m.group(2) + "." + m.group(3), "").startswith(RESPONSE_ENUM):
            return m.group(0)
        return _MENTION_RE.sub(replace, m.group(2) + "." + m.group(3)) + ".is(" + m.group(1) + ")"

    def replace_constant(m: re.Match[str]) -> str:
        new = names.get(m.group(1) + "." + m.group(2), "")
        if "." not in new:
            return m.group(0)
        if new.startswith(RESPONSE_ENUM):
            return "new TLEnumObject<>(" + replace(m) + ")"
        return ("== " if m.group(0).startswith("instanceof") else "") + replace(m)

    result = _CHECK_RESPONSE_RE.sub(replace_response, text)
    result = _CREATE_RE.sub(replace_constant, _CHECK_TYPE_RE.sub(replace_constant, result))
    result = _MENTION_RE.sub(replace, result)
    return result, count, outers


_ACTIVE_RENAMES: Dict[str, str] = {}


def set_active_renames(names: Optional[Dict[str, str]]) -> None:
    """Register the active TLGen rename map for patcher helpers in this process."""
    global _ACTIVE_RENAMES
    _ACTIVE_RENAMES = dict(names) if names else {}


def get_active_renames() -> Dict[str, str]:
    """Return the active TLGen rename map registered by apply-patches.py."""
    return _ACTIVE_RENAMES


def translate_with_active(text: str) -> str:
    """Translate a snippet using the active TLGen rename map when loaded."""
    if not _ACTIVE_RENAMES or not text:
        return text
    return translate_snippet(text, _ACTIVE_RENAMES)


def find_matching_anchor(norm_text: str, anchor_norm: str, repl_norm: str) -> Optional[Tuple[str, str]]:
    """Return (matched_anchor, corresponding_replacement) using exact, full-tlgen, or mixed-tlgen match."""
    if anchor_norm in norm_text:
        return anchor_norm, repl_norm
    if _ACTIVE_RENAMES:
        a_tl = translate_snippet(anchor_norm, _ACTIVE_RENAMES)
        if a_tl != anchor_norm:
            r_tl = translate_snippet(repl_norm, _ACTIVE_RENAMES) if repl_norm else repl_norm
            if a_tl in norm_text:
                return a_tl, r_tl
            parts: List[str] = []
            pos = 0
            any_alt = False
            for m in _MENTION_RE.finditer(anchor_norm):
                parts.append(re.escape(anchor_norm[pos:m.start()]))
                new_name = _ACTIVE_RENAMES.get(m.group(1) + "." + m.group(2))
                if new_name and "." not in new_name:
                    parts.append("(?:" + re.escape(m.group(0)) + "|" + re.escape(new_name) + ")")
                    any_alt = True
                else:
                    parts.append(re.escape(m.group(0)))
                pos = m.end()
            if any_alt:
                parts.append(re.escape(anchor_norm[pos:]))
                hit = re.search("".join(parts), norm_text)
                if hit is not None:
                    return hit.group(0), r_tl
    return None


def is_replacement_present(norm_text: str, repl_norm: str) -> bool:
    """Return True if repl_norm (or its active tlgen translation) is already in norm_text."""
    if not repl_norm:
        return False
    if repl_norm in norm_text:
        return True
    if _ACTIVE_RENAMES:
        r_tl = translate_snippet(repl_norm, _ACTIVE_RENAMES)
        if r_tl != repl_norm and r_tl in norm_text:
            return True
    return False


def is_marker_present(norm_text: str, marker) -> bool:
    """Return True if marker (str, tuple, or list) or its active tlgen translation is in norm_text."""
    if not marker:
        return False
    items = (marker,) if isinstance(marker, str) else marker
    for m in items:
        if not m:
            continue
        m_n = m.replace("\r\n", "\n")
        if m_n in norm_text:
            return True
        if _ACTIVE_RENAMES:
            m_tl = translate_snippet(m_n, _ACTIVE_RENAMES)
            if m_tl != m_n and m_tl in norm_text:
                return True
    return False


def translate_snippet(text: str, names: Dict[str, str]) -> str:
    """Translate TL symbol mentions inside a Java snippet without modifying imports."""
    result, _count, _outers = _translate_body(text, names)
    return result


def translate_java_source(text: str, names: Dict[str, str]) -> Tuple[str, int]:
    """Translate a full Java/Kotlin source file and manage tlgen/TLEnumObject imports."""
    if not text or not names:
        return text, 0
    eol = "\r\n" if "\r\n" in text else "\n"
    result, count, outers = _translate_body(text, names)
    needs_tlgen_import = (
        count > 0 or "TLGen_" in result or "TLMethod_" in result
    )
    if not needs_tlgen_import:
        return text, 0
    lines = result.split(eol)
    had_import = TLGEN_IMPORT in lines
    had_enum_import = RESPONSE_IMPORT in lines
    _add_import(lines, TLGEN_IMPORT)
    if "TLEnumObject<" in result:
        _add_import(lines, RESPONSE_IMPORT)
    if outers:
        _drop_unused_imports(lines, outers)
    updated = eol.join(lines)
    if count == 0 and had_import and ("TLEnumObject<" not in result or had_enum_import):
        return text, 0
    return updated, count


def _iter_source_files(repo_path: str, only_files: Optional[Iterable[str]] = None) -> List[str]:
    if only_files is not None:
        resolved: List[str] = []
        for rel in only_files:
            if not rel.endswith((".java", ".kt")):
                continue
            full = rel if os.path.isabs(rel) else os.path.join(repo_path, rel)
            norm_rel = os.path.relpath(full, repo_path).replace("\\", "/")
            if norm_rel.startswith("buildSrc/"):
                continue
            if os.path.isfile(full):
                resolved.append(full)
        return sorted(set(resolved))

    found: List[str] = []
    for root, dirs, files in os.walk(repo_path):
        dirs[:] = sorted(d for d in dirs if d not in _WALK_SKIP_DIRS)
        for fname in sorted(files):
            if fname.endswith((".java", ".kt")):
                found.append(os.path.join(root, fname))
    return found


def migrate_repo_java(
    repo_path: str,
    *,
    names: Optional[Dict[str, str]] = None,
    only_files: Optional[Iterable[str]] = None,
    check: bool = False,
) -> Tuple[int, int]:
    """Rewrite legacy TL mentions across Java/Kotlin files in repo_path.

    Returns (files_changed, mentions_replaced).
    """
    rename_map = names if names is not None else load_renames(repo_path)
    if not rename_map:
        return 0, 0
    files_changed = 0
    mentions_replaced = 0
    for path in _iter_source_files(repo_path, only_files=only_files):
        with open(path, "r", encoding="utf-8", errors="ignore", newline="") as f:
            orig = f.read()
        updated, count = translate_java_source(orig, rename_map)
        if updated != orig:
            files_changed += 1
            mentions_replaced += count
            if not check:
                with open(path, "w", encoding="utf-8", newline="") as f:
                    f.write(updated)
    return files_changed, mentions_replaced


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Translate legacy TLRPC/TL_* symbols to Telegram 13.5.0+ tlgen names."
    )
    parser.add_argument("repo_path", help="Path to Telegram source checkout")
    parser.add_argument("--check", action="store_true", help="Report counts without modifying files")
    args = parser.parse_args(argv)

    names = load_renames(args.repo_path)
    if not names:
        print(f"No {NAMES_REL} found under {args.repo_path}; 0 renames loaded.")
        return 0
    files_changed, mentions_replaced = migrate_repo_java(args.repo_path, names=names, check=args.check)
    suffix = " (check only)" if args.check else ""
    print(f"tlgen_migrate: {mentions_replaced} mentions in {files_changed} files ({len(names)} rules){suffix}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
