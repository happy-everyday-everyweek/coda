package com.coda.mobileui.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

enum class ImportSessionOutcome { CREATED, FAILED_NOT_SENT, OUTCOME_UNKNOWN }

/** 一批导入共用；取消与领取写许可互斥，不等待管道 IO。 */
class ImportCancelToken {
    @Volatile
    private var cancelled = false
    val isCancelled: Boolean get() = cancelled
    private val waiters = mutableSetOf<CountDownLatch>()

    fun cancel() {
        synchronized(waiters) {
            cancelled = true
            waiters.forEach { it.countDown() }
            waiters.clear()
        }
    }

    /** 仅由写线程在 startLock 内调用；锁内只复核截止时间并标记已尝试。 */
    internal fun tryClaim(claim: () -> Boolean): Boolean = synchronized(waiters) { !cancelled && claim() }

    internal fun attach(latch: CountDownLatch) {
        synchronized(waiters) {
            if (isCancelled) latch.countDown() else waiters.add(latch)
        }
    }

    internal fun detach(latch: CountDownLatch) {
        synchronized(waiters) { waiters.remove(latch) }
    }
}

/**
 * 会话与消息状态控制器：把协议能力封装成 UI 可直接调用的一组操作。
 * 所有回调都会切到主线程。
 */
class ZController private constructor(
    private val app: Context,
) {
    interface Listener {
        /** 任意状态变化（会话列表/消息/设置），UI 重新渲染。 */
        fun onStateChanged() {}

        /** 流式文本增量（用于局部渲染）。 */
        fun onDelta(
            assistantMessageId: String,
            text: String,
        ) {}

        /** 流式思考增量（用于局部渲染）。 */
        fun onReasoningDelta(
            assistantMessageId: String,
            text: String,
        ) {}

        /** 轻提示（错误/状态）。 */
        fun onNotice(text: String) {}

        /** 权限请求需要 UI 决策。 */
        fun onPermissionRequest(
            requestId: Any,
            params: JSONObject,
        ) {}

        /** 为需要区分 Coding Agent 会话的监听器提供审批上下文。 */
        fun onSessionPermissionRequest(
            sessionId: String,
            requestId: Any,
            params: JSONObject,
        ) {
            onPermissionRequest(requestId, params)
        }

        /** 任意会话的回合结束，不限于当前打开的会话。 */
        fun onSessionTurnFinished(
            sessionId: String,
            status: String,
        ) {}

        /** 用户提问需要 UI 决策。 */
        fun onUserInputRequest(
            requestId: Any,
            params: JSONObject,
        ) {}

        /** 会话已打开。 */
        fun onSessionOpened(sessionId: String) {}
    }

    /**
     * 工作流进度回调的独立接口。
     *
     * 进度事件来得又密又轻，如果都走 [Listener.onStateChanged] 会把整个聊天页重建一遍
     * （还会打断滚动）；需要实时刷新的组件单独注册，只重画自己那一块。
     */
    fun interface WorkflowWatcher {
        fun onWorkflowProgress(runId: String)
    }

    val runtime = CoreRuntime(app)

    /**
     * 会话列表：主线程会增删条目、并用 copy 替换条目（条目本身不可变，OCR #948）；
     * 而 [sessionSnapshot] 供后台（Personal Agent 规划）遍历，用写时复制容器让两边
     * 各自看到一致视图，不会抛 ConcurrentModificationException。引用跨线程可见仍靠 @Volatile。
     *
     * 写序约定：所有对本列表的增删/替换都只在主线程执行（applySnapshot /
     * handleSessionEvent 由 post 派发，restoreFromCache / refreshSessions 也在自己的
     * post 里整体赋值）。CopyOnWriteArrayList 只保证单次操作原子，不保证「先
     * indexOfFirst 后按下标 set」这一串的原子性；因此下标替换只能在上面的单写者
     * 前提成立时使用，若将来加入后台直写路径，必须换成按 id 定位后整表替换。
     */
    @Volatile
    var sessions: MutableList<ZSessionInfo> = CopyOnWriteArrayList()
        private set
    var currentSessionId: String? = null
        private set

    // 改绑确认是目录的权威来源，不依赖下一页列表一定存在。只在主线程读写，列表确认后释放。
    private val pendingBindings = mutableMapOf<String, String>()
    private val rebinding = mutableSetOf<String>()

    @Volatile
    private var bindingVersion = 0L

    internal fun sessionWorkspace(id: String): String? = pendingBindings[id] ?: sessions.firstOrNull { it.id == id }?.workspacePath

    /** 会话切换代际：旧会话的迟到回调据此丢弃，避免把界面切回上一个会话。 */
    private val switchGuard = SessionSwitchGuard()

    @Volatile
    var messages: MutableList<ZMessage> = mutableListOf()

    /**
     * 当前展示的内容来自本地缓存、而不是内核。
     *
     * 内核没起来时靠它把界面切成只读：能翻看上次的会话与消息，但不允许发送、
     * 不允许新建会话，也不允许改模型——那些动作都要经过内核，发出去只会失败。
     */
    @Volatile
    var cacheOnly: Boolean = false
        private set

    @Volatile
    var running: Boolean = false
        private set
    var mode: String = "build"
        private set
    var thoughtLevels: List<ZModelLevel> = emptyList()
        private set
    var currentThoughtLevel: String? = null
        private set
    var modelOptions: List<ZModelOption> = emptyList()
        private set
    var currentModel: Triple<String, String, String?>? = null
        private set
    var slashCommands: List<ZSlashCommand> = emptyList()
        private set

    /** 当前会话待办列表（随会话快照同步）。 */
    var todos: List<ZParse.ZTodo> = emptyList()
        private set

    /** 当前会话的子代理（session/subagents：运行中 + 已结束一页）。 */
    var subagents: List<ZSubagent> = emptyList()
        private set

    /** 当前工作区的动态工作流运行摘要（workflows/runs）。 */
    var workflowRuns: List<ZWorkflowRun> = emptyList()
        private set

    /**
     * 工作流子智能体（actor）→ 它自己的子会话 id。
     *
     * 来源是父会话的 dynamic_workflow_run_progress 事件：`actor-created`/`node-dispatched`
     * 上带 actorSessionId（内核铸成 sess_dwf-<runId>-<site@ordinal>）。键用
     * [ZWorkflowKit.actorKey]，即 runId + 地址，避免两个 run 的同名 actor 相撞。
     *
     * 与其它按会话/调用维度的缓存一样加 LRU 上限（#468）：只写不淘汰会随 run 数无限增长。
     */
    private val actorSessions = lru<String, String>(CALL_CACHE_LIMIT)

    /** 每个 run 最近一条进度事件（折叠卡靠它显示"正在做什么"，不必等工具结果）。 */
    private val workflowLive = lru<String, ZWorkflowLive>(WORKFLOW_CACHE_LIMIT)

    /** 关心工作流进度的轻量订阅者（打开中的半屏），与主聊天页的整页重渲染分开。 */
    private val workflowWatchers = CopyOnWriteArrayList<WorkflowWatcher>()

    fun addWorkflowWatcher(w: WorkflowWatcher) {
        if (!workflowWatchers.contains(w)) workflowWatchers += w
    }

    fun removeWorkflowWatcher(w: WorkflowWatcher) {
        workflowWatchers -= w
    }

    /**
     * 按会话/调用维度的缓存上限（#468）。
     *
     * 这些集合原先只有写入路径，长时间运行后内存随会话数与工具调用数线性上升，
     * 会话早已关闭也不释放。改成 accessOrder 的 LRU，超限自动淘汰最久未用的条目。
     */

    private fun <K, V> lru(limit: Int): MutableMap<K, V> =
        java.util.Collections.synchronizedMap(
            object : LinkedHashMap<K, V>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > limit
            },
        )

    /** 子会话消息缓存（子代理半屏的整页会话视图用）；LRU + 线程安全（#468）。 */
    private val childMessages = lru<String, List<ZMessage>>(CHILD_CACHE_LIMIT)

    /** 子会话消息读取失败过的会话 id（避免把「读失败」当成「确实为空」）。 */
    private val childMessageFailures =
        java.util.Collections.newSetFromMap(lru<String, Boolean>(CHILD_CACHE_LIMIT))

    /** 正在读取中的子会话 id；调用方线程与主线程都会碰，必须线程安全（#468）。 */
    private val childLoading =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** 被合并掉的读取回调：在途请求完成时一并通知，否则调用方永远停在「加载中」（#468）。 */
    private val childWaiters =
        java.util.concurrent.ConcurrentHashMap<String, MutableList<(List<ZMessage>?) -> Unit>>()

    /** 每次子会话读取的世代号：迟到的 settle 不能清掉新一代在途读取的标记（OCR #854）。 */
    private val childLoadSeq =
        java.util.concurrent.atomic
            .AtomicLong()

    /** 子会话 id → 当前在途读取的世代号（与 [childLoading] 同域，受它那把锁保护）。 */
    private val childLoadTokens = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 父 Agent 工具调用 id → 子会话 id（由流式事件的 parentToolUseId 解析而来）。 */
    private val parentCallToChild = lru<String, String>(CALL_CACHE_LIMIT)

    /** 子工具调用 id → 父 Agent 工具调用 id。 */
    private val toolCallToParentCall = lru<String, String>(CALL_CACHE_LIMIT)

    /**
     * v1 的 session/subscribe 永久 pin resident，没有 unsubscribe。session/read 同样设置
     * desktop-continuous（内核由 deliveryKind 投递事件），但不设 legacyStreamSubscribed。
     * 因而只有 UI 需要的临时状态属于这个 owner；任务、审批、Bot 的生命周期由内核管理。
     * 所有 owner 操作都在 CoreRuntime 回调所在的主线程执行。
     */
    private class SubscriptionLease(
        val sessionId: String,
        val token: Long,
        val generation: Long,
    ) {
        var scheduled: Runnable? = null
        var refreshing = false
        var refreshAgain = false
        var sequence = 0L
        var rosterSequence = 0L
        var reboundWorkspace: String? = null
        var workspace: String? = null
        val live = linkedMapOf<String, ZMessage>()
        val stream = StreamProjection()
        var malformedTurn = -1L
        var ready = false
        var eventSeq = -1L
        var turnVersion = 0L
        var pending: EventBuffer? = EventBuffer()
    }

    /** 快照用 runtime.eventSeq，通知用 seq；同一 resident 内二者共用一个水位。 */
    private class EventBuffer(
        var highWater: Long = -1L,
        var gap: Boolean = false,
    ) {
        val events = mutableListOf<JSONObject>()
        var turn: JSONObject? = null

        fun add(event: JSONObject) {
            val seq = event.optLong("seq", -1L)
            if (seq >= 0) {
                if (seq <= highWater) return
                highWater = seq
            }
            when (event.optString("type")) {
                "turn.started", "turn.completed", "turn.failed" -> turn = event
            }
            if (gap) return
            val delta = event.optJSONObject("payload")?.optString("delta").orEmpty()
            if (events.size < 128 && delta.length <= 8192) {
                events += event
            } else {
                // 不能重播残缺前缀。单独保留最后一次回合变化，直到带状态快照对账。
                events.clear()
                gap = true
            }
        }
    }

    /** 从 A 切往 B/C 时不复活 A 的请求和定时器，只记 A 的水位和回合边界。 */
    private class InterruptedSession(
        owner: SubscriptionLease,
    ) {
        val sessionId = owner.sessionId
        val generation = owner.generation
        val missed = EventBuffer(owner.eventSeq, gap = true)

        init {
            // 切走时原会话也可能正在解析终态快照。
            owner.pending?.let {
                missed.turn = it.turn
                missed.highWater = maxOf(missed.highWater, it.highWater)
            }
        }
    }

    private var interruptedSession: InterruptedSession? = null

    @Volatile
    private var subscriptionLease: SubscriptionLease? = null

    private fun owns(owner: SubscriptionLease): Boolean =
        owner.generation == runtime.generation && subscriptionLease === owner && switchGuard.accepts(owner.token, owner.sessionId)

    private fun liveOwner(sid: String?): SubscriptionLease? =
        subscriptionLease?.takeIf { !cacheOnly && it.ready && it.sessionId == sid && sid == currentSessionId && owns(it) }

    internal val hasLiveOwner: Boolean get() = liveOwner(currentSessionId) != null

    /** 仅供主线程按当前租约读取；Activity 重建不重订阅、不二次投递增量。 */
    internal val liveStream: StreamProjection? get() = liveOwner(currentSessionId)?.stream

    private class AttachmentFlight {
        val waiters = mutableListOf<(Boolean, ByteArray?) -> Unit>()
        lateinit var handle: AttachmentReader.ReadHandle
        lateinit var timeout: Runnable
    }

    /** 主线程持有的图片预览单飞表。解码/拼接在后台，完成后按 flight 身份发布。 */
    private val attachmentFlights = HashMap<Pair<String, String>, AttachmentFlight>()
    private var attachmentCache = AttachmentByteCache(IMAGE_CACHE_BYTES)
    private val previewSlots = Semaphore(2)
    private val previewDecoder = Mutex()

    @Volatile
    private var previewEpoch = 0L

    private val listeners = CopyOnWriteArrayList<Listener>()

    /** 待应答的权限请求参数（requestId → requestPermission 的原始 params），只保留最近 10 条。 */
    private val pendingPermissionParams = java.util.Collections.synchronizedMap(linkedMapOf<String, JSONObject>())

    /**
     * 记下权限请求的原始参数，并维持「只留最近 10 条」的上限。
     *
     * 抽成一处（OCR low #827）：replayDeferredInteractions 原来直接往表里塞，
     * 绕过到达路径的淘汰，重放同样多时上限就不再成立。
     */
    private fun rememberPermissionParams(
        id: String,
        params: JSONObject,
    ) {
        synchronized(pendingPermissionParams) {
            pendingPermissionParams[id] = params
            while (pendingPermissionParams.size > 10) {
                val oldest = pendingPermissionParams.keys.firstOrNull() ?: break
                pendingPermissionParams.remove(oldest)
            }
        }
    }

    /**
     * 会话 id → 模式。
     *
     * 审批回调在读取线程执行，直接遍历 [sessions] 会撞上主线程的增删改；
     * 这里单独维护一份线程安全的副本，只用于「这条请求该不该自动放行」。
     */
    private val sessionModes = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("zcode_bridge", Context.MODE_PRIVATE)

    /** 状态标记的跨线程可见性靠 @Volatile，check-then-set 的原子性靠这把锁。 */
    private val stateLock = Any()

    @Volatile
    private var startedGeneration = -1L

    /** 连续意外退出计数（稳定运行超 2 分钟后重置）。 */
    @Volatile
    private var exitCount = 0

    /** 最近一次启动成功的时刻。 */
    @Volatile
    private var lastStartAt = 0L

    /** 已安排自动重启的退出代际。旧代任务不得阻止新一轮恢复。 */
    private var autoRestartGeneration = -1L

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners += l
        // UI 刚 attach（内核先起、Activity 旋转重建）时到达的请求原本被直接 deny，
        // 用户根本没看到提示。这里把窗口期暂存的请求回放给新监听者（#464）。
        replayDeferredInteractions()
    }

    /**
     * 无监听者时暂存的确认请求。
     *
     * 内核在等应答，不能直接替用户拒绝；也不能无限期挂着，超过 [DEFERRED_TIMEOUT_MS]
     * 仍无人接管才按拒绝收尾，并落日志说明是超时而非用户选择。
     */
    private class DeferredInteraction(
        val requestId: Any,
        val method: String,
        val params: JSONObject,
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val deferredInteractions = java.util.Collections.synchronizedList(mutableListOf<DeferredInteraction>())

    private fun deferInteraction(
        requestId: Any,
        method: String,
        params: JSONObject,
    ) {
        val evicted = mutableListOf<DeferredInteraction>()
        synchronized(deferredInteractions) {
            deferredInteractions.add(DeferredInteraction(requestId, method, params))
            // 上限与权限参数缓存同量级：窗口期通常只有几百毫秒，堆积说明 UI 起不来。
            while (deferredInteractions.size > 10) {
                evicted.add(deferredInteractions.removeAt(0))
            }
        }
        // 拒绝要写帧、落日志，不能拿着 deferredInteractions 的锁做：慢写会卡住主线程，
        // 也让 replay/expire 无法推进（与 expireDeferredInteractions 同一姿态）。
        for (oldest in evicted) declineDeferred(oldest, "等待界面接管超时（队列溢出）")
        runtime.log("[interaction] 暂无监听者，挂起 $method request=$requestId")
        main.postDelayed({ expireDeferredInteractions() }, DEFERRED_TIMEOUT_MS)
    }

    private fun expireDeferredInteractions() {
        val now = System.currentTimeMillis()
        val expired = mutableListOf<DeferredInteraction>()
        synchronized(deferredInteractions) {
            val it = deferredInteractions.iterator()
            while (it.hasNext()) {
                val d = it.next()
                if (now - d.createdAt >= DEFERRED_TIMEOUT_MS) {
                    expired.add(d)
                    it.remove()
                }
            }
        }
        for (d in expired) declineDeferred(d, "等待界面接管超时")
    }

    private fun declineDeferred(
        d: DeferredInteraction,
        reason: String,
    ) {
        runtime.log("[interaction] $reason，按拒绝收尾 request=${d.requestId}")
        val resp =
            if (d.method == "interaction/requestUserInput") {
                JSONObject().put("action", "decline")
            } else {
                findDenyResponse(d.params) ?: JSONObject().put("decision", "deny")
            }
        runCatching { runtime.respond(d.requestId, resp) }
    }

    private fun replayDeferredInteractions() {
        val pending =
            synchronized(deferredInteractions) {
                val copy = deferredInteractions.toList()
                deferredInteractions.clear()
                copy
            }
        for (d in pending) {
            if (!runtime.isReversePending(d.requestId)) continue
            if (d.method == "interaction/requestUserInput") {
                notif { onUserInputRequest(d.requestId, d.params) }
            } else {
                rememberPermissionParams(d.requestId.toString(), d.params)
                val sid = d.params.optString("sessionId")
                notif { onSessionPermissionRequest(sid, d.requestId, d.params) }
            }
        }
    }

    fun removeListener(l: Listener) {
        listeners -= l
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun notif(block: Listener.() -> Unit) {
        post { for (l in listeners) l.block() }
    }

    // ---------------------------------------------------------------- 启动

    fun ensureStarted(cb: (Boolean, String) -> Unit) {
        // 只有 CoreRuntime 持有启动等待者。控制器再合并一次会把重启后的请求并入已取消的一代。
        runtime.events = runtimeEvents()
        runtime.start { ok, msg ->
            val generation = runtime.generation
            post {
                val ready = ok && generation == runtime.generation && runtime.isRunning
                val initialize = ready && startedGeneration != generation
                if (initialize) {
                    startedGeneration = generation
                    lastStartAt = System.currentTimeMillis()
                }
                cb(ready, if (ok && !ready) "核心已停止" else msg)
                if (initialize && generation == runtime.generation) {
                    // 缓存转在线的完整读取已带全量模型，不再竞争恢复同一冷会话。
                    refreshSessions { ok2 -> if (ok2 && !cacheOnly) refreshModelOptions() }
                    AutomationScheduler.start(this)
                }
            }
        }
    }

    fun restartCore(cb: (Boolean, String) -> Unit) {
        runtime.stopCore()
        running = false
        exitCount = 0
        switchGuard.begin(null)
        releaseSubscriptionOwner()
        // 启动线程按实际的子进程退出与装配门排队，不再猜测停止需要多少毫秒。
        ensureStarted { ok, msg ->
            if (ok) {
                currentSessionId?.let { openSession(it, null) }
                refreshModelOptions()
            }
            cb(ok, msg)
        }
    }

    private fun runtimeEvents(): CoreRuntime.Events =
        object : CoreRuntime.Events {
            override fun onNotification(
                method: String,
                params: JSONObject,
            ) {
                when (method) {
                    "session/event" -> {
                        handleSessionEvent(params)
                    }

                    "state.updated" -> {
                        handleStateUpdated(params)
                    }

                    else -> {
                    }
                }
            }

            override fun onExit(code: Int) {
                running = false
                switchGuard.begin(null)
                childLoading.clear()
                childLoadTokens.clear()
                // 在途读取不会再有回调（或回调已作废），必须把合并等待者以失败收尾，
                // 否则界面永久停在「加载中」。
                for (id in childWaiters.keys.toList()) {
                    val waiters = childWaiters.remove(id) ?: continue
                    val copy = synchronized(waiters) { waiters.toList() }
                    for (w in copy) runCatching { w(null) }
                }
                releaseSubscriptionOwner()
                val now = System.currentTimeMillis()
                val ranFor = if (lastStartAt > 0L) now - lastStartAt else -1L
                // 自增与重置放在同一把锁里：两个退出回调同时进来时不能各加一次。
                val attempt =
                    synchronized(stateLock) {
                        if (ranFor > 120_000L) exitCount = 0
                        exitCount += 1
                        exitCount
                    }
                val reason = CoreRuntime.describeExit(code)
                runtime.log("[core] 退出：$reason，本次运行 ${ranFor}ms，连续第 $attempt 次")
                // 刚拉起就被信号带走的进程，重启只会把同样的退出再演一遍，几秒里刷出十几次相同记录，
                // 真正的原因反被淹没。第二次起不再自动重启，把原因留在提示与日志里。
                val hopeless = ranFor >= 0L && ranFor <= 10_000L && code > 128 && attempt >= 2
                val exitGeneration = runtime.generation
                if (attempt <= 5 && autoRestartGeneration != exitGeneration && !hopeless) {
                    autoRestartGeneration = exitGeneration
                    notif { onNotice("核心进程意外退出：$reason，正在自动重启…") }
                    main.postDelayed({
                        if (exitGeneration != runtime.generation) return@postDelayed
                        ensureStarted { ok, msg ->
                            if (ok) {
                                notif { onNotice("核心已自动重启") }
                                currentSessionId?.let { openSession(it, null) }
                            } else {
                                notif { onNotice("自动重启失败：$msg") }
                            }
                        }
                    }, 1200)
                } else if (hopeless) {
                    notif { onNotice("核心进程启动即退出：$reason，已停止自动重启，原因见运行日志") }
                } else {
                    notif { onNotice("核心进程已退出，$reason") }
                }
                notif { onStateChanged() }
            }

            override fun onInteractiveReverse(
                requestId: Any,
                method: String,
                params: JSONObject,
            ): Boolean =
                when (method) {
                    "interaction/requestPermission" -> {
                        // 审批必须按发起请求的会话判定，不能用界面上可见会话的 mode：
                        // 后台自动化或其它会话发来的请求，会被可见会话的 yolo 顺带放行。
                        val reqSid = params.optString("sessionId")
                        val reqMode = requesterMode(reqSid)
                        runtime.log(
                            "[perm] requestPermission tool=${params.optString("toolName")} " +
                                "session=$reqSid mode=$reqMode visible=$mode",
                        )
                        if (reqMode == "yolo") {
                            // 全权模式：自动放行（优先使用选项里的允许应答）
                            val resp = findAllowResponse(params) ?: JSONObject().put("decision", "allow")
                            runtime.respond(requestId, resp)
                            true
                        } else if (listeners.isNotEmpty()) {
                            // 上限/淘汰策略只在 rememberPermissionParams 一处维护（OCR #827）。
                            rememberPermissionParams(requestId.toString(), params)
                            val sessionId = params.optString("sessionId")
                            notif { onSessionPermissionRequest(sessionId, requestId, params) }
                            true
                        } else {
                            // 没有监听者不等于用户拒绝：内核刚起或 Activity 正在重建时
                            // 请求会落在这个窗口期，直接 deny 会让用户从未看到提示（#464）。
                            deferInteraction(requestId, "interaction/requestPermission", params)
                            true
                        }
                    }

                    "interaction/requestUserInput" -> {
                        if (listeners.isNotEmpty()) {
                            notif { onUserInputRequest(requestId, params) }
                            true
                        } else {
                            // 同上：挂起等 UI 接管，超时才按 decline 收尾（#464）。
                            deferInteraction(requestId, "interaction/requestUserInput", params)
                            true
                        }
                    }

                    else -> {
                        if (AutomationHost.handleReverse(runtime, this@ZController, requestId, method, params)) {
                            true
                        } else if (BrowserControl.handleReverse(runtime, requestId, method, params)) {
                            true
                        } else {
                            false
                        }
                    }
                }
        }

    /** 供调度器等内部组件访问应用上下文。 */
    fun appContext(): Context = app

    private fun findAllowResponse(params: JSONObject): JSONObject? {
        val opts = params.optJSONArray("options") ?: return null
        for (i in 0 until opts.length()) {
            val o = opts.optJSONObject(i) ?: continue
            val kind = o.optString("kind")
            if (kind.contains("allow")) {
                o.optJSONObject("response")?.let { return it }
            }
        }
        return null
    }

    /**
     * 请求所属会话的模式。
     *
     * 只有能确定归属时才返回模式；找不到会话就返回空串，让调用方进入需要用户确认的分支。
     * 不能退回可见会话的 mode —— 那正是跨会话误放行的来源。
     */
    private fun requesterMode(sessionId: String): String {
        // 无归属请求不能借可见会话的 yolo 放行（OCR #819）：旧内核/子代理
        // 载荷可能不带 sessionId，返回空串让它走用户确认分支。
        if (sessionId.isEmpty()) return ""
        if (sessionId == currentSessionId) return mode
        return sessionModes[sessionId].orEmpty()
    }

    private fun findDenyResponse(params: JSONObject): JSONObject? {
        val opts = params.optJSONArray("options") ?: return null
        for (i in 0 until opts.length()) {
            val o = opts.optJSONObject(i) ?: continue
            val kind = o.optString("kind")
            if (kind.contains("deny") || kind.contains("reject")) {
                o.optJSONObject("response")?.let { return it }
            }
        }
        return null
    }

    // ---------------------------------------------------------------- 状态应用

    private fun applySnapshot(
        rawRoot: JSONObject,
        history: MutableList<ZMessage>? = null,
    ) {
        // 有的响应是 { snapshot: {...} }，有的直接是快照本体（或只带变更字段的增量），
        // 统一在这里解包，调用方不必各自记得先取 snapshot 再传进来。
        val root = rawRoot.optJSONObject("snapshot") ?: rawRoot
        val session = root.optJSONObject("session")
        val parsedSid = ZParse.parseSessionIdFromSnapshot(root)
        // 迟到/别会话快照只更新列表信息（OCR #819）：setMode 等
        // 响应可能带着旧会话 id 回来，无条件切 currentSessionId/mode/messages
        // 会把用户刚切到的会话顶掉。
        val foreign = parsedSid != null && currentSessionId != null && parsedSid != currentSessionId
        if (foreign) {
            val title = ZParse.parseTitleFromSnapshot(root)
            val m = ZParse.parseModeFromSnapshot(root)
            val foreignIdx = sessions.indexOfFirst { it.id == parsedSid }
            if (foreignIdx >= 0) {
                val info = sessions[foreignIdx]
                sessions[foreignIdx] =
                    info.copy(
                        title = title ?: info.title,
                        mode = if (m.isNotEmpty()) m else info.mode,
                        updatedAt = System.currentTimeMillis(),
                    )
            }
            if (m.isNotEmpty()) sessionModes[parsedSid] = m
            notif { onStateChanged() }
            return
        }
        val sid = parsedSid ?: currentSessionId
        if (sid != null) {
            currentSessionId = sid
            // 缺失字段不能当空值：只切换模式或模型的响应不带 title/status，
            // 无条件赋值会把会话标题抹成空串，还会把 running 误判为 false。
            // 显式 null 与「没有这个键」同样处理：内核序列化时会用 null 表示该字段不参与本次更新。
            // null=本次快照没有标题，跳过更新；判定收口在 ZParse.parseTitleFromSnapshot。
            val title = ZParse.parseTitleFromSnapshot(root)
            // 模型/模式确认也附带旧状态，不能把已收到终态的回合重新置为 running。
            val seq = root.eventSeq()
            val staleStatus = seq >= 0 && seq < (liveOwner(sid)?.eventSeq ?: -1L)
            val status =
                if (!staleStatus && session != null && session.has("status") &&
                    !session.isNull("status")
                ) {
                    ZParse.parseStatusFromSnapshot(root)
                } else {
                    ""
                }
            val m = ZParse.parseModeFromSnapshot(root)
            // 读盘和解析可能跨过改绑；即使新列表已确认，旧租约携带的快照仍不能反写旧根。
            val owner = subscriptionLease?.takeIf { it.sessionId == sid }
            val idx = sessions.indexOfFirst { it.id == sid }
            val workspace =
                pendingBindings[sid] ?: owner?.reboundWorkspace
                    ?: (session?.optJSONObject("workspace")?.opt("workspacePath") as? String)?.takeIf(String::isNotBlank)
                    ?: sessions.getOrNull(idx)?.workspacePath?.takeIf(String::isNotBlank)
                    ?: owner?.workspace
            owner?.workspace = workspace
            // 列表项不可变（OCR #948）：更新时用 copy 整体替换，读方在写时复制
            // 容器里拿到的旧快照不会被原地改掉。
            if (idx < 0) {
                sessions.add(0, ZSessionInfo(sid, title ?: "", status, m, System.currentTimeMillis(), workspace, null))
            } else {
                val info = sessions[idx]
                sessions[idx] =
                    info.copy(
                        title = title ?: info.title,
                        status = if (status.isNotEmpty()) status else info.status,
                        mode = if (m.isNotEmpty()) m else info.mode,
                        workspacePath = workspace,
                        updatedAt = System.currentTimeMillis(),
                    )
            }
            if (m.isNotEmpty()) {
                mode = m
                sessionModes[sid] = m
            }
            if (status.isNotEmpty()) running = (status == "running" || status == "waiting")
        }
        // 设置类 ACK 只更新设置，不能用随附的旧历史覆盖更新过的流式消息。
        if (history != null) {
            // 只有同代、已应用的运行中快照可续接。终态历史替换占位和缓冲，不能变成下一轮前缀。
            liveOwner(sid)?.let { owner ->
                owner.live.clear()
                if (running) owner.stream.reset(history, root.eventSeq()) else owner.stream.reset()
            }
            messages = history
            if (!cacheOnly && sid != null) SessionCache.saveMessages(app, sid, history)
        }
        val mo = ZParse.parseModelOptions(root)
        // 快照里的 model.available 只含当前模型（内核省流），不能拿它覆盖清单：
        // 覆盖后面板就只剩一个可选，而且会让「列表为空才拉全量」的判断永久失效。
        // 只在还没有任何清单时用它兜底。
        if (mo.isNotEmpty() && modelOptions.isEmpty()) modelOptions = mo
        val tl = ZParse.parseThoughtLevels(root)
        if (tl.isNotEmpty()) thoughtLevels = tl
        ZParse.parseCurrentThoughtLevel(root)?.let { currentThoughtLevel = it }
        ZParse.parseCurrentSelection(root)?.let { currentModel = it }
        val sc = ZParse.parseSlashCommands(root)
        if (sc.isNotEmpty()) slashCommands = sc
        todos = ZParse.parseTodos(root)
        notif { onStateChanged() }
    }

    /**
     * 创建或导入会话的快照（#816）：只插列表，不切当前会话。
     *
     * applySnapshot 会设置 currentSessionId/mode/running、替换 messages、
     * 写 SessionCache——导入路径一样都不该做。这里只取 id/title/status/mode
     * 建一条 ZSessionInfo 插到列表头，再通知刷新；消息缓存等用户真正打开
     * 该会话时由 openSession 落。
     */
    private fun addSessionToList(
        rawRoot: JSONObject,
        workspacePath: String,
    ) {
        val root = rawRoot.optJSONObject("snapshot") ?: rawRoot
        val sid = ZParse.parseSessionIdFromSnapshot(root) ?: return
        // create/subscribe 的快照可能都不带 workspace，直接记下本次 create 实际使用的目录。
        val index = sessions.indexOfFirst { it.id == sid }
        if (index >= 0) {
            val existing = sessions[index]
            if (sid != currentSessionId && existing.workspacePath.isNullOrBlank()) {
                sessions[index] = existing.copy(workspacePath = workspacePath)
                notif { onStateChanged() }
            }
            return
        }
        val session = root.optJSONObject("session")
        val title = ZParse.parseTitleFromSnapshot(root) ?: ""
        val status =
            if (session != null && session.has("status") && !session.isNull("status")) {
                ZParse.parseStatusFromSnapshot(root)
            } else {
                ""
            }
        val m = ZParse.parseModeFromSnapshot(root)
        sessions.add(0, ZSessionInfo(sid, title, status, m, System.currentTimeMillis(), workspacePath, null))
        notif { onStateChanged() }
    }

    private fun handleStateUpdated(params: JSONObject) {
        val patch = params.optJSONObject("patch") ?: return
        val rawSid = params.optString("sessionId")
        val stateSid = rawSid.ifEmpty { currentSessionId.orEmpty() }
        // 别的会话的 patch 不能改可见状态（与 #461/#819 同一类问题）：
        // 后台/自动化会话 running→idle 会把聊天页的 running 翻成 false，
        // 它的 mode/模型切换也会顶掉当前可见选择。外来会话只记 sessionModes，
        // 供审批按归属判定 mode。
        val foreign = rawSid.isNotEmpty() && liveOwner(rawSid) == null
        val st = patch.optString("status")
        if (st.isNotEmpty() && !foreign) running = (st == "running" || st == "waiting")
        patch
            .optJSONObject("mode")
            ?.optString("current")
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                if (!foreign) mode = it
                if (stateSid.isNotEmpty()) sessionModes[stateSid] = it
            }
        if (foreign) return
        patch.optJSONObject("model")?.let { mo ->
            val root = JSONObject().put("settings", JSONObject().put("model", mo))
            val list = ZParse.parseModelOptions(root)
            // 同上：状态 patch 也只带当前模型，不能覆盖全量清单。
            if (list.isNotEmpty() && modelOptions.isEmpty()) modelOptions = list
            mo.optJSONObject("current")?.let { cur ->
                val p = cur.optString("providerId")
                val m = cur.optString("modelId")
                if (p.isNotEmpty() && m.isNotEmpty()) {
                    currentModel = Triple(p, m, cur.optJSONObject("options")?.optString("reasoningLevel"))
                }
            }
        }
        patch.optJSONObject("thoughtLevel")?.let { tl ->
            val root = JSONObject().put("settings", JSONObject().put("thoughtLevel", tl))
            val list = ZParse.parseThoughtLevels(root)
            if (list.isNotEmpty()) thoughtLevels = list
            ZParse.parseCurrentThoughtLevel(root)?.let { currentThoughtLevel = it }
        }
        notif { onStateChanged() }
    }

    private fun releaseSubscriptionOwner(owner: SubscriptionLease? = subscriptionLease) {
        // 空白草稿也可能有默认工作区的摘要，不得带到下一个订阅。
        if (owner == null) {
            resetImagePreviews()
            return clearWorkflowRequest()
        }
        owner.scheduled?.let(main::removeCallbacks)
        owner.pending = null
        owner.live.clear()
        owner.stream.reset()
        if (subscriptionLease !== owner) return
        subscriptionLease = null
        clearWorkflowRequest()
        resetImagePreviews()
    }

    private fun resetImagePreviews() {
        // 重新订阅可能复用 sid、runtime.generation 甚至 switch token；缓存也必须跟着租约换代。
        previewEpoch++
        attachmentCache = AttachmentByteCache(IMAGE_CACHE_BYTES)
        val flights = attachmentFlights.values.toList()
        attachmentFlights.clear()
        for (flight in flights) {
            main.removeCallbacks(flight.timeout)
            flight.handle.cancel()
            flight.waiters.forEach { cb -> runCatching { cb(false, null) } }
            flight.waiters.clear()
        }
    }

    private fun handleSessionEvent(
        params: JSONObject,
        replay: Boolean = false,
    ) {
        val sid = params.optString("sessionId")
        val type = params.optString("type")
        val payload = params.optJSONObject("payload") ?: JSONObject()
        val seq = params.optLong("seq", -1L)
        val owner = subscriptionLease?.takeIf { owns(it) && (sid.isEmpty() || sid == it.sessionId) }
        if (seq >= 0 && owner != null && seq <= owner.eventSeq) return
        if (!replay) {
            val missed = interruptedSession?.takeIf { it.generation == runtime.generation && sid == it.sessionId }?.missed
            val buffer = owner?.pending ?: missed
            if (seq >= 0 && buffer != null && seq <= buffer.highWater) return
            missed?.add(params)
            if (type == "turn.completed" || type == "turn.failed") {
                // 回放只更新可见会话；Bot 等全局监听者只接收一次真实终态。
                notif { onSessionTurnFinished(sid, type) }
            }
        }
        // 没有打开会话时，任何带 sessionId 的事件都属于别的会话：
        // 旧条件要求 currentSessionId != null 才过滤，于是「未打开会话」这个窗口期里
        // 后台会话的 turn.started/streaming 会翻转全局 running 并把增量灌进聊天 UI（#461）。
        if (owner == null || !owns(owner)) return
        owner.pending?.let {
            it.add(params)
            return
        }
        if (seq >= 0) owner.eventSeq = seq
        when (type) {
            "turn.started" -> {
                owner.turnVersion++
                running = true
                scheduleRefreshSoon()
                notif { onStateChanged() }
            }

            "turn.completed", "turn.failed" -> {
                applyTurnBoundary(owner, params)
                refreshSnapshotQuiet(owner)
            }

            "session.titleUpdated" -> {
                // 缺失与显式 null 都不能当「清空标题」：optString 对两者都返回 ""，
                // 无条件写会用空串把已有标题抹掉。与快照分支的 parseTitleFromSnapshot
                // 语义一致：缺失/null 保持原样，只有显式非空值才更新。
                val title =
                    payload.optString("title").takeIf { payload.has("title") && !payload.isNull("title") }
                val idx = sessions.indexOfFirst { it.id == sid }
                if (idx >= 0 && title != null) {
                    val info = sessions[idx]
                    sessions[idx] = info.copy(title = title)
                }
                notif { onStateChanged() }
            }

            "session.closed" -> {
                refreshSessions(null)
            }

            // session.updated 也会伴随每笔流式增量；仅在结构变化、终态或失步时对账。
            "model.streaming" -> {
                val kind = payload.optString("kind")
                if (kind == "tool_input_delta") linkParentToolUse(payload)
                if (kind != "text_delta" && kind != "reasoning_delta") return
                val delta = payload.opt("delta") as? String ?: return
                if (delta.isEmpty()) return
                val mid = payload.opt("assistantMessageId") as? String
                if (owner.stream.exhausted) return
                if (mid.isNullOrBlank() || mid.length > MAX_STREAM_ID_LENGTH) {
                    // 坏帧不占字节预算。同一轮最多为它合并一次尾窗读取，不阻塞后续合法增量。
                    if (owner.malformedTurn != owner.turnVersion) {
                        owner.malformedTurn = owner.turnVersion
                        scheduleRefreshSoon()
                    }
                    return
                }
                if (!owner.stream.append(mid, delta, kind == "reasoning_delta", seq)) {
                    refreshSnapshotQuiet(owner)
                    return
                }
                // 第一笔增量可能早于持久化消息。先建稳定占位，不为取得消息 id 重拉历史。
                if (mid !in owner.live) {
                    val existing = messages.lastOrNull { it.id == mid }
                    val row = existing ?: ZMessage(mid, "assistant")
                    owner.live[mid] = row
                    if (existing == null) {
                        messages = messages.toMutableList().apply { add(row) }
                        notif { onStateChanged() }
                    }
                }
                if (!owns(owner)) return
                if (kind == "text_delta") notif { onDelta(mid, delta) } else notif { onReasoningDelta(mid, delta) }
            }

            "tool.updated" -> {
                linkParentToolUse(payload)
                when (payload.optString("kind")) {
                    "scheduled", "started", "result", "error", "batch" -> scheduleRefreshSoon()
                }
            }

            // 工作流实时进度：actor 出生时记下它的子会话，之后的卡片就能点进去看输出。
            // 其余几种只更新"正在做什么"，不触发消息重拉（重拉会中断滚动与流式文本）。
            "dynamic_workflow_run_progress" -> {
                onWorkflowProgress(payload)
            }
        }
    }

    /**
     * 处理一条工作流进度事件。
     *
     * 唯一必须落库的是 actorSessionId：它是查看某个子智能体输出的钥匙，且只在
     * actor-created / node-dispatched 上出现一次，丢了就只能等下一轮花名册。
     */
    private fun onWorkflowProgress(payload: JSONObject) {
        val runId = payload.optString("runId")
        if (runId.isEmpty()) return
        val eventType = payload.optString("eventType")
        val inner = payload.optJSONObject("payload") ?: JSONObject()
        val actorSessionId = payload.optString("actorSessionId").takeIf { it.isNotEmpty() }
        val address = ZWorkflowKit.actorAddressOf(inner)
        if (actorSessionId != null && address.isNotEmpty()) {
            actorSessions[ZWorkflowKit.actorKey(runId, address)] = actorSessionId
        }
        val live = ZWorkflowKit.liveFromProgress(runId, eventType, inner, address, actorSessionId)
        post {
            if (live != null) workflowLive[runId] = live
            // 只通知工作流面板：主聊天页的整页重渲染留给真正影响消息的事件，
            // 否则每来一条进度都会把聊天视图重建一次（并可能打断滚动）。
            for (w in workflowWatchers) w.onWorkflowProgress(runId)
        }
        // 结算说明 run 状态变了（可能从 running 变 cancelled），花名册要重拉一次；
        // 这里只拉一次摘要，不重拉消息。
        if (eventType == "run-settled") refreshWorkflowRuns()
    }

    /**
     * 解析流式事件里的 parentToolUseId 关联。镜像到父会话的子代理工具事件同时带 childSessionId 与
     * parentToolCallId，因此可以直接建立「父 Agent 工具调用 ↔ 子会话」与「子工具调用 → 父调用」两种
     * 映射；花名册刷新存在延迟或并发子代理时，靠这条映射仍能定位子会话。
     */
    private fun linkParentToolUse(payload: JSONObject) {
        val parent = ZWorkflowKit.parentToolUseIdOf(payload)
        if (parent.isEmpty()) return
        val toolCallId =
            payload
                .optString("toolCallId")
                .ifEmpty { payload.optString("childToolCallId") }
                .ifEmpty { payload.optString("callID") }
        if (toolCallId.isNotEmpty()) toolCallToParentCall[toolCallId] = parent
        val childSessionId = payload.optString("childSessionId")
        if (childSessionId.isNotEmpty()) parentCallToChild[parent] = childSessionId
    }

    /** 非空历史只在后台解析。发布前仍需校验 owner 和请求序号；空历史无需调度。 */
    private fun parseHistory(
        root: JSONObject,
        sessionId: String,
        prior: List<ZMessage>? = null,
        done: (MutableList<ZMessage>?) -> Unit,
    ) {
        val generation = runtime.generation
        val array = root.optJSONArray("messages") ?: return done(null)
        if (array.length() == 0) return done(mutableListOf())
        if (!Bg.tryRun {
                val parsed =
                    runCatching {
                        val rows = ZParse.parseMessages(root, sessionId)
                        if (rows.size != array.length()) {
                            null
                        } else if (prior == null) {
                            rows.toMutableList()
                        } else {
                            mergeMessageTail(prior, rows, TAIL_ROWS)
                        }
                    }.getOrNull()
                post { done(parsed.takeIf { generation == runtime.generation }) }
            }
        ) {
            done(null)
        }
    }

    private fun applyTurnBoundary(
        owner: SubscriptionLease,
        turn: JSONObject,
    ) {
        owner.turnVersion++
        val type = turn.optString("type")
        running = type == "turn.started"
        if (type == "turn.failed") {
            val error = turn.optJSONObject("payload")?.optJSONObject("error")
            val message = error?.optString("message").orEmpty().ifBlank { "未知错误" }
            notif { onNotice("回合失败: $message") }
        }
        notif { onStateChanged() }
    }

    /** 完整队列按水位回放；缺口只认回合边界，正文和状态交给新的完整读取。 */
    private fun drainEvents(
        owner: SubscriptionLease,
        pending: EventBuffer,
    ) {
        if (!owns(owner)) return
        if (pending.gap) {
            val turn = pending.turn
            val seq = turn?.optLong("seq", -1L) ?: -1L
            if (turn != null && (seq < 0 || seq > owner.eventSeq)) applyTurnBoundary(owner, turn)
            owner.eventSeq = maxOf(owner.eventSeq, pending.highWater)
            refreshSnapshotQuiet(owner)
            return
        }
        for (event in pending.events) {
            if (!owns(owner)) break
            handleSessionEvent(event, replay = true)
        }
    }

    private fun JSONObject.eventSeq(): Long = optJSONObject("runtime")?.optLong("eventSeq", -1L) ?: -1L

    private fun readParams(sid: String): JSONObject = JSONObject().put("sessionId", sid).put("deliveryKind", DESKTOP_DELIVERY)

    /** 终态/失步读带状态快照，不并发再读 session/messages；过期快照最多补读一次。 */
    private fun refreshSnapshotQuiet(
        owner: SubscriptionLease,
        retryStatus: Boolean = true,
    ) {
        if (!owns(owner)) return
        owner.scheduled?.let(main::removeCallbacks)
        owner.scheduled = null
        owner.refreshAgain = false
        owner.refreshing = true
        val serial = ++owner.sequence
        runtime.call("session/read", readParams(owner.sessionId), 30_000L) { ok, body ->
            if (!owns(owner) || serial != owner.sequence) return@call
            val root = body.optJSONObject("snapshot") ?: body
            val seq = root.eventSeq()
            if (!ok && errMsg(body).contains("not active", ignoreCase = true)) {
                // 切换超时期间旧会话可能已完成并被回收。先恢复投递，再接收新 resident 的水位。
                resumeWithDelivery(owner.sessionId, owner) { ready, _ ->
                    if (!ready && owns(owner) && serial == owner.sequence) owner.refreshing = false
                }
                return@call
            }
            if (!ok || ZParse.parseSessionIdFromSnapshot(root) != owner.sessionId ||
                body.optString("sessionId", owner.sessionId) != owner.sessionId
            ) {
                refreshMessages(owner, full = true)
                return@call
            }
            if (ZParse.parseStatusFromSnapshot(root).isBlank() || (seq >= 0 && seq < owner.eventSeq)) {
                if (retryStatus) refreshSnapshotQuiet(owner, retryStatus = false) else refreshMessages(owner, full = true)
                return@call
            }
            // 解析也可能跨过下一轮的 started / terminal；旧快照不能最后写回 running。
            val pending = EventBuffer(maxOf(owner.eventSeq, seq))
            owner.pending = pending
            parseHistory(root, sessionId = owner.sessionId) { list ->
                if (!owns(owner) || serial != owner.sequence) return@parseHistory
                owner.pending = null
                owner.refreshing = false
                owner.eventSeq = maxOf(owner.eventSeq, seq)
                val wasRunning = running
                applySnapshot(root, list)
                if (!owns(owner)) return@parseHistory
                if (wasRunning && !running) {
                    val error = root.optJSONObject("projection")?.optJSONObject("lastError")?.optString("message")
                    if (!error.isNullOrBlank()) notif { onNotice("回合失败: $error") }
                }
                drainEvents(owner, pending)
                if (!owns(owner) || serial != owner.sequence) return@parseHistory
                refreshSubagents(owner.token)
                if (list == null) {
                    refreshMessages(owner, full = true)
                } else if (owner.refreshAgain) {
                    owner.refreshAgain = false
                    scheduleRefreshSoon()
                }
            }
        }
    }

    private fun scheduleRefreshSoon() {
        val owner = subscriptionLease ?: return
        if (!owns(owner) || owner.scheduled != null) return
        if (owner.refreshing) {
            owner.refreshAgain = true
            return
        }
        val task =
            Runnable {
                owner.scheduled = null
                if (owns(owner)) refreshMessages(owner)
            }
        owner.scheduled = task
        main.postDelayed(task, 400L)
    }

    private fun refreshMessages(
        owner: SubscriptionLease,
        full: Boolean = false,
    ) {
        owner.refreshing = true
        val serial = ++owner.sequence
        val params = JSONObject().put("sessionId", owner.sessionId)
        if (!full) params.put("limit", TAIL_ROWS)
        runtime.call("session/messages", params, 30_000L) { ok, body ->
            if (!owns(owner) || owner.sequence != serial) return@call
            // 已发布的 messages 不原地修改，后台可以安全复用旧前缀。
            parseHistory(if (ok) body else JSONObject(), owner.sessionId, if (full) null else messages) { merged ->
                if (!owns(owner) || owner.sequence != serial) return@parseHistory
                owner.refreshing = false
                if (merged == null && !full) {
                    refreshMessages(owner, full = true)
                    return@parseHistory
                }
                if (merged != null) {
                    // 持久化尾窗可能尚未包含最新流式占位；不能吞掉它，也不能重复添加。
                    if (owner.live.isNotEmpty()) {
                        val remaining = owner.live.toMutableMap()
                        merged.forEach { remaining.remove(it.id) }
                        merged.addAll(remaining.values)
                    }
                    messages = merged
                    if (!cacheOnly && full) SessionCache.saveMessages(app, owner.sessionId, merged)
                    notif { onStateChanged() }
                }
                if (owns(owner) && owner.refreshAgain) {
                    owner.refreshAgain = false
                    scheduleRefreshSoon()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 子代理 / 工作流

    /**
     * 拉取当前会话的子代理清单（session/subagents）。
     * 子代理卡靠 toolCallId 把 Agent 工具调用与子会话对齐，从而能展示「子代理正在进行的事」。
     */
    fun refreshSubagents() {
        refreshSubagents(switchGuard.currentToken())
    }

    /** 带代际版本：调用方已经在某一轮打开里，回调落地前要确认仍是那一轮（#857）。 */
    private fun refreshSubagents(token: Long) {
        val owner = subscriptionLease ?: return
        if (!owns(owner) || token != owner.token) return
        val sid = owner.sessionId
        val serial = ++owner.rosterSequence
        val params =
            JSONObject()
                .put("sessionId", sid)
                .put("endedLimit", 20)
        runtime.call("session/subagents", params, 30_000L) { ok, body ->
            if (!ok || !owns(owner) || serial != owner.rosterSequence) return@call
            Bg.tryRun {
                val list = ZWorkflowKit.parseSubagents(body)
                post {
                    if (!owns(owner) || serial != owner.rosterSequence) return@post
                    subagents = list
                    notif { onStateChanged() }
                }
            }
        }
    }

    // 主线程换票；只保留最新一份准备/请求，取消 RPC 不会取消其他调用共享的根目录迁移。
    private val workflowScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var workflowRequest: Job? = null
    private var workflowSequence = 0L

    private fun clearWorkflowRequest() {
        workflowSequence++
        workflowRequest?.cancel()
        workflowRequest = null
        workflowRuns = emptyList()
    }

    /** 所有调用点（包括订阅回调和重启恢复）都不能同步探测目录或等迁移锁。 */
    fun refreshWorkflowRuns() {
        post {
            val owner = subscriptionLease
            if (owner != null && (!owner.ready || !owns(owner))) return@post
            val token = switchGuard.currentToken()
            val generation = runtime.generation
            val rootGeneration = Workspaces.rootGeneration
            val serial = ++workflowSequence
            workflowRequest?.cancel()

            fun boundRoot() = owner?.let { sessionWorkspace(it.sessionId)?.takeIf(String::isNotBlank) ?: it.workspace }
            val bound = boundRoot()

            fun current() =
                serial == workflowSequence && generation == runtime.generation && switchGuard.isCurrent(token) &&
                    subscriptionLease === owner && bound == boundRoot() && rootGeneration == Workspaces.rootGeneration

            workflowRequest =
                workflowScope.launch {
                    try {
                        val params =
                            withContext(Dispatchers.Default) {
                                val path = bound ?: Workspaces.resolve(app).absolutePath
                                val workspace = JSONObject().put("workspacePath", path).put("workspaceKey", path)
                                JSONObject().put("workspace", workspace).put("limit", 20)
                            }
                        if (!current() || (bound == null && Workspaces.storageError != null)) return@launch
                        val body =
                            suspendCancellableCoroutine<JSONObject?> { result ->
                                val handle = runtime.call("workflows/runs", params) { ok, reply -> result.resume(reply.takeIf { ok }) }
                                result.invokeOnCancellation { handle.cancel() }
                            } ?: return@launch
                        if (!current()) return@launch
                        val list = withContext(Dispatchers.Default) { ZWorkflowKit.parseWorkflowRuns(body) }
                        if (!current()) return@launch
                        workflowRuns = list
                        notif { onStateChanged() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.w("Workflow", "运行摘要刷新失败：${e.message}")
                    }
                }
        }
    }

    /** Agent 工具调用 → 对应子代理（按 toolCallId 联接）。 */
    fun subagentForToolCall(callId: String?): ZSubagent? {
        if (callId.isNullOrEmpty()) return null
        return subagents.firstOrNull { it.toolCallId == callId }
    }

    /** 某个工作流 run 最近一条有信息量的进度（折叠卡与详情页共用）。 */
    fun liveOfWorkflow(runId: String?): ZWorkflowLive? {
        if (runId.isNullOrEmpty()) return null
        return workflowLive[runId]
    }

    /**
     * 工作流里某个 actor 的子会话 id。
     *
     * [address] 是花名册里的 `siteId@ordinal`；取不到就返回 null（调用方据此提示"该子智能体
     * 还没有独立会话"，而不是打开一个空面板）。
     */
    fun actorSessionOf(
        runId: String?,
        address: String?,
    ): String? {
        if (runId.isNullOrEmpty() || address.isNullOrEmpty()) return null
        return actorSessions[ZWorkflowKit.actorKey(runId, address)]
    }

    /** 当前会话里是否已经收到过某个 run 的实时进度（用来决定卡片要不要显示"实时"标记）。 */
    fun hasLiveWorkflow(runId: String?): Boolean = !runId.isNullOrEmpty() && workflowLive.containsKey(runId)

    /** CreateWorkflow 工具调用 → 对应运行摘要（按 toolCallId 联接）。 */
    fun workflowRunForToolCall(callId: String?): ZWorkflowRun? {
        if (callId.isNullOrEmpty()) return null
        return workflowRuns.firstOrNull { it.toolCallId == callId }
    }

    /**
     * 读取子代理子会话的消息（只读）。半屏的整页会话视图直接复用主界面渲染，因此这里取原始消息
     * 而不是摘要行；结果缓存在 childMessages 里，重渲染时无需再次请求内核。
     */
    fun loadChildMessages(
        childSessionId: String,
        cb: ((List<ZMessage>?) -> Unit)? = null,
    ) {
        if (childSessionId.isEmpty()) {
            post { cb?.invoke(emptyList()) }
            return
        }
        // 同一子会话只允许一个在途读取：冷恢复可能耗时数秒，3 秒跟随刷新会重复触发同一会话。
        // 被合并的调用方必须登记回调，否则它永远收不到结果、UI 停在「加载中」（#468）。
        // 登记与排空必须互斥（OCR #819）：后台线程过 add 检查后、真正 add
        // 回调前，settle 可能已在主线程 remove 掉整组——该回调永远没人调。
        val generation = runtime.generation
        val token = childLoadSeq.incrementAndGet()
        synchronized(childLoading) {
            if (!childLoading.add(childSessionId)) {
                if (cb != null) {
                    childWaiters
                        .getOrPut(childSessionId) { java.util.Collections.synchronizedList(mutableListOf()) }
                        .add(cb)
                }
                return
            }
            childLoadTokens[childSessionId] = token
        }

        fun settle(msgs: List<ZMessage>?) {
            post {
                val drained =
                    synchronized(childLoading) {
                        // 迟到的旧读取不能清掉新一代在途读取的标记与等待者（OCR #854）。
                        if (childLoadTokens[childSessionId] == token) {
                            childLoadTokens.remove(childSessionId)
                            childLoading.remove(childSessionId)
                            childWaiters.remove(childSessionId)
                        } else {
                            null
                        }
                    }
                if (generation != runtime.generation || childLoadTokens.containsKey(childSessionId)) {
                    drained?.toList()?.forEach { waiter -> runCatching { waiter(null) } }
                    cb?.invoke(null)
                    return@post
                }
                drained?.let { waiters ->
                    val copy = synchronized(waiters) { waiters.toList() }
                    for (w in copy) runCatching { w(msgs) }
                }
                if (msgs != null) {
                    childMessages[childSessionId] = msgs
                    childMessageFailures.remove(childSessionId)
                } else {
                    childMessageFailures.add(childSessionId)
                }
                cb?.invoke(msgs)
            }
        }
        readChildMessages(childSessionId) { msgs ->
            if (generation != runtime.generation) return@readChildMessages settle(null)
            if (msgs != null) {
                settle(msgs)
                return@readChildMessages
            }
            // 子代理子会话是内核里的 detached child，不在协议层会话表里，直接读会返回
            // 「Session is not active」。冷恢复（session/resume）会把它按 subagent_child 从
            // session store 物化出来，之后 session/messages 才有数据。
            resumeSession(childSessionId) { ok, _ ->
                if (!ok) {
                    settle(null)
                    return@resumeSession
                }
                readChildMessages(childSessionId) { again -> settle(again) }
            }
        }
    }

    /** 单次 session/messages 读取；失败返回 null（区别于「读到了空列表」）。 */
    private fun readChildMessages(
        childSessionId: String,
        cb: (List<ZMessage>?) -> Unit,
    ) {
        runtime.call("session/messages", JSONObject().put("sessionId", childSessionId)) { ok, body ->
            if (ok) parseHistory(body, sessionId = childSessionId, done = cb) else cb(null)
        }
    }

    /** 已缓存的子会话消息；未拉取过时返回 null（用于区分「加载中」与「确实为空」）。 */
    fun cachedChildMessages(childSessionId: String?): List<ZMessage>? {
        if (childSessionId.isNullOrEmpty()) return null
        return childMessages[childSessionId]
    }

    /** 该子会话消息读取失败过（多半是内核未激活该子会话），用于避免把失败当成「确实为空」。 */
    fun childMessagesFailed(childSessionId: String?): Boolean {
        if (childSessionId.isNullOrEmpty()) return false
        return childMessageFailures.contains(childSessionId)
    }

    /**
     * 工具调用 → 子会话 id。优先用内核花名册，其次用流式事件里解析出的 parentToolCallId 关联，
     * 两者都拿不到时返回 null。
     */
    fun childSessionIdForToolCall(callId: String?): String? {
        val fromRoster = subagentForToolCall(callId)?.childSessionId
        if (!fromRoster.isNullOrEmpty()) return fromRoster
        if (callId.isNullOrEmpty()) return null
        return parentCallToChild[callId]
    }

    /** 该工具调用所属的父 Agent 工具调用 id（由流式事件的 parentToolUseId 解析而来）。 */
    fun parentCallOfToolCall(callId: String?): String? {
        if (callId.isNullOrEmpty()) return null
        return toolCallToParentCall[callId]
    }

    //
    // 用本地缓存撑起界面。
    //
    // 内核不可用（冷启动、崩溃、更新包替换中）时调。列表与消息都从缓存来，
    // 并置 [cacheOnly]，上层据此把界面切成只读。返回 false 表示连缓存都没有。
    //

    /**
     * 直接进入只读态。
     *
     * 用在「内核起不来，但界面上已经有内容」的情形：那些内容不管是刚读的缓存
     * 还是启动前拿到的真实数据，都已经发不出去请求了，必须切成只读。
     */
    fun enterReadOnly() {
        post {
            onlineGeneration = -1L
            val token = switchGuard.currentToken()
            if (cachedSelection == null) cachedSelection = currentSessionId?.takeIf { switchGuard.accepts(token, it) }
            releaseSubscriptionOwner()
            cacheOnly = true
            for (l in listeners) l.onStateChanged()
        }
    }

    /**
     * 是否已经应用过内核给的实时会话列表（#775）。
     *
     * 不能用 `sessions.isNotEmpty()` 代替：新建的空工作区返回空列表也是合法实时态，
     * 那时晚到的缓存仍会覆盖它并把 cacheOnly 置真。
     */
    @Volatile
    private var liveSessionsLoaded = false

    // 列表上线 ≠ 当前缓存会话已订阅。目标在读盘前登记，允许列表先于磁盘回调到达。
    private var cachedSelection: String? = null
    private var onlineGeneration = -1L

    /**
     * [sessions] 是否是内核刚给出的实时列表（[refreshSessions] 成功回填后为真）。
     *
     * 只读缓存填充的列表、或启动早期还没回填的列表都不算（OCR #900）：拿它去修剪
     * 已读标记会把「现在存在、但快照里还没有」的会话标记删掉，未读徽标又全部复活。
     * 与 [cacheOnly] 不等价：[enterReadOnly] 会置 [cacheOnly]，但列表仍可能是上一次
     * 的实时快照。
     */
    val sessionsFresh: Boolean
        get() = liveSessionsLoaded

    /**
     * 实时会话是否已经到位、晚到的缓存不得再覆盖（#775）。
     *
     * 入口检查、读盘前的省读复查、`post` 里的权威判定都问同一件事，收口到这里，
     * 免得三处条件在后续编辑里各自漂移（OCR low #856）。读盘前的复查只是省一次
     * 冗余读盘，`post` 里的那次才是权威判定。
     */
    private fun hasLiveSessions(): Boolean = liveSessionsLoaded || sessions.isNotEmpty() || subscriptionLease != null

    fun restoreFromCache(): Boolean {
        if (hasLiveSessions()) return false
        // 先用 stat 判断有没有缓存，真正的读盘放后台：冷启动时主线程正在赶首帧，
        // 同步读几百条消息会直接把启动拖慢。
        if (!SessionCache.hasSessions(app)) return false
        // 走 [SessionCache.readIo] 这条共享单线程（#856）：不各自起裸线程，
        // 连续触发时读取串行化，工作线程数恒为一。
        // 该字段只暴露 execute、且池活到进程结束，无需 #830 式的 runCatching 兜底。
        SessionCache.readIo.execute {
            // 读取已串行化后，快速连点会再 enqueue 一条：上一条还在读盘时，这条的
            // post 反正会被 [hasLiveSessions] 挡掉，读盘是白做。
            // 读盘前先复查一次（post 里的复查仍是权威判定，这里只是省掉一次冗余读）。
            if (hasLiveSessions()) return@execute
            val cached = SessionCache.loadSessions(app)
            if (cached.isEmpty()) return@execute
            post {
                // 读盘期间内核可能已经起来并填好了实时列表（#775）。
                // 入口那次 isNotEmpty 是同步检查，管不到这个窗口：
                // 晚到的缓存会覆盖实时数据，还把 cacheOnly 置真，
                // 之后的打开都读缓存而不再订阅内核。
                if (hasLiveSessions()) return@post
                cacheOnly = true
                sessions = CopyOnWriteArrayList(cached)
                for (l in listeners) l.onStateChanged()
            }
        }
        return true
    }

    /**
     * 只读打开一个缓存会话：把缓存消息填进来，全程不碰内核。
     *
     * 刻意不改工作区、不发任何请求——内核没起来时任何请求都会失败，
     * 还会在界面上报一串错。这里就是要让用户安静地看一眼上次聊了什么。
     */
    fun openCachedSession(sessionId: String): Boolean {
        // 先确认缓存真的在，再登记打开意图（#771）。
        // 未命中是完全正常的结果，但 begin() 会推进代际，把另一个会话在途的
        // open/refresh 全部作废——用户会停在陈旧内容上。
        if (!SessionCache.hasMessages(app, sessionId)) return false
        releaseSubscriptionOwner()
        return openCachedSession(sessionId, switchGuard.begin(sessionId))
    }

    /** 用调用方已经领好的代际读缓存，避免同一次打开里重复递增把自己的 token 作废。 */
    private fun openCachedSession(
        sessionId: String,
        token: Long,
    ): Boolean {
        if (!SessionCache.hasMessages(app, sessionId)) return false
        cachedSelection = sessionId
        cacheOnly = true
        // 与 [restoreFromCache] 共用 [SessionCache.readIo]（#856）：不各自起裸线程，
        // 快速连点会话时读取串行化，工作线程数恒为一，也不再互相竞争翻转 cacheOnly。
        // 同享窄类型与进程级生命周期，提交点无需 runCatching。
        SessionCache.readIo.execute {
            // 意图可能已被更新的打开作废（快速切换会话）：这条的 post 会按
            // !switchGuard.isCurrent(token) 放弃，读盘是白做。读盘前先复查一次，
            // post 里的复查仍是权威判定。
            if (!switchGuard.isCurrent(token)) return@execute
            val read = SessionCache.readMessages(app, sessionId)
            // 空列表是合法持久态（消息被清空/删除），必须照样应用（#772）：
            // 否则函数已回报 true、openSession 也已 cb(true)，而界面还停在上一会话。
            // 只有真读不出来才放弃，并且要通知界面刷新，别留在「正在打开」的假象里。
            val cached = read.messages
            post {
                if (!switchGuard.accepts(token, sessionId) || cachedSelection != sessionId) return@post
                if (cached == null) {
                    AppLog.w("ZController", "缓存消息读取失败：$sessionId")
                    for (l in listeners) l.onStateChanged()
                    return@post
                }
                currentSessionId = sessionId
                running = false
                messages = cached.toMutableList()
                for (l in listeners) l.onStateChanged()
            }
        }
        return true
    }

    // 列表和改绑共用一个保存入口；目录创建、序列化留在后台，排队期间只保留最后一份。
    private val cacheSnapshot = AtomicReference<List<ZSessionInfo>?>()

    private fun cacheSessions(list: List<ZSessionInfo>) {
        if (cacheSnapshot.getAndSet(list) == null) {
            SessionCache.readIo.execute {
                cacheSnapshot.getAndSet(null)?.let { SessionCache.saveSessions(app, it) }
            }
        }
    }

    fun refreshSessions(cb: ((Boolean) -> Unit)?) {
        // session/list 的 workspace 是精确过滤器，传默认目录会排除自选和临时工作区。
        val generation = runtime.generation
        val version = bindingVersion
        val params = JSONObject().put("includeArchived", false)
        runtime.call("session/list", params) { ok, body ->
            if (generation != runtime.generation || version != bindingVersion) {
                cb?.invoke(false)
                return@call
            }
            if (ok) {
                val parsed = ZParse.parseSessionInfos(body)
                post {
                    if (generation != runtime.generation || version != bindingVersion) return@post
                    val list =
                        parsed.map { info ->
                            val bound = pendingBindings[info.id] ?: return@map info
                            if (bound == info.workspacePath) {
                                pendingBindings.remove(info.id)
                                bindingVersion++
                                info
                            } else {
                                info.copy(workspacePath = bound)
                            }
                        }
                    cacheSessions(list)
                    // 实时数据已到（哪怕是合法的空列表）：晚到的缓存不得再覆盖（#775）。
                    liveSessionsLoaded = true
                    val firstOnline = onlineGeneration != generation
                    onlineGeneration = generation
                    sessions = CopyOnWriteArrayList(list)
                    sessionModes.clear()
                    for (s in list) if (s.mode.isNotEmpty()) sessionModes[s.id] = s.mode
                    val target = cachedSelection?.takeIf { switchGuard.accepts(switchGuard.currentToken(), it) }
                    if (target == null) {
                        cacheOnly = false
                    } else if (firstOnline) {
                        // 换代作废晚到的缓存消息；重复列表、旋转、模型清单都不重复打开。
                        openSession(target, null)
                    }
                    for (l in listeners) l.onStateChanged()
                }
            } else {
                // 内核不可用：用缓存兜底，让用户至少能看见上次的会话。
                restoreFromCache()
            }
            cb?.invoke(ok)
        }
    }

    /** 拉取 workspace 级表现（含斜杠命令目录）：无会话时也能拿到内置命令表。 */
    fun refreshWorkspacePresentation(cb: ((Boolean) -> Unit)? = null) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
        runtime.call("workspace/readPresentation", params) { ok, body ->
            if (ok) {
                val sc = ZParse.parseSlashCommands(body)
                if (sc.isNotEmpty()) {
                    post {
                        slashCommands = sc
                        notif { onStateChanged() }
                    }
                }
            }
            cb?.invoke(ok)
        }
    }

    /**
     * 主动刷新可用模型列表：读取当前（或最近一条）会话的快照。
     * 用于“重启核心后 / 未打开会话时”的模型面板展示（只读，不切换会话）。
     */
    fun refreshModelOptions(cb: ((Boolean) -> Unit)? = null) {
        val sid = currentSessionId ?: sessions.firstOrNull()?.id
        if (sid == null) {
            refreshSessions { ok ->
                val next = if (ok) sessions.firstOrNull()?.id else null
                if (next == null) {
                    // 一条会话都没有：用本地供应商配置兜底，否则模型面板是空的，
                    // 用户既选不了模型、也建不了会话（互锁）。
                    val local = configModelOptions()
                    if (local.isNotEmpty()) {
                        modelOptions = local
                        notif { onStateChanged() }
                        cb?.invoke(true)
                    } else {
                        cb?.invoke(false)
                    }
                } else {
                    readModelOptions(next) { ok2 -> if (ok2) cb?.invoke(true) else readModelOptionsAfterResume(next, cb) }
                }
            }
            return
        }
        readModelOptions(sid) { ok ->
            if (ok) {
                cb?.invoke(true)
            } else {
                readModelOptionsAfterResume(sid) { resumed ->
                    if (resumed) {
                        cb?.invoke(true)
                    } else {
                        // 兜底只给「内核没起来」的只读场景：内核在跑却返回空清单，说明配置
                        // 没被接受，这时把本地清单伪装成可选只会让人选中一个发不出请求的模型。
                        // 宁可让面板显示空并提示重启/检查端点，也不伪造可用性。
                        val local = if (runtime.isRunning) emptyList() else configModelOptions()
                        if (local.isNotEmpty()) {
                            modelOptions = local
                            notif { onStateChanged() }
                        }
                        cb?.invoke(local.isNotEmpty())
                    }
                }
            }
        }
    }

    /** 从本地供应商配置拼出模型清单：没有会话时也能选模型。 */
    private fun configModelOptions(): List<ZModelOption> =
        ProviderStore
            .load(app)
            .filter { it.kind == ProviderStore.ProviderKind.LLM }
            .flatMap { provider ->
                provider.models.map { model ->
                    ZModelOption(
                        providerId = provider.id,
                        modelId = model,
                        label = model,
                        providerLabel = provider.name,
                        contextWindow = 0,
                        levels = emptyList(),
                        defaultLevel = null,
                    )
                }
            }

    /** 冷会话读取失败：先恢复（resume）再读一次（与桌面端冷恢复语义一致）。 */
    private fun readModelOptionsAfterResume(
        sessionId: String,
        cb: ((Boolean) -> Unit)?,
    ) {
        // 只读探测不替正在打开/等待重试的会话另起一次 resume。
        if (cacheOnly || subscriptionLease?.let { it.sessionId == sessionId && !it.ready } == true) {
            cb?.invoke(false)
            return
        }
        resumeWithDelivery(sessionId, liveOwner(sessionId)) { ready, _ ->
            if (ready) readModelOptions(sessionId, cb) else cb?.invoke(false)
        }
    }

    private fun readModelOptions(
        sessionId: String,
        cb: ((Boolean) -> Unit)?,
    ) {
        val params =
            JSONObject()
                .put("sessionId", sessionId)
                .put("deliveryKind", "desktop-continuous")
                // 要全量模型清单：模型选择面板按它构建列表。内核默认只回当前模型一个
                // （快照省流），这里必须显式声明 "all"，否则面板永远只有一个可选。
                .put("messageLimit", 1)
                .put("modelAvailability", "all")
        runtime.call("session/read", params) { ok, body ->
            var changed = false
            if (ok) {
                val mo = ZParse.parseModelOptions(body)
                if (mo.isNotEmpty()) {
                    post {
                        modelOptions = mo
                        notif { onStateChanged() }
                    }
                    changed = true
                } else if (modelOptions.isEmpty() && !runtime.isRunning) {
                    // 内核没起：本地清单只用于离线挑一个默认值，不代表真的可用。
                    val local = configModelOptions()
                    if (local.isNotEmpty()) {
                        post {
                            modelOptions = local
                            notif { onStateChanged() }
                        }
                        changed = true
                    }
                } else if (runtime.isRunning && modelOptions.isNotEmpty()) {
                    // 内核在跑但这次明确返回空：说明当前配置没有被接受。
                    // 保留旧清单会让面板继续显示已经不可用的模型，用户选了也发不出去；
                    // 清空并让上层提示「已配置但内核未返回模型」才是真实状态。
                    post {
                        modelOptions = emptyList()
                        notif { onStateChanged() }
                    }
                    // 成功重置也是一次有效变化：回报 false 会让上层当成错误去 resume+重读，
                    // 反而把这次明确的清空掩盖掉（OCR #854）。
                    changed = true
                }
            }
            cb?.invoke(changed)
        }
    }

    /** 使用统计数据（range: "7d" | "30d" | "all"）。 */
    fun fetchUsageStats(
        range: String,
        cb: (Boolean, JSONObject?) -> Unit,
    ) {
        runtime.call("usage/stats", JSONObject().put("range", range)) { ok, body ->
            cb(ok, if (ok) body else null)
        }
    }

    /** 插件列表。 */
    fun fetchPlugins(cb: (Boolean, JSONObject?) -> Unit) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
        runtime.call("plugins/list", params) { ok, body ->
            cb(ok, if (ok) body else null)
        }
    }

    /** MCP 服务器状态列表（mode: status 只读快照，不做连接操作）。 */
    fun fetchMcpList(cb: (Boolean, JSONObject?) -> Unit) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("mode", "status")
        runtime.call("mcp/list", params) { ok, body ->
            cb(ok, if (ok) body else null)
        }
    }

    /** 启用 / 停用插件。 */
    fun setPluginEnabled(
        pluginId: String,
        enabled: Boolean,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("pluginId", pluginId)
                .put("enabled", enabled)
        runtime.call("plugins/setEnabled", params) { ok, body ->
            // 启停改变路由是否响应，缓存必须失效（OCR r8 medium，#748）。
            if (ok) OAuthAccounts.invalidateCapabilities()
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 插件总览：市场 / 可用插件 / 已安装 / 可恢复内置。 */
    fun fetchPluginsOverview(cb: (Boolean, JSONObject?) -> Unit) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
        runtime.call("plugins/overview", params) { ok, body ->
            cb(ok, if (ok) body else null)
        }
    }

    /** 安装插件。 */
    fun installPlugin(
        pluginName: String,
        marketplace: String,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("pluginName", pluginName)
                .put("marketplace", marketplace)
        runtime.call("plugins/install", params) { ok, body ->
            // 插件装/卸后能力可能变化，探测缓存立即失效（#748）。
            if (ok) OAuthAccounts.invalidateCapabilities()
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 卸载插件。 */
    fun uninstallPlugin(
        pluginId: String,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("pluginId", pluginId)
        runtime.call("plugins/uninstall", params) { ok, body ->
            // 插件装/卸后能力可能变化，探测缓存立即失效（#748）。
            if (ok) OAuthAccounts.invalidateCapabilities()
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 更新插件（pluginId 或整个 marketplace，二选一）。 */
    fun updatePlugin(
        pluginId: String?,
        marketplace: String?,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
        pluginId?.let { params.put("pluginId", it) }
        marketplace?.let { params.put("marketplace", it) }
        runtime.call("plugins/update", params) { ok, body ->
            // 插件更新后能力可能变化，探测缓存立即失效（#748）。
            if (ok) OAuthAccounts.invalidateCapabilities()
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 写入插件配置项（options 为键值对；clearOptionKeys 用于清除选项）。 */
    fun configurePlugin(
        pluginId: String,
        options: JSONObject,
        clearKeys: List<String>,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("pluginId", pluginId)
                .put("options", options)
        if (clearKeys.isNotEmpty()) params.put("clearOptionKeys", JSONArray(clearKeys))
        runtime.call("plugins/configure", params) { ok, body ->
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 重置插件配置为默认值。 */
    fun resetPluginConfig(
        pluginId: String,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("pluginId", pluginId)
        runtime.call("plugins/resetConfig", params) { ok, body ->
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 添加插件市场源。 */
    fun addPluginMarketplace(
        source: String,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("source", source)
        runtime.call("plugins/marketplace/add", params) { ok, body ->
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 移除插件市场。 */
    fun removePluginMarketplace(
        marketplace: String,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("marketplace", marketplace)
        runtime.call("plugins/marketplace/remove", params) { ok, body ->
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 刷新插件市场索引（marketplace 为空时刷新全部）。 */
    fun updatePluginMarketplace(
        marketplace: String?,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
        marketplace?.let { params.put("marketplace", it) }
        runtime.call("plugins/marketplace/update", params) { ok, body ->
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }

    /** 恢复内置插件。 */
    fun restoreBuiltinPlugin(
        pluginId: String,
        cb: (Boolean, String) -> Unit,
    ) {
        val wp = workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("pluginId", pluginId)
        runtime.call("plugins/restoreBuiltin", params) { ok, body ->
            if (ok) OAuthAccounts.invalidateCapabilities()
            cb(ok, if (ok) "ok" else errMsg(body))
        }
    }
    // ---------------------------------------------------------------- 会话操作

    fun workspacePath(): String = Workspaces.root(app).absolutePath

    /** Personal Agent 规划工具只操作宿主当前打开的编码会话。 */
    fun activeSessionId(): String? = currentSessionId

    /** 会话快照：供 Personal Agent 的规划模型挑选要操作的会话。 */
    fun sessionSnapshot(): List<ZSessionInfo> = sessions.toList()

    /** 向指定会话发送任务，不改变宿主当前打开的会话。 */
    fun sendTo(
        sessionId: String,
        text: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        if (sessionId.isBlank()) {
            cb?.invoke(false, "会话 id 为空")
            return
        }
        // 内核会把显式 modelSelection 持久化到目标会话。后台任务没有选模意图，
        // 省略该字段才能沿用目标会话自己的模型，而不是可见会话或本地偏好。
        doSend(sessionId, text, null, null, modelSelection = null, retried = false, cb = cb)
    }

    /** 终止指定会话的生成；与 stop 的区别是作用于任意会话。 */
    fun stopSession(
        sessionId: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        if (sessionId.isBlank()) {
            cb?.invoke(false, "会话 id 为空")
            return
        }
        // Bot 可从后台发起；在主线程一起捕获当前租约、回合并提交 RPC。
        // 非前台会话也能停止，但迟到的 ACK 只回给调用方，不能刷新已换租约或换回合的页面。
        post {
            val owner = liveOwner(sessionId)
            val turn = owner?.turnVersion
            runtime.call("session/stop", JSONObject().put("sessionId", sessionId)) { ok, body ->
                if (ok && owner != null && liveOwner(sessionId) === owner && owner.turnVersion == turn) {
                    running = false
                    notif { onStateChanged() }
                }
                cb?.invoke(ok, if (ok) "ok" else errMsg(body))
            }
        }
    }

    /** 读取指定会话可选的模型；只读，不改动宿主面板当前的模型列表。 */
    fun modelOptionsFor(
        sessionId: String,
        cb: (List<ZModelOption>) -> Unit,
    ) {
        if (sessionId.isBlank()) {
            cb(emptyList())
            return
        }
        val params =
            JSONObject()
                .put("sessionId", sessionId)
                .put("deliveryKind", "desktop-continuous")
                .put("messageLimit", 1)
                .put("modelAvailability", "all")
        runtime.call("session/read", params) { ok, body ->
            cb(if (ok) ZParse.parseModelOptions(body) else emptyList())
        }
    }

    /** 切换指定会话使用的模型；显式传 level 时优先，否则取该模型默认档位。 */
    fun setModelFor(
        sessionId: String,
        providerId: String,
        modelId: String,
        level: String? = null,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        if (sessionId.isBlank()) {
            cb?.invoke(false, "会话 id 为空")
            return
        }
        modelOptionsFor(sessionId) { options ->
            val option = options.firstOrNull { it.providerId == providerId && it.modelId == modelId }
            if (option == null) {
                cb?.invoke(false, "该会话没有这个模型：$providerId/$modelId")
                return@modelOptionsFor
            }
            val chosen = level?.takeIf { it.isNotEmpty() } ?: option.defaultLevel ?: option.levels.firstOrNull()?.value
            if (chosen.isNullOrEmpty()) {
                cb?.invoke(false, "该模型未声明推理档位")
                return@modelOptionsFor
            }
            val model =
                JSONObject()
                    .put("providerId", providerId)
                    .put("modelId", modelId)
                    .put("options", JSONObject().put("reasoningLevel", chosen))
            val params =
                JSONObject()
                    .put("sessionId", sessionId)
                    .put("model", model)
                    .put("persistAsWorkspaceLastUsed", true)
            runtime.call("session/setModel", params) { ok, body ->
                cb?.invoke(ok, if (ok) "已切换到 ${option.label}" else errMsg(body))
            }
        }
    }

    /** 空白草稿也是一次切换，不能让之前尚未完成的订阅覆盖它。 */
    internal fun beginNewChat() {
        switchGuard.begin(null)
        cachedSelection = null
        interruptedSession = null
        if (onlineGeneration == runtime.generation) cacheOnly = false
        releaseSubscriptionOwner()
    }

    internal fun prepareNewSession(protocolMode: String = defaultMode()) = NewSessionRequest(protocolMode, switchGuard)

    /**
     * 新建会话。仅在已订阅并切换到新会话后才报告成功，调用方可直接发首条消息。
     *
     * [workspaceOverride] 非空时用它当工作区，否则落到默认工作区。
     * 客户端的新会话页允许用户先选/建一个工作区再发第一条消息，
     * 那个选择只能从这条口子进来——会话一旦建立，工作区就由内核绑定，
     * 不该再由这个选择器改动。
     */
    internal fun newSession(
        workspaceOverride: String? = null,
        request: NewSessionRequest = prepareNewSession(),
        deadlineElapsedRealtimeMs: Long = SystemClock.elapsedRealtime() + 120_000L,
        cb: (Boolean, String) -> Unit,
    ): RpcHandle {
        val wp = workspaceOverride?.takeIf { it.isNotBlank() } ?: workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("mode", request.mode)
                .put("titleGenerationEnabled", false)
        val sel = buildModelSelection()
        if (sel != null) params.put("model", sel)
        return runtime.call("session/create", params, deadlineElapsedRealtimeMs = deadlineElapsedRealtimeMs) { ok, body ->
            if (ok) {
                post {
                    addSessionToList(body, wp)
                    request.openCreated(body, { if (cacheOnly) null else currentSessionId }, ::openSession, cb)
                }
            } else {
                post { cb(false, errMsg(body)) }
                notif { onNotice("新建会话失败: ${errMsg(body)}") }
            }
        }
    }

    /** 兼容旧导入器。只有收到确认成功才返回 true；false 不保证未落库。 */
    fun createImportedSession(
        history: JSONObject,
        workspaceOverride: String? = null,
        timeoutMs: Long = 30_000,
    ): Boolean = createImportedSessionDetailed(history, workspaceOverride, timeoutMs) == ImportSessionOutcome.CREATED

    /** 仅在导入后台线程调用。等待与写队列共用同一个截止时间，结果未知时不能自动重试。 */
    fun createImportedSessionDetailed(
        history: JSONObject,
        workspaceOverride: String? = null,
        timeoutMs: Long = 30_000,
        cancelToken: ImportCancelToken? = null,
    ): ImportSessionOutcome {
        val now = SystemClock.elapsedRealtime()
        if (timeoutMs <= 0L || cancelToken?.isCancelled == true || Thread.currentThread().isInterrupted) {
            return ImportSessionOutcome.FAILED_NOT_SENT
        }
        val deadline = now + timeoutMs.coerceAtMost(Long.MAX_VALUE - now)
        val wp = workspaceOverride?.takeIf { it.isNotBlank() } ?: workspacePath()
        val params =
            JSONObject()
                .put("workspace", JSONObject().put("workspacePath", wp).put("workspaceKey", wp))
                .put("mode", prefs.getString("default_mode", "build"))
                .put("titleGenerationEnabled", false)
                .put("importedHistory", history)
        buildModelSelection()?.let { params.put("model", it) }
        val latch = CountDownLatch(1)
        var outcome: ImportSessionOutcome? = null
        val handle =
            runtime.call("session/create", params, deadlineElapsedRealtimeMs = deadline, cancelToken = cancelToken) { success, body ->
                synchronized(latch) {
                    if (outcome != null) return@call
                    outcome =
                        when {
                            success -> ImportSessionOutcome.CREATED
                            body is RpcFailure && !body.attempted -> ImportSessionOutcome.FAILED_NOT_SENT
                            else -> ImportSessionOutcome.OUTCOME_UNKNOWN
                        }
                    latch.countDown()
                }
                // 成功只插入列表，不切换用户当前打开的会话。运行时已在主线程复核代际。
                if (success) addSessionToList(body, wp)
            }
        cancelToken?.attach(latch)
        try {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining > 0) latch.await(remaining, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            cancelToken?.detach(latch)
        }
        return synchronized(latch) {
            outcome ?: when (handle.cancelIfUnattempted()) {
                CancelResult.CANCELLED_NOT_SENT -> ImportSessionOutcome.FAILED_NOT_SENT
                CancelResult.ALREADY_ATTEMPTED -> ImportSessionOutcome.OUTCOME_UNKNOWN
            }.also { outcome = it }
        }
    }

    fun openSession(
        sessionId: String,
        cb: ((Boolean) -> Unit)?,
    ) {
        // 每次打开都领一个新代际：旧请求（订阅、恢复、拉消息）返回时据此丢弃。
        val token = switchGuard.begin(sessionId)
        openSession(sessionId, token, cb)
    }

    private fun openSession(
        sessionId: String,
        token: Long,
        cb: ((Boolean) -> Unit)?,
    ) {
        val generation = runtime.generation
        subscriptionLease?.takeIf { it.ready && it.generation == generation }?.let { owner ->
            interruptedSession = InterruptedSession(owner)
        }
        releaseSubscriptionOwner()
        if (cacheOnly) {
            cachedSelection = sessionId
            if (onlineGeneration != generation && openCachedSession(sessionId, token)) {
                cb?.invoke(true)
                return
            }
        }

        fun current() = generation == runtime.generation && switchGuard.accepts(token, sessionId)

        fun finish(
            opened: Boolean,
            error: String?,
        ) {
            if (!opened && current()) {
                releaseSubscriptionOwner()
                val previous = interruptedSession
                interruptedSession = null
                // 列表先到会作废原读盘代际；补读也只能落到这次仍被选中的只读目标。
                if (cacheOnly && currentSessionId != sessionId) openCachedSession(sessionId, token)
                if (error != null) notif { onNotice("打开会话失败: $error") }
                if (current() && !cacheOnly && previous != null && previous.generation == generation &&
                    currentSessionId == previous.sessionId
                ) {
                    // 失败仍显示 A；为它换代，旧计时器、附件和读请求绝不能复活。
                    val sid = previous.sessionId
                    val owner = SubscriptionLease(sid, switchGuard.begin(sid), generation)
                    owner.pending = null
                    owner.ready = true
                    subscriptionLease = owner
                    drainEvents(owner, previous.missed)
                }
            }
            cb?.invoke(opened)
        }

        subscribeSession(sessionId, token) { ok, msg ->
            if (!ok && current() && msg?.contains("not active", ignoreCase = true) == true) {
                resumeSession(sessionId) { resumed, reason ->
                    if (resumed && current()) subscribeSession(sessionId, token, true, ::finish) else finish(false, reason)
                }
            } else {
                finish(ok, msg)
            }
        }
    }

    /** 订阅会话（打开会话的第二段；冷会话需先 resumeSession 恢复）。 */
    private fun subscribeSession(
        sessionId: String,
        token: Long,
        requireDelivery: Boolean = cacheOnly,
        cb: ((Boolean, String?) -> Unit)?,
    ) {
        if (!switchGuard.accepts(token, sessionId)) {
            cb?.invoke(false, null)
            return
        }
        val owner = SubscriptionLease(sessionId, token, runtime.generation)
        owner.reboundWorkspace = pendingBindings[sessionId]
        // create/read 可能均省略目录，且旧列表可能在 read 返回前移除新会话。
        owner.workspace = sessionWorkspace(sessionId)?.takeIf(String::isNotBlank)
        // read 可能先开启事件投递、后应答；解析完再按响应的水位消费这段事件。
        subscriptionLease = owner
        val params = readParams(sessionId)
        if (cacheOnly) params.put("modelAvailability", "all")
        runtime.call("session/read", params, 30_000L) { ok, body ->
            val snapshot = body.optJSONObject("snapshot") ?: body
            if (!owns(owner)) {
                releaseSubscriptionOwner(owner)
                cb?.invoke(false, null)
            } else if (!ok) {
                releaseSubscriptionOwner(owner)
                cb?.invoke(false, errMsg(body))
            } else if (ZParse.parseSessionIdFromSnapshot(snapshot) != sessionId ||
                body.optString("sessionId", sessionId) != sessionId ||
                (requireDelivery && snapshot.optJSONObject("runtime")?.optString("deliveryKind") != DESKTOP_DELIVERY)
            ) {
                releaseSubscriptionOwner(owner)
                cb?.invoke(false, "订阅返回的会话或投递方式不匹配")
            } else {
                owner.eventSeq = snapshot.eventSeq()
                parseHistory(snapshot, sessionId = sessionId) { history ->
                    if (!owns(owner)) {
                        releaseSubscriptionOwner(owner)
                        cb?.invoke(false, null)
                        return@parseHistory
                    }
                    val pending = requireNotNull(owner.pending)
                    owner.pending = null
                    owner.ready = true
                    interruptedSession = null
                    cachedSelection = null
                    cacheOnly = false
                    currentSessionId = sessionId
                    subagents = emptyList()
                    if (history == null) messages = mutableListOf()
                    applySnapshot(snapshot, history)
                    if (owns(owner)) {
                        notif { onSessionOpened(sessionId) }
                        refreshSubagents(token)
                        refreshWorkflowRuns()
                        drainEvents(owner, pending)
                        if (history == null && owns(owner) && !owner.refreshing) refreshMessages(owner, full = true)
                    }
                    cb?.invoke(owns(owner), null)
                }
            }
        }
    }

    /** TTL/水位回收会重置 resident 的 deliveryKind 和事件序号；resume 本身不恢复投递。 */
    private fun resumeWithDelivery(
        sid: String,
        owner: SubscriptionLease?,
        allowDetachedSend: Boolean = false,
        cb: (Boolean, String) -> Unit,
    ) {
        val generation = runtime.generation
        resumeSession(sid) { resumed, reason ->
            if (!resumed || generation != runtime.generation) return@resumeSession cb(false, reason)
            // sendTo 或已切走的定向发送：沿用原选择，不给后台目标安装前台 owner。
            if (owner == null || (allowDetachedSend && sid != currentSessionId)) return@resumeSession cb(true, "ok")
            if (!owns(owner)) return@resumeSession cb(false, "已切换会话")
            releaseSubscriptionOwner(owner)
            // 沿用用户的切换意图，但换一个 owner，拒绝旧 resident 的刷新和附件回调。
            subscribeSession(sid, owner.token, requireDelivery = true) { ok, error ->
                if (!ok && switchGuard.accepts(owner.token, sid)) notif { onStateChanged() }
                cb(ok, error ?: if (ok) "ok" else "已切换会话")
            }
        }
    }

    /**
     * 恢复历史会话（桌面端 session/resume 语义）：
     * 冷会话必须先恢复（激活 runtime）后才能订阅、读取与发送。
     */
    fun resumeSession(
        sessionId: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        // 由内核使用该会话持久化的 workspace；传当前默认目录反而会覆盖它。
        val params = JSONObject().put("sessionId", sessionId)
        runtime.call("session/resume", params) { ok, body ->
            if (ok) {
                post { cb?.invoke(true, "ok") }
            } else {
                post { cb?.invoke(false, errMsg(body)) }
            }
        }
    }

    /**
     * 变更会话所属的工作区。工作区是会话的附属产物，改绑只改会话的归属字段，不新建工作区实体。
     *
     * 旧归属由内核从持久化行读取并做 CAS（客户端不传旧值）；已激活会话会被内核整体拆除，
     * 拆除后事件流与 runtime 都按旧工作区建立，不能续用，故客户端同步放开当前会话。
     * 回调第二参：ok / closed（原会话被拆除）/ 错误文本。
     */
    fun rebindSessionWorkspace(
        sessionId: String,
        targetWorkspacePath: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val path = targetWorkspacePath.trim()
        if (path.isEmpty()) {
            cb?.invoke(false, "工作区路径为空")
            return
        }
        if (sessionId !in pendingBindings && pendingBindings.size + rebinding.size >= 128) {
            cb?.invoke(false, "尚有过多工作区改绑未获列表确认，请刷新后重试")
            return
        }
        val params =
            JSONObject()
                .put("sessionId", sessionId)
                .put("workspace", JSONObject().put("workspacePath", path).put("workspaceKey", path))
        if (!rebinding.add(sessionId)) {
            cb?.invoke(false, "该会话正在改绑，请稍后重试")
            return
        }
        runtime.call("session/rebindWorkspace", params) { ok, body ->
            rebinding.remove(sessionId)
            if (!ok) {
                post { cb?.invoke(false, errMsg(body)) }
                return@call
            }
            val closedActive = body.optBoolean("closedActiveSession", false)
            val session = body.optJSONObject("session")
            if (session != null && session.optString("sessionId", sessionId) != sessionId) {
                post { cb?.invoke(false, "改绑返回的会话不匹配") }
                return@call
            }
            post {
                bindingVersion++
                pendingBindings[sessionId] = path
                subscriptionLease?.takeIf { it.sessionId == sessionId }?.let { owner ->
                    owner.reboundWorkspace = path
                    owner.workspace = path
                    clearWorkflowRequest()
                }
                val index = sessions.indexOfFirst { it.id == sessionId }
                if (index >= 0) sessions[index] = sessions[index].copy(workspacePath = path)
                cacheSessions(sessionSnapshot())
                if (closedActive) {
                    subscriptionLease?.takeIf { it.sessionId == sessionId }?.let(::releaseSubscriptionOwner)
                    if (interruptedSession?.sessionId == sessionId) interruptedSession = null
                    if (currentSessionId == sessionId) currentSessionId = null
                }
                notif { onStateChanged() }
                refreshSessions(null)
                cb?.invoke(true, if (closedActive) "closed" else "ok")
            }
        }
    }

    fun closeSession(
        sessionId: String,
        cb: ((Boolean) -> Unit)? = null,
    ) {
        runtime.call("session/close", JSONObject().put("sessionId", sessionId)) { ok, _ ->
            // 内核拒绝关闭时不能报成功：否则当前会话被清空，Personal Agent 收到假的「已关闭」。
            if (!ok) {
                cb?.invoke(false)
                return@call
            }
            if (currentSessionId == sessionId) {
                releaseSubscriptionOwner()
                currentSessionId = null
            }
            refreshSessions(null)
            cb?.invoke(true)
        }
    }

    fun send(
        text: String,
        attachments: JSONArray? = null,
        expectedSessionId: String? = currentSessionId,
        expectedRevision: Long? = null,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val sid = expectedSessionId
        if (sid == null) {
            cb?.invoke(false, "没有打开的会话")
            return
        }
        if (liveOwner(sid) == null) {
            cb?.invoke(false, "会话未就绪或已切换")
            return
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty() && (attachments == null || attachments.length() == 0)) {
            cb?.invoke(false, "内容为空")
            return
        }
        if (trimmed == "/compact" || trimmed.startsWith("/compact ")) {
            if (attachments != null && attachments.length() > 0) {
                cb?.invoke(false, "/compact 不支持附件")
                return
            }
            // compact 是异步 RPC（可能「无会话」或 RPC 失败），必须把真实结果回传，
            // 不能在请求发出时就回报成功（OCR #854）。
            compact(trimmed.removePrefix("/compact").trim().takeIf { it.isNotEmpty() }, expectedRevision, cb)
            return
        }
        // 只在前台提交时读取一次选择；冷恢复期间用户可能已经切到另一会话。
        doSend(sid, text, attachments, expectedRevision, buildModelSelection(), retried = false, cb = cb)
    }

    /** 发送请求（对齐桌面端：inputId/queryId/modelSelection/attachments）；冷会话失败时自动恢复一次后重试。 */
    private fun doSend(
        sid: String,
        text: String,
        attachments: JSONArray?,
        expectedRevision: Long?,
        modelSelection: JSONObject?,
        retried: Boolean,
        cb: ((Boolean, String) -> Unit)?,
    ) {
        val owner = liveOwner(sid)
        val turnVersion = owner?.turnVersion
        val generation = runtime.generation
        val params = JSONObject().put("sessionId", sid).put("content", text)
        if (expectedRevision != null) params.put("expectedRevision", expectedRevision)
        params.put("inputId", UUID.randomUUID().toString())
        params.put("queryId", UUID.randomUUID().toString())
        if (attachments != null && attachments.length() > 0) {
            params.put("attachments", attachments)
        }
        if (modelSelection != null) params.put("modelSelection", modelSelection)
        runtime.call("session/send", params) { ok, body ->
            if (ok) {
                post {
                    if (owner != null && owns(owner) && owner.turnVersion == turnVersion) {
                        running = true
                        scheduleRefreshSoon()
                        notif { onStateChanged() }
                    }
                    cb?.invoke(true, "ok")
                }
            } else {
                val msg = errMsg(body)
                // 已确认的模式只对原 runtime 的版本有效；恢复后必须由用户重新确认发送。
                if (generation == runtime.generation && expectedRevision == null && !retried &&
                    msg.contains("not active", ignoreCase = true)
                ) {
                    resumeWithDelivery(sid, owner, allowDetachedSend = true) { ready, error ->
                        if (ready) {
                            doSend(sid, text, attachments, null, modelSelection, retried = true, cb = cb)
                        } else {
                            cb?.invoke(false, error)
                        }
                    }
                } else {
                    if (owner != null && owns(owner)) notif { onNotice("发送失败: $msg") }
                    cb?.invoke(false, msg)
                }
            }
        }
    }

    /** 两个预览入口共同使用的轻量 UI 身份。不能只按 sid/url remember：同路径多轮、离线转在线都会命中旧值。 */
    @androidx.annotation.MainThread
    internal fun imagePreviewKey(file: ZPart.FilePart): ImagePreviewKey? {
        val sid = currentSessionId ?: return null
        val token = switchGuard.currentToken()
        if (file.sessionId != sid || !switchGuard.accepts(token, sid) || (!cacheOnly && liveOwner(sid) == null)) return null
        val source = file.imageSource ?: return null
        val identity =
            when (source) {
                is ImageSource.Artifact -> source.ref
                is ImageSource.Inline -> source.id
                is ImageSource.Local -> source.path
            }
        val fallback = (source as? ImageSource.Artifact)?.fallback?.id
        return ImagePreviewKey(sid, runtime.generation, token, previewEpoch, cacheOnly, file.messageId, file.partIndex, identity, fallback)
    }

    /** 在主线程 LaunchedEffect 中调用。页面退出即取消；分页和完整解码后都要复核租约。 */
    @androidx.annotation.MainThread
    internal suspend fun loadImagePreview(
        file: ZPart.FilePart,
        key: ImagePreviewKey,
        targetPx: Int,
    ): Bitmap? =
        previewSlots.withPermit {
            currentCoroutineContext().ensureActive()
            if (targetPx <= 0 || key != imagePreviewKey(file)) return@withPermit null
            val source = file.imageSource ?: return@withPermit null
            if (!containsImage(key, source)) return@withPermit null
            val artifact =
                if (source is ImageSource.Artifact && !key.cacheOnly) {
                    suspendCancellableCoroutine<ByteArray?> { continuation ->
                        val cancel = readAttachment(source.ref) { ok, bytes -> continuation.resume(bytes.takeIf { ok }) }
                        continuation.invokeOnCancellation { cancel() }
                    }
                } else {
                    null
                }
            // 两个在途请求共享 artifact 单飞；解码串行，避免两份大图和内联 base64 临时数组同时分配。
            previewDecoder.withLock {
                currentCoroutineContext().ensureActive()
                if (key != imagePreviewKey(file)) return@withLock null
                val inline =
                    when (source) {
                        is ImageSource.Inline -> source
                        is ImageSource.Artifact -> source.fallback
                        is ImageSource.Local -> null
                    }
                val cacheKey = inline?.let { key.sid to it.id }
                val cached = cacheKey?.let { attachmentCache[it] }
                var decoded: ByteArray? = null
                val bitmap =
                    withContext(Dispatchers.IO) {
                        // 同会话 artifact 也可能已清理或损坏；只回退快照内容，不重读可能被覆盖的原路径。
                        if (artifact != null) decodeImagePreview(artifact, null, targetPx)?.let { return@withContext it }
                        if (source is ImageSource.Local) return@withContext decodeImagePreview(null, source.path, targetPx)
                        if (inline == null) return@withContext null
                        val bytes =
                            cached ?: decodeInlineImage(inline) {
                                key.epoch == previewEpoch && key.generation == runtime.generation && switchGuard.isCurrent(key.token)
                            }?.also { decoded = it } ?: return@withContext null
                        decodeImagePreview(bytes, null, targetPx)
                    } ?: return@withLock null
                currentCoroutineContext().ensureActive()
                if (key != imagePreviewKey(file) || !containsImage(key, source)) {
                    bitmap.recycle()
                    return@withLock null
                }
                if (cacheKey != null) decoded?.let { attachmentCache[cacheKey] = it }
                bitmap
            }
        }

    // 同一租约内全量/尾窗也可能替换同一条消息；只发布仍在展示的来源。
    private fun containsImage(
        key: ImagePreviewKey,
        source: ImageSource,
    ): Boolean =
        messages.asReversed().any { row ->
            row.id == key.messageId && row.parts.any { it is ZPart.FilePart && it.partIndex == key.partIndex && it.imageSource == source }
        }

    /**
     * 读取会话附件内容（v4/attachment/read 分块拼接）。
     * 用于消息里图片附件的预览；回调在主线程，bytes 为 null 表示失败。
     */
    @androidx.annotation.MainThread
    fun readAttachment(
        ref: String,
        cb: (Boolean, ByteArray?) -> Unit,
    ): () -> Unit {
        val sid = currentSessionId
        val owner = liveOwner(sid)
        // 保留旧的不带路径的 opaque ref；带 authority/path 的必须精确匹配当前 sid。
        if (sid == null || owner == null || !ref.isArtifactUrl() ||
            (ref.substringAfter("://").contains("/") && !ref.isSessionArtifact(sid))
        ) {
            cb(false, null)
            return {}
        }
        val key = sid to ref
        attachmentCache[key]?.let { cached ->
            cb(true, cached)
            return {}
        }
        val waiter = { ok: Boolean, data: ByteArray? -> cb(ok, data) }
        val flight = attachmentFlights.getOrPut(key) { AttachmentFlight() }
        flight.waiters += waiter
        if (flight.waiters.size == 1) {
            flight.timeout = Runnable { flight.handle.cancel() }
            main.postDelayed(flight.timeout, ATTACHMENT_READ_TIMEOUT_MS)
            flight.handle =
                AttachmentReader.read(
                    fetch = { offset, limit, onPage ->
                        if (owns(owner)) fetchAttachmentPage(sid, ref, offset, limit, onPage) else onPage(AttachmentPage.Failed)
                    },
                    done = { bytes ->
                        post {
                            if (attachmentFlights[key] !== flight) return@post
                            attachmentFlights.remove(key)
                            main.removeCallbacks(flight.timeout)
                            if (bytes != null && liveOwner(sid) === owner) attachmentCache[key] = bytes
                            for (callback in flight.waiters) {
                                val data = bytes?.takeIf { liveOwner(sid) === owner }
                                runCatching { callback(data != null, data) }
                            }
                            flight.waiters.clear()
                        }
                    },
                )
        }
        // 缩略图与全屏预览可独立取消；最后一位消费者离开立即释放累计块。
        return {
            post {
                if (attachmentFlights[key] === flight && flight.waiters.remove(waiter) && flight.waiters.isEmpty()) {
                    attachmentFlights.remove(key)
                    main.removeCallbacks(flight.timeout)
                    flight.handle.cancel()
                }
            }
        }
    }

    /**
     * 取一块 `v4/attachment/read`，把 JSON 应答翻译成 [AttachmentPage]。
     *
     * 解码留在这一层（`android.util.Base64` 在 JVM 单测里是桩），分页语义留在
     * [AttachmentReader]，两边各自可测。
     */
    private fun fetchAttachmentPage(
        sid: String,
        ref: String,
        offset: Long,
        limit: Int,
        onPage: (AttachmentPage) -> Unit,
    ) {
        val params =
            JSONObject()
                .put("sessionId", sid)
                .put("ref", ref)
                .put("offset", offset)
                .put("limit", limit)
        runtime.call("v4/attachment/read", params, ATTACHMENT_READ_TIMEOUT_MS) { ok, body ->
            if (!ok) {
                onPage(AttachmentPage.Failed)
                return@call
            }
            // 缺字段与空块要分开：读到尾时内核回的是 `dataBase64: ""`（空块 + nextOffset:null），
            // 那是合法的「已读完」；只有响应里根本没有该字段才说明应答本身不可信。
            // 不可信应答必须直接判失败：把缺字段当成空块往下传，会让 `AttachmentReader` 的
            // 主块路径把它当「这一块没数据」继续走，一旦 nextOffset 恰好也是 null 就以
            // `finish(out.toByteArray())` 报成功，把截断内容当成完整回复返回（正是 #854 要防的
            // 失败类；重构前这里是 `bytes == null -> cb(false, null)` 直接失败）。
            val encoded = body.opt("dataBase64") as? String
            if (encoded == null || encoded.length > ((limit + 2) / 3) * 4) return@call onPage(AttachmentPage.Failed)
            val next =
                when (val raw = body.opt("nextOffset")) {
                    null, JSONObject.NULL -> null
                    is Int -> raw.toLong()
                    is Long -> raw
                    else -> return@call onPage(AttachmentPage.Failed)
                }
            if (!Bg.tryRun {
                    val payload = runCatching { android.util.Base64.decode(encoded, android.util.Base64.DEFAULT) }.getOrNull()
                    onPage(if (payload == null) AttachmentPage.Failed else AttachmentPage.Read(payload, next))
                }
            ) {
                onPage(AttachmentPage.Failed)
            }
        }
    }

    fun stop(cb: ((Boolean, String) -> Unit)? = null) {
        val sid = currentSessionId
        val owner = liveOwner(sid)
        if (sid == null || owner == null) {
            cb?.invoke(false, "会话未就绪或已切换")
            return
        }
        val turn = owner.turnVersion

        fun current() = liveOwner(sid) === owner && owner.turnVersion == turn

        fun finish(
            ok: Boolean,
            body: JSONObject,
        ) {
            // RPC 结果仍要交给发起方，但旧会话、旧 resident 或上一轮的 ACK 不能刷新当前页。
            if (ok && current()) {
                running = false
                notif { onStateChanged() }
            }
            cb?.invoke(ok, if (ok) "ok" else errMsg(body))
        }

        // legacy session/stop 有越队处理；仅在原回合仍有效时才降级，避免补停下一轮。
        runtime.call("session/stop", JSONObject().put("sessionId", sid)) { ok, body ->
            if (ok || !current()) {
                finish(ok, body)
            } else {
                val cmd =
                    JSONObject()
                        .put("commandId", UUID.randomUUID().toString())
                        .put("clientId", "mobile-ui")
                        .put("sessionId", sid)
                        .put("type", "stop")
                        .put("payload", JSONObject())
                        .put("issuedAt", System.currentTimeMillis())
                runtime.call("v4/command", cmd, cb = ::finish)
            }
        }
    }

    fun compact(
        instructions: String? = null,
        expectedRevision: Long? = null,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val sid = currentSessionId
        val owner = liveOwner(sid)
        if (sid == null || owner == null) {
            cb?.invoke(false, "会话未就绪或已切换")
            return
        }
        val params = JSONObject().put("sessionId", sid)
        if (expectedRevision != null) params.put("expectedRevision", expectedRevision)
        params.put("inputId", UUID.randomUUID().toString())
        if (!instructions.isNullOrEmpty()) params.put("instructions", instructions)
        runtime.call("session/compact", params) { ok, body ->
            cb?.invoke(ok, if (ok) "ok" else errMsg(body))
        }
    }

    // ------------------------------------------------------------ 工作流控制

    /**
     * 停止一个正在跑的工作流 run。
     *
     * 内核没有专属的工作流取消 RPC：详情页与后台面板的停止共用 v4 `cancelBackgroundWork`，
     * 载荷 workId ≡ runId。停下之后 run 变成 cancelled，可以用 [resumeWorkflowRun] 恢复。
     */
    fun cancelWorkflowRun(
        runId: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val sid = currentSessionId
        if (sid == null || runId.isEmpty()) {
            cb?.invoke(false, "无会话")
            return
        }
        sendV4("cancelBackgroundWork", sid, JSONObject().put("workId", runId)) { ok, msg ->
            if (ok) refreshWorkflowRuns()
            cb?.invoke(ok, msg)
        }
    }

    /**
     * 继续一个被停下或进程中断的 run。
     *
     * 内核的门：只有 cancelled，或失败编码为 Interrupted 的 run 可恢复；其余情况回
     * `workflowRunResumeRejected.<reason>`，这里把 reason 原样带给调用方，由 UI 决定文案。
     */
    fun resumeWorkflowRun(
        runId: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val sid = currentSessionId
        if (sid == null || runId.isEmpty()) {
            cb?.invoke(false, "无会话")
            return
        }
        sendV4("resumeWorkflowRun", sid, JSONObject().put("workId", runId)) { ok, msg ->
            if (ok) refreshWorkflowRuns()
            cb?.invoke(ok, msg)
        }
    }

    /**
     * 发一条 v4 命令并归一结果。
     *
     * 与 [stop] 里那段内联命令同一个形状（commandId/clientId/issuedAt 由宿主校验）；
     * 领域拒绝会带 reasonCode，网关把可读说明放在 message 里，这里优先取它。
     */
    private fun sendV4(
        type: String,
        sid: String,
        payload: JSONObject,
        cb: (Boolean, String) -> Unit,
    ) {
        val cmd =
            JSONObject()
                .put("commandId", UUID.randomUUID().toString())
                .put("clientId", "mobile-ui")
                .put("sessionId", sid)
                .put("type", type)
                .put("payload", payload)
                .put("issuedAt", System.currentTimeMillis())
        runtime.call("v4/command", cmd) { ok, body ->
            if (ok) {
                cb(true, "ok")
            } else {
                // 拒绝原因优先用具体 reason（not_resumable / already_running 等），便于 UI 精准提示
                val reason = body.optString("reasonCode")
                val msg = errMsg(body)
                cb(false, reason.substringAfterLast('.').takeIf { it.isNotEmpty() } ?: msg)
            }
        }
    }

    // ---------------------------------------------------------------- 会话设置

    internal fun setMode(
        sessionId: String,
        protocolMode: String,
        cb: (Long?, String) -> Unit,
    ) {
        val token = switchGuard.currentToken()

        // legacy 的 plan 只打开 planEnabled，保留原权限（包括 yolo）。先切换到安全的
        // build，再按已确认的版本打开 plan。显式选 yolo 时也从 build 切换：刚创建的
        // yolo 会话直接重设 yolo 不产生变更事件，projection 仍可能是默认的 build。
        fun request(
            retried: Boolean,
            buildRevision: Long? = null,
        ) {
            val owner = liveOwner(sessionId)
            if (owner == null || owner.token != token) {
                cb(null, "已切换会话")
                return
            }
            val prepareBuild = protocolMode != "build" && buildRevision == null
            val requested = if (prepareBuild) "build" else protocolMode
            val params = JSONObject().put("sessionId", sessionId).put("mode", requested)
            if (buildRevision != null) params.put("expectedRevision", buildRevision)
            runtime.call("session/setMode", params, timeoutMs = 30_000L) { ok, body ->
                if (!owns(owner)) {
                    cb(null, "已切换会话")
                    return@call
                }
                if (!ok) {
                    val msg = errMsg(body)
                    if (!retried && msg.contains("not active", ignoreCase = true)) {
                        resumeWithDelivery(sessionId, owner) { ready, error ->
                            if (ready) request(retried = true) else cb(null, error)
                        }
                    } else {
                        cb(null, msg)
                    }
                    return@call
                }
                val revision = confirmedModeRevision(body, sessionId, requested)
                if (revision == null || (buildRevision != null && revision <= buildRevision) ||
                    sessionId != currentSessionId || !switchGuard.isCurrent(token)
                ) {
                    cb(null, "返回的会话或发送模式不匹配")
                    return@call
                }
                applySnapshot(body)
                if (prepareBuild) request(retried, revision) else cb(revision, "ok")
            }
        }
        request(retried = false)
    }

    /**
     * session/setMode 直接返回快照，不是 subscribe 的 {snapshot: ...}。协议 v1 没有
     * planEnabled 回显：plan 成功由该请求的响应确认，快照各处的权限仍必须都是 build。
     * CoreRuntime 只按 id 分发并判 error；空载荷、标量和不完整的快照都不是确认。
     */
    private fun confirmedModeRevision(
        snapshot: JSONObject,
        sid: String,
        requested: String,
    ): Long? {
        val permission = if (requested == "plan") "build" else requested
        val session = snapshot.optJSONObject("session") ?: return null
        val projection = snapshot.optJSONObject("projection") ?: return null
        val settings = snapshot.optJSONObject("settings") ?: return null
        if (snapshot.has("snapshot") || snapshot.has("sessionId") ||
            session.opt("sessionId") != sid || projection.opt("sessionId") != sid ||
            session.opt("mode") != permission || projection.opt("mode") != permission ||
            settings.optJSONObject("mode")?.opt("current") != permission ||
            settings.optJSONObject("permission")?.opt("mode") != permission
        ) {
            return null
        }
        val revision = snapshot.optJSONObject("runtime")?.opt("stateRevision")
        return (revision as? Number)?.takeIf { it is Int || it is Long }?.toLong()?.takeIf { it >= 0 }
    }

    fun setThoughtLevel(
        value: String,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val sid = currentSessionId
        val owner = liveOwner(sid)
        if (sid == null || owner == null) {
            cb?.invoke(false, "会话未就绪或已切换")
            return
        }
        val params =
            JSONObject()
                .put("sessionId", sid)
                .put("thoughtLevel", value)
                .put("persistAsWorkspaceLastUsed", true)
        runtime.call("session/setThoughtLevel", params) { ok, body ->
            if (!owns(owner)) {
                cb?.invoke(false, "已切换会话")
            } else if (ok) {
                currentThoughtLevel = value
                post { applySnapshot(body) }
                cb?.invoke(true, "ok")
            } else {
                cb?.invoke(false, errMsg(body))
            }
        }
    }

    fun setModel(
        providerId: String,
        modelId: String,
        level: String? = null,
        cb: ((Boolean, String) -> Unit)? = null,
    ) {
        val sid = currentSessionId
        // 还没有会话：选择只记到本地，等创建会话时随 session/create 一起下发。
        if (sid == null) {
            selectModelLocally(providerId, modelId, level)
            cb?.invoke(true, "ok")
            return
        }
        val owner = liveOwner(sid)
        if (owner == null) {
            cb?.invoke(false, "会话未就绪或已切换")
            return
        }
        val lv =
            level
                ?: modelOptions
                    .find { it.providerId == providerId && it.modelId == modelId }
                    ?.let { it.defaultLevel ?: it.levels.firstOrNull()?.value }
                ?: currentThoughtLevel
        if (lv.isNullOrEmpty()) {
            cb?.invoke(false, "该模型未声明推理档位")
            return
        }
        val model =
            JSONObject()
                .put("providerId", providerId)
                .put("modelId", modelId)
                .put("options", JSONObject().put("reasoningLevel", lv))
        val params =
            JSONObject()
                .put("sessionId", sid)
                .put("model", model)
                .put("persistAsWorkspaceLastUsed", true)
        runtime.call("session/setModel", params) { ok, body ->
            if (!owns(owner)) {
                cb?.invoke(false, "已切换会话")
            } else if (ok) {
                rememberSelection(providerId, modelId, lv)
                post { applySnapshot(body) }
                cb?.invoke(true, "ok")
            } else {
                cb?.invoke(false, errMsg(body))
            }
        }
    }

    // ---------------------------------------------------------------- 选择与偏好

    /**
     * 只把模型选择记到本地，不下发内核。
     *
     * 用在新会话尚未创建（或用户刚点新对话）时：真正生效的时机是 session/create，
     * 由 [buildModelSelection] 带上；已有会话时请用 [setModel]。
     */
    fun selectModelLocally(
        providerId: String,
        modelId: String,
        level: String? = null,
    ) {
        rememberSelection(providerId, modelId, level)
        currentModel = Triple(providerId, modelId, level)
        post { notif { onStateChanged() } }
    }

    private fun rememberSelection(
        providerId: String,
        modelId: String,
        level: String?,
    ) {
        prefs
            .edit()
            .putString("last_provider", providerId)
            .putString("last_model", modelId)
            .putString("last_level", level ?: "")
            .apply()
    }

    fun buildModelSelection(): JSONObject? {
        val cur = currentModel
        var p = cur?.first ?: prefs.getString("last_provider", "") ?: ""
        var m = cur?.second ?: prefs.getString("last_model", "") ?: ""
        var lv = cur?.third
        if (p.isEmpty() || m.isEmpty()) {
            // 还没有任何选择记录：从可用模型里取第一个作为候选（首次配置供应商后的场景）
            val first = modelOptions.firstOrNull() ?: return null
            p = first.providerId
            m = first.modelId
            lv = first.defaultLevel ?: first.levels.firstOrNull()?.value
        }
        if (lv.isNullOrEmpty()) {
            lv = currentThoughtLevel
                ?: prefs.getString("last_level", "")?.takeIf { it.isNotEmpty() }
                ?: modelOptions
                    .find { it.providerId == p && it.modelId == m }
                    ?.let { it.defaultLevel ?: it.levels.firstOrNull()?.value }
        }
        val o = JSONObject().put("providerId", p).put("modelId", m)
        if (!lv.isNullOrEmpty()) {
            o.put("options", JSONObject().put("reasoningLevel", lv))
        }
        return o
    }

    /** 应答一条交互式权限请求；allow 为 true 放行，false 拒绝。 */
    fun respondPermission(
        requestId: Any,
        allow: Boolean,
    ) {
        val params = pendingPermissionParams.remove(requestId.toString()) ?: JSONObject()
        respondPermission(requestId, params, allow)
    }

    /**
     * 带协议参数的应答（OCR r8 medium）：暂缓队列可能排队很久，
     * pendingPermissionParams 只留最近 10 条，被逐出后无参重载会退化成
     * 裸 {"decision":"deny"}，丢掉选项专属的拒绝形状（#744）。
     * 调用方持有原始 params 时走这里，不依赖控制器缓存。
     */
    fun respondPermission(
        requestId: Any,
        params: JSONObject,
        allow: Boolean,
    ) {
        pendingPermissionParams.remove(requestId.toString())
        val response =
            (if (allow) findAllowResponse(params) else findDenyResponse(params))
                ?: JSONObject().put("decision", if (allow) "allow" else "deny")
        runtime.respond(requestId, response)
    }

    fun setDefaultMode(protocolMode: String) {
        prefs.edit().putString("default_mode", protocolMode).apply()
    }

    fun defaultMode(): String = prefs.getString("default_mode", "build") ?: "build"

    private fun errMsg(body: JSONObject): String = body.optString("message").ifEmpty { body.toString().take(200) }

    companion object {
        private const val DESKTOP_DELIVERY = "desktop-continuous"

        /** 会话/调用维度 LRU 的上限与确认请求的挂起上限（OCR low #827）：编译期常量。 */
        private const val ATTACHMENT_READ_TIMEOUT_MS = 20_000L
        private const val CHILD_CACHE_LIMIT = 64
        private const val CALL_CACHE_LIMIT = 512
        private const val WORKFLOW_CACHE_LIMIT = 256

        /** 无监听者时确认请求的最长挂起时间；超时按拒绝收尾并落日志（#464）。 */
        private const val DEFERRED_TIMEOUT_MS = 60_000L

        @Volatile
        private var instance: ZController? = null

        fun get(context: Context): ZController =
            instance ?: synchronized(this) {
                instance ?: ZController(context.applicationContext).also { instance = it }
            }
    }
}

/** 发送模式文案与协议值映射。 */
object SendModes {
    val names = arrayOf("Yolo", "Build", "Chat")

    fun toProtocol(uiName: String): String =
        when (uiName) {
            "Yolo" -> "yolo"
            "Chat" -> "plan"
            else -> "build"
        }

    fun toUiIndex(protocolMode: String): Int =
        when (protocolMode) {
            "yolo" -> 0
            "plan" -> 2
            else -> 1
        }
}

internal data class ImagePreviewKey(
    val sid: String,
    val generation: Long,
    val token: Long,
    val epoch: Long,
    val cacheOnly: Boolean,
    val messageId: String,
    val partIndex: Int,
    val identity: String,
    val fallback: String?,
)

private const val IMAGE_CACHE_BYTES = 24 * 1024 * 1024
private const val MAX_INLINE_BYTES = 15 * 1024 * 1024
private const val MAX_PREVIEW_EDGE = 2048
private const val MAX_PREVIEW_PIXELS = MAX_PREVIEW_EDGE * MAX_PREVIEW_EDGE

/** 拒绝非法字符、段中 padding、截断与超限。分块解码，避免对整个 url 做 substring/toByteArray。 */
private suspend fun decodeInlineImage(
    source: ImageSource.Inline,
    current: () -> Boolean,
): ByteArray? {
    val url = source.url
    val count = url.length - source.offset
    if (count <= 0 || count % 4 != 0) return null
    val padding =
        if (url.endsWith("==")) {
            2
        } else if (url.endsWith("=")) {
            1
        } else {
            0
        }
    val size = count / 4 * 3 - padding
    if (size !in 1..MAX_INLINE_BYTES) return null
    if (!current()) return null
    val result =
        try {
            ByteArray(size)
        } catch (_: OutOfMemoryError) {
            return null
        }
    var written = 0
    val decoder = Base64.getDecoder()
    for (start in source.offset until url.length step IMAGE_CHUNK_CHARS) {
        currentCoroutineContext().ensureActive()
        if (!current()) return null
        val end = minOf(start + IMAGE_CHUNK_CHARS, url.length)
        val chunk =
            try {
                decoder.decode(url.substring(start, end))
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (chunk.size != minOf(IMAGE_CHUNK_CHARS / 4 * 3, size - written)) return null
        chunk.copyInto(result, written)
        written += chunk.size
    }
    return result.takeIf { written == size }
}

/** 以实际图片头为准，先卡源图（64 Mi 像素）再卡目标；长条图、取整和乘法溢出都要考虑。 */
internal fun previewSampleSize(
    width: Int,
    height: Int,
    targetPx: Int,
): Int? {
    if (targetPx <= 0 || width !in 1..32768 || height !in 1..32768 || width.toLong() * height > 64L * 1024 * 1024) return null
    val edge = (targetPx.coerceAtMost(MAX_PREVIEW_EDGE) * 2).coerceAtMost(MAX_PREVIEW_EDGE)
    var sample = 1
    while (maxOf(width, height) > edge * sample) sample *= 2
    return sample
}

private suspend fun decodeImagePreview(
    bytes: ByteArray?,
    path: String?,
    targetPx: Int,
): Bitmap? {
    currentCoroutineContext().ensureActive()
    if (bytes == null && path == null) return null

    fun decode(options: BitmapFactory.Options): Bitmap? =
        if (bytes != null) {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } else {
            BitmapFactory.decodeFile(path, options)
        }
    return try {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(options)
        options.inSampleSize = previewSampleSize(options.outWidth, options.outHeight, targetPx) ?: return null
        options.inJustDecodeBounds = false
        options.inScaled = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        currentCoroutineContext().ensureActive()
        val bitmap = decode(options) ?: return null
        if (bitmap.allocationByteCount > MAX_PREVIEW_PIXELS * 4) {
            bitmap.recycle()
            null
        } else {
            bitmap
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: RuntimeException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

private const val TAIL_ROWS = 32
private const val MAX_STREAM_ID_LENGTH = 1024

/**
 * 主线程持有，一份租约一份投影。只有带水位的 read 能作前缀；session/messages 不带水位，
 * 可能领先也可能落后于通知，仅更新持久化行，不能覆盖或再追加到这里。
 */
internal class StreamProjection(
    private val budget: StreamBudget = StreamBudget(),
) {
    val text = HashMap<String, StringBuilder>()
    val reasoning = HashMap<String, StringBuilder>()
    private var prefixes = emptyList<ZMessage>()
    private var watermark = -1L
    val exhausted: Boolean get() = budget.exhausted

    fun reset(
        history: List<ZMessage> = emptyList(),
        seq: Long = -1L,
    ) {
        text.clear()
        reasoning.clear()
        watermark = seq
        // 只借用当前回合的快照尾窗。首个增量到达时才按通道复制并计入共享预算。
        prefixes = if (seq < 0) emptyList() else history.takeLast(TAIL_ROWS).takeLastWhile { it.role != "user" }
    }

    fun append(
        id: String,
        delta: String,
        isReasoning: Boolean,
        seq: Long,
    ): Boolean {
        val channel = if (isReasoning) reasoning else text
        var buffer = channel[id]
        if (!budget.accept(delta, id, id !in text && id !in reasoning)) return false
        if (buffer == null) {
            buffer = StringBuilder()
            if (watermark >= 0 && seq > watermark) {
                val prefix = prefixes.lastOrNull { it.role == "assistant" && it.id == id }
                for (part in prefix?.parts.orEmpty()) {
                    val value =
                        when {
                            isReasoning && part is ZPart.Reasoning -> part.text
                            !isReasoning && part is ZPart.Text -> part.text
                            else -> continue
                        }
                    if (!budget.accept(value, id, false)) return false
                    buffer.append(value)
                }
            }
            channel[id] = buffer
        }
        buffer.append(delta)
        return true
    }
}

/** 文本和推理共享 UI owner 字节预算，换 messageId 也不能绕过。整笔接受或拒绝，不切坏 UTF-8。 */
internal class StreamBudget(
    private val limit: Int = 8 * 1024 * 1024,
) {
    private var used = 0
    var exhausted = false
        private set

    private fun exhaust(): Boolean {
        exhausted = true
        return false
    }

    fun accept(
        text: String,
        id: String,
        newRow: Boolean,
    ): Boolean {
        if (exhausted || id.length > MAX_STREAM_ID_LENGTH) return false
        if (text.length > limit - used) return exhaust()
        var bytes = if (newRow) 256 + id.toByteArray().size else 0
        var index = 0
        while (index < text.length) {
            val point = text.codePointAt(index)
            bytes +=
                when {
                    point < 0x80 -> 1
                    point < 0x800 -> 2
                    point < 0x10000 -> 3
                    else -> 4
                }
            if (bytes > limit - used) return exhaust()
            index += Character.charCount(point)
        }
        used += bytes
        return true
    }
}

/** 短页是完整历史；满页须有稳定重叠点，否则由调用者回退重建，绝不猜测消息顺序。 */
internal fun mergeMessageTail(
    previous: List<ZMessage>,
    tail: List<ZMessage>,
    limit: Int,
): MutableList<ZMessage>? {
    if (tail.size < limit) return tail.toMutableList()
    if (tail.size != limit || tail.any { it.id.startsWith("synthetic-") }) return null
    val anchor = previous.indexOfLast { it.id == tail.first().id }
    if (anchor < 0) return null
    val overlap = previous.size - anchor
    if (overlap > tail.size || (0 until overlap).any { previous[anchor + it].id != tail[it].id }) return null
    val ids = tail.mapTo(hashSetOf()) { it.id }
    if (ids.size != tail.size) return null
    val result = ArrayList<ZMessage>(anchor + tail.size)
    for (index in 0 until anchor) {
        if (previous[index].id in ids) return null
        result += previous[index]
    }
    result.addAll(tail)
    return result
}
