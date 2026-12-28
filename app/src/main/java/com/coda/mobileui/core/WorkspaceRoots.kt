package com.coda.mobileui.core

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView

/**
 * 工作区根目录的选择与旧目录迁移决策（#764、#765、#769）。
 *
 * 三条 Issue 都出在「失败之后怎么办」上，而且都只在存储异常的设备上出现：
 *
 * - 创建失败直接 error() 抛异常，主线程调用点没接住，启动崩溃（#764）。
 *   这里改成返回可空结果 + 原因，由调用方决定降级 UI。
 * - 拷贝半途失败留下不完整 brand 目录，下次 `!brand.exists()` 为假不再重试，
 *   工作区静默指向半份拷贝（#765）。失败必须清掉残留。
 * - 迁移彻底失败时 `usable(brand)` 的 mkdirs 副作用建出空目录，
 *   legacy 数据被永久孤立（#769）。判定必须无副作用，失败优先回 legacy。
 */
internal object WorkspaceRoots {
    /** 一次根目录解析的结果。 */
    data class Picked(
        val dir: File?,
        /** 回落到私有目录的原因；null 表示没回落。 */
        val fallbackReason: String?,
        /** 迁移失败的说明；null 表示没有失败。 */
        val migrationWarning: String?,
    ) {
        val ok: Boolean get() = dir != null
    }

    /**
     * 目录是否可用，**不带创建副作用**（#769）。
     *
     * 用于「这个目录已经存在且能写吗」的判断。要不要创建由调用方显式决定，
     * 否则一次失败的判定会留下空目录，把后续重试的机会抹掉。
     */
    fun existsUsable(dir: File): Boolean =
        try {
            dir.isDirectory && dir.canWrite()
        } catch (_: Exception) {
            false
        }

    /** 存在或能创建，且可写。只在真的要落地时用。 */
    fun ensureUsable(dir: File): Boolean =
        try {
            (dir.isDirectory || dir.mkdirs()) && dir.canWrite()
        } catch (_: Exception) {
            false
        }

    /**
     * 迁移一步的决定。
     *
     * @param brandExists 目标目录是否已存在（判定无副作用）
     * @param legacyExists 旧目录是否存在
     */
    enum class Migration {
        /** 什么都不用做。 */
        NONE,

        /** 该尝试把 legacy 改名成 brand。 */
        MOVE,
    }

    fun migrationStep(
        brandExists: Boolean,
        legacyExists: Boolean,
    ): Migration = if (!brandExists && legacyExists) Migration.MOVE else Migration.NONE

    /**
     * 改名与拷贝都失败后该用哪个目录。
     *
     * 优先 legacy（数据完整可用），其次 brand（可能已部分可用），都没有才返回 null。
     * 绝不能返回一个刚被 mkdirs 建出来的空 brand：那会让完整的旧数据永久不可见。
     *
     * 残留限制（OCR medium）：判据只有 [existsUsable]（isDirectory + canWrite），
     * 分不清「空但可写」的 brand 是用户数据还是早前 mkdirs 的产物，所以这类目录
     * 在 legacy 不可用时同样会被返回——WorkspaceRootsTest
     * 「旧目录不可用而新目录可用时用新目录」已把该行为固化成契约，这里不能加
     * 非空校验。#769 的实际防线在调用方：迁移前探测目标是否已存在、失败后
     * discardPartial 清残留，保证进来时 brand 不是本次误建的空目录。
     */
    fun afterFailedMigration(
        legacy: File,
        brand: File,
    ): File? =
        when {
            existsUsable(legacy) -> legacy
            existsUsable(brand) -> brand
            else -> null
        }

    /**
     * 拷贝失败后清理残留（#765）。
     *
     * 递归删除不可逆：只在「拷贝失败且 brand 是我们本次创建」时才准调用，
     * 调用方必须先确认 brand 在迁移前不存在，否则会把用户已有的目录删掉。
     *
     * 这个前提在函数内无法自证（OCR medium）：创建时刻没有可靠来源，分不清
     * 「本次误建」与「用户早已存在」。防线在调用方——迁移前探测目标是否出现
     * （TOCTOU），拷贝失败后核对 FileAlreadyExistsException，确认不是并发写入
     * 才允许走到这里。新增调用方时必须复刻同样的前置检查。
     */
    fun discardPartial(brand: File): Boolean =
        runCatching {
            val path = brand.absoluteFile.toPath()
            if (Files.notExists(path, NOFOLLOW_LINKS)) return true
            val base = brand.absoluteFile.parentFile?.canonicalFile ?: return false
            ArchiveDirectory.open(base.toPath()) { parent ->
                deleteTree(parent.stream, path.fileName)
            }
        }.isSuccess

    /** 解压失败时只认本次打开的暂存目录，不能重新按路径认领同名替身。 */
    fun discardPartial(
        parent: ArchiveDirectory,
        stage: ArchiveDirectory,
    ): Boolean =
        runCatching {
            deleteTree(parent.stream, stage.path.fileName, stage)
        }.isSuccess

    // 逐层相对目录描述符打开和删除；即使检查后被换成链接，也不会进入链接目标。
    private fun deleteTree(
        parent: SecureDirectoryStream<Path>,
        name: Path,
        stage: ArchiveDirectory? = null,
        createdDirectories: Set<Any>? = stage?.createdDirectories,
    ) {
        val view = parent.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
        val attrs = view.readAttributes()
        val key = checkNotNull(attrs.fileKey())
        check(stage == null || key == stage.key) { "待清理的目录已被替换" }
        if (!attrs.isDirectory) {
            parent.deleteFile(name)
            return
        }
        check(createdDirectories == null || key in createdDirectories) { "待清理的子目录已被替换" }

        fun deleteContents(child: SecureDirectoryStream<Path>) {
            check(child.directoryKey() == key) { "待清理的目录已被替换" }
            for (entry in child) deleteTree(child, entry.fileName, createdDirectories = createdDirectories)
        }

        // 占位目录可能因描述符耗尽而打开失败，回滚时直接使用仍固定着的暂存目录。
        if (stage != null) {
            deleteContents(stage.stream)
        } else {
            parent.newDirectoryStream(name, NOFOLLOW_LINKS).use(::deleteContents)
        }
        check(view.readAttributes().fileKey() == key) { "待清理的目录已被替换" }
        parent.deleteDirectory(name)
    }
}
