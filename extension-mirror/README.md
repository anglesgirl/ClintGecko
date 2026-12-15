# Clint Gecko uBlock Origin test package

`source/ublock-origin-1.77.4.2/` is based on the official Mozilla Add-ons (AMO) uBlock Origin 1.77.4 package, SHA-256 `5ffd52b863d5a02a639423e90252f7a7f8866c5599e360970f4d1f69dfc4b74a`. The GeckoView test fork changes the add-on ID/version and first-run filter-list defaults to EasyList, AdGuard Mobile Ads, and AdGuard Chinese; local fallback copies are included for those lists. Other shipped default lists are marked off. The upstream `suspendUntilListsAreLoaded` behavior is retained.

Build the XPI with `python3 extension-mirror/build_clint_ublock.py`. The output is an **unsigned test XPI**: upstream `META-INF` signature files are deliberately removed after modifying the official source. It is loaded only by the Clint Gecko privileged test bridge through Gecko's temporary-add-on API, without submitting to AMO. Gecko unloads temporary add-ons when its runtime restarts; Clint stores the verified package in app-private storage and reinstalls it on startup. This is not a normally signed add-on package for installing into Firefox.

The app verifies the complete XPI SHA-256 and manifest ID/version before loading it. The public GitHub mirror URL is served through `gh-proxy.com` first, with additional fallback sources in the test app.
