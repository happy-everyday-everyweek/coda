package com.coda.mobileui.core

import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * 按目标文件串行化资产获取（#806）。
 *
 * `Downloader` 开启续传后用的是确定性临时名 `<name>.part` 加共享的 `.dlstate`，
 * 而启动补资源与设置页可能同时获取同一个资产。两路并发会互写同一个 part：
 * 一方的 `ResumeState.discard` 删掉另一方正在写的字节，一方把另一方写了一半的
 * 文件 rename 上线。确定性命名与并发是互斥的两个前提，必须补上排他。
 *
 * 用按路径的可重入锁而不是全局大锁：不同资产之间没有共享状态，
 * 串成一条会让首屏的多份资源下载变成排队。锁对象按 key 常驻，
 * 数量上限是资产种类数（十几个），不做回收——回收本身会引入
 * 「A 拿到锁对象、B 移除、C 新建另一个锁对象」的经典竞态。
 */
internal object AssetLocks {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()

    /** 锁的 key：用绝对路径，相对路径与符号链接写法不同也要落到同一把锁上。 */
    fun keyOf(target: File): String =
        try {
            target.canonicalPath
        } catch (e: java.io.IOException) {
            // 归一化后再退化为绝对路径，避免同一文件的两种写法落到不同的锁上。
            // 留一条日志：路径归一化失败本身说明目标不存在或权限异常，排查锁失效时需要。
            AppLog.w("AssetLocks", "canonicalPath 失败，退回绝对路径：${target.path}（${e.message}）")
            target.absoluteFile.normalize().path
        }

    /** 在 [target] 对应的锁内执行 [block]。同一路径的并发调用会串行。 */
    fun <T> withLock(
        target: File,
        block: () -> T,
    ): T = withLock(target, null, block)

    /**
     * 可取消的等锁（OCR r9 medium）：lock.lock() 不可中断，启动补资源
     * 占锁下载几分钟时，已取消的设置页 worker 会一直泊在锁上。
     * tryLock 轮询让 cancel 立即释放等待方。
     */
    fun <T> withLock(
        target: File,
        cancel: Downloader.Cancel?,
        block: () -> T,
    ): T {
        val lock = locks.computeIfAbsent(keyOf(target)) { ReentrantLock() }
        if (cancel == null) {
            lock.lock()
        } else {
            while (true) {
                // 先查取消再等锁（OCR #981）：锁空闲时 tryLock 会立刻成功，若把取消检查
                // 放在失败之后，进入方法前就已取消的 worker 仍会拿到锁并完整执行 block，
                // 与「取消后不再干活」的语义相反。
                if (cancel.isCancelled) {
                    throw java.util.concurrent.CancellationException("等待资产锁时已取消：${target.name}")
                }
                val acquired =
                    try {
                        lock.tryLock(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        // tryLock 抛出时中断标志已被清掉：恢复标志位，再以统一的取消语义退出等待
                        Thread.currentThread().interrupt()
                        throw java.util.concurrent.CancellationException("等待资产锁时被中断：${target.name}")
                    }
                if (acquired) break
            }
        }
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** 当前已登记的锁数量。仅用于测试与诊断。 */
    fun size(): Int = locks.size
}
