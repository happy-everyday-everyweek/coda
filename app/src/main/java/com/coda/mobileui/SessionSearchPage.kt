package com.coda.mobileui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.ui.SearchLogic
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 会话搜索页的一条附加结果（非会话命中：#747）。
 *
 * [matched] 是真正命中的原文；provider 按全文匹配时填这里，避免页面二次过滤误删（#659）。
 * 必须排在 run 之前：run 是最后一个参数，调用方普遍用 trailing lambda 传它。
 */
data class SessionSearchExtra(
    val section: String,
    val title: String,
    val subtitle: String,
    val matched: String? = null,
    val run: () -> Unit,
)

/** 搜索页的结果行（渲染用，不再直接持有 View）。 */
sealed interface SessionSearchRow {
    data class Session(
        val session: ZSessionInfo,
    ) : SessionSearchRow

    data class Section(
        val title: String,
    ) : SessionSearchRow

    data class Extra(
        val extra: SessionSearchExtra,
    ) : SessionSearchRow

    data class More(
        val remaining: Int,
    ) : SessionSearchRow
}

/**
 * 会话搜索页的状态与后台搜索（#1136 迁移为 Compose）。
 *
 * 搜索行为与旧版 View 实现一致：输入去抖 180ms、取数放单线程后台池、序号丢弃过期结果、
 * 首屏最多 50 行 + 「显示更多」每次补 50 行，分组头按 section 聚拢（#658 #659 #660 #661）。
 * 界面只读 [query] / [rows] / [hintVisible] 三个 Compose 状态。
 */
class SessionSearchState(
    private val sessions: () -> List<ZSessionInfo>,
    /**
     * 附加结果 provider。第二个参数是**主线程取好的会话快照**：provider 在搜索线程跑，
     * 直接遍历 zc.sessions 会抛 CME 并被吞成空结果。
     */
    private val extras: (String, List<ZSessionInfo>) -> List<SessionSearchExtra>,
    /** 主线程取会话快照。extras 的会话内容命中全靠它。 */
    private val zcSessionSnapshot: () -> List<ZSessionInfo>,
) {
    /** 当前查询文本（输入框绑定的值）。 */
    var query by mutableStateOf("")
        private set

    /** 当前要渲染的结果行。 */
    var rows by mutableStateOf<List<SessionSearchRow>>(emptyList())
        private set

    /** 是否显示「没有匹配的会话」。 */
    var hintVisible by mutableStateOf(false)
        private set

    /**
     * 当前 [rows] 对应的查询词（与 [rows] 同批次更新）。
     *
     * 渲染高亮 / 路径上下文必须用它而不是输入框里实时的 [query]：去抖 180ms 与后台搜索
     * 期间两者不一致，用实时 query 会把旧结果按新词高亮（高亮不到、路径前缀也对不上）。
     */
    var paintedQuery by mutableStateOf("")
        private set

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

    /** 最近一次 paint 的输入，供「显示更多」原样重画。 */
    private var lastAll: List<ZSessionInfo> = emptyList()
    private var lastExtras: List<SessionSearchExtra> = emptyList()
    private var lastPaintQuery: String = ""

    /** 页面已销毁（OCR #822）：迟到任务 / 回调都不得再动状态。 */
    @Volatile
    private var released = false

    private companion object {
        /** 输入去抖（毫秒）：连打时合并成一次搜索。 */
        const val SEARCH_DEBOUNCE_MS = 180L

        /** 首屏最多渲染的会话行数（OCR medium）：宽查询不再一次性展开全部历史。 */
        const val INITIAL_RESULT_LIMIT = 50

        /** 每次点「显示更多」追加的行数。 */
        const val RESULT_LIMIT_STEP = 50
    }

    /** 进入搜索页：重进必刷新（OCR #822），回到首屏上限（OCR medium），清空输入框。 */
    fun open() {
        lastQuery = null
        renderLimitQuery = null
        query = ""
        // 重进页面：上一次查询留下的结果、提示与高亮基准一起清掉，
        // 否则去抖 + 后台搜索这两百多毫秒里还挂着旧查询的结果/「没有匹配」提示（OCR medium）。
        rows = emptyList()
        paintedQuery = ""
        hintVisible = false
        // 让在途旧任务（mine == searchSeq）也失效：只看 appliedSeq = searchSeq 时它仍满足
        // mine >= appliedSeq，会在新查询结果回来前把旧结果画出来（OCR medium）；+1 后只有
        // scheduleSearch 新分配的 mine 能通过。
        appliedSeq = searchSeq + 1
        scheduleSearch("")
    }

    /** 输入框文本变化。 */
    fun onQueryChanged(raw: String) {
        query = raw
        scheduleSearch(raw)
    }

    /** 去抖调度：相同查询直接跳过，取数放后台线程（#658）。 */
    private fun scheduleSearch(raw: String) {
        if (released) return
        val q = raw.trim()
        lastQuery?.let {
            if (SearchLogic.shouldSkipRender(it, q)) {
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

    private fun paint(
        q: String,
        all: List<ZSessionInfo>,
        rawExtras: List<SessionSearchExtra>,
    ) {
        if (released) return
        lastAll = all
        lastExtras = rawExtras
        lastPaintQuery = q
        paintedQuery = q
        val matched =
            if (q.isEmpty()) {
                all.sortedByDescending { it.updatedAt }
            } else {
                all
                    .filter { it.title.contains(q, ignoreCase = true) || (it.workspacePath ?: "").contains(q, true) }
                    .sortedByDescending { it.updatedAt }
            }
        var hint = matched.isEmpty() && q.isNotEmpty()
        // 查询变化时回到首屏上限，避免上次点开的「显示更多」延续到新结果。
        if (renderLimitQuery != q) {
            renderLimitQuery = q
            renderLimit = INITIAL_RESULT_LIMIT
        }
        // provider 已按全文匹配，这里只按 matched 原文判定，不再用标题/摘要二次过滤（#659）。
        val others =
            rawExtras.filter {
                SearchLogic.keeps(
                    SearchLogic.ExtraHit(it.section, it.title, it.subtitle, it.matched),
                    q,
                )
            }
        // 结果按页渲染（OCR medium）：首屏只渲染上限行，其余点「显示更多」补一批。
        val limit = renderLimit
        val total = matched.size + others.size
        var rendered = 0
        val out = ArrayList<SessionSearchRow>(minOf(total, limit) + 4)
        matched.take(limit).forEach { session ->
            out += SessionSearchRow.Session(session)
            rendered++
        }
        // 按 section 聚拢后再渲染：provider 结果按文件/行交错，逐个比较会让分组头重复（#660）。
        SearchLogic.groupBySection(others) { it.section }.forEach { (section, group) ->
            if (rendered >= limit) return@forEach
            out += SessionSearchRow.Section(section)
            val room = limit - rendered
            group.take(room).forEach { extra ->
                out += SessionSearchRow.Extra(extra)
                rendered++
            }
        }
        if (rendered < total) {
            out += SessionSearchRow.More(total - rendered)
        }
        if (others.isNotEmpty()) hint = false
        rows = out
        hintVisible = hint
    }

    /** 「显示更多」：宽查询下分页补渲染，只补当前查询的剩余行。 */
    fun showMore() {
        if (released) return
        val q = lastPaintQuery
        if (lastQuery != q) return
        renderLimit += RESULT_LIMIT_STEP
        paint(q, lastAll, lastExtras)
    }

    /** 一行结果的次行说明（工作区 basename + 时间），命中父目录时补一行路径前缀。 */
    internal fun subtitleOf(session: ZSessionInfo): String {
        val where = session.workspacePath?.takeIf { it.isNotEmpty() }?.let { File(it).name }
        val time = timeFormat.format(Date(session.updatedAt))
        return SearchLogic.subtitle(where, time)
    }

    internal fun pathContextOf(
        session: ZSessionInfo,
        q: String,
    ): String? = SearchLogic.pathContext(session.workspacePath, q)

    /** 标题/正文命中高亮：把查询词加粗。 */
    internal fun highlight(
        text: String,
        q: String,
    ): AnnotatedString {
        if (q.isEmpty()) return AnnotatedString(text)
        val start = text.indexOf(q, ignoreCase = true)
        if (start < 0) return AnnotatedString(text)
        return buildAnnotatedString {
            append(text.substring(0, start))
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(text.substring(start, start + q.length)) }
            append(text.substring(start + q.length))
        }
    }
}

/**
 * 会话搜索页（Compose 版，#1136）。
 *
 * 形态取自 Claude 安卓端：搜索是独立的一页（内部屏名 SearchChats），结果行给
 * 「标题命中 + 一行上下文」。页面只在主界面内容区里换页，不新开 Activity。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun SessionSearchPage(
    state: SessionSearchState,
    onClose: () -> Unit,
    onPick: (ZSessionInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // 重进必刷新 + 聚焦输入框唤起键盘
    LaunchedEffect(state) {
        state.open()
        runCatching { focus.requestFocus() }
        // requestFocus 是异步的（下一次焦点轮次才真正落到输入框），立刻 show() 可能让
        // 软键盘绑到尚未获得焦点的窗口；等一帧再唤起（旧实现用 input.post 推迟，同口径）。
        withFrameNanos { }
        keyboard?.show()
    }
    // 离开页面时收起键盘
    DisposableEffect(state) {
        onDispose { keyboard?.hide() }
    }
    Column(
        modifier
            .fillMaxSize()
            .background(scheme.surface),
    ) {
        // 输入条与结果列表拆成独立作用域：逐字输入只让输入条重组，结果列表的整表重建
        // （highlight/subtitleOf 等）只在 rows/paintedQuery 变化时才发生（OCR medium #60）。
        SearchInputBar(state, focus, onClose, scheme)
        SearchResults(state, onPick, scheme)
    }
}

@Suppress("FunctionName")
@Composable
private fun SearchInputBar(
    state: SessionSearchState,
    focus: FocusRequester,
    onClose: () -> Unit,
    scheme: androidx.compose.material3.ColorScheme,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, end = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = stringResource(R.string.settings_back),
                tint = scheme.onSurface,
            )
        }
        Box(Modifier.weight(1f)) {
            if (state.query.isEmpty()) {
                Text(
                    text = stringResource(R.string.drawer_search_hint),
                    fontSize = 16.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
            BasicTextField(
                value = state.query,
                onValueChange = { state.onQueryChanged(it) },
                singleLine = true,
                textStyle = TextStyle(color = scheme.onSurface, fontSize = 16.sp),
                cursorBrush = SolidColor(scheme.primary),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        }
    }
}

@Suppress("FunctionName")
@Composable
private fun SearchResults(
    state: SessionSearchState,
    onPick: (ZSessionInfo) -> Unit,
    scheme: androidx.compose.material3.ColorScheme,
) {
    // 结果行可能「显示更多」到几百条：用 LazyColumn 只组合可见行（OCR medium），
    // 否则每次 rows/paintedQuery 变化都会把所有行的 highlight()/subtitleOf() 重算一遍。
    val q = state.paintedQuery
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 8.dp, top = 4.dp, end = 8.dp, bottom = 24.dp),
    ) {
        // 稳定的行 key：每次 paint/显示更多都会重建整张 rows，没有 key 时所有可见行
        // 都会被当作新条目重建并丢滚动锚点（OCR medium）。
        itemsIndexed(
            state.rows,
            key = { index, row ->
                when (row) {
                    is SessionSearchRow.Session -> "s:${row.session.id}"
                    is SessionSearchRow.Section -> "sec:${row.title}"
                    is SessionSearchRow.Extra -> "e:$index:${row.extra.section}:${row.extra.title}"
                    is SessionSearchRow.More -> "more"
                }
            },
        ) { _, row ->
            when (row) {
                is SessionSearchRow.Session -> {
                    val session = row.session
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPick(session) }
                            .padding(12.dp),
                    ) {
                        Text(
                            text = state.highlight(session.title.ifEmpty { "未命名会话" }, q),
                            fontSize = 15.sp,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = state.subtitleOf(session),
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 3.dp),
                        )
                        state.pathContextOf(session, q)?.let { ctx ->
                            Text(
                                text = state.highlight(ctx, q),
                                fontSize = 11.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.StartEllipsis,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }

                is SessionSearchRow.Section -> {
                    Text(
                        text = row.title,
                        fontSize = 12.sp,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 4.dp),
                    )
                }

                is SessionSearchRow.Extra -> {
                    val extra = row.extra
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable { extra.run() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = state.highlight(extra.title, q),
                            fontSize = 15.sp,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (extra.subtitle.isNotEmpty()) {
                            Text(
                                text = extra.subtitle,
                                fontSize = 12.sp,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                    }
                }

                is SessionSearchRow.More -> {
                    Text(
                        text = "显示更多（还有 ${row.remaining} 条）",
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable { state.showMore() }
                                .padding(horizontal = 12.dp, vertical = 14.dp),
                    )
                }
            }
        }
        if (state.hintVisible) {
            item(key = "hint") {
                Text(
                    text = "没有匹配的会话",
                    fontSize = 13.sp,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}
