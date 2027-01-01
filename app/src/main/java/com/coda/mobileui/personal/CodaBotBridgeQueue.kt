package com.coda.mobileui.personal

import java.lang.ref.WeakReference
import java.util.concurrent.Executor

/** 所有代际共享同一个串行执行器；桥、所属代际和退出检查都只在队列上读写。 */
internal class CodaBotBridgeQueue<T : Any>(
    private val executor: Executor,
    private val scheduleRecheck: (Runnable) -> Unit,
    private val closeBridge: (T) -> Unit,
    private val isTerminated: (T) -> Boolean,
) {
    private class Owner<T>(
        val bridge: T,
        val onReleased: () -> Unit,
    )

    private var owner: Owner<T>? = null

    private fun releaseOwner() {
        val previous = owner ?: return
        check(isTerminated(previous.bridge)) { "上一个 MaiBot Lite 事件循环尚未退出" }
        owner = null
        previous.onReleased()
    }

    // 没有下一次 submit 也要收尾。延时任务既不持有旧桥，也不能释放后来的 owner。
    private fun recheck(previous: Owner<T>) {
        val weak = WeakReference(previous)
        scheduleRecheck {
            val expected = weak.get() ?: return@scheduleRecheck
            if (owner !== expected) return@scheduleRecheck
            runCatching { releaseOwner() }.onFailure { recheck(expected) }
        }
    }

    inner class Generation(
        private val onReleased: () -> Unit = {},
        private val create: () -> T,
    ) {
        private var bridge: Owner<T>? = null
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
                            Owner(create(), onReleased).also {
                                bridge = it
                                owner = it
                            }
                        }
                    action(current.bridge)
                }.onFailure(onFailure)
            }
        }

        fun close(onFailure: (Throwable) -> Unit) {
            executor.execute {
                if (closed) return@execute
                closed = true
                val previous = bridge ?: return@execute onReleased()
                bridge = null
                val closeError = runCatching { closeBridge(previous.bridge) }.exceptionOrNull()
                val exitError = runCatching { if (owner === previous) releaseOwner() }.exceptionOrNull()
                if (owner === previous) recheck(previous)
                (closeError ?: exitError)?.let(onFailure)
            }
        }
    }
}
