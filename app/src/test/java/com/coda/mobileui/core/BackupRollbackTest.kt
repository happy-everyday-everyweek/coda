package com.coda.mobileui.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 导入前回滚点（#1107）的回归测试。
 *
 * 验收要求：导入过程中途进程被杀，重启后数据仍是导入前的状态。这里用 Robolectric 的
 * 应用 Context 模拟「建点 → 导入改了偏好 → 进程被杀（没有 commit）→ 启动 recoverPending」，
 * 数据退回导入前、回滚点被消费且留下用户提示。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRollbackTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** 内置偏好名之一：导出/回滚列表固定包含它，不依赖 shared_prefs 目录里有文件。 */
    private val prefName = "zcode_ui_settings"

    @Before
    fun clean() {
        BackupRollback.discard(ctx)
        BackupRollback.takeNotice(ctx)?.let { BackupRollback.ackNotice(ctx) }
    }

    private fun setPref(
        name: String = prefName,
        key: String,
        value: String?,
    ) {
        val edit = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        edit.commit()
    }

    private fun staged(vararg entries: Pair<String, String>): DataBackup.StagedPackage {
        val file = File.createTempFile("backup-import-", ".zip", ctx.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, contents) in entries.toList() + ("manifest.json" to """{"app":"coda","schema":3}""")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
        }
        return DataBackup.StagedPackage(file)
    }

    @Test
    fun `中途退出后仅清理本次导入新建的文件并恢复原有文件`() {
        val original = File(ctx.filesDir, "existing.txt").apply { writeText("before") }
        val created =
            listOf(
                File(ctx.filesDir, "nested/new.txt"),
                File(ctx.filesDir, "linux/rootfs/new.txt"),
                File(ctx.filesDir.parentFile, "databases/new.db"),
                File(ctx.noBackupFilesDir, "new.txt"),
            )
        staged(
            "files/existing.txt" to "after",
            "files/nested/new.txt" to "new",
            "files/linux/rootfs/new.txt" to "new",
            "databases/new.db" to "new",
            "no-backup/new.txt" to "new",
            "prefs/new_pref.json" to """{"k":{"t":"s","v":"new"}}""",
            // 末尾的偏好内容无法解析，模拟写了一半就退出；不执行即时回滚或 commit。
            "prefs/broken.json" to "{",
            "files/not-reached.txt" to "unread",
        ).use { staged ->
            assertNull(DataBackup.validateStaged(ctx, staged))
            val point = BackupRollback.create(ctx, DataBackup.categoriesInStaged(staged))
            assertTrue(point is BackupRollback.Outcome.Created)
            assertTrue(runCatching { DataBackup.importStaged(ctx, staged) }.isFailure)
        }
        assertEquals("after", original.readText())
        assertTrue(created.all { it.isFile })
        // 同分类但不是本次导入写的文件不能被误删，哪怕条目在包中。
        val unrelated = File(ctx.filesDir, "not-reached.txt").apply { writeText("keep") }
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("before", original.readText())
        created.forEach { assertFalse("应清理 $it", it.exists()) }
        assertFalse("应清理本次导入新建的偏好", ctx.getSharedPreferences("new_pref", Context.MODE_PRIVATE).contains("k"))
        assertEquals("keep", unrelated.readText())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `即时回滚也会清理新建的偏好与提示词`() {
        staged(
            "prefs/new_pref.json" to """{"k":{"t":"s","v":"new"}}""",
            BackupCategory.ENTRY_GLOBAL_PROMPT to "new prompt",
        ).use { staged ->
            val point = BackupRollback.create(ctx, DataBackup.categoriesInStaged(staged))
            assertTrue(point is BackupRollback.Outcome.Created)
            DataBackup.importStaged(ctx, staged)
        }
        assertTrue(ctx.getSharedPreferences("new_pref", Context.MODE_PRIVATE).contains("k"))
        assertTrue(AgentPrompt.globalFile(ctx).isFile)
        BackupRollback.restore(ctx).getOrThrow()
        assertFalse(ctx.getSharedPreferences("new_pref", Context.MODE_PRIVATE).contains("k"))
        assertFalse(AgentPrompt.globalFile(ctx).exists())
    }

    @Test
    fun `空间不足时跳过建点且导入仍可继续`() {
        staged("files/new.txt" to "new").use { staged ->
            val point =
                BackupRollback.create(
                    ctx,
                    DataBackup.categoriesInStaged(staged),
                    importBytes = ctx.noBackupFilesDir.usableSpace + 1024L * 1024 * 1024,
                )
            assertTrue(point is BackupRollback.Outcome.Skipped)
            assertEquals(BackupRollback.SkipCause.OTHER, (point as BackupRollback.Outcome.Skipped).cause)
            assertTrue(point.reason.contains("可用空间"))
            assertTrue(point.reason.contains("无法自动回滚"))
            assertFalse(BackupRollback.isPendingRetryable(ctx))
            assertEquals(1, DataBackup.importStaged(ctx, staged))
        }
        assertFalse(BackupRollback.recoverPending(ctx))
        assertEquals("new", File(ctx.filesDir, "new.txt").readText())
    }

    @Test
    fun `导入中断后启动恢复把被覆盖的偏好设置退回导入前`() {
        setPref(key = "k", value = "v1")
        val outcome = BackupRollback.create(ctx, setOf(BackupCategory.PREFS))
        assertTrue("应建成回滚点，实际：$outcome", outcome is BackupRollback.Outcome.Created)
        assertTrue(BackupRollback.isPendingRetryable(ctx))

        // 模拟导入写入了新值并新建了键，随后进程被杀——没有 commit 标记。
        setPref(key = "k", value = "v2")
        setPref(key = "extra", value = "x")

        assertTrue(BackupRollback.recoverPending(ctx))
        val restored = ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        assertEquals("v1", restored.getString("k", null))
        assertNull("导入新建的键不在回滚点里，恢复后应消失", restored.getString("extra", null))
        assertFalse("回滚点已被消费", BackupRollback.isPendingRetryable(ctx))
        val notice = BackupRollback.takeNotice(ctx)
        assertNotNull("恢复后应留下用户提示", notice)
        assertTrue(notice!!.contains("自动恢复"))
    }

    @Test
    fun `已完成导入的 commit 标记让恢复只丢点不回滚`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        setPref(key = "k", value = "v2")
        // 导入写完：先落完成标记；进程在 discard 之前被杀。
        assertTrue(BackupRollback.commit(ctx))

        assertFalse("已完成标记存在时不应回滚", BackupRollback.recoverPending(ctx))
        assertEquals("v2", ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE).getString("k", null))
        assertFalse("回滚点应被丢弃", BackupRollback.isPendingRetryable(ctx))
        assertNull("丢弃已完成导入的点不应提示回滚", BackupRollback.takeNotice(ctx))
    }

    @Test
    fun `可重试的未消费回滚点会挡住再次建点`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)

        val second = BackupRollback.create(ctx, setOf(BackupCategory.PREFS))
        assertTrue("旧点未消费时不能覆盖它：$second", second is BackupRollback.Outcome.Skipped)
        assertEquals(BackupRollback.SkipCause.PENDING_POINT, (second as BackupRollback.Outcome.Skipped).cause)
    }

    @Test
    fun `元信息不可读的残局保留文件但不自动恢复`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        // 模拟写到一半：包还在、元信息没了。
        val meta = File(File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME), "rollback-point.json")
        assertTrue(meta.isFile)
        assertTrue(meta.delete())

        assertFalse(BackupRollback.recoverPending(ctx))
        val notice = BackupRollback.takeNotice(ctx)
        assertNotNull(notice)
        assertTrue(notice!!.contains("回滚点信息不完整"))
        // 另一次导入不会被残局永久挡住：create 会先清掉不可用的残局再建新点。
        val again = BackupRollback.create(ctx, setOf(BackupCategory.PREFS))
        assertTrue("残局不应永久挡住建点：$again", again is BackupRollback.Outcome.Created)
    }

    @Test
    fun `没有回滚点时 restore 失败而不是静默`() {
        assertTrue(BackupRollback.restore(ctx).isFailure)
    }

    @Test
    fun `建回滚点的进度回调单调递增并收尾到 100`() {
        setPref(key = "k", value = "v1")
        val progress = mutableListOf<DataBackup.Progress>()
        val outcome = BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) { p -> progress.add(p) }
        assertTrue("应建成回滚点，实际：$outcome", outcome is BackupRollback.Outcome.Created)
        assertTrue("应收到进度回调", progress.isNotEmpty())
        // 总量已知：否则界面只能显示不确定态，用户看不到「还剩多少」。
        assertTrue("每次回调都应带总量", progress.all { it.hasTotal })
        val fractions = progress.map { it.fraction }
        assertEquals("进度不应倒退", fractions.sorted(), fractions)
        val last = progress.last()
        assertEquals("收尾时条目数应到分母", last.entriesTotal, last.entriesDone)
        assertEquals("收尾应到 100%", 1f, last.fraction, 0f)
    }

    @Test
    fun `回滚（导入路径）的进度回调收尾到 100`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        setPref(key = "k", value = "v2")
        val progress = mutableListOf<DataBackup.Progress>()
        val result = BackupRollback.restore(ctx) { p -> progress.add(p) }
        assertTrue("回滚应成功：${result.exceptionOrNull()?.message}", result.isSuccess)
        assertTrue("应收到进度回调", progress.isNotEmpty())
        assertTrue("每次回调都应带总量", progress.all { it.hasTotal })
        val fractions = progress.map { it.fraction }
        assertEquals("进度不应倒退", fractions.sorted(), fractions)
        val last = progress.last()
        assertEquals("收尾时条目数应到分母", last.entriesTotal, last.entriesDone)
        assertEquals("收尾应到 100%", 1f, last.fraction, 0f)
    }
}
