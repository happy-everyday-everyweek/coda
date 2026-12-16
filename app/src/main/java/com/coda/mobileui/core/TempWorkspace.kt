package com.coda.mobileui.core

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 未选工作区时的临时工作区（#1098）。
 *
 * 之前新会话必须先选工作区，否则发送按钮置灰；用户只是想问一句话，却被迫先想
 * 「代码放哪」。现在未选工作区直接发送，就落到 `Coda/Workspace/tmp/{时间戳}`：
 * 路径可读、按时间唯一，事后想保留内容再把它当普通工作区用即可。
 *
 * 临时目录会随使用堆积，所以每次新建后按名字（即时间）保留最近 [KEEP] 个，
 * 更旧的整棵删掉。只清理名字符合 `yyyyMMdd-HHmmss` 的目录：用户自己建的
 * 同名工作区或别的东西一律不碰，删除范围必须可预测。
 */
internal object TempWorkspace {
    /** 保留的临时工作区个数。 */
    const val KEEP = 20

    /** 时间戳格式：可读、字典序即时间序，清理时不必读文件时间。 */
    private const val PATTERN = "yyyyMMdd-HHmmss"

    /** 只认这个形状的目录名，避免误删用户自己的目录。 */
    private val STAMP = Regex("""\d{8}-\d{6}""")

    private val FORMATTER = DateTimeFormatter.ofPattern(PATTERN)

    /** 一次解析的结果：成功给目录，失败给可展示的原因。 */
    data class Outcome(
        val dir: File?,
        val error: String?,
    ) {
        val ok: Boolean get() = dir != null
    }

    /** 时间戳名字，例如 `20260102-030405`。 */
    fun stamp(
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = FORMATTER.format(Instant.ofEpochMilli(now).atZone(zone))

    /** 临时工作区的父目录：`<根目录>/Workspace/tmp`。 */
    fun tmpRoot(root: File): File = File(File(root, "Workspace"), "tmp")

    /**
     * 决定新会话用哪个目录。
     *
     * 显式选择永远优先（#1098 第 5 条）：只有 [explicit] 为空才落到临时目录。
     * 显式路径不存在时报错而不是悄悄换成临时目录——用户选了却没生效比直接失败更难查。
     */
    fun resolve(
        explicit: String?,
        root: File,
        now: Long,
        pruneNow: Boolean = true,
    ): Outcome {
        if (!explicit.isNullOrBlank()) {
            val dir = File(explicit)
            // 存在但不是目录（选到了文件）与根本不存在要分开报：同一句「不存在」
            // 会让用户对着一个明明看得见的路径反复重试。
            return when {
                dir.isDirectory -> Outcome(dir, null)
                dir.exists() -> Outcome(null, "所选工作区不是目录：$explicit")
                else -> Outcome(null, "所选工作区不存在：$explicit")
            }
        }
        return prepare(root, now, pruneNow)
    }

    /**
     * 建好（或复用）本次的临时工作区。
     *
     * [pruneNow] 为假时把清理留给调用方（发送路径在后台线程做）：待删目录里可能
     * 有 Agent 克隆下来的大仓库，删整棵树不能压在主线程上。
     */
    fun prepare(
        root: File,
        now: Long,
        pruneNow: Boolean = true,
    ): Outcome {
        val base = tmpRoot(root)
        val dir = File(base, stamp(now))
        // mkdirs 返回 false 既可能是「已存在」也可能是「失败」，所以建完再判一次 isDirectory：
        // 同一秒内连发两条消息会命中同一个目录，这不是错误。
        val created =
            try {
                dir.isDirectory || dir.mkdirs() || dir.isDirectory
            } catch (_: Exception) {
                false
            }
        if (!created) return Outcome(null, "无法创建临时工作区：${dir.absolutePath}")
        val writable =
            try {
                dir.canWrite()
            } catch (_: Exception) {
                false
            }
        if (!writable) return Outcome(null, "临时工作区不可写：${dir.absolutePath}")
        if (pruneNow) prune(base)
        return Outcome(dir, null)
    }

    /** 只保留最近 [keep] 个临时工作区，更旧的整棵删除；失败不抛，清理是尽力而为。 */
    fun prune(
        tmpRoot: File,
        keep: Int = KEEP,
    ) {
        val entries =
            try {
                tmpRoot.listFiles()
            } catch (_: Exception) {
                null
            } ?: return
        // 符号链接一律不碰：临时工作区里跑过的 Agent 可以随手建一个指向
        // 外部目录的链接，名字同样是时间戳形状，跟着删就会删到工作区之外。
        val stamps = entries.filter { it.isDirectory && !it.isSymlink() && STAMP.matches(it.name) }.sortedBy { it.name }
        val limit = maxOf(keep, 0)
        if (stamps.size <= limit) return
        stamps.dropLast(limit).forEach { deleteRecursive(it) }
    }

    /**
     * 建好的临时目录如果最终没用上（会话没建成），整棵删掉，别留空壳。
     * 只在确认目录是我们刚建的那一个时调用，不对外做通用删除入口。
     */
    fun discard(dir: File) = deleteRecursive(dir)

    /**
     * 删除一棵目录。
     *
     * 不跟随符号链接：`isDirectory` 对指向目录的链接也返回 true，递归进去就会
     * 删掉链接目标（用户自己选的 `ln -s /sdcard/... tmp/20260102-030405`）。
     * 链接本身作为叶子删掉即可，目标不受影响。
     */
    private fun deleteRecursive(file: File) {
        try {
            val descend = file.isDirectory && !file.isSymlink()
            if (descend) file.listFiles()?.forEach { deleteRecursive(it) }
            file.delete()
        } catch (_: Exception) {
            // 清理失败留着就行：下次新建时会再试，不能因为它让本次发送失败。
        }
    }

    /** `isDirectory` 会把指向目录的链接也算进来，删除路径必须先排除它们。 */
    private fun File.isSymlink(): Boolean =
        try {
            java.nio.file.Files
                .isSymbolicLink(toPath())
        } catch (_: Exception) {
            // 拿不到就按「是链接」处理：宁可少删，不可越界。
            true
        }
}
