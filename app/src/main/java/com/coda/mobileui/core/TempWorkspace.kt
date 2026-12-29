package com.coda.mobileui.core

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 未选工作区时的临时工作区（#1098）。创建和回收共用一把锁，只在后台调用。
 * 同一秒也必须独占目录；成功回调后会话列表可能还没同步，本进程继续保护该路径。
 */
internal class TempWorkspace {
    companion object {
        val shared = TempWorkspace()
        const val KEEP = 20
        private const val MARKER = ".coda-temp"
        private val NAME = Regex("""\d{8}-\d{6}-[a-f0-9-]{36}""")
        private val FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        fun stamp(
            now: Long,
            zone: ZoneId = ZoneId.systemDefault(),
        ): String = FORMATTER.format(Instant.ofEpochMilli(now).atZone(zone))

        fun tmpRoot(root: File): File = File(File(root, "Workspace"), "tmp")
    }

    // 以请求身份而不是路径作凭据：同一路径的显式选择也可能有多个在途请求。
    class Outcome(
        val dir: File?,
        val error: String?,
        val owned: Boolean = false,
    ) {
        val ok: Boolean get() = dir != null
    }

    private val pending = mutableSetOf<Outcome>()
    private val active = mutableSetOf<File>()

    @Synchronized
    fun resolve(
        explicit: String?,
        root: File,
        now: Long,
    ): Outcome {
        if (!explicit.isNullOrBlank()) {
            val dir = File(explicit)
            // 存在但不是目录（选到了文件）与根本不存在要分开报：同一句「不存在」
            // 会让用户对着一个明明看得见的路径反复重试。
            val outcome =
                when {
                    dir.isDirectory -> Outcome(dir, null)
                    dir.exists() -> Outcome(null, "所选工作区不是目录：$explicit")
                    else -> Outcome(null, "所选工作区不存在：$explicit")
                }
            if (outcome.ok) pending.add(outcome)
            return outcome
        }
        return prepare(root, now)
    }

    @Synchronized
    fun prepare(
        root: File,
        now: Long,
    ): Outcome {
        val base = tmpRoot(root)
        val dir = File(base, "${stamp(now)}-${UUID.randomUUID()}")
        return try {
            base.mkdirs()
            // mkdir 本身是排他的。不能在失败后把已存在的目录当成自己建的。
            if (!dir.mkdir()) return Outcome(null, "无法创建临时工作区：$dir")
            Files.write(File(dir, MARKER).toPath(), dir.name.toByteArray(), StandardOpenOption.CREATE_NEW)
            Outcome(dir, null, owned = true).also { pending.add(it) }
        } catch (_: Exception) {
            Outcome(null, "无法创建或写入临时工作区：$dir")
        }
    }

    /** 会话创建的唯一完成入口。列表未就绪时不修剪；失败只能回收本次预留的空壳。 */
    @Synchronized
    fun finish(
        outcome: Outcome,
        success: Boolean,
        sessionPaths: List<String>?,
    ) {
        if (!pending.remove(outcome)) return
        val dir = outcome.dir ?: return
        if (success) active.add(dir)
        if (!outcome.owned) return
        if (!success) {
            removeUnused(dir, references(sessionPaths.orEmpty()) ?: return)
        } else if (sessionPaths != null) {
            prune(dir.parentFile ?: return, sessionPaths)
        }
    }

    /** 只认本版本创建且有匹配凭据的目录；旧时间戳目录没有归属证据，一律保留。 */
    @Synchronized
    fun prune(
        tmpRoot: File,
        sessionPaths: List<String>,
        keep: Int = KEEP,
    ) {
        val entries = runCatching { tmpRoot.listFiles() }.getOrNull() ?: return
        val older = entries.filter { owned(it) }.sortedBy { it.name }.dropLast(keep.coerceAtLeast(0))
        if (older.isEmpty()) return
        val inUse = references(sessionPaths) ?: return
        older.forEach { removeUnused(it, inUse) }
    }

    private fun owned(dir: File): Boolean =
        runCatching {
            val marker = File(dir, MARKER)
            NAME.matches(dir.name) && !Files.isSymbolicLink(dir.toPath()) && dir.isDirectory &&
                !Files.isSymbolicLink(marker.toPath()) && marker.isFile &&
                marker.length() == dir.name.length.toLong() && marker.readText() == dir.name
        }.getOrDefault(false)

    // 解析失败时放弃回收。按批次只解析一次，避免逐个候选目录重复访问所有会话路径。
    private fun references(sessionPaths: List<String>): Set<Path>? =
        runCatching {
            val paths = active + pending.mapNotNull { it.dir } + sessionPaths.map { File(it) }
            paths.mapTo(mutableSetOf()) { it.canonicalFile.toPath() }
        }.getOrNull()

    private fun removeUnused(
        dir: File,
        references: Set<Path>,
    ) {
        // 目录中一旦有用户/Agent 文件，就不再是可安全回收的空壳。绝不递归删除，
        // 即使检查后又有文件出现，delete() 也会因目录非空而失败。
        runCatching {
            if (!owned(dir)) return
            val target = dir.canonicalFile.toPath()
            if (references.any { it.startsWith(target) }) return
            if (dir.list()?.singleOrNull() != MARKER) return
            if (File(dir, MARKER).delete()) dir.delete()
        }
    }
}
