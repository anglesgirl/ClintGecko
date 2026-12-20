package com.jhaiian.clint.extensions

/** Project-pinned metadata for the APK-bundled uBlock Origin extension. */
internal object PinnedUblockConfig {
    const val ID = "uBlock0@raymondhill.net"
    const val VERSION = "1.75.0"
    const val SHA256 = "5b74415860456370644bd80f16125e865b0e6c356bb5dfcfb84069967eaa5287"

    /**
     * Factory-default filter lists seeded into uBlock on first install only
     * (see ClintGecko.maybeSeedUblockFilterLists). Deliberately excludes the
     * whole "uBlock filters" group (ublock-filters/-badware/-privacy/
     * -unbreak/-quick-fixes): its cosmetic rules hide the 7mm player and
     * break playback (user-verified 2026-12-16). CHN-0 (AdGuard Chinese)
     * added 2026-12-17 by user order: without it many Chinese-site ads
     * survive. Keep in sync with assets/clint-default-config.json
     * defaultFilterLists; CI asserts both.
     */
    val DEFAULT_FILTER_LISTS = listOf(
        "easylist",
        "adguard-mobile",
        "easyprivacy",
        "urlhaus-1",
        "plowe-0",
        "CHN-0"
    )

    /** The "uBlock filters" group keys that must stay OFF (7mm). */
    val FILTERS_GROUP_KEYS = listOf(
        "ublock-filters", "ublock-badware", "ublock-privacy",
        "ublock-unbreak", "ublock-quick-fixes"
    )

    /** One-time append-only addition for installs seeded before CHN-0
     * joined the factory defaults (2026-12-17). */
    const val CHN_LIST_ID = "CHN-0"
}
