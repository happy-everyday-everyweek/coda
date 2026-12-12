package com.coda.mobileui.core

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 导入前的回滚点（#1107）。
 *
 * `importPackage` 边解压边覆盖：中途失败（磁盘满、权限、条目损坏）时本机数据
 * 已经写了一半，而 `shared_prefs`、`databases`、`rootfs` 被写坏一半是无法自愈的。
 * 原先唯一的处理是「失败也重启应用以恢复一致状态」——那其实是承认回不来。
 *
 * ## 做法
 *
 * 导入前把**将要被覆盖的分类**按普通备份包的格式写一份到 `noBackupFilesDir`，
 * 失败时再把它导回去。用同一套包格式而不是另建机制：回滚本身就是一次导入，
 * 校验、路径防护、上限全部复用，不存在「回滚路径比导入路径更宽松」的缺口。
 *
 * ## 约束（issue 明确要求）
 *
 * - 回滚点会占双倍存储，**必须在界面上说清**；
 * - 空间不足时优雅跳过而不是失败：没有回滚点也应当允许导入，只是要如实告知；
 * - 不写进包格式：`SCHEMA` 不变，回滚点是纯运行时机制；
 * - 导入成功后删除，失败恢复后也删除（留着只会在下次导入前被覆盖）。
 */
internal object BackupRollback {
    /**
     * 回滚点所在目录（`noBackupFilesDir/backup-rollback`）。
     *
     * 单独一层目录而不是直接放在 noBackupFilesDir 根下：导出侧要按目录名
     * 整体跳过它，散着放就得逐文件判断，漏一个就会把回滚包打进备份里。
     */
    const val DIR_NAME = "backup-rollback"

    /** 回滚点文件名：固定名字，一次只保留最新一份。 */
    private const val FILE_NAME = "rollback-point.zip"

    /** 随包记录的元信息（分类、时间），用于启动时判断该不该恢复。 */
    private const val META_NAME = "rollback-point.json"

    /**
     * 回滚点体积上限。
     *
     * issue 建议 2GB。超过就跳过：为了一次可能成功的导入先占掉 2GB，
     * 在本来就可能「磁盘满」的场景里只会让导入更容易失败。
     */
    const val MAX_BYTES = 2L * 1024 * 1024 * 1024

    /** 建点结果。每种都要能直接展示给用户，不能只说「跳过」。 */
    sealed interface Outcome {
        /** 已建好，[categories] 是它覆盖的分类。 */
        data class Created(
            val categories: Set<BackupCategory>,
            val bytes: Long,
        ) : Outcome

        /**
         * 没有建点，但导入可以继续。
         *
         * [reason] 必须能解释「为什么没有」以及「失败后不能回滚」——
         * 用户需要在按下确认前就知道这一点。
         */
        data class Skipped(
            val reason: String,
        ) : Outcome
    }

    private fun pointDir(ctx: Context): File = File(ctx.noBackupFilesDir, DIR_NAME)

    private fun pointFile(ctx: Context): File = File(pointDir(ctx), FILE_NAME)

    private fun metaFile(ctx: Context): File = File(pointDir(ctx), META_NAME)

    /**
     * 导入前建点：把 [willRestore] 里的分类打成回滚包。
     *
     * 只打包**包里确实存在**的分类。未包含的分类导入时本来就不动，
     * 把它们也打进回滚点纯属浪费空间，还会在回滚时把它们一并覆盖回去。
     *
     * 调用方必须放后台线程：这里会遍历 rootfs。
     */
    fun create(
        ctx: Context,
        willRestore: Set<BackupCategory>,
        onProgress: DataBackup.ProgressListener = DataBackup.ProgressListener { },
    ): Outcome {
        if (willRestore.isEmpty()) return Outcome.Skipped("包里没有可恢复的分类")
        // 先按分类估算体积，超上限就不必真的写一遍再删。
        val sizes = runCatching { DataBackup.categorySizes(ctx) }.getOrDefault(emptyMap())
        val estimated = willRestore.sumOf { sizes[it] ?: 0L }
        if (estimated > MAX_BYTES) {
            return Outcome.Skipped(
                "预计 ${DataBackup.formatBytes(estimated)}，超过回滚点上限 " +
                    "${DataBackup.formatBytes(MAX_BYTES)}；本次导入失败将无法自动回滚",
            )
        }
        // 估算之外还要看真实可用空间：估算只看要备份的内容，没算上同时存在
        // 的旧回滚点与导入本身要解压出来的量。留一倍余量，宁可不建点也不要在
        // 写回滚点的途中把磁盘写满——那正好是导入最容易失败的时刻。
        val free = runCatching { ctx.noBackupFilesDir.usableSpace }.getOrDefault(0L)
        if (free in 1 until estimated * 2) {
            return Outcome.Skipped(
                "可用空间 ${DataBackup.formatBytes(free)} 不足回滚所需的两倍 " +
                    "${DataBackup.formatBytes(estimated * 2)}；本次导入失败将无法自动回滚",
            )
        }

        val target = pointFile(ctx)
        val tmp = File(pointDir(ctx), "$FILE_NAME.tmp")
        return try {
            pointDir(ctx).mkdirs()
            runCatching { tmp.delete() }
            tmp.outputStream().use { out ->
                DataBackup.writeRollbackPackage(ctx, out, willRestore, onProgress)
            }
            // 先写临时文件再改名：写到一半失败时不能留下一个看起来可用的回滚点，
            // 否则失败路径会拿一个截断的包去恢复，把半截状态变成更糟的状态。
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return Outcome.Skipped("回滚点写入失败（无法落盘）；本次导入失败将无法自动回滚")
            }
            val bytes = target.length()
            metaFile(ctx).writeText(
                JSONObject()
                    .put("createdAt", System.currentTimeMillis())
                    .put("bytes", bytes)
                    .put("categories", BackupCategory.toJson(willRestore))
                    .toString(),
            )
            Outcome.Created(willRestore, bytes)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            runCatching { target.delete() }
            AppLog.w(TAG, "回滚点创建失败：${t.message}")
            Outcome.Skipped("回滚点创建失败（${t.message ?: "未知错误"}）；本次导入失败将无法自动回滚")
        }
    }

    /** 是否存在可用回滚点。 */
    fun hasPoint(ctx: Context): Boolean = pointFile(ctx).let { it.isFile && it.length() > 0 }

    /**
     * 把回滚点导回去。
     *
     * 回滚点本身就是一个合法备份包，直接走 [DataBackup.importLocal]——
     * 不另写一条恢复路径，校验与路径防护完全一致。失败时**不删**回滚点：
     * 那是唯一一份能恢复的数据，删掉等于放弃。
     */
    fun restore(
        ctx: Context,
        onProgress: DataBackup.ProgressListener = DataBackup.ProgressListener { },
    ): Result<Int> =
        runCatching {
            val file = pointFile(ctx)
            if (!file.isFile) throw IllegalStateException("没有可用的回滚点")
            DataBackup.importLocal(ctx, file, onProgress)
        }.onFailure { AppLog.w(TAG, "回滚失败：${it.message}") }

    /** 删除回滚点（导入成功、或回滚完成后调用）。 */
    fun discard(ctx: Context) {
        runCatching { pointFile(ctx).delete() }
        runCatching { metaFile(ctx).delete() }
    }

    /**
     * 启动时恢复未完成的导入（#1107）。
     *
     * 导入过程中应用被强杀，数据就停在「写了一半」的状态：回滚点还在，
     * 但没有任何进程会去用它。这里在核心启动**之前**跑一次恢复，
     * 让重启后的数据回到导入前。
     *
     * 必须在核心读到用户数据之前调用：`CoreRuntime.start` 的后台线程开头，
     * 它本来就排在拉起内核之前，是唯一不需要新增同步机制的位置。
     *
     * 失败时保留回滚点，下次启动再试——删掉它等于放弃唯一一份可恢复的数据。
     */
    fun recoverPending(ctx: Context): Boolean {
        if (!hasPoint(ctx)) return false
        AppLog.i(TAG, "检测到未完成的导入，开始回滚")
        val result = restore(ctx)
        return if (result.isSuccess) {
            discard(ctx)
            lastNotice =
                "上次导入未完成，已自动恢复到导入前的状态（回滚 ${result.getOrDefault(0)} 个条目）"
            AppLog.i(TAG, "启动回滚完成：${result.getOrDefault(0)} 个条目")
            true
        } else {
            AppLog.w(TAG, "启动回滚失败，保留回滚点：${result.exceptionOrNull()?.message}")
            lastNotice = "上次导入未完成，自动回滚失败，已保留回滚点"
            false
        }
    }

    /** 启动回滚的结论，供界面提示一次；取走后清空，不会重复弹。 */
    @Volatile
    private var lastNotice: String? = null

    fun takeNotice(): String? = lastNotice.also { lastNotice = null }

    private const val TAG = "BackupRollback"
}
