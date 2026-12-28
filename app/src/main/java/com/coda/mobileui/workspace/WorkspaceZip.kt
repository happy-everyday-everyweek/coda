package com.coda.mobileui.workspace

import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.WorkspaceRoots
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.util.zip.ZipFile

/** 文件页 ZIP 解压。只清理本次解压创建的目录，不跟随其中的符号链接。 */
internal object WorkspaceZip {
    private const val MAX_EXTRACT_BYTES = 2L * 1024 * 1024 * 1024

    fun extract(
        pack: File,
        target: File,
        maxBytes: Long = MAX_EXTRACT_BYTES,
    ): Boolean {
        // 从界面查重到后台开始解压有时间差；必须原子地取得新目录，不能复用已有目录或链接。
        val parent = target.absoluteFile.parentFile ?: return false
        val root =
            runCatching {
                Files.createDirectory(parent.canonicalFile.toPath().resolve(target.name))
            }.getOrElse { return false }
        val ok = runCatching { ZipFile(pack).use { extractEntries(it, root, maxBytes) } }.getOrDefault(false)
        if (!ok) WorkspaceRoots.discardPartial(root.toFile())
        return ok
    }

    /** 在已创建的规范根目录下流式解压；越界或经过符号链接的条目跳过，其余条目继续。 */
    fun extractEntries(
        zip: ZipFile,
        root: Path,
        maxBytes: Long,
    ): Boolean {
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
                Files.createDirectories(out)
                continue
            }
            Files.createDirectories(out.parent)
            zip.getInputStream(entry).use { input ->
                Files.newOutputStream(out, CREATE, TRUNCATE_EXISTING, NOFOLLOW_LINKS).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        // 按实际解压字节数累计，不信任 ZIP 自报大小（#65）。
                        extracted += read
                        if (extracted > maxBytes) {
                            AppLog.w("WorkspaceFiles", "解压中断：累计超过上限 $maxBytes 字节")
                            return false
                        }
                        output.write(buffer, 0, read)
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
