package com.jhaiian.clint.extensions

/** Project-pinned metadata for the APK-bundled uBlock Origin extension. */
internal object PinnedUblockConfig {
    const val ID = "clint-ublock@anglesya.win"
    const val VERSION = "1.77.4.6"
    const val SHA256 = "aa2a94c0d0bcee82fc0b295d080e3d507874a8bf5a2aa8ffc686b86731f4a28b"

    val DEFAULT_FILTER_LISTS = listOf("easylist", "adguard-mobile", "CHN-0")
}
