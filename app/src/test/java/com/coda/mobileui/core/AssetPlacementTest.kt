package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 临时文件就位。
 *
 * 关键点是「重命名成功后不能再读临时文件的长度」——那会返回 0，
 * 而镜像账本只在 bytes > 0 时累加吞吐，记 0 等于让测速样本全部作废。
 */
class AssetPlacementTest {
    private fun dir(): File = Files.createTempDirectory("placement").toFile().apply { deleteOnExit() }

    private fun file(
        parent: File,
        name: String,
        content: String = "payload",
    ): File =
        File(parent, name).apply {
            writeText(content)
            deleteOnExit()
        }

    @Test
    fun `rename reports the target size not zero`() {
        val d = dir()
        val tmp = file(d, "a.part", "0123456789")
        val target = File(d, "a.bin")
        val result = AssetPlacement.place(tmp, target)
        assertTrue(result is AssetPlacement.Result.Placed)
        // tmp 已被重命名，tmp.length() 会是 0；这里必须拿到真实字节数。
        assertEquals(10L, (result as AssetPlacement.Result.Placed).bytes)
        assertFalse(tmp.exists())
        assertTrue(target.isFile)
    }

    @Test
    fun `missing temp file fails with a reason`() {
        val d = dir()
        val result = AssetPlacement.place(File(d, "nope.part"), File(d, "a.bin"))
        assertTrue(result is AssetPlacement.Result.Failed)
        assertTrue((result as AssetPlacement.Result.Failed).reason.contains("临时文件不存在"))
    }

    @Test
    fun `directory target is reported as such instead of a hash failure`() {
        val d = dir()
        val tmp = file(d, "a.part")
        val target = File(d, "occupied").apply { mkdirs() }
        val result = AssetPlacement.place(tmp, target)
        assertTrue(result is AssetPlacement.Result.Failed)
        assertTrue((result as AssetPlacement.Result.Failed).reason.contains("目录"))
        // 已下载并校验通过的临时文件不该被这个失败顺手删掉。
        assertTrue(tmp.isFile)
    }

    @Test
    fun `existing target is replaced`() {
        val d = dir()
        val tmp = file(d, "a.part", "new-content")
        val target = file(d, "a.bin", "old")
        val result = AssetPlacement.place(tmp, target)
        assertTrue(result is AssetPlacement.Result.Placed)
        assertEquals("new-content", target.readText())
    }

    @Test
    fun `copy fallback keeps the placement but logs the temp cleanup failure`() {
        // 覆盖「复制回退成功、但收尾删除临时文件失败」这条路（OCR #903）。
        // 之前 runCatching { tmp.delete() } 静默吞掉失败：成品就位、却把孤儿临时文件
        // 留在磁盘上无人知晓。修复后仍判 Placed（清理失败不改判成功），但必须写日志。
        // 用最小子类只覆写 renameTo/delete 来强制这两步失败，避免依赖真实磁盘权限
        // （测试环境通常是 root，改目录权限也删得掉，构不成确定性用例）。
        val d = dir()
        val backing = file(d, "a.part", "0123456789")
        val tmp =
            object : File(backing.path) {
                // 强制重命名失败，走复制回退分支。
                override fun renameTo(dest: File): Boolean = false

                // 强制收尾删除失败：模拟权限/占用/IO 错误导致的孤儿文件。
                override fun delete(): Boolean = false
            }
        val target = File(d, "a.bin")
        val result = AssetPlacement.place(tmp, target)

        assertTrue(result is AssetPlacement.Result.Placed)
        assertEquals(10L, (result as AssetPlacement.Result.Placed).bytes)
        assertEquals("0123456789", target.readText())
        // 关键断言：删除失败不能被静默吞掉，日志里要留下残留孤儿文件的线索。
        val recent = AppLog.recentLines()
        val cleanupLogs = recent.filter { it.contains("临时文件删除失败") }
        assertTrue("应记录临时文件删除失败日志，实际：$recent", cleanupLogs.isNotEmpty())
        assertTrue(cleanupLogs.any { it.contains(tmp.absolutePath) })
    }
}
