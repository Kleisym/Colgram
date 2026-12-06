#!/usr/bin/env python3
"""
update_upstream.py — Check and prepare upstream DrKLO/Telegram updates for Colgram.

Inspects the local Telegram-Src version from gradle.properties / BuildVars.java, queries
DrKLO/Telegram tags from GitHub, compares semantic versions, and optionally checks
local Colgram syntax/patch compatibility via scripts/colgram-check.py.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_UPSTREAM_REPO = "DrKLO/Telegram"
DOTTED_VERSION_RE = re.compile(r"(\d+(?:\.\d+)+)")
COMMIT_UPDATE_VERSION_RE = re.compile(r"\bupdate\s+to\s+(\d+(?:\.\d+)+)", re.IGNORECASE)
TRAILING_BUILD_RE = re.compile(r"[_-](\d+)$")


def parse_semver_tuple(raw: Optional[str]) -> Tuple[int, ...]:
    """Extracts the primary dotted numeric version tuple (e.g. 'release-12.10.6_5900' -> (12, 10, 6))."""
    if not raw:
        return ()
    m = DOTTED_VERSION_RE.search(raw.strip())
    if m:
        return tuple(int(part) for part in m.group(1).split("."))
    digits = re.search(r"(\d+)", raw)
    return (int(digits.group(1)),) if digits else ()


def is_upstream_newer(local_version: Optional[str], upstream_tag: Optional[str]) -> bool:
    """Returns True strictly when upstream_tag points to a newer Telegram release than local_version."""
    local_ver = parse_semver_tuple(local_version)
    remote_ver = parse_semver_tuple(upstream_tag)
    if not remote_ver:
        return False
    if not local_ver:
        return True
    max_len = max(len(local_ver), len(remote_ver))
    padded_local = local_ver + (0,) * (max_len - len(local_ver))
    padded_remote = remote_ver + (0,) * (max_len - len(remote_ver))
    return padded_remote > padded_local


def read_pinned_config(repo_root: str) -> Dict[str, Any]:
    """Reads pinned base metadata from config/telegram-native.json if present."""
    cfg_path = os.path.join(repo_root, "config", "telegram-native.json")
    if not os.path.isfile(cfg_path):
        return {}
    try:
        with open(cfg_path, "r", encoding="utf-8", errors="ignore") as f:
            data = json.load(f)
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def parse_commit_update_version(message: Optional[str]) -> Optional[str]:
    """Extracts version from DrKLO/Telegram commit titles like 'update to 13.4.4 (7407)'."""
    if not message:
        return None
    first_line = message.splitlines()[0].strip() if message.splitlines() else message.strip()
    m = COMMIT_UPDATE_VERSION_RE.search(first_line)
    return m.group(1) if m else None


def fetch_latest_commit_release(
    repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Tuple[Optional[str], Optional[str]]:
    """Checks recent commits for 'update to X.Y.Z' when upstream stops pushing Git tags."""
    commits_url = f"https://api.github.com/repos/{repo}/commits?per_page=10"
    try:
        payload = _http_get_json(commits_url, timeout=timeout)
        if not isinstance(payload, list):
            return None, None
        best_ver: Optional[str] = None
        best_sha: Optional[str] = None
        best_tuple: Tuple[int, ...] = ()
        for item in payload:
            if not isinstance(item, dict):
                continue
            commit_obj = item.get("commit")
            msg = commit_obj.get("message") if isinstance(commit_obj, dict) else None
            ver = parse_commit_update_version(msg if isinstance(msg, str) else None)
            if not ver:
                continue
            ver_tuple = parse_semver_tuple(ver)
            if ver_tuple > best_tuple:
                best_tuple = ver_tuple
                best_ver = ver
                sha = item.get("sha")
                best_sha = sha if isinstance(sha, str) else None
        return best_ver, best_sha
    except (urllib.error.URLError, ValueError, OSError):
        return None, None


def fetch_tag_commit_sha(
    tag: Optional[str], repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Optional[str]:
    """Resolves the commit SHA for an upstream Git tag (or commit-fallback version) via GitHub API."""
    if not tag:
        return None
    ref_url = f"https://api.github.com/repos/{repo}/git/ref/tags/{tag}"
    try:
        ref_data = _http_get_json(ref_url, timeout=timeout)
        if isinstance(ref_data, dict):
            obj = ref_data.get("object")
            if isinstance(obj, dict):
                sha = obj.get("sha")
                obj_type = obj.get("type")
                if obj_type == "tag" and isinstance(obj.get("url"), str):
                    tag_obj = _http_get_json(obj["url"], timeout=timeout)
                    if isinstance(tag_obj, dict) and isinstance(tag_obj.get("object"), dict):
                        return tag_obj["object"].get("sha")
                if isinstance(sha, str):
                    return sha
    except (urllib.error.URLError, ValueError, OSError):
        pass

    commit_ver, commit_sha = fetch_latest_commit_release(repo=repo, timeout=timeout)
    if commit_ver and commit_sha and parse_semver_tuple(commit_ver) == parse_semver_tuple(tag):
        return commit_sha
    return None


def read_local_version(telegram_dir: str) -> str:
    """Reads APP_VERSION_NAME from <telegram_dir>/gradle.properties or BuildVars.java fallback."""
    gradle_props = os.path.join(telegram_dir, "gradle.properties")
    if os.path.isfile(gradle_props):
        with open(gradle_props, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                stripped = line.strip()
                if stripped.startswith("APP_VERSION_NAME="):
                    return stripped.split("=", 1)[1].strip()
    build_vars = os.path.join(
        telegram_dir,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "BuildVars.java",
    )
    if os.path.isfile(build_vars):
        with open(build_vars, "r", encoding="utf-8", errors="ignore") as f:
            text = f.read()
        m = re.search(r'BUILD_VERSION_STRING\s*=\s*"([^"]+)"', text)
        if m:
            return m.group(1).strip()
    return "unknown"


def format_markdown_report(report: Dict[str, Any]) -> str:
    """Formats upstream status report cleanly as Markdown for CI summaries and issues."""
    lines = [
        "### Upstream Telegram Status",
        f"- **Repository:** `{report.get('upstream_repo', DEFAULT_UPSTREAM_REPO)}`",
        f"- **Local base version:** `{report.get('local_version', 'unknown')}`",
        f"- **Latest upstream tag:** `{report.get('remote_tag') or 'unreachable'}`",
        f"- **Update available:** `{'YES' if report.get('update_available') else 'NO'}`",
    ]
    if report.get("remote_commit"):
        lines.append(f"- **Remote commit:** `{report['remote_commit']}`")
    if report.get("recommended_ci_command"):
        lines.append(f"- **Rebuild command:** `{report['recommended_ci_command']}`")
    if "syntax_check_ok" in report:
        lines.append(
            f"- **Local syntax check:** `{'PASS' if report['syntax_check_ok'] else 'FAIL'}`"
        )
    return "\n".join(lines) + "\n"


def _http_get_json(url: str, timeout: int = 12) -> Any:
    req = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "Colgram-Upstream-Sync",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8", errors="replace")
    return json.loads(raw)


def fetch_latest_upstream_tag(repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12) -> Optional[str]:
    """Fetches the highest upstream release version from tags, releases, and /commits fallback."""
    candidates: List[str] = []

    tags_url = f"https://api.github.com/repos/{repo}/tags?per_page=20"
    try:
        payload = _http_get_json(tags_url, timeout=timeout)
        if isinstance(payload, list):
            for item in payload:
                if isinstance(item, dict) and isinstance(item.get("name"), str):
                    name = item["name"].strip()
                    if DOTTED_VERSION_RE.search(name):
                        candidates.append(name)
    except (urllib.error.URLError, ValueError, OSError):
        pass

    commit_ver, _ = fetch_latest_commit_release(repo=repo, timeout=timeout)
    if commit_ver:
        candidates.append(commit_ver)

    if candidates:
        candidates.sort(key=parse_semver_tuple, reverse=True)
        return candidates[0]

    latest_url = f"https://api.github.com/repos/{repo}/releases/latest"
    try:
        rel = _http_get_json(latest_url, timeout=timeout)
        if isinstance(rel, dict) and isinstance(rel.get("tag_name"), str):
            return rel["tag_name"].strip()
    except (urllib.error.URLError, ValueError, OSError):
        pass
    return None


def run_local_patch_syntax_check(repo_root: str) -> Tuple[bool, str]:
    """Runs scripts/colgram-check.py --syntax --core to confirm Colgram core/templates compile cleanly."""
    checker = os.path.join(repo_root, "scripts", "colgram-check.py")
    if not os.path.isfile(checker):
        return False, f"Checker not found: {checker}"
    proc = subprocess.run(
        [sys.executable, checker, "--syntax", "--core"],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    out = (proc.stdout or "") + (proc.stderr or "")
    return proc.returncode == 0, out.strip()


def inspect_upstream_status(
    repo_root: str,
    telegram_dir: Optional[str] = None,
    upstream_repo: str = DEFAULT_UPSTREAM_REPO,
    override_remote_tag: Optional[str] = None,
    check_syntax: bool = False,
) -> Dict[str, Any]:
    """Computes complete upstream sync report without mutating the repository."""
    tg_dir = telegram_dir or os.path.join(repo_root, "Telegram-Src")
    local_ver = read_local_version(tg_dir)
    if local_ver == "unknown" and telegram_dir is None:
        pinned = read_pinned_config(repo_root)
        if isinstance(pinned.get("telegram_version"), str) and pinned["telegram_version"].strip():
            local_ver = pinned["telegram_version"].strip()
    remote_tag = override_remote_tag or fetch_latest_upstream_tag(repo=upstream_repo)
    update_available = bool(remote_tag and is_upstream_newer(local_ver, remote_tag))
    remote_commit = (
        fetch_tag_commit_sha(remote_tag, repo=upstream_repo)
        if (update_available and not override_remote_tag)
        else None
    )

    report: Dict[str, Any] = {
        "upstream_repo": upstream_repo,
        "local_version": local_ver,
        "local_semver": list(parse_semver_tuple(local_ver)),
        "remote_tag": remote_tag,
        "remote_semver": list(parse_semver_tuple(remote_tag)) if remote_tag else [],
        "remote_commit": remote_commit,
        "update_available": update_available,
        "recommended_ci_command": (
            f"gh workflow run build-colgram.yml -f telegram_version={remote_tag}"
            if remote_tag
            else None
        ),
    }

    if check_syntax:
        ok, output = run_local_patch_syntax_check(repo_root)
        report["syntax_check_ok"] = ok
        report["syntax_check_output"] = output
    return report


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Check DrKLO/Telegram upstream releases for Colgram")
    parser.add_argument("--repo-root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    parser.add_argument("--telegram-dir", default=None)
    parser.add_argument("--upstream-repo", default=DEFAULT_UPSTREAM_REPO)
    parser.add_argument("--remote-tag", default=None, help="Override remote tag (offline check)")
    parser.add_argument("--check", action="store_true", help="Also run colgram-check.py --syntax --core")
    parser.add_argument("--json", action="store_true", help="Print structured JSON output")
    parser.add_argument("--markdown-out", default=None, help="Write Markdown summary report to path")
    args = parser.parse_args(argv)

    report = inspect_upstream_status(
        repo_root=args.repo_root,
        telegram_dir=args.telegram_dir,
        upstream_repo=args.upstream_repo,
        override_remote_tag=args.remote_tag,
        check_syntax=args.check,
    )

    if args.markdown_out:
        md = format_markdown_report(report)
        with open(args.markdown_out, "w", encoding="utf-8", newline="\n") as f:
            f.write(md)

    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        print(f"Local Telegram base : {report['local_version']} ({'.'.join(map(str, report['local_semver']))})")
        print(f"Remote upstream tag : {report['remote_tag'] or 'unreachable'}")
        print(f"Update available    : {'YES' if report['update_available'] else 'NO'}")
        if report["recommended_ci_command"]:
            print(f"CI rebuild command  : {report['recommended_ci_command']}")
        if "syntax_check_ok" in report:
            print(f"Local syntax check  : {'PASS' if report['syntax_check_ok'] else 'FAIL'}")

    if args.check and not report.get("syntax_check_ok", False):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
