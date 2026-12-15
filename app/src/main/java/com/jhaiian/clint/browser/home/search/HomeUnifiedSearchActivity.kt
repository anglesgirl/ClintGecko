package com.jhaiian.clint.browser.home.search

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** Native, self-contained unified search surface; the host app owns opening the returned URL. */
class HomeUnifiedSearchActivity : AppCompatActivity() {
    companion object {
        const val QUERY = "com.jhaiian.clint.browser.home.search.QUERY"
        const val OPEN_URL_EXTRA = "clint.home.open_url"
        private const val STATE_QUERY = "home_unified_search_query"
        private const val MAX_VISIBLE_RESULTS = 20
    }

    private lateinit var queryInput: EditText
    private lateinit var summary: TextView
    private lateinit var progress: ProgressBar
    private lateinit var siteList: LinearLayout
    private val siteChecks = linkedMapOf<String, CheckBox>()
    private val siteStatusViews = linkedMapOf<String, TextView>()
    private val siteResultsViews = linkedMapOf<String, LinearLayout>()
    private val siteRetryButtons = linkedMapOf<String, Button>()
    private val siteResults = linkedMapOf<String, HomeSiteResult>()
    private val tasks = linkedMapOf<String, HomeUnifiedSearchRepository.Task>()
    private lateinit var repository: HomeUnifiedSearchRepository
    private var generation = 0
    private var activeQuery = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = HomeUnifiedSearchRepository()
        buildScreen()

        val initial = savedInstanceState?.getString(STATE_QUERY)
            ?: intent.getStringExtra(QUERY).orEmpty()
        queryInput.setText(initial)
        if (initial.isNotBlank()) queryInput.post { startSearch() }
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
            setBackgroundColor(Color.rgb(16, 17, 20))
        }

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toolbar.addView(button("返回", compact = true).apply { setOnClickListener { finish() } },
            LinearLayout.LayoutParams(dp(64), dp(46)))
        toolbar.addView(text("多站搜索", 20f, bold = true).apply { setPadding(dp(12), 0, 0, 0) },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(toolbar)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        queryInput = EditText(this).apply {
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(256))
            textSize = 16f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(150, 153, 160))
            hint = "输入番号或关键词"
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(12), 0, dp(12), 0)
            background = rounded(Color.rgb(35, 37, 42), dp(10))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) { startSearch(); true } else false
            }
        }
        searchRow.addView(queryInput, LinearLayout.LayoutParams(0, dp(48), 1f))
        searchRow.addView(button("搜索").apply { setOnClickListener { startSearch() } },
            LinearLayout.LayoutParams(dp(78), dp(48)).apply { marginStart = dp(8) })
        searchRow.addView(button("刷新", compact = true).apply { setOnClickListener { startSearch() } },
            LinearLayout.LayoutParams(dp(66), dp(48)).apply { marginStart = dp(6) })
        root.addView(searchRow)

        root.addView(text("搜索来源", 13f, bold = true).apply {
            setTextColor(Color.rgb(190, 193, 200))
            setPadding(dp(2), dp(10), 0, dp(4))
        })
        val siteScroller = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val checksRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        HomeUnifiedSearchRepository.sites.forEach { site ->
            val check = CheckBox(this).apply {
                text = site.name
                textSize = 12f
                setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(Color.rgb(130, 170, 255))
                isChecked = true
                setPadding(0, 0, dp(12), 0)
            }
            siteChecks[site.id] = check
            checksRow.addView(check, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)))
        }
        siteScroller.addView(checksRow)
        root.addView(siteScroller)

        val selectionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        selectionRow.addView(button("全選", compact = true).apply {
            setOnClickListener { siteChecks.values.forEach { it.isChecked = true } }
        }, LinearLayout.LayoutParams(dp(72), dp(38)).apply { marginEnd = dp(8) })
        selectionRow.addView(button("全不選", compact = true).apply {
            setOnClickListener { siteChecks.values.forEach { it.isChecked = false } }
        }, LinearLayout.LayoutParams(dp(80), dp(38)))
        root.addView(selectionRow)

        summary = text("输入内容后搜索；各来源将并行查询。", 13f).apply {
            setTextColor(Color.rgb(190, 193, 200))
            setPadding(dp(2), dp(10), dp(2), dp(4))
        }
        root.addView(summary)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = ProgressBar.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(3)))

        val scroller = ScrollView(this).apply { isFillViewport = true }
        siteList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(18))
        }
        scroller.addView(siteList)
        root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun startSearch() {
        val query = queryInput.text.toString().trim()
        if (query.isBlank()) {
            Toast.makeText(this, "请输入番号或关键词", Toast.LENGTH_SHORT).show()
            queryInput.requestFocus()
            return
        }
        val selected = HomeUnifiedSearchRepository.sites.filter { siteChecks[it.id]?.isChecked == true }
        if (selected.isEmpty()) {
            Toast.makeText(this, "请至少选择一个搜索来源", Toast.LENGTH_SHORT).show()
            return
        }

        generation++
        activeQuery = query
        cancelTasks()
        siteResults.clear()
        siteStatusViews.clear()
        siteResultsViews.clear()
        siteRetryButtons.clear()
        siteList.removeAllViews()

        selected.forEach { site -> addSiteCard(site, "等待查询", emptyList(), retryEnabled = false) }
        progress.visibility = ProgressBar.VISIBLE
        updateSummary()
        val thisGeneration = generation
        selected.forEach { site -> runSite(site, thisGeneration) }
        hideKeyboard()
    }

    private fun runSite(site: HomeSearchSite, expectedGeneration: Int) {
        tasks.remove(site.id)?.cancel()
        siteResults.remove(site.id)
        siteStatusViews[site.id]?.apply { text = "查询中…"; setTextColor(Color.rgb(255, 213, 100)) }
        siteRetryButtons[site.id]?.isEnabled = false
        updateSummary()
        val task = repository.search(activeQuery, site) { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != expectedGeneration || tasks[site.id]?.cancelled != false) return@runOnUiThread
                tasks.remove(site.id)
                siteResults[site.id] = result
                renderSiteResult(result)
                updateSummary()
            }
        }
        tasks[site.id] = task
    }

    private fun addSiteCard(site: HomeSearchSite, initialStatus: String, items: List<HomeSearchItem>, retryEnabled: Boolean) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(Color.rgb(27, 29, 34), dp(12), Color.rgb(48, 51, 58))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(text(site.name, 15f, bold = true).apply { setTextColor(Color.WHITE) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val openSite = button("原站", compact = true).apply {
            setOnClickListener { openResult(site, site.searchUrl(activeQuery)) }
        }
        header.addView(openSite, LinearLayout.LayoutParams(dp(56), dp(36)).apply { marginEnd = dp(4) })
        val retry = button("重试", compact = true).apply {
            isEnabled = retryEnabled
            setOnClickListener { runSite(site, generation) }
        }
        header.addView(retry, LinearLayout.LayoutParams(dp(62), dp(36)))
        card.addView(header)

        val status = text(initialStatus, 12f).apply {
            setTextColor(Color.rgb(171, 175, 184))
            setPadding(0, dp(4), 0, dp(6))
        }
        card.addView(status)
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(results)
        siteList.addView(card, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(9)
        })
        siteStatusViews[site.id] = status
        siteResultsViews[site.id] = results
        siteRetryButtons[site.id] = retry
        items.forEach { addResultRow(results, site, it) }
    }

    private fun renderSiteResult(result: HomeSiteResult) {
        val site = result.site
        val status = siteStatusViews[site.id] ?: return
        val retry = siteRetryButtons[site.id] ?: return
        val rows = siteResultsViews[site.id] ?: return
        rows.removeAllViews()
        status.text = result.message
        status.setTextColor(when (result.status) {
            HomeSiteStatus.SUCCESS -> Color.rgb(129, 199, 132)
            HomeSiteStatus.EMPTY -> Color.rgb(170, 177, 190)
            HomeSiteStatus.RUNNING -> Color.rgb(255, 213, 100)
            HomeSiteStatus.NETWORK_ERROR, HomeSiteStatus.TIMEOUT, HomeSiteStatus.PARSE_ERROR -> Color.rgb(255, 145, 135)
        })
        retry.isEnabled = result.status != HomeSiteStatus.RUNNING
        result.items.take(MAX_VISIBLE_RESULTS).forEach { addResultRow(rows, site, it) }
        if (result.items.size > MAX_VISIBLE_RESULTS) {
            rows.addView(text("另有 ${result.items.size - MAX_VISIBLE_RESULTS} 条结果未显示", 12f).apply {
                setTextColor(Color.rgb(170, 177, 190))
                setPadding(dp(4), dp(6), dp(4), dp(4))
            })
        }
    }

    private fun addResultRow(parent: LinearLayout, site: HomeSearchSite, item: HomeSearchItem) {
        val label = buildString {
            append(item.title)
            if (!item.code.isNullOrBlank() && !item.title.contains(item.code, ignoreCase = true)) {
                append("\n番号：").append(item.code)
            }
        }
        val row = text(label, 14f).apply {
            setTextColor(Color.rgb(230, 232, 237))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = rounded(Color.rgb(36, 39, 45), dp(8))
            isClickable = true
            isFocusable = true
            contentDescription = "${site.name}：${item.title}，打开结果"
            setOnClickListener { openResult(site, item.url) }
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
    }

    private fun openResult(site: HomeSearchSite, rawUrl: String) {
        if (!site.allowsUrl(rawUrl)) {
            Toast.makeText(this, "结果网址不属于 ${site.name}，已取消打开", Toast.LENGTH_SHORT).show()
            return
        }
        setResult(Activity.RESULT_OK, Intent().putExtra(OPEN_URL_EXTRA, rawUrl))
        finish()
    }

    private fun updateSummary() {
        val total = siteStatusViews.size
        val completed = siteResults.size
        val resultCount = siteResults.values.sumOf { it.items.size }
        val running = completed < total
        progress.visibility = if (running && total > 0) ProgressBar.VISIBLE else ProgressBar.GONE
        summary.text = if (total == 0) "尚未开始搜索。"
        else "已完成 $completed / $total 个来源 · 找到 $resultCount 条${if (running) " · 其他来源仍在查询" else ""}"
    }

    private fun cancelTasks() {
        tasks.values.forEach { it.cancel() }
        tasks.clear()
    }

    private fun hideKeyboard() {
        runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(queryInput.windowToken, 0)
        }
    }

    private fun button(label: String, compact: Boolean = false): Button = Button(this).apply {
        text = label
        textSize = if (compact) 12f else 14f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(6), 0, dp(6), 0)
        setTextColor(Color.WHITE)
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(58, 66, 82))
    }

    private fun text(value: String, size: Float, bold: Boolean = false): TextView = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_QUERY, queryInput.text.toString())
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        generation++
        cancelTasks()
        if (::repository.isInitialized) repository.close()
        super.onDestroy()
    }
}
