package com.coda.mobileui.core

import androidx.annotation.WorkerThread
import java.util.concurrent.TimeUnit

/**
 * 每个网关一份，由备份锁串行保护。取走运行引用只代表已认领终止责任，强杀同样是异步的。
 * 未确认退出时保留引用：下次停机要重试，网关启动也不能越过仍能写 rootfs 的旧进程。
 */
internal class GatewayShutdown(
    private val graceMs: Long,
) {
    private var dying: Process? = null
    private val logPumps = mutableListOf<Thread>()

    /** 在启动线程持备份锁时登记；读取线程本身不取备份锁，停机才能等它写完。 */
    fun startLogPump(
        name: String,
        drain: () -> Unit,
    ) {
        check(BackupTransaction.gate.isHeldByCurrentThread)
        check(dying == null)
        val pump = Thread(drain, name).apply { isDaemon = true }
        logPumps += pump
        pump.start()
    }

    @WorkerThread
    fun retryPending(): Boolean = terminate(null)

    @WorkerThread
    fun terminate(process: Process?): Boolean {
        check(BackupTransaction.gate.isHeldByCurrentThread)
        val child = process ?: dying ?: return true
        check(dying == null || dying === child)
        dying = child
        try {
            if (child.isAlive) {
                child.destroy()
                if (!child.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                    child.destroyForcibly()
                    if (!child.waitFor(3, TimeUnit.SECONDS)) return false
                }
                if (child.isAlive) return false
            }
            // waitFor 只确认进程退出，管道里可能还有最后一行要写入 rootfs。两条流共用
            // 一段排空宽限期；超时或中断时连同 dying 一起保留，重试不能跳过旧日志。
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs)
            for (pump in logPumps) {
                val remaining = deadline - System.nanoTime()
                if (remaining > 0) TimeUnit.NANOSECONDS.timedJoin(pump, remaining)
                if (pump.isAlive) {
                    AppLog.w("GatewayShutdown", "网关日志尚未排空：${pump.name}")
                    return false
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (e: Exception) {
            AppLog.w("GatewayShutdown", "终止网关失败：${e.message}")
            return false
        }
        logPumps.clear()
        dying = null
        return true
    }
}
