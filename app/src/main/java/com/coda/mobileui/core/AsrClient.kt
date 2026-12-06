package com.coda.mobileui.core

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * ASR 的统一入口。
 *
 * 之前调用方要自己判断「这个供应商支不支持实时」、自己 new Recorder、
 * 自己在 Thread 里 stop/上传、自己 postToUi，每种模式一套流程，
 * 设置页里那段代码就是这么长起来的。这里把差异收进内部，
 * 对外只有两条路径：
 *
 *   · [transcribe]       录完再识别（非流式）。内部自己开录音、收尾、上传。
 *   · [transcribeStream] 边说边出字（流式）。返回 Flow，边发中间结果边读。
 *
 * 两者都自动处理：权限检查 → 录音 → 分发到内置豆包或 OpenAI 兼容端点 → 清理。
 * 调用方只需要给一个 Provider 和一个协程作用域。
 *
 * 线程约定：所有 suspend 函数内部自己切 Dispatchers.IO，调用方可以在主线程直接调。
 * 生命周期约定：[close] 会取消本 client 派生的全部任务并释放麦克风。
 */
class AsrClient(
    private val ctx: Context,
    /** 默认语言。中文场景显式给 zh，避免 whisper 类模型自己猜。 */
    private val defaultLanguage: String = "zh",
) {
    companion object {
        private const val TAG = "AsrClient"

        /**
         * 自动收尾时等待最终片段的宽限。
         *
         * Doubao 的 final 在 finish() 内同步送达，这段等待主要为将来可能出现
         * 异步实现留余量（OCR low #827）。
         */
        private const val FINAL_CHUNK_GRACE_MS = 800L

        /**
         * 一次性拿到「当前配置里第一个可用的 ASR 供应商」。
         *
         * 大部分调用方并不关心具体用哪个，只想「把这段音转成字」。
         * 内置豆包永远存在且免配置，所以这里至少不会返回 null。
         */
        fun defaultProvider(ctx: Context): ProviderStore.Provider? =
            ProviderStore.load(ctx).firstOrNull { it.kind == ProviderStore.ProviderKind.ASR }
    }

    /**
     * 本 client 派生的任务都挂在这个 scope 下，close() 一锅端。
     *
     * OCR #819：close() 是终态，之后所有入口都拒绝——没有必要也不应该再换新
     * scope（旧写法从 IO 线程重赋值一个无同步的 var，还每次 close 泄漏一个
     * 永不取消的 SupervisorJob）。固定 val，close 只取消不替换。
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 已关闭标记。
     *
     * close() 会取消 scope，录音器与流会话都已释放，
     * 复用同一实例的语义并不明确。入口显式拒绝，比「调用不报错但永远不回调」好排查（#181）。
     */
    @Volatile
    private var closed = false

    /** 同一时刻只允许一个录音，避免两个测试抢麦克风。 */
    private val busy = AtomicBoolean(false)

    /**
     * 保护 [activeRecorder] / [activeLive] 的锁。
     *
     * 这两个句柄会在不同线程与协程上读写：登记方是 transcribe / transcribeStream 的 IO 线程，
     * 取走方是 finishStream / stopRecording / close 与 awaitClose，各自跑在自己的协程里。
     * 不加锁时可能读到旧值（close 取不到会话，麦克风/连接泄漏），也可能同一会话被关两次。
     */
    private val sessionLock = Any()

    /** 当前录音器。读写都持 [sessionLock]，避免跨线程看到旧值。 */
    private var activeRecorder: AsrTester.Recorder? = null
        get() = synchronized(sessionLock) { field }
        set(value) {
            synchronized(sessionLock) { field = value }
        }

    /** 当前实时会话。读写都持 [sessionLock]，避免跨线程看到旧值。 */
    private var activeLive: AsrTester.LiveAsr? = null
        get() = synchronized(sessionLock) { field }
        set(value) {
            synchronized(sessionLock) { field = value }
        }

    /** 一次识别的方式。 */
    enum class Mode {
        /** 录完再识别。所有供应商都支持。 */
        ONESHOT,

        /** 边说边出字。只有内置豆包支持（它的协议本身就是流式）。 */
        STREAMING,
    }

    /** 流式识别产出的一个片段。 */
    data class Chunk(
        /** 本片段的文本。 */
        val text: String,
        /**
         * 是否为最终结果。
         *
         * 中间结果会反复刷新同一句（例如「今天」→「今天天气」），
         * 最终结果才是定稿。展示时通常把中间结果覆盖显示、最终结果追加。
         */
        val isFinal: Boolean,
        /** 中间结果的序号，用于让调用方知道该覆盖还是追加。 */
        val segmentIndex: Int,
    )

    /** 这条供应商能不能走流式。 */
    fun supportsStreaming(provider: ProviderStore.Provider): Boolean = AsrTester.realtimeSupported(provider)

    /** 这条供应商目前是否可用（有没有模型、端点是否填了）。 */
    fun describe(provider: ProviderStore.Provider): String = AsrTester.endpointLabel(provider)

    // ------------------------------------------------------------ 非流式

    /**
     * 录完再识别：录音 [maxMs] 毫秒后自动停止并转写，或者由 [stopSignal] 提前结束。
     *
     * 实现上不是「调用方停止录音再调转写」，而是把录音也收进来——
     * 这样调用方不用管 Recorder 的生命周期，也不用管麦克风在异常路径下没释放。
     *
     * [onRecording] 在录音真正开始时回调一次，方便界面切到「录音中」状态。
     * [stopSignal] 由调用方提供：它 complete 时立即停止录音并开始转写。
     */
    suspend fun transcribe(
        provider: ProviderStore.Provider,
        model: String = provider.models.firstOrNull().orEmpty(),
        maxMs: Long = AsrTester.MAX_RECORD_MS.toLong(),
        onRecording: ((recorder: AsrTester.Recorder) -> Unit)? = null,
        stopSignal: kotlinx.coroutines.CompletableDeferred<Unit>,
    ): AsrTester.Result =
        withContext(Dispatchers.IO) {
            if (closed) {
                AppLog.w(TAG, "transcribe 被拒：客户端已关闭，请新建实例")
                return@withContext AsrTester.Result.Fail("语音客户端已关闭，请重新进入页面")
            }
            if (!acquire()) {
                AppLog.i(TAG, "transcribe 被拒：已有一次识别在进行")
                return@withContext AsrTester.Result.Fail("已有一次识别在进行")
            }
            // acquire 之后再查一次：close() 可能恰好落在上面那次检查与这里之间。
            // 此后再去开麦，录音器不属于 scope，close() 取消不到它，麦克风会一直占着。
            if (closed) {
                release()
                AppLog.w(TAG, "transcribe 被拒：客户端在启动前已关闭，请新建实例")
                return@withContext AsrTester.Result.Fail("语音客户端已关闭，请重新进入页面")
            }
            val recorder = AsrTester.Recorder(ctx)
            val startedAt = System.currentTimeMillis()
            try {
                AppLog.i(TAG, "开始录音：provider=${provider.id} model=$model 上限=${maxMs}ms lang=$defaultLanguage")
                if (!recorder.start()) {
                    AppLog.i(TAG, "录音启动失败：麦克风不可用（provider=${provider.id}）")
                    return@withContext AsrTester.Result.Fail("麦克风打不开（被其他应用占用，或系统禁止录音）")
                }
                activeRecorder = recorder
                onRecording?.invoke(recorder)
                // 等到调用方喊停，最长 maxMs。超时也当作正常结束——
                // 用户说完不说话不代表这次识别失败，手上这段音频仍然要转。
                val stopped = withTimeoutOrNull(maxMs) { stopSignal.await() }
                AppLog.i(
                    TAG,
                    if (stopped == null) "录音到达上限自动结束：${maxMs}ms" else "收到停止信号，录音结束",
                )
                val file = recorder.stop()
                clearRecorderIf(recorder)
                if (file == null) {
                    AppLog.i(TAG, "录音文件无效（过短或没采到声音），放弃转写")
                    return@withContext AsrTester.Result.Fail("录音太短或没采到声音，请说满一秒再停")
                }
                AppLog.i(TAG, "录音完成：${file.length()}B 耗时=${System.currentTimeMillis() - startedAt}ms，开始转写")
                val result = AsrTester.transcribe(provider, file, model, defaultLanguage)
                when (result) {
                    is AsrTester.Result.Ok -> {
                        AppLog.i(
                            TAG,
                            "转写成功：${result.text.length} 字，总耗时=${System.currentTimeMillis() - startedAt}ms",
                        )
                    }

                    is AsrTester.Result.Fail -> {
                        AppLog.i(TAG, "转写失败：${result.reason}")
                    }
                }
                result
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 取消是控制流，不是一次失败：清理后必须原样抛回上层。
                throw e
            } catch (e: Throwable) {
                AppLog.i(TAG, "transcribe 异常：${e.javaClass.simpleName}: ${e.message}")
                AsrTester.Result.Fail("${e.javaClass.simpleName}: ${e.message}")
            } finally {
                // 取消本地引用而不是重读共享字段：stopRecording() 可能已经把字段清掉了，
                // 再读字段就会漏掉这个仍在占麦克风的录音器。
                runCatching { recorder.cancel() }
                clearRecorderIf(recorder)
                release()
                AppLog.i(TAG, "transcribe 结束，已释放资源")
            }
        }

    /**
     * 不用外部信号的非流式识别：录满 [maxMs] 自动结束。
     *
     * 这是「只想快速验一下配置」时最短的一条调用。
     */
    suspend fun transcribeFor(
        provider: ProviderStore.Provider,
        model: String = provider.models.firstOrNull().orEmpty(),
        maxMs: Long = 8_000,
    ): AsrTester.Result {
        val stop = CompletableDeferred<Unit>()
        // 到点自动放行。用 scope 而不是当前协程，避免把 await 卡在主流程上。
        val timer =
            scope.launch {
                delay(maxMs)
                stop.complete(Unit)
            }
        try {
            // 外层给的超时要比内层略长：内层到点正常结束录音并转写，
            // 外层只是兜底，不能抢先掐掉——否则手上这段音频白录。
            return transcribe(provider, model, maxMs + 3_000, stopSignal = stop)
        } finally {
            // 提前返回时别把计时任务留到 maxMs 之后。
            timer.cancel()
        }
    }

    // ------------------------------------------------------------ 流式

    /**
     * 边说边出字。
     *
     * 返回冷流：collect 时才开始建连与开麦，取消 collect 即停止录音并关闭会话。
     * 中间结果与最终结果都通过 [Chunk] 发出，[Chunk.isFinal] 区分。
     *
     * 只有 [supportsStreaming] 为 true 的供应商能走这条；否则立即抛
     * [IllegalStateException]，让调用方在 UI 上提前把入口隐藏。
     */
    fun transcribeStream(
        provider: ProviderStore.Provider,
        maxMs: Long = AsrTester.MAX_RECORD_MS.toLong(),
    ): Flow<Chunk> =
        callbackFlow {
            if (closed) {
                close(IllegalStateException("语音客户端已关闭，请重新进入页面"))
                return@callbackFlow
            }
            require(supportsStreaming(provider)) {
                "供应商 ${provider.name} 不支持流式识别，请用非流式"
            }
            if (!acquire()) {
                AppLog.i(TAG, "transcribeStream 被拒：已有一次识别在进行")
                close(IllegalStateException("已有一次识别在进行"))
                return@callbackFlow
            }
            // acquire 之后再查一次：close() 可能恰好落在上面那次检查与这里之间。
            // 此后再建 WebSocket / 开麦，这些资源不属于 scope，close() 取消不到，
            // 麦克风与连接会一直占着。还回门闩再终止流。
            if (closed) {
                release()
                AppLog.w(TAG, "transcribeStream 被拒：客户端在启动前已关闭，请新建实例")
                close(IllegalStateException("语音客户端已关闭，请重新进入页面"))
                return@callbackFlow
            }
            val startedAt = System.currentTimeMillis()
            AppLog.i(TAG, "流式识别开始：provider=${provider.id} 上限=${maxMs}ms")
            // segmentIndex 每遇到一次最终结果就 +1，中间结果沿用当前序号。
            // 用 Atomic 而不是普通局部变量：onText 回调可能来自录音线程，也可能来自
            // finish() 所在的协程线程，普通变量跨线程读不保证可见（会读到旧的段号）。
            val segment = AtomicInteger(0)
            val chunkCount = AtomicInteger(0)
            val finalCount = AtomicInteger(0)
            // 建会话这一步本身也可能抛（端点/URI 拼装异常等）。此时 busy 已被 acquire() 置位、
            // awaitClose 还没注册，异常一旦逃出 callbackFlow，本实例之后所有识别都会被
            // 「已有一次识别在进行」永久拒绝。所以必须在这里还回门闩再终止流。
            val live =
                try {
                    AsrTester.openLive { text, isFinal ->
                        val seg = segment.get()
                        if (isFinal) finalCount.incrementAndGet()
                        val count = chunkCount.incrementAndGet()
                        // 每个片段都记一行，用来判断「服务端到底给了多少帧、有没有最终结果」。
                        AppLog.i(
                            TAG,
                            "流式片段 #$count final=$isFinal seg=$seg len=${text.length} text=${text.take(60)}",
                        )
                        val sent = trySend(Chunk(text, isFinal, seg))
                        if (sent.isFailure) {
                            // OCR #819：已配合 .buffer(UNLIMITED)，正常情况下通道不会满；
                            // 仍失败只剩「流已关闭」一种原因，留日志便于定位。
                            AppLog.w(TAG, "流式片段发送失败：final=$isFinal len=${text.length} ${sent.exceptionOrNull()?.message}")
                        }
                        if (isFinal) {
                            // 递增放在发送之后：最终片段仍保留本段的序号，下一段的中间结果
                            // 才用 index + 1。否则定稿会被下一段的第一条中间结果按同号覆盖。
                            segment.incrementAndGet()
                        }
                    }
                } catch (e: Throwable) {
                    AppLog.w(TAG, "流式会话创建失败：${e.javaClass.simpleName}: ${e.message}")
                    release()
                    close(AsrClient.LiveError("实时连接创建失败：${e.message ?: e.javaClass.simpleName}", e))
                    return@callbackFlow
                }
            try {
                // 显式指定 IO：建连要从豆包首页拉游客身份，是同步网络请求。
                // 只靠整个 Flow 末尾的 flowOn 不够保险——真机上报过
                // NetworkOnMainThreadException（bootstrapGuest 的 execute() 落在主线程），
                // 这里把边界写死，不依赖 collect 方的调度器。
                withContext(Dispatchers.IO) { live.start() }
                AppLog.i(TAG, "流式会话已建立，耗时=${System.currentTimeMillis() - startedAt}ms")
            } catch (e: kotlinx.coroutines.CancellationException) {
                clearLiveIf(live)
                runCatching { live.cancel() }
                release()
                throw e
            } catch (e: Throwable) {
                AppLog.i(TAG, "流式建连失败：${e.javaClass.simpleName}: ${e.message}")
                clearLiveIf(live)
                live.cancel()
                release()
                close(AsrClient.LiveError("实时连接失败：${e.message ?: e.javaClass.simpleName}", e))
                return@callbackFlow
            }
            activeLive = live
            val recorder = AsrTester.Recorder(ctx)
            val recorderStarted =
                try {
                    withContext(Dispatchers.IO) {
                        recorder.start { pcm -> live.feed(pcm) }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // 启动窗口内被取消：awaitClose 还没注册，必须在这里自己清理。
                    clearLiveIf(live)
                    runCatching { live.cancel() }
                    runCatching { recorder.cancel() }
                    release()
                    throw e
                } catch (e: Throwable) {
                    AppLog.w(TAG, "流式录音启动异常：${e.message}")
                    false
                }
            if (!recorderStarted) {
                AppLog.i(TAG, "流式识别录音启动失败：麦克风不可用")
                live.cancel()
                clearLiveIf(live)
                release()
                close(AsrClient.LiveError("麦克风打不开（被其他应用占用，或系统禁止录音）", null))
                return@callbackFlow
            }
            AppLog.i(TAG, "流式录音已开始")
            activeRecorder = recorder
            // 到上限自动收尾，避免用户忘记点结束一路录下去。
            val timeoutJob: Job =
                launch {
                    delay(maxMs)
                    AppLog.i(TAG, "流式识别到达上限 ${maxMs}ms，自动收尾")
                    runCatching { recorder.stop() }
                    runCatching { live.finish() }
                    // 留一段时间等最终片段送达再关闭通道（OCR low #827）：
                    // Doubao 的 final 其实在 finish() 内同步送达，这段等待主要是
                    // 为将来可能出现异步实现留的余量，因此抽成具名常量便于调整。
                    delay(FINAL_CHUNK_GRACE_MS)
                    close()
                }
            awaitClose {
                AppLog.i(
                    TAG,
                    "流式识别收尾：片段=${chunkCount.get()} 最终段=${finalCount.get()} 总耗时=${System.currentTimeMillis() - startedAt}ms",
                )
                timeoutJob.cancel()
                runCatching { recorder.stop() }
                runCatching { live.cancel() }
                // 只清理属于这次会话的共享字段：不能把新会话刚设好的引用置空。
                clearRecorderIf(recorder)
                clearLiveIf(live)
                release()
            }
        }
            // OCR #819：callbackFlow 默认 64 元素缓冲，慢 collector 会把 isFinal=true
            // 的定稿片段挤掉、转写被截断。ASR 片段低频且小，改无限缓冲保证定稿必达。
            .buffer(kotlinx.coroutines.channels.Channel.UNLIMITED)
            .flowOn(Dispatchers.IO)

    /**
     * 流式识别的收尾：把已录到的内容收干净，返回拼好的全文。
     *
     * collect 提前结束时由 [transcribeStream] 内部处理；这个方法给
     * 「用户主动点结束」的场景用——先 stopRecording()，再拿全文。
     */
    suspend fun finishStream(): String? =
        withContext(Dispatchers.IO) {
            // 原子摘走句柄：两个并发 finishStream 只有一个能拿到，finish() 不会被调两次。
            val live = takeLive() ?: return@withContext null
            takeRecorder()?.let { runCatching { it.stop() } }
            // LiveAsr.finish() 返回的是 AsrTester.Result（Ok/Fail），不是 String。
            // 这里只关心全文，失败就返回 null，让调用方保留已显示的内容。
            val text =
                runCatching { live.finish() }
                    .getOrNull()
                    ?.let { (it as? AsrTester.Result.Ok)?.text }
            if (text == null) {
                // finish() 抛异常或没拿到定稿时，会话已经从 this 摘掉，close() 也找不到它；
                // 这里必须自己关连接，否则 socket/麦克风会话没人收（不能只指望 awaitClose）。
                runCatching { live.cancel() }
            }
            // 不在这里 release：Flow 仍持有这次会话，等 awaitClose 收尾后再释放，
            // 否则新会话能通过 acquire，旧 Flow 退出时还会拆掉新会话的资源。
            text
        }

    /** 主动停止当前录音（实时模式下让服务端尽快给最终结果）。 */
    suspend fun stopRecording() =
        withContext(Dispatchers.IO) {
            takeRecorder()?.let { runCatching { it.stop() } }
        }

    /**
     * 取消一切：停止录音、关会话、取消本 client 派生的全部任务。
     * 页面销毁时必须调用，否则麦克风会被一直占用。
     *
     * **终态操作**：调用后本实例不可复用，transcribe / transcribeStream 会明确拒绝（#181）。
     */
    suspend fun close() =
        withContext(Dispatchers.IO) {
            closed = true
            // 原子取走再取消：避免与新会话登记互相覆盖，也保证同一会话只关一次。
            takeRecorder()?.let { runCatching { it.cancel() } }
            takeLive()?.let { runCatching { it.cancel() } }
            // OCR #819：终态语义下不再换新 scope——closed=true 后 transcribe/
            // transcribeStream 都先拒绝，transcribeFor 的计时协程没有服务对象；
            // 取消即可，换新只会留下没人取消的孤儿 Job。
            scope.coroutineContext[Job]?.cancelAndJoin()
            release()
            Unit
        }

    // ------------------------------------------------------------ 内部

    private fun acquire(): Boolean = busy.compareAndSet(false, true)

    private fun release() {
        busy.set(false)
    }

    /** 原子取走当前录音器，保证并发 stop/cancel 只有一个调用方拿到它。 */
    private fun takeRecorder(): AsrTester.Recorder? =
        synchronized(sessionLock) {
            val recorder = activeRecorder
            activeRecorder = null
            recorder
        }

    /** 原子取走当前实时会话，保证并发 finishStream 只有一个能拿到它。 */
    private fun takeLive(): AsrTester.LiveAsr? =
        synchronized(sessionLock) {
            val live = activeLive
            activeLive = null
            live
        }

    /** 仅当字段仍指向 [expect] 时才清空：不能把新会话刚登记好的引用误清。 */
    private fun clearRecorderIf(expect: AsrTester.Recorder) {
        synchronized(sessionLock) {
            if (activeRecorder === expect) activeRecorder = null
        }
    }

    /** 同 [clearRecorderIf]，针对实时会话。 */
    private fun clearLiveIf(expect: AsrTester.LiveAsr) {
        synchronized(sessionLock) {
            if (activeLive === expect) activeLive = null
        }
    }

    /** 流式识别的业务异常，带上可读原因。 */
    class LiveError(
        message: String,
        cause: Throwable?,
    ) : Exception(message, cause)

    // 「only one companion object」——同类里第二个 companion 是非法的，
    // 所以这里并进文件顶部那个 private companion object。
}
