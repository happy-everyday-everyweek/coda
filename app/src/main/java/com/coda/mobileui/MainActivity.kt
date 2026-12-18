package com.coda.mobileui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.BrowserControl
import com.coda.mobileui.core.GitHub
import com.coda.mobileui.core.GitWorkspace
import com.coda.mobileui.core.SendModes
import com.coda.mobileui.core.SilentUpdater
import com.coda.mobileui.core.TempWorkspace
import com.coda.mobileui.core.UpdateChecker
import com.coda.mobileui.core.UpdateInstaller
import com.coda.mobileui.core.WebUiHost
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZModelLevel
import com.coda.mobileui.core.ZParse
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.core.ZWorkflowActor
import com.coda.mobileui.core.ZWorkflowKit
import com.coda.mobileui.core.ZWorkflowLive
import com.coda.mobileui.core.ZWorkflowPhase
import com.coda.mobileui.workspace.DirectoryPicker
import com.coda.mobileui.workspace.WorkspaceActivity
import com.coda.mobileui.workspace.WorkspaceGestureAction
import com.coda.mobileui.workspace.WorkspaceGesturePolicy
import com.google.android.material.snackbar.Snackbar
import java.io.File

/** 会话状态：Working 用灰、待您操作（含错误）用黄、已完成未读用绿、已读则整行不显示。 */
private enum class ConvStatus { WORKING, WAITING, DONE_UNREAD, NONE }

/** 关联 PR 的状态。 */
private enum class PrState { OPEN, CLOSED, MERGED }

/** 工具调用状态。 */
private enum class ToolState { RUNNING, DONE, FAILED }

/**
 * 一次工具调用。工具集合按 zCode 内核惯用的通用集（Bash / Read / Write / Edit /
 * Glob / Grep / Task / TodoWrite / WebFetch 等）；内核目前是预编译库，拿到正式清单后可整体替换。
 */
private data class ToolCall(
    val name: String,
    val summary: String,
    val state: ToolState = ToolState.DONE,
    val result: String? = null,
)

/** 变更摘要里的一个文件。 */
private data class ChangedFile(
    val name: String,
    val added: Int,
    val removed: Int,
)

/** 一段改动结束后给出的变更摘要卡片（参考 T3 Code 桌面端）。 */
private data class ChangeSummary(
    val title: String,
    val files: List<ChangedFile>,
)

/** 会话里的一条消息（可以携带工具调用记录与变更摘要）。 */
private data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    val tools: List<ToolCall> = emptyList(),
    val changes: ChangeSummary? = null,
)

/** 抽屉排序用的会话条目：本机或缓存设备。 */
private data class DrawerSessionEntry(
    val session: ZSessionInfo,
    val deviceId: String,
    val deviceLabel: String?,
    val cached: Boolean,
)

/** 抽屉里的历史会话：每条会话持有自己的消息、工具调用、模型与强度（为接后端预留）。 */
private data class DrawerConversation(
    val id: String,
    val title: String,
    val status: ConvStatus,
    val branch: String,
    val addedChars: Int = 0,
    val removedChars: Int = 0,
    val prNumber: Int? = null,
    val prState: PrState? = null,
    val messages: List<ChatMessage> = emptyList(),
    val model: String = "GLM-4.6",
    val strength: Int = 2,
)

/**
 * Coda 主界面：真实运行时客户端。
 * 会话、消息、模型与工具调用均来自本地 zcode app-server（stdio 子进程）。
 */
class MainActivity : BaseActivity() {
    /** 聊天正文的左边距：AI 文本、工具组、思考块共用同一条对齐线（OCR low #827）。 */
    private val chatInset: Int by lazy { resources.getDimensionPixelSize(R.dimen.chat_inset_start) }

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

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var inputMessage: MarkdownEditText
    private lateinit var emptyState: View
    private lateinit var chatView: View

    /** 真实运行时控制器（核心进程 + 协议）。 */
    private val zc by lazy { ZController.get(this) }

    /** 会话状态监听器（随 Activity 生命周期注册/移除）。 */
    private var zListener: ZController.Listener? = null

    /** 流式文本缓冲：assistantMessageId → 累计文本。 */
    private val liveText = HashMap<String, StringBuilder>()

    /** 流式思考缓冲：assistantMessageId → 累计思考文本。 */
    private val liveReasoning = HashMap<String, StringBuilder>()

    /** 当前渲染中的消息正文：messageId → TextView。 */
    private val messageViews = HashMap<String, TextView>()

    /** 当前渲染中的思考块正文：messageId → TextView。 */
    private val reasoningViews = HashMap<String, TextView>()

    /** 思考块折叠状态：messageId → 是否收起（缺省收起）。 */
    private val reasoningCollapsed = HashMap<String, Boolean>()

    /** 哪些消息的工具组被手动展开：整棵聊天树重建时要恢复，不能自己收回去。 */
    private val expandedToolGroups = HashSet<String>()

    /** 思考开始时间：messageId → 首个思考增量到达的毫秒时间戳。 */
    private val reasoningStart = HashMap<String, Long>()

    /** 思考结束时间：messageId → 完成态首次渲染的毫秒时间戳。 */
    private val reasoningDone = HashMap<String, Long>()

    /** 当前回合开始时间，用于“正在生成”指示的连续相位与计时。 */
    private var runningSince: Long? = null

    /** 最近一次发送消息的时刻（思考/生成计时从这一刻起算）。 */
    private var lastSendAt = 0L

    /** 待办条目上次状态（按内容记录），用于列表重建时正确播放状态切换动画。 */
    private val todoStatusCache = HashMap<String, String>()

    /** 待发送附件（选择后复制到缓存目录，发送时随消息携带）。 */
    private data class PendingAttach(
        val path: String,
        val name: String,
        val mime: String,
        val sizeBytes: Long,
    )

    private val pendingAttachments = mutableListOf<PendingAttach>()
    private var attachScroll: View? = null
    private var attachChips: LinearLayout? = null

    /** 附件选择器（SAF 多选，任意类型）。 */
    private val attachPicker =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .OpenMultipleDocuments(),
        ) { uris ->
            uris?.forEach { uri -> importAttachment(uri) }
        }

    /** UI 线程 Handler（流式刷新节流用）。 */
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    /** 斜杠命令建议条。 */
    private var slashPanel: View? = null

    /**
     * 输入框上方的宠物条。
     *
     * 它只做一件事：把"内核现在在干什么"翻译成一只小家伙的表情和一句话。
     * 状态来源只有两处——ZController 的 stateChanged 与工具部件状态，
     * 所以不需要额外的轮询。
     */
    private var petBar: PetBar? = null

    /** 上一次喂给宠物的动作标签，用来避免同一句话反复触发重播。 */
    private var petActivity: String = ""

    /** 上一回合是否在跑，用来判断"刚结束"这一刻。 */
    private var petWasRunning = false

    /** 运行期的宠物对表拍子（只在 zc.running 时循环）。 */
    private val petTick = Runnable { syncPet() }

    /**
     * 内核当前挂起的权限请求对应的工具名。
     *
     * 内核推权限请求时并不知道具体是哪个工具在排队（消息列表可能还没更新），
     * 所以这里单独记一份，作为"等你确认"最可靠的来源；用户处理完就清空。
     */
    private var pendingPermissionName: String? = null

    /** 当前思考强度档位（0=轻度 … 4=Max），面板重建后保持。 */
    private var strengthLevel = 0

    /** 历史会话（静态演示）：覆盖 Working、待您操作、已完成未读、已读完成四种状态与三种 PR 状态。 */
    private val conversations =
        listOf(
            DrawerConversation(
                id = "conv-1",
                title = "修复深色模式下的对比度问题",
                status = ConvStatus.WORKING,
                branch = "fix/dark-contrast",
                model = "GLM-4.6",
                strength = 3,
                messages =
                    listOf(
                        ChatMessage(true, "深色模式下设置页的次级文字对比度偏低，帮我查一下。"),
                        ChatMessage(
                            false,
                            "我先定位一下颜色定义。",
                            tools = listOf(ToolCall("Grep", "colorOnSurfaceVariant · res/values-night")),
                        ),
                        ChatMessage(
                            false,
                            "找到了，在 values-night 里，现在核对对比度数值。",
                            tools = listOf(ToolCall("Read", "res/values-night/colors.xml · 37 行")),
                        ),
                        ChatMessage(
                            false,
                            "按结果需要提高一档，改完跑一次构建。",
                            tools = listOf(ToolCall("Bash", "./gradlew assembleDebug", ToolState.RUNNING)),
                            changes =
                                ChangeSummary(
                                    title = "1 个文件变更",
                                    files = listOf(ChangedFile("res/values-night/colors.xml", 2, 2)),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-2",
                title = "重构会话存储模块",
                status = ConvStatus.WAITING,
                branch = "refactor/session-store",
                model = "GLM-4.6-Air",
                strength = 2,
                messages =
                    listOf(
                        ChatMessage(true, "把会话存储抽成独立模块，先给出改动范围。"),
                        ChatMessage(
                            false,
                            "依赖已梳理完，等你确认后开始改。",
                            tools =
                                listOf(
                                    ToolCall("Glob", "src/main/java/**/session/*.kt"),
                                    ToolCall("Agent", "分析会话读写路径", ToolState.DONE, "3 处调用、2 个测试"),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-3",
                title = "设计移动端布局方案",
                status = ConvStatus.DONE_UNREAD,
                branch = "design/mobile-layout",
                addedChars = 123_000,
                removedChars = 100_000,
                prNumber = 15,
                prState = PrState.OPEN,
                model = "GLM-4.6",
                strength = 4,
                messages =
                    listOf(
                        ChatMessage(true, "按参考图把设置页的分组卡片形状做出来。"),
                        ChatMessage(
                            false,
                            "先看它的实现。",
                            tools = listOf(ToolCall("WebFetch", "lawnchair 16-dev · PreferenceGroup.kt")),
                        ),
                        ChatMessage(
                            false,
                            "照它的做法改形状。",
                            tools = listOf(ToolCall("Edit", "SettingsViewBuilder.kt")),
                        ),
                        ChatMessage(
                            false,
                            "改完跑构建验证。",
                            tools =
                                listOf(
                                    ToolCall("Bash", "./gradlew assembleDebug", ToolState.DONE, "BUILD SUCCESSFUL"),
                                ),
                            changes =
                                ChangeSummary(
                                    title = "3 个文件变更",
                                    files =
                                        listOf(
                                            ChangedFile("res/layout/view_strength_card.xml", 118, 152),
                                            ChangedFile("StrengthSliderView.kt", 246, 0),
                                            ChangedFile("MainActivity.kt", 92, 31),
                                        ),
                                ),
                        ),
                    ),
            ),
            DrawerConversation(
                id = "conv-4",
                title = "编写 MCP 工具接入文档",
                status = ConvStatus.NONE,
                branch = "docs/mcp-tools",
                model = "GLM-4.6",
                strength = 2,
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
        setContentView(R.layout.activity_main)

        drawerLayout = findViewById(R.id.drawer_layout)
        inputMessage = findViewById(R.id.input_message)
        inputMessage.renderEnabled = SettingsStore.get(this).inputMarkdownPreview
        // 焦点或文本变化时同步手势拦截状态（失焦/清空后立即恢复手势）
        inputMessage.setOnFocusChangeListener { _, _ -> updateSwipeIntercept() }
        inputMessage.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) = Unit

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) = Unit

                override fun afterTextChanged(s: android.text.Editable?) {
                    updateSwipeIntercept()
                    updateSlashPanel()
                }
            },
        )
        emptyState = findViewById(R.id.empty_state)
        chatView = findViewById(R.id.chat_view)
        // 首帧也走统一空态渲染：核心启动/解包期间同样能选择或创建工作区。
        showEmptyState()
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (showingSearch) {
                        hideSearchPage()
                        return
                    }
                    if (showingBot) {
                        hideBotPage()
                        return
                    }
                    if (showingSettings || showingBot) {
                        hideSettingsPage()
                        return
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            },
        )
        // 初始态：键盘还没弹，胶囊先是「运行位置」，键盘一显出来就切模型（#1099）。
        syncHeaderPill()
        applyWideLayout()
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
        com.coda.mobileui.core.Bg.run {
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
                                    com.coda.mobileui.core.AppLog
                                        .w("Coda", "OAuth 网关地址更新后重启内核失败：$msg")
                                }
                            }
                        }
                    }
                }
            }
        }
        updateSendAvailability()
        setupSendMode()
        attachScroll = findViewById(R.id.attach_scroll)
        attachChips = findViewById(R.id.attach_chips)
        findViewById<View>(R.id.btn_attach).setOnClickListener {
            attachPicker.launch(arrayOf("*/*"))
        }
        // 全面屏 insets：顶部状态栏、底部导航栏/键盘、抽屉
        findViewById<View>(R.id.composer_container).applyBottomInsetWithIme()
        findViewById<View>(R.id.drawer_scroll).applyDrawerInset(8)
        // 跟踪输入法可见性：收起即视为失焦，右滑手势立刻恢复
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val visible =
                insets.isVisible(
                    androidx.core.view.WindowInsetsCompat.Type
                        .ime(),
                )
            if (visible != imeVisible) {
                imeVisible = visible
                updateSwipeIntercept()
                // 键盘显隐是胶囊切换上下文的信号（#1099）：焦点监听器收不到
                // 「按返回键收起键盘」这件事，只能靠这里。
                refreshPillContext()
            }
            insets
        }
        // 顶栏避让顶部状态栏与挖孔：沉浸式下 WindowInsets 会返回 0，所以固定留出状态栏高度。
        findViewById<View>(R.id.top_bar).apply {
            val bar = topSafeInset()
            layoutParams = layoutParams.apply { height = dp(56) + bar }
            setPadding(paddingStart, bar, paddingEnd, 0)
        }

        // 抽屉被直接收起（返回键、点空白、手势）时把全屏状态复位，保证下次打开仍是半屏
        drawerLayout.addDrawerListener(
            object : DrawerLayout.SimpleDrawerListener() {
                override fun onDrawerSlide(
                    drawerView: View,
                    slideOffset: Float,
                ) {
                    // 参考 dsh-Go 的抽屉开合：位移全程跟手，主内容只做轻微让位，
                    // 不做缩放/淡出——那会在滑动中途改变层级观感。
                    val shift = dp(24) * slideOffset
                    findViewById<View>(R.id.main_content)?.translationX = shift
                }

                override fun onDrawerClosed(drawerView: View) {
                    findViewById<View>(R.id.main_content)?.translationX = 0f
                    resetDrawerToCompact()
                }

                override fun onDrawerOpened(drawerView: View) {
                    // 落位后把位移归零交给布局自己，避免后续窗口变化把内容顶偏。
                    findViewById<View>(R.id.main_content)?.translationX = 0f
                }
            },
        )

        findViewById<ImageButton>(R.id.btn_menu).setOnClickListener {
            drawerLayout.openDrawer(Gravity.LEFT)
        }

        findViewById<LinearLayout>(R.id.header_pill).setOnClickListener {
            // 有暂缓请求时胶囊先当「继续处理」入口（#745）：Snackbar 可被
            // 滑走/顶掉，宠物条已迁去 Personal Agent 页，这里是不依赖
            // 提示条存活的持久入口。队列空才走双态选择。
            if (deferredRequests.isNotEmpty()) {
                showDeferredSnackbar()
            } else if (pillShowsRunTarget) {
                // 双态跟着输入框焦点走（#1099）：收起键盘时是运行位置，聚焦打字时是模型。
                toggleRunTargetPanel()
            } else {
                toggleModelPanel()
            }
        }
        findViewById<LinearLayout>(R.id.header_pill).setOnLongClickListener {
            // 模型面板始终有入口：运行位置态时长按也能改模型。
            toggleModelPanel()
            true
        }

        // 点击面板以外的区域收起面板
        findViewById<View>(R.id.model_panel_scrim).setOnClickListener {
            if (runTargetPanelOpen) toggleRunTargetPanel() else toggleModelPanel()
        }

        findViewById<ImageButton>(R.id.btn_workspace).setOnClickListener {
            openWorkspace()
        }

        buildDrawer()
        refreshPairedDevices()
        // 宠物动画已迁到 Personal Agent 页面，Coding Agent 会话不再创建宠物栏。
        findViewById<android.view.View>(R.id.pet_bar_host)?.visibility = android.view.View.GONE
        attachZController()
        requestStoragePermissionIfNeeded()

        // 打开后自动聚焦输入框并唤起键盘（双重保险：部分系统首帧会吞掉第一次请求）
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        inputMessage.requestFocus()
        inputMessage.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(inputMessage, InputMethodManager.SHOW_IMPLICIT)
        }, 250)
        inputMessage.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            if (imm != null && !imm.isActive(inputMessage)) {
                imm.showSoftInput(inputMessage, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 700)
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
        inputMessage.postDelayed({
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
     * 就退回「下载并安装」——两种情况共用一个函数，靠 [readyFile] 区分。
     */
    private fun showUpdatePrompt(r: UpdateChecker.Result) {
        val sizeMb = if (r.apkSize > 0) "%.1f MB".format(r.apkSize / 1024.0 / 1024.0) else "未知大小"
        // readyFile 已经按 Ready.usable() 过滤过（存在且非空），这里不必再判一遍。
        val ready = SilentUpdater.readyFile
        val sheet =
            CodaSheet(this)
                .title(if (ready != null) "新版本已就绪" else "发现新版本")
                .subtitle("${r.versionName} · $sizeMb")

        // 先设按钮再 refresh：CodaSheet 的页脚只在 show/refresh 时构建。
        if (ready != null) {
            sheet.primaryAction("立即安装") { s ->
                // 已经下好了，直接交给安装器，不必再走一遍下载与校验。
                val ok = UpdateInstaller.install(this, ready)
                s.refreshContent { col ->
                    col.addView(
                        updateBodyText(
                            if (ok) {
                                "已交给系统安装器，按提示完成安装。"
                            } else {
                                "无法拉起安装器：请允许本应用「安装未知应用」。"
                            },
                        ),
                    )
                }
            }
        } else {
            sheet.primaryAction("下载并安装") { startUpdate(r, it) }
        }
        sheet.secondaryAction("以后再说") { it.dismiss() }
        sheet.content { col ->
            if (ready != null) {
                col.addView(updateBodyText("更新包已在后台下载完成并通过校验，点「立即安装」即可。"))
            }
            if (UpdateChecker.channel == "dev") {
                // dev 包由仓库内公开口令的密钥签名，签名本身不构成防线，必须让用户知道。
                col.addView(
                    updateBodyText(getString(R.string.dev_signature_warning)),
                )
            }
            if (r.crossesChannel) {
                col.addView(
                    updateBodyText(
                        "这是${r.candidateChannelLabel}，当前安装的是${UpdateChecker.channelLabel}。" +
                            "两个渠道可以互相覆盖，装完不会丢数据。",
                    ),
                )
            }
            if (r.notes.isNotBlank()) {
                col.addView(updateBodyText(r.notes.replace("\r", "").take(400)))
            }
        }
        sheet.show()
    }

    /** 在途更新下载的取消句柄（#776）：onDestroy 与卡片 dismiss 都会触发。 */
    private var updateDownloadCancel: com.coda.mobileui.core.Downloader.Cancel? = null

    private fun updateBodyText(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            // 用 TypedValue.resolveAttribute 读 colorOnSurfaceVariant：
            // 避免 MaterialColors 的泛型重载在纯 View 上下文里推不出类型（上一轮踩过）。
            val tv = android.util.TypedValue()
            if (theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant, tv, true)) {
                setTextColor(tv.data)
            } else {
                setTextColor(0xFF888888.toInt())
            }
            // 行距按密度换算；无上下文工具函数，直接用 density 折算。
            setLineSpacing(4f * resources.displayMetrics.density, 1f)
        }

    /** 下载并安装更新。下载走 AssetFetcher，带镜像测速与哈希校验。 */
    private fun startUpdate(
        r: UpdateChecker.Result,
        sheet: CodaSheet,
    ) {
        val activity = this
        // 取消接线（#776）：关掉卡片或销毁 Activity 都要停掉镜像循环，
        // 否则用户退出后几十 MB 的下载还在后台继续跑。
        // 二次点击先把上一轮取消（OCR r9 medium）：字段被覆盖后旧循环
        // 就再也没人能停。onDismiss 是叠加链，闭包只认自己那轮的 cancel，
        // 且幂等——旧链残留触发时不会误伤新一轮。
        updateDownloadCancel?.cancel()
        val cancel =
            com.coda.mobileui.core.Downloader
                .Cancel()
        updateDownloadCancel = cancel
        sheet.onDismiss { cancel.cancel() }
        var panel: ProgressLogView? = null
        // 进度行原地更新：下载回调几百次，每次追加会把前面步骤挤掉。
        var progressLine: android.widget.TextView? = null

        sheet.refreshContent { col ->
            panel = ProgressLogView(activity)
            col.addView(panel.view)
            panel.append("开始下载 ${r.versionName}", emphasis = true)
        }
        Bg.run {
            val file =
                UpdateInstaller.download(
                    activity,
                    r,
                    cancel = cancel,
                    onProgress = { done, total ->
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        val mb = "%.1f/%.1f MB".format(done / 1024.0 / 1024.0, total / 1024.0 / 1024.0)
                        runOnUiThread {
                            val text = "下载中 $pct%（$mb）"
                            val line = progressLine
                            if (line != null && line.parent != null) {
                                line.text = text
                            } else {
                                panel?.append(text)
                                progressLine = panel?.lastLine()
                            }
                        }
                    },
                    onLog = { msg ->
                        runOnUiThread {
                            progressLine = null
                            panel?.append(msg)
                        }
                    },
                )
            runOnUiThread {
                panel?.finish()
                if (file == null) {
                    panel?.append("下载失败：可稍后重试，或到 Release 页面手动下载。", emphasis = true)
                } else if (UpdateInstaller.install(activity, file)) {
                    panel?.append("已交给系统安装器，按提示完成安装。", emphasis = true)
                } else {
                    panel?.append("无法拉起安装器：请允许本应用「安装未知应用」。", emphasis = true)
                }
            }
        }
    }

    /** 抽屉内容：新对话、设置，以及历史会话列表。 */
    private fun buildDrawer() {
        val container = findViewById<LinearLayout>(R.id.drawer_content)
        val inflater = LayoutInflater.from(this)
        container.removeAllViews()

        val actions =
            LinearLayout(this).apply {
                tag = "drawer_actions"
                orientation = LinearLayout.VERTICAL
            }
        actions.addView(
            createActionRow(inflater, actions, R.drawable.ic_new_chat, R.string.nav_new_chat) {
                inputMessage.text?.clear()
                drawerLayout.closeDrawer(Gravity.LEFT)
                hideSettingsPage()
                hideBotPage()
                liveText.clear()
                messageViews.clear()
                liveReasoning.clear()
                reasoningViews.clear()
                reasoningCollapsed.clear()
                reasoningStart.clear()
                reasoningDone.clear()
                runningSince = null
                // 新对话不立刻建会话：先回到空态选运行位置，选定后由首次发送建会话。
                pendingNewSession = true
                composerWorkspace = null
                showEmptyState()
                syncHeaderPill()
                updateSendAvailability()
            },
        )
        val botProfile =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
        val botRow =
            createActionRow(inflater, actions, R.drawable.ic_ring, botProfile.name) {
                // 与会话、设置同级：只在内容区换页，不新开页面。
                drawerLayout.closeDrawer(Gravity.LEFT)
                hideSettingsPage()
                showBotPage()
            }
        botRow.tag = "drawer_bot"
        actions.addView(
            botRow,
            LinearLayout
                .LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) },
        )
        // 新对话与设置之间的间隔比「历史列表与动作项」再小一半。
        actions.addView(
            createActionRow(inflater, actions, R.drawable.ic_settings, R.string.nav_settings) {
                openSettingsPage()
            },
            LinearLayout
                .LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(2) },
        )
        container.addView(
            actions,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // 真实会话列表（由 renderDrawerSessions 注入，tag = sessions_host）
        renderDrawerSessions()
        // 全屏态的抽屉内容与半屏内容同属一个面板：展开时切换，而不是再叠一层页面
        (findViewById<View>(R.id.nav_view) as? ViewGroup)?.let { host ->
            host.findViewWithTag<View>("drawer_full")?.let { host.removeView(it) }
            fullDrawer = buildFullDrawer().also { host.addView(it) }
        }
    }

    private fun createActionRow(
        inflater: LayoutInflater,
        container: LinearLayout,
        iconRes: Int,
        titleRes: Int,
        onClick: () -> Unit,
    ): View = createActionRow(inflater, container, iconRes, getString(titleRes), onClick)

    private fun createActionRow(
        inflater: LayoutInflater,
        container: LinearLayout,
        iconRes: Int,
        title: CharSequence,
        onClick: () -> Unit,
    ): View =
        inflater.inflate(R.layout.view_drawer_action, container, false).apply {
            findViewById<ImageView>(R.id.action_icon).setImageResource(iconRes)
            findViewById<TextView>(R.id.action_title).text = title
            setOnClickListener {
                onClick()
                drawerLayout.closeDrawer(Gravity.LEFT)
            }
        }

    // 展开／收起模型选择面板（不使用弹窗）。

    // 当前是否停留在设置页（配置变更后需要恢复）。
    private var showingSettings = false

    /** 是否停留在 Bot 页：它与会话、设置同级，只占用内容区。 */
    private var showingBot = false
    private var botPage: com.coda.mobileui.personal.CodaBotPage? = null

    /** 是否停留在会话搜索页：与设置页、Bot 页一样只占用内容区。 */
    private var showingSearch = false
    private var searchPage: SessionSearchPage? = null
    private var shizukuPermissionListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null

    /** 当前选中的会话 id（同样在配置变更后恢复）。 */
    private var currentConversationId: String? = null

    /** 重建时会话列表可能还没到：记住待恢复的 id，等下一次状态刷新再补上。 */
    private var pendingRestoreConversationId: String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHOWING_SETTINGS, showingSettings)
        outState.putBoolean(KEY_SHOWING_BOT, showingBot)
        outState.putBoolean(KEY_SHOWING_SEARCH, showingSearch)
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

    /** 长按发送按钮浮出的模式条，以及当前选中的发送模式。 */
    private var sendModeView: SendModeView? = null

    /** 当前选中的发送模式（默认 Build）。 */
    private var sendModeIndex = 1
    private var pendingLongPress: Runnable? = null

    /**
     * 复刻参考交互：长按发送按钮浮出模式条（Chat / Build / Yolo），
     * 手指上下移动切换，松手即按该模式发送；轻点仍然是直接发送。
     */
    private fun setupSendMode() {
        val host = chatView.parent as? ViewGroup ?: return
        val mode = SendModeView(this)
        // 挂在 Activity 根容器上：层级高于输入区，不会被输入框遮挡
        val overlayHost = findViewById<View>(android.R.id.content) as? ViewGroup ?: host
        overlayHost.addView(
            mode,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        // 位置在显示时按发送按钮实时计算，这里先占位
        (mode.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        sendModeView = mode
        mode.onSelectionChanged = { sendModeIndex = it }
        val send = findViewById<View>(R.id.btn_send)
        // 回到起点时把发送按钮换成取消态，用户能看出松手不会发。
        mode.onCancelStateChanged = { cancelling ->
            send.setBackgroundResource(if (cancelling) R.drawable.bg_send_cancel_active else R.drawable.btn_send_bg)
        }
        send.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sendModeIndex = defaultSendModeIndex()
                    mode.setSelected(sendModeIndex)
                    mode.beginDrag(event.x, event.y)
                    val runnable =
                        Runnable {
                            pendingLongPress = null
                            setBackdropBlur(true)
                            showModeStrip(mode)
                        }
                    pendingLongPress = runnable
                    view.postDelayed(runnable, 360)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (mode.visibility == View.VISIBLE) mode.updateDrag(event.x, event.y)
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pendingLongPress?.let { view.removeCallbacks(it) }
                    pendingLongPress = null
                    val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
                    if (mode.visibility == View.VISIBLE) {
                        // 手指回到起点，或系统取消了这次手势（来电、通知栏下拉、父容器拦截）：
                        // 只收起模式条，不发送。
                        val abort = cancelled || mode.isCancelling
                        mode.hide()
                        restoreSendIcon()
                        setBackdropBlur(false)
                        if (!abort) sendMessage(SendModeView.MODES[sendModeIndex])
                    } else if (!cancelled) {
                        sendMessage(SendModeView.MODES[defaultSendModeIndex()])
                    }
                    true
                }

                else -> {
                    false
                }
            }
        }
    }

    /** 模式条浮出时让背景真正虚化：内容区截图 → 降采样 → 多次盒式模糊 → 覆盖显示，所有版本一致。 */
    private fun setBackdropBlur(enabled: Boolean) {
        // 只虚化对话内容区：发送按钮（长按期间显示为叉）与输入区保持清晰，
        // 使叉与模式条（点）处于同一视觉层级。
        val content = findViewById<View>(R.id.content_area) ?: return
        if (!enabled) {
            blurRequested = false
            clearBlurOverlay()
            return
        }
        val w = content.width
        val h = content.height
        if (w <= 0 || h <= 0) return
        blurRequested = true
        val full =
            runCatching {
                android.graphics.Bitmap
                    .createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                    .also { content.draw(android.graphics.Canvas(it)) }
            }.getOrNull() ?: return
        // 降采样与逐像素模糊放后台：百万级整数运算放在长按回调里会直接掉帧。
        Bg.run {
            val small =
                runCatching {
                    android.graphics.Bitmap.createScaledBitmap(
                        full,
                        (w / 8).coerceAtLeast(1),
                        (h / 8).coerceAtLeast(1),
                        true,
                    )
                }.getOrNull()
            full.recycle()
            if (small == null) return@run
            val blurred = runCatching { blurBitmap(small, 3) }.getOrNull()
            small.recycle()
            if (blurred == null) return@run
            runOnUiThread {
                if (!blurRequested) {
                    blurred.recycle()
                    return@runOnUiThread
                }
                val overlay = ensureBlurOverlay(content)
                clearBlurBitmap(overlay)
                overlay.setImageBitmap(blurred)
                overlay.visibility = View.VISIBLE
            }
        }
    }

    private var blurOverlay: ImageView? = null
    private var blurRequested = false

    private fun ensureBlurOverlay(content: View): ImageView =
        blurOverlay ?: ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            // 挂在内容区内部最上层：精确覆盖内容区，且位于其他内容之上
            (content as? ViewGroup)?.addView(
                this,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            blurOverlay = this
        }

    private fun clearBlurBitmap(overlay: ImageView) {
        val old = (overlay.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        overlay.setImageDrawable(null)
        if (old != null && !old.isRecycled) old.recycle()
    }

    private fun clearBlurOverlay() {
        val overlay = blurOverlay ?: return
        clearBlurBitmap(overlay)
        overlay.visibility = View.GONE
    }

    /** 三次盒式模糊近似高斯，不依赖任何图形库。 */
    private fun blurBitmap(
        source: android.graphics.Bitmap,
        radius: Int,
    ): android.graphics.Bitmap {
        if (radius < 1) return source
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return source
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        fun boxBlur(horizontal: Boolean) {
            val span = radius * 2 + 1
            val limit = if (horizontal) width else height
            val other = if (horizontal) height else width
            for (line in 0 until other) {
                var sumA = 0
                var sumR = 0
                var sumG = 0
                var sumB = 0
                for (i in -radius..radius) {
                    val idx = i.coerceIn(0, limit - 1)
                    val p = if (horizontal) pixels[line * width + idx] else pixels[idx * width + line]
                    sumA += (p ushr 24) and 0xFF
                    sumR += (p ushr 16) and 0xFF
                    sumG += (p ushr 8) and 0xFF
                    sumB += p and 0xFF
                }
                for (i in 0 until limit) {
                    val value =
                        ((sumA / span) shl 24) or ((sumR / span) shl 16) or
                            ((sumG / span) shl 8) or (sumB / span)
                    if (horizontal) pixels[line * width + i] = value else pixels[i * width + line] = value

                    val addIdx = (i + radius + 1).coerceAtMost(limit - 1)
                    val subIdx = (i - radius).coerceAtLeast(0)
                    val add = if (horizontal) pixels[line * width + addIdx] else pixels[addIdx * width + line]
                    val sub = if (horizontal) pixels[line * width + subIdx] else pixels[subIdx * width + line]
                    sumA += ((add ushr 24) and 0xFF) - ((sub ushr 24) and 0xFF)
                    sumR += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
                    sumG += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
                    sumB += (add and 0xFF) - (sub and 0xFF)
                }
            }
        }

        repeat(3) {
            boxBlur(true)
            boxBlur(false)
        }
        return android.graphics.Bitmap.createBitmap(
            pixels,
            width,
            height,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
    }

    /** 发送按钮里的图标（长按期间换成叉）。 */
    private var sendIconView: ImageView? = null

    /**
     * 把模式条摆到发送按钮正上方：点列与按钮中心对齐，
     * 最下方那个点到按钮中心的距离等于点与点之间的行距（整体等距）。
     */
    private fun showModeStrip(mode: SendModeView) {
        val host = mode.parent as? View ?: return
        val send = findViewById<View>(R.id.btn_send)

        // 长按期间按钮显示为叉（缩放过渡，避免生硬切换）
        (send as? ViewGroup)?.let { group ->
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is ImageView) {
                    sendIconView = child
                    child
                        .animate()
                        .scaleX(0.6f)
                        .scaleY(0.6f)
                        .setDuration(Motion.QUICK)
                        .withEndAction {
                            child.setImageResource(R.drawable.ic_close_lucide)
                            child
                                .animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(Motion.QUICK)
                                .start()
                        }.start()
                }
            }
        }

        val sendLoc = IntArray(2)
        val hostLoc = IntArray(2)
        mode.post {
            send.getLocationOnScreen(sendLoc)
            host.getLocationOnScreen(hostLoc)
            val sendCenterX = sendLoc[0] - hostLoc[0] + send.width / 2f
            val sendCenterY = sendLoc[1] - hostLoc[1] + send.height / 2f

            val lp = mode.layoutParams as FrameLayout.LayoutParams
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = (sendCenterX - mode.dotCenterOffsetFromLeft).toInt()
            lp.topMargin = (sendCenterY - mode.rowStep - mode.bottomDotCenterY).toInt()
            mode.layoutParams = lp
            mode.show()
        }
    }

    /** 松手后把发送按钮的图标还原成箭头（同样带过渡）。 */
    private fun restoreSendIcon() {
        sendIconView?.let { view ->
            view
                .animate()
                .scaleX(0.6f)
                .scaleY(0.6f)
                .setDuration(Motion.QUICK)
                .withEndAction {
                    view.setImageResource(R.drawable.ic_arrow_up)
                    view
                        .animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(Motion.QUICK)
                        .start()
                }.start()
        }
        sendIconView = null
    }

    /** 发送输入框内容：交给运行时；空输入时若正在运行则变成“停止”。 */
    private fun sendMessage(mode: String) {
        val text =
            inputMessage.text
                ?.toString()
                ?.trim()
                .orEmpty()
        // 选中了远端设备：把这一轮交给对方节点的会话页，不落本机运行时。
        if (composerDeviceId != com.coda.mobileui.core.DeviceStore.LOCAL_ID && text.isNotEmpty()) {
            val target = composerDeviceId
            inputMessage.text?.clear()
            hideSettingsPage()
            startActivity(
                android.content
                    .Intent(this, RemoteSessionActivity::class.java)
                    .putExtra(RemoteSessionActivity.EXTRA_DEVICE_ID, target)
                    .putExtra(RemoteSessionActivity.EXTRA_TEXT, text)
                    .putExtra(RemoteSessionActivity.EXTRA_WORKSPACE, composerWorkspace),
            )
            return
        }
        if (text.isEmpty() && pendingAttachments.isEmpty()) {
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
        todoStatusCache.clear()
        maybeAutoScrollToBottom(true)
        zc.send(text, atts) { ok, msg ->
            if (ok) {
                // 只清掉刚发出去的那段文本：发送期间用户新输入的内容要留着。
                if (inputMessage.text?.toString()?.trim() == text) inputMessage.text?.clear()
                // 附件同理，避免把发送过程中新加的文件一起清掉。
                if (buildAttachmentsJson() == atts) {
                    pendingAttachments.clear()
                    renderAttachChips()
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
                val dir = java.io.File(cacheDir, "attach").apply { mkdirs() }
                val safe = name.replace(Regex("[^\\w.\\-\\u4e00-\\u9fa5]"), "_").take(60)
                val dest = java.io.File(dir, System.currentTimeMillis().toString() + "_" + safe)
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("无法读取所选文件")
                val size = if (declaredSize > 0) declaredSize else dest.length()
                runOnUiThread {
                    pendingAttachments += PendingAttach(dest.absolutePath, name, mime, size)
                    renderAttachChips()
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
        if (pendingAttachments.isEmpty()) return null
        val arr = org.json.JSONArray()
        pendingAttachments.forEach { a ->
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

    /** 待发送附件 chips：名称 + 大小 + 移除按钮。 */
    private fun renderAttachChips() {
        val scroll = attachScroll ?: return
        val chips = attachChips ?: return
        chips.removeAllViews()
        if (pendingAttachments.isEmpty()) {
            scroll.visibility = View.GONE
            return
        }
        scroll.visibility = View.VISIBLE
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        pendingAttachments.toList().forEach { att ->
            val chip =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_tool_card)
                    setPadding(dp(10), dp(6), dp(6), dp(6))
                }
            chip.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_file)
                    setColorFilter(neutral)
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
                },
            )
            chip.addView(
                TextView(this).apply {
                    text = att.name
                    textSize = 12f
                    maxWidth = dp(150)
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setPadding(dp(6), 0, dp(4), 0)
                },
            )
            chip.addView(
                TextView(this).apply {
                    text = fmtSize(att.sizeBytes)
                    textSize = 11f
                    setTextColor(neutral)
                },
            )
            chip.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_close_lucide)
                    setColorFilter(neutral)
                    val lp = LinearLayout.LayoutParams(dp(14), dp(14))
                    lp.marginStart = dp(8)
                    layoutParams = lp
                    setOnClickListener {
                        pendingAttachments.remove(att)
                        renderAttachChips()
                    }
                },
            )
            val lp =
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            lp.marginEnd = dp(6)
            chips.addView(chip, lp)
        }
    }

    /** 人类可读的文件大小。 */
    private fun fmtSize(bytes: Long): String =
        when {
            bytes >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
            bytes >= 1024 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }

    /** 用户消息里的附件行：缩略图/图标 + 文件名 + 大小；图片点击全屏预览。 */
    private fun buildAttachmentRow(f: com.coda.mobileui.core.ZPart.FilePart): View {
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        val isImage = f.mime.startsWith("image/")
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_tool_card)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams =
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            gravity = Gravity.END
                            topMargin = dp(2)
                        }
            }
        val thumb =
            ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(R.drawable.ic_file)
                setColorFilter(neutral)
            }
        row.addView(thumb)
        val col =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), 0, 0, 0)
            }
        col.addView(
            TextView(this).apply {
                text = f.filename
                textSize = 13f
                maxWidth = dp(180)
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            },
        )
        col.addView(
            TextView(this).apply {
                val dims = if (isImage && f.width > 0) " · ${f.width}×${f.height}" else ""
                text = fmtSize(f.sizeBytes) + dims
                textSize = 11f
                setTextColor(neutral)
            },
        )
        row.addView(col)
        if (isImage) {
            row.setOnClickListener { openImagePreview(f) }
            loadAttachmentThumb(f, thumb)
        }
        return row
    }

    /** 附件缩略图：本地文件直读；zcode-artifact 引用走 v4/attachment/read 读回。 */
    private fun loadAttachmentThumb(
        f: com.coda.mobileui.core.ZPart.FilePart,
        into: ImageView,
    ) {
        val url = f.url
        if (url.isEmpty()) return
        if (!url.startsWith("zcode-artifact://")) {
            if (java.io.File(url).exists()) {
                Bg.run {
                    val bmp = decodeSampledFile(url, 128)
                    if (bmp != null) {
                        runOnUiThread {
                            into.clearColorFilter()
                            into.setImageBitmap(bmp)
                        }
                    }
                }
            }
            return
        }
        zc.readAttachment(url) { ok, bytes ->
            if (ok && bytes != null) {
                val bmp = decodeSampledBytes(bytes, 128)
                if (bmp != null) {
                    into.clearColorFilter()
                    into.setImageBitmap(bmp)
                }
            }
        }
    }

    /** 图片预览：全屏黑底、点按关闭；数据来源同缩略图。 */
    private fun openImagePreview(f: com.coda.mobileui.core.ZPart.FilePart) {
        fun show(bytes: ByteArray?) {
            if (bytes == null) {
                snack("图片不可用，可能已过期或未妥善保存")
                return
            }
            val bmp =
                try {
                    // 按屏幕尺寸采样：整幅解码大照片会直接 OOM（#676）。
                    val target = maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
                    decodeSampledBytes(bytes, target)
                } catch (_: Throwable) {
                    null
                }
            if (bmp == null) {
                snack("图片解码失败")
                return
            }
            val dlg = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar)
            val iv =
                ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageBitmap(bmp)
                    setOnClickListener { dlg.dismiss() }
                }
            dlg.setContentView(iv)
            dlg.show()
        }
        val url = f.url
        if (url.startsWith("zcode-artifact://")) {
            snack("正在加载图片…")
            zc.readAttachment(url) { ok, bytes -> show(if (ok) bytes else null) }
        } else if (java.io.File(url).exists()) {
            Bg.run {
                val bytes =
                    try {
                        java.io.File(url).readBytes()
                    } catch (_: Throwable) {
                        null
                    }
                runOnUiThread { show(bytes) }
            }
        } else {
            snack("图片不可用，本地文件已清理")
        }
    }

    /** 按目标像素采样解码本地文件（防大图 OOM）。 */
    private fun decodeSampledFile(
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
    private fun decodeSampledBytes(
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
    // ------------------------------------------------------------ 运行时对接

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        botPage?.handleActivityResult(requestCode, resultCode, data)
    }

    override fun onPause() {
        // OCR r12：计数必须与 onResume 成对——onStop 可能在从未 onResume 的实例上
        // 触发（onStart 后即被遮挡 / API 28+ onCreate 里 finish），在 onStop 减计数
        // 会把别的仍在 resumed 的实例误判成后台。onPause 与 onResume 严格配对，
        // 且配置变更时旧实例 onPause 必先于新实例 onResume，无迟到覆盖窗口。
        com.coda.mobileui.core.AutomationScheduler
            .hostPaused()
        super.onPause()
    }

    override fun onStop() {
        // Bot 页在内容区里，按 Home 或切后台不会走 close()：这里把录音收回。
        botPage?.onHostPause()
        super.onStop()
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
        // 模糊覆盖层持有的位图要显式释放，否则 Activity 销毁后仍占着整屏像素。
        blurRequested = false
        clearBlurOverlay()
        botPage?.close()
        botPage = null
        // 搜索页的后台取数线程与去抖回调同样不能比 Activity 活得久（#658）。
        searchPage?.release()
        searchPage = null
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
        // 清掉 ui Handler 上全部排队任务：petTick、streamFlush、子代理/工作流
        // 3 秒 ticker、延迟键盘调用都可能比 Activity 活得久，逐个 remove 必漏。
        ui.removeCallbacksAndMessages(null)
        petBar?.petView()?.animating = false
        super.onDestroy()
    }

    private fun snack(text: String) {
        val root = findViewById<View>(android.R.id.content) ?: return
        Snackbar.make(root, text, Snackbar.LENGTH_LONG).show()
    }

    private val streamFlush =
        Runnable {
            for ((mid, buf) in liveText) {
                val tv = messageViews[mid] ?: continue
                markwon.setMarkdown(tv, buf.toString())
            }
            for ((mid, buf) in liveReasoning) {
                val tv = reasoningViews[mid] ?: continue
                tv.text = buf.toString()
            }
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
                    refreshSlashPanelIfTyping()
                }

                override fun onDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    val buf = liveText.getOrPut(assistantMessageId) { StringBuilder() }
                    buf.append(text)
                    ui.removeCallbacks(streamFlush)
                    ui.postDelayed(streamFlush, 120)
                }

                override fun onReasoningDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    val buf = liveReasoning.getOrPut(assistantMessageId) { StringBuilder() }
                    buf.append(text)
                    reasoningStart.getOrPut(assistantMessageId) { reasoningStartFallback() }
                    if (reasoningViews[assistantMessageId] == null) {
                        // 思考块尚未建出：消息已在列表中时重建让其出现，否则等常规刷新
                        if (zc.messages.any { it.id == assistantMessageId }) renderChat()
                    } else {
                        ui.removeCallbacks(streamFlush)
                        ui.postDelayed(streamFlush, 120)
                    }
                }

                override fun onNotice(text: String) {
                    snack(text)
                }

                override fun onPermissionRequest(
                    requestId: Any,
                    params: org.json.JSONObject,
                ) {
                    // 记下这一次等待，宠物条据此立刻切到"等你确认"
                    pendingPermissionName = params.optString("toolName").ifEmpty { "权限" }
                    syncPet(force = true)
                    showPermissionDialog(requestId, params)
                }

                override fun onUserInputRequest(
                    requestId: Any,
                    params: org.json.JSONObject,
                ) {
                    pendingPermissionName = "询问"
                    syncPet(force = true)
                    showUserInputDialog(requestId, params)
                }

                override fun onSessionOpened(sessionId: String) {
                    todoStatusCache.clear()
                    // 会话已经建好/切好，待建态结束。
                    pendingNewSession = false
                    // 换会话等于换上下文：上一回合的"在跑/刚结束"不能带过来，
                    // 否则会一出场就误报"做完了"。
                    petWasRunning = false
                    petActivity = ""
                    pendingPermissionName = null
                    petBar?.hideNow()
                    renderFromController()
                }
            }
        zListener = listener
        zc.addListener(listener)
        if (!java.io.File(filesDir, "core/.ready").exists()) {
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
        }
    }

    // ---------------------------------------------------------------- 宠物

    // Coding Agent 页面不再装配宠物条，宠物动画只在 Personal Agent 页面展示。

    /**
     * 把宠物相关设置应用到已经建好的控件上。
     *
     * 从设置页返回时会被调用一次，所以改完不用重进主界面。两项设置的含义：
     * 关掉总开关就整条不工作；减少动态效果时禁用逐格动画，只保留表情切换。
     */
    private fun applyPetSettings() {
        val bar = petBar ?: return
        val store = SettingsStore.get(this)
        val host = findViewById<android.view.View>(R.id.pet_bar_host)
        // 关掉总开关或不在会话页显示时：整块隐藏
        if (!store.petComposerVisible()) {
            bar.hideNow()
            bar.visibility = android.view.View.GONE
            host?.visibility = android.view.View.GONE
            ui.removeCallbacks(petTick)
            return
        }
        // 常驻显示：容器与自身都要可见。之前只把 PetBar 设 VISIBLE、
        // 外层容器仍是 gone，整条永远看不见。
        host?.visibility = android.view.View.VISIBLE
        bar.visibility = android.view.View.VISIBLE
        bar.petView().reduceMotion = store.petReduceMotionEffective(this)
        bar.applySkin(this, store.petSkinId)
    }

    /** 当前主题的三档强调色：正常 / 浅 / 柔。 */
    private fun accentTriple(): IntArray {
        val accent = attrColor(androidx.appcompat.R.attr.colorPrimary, 0xFF6750A4.toInt())
        val light = attrColor(com.google.android.material.R.attr.colorPrimaryContainer, accent)
        val soft = attrColor(com.google.android.material.R.attr.colorTertiary, accent)
        return intArrayOf(accent, light, soft)
    }

    /**
     * 把内核当前状态翻译成宠物表情。
     *
     * 只看三样东西：是否在跑、有没有在等用户、这一回合是不是刚结束。
     * 因为是从状态推导而不是从事件推导，所以刷新多少次都只会得到同一个结论，
     * 不需要额外的去重机制。
     */
    private fun syncPet(force: Boolean = false) {
        val bar = petBar ?: return
        // 关掉总开关或会话页不显示时，整条不工作，连对表拍子也不排
        if (!SettingsStore.get(this).petComposerVisible()) return
        // 运行期间每 2 秒对一次表：内核的工具切换事件不一定每次都推过来，
        // 光靠 stateChanged 会出现"字一直停在第一步"的情况。停止后不再排下一拍。
        ui.removeCallbacks(petTick)
        if (zc.running) ui.postDelayed(petTick, 2000)
        if (zc.running) {
            petWasRunning = true
            // 正在等用户确认：优先显示它，因为这是唯一需要人动手的状态
            val waiting = waitingTool()
            if (waiting != null) {
                val label = "等你确认：" + toolLabel(waiting)
                if (force || label != petActivity) {
                    petActivity = label
                    bar.showWaiting(label)
                }
                return
            }
            val label = runningLabel()
            if (force || label != petActivity) {
                val hadLabel = petActivity.isNotEmpty()
                petActivity = label
                // 已经在运行中就只换文字；首次进入才播进场动画
                if (hadLabel && bar.petView().mood() == com.coda.mobileui.core.PetMood.RUNNING) {
                    bar.updateText(label)
                } else {
                    bar.showRunning(label)
                }
            }
            // 把工具映射成工作变体：laptop / think / read / bash / juggle。
            // 原项目每个变体有自己的循环、进出场片段与道具，所以这里必须真的告诉它换变体，
            // 只换文字的话它永远在敲笔记本。
            bar.petView().setActivity(activityVariant())
            return
        }
        if (petWasRunning) {
            petWasRunning = false
            val failed = lastTurnFailed()
            if (failed != null) {
                petActivity = "出错了：$failed"
                bar.showError(petActivity)
            } else {
                val brief = lastReplyBrief()
                petActivity = if (brief.isEmpty()) "做完了" else "做完了：$brief"
                bar.showDone(petActivity)
            }
            return
        }
        if (force) {
            petActivity = ""
            // 常驻：空闲时也保持显示，只把表情与文字归位
            bar.hideNow()
        }
    }

    /**
     * 正在做的事对应哪个工作变体。
     *
     * 名字必须与 manifest 里 states.running.variants 的 key 一致，
     * 否则 PetActor 会退回默认变体，动作就永远停在敲笔记本上。
     * 原项目的五个变体：laptop（改文件/其它工具）、think（思考）、read（读文件）、
     * bash（跑命令）、juggle（派子任务）。
     */
    private fun activityVariant(): String {
        val last = zc.messages.lastOrNull() ?: return "think"
        val tools = last.parts.filterIsInstance<com.coda.mobileui.core.ZPart.ToolPart>()
        val active =
            tools.lastOrNull({ it.status == "running" }) ?: tools.lastOrNull()
                ?: return "think"
        return when (active.tool) {
            "Read", "Grep", "Glob", "LS", "WebFetch", "WebSearch" -> "read"
            "Bash", "BashOutput", "KillShell", "KillBash" -> "bash"
            "Agent", "Task" -> "juggle"
            "Edit", "MultiEdit", "Write", "NotebookEdit", "ApplyPatch" -> "laptop"
            else -> "laptop"
        }
    }

    /** 正在跑时显示的动作标签：优先取最新一个 running 的工具，否则说在思考。 */
    private fun runningLabel(): String {
        val last = zc.messages.lastOrNull() ?: return "正在思考"
        val tools = last.parts.filterIsInstance<com.coda.mobileui.core.ZPart.ToolPart>()
        val active =
            tools.lastOrNull { it.status == "running" || it.status == "scheduled" }
                ?: tools.lastOrNull()
        if (active == null) {
            return if (last.parts.any { it is com.coda.mobileui.core.ZPart.Reasoning }) {
                "正在思考"
            } else {
                "正在回复"
            }
        }
        val action = toolLabel(active.tool)
        val target = toolTarget(active)
        return if (target.isNullOrBlank()) action else "$action：$target"
    }

    /** 工具作用对象，例如文件名或命令首词，用于把动作说具体。 */
    private fun toolTarget(part: com.coda.mobileui.core.ZPart.ToolPart): String? {
        val input = part.input ?: part.title ?: return null
        return runCatching {
            val o = org.json.JSONObject(input)
            o.optString("file_path").ifEmpty {
                o.optString("path").ifEmpty {
                    o.optString("pattern").ifEmpty {
                        o.optString("command").ifEmpty { o.optString("query") }
                    }
                }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { shorten(it) }
    }

    /**
     * 正在等用户处理的动作。
     *
     * 只认两类：内核明确推来的权限请求（优先，最准），以及模型主动发起的询问类工具。
     * 不能把"状态是 scheduled/pending 的工具"一律当成等待——
     * 一个回合里排队的工具大多只是还没轮到执行，那样会一直误报"等你确认"。
     */
    private fun waitingTool(): String? {
        pendingPermissionName?.let { return it }
        // 暂缓队列也是「等你确认」（#745）：Snackbar 被滑走后 header pill
        // 仍显示待处理数，点它重新唤起提示，队列不会无声消失。
        // （宠物栏已迁去 Personal Agent 页，本屏没有可点的宠物栏。）
        if (deferredRequests.isNotEmpty()) return getString(R.string.deferred_requests_waiting)
        val last = zc.messages.lastOrNull() ?: return null
        val asking =
            last.parts
                .filterIsInstance<com.coda.mobileui.core.ZPart.ToolPart>()
                .lastOrNull {
                    (it.status == "scheduled" || it.status == "pending" || it.status == "running") &&
                        (it.tool == "AskUserQuestion" || it.tool == "ExitPlanMode")
                }
        return asking?.tool
    }

    /** 这一回合是否有工具失败，返回最先失败的那个工具名。 */
    private fun lastTurnFailed(): String? {
        val last = zc.messages.lastOrNull() ?: return null
        val bad =
            last.parts
                .filterIsInstance<com.coda.mobileui.core.ZPart.ToolPart>()
                .firstOrNull { it.status == "error" || it.status == "denied" } ?: return null
        return toolLabel(bad.tool)
    }

    /** 最后一条回复的首句，控制在 40 字以内。 */
    private fun lastReplyBrief(): String {
        val text =
            zc.messages
                .lastOrNull { it.role != "user" }
                ?.text()
                ?.trim()
                .orEmpty()
        if (text.isEmpty()) return ""
        val firstLine =
            text
                .lineSequence()
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                .orEmpty()
        val sentence =
            firstLine
                .split('。', '.', '！', '!', '\n')
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                .orEmpty()
        return shorten(if (sentence.isEmpty()) firstLine else sentence)
    }

    private fun shorten(text: String): String = if (text.length <= 40) text else text.take(39) + "…"

    /**
     * 只读提示条的显隐。
     *
     * 内核没起来时界面上的内容是本地缓存，必须显式标出来：不然用户会觉得
     * 界面卡住了、或者输入后点了发送没反应。
     */
    private fun updateReadOnlyBanner() {
        // 缓存内容按原样展示，不再额外加提示条。
        updateSendAvailability()
    }

    /** 依据控制器状态刷新界面。 */

    /** 已标记过已读的当前会话（OCR #822）：避免每次渲染都写 prefs。 */
    private var seenMarkedSession: String? = null

    private fun renderFromController() {
        syncPet()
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
        if (zc.running) {
            if (runningSince == null) runningSince = System.currentTimeMillis()
        } else {
            runningSince = null
        }
        renderDrawerSessions()
        zc.currentModel?.let { pair ->
            val label =
                zc.modelOptions
                    .firstOrNull { it.providerId == pair.first && it.modelId == pair.second }
                    ?.label
            modelPillLabel = label ?: pair.second
            syncHeaderPill()
        }
        // 面板开着时，模型清单或当前选择变了就只刷列表，保持滚动位置与卡片本身。
        if (findViewById<View>(R.id.model_panel_scrim)?.visibility == View.VISIBLE) {
            refreshModelItems?.invoke()
        }
        strengthLevel = controllerStrengthIndex()
        if (zc.currentSessionId != null) {
            chatView.visibility = View.VISIBLE
            emptyState.visibility = View.GONE
            renderChat()
        }
    }

    /** 按真实消息渲染聊天流。 */
    private fun renderChat() {
        val host = chatHost()
        host.removeAllViews()
        messageViews.clear()
        reasoningViews.clear()
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        renderMessagesInto(host, zc.messages)
        val todos = effectiveTodos()
        if (todos.isNotEmpty()) {
            host.addView(buildTodoCard(todos))
        }
        if (zc.running && !turnHasReasoning()) {
            host.addView(buildRunningIndicator(neutral))
        }
        // 新内容到达：自动跟随到底部（可在设置关闭）
        maybeAutoScrollToBottom(false)
    }

    /**
     * 渲染一组消息。主界面（renderChat）与子代理半屏（整页会话视图）共用同一套渲染，
     * 保证两处样式一致；trackViews 为 true 时登记正文视图，供流式增量原地更新。
     */
    private fun renderMessagesInto(
        host: LinearLayout,
        messages: List<com.coda.mobileui.core.ZMessage>,
        trackViews: Boolean = true,
        // 原来还有个 ownerSessionId 参数，但没有任何调用方传值（OCR low #830），已删。
    ) {
        // 索引必须归到真正拥有这批消息的会话：子代理/工作流渲染复用本函数，
        // 一律写 currentSessionId 会把子会话正文塞进父会话的搜索索引（#670）。
        // trackViews=false 即子会话渲染，直接不索引。
        if (trackViews) indexSessionContent(zc.currentSessionId, messages)
        val inflater = LayoutInflater.from(this)
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        messages.forEach { message ->
            val fullText = message.text()
            val tools = message.parts.filterIsInstance<com.coda.mobileui.core.ZPart.ToolPart>()
            val partReasoning =
                message.parts
                    .filterIsInstance<com.coda.mobileui.core.ZPart.Reasoning>()
                    .joinToString("") { it.text }
            val liveRs = liveReasoning[message.id]?.toString()
            val files =
                message.parts
                    .filterIsInstance<com.coda.mobileui.core.ZPart.FilePart>()
            if (fullText.isEmpty() && tools.isEmpty() && partReasoning.isEmpty() && liveRs == null && files.isEmpty()) {
                return@forEach
            }
            if (message.role == "user") {
                addUserBubble(host, fullText)
                files.forEach { f -> host.addView(buildAttachmentRow(f)) }
            } else {
                val displayReasoning =
                    if (liveRs != null && liveRs.length > partReasoning.length) liveRs else partReasoning
                if (displayReasoning.isNotEmpty()) {
                    val reasoningStreaming =
                        zc.running && liveRs != null && liveRs.length > partReasoning.length
                    host.addView(buildReasoningBlock(message.id, displayReasoning, reasoningStreaming))
                }
                val streaming = liveText[message.id]?.toString()
                val display = if (streaming != null && streaming.length > fullText.length) streaming else fullText
                host.addView(
                    inflater.inflate(R.layout.view_chat_message, host, false).apply {
                        (this as? LinearLayout)?.gravity = Gravity.START
                        val body = findViewById<TextView>(R.id.message_text)
                        (body.layoutParams as? LinearLayout.LayoutParams)?.gravity = Gravity.START
                        if (display.isNotEmpty()) {
                            markwon.setMarkdown(body, display)
                            body.setPadding(0, dp(6), 0, dp(6))
                        } else {
                            body.text = "…"
                        }
                        if (trackViews) messageViews[message.id] = body
                    },
                )
                val plainCount = tools.count { !ZWorkflowKit.isWorkflowTool(it.tool) }
                val collapseTools = plainCount >= 2
                val expanded = message.id in expandedToolGroups
                // 连续工具调用合并成一组：默认收起；展开状态按消息 id 记住，流式重建不会自己收回。
                val toolHost =
                    if (collapseTools) {
                        LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            visibility = if (expanded) View.VISIBLE else View.GONE
                        }
                    } else {
                        host
                    }
                if (collapseTools) {
                    host.addView(
                        TextView(this).apply {
                            text = if (expanded) "收起 $plainCount 个工具" else "调用 $plainCount 个工具"
                            textSize = 13f
                            setTextColor(neutral)
                            setPadding(chatInset, dp(6), chatInset, dp(6))
                            // 48dp 触控目标 + 按下反馈（#50）：原来只有约 26dp 高、无 ripple，
                            // 长对话里紧挨着的工具行很容易点错且没有任何「点到了」的反馈。
                            minHeight = dp(48)
                            gravity = Gravity.CENTER_VERTICAL
                            setBackgroundResource(rippleBackgroundRes())
                            isClickable = true
                            setOnClickListener { v ->
                                val open = toolHost.visibility == View.VISIBLE
                                // 展开/收起走过渡而不是硬切（#51）。
                                androidx.transition.TransitionManager.beginDelayedTransition(
                                    host,
                                    androidx.transition.AutoTransition().setDuration(Motion.STANDARD),
                                )
                                toolHost.visibility = if (open) View.GONE else View.VISIBLE
                                if (open) {
                                    expandedToolGroups.remove(message.id)
                                } else {
                                    expandedToolGroups.add(message.id)
                                }
                                (v as TextView).text =
                                    if (open) "调用 $plainCount 个工具" else "收起 $plainCount 个工具"
                            }
                        },
                    )
                    host.addView(toolHost)
                }
                tools.forEach { tool ->
                    // 工作流：折叠态本身就是时间轴两态组件，仍走专用卡。
                    // 子代理：主界面保持 0.7.5 的通用工具卡不变，只有点击后打开的半屏不同。
                    if (ZWorkflowKit.isWorkflowTool(tool.tool)) {
                        host.addView(buildWorkflowCard(tool))
                        return@forEach
                    }
                    val row = inflater.inflate(R.layout.view_chat_tool, host, false)
                    row.findViewById<TextView>(R.id.tool_name).text = toolLabel(tool.tool)
                    row.findViewById<ImageView>(R.id.tool_icon).setImageResource(toolIcon(tool.tool))
                    row.findViewById<ImageView>(R.id.tool_icon).setColorFilter(neutral)
                    row.findViewById<TextView>(R.id.tool_summary).text =
                        (tool.output ?: tool.input ?: "").take(160)
                    row.findViewById<TextView>(R.id.tool_detail).text =
                        when (tool.status) {
                            "running", "scheduled" -> getString(R.string.tool_state_running)
                            "error", "denied" -> getString(R.string.tool_state_failed)
                            else -> ""
                        }
                    row.setOnClickListener {
                        if (ZWorkflowKit.isAgentTool(tool.tool)) {
                            showSubagentSheet(tool)
                        } else {
                            showToolDetail(tool)
                        }
                    }
                    toolHost.addView(row)
                }
            }
        }
    }

    /** 用户消息气泡（右对齐）。主界面与子代理半屏共用：AI 发给子代理的任务即以气泡呈现。 */
    private fun addUserBubble(
        host: LinearLayout,
        text: String,
    ) {
        host.addView(
            LayoutInflater.from(this).inflate(R.layout.view_chat_message, host, false).apply {
                (this as? LinearLayout)?.gravity = Gravity.END
                val body = findViewById<TextView>(R.id.message_text)
                (body.layoutParams as? LinearLayout.LayoutParams)?.gravity = Gravity.END
                body.text = text
                body.setBackgroundResource(R.drawable.bg_bubble_user)
                body.setPadding(dp(14), dp(10), dp(14), dp(10))
                if (text.isEmpty()) body.visibility = View.GONE
            },
        )
    }

    /** 默认发送模式（设置页可改；0=Yolo，1=Build，2=Chat）。 */
    private fun defaultSendModeIndex(): Int = SettingsStore.get(this).defaultSendMode.coerceIn(0, SendModeView.MODES.size - 1)

    /** 自动滚动到底部（发送与生成时跟随；可在设置中关闭）。 */
    private fun maybeAutoScrollToBottom(force: Boolean) {
        if (!SettingsStore.get(this).chatAutoScroll) return
        val sv = chatView as? android.widget.ScrollView ?: return
        sv.post {
            val child = sv.getChildAt(0) ?: return@post
            val nearBottom = sv.height + sv.scrollY >= child.height - dp(200)
            if (force || nearBottom) {
                sv.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    /** 思考/生成计时起点：优先取最近一次发送消息的时刻（含等待与思考），否则用当前时间。 */
    private fun reasoningStartFallback(): Long {
        val t = lastSendAt
        return if (t > 0 && System.currentTimeMillis() - t < 10 * 60 * 1000L) t else System.currentTimeMillis()
    }

    /**
     * 主题的无边界 ripple（#50）。
     *
     * 聊天区这几个可点元素原来都是裸 TextView，按下没有任何变化，
     * 用户不知道刚才那一下有没有点中。
     */

    /** 按下反馈的资源 id（0 表示主题没提供）。解析一次就够，别每行都查一遍主题。 */
    private var rippleResId: Int? = null

    private fun rippleBackgroundRes(): Int {
        rippleResId?.let { return it }
        val value = android.util.TypedValue()
        val id =
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)) {
                value.resourceId
            } else {
                0
            }
        rippleResId = id
        return id
    }

    /** 思考块：参考样式「一行标题 + 用时 + 折叠箭头」；无底色，点阵/标题/正文左对齐（12dp）。 */
    private fun buildReasoningBlock(
        messageId: String,
        text: String,
        streaming: Boolean,
    ): View {
        val onSurface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                Color.BLACK,
            )
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        // 默认收起：只显示一行标题，点击展开/收起
        val collapsed = reasoningCollapsed[messageId] ?: true
        val medium =
            android.graphics.Typeface.create(
                "sans-serif-medium",
                android.graphics.Typeface.NORMAL,
            )
        val wrap =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(chatInset, dp(2), chatInset, dp(2))
                layoutParams =
                    LinearLayout
                        .LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(4) }
            }
        val header =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
                // 48dp 触控目标 + ripple（#50）：原来只有文字高度，很难点中也没有反馈。
                minimumHeight = dp(48)
                setBackgroundResource(rippleBackgroundRes())
            }
        val title =
            TextView(this).apply {
                this.text = if (streaming) getString(R.string.reasoning_running) else getString(R.string.reasoning_done)
                textSize = 14f
                typeface = medium
                // 思考中不用纯色：亮色主题下纯黑、暗色主题下纯白都太扎眼，统一走中性灰。
                setTextColor(neutral)
            }
        val tick =
            TextView(this).apply {
                textSize = 15f
                typeface = medium
                setTextColor(neutral)
                fontFeatureSettings = "tnum"
                visibility = View.GONE
            }
        val chevron =
            ImageView(this).apply {
                setImageResource(R.drawable.ic_expand_more)
                setColorFilter(neutral)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(2) }
                rotation = if (collapsed) 0f else 180f
            }
        if (streaming) {
            // 思考计时从发送那一刻开始（含等待首 token 的时间）
            val start = reasoningStart.getOrPut(messageId) { reasoningStartFallback() }
            val loader =
                LatticeLoaderView(this).apply {
                    setIndicatorColor(neutral)
                    layoutParams =
                        LinearLayout
                            .LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { rightMargin = dp(10) }
                }
            val showTick = { ms: Long ->
                tick.visibility = View.VISIBLE
                tick.text = fmtDur(ms)
            }
            showTick(System.currentTimeMillis() - start)
            loader.onTick = showTick
            loader.start(System.currentTimeMillis() - start)
            header.addView(loader)
        } else {
            val start = reasoningStart[messageId]
            if (start != null) {
                val doneAt = reasoningDone.getOrPut(messageId) { System.currentTimeMillis() }
                tick.visibility = View.VISIBLE
                tick.text = fmtDur((doneAt - start).coerceAtLeast(0L))
            } else {
                // OCR low #54：思考块曾中英混排，统一为中文。
                title.text = getString(R.string.reasoning_done)
            }
        }
        header.addView(title)
        header.addView(
            tick,
            LinearLayout
                .LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = dp(8) },
        )
        header.addView(chevron)
        val body =
            TextView(this).apply {
                this.text = text
                textSize = 13f
                setTextColor(neutral)
                setPadding(0, dp(4), 0, 0)
                visibility = if (collapsed) View.GONE else View.VISIBLE
            }
        header.setOnClickListener {
            val nowCollapsed = reasoningCollapsed[messageId] ?: true
            reasoningCollapsed[messageId] = !nowCollapsed
            body.visibility = if (nowCollapsed) View.VISIBLE else View.GONE
            // 箭头跟着展开同步旋转，而不是硬切（#50）。
            chevron.animate().cancel()
            chevron
                .animate()
                .rotation(if (nowCollapsed) 180f else 0f)
                .setDuration(Motion.QUICK)
                .start()
        }
        wrap.addView(header)
        wrap.addView(body)
        reasoningViews[messageId] = body
        return wrap
    }

    /** “正在生成…”指示行：最左侧点阵脉冲 + 文字。 */
    private fun buildRunningIndicator(neutral: Int): View {
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(4), 0, dp(8))
            }
        val loader =
            LatticeLoaderView(this).apply {
                setIndicatorColor(neutral)
                layoutParams =
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { rightMargin = dp(8) }
            }
        val since = runningSince ?: reasoningStartFallback().also { runningSince = it }
        loader.start(System.currentTimeMillis() - since)
        row.addView(loader)
        row.addView(
            TextView(this).apply {
                text = "正在生成…"
                textSize = 12f
                setTextColor(neutral)
            },
        )
        return row
    }

    /** 本轮（最后一条用户消息之后）是否已有思考输出。 */
    private fun turnHasReasoning(): Boolean {
        val messages = zc.messages
        val lastUser = messages.indexOfLast { it.role == "user" }
        return messages.drop(lastUser + 1).any { m ->
            liveReasoning[m.id] != null ||
                m.parts.any { it is com.coda.mobileui.core.ZPart.Reasoning }
        }
    }

    /** 时长文案：60 秒内为 X.Xs，否则 Xm Y.Ys。 */
    private fun fmtDur(ms: Long): String {
        val ds = ms / 100
        return if (ds < 600) {
            String.format(java.util.Locale.US, "%.1fs", ds / 10.0)
        } else {
            String.format(java.util.Locale.US, "%dm %.1fs", ds / 600, (ds % 600) / 10.0)
        }
    }

    /**工具调用详情：半屏卡片展示完整输入/输出。 */
    private fun showToolDetail(tool: com.coda.mobileui.core.ZPart.ToolPart) {
        val status =
            when (tool.status) {
                "running", "scheduled" -> getString(R.string.tool_state_running)
                "error", "denied" -> getString(R.string.tool_state_failed)
                else -> "完成"
            }
        val bits = mutableListOf(status)
        tool.durationMs?.let { bits += fmtDur(it) }
        tool.title?.takeIf { it.isNotEmpty() }?.let { bits += it }
        CodaSheet(this)
            .title(toolLabel(tool.tool))
            .subtitle(bits.joinToString(" · "))
            .content { col ->
                val input = tool.input
                val output = tool.output
                if (!input.isNullOrBlank()) {
                    col.addView(sheetSectionLabel("输入"))
                    col.addView(sheetCodeBlock(prettyJson(input)))
                }
                if (!output.isNullOrBlank()) {
                    col.addView(sheetSectionLabel("输出"))
                    col.addView(sheetCodeBlock(output))
                }
                if (input.isNullOrBlank() && output.isNullOrBlank()) {
                    col.addView(sheetSectionLabel("暂无可展示的输入/输出"))
                }
            }.show()
    }

    // ------------------------------------------------------- 子代理 / 工作流专用展示

    private fun codaNeutral(): Int =
        com.google.android.material.color.MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            Color.GRAY,
        )

    private fun codaOnSurface(): Int =
        com.google.android.material.color.MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurface,
            Color.BLACK,
        )

    private fun codaPrimary(): Int =
        com.google.android.material.color.MaterialColors.getColor(
            this,
            androidx.appcompat.R.attr.colorPrimary,
            codaNeutral(),
        )

    private fun tintAlpha(
        color: Int,
        alpha: Float,
    ): Int =
        Color.argb(
            (alpha.coerceIn(0f, 1f) * 255).toInt(),
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )

    /** 卡片容器：与其它工具卡同一底色、内边距与下间距。 */
    private fun codaCard(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundResource(R.drawable.bg_tool_card)
            layoutParams =
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
        }

    private fun codaLine(
        text: String,
        size: Float,
        color: Int,
        topPad: Int = 0,
    ): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            setPadding(0, dp(topPad), 0, 0)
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
     * 主界面的工具卡本身不动，这里只决定点开后的内容。
     */
    private fun showSubagentSheet(tool: com.coda.mobileui.core.ZPart.ToolPart) {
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
        val host = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sheet =
            CodaSheet(this)
                .title(sub?.title?.takeIf { it.isNotEmpty() } ?: type)
                .subtitle(bits.joinToString(" · "))
                .content { col ->
                    col.addView(host)
                    fillSubagentConversation(host, prompt, childSessionId)
                }
        // 子代理仍在运行时跟随刷新：3 秒一轮，关闭半屏立即停止。只更新内容，不动容器。
        var ticker: Runnable? = null
        if (sub?.isActive == true && !childSessionId.isNullOrEmpty()) {
            ticker =
                object : Runnable {
                    override fun run() {
                        zc.loadChildMessages(childSessionId) {
                            fillSubagentConversation(host, prompt, childSessionId)
                        }
                        ui.postDelayed(this, 3000)
                    }
                }
            ui.postDelayed(ticker, 3000)
        }
        val stopTicker = ticker
        sheet.onDismiss { stopTicker?.let { ui.removeCallbacks(it) } }
        sheet.show()
    }

    /** 父代理下发给子代理的任务文本（Agent 工具的 prompt / description）。 */
    private fun subagentTask(tool: com.coda.mobileui.core.ZPart.ToolPart): String? {
        val input = codaJsonObject(tool.input) ?: return null
        return input.optString("prompt").takeIf { it.isNotBlank() }
            ?: input.optString("description").takeIf { it.isNotBlank() }
    }

    /**
     * 子会话整页会话视图：先出任务气泡，再按子会话消息渲染。消息尚未缓存时先请求内核，回来后重渲染。
     */
    private fun fillSubagentConversation(
        host: LinearLayout,
        prompt: String?,
        childSessionId: String?,
    ) {
        host.removeAllViews()
        if (childSessionId.isNullOrEmpty()) {
            if (!prompt.isNullOrBlank()) addUserBubble(host, prompt)
            host.addView(codaLine("未找到该子代理的子会话，内核尚未上报", 12f, codaNeutral(), 6))
            return
        }
        val messages = zc.cachedChildMessages(childSessionId)
        if (messages == null) {
            if (!prompt.isNullOrBlank()) addUserBubble(host, prompt)
            val failed = zc.childMessagesFailed(childSessionId)
            host.addView(
                codaLine(
                    if (failed) "子会话消息读取失败" else "加载子代理会话…",
                    12f,
                    codaNeutral(),
                    6,
                ),
            )
            // 读失败后不在这里自动重试，避免渲染与读取互相触发；仍在运行的子代理由 3 秒跟随刷新重试。
            if (!failed) {
                zc.loadChildMessages(childSessionId) {
                    fillSubagentConversation(host, prompt, childSessionId)
                }
            }
            return
        }
        if (!prompt.isNullOrBlank() && !childHasTask(messages, prompt)) addUserBubble(host, prompt)
        renderMessagesInto(host, messages, trackViews = false)
        if (messages.isEmpty()) host.addView(codaLine("子代理暂无消息", 12f, codaNeutral()))
    }

    /** 子会话里首条用户消息是否就是父代理下发的任务（避免同一条任务展示两次）。 */
    private fun childHasTask(
        messages: List<com.coda.mobileui.core.ZMessage>,
        prompt: String,
    ): Boolean {
        val first = messages.firstOrNull { it.role == "user" }?.text()?.trim() ?: return false
        if (first.isEmpty()) return false
        return first.startsWith(prompt.trim().take(60))
    }

    /**
     * 工作流卡：首个「折叠态与展开态内容不同」的组件。
     * 折叠态只有时间轴 + 当前步骤；展开态（半屏）保留时间轴，并列出当前步骤正在跑的子智能体。
     */
    private fun buildWorkflowCard(tool: com.coda.mobileui.core.ZPart.ToolPart): View {
        val run = zc.workflowRunForToolCall(tool.callId)
        val snapshot = codaWorkflowText(tool)
        val phases = ZWorkflowKit.parsePhases(snapshot)
        val current = ZWorkflowKit.currentPhase(phases)
        val card = codaCard()
        val running =
            run?.status == "running" || run?.status == "pending" ||
                tool.status == "running" || tool.status == "scheduled"
        val head =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        head.addView(
            StatusMarkView(this).apply {
                inkColor = if (running) codaPrimary() else codaNeutral()
                setStatus(workflowMarkState(run?.status, tool.status), false)
            },
        )
        head.addView(
            codaLine(ZWorkflowKit.workflowToolLabel(tool.tool), 12f, codaNeutral())
                .apply { setPadding(dp(8), 0, dp(6), 0) },
        )
        head.addView(
            TextView(this).apply {
                text = run?.name ?: tool.title?.takeIf { it.isNotEmpty() } ?: "工作流"
                textSize = 13f
                setTextColor(codaOnSurface())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(codaLine(workflowStatusWord(run?.status, tool.status), 12f, codaNeutral()))
        card.addView(head)

        if (phases.isEmpty()) {
            card.addView(codaLine("等待阶段信息，内核上报后出现时间轴", 12f, codaNeutral(), 8))
        } else {
            card.addView(
                buildWorkflowTimeline(phases, current),
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) },
            )
            card.addView(codaLine(currentStepText(phases, current, snapshot), 12f, codaPrimary(), 6))
        }
        // 实时动态：进度事件比工具结果回来得早，这一行让卡片在等结果时也有东西可看。
        // 只有真收到过事件才显示，避免凭空多出一行"正在做什么"却永远不更新。
        zc.liveOfWorkflow(run?.runId)?.let { live ->
            card.addView(codaLine(live.line, 12f, codaNeutral(), 4))
        }
        // 已停下的 run 明确标出可继续：用户最常问的就是"停下来的那个还能不能接着跑"。
        if (run != null && !running && zc.liveOfWorkflow(run.runId)?.resumable == true) {
            card.addView(codaLine("已停止 · 可以继续", 12f, codaPrimary(), 4))
        }
        card.setOnClickListener { showWorkflowSheet(tool) }
        return card
    }

    /** 当前步骤一行：序号/总数 · 名称 · 状态 · 结算比例 · 在跑的子智能体数。 */
    private fun currentStepText(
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

    /** 时间轴块：状态点 + 竖线 + 步骤名 + 状态词（进度竖线由每行的线拼成）。 */
    private fun buildWorkflowTimeline(
        phases: List<ZWorkflowPhase>,
        current: ZWorkflowPhase?,
    ): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rowH = dp(30)
        phases.forEachIndexed { i, ph ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val rail = FrameLayout(this)
            // 竖线：最后一行不画（避免尾部悬空），其余行铺满行高
            if (i < phases.size - 1) {
                rail.addView(
                    View(this).apply { setBackgroundColor(tintAlpha(codaNeutral(), 0.35f)) },
                    FrameLayout.LayoutParams(dp(2), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    },
                )
            }
            rail.addView(
                StatusMarkView(this).apply {
                    inkColor = if (ph.isCurrent) codaPrimary() else codaNeutral()
                    setStatus(ZWorkflowKit.phaseMarkState(ph.state), false)
                },
                FrameLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { gravity = Gravity.CENTER },
            )
            row.addView(rail, LinearLayout.LayoutParams(dp(22), rowH))
            val texts =
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                }
            texts.addView(
                codaLine(
                    "${ph.index}. ${ph.name}",
                    13f,
                    if (ph.isCurrent) codaOnSurface() else codaNeutral(),
                ).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
            val bits = mutableListOf(ZWorkflowKit.phaseStateLabel(ph.state))
            if (ph.rounds > 1) bits += "第 ${ph.rounds} 轮"
            val progress = ZWorkflowKit.stepProgressLabel(ph)
            if (progress.isNotEmpty()) bits += progress
            if (ph.duration.isNotEmpty()) bits += ph.duration
            texts.addView(codaLine(bits.joinToString(" · "), 11f, codaNeutral()))
            row.addView(texts, LinearLayout.LayoutParams(0, rowH, 1f))
            col.addView(row)
        }
        return col
    }

    /** 工作流的阶段/花名册文本：优先本工具输出，否则取会话里最近一次带块标记的输出。 */
    private fun codaWorkflowText(tool: com.coda.mobileui.core.ZPart.ToolPart): String? {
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

    private fun workflowStatusWord(
        runStatus: String?,
        toolStatus: String,
    ): String =
        if (runStatus != null) {
            ZWorkflowKit.runStatusLabel(runStatus)
        } else {
            ZWorkflowKit.toolStatusLabel(toolStatus)
        }

    private fun workflowMarkState(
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

    /** 工作流半屏（展开态）：保留时间轴与当前步骤，追加运行控制与子智能体输出入口。 */
    private fun showWorkflowSheet(tool: com.coda.mobileui.core.ZPart.ToolPart) {
        val run = zc.workflowRunForToolCall(tool.callId)
        val bits = mutableListOf(ZWorkflowKit.workflowToolLabel(tool.tool))
        run?.let { bits += ZWorkflowKit.runStatusLabel(it.status) }
        run?.let { if (it.spentTokens > 0) bits += "${formatCharCount(it.spentTokens.toInt())} tokens" }
        // 内容区随进度重画，用可变容器持有；控制条只建一次，避免按钮在刷新时被替换掉。
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sheet =
            CodaSheet(this)
                .title(run?.name ?: tool.title?.takeIf { it.isNotEmpty() } ?: "工作流")
                .subtitle(bits.joinToString(" · "))
                .content { col ->
                    col.addView(buildWorkflowControls(run, zc.liveOfWorkflow(run?.runId), body))
                    col.addView(body)
                }

        fun fill() {
            // 每次都重新取：进度事件到来时阶段与子智能体都可能在变，
            // 沿用创建时的快照会让面板看起来"卡住不动"。
            val snapshotNow = codaWorkflowText(tool)
            val phasesNow = ZWorkflowKit.parsePhases(snapshotNow)
            val actorsNow = ZWorkflowKit.parseActors(snapshotNow)
            val currentNow = ZWorkflowKit.currentPhase(phasesNow)
            body.removeAllViews()
            body.addView(sheetSectionLabel("阶段轨"))
            if (phasesNow.isEmpty()) {
                body.addView(codaLine("内核尚未提供阶段信息，调用 GetWorkflowRun 后出现", 12f, codaNeutral()))
            } else {
                body.addView(buildWorkflowTimeline(phasesNow, currentNow))
                body.addView(codaLine(currentStepText(phasesNow, currentNow, snapshotNow), 12f, codaPrimary(), 8))
            }
            zc.liveOfWorkflow(run?.runId)?.let { l ->
                body.addView(codaLine("最新：${l.line}", 12f, codaNeutral(), 6))
            }
            val onStep = ZWorkflowKit.actorsOfPhase(actorsNow, currentNow)
            val active = onStep.count { it.isActive }
            body.addView(
                sheetSectionLabel(
                    if (active > 0) "当前步骤正在运行的子智能体（$active）" else "当前步骤的子智能体",
                ),
            )
            if (onStep.isEmpty()) {
                body.addView(codaLine("本步骤暂无子智能体记录", 12f, codaNeutral()))
            } else {
                onStep.forEach { a -> body.addView(buildActorRow(a, run?.runId)) }
            }
            val others = actorsNow.filter { it.isActive && it.phaseName != currentNow?.name }
            if (others.isNotEmpty()) {
                body.addView(sheetSectionLabel("其它步骤仍在跑（${others.size}）"))
                others.forEach { a -> body.addView(buildActorRow(a, run?.runId)) }
            }
            val out = tool.output?.trim()
            if (!out.isNullOrEmpty()) {
                body.addView(sheetSectionLabel("工具输出"))
                body.addView(sheetCodeBlock(out.take(6000)))
            }
        }
        fill()
        sheet.show()
        // 面板开着时跟着进度刷新：只重画这一块，不重建整张卡、不打断滚动。
        // 结算事件之后 run 已经不会再变，但仍然留着监听（很轻），关面板即摘除。
        val runId = run?.runId
        if (runId != null) {
            val watcher =
                ZController.WorkflowWatcher { changed ->
                    if (changed == runId) {
                        // 阶段/子智能体是快照数据，需要重新取一次花名册；取回来由主流程重画卡片。
                        zc.refreshWorkflowRuns()
                        fill()
                    }
                }
            zc.addWorkflowWatcher(watcher)
            sheet.onDismiss { zc.removeWorkflowWatcher(watcher) }
        }
    }

    /**
     * 运行控制条：停止 / 继续，外加一行状态说明。
     *
     * "暂停"在内核里没有对应动作：能停的只有 cancel（结算为 cancelled），之后靠 resume
     * 从 journal 续跑。因此这里提供的是"停止 + 继续"这一对，语义上等价于可恢复的暂停。
     */
    private fun buildWorkflowControls(
        run: com.coda.mobileui.core.ZWorkflowRun?,
        live: ZWorkflowLive?,
        body: LinearLayout,
    ): View {
        val wrap =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(2), 0, dp(6))
            }
        if (run == null) {
            wrap.addView(codaLine("运行尚未登记，控制按钮暂不可用", 12f, codaNeutral()))
            return wrap
        }
        // 只有 pending/running 才算在跑；stopped 已结算，不能因为"非终态"再显示停止按钮。
        val running = run.status == "running" || run.status == "pending"
        // 可继续：内核只允许 cancelled / Interrupted 的 run 恢复。
        // 摘要里的状态词是 stopped（cancel 结算后的值），两套词都要认。
        val canResume =
            live?.resumable == true ||
                (run.isTerminal && (run.status == "stopped" || run.status == "cancelled"))
        val row =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, 0)
            }
        if (running) {
            row.addView(
                workflowControlButton("停止", filled = false) {
                    zc.cancelWorkflowRun(run.runId) { ok, msg ->
                        ui.post {
                            if (ok) {
                                snack("已请求停止工作流")
                                // 停止是异步结算，先给按钮一个即时状态，结算事件回来后卡片会自动刷新
                                body.alpha = 0.5f
                                body
                                    .animate()
                                    .alpha(1f)
                                    .setDuration(Motion.STANDARD)
                                    .start()
                            } else {
                                snack(controlFailText(msg, "停止失败"))
                            }
                        }
                    }
                },
            )
        }
        if (canResume) {
            row.addView(
                workflowControlButton("继续", filled = true) {
                    zc.resumeWorkflowRun(run.runId) { ok, msg ->
                        ui.post {
                            if (ok) snack("已请求继续工作流") else snack(controlFailText(msg, "继续失败"))
                        }
                    }
                },
            )
        }
        if (row.childCount > 0) wrap.addView(row)
        wrap.addView(
            codaLine(
                when {
                    running && canResume -> "可停止；停下后仍可继续"
                    running -> "运行中"
                    canResume -> "已停止，可以继续"
                    else -> "该运行已结束，不能再继续"
                },
                11f,
                codaNeutral(),
                4,
            ),
        )
        return wrap
    }

    /** 控制失败的提示：优先用 reason 对应的中文，其次用内核 original message，最后用兜底文案。 */
    private fun controlFailText(
        reasonOrMsg: String,
        fallback: String,
    ): String {
        val byReason = ZWorkflowKit.rejectReasonLabel(reasonOrMsg)
        if (byReason.isNotEmpty()) return byReason
        return if (reasonOrMsg.isNotBlank() && reasonOrMsg != "ok") reasonOrMsg else fallback
    }

    /** 控制条上的文字按钮，按下有轻微压暗，与半屏其它可点元素一致。 */
    private fun workflowControlButton(
        label: String,
        filled: Boolean,
        click: () -> Unit,
    ): TextView {
        val onPrimary =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnPrimary,
                Color.WHITE,
            )
        return TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(9), dp(22), dp(9))
            if (filled) {
                setTextColor(onPrimary)
                background =
                    android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(20).toFloat()
                        setColor(codaPrimary())
                    }
            } else {
                setTextColor(codaOnSurface())
                background =
                    android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(20).toFloat()
                        setStroke(dp(1), tintAlpha(codaOnSurface(), 0.22f))
                    }
            }
            isClickable = true
            setOnClickListener { click() }
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        v
                            .animate()
                            .alpha(0.6f)
                            .setDuration(Motion.QUICK)
                            .start()
                    }

                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL,
                    -> {
                        v
                            .animate()
                            .alpha(1f)
                            .setDuration(Motion.QUICK)
                            .start()
                    }
                }
                false
            }
            layoutParams =
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = dp(8) }
        }
    }

    /**
     * 工作流子智能体一行：状态点 + 名称 · 地址 · 状态 · 阶段，下列活动与任务。
     *
     * 有子会话的 actor 整行可点：点开就是它自己的输出（复用子代理那套整页会话视图），
     * 这正是"在工作流里查看子智能体在跑什么"的入口。
     */
    private fun buildActorRow(
        actor: ZWorkflowActor,
        runId: String?,
    ): View {
        val wrap =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
        val sessionId = zc.actorSessionOf(runId, actor.address)
        val head =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        head.addView(
            StatusMarkView(this).apply {
                inkColor = if (actor.isActive) codaPrimary() else codaNeutral()
                setStatus(ZWorkflowKit.actorMarkState(actor.state), false)
            },
        )
        head.addView(
            TextView(this).apply {
                text = actor.name.ifEmpty { actor.address.ifEmpty { "actor" } }
                textSize = 13f
                setTextColor(codaOnSurface())
                setPadding(dp(8), 0, dp(6), 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        val bits = mutableListOf<String>()
        if (actor.address.isNotEmpty()) bits += actor.address
        bits += ZWorkflowKit.actorStateLabel(actor.state)
        actor.phaseName?.takeIf { it.isNotEmpty() }?.let { bits += "阶段 $it" }
        if (actor.tokens.isNotEmpty()) bits += actor.tokens
        head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        head.addView(codaLine(bits.joinToString(" · "), 11f, codaNeutral()))
        wrap.addView(head)
        if (actor.activity.isNotEmpty()) {
            wrap.addView(codaLine(actor.activity, 11f, codaNeutral(), 2))
        }
        actor.task?.takeIf { it.isNotEmpty() }?.let {
            wrap.addView(codaLine("任务：$it", 11f, codaNeutral(), 2))
        }
        if (sessionId != null) {
            wrap.addView(codaLine("查看输出 ›", 11f, codaPrimary(), 2))
            wrap.isClickable = true
            wrap.setPadding(0, dp(6), 0, dp(6))
            wrap.setOnClickListener { showWorkflowActorOutput(actor, runId, sessionId) }
            wrap.setBackgroundResource(R.drawable.bg_tool_card)
            // 可点行给一次按下反馈：这里没有现成的 ripple，用透明度最直接。
            wrap.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        v
                            .animate()
                            .alpha(0.6f)
                            .setDuration(Motion.QUICK)
                            .start()
                    }

                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL,
                    -> {
                        v
                            .animate()
                            .alpha(1f)
                            .setDuration(Motion.QUICK)
                            .start()
                    }
                }
                false
            }
        }
        return wrap
    }

    /**
     * 工作流子智能体的输出面板。
     *
     * 与 [showSubagentSheet] 同一套渲染（子会话消息按真实消息画），区别只在于它从
     * 工作流卡进来、并跟随 run 的进度自动刷新，同时还能看到它属于哪个阶段。
     */
    private fun showWorkflowActorOutput(
        actor: ZWorkflowActor,
        runId: String?,
        childSessionId: String,
    ) {
        val title = actor.name.ifEmpty { actor.address.ifEmpty { "子智能体" } }
        val bits = mutableListOf<String>()
        if (actor.address.isNotEmpty()) bits += actor.address
        actor.phaseName?.takeIf { it.isNotEmpty() }?.let { bits += "阶段 $it" }
        bits += ZWorkflowKit.actorStateLabel(actor.state)
        if (actor.tokens.isNotEmpty()) bits += actor.tokens
        val host = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sheet =
            CodaSheet(this)
                .title(title)
                .subtitle(bits.joinToString(" · "))
                .content { col -> col.addView(host) }
        var ticker: Runnable? = null

        fun render() {
            fillSubagentConversation(host, actor.task, childSessionId)
        }
        render()
        // 仍在跑的 actor 跟一轮：3 秒刷新一次输出，关闭面板立刻停。
        // 这里只重渲染、不主动发请求：fillSubagentConversation 在自己判断"缓存为空且未失败"
        // 时才去 loadChildMessages，避免两条请求同时打同一个子会话。
        if (actor.isActive) {
            ticker =
                object : Runnable {
                    override fun run() {
                        render()
                        ui.postDelayed(this, 3000)
                    }
                }
            ui.postDelayed(ticker, 3000)
        }
        val stop = ticker
        sheet.onDismiss { stop?.let { ui.removeCallbacks(it) } }
        sheet.show()
    }

    private fun sheetSectionLabel(text: String): TextView {
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        return TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(neutral)
            typeface =
                android.graphics.Typeface.create(
                    "sans-serif-medium",
                    android.graphics.Typeface.NORMAL,
                )
            setPadding(0, dp(14), 0, dp(6))
        }
    }

    private fun sheetCodeBlock(text: String): TextView {
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        return TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(neutral)
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundResource(R.drawable.bg_tool_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
    }

    private fun prettyJson(s: String): String {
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

    /** 待办卡片：展示当前会话待办，最多 12 项。 */
    private fun buildTodoCard(todos: List<com.coda.mobileui.core.ZParse.ZTodo>): View {
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        val onSurface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                Color.BLACK,
            )
        val primary =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                androidx.appcompat.R.attr.colorPrimary,
                neutral,
            )
        val done = todos.count { it.status == "completed" }
        val wrap =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundResource(R.drawable.bg_todo_card)
                // 宽度与左右位置对齐输入框（composer_container 左右各 12dp），圆角同为 28dp。
                layoutParams =
                    LinearLayout
                        .LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            leftMargin = dp(12)
                            rightMargin = dp(12)
                            bottomMargin = dp(8)
                        }
            }
        wrap.addView(
            TextView(this).apply {
                text = "待办 · $done/${todos.size} 已完成"
                textSize = 12f
                setTextColor(neutral)
                setPadding(0, 0, 0, dp(4))
            },
        )
        todos.take(12).forEach { t ->
            // 生命周期映射（参考 React Bits Status Mark）：pending 虚线环 / running 旋转弧 / done 勾 / cancelled 叉
            val st =
                when (t.status) {
                    "completed" -> "done"
                    "in_progress" -> "running"
                    "cancelled" -> "cancelled"
                    "failed" -> "failed"
                    else -> "pending"
                }
            val prevSt = todoStatusCache[t.content]
            todoStatusCache[t.content] = st
            val row =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(3), 0, dp(3))
                }
            row.addView(
                StatusMarkView(this).apply {
                    inkColor = if (st == "running") primary else neutral
                    if (prevSt != null && prevSt != st) {
                        // 重建后从上一状态平滑切换（对齐 React Bits 的原地 morph）
                        setStatus(prevSt, animate = false)
                        setStatus(st, animate = true)
                    } else {
                        setStatus(st, animate = false)
                    }
                    layoutParams =
                        LinearLayout.LayoutParams(dp(17), dp(17)).apply {
                            topMargin = dp(2)
                            rightMargin = dp(9)
                        }
                },
            )
            row.addView(
                TextView(this).apply {
                    this.text = t.content
                    textSize = 13f
                    setTextColor(if (st == "done" || st == "cancelled") neutral else onSurface)
                    if (st == "done") {
                        if (prevSt == "done") {
                            paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                        } else {
                            // 刚完成：对齐原版，勾开始 60ms 后（即入场 180ms）划出删除线
                            postDelayed({
                                paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                            }, 180)
                        }
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            wrap.addView(row)
        }
        if (todos.size > 12) {
            wrap.addView(
                TextView(this).apply {
                    text = "… 还有 ${todos.size - 12} 项"
                    textSize = 12f
                    setTextColor(neutral)
                },
            )
        }
        return wrap
    }

    /** 当前待办：回合进行中优先用消息里的最新 TodoWrite；否则快照优先。 */
    private fun effectiveTodos(): List<com.coda.mobileui.core.ZParse.ZTodo> {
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

    /** 重建抽屉里的会话列表（真实会话）。 */
    private fun renderDrawerSessions() {
        val container = findViewById<LinearLayout>(R.id.drawer_content) ?: return
        (container.findViewWithTag<View>("sessions_host") as? View)?.let { container.removeView(it) }
        val inflater = LayoutInflater.from(this)
        val list =
            LinearLayout(this).apply {
                tag = "sessions_host"
                orientation = LinearLayout.VERTICAL
            }
        // 搜索入口只在全屏抽屉里露出：半屏抽屉的列表位置留给会话本身。
        list.addView(
            searchEntryRow().apply {
                tag = "drawer_search_entry"
                visibility = if (fullDrawer?.visibility == View.VISIBLE) View.VISIBLE else View.GONE
            },
        )
        // 本机会话 + 其他设备的缓存会话，平铺成一条列表；不按设备分组。
        val entries = mutableListOf<DrawerSessionEntry>()
        for (s in zc.sessions) entries.add(DrawerSessionEntry(s, com.coda.mobileui.core.DeviceStore.LOCAL_ID, null, false))
        for (device in com.coda.mobileui.core.DeviceStore
            .remotes(this)) {
            val array =
                com.coda.mobileui.core.DeviceStore
                    .cachedSessions(this, device.id)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                if (id.isBlank()) continue
                entries.add(
                    DrawerSessionEntry(
                        ZSessionInfo(
                            id = id,
                            title = obj.optString("title", ""),
                            status = obj.optString("status", "idle"),
                            mode = obj.optString("mode", ""),
                            updatedAt = obj.optLong("updatedAt", 0L),
                            workspacePath = obj.optString("workspace", "").ifBlank { null },
                            titleSource = null,
                        ),
                        device.id,
                        device.label.ifBlank { device.name },
                        true,
                    ),
                )
            }
        }
        val ordered = orderDrawerSessions(entries)
        ordered.forEachIndexed { index, entry ->
            val row =
                if (entry.cached) {
                    createCachedSessionRow(inflater, list, entry.session, entry.deviceId, entry.deviceLabel ?: "其他设备")
                } else {
                    createSessionRow(inflater, list, entry.session)
                }
            list.addView(
                row,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { if (index == 0) topMargin = dp(4) },
            )
        }
        container.addView(
            list,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }

    /** 启动时刷新所有已配对设备；失败只记录，不打扰用户。 */
    private fun refreshPairedDevices() {
        val devices =
            com.coda.mobileui.core.DeviceStore
                .remotes(this)
        if (devices.isEmpty()) return
        com.coda.mobileui.core.RemoteNodeSync.refreshAll(this, devices) { ok, _ ->
            if (ok > 0) {
                runOnUiThread {
                    renderDrawerSessions()
                    if (runTargetPanelOpen) buildRunTargetPanel()
                }
            }
        }
    }

    /** 缓存会话只读查看：显示已缓存的消息正文；不伪造远端可继续执行。 */
    private fun showCachedConversation(
        session: ZSessionInfo,
        deviceId: String,
        deviceLabel: String,
    ) {
        val messages =
            com.coda.mobileui.core.DeviceStore
                .cachedMessages(this, deviceId, session.id)
        if (messages.length() == 0) {
            snack("$deviceLabel 的「${session.title}」还没有缓存正文")
            return
        }
        val sheet = CodaSheet(this).title(session.title.ifEmpty { "缓存会话" })
        sheet.subtitle("$deviceLabel · 只读缓存")
        sheet.content { col ->
            for (i in 0 until messages.length()) {
                val message = messages.optJSONObject(i) ?: continue
                val role = if (message.optString("role") == "user") "你" else "Agent"
                col.addView(
                    TextView(this).apply {
                        text = "$role\n${message.optString("text", "")}"
                        textSize = 14f
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                        setTextColor(
                            com.google.android.material.color.MaterialColors.getColor(
                                this@MainActivity,
                                com.google.android.material.R.attr.colorOnSurface,
                                0xFF000000.toInt(),
                            ),
                        )
                    },
                )
            }
        }
        sheet.secondaryAction("关闭") { sheet.dismiss() }
        sheet.show()
    }

    /** 缓存会话行：只读投影，未连接时不允许继续执行。 */
    private fun createCachedSessionRow(
        inflater: LayoutInflater,
        container: LinearLayout,
        session: ZSessionInfo,
        deviceId: String,
        deviceLabel: String,
    ): View {
        val row = inflater.inflate(R.layout.view_drawer_conversation, container, false)
        row.tag = "cached:${session.id}"
        row.findViewById<TextView>(R.id.conv_status).visibility = View.GONE
        row.findViewById<TextView>(R.id.conv_title).text = session.title.ifEmpty { "未命名会话" }
        row.findViewById<TextView>(R.id.conv_summary).text = "$deviceLabel · 缓存"
        row.setOnClickListener {
            startActivity(
                android.content
                    .Intent(this, RemoteSessionActivity::class.java)
                    .putExtra(RemoteSessionActivity.EXTRA_DEVICE_ID, deviceId)
                    .putExtra(RemoteSessionActivity.EXTRA_SESSION_ID, session.id),
            )
        }
        return row
    }

    /**
     * 大屏判定：平板、折叠屏展开、以及足够宽的手机横屏。
     *
     * Claude 在这几类形态下把侧栏当常驻栏用，正文让位而不是被盖住；手机竖屏仍是覆盖式抽屉。
     */
    private fun isWideLayout(): Boolean {
        val cfg = resources.configuration
        return cfg.smallestScreenWidthDp >= 600 ||
            (cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && cfg.screenWidthDp >= 720)
    }

    /** 大屏下抽屉常开、去掉遮罩，并给正文让出抽屉宽度。 */
    private fun applyWideLayout() {
        val wide = isWideLayout()
        drawerLayout.setScrimColor(if (wide) android.graphics.Color.TRANSPARENT else 0x99000000.toInt())
        findViewById<View>(R.id.main_content)?.let { content ->
            content.setPadding(
                if (wide) dp(304) else 0,
                content.paddingTop,
                content.paddingRight,
                content.paddingBottom,
            )
        }
        if (wide && !drawerLayout.isDrawerOpen(Gravity.LEFT)) drawerLayout.openDrawer(Gravity.LEFT)
    }

    /** 会话点开：大屏保持侧栏常开，手机收起抽屉。 */
    private fun runSessionOpen(block: () -> Unit) {
        if (isWideLayout()) {
            hideFullDrawer()
            block()
        } else {
            collapseFullDrawerThen(block)
        }
    }

    /** 搜索入口的可见性跟着全屏抽屉走：半屏不出、全屏才出。 */
    private fun syncSearchEntryVisibility() {
        val row =
            findViewById<LinearLayout>(R.id.drawer_content)
                ?.findViewWithTag<View>("drawer_search_entry")
                ?: return
        row.visibility = if (fullDrawer?.visibility == View.VISIBLE) View.VISIBLE else View.GONE
    }

    /** 抽屉里的搜索入口，样式与抽屉里的其它动作行一致。 */
    private fun searchEntryRow(): View =
        TextView(this).apply {
            text = getString(R.string.drawer_search_hint)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(
                com.google.android.material.color.MaterialColors.getColor(
                    window.decorView,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                ),
            )
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = dp(10)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true
            setOnClickListener { showSearchPage() }
        }

    /** 一条真实会话行。 */
    private fun createSessionRow(
        inflater: LayoutInflater,
        container: LinearLayout,
        session: ZSessionInfo,
    ): View {
        val row = inflater.inflate(R.layout.view_drawer_conversation, container, false)
        row.tag = session.id
        // 已读标记不在行绑定里写（OCR #822）：每次状态变化/流式刷新都重建
        // 抽屉，逐行 markSessionSeen 是全量 prefs 扫描+主线程写盘。
        // 标记只发生在会话点开与当前会话首次渲染（见 openSession 路径）。
        val status = sessionConvStatus(session)
        row.findViewById<TextView>(R.id.conv_status).apply {
            val label =
                when (status) {
                    ConvStatus.WORKING -> getString(R.string.conv_status_working)
                    ConvStatus.WAITING -> getString(R.string.conv_status_waiting)
                    ConvStatus.DONE_UNREAD -> getString(R.string.conv_status_done)
                    ConvStatus.NONE -> null
                }
            if (label == null) {
                visibility = View.GONE
            } else {
                visibility = View.VISIBLE
                text = label
                setTextColor(
                    ContextCompat.getColor(
                        context,
                        when (status) {
                            ConvStatus.WORKING -> R.color.status_working
                            ConvStatus.WAITING -> R.color.status_waiting
                            else -> R.color.status_done
                        },
                    ),
                )
            }
        }
        row.findViewById<TextView>(R.id.conv_title).text = session.title.ifEmpty { "未命名会话" }
        // 先用缓存/占位把行画出来，git 与 PR 都放后台补齐：
        // renderDrawerSessions 每次 controller 状态变化都重建，
        // 同步 inspect 会在主线程为每个可见会话做磁盘/进程工作（#678）。
        val summaryView = row.findViewById<TextView>(R.id.conv_summary)
        val cachedGit = GitWorkspace.cached(session.workspacePath)
        summaryView.text = cachedGit?.branch ?: session.workspacePath ?: session.mode
        bindSessionPull(row, cachedGit)
        val path = session.workspacePath
        // 缓存过期也刷新（OCR #822）：只在 cachedGit==null 时 inspect 会让
        // 首次之后永远渲染旧分支名，应用外切分支永不反映。inspect 自带 TTL 去重。
        if (path != null && (cachedGit == null || GitWorkspace.cachedStale(path))) {
            val sessionId = session.id
            com.coda.mobileui.core.Bg.run {
                val info = GitWorkspace.inspect(path)
                runOnUiThread {
                    if (isFinishing || isDestroyed || row.tag != sessionId) return@runOnUiThread
                    info?.branch?.let { summaryView.text = it }
                    bindSessionPull(row, info)
                }
            }
        }
        row.setOnClickListener {
            SettingsStore.get(this).markSessionSeen(
                session.id,
                liveSessionIds = zc.sessions.map { it.id },
                liveSessionIdsFresh = zc.sessionsFresh,
            )
            pendingNewSession = false
            runSessionOpen {
                liveText.clear()
                messageViews.clear()
                liveReasoning.clear()
                reasoningViews.clear()
                reasoningCollapsed.clear()
                reasoningStart.clear()
                reasoningDone.clear()
                runningSince = null
                zc.openSession(session.id, null)
                chatView.visibility = View.VISIBLE
                emptyState.visibility = View.GONE
                hideSettingsPage()
                hideBotPage()
            }
        }
        // 长按进入会话的次级操作（目前是变更所属工作区）。
        row.setOnLongClickListener {
            showSessionWorkspaceSheet(session)
            true
        }
        return row
    }

    /**
     * 会话行的长按弹层：变更该会话所属的工作区。
     *
     * 工作区是会话的附属产物而非独立功能，所以入口挂在会话行上，也不新造工作区。
     */
    private fun showSessionWorkspaceSheet(session: ZSessionInfo) {
        if (isFinishing || isDestroyed) return
        val current = zc.workspacePath()
        val bound = session.workspacePath?.takeIf { it.isNotEmpty() }
        val sheet =
            CodaSheet(this)
                .compact()
                .title(session.title.ifEmpty { "未命名会话" })
                .subtitle("所属工作区：${bound ?: current}")
        val onSurface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                Color.BLACK,
            )
        sheet.content { col ->
            if (bound != null && bound != current) {
                col.addView(
                    sheetAction("改绑到当前工作区", current, onSurface) {
                        sheet.dismiss()
                        applySessionWorkspace(session, current)
                    },
                )
            }
            col.addView(
                sheetAction(getString(R.string.pick_other_directory), null, onSurface) {
                    // 就地换成目录选择器，不再关掉这张卡另开一张
                    DirectoryPicker.attachTo(sheet, this, "选择会话所属的工作区", File(bound ?: current)) { picked ->
                        applySessionWorkspace(session, picked.absolutePath)
                    }
                },
            )
        }
        sheet.show()
    }

    /** 弹层里的一行操作：主标题 + 可选灰字说明。 */
    private fun sheetAction(
        text: String,
        hint: String?,
        color: Int,
        click: () -> Unit,
    ): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(14), dp(2), dp(14))
            addView(
                TextView(this@MainActivity).apply {
                    this.text = text
                    textSize = 16f
                    setTextColor(color)
                },
            )
            if (!hint.isNullOrEmpty()) {
                addView(
                    TextView(this@MainActivity).apply {
                        this.text = hint
                        textSize = 12f
                        alpha = 0.6f
                        setTextColor(color)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    },
                )
            }
            setOnClickListener { click() }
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
    private fun sessionConvStatus(session: ZSessionInfo): ConvStatus {
        // 有未审批请求时优先显示「待处理」，即使内核状态仍是 running。
        if (!session.id.startsWith("cached:") && zc.hasPendingApproval(session.id)) return ConvStatus.WAITING
        return when (session.status) {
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
    }

    /** 抽屉排序：把会话状态映射成纯函数输入，规则见 core/DrawerOrdering.kt。 */
    private fun orderDrawerSessions(entries: List<DrawerSessionEntry>): List<DrawerSessionEntry> {
        val pending = zc.pendingApprovalSessionIds()
        val items =
            entries.map { entry ->
                val session = entry.session
                val state =
                    when {
                        entry.deviceId == com.coda.mobileui.core.DeviceStore.LOCAL_ID && session.id in pending -> {
                            com.coda.mobileui.core.DrawerOrdering.State.APPROVAL
                        }

                        sessionConvStatus(session) == ConvStatus.WAITING -> {
                            com.coda.mobileui.core.DrawerOrdering.State.WAITING
                        }

                        sessionConvStatus(session) == ConvStatus.WORKING -> {
                            com.coda.mobileui.core.DrawerOrdering.State.RUNNING
                        }

                        sessionConvStatus(session) == ConvStatus.DONE_UNREAD -> {
                            com.coda.mobileui.core.DrawerOrdering.State.UNREAD
                        }

                        else -> {
                            com.coda.mobileui.core.DrawerOrdering.State.IDLE
                        }
                    }
                com.coda.mobileui.core.DrawerOrdering.Item(
                    id = "${entry.deviceId}|${session.id}",
                    deviceId = entry.deviceId,
                    workspace = session.workspacePath,
                    state = state,
                    updatedAt = session.updatedAt,
                )
            }
        val byId = entries.associateBy { "${it.deviceId}|${it.session.id}" }
        return com.coda.mobileui.core.DrawerOrdering
            .order(items)
            .mapNotNull { byId[it.id] }
    }

    /** 右侧 PR 标记：工作区有远端仓库且已登录 GitHub 时，按当前分支查关联 PR。 */
    private fun bindSessionPull(
        row: View,
        git: GitWorkspace.Info?,
    ) {
        val owner = git?.owner
        val repo = git?.repo
        val branch = git?.branch
        if (owner.isNullOrEmpty() || repo.isNullOrEmpty() || branch.isNullOrEmpty()) return
        if (GitHub.loginName(this) == null) return
        val sessionId = row.tag as? String
        GitHub.fetchPullForBranch(this, owner, repo, branch) { pull ->
            if (pull == null || row.tag != sessionId) return@fetchPullForBranch
            val color =
                ContextCompat.getColor(
                    this,
                    when {
                        pull.merged -> R.color.pr_merged
                        pull.state == "closed" -> R.color.md3_error
                        else -> R.color.status_done
                    },
                )
            row.findViewById<ImageView>(R.id.conv_pr_icon).apply {
                visibility = View.VISIBLE
                setColorFilter(color)
            }
            row.findViewById<TextView>(R.id.conv_pr_number).apply {
                visibility = View.VISIBLE
                text = pull.number.toString()
                setTextColor(color)
            }
        }
    }

    /** 权限请求对话框：选项直接来自协议（options[].response 用于应答）。 */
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
                com.coda.mobileui.core.AppLog
                    .w("Chat", "销毁时拒绝暂缓请求失败：${it.message}")
            }
        }
        com.coda.mobileui.core.AppLog
            .i("Chat", "页面销毁，已拒绝 ${pending.size} 个未应答请求")
    }

    /** 当前暂缓提示条（OCR r8 medium）：单实例，重显前先撤下旧的。 */
    private var deferredSnackbar: Snackbar? = null

    /** 暂缓提示：一次只显示队首，处理完自动弹出下一个。 */
    private fun showDeferredSnackbar() {
        // 队列变化同步胶囊指示（#745）：空了恢复模型名，非空显示待处理数。
        syncHeaderPill()
        if (deferredRequests.isEmpty()) {
            deferredSnackbar?.dismiss()
            deferredSnackbar = null
            return
        }
        // 已有一条在显示就不再叠：onResume/胶囊点击/处理完都会走到这里，
        // 叠多条会让旧提示的「继续处理」答掉与对话框不对应的请求。
        // 但计数要原地刷新（OCR r9 medium）：否则队列变化后一直显示旧 N。
        deferredSnackbar?.let {
            if (it.isShown) {
                it.setText(getString(R.string.deferred_requests_snackbar, deferredRequests.size))
                return
            }
        }
        val root = findViewById<View>(android.R.id.content) ?: return
        deferredSnackbar?.dismiss()
        val bar =
            Snackbar
                .make(root, getString(R.string.deferred_requests_snackbar, deferredRequests.size), Snackbar.LENGTH_INDEFINITE)
                .setAction("继续处理") {
                    val pending = deferredRequests.removeFirstOrNull() ?: return@setAction
                    // 先撤下自己再弹下一个：旧条目的回调不得再响应新队首。
                    deferredSnackbar?.dismiss()
                    deferredSnackbar = null
                    if (pending.question) {
                        showUserInputDialog(pending.id, pending.params)
                    } else {
                        showPermissionDialog(pending.id, pending.params)
                    }
                    showDeferredSnackbar()
                }
        deferredSnackbar = bar
        bar.show()
    }

    /** 「稍后处理」行：不自动拒绝，改由提示条提供继续入口。 */
    private fun addDeferRow(
        col: LinearLayout,
        request: DeferredRequest,
        sheet: CodaSheet,
        markResponded: () -> Unit,
    ) {
        val color =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        col.addView(
            TextView(this).apply {
                text = "稍后处理"
                textSize = 14f
                setTextColor(color)
                setPadding(dp(2), dp(14), dp(2), dp(14))
                setOnClickListener {
                    markResponded()
                    deferredRequests.addLast(request)
                    clearPendingPermission()
                    sheet.dismiss()
                    showDeferredSnackbar()
                }
            },
        )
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
        val sheet =
            CodaSheet(this)
                .compact()
                .title("权限请求：$toolName")
                .subtitle(reason.ifEmpty { "该操作需要你的确认。" })
        sheet.onDismiss {
            if (!responded) {
                // 下拉 / 点遮罩 / 返回键关闭不等于拒绝（#52）：
                // 用户可能只是想看后面的对话，误触就把工具授权永久拒了、
                // 那一轮直接中断。改成入暂缓队列，由提示条提供继续入口。
                responded = true
                deferredRequests.addLast(DeferredRequest(requestId, params, question = false))
                clearPendingPermission()
                showDeferredSnackbar()
            }
        }
        sheet.content { col ->
            val onSurface =
                com.google.android.material.color.MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurface,
                    Color.BLACK,
                )
            labels.forEachIndexed { index, label ->
                col.addView(
                    TextView(this).apply {
                        text = label
                        textSize = 16f
                        setTextColor(onSurface)
                        setPadding(dp(2), dp(14), dp(2), dp(14))
                        setOnClickListener {
                            responded = true
                            val resp =
                                options?.optJSONObject(index)?.optJSONObject("response")
                                    ?: org.json.JSONObject().put("decision", "deny")
                            zc.runtime.respond(requestId, resp)
                            clearPendingPermission()
                            sheet.dismiss()
                        }
                    },
                )
            }
            addDeferRow(col, DeferredRequest(requestId, params, question = false), sheet) { responded = true }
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
        val sheet =
            CodaSheet(this)
                .compact()
                .title(questionText)
        sheet.onDismiss {
            if (!responded) {
                // 与权限弹窗一致：关闭不等于拒绝，入暂缓队列（#52）。
                responded = true
                deferredRequests.addLast(DeferredRequest(requestId, params, question = true))
                clearPendingPermission()
                showDeferredSnackbar()
            }
        }
        if (labels.isNotEmpty()) {
            sheet.content { col ->
                val onSurface =
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurface,
                        Color.BLACK,
                    )
                labels.forEachIndexed { index, label ->
                    col.addView(
                        TextView(this).apply {
                            text = label
                            textSize = 16f
                            setTextColor(onSurface)
                            setPadding(dp(2), dp(14), dp(2), dp(14))
                            setOnClickListener {
                                responded = true
                                respondUserInput(
                                    requestId,
                                    questionText,
                                    values.getOrElse(index) { labels[index] },
                                )
                                sheet.dismiss()
                            }
                        },
                    )
                }
                addDeferRow(col, DeferredRequest(requestId, params, question = true), sheet) { responded = true }
            }
            sheet.show()
        } else {
            val input = EditText(this)
            sheet.content { col ->
                addDeferRow(col, DeferredRequest(requestId, params, question = true), sheet) { responded = true }
                col.addView(
                    input,
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(10) },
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
                respondUserInput(requestId, questionText, input.text.toString())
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

    /** 用户处理完一次等待后，清掉标记并让宠物条回到运行态。 */
    private fun clearPendingPermission() {
        pendingPermissionName = null
        petActivity = ""
        syncPet()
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

    private fun controllerStrengthIndex(): Int {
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

    // ------------------------------------------------------------ 斜杠命令

    /** 数据源变化时（如核心启动完成填充命令表），如果用户正在输入“/”，自动刷新建议条。 */
    private fun refreshSlashPanelIfTyping() {
        val t = inputMessage.text?.toString().orEmpty()
        if (t.startsWith("/") && !t.contains(' ') && !t.contains('\n')) {
            updateSlashPanel()
        }
    }

    /** 输入以“/”开头且还没打空格时，浮出命令建议条。 */
    private fun updateSlashPanel() {
        val text = inputMessage.text?.toString().orEmpty()
        val query =
            when {
                !text.startsWith("/") -> null
                text.contains(' ') || text.contains('\n') -> null
                else -> text.substring(1)
            }
        if (query == null || zc.slashCommands.isEmpty()) {
            hideSlashPanel()
            return
        }
        val matched = zc.slashCommands.filter { it.name.startsWith(query, true) }.take(8)
        if (matched.isEmpty()) {
            hideSlashPanel()
            return
        }
        showSlashPanel(matched)
    }

    private fun showSlashPanel(commands: List<com.coda.mobileui.core.ZSlashCommand>) {
        hideSlashPanel()
        val overlay = findViewById<View>(android.R.id.content) as? ViewGroup ?: return
        val store = SettingsStore.get(this)
        val onSurface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                Color.BLACK,
            )
        val secondary =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )
        val surfaceBg =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSurfaceContainerHigh,
                0xFFEFEFEF.toInt(),
            )
        val recent =
            store.slashRecent
                .mapNotNull { n -> commands.find { it.name == n } }
                .take(2)
        val others = commands.filter { c -> recent.none { it.name == c.name } }.take(6)
        val panel =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(4))
                background =
                    android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(surfaceBg)
                    }
                elevation = dp(8).toFloat()
            }

        fun addGroup(title: String) {
            panel.addView(
                TextView(this).apply {
                    text = title
                    textSize = 12f
                    setTextColor(secondary)
                    setPadding(dp(16), dp(7), dp(16), dp(2))
                },
            )
        }

        fun addCommandRow(
            cmd: com.coda.mobileui.core.ZSlashCommand,
            iconRes: Int,
        ) {
            val row =
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(9), dp(16), dp(9))
                    val tv = android.util.TypedValue()
                    if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                        setBackgroundResource(tv.resourceId)
                    }
                }
            row.addView(
                ImageView(this).apply {
                    setImageResource(iconRes)
                    setColorFilter(secondary)
                    layoutParams = LinearLayout.LayoutParams(dp(17), dp(17)).apply { rightMargin = dp(12) }
                },
            )
            row.addView(
                TextView(this).apply {
                    text = "/" + cmd.name
                    textSize = 15f
                    setTextColor(onSurface)
                    maxLines = 1
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            if (cmd.description.isNotEmpty()) {
                row.addView(
                    TextView(this).apply {
                        text = cmd.description
                        textSize = 12f
                        setTextColor(secondary)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) },
                )
            }
            row.setOnClickListener {
                store.addSlashRecent(cmd.name)
                inputMessage.setText("/" + cmd.name + " ")
                inputMessage.setSelection(inputMessage.text?.length ?: 0)
                hideSlashPanel()
            }
            panel.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        if (recent.isNotEmpty()) {
            addGroup("最近使用")
            recent.forEach { addCommandRow(it, R.drawable.ic_clock) }
        }
        if (others.isNotEmpty()) {
            addGroup("命令")
            others.forEach { addCommandRow(it, R.drawable.ic_command) }
        }
        // 底部分割线 + "输入搜索…" 提示（过滤随输入框实时进行）
        panel.addView(
            View(this).apply {
                setBackgroundColor(
                    androidx.core.graphics.ColorUtils
                        .setAlphaComponent(secondary, 28),
                )
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1),
        )
        panel.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                addView(
                    ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_search)
                        setColorFilter(secondary)
                        layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { rightMargin = dp(8) }
                    },
                )
                addView(
                    TextView(this@MainActivity).apply {
                        text = "输入搜索…"
                        textSize = 12f
                        setTextColor(secondary)
                    },
                )
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val lp =
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        lp.gravity = Gravity.BOTTOM or Gravity.START
        lp.marginStart = dp(8)
        lp.marginEnd = dp(8)
        panel.layoutParams = lp
        overlay.addView(panel)
        slashPanel = panel
        panel.post {
            val composer = findViewById<View>(R.id.composer_container) ?: return@post
            val cLoc = IntArray(2)
            val oLoc = IntArray(2)
            composer.getLocationOnScreen(cLoc)
            overlay.getLocationOnScreen(oLoc)
            lp.bottomMargin = (oLoc[1] + overlay.height - cLoc[1]).coerceAtLeast(0)
            panel.layoutParams = lp
        }
    }

    private fun hideSlashPanel() {
        slashPanel?.let { panel ->
            (panel.parent as? ViewGroup)?.removeView(panel)
        }
        slashPanel = null
    }

    /** 全屏任意位置右滑都能打开抽屉（DrawerLayout 默认只认边缘手势）。 */
    private var edgeSwipeStartX = 0f
    private var edgeSwipeStartY = 0f

    /** 全屏抽屉（抽屉已打开时再右滑进入）：底部搜索栏 + 右上角两个按钮 + 会话列表。 */
    private var fullDrawer: View? = null

    /** 抽屉向右展开为全屏：同一个面板变宽；会话列表沿用同一份，直接移动到新位置。 */
    private fun showFullDrawer() {
        val host = findViewById<View>(R.id.nav_view) as? ViewGroup ?: return
        val view = host.findViewWithTag<View>("drawer_full") ?: return
        if (!drawerLayout.isDrawerOpen(Gravity.LEFT)) drawerLayout.openDrawer(Gravity.LEFT)

        val screenWidth = resources.displayMetrics.widthPixels
        view.visibility = View.VISIBLE
        view.alpha = 1f
        animateDrawerWidth(dp(304), screenWidth, Motion.EMPHASIZED)
        setDrawerRounded(false)
        syncSearchEntryVisibility()

        // 半屏顶部的两个动作行在全屏里变成右上角图标：高度塌陷 + 淡出（避免下方列表突跳）
        host.findViewWithTag<View>("drawer_actions")?.let { actions ->
            collapseDrawerActions(actions, show = false)
        }
        // 列表底部为搜索框让出空间（平滑过渡）
        animateDrawerContentPadding(host, dp(96))

        // 搜索框上浮出现
        view.findViewWithTag<View>("full_search")?.let { search ->
            search.visibility = View.VISIBLE
            search.alpha = 0f
            search.translationY = dp(28).toFloat()
            search
                .animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(Motion.EMPHASIZED)
                .start()
        }
        // 新对话与设置从左侧移动到右上角
        shiftHeaderButtons(view, fromLeft = true)
    }

    /** 抽屉底色：半屏带右缘圆角，全屏时换成同底色的方角版本，避免露出下层内容。 */
    private fun setDrawerRounded(rounded: Boolean) {
        val host = findViewById<View>(R.id.nav_view) ?: return
        host.setBackgroundResource(
            if (rounded) R.drawable.bg_drawer else R.drawable.bg_drawer_full,
        )
    }

    /** 面板宽度动画：抽屉展开成整屏，或收回到抽屉宽度。 */
    private fun animateDrawerWidth(
        from: Int,
        to: Int,
        duration: Long,
    ) {
        val host = findViewById<View>(R.id.nav_view) ?: return
        ValueAnimator.ofInt(from, to).apply {
            this.duration = duration
            // 抽屉开合是「跟手后落位」：用 glide 的长尾减速收住，避免线性走完的硬停。
            interpolator = Motion.GLIDE
            addUpdateListener { anim ->
                val params = host.layoutParams
                params.width = anim.animatedValue as Int
                host.layoutParams = params
            }
            start()
        }
    }

    /** 抽屉动作行（新对话/设置）收起或展开：高度动画，避免下方列表突跳。 */
    private var drawerActionsFullHeight = 0

    private fun collapseDrawerActions(
        actions: View,
        show: Boolean,
    ) {
        actions.animate().cancel()
        if (drawerActionsFullHeight <= 0) {
            drawerActionsFullHeight = actions.height.takeIf { it > 0 } ?: dp(96)
        }
        val full = drawerActionsFullHeight
        actions.visibility = View.VISIBLE
        val from = if (show) 0 else (actions.height.takeIf { it > 0 } ?: full)
        val to = if (show) full else 0
        actions.alpha = if (show) 0f else 1f
        val anim =
            ValueAnimator.ofInt(from, to).apply {
                duration = Motion.STANDARD
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { a ->
                    val h = a.animatedValue as Int
                    actions.layoutParams = actions.layoutParams.apply { height = h }
                    actions.requestLayout()
                }
            }
        anim.addListener(
            object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (show) {
                        actions.layoutParams = actions.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                        actions.requestLayout()
                        actions
                            .animate()
                            .alpha(1f)
                            .setDuration(Motion.QUICK)
                            .start()
                    } else {
                        actions.visibility = View.GONE
                        actions.layoutParams = actions.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                        actions.requestLayout()
                        actions.alpha = 1f
                    }
                }
            },
        )
        anim.start()
    }

    /** 抽屉列表底部留白动画（半屏 ↔ 全屏为搜索框让位）。 */
    private fun animateDrawerContentPadding(
        host: ViewGroup,
        targetBottom: Int,
    ) {
        val content = host.findViewById<View>(R.id.drawer_content) ?: return
        val anim =
            ValueAnimator.ofInt(content.paddingBottom, targetBottom).apply {
                duration = Motion.STANDARD
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { a ->
                    content.setPaddingRelative(content.paddingStart, content.paddingTop, content.paddingEnd, a.animatedValue as Int)
                }
            }
        anim.start()
    }

    /** 全屏抽屉顶部两个按钮：展开时从左侧滑到右上角，收起时反向滑回。 */
    private fun shiftHeaderButtons(
        view: View,
        fromLeft: Boolean,
    ) {
        val row = view.findViewWithTag<View>("full_header") as? ViewGroup ?: return
        val offset = -(resources.displayMetrics.widthPixels - dp(304)).toFloat()
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            if (fromLeft) {
                child.translationX = offset
                child.alpha = 0.4f
                child
                    .animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(Motion.EMPHASIZED)
                    .start()
            } else {
                child
                    .animate()
                    .translationX(offset)
                    .alpha(0.4f)
                    .setDuration(Motion.STANDARD)
                    .start()
            }
        }
    }

    /** 全屏抽屉收回半屏：面板宽度回到抽屉宽度，列表保持原位只随面板变窄，抽屉保持打开。 */
    private fun hideFullDrawer(duration: Long = 200) {
        val host = findViewById<View>(R.id.nav_view) as? ViewGroup ?: return
        val view = host.findViewWithTag<View>("drawer_full") ?: return
        view.postDelayed({ syncSearchEntryVisibility() }, duration + 20)
        val screenWidth = resources.displayMetrics.widthPixels

        // 搜索框下沉淡出
        view
            .findViewWithTag<View>("full_search")
            ?.animate()
            ?.alpha(0f)
            ?.translationY(dp(24).toFloat())
            ?.setDuration(Motion.QUICK)
            ?.start()
        // 两个按钮滑回左侧
        shiftHeaderButtons(view, fromLeft = false)
        view.postDelayed({
            view.visibility = View.GONE
            view.findViewWithTag<View>("full_search")?.visibility = View.GONE
        }, duration)
        // 半屏顶部的两个动作行淡入回来（高度展开）
        host.findViewWithTag<View>("drawer_actions")?.let { actions ->
            collapseDrawerActions(actions, show = true)
        }
        // 列表底部留白恢复
        animateDrawerContentPadding(host, dp(16))
        animateDrawerWidth(screenWidth, dp(304), duration)
        view.postDelayed({ setDrawerRounded(true) }, duration)
    }

    /**
     * 全屏抽屉里点会话或新对话：先快速收回半屏，再收起抽屉，最后执行动作。
     * 不在全屏状态时直接收起抽屉。
     */
    private fun collapseFullDrawerThen(action: () -> Unit) {
        val host = findViewById<View>(R.id.nav_view) as? ViewGroup
        val full = host?.findViewWithTag<View>("drawer_full")
        if (host == null || full == null || full.visibility != View.VISIBLE) {
            drawerLayout.closeDrawer(Gravity.LEFT)
            action()
            return
        }
        hideFullDrawer(COLLAPSE_DURATION)
        drawerLayout.postDelayed({
            drawerLayout.closeDrawer(Gravity.LEFT)
            action()
        }, COLLAPSE_DURATION)
    }

    /** 抽屉收成半屏后把状态复位（不做动画）：宽度、动作行、列表留白、圆角背景。 */
    private fun resetDrawerToCompact() {
        val host = findViewById<View>(R.id.nav_view) as? ViewGroup ?: return
        val params = host.layoutParams
        params.width = dp(304)
        host.layoutParams = params
        host.findViewWithTag<View>("drawer_full")?.let { full ->
            full.visibility = View.GONE
            full.findViewWithTag<View>("full_search")?.visibility = View.GONE
        }
        host.findViewWithTag<View>("drawer_actions")?.let { actions ->
            actions.visibility = View.VISIBLE
            actions.alpha = 1f
            actions.layoutParams = actions.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            actions.requestLayout()
        }
        host.findViewById<View>(R.id.drawer_content)?.setPaddingRelative(0, dp(8), 0, dp(16))
        setDrawerRounded(true)
    }

    private fun buildFullDrawer(): View {
        val surface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSurface,
                Color.WHITE,
            )
        val onSurface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                Color.BLACK,
            )
        val root =
            FrameLayout(this).apply {
                tag = "drawer_full"
                visibility = View.GONE
                // 只覆盖按钮与搜索框，中间保持透明：会话列表沿用抽屉里那一份，展开时直接移动。
                // 不能设 isClickable：可点击的 ViewGroup 会吃掉子 View 没处理的触摸，
                // 中间透明区域的点击与滚动就传不到下面的会话列表（#675）。
                isClickable = false
                layoutParams =
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
            }

        // 顶部：右上角两个按钮（新对话 / 设置）
        val header =
            LinearLayout(this).apply {
                tag = "full_header"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                // 与主页顶栏对齐：同样的按钮尺寸与纵向中心线；左右留出一点间距
                setPadding(dp(8), topSafeInset() + dp(4), dp(8), 0)
            }
        val newChat =
            ImageButton(this).apply {
                setImageResource(R.drawable.ic_new_chat)
                setBackgroundResource(R.drawable.bg_circle_button)
                contentDescription = getString(R.string.nav_new_chat)
                setColorFilter(onSurface)
                setOnClickListener {
                    collapseFullDrawerThen {
                        // 新对话会清空输入：先留一份草稿，给一次撤销机会。
                        val draft = inputMessage.text?.toString().orEmpty()
                        inputMessage.text?.clear()
                        if (draft.isNotBlank()) {
                            Snackbar
                                .make(findViewById(android.R.id.content), "已清空输入", Snackbar.LENGTH_LONG)
                                .setAction("撤销") {
                                    inputMessage.setText(draft)
                                    inputMessage.setSelection(draft.length)
                                    updateSendAvailability()
                                }.show()
                        }
                        hideSettingsPage()
                        pendingNewSession = true
                        composerWorkspace = null
                        showEmptyState()
                        syncHeaderPill()
                        updateSendAvailability()
                    }
                }
            }
        val settings =
            ImageButton(this).apply {
                setImageResource(R.drawable.ic_settings)
                setBackgroundResource(R.drawable.bg_circle_button)
                contentDescription = getString(R.string.nav_settings)
                setColorFilter(onSurface)
                setOnClickListener {
                    collapseFullDrawerThen { openSettingsPage() }
                }
            }
        header.addView(newChat, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(
            settings,
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) },
        )
        root.addView(
            header,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        // 底部：搜索栏
        val searchCard =
            com.google.android.material.card.MaterialCardView(this).apply {
                tag = "full_search"
                visibility = View.GONE
                layoutParams =
                    FrameLayout
                        .LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM,
                        ).apply {
                            leftMargin = dp(16)
                            rightMargin = dp(16)
                            bottomMargin = dp(16) + systemNavigationBarHeight()
                        }
                setCardBackgroundColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this@MainActivity,
                        com.google.android.material.R.attr.colorSurfaceContainer,
                        surface,
                    ),
                )
                radius = dp(28).toFloat()
                cardElevation = 0f
            }
        val searchRow =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(4), dp(14), dp(4))
            }
        searchRow.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_search)
                setColorFilter(onSurface)
            },
            LinearLayout.LayoutParams(dp(20), dp(20)),
        )
        searchRow.addView(
            EditText(this).apply {
                hint = getString(R.string.drawer_search_hint)
                background = null
                setTextColor(onSurface)
                setHintTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this@MainActivity,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        onSurface,
                    ),
                )
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                setPadding(dp(10), dp(12), 0, dp(12))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        searchCard.addView(searchRow)
        root.addView(searchCard)
        return root
    }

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
            outsideSessionPage = showingSettings || showingBot || showingSearch,
            fullDrawerVisible = fullDrawer?.visibility == View.VISIBLE,
            drawerOpen = drawerLayout.isDrawerOpen(Gravity.LEFT),
            workspaceDragActive = workspaceDragActive,
            dragStartPx = dp(WorkspaceGesturePolicy.DRAG_START_DP),
            edgePx = dp(WorkspaceGesturePolicy.EDGE_DP),
            screenWidth = resources.displayMetrics.widthPixels,
        )

    /** 输入法是否正在显示：收起即视为失焦（不看控件的真实焦点）。 */
    private var imeVisible = false

    /** 面板开合、输入框焦点变化都走这里，保证状态随时是最新的。 */
    private fun updateSwipeIntercept() {
        val panelOpen =
            findViewById<View>(R.id.model_panel_scrim)?.visibility == View.VISIBLE
        // 输入状态以输入法是否显示为准：键盘收起就算失焦，拦截随之解除
        val typing = imeVisible && !inputMessage.text.isNullOrEmpty()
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
                            drawerLayout.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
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
                        drawerLayout.openDrawer(Gravity.LEFT)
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
                        drawerLayout.closeDrawer(Gravity.LEFT)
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
                        drawerLayout.openDrawer(Gravity.LEFT)
                    }

                    WorkspaceGestureAction.ShowFullDrawer -> {
                        showFullDrawer()
                    }

                    WorkspaceGestureAction.HideFullDrawer -> {
                        hideFullDrawer()
                    }

                    WorkspaceGestureAction.CloseDrawer -> {
                        drawerLayout.closeDrawer(Gravity.LEFT)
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

    override fun onResume() {
        super.onResume()
        // Bot 改名或改形象后，侧边栏与待发内容无需重建整页即可同步名称。
        findViewById<View>(R.id.drawer_content)
            ?.findViewWithTag<View>("drawer_bot")
            ?.findViewById<TextView>(R.id.action_title)
            ?.text =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
                .name
        // 回前台恢复定时轮询节奏（#222）。start 幂等（ensureRunning 已跑就返回）：
        // 兜住「上一个实例 finishing 停掉调度、内核仍活着」的窗口，
        // 以及任何原因导致的停摆——setForeground 只调间隔，不会重启（#746）。
        com.coda.mobileui.core.AutomationScheduler
            .start(zc)
        com.coda.mobileui.core.AutomationScheduler
            .hostResumed()
        // 暂缓队列非空时重挂提示（#745）：Snackbar 可被滑走/被其他提示顶掉，
        // 消失后队列没有任何 UI 入口，内核无限等待。回前台就重新展示。
        if (deferredRequests.isNotEmpty()) showDeferredSnackbar()
        // 浏览器控制引擎需要 Activity 承载隐藏 WebView。
        BrowserControl.attachActivity(this)
        // 从设置页回来时，宠物形象与三项开关可能已经改过，这里重新套一遍。
        applyPetSettings()
        // 实验性 Web UI：开关开着且资产就位时自动恢复服务（App 重启后端口会换新，
        // 由设置页与通知里的地址兜底展示）。启动失败只落日志，不打扰界面。
        if (SettingsStore.get(this).webUiEnabled && !WebUiHost.isRunning() && WebUiHost.isDownloaded(this)) {
            Bg.run {
                val err = WebUiHost.start(this)
                if (err != null) AppLog.w("WebUi", "自动恢复失败：$err")
            }
        }
        if (consumeOpenDrawerRequest()) {
            drawerLayout.openDrawer(Gravity.LEFT)
        }
    }

    /** 进入工作台。[startFraction] 是左滑时已经拖出的比例，工具栏按钮进入时为 0。 */
    private fun openWorkspace(startFraction: Float = 0f) {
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
        val host = findViewById<android.view.ViewGroup>(android.R.id.content) ?: return
        var preview = host.findViewWithTag<android.view.View>("workspace_drag_preview")
        if (preview == null) {
            preview =
                android.view.View(this).apply {
                    tag = "workspace_drag_preview"
                    // 与页面同一身份：右侧锚定、左侧留圆角，松手时不再是「一块方色板」。
                    background =
                        android.graphics.drawable.GradientDrawable().apply {
                            setColor(attrColor(com.google.android.material.R.attr.colorSurface, Color.WHITE))
                            cornerRadii =
                                floatArrayOf(
                                    dp(16).toFloat(),
                                    dp(16).toFloat(),
                                    0f,
                                    0f,
                                    0f,
                                    0f,
                                    dp(16).toFloat(),
                                    dp(16).toFloat(),
                                )
                        }
                    layoutParams =
                        android.widget.FrameLayout.LayoutParams(
                            0,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            Gravity.END,
                        )
                }
            host.addView(preview)
        }
        val width = distance.coerceIn(0, screen)
        preview.layoutParams = preview.layoutParams.apply { this.width = width }
        preview.requestLayout()
    }

    /** 收尾：取消或提交都从这里走，保证预览一定被移除，不会永久盖住界面。 */
    private fun finishWorkspaceDrag(
        distance: Int,
        cancelled: Boolean,
    ) {
        val host = findViewById<android.view.ViewGroup>(android.R.id.content)
        val preview = host?.findViewWithTag<android.view.View>("workspace_drag_preview")
        val screen = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val fraction = if (cancelled) 0f else (distance.toFloat() / screen).coerceIn(0f, 1f)
        val token = ++workspacePreviewToken
        if (preview != null) {
            preview.animate().cancel()
            // 提交时留一小段让工作区先画出来；用代号避免把下一轮手势的预览删掉。
            preview.postDelayed(
                {
                    if (token == workspacePreviewToken) {
                        (preview.parent as? android.view.ViewGroup)?.removeView(preview)
                    }
                },
                120,
            )
        }
        if (!cancelled && fraction >= WorkspaceGesturePolicy.COMMIT_FRACTION) {
            openWorkspace(fraction)
        }
    }

    /** 打开设置：主区域换页 + 抽屉收起（与新对话同一层级，不新开页面）。 */
    private fun openSettingsPage() {
        hideBotPage()
        hideSearchPage()
        showingSettings = true
        drawerLayout.closeDrawer(Gravity.LEFT)
        emptyState.visibility = View.GONE
        chatView.visibility = View.GONE
        findViewById<View>(R.id.composer_container).visibility = View.GONE
        // 顶栏属于会话页，设置页里不显示
        (findViewById<View>(R.id.header_pill)?.parent as? ViewGroup)?.visibility = View.GONE
        // 设置页不是会话页：手势必须按"设置页"那套判定（见 dispatchTouchEvent），
        // 否则在设置页右滑会被当成主界面手势，误开工作区。
        updateSwipeIntercept()
        renderSettingsPage()
    }

    /** 切回会话时把设置页收起。 */
    private fun hideSettingsPage() {
        showingSettings = false
        (chatView.parent as? ViewGroup)
            ?.findViewWithTag<LinearLayout>("settings_page")
            ?.visibility = View.GONE
        (findViewById<View>(R.id.header_pill)?.parent as? ViewGroup)?.visibility = View.VISIBLE
        findViewById<View>(R.id.composer_container).visibility = View.VISIBLE
        // 设置页里可能改过宠物形象与开关，回到会话时对齐一次
        applyPetSettings()
        // 输入框的 Markdown 渲染开关同理，设置页是主区域内换页、不触发 onResume
        inputMessage.renderEnabled = SettingsStore.get(this).inputMarkdownPreview
        // 回到会话页，手势拦截规则随之恢复
        updateSwipeIntercept()
    }

    private fun renderSettingsPage() {
        val page = settingsPage()
        page.findViewById<View>(R.id.settings_page_back).setOnClickListener {
            drawerLayout.openDrawer(Gravity.LEFT)
        }
        val container = page.findViewById<LinearLayout>(R.id.settings_page_container)
        // 必须先清空：每次从抽屉点「设置」都会重新渲染一遍，
        // 不清空就会在同一个容器里一层层追加出多份一模一样的设置列表。
        container.removeAllViews()
        SettingsViewBuilder.render(
            this,
            container,
            SettingsData.home(this),
        ) { target ->
            startActivity(
                Intent(this, SettingsDetailActivity::class.java)
                    .putExtra(SettingsDetailActivity.EXTRA_PAGE, target),
            )
            // 设置页 → 一级页（点设置项打开的那一层）用系统默认转场。
            // 之前套的是自定义方向动画，实测有明显顿挫：两个 Activity 都要
            // 在转场期间完成初始布局，位移叠加后看起来一顿一顿的。
            // 方向性动画只保留给一级页 → 二级页（同一 Activity 内的
            // navigatePage，那段只动 View，开销小、也更需要方向感）。
        }
    }

    /**
     * 搜索页里的非会话结果。
     *
     * 设置与 Coda Bot 属于轻量对象，随时可查；图片要扫目录，按其体量代价高，
     * 只在充电时纳入（对齐“只在部分情况下索引”的要求），避免常态耗电。
     */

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
            com.coda.mobileui.core.Bg.run {
                val dir = java.io.File(filesDir, "search/sessions")
                runCatching {
                    dir.mkdirs()
                    snapshot.forEach { (id, body) -> java.io.File(dir, "$id.txt").writeText(body) }
                }.onFailure {
                    com.coda.mobileui.core.AppLog
                        .w("Search", "写会话索引失败：${it.message}")
                }
            }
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
                                .append('x')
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

    private fun searchExtras(
        q: String,
        sessionSnapshot: List<com.coda.mobileui.core.ZSessionInfo> = zc.sessionSnapshot(),
    ): List<SessionSearchPage.Extra> {
        val out = mutableListOf<SessionSearchPage.Extra>()
        // 会话正文：用户消息、AI 回复都在里面；命中的那一行当作摘要。
        runCatching {
            java.io.File(filesDir, "search/sessions").listFiles()?.forEach { f ->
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
                            SessionSearchPage.Extra(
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
                        SessionSearchPage.Extra(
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
                    SessionSearchPage.Extra("设置", c.title, c.summary) {
                        startActivity(
                            Intent(this, SettingsDetailActivity::class.java)
                                .putExtra(SettingsDetailActivity.EXTRA_PAGE, c.page),
                        )
                    }
            }
        return out
    }

    /**
     * 进入会话搜索页：与设置页、Bot 页同级，只在内容区换页。
     *
     * 形态对齐 Claude 安卓端：搜索独立成页（内部屏名 SearchChats），入口在侧栏与首页；
     * 结果行是「标题命中 + 一行上下文」，对应其接口里的 title_matches 与 matched_snippet。
     */
    private fun showSearchPage() {
        if (showingSearch) return
        // 三个页共用内容区：进来之前先把另外两个收掉。
        hideSettingsPage()
        hideBotPage()
        drawerLayout.closeDrawer(Gravity.LEFT)
        emptyState.visibility = View.GONE
        chatView.visibility = View.GONE
        findViewById<View>(R.id.composer_container).visibility = View.GONE
        (findViewById<View>(R.id.header_pill)?.parent as? ViewGroup)?.visibility = View.GONE
        val area = findViewById<FrameLayout>(R.id.content_area) ?: return
        val page =
            searchPage
                ?: SessionSearchPage(
                    this,
                    sessions = { zc.sessions },
                    extras = { q, snapshot -> searchExtras(q, snapshot) },
                    zcSessionSnapshot = { zc.sessionSnapshot() },
                    onClose = { hideSearchPage() },
                    onPick = { openSessionFromSearch(it) },
                ).also { searchPage = it }
        if (page.view.parent == null) area.addView(page.view, FrameLayout.LayoutParams(-1, -1))
        page.view.visibility = View.VISIBLE
        page.open()
        showingSearch = true
        updateSwipeIntercept()
    }

    /** 退出搜索页：回到原来的会话或空态。 */
    private fun hideSearchPage() {
        if (!showingSearch) return
        showingSearch = false
        searchPage?.close()
        searchPage?.view?.visibility = View.GONE
        (findViewById<View>(R.id.header_pill)?.parent as? ViewGroup)?.visibility = View.VISIBLE
        findViewById<View>(R.id.composer_container).visibility = View.VISIBLE
        if (messageViews.isNotEmpty() || zc.currentSessionId != null) {
            chatView.visibility = View.VISIBLE
            emptyState.visibility = View.GONE
        } else {
            chatView.visibility = View.GONE
            showEmptyState()
        }
        updateSwipeIntercept()
    }

    /** 搜索结果点选：收起搜索页并切到那条会话。 */
    private fun openSessionFromSearch(session: com.coda.mobileui.core.ZSessionInfo) {
        SettingsStore.get(this).markSessionSeen(
            session.id,
            liveSessionIds = zc.sessions.map { it.id },
            liveSessionIdsFresh = zc.sessionsFresh,
        )
        pendingNewSession = false
        hideSearchPage()
        liveText.clear()
        messageViews.clear()
        liveReasoning.clear()
        reasoningViews.clear()
        reasoningCollapsed.clear()
        reasoningStart.clear()
        reasoningDone.clear()
        runningSince = null
        zc.openSession(session.id, null)
        chatView.visibility = View.VISIBLE
        emptyState.visibility = View.GONE
        hideSettingsPage()
        hideBotPage()
    }

    /**
     * 首次进入 Coda Bot 的引导：先选形象，再写人设（按形象预填），最后才进聊天页。
     *
     * 不再替用户决定形象；没走完引导就不打开 Bot 页。
     */
    private fun ensureBotOnboarding(then: () -> Unit) {
        if (com.coda.mobileui.personal.CodaBotStore
                .isOnboarded(this)
        ) {
            then()
            return
        }
        val sheet = CodaSheet(this).title("先选一个形象").subtitle("之后可以在 设置 → Coda Bot 里改")
        var chosen =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
                .avatarSkinId
        sheet.content { column ->
            column.removeAllViews()
            // PetSkins.all 要 listFiles + 逐文件 stat/readText/JSON 解析，不能挂在
            // 渲染路径上（OCR #922）：先画一行占位，后台读完再补行。
            val loading =
                TextView(this).apply {
                    text = "正在加载形象…"
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                    setPadding(dp(8), dp(14), dp(8), dp(14))
                }
            column.addView(loading)
            com.coda.mobileui.core.Bg.run {
                val skins =
                    com.coda.mobileui.core.PetSkins
                        .all(this@MainActivity)
                runOnUiThread {
                    // 卡片可能已被关掉：占位行还在才继续填。
                    if (loading.parent == null) return@runOnUiThread
                    column.removeView(loading)
                    skins.forEach { skin ->
                        column.addView(
                            TextView(this@MainActivity).apply {
                                text = (if (skin.id == chosen) "✓ " else "") + skin.title
                                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                                setTextColor(
                                    com.google.android.material.color.MaterialColors.getColor(
                                        window.decorView,
                                        com.google.android.material.R.attr.colorOnSurface,
                                        android.graphics.Color.DKGRAY,
                                    ),
                                )
                                setPadding(dp(8), dp(14), dp(8), dp(14))
                                isClickable = true
                                setOnClickListener {
                                    chosen = skin.id
                                    sheet.dismiss()
                                    askPersonaThenStart(chosen, then)
                                }
                            },
                        )
                    }
                }
            }
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    /** 引导第二步：人设输入框按所选形象预填默认值。 */
    private fun askPersonaThenStart(
        skinId: String,
        then: () -> Unit,
    ) {
        val profile =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
        val field =
            EditText(this).apply {
                setText(
                    com.coda.mobileui.personal.CodaBotStore
                        .defaultPersona(skinId),
                )
                setSelection(text.length)
                minLines = 4
                gravity = Gravity.TOP or Gravity.START
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            }
        val sheet = CodaSheet(this).title("写一下人设").subtitle("已按形象预填，可以改")
        sheet.content { column ->
            column.removeAllViews()
            column.addView(field, LinearLayout.LayoutParams(-1, -2))
        }
        sheet.primaryAction("开始聊天") {
            profile.avatarSkinId = skinId
            profile.persona =
                field.text?.toString()?.trim().orEmpty().ifEmpty {
                    com.coda.mobileui.personal.CodaBotStore
                        .defaultPersona(skinId)
                }
            com.coda.mobileui.personal.CodaBotStore
                .saveProfile(this, profile)
            com.coda.mobileui.personal.CodaBotStore
                .markOnboarded(this)
            sheet.dismiss()
            // 第三步：模型。聊天入口要求两个模型都已配置，引导里不给选就必然首条报错。
            ensureBotModelsThenStart(then)
        }
        sheet.secondaryAction("返回") {
            sheet.dismiss()
            ensureBotOnboarding(then)
        }
        sheet.show()
    }

    /**
     * 引导第三步：至少选一个模型。
     *
     * 聊天入口强制要求规划模型与回复模型都已配置，而引导此前只收形象和人设，
     * 新用户的第一条消息必然收到「请先选择模型」。
     */
    private fun ensureBotModelsThenStart(then: () -> Unit) {
        val profile =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
        if (profile.plannerModel.isNotBlank() && profile.replyModel.isNotBlank()) {
            then()
            return
        }
        val options =
            com.coda.mobileui.core.ProviderStore
                .load(this)
                .filter { it.kind == com.coda.mobileui.core.ProviderStore.ProviderKind.LLM }
                .flatMap { p -> p.models.map { m -> Triple(p.id, p.name, m) } }
        if (options.isEmpty()) {
            val sheet = CodaSheet(this).title("还没有可用模型").subtitle("先去 设置 → 模型设置 添加供应商与模型")
            sheet.content { column ->
                column.removeAllViews()
                column.addView(
                    TextView(this).apply {
                        text = "添加好之后再回到 Bot 页就能开始聊天。"
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                        setPadding(dp(8), dp(12), dp(8), dp(12))
                    },
                )
            }
            sheet.primaryAction("去添加模型") {
                sheet.dismiss()
                // 没有模型时不能 then()：Bot 页首条消息必然失败。送用户去模型设置子页。
                startActivity(
                    android.content
                        .Intent(this, SettingsDetailActivity::class.java)
                        .putExtra(SettingsDetailActivity.EXTRA_PAGE, SettingsDetailActivity.PAGE_PROVIDERS),
                )
            }
            sheet.show()
            return
        }
        val sheet =
            CodaSheet(this).title("选一个模型").subtitle("规划与回复都用它，之后可在 设置 → Coda Bot 里分开设置")
        sheet.content { column ->
            column.removeAllViews()
            options.forEach { option ->
                column.addView(
                    TextView(this).apply {
                        text = "${option.second} · ${option.third}"
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTextColor(
                            com.google.android.material.color.MaterialColors.getColor(
                                window.decorView,
                                com.google.android.material.R.attr.colorOnSurface,
                                Color.DKGRAY,
                            ),
                        )
                        setPadding(dp(8), dp(14), dp(8), dp(14))
                        isClickable = true
                        setOnClickListener {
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
                    },
                )
            }
        }
        sheet.secondaryAction("稍后再说") {
            sheet.dismiss()
            then()
        }
        sheet.show()
    }

    /** 进入 Bot 页：与设置页一样在内容区换页，不新开页面。 */
    private fun showBotPage() {
        if (showingBot) return
        // 三个页共用内容区：进来之前先把设置页收掉，避免叠两层、返回时多退一级。
        if (showingSettings) hideSettingsPage()
        // 第一次进 Bot 页先走引导：不替用户决定形象。
        if (!com.coda.mobileui.personal.CodaBotStore
                .isOnboarded(this)
        ) {
            ensureBotOnboarding { showBotPage() }
            return
        }
        hideSearchPage()
        drawerLayout.closeDrawer(Gravity.LEFT)
        emptyState.visibility = View.GONE
        chatView.visibility = View.GONE
        findViewById<View>(R.id.composer_container).visibility = View.GONE
        (findViewById<View>(R.id.header_pill)?.parent as? ViewGroup)?.visibility = View.GONE
        val area = findViewById<FrameLayout>(R.id.content_area) ?: return
        val page =
            botPage
                ?: com.coda.mobileui.personal
                    .CodaBotPage(this) { hideBotPage() }
                    .also { botPage = it }
        area.addView(page, FrameLayout.LayoutParams(-1, -1))
        page.open()
        showingBot = true
    }

    /** 退出 Bot 页：回到原来的会话或空态，仍停在主界面。 */
    private fun hideBotPage() {
        if (!showingBot) return
        showingBot = false
        botPage?.let { page ->
            page.close()
            (page.parent as? ViewGroup)?.removeView(page)
        }
        (findViewById<View>(R.id.header_pill)?.parent as? ViewGroup)?.visibility = View.VISIBLE
        findViewById<View>(R.id.composer_container).visibility = View.VISIBLE
        if (messageViews.isNotEmpty() || zc.currentSessionId != null) {
            chatView.visibility = View.VISIBLE
            emptyState.visibility = View.GONE
        } else {
            showEmptyState()
        }
        applyPetSettings()
    }

/** 设置页挂在内容区容器里（同层级换页）；顶栏由调用处单独隐藏。 */
    private fun settingsPage(): LinearLayout {
        val parent = chatView.parent as? ViewGroup ?: return LinearLayout(this)
        parent.findViewWithTag<LinearLayout>("settings_page")?.let {
            it.visibility = View.VISIBLE
            return it
        }

        val surface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSurface,
                Color.WHITE,
            )
        val onSurface =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                Color.BLACK,
            )

        val page =
            LinearLayout(this).apply {
                tag = "settings_page"
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                setBackgroundColor(surface)
            }

        val header =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // 与会话页顶栏对齐：左右内边距、按钮尺寸与纵向中心线都一致
                setPadding(dp(4), topSafeInset() + dp(4), dp(4), 0)
            }
        val menu =
            ImageButton(this).apply {
                id = R.id.settings_page_back
                setImageResource(R.drawable.ic_menu)
                setBackgroundResource(android.R.color.transparent)
                contentDescription = getString(R.string.settings_open_drawer)
                setColorFilter(onSurface)
            }
        header.addView(menu, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(
            TextView(this).apply {
                text = getString(R.string.settings_title)
                setTextAppearance(
                    com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall,
                )
                setTextColor(onSurface)
                setPadding(dp(12), 0, 0, 0)
            },
        )

        val scroll =
            ScrollView(this).apply {
                layoutParams =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        0,
                        1f,
                    )
                isFillViewport = true
            }
        val inner =
            LinearLayout(this).apply {
                id = R.id.settings_page_container
                orientation = LinearLayout.VERTICAL
            }
        inner.setPadding(0, 0, 0, dp(24))
        scroll.addView(inner)

        page.addView(header)
        page.addView(scroll)
        parent.addView(page)
        return page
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
            .mapNotNull { it.workspacePath?.takeIf { p -> p.isNotBlank() } }
            .distinct()
            .filter { java.io.File(it).isDirectory }
            .take(limit)

    /** 空态里那行提示：未选工作区时是欢迎语，选好后直接显示工作区名。 */
    private fun renderWorkspacePicker() {
        if (!::emptyState.isInitialized) return
        val title = findViewById<TextView>(R.id.workspace_picker_title)
        val list = findViewById<LinearLayout>(R.id.workspace_picker_list)
        list.removeAllViews()
        val chosen = composerWorkspace
        if (chosen != null) {
            title.visibility = View.VISIBLE
            title.text = java.io.File(chosen).name
            list.addView(
                pickerRow(getString(R.string.workspace_pick_title), onClick = { selectWorkspace(null) }),
            )
            return
        }
        title.visibility = View.GONE
        val recents = recentWorkspaces()
        if (recents.isEmpty()) {
            list.addView(pickerHint(getString(R.string.workspace_none_hint)))
        }
        for (path in recents) {
            // 只显示最深一层目录名：完整路径太长，而且路径前缀对用户没有信息量。
            list.addView(pickerRow(java.io.File(path).name, onClick = { selectWorkspace(path) }))
        }
        list.addView(
            pickerRow(getString(R.string.workspace_create), accent = true, onClick = { showCreateWorkspaceEditor() }),
        )
        // 与「会话改绑」保持同一能力：新会话也能浏览任意已有目录，而不只是最近的几个。
        list.addView(pickerRow(getString(R.string.pick_other_directory), onClick = { showWorkspaceBrowseSheet() }))
    }

    /** 新会话的目录浏览：复用会话改绑用的同一个目录选择器。 */
    private fun showWorkspaceBrowseSheet() {
        if (isFinishing || isDestroyed) return
        val sheet = CodaSheet(this).compact().title("选择工作区").subtitle("绑定到已有的目录")
        DirectoryPicker.attachTo(sheet, this, "选择工作区目录", Workspaces.root(this)) { picked ->
            selectWorkspace(picked.absolutePath)
        }
        sheet.show()
    }

    private fun pickerHint(text: String): View =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(
                com.google.android.material.color.MaterialColors.getColor(
                    this@MainActivity,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                ),
            )
            setPadding(dp(4), dp(6), dp(4), dp(10))
        }

    private fun pickerRow(
        text: String,
        accent: Boolean = false,
        onClick: () -> Unit,
    ): View =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(
                if (accent) {
                    // 主色用主题属性取：material 的 public R 里没有 colorPrimary
                    // （它来自 appcompat），所以走本项目已有的 attrColor。
                    attrColor(
                        androidx.appcompat.R.attr.colorPrimary,
                        0xFF1B1B1B.toInt(),
                    )
                } else {
                    com.google.android.material.color.MaterialColors.getColor(
                        this@MainActivity,
                        com.google.android.material.R.attr.colorOnSurface,
                        0xFF000000.toInt(),
                    )
                },
            )
            setPadding(dp(10), dp(12), dp(10), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    /** 选定新会话要用的工作区；传 null 表示清掉选择、回到未选状态。 */
    private fun selectWorkspace(path: String?) {
        // 路径校验放在唯一入口：最近的列表过滤过，但浏览与新建都可能传进一个文件路径。
        if (path != null && !java.io.File(path).isDirectory) {
            snack("这个路径不是目录，不能作为工作区")
            return
        }
        composerWorkspace = path
        renderWorkspacePicker()
        syncHeaderPill()
        updateSendAvailability()
        if (path != null) {
            // 选完工作区把焦点交给输入框，用户可以直接开始写。
            inputMessage.requestFocus()
            inputMessage.post {
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(inputMessage, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    /**
     * 点「创建工作区」后，把那一行换成输入框并自动聚焦。
     *
     * 不另开弹层：创建只是一次输入，原地变换比再弹一层更轻，
     * 也符合「输入框就长在这里」的直觉。
     */
    private fun showCreateWorkspaceEditor() {
        val list = findViewById<LinearLayout>(R.id.workspace_picker_list)
        list.removeAllViews()
        val input =
            EditText(this).apply {
                hint = getString(R.string.workspace_create)
                setSingleLine()
                textSize = 15f
                setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurface,
                        0xFF000000.toInt(),
                    ),
                )
                setPadding(dp(10), dp(12), dp(10), dp(12))
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            }
        list.addView(input)
        // 先挂上焦点再来键盘，否则部分机型键盘会抢焦点导致输不进去。
        input.requestFocus()
        input.post {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                createWorkspace(input.text.toString())
                true
            } else {
                false
            }
        }
        list.addView(
            pickerRow(getString(R.string.workspace_create), accent = true) {
                createWorkspace(input.text.toString())
            },
        )
    }

    /** 在工作区根下建一个同名子目录，建成后直接选中它。 */
    private fun createWorkspace(rawName: String) {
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
        val target = java.io.File(Workspaces.root(this), name)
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
        inputMessage.requestFocus()
        // 收起键盘，把界面还给输入框
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(inputMessage.windowToken, 0)
    }

    /**
     * 发送按钮的可用状态。
     *
     * 只有只读态（核心未就绪、看的是本地缓存）才置灰：未选工作区不再拦发送
     * （#1098），首次发送会自动落到临时工作区，用户不必先想「代码放哪」。
     */
    private fun updateSendAvailability() {
        // 远端目标不受本地 cacheOnly 限制；本机在 dev 侧改为临时工作区自动兜底，
        // 不再需要 hasTarget 判断（#1108），两者合并为：
        val remote = composerDeviceId != com.coda.mobileui.core.DeviceStore.LOCAL_ID
        val ready = remote || !zc.cacheOnly
        findViewById<View>(R.id.btn_send)?.apply {
            alpha = if (ready) 1f else 0.4f
        }
    }

    // ------------------------------------------------------------ 顶部胶囊双态

    /** 正在拉全量模型清单，用于阻止 buildModelPanel 递归。 */
    private var modelFetching = false

    /** 只刷新模型列表的回调；整卡重建会把滑杆与点击一起打碎，所以单独留一个。 */
    private var refreshModelItems: (() -> Unit)? = null

    /** 上一次模型列表的内容指纹，用于避免无变化时重复重建。 */
    private var lastModelListSignature: String = ""

    /** 模型名（模型态下显示在胶囊里）。与工作区状态互不干扰，各记一份。 */
    private var modelPillLabel: CharSequence = ""

    /**
     * 新会话要用的工作区路径；null 表示还没选。
     *
     * 只作用于「新建会话」那一刻：已有会话的工作区是内核绑定的，
     * 这个选择器不应去改变它。
     */
    private var composerWorkspace: String? = null

    /** 新对话选中的运行地点；远端设备会打开独立远端会话页执行。 */
    private var composerDeviceId: String = com.coda.mobileui.core.DeviceStore.LOCAL_ID

    /** 顶部面板当前是运行地点还是模型：两者复用同一张 scrim。 */
    private var runTargetPanelOpen = false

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

    /**
     * 胶囊此刻表示「运行位置」还是「模型」（#1099）。
     *
     * 收起键盘时是「这次在哪跑」，正在打字时换成「这次用什么模型」。两个设置
     * 不再互相挤占同一个位置。
     */
    private var pillShowsRunTarget = true

    /** 初始上下文是否已确定：用来把启动时那次自动聚焦和真正的用户操作区分开。 */
    private var pillContextSettled = false

    /**
     * 重算胶囊上下文；状态没变就不动，避免每次焦点抖动都闪一下。
     *
     * 判定用 [imeVisible] 而不是 `inputMessage.hasFocus()`：Android 上按返回键
     * 或点空白处收起键盘并不会清除 EditText 的焦点，用 `hasFocus()` 会得到
     * 「一直在打字」，收起键盘后胶囊永远回不到运行位置。本文件里
     * [updateSwipeIntercept] 早就按「IME 可见性才是失焦的真信号」在处理，
     * 这里沿用同一套信号源。
     */
    private fun refreshPillContext() {
        val wantRunTarget = !imeVisible
        if (wantRunTarget == pillShowsRunTarget) return
        pillShowsRunTarget = wantRunTarget
        // 启动时键盘弹出会带来第一次变化，这一次只是把初始态定下来，不是用户操作：
        // 直接落文案，别让首帧淡入淡出像卡了一下。
        // 有待确认请求时文案也不随上下文变（#1099 第 4 条）：内容没变就别闪。
        if (!pillContextSettled || deferredRequests.isNotEmpty()) {
            pillContextSettled = true
            syncHeaderPill()
            return
        }
        crossFadePill()
    }

    /**
     * 换文案时淡出再淡入（#1099）：直接换字会像卡了一下。
     *
     * 时长取 [Motion.QUICK]，与胶囊其它状态切换同一档。从当前 alpha 继续淡出，
     * 不先把 alpha 拉回 1f：上一次淡入还没走完就再次切换时，强行归位会让旧文案
     * 先跳成全不透明再淡出，看起来像闪了一下。
     */
    private fun crossFadePill() {
        val label = findViewById<TextView>(R.id.tv_header_pill) ?: return
        label.animate().cancel()
        val fadeOut = label.animate()
        fadeOut
            .alpha(0f)
            .setDuration(Motion.QUICK)
            .withEndAction {
                syncHeaderPill()
                label
                    .animate()
                    .alpha(1f)
                    .setDuration(Motion.QUICK)
                    .start()
            }.start()
    }

    /** 按当前状态刷新胶囊文案：未聚焦显示运行地点，聚焦后显示模型。 */
    private fun syncHeaderPill() {
        val label = findViewById<TextView>(R.id.tv_header_pill) ?: return
        val pill = findViewById<View>(R.id.header_pill)
        // 有暂缓请求时胶囊显示待处理数（#745）：这是 Snackbar 之外的持久可见
        // 指示，点它就重新弹出继续处理入口。焦点切换不能把这条盖掉。
        if (deferredRequests.isNotEmpty()) {
            // 可见文案也要走资源：只本地化读屏描述会让英文界面看到中文标签。
            // 英文要分单复数（1 request / 2 requests），统一走 plurals。
            label.text =
                resources.getQuantityString(
                    R.plurals.pill_deferred_label,
                    deferredRequests.size,
                    deferredRequests.size,
                )
            pill?.contentDescription =
                resources.getQuantityString(
                    R.plurals.pill_action_deferred,
                    deferredRequests.size,
                    deferredRequests.size,
                )
            return
        }
        if (pillShowsRunTarget) {
            val device =
                com.coda.mobileui.core.DeviceStore
                    .all(this)
                    .firstOrNull { it.id == composerDeviceId }
                    ?.name
                    ?: getString(R.string.run_target_this_device)
            label.text = device
            // 读屏要能区分两个动作：只说设备名，听不出点下去会做什么。
            pill?.contentDescription = getString(R.string.pill_action_run_target, device)
        } else {
            val model = modelPillLabel.ifEmpty { getString(R.string.default_model) }
            label.text = model
            pill?.contentDescription = getString(R.string.pill_action_model, model)
        }
    }

    /**
     * 运行地点面板：与模型选择器复用同一张卡片和动画。
     * 只列设备与「添加设备」，历史会话在侧边栏抽屉里。
     */
    private fun toggleRunTargetPanel() {
        val scrim = findViewById<View>(R.id.model_panel_scrim)
        val card = scrim.findViewById<View>(R.id.model_panel_card)
        if (scrim.visibility == View.VISIBLE) {
            runTargetPanelOpen = false
            card
                .animate()
                .translationY(-dp(8).toFloat())
                .alpha(0.6f)
                .setDuration(Motion.QUICK)
                .start()
            scrim
                .animate()
                .alpha(0f)
                .setDuration(Motion.QUICK)
                .withEndAction {
                    scrim.visibility = View.GONE
                    scrim.alpha = 1f
                    card.alpha = 1f
                    updateSwipeIntercept()
                }.start()
        } else {
            runTargetPanelOpen = true
            buildRunTargetPanel()
            scrim.alpha = 0f
            scrim.visibility = View.VISIBLE
            card.translationY = -dp(14).toFloat()
            scrim
                .animate()
                .alpha(1f)
                .setDuration(Motion.STANDARD)
                .start()
            card
                .animate()
                .translationY(0f)
                .setDuration(Motion.STANDARD)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
        }
    }

    private fun buildRunTargetPanel() {
        val container = findViewById<LinearLayout>(R.id.model_panel_content)
        container.removeAllViews()
        // 与模型面板同构：标题用同一 textAppearance、同一内边距，
        // 列表放进同样的限高滚动容器（#1100：一个能滚一个不能最刺眼）。
        container.addView(
            TextView(this).apply {
                text = getString(R.string.run_target_title)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                setTextColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        this@MainActivity,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        Color.GRAY,
                    ),
                )
                setPadding(dp(20), dp(14), dp(20), 0)
            },
        )
        val items =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
        container.addView(
            MaxHeightScrollView(this).apply {
                val params =
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                params.topMargin = dp(6)
                layoutParams = params
                isFillViewport = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                isVerticalScrollBarEnabled = true
                maxHeightPx = dp(320)
                addView(items)
            },
        )
        val devices =
            com.coda.mobileui.core.DeviceStore
                .all(this)
        if (devices.isEmpty()) {
            // 空态与模型面板同一套写法：13sp、弱化色、同一内边距，不做另一套排版。
            items.addView(
                TextView(this).apply {
                    text = getString(R.string.run_target_empty)
                    textSize = 13f
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                    setTextColor(
                        com.google.android.material.color.MaterialColors.getColor(
                            this@MainActivity,
                            com.google.android.material.R.attr.colorOnSurfaceVariant,
                            Color.GRAY,
                        ),
                    )
                },
            )
        }
        for (device in devices) {
            items.addView(
                deviceOptionRow(device, device.id == composerDeviceId) {
                    if (device.id == com.coda.mobileui.core.DeviceStore.LOCAL_ID) {
                        composerDeviceId = device.id
                        syncHeaderPill()
                        buildRunTargetPanel()
                    } else {
                        snack("${device.name} 尚未连接；远程运行待接通")
                    }
                },
            )
        }
        items.addView(
            deviceOptionRow(
                com.coda.mobileui.core.DeviceStore.Device(
                    id = "add",
                    name = getString(R.string.run_target_add_device),
                    host = "",
                    port = 0,
                    token = "",
                    label = getString(R.string.run_target_add_device_hint),
                ),
                false,
            ) {
                toggleRunTargetPanel()
                showAddDeviceSheet()
            },
        )
    }

    /** 设备行：主名称正常字重，机器名/备注灰色低字重。 */
    private fun deviceOptionRow(
        device: com.coda.mobileui.core.DeviceStore.Device,
        selected: Boolean,
        onClick: () -> Unit,
    ): View =
        LayoutInflater.from(this).inflate(R.layout.view_device_option, null, false).apply {
            findViewById<TextView>(R.id.device_name).text = device.name
            val detail = findViewById<TextView>(R.id.device_detail)
            val text =
                when {
                    device.id == com.coda.mobileui.core.DeviceStore.LOCAL_ID -> {
                        "本机"
                    }

                    else -> {
                        val base = device.label.ifBlank { device.address }
                        val state =
                            if (com.coda.mobileui.core.RemoteNodeSync
                                    .isOnline(device)
                            ) {
                                "在线"
                            } else {
                                "未连接"
                            }
                        "$base · $state"
                    }
                }
            detail.text = text
            detail.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            // 颜色与字重已由布局的 colorOnSurfaceVariant 表达，这里不再叠加 alpha，
            // 否则和模型行的供应商标签比会明显更淡（#1100）。
            detail.alpha = 1f
            findViewById<ImageView>(R.id.device_check).visibility = if (selected) View.VISIBLE else View.GONE
            setOnClickListener { onClick() }
        }

    /** 添加设备：先落配对信息；连接状态由后续传输层更新，不在这里伪造在线。 */
    private fun showAddDeviceSheet() {
        val sheet = CodaSheet(this).title(getString(R.string.run_target_add_device))
        var nameInput: EditText? = null
        var labelInput: EditText? = null
        var hostInput: EditText? = null
        var portInput: EditText? = null
        var tokenInput: EditText? = null
        sheet.content { col ->
            fun field(
                hint: String,
                value: String = "",
            ): EditText =
                EditText(this).apply {
                    this.hint = hint
                    setText(value)
                    textSize = 15f
                    setSingleLine()
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                }
            nameInput = field("设备名称，例如 Codex abc")
            labelInput = field("灰色小字，例如 abc 的电脑")
            hostInput = field("电脑地址或 IP")
            portInput = field("端口，默认 17654", "17654")
            tokenInput = field("配对令牌")
            col.addView(nameInput)
            col.addView(labelInput)
            col.addView(hostInput)
            col.addView(portInput)
            col.addView(tokenInput)
        }
        sheet.primaryAction(getString(R.string.run_target_add_device)) {
            val name =
                nameInput
                    ?.text
                    ?.toString()
                    ?.trim()
                    .orEmpty()
            val host =
                hostInput
                    ?.text
                    ?.toString()
                    ?.trim()
                    .orEmpty()
            val token =
                tokenInput
                    ?.text
                    ?.toString()
                    ?.trim()
                    .orEmpty()
            if (name.isBlank() || host.isBlank() || token.isBlank()) {
                snack("设备名称、地址和令牌都要填写")
                return@primaryAction
            }
            val port =
                portInput
                    ?.text
                    ?.toString()
                    ?.trim()
                    ?.toIntOrNull()
                    ?.takeIf { it in 1024..65535 } ?: 17654
            com.coda.mobileui.core.DeviceStore.add(
                this,
                com.coda.mobileui.core.DeviceStore.Device(
                    id = "dev_" + System.currentTimeMillis(),
                    name = name,
                    host = host,
                    port = port,
                    token = token,
                    label =
                        labelInput
                            ?.text
                            ?.toString()
                            ?.trim()
                            .orEmpty(),
                ),
            )
            sheet.dismiss()
            val added =
                com.coda.mobileui.core.DeviceStore
                    .remotes(this)
                    .firstOrNull { it.name == name }
            snack("已添加 $name，正在连接…")
            if (added != null) {
                com.coda.mobileui.core.RemoteNodeSync.refresh(this, added) { ok, message ->
                    runOnUiThread {
                        snack(message)
                        if (runTargetPanelOpen) buildRunTargetPanel()
                        if (ok) renderDrawerSessions()
                    }
                }
            } else if (runTargetPanelOpen) {
                buildRunTargetPanel()
            }
        }
        sheet.secondaryAction("取消") { sheet.dismiss() }
        sheet.show()
    }

    private fun toggleModelPanel() {
        val scrim = findViewById<View>(R.id.model_panel_scrim)
        val card = scrim.findViewById<View>(R.id.model_panel_card)
        if (scrim.visibility == View.VISIBLE) {
            card
                .animate()
                .translationY(-dp(8).toFloat())
                .alpha(0.6f)
                .setDuration(Motion.QUICK)
                .start()
            scrim
                .animate()
                .alpha(0f)
                .setDuration(Motion.QUICK)
                .withEndAction {
                    scrim.visibility = View.GONE
                    scrim.alpha = 1f
                    card.alpha = 1f
                    // 面板已收起：丢弃列表刷新回调，避免回来时改到已拆掉的卡片
                    refreshModelItems = null
                    // 面板已收起，解除手势拦截
                    updateSwipeIntercept()
                }.start()
        } else {
            buildModelPanel()
            scrim.alpha = 0f
            scrim.visibility = View.VISIBLE
            card.translationY = -dp(14).toFloat()
            scrim
                .animate()
                .alpha(1f)
                .setDuration(Motion.STANDARD)
                .start()
            card
                .animate()
                .translationY(0f)
                .setDuration(Motion.STANDARD)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .start()
        }
    }

    /** 打开模型面板：滑杆同步到当前会话的真实档位，模型列表在卡片内切换。 */
    private fun buildModelPanel() {
        val container = findViewById<LinearLayout>(R.id.model_panel_content)
        val inflater = LayoutInflater.from(this)
        container.removeAllViews()
        strengthLevel = controllerStrengthIndex()
        addStrengthCard(container, inflater)
        // 每次打开都后台拉一次全量清单，成功后重建面板。
        //
        // 不能只在「列表为空」时拉：内核快照与状态 patch 里的 model.available 只带
        // 当前模型，配置里同一供应商新加的模型不会自己冒出来，面板就会一直只有
        // 第一个可选。modelFetching 是防递归用的——refresh 成功会重建面板，
        // 重建又会走到这里。
        if (!modelFetching) {
            modelFetching = true
            zc.refreshModelOptions { ok ->
                modelFetching = false
                if (ok) {
                    runOnUiThread {
                        refreshModelItems?.invoke()
                    }
                } else {
                    // 拉取失败也刷一次：可能刚被本地供应商配置兜底填上了。
                    runOnUiThread {
                        refreshModelItems?.invoke()
                    }
                }
            }
        }
    }

    /** 模型强度卡片：照参考图（左上闪电、右上重置、档位名与模型名、下方五档滑杆）。 */
    private fun addStrengthCard(
        container: LinearLayout,
        inflater: LayoutInflater,
    ) {
        val card = inflater.inflate(R.layout.view_strength_card, container, false)
        val labelView = card.findViewById<TextView>(R.id.strength_label)
        val hintView = card.findViewById<TextView>(R.id.strength_hint)
        val modelView = card.findViewById<TextView>(R.id.strength_model)
        val slider = card.findViewById<StrengthSliderView>(R.id.strength_slider)

        val rowView = card.findViewById<View>(R.id.strength_row)

        // Max 档：整行隐去，卡片上只出现“更快消耗使用额度”，短暂显示后自动回到常规布局。
        fun sync(
            index: Int,
            showHint: Boolean = false,
        ) {
            val isMax = index == StrengthSliderView.LEVELS.size - 1
            val hideRow = isMax && showHint
            TransitionManager.beginDelayedTransition(card as ViewGroup, AutoTransition().setDuration(Motion.STANDARD))
            rowView.visibility = if (hideRow) View.GONE else View.VISIBLE
            hintView.visibility = if (hideRow) View.VISIBLE else View.GONE
            labelView.text = StrengthSliderView.LEVELS[index]
            modelView.text =
                getString(
                    R.string.model_panel_current_model,
                    modelPillLabel,
                )
        }

        /** 进入 Max 档先显示那句提示，2.5 秒后自动回到常规布局。 */
        fun syncWithHint(index: Int) {
            val isMax = index == StrengthSliderView.LEVELS.size - 1
            sync(index, showHint = isMax)
            if (isMax) {
                card.postDelayed({
                    if (strengthLevel == StrengthSliderView.LEVELS.size - 1) {
                        sync(strengthLevel, showHint = false)
                    }
                }, 2500)
            }
        }

        slider.setLevel(strengthLevel, animate = false)
        sync(strengthLevel, showHint = false)
        slider.onLevelChanged = {
            strengthLevel = it
            syncWithHint(it)
            // 提交到真实运行时：UI 五档映射到当前模型的协议档位
            val lv = strengthIndexToLevel(it)
            if (lv != null && lv != zc.currentThoughtLevel && zc.currentSessionId != null) {
                zc.setThoughtLevel(lv) { ok, msg ->
                    if (!ok) snack("思考强度设置失败: $msg")
                }
            }
        }
        // 闪电与重置图标已按需求移除

        // 同一张卡片内切换：强度页 ↔ 模型页，切换过程有过渡动画。
        val strengthContent = card.findViewById<View>(R.id.strength_content)
        val modelContent = card.findViewById<View>(R.id.model_content)
        val items = card.findViewById<LinearLayout>(R.id.model_items)
        card.findViewById<MaxHeightScrollView>(R.id.model_items_scroll)?.maxHeightPx = dp(320)

        fun showModels(show: Boolean) {
            TransitionManager.beginDelayedTransition(card as ViewGroup, AutoTransition().setDuration(Motion.STANDARD))
            strengthContent.visibility = if (show) View.GONE else View.VISIBLE
            modelContent.visibility = if (show) View.VISIBLE else View.GONE
        }

        /** 重建模型列表：逐条展示「模型名 供应商」，高亮当前模型，并附供应商管理入口。 */
        fun refreshItems() {
            val curSel = zc.currentModel
            val curKey = curSel?.let { "${it.first}/${it.second}" }
            val options = zc.modelOptions
            // 状态 patch 在流式输出期间很频繁；内容没变就不重建，
            // 否则列表会被反复清空重填，滚动位置一直弹回顶部。
            val signature = curKey + "|" + options.joinToString(",") { it.key + ":" + it.label }
            if (signature == lastModelListSignature && items.childCount > 0) return
            lastModelListSignature = signature
            items.removeAllViews()
            if (options.isEmpty()) {
                // 区分「一条都没配」与「配了但内核没认」：后者是这次修的几个 schema 问题的
                // 典型表现，笼统写「请先添加」会让用户反复去改已经正确的配置。
                val configured =
                    com.coda.mobileui.core.ProviderStore
                        .load(this@MainActivity)
                        .any { it.kind == com.coda.mobileui.core.ProviderStore.ProviderKind.LLM && it.models.isNotEmpty() }
                items.addView(
                    TextView(this@MainActivity).apply {
                        text =
                            if (configured) {
                                "供应商已配置，但内核没有返回可用模型。点右上角重试；仍为空就重启核心，并检查端点与密钥是否有效。"
                            } else {
                                "暂无可用模型。请先在 设置 → 模型设置 中添加供应商与模型。"
                            }
                        textSize = 13f
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        setTextColor(
                            com.google.android.material.color.MaterialColors.getColor(
                                this@MainActivity,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                                Color.GRAY,
                            ),
                        )
                    },
                )
            } else {
                // 不分组：每行就是「模型名 供应商」，供应商同字号、灰色、字重更轻。
                options.forEach { option ->
                    items.addView(
                        inflater.inflate(R.layout.view_model_option, items, false).apply {
                            findViewById<TextView>(R.id.model_name).text = option.label
                            findViewById<TextView>(R.id.model_provider).apply {
                                val provider = option.providerLabel ?: option.providerId
                                text = provider
                                visibility = if (provider.isBlank()) View.GONE else View.VISIBLE
                                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                            }
                            findViewById<ImageView>(R.id.model_check).visibility =
                                if (option.key == curKey) View.VISIBLE else View.GONE
                            setOnClickListener {
                                if (pendingNewSession) {
                                    // 新对话还没建会话：只记本地，建会话时随 model 下发。
                                    zc.selectModelLocally(option.providerId, option.modelId)
                                    refreshItems()
                                    syncHeaderPill()
                                    return@setOnClickListener
                                }
                                zc.setModel(option.providerId, option.modelId) { ok, msg ->
                                    if (!ok) {
                                        snack("切换模型失败: $msg")
                                    } else {
                                        // 切换成功只刷新列表与胶囊，不整卡重建，保持滚动位置
                                        refreshItems()
                                        syncHeaderPill()
                                    }
                                }
                            }
                        },
                    )
                }
            }
            items.addView(
                inflater.inflate(R.layout.view_model_option, items, false).apply {
                    findViewById<TextView>(R.id.model_name).text =
                        getString(R.string.model_panel_add_provider_name)
                    findViewById<ImageView>(R.id.model_check).visibility = View.GONE
                    setOnClickListener {
                        startActivity(
                            Intent(this@MainActivity, SettingsDetailActivity::class.java)
                                .putExtra(
                                    SettingsDetailActivity.EXTRA_PAGE,
                                    SettingsDetailActivity.PAGE_PROVIDERS,
                                ),
                        )
                        showModels(false)
                    }
                },
            )
        }

        refreshItems()
        refreshModelItems = { refreshItems() }

        // 点模型页标题回到强度页
        card.findViewById<View>(R.id.model_title).setOnClickListener { showModels(false) }

        // 只有点击模型名才切到模型页；否则这张卡片就是思考强度调节。
        card.findViewById<View>(R.id.strength_model_block).setOnClickListener { showModels(true) }
        container.addView(card)
    }

    /** 模型列表面板已并入强度卡片，不再单独使用。 */
    @Suppress("unused")
    private fun addModelListUnused() {
        // 保留占位：模型页现在由 addStrengthCard 内部的 showModels 切换。
    }

    /**
     * 取消息容器。chat_view 可能是滚动容器，所以这里兼容两种结构：
     * 已经是 LinearLayout 就直接用，否则在里面挂一个专用容器（不做任何强制转换）。
     */
    private fun chatHost(): LinearLayout {
        val view = chatView
        if (view is LinearLayout) return view

        val group = view as? ViewGroup ?: return LinearLayout(this)
        var host = group.findViewWithTag<LinearLayout>("chat_messages")
        if (host == null) {
            host =
                LinearLayout(this).apply {
                    tag = "chat_messages"
                    orientation = LinearLayout.VERTICAL
                    layoutParams =
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                }
            group.removeAllViews()
            group.addView(host)
        }
        return host
    }

    /** Markdown 渲染器：AI 回复里的加粗、列表、代码块等按 Markdown 显示。 */
    private val markwon by lazy { MarkdownRender.create(this) }

    /** 按会话渲染消息与工具调用记录：每条会话只显示自己的内容。 */
    private fun showConversation(conversation: DrawerConversation) {
        emptyState.visibility = View.GONE
        chatView.visibility = View.VISIBLE

        // 顶栏模型与思考强度跟随该会话（每条会话各自独立）
        modelPillLabel = conversation.model
        syncHeaderPill()
        strengthLevel = conversation.strength
        currentConversationId = conversation.id
        hideSettingsPage()

        val host = chatHost()
        // 流式刷新会整棵树重建：先记住滚动位置，重建完成后回到原处，
        // 否则每来一段增量界面就跳回顶部。
        val keepScroll = (chatView as? android.widget.ScrollView)?.scrollY ?: 0
        host.removeAllViews()
        host.post { if (keepScroll > 0) (chatView as? android.widget.ScrollView)?.scrollTo(0, keepScroll) }

        val inflater = LayoutInflater.from(this)
        val neutral =
            com.google.android.material.color.MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                Color.GRAY,
            )

        conversation.messages.forEach { message ->
            host.addView(
                inflater.inflate(R.layout.view_chat_message, host, false).apply {
                    (this as? LinearLayout)?.gravity =
                        if (message.fromUser) Gravity.END else Gravity.START
                    val text = findViewById<TextView>(R.id.message_text)
                    if (message.fromUser) {
                        text.text = message.text
                        text.setBackgroundResource(R.drawable.bg_bubble_user)
                        text.setPadding(dp(14), dp(10), dp(14), dp(10))
                    } else {
                        // AI 回复按 Markdown 渲染（加粗、列表、代码块、引用等）
                        markwon.setMarkdown(text, message.text)
                        text.setPadding(0, dp(6), 0, dp(6))
                    }
                },
            )

            message.tools.forEach { tool ->
                host.addView(
                    inflater.inflate(R.layout.view_chat_tool, host, false).apply {
                        findViewById<TextView>(R.id.tool_name).text = toolLabel(tool.name)
                        findViewById<ImageView>(R.id.tool_icon).setImageResource(
                            toolIcon(tool.name),
                        )
                        findViewById<ImageView>(R.id.tool_icon).setColorFilter(neutral)
                        findViewById<TextView>(R.id.tool_summary).text = tool.summary
                        findViewById<TextView>(R.id.tool_detail).text =
                            when (tool.state) {
                                ToolState.RUNNING -> getString(R.string.tool_state_running)
                                ToolState.FAILED -> getString(R.string.tool_state_failed)
                                ToolState.DONE -> ""
                            }
                    },
                )
            }
            // 变更摘要属于整条消息，不是每个工具一份：放在工具循环里会让
            // 无工具的消息永远不显示它，有 N 个工具的消息重复显示 N 次（#679）。
            message.changes?.let { changes -> renderChangeCard(host, inflater, changes) }
        }
    }

    /** 变更摘要卡片：标题 + 每个文件的增减 + 合计（参考 T3 Code 桌面端）。 */
    private fun renderChangeCard(
        host: LinearLayout,
        inflater: LayoutInflater,
        changes: ChangeSummary,
    ) {
        host.addView(
            inflater.inflate(R.layout.view_chat_change_summary, host, false).apply {
                findViewById<TextView>(R.id.change_title).text = changes.title
                val files = findViewById<LinearLayout>(R.id.change_files)
                changes.files.forEach { file ->
                    files.addView(
                        inflater.inflate(R.layout.view_chat_change_file, files, false).apply {
                            findViewById<TextView>(R.id.change_file_name).text = file.name
                            findViewById<TextView>(R.id.change_file_added).text =
                                "+" + formatCharCount(file.added)
                            findViewById<TextView>(R.id.change_file_removed).text =
                                "-" + formatCharCount(file.removed)
                        },
                    )
                }
                findViewById<TextView>(R.id.change_total).text =
                    buildChangeSummary(
                        changes.files.sumOf { it.added },
                        changes.files.sumOf { it.removed },
                    )
            },
        )
    }

    /** 每个工具一个独立图标（来自 lucide，描边风格）。 */
    private fun toolIcon(name: String): Int =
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

    /** 工具名用可读的中文短名（内核里是英文标识）。 */
    private fun toolLabel(name: String): String =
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

    private fun showEmptyState() {
        chatView.visibility = View.GONE
        emptyState.visibility = View.VISIBLE
        // 空态里放的是工作区选择器，内容随当前选择变化，每次显示都重画一遍。
        renderWorkspacePicker()
        updateSendAvailability()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 从主题属性取色；MaterialColors 的泛型重载在这里推不出类型，改用 TypedValue。 */
    private fun attrColor(
        attr: Int,
        fallback: Int,
    ): Int {
        val tv = android.util.TypedValue()
        val ta = obtainStyledAttributes(tv.data, intArrayOf(attr))
        return try {
            if (ta.hasValue(0)) ta.getColor(0, fallback) else fallback
        } finally {
            ta.recycle()
        }
    }

    /** 顶部避让高度：取系统状态栏高度与挖孔安全区的较大者（沉浸式下 WindowInsets 会返回 0）。 */
    private fun topSafeInset(): Int {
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

    /** 系统导航栏高度；取不到时用 24dp 兜底。 */
    private fun systemNavigationBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    /** 系统状态栏高度；取不到时用 26dp 兜底。 */
    private fun systemStatusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(26)
    }

    /**
     * 变更摘要按字符数计（不是传统 Git 的行数），超过一千的以 K 为单位，
     * 例如新增 123000 字符、删除 100000 字符显示为 “+123K -100K”；
     * 其中增加的部分用绿色、减少的部分用红色。
     */
    private fun buildChangeSummary(
        added: Int,
        removed: Int,
    ): CharSequence {
        val addedText = "+${formatCharCount(added)}"
        val removedText = "-${formatCharCount(removed)}"
        val text = "$addedText $removedText"
        return SpannableString(text).apply {
            setSpan(
                ForegroundColorSpan(ContextCompat.getColor(this@MainActivity, R.color.change_added)),
                0,
                addedText.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            setSpan(
                ForegroundColorSpan(ContextCompat.getColor(this@MainActivity, R.color.change_removed)),
                addedText.length + 1,
                text.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    private fun formatCharCount(value: Int): String =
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
    private fun trimCount(value: Double): String =
        if (value == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", value)
        }
}
