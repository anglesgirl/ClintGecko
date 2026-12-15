package com.jhaiian.clint.extensions

/** Project-pinned metadata for the APK-bundled uBlock Origin extension. */
internal object PinnedUblockConfig {
    const val ID = "clint-ublock@anglesya.win"
    const val VERSION = "1.77.4.6"
    const val SHA256 = "bad47716775e1eaeb9fe81b6b70bc57f576db53b4caad1d23a2dc10bdd979e08"

    val DEFAULT_FILTER_LISTS = listOf("easylist", "adguard-mobile", "CHN-0")
}
