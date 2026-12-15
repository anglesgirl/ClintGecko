package com.jhaiian.clint.browser.home.search

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Provider URLs and CSS/path rules are ported from the current JavBrowser main-branch
 * registry/provider sources: https://github.com/anglesgirl/JavBrowser
 * ROU uses the source-defined default host and only accepts its documented ROU host family.
 */
internal data class HomeSearchSite(
    val id: String,
    val name: String,
    val host: String,
    val searchUrl: (String) -> String,
    val linkSelector: String,
    val cardSelector: String,
    val detailPath: Regex,
    val emptySelector: String
) {
    fun allowsUrl(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        if (url.scheme != "https" && url.scheme != "http") return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if ((url.scheme == "https" && url.port != 443) || (url.scheme == "http" && url.port != 80)) return false
        val candidate = url.host.lowercase(Locale.ROOT)
        val allowed = host.lowercase(Locale.ROOT)
        if (id == "rou_video" || id == "rou_series") {
            return candidate == "rou.video" || candidate.endsWith(".rou.video") ||
                Regex("^(?:www\\.)?rouv[a-z][0-9]+\\.xyz$").matches(candidate)
        }
        return candidate == allowed || candidate.endsWith(".$allowed")
    }
}

internal data class HomeSearchItem(
    val siteId: String,
    val siteName: String,
    val title: String,
    val url: String,
    val code: String? = null
)

internal enum class HomeSiteStatus { RUNNING, SUCCESS, EMPTY, NETWORK_ERROR, TIMEOUT, PARSE_ERROR }

internal data class HomeSiteResult(
    val site: HomeSearchSite,
    val status: HomeSiteStatus,
    val items: List<HomeSearchItem> = emptyList(),
    val message: String
)

/** Per-site work is cancellable; a slow or blocked provider never holds up other sites. */
internal class HomeUnifiedSearchRepository : AutoCloseable {
    private val workers: ExecutorService = Executors.newFixedThreadPool(8)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    internal class Task internal constructor() {
        @Volatile private var future: Future<*>? = null
        @Volatile private var call: Call? = null
        @Volatile var cancelled: Boolean = false
            private set

        internal fun attach(future: Future<*>) { this.future = future; if (cancelled) future.cancel(true) }
        internal fun attach(call: Call) { this.call = call; if (cancelled) call.cancel() }
        fun cancel() {
            cancelled = true
            call?.cancel()
            future?.cancel(true)
        }
    }

    fun search(query: String, site: HomeSearchSite, onResult: (HomeSiteResult) -> Unit): Task {
        val task = Task()
        task.attach(workers.submit {
            val result = try {
                if (task.cancelled || Thread.currentThread().isInterrupted) return@submit
                fetchAndParse(query.trim(), site, task)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@submit
            } catch (e: Exception) {
                if (task.cancelled || Thread.currentThread().isInterrupted) return@submit
                when (e) {
                    is SocketTimeoutException, is java.io.InterruptedIOException ->
                        HomeSiteResult(site, HomeSiteStatus.TIMEOUT, message = "连接超时，可重试")
                    is IOException -> HomeSiteResult(site, HomeSiteStatus.NETWORK_ERROR, message = "网络连接失败，可重试")
                    else -> HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "解析失败，网站结构可能已变更")
                }
            }
            if (!task.cancelled && !Thread.currentThread().isInterrupted) onResult(result)
        })
        return task
    }

    private fun fetchAndParse(query: String, site: HomeSearchSite, task: Task): HomeSiteResult {
        val normalized = normalizeCode(query) ?: query
        val requestUrl = site.searchUrl(normalized)
        if (!site.allowsUrl(requestUrl)) return HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "搜索网址不在允许的来源域名")
        val request = Request.Builder()
            .url(requestUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()
        var currentRequest = request
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            if (task.cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
            val call = client.newCall(currentRequest)
            task.attach(call)
            val response = call.execute()
            if (response.isRedirect) {
                val target = response.header("Location")?.let { response.request.url.resolve(it) }
                response.close()
                if (target == null) return HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "来源返回了无效的跳转地址")
                if (redirects >= MAX_REDIRECTS) return HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "来源跳转次数过多，已停止请求")
                if (!site.allowsUrl(target.toString())) return HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "来源跳转到不支持的域名，已停止请求")
                currentRequest = currentRequest.newBuilder().url(target).get().build()
                redirects++
                continue
            }
            return response.use responseUse@ {
                if (task.cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
                val finalUrl = response.request.url.toString()
                if (!site.allowsUrl(finalUrl)) return@responseUse HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "网站重定向到不支持的域名")
                if (response.code == 429) return@responseUse HomeSiteResult(site, HomeSiteStatus.NETWORK_ERROR, message = "网站暂时限制查询，请稍后重试")
                if (!response.isSuccessful) return@responseUse HomeSiteResult(site, HomeSiteStatus.NETWORK_ERROR, message = "网站返回 HTTP ${response.code}，可重试")
                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.isNotBlank() && !contentType.contains("html", ignoreCase = true)) {
                    return@responseUse HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "来源未返回 HTML 搜索页")
                }
                val body = response.body ?: return@responseUse HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "来源没有返回页面内容")
                if (body.contentLength() > MAX_HTML_BYTES.toLong()) return@responseUse HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "搜索页过大，已停止解析")
                var tooLarge = false
                val html = body.byteStream().use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        if (task.cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_HTML_BYTES) {
                            tooLarge = true
                            break
                        }
                        output.write(buffer, 0, count)
                    }
                    output.toString(Charsets.UTF_8.name())
                }
                if (tooLarge) return@responseUse HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "搜索页超过安全解析上限")
                parse(html, finalUrl, query, site)
            }
        }
        return HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "来源跳转次数过多，已停止请求")
    }

    private fun parse(html: String, baseUrl: String, originalQuery: String, site: HomeSearchSite): HomeSiteResult {
        val document = Jsoup.parse(html, baseUrl)
        val emptyText = document.select(site.emptySelector).text().lowercase(Locale.ROOT)
        if (emptyText.isNotBlank() && EMPTY_MARKERS.any { marker -> emptyText.contains(marker) }) {
            return HomeSiteResult(site, HomeSiteStatus.EMPTY, message = "来源明确提示没有搜索结果")
        }

        val queryCode = normalizeCode(originalQuery)
        val found = LinkedHashMap<String, HomeSearchItem>()
        document.select(site.linkSelector).forEach { anchor ->
            val url = anchor.absUrl("href")
            if (!site.allowsUrl(url)) return@forEach
            val parsed = url.toHttpUrlOrNull() ?: return@forEach
            if (!site.detailPath.matches(parsed.encodedPath)) return@forEach
            if (insideChrome(anchor)) return@forEach
            val card = closest(anchor, site.cardSelector) ?: anchor
            val title = sequenceOf(
                anchor.attr("title"),
                card.select(".title, .video-title, .video-name, .content-title, h2, h3, h4").text(),
                anchor.select("img[alt]").attr("alt"),
                card.select("img[alt]").attr("alt"),
                anchor.text()
            ).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (title.isBlank()) return@forEach
            val codeEvidence = if (site.id == "rou_video") card.select("span.truncate").text() else ""
            val code = extractCode("$title $url $codeEvidence")
            if (queryCode != null && code?.let(::compactCode) != compactCode(queryCode)) return@forEach
            found.putIfAbsent(parsed.newBuilder().fragment(null).build().toString(), HomeSearchItem(site.id, site.name, title, url, code))
        }
        if (found.isEmpty()) {
            val hadCandidateLinks = document.select(site.linkSelector).isNotEmpty()
            val codeMiss = queryCode != null && hadCandidateLinks
            return if (codeMiss) HomeSiteResult(site, HomeSiteStatus.EMPTY, message = "页面有结果，但没有符合的精确番号")
            else HomeSiteResult(site, HomeSiteStatus.PARSE_ERROR, message = "未找到可识别的结果卡片；可能需要网站验证或选择器已变更")
        }
        return HomeSiteResult(site, HomeSiteStatus.SUCCESS, found.values.toList(), "找到 ${found.size} 条结果")
    }

    private fun closest(element: Element, selector: String): Element? {
        var current: Element? = element
        while (current != null && current.tagName() !in setOf("body", "html")) {
            if (current.`is`(selector)) return current
            current = current.parent()
        }
        return null
    }

    private fun insideChrome(element: Element): Boolean {
        var current: Element? = element
        while (current != null) {
            if (current.tagName() in setOf("nav", "header", "footer") || current.hasClass("advertisement")) return true
            val style = current.attr("style").lowercase(Locale.ROOT).replace(" ", "")
            if (style.contains("display:none") || style.contains("visibility:hidden")) return true
            current = current.parent()
        }
        return false
    }

    override fun close() { workers.shutdownNow() }

    companion object {
        private const val MAX_HTML_BYTES = 3 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
        private const val ROU_DEFAULT_HOST = "rouvb1.xyz"
        private val EMPTY_MARKERS = listOf("no results", "no result", "未找到", "没有结果", "无结果", "検索結果がありません")
        private val fc2Code = Regex("(?i)^FC2[-_ ]*(?:PPV[-_ ]*)?(\\d{5,10})$")
        private val regularCode = Regex("(?i)^([A-Z]{2,10})[-_ ]?(\\d{1,10}(?:-\\d{2,5})?)$")
        private val codeInText = Regex("(?i)(?<![A-Z0-9])([A-Z]{2,10})[-_ ]?(\\d{1,10}(?:-\\d{2,5})?)(?![A-Z0-9])")
        private val fc2InText = Regex("(?i)(?<![A-Z0-9])FC2[-_ ]*(?:PPV[-_ ]*)?(\\d{5,10})(?![A-Z0-9])")

        private fun normalizeCode(input: String): String? {
            val value = input.trim()
            fc2Code.matchEntire(value)?.let { return "FC2-PPV-${it.groupValues[1]}" }
            regularCode.matchEntire(value)?.let { return "${it.groupValues[1].uppercase(Locale.ROOT)}-${it.groupValues[2]}" }
            return null
        }

        private fun extractCode(value: String): String? {
            fc2InText.find(value)?.let { return "FC2-PPV-${it.groupValues[1]}" }
            codeInText.find(value)?.let { return "${it.groupValues[1].uppercase(Locale.ROOT)}-${it.groupValues[2]}" }
            return null
        }

        private fun compactCode(value: String): String = value.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)

        private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
        private fun path(value: String): String = enc(value).replace("+", "%20")

        val sites: List<HomeSearchSite> = listOf(
            HomeSearchSite("missav", "MissAV", "missav.ws", { "https://missav.ws/search/${path(it)}" },
                ".thumbnail a[href], .video-item a[href]", ".thumbnail, .video-item",
                Regex("/(?!(?:search|tags?|categories|category|actresses|actors|makers|genres|login|register)/)(?:[a-z0-9-]{1,16}/)?(?=[a-z0-9-]*[0-9])[a-z0-9]+(?:-[a-z0-9]+)+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("jable", "Jable.TV", "jable.tv", { "https://jable.tv/search/${path(it)}/" },
                ".video-img-box a[href]", ".video-img-box", Regex("/videos/[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("avjoy", "AvJoy", "avjoy.me", { "https://avjoy.me/search/videos/${path(it)}" },
                ".content-row .content-info a[href]", ".content-row", Regex("/videos?/(?:[0-9]+/)?[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("pigav", "PigAV", "pigav.com", { "https://pigav.com/search?search=${enc(it)}&searchTarget=local" },
                ".video-item a[href], .video a[href], .thumbnail a[href], a[href*='/w/'], a[href*='/video/'], a[href*='/videos/']",
                ".video-item, .video, .thumbnail", Regex("/(?:w|videos?)/[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("avtoday", "AVToday", "avtoday.io", { "https://avtoday.io/search?s=${enc(it)}" },
                ".thumbnail a[href], .video-item a[href]", ".thumbnail, .video-item",
                Regex("/(?:[a-z0-9_-]+/)?videos?/[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("javhd", "JavHDPorn", "javhdporn.net", { "https://www.javhdporn.net/?s=${enc(it)}" },
                "article a[href], .video-item a[href]", "article, .video-item",
                Regex("/(?:videos?/|zh/(?:[^/]+/)?videos?/)?[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("7mmtv", "7MMTV", "7mmtv.sx", { "https://7mmtv.sx/zh/searchall_search/all/${path(it)}/1.html" },
                "a[href*='_content/']", ".video, .item, li, .thumbnail",
                Regex("/(?:[a-z]+/)?[a-z_]+_content/[0-9]+/[^/]+[.]html", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("avple", "Avple", "avple.tv", { "https://avple.tv/search?key=${enc(it)}" },
                "a[href*='/video/']", ".video-item, .video, .card", Regex("/video/[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("whos", "Whos.tv", "whos.tv", { "https://whos.tv/result?search=${enc(it)}" },
                "a[href*='/videos/']", ".video-item, .video, .card", Regex("/videos/[^/]+/?", RegexOption.IGNORE_CASE),
                ".search-results .no-results, .search-results .no-result"),
            HomeSearchSite("javday", "JAVDAY", "javday.app", { "https://javday.app/search/wd/${path(it)}/" },
                "a.videoBox[href]", ".videoBox", Regex("/videos/[^/]+/?", RegexOption.IGNORE_CASE), ".search-results .no-results"),
            HomeSearchSite("supjav", "SUPJAV", "supjav.com", { "https://supjav.com/?s=${enc(it)}" },
                ".post a.img[href], .post h3 a[href]", ".post", Regex("/(?:zh/|en/|ja/)?[0-9]+\\.html", RegexOption.IGNORE_CASE), ".no-results"),
            HomeSearchSite("javrate", "JavRate", "javrate.com", {
                "https://www.javrate.com/search/a%E7%89%87/${path(it.lowercase(Locale.ROOT))}/?tab=movie"
            }, ".mgn-item a.movie-card-link[href]", ".mgn-item",
                Regex("/movie/detail/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}\\.html", RegexOption.IGNORE_CASE),
                ".search-page .search-stats-detail"),
            HomeSearchSite("rou_video", "ROU · 影片", ROU_DEFAULT_HOST, { "https://$ROU_DEFAULT_HOST/search?q=${enc(it)}" },
                "main a.group[href^=/v/]", "a.group", Regex("/v/[A-Za-z0-9_-]+/?"), "main h2"),
            HomeSearchSite("rou_series", "ROU · 影集", ROU_DEFAULT_HOST, { "https://$ROU_DEFAULT_HOST/search?q=${enc(it)}&tab=series" },
                "main a.group[href^=/s/]", "a.group", Regex("/s/[A-Za-z0-9_-]+/?"), "main h2")
        )
    }
}
