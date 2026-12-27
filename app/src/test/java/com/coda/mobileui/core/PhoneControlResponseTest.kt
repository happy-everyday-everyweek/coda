package com.coda.mobileui.core

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket

/** 用内存流走真实的请求解析、路由和异常兜底，不启动监听线程（#871）。 */
class PhoneControlResponseTest {
    private fun exchange(
        input: InputStream,
        output: ByteArrayOutputStream,
    ): String {
        val socket =
            object : Socket() {
                override fun setSoTimeout(timeout: Int) = Unit

                override fun getInputStream() = input

                override fun getOutputStream() = output
            }
        PhoneControlServer(ContextWrapper(null), 0, "unused").handleConnection(socket)
        assertTrue(socket.isClosed)
        return output.toString("UTF-8")
    }

    @Test
    fun `failure before any write still sends one 500`() {
        val input =
            object : InputStream() {
                override fun read(): Int = throw IOException("read failed")
            }
        val response = exchange(input, ByteArrayOutputStream())
        assertEquals("HTTP/1.1 500\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", response)
    }

    @Test
    fun `partial write does not retry the buffer or append a 500`() {
        val prefix = "HTTP/1.1 404"
        val output =
            object : ByteArrayOutputStream() {
                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    // 仅首次写入失败，让错误的第二次写入也能被断言看到。
                    if (size() == 0) {
                        super.write(b, off, prefix.length)
                        throw IOException("partial write")
                    }
                    super.write(b, off, len)
                }
            }
        assertEquals(prefix, exchange("GET /missing HTTP/1.1\r\n\r\n".byteInputStream(), output))
    }

    private class FailingFlush : ByteArrayOutputStream() {
        override fun flush(): Unit = throw IOException("flush failed")
    }

    @Test
    fun `flush failure after JSON does not append a 500`() {
        val response = exchange("GET /ping HTTP/1.1\r\n\r\n".byteInputStream(), FailingFlush())
        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
        assertEquals("""{"ok":true,"name":"coda-mobile"}""", response.substringAfter("\r\n\r\n"))
    }

    @Test
    fun `flush failure on a rejected request keeps only the original error`() {
        val request = "POST /mcp HTTP/1.1\r\nContent-Length: invalid\r\n\r\n"
        val response = exchange(request.byteInputStream(), FailingFlush())
        assertEquals("HTTP/1.1 400\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", response)
    }
}
