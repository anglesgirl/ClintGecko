# Bundled ad-blocking software and filter-list notices

## uBlock Origin

This test build bundles the Gecko-compatible uBlock Origin extension, upstream version **1.77.4**, by Raymond Hill and contributors. The extension is licensed under **GPL-3.0-only**; the complete upstream license is included as `LICENSE.txt` in this directory. Upstream source: [gorhill/uBlock](https://github.com/gorhill/uBlock). The upstream Android Firefox listing and package are available at [addons.mozilla.org](https://addons.mozilla.org/en/firefox/addon/ublock-origin/).

This fork's bundled copy has a Clint-specific Gecko extension ID, a package revision of `1.77.4.1`, a first-run filter-list selection restricted to EasyList, AdGuard Mobile Ads, and AdGuard Chinese, and local copies of those lists as offline fallbacks. The default `suspendUntilListsAreLoaded` option is disabled so a first-run list download does not hold the browser's initial navigation.

## Filter lists

| List | Source and publisher | License/source details | Bundled snapshot SHA-256 |
|---|---|---|---|
| EasyList | [easylist.to](https://easylist.to/easylist/easylist.txt) | [EasyList license](https://easylist.to/pages/licence.html) | `c76257372d3ff5f8ef20b77e89931e8cfc051400b669e232f330a6cb6761c3fb` |
| AdGuard Mobile Ads | [AdGuard filter 11](https://filters.adtidy.org/extension/ublock/filters/11.txt) | [AdGuard Filters license](https://github.com/AdguardTeam/AdGuardFilters/blob/master/LICENSE) | `3d1cc4ed77cbf21d47387943539aa3d2703c41d77b00e580ff3b4a3063fcb38b` |
| AdGuard Chinese | [AdGuard filter 224](https://filters.adtidy.org/extension/ublock/filters/224.txt) | [AdGuard Filters license](https://github.com/AdguardTeam/AdGuardFilters/blob/master/LICENSE) | `4b891c374b2043339047fc32105fc934f4d23b6a28fa627eea61917da675e6ef` |

The packaged snapshots are stored under `assets/clint-filters/`. The extension first checks the original upstream list URL and uses the bundled snapshot if that request is unavailable. List contents and their publisher headers are preserved.
