#!/usr/bin/env python3
"""Build or verify Clint Gecko's pinned, unsigned test-only uBlock Origin XPI."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent
PROJECT_ROOT = ROOT.parent
SOURCE = ROOT / "source" / "ublock-origin-1.77.4.2"
OUTPUT = ROOT / "clint-ublock-1.77.4.5.xpi"
FALLBACK_COPY = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "clint-ublock" / "clint-ublock-1.77.4.5.xpi"
DEFAULT_CONFIG = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "clint-default-config.json"
EXPECTED_ID = "clint-ublock@anglesya.win"
EXPECTED_VERSION = "1.77.4.5"
EXPECTED_SHA256 = "eb04ee6a8983b3266b89f945cc4277b8738cdc06d024f4b5b237c2babd0eb669"
EXPECTED_FILTERS = ["easylist", "adguard-mobile", "CHN-0"]
EXPECTED_SETTINGS = {
    "app_theme": "system",
    "accent_color": "material_you",
    "surface_intensity": "soft_tint",
    "app_language": "system",
    "address_bar_position": "top",
    "menu_style": "popup",
    "scroll_hide_mode": "off",
    "scroll_hide_mode_top": "off",
    "search_engine": "duckduckgo",
    "custom_search_engine_name": "",
    "custom_search_engine_url": "",
    "https_only": True,
    "do_not_track": True,
    "etp_level": "standard",
    "cookie_policy": "isolate",
    "fingerprinting_protection": True,
    "strip_tracking_params": True,
    "global_privacy_control": True,
    "webrtc_protection": True,
    "secure_dns_mode": "increased",
    "clear_on_exit": False,
    "screenshot_blocking": False,
}
EXPECTED_CATEGORIES = [
    ("gambling", "gambling-onlydomains.txt"),
    ("malware", "tif-onlydomains.txt"),
    ("piracy", "anti.piracy-onlydomains.txt"),
    ("porn", "nsfw-onlydomains.txt"),
    ("scam", "fake-onlydomains.txt"),
    ("social", "social-onlydomains.txt"),
]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_default_config() -> None:
    config = json.loads(DEFAULT_CONFIG.read_text(encoding="utf-8"))
    if set(config) != {"format", "schemaVersion", "settings", "websiteBlocker", "extensions", "containsPersonalData"}:
        raise SystemExit("Unexpected fields in clint-default-config.json")
    if config["format"] != "clint-default-config" or config["schemaVersion"] != 1:
        raise SystemExit("Unsupported project default configuration format")
    if config["containsPersonalData"] is not False:
        raise SystemExit("Default configuration must explicitly contain no personal data")
    if config["settings"] != EXPECTED_SETTINGS:
        raise SystemExit("Default settings differ from the reviewed project baseline")

    blocker = config["websiteBlocker"]
    if set(blocker) != {"enabled", "categories", "additionalWebsites", "compiledRules"}:
        raise SystemExit("Unexpected website-blocker config fields")
    if blocker["enabled"] is not False or blocker["additionalWebsites"] != [] or blocker["compiledRules"] is not None:
        raise SystemExit("Default website-blocker data must be disabled and contain no user rules")
    expected_categories = [
        {
            "id": category_id,
            "downloadUrl": f"https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/{filename}",
            "enabled": False,
        }
        for category_id, filename in EXPECTED_CATEGORIES
    ]
    if blocker["categories"] != expected_categories:
        raise SystemExit("Default website-blocker categories do not match the project defaults")

    extensions = config["extensions"]
    if len(extensions) != 1:
        raise SystemExit("Only the project-pinned uBlock package may be listed")
    extension = extensions[0]
    expected_extension = {
        "id": EXPECTED_ID,
        "version": EXPECTED_VERSION,
        "sha256": EXPECTED_SHA256,
        "defaultFilterLists": EXPECTED_FILTERS,
    }
    if extension != expected_extension:
        raise SystemExit("Default extension metadata differs from the pinned uBlock package")


def verify_source() -> None:
    manifest = json.loads((SOURCE / "manifest.json").read_text(encoding="utf-8"))
    addon_id = manifest["browser_specific_settings"]["gecko"]["id"]
    version = manifest["version"]
    if addon_id != EXPECTED_ID or version != EXPECTED_VERSION:
        raise SystemExit(f"Unexpected add-on identity: {addon_id=} {version=}")

    assets = json.loads((SOURCE / "assets" / "assets.json").read_text(encoding="utf-8"))
    for key in EXPECTED_FILTERS:
        if key not in assets or assets[key].get("off") is True:
            raise SystemExit(f"Required default filter list is missing or disabled: {key}")
        urls = assets[key].get("contentURL", [])
        if isinstance(urls, str):
            urls = [urls]
        local_files = [
            SOURCE / url
            for url in urls
            if not url.startswith(("http://", "https://"))
        ]
        if not any(path.is_file() and path.stat().st_size > 0 for path in local_files):
            raise SystemExit(f"Required default filter list has no nonempty packaged local fallback: {key}")

    selected = (SOURCE / "js" / "storage.js").read_text(encoding="utf-8")
    match = re.search(
        r"const selectedListKeys\s*=\s*\[\s*this\.userFiltersPath\s*,\s*'([^']+)'\s*,\s*'([^']+)'\s*,\s*'([^']+)'\s*\]",
        selected,
    )
    if match is None or list(match.groups()) != EXPECTED_FILTERS:
        raise SystemExit("First-run selection must contain exactly the three pinned default filter lists")


def verify_startup_state_behavior() -> None:
    storage_js = (SOURCE / "js" / "storage.js").read_text(encoding="utf-8")
    loader_match = re.search(
        r"µb\.loadSelectedFilterLists\s*=\s*async function\(\)\s*\{.*?\n\};",
        storage_js,
        re.DOTALL,
    )
    selector_match = re.search(
        r"µb\.autoSelectRegionalFilterLists\s*=\s*function\(lists\)\s*\{.*?\n\};",
        storage_js,
        re.DOTALL,
    )
    if loader_match is None or selector_match is None:
        raise SystemExit("Could not locate the real filter-list startup functions for behavior checks")

    start_js = (SOURCE / "js" / "start.js").read_text(encoding="utf-8")
    selection_pos = start_js.find("µb.loadSelectedFilterLists()")
    engine_load_pos = start_js.find("await µb.loadFilterLists()")
    if selection_pos < 0 or engine_load_pos < 0 or selection_pos > engine_load_pos:
        raise SystemExit("Filter-list selection must finish before the startup engine load")

    gecko_source = (PROJECT_ROOT / "app" / "src" / "main" / "java" / "com" / "jhaiian" / "clint" / "browser" / "webview" / "ClintGecko.kt").read_text(encoding="utf-8")
    runtime_create_pos = gecko_source.find("runtimeRef = GeckoRuntime.create")
    preserve_state_pos = gecko_source.find("preserveTemporaryAddonState()", runtime_create_pos)
    extension_install_pos = gecko_source.find("installExtension()", preserve_state_pos)
    if min(runtime_create_pos, preserve_state_pos, extension_install_pos) < 0 or not (
        runtime_create_pos < preserve_state_pos < extension_install_pos
    ):
        raise SystemExit("Temporary add-on storage preferences must be set before extension installation")
    for pref in (
        "extensions.webextensions.keepStorageOnUninstall",
        "extensions.webextensions.keepUuidOnUninstall",
    ):
        if f'"{pref}"' not in gecko_source:
            raise SystemExit(f"Missing Gecko temporary add-on persistence preference: {pref}")
    if "GeckoPreferenceController.setGeckoPref(pref, true," not in gecko_source:
        raise SystemExit("Temporary add-on persistence preferences must be enabled")

    script = r"""
const assert = require('node:assert/strict');
const selectorSource = __SELECTOR_SOURCE__;
const loaderSource = __LOADER_SOURCE__;
const defaultKeys = ['easylist', 'adguard-mobile', 'CHN-0'];
const userFiltersPath = 'assets/clint-filters/my-filters.txt';
const fullMetadata = Object.fromEntries(defaultKeys.map(key => [key, {}]));

async function runCase(selection, metadata = fullMetadata, recoveryDone = false) {
    const state = { clintDefaultFilterListsRecoveryV1: true };
    if (selection !== undefined) { state.selectedFilterLists = selection; }
    if (recoveryDone) { state.clintDefaultFilterListsRecoveryV2 = true; }
    let saveCount = 0;
    const µb = {
        userFiltersPath,
        selectedFilterLists: [],
        saveSelectedFilterLists: async function(keys) {
            this.selectedFilterLists = keys.slice();
            state.selectedFilterLists = keys.slice();
            saveCount += 1;
        },
    };
    const vAPI = {
        storage: {
            get: async key => Object.hasOwn(state, key) ? { [key]: state[key] } : {},
            set: async values => Object.assign(state, values),
        },
    };
    const io = { metadata: async () => metadata };
    eval(selectorSource);
    eval(loaderSource);
    const previousError = console.error;
    console.error = () => {};
    try {
        await µb.loadSelectedFilterLists();
    } finally {
        console.error = previousError;
    }
    return {
        selected: µb.selectedFilterLists,
        stored: state.selectedFilterLists,
        saveCount,
        recoveryDone: state.clintDefaultFilterListsRecoveryV2 === true,
    };
}

(async () => {
    const defaults = [userFiltersPath, ...defaultKeys];
    for (const staleSelection of [undefined, [], [userFiltersPath], [userFiltersPath, 'easylist']]) {
        const result = await runCase(staleSelection);
        assert.deepEqual(result.selected, defaults);
        assert.deepEqual(result.stored, defaults);
        assert.equal(result.saveCount, 1);
        assert.equal(result.recoveryDone, true);
    }

    for (const userSelection of [[userFiltersPath, 'custom-list'], ['custom-list']]) {
        const result = await runCase(userSelection);
        assert.deepEqual(result.selected, userSelection);
        assert.equal(result.saveCount, 0);
        assert.equal(result.recoveryDone, true);
    }

    const partialSelection = [userFiltersPath, 'custom-list', 'easylist'];
    const migratedPartialSelection = await runCase(partialSelection);
    assert.deepEqual(migratedPartialSelection.selected, [
        ...partialSelection, 'adguard-mobile', 'CHN-0',
    ]);
    assert.equal(migratedPartialSelection.saveCount, 1);
    assert.equal(migratedPartialSelection.recoveryDone, true);

    const fullSelection = await runCase(defaults);
    assert.deepEqual(fullSelection.selected, defaults);
    assert.equal(fullSelection.saveCount, 0);
    assert.equal(fullSelection.recoveryDone, true);

    const userChangedSelection = await runCase(['easylist'], fullMetadata, true);
    assert.deepEqual(userChangedSelection.selected, ['easylist']);
    assert.equal(userChangedSelection.saveCount, 0);

    const userDisabledAll = await runCase([], fullMetadata, true);
    assert.deepEqual(userDisabledAll.selected, []);
    assert.equal(userDisabledAll.saveCount, 0);

    const lostSelectionKey = await runCase(undefined, fullMetadata, true);
    assert.deepEqual(lostSelectionKey.selected, defaults);
    assert.equal(lostSelectionKey.saveCount, 1);

    const incompleteMetadata = { easylist: {}, 'adguard-mobile': {} };
    const unavailable = await runCase([userFiltersPath], incompleteMetadata);
    assert.deepEqual(unavailable.selected, [userFiltersPath]);
    assert.equal(unavailable.saveCount, 0);
    assert.equal(unavailable.recoveryDone, false);

    const partialUnavailable = await runCase([userFiltersPath, 'easylist'], incompleteMetadata);
    assert.deepEqual(partialUnavailable.selected, [userFiltersPath, 'easylist']);
    assert.equal(partialUnavailable.saveCount, 0);
    assert.equal(partialUnavailable.recoveryDone, false);
})().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
"""
    script = script.replace("__SELECTOR_SOURCE__", json.dumps(selector_match.group(0)))
    script = script.replace("__LOADER_SOURCE__", json.dumps(loader_match.group(0)))
    result = subprocess.run(
        ["node", "-e", script],
        check=False,
        capture_output=True,
        text=True,
        timeout=30,
    )
    if result.returncode != 0:
        raise SystemExit(
            "uBlock startup-state behavior test failed:\n"
            + result.stdout
            + result.stderr
        )
    print("Verified uBlock startup migration and user-choice preservation against Gecko storage states")


def build_temporary_xpi(temporary: Path) -> None:
    paths = sorted(path for path in SOURCE.rglob("*") if path.is_file())
    if not paths:
        raise SystemExit("Source directory is empty")
    for path in paths:
        if path.relative_to(SOURCE).as_posix().startswith("META-INF/"):
            raise SystemExit("Modified XPI must not retain upstream signing metadata")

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
        if check["browser_specific_settings"]["gecko"]["id"] != EXPECTED_ID:
            raise SystemExit("Generated XPI manifest ID mismatch")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--check",
        action="store_true",
        help="validate defaults and reproducibly build/verify the pinned XPI without rewriting it",
    )
    args = parser.parse_args()

    verify_default_config()
    verify_source()
    verify_startup_state_behavior()
    temporary = OUTPUT.with_suffix(OUTPUT.suffix + ".tmp")
    try:
        build_temporary_xpi(temporary)
        generated_hash = sha256(temporary)
        if generated_hash != EXPECTED_SHA256:
            raise SystemExit(f"Generated XPI SHA-256 mismatch: {generated_hash}")

        if args.check:
            if not OUTPUT.is_file() or sha256(OUTPUT) != EXPECTED_SHA256:
                raise SystemExit("Checked-in XPI is missing or does not match its pinned SHA-256")
            if not FALLBACK_COPY.is_file() or sha256(FALLBACK_COPY) != EXPECTED_SHA256:
                raise SystemExit("APK-bundled XPI fallback is missing or does not match its pinned SHA-256")
            print(f"Verified privacy-clean defaults and pinned uBlock {EXPECTED_VERSION} ({EXPECTED_SHA256})")
        else:
            os.replace(temporary, OUTPUT)
            FALLBACK_COPY.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(OUTPUT, FALLBACK_COPY)
            print(f"Built {OUTPUT} ({OUTPUT.stat().st_size} bytes; SHA-256 {generated_hash})")
    finally:
        temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    main()
