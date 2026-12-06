package com.coda.mobileui

import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.ui.SearchLogic
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 会话搜索页。
 *
 * 形态取自 Claude 安卓端：搜索是独立的一页（其内部屏名 SearchChats），入口挂在侧栏
 * 与首页（其埋点 ConversationSearchEntryPoint 取值含 home/drawer/title_bar），
 * 结果行给「标题命中 + 一行上下文」（对应其接口返回的 title_matches 与 matched_snippet）。
 */
class SessionSearchPage(
    private val host: MainActivity,
    private val sessions: () -> List<ZSessionInfo>,
    /**
     * 附加结果 provider（#747）。
     *
     * 第二个参数是**主线程取好的会话快照**：provider 在搜索线程跑，
     * 直接遍历 zc.sessions 会抛 CME 并被吞成空结果。
     */
    private val extras: (String, List<com.coda.mobileui.core.ZSessionInfo>) -> List<Extra>,
    /**
     * 主线程取会话快照。**必传**（OCR medium）：extras 的会话内容命中全靠它，
     * 默认空表会让漏传的调用方静默丢掉全部会话搜索结果——正是 #747 的症状，
     * 且没有编译错误也没有日志。契约在编译期强制。
     */
    private val zcSessionSnapshot: () -> List<com.coda.mobileui.core.ZSessionInfo>,
    private val onClose: () -> Unit,
    private val onPick: (ZSessionInfo) -> Unit,
) {
    /** 会话以外的可搜索对象：设置分类、Coda Bot、图片等。 */
    data class Extra(
        val section: String,
        val title: String,
        val subtitle: String,
        /**
         * 真正命中的原文；provider 按全文匹配时填这里，避免页面二次过滤误删（#659）。
         * 必须排在 run 之前：run 是最后一个参数，调用方普遍用 trailing lambda 传它。
         */
        val matched: String? = null,
        val run: () -> Unit,
    )

    private val dp: (Float) -> Int = { (it * host.resources.displayMetrics.density).toInt() }

    // 每个按键都同步跑 extras() 会在大历史上卡住 UI 线程（#658）：
    // 去抖 180ms，取数放后台，序号丢弃过期结果。
    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null
    private var lastQuery: String? = null
    private var searchSeq = 0
    private var appliedSeq = 0

    /** 结果列表一次最多渲染的行数（OCR medium）：「显示更多」按步长放大。 */
    private var renderLimit = INITIAL_RESULT_LIMIT

    /** [renderLimit] 对应的查询；换查询就回到首屏上限。 */
    private var renderLimitQuery: String? = null
    private val searchPool =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "session-search").apply { isDaemon = true }
        }
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    private lateinit var input: EditText
    private lateinit var results: LinearLayout
    private lateinit var hint: TextView

    val view: View by lazy { build() }

    private fun build(): View {
        val root =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(color(com.google.android.material.R.attr.colorSurface))
            }
        val bar =
            LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), dp(8f), dp(12f), dp(8f))
            }
        bar.addView(
            ImageButton(host).apply {
                setImageResource(R.drawable.ic_arrow_back)
                background = null
                setColorFilter(color(com.google.android.material.R.attr.colorOnSurface))
                val size = dp(40f)
                layoutParams = LinearLayout.LayoutParams(size, size)
                setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                setOnClickListener { onClose() }
            },
        )
        input =
            EditText(host).apply {
                hint = host.getString(R.string.drawer_search_hint)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurface))
                setHintTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                background = null
                isSingleLine = true
                layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?,
                            a: Int,
                            b: Int,
                            c: Int,
                        ) = Unit

                        override fun onTextChanged(
                            s: CharSequence?,
                            a: Int,
                            b: Int,
                            c: Int,
                        ) {
                            scheduleSearch(s?.toString().orEmpty())
                        }

                        override fun afterTextChanged(s: Editable?) = Unit
                    },
                )
            }
        bar.addView(input)
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val scroll =
            ScrollView(host).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            }
        results =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8f), dp(4f), dp(8f), dp(24f))
            }
        scroll.addView(results, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll)
        hint =
            TextView(host).apply {
                text = "没有匹配的会话"
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
                visibility = View.GONE
            }
        root.addView(hint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        renderInitial()
        return root
    }

    fun open() {
        // 重进必刷新（OCR #822）：上次查询也是空串时 shouldSkipRender("","")
        // 会跳过渲染，页面隐藏期间新建/改名的会话不出现。
        lastQuery = null
        // 重进回到首屏行数上限（OCR medium）：不沿用上次点开的「显示更多」。
        renderLimitQuery = null
        input.setText("")
        input.requestFocus()
        input.post {
            val imm = host.getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun close() {
        val imm = host.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    /** 页面已销毁（OCR #822）：迟到 TextWatcher/在途任务都不得再动视图。 */
    @Volatile
    private var released = false
    /** 去抖调度：相同查询直接跳过，取数放后台线程（#658）。 */
    /** 输入去抖（毫秒）：连打时合并成一次搜索。 */
    private companion object {
        const val SEARCH_DEBOUNCE_MS = 180L

        /** 首屏最多渲染的会话行数（OCR medium）：宽查询不再一次性 inflate 全部历史。 */
        const val INITIAL_RESULT_LIMIT = 50

        /** 每次点「显示更多」追加的行数。 */
        const val RESULT_LIMIT_STEP = 50
    }

    private fun scheduleSearch(raw: String) {
        if (released || !::results.isInitialized) return
        val q = raw.trim()
        lastQuery?.let {
            if (SearchLogic
                    .shouldSkipRender(it, q)
            ) {
                return
            }
        }
        lastQuery = q
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        val mine = ++searchSeq
        val task =
            Runnable {
                // 已销毁的池再 execute 会抛 RejectedExecutionException（OCR #822）。
                if (released) return@Runnable
                // provider 里会遍历 zc.sessions（普通 MutableList，主线程随时在改）。
                // 直接在搜索线程里调会抛 ConcurrentModificationException，
                // 又被 runCatching 吞成空结果——表现为「搜索时好时坏」（#747）。
                // 快照仍由主线程取（本 Runnable 就跑在主线程），但挪到去抖之后：
                // 连打 N 个键只拷一次会话列表，不再每次按键都拷一份（OCR medium）。
                val sessionSnapshot =
                    if (q.isEmpty()) {
                        // 空查询不调 extras，不必拷快照。
                        emptyList()
                    } else {
                        runCatching { zcSessionSnapshot() }.getOrDefault(emptyList())
                    }
                runCatching {
                    searchPool.execute {
                        // provider 可能读全部会话索引文件，绝不能在主线程跑。
                        // 失败不再静默吞成空列表（OCR #822）：记日志并重置
                        // lastQuery，让重打同一查询能重试。
                        val all =
                            runCatching { sessions() }.getOrElse {
                                AppLog.w("Search", "会话列表读取失败：${it.message}")
                                // 只在失败的仍是当前查询时才重置（OCR medium）：
                                // 用户已改查新词时不能把它抹成 null，否则会白搜一遍。
                                searchHandler.post { if (!released && lastQuery == q) lastQuery = null }
                                emptyList()
                            }
                        val others =
                            if (q.isEmpty()) {
                                emptyList()
                            } else {
                                runCatching { extras(q, sessionSnapshot) }.getOrElse {
                                    AppLog.w("Search", "扩展搜索失败：${it.message}")
                                    // 同上：只有失败查询仍为当前查询时才重置。
                                    searchHandler.post { if (!released && lastQuery == q) lastQuery = null }
                                    emptyList()
                                }
                            }
                        if (released) return@execute
                        searchHandler.post {
                            // 迟到的旧结果不能覆盖新查询的结果；已销毁不画。
                            if (!released && mine >= appliedSeq) {
                                appliedSeq = mine
                                paint(q, all, others)
                            }
                        }
                    }
                }.onFailure {
                    // 提交失败（池已 shutdown 等）不能静默吞（OCR medium）：
                    // 记日志并清掉当前查询，让重打同一查询能重试。
                    AppLog.w("Search", "搜索任务提交失败：${it.message}")
                    if (!released && lastQuery == q) lastQuery = null
                }
            }
        pendingSearch = task
        searchHandler.postDelayed(task, SEARCH_DEBOUNCE_MS)
    }

    /** 页面销毁时停掉在途任务，避免回调持有已销毁的 Activity。 */
    fun release() {
        released = true
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        searchHandler.removeCallbacksAndMessages(null)
        searchPool.shutdownNow()
    }

    /**
     * 首次填充。
     *
     * 走与按键相同的去抖/后台路径（OCR high）：build() 在主线程跑，同步
     * sessions()（可能读全部会话索引文件）+ 全量 paint 会让首次打开卡顿甚至 ANR。
     * 按键处理早已交给 [scheduleSearch]，这里只可能是空查询，所以不再收参数、
     * 也不再走「非空查询要调 extras」的分支（OCR low #830）——留着那段等于
     * 允许一条同步取数的旁路重新长回来。
     */
    private fun renderInitial() {
        if (!::results.isInitialized) return
        scheduleSearch("")
    }

    private fun paint(
        q: String,
        all: List<ZSessionInfo>,
        rawExtras: List<Extra>,
    ) {
        if (!::results.isInitialized) return
        results.removeAllViews()
        val matched =
            if (q.isEmpty()) {
                all.sortedByDescending { it.updatedAt }
            } else {
                all
                    .filter { it.title.contains(q, ignoreCase = true) || (it.workspacePath ?: "").contains(q, true) }
                    .sortedByDescending { it.updatedAt }
            }
        hint.visibility = if (matched.isEmpty() && q.isNotEmpty()) View.VISIBLE else View.GONE
        // 查询变化时回到首屏上限，避免上次点开的「显示更多」延续到新结果。
        if (renderLimitQuery != q) {
            renderLimitQuery = q
            renderLimit = INITIAL_RESULT_LIMIT
        }
        // provider 已按全文匹配，这里只按 matched 原文判定，不再用标题/摘要二次过滤（#659）。
        val others =
            rawExtras.filter {
                SearchLogic.keeps(
                    SearchLogic
                        .ExtraHit(it.section, it.title, it.subtitle, it.matched),
                    q,
                )
            }
        // 结果按页渲染（OCR medium）：ScrollView + LinearLayout 没有视图复用，
        // 一次性 inflate 整段会话历史会让 measure/layout 正比于历史长度，
        // 宽查询（单字符）下尤其明显。首屏只渲染上限行，其余点「显示更多」补一批。
        val limit = renderLimit
        val total = matched.size + others.size
        var rendered = 0
        matched.take(limit).forEach { session ->
            results.addView(row(session, q))
            rendered++
        }
        // 按 section 聚拢后再渲染：provider 结果按文件/行交错，逐个比较会让分组头重复（#660）。
        SearchLogic.groupBySection(others) { it.section }.forEach { (section, group) ->
            if (rendered >= limit) return@forEach
            results.addView(
                TextView(host).apply {
                    text = section
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    setPadding(dp(12f), dp(14f), dp(12f), dp(4f))
                },
            )
            val room = limit - rendered
            group.take(room).forEach { extra ->
                results.addView(
                    LinearLayout(host).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                        isClickable = true
                        setOnClickListener { extra.run() }
                        addView(
                            TextView(host).apply {
                                text = highlight(extra.title, q)
                                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                                setTextColor(color(com.google.android.material.R.attr.colorOnSurface))
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            },
                        )
                        if (extra.subtitle.isNotEmpty()) {
                            addView(
                                TextView(host).apply {
                                    text = extra.subtitle
                                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                                    setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                                    maxLines = 1
                                    ellipsize = android.text.TextUtils.TruncateAt.END
                                    setPadding(0, dp(3f), 0, 0)
                                },
                            )
                        }
                    },
                )
                rendered++
            }
        }
        if (rendered < total) {
            results.addView(
                moreRow(total - rendered) {
                    // 只补当前查询的剩余行；已换查询或已销毁就不动。
                    if (!released && lastQuery == q) {
                        renderLimit += RESULT_LIMIT_STEP
                        paint(q, all, rawExtras)
                    }
                },
            )
        }
        if (others.isNotEmpty()) hint.visibility = View.GONE
    }

    /** 「显示更多」：宽查询下分页补渲染，避免一次性 inflate 整段历史（OCR medium）。 */
    private fun moreRow(
        remaining: Int,
        onClick: () -> Unit,
    ): View =
        TextView(host).apply {
            text = "显示更多（还有 $remaining 条）"
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setPadding(dp(12f), dp(14f), dp(12f), dp(14f))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun row(
        session: ZSessionInfo,
        q: String,
    ): View {
        val row =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
                isClickable = true
                setOnClickListener { onPick(session) }
            }
        val title = session.title.ifEmpty { "未命名会话" }
        row.addView(
            TextView(host).apply {
                text = highlight(title, q)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurface))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        // 次行对应 Claude 结果里的 matched_snippet：本地没有服务端片段，用工作区与时间代替。
        // basename 为空（workspacePath="/"）时不能拼出前导 " · "（#661）。
        val where = session.workspacePath?.takeIf { it.isNotEmpty() }?.let { File(it).name }
        val time = timeFormat.format(Date(session.updatedAt))
        // 查询命中父目录时，光显示 basename 看不出匹配理由，补一行命中的路径前缀。
        val ctx =
            SearchLogic
                .pathContext(session.workspacePath, q)
        val sub =
            SearchLogic
                .subtitle(where, time)
        row.addView(
            TextView(host).apply {
                text = sub
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(3f), 0, 0)
            },
        )
        if (ctx != null) {
            row.addView(
                TextView(host).apply {
                    text = highlight(ctx, q)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.START
                    setPadding(0, dp(2f), 0, 0)
                },
            )
        }
        return row
    }

    private fun highlight(
        text: String,
        q: String,
    ): CharSequence {
        if (q.isEmpty()) return text
        val start = text.indexOf(q, ignoreCase = true)
        if (start < 0) return text
        return SpannableString(text).apply {
            setSpan(StyleSpan(Typeface.BOLD), start, start + q.length, 0)
        }
    }

    private fun color(attr: Int): Int {
        val value = android.util.TypedValue()
        host.theme.resolveAttribute(attr, value, true)
        return if (value.resourceId != 0) {
            androidx.core.content.ContextCompat
                .getColor(host, value.resourceId)
        } else {
            value.data
        }
    }
}
