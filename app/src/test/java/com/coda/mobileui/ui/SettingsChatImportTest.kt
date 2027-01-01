package com.coda.mobileui.ui

import com.coda.mobileui.SettingsChatImports
import com.coda.mobileui.core.ImportCancelToken
import com.coda.mobileui.core.ImportSessionOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 真实包和 runner，只替换阻塞的内核调用及列表刷新。 */
class SettingsChatImportTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var closed = false
    private val imports = SettingsChatImports { closed }
    private var refreshes = 0

    private fun prepared(count: Int = 1) =
        folder.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                repeat(count) { index ->
                    val transcript =
                        """
                        {"type":"session_meta","payload":{"thread_name":"Example $index"}}
                        {"type":"response_item","payload":{"role":"user","content":[{"type":"text","text":"Hello"}]}}
                        """.trimIndent()
                    zip.putNextEntry(ZipEntry("rollout-$index.jsonl"))
                    zip.write(transcript.toByteArray())
                    zip.closeEntry()
                }
            }
        }

    private fun <T> async(block: () -> T): FutureTask<T> =
        FutureTask { block() }.also { task ->
            Thread(task).apply { isDaemon = true }.start()
        }

    @Test
    fun materializedArchiveCleanupDeletesOffMainThread() {
        val deleted = CountDownLatch(1)
        var deleteThread: Thread? = null
        val file =
            object : File(prepared().absolutePath) {
                override fun delete(): Boolean {
                    deleteThread = Thread.currentThread()
                    return super.delete().also { deleted.countDown() }
                }
            }
        SettingsChatImports.deleteAsync(file)
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
        assertFalse(file.exists())
        assertNotSame(Thread.currentThread(), deleteThread)
    }

    @Test
    fun cancelBeforeWorkerRegistrationDeletesPackageWithoutStarting() {
        val batch = checkNotNull(imports.begin())
        val file = prepared()
        batch.cancel()
        var called = false
        val report =
            batch.importPrepared(file, "codex", { _, _ -> called = true }) { _, _ ->
                called = true
                ImportSessionOutcome.CREATED
            }
        assertFalse(called)
        assertFalse(file.exists())
        assertNull(report)
        assertNull(batch.complete(report) { refreshes++ })
        assertEquals(0, refreshes)
        assertTrue(checkNotNull(imports.begin()).isActive())
    }

    @Test
    fun cancellingLastItemBeforeSubmissionInterruptsParsingAndStillGuardsCreate() {
        val batch = checkNotNull(imports.begin())
        val file = prepared()
        val parsed = CountDownLatch(1)
        var interrupted = false
        var calls = 0
        val result =
            async {
                batch.importPrepared(file, "codex", { _, _ ->
                    parsed.countDown()
                    try {
                        CountDownLatch(1).await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        // 模拟解析器吞掉中断；提交前还要独立检查 token。
                        interrupted = true
                    }
                }) { _, _ ->
                    calls++
                    ImportSessionOutcome.CREATED
                }
            }
        assertTrue(parsed.await(5, TimeUnit.SECONDS))
        batch.cancel()
        val report = result.get(5, TimeUnit.SECONDS)
        assertTrue(interrupted)
        assertEquals(0, calls)
        assertFalse(file.exists())
        assertNull(batch.complete(report) { refreshes++ })
        assertEquals(0, refreshes)
    }

    private fun closeDuringCreate(
        outcome: ImportSessionOutcome,
        destroy: Boolean = false,
    ) {
        val batch = checkNotNull(imports.begin())
        val file = prepared(2)
        val creating = CountDownLatch(1)
        var cancelledBeforeInterrupt = false
        var calls = 0
        val result =
            async {
                batch.importPrepared(file, "codex", { _, _ -> }) { _, token ->
                    calls++
                    creating.countDown()
                    try {
                        CountDownLatch(1).await(5, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        cancelledBeforeInterrupt = token.isCancelled
                    }
                    outcome
                }
            }
        assertTrue(creating.await(5, TimeUnit.SECONDS))
        if (destroy) {
            closed = true
            imports.destroy()
        } else {
            batch.cancel()
        }
        assertNull(imports.begin())
        val report = result.get(5, TimeUnit.SECONDS)
        assertTrue(cancelledBeforeInterrupt)
        assertEquals(1, calls)
        assertFalse(file.exists())
        assertFalse(batch.isActive())
        assertNull(batch.complete(report) { refreshes++ })
        assertEquals(!destroy, imports.begin() != null)
    }

    @Test
    fun cancellationWhilePendingNotSentIsSilent() {
        closeDuringCreate(ImportSessionOutcome.FAILED_NOT_SENT)
        assertEquals(0, refreshes)
    }

    @Test
    fun cancelledUncertainWriteOnlyReconcilesWithoutReopeningResults() {
        closeDuringCreate(ImportSessionOutcome.OUTCOME_UNKNOWN)
        assertEquals(1, refreshes)
    }

    @Test
    fun cancelledLateSuccessDoesNotReopenResults() {
        closeDuringCreate(ImportSessionOutcome.CREATED)
        assertEquals(0, refreshes)
    }

    @Test
    fun destroyCancelsPendingWriteAndRejectsLateSuccess() {
        closeDuringCreate(ImportSessionOutcome.CREATED, destroy = true)
        assertEquals(0, refreshes)
    }

    @Test
    fun failedNotSentSkipsOnceAndNextSessionUsesSameToken() {
        val batch = checkNotNull(imports.begin())
        assertNull(imports.begin())
        val file = prepared(2)
        val titles = mutableListOf<String>()
        val tokens = mutableListOf<ImportCancelToken>()
        val report =
            batch.importPrepared(file, "codex", { _, _ -> }) { history, token ->
                titles.add(history.getString("title"))
                tokens.add(token)
                if (titles.size == 1) ImportSessionOutcome.FAILED_NOT_SENT else ImportSessionOutcome.CREATED
            }
        assertEquals(listOf("Example 0", "Example 1"), titles)
        assertSame(tokens[0], tokens[1])
        assertTrue(tokens[0].isCancelled)
        assertEquals(1, checkNotNull(report).imported)
        assertEquals(1, report.skipped)
        assertEquals(report.summary(), batch.complete(report) { refreshes++ })
        assertEquals(1, refreshes)
        assertFalse(file.exists())

        val next = checkNotNull(imports.begin())
        batch.cancel()
        assertFalse(Thread.currentThread().isInterrupted)
        assertFalse(batch.isActive())
        assertNull(batch.complete(report) { refreshes++ })
        assertEquals(1, refreshes)
        assertTrue(next.isActive())
        assertNull(imports.begin())
        assertTrue(next.finish())
    }

    @Test
    fun unknownStopsBatchRefreshesAndWarnsWithoutCountingUnconfirmedWriteAsSkipped() {
        val batch = checkNotNull(imports.begin())
        val file = prepared(4)
        val titles = mutableListOf<String>()
        val report =
            batch.importPrepared(file, "codex", { _, _ -> }) { history, _ ->
                titles.add(history.getString("title"))
                when (titles.size) {
                    1 -> ImportSessionOutcome.CREATED
                    2 -> ImportSessionOutcome.FAILED_NOT_SENT
                    else -> ImportSessionOutcome.OUTCOME_UNKNOWN
                }
            }
        assertEquals(listOf("Example 0", "Example 1", "Example 2"), titles)
        val summary = checkNotNull(batch.complete(report) { refreshes++ })
        assertEquals(1, refreshes)
        assertTrue(summary.contains("Example 2"))
        assertTrue(summary.contains("结果未知"))
        assertTrue(summary.contains("核对会话列表"))
        assertTrue(summary.contains("已确认导入 1 个会话，跳过 1 个"))
        assertFalse(summary.contains("建会话失败"))
        assertFalse(file.exists())
        assertTrue(checkNotNull(imports.begin()).isActive())
    }

    @Test
    fun throwingCreateStopsBeforeAnotherAttemptAndCleansUp() {
        val batch = checkNotNull(imports.begin())
        val file = prepared(2)
        val tokens = mutableListOf<ImportCancelToken>()
        val report =
            batch.importPrepared(file, "codex", { _, _ -> }) { _, token ->
                tokens.add(token)
                error("no reply")
            }
        assertTrue(tokens.single().isCancelled)
        assertFalse(file.exists())
        assertTrue(checkNotNull(batch.complete(report) { refreshes++ }).contains("结果未知"))
        assertEquals(1, refreshes)
        assertTrue(checkNotNull(imports.begin()).isActive())
    }

    @Test
    fun finishingWhileParsingRejectsSubmissionAndResultBeforeDestroy() {
        val batch = checkNotNull(imports.begin())
        val file = prepared()
        var called = false
        val report =
            batch.importPrepared(file, "codex", { _, _ -> closed = true }) { _, _ ->
                called = true
                ImportSessionOutcome.CREATED
            }
        assertFalse(called)
        assertNull(batch.complete(report) { refreshes++ })
        assertEquals(0, refreshes)
        assertFalse(file.exists())
    }
}
