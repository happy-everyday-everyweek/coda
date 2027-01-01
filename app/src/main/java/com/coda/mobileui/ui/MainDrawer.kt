package com.coda.mobileui.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.ConvStatus
import com.coda.mobileui.MainActivity
import com.coda.mobileui.Motion
import com.coda.mobileui.R
import com.coda.mobileui.core.GitHub
import com.coda.mobileui.core.GitWorkspace
import com.coda.mobileui.core.ZSessionInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 左侧抽屉（#1136）：半屏 304dp（右缘 16dp 圆角），右滑展开成全屏（方角 + 右上角按钮 + 底部搜索框）。
 *
 * 大屏时抽屉常驻且不显示遮罩、不响应开合。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainDrawer(
    host: MainActivity,
    state: MainUiState,
    wide: Boolean,
) {
    val visible = wide || state.drawerOpen
    val drag = state.drawerPreviewPx
    if (!visible && drag > 0f) {
        // 仅预览面板宽度。提交前不加载会话行的 Git 信息，也不发布可访问动作。
        Box(
            Modifier
                .fillMaxHeight()
                .width(with(LocalDensity.current) { drag.toDp().coerceAtMost(304.dp) })
                .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)),
        )
    }
    // 半屏抽屉遮罩（大屏不用）
    if (!wide && state.drawerOpen) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                // 遮罩是空白起始区：只响应轻点，不消耗 DOWN，也不能把纵向滑动当关闭。
                .semantics {
                    onClick {
                        host.closeDrawer()
                        true
                    }
                }.pointerInput(host) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        while (true) {
                            val change = awaitPointerEvent().changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed ||
                                (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                            ) {
                                break
                            }
                            if (!change.pressed) {
                                change.consume()
                                host.closeDrawer()
                                break
                            }
                        }
                    }
                },
        )
    }
    AnimatedVisibility(
        visible = visible,
        enter = slideInHorizontally(animationSpec = tween(Motion.EMPHASIZED.toInt())) { -it },
        exit = slideOutHorizontally(animationSpec = tween(Motion.QUICK.toInt())) { -it },
    ) {
        MainDrawerPanel(host, state)
    }
}

/** 抽屉面板本体。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainDrawerPanel(
    host: MainActivity,
    state: MainUiState,
) {
    val scheme = MaterialTheme.colorScheme
    // 订阅版本号：会话列表 / 会话状态 / Bot 名称随控制器状态刷新（zc.sessions 不是 Compose 状态）
    val revision = state.revision
    val screenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp.dp
    val width by animateDpAsState(
        targetValue = if (state.fullDrawer) screenWidthDp else 304.dp,
        animationSpec =
            tween(
                Motion.EMPHASIZED.toInt(),
                easing =
                    androidx.compose.animation.core
                        .CubicBezierEasing(0.32f, 0.72f, 0f, 1f),
            ),
        label = "drawer-width",
    )
    val shape =
        if (state.fullDrawer) {
            RoundedCornerShape(0.dp)
        } else {
            RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)
        }
    val drag = with(LocalDensity.current) { state.drawerPreviewPx.toDp() }
    val previewWidth =
        when {
            state.fullDrawer && drag < 0.dp -> (screenWidthDp + drag).coerceAtLeast(304.dp)
            state.drawerOpen && drag > 0.dp -> (304.dp + drag).coerceAtMost(screenWidthDp)
            else -> width
        }
    Surface(
        modifier =
            Modifier
                .fillMaxHeight()
                .width(previewWidth)
                .graphicsLayer {
                    if (!state.fullDrawer) translationX = state.drawerPreviewPx.coerceAtMost(0f)
                },
        shape = shape,
        color = scheme.surfaceContainerLow,
    ) {
        Box(Modifier.fillMaxSize()) {
            val sessions = remember(revision) { host.zc.sessions.distinctBy { it.id } }
            val account = GitHub.loginName(host).orEmpty()
            LazyColumn(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.systemBars)
                        .padding(top = 8.dp, bottom = 16.dp),
            ) {
                if (!state.fullDrawer) {
                    item(key = "drawer-actions", contentType = "actions") { MainDrawerActions(host, state) }
                }
                // 搜索入口只在全屏抽屉里露出
                if (state.fullDrawer) {
                    item(key = "drawer-search", contentType = "search") { MainSearchEntryRow(host) }
                }
                if (sessions.isNotEmpty()) {
                    item(key = "drawer-session-gap", contentType = "gap") { Box(Modifier.height(4.dp)) }
                }
                items(
                    items = sessions,
                    key = { session -> "session:${session.id}" },
                    contentType = { "session" },
                ) { session ->
                    MainSessionRow(host = host, session = session, status = host.sessionConvStatus(session), account = account)
                }
                // 列表底部为全屏抽屉的搜索框让出空间
                if (state.fullDrawer) {
                    item(key = "drawer-bottom-spacer", contentType = "spacer") { Box(Modifier.height(96.dp)) }
                }
            }
            if (state.fullDrawer) {
                MainFullDrawerChrome(host, Modifier.align(Alignment.TopEnd), Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

/** 抽屉动作行（新对话 / Bot / 设置）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainDrawerActions(
    host: MainActivity,
    state: MainUiState,
) {
    MainDrawerActionRow(R.drawable.ic_new_chat, stringResource(R.string.nav_new_chat)) { host.newChat() }
    val botName =
        remember(state.revision) {
            com.coda.mobileui.personal.CodaBotStore
                .profile(host)
                .name
        }
    Box(Modifier.height(2.dp))
    MainDrawerActionRow(R.drawable.ic_ring, botName) { host.openBotFromDrawer() }
    Box(Modifier.height(2.dp))
    MainDrawerActionRow(R.drawable.ic_settings, stringResource(R.string.nav_settings)) { host.openSettingsFromDrawer() }
}

/** 一条抽屉动作行：图标 + 标题。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainDrawerActionRow(
    iconRes: Int,
    title: String,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .padding(horizontal = 16.dp)
                .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

/** 全屏抽屉里的搜索入口行（打开搜索页）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainSearchEntryRow(host: MainActivity) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clickable { host.showSearchPage() }
                .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_search),
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 10.dp).size(18.dp),
        )
        Text(
            text = stringResource(R.string.drawer_search_hint),
            fontSize = 14.sp,
            color = scheme.onSurfaceVariant,
        )
    }
}

/** 全屏抽屉右上角两个按钮（新对话 / 设置）与底部搜索卡片。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainFullDrawerChrome(
    host: MainActivity,
    headerModifier: Modifier,
    searchModifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val topInsetDp = with(LocalDensity.current) { host.topSafeInset().toDp() }
    Row(
        modifier = headerModifier.fillMaxWidth().padding(start = 8.dp, top = topInsetDp + 4.dp, end = 8.dp),
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MainCircleIconButton(
            iconRes = R.drawable.ic_new_chat,
            contentDescription = stringResource(R.string.nav_new_chat),
            onClick = { host.newChat() },
            modifier = Modifier.size(48.dp),
            tint = scheme.onSurface,
        )
        Box(Modifier.width(8.dp))
        MainCircleIconButton(
            iconRes = R.drawable.ic_settings,
            contentDescription = stringResource(R.string.nav_settings),
            onClick = { host.openSettingsFromFullDrawer() },
            modifier = Modifier.size(48.dp),
            tint = scheme.onSurface,
        )
    }
    // 底部与入口行打开同一个自动聚焦的搜索框，避免把输入存在不参与搜索的本地状态里。
    Surface(
        onClick = host::showSearchPage,
        modifier =
            searchModifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 16.dp, vertical = 16.dp),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainer,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_search),
                contentDescription = null,
                tint = scheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = stringResource(R.string.drawer_search_hint),
                fontSize = 15.sp,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 12.dp),
            )
        }
    }
}

/** 网络资源按账号、仓库、分支共享；路径只决定行的生命周期，不能导致重复请求。 */
internal data class DrawerPullKey(
    val account: String,
    val owner: String,
    val repo: String,
    val branch: String,
)

internal class DrawerPullRequests {
    private class Flight {
        val result = CompletableDeferred<GitHub.Pull?>()
        var waiters = 0
    }

    private val flights = HashMap<DrawerPullKey, Flight>()

    // 调用和 GitHub 回调都在主线程；行离开组合时只取消自己的 await，不影响其它行。
    suspend fun await(
        key: DrawerPullKey,
        fetch: ((GitHub.Pull?) -> Unit) -> Unit,
    ): GitHub.Pull? {
        val flight = flights.getOrPut(key) { Flight() }
        try {
            if (++flight.waiters == 1) {
                runCatching { fetch { flight.result.complete(it) } }.onFailure { flight.result.complete(null) }
            }
            return withTimeoutOrNull(30_000L) { flight.result.await() }
        } finally {
            if (--flight.waiters == 0 && flights[key] === flight) flights.remove(key)
        }
    }
}

private val drawerPullRequests = DrawerPullRequests()

/** 一条真实会话行：状态词 + 标题 + 简述（分支/路径）+ 右侧 PR 标记。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MainSessionRow(
    host: MainActivity,
    session: ZSessionInfo,
    status: ConvStatus,
    account: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val statusLabel =
        when (status) {
            ConvStatus.WORKING -> stringResource(R.string.conv_status_working)
            ConvStatus.WAITING -> stringResource(R.string.conv_status_waiting)
            ConvStatus.DONE_UNREAD -> stringResource(R.string.conv_status_done)
            ConvStatus.NONE -> null
        }
    val statusColor =
        when (status) {
            ConvStatus.WORKING -> colorResource(R.color.status_working)
            ConvStatus.WAITING -> colorResource(R.color.status_waiting)
            else -> colorResource(R.color.status_done)
        }
    val cachedGit = remember(session.id, session.workspacePath) { GitWorkspace.cached(session.workspacePath) }
    var summary by remember(
        session.id,
        session.workspacePath,
    ) { mutableStateOf(cachedGit?.branch ?: session.workspacePath ?: session.mode) }
    var pull by remember(session.id, session.workspacePath, account) { mutableStateOf<GitHub.Pull?>(null) }
    // 后台补分支名与关联 PR（缓存未过期不查，且同一分支请求单飞）。
    LaunchedEffect(session.id, session.workspacePath, account) {
        val path = session.workspacePath ?: return@LaunchedEffect
        val cached = GitWorkspace.cached(path)
        val info =
            if (cached != null && !GitWorkspace.cachedStale(path)) {
                cached
            } else {
                // inspect 可能因磁盘/仓库损坏抛错：未捕获会取消组合的协程作用域并崩溃，
                // 这里按「拿不到信息」处理，保留缓存/占位摘要。
                withContext(Dispatchers.IO) { runCatching { GitWorkspace.inspect(path) }.getOrNull() }
            }
        info?.branch?.let { summary = it }
        val owner = info?.owner
        val repo = info?.repo
        val branch = info?.branch
        if (owner.isNullOrEmpty() || repo.isNullOrEmpty() || branch.isNullOrEmpty() || account.isEmpty()) return@LaunchedEffect
        if (GitHub.loginName(host) != account) return@LaunchedEffect
        val key = DrawerPullKey(account, owner, repo, branch)
        val result = drawerPullRequests.await(key) { done -> GitHub.fetchPullForBranch(host, owner, repo, branch, done) }
        if (GitHub.loginName(host) == account) pull = result
    }
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                // 两侧 16dp 留给边缘起划；会话行自己命中的 DOWN 一律交给行。
                .padding(horizontal = 16.dp)
                .combinedClickable(
                    onClick = { host.openSession(session) },
                    onLongClick = { host.showSessionWorkspaceSheet(session) },
                ).padding(vertical = 8.dp),
    ) {
        if (statusLabel != null) {
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = statusColor,
            )
        }
        Text(
            text = session.title.ifEmpty { "未命名会话" },
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = summary,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            pull?.let { p ->
                val color =
                    when {
                        p.merged -> colorResource(R.color.pr_merged)
                        p.state == "closed" -> colorResource(R.color.md3_error)
                        else -> colorResource(R.color.status_done)
                    }
                Icon(
                    painter = painterResource(R.drawable.ic_pull_request),
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.padding(start = 6.dp).size(14.dp),
                )
                Text(
                    text = p.number.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = color,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
        }
    }
}
