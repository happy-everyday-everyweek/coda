package com.coda.mobileui.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 会话与消息的本地缓存。
 *
 * 内核进程不在时（冷启动、崩溃重启、安装包替换中），界面上什么都看不到，
 * 用户连「上次聊到哪」都无从查。这里把最近的会话元数据与少量消息落盘，
 * 内核没起来时先拿它渲染，并进入只读状态。
 *
 * 几处刻意的取舍：
 *
 * 只缓存文本，不缓存工具调用与附件的完整结构。离线查看的价值是内容本身，
 * 而 parts 结构复杂、附件还带本机路径，复算与隐私成本都不划算。
 *
 * 有上限：会话列表 30 条，消息只留最近 [KEEP_MSG_SESSIONS] 个会话各
 * [MAX_MESSAGES] 条，其余按时间淘汰。缓存是「能看见上次聊了什么」，
 * 不是历史归档，无限增长会拖慢启动也占空间。
 *
 * 写盘走后台单线程 + 原子替换，失败一律静默。缓存不在关键路径上，
 * 不能因为它出错影响正常收发。
 */
object SessionCache {
    private const val DIR = "session_cache"
    private const val MAX_SESSIONS = 30
    private const val KEEP_MSG_SESSIONS = 5
    private const val MAX_MESSAGES = 200

    private val io =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "coda-session-cache").apply { isDaemon = true }
        }

    /**
     * 缓存读取的共享单线程执行器（#856）。
     *
     * 之前两条读取路径各自 `Thread { ... }.start()`：快速连点会话、或刷新连续失败时，
     * 每次读取都新建一条裸线程，线程数没有上界，也绕开了写路径统一的执行器纪律。
     * 收口到这一条单线程后，读取自然串行化，连续触发也只存在一个工作线程。
     * 与 [io] 分开是为了让读不被在途刷盘的**排队**挡住：写路径的 [scheduleFlush] /
     * [clear] 会把整段文件 I/O（含 [prune] 的多文件删除）跑在 [io] 线程上，读若共用
     * 同一条队列就得排在它们后面。这里不宣称「读不受磁盘延迟影响」——读盘本身仍要等 I/O。
     *
     * 空闲线程 30s 后回收（`allowCoreThreadTimeOut`，同 [Bg] 的 OCR #827 处置）：
     * 冷启动读完缓存后线程就退出，不必为偶发读取长期留一条线程。
     *
     * 只暴露 [Executor] 的 `execute`：这条池与 [io] 一样从不关闭
     * （关闭后的 `execute` 会抛 RejectedExecutionException，正是 [scheduleFlush] /
     * [clear] 用 `runCatching` 防的那个失败）。用窄类型让编译器挡住误调 `shutdown()`，
     * 而不是靠约定（OCR low #856）。因此读取的提交点也无需再套 `runCatching`。
     */
    private val readPool =
        ThreadPoolExecutor(
            1,
            1,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { r ->
            Thread(r, "coda-session-cache-read").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

    internal val readIo: Executor = readPool

    /** 文件名里允许的字符；其余一律替换成下划线。 */
    private val ILLEGAL_FILE_CHARS = Regex("[^A-Za-z0-9_-]")

    /**
     * 按线程复用摘要器。
     *
     * [msgFile] 在 [hasMessages] 里也会被调用，那是冷启动路径上的主线程 stat 探测，
     * 每次新建 MessageDigest 没必要（OCR low #830）。
     */
    private val DIGEST =
        object : ThreadLocal<java.security.MessageDigest>() {
            override fun initialValue(): java.security.MessageDigest = java.security.MessageDigest.getInstance("SHA-256")
        }

    private fun hex(bytes: ByteArray): String {
        val table = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(table[v ushr 4])
            out.append(table[v and 0x0F])
        }
        return out.toString()
    }

    /** 一条待缓存的消息：只留离线要显示的那四个字段。 */
    private class MsgRow(
        val id: String,
        val role: String,
        val createdAt: Long,
        val text: String,
    )

    /** 一批待写盘的消息，带提交时的代际号。 */
    private class Pending(
        val generation: Int,
        val rows: List<MsgRow>,
    )

    /**
     * 待落盘的会话快照。
     *
     * 流式输出时快照会连续刷新，每轮都全量写一次盘没有意义：同一会话只保留最新一份，
     * 排队的旧快照直接丢弃，最后落盘的仍然是最新内容。
     */
    private val pendingMessages = java.util.concurrent.ConcurrentHashMap<String, Pending>()
    private val pendingFlush = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 缓存的代际号。
     *
     * 登出清理与后台刷盘是并发的：清理只把目录删掉，排队中的写任务随后会把旧会话
     * 又写回来。清理时递增代际，旧任务发现自己过期就直接丢弃。
     */
    // AtomicInteger（OCR #822）：@Volatile Int 的 += 是非原子读改写，
    // 并发 clear 丢增量会让排队快照重新匹配代际、登出后旧数据复活。
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    /** 只拼路径，不建目录：读路径（has/load）要能纯 stat，不在主线程碰文件系统。 */
    private fun dirPath(ctx: Context): File = File(ctx.filesDir, DIR)

    /** 只有写路径需要建目录，读路径不应顺带 mkdirs。 */
    private fun dir(ctx: Context): File = dirPath(ctx).apply { mkdirs() }

    /**
     * 会话 id 压成文件名。
     *
     * 只替换非法字符会让 `a/b` 与 `a_b` 落成同一个文件，离线读到的就是别人的会话；
     * 末尾追加原串的短摘要，碰撞概率可以忽略。
     */
    private fun msgFile(
        ctx: Context,
        sessionId: String,
    ): File {
        val safe = sessionId.replace(ILLEGAL_FILE_CHARS, "_").take(48)
        val md = DIGEST.get() ?: java.security.MessageDigest.getInstance("SHA-256")
        md.reset()
        val digest = hex(md.digest(sessionId.toByteArray())).take(12)
        return File(dirPath(ctx), "msg_${safe}_$digest.json")
    }

    /** 是否有会话缓存；只看 stat，不读内容，冷启动时可以直接在主线程问。 */
    fun hasSessions(ctx: Context): Boolean = File(dirPath(ctx), "sessions.json").let { it.isFile && it.length() > 0 }

    /** 该会话是否有消息缓存；同样只做 stat。 */
    fun hasMessages(
        ctx: Context,
        sessionId: String,
    ): Boolean = msgFile(ctx, sessionId).let { it.isFile && it.length() > 0 }

    /** 写临时文件再改名：写到一半被杀不会留下半个 JSON 把整份缓存废掉。 */
    private fun writeAtomic(
        file: File,
        text: String,
        gen: Int,
    ) {
        io.execute {
            // 提交后、落地前再核对代际：期间发生过 clear 的话这份是登出前的旧内容，
            // 直接丢弃，避免 sessions.json 被重新写回、会话“复活”。
            if (gen != generation.get()) return@execute
            writeFileNow(file, text)
        }
    }

    /** 同上，但由调用方保证已经在缓存线程里执行。 */
    private fun writeFileNow(
        file: File,
        text: String,
    ) {
        runCatching {
            // 写路径统一在这里建目录：读路径（has*/load*）已不再顺带 mkdirs。
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                // 不要就地截断目标文件：失败时宁可丢新内容，也不要毁掉旧缓存。
                file.delete()
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    /** 缓存会话列表（含工作区路径，离线时也能显示它属于哪个工作区）。 */
    fun saveSessions(
        ctx: Context,
        list: List<ZSessionInfo>,
    ) {
        // 代际在序列化之前读：若序列化期间发生 clear，落地前的核对会发现过期而丢弃，
        // 不会把登出前的会话列表写回磁盘、让会话“复活”。
        val gen = generation.get()
        val array = JSONArray()
        for (s in list.take(MAX_SESSIONS)) {
            array.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("status", s.status)
                    .put("mode", s.mode)
                    .put("updatedAt", s.updatedAt)
                    .put("workspacePath", s.workspacePath ?: JSONObject.NULL)
                    .put("titleSource", s.titleSource ?: JSONObject.NULL),
            )
        }
        val payload = JSONObject().put("v", 1).put("sessions", array)
        writeAtomic(File(dir(ctx), "sessions.json"), payload.toString(), gen)
    }

    /**
     * 读回会话列表；没有缓存或缓存损坏时返回空表。
     *
     * 会同步读盘并解析整份 JSON，**必须在后台线程调用**：冷启动路径上主线程只做
     * [hasSessions] 的 stat 探测，真正的读盘放后台（当前调用方都走 [readIo]）。
     */
    fun loadSessions(ctx: Context): List<ZSessionInfo> {
        val file = File(dirPath(ctx), "sessions.json")
        if (!file.isFile) return emptyList()
        return runCatching {
            val array = JSONObject(file.readText()).optJSONArray("sessions") ?: return emptyList()
            val out = ArrayList<ZSessionInfo>(array.length())
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isEmpty()) continue
                out +=
                    ZSessionInfo(
                        id = id,
                        title = o.optString("title"),
                        status = o.optString("status"),
                        mode = o.optString("mode"),
                        updatedAt = o.optLong("updatedAt", 0L),
                        // JSON null 用 isNull 判定，不与字面量 "null" 比较：
                        // optString 对 null 的转换行为依实现而变，字符串比较也会
                        // 把恰好叫 "null" 的合法值误杀。
                        workspacePath = o.optString("workspacePath").takeIf { it.isNotEmpty() && !o.isNull("workspacePath") },
                        titleSource = o.optString("titleSource").takeIf { it.isNotEmpty() && !o.isNull("titleSource") },
                    )
            }
            out
        }.getOrDefault(emptyList())
    }

    /** 缓存某个会话的消息（只留文本，够离线看内容）。 */
    fun saveMessages(
        ctx: Context,
        sessionId: String,
        list: List<ZMessage>,
    ) {
        // 空列表是有效状态（消息被清空/删除）：必须落盘覆盖旧缓存，
        // 否则离线视图会一直展示已删除的内容。只有会话 id 缺失才跳过。
        if (sessionId.isEmpty()) return
        // 主线程只做一次浅拷贝并把文本取出来（纯字符串拼接，不碰磁盘），
        // 序列化与写盘全在缓存线程完成：历史变长后不会再卡住每轮对话。
        // 代际必须在取快照之前读：否则快照构造期间发生的 clear 会给旧内容打上新代际，
        // 刷盘时被判定有效而写回，登出后旧会话复活。
        val gen = generation.get()
        val rows =
            list.takeLast(MAX_MESSAGES).map {
                MsgRow(it.id, it.role, it.createdAt, it.text())
            }
        pendingMessages[sessionId] = Pending(gen, rows)
        scheduleFlush(ctx.applicationContext ?: ctx)
    }

    /** 把排队的快照写到盘上；同一时刻只有一个刷盘任务在跑。 */
    private fun scheduleFlush(ctx: Context) {
        if (!pendingFlush.compareAndSet(false, true)) return
        // 提交失败必须复位（OCR low #830）：池已 shutdown 时 execute 会抛
        // RejectedExecutionException，旗标卡在 true 会让此后所有快照都被丢弃，
        // 消息缓存静默失效到进程结束。
        runCatching {
            io.execute {
                try {
                    while (true) {
                        val id = pendingMessages.keys.firstOrNull() ?: break
                        val item = pendingMessages.remove(id) ?: continue
                        // 清理之后才轮到写盘的快照已经过期，写回去等于把刚清掉的会话复活。
                        if (item.generation != generation.get()) continue
                        writeMessages(ctx, id, item.rows)
                    }
                    prune(ctx)
                } finally {
                    pendingFlush.set(false)
                    // 刷盘期间可能又来了新快照，补一次调度，保证最后一次写入生效。
                    if (pendingMessages.isNotEmpty()) scheduleFlush(ctx)
                }
            }
        }.onFailure {
            pendingFlush.set(false)
            AppLog.w("SessionCache", "刷盘任务提交失败：${it.message}")
        }
    }

    private fun writeMessages(
        ctx: Context,
        sessionId: String,
        rows: List<MsgRow>,
    ) {
        runCatching {
            val array = JSONArray()
            // 只留尾部：离线看的是「聊到哪了」，前面几百条对判断上下文没有额外价值。
            for (m in rows) {
                array.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("role", m.role)
                        .put("createdAt", m.createdAt)
                        .put("text", m.text),
                )
            }
            val payload = JSONObject().put("v", 1).put("sessionId", sessionId).put("messages", array)
            writeFileNow(msgFile(ctx, sessionId), payload.toString())
        }
    }

    /** 读回某个会话的缓存消息；没有缓存或读失败时返回空表。只适用于「有就用、没有就算了」的场景，必须在后台线程调用。 */
    fun loadMessages(
        ctx: Context,
        sessionId: String,
    ): List<ZMessage> = readMessages(ctx, sessionId).messages ?: emptyList()

    /**
     * 一次缓存读取的结果（#772）。
     *
     * [messages] 为 null 表示「文件不存在或读不出来」，空表表示「持久化的就是空会话」。
     * 两者必须分开：清空消息是合法状态，把它当成读失败会让界面停在上一会话的内容上，
     * 而调用方已经回报了「打开成功」。
     */
    data class Read(
        val messages: List<ZMessage>?,
    ) {
        val ok: Boolean get() = messages != null
    }

    /**
     * 读缓存消息，区分「读不出」与「持久态为空」。
     *
     * 与 [loadSessions] 一样会同步读盘解析，**必须在后台线程调用**。
     */
    fun readMessages(
        ctx: Context,
        sessionId: String,
    ): Read {
        val file = msgFile(ctx, sessionId)
        if (!file.isFile) return Read(null)
        return runCatching {
            val array = JSONObject(file.readText()).optJSONArray("messages") ?: return Read(null)
            val out = ArrayList<ZMessage>(array.length())
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isEmpty()) continue
                val m = ZMessage(id, o.optString("role"))
                m.createdAt = o.optLong("createdAt", 0L)
                val text = o.optString("text")
                if (text.isNotEmpty()) m.parts.add(ZPart.Text(text))
                out += m
            }
            Read(out)
        }.getOrDefault(Read(null))
    }

    /** 只保留最近几个会话的消息文件，其余删掉；写盘残留的临时文件一并清理。 */
    private fun prune(ctx: Context) {
        runCatching {
            val files =
                dir(ctx)
                    .listFiles { f -> f.isFile }
                    ?.sortedByDescending { it.lastModified() }
                    ?: return
            for (f in files) {
                if (f.name.endsWith(".tmp")) {
                    runCatching { f.delete() }
                }
            }
            val msgs = files.filter { it.name.startsWith("msg_") && it.name.endsWith(".json") }
            for (f in msgs.drop(KEEP_MSG_SESSIONS)) {
                runCatching { f.delete() }
            }
        }
    }

    /** 清空全部缓存（退出登录、切换内核数据目录时用）。 */
    fun clear(ctx: Context) {
        // 先递增代际并丢掉排队快照，再删文件：否则后台刷盘会把会话又写回来。
        generation.incrementAndGet()
        pendingMessages.clear()
        // 同步删一次：登出/切目录返回后即便进程立刻被杀，或缓存线程还没轮到删除任务，
        // 明文缓存也已不在，不会在下次冷启动被重新渲染。删除量很小，代价可接受。
        deleteAll(ctx)
        // 再排一次到缓存线程兜底：它排在此前在途/排队的写任务之后，清掉可能在同步删除
        // 之后才落盘的旧数据（代际已递增，排队任务本身会自行丢弃）。
        runCatching {
            io.execute { deleteAll(ctx) }
        }.onFailure {
            // 池已 shutdown 时 execute 会抛 RejectedExecutionException；同步删除已完成，只记日志。
            AppLog.w("SessionCache", "清空缓存兜底任务提交失败：${it.message}")
        }
    }

    /** 删除缓存目录下的全部文件（同步，供 [clear] 使用）。 */
    private fun deleteAll(ctx: Context) {
        runCatching {
            dirPath(ctx).listFiles()?.forEach { f -> runCatching { f.delete() } }
        }
    }
}
