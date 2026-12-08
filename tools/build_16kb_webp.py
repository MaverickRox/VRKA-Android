#!/usr/bin/env python3
"""
Reproducibly build 16 KB page-size aligned libwebp 1.6.0 shared libraries
(libsharpyuv.so, libwebp.so, libwebpdecoder.so, libwebpdemux.so, libwebpmux.so)
for Android arm64-v8a using Android NDK 27 and CMake, with unversioned SONAMEs
matching youtubedl-android's FFmpeg bundle.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

LIBWEBP_VERSION = "1.6.0"
LIBWEBP_URL = f"https://github.com/webmproject/libwebp/archive/refs/tags/v{LIBWEBP_VERSION}.tar.gz"
LIBWEBP_SHA256 = "93a852c2b3efafee3723efd4636de855b46f9fe1efddd607e1f42f60fc8f2136"
REQUIRED_LIBS = (
    "libsharpyuv.so",
    "libwebpdecoder.so",
    "libwebp.so",
    "libwebpdemux.so",
    "libwebpmux.so",
)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def ensure_source_tarball(cache_dir: Path, provided_tarball: Path | None) -> Path:
    if provided_tarball and provided_tarball.is_file():
        actual = sha256_file(provided_tarball)
        if actual != LIBWEBP_SHA256:
            raise RuntimeError(f"Tarball SHA-256 mismatch: expected {LIBWEBP_SHA256}, got {actual}")
        return provided_tarball

    cache_dir.mkdir(parents=True, exist_ok=True)
    target = cache_dir / f"libwebp-{LIBWEBP_VERSION}.tar.gz"
    if not target.is_file():
        print(f"Downloading {LIBWEBP_URL} -> {target}")
        req = urllib.request.Request(LIBWEBP_URL, headers={"User-Agent": "VRKA-16KB-Builder"})
        with urllib.request.urlopen(req, timeout=60) as resp, target.open("wb") as out:
            shutil.copyfileobj(resp, out)
    actual = sha256_file(target)
    if actual != LIBWEBP_SHA256:
        raise RuntimeError(f"Downloaded tarball SHA-256 mismatch: expected {LIBWEBP_SHA256}, got {actual}")
    return target


def find_sdk_tools(ndk_dir: Path | None, cmake_bin: Path | None, ninja_bin: Path | None) -> tuple[Path, Path, Path, Path]:
    sdk_env = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk_env:
        raise RuntimeError("Could not locate Android SDK; set ANDROID_HOME or ANDROID_SDK_ROOT")
    sdk_root = Path(sdk_env)
    if ndk_dir is None:
        preferred_ndk = sdk_root / "ndk" / "27.0.12077973"
        if preferred_ndk.is_dir():
            ndk_dir = preferred_ndk
        else:
            candidates = sorted((sdk_root / "ndk").glob("*"), reverse=True)
            ndk_dir = next((c for c in candidates if (c / "build" / "cmake" / "android.toolchain.cmake").is_file()), None)
    if ndk_dir is None or not ndk_dir.is_dir():
        raise RuntimeError("Could not locate Android NDK 27+; set --ndk-dir or ANDROID_HOME")

    if cmake_bin is None:
        cmake_bin = sdk_root / "cmake" / "3.22.1" / "bin" / ("cmake.exe" if os.name == "nt" else "cmake")
        if not cmake_bin.is_file():
            found = shutil.which("cmake")
            if not found:
                raise RuntimeError("Could not locate CMake")
            cmake_bin = Path(found)

    if ninja_bin is None:
        ninja_bin = cmake_bin.parent / ("ninja.exe" if os.name == "nt" else "ninja")
        if not ninja_bin.is_file():
            found = shutil.which("ninja")
            if not found:
                raise RuntimeError("Could not locate Ninja")
            ninja_bin = Path(found)

    host_tag = "windows-x86_64" if os.name == "nt" else "linux-x86_64"
    strip_bin = ndk_dir / "toolchains" / "llvm" / "prebuilt" / host_tag / "bin" / (
        "llvm-strip.exe" if os.name == "nt" else "llvm-strip"
    )
    if not strip_bin.is_file():
        raise RuntimeError(f"Could not locate llvm-strip at {strip_bin}")

    return ndk_dir, cmake_bin, ninja_bin, strip_bin


def build_libwebp(
    tarball: Path,
    output_dir: Path,
    ndk_dir: Path,
    cmake_bin: Path,
    ninja_bin: Path,
    strip_bin: Path,
) -> dict[str, str]:
    with tempfile.TemporaryDirectory(prefix="vrka_libwebp_") as tmp_str:
        tmp = Path(tmp_str)
        src_parent = tmp / "src"
        src_parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(tarball, "r:gz") as tf:
            tf.extractall(src_parent, filter="data")

        upstream_dir = src_parent / f"libwebp-{LIBWEBP_VERSION}"
        if not upstream_dir.is_dir():
            raise RuntimeError(f"Expected {upstream_dir} after extracting tarball")

        # Thin CMake wrapper that configures upstream libwebp 1.6.0 with unversioned Android SONAMEs.
        wrapper_dir = tmp / "wrapper"
        wrapper_dir.mkdir(parents=True, exist_ok=True)
        (wrapper_dir / "CMakeLists.txt").write_text(
            f"""cmake_minimum_required(VERSION 3.17)
project(vrka_libwebp_16kb C)
add_subdirectory("{upstream_dir.as_posix()}" libwebp_upstream)
foreach(_t sharpyuv webp webpdecoder webpdemux libwebpmux)
  if(TARGET ${{_t}})
    set_target_properties(${{_t}} PROPERTIES VERSION "" SOVERSION "" NO_SONAME OFF)
  endif()
endforeach()
""",
            encoding="utf-8",
        )

        build_dir = tmp / "build"
        toolchain_file = ndk_dir / "build" / "cmake" / "android.toolchain.cmake"
        configure_cmd = [
            str(cmake_bin),
            "-S", str(wrapper_dir),
            "-B", str(build_dir),
            "-G", "Ninja",
            f"-DCMAKE_MAKE_PROGRAM={ninja_bin.as_posix()}",
            f"-DCMAKE_TOOLCHAIN_FILE={toolchain_file.as_posix()}",
            "-DANDROID_ABI=arm64-v8a",
            "-DANDROID_PLATFORM=android-26",
            "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
            "-DCMAKE_BUILD_TYPE=Release",
            "-DBUILD_SHARED_LIBS=ON",
            "-DWEBP_LINK_STATIC=OFF",
            "-DWEBP_USE_THREAD=ON",
            "-DWEBP_BUILD_LIBWEBPMUX=ON",
            "-DWEBP_BUILD_ANIM_UTILS=OFF",
            "-DWEBP_BUILD_CWEBP=OFF",
            "-DWEBP_BUILD_DWEBP=OFF",
            "-DWEBP_BUILD_GIF2WEBP=OFF",
            "-DWEBP_BUILD_IMG2WEBP=OFF",
            "-DWEBP_BUILD_VWEBP=OFF",
            "-DWEBP_BUILD_WEBPINFO=OFF",
            "-DWEBP_BUILD_WEBPMUX=OFF",
            "-DWEBP_BUILD_EXTRAS=OFF",
            "-DWEBP_BUILD_FUZZTEST=OFF",
            "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384 -Wl,--build-id=sha1",
        ]
        subprocess.run(configure_cmd, check=True)
        subprocess.run(
            [str(cmake_bin), "--build", str(build_dir), "--target", "sharpyuv", "webpdecoder", "webp", "webpdemux", "libwebpmux", "-j", "4"],
            check=True,
        )

        output_dir.mkdir(parents=True, exist_ok=True)
        built_upstream = build_dir / "libwebp_upstream"
        hashes: dict[str, str] = {}
        for lib_name in REQUIRED_LIBS:
            src_so = built_upstream / lib_name
            if not src_so.is_file():
                raise RuntimeError(f"Expected built library missing: {src_so}")
            dst_so = output_dir / lib_name
            shutil.copy2(src_so, dst_so)
            subprocess.run([str(strip_bin), "--strip-unneeded", str(dst_so)], check=True)
            hashes[lib_name] = sha256_file(dst_so)
            print(f"Built {dst_so.name}: {dst_so.stat().st_size} bytes, sha256={hashes[lib_name]}")
        return hashes


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tarball", type=Path, default=None, help="Optional local path to libwebp-1.6.0.tar.gz")
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=repo_root / "app" / "third-party" / "libwebp-1.6.0-16kb" / "arm64-v8a",
    )
    parser.add_argument("--ndk-dir", type=Path, default=None)
    parser.add_argument("--cmake", type=Path, default=None)
    parser.add_argument("--ninja", type=Path, default=None)
    args = parser.parse_args()

    cache_dir = repo_root / "build" / "native-cache"
    tarball = ensure_source_tarball(cache_dir, args.tarball)
    ndk_dir, cmake_bin, ninja_bin, strip_bin = find_sdk_tools(args.ndk_dir, args.cmake, args.ninja)
    build_libwebp(tarball, args.output_dir, ndk_dir, cmake_bin, ninja_bin, strip_bin)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
