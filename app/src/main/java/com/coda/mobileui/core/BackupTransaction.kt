package com.coda.mobileui.core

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
    // volatile 让锁外的暂存也能尽早拒绝，所有实际写入仍须在拿到锁后再检查一次。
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
            block()
        }

    /** 重复操作直接拒绝，不把第二次停机和导入排到第一次导入的重启窗口里。 */
    fun tryRun(block: () -> Unit): Boolean {
        if (gate.isHeldByCurrentThread || !gate.tryLock()) return false
        try {
            if (relaunchPending) return false
            block()
            return true
        } finally {
            gate.unlock()
        }
    }
}
