package com.coda.mobileui.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 读到 maxBytes 之后的收尾判定。
 *
 * 只有「探测请求成功且确实没有更多数据」才算完整；探测失败（null）不能当成完整，
 * 否则会把未验证的截断内容报成成功（OCR low #854）。
 */
internal fun attachmentAtCapIsComplete(probe: ByteArray?): Boolean = probe != null && probe.isEmpty()

/**
 * 一次 `v4/attachment/read` 的应答，与分页循环解耦。
 */
internal sealed interface AttachmentPage {
    /** 请求本身失败：运行环境未起、内核报错、`dataBase64` 解不开。 */
    data object Failed : AttachmentPage

    /**
     * 成功应答。
     *
     * [payload] 不允许为 null：响应里根本没有 `dataBase64` 字段、或该字段解不开，都属于
     * 不可信应答，必须由取块方直接报 [Failed]，不能伪装成「这一块没有数据」传下来。
     * 空块用长度 0 的数组表示，那是合法的「已读完」。
     */
    data class Read(
        val payload: ByteArray,
        val nextOffset: Long?,
    ) : AttachmentPage {
        // data class 自动生成的 equals/hashCode 对 ByteArray 只比引用，单测按值比较应答会失败。
        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is Read &&
                        nextOffset == other.nextOffset &&
                        payload.contentEquals(other.payload)
                )

        override fun hashCode(): Int = 31 * payload.contentHashCode() + (nextOffset?.hashCode() ?: 0)
    }
}

/**
 * 附件分页读取：按 `v4/attachment/read` 一块块取回，拼成完整字节。
 *
 * 读回结果仍是 ByteArray 以保持协议/UI 兼容，但中间使用分块收集器，不再为每次读取
 * 预分配 20 MiB，也不会因为 ByteArrayOutputStream 扩容反复复制整个附件。调用方可以
 * 通过返回的 [ReadHandle] 取消一个迟到的读取；取消后迟到的 IPC 回调只会被丢弃。
 */
internal object AttachmentReader {
    /** 与内核 `attachmentMaxBytes` 对齐。 */
    const val MAX_BYTES = 20 * 1024 * 1024

    /** 与内核 `attachmentChunkMaxBytes` 对齐。 */
    const val CHUNK_BYTES = 512 * 1024

    /** 20MB / 512KB 约 40 块；留一批余量再兜一个硬上限，挡住偏移一直涨的空转。 */
    const val MAX_PAGES = 256

    /** 一个可取消的分页读取；取消同样会让 [done] 只收尾一次。 */
    class ReadHandle internal constructor(
        private val cancelled: AtomicBoolean,
        private val cancelRead: () -> Unit,
    ) {
        fun cancel() {
            if (cancelled.compareAndSet(false, true)) cancelRead()
        }

        internal fun isCancelled(): Boolean = cancelled.get()
    }

    /** 不预分配大数组；每个 IPC 页在列表里只保留一份，最终成功时才合成结果。 */
    private class ChunkedOutput {
        private val chunks = ArrayList<ByteArray>()
        var size: Int = 0
            private set

        @Synchronized
        fun clear() = chunks.clear()

        @Synchronized
        fun append(chunk: ByteArray) {
            if (chunk.isNotEmpty()) {
                chunks += chunk
                size += chunk.size
            }
        }

        @Synchronized
        fun toByteArray(): ByteArray {
            if (chunks.size == 1) return chunks.single()
            val result = ByteArray(size)
            var at = 0
            for (chunk in chunks) {
                chunk.copyInto(result, at)
                at += chunk.size
            }
            return result
        }
    }

    /**
     * 分块读到上限为止。
     *
     * [fetch] 按 `offset`/`limit` 取一块，必须回调一次；[done] 收到 null 表示失败。
     * 回调可能同步触发（测试里的假内核就是这样），实现不依赖线程切换。
     */
    fun read(
        maxBytes: Int = MAX_BYTES,
        chunkBytes: Int = CHUNK_BYTES,
        maxPages: Int = MAX_PAGES,
        fetch: (offset: Long, limit: Int, onPage: (AttachmentPage) -> Unit) -> Unit,
        done: (ByteArray?) -> Unit,
    ): ReadHandle {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        require(chunkBytes > 0) { "chunkBytes must be positive" }
        require(maxPages > 0) { "maxPages must be positive" }

        val cancelled = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val out = ChunkedOutput()

        fun finish(result: ByteArray?) {
            if (!finished.compareAndSet(false, true)) return
            out.clear()
            done(if (cancelled.get()) null else result)
        }

        val handle = ReadHandle(cancelled) { finish(null) }

        /** 读到上限后再取 1 字节，用来区分「正好读完」与「确实超限」。 */
        fun probeTail(next: Long) {
            if (handle.isCancelled() || finished.get()) return
            fetch(next, 1) { page ->
                if (handle.isCancelled() || finished.get()) return@fetch
                // 探测失败不能声称「已完整」，否则未验证的截断内容会被报成成功。
                val read = page as? AttachmentPage.Read
                if (read != null && read.nextOffset == null && attachmentAtCapIsComplete(read.payload)) {
                    finish(out.toByteArray())
                } else {
                    finish(null)
                }
            }
        }

        fun step(
            offset: Long,
            pages: Int,
        ) {
            if (handle.isCancelled() || finished.get()) return
            // 从 0 起算，所以 >= 才是「恰好 maxPages 次取块」；用 > 会多取一块。
            if (pages >= maxPages) {
                finish(null)
                return
            }
            // 只取到「剩余额度 + 1 字节」：+1 留一个字节给探测判超限，并保证不吞掉
            // 超过上限的大页。
            val remaining = maxBytes - out.size
            val limit = minOf(chunkBytes, remaining + 1).coerceAtLeast(1)
            val answered = AtomicBoolean(false)
            fetch(offset, limit) { page ->
                if (!answered.compareAndSet(false, true) || handle.isCancelled() || finished.get()) return@fetch
                val read = page as? AttachmentPage.Read
                if (read == null || read.payload.size > limit) {
                    finish(null)
                    return@fetch
                }
                // 任何非空页都必须推进到精确的下一个偏移。这样能拒绝跳过字节的回复，
                // 也能防止空页 + 不断增长偏移造成后台空转。
                val payloadSize = read.payload.size
                val next = read.nextOffset
                if (next != null && (payloadSize == 0 || next != offset + payloadSize)) {
                    finish(null)
                    return@fetch
                }
                out.append(read.payload)
                when {
                    // 多出的那个字节本身就是「超限」证据，不能被 nextOffset:null 掩盖。
                    out.size > maxBytes -> finish(null)

                    // 协议里「读到尾」的表示，与「偏移不前进」不是一回事。
                    next == null -> finish(out.toByteArray())

                    // 到上限不等于截断：文件总大小恰好等于上限时再探 1 字节。
                    out.size == maxBytes -> probeTail(next)

                    else -> step(next, pages + 1)
                }
            }
        }

        step(0L, 0)
        return handle
    }
}

/** 主线程访问的按字节 LRU；同时限制条目数，防止大量零字节文件常驻。 */
internal class AttachmentByteCache(
    private val budget: Int,
) {
    private val entries = LinkedHashMap<Pair<String, String>, ByteArray>(8, 0.75f, true)
    private var size = 0L

    operator fun get(key: Pair<String, String>): ByteArray? = entries[key]

    operator fun set(
        key: Pair<String, String>,
        bytes: ByteArray,
    ) {
        size -= entries.remove(key)?.size ?: 0
        if (bytes.size > budget) return
        entries[key] = bytes
        size += bytes.size
        val oldest = entries.values.iterator()
        while (size > budget || entries.size > 128) {
            size -= oldest.next().size
            oldest.remove()
        }
    }
}
