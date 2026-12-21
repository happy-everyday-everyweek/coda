package com.coda.mobileui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.AppLog
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃拦截：不闪退——落盘日志并展示崩溃页面（独立 :crash 进程，主进程结束也不影响展示）。
 */
object CrashGuard {
    /** 检查与置位必须原子：并发 install 时两个线程都过 if 会重复包装处理器链。 */
    private val installed =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    fun install(app: Application) {
        // :crash 进程不安装：崩溃页自身抛异常时（坏主题、渲染超大日志 OOM、OEM Activity
        // 问题等），这里再起一个 CrashActivity 会陷入同进程崩溃循环，只会不断写新崩溃
        // 文件、永远显示不出页面。交给平台默认处理器结束该进程。
        if (isCrashProcess()) return
        if (!installed.compareAndSet(false, true)) return
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                saveAndShow(app, thread, throwable)
            } catch (_: Throwable) {
            }
            // 不再转发给系统默认处理器：它会在崩溃页展示前就把进程杀掉，
            // 延迟 kill 与自绘崩溃页都会失效（用户只看到闪退）。
        }
    }

    /**
     * 当前是否 :crash 进程（崩溃页自己的进程）。
     * API 28+ 用 Application.getProcessName；更低版本读 /proc/self/cmdline。
     * 读不出时按非 :crash 处理：宁可多装一次处理器，不能让主进程漏掉防护。
     */
    private fun isCrashProcess(): Boolean {
        val name =
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                runCatching { Application.getProcessName() }.getOrNull()
            } else {
                runCatching {
                    File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
                }.getOrNull()
            }
        return name != null && name.endsWith(":crash")
    }

    /** Intent 里的日志摘要上限：远低于 Binder 1MB 事务限制，字符数按 UTF-16 计。 */
    internal const val INTENT_LOG_LIMIT = 64 * 1024

    /** 超长正文只保留尾部（堆栈在末尾，最有诊断价值），并标注全文位置提示。 */
    internal fun tailForIntent(
        context: android.content.Context,
        body: String,
    ): String =
        if (body.length <= INTENT_LOG_LIMIT) {
            body
        } else {
            context.getString(R.string.crash_log_truncated) + "\n" + body.takeLast(INTENT_LOG_LIMIT)
        }

    private fun saveAndShow(
        app: Application,
        thread: Thread,
        throwable: Throwable,
    ) {
        // 先挂一个**兜底**看门狗，再做落盘与展示（#737）。
        //
        // 之前把 kill 投递到主 Looper：崩溃发生在主线程时 Looper 已经退出，
        // 那条 postDelayed 永远不会执行；而转发系统处理器又已被移除，
        // 结果是进程僵死——没有 UI 线程、不重启、也不弹系统崩溃框。
        //
        // 兜底期限给得比正常宽限期长得多：外部媒体目录可能是慢速 FUSE，
        // 写日志 + 起 Activity 超过 700ms 很常见，用 700ms 兜底会在写一半时
        // 把进程杀掉（崩溃文件截断、崩溃页根本没起来）。正常路径走完全流程后
        // 另起一次 700ms 的 scheduleKill，谁先到谁生效。
        scheduleKill(WATCHDOG_MS)
        // PrintWriter 用 use 包裹（#646）：崩溃路径本身也可能再抛异常，
        // 不关闭会漏掉 flush，堆栈尾部可能缺失。
        val sw = StringWriter()
        PrintWriter(sw).use { throwable.printStackTrace(it) }
        // 崩溃前的最后若干行日志是找根因的关键：只有堆栈时，原因往往在上一屏，
        // 而 logcat 在用户设备上拿不到，崩溃一过就被刷掉。
        val before = AppLog.recentText(200)
        val body =
            buildString {
                append("时间: ")
                append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                append('\n')
                append("线程: ").append(thread.name).append('\n')
                append("异常: ").append(throwable.toString()).append("\n\n")
                append("===== 崩溃前日志 =====\n")
                if (before.isEmpty()) {
                    append("(无运行期日志)\n")
                } else {
                    append(before).append('\n')
                }
                append("\n===== 堆栈 =====\n")
                append(sw.toString())
            }
        // 同时写进运行日志：崩溃之后用户翻日志也能直接看到这一段，不必去找崩溃文件。
        AppLog.e("Crash", "未捕获异常（${thread.name}）：$throwable", throwable)
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        // 只在真正落盘成功后才记路径；失败时保持 null，由崩溃页自己显示「未保存」。
        // 原来这里预填展示文案再塞进 EXTRA_PATH，会让崩溃页把一句人话当路径用。
        var saved: String? = null
        // 外部媒体目录不可写（未挂载、权限被回收）时回退应用私有目录：
        // 只试一次外部路径会让崩溃日志彻底丢失，而这正是排查问题唯一的一手材料。
        val candidates =
            buildList {
                app.getExternalMediaDirs()?.firstOrNull()?.let { add(File(it, "logs")) }
                add(File(app.filesDir, "run-logs"))
            }
        for (dir in candidates) {
            val ok =
                try {
                    dir.mkdirs()
                    val f = File(dir, "crash-$ts.txt")
                    // 先写 .tmp 再改名：写到一半失败（磁盘满、FUSE 错误）时不会留下
                    // 截断的 crash 文件，读的一方也就不会看到缺失尾部的假现场。
                    val tmp = File(dir, "crash-$ts.txt.tmp")
                    try {
                        tmp.writeText(body)
                        if (!tmp.renameTo(f)) throw java.io.IOException("rename 失败: $tmp")
                    } catch (e: Throwable) {
                        tmp.delete()
                        throw e
                    }
                    saved = f.absolutePath
                    true
                } catch (_: Throwable) {
                    false
                }
            if (ok) break
        }
        val intent = Intent(app, CrashActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        // Intent extras 走 Binder（约 1MB 事务上限）：完整日志可能超限导致
        // startActivity 抛 TransactionTooLargeException。只带尾部摘要，
        // 崩溃页按 EXTRA_PATH 从文件读全文（跨进程可读同一文件）。
        intent.putExtra(CrashActivity.EXTRA_LOG, tailForIntent(app, body))
        // 没有落盘成功就不带路径：让崩溃页自己显示「未保存」，而不是拿它当文件路径。
        saved?.let { intent.putExtra(CrashActivity.EXTRA_PATH, it) }
        try {
            app.startActivity(intent)
        } catch (e: Throwable) {
            // OCR #819：这里是最后防线，必须连 Error 一起接住（CrashActivity
            // 类加载/校验失败、OEM 上的 NoSuchMethodError 等）；漏出去会被
            // install 的外层 catch 吞掉并跳过 scheduleKill，进程僵死。
            AppLog.e("Crash", "崩溃页启动失败：${e.javaClass.simpleName}: ${e.message}")
        }
        // 落盘与展示都走完了，现在按正常宽限期结束进程；兜底看门狗仍在跑，
        // 谁先到谁生效（killProcess 幂等）。
        scheduleKill()
    }

    /** 给崩溃页留出的展示时间：它在 :crash 独立进程，杀主进程不影响它。 */
    internal const val KILL_DELAY_MS = 700L

    /**
     * 兜底看门狗期限。
     *
     * 覆盖「落盘 + 起 Activity」的最坏耗时（外部媒体目录可能是慢速 FUSE）。
     * 只有流程卡死或提前抛异常时它才生效，正常路径由 KILL_DELAY_MS 先结束进程。
     */
    internal const val WATCHDOG_MS = 8_000L

    /**
     * 在独立线程上延迟结束本进程（#737）。
     *
     * 不用主 Looper：崩溃可能就发生在主线程，那时 Looper 已退出，投递的任务不会执行。
     * 守护线程 + 捕获 InterruptedException，进程被别的路径先结束时也不会留下挂起线程。
     */
    internal fun scheduleKill(delayMs: Long = KILL_DELAY_MS) {
        try {
            Thread({
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    // 被唤醒也照样终止：这里的目的就是确保进程不会僵死。
                }
                try {
                    Process.killProcess(Process.myPid())
                } catch (_: Throwable) {
                }
            }, "coda-crash-kill").apply { isDaemon = true }.start()
        } catch (_: Throwable) {
            // 崩溃本身就是 OOM 时（含 native pthread_create failed），连线程都起不来。
            // 这时立刻结束进程，宁可没有宽限期，也不能回到僵死状态。
            try {
                Process.killProcess(Process.myPid())
            } catch (_: Throwable) {
            }
        }
    }
}

/** 崩溃展示页（独立进程）。 */
class CrashActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 没有落盘成功时 Intent 里不带路径：不把「未保存」这种展示文案当路径用。
        val path = intent.getStringExtra(EXTRA_PATH)
        // 优先从文件读全文：Intent 只带尾部摘要（Binder 事务上限），
        // 文件读失败（未写入/被清理）才退回摘要。上限防异常大文件撑爆内存。
        val fallback = intent.getStringExtra(EXTRA_LOG) ?: getString(R.string.crash_no_log)
        val pathText =
            if (path == null) {
                getString(R.string.crash_not_saved)
            } else {
                getString(R.string.crash_log_path, path)
            }
        val dark =
            (
                resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK
            ) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        setContent {
            // 崩溃页不依赖 CodaTheme/SettingsStore：只做最基本的 Material3 配色，
            // 尽量少引入「崩溃之后再次崩」的风险（与旧页直接用系统 TextView 同思路）。
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                CrashScreen(
                    title = getString(R.string.crash_title),
                    pathText = pathText,
                    initialLog = fallback,
                    closeLabel = getString(R.string.crash_close),
                    onClose = { finish() },
                )
            }
        }
        if (path == null) return
        // 文件全文放到后台线程读：最多 256KB，外部/FUSE 存储可能很慢，同步读会拖住
        // 首帧，甚至在这个「必须出画面」的页面上弹 ANR。读完再替换文本。
        // 连线程都起不来（OOM）时保持摘要显示，不能让崩溃页自己再崩一次。
        runCatching {
            Thread({
                val log = readLog(path)
                if (log != null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) logText.value = log
                    }
                }
            }, "coda-crash-read").apply { isDaemon = true }.start()
        }
    }

    /** 文件读完后异步替换的日志正文；先显示 Intent 摘要保证首帧尽快出来。 */
    private val logText = mutableStateOf<String?>(null)

    /**
     * 读崩溃文件全文；超过单屏上限只读尾部。
     * 返回 null 表示文件不可用或读失败，调用方保留 Intent 摘要。
     */
    private fun readLog(path: String): String? =
        runCatching {
            val f = File(path)
            if (!f.isFile || f.length() <= 0) return@runCatching null
            // OCR #819：整读 8MB 会变成 ~16MB String 喂给可选中的 TextView，
            // 布局/测量足以让这个「必须活下来」的页面卡死或 OOM。
            // 超过 UI 安全上限只读尾部（与 tailForIntent 同思路），保留最新现场。
            if (f.length() <= MAX_CRASH_FILE_BYTES) {
                f.readText()
            } else {
                java.io.RandomAccessFile(f, "r").use { raf ->
                    // 按字节 seek 可能落在 UTF-8 多字节序列中间：先丢弃被截断的
                    // 首行（读到第一个换行），从整行处开始解码，避免开头乱码。
                    val startByte = (raf.length() - MAX_CRASH_FILE_BYTES).coerceAtLeast(0)
                    raf.seek(startByte)
                    raf.readLine()
                    // 用 seek 之后的剩余字节数读取：文件长度在期间变化也不会
                    // readFully 抛 EOFException，导致整段日志退回更短的摘要。
                    val size = (raf.length() - raf.filePointer).coerceIn(0L, MAX_CRASH_FILE_BYTES).toInt()
                    val tail = ByteArray(size)
                    raf.readFully(tail)
                    "(日志过大，仅显示最后 256KB)\n" + String(tail, Charsets.UTF_8)
                }
            }
        }.getOrNull()

    @Composable
    @Suppress("FunctionName")
    private fun CrashScreen(
        title: String,
        pathText: String,
        initialLog: String,
        closeLabel: String,
        onClose: () -> Unit,
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = pathText,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
                SelectionContainer(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = logText.value ?: initialLog,
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                    Text(text = closeLabel)
                }
            }
        }
    }

    companion object {
        const val EXTRA_LOG = "log"
        const val EXTRA_PATH = "path"

        /** 崩溃页单屏读取上限：正常日志几十 KB；256KB 对 TextView 布局仍是安全量级。 */
        private const val MAX_CRASH_FILE_BYTES = 256L * 1024
    }
}
