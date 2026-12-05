#!/usr/bin/env python3
"""Stream-align stored GGUF assets inside an Android APK to 4096-byte page boundaries
while preserving 16 KiB (.so) and 4-byte (other stored entries) zipalign invariants.

Usage:
    python3 scripts/align_gguf_apk.py <apk_path> [output_apk_path]
    python3 scripts/align_gguf_apk.py --check <apk_path>
"""

from __future__ import annotations

import argparse
import os
import struct
import sys
from dataclasses import dataclass
from typing import List, Optional, Tuple

EOCD_SIG = b"PK\x05\x06"
CD_SIG = b"PK\x01\x02"
LFH_SIG = b"PK\x03\x04"
ZIPALIGN_PAD_EXTRA_ID = 0xD935
CHUNK_BYTES = 4 * 1024 * 1024

GGUF_ALIGN_BYTES = 4096
SO_ALIGN_BYTES = 16384
DEFAULT_STORED_ALIGN_BYTES = 4


@dataclass
class CdEntry:
    cd_index: int
    raw_cd: bytearray
    old_lfh_offset: int
    compress_method: int
    compressed_size: int
    uncompressed_size: int
    filename: str
    new_lfh_offset: int = 0
    new_data_offset: int = 0


def _find_eocd(fin) -> Tuple[int, int, int, int, int, int, bytes]:
    fin.seek(0, os.SEEK_END)
    file_size = fin.tell()
    tail_len = min(file_size, 65535 + 22)
    tail_start = file_size - tail_len
    fin.seek(tail_start, os.SEEK_SET)
    tail = fin.read(tail_len)
    idx = tail.rfind(EOCD_SIG)
    while idx != -1:
        if idx + 22 <= len(tail):
            comment_len = struct.unpack_from("<H", tail, idx + 20)[0]
            if idx + 22 + comment_len == len(tail):
                (
                    sig,
                    disk_no,
                    cd_disk,
                    entries_disk,
                    total_entries,
                    cd_size,
                    cd_offset,
                    c_len,
                ) = struct.unpack_from("<4sHHHHIIH", tail, idx)
                if sig == EOCD_SIG:
                    if (
                        disk_no != 0
                        or cd_disk != 0
                        or entries_disk != total_entries
                        or total_entries == 0xFFFF
                        or cd_size == 0xFFFFFFFF
                        or cd_offset == 0xFFFFFFFF
                    ):
                        raise ValueError("ZIP64 / multi-disk APKs are not supported by align_gguf_apk.py")
                    comment = tail[idx + 22 :]
                    return (
                        tail_start + idx,
                        total_entries,
                        cd_size,
                        cd_offset,
                        file_size,
                        comment_len,
                        comment,
                    )
        idx = tail.rfind(EOCD_SIG, 0, idx)
    raise ValueError("End of Central Directory (PK\\x05\\x06) not found")


def _read_cd_entries(fin, cd_offset: int, cd_size: int, total_entries: int) -> List[CdEntry]:
    fin.seek(cd_offset, os.SEEK_SET)
    cd_blob = fin.read(cd_size)
    if len(cd_blob) != cd_size:
        raise ValueError("Truncated Central Directory")
    pos = 0
    entries: List[CdEntry] = []
    for i in range(total_entries):
        if pos + 46 > len(cd_blob) or cd_blob[pos : pos + 4] != CD_SIG:
            raise ValueError(f"Invalid Central Directory header at entry {i}")
        (
            _sig,
            _ver_made,
            _ver_need,
            _flags,
            compress_method,
            _mtime,
            _mdate,
            _crc32,
            compressed_size,
            uncompressed_size,
            fname_len,
            extra_len,
            comment_len,
            _disk_start,
            _int_attr,
            _ext_attr,
            old_lfh_offset,
        ) = struct.unpack_from("<4sHHHHHHIIIHHHHHII", cd_blob, pos)
        total_len = 46 + fname_len + extra_len + comment_len
        if pos + total_len > len(cd_blob):
            raise ValueError(f"Truncated Central Directory entry {i}")
        if (
            old_lfh_offset == 0xFFFFFFFF
            or compressed_size == 0xFFFFFFFF
            or uncompressed_size == 0xFFFFFFFF
        ):
            raise ValueError(f"ZIP64 entry offsets not supported (entry {i})")
        fname_bytes = cd_blob[pos + 46 : pos + 46 + fname_len]
        fname = fname_bytes.decode("utf-8", errors="replace").replace("\\", "/")
        entries.append(
            CdEntry(
                cd_index=i,
                raw_cd=bytearray(cd_blob[pos : pos + total_len]),
                old_lfh_offset=old_lfh_offset,
                compress_method=compress_method,
                compressed_size=compressed_size,
                uncompressed_size=uncompressed_size,
                filename=fname,
            )
        )
        pos += total_len
    return entries


def _target_align_for(filename: str, compress_method: int, gguf_align: int) -> int:
    if compress_method != 0:
        return 1
    lower = filename.lower()
    if lower.endswith(".so"):
        return SO_ALIGN_BYTES
    if lower.startswith("assets/koliti/") and lower.endswith(".gguf"):
        return gguf_align
    return DEFAULT_STORED_ALIGN_BYTES


def _strip_existing_pad_extra(extra: bytes) -> bytes:
    """Strip prior ZIPALIGN_PAD_EXTRA_ID TLV blocks if extra cleanly parses as TLVs."""
    pos = 0
    kept = bytearray()
    n = len(extra)
    while pos < n:
        if pos + 4 > n:
            # External raw zero padding (no TLV headers); keep untouched so non-TLV data stays safe
            return extra
        tag, dlen = struct.unpack_from("<HH", extra, pos)
        if pos + 4 + dlen > n:
            return extra
        if tag != ZIPALIGN_PAD_EXTRA_ID:
            kept.extend(extra[pos : pos + 4 + dlen])
        pos += 4 + dlen
    return bytes(kept)


def _pad_extra_for_alignment(base_extra: bytes, header_plus_name_offset: int, align: int) -> bytes:
    if align <= 1:
        return base_extra
    unaligned_data_offset = header_plus_name_offset + len(base_extra)
    rem = unaligned_data_offset % align
    if rem == 0:
        return base_extra
    needed = align - rem
    if needed < 4:
        # Step one extra alignment stride so the TLV header (4 bytes) fits strictly inside needed bytes.
        needed += align
    pad_payload_len = needed - 4
    if len(base_extra) + needed > 0xFFFF:
        # Rare edge case if base_extra already huge; strip cannot recover beyond 65535.
        raise ValueError(f"LFH extra field overflow ({len(base_extra) + needed} bytes)")
    tlv = struct.pack("<HH", ZIPALIGN_PAD_EXTRA_ID, pad_payload_len) + (b"\x00" * pad_payload_len)
    return base_extra + tlv


def _copy_exact(fin, fout, total_bytes: int) -> None:
    remaining = total_bytes
    while remaining > 0:
        chunk = fin.read(min(CHUNK_BYTES, remaining))
        if not chunk:
            raise ValueError(f"Unexpected EOF while copying {remaining} payload bytes")
        fout.write(chunk)
        remaining -= len(chunk)


def verify_apk_alignment(apk_path: str, gguf_align: int = GGUF_ALIGN_BYTES) -> Tuple[int, int, int]:
    """Verify every stored entry in apk_path matches .so=16KiB, assets/koliti/*.gguf=gguf_align, other=4B.
    Returns (gguf_count, so_count, other_stored_count)."""
    gguf_count = 0
    so_count = 0
    other_stored = 0
    with open(apk_path, "rb") as fin:
        _eocd_off, total_entries, cd_size, cd_offset, _fs, _clen, _comment = _find_eocd(fin)
        entries = _read_cd_entries(fin, cd_offset, cd_size, total_entries)
        for entry in entries:
            if entry.compress_method != 0:
                continue
            fin.seek(entry.old_lfh_offset, os.SEEK_SET)
            lfh = fin.read(30)
            if len(lfh) != 30 or lfh[:4] != LFH_SIG:
                raise ValueError(f"Invalid LFH signature for {entry.filename}")
            fname_len, extra_len = struct.unpack_from("<HH", lfh, 26)
            data_offset = entry.old_lfh_offset + 30 + fname_len + extra_len
            req_align = _target_align_for(entry.filename, entry.compress_method, gguf_align)
            if data_offset % req_align != 0:
                raise AssertionError(
                    f"Misaligned stored entry {entry.filename}: offset={data_offset} (mod {req_align} = {data_offset % req_align})"
                )
            lower = entry.filename.lower()
            if lower.endswith(".so"):
                so_count += 1
            elif lower.startswith("assets/koliti/") and lower.endswith(".gguf"):
                gguf_count += 1
            else:
                other_stored += 1
    return gguf_count, so_count, other_stored


def align_apk(input_path: str, output_path: Optional[str] = None, gguf_align: int = GGUF_ALIGN_BYTES) -> Tuple[int, int]:
    """Stream-align stored entries and write output_path (or atomically replace input_path).
    Returns (gguf_entries_aligned, total_entries)."""
    if gguf_align <= 0 or (gguf_align & (gguf_align - 1)) != 0:
        raise ValueError(f"gguf_align must be a power of 2, got {gguf_align}")
    in_place = output_path is None or os.path.abspath(output_path) == os.path.abspath(input_path)
    target_out = f"{input_path}.align_tmp" if in_place else output_path
    assert target_out is not None
    os.makedirs(os.path.dirname(os.path.abspath(target_out)), exist_ok=True)

    gguf_aligned = 0
    try:
        with open(input_path, "rb") as fin:
            _eocd_off, total_entries, cd_size, cd_offset, _fs, _clen, eocd_comment = _find_eocd(fin)
            entries = _read_cd_entries(fin, cd_offset, cd_size, total_entries)
            entries_sorted = sorted(entries, key=lambda e: e.old_lfh_offset)

            # Validate non-overlapping monotonically increasing local file headers
            for idx in range(1, len(entries_sorted)):
                if entries_sorted[idx].old_lfh_offset <= entries_sorted[idx - 1].old_lfh_offset:
                    raise ValueError("Duplicate or out-of-order local header offset")
            if entries_sorted and entries_sorted[-1].old_lfh_offset >= cd_offset:
                raise ValueError("Local header offset overlaps Central Directory")

            with open(target_out, "wb") as fout:
                if entries_sorted and entries_sorted[0].old_lfh_offset > 0:
                    fin.seek(0, os.SEEK_SET)
                    _copy_exact(fin, fout, entries_sorted[0].old_lfh_offset)

                for idx, entry in enumerate(entries_sorted):
                    old_end = (
                        entries_sorted[idx + 1].old_lfh_offset
                        if idx + 1 < len(entries_sorted)
                        else cd_offset
                    )
                    fin.seek(entry.old_lfh_offset, os.SEEK_SET)
                    lfh_raw = bytearray(fin.read(30))
                    if len(lfh_raw) != 30 or lfh_raw[:4] != LFH_SIG:
                        raise ValueError(f"Invalid LFH at {entry.old_lfh_offset} for {entry.filename}")
                    lfh_fname_len, lfh_extra_len = struct.unpack_from("<HH", lfh_raw, 26)
                    lfh_fname = fin.read(lfh_fname_len)
                    lfh_extra = fin.read(lfh_extra_len)
                    if len(lfh_fname) != lfh_fname_len or len(lfh_extra) != lfh_extra_len:
                        raise ValueError(f"Truncated LFH metadata for {entry.filename}")

                    old_data_start = entry.old_lfh_offset + 30 + lfh_fname_len + lfh_extra_len
                    payload_and_dd_len = old_end - old_data_start
                    if payload_and_dd_len < 0:
                        raise ValueError(f"Negative payload length for {entry.filename}")

                    new_lfh_offset = fout.tell()
                    entry.new_lfh_offset = new_lfh_offset
                    align = _target_align_for(entry.filename, entry.compress_method, gguf_align)

                    base_extra = _strip_existing_pad_extra(lfh_extra) if align > 1 else lfh_extra
                    header_end_no_extra = new_lfh_offset + 30 + lfh_fname_len
                    new_extra = _pad_extra_for_alignment(base_extra, header_end_no_extra, align)
                    struct.pack_into("<H", lfh_raw, 28, len(new_extra))

                    fout.write(lfh_raw)
                    fout.write(lfh_fname)
                    fout.write(new_extra)
                    entry.new_data_offset = fout.tell()

                    if entry.compress_method == 0 and (entry.new_data_offset % align != 0):
                        raise AssertionError(
                            f"Alignment math bug for {entry.filename}: {entry.new_data_offset} % {align} != 0"
                        )
                    if (
                        entry.compress_method == 0
                        and entry.filename.lower().startswith("assets/koliti/")
                        and entry.filename.lower().endswith(".gguf")
                    ):
                        gguf_aligned += 1

                    # Patch Central Directory relative offset of local header (at byte offset 42)
                    if new_lfh_offset >= 0xFFFFFFFF:
                        raise ValueError("Aligned APK exceeds 4 GiB ZIP32 limit")
                    struct.pack_into("<I", entry.raw_cd, 42, new_lfh_offset)

                    _copy_exact(fin, fout, payload_and_dd_len)

                new_cd_offset = fout.tell()
                if new_cd_offset >= 0xFFFFFFFF:
                    raise ValueError("Aligned Central Directory offset exceeds 4 GiB ZIP32 limit")

                new_cd_size = 0
                for entry in entries:
                    fout.write(entry.raw_cd)
                    new_cd_size += len(entry.raw_cd)

                eocd = struct.pack(
                    "<4sHHHHIIH",
                    EOCD_SIG,
                    0,
                    0,
                    len(entries),
                    len(entries),
                    new_cd_size,
                    new_cd_offset,
                    len(eocd_comment),
                )
                fout.write(eocd)
                if eocd_comment:
                    fout.write(eocd_comment)
    except Exception:
        if os.path.exists(target_out):
            try:
                os.remove(target_out)
            except OSError:
                pass
        raise

    if in_place:
        os.replace(target_out, input_path)
    return gguf_aligned, len(entries)


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Align stored assets/koliti/*.gguf to 4096B inside APKs.")
    parser.add_argument("apk", help="Input APK path")
    parser.add_argument("output", nargs="?", help="Optional output APK path (defaults to atomic in-place replace)")
    parser.add_argument("--align", type=int, default=GGUF_ALIGN_BYTES, help="GGUF page alignment in bytes (default: 4096)")
    parser.add_argument("--check", action="store_true", help="Verify alignment only without rewriting")
    args = parser.parse_args(argv)

    if args.check:
        gguf_c, so_c, other_c = verify_apk_alignment(args.apk, args.align)
        print(f"APK GGUF ALIGN CHECK: PASS (gguf@{args.align}B={gguf_c}, so@16KiB={so_c}, other@4B={other_c})")
        return 0

    gguf_c, total = align_apk(args.apk, args.output, args.align)
    verify_target = args.output if args.output else args.apk
    v_gguf, v_so, v_other = verify_apk_alignment(verify_target, args.align)
    print(f"APK GGUF ALIGN: PASS (aligned_gguf={gguf_c}/{v_gguf}@{args.align}B, so@16KiB={v_so}, other@4B={v_other}, entries={total})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
