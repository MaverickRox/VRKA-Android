#!/usr/bin/env python3
"""Deterministically repackage the 5 rebuilt 16 KB WebP shared libraries into libffmpeg.zip.so.

Preserves all other entries (including Unix symlinks and permissions) bit-for-bit,
and asserts that the resulting archive length differs from the unmodified v5.2.0 archive
so com.yausername.ffmpeg.FFmpeg.initFFmpeg automatically refreshes stale app-private copies
on upgrade.
"""

from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import stat
import sys
import tempfile
import zipfile

UPSTREAM_UNMODIFIED_ZIP_SIZE = 35624931
TARGET_LIBS = (
    "libsharpyuv.so",
    "libwebp.so",
    "libwebpdecoder.so",
    "libwebpdemux.so",
    "libwebpmux.so",
)


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def repack(zip_path: Path, webp_dir: Path, out_path: Path | None = None) -> tuple[int, str, int]:
    target_out = out_path or zip_path
    replacements: dict[str, bytes] = {}
    for lib_name in TARGET_LIBS:
        lib_path = webp_dir / lib_name
        if not lib_path.is_file():
            raise FileNotFoundError(f"Missing rebuilt 16 KB WebP library: {lib_path}")
        replacements[f"usr/lib/{lib_name}"] = lib_path.read_bytes()

    with zipfile.ZipFile(zip_path, "r") as zin:
        entries = zin.infolist()
        found_targets = {info.filename for info in entries} & set(replacements.keys())
        missing = sorted(set(replacements.keys()) - found_targets)
        if missing:
            raise RuntimeError(f"Archive {zip_path} missing expected WebP entries: {missing}")

        # Skip redundant rewrite if already patched with exact matching bytes.
        already_patched = True
        for entry_name, want_bytes in replacements.items():
            if zin.read(entry_name) != want_bytes:
                already_patched = False
                break
        if already_patched and zip_path.resolve() == target_out.resolve():
            raw = zip_path.read_bytes()
            if len(raw) == UPSTREAM_UNMODIFIED_ZIP_SIZE:
                raise RuntimeError("Repacked libffmpeg.zip.so unexpectedly matches unmodified byte size")
            return len(raw), _sha256(raw), len(entries)

        target_out.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp_name = tempfile.mkstemp(prefix=".libffmpeg.", suffix=".tmp", dir=str(target_out.parent))
        os.close(fd)
        tmp_path = Path(tmp_name)
        try:
            with zipfile.ZipFile(tmp_path, "w") as zout:
                for info in entries:
                    new_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
                    new_info.create_system = info.create_system
                    new_info.create_version = info.create_version
                    new_info.extract_version = info.extract_version
                    new_info.flag_bits = info.flag_bits
                    new_info.volume = info.volume
                    new_info.internal_attr = info.internal_attr
                    new_info.external_attr = info.external_attr
                    new_info.compress_type = info.compress_type

                    if info.filename in replacements:
                        # Regular non-symlink Unix shared object file (0644).
                        new_info.create_system = 3
                        new_info.external_attr = (stat.S_IFREG | 0o644) << 16
                        zout.writestr(new_info, replacements[info.filename], compress_type=zipfile.ZIP_DEFLATED)
                    elif info.is_dir():
                        zout.writestr(new_info, b"")
                    else:
                        zout.writestr(new_info, zin.read(info.filename), compress_type=info.compress_type)

            out_size = tmp_path.stat().st_size
            if out_size == UPSTREAM_UNMODIFIED_ZIP_SIZE:
                raise RuntimeError(
                    f"Repacked {target_out} has same byte length ({out_size}) as unmodified upstream archive; "
                    "FFmpeg.initFFmpeg would skip re-extraction on upgrades."
                )
            out_sha = _sha256(tmp_path.read_bytes())
            if target_out.exists():
                os.chmod(target_out, stat.S_IWRITE | stat.S_IREAD)
            try:
                os.replace(tmp_path, target_out)
            except PermissionError:
                # Windows file watchers / AV scanners can briefly hold a handle or readonly flag.
                os.chmod(target_out, stat.S_IWRITE | stat.S_IREAD)
                shutil.copyfile(tmp_path, target_out)
                tmp_path.unlink(missing_ok=True)
            return out_size, out_sha, len(entries)
        except Exception:
            tmp_path.unlink(missing_ok=True)
            raise


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zip", type=Path, required=True, help="Path to libffmpeg.zip.so")
    parser.add_argument("--webp-dir", type=Path, required=True, help="Directory with rebuilt 16 KB lib*.so files")
    parser.add_argument("--output", type=Path, default=None, help="Optional destination path (defaults to in-place)")
    args = parser.parse_args()

    out_size, out_sha, entry_count = repack(args.zip, args.webp_dir, args.output)
    print(f"Repacked libffmpeg.zip.so: entries={entry_count} bytes={out_size} sha256={out_sha}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
