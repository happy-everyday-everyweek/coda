package com.coda.mobileui.core

import android.content.Context
import android.net.Uri

/**
 * 导入备份的两处决策。
 *
 * 单独抽出来是为了把两条约束固定下来：坏包不能停运行环境，导入结束必须重启应用。
 * 两者都影响用户能不能继续用对话与终端，不该散落在界面代码里靠记忆维持。
 *
 * 两个决策都用带名字的结果类型表达，而不是布尔值（OCR #908）：参数是「失败原因」，
 * 返回布尔时 `shouldStopRuntime(failure)` 读起来像「因为失败所以停」，与真实语义
 * 正好相反；一旦有人把判空改成 `!= null`，坏包就会拆掉运行环境。
 */
internal object BackupImportFlow {
    /** 预检结论：能不能收掉运行环境。 */
    sealed interface Precheck {
        /** 包可用，可以停运行环境后导入。 */
        object CanStopRuntime : Precheck

        /** 包不可用：一个坏包不该让对话、工具、终端全部不可用。 */
        data class Reject(
            val reason: String,
        ) : Precheck
    }

    /** 按预检结果决定是否收运行环境。失败原因非空即拒绝，且原样带回给界面提示。 */
    fun precheck(failure: String?): Precheck = if (failure == null) Precheck.CanStopRuntime else Precheck.Reject(failure)

    /**
     * 同一后台线程从打开 Uri 一直持锁到临时包清理、导入收尾。忙时直接拒绝，连复制也不开始；
     * 否则前一次导入的延时重启可能杀在第二次暂存途中，留下几个 GB 的半包。
     * 预检前不允许停核心。调用方可在写完后提前 close 腾出回滚空间，use 兜住异常和早退。
     */
    fun tryImport(
        ctx: Context,
        uri: Uri,
        onRejected: (String) -> Unit,
        preview: DataBackup.Preview? = null,
        importValidated: (DataBackup.StagedPackage) -> Unit,
    ): Boolean =
        BackupTransaction.tryRun {
            val staged =
                runCatching { DataBackup.stage(ctx, uri, preview) }.getOrElse {
                    onRejected(it.message ?: "无法读取备份文件")
                    return@tryRun
                }
            staged.use {
                when (val check = precheck(DataBackup.validateStaged(ctx, it))) {
                    is Precheck.Reject -> onRejected(check.reason)
                    Precheck.CanStopRuntime -> {
                        // 流式预览读本地文件头，导入读中央目录；两份清单的分类也必须一致。
                        if (preview != null && runCatching { DataBackup.categoriesInStaged(it) }.getOrNull() != preview.categories) {
                            onRejected("备份分类与确认内容不符，请重新选择")
                        } else {
                            importValidated(it)
                        }
                    }
                }
            }
        }

    /** 导入收尾：要不要重启应用。 */
    sealed interface Finish {
        /** 需要重启，[reason] 用于日志与文案。 */
        data class Relaunch(
            val reason: String,
        ) : Finish

        /** 运行环境从未被停过，进程状态一致，不必重启。 */
        object Stay : Finish
    }

    /**
     * 导入结束是否需要重启应用。
     *
     * 成功要重启：覆盖的是设置、数据库与 Linux 环境，进程内还留着旧的 SharedPreferences
     * 与已打开的数据库连接。失败同样要重启：失败往往发生在已经写入若干条目之后，
     * 停在半途的进程里核心是停的、界面还按旧值显示。
     *
     * 也就是说只要运行环境已经被停过（预检通过才会停），无论结果如何都得重启。
     * 这里把「已停过」作为唯一判据显式写出来（OCR #909）：调用方不再自己拼
     * `mustRelaunch(runtimeStopped = true)` 这种恒真调用，也就不存在漏传或传错的机会。
     */
    fun finish(
        runtimeStopped: Boolean,
        importError: String?,
    ): Finish =
        when {
            !runtimeStopped -> Finish.Stay
            importError == null -> Finish.Relaunch("导入完成，需重启以加载新数据")
            else -> Finish.Relaunch("导入失败（$importError），需重启以恢复一致状态")
        }
}
