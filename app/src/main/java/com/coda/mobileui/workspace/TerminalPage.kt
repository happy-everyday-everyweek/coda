package com.coda.mobileui.workspace

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.InputStreamReader
import java.io.OutputStream
import kotlin.concurrent.thread

/**
 * 终端标签页。
 *
 * 界面按 Termux 的口径组织：黑底浅字、整屏终端区、底部一行附加键区，不自建标题栏。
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

    private val main = Handler(Looper.getMainLooper())
    private val lines = StringBuilder()
    private val pending = StringBuilder()

    /** reader 线程先攒到这里，主线程一次取走：避免每个读块都 post 一个任务。 */
    private val incoming = StringBuilder()
    private val incomingLock = Any()
    private val pumpScheduled =
        java.util.concurrent.atomic
            .AtomicBoolean(false)
    private val echo = StringBuilder()

    // OCR r12：reader 线程要按会话身份决定是否追加缓冲，process 在主线程写、
    // reader 线程读，必须 @Volatile 保证可见。
    @Volatile
    private var process: Process? = null
    private var writer: OutputStream? = null
    private var started = false

    /**
     * 启动代次：start() 与 stop() 都会自增。
     *
     * ensureEnv/background 都是异步的，回调可能晚于 stop() 才回来。发起时记下
     * 代次，回调开头比对，不一致就丢弃，避免页面已关或已换新会话时还去
     * attach 一个没人管的 shell（OCR r1 high）。
     */
    private var generation = 0
    private var refreshScheduled = false

    /** 是否跟随输出滚动到底部；用户往上翻时关掉。 */
    private var follow by mutableStateOf(true)
    private var ctrlArmed by mutableStateOf(false)
    private var altArmed by mutableStateOf(false)
    private var keyboardShown by mutableStateOf(false)
    private var cursorOn by mutableStateOf(true)

    /** 转录（正文 + 尾部）的版本号：逻辑改内容后自增，界面据此重组。 */
    private var transcriptVersion by mutableIntStateOf(0)

    /** 顶部/居中的状态提示；null 表示不显示。 */
    private var statusText by mutableStateOf<String?>("正在启动会话")

    /** 每次需要把焦点还给输入框并弹出键盘时自增。 */
    private var focusTick by mutableIntStateOf(0)

    private val scroll = ScrollState(0)

    /** 由 Composable 注入：请求输入框焦点、控制软键盘。 */
    private var requestFocus: () -> Unit = {}

    /** 由 Composable 注入的软键盘控制器。 */
    private var keyboardController: SoftwareKeyboardController? = null

    override fun onShown() {
        start()
        // 打开终端就直接把焦点与键盘备好，不必先点一下屏幕才开始能打字。
        focusTick++
    }

    override fun onClosed() {
        stop()
    }

    override fun subtitle(): String? = runCatching { host.env.guestPath(host.root.absolutePath) }.getOrNull()

    override fun saveState(): JSONObject =
        JSONObject()
            .put("cwd", runCatching { host.env.guestPath(host.root.absolutePath) }.getOrDefault(""))

    override fun menuItems(): List<String> = listOf("清屏", "重开会话", "发送中断")

    override fun onMenuItem(label: String) {
        when (label) {
            "清屏" -> clear()
            "重开会话", "刷新" -> restart()
            "发送中断" -> writeRaw("\u0003")
        }
    }

    // ---------------------------------------------------------------- 界面（Compose）

    @Composable
    override fun Content(backdrop: LayerBackdrop) = TerminalContent()

    @OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
    @Composable
    @Suppress("FunctionName")
    internal fun TerminalContent() {
        val density = LocalDensity.current
        val focusRequester = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val threshold = with(density) { 8.dp.toPx() }
        SideEffect {
            requestFocus = {
                runCatching { focusRequester.requestFocus() }
            }
            keyboardController = keyboard
        }
        val imeVisible = WindowInsets.isImeVisible
        LaunchedEffect(imeVisible) {
            keyboardShown = imeVisible
        }
        // 光标闪烁：只重拼尾部，不重建整段转录。
        // 不再自增 transcriptVersion：正文只在 render() 里变，闪烁只切 cursorOn（尾部那一个字符）。
        LaunchedEffect(Unit) {
            while (true) {
                delay(BLINK_MS)
                cursorOn = !cursorOn
            }
        }
        // 输入框是否真正拿到焦点：LocalSoftwareKeyboardController.show() 在节点还没有
        // 输入法焦点时是空操作（OCR medium），旧版 onShown 是直接 showSoftInput。
        var inputFocused by remember { mutableStateOf(false) }
        LaunchedEffect(focusTick) {
            if (focusTick > 0) {
                requestFocus()
                // 等焦点落到输入框（onFocusChanged 回调）再弹键盘，打开/切回终端就能直接打字。
                // 加超时兜底：焦点始终落不下来（窗口未聚焦/被别的节点抢走）时不能永远挂起，
                // 否则 keyboardController?.show() 永远到不了，键盘再也弹不出来（OCR medium）。
                withTimeoutOrNull(FOCUS_WAIT_MS) { snapshotFlow { inputFocused }.first { it } }
                withFrameNanos { }
                keyboardController?.show()
                keyboardShown = true
            }
        }
        // 新输出到来且处于跟随状态时滚到底部；先等一帧让新正文完成布局。
        LaunchedEffect(transcriptVersion) {
            if (follow) {
                withFrameNanos { }
                scroll.scrollTo(Int.MAX_VALUE)
            }
        }
        LaunchedEffect(scroll) {
            snapshotFlow { scroll.value to scroll.maxValue }.collect { (value, max) ->
                // 用户往上翻时关掉跟随；回到底部（或内容还不够一屏）时重新打开。
                follow = max == 0 || value >= max - threshold
            }
        }
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color(terminalBackground)),
        ) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            // 轻点切换键盘：不消费按下，长按选择与拖动照常工作。
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val up = waitForUpOrCancellation()
                                    if (up != null) {
                                        val moved = (up.position - down.position).getDistance()
                                        val quick = up.uptimeMillis - down.uptimeMillis < 300
                                        if (moved < 10.dp.toPx() && quick) {
                                            up.consume()
                                            toggleKeyboard()
                                        }
                                    }
                                }
                            },
                ) {
                    // 正文与尾部分开缓存（OCR medium）：正文最多 12 万字，只在 transcriptVersion
                    // 变化（render）时重建；光标闪烁只改尾部那一行，不再每 530ms 拼一次整串。
                    val body = remember(transcriptVersion) { bodyText() }
                    val tail = remember(transcriptVersion, cursorOn) { tailText() }
                    SelectionContainer {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(scroll)
                                    .padding(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 10.dp),
                        ) {
                            Text(
                                text = body,
                                color = Color(terminalForeground),
                                fontSize = 12.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                            Text(
                                text = tail,
                                color = Color(terminalForeground),
                                fontSize = 12.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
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
                                .align(Alignment.TopStart)
                                .focusRequester(focusRequester)
                                .onFocusChanged { inputFocused = it.isFocused }
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    handleHardwareKey(event.nativeKeyEvent)
                                },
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
                val status = statusText
                if (status != null) {
                    Box(
                        modifier =
                            Modifier
                                .align(Alignment.Center)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF141414))
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(text = status, color = Color(terminalMuted), fontSize = 12.5.sp)
                    }
                }
            }
            KeyBar()
        }
    }

    /** 终端区与顶部之间的分隔保持黑底：附加键区两行，与 Termux 默认键位一致。 */
    @Composable
    @Suppress("FunctionName")
    private fun KeyBar() {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(Color(terminalBackground))
                    .padding(start = 4.dp, top = 2.dp, end = 4.dp, bottom = 4.dp),
        ) {
            KeyRow(firstRow)
            KeyRow(secondRow)
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun KeyRow(keys: List<KeySpec>) {
        Row(Modifier.fillMaxWidth().height(34.dp)) {
            keys.forEach { spec ->
                KeyCell(spec, Modifier.weight(1f).fillMaxHeight())
            }
        }
    }

    /** 一个附加键：修饰键切换常亮；普通键轻点发送，按住上滑发送第二功能。 */
    @Composable
    @Suppress("FunctionName")
    private fun KeyCell(
        spec: KeySpec,
        modifier: Modifier = Modifier,
    ) {
        val special = spec.special
        if (special == "ctrl" || special == "alt") {
            val armed = if (special == "ctrl") ctrlArmed else altArmed
            // 文字颜色本身无法做属性动画，用轻微缩放表达状态切换：激活时放大一点，取消时回位。
            val scale by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (armed) 1.08f else 1f,
                animationSpec =
                    androidx.compose.animation.core
                        .tween(Motion.TAP_MS.toInt()),
                label = "modifierScale",
            )
            Box(
                modifier =
                    modifier
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                        }.clickable { toggleModifier(special) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = spec.label,
                    color = if (armed) Color(terminalAccent) else Color(terminalForeground),
                    fontSize = 12.5.sp,
                )
            }
            return
        }
        var pressed by remember { mutableStateOf(false) }
        // 按下即时压暗：功能键区没有背景，只靠颜色变化能立刻确认按到了。
        val alpha by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (pressed) 0.55f else 1f,
            animationSpec =
                androidx.compose.animation.core.tween(
                    if (pressed) Motion.TAP_MS.toInt() else Motion.SETTLE_MS.toInt(),
                ),
            label = "keyAlpha",
        )
        Box(
            modifier =
                modifier
                    .graphicsLayer { this.alpha = alpha }
                    .pointerInput(spec) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            pressed = true
                            val up = waitForUpOrCancellation()
                            pressed = false
                            if (up != null) {
                                val popup = spec.popup
                                // 按住上滑：'-' 的第二功能是 '|'。
                                if (popup != null && down.position.y - up.position.y > 18.dp.toPx()) {
                                    sendKey(popup)
                                } else {
                                    sendKey(spec.bytes)
                                }
                                up.consume()
                            }
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            Text(text = spec.label, color = Color(terminalForeground), fontSize = 12.5.sp)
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
        render()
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
        if (event.action != KeyEvent.ACTION_DOWN) return isHandledHardwareKey(event)
        when (event.keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                submitLine()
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

    /** 键入字符：写进会话，同时在本地回显，没有伪终端时才看得到自己打了什么。 */
    private fun typeText(text: String) {
        for (char in text) {
            when (char) {
                '\u007f' -> {
                    // 送达确认后才缩回显（OCR r10）：写失败时 shell 没收到 DEL，
                    // 本地先删会让回显与行缓冲错位。
                    if (echo.isNotEmpty() && writeRaw("\u007f")) {
                        echo.deleteCharAt(echo.length - 1)
                    }
                }

                '\n', '\r' -> {
                    submitLine()
                }

                else -> {
                    // 送达失败不进回显（OCR #821）：否则转录显示打过的字，
                    // 实际没人收，退格还会按错误的长度发 DEL。
                    // 控制字符只送会话、不进回显（OCR r1 high）：typeText 是本地回显
                    // API，把 TAB/ESC 追进 echo 后，退格 DEL 数量与转录就对不上。
                    if (writeRaw(char.toString()) && char >= ' ') echo.append(char)
                }
            }
        }
        cursorOn = true
        render()
    }

    private fun submitLine() {
        val command = echo.toString()
        // 先确认能送达再提交转录（OCR #821）：writer 为 null 时旧实现
        // 已把 PROMPT+echo 写进 lines 并清空 echo，幻影命令行留在转录里，
        // 用户输入不可恢复也无法重试。
        if (!writeRaw("\n")) {
            // 保留 echo 原样，用户可继续编辑或重发。
            return
        }
        lines.append(PROMPT).append(command).append('\n')
        bodyDirty = true
        echo.setLength(0)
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

    private fun start() {
        if (started) return
        started = true
        statusText = "正在启动会话"
        // 记下本次启动的代次（OCR r1 high）：stop() 自增后，这里迟到的回调
        // 一律作废，不会在页面已关或已重启后仍去 attach 旧会话。
        val token = ++generation
        host.ensureEnv { ready ->
            if (token != generation) return@ensureEnv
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
                    builder.start()
                },
                then = { session ->
                    if (token != generation) {
                        // 页面已关/已重启：这个会话没人要了，收掉它（OCR r1 high）。
                        runCatching { session.destroy() }
                        return@background
                    }
                    attach(session, token)
                },
                onError = {
                    if (token != generation) return@background
                    statusText = "会话启动失败"
                    appendNote("会话启动失败。")
                },
            )
        }
    }

    private fun attach(
        session: Process,
        token: Int,
    ) {
        // 回调到达时页面已关或已重开（OCR r1 high）：不能再挂会话，否则会把
        // 新会话当成 stale 销毁。这次起出来的进程没人要，直接收掉。
        if (token != generation) {
            runCatching { session.destroy() }
            return
        }
        // 上一个会话如果还没退干净，先把它的引用换下来并收尾，避免重启时泄漏。
        val stale = process
        if (stale != null && stale !== session) {
            process = null
            runCatching { stale.destroy() }
        }
        process = session
        writer = session.outputStream
        statusText = null
        appendNote("会话已启动：" + host.root.absolutePath)
        primeDirectory()
        thread(name = "coda-terminal-reader", isDaemon = true) {
            val buffer = CharArray(2048)
            try {
                // OCR low #567：reader 随会话结束关闭，避免每个终端会话漏一个
                // 文件描述符（use 在 EOF/异常/主动关闭时都会释放）。
                InputStreamReader(session.inputStream, Charsets.UTF_8).use { reader ->
                    while (true) {
                        val read = reader.read(buffer)
                        if (read <= 0) break
                        val chunk = String(buffer, 0, read)
                        // OCR r12：stop()/attach() 换会话后，旧 reader 已读到的块
                        // 仍可能迟到——共享缓冲被它污染后，新会话的 pump（守卫通过）
                        // 会把旧输出渲染进新终端。追加前核对会话身份，不是当前
                        // 会话就丢弃并退出读循环。
                        if (process !== session) break
                        // 背压：只标记一次「待取」，主线程取走之前不再重复排队；
                        // 否则 cat 大文件或 yes 时会把主线程消息队列堆满。
                        synchronized(incomingLock) {
                            if (process !== session) break
                            incoming.append(chunk)
                            // 缓冲限长（OCR #821）：主线程忙时 yes/大 cat 会把
                            // StringBuilder 灌到几 MB。丢最旧内容，保最新输出。
                            if (incoming.length > MAX_PENDING * 2) {
                                var cut = incoming.length - MAX_PENDING * 2
                                // 不切代理对（OCR r10）：截断点落在高代理后会让
                                // 保留区以孤儿低代理开头，emoji/CJK 扩展渲染损坏。
                                if (cut > 0 && cut < incoming.length && Character.isHighSurrogate(incoming[cut - 1])) cut++
                                incoming.delete(0, cut)
                            }
                        }
                        if (pumpScheduled.compareAndSet(false, true)) {
                            val mySession = session
                            main.post {
                                pumpScheduled.set(false)
                                // 守卫必须在排空之前（OCR r10 high）：旧 reader 的
                                // 迟到 pump 若先 drain 再判会话，会把新会话刚缓冲的
                                // 首批输出吞掉。不是自己的会话就一个字节都不动。
                                if (process !== mySession) return@post
                                val text =
                                    synchronized(incomingLock) {
                                        val buffered = incoming.toString()
                                        incoming.setLength(0)
                                        buffered
                                    }
                                if (text.isNotEmpty()) appendChunk(text)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            main.post {
                // restart() 会先建立新会话；旧 reader 的 EOF 回调如果无条件清空
                // process/writer，会把刚启动的新会话引用抹掉。只处理自己那一个。
                if (process !== session) return@post
                appendNote("会话已结束。")
                statusText = "会话已结束"
                process = null
                writer = null
            }
        }
    }

    private fun primeDirectory() {
        val guest = runCatching { host.env.guestPath(host.root.absolutePath) }.getOrDefault("/")
        writeRaw("cd '" + guest.replace("'", "'\\''") + "'\n")
    }

    private fun stop() {
        started = false
        // 递增启动代次（OCR r1 high）：在途的 ensureEnv/background 回调据此作废，
        // 页面关闭或重开会话后不会再 attach 一个没人管的 shell。
        generation++
        // 先作废旧会话身份，再在同一把锁里清空缓冲（OCR r1 high）：顺序反了时，
        // 已通过外层身份检查的 reader 会抢在清空与置 null 之间拿到锁，把迟到块
        // 留在 incoming 里，被新会话的 pump 渲染出来。
        // 先取出引用再置 null：顺序反了（先置 null 再读）会让 destroy 永远走不到。
        val alive = process
        process = null
        writer = null
        synchronized(incomingLock) { incoming.setLength(0) }
        // 复位调度旗标（OCR r10 high）：旧 pump 还占着 true 时，新 reader 的
        // compareAndSet 会失败，新会话的首批输出永远没人排泵。
        pumpScheduled.set(false)
        if (alive == null) return
        // 关流 + destroy + destroyForcibly：bash 卡在读写上时，单靠 destroy 不一定
        // 能让它退出，留着会一直占着一个进程和一条 pipe。
        runCatching { alive.outputStream.close() }
        runCatching { alive.inputStream.close() }
        runCatching { alive.errorStream?.close() }
        runCatching { alive.destroy() }
        if (runCatching { alive.isAlive }.getOrDefault(false)) {
            runCatching { alive.destroyForcibly() }
        }
    }

    private fun restart() {
        stop()
        clear()
        start()
    }

    private fun clear() {
        lines.setLength(0)
        bodyDirty = true
        pending.setLength(0)
        echo.setLength(0)
        render()
    }

    /** 写入会话；返回是否真正送达（OCR #821）：调用方据此决定要不要提交回显。 */
    private fun writeRaw(text: String): Boolean {
        val stream = writer
        if (stream == null) {
            // 会话没起来或已结束时，输入仍会回显但根本没人收，用户以为命令发出去了（#568）。
            appendNote("会话尚未就绪或已结束，这次输入没有发送。")
            return false
        }
        return try {
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.flush()
            true
        } catch (_: Throwable) {
            appendNote("写入失败，会话可能已经结束。")
            false
        }
    }

    // ---------------------------------------------------------------- 输出

    private fun appendChunk(chunk: String) {
        pending.append(chunk)
        // 一直不出现换行（例如二进制输出）时 pending 会无限长，先截断再继续。
        if (pending.length > MAX_PENDING) {
            var cut = pending.length - MAX_PENDING
            // 不切代理对（OCR r1）：截断点落在高代理后会让保留区以孤儿低代理开头，
            // 与 reader 侧清 incoming 时的截断口径保持一致。
            if (cut > 0 && cut < pending.length && Character.isHighSurrogate(pending[cut - 1])) cut++
            pending.delete(0, cut)
            // 提示只加一次（OCR low #828）：二进制输出每泵一次都会超限，逐次追加会把
            // 转录刷满同一句话。等有正常行流过（消费到换行）再允许下一次提示。
            if (!truncatedNoticeShown) {
                lines.append("…（输出过多，已丢弃较早内容）\n")
                truncatedNoticeShown = true
                bodyDirty = true
            }
        }
        var index = pending.indexOf("\n")
        while (index >= 0) {
            val lineText = pending.substring(0, index)
            pending.delete(0, index + 1)
            if (!noise(lineText)) {
                lines.append(lineText).append('\n')
                bodyDirty = true
            }
            truncatedNoticeShown = false
            index = pending.indexOf("\n")
        }
        schedule()
    }

    /** 上一次「输出过多」提示之后还没有正常行流过，避免重复刷屏。 */
    private var truncatedNoticeShown = false

    private fun appendNote(text: String) {
        lines.append(text).append('\n')
        bodyDirty = true
        schedule()
    }

    /** 无伪终端时 shell 会打出的启动告警，不展示。 */
    private fun noise(lineText: String): Boolean {
        val text = lineText.trim()
        if (text.isEmpty()) return false
        return text.contains("job control") ||
            text.contains("terminal process group") ||
            text.contains("can't access tty") ||
            text.contains("Inappropriate ioctl")
    }

    private fun schedule() {
        if (refreshScheduled) return
        refreshScheduled = true
        main.postDelayed({
            refreshScheduled = false
            render()
        }, 50)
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
        refreshBodyCache()
        transcriptVersion++
    }

    /**
     * 按需重建正文缓存。
     *
     * blink 也会走到这里（OCR low #828）：appendChunk 刚定稿的行
     * 只置脏不重建，若这 50ms 窗口里正好有一次闪烁，尾部会配上一份过期的正文，
     * 新定稿的行在下一帧前看起来像是丢了，MAX_CHARS 的裁剪也会被跳过。
     */
    private fun refreshBodyCache() {
        if (lines.length > MAX_CHARS) {
            lines.delete(0, lines.length - MAX_CHARS)
            lines.insert(0, "…\n")
            bodyDirty = true
        }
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

    private val terminalBackground = 0xFF000000.toInt()
    private val terminalForeground = 0xFFE0E0E0.toInt()
    private val terminalMuted = 0xFF7A7A7A.toInt()
    private val terminalAccent = 0xFF8AB4F8.toInt()

    private companion object {
        const val PROMPT = "\u203a "
        const val CURSOR = "\u2588"
        const val BLINK_MS = 530L
        const val MAX_CHARS = 120_000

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
