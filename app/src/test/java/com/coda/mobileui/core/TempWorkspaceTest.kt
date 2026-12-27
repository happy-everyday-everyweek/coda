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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TempWorkspaceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val workspaces = TempWorkspace()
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
        val outcome = workspaces.prepare(root, now)
        assertTrue(outcome.error, outcome.ok)
        val dir = requireNotNull(outcome.dir)
        // 目录名按设备本地时区生成：断言形状与本机时区下的时间戳一致，
        // 不写死具体字符串（CI 跑在 UTC，写死会因时区不同而失败）。
        assertTrue(dir.name.startsWith(TempWorkspace.stamp(now) + "-"))
        assertTrue(dir.isDirectory)
        assertTrue(dir.canWrite())
        // 父目录也要建出来：Coda/Workspace/tmp 一开始都不存在。
        assertTrue(File(root, "Workspace/tmp").isDirectory)
    }

    @Test
    fun concurrentSuccessAndFailureNeverShareOrDiscardFiles() {
        val root = temp.newFolder("Coda")
        val pool = Executors.newFixedThreadPool(2)
        val ready = CyclicBarrier(2)
        try {
            val tasks =
                listOf(true, false).map { success ->
                    pool.submit<File> {
                        ready.await(5, TimeUnit.SECONDS)
                        val outcome = workspaces.resolve(null, root, now)
                        val dir = requireNotNull(outcome.dir)
                        if (success) File(dir, "notes").writeText("keep")
                        ready.await(5, TimeUnit.SECONDS)
                        workspaces.finish(outcome, success, emptyList())
                        dir
                    }
                }
            val (kept, failed) = tasks.map { it.get(10, TimeUnit.SECONDS) }
            assertFalse(kept == failed)
            assertEquals("keep", File(kept, "notes").readText())
            assertFalse(failed.exists())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun explicitWorkspaceWins() {
        val root = temp.newFolder("Coda")
        val chosen = temp.newFolder("chosen")
        val outcome = workspaces.resolve(chosen.absolutePath, root, now)
        assertEquals(chosen.absolutePath, outcome.dir?.absolutePath)
        // 显式选择优先，不该顺手建临时目录。
        assertFalse(File(root, "Workspace/tmp").exists())
    }

    @Test
    fun fileAsExplicitWorkspaceSaysNotADirectory() {
        val root = temp.newFolder("Coda")
        val file = temp.newFile("notes.txt")
        val outcome = workspaces.resolve(file.absolutePath, root, now)
        assertFalse(outcome.ok)
        // 「不存在」与「不是目录」是两回事：报错要指得出到底是哪种。
        assertTrue(outcome.error.orEmpty().contains("不是目录"))
    }

    @Test
    fun missingExplicitWorkspaceFailsInsteadOfFallingBack() {
        val root = temp.newFolder("Coda")
        val outcome = workspaces.resolve(File(root, "gone").absolutePath, root, now)
        assertFalse(outcome.ok)
        assertNull(outcome.dir)
        assertNotNull(outcome.error)
    }

    @Test
    fun blankExplicitFallsBackToTemp() {
        val root = temp.newFolder("Coda")
        val outcome = workspaces.resolve("  ", root, now)
        assertTrue(outcome.error, outcome.ok)
        assertTrue(requireNotNull(outcome.dir).name.startsWith(TempWorkspace.stamp(now)))
    }

    @Test
    fun pruneAfterRestartKeepsRecentActiveAndUnownedDirectories() {
        val root = temp.newFolder("Coda")
        val base = TempWorkspace.tmpRoot(root)
        val dirs = (0 until 25).map { requireNotNull(workspaces.prepare(root, now + it * 1000L).dir) }
        val legacy = File(base, TempWorkspace.stamp(now)).apply { mkdir() }
        val unowned = File(base, legacy.name + "-" + java.util.UUID.randomUUID()).apply { mkdir() }
        val withFiles = File(dirs[1], "mine").apply { writeText("keep") }
        // 模拟重启：没有进程内引用，仍要保护内核会话列表里的工作区。
        TempWorkspace().prune(base, listOf(dirs[0].absolutePath), keep = 20)
        assertTrue(dirs[0].isDirectory)
        assertEquals("keep", withFiles.readText())
        assertTrue(legacy.isDirectory)
        assertTrue(unowned.isDirectory)
        dirs.slice(2..4).forEach { assertFalse(it.exists()) }
        dirs.takeLast(20).forEach { assertTrue(it.isDirectory) }
    }

    @Test
    fun pendingAndSuccessfulCreatesSurvivePruneAndLateFailure() {
        val root = temp.newFolder("Coda")
        val pending = workspaces.prepare(root, now)
        val success = workspaces.prepare(root, now)
        workspaces.finish(success, true, emptyList())
        workspaces.finish(success, false, emptyList())
        workspaces.prune(TempWorkspace.tmpRoot(root), emptyList(), keep = 0)
        assertTrue(requireNotNull(pending.dir).isDirectory)
        assertTrue(requireNotNull(success.dir).isDirectory)
    }

    @Test
    fun discardNeverDeletesNonemptyOrExplicitlyReferencedDirectories() {
        val root = temp.newFolder("Coda")
        val touched = workspaces.prepare(root, now)
        val note = File(requireNotNull(touched.dir), "note").apply { writeText("keep") }
        workspaces.finish(touched, false, emptyList())
        assertEquals("keep", note.readText())

        val first = workspaces.prepare(root, now)
        val dir = requireNotNull(first.dir)
        val explicit = workspaces.resolve(dir.absolutePath, root, now)
        workspaces.finish(first, false, emptyList())
        assertTrue(dir.isDirectory)
        workspaces.finish(explicit, false, emptyList())
        assertTrue(dir.isDirectory)
    }

    @Test
    fun pruneAndFailureNeverFollowReplacedDirectorySymlinks() {
        val root = temp.newFolder("Coda")
        val outcome = workspaces.prepare(root, now)
        val dir = requireNotNull(outcome.dir)
        val outside = File(root, "outside")
        assertTrue(dir.renameTo(outside))
        try {
            java.nio.file.Files
                .createSymbolicLink(dir.toPath(), outside.toPath())
        } catch (_: Exception) {
            return // 文件系统不支持符号链接。
        }
        workspaces.finish(outcome, false, emptyList())
        workspaces.prune(TempWorkspace.tmpRoot(root), emptyList(), keep = 0)
        assertTrue(dir.isDirectory)
        assertEquals(1, outside.list()!!.size)
    }

    @Test
    fun pruneToleratesMissingParent() {
        val root = temp.newFolder("Coda")
        workspaces.prune(TempWorkspace.tmpRoot(root), emptyList())
        assertFalse(TempWorkspace.tmpRoot(root).exists())
    }
}
