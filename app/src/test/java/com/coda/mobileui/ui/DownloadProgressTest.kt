package com.coda.mobileui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载进度行文本与乱序判定（#1096）。
 *
 * 对着 #1096 的原始症状：慢链路上数字长时间停在同一值、总量未知时谎报 0%、
 * 分块并发上报让数字往回跳。
 */
class DownloadProgressTest {
    private val mb = 1024L * 1024

    @Test
    fun `unknown total never claims zero percent`() {
        val label = DownloadProgress.labelOf(done = 0, total = 0)
        assertFalse(label.contains("%"))
        assertTrue(label.contains("总大小未知"))
        assertTrue(label.contains("0.0 MB"))
    }

    @Test
    fun `unknown total reads as downloaded bytes only`() {
        val label = DownloadProgress.labelOf(done = 3 * mb, total = -1)
        assertFalse(label.contains("%"))
        assertTrue(label.contains("3.0 MB"))
        assertTrue(label.contains("总大小未知"))
    }

    @Test
    fun `known total keeps percent and byte pair`() {
        val label = DownloadProgress.labelOf(done = 5 * mb, total = 10 * mb)
        assertTrue(label.contains("50.0%"))
        assertTrue(label.contains("5.0/10.0 MB"))
    }

    @Test
    fun `progress percent breaks integer-tier stagnation`() {
        // 旧写法：100MB 的包从 31.0% 到 31.9% 整数百分比一直是 31，数字长时间
        // 停在同一值（#1096 原始症状）。0.1% 精度让这一段里每一步都可见。
        val total = 100 * mb
        val samples = (0..9).map { i -> DownloadProgress.labelOf(done = total * (310 + i) / 1000, total) }
        assertTrue(samples.all { it.contains("31.") })
        assertEquals(10, samples.toSet().size)
        // 旧口径在这 10 个采样点只给出同一个整数。
        val oldInts = (0..9).map { i -> ((total * (310 + i) / 1000) * 100 / total).toInt() }.toSet()
        assertEquals(1, oldInts.size)
        assertEquals(31, oldInts.first())
    }

    @Test
    fun `progress percent is floored and never claims one hundred early`() {
        // 999/1000 是 99.9%，不能四舍五入成 100.0%；只有 done 真正到 total 才是 100.0%。
        val total = 1000L * 1024
        assertTrue(DownloadProgress.labelOf(done = total * 999 / 1000, total).contains("99.9%"))
        assertTrue(DownloadProgress.labelOf(done = total - 1, total).contains("99.9%"))
        assertTrue(DownloadProgress.labelOf(done = total, total).contains("100.0%"))
        assertTrue(DownloadProgress.labelOf(done = total + 100, total).contains("100.0%"))
        assertNull(DownloadProgress.percentOf(done = 10, total = 0))
    }

    @Test
    fun `out of order frame is dropped and never goes backwards`() {
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中 50.0%（5.0/10.0 MB）", line.render(done = 5 * mb, total = 10 * mb))
        assertNull(line.render(done = 4 * mb, total = 10 * mb))
        assertEquals("下载中 60.0%（6.0/10.0 MB）", line.render(done = 6 * mb, total = 10 * mb))
        assertNull(line.render(done = 5 * mb, total = 10 * mb))
    }

    @Test
    fun `new progress line restarts the baseline for mirror switch`() {
        val old = DownloadProgress.ProgressLine()
        old.render(done = 9 * mb, total = 10 * mb)
        // 换源/重试：调用方新建一个实例，新的一轮从小值起步。
        val fresh = DownloadProgress.ProgressLine()
        assertEquals("下载中 5.0%（0.5/10.0 MB）", fresh.render(done = 512 * 1024, total = 10 * mb))
    }

    @Test
    fun `explicit zero frame restarts the same line instead of being dropped`() {
        // 分块源答不出 206 时 Downloader 退回单连接从头重下同一 URL（无 onLog、无换行），
        // 只发一个 done=0 的重启帧；不能把后面的重下帧当旧帧全丢掉。
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中 90.0%（9.0/10.0 MB）", line.render(done = 9 * mb, total = 10 * mb))
        // 重下的低帧先到来：如果没有重启语义，会被丢成 null 让行冻在 90.0。
        assertEquals("下载中 0.0%（0.0/10.0 MB）", line.render(done = 0, total = 10 * mb))
        assertEquals("下载中 0.9%（0.1/10.0 MB）", line.render(done = 100 * 1024, total = 10 * mb))
    }

    @Test
    fun `total unknown still drops stale frames`() {
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 3.0 MB，总大小未知）", line.render(done = 3 * mb, total = 0))
        assertNull(line.render(done = 2 * mb, total = 0))
    }

    @Test
    fun `zero frame restarts a line even when total is unknown`() {
        // 分块→单连接重下、total 未知：Downloader 的 0 帧不带总量，
        // 也要把基线重置，否则重下的帧会冻在上一轮峰值。
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 9.0 MB，总大小未知）", line.render(done = 9 * mb, total = 0))
        assertEquals("下载中（已下载 0.0 MB，总大小未知）", line.render(done = 0, total = 0))
        assertEquals("下载中（已下载 1.0 MB，总大小未知）", line.render(done = 1 * mb, total = 0))
    }

    @Test
    fun `negative done is clamped to zero`() {
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 0.0 MB，总大小未知）", line.render(done = -5, total = 0))
        assertEquals("下载中 0.0%（0.0/10.0 MB）", DownloadProgress.labelOf(done = -5, total = 10 * mb))
    }

    @Test
    fun `total smaller than done keeps real total in label`() {
        // 过冲帧（服务端 Content-Length 比实际字节小）：百分比夹到 100.0%，
        // 但显示的 total 必须是真实的 10.0，不能伪造成 12.0（OCR medium）。
        val label = DownloadProgress.labelOf(done = 12 * mb, total = 10 * mb)
        assertTrue(label.contains("100.0%"))
        assertTrue(label.contains("12.0/10.0 MB"))
    }

    @Test
    fun `real callback cadence keeps moving on a slow link`() {
        // 真实回调节奏：Downloader.shouldReport 每 250ms 或每 1MB 报一次。
        // 100MB 的包、40KB/s 弱网：每 250ms 只收到 10KB，按旧写法整数百分比
        // 一整个区间都不动；0.1% 精度下按真实帧序列逐帧算出的文本持续变化。
        val total = 100 * mb
        val bps = 40 * 1024L
        val intervalMs = 250L
        val line = DownloadProgress.ProgressLine()
        val labels = mutableListOf<String>()
        var done = 0L
        var t = 0L
        var lastBytes = 0L
        var lastMs = 0L
        // 只在 shouldReport 返回 true 时（也就是真实会回调到 UI 的那些帧）采样。
        while (done < total) {
            t += intervalMs
            done = minOf(total, bps * t / 1000L)
            if (done - lastBytes < 1_048_576L && t - lastMs < intervalMs) continue
            lastBytes = done
            lastMs = t
            val label = line.render(done, total) ?: error("monotonic frames must never be dropped")
            if (labels.lastOrNull() != label) labels.add(label)
        }
        // 弱网下从 0 到 100MB 会产出大量不同的文本（远多于旧写法的 101 个整数档）。
        assertTrue("expected many distinct labels, got ${labels.size}", labels.size > 500)
        // 同一时刻旧整数写法只会有 101 个不同值。
        assertTrue(labels.first().contains("0.0%"))
        assertTrue(labels.last().contains("100.0%"))
    }

    @Test
    fun `real chain drops stale frame within a line and resets on a new line`() {
        // 模拟真实 onProgress 顺序：先来高帧、乱序低帧、再来更高帧；
        // 然后 onLog 换行（换源/重试）后新的一轮从小值重新开始。
        val line = DownloadProgress.ProgressLine()
        val a = line.render(done = 40 * mb, total = 100 * mb)!!
        assertTrue(line.render(done = 39 * mb, total = 100 * mb) == null) // 旧帧丢弃
        val b = line.render(done = 41 * mb, total = 100 * mb)!!
        assertTrue(b != a)
        // onLog 之后新建 line（新阶段 = 新行）。
        val fresh = DownloadProgress.ProgressLine()
        val restart = fresh.render(done = 1 * mb, total = 100 * mb)!!
        assertTrue(restart.contains("1.0%"))
    }

    @Test
    fun `unknown total from real callback never shows percent`() {
        // 总量未知（回调里 total <= 0 的分支）不写百分比，绝不出现 0%。
        val line = DownloadProgress.ProgressLine()
        val first = line.render(done = 2 * mb, total = 0)!!
        val second = line.render(done = 2 * mb + 10 * 1024, total = 0)!!
        assertFalse(first.contains("%"))
        assertFalse(second.contains("%"))
        assertTrue(first.contains("2.0 MB"))
        assertTrue(second.contains("2.0 MB"))
        assertTrue(second.contains("总大小未知"))
    }

    @Test
    fun `fresh line start returns non-null label and sets baseline`() {
        // 新实例首帧不可能被丢弃：start 直接返回文本，并把基线记为 done。
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中 50.0%（5.0/10.0 MB）", line.start(done = 5 * mb, total = 10 * mb))
        // 基线已设置：随后的更小帧按旧帧丢弃，更大的帧正常显示。
        assertNull(line.render(done = 4 * mb, total = 10 * mb))
        assertEquals("下载中 60.0%（6.0/10.0 MB）", line.render(done = 6 * mb, total = 10 * mb))
        // 总量未知时 start 同样不写百分比。
        val unknown = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 3.0 MB，总大小未知）", unknown.start(done = 3 * mb, total = 0))
    }
}
