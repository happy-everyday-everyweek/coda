package com.coda.mobileui.core

import com.coda.mobileui.ui.DownloadProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * 下载搬运循环（#729）。
 *
 * pump 以前藏在 AssetFetcher.download 里，只能靠真机联网触发。抽出来后
 * EOF 判定、连续空读上限、取消传播、hash 计算与进度节流都能用内存流钉住。
 */
class DownloaderPumpTest {
    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 按给定序列返回读取长度的流：0 表示这次没读到字节，-1 表示 EOF。 */
    private class Scripted(
        private val script: List<Int>,
        private val payload: Byte = 7,
    ) : InputStream() {
        var reads = 0

        override fun read(): Int = payload.toInt()

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            val n = if (reads < script.size) script[reads] else -1
            reads++
            if (n > 0) java.util.Arrays.fill(b, off, off + minOf(n, len), payload)
            return n
        }
    }

    @Test
    fun `搬完全部字节并按需算 hash`() {
        val data = ByteArray(5000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val got =
            Downloader.pump(
                input = ByteArrayInputStream(data),
                out = out,
                total = data.size.toLong(),
                progress = null,
                cancel = null,
                hash = true,
                now = { 0L },
            )
        assertEquals(data.size.toLong(), got.bytes)
        assertEquals(sha(data), got.sha256)
        assertTrue(out.toByteArray().contentEquals(data))
    }

    @Test
    fun `不需要 hash 时不算`() {
        val got =
            Downloader.pump(
                input = ByteArrayInputStream(ByteArray(16)),
                out = ByteArrayOutputStream(),
                total = 16,
                progress = null,
                cancel = null,
                hash = false,
                now = { 0L },
            )
        assertEquals(16L, got.bytes)
        assertNull(got.sha256)
    }

    @Test
    fun `返回 0 不算 EOF，后续字节仍被写入`() {
        // 把 0 当 EOF 会静默截断内容，随后 sha256 必然失败并被误记成镜像的问题。
        val src = Scripted(listOf(0, 0, 10, 0, 5, -1))
        val out = ByteArrayOutputStream()
        val got =
            Downloader.pump(src, out, 15, null, null, true, now = { 0L })
        assertEquals(15L, got.bytes)
        assertEquals(15, out.size())
        assertEquals(sha(ByteArray(15) { 7 }), got.sha256)
    }

    @Test
    fun `连续空读超过上限抛 IO 而不是无限空转`() {
        val src = Scripted(List(200) { 0 })
        try {
            Downloader.pump(src, ByteArrayOutputStream(), 0, null, null, false, now = { 0L })
            fail("应抛 IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("返回 0 字节"))
        }
        // 上限 64：第 65 次空读就该停。
        assertEquals(65, src.reads)
    }

    @Test
    fun `空读计数在成功读取后归零`() {
        val script = MutableList(60) { 0 }
        script.add(4)
        repeat(60) { script.add(0) }
        script.add(-1)
        val got =
            Downloader.pump(Scripted(script), ByteArrayOutputStream(), 4, null, null, false, now = { 0L })
        assertEquals(4L, got.bytes)
    }

    @Test
    fun `取消句柄置位后抛 CancellationException 且不算普通失败`() {
        val cancel = Downloader.Cancel()
        val src = Scripted(listOf(10, 10, 10, -1))
        val out = ByteArrayOutputStream()
        // 第一次读之后取消：用一个包装流在读第二次前置位。
        val wrapped =
            object : InputStream() {
                override fun read(): Int = src.read()

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (src.reads >= 1) cancel.cancel()
                    return src.read(b, off, len)
                }
            }
        try {
            Downloader.pump(wrapped, out, 30, null, cancel, false, now = { 0L })
            fail("应抛 CancellationException")
        } catch (e: CancellationException) {
            assertTrue(e.message!!.contains("取消"))
        }
        // 取消在循环边界生效：置位发生在第二次 read 期间，那一次已读到的字节
        // 仍会完整写盘（写半个 buffer 才会损坏文件），下一轮开头才抛。
        // 所以这里落了 20 字节而不是 10——这条时序对 #730 保留断点是有利的。
        assertEquals(20, out.size())
    }

    @Test
    fun `总长未知时照常回调已下载字节（#1096）`() {
        // 未知总量（total=0）也要把 done 交给 UI，否则下载过程中看不到任何进度；
        // 回调方自己判断 total <= 0 时不写百分比，避免除零或谎报 0%。
        val seen = mutableListOf<Long>()
        Downloader.pump(
            input = ByteArrayInputStream(ByteArray(2_000_000)),
            out = ByteArrayOutputStream(),
            total = 0,
            progress = { done, total, _ ->
                assertTrue(total <= 0L)
                seen.add(done)
            },
            cancel = null,
            hash = false,
            now = { 0L },
        )
        assertTrue("expected progress callbacks with unknown total", seen.isNotEmpty())
        assertEquals(2_000_000L, seen.last())
    }

    @Test
    fun `结束时一定补报一次最终进度`() {
        val seen = mutableListOf<Long>()
        Downloader.pump(
            input = ByteArrayInputStream(ByteArray(100)),
            out = ByteArrayOutputStream(),
            total = 100,
            progress = Downloader.Progress { done, total, _ ->
                assertEquals(100L, total)
                seen.add(done)
            },
            cancel = null,
            hash = false,
            now = { 0L },
        )
        assertEquals(100L, seen.last())
    }

    @Test
    fun `完成上报沿用最后一次速度而不是清零`() {
        // #849：进度条在 100% 处跌回 0，是因为收尾上报硬编码了速度 0。
        // 时钟推进 250ms 触发一次中途上报（算出非零速度），收尾时复用该值。
        val speeds = mutableListOf<Long>()
        val clock = longArrayOf(0L)
        Downloader.pump(
            // 第一段 1MB 触发按字节上报，第二段让时间走满 250ms。
            input = ByteArrayInputStream(ByteArray(2 * 1024 * 1024)),
            out = ByteArrayOutputStream(),
            total = 2L * 1024 * 1024,
            progress = Downloader.Progress { _, _, bytesPerSec -> speeds.add(bytesPerSec) },
            cancel = null,
            hash = false,
            now = {
                // 每次取时钟推进 100ms：第一次上报按字节达标，之后按时间达标。
                clock[0] += 100
                clock[0]
            },
        )
        assertTrue("中途应算出过非零速度", speeds.any { it > 0 })
        // 收尾那次（最后一个元素）不能被打回 0。
        assertTrue("完成时的速度被清零了", speeds.last() > 0)
    }

    @Test
    fun `进度按字节或时间任一达标就上报`() {
        // 攒够 1MB：即使时间没走也要报。
        assertTrue(Downloader.shouldReport(done = 1_048_576, lastBytes = 0, nowMs = 10, lastMs = 10))
        // 时间到了 250ms：即使只下了几 KB 也要报，慢连接下进度条才会动。
        assertTrue(Downloader.shouldReport(done = 4096, lastBytes = 0, nowMs = 250, lastMs = 0))
        // 两条都没达标就不报。
        assertFalse(Downloader.shouldReport(done = 4096, lastBytes = 0, nowMs = 249, lastMs = 0))
        assertFalse(Downloader.shouldReport(done = 1_048_575, lastBytes = 0, nowMs = 0, lastMs = 0))
    }

    @Test
    fun `有上限读取在上限内正常返回`() {
        assertEquals("abc", Downloader.readBounded(StringReader("abc"), 10))
        assertEquals("abc", Downloader.readBounded(StringReader("abc"), 3))
    }

    @Test
    fun `超过上限判无效返回 null`() {
        assertNull(Downloader.readBounded(StringReader("abcd"), 3))
    }

    @Test
    fun `读取中途取消抛 CancellationException`() {
        val cancel = Downloader.Cancel()
        cancel.cancel()
        try {
            Downloader.readBounded(StringReader("abc"), 10, cancel)
            fail("应抛 CancellationException")
        } catch (e: CancellationException) {
            assertTrue(true)
        }
    }

    @Test
    fun `取消句柄默认未置位且置位后可读`() {
        val c = Downloader.Cancel()
        assertFalse(c.isCancelled)
        c.cancel()
        assertTrue(c.isCancelled)
    }

    /** 按时间节流的弱网输入流：每次 read 返回固定小块，同时推进假时钟。 */
    private class ThrottledStream(
        private val totalBytes: Int,
        private val chunk: Int,
        private val perReadMs: Long,
        private val clock: LongArray,
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int = if (pos < totalBytes) 7 else -1

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (pos >= totalBytes) return -1
            val n = minOf(chunk, len, totalBytes - pos)
            java.util.Arrays.fill(b, off, off + n, 7)
            pos += n
            clock[0] += perReadMs * n / chunk
            return n
        }
    }

    @Test
    fun `weak link progress line keeps changing over the real downloader callback chain`() {
        // 100MB 的包、40KB/s 弱网：真实 pump 回调按 Downloader.shouldReport 的
        // 250ms/1MB 节流发帧；把它直接喂给 DownloadProgress.ProgressLine（Activity
        // 里 onProgress 用的同一个类）。
        // 断言分两层：每帧渲染出的文本（frames）与去重后的不同文本数（labels）。
        // 逐帧变化凭 0.1% 量化做不到（40KB/s 每 250ms 约 10KB，100MB 的
        // 0.1% 是 100KB，约十帧才跳一位），所以这里**不断言每帧不同**；
        // 证明的是「精度改善」：旧整数百分比整段只有 101 个文本，新格式远超。
        val total = 100L * 1024 * 1024
        val clock = longArrayOf(0L)
        val labels = mutableListOf<String>()
        val frames = mutableListOf<String>()
        val line = DownloadProgress.ProgressLine()
        val doneText = mutableSetOf<String>()
        val progress =
            Downloader.Progress { done, t, _ ->
                line.render(done, t)?.let {
                    frames.add(it)
                    if (labels.lastOrNull() != it) labels.add(it)
                    doneText.add(it)
                }
            }
        val out =
            object : java.io.OutputStream() {
                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {}

                override fun write(b: Int) {}
            }
        Downloader.pump(
            input = ThrottledStream(total.toInt(), chunk = 4096, perReadMs = 100, clock = clock),
            out = out,
            total = total,
            progress = progress,
            cancel = null,
            hash = false,
            now = { clock[0] },
        )
        // 旧整数百分比下，100MB 的包整段只有 101 个不同文本；一位小数的百分比
        // 让不同文本数远超 101（精度改善）。相邻帧可以相同（量化步长决定）。
        assertTrue("expected > 101 distinct labels, got ${labels.size}", labels.size > 101)
        assertTrue("frames should outnumber deduped labels", frames.size >= labels.size)
        assertTrue(labels.first().contains("0.0%"))
        assertTrue(labels.last().contains("100.0%"))
        // 一行里单调不减：没有任何一帧让文本的百分比回退。
        val pcts = labels.map { Regex("""(\d+\.\d)%""").find(it)!!.groupValues[1].toDouble() }
        for (i in 1 until pcts.size) assertTrue("percent went backwards at $i", pcts[i] >= pcts[i - 1])
    }

    @Test
    fun `unknown total pumps real progress bytes into the log line without percent`() {
        // 真实回调链：pump → report → onBytes，total=0 也必须把已下载字节送达 UI。
        // 100KB 的包、20KB/s 弱网、4KB 读块：进度行文本只显示字节，不写百分比，
        // 也不出现「0%」。
        val totalBytes = 100 * 1024
        val clock = longArrayOf(0L)
        val labels = mutableListOf<String>()
        val line = DownloadProgress.ProgressLine()
        val progress =
            Downloader.Progress { done, t, _ ->
                line.render(done, t)?.let { label ->
                    if (labels.lastOrNull() != label) labels.add(label)
                }
            }
        Downloader.pump(
            input = ThrottledStream(totalBytes, chunk = 4096, perReadMs = 50, clock = clock),
            out = ByteArrayOutputStream(),
            total = 0,
            progress = progress,
            cancel = null,
            hash = false,
            now = { clock[0] },
        )
        assertTrue("expected progress labels for unknown total", labels.isNotEmpty())
        assertTrue(labels.none { it.contains("%") })
        assertTrue(labels.none { it.contains("0%") })
        assertTrue(labels.any { it.contains("到") || it.contains("未知") || it.contains("MB") })
        // 字节在动：至少产生多个不同文本。
        assertTrue("expected > 1 distinct labels, got ${labels.size}", labels.size > 1)
    }
}
