package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId

/**
 * 未选工作区时自动建临时工作区（#1098）。
 *
 * 覆盖三件容易做错的事：目录真的建出来且可写；同一秒重复发送复用同一个目录
 * 而不是报错；清理只删名字是时间戳的目录，且保留最近 20 个。
 */
class TempWorkspaceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 2026-01-02 03:04:05 +08:00。 */
    private val now = 1_767_294_245_000L

    @Test
    fun stampIsReadableAndSortable() {
        assertEquals("20260102-030405", TempWorkspace.stamp(now, zone))
    }

    @Test
    fun tmpRootSitsUnderWorkspaceTmp() {
        val root = File("/sdcard/Coda")
        assertEquals(
            File("/sdcard/Coda/Workspace/tmp").absolutePath,
            TempWorkspace.tmpRoot(root).absolutePath,
        )
    }

    @Test
    fun prepareCreatesUsableDirectory() {
        val root = temp.newFolder("Coda")
        val outcome = TempWorkspace.prepare(root, now)
        assertTrue(outcome.error, outcome.ok)
        val dir = requireNotNull(outcome.dir)
        // 目录名按设备本地时区生成：断言形状与本机时区下的时间戳一致，
        // 不写死具体字符串（CI 跑在 UTC，写死会因时区不同而失败）。
        assertEquals(TempWorkspace.stamp(now), dir.name)
        assertTrue(Regex("""\d{8}-\d{6}""").matches(dir.name))
        assertTrue(dir.isDirectory)
        assertTrue(dir.canWrite())
        // 父目录也要建出来：Coda/Workspace/tmp 一开始都不存在。
        assertTrue(File(root, "Workspace/tmp").isDirectory)
    }

    @Test
    fun prepareReusesSameSecondDirectory() {
        val root = temp.newFolder("Coda")
        val first = TempWorkspace.prepare(root, now)
        // 同秒内第二条消息：复用同一个目录，不能因为 mkdirs 返回 false 就失败。
        val second = TempWorkspace.prepare(root, now)
        assertTrue(second.error, second.ok)
        assertEquals(first.dir?.absolutePath, second.dir?.absolutePath)
    }

    @Test
    fun explicitWorkspaceWins() {
        val root = temp.newFolder("Coda")
        val chosen = temp.newFolder("chosen")
        val outcome = TempWorkspace.resolve(chosen.absolutePath, root, now)
        assertEquals(chosen.absolutePath, outcome.dir?.absolutePath)
        // 显式选择优先，不该顺手建临时目录。
        assertFalse(File(root, "Workspace/tmp").exists())
    }

    @Test
    fun fileAsExplicitWorkspaceSaysNotADirectory() {
        val root = temp.newFolder("Coda")
        val file = temp.newFile("notes.txt")
        val outcome = TempWorkspace.resolve(file.absolutePath, root, now)
        assertFalse(outcome.ok)
        // 「不存在」与「不是目录」是两回事：报错要指得出到底是哪种。
        assertTrue(outcome.error.orEmpty().contains("不是目录"))
    }

    @Test
    fun missingExplicitWorkspaceFailsInsteadOfFallingBack() {
        val root = temp.newFolder("Coda")
        val outcome = TempWorkspace.resolve(File(root, "gone").absolutePath, root, now)
        assertFalse(outcome.ok)
        assertNull(outcome.dir)
        assertNotNull(outcome.error)
    }

    @Test
    fun blankExplicitFallsBackToTemp() {
        val root = temp.newFolder("Coda")
        val outcome = TempWorkspace.resolve("  ", root, now)
        assertTrue(outcome.error, outcome.ok)
        assertEquals(TempWorkspace.stamp(now), outcome.dir?.name)
    }

    @Test
    fun pruneKeepsNewestAndSparesForeignDirectories() {
        val root = temp.newFolder("Coda")
        val base = TempWorkspace.tmpRoot(root)
        assertTrue(base.mkdirs())
        // 25 个时间戳目录（按秒递增）+ 1 个用户自己的目录。
        val names = (0 until 25).map { TempWorkspace.stamp(now + it * 1000L, zone) }
        names.forEach { assertTrue(File(base, it).mkdirs()) }
        val mine = File(base, "my-own-notes")
        assertTrue(mine.mkdirs())

        TempWorkspace.prune(base, keep = 20)

        val left =
            base
                .listFiles()!!
                .filter { it.isDirectory }
                .map { it.name }
                .toSet()
        assertEquals(20 + 1, left.size)
        // 最新的 20 个还在，最旧的 5 个被删。
        names.takeLast(20).forEach { assertTrue("应保留 $it", it in left) }
        names.take(5).forEach { assertFalse("应删除 $it", it in left) }
        assertTrue("非时间戳目录不能被删", "my-own-notes" in left)
    }

    @Test
    fun pruneNoOpBelowLimit() {
        val root = temp.newFolder("Coda")
        val base = TempWorkspace.tmpRoot(root)
        assertTrue(base.mkdirs())
        val names = (0 until 3).map { TempWorkspace.stamp(now + it * 1000L, zone) }
        names.forEach { assertTrue(File(base, it).mkdirs()) }

        TempWorkspace.prune(base, keep = 20)

        assertEquals(3, base.listFiles()!!.count { it.isDirectory })
    }

    @Test
    fun pruneNeverFollowsSymlinks() {
        val root = temp.newFolder("Coda")
        val base = TempWorkspace.tmpRoot(root)
        assertTrue(base.mkdirs())
        // 外部目录：无论如何都不能被临时工作区清理碰到。
        val outside = temp.newFolder("outside")
        val keepMe = File(outside, "important.txt")
        keepMe.writeText("do not delete")
        // 25 个时间戳目录让它触发清理，其中最新那个是指向外部目录的链接，
        // 名字同样是时间戳形状——只看 isDirectory 会把它当目录递归删掉。
        val names = (0 until 25).map { TempWorkspace.stamp(now + it * 1000L, zone) }
        names.dropLast(1).forEach { assertTrue(File(base, it).mkdirs()) }
        val link = File(base, names.last())
        try {
            java.nio.file.Files
                .createSymbolicLink(link.toPath(), outside.toPath())
        } catch (_: Exception) {
            // 文件系统不支持符号链接（部分 CI 容器）：这条断言无从验证，跳过。
            return
        }

        TempWorkspace.prune(base, keep = 20)

        assertTrue("链接目标不能被删", keepMe.exists())
        assertEquals("do not delete", keepMe.readText())
    }

    @Test
    fun discardRemovesTheUnusedDirectory() {
        val root = temp.newFolder("Coda")
        val outcome = TempWorkspace.prepare(root, now)
        val dir = requireNotNull(outcome.dir)
        File(dir, "leftover.txt").writeText("x")

        TempWorkspace.discard(dir)

        assertFalse(dir.exists())
    }

    @Test
    fun pruneToleratesMissingParent() {
        val root = temp.newFolder("Coda")
        // 还没建过任何临时目录：清理必须安静地什么都不做。
        TempWorkspace.prune(File(root, "Workspace/tmp"), keep = 20)
        assertFalse(File(root, "Workspace/tmp").exists())
    }
}
