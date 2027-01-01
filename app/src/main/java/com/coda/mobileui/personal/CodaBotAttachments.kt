package com.coda.mobileui.personal

import android.content.Context
import com.coda.mobileui.core.AppLog
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 专用目录本身即持久清单，重启无需恢复旁路索引：只回收本版 UUID 和旧版时间戳命名的副本。
 * 单份 20 MiB；总计 100 MiB / 256 份（包括空文件、未交付的预留）。不为腾空间删引用。
 * 开页、导入时回收拷入满 7 天的无引用副本，用户确认可跳过宽限期。绝不触碰来源 Uri。
 */
internal object CodaBotAttachments {
    private const val FILE_LIMIT = 20L * 1024 * 1024
    private const val TOTAL_LIMIT = 100L * 1024 * 1024
    private const val COUNT_LIMIT = 256
    private const val ID = "(?:bot-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|[0-9]{13})-"
    private val managed = Regex("^$ID")
    private val reference = Regex("/coda-bot/attachments/($ID)")
    private val reservations = ConcurrentHashMap<File, Long>()
    private val references = mutableMapOf<References, Set<String>>()

    // 只存路径标识，不持有页面、正文或 Context。草稿覆盖，事件循环累加，退出时释放。
    class References {
        fun replace(text: String) {
            val ids = idsIn(text).toSet()
            synchronized(references) {
                if (ids.isEmpty()) references.remove(this) else references[this] = ids
            }
        }

        fun retain(text: String) {
            val ids = idsIn(text).toSet()
            if (ids.isNotEmpty()) synchronized(references) { references[this] = references[this].orEmpty() + ids }
        }

        fun clear() {
            synchronized(references) { references.remove(this) }
        }
    }

    private fun idsIn(text: String) = reference.findAll(text).map { it.groupValues[1] }

    private fun directory(ctx: Context): File {
        val root = File(ctx.filesDir, "coda-bot")
        val dir = File(root, "attachments")
        check(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(dir.toPath())) { "附件目录异常" }
        check(dir.isDirectory || dir.mkdirs()) { "无法创建附件目录" }
        return dir
    }

    private fun files(dir: File): List<File> =
        checkNotNull(dir.listFiles()) { "无法读取附件目录" }
            .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }

    /** 开页共用同一次历史读取，不能因目录异常阻止历史显示。 */
    fun loadHistory(ctx: Context): List<CodaBotMessage> =
        synchronized(CodaBotStore) {
            val history = CodaBotStore.messages(ctx)
            runCatching { cleanLocked(ctx, confirmed = false, history) }
                .onFailure { AppLog.w("CodaBot", "附件回收失败：${it.message}") }
            history
        }

    /** 与历史写入共用锁：不能在读取旧快照后，误删刚落盘且已解除在途保护的文件。 */
    fun clean(
        ctx: Context,
        confirmed: Boolean = false,
    ): Int = synchronized(CodaBotStore) { cleanLocked(ctx, confirmed) }

    private fun cleanLocked(
        ctx: Context,
        confirmed: Boolean,
        loaded: List<CodaBotMessage>? = null,
    ): Int {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)
        val candidates =
            files(directory(ctx)).filter { file ->
                managed.containsMatchIn(file.name) && !reservations.containsKey(file) &&
                    (confirmed || file.lastModified() in 1..cutoff)
            }
        if (candidates.isEmpty()) return 0
        val history = loaded ?: CodaBotStore.messages(ctx)
        if (CodaBotStore.lastReadPartial) {
            check(!confirmed) { "历史读取不完整，暂不清理附件" }
            return 0
        }
        val retained = mutableSetOf<String>()
        for (message in history) {
            retained += idsIn(message.text)
            retained += idsIn(message.replyToText)
        }
        var deleted = 0
        for (file in candidates) {
            val id = managed.find(file.name)!!.value
            if (id in retained || synchronized(references) { references.values.any { id in it } }) continue
            check(file.delete()) { "部分附件未能清理" }
            deleted++
        }
        return deleted
    }

    /** 先预留再打开流；不持锁等待外部 provider，也不相信它声明的大小。 */
    fun copy(
        ctx: Context,
        name: String,
        declared: Long,
        open: () -> InputStream,
    ): File {
        val tooLarge = "附件过大（上限 20 MB）"
        val full = "附件空间不足，请先清理未使用的附件"
        check(declared <= FILE_LIMIT) { tooLarge }
        val (target, limit) =
            synchronized(CodaBotStore) {
                cleanLocked(ctx, confirmed = false)
                val dir = directory(ctx)
                val existing = files(dir)
                val remaining = TOTAL_LIMIT - existing.sumOf { reservations[it] ?: Files.size(it.toPath()) }
                check(existing.size < COUNT_LIMIT && remaining > 0 && declared <= remaining) { full }
                val limit = minOf(remaining, FILE_LIMIT)
                val file = File(dir, "bot-${UUID.randomUUID()}-${File(name).name}")
                check(file.createNewFile()) { "无法创建附件" }
                reservations[file] = limit
                file to limit
            }
        try {
            open().use { source ->
                target.outputStream().use { sink ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        check(read > 0) { "无法读取文件" }
                        total += read
                        check(total <= FILE_LIMIT) { tooLarge }
                        check(total <= limit) { full }
                        sink.write(buffer, 0, read)
                    }
                    reservations[target] = total
                }
            }
            return target
        } catch (failure: Throwable) {
            target.delete()
            delivered(target)
            throw failure
        }
    }

    /** UI 接管路径后才解除保护，避免刚拷完、尚在主线程队列里的文件被清掉。 */
    fun delivered(target: File) {
        reservations.remove(target)
    }
}
