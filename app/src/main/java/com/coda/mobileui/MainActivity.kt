package com.coda.mobileui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.BackupRollback
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.BrowserControl
import com.coda.mobileui.core.GitWorkspace
import com.coda.mobileui.core.SendModes
import com.coda.mobileui.core.SilentUpdater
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
import com.coda.mobileui.ui.MainAttachment
import com.coda.mobileui.ui.MainCodeBlock
import com.coda.mobileui.ui.MainPage
import com.coda.mobileui.ui.MainScreen
import com.coda.mobileui.ui.MainSectionLabel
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
import com.coda.mobileui.ui.StrengthSliderView
import com.coda.mobileui.workspace.DirectoryPicker
import com.coda.mobileui.workspace.WorkspaceActivity
import com.coda.mobileui.workspace.WorkspaceGestureAction
import com.coda.mobileui.workspace.WorkspaceGesturePolicy
import java.io.File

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

        /** 全屏抽屉点会话或新对话时：先快速收回半屏（这一段时长），再收起抽屉。 */
        private const val COLLAPSE_DURATION = 130L
    }

    /** 主界面的 Compose 状态（页面/输入/抽屉/面板/提示…）。 */
    internal val ui = MainUiState()

    /** 真实运行时控制器（核心进程 + 协议）。 */
    internal val zc by lazy { ZController.get(this) }

    /** 会话状态监听器（随 Activity 生命周期注册/移除）。 */
    private var zListener: ZController.Listener? = null

    /** 流式文本缓冲：assistantMessageId → 累计文本。 */
    internal val liveText = HashMap<String, StringBuilder>()

    /** 流式思考缓冲：assistantMessageId → 累计思考文本。 */
    internal val liveReasoning = HashMap<String, StringBuilder>()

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
        ) { uris ->
            uris?.forEach { uri -> importAttachment(uri) }
        }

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
        setupEdgeToEdge()
        setCodaContent { backdrop ->
            MainScreen(host = this, state = ui, backdrop = backdrop)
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
                // 先按已保存的 OAuth 供应商把网关拉起来，并回写实际端口；
                // 再对账模型清单。端口变了就必须重启内核，否则它仍拿旧地址发请求。
                val endpointChanged =
                    com.coda.mobileui.core.OAuthLogin
                        .ensureStoredGateways(this)
                com.coda.mobileui.core.OAuthLogin
                    .refreshStoredModels(this)
                // 网关没起来时不能只在日志里说：用户看到 OAuth 供应商还在，但所有请求都会失败。
                val gatewayDown =
                    runCatching {
                        val oauth =
                            com.coda.mobileui.core.ProviderStore
                                .load(this)
                                .filter { it.origin == com.coda.mobileui.core.ProviderStore.ProviderOrigin.OAUTH }
                        val needWb =
                            oauth.any {
                                com.coda.mobileui.core.OAuthProviders
                                    .usesWorkBuddyGateway(it.id)
                            }
                        val needProxy =
                            oauth.any {
                                !com.coda.mobileui.core.OAuthProviders
                                    .usesWorkBuddyGateway(it.id)
                            }
                        (needWb && !com.coda.mobileui.core.WorkBuddyGateway.isRunning) ||
                            (needProxy && !com.coda.mobileui.core.ProxyHost.isRunning)
                    }.getOrDefault(false)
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
        // 跟踪输入法可见性：收起即视为失焦，右滑手势立刻恢复
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val visible =
                insets.isVisible(
                    WindowInsetsCompat.Type
                        .ime(),
                )
            if (visible != imeVisible) {
                imeVisible = visible
                updateSwipeIntercept()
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
     * 每次启动都查，不做「每天只查一次」的节流：两个渠道的清单都是静态文件，
     * 一次查询只有两个很小的 GET，代价远低于让用户错过一个修复版本。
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
     * 就退回「下载并安装」——两种情况共用一个函数，靠 [Ready] 区分。
     */
    private fun showUpdatePrompt(r: UpdateChecker.Result) {
        val sizeMb = if (r.apkSize > 0) "%.1f MB".format(r.apkSize / 1024.0 / 1024.0) else "未知大小"
        // readyFile 已经按 Ready.usable() 过滤过（存在且非空），这里不必再判一遍。
        val ready = SilentUpdater.readyFile
        val sheet =
            ComposeCodaSheet(this)
                .title(if (ready != null) "新版本已就绪" else "发现新版本")
                .subtitle("${r.versionName} · $sizeMb")

        // 先设按钮再 refresh：页脚只在 show/refresh 时构建。
        if (ready != null) {
            sheet.primaryAction("立即安装") { s ->
                // 已经下好了，直接交给安装器，不必再走一遍下载与校验。
                val ok = UpdateInstaller.install(this, ready)
                // 换页而不是 refreshContent：整块内容换掉要有过渡，否则看起来像重建了一次卡片（#1097）。
                s.navigate {
                    title(if (ok) "已交给系统安装" else "无法拉起安装器")
                    content {
                        MainSheetText(
                            if (ok) {
                                "已交给系统安装器，按提示完成安装。"
                            } else {
                                "无法拉起安装器：请允许本应用「安装未知应用」。"
                            },
                        )
                    }
                    secondaryAction("知道了") { it.dismiss() }
                }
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
            if (r.crossesChannel) {
                MainSheetText(
                    "这是${r.candidateChannelLabel}，当前安装的是${UpdateChecker.channelLabel}。" +
                        "两个渠道可以互相覆盖，装完不会丢数据。",
                )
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
            val file =
                UpdateInstaller.download(
                    activity,
                    r,
                    cancel = cancel,
                    onProgress = { done, total ->
                        runOnUiThread {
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
                            // 行失效时 tracker 一起清掉：tracker 的生命周期恰等于这一行。
                            progress = null
                            log.append(msg)
                        }
                    },
                )
            runOnUiThread {
                if (updateDownloadCancel === cancel) updateDownloadCancel = null
                log.finish()
                if (file == null) {
                    log.append("下载失败：可稍后重试，或到 Release 页面手动下载。", emphasis = true)
                } else if (UpdateInstaller.install(activity, file)) {
                    log.append("已交给系统安装器，按提示完成安装。", emphasis = true)
                } else {
                    log.append("无法拉起安装器：请允许本应用「安装未知应用」。", emphasis = true)
                }
            }
        }
    }

    // ------------------------------------------------------------ 抽屉/页面/会话状态

    /** 当前停留在会话搜索页（与设置页、Bot 页一样只占用内容区）。 */
    private var searchState: SessionSearchState? = null

    private var shizukuPermissionListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null

    /** 当前选中的会话 id（同样在配置变更后恢复）。 */
    private var currentConversationId: String? = null

    /** 重建时会话列表可能还没到：记住待恢复的 id，等下一次状态刷新再补上。 */
    private var pendingRestoreConversationId: String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHOWING_SETTINGS, ui.page == MainPage.SETTINGS)
        outState.putBoolean(KEY_SHOWING_BOT, ui.page == MainPage.BOT)
        outState.putBoolean(KEY_SHOWING_SEARCH, ui.page == MainPage.SEARCH)
        outState.putString(KEY_CONVERSATION_ID, currentConversationId)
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
                pendingRestoreConversationId = id
                runCatching { zc.openSession(id, null) }
            }
        }
    }

    // ------------------------------------------------------------ 发送 / 附件

    /** 默认发送模式（设置页可改；0=Yolo，1=Build，2=Chat）。 */
    internal fun defaultSendModeIndex(): Int = SettingsStore.get(this).defaultSendMode.coerceIn(0, SendModeView.MODES.size - 1)

    /** 输入框文本变化：同步状态并刷新手势拦截。 */
    internal fun onInputChange(text: String) {
        ui.input = text
        updateSwipeIntercept()
    }

    /** 斜杠命令选中：记入最近使用并把命令填进输入框。 */
    internal fun insertSlashCommand(name: String) {
        SettingsStore.get(this).addSlashRecent(name)
        ui.input = "/$name "
        runCatching { ui.inputFocus.requestFocus() }
        updateSwipeIntercept()
    }

    /** 选择附件（SAF 多选，任意类型）。 */
    internal fun attachFiles() {
        attachPicker.launch(arrayOf("*/*"))
    }

    /** 移除待发送附件。 */
    internal fun removeAttachment(att: MainAttachment) {
        ui.attachments.remove(att)
    }

    /** 发送输入框内容：交给运行时；空输入时若正在运行则变成“停止”。 */
    internal fun sendMessage(mode: String) {
        val text = ui.input.trim()
        if (text.isEmpty() && ui.attachments.isEmpty()) {
            if (zc.running) {
                zc.stop { ok, msg ->
                    if (!ok) snack("停止失败: $msg")
                }
            }
            return
        }
        // 只读态：界面内容是本地缓存，发的任何请求都会失败，直接说明白。
        if (zc.cacheOnly) {
            snack("核心未就绪，正在查看本地缓存（只读）")
            return
        }
        // 先设置发送模式（确保工具审批等策略在消息发出前生效），完成后再发送（设置失败也继续发送）
        val protocolMode = SendModes.toProtocol(mode)
        zc.setDefaultMode(protocolMode)
        hideSettingsPage()
        val atts = buildAttachmentsJson()

        // 新会话不再强制先选工作区（#1098）：没选就落到临时工作区
        // `Coda/Workspace/tmp/{yyyyMMdd-HHmmss}`，显式选择仍然优先。
        val startingNew = pendingNewSession || zc.currentSessionId == null
        if (!startingNew) {
            zc.setMode(protocolMode) { _, _ -> deliverMessage(text, atts) }
            return
        }
        // 建目录要落盘（mkdirs + 可写探测），放在主线程会在点发送这一帧卡住；
        // 目录建不出来时必须说清楚，否则会话建不起来，用户只看到「新建会话失败」。
        val explicit = composerWorkspace
        val root = Workspaces.root(this)
        Bg.run {
            val outcome =
                TempWorkspace.resolve(
                    explicit = explicit,
                    root = root,
                    now = System.currentTimeMillis(),
                    // 清理放到会话建好之后的后台任务里：待删目录可能有整棵仓库。
                    pruneNow = false,
                )
            runOnUiThread {
                startNewSession(
                    text = text,
                    atts = atts,
                    protocolMode = protocolMode,
                    outcome = outcome,
                    autoTemp = explicit.isNullOrBlank(),
                )
            }
        }
    }

    /**
     * 用刚准备好的工作区新建会话，建好后再把消息发出去（#1098）。
     *
     * 这里不再重判 `pendingNewSession || currentSessionId == null`：目录已经按「新建会话」
     * 建出来了，中途会话状态变化（恢复、重连）不能把它丢下换成别的会话——
     * 那既让消息落到别处，也在 tmp 里留一个没人用的空壳。
     */
    private fun startNewSession(
        text: String,
        atts: org.json.JSONArray?,
        protocolMode: String,
        outcome: TempWorkspace.Outcome,
        autoTemp: Boolean,
    ) {
        val dir = outcome.dir
        if (dir == null) {
            snack(outcome.error ?: "无法准备会话工作区")
            return
        }
        zc.setMode(protocolMode) { _, _ ->
            zc.newSession(workspaceOverride = dir.absolutePath) { ok, msg ->
                if (ok) {
                    pendingNewSession = false
                    composerWorkspace = null
                    if (autoTemp) {
                        // 清理旧的临时工作区放到后台：待删目录里可能有整棵仓库。
                        val tmp = TempWorkspace.tmpRoot(Workspaces.root(this))
                        Bg.run { TempWorkspace.prune(tmp) }
                    }
                    deliverMessage(text, atts)
                } else {
                    // 会话没建成：刚建的空目录一并收掉，别让用户下次清理时才发现。
                    if (autoTemp) Bg.run { TempWorkspace.discard(dir) }
                    snack("新建会话失败: $msg")
                }
            }
        }
    }

    /** 把这一条消息交给运行时，成功后就地收拾输入框与附件。 */
    private fun deliverMessage(
        text: String,
        atts: org.json.JSONArray?,
    ) {
        // 思考计时从发送那一刻开始
        lastSendAt = System.currentTimeMillis()
        maybeAutoScrollToBottom(true)
        zc.send(text, atts) { ok, msg ->
            if (ok) {
                // 只清掉刚发出去的那段文本：发送期间用户新输入的内容要留着。
                if (ui.input.trim() == text) ui.input = ""
                // 附件同理，避免把发送过程中新加的文件一起清掉。
                if (buildAttachmentsJson() == atts) {
                    ui.attachments.clear()
                }
                updateSendAvailability()
            } else {
                snack("发送失败: $msg")
            }
        }
    }

    /** 附件导入：复制到应用缓存目录（内核进程可直接读取 localPath），加入待发送列表。 */
    private fun importAttachment(uri: android.net.Uri) {
        Bg.run {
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
                val dest = File(dir, System.currentTimeMillis().toString() + "_" + safe)
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("无法读取所选文件")
                val size = if (declaredSize > 0) declaredSize else dest.length()
                runOnUiThread {
                    ui.attachments += MainAttachment(dest.absolutePath, name, mime, size)
                }
            } catch (e: Throwable) {
                runOnUiThread { snack("添加附件失败: ${e.message}") }
            }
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

    /** 组装待发送附件（协议格式：kind / filename / localPath / mimeType / sizeBytes）。 */
    private fun buildAttachmentsJson(): org.json.JSONArray? {
        if (ui.attachments.isEmpty()) return null
        val arr = org.json.JSONArray()
        ui.attachments.forEach { a ->
            arr.put(
                org.json
                    .JSONObject()
                    .put("kind", kindOf(a.mime))
                    .put("filename", a.name)
                    .put("localPath", a.path)
                    .put("mimeType", a.mime)
                    .put("sizeBytes", a.sizeBytes),
            )
        }
        return arr
    }

    private fun kindOf(mime: String): String =
        when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            mime == "application/pdf" -> "pdf"
            else -> "file"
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
        // OCR r12：计数必须与 onResume 成对——onStop 可能在从未 onResume 的实例上
        // 触发（onStart 后即被遮挡 / API 28+ onCreate 里 finish），在 onStop 减计数
        // 会把别的仍在 resumed 的实例误判成后台。onPause 与 onResume 严格配对，
        // 且配置变更时旧实例 onPause 必先于新实例 onResume，无迟到覆盖窗口。
        com.coda.mobileui.core.AutomationScheduler
            .hostPaused()
        super.onPause()
    }

    override fun onDestroy() {
        // 在途更新下载随 Activity 终止（#776）。
        updateDownloadCancel?.cancel()
        updateDownloadCancel = null
        // 暂缓的审批/输入请求只活在本实例里：销毁前必须给内核一个结论，
        // 否则它会一直等下去（#673）。
        denyDeferredRequests()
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
        BrowserControl.detachActivity()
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
    private val streamFlush =
        Runnable {
            ui.streamRevision++
            // 新内容到达：自动跟随到底部（可在设置关闭）
            ui.followRevision++
        }

    private fun attachZController() {
        if (zListener != null) return
        val listener =
            object : ZController.Listener {
                override fun onStateChanged() {
                    // 重建时没找到的会话：会话列表一到就补选中，否则页面一直空着。
                    val pending = pendingRestoreConversationId
                    if (pending != null) {
                        // 必须查内核的真实会话列表（#753）：conversations 是一份
                        // 硬编码演示数据（conv-1…conv-6），从 KEY_CONVERSATION_ID
                        // 恢复出来的真实 id 永远匹配不上，这段「等状态刷新再补上」
                        // 对每个真实会话都是死代码。
                        val live = zc.sessions.firstOrNull { it.id == pending }
                        if (live != null) {
                            pendingRestoreConversationId = null
                            currentConversationId = live.id
                            // 会话出现在 zc.sessions 且 currentSessionId 就是它，
                            // 说明 onRestoreInstanceState 发起的 open 已走到
                            // applySnapshot（它同步触发本回调）。此时不再补 open：
                            // 回调先于 openSession 的 cb 执行，restoredSessionId
                            // 还没置位，拿它当判据会再发一次（OCR r5 high）。
                            // currentSessionId 由 applySnapshot 在 open 路径上设置，
                            // session/create 等无关响应设置它时 pending 早已清空，
                            // 走不到这里。只有当前会话不是它（open 失败/被切走）才补。
                            if (zc.currentSessionId != live.id) {
                                runCatching { zc.openSession(live.id, null) }
                            }
                            renderFromController()
                            return
                        }
                        // 兼容旧的演示会话 id（本地草稿等仍可能存在）。
                        val target = conversations.firstOrNull { it.id == pending }
                        if (target != null) {
                            pendingRestoreConversationId = null
                            showConversation(target)
                            // 不再早退（OCR #822）：抽屉列表/胶囊/只读横幅也要
                            // 用新快照刷新，showConversation 只画演示数据。
                        } else if (zc.sessions.isNotEmpty()) {
                            // 会话列表已到且没有它（别的设备删了）：清掉 pending，
                            // 否则每次状态变化都白扫一遍（OCR #822）。
                            pendingRestoreConversationId = null
                        }
                    }
                    renderFromController()
                }

                override fun onDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    val buf = liveText.getOrPut(assistantMessageId) { StringBuilder() }
                    buf.append(text)
                    uiHandler.removeCallbacks(streamFlush)
                    uiHandler.postDelayed(streamFlush, 120)
                }

                override fun onReasoningDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    val existing = liveReasoning[assistantMessageId]
                    val firstDelta = existing == null
                    val buf = existing ?: StringBuilder().also { liveReasoning[assistantMessageId] = it }
                    buf.append(text)
                    reasoningStart.getOrPut(assistantMessageId) { reasoningStartFallback() }
                    // 消息已在列表中：让聊天流重组把思考块画出来，并安排增量刷新；
                    // 消息还没进列表时等常规刷新即可（liveReasoning 已记下文本）。
                    // 只有第一笔增量才 bump revision 让非懒加载的聊天列整列重组（对应旧版
                    // reasoningViews 还没有时的 renderChat，OCR medium）；后续增量由 120ms 的
                    // streamFlush（streamRevision++）驱动，不再每个 token 重建整个列表。
                    if (zc.messages.any { it.id == assistantMessageId }) {
                        if (firstDelta) ui.revision++
                        uiHandler.removeCallbacks(streamFlush)
                        uiHandler.postDelayed(streamFlush, 120)
                    }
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
                    showPermissionDialog(requestId, params)
                }

                override fun onUserInputRequest(
                    requestId: Any,
                    params: org.json.JSONObject,
                ) {
                    pendingPermissionName = "询问"
                    showUserInputDialog(requestId, params)
                }

                override fun onSessionOpened(sessionId: String) {
                    // 会话已经建好/切好，待建态结束。
                    pendingNewSession = false
                    pendingPermissionName = null
                    renderFromController()
                }
            }
        zListener = listener
        zc.addListener(listener)
        if (!File(filesDir, "core/.ready").exists()) {
            snack("首次启动：正在解包核心运行时，约 1-2 分钟，完成后自动可用…")
        }
        // 先把本地缓存里的上次会话摆出来：核心首次解包要 1-2 分钟，
        // 这期间如果界面全空，用户会以为应用挂了。缓存有内容时这里会顺带
        // 把界面切到只读态，核心起来后 refreshSessions 会自然覆盖并退出只读。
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
                zc.refreshWorkspacePresentation(null)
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
            if (zc.running) {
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
        if (zc.currentSessionId != null) {
            ui.chatVisible = true
            ui.demoConversation = null
        }
        ui.revision++
    }

    /** 本轮（最后一条用户消息之后）是否已有思考输出。 */
    internal fun turnHasReasoning(): Boolean {
        val messages = zc.messages
        val lastUser = messages.indexOfLast { it.role == "user" }
        return messages.drop(lastUser + 1).any { m ->
            liveReasoning[m.id] != null ||
                m.parts.any { it is com.coda.mobileui.core.ZPart.Reasoning }
        }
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

    /** 自动滚动到底部（发送与生成时跟随；可在设置中关闭）。 */
    private fun maybeAutoScrollToBottom(force: Boolean) {
        if (!SettingsStore.get(this).chatAutoScroll) return
        if (force) ui.scrollToBottom++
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
                        zc.refreshWorkflowRuns()
                        revision.bump()
                    }
                }
            zc.addWorkflowWatcher(watcher)
            sheet.onDismiss { zc.removeWorkflowWatcher(watcher) }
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
        ui.drawerOpen = true
    }

    /** 收起抽屉。 */
    internal fun closeDrawer() {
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

    /** 抽屉里的「新对话」：回到空态，不立刻建会话。 */
    internal fun newChat() {
        ui.drawerOpen = false
        startNewChatDraft()
    }

    /** 全屏抽屉里的「新对话」：先留一份草稿，给一次撤销机会。 */
    internal fun newChatFromFullDrawer() {
        collapseFullDrawerThen {
            val draft = ui.input
            ui.input = ""
            if (draft.isNotBlank()) {
                snackWithAction("已清空输入", "撤销") {
                    ui.input = draft
                    updateSendAvailability()
                    updateSwipeIntercept()
                }
            }
            startNewChatDraft()
        }
    }

    /** 新对话的公共收尾：清流式状态、回到空态、刷新胶囊。 */
    private fun startNewChatDraft() {
        ui.input = ""
        ui.page = MainPage.CHAT
        ui.creatingWorkspace = false
        liveText.clear()
        liveReasoning.clear()
        reasoningStart.clear()
        reasoningDone.clear()
        ui.expandedTools.clear()
        ui.reasoningCollapsed.clear()
        ui.runningSince = null
        ui.demoConversation = null
        // 新对话不立刻建会话：先回到空态选运行位置，选定后由首次发送建会话。
        pendingNewSession = true
        composerWorkspace = null
        showEmptyState()
        syncHeaderPill()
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
        pendingNewSession = false
        runSessionOpen {
            liveText.clear()
            liveReasoning.clear()
            reasoningStart.clear()
            reasoningDone.clear()
            ui.reasoningCollapsed.clear()
            ui.expandedTools.clear()
            ui.runningSince = null
            zc.openSession(session.id, null)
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
        val current = zc.workspacePath()
        val bound = session.workspacePath?.takeIf { it.isNotEmpty() }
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
        if (targetPath == session.workspacePath) {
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

    /** 权限请求 / 输入请求的暂缓条目。 */
    private data class DeferredRequest(
        val id: Any,
        val params: org.json.JSONObject,
        val question: Boolean,
    )

    /** 用户选择「稍后处理」的请求：按顺序排队，不自动拒绝。 */
    private val deferredRequests = ArrayDeque<DeferredRequest>()

    /**
     * Activity 销毁时把仍在排队的请求全部拒绝。
     *
     * 队列只活在 Activity 实例里，旋转或进程死亡后就没了，而内核还在等应答；
     * 不显式拒绝就会让它无限期阻塞（#673）。拒绝比静默丢弃安全：调用方能立刻拿到结论。
     */
    private fun denyDeferredRequests() {
        if (deferredRequests.isEmpty()) return
        val pending = deferredRequests.toList()
        deferredRequests.clear()
        pending.forEach { req ->
            runCatching {
                // 协议形状按请求类型分叉（#744）：elicitation 用 action=decline，
                // 权限请求必须走 respondPermission 的 decision/findDenyResponse，
                // 回错形状内核解不了，照样阻塞在死 Activity 上。
                if (req.question) {
                    zc.runtime.respond(req.id, org.json.JSONObject().put("action", "decline"))
                } else {
                    // 用队列自存的 params（OCR r8 medium）：控制器缓存只留
                    // 最近 10 条，排队久了会退化成裸 deny，丢选项专属形状。
                    zc.respondPermission(req.id, req.params, false)
                }
            }.onFailure {
                AppLog
                    .w("Chat", "销毁时拒绝暂缓请求失败：${it.message}")
            }
        }
        AppLog
            .i("Chat", "页面销毁，已拒绝 ${pending.size} 个未应答请求")
    }

    /** 暂缓队列变化：同步底部提示条与顶栏胶囊的待处理数。 */
    private fun syncDeferredUi() {
        ui.deferredCount = deferredRequests.size
        syncHeaderPill()
    }

    /** 顶栏胶囊点击：有暂缓请求时先当「继续处理」入口（#745），否则走模型选择。 */
    internal fun headerPillClick() {
        if (deferredRequests.isNotEmpty()) {
            syncDeferredUi()
        } else {
            // 运行位置固定是本机，胶囊只负责模型选择。
            toggleModelPanel()
        }
    }

    /** 「继续处理」：取出队首请求重新弹出，处理完自动弹出下一个。 */
    internal fun continueDeferred() {
        val pending = deferredRequests.removeFirstOrNull() ?: return
        if (pending.question) {
            showUserInputDialog(pending.id, pending.params)
        } else {
            showPermissionDialog(pending.id, pending.params)
        }
        syncDeferredUi()
    }

    /** 「稍后处理」行：不自动拒绝，改由底部提示条提供继续入口。 */
    @androidx.compose.runtime.Composable
    private fun ColumnScope.addDeferRow(
        request: DeferredRequest,
        sheet: ComposeCodaSheet,
        markResponded: () -> Unit,
    ) {
        MainSheetAction(
            text = "稍后处理",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
        ) {
            markResponded()
            deferredRequests.addLast(request)
            clearPendingPermission()
            sheet.dismiss()
            syncDeferredUi()
        }
    }

    private fun showPermissionDialog(
        requestId: Any,
        params: org.json.JSONObject,
    ) {
        // 页面正在销毁：不能静默 return 把内核晾着，先给一个拒绝（#673）。
        if (isFinishing || isDestroyed) {
            runCatching { zc.respondPermission(requestId, false) }
            return
        }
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
        var responded = false
        val request = DeferredRequest(requestId, params, question = false)
        val sheet =
            ComposeCodaSheet(this)
                .compact()
                .title("权限请求：$toolName")
                .subtitle(reason.ifEmpty { "该操作需要你的确认。" })
        sheet.onDismiss {
            if (!responded) {
                // 下拉 / 点遮罩 / 返回键关闭不等于拒绝（#52）：
                // 用户可能只是想看后面的对话，误触就把工具授权永久拒了、
                // 那一轮直接中断。改成入暂缓队列，由提示条提供继续入口。
                responded = true
                deferredRequests.addLast(request)
                clearPendingPermission()
                syncDeferredUi()
            }
        }
        sheet.content {
            labels.forEachIndexed { index, label ->
                MainSheetAction(label) {
                    responded = true
                    val resp =
                        options?.optJSONObject(index)?.optJSONObject("response")
                            ?: org.json.JSONObject().put("decision", "deny")
                    zc.runtime.respond(requestId, resp)
                    clearPendingPermission()
                    sheet.dismiss()
                }
            }
            addDeferRow(request, sheet) { responded = true }
        }
        sheet.show()
    }

    /** 用户提问对话框（AskUserQuestion）。 */
    private fun showUserInputDialog(
        requestId: Any,
        params: org.json.JSONObject,
    ) {
        // 同 showPermissionDialog：销毁中也要给内核一个 decline，不能静默丢弃（#673）。
        if (isFinishing || isDestroyed) {
            runCatching { zc.runtime.respond(requestId, org.json.JSONObject().put("action", "decline")) }
            return
        }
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
        var responded = false
        val request = DeferredRequest(requestId, params, question = true)
        val sheet =
            ComposeCodaSheet(this)
                .compact()
                .title(questionText)
        sheet.onDismiss {
            if (!responded) {
                // 与权限弹窗一致：关闭不等于拒绝，入暂缓队列（#52）。
                responded = true
                deferredRequests.addLast(request)
                clearPendingPermission()
                syncDeferredUi()
            }
        }
        if (labels.isNotEmpty()) {
            sheet.content {
                labels.forEachIndexed { index, label ->
                    MainSheetAction(label) {
                        responded = true
                        respondUserInput(
                            requestId,
                            questionText,
                            values.getOrElse(index) { labels[index] },
                        )
                        sheet.dismiss()
                    }
                }
                addDeferRow(request, sheet) { responded = true }
            }
            sheet.show()
        } else {
            var answer by mutableStateOf("")
            sheet.content {
                addDeferRow(request, sheet) { responded = true }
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
                responded = true
                zc.runtime.respond(requestId, org.json.JSONObject().put("action", "decline"))
                clearPendingPermission()
                s.dismiss()
            }
            sheet.primaryAction("提交") { s ->
                responded = true
                respondUserInput(requestId, questionText, answer)
                s.dismiss()
            }
            sheet.show()
        }
    }

    private fun respondUserInput(
        requestId: Any,
        question: String,
        answer: String,
    ) {
        val content =
            org.json.JSONObject().put(
                "answers",
                org.json.JSONObject().put(question, answer),
            )
        zc.runtime.respond(
            requestId,
            org.json
                .JSONObject()
                .put("action", "accept")
                .put("content", content),
        )
        clearPendingPermission()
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

    /** 是否拦截右滑手势：由模型面板是否打开、输入框是否正在输入共同决定。 */
    private var interceptSwipe = false

    /**
     * 本次手势是否已经在 ACTION_MOVE 里被处理过。
     *
     * 抽屉是跟手拖动的，阈值一到就会在 MOVE 阶段被关掉；若抬手时再按"抽屉是否打开"重判一次，
     * 同一个左滑就会被当成"主界面左滑"而打开工作区。所以一次手势只消费一次。
     */
    private var swipeConsumed = false

    /** 本次手势是否已经在拖工作区预览：置位后整个手势归工作区，反向移动只回弹。 */
    private var workspaceDragActive = false

    /** 当前跟手预览占屏幕的比例，用于判断是否刚跨过提交阈值。 */
    private var workspaceDragFraction = 0f

    /** 判定手势所需的当前状态。 */
    private fun gestureContext(): WorkspaceGesturePolicy.Context =
        WorkspaceGesturePolicy.Context(
            // 设置页、Bot 页、搜索结果页都不属于会话页：只允许开抽屉，不允许进工作区。
            outsideSessionPage = ui.page != MainPage.CHAT,
            fullDrawerVisible = ui.fullDrawer,
            drawerOpen = ui.drawerOpen,
            workspaceDragActive = workspaceDragActive,
            dragStartPx = dp(WorkspaceGesturePolicy.DRAG_START_DP),
            edgePx = dp(WorkspaceGesturePolicy.EDGE_DP),
            screenWidth = resources.displayMetrics.widthPixels,
        )

    /** 输入法是否正在显示：收起即视为失焦（不看控件的真实焦点）。 */
    private var imeVisible = false

    /** 面板开合、输入框焦点变化都走这里，保证状态随时是最新的。 */
    private fun updateSwipeIntercept() {
        val panelOpen = ui.modelPanelOpen
        // 输入状态以输入法是否显示为准：键盘收起就算失焦，拦截随之解除
        val typing = imeVisible && ui.input.isNotEmpty()
        interceptSwipe = panelOpen || typing
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // 每次触摸前重算：面板收起或输入框失焦后，拦截立即解除
        updateSwipeIntercept()
        val blocked = interceptSwipe
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeSwipeStartX = ev.x
                edgeSwipeStartY = ev.y
                // 上一轮可能异常结束（被父容器拦截等），先清掉残留的跟手预览。
                finishWorkspaceDrag(0, cancelled = true)
                workspaceDragActive = false
                workspaceDragFraction = 0f
                // 一次手势只允许被消费一次。抽屉在 ACTION_MOVE 里就被关掉之后，
                // 如果 ACTION_UP 再判一遍，此时抽屉已是关闭态，同一个左滑会落进
                // "左滑进工作台"分支——这就是左滑关抽屉偶发打开工作区的原因。
                swipeConsumed = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (blocked || swipeConsumed) return super.dispatchTouchEvent(ev)
                val dx = ev.x - edgeSwipeStartX
                val dy = kotlin.math.abs(ev.y - edgeSwipeStartY)
                when (WorkspaceGesturePolicy.decideMove(dx, dy, gestureContext())) {
                    WorkspaceGestureAction.DragWorkspace -> {
                        // 一旦开始拖工作区，本次手势就锁定给工作区：反向移动只回弹，
                        // 不会又命中抽屉分支，也就不会出现「预览还留着，抽屉又开了」。
                        workspaceDragActive = true
                        val fraction = WorkspaceGesturePolicy.fractionOf(dx, resources.displayMetrics.widthPixels)
                        if (WorkspaceGesturePolicy.crossedCommit(workspaceDragFraction, fraction)) {
                            // 跨过提交阈值给一次触觉反馈：松手前就知道「现在放手会进去」，
                            // 不必靠猜 60dp 与 28% 之间那段死区。
                            window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        }
                        workspaceDragFraction = fraction
                        showWorkspaceDragPreview((-dx).toInt())
                    }

                    WorkspaceGestureAction.CancelWorkspace -> {
                        // 不清 workspaceDragActive（OCR #822）：策略文档明确
                        // 「拖拽一旦开始就锁定给工作区」，清了之后同一手势继续
                        // 右移会命中 OpenDrawer，预览还留着抽屉又开了。
                        // 旗标只在 DOWN/UP/CANCEL 复位；CancelWorkspace 幂等。
                        workspaceDragFraction = 0f
                        finishWorkspaceDrag(0, cancelled = true)
                    }

                    WorkspaceGestureAction.OpenDrawer -> {
                        openDrawer()
                        swipeConsumed = true
                    }

                    WorkspaceGestureAction.ShowFullDrawer -> {
                        showFullDrawer()
                        swipeConsumed = true
                    }

                    WorkspaceGestureAction.HideFullDrawer -> {
                        hideFullDrawer()
                        swipeConsumed = true
                    }

                    WorkspaceGestureAction.CloseDrawer -> {
                        closeDrawer()
                        swipeConsumed = true
                    }

                    WorkspaceGestureAction.None, WorkspaceGestureAction.CommitWorkspace -> {
                        // 抬手阶段才决定是否提交，MOVE 阶段不做任何事。
                    }
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                // 系统取消（来电、通知栏下拉、父容器拦截）：只收起预览，绝不提交。
                swipeConsumed = false
                workspaceDragActive = false
                workspaceDragFraction = 0f
                finishWorkspaceDrag(0, cancelled = true)
            }

            MotionEvent.ACTION_UP -> {
                if (blocked) return super.dispatchTouchEvent(ev)
                // 本手势已在 MOVE 阶段处理过（开/关抽屉、进/出全屏），抬手不再重复判定
                if (swipeConsumed) {
                    swipeConsumed = false
                    workspaceDragActive = false
                    workspaceDragFraction = 0f
                    finishWorkspaceDrag(0, cancelled = true)
                    return super.dispatchTouchEvent(ev)
                }
                val dx = ev.x - edgeSwipeStartX
                val dy = kotlin.math.abs(ev.y - edgeSwipeStartY)
                when (WorkspaceGesturePolicy.decideUp(dx, dy, gestureContext())) {
                    WorkspaceGestureAction.CommitWorkspace -> {
                        finishWorkspaceDrag((-dx).toInt(), cancelled = false)
                    }

                    WorkspaceGestureAction.OpenDrawer -> {
                        openDrawer()
                    }

                    WorkspaceGestureAction.ShowFullDrawer -> {
                        showFullDrawer()
                    }

                    WorkspaceGestureAction.HideFullDrawer -> {
                        hideFullDrawer()
                    }

                    WorkspaceGestureAction.CloseDrawer -> {
                        closeDrawer()
                    }

                    // 其余分支都是回弹：统一从这里收尾，预览不会残留。
                    else -> {
                        finishWorkspaceDrag(0, cancelled = true)
                    }
                }
                workspaceDragActive = false
                workspaceDragFraction = 0f
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private var edgeSwipeStartX = 0f
    private var edgeSwipeStartY = 0f

    override fun onResume() {
        super.onResume()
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
        if (deferredRequests.isNotEmpty()) syncDeferredUi()
        // 浏览器控制引擎需要 Activity 承载隐藏 WebView。
        BrowserControl.attachActivity(this)
        // 设置页里可能改过输入框 Markdown 渲染开关（主区域内换页、不触发 onResume 之外的刷新）
        ui.inputRenderEnabled = SettingsStore.get(this).inputMarkdownPreview
        // 实验性 Web UI：开关开着且资产就位时自动恢复服务（App 重启后端口会换新，
        // 由设置页与通知里的地址兜底展示）。启动失败只落日志，不打扰界面。
        if (SettingsStore.get(this).webUiEnabled && !WebUiHost.isRunning() && WebUiHost.isDownloaded(this)) {
            Bg.run {
                val err = WebUiHost.start(this)
                if (err != null) AppLog.w("WebUi", "自动恢复失败：$err")
            }
        }
        if (consumeOpenDrawerRequest()) {
            openDrawer()
        }
    }

    /** 进入工作台。[startFraction] 是左滑时已经拖出的比例，工具栏按钮进入时为 0。 */
    internal fun openWorkspace(startFraction: Float = 0f) {
        // 有当前会话时按会话绑定的目录打开：会话工作区与全局默认根是两套值，
        // 从会话进来必须落在同一个目录上。
        val sessionRoot =
            zc.sessions
                .firstOrNull { it.id == zc.currentSessionId }
                ?.workspacePath
                ?.takeIf { it.isNotBlank() }
        startActivity(WorkspaceActivity.intent(this, sessionRoot, startFraction))
    }

    /** 当前拖拽预览的代号：延迟移除只对同一轮的预览生效。 */
    private var workspacePreviewToken = 0

    /**
     * 主界面左滑时的跟手预览。
     *
     * 抽屉是自己跟手动的；工作区是一个 Activity，无法在本地真正拖动它，
     * 所以这里在窗口上叠一层与工作区同底色的卡片，宽度跟着手指走；
     * 松手时把比例交给 WorkspaceActivity，让它从该宽度继续展开，观感是连续的。
     */
    private fun showWorkspaceDragPreview(distance: Int) {
        val screen = resources.displayMetrics.widthPixels
        if (screen <= 0) return
        // 新一轮手势开始：让上一轮残留的延迟移除失效，否则它会在拖动中途删掉这块预览。
        workspacePreviewToken++
        val width = distance.coerceIn(0, screen)
        ui.workspacePreview = width.toFloat() / screen
    }

    /** 收尾：取消或提交都从这里走，保证预览一定被移除，不会永久盖住界面。 */
    private fun finishWorkspaceDrag(
        distance: Int,
        cancelled: Boolean,
    ) {
        val screen = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val fraction = if (cancelled) 0f else (distance.toFloat() / screen).coerceIn(0f, 1f)
        val token = ++workspacePreviewToken
        // 提交时留一小段让工作区先画出来；用代号避免把下一轮手势的预览删掉。
        uiHandler.postDelayed(
            {
                if (token == workspacePreviewToken) ui.workspacePreview = 0f
            },
            120,
        )
        if (!cancelled && fraction >= WorkspaceGesturePolicy.COMMIT_FRACTION) {
            openWorkspace(fraction)
        }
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
        ui.page = MainPage.SETTINGS
        ui.drawerOpen = false
        // 设置页不是会话页：手势必须按"设置页"那套判定（见 dispatchTouchEvent），
        // 否则在设置页右滑会被当成主界面手势，误开工作区。
        updateSwipeIntercept()
    }

    /** 切回会话时把设置页收起（内容页统一走这里）。 */
    private fun hideSettingsPage() {
        if (ui.page == MainPage.SETTINGS || ui.page == MainPage.BOT) {
            ui.page = MainPage.CHAT
        }
        // 设置页里可能改过输入框 Markdown 渲染开关，设置页是主区域内换页、不触发 onResume
        ui.inputRenderEnabled = SettingsStore.get(this).inputMarkdownPreview
        // 回到会话页，手势拦截规则随之恢复
        updateSwipeIntercept()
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
        if (ui.page == MainPage.SEARCH) return
        // 三个页共用内容区：进来之前先把另外两个收掉。
        hideSettingsPage()
        ui.drawerOpen = false
        ui.page = MainPage.SEARCH
        updateSwipeIntercept()
    }

    /** 退出搜索页：回到原来的会话或空态。 */
    internal fun hideSearchPage() {
        if (ui.page != MainPage.SEARCH) return
        ui.page = MainPage.CHAT
        // 之前没开过会话且没有消息：回到空态（chatVisible 已为 false）
        updateSwipeIntercept()
    }

    /** 搜索结果点选：收起搜索页并切到那条会话。 */
    internal fun openSessionFromSearch(session: ZSessionInfo) {
        SettingsStore.get(this).markSessionSeen(
            session.id,
            liveSessionIds = zc.sessions.map { it.id },
            liveSessionIdsFresh = zc.sessionsFresh,
        )
        pendingNewSession = false
        ui.page = MainPage.CHAT
        liveText.clear()
        liveReasoning.clear()
        reasoningStart.clear()
        reasoningDone.clear()
        ui.reasoningCollapsed.clear()
        ui.expandedTools.clear()
        ui.runningSince = null
        zc.openSession(session.id, null)
        ui.chatVisible = true
        ui.demoConversation = null
        if (ui.page == MainPage.SETTINGS) hideSettingsPage()
        updateSwipeIntercept()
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
        ui.page = MainPage.BOT
        updateSwipeIntercept()
    }

    /** 退出 Bot 页：回到原来的会话或空态，仍停在主界面。 */
    internal fun hideBotPage() {
        if (ui.page != MainPage.BOT) return
        ui.page = MainPage.CHAT
        updateSwipeIntercept()
    }

    // ------------------------------------------------------------ 工作区选择

    /**
     * 最近用过的不同工作区。
     *
     * 从会话列表里取：会话自带绑定的工作区，按最近更新时间排，去重后取前几个。
     * 只保留目录仍然存在的——工作区被删掉后再列出来，点进去只会报错。
     */
    internal fun recentWorkspaces(limit: Int = 3): List<String> =
        zc.sessions
            .sortedByDescending { it.updatedAt }
            .mapNotNull { it.workspacePath?.takeIf { p -> p.isNotBlank() } }
            .distinct()
            .filter { File(it).isDirectory }
            .take(limit)

    /** 新会话的目录浏览：复用会话改绑用的同一个目录选择器。 */
    internal fun showWorkspaceBrowseSheet() {
        if (isFinishing || isDestroyed) return
        val sheet = ComposeCodaSheet(this).compact().title("选择工作区").subtitle("绑定到已有的目录")
        DirectoryPicker.attachTo(sheet, this, "选择工作区目录", Workspaces.root(this)) { picked ->
            selectWorkspace(picked.absolutePath)
        }
        sheet.show()
    }

    /** 选定新会话要用的工作区；传 null 表示清掉选择、回到未选状态。 */
    internal fun selectWorkspace(path: String?) {
        // 路径校验放在唯一入口：最近的列表过滤过，但浏览与新建都可能传进一个文件路径。
        if (path != null && !File(path).isDirectory) {
            snack("这个路径不是目录，不能作为工作区")
            return
        }
        composerWorkspace = path
        ui.creatingWorkspace = false
        syncHeaderPill()
        updateSendAvailability()
        if (path != null) {
            // 选完工作区把焦点交给输入框，用户可以直接开始写。
            runCatching { ui.inputFocus.requestFocus() }
            uiHandler.post { ui.keyboard?.show() }
        }
    }

    /** 点「创建工作区」后，原地换成输入框并自动聚焦（不另开弹层）。 */
    internal fun beginCreateWorkspace() {
        ui.creatingWorkspace = true
    }

    /** 在工作区根下建一个同名子目录，建成后直接选中它。 */
    internal fun createWorkspace(rawName: String) {
        val name = rawName.trim()
        val bad =
            when {
                name.isEmpty() -> "名称不能为空"
                name == "." || name == ".." -> "名称不能是 . 或 .."
                name.contains('/') || name.contains('\u0000') -> "名称不能包含 / 等路径字符"
                else -> null
            }
        if (bad != null) {
            snack(bad)
            return
        }
        val target = File(Workspaces.root(this), name)
        if (target.exists()) {
            // 同名的是文件而不是目录：不能当成工作区选中，否则内核初始化会在发送时才报错。
            if (!target.isDirectory) {
                snack("同名文件已存在，请换一个名称")
                return
            }
            // 目录已在：直接选中，不报错。多数情况是之前建过、又被删了会话。
            selectWorkspace(target.absolutePath)
            return
        }
        val ok = runCatching { target.mkdirs() }.getOrDefault(false)
        if (!ok) {
            snack("创建工作区失败")
            return
        }
        selectWorkspace(target.absolutePath)
        // 建完就能直接说话：焦点交给下方输入框，用户不必再点一下。
        runCatching { ui.inputFocus.requestFocus() }
        uiHandler.post { ui.keyboard?.hide() }
    }

    /**
     * 发送按钮的可用状态。
     *
     * 只有只读态（核心未就绪、看的是本地缓存）才置灰：未选工作区不再拦发送
     * （#1098），首次发送会自动落到临时工作区，用户不必先想「代码放哪」。
     */
    private fun updateSendAvailability() {
        ui.sendEnabled = !zc.cacheOnly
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
            updateSwipeIntercept()
            return
        }
        ui.modelPanelOpen = true
        ui.modelPanelModels = false
        ui.strengthLevel = controllerStrengthIndex()
        ui.strengthHint = false
        ui.modelRevision++
        ensureModelOptions()
        updateSwipeIntercept()
    }

    /** 按当前状态刷新胶囊文案：运行位置固定为本机，胶囊始终显示模型。 */
    internal fun syncHeaderPill() {
        // 有暂缓请求时胶囊显示待处理数（#745）：这是提示条之外的持久可见
        // 指示，点它就重新弹出继续处理入口。
        if (deferredRequests.isNotEmpty()) {
            ui.headerPill = "待确认 ${deferredRequests.size} 个请求"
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
        val service = "$packageName/com.coda.mobileui.core.PhoneAccessibilityService"
        com.coda.mobileui.core.ShizukuShell
            .enableAccessibility(service)
    }

    /**
     * 是否处于「刚点新对话、还没建会话」的待建态。
     *
     * 这时旧会话可能还开着，但用户面对的是新对话，所以运行位置与发送门禁
     * 都按「没有会话」处理，等首次发送时再真正 session/create。
     */
    private var pendingNewSession = false

    // ------------------------------------------------------------ 演示会话 / 空态

    /** 演示会话（恢复旧草稿 id 时使用）：切换顶栏模型/强度并显示它的消息。 */
    private fun showConversation(conversation: DrawerConversation) {
        ui.demoConversation = conversation
        ui.chatVisible = true
        // 顶栏模型与思考强度跟随该会话（每条会话各自独立）
        modelPillLabel = conversation.model
        syncHeaderPill()
        ui.strengthLevel = conversation.strength
        currentConversationId = conversation.id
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
