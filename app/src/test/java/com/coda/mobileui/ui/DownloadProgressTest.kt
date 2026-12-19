package com.coda.mobileui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载进度展示口径（#1096）。
 *
 * 这几条不是纯数学练习，每一条都对着一个真实现象：总大小未知时显示 0%、
 * 分块并发上报让数字往回跳、换源重试后停在上一轮的百分比。
 */
class DownloadProgressTest {
    private val mb = 1024L * 1024

    @Test
    fun `unknown total yields no percent`() {
        assertNull(DownloadProgress.percentOf(done = 1_000_000, total = 0))
        assertNull(DownloadProgress.percentOf(done = 0, total = -1))
    }

    @Test
    fun `unknown total label never claims zero percent`() {
        val label = DownloadProgress.labelOf(done = 0, total = 0)
        assertFalse(label.contains("%"))
        assertTrue(label.contains("总大小未知"))
    }

    @Test
    fun `known total reports percentage and byte pair`() {
        assertEquals(50, DownloadProgress.percentOf(done = 50, total = 100))
        val label = DownloadProgress.labelOf(done = 5 * mb, total = 10 * mb)
        assertTrue(label.contains("50.0%"))
        assertTrue(label.contains("5.0/10.0 MB"))
    }

    @Test
    fun `percentage keeps one decimal so slow links still move`() {
        // 100MB 的包，1% 就是 1MB：整数百分比在慢速链路上会长时间停在同一个数。
        val total = 100 * mb
        assertEquals(15, DownloadProgress.tenthsOf(done = total * 15 / 1000, total))
        assertTrue(DownloadProgress.labelOf(done = total * 15 / 1000, total).contains("1.5%"))
    }

    @Test
    fun `bar never shows one hundred before done reaches total`() {
        // 999 千分比：文本是 99.9%，进度条必须是 99——四舍五入会让条先走满，
        // 是 #1096 要消灭的「进度条说谎」（OCR low）。
        val total = 1000L
        assertEquals(99.9, DownloadProgress.tenthsOf(done = 999, total = total)!! / 10.0, 0.0001)
        assertEquals(99, DownloadProgress.percentOf(done = 999, total = total))
        assertEquals(99, DownloadProgress.Tracker().update(done = 999, total = total)?.percent)
        // 只有 done 真正到 total 才是 100%。
        assertEquals(100, DownloadProgress.percentOf(done = total, total = total))
        assertEquals(100, DownloadProgress.Tracker().update(done = total, total = total)?.percent)
    }

    @Test
    fun `overshooting done is clamped to one hundred`() {
        // 各块快照不是同一瞬间取的，聚合值可能略超 total。
        assertEquals(100, DownloadProgress.percentOf(done = 120, total = 100))
        assertFalse(DownloadProgress.labelOf(done = 120, total = 100).contains("120"))
    }

    @Test
    fun `stale frame is dropped so percent never decreases`() {
        val t = DownloadProgress.Tracker()
        assertEquals(40, t.update(done = 400, total = 1000)?.percent)
        // 乱序到达的旧快照（比已显示的小）：整帧丢弃，界面不动。
        assertNull(t.update(done = 350, total = 1000))
        assertEquals(70, t.update(done = 700, total = 1000)?.percent)
    }

    @Test
    fun `restart from zero resets the percentage`() {
        val total = 200 * mb
        val t = DownloadProgress.Tracker()
        assertEquals(60, t.update(done = total * 60 / 100, total)?.percent)
        // 换源/重试：字节从 0 重新开始，必须重新计百分比，
        // 否则界面卡在 60% 直到新一轮追平它。
        assertEquals(0, t.update(done = 0, total)?.percent)
        assertEquals(3, t.update(done = total * 3 / 100, total)?.percent)
    }

    @Test
    fun `total becoming known switches from indeterminate to determinate`() {
        val t = DownloadProgress.Tracker()
        assertNull(t.update(done = 2_000_000, total = 0)?.percent)
        assertEquals(50, t.update(done = 2_000_000, total = 4_000_000)?.percent)
    }

    @Test
    fun `mirror switch to a different total restarts the percentage`() {
        val t = DownloadProgress.Tracker()
        assertEquals(90, t.update(done = 900, total = 1000)?.percent)
        // 换源后总量也变了（不同镜像给的包大小不一致）：同样是新的一轮。
        assertEquals(0, t.update(done = 0, total = 900)?.percent)
    }

    @Test
    fun `first callback with known total shows determinate percent`() {
        val snap = DownloadProgress.Tracker().update(done = 1, total = 4)
        assertEquals(25, snap?.percent)
        assertTrue(snap?.label?.contains("25.0%") == true)
    }

    @Test
    fun `tracker label matches labelOf for the same numbers`() {
        // 两条路径（labelOf 与 Tracker.update）必须共用同一个格式串：
        // 分开实现时措辞/单位会悄悄漂移，界面上同一进度出现两种写法。
        val total = 128 * mb
        for (permille in listOf(0, 1, 15, 427, 999, 1000)) {
            val done = total * permille / 1000
            assertEquals(
                "permille=$permille",
                DownloadProgress.labelOf(done, total),
                DownloadProgress.Tracker().update(done, total)?.label,
            )
        }
    }

    @Test
    fun `tracker and labelOf agree when total is unknown`() {
        val done = 3 * mb
        assertEquals(
            DownloadProgress.labelOf(done, 0),
            DownloadProgress.Tracker().update(done, 0)?.label,
        )
    }

    @Test
    fun `negative done is treated as zero`() {
        assertEquals(0, DownloadProgress.percentOf(done = -5, total = 100))
        assertEquals(0, DownloadProgress.Tracker().update(done = -5, total = 100)?.percent)
    }
}
