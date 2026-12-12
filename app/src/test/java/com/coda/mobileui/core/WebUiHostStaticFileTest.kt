package com.coda.mobileui.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * 静态文件响应的长度一致性（#852）。
 *
 * 旧实现先 `file.length()` 发 200 头、再在 `runCatching` 里打开文件。资源更新
 * （`dist` 改名成 `dist.bak` 换新版）正好落在两步之间时，头里声明 N 字节、
 * 状态 200，body 却是空的：浏览器按长度判失败，JS/CSS 一直到刷新前都是坏的。
 *
 * 这里钉住两条：长度与正文必须出自同一个已打开的文件；打不开就不能回 200。
 */
class WebUiHostStaticFileTest {
    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("webui-static").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun write(
        name: String,
        bytes: ByteArray,
    ): File = File(tmp, name).apply { writeBytes(bytes) }

    /** 取响应头里的 Content-Length；没有该头时失败。 */
    private fun contentLength(head: String): Long {
        val line =
            head.lineSequence().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?: error("响应头里没有 Content-Length：$head")
        return line.substringAfter(':').trim().toLong()
    }

    private fun statusLine(response: ByteArray): String = String(response, Charsets.ISO_8859_1).lineSequence().first()

    private fun bodyOf(response: ByteArray): ByteArray {
        val text = String(response, Charsets.ISO_8859_1)
        val split = text.indexOf("\r\n\r\n")
        check(split >= 0) { "响应里没有头/正文分隔：$text" }
        return text.substring(split + 4).toByteArray(Charsets.ISO_8859_1)
    }

    @Test
    fun `opened file reports the size of the inode it opened`() {
        val bytes = ByteArray(5000) { (it % 251).toByte() }
        val file = write("app.js", bytes)

        val opened = WebUiHost.openStaticFile(file)
        assertNotNull(opened)
        opened!!.input.use {
            assertEquals(bytes.size.toLong(), opened.length)
            assertEquals(bytes.size, it.readBytes().size)
        }
    }

    @Test
    fun `length stays bound to the opened inode when the path is swapped`() {
        // 资源更新是「写 staging → 改名换入」：路径指向新 inode，旧 inode 还在。
        // 旧实现先量长度、后打开，两步之间换入就会声明旧长度、读新内容（或反过来）。
        val oldBytes = ByteArray(4096) { 1 }
        val newBytes = ByteArray(9000) { 2 }
        val file = write("index.html", oldBytes)

        val opened = WebUiHost.openStaticFile(file)
        assertNotNull(opened)
        // 模拟换入：新内容写成另一个 inode，再原子改名覆盖路径。
        val staging = File(tmp, "index.html.staging").apply { writeBytes(newBytes) }
        assertTrue(staging.renameTo(file))
        assertEquals(newBytes.size.toLong(), file.length())

        opened!!.input.use {
            // 声明长度与随后读到的正文都来自旧 inode，绝不会长度对不上正文。
            assertEquals(oldBytes.size.toLong(), opened.length)
            assertTrue(oldBytes.contentEquals(it.readBytes()))
        }
    }

    @Test
    fun `responds 200 with a length that matches the streamed body`() {
        val bytes = ByteArray(150_000) { (it % 97).toByte() }
        val file = write("bundle.js", bytes)
        val out = ByteArrayOutputStream()

        WebUiHost.respondFile(out, file, "text/javascript; charset=utf-8")

        val response = out.toByteArray()
        val text = String(response, Charsets.ISO_8859_1)
        assertTrue(statusLine(response), statusLine(response).startsWith("HTTP/1.1 200"))
        assertEquals(bytes.size.toLong(), contentLength(text))
        val body = bodyOf(response)
        assertEquals(bytes.size, body.size)
        assertTrue(bytes.contentEquals(body))
    }

    @Test
    fun `declared length ignores a stale file length from before the swap`() {
        // 直接钉住 issue 的时序：`file.length()`（换入前的旧值）与随后 open 到的
        // 内容不是同一份。旧实现用前者发头、后者写正文，长度必然对不上。
        val bytes = ByteArray(2048) { 3 }
        val real = write("style.css", bytes)
        val stale =
            object : File(real.path) {
                // 模拟「量完长度后文件被换掉」：stat 结果停留在旧 inode 上。
                override fun length(): Long = 777
            }

        val out = ByteArrayOutputStream()
        WebUiHost.respondFile(out, stale, "text/css; charset=utf-8")

        val response = out.toByteArray()
        val text = String(response, Charsets.ISO_8859_1)
        assertTrue(statusLine(response), statusLine(response).startsWith("HTTP/1.1 200"))
        assertEquals(bytes.size.toLong(), contentLength(text))
        assertEquals(bytes.size, bodyOf(response).size)
    }

    @Test
    fun `missing file is reported instead of a 200 with an empty body`() {
        // 旧实现在这里发出「200 + Content-Length: 0」，正是 issue 描述的半截响应。
        val gone = File(tmp, "gone.js")
        val out = ByteArrayOutputStream()

        WebUiHost.respondFile(out, gone, "text/javascript; charset=utf-8")

        val response = out.toByteArray()
        assertFalse(statusLine(response), statusLine(response).startsWith("HTTP/1.1 200"))
        assertTrue(statusLine(response), statusLine(response).startsWith("HTTP/1.1 404"))
    }

    @Test
    fun `open failure is not turned into a success header`() {
        // 目录能被 stat 到，但打不开：属于「打开失败」而不是「文件不存在」。
        val dir = File(tmp, "dist").apply { mkdirs() }
        assertNull(WebUiHost.openStaticFile(dir))

        val out = ByteArrayOutputStream()
        WebUiHost.respondFile(out, dir, "text/html; charset=utf-8")
        assertFalse(statusLine(out.toByteArray()), statusLine(out.toByteArray()).startsWith("HTTP/1.1 200"))
    }
}
