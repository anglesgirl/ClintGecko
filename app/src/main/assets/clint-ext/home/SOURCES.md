# Homepage source and license

This bundled homepage is adapted from the embedded landing page in `JavBrowser/app/src/main/java/com/example/javbrowser/MainActivity.kt`, inside `loadLandingPage()` (the original inline HTML/CSS, inspected around lines 6442–6942).

The Clint test fork treats the adapted homepage files in this directory as GPL-3.0-only, consistent with the parent repository's `LICENSE` and the task's explicit licensing direction. The JavBrowser source tree contains no `LICENSE`, `NOTICE`, or copyright file, and the inspected `MainActivity.kt` has no file-header copyright/author notice. No copyright owner is invented here. The visible layout is modified for Clint and the test fork; no JavBrowser logo or third-party advertising artwork was carried over.

The page keeps the dark/purple layout and direct website shortcuts. Its search submission and browser panels use Clint's existing search, bookmarks, history, and downloads features through a restricted native bridge. JavBrowser's unified-search/media backend, rankings, clipboard handling, playback-history handlers, bookmark-code logic, and advertisements are not included.

Modified for the Clint Gecko Home Test on 2026-12-14. The applicable full license text is the repository-root `LICENSE` (GNU GPL version 3).
