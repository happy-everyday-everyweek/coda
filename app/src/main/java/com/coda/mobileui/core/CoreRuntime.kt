package com.coda.mobileui.core

import android.content.Context
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 核心进程运行环境：载荷解包、app-server 启动（NDJSON over stdio）、
 * 请求/响应关联、反向请求默认应答、日志落盘。
 */
class CoreRuntime(
    private val ctx: Context,
) {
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

    private val startLock = Object()

    // 每代一条写队列。队列与 pending 的登记/退役由 startLock 保护，锁内绝不写管道。
    private var writeQueue: ThreadPoolExecutor? = null
    private var healthy = false

    @Volatile
    private var verifyOnRetry = false

    @Volatile
    private var starting = false

    /** 停止代际：stopCore 自增，启动线程发布进程前核对，避免停止后仍在跑的启动线程再发布进程。 */
    private val stopGen = AtomicInteger(0)

    /** 正在退出的旧进程：stopCore 已清掉运行引用但进程尚未确认死亡，start() 等它退干净再拉新进程。 */
    @Volatile
    private var dying: Process? = null

    private val startObservers = mutableListOf<(Boolean, String) -> Unit>()
    private val startSeq = AtomicInteger(0)

    private val nextId = AtomicInteger(1)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = PendingRpc(mainHandler::postDelayed, mainHandler::removeCallbacks)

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
        get() = process?.isAlive == true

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
        val stopping: Boolean
        val launch =
            synchronized(startLock) {
                // 上一轮停止的进程可能还在退出中：此时拉新进程会出现两个内核同时跑。
                stopping = dying?.isAlive == true
                if (stopping || isRunning) return@synchronized null
                if (starting) {
                    startObservers += onResult
                    return
                }
                starting = true
                // 代际与 starting 一起在锁内取：stopCore 自增后本次启动必定看到新值。
                startSeq.incrementAndGet() to stopGen.get()
            }
        if (launch == null) {
            // 不持锁回调，避免与 stopCore 的看门狗争锁。
            if (stopping) onResult(false, "核心正在停止，请稍候再启动") else onResult(true, "已在运行")
            return
        }
        val (seq, gen) = launch
        Thread({
            var ok = false
            var msg = "启动失败"
            // 本线程拉起的进程：异常清理只收自己这一个，不能误清后续代际发布的进程。
            var launched: Process? = null
            // 在启动线程而非 UI / startLock 内等待。恢复检查到发布进程之间也不能插入备份，
            // 否则可能在刚停好的运行环境里重新拉起写入方。
            BackupTransaction.gate.lock()
            try {
                // 等锁时导入可能已决定重启：此时连启动回滚也不能在旧进程里跑。
                BackupTransaction.checkActive()
                check(stopGen.get() == gen) { "等待备份期间核心已停止" }
                log(
                    "[core] start #$seq 来源: " +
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
                if (!extracted) {
                    msg = "载荷解包失败"
                } else {
                    check(stopGen.get() == gen) { "已停止" }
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
                    val p = pb.start()
                    launched = p
                    // 发布进程与 stopCore 互斥：否则本线程可能在 stopCore 清掉引用之后
                    // 才把进程挂上去，形成「已停止却还在运行」的状态。
                    val published =
                        synchronized(startLock) {
                            if (stopGen.get() == gen) {
                                // 上代可能已死但 wait 线程尚未处理，不能让它的队列或回调跨代。
                                retireWriter("核心进程已退出")
                                healthy = false
                                process = p
                                writer = OutputStreamWriter(p.outputStream, Charsets.UTF_8)
                                true
                            } else {
                                dying = p
                                false
                            }
                        }
                    if (!published) {
                        // 启动过程中收到停止：不发布，直接收掉刚拉起的进程，避免留下孤儿内核。
                        log("[core] 启动过程中收到停止，丢弃新进程")
                        runCatching {
                            p.destroy()
                            if (p.isAlive) p.destroyForcibly()
                        }
                        msg = "已停止"
                    } else {
                        Thread({ readLoop(p) }, "zcore-out").start()
                        Thread({ errLoop(p) }, "zcore-err").start()
                        Thread({
                            val code =
                                try {
                                    p.waitFor()
                                } catch (_: Throwable) {
                                    -1
                                }
                            val isCurrent =
                                synchronized(startLock) {
                                    if (process !== p) return@synchronized false
                                    process = null
                                    retireWriter("核心进程已退出")
                                    true
                                }
                            log(
                                "[core] 进程退出，" + describeExit(code) +
                                    if (isCurrent) "" else "（非当前进程，忽略）",
                            )
                            if (isCurrent) mainHandler.post { events?.onExit(code) }
                        }, "zcore-wait").start()
                        ok = true
                        msg = "已启动"
                        log("[core] app-server 已启动")
                    }
                }
            } catch (t: Throwable) {
                log("!! 启动失败: $t")
                msg = "启动失败: ${t.message}"
                // pb.start() 之后的任何一步抛异常（writer 创建、线程启动）都会留下一个
                // 活着的内核进程：isRunning 为 true 但所有 call 都失败，状态与能力不一致。
                // 这里把本线程拉起的进程收掉并清空引用，让状态回到「没在运行」；只动自己
                // 发布的进程，避免清掉后续代际已发布的进程。
                runCatching {
                    val leaked = launched
                    if (leaked != null) {
                        synchronized(startLock) {
                            dying = leaked
                            if (process === leaked) {
                                process = null
                                retireWriter("核心启动失败")
                            }
                        }
                        leaked.destroy()
                        if (leaked.isAlive) leaked.destroyForcibly()
                    }
                }
            } finally {
                BackupTransaction.gate.unlock()
            }
            val rok = ok
            val rmsg = msg
            val observers: List<(Boolean, String) -> Unit>
            synchronized(startLock) {
                starting = false
                observers = startObservers.toList()
                startObservers.clear()
            }
            mainHandler.post {
                onResult(rok, rmsg)
                for (o in observers) o(rok, rmsg)
            }
        }, "zcore-start").start()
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
                stopGen.incrementAndGet()
                val cur = process
                process = null
                val curWriter = writer
                retireWriter("核心已停止")
                // 引用已清空但进程可能还活着：记下来，start() 在它退干净前不拉新进程。
                if (cur != null) dying = cur
                cur to curWriter
            }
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
        // OCR #819：LogSink 的 worker 只在 close() 时退出——不关就每个实例漏一条
        // 常驻线程，且缓冲里最后几千行（正是崩溃诊断）随进程死掉丢失。
        // stopCore 必须关旧 sink；logFile 一并复位，重启后能开新文件。
        closeLogSink()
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
        val error = JSONObject().put("message", reason)
        mainHandler.post { cb(false, JSONObject().put("error", error)) }
    }

    // ---------------------------------------------------------------- 帧收发

    private fun readLoop(p: Process) {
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
                        handleFrame(obj)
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
        val hasId = obj.has("id")
        val method = obj.optString("method", "")
        when {
            method.isNotEmpty() && hasId -> {
                handleReverse(obj)
            }

            method.isNotEmpty() -> {
                val params = obj.optJSONObject("params") ?: JSONObject()
                mainHandler.post { events?.onNotification(method, params) }
            }

            hasId -> {
                // id 不一定是数字：字符串 id 用 optInt 解析会落到兜底值，与 pending 的 key
                // 对不上，回调永不触发、条目永久泄漏。统一按归一化后的字符串 key 关联。
                val key = RpcFrame.idKey(obj.opt("id"))
                val cb =
                    synchronized(startLock) {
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

    private fun handleReverse(obj: JSONObject) {
        val id: Any = obj.get("id")
        val method = obj.optString("method")
        val params = obj.optJSONObject("params") ?: JSONObject()
        // onInteractiveReverse 是弹对话框、请求权限这类 UI 钩子，必须在主线程执行。
        // 这里跑在 reader 线程（zcore-out），直接调会让宿主在非主线程操作 UI。
        // 用 latch 等结果：反向请求要拿到决策才能应答，不能异步放行。
        val delegated = delegateInteractive(id, method, params)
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
        id: Any,
        method: String,
        params: JSONObject,
    ): Boolean {
        val handler = events ?: return false
        // 先登记应答归属，再交给宿主：宿主在回调里直接 respond() 或超时后迟到应答，
        // 都必须落在这张表的判定里，避免同一 id 出现两帧应答。
        registerInteractiveClaim(id)
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return handler.onInteractiveReverse(id, method, params)
        }
        val result =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)
        // OCR #819：超时后默认应答已经发出，迟到的 runnable 不能再调宿主——
        // 否则会对同一 id 再弹一次权限框/再缓存一份 pending，用户决策变成第二帧应答。
        val expired =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val task =
            Runnable {
                if (expired.get()) return@Runnable
                try {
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

    /**
     * 交互式反向请求的应答归属表：同一 id 只允许第一帧应答落地。
     *
     * 宿主可能在 delegateInteractive 超时、已按默认应答之后才返回并调用 respond()；
     * 没有归属判定时同一 id 会收到默认 + 宿主两帧，触发第二次弹窗/决策。
     * 值 0=等待应答，1=已应答；只淘汰已应答条目以限制驻留。
     */
    private val interactiveClaims = HashMap<String, Int>()

    private val interactiveClaimLock = Object()

    /** 登记一条交由宿主应答的交互式反向请求（幂等，已应答的 id 不会重新打开）。 */
    private fun registerInteractiveClaim(id: Any) {
        val key = RpcFrame.idKey(id) ?: return
        synchronized(interactiveClaimLock) {
            if (interactiveClaims[key] != 1) interactiveClaims[key] = 0
            if (interactiveClaims.size > INTERACTIVE_CLAIM_KEEP) {
                // 只清已应答的：等待中的条目是挡住迟到应答的闸门，不能被清掉。
                interactiveClaims.entries.removeAll { it.value == 1 }
            }
        }
    }

    /** 抢占某条交互式请求的应答权：未登记过的 id 一律放行（respond 也用于非交互式反向请求）。 */
    private fun claimInteractiveResponse(id: Any): Boolean {
        val key = RpcFrame.idKey(id) ?: return true
        synchronized(interactiveClaimLock) {
            return when (interactiveClaims[key]) {
                null -> {
                    true
                }

                0 -> {
                    interactiveClaims[key] = 1
                    true
                }

                else -> {
                    false
                }
            }
        }
    }

    fun respond(
        id: Any,
        result: JSONObject,
    ) {
        if (!claimInteractiveResponse(id)) {
            log("[proto] 交互式反向请求 $id 已有应答，忽略重复应答")
            return
        }
        writeFrame(JSONObject().put("id", id).put("result", result))
    }

    /** 错误应答（JSON-RPC 风格 error 对象）。 */
    fun respondError(
        id: Any,
        code: Int,
        message: String,
    ) {
        if (!claimInteractiveResponse(id)) {
            log("[proto] 交互式反向请求 $id 已有应答，忽略重复错误应答")
            return
        }
        writeFrame(
            JSONObject().put("id", id).put(
                "error",
                JSONObject().put("code", code).put("message", message),
            ),
        )
    }

    fun call(
        method: String,
        params: JSONObject,
        timeoutMs: Long? = null,
        cb: ((Boolean, JSONObject) -> Unit)? = null,
    ) {
        if (tryCall(method, params, timeoutMs, cb) == RpcSubmission.NOT_SENT && cb != null) {
            // 内核没起或刚退出：请求写不出去，必须立即失败回调，
            // 否则调用方的 refreshing/loading 标志会永久卡住。
            val error = JSONObject().put("error", JSONObject().put("message", "核心未运行"))
            mainHandler.post { cb(false, error) }
        }
    }

    /** NOT_SENT 同步返回且不再回调。固定本次 writer，避免登记后改写到重启的新进程。 */
    internal fun tryCall(
        method: String,
        params: JSONObject,
        timeoutMs: Long?,
        cb: ((Boolean, JSONObject) -> Unit)?,
    ): RpcSubmission {
        val w = writer ?: return RpcSubmission.NOT_SENT
        val id = nextId.getAndIncrement()
        val key = id.toString()
        // JSONObject 可由调用方继续修改；入队前冻结帧，写入与 flush 只在后台执行。
        val frame =
            JSONObject()
                .put("id", id)
                .put("method", method)
                .put("params", params)
                .toString()
        synchronized(startLock) {
            if (writer !== w) return RpcSubmission.NOT_SENT
            // 普通请求洪峰时仍给权限/交互式反向应答留出位置。
            if ((writeQueue?.queue?.remainingCapacity() ?: WRITE_CAPACITY) <= REVERSE_RESERVE) return RpcSubmission.NOT_SENT
            if (cb != null) pending.register(key, timeoutMs ?: RPC_TIMEOUT_MS, cb)
            if (!enqueue(w, frame, if (cb != null) key else null)) {
                // 只有未交给写线程、且还未发生超时回调时，才可承诺 NOT_SENT。
                if (cb == null || pending.remove(key) != null) return RpcSubmission.NOT_SENT
            }
        }
        return RpcSubmission.ATTEMPTED
    }

    private fun writeFrame(obj: JSONObject) {
        val w = writer ?: return
        val frame = obj.toString()
        synchronized(startLock) {
            if (writer === w && !enqueue(w, frame, null)) log("!! 写队列已满，反向应答未发送")
        }
    }

    private fun enqueue(
        w: OutputStreamWriter,
        frame: String,
        key: String?,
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
                if (writer !== w || (key != null && !pending.isWaiting(key))) return@execute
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
