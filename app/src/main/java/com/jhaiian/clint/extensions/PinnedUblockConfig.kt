package com.jhaiian.clint.extensions

/** Project-pinned metadata for the test-only, unsigned uBlock package. */
internal object PinnedUblockConfig {
    const val ID = "clint-ublock@anglesya.win"
    const val VERSION = "1.77.4.3"
    const val SHA256 = "03698a70080ab16ef5c7487676f7ea946d51b3f4ef2a948569558e21ecd194ca"

    val DEFAULT_FILTER_LISTS = listOf("easylist", "adguard-mobile", "CHN-0")
}
