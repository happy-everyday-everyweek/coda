package com.coda.mobileui.core

import android.content.SharedPreferences
import java.io.IOException

/**
 * 命令收据的持久化端口（S2-0401）。
 *
 * 生产用 [PrefsCommandReceiptJournal] 落 App 私有 SharedPreferences；单测用内存实现，
 * 这样「执行前落盘 / 重启恢复 / 未知状态」都能在 JVM 上验证，不需要真机。
 */
interface CommandReceiptJournal {
    fun load(): List<CommandReceipts.Record>

    /** 只有整份快照已同步落盘才可正常返回；写失败必须抛出异常。 */
    fun write(records: List<CommandReceipts.Record>)
}

/**
 * SharedPreferences 实现。
 *
 * 用 [SharedPreferences.Editor.commit] 而不是 apply：收据必须在外部 I/O 之前真正落盘，
 * apply 是异步的，进程紧接着被杀就可能丢掉这条 STARTED 记录。
 */
class PrefsCommandReceiptJournal(
    private val prefs: SharedPreferences,
    private val key: String = KEY,
) : CommandReceiptJournal {
    override fun load(): List<CommandReceipts.Record> = CommandReceipts.fromJsonArray(prefs.getString(key, null))

    override fun write(records: List<CommandReceipts.Record>) {
        val previous = prefs.getString(key, null)
        val next = CommandReceipts.toJsonArray(records)
        try {
            commit(next)
        } catch (failure: Exception) {
            // Android 先改共享的内存副本再写盘。即使 commit 返回 false，也必须撤回这次
            // 修改，避免服务重启或别的偏好写入把未执行的命令变成 UNKNOWN。
            try {
                if (prefs.getString(key, null) == next) commit(previous)
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
    }

    private fun commit(value: String?) {
        if (!prefs.edit().putString(key, value).commit()) throw IOException("Failed to commit command receipts")
    }

    companion object {
        const val KEY = "receipts"
    }
}
