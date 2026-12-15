package com.jhaiian.clint.extensions

/** Project-pinned metadata for the test-only, unsigned uBlock package. */
internal object PinnedUblockConfig {
    const val ID = "clint-ublock@anglesya.win"
    const val VERSION = "1.77.4.5"
    const val SHA256 = "eb04ee6a8983b3266b89f945cc4277b8738cdc06d024f4b5b237c2babd0eb669"

    val DEFAULT_FILTER_LISTS = listOf("easylist", "adguard-mobile", "CHN-0")
}
