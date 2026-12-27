package com.jhaiian.clint.browser.menu

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.jhaiian.clint.R
import com.jhaiian.clint.bookmarks.BookmarkManager
import com.jhaiian.clint.bookmarks.BookmarksActivity
import com.jhaiian.clint.blocker.WebsiteBlocker
import com.jhaiian.clint.blocker.WebsiteBlockerActivity
import com.jhaiian.clint.browser.MainActivity
import com.jhaiian.clint.browser.delegates.toggleDesktopMode
import com.jhaiian.clint.browser.toolbar.ToolbarPrefs
import com.jhaiian.clint.browser.delegates.navGoBack
import com.jhaiian.clint.browser.delegates.navGoForward
import com.jhaiian.clint.browser.delegates.navGoHome
import com.jhaiian.clint.browser.delegates.navRefreshOrStop
import com.jhaiian.clint.browser.delegates.exitClint
import com.jhaiian.clint.browser.delegates.navToggleBookmark
import com.jhaiian.clint.browser.delegates.openCookiesControl
import com.jhaiian.clint.browser.delegates.openCreateFavorite
import com.jhaiian.clint.browser.delegates.openGrabber
import com.jhaiian.clint.browser.delegates.openNewTab
import com.jhaiian.clint.browser.delegates.openSiteInfo
import com.jhaiian.clint.browser.delegates.openTranslatePage
import com.jhaiian.clint.browser.delegates.openTranslationSettings
import com.jhaiian.clint.browser.delegates.reloadActiveTabWithHeaders
import com.jhaiian.clint.browser.dialogs.CreateShortcutRequest
import com.jhaiian.clint.browser.find.openFind
import com.jhaiian.clint.browser.home.isClintHomeUrl
import com.jhaiian.clint.browser.sheets.ContentPreviewRequest
import com.jhaiian.clint.downloads.ClintDownloadManager
import com.jhaiian.clint.downloads.DownloadStatus
import com.jhaiian.clint.downloads.DownloadsActivity
import com.jhaiian.clint.extensions.ClintExtensions
import com.jhaiian.clint.extensions.ExtensionsActivity
import com.jhaiian.clint.history.HistoryActivity
import com.jhaiian.clint.profiles.ProfileRepository
import com.jhaiian.clint.profiles.ProfilesActivity
import com.jhaiian.clint.settings.SettingsActivity
import com.jhaiian.clint.settings.datasaver.DataSaverExceptionActivity
import com.jhaiian.clint.settings.datasaver.DataSaverMode
import com.jhaiian.clint.settings.datasaver.DataSaverSiteException
import com.jhaiian.clint.settings.desktopmode.DesktopModeActivity
import com.jhaiian.clint.settings.menucustomization.MenuCustomizationActivity
import com.jhaiian.clint.settings.shortcutmanager.ShortcutManagerActivity
import com.jhaiian.clint.ui.theme.AppearancePrefs
import com.jhaiian.clint.ui.theme.ThemeMode
import com.jhaiian.clint.util.get
import com.jhaiian.clint.util.ignoreErrors
import com.jhaiian.clint.util.set
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.jhaiian.clint.mediacapture.MediaCapturePrefs

internal data class BrowserMenuPageState(
    val isBookmarked: Boolean,
    val isDataSaverExceptionForSite: Boolean,
    val openInAppEnabled: Boolean,
    val openInAppLabel: String?
)

internal data class BrowserMenuSnapshot(
    val url: String,
    val title: String,
    val isSecure: Boolean,
    val isWebPage: Boolean,
    val showNavRow: Boolean,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
    val page: BrowserMenuPageState,
    val isLoading: Boolean,
    val isDesktopMode: Boolean,
    val isDataSaverEnabled: Boolean,
    val pendingDownloadCount: Long,
    val isMediaCaptureEnabled: Boolean,
    val isWebsiteBlockerEnabled: Boolean,
    val canCreateShortcut: Boolean,
    val canToggleTabMute: Boolean,
    val isTabMuted: Boolean,
    val canUseCookiesControl: Boolean,
    val canTranslatePage: Boolean,
    val isPageTranslated: Boolean,
    val layout: BrowserMenuLayout,
    val isIncognito: Boolean = false
)

internal class BrowserMenuActions(
    val onGoBack: () -> Unit = {},
    val onGoForward: () -> Unit = {},
    val onHome: () -> Unit = {},
    val onRefreshOrStop: () -> Unit = {},
    val onToggleBookmark: () -> Unit = {},
    val onNewTab: () -> Unit = {},
    val onIncognito: () -> Unit = {},
    val onNewProfileTab: () -> Unit = {},
    val onOpenProfiles: () -> Unit = {},
    val onShare: () -> Unit = {},
    val onOpenInApp: () -> Unit = {},
    val onCreateShortcut: () -> Unit = {},
    val onCreateFavorite: () -> Unit = {},
    val onOpenShortcutManager: () -> Unit = {},
    val onDownloads: () -> Unit = {},
    val onOpenDownloadSettings: () -> Unit = {},
    val onMediaCapture: () -> Unit = {},
    val onGrabber: () -> Unit = {},
    val onExtensionClick: (String, Boolean) -> Unit = { _, _ -> },
    val onOpenExtensionSettings: (String) -> Unit = {},
    val onOpenExtensionsSettings: () -> Unit = {},
    val onBookmarks: () -> Unit = {},
    val onHistory: () -> Unit = {},
    val onDesktopMode: () -> Unit = {},
    val onSettings: () -> Unit = {},
    val onReaderMode: () -> Unit = {},
    val onFindInPage: () -> Unit = {},
    val onDataSaver: () -> Unit = {},
    val onOpenDataSaverSettings: () -> Unit = {},
    val onOpenDesktopModeSettings: () -> Unit = {},
    val onOpenDataSaverSiteSettings: () -> Unit = {},
    val onDisableDataSaverForSite: () -> Unit = {},
    val onToggleTabMute: () -> Unit = {},
    val onWebsiteBlocker: () -> Unit = {},
    val onOpenWebsiteBlockerSettings: () -> Unit = {},
    val onCookiesControl: () -> Unit = {},
    val onTranslate: () -> Unit = {},
    val onOpenTranslationSettings: () -> Unit = {},
    val onSiteInfo: () -> Unit = {},
    val onCustomize: () -> Unit = {},
    val onExit: () -> Unit = {}
)

internal fun MainActivity.buildMenuSnapshot(previous: BrowserMenuSnapshot?): BrowserMenuSnapshot {
    val position = prefs[ToolbarPrefs.ADDRESS_BAR_POSITION]
    val tab = tabManager.activeTab
    val wv = tab?.webView
    val currentUrl = wv?.url ?: ""
    val cachedPage = previous?.takeIf { it.url == currentUrl }?.page
    val page = BrowserMenuPageState(
        isBookmarked = currentUrl.isNotEmpty() && uiState.hasActiveUrl && uiState.isBookmarked,
        isDataSaverExceptionForSite = cachedPage?.isDataSaverExceptionForSite ?: false,
        openInAppEnabled = cachedPage?.openInAppEnabled ?: false,
        openInAppLabel = cachedPage?.openInAppLabel
    )
    val isHttp = currentUrl.startsWith("http://") || currentUrl.startsWith("https://")

    return BrowserMenuSnapshot(
        url = currentUrl,
        isIncognito = tab?.isIncognito == true,
        title = tab?.title.orEmpty(),
        isSecure = currentUrl.startsWith("https://"),
        isWebPage = isHttp && !isClintHomeUrl(currentUrl),
        showNavRow = position != "split",
        canGoBack = wv?.canGoBack() == true,
        canGoForward = wv?.canGoForward() == true,
        page = page,
        isLoading = uiState.isPageLoading,
        isDesktopMode = desktopMode.enabled,
        isDataSaverEnabled = prefs[DataSaverMode.ENABLED],
        pendingDownloadCount = ClintDownloadManager.downloadsFlow.value
            .count { it.status in DownloadStatus.RUNNING_OR_QUEUED }.toLong(),
        isMediaCaptureEnabled = prefs[MediaCapturePrefs.ENABLED],
        isWebsiteBlockerEnabled = prefs[WebsiteBlocker.ENABLED],
        canCreateShortcut = currentUrl.isNotEmpty(),
        canToggleTabMute = wv != null && (wv.audioState.audible || wv.audioState.muted),
        isTabMuted = wv?.audioState?.muted == true,
        canUseCookiesControl = tab?.isIncognito == false && isHttp,
        canTranslatePage = isHttp,
        isPageTranslated = wv != null && wv.translator.state.value.isRequested,
        layout = BrowserMenuCustomizationStore.readLayout(prefs)
    )
}

internal suspend fun MainActivity.loadMenuPageState(url: String): BrowserMenuPageState {
    val webClient = tabManager.activeTab?.webView?.webViewClient
    val appContext = applicationContext
    return withContext(Dispatchers.IO) {
        val uri = url.takeIf { it.isNotEmpty() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val appMatches = if (uri != null && webClient != null && (uri.scheme == "http" || uri.scheme == "https")) {
            runCatching { webClient.resolveAppMatches(uri, appContext) }.getOrDefault(emptyList())
        } else emptyList()
        val openInAppLabel = if (appMatches.size == 1) {
            val appLabel = runCatching { appMatches[0].loadLabel(appContext.packageManager).toString() }.getOrNull()
            appLabel?.let { getString(R.string.menu_open_in_named_app, it) }
        } else null
        BrowserMenuPageState(
            isBookmarked = url.isNotEmpty() && runCatching { BookmarkManager.isBookmarked(appContext, url) }.getOrDefault(false),
            isDataSaverExceptionForSite = runCatching { DataSaverSiteException.isExceptedUrl(appContext, url) }.getOrDefault(false),
            openInAppEnabled = appMatches.isNotEmpty(),
            openInAppLabel = openInAppLabel
        )
    }
}

internal fun MainActivity.buildMenuActions(dismiss: () -> Unit): BrowserMenuActions = BrowserMenuActions(
    onGoBack = { dismiss(); navGoBack() },
    onGoForward = { dismiss(); navGoForward() },
    onHome = { dismiss(); navGoHome() },
    onRefreshOrStop = { dismiss(); navRefreshOrStop() },
    onToggleBookmark = { dismiss(); navToggleBookmark() },
    onNewTab = { dismiss(); openNewTab(false) },
    onIncognito = { dismiss(); openNewTab(true) },
    onNewProfileTab = { dismiss(); openNewProfileTab() },
    onOpenProfiles = { dismiss(); onMenuOpenProfiles() },
    onShare = { dismiss(); onMenuShare() },
    onOpenInApp = { dismiss(); openCurrentPageInApp() },
    onCreateShortcut = { dismiss(); requestShortcutForCurrentPage() },
    onCreateFavorite = { dismiss(); openCreateFavorite() },
    onOpenShortcutManager = { dismiss(); startActivity(Intent(this, ShortcutManagerActivity::class.java)) },
    onDownloads = { dismiss(); onMenuDownloads() },
    onOpenDownloadSettings = { dismiss(); openSettingsPage("download_settings") },
    onMediaCapture = { dismiss(); prefs[MediaCapturePrefs.ENABLED] = !prefs[MediaCapturePrefs.ENABLED] },
    onGrabber = { dismiss(); openGrabber() },
    onExtensionClick = { id, actionable -> dismiss(); onMenuExtensionClick(id, actionable) },
    onOpenExtensionSettings = { id -> dismiss(); onMenuOpenExtensionSettings(id) },
    onOpenExtensionsSettings = { dismiss(); onMenuOpenExtensionsSettings() },
    onBookmarks = { dismiss(); onMenuBookmarks() },
    onHistory = { dismiss(); onMenuHistory() },
    onDesktopMode = { dismiss(); toggleDesktopMode() },
    onSettings = { dismiss(); onMenuSettings() },
    onReaderMode = { dismiss(); openReaderMode() },
    onFindInPage = { dismiss(); openFind() },
    onDataSaver = { dismiss(); prefs[DataSaverMode.ENABLED] = !prefs[DataSaverMode.ENABLED] },
    onOpenDataSaverSettings = { dismiss(); openSettingsPage("data_saver") },
    onOpenDesktopModeSettings = { dismiss(); startActivity(Intent(this, DesktopModeActivity::class.java)) },
    onOpenDataSaverSiteSettings = { dismiss(); startActivity(Intent(this, DataSaverExceptionActivity::class.java)) },
    onDisableDataSaverForSite = { dismiss(); toggleDataSaverForCurrentSite() },
    onToggleTabMute = { dismiss(); tabManager.activeTab?.let { it.webView.setAudioMuted(!it.webView.audioState.muted) } },
    onWebsiteBlocker = { dismiss(); toggleWebsiteBlocker() },
    onOpenWebsiteBlockerSettings = { dismiss(); startActivity(Intent(this, WebsiteBlockerActivity::class.java)) },
    onCookiesControl = { dismiss(); openCookiesControl() },
    onTranslate = { dismiss(); openTranslatePage() },
    onOpenTranslationSettings = { dismiss(); openTranslationSettings() },
    onSiteInfo = { dismiss(); openSiteInfo() },
    onCustomize = { dismiss(); startActivity(Intent(this, MenuCustomizationActivity::class.java)) },
    onExit = { dismiss(); exitClint() }
)

internal fun MainActivity.onMenuOpenProfiles() { startActivity(Intent(this, ProfilesActivity::class.java)) }
internal fun MainActivity.onMenuDownloads() { startActivity(Intent(this, DownloadsActivity::class.java)) }
internal fun MainActivity.onMenuBookmarks() { startActivity(Intent(this, BookmarksActivity::class.java)) }
internal fun MainActivity.onMenuHistory() { startActivity(Intent(this, HistoryActivity::class.java)) }
internal fun MainActivity.onMenuSettings() { startActivity(Intent(this, SettingsActivity::class.java)) }
internal fun MainActivity.onMenuOpenExtensionSettings(id: String) { ExtensionsActivity.launch(this, id) }
internal fun MainActivity.onMenuOpenExtensionsSettings() { ExtensionsActivity.launch(this) }

internal fun MainActivity.onMenuExtensionClick(id: String, actionable: Boolean) {
    if (actionable) ClintExtensions.clickAction(id)
    else ExtensionsActivity.launch(this, id)
}

internal fun MainActivity.onMenuShare() {
    val shareUrl = tabManager.activeTab?.webView?.url
    if (isClintHomeUrl(shareUrl)) return
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shareUrl)
    }
    startActivity(Intent.createChooser(i, getString(R.string.share_url)))
}

private fun MainActivity.openSettingsPage(page: String) {
    startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_OPEN_FRAGMENT, page))
}

private fun MainActivity.openNewProfileTab() {
    if (ProfileRepository.all(this).isEmpty()) {
        startActivity(Intent(this, ProfilesActivity::class.java))
    } else {
        uiState.profilePickerOpen = true
    }
}

private fun MainActivity.openCurrentPageInApp() {
    val currentUrl = tabManager.activeTab?.webView?.url?.takeUnless { isClintHomeUrl(it) } ?: return
    val currentUri = runCatching { Uri.parse(currentUrl) }.getOrNull() ?: return
    val webClient = tabManager.activeTab?.webView?.webViewClient ?: return
    val appMatches = webClient.resolveAppMatches(currentUri, this)
    if (appMatches.size == 1) {
        val intent = Intent(Intent.ACTION_VIEW, currentUri)
            .setPackage(appMatches[0].activityInfo.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ignoreErrors { startActivity(intent) }
    } else {
        webClient.tryOpenInApp(tabManager.activeTab?.webView ?: return, currentUri, force = true)
    }
}

internal fun MainActivity.requestShortcutForCurrentPage() {
    val tab = tabManager.activeTab ?: return
    val url = tab.webView.url
    if (url.isNullOrEmpty() || isClintHomeUrl(url)) return
    val manifest = tab.webView.pageState.manifest
    uiState.createShortcutRequest = CreateShortcutRequest(
        pageUrl = url,
        initialName = manifest?.label ?: tab.title.ifBlank { url },
        manifest = manifest
    )
}

private fun MainActivity.toggleDataSaverForCurrentSite() {
    val tab = tabManager.activeTab ?: return
    val currentUrl = tab.webView.url ?: return
    if (!currentUrl.startsWith("http://") && !currentUrl.startsWith("https://")) return
    val host = runCatching { Uri.parse(currentUrl).host }.getOrNull() ?: return
    if (tab.isIncognito) return
    if (DataSaverSiteException.isExcepted(this, host)) {
        DataSaverSiteException.remove(this, host)
    } else {
        DataSaverSiteException.add(this, host)
    }
    reloadActiveTabWithHeaders()
}

private fun MainActivity.toggleWebsiteBlocker() {
    if (prefs[WebsiteBlocker.ENABLED]) {
        startActivity(
            Intent(this, WebsiteBlockerActivity::class.java)
                .putExtra(WebsiteBlockerActivity.EXTRA_REQUEST_DISABLE, true)
        )
    } else {
        prefs[WebsiteBlocker.ENABLED] = true
    }
}

private fun MainActivity.openReaderMode() {
    val wv = tabManager.activeTab?.webView ?: return
    val pageUrl = wv.url ?: return
    wv.extractReaderContent { raw ->
        if (isFinishing) return@extractReaderContent
        val json = runCatching { JSONObject(raw ?: "") }.getOrNull()
        val content = json?.optString("content", "").orEmpty()
        if (json == null || content.isBlank()) {
            runOnUiThread { Toast.makeText(this, R.string.reader_mode_unavailable, Toast.LENGTH_SHORT).show() }
            return@extractReaderContent
        }
        val title = json.optString("title", "")
        val isDark = prefs.getBoolean("reader_dark", !ThemeMode.isLight(prefs[AppearancePrefs.THEME]))
        val fontSize = prefs.getInt("reader_font_size", 18).coerceIn(14, 26)
        val workId = json.optString("workId", "")
        val chapterId = json.optString("chapterId", "")
        val readerKey = if (workId.isNotEmpty()) "ao3:$workId:$chapterId" else ""
        val savedScroll = if (readerKey.isNotEmpty()) prefs.getInt("reader_progress_$readerKey", 0) else 0
        var readerMeta = ""
        if (workId.isNotEmpty()) {
            val entry = org.json.JSONObject()
                .put("workId", workId).put("chapterId", chapterId)
                .put("title", title).put("author", json.optString("author", ""))
                .put("chapterTitle", json.optString("chapterTitle", ""))
                .put("url", pageUrl).put("updatedAt", System.currentTimeMillis())
            readerMeta = entry.toString()
            Ao3Store.recordRecent(this, entry)
            json.put("inLibrary", Ao3Store.inLibrary(this, workId))
        }
        val html = readerModeHtml(content, isDark, fontSize, savedScroll, json, pageUrl)
        runOnUiThread {
            uiState.contentPreviewRequest = ContentPreviewRequest.forReaderMode(pageUrl, title, html, readerKey, readerMeta)
        }
    }
}

private fun readerModeHtml(
    content: String, isDark: Boolean, fontSize: Int, savedScroll: Int,
    meta: JSONObject, pageUrl: String
): String {
    fun esc(v: String) = v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    val author = meta.optString("author", "")
    val chapterTitle = meta.optString("chapterTitle", "")
    val title = meta.optString("title", "")
    fun navLink(url: String, label: String): String =
        if (url.isNotEmpty()) "<a class=\"btn\" href=\"${esc(url)}\">$label</a>" else "<span class=\"btn off\">$label</span>"
    val prev = navLink(meta.optString("prev", ""), "← 上一章")
    val next = navLink(meta.optString("next", ""), "下一章 →")
    val kudos = navLink(meta.optString("kudos", ""), "♥ Kudos")
    val comments = navLink(meta.optString("comments", ""), "💬 评论")
    val original = navLink(meta.optString("original", pageUrl), "原文")
    val inLibrary = meta.optBoolean("inLibrary", false)
    val libraryBtn = if (meta.optString("workId", "").isNotEmpty())
        "<button class=\"btn\" id=\"libBtn\" onclick=\"toggleLib()\">${if (inLibrary) "★ 书库" else "☆ 书库"}</button>" else ""
    val head = buildString {
        if (title.isNotEmpty()) append("<h1>${esc(title)}</h1>")
        if (author.isNotEmpty()) append("<p class=\"byline\">${esc(author)}</p>")
        if (chapterTitle.isNotEmpty() && chapterTitle != title) append("<h2>${esc(chapterTitle)}</h2>")
    }
    val darkClass = if (isDark) "dark" else ""
    return """<!DOCTYPE html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
:root{--bg:#ffffff;--fg:#1a1a1a;--mut:#555;--link:#1a73e8;--bar:#f2f2f2;--btn:#e8e8e8}
body.dark{--bg:#121212;--fg:#e0e0e0;--mut:#aaa;--link:#90caf9;--bar:#1e1e1e;--btn:#2c2c2c}
body{font-family:Georgia,'Noto Serif SC',serif;font-size:${fontSize}px;line-height:1.75;max-width:700px;margin:0 auto;padding:64px 20px 40px;background:var(--bg);color:var(--fg)}
h1,h2,h3{font-family:-apple-system,sans-serif;line-height:1.3}
a{color:var(--link)} img{max-width:100%;height:auto;display:block;margin:12px auto}
pre,code{overflow-x:auto;font-size:14px} blockquote{border-left:3px solid var(--mut);margin:0;padding:4px 16px;color:var(--mut)}
figure{margin:12px 0} figcaption{font-size:13px;color:var(--mut);text-align:center}
table{border-collapse:collapse;width:100%} td,th{border:1px solid var(--mut);padding:6px 8px}
.byline{color:var(--mut);font-family:-apple-system,sans-serif}
#bar{position:fixed;top:0;left:0;right:0;z-index:9;display:flex;gap:6px;align-items:center;justify-content:center;flex-wrap:wrap;padding:8px;background:var(--bar);font-family:-apple-system,sans-serif}
.btn{display:inline-block;padding:6px 10px;border-radius:8px;background:var(--btn);color:var(--fg);text-decoration:none;font-size:14px;border:0}
.btn.off{opacity:.35} button.btn{cursor:pointer}
#foot{display:flex;gap:6px;justify-content:center;flex-wrap:wrap;margin-top:32px;font-family:-apple-system,sans-serif}
</style></head>
<body class="$darkClass">
<div id="bar"><button class="btn" onclick="chgFont(-1)">A-</button><button class="btn" onclick="chgFont(1)">A+</button><button class="btn" onclick="document.body.classList.toggle('dark');window.__readerDark=document.body.classList.contains('dark')">🌙/☀️</button>$prev$next$kudos$comments$libraryBtn$original</div>
$head
$content
<div id="foot">$prev$next$kudos$comments$libraryBtn$original</div>
<script>
window.__readerFont=$fontSize; window.__readerDark=${if (isDark) "true" else "false"}; window.__readerInLibrary=${if (inLibrary) "true" else "false"};
function toggleLib(){window.__readerInLibrary=!window.__readerInLibrary;var t=window.__readerInLibrary?'★ 书库':'☆ 书库';document.querySelectorAll('#libBtn').forEach(function(b){b.textContent=t;});}
function chgFont(d){window.__readerFont=Math.max(14,Math.min(26,window.__readerFont+d));document.body.style.fontSize=window.__readerFont+'px';}
var __saved=$savedScroll;
if(__saved>0){[50,300,800,1600].forEach(function(t){setTimeout(function(){if(window.scrollY<__saved-40)window.scrollTo(0,__saved);},t);});}
</script>
</body></html>"""
}
