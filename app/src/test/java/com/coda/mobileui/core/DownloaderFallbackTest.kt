package com.coda.mobileui.core

import com.coda.mobileui.ui.DownloadProgress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * 分块→单连接同 URL 回退的端到端行为（#1096）。
 *
 * 真机上这条路径只有在「分块时源答不出 206」才会走到，JVM 单测里用
 * [Downloader.openForTest] 注入假连接来复现：第一轮分块拿 200（不支持 Range），
 * 回退后单连接从头重下拿 200 完整内容。
 *
 * 断言三件事：
 * 1. `onLog` 收到降级提示（原有日志行形式，不新增展示区）；
 * 2. 回退时进度收到一个 0 帧（重启信号），UI 轨迹重置基线；
 * 3. 回退后的进度继续增长（不会冻在上一轮峰值）。
 */
class DownloaderFallbackTest {
    @After
    fun tearDown() {
        Downloader.openForTest = null
    }

    /** 慢速流：每次最多读 chunk 字节并睡 perReadMs，让 pump 按 250ms 节流出多帧进度。 */
    private class ThrottledInput(
        private val body: ByteArray,
        private val chunk: Int,
        private val perReadMs: Long,
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int = if (pos < body.size) body[pos++].toInt() and 0xff else -1

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (pos >= body.size) return -1
            val n = minOf(chunk, len, body.size - pos)
            System.arraycopy(body, pos, b, off, n)
            pos += n
            Thread.sleep(perReadMs)
            return n
        }
    }

    /** 只回答状态码、Content-Length、Accept-Ranges 与 body 的假连接。 */
    private class FakeConn(
        private val code: Int,
        private val body: ByteArray,
        private val contentLength: Long? = body.size.toLong(),
        private val acceptRanges: String? = null,
    ) : HttpURLConnection(URL("https://example.invalid/apk")) {
        override fun getResponseCode(): Int = code

        override fun getHeaderField(name: String?): String? =
            when {
                name.equals("Accept-Ranges", ignoreCase = true) -> acceptRanges
                else -> null
            }

        override fun getHeaderFieldLong(
            name: String?,
            defaultValue: Long,
        ): Long =
            when {
                name.equals("Content-Length", ignoreCase = true) -> contentLength ?: defaultValue
                else -> defaultValue
            }

        override fun getInputStream(): InputStream = ThrottledInput(body, chunk = 64 * 1024, perReadMs = 60)

        override fun getErrorStream(): InputStream? = if (code >= 400) ByteArrayInputStream(ByteArray(0)) else null

        override fun disconnect() {}

        override fun usingProxy(): Boolean = false

        override fun connect() {}
    }

    @Test
    fun `chunked source answering 200 falls back to single connection with log line and growing progress`() {
        // 9MB：达到分块阈值（8MB），2 并发时 shouldSplit 为真。
        val total = 9L * 1024 * 1024
        val content = ByteArray(total.toInt()) { 3 }
        val dir = Files.createTempDirectory("coda-fallback").toFile()
        val target = java.io.File(dir, "update.apk")

        var calls = 0
        Downloader.openForTest = { req, resumeFrom ->
            calls++
            // 首次探测（resumeFrom=0）与单连接重下（resumeFrom=0）都回 200 全量；
            // 分块请求的 resumeFrom 同样是 0，但用 Range 头区分。返回 200 完整
            // body 让分块阶段拿到非 206 -> rangeUnsupported -> 退回单连接。
            FakeConn(200, content, acceptRanges = "bytes")
        }

        val logs = mutableListOf<String>()
        val textFrames = mutableListOf<String>()
        val line = DownloadProgress.ProgressLine()
        val res =
            Downloader.fetch(
                Downloader.Request(
                    url = "https://example.invalid/apk",
                    out = target,
                    expectedSize = total,
                    resume = true,
                    concurrency = 2,
                ),
                onProgress = { done, t, _ ->
                    line.render(done, t)?.let { textFrames.add(it) }
                },
                onLog = { logs.add(it) },
            )
        assertTrue("download should succeed, got ${res.kind} ${res.detail}", res.ok)
        assertTrue("opener should have been called", calls >= 1)

        // 1) 降级提示进了原有日志行回调。
        assertTrue(
            "expected fallback notice in logs: $logs",
            logs.any { it.contains("不支持分块") || it.contains("单连接") },
        )
        // 2) 回退时发了 0 帧：渲染轨迹里重下之后从 0.0% 重新开始。
        // 用精确边界匹配，免得「100.0%」也被当成 0.0%。
        // 分块阶段（200 非 206）不会产生进度帧，所以轨迹里应只有回退后的
        // 一条 0.0% 开头。
        val zeroIndexes = textFrames.withIndex().filter { it.value.contains(" 0.0%") }.map { it.index }
        assertTrue("expected a 0 frame from the restart signal: $textFrames", zeroIndexes.isNotEmpty())
        val restartIndex = zeroIndexes.first()
        assertEquals("unexpected duplicate 0 frames", 1, zeroIndexes.size)
        // 3) 回退后的进度继续增长，且最后到 100.0%。
        val tail = textFrames.subList(restartIndex, textFrames.size)
        val pcts =
            tail.mapNotNull {
                val m = Regex("""(\d+\.\d)%""").find(it)
                m?.groupValues?.get(1)?.toDouble()
            }
        assertTrue("post-restart percents should grow: $pcts", pcts.size > 1)
        for (i in 1 until pcts.size) assertTrue("percent regressed at $i: $pcts", pcts[i] >= pcts[i - 1])
        assertTrue("final frame should be complete: ${tail.last()}", tail.last().contains("100.0%"))
        dir.deleteRecursively()
    }
}
