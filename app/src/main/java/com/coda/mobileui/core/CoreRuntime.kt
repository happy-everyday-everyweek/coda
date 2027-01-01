package com.coda.mobileui.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.coda.mobileui.ext.Extensions
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * 核心进程运行环境：载荷解包、app-server 启动（NDJSON over stdio）、
 * 请求/响应关联、反向请求默认应答、日志落盘。
 */
class CoreRuntime internal constructor(
    private val ctx: Context,
    private val processFactory: (() -> Process)?,
    private val healthTimeoutMs: Long = 15_000L,
) {
    constructor(ctx: Context) : this(ctx, null)

    interface Events {
        /** 服务端通知（无 id）。 */
        fun onNotification(
            method: String,
            params: JSONObject,
        ) {}

        /** 进程退出。 */
        fun onExit(code: Int) {}

        /**
         * 需要 UI 决策的反向请求（权限/用户输入）。
         * 返回 true 表示上层会稍后调用 respond()，默认应答被跳过。
         */
        fun onInteractiveReverse(
            requestId: Any,
            method: String,
            params: JSONObject,
        ): Boolean = false
    }

    @Volatile
    var events: Events? = null

    // 生命周期字段会被启动/停止/等待线程与任意调用线程读写（isRunning、isStarting、call），
    // 没有共同锁时必须 @Volatile，否则调用方可能看到过期状态（进程还活着却 isRunning=false）。
    @Volatile
    private var process: Process? = null

    @Volatile
    private var writer: OutputStreamWriter? = null

    private val startLock = Any()

    // 每代一条写队列。队列与 pending 的登记/退役由 startLock 保护，锁内绝不写管道。
    private var writeQueue: ThreadPoolExecutor? = null
    private var healthy = false

    @Volatile
    private var verifyOnRetry = false

    @Volatile
    private var starting = false

    /** 每次真正启动、显式停核或意外退出都会换代。后台解析与延迟任务也必须持有此凭据。 */
    @Volatile
    internal var generation = 0L
        private set

    private class Health(
        val key: String,
        val deadline: Long,
    ) {
        val done = CountDownLatch(1)
        var accepted = false
    }

    private var handshake: Health? = null

    /** 正在退出的旧进程：stopCore 已清掉运行引用但进程尚未确认死亡，start() 等它退干净再拉新进程。 */
    @Volatile
    private var dying: Process? = null

    private val startObservers = mutableListOf<(Boolean, String) -> Unit>()

    private val nextId = AtomicInteger(1)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending =
        PendingRpc(mainHandler::postDelayed, mainHandler::removeCallbacks) { key ->
            synchronized(startLock) { failPending(key, "内核请求超时") }
        }

    lateinit var coreDir: File
        private set
    lateinit var homeDir: File
        private set
    lateinit var dataDir: File
        private set
    lateinit var storageDir: File
        private set
    lateinit var tmpDir: File
        private set
    lateinit var workDir: File
        private set
    lateinit var localLogDir: File
        private set
    var extLogDir: File? = null
        private set

    private val logLock = Object()
    private val logBuf = StringBuilder()

    @Volatile
    private var logFile: File? = null

    /** 日志落盘走后台批量写，不在调用线程（可能是主线程）上同步 IO。 */
    @Volatile
    private var logWriter: LogSink? = null

    val isRunning: Boolean
        get() = synchronized(startLock) { !starting && writer != null && process?.isAlive == true }

    /** 是否正在启动（启动线程运行中，覆盖解包与进程拉起阶段）。 */
    val isStarting: Boolean
        get() = starting

    // ---------------------------------------------------------------- 目录与解包

    fun initDirs() {
        val files = ctx.filesDir
        coreDir = File(files, "core")
        homeDir = File(files, "home")
        dataDir = File(files, "zcode-data")
        storageDir = File(files, "zcode-storage")
        tmpDir = File(files, "tmp")
        workDir = File(files, "work")
        localLogDir = File(files, "run-logs")
        for (d in listOf(coreDir, homeDir, dataDir, storageDir, tmpDir, workDir, localLogDir)) d.mkdirs()
        try {
            val ext = ctx.getExternalMediaDirs()
            if (ext != null && ext.isNotEmpty() && ext[0] != null) {
                extLogDir = File(ext[0], "logs").apply { mkdirs() }
            }
        } catch (_: Throwable) {
        }
    }

    /** 清单来自签名 APK；不能用解析成功的半份清单验收整套载荷。 */
    private val payloadManifest by lazy {
        val names = mutableSetOf("zcode", "zcode.cjs", "node", "rg", "provider/zcode-builtin.json")

        fun libraries(path: String) {
            for (entry in ctx.assets.list("core/$path").orEmpty()) {
                if (".so" in entry) names += "$path/$entry" else libraries("$path/$entry")
            }
        }
        libraries("lib")
        check("lib/libz.so.1" in names)
        val manifest =
            try {
                ctx.assets.open(PAYLOAD_MANIFEST)
            } catch (_: FileNotFoundException) {
                null
            }
        val files =
            if (manifest != null) {
                manifest.bufferedReader().useLines { parsePayloadManifest(it, names) }
            } else {
                // 直接从源码构建的 APK 可能没有生成 payload.txt；不要每次冷启动都读完所有资产。
                localPayloadManifest(File(ctx.cacheDir, "core-payload.txt"), File(ctx.applicationInfo.sourceDir), names) {
                    ctx.assets.open("core/$it")
                }
            }
        check(files.getValue("zcode").first > 10_000_000L)
        files
    }

    fun ensureExtracted(): Boolean {
        if (!::coreDir.isInitialized) initDirs()
        return try {
            CorePayload(coreDir, { ctx.assets.open("core/$it") }, ::log).install(payloadManifest, verifyOnRetry)
        } catch (e: Exception) {
            log("!! 载荷清单或解包失败: $e")
            false
        }
    }

    // ---------------------------------------------------------------- 启动/停止

    /** 启动 app-server；并发调用只会启动一次，结果通知所有等待者。 */
    fun start(onResult: (Boolean, String) -> Unit) {
        val gen =
            synchronized(startLock) {
                if (isRunning) return@synchronized null
                startObservers.add(onResult)
                if (starting) return
                starting = true
                // 上代可能已退出但 wait 线程尚未清理。不可让旧回调或旧队列混入下一代。
                process?.let { if (it.isAlive) dying = it }
                process = null
                retireWriter("核心进程已退出")
                ++generation
            }
        if (gen == null) {
            onResult(true, "已在运行")
            return
        }
        thread(name = "zcore-start") {
            fun launch(): Process {
                log(
                    "[core] start #$gen 来源: " +
                        Throwable().stackTrace.take(7).joinToString(" < ") {
                            "${it.className.substringAfterLast('.')}.${it.methodName}"
                        },
                )
                initDirs()
                // 未完成导入的回滚（#1107）必须排在内核启动之前：导入是边解压边覆盖，
                // 被强杀时数据停在半截状态，内核一旦读到就再没有机会纠正。
                // 这里已经是后台线程，且是拉起内核前的唯一必经点。
                //
                // 回滚本身是一次完整的导入（解包、校验、写回），耗时以分钟计，
                // 所以放在 openLogFile 之后——否则这段时间磁盘上没有任何日志痕迹，
                // 正好和下面「解包排在日志后面」那条理由相冲突。
                // 必须记下异常：这里吞掉的话，「回滚根本没跑」在最需要它的时候
                // （数据半截、内核即将读到）不会有任何痕迹，只能事后靠猜。
                // 日志文件在解包之前就建好：解包要释放并校验两百多 MB，耗时以分钟计，
                // 排在它后面的话这段时间在磁盘上没有任何痕迹，出事只能靠猜。
                openLogFile()
                val recovered =
                    runCatching { BackupRollback.recoverPending(ctx) }
                        .onFailure {
                            AppLog.w("Kernel", "启动回滚异常：${it.javaClass.simpleName}: ${it.message}")
                        }.getOrDefault(false)
                // 回滚失败（返回 false 或抛错）且回滚点仍是「可重试」的一份
                // （包与元信息完整、尚未打完成标记）：数据处于半截状态。这里必须
                // 让启动停下——内核一旦读到就会继续写（往半恢复的数据库里建会话
                // 等），把保留下来的那份回滚点也一起作废，下次再想恢复就回不到
                // 一致状态了。宁可这次起不来，等下次启动在数据未被内核触碰前
                // 重试回滚。
                //
                // 也不用「磁盘上有没有包」这种宽泛判断：残局（包在、元信息读不出）
                // 不是可重试点，recoverPending 设计上永不对它重试——拿它拦启动
                // 应用就会永远起不来，「请重启应用重试」也永远无效。残局走到
                // 这里时按正常启动，用户会在界面上看到 rememberNotice 的告知。
                check(recovered || !BackupRollback.isPendingRetryable(ctx)) {
                    "上次导入未完成，自动回滚失败；请重启应用重试"
                }
                val linux = LinuxEnv(ctx)
                val (extracted, linuxReady) =
                    prepareRuntimeFiles(::ensureExtracted) {
                        try {
                            linux.ensureReady { log("[linux] $it") }
                        } catch (t: Throwable) {
                            log("!! Linux 环境装配异常: $t")
                            false
                        }
                    }
                check(extracted) { "载荷解包失败" }
                check(generation == gen) { "已停止" }
                val declaredZcode = payloadManifest["zcode"]
                log(
                    "[core] 内核二进制=" + File(coreDir, "zcode").length() + "B 载荷戳记=" +
                        runCatching { File(coreDir, ".ready").bufferedReader().use { it.readLine() } }.getOrNull() +
                        " 清单=" + (
                            declaredZcode?.let { "${it.first}B/${it.second.take(12)}" } ?: "无"
                        ),
                )
                // 只启动正式服务，首个成功响应即健康证据。额外拉一次 SEA 也会解包 runtime tools。
                val cmd = listOf(File(coreDir, "zcode").absolutePath, "app-server", "--stdio")
                val pb = ProcessBuilder(cmd)
                pb.directory(workDir)
                pb.redirectErrorStream(false)
                val env = pb.environment()
                env["PATH"] = "/system/bin:/system/xbin:/vendor/bin:/product/bin"
                // 内核二进制带着 Termux 的默认 openssl.cnf 路径，应用无权读取；
                // 显式指向空配置，避免 OpenSSL 在启动阶段直接退出（code 13）。
                env["OPENSSL_CONF"] = "/dev/null"
                env["TERM"] = "xterm-256color"
                env["LANG"] = "C.UTF-8"
                // 终端由内置 Linux 环境提供：随包携带的 PRoot 引导集加 Alpine 根文件系统，
                // 首次装配完成后，每次开终端只是 execve(proot)。
                // 装配或自检失败时退回拓展声明的终端，保证终端面板不会因为环境问题整体不可用。
                if (linuxReady) {
                    linux.syncGitHubCredentials()
                    for ((key, value) in linux.env()) env[key] = value
                } else {
                    val terminal =
                        try {
                            Extensions.terminal(ctx)
                        } catch (_: Throwable) {
                            null
                        }
                    if (terminal != null) {
                        for ((key, value) in terminal.env()) env[key] = value
                        val entries = terminal.pathEntries
                        if (entries.isNotEmpty()) {
                            env["PATH"] = (entries + (env["PATH"] ?: "")).joinToString(":")
                        }
                    }
                }
                // 必须在终端环境合并之后设置：LinuxEnv.env() 会显式把 LD_LIBRARY_PATH
                // 置空（防止 proot/终端继承内核库目录），先设置会被这份空值覆盖。内核
                // 自己要用 core/lib 解析 libz.so.1 等随包 .so，空掉会让它启动即
                // "CANNOT LINK EXECUTABLE ... library libz.so.1 not found" 退出（#880）。
                // 终端进程的清理由 LinuxEnv.builder()/probe() 各自负责，不依赖这里。
                env["LD_LIBRARY_PATH"] = File(coreDir, "lib").absolutePath
                env["ZCODE_STORAGE_DIR"] = storageDir.absolutePath
                env["ZCODE_DATA_BASE_DIR"] = dataDir.absolutePath
                env["ZCODE_BUILTIN_PROVIDER_CONFIG_FILE"] =
                    File(coreDir, "provider/zcode-builtin.json").absolutePath
                env["HOME"] = homeDir.absolutePath
                env["TMPDIR"] = tmpDir.absolutePath
                verifyOnRetry = true
                return pb.start()
            }

            // 装配和失败记录都属于备份事务。放行后续恢复或下一代启动前，先记下本代被拒绝的原因。
            val assembly =
                BackupTransaction.gate.withLock {
                    runCatching {
                        BackupTransaction.checkActive()
                        check(generation == gen) { "等待备份期间核心已停止" }
                        val old = dying
                        if (old != null && old.isAlive) {
                            check(old.waitFor(12, TimeUnit.SECONDS) && !old.isAlive) { "核心进程尚未退出" }
                        }
                        check(generation == gen) { "已停止" }
                        val child = processFactory?.invoke() ?: launch()
                        publish(gen, child)
                    }.onFailure { log("!! 启动失败: $it") }
                }
            val probe =
                assembly.getOrElse {
                    finishStart(gen, it)
                    return@thread
                }
            val failure =
                runCatching {
                    // 不持 startLock 或备份门、不依赖主线程计时器；由 reader / wait / stop 唤醒。
                    val remaining = probe.deadline - SystemClock.elapsedRealtime()
                    check(probe.done.await(remaining, TimeUnit.MILLISECONDS)) { "核心健康检查超时" }
                    check(probe.accepted) { "核心健康检查失败" }
                }.exceptionOrNull()
            if (failure != null) log("!! 启动失败: $failure")
            finishStart(gen, failure)
        }
    }

    /** 只发布传输通道。唯一允许的首帧是只读 session/list，不创建会话或订阅。 */
    private fun publish(
        gen: Long,
        child: Process,
    ): Health {
        val id = nextId.getAndIncrement()
        val probe = Health(id.toString(), deadlineAfter(healthTimeoutMs))
        val frame =
            JSONObject()
                .put("id", id)
                .put("method", "session/list")
                .put("params", JSONObject().put("limit", 1))
                .toString()
        val out =
            try {
                val stream = OutputStreamWriter(child.outputStream, Charsets.UTF_8)
                synchronized(startLock) {
                    check(generation == gen && child.isAlive) { "启动已取消或核心已退出" }
                    process = child
                    writer = stream
                    handshake = probe
                    check(enqueue(stream, frame, Ticket(probe.key, probe.deadline, false))) { "健康请求未入队" }
                }
                stream
            } catch (t: Throwable) {
                // pb.start 与发布之间也可被 stop；释放备份门之前必须登记这一个未发布的子进程。
                synchronized(startLock) {
                    if (process === child) {
                        process = null
                        retireWriter("核心启动失败")
                    }
                    dying = child
                }
                terminate(child, null)
                throw t
            }
        log("[core] app-server 等待健康响应")
        thread(name = "zcore-out") { readLoop(child, out) }
        thread(name = "zcore-err") { errLoop(child) }
        thread(name = "zcore-wait") {
            val code = runCatching { child.waitFor() }.getOrDefault(-1)
            log("[core] 进程退出，${describeExit(code)}")
            val exitGen =
                synchronized(startLock) {
                    if (process !== child) return@thread
                    process = null
                    retireWriter("核心进程已退出")
                    if (starting) return@thread // 只由启动线程结算启动失败，不触发自动重启。
                    ++generation
                }
            mainHandler.post { if (generation == exitGen) events?.onExit(code) }
        }
        return probe
    }

    private fun finishStart(
        gen: Long,
        failure: Throwable?,
    ) {
        val observers: List<(Boolean, String) -> Unit>
        val ok: Boolean
        var failedChild: Process? = null
        var failedWriter: OutputStreamWriter? = null
        synchronized(startLock) {
            if (generation != gen) return // stop 已取走本代等待者，绝不能结算新一轮。
            ok = failure == null && handshake?.accepted == true && process?.isAlive == true && writer != null
            handshake = null
            if (ok) {
                healthy = true
                verifyOnRetry = false
            } else {
                failedChild = process
                failedWriter = writer
                if (failedChild != null) dying = failedChild
                process = null
                retireWriter("核心启动失败")
            }
            starting = false
            observers = startObservers.toList()
            startObservers.clear()
        }
        terminate(failedChild, failedWriter)
        notifyStart(gen, observers, ok, failure?.message ?: "核心已退出")
    }

    private fun notifyStart(
        gen: Long,
        observers: List<(Boolean, String) -> Unit>,
        ok: Boolean,
        reason: String,
    ) {
        if (observers.isEmpty()) return
        mainHandler.post {
            for (observer in observers) {
                val ready = ok && synchronized(startLock) { generation == gen && isRunning }
                runCatching { observer(ready, if (ready) "已启动" else "启动失败: $reason") }
                    .onFailure { log("!! 启动回调异常: $it") }
            }
        }
    }

    /** 只在持备份锁的后台线程调用。stopCore 清空运行引用并不表示旧进程已退出。 */
    internal fun stopForBackup(timeoutMs: Long = 12_000) {
        check(BackupTransaction.gate.isHeldByCurrentThread)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        stopCore()
        val child = synchronized(startLock) { dying } ?: return
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0L)
        check(child.waitFor(remaining, TimeUnit.NANOSECONDS) && !child.isAlive) { "核心进程尚未退出" }
    }

    fun stopCore() {
        val (p, w) =
            synchronized(startLock) {
                // 停止代际自增：在途启动线程发布进程前会核对，本方法执行后它不会再挂上新进程。
                generation++
                starting = false
                notifyStart(generation, startObservers.toList(), false, "核心已停止")
                startObservers.clear()
                val cur = process
                process = null
                val curWriter = writer
                retireWriter("核心已停止")
                // 引用已清空但进程可能还活着：记下来，start() 在它退干净前不拉新进程。
                if (cur != null) dying = cur
                cur to curWriter
            }
        terminate(p, w)
        closeLogSink()
    }

    private fun terminate(
        p: Process?,
        w: OutputStreamWriter?,
    ) {
        // 写线程可能正堵在 flush 并持有 writer 的锁；close 也会刷新，甚至 destroy
        // 本身也可能关闭管道。先发终止信号，在独立线程回收 fd，不阻塞主线程、备份锁或看门狗。
        if (p != null || w != null) {
            thread(name = "zcore-stop", isDaemon = true) {
                runCatching { p?.destroy() }
                runCatching { w?.close() }
                runCatching { p?.inputStream?.close() }
                runCatching { p?.errorStream?.close() }
            }
        }
        // destroy 只发 SIGTERM：被卡在系统调用里的内核会活下来，isRunning 已报 false
        // 却还占着资源，随后的 start() 就会拉起第二个内核。这里起一条看门狗线程
        // 等它退出，超时升级 destroyForcibly；不阻塞调用线程（stopCore 会从主线程调用）。
        if (p != null) {
            val stopTimeoutMs = 10_000L
            Thread({
                try {
                    if (!p.waitFor(stopTimeoutMs, TimeUnit.MILLISECONDS)) {
                        runCatching { if (p.isAlive) p.destroyForcibly() }
                        log("[core] 停止超时（${stopTimeoutMs}ms），SIGTERM 无响应，已强制终止")
                    }
                } catch (_: Throwable) {
                } finally {
                    // destroyForcibly 也是异步的。未确认退出时保留引用，让备份和下一次启动继续拦截。
                    synchronized(startLock) {
                        if (dying === p && !p.isAlive) dying = null
                    }
                }
            }, "zcore-stop-watchdog").start()
        }
    }

    private fun closeLogSink() {
        val sink = logWriter
        logWriter = null
        logFile = null
        runCatching { sink?.close() }
    }

    /** 只在 startLock 内调用。清队列但不等待旧 flush，由 stopCore 看门狗负责终止进程。 */
    private fun retireWriter(reason: String) {
        writer = null
        healthy = false
        handshake?.done?.countDown()
        handshake = null
        reversePending.values.forEach { it.delegated.countDown() }
        reversePending.clear()
        reverseAnswered.clear()
        writeQueue?.run {
            queue.clear()
            shutdown()
        }
        writeQueue = null
        for (id in pending.keys.toList()) failPending(id, reason)
    }

    private fun failPending(
        id: String,
        reason: String,
    ) {
        val cb = pending.remove(id) ?: return
        mainHandler.post { cb(false, RpcFailure(reason, false)) }
    }

    // ---------------------------------------------------------------- 帧收发

    private fun readLoop(
        p: Process,
        out: OutputStreamWriter,
    ) {
        // 用 use{} 收口 reader：循环 break、解析异常或进程结束时都要关掉底层 fd，
        // 否则内核每次自动重启都泄漏一条管道，累计到进程 fd 上限后 MCP 通信直接中断。
        try {
            BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    if (line.isBlank()) continue
                    val obj = RpcFrame.parse(line)
                    if (obj == null) {
                        log("[proto] 非法帧: ${line.take(200)}")
                        continue
                    }
                    try {
                        if (process !== p) break
                        handleFrame(obj, out)
                    } catch (t: Throwable) {
                        log("!! 帧处理异常: $t")
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun errLoop(p: Process) {
        try {
            BufferedReader(InputStreamReader(p.errorStream, Charsets.UTF_8)).use { br ->
                while (true) {
                    val line = br.readLine() ?: break
                    log("[core] $line")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleFrame(obj: JSONObject) {
        handleFrame(obj, writer ?: return)
    }

    private fun handleFrame(
        obj: JSONObject,
        out: OutputStreamWriter,
    ) {
        if (writer !== out) return
        val hasId = obj.has("id")
        val method = obj.optString("method", "")
        when {
            method.isNotEmpty() && hasId -> {
                handleReverse(obj, out)
            }

            method.isNotEmpty() -> {
                val params = obj.optJSONObject("params") ?: JSONObject()
                mainHandler.post {
                    if (synchronized(startLock) { writer === out && handshake == null }) events?.onNotification(method, params)
                }
            }

            hasId -> {
                // id 不一定是数字：字符串 id 用 optInt 解析会落到兜底值，与 pending 的 key
                // 对不上，回调永不触发、条目永久泄漏。统一按归一化后的字符串 key 关联。
                val key = RpcFrame.idKey(obj.opt("id"))
                val cb =
                    synchronized(startLock) {
                        if (writer !== out) return
                        handshake?.let { probe ->
                            if (key == probe.key && probe.done.count > 0) {
                                probe.accepted = !RpcFrame.isError(obj) && obj.optJSONObject("result")?.optJSONArray("sessions") != null &&
                                    SystemClock.elapsedRealtime() < probe.deadline
                                probe.done.countDown()
                            }
                            return
                        }
                        val callback = key?.let { pending.remove(it) }
                        if (callback != null && !healthy && obj.has("result") && !RpcFrame.isError(obj)) {
                            healthy = true
                            verifyOnRetry = false
                            log("[core] app-server 已收到首个成功响应")
                        }
                        callback
                    }
                if (cb != null) {
                    // 按「字段存在且非 null」判成败，不按「能否解析成 JSONObject」：
                    // 非对象的 error 之前会被当成 null，失败响应被伪装成成功。
                    val ok = !RpcFrame.isError(obj)
                    val data = RpcFrame.payload(obj)
                    // 响应回调统一切到主线程：避免跨线程 UI 操作，且保证回调时序与主线程状态一致
                    mainHandler.post {
                        try {
                            cb(ok, data)
                        } catch (t: Throwable) {
                            log("!! 回调查异常: $t")
                        }
                    }
                }
            }
        }
    }

    private fun handleReverse(
        obj: JSONObject,
        out: OutputStreamWriter,
    ) {
        val raw = obj.get("id")
        val key = RpcFrame.idKey(raw) ?: return
        val id =
            synchronized(startLock) {
                if (writer !== out || key in reversePending || key in reverseAnswered) return
                ReverseClaim(raw, key, generation, out).also { reversePending[key] = it }
            }
        val method = obj.optString("method")
        val params = obj.optJSONObject("params") ?: JSONObject()
        // onInteractiveReverse 是弹对话框、请求权限这类 UI 钩子，必须在主线程执行。
        // 这里跑在 reader 线程（zcore-out），直接调会让宿主在非主线程操作 UI。
        // 用 latch 等结果：反向请求要拿到决策才能应答，不能异步放行。
        val delegated = synchronized(startLock) { handshake == null } && delegateInteractive(id, method, params)
        if (delegated) return
        val def = defaultReverseResult(method)
        if (def != null) {
            respond(id, def)
        } else {
            log("[proto] 未知反向请求 $method，空结果应答")
            respond(id, JSONObject())
        }
    }

    /**
     * 把交互式反向请求交给主线程上的宿主处理，并等它的决策。
     *
     * 等待带超时：宿主实现若卡住（比如对话框一直没人点），不能把 reader 线程永久堵住，
     * 那会让整个内核输出停止读取。超时按「未委托」处理，走默认应答。
     */
    private fun delegateInteractive(
        id: ReverseClaim,
        method: String,
        params: JSONObject,
    ): Boolean {
        val handler = events ?: return false
        if (!isReversePending(id)) return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return handler.onInteractiveReverse(id, method, params)
        }
        val result =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val latch = id.delegated
        // OCR #819：超时后默认应答已经发出，迟到的 runnable 不能再调宿主——
        // 否则会对同一 id 再弹一次权限框/再缓存一份 pending，用户决策变成第二帧应答。
        val expired =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val task =
            Runnable {
                try {
                    if (expired.get() || !isReversePending(id)) return@Runnable
                    result.set(handler.onInteractiveReverse(id, method, params))
                } catch (t: Throwable) {
                    log("!! 交互式反向回调异常: $t")
                } finally {
                    latch.countDown()
                }
            }
        mainHandler.post(task)
        val settled =
            runCatching {
                latch.await(INTERACTIVE_DELEGATE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
        if (!settled) {
            expired.set(true)
            mainHandler.removeCallbacks(task)
            log("[proto] 交互式反向请求 $method 等待宿主决策超时，按默认应答")
        }
        return settled && result.get()
    }

    /** 已知反向请求的默认应答（与桌面端一致）。 */
    fun defaultReverseResult(method: String): JSONObject? =
        when (method) {
            "session/requestRuntimePreferences" -> {
                JSONObject()
                    .put("nativeSearchEnhancementsEnabled", true)
                    .put("memoryEnabled", false)
                    .put("askUserQuestionAutoResolutionEnabled", true)
                    .put("modelContextBudgetStrategy", "preflight-v1")
            }

            "interaction/requestProviderRuntimeHeaders" -> {
                JSONObject()
                    .put("headersApplied", false)
                    .put("errorMessage", "Provider request auth is unavailable")
            }

            "interaction/requestOfficialMcpAuthHeaders" -> {
                JSONObject()
                    .put("ok", false)
                    .put("reason", "official_auth_unavailable")
            }

            "interaction/browserList" -> {
                JSONObject().put("browsers", org.json.JSONArray())
            }

            else -> {
                null
            }
        }

    // ---------------------------------------------------------------- 交互式反向请求应答归属

    /** 只在进程内传递不透明凭据；SheetRequests 按对象身份、Bot 按 toString 去重，线上仍用原 id。 */
    private class ReverseClaim(
        val raw: Any,
        val key: String,
        val generation: Long,
        val out: OutputStreamWriter,
    ) {
        val delegated = CountDownLatch(1)

        override fun toString() = "$generation:$key"
    }

    private val reversePending = mutableMapOf<String, ReverseClaim>()
    private val reverseAnswered = linkedSetOf<String>()

    internal fun isReversePending(id: Any): Boolean =
        synchronized(startLock) {
            id is ReverseClaim && id.generation == generation && writer === id.out && reversePending[id.key] === id
        }

    fun respond(
        id: Any,
        result: JSONObject,
    ) {
        answer(id, "result", result)
    }

    fun respondError(
        id: Any,
        code: Int,
        message: String,
    ) {
        answer(id, "error", JSONObject().put("code", code).put("message", message))
    }

    private fun answer(
        id: Any,
        kind: String,
        body: JSONObject,
    ) {
        if (id !is ReverseClaim) return
        val frame = JSONObject().put("id", id.raw).put(kind, body).toString()
        synchronized(startLock) {
            if (!isReversePending(id)) return
            reversePending.remove(id.key)
            reverseAnswered.add(id.key)
            if (reverseAnswered.size > INTERACTIVE_CLAIM_KEEP) reverseAnswered.remove(reverseAnswered.first())
            if (!enqueue(id.out, frame, null)) log("!! 写队列已满，反向应答未发送")
        }
    }

    /** 绝对截止时间优先于相对超时，涵盖序列化、排队和等待应答的全部时间。 */
    fun call(
        method: String,
        params: JSONObject,
        timeoutMs: Long? = null,
        deadlineElapsedRealtimeMs: Long? = null,
        cancelToken: ImportCancelToken? = null,
        cb: ((Boolean, JSONObject) -> Unit)? = null,
    ): RpcHandle {
        val deadline = deadlineElapsedRealtimeMs ?: deadlineAfter(timeoutMs)
        submit(method, params, deadline, cb, cancelToken)?.let { return it }
        if (cb != null) mainHandler.post { cb(false, RpcFailure("核心未运行、队列已满或请求已过期", false)) }
        return RpcHandle { CancelResult.CANCELLED_NOT_SENT }
    }

    /** NOT_SENT 同步返回且不再回调。入队后只凭返回值不能推断是否已写；以最终回调为准。 */
    internal fun tryCall(
        method: String,
        params: JSONObject,
        timeoutMs: Long?,
        cb: ((Boolean, JSONObject) -> Unit)?,
    ): RpcSubmission = if (submit(method, params, deadlineAfter(timeoutMs), cb) == null) RpcSubmission.NOT_SENT else RpcSubmission.ATTEMPTED

    private fun deadlineAfter(timeoutMs: Long?): Long {
        val now = SystemClock.elapsedRealtime()
        return now + (timeoutMs ?: RPC_TIMEOUT_MS).coerceIn(0, Long.MAX_VALUE - now)
    }

    /** cancel、超时、退役、取应答与最后一次写许可判断都在 startLock 下线性化；IO 不持锁。 */
    private inner class Ticket(
        val key: String,
        val deadline: Long,
        val expectsReply: Boolean,
        val cancelToken: ImportCancelToken? = null,
    ) : RpcHandle {
        var attempted = false
        var cancelled = false

        override fun cancel(): CancelResult =
            synchronized(startLock) {
                cancelled = true
                failPending(key, "请求已取消")
                if (attempted) CancelResult.ALREADY_ATTEMPTED else CancelResult.CANCELLED_NOT_SENT
            }

        fun beginWrite(): Boolean {
            if (cancelled || (expectsReply && !pending.isWaiting(key))) return false
            val claimed = cancelToken?.tryClaim(::claimBeforeDeadline) ?: claimBeforeDeadline()
            if (!claimed) failPending(key, if (cancelToken?.isCancelled == true) "请求已取消" else "内核请求超时")
            return claimed
        }

        private fun claimBeforeDeadline(): Boolean {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            attempted = true
            return true
        }
    }

    private fun submit(
        method: String,
        params: JSONObject,
        deadline: Long,
        cb: ((Boolean, JSONObject) -> Unit)?,
        cancelToken: ImportCancelToken? = null,
    ): Ticket? {
        if (cancelToken?.isCancelled == true || Thread.currentThread().isInterrupted ||
            SystemClock.elapsedRealtime() >= deadline
        ) {
            return null
        }
        val w = writer ?: return null
        val id = nextId.getAndIncrement()
        val key = id.toString()
        val ticket = Ticket(key, deadline, cb != null, cancelToken)
        val frame =
            JSONObject()
                .put("id", id)
                .put("method", method)
                .put("params", params)
                .toString()
        synchronized(startLock) {
            val now = SystemClock.elapsedRealtime()
            if (writer !== w || handshake != null || now >= deadline || cancelToken?.isCancelled == true ||
                Thread.currentThread().isInterrupted
            ) {
                return null
            }
            // 普通请求洪峰时仍给权限/交互式反向应答留出位置。
            if ((writeQueue?.queue?.remainingCapacity() ?: WRITE_CAPACITY) <= REVERSE_RESERVE) return null
            if (cb != null) {
                pending.register(key, deadline - now) { ok, body ->
                    // 已从 pending 取出不代表已交付。旧代的成功也必须以失败恰好结算一次。
                    val error =
                        synchronized(startLock) {
                            val reason =
                                when {
                                    ticket.cancelled || cancelToken?.isCancelled == true -> "请求已取消"
                                    body is RpcFailure -> body.reason
                                    writer !== w -> "核心已停止"
                                    SystemClock.elapsedRealtime() >= deadline -> "内核请求超时"
                                    else -> null
                                }
                            reason?.let { RpcFailure(it, ticket.attempted) }
                        }
                    if (error == null) cb(ok, body) else cb(false, error)
                }
            }
            if (!enqueue(w, frame, ticket)) {
                pending.remove(key)
                return null
            }
        }
        return ticket
    }

    private fun enqueue(
        w: OutputStreamWriter,
        frame: String,
        ticket: Ticket?,
    ): Boolean {
        val queue =
            writeQueue ?: ThreadPoolExecutor(
                1,
                1,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(WRITE_CAPACITY),
                java.util.concurrent.ThreadFactory { Thread(it, "zcore-in").apply { isDaemon = true } },
            ).also {
                it.allowCoreThreadTimeOut(true)
                writeQueue = it
            }
        return try {
            queue.execute {
                // 还没轮到就已经超时/退出的请求不能再发送，尤其是 create、send 等副作用请求。
                synchronized(startLock) {
                    if (writer !== w || ticket?.beginWrite() == false) return@execute
                }
                try {
                    w.write(frame)
                    w.write("\n")
                    w.flush()
                } catch (t: Throwable) {
                    log("!! 发送失败: $t")
                    // 已尝试的帧可能只写了一半，不重试，不让损坏管道再收请求。
                    val broken =
                        synchronized(startLock) {
                            if (writer !== w) return@execute
                            retireWriter("写请求失败：${t.message ?: t.javaClass.simpleName}")
                            process
                        }
                    runCatching { broken?.destroyForcibly() }
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    // ---------------------------------------------------------------- 日志

    private fun openLogFile() {
        if (logFile != null) return
        val name = "core-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".log"
        val f =
            try {
                extLogDir?.let { File(it, name) }
            } catch (_: Throwable) {
                null
            } ?: File(localLogDir, "core-latest.log")
        f.parentFile?.mkdirs()
        logFile = f
        // 换新 sink 前先关旧的（OCR #819）：否则替换路径也漏线程。
        runCatching { logWriter?.close() }
        // 建文件之前写过的行只在内存里，这里先补写进文件。启动来源、解包结论都发生在建文件之前，
        // 只落盘之后的行会让日志正好缺掉最关键的开头一段，事后只能靠猜。
        // 必须在启动 LogSink 之前补写：writeText 会截断文件，若 worker 线程已在追加
        // 并发 log() 的行，这些行会被覆盖丢失，backlog 与 worker 写入也会互相竞争。
        val backlog = synchronized(logLock) { logBuf.toString() }
        try {
            f.writeText(backlog)
        } catch (_: Throwable) {
        }
        logWriter = LogSink(f).also { it.start() }
        log("[log] 日志文件: ${f.absolutePath}")
        log("[log] 应用版本 ${appVersion()}，载荷标记 ${CorePayload.MARKER}")
    }

    /** 版本名与 versionCode。装错包时，这一行就能看出来，不必再比对行为猜版本。 */
    private fun appVersion(): String =
        try {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            // longVersionCode 是 API 28 才有的。runCatching 不构成 lint 认可的
            // 版本保护（它看不出是 NoSuchMethodError），所以显式判版本。
            val code =
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
            "${info.versionName} ($code)"
        } catch (_: Throwable) {
            "未知"
        }

    fun log(line: String) {
        // 格式化器复用：SimpleDateFormat 构造要解析 pattern、建 Calendar 与 NumberFormat，
        // 每行日志新建一个纯属浪费。它本身非线程安全，所以按线程各持一份。
        val ts = logStamp.get()!!.format(Date(System.currentTimeMillis()))
        val full = "[$ts] $line"
        synchronized(logLock) {
            logBuf.append(full).append('\n')
            if (logBuf.length > 400_000) logBuf.delete(0, 100_000)
        }
        // 落盘交给后台线程：log() 会从主线程到达（反向请求、各类回调），
        // 在锁里同步 appendText 会把磁盘 IO 与锁等待压到主线程上，造成可避免的卡顿。
        logWriter?.offer(full)
        // 同时进统一日志：内核通信是排障时最常要看的一段，只留在自己的文件里
        // 会让"日志面板"缺掉最关键的一半。用 DEBUG，避免高频协议行淹没 INFO。
        AppLog.i("Kernel", line)
    }

    /** 日志时间戳格式化器：按线程各持一份，避免每行新建，也避免共享带来的线程安全问题。 */
    private val logStamp =
        object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        }

    fun logSnapshot(): String = synchronized(logLock) { logBuf.toString() }

    companion object {
        private const val RPC_TIMEOUT_MS = 120_000L
        private const val WRITE_CAPACITY = 128
        private const val REVERSE_RESERVE = 8

        /** 交互式代理回执的等待上限。 */
        private const val INTERACTIVE_DELEGATE_TIMEOUT_MS = 120_000L

        /** 交互式应答归属表的上限：超过后清掉已应答条目，避免长期驻留。 */
        private const val INTERACTIVE_CLAIM_KEEP = 256

        /** 载荷清单：由 tools/build-core-payload.sh 生成，记录各载荷文件的大小与摘要。 */
        private const val PAYLOAD_MANIFEST = "core/payload.txt"

        /**
         * 退出码的可读描述。
         *
         * 大于 128 的退出码表示进程被信号带走，退出码减去 128 就是信号编号：139 即 11 号
         * 的 SIGSEGV。这类退出发生在 native 层，日志里必须先说清楚是哪种信号。
         */
        fun describeExit(code: Int): String {
            val signal = if (code > 128) code - 128 else 0
            val name =
                when (signal) {
                    4 -> "SIGILL"
                    5 -> "SIGTRAP"
                    6 -> "SIGABRT"
                    7 -> "SIGBUS"
                    8 -> "SIGFPE"
                    9 -> "SIGKILL"
                    11 -> "SIGSEGV"
                    13 -> "SIGPIPE"
                    15 -> "SIGTERM"
                    31 -> "SIGSYS"
                    else -> ""
                }
            return if (name.isEmpty()) "退出码=$code" else "退出码=$code，被 $name 终止"
        }
    }
}

/** 两套独立目录只共享启动事务。即使主分支失败/被中断也必须等装配线程退出再放行备份。 */
internal fun prepareRuntimeFiles(
    core: () -> Boolean,
    linux: () -> Boolean,
): Pair<Boolean, Boolean> {
    check(BackupTransaction.gate.isHeldByCurrentThread)
    val task = FutureTask { linux() }
    val worker = thread(name = "zcore-linux", isDaemon = true) { task.run() }
    val extracted =
        try {
            core()
        } finally {
            var interrupted = false
            while (worker.isAlive) {
                try {
                    worker.join()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    return extracted to task.get()
}

internal fun InputStream.payloadFingerprint(): Pair<Long, String> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
        size += count
    }
    return size to digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

private fun parsePayloadManifest(
    lines: Sequence<String>,
    names: Set<String>,
): Map<String, Pair<Long, String>> {
    val files = mutableMapOf<String, Pair<Long, String>>()
    for (line in lines.filter { it.isNotBlank() }) {
        val fields = line.trim().split(' ')
        require(fields.size == 3 && fields[0] !in files)
        val size = fields[1].toLong()
        require(size > 0 && fields[2].matches(Regex("[a-fA-F0-9]{64}")))
        files[fields[0]] = size to fields[2].lowercase()
    }
    check(files.keys == names)
    return files
}

/** 仅用于无内置清单的本地包。缓存绑定安装路径及 APK 元数据，截断、损坏或换包后从 APK 重算。 */
internal fun localPayloadManifest(
    cache: File,
    apk: File,
    names: Set<String>,
    open: (String) -> InputStream,
): Map<String, Pair<Long, String>> {
    val identity = "${apk.absolutePath} ${apk.length()} ${apk.lastModified()}"

    fun checksum(body: String) = "$identity\n$body".byteInputStream().payloadFingerprint().second
    if (apk.isFile && cache.isFile && cache.length() <= 64 * 1024) {
        runCatching {
            val text = cache.readText()
            val body = text.substringAfter('\n')
            if (checksum(body) == text.substringBefore('\n')) return parsePayloadManifest(body.lineSequence(), names)
        }
    }
    val files = names.associateWith { name -> open(name).use { it.payloadFingerprint() } }
    val body = files.entries.joinToString("\n") { (name, info) -> "$name ${info.first} ${info.second}" }
    // 缓存不可写不影响本次安装。中途退出留下的半份清单不会通过 checksum。
    runCatching { cache.writeText("${checksum(body)}\n$body") }
    return files
}

/** 每个文件独立版本化；只有已从磁盘读回并通过 SHA-256 的文件才可获得复用记录。 */
internal class CorePayload(
    private val root: File,
    private val open: (String) -> InputStream,
    private val log: (String) -> Unit,
    private val markerName: String = ".ready",
) {
    companion object {
        const val MARKER = "m8"
        private val RECORD = Regex("""[A-Za-z0-9_+.-]+(/[A-Za-z0-9_+.-]+)* [0-9]+ [0-9a-f]{64} [0-9]+""")
    }

    private val marker = File(root, markerName)
    private val canonicalRoot by lazy { root.canonicalFile }

    private fun records(): List<String> {
        if (!marker.isFile || marker.length() > 64 * 1024) return emptyList()
        val lines = marker.readLines()
        if (lines.firstOrNull() != MARKER) return emptyList()
        return lines.drop(1).filter { RECORD.matches(it) && safeName(it.substringBefore(' ')) }
    }

    private fun record(
        name: String,
        expected: Pair<Long, String>,
        file: File,
    ) = "$name ${expected.first} ${expected.second} ${file.lastModified()}"

    /** 装配锁外的只读快速路径，绝不在这里修改文件。 */
    fun isCurrent(manifest: Map<String, Pair<Long, String>>): Boolean {
        val previous = records().toSet()
        return manifest.isNotEmpty() &&
            manifest.all { (name, expected) ->
                val file = target(name)
                file.isFile && file.canExecute() && file.length() == expected.first && record(name, expected, file) in previous
            }
    }

    fun install(
        manifest: Map<String, Pair<Long, String>>,
        verifyAll: Boolean = false,
    ): Boolean {
        return try {
            require(manifest.isNotEmpty())
            val previous = records()
            val entries = previous.toSet()
            val updated = mutableListOf<String>()
            for ((name, expected) in manifest) {
                require(expected.first > 0 && expected.second.length == 64)
                val file = target(name)
                val verified =
                    file.isFile && file.length() == expected.first &&
                        (
                            (!verifyAll && record(name, expected, file) in entries) ||
                                file.inputStream().use { it.payloadFingerprint() } == expected
                        )
                if (!verified && !replace(file, name, expected)) return false
                if (!file.canExecute()) check(file.setExecutable(true, false))
                updated += record(name, expected, file)
            }
            // 只删除旧清单明确管理、此版本已移除的文件，绝不递归清空 core/。
            for (record in previous) {
                val name = record.substringBefore(' ')
                if (markerName == ".ready" && name !in manifest) {
                    val obsolete = target(name)
                    check(!obsolete.isFile || obsolete.delete())
                }
            }
            if (previous != updated) {
                val tmp = File(root, "$markerName.tmp")
                tmp.delete()
                tmp.writeText(updated.joinToString("\n", prefix = "$MARKER\n"))
                check(tmp.renameTo(marker))
            }
            true
        } catch (e: Exception) {
            log("!! 载荷解包失败: $e")
            false
        }
    }

    private fun safeName(name: String) = name.split('/').all { it.isNotEmpty() && !it.startsWith('.') }

    private fun target(name: String): File {
        require(safeName(name))
        val file = File(root, name)
        check(file.canonicalFile == File(canonicalRoot, name))
        return file
    }

    private fun replace(
        file: File,
        name: String,
        expected: Pair<Long, String>,
    ): Boolean {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.delete()
        try {
            repeat(2) {
                log("释放载荷：$name")
                open(name).use { input -> tmp.outputStream().use { input.copyTo(it, 512 * 1024) } }
                if (tmp.length() == expected.first && tmp.inputStream().use { it.payloadFingerprint() } == expected) {
                    check(tmp.setExecutable(true, false) && tmp.renameTo(file))
                    return true
                }
                log("!! $name 大小或摘要校验失败")
            }
            return false
        } finally {
            tmp.delete()
        }
    }
}
