package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * 备份条目的父链校验（#803）。
 *
 * base 传入的路径可能本身含符号链接（Android 的 /data/user/0 → /data/data）。
 * 父链从非规范路径拼出来时永远走不到 canonical 根，所有条目都被判
 * 「父目录是符号链接」或「越界」，常规设备上备份导入全挂。
 */
class BackupRestoreEntryTest {
    private fun tmpDir(): File = Files.createTempDirectory("coda-backup").toFile()

    @Test
    fun `base 本身经符号链接时条目仍能恢复`() {
        val dir = tmpDir()
        val real = File(dir, "real").apply { mkdirs() }
        val alias = File(dir, "alias")
        Files.createSymbolicLink(alias.toPath(), real.toPath())
        // base 走别名路径：canonical 根在 real 下，父链必须也能走到。
        val written = DataBackup.restoreEntry(alias, "files/sub/a.txt", "内容".byteInputStream(), 1024)
        assertEquals("内容".toByteArray().size.toLong(), written)
        assertEquals("内容", File(real, "files/sub/a.txt").readText())
        dir.deleteRecursively()
    }

    @Test
    fun `根下已有符号链接目录仍被拒绝`() {
        val dir = tmpDir()
        val real = File(dir, "real").apply { mkdirs() }
        val outside = File(dir, "outside").apply { mkdirs() }
        Files.createSymbolicLink(File(real, "files").toPath(), outside.toPath())
        try {
            DataBackup.restoreEntry(real, "files/evil.txt", "x".byteInputStream(), 1024)
            fail("父目录是符号链接必须拒绝")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("符号链接"))
        }
        assertEquals(0, outside.listFiles()!!.size)
        dir.deleteRecursively()
    }

    @Test
    fun `拒绝绝对路径和越界路径包括同前缀的兄弟目录`() {
        val dir = tmpDir()
        val root = File(dir, "out").apply { mkdir() }
        val sibling = File(dir, "out-other").apply { mkdir() }
        val absolute = File(sibling, "absolute.txt").absolutePath
        for (name in listOf("../escape", "a/../../out-other/file", absolute, "a/../file", "./file", "a//file")) {
            assertThrows(name, IllegalStateException::class.java) {
                DataBackup.restoreEntry(root, name, "x".byteInputStream(), 1)
            }
        }
        assertFalse(File(dir, "escape").exists())
        assertTrue(sibling.listFiles()!!.isEmpty())
        assertTrue(root.listFiles()!!.isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `只替换末端链接本身不覆盖或创建其目标`() {
        val dir = tmpDir()
        val root = File(dir, "out").apply { mkdir() }
        val outside = File(dir, "outside").apply { writeText("old") }
        val missing = File(dir, "missing")
        for (target in listOf(outside, missing)) {
            val leaf = File(root, target.name)
            Files.createSymbolicLink(leaf.toPath(), target.toPath())
            assertEquals(3L, DataBackup.restoreEntry(root, leaf.name, "new".byteInputStream(), 3))
            assertFalse(Files.isSymbolicLink(leaf.toPath()))
            assertEquals("new", leaf.readText())
        }
        assertEquals("old", outside.readText())
        assertFalse(missing.exists())
        dir.deleteRecursively()
    }

    @Test
    fun `直接子项也能恢复`() {
        val dir = tmpDir()
        val written = DataBackup.restoreEntry(dir, "top.txt", "t".byteInputStream(), 1024)
        assertEquals(1L, written)
        assertEquals("t", File(dir, "top.txt").readText())
        dir.deleteRecursively()
    }

    @Test
    fun `超出限额中止且不越界`() {
        val dir = tmpDir()
        try {
            DataBackup.restoreEntry(dir, "big.bin", ByteArray(2048).inputStream(), 1024)
            fail("超限必须抛错")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("过大"))
        }
        dir.deleteRecursively()
    }

    @Test
    fun `hard linked destination is replaced without truncating its alias`() {
        val dir = tmpDir()
        val alias = File(dir, "alias").apply { writeText("old") }
        val leaf = File(dir, "leaf")
        Files.createLink(leaf.toPath(), alias.toPath())
        assertEquals(3L, DataBackup.restoreEntry(dir, "leaf", "new".byteInputStream(), 3))
        assertEquals("new", leaf.readText())
        assertEquals("old", alias.readText())
        assertFalse(Files.isSameFile(leaf.toPath(), alias.toPath()))
        dir.deleteRecursively()
    }

    @Test
    fun `read failure after a partial write preserves old file and removes temp`() {
        val dir = tmpDir()
        val leaf = File(dir, "leaf").apply { writeText("old") }
        val input =
            object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun read(buffer: ByteArray): Int {
                    if (available() == 0) throw IOException("interrupted")
                    return super.read(buffer)
                }
            }
        assertThrows(IOException::class.java) { DataBackup.restoreEntry(dir, "leaf", input, 10) }
        assertEquals("old", leaf.readText())
        assertEquals(setOf("leaf"), dir.list()!!.toSet())
        dir.deleteRecursively()
    }

    @Test
    fun `remaining package budget applies before replacing the next file`() {
        val dir = tmpDir()
        val leaf = File(dir, "leaf").apply { writeText("old") }
        val cap = 8L * 1024 * 1024 * 1024
        assertEquals(cap / 2, DataBackup.remainingEntryLimit(0))
        assertEquals(0L, DataBackup.remainingEntryLimit(cap))
        val remaining = DataBackup.remainingEntryLimit(cap - 2)
        assertThrows(IllegalStateException::class.java) {
            DataBackup.restoreEntry(dir, "leaf", "new".byteInputStream(), remaining)
        }
        assertEquals("old", leaf.readText())
        assertEquals(setOf("leaf"), dir.list()!!.toSet())
        assertEquals(2L, DataBackup.restoreEntry(dir, "leaf", "ok".byteInputStream(), remaining))
        assertEquals("ok", leaf.readText())
        dir.deleteRecursively()
    }

    @Test
    fun `swapping a parent mid stream cannot redirect publication or cleanup`() {
        val dir = tmpDir()
        val root = File(dir, "root").apply { mkdir() }
        val parent = File(root, "parent").apply { mkdir() }
        val saved = File(root, "saved")
        val outside = File(dir, "outside").apply { mkdir() }
        File(parent, "file").writeText("old")
        File(outside, "file").writeText("keep")
        val input =
            object : ByteArrayInputStream(byteArrayOf(1)) {
                override fun read(buffer: ByteArray): Int {
                    if (available() > 0) {
                        Files.move(parent.toPath(), saved.toPath())
                        Files.createSymbolicLink(parent.toPath(), outside.toPath())
                    }
                    return super.read(buffer)
                }
            }
        assertThrows(IllegalStateException::class.java) { DataBackup.restoreEntry(root, "parent/file", input, 10) }
        assertEquals("keep", File(outside, "file").readText())
        assertEquals("old", File(saved, "file").readText())
        assertEquals(setOf("file"), saved.list()!!.toSet())
        Files.delete(parent.toPath())
        dir.deleteRecursively()
    }
}
