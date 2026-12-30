package com.coda.mobileui.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 进程内只允许一个写入/读取快照的任务，核心启动从恢复检查到发布进程也要互斥。
 * 锁序：先取这里的锁，再取 BackupRollback 或 CoreRuntime.startLock；绝不在主线程等锁。
 * 不能用进度卡片的生命周期判忙：用户关掉卡片后导入仍在后台写文件。
 */
internal object BackupTransaction {
    val gate = ReentrantLock(true)

    // 导入结束后进程内的缓存已过期。只在持锁时置位，直到进程真正退出也不能放行；
    // volatile 让锁外的状态检查也能尽早拒绝；暂存和实际写入都要先拿锁再检查。
    @Volatile
    private var relaunchPending = false

    fun markRelaunchPending() {
        check(gate.isHeldByCurrentThread)
        relaunchPending = true
    }

    fun checkActive() = check(!relaunchPending) { "导入结束，应用即将重启" }

    fun <T> withActiveProcess(block: () -> T): T =
        gate.withLock {
            checkActive()
            // CoreRuntime 启动也持 gate；只有本层新暂停调度时才负责解封。
            val wasPaused = paused
            try {
                block()
            } finally {
                if (!wasPaused) resumeAutomation()
            }
        }

    private fun resumeAutomation() = automation.withLock { paused = false }

    // 不能只停 tick：RPC 回调在主线程交给 Bg，队列中的结算也可能在关闭数据库后重新打开它。
    // 提交之前计数，未入队、异常和正常完成都归还；主线程只做短临界区登记，不等备份锁。
    private val automation = ReentrantLock()
    private val drained = automation.newCondition()
    private var paused = false
    private var pending = 0

    fun submitAutomation(
        enqueue: (() -> Unit) -> Boolean = Bg::tryRun,
        work: () -> Unit,
    ): Boolean {
        automation.withLock {
            if (paused || relaunchPending) return false
            pending++
        }
        fun finished() = automation.withLock {
            if (--pending == 0) drained.signalAll()
        }
        val accepted = enqueue {
            try {
                work()
            } finally {
                finished()
            }
        }
        if (!accepted) finished()
        return accepted
    }

    /** 暂停新写入，等待已受理的全部调度工作完成，再关闭 SQLite（最后一次关闭也可能写 WAL）。 */
    fun quiesceAutomation(timeoutMs: Long = 10_000) {
        check(gate.isHeldByCurrentThread)
        automation.withLock {
            paused = true
            var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (pending != 0) {
                check(remaining > 0) { "定时任务写入尚未完成" }
                remaining = drained.awaitNanos(remaining)
            }
        }
        AutomationStore.Connection.closeForBackup()
    }

    /** 重复操作直接拒绝，不把第二次停机和导入排到第一次导入的重启窗口里。 */
    fun tryRun(block: () -> Unit): Boolean {
        if (gate.isHeldByCurrentThread || !gate.tryLock()) return false
        try {
            if (relaunchPending) return false
            block()
            return true
        } finally {
            resumeAutomation()
            gate.unlock()
        }
    }
}
