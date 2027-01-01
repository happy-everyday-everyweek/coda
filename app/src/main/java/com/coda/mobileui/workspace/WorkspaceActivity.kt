package com.coda.mobileui.workspace

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.coda.mobileui.BaseActivity
import com.coda.mobileui.R
import com.coda.mobileui.bottomSafeInsetPx
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.BackupCategory
import com.coda.mobileui.core.BackupTransaction
import com.coda.mobileui.core.LinuxEnv
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.setupEdgeToEdge
import com.coda.mobileui.topSafeInsetPx
import com.coda.mobileui.ui.ComposeCodaSheet
import com.kyant.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 整个工作区只在这里避让一次底部系统栏和输入法。两者重叠取并集，输入法隐藏时
 * 丢弃个别设备残留的高度。页面占用底栏之外的剩余空间，不用各自估算或叠加留白。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
@Suppress("FunctionName")
internal fun WorkspaceLayout(
    barBackground: Color,
    barDivider: Color,
    page: @Composable () -> Unit,
    tools: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val bars = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
    val nav =
        if (bars.getBottom(LocalDensity.current) > 0) {
            bars
        } else {
            WindowInsets(bottom = LocalContext.current.bottomSafeInsetPx())
        }
    val safe = if (WindowInsets.isImeVisible) nav.union(WindowInsets.ime) else nav
    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(barBackground)
                .windowInsetsPadding(safe.only(WindowInsetsSides.Bottom)),
    ) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().weight(1f)) { page() }
            Box(Modifier.fillMaxWidth().height(1.dp).background(barDivider))
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = tools,
            )
        }
        overlay()
    }
}

/** 同进程重建免读磁盘；只缓存与系统索引匹配的内容，绝不持有旧页面或其保存回调。 */
internal class WorkspaceRecreation : ViewModel() {
    var largeSnapshot: Pair<String, Bundle>? = null
}

/**
 * 标签页容器。
 *
 * 页面内容由各标签自行渲染（#1136 起是 Compose），容器负责装配、切换、历史前进后退与
 * 状态存取。底栏、标签总览、状态提示与弹出卡片也都在 Compose 里绘制，容器只保留
 * 标签集合、历史与持久化这些状态。
 */
class WorkspaceActivity : BaseActivity() {
    private val tag = "WorkspaceActivity"

    companion object {
        // 编辑器上限：与文件页保持一致，入口统一把关。
        // 与文件页同一常量（OCR #821）：2_000_000 与 2MiB 不一致，
        // 两层闸门之间的文件列表放行、打开被拒。
        private const val MAX_EDITOR_BYTES = FilesPage.MAX_EDIT_BYTES

        /** 终端底栏的沉浸配色：只有终端页用，进入终端时底栏整条转黑。 */
        private val terminalBarBackground = 0xFF000000.toInt()
        private val terminalBarForeground = 0xFFE0E0E0.toInt()
        private val terminalBarDivider = 0xFF2A2A2A.toInt()
        private val terminalBarPill = 0xFF1F1F1F.toInt()

        /**
         * 打开工作区。
         *
         * [startFraction] 是主界面左滑时手指已经拖出的比例：进来后从这个宽度接着展开。
         * 用 Intent 传参而不是静态变量，两个页面的耦合只剩这一次显式传值。
         */
        fun intent(
            context: Context,
            rootPath: String?,
            startFraction: Float = 0f,
        ): Intent =
            Intent(context, WorkspaceActivity::class.java).apply {
                if (rootPath != null) putExtra(EXTRA_ROOT, rootPath)
                putExtra(EXTRA_START_FRACTION, startFraction.coerceIn(0f, 1f))
            }

        /** 只有未传入会话目录时才使用全局默认。 */
        const val EXTRA_ROOT = "workspace_root"

        private const val STATE_ACTIVE = "workspace_active"
        private const val STATE_SNAPSHOT = "workspace_snapshot"
        private const val STATE_RECOVERY = "workspace_recovery"
        private const val MAX_SNAPSHOT_CHARS = 96_000L

        /** 跟手进度：0 表示没有拖过（比如从工具栏按钮进入），走完整的 0 → 全宽。 */
        const val EXTRA_START_FRACTION = "workspace_start_fraction"
    }

    private data class OpenTab(
        val data: WorkspaceTab,
        val page: WorkspacePage,
    )

    /** 工作台当前的根目录。 */
    lateinit var root: File
        private set

    private var tabOwner: WorkspaceTabs.Owner? = null

    /** 容器内命令执行环境。 */
    lateinit var env: LinuxEnv
        private set

    private val tabs = mutableStateListOf<OpenTab>()
    private val recreation by viewModels<WorkspaceRecreation>()
    private val recovery by lazy { WorkspaceRecovery(File(noBackupFilesDir, BackupCategory.WORKSPACE_RECOVERY_DIR)) }
    internal var readRecovery: (String) -> Bundle = { recovery.read(it) }
    private var recoveryIndex: String? = null
    private val history = ArrayDeque<String>()
    private val ahead = ArrayDeque<String>()
    private val worker = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    /** 底栏状态版本：历史/前进/标签数变化时自增，驱动 Compose 重组。 */
    private var barTick by mutableIntStateOf(0)

    /** 当前标签 id。 */
    private var activeId by mutableStateOf<String?>(null)

    /** 标签总览是否展开。 */
    private var overviewVisible by mutableStateOf(false)

    /** 顶部状态提示；null 表示不显示。 */
    private var statusText by mutableStateOf<String?>(null)

    /** 边缘右滑退出中的状态：Compose 侧据此播放滑出动画并结束页面。 */
    private var exiting by mutableStateOf(false)

    /** 「刷新当前标签」的压暗回亮：自增触发一次闪动。 */
    private var refreshTick by mutableIntStateOf(0)

    /** 进入时的跟手比例（0 = 没拖过，走完整展开）。 */
    private val startFraction by lazy { intent.getFloatExtra(EXTRA_START_FRACTION, 0f).coerceIn(0f, 1f) }

    private var envState = 0
    private var deliveringEnv = false
    private val envWaiters = mutableListOf<(Boolean) -> Unit>()

    private data class BackTarget(
        val page: WorkspacePage?,
        val overview: Boolean,
        val previous: String?,
    )

    private var edge: Pair<BackTarget, WorkspaceBackDrag>? = null

    // 发过 CANCEL 就必须独占到序列结束，即使其间已经撤销导航。
    private var edgeExclusive = false

    private var pendingState: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()
        // 入场完全由 Compose 侧按跟手比例平移负责：关掉平台默认的 Activity 转场，
        // 否则淡入/缩放会和手动平移同时播放，三层动效互相干扰。
        overridePendingTransition(0, 0)
        pendingState = savedInstanceState
        // 上次可能已切根。直接重建也必须先等恢复，不能先挂概览页触发终端或安装。
        val savedRoot = savedInstanceState?.getString(EXTRA_ROOT)
        val explicit = savedRoot != null || intent.hasExtra(EXTRA_ROOT)
        val requested = savedRoot ?: intent.getStringExtra(EXTRA_ROOT)
        lifecycleScope.launch {
            val target =
                try {
                    if (explicit) {
                        Workspaces.awaitRecovery(this@WorkspaceActivity)
                        val directory =
                            withContext(Dispatchers.IO) {
                                requested?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory }
                            }
                        BackupTransaction.checkActive()
                        directory
                    } else {
                        val directory = Workspaces.resolve(this@WorkspaceActivity)
                        Workspaces.storageError?.let { error(it) }
                        directory
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isFinishing && !isDestroyed) {
                        toast("工作区不可用：${e.message}")
                        finish()
                    }
                    return@launch
                }
            if (isFinishing || isDestroyed) return@launch
            if (target == null) {
                toast("工作区目录无效或无法访问，请重新选择")
                finish()
                return@launch
            }
            openRoot(target, savedInstanceState)
        }
    }

    private suspend fun openRoot(
        target: File,
        savedInstanceState: Bundle?,
    ) {
        root = target
        tabOwner = WorkspaceTabs.claim(root)
        env = LinuxEnv(this)
        recoveryIndex = savedInstanceState?.getString(STATE_RECOVERY)
        val keep = recoveryIndex
        workspaceIo.execute { runCatching { recovery.prune(keep, ::workspaceTaskIds) } }
        val generation = ++restoreGeneration

        fun current() = !isFinishing && !isDestroyed && target == root && generation == restoreGeneration && keep == recoveryIndex

        val restored =
            try {
                val snapshot = readSnapshot(target, savedInstanceState, keep)
                if (!current()) return
                if (snapshot != null) attachSnapshot(snapshot)
                snapshot != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!current()) return
                closeAllTabs()
                AppLog.w(tag, "恢复草稿失败：${e.javaClass.simpleName}")
                toast("无法恢复草稿，尝试读取上次保存的标签")
                false
            }
        showWorkspace()
        if (!restored) restoreTabs(savedInstanceState?.getString(STATE_ACTIVE))
    }

    /** 快照交付前不展示可操作的空标签栏，也不消费系统交接的索引或大正文。 */
    private fun showWorkspace() {
        pendingState = null
        recreation.largeSnapshot = null
        setCodaContent { backdrop -> WorkspaceScreen(backdrop) }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = handleBack()
            },
        )
    }

    /** Sheet 自带优先级更高的返回回调，退场未脱离窗口前仍拦住下一层。 */
    private fun backTarget(): BackTarget? {
        if (exiting || isFinishing || isDestroyed || ComposeCodaSheet.hasAttachedOverlay(this)) return null
        return BackTarget(activePage(), overviewVisible, history.lastOrNull { it != activeId })
    }

    /** 标题栏、系统返回、左缘松手共用一条路径：总览 → 页内 → 历史 → 确认所有脏页后退场。 */
    private fun handleBack() {
        edge = null
        val target = backTarget() ?: return
        when {
            target.overview -> hideOverview()
            target.page?.onBack() == true -> return
            target.previous != null -> stepBack()
            else -> guardDirtyEditor { exiting = true }
        }
    }

    override fun onPause() {
        edge = null
        super.onPause()
        if (::root.isInitialized) persist()
    }

    override fun onStart() {
        super.onStart()
        // 等待恢复期间还可能需要 ViewModel 中的大正文。
        if (::root.isInitialized && pendingState == null) recreation.largeSnapshot = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::root.isInitialized || pendingState != null) {
            // 连续旋转时只转交尚未消费的工作台字段，不覆盖系统刚保存的新状态。
            pendingState?.let { saved ->
                for (key in listOf(EXTRA_ROOT, STATE_RECOVERY, STATE_ACTIVE)) {
                    saved.getString(key)?.let { outState.putString(key, it) }
                }
                saved.getBundle(STATE_SNAPSHOT)?.let { outState.putBundle(STATE_SNAPSHOT, it) }
            }
            return
        }
        outState.putString(EXTRA_ROOT, root.absolutePath)
        recreation.largeSnapshot = null
        // 只有占位时没有增量；有真实操作则连同「仍需合并」的标志存入快照。
        if (restorePending && closedDuringRestore.isEmpty() && tabs.singleOrNull()?.data?.kind == WorkspaceTabs.OVERVIEW) {
            replaceRecovery(null)
            return
        }
        outState.putString(STATE_ACTIVE, activeId)
        val snapshot = Bundle()
        if (restorePending) snapshot.putBoolean("pending", true)
        var chars = 0L
        for ((tab, page) in tabs) {
            if (page !is FilesPage) continue
            val draft = Bundle()
            chars += page.saveEditorDraft(draft)
            if (!draft.isEmpty) {
                snapshot.putBundle("draft:${tab.id}", draft)
                chars += 512 // 预留每页的 Bundle 键、文件版本和编码等开销。
            }
            editorBuffers[tab.state.optString("bufferKey")]?.let { buffer ->
                snapshot.putString("buffer:${tab.id}", buffer)
                chars += buffer.length
            }
        }
        // saveEditorDraft 会同步最后一帧输入，可能把预览转为常驻；此后再快照标签状态。
        val data = tabs.map { it.data.copy(state = it.page.saveState()) }
        val encoded = WorkspaceTabs.encode(root, data, activeId)
        if (closedDuringRestore.isNotEmpty()) encoded.put("closed", JSONArray(closedDuringRestore))
        val metadata = encoded.toString()
        snapshot.putString("tabs", metadata)
        chars += metadata.length
        // 多个 2 MiB 编辑器不能直接塞进同一次 Binder 调用，也不能截断正文或混入磁盘标签。
        if (chars <= MAX_SNAPSHOT_CHARS) {
            outState.putBundle(STATE_SNAPSHOT, snapshot)
            replaceRecovery(null)
            return
        }
        val index = UUID.randomUUID().toString()
        recreation.largeSnapshot = index to snapshot
        outState.putString(STATE_RECOVERY, index)
        try {
            // 这里是进程被回收前最后的同步交接点。排在普通 workspace.json 后面会留下空索引。
            recovery.write(index, snapshot, taskId)
            replaceRecovery(index)
        } catch (e: Exception) {
            AppLog.w(tag, "草稿恢复文件保存失败：${e.javaClass.simpleName}")
            toast("草稿未能保存到恢复文件，进程终止后可能丢失，请手动保存")
        }
    }

    // 只在后台发现过期快照时查询。即使进程被杀，最近任务仍可能分别持有各自的 Bundle。
    @Suppress("DEPRECATION")
    private fun workspaceTaskIds(): Set<Int> {
        val manager = checkNotNull(getSystemService(ActivityManager::class.java))
        val tasks =
            manager.appTasks.mapTo(mutableSetOf()) {
                val info = it.taskInfo
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.taskId else info.persistentId
            }
        check(taskId in tasks && tasks.all { it >= 0 })
        return tasks
    }

    private fun replaceRecovery(index: String?) {
        val previous = recoveryIndex
        recoveryIndex = index
        if (previous != null && previous != index) {
            workspaceIo.execute { runCatching { recovery.delete(previous) } }
        }
    }

    private data class SnapshotTab(
        val data: WorkspaceTab,
        val buffer: String?,
        val draft: Bundle?,
    )

    private data class Snapshot(
        val tabs: List<SnapshotTab>,
        val active: String,
        val pending: Boolean,
        val closed: List<String>,
    )

    private suspend fun readSnapshot(
        target: File,
        saved: Bundle?,
        index: String?,
    ): Snapshot? {
        // ViewModel 只在主线程访问。内联 Bundle 留给连续旋转时转交，另取副本在后台解包。
        val cached = saved?.getBundle(STATE_SNAPSHOT)?.let(::Bundle) ?: recreation.largeSnapshot?.takeIf { it.first == index }?.second
        if (cached == null && index == null) return null
        return withContext(Dispatchers.IO) {
            val state = cached ?: readRecovery(checkNotNull(index))
            ensureActive()
            val metadata = JSONObject(checkNotNull(state.getString("tabs")))
            val (restored, active) = WorkspaceTabs.decode(target, metadata)
            check(restored.isNotEmpty())
            val closed = metadata.optJSONArray("closed")?.let { ids -> List(ids.length()) { ids.getString(it) } }.orEmpty()
            val entries =
                restored.map { data ->
                    SnapshotTab(data, state.getString("buffer:${data.id}"), state.getBundle("draft:${data.id}"))
                }
            Snapshot(entries, active ?: restored.first().id, state.getBoolean("pending"), closed)
        }
    }

    /** 先重建所有后台页的脏状态，再激活当前页；不等普通标签写盘。 */
    private fun attachSnapshot(snapshot: Snapshot) {
        restorePending = snapshot.pending
        closedDuringRestore.addAll(snapshot.closed)
        for ((data, buffer, draft) in snapshot.tabs) {
            val entry = attach(data)
            tabs += entry
            if (buffer != null) editorBuffers[data.state.optString("bufferKey")] = buffer
            if (draft != null) (entry.page as? FilesPage)?.restoreEditorDraft(draft)
        }
        setActive(snapshot.active)
        if (restorePending) restoreTabs()
    }

    override fun onDestroy() {
        tabOwner?.release()
        if (isFinishing) replaceRecovery(null)
        closeAllTabs()
        envWaiters.clear()
        super.onDestroy()
        // shutdown 而不是 shutdownNow：后者会中断在途的 ensureReady/background，
        // 并与仍在提交的 worker.execute 抢出 RejectedExecutionException（#556）。
        worker.shutdown()
        // IO 线程是 daemon，shutdown() 让排队的写盘自然做完；
        // 之前在这里 awaitTermination(2s) 是主线程同步等待，会卡退出动画甚至 ANR。
        workspaceIo.shutdown()
    }

    // -------------------------------------------------------------- 容器能力

    /** 当前标签页，可能为空。 */
    fun activePage(): WorkspacePage? = tabs.firstOrNull { it.data.id == activeId }?.page

    /** 后台执行并回到主线程交付结果；异常只记录，不打断界面。 */
    fun <T> background(
        work: () -> T,
        then: (T) -> Unit,
        onError: (() -> Unit)? = null,
    ) {
        // onDestroy 之后线程池已 shutdown：迟到的提交直接丢弃，不能崩在主线程。
        // runCatching 必须包住真正的提交本身——先探测再提交是 TOCTOU，
        // shutdown 可能正好落在两次调用之间（OCR 复核 medium）。
        // ensureEnv 回调会把实际的终端启动 / Git 操作提交到这里。排队期间可能又开始
        // 备份或决定重启；只让这批子任务在后台重新取门，普通文件和 UI 任务不受影响。
        val usesEnvironment = deliveringEnv
        runCatching {
            worker.execute {
                val outcome = runCatching { if (usesEnvironment) BackupTransaction.withActiveProcess(work) else work() }
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    outcome
                        .onSuccess { value -> then(value) }
                        .onFailure { onError?.invoke() }
                }
            }
        }
    }

    // 主线程只尝试取门，不等锁。缓存命中和后台装配结果投递都不能越过正在进行的备份。
    private fun deliverReady(waiters: List<(Boolean) -> Unit>): Boolean =
        BackupTransaction.tryRun {
            envState = 2
            deliveringEnv = true
            try {
                for (waiter in waiters) waiter(true)
            } finally {
                deliveringEnv = false
            }
        }

    /** 确认容器环境可用；同一时刻只准备一次，其余调用排队等待。 */
    fun ensureEnv(then: (Boolean) -> Unit) {
        when (envState) {
            2 -> {
                if (deliverReady(listOf(then))) return
            }

            -1 -> {
                // 上次准备失败：允许再试一次。之前这里直接返回 false，
                // 一次失败会让整个工作区永久停在「环境未就绪」。
                envState = 0
            }

            1 -> {
                envWaiters += then
                return
            }
        }
        envState = 1
        envWaiters += then
        showStatus("正在准备环境")
        // 同 background()：runCatching 包住真正的提交本身，shutdown 后的迟到提交
        // 丢弃而不是抛 RejectedExecutionException（探测再提交是 TOCTOU，OCR 复核）。
        val submitted =
            runCatching {
                worker.execute {
                    val ok =
                        runCatching { env.ensureWorkspaceReady({ text -> main.post { showStatus(text) } }) }
                            .getOrDefault(false)
                    main.post {
                        // destroy 后 worker 任务仍可能跑完（shutdown 不中断在途任务）：
                        // 这里若照常回调，waiter 们会去碰已销毁的页面。
                        if (isFinishing || isDestroyed) return@post
                        hideStatus()
                        val waiters = envWaiters.toList()
                        envWaiters.clear()
                        if (ok && deliverReady(waiters)) return@post
                        envState = -1
                        for (waiter in waiters) waiter(false)
                        toast("环境未就绪")
                    }
                }
            }.isSuccess
        if (!submitted) {
            // 提交被拒（onDestroy 已 shutdown）：环境标回失败可重试。
            envState = -1
            // 排队的 waiter 必须逐个以「失败」回调（OCR #957）：直接 clear() 会让
            // 传了 then 的调用方（页面在跑命令前等环境）永远等不到续跑。
            val waiters = envWaiters.toList()
            envWaiters.clear()
            for (waiter in waiters) {
                runCatching { waiter(false) }
                    .onFailure { AppLog.w(tag, "环境失败回调抛异常：${it.message}") }
            }
        }
    }

    /** 切到某个种类的标签；已存在则直接切过去，否则新建。 */
    fun openPage(kind: String) {
        val existing = tabs.firstOrNull { it.data.kind == kind }
        if (existing != null) {
            selectTab(existing.data.id)
        } else {
            createTab(kind, null)
        }
    }

    /** 切到另一个根目录，标签按新目录下记录的那一份恢复。 */
    fun switchRoot(file: File) {
        val target = file.absolutePath
        if (target == root.absolutePath) return
        // 切换根目录会重建全部标签：先把未保存的编辑器处理掉，取消就留在原工作区。
        guardDirtyEditor { switchRootNow(file) }
    }

    private fun switchRootNow(file: File) {
        val target = file.absolutePath
        // OCR #819：ensureState 会抛异常；只读挂载/满盘时不能崩在切换中途，
        // 更不能在 select 已改设置后才失败——先建状态目录，成功才落设置。
        try {
            Workspaces.ensureState(file)
        } catch (e: Exception) {
            toast("无法切换到该目录：${e.message ?: "状态目录创建失败"}")
            return
        }
        persist()
        Workspaces.select(this, target)
        closeAllTabs()
        tabOwner?.release()
        root = file
        tabOwner = WorkspaceTabs.claim(root)
        if (pendingState != null) showWorkspace()
        restoreTabs()
        activePage()?.onShown()
        updateBar()
    }

    private fun closeAllTabs() {
        editorOpenGeneration++
        for (entry in tabs.toList()) {
            entry.page.onClosed()
            releaseEditorBuffer(entry.data.state)
        }
        tabs.clear()
        closedDuringRestore.clear()
        activeId = null
        history.clear()
        ahead.clear()
    }

    // ---------------------------------------------------------------- 装配

    private fun restoreTabs(previousActive: String? = null) {
        // 路径回落与迁移失败必须让用户看到（#93）：否则文件「消失」了却没有任何解释。
        val pathNote = Workspaces.migrationWarning ?: Workspaces.fallbackReason
        if (pathNote != null) showStatus(pathNote)
        // 系统快照也可能拍在读盘完成前。此时 tabs 是上一代尚未写回的增量，不能另立占位页。
        restorePending = true
        persistDroppedDuringRestore = tabs.isNotEmpty()
        if (tabs.isEmpty()) {
            val fallback = WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.OVERVIEW, JSONObject())
            tabs += attach(fallback)
            setActive(fallback.id)
        }
        val generation = ++restoreGeneration
        val target = root
        background(
            work = { WorkspaceTabs.loadForRestore(target) },
            then = then@{ (saved, active) ->
                if (generation != restoreGeneration || target != root) return@then
                if (saved.isNotEmpty()) {
                    val selected = previousActive?.takeIf { id -> saved.any { it.id == id } } ?: active
                    mergeTabs(saved, selected)
                }
                restorePending = false
                closedDuringRestore.clear()
                if (persistDroppedDuringRestore) persist()
                persistDroppedDuringRestore = false
            },
            onError = {
                if (generation == restoreGeneration && target == root) {
                    // 暂时读不到不等于磁盘为空；保留写闸和增量，重建时再试。
                    toast("无法读取已有标签，本次不覆盖原工作区记录")
                }
            },
        )
    }

    /** 保留用户刚打开的页面实例（含编辑器队列），已关闭或已替换的增量不会出现在 tabs 里。 */
    private fun mergeTabs(
        saved: List<WorkspaceTab>,
        savedActive: String?,
    ) {
        val placeholder = tabs.firstOrNull { it.data.kind == WorkspaceTabs.OVERVIEW }
        val additions = tabs.filterNot { it === placeholder }
        val ids = additions.mapTo(closedDuringRestore.toMutableSet()) { it.data.id }
        val editorKeys = additions.mapNotNullTo(mutableSetOf()) { it.data.editorKey() }
        val newPreview = additions.any { it.data.preview }
        val restored =
            saved
                .mapNotNull { data ->
                    // 旧实例可能在保存系统快照后才完成合并。同一 id/编辑目标只保留一次，以活页为准。
                    if (data.id in ids || data.editorKey() in editorKeys) return@mapNotNull null
                    if (newPreview) data.preview = false
                    attach(data)
                }.toMutableList()
        val home = restored.firstOrNull { it.data.kind == WorkspaceTabs.OVERVIEW }
        if (home == null) {
            restored.add(0, placeholder ?: attach(WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.OVERVIEW, JSONObject())))
        } else if (placeholder != null) {
            // 占位页持有进程级状态监听，替换时要释放；历史不得再指向它。
            placeholder.page.onClosed()
            history.replaceId(placeholder.data.id, home.data.id)
            ahead.replaceId(placeholder.data.id, home.data.id)
            if (activeId == placeholder.data.id) activeId = null
        }
        tabs.clear()
        tabs.addAll(restored)
        tabs.addAll(additions)
        val initial =
            when {
                additions.isNotEmpty() -> activeId ?: home?.data?.id
                restored.any { it.data.id == savedActive } -> savedActive
                else -> null
            }
        setActive(initial ?: tabs.first().data.id)
    }

    private fun ArrayDeque<String>.replaceId(
        old: String,
        new: String,
    ) {
        for (i in indices) if (this[i] == old) this[i] = new
    }

    private fun WorkspaceTab.editorKey(): String? =
        if (kind == WorkspaceTabs.EDITOR) state.optString("bufferKey").ifEmpty { state.optString("path") }.ifEmpty { null } else null

    private fun attach(data: WorkspaceTab): OpenTab {
        val page = createPage(data)
        return OpenTab(data, page)
    }

    private fun createPage(data: WorkspaceTab): WorkspacePage =
        when (data.kind) {
            WorkspaceTabs.FILES -> FilesPage(this, data.state)
            WorkspaceTabs.EDITOR -> EditorPage(this, data.state)
            WorkspaceTabs.GIT -> GitPage(this, data.state)
            WorkspaceTabs.TERMINAL -> TerminalPage(this, data.state)
            else -> OverviewPage(this, data.state)
        }

    /** 文件页的「以文本打开」也走 openEditor：这里统一挡掉超大与二进制文件。 */
    private fun blockedEditorReason(file: File): String? {
        if (!file.isFile) return null
        if (file.length() > MAX_EDITOR_BYTES) return "文件超过 2 MB，未打开"
        val head = ByteArray(minOf(8192, file.length().toInt().coerceAtLeast(0)))
        if (head.isEmpty()) return null
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrNull() ?: return null
        // 只看真正读到的字节（OCR low #828）：read 不保证填满缓冲区，未读部分是 0，
        // 按整个数组判断会把普通文本文件误判成二进制。
        for (i in 0 until read) {
            if (head[i] == 0.toByte()) return "这是二进制文件，已阻止以文本打开"
        }
        return null
    }

    /** 在途预览替换确认只授权这次打开；切根或新请求都作废旧确认。 */
    private var editorOpenGeneration = 0L

    /**
     * 打开一个文件到编辑器标签页。
     *
     * 浏览与编辑是两种页面：文件页只负责列表，编辑器单独成页。单点文件给的是预览标签，
     * 同一时间只留一个，再点别的文件就在原位置换掉；改动或保存后转成常驻。
     */
    internal fun openEditor(
        path: String,
        preview: Boolean = true,
        markdown: Boolean = false,
        prefetched: EditorContent? = null,
    ) {
        val token = ++editorOpenGeneration
        // 入口统一把关：文件页的「以文本打开」也会走到这里，不能只在列表层限制。
        blockedEditorReason(File(path))?.let {
            Toast.makeText(this, it, Toast.LENGTH_SHORT).show()
            return
        }
        val existing =
            tabs.firstOrNull {
                it.data.kind == WorkspaceTabs.EDITOR && it.data.state.optString("path") == path
            }
        if (existing != null) {
            // 同文件已经在标签里：按这次请求的打开方式切换 Markdown，
            // 否则用户从「打开方式」选 Markdown 会毫无反应。
            if (existing.data.state.optBoolean("markdown") != markdown) {
                existing.data.state.put("markdown", markdown)
                (existing.page as? FilesPage)?.setMarkdownMode(markdown)
                persist()
            }
            if (!preview) promoteTab(existing.data.id)
            selectTab(existing.data.id)
            hideOverview()
            return
        }
        val state = JSONObject().put("path", path).put("markdown", markdown)
        // 预览标签在原位置替换，标签顺序不跳。
        val slot = if (preview) tabs.indexOfFirst { it.data.preview } else -1
        val old = tabs.getOrNull(slot)
        // hasUnsavedEditor 会同步尚未交给 snapshotFlow 的输入。若旧页因此转为常驻，就另开标签。
        val dirtyPage = (old?.page as? FilesPage)?.takeIf { it.hasUnsavedEditor() }
        if (old != null && old.data.preview) {
            // 被顶替的预览标签可能有未保存编辑（改动即转常驻，但 200ms 判脏去抖
            // 与在途保存都没承诺转成功）：同 closeTab 一致先问过再扔（OCR medium）。
            // 移除必须放进确认后的路径：先 remove 再问的话，用户一拒绝
            // 标签就从 tabs 里消失了，状态对不上。
            if (dirtyPage != null) {
                // 保存期间文件页可能已关闭、切走，或开始了尚未交付给宿主的新预读。
                val source = activePage()
                val sourceGeneration = (source as? FilesPage)?.openGeneration
                dirtyPage.requestLeaveEditor { canLeave ->
                    if (!canLeave || token != editorOpenGeneration || source !== activePage()) return@requestLeaveEditor
                    if (source is FilesPage && sourceGeneration != source.openGeneration) return@requestLeaveEditor
                    // 重新定位原标签实例，不能沿用旧 slot 或命中恢复后复用的 id。
                    val index = tabs.indexOfFirst { it === old }
                    if (index < 0) return@requestLeaveEditor
                    tabs.removeAt(index)
                    replacePreviewSlot(index, old, state, preview, prefetched)
                }
                return
            }
            tabs.removeAt(slot)
            replacePreviewSlot(slot, old, state, preview, prefetched)
        } else {
            val entry = attach(WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.EDITOR, state, preview))
            tabs += entry
            selectTab(entry.data.id, prefetched)
            hideOverview()
        }
    }

    /** 预览标签确认丢弃后真正换上新标签；脏询问被拒绝时不会走到这里。 */
    private fun replacePreviewSlot(
        slot: Int,
        old: OpenTab,
        state: JSONObject,
        preview: Boolean,
        prefetched: EditorContent?,
    ) {
        releaseTab(old)
        // 被顶替的就是当前页：先把 activeId 清掉，免得历史里留一个不存在的 id。
        if (activeId == old.data.id) activeId = null
        val entry = attach(WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.EDITOR, state, preview))
        tabs.add(slot, entry)
        selectTab(entry.data.id, prefetched)
        updateBar()
        persist()
        hideOverview()
    }

    /**
     * 文件页把文件或目录改名/移动之后，同步已打开的编辑器标签。
     *
     * 不同步的话编辑器仍拿着旧 [java.io.File]，保存时会把旧路径的文件重新创建出来，
     * 而改名后的文件收不到任何修改。
     */
    fun onFilesMoved(
        oldPath: String,
        newPath: String,
    ) {
        val oldPrefix = oldPath.trimEnd('/') + "/"
        var touched = false
        for (entry in tabs.toList()) {
            if (entry.data.kind != WorkspaceTabs.EDITOR) continue
            val path = entry.data.state.optString("path")
            if (path.isEmpty()) continue
            val affected = path == oldPath || path.startsWith(oldPrefix)
            if (!affected) continue
            val next = newPath + path.removePrefix(oldPath)
            entry.data.state.put("path", next)
            (entry.page as? FilesPage)?.rebindEditorPath(path, File(next))
            touched = true
        }
        if (touched) persist()
    }

    /**
     * 文件页删除了文件或目录：解除受影响编辑器的保存目标。
     *
     * 直接关标签会丢未保存内容，所以保留正文，只把目标置空；保存时明确提示而不是重建文件。
     */
    fun onFilesDeleted(path: String) {
        val prefix = path.trimEnd('/') + "/"
        var touched = false
        for (entry in tabs.toList()) {
            if (entry.data.kind != WorkspaceTabs.EDITOR) continue
            val current = entry.data.state.optString("path")
            if (current.isEmpty()) continue
            if (current != path && !current.startsWith(prefix)) continue
            (entry.page as? FilesPage)?.detachDeletedFile(current)
            entry.data.state.remove("path")
            entry.data.state.put("detached", true)
            touched = true
        }
        if (touched) persist()
    }

    /** 只读预览的正文不进 JSON 状态，按标签 key 暂存在内存里。 */
    private val editorBuffers = mutableMapOf<String, String>()

    /** 打开一段只读文本（压缩包内预览等），同样占一个编辑器标签。 */
    fun openReadOnlyEditor(
        name: String,
        content: String,
    ) {
        editorOpenGeneration++
        // 键里带上内容指纹：只按「文件名 + 长度」会让不同目录的同名同长文件
        // 命中同一个标签，第二次打开看到的是上一个文件的内容。
        val key = "ro:$name:${content.length}:${content.hashCode()}"
        // 同一个文件重复点：复用已有标签，不要每次点都新建一个同名预览。
        val existing =
            tabs.firstOrNull {
                it.data.kind == WorkspaceTabs.EDITOR &&
                    it.data.state.optBoolean("readonly") &&
                    it.data.state.optString("bufferKey") == key
            }
        if (existing != null) {
            selectTab(existing.data.id)
            hideOverview()
            return
        }
        editorBuffers[key] = content
        val state =
            JSONObject()
                .put("readonly", true)
                .put("name", name)
                .put("bufferKey", key)
        // 只读预览也遵守「预览标签只有一个」：在原位置替换并释放旧正文。
        val slot = tabs.indexOfFirst { it.data.preview }
        if (slot >= 0) {
            val old = tabs.removeAt(slot)
            releaseTab(old)
            if (activeId == old.data.id) activeId = null
            val entry = attach(WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.EDITOR, state, preview = true))
            tabs.add(slot, entry)
            selectTab(entry.data.id)
            updateBar()
            persist()
            hideOverview()
            return
        }
        val entry = attach(WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.EDITOR, state, preview = true))
        tabs += entry
        selectTab(entry.data.id)
        hideOverview()
    }

    /** 只读预览的正文只活在这个标签里：标签关掉或顶替时把内存副本释放。 */
    private fun releaseEditorBuffer(state: JSONObject) {
        if (!state.optBoolean("readonly")) return
        editorBuffers.remove(state.optString("bufferKey"))
    }

    /** 编辑器页取只读正文。 */
    fun editorBuffer(key: String): String? = editorBuffers[key]

    /** 预览标签转常驻。@return 真的转换成功时为 true。 */
    fun promoteTab(id: String): Boolean {
        val entry = tabs.firstOrNull { it.data.id == id } ?: return false
        if (!PreviewPromotion.promote(entry.data)) return false
        updateBar()
        persist()
        return true
    }

    /**
     * 该页所在标签当前是否已是常驻（非预览）。
     *
     * 与 [promotePage] 配合使用（OCR low #828）：promote 对「本来就是常驻」也返回
     * false，而这种情况不会自己变好，调用方必须能区分它，否则每次改动都要重扫一遍标签。
     */
    fun isPagePinned(page: WorkspacePage): Boolean = tabs.firstOrNull { it.page === page }?.let { !it.data.preview } ?: false

    /** 页面用：把自己从预览转成常驻。找不到标签时返回 false，调用方还能再试。 */
    fun promotePage(page: WorkspacePage): Boolean {
        val entry = tabs.firstOrNull { it.page === page } ?: return false
        return promoteTab(entry.data.id)
    }

    /** 页面用：关闭自己所在的标签页。 */
    fun closePage(page: WorkspacePage) {
        tabs.firstOrNull { it.page === page }?.let { closeTab(it.data.id) }
    }

    private fun createTab(
        kind: String,
        state: JSONObject?,
    ) {
        val entry = attach(WorkspaceTab(WorkspaceTabs.newId(), kind, state ?: JSONObject()))
        tabs += entry
        selectTab(entry.data.id)
    }

    /** 记入历史的一次切换。 */
    private fun selectTab(
        id: String,
        prefetched: EditorContent? = null,
    ) {
        if (id == activeId) {
            hideOverview()
            return
        }
        activeId?.let { history.addLast(it) }
        ahead.clear()
        setActive(id, prefetched)
        persist()
    }

    /** 不记历史的切换。 */
    private fun setActive(
        id: String,
        prefetched: EditorContent? = null,
    ) {
        val next = tabs.firstOrNull { it.data.id == id } ?: return
        if (activeId != id) {
            edge = null
            tabs.firstOrNull { it.data.id == activeId }?.let { previous ->
                previous.page.onHidden()
            }
            activeId = id
            // 预读正文只随本次激活交给目标编辑器。即使开页失败，也不会留给复用同一路径的标签。
            if (next.page is EditorPage) next.page.onShown(prefetched) else next.page.onShown()
        }
        updateBar()
    }

    private fun stepBack() {
        while (activeId != null && history.lastOrNull() == activeId) history.removeLast()
        val previous = history.removeLastOrNull() ?: return
        activeId?.let { ahead.addLast(it) }
        setActive(previous)
        hideOverview()
        persist()
    }

    private fun stepAhead() {
        val next = ahead.removeLastOrNull() ?: return
        activeId?.let { history.addLast(it) }
        setActive(next)
        hideOverview()
        persist()
    }

    private fun closeTab(id: String) {
        val entry = tabs.firstOrNull { it.data.id == id } ?: return
        val page = entry.page
        // 脏编辑器先问过再关：标签栏的 ✕ 与「关闭当前标签」都走这里。
        if (page is FilesPage && page.hasUnsavedEditor()) {
            page.requestLeaveEditor { canClose -> if (canClose) closeTabNow(id) }
            return
        }
        closeTabNow(id)
    }

    private fun releaseTab(entry: OpenTab) {
        val id = entry.data.id
        // 上一代可能已把系统快照里的增量合并写盘。记录关闭/替换，防止迟到的读盘重新打开它。
        if (restorePending) closedDuringRestore.add(id)
        entry.page.onClosed()
        releaseEditorBuffer(entry.data.state)
        history.removeAll { it == id }
        ahead.removeAll { it == id }
    }

    private fun closeTabNow(id: String) {
        val index = tabs.indexOfFirst { it.data.id == id }
        if (index < 0) return
        val entry = tabs.removeAt(index)
        releaseTab(entry)
        if (activeId == id) {
            activeId = null
            val neighbour = tabs.getOrNull(index) ?: tabs.getOrNull(index - 1)
            if (neighbour != null) setActive(neighbour.data.id)
        }
        if (tabs.isEmpty()) {
            val fresh = attach(WorkspaceTab(WorkspaceTabs.newId(), WorkspaceTabs.OVERVIEW, JSONObject()))
            tabs += fresh
            setActive(fresh.data.id)
        }
        updateBar()
        persist()
    }

    private fun closeOthers(keep: String) {
        guardDirtyEditor(exceptId = keep) {
            for (entry in tabs.toList()) {
                // 已经逐个确认过，直接关，别在 closeTab 里把同一页面再问一次
                if (entry.data.id != keep) closeTabNow(entry.data.id)
            }
            selectTab(keep)
        }
    }

    private fun closeAll() {
        guardDirtyEditor {
            // 已经逐个确认过，这里直接关，避免同一页面被再问一次
            for (entry in tabs.toList()) closeTabNow(entry.data.id)
        }
    }

    /**
     * 关闭多个标签或切换根目录前，逐个处理脏编辑器；任何一个拒绝就整步中止。
     *
     * 之前只取第一个脏页面，确认后照常执行——其余标签的未保存内容被静默丢弃。
     */
    private fun guardDirtyEditor(
        exceptId: String? = null,
        action: () -> Unit,
    ) {
        // 逐页保存可能很慢。前面已获准关闭的页若又有编辑，需要按新版本再问一次。
        val approved = mutableMapOf<FilesPage, Long>()

        fun next() {
            val page =
                tabs
                    .asSequence()
                    .filter { it.data.id != exceptId }
                    .mapNotNull { it.page as? FilesPage }
                    .firstOrNull { approved[it] != it.editorEditRevision && it.hasUnsavedEditor() }
            if (page == null) {
                action()
                return
            }
            page.requestLeaveEditor { ok ->
                if (ok) {
                    approved[page] = page.editorEditRevision
                    next()
                }
            }
        }
        next()
    }

    /** 底栏状态变化：自增版本号驱动 Compose 重组。 */
    private fun updateBar() {
        barTick++
    }

    // 单线程：连续切标签会连发多次 persist，串行写才不会互相覆盖
    // （原子写能保证不写坏，但并发时后完成的可能是旧快照）。
    private val workspaceIo =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "coda-workspace-state").apply { isDaemon = true }
        }

    /**
     * 异步恢复是否还在进行（#786）。
     *
     * 期间 tabs 里只有占位概览页，任何 persist 都会把它写进 workspace.json，
     * 覆盖掉用户真实的标签集合，且不可逆。
     */
    private var restorePending = false
    private val closedDuringRestore = mutableSetOf<String>()

    /** 恢复代际：切根目录时递增，旧回调不得放开新恢复的写盘闸门。 */
    private var restoreGeneration = 0

    /** 恢复期间是否需要在合并后补写一次。 */
    private var persistDroppedDuringRestore = false

    private fun persist() {
        // 根目录已确定但私有快照仍在 IO：onPause 或切根不能用空页覆盖磁盘记录。
        if (pendingState != null) return
        val owner = tabOwner?.takeIf { it.isCurrent } ?: return
        // 回填期间只记录有增量，等当前根和代际合并后统一补写。
        if (restorePending) {
            persistDroppedDuringRestore = true
            return
        }
        // saveState() 要读当前页面的 UI 状态，只能在主线程收；
        // 序列化与写盘挪到后台，切标签、开新标签都会走到这里，
        // 主线程同步写文件没必要。
        for (entry in tabs) {
            // 原地更新而不是换对象（OCR #964）：页面在构造时捕获了 state 引用
            // （EditorPage.title/subtitle、GitPage、OverviewPage 都直接读它），
            // 一旦换成新 JSONObject，宿主后续的改动（onFilesMoved 改 path、
            // onFilesDeleted 删 path）就落在新对象上，页面标题永远停在首次持久化
            // 之前的值。保留同一实例、只替换内容，页面与标签栏读到的才是同一份。
            val fresh = entry.page.saveState()
            val target = entry.data.state
            if (fresh === target) continue
            val stale =
                target
                    .keys()
                    .asSequence()
                    .toList()
                    .filter { !fresh.has(it) }
            stale.forEach { target.remove(it) }
            fresh.keys().asSequence().forEach { key -> target.put(key, fresh.opt(key)) }
        }
        // 快照必须深拷贝（OCR #991）：tabs.map { it.data } 里装的是同一批 state 引用，
        // 后台线程序列化时主线程仍会改它们（openEditor 写 markdown、文件移动改 path）。
        // org.json 不是线程安全的，并发改+序列化会抛异常或写出撕裂的快照。
        // 拷贝在主线程完成，后台只碰这份独立副本。
        val snapshot =
            tabs.map { tab ->
                val copy =
                    runCatching { JSONObject(tab.data.state.toString()) }.getOrElse {
                        AppLog.w(tag, "标签 ${tab.data.id} 的状态无法深拷贝，按空状态保存：${it.message}")
                        JSONObject()
                    }
                tab.data.copy(state = copy)
            }
        // root 必须在排队时就取快照：switchRootNow 会先 persist() 再改 root，
        // 后台任务真正执行时 root 可能已经是新目录，于是「新 root + 旧 tabs」
        // 把上一个工作区的标签写进新工作区的 .coda/workspace.json（#61）。
        if (!workspaceIo.isShutdown) owner.enqueueSave(workspaceIo, snapshot, activeId)
    }

    // ------------------------------------------------------------ 标签总览

    private fun toggleOverview() {
        if (overviewVisible) hideOverview() else showOverview()
    }

    private fun showOverview() {
        edge = null
        overviewVisible = true
    }

    private fun hideOverview() {
        overviewVisible = false
    }

    // -------------------------------------------------------------- 弹出面板

    /**
     * 新建标签页的选择页。
     *
     * [into] 非空表示就地换页（从标签菜单点"新建标签页"进来），复用那张卡片。
     */
    private fun showNewTabSheet(into: ComposeCodaSheet? = null) {
        val kinds =
            listOf(
                WorkspaceTabs.OVERVIEW,
                WorkspaceTabs.FILES,
                WorkspaceTabs.GIT,
                WorkspaceTabs.TERMINAL,
            )
        val sheet = into ?: ComposeCodaSheet(this).title("新建标签页")
        val rows: @Composable ColumnScope.() -> Unit = {
            for (kind in kinds) {
                WsSheetRow(iconFor(kind), WorkspaceTabs.label(kind), describeKind(kind)) {
                    sheet.dismiss()
                    createTab(kind, null)
                }
            }
        }
        if (into != null) {
            into.navigate {
                title("新建标签页")
                content { rows() }
                primaryAction("关闭") { it.dismiss() }
            }
            return
        }
        sheet.content { rows() }
        sheet.show()
    }

    private fun showTabActions(
        id: String,
        into: ComposeCodaSheet? = null,
    ) {
        val label = tabs.firstOrNull { it.data.id == id }?.let { WorkspaceTabs.labelOf(it.data) } ?: "标签"
        // 菜单页就地换到"标签操作"时，宿主是那张已经打开的卡；否则自己新建一张。
        val sheet = into ?: ComposeCodaSheet(this).title(label)
        val rows: @Composable ColumnScope.() -> Unit = {
            WsSheetRow(R.drawable.ic_close_lucide, "关闭标签", null) {
                sheet.dismiss()
                closeTab(id)
            }
            WsSheetRow(R.drawable.ic_close_lucide, "关闭其他标签", null) {
                sheet.dismiss()
                closeOthers(id)
            }
            WsSheetRow(R.drawable.ic_add, "新建标签页", null) {
                showNewTabSheet(sheet)
            }
        }
        if (into != null) {
            into.navigate {
                title(label)
                content { rows() }
            }
            return
        }
        sheet.content { rows() }
        sheet.show()
    }

    private fun showMenu() {
        val page = activePage()
        val pageItems = page?.menuItems().orEmpty()
        val baseItems =
            listOf(
                "新建标签页",
                "标签总览",
                "切换工作区目录",
                "刷新当前标签",
                "关闭当前标签",
                "关闭其他标签",
                "关闭全部标签",
            )
        // 页面自己的菜单（Git 的提交/分支/拉取/推送、文件页的新建等）之前从未被渲染，
        // 这些动作只能靠控制卡，入口等于不存在。这里合并进同一个菜单。
        val items = baseItems + pageItems.filter { it !in baseItems }
        val sheet = ComposeCodaSheet(this).title(root.name.ifEmpty { "工作区" }).subtitle(root.absolutePath)
        sheet.content {
            for (item in items) {
                WsSheetRow(null, item, null) {
                    // 异步切根可能在菜单打开后才完成，不能把旧菜单的操作发给新工作区。
                    if (page !== activePage()) {
                        sheet.dismiss()
                        return@WsSheetRow
                    }
                    when (item) {
                        // 这两项原本"关掉菜单再开新卡"，改成同一张卡就地换页
                        "新建标签页" -> {
                            showNewTabSheet(sheet)
                        }

                        "切换工作区目录" -> {
                            pickRoot(sheet)
                        }

                        else -> {
                            sheet.dismiss()
                            when (item) {
                                "标签总览" -> showOverview()
                                "刷新当前标签" -> refreshActivePage()
                                "关闭当前标签" -> activeId?.let { closeTab(it) }
                                "关闭其他标签" -> activeId?.let { closeOthers(it) }
                                "关闭全部标签" -> closeAll()
                                else -> page?.onMenuItem(item)
                            }
                        }
                    }
                }
            }
        }
        sheet.show()
    }

    /** 刷新当前标签：先压暗再回亮，给一次看得见的确认。 */
    private fun refreshActivePage() {
        val page = activePage() ?: return
        // 刷新动作直接调页面，不放在 LaunchedEffect 里等 refreshTick：屏幕未组合或
        // 后台时 tick 可能丢，刷新就成了静默空操作（OCR medium）；tick 只管压暗回亮。
        page.onMenuItem("刷新")
        // 刷新大多很快，内容原样重画时用户看不出发生过什么。
        // 先轻微压暗再回亮，给一次"确实刷新了"的确认感。
        refreshTick++
    }

    /** 选择工作区目录；[into] 非空时就地换页，不再关菜单另开一张。 */
    private fun pickRoot(into: ComposeCodaSheet? = null) {
        if (into != null) {
            DirectoryPicker.attachTo(into, this, "选择工作区目录", root) { switchRoot(it) }
        } else {
            DirectoryPicker.show(this, "选择工作区目录", root) { switchRoot(it) }
        }
    }

    private fun describeKind(kind: String): String =
        when (kind) {
            WorkspaceTabs.FILES -> "浏览、编辑与管理文件"
            WorkspaceTabs.EDITOR -> "查看与编辑文本文件"
            WorkspaceTabs.GIT -> "提交图与分支操作"
            WorkspaceTabs.TERMINAL -> "在当前目录下执行命令"
            else -> "任务与提交概览"
        }

    private fun iconFor(kind: String): Int =
        when (kind) {
            WorkspaceTabs.FILES -> R.drawable.ic_folder
            WorkspaceTabs.EDITOR -> R.drawable.ic_file
            WorkspaceTabs.GIT -> R.drawable.ic_branch
            WorkspaceTabs.TERMINAL -> R.drawable.ic_terminal
            else -> R.drawable.ic_chart
        }

    // ---------------------------------------------------------------- 手势

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) edge = null
    }

    private fun startEdge(ev: MotionEvent): Pair<BackTarget, WorkspaceBackDrag>? {
        if (ev.pointerCount != 1 || ev.x !in 0f..dp(28f).toFloat()) return null
        val target = backTarget() ?: return null
        // 只在明确没有页内手势的概览页竞争。Git 画布/详情、双栏文件/压缩包、编辑器
        // 选择与终端均有自己的横向或多指操作，不能先给子树 CANCEL 再问它是否消费。
        if (target.overview || target.page !is OverviewPage) return null
        val config = ViewConfiguration.get(this)
        return target to
            WorkspaceBackDrag(
                ev.getPointerId(0),
                ev.x,
                ev.y,
                config.scaledTouchSlop,
                dp(72f),
                config.scaledMinimumFlingVelocity,
                config.scaledMaximumFlingVelocity,
            )
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            edgeExclusive = false
            edge = startEdge(ev)
            return super.dispatchTouchEvent(ev)
        }
        val up = action == MotionEvent.ACTION_UP
        try {
            val candidate = edge
            if (candidate != null) {
                val (target, drag) = candidate
                if ((!up && action != MotionEvent.ACTION_MOVE) || ev.pointerCount != 1 ||
                    ev.getPointerId(0) != drag.pointer || target != backTarget()
                ) {
                    edge = null
                } else {
                    when (drag.update(ev.x, ev.y, ev.eventTime, up)) {
                        WorkspaceBackDrag.Result.Cancel -> {
                            edge = null
                        }

                        WorkspaceBackDrag.Result.Pass -> {
                            Unit
                        }

                        WorkspaceBackDrag.Result.Take -> {
                            if (!edgeExclusive) {
                                edgeExclusive = true
                                val cancel = MotionEvent.obtain(ev).apply { this.action = MotionEvent.ACTION_CANCEL }
                                try {
                                    super.dispatchTouchEvent(cancel)
                                } finally {
                                    cancel.recycle()
                                }
                            }
                        }

                        WorkspaceBackDrag.Result.Commit -> {
                            if (edgeExclusive) handleBack()
                        }
                    }
                }
            }
            return edgeExclusive || super.dispatchTouchEvent(ev)
        } finally {
            if (up || action == MotionEvent.ACTION_CANCEL) {
                edge = null
                edgeExclusive = false
            }
        }
    }

    // ---------------------------------------------------------------- 界面（Compose）

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    @Suppress("FunctionName")
    internal fun WorkspaceScreen(backdrop: LayerBackdrop) {
        val context = LocalContext.current
        val density = LocalDensity.current
        val scheme = MaterialTheme.colorScheme
        val topInset = with(density) { context.topSafeInsetPx().toDp() }
        val screenWidth = context.resources.displayMetrics.widthPixels
        val terminal = activePage()?.kind == WorkspaceTabs.TERMINAL
        val pageBackground = if (terminal) Color(terminalBarBackground) else scheme.surface
        val barBackground = if (terminal) Color(terminalBarBackground) else scheme.surfaceContainerLow
        val barForeground = if (terminal) Color(terminalBarForeground) else scheme.onSurfaceVariant
        val barDivider = if (terminal) Color(terminalBarDivider) else scheme.outlineVariant
        val barPill = if (terminal) Color(terminalBarPill) else scheme.surfaceContainerHigh

        // 入场：从手指已经拖出的比例接着滑到 0；退场：整体滑到屏幕右侧再结束页面。
        val offset = remember { Animatable(1f - startFraction) }
        LaunchedEffect(exiting) {
            if (exiting) {
                // 等实际动画（含系统倍率）跑到终点。入场中返回从当前值衔接，效果取消不 finish。
                val duration = com.coda.mobileui.Motion.STANDARD
                offset.animateTo(1f, tween(duration.toInt()))
                if (!isFinishing && !isDestroyed) finish()
            } else {
                val duration = (Motion.LARGE_MS * (1f - startFraction)).toLong().coerceAtLeast(Motion.SETTLE_MS)
                offset.animateTo(0f, tween(duration.toInt()))
            }
        }

        // 「刷新当前标签」的压暗回亮。
        var flash by remember { mutableStateOf(false) }
        LaunchedEffect(refreshTick) {
            if (refreshTick > 0) {
                flash = true
                delay(Motion.TAP_MS)
                flash = false
            }
        }
        val pageAlpha by animateFloatAsState(
            targetValue = if (flash) 0.55f else 1f,
            animationSpec = tween(durationMillis = if (flash) Motion.TAP_MS.toInt() else Motion.PANEL_MS.toInt()),
            label = "refreshFlash",
        )

        // 读一下底栏版本号：历史/前进/标签数变化时让底栏与总览重组。
        // barTick 只增不减（从 0 起），读它本身就会订阅，不必再和 0 比较（OCR low）。
        val bar = barTick
        val active = tabs.firstOrNull { it.data.id == activeId }
        val canBack = history.any { it != activeId }
        val canAhead = ahead.isNotEmpty()

        WorkspaceLayout(
            modifier = Modifier.graphicsLayer { translationX = offset.value * screenWidth },
            barBackground = barBackground,
            barDivider = barDivider,
            page = {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .background(pageBackground)
                            .padding(top = topInset)
                            .graphicsLayer { alpha = pageAlpha },
                ) {
                    if (active != null) {
                        key(active.data.id) { active.page.Content(backdrop) }
                    }
                }
            },
            tools = {
                ToolSlot {
                    ToolIcon(R.drawable.ic_arrow_back, "返回", barForeground, enabled = canBack) { handleBack() }
                }
                ToolSlot {
                    ToolIcon(R.drawable.ic_arrow_forward, "前进", barForeground, enabled = canAhead) {
                        if (ahead.isNotEmpty()) stepAhead()
                    }
                }
                ToolSlot {
                    ToolIcon(R.drawable.ic_add, "新建标签页", barForeground) { showNewTabSheet() }
                }
                ToolSlot {
                    Box(
                        modifier =
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(barPill)
                                .combinedClickable(
                                    onClick = { toggleOverview() },
                                    onLongClick = { activeId?.let { showTabActions(it) } },
                                ).padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(text = tabs.size.toString(), color = barForeground, fontSize = 13.sp)
                    }
                }
                ToolSlot {
                    ToolIcon(R.drawable.ic_more_vert, "更多操作", barForeground) { showMenu() }
                }
            },
        ) {
            // 顶部状态提示：从上方轻轻落下。
            AnimatedVisibility(
                visible = statusText != null,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset + 16.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = scheme.surfaceContainerLow,
                ) {
                    Text(
                        text = statusText.orEmpty(),
                        color = scheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }

            // 标签总览：覆盖整屏，标题栏自己让开状态栏与挖孔。
            if (overviewVisible) {
                OverviewPanel(topInset = topInset, barTick = bar)
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun RowScope.ToolSlot(content: @Composable () -> Unit) {
        Box(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun ToolIcon(
        iconRes: Int,
        label: String,
        tint: Color,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = label,
                tint = tint.copy(alpha = if (enabled) 1f else 0.35f),
            )
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    @Suppress("FunctionName")
    private fun OverviewPanel(
        topInset: androidx.compose.ui.unit.Dp,
        barTick: Int,
    ) {
        val scheme = MaterialTheme.colorScheme
        val scroll = rememberScrollState()
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color(0x99000000))
                    // 总览空白处也要拦住点击，不能穿透到下层页面或底栏；卡片和滚动仍由子项处理。
                    .pointerInput(Unit) { detectTapGestures { } },
        ) {
            Column(
                modifier = Modifier.fillMaxSize().background(scheme.surface),
            ) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, top = topInset + 14.dp, end = 10.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "标签页",
                        color = scheme.onSurface,
                        fontSize = 18.sp,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { hideOverview() }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close_lucide),
                            contentDescription = "关闭标签总览",
                            tint = scheme.onSurface,
                        )
                    }
                }
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(scroll)
                            .padding(horizontal = 12.dp),
                ) {
                    // 读一下版本号：预览标签转常驻、切换选中后卡片要跟着刷新。
                    // barTick 只增不减（从 0 起），直接以它为 remember 键即可订阅，
                    // 不必再写恒真的 if (barTick >= 0)（OCR low）。
                    val tabList =
                        remember(barTick) {
                            tabs.toList()
                        }
                    tabList.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            pair.forEach { entry ->
                                TabCard(entry, Modifier.weight(1f))
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(scheme.primary)
                                .clickable {
                                    hideOverview()
                                    showNewTabSheet()
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_add),
                            contentDescription = "新建标签页",
                            tint = scheme.onPrimary,
                        )
                    }
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionName")
    private fun TabCard(
        entry: OpenTab,
        modifier: Modifier = Modifier,
    ) {
        val scheme = MaterialTheme.colorScheme
        val selected = entry.data.id == activeId
        val detail = entry.page.subtitle()
        Surface(
            modifier =
                modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable {
                        selectTab(entry.data.id)
                        hideOverview()
                    },
            shape = RoundedCornerShape(16.dp),
            color = scheme.surfaceContainerLow,
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 14.dp, top = 12.dp, end = 10.dp, bottom = 14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = painterResource(iconFor(entry.data.kind)),
                        contentDescription = null,
                        tint = if (selected) scheme.primary else scheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = WorkspaceTabs.labelOf(entry.data),
                        color = if (selected) scheme.primary else scheme.onSurface,
                        fontSize = 15.sp,
                        fontStyle = if (entry.data.preview) FontStyle.Italic else FontStyle.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier =
                            Modifier
                                .size(48.dp)
                                .clickable { closeTab(entry.data.id) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close_lucide),
                            contentDescription = "关闭标签",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = if (detail.isNullOrEmpty()) entry.page.title else detail,
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 2,
                    minLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun showStatus(text: String) {
        if (isFinishing || isDestroyed) return
        statusText = text
    }

    private fun hideStatus() {
        if (isFinishing || isDestroyed) return
        statusText = null
    }

    private fun toast(text: String) {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
}
