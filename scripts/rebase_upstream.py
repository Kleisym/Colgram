#!/usr/bin/env python3
"""3-way upstream DrKLO/Telegram patch rebase engine using git cherry-pick --strategy=ort."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from typing import Any, Dict, List, Optional, Tuple

DEFAULT_REPO_URL = "https://github.com/DrKLO/Telegram.git"
UNMERGED_CODES = {"UU", "AA", "DD", "DU", "UD", "AU", "UA"}
CONFLICT_MARKER_RE = re.compile(r"^(?:<{7}|>{7})(?:\s|$)", re.MULTILINE)


def _run_git(
    cwd: str,
    args: List[str],
    *,
    check: bool = False,
) -> subprocess.CompletedProcess[bytes]:
    env = os.environ.copy()
    env.setdefault("GIT_TERMINAL_PROMPT", "0")
    return subprocess.run(
        ["git", "-c", "core.autocrlf=false", *args],
        cwd=cwd,
        env=env,
        capture_output=True,
        check=check,
    )


def _decode(data: bytes) -> str:
    return data.decode("utf-8", errors="replace")


def _normalize_lf(data: bytes) -> bytes:
    return data.replace(b"\r\n", b"\n").replace(b"\r", b"")


def _has_conflict_markers(diff_text: str) -> bool:
    for line in diff_text.splitlines():
        if not line.startswith("+") or line.startswith("+++"):
            continue
        added = line[1:]
        if CONFLICT_MARKER_RE.match(added):
            return True
    return False


def _parse_conflicts(work_dir: str) -> Tuple[List[str], int]:
    status_proc = _run_git(work_dir, ["status", "--porcelain", "-uall"])
    conflicts = set()
    modified_count = 0
    for raw_line in _decode(status_proc.stdout).splitlines():
        if len(raw_line) < 4:
            continue
        modified_count += 1
        code = raw_line[:2]
        path_part = raw_line[3:].strip()
        if " -> " in path_part:
            path_part = path_part.split(" -> ", 1)[1].strip()
        if code in UNMERGED_CODES:
            conflicts.add(path_part.replace("\\", "/"))
    unmerged_proc = _run_git(work_dir, ["diff", "--name-only", "--diff-filter=U"])
    for raw_line in _decode(unmerged_proc.stdout).splitlines():
        clean = raw_line.strip().replace("\\", "/")
        if clean:
            conflicts.add(clean)
    return sorted(conflicts), modified_count


def _fetch_commits(
    work_dir: str,
    repo_url: str,
    old_commit: str,
    new_commit: str,
    local_tg_dir: Optional[str],
) -> None:
    _run_git(work_dir, ["init", "-q"], check=True)
    _run_git(work_dir, ["config", "core.autocrlf", "false"], check=True)
    _run_git(work_dir, ["config", "core.longpaths", "true"], check=True)
    _run_git(work_dir, ["config", "user.name", "colgram-upstream-bot"], check=True)
    _run_git(work_dir, ["config", "user.email", "colgram-upstream-bot@users.noreply.github.com"], check=True)

    remote_src = os.path.abspath(local_tg_dir) if local_tg_dir else repo_url
    _run_git(work_dir, ["remote", "add", "origin", remote_src], check=True)

    if local_tg_dir:
        res = _run_git(work_dir, ["fetch", "--no-tags", "origin", old_commit, new_commit])
        if res.returncode != 0:
            # Fallback if local repo stores commits without advertising raw SHA fetch.
            _run_git(work_dir, ["fetch", "--no-tags", "origin"], check=True)
        return

    # Fetch shallow history first for speed, then deepen/unshallow only if merge-base is missing.
    res = _run_git(work_dir, ["fetch", "--no-tags", "--depth", "200", "origin", old_commit, new_commit])
    if res.returncode != 0:
        res = _run_git(work_dir, ["fetch", "--no-tags", "origin", old_commit, new_commit])
    if res.returncode != 0:
        raise RuntimeError(f"git fetch failed for {old_commit} / {new_commit}: {_decode(res.stderr).strip()}")

    mb = _run_git(work_dir, ["merge-base", old_commit, new_commit])
    if mb.returncode != 0:
        deepen = _run_git(work_dir, ["fetch", "--no-tags", "--deepen", "1000", "origin", old_commit, new_commit])
        if deepen.returncode == 0:
            mb = _run_git(work_dir, ["merge-base", old_commit, new_commit])
    if mb.returncode != 0:
        unshallow = _run_git(work_dir, ["fetch", "--no-tags", "--unshallow", "origin"])
        if unshallow.returncode != 0:
            _run_git(work_dir, ["fetch", "--no-tags", "origin", old_commit, new_commit])


def _write_json_report(report_path: Optional[str], report: Dict[str, Any]) -> None:
    payload = json.dumps(report, indent=2, ensure_ascii=False) + "\n"
    if not report_path:
        return
    if report_path == "-":
        print(payload, end="")
        return
    out = Path(report_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(payload, encoding="utf-8", newline="\n")


def rebase_patch(
    *,
    old_commit: str,
    new_commit: str,
    patch_path: str,
    out_patch_path: str,
    work_dir: Optional[str] = None,
    report_json: Optional[str] = None,
    save_conflict_diff: Optional[str] = None,
    repo_url: str = DEFAULT_REPO_URL,
    local_tg_dir: Optional[str] = None,
) -> Dict[str, Any]:
    patch_abs = os.path.abspath(patch_path)
    out_abs = os.path.abspath(out_patch_path)
    report: Dict[str, Any] = {
        "clean": False,
        "conflicts": [],
        "modified_count": 0,
        "old_commit": old_commit,
        "new_commit": new_commit,
        "patch": patch_abs,
        "out_patch": out_abs,
        "repo_url": os.path.abspath(local_tg_dir) if local_tg_dir else repo_url,
    }

    if not os.path.isfile(patch_abs):
        report["error"] = f"Patch file not found: {patch_abs}"
        _write_json_report(report_json, report)
        return report

    def _run_in_dir(wd: str) -> Dict[str, Any]:
        _fetch_commits(wd, repo_url, old_commit, new_commit, local_tg_dir)

        co_old = _run_git(wd, ["checkout", "--detach", old_commit])
        if co_old.returncode != 0:
            report["error"] = f"Failed to checkout old_commit {old_commit}: {_decode(co_old.stderr).strip()}"
            return report

        apply_res = _run_git(wd, ["apply", "--ignore-whitespace", patch_abs])
        if apply_res.returncode != 0:
            report["base_apply_failed"] = True
            report["error"] = f"Failed to apply base patch on {old_commit}: {_decode(apply_res.stderr).strip()}"
            return report

        _run_git(wd, ["add", "-A"], check=True)
        status_delta = _run_git(wd, ["status", "--porcelain"], check=True)
        if not status_delta.stdout.strip():
            # Empty patch delta: emit empty LF patch cleanly.
            Path(out_abs).parent.mkdir(parents=True, exist_ok=True)
            Path(out_abs).write_bytes(b"")
            report["clean"] = True
            report["modified_count"] = 0
            report["empty_delta"] = True
            return report

        _run_git(wd, ["commit", "-q", "-m", f"colgram delta on {old_commit[:12]}"], check=True)
        delta_sha = _decode(_run_git(wd, ["rev-parse", "HEAD"], check=True).stdout).strip()
        report["delta_commit"] = delta_sha

        co_new = _run_git(wd, ["checkout", "--detach", new_commit])
        if co_new.returncode != 0:
            report["error"] = f"Failed to checkout new_commit {new_commit}: {_decode(co_new.stderr).strip()}"
            return report

        cp_res = _run_git(wd, ["cherry-pick", "--strategy=ort", delta_sha])
        if cp_res.returncode == 0:
            names_proc = _run_git(wd, ["diff", "--name-only", new_commit, "HEAD"], check=True)
            modified_files = [ln.strip() for ln in _decode(names_proc.stdout).splitlines() if ln.strip()]
            diff_proc = _run_git(wd, ["diff", new_commit, "HEAD"], check=True)
            lf_diff = _normalize_lf(diff_proc.stdout)
            if b"\r" in lf_diff:
                report["error"] = "Rebased patch still contained CR bytes after normalization"
                return report
            diff_text = _decode(lf_diff)
            if _has_conflict_markers(diff_text):
                report["error"] = "Conflict markers detected in rebased patch output"
                report["has_conflict_markers"] = True
                return report
            Path(out_abs).parent.mkdir(parents=True, exist_ok=True)
            Path(out_abs).write_bytes(lf_diff)
            report["clean"] = True
            report["conflicts"] = []
            report["modified_count"] = len(modified_files)
            report["out_patch_bytes"] = len(lf_diff)
            report["has_conflict_markers"] = False
            return report

        conflicts, modified_count = _parse_conflicts(wd)
        report["clean"] = False
        report["conflicts"] = conflicts
        report["modified_count"] = modified_count
        report["cherry_pick_rc"] = cp_res.returncode
        report["stderr"] = _decode(cp_res.stderr).strip()[:2000]
        if save_conflict_diff:
            conflict_diff = _normalize_lf(_run_git(wd, ["diff"]).stdout)
            Path(save_conflict_diff).parent.mkdir(parents=True, exist_ok=True)
            Path(save_conflict_diff).write_bytes(conflict_diff)
            report["conflict_diff"] = os.path.abspath(save_conflict_diff)
        _run_git(wd, ["cherry-pick", "--abort"])
        return report

    try:
        if work_dir:
            Path(work_dir).mkdir(parents=True, exist_ok=True)
            _run_in_dir(work_dir)
        else:
            with tempfile.TemporaryDirectory(prefix="colgram-rebase-") as tmp:
                _run_in_dir(tmp)
    except Exception as exc:
        report["clean"] = False
        report["error"] = str(exc)

    _write_json_report(report_json, report)
    return report


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="3-way rebase Colgram consolidated upstream patch with git cherry-pick --strategy=ort."
    )
    parser.add_argument("--old-commit", required=True, help="Pinned upstream commit SHA where --patch applies")
    parser.add_argument("--new-commit", required=True, help="Target upstream commit SHA to rebase onto")
    parser.add_argument("--patch", required=True, help="Path to existing consolidated patch")
    parser.add_argument("--out-patch", required=True, help="Path to write clean LF rebased patch")
    parser.add_argument("--work-dir", default=None, help="Optional working directory (uses temp dir if omitted)")
    parser.add_argument("--report-json", default=None, help="Optional JSON report path (or '-' for stdout)")
    parser.add_argument(
        "--save-conflict-diff",
        default=None,
        help="Optional path to save conflicted working diff when cherry-pick conflicts",
    )
    parser.add_argument("--repo-url", default=DEFAULT_REPO_URL, help="Upstream git URL")
    parser.add_argument("--local-tg-dir", default=None, help="Optional local git repo for offline rebase/tests")
    args = parser.parse_args(argv)

    report = rebase_patch(
        old_commit=args.old_commit,
        new_commit=args.new_commit,
        patch_path=args.patch,
        out_patch_path=args.out_patch,
        work_dir=args.work_dir,
        report_json=args.report_json,
        save_conflict_diff=args.save_conflict_diff,
        repo_url=args.repo_url,
        local_tg_dir=args.local_tg_dir,
    )
    if args.report_json != "-":
        print(json.dumps(report, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
