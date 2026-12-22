package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 同 URL 分块→单连接回退的可见提示与重启帧（#1096）。
 *
 * 真实 HTTP 服务（ServerSocket）：探测请求带 `Accept-Ranges: bytes` 触发分块；分块子请求
 * 带 Range 收到的却是 200（不认 Range），于是 Downloader 走 `rangeUnsupported` 分支退回
 * 单连接重下同一 URL。验证：onLog 收到可见的降级说明（原有日志行），progress 收到 0 帧
 * 重启乱序基线，回退后的进度继续增长到总量，文件内容正确落位。
 */
class DownloaderChunkFallbackTest {
    private fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `range unsupported fallback notifies the log line and restarts progress from zero`() {
        val total = (ChunkPlan.SPLIT_MIN_BYTES + 1024).toInt()
        val payload = ByteArray(total) { (it % 251).toByte() }
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val serveThread =
            thread(isDaemon = true, name = "fake-http") {
                try {
                    while (!server.isClosed) {
                        val socket = runCatching { server.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            try {
                                socket.use { s ->
                                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                                    var range: String? = null
                                    while (true) {
                                        val line = reader.readLine() ?: break
                                        if (line.isEmpty()) break
                                        if (line.startsWith("Range:", ignoreCase = true)) range = line
                                    }
                                    val out = s.getOutputStream()
                                    val head =
                                        buildString {
                                            append("HTTP/1.1 200 OK\r\n")
                                            append("Content-Type: application/octet-stream\r\n")
                                            append("Content-Length: ${payload.size}\r\n")
                                            // 探测（无 Range）声称支持 Range；带 Range 的子请求仍回 200 全量，
                                            // 模拟「答不出 206」的源。
                                            if (range == null) append("Accept-Ranges: bytes\r\n")
                                            append("Connection: close\r\n\r\n")
                                        }
                                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                                    out.write(payload)
                                    out.flush()
                                }
                            } catch (_: Exception) {
                                // 客户端提前断开：忽略。
                            }
                        }
                    }
                } catch (_: Exception) {
                    // server 关闭。
                }
            }
        val dir = File(System.getProperty("java.io.tmpdir"), "coda-chunk-fallback-${System.nanoTime()}").apply { mkdirs() }
        try {
            val url = "http://127.0.0.1:${server.localPort}/file"
            val target = File(dir, "out.apk")
            val logs = CopyOnWriteArrayList<String>()
            val frames = CopyOnWriteArrayList<Pair<Long, Long>>()
            val res =
                Downloader.fetch(
                    Downloader.Request(
                        url = url,
                        out = target,
                        expectedSize = payload.size.toLong(),
                        expectedSha256 = sha256(payload),
                        resume = true,
                        concurrency = 4,
                    ),
                    onProgress = { done, totalBytes, _ -> frames += done to totalBytes },
                    onLog = { logs += it },
                )
            assertTrue("回退后单连接下载应成功：${res.detail}", res.ok)
            assertEquals("落位文件内容应与源一致", sha256(payload), sha256(target.readBytes()))
            assertTrue(
                "回退要有原有日志行的可见说明：$logs",
                logs.any { it.contains("源不支持分块下载") && it.contains("单连接") },
            )
            val restartIndex = frames.indexOfFirst { it.first == 0L }
            assertTrue("回退重下要发 0 帧重启乱序基线：$frames", restartIndex >= 0)
            val afterRestart = frames.drop(restartIndex)
            assertTrue("回退后进度要越过 0 继续增长：$frames", afterRestart.any { it.first > 0L })
            assertEquals("进度最终应到总量：$frames", payload.size.toLong(), afterRestart.maxOf { it.first })
            assertTrue("进度帧 total 应等于总长", afterRestart.all { it.second == payload.size.toLong() })
        } finally {
            runCatching { server.close() }
            serveThread.join(1000)
            dir.deleteRecursively()
        }
    }
}
