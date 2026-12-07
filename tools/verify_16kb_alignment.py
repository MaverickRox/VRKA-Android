#!/usr/bin/env python3
"""Recursively verify 16 KB ELF page alignment inside Android APKs, AABs, and nested zip.so archives.

Checks every ELF object across top-level native libs (lib/<abi>/*.so or base/lib/<abi>/*.so)
and nested ZIP archives (libffmpeg.zip.so, libpython.zip.so):
1. Every PT_LOAD program header has Align >= 0x4000 (16384).
2. Every PT_LOAD segment satisfies (Offset % 0x4000) == (VirtAddr % 0x4000).
Optionally runs `zipalign -c -P 16 4` on APK inputs.
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import io
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile

PAGE_SIZE_16K = 0x4000
ELF_MAGIC = b"\x7fELF"


def _find_tool(explicit: str | None, pattern_parts: list[str], exe_name: str) -> Path:
    if explicit:
        p = Path(explicit)
        if p.is_file():
            return p
        raise FileNotFoundError(f"Tool not found: {p}")

    which = shutil.which(exe_name)
    if which:
        return Path(which)

    roots = [
        os.environ.get("ANDROID_NDK_ROOT"),
        os.environ.get("ANDROID_NDK_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        os.environ.get("ANDROID_HOME"),
        r"F:\Android\Sdk",
    ]
    for root in roots:
        if not root:
            continue
        pattern = os.path.join(root, *pattern_parts)
        matches = sorted(glob.glob(pattern))
        if matches:
            return Path(matches[-1])
    raise FileNotFoundError(f"Could not locate {exe_name}; set ANDROID_SDK_ROOT or pass explicit flag")


def _find_readelf(explicit: str | None) -> Path:
    ext = ".exe" if os.name == "nt" else ""
    try:
        return _find_tool(explicit, ["toolchains", "llvm", "prebuilt", "*", "bin", f"llvm-readelf{ext}"], f"llvm-readelf{ext}")
    except FileNotFoundError:
        return _find_tool(explicit, ["ndk", "*", "toolchains", "llvm", "prebuilt", "*", "bin", f"llvm-readelf{ext}"], f"llvm-readelf{ext}")


def _find_zipalign(explicit: str | None) -> Path | None:
    ext = ".exe" if os.name == "nt" else ""
    try:
        return _find_tool(explicit, ["build-tools", "*", f"zipalign{ext}"], f"zipalign{ext}")
    except FileNotFoundError:
        return None


def _check_elf_bytes(readelf: Path, tmp_dir: Path, label: str, data: bytes) -> tuple[bool, list[str]]:
    tmp_file = tmp_dir / "probe.elf"
    tmp_file.write_bytes(data)
    out = subprocess.check_output([str(readelf), "-l", str(tmp_file)], text=True, stderr=subprocess.STDOUT)
    loads = [line.strip() for line in out.splitlines() if line.strip().startswith("LOAD")]
    if not loads:
        return False, [f"{label}: no PT_LOAD segments found"]
    errors: list[str] = []
    for idx, line in enumerate(loads):
        parts = line.split()
        # LOAD Offset VirtAddr PhysAddr FileSiz MemSiz Flg Align
        offset = int(parts[1], 16)
        vaddr = int(parts[2], 16)
        align = int(parts[-1], 16)
        if align < PAGE_SIZE_16K:
            errors.append(f"{label} LOAD[{idx}]: p_align={hex(align)} < 0x4000")
        if (offset % PAGE_SIZE_16K) != (vaddr % PAGE_SIZE_16K):
            errors.append(f"{label} LOAD[{idx}]: offset%16K ({hex(offset % PAGE_SIZE_16K)}) != vaddr%16K ({hex(vaddr % PAGE_SIZE_16K)})")
    return len(errors) == 0, errors


def _audit_zip_container(readelf: Path, tmp_dir: Path, archive_path: Path) -> tuple[int, int, list[str], dict[str, str]]:
    total_elves = 0
    nested_elves = 0
    failures: list[str] = []
    top_hashes: dict[str, str] = {}

    with zipfile.ZipFile(archive_path, "r") as zf:
        for info in zf.infolist():
            name = info.filename
            is_native_so = (name.startswith("lib/") or name.startswith("base/lib/")) and name.endswith(".so")
            if not is_native_so or info.is_dir():
                continue
            payload = zf.read(name)
            top_hashes[name] = f"{len(payload)}:{hashlib.sha256(payload).hexdigest()}"
            if payload[:4] == ELF_MAGIC:
                total_elves += 1
                ok, errs = _check_elf_bytes(readelf, tmp_dir, name, payload)
                if not ok:
                    failures.extend(errs)
            elif payload[:4] == b"PK\x03\x04":
                with zipfile.ZipFile(io.BytesIO(payload), "r") as nzf:
                    for ninfo in nzf.infolist():
                        if ninfo.is_dir():
                            continue
                        # Skip Unix symlinks (external_attr high nibble 0120000) to avoid misreading link target strings as binaries.
                        mode = (ninfo.external_attr >> 16) & 0o170000
                        if mode == stat.S_IFLNK:
                            continue
                        ndata = nzf.read(ninfo.filename)
                        if ndata[:4] == ELF_MAGIC:
                            nested_elves += 1
                            total_elves += 1
                            ok, errs = _check_elf_bytes(readelf, tmp_dir, f"{name}!/{ninfo.filename}", ndata)
                            if not ok:
                                failures.extend(errs)
    return total_elves, nested_elves, failures, top_hashes


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifacts", nargs="+", type=Path, help="APK or AAB files to verify")
    parser.add_argument("--readelf", default=None, help="Path to llvm-readelf")
    parser.add_argument("--zipalign", default=None, help="Path to zipalign")
    parser.add_argument("--no-zipalign", action="store_true", help="Skip APK zipalign -c -P 16 verification")
    args = parser.parse_args()

    readelf = _find_readelf(args.readelf)
    zipalign = None if args.no_zipalign else _find_zipalign(args.zipalign)
    overall_ok = True

    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp)
        for artifact in args.artifacts:
            if not artifact.is_file():
                print(f"ERROR: artifact not found: {artifact}", file=sys.stderr)
                overall_ok = False
                continue

            total, nested, failures, top_hashes = _audit_zip_container(readelf, tmp_dir, artifact)
            print(f"=== {artifact} ===")
            print(f"  ELF objects verified: {total} (top-level={total - nested}, nested={nested}), failures={len(failures)}")
            for k in sorted(top_hashes):
                if k.endswith("libffmpeg.zip.so") or k.endswith("libffmpeg.so") or k.endswith("libffprobe.so"):
                    size_s, digest = top_hashes[k].split(":", 1)
                    print(f"  {k}: bytes={size_s} sha256={digest}")

            if total == 0:
                failures.append(f"{artifact}: zero ELF objects found")

            if artifact.suffix.lower() == ".apk" and zipalign is not None:
                res = subprocess.run([str(zipalign), "-c", "-P", "16", "4", str(artifact)], capture_output=True, text=True)
                if res.returncode == 0:
                    print("  zipalign -c -P 16 4: OK")
                else:
                    msg = f"{artifact}: zipalign -c -P 16 4 failed (exit={res.returncode}): {res.stdout} {res.stderr}"
                    failures.append(msg.strip())

            if failures:
                overall_ok = False
                for err in failures:
                    print(f"  FAIL: {err}", file=sys.stderr)

    return 0 if overall_ok else 1


if __name__ == "__main__":
    sys.exit(main())
