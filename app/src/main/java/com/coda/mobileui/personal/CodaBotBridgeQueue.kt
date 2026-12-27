package com.coda.mobileui.personal

import java.util.concurrent.Executor

/** 所有代际共享同一个串行执行器；桥、所属代际和退出检查都只在队列上读写。 */
internal class CodaBotBridgeQueue<T : Any>(
    private val executor: Executor,
    private val closeBridge: (T) -> Unit,
    private val isTerminated: (T) -> Boolean,
) {
    private var owner: T? = null

    private fun releaseOwner() {
        val previous = owner ?: return
        check(isTerminated(previous)) { "上一个 MaiBot Lite 事件循环尚未退出" }
        owner = null
    }

    inner class Generation(
        private val create: () -> T,
    ) {
        private var bridge: T? = null
        private var closed = false

        fun submit(
            onFailure: (Throwable) -> Unit,
            action: (T) -> Unit,
        ) {
            executor.execute {
                // 过期的事件（含延迟补发）不能重建已关闭的桥。
                if (closed) return@execute
                runCatching {
                    val current =
                        bridge ?: run {
                            // close 超时后要重新确认线程已退出，才能改进程级配置和控制器。
                            releaseOwner()
                            create().also {
                                bridge = it
                                owner = it
                            }
                        }
                    action(current)
                }.onFailure(onFailure)
            }
        }

        fun close(onFailure: (Throwable) -> Unit) {
            executor.execute {
                closed = true
                val previous = bridge ?: return@execute
                bridge = null
                val closeError = runCatching { closeBridge(previous) }.exceptionOrNull()
                val exitError = runCatching { if (owner === previous) releaseOwner() }.exceptionOrNull()
                (closeError ?: exitError)?.let(onFailure)
            }
        }
    }
}
