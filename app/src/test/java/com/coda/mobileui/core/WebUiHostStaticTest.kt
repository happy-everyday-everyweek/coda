package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 静态资源请求路径 percent-decode 的回归测试（#850）。
 *
 * 浏览器把空格、中文编码成 %XX，磁盘上的文件是解码后的原文；修复前路径被直接
 * 当文件名用，这类资源必然 404。同时解码后的 `..` 必须继续被 canonical 包含校验
 * 拦住，不能因为“先解码”而新开一条越界通道。
 */
class WebUiHostStaticTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class Response(
        val code: Int,
        val body: String,
    )

    private fun serve(
        root: File,
        path: String,
    ): Response {
        val out = ByteArrayOutputStream()
        WebUiHost.serveStatic(out, root, path)
        val bytes = out.toByteArray()
        val separator = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val split = bytes.indexOf(separator)
        require(split >= 0) { "响应缺少头部结束标记" }
        val head = String(bytes, 0, split, Charsets.ISO_8859_1)
        val code = head.substringAfter("HTTP/1.1 ").substringBefore(' ').toInt()
        val body = String(bytes, split + separator.size, bytes.size - split - separator.size, Charsets.UTF_8)
        return Response(code, body)
    }

    private fun ByteArray.indexOf(needle: ByteArray): Int {
        for (i in 0..size - needle.size) {
            if (needle.indices.all { this[i + it] == needle[it] }) return i
        }
        return -1
    }

    @Test
    fun `space and chinese file names are served`() {
        val root = temp.newFolder("dist")
        File(root, "中文 报告.txt").writeText("hello 850")
        val r = serve(root, "/%E4%B8%AD%E6%96%87%20%E6%8A%A5%E5%91%8A.txt")
        assertEquals(200, r.code)
        assertEquals("hello 850", r.body)
    }

    @Test
    fun `plus in path is literal not space`() {
        val root = temp.newFolder("dist")
        File(root, "a b.txt").writeText("space")
        // '+' 不属于 path 的编码规则：不能解成空格去找 "a b.txt"。
        assertEquals(404, serve(root, "/a+b.txt").code)
        File(root, "a+b.txt").writeText("plus")
        // 字面 '+' 与 %2B 都指向同一个文件名（#850 点名的 %2B）。
        assertEquals(200, serve(root, "/a+b.txt").code)
        val r = serve(root, "/a%2Bb.txt")
        assertEquals(200, r.code)
        assertEquals("plus", r.body)
    }

    @Test
    fun `percent-encoded traversal is rejected after decoding`() {
        val root = temp.newFolder("dist")
        File(root.parentFile, "secret.txt").writeText("secret")
        val r = serve(root, "/%2e%2e/secret.txt")
        assertEquals(403, r.code)
        assertTrue(r.body.contains("forbidden"))
    }

    @Test
    fun `control characters are rejected after decoding`() {
        val root = temp.newFolder("dist")
        // %00 解码成 NUL：canonicalFile 会抛未捕获的 IOException 静默断连，
        // 必须在 decodePath 阶段就拒绝，回 400 而不是连接被丢弃。
        assertEquals(400, serve(root, "/a%00b.txt").code)
        // 字面控制字符同样不能进文件名。
        assertEquals(400, serve(root, "/a\u0007b.txt").code)
    }

    @Test
    fun `malformed escapes are rejected`() {
        val root = temp.newFolder("dist")
        assertEquals(400, serve(root, "/bad%zz.txt").code)
        assertEquals(400, serve(root, "/bad%2").code)
    }

    @Test
    fun `spa fallback and missing asset behavior unchanged`() {
        val root = temp.newFolder("dist")
        File(root, "index.html").writeText("<html>app</html>")
        val page = serve(root, "/settings")
        assertEquals(200, page.code)
        assertEquals("<html>app</html>", page.body)
        assertEquals(404, serve(root, "/missing.js").code)
    }
}
