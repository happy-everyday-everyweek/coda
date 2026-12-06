package com.coda.mobileui.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 压缩包根层列举（OCR #915）。
 *
 * `zip -r x.zip .` 生成的条目带 `./` 前缀，条目内部也可能出现 `/./`。
 * 这两类写法都不能在根层合成一个假目录（"."），否则真实顶层条目会被藏起来，
 * 用户看到的根目录几乎是空的。
 */
class ArchiveKitListTest {
    private lateinit var tmp: File

    @Before
    fun setUp() {
        tmp = Files.createTempDirectory("archivelist").toFile()
    }

    @After
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun zipOf(
        name: String,
        entries: List<String>,
    ): File {
        val file = File(tmp, name)
        ZipOutputStream(FileOutputStream(file)).use { out ->
            for (e in entries) {
                out.putNextEntry(ZipEntry(e))
                if (!e.endsWith("/")) out.write("x".toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `dot-prefixed archive lists real top-level entries`() {
        val zip = zipOf("dot.zip", listOf("./a.txt", "./dir/b.txt"))
        val root = ArchiveKit.list(zip, "", env = null)
        val names = root.map { it.name }
        assertTrue("顶层文件要露出来：$names", "a.txt" in names)
        assertTrue("顶层目录要露出来：$names", "dir" in names)
        assertFalse("不能出现假的 . 目录：$names", "." in names)
    }

    @Test
    fun `inner dot segment does not create a phantom directory`() {
        val zip = zipOf("inner.zip", listOf("dir/./b.txt", "a.txt"))
        val root = ArchiveKit.list(zip, "", env = null)
        val names = root.map { it.name }
        assertEquals(listOf("dir", "a.txt"), names)
    }
}
