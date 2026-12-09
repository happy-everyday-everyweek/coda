package com.coda.mobileui.core

import java.io.ByteArrayOutputStream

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
     * [payload] 为 null 表示响应里根本没有 `dataBase64` 字段，而不是一个空块。
     * 两条读取路径对它的解释不同，见 [AttachmentReader.read]。
     * [nextOffset] 为 null 是协议里「读到尾」的表示。
     */
    data class Read(
        val payload: ByteArray?,
        val nextOffset: Long?,
    ) : AttachmentPage {
        // data class 自动生成的 equals/hashCode 对 ByteArray 只比引用，字节相同也不相等；
        // 单测里按值比较应答会永远失败，得按内容比（OCR review）。
        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is Read &&
                        nextOffset == other.nextOffset &&
                        (
                            if (payload == null || other.payload == null) {
                                payload == null && other.payload == null
                            } else {
                                payload.contentEquals(other.payload)
                            }
                        )
                )

        override fun hashCode(): Int = 31 * (payload?.contentHashCode() ?: 0) + (nextOffset?.hashCode() ?: 0)
    }
}

/**
 * 附件分页读取：按 `v4/attachment/read` 一块块取回，拼成完整字节。
 *
 * 抽成独立函数是为了能在 JVM 单测里用假内核直接跑。#854 的边界——文件总大小**恰好**
 * 等于 [maxBytes]——只在分页循环里才成立：`out.size() >= maxBytes` 与「是否还有数据」
 * 是两个不同的问题，只测那个纯判定函数锁不住「到顶后该去探测而不是直接判失败」这条接线。
 * 这里只依赖一个取块的闭包，三态（到顶即完整 / 确实超限 / 请求失败）与偏移停滞都能
 * 用内存数据钉住。
 */
internal object AttachmentReader {
    /** 与内核 `attachmentMaxBytes` 对齐。 */
    const val MAX_BYTES = 20 * 1024 * 1024

    /** 与内核 `attachmentChunkMaxBytes` 对齐。 */
    const val CHUNK_BYTES = 512 * 1024

    /** 20MB / 512KB 约 40 块；留一批余量再兜一个硬上限，挡住「偏移一直涨但没数据」的空转。 */
    const val MAX_PAGES = 256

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
    ) {
        // 上限已知，直接按上限预分配，省掉 ByteArrayOutputStream 反复扩容时的
        // 多次拷贝与额外一次 toByteArray 拷贝（OCR review，performance）。
        val out = ByteArrayOutputStream((maxBytes + 1).coerceAtLeast(32))
        // done 只允许生效一次：fetch 若因为「错误回调 + 迟到的超时回调」触发两次，
        // 下游 ZController 会把结果重复 post 到主线程；漏掉又会挂住调用方（OCR review）。
        var finished = false

        fun finish(result: ByteArray?) {
            if (finished) return
            finished = true
            done(result)
        }

        /** 读到上限后再取 1 字节，用来区分「正好读完」与「确实超限」。 */
        fun probeTail(next: Long) {
            fetch(next, 1) { page ->
                val probe = (page as? AttachmentPage.Read)?.payload
                // 探测路径没有 nextOffset 可看，缺字段就不能声称「已完整」。
                if (attachmentAtCapIsComplete(probe)) {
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
            // 从 0 起算，所以 >= 才是「恰好 maxPages 次取块」；用 > 会多取一块（OCR review）。
            if (pages >= maxPages) {
                finish(null)
                return
            }
            // 只取到「剩余额度 + 1 字节」：+1 是留一个字节给探测判超限，同时保证
            // 缓冲区不会被整块撑过 maxBytes（否则多读的字节纯属浪费内存，OCR review）。
            val remaining = maxBytes - out.size()
            val limit = minOf(chunkBytes, remaining + 1).coerceAtLeast(1)
            fetch(offset, limit) { page ->
                if (page !is AttachmentPage.Read) {
                    finish(null)
                    return@fetch
                }
                // 主块路径不靠 dataBase64 判完整性：完整性由 nextOffset 与「偏移是否
                // 推进」决定，所以缺字段等价于空块，继续往下走即可。
                page.payload?.let { out.write(it) }
                val next = page.nextOffset
                when {
                    // 上限只取了 remaining + 1 字节，若整块都被返回，说明文件本身已经超限：
                    // 多出的那个字节本身就是「超限」的证据，直接判失败，不能再当作读到尾。
                    out.size() > maxBytes -> finish(null)

                    // 协议里「读到尾」的表示，与「偏移不前进」不是一回事。
                    next == null -> finish(out.toByteArray())

                    // 偏移不再前进：内核停滞/协议异常，按旧偏移再请求只会拿到同一块；
                    // 已读内容必然不完整，不能当成功返回（OCR #854）。
                    next <= offset -> finish(null)

                    // 到上限不等于截断（OCR low #854）：文件总大小恰好等于上限时，
                    // 内核仍会给出推进后的偏移，按「到顶即失败」会把这个完整文件判丢。
                    // 再探 1 字节：没有数据说明正好读完，有数据才是真的超限。
                    out.size() == maxBytes -> probeTail(next)

                    else -> step(next, pages + 1)
                }
            }
        }
        step(0L, 0)
    }
}
