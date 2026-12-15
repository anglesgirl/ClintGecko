#!/usr/bin/env python3
"""Build Clint Gecko's unsigned, test-only uBlock Origin XPI from source."""

from __future__ import annotations

import json
import os
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT / "source" / "ublock-origin-1.77.4.2"
OUTPUT = ROOT / "clint-ublock-1.77.4.2.xpi"
EXPECTED_ID = "clint-ublock@anglesya.win"
EXPECTED_VERSION = "1.77.4.2"
EXPECTED_FILTERS = {"easylist", "adguard-mobile", "CHN-0"}


def main() -> None:
    manifest_path = SOURCE / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    addon_id = manifest["browser_specific_settings"]["gecko"]["id"]
    version = manifest["version"]
    if addon_id != EXPECTED_ID or version != EXPECTED_VERSION:
        raise SystemExit(f"Unexpected add-on identity: {addon_id=} {version=}")

    assets = json.loads((SOURCE / "assets" / "assets.json").read_text(encoding="utf-8"))
    for key in EXPECTED_FILTERS:
        if key not in assets or assets[key].get("off") is True:
            raise SystemExit(f"Required default filter list is missing or disabled: {key}")
    selected = (SOURCE / "js" / "storage.js").read_text(encoding="utf-8")
    for key in EXPECTED_FILTERS:
        if f"'{key}'" not in selected:
            raise SystemExit(f"First-run selection does not include {key}")

    paths = sorted(path for path in SOURCE.rglob("*") if path.is_file())
    if not paths:
        raise SystemExit("Source directory is empty")
    for path in paths:
        relative = path.relative_to(SOURCE).as_posix()
        if relative.startswith("META-INF/"):
            raise SystemExit("Modified XPI must not retain upstream signing metadata")

    temporary = OUTPUT.with_suffix(OUTPUT.suffix + ".tmp")
    with ZipFile(temporary, "w", compression=ZIP_DEFLATED, compresslevel=9) as archive:
        for path in paths:
            relative = path.relative_to(SOURCE).as_posix()
            entry = ZipInfo(relative, date_time=(1980, 1, 1, 0, 0, 0))
            entry.compress_type = ZIP_DEFLATED
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, path.read_bytes(), compress_type=ZIP_DEFLATED, compresslevel=9)

    with ZipFile(temporary) as archive:
        names = set(archive.namelist())
        if any(name.startswith("META-INF/") for name in names):
            raise SystemExit("Unexpected signature metadata in generated XPI")
        check = json.loads(archive.read("manifest.json"))
        if check["version"] != EXPECTED_VERSION:
            raise SystemExit("Generated XPI manifest version mismatch")
    os.replace(temporary, OUTPUT)
    print(f"Built {OUTPUT} ({OUTPUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
