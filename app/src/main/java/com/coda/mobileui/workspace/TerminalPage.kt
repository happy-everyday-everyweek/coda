package com.coda.mobileui.workspace

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.R
import com.coda.mobileui.ui.rememberSystemReducedMotion
import com.kyant.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.InputStreamReader
import java.util.regex.Pattern
import kotlin.concurrent.thread

/**
 * 终端标签页。
 *
 * 黑底浅字、可选择的输出和两行 Termux 附加键。状态与反馈收在工具栏，避免挡住命令。
 * 容器里没有伪终端，会话是常驻 shell，输入直接写入它的标准输入，输出按行渲染，
 * 并自绘一个闪烁块光标，因为管道没有 tty，系统不会给光标。
 * 多会话沿用容器原有标签页系统，本页不自建标签条。
 *
 * #1136 起界面是 Compose：输出区是可选中文本，输入法输入由一个 1×1 的隐藏输入框承接，
 * 会话、回显、转录这些逻辑仍是本类的方法。
 */
class TerminalPage(
    host: WorkspaceActivity,
    // 由 WorkspaceActivity 传入用于恢复页面状态；本页目前不读它，
    // 但构造签名要与其余工作区页面保持一致，不能删。
    // 不写成 private val：那样会变成未使用的私有属性，而这里只需要
    // 接收构造参数即可。
    saved: JSONObject,
) : WorkspacePage(host) {
    override val kind: String = WorkspaceTabs.TERMINAL
    override val title: String = "终端"

    // 同一目录可以有多个终端；编号跟随标签，而不是随重开会话改变。恢复工作区时启动的是新进程。
    private val sessionLabel = "bash #${++lastSessionNumber}"
    private val main = Handler(Looper.getMainLooper())
    private val lines = StringBuilder()
    private val pending = StringBuilder()
    private val echo = StringBuilder()
    private var queuedLineLength = 0
    private var historyVersion = 0

    // 每次启动用独立的所有者，异步回调只认当前这一个。
    private val lifecycle = TerminalLifecycle()
    private var attached: TerminalSession? = null
    private var restartRequest by mutableStateOf<TerminalSession?>(null)

    // 只在主线程记账：flush 已成功但回显还在消息队列里的写入也算在内。
    private var pendingWrites = 0
    private var readerEnded = false

    @Volatile
    private var visible = true
    private var refreshScheduled = false
    private val refresh =
        Runnable {
            refreshScheduled = false
            render()
        }

    /** 是否跟随输出滚动到底部；用户往上翻时关掉。 */
    private var follow by mutableStateOf(true)
    private var ctrlArmed by mutableStateOf(false)
    private var altArmed by mutableStateOf(false)
    private var keyboardShown by mutableStateOf(false)
    private var cursorOn by mutableStateOf(true)

    /** 转录（正文 + 尾部）的版本号：逻辑改内容后自增，界面据此重组。 */
    private var transcriptVersion by mutableIntStateOf(0)

    /** null 表示会话可写。短暂的操作反馈不进转录，也不改变会话状态。 */
    private var statusText by mutableStateOf<String?>(STARTING)
    private var feedback by mutableStateOf<String?>(null)
    private val dismissFeedback = Runnable { feedback = null }

    /** 每次需要把焦点还给输入框并弹出键盘时自增。 */
    private var focusTick by mutableIntStateOf(0)

    private val scroll = ScrollState(0)

    /** 由 Composable 注入：请求输入框焦点、控制软键盘。 */
    private var requestFocus: () -> Unit = {}

    /** 由 Composable 注入的软键盘控制器。 */
    private var keyboardController: SoftwareKeyboardController? = null

    override fun onShown() {
        if (lifecycle.closed) return
        visible = true
        start()
        resync()
        // 打开终端就直接把焦点与键盘备好，不必先点一下屏幕才开始能打字。
        focusTick++
    }

    override fun onHidden() {
        visible = false
        restartRequest = null
        main.removeCallbacks(refresh)
        refreshScheduled = false
    }

    override fun onClosed() {
        onHidden()
        lifecycle.close()
        attached = null
        // 本页独有的 Handler：清理输出泵和延迟渲染。
        main.removeCallbacksAndMessages(null)
    }

    override fun subtitle(): String {
        val path = runCatching { host.env.guestPath(host.root.absolutePath) }.getOrNull()
        val state = if (lifecycle.current == null) "未启动" else statusText ?: "运行中"
        return listOfNotNull("$sessionLabel · $state", path).joinToString("\n")
    }

    override fun saveState(): JSONObject =
        JSONObject()
            .put("cwd", runCatching { host.env.guestPath(host.root.absolutePath) }.getOrDefault(""))

    override fun menuItems(): List<String> = listOf("清屏", "清空输入", "重开会话", "发送中断")

    override fun onMenuItem(label: String) {
        // 切根后旧菜单的回调仍可能到达。
        if (lifecycle.closed) return
        when (label) {
            "刷新" -> {
                resync()
            }

            "清屏" -> {
                clearHistory()
                notifyAction("已清屏")
            }

            "清空输入" -> {
                // 不是本地清空：连尚未确认的字符一起，通过同一 FIFO 按码点退格。
                if (queuedLineLength > 0) submitText(BACKSPACE.repeat(queuedLineLength))
            }

            "重开会话" -> {
                val current = lifecycle.current
                if (current != null && (attached != null || statusText == STARTING)) {
                    restartRequest = current
                } else {
                    start(restart = true)
                }
            }

            "发送中断" -> {
                writeRaw("\u0003")
            }
        }
    }

    /** 工作区的「刷新当前标签」只追上已有输出，不启动、重开或清空会话。 */
    private fun resync() {
        attached?.let { drainOutput(it) }
        render()
    }

    // ---------------------------------------------------------------- 界面（Compose）

    @Composable
    override fun Content(backdrop: LayerBackdrop) = TerminalContent()

    @Composable
    @Suppress("FunctionName")
    internal fun TerminalContent() {
        // 工作区底栏在终端页固定为黑色；浅色主题下也用深色表面，强调色仍取当前色板。
        val parent = MaterialTheme.colorScheme
        val colors =
            remember(parent) {
                if (parent.surface.luminance() < 0.5f) parent else darkColorScheme(primary = parent.inversePrimary)
            }
        MaterialTheme(colorScheme = colors) {
            restartRequest?.let { owner ->
                AlertDialog(
                    onDismissRequest = { restartRequest = null },
                    title = { Text("确认重开会话？") },
                    text = { Text("当前进程将被终止，终端输出和未完成的输入将被清空。") },
                    confirmButton = {
                        TextButton(onClick = {
                            if (restartRequest === owner && lifecycle.current === owner) {
                                restartRequest = null
                                start(restart = true)
                            }
                        }) { Text("重开会话") }
                    },
                    dismissButton = {
                        TextButton(onClick = { restartRequest = null }) { Text("取消") }
                    },
                )
            }
            BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
                // 横屏弹出键盘后只留一条可横滑的工具带，不挤掉输出与输入法节点。
                val compact = maxHeight < 224.dp
                val narrowToolbar = maxWidth < 328.dp
                val narrowKeys = maxWidth < 344.dp
                Column(Modifier.fillMaxSize()) {
                    TerminalToolbar(compact, narrowToolbar)
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        Transcript()
                        TerminalInput()
                        FollowOutput(Modifier.align(Alignment.BottomEnd).padding(8.dp))
                    }
                    if (!compact) KeyBar(narrowKeys)
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun TerminalToolbar(
        compact: Boolean,
        narrow: Boolean,
    ) {
        val scheme = MaterialTheme.colorScheme
        val status = statusText
        val scrollable = compact || narrow
        val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
        // 只在用户点粘贴时读取剪贴板。切换、重开或退出会话会丢弃尚未确认的内容。
        var awaitingPaste by remember(status) { mutableStateOf<String?>(null) }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(scheme.surfaceContainerLow)
                    .then(if (scrollable) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                    .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val tint =
                when (status) {
                    ENDED -> scheme.onSurfaceVariant
                    STARTING, null -> scheme.primary
                    else -> scheme.error
                }
            if (status == STARTING) {
                CircularProgressIndicator(Modifier.size(20.dp), color = tint, strokeWidth = 2.dp)
            } else {
                Icon(painterResource(R.drawable.ic_terminal), null, Modifier.size(20.dp), tint = tint)
            }
            Spacer(Modifier.width(8.dp))
            Column(if (scrollable) Modifier.width(100.dp) else Modifier.weight(1f)) {
                Text(sessionLabel, style = MaterialTheme.typography.labelLarge, color = scheme.onSurface, maxLines = 1)
                AnimatedContent(
                    targetState = feedback ?: status ?: "运行中",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    transitionSpec = {
                        (
                            fadeIn(tween(Motion.SETTLE_MS.toInt(), easing = standard)) +
                                slideInVertically(tween(Motion.SETTLE_MS.toInt(), easing = standard)) { it / 4 }
                        ) togetherWith
                            fadeOut(tween(Motion.TAP_MS.toInt()))
                    },
                    label = "terminalStatus",
                ) { text ->
                    Text(text, color = tint, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = { copyTranscript(clipboard) }) {
                Icon(painterResource(R.drawable.ic_terminal_copy), "复制全部输出", tint = scheme.onSurfaceVariant)
            }
            if (status != null && status != STARTING) {
                IconButton(onClick = { onMenuItem("重开会话") }) {
                    Icon(painterResource(R.drawable.ic_refresh), "重开会话", tint = scheme.primary)
                }
            } else {
                IconButton(
                    enabled = status == null,
                    onClick = { readPaste(clipboard) { awaitingPaste = it } },
                ) {
                    Icon(painterResource(R.drawable.ic_terminal_paste), "粘贴")
                }
            }
            IconButton(onClick = { onMenuItem("清屏") }) {
                Icon(painterResource(R.drawable.ic_terminal_clear), "清屏", tint = scheme.onSurfaceVariant)
            }
            IconToggleButton(checked = keyboardShown, onCheckedChange = { toggleKeyboard() }) {
                Icon(painterResource(R.drawable.ic_keyboard), if (keyboardShown) "收起键盘" else "显示键盘")
            }
            if (compact) {
                for (key in firstRow + secondRow) KeyCell(key, Modifier.size(48.dp))
            }
        }
        awaitingPaste?.let { text ->
            AlertDialog(
                onDismissRequest = { awaitingPaste = null },
                title = { Text("确认粘贴到终端？") },
                text = { Text("剪贴板包含换行或控制字符，粘贴后可能立即执行命令。") },
                confirmButton = {
                    TextButton(onClick = {
                        awaitingPaste = null
                        paste(text)
                    }) { Text("继续粘贴") }
                },
                dismissButton = {
                    TextButton(onClick = { awaitingPaste = null }) { Text("取消") }
                },
            )
        }
    }

    private fun notifyAction(text: String) {
        feedback = text
        main.removeCallbacks(dismissFeedback)
        main.postDelayed(dismissFeedback, FEEDBACK_MS)
    }

    private fun copyTranscript(clipboard: ClipboardManager?) {
        val text = bodyText() + transcriptTail()
        if (text.isEmpty()) return notifyAction("暂无输出")
        val copied =
            runCatching {
                val clip = ClipData.newPlainText("终端", text)
                // 命令及输出可能包含凭据，不在系统剪贴板浮层里预览明文。
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                checkNotNull(clipboard).setPrimaryClip(clip)
            }.isSuccess
        notifyAction(if (copied) "已复制输出" else "复制失败")
    }

    private fun readPaste(
        clipboard: ClipboardManager?,
        confirm: (String) -> Unit,
    ) {
        val text =
            runCatching {
                checkNotNull(clipboard)
                    .primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString()
            }.getOrElse { return notifyAction("无法读取剪贴板") }
        when {
            text.isNullOrEmpty() -> notifyAction("剪贴板无文本")

            text.length > TerminalSession.MAX_INPUT_BYTES ||
                text.toByteArray().size > TerminalSession.MAX_INPUT_BYTES -> notifyAction("粘贴内容过长")

            text.any { it.isISOControl() } -> confirm(text)

            else -> paste(text)
        }
    }

    private fun paste(text: String) {
        if (lifecycle.closed || statusText != null) return
        // 工具栏粘贴的是整段原文，不把单字符误当作 CTRL/ALT 组合键。仍走唯一的输入队列。
        consumeModifiers()
        refocusInput()
        val accepted = submitText(text) { notifyAction("已粘贴") }
        notifyAction(if (accepted) "正在粘贴" else "粘贴未发送")
    }

    @Composable
    @Suppress("FunctionName")
    private fun CursorBlinkEffect() {
        val reduced = rememberSystemReducedMotion()
        LaunchedEffect(reduced) {
            cursorOn = true
            if (reduced) return@LaunchedEffect
            while (true) {
                delay(BLINK_MS)
                cursorOn = !cursorOn
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun Transcript() {
        val style =
            MaterialTheme.typography.bodySmall.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                letterSpacing = 0.sp,
            )
        // 轻点切换键盘：不消费按下，长按选择与拖动照常工作。
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                    val moved = (up.position - down.position).getDistance()
                    if (moved < 10.dp.toPx() && up.uptimeMillis - down.uptimeMillis < 300) {
                        up.consume()
                        toggleKeyboard()
                    }
                }
            },
        ) {
            SelectionContainer {
                Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 12.dp, vertical = 10.dp)) {
                    val body = remember(transcriptVersion) { bodyText() }
                    if (body.isNotEmpty()) Text(text = body, style = style)
                    InputLine(style)
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun InputLine(style: TextStyle) {
        // 闪烁只重组尾行。不可写时保留最后的输出和已确认的回显，不显示假提示符。
        if (statusText != null) {
            val tail = remember(transcriptVersion) { transcriptTail() }
            if (tail.isNotEmpty()) Text(tail, style = style)
            return
        }
        CursorBlinkEffect()
        val tail = remember(transcriptVersion, cursorOn) { tailText() }
        Text(text = tail, style = style)
    }

    @Composable
    @Suppress("FunctionName")
    private fun FollowOutput(modifier: Modifier) {
        val threshold = with(LocalDensity.current) { 8.dp.toPx() }
        LaunchedEffect(scroll, threshold) {
            var previous = scroll.value
            // 滚动范围增大既可能来自新输出，也可能是输入法改变了视口；两者都不是用户上翻。
            // 按布局后的范围跟随，不为每一批输出另开延迟滚动，也不抢正在进行的拖动。
            snapshotFlow { Triple(scroll.value, scroll.maxValue, scroll.isScrollInProgress) }
                .collectLatest { (offset, end, moving) ->
                    if (end == Int.MAX_VALUE) return@collectLatest
                    if (end - offset <= threshold) {
                        follow = true
                    } else if (offset < previous) {
                        follow = false
                    }
                    previous = offset
                    if (follow && !moving && offset < end) scroll.scrollTo(end)
                }
        }
        val scope = rememberCoroutineScope()
        AnimatedVisibility(
            visible = !follow,
            modifier = modifier,
            enter = fadeIn(tween(Motion.SETTLE_MS.toInt(), easing = standard)),
            exit = fadeOut(tween(Motion.TAP_MS.toInt())),
        ) {
            FilledTonalButton(onClick = {
                scope.launch {
                    scroll.scrollTo(Int.MAX_VALUE)
                    follow = true
                }
            }) {
                Icon(painterResource(R.drawable.ic_arrow_up), null, Modifier.size(16.dp).rotate(180f))
                Spacer(Modifier.width(6.dp))
                Text("回到底部")
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun KeyBar(narrow: Boolean) {
        // 窄窗也保留 48dp 按键与两排方向键的相对位置，两行一起横滑。
        Column(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .then(if (narrow) Modifier.horizontalScroll(rememberScrollState()).width(344.dp) else Modifier)
                .padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            for (keys in listOf(firstRow, secondRow)) {
                Row(Modifier.fillMaxWidth().height(48.dp)) {
                    keys.forEach { spec -> KeyCell(spec, Modifier.weight(1f).fillMaxHeight()) }
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun KeyCell(
        spec: KeySpec,
        modifier: Modifier,
    ) {
        val scheme = MaterialTheme.colorScheme
        val special = spec.special
        val armed =
            when (special) {
                "ctrl" -> ctrlArmed
                "alt" -> altArmed
                else -> false
            }
        // 仅两个修饰键有持续状态；其余键使用 Material 按压水波纹。
        val background =
            if (special == null) {
                scheme.surfaceContainerHigh
            } else {
                animateColorAsState(
                    targetValue = if (armed) scheme.primary else scheme.surfaceContainerHigh,
                    animationSpec = tween(Motion.SETTLE_MS.toInt(), easing = standard),
                    label = "keyBackground",
                ).value
            }
        val interaction =
            when {
                special != null -> Modifier.toggleable(armed, role = Role.Button) { toggleModifier(special) }
                spec.popup != null -> Modifier.popupKey(spec.bytes, spec.popup)
                else -> Modifier.clickable(role = Role.Button) { sendKey(spec.bytes) }
            }
        Box(
            modifier =
                modifier
                    .clip(RoundedCornerShape(12.dp))
                    .then(interaction)
                    .padding(2.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(background),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = spec.label,
                color = if (armed) scheme.onPrimary else scheme.onSurface,
                style = MaterialTheme.typography.labelMedium,
                fontSize = if (spec.label.length == 1) 18.sp else 12.sp,
                maxLines = 1,
            )
            spec.popup?.let {
                Text(
                    text = it,
                    modifier = Modifier.align(Alignment.TopEnd).padding(end = 6.dp),
                    color = scheme.primary,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }

    /** 保留减号上滑输入竖线的手势，读屏用户可以直接执行第二动作。 */
    @Composable
    private fun Modifier.popupKey(
        bytes: String,
        popup: String,
    ): Modifier {
        var pressed by remember { mutableStateOf(false) }
        val pressedColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
        return this
            .drawWithContent {
                drawContent()
                if (pressed) drawRect(pressedColor)
            }.semantics(mergeDescendants = true) {
                role = Role.Button
                onClick {
                    sendKey(bytes)
                    true
                }
                customActions =
                    listOf(
                        CustomAccessibilityAction("输入 $popup") {
                            sendKey(popup)
                            true
                        },
                    )
            }.pointerInput(bytes, popup) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    pressed = true
                    val up =
                        try {
                            waitForUpOrCancellation()
                        } finally {
                            pressed = false
                        }
                    if (up != null) {
                        sendKey(if (down.position.y - up.position.y > 18.dp.toPx()) popup else bytes)
                        up.consume()
                    }
                }
            }
    }

    @OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
    @Composable
    @Suppress("FunctionName")
    private fun TerminalInput() {
        val focusRequester = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        DisposableEffect(focusRequester, keyboard) {
            requestFocus = {
                runCatching { focusRequester.requestFocus() }
            }
            keyboardController = keyboard
            onDispose {
                requestFocus = {}
                keyboardController = null
            }
        }
        val imeVisible = WindowInsets.isImeVisible
        LaunchedEffect(imeVisible) {
            keyboardShown = imeVisible
        }
        // 输入框是否真正拿到焦点：LocalSoftwareKeyboardController.show() 在节点还没有
        // 输入法焦点时是空操作（OCR medium），旧版 onShown 是直接 showSoftInput。
        var inputFocused by remember { mutableStateOf(false) }
        LaunchedEffect(focusTick) {
            if (focusTick > 0 && !lifecycle.closed) {
                requestFocus()
                // 等焦点落到输入框（onFocusChanged 回调）再弹键盘，打开/切回终端就能直接打字。
                // 加超时兜底：焦点始终落不下来（窗口未聚焦/被别的节点抢走）时不能永远挂起，
                // 否则 keyboardController?.show() 永远到不了，键盘再也弹不出来（OCR medium）。
                withTimeoutOrNull(FOCUS_WAIT_MS) { snapshotFlow { inputFocused }.first { it } }
                withFrameNanos { }
                if (lifecycle.closed) return@LaunchedEffect
                keyboardController?.show()
                keyboardShown = true
            }
        }
        // 1×1 的可见输入框：完全不可见的节点拿不到输入法焦点。
        // 里面始终留一个哨兵空格，输入法插入/删除都能从文本变化里看出来。
        var imeValue by remember { mutableStateOf(imeSentinelValue()) }
        InterceptPlatformTextInput(terminalImeInterceptor) {
            BasicTextField(
                value = imeValue,
                onValueChange = { next ->
                    imeValue =
                        handleTerminalImeEdit(
                            imeValue,
                            next,
                            onBackspace = {
                                typeText(BACKSPACE)
                                consumeModifiers()
                            },
                            onCommit = { inserted -> commitImeText(inserted) },
                        )
                },
                modifier =
                    Modifier
                        .size(1.dp)
                        .focusRequester(focusRequester)
                        .onFocusChanged { inputFocused = it.isFocused }
                        .onPreviewKeyEvent { handleHardwareKey(it.nativeKeyEvent) },
                textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                cursorBrush = SolidColor(Color.Transparent),
                keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.None,
                        autoCorrectEnabled = false,
                    ),
            )
        }
    }

    // ---------------------------------------------------------------- 输入

    /**
     * 点终端区弹出或收起软键盘，按键直接进会话，不再有独立输入框。
     */
    private fun toggleKeyboard() {
        if (keyboardShown) {
            keyboardController?.hide()
            keyboardShown = false
        } else {
            // 输入法节点还没拿到焦点时 show() 是空操作（与本页 onShown 的 OCR medium 同因）：
            // 走 focusTick 流程，等 onFocusChanged 确认焦点落到输入框后再弹键盘；
            // keyboardShown 也等真正 show() 之后再由 LaunchedEffect 置位（OCR low）。
            refocusInput()
            focusTick++
        }
        cursorOn = true
    }

    /**
     * 把焦点还给输入框（就是 [focusRequester] 的 requestFocus）。
     *
     * 点过输出区（它可以拖动选择文本）或键盘收起之后，焦点可能已经跑掉，
     * 下一次点终端区必须先把焦点拉回来，输入法才会重新挂上。
     */
    private fun refocusInput() {
        requestFocus()
    }

    /** 与 [handleHardwareKey] 的按下分支同一判据：这些键才归终端消费。 */
    private fun isHandledHardwareKey(event: KeyEvent): Boolean =
        event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_DEL ||
            event.unicodeChar != 0

    /**
     * 硬件键盘按键：走与旧 InputConnection.sendKeyEvent 同一套语义。
     *
     * 回车提交、退格删除、其余按 unicodeChar 送字符；Ctrl/Alt 只作用一次。
     */
    private fun handleHardwareKey(event: KeyEvent): Boolean {
        // 只吞自己真正处理过的键：BACK 等未处理键必须放行给系统（OCR medium），
        // 否则终端页拿到焦点后返回键被吞掉。抬起事件与按下同判，保持成对。
        if (event.action != KeyEvent.ACTION_DOWN) {
            return event.action == KeyEvent.ACTION_UP && isHandledHardwareKey(event)
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                typeText("\n")
                // 修饰键只作用一次（OCR low #828）：回车也要消费，
                // 否则键位一直亮着，并且会悄悄改掉下一次输入。
                consumeModifiers()
            }

            KeyEvent.KEYCODE_DEL -> {
                typeText(BACKSPACE)
                consumeModifiers()
            }

            else -> {
                val code = event.unicodeChar
                if (code == 0) return false
                val char = code.toChar()
                val ctrl = event.isCtrlPressed || ctrlArmed
                val alt = event.isAltPressed || altArmed
                val mapped = controlCode(char)
                // 未映射的 Ctrl 组合（Ctrl+1 等）不能当控制码直发
                // （OCR r10）：可打印字节进了 shell 却不进回显，
                // 退格 DEL 数量错位。按普通字符走 typeText。
                val realCtrl = ctrl && mapped != char
                var out = if (realCtrl) mapped.toString() else char.toString()
                // ALT 语义是 ESC 前缀，软键盘路径原先完全不看 altArmed（#564）。
                if (alt) out = "\u001b$out"
                if (realCtrl || alt) {
                    // 控制码/ESC 序列直发会话（OCR #821）：typeText 是
                    // 本地回显 API，会把 \u001b 与控制字节追加进 echo，
                    // 转录显示原始转义符且退格 DEL 数量错位。
                    writeRaw(out)
                } else {
                    typeText(out)
                }
                // 点亮一次只作用一次：不复位的话后续每次按键都还是组合键（#564）。
                consumeModifiers()
            }
        }
        return true
    }

    /**
     * IME commitText 路径的修饰键语义（与旧 TerminalInput.commitText 一致）。
     *
     * 单字符在 Ctrl/Alt 武装时转换控制码或前置 ESC 直发；多字符只消费状态后按普通
     * 文本输入，不能把整串当一次组合键。未映射的 Ctrl 组合仍按普通字符走 typeText，
     * 保持本地回显与 shell 的 DEL 数量一致。
     */
    private fun commitImeText(body: String) {
        if (body.isEmpty()) return
        val hadCtrl = ctrlArmed
        val hadAlt = altArmed
        if (hadCtrl || hadAlt) {
            setModifiers(false, false)
            if (body.length == 1) {
                val mapped = if (hadCtrl) controlCode(body[0]) else body[0]
                if (hadAlt || mapped != body[0]) {
                    writeRaw(if (hadAlt) "\u001b$mapped" else mapped.toString())
                    return
                }
            }
        }
        typeText(body)
    }

    /**
     * 消费一次性的修饰键状态。
     *
     * 所有「键已经发出去了」的路径都要调它（OCR low #828）：可打印字符、回车、
     * 退格、输入法提交。漏掉任何一条都会让键位常亮，并悄悄改写下一次输入。
     */
    private fun consumeModifiers() {
        if (!ctrlArmed && !altArmed) return
        setModifiers(false, false)
    }

    private fun toggleModifier(name: String) {
        if (name == "ctrl") ctrlArmed = !ctrlArmed else altArmed = !altArmed
    }

    private fun setModifiers(
        ctrl: Boolean,
        alt: Boolean,
    ) {
        ctrlArmed = ctrl
        altArmed = alt
    }

    /** 附加键发出的内容：单字符在 CTRL 生效时转成控制码，ALT 生效时前置 ESC。 */
    private fun sendKey(bytes: String) {
        // 先把焦点拉回输入视图：功能键按下会移动触摸焦点，焦点一旦离开，
        // 输入法就会跟着走，键盘看起来像被莫名收起。
        refocusInput()
        var out = bytes
        // 只有 Ctrl 真的映射出控制码才算组合键（OCR r1 high）：按控制码生成前的状态
        // 判断，会把 Ctrl+/、Ctrl+1 这类未映射组合也直发，字节进了 shell 却不进本地
        // echo，随后退格因为 echo 为空而删不掉（sendKeyEvent 已按 realCtrl 修正）。
        var ctrlMapped = false
        if (ctrlArmed && out.length == 1) {
            val mapped = controlCode(out[0])
            ctrlMapped = mapped != out[0]
            out = mapped.toString()
        }
        val escPrefix = altArmed
        if (escPrefix) out = "\u001b$out"
        // 无修饰键的可打印字符要走 typeText：直接 writeRaw 时字符进了 shell 却不进本地
        // echo，随后退格因为 echo 为空而不发 DEL，那个字符就删不掉了（#566）。
        if (!ctrlMapped && !escPrefix && out.length == 1 && out[0] >= ' ' && out[0] != '\u007f') {
            typeText(out)
        } else {
            writeRaw(out)
        }
        if (ctrlArmed || altArmed) setModifiers(false, false)
    }

    /** 一次 IME 提交只入队一次。按包含待写入内容的行长判断退格，不能等回显才接收下一个键。 */
    private fun typeText(text: String) {
        submitText(text)
    }

    private fun submitText(
        text: String,
        onConfirmed: (() -> Unit)? = null,
    ): Boolean {
        if (text.length > TerminalSession.MAX_INPUT_BYTES) {
            appendNote("输入过长，这次输入没有发送。")
            return false
        }
        var lineLength = queuedLineLength
        val input =
            buildString(text.length) {
                var i = 0
                while (i < text.length) {
                    val code = text.codePointAt(i)
                    i += Character.charCount(code)
                    when (code) {
                        '\u007f'.code -> {
                            if (lineLength > 0) {
                                append(BACKSPACE)
                                lineLength--
                            }
                        }

                        '\n'.code, '\r'.code -> {
                            append('\n')
                            lineLength = 0
                        }

                        else -> {
                            appendCodePoint(code)
                            if (code >= ' '.code) lineLength++
                            // 即使分批输入也限制单行长度，保证可以整行入队退格。
                            if (lineLength > TerminalSession.MAX_INPUT_BYTES) {
                                appendNote("输入行过长，这次输入没有发送。")
                                return false
                            }
                        }
                    }
                }
            }
        if (input.isEmpty()) return false
        val version = historyVersion
        val accepted =
            writeRaw(input) {
                // 清屏只丢弃旧历史和过期的粘贴提示。未换行的输入仍在 shell 中，必须照常结算。
                val current = version == historyVersion
                confirmInput(input, keepHistory = current)
                if (current) onConfirmed?.invoke()
            }
        if (accepted) queuedLineLength = lineLength
        return accepted
    }

    /** 只有写成功才更新回显和转录（OCR #821），控制字符不进回显，退格按完整码点删除。 */
    private fun confirmInput(
        text: String,
        keepHistory: Boolean,
    ) {
        for (char in text) {
            when (char) {
                '\u007f' -> {
                    if (echo.isNotEmpty()) echo.setLength(Character.offsetByCodePoints(echo, echo.length, -1))
                }

                '\n' -> {
                    if (keepHistory) {
                        lines.append(PROMPT).append(echo).append('\n')
                        bodyDirty = true
                    }
                    echo.setLength(0)
                }

                else -> {
                    if (char >= ' ') echo.append(char)
                }
            }
        }
        cursorOn = true
        render()
    }

    private fun controlCode(char: Char): Char =
        when (char.uppercaseChar()) {
            in 'A'..'Z' -> (char.uppercaseChar().code - 'A'.code + 1).toChar()
            ' ' -> '\u0000'
            else -> char
        }

    // ---------------------------------------------------------------- 会话

    private fun start(restart: Boolean = false) {
        val owner = lifecycle.open(restart) ?: return
        if (restart) {
            attached = null
            pendingWrites = 0
            readerEnded = false
            queuedLineLength = 0
            echo.setLength(0)
            consumeModifiers()
            clearHistory()
        }
        feedback = null
        statusText = STARTING
        host.ensureEnv { ready ->
            if (lifecycle.current !== owner) return@ensureEnv
            if (!ready) {
                statusText = "环境未就绪"
                appendNote("环境未就绪，无法启动会话。")
                return@ensureEnv
            }
            host.background(
                work = {
                    val builder =
                        host.env.builder(
                            listOf("/bin/bash", "--norc", "-i"),
                            mapOf(
                                "TERM" to "dumb",
                                "PS1" to "\\w \\$ ",
                                "NO_COLOR" to "1",
                            ),
                        )
                    builder.redirectErrorStream(true)
                    // 在工作线程就交给 owner；Activity 结束时 background 可能不再投递 then。
                    owner.start { builder.start() }
                },
                then = { if (lifecycle.current === owner) attach(owner) },
                onError = {
                    if (lifecycle.current !== owner) return@background
                    statusText = "会话启动失败"
                    appendNote("会话启动失败。")
                },
            )
        }
    }

    private fun attach(owner: TerminalSession) {
        val shell = owner.process ?: return
        attached = owner
        pendingWrites = 0
        readerEnded = false
        statusText = null
        appendNote("会话已启动：" + host.root.absolutePath)
        primeDirectory()
        thread(name = "coda-terminal-reader", isDaemon = true) {
            readOutput(owner, shell)
            main.post {
                if (attached !== owner || owner.process !== shell) return@post
                readerEnded = true
                drainOutput(owner)
            }
        }
    }

    private fun readOutput(
        owner: TerminalSession,
        shell: Process,
    ) {
        val buffer = CharArray(2048)
        try {
            // OCR low #567：reader 随会话结束关闭，避免每个终端会话漏一个
            // 文件描述符（use 在 EOF/异常/主动关闭时都会释放）。
            InputStreamReader(shell.inputStream, Charsets.UTF_8).use { reader ->
                while (true) {
                    val read = reader.read(buffer)
                    if (read <= 0) break
                    if (owner.process !== shell) break
                    if (owner.bufferOutput(String(buffer, 0, read))) {
                        // 后台标签合批消费，切回时 resync 主动提取，不等延迟任务。
                        main.postDelayed({
                            if (attached === owner && owner.process === shell) drainOutput(owner)
                        }, if (visible) 0L else 250L)
                    }
                }
            }
        } catch (_: IOException) {
            // 主动关闭管道也会让阻塞中的 read 抛异常，和 EOF 一样按会话身份收尾。
        }
    }

    /** 回显或失败提示先于命令输出。等待时沿用会话的有界缓冲，不阻塞 reader。 */
    private fun drainOutput(owner: TerminalSession) {
        if (pendingWrites != 0) return
        val chunk = owner.takeOutput()
        if (chunk.isNotEmpty()) appendChunk(chunk)
        // 自然 EOF 要等最后一次写入结算；重开和关页仍由 lifecycle 立即作废旧回调。
        if (readerEnded) {
            // 没有换行的最后一段输出也要排在结束提示之前，而不是留在尾部。
            if (pending.isNotEmpty()) {
                pending.append('\n')
                commitLines()
            }
            appendNote("会话已结束。")
            feedback = null
            statusText = ENDED
            owner.close()
            attached = null
        }
    }

    private fun primeDirectory() {
        val guest = runCatching { host.env.guestPath(host.root.absolutePath) }.getOrDefault("/")
        writeRaw("cd '" + guest.replace("'", "'\\''") + "'\n")
    }

    private fun clearHistory() {
        follow = true
        historyVersion++
        attached?.discardOutput()
        lines.setLength(0)
        bodyDirty = true
        pending.setLength(0)
        truncatedNoticeShown = false
        render()
    }

    /** 所有输入共用同一个 FIFO。返回是否入队，实际写成功后才在主线程提交回显。 */
    private fun writeRaw(
        text: String,
        onSuccess: (() -> Unit)? = null,
    ): Boolean {
        val owner = attached
        if (owner == null || readerEnded) {
            // 会话没起来或已结束时，输入仍会回显但根本没人收，用户以为命令发出去了（#568）。
            appendNote("会话尚未就绪或已结束，这次输入没有发送。")
            return false
        }
        val accepted =
            owner.enqueue(text) { sent ->
                main.post {
                    if (attached !== owner || owner.process == null) return@post
                    if (sent) {
                        pendingWrites--
                        onSuccess?.invoke()
                    } else {
                        // 写线程失败时一次清空整个 FIFO，不再逐个回调。
                        pendingWrites = 0
                        feedback = null
                        statusText = "写入失败"
                        appendNote("写入失败，已取消排队中的输入，请重开会话。")
                    }
                    drainOutput(owner)
                }
            }
        if (accepted) pendingWrites++ else appendNote("输入过长、队列已满或会话不可写，这次输入没有发送。")
        return accepted
    }

    // ---------------------------------------------------------------- 输出

    private fun appendChunk(chunk: String) {
        // 只对末尾未成行的部分限长。多行短输出即使合批超过 MAX_PENDING 也不能提前丢掉。
        val tail = chunk.lastIndexOf('\n') + 1
        if (tail > 0) {
            pending.append(chunk, 0, tail)
            commitLines()
        }
        pending.append(chunk, tail, chunk.length)
        if (pending.length > MAX_PENDING) {
            // 未换行的输出只保留后缀；截断点不能拆开 UTF-16 代理对。
            var cut = pending.length - MAX_PENDING
            if (pending[cut].isLowSurrogate()) cut++
            pending.delete(0, cut)
            if (!truncatedNoticeShown) {
                lines.append("…（输出过多，已丢弃较早内容）\n")
                truncatedNoticeShown = true
                bodyDirty = true
            }
        }
        schedule()
    }

    /** pending 此时以换行结尾。仅在遇到 shell 启动告警时切段，正常整批只追加一次。 */
    private fun commitLines() {
        val warnings = SHELL_WARNING.matcher(pending)
        var cursor = 0
        while (warnings.find()) {
            if (warnings.start() < cursor) continue
            var start = warnings.start()
            while (start > cursor && pending[start - 1] != '\n') start--
            lines.append(pending, cursor, start)
            cursor = pending.indexOf("\n", warnings.end()) + 1
        }
        lines.append(pending, cursor, pending.length)
        pending.setLength(0)
        bodyDirty = true
        truncatedNoticeShown = false
    }

    /** 上一次「输出过多」提示之后还没有正常行流过，避免重复刷屏。 */
    private var truncatedNoticeShown = false

    private fun appendNote(text: String) {
        lines.append(text).append('\n')
        bodyDirty = true
        schedule()
    }

    private fun schedule() {
        trimHistory()
        if (!visible || refreshScheduled) return
        refreshScheduled = true
        main.postDelayed(refresh, 50)
    }

    /**
     * 已定稿正文的缓存串。
     *
     * render() 原先每次都 lines.toString() 重建最多 120k 字符再 setText，
     * 而 blink 每 530ms 就调一次 render——光标闪烁根本不改正文（#565）。
     * 现在正文只在 lines 真的变化时重建，blink 只改尾部。
     */
    private var bodyCache: String = ""
    private var bodyDirty = true

    /** 内容变了：自增版本号让 Compose 重组；跟随滚动由界面侧负责。 */
    private fun render() {
        trimHistory()
        if (!visible) return
        refreshBodyCache()
        transcriptVersion++
    }

    /** 隐藏的标签也要裁剪模型，但不重建正文快照、不触发重组。 */
    private fun trimHistory() {
        if (lines.length <= MAX_CHARS) return
        var cut = lines.length - MAX_CHARS + 2 // 为省略号和换行留位
        if (lines[cut].isLowSurrogate()) cut++
        lines.replace(0, cut, "…\n")
        bodyDirty = true
    }

    private fun refreshBodyCache() {
        if (bodyDirty) {
            bodyCache = lines.toString()
            bodyDirty = false
        }
    }

    /** 已定稿正文（不含尾部提示行）；按 transcriptVersion 缓存，光标闪烁不重建。 */
    private fun bodyText(): String {
        refreshBodyCache()
        return bodyCache
    }

    private fun transcriptTail(): String =
        buildString {
            append(pending)
            if (echo.isNotEmpty()) append(PROMPT).append(echo)
        }

    private fun tailText(): String =
        buildString {
            append(pending)
            append(PROMPT).append(echo)
            append(if (cursorOn) CURSOR else ' ')
        }

    private class KeySpec(
        val label: String,
        val bytes: String,
        val popup: String? = null,
        val special: String? = null,
    )

    private companion object {
        var lastSessionNumber = 0
        const val STARTING = "正在启动会话"
        const val ENDED = "会话已结束"
        const val FEEDBACK_MS = 2_000L
        val standard = Easing { Motion.standard.getInterpolation(it) }
        const val PROMPT = "\u203a "
        const val CURSOR = "\u2588"
        const val BLINK_MS = 530L
        const val MAX_CHARS = 120_000
        val SHELL_WARNING: Pattern = Pattern.compile("job control|terminal process group|can't access tty|Inappropriate ioctl")

        /** 等输入框拿到焦点的上限（毫秒）：超时后仍尝试弹键盘，不能永远挂起（OCR medium）。 */
        const val FOCUS_WAIT_MS = 500L

        /** 未换行的待显示内容上限：超出就丢弃较早部分，避免无穷增长。 */
        const val MAX_PENDING = 32_768

        /** 退格：终端里就是发送删除字符。 */
        const val BACKSPACE = "\u007f"

        val firstRow =
            listOf(
                KeySpec("ESC", "\u001b"),
                KeySpec("/", "/"),
                KeySpec("-", "-", "|"),
                KeySpec("HOME", "\u001b[H"),
                KeySpec("\u2191", "\u001b[A"),
                KeySpec("END", "\u001b[F"),
                KeySpec("PGUP", "\u001b[5~"),
            )

        val secondRow =
            listOf(
                KeySpec("TAB", "\t"),
                KeySpec("CTRL", "", special = "ctrl"),
                KeySpec("ALT", "", special = "alt"),
                KeySpec("\u2190", "\u001b[D"),
                KeySpec("\u2193", "\u001b[B"),
                KeySpec("\u2192", "\u001b[C"),
                KeySpec("PGDN", "\u001b[6~"),
            )
    }
}

/** IME 隐藏输入框里的哨兵空格（完全不可见节点拿不到输入法焦点，靠它感知插入/删除）。 */
private const val IME_SENTINEL = " "

// 只拦截终端的输入连接，保留 Compose 填入的属性，同时像旧 TerminalInput 一样禁止个性化学习。
@OptIn(ExperimentalComposeUiApi::class)
private val terminalImeInterceptor =
    PlatformTextInputInterceptor { request, session ->
        session.startInputMethod { info ->
            request.createInputConnection(info).also {
                info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            }
        }
    }

/** 每次复位都把光标放在哨兵之后，否则粘贴的内部空格会被当作哨兵。 */
internal fun imeSentinelValue(): TextFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))

/**
 * IME 提交后文本里「真正插入的部分」：哨兵空格还在头部就取其后；否则把旧串从新文本里
 * 字面量移除（实测删除/替换中间字符的输入法会这样回报）。
 *
 * 不能用 `String.replaceFirst(old, "")`：那会把 IME 控制的 `old` 当正则，含 `(` 等
 * 元字符会抛 PatternSyntaxException 崩溃，或误删别处的正则匹配（OCR critical）。
 */
internal fun imeInserted(
    old: String,
    text: String,
): String {
    if (text.startsWith(IME_SENTINEL)) return text.substring(IME_SENTINEL.length)
    val at = if (old.isEmpty()) -1 else text.indexOf(old)
    return if (at >= 0) text.removeRange(at, at + old.length) else text
}

/** 组词中的候选串从未发给终端，提交串比它短并不表示退格。 */
internal fun handleTerminalImeEdit(
    previous: TextFieldValue,
    next: TextFieldValue,
    onBackspace: () -> Unit,
    onCommit: (String) -> Unit,
): TextFieldValue {
    if (next.composition != null) return next
    if (next.text.isEmpty()) {
        onBackspace()
    } else {
        val inserted = imeInserted(previous.text, next.text)
        if (inserted.isNotEmpty()) onCommit(inserted)
    }
    return imeSentinelValue()
}
