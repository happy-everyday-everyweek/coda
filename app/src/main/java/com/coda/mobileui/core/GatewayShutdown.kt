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
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (e: Exception) {
            AppLog.w("GatewayShutdown", "终止网关失败：${e.message}")
            return false
        }
        dying = null
        return true
    }
}
