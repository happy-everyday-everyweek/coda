package com.coda.mobileui.workspace

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

/** 解码之前的原始字节版本也要随预读正文一起传递（含 BOM、非 UTF-8 编码）。 */
internal data class EditorContent(
    val text: String,
    val charset: Charset,
    val lossy: Boolean,
    val version: String,
)

/**
 * 编辑器保存的判定与落盘（#789、#790、#791、#793）。
 *
 * 四条 Issue 的后果都是不可逆的数据丢失，而且都藏在界面时序里，
 * 放在 Activity/Page 里无法单测，所以把决策与写盘抽到这里：
 *
 * - 外部改过磁盘且本地有未保存修改时必须先确认，不能静默覆盖（#789）。
 * - 写盘必须先写同目录临时文件再改名：原地截断时进程死掉就没了原文（#790）。
 * - 编码用 REPORT 而不是默认 REPLACE：GBK 文件里的 emoji 会被换成问号（#790）。
 * - 文件被删除的标签是 detached，不是压缩包只读：脏判定要保留（#793）。
 * - 判脏不能依赖去抖后的结果：等长替换后立刻关标签会丢编辑（#791）。
 */
internal object EditorSavePolicy {
    /** 编辑器此刻的状态。 */
    data class State(
        val readOnlyPreview: Boolean = false,
        val hasTarget: Boolean = false,
        val detached: Boolean = false,
        val dirty: Boolean = false,
        val externalConflict: Boolean = false,
    )

    /** 保存前该做什么。 */
    enum class Verdict {
        /** 可以直接写。 */
        SAVE,

        /** 磁盘被外部改过且本地脏：必须先问用户。 */
        CONFIRM_OVERWRITE,

        /** 压缩包内文件，只读。 */
        BLOCKED_ARCHIVE,

        /** 目标文件已被删除：正文还在，但没有写回目标。 */
        BLOCKED_DETACHED,
    }

    fun decide(s: State): Verdict =
        when {
            s.readOnlyPreview -> Verdict.BLOCKED_ARCHIVE

            // detached 单独成立也要拦住：文件被删后 editing 可能仍非空，
            // 只看 hasTarget 会放行，写盘又把已删的文件重新建出来（OCR medium）。
            s.detached || !s.hasTarget -> Verdict.BLOCKED_DETACHED

            // 只要有未处理的外部冲突就要确认，不看当前是否脏：
            // 用户可能改过之后又撤销回原文，dirty 变回 false 而冲突仍在，
            // 这时保存依然是一次真实写入，会把外部改动覆盖掉。
            s.externalConflict -> Verdict.CONFIRM_OVERWRITE

            else -> Verdict.SAVE
        }

    /**
     * 这个状态下要不要跟踪脏标记（#793）。
     *
     * detached（文件被删）仍然要跟踪：正文还在编辑框里，关标签前必须问。
     * 只有压缩包内预览是真的不可写，才不跟踪。
     */
    fun tracksDirty(s: State): Boolean = !s.readOnlyPreview

    /**
     * 判脏（#791）。
     *
     * [debouncePending] 为真表示逐字比较还没跑。此时不能沿用旧的 dirty 值：
     * 等长替换（改一个字）在 200ms 窗口内 dirty 仍是 false，
     * 用户此刻关标签就会丢掉编辑。这里直接现算。
     */
    fun isDirty(
        original: String,
        current: String,
        debouncePending: Boolean,
    ): Boolean = original != current

    /** 一次编码的结果。 */
    data class Encoded(
        val bytes: ByteArray?,
        val error: String?,
    ) {
        val ok: Boolean get() = bytes != null
    }

    /**
     * 按指定编码转字节，不可映射字符报错而不是替换（#790）。
     *
     * `String.toByteArray(charset)` 用的是 REPLACE：GBK 文件里粘一个 emoji
     * 会被静默换成 '?'，保存后原文永久损坏。这里用 REPORT，让调用方给出
     * 「改用 UTF-8 保存」这样的明确选择。
     */
    fun encode(
        text: String,
        charset: Charset,
    ): Encoded =
        try {
            val encoder =
                charset
                    .newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            val buf = encoder.encode(java.nio.CharBuffer.wrap(text))
            val out = ByteArray(buf.remaining())
            buf.get(out)
            Encoded(out, null)
        } catch (e: Exception) {
            Encoded(null, "${charset.name()} 无法表示部分字符（${e.javaClass.simpleName}）")
        }

    /** 修改时间可能相同或倒退，版本只取决于真实字节。 */
    fun version(bytes: ByteArray): String = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun diskVersion(file: File): String {
        if (Files.notExists(file.toPath())) return "missing"
        check(file.isFile)
        // 读入后可能被外部替换成大文件，不要再整份读进内存。
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return Base64.getEncoder().encodeToString(hash.digest())
    }

    sealed interface WriteResult {
        data class Saved(
            val version: String,
        ) : WriteResult

        data class Conflict(
            val version: String,
        ) : WriteResult

        object Failed : WriteResult
    }

    // 不同窗口或符号链接可能指向同一目标。按真实路径分锁，让检查与替换不能相互穿插。
    private val writeLocks = Array(32) { Any() }

    fun writeChecked(
        target: File,
        bytes: ByteArray,
        expected: String,
        current: () -> Boolean = { true },
    ): WriteResult {
        val path = runCatching { target.canonicalPath }.getOrNull() ?: return WriteResult.Failed
        return synchronized(writeLocks[path.hashCode() and writeLocks.lastIndex]) {
            var conflict: String? = null
            val saved =
                writeAtomic(target, bytes) { real ->
                    val version = diskVersion(real)
                    if (version != expected) conflict = version
                    current() && version == expected
                }
            if (saved) WriteResult.Saved(version(bytes)) else conflict?.let { WriteResult.Conflict(it) } ?: WriteResult.Failed
        }
    }

    /**
     * 原子写：同目录临时文件 + 改名（#790）。
     *
     * 不用原地 writeBytes：它先截断再写，中途进程被杀或 IO 失败，
     * 原文已经没了而新内容只写了一半。改名在同一文件系统上是原子的，
     * 任何时刻读到的要么是旧全文要么是新全文。
     *
     * 临时文件用 createTempFile 排他创建：可预测的 nanoTime 名字 + 非排他创建
     * 会被路径上预置的文件/符号链接劫持（OCR high）。内容写完先 fsync 临时文件、
     * 改名后再 fsync 父目录，目录项与内容都真正落盘才敢说「已保存」（OCR high）。
     */
    fun writeAtomic(
        target: File,
        bytes: ByteArray,
        beforeReplace: (File) -> Boolean = { true },
    ): Boolean {
        // 目标若是符号链接，renameTo 换掉的是目录项本身：链接被换成普通文件、
        // 真实目标一字未改，用户却看到「已保存」（OCR medium）。先解析到链接
        // 指向的真实文件，写盘与改名都落在真实路径上，链接本身得以保留。
        val real = resolveRealTarget(target) ?: return false
        var tmp: File? = null
        return try {
            val prefix = real.name + "."
            val tmpFile =
                File.createTempFile(
                    // createTempFile 要求前缀至少 3 个字符。
                    if (prefix.length >= 3) prefix else prefix.padEnd(3, '_'),
                    ".save",
                    real.absoluteFile.parentFile,
                )
            tmp = tmpFile
            // File.writeBytes 只把内容写进页缓存，进程被杀/掉电时目录项可能
            // 指向零长度或半截 inode（OCR high）。显式 fsync 后才改名。
            FileOutputStream(tmpFile).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            // 临时文件是默认权限：直接改名会把可执行脚本的执行位抹掉、
            // 把 0600 的私有文件放宽。先把原文件的权限位原样搬过去；
            // 搬不动就放弃这次保存，不能以放宽的权限落盘。
            if (!copyMode(real, tmpFile)) return false
            // 必须在临时文件写完、权限搬好之后复核；确认只授权覆盖用户看到的那一版。
            if (!beforeReplace(real)) return false
            if (tmpFile.renameTo(real)) {
                // 改名后 fsync 父目录，目录项也落盘，掉电后不会出现
                // 「内容已写、目录项仍指向旧文件」的半完成态（OCR high）。
                syncDir(real.absoluteFile.parentFile)
                true
            } else {
                // 目标被目录占用等情况：改名失败，原文未被动过。
                false
            }
        } catch (e: Exception) {
            false
        } finally {
            tmp?.let { if (it.exists()) runCatching { it.delete() } }
        }
    }

    /**
     * 解析 [target] 指向的真实文件：只有最后一段是符号链接时才解析，
     * 避免连父目录里的链接一起归一、扩大行为变化。解析不了（链接成环、
     * 目标不存在等）返回 null：宁可保存失败，也不能退回链接路径让 renameTo
     * 把链接本身换掉（OCR medium）。
     */
    private fun resolveRealTarget(target: File): File? =
        if (runCatching {
                java.nio.file.Files
                    .isSymbolicLink(target.toPath())
            }.getOrDefault(false)
        ) {
            runCatching { target.canonicalFile }.getOrNull()
        } else {
            target
        }

    /** fsync 目录；不支持或失败时只放弃这层保证，不影响保存结果。 */
    private fun syncDir(dir: File?) {
        if (dir == null) return
        runCatching {
            java.nio.channels.FileChannel
                .open(dir.toPath(), java.nio.file.StandardOpenOption.READ)
                .use { it.force(true) }
        }
    }

    /**
     * 把 [from] 的完整权限位复制到 [to]；文件不存在时什么都不做。
     *
     * 不能用 canRead()/canWrite() + setReadable(..., ownerOnly=false)：
     * 前者反映的是**当前进程**的有效访问（root 下 0600 也返回 true），
     * 后者把位写给**所有用户**——0600 的私有文件会被放宽成全局可读写，
     * 恰好制造了注释声称要防的泄露（OCR high）。用 Os.stat 取真实 mode
     * 再 Os.chmod 原样搬运，组/其他位与特殊位都不失真。
     * 复制失败必须让整次保存失败：宁可保存不了，也不能以放宽的权限落盘。
     *
     * stat/chmod 的注入点：Android 上是 Os，JVM 单测里换成 NIO 的 POSIX 权限。
     *
     * 默认实现先试 Os，失败（JVM stub 抛 RuntimeException）退回 NIO：
     * 单测不必显式注入也能真实校验权限位，而不是走「读不到就放弃」分支。
     */
    internal var modeOps: ModeOps = AndroidModeOps

    internal interface ModeOps {
        /** 读不到权限（非 POSIX 文件系统等）时返回 null。 */
        fun mode(path: String): Int?

        fun apply(
            path: String,
            mode: Int,
        ): Boolean
    }

    private object AndroidModeOps : ModeOps {
        override fun mode(path: String): Int? =
            runCatching {
                android.system.Os
                    .stat(path)
                    .st_mode and 0xFFF
            }.recoverCatching { nioMode(path) ?: throw IllegalStateException("no posix") }
                .getOrNull()

        override fun apply(
            path: String,
            mode: Int,
        ): Boolean =
            runCatching { android.system.Os.chmod(path, mode) }
                .recoverCatching { if (!nioApply(path, mode)) throw IllegalStateException("chmod failed") }
                .isSuccess

        private fun nioMode(path: String): Int? =
            runCatching {
                val ps =
                    java.nio.file.Files
                        .getPosixFilePermissions(
                            java.nio.file.Paths
                                .get(path),
                        )
                var m = 0
                java.nio.file.attribute.PosixFilePermission.values().forEachIndexed { i, perm ->
                    if (perm in ps) m = m or (1 shl (8 - i))
                }
                m
            }.getOrNull()

        private fun nioApply(
            path: String,
            mode: Int,
        ): Boolean =
            runCatching {
                val all =
                    java.nio.file.attribute.PosixFilePermission
                        .values()
                val ps = all.filterIndexed { i, _ -> mode and (1 shl (8 - i)) != 0 }.toSet()
                java.nio.file.Files
                    .setPosixFilePermissions(
                        java.nio.file.Paths
                            .get(path),
                        ps,
                    )
            }.isSuccess
    }

    private fun copyMode(
        from: File,
        to: File,
    ): Boolean {
        if (!from.isFile) return true
        val mode = modeOps.mode(from.absolutePath)
        if (mode == null) {
            // isFile 刚成功、stat 却失败：异常状态，不能按默认权限落盘
            // （那正是本次要防的放宽）。宁可保存失败让用户重试（OCR medium）。
            com.coda.mobileui.core.AppLog
                .w("EditorSave", "读不到原文件权限位，放弃原子写：${from.name}")
            return false
        }
        // 只搬 rwx（0777）：setuid/setgid/sticky 不复制——特权进程下保存
        // 带 setuid-root 的文件会把该位重新种到新内容上，等于编辑器可被
        // 用来(重)植 setuid 二进制（OCR medium）。普通编辑不需要这些位。
        if (!modeOps.apply(to.absolutePath, mode and 0x1FF)) {
            com.coda.mobileui.core.AppLog
                .w("EditorSave", "复制权限位失败，放弃原子写：${from.name}")
            return false
        }
        return true
    }
}
