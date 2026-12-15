package com.jhaiian.clint.browser.home.discovery

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import androidx.preference.PreferenceManager
import com.jhaiian.clint.browser.webview.ClintGecko
import com.jhaiian.clint.browser.webview.ClintWebView
import com.jhaiian.clint.browser.webview.ClintWebViewClient
import com.jhaiian.clint.mediacapture.MediaCaptureStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** Standalone native discovery surface. The host app owns navigation and opens returned URLs. */
class HomeDiscoveryActivity : AppCompatActivity() {
    private enum class Mode { SALES, NEW }
    private data class SaleItem(
        val rank: Int?, val title: String, val actress: String = "", val code: String = "",
        val maker: String = "", val detail: String = "", val imageUrl: String = "", val linkUrl: String = ""
    )
    private data class SalesSection(
        val id: String, val title: String, val period: String, val caveat: String, val sourceUrl: String,
        val items: List<SaleItem>, val error: String = ""
    )
    private data class ReleaseItem(val url: String, val thumb: String, val title: String, val date: String, val code: String)
    private data class Source(
        val id: String, val title: String, val period: String, val caveat: String, val url: String,
        val parse: (String) -> Pair<String, List<SaleItem>>
    )

    companion object {
        const val EXTRA_TAB = "com.jhaiian.clint.browser.home.discovery.TAB"
        private const val OPEN_URL_EXTRA = "clint.home.open_url"
        private const val SALES_PREFS = "clint_home_discovery_sales_v1"
        private const val RELEASE_PREFS = "clint_home_discovery_new_v1"
        private const val SALES_MAX_AGE = 24L * 60 * 60 * 1000
        private const val THREE_DAYS = 3L * 24 * 60 * 60 * 1000
        private const val MAX_PAGES = 4
        private const val MAX_REDIRECTS = 5
        private const val MAX_DISCOVERY_HTML_BYTES = 4L * 1024 * 1024
        private const val JAVTRAILERS = "https://javtrailers.com/ja/videos"
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var mode: Mode
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var list: RecyclerView
    private lateinit var refreshButton: Button
    private var releaseWebView: ClintWebView? = null
    private var releaseCaptureTabId: String? = null
    private var releaseScrapeActive = false
    private var generation = 0
    private var page = 0
    private var releasePageTimeout: Runnable? = null
    private val releaseItems = mutableListOf<ReleaseItem>()
    private val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.ENGLISH)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = when (intent.getStringExtra(EXTRA_TAB)) {
            "sales" -> Mode.SALES
            "new" -> Mode.NEW
            else -> {
                mode = Mode.SALES
                buildUi()
                showMessage("模式无效，请选择销量榜或近三日新片。", false)
                return
            }
        }
        buildUi()
        if (mode == Mode.SALES) openSales() else openReleases()
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(18, 20, 24))
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = button("返回").apply { setOnClickListener { finish() } }
        refreshButton = button("刷新").apply { setOnClickListener { if (mode == Mode.SALES) fetchSales() else startReleaseScrape() } }
        val title = text(if (mode == Mode.SALES) "销量榜" else "近三日新片", 20f, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            gravity = Gravity.CENTER
        }
        toolbar.addView(back); toolbar.addView(title); toolbar.addView(refreshButton)
        status = text("正在准备…", 13f).apply { setPadding(dp(2), dp(8), dp(2), dp(8)) }
        progress = ProgressBar(this).apply { visibility = View.GONE }
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@HomeDiscoveryActivity)
            itemAnimator = null
            setBackgroundColor(Color.TRANSPARENT)
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(52)))
        root.addView(status, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(4)))
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun openSales() {
        val cached = readSalesCache()
        if (cached != null) {
            showSales(cached.first)
            val age = System.currentTimeMillis() - cached.second
            status.text = "本地缓存 · ${timeLabel(cached.second)}" + if (age > SALES_MAX_AGE) " · 已过期，正在更新" else ""
            if (age > SALES_MAX_AGE) fetchSales()
        } else fetchSales()
    }

    private fun fetchSales() {
        val token = ++generation
        progress.visibility = View.VISIBLE
        refreshButton.isEnabled = false
        status.text = "正在依次读取 6 个公开榜单来源…"
        worker.execute {
            val sections = sources.map { source ->
                try {
                    val html = requestText(source.url, if (source.id == "tokyo") "AUTH_TYOKYOSYOTEN_LEPTON=1" else "")
                    val (period, items) = source.parse(html)
                    SalesSection(source.id, source.title, period.ifBlank { source.period }, source.caveat, source.url, items)
                } catch (e: Exception) {
                    SalesSection(source.id, source.title, "等待下次更新", source.caveat, source.url, emptyList(), cleanError(e))
                }
            }
            if (sections.any { it.items.isNotEmpty() }) saveSalesCache(sections)
            main.post {
                if (isFinishing || isDestroyed || token != generation) return@post
                progress.visibility = View.GONE
                refreshButton.isEnabled = true
                showSales(sections)
                val ok = sections.count { it.items.isNotEmpty() }
                status.text = when {
                    ok == 0 -> "暂时无法取得排行；可检查网络后重试。"
                    ok < sections.size -> "$ok / ${sections.size} 个来源可用；失败来源会显示原因。"
                    else -> "6 个来源已更新 · ${timeLabel(System.currentTimeMillis())}"
                }
            }
        }
    }

    private fun showSales(sections: List<SalesSection>) {
        val rows = mutableListOf<Any>()
        sections.forEach { section ->
            rows += section
            if (section.items.isEmpty()) rows += EmptySource(section.error.ifBlank { "该来源目前没有可显示数据。" }, section.sourceUrl)
            else rows.addAll(section.items.map { SaleRow(it, section.sourceUrl) })
        }
        list.adapter = RowsAdapter(rows)
    }

    private fun openReleases() {
        val cached = readReleaseCache()
        if (cached != null) {
            showReleases(cached.first)
            status.text = "近三日新片 · 今日缓存 · ${cached.first.size} 条"
        } else startReleaseScrape()
    }

    private fun startReleaseScrape() {
        val token = ++generation
        page = 0
        releaseItems.clear()
        releaseScrapeActive = true
        list.adapter = null
        destroyGeckoView()
        progress.visibility = View.VISIBLE
        refreshButton.isEnabled = false
        status.text = "正在载入 JavTrailers 页面…"
        val view = ClintWebView(this, isPrivate = true).apply {
            alpha = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isFocusable = false
            isFocusableInTouchMode = false
        }
        val tabId = "home-discovery-${System.identityHashCode(view)}"
        view.navigationRequestGuard = { requestedUrl, _ ->
            val allowed = requestedUrl == "about:blank" || isJavTrailersVideosPage(requestedUrl)
            if (!allowed) main.post {
                finishReleaseScrape(token, "页面跳转到非 JavTrailers 新片列表地址，已停止提取。")
            }
            allowed
        }
        view.webViewClient = ClintWebViewClient(
            prefs = PreferenceManager.getDefaultSharedPreferences(this),
            isActive = { true },
            onPageFinishedCallback = { url -> onReleasePageFinished(view, url, token) },
            getTabId = { tabId },
            isIncognito = { true },
            onLeaveLinkScope = { url -> !isJavTrailersVideosPage(url) }
        )
        releaseWebView = view
        releaseCaptureTabId = tabId
        root.addView(view, LinearLayout.LayoutParams(dp(1), dp(1)))
        loadReleasePage(1, token)
    }

    private fun onReleasePageFinished(view: ClintWebView, url: String, token: Int) {
        if (token != generation || !releaseScrapeActive || releaseWebView !== view) return
        if (!isJavTrailersVideosPage(url)) {
            finishReleaseScrape(token, "页面地址不是 JavTrailers 新片列表，已停止提取。")
            return
        }
        val expectedPage = page
        status.text = "第 $expectedPage 页：等待页面渲染…"
        main.postDelayed({
            if (token != generation || !releaseScrapeActive || releaseWebView !== view || page != expectedPage) return@postDelayed
            status.text = "第 $expectedPage 页：启用“本日新片”筛选…"
            view.evaluateJavascript("(function(){var sw=document.getElementById('flexSwitchCheckDefault');if(sw&&!sw.checked)sw.click();return true;})()") { result ->
                main.post {
                    if (token != generation || !releaseScrapeActive || releaseWebView !== view || page != expectedPage) return@post
                    if (result == null || result == "null") {
                        finishReleaseScrape(token, "无法读取新片页面内容，请稍后重试。")
                    } else {
                        main.postDelayed({
                            if (token == generation && releaseScrapeActive && releaseWebView === view && page == expectedPage) {
                                extractReleasePage(view, token)
                            }
                        }, 1500)
                    }
                }
            }
        }, 1500)
    }

    private fun loadReleasePage(next: Int, token: Int) {
        if (token != generation) return
        page = next
        status.text = "正在载入第 $next 页…"
        releasePageTimeout?.let { main.removeCallbacks(it) }
        val timeout = Runnable {
            if (token == generation && page == next) finishReleaseScrape(token, "第 $next 页加载超时，请检查网络后刷新。")
        }
        releasePageTimeout = timeout
        main.postDelayed(timeout, 45_000)
        val url = if (next == 1) JAVTRAILERS else "$JAVTRAILERS?page=$next"
        releaseWebView?.loadUrl(url)
    }

    private fun extractReleasePage(view: ClintWebView, token: Int) {
        val expectedPage = page
        status.text = "第 $page 页：提取列表…"
        val js = """(function(){var items=[];document.querySelectorAll('section.videos-list .video-link').forEach(function(link){var href=link.getAttribute('href')||'';var img=link.querySelector('.video-image');var titleEl=link.querySelector('.vid-title');var dateEl=link.querySelector('small.text-muted');var alt=img?(img.getAttribute('alt')||''):'';var code=alt.replace(/ jav${'$'}/i,'').trim().toUpperCase();var src=img?(img.getAttribute('src')||''):'';var thumb=src.startsWith('data:')?(img.getAttribute('data-src')||''):src;thumb=thumb.replace('ps.jpg','pl.jpg');if(href)items.push({url:new URL(href,location.origin).href,thumb:thumb,title:titleEl?titleEl.textContent.trim():'',date:dateEl?dateEl.textContent.trim():'',code:code});});return items;})()"""
        view.evaluateJavascript(js) { value ->
            main.post {
                if (token != generation || !releaseScrapeActive || releaseWebView !== view || page != expectedPage) return@post
                val parsed = runCatching {
                    val array = JSONArray(value ?: error("evaluation returned no data"))
                    (0 until array.length()).mapNotNull { i ->
                        val o = array.getJSONObject(i)
                        val url = o.optString("url")
                        if (!isAllowedJavTrailersUrl(url)) null else ReleaseItem(url, o.optString("thumb"), o.optString("title"), o.optString("date"), o.optString("code"))
                    }
                }.getOrElse {
                    finishReleaseScrape(token, "无法解析新片页面内容，请稍后重试。")
                    return@post
                }
                val now = System.currentTimeMillis()
                val recent = parsed.filter { item -> isWithinThreeDays(item.date, now) }
                releaseItems.addAll(recent)
                val lastIsRecent = parsed.lastOrNull()?.let { isWithinThreeDays(it.date, now) } == true
                if (lastIsRecent && page < MAX_PAGES && parsed.isNotEmpty()) loadReleasePage(page + 1, token)
                else finishReleaseScrape(token, null)
            }
        }
    }

    private fun isWithinThreeDays(value: String, now: Long): Boolean {
        return try {
            val time = dateFormat.parse(value)?.time ?: return false
            time <= now && now - time <= THREE_DAYS
        } catch (_: Exception) { false }
    }

    private fun isAllowedJavTrailersUrl(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 8192 || raw.any { it.code < 0x20 || it.code == 0x7f }) return false
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            host in setOf("javtrailers.com", "www.javtrailers.com") &&
            (uri.port == -1 || uri.port == 443) && uri.userInfo == null
    }

    private fun isJavTrailersVideosPage(raw: String): Boolean {
        if (!isAllowedJavTrailersUrl(raw)) return false
        return Uri.parse(raw).path?.trimEnd('/') == "/ja/videos"
    }

    private fun isSafeHttpUrl(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 8192 || raw.any { it.code < 0x20 || it.code == 0x7f }) return false
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        return (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
            !uri.host.isNullOrBlank() && uri.userInfo == null
    }

    private fun finishReleaseScrape(token: Int, error: String?) {
        if (token != generation || !releaseScrapeActive || isFinishing || isDestroyed) return
        releaseScrapeActive = false
        releasePageTimeout?.let { main.removeCallbacks(it) }
        releasePageTimeout = null
        progress.visibility = View.GONE
        refreshButton.isEnabled = true
        destroyGeckoView()
        val distinct = releaseItems.distinctBy { it.url }
        if (distinct.isNotEmpty()) {
            saveReleaseCache(distinct)
            showReleases(distinct)
            status.text = "近三日新片 · ${distinct.size} 条"
        } else {
            list.adapter = null
            status.text = error ?: "近三日内没有可显示的新片。可稍后刷新；日期以来源页面为准。"
        }
    }

    private fun showReleases(items: List<ReleaseItem>) {
        list.adapter = RowsAdapter(items)
    }

    private fun destroyGeckoView() {
        val view = releaseWebView
        releaseWebView = null
        releaseCaptureTabId?.let { MediaCaptureStore.removeTab(it) }
        releaseCaptureTabId = null
        if (view != null) (view.parent as? ViewGroup)?.removeView(view)
        runCatching { view?.stopLoading() }
        runCatching { view?.destroy() }
    }

    private fun requestText(url: String, cookie: String = ""): String {
        if (!isSafeHttpUrl(url)) error("来源网址无效")
        val initialHost = Uri.parse(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.")
            ?: error("来源网址缺少主机名")
        if (!isSameSiteUrl(url, initialHost)) error("来源网址不在允许的站点域名")
        val response = try {
            ClintGecko.fetchHomepageHtmlBlocking(
                rawUrl = url,
                allowedRoot = initialHost,
                cookie = cookie,
                userAgent = USER_AGENT,
                maxBytes = MAX_DISCOVERY_HTML_BYTES.toInt(),
                maxRedirects = MAX_REDIRECTS,
                timeoutMs = 25000L
            )
        } catch (e: Exception) {
            val reason = e.message.orEmpty()
            when {
                reason.endsWith("redirect-blocked") -> error("来源跳转到不支持的域名，已阻止请求")
                reason.endsWith("redirect-limit") -> error("来源跳转次数过多，已停止请求")
                reason.endsWith("too-large") -> error("来源页面超过解析上限")
                reason.endsWith("request-policy") -> error("Gecko 请求未通过来源校验，已停止解析")
                else -> throw e
            }
        }
        if (!isSameSiteUrl(response.finalUrl, initialHost)) error("来源跳转到不支持的域名，已停止请求")
        if (response.status !in 200..299) error("来源返回 HTTP ${response.status}")
        if (response.contentType.isNotBlank() && !response.contentType.contains("html", ignoreCase = true)) {
            error("来源未返回 HTML 页面")
        }
        if (response.html.isBlank()) error("来源没有返回页面内容")
        return response.html
    }

    private fun isSameSiteUrl(raw: String, rootHost: String): Boolean {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        val root = rootHost.lowercase(Locale.ROOT).removePrefix("www.")
        return scheme in setOf("http", "https") &&
            (uri.port == -1 || (scheme == "https" && uri.port == 443) || (scheme == "http" && uri.port == 80)) &&
            uri.userInfo == null &&
            (host == root || host == "www.$root" || host.endsWith(".$root"))
    }

    private val sources: List<Source> = listOf(
        Source("proclivity", "Proclivity-DB｜FANZA 女优月榜", "最新月榜", "保存 FANZA 官方月间女优排名的历史数据；不是公开的精确销量。", "https://proclivity-db.com/", ::parseProclivity),
        Source("neoero", "neoero｜FANZA 作品趋势", "最新月榜", "根据 FANZA 每日名次进行的独立汇总，适合观察当月热门作品。", "https://neoero.net/", ::parseNeoero),
        Source("mgs", "MGS｜作品月榜", "最新月榜", "MGS 可能限制部分地区访问；此处读取公开月榜整理并链接到商品页。", "https://shiroutowiki.work/ranking/", ::parseMgs),
        Source("nobunaga", "信长书店｜实体 DVD 月榜", "最新月榜", "关西实体渠道；官方文章有时只以文字公开 Top 20 中的部分名次。", "https://www.e-nobunaga.com/blog/dvd/", ::parseNobunaga),
        Source("tokyo", "东京书店｜实体 DVD 月榜", "最新月榜", "广岛地方实体渠道公布的每月店头销售实绩。", "https://tyokyosyoten-lepton.com/adult_dvd_ranking/", ::parseTokyo),
        Source("kaitori", "買取りまっくす｜店头销售榜", "来源未标期间", "关西／西日本各分店公开的店头排行；来源未标明精确统计期间。原站当前使用 HTTP；Clint 若按 cleartext policy 拒绝连接，本页不会放宽该策略。", "http://www.kaitorimax.com/ranking/ranking.html", ::parseKaitori)
    )

    private fun parseProclivity(html: String): Pair<String, List<SaleItem>> {
        val doc = Jsoup.parse(html, "https://proclivity-db.com/")
        val period = doc.selectFirst("p:matches(\\d{4}年\\d{1,2}月度ランキング)")?.text()?.let { Regex("(\\d{4}年\\d{1,2}月度)").find(it)?.value } ?: "最新月榜"
        val items = doc.select("table.ranking-table tbody tr").mapNotNull { row ->
            val cells = row.select("td"); val rank = cells.getOrNull(0)?.text()?.toIntOrNull() ?: return@mapNotNull null
            val actress = cells.getOrNull(1)?.text()?.trim().orEmpty()
            SaleItem(rank, actress, actress = actress, detail = "上月变化：${cells.getOrNull(2)?.text().orEmpty()}　历史最高：${cells.getOrNull(3)?.text().orEmpty()}", linkUrl = cells.getOrNull(1)?.selectFirst("a")?.absUrl("href").orEmpty())
        }.take(100)
        require(items.isNotEmpty()) { "找不到榜单字段，来源可能已改版" }
        return period to items
    }

    private fun parseNeoero(html: String): Pair<String, List<SaleItem>> {
        val home = Jsoup.parse(html, "https://neoero.net/")
        val link = home.select("a[href]").firstOrNull { it.text().contains("セクシービデオランキング") && it.attr("href").contains("/article/") && isSameSiteUrl(it.absUrl("href"), "neoero.net") }?.absUrl("href") ?: error("找不到最新作品榜链接")
        val doc = Jsoup.parse(requestText(link), link)
        val heading = doc.selectFirst("h1")?.text().orEmpty()
        val period = Regex("\\d{4}年\\d{1,2}月").find(heading)?.value ?: "最新月榜"
        val items = doc.select("li.video-item").mapIndexedNotNull { index, row ->
            val title = row.selectFirst(".title-text")?.text()?.trim().orEmpty(); if (title.isBlank()) return@mapIndexedNotNull null
            val rank = Regex("\\d+").find(row.selectFirst(".ranking-badge")?.text().orEmpty())?.value?.toIntOrNull() ?: index + 1
            val actress = row.selectFirst(".info .name")?.text()?.replace("出演：", "")?.trim().orEmpty()
            val product = row.select("a[href]").firstOrNull { isVendorProductUrl(it.absUrl("href")) }
            val code = extractCode(row.select("a[href], iframe[src]").joinToString(" ") { it.absUrl(if (it.hasAttr("href")) "href" else "src") })
            SaleItem(rank, title, actress, code, imageUrl = row.selectFirst(".thumbnail img")?.absUrl("src").orEmpty(), linkUrl = product?.absUrl("href")?.takeIf { it.isNotBlank() } ?: link)
        }.take(20)
        require(items.isNotEmpty()) { "找不到作品列，来源可能已改版" }
        return (period + if (heading.contains("暫定")) "（暂定）" else "") to items
    }

    private fun parseMgs(html: String): Pair<String, List<SaleItem>> {
        val archive = Jsoup.parse(html, "https://shiroutowiki.work/ranking/")
        val link = archive.select("a[href]").firstOrNull { it.text().contains("MGS動画 月間ランキング") && isSameSiteUrl(it.absUrl("href"), "shiroutowiki.work") }?.absUrl("href") ?: error("找不到最新 MGS 月榜")
        val doc = Jsoup.parse(requestText(link), link)
        val heading = doc.selectFirst("h1")?.text().orEmpty()
        val period = Regex("\\d{4}年\\d{2}月").find(heading)?.value ?: "最新月榜"
        val items = doc.select("table.product-data-table tbody tr").mapNotNull { row ->
            val cells = row.select("td"); if (cells.size < 4) return@mapNotNull null
            val rank = Regex("(\\d+)位").find(cells[1].text())?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
            val anchor = cells[1].selectFirst("a[href]")
            SaleItem(rank, anchor?.text()?.trim().orEmpty(), cells[2].text(), cells[3].text(), cells.getOrNull(4)?.text().orEmpty(), cells.getOrNull(6)?.text().orEmpty(), cells[0].selectFirst("img")?.absUrl("src").orEmpty(), anchor?.absUrl("href").orEmpty())
        }.take(50)
        require(items.isNotEmpty()) { "找不到 MGS 作品列" }
        return period to items
    }

    private fun parseNobunaga(html: String): Pair<String, List<SaleItem>> {
        val archive = Jsoup.parse(html, "https://www.e-nobunaga.com/blog/dvd/")
        val link = archive.select("a[href]").firstOrNull { it.text().contains("信長書店グループDVDランキング") && isSameSiteUrl(it.absUrl("href"), "e-nobunaga.com") }?.absUrl("href") ?: error("找不到最新信长书店月榜")
        val doc = Jsoup.parse(requestText(link), link)
        val heading = doc.selectFirst("h1")?.text().orEmpty()
        val period = Regex("\\d{1,2}月発表").find(heading)?.value ?: "最新月榜"
        val items = mutableListOf<SaleItem>()
        doc.select(".entrybody h1, .entrybody h2, article h1").forEach { marker ->
            val rank = Regex("第[ 　]*([0-9０-９]+)位").find(marker.text())?.groupValues?.get(1)?.toAsciiDigits()?.toIntOrNull() ?: return@forEach
            var cursor: Element? = marker.nextElementSibling(); var title = ""; var image = ""; var info = ""
            repeat(6) { if (cursor != null) {
                if (title.isBlank() && cursor.tagName() in listOf("h1", "h2", "h3")) title = cursor.text()
                if (image.isBlank()) image = cursor.selectFirst("img")?.absUrl("src").orEmpty()
                if (cursor.tagName() == "p") info += " " + cursor.text()
                cursor = cursor.nextElementSibling()
            } }
            if (title.isNotBlank()) items += SaleItem(rank, title, code = Regex("品番[：:]\\s*([A-Za-z0-9-]+)").find(info)?.groupValues?.get(1).orEmpty(), maker = Regex("メーカー[：:]\\s*([^　 ]+)").find(info)?.groupValues?.get(1).orEmpty(), imageUrl = image, linkUrl = link)
        }
        require(items.isNotEmpty()) { "找不到信长书店名次" }
        return period to items.distinctBy { it.rank }.sortedBy { it.rank }
    }

    private fun parseTokyo(html: String): Pair<String, List<SaleItem>> {
        val doc = Jsoup.parse(html, "https://tyokyosyoten-lepton.com/adult_dvd_ranking/")
        val items = doc.select("#sec1 .rows .list").mapIndexedNotNull { index, row ->
            val title = row.selectFirst(".body .title")?.text()?.trim().orEmpty(); if (title.isBlank()) return@mapIndexedNotNull null
            val fields = mutableMapOf<String, String>()
            row.select(".body .info dl").forEach { dl -> fields[dl.selectFirst("dt")?.text().orEmpty()] = dl.selectFirst("dd")?.text().orEmpty() }
            val image = row.selectFirst(".img > img")?.absUrl("src").orEmpty()
            val rank = Regex("\\d+").find(row.selectFirst(".ranking")?.text().orEmpty())?.value?.toIntOrNull() ?: index + 1
            SaleItem(rank, title, fields["出演者"].orEmpty(), extractCode(image), fields["メーカー"].orEmpty(), fields["発売日"].orEmpty(), image, "https://tyokyosyoten-lepton.com/adult_dvd_ranking/")
        }.take(20)
        require(items.isNotEmpty()) { "无法访问榜单（可能需要站点年龄确认），或页面结构已改变" }
        return "最新月榜" to items
    }

    private fun parseKaitori(html: String): Pair<String, List<SaleItem>> {
        val doc = Jsoup.parse(html, "http://www.kaitorimax.com/ranking/ranking.html")
        val items = doc.select("#list tbody tr").mapNotNull { row ->
            val rank = row.select("td.rank img[alt]").mapNotNull { Regex("(\\d+)位").find(it.attr("alt"))?.groupValues?.get(1)?.toIntOrNull() }.firstOrNull() ?: return@mapNotNull null
            val cover = row.selectFirst("td.photo img[src*=week_ranking]") ?: return@mapNotNull null
            val title = cover.attr("alt").replace(Regex("width=.*$"), "").trim()
            val link = row.selectFirst("td.txt h3 a[href]")?.absUrl("href").orEmpty()
            val detail = row.selectFirst("td.txt")?.ownText()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            SaleItem(rank, title.ifBlank { "第 $rank 名作品" }, code = extractCode(link), detail = detail, imageUrl = cover.absUrl("src"), linkUrl = link)
        }.distinctBy { it.rank }.sortedBy { it.rank }.take(10)
        require(items.isNotEmpty()) { "找不到店头排行榜" }
        return "当前公开榜（来源未标期间）" to items
    }

    private inner class RowsAdapter(private val rows: List<Any>) : RecyclerView.Adapter<RowHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder = RowHolder(
            LinearLayout(this@HomeDiscoveryActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setBackgroundColor(if (viewType == 1) Color.rgb(30, 33, 39) else Color.rgb(24, 27, 32))
                layoutParams = RecyclerView.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
            }
        )
        override fun getItemViewType(position: Int) = if (rows[position] is SalesSection) 1 else 0
        override fun onBindViewHolder(holder: RowHolder, position: Int) = holder.bind(rows[position])
    }

    private inner class RowHolder(private val box: LinearLayout) : RecyclerView.ViewHolder(box) {
        fun bind(row: Any) {
            box.removeAllViews()
            when (row) {
                is SalesSection -> {
                    box.addView(text(row.title, 16f, true))
                    box.addView(text("${row.period} · ${row.caveat}" + if (row.error.isNotBlank()) "\n暂不可用：${row.error}" else "", 12f).apply { setPadding(0, dp(5), 0, 0) })
                    box.setOnClickListener { openUrl(row.sourceUrl) }
                    box.contentDescription = "打开来源：${row.title}"
                }
                is SaleRow -> {
                    val item = row.item
                    box.addView(text("${item.rank?.let { "#$it  " }.orEmpty()}${item.title.ifBlank { "（无标题）" }}", 15f, true))
                    val meta = listOfNotNull(item.actress.takeIf { it.isNotBlank() }?.let { "出演：$it" }, item.code.takeIf { it.isNotBlank() }?.let { "番号：$it" }, item.maker.takeIf { it.isNotBlank() }?.let { "片商：$it" }, item.detail.takeIf { it.isNotBlank() }).joinToString(" · ")
                    if (meta.isNotBlank()) box.addView(text(meta, 12f).apply { setPadding(0, dp(5), 0, 0) })
                    box.setOnClickListener { openUrl(item.linkUrl.ifBlank { row.sourceUrl }) }
                }
                is EmptySource -> {
                    box.addView(text(row.message, 13f))
                    box.setOnClickListener { openUrl(row.sourceUrl) }
                }
                is ReleaseItem -> {
                    box.addView(text(row.title.ifBlank { "（无标题）" }, 15f, true))
                    box.addView(text(listOf(row.code, row.date).filter { it.isNotBlank() }.joinToString("  "), 12f).apply { setPadding(0, dp(5), 0, 0) })
                    box.setOnClickListener { openUrl(row.url) }
                }
            }
        }
    }

    private data class SaleRow(val item: SaleItem, val sourceUrl: String)
    private data class EmptySource(val message: String, val sourceUrl: String)

    private fun openUrl(url: String) {
        if (!isSafeHttpUrl(url)) return
        setResult(Activity.RESULT_OK, Intent().putExtra(OPEN_URL_EXTRA, url))
        finish()
    }

    private fun isVendorProductUrl(raw: String): Boolean {
        if (!isSafeHttpUrl(raw)) return false
        val host = Uri.parse(raw).host?.lowercase(Locale.ROOT) ?: return false
        return listOf("mgstage.com", "dmm.co.jp").any { host == it || host.endsWith(".$it") }
    }

    private fun showMessage(message: String, busy: Boolean) {
        status.text = message
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        list.adapter = null
    }

    private fun saveSalesCache(sections: List<SalesSection>) {
        val array = JSONArray()
        sections.forEach { s -> array.put(JSONObject().apply {
            put("id", s.id); put("title", s.title); put("period", s.period); put("caveat", s.caveat); put("url", s.sourceUrl); put("error", s.error)
            put("items", JSONArray().apply { s.items.forEach { i -> put(JSONObject().apply {
                put("rank", i.rank ?: JSONObject.NULL); put("title", i.title); put("actress", i.actress); put("code", i.code); put("maker", i.maker); put("detail", i.detail); put("image", i.imageUrl); put("url", i.linkUrl)
            }) } })
        }) }
        getSharedPreferences(SALES_PREFS, Context.MODE_PRIVATE).edit().putString("data", array.toString()).putLong("time", System.currentTimeMillis()).apply()
    }

    private fun readSalesCache(): Pair<List<SalesSection>, Long>? = runCatching {
        val prefs = getSharedPreferences(SALES_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("data", null) ?: return null
        val array = JSONArray(raw)
        val rows = (0 until array.length()).map { n ->
            val s = array.getJSONObject(n); val its = s.getJSONArray("items")
            SalesSection(s.getString("id"), s.getString("title"), s.getString("period"), s.getString("caveat"), s.getString("url"),
                (0 until its.length()).map { j -> its.getJSONObject(j).let { i -> SaleItem(if (i.isNull("rank")) null else i.getInt("rank"), i.optString("title"), i.optString("actress"), i.optString("code"), i.optString("maker"), i.optString("detail"), i.optString("image"), i.optString("url")) } }, s.optString("error"))
        }
        rows to prefs.getLong("time", 0L)
    }.getOrNull()

    private fun saveReleaseCache(items: List<ReleaseItem>) {
        val array = JSONArray()
        items.forEach { i -> array.put(JSONObject().put("url", i.url).put("thumb", i.thumb).put("title", i.title).put("date", i.date).put("code", i.code)) }
        getSharedPreferences(RELEASE_PREFS, Context.MODE_PRIVATE).edit().putString("date", SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())).putString("data", array.toString()).apply()
    }

    private fun readReleaseCache(): Pair<List<ReleaseItem>, Long>? = runCatching {
        val prefs = getSharedPreferences(RELEASE_PREFS, Context.MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        if (prefs.getString("date", null) != today) return null
        val array = JSONArray(prefs.getString("data", "[]"))
        val items = (0 until array.length()).map { i -> array.getJSONObject(i).let { ReleaseItem(it.optString("url"), it.optString("thumb"), it.optString("title"), it.optString("date"), it.optString("code")) } }.filter { it.url.isNotBlank() }
        if (items.isEmpty()) return null
        items to System.currentTimeMillis()
    }.getOrNull()

    private fun extractCode(value: String): String {
        val raw = Regex("(?:cid=|product_detail/)([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE).find(value)?.groupValues?.get(1)
            ?: Regex("/([A-Za-z]{2,10})[-_]?([0-9]{3,5})(?:ps)?\\.", RegexOption.IGNORE_CASE).find(value)?.let { "${it.groupValues[1]}-${it.groupValues[2]}" }
            ?: return ""
        val cleaned = raw.removePrefix("1").removeSuffix("ps").removeSuffix("PS")
        val parts = Regex("([A-Za-z]+)[-_]?(\\d{3,5})").find(cleaned) ?: return cleaned.uppercase(Locale.ROOT)
        return "${parts.groupValues[1].uppercase(Locale.ROOT)}-${parts.groupValues[2]}"
    }

    private fun String.toAsciiDigits(): String = map { c -> if (c in '０'..'９') ('0'.code + c.code - '０'.code).toChar() else c }.joinToString("")
    private fun cleanError(error: Exception): String = (error.message ?: error.javaClass.simpleName).take(120)
    private fun timeLabel(time: Long) = SimpleDateFormat("MM-dd HH:mm", Locale.SIMPLIFIED_CHINESE).format(Date(time))
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.rgb(235, 237, 240)); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun button(label: String) = Button(this).apply {
        text = label; textSize = 12f; isAllCaps = false; setTextColor(Color.WHITE)
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(49, 55, 64))
    }

    override fun onDestroy() {
        generation++
        releaseScrapeActive = false
        main.removeCallbacksAndMessages(null)
        destroyGeckoView()
        worker.shutdownNow()
        super.onDestroy()
    }
}
