#!/usr/bin/env python3
"""
update_upstream.py — Check and prepare upstream DrKLO/Telegram updates for Colgram.

Inspects the local Telegram-Src version from gradle.properties / BuildVars.java (or
config/telegram-native.json), queries DrKLO/Telegram tags, commits, and gradle.properties
(with GITHUB_TOKEN auth & zero-rate-limit raw/redirect fallbacks), resolves commit-backed
versions into checkoutable refs, and optionally runs scripts/colgram-check.py.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_UPSTREAM_REPO = "DrKLO/Telegram"
DOTTED_VERSION_RE = re.compile(r"(\d+(?:\.\d+)+)")
COMMIT_UPDATE_VERSION_RE = re.compile(r"\bupdate\s+to\s+(\d+(?:\.\d+)+)", re.IGNORECASE)
TRAILING_BUILD_RE = re.compile(r"[_-](\d+)$")
HEX_SHA_RE = re.compile(r"^[0-9a-fA-F]{7,40}$")
GRADLE_VERSION_RE = re.compile(r"^\s*APP_VERSION_NAME\s*=\s*([^\r\n#]+)", re.MULTILINE)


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


def parse_gradle_properties_version(content: Optional[str]) -> Optional[str]:
    """Extracts dotted APP_VERSION_NAME from gradle.properties text."""
    if not content:
        return None
    m = GRADLE_VERSION_RE.search(content)
    if not m:
        return None
    raw = m.group(1).strip().split("-colgram.", 1)[0].strip()
    dm = DOTTED_VERSION_RE.search(raw)
    return dm.group(1) if dm else None


def _github_headers(accept: str = "application/vnd.github+json") -> Dict[str, str]:
    headers = {
        "Accept": accept,
        "User-Agent": "Colgram-Upstream-Sync",
    }
    token = (os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN") or "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return headers


def _http_get_json(url: str, timeout: int = 12) -> Any:
    req = urllib.request.Request(url, headers=_github_headers("application/vnd.github+json"))
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8", errors="replace")
    return json.loads(raw)


def _http_get_text(url: str, timeout: int = 12) -> str:
    req = urllib.request.Request(url, headers=_github_headers("text/plain, */*"))
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="replace")


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def fetch_latest_release_redirect_tag(
    repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Optional[str]:
    """Resolves /releases/latest HTTP redirect Location into a tag name without GitHub API quota."""
    url = f"https://github.com/{repo}/releases/latest"
    opener = urllib.request.build_opener(_NoRedirectHandler())
    req = urllib.request.Request(url, headers={"User-Agent": "Colgram-Upstream-Sync"}, method="HEAD")
    try:
        opener.open(req, timeout=timeout)
    except urllib.error.HTTPError as err:
        if err.code in (301, 302, 303, 307, 308):
            loc = err.headers.get("Location") or ""
            marker = "/releases/tag/"
            idx = loc.find(marker)
            if idx >= 0:
                tail = loc[idx + len(marker) :].split("?", 1)[0].split("#", 1)[0].strip("/")
                if tail:
                    return urllib.parse.unquote(tail)
    except (urllib.error.URLError, OSError, ValueError):
        pass
    return None


def fetch_gradle_properties_version(
    repo: str = DEFAULT_UPSTREAM_REPO, branch: str = "master", timeout: int = 12
) -> Optional[str]:
    """Reads APP_VERSION_NAME directly from raw.githubusercontent.com (no API rate limit)."""
    url = f"https://raw.githubusercontent.com/{repo}/{branch}/gradle.properties"
    try:
        text = _http_get_text(url, timeout=timeout)
        return parse_gradle_properties_version(text)
    except (urllib.error.URLError, ValueError, OSError):
        return None


def fetch_default_branch_head_sha(
    repo: str = DEFAULT_UPSTREAM_REPO, branch: str = "master", timeout: int = 12
) -> Optional[str]:
    """Resolves the HEAD commit SHA for the upstream default branch (API + git ls-remote fallback)."""
    try:
        data = _http_get_json(f"https://api.github.com/repos/{repo}/commits/{branch}", timeout=timeout)
        if isinstance(data, dict) and isinstance(data.get("sha"), str) and HEX_SHA_RE.match(data["sha"]):
            return data["sha"]
    except (urllib.error.URLError, ValueError, OSError):
        pass
    try:
        proc = subprocess.run(
            ["git", "ls-remote", f"https://github.com/{repo}.git", "HEAD"],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        if proc.returncode == 0 and proc.stdout.strip():
            sha = proc.stdout.strip().split()[0]
            if HEX_SHA_RE.match(sha):
                return sha
    except (OSError, subprocess.SubprocessError):
        pass
    return None


def fetch_latest_commit_release(
    repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Tuple[Optional[str], Optional[str]]:
    """Checks recent commits for 'update to X.Y.Z' when upstream stops pushing Git tags."""
    commits_url = f"https://api.github.com/repos/{repo}/commits?per_page=30"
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


def _resolve_git_tag_sha_only(
    tag: Optional[str], repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Optional[str]:
    """Resolves a real Git tag ref on upstream into its target commit SHA (or None if not a Git tag)."""
    if not tag:
        return None
    ref_url = f"https://api.github.com/repos/{repo}/git/ref/tags/{urllib.parse.quote(tag, safe='')}"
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
    return None


def fetch_tag_commit_sha(
    tag: Optional[str], repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Optional[str]:
    """Resolves the commit SHA for an upstream Git tag (or commit-fallback version) via GitHub API."""
    if not tag:
        return None
    if HEX_SHA_RE.match(tag.strip()):
        return tag.strip()

    tag_sha = _resolve_git_tag_sha_only(tag, repo=repo, timeout=timeout)
    if tag_sha:
        return tag_sha

    commit_ver, commit_sha = fetch_latest_commit_release(repo=repo, timeout=timeout)
    if commit_ver and commit_sha and parse_semver_tuple(commit_ver) == parse_semver_tuple(tag):
        return commit_sha

    # Final fallback when API commits list didn't contain an explicit "update to X.Y.Z" subject:
    raw_ver = fetch_gradle_properties_version(repo=repo, timeout=timeout)
    if raw_ver and parse_semver_tuple(raw_ver) == parse_semver_tuple(tag):
        return fetch_default_branch_head_sha(repo=repo, timeout=timeout)
    return None


def resolve_upstream_ref(
    spec: str, repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12
) -> Dict[str, Any]:
    """Resolves a version string, tag, branch, SHA, or 'upstream-latest' into a checkoutable Git ref."""
    clean = (spec or "").strip()
    if not clean or clean in ("latest", "pinned"):
        return {"spec": clean, "ref_type": "pinned", "checkout_ref": "", "version": None, "commit": None}
    if HEX_SHA_RE.match(clean):
        return {"spec": clean, "ref_type": "commit", "checkout_ref": clean, "version": None, "commit": clean}

    if clean == "upstream-latest":
        latest_tag = fetch_latest_upstream_tag(repo=repo, timeout=timeout)
        if not latest_tag:
            head_sha = fetch_default_branch_head_sha(repo=repo, timeout=timeout)
            return {
                "spec": clean,
                "ref_type": "commit" if head_sha else "branch",
                "checkout_ref": head_sha or "master",
                "version": None,
                "commit": head_sha,
            }
        clean = latest_tag

    tag_sha = _resolve_git_tag_sha_only(clean, repo=repo, timeout=timeout)
    if tag_sha:
        return {
            "spec": spec,
            "ref_type": "tag",
            "checkout_ref": clean,
            "version": clean,
            "commit": tag_sha,
        }

    resolved_sha = fetch_tag_commit_sha(clean, repo=repo, timeout=timeout)
    if resolved_sha:
        return {
            "spec": spec,
            "ref_type": "commit",
            "checkout_ref": resolved_sha,
            "version": clean,
            "commit": resolved_sha,
        }

    # Assume caller supplied an explicit branch/tag name if lookup couldn't verify remotely.
    return {"spec": spec, "ref_type": "branch", "checkout_ref": clean, "version": clean, "commit": None}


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
    if report.get("remote_checkout_ref"):
        lines.append(f"- **Checkout ref:** `{report['remote_checkout_ref']}`")
    if report.get("recommended_ci_command"):
        lines.append(f"- **Rebuild command:** `{report['recommended_ci_command']}`")
    if "syntax_check_ok" in report:
        lines.append(
            f"- **Local syntax check:** `{'PASS' if report['syntax_check_ok'] else 'FAIL'}`"
        )
    fg = report.get("feature_gates")
    if isinstance(fg, dict) and "new_gates" in fg:
        rs = fg.get("auto_unlock_rule_status") or {}
        cls_counts = fg.get("classification_counts") or {}
        new_review = (fg.get("new_classification_counts") or {}).get("NEEDS_REVIEW", 0)
        lines.extend([
            "",
            "### Newly Discovered TG Feature Gates",
            (
                f"- **Summary:** `{len(fg['new_gates'])}` new (`{new_review}` needs review) / "
                f"`{len(rs.get('already_unlocked', []))}` already auto-unlocked / "
                f"`{len(rs.get('ready_to_apply', []))}` ready to apply / "
                f"`{cls_counts.get('SERVER_ENFORCED', 0)}` server-enforced / "
                f"`{cls_counts.get('DENY', 0)}` denied"
            ),
            (
                f"- **Baseline:** `{fg.get('baseline_version', 'unknown')}` "
                f"(`{fg.get('total_gates', 0)}` total, "
                f"`{len(fg.get('changed_gates', []))}` changed, "
                f"`{len(fg.get('disappeared_gates', []))}` disappeared)"
            ),
        ])
    elif "feature_gates_ok" in report:
        lines.append(
            f"- **Feature gate scan:** `{'PASS' if report['feature_gates_ok'] else 'FAIL'}`"
        )
    return "\n".join(lines) + "\n"


def fetch_latest_upstream_tag(repo: str = DEFAULT_UPSTREAM_REPO, timeout: int = 12) -> Optional[str]:
    """Fetches the highest upstream release version from tags, commits, gradle.properties, and releases."""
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

    # Zero-API-rate-limit fallbacks (triggered if api.github.com returned 403/429 or was unreachable):
    raw_ver = fetch_gradle_properties_version(repo=repo, timeout=timeout)
    if raw_ver:
        candidates.append(raw_ver)

    redirect_tag = fetch_latest_release_redirect_tag(repo=repo, timeout=timeout)
    if redirect_tag and DOTTED_VERSION_RE.search(redirect_tag):
        candidates.append(redirect_tag)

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


def run_feature_gate_scan(
    repo_root: str,
    telegram_dir: str,
    manifest_path: Optional[str] = None,
) -> Tuple[bool, Optional[Dict[str, Any]], str]:
    """Runs scripts/tg_feature_unlocker.py --scan --diff-baseline and returns parsed JSON report."""
    unlocker = os.path.join(repo_root, "scripts", "tg_feature_unlocker.py")
    if not os.path.isfile(unlocker):
        unlocker = os.path.join(os.path.dirname(os.path.abspath(__file__)), "tg_feature_unlocker.py")
    if not os.path.isfile(unlocker):
        return False, None, f"Scanner not found: {unlocker}"
    manifest = manifest_path or os.path.join(repo_root, "config", "tg_feature_gates.json")
    if not os.path.isfile(manifest):
        manifest = os.path.join(
            os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
            "config",
            "tg_feature_gates.json",
        )
    if not os.path.isfile(manifest):
        return False, None, f"Manifest not found: {manifest}"
    if not os.path.isdir(telegram_dir):
        return False, None, f"Telegram source directory not found: {telegram_dir}"

    proc = subprocess.run(
        [
            sys.executable,
            "-B",
            unlocker,
            "--scan",
            telegram_dir,
            "--diff-baseline",
            manifest,
            "--json",
            "-",
        ],
        cwd=repo_root,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        err = ((proc.stdout or "") + (proc.stderr or "")).strip()
        return False, None, err or f"Scanner exited with code {proc.returncode}"
    try:
        parsed = json.loads(proc.stdout or "{}")
    except ValueError as exc:
        return False, None, f"Invalid JSON from scanner: {exc}"
    return isinstance(parsed, dict), parsed if isinstance(parsed, dict) else None, ""


def inspect_upstream_status(
    repo_root: str,
    telegram_dir: Optional[str] = None,
    upstream_repo: str = DEFAULT_UPSTREAM_REPO,
    override_remote_tag: Optional[str] = None,
    check_syntax: bool = False,
    scan_gates: bool = False,
    gates_manifest: Optional[str] = None,
) -> Dict[str, Any]:
    """Computes complete upstream sync report without mutating the repository."""
    tg_dir = telegram_dir or os.path.join(repo_root, "Telegram-Src")
    pinned = read_pinned_config(repo_root)
    local_ver = read_local_version(tg_dir)
    if local_ver == "unknown" and telegram_dir is None:
        if isinstance(pinned.get("telegram_version"), str) and pinned["telegram_version"].strip():
            local_ver = pinned["telegram_version"].strip()
    local_commit = str(pinned.get("telegram_commit") or "").strip() or None

    remote_tag = override_remote_tag or fetch_latest_upstream_tag(repo=upstream_repo)
    update_available = bool(remote_tag and is_upstream_newer(local_ver, remote_tag))
    remote_commit = None
    remote_is_git_tag = False
    if update_available and not override_remote_tag and remote_tag:
        tag_sha = _resolve_git_tag_sha_only(remote_tag, repo=upstream_repo)
        if tag_sha:
            remote_is_git_tag = True
            remote_commit = tag_sha
        else:
            remote_commit = fetch_tag_commit_sha(remote_tag, repo=upstream_repo)

    remote_checkout_ref = (
        remote_tag if remote_is_git_tag else (remote_commit or remote_tag)
    )

    report: Dict[str, Any] = {
        "upstream_repo": upstream_repo,
        "local_version": local_ver,
        "local_commit": local_commit,
        "local_semver": list(parse_semver_tuple(local_ver)),
        "remote_tag": remote_tag,
        "remote_semver": list(parse_semver_tuple(remote_tag)) if remote_tag else [],
        "remote_commit": remote_commit,
        "remote_is_git_tag": remote_is_git_tag,
        "remote_checkout_ref": remote_checkout_ref,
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
    if scan_gates:
        gates_ok, gates_report, gates_err = run_feature_gate_scan(
            repo_root=repo_root,
            telegram_dir=tg_dir,
            manifest_path=gates_manifest,
        )
        report["feature_gates_ok"] = gates_ok
        if gates_report is not None:
            report["feature_gates"] = gates_report
        if gates_err:
            report["feature_gates_error"] = gates_err
    return report


DEFAULT_GRADLE_JAVA_SUBMODULES = (
    "TMessagesProj_Modules/media",
    "TMessagesProj_Modules/jlatexmath",
    "TMessagesProj/lib/jlatexmath",
)


def _discover_settings_gradle_submodules(tg_repo: str) -> set[str]:
    """Return safe Gradle submodule prefixes referenced in settings.gradle (if present)."""
    settings = os.path.join(tg_repo, "settings.gradle")
    if not os.path.isfile(settings):
        settings = os.path.join(tg_repo, "settings.gradle.kts")
    if not os.path.isfile(settings):
        return set()
    try:
        with open(settings, "r", encoding="utf-8", errors="ignore") as fh:
            text = fh.read()
    except OSError:
        return set()
    found: set[str] = set()
    for m in re.finditer(r"""['"]((?:TMessagesProj_Modules|TMessagesProj/lib)/[A-Za-z0-9._/\-]+)['"]""", text):
        rel = m.group(1).replace("\\", "/").strip("/")
        parts = rel.split("/")
        if len(parts) >= 2 and parts[0] == "TMessagesProj_Modules":
            found.add(f"{parts[0]}/{parts[1]}")
        elif len(parts) >= 3 and parts[0] == "TMessagesProj" and parts[1] == "lib":
            found.add(f"{parts[0]}/{parts[1]}/{parts[2]}")
    return found


def parse_gitmodules_submodules(tg_repo: str, include_all: bool = False) -> List[str]:
    """Parse safe submodule paths from .gitmodules, defaulting to Gradle Java submodules only."""
    gitmodules = os.path.join(tg_repo, ".gitmodules")
    if not os.path.isfile(gitmodules):
        return []
    allowed_prefixes = set(DEFAULT_GRADLE_JAVA_SUBMODULES) | _discover_settings_gradle_submodules(tg_repo)
    paths: List[str] = []
    seen = set()
    with open(gitmodules, "r", encoding="utf-8", errors="ignore") as fh:
        for line in fh:
            m = re.match(r"^\s*path\s*=\s*(.+?)\s*$", line)
            if not m:
                continue
            rel = m.group(1).replace("\\", "/").strip()
            if not rel or rel.startswith("/") or ".." in rel.split("/"):
                continue
            if not re.match(r"^[A-Za-z0-9._/\-]+$", rel):
                continue
            if not include_all and rel not in allowed_prefixes:
                continue
            if rel not in seen:
                seen.add(rel)
                paths.append(rel)
    return paths


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Check DrKLO/Telegram upstream releases for Colgram")
    parser.add_argument("--repo-root", default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    parser.add_argument("--telegram-dir", default=None)
    parser.add_argument("--upstream-repo", default=DEFAULT_UPSTREAM_REPO)
    parser.add_argument("--remote-tag", default=None, help="Override remote tag (offline check)")
    parser.add_argument("--resolve-ref", default=None, help="Resolve a tag/version/SHA into a checkoutable ref")
    parser.add_argument("--parse-submodules", default=None, help="Parse .gitmodules Gradle Java submodule paths from a Telegram checkout")
    parser.add_argument("--all-submodules", action="store_true", help="Include all .gitmodules paths (including native C++ submodules) with --parse-submodules")
    parser.add_argument("--check", action="store_true", help="Also run colgram-check.py --syntax --core")
    parser.add_argument(
        "--scan-gates",
        action="store_true",
        help="Also run tg_feature_unlocker.py --scan --diff-baseline config/tg_feature_gates.json",
    )
    parser.add_argument(
        "--gates-manifest",
        default=None,
        help="Override manifest path for --scan-gates",
    )
    parser.add_argument("--json", action="store_true", help="Print structured JSON output")
    parser.add_argument("--markdown-out", default=None, help="Write Markdown summary report to path")
    args = parser.parse_args(argv)

    if args.parse_submodules is not None:
        submodules = parse_gitmodules_submodules(args.parse_submodules, include_all=args.all_submodules)
        if args.json:
            print(json.dumps(submodules))
        else:
            print(" ".join(submodules))
        return 0

    if args.resolve_ref is not None:
        resolved = resolve_upstream_ref(args.resolve_ref, repo=args.upstream_repo)
        if args.json:
            print(json.dumps(resolved, ensure_ascii=False, indent=2))
        else:
            print(resolved.get("checkout_ref") or args.resolve_ref)
        return 0

    report = inspect_upstream_status(
        repo_root=args.repo_root,
        telegram_dir=args.telegram_dir,
        upstream_repo=args.upstream_repo,
        override_remote_tag=args.remote_tag,
        check_syntax=args.check,
        scan_gates=args.scan_gates,
        gates_manifest=args.gates_manifest,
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
        if "feature_gates_ok" in report:
            print(f"Feature gate scan   : {'PASS' if report['feature_gates_ok'] else 'FAIL'}")
            fg = report.get("feature_gates")
            if isinstance(fg, dict) and "new_gates" in fg:
                new_review = (fg.get("new_classification_counts") or {}).get("NEEDS_REVIEW", 0)
                print(
                    f"Feature gates diff  : {len(fg['new_gates'])} new ({new_review} needs review), "
                    f"{len(fg.get('changed_gates', []))} changed, "
                    f"{len(fg.get('disappeared_gates', []))} disappeared"
                )
            elif report.get("feature_gates_error"):
                print(f"Feature gate error  : {report['feature_gates_error']}")

    if args.check and not report.get("syntax_check_ok", False):
        return 1
    if args.scan_gates and not report.get("feature_gates_ok", False):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
