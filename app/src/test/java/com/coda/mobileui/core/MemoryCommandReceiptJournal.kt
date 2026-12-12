package com.coda.mobileui.core

/**
 * 内存 journal：单测用，模拟「磁盘」。
 *
 * 新建 [CommandReceipts] 相当于进程重启，读到的是上一次写下的收据。
 */
class MemoryCommandReceiptJournal(
    initial: List<CommandReceipts.Record> = emptyList(),
) : CommandReceiptJournal {
    private var records: List<CommandReceipts.Record> = initial

    override fun load(): List<CommandReceipts.Record> = records

    override fun write(records: List<CommandReceipts.Record>) {
        this.records = records.toList()
    }

    /** 当前「磁盘」上的收据。 */
    fun snapshot(): List<CommandReceipts.Record> = records
}
