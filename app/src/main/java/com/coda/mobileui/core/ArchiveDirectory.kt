package com.coda.mobileui.core

import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * 固定恢复根的目录描述符。所有不可信的子路径都逐级、相对已打开的目录操作，
 * 不把检查过的绝对路径再交给 open / rename / unlink。缺少安全目录流时拒绝写入。
 */
internal class ArchiveDirectory private constructor(
    val path: Path,
    val stream: SecureDirectoryStream<Path>,
    private val anchor: ArchiveDirectory? = null,
) {
    val key = stream.directoryKey()

    // 暂存树中只允许进入我们建的目录，包括回滚时。备份根则允许原有的真实目录。
    private val owned = if (anchor == null) null else hashSetOf(key)

    companion object {
        private val executableMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x"))

        fun <T> open(
            path: Path,
            action: (ArchiveDirectory) -> T,
        ): T {
            val expected = path.directoryKey()
            return Files.newDirectoryStream(path).use { stream ->
                check(stream is SecureDirectoryStream<Path>) { "文件系统不支持安全目录操作" }
                val root = ArchiveDirectory(path, stream)
                check(root.key == expected) { "目录已被替换" }
                action(root)
            }
        }
    }

    fun checkCurrent() {
        check(path.directoryKey() == key) { "目录已被替换" }
    }

    /** 只用于刚创建的空目录。回调接管之前打开失败，也要撤销本次创建。 */
    fun <T> withNewChild(
        name: Path,
        beforeOpen: (Path) -> Unit,
        action: (ArchiveDirectory) -> T,
    ): T {
        require(!name.isAbsolute && name.nameCount == 1 && name.toString() !in setOf("", ".", ".."))
        checkCurrent()
        val expected = stream.entryKey(name)
        var acquired = false
        try {
            val childPath = path.resolve(name)
            beforeOpen(childPath)
            return stream.newDirectoryStream(name, NOFOLLOW_LINKS).use { child ->
                val directory = ArchiveDirectory(childPath, child, this)
                check(directory.key == expected) { "子目录已被替换" }
                acquired = true
                action(directory)
            }
        } finally {
            if (!acquired) {
                // 不再打开目录（可能已耗尽描述符），只相对父句柄删除身份未变的空目录。
                runCatching { if (stream.entryKey(name) == expected) stream.deleteDirectory(name) }
            }
        }
    }

    fun ensureDirectory(directory: Path) = withDirectory(directory) { }

    /** 同目录新建、写完关闭后再原子替换：旧文件、硬链接别名和链接目标都不会被截断。 */
    fun <T> writeAtomically(
        file: Path,
        executable: Boolean = false,
        write: (OutputStream) -> T,
    ): T {
        require(file == file.normalize() && file != path)
        return withDirectory(file.parent) { parent ->
            val temp = path.fileSystem.getPath(".coda-${UUID.randomUUID()}.tmp")
            // 创建临时文件时一并设置执行位，不能发布后按路径 chmod（目标可能已被替换）。
            val options = setOf(WRITE, CREATE_NEW, NOFOLLOW_LINKS)
            val channel = if (executable) parent.newByteChannel(temp, options, executableMode) else parent.newByteChannel(temp, options)
            var tempKey: Any? = null
            try {
                val result =
                    Channels.newOutputStream(channel).use { output ->
                        tempKey = parent.entryKey(temp)
                        write(output)
                    }
                checkCurrent()
                check(file.parent.directoryKey() == parent.directoryKey()) { "父目录已被替换" }
                check(tempKey == parent.entryKey(temp)) { "暂存文件已被替换" }
                parent.move(temp, parent, file.fileName)
                result
            } catch (e: Throwable) {
                runCatching { if (tempKey == parent.entryKey(temp)) parent.deleteFile(temp) }
                throw e
            }
        }
    }

    // 暂存根的流只能迭代一次。逐层扫描并逆序删目录，重新进入时仍逐段检查身份，
    // 不补建消失的目录。withDirectory 前进时关闭上一层，任意深度最多另用两个目录流。
    fun deleteStageContents(root: SecureDirectoryStream<Path>) {
        val created = checkNotNull(owned)
        check(root.directoryKey() == key) { "暂存目录已被替换" }
        val directories = mutableListOf<Pair<Path, Any>>()

        fun scan(
            path: Path,
            dir: SecureDirectoryStream<Path>,
        ) {
            for (entry in dir) {
                val name = entry.fileName
                val attrs = dir.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
                if (attrs.isDirectory) {
                    val key = checkNotNull(attrs.fileKey())
                    check(key in created) { "待清理的子目录已被替换" }
                    directories.add(path.resolve(name) to key)
                } else {
                    dir.deleteFile(name)
                }
            }
        }

        scan(path, root)
        var index = 0
        while (index < directories.size) {
            val (path, key) = directories[index++]
            withDirectory(path, create = false) { dir ->
                check(dir.directoryKey() == key)
                scan(path, dir)
            }
        }
        for ((path, key) in directories.asReversed()) {
            withDirectory(path.parent, create = false) { dir ->
                check(dir.entryKey(path.fileName) == key)
                dir.deleteDirectory(path.fileName)
            }
        }
    }

    private fun <T> withDirectory(
        directory: Path,
        create: Boolean = true,
        action: (SecureDirectoryStream<Path>) -> T,
    ): T {
        require(directory.startsWith(path) && directory == directory.normalize())
        checkCurrent()
        var current = stream
        try {
            if (directory != path) {
                for (name in path.relativize(directory)) {
                    val next =
                        try {
                            current.newDirectoryStream(name, NOFOLLOW_LINKS)
                        } catch (missing: NoSuchFileException) {
                            if (!create) throw missing
                            createChild(current, name)
                            current.newDirectoryStream(name, NOFOLLOW_LINKS)
                        }
                    val previous = current
                    current = next
                    if (previous !== stream) previous.close()
                    if (owned != null) {
                        check(current.directoryKey() in owned) { "解压目录已被替换" }
                    }
                }
            }
            return action(current)
        } finally {
            if (current !== stream) current.close()
        }
    }

    // SecureDirectoryStream 没有 mkdirat。在可信根创建随机空目录，再相对描述符移入，
    // 不能对条目的父链调用 createDirectories（中途换成链接会在根外建目录）。
    private fun createChild(
        parent: SecureDirectoryStream<Path>,
        name: Path,
    ) {
        val base = anchor ?: this
        base.checkCurrent()
        val temp = Files.createTempDirectory(base.path, ".coda-dir-").fileName
        try {
            owned?.add(base.stream.entryKey(temp))
            base.stream.move(temp, parent, name)
        } catch (e: Exception) {
            runCatching { base.stream.deleteDirectory(temp) }
            throw e
        }
    }
}

internal fun SecureDirectoryStream<Path>.directoryKey(): Any =
    checkNotNull(getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey())

internal fun SecureDirectoryStream<Path>.entryKey(name: Path): Any {
    val view = getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
    return checkNotNull(view.readAttributes().fileKey())
}

private fun Path.directoryKey(): Any {
    val attrs = Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    check(attrs.isDirectory) { "不是目录或目录已被替换" }
    return checkNotNull(attrs.fileKey())
}
