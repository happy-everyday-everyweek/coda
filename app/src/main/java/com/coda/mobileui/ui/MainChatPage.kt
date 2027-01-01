package com.coda.mobileui.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.coda.mobileui.ChangeSummary
import com.coda.mobileui.ChatMessage
import com.coda.mobileui.ComposerDraft
import com.coda.mobileui.DrawerConversation
import com.coda.mobileui.MainActivity
import com.coda.mobileui.R
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.ToolCall
import com.coda.mobileui.ToolState
import com.coda.mobileui.core.ImagePreviewKey
import com.coda.mobileui.core.StreamProjection
import com.coda.mobileui.core.ZMessage
import com.coda.mobileui.core.ZPart
import com.coda.mobileui.core.ZWorkflowKit
import com.coda.mobileui.core.ZWorkflowPhase
import com.coda.mobileui.formatCharCount
import com.kyant.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.WeakHashMap

/** 发送模式条的几何：点列中心 x。 */
private const val SEND_STRIP_DOT_CENTER_X_DP = 192f

/** 沿用旧版的定位锚点（16 + 58×2.5）；实际命中位置由 SendModeStrip 测量。 */
private const val SEND_STRIP_BOTTOM_DOT_Y_DP = SendModeView.BOTTOM_DOT_CENTER_DP

/**
 * 主界面会话页（#1136）：顶栏 / 聊天流（或空态）/ 输入区 / 模型面板 / 发送模式条。
 *
 * 顶栏与底部输入卡片各自套 [codaGlassSurface]：模糊跟随系统跨窗口模糊开关，
 * 用户可在设置里按位置覆盖；不可用时退回纯表面色，与旧版纯色底一致。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainChatPage(
    host: MainActivity,
    state: MainUiState,
    backdrop: LayerBackdrop,
) {
    val density = LocalDensity.current
    val topInsetDp = with(density) { host.topSafeInset().toDp() }
    val topBarHeight = topInsetDp + 56.dp
    var composerHeight by remember { mutableStateOf(0.dp) }
    val keyboard = LocalSoftwareKeyboardController.current
    SideEffect { state.keyboard = keyboard }
    // 打开后自动聚焦输入框并唤起键盘（与旧版 250ms / 700ms 双重保险一致）
    LaunchedEffect(Unit) {
        if (state.initialFocusDone) return@LaunchedEffect
        state.initialFocusDone = true
        delay(250)
        runCatching { state.inputFocus.requestFocus() }
        keyboard?.show()
        delay(450)
        keyboard?.show()
    }
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                val loc = coords.positionInWindow()
                state.rootOriginWindow = Offset(loc.x, loc.y)
            },
    ) {
        val contentModifier = Modifier.fillMaxSize().padding(top = topBarHeight, bottom = composerHeight)
        if (state.chatVisible) {
            MainChatList(host, state, contentModifier)
        }
        // 模型面板：盖在内容区之上，但不遮顶栏（顶栏胶囊仍可点击收起）
        if (state.modelPanelOpen) {
            MainModelPanel(
                host,
                state,
                Modifier.fillMaxSize().padding(top = topBarHeight, bottom = composerHeight),
            )
        }
        // 顶栏
        MainTopBar(host, state, backdrop, Modifier.align(Alignment.TopCenter))
        // 输入区
        MainComposer(
            host = host,
            state = state,
            backdrop = backdrop,
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .onGloballyPositioned { state.composerTop = it.boundsInWindow().top }
                    .onSizeChanged { composerHeight = with(density) { it.height.toDp() } },
        )
        // 发送模式条（相对输入区定位，需等尺寸就绪）
        Box(Modifier.fillMaxSize()) { MainSendModeStrip(state) }
        // 图片预览
        state.previewImage?.let { f -> MainImagePreview(host, state, f) }
    }
}

/** 顶栏：菜单 / 顶栏胶囊 / 工作区，玻璃或纯表面色。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainTopBar(
    host: MainActivity,
    state: MainUiState,
    backdrop: LayerBackdrop,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val blur = rememberBlurEffective(SettingsStore.KEY_BLUR_TOP_BAR)
    val glass = rememberBlurEffective(SettingsStore.KEY_GLASS_TOP_BAR)
    val radius = rememberBlurRadiusPx()
    val topInsetDp = with(LocalDensity.current) { host.topSafeInset().toDp() }
    Box(
        modifier
            .fillMaxWidth()
            .codaGlassSurface(backdrop, blur, glass, RectangleShape, scheme.surface, radius)
            .padding(top = topInsetDp)
            .height(56.dp)
            .padding(horizontal = 4.dp),
    ) {
        IconButton(
            onClick = { host.openDrawer() },
            modifier = Modifier.align(Alignment.CenterStart),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_menu),
                contentDescription = stringResource(R.string.menu),
                tint = scheme.onSurfaceVariant,
            )
        }
        MainHeaderPill(
            host = host,
            state = state,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 56.dp),
        )
        IconButton(
            onClick = { if (state.canPickWorkspace) host.showWorkspacePicker() else host.openWorkspace() },
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_folder),
                contentDescription = stringResource(if (state.canPickWorkspace) R.string.workspace_pick_title else R.string.workspace),
                tint = scheme.onSurfaceVariant,
            )
        }
    }
}

/** 顶栏胶囊：点击在「继续处理暂缓请求」与「模型面板」之间切换，长按始终开模型面板。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainHeaderPill(
    host: MainActivity,
    state: MainUiState,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(20.dp))
                .combinedClickable(
                    onClick = { host.headerPillClick() },
                    onLongClick = { host.toggleModelPanel() },
                ).background(scheme.surfaceContainerHigh.copy(alpha = 0.85f))
                .padding(start = 14.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = state.headerPill,
            style = MaterialTheme.typography.titleMedium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 156.dp),
        )
        Icon(
            painter = painterResource(R.drawable.ic_expand_more),
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 2.dp).size(20.dp),
        )
    }
}

/** 聊天流：真实消息或演示会话，自动跟随到底部。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun MainChatList(
    host: MainActivity,
    state: MainUiState,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val listState = rememberLazyListState()
    val store = remember(host) { SettingsStore.get(host) }
    val demo = state.demoConversation
    val revision = state.revision
    val sid = host.zc.currentSessionId
    val isDemo = demo != null && sid == null
    LaunchedEffect(revision) {
        if (!isDemo) host.indexCurrentSession()
    }
    // 控制器在结构变化时替换消息列表。行模型与 CornerDots 共用一份快照，
    // 流式增量和无关的 UI 刷新不触发整段历史的复制。
    val rows =
        remember(host.zc.messages, sid, isDemo) {
            if (isDemo) emptyList() else host.zc.messages.toList()
        }
    val models = remember(rows, sid) { chatRows(sid, rows) }
    val running = host.zc.running
    val activity by remember(rows, running, revision) {
        derivedStateOf {
            state.streamRevision
            cornerDotsActivityForTurn(rows, running, host.liveReasoning)
        }
    }
    val todos = remember(rows, host.zc.todos, running, sid) { if (isDemo) emptyList() else host.effectiveTodos() }
    val dots = activity
    val footer = dots?.takeIf { it.reasoningMessageId == null && !isDemo }
    var footerHeight by remember(sid, footer != null, LocalDensity.current) { mutableIntStateOf(0) }
    val owner = host.zc.liveStream
    val model =
        remember(models, sid, owner, todos.isNotEmpty(), footer != null) {
            ChatListModel(sid, owner, models, todos.isNotEmpty(), footer != null)
        }
    // 在读取 rows 的同一层订阅请求号，避免 ACK 单独触发跟随时仍拿到旧模型。
    MainChatFollow(listState, state, state.scrollToBottom, model, store.chatAutoScroll, footerHeight) {
        host.zc.currentSessionId == sid && host.zc.liveStream === owner && store.chatAutoScroll
    }
    // 思考行可能已经离屏。用列表收到的同一次指示器交接计时，不等 LazyColumn 再组合该行。
    var previousReasoningId by remember(host, sid, isDemo) { mutableStateOf<String?>(null) }
    SideEffect {
        val previous = previousReasoningId
        val current = dots?.reasoningMessageId
        if (previous != null && previous != current) {
            host.reasoningDone.getOrPut(previous) { System.currentTimeMillis() }
        }
        previousReasoningId = current
    }
    LazyColumn(
        modifier.fillMaxSize().padding(top = 8.dp, bottom = 8.dp),
        state = listState,
    ) {
        if (demo != null && isDemo) {
            item(key = "demo-conversation", contentType = "demo") { MainDemoConversation(demo) }
        } else {
            items(
                items = model.rows,
                key = { it.key },
                contentType = { model.contentType(it.message.role) },
            ) { row ->
                val message = row.message
                // 只有可见行读取自己的增量版本；长度和实例不变时跳过整行重组与 toString。
                val dirty by remember(host, message.id) {
                    derivedStateOf {
                        state.streamRevision
                        state.revision
                        val text = host.liveText[message.id]
                        val reasoning = host.liveReasoning[message.id]
                        RowDelta(text, reasoning)
                    }
                }
                val live = dirty
                MainRealMessage(
                    host,
                    state,
                    message,
                    revision,
                    liveText = remember(live.text, live.textLength) { live.text?.toString() },
                    liveReasoning = remember(live.reasoning, live.reasoningLength) { live.reasoning?.toString() },
                    running = running,
                    dotsState = if (dots?.reasoningMessageId == message.id) dots.state else null,
                    contentColor = scheme.onSurface,
                )
            }
            todos.takeIf { it.isNotEmpty() }?.let { todos ->
                item(key = "todos", contentType = model.contentType("todos")) { MainTodoCard(todos) }
            }
            if (footer != null) {
                item(key = "running-indicator", contentType = model.contentType("running")) {
                    MainRunningIndicator(
                        host,
                        state,
                        scheme.onSurfaceVariant,
                        footer.state,
                        Modifier.onSizeChanged { footerHeight = it.height },
                    )
                }
            }
        }
    }
}

internal data class ChatRow(
    val key: String,
    val message: ZMessage,
)

internal fun chatRows(
    sid: String?,
    rows: List<ZMessage>,
): List<ChatRow> {
    val occurrences = HashMap<String, Int>()
    return rows.map { message ->
        val ordinal = occurrences.merge(message.id, 1, Int::plus)
        ChatRow("message:$sid:$ordinal:${message.id}", message)
    }
}

/**
 * 同样的行数和可见 key 也可能来自旧尾窗。用测量结果携带的 contentType 区分模型，
 * 不要求离屏的目标行已经组合，也不把整个历史挂在可复用的布局槽上。
 */
internal class ChatListModel(
    val sid: String?,
    val owner: StreamProjection?,
    val rows: List<ChatRow>,
    val hasTodos: Boolean,
    val hasFooter: Boolean,
) {
    private data class ContentType(
        val stamp: Any,
        val role: String,
    )

    private val stamp = Any()
    private val count = rows.size + (if (hasTodos) 1 else 0) + (if (hasFooter) 1 else 0)
    val lastUserKey = rows.lastOrNull { it.message.role == "user" }?.key

    fun contentType(role: String): Any = ContentType(stamp, role)

    private fun keyAt(index: Int): String? =
        when {
            index in rows.indices -> rows[index].key
            hasTodos && index == rows.size -> "todos"
            hasFooter && index == count - 1 -> "running-indicator"
            else -> null
        }

    fun measuredBy(state: LazyListState): Boolean {
        val layout = state.layoutInfo
        return layout.totalItemsCount == count && layout.viewportSize.height > 0 && layout.visibleItemsInfo.isNotEmpty() &&
            layout.visibleItemsInfo.all { it.key == keyAt(it.index) && (it.contentType as? ContentType)?.stamp === stamp }
    }
}

private data class RowDelta(
    val text: StringBuilder?,
    val reasoning: StringBuilder?,
    val textLength: Int = text?.length ?: 0,
    val reasoningLength: Int = reasoning?.length ?: 0,
)

private data class ChatFollowAnchor(
    val index: Int,
    val offset: Int,
) {
    fun movedBack(state: LazyListState): Boolean {
        val first = state.firstVisibleItemIndex
        return first < index || (first == index && state.firstVisibleItemScrollOffset < offset)
    }
}

private fun LazyListState.nearBottomAnchor(
    threshold: Int,
    footerHeight: Int,
): ChatFollowAnchor? {
    val layout = layoutInfo
    val last = layout.visibleItemsInfo.lastOrNull() ?: return null
    if (isScrollInProgress || (canScrollForward && lastScrolledBackward)) return null
    // 向下滚回近底区域时，可能只剩已测量的生成行不可见；不能把未知高度的消息当成短行。
    val hiddenHeight =
        when (layout.totalItemsCount - 1 - last.index) {
            0 -> 0
            1 -> footerHeight.takeIf { it > 0 } ?: return null
            else -> return null
        }
    if (last.offset + last.size + hiddenHeight - layout.viewportEndOffset > threshold) return null
    return ChatFollowAnchor(firstVisibleItemIndex, firstVisibleItemScrollOffset)
}

// 离开聊天页会销毁 remember，回来时不能把旧请求发给新会话。仅在主线程记录离页时的序号，
// 不持有 Activity、租约或消息；首次进入前刚发布的请求仍然有效。
private val detachedScrolls = WeakHashMap<MainUiState, Int>()

/** 每个请求号只建一次。模型可以追上发布或追加助手行，但不能换成另一条 user。 */
internal class SentRowScroll(
    model: ChatListModel,
    state: LazyListState,
) {
    private val sid = model.sid
    private var owner = model.owner
    private var userKey = model.lastUserKey
    private val origin = ChatFollowAnchor(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
    val pending get() = owner != null

    suspend fun awaitLayout(
        model: ChatListModel,
        state: LazyListState,
    ): Boolean {
        val key = model.lastUserKey
        if (model.sid != sid || model.owner !== owner || (key != null && userKey != null && key != userKey)) return false
        if (userKey == null) userKey = key
        withFrameNanos { }
        // 旧布局（甚至空布局）可能持续多帧。重组取消的是本轮等待，不是请求。
        return snapshotFlow {
            when {
                state.isScrollInProgress && state.lastScrolledBackward -> false
                state.layoutInfo.visibleItemsInfo.isNotEmpty() && origin.movedBack(state) -> false
                key != null && model.measuredBy(state) && !state.isScrollInProgress -> true
                else -> null
            }
        }.first { it != null } == true
    }

    fun cancel() {
        owner = null
    }

    suspend fun perform(scrollToItem: suspend () -> Unit) {
        if (!pending || userKey == null) return
        scrollToItem()
        currentCoroutineContext().ensureActive()
        owner = null
    }
}

@Suppress("FunctionName")
@Composable
internal fun MainChatFollow(
    listState: LazyListState,
    state: MainUiState,
    scroll: Int,
    model: ChatListModel,
    autoScroll: Boolean,
    footerHeight: Int,
    stillCurrent: () -> Boolean,
) {
    val threshold = with(LocalDensity.current) { 200.dp.roundToPx() }
    val revision = state.revision
    val stream = state.streamRevision
    val follow = state.followRevision
    val detachedAt = remember(state) { detachedScrolls[state] ?: 0 }
    DisposableEffect(state) {
        onDispose { detachedScrolls[state] = state.scrollToBottom }
    }
    val request =
        remember(state, scroll) {
            if (scroll == detachedAt || model.sid == null || model.owner == null) {
                null
            } else {
                SentRowScroll(model, listState)
            }
        }
    // 在新内容测量前取位置：正文只增长几行也足以把整个「正在生成」行推出视口。
    val anchor = remember(revision, stream, follow, scroll) { listState.nearBottomAnchor(threshold, footerHeight) }
    LaunchedEffect(revision, stream, follow, scroll, model, autoScroll) {
        if (!autoScroll) {
            request?.cancel()
            return@LaunchedEffect
        }
        if (request != null && request.pending) {
            if (!request.awaitLayout(model, listState) || !stillCurrent()) {
                request.cancel()
                return@LaunchedEffect
            }
            // 新版本已经写入但尚未重组，等下一轮拿到包含新尾项的模型。
            if (state.scrollToBottom != scroll || state.revision != revision || state.streamRevision != stream ||
                state.followRevision != follow
            ) {
                return@LaunchedEffect
            }
            request.perform { listState.scrollToItem(listState.layoutInfo.totalItemsCount - 1, Int.MAX_VALUE / 2) }
            return@LaunchedEffect
        }
        withFrameNanos { }
        val lastIndex = listState.layoutInfo.totalItemsCount - 1
        if (lastIndex < 0 || listState.isScrollInProgress) return@LaunchedEffect
        // 首次布局还没有旧锚点。等待布局期间若用户已上翻，也不能再拉回底部。
        val before = anchor ?: listState.nearBottomAnchor(threshold, footerHeight) ?: return@LaunchedEffect
        if (before.movedBack(listState)) return@LaunchedEffect
        // 超高流式行必须滚到末尾而不是滚到行首。
        listState.scrollToItem(lastIndex, Int.MAX_VALUE / 2)
    }
}

/** 演示会话（旧版 onRestoreInstanceState 恢复的本地草稿 id）：气泡 / 回复 / 工具 / 变更卡。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainDemoConversation(conversation: DrawerConversation) {
    val scheme = MaterialTheme.colorScheme
    conversation.messages.forEach { message ->
        if (message.fromUser) {
            MainUserBubble(message.text)
        } else {
            MainAssistantText(message.text)
        }
        message.tools.forEach { tool ->
            MainDemoToolRow(tool)
        }
        message.changes?.let { changes -> MainChangeCard(changes) }
    }
}

@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainDemoToolRow(tool: ToolCall) {
    val scheme = MaterialTheme.colorScheme
    MainToolRowFrame(
        iconRes =
            com.coda.mobileui.ui
                .toolIconRes(tool.name),
        name =
            com.coda.mobileui.ui
                .toolLabelRes(tool.name),
        summary = tool.summary,
        detail =
            when (tool.state) {
                ToolState.RUNNING -> stringResource(R.string.tool_state_running)
                ToolState.FAILED -> stringResource(R.string.tool_state_failed)
                ToolState.DONE -> ""
            },
        tint = scheme.onSurfaceVariant,
        onClick = null,
    )
}

/** 持久化快照可能先于或滞后于流式缓冲，取两者中更完整的正文。 */
private fun mainDisplayText(
    persisted: String,
    live: String?,
): String = if (live != null && live.length > persisted.length) live else persisted

/** 一条真实消息：用户气泡 / AI 思考块 + 正文 + 工具组 + 工作流卡。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainRealMessage(
    host: MainActivity,
    state: MainUiState,
    message: ZMessage,
    revision: Int,
    liveText: String?,
    liveReasoning: String?,
    running: Boolean,
    dotsState: CornerDotsState?,
    contentColor: Color,
) {
    val scheme = MaterialTheme.colorScheme
    val display = mainDisplayText(remember(message, revision) { message.text() }, liveText)
    val tools = remember(message, revision) { message.parts.filterIsInstance<ZPart.ToolPart>() }
    val partReasoning = remember(message, revision) { message.parts.filterIsInstance<ZPart.Reasoning>().joinToString("") { it.text } }
    val displayReasoning = mainDisplayText(partReasoning, liveReasoning)
    val files = remember(message, revision) { message.parts.filterIsInstance<ZPart.FilePart>() }
    // 消息已到、parts 尚空时，首笔增量也要显示。
    if (display.isEmpty() && tools.isEmpty() && displayReasoning.isEmpty() && files.isEmpty()) return
    if (message.role == "user") {
        MainUserBubble(display)
        files.forEach { f -> MainAttachmentRow(host, f, revision) }
        return
    }
    if (displayReasoning.isNotEmpty()) {
        val reasoningStreaming = running && displayReasoning.length > partReasoning.length
        MainReasoningBlock(host, state, message.id, displayReasoning, dotsState.takeIf { reasoningStreaming })
    }
    MainAssistantText(display, contentColor)
    // 工作流工具始终单独成卡；普通工具两个以上折叠成一组
    val workflowTools = tools.filter { ZWorkflowKit.isWorkflowTool(it.tool) }
    val plainTools = tools.filter { !ZWorkflowKit.isWorkflowTool(it.tool) }
    val collapseTools = plainTools.size >= 2
    val expanded = state.expandedTools[message.id] == true
    if (collapseTools) {
        Text(
            text = if (expanded) "收起 ${plainTools.size} 个工具" else "调用 ${plainTools.size} 个工具",
            fontSize = 13.sp,
            color = scheme.onSurfaceVariant,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable {
                        val open = state.expandedTools[message.id] == true
                        state.expandedTools[message.id] = !open
                    }.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
    if (!collapseTools || expanded) {
        plainTools.forEach { tool ->
            MainToolRow(host, tool)
        }
    }
    workflowTools.forEach { tool ->
        MainWorkflowCard(host, tool)
    }
}

/** 用户消息气泡（右对齐）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainUserBubble(text: String) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 48.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        if (text.isNotEmpty()) {
            Text(
                text = text,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                color = scheme.onSurface,
                modifier =
                    Modifier
                        .widthIn(max = 300.dp)
                        .background(scheme.surfaceContainerHigh, RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }
    }
}

/** AI 回复正文：Markdown 渲染（加粗、行内代码等由 markdownAnnotated 处理）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainAssistantText(
    text: String,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val style =
        TextStyle(
            color = color,
            fontSize = 15.sp,
            lineHeight = 22.sp,
        )
    val annotated =
        remember(text, color) {
            markdownAnnotated(text = if (text.isEmpty()) "…" else text, renderEnabled = true, baseStyle = style)
        }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 48.dp, top = 4.dp, bottom = 4.dp)) {
        Text(
            text = annotated,
            style = style,
            modifier = Modifier.widthIn(max = 320.dp).padding(vertical = 6.dp),
        )
    }
}

/** 思考块：一行标题 + 用时 + 折叠箭头，无底色，点开看思考正文。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainReasoningBlock(
    host: MainActivity,
    state: MainUiState,
    messageId: String,
    text: String,
    dotsState: CornerDotsState?,
) {
    val streaming = dotsState != null
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    val collapsed = state.reasoningCollapsed[messageId] ?: true
    val start =
        remember(messageId) {
            host.reasoningStart.getOrPut(messageId) { host.reasoningStartFallback() }
        }
    // 优先复用列表记录的交接时刻；只见过完成态的历史消息仍在首次显示时兜底。
    val doneAt =
        if (streaming) {
            null
        } else {
            remember(messageId) { host.reasoningDone.getOrPut(messageId) { System.currentTimeMillis() } }
        }
    val elapsed by
        produceState(
            initialValue = ((doneAt ?: System.currentTimeMillis()) - start).coerceAtLeast(0L),
            streaming,
            messageId,
        ) {
            while (streaming) {
                value = (System.currentTimeMillis() - start).coerceAtLeast(0L)
                delay(100)
            }
            if (doneAt != null) value = (doneAt - start).coerceAtLeast(0L)
        }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp).padding(bottom = 4.dp)) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable {
                        val nowCollapsed = state.reasoningCollapsed[messageId] ?: true
                        state.reasoningCollapsed[messageId] = !nowCollapsed
                    },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (dotsState != null) {
                CornerDots(
                    state = dotsState,
                    modifier = Modifier.padding(end = 10.dp),
                    color = neutral,
                    animating = true,
                )
            }
            Text(
                text = stringResource(if (streaming) R.string.reasoning_running else R.string.reasoning_done),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = neutral,
            )
            Text(
                text = host.fmtDur(elapsed),
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = neutral,
                modifier = Modifier.padding(start = 8.dp),
            )
            val rotation by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (collapsed) 0f else 180f,
                animationSpec =
                    androidx.compose.animation.core
                        .tween(
                            com.coda.mobileui.Motion.QUICK
                                .toInt(),
                        ),
                label = "reasoning-chevron",
            )
            Icon(
                painter = painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                tint = neutral,
                modifier = Modifier.padding(start = 2.dp).size(18.dp).rotate(rotation),
            )
        }
        if (!collapsed) {
            Text(
                text = text,
                fontSize = 13.sp,
                color = neutral,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** 「正在生成…」指示行：corner-dots + 文字。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainRunningIndicator(
    host: MainActivity,
    state: MainUiState,
    neutral: Color,
    dotsState: CornerDotsState,
    modifier: Modifier = Modifier,
) {
    val since = remember(state.runningSince) { state.runningSince ?: host.reasoningStartFallback() }
    val elapsed by
        produceState(initialValue = System.currentTimeMillis() - since, since) {
            while (true) {
                value = System.currentTimeMillis() - since
                delay(100)
            }
        }
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CornerDots(state = dotsState, modifier = Modifier.padding(end = 8.dp), color = neutral)
        Text(
            text = "正在生成… (${host.fmtDur(elapsed)})",
            fontSize = 12.sp,
            color = neutral,
        )
    }
}

/** 一回合只有一个指示器：优先放在仍有增量的思考块，快照追平后交给底部生成行。 */
internal data class CornerDotsActivity(
    val state: CornerDotsState,
    val reasoningMessageId: String?,
)

internal fun cornerDotsActivityForTurn(
    messages: List<ZMessage>,
    running: Boolean,
    liveReasoning: Map<String, CharSequence> = emptyMap(),
): CornerDotsActivity? {
    if (!running) return null
    var tool: String? = null
    var reasoningId: String? = null
    for (index in messages.indices.reversed()) {
        val message = messages[index]
        if (message.role == "user") break
        // 与 mainDisplayText 的长度判定一致。仅有持久化思考、空增量、或快照已追平，都不占用指示器。
        val liveLength = liveReasoning[message.id]?.length ?: 0
        var persistedLength = 0
        for (partIndex in message.parts.indices.reversed()) {
            val part = message.parts[partIndex]
            if (part is ZPart.Reasoning) persistedLength += part.text.length
            if (tool == null && part is ZPart.ToolPart && (part.status == "running" || part.status == "scheduled")) {
                tool = part.tool
            }
        }
        if (reasoningId == null && liveLength > persistedLength) reasoningId = message.id
        if (tool != null && reasoningId != null) break
    }
    return CornerDotsActivity(cornerDotsStateForTool(tool), reasoningId)
}

/** 工具调用行：图标 + 名称 + 摘要 + 状态，点击打开详情或子代理。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainToolRow(
    host: MainActivity,
    tool: ZPart.ToolPart,
) {
    val scheme = MaterialTheme.colorScheme
    MainToolRowFrame(
        iconRes = host.toolIcon(tool.tool),
        name = host.toolLabel(tool.tool),
        summary = (tool.output ?: tool.input ?: "").take(160),
        detail =
            when (tool.status) {
                "running", "scheduled" -> stringResource(R.string.tool_state_running)
                "error", "denied" -> stringResource(R.string.tool_state_failed)
                else -> ""
            },
        tint = scheme.onSurfaceVariant,
        onClick = {
            if (ZWorkflowKit.isAgentTool(tool.tool)) {
                host.showSubagentSheet(tool)
            } else {
                host.showToolDetail(tool)
            }
        },
    )
}

/** 工具行的公共骨架（真实工具与演示工具共用）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainToolRowFrame(
    iconRes: Int,
    name: String,
    summary: String,
    detail: String,
    tint: Color,
    onClick: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 8.dp).widthIn(max = 160.dp),
        )
        Text(
            text = summary,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.padding(start = 8.dp).weight(1f),
        )
        if (detail.isNotEmpty()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp).widthIn(max = 160.dp),
            )
        }
    }
}

// ---------------------------------------------------------------- 工作流卡

/** 工作流卡：状态点 + 名称 + 状态词 + 阶段时间轴 + 当前步骤 + 实时动态。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainWorkflowCard(
    host: MainActivity,
    tool: ZPart.ToolPart,
) {
    val scheme = MaterialTheme.colorScheme
    val run = host.zc.workflowRunForToolCall(tool.callId)
    val snapshot = host.codaWorkflowText(tool)
    val phases = ZWorkflowKit.parsePhases(snapshot)
    val current = ZWorkflowKit.currentPhase(phases)
    val running =
        run?.status == "running" || run?.status == "pending" ||
            tool.status == "running" || tool.status == "scheduled"
    val neutral = scheme.onSurfaceVariant
    val primary = scheme.primary
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                .clickable { host.showWorkflowSheet(tool) }
                .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusMark(
                status = MainWorkflowStatus.markState(run?.status, tool.status),
                inkColor = if (running) primary else neutral,
            )
            Text(
                text = ZWorkflowKit.workflowToolLabel(tool.tool),
                fontSize = 12.sp,
                color = neutral,
                modifier = Modifier.padding(start = 8.dp, end = 6.dp),
            )
            Text(
                text = run?.name ?: tool.title?.takeIf { it.isNotEmpty() } ?: "工作流",
                fontSize = 13.sp,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = MainWorkflowStatus.statusWord(run?.status, tool.status),
                fontSize = 12.sp,
                color = neutral,
            )
        }
        if (phases.isEmpty()) {
            Text(
                text = "等待阶段信息，内核上报后出现时间轴",
                fontSize = 12.sp,
                color = neutral,
                modifier = Modifier.padding(top = 8.dp),
            )
        } else {
            MainWorkflowTimeline(phases, primary = primary, neutral = neutral, onSurface = scheme.onSurface)
            Text(
                text = MainWorkflowStatus.currentStepText(phases, current, snapshot),
                fontSize = 12.sp,
                color = primary,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        host.zc.liveOfWorkflow(run?.runId)?.let { live ->
            Text(
                text = live.line,
                fontSize = 12.sp,
                color = neutral,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (run != null && !running && host.zc.liveOfWorkflow(run.runId)?.resumable == true) {
            Text(
                text = "已停止 · 可以继续",
                fontSize = 12.sp,
                color = primary,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** 工作流时间轴：状态点 + 竖线 + 步骤名 + 状态词，每行 30dp。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainWorkflowTimeline(
    phases: List<ZWorkflowPhase>,
    primary: Color,
    neutral: Color,
    onSurface: Color,
) {
    Column(Modifier.padding(top = 8.dp)) {
        phases.forEachIndexed { i, ph ->
            Row(Modifier.fillMaxWidth().height(30.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(22.dp).height(30.dp), contentAlignment = Alignment.Center) {
                    if (i < phases.size - 1) {
                        Box(
                            Modifier
                                .width(2.dp)
                                .height(30.dp)
                                .background(neutral.copy(alpha = 0.35f)),
                        )
                    }
                    StatusMark(
                        status = ZWorkflowKit.phaseMarkState(ph.state),
                        inkColor = if (ph.isCurrent) primary else neutral,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "${ph.index}. ${ph.name}",
                        fontSize = 13.sp,
                        color = if (ph.isCurrent) onSurface else neutral,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val bits = mutableListOf(ZWorkflowKit.phaseStateLabel(ph.state))
                    if (ph.rounds > 1) bits += "第 ${ph.rounds} 轮"
                    val progress = ZWorkflowKit.stepProgressLabel(ph)
                    if (progress.isNotEmpty()) bits += progress
                    if (ph.duration.isNotEmpty()) bits += ph.duration
                    Text(
                        text = bits.joinToString(" · "),
                        fontSize = 11.sp,
                        color = neutral,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 工作流卡片的纯展示逻辑（工作流半屏与主界面卡共用）。 */
object MainWorkflowStatus {
    fun statusWord(
        runStatus: String?,
        toolStatus: String,
    ): String =
        if (runStatus != null) {
            ZWorkflowKit.runStatusLabel(runStatus)
        } else {
            ZWorkflowKit.toolStatusLabel(toolStatus)
        }

    fun markState(
        runStatus: String?,
        toolStatus: String,
    ): String =
        when {
            runStatus == "running" || runStatus == "pending" -> "running"
            runStatus == "completed" -> "done"
            runStatus == "errored" -> "failed"
            runStatus == "stopped" -> "cancelled"
            toolStatus == "running" || toolStatus == "scheduled" -> "running"
            toolStatus == "error" || toolStatus == "denied" -> "failed"
            else -> "done"
        }

    fun currentStepText(
        phases: List<ZWorkflowPhase>,
        current: ZWorkflowPhase?,
        text: String?,
    ): String {
        if (current == null) return "当前步骤：等待阶段上报"
        val actors = ZWorkflowKit.parseActors(text)
        val active = ZWorkflowKit.activeActorCount(actors, current)
        val bits =
            mutableListOf(
                "当前步骤 ${current.index}/${phases.size}",
                current.name,
                ZWorkflowKit.phaseStateLabel(current.state),
            )
        val progress = ZWorkflowKit.stepProgressLabel(current)
        if (progress.isNotEmpty()) bits += progress
        if (active > 0) bits += "$active 个子智能体在跑"
        return bits.joinToString(" · ")
    }
}

// ---------------------------------------------------------------- 待办卡

/** 待办卡片：最多 12 项，每项状态点 + 文本（完成划删除线）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainTodoCard(todos: List<com.coda.mobileui.core.ZParse.ZTodo>) {
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    val primary = scheme.primary
    val done = todos.count { it.status == "completed" }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 8.dp)
            .background(scheme.surfaceContainerLow, RoundedCornerShape(28.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = "待办 · $done/${todos.size} 已完成",
            fontSize = 12.sp,
            color = neutral,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        todos.take(12).forEach { t ->
            val st =
                when (t.status) {
                    "completed" -> "done"
                    "in_progress" -> "running"
                    "cancelled" -> "cancelled"
                    "failed" -> "failed"
                    else -> "pending"
                }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                verticalAlignment = Alignment.Top,
            ) {
                StatusMark(
                    status = st,
                    inkColor = if (st == "running") primary else neutral,
                    modifier = Modifier.padding(top = 2.dp, end = 9.dp).size(17.dp),
                )
                MainTodoText(t, st, neutral, scheme.onSurface, Modifier.weight(1f))
            }
        }
        if (todos.size > 12) {
            Text(
                text = "… 还有 ${todos.size - 12} 项",
                fontSize = 12.sp,
                color = neutral,
            )
        }
    }
}

/** 待办文本：刚完成时 180ms 后再划删除线（对齐原版入场动画）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainTodoText(
    todo: com.coda.mobileui.core.ZParse.ZTodo,
    st: String,
    neutral: Color,
    onSurface: Color,
    modifier: Modifier = Modifier,
) {
    var struck by remember(todo.content, st) { mutableStateOf(false) }
    LaunchedEffect(todo.content, st) {
        if (st == "done") {
            delay(180)
            struck = true
        } else {
            struck = false
        }
    }
    Text(
        text = todo.content,
        fontSize = 13.sp,
        color = if (st == "done" || st == "cancelled") neutral else onSurface,
        textDecoration = if (struck) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
        modifier = modifier,
    )
}

// ---------------------------------------------------------------- 附件 / 变更卡

internal typealias ImagePreviewLoader = suspend (ZPart.FilePart, ImagePreviewKey, Int) -> Bitmap?

/** null 结果也要结束加载；不能把它和还没收到结果混为一谈。 */
private class LoadedPreview(
    val bitmap: Bitmap?,
)

/** 控制器统一处理 IO、采样和单飞；离屏、关闭或换租约/尺寸时取消当前消费者。 */
@Composable
private fun rememberImagePreview(
    host: MainActivity,
    file: ZPart.FilePart,
    key: ImagePreviewKey,
    targetPx: Int,
    load: ImagePreviewLoader,
): LoadedPreview? {
    var result by remember(key, targetPx) { mutableStateOf<LoadedPreview?>(null) }
    LaunchedEffect(key, targetPx) {
        val bitmap = load(file, key, targetPx)
        currentCoroutineContext().ensureActive()
        // 租约可能已变，但新 revision 还没触发重组。
        if (host.zc.imagePreviewKey(file) == key) result = LoadedPreview(bitmap)
    }
    return result
}

/** 用户消息里的附件行：缩略图/图标 + 文件名 + 大小；图片点击全屏预览。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun MainAttachmentRow(
    host: MainActivity,
    f: ZPart.FilePart,
    revision: Int,
    load: ImagePreviewLoader = host.zc::loadImagePreview,
) {
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    val isImage = f.mime.startsWith("image/")
    val key = remember(f, revision) { if (isImage) host.zc.imagePreviewKey(f) else null }
    val preview = key?.let { rememberImagePreview(host, f, it, 128, load) }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Row(
            modifier =
                Modifier
                    .padding(end = 16.dp)
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                    .then(
                        if (key != null) {
                            Modifier.clickable { host.openImagePreview(f) }
                        } else {
                            Modifier
                        },
                    ).padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val bmp = preview?.bitmap
            if (bmp != null) {
                androidx.compose.foundation.Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(4.dp)),
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_file),
                    contentDescription = null,
                    tint = neutral,
                    modifier = Modifier.size(36.dp).padding(8.dp),
                )
            }
            Column(Modifier.padding(start = 8.dp)) {
                Text(
                    text = f.filename,
                    fontSize = 13.sp,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
                val dims = if (isImage && f.width > 0) " · ${f.width}×${f.height}" else ""
                val status = if (preview != null && bmp == null) " · 图片不可用" else ""
                Text(
                    text = host.fmtSize(f.sizeBytes) + dims + status,
                    fontSize = 11.sp,
                    color = neutral,
                )
            }
        }
    }
}

/** 变更摘要卡片：标题 + 每个文件的增减 + 合计。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainChangeCard(changes: ChangeSummary) {
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    val addedColor = colorResource(R.color.change_added)
    val removedColor = colorResource(R.color.change_removed)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 6.dp)
            .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(R.drawable.ic_file),
                contentDescription = null,
                tint = neutral,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = changes.title,
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurface,
                modifier = Modifier.padding(start = 8.dp).weight(1f),
            )
        }
        Column(Modifier.padding(top = 6.dp)) {
            changes.files.forEach { file ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "+" + formatCharCount(file.added),
                        style = MaterialTheme.typography.labelSmall,
                        color = addedColor,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                    Text(
                        text = "-" + formatCharCount(file.removed),
                        style = MaterialTheme.typography.labelSmall,
                        color = removedColor,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
        val added = changes.files.sumOf { it.added }
        val removed = changes.files.sumOf { it.removed }
        Text(
            text =
                buildAnnotatedString {
                    withStyle(SpanStyle(color = addedColor)) { append("+${formatCharCount(added)}") }
                    append(" ")
                    withStyle(SpanStyle(color = removedColor)) { append("-${formatCharCount(removed)}") }
                },
            style = MaterialTheme.typography.labelSmall,
            color = neutral,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

// ---------------------------------------------------------------- 新会话工作区

/** 创建页的输入和校验都在同一张卡片上，错误不会被遮罩挡住。 */
@Suppress("FunctionName")
@Composable
internal fun MainCreateWorkspaceEditor(
    name: String,
    error: String?,
    onNameChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val label = stringResource(R.string.workspace_name)
    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }
    MainSheetTextField(
        value = name,
        onValueChange = onNameChange,
        hint = label,
        singleLine = true,
        onSubmit = onSubmit,
        modifier = Modifier.padding(top = 10.dp).focusRequester(focus).semantics { contentDescription = label },
    )
    if (error != null) {
        Text(
            text = error,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** 只占用附件与发送按钮之间的空位。点击移除后，首次发送仍可使用临时工作区。 */
@Suppress("FunctionName")
@Composable
private fun MainWorkspaceChip(
    path: String,
    onClear: () -> Unit,
) {
    val name = File(path).name.ifEmpty { path }
    InputChip(
        selected = true,
        onClick = onClear,
        label = { Text(name, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
        leadingIcon = {
            Icon(painterResource(R.drawable.ic_folder), contentDescription = null, modifier = Modifier.size(18.dp))
        },
        trailingIcon = {
            Icon(
                painterResource(R.drawable.ic_close_lucide),
                contentDescription = stringResource(R.string.workspace_clear_named, name),
                modifier = Modifier.size(18.dp),
            )
        },
    )
}

// ---------------------------------------------------------------- 输入区

/** 底部输入区：斜杠命令建议 + 玻璃输入卡片（附件 chips / Markdown 输入框 / 附件与发送按钮）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainComposer(
    host: MainActivity,
    state: MainUiState,
    backdrop: LayerBackdrop,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val blur = rememberBlurEffective(SettingsStore.KEY_BLUR_BOTTOM_BAR)
    val glass = rememberBlurEffective(SettingsStore.KEY_GLASS_BOTTOM_BAR)
    val radius = rememberBlurRadiusPx()
    val topBorder =
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
            .padding(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 12.dp)
    Column(modifier.then(topBorder)) {
        val commands = mainSlashSuggestions(host, state)
        if (commands != null) {
            MainSlashPanel(host, commands)
        }
        Box(
            Modifier
                .fillMaxWidth()
                .codaGlassSurface(backdrop, blur, glass, RoundedCornerShape(28.dp), scheme.surfaceContainer, radius),
        ) {
            Column(Modifier.padding(start = 8.dp, top = 4.dp, end = 8.dp, bottom = 6.dp)) {
                MainAttachChips(host, state)
                // 输入框（Markdown 预览可关）
                Box(Modifier.fillMaxWidth().padding(start = 10.dp, top = 10.dp, end = 10.dp, bottom = 6.dp)) {
                    if (state.input.isEmpty()) {
                        Text(
                            text = stringResource(R.string.composer_hint),
                            fontSize = 16.sp,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    MarkdownEditor(
                        value = state.input,
                        onValueChange = { host.onInputChange(it) },
                        renderEnabled = state.inputRenderEnabled,
                        selectionEndTick = state.inputSelectionEndTick,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp, max = 140.dp)
                                .onFocusChanged { host.onInputFocusChanged(it.isFocused) }
                                .focusRequester(state.inputFocus),
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(enabled = state.canAttachFiles, onClick = { host.attachFiles() }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_add),
                            contentDescription = stringResource(R.string.attach),
                            tint = scheme.onSurfaceVariant,
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        if (state.canPickWorkspace) {
                            state.composerWorkspace?.let { path ->
                                MainWorkspaceChip(path) { host.selectWorkspace(null) }
                            }
                        }
                    }
                    MainSendButton(state, host::defaultSendModeIndex, host::sendMessage)
                }
            }
        }
    }
}

/** 附件行直接观察当前草稿，整份替换和单个附件变化都要刷新。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun MainAttachChips(
    host: MainActivity,
    state: MainUiState,
) {
    val draft = state.composerDraft
    val omitted = draft.omittedAttachmentCount
    if (omitted > 0) {
        val english = LocalConfiguration.current.locales[0].language == "en"
        Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text =
                    if (english) {
                        "Draft size limit reached. Attachments not restored: $omitted. Add them again if needed, then confirm."
                    } else {
                        "草稿超出保存上限，$omitted 个附件未恢复。可先补选，再确认当前内容。"
                    },
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = draft::confirmRestoredAttachments, enabled = !draft.isImporting) {
                Text(if (english) "Confirm" else "确认继续")
            }
        }
    }
    val attachments = draft.attachments
    if (attachments.isNotEmpty()) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 6.dp, top = 6.dp, end = 6.dp),
        ) {
            attachments.toList().forEach { att ->
                MainAttachChip(host, att)
            }
        }
    }
}

/** 待发送附件 chip：文件图标 + 名称 + 大小 + 移除按钮。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainAttachChip(
    host: MainActivity,
    att: ComposerDraft.Attachment,
) {
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    Row(
        modifier =
            Modifier
                .padding(end = 6.dp)
                .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                .padding(start = 10.dp, top = 6.dp, end = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_file),
            contentDescription = null,
            tint = neutral,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = att.name,
            fontSize = 12.sp,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.padding(start = 6.dp, end = 4.dp).widthIn(max = 150.dp),
        )
        Text(
            text = host.fmtSize(att.sizeBytes),
            fontSize = 11.sp,
            color = neutral,
        )
        Icon(
            painter = painterResource(R.drawable.ic_close_lucide),
            contentDescription = null,
            tint = neutral,
            modifier =
                Modifier
                    .padding(start = 8.dp)
                    .size(14.dp)
                    .clickable { host.removeAttachment(att) },
        )
    }
}

/** 发送按钮：轻点发送；长按 360ms 浮出模式条（上下拖选、松手发送或取消）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun MainSendButton(
    state: MainUiState,
    defaultModeIndex: () -> Int,
    send: (MainSendIntent) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val mode = state.sendMode
    val action = state.sendAction
    val english = LocalConfiguration.current.locales[0].language == "en"
    val sendLabel = stringResource(R.string.send)
    val label =
        when (action) {
            MainSendAction.Importing -> if (english) "Importing attachments" else "正在导入附件"
            MainSendAction.Sending -> if (english) "Sending" else "正在发送"
            MainSendAction.Stop -> if (english) "Stop generating" else "停止生成"
            else -> sendLabel
        }
    val currentSend by rememberUpdatedState(send)
    val defaultIndex by rememberUpdatedState(defaultModeIndex)
    val displayed = state.sendIntent(SendModeView.MODES[defaultIndex()])
    var button by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var pressed by remember { mutableStateOf<MainSendIntent?>(null) }
    var keyPress by remember { mutableStateOf<Pair<Key, MainSendIntent>?>(null) }
    var menu by remember(displayed) { mutableStateOf<MainSendIntent?>(null) }

    fun perform(intent: MainSendIntent): Boolean {
        if (!state.canPerform(intent)) return false
        currentSend(intent)
        return true
    }

    fun finishGesture() {
        pressed = null
        mode.hide()
        state.sendCancelling = false
    }

    LaunchedEffect(pressed) {
        val intent = pressed ?: return@LaunchedEffect
        if (intent.action == MainSendAction.Send) {
            delay(360)
            if (pressed === intent && state.canPerform(intent)) {
                mode.show(SendModeView.MODES.indexOf(intent.mode))
                state.sendCancelling = mode.isCancelling
            }
        }
    }

    val cancelling = state.sendCancelling
    val bg = if (cancelling) Color(0xFFD9453D) else scheme.primary
    val fg = if (cancelling) Color.White else scheme.onPrimary
    val chooseLabel = if (english) "Choose send mode" else "选择发送模式"
    Box(
        modifier =
            Modifier
                .size(48.dp)
                .onGloballyPositioned {
                    button = it
                    state.sendButtonCenterWindow = it.boundsInWindow().center
                }.alpha(if (action.enabled) 1f else 0.4f)
                .background(bg, CircleShape)
                .semantics {
                    contentDescription = label
                    role = Role.Button
                    if (!action.enabled) disabled() else onClick(label) { perform(displayed) }
                    if (action == MainSendAction.Send) {
                        onLongClick(chooseLabel) {
                            menu = displayed
                            true
                        }
                        customActions =
                            SendModeView.MODES.map { name ->
                                CustomAccessibilityAction("$sendLabel · $name") { perform(displayed.copy(mode = name)) }
                            }
                    }
                }.onFocusChanged { if (!it.isFocused) keyPress = null }
                .onKeyEvent { event ->
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter -> {
                            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                                keyPress = event.key to displayed
                            } else if (event.type == KeyEventType.KeyUp) {
                                val start = keyPress
                                keyPress = null
                                if (start?.first == event.key && !event.nativeKeyEvent.isCanceled) perform(start.second)
                            }
                            true
                        }

                        Key.DirectionUp -> {
                            if (action != MainSendAction.Send) return@onKeyEvent false
                            if (event.type == KeyEventType.KeyDown) menu = displayed
                            true
                        }

                        else -> {
                            false
                        }
                    }
                }.focusable(enabled = action.enabled)
                .pointerInputSend(
                    intent = displayed,
                    button = { button },
                    onDown = { pressed = displayed.copy(mode = SendModeView.MODES[defaultIndex()]) },
                    onMove = { point ->
                        if (mode.visible) {
                            mode.updateDrag(point)
                            state.sendCancelling = mode.isCancelling
                        }
                    },
                    onRelease = { point, insideButton ->
                        val start = pressed
                        val name =
                            when {
                                mode.visible -> mode.updateDrag(point)
                                insideButton -> start?.mode
                                else -> null
                            }
                        finishGesture()
                        if (start != null && name != null) perform(start.copy(mode = name))
                    },
                    onCancel = ::finishGesture,
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (action == MainSendAction.Importing || action == MainSendAction.Sending) {
            CircularProgressIndicator(Modifier.size(22.dp), color = fg, strokeWidth = 2.dp)
        } else {
            val icon =
                when {
                    action == MainSendAction.Stop -> R.drawable.ic_tool_stop
                    mode.visible -> R.drawable.ic_close_lucide
                    else -> R.drawable.ic_arrow_up
                }
            Icon(painterResource(icon), contentDescription = null, tint = fg, modifier = Modifier.size(22.dp))
        }
        menu?.takeIf { state.canPerform(it) }?.let { start ->
            DropdownMenu(expanded = true, onDismissRequest = { menu = null }) {
                SendModeView.MODES.forEach { name ->
                    DropdownMenuItem(text = { Text("$sendLabel · $name") }, onClick = {
                        menu = null
                        perform(start.copy(mode = name))
                    })
                }
            }
        }
    }
}

/** 移动、抬手和点列统一用窗口坐标。原指针消失、被消费或按钮已卸载都只取消。 */
private fun Modifier.pointerInputSend(
    intent: MainSendIntent,
    button: () -> LayoutCoordinates?,
    onDown: () -> Unit,
    onMove: (Offset) -> Unit,
    onRelease: (point: Offset, insideButton: Boolean) -> Unit,
    onCancel: () -> Unit,
): Modifier =
    pointerInput(intent.draft, intent.version, intent.action, intent.runtime) {
        if (!intent.action.enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            onDown()
            var cancelled = false
            var completed = false
            var release = down.position

            fun onUp() {
                val coords = button()
                if (coords == null || !coords.isAttached) return onCancel()
                val point = coords.localToWindow(release)
                onRelease(point, point in coords.boundsInWindow())
            }

            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull()?.takeIf { it.id == down.id }
                    if (change == null || change.isConsumed) {
                        cancelled = true
                        break
                    }
                    if (!change.pressed) {
                        release = change.position
                        break
                    }
                    val coords = button()
                    if (coords != null && coords.isAttached) onMove(coords.localToWindow(change.position))
                    change.consume()
                }
                completed = true
            } finally {
                if (completed && !cancelled) onUp() else onCancel()
            }
        }
    }

/** 斜杠命令建议：输入以「/」开头且还没打空格时浮在输入区上方，返回匹配的命令列表（null = 不显示）。 */
@Composable
private fun mainSlashSuggestions(
    host: MainActivity,
    state: MainUiState,
): List<com.coda.mobileui.core.ZSlashCommand>? {
    val text = state.input
    val query =
        when {
            !text.startsWith("/") -> null
            text.contains(' ') || text.contains('\n') -> null
            else -> text.substring(1)
        }
    if (query == null) return null
    // revision 变化（控制器状态刷新，比如命令表刚加载完）就重读并重算
    val revision = state.revision
    val matched =
        remember(revision, query) {
            if (host.zc.slashCommands.isEmpty()) {
                emptyList()
            } else {
                host.zc.slashCommands
                    .filter { it.name.startsWith(query, true) }
                    .take(8)
            }
        }
    if (matched.isEmpty()) return null
    return matched
}

/** 斜杠命令面板：最近使用 + 命令 + 「输入搜索…」提示。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainSlashPanel(
    host: MainActivity,
    commands: List<com.coda.mobileui.core.ZSlashCommand>,
) {
    val scheme = MaterialTheme.colorScheme
    val store = remember(host) { SettingsStore.get(host) }
    val onSurface = scheme.onSurface
    val secondary = scheme.onSurfaceVariant
    val recent =
        store.slashRecent
            .mapNotNull { n -> commands.find { it.name == n } }
            .take(2)
    val others = commands.filter { c -> recent.none { it.name == c.name } }.take(6)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        shape = RoundedCornerShape(18.dp),
        color = scheme.surfaceContainerHigh,
        tonalElevation = 8.dp,
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            if (recent.isNotEmpty()) {
                SlashGroupTitle("最近使用", secondary)
                recent.forEach { SlashCommandRow(host, it, R.drawable.ic_clock, onSurface, secondary) }
            }
            if (others.isNotEmpty()) {
                SlashGroupTitle("命令", secondary)
                others.forEach { SlashCommandRow(host, it, R.drawable.ic_command, onSurface, secondary) }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(secondary.copy(alpha = 28f / 255f)))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_search),
                    contentDescription = null,
                    tint = secondary,
                    modifier = Modifier.padding(end = 8.dp).size(13.dp),
                )
                Text(text = "输入搜索…", fontSize = 12.sp, color = secondary)
            }
        }
    }
}

@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun SlashGroupTitle(
    title: String,
    color: Color,
) {
    Text(
        text = title,
        fontSize = 12.sp,
        color = color,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 7.dp, bottom = 2.dp),
    )
}

@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun SlashCommandRow(
    host: MainActivity,
    cmd: com.coda.mobileui.core.ZSlashCommand,
    iconRes: Int,
    onSurface: Color,
    secondary: Color,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { host.insertSlashCommand(cmd.name) }
                .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = secondary,
            modifier = Modifier.padding(end = 12.dp).size(17.dp),
        )
        Text(
            text = "/" + cmd.name,
            fontSize = 15.sp,
            color = onSurface,
            maxLines = 1,
        )
        if (cmd.description.isNotEmpty()) {
            Text(
                text = cmd.description,
                fontSize = 12.sp,
                color = secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 10.dp).weight(1f),
            )
        }
    }
}

// ---------------------------------------------------------------- 图片预览

/** 同会话刷新会整体替换部件；重复消息 id 优先匹配点击的原部件，无法消歧时不猜。 */
private fun currentPreviewFile(
    selected: ZPart.FilePart,
    sid: String?,
    messages: List<ZMessage>,
): ZPart.FilePart? {
    if (sid == null || selected.sessionId != sid) return null
    var match: ZPart.FilePart? = null
    var ambiguous = false
    for (message in messages.asReversed()) {
        if (message.id != selected.messageId) continue
        for (part in message.parts) {
            if (part !is ZPart.FilePart || part.partIndex != selected.partIndex || part.sessionId != sid ||
                part.messageId != message.id
            ) {
                continue
            }
            if (part === selected) return part
            if (match != null) ambiguous = true
            match = part
        }
    }
    return match.takeUnless { ambiguous }
}

/** 图片预览：全屏黑底、点按关闭；按屏幕尺寸采样解码（#676）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun MainImagePreview(
    host: MainActivity,
    state: MainUiState,
    f: ZPart.FilePart,
    load: ImagePreviewLoader = host.zc::loadImagePreview,
) {
    val revision = state.revision
    val sid = host.zc.currentSessionId
    val file = remember(f, sid, revision) { currentPreviewFile(f, sid, host.zc.messages) }
    val key = remember(file, revision) { file?.takeIf { it.mime.startsWith("image/") }?.let(host.zc::imagePreviewKey) }
    if (file == null || key == null) {
        SideEffect { if (state.previewImage === f) host.closeImagePreview() }
        return
    }
    if (file != f) {
        // 及时释放已被替换的快照（可能包含很长的内联图片）。
        SideEffect { if (state.previewImage === f) host.openImagePreview(file) }
    }
    val metrics = LocalResources.current.displayMetrics
    val targetPx = maxOf(metrics.widthPixels, metrics.heightPixels)
    val preview = rememberImagePreview(host, file, key, targetPx, load)
    Dialog(
        onDismissRequest = { host.closeImagePreview() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .clickable { host.closeImagePreview() },
            contentAlignment = Alignment.Center,
        ) {
            val bmp = preview?.bitmap
            if (bmp != null) {
                androidx.compose.foundation.Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = file.filename,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val message = if (preview == null) "正在加载图片…" else "图片不可用，可能已过期或未妥善保存"
                Text(text = message, color = Color.White, textAlign = TextAlign.Center)
            }
        }
    }
}

/** 工具图标（与旧 MainActivity.toolIcon 一致，供演示会话共用）。 */
internal fun toolIconRes(name: String): Int =
    when (name) {
        "Bash" -> R.drawable.ic_tool_bash
        "Read" -> R.drawable.ic_tool_read
        "Write" -> R.drawable.ic_tool_write
        "Edit" -> R.drawable.ic_tool_edit
        "Glob" -> R.drawable.ic_tool_glob
        "Grep" -> R.drawable.ic_tool_grep
        "Agent" -> R.drawable.ic_tool_agent
        "TodoWrite" -> R.drawable.ic_tool_todo_write
        "TodoRead" -> R.drawable.ic_tool_todo_read
        "WebFetch" -> R.drawable.ic_tool_web_fetch
        "WebSearch" -> R.drawable.ic_tool_web_search
        "Skill" -> R.drawable.ic_tool_skill
        "AskUserQuestion" -> R.drawable.ic_tool_ask
        "TaskOutput" -> R.drawable.ic_tool_task_output
        "ApplyPatch" -> R.drawable.ic_tool_patch
        else -> R.drawable.ic_tool_other
    }

/** 工具名中文短名（与旧 MainActivity.toolLabel 一致，供演示会话共用）。 */
internal fun toolLabelRes(name: String): String =
    when (name) {
        "Bash" -> "运行命令"
        "Read" -> "读取文件"
        "Write" -> "写入文件"
        "Edit" -> "编辑文件"
        "Glob" -> "查找文件"
        "Grep" -> "搜索内容"
        "Agent" -> "子代理"
        "TodoWrite" -> "更新任务"
        "TodoRead" -> "查看任务"
        "WebFetch" -> "抓取网页"
        "WebSearch" -> "联网搜索"
        "Skill" -> "调用技能"
        "AskUserQuestion" -> "询问"
        "ApplyPatch" -> "应用补丁"
        "TaskOutput" -> "任务输出"
        "TaskStop" -> "停止任务"
        "SubmitResult" -> "提交结果"
        "CreateWorkflow" -> "创建工作流"
        "ReadSessionContext" -> "读取会话"
        "SendMessage" -> "发送消息"
        else -> name
    }

/** 发送模式条：按发送按钮中心定位，点列与按钮中心对齐。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun BoxScope.MainSendModeStrip(state: MainUiState) {
    val mode = state.sendMode
    if (!mode.visible) return
    // 模式条挂在会话页根 Box 上层（TopStart 坐标）：点列中心 = 发送按钮中心 x，
    // 定位沿用旧版的留白与行距，不能据此推算点的实际位置。
    val density = LocalDensity.current
    val dotX = with(density) { SEND_STRIP_DOT_CENTER_X_DP.dp.toPx() }
    val bottomDotY = with(density) { SEND_STRIP_BOTTOM_DOT_Y_DP.dp.toPx() }
    val rowStep = with(density) { SendModeView.ROW_STEP_DP.dp.toPx() }
    val center =
        state.sendButtonCenterWindow - state.rootOriginWindow
    SendModeStrip(
        state = mode,
        modifier =
            Modifier
                .align(Alignment.TopStart)
                .offset {
                    IntOffset(
                        x = (center.x - dotX).toInt(),
                        y = (center.y - rowStep - bottomDotY).toInt(),
                    )
                },
    )
}
