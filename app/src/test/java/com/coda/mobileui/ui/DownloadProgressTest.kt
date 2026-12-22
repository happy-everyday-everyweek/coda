package com.coda.mobileui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载进度行文本与乱序判定（#1096）。
 *
 * 这几条不是纯数学练习，每一条都对着一个真实现象：总量未知时显示 0%、
 * 分块并发上报让数字往回跳、换源重试后停在上一轮的百分比。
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
    fun `known total reports downloaded and total bytes`() {
        val label = DownloadProgress.labelOf(done = 5 * mb, total = 10 * mb)
        assertTrue(label.contains("5.0 / 10.0 MB"))
        assertFalse(label.contains("%"))
    }

    @Test
    fun `progress text keeps moving with one decimal megabytes`() {
        // 100MB 的包，250ms 聚合一帧：一位小数的 MB 让每一帧的字节变化都看得见。
        val total = 100 * mb
        val first = DownloadProgress.labelOf(done = total * 15 / 100, total)
        val second = DownloadProgress.labelOf(done = total * 15 / 100 + 200 * 1024, total)
        val third = DownloadProgress.labelOf(done = total * 15 / 100 + 400 * 1024, total)
        assertTrue(first.contains("15.0"))
        assertTrue(second.contains("15.2"))
        assertTrue(third.contains("15.4"))
        assertTrue(first != second && second != third)
    }

    @Test
    fun `out of order frame is dropped and never goes backwards`() {
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 5.0 / 10.0 MB）", line.render(done = 5 * mb, total = 10 * mb))
        assertNull(line.render(done = 4 * mb, total = 10 * mb))
        assertEquals("下载中（已下载 6.0 / 10.0 MB）", line.render(done = 6 * mb, total = 10 * mb))
        assertNull(line.render(done = 5 * mb, total = 10 * mb))
    }

    @Test
    fun `new progress line restarts the baseline for mirror switch`() {
        val old = DownloadProgress.ProgressLine()
        old.render(done = 9 * mb, total = 10 * mb)
        // 换源/重试：调用方新建一个实例，新的一轮从小值起步。
        val fresh = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 0.5 / 10.0 MB）", fresh.render(done = 512 * 1024, total = 10 * mb))
    }

    @Test
    fun `total unknown still drops stale frames`() {
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 3.0 MB，总大小未知）", line.render(done = 3 * mb, total = 0))
        assertNull(line.render(done = 2 * mb, total = 0))
    }

    @Test
    fun `negative done is clamped to zero`() {
        val line = DownloadProgress.ProgressLine()
        assertEquals("下载中（已下载 0.0 MB，总大小未知）", line.render(done = -5, total = 0))
        assertEquals("下载中（已下载 0.0 / 10.0 MB）", DownloadProgress.labelOf(done = -5, total = 10 * mb))
    }

    @Test
    fun `total smaller than done is clamped for display`() {
        val label = DownloadProgress.labelOf(done = 12 * mb, total = 10 * mb)
        assertTrue(label.contains("12.0 / 12.0 MB"))
    }
}
