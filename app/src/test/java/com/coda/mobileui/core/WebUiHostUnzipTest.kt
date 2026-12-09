package com.coda.mobileui.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 解包缓冲复用之下的逐条目正确性（#853）。
 *
 * 旧实现每解一个条目就 `ByteArray(64 * 1024)`，上限 5000 个条目意味着解包期间
 * 5000 次 64KB 分配。缓冲提到循环外后，同一块内存会在不同条目间连续复用：
 * 只要某次写入长度算错、或跨缓冲边界的尾部残留没被覆盖，就会串到后续条目的文件里。
 * 这里用长度互不相同（含 64KB 正好一整块、以及多出几个字节）的条目钉住内容。
 */
class WebUiHostUnzipTest {
    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("webui-unzip").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun zipOf(
        name: String,
        entries: List<Pair<String, ByteArray>>,
    ): File {
        val file = File(tmp, name)
        ZipOutputStream(FileOutputStream(file)).use { out ->
            for ((entryName, bytes) in entries) {
                out.putNextEntry(ZipEntry(entryName))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `entries keep their own bytes when the buffer is reused`() {
        val exactlyOneBuffer = ByteArray(64 * 1024) { (it % 251).toByte() }
        val overOneBuffer = ByteArray(64 * 1024 + 7) { ((it * 31) % 241).toByte() }
        val archive =
            zipOf(
                "assets.zip",
                listOf(
                    "a.txt" to "hello coda".toByteArray(),
                    "nested/b.bin" to exactlyOneBuffer,
                    "nested/c.bin" to overOneBuffer,
                    "empty.txt" to ByteArray(0),
                ),
            )
        val target = File(tmp, "out")

        assertNull(WebUiHost.unzip(archive, target))

        assertArrayEquals("hello coda".toByteArray(), File(target, "a.txt").readBytes())
        assertArrayEquals(exactlyOneBuffer, File(target, "nested/b.bin").readBytes())
        assertArrayEquals(overOneBuffer, File(target, "nested/c.bin").readBytes())
        assertTrue(File(target, "empty.txt").isFile)
        assertTrue(File(target, "empty.txt").length() == 0L)
    }

    @Test
    fun `traversal entries are skipped and stay inside the target`() {
        val archive =
            zipOf(
                "traversal.zip",
                listOf(
                    "../escape.txt" to "outside".toByteArray(),
                    "ok.txt" to "inside".toByteArray(),
                ),
            )
        val target = File(tmp, "out")

        assertNull(WebUiHost.unzip(archive, target))

        assertFalse(File(tmp, "escape.txt").exists())
        assertArrayEquals("inside".toByteArray(), File(target, "ok.txt").readBytes())
    }
}
