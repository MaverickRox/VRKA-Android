#!/usr/bin/env python3
"""Generate a deterministic CycloneDX 1.5 JSON SBOM from app/gradle.lockfile and docs/native-binaries.json."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path


def parse_lockfile(lockfile_path: Path) -> list[dict]:
    components: list[dict] = []
    seen: set[str] = set()
    for raw_line in lockfile_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("empty="):
            continue
        coord, _, configs = line.partition("=")
        parts = coord.split(":")
        if len(parts) != 3:
            continue
        group, name, version = parts
        purl = f"pkg:maven/{group}/{name}@{version}"
        if purl in seen:
            continue
        seen.add(purl)
        config_list = sorted(c for c in configs.split(",") if c)
        components.append(
            {
                "type": "library",
                "bom-ref": purl,
                "group": group,
                "name": name,
                "version": version,
                "purl": purl,
                "scope": "required"
                if any("releaseRuntimeClasspath" in c or "releaseCompileClasspath" in c for c in config_list)
                else "optional",
            }
        )
    components.sort(key=lambda c: c["bom-ref"])
    return components


def parse_native_inventory(inventory_path: Path) -> list[dict]:
    data = json.loads(inventory_path.read_text(encoding="utf-8"))
    components: list[dict] = []
    for item in data.get("components", []):
        name = item.get("name") or item.get("id") or "native-component"
        version = item.get("version") or item.get("ffmpegVersion") or "unknown"
        bom_ref = f"vrka-native:{name}@{version}"
        entry: dict = {
            "type": "library",
            "bom-ref": bom_ref,
            "name": name,
            "version": str(version),
        }
        sha = item.get("sha256")
        if isinstance(sha, str) and len(sha) == 64:
            entry["hashes"] = [{"alg": "SHA-256", "content": sha}]
        components.append(entry)
    components.sort(key=lambda c: c["bom-ref"])
    return components


def build_sbom(repo_root: Path) -> dict:
    lockfile = repo_root / "app" / "gradle.lockfile"
    native_json = repo_root / "docs" / "native-binaries.json"
    gradle_components = parse_lockfile(lockfile) if lockfile.is_file() else []
    native_components = parse_native_inventory(native_json) if native_json.is_file() else []
    lock_hash = hashlib.sha256(lockfile.read_bytes()).hexdigest() if lockfile.is_file() else ""
    return {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "version": 1,
        "metadata": {
            "component": {
                "type": "application",
                "name": "VRKA-Android",
                "bom-ref": "vrka-android",
            },
            "properties": [
                {"name": "vrka:lockfile-sha256", "value": lock_hash},
                {"name": "vrka:component-count", "value": str(len(gradle_components) + len(native_components))},
            ],
        },
        "components": gradle_components + native_components,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--output",
        default="app/build/outputs/sbom.cdx.json",
        help="Output path for the CycloneDX JSON SBOM",
    )
    args = parser.parse_args()
    repo_root = Path(__file__).resolve().parent.parent
    out_path = Path(args.output)
    if not out_path.is_absolute():
        out_path = repo_root / out_path
    out_path.parent.mkdir(parents=True, exist_ok=True)
    sbom = build_sbom(repo_root)
    out_path.write_text(json.dumps(sbom, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
