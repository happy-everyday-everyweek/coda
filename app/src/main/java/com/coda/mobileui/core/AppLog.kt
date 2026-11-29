package com.coda.mobileui.core

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 应用日志。
 *
 * 存在的意义只有一个：出问题时能看见"出事之前发生过什么"。所以三件事是硬要求——
 * 1. 落盘而不是只进 logcat（logcat 在用户设备上拿不到，崩溃一过就被刷掉）；
 * 2. 崩溃时能把崩溃前的最后若干行一并保留（只留崩溃堆栈的话，根因永远在上一屏）；
 * 3. 写入不能拖慢 UI，也不能把异常抛给调用方（日志自己出事时静默降级）。
 *
 * 落点优先用 `Android/media/<包名>/logs`：Android 11+ 无需任何权限即可写，
 * 且用户与其他工具都能直接读取；拿不到时退回应用私有目录，至少不会丢。
 */
object AppLog {
    /** 日志级别。顺序即严重程度，用于过滤。 */
    enum class Level(
        val tag: String,
    ) {
        VERBOSE("V"),
        DEBUG("D"),
        INFO("I"),
        WARN("W"),
        ERROR("E"),
    }

    /** 内存里保留的最近若干行，崩溃时随崩溃一起写盘。 */
    private const val TAIL_CAPACITY = 400

    /** 单个日志文件的上限；超过就轮转，避免长期使用后撑爆存储。 */
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024

    /** 保留的历史文件数量。 */
    private const val MAX_ROTATED = 3

    /** 目录探测失败后的重试间隔；避免一次失败就永久不落盘。 */
    private const val RESOLVE_RETRY_MS = 30_000L

    /** 等待写盘线程完成导出/清空的上限，避免调用方被无限期卡住。 */
    private const val EXPORT_TIMEOUT_MS = 3_000L

    private val lock = Any()
    private val tail = ArrayDeque<String>(TAIL_CAPACITY)

    /** 日志目录就绪前暂存的待落盘行；就绪后由写盘线程一次性补写，避免早期的行丢失。 */
    private val pending = ArrayDeque<Pair<Date, String>>(TAIL_CAPACITY)
    private val timeFormat =
        object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        }
    private val fileFormat =
        object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("yyyyMMdd", Locale.US)
        }

    /**
     * 写盘线程与已确认可写的日志目录。
     *
     * 两者打包成一个不可变对象后一次发布：调用方只需读一次 [sink] 就能拿到一致快照，
     * 不会出现"写盘线程有了、目录还是 null"所以每条日志被静默丢掉的窗口。
     */
    private class Sink(
        val handler: Handler,
        val dir: File,
    )

    @Volatile
    private var appContext: Context? = null

    /** 写盘状态；目录探测成功后才发布。 */
    @Volatile
    private var sink: Sink? = null

    /** 最近一次实际写入的日志文件；由写盘线程维护，导出/上传"当前日志"时读它。 */
    @Volatile
    private var activeFile: File? = null

    /** 低于这个级别的日志不写盘。发布包里默认 INFO，Debug 包可调到 VERBOSE。 */
    @Volatile
    var minLevel: Level = Level.INFO

    /** 初始化。重复调用安全；必须在 Application.onCreate 里尽早调用。 */
    fun init(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            val app = context.applicationContext
            val thread = HandlerThread("app-log").apply { start() }
            val handler = Handler(thread.looper)
            // 选目录要写探针文件，属于磁盘 IO，不能在调用线程（通常是主线程）上做。
            // 交给写盘线程，探测成功后才真正启用文件日志。
            handler.post { startLogging(app, handler) }
            appContext = app
        }
    }

    /**
     * 写盘线程上的初始化收尾：探测目录、发布 [sink]、补写等待中的日志。
     *
     * 探测失败会稍后重试——一次外部/私有目录都写不进去不代表永远写不进去。
     * 重试期间日志只进内存尾巴和待写队列，不会静默蒸发。
     */
    private fun startLogging(
        app: Context,
        handler: Handler,
    ) {
        val dir = resolveDir(app)
        if (dir == null) {
            handler.postDelayed({ startLogging(app, handler) }, RESOLVE_RETRY_MS)
            return
        }
        val ready = Sink(handler, dir)
        val backlog: List<Pair<Date, String>>
        synchronized(lock) {
            backlog = pending.toList()
            pending.clear()
            sink = ready
            // 在锁内就把补写任务排到写盘线程最前面：之后到达的日志一定排在它后面，
            // 文件里的先后顺序才和发生时间一致。
            handler.post {
                for ((now, line) in backlog) appendToFile(ready.dir, now, line)
            }
        }
        // 第一行日志就把设备与版本写下来：任何后续问题排查都要用到这几个值。
        log(
            Level.INFO,
            "AppLog",
            buildString {
                append("=== 会话开始 ===\n")
                append("版本 ").append(appVersion(app)).append('\n')
                append("设备 ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                append(" · Android ").append(Build.VERSION.RELEASE)
                append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
                append("ABI ").append(Build.SUPPORTED_ABIS.joinToString(","))
                append('\n')
                append("日志目录 ").append(dir.absolutePath)
            },
        )
    }

    /** 日志目录；初始化完成且目录可写后才返回非 null。 */
    fun dir(): File? = sink?.dir

    fun v(
        tag: String,
        message: String,
    ) = log(Level.VERBOSE, tag, message, null)

    fun d(
        tag: String,
        message: String,
    ) = log(Level.DEBUG, tag, message, null)

    fun i(
        tag: String,
        message: String,
    ) = log(Level.INFO, tag, message, null)

    fun w(
        tag: String,
        message: String,
    ) = log(Level.WARN, tag, message, null)

    fun e(
        tag: String,
        message: String,
        error: Throwable? = null,
    ) = log(Level.ERROR, tag, message, error)

    /**
     * 写一条日志。
     *
     * 调用线程只做字符串拼接与内存入队，文件写入交给写盘线程；
     * 没有初始化时仍然记进内存尾巴，这样崩溃处理器还能拿到这些行。
     */
    fun log(
        level: Level,
        tag: String,
        message: String,
        error: Throwable? = null,
    ) {
        if (level.ordinal < minLevel.ordinal) return
        val now = Date()
        val line =
            buildString {
                append(timeFormat.get().format(now))
                append(' ').append(level.tag).append('/').append(tag)
                append(": ").append(message)
                if (error != null) {
                    append('\n').append(error.stackTraceToString())
                }
            }
        val ready: Sink?
        synchronized(lock) {
            tail.addLast(line)
            while (tail.size > TAIL_CAPACITY) tail.removeFirst()
            ready = sink
            if (ready == null) {
                // 目录还没就绪：先暂存，等 [startLogging] 发布 [sink] 后补写。
                pending.addLast(now to line)
                while (pending.size > TAIL_CAPACITY) pending.removeFirst()
            }
        }
        if (ready == null) return
        ready.handler.post { appendToFile(ready.dir, now, line) }
    }

    /**
     * 取内存里最近若干行。
     *
     * 崩溃处理器用它把"出事前的现场"一起写进崩溃文件——只留堆栈的话，
     * 真正的原因往往在崩溃之前的最后几行里。
     */
    fun recentLines(max: Int = TAIL_CAPACITY): List<String> =
        synchronized(lock) {
            tail.toList().takeLast(max)
        }

    /** 把内存尾巴拼成一段文本，供崩溃报告附件使用。 */
    fun recentText(max: Int = 120): String = recentLines(max).joinToString("\n")

    /** 当前正在写入的日志文件；尚未写过任何一行时返回 null。 */
    fun currentFile(): File? = activeFile

    /**
     * 导出全部日志到指定文件。
     *
     * 走纯文本拼接而不是复制文件：历史轮转的几份要合并成一份，用户才不用逐个翻。
     * 导出本身排到写盘线程上执行，排在所有待写日志之后，避免读到半行或漏掉最新内容。
     */
    fun exportTo(target: File): Boolean {
        val ready = sink ?: return false
        if (Looper.myLooper() == ready.handler.looper) {
            return runCatching { exportOnWriter(ready.dir, target) }.isSuccess
        }
        val done = CountDownLatch(1)
        var ok = false
        ready.handler.post {
            ok = runCatching { exportOnWriter(ready.dir, target) }.isSuccess
            done.countDown()
        }
        return runCatching { done.await(EXPORT_TIMEOUT_MS, TimeUnit.MILLISECONDS) && ok }.getOrDefault(false)
    }

    /** 在写盘线程上合并所有日志文件；跳过 [target] 自身，避免导出路径落在日志目录时把自己截断。 */
    private fun exportOnWriter(
        dir: File,
        target: File,
    ) {
        target.parentFile?.mkdirs()
        val targetPath = target.absoluteFile
        val files =
            dir
                .listFiles { f -> f.isFile && f.name.startsWith("coda-") && f.absoluteFile != targetPath }
                ?.sortedBy { it.name } ?: emptyList()
        target.bufferedWriter().use { out ->
            for (f in files) {
                out.write("===== ${f.name} =====\n")
                f.bufferedReader().useLines { lines ->
                    lines.forEach {
                        out.write(it)
                        out.write("\n")
                    }
                }
                out.write("\n")
            }
        }
    }

    /** 清空所有日志文件（保留当前会话继续写）。 */
    fun clear() {
        val ready = sink
        if (ready == null) {
            // 目录还没就绪：把内存里暂存的行也丢掉，避免启用后又被补写出来。
            synchronized(lock) {
                tail.clear()
                pending.clear()
            }
            return
        }
        // 排到写盘线程上执行：排在它前面的写入会先落地，随后一并被删掉，
        // 不会出现"清空之后又冒出一份旧内容"的竞态。
        ready.handler.post {
            ready.dir.listFiles { f -> f.isFile && f.name.startsWith("coda-") }?.forEach {
                runCatching { it.delete() }
            }
            activeFile = null
        }
        synchronized(lock) {
            tail.clear()
            pending.clear()
        }
        i("AppLog", "日志已清空")
    }

    private fun appendToFile(
        dir: File,
        now: Date,
        line: String,
    ) {
        runCatching {
            val file = File(dir, "coda-${fileFormat.get().format(now)}.log")
            if (file.isFile && file.length() > MAX_FILE_BYTES) rotate(dir, file)
            file.appendText(line + "\n")
            // 记录真正在写的文件：轮转/跨零点后文件名会变，调用方不能再按日期猜。
            activeFile = file
        }
    }

    /** 轮转：当前文件改名带序号，并删掉超出保留数量的旧文件。 */
    private fun rotate(
        dir: File,
        file: File,
    ) {
        val base = file.nameWithoutExtension
        for (i in MAX_ROTATED - 1 downTo 1) {
            val from = File(dir, "$base.$i.log")
            if (from.isFile) runCatching { from.renameTo(File(dir, "$base.${i + 1}.log")) }
        }
        val renamed = runCatching { file.renameTo(File(dir, "$base.1.log")) }.getOrDefault(false)
        if (!renamed) {
            // 改名失败（权限不足 / 文件被占用）时不能照旧追加，否则文件会无限超过上限。
            // 退而求其次清空当前文件，把大小拉回可控范围。
            runCatching { file.writeText("") }
        }
        // 只匹配 "base.数字.log" 这种轮转产物。不能用 startsWith("$base.")：
        // 正在写的 base.log 也满足它，排序后会被当成最旧的一份删掉。
        val rotatedPattern = Regex("^" + Regex.escape(base) + "\\.\\d+\\.log$")
        dir
            .listFiles { f -> f.isFile && rotatedPattern.matches(f.name) }
            ?.sortedByDescending { it.name }
            ?.drop(MAX_ROTATED)
            ?.forEach { runCatching { it.delete() } }
    }

    /**
     * 选定日志目录。
     *
     * 首选外部 media 目录（用户能直接看到、也能被其他应用读取），失败则退回私有目录。
     * 两者都要能写：这里实际写一个探针文件确认，不能只看目录是否存在。
     */
    private fun resolveDir(app: Context): File? {
        val candidates =
            buildList {
                runCatching {
                    app.getExternalMediaDirs()?.firstOrNull()?.let { add(File(it, "logs")) }
                }
                add(File(app.filesDir, "logs"))
            }
        for (dir in candidates) {
            val ok =
                runCatching {
                    dir.mkdirs()
                    val probe = File(dir, ".probe")
                    probe.writeText("ok")
                    val readable = probe.readText() == "ok"
                    probe.delete()
                    readable
                }.getOrDefault(false)
            if (ok) return dir
        }
        return null
    }

    private fun appVersion(app: Context): String =
        runCatching {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            // longVersionCode 是 API 28 才有的；minSdk 26 上要用 versionCode。
            val code =
                if (Build.VERSION.SDK_INT >= 28) {
                    info.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
            "${info.versionName} ($code)"
        }.getOrDefault("未知")
}
