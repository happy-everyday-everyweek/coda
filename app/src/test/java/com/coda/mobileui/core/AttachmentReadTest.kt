package com.coda.mobileui.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读到上限时的收尾（#854）。
 *
 * 原来这里只断言纯函数 `attachmentAtCapIsComplete`，锁不住真正出问题的那条接线：
 * 把分页循环里的 `out.size() >= maxBytes -> probeTail(next)` 改回「到顶即失败」，
 * 三条断言仍然全绿。所以下面用假内核直接跑 [AttachmentReader.read]，把
 * 「到顶即完整」「确实超限」「探测失败」「偏移停滞」四种收尾都钉住。
 *
 * 假内核按内核 `v4/attachment/read` 的真实契约切块：`nextOffset` 只在还有后续字节时
 * 非空，读到尾回 null。`keepAdvancing` 用来复现 #854 报告里那种「已到文件尾、内核却仍
 * 给出推进后的偏移」的应答——修复要能同时扛住这两种应答。
 */
class AttachmentReadTest {
    @Test
    fun tinyAttachmentNeverAllocatesTheMaximumBuffer() {
        // 用真实的 20 MiB 上限读取单页小文件。直接交付原始页，不经过按上限分配的
        // ByteArrayOutputStream 或额外拼接缓冲；旧实现即使内容正确也会返回副本。
        val page = ByteArray(8) { it.toByte() }
        var result: ByteArray? = null
        AttachmentReader.read(
            fetch = { offset, limit, reply ->
                assertEquals(0L, offset)
                assertEquals(AttachmentReader.CHUNK_BYTES, limit)
                reply(AttachmentPage.Read(page, null))
            },
            done = { result = it },
        )
        assertSame("单页附件应复用原始缓冲区", page, result)
    }

    @Test
    fun rejectsGapsAndOversizedPagesWithoutReadingAgain() {
        for (page in listOf(AttachmentPage.Read(byteArrayOf(1), 3), AttachmentPage.Read(ByteArray(5), null))) {
            var calls = 0
            AttachmentReader.read(10, 4, fetch = { _, _, reply ->
                calls++
                reply(page)
            }, done = { assertNull(it) })
            assertEquals(1, calls)
        }
    }

    @Test
    fun cancellingPagedReadDropsLateResponsesAndCompletesOnce() {
        val pages = mutableListOf<(AttachmentPage) -> Unit>()
        val results = mutableListOf<ByteArray?>()
        val handle = AttachmentReader.read(16, 4, fetch = { _, _, reply -> pages += reply }, done = { results += it })
        pages.first()(AttachmentPage.Read(ByteArray(4), 4))
        handle.cancel()
        handle.cancel()
        pages.last()(AttachmentPage.Read(ByteArray(4), 8))
        assertEquals(2, pages.size)
        assertEquals(1, results.size)
        assertNull(results.single())
    }

    /** 假内核：按 [totalBytes] 切块。 */
    private class FakeKernel(
        private val totalBytes: Int,
        /** 探测请求（limit == 1）是否直接失败。 */
        private val failProbe: Boolean = false,
        /** 主块请求是否失败。 */
        private val failChunk: Boolean = false,
        /** 让 nextOffset 停在原地，模拟内核停滞。 */
        private val stallOffset: Boolean = false,
        /** 到文件尾也照样回非空 nextOffset，模拟 #854 报告的应答形态。 */
        private val keepAdvancing: Boolean = false,
    ) {
        val requests = mutableListOf<Pair<Long, Int>>()

        fun fetch(
            offset: Long,
            limit: Int,
            onPage: (AttachmentPage) -> Unit,
        ) {
            requests += offset to limit
            val isProbe = limit == 1
            if ((isProbe && failProbe) || (!isProbe && failChunk)) {
                onPage(AttachmentPage.Failed)
                return
            }
            val end = minOf(totalBytes.toLong(), offset + limit).toInt()
            // 字节内容按绝对偏移生成，拼接顺序错了断言就会失败。
            val chunk = ByteArray(maxOf(0, end - offset.toInt())) { ((offset + it) % 251).toByte() }
            val next =
                when {
                    stallOffset && !isProbe -> offset
                    end < totalBytes -> end.toLong()
                    keepAdvancing && !isProbe -> end.toLong()
                    else -> null
                }
            onPage(AttachmentPage.Read(chunk, next))
        }
    }

    private fun read(
        kernel: FakeKernel,
        maxBytes: Int,
        chunkBytes: Int,
    ): ByteArray? {
        var result: ByteArray? = null
        var called = 0
        AttachmentReader.read(
            maxBytes = maxBytes,
            chunkBytes = chunkBytes,
            fetch = kernel::fetch,
            done = {
                result = it
                called++
            },
        )
        assertEquals("done 必须恰好回调一次", 1, called)
        return result
    }

    @Test
    fun `到顶后内核仍推进偏移时，探到空块即判完整（#854 主场景）`() {
        // 总大小 8 = maxBytes 8，内核却在最后一块后仍回 nextOffset=8。
        // 旧实现在这里 out.size() >= maxBytes 直接判失败，把完整内容丢成「截断」。
        val kernel = FakeKernel(totalBytes = 8, keepAdvancing = true)
        val bytes = read(kernel, maxBytes = 8, chunkBytes = 4)
        assertArrayEquals(ByteArray(8) { (it % 251).toByte() }, bytes)
        // 到顶后必须再探一次 1 字节，而不是直接收尾。
        assertEquals(listOf(0L to 4, 4L to 4, 8L to 1), kernel.requests)
    }

    @Test
    fun `到顶后内核仍推进偏移、但确实还有数据时判失败`() {
        val kernel = FakeKernel(totalBytes = 9, keepAdvancing = true)
        assertNull(read(kernel, maxBytes = 8, chunkBytes = 4))
        // 8..9 还有 1 字节，探测拿到非空数据 → 确实超限。
        assertEquals(listOf(0L to 4, 4L to 4, 8L to 1), kernel.requests)
    }

    @Test
    fun `按内核真实契约正好等于上限时，尾块回 null 直接判完整`() {
        // 内核的 nextOffset 只在还有后续字节时非空，所以「正好等于上限」在真实应答里
        // 走的是 ended 分支。这条锁住修复没把这条正常路径带坏（不必多探一块）。
        val kernel = FakeKernel(totalBytes = 8)
        assertArrayEquals(ByteArray(8) { (it % 251).toByte() }, read(kernel, maxBytes = 8, chunkBytes = 4))
        assertFalse("真实契约下到顶即读完，不该再发探测请求", kernel.requests.any { it.second == 1 })
    }

    @Test
    fun `探测请求失败时不声称完整`() {
        val kernel = FakeKernel(totalBytes = 8, keepAdvancing = true, failProbe = true)
        assertNull(read(kernel, maxBytes = 8, chunkBytes = 4))
    }

    @Test
    fun `小于上限时按 nextOffset 读到尾`() {
        val kernel = FakeKernel(totalBytes = 6)
        assertArrayEquals(ByteArray(6) { (it % 251).toByte() }, read(kernel, maxBytes = 8, chunkBytes = 4))
        // 6 < 8 没到顶，不应出现探测请求。
        assertFalse(kernel.requests.any { it.second == 1 })
    }

    @Test
    fun `偏移停滞时判失败而不是把半截内容报成功`() {
        val kernel = FakeKernel(totalBytes = 100, stallOffset = true)
        assertNull(read(kernel, maxBytes = 64, chunkBytes = 4))
    }

    @Test
    fun `主块应答缺 dataBase64 时判失败，不当空块报成功`() {
        // OCR high：缺字段的应答是不可信的，不能按「这一块没数据」继续走。
        // 旧实现把 null payload 当空块写进 out，nextOffset 恰好也是 null 时就直接
        // finish(out.toByteArray()) 报成功，把损坏/截断内容当成完整回复返回（#854 失败类）。
        // 这里复现最坏形态：首块就缺 dataBase64 且 nextOffset 为 null。
        var result: ByteArray? = null
        var calls = 0
        AttachmentReader.read(
            maxBytes = 8,
            chunkBytes = 4,
            fetch = { _, _, onPage -> onPage(AttachmentPage.Failed) },
            done = {
                result = it
                calls++
            },
        )
        assertEquals("done 必须恰好回调一次", 1, calls)
        assertNull("缺 dataBase64 必须判失败，不能报成功", result)
    }

    @Test
    fun `主块请求失败时判失败`() {
        val kernel = FakeKernel(totalBytes = 8, failChunk = true)
        assertNull(read(kernel, maxBytes = 8, chunkBytes = 4))
    }

    @Test
    fun `上限与块长按内核常量对齐，到顶正好四十块`() {
        // 两者都取自内核 PROTOCOL_V4_LIMITS；不成整倍数时「到顶」会落在块中间，
        // 探测点就不再是文件尾。
        assertEquals(0, AttachmentReader.MAX_BYTES % AttachmentReader.CHUNK_BYTES)
        assertEquals(40, AttachmentReader.MAX_BYTES / AttachmentReader.CHUNK_BYTES)
        assertTrue(AttachmentReader.MAX_PAGES > AttachmentReader.MAX_BYTES / AttachmentReader.CHUNK_BYTES)
    }

    @Test
    fun `done 只会生效一次，重复回调不改变结果`() {
        // fetch 同时走「错误」和「迟到的成功」两条回调时，不能把失败改写成成功。
        var result: ByteArray? = null
        var calls = 0
        AttachmentReader.read(
            maxBytes = 8,
            chunkBytes = 4,
            fetch = { _, _, onPage ->
                onPage(AttachmentPage.Failed)
                onPage(AttachmentPage.Read(ByteArray(4), 4))
            },
            done = {
                result = it
                calls++
            },
        )
        assertEquals("done 只能回调一次", 1, calls)
        assertNull(result)
    }

    @Test
    fun `AttachmentPage_Read 按内容比较而不是按引用`() {
        // data class 自动生成的 equals 对 ByteArray 只比引用，会让按值断言失效。
        assertEquals(
            AttachmentPage.Read(byteArrayOf(1, 2, 3), 7L),
            AttachmentPage.Read(byteArrayOf(1, 2, 3), 7L),
        )
        assertFalse(
            AttachmentPage.Read(byteArrayOf(1, 2, 3), 7L) ==
                AttachmentPage.Read(byteArrayOf(1, 2, 4), 7L),
        )
        assertEquals(
            AttachmentPage.Read(ByteArray(0), null).hashCode(),
            AttachmentPage.Read(ByteArray(0), null).hashCode(),
        )
    }

    @Test
    fun `取块上限不超过剩余额度，缓冲区不会被整块撑过上限`() {
        // 上限 10、块长 4：前两块到 8，第三块只该取 3 字节（剩余 2 + 1 字节判超限），
        // 而不是照旧整块取 4 字节、把缓冲区撑到 12（OCR review）。
        // 第三块取到 3 字节后 out.size()=11 > 10，多出的那 1 字节本身就是超限证据，
        // 直接判失败、不再发探测请求。
        val kernel = FakeKernel(totalBytes = 100)
        assertNull(read(kernel, maxBytes = 10, chunkBytes = 4))
        assertEquals(listOf(0L to 4, 4L to 4, 8L to 3), kernel.requests)
    }

    @Test
    fun `取块次数不超过 maxPages，不会多取一块`() {
        // 内核一直推进、永远读不到尾时，页数上限必须精确生效：
        // pages 从 0 起算，maxPages=2 就只允许 2 次取块，用 `>` 会多取一次（OCR review）。
        val kernel = FakeKernel(totalBytes = 1_000_000, keepAdvancing = true)
        var result: ByteArray? = null
        AttachmentReader.read(
            maxBytes = 1_000_000,
            chunkBytes = 4,
            maxPages = 2,
            fetch = kernel::fetch,
            done = { result = it },
        )
        assertNull(result)
        assertEquals("maxPages=2 时只允许 2 次取块", 2, kernel.requests.size)
    }

    @Test
    fun `文件比上限多一字节、末块一次取满 remaining 加一 字节时判失败`() {
        // 上限 8、块长 16：首块 limit = remaining+1 = 9，内核把 9 字节整块返回，
        // out.size() 到 9 > 8，nextOffset 已是读到尾的 null。旧实现先走「读到尾」分支，
        // 把这个超限 1 字节的文件当完整返回（OCR review off-by-one）。修复后应判失败。
        val kernel = FakeKernel(totalBytes = 9)
        assertNull(read(kernel, maxBytes = 8, chunkBytes = 16))
        assertEquals(listOf(0L to 9), kernel.requests)
    }

    @Test
    fun `文件正好等于上限、末块一次取满剩余额度时仍判完整`() {
        // 与上一条对照：上限 8、块长 16，文件恰好 8 字节。首块 limit = 9，内核只返回
        // 8 字节且 nextOffset 为读到尾，out.size() == maxBytes，必须判完整（#854 场景）。
        val kernel = FakeKernel(totalBytes = 8)
        assertArrayEquals(ByteArray(8) { (it % 251).toByte() }, read(kernel, maxBytes = 8, chunkBytes = 16))
        assertEquals(listOf(0L to 9), kernel.requests)
    }

    @Test
    fun `探测到空块才算完整，探测到数据或失败都判失败`() {
        // 上限 8、内核仍推进偏移：探测拿到空块 = 正好读完；拿到数据 = 确实超限；
        // 探测本身失败 = 无法证明完整，一律判失败（#854 失败类）。
        assertArrayEquals(
            ByteArray(8) { (it % 251).toByte() },
            read(FakeKernel(totalBytes = 8, keepAdvancing = true), maxBytes = 8, chunkBytes = 4),
        )
        assertNull(read(FakeKernel(totalBytes = 9, keepAdvancing = true), maxBytes = 8, chunkBytes = 4))
        assertNull(
            read(
                FakeKernel(totalBytes = 8, keepAdvancing = true, failProbe = true),
                maxBytes = 8,
                chunkBytes = 4,
            ),
        )
    }

    @Test
    fun emptyProbeMeansComplete() {
        // 文件大小正好等于上限：再探一块得到空数据，应判完整而不是截断。
        assertTrue(attachmentAtCapIsComplete(ByteArray(0)))
    }

    @Test
    fun nonEmptyProbeMeansTruncated() {
        assertFalse(attachmentAtCapIsComplete(byteArrayOf(1)))
    }

    @Test
    fun nullProbeIsNotTreatedAsComplete() {
        // 探测请求失败时不能声称完整。
        assertFalse(attachmentAtCapIsComplete(null))
    }
}
