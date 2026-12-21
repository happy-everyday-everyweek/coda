package com.coda.mobileui.core

import android.content.SharedPreferences

/**
 * 命令收据的持久化端口（S2-0401）。
 *
 * 生产用 [PrefsCommandReceiptJournal] 落 App 私有 SharedPreferences；单测用内存实现，
 * 这样「执行前落盘 / 重启恢复 / 未知状态」都能在 JVM 上验证，不需要真机。
 */
interface CommandReceiptJournal {
    fun load(): List<CommandReceipts.Record>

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
        prefs.edit().putString(key, CommandReceipts.toJsonArray(records)).commit()
    }

    companion object {
        const val KEY = "receipts"
    }
}
