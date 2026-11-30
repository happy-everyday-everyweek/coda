package com.coda.mobileui.workspace

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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

    private lateinit var content: LinearLayout
    private lateinit var transcript: TextView
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var input: TerminalInput

    private val main = Handler(Looper.getMainLooper())
    private val lines = StringBuilder()
    private val pending = StringBuilder()

    /** reader 线程先攒到这里，主线程一次取走：避免每个读块都 post 一个任务。 */
    private val incoming = StringBuilder()
    private val incomingLock = Any()
    private val pumpScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val echo = StringBuilder()
    private val modifierKeys = mutableListOf<Pair<TextView, String>>()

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
    private var follow = true
    private var ctrlArmed = false
    private var altArmed = false
    private var keyboardShown = false
    private var cursorOn = true
    private var keyDownY = 0f
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownAt = 0L

    private val blink =
        object : Runnable {
            override fun run() {
                cursorOn = !cursorOn
                // 闪烁只改尾行，不重建 120k 字符的正文（#565）。
                renderTail()
                main.postDelayed(this, BLINK_MS)
            }
        }

    override fun build(): View {
        content =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(terminalBackground)
            }
        content.addView(terminalArea(), LinearLayout.LayoutParams(MATCH, 0, 1f))
        content.addView(keyArea())
        content.viewTreeObserver.addOnGlobalLayoutListener { syncBottomInset() }
        syncBottomInset()
        return content
    }

    /** 底部操作栏是浮层，这里留出它的高度，附加键区才不会被压住。 */
    private fun syncBottomInset() {
        if (!::content.isInitialized) return
        val padding = host.bottomBarHeight()
        if (content.paddingBottom != padding) content.setPadding(0, 0, 0, padding)
    }

    override fun onShown() {
        syncBottomInset()
        start()
        // 打开终端就直接把焦点与键盘备好，不必先点一下屏幕才开始能打字。
        input.post {
            refocusInput()
            val manager = host.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            manager?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
        main.removeCallbacks(blink)
        main.post(blink)
    }

    override fun onHidden() {
        main.removeCallbacks(blink)
    }

    override fun onClosed() {
        main.removeCallbacks(blink)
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

    // ---------------------------------------------------------------- 视图

    private fun terminalArea(): View {
        transcript =
            TextView(host).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(terminalForeground)
                setBackgroundColor(terminalBackground)
                setTextIsSelectable(true)
                // 只保留长按选择，不让它在触摸模式下拿焦点：否则手指一按输出区就把输入法
                // 拽到自己身上，隐藏的输入视图再也收不到字符。
                isFocusableInTouchMode = false
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            touchDownX = event.x
                            touchDownY = event.y
                            touchDownAt = SystemClock.uptimeMillis()
                            false
                        }

                        MotionEvent.ACTION_UP -> {
                            val moved = kotlin.math.abs(event.x - touchDownX) + kotlin.math.abs(event.y - touchDownY)
                            val quick = SystemClock.uptimeMillis() - touchDownAt < 300
                            val tap = moved < dp(10f).toFloat() && quick
                            if (tap) toggleKeyboard()
                            // 轻点必须消费掉：这个输出区是可选中文本，按下时它会把焦点抢过去，
                            // 若把抬手继续交给它，输入法就会绑在输出区上，键盘输入再也进不了会话。
                            tap
                        }

                        else -> {
                            false
                        }
                    }
                }
            }
        scroll =
            ScrollView(host).apply {
                isFillViewport = true
                setBackgroundColor(terminalBackground)
                addView(transcript, ViewGroup.LayoutParams(MATCH, WRAP))
                setOnScrollChangeListener { _, _, _, _, _ -> follow = atBottom() }
            }
        input =
            TerminalInput(host).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                    keyboardShown = insets.isVisible(WindowInsetsCompat.Type.ime())
                    insets
                }
            }
        status =
            label("正在启动会话", 12.5f, terminalMuted).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
                background = pill(0xFF141414.toInt())
            }
        val area = FrameLayout(host)
        area.setBackgroundColor(terminalBackground)
        area.addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
        area.addView(input, FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START))
        area.addView(status, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        return area
    }

    /** Termux 的默认键位：上一行功能键，下一行修饰键与方向键。 */
    private fun keyArea(): View {
        val bar =
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(terminalBackground)
                setPadding(dp(4f), dp(2f), dp(4f), dp(4f))
            }
        bar.addView(keyRow(firstRow))
        bar.addView(keyRow(secondRow))
        return bar
    }

    private fun keyRow(keys: List<KeySpec>): View {
        val row = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
        for (spec in keys) {
            row.addView(keyCell(spec), LinearLayout.LayoutParams(0, dp(34f), 1f))
        }
        return row
    }

    private fun keyCell(spec: KeySpec): TextView {
        val cell =
            TextView(host).apply {
                text = spec.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(terminalForeground)
                gravity = Gravity.CENTER
                isClickable = true
            }
        when (spec.special) {
            "ctrl" -> {
                modifierKeys += cell to "ctrl"
                cell.setOnClickListener { toggleModifier("ctrl") }
            }

            "alt" -> {
                modifierKeys += cell to "alt"
                cell.setOnClickListener { toggleModifier("alt") }
            }

            else -> {
                cell.setOnTouchListener { view, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            keyDownY = event.y
                            // 按下即时压暗：功能键区没有背景，只靠颜色变化能立刻确认按到了。
                            view.animate().cancel()
                            view
                                .animate()
                                .alpha(0.55f)
                                .setDuration(Motion.TAP_MS)
                                .setInterpolator(Motion.standard)
                                .start()
                            false
                        }

                        MotionEvent.ACTION_UP -> {
                            view
                                .animate()
                                .alpha(1f)
                                .setDuration(Motion.SETTLE_MS)
                                .setInterpolator(Motion.settle)
                                .start()
                            view.performClick()
                            val popup = spec.popup
                            if (popup != null && keyDownY - event.y > dp(18f).toFloat()) sendKey(popup) else sendKey(spec.bytes)
                            true
                        }

                        MotionEvent.ACTION_CANCEL -> {
                            view
                                .animate()
                                .alpha(1f)
                                .setDuration(Motion.SETTLE_MS)
                                .setInterpolator(Motion.settle)
                                .start()
                            false
                        }

                        else -> {
                            false
                        }
                    }
                }
            }
        }
        return cell
    }

    private fun paintModifiers() {
        for ((cell, name) in modifierKeys) {
            val armed = if (name == "ctrl") ctrlArmed else altArmed
            cell.setTextColor(if (armed) terminalAccent else terminalForeground)
            // 文字颜色本身无法做属性动画，用轻微缩放表达状态切换：激活时放大一点，取消时回位。
            cell.animate().cancel()
            cell
                .animate()
                .scaleX(if (armed) 1.08f else 1f)
                .scaleY(if (armed) 1.08f else 1f)
                .setDuration(Motion.TAP_MS)
                .setInterpolator(Motion.standard)
                .start()
        }
    }

    private fun toggleModifier(name: String) {
        if (name == "ctrl") ctrlArmed = !ctrlArmed else altArmed = !altArmed
        paintModifiers()
    }

    private fun setModifiers(
        ctrl: Boolean,
        alt: Boolean,
    ) {
        ctrlArmed = ctrl
        altArmed = alt
        paintModifiers()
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

    // ---------------------------------------------------------------- 输入

    /**
     * 点终端区弹出或收起软键盘，按键直接进会话，不再有独立输入框。
     *
     * 输入视图留在 1×1 的可见位置（不能是 GONE）：完全不可见的视图拿不到输入法焦点。
     */
    private fun toggleKeyboard() {
        val manager = host.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (keyboardShown) {
            manager.hideSoftInputFromWindow(input.windowToken, 0)
            keyboardShown = false
        } else {
            refocusInput()
            manager.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            keyboardShown = true
        }
        cursorOn = true
        render()
    }

    /**
     * 把焦点还给输入视图。点过输出区（它可以拖动选择文本）或键盘收起之后，
     * 焦点可能已经跑掉，下一次点终端区必须先把焦点拉回来，输入法才会重新挂上。
     */
    private fun refocusInput() {
        if (!input.hasFocus()) input.requestFocus()
    }

    /** 终端区的 IME 目标：把键盘输入按字节送进 shell。 */
    private inner class TerminalInput(
        context: Context,
    ) : View(context) {
        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            // 不能声明 TYPE_NULL：那在多数输入法里等于"这里不接收文本"，键盘会切成无输入
            // 状态并且不再回调 commitText，于是敲什么都不会有反应。这里按普通多行文本声
            // 明，同时关掉联想，避免候选词与自动更正来抢输入。
            //
            // 也绝不能用任何 VARIATION_PASSWORD 变体（包括 VISIBLE_PASSWORD）：输入法看
            // 到 PASSWORD 就切到密码键盘——空格式键盘、禁用剪贴板、回车键变成"完成"，
            // 而终端需要的是完整的符号键盘与真正的换行。改用默认变体，隐私需求靠
            // imeOptions 的 NO_PERSONALIZED_LEARNING 满足。
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_ENTER_ACTION or
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            outAttrs.initialCapsMode = 0
            return object : BaseInputConnection(this@TerminalInput, false) {
                override fun commitText(
                    text: CharSequence?,
                    newCursorPosition: Int,
                ): Boolean {
                    val body = text?.toString().orEmpty()
                    if (body.isEmpty()) return true
                    // 输入法提交同样要消费修饰键（OCR low #828）：单字符按当前组合键
                    // 转换后直发，多字符只清状态，不能把整串当一次组合键输入。
                    val hadCtrl = ctrlArmed
                    val hadAlt = altArmed
                    if (hadCtrl || hadAlt) {
                        setModifiers(false, false)
                        if (body.length == 1) {
                            val mapped = if (hadCtrl) controlCode(body[0]) else body[0]
                            // 未映射的 Ctrl 组合按普通字符走 typeText（OCR r1 high）：
                            // 直发会绕过本地回显，退格 DEL 与转录对不上。
                            if (hadAlt || mapped != body[0]) {
                                val out = if (hadAlt) "\u001b$mapped" else mapped.toString()
                                writeRaw(out)
                                return true
                            }
                        }
                    }
                    typeText(body)
                    return true
                }

                override fun setComposingText(
                    text: CharSequence?,
                    newCursorPosition: Int,
                ): Boolean {
                    // 输入法的候选串只是中间态，这里不做处理，等它 commit 时统一送进会话。
                    return true
                }

                override fun finishComposingText(): Boolean = true

                override fun deleteSurroundingText(
                    beforeLength: Int,
                    afterLength: Int,
                ): Boolean {
                    repeat(beforeLength) { typeText(BACKSPACE) }
                    consumeModifiers()
                    return true
                }

                override fun deleteSurroundingTextInCodePoints(
                    beforeLength: Int,
                    afterLength: Int,
                ): Boolean {
                    repeat(beforeLength) { typeText(BACKSPACE) }
                    return true
                }

                override fun sendKeyEvent(event: KeyEvent): Boolean {
                    if (event.action != KeyEvent.ACTION_DOWN) return true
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
                            if (code != 0) {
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
                    }
                    return true
                }
            }
        }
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
        status.text = "正在启动会话"
        status.visibility = View.VISIBLE
        // 记下本次启动的代次（OCR r1 high）：stop() 自增后，这里迟到的回调
        // 一律作废，不会在页面已关或已重启后仍去 attach 旧会话。
        val token = ++generation
        host.ensureEnv { ready ->
            if (token != generation) return@ensureEnv
            if (!ready) {
                status.text = "环境未就绪"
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
                    status.text = "会话启动失败"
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
        status.visibility = View.GONE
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
                            val text = synchronized(incomingLock) {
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
                status.text = "会话已结束"
                status.visibility = View.VISIBLE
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

    private fun atBottom(): Boolean {
        val child = scroll.getChildAt(0) ?: return true
        return scroll.scrollY + scroll.height >= child.height - dp(8f)
    }

    /**
     * 已定稿正文的缓存串。
     *
     * render() 原先每次都 lines.toString() 重建最多 120k 字符再 setText，
     * 而 blink 每 530ms 就调一次 render——光标闪烁根本不改正文（#565）。
     * 现在正文只在 lines 真的变化时重建，blink 走 renderTail 只拼尾部。
     */
    private var bodyCache: String = ""
    private var bodyDirty = true

    private fun render() {
        if (!::transcript.isInitialized) return
        refreshBodyCache()
        transcript.text = bodyCache + tailText()
        if (follow) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /**
     * 按需重建正文缓存。
     *
     * blink 走 [renderTail] 时也必须调用它（OCR low #828）：appendChunk 刚定稿的行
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

    /** 只重拼提示行与光标；blink 用这条路径，不触碰正文。 */
    private fun renderTail() {
        if (!::transcript.isInitialized) return
        // 正文脏时必须先重建，否则尾部配的是过期正文。
        refreshBodyCache()
        transcript.text = bodyCache + tailText()
    }

    private fun tailText(): String =
        buildString {
            append(pending)
            append(PROMPT).append(echo)
            append(if (cursorOn) CURSOR else ' ')
        }

    private fun pill(fill: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(8f).toFloat()
            setColor(fill)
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
