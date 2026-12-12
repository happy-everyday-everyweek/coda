package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份文件名与进度快照（#1107）。
 *
 * 两件都是纯逻辑，不碰 Context：文件名只由勾选的分类决定，进度只由计数决定。
 * 正因如此它们能在这里被逐条钉住——真机截图覆盖不到「导出的文件名对不对」。
 */
class BackupNamingTest {
    @Test
    fun `全量备份文件名带 full 标记`() {
        val name = DataBackup.defaultFileName(BackupCategory.DEFAULT)
        assertTrue("实际：$name", name.startsWith("coda-backup-full-"))
        assertTrue(name.endsWith(".zip"))
    }

    @Test
    fun `部分备份文件名列出分类缩写`() {
        val name = DataBackup.defaultFileName(setOf(BackupCategory.PREFS, BackupCategory.PROMPTS))
        assertTrue("实际：$name", name.startsWith("coda-backup-partial-prefs-prompts-"))
        assertTrue(name.endsWith(".zip"))
    }

    @Test
    fun `分类缩写按枚举声明序拼接而不是按传入顺序`() {
        // 同一组勾选必须每次得到同一个名字，否则导出目录里会出现
        // 两个内容相同、名字不同的备份，用户无从判断。
        val a = DataBackup.defaultFileName(setOf(BackupCategory.PROMPTS, BackupCategory.PREFS))
        val b = DataBackup.defaultFileName(setOf(BackupCategory.PREFS, BackupCategory.PROMPTS))
        assertEquals(a, b)
    }

    @Test
    fun `一个分类都没勾时退回不带标记的旧名`() {
        // 界面会拦「至少勾选一项」，但函数本身不能产出一个
        // `coda-backup-partial--20260101-1200.zip` 这种坏名字。
        val name = DataBackup.defaultFileName(emptySet())
        assertFalse("实际：$name", name.contains("partial"))
        assertTrue(name.startsWith("coda-backup-"))
    }

    @Test
    fun `旧的无参重载仍然可用`() {
        assertTrue(DataBackup.defaultFileName().startsWith("coda-backup-"))
    }

    @Test
    fun `总量未知时进度不给百分比`() {
        // 包内没声明大小时不能拿一个永远不动的 0% 冒充「有进度」，
        // 界面据 hasTotal 退回不确定态。
        val p = DataBackup.Progress(entry = "files/x", entriesDone = 3, entriesTotal = 0, bytesDone = 100, bytesTotal = 0)
        assertFalse(p.hasTotal)
        assertEquals(0f, p.fraction, 0f)
    }

    @Test
    fun `进度按条目数算比例并夹在 0 到 1`() {
        assertEquals(0.5f, DataBackup.Progress("a", 5, 10, 0, 0).fraction, 0.001f)
        // 估算总量比实际少时不能报出 110%。
        assertEquals(1f, DataBackup.Progress("a", 11, 10, 0, 0).fraction, 0.001f)
        assertEquals(0f, DataBackup.Progress("a", 0, 10, 0, 0).fraction, 0.001f)
    }

    @Test
    fun `条目总数未知时按字节算比例`() {
        val p = DataBackup.Progress("a", 0, 0, 50, 100)
        assertTrue(p.hasTotal)
        assertEquals(0.5f, p.fraction, 0.001f)
    }
}
