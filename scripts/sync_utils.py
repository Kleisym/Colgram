#!/usr/bin/env python3
"""Content- and mtime-preserving file synchronization helpers for Colgram build scripts."""

from __future__ import annotations

import hashlib
import os
from pathlib import Path
import shutil
from typing import Iterable


_CHUNK_SIZE = 262_144
_FAST_STAT_THRESHOLD_BYTES = 1_048_576


def file_sha256(path: str | os.PathLike[str], chunk_size: int = 1_048_576) -> str:
    """Return the lowercase SHA-256 hex digest for a file."""
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        while True:
            chunk = fh.read(chunk_size)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest().lower()


def _files_bytes_equal(src: Path, dst: Path) -> bool:
    with src.open("rb") as fs, dst.open("rb") as fd:
        while True:
            b1 = fs.read(_CHUNK_SIZE)
            b2 = fd.read(_CHUNK_SIZE)
            if b1 != b2:
                return False
            if not b1:
                return True


def sync_file_if_changed(
    src: str | os.PathLike[str],
    dst: str | os.PathLike[str],
    *,
    preserve_mtime: bool = True,
) -> bool:
    """Copy *src* to *dst* only if missing or content differs; return True if written."""
    src_p = Path(src)
    dst_p = Path(dst)
    src_stat = src_p.stat()

    if dst_p.is_symlink():
        dst_p.unlink()
    elif dst_p.is_dir():
        shutil.rmtree(dst_p)
    elif dst_p.is_file():
        dst_stat = dst_p.stat()
        if src_stat.st_size == dst_stat.st_size:
            if (
                src_stat.st_size > _FAST_STAT_THRESHOLD_BYTES
                and src_stat.st_mtime_ns == dst_stat.st_mtime_ns
            ):
                return False
            if _files_bytes_equal(src_p, dst_p):
                return False

    dst_p.parent.mkdir(parents=True, exist_ok=True)
    if preserve_mtime:
        shutil.copy2(src_p, dst_p)
    else:
        shutil.copyfile(src_p, dst_p)
    return True


def write_text_if_changed(
    path: str | os.PathLike[str],
    content: str,
    encoding: str = "utf-8",
    newline: str | None = None,
) -> bool:
    """Write *content* to *path* only when bytes change, preserving mtime on no-op."""
    dst_p = Path(path)
    exists = dst_p.is_file() and not dst_p.is_symlink()
    existing_bytes = dst_p.read_bytes() if exists else None

    if newline == "":
        target_bytes = content.encode(encoding)
    elif newline is not None:
        normalized = content.replace("\r\n", "\n")
        if newline != "\n":
            normalized = normalized.replace("\n", newline)
        target_bytes = normalized.encode(encoding)
    else:
        normalized = content.replace("\r\n", "\n")
        if existing_bytes is not None:
            eol = "\r\n" if b"\r\n" in existing_bytes else "\n"
        else:
            eol = os.linesep
        if eol != "\n":
            normalized = normalized.replace("\n", eol)
        target_bytes = normalized.encode(encoding)

    if existing_bytes is not None and existing_bytes == target_bytes:
        return False

    if dst_p.is_symlink():
        dst_p.unlink()
    elif dst_p.is_dir():
        shutil.rmtree(dst_p)

    dst_p.parent.mkdir(parents=True, exist_ok=True)
    dst_p.write_bytes(target_bytes)
    return True


def sync_tree_if_changed(
    src_dir: str | os.PathLike[str],
    dst_dir: str | os.PathLike[str],
    *,
    ignore_names: Iterable[str] = (),
    ignore_suffixes: tuple[str, ...] = (".pyc",),
    prune: bool = True,
    preserve_mtime: bool = True,
) -> tuple[int, int]:
    """Recursively mirror *src_dir* to *dst_dir* without touching unchanged files.

    Returns (copied_count, removed_count).
    """
    ignored = set(ignore_names)
    copied = 0
    removed = 0

    def _sync(cur_src: Path, cur_dst: Path) -> None:
        nonlocal copied, removed
        cur_dst.mkdir(parents=True, exist_ok=True)
        src_entries = {e.name: e for e in os.scandir(cur_src) if e.name not in ignored}

        if prune:
            for entry in os.scandir(cur_dst):
                if entry.name in ignored or entry.name in src_entries:
                    continue
                stale = Path(entry.path)
                if entry.is_dir(follow_symlinks=False):
                    shutil.rmtree(stale)
                else:
                    stale.unlink()
                removed += 1

        for name in sorted(src_entries):
            s_entry = src_entries[name]
            s_path = Path(s_entry.path)
            d_path = cur_dst / name
            if s_entry.is_dir(follow_symlinks=False):
                if d_path.is_symlink() or (d_path.exists() and not d_path.is_dir()):
                    d_path.unlink()
                _sync(s_path, d_path)
            else:
                if ignore_suffixes and name.endswith(ignore_suffixes):
                    continue
                if sync_file_if_changed(s_path, d_path, preserve_mtime=preserve_mtime):
                    copied += 1

    _sync(Path(src_dir), Path(dst_dir))
    return copied, removed
