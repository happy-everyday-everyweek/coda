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
        keep: Int = KEEP,
        pruneNow: Boolean = true,
    ): Outcome {
        if (!explicit.isNullOrBlank()) {
            val dir = File(explicit)
            return if (dir.isDirectory) Outcome(dir, null) else Outcome(null, "所选工作区不存在：$explicit")
        }
        return prepare(root, now, keep, pruneNow)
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
        keep: Int = KEEP,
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
        if (pruneNow) prune(base, keep)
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
        val stamps = entries.filter { it.isDirectory && STAMP.matches(it.name) }.sortedBy { it.name }
        val limit = maxOf(keep, 0)
        if (stamps.size <= limit) return
        stamps.dropLast(limit).forEach { deleteRecursive(it) }
    }

    private fun deleteRecursive(file: File) {
        try {
            if (file.isDirectory) file.listFiles()?.forEach { deleteRecursive(it) }
            file.delete()
        } catch (_: Exception) {
            // 清理失败留着就行：下次新建时会再试，不能因为它让本次发送失败。
        }
    }
}
