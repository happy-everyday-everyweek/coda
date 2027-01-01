package com.coda.mobileui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.BackupRollback
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.BrowserControl
import com.coda.mobileui.core.GitWorkspace
import com.coda.mobileui.core.OAuthLogin
import com.coda.mobileui.core.SendModes
import com.coda.mobileui.core.SilentUpdater
import com.coda.mobileui.core.StreamProjection
import com.coda.mobileui.core.TempWorkspace
import com.coda.mobileui.core.UpdateChecker
import com.coda.mobileui.core.UpdateInstaller
import com.coda.mobileui.core.WebUiHost
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZModelOption
import com.coda.mobileui.core.ZParse
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.core.ZSlashCommand
import com.coda.mobileui.core.ZWorkflowKit
import com.coda.mobileui.core.ZWorkflowLive
import com.coda.mobileui.core.ZWorkflowPhase
import com.coda.mobileui.core.ZWorkflowRun
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.DownloadProgress
import com.coda.mobileui.ui.MainCodeBlock
import com.coda.mobileui.ui.MainCreateWorkspaceEditor
import com.coda.mobileui.ui.MainPage
import com.coda.mobileui.ui.MainScreen
import com.coda.mobileui.ui.MainSectionLabel
import com.coda.mobileui.ui.MainSendAction
import com.coda.mobileui.ui.MainSendIntent
import com.coda.mobileui.ui.MainSheetAction
import com.coda.mobileui.ui.MainSheetRevision
import com.coda.mobileui.ui.MainSheetText
import com.coda.mobileui.ui.MainSheetTextField
import com.coda.mobileui.ui.MainSnack
import com.coda.mobileui.ui.MainSubagentConversation
import com.coda.mobileui.ui.MainUiState
import com.coda.mobileui.ui.MainWorkflowSheetContent
import com.coda.mobileui.ui.MainWorkflowStatus
import com.coda.mobileui.ui.MainWorkflowTimeline
import com.coda.mobileui.ui.ProgressLog
import com.coda.mobileui.ui.ProgressLogState
import com.coda.mobileui.ui.SendModeView
import com.coda.mobileui.ui.SendRuntime
import com.coda.mobileui.ui.StrengthSliderView
import com.coda.mobileui.workspace.DirectoryPicker
import com.coda.mobileui.workspace.WorkspaceActivity
import com.coda.mobileui.workspace.WorkspaceGestureAction
import com.coda.mobileui.workspace.WorkspaceGesturePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** 只向重建用的 Bundle 写入有界草稿（约 64 KiB），截断时不能切开代理对。 */
internal const val MAX_MAIN_INPUT_DRAFT_CHARS = 32_000

internal fun boundedMainInputDraft(value: String?): String {
    val text = value.orEmpty()
    if (text.length <= MAX_MAIN_INPUT_DRAFT_CHARS) return text
    val end = if (text[MAX_MAIN_INPUT_DRAFT_CHARS - 1].isHighSurrogate()) MAX_MAIN_INPUT_DRAFT_CHARS - 1 else MAX_MAIN_INPUT_DRAFT_CHARS
    return text.substring(0, end)
}

/** 会话状态：Working 用灰、待您操作（含错误）用黄、已完成未读用绿、已读则整行不显示。 */
enum class ConvStatus { WORKING, WAITING, DONE_UNREAD, NONE }

/** 关联 PR 的状态。 */
enum class PrState { OPEN, CLOSED, MERGED }

/** 工具调用状态。 */
enum class ToolState { RUNNING, DONE, FAILED }

/**
 * 一次工具调用。工具集合按 zCode 内核惯用的通用集（Bash / Read / Write / Edit /
 * Glob / Grep / Task / TodoWrite / WebFetch 等）；内核目前是预编译库，拿到正式清单后可整体替换。
 */
data class ToolCall(
    val name: String,
    val summary: String,
    val state: ToolState = ToolState.DONE,
    val result: String? = null,
)

/** 变更摘要里的一个文件。 */
data class ChangedFile(
    val name: String,
    val added: Int,
    val removed: Int,
)

/** 一段改动结束后给出的变更摘要卡片（参考 T3 Code 桌面端）。 */
data class ChangeSummary(
    val title: String,
    val files: List<ChangedFile>,
)

/** 会话里的一条消息（可以携带工具调用记录与变更摘要）。 */
data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    val tools: List<ToolCall> = emptyList(),
    val changes: ChangeSummary? = null,
)

/** 抽屉里的历史会话：每条会话持有自己的消息、工具调用、模型与强度（为接后端预留）。 */
data class DrawerConversation(
    val id: String,
    val title: String,
    val status: ConvStatus,
    val branch: String,
    val addedChars: Int = 0,
    val removedChars: Int = 0,
    val prNumber: Int? = null,
    val prState: PrState = PrState.OPEN,
    val model: String = "GLM-4.6",
    val strength: Int = 1,
    val messages: List<ChatMessage> = emptyList(),
)

/** 变更摘要里用的字符数缩写（10 以下保留一位小数，整数去掉小数位）。 */
fun formatCharCount(value: Int): String =
    when {
        value < 1_000 -> {
            value.toString()
        }

        value < 1_000_000 -> {
            val k = value / 1000.0
            (if (k < 10) trimCount(k) else Math.round(k).toString()) + "k"
        }

        else -> {
            val m = value / 1_000_000.0
            (if (m < 10) trimCount(m) else Math.round(m).toString()) + "m"
        }
    }

/** 10 以下保留一位小数，整数则去掉小数位（与 T3 Code 桌面端的紧凑写法一致）。 */
fun trimCount(value: Double): String =
    if (value == value.toLong().toDouble()) {
        value.toLong().toString()
    } else {
        String.format(java.util.Locale.US, "%.1f", value)
    }

class MainActivity : BaseActivity() {
    companion object {
        /** 索引写盘的去抖窗口：流式期间合并成一次写入。 */
        private const val INDEX_DEBOUNCE_MS = 800L

        /** 去抖最大延迟：持续流式时最老条目超过它就立即落盘（OCR #822）。 */
        private const val INDEX_MAX_DELAY_MS = 4_000L

        /**
         * 从设置页返回主界面时需要在主界面展开抽屉（#599）。
         *
         * 之前是公开可写的 var，任何地方都能置 true 且没有时效：
         * 如果消费方那次 onResume 没跑到，标记会一直留着，
         * 之后一次无关的 resume 会莫名其妙把抽屉弹开。
         * 现在只能通过 [requestOpenDrawer] 登记，并带上登记时刻。
         */
        private var pendingOpenDrawerAt = 0L

        /** 登记一次「下次回到主界面时展开抽屉」。 */
        @JvmStatic
        fun requestOpenDrawer() {
            pendingOpenDrawerAt = android.os.SystemClock.elapsedRealtime()
        }

        /**
         * 一次性消费：读走即清零，且超过时限的请求作废。
         *
         * 时限存在的意义是：设置页可能根本没走到主界面的 onResume
         * （被别的宿主启动、进程复用等），那种情况下这个意图已经过期。
         */
        @JvmStatic
        fun consumeOpenDrawerRequest(): Boolean {
            val at = pendingOpenDrawerAt
            pendingOpenDrawerAt = 0L
            if (at == 0L) return false
            return android.os.SystemClock.elapsedRealtime() - at <= DRAWER_REQUEST_TTL_MS
        }

        /** 抽屉请求的有效期：正常返回远小于这个值。 */
        private const val DRAWER_REQUEST_TTL_MS = 10_000L

        private const val KEY_SHOWING_SETTINGS = "showing_settings"
        private const val KEY_SHOWING_BOT = "showing_bot"
        private const val KEY_SHOWING_SEARCH = "showing_search"
        private const val KEY_CONVERSATION_ID = "conversation_id"
        private const val KEY_COMPOSER_DRAFT = "composer_draft"

        /** 全屏抽屉点会话或新对话时：先快速收回半屏（这一段时长），再收起抽屉。 */
        private const val COLLAPSE_DURATION = 130L
    }

    /** 主界面的 Compose 状态（页面/输入/抽屉/面板/提示…）。 */
    private val composer by viewModels<ComposerState>()
    internal val ui by lazy { MainUiState(composer) }

    /** 真实运行时控制器（核心进程 + 协议）。 */
    internal val zc by lazy { ZController.get(this) }

    /** 会话状态监听器（随 Activity 生命周期注册/移除）。 */
    private var zListener: ZController.Listener? = null

    /** 尚未收到半屏关闭回调的工作流监听器，销毁时必须从进程级控制器摘除。 */
    private val workflowWatchers = mutableSetOf<ZController.WorkflowWatcher>()

    /** 只读当前租约的完整缓冲；重建和监听空窗都不会重置或重复追加前缀。 */
    private val detachedStream = StreamProjection()
    internal val liveText get() = (zc.liveStream ?: detachedStream).text
    internal val liveReasoning get() = (zc.liveStream ?: detachedStream).reasoning

    /** 思考开始时间：messageId → 首个思考增量到达的毫秒时间戳。 */
    internal val reasoningStart = HashMap<String, Long>()

    /** 思考结束时间：messageId → 完成态首次渲染的毫秒时间戳。 */
    internal val reasoningDone = HashMap<String, Long>()

    /** 最近一次发送消息的时刻（思考/生成计时从这一刻起算）。 */
    private var lastSendAt = 0L

    /** 附件选择器（SAF 多选，任意类型）。 */
    private val attachPicker =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .OpenMultipleDocuments(),
        ) { uris -> onDocumentsPicked(uris) }

    /** UI 线程 Handler（流式刷新节流、提示自动消失用）。 */
    internal val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 内核当前挂起的权限请求对应的工具名。 */
    private var pendingPermissionName: String? = null

    /** 模型名（模型态下显示在胶囊里）。与工作区状态互不干扰，各记一份。 */
    internal var modelPillLabel: String = ""

    /**
     * 新会话要用的工作区路径；null 表示还没选。
     *
     * 只作用于「新建会话」那一刻：已有会话的工作区是内核绑定的，
     * 这个选择器不应去改变它。
     */
    private var composerWorkspace: String?
        get() = ui.composerWorkspace
        set(value) {
            ui.composerWorkspace = value
        }

    /** 历史会话（静态演示）：覆盖 Working、待您操作、已完成未读、已读完成四种状态与三种 PR 状态。 */
    private val conversations =
        listOf(
            DrawerConversation(
                id = "conv-1",
                title = "修复深色模式下的对比度问题",
                status = ConvStatus.WORKING,
                branch = "fix/dark-contrast",
                addedChars = 1200,
                removedChars = 400,
                prNumber = 41,
                prState = PrState.OPEN,
                model = "GLM-4.6-Air",
                strength = 3,
                messages =
                    listOf(
                        ChatMessage(true, "深色模式下几个次要文字太灰了，帮我统一一下对比度。"),
                        ChatMessage(
                            false,
                            "已调整次要文字与分割线的透明度，主要改了 12 处：",
                            tools =
                                listOf(
                                    ToolCall("Grep", "colorOnSurfaceVariant · 12 处"),
                                    ToolCall("Edit", "res/values/colors.xml", ToolState.RUNNING),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-2",
                title = "给设置页加搜索框",
                status = ConvStatus.WAITING,
                branch = "feat/settings-search",
                addedChars = 800,
                removedChars = 120,
                prNumber = 39,
                prState = PrState.OPEN,
                model = "GLM-4.6",
                strength = 2,
                messages =
                    listOf(
                        ChatMessage(true, "设置项太多了，加一个搜索框吧。"),
                        ChatMessage(
                            false,
                            "设置页顶部已加搜索框，想先确认两个问题：",
                            tools =
                                listOf(
                                    ToolCall("Read", "SettingsData.kt"),
                                    ToolCall("AskUserQuestion", "搜索框放顶部还是底部？", ToolState.RUNNING),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-3",
                title = "优化抽屉里的会话列表",
                status = ConvStatus.DONE_UNREAD,
                branch = "feat/drawer-sessions",
                addedChars = 600,
                removedChars = 200,
                prNumber = 38,
                prState = PrState.OPEN,
                model = "GLM-4.6",
                strength = 2,
                messages =
                    listOf(
                        ChatMessage(true, "抽屉列表每行加上状态和 PR 标记。"),
                        ChatMessage(
                            false,
                            "抽屉会话行已补上运行/待操作/已完成状态，以及关联 PR 编号。",
                            tools =
                                listOf(
                                    ToolCall("Read", "MainActivity.kt"),
                                    ToolCall("Edit", "MainActivity.kt"),
                                    ToolCall("Bash", "./gradlew assembleDebug", ToolState.DONE, "BUILD SUCCESSFUL"),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-4",
                title = "整理工具调用卡片的视觉",
                status = ConvStatus.NONE,
                branch = "chore/tool-card",
                addedChars = 300,
                removedChars = 90,
                model = "GLM-4.6",
                strength = 1,
                messages =
                    listOf(
                        ChatMessage(true, "把工具调用的接入方式写成文档。"),
                        ChatMessage(
                            false,
                            "初稿已生成，含清单与调用示例。",
                            tools =
                                listOf(
                                    ToolCall("Write", "docs/mcp-tools.md"),
                                    ToolCall("WebSearch", "zcode 工具清单 · 官方文档"),
                                    ToolCall("TodoWrite", "4 项任务"),
                                    ToolCall("Skill", "tools-md · 生成文档骨架"),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-5",
                title = "优化启动速度的性能分析",
                status = ConvStatus.WAITING,
                branch = "perf/startup",
                prNumber = 42,
                prState = PrState.MERGED,
                model = "GLM-4.6-Air",
                strength = 1,
                messages =
                    listOf(
                        ChatMessage(true, "启动慢，帮我定位耗时点。"),
                        ChatMessage(
                            false,
                            "主线程里有两处重活，需要你决定优先级。",
                            tools =
                                listOf(
                                    ToolCall("Bash", "perfetto 抓取启动 trace", ToolState.DONE, "trace-01.pb"),
                                    ToolCall("Grep", "SharedPreferences · 主线程"),
                                    ToolCall("AskUserQuestion", "先修哪一处？", ToolState.RUNNING),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-6",
                title = "排查构建失败的原因",
                status = ConvStatus.NONE,
                branch = "chore/deps",
                prNumber = 7,
                prState = PrState.CLOSED,
                model = "GLM-4.6",
                strength = 2,
                messages =
                    listOf(
                        ChatMessage(true, "构建挂了，看下是什么原因。"),
                        ChatMessage(
                            false,
                            "依赖版本冲突，锁到统一版本即可。",
                            tools =
                                listOf(
                                    ToolCall("Bash", "./gradlew assembleDebug", ToolState.FAILED, "Unresolved reference"),
                                    ToolCall("Edit", "gradle/libs.versions.toml"),
                                ),
                        ),
                    ),
            ),
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 要先恢复目标和草稿，再注册会话监听、分派聊天/设置等页面。
        restoreComposer(savedInstanceState?.getBundle(KEY_COMPOSER_DRAFT))
        composer.sendFailure.observe(this) { message ->
            if (message != null) {
                composer.sendFailure.value = null
                snack(message)
            }
        }
        setupEdgeToEdge()
        setCodaContent { backdrop ->
            // 子控件的 DOWN / 滚动消费优先，宿主只在起始边缘保留候选，不抢占触摸。
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
                        if (down.isConsumed) childClaimedTouch()
                        while (edgeGesture != null && !edgeExclusive) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            if (event.changes.any { it.isConsumed }) childClaimedTouch()
                            if (event.changes.none { it.pressed }) break
                        }
                    }
                },
            ) {
                MainScreen(host = this@MainActivity, state = ui, backdrop = backdrop)
            }
        }
        ui.inputRenderEnabled = SettingsStore.get(this).inputMarkdownPreview
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (ui.page != MainPage.CHAT) {
                        closeCurrentPage()
                        return
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            },
        )
        // 初始态：新会话且未选工作区时胶囊是「模型名」，否则也是模型名，等会话恢复后再刷新
        syncHeaderPill()
        // 有 Shizuku 就顺手把自己这份无障碍服务打开；没有就安静跳过。
        // 匿名监听器会一直持有已销毁的 Activity：每次重建都新增一个（#680）。
        // 持引用并在 onDestroy 摘掉。
        val listener =
            object : rikka.shizuku.Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(
                    requestCode: Int,
                    grantResult: Int,
                ) {
                    if (com.coda.mobileui.core.ShizukuShell
                            .handlePermissionResult(requestCode, intArrayOf(grantResult))
                    ) {
                        enableOwnAccessibilityViaShizuku()
                    }
                }
            }
        shizukuPermissionListener = listener
        runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(listener) }
        ensureShizukuAccessibility()
        // OAuth 供应商落库时若网关还没注册模型，清单会是空的；启动后补一次对账，
        // 顺手纠正历史上被「串网关」写进来的别家模型。
        // 共享有界池（#9）：裸 Thread 无界创建，冷启动路径统一走 Bg。
        Bg.run {
            runCatching {
                val (endpointChanged, gatewayDown) = OAuthLogin.reconcileStoredGateways(applicationContext) ?: return@runCatching
                if (gatewayDown) {
                    runOnUiThread { snack("OAuth 网关未能启动，请检查运行日志，或重新进入一次授权页") }
                }
                if (endpointChanged) {
                    // 冷启动时内核还没起来，它接下来自然会读新配置；这时再 restartCore
                    // 会与首页的首次 ensureStarted 抢时序，可能出现「重启请求先到、
                    // 首次启动后到」，反而让新地址没生效。
                    val controller =
                        com.coda.mobileui.core.ZController
                            .get(this)
                    if (controller.runtime.isRunning) {
                        runOnUiThread {
                            controller.restartCore { ok, msg ->
                                if (!ok) {
                                    AppLog.w("Coda", "OAuth 网关地址更新后重启内核失败：$msg")
                                }
                            }
                        }
                    }
                }
            }
        }
        updateSendAvailability()
        // 键盘升降改变了输入区边界。已经开始的手势不能随之改派。
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val visible =
                insets.isVisible(
                    WindowInsetsCompat.Type
                        .ime(),
                )
            val bottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            if (visible != imeVisible || bottom != imeBottom) {
                imeVisible = visible
                imeBottom = bottom
                cancelEdgeGesture()
            }
            insets
        }
        attachZController()
        requestStoragePermissionIfNeeded()
        // 打开后自动聚焦输入框并唤起键盘（双重保险：部分系统首帧会吞掉第一次请求）。
        // 输入区由 Compose 负责聚焦与唤起，这里只需要软键盘模式。
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        checkUpdateOnLaunch()
    }

    /**
     * 启动时静默检查更新，发现新版本就在后台把包下好。
     *
     * 【为什么改成「先下再问」】原来是查到新版本就弹卡片问「要不要下」。
     * 但用户刚打开应用，多数时候正急着用，弹窗只会被点「以后再说」，
     * 于是这个版本永远不会装。改成先在后台下好，等他愿意装的时候
     * 只差一次点击——下载那几分钟（几十 MB）被藏在后台了。
     *
     * 全程不打扰：查询失败、下载失败都只落日志，不弹任何东西。
     * 延迟 3 秒是让首屏先稳定下来（内核启动、会话恢复都在抢 IO），
     * 别和「首启解包 200MB」那种重活撞在一起。
     *
     * 每次启动都查，不做「每天只查一次」的节流：当前渠道的清单是静态文件，
     * 一次查询只有一个很小的 GET，代价远低于让用户错过一个修复版本。
     */
    private fun checkUpdateOnLaunch() {
        uiHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            Bg.run {
                // SilentUpdater 自己保证「同一进程只跑一次」，并负责异常与
                // 架构判断；这里只关心「下好了就提示安装」。
                SilentUpdater.checkAndFetch(this@MainActivity) { r, _ ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        showUpdatePrompt(r)
                    }
                }
            }
        }, 3_000)
    }

    /**
     * 提示有新版本。
     *
     * 走到这里时包通常已经下好了（SilentUpdater 在后台下的），
     * 所以按钮直接是「立即安装」。万一没下好（弱网失败、或用户点了设置里的检查），
     * 就退回「下载并安装」——两种情况共用一个函数，靠 [SilentUpdater.readyFor] 区分。
     */
    private fun showUpdatePrompt(r: UpdateChecker.Result) {
        val sizeMb = if (r.apkSize > 0) "%.1f MB".format(r.apkSize / 1024.0 / 1024.0) else "未知大小"
        val ready = SilentUpdater.readyFor(r)
        val sheet =
            ComposeCodaSheet(this)
                .title(if (ready != null) "新版本已就绪" else "发现新版本")
                .subtitle("${UpdateChecker.channelLabel} · ${r.versionName} · $sizeMb")

        // 先设按钮再 refresh：页脚只在 show/refresh 时构建。
        if (ready != null) {
            sheet.bindReadyInstall(this, ready, { MainSheetText(it) }) { result ->
                navigate { bindInstallResult(result) { MainSheetText(it) } }
            }
        } else {
            sheet.primaryAction("下载并安装") { startUpdate(r, it) }
        }
        sheet.secondaryAction("以后再说") { it.dismiss() }
        sheet.content {
            if (ready != null) {
                MainSheetText("更新包已在后台下载完成并通过校验，点「立即安装」即可。")
            }
            if (UpdateChecker.channel == "dev") {
                // dev 包由仓库内公开口令的密钥签名，签名本身不构成防线，必须让用户知道。
                MainSheetText(getString(R.string.dev_signature_warning))
            }
            if (r.notes.isNotBlank()) {
                MainSheetText(r.notes.replace("\r", "").take(400))
            }
        }
        sheet.show()
    }

    /** 在途更新下载的取消句柄（#776）：onDestroy 与卡片 dismiss 都会触发。 */
    private var updateDownloadCancel: com.coda.mobileui.core.Downloader.Cancel? = null

    /** 下载并安装更新。下载走 AssetFetcher，带镜像测速与哈希校验。 */
    private fun startUpdate(
        r: UpdateChecker.Result,
        sheet: ComposeCodaSheet,
    ) {
        val activity = this
        // 取消接线（#776）：关掉卡片或销毁 Activity 都要停掉镜像循环，
        // 否则用户退出后几十 MB 的下载还在后台继续跑。
        // 防连点：上一轮下载还在（或卡片还在换页过渡中）时不重入——否则第二次
        // 会取消第一次下载再开一轮，用户看到的进度页会错乱（#1097，OCR medium）。
        if (updateDownloadCancel != null) {
            snack("已有下载在进行")
            return
        }
        val cancel =
            com.coda.mobileui.core.Downloader
                .Cancel()
        updateDownloadCancel = cancel
        sheet.onDismiss {
            cancel.cancel()
            if (updateDownloadCancel === cancel) updateDownloadCancel = null
        }
        // 进度行原地更新：下载回调几百次，每次追加会把前面步骤挤掉。
        val log = ProgressLogState()
        // 面板先建好再换页：先把「开始下载」写进去，换页只是把这块已经写好一行的
        // 面板挂上去，早期回调不会丢（#1097）。
        log.append("开始下载 ${r.versionName}", emphasis = true)
        // 提示页 → 进度页换的是整页（标题、按钮都要变），走 navigate 才有过渡（#1097）。
        sheet.navigate {
            title("正在下载更新")
            subtitle(r.versionName)
            // 取消入口：点它就走 dismiss，onDismiss 里已接好 cancel。
            secondaryAction("取消") { it.dismiss() }
            content {
                ProgressLog(
                    log,
                    androidx.compose.ui.Modifier
                        .fillMaxWidth(),
                )
            }
        }
        Bg.run {
            // 一个进度行一个 tracker：换行（换源/重试/新阶段）即新建，乱序旧帧丢弃（#1096）。
            var progress: DownloadProgress.ProgressLine? = null
            val apk =
                UpdateInstaller.download(
                    activity,
                    r,
                    cancel = cancel,
                    onProgress = { done, total ->
                        runOnUiThread {
                            if (updateDownloadCancel !== cancel || !sheet.canReceiveResults) return@runOnUiThread
                            val tracker = progress
                            if (tracker != null) {
                                // 已有行：乱序旧帧丢弃，不倒退；总量未知不写百分比（#1096）。
                                val text = tracker.render(done, total) ?: return@runOnUiThread
                                log.updateLastLine(text)
                            } else {
                                // 新的一行（换源/重试/新阶段）：新阶段=新行，天然是新的一轮。
                                val fresh = DownloadProgress.ProgressLine()
                                progress = fresh
                                // 新实例首帧必可渲染（#1096）：start 直接返回文本并记下基线。
                                log.append(fresh.start(done, total))
                            }
                        }
                    },
                    onLog = { msg ->
                        runOnUiThread {
                            if (updateDownloadCancel !== cancel || !sheet.canReceiveResults) return@runOnUiThread
                            // 行失效时 tracker 一起清掉：tracker 的生命周期恰等于这一行。
                            progress = null
                            log.append(msg)
                        }
                    },
                )
            runOnUiThread {
                // 校验也可能耗时；保留本次请求的身份，直到安装器回调或卡片关闭。
                if (updateDownloadCancel !== cancel || cancel.isCancelled || !sheet.canReceiveResults) return@runOnUiThread
                if (apk == null) {
                    updateDownloadCancel = null
                    log.finish()
                    log.append("下载失败：可稍后重试，或到 Release 页面手动下载。", emphasis = true)
                    return@runOnUiThread
                }
                log.append("正在校验更新包签名…")
                UpdateInstaller.install(
                    activity,
                    apk,
                    isCurrent = { updateDownloadCancel === cancel && !cancel.isCancelled && sheet.canReceiveResults },
                ) { result ->
                    updateDownloadCancel = null
                    log.finish()
                    log.append(result.message, emphasis = true)
                    if (result == UpdateInstaller.InstallResult.PAUSED) {
                        sheet.bindReadyInstall(activity, apk, { MainSheetText(it) }) { retry ->
                            navigate { bindInstallResult(retry) { MainSheetText(it) } }
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 抽屉/页面/会话状态

    /** 当前停留在会话搜索页（与设置页、Bot 页一样只占用内容区）。 */
    private var searchState: SessionSearchState? = null

    private var shizukuPermissionListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null

    internal fun restoreComposer(saved: Bundle?) {
        // 进程重建时核心可能尚未启动。只为有归属的草稿补开会话，绝不重开新对话的来源会话。
        composer.restore(saved, zc.currentSessionId)
        syncComposerWorkspace()
        if (ui.input.isNotEmpty()) ui.inputSelectionEndTick++
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle(KEY_COMPOSER_DRAFT, ui.composerDraft.save())
        outState.putBoolean(KEY_SHOWING_SETTINGS, ui.page == MainPage.SETTINGS)
        outState.putBoolean(KEY_SHOWING_BOT, ui.page == MainPage.BOT)
        outState.putBoolean(KEY_SHOWING_SEARCH, ui.page == MainPage.SEARCH)
        outState.putString(KEY_CONVERSATION_ID, ui.demoConversation?.id)
    }

    /** 小窗/全屏切换会重建界面，这里把停留在哪一页恢复回去。 */
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // 三个内容页与设置页一样会被重建：只恢复会话会让 Bot/搜索页直接消失。
        if (savedInstanceState.getBoolean(KEY_SHOWING_BOT, false)) {
            showBotPage()
            return
        }
        if (savedInstanceState.getBoolean(KEY_SHOWING_SEARCH, false)) {
            showSearchPage()
            return
        }
        if (savedInstanceState.getBoolean(KEY_SHOWING_SETTINGS, false)) {
            openSettingsPage()
            return
        }
        savedInstanceState.getString(KEY_CONVERSATION_ID)?.let { id ->
            val known = conversations.firstOrNull { it.id == id }
            if (known != null) {
                showConversation(known)
            } else {
                // 抽屉里的会话列表来自内核快照，重建时可能还没到：记下来等状态刷新再补，
                // 不要拿演示数据去顶替，也不要静默什么都不做。
                composer.pendingRestoreId = id
                restorePendingSession()
            }
        }
    }

    // ------------------------------------------------------------ 发送 / 附件

    /** 默认发送模式（设置页可改；0=Yolo，1=Build，2=Chat）。 */
    internal fun defaultSendModeIndex(): Int = SettingsStore.get(this).defaultSendMode.coerceIn(0, SendModeView.MODES.size - 1)

    /** 输入框文本变化：同步状态并刷新手势拦截。 */
    internal fun onInputChange(text: String) {
        ui.input = text
        cancelEdgeGesture()
    }

    internal fun onInputFocusChanged(focused: Boolean) {
        if (ui.inputFocused != focused) cancelEdgeGesture()
        ui.inputFocused = focused
    }

    /** 斜杠命令选中：记入最近使用并把命令填进输入框。 */
    internal fun insertSlashCommand(name: String) {
        SettingsStore.get(this).addSlashRecent(name)
        ui.input = "/$name "
        ui.inputSelectionEndTick++
        runCatching { ui.inputFocus.requestFocus() }
        cancelEdgeGesture()
    }

    /** 选择附件（SAF 多选，任意类型）。 */
    internal fun attachFiles() {
        val draft = ui.composerDraft
        if (!ui.canAttachFiles) return
        composer.pickerOwner = draft
        draft.awaitingPicker = true
        try {
            attachPicker.launch(arrayOf("*/*"))
        } catch (e: android.content.ActivityNotFoundException) {
            composer.pickerOwner = null
            draft.awaitingPicker = false
            snack("无法打开文件选择器")
        }
    }

    internal fun onDocumentsPicked(uris: List<android.net.Uri>?) {
        // 只有发起选择的草稿带着标记。结果跨重建仍然有效，切走后则丢弃。
        val owner = composer.pickerOwner ?: return
        composer.pickerOwner = null
        if (ui.composerDraft !== owner) {
            owner.awaitingPicker = false
            return
        }
        owner.beginImports(uris?.size ?: 0)
        uris?.forEach { importAttachment(it) }
    }

    /** 移除待发送附件。 */
    internal fun removeAttachment(att: ComposerDraft.Attachment) {
        ui.composerDraft.attachments -= att
    }

    internal fun sendMessage(mode: String) = sendMessage(ui.sendIntent(mode))

    /** 与按钮共用一次判定；即使控制器刚刷新、界面还没重组也不能改派动作。 */
    internal fun sendMessage(intent: MainSendIntent) {
        updateSendAvailability()
        if (!ui.canPerform(intent)) return
        if (intent.action == MainSendAction.Stop) {
            zc.stop { ok, msg ->
                if (!ok && ui.composerDraft === intent.draft) snack("停止失败: $msg")
            }
            return
        }
        val text = intent.draft.text.trim()
        val protocolMode = SendModes.toProtocol(intent.mode)
        // 新会话不再强制先选工作区（#1098）：没选就落到临时工作区
        // `Coda/Workspace/tmp/{时间戳-UUID}`，显式选择仍然优先。
        val request = if (pendingNewSession) zc.prepareNewSession(protocolMode) else null
        val submission = ui.composerDraft.beginSend(text, request) ?: return
        zc.setDefaultMode(protocolMode)
        hideSettingsPage()
        if (request == null) {
            confirmAndSend(submission, protocolMode)
            return
        }
        // 建目录要落盘（mkdirs + 可写探测），放在主线程会在点发送这一帧卡住；
        // 目录建不出来时必须说清楚，否则会话建不起来，用户只看到「新建会话失败」。
        val explicit = composerWorkspace
        val accepted = Bg.tryRun {
            try {
                Workspaces.requireRecovered(applicationContext)
            } catch (e: Exception) {
                runOnUiThread { startNewSession(submission, TempWorkspace.Outcome(null, e.message)) }
                return@tryRun
            }
            // 显式目录不依赖默认根；默认根的解析、迁移与可写复核也必须在后台。
            val root = explicit?.takeIf { it.isNotBlank() }?.let { File(it) } ?: Workspaces.root(applicationContext)
            val outcome =
                TempWorkspace.shared.resolve(
                    explicit = explicit,
                    root = root,
                    now = System.currentTimeMillis(),
                )
            runOnUiThread {
                startNewSession(
                    submission = submission,
                    outcome = outcome,
                )
            }
        }
        if (!accepted && ui.composerDraft.finish(submission, false)) {
            snack("发送失败：后台队列繁忙，请重试")
        }
    }

    /**
     * 用刚准备好的工作区新建会话，建好后再把消息发出去（#1098）。
     *
     * 这里不再重判 `pendingNewSession`：目录已经按「新建会话」
     * 建出来了，中途会话状态变化（恢复、重连）不能把它丢下换成别的会话——
     * 那既让消息落到别处，也在 tmp 里留一个没人用的空壳。
     */
    private fun startNewSession(
        submission: ComposerDraft.Submission,
        outcome: TempWorkspace.Outcome,
    ) {
        val dir = outcome.dir
        // 准备目录期间草稿可能已切走：没有发出 create，也要释放本次预留。
        if (!ui.composerDraft.owns(submission)) {
            finishWorkspaceReservation(outcome, created = false)
            return
        }
        if (dir == null) {
            composer.fail(submission, outcome.error ?: "无法准备会话工作区")
            return
        }
        val request = requireNotNull(submission.newSession)
        zc.newSession(dir.absolutePath, request) { ok, msg ->
            // 订阅失败或已切走不等于创建失败，已经绑定到会话的工作区不可丢弃。
            finishWorkspaceReservation(outcome, request.created)
            if (!ui.composerDraft.owns(submission)) return@newSession
            if (ok) {
                selectComposerSession(requireNotNull(request.sessionId))
                ui.composerDraft.workspace = dir.absolutePath
                confirmAndSend(submission, request.mode)
            } else {
                composer.fail(submission, "新建会话失败: $msg")
            }
        }
    }

    private fun finishWorkspaceReservation(
        outcome: TempWorkspace.Outcome,
        created: Boolean,
    ) {
        Bg.run {
            // 只读缓存和启动中的空列表都不能证明旧目录已无人使用。
            val paths = if (zc.sessionsFresh && !zc.cacheOnly) zc.sessionSnapshot().mapNotNull { it.workspacePath } else null
            TempWorkspace.shared.finish(outcome, created, paths)
        }
    }

    /** session/send 没有模式字段。包括首条消息在内，只在目标会话已打开并确认模式后发送。 */
    private fun confirmAndSend(submission: ComposerDraft.Submission, protocolMode: String) {
        val state = composer
        val sid = requireNotNull(submission.sessionId)
        zc.setMode(sid, protocolMode) { revision, msg ->
            if (!state.current.value.owns(submission)) return@setMode
            if (revision == null) {
                state.fail(submission, "切换发送模式失败，消息未发送: $msg")
                return@setMode
            }
            val owner = zc.liveStream
            val lastUserId = zc.messages.lastOrNull { it.role == "user" }?.id
            if (!isDestroyed && !isFinishing) lastSendAt = System.currentTimeMillis()
            zc.send(submission.text, submission.files, expectedSessionId = sid, expectedRevision = revision) { ok, error ->
                if (!ok) {
                    state.fail(submission, "发送失败: $error")
                } else if (state.current.value.finish(submission, true) && !isDestroyed && !isFinishing) {
                    if (owner != null && owner === zc.liveStream && submission.text.substringBefore(' ') != "/compact") {
                        pendingScroll = SentRow(owner, lastUserId)
                        scrollToSentRow()
                    }
                    updateSendAvailability()
                }
            }
        }
    }

    /** 附件导入：复制到应用缓存目录（内核进程可直接读取 localPath），加入待发送列表。 */
    private fun importAttachment(uri: android.net.Uri) {
        val owner = ui.composerDraft
        val accepted =
            Bg.tryRun {
                try {
                    var name = "attachment"
                    var declaredSize = -1L
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val hi = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (hi >= 0) name = c.getString(hi) ?: name
                            val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                            if (si >= 0) declaredSize = c.getLong(si)
                        }
                    }
                    val mime = contentResolver.getType(uri) ?: guessMime(name)
                    val dir = File(cacheDir, "attach").apply { mkdirs() }
                    val safe = name.replace(Regex("[^\\w.\\-\\u4e00-\\u9fa5]"), "_").take(60)
                    val id = UUID.randomUUID().toString()
                    val dest = File(dir, "${id}_$safe")
                    contentResolver.openInputStream(uri)?.use { input ->
                        dest.outputStream().use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("无法读取所选文件")
                    val size = if (declaredSize > 0) declaredSize else dest.length()
                    runOnUiThread {
                        owner.finishImport()
                        if (owner !== ui.composerDraft) {
                            Bg.run { dest.delete() }
                            return@runOnUiThread
                        }
                        owner.attachments += ComposerDraft.Attachment(id, dest.absolutePath, name, mime, size)
                    }
                } catch (e: Throwable) {
                    runOnUiThread {
                        owner.finishImport()
                        if (owner === ui.composerDraft) snack("添加附件失败: ${e.message}")
                    }
                }
            }
        if (!accepted) {
            owner.finishImport()
            snack("添加附件失败：后台队列繁忙，请重试")
        }
    }

    /** 附件 MIME 兜底（按扩展名）。 */
    private fun guessMime(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "md" -> "text/markdown"
            else -> "application/octet-stream"
        }

    /** 人类可读的文件大小。 */
    internal fun fmtSize(bytes: Long): String =
        when {
            bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
            bytes >= 1024 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }

    /** 图片预览：全屏黑底、点按关闭；数据来源同缩略图。 */
    internal fun openImagePreview(f: com.coda.mobileui.core.ZPart.FilePart) {
        ui.previewImage = f
    }

    /** 关闭图片预览。 */
    internal fun closeImagePreview() {
        ui.previewImage = null
    }

    /** 按目标像素采样解码本地文件（防大图 OOM）。 */
    internal fun decodeSampledFile(
        path: String,
        targetPx: Int,
    ): android.graphics.Bitmap? =
        try {
            val bounds =
                android.graphics.BitmapFactory
                    .Options()
                    .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            // 任一边超阈值就继续降采样：用 && 要求两边都超，超宽/超高图会近乎全尺寸解码（#676）。
            while (bounds.outWidth / sample > targetPx * 2 || bounds.outHeight / sample > targetPx * 2) {
                sample *= 2
            }
            android.graphics.BitmapFactory.decodeFile(
                path,
                android.graphics.BitmapFactory
                    .Options()
                    .apply { inSampleSize = sample },
            )
        } catch (_: Throwable) {
            null
        }

    /** 按目标像素采样解码字节数组（防大图 OOM）。 */
    internal fun decodeSampledBytes(
        bytes: ByteArray,
        targetPx: Int,
    ): android.graphics.Bitmap? =
        try {
            val bounds =
                android.graphics.BitmapFactory
                    .Options()
                    .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            // 任一边超阈值就继续降采样：用 && 要求两边都超，超宽/超高图会近乎全尺寸解码（#676）。
            while (bounds.outWidth / sample > targetPx * 2 || bounds.outHeight / sample > targetPx * 2) {
                sample *= 2
            }
            android.graphics.BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                android.graphics.BitmapFactory
                    .Options()
                    .apply { inSampleSize = sample },
            )
        } catch (_: Throwable) {
            null
        }

    // ------------------------------------------------------------ 生命周期

    override fun onPause() {
        workspaceLaunch?.cancel()
        cancelEdgeGesture()
        // OCR r12：计数必须与 onResume 成对——onStop 可能在从未 onResume 的实例上
        // 触发（onStart 后即被遮挡 / API 28+ onCreate 里 finish），在 onStop 减计数
        // 会把别的仍在 resumed 的实例误判成后台。onPause 与 onResume 严格配对，
        // 且配置变更时旧实例 onPause 必先于新实例 onResume，无迟到覆盖窗口。
        com.coda.mobileui.core.AutomationScheduler
            .hostPaused()
        super.onPause()
    }

    override fun onDestroy() {
        finishEdgeGesture()
        // 旋转等销毁路径可能没有先调用半屏的 dismiss()。
        workflowWatchers.forEach { zc.removeWorkflowWatcher(it) }
        workflowWatchers.clear()
        // 在途更新下载随 Activity 终止（#776）。
        updateDownloadCancel?.cancel()
        updateDownloadCancel = null
        // 包括可见、退出动画中和暂缓的请求；不能假设 onDismiss 已先于 onDestroy 执行。
        sheetRequests.destroy()
        indexHandler.removeCallbacks(indexFlush)
        // 只移除会把最后 800ms 的索引丢掉（OCR low #830）：indexFlush 自己会
        // 快照并转投 Bg，这里直接跑一次不碰 UI，尾部内容才不会漏。
        indexFlush.run()
        // 搜索页的后台取数线程与去抖回调同样不能比 Activity 活得久（#658）。
        searchState?.release()
        searchState = null
        shizukuPermissionListener?.let { l ->
            runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(l) }
        }
        shizukuPermissionListener = null
        // 定时调度器是进程级单例（ZController.ensureStarted 启动）：旋转重建
        // 也走 onDestroy，无条件 stop 后 ensureStarted 因 started&&isRunning
        // 短路，谁也不会再 start，定时任务静默停摆到内核重启（#746）。
        // 非 finishing 一律只转后台节奏（OCR r9 high）：配置变更时新实例的
        // onResume 先于旧实例 onDestroy 执行，按 WebUi 是否在跑判停会把
        // 刚重启的调度立刻停掉（WebUi 默认关闭）。后台 5min 节奏已兼顾
        // 无宿主时的空转成本；finishing 时才真正停。
        if (isFinishing) {
            com.coda.mobileui.core.AutomationScheduler
                .stop()
        }
        // 非 finishing 不再重复置后台：onPause 的 hostPaused 已按计数处理（OCR r12），
        // 这里再置一次再引入一轮迟到覆盖（OCR r11）。
        BrowserControl.detachActivity(this)
        zListener?.let { zc.removeListener(it) }
        zListener = null
        // 清掉 Handler 上全部排队任务：streamFlush、子代理/工作流
        // 3 秒 ticker、提示自动消失都可能比 Activity 活得久，逐个 remove 必漏。
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** 轻提示（Snackbar 的 Compose 等价物）：3.5 秒后自动消失。 */
    internal fun snack(text: String) {
        val token = ++snackToken
        ui.snack = MainSnack(text, token)
        uiHandler.postDelayed({ if (ui.snack?.token == token) ui.snack = null }, 3_500L)
    }

    /** 带操作按钮的轻提示（「已清空输入 / 撤销」）。 */
    private fun snackWithAction(
        text: String,
        actionLabel: String,
        action: () -> Unit,
    ) {
        val token = ++snackToken
        ui.snack = MainSnack(text, token, actionLabel = actionLabel, action = action)
        uiHandler.postDelayed({ if (ui.snack?.token == token) ui.snack = null }, 5_000L)
    }

    private var snackToken = 0L

    /** 关闭当前轻提示。 */
    internal fun dismissSnack() {
        val current = ui.snack ?: return
        if (current.token != snackToken) return
        ui.snack = null
    }

    /** 流式增量刷新：攒 120ms 后统一让聊天流重组（版本号自增）。 */
    private var streamFlushPending = false
    private val streamFlush =
        Runnable {
            streamFlushPending = false
            ui.streamRevision++
            // 新内容到达：自动跟随到底部（可在设置关闭）
            ui.followRevision++
        }

    private fun scheduleStreamFlush() {
        // 不要在每个 token 到达时重新计时，否则连续输出会一直推迟到流结束才显示。
        if (!streamFlushPending) streamFlushPending = uiHandler.postDelayed(streamFlush, 120L)
    }

    private fun restorePendingSession() {
        val id = composer.pendingRestoreId ?: return
        // 缓存不代表内核可订阅；实时列表也可能分页而没有这个 id。按保存的目标打开，
        // 在发请求前消费意图，避免同步通知或再次旋转重复订阅。
        if (zc.cacheOnly || !zc.sessionsFresh) return
        composer.pendingRestoreId = null
        if (zc.currentSessionId != id || !zc.hasLiveOwner) openComposerSession(id, restoring = true)
    }

    private fun attachZController() {
        if (zListener != null) return
        val listener =
            object : ZController.Listener {
                override fun onStateChanged() {
                    syncComposerWorkspace()
                    restorePendingSession()
                    renderFromController()
                }

                override fun onDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    scheduleStreamFlush()
                }

                override fun onReasoningDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    // 行和缓冲已由控制器发布。首笔立即展示思考块，后续仍按 120ms 合并。
                    val existing = reasoningStart.putIfAbsent(assistantMessageId, reasoningStartFallback())
                    val firstDelta = existing == null
                    if (firstDelta) ui.revision++
                    scheduleStreamFlush()
                }

                override fun onNotice(text: String) {
                    snack(text)
                }

                override fun onPermissionRequest(
                    requestId: Any,
                    params: org.json.JSONObject,
                ) {
                    // 记下这一次等待，用于「稍后处理」后的状态恢复
                    pendingPermissionName = params.optString("toolName").ifEmpty { "权限" }
                    showRequest(sheetRequests.receive(requestId, params, question = false))
                }

                override fun onUserInputRequest(
                    requestId: Any,
                    params: org.json.JSONObject,
                ) {
                    pendingPermissionName = "询问"
                    showRequest(sheetRequests.receive(requestId, params, question = true))
                }

                override fun onSessionOpened(sessionId: String) {
                    // 核心重连会自动重新订阅原会话，这不算用户放弃空白草稿。
                    if (pendingNewSession && sessionId == ui.composerDraft.origin) return
                    selectComposerSession(sessionId)
                    pendingPermissionName = null
                    renderFromController()
                }
            }
        zListener = listener
        zc.addListener(listener)
        // 重建时同一 owner 可能很久没有新事件，不能等下一笔增量才显示已有内容。
        if (zc.hasLiveOwner) renderFromController()
        // 列表也可能恰好在前一个 Activity 销毁后、当前监听注册前到达。
        restorePendingSession()
        if (!File(filesDir, "core/.ready").exists()) {
            snack("首次启动：正在解包核心运行时，约 1-2 分钟，完成后自动可用…")
        }
        // 先把本地缓存里的上次会话摆出来：核心首次解包要 1-2 分钟，
        // 这期间如果界面全空，用户会以为应用挂了。缓存有内容时这里会顺带
        // 把界面切到只读态；在线列表到达后由控制器补开仍选中的缓存会话。
        zc.restoreFromCache()
        zc.ensureStarted { ok, msg ->
            if (!ok) {
                // 核心起不来：退而用缓存，让用户至少能翻看上次聊到哪。
                // 已经有内容（刚读的缓存，或启动前拿到的数据）就静默切只读，
                // 不要再报一个「启动失败」——用户关心的不是启动日志。
                if (zc.restoreFromCache() || zc.sessions.isNotEmpty()) {
                    zc.enterReadOnly()
                    updateReadOnlyBanner()
                } else {
                    snack("核心启动失败: $msg")
                }
            } else {
                renderFromController()
                // 无会话时也预取命令表：输入“/”即可看到内置命令
                Bg.run { zc.refreshWorkspacePresentation(null) }
            }
            // 回滚结论与启动成败无关（#1107）：recoverPending 在 runtime.start 内部
            // 已经跑完，而核心启动失败恰恰是「上次导入被中断」最常见的场景。
            // 放在 if 外面，失败分支也能告知用户数据被退回或回滚点已保留。
            //
            // takeNotice 要读盘：这里是主线程、又在启动关键路径上，
            // 读盘交给后台线程，结论回来再提示（文件很小，晚一两帧没关系）。
            // takeNotice 不再删磁盘副本：展示确认后由 ackNotice 删，避免
            // 「已读未展示」之间进程被杀导致提示永久丢失。
            Bg.run {
                val notice =
                    runCatching { BackupRollback.takeNotice(this@MainActivity) }
                        .onFailure { AppLog.w("MainActivity", "读取回滚通知失败：${it.message}") }
                        .getOrNull()
                if (notice != null) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) {
                            // 展示不了就把通知放回去：takeNotice 已清内存副本，
                            // 这里不还回去这条一次性提示就永久丢了——而它被持久化
                            // 正是为了撑过这种「启动读到了、UI 却不在」的情况。
                            runCatching {
                                BackupRollback.rememberNotice(this@MainActivity, notice)
                            }.onFailure { AppLog.w("MainActivity", "写回回滚通知失败：${it.message}") }
                            return@runOnUiThread
                        }
                        // 和本文件其余后台→UI 的跳转一样先判存活：这条线程由启动回调
                        // 发起，可能在用户离开或 Activity 已销毁之后才走到这里，
                        // 那时再往已拆的内容视图上挂 Snackbar 会崩或静默失败。
                        snack(notice)
                        // 删盘放到后台：与 takeNotice 的读盘同理，主线程上不碰磁盘。
                        Bg.run {
                            runCatching { BackupRollback.ackNotice(this@MainActivity) }
                                .onFailure { AppLog.w("MainActivity", "删除回滚通知失败：${it.message}") }
                        }
                    }
                }
            }
        }
    }

    /** 只读提示条的显隐：缓存内容按原样展示，不再额外加提示条，只更新发送按钮可用状态。 */
    private fun updateReadOnlyBanner() {
        updateSendAvailability()
    }

    /** 已标记过已读的当前会话（OCR #822）：避免每次渲染都写 prefs。 */
    private var seenMarkedSession: String? = null

    /** 依据控制器状态刷新界面。 */
    private fun renderFromController() {
        updateReadOnlyBanner()
        // 正在查看的会话算已读：只在会话切换后的首次渲染标记一次，
        // 不再在每行绑定里全量扫 prefs 写盘。
        val cur = zc.currentSessionId
        if (cur != null && cur != seenMarkedSession) {
            seenMarkedSession = cur
            SettingsStore.get(this).markSessionSeen(
                cur,
                liveSessionIds = zc.sessions.map { it.id },
                liveSessionIdsFresh = zc.sessionsFresh,
            )
        }
        ui.runningSince =
            if (!pendingNewSession && zc.running) {
                ui.runningSince ?: System.currentTimeMillis()
            } else {
                null
            }
        zc.currentModel?.let { pair ->
            val label =
                zc.modelOptions
                    .firstOrNull { it.providerId == pair.first && it.modelId == pair.second }
                    ?.label
            modelPillLabel = label ?: pair.second
            syncHeaderPill()
        }
        // 面板开着时，模型清单或当前选择变了就刷新列表（保持滚动位置与卡片本身）
        if (ui.modelPanelOpen) ui.modelRevision++
        // 面板开着时保持用户当前档位（滑块不被控制器状态刷新拽回）；关着时同步真实档位
        if (!ui.modelPanelOpen) ui.strengthLevel = controllerStrengthIndex()
        if (!pendingNewSession && zc.currentSessionId != null) {
            ui.chatVisible = true
            ui.demoConversation = null
            scrollToSentRow()
        }
        ui.revision++
    }

    /** 时长文案：60 秒内为 X.Xs，否则 Xm Y.Ys。 */
    internal fun fmtDur(ms: Long): String {
        val ds = (ms / 100).coerceAtLeast(0)
        return if (ds < 600) {
            String.format(java.util.Locale.US, "%.1fs", ds / 10.0)
        } else {
            String.format(java.util.Locale.US, "%dm %.1fs", ds / 600, (ds % 600) / 10.0)
        }
    }

    private class SentRow(
        val owner: StreamProjection,
        val previousUserId: String?,
    )

    private var pendingScroll: SentRow? = null

    /** ACK 和新行可按任意次序到达。旧布局、占位和发送失败都不应提前消耗强制滚动。 */
    private fun scrollToSentRow() {
        val pending = pendingScroll ?: return
        if (pending.owner !== zc.liveStream || !SettingsStore.get(this).chatAutoScroll) {
            pendingScroll = null
            return
        }
        val user = zc.messages.lastOrNull { it.role == "user" } ?: return
        if (user.id == pending.previousUserId) return
        pendingScroll = null
        ui.scrollToBottom++
        ui.followRevision++
    }

    /** 思考/生成计时起点：优先取最近一次发送消息的时刻（含等待与思考），否则用当前时间。 */
    internal fun reasoningStartFallback(): Long {
        val t = lastSendAt
        return if (t > 0 && System.currentTimeMillis() - t < 10 * 60 * 1000L) t else System.currentTimeMillis()
    }

    // ------------------------------------------------------------ 工具/工作流展示

    /** 工具调用详情：半屏卡片展示完整输入/输出。 */
    internal fun showToolDetail(tool: com.coda.mobileui.core.ZPart.ToolPart) {
        val status =
            when (tool.status) {
                "running", "scheduled" -> getString(R.string.tool_state_running)
                "error", "denied" -> getString(R.string.tool_state_failed)
                else -> "完成"
            }
        val bits = mutableListOf(status)
        tool.durationMs?.let { bits += fmtDur(it) }
        tool.title?.takeIf { it.isNotEmpty() }?.let { bits += it }
        ComposeCodaSheet(this)
            .title(toolLabel(tool.tool))
            .subtitle(bits.joinToString(" · "))
            .content {
                val input = tool.input
                val output = tool.output
                if (!input.isNullOrBlank()) {
                    MainSectionLabel("输入")
                    MainCodeBlock(prettyJson(input))
                }
                if (!output.isNullOrBlank()) {
                    MainSectionLabel("输出")
                    MainCodeBlock(output)
                }
                if (input.isNullOrBlank() && output.isNullOrBlank()) {
                    MainSectionLabel("暂无可展示的输入/输出")
                }
            }.show()
    }

    private fun codaJsonObject(text: String?): org.json.JSONObject? {
        if (text.isNullOrBlank()) return null
        return try {
            org.json.JSONObject(text)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 子代理半屏：与主界面几乎一致的整页会话视图，只是没有输入框。
     * 父代理发给子代理的任务以用户消息气泡呈现，其余按子会话真实消息渲染（正文 / 思考 / 工具卡）。
     */
    internal fun showSubagentSheet(tool: com.coda.mobileui.core.ZPart.ToolPart) {
        val sub = zc.subagentForToolCall(tool.callId)
        val input = codaJsonObject(tool.input)
        val type =
            sub?.subagentType?.takeIf { it.isNotEmpty() }
                ?: input?.optString("subagent_type")?.takeIf { it.isNotEmpty() }
                ?: "子代理"
        val prompt = subagentTask(tool)
        // 子会话定位：先按本次工具调用，再退回它所属的父 Agent 调用（parentToolUseId 关联）。
        val anchor =
            tool.callId.takeIf { zc.childSessionIdForToolCall(it) != null }
                ?: tool.parentToolUseId?.takeIf { zc.childSessionIdForToolCall(it) != null }
                ?: zc.parentCallOfToolCall(tool.callId)?.takeIf { zc.childSessionIdForToolCall(it) != null }
        val childSessionId = anchor?.let { zc.childSessionIdForToolCall(it) }
        val bits = mutableListOf(type)
        if (sub != null) bits += ZWorkflowKit.subagentStatusLabel(sub.status)
        if (sub != null && sub.startedAt > 0 && sub.endedAt > sub.startedAt) {
            bits += fmtDur(sub.endedAt - sub.startedAt)
        }
        val revision = MainSheetRevision()
        val active = sub?.isActive == true && !childSessionId.isNullOrEmpty()
        val sheet =
            ComposeCodaSheet(this)
                .title(sub?.title?.takeIf { it.isNotEmpty() } ?: type)
                .subtitle(bits.joinToString(" · "))
                .content {
                    MainSubagentConversation(
                        host = this@MainActivity,
                        prompt = prompt,
                        childSessionId = childSessionId,
                        active = active,
                        revision = revision,
                    )
                }
        sheet.show()
    }

    /** 父代理下发给子代理的任务文本（Agent 工具的 prompt / description）。 */
    private fun subagentTask(tool: com.coda.mobileui.core.ZPart.ToolPart): String? {
        val input = codaJsonObject(tool.input) ?: return null
        return input.optString("prompt").takeIf { it.isNotBlank() }
            ?: input.optString("description").takeIf { it.isNotBlank() }
    }

    /** 工作流的阶段/花名册文本：优先本工具输出，否则取会话里最近一次带块标记的输出。 */
    internal fun codaWorkflowText(tool: com.coda.mobileui.core.ZPart.ToolPart): String? {
        val own = tool.output
        if (!own.isNullOrBlank() &&
            (own.contains("<phases>") || own.contains("<subagents>"))
        ) {
            return own
        }
        var best: String? = null
        zc.messages.forEach { m ->
            m.parts.filterIsInstance<com.coda.mobileui.core.ZPart.ToolPart>().forEach { t ->
                val out = t.output
                if (!out.isNullOrBlank() &&
                    (out.contains("<phases>") || out.contains("<subagents>"))
                ) {
                    best = out
                }
            }
        }
        return best ?: own
    }

    /** 工作流半屏（展开态）：保留时间轴与当前步骤，追加运行控制与子智能体输出入口。 */
    internal fun showWorkflowSheet(tool: com.coda.mobileui.core.ZPart.ToolPart) {
        val run = zc.workflowRunForToolCall(tool.callId)
        val bits = mutableListOf(ZWorkflowKit.workflowToolLabel(tool.tool))
        run?.let { bits += ZWorkflowKit.runStatusLabel(it.status) }
        run?.let { if (it.spentTokens > 0) bits += "${formatCharCount(it.spentTokens.toInt())} tokens" }
        val revision = MainSheetRevision()
        val sheet = ComposeCodaSheet(this)
        // 这一页的描述单独拎出来：子智能体输出页的「返回工作流」要靠它复原整页
        // （标题、阶段轨、控制条、子智能体列表都在这里，漏一项就少一块，#1097）。
        lateinit var workflowPage: ComposeCodaSheet.() -> Unit
        workflowPage = {
            title(run?.name ?: tool.title?.takeIf { it.isNotEmpty() } ?: "工作流")
            subtitle(bits.joinToString(" · "))
            content {
                MainWorkflowSheetContent(
                    host = this@MainActivity,
                    tool = tool,
                    revision = revision,
                    sheet = sheet,
                    backToWorkflow = { self -> self.navigate { workflowPage() } },
                )
            }
        }
        sheet.workflowPage()
        sheet.show()
        // 面板开着时跟着进度刷新：只重画正文这一块，不重建整张卡、不打断滚动。
        // 结算事件之后 run 已经不会再变，但仍然留着监听（很轻），关面板即摘除。
        val runId = run?.runId
        if (runId != null) {
            val watcher =
                ZController.WorkflowWatcher { changed ->
                    if (changed == runId) {
                        // 阶段/子智能体是快照数据，需要重新取一次花名册；取回来由主流程重画卡片。
                        Bg.run { zc.refreshWorkflowRuns() }
                        revision.bump()
                    }
                }
            zc.addWorkflowWatcher(watcher)
            workflowWatchers += watcher
            sheet.onDismiss {
                if (workflowWatchers.remove(watcher)) zc.removeWorkflowWatcher(watcher)
            }
        }
    }

    /** 控制失败的提示：优先用 reason 对应的中文，其次用内核 original message，最后用兜底文案。 */
    internal fun controlFailText(
        reasonOrMsg: String,
        fallback: String,
    ): String {
        val byReason = ZWorkflowKit.rejectReasonLabel(reasonOrMsg)
        if (byReason.isNotEmpty()) return byReason
        return if (reasonOrMsg.isNotBlank() && reasonOrMsg != "ok") reasonOrMsg else fallback
    }

    /**
     * 工作流子智能体的输出面板。
     *
     * 与 [showSubagentSheet] 同一套渲染（子会话消息按真实消息画），区别只在于它从
     * 工作流卡进来、并跟随 run 的进度自动刷新，同时还能看到它属于哪个阶段。
     */
    internal fun showWorkflowActorOutput(
        actor: com.coda.mobileui.core.ZWorkflowActor,
        childSessionId: String,
        // 从工作流卡片里点「查看输出」时传那张卡：输出页在同一张卡里换页，
        // 不再叠一张新卡（#1097）。[back] 用来把那张卡换回工作流页。
        into: ComposeCodaSheet? = null,
        back: ((ComposeCodaSheet) -> Unit)? = null,
    ) {
        val title = actor.name.ifEmpty { actor.address.ifEmpty { "子智能体" } }
        val bits = mutableListOf<String>()
        if (actor.address.isNotEmpty()) bits += actor.address
        actor.phaseName?.takeIf { it.isNotEmpty() }?.let { bits += "阶段 $it" }
        bits += ZWorkflowKit.actorStateLabel(actor.state)
        if (actor.tokens.isNotEmpty()) bits += actor.tokens
        val revision = MainSheetRevision()
        val sheet = into ?: ComposeCodaSheet(this)
        // 输出页的内容按组合持有：3 秒轮询是 MainSubagentConversation 里的 LaunchedEffect，
        // 离开这一页（换回工作流页/关卡片）随组合销毁自动停止，每张卡各自一条互不干扰（#1097）。
        val outputPage: ComposeCodaSheet.() -> Unit = {
            title(title)
            subtitle(bits.joinToString(" · "))
            content {
                MainSubagentConversation(
                    host = this@MainActivity,
                    prompt = actor.task,
                    childSessionId = childSessionId,
                    active = actor.isActive,
                    revision = revision,
                )
            }
            if (back != null) {
                // 从工作流卡进来：给一条回到工作流页的退路，否则换页之后就只剩这张输出页。
                secondaryAction("返回工作流") { self -> back(self) }
            }
        }
        if (into != null) {
            into.navigate(outputPage)
        } else {
            sheet.outputPage()
            sheet.show()
        }
    }

    /** 子会话里首条用户消息是否就是父代理下发的任务（避免同一条任务展示两次）。 */
    internal fun childHasTask(
        messages: List<com.coda.mobileui.core.ZMessage>,
        prompt: String,
    ): Boolean {
        val first = messages.firstOrNull { it.role == "user" }?.text()?.trim() ?: return false
        if (first.isEmpty()) return false
        return first.startsWith(prompt.trim().take(60))
    }

    internal fun prettyJson(s: String): String {
        val t = s.trim()
        if (!t.startsWith("{") && !t.startsWith("[")) return s
        return try {
            if (t.startsWith("{")) {
                org.json.JSONObject(t).toString(2)
            } else {
                org.json.JSONArray(t).toString(2)
            }
        } catch (_: Throwable) {
            s
        }
    }

    /** 当前待办：回合进行中优先用消息里的最新 TodoWrite；否则快照优先。 */
    internal fun effectiveTodos(): List<com.coda.mobileui.core.ZParse.ZTodo> {
        val fromMessages = todosFromMessages()
        if (zc.running && fromMessages.isNotEmpty()) return fromMessages
        if (zc.todos.isNotEmpty()) return zc.todos
        return fromMessages
    }

    /** 从最近一条 TodoWrite 工具调用的输入解析待办。 */
    private fun todosFromMessages(): List<com.coda.mobileui.core.ZParse.ZTodo> {
        for (m in zc.messages.asReversed()) {
            for (p in m.parts.asReversed()) {
                if (p !is com.coda.mobileui.core.ZPart.ToolPart) continue
                if (p.tool != "TodoWrite") continue
                val input = p.input ?: continue
                try {
                    val arr = org.json.JSONObject(input).optJSONArray("todos") ?: continue
                    val out = mutableListOf<com.coda.mobileui.core.ZParse.ZTodo>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val c = o.optString("content")
                        if (c.isEmpty()) continue
                        out +=
                            com.coda.mobileui.core.ZParse.ZTodo(
                                c,
                                o.optString("status", "pending"),
                                o.optString("priority", "medium"),
                            )
                    }
                    if (out.isNotEmpty()) return out
                } catch (_: Throwable) {
                }
            }
        }
        return emptyList()
    }

    // ------------------------------------------------------------ 抽屉 / 会话

    /**
     * 大屏判定：平板、折叠屏展开、以及足够宽的手机横屏。
     *
     * Claude 在这几类形态下把侧栏当常驻栏用，正文让位而不是被盖住；手机竖屏仍是覆盖式抽屉。
     */
    internal fun isWideLayout(): Boolean {
        val cfg = resources.configuration
        return cfg.smallestScreenWidthDp >= 600 ||
            (cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && cfg.screenWidthDp >= 720)
    }

    /** 会话点开：大屏保持侧栏常开，手机收起抽屉。 */
    private fun runSessionOpen(block: () -> Unit) {
        if (isWideLayout()) {
            ui.fullDrawer = false
            block()
        } else {
            collapseFullDrawerThen(block)
        }
    }

    /** 打开抽屉（顶栏菜单按钮 / 设置页菜单按钮）。 */
    internal fun openDrawer() {
        cancelEdgeGesture()
        ui.drawerOpen = true
    }

    /** 收起抽屉。 */
    internal fun closeDrawer() {
        cancelEdgeGesture()
        ui.drawerOpen = false
        ui.fullDrawer = false
    }

    /** 抽屉向右展开为全屏：同一个面板变宽，搜索入口与右上角按钮露出。 */
    private fun showFullDrawer() {
        if (!ui.drawerOpen) ui.drawerOpen = true
        ui.fullDrawer = true
    }

    /** 全屏抽屉收回半屏：面板宽度回到抽屉宽度，抽屉保持打开。 */
    private fun hideFullDrawer() {
        ui.fullDrawer = false
    }

    /**
     * 全屏抽屉里点会话或新对话：先快速收回半屏，再收起抽屉，最后执行动作。
     * 不在全屏状态时直接收起抽屉。
     */
    private fun collapseFullDrawerThen(action: () -> Unit) {
        if (!ui.fullDrawer) {
            ui.drawerOpen = false
            action()
            return
        }
        ui.fullDrawer = false
        uiHandler.postDelayed(
            {
                ui.drawerOpen = false
                action()
            },
            COLLAPSE_DURATION,
        )
    }

    /** 两个入口都立即切换所有者。撤销只复制文本，不复活旧的附件、目录、会话或回调。 */
    internal fun newChat() {
        val text = ui.input
        startNewChatDraft()
        val draft = ui.composerDraft
        val version = draft.version

        fun untouched() = ui.composerDraft === draft && draft.canRestoreText(version)
        collapseFullDrawerThen {
            if (text.isNotEmpty() && untouched()) {
                snackWithAction("已清空输入", "撤销") {
                    if (!untouched()) return@snackWithAction
                    onInputChange(text)
                    ui.inputSelectionEndTick++
                }
            }
        }
    }

    internal fun newChatFromFullDrawer() = newChat()

    /** 新对话的公共收尾：清流式状态、回到空态、刷新胶囊。 */
    private fun startNewChatDraft() {
        workspaceLaunch?.cancel()
        zc.beginNewChat()
        composer.pendingRestoreId = null
        ui.composerDraft = ComposerDraft(origin = zc.currentSessionId)
        ui.page = MainPage.CHAT
        clearSessionStream()
        ui.demoConversation = null
        showEmptyState()
        syncHeaderPill()
        updateSendAvailability()
    }

    private fun clearSessionStream() {
        pendingScroll = null
        reasoningStart.clear()
        reasoningDone.clear()
        ui.reasoningCollapsed.clear()
        ui.expandedTools.clear()
        ui.runningSince = null
    }

    /** 只用同一会话的有效路径更新草稿；分页、刷新和冷启动期间保留已知目录。 */
    private fun syncComposerWorkspace() {
        val draft = ui.composerDraft
        val id = draft.sessionId ?: return
        val path = zc.sessionWorkspace(id)
        if (!path.isNullOrBlank() && draft.workspace != path) {
            workspaceLaunch?.cancel()
            draft.workspace = path
        }
    }

    private fun selectComposerSession(sessionId: String) {
        if (ui.composerDraft.sessionId != sessionId) workspaceLaunch?.cancel()
        ui.composerDraft = ui.composerDraft.forSession(sessionId)
        syncComposerWorkspace()
    }

    private fun openComposerSession(sessionId: String, restoring: Boolean = false) {
        selectComposerSession(sessionId)
        clearSessionStream()
        val selected = ui.composerDraft
        zc.openSession(sessionId) { opened ->
            if (!opened && !restoring && ui.composerDraft === selected && sessionId != zc.currentSessionId && zc.hasLiveOwner) {
                // 切换失败仍停在旧会话；不能把为新目标选的文件带回来。
                ui.composerDraft = ComposerDraft(zc.currentSessionId)
                syncComposerWorkspace()
                renderFromController()
            }
        }
        updateSendAvailability()
    }

    /** 抽屉里的 Bot 入口：与会话、设置同级，只在内容区换页。 */
    internal fun openBotFromDrawer() {
        ui.drawerOpen = false
        if (ui.page == MainPage.SETTINGS) hideSettingsPage()
        showBotPage()
    }

    /** 抽屉里的设置入口。 */
    internal fun openSettingsFromDrawer() {
        openSettingsPage()
    }

    /** 全屏抽屉右上角的设置按钮。 */
    internal fun openSettingsFromFullDrawer() {
        collapseFullDrawerThen { openSettingsPage() }
    }

    /** 点开一条真实会话（抽屉/搜索结果）：标记已读、收起抽屉、切会话。 */
    internal fun openSession(session: ZSessionInfo) {
        SettingsStore.get(this).markSessionSeen(
            session.id,
            liveSessionIds = zc.sessions.map { it.id },
            liveSessionIdsFresh = zc.sessionsFresh,
        )
        composer.pendingRestoreId = null
        openComposerSession(session.id)
        runSessionOpen {
            ui.chatVisible = true
            ui.demoConversation = null
            hideSettingsPage()
            hideBotPage()
        }
    }

    /**
     * 会话行的长按弹层：变更该会话所属的工作区。
     *
     * 工作区是会话的附属产物而非独立功能，所以入口挂在会话行上，也不新造工作区。
     */
    internal fun showSessionWorkspaceSheet(session: ZSessionInfo) {
        if (isFinishing || isDestroyed) return
        lifecycleScope.launch {
            val current = resolveDefaultWorkspace() ?: return@launch
            if (!isFinishing && !isDestroyed) showSessionWorkspaceSheet(session, current.absolutePath)
        }
    }

    private fun showSessionWorkspaceSheet(
        session: ZSessionInfo,
        current: String,
    ) {
        val bound = (zc.sessionWorkspace(session.id) ?: session.workspacePath)?.takeIf { it.isNotEmpty() }
        val sheet =
            ComposeCodaSheet(this)
                .compact()
                .title(session.title.ifEmpty { "未命名会话" })
                .subtitle("所属工作区：${bound ?: current}")
        sheet.content {
            if (bound != null && bound != current) {
                MainSheetAction("改绑到当前工作区", hint = current) {
                    sheet.dismiss()
                    applySessionWorkspace(session, current)
                }
            }
            MainSheetAction(getString(R.string.pick_other_directory)) {
                // 就地换成目录选择器，不再关掉这张卡另开一张
                DirectoryPicker.attachTo(sheet, this@MainActivity, "选择会话所属的工作区", File(bound ?: current)) { picked ->
                    applySessionWorkspace(session, picked.absolutePath)
                }
            }
        }
        sheet.show()
    }

    /** 把会话改绑到目标工作区；成功后内核侧会重建归属，客户端刷新列表。 */
    private fun applySessionWorkspace(
        session: ZSessionInfo,
        targetPath: String,
    ) {
        if (targetPath == (zc.sessionWorkspace(session.id) ?: session.workspacePath)) {
            snack("该会话已在此工作区")
            return
        }
        zc.rebindSessionWorkspace(session.id, targetPath) { ok, msg ->
            if (!ok) {
                snack("改绑失败：$msg")
                return@rebindSessionWorkspace
            }
            if (msg == "closed") {
                snack("已改绑到 $targetPath，会话已停止运行，重新打开后按新工作区继续")
            } else {
                snack("已改绑到 $targetPath")
            }
        }
    }

    /** 真实会话状态 → 抽屉状态：运行中、待您操作、已完成未读，其余不显示。 */
    internal fun sessionConvStatus(session: ZSessionInfo): ConvStatus =
        when (session.status) {
            "running" -> {
                ConvStatus.WORKING
            }

            "waiting", "paused" -> {
                ConvStatus.WAITING
            }

            "completed", "error" -> {
                if (session.updatedAt > SettingsStore.get(this).sessionSeenAt(session.id)) {
                    ConvStatus.DONE_UNREAD
                } else {
                    ConvStatus.NONE
                }
            }

            else -> {
                ConvStatus.NONE
            }
        }

    // ------------------------------------------------------------ 权限 / 输入请求

    private val sheetRequests =
        SheetRequests(
            denyPermission = { id, params -> zc.respondPermission(id, params, false) },
            respond = { id, response -> zc.runtime.respond(id, response) },
        )

    private val requestHostGone: Boolean
        get() = isFinishing || isDestroyed || lifecycle.currentState == Lifecycle.State.DESTROYED

    /** 暂缓队列变化：同步底部提示条与顶栏胶囊的待处理数。 */
    private fun syncDeferredUi() {
        ui.deferredCount = sheetRequests.deferredCount
        syncHeaderPill()
    }

    /** 顶栏胶囊点击：有暂缓请求时先当「继续处理」入口（#745），否则走模型选择。 */
    internal fun headerPillClick() {
        if (sheetRequests.deferredCount > 0) {
            // 有暂缓请求时胶囊就是「继续处理」入口（#745）：重新弹出队首请求，而不是只刷新计数。
            continueDeferred()
        } else {
            // 运行位置固定是本机，胶囊只负责模型选择。
            toggleModelPanel()
        }
    }

    /** 「继续处理」：取出队首请求重新弹出，处理完自动弹出下一个。 */
    internal fun continueDeferred() {
        showRequest(sheetRequests.resumeNext() ?: return)
        syncDeferredUi()
    }

    private fun showRequest(request: SheetRequests.Request?) {
        if (request == null) return
        if (requestHostGone) {
            sheetRequests.destroy()
            return
        }
        val sheet = ComposeCodaSheet(this).compact()
        // 下拉 / 点遮罩 / 返回不等于拒绝（#52）。销毁时由 onDestroy 统一拒绝，不再入队。
        sheet.onDismiss { if (!requestHostGone) deferRequest(request) }
        if (request.question) {
            bindUserInputDialog(request, sheet)
        } else {
            bindPermissionDialog(request, sheet)
        }
        sheet.show()
    }

    private fun deferRequest(request: SheetRequests.Request) {
        if (!sheetRequests.defer(request)) return
        clearPendingPermission()
        syncDeferredUi()
    }

    /** 「稍后处理」行：不自动拒绝，改由底部提示条提供继续入口。 */
    @androidx.compose.runtime.Composable
    private fun ColumnScope.addDeferRow(
        request: SheetRequests.Request,
        sheet: ComposeCodaSheet,
    ) {
        MainSheetAction(
            text = "稍后处理",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
        ) {
            if (!sheet.canReceiveResults) return@MainSheetAction
            deferRequest(request)
            sheet.dismiss()
        }
    }

    private fun answerRequest(
        request: SheetRequests.Request,
        sheet: ComposeCodaSheet,
        response: org.json.JSONObject,
    ) {
        if (!sheet.canReceiveResults || !sheetRequests.answer(request, response)) return
        clearPendingPermission()
        sheet.dismiss()
    }

    private fun bindPermissionDialog(
        request: SheetRequests.Request,
        sheet: ComposeCodaSheet,
    ) {
        val params = request.params
        val toolName = params.optString("toolName")
        val reason = params.optString("reason")
        val options = params.optJSONArray("options")
        val labels = mutableListOf<String>()
        if (options != null) {
            for (i in 0 until options.length()) {
                labels += options.optJSONObject(i)?.optString("name") ?: "选项$i"
            }
        }
        if (labels.isEmpty()) labels += "拒绝"
        sheet.title("权限请求：$toolName").subtitle(reason.ifEmpty { "该操作需要你的确认。" })
        sheet.content {
            labels.forEachIndexed { index, label ->
                MainSheetAction(label) {
                    val resp =
                        options?.optJSONObject(index)?.optJSONObject("response")
                            ?: org.json.JSONObject().put("decision", "deny")
                    answerRequest(request, sheet, resp)
                }
            }
            addDeferRow(request, sheet)
        }
    }

    /** 用户提问对话框（AskUserQuestion）。 */
    private fun bindUserInputDialog(
        request: SheetRequests.Request,
        sheet: ComposeCodaSheet,
    ) {
        val params = request.params
        val prompt = params.optString("prompt")
        val questions = params.optJSONArray("questions")
        val q = if (questions != null && questions.length() > 0) questions.optJSONObject(0) else null
        val questionText = q?.optString("question") ?: prompt.ifEmpty { "Agent 需要你的输入" }
        val opts = q?.optJSONArray("options")
        val labels = mutableListOf<String>()
        val values = mutableListOf<String>()
        if (opts != null) {
            for (i in 0 until opts.length()) {
                val o = opts.optJSONObject(i) ?: continue
                labels += o.optString("label")
                values += o.optString("value", o.optString("label"))
            }
        }

        fun submit(answer: String) {
            val content = org.json.JSONObject().put("answers", org.json.JSONObject().put(questionText, answer))
            answerRequest(
                request,
                sheet,
                org.json
                    .JSONObject()
                    .put("action", "accept")
                    .put("content", content),
            )
        }

        sheet.title(questionText)
        if (labels.isNotEmpty()) {
            sheet.content {
                labels.forEachIndexed { index, label ->
                    MainSheetAction(label) { submit(values.getOrElse(index) { labels[index] }) }
                }
                addDeferRow(request, sheet)
            }
        } else {
            var answer by mutableStateOf("")
            sheet.content {
                addDeferRow(request, sheet)
                MainSheetTextField(
                    value = answer,
                    onValueChange = { answer = it },
                    modifier =
                        androidx.compose.ui.Modifier
                            .padding(top = 10.dp),
                    minLines = 2,
                )
            }
            sheet.secondaryAction("拒绝") { s ->
                answerRequest(request, s, org.json.JSONObject().put("action", "decline"))
            }
            sheet.primaryAction("提交") { submit(answer) }
        }
    }

    /** 用户处理完一次等待后，清掉标记。 */
    private fun clearPendingPermission() {
        pendingPermissionName = null
    }

    /** 申请存储权限（Agent 修改安卓文件所需）。 */
    private fun requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 23) return
        // #4：按 API 分段请求——33+ 用 READ_MEDIA_*（READ_EXTERNAL_STORAGE 已废弃
        // 且授权也读不到媒体）；29–32 只请求 READ（WRITE 在 scoped storage 下无效）；
        // 28 及以下保持 READ+WRITE。与 Manifest 的 maxSdkVersion 声明一致。
        val wanted =
            when {
                Build.VERSION.SDK_INT >= 33 -> {
                    arrayOf(
                        android.Manifest.permission.READ_MEDIA_IMAGES,
                        android.Manifest.permission.READ_MEDIA_VIDEO,
                        android.Manifest.permission.READ_MEDIA_AUDIO,
                    )
                }

                Build.VERSION.SDK_INT >= 29 -> {
                    arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                }

                else -> {
                    arrayOf(
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    )
                }
            }
        val missing =
            wanted.filter {
                checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        if (missing.isEmpty()) return
        requestPermissions(missing.toTypedArray(), 1001)
    }

    // ------------------------------------------------------------ 强度映射

    internal fun controllerStrengthIndex(): Int {
        val levels = zc.thoughtLevels
        if (levels.isEmpty()) return 0
        if (levels.size == 1) return 0
        val lv = zc.currentThoughtLevel ?: levels.first().value
        val idx = levels.indexOfFirst { it.value == lv }.coerceAtLeast(0)
        return Math.round(idx.toFloat() / (levels.size - 1) * (StrengthSliderView.LEVELS.size - 1))
    }

    private fun strengthIndexToLevel(index: Int): String? {
        val levels = zc.thoughtLevels
        if (levels.isEmpty()) return null
        if (levels.size == 1) return levels[0].value
        val idx = Math.round(index.toFloat() / (StrengthSliderView.LEVELS.size - 1) * (levels.size - 1))
        return levels[idx.coerceIn(0, levels.size - 1)].value
    }

    /** 强度滑杆变化：进入 Max 档短暂提示 2.5 秒；提交到真实运行时（UI 五档映射到协议档位）。 */
    internal fun onStrengthChanged(index: Int) {
        ui.strengthLevel = index
        val isMax = index == StrengthSliderView.LEVELS.size - 1
        ui.strengthHint = isMax
        if (isMax) {
            uiHandler.postDelayed(
                {
                    if (ui.strengthLevel == StrengthSliderView.LEVELS.size - 1) {
                        ui.strengthHint = false
                    }
                },
                2_500L,
            )
        }
        // 提交到真实运行时：UI 五档映射到当前模型的协议档位
        val lv = strengthIndexToLevel(index)
        if (lv != null && lv != zc.currentThoughtLevel && zc.currentSessionId != null) {
            zc.setThoughtLevel(lv) { ok, msg ->
                if (!ok) snack("思考强度设置失败: $msg")
            }
        }
    }

    // ------------------------------------------------------------ 手势 / 抽屉开合

    private data class EdgeGesture(
        val side: WorkspaceGesturePolicy.Edge,
        val pointer: Int,
        val x: Float,
        val y: Float,
        val slop: Int,
        val page: MainPage,
        val draft: ComposerDraft,
        val version: Long,
        val inputFocused: Boolean,
        val selectionTick: Int,
        val context: WorkspaceGesturePolicy.Context,
    )

    private var imeVisible = false
    private var imeBottom = 0
    private var edgeGesture: EdgeGesture? = null

    // 一旦 CANCEL 已发给子树，即使候选作废，余下事件也必须独占到本轮结束。
    private var edgeExclusive = false
    private val edgeLayoutChanged =
        android.view.ViewTreeObserver.OnGlobalLayoutListener {
            // 同窗口 Sheet 直接附着在 decorView 上，不会触发 onWindowFocusChanged。
            edgeGesture?.let { if (!validEdge(it)) cancelEdgeGesture() }
        }

    private fun childClaimedTouch() {
        if (!edgeExclusive && edgeGesture != null) cancelEdgeGesture()
    }

    private fun cancelEdgeGesture() {
        if (edgeGesture == null) return
        edgeGesture = null
        window.decorView.viewTreeObserver.removeOnGlobalLayoutListener(edgeLayoutChanged)
        ui.workspacePreview = 0f
        ui.drawerPreviewPx = 0f
    }

    private fun finishEdgeGesture() {
        cancelEdgeGesture()
        edgeExclusive = false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            workspaceLaunch?.cancel()
            cancelEdgeGesture()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        cancelEdgeGesture()
        super.onConfigurationChanged(newConfig)
    }

    private fun edgeBlocked(): Boolean {
        if (ui.modelPanelOpen || ui.previewImage != null || ui.sendMode.visible) return true
        if (ui.page == MainPage.CHAT && !ui.drawerOpen && (imeVisible || ui.inputFocused) && ui.input.isNotEmpty()) return true
        return ComposeCodaSheet.hasAttachedOverlay(this)
    }

    private fun edgeStart(ev: MotionEvent): EdgeGesture? {
        if (ev.pointerCount != 1) return null
        val width = window.decorView.width
        val side = WorkspaceGesturePolicy.startEdge(ev.x, width, dp(WorkspaceGesturePolicy.START_ZONE_DP)) ?: return null
        if (edgeBlocked() || ev.y < topSafeInset() + dp(56)) return null
        if (!ui.drawerOpen && ui.page == MainPage.CHAT && ev.y >= ui.composerTop) return null
        if (isWideLayout() && (side == WorkspaceGesturePolicy.Edge.Left || ui.drawerOpen)) return null
        val context =
            WorkspaceGesturePolicy.Context(
                outsideSessionPage = ui.page != MainPage.CHAT,
                fullDrawerVisible = ui.fullDrawer,
                drawerOpen = ui.drawerOpen,
                workspaceDragActive = false,
                dragStartPx = dp(WorkspaceGesturePolicy.DRAG_START_DP),
                edgePx = dp(WorkspaceGesturePolicy.EDGE_DP),
                screenWidth = width,
            )
        return EdgeGesture(
            side,
            ev.getPointerId(0),
            ev.x,
            ev.y,
            ViewConfiguration.get(this).scaledTouchSlop,
            ui.page,
            ui.composerDraft,
            ui.composerDraft.version,
            ui.inputFocused,
            ui.inputSelectionEndTick,
            context,
        )
    }

    private fun validEdge(start: EdgeGesture): Boolean =
        ui.page == start.page && ui.drawerOpen == start.context.drawerOpen && ui.fullDrawer == start.context.fullDrawerVisible &&
            ui.composerDraft === start.draft && start.draft.version == start.version && ui.inputFocused == start.inputFocused &&
            ui.inputSelectionEndTick == start.selectionTick && window.decorView.width == start.context.screenWidth && !edgeBlocked()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            finishEdgeGesture()
            edgeGesture = edgeStart(ev)
            if (edgeGesture != null) window.decorView.viewTreeObserver.addOnGlobalLayoutListener(edgeLayoutChanged)
            return super.dispatchTouchEvent(ev)
        }
        val up = action == MotionEvent.ACTION_UP
        val end = up || action == MotionEvent.ACTION_CANCEL
        try {
            val start = edgeGesture
            if (start != null) {
                val dx = ev.x - start.x
                val dy = ev.y - start.y
                if ((!up && action != MotionEvent.ACTION_MOVE) || ev.pointerCount != 1 || ev.getPointerId(0) != start.pointer ||
                    !validEdge(start) || WorkspaceGesturePolicy.rejected(start.side, dx, dy, start.slop)
                ) {
                    cancelEdgeGesture()
                } else {
                    dispatchEdge(start, ev, dx, dy, up)
                }
            }
            return edgeExclusive || super.dispatchTouchEvent(ev)
        } finally {
            if (end) finishEdgeGesture()
        }
    }

    private fun dispatchEdge(
        start: EdgeGesture,
        ev: MotionEvent,
        dx: Float,
        dy: Float,
        up: Boolean,
    ) {
        val context = if (edgeExclusive && ui.workspacePreview > 0f) start.context.copy(workspaceDragActive = true) else start.context
        val action = if (up) WorkspaceGesturePolicy.decideUp(dx, dy, context) else WorkspaceGesturePolicy.decideMove(dx, dy, context)
        if (action == WorkspaceGestureAction.None || action == WorkspaceGestureAction.CancelWorkspace) {
            ui.workspacePreview = 0f
            ui.drawerPreviewPx = 0f
            return
        }
        if (!edgeExclusive) {
            edgeExclusive = true
            val cancel = MotionEvent.obtain(ev)
            try {
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
            } finally {
                cancel.recycle()
            }
            if (edgeGesture !== start || !validEdge(start)) return cancelEdgeGesture()
        }
        val fraction = WorkspaceGesturePolicy.fractionOf(dx, context.screenWidth)
        if (!up) {
            if (action == WorkspaceGestureAction.DragWorkspace) {
                if (WorkspaceGesturePolicy.crossedCommit(ui.workspacePreview, fraction)) {
                    window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                }
                ui.workspacePreview = fraction
            } else {
                ui.drawerPreviewPx = dx
            }
            return
        }
        when (action) {
            WorkspaceGestureAction.CommitWorkspace -> openWorkspace(fraction)
            WorkspaceGestureAction.OpenDrawer -> openDrawer()
            WorkspaceGestureAction.ShowFullDrawer -> showFullDrawer()
            WorkspaceGestureAction.HideFullDrawer -> hideFullDrawer()
            WorkspaceGestureAction.CloseDrawer -> closeDrawer()
            else -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        workspaceAway = false
        // Bot 改名或改形象后，侧边栏名称刷新（抽屉读 CodaBotStore，revision 触发重组）
        ui.revision++
        // 回前台恢复定时轮询节奏（#222）。start 幂等（ensureRunning 已跑就返回）：
        // 兜住「上一个实例 finishing 停掉调度、内核仍活着」的窗口，
        // 以及任何原因导致的停摆——setForeground 只调间隔，不会重启（#746）。
        com.coda.mobileui.core.AutomationScheduler
            .start(zc)
        com.coda.mobileui.core.AutomationScheduler
            .hostResumed()
        // 暂缓队列非空时重挂提示（#745）：提示条可被顶掉，消失后队列没有任何 UI 入口，
        // 内核无限等待。回前台就重新同步。
        if (sheetRequests.deferredCount > 0) syncDeferredUi()
        // 浏览器控制引擎需要 Activity 承载隐藏 WebView。
        BrowserControl.attachActivity(this)
        // 设置页里可能改过输入框 Markdown 渲染开关（主区域内换页、不触发 onResume 之外的刷新）
        ui.inputRenderEnabled = SettingsStore.get(this).inputMarkdownPreview
        // 实验性 Web UI：开关开着且资产就位时自动恢复服务（App 重启后端口会换新，
        // 由设置页与通知里的地址兜底展示）。启动失败只落日志，不打扰界面。
        if (!WebUiHost.isRunning()) {
            Bg.run {
                BackupRollback.withRecoveredSettings(applicationContext) {
                    if (SettingsStore.get(this).webUiEnabled && WebUiHost.isDownloaded(this)) {
                        val err = WebUiHost.start(this)
                        if (err != null) AppLog.w("WebUi", "自动恢复失败：$err")
                    }
                }
            }
        }
        if (consumeOpenDrawerRequest()) {
            openDrawer()
        }
    }

    private suspend fun resolveDefaultWorkspace(): File? =
        try {
            Workspaces.resolve(this)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            snack("工作区不可用：${e.message}")
            null
        }

    // 只在主线程换票。取消等待者不取消共享迁移；已消费的票到下一次 onResume 才释放。
    private var workspaceLaunch: Job? = null
    private var workspaceAway = false

    /** 进入工作台。[startFraction] 是左滑时已经拖出的比例，工具栏按钮进入时为 0。 */
    internal fun openWorkspace(startFraction: Float = 0f) {
        if (workspaceAway || workspaceLaunch?.isActive == true || ui.page != MainPage.CHAT ||
            lifecycle.currentState != Lifecycle.State.RESUMED || isFinishing
        ) {
            return
        }
        // 新对话仍可能保留着上一次的核心订阅，不能把上一次的目录当作新草稿的工作区。
        syncComposerWorkspace()
        val owner = ui.composerDraft
        val session = owner.sessionId
        val bound = owner.workspace
        val launch =
            lifecycleScope.launch(start = CoroutineStart.LAZY) {
                try {
                    if (bound != null) Workspaces.awaitRecovery(this@MainActivity)
                    val root = bound ?: Workspaces.resolve(this@MainActivity).absolutePath
                    if (isFinishing || isDestroyed || ui.page != MainPage.CHAT || ui.composerDraft !== owner ||
                        owner.sessionId != session || owner.workspace != bound
                    ) {
                        return@launch
                    }
                    if (bound == null) Workspaces.storageError?.let { return@launch snack(it) }
                    workspaceAway = true
                    startActivity(WorkspaceActivity.intent(this@MainActivity, root, startFraction))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    workspaceAway = false
                    snack("工作台打开失败：${e.message}")
                }
            }
        workspaceLaunch = launch
        launch.start()
    }

    // ------------------------------------------------------------ 页面切换

    /** 返回键：设置 / 搜索 / Bot 页先收页回到会话页。 */
    internal fun closeCurrentPage() {
        when (ui.page) {
            MainPage.SEARCH -> hideSearchPage()
            MainPage.BOT -> hideBotPage()
            MainPage.SETTINGS -> hideSettingsPage()
            MainPage.CHAT -> Unit
        }
    }

    /** 打开设置：主区域换页 + 抽屉收起（与新对话同一层级，不新开页面）。 */
    private fun openSettingsPage() {
        hideSearchPage()
        workspaceLaunch?.cancel()
        ui.page = MainPage.SETTINGS
        ui.drawerOpen = false
        // 设置页不是会话页：手势必须按"设置页"那套判定（见 dispatchTouchEvent），
        // 否则在设置页右滑会被当成主界面手势，误开工作区。
        cancelEdgeGesture()
    }

    /** 切回会话时把设置页收起（内容页统一走这里）。 */
    private fun hideSettingsPage() {
        if (ui.page == MainPage.SETTINGS || ui.page == MainPage.BOT) {
            ui.page = MainPage.CHAT
        }
        // 设置页里可能改过输入框 Markdown 渲染开关，设置页是主区域内换页、不触发 onResume
        ui.inputRenderEnabled = SettingsStore.get(this).inputMarkdownPreview
        // 回到会话页，手势拦截规则随之恢复
        cancelEdgeGesture()
    }

    /** 设置页点分类：打开对应的二级设置页。 */
    internal fun openSettingsCategory(pageKey: String) {
        startActivity(
            Intent(this, SettingsDetailActivity::class.java)
                .putExtra(SettingsDetailActivity.EXTRA_PAGE, pageKey),
        )
        // 设置页 → 一级页（点设置项打开的那一层）用系统默认转场。
    }

    /** 会话正文与聊天里发过的图片落一份可检索的文本索引；只在会话渲染时增量写，不额外跑后台任务。 */
    private val pendingIndex = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 最老待写条目的时间戳：持续流式时去抖不能无限顺延（OCR #822）。 */
    @Volatile
    private var oldestPendingAt = 0L
    private val indexHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val indexFlush =
        Runnable {
            val snapshot = HashMap(pendingIndex)
            // 只删快照里的键（OCR #822）：copy+clear 之间并发插入的条目
            // 会被静默丢弃、永不落盘。
            snapshot.keys.forEach { pendingIndex.remove(it) }
            oldestPendingAt = 0L
            if (snapshot.isEmpty()) return@Runnable
            Bg.run {
                val dir = File(filesDir, "search/sessions")
                runCatching {
                    dir.mkdirs()
                    snapshot.forEach { (id, body) -> File(dir, "$id.txt").writeText(body) }
                }.onFailure {
                    AppLog
                        .w("Search", "写会话索引失败：${it.message}")
                }
            }
        }

    /** 主会话消息变化时写入搜索索引（子代理会话不写）。 */
    internal fun indexCurrentSession() {
        indexSessionContent(zc.currentSessionId, zc.messages)
    }

    private fun indexSessionContent(
        sessionId: String?,
        messages: List<com.coda.mobileui.core.ZMessage>,
    ) {
        if (sessionId == null || messages.isEmpty()) return
        // 拼文本仍在调用线程（很快），写盘挪到后台并按会话去抖：
        // 流式渲染每来一段就调一次，原来每次都在主线程 writeText（#670）。
        val text =
            runCatching {
                val sb = StringBuilder()
                messages.takeLast(80).forEach { m ->
                    val t = m.text().trim()
                    if (t.isNotEmpty()) sb.append("TXT ").append(t.replace('\n', ' ').take(400)).append('\n')
                    m.parts.filterIsInstance<com.coda.mobileui.core.ZPart.FilePart>().forEach { f ->
                        if (f.mime.startsWith("image/")) {
                            sb
                                .append("IMG ")
                                .append(f.filename)
                                .append(' ')
                                .append(f.url)
                                .append(' ')
                                .append(f.width)
                                .append("x")
                                .append(f.height)
                                .append('\n')
                        }
                    }
                }
                sb.toString().take(200_000)
            }.getOrNull() ?: return
        if (pendingIndex.isEmpty()) oldestPendingAt = System.currentTimeMillis()
        pendingIndex[sessionId] = text
        indexHandler.removeCallbacks(indexFlush)
        // 尾随去抖 + 最大延迟封顶（OCR #822）：chunk 间隔一直小于 800ms 时
        // 纯尾随去抖会无限顺延，正在生成的会话恰恰搜不到。最老条目超过
        // 4s 就立即 flush。
        val age = System.currentTimeMillis() - oldestPendingAt
        if (age >= INDEX_MAX_DELAY_MS) {
            indexHandler.post(indexFlush)
        } else {
            indexHandler.postDelayed(indexFlush, INDEX_DEBOUNCE_MS)
        }
    }

    /**
     * 搜索页里的非会话结果。
     *
     * 设置与 Coda Bot 属于轻量对象，随时可查；图片要扫目录，按其体量代价高，
     * 只在充电时纳入（对齐“只在部分情况下索引”的要求），避免常态耗电。
     */
    private fun searchExtras(
        q: String,
        sessionSnapshot: List<ZSessionInfo> = zc.sessionSnapshot(),
    ): List<SessionSearchExtra> {
        val out = mutableListOf<SessionSearchExtra>()
        // 会话正文：用户消息、AI 回复都在里面；命中的那一行当作摘要。
        runCatching {
            File(filesDir, "search/sessions").listFiles()?.forEach { f ->
                val id = f.nameWithoutExtension
                val session = sessionSnapshot.firstOrNull { it.id == id }
                f.readLines().forEach { line ->
                    val hit =
                        when {
                            line.startsWith("TXT ") && line.contains(q, true) -> line.removePrefix("TXT ").trim()
                            line.startsWith("IMG ") && line.contains(q, true) -> line.removePrefix("IMG ").trim()
                            else -> null
                        }
                    if (hit != null && session != null) {
                        out +=
                            SessionSearchExtra(
                                if (line.startsWith("IMG ")) "会话图片" else "会话内容",
                                session.title.ifEmpty { "未命名会话" },
                                hit.take(60),
                                // 摘要截到 60 字符，命中可能在更后面：把整行原文带上，
                                // 否则搜索页按摘要二次过滤会把这条命中丢掉（#659）。
                                matched = hit,
                            ) {
                                openSessionFromSearch(session)
                            }
                    }
                }
            }
        }
        // Coda Bot 的消息正文。
        runCatching {
            com.coda.mobileui.personal.CodaBotStore.messages(this).forEach { m ->
                if (m.text.contains(q, true)) {
                    out +=
                        SessionSearchExtra(
                            "Coda Bot",
                            m.text
                                .lineSequence()
                                .first()
                                .take(40),
                            if (m.fromUser) {
                                "你"
                            } else {
                                com.coda.mobileui.personal.CodaBotStore
                                    .profile(this)
                                    .name
                            },
                            // 标题只取首行 40 字符，命中常在后面的行：带上整条正文（#659）。
                            matched = m.text,
                        ) {
                            showBotPage()
                        }
                }
            }
        }
        SettingsData
            .home(this)
            .filterIsInstance<SettingRow.Category>()
            .forEach { c ->
                out +=
                    SessionSearchExtra("设置", c.title, c.summary) {
                        startActivity(
                            Intent(this, SettingsDetailActivity::class.java)
                                .putExtra(SettingsDetailActivity.EXTRA_PAGE, c.page),
                        )
                    }
            }
        return out
    }

    /** 取搜索页状态（首次进入时创建）。 */
    internal fun ensureSearchState(): SessionSearchState =
        searchState ?: SessionSearchState(
            sessions = { zc.sessions },
            extras = { q, snapshot -> searchExtras(q, snapshot) },
            zcSessionSnapshot = { zc.sessionSnapshot() },
        ).also { searchState = it }

    /**
     * 进入会话搜索页：与设置页、Bot 页同级，只在内容区换页。
     *
     * 形态对齐 Claude 安卓端：搜索独立成页（内部屏名 SearchChats），入口在侧栏与首页；
     * 结果行是「标题命中 + 一行上下文」，对应其接口里的 title_matches 与 matched_snippet。
     */
    internal fun showSearchPage() {
        // 大屏抽屉常驻，必须同时取消全屏；已在搜索页时再次点击入口也要收起。
        closeDrawer()
        if (ui.page == MainPage.SEARCH) return
        // 三个页共用内容区：进来之前先把另外两个收掉。
        hideSettingsPage()
        workspaceLaunch?.cancel()
        ui.page = MainPage.SEARCH
        cancelEdgeGesture()
    }

    /** 退出搜索页：回到原来的会话或空态。 */
    internal fun hideSearchPage() {
        if (ui.page != MainPage.SEARCH) return
        ui.page = MainPage.CHAT
        // 之前没开过会话且没有消息：回到空态（chatVisible 已为 false）
        cancelEdgeGesture()
    }

    /** 搜索结果点选：收起搜索页并切到那条会话。 */
    internal fun openSessionFromSearch(session: ZSessionInfo) {
        SettingsStore.get(this).markSessionSeen(
            session.id,
            liveSessionIds = zc.sessions.map { it.id },
            liveSessionIdsFresh = zc.sessionsFresh,
        )
        composer.pendingRestoreId = null
        openComposerSession(session.id)
        ui.page = MainPage.CHAT
        ui.chatVisible = true
        ui.demoConversation = null
        if (ui.page == MainPage.SETTINGS) hideSettingsPage()
        cancelEdgeGesture()
    }

    /**
     * 首次进入 Coda Bot 的引导：先选形象，再写人设（按形象预填），最后才进聊天页。
     *
     * 不再替用户决定形象；没走完引导就不打开 Bot 页。
     *
     * 三步共用**同一张卡片**（#1097）：每一步都用 navigate 把卡片内容换成下一页，
     * 卡片外壳全程不动。原来的写法是 dismiss 后紧接着 new 一张卡片，观感上像闪断。
     */
    private fun ensureBotOnboarding(then: () -> Unit) {
        if (com.coda.mobileui.personal.CodaBotStore
                .isOnboarded(this)
        ) {
            then()
            return
        }
        val sheet = ComposeCodaSheet(this)
        sheet.bindBotSkinPage(then)
        sheet.show()
    }

    /** 引导第一步：选形象。点一行就换到人设页，卡片不关闭。 */
    private fun ComposeCodaSheet.bindBotSkinPage(then: () -> Unit) {
        val sheet = this
        val chosen =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this@MainActivity)
                .avatarSkinId
        title("先选一个形象")
        subtitle("之后可以在 设置 → Coda Bot 里改")
        secondaryAction("取消") { it.dismiss() }
        content {
            val skinsState = androidx.compose.runtime.remember { mutableStateOf<List<com.coda.mobileui.core.PetSkin>?>(null) }
            val skins = skinsState.value
            if (skins == null) {
                // PetSkins.all 要 listFiles + 逐文件 stat/readText/JSON 解析，不能挂在
                // 渲染路径上（OCR #922）：先画一行占位，后台读完再补行。
                MainSheetText("正在加载形象…")
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    val list =
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.coda.mobileui.core.PetSkins
                                .all(this@MainActivity)
                        }
                    skinsState.value = list
                }
            } else {
                skins.forEach { skin ->
                    androidx.compose.runtime.key(skin.id) {
                        MainSheetAction((if (skin.id == chosen) "✓ " else "") + skin.title) {
                            // 用这一行自己的 id：navigate 之后点别的行也不会换错页。
                            sheet.navigate { bindBotPersonaPage(skin.id, then) }
                        }
                    }
                }
            }
        }
    }

    /** 引导第二步：人设输入框按所选形象预填默认值。 */
    private fun ComposeCodaSheet.bindBotPersonaPage(
        skinId: String,
        then: () -> Unit,
    ) {
        val sheet = this
        val text =
            mutableStateOf(
                com.coda.mobileui.personal.CodaBotStore
                    .defaultPersona(skinId),
            )
        title("写一下人设")
        subtitle("已按形象预填，可以改")
        content {
            MainSheetTextField(
                value = text.value,
                onValueChange = { text.value = it },
                minLines = 4,
                modifier =
                    androidx.compose.ui.Modifier
                        .fillMaxWidth(),
            )
        }
        primaryAction("开始聊天") {
            // 现取一份：卡片可能已经开了一会儿，别拿进场时的快照覆盖别的设置。
            val profile =
                com.coda.mobileui.personal.CodaBotStore
                    .profile(this@MainActivity)
            profile.avatarSkinId = skinId
            profile.persona =
                text.value.trim().ifEmpty {
                    com.coda.mobileui.personal.CodaBotStore
                        .defaultPersona(skinId)
                }
            com.coda.mobileui.personal.CodaBotStore
                .saveProfile(this@MainActivity, profile)
            com.coda.mobileui.personal.CodaBotStore
                .markOnboarded(this@MainActivity)
            // 第三步：模型。聊天入口要求两个模型都已配置，引导里不给选就必然首条报错。
            openBotModelsPage(then)
        }
        secondaryAction("返回") { it.navigate { bindBotSkinPage(then) } }
    }

    /**
     * 引导第三步：至少选一个模型。
     *
     * 聊天入口强制要求规划模型与回复模型都已配置，而引导此前只收形象和人设，
     * 新用户的第一条消息必然收到「请先选择模型」。
     *
     * 已经配好就直接收卡片进 Bot 页——没有需要用户选的东西，不必再翻一页。
     */
    private fun ComposeCodaSheet.openBotModelsPage(then: () -> Unit) {
        val profile =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this@MainActivity)
        if (profile.plannerModel.isNotBlank() && profile.replyModel.isNotBlank()) {
            dismiss()
            then()
            return
        }
        navigate { bindBotModelsPage(then) }
    }

    /** 引导第三步那一页：没有模型时给出口，有模型时列出来选。 */
    private fun ComposeCodaSheet.bindBotModelsPage(then: () -> Unit) {
        val sheet = this
        val options =
            com.coda.mobileui.core.ProviderStore
                .load(this@MainActivity)
                .filter { it.kind == com.coda.mobileui.core.ProviderStore.ProviderKind.LLM }
                .flatMap { p -> p.models.map { m -> Triple(p.id, p.name, m) } }
        if (options.isEmpty()) {
            title("还没有可用模型")
            subtitle("先去 设置 → 模型设置 添加供应商与模型")
            content {
                MainSheetText("添加好之后再回到 Bot 页就能开始聊天。")
            }
            // 换页会清掉上一页的按钮：这一页要自己给出退路，否则用户只剩点遮罩关闭。
            secondaryAction("取消") { it.dismiss() }
            primaryAction("去添加模型") {
                sheet.dismiss()
                // 没有模型时不能 then()：Bot 页首条消息必然失败。送用户去模型设置子页。
                startActivity(
                    Intent(this@MainActivity, SettingsDetailActivity::class.java)
                        .putExtra(SettingsDetailActivity.EXTRA_PAGE, SettingsDetailActivity.PAGE_PROVIDERS),
                )
            }
            return
        }
        title("选一个模型")
        subtitle("规划与回复都用它，之后可在 设置 → Coda Bot 里分开设置")
        content {
            options.forEach { option ->
                MainSheetAction("${option.second} · ${option.third}") {
                    val fresh =
                        com.coda.mobileui.personal.CodaBotStore
                            .profile(this@MainActivity)
                    fresh.plannerProviderId = option.first
                    fresh.plannerModel = option.third
                    fresh.replyProviderId = option.first
                    fresh.replyModel = option.third
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this@MainActivity, fresh)
                    sheet.dismiss()
                    then()
                }
            }
        }
        secondaryAction("稍后再说") {
            sheet.dismiss()
            then()
        }
    }

    /** 进入 Bot 页：与设置页一样在内容区换页，不新开页面。 */
    private fun showBotPage() {
        if (ui.page == MainPage.BOT) return
        // 三个页共用内容区：进来之前先把设置页收掉，避免叠两层、返回时多退一级。
        if (ui.page == MainPage.SETTINGS) hideSettingsPage()
        // 第一次进 Bot 页先走引导：不替用户决定形象。
        if (!com.coda.mobileui.personal.CodaBotStore
                .isOnboarded(this)
        ) {
            ensureBotOnboarding { showBotPage() }
            return
        }
        hideSearchPage()
        ui.drawerOpen = false
        workspaceLaunch?.cancel()
        ui.page = MainPage.BOT
        cancelEdgeGesture()
    }

    /** 退出 Bot 页：回到原来的会话或空态，仍停在主界面。 */
    internal fun hideBotPage() {
        if (ui.page != MainPage.BOT) return
        ui.page = MainPage.CHAT
        cancelEdgeGesture()
    }

    // ------------------------------------------------------------ 工作区选择

    /**
     * 最近用过的不同工作区。
     *
     * 从会话列表里取：会话自带绑定的工作区，按最近更新时间排，去重后取前几个。
     * 只保留目录仍然存在的——工作区被删掉后再列出来，点进去只会报错。
     */
    private fun recentWorkspaces(limit: Int = 3): List<String> =
        zc.sessions
            .sortedByDescending { it.updatedAt }
            .asSequence()
            .mapNotNull { it.workspacePath?.takeIf { p -> p.isNotBlank() } }
            .distinct()
            .filter { File(it).isDirectory }
            .take(limit)
            .toList()

    /** 仅从新对话顶栏进入；左滑与已有会话仍直接进入工作台。 */
    internal fun showWorkspacePicker() {
        if (!ui.canPickWorkspace || isFinishing || isDestroyed) return
        ui.modelPanelOpen = false
        ui.keyboard?.hide()
        val owner = ui.composerDraft
        ComposeCodaSheet(this).compact().apply { bindWorkspacePicker(owner) }.show()
    }

    private fun ComposeCodaSheet.bindWorkspacePicker(owner: ComposerDraft) {
        val sheet = this
        val caption = getString(R.string.workspace_pick_title)
        val selected = owner.workspace
        var recents by mutableStateOf(emptyList<String>())
        lifecycleScope.launch {
            recents = withContext(Dispatchers.IO) { recentWorkspaces() }
        }
        var browsing = false

        // 目录选择器的可写探测异步返回，关闭面板或换了草稿后不再接收结果。
        fun choose(path: String?) {
            if (sheet.canReceiveResults && ui.composerDraft === owner) selectWorkspace(path)
            sheet.dismiss()
        }

        title(caption)
        subtitle(
            if (selected == null) getString(R.string.workspace_pick_hint) else getString(R.string.workspace_current, selected),
        )
        content {
            Column(Modifier.semantics { paneTitle = caption }) {
                if (recents.isNotEmpty()) {
                    MainSectionLabel(getString(R.string.workspace_recent))
                    recents.forEach { path ->
                        MainSheetAction(File(path).name.ifEmpty { path }, hint = path) { choose(path) }
                    }
                }
                MainSheetAction(getString(R.string.workspace_create), color = MaterialTheme.colorScheme.primary) {
                    browsing = false
                    sheet.navigate { bindCreateWorkspace(owner) }
                }
                MainSheetAction(getString(R.string.pick_other_directory)) {
                    val host = this@MainActivity
                    if (!browsing) {
                        browsing = true
                        lifecycleScope.launch {
                            val root = resolveDefaultWorkspace()
                            if (root == null) {
                                browsing = false
                                return@launch
                            }
                            if (!browsing || !sheet.canReceiveResults || ui.composerDraft !== owner || !ui.canPickWorkspace) return@launch
                            browsing = false
                            DirectoryPicker.attachTo(sheet, host, getString(R.string.workspace_browse_title), root) { picked ->
                                choose(picked.absolutePath)
                            }
                        }
                    }
                }
            }
        }
        if (selected != null) secondaryAction(getString(R.string.workspace_clear)) { choose(null) }
    }

    private fun ComposeCodaSheet.bindCreateWorkspace(owner: ComposerDraft) {
        var name by mutableStateOf("")
        var error by mutableStateOf<String?>(null)

        var creating = false

        fun submit() {
            if (!canReceiveResults || ui.composerDraft !== owner || !ui.canPickWorkspace) return dismiss(force = true)
            if (creating) return
            val submitted = name
            val trimmed = submitted.trim()
            error = workspaceNameError(trimmed)
            if (error != null) return
            creating = true
            lifecycleScope.launch {
                val root = resolveDefaultWorkspace()
                if (root == null || !creating || !canReceiveResults || ui.composerDraft !== owner ||
                    !ui.canPickWorkspace || name != submitted
                ) {
                    creating = false
                    return@launch
                }
                val target = File(root, trimmed)
                val failure = withContext(Dispatchers.IO) { createWorkspace(target) }
                if (!creating) return@launch
                creating = false
                if (!canReceiveResults || ui.composerDraft !== owner || !ui.canPickWorkspace || name != submitted) return@launch
                error = failure
                if (failure == null) {
                    selectWorkspace(target.absolutePath)
                    dismiss(force = true)
                }
            }
        }

        title(getString(R.string.workspace_create))
        content {
            MainCreateWorkspaceEditor(
                name = name,
                error = error,
                onNameChange = {
                    name = it
                    error = null
                },
                onSubmit = ::submit,
            )
        }
        onCloseRequest {
            creating = false
            navigate { bindWorkspacePicker(owner) }
        }
        secondaryAction(getString(R.string.settings_back)) { it.dismiss() }
        primaryAction(getString(R.string.workspace_create_action)) { submit() }
    }

    /** 选定新会话要用的工作区；传 null 表示清掉选择、回到未选状态。 */
    internal fun selectWorkspace(path: String?) {
        if (!pendingNewSession) return
        // 路径校验放在唯一入口：最近的列表过滤过，但浏览与新建都可能传进一个文件路径。
        if (path != null && !File(path).isDirectory) {
            snack("这个路径不是目录，不能作为工作区")
            return
        }
        if (composerWorkspace != path) workspaceLaunch?.cancel()
        composerWorkspace = path
        syncHeaderPill()
        updateSendAvailability()
        if (path != null) {
            // 选完工作区把焦点交给输入框，用户可以直接开始写。
            runCatching { ui.inputFocus.requestFocus() }
            uiHandler.post { ui.keyboard?.show() }
        }
    }

    private fun workspaceNameError(name: String): String? {
        when {
            name.isEmpty() -> return getString(R.string.workspace_name_empty)
            name == "." || name == ".." -> return getString(R.string.workspace_name_dot)
            name.contains('/') || name.contains('\u0000') -> return getString(R.string.workspace_name_invalid)
        }
        return null
    }

    /** 在后台建同名子目录，失败时保留卡片内的输入。 */
    private fun createWorkspace(target: File): String? {
        // 同名目录可以直接使用，但不能把同名文件当成工作区。
        if (target.exists() && !target.isDirectory) return getString(R.string.workspace_name_taken)
        if ((!target.isDirectory && !runCatching { target.mkdirs() }.getOrDefault(false)) || !target.canWrite()) {
            return getString(R.string.workspace_create_failed)
        }
        return null
    }

    /** 控制器不是 Compose 状态；草稿和这个快照一起决定发送按钮的唯一动作。 */
    private fun updateSendAvailability() {
        val readOnly = zc.cacheOnly || (!pendingNewSession && !zc.hasLiveOwner)
        ui.sendRuntime = SendRuntime(zc.currentSessionId, readOnly, zc.running)
    }

    // ------------------------------------------------------------ 顶部胶囊 / 模型面板

    /** 正在拉全量模型清单，用于阻止面板反复刷新递归。 */
    private var modelFetching = false

    /** 模型面板切换到模型列表页 / 强度页时刷新模型清单。 */
    internal fun showModelListPage() {
        ui.modelPanelModels = true
        ensureModelOptions()
    }

    /** 模型面板切回强度页。 */
    internal fun showModelStrengthPage() {
        ui.modelPanelModels = false
    }

    /** 后台拉一次全量模型清单（成功后刷新面板内的模型列表）。 */
    private fun ensureModelOptions() {
        if (modelFetching) return
        modelFetching = true
        zc.refreshModelOptions { ok ->
            modelFetching = false
            if (ok) {
                runOnUiThread { ui.modelRevision++ }
            } else {
                // 拉取失败也刷一次：可能刚被本地供应商配置兜底填上了。
                runOnUiThread { ui.modelRevision++ }
            }
        }
    }

    /** 模型面板开着时的刷新（控制器状态变化时由 renderFromController 调用版本号）。 */
    internal fun modelConfigured(): Boolean =
        com.coda.mobileui.core.ProviderStore
            .load(this)
            .any { it.kind == com.coda.mobileui.core.ProviderStore.ProviderKind.LLM && it.models.isNotEmpty() }

    /** 选中一个模型：新对话还没建会话只记本地，否则提交到内核。 */
    internal fun pickModel(option: ZModelOption) {
        if (pendingNewSession) {
            // 新对话还没建会话：只记本地，建会话时随 model 下发。
            zc.selectModelLocally(option.providerId, option.modelId)
            ui.modelRevision++
            syncHeaderPill()
            return
        }
        zc.setModel(option.providerId, option.modelId) { ok, msg ->
            if (!ok) {
                snack("切换模型失败: $msg")
            } else {
                // 切换成功只刷新列表与胶囊，不整卡重建，保持滚动位置
                ui.modelRevision++
                syncHeaderPill()
            }
        }
    }

    /** 打开供应商设置子页（模型页底部「添加供应商」）。 */
    internal fun openProvidersSettings() {
        startActivity(
            Intent(this, SettingsDetailActivity::class.java)
                .putExtra(
                    SettingsDetailActivity.EXTRA_PAGE,
                    SettingsDetailActivity.PAGE_PROVIDERS,
                ),
        )
        ui.modelPanelModels = false
    }

    /** 展开／收起模型选择面板（不使用弹窗）。 */
    internal fun toggleModelPanel() {
        if (ui.modelPanelOpen) {
            ui.modelPanelOpen = false
            ui.modelPanelModels = false
            cancelEdgeGesture()
            return
        }
        ui.modelPanelOpen = true
        ui.modelPanelModels = false
        ui.strengthLevel = controllerStrengthIndex()
        ui.strengthHint = false
        ui.modelRevision++
        ensureModelOptions()
        cancelEdgeGesture()
    }

    /** 按当前状态刷新胶囊文案：运行位置固定为本机，胶囊始终显示模型。 */
    internal fun syncHeaderPill() {
        // 有暂缓请求时胶囊显示待处理数（#745）：这是提示条之外的持久可见
        // 指示，点它就重新弹出继续处理入口。
        if (sheetRequests.deferredCount > 0) {
            ui.headerPill = "待确认 ${sheetRequests.deferredCount} 个请求"
            return
        }
        ui.headerPill = modelPillLabel.ifEmpty { getString(R.string.default_model) }
    }

    /** 有 Shizuku 就请求一次授权；已授权则直接打开本应用的无障碍服务。 */
    private fun ensureShizukuAccessibility() {
        if (!com.coda.mobileui.core.ShizukuShell
                .available()
        ) {
            return
        }
        if (com.coda.mobileui.core.ShizukuShell
                .isReady()
        ) {
            enableOwnAccessibilityViaShizuku()
            return
        }
        val prefs = getSharedPreferences("shizuku", MODE_PRIVATE)
        if (!prefs.getBoolean("asked", false)) {
            prefs.edit().putBoolean("asked", true).apply()
            com.coda.mobileui.core.ShizukuShell
                .requestPermission()
        }
    }

    /** 通过 Shizuku 写系统设置，把本应用的无障碍服务挂上。 */
    private fun enableOwnAccessibilityViaShizuku() {
        com.coda.mobileui.core.ShizukuShell
            .enableAccessibility()
    }

    /**
     * 是否处于「刚点新对话、还没建会话」的待建态。
     *
     * 这时旧会话可能还开着，但用户面对的是新对话，所以运行位置与发送门禁
     * 都按「没有会话」处理，等首次发送时再真正 session/create。
     */
    private val pendingNewSession: Boolean get() = ui.composerDraft.pendingNewSession

    // ------------------------------------------------------------ 演示会话 / 空态

    /** 演示会话（恢复旧草稿 id 时使用）：切换顶栏模型/强度并显示它的消息。 */
    private fun showConversation(conversation: DrawerConversation) {
        ui.demoConversation = conversation
        ui.chatVisible = true
        // 顶栏模型与思考强度跟随该会话（每条会话各自独立）
        modelPillLabel = conversation.model
        syncHeaderPill()
        ui.strengthLevel = conversation.strength
        hideSettingsPage()
        ui.revision++
    }

    internal fun toolIcon(name: String): Int =
        com.coda.mobileui.ui
            .toolIconRes(name)

    /** 工具名用可读的中文短名（内核里是英文标识）。 */
    internal fun toolLabel(name: String): String =
        com.coda.mobileui.ui
            .toolLabelRes(name)

    private fun showEmptyState() {
        ui.chatVisible = false
        updateSendAvailability()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 顶部避让高度：取系统状态栏高度与挖孔安全区的较大者（沉浸式下 WindowInsets 会返回 0）。 */
    internal fun topSafeInset(): Int {
        // getDisplayCutout() 是 API 28 才有的，minSdk 是 26；
        // 低版直接拿根 insets 会在 8.x 上抛 NoSuchMethodError。
        val cutout =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.decorView.rootWindowInsets
                    ?.displayCutout
                    ?.safeInsetTop ?: 0
            } else {
                0
            }
        return maxOf(systemStatusBarHeight(), cutout)
    }

    /** 系统状态栏高度；取不到时用 26dp 兜底。 */
    private fun systemStatusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(26)
    }
}
