package com.coda.mobileui.workspace

import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.ArchiveDirectory
import com.coda.mobileui.core.WorkspaceRoots
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.zip.ZipFile

/** 文件页 ZIP 解压。只清理本次解压创建的目录，不跟随其中的符号链接。 */
internal object WorkspaceZip {
    private const val MAX_EXTRACT_BYTES = 2L * 1024 * 1024 * 1024

    fun extract(
        pack: File,
        target: File,
        maxBytes: Long = MAX_EXTRACT_BYTES,
    ): Boolean =
        extractToNewDirectory(target) { stage ->
            ZipFile(pack).use { extractEntries(it, stage, maxBytes) }
        }

    /** 暂存目录与目标同级；发布前原子占用目标名，绝不复用或清理已有目录。 */
    internal fun extractToNewDirectory(
        target: File,
        beforeOpen: (Path) -> Unit = {},
        extract: (ArchiveDirectory) -> Boolean,
    ): Boolean =
        runCatching {
            val parent = target.absoluteFile.parentFile?.canonicalFile ?: return false
            val destination = parent.toPath().resolve(target.name)
            if (Files.exists(destination, NOFOLLOW_LINKS)) return false
            ArchiveDirectory.open(parent.toPath()) { root ->
                val temp = Files.createTempDirectory(root.path, ".coda-zip-")
                root.withNewChild(temp.fileName, beforeOpen) { stage ->
                    withRollback(root, stage) {
                        if (!extract(stage)) return@withRollback false
                        publish(root, stage, destination, beforeOpen)
                        true
                    }
                }
            }
        }.getOrDefault(false)

    // 预留两个目录流，覆盖回滚逐层打开子目录时的峰值。第一次清理用独立的迭代器；
    // 若描述符耗尽，释放预留后仍能在原有的父目录和暂存目录句柄上重新核验并重试。
    private fun withRollback(
        parent: ArchiveDirectory,
        stage: ArchiveDirectory,
        action: () -> Boolean,
    ): Boolean {
        var published = false
        var discarded = false
        val dot = stage.path.fileSystem.getPath(".")
        try {
            stage.stream.newDirectoryStream(dot, NOFOLLOW_LINKS).use { iterator ->
                try {
                    stage.stream.newDirectoryStream(dot, NOFOLLOW_LINKS).use { published = action() }
                } finally {
                    if (!published) discarded = WorkspaceRoots.discardPartial(parent, stage, iterator)
                }
            }
            return published
        } finally {
            if (!published && !discarded && !WorkspaceRoots.discardPartial(parent, stage)) {
                AppLog.w("WorkspaceFiles", "解压失败：无法安全清理暂存目录")
            }
        }
    }

    private fun publish(
        root: ArchiveDirectory,
        stage: ArchiveDirectory,
        destination: Path,
        beforeOpen: (Path) -> Unit,
    ) {
        root.checkCurrent()
        stage.checkCurrent()
        Files.createDirectory(destination)
        // move 可以覆盖空目录，所以必须先独占目标名。失败时只撤销本次空目录占位。
        root.withNewChild(destination.fileName, beforeOpen) { reservation ->
            try {
                stage.checkCurrent()
                reservation.checkCurrent()
                root.stream.move(stage.path.fileName, root.stream, destination.fileName)
            } catch (e: Exception) {
                runCatching {
                    reservation.checkCurrent()
                    root.stream.deleteDirectory(destination.fileName)
                }
                throw e
            }
        }
    }

    /** 在已创建的规范根目录下流式解压；越界或经过符号链接的条目跳过，其余条目继续。 */
    fun extractEntries(
        zip: ZipFile,
        stage: ArchiveDirectory,
        maxBytes: Long,
    ): Boolean {
        val root = stage.path
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var extracted = 0L
        for (entry in zip.entries()) {
            val name = entry.name
            if (name.startsWith("/") || name.contains("\u0000")) continue
            val out = root.resolve(name).normalize()
            if (!out.startsWith(root) || out == root) continue
            // normalize 不解析链接，按原路径逐层检查，连悬空链接也不能跟随。
            if (".." in name.split("/") || hasSymlink(root, out)) continue
            if (out.toFile().canonicalFile.toPath() != out) continue
            if (entry.isDirectory) {
                stage.ensureDirectory(out)
                continue
            }
            zip.getInputStream(entry).use { input ->
                stage.writeAtomically(out) { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        // 按实际解压字节数累计，不信任 ZIP 自报大小（#65）。
                        if (read > maxBytes - extracted) {
                            AppLog.w("WorkspaceFiles", "解压中断：累计超过上限 $maxBytes 字节")
                            throw IllegalStateException("解压超过上限")
                        }
                        output.write(buffer, 0, read)
                        extracted += read
                    }
                }
            }
        }
        return true
    }

    private fun hasSymlink(
        root: Path,
        out: Path,
    ): Boolean {
        var cursor = out
        while (cursor != root) {
            if (Files.isSymbolicLink(cursor)) return true
            cursor = cursor.parent
        }
        return Files.isSymbolicLink(root)
    }
}
