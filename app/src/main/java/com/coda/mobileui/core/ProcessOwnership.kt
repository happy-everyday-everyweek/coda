package com.coda.mobileui.core

/**
 * 进程所有权的判定（OCR #940）。
 *
 * `WorkBuddyGateway.process` 字段就是「谁负责终止它」的令牌。终止动作要
 * destroy + waitFor(1.5s)，必须在锁外执行，否则并发的 stop()/start() 会卡在
 * 监视器上；但「读引用」与「清字段」若不在同一个临界区，两方都能读到同一个
 * 引用、各自终止一次，把同一个子进程杀两遍。
 *
 * 所以规则收成一条：[claim] 只在 [current] 仍是 [expected] 本身时才返回它，
 * 调用方拿到非 null 才有权终止。身份比对（而不是「返回字段当前值」）保证：
 * 期间若有新的 start 发布了新进程，不会被旧路径误当成自己的进程终止或抹掉。
 *
 * 抽成纯函数是为了能在 JVM 上直接断言——这段原本埋在 start() 的失败路径里，
 * 只能靠真机 proot 才触发。
 */
internal object ProcessOwnership {
    /**
     * 认领 [expected]：仅当 [current] 与它是同一个对象时返回 [expected]，否则 null。
     *
     * 调用方必须在同一个临界区里完成「本函数 → 清字段 → 清就绪」，否则判定与
     * 清除之间又会出现窗口。
     */
    fun claim(
        current: Process?,
        expected: Process?,
    ): Process? = if (expected != null && current === expected) expected else null
}
