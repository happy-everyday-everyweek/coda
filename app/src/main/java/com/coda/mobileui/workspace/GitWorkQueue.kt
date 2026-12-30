package com.coda.mobileui.workspace

import java.io.File

/**
 * 一页只属于一个工作区。隐藏只影响 UI 回调，关闭（包括切根）才撤销写权限。
 * 队列在主线程上维护；交给线程池但还没开始的任务也要在执行前检查 [closed]。
 */
internal class GitWorkQueue<T : Any>(
    val root: File,
    private val submit: (work: () -> T?, complete: (T?) -> Unit) -> Unit,
    private val refresh: () -> Unit,
) {
    @Volatile
    var closed = false
        private set

    private val pending = ArrayDeque<() -> Unit>()
    private var reading = false
    private var writing = false
    private var refreshPending = false
    val busy: Boolean get() = reading || writing

    // git status 也会拿 index.lock：读写互斥。读期间切走再切回，旧结果会被丢弃，也要补一次刷新。
    fun beginRead(): Boolean {
        if (closed) return false
        if (busy) {
            refreshPending = true
            return false
        }
        reading = true
        return true
    }

    fun endRead() {
        reading = false
        drain()
    }

    fun enqueue(
        action: (File) -> T,
        done: (T?) -> Unit,
    ) {
        if (closed) return
        pending.addLast {
            // 在拿到仓库锁之后再检查：等待另一页时可能已经切根或关闭。
            val write = Git.serialized(root) { if (closed) null else action(root) }
            submit({ if (closed) null else write() }) { result ->
                if (!closed) {
                    // done 可能请求刷新；回调执行期间仍视为正在写（#533）。
                    done(result)
                    writing = false
                    drain()
                }
            }
        }
        drain()
    }

    private fun drain() {
        if (closed || busy) return
        val next = pending.removeFirstOrNull()
        if (next != null) {
            writing = true
            next()
        } else if (refreshPending) {
            refreshPending = false
            refresh()
        }
    }

    fun close() {
        closed = true
        pending.clear()
        refreshPending = false
    }
}
