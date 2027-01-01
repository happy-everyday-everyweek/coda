package com.coda.mobileui.workspace

import android.app.ActivityManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.lifecycle.lifecycleScope
import com.coda.mobileui.core.BackupCategory
import com.coda.mobileui.core.BackupRollback
import com.coda.mobileui.core.BackupTransaction
import com.coda.mobileui.core.DataBackup
import com.coda.mobileui.core.Workspaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

private fun idleUntil(ready: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!ready()) {
        check(System.nanoTime() < deadline) { "工作台未交付启动结果" }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.yield()
    }
}

internal fun WorkspaceActivity.awaitWorkspaceStart() = idleUntil { isFinishing || activePage() != null }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkspaceRecoveryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var controller: ActivityController<WorkspaceActivity>
    private lateinit var worker: PausedExecutorService
    private lateinit var writes: PausedExecutorService
    private val host get() = controller.get()
    private val directory get() = File(host.noBackupFilesDir, "workspace-recovery")

    private fun launch(
        state: Bundle? = null,
        waitForRoot: Boolean = true,
        reader: ((String) -> Bundle)? = null,
    ) {
        val intent = WorkspaceActivity.intent(RuntimeEnvironment.getApplication(), folder.root.absolutePath)
        controller = Robolectric.buildActivity(WorkspaceActivity::class.java, intent)
        worker = PausedExecutorService()
        writes = PausedExecutorService()
        ReflectionHelpers.setField(host, "worker", worker)
        ReflectionHelpers.setField(host, "workspaceIo", writes)
        ReflectionHelpers.setField(host, "envState", 1)
        if (reader != null) host.readRecovery = reader
        controller.create(state).start().resume()
        if (waitForRoot) host.awaitWorkspaceStart()
    }

    @After
    fun destroy() {
        controller.pause().stop().destroy()
    }

    private fun deliver() {
        worker.runAll()
        shadowOf(Looper.getMainLooper()).idle()
        writes.runAll()
    }

    private fun save(): Bundle = Bundle().also { controller.saveInstanceState(it) }

    // 不使用 recreate()，也不传 lastNonConfigurationInstance：只有系统编组后的 Bundle 能到新 Activity。
    private fun restart(
        state: Bundle,
        deliverNow: Boolean = true,
        waitForRoot: Boolean = true,
        reader: ((String) -> Bundle)? = null,
        beforeDelivery: () -> Unit = {},
    ) {
        val parcel = Parcel.obtain()
        val restored =
            try {
                parcel.writeBundle(state)
                parcel.setDataPosition(0)
                checkNotNull(parcel.readBundle(javaClass.classLoader))
            } finally {
                parcel.recycle()
            }
        destroy()
        launch(restored, waitForRoot, reader)
        beforeDelivery()
        if (deliverNow) deliver()
    }

    /** 卡在真正的私有文件读取前，主线程仍可旋转、切根和结束。 */
    private fun restartWithSlowRead(
        saved: Bundle,
        release: CountDownLatch,
        read: (String) -> Bundle = WorkspaceRecovery(directory)::read,
    ): Job {
        val entered = CountDownLatch(1)
        var readingThread: Thread? = null
        restart(
            saved,
            deliverNow = false,
            waitForRoot = false,
            reader = { index ->
                readingThread = Thread.currentThread()
                entered.countDown()
                // 回归时不要在主线程等自己放行。
                if (readingThread !== Looper.getMainLooper().thread) check(release.await(30, TimeUnit.SECONDS))
                read(index)
            },
        )
        idleUntil { entered.count == 0L }
        assertNotSame(Looper.getMainLooper().thread, readingThread)
        assertNull(host.activePage())
        assertFalse(worker.runNext())
        return host.lifecycleScope.coroutineContext.job.children
            .single()
    }

    @Test
    fun coldMultiMiBSnapshotSurvivesTwoRotationsDuringReadWithoutAnEmptySaveOrDuplicateTabs() {
        launch()
        deliver()
        val body = "abcd".repeat(600_000)
        host.openReadOnlyEditor("large.txt", body)
        val buffers = ReflectionHelpers.getField<Map<String, String>>(host, "editorBuffers")
        val key = buffers.keys.single()
        draft("active.txt", 100)
        val saved = save()
        writes.runAll()
        val disk = Workspaces.stateFile(host.root)
        val before = disk.readText()
        val index = checkNotNull(saved.getString("workspace_recovery"))
        val release = CountDownLatch(1)
        val old = mutableListOf<Job>()
        try {
            var state = saved
            repeat(2) {
                old += restartWithSlowRead(state, release)
                state = save()
                assertEquals(index, state.getString("workspace_recovery"))
                assertEquals(saved.getString("workspace_active"), state.getString("workspace_active"))
                assertEquals(folder.root.absolutePath, state.getString(WorkspaceActivity.EXTRA_ROOT))
                assertNull(state.getBundle("workspace_snapshot"))
                controller.pause()
                writes.runAll()
                controller.resume()
                assertEquals(before, disk.readText())
                assertTrue(File(directory, "$index.json").isFile)
            }
            restart(state)
        } finally {
            release.countDown()
        }
        idleUntil { old.all { it.isCompleted } }
        assertTrue(old.all { it.isCancelled })
        assertEquals(body, host.editorBuffer(key))
        assertEquals("active.txt", host.activePage()?.title)
        val draft = Bundle().also { (host.activePage() as EditorPage).saveEditorDraft(it) }
        assertEquals("改".repeat(100), draft.getString("text"))
        assertEquals(3, ReflectionHelpers.getField<List<*>>(host, "tabs").size)
    }

    @Test
    fun rootSwitchDuringColdReadRejectsLateDraftsEvenWhenReturningToSameRoot() {
        launch()
        deliver()
        host.openReadOnlyEditor("old", "x".repeat(100_000))
        val release = CountDownLatch(1)
        val startup =
            try {
                restartWithSlowRead(save(), release).also {
                    host.switchRoot(folder.newFolder("B"))
                    host.switchRoot(folder.root)
                    host.openReadOnlyEditor("new", "keep")
                }
            } finally {
                release.countDown()
            }
        idleUntil { startup.isCompleted }
        deliver()
        assertEquals(folder.root, host.root)
        assertEquals("new", host.activePage()?.title)
        assertNull(save().getString("workspace_recovery"))
        assertEquals(listOf("keep"), ReflectionHelpers.getField<Map<String, String>>(host, "editorBuffers").values.toList())
    }

    @Test
    fun cancelledColdReadDoesNotWarnOrLoadOrdinaryTabs() {
        launch()
        deliver()
        host.openReadOnlyEditor("old", "x".repeat(100_000))
        ShadowToast.reset()
        val release = CountDownLatch(1)
        val startup =
            try {
                restartWithSlowRead(save(), release) { throw CancellationException("cancel") }
            } finally {
                release.countDown()
            }
        idleUntil { startup.isCompleted }
        assertTrue(startup.isCancelled)
        assertNull(ShadowToast.getTextOfLatestToast())
        assertNull(host.activePage())
        assertFalse(worker.runNext())
    }

    @Test
    fun finishDuringColdReadDoesNotAttachPagesOrFallBack() {
        launch()
        deliver()
        host.openReadOnlyEditor("old", "x".repeat(100_000))
        val release = CountDownLatch(1)
        val startup =
            try {
                restartWithSlowRead(save(), release).also { host.finish() }
            } finally {
                release.countDown()
            }
        idleUntil { startup.isCompleted }
        assertNull(host.activePage())
        assertFalse(worker.runNext())
    }

    private fun draft(
        name: String,
        length: Int,
    ): File {
        val file = folder.newFile(name).apply { writeText("a".repeat(length)) }
        host.openEditor(file.absolutePath, preview = false, prefetched = EditorContent("a".repeat(length), Charsets.UTF_8, false, "v1"))
        (host.activePage() as EditorPage).restoreEditorDraft(
            Bundle().apply {
                putString("text", "改".repeat(length))
                putString("original", "a".repeat(length))
                putString("charset", "GBK")
                putString("version", "v1")
                putString("conflict", "v2")
                putLong("revision", 29L)
                putInt("start", 2)
                putInt("end", 9)
            },
        )
        return file
    }

    @Test
    fun newProcessRecoversBackgroundAndDeletedDraftWithVersionsButNeverWritesBodiesToWorkspace() {
        launch()
        deliver()
        val first = draft("one.txt", 55_000)
        val deleted = draft("two.txt", 99)
        assertTrue(deleted.delete())
        host.onFilesDeleted(deleted.absolutePath)
        val state = save()
        assertNull(state.getBundle("workspace_snapshot"))
        assertNotNull(state.getString("workspace_recovery"))
        assertEquals(1, directory.listFiles()!!.size)
        writes.runAll()
        assertFalse(Workspaces.stateFile(host.root).readText().contains("改改"))
        restart(state)
        val current = host.activePage() as EditorPage
        assertEquals("two.txt", current.title)
        assertNull(current.subtitle())
        val removed = Bundle().also { current.saveEditorDraft(it) }
        assertEquals("改".repeat(99), removed.getString("text"))
        host.openEditor(first.absolutePath)
        val restored = Bundle().also { (host.activePage() as EditorPage).saveEditorDraft(it) }
        assertEquals("改".repeat(55_000), restored.getString("text"))
        assertEquals(first.readText(), restored.getString("original"))
        assertEquals(29L, restored.getLong("revision"))
        assertEquals("v1", restored.getString("version"))
        assertEquals("v2", restored.getString("conflict"))
        assertEquals("GBK", restored.getString("charset"))
        assertEquals(2, restored.getInt("start"))
        assertEquals(9, restored.getInt("end"))
    }

    @Test
    fun anotherWorkspaceWithoutSavedStateCannotPruneOrExportAnOlderLiveDraft() {
        launch()
        deliver()
        draft("first.txt", 55_000)
        val first = save()
        val snapshot = File(directory, "${first.getString("workspace_recovery")}.json")
        assertTrue(snapshot.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)))
        val task = ShadowAppTask.newInstance()
        shadowOf(task).setTaskInfo(ActivityManager.RecentTaskInfo().apply { taskId = host.taskId })
        shadowOf(checkNotNull(host.getSystemService(ActivityManager::class.java))).setAppTasks(listOf(task))

        // 第二个实例是全新入口，既没有第一个实例的 Bundle，也没有它的 ViewModel。
        val peer = Robolectric.buildActivity(WorkspaceActivity::class.java, WorkspaceActivity.intent(host, folder.newFolder().absolutePath))
        val io = PausedExecutorService()
        ReflectionHelpers.setField(peer.get(), "workspaceIo", io)
        ReflectionHelpers.setField(peer.get(), "worker", PausedExecutorService())
        ReflectionHelpers.setField(peer.get(), "envState", 1)
        peer.create().start().resume()
        peer.get().awaitWorkspaceStart()
        try {
            io.runAll()
            assertTrue(snapshot.isFile)
            peer.get().openReadOnlyEditor("second", "second-private-body".repeat(6_000))
            val second = Bundle().also { peer.saveInstanceState(it) }
            val other = File(directory, "${second.getString("workspace_recovery")}.json")
            assertTrue(other.isFile && other != snapshot)
            val allowed = File(host.noBackupFilesDir, "allowed").apply { writeText("public") }
            val archive = folder.newFile("peer.zip")
            DataBackup.export(peer.get(), Uri.fromFile(archive), setOf(BackupCategory.NO_BACKUP))
            ZipFile(archive).use { zip ->
                assertNotNull(zip.getEntry("no-backup/${allowed.name}"))
                for (entry in zip.entries()) {
                    assertFalse(entry.name.contains("workspace-recovery"))
                    val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                    assertFalse(text.contains("改改") || text.contains("second-private-body"))
                }
            }
            peer.get().closePage(checkNotNull(peer.get().activePage()))
            peer.saveInstanceState(Bundle())
            io.runAll()
            assertFalse(other.exists())
            assertTrue(snapshot.isFile)
            restart(first)
            val restored = Bundle().also { (host.activePage() as EditorPage).saveEditorDraft(it) }
            assertEquals("改".repeat(55_000), restored.getString("text"))
        } finally {
            peer.pause().stop().destroy()
        }
    }

    @Test
    fun pruneRequiresEvidenceOfTaskRemovalAndStillReadsTheOriginalSnapshotFormat() {
        launch()
        val recovery = WorkspaceRecovery(folder.root)
        val expired = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)
        val index = UUID.randomUUID().toString()
        val oldIndex = UUID.randomUUID().toString()
        val file = File(folder.root, "$index.json")
        recovery.write(index, Bundle().apply { putString("tabs", "[]") }, taskId = 28)
        assertTrue(file.setLastModified(expired))
        val legacy = File(folder.root, "$oldIndex.json")
        legacy.writeText("""{"version":1,"snapshot":{"tabs":"[]"}}""")
        assertTrue(legacy.setLastModified(expired))
        val temp = File.createTempFile("draft-", ".tmp", folder.root)
        assertTrue(temp.setLastModified(expired))
        recovery.prune(null) { error("task service unavailable") }
        assertFalse(temp.exists())
        assertTrue(file.exists())
        recovery.prune(null) { setOf(28, 33) }
        assertTrue(file.exists())
        recovery.prune(index) { setOf(33) }
        assertTrue(file.exists())
        recovery.prune(null) { setOf(33) }
        assertFalse(file.exists())
        assertEquals("[]", recovery.read(oldIndex).getString("tabs"))
    }

    @Test
    fun draftRestorationDoesNotWaitForLinuxAndQueuedEnvironmentWorkSeesTheRollback() {
        launch()
        deliver()
        draft("pending.txt", 55_000)
        val saved = save()
        assertTrue(
            host.env.install({}, {
                val shell = File(host.env.rootfs, "bin/sh")
                shell.parentFile!!.mkdirs()
                shell.writeText("shell")
            }) { true },
        )
        val sentinel = File(host.noBackupFilesDir, "sentinel").apply { writeText("original") }
        assertTrue(BackupRollback.create(host, setOf(BackupCategory.NO_BACKUP)) is BackupRollback.Outcome.Created)
        sentinel.writeText("partial")
        val lockHeld = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val blocker =
                pool.submit {
                    BackupTransaction.withActiveProcess {
                        lockHeld.countDown()
                        check(release.await(30, TimeUnit.SECONDS))
                    }
                }
            assertTrue(lockHeld.await(30, TimeUnit.SECONDS))
            restart(saved, deliverNow = false, waitForRoot = false)
            val startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!BackupTransaction.gate.hasQueuedThreads() && System.nanoTime() < startupDeadline) Thread.yield()
            assertTrue(BackupTransaction.gate.hasQueuedThreads())
            assertNull(host.activePage())
            assertFalse(worker.runNext())
            assertEquals("partial", sentinel.readText())
            release.countDown()
            blocker.get(30, TimeUnit.SECONDS)
            host.awaitWorkspaceStart()
            assertEquals("original", sentinel.readText())
            val restored = Bundle().also { (host.activePage() as EditorPage).saveEditorDraft(it) }
            assertEquals("改".repeat(55_000), restored.getString("text"))
            ReflectionHelpers.setField(host, "envState", 0)
            var seen: String? = null
            host.ensureEnv { ready ->
                assertTrue(ready)
                host.background({
                    check(BackupTransaction.gate.isHeldByCurrentThread)
                    sentinel.readText()
                }, { seen = it })
            }
            // 首次检查通过后排队的安装仍必须重取门，覆盖另一轮被打断的导入。
            val install =
                BackupTransaction.withActiveProcess {
                    assertTrue(BackupRollback.create(host, setOf(BackupCategory.NO_BACKUP)) is BackupRollback.Outcome.Created)
                    sentinel.writeText("partial")
                    val queued = pool.submit { worker.runAll() }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                    while (!BackupTransaction.gate.hasQueuedThreads() && !queued.isDone && System.nanoTime() < deadline) Thread.yield()
                    assertTrue(BackupTransaction.gate.hasQueuedThreads())
                    assertEquals("partial", sentinel.readText())
                    queued
                }
            install.get(30, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            deliver()
            assertEquals("original", seen)
            assertFalse(BackupRollback.isPendingRetryable(host))
            assertTrue(BackupTransaction.tryRun { })
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun exactly96000CharactersStayInlineButOneMoreSpillsAndNextSmallSnapshotCleansUp() {
        launch()
        deliver()
        host.openReadOnlyEditor("ro", "buffer")
        val metadata = save().getBundle("workspace_snapshot")!!.getString("tabs")!!
        val buffers = ReflectionHelpers.getField<MutableMap<String, String>>(host, "editorBuffers")
        val key = buffers.keys.single()
        buffers[key] = "a".repeat(96_000 - metadata.length)
        assertNotNull(save().getBundle("workspace_snapshot"))
        buffers[key] = buffers.getValue(key) + "b"
        val large = save()
        assertNull(large.getBundle("workspace_snapshot"))
        assertNotNull(large.getString("workspace_recovery"))
        val expected = buffers[key]
        restart(large)
        assertEquals(expected, host.editorBuffer(key))
        host.closePage(checkNotNull(host.activePage()))
        assertNotNull(save().getBundle("workspace_snapshot"))
        deliver()
        assertTrue(directory.listFiles().isNullOrEmpty())
    }

    @Test
    fun twoIndividuallySmallDraftsSpillTogetherAndReplaceThePreviousGeneration() {
        launch()
        deliver()
        val first = draft("one.txt", 28_000)
        assertNotNull(save().getBundle("workspace_snapshot"))
        draft("two.txt", 28_000)
        val earlier = save()
        val latest = save()
        val index = checkNotNull(latest.getString("workspace_recovery"))
        assertFalse(index == earlier.getString("workspace_recovery"))
        assertNull(latest.getBundle("workspace_snapshot"))
        writes.runAll()
        assertEquals("$index.json", directory.listFiles()!!.single().name)
        restart(latest)
        for (name in listOf("two.txt", "one.txt")) {
            if (name == first.name) host.openEditor(first.absolutePath)
            val page = host.activePage() as EditorPage
            assertEquals(name, page.title)
            val restored = Bundle().also { page.saveEditorDraft(it) }
            assertEquals("改".repeat(28_000), restored.getString("text"))
        }
    }

    @Test
    fun failedPrivateWriteAndMissingIndexAreVisibleAndNeverFallBackToLargeBinderPayload() {
        launch()
        deliver()
        host.openReadOnlyEditor("ro", "b".repeat(100_000))
        directory.delete()
        assertTrue(directory.createNewFile())
        val state = save()
        assertNull(state.getBundle("workspace_snapshot"))
        assertTrue(ShadowToast.getTextOfLatestToast().orEmpty().contains("草稿"))
        ShadowToast.reset()
        restart(state)
        assertTrue(ShadowToast.getTextOfLatestToast().orEmpty().contains("草稿"))
    }

    private fun seed(
        root: File,
        id: String,
    ) {
        val overview = WorkspaceTab("$id-home", WorkspaceTabs.OVERVIEW, JSONObject())
        val old = WorkspaceTab(id, WorkspaceTabs.FILES, JSONObject().put("path", root.absolutePath))
        WorkspaceTabs.save(root, listOf(overview, old), old.id)
    }

    @Test
    fun delayedLoadMergesOnlySurvivingAdditionsAndKeepsTheLiveActivePage() {
        seed(folder.root, "old")
        launch()
        host.openReadOnlyEditor("closed", "discard")
        host.closePage(checkNotNull(host.activePage()))
        host.openReadOnlyEditor("new", "keep")
        val live = host.activePage()
        deliver()
        assertSame(live, host.activePage())
        val (tabs, active) = WorkspaceTabs.load(host.root)
        assertEquals(listOf("old-home", "old"), tabs.take(2).map { it.id })
        assertEquals(listOf("new"), tabs.drop(2).map { it.state.optString("name") })
        assertEquals(tabs.last().id, active)
        host.closePage(checkNotNull(live))
        assertEquals(WorkspaceTabs.FILES, host.activePage()?.kind)
    }

    @Test
    fun staleRootCannotReleaseTheNextGateAndProcessRestartBeforeDeliveryStillMerges() {
        val next = folder.newFolder("B")
        seed(folder.root, "old-A")
        seed(next, "old-B")
        launch()
        host.switchRoot(next)
        host.openReadOnlyEditor("new-B", "keep")
        assertTrue(worker.runNext())
        shadowOf(Looper.getMainLooper()).idle()
        writes.runAll()
        assertEquals("old-B", WorkspaceTabs.load(next).second)
        restart(save())
        assertEquals(next, host.root)
        assertEquals("new-B", host.activePage()?.title)
        val (tabs, active) = WorkspaceTabs.load(next)
        assertEquals(listOf("old-B-home", "old-B"), tabs.take(2).map { it.id })
        assertEquals(3, tabs.size)
        assertEquals(tabs.last().id, active)
        assertEquals("old-A", WorkspaceTabs.load(folder.root).second)
    }

    @Test
    fun corruptedAtomicFileShowsAWarningAndFallsBackToOriginalMetadata() {
        seed(folder.root, "saved")
        launch()
        deliver()
        host.openReadOnlyEditor("large", "x".repeat(100_000))
        val saved = save()
        directory.listFiles()!!.single().writeText("truncated")
        ShadowToast.reset()
        restart(saved)
        assertTrue(ShadowToast.getTextOfLatestToast().orEmpty().contains("草稿"))
        assertEquals(WorkspaceTabs.FILES, host.activePage()?.kind)
    }

    @Test
    fun closingOnlyAdditionBeforeDelayedReadKeepsOldActiveAndEveryOldTab() {
        seed(folder.root, "saved")
        launch()
        host.openReadOnlyEditor("temporary", "closed")
        host.closePage(checkNotNull(host.activePage()))
        deliver()
        assertEquals(WorkspaceTabs.FILES, host.activePage()?.kind)
        assertEquals(listOf("saved-home", "saved"), WorkspaceTabs.load(host.root).first.map { it.id })
        assertEquals("saved", WorkspaceTabs.load(host.root).second)
    }

    @Test
    fun closingAPendingTabBeforeDeliveryDoesNotReviveItFromAPreviousInstancesLateWrite() {
        seed(folder.root, "saved")
        launch()
        host.openPage(WorkspaceTabs.GIT)
        val pending = save()
        deliver() // 上一代在系统取走 Bundle 后才将新增标签合并写盘。
        assertEquals(3, WorkspaceTabs.load(host.root).first.size)
        restart(pending) { host.closePage(checkNotNull(host.activePage())) }
        assertEquals(listOf("saved-home", "saved"), WorkspaceTabs.load(host.root).first.map { it.id })
    }

    @Test
    fun retryableRollbackFailureBlocksDirectRecreationBeforeAnyPageOrLinuxTask() {
        val ctx = RuntimeEnvironment.getApplication()
        val blocked = File(ctx.filesDir, "blocked").apply { writeText("before") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.USER_FILES)) is BackupRollback.Outcome.Created)
        assertTrue(blocked.delete() && blocked.mkdir())
        try {
            launch(Bundle().apply { putString(WorkspaceActivity.EXTRA_ROOT, folder.root.absolutePath) })
            assertTrue(host.isFinishing)
            assertNull(host.activePage())
            assertFalse(worker.runNext())
            assertTrue(BackupRollback.isPendingRetryable(ctx))
        } finally {
            blocked.delete()
            BackupRollback.discard(ctx)
        }
    }

    @Test
    fun previousInstanceCannotResurrectClosedTabByPausingLast() {
        seed(folder.root, "saved")
        launch()
        deliver()
        val older = controller
        val olderWrites = writes
        launch()
        try {
            deliver()
            host.closePage(checkNotNull(host.activePage()))
            deliver()
            older.pause()
            olderWrites.runAll()
            assertEquals(listOf("saved-home"), WorkspaceTabs.load(host.root).first.map { it.id })
        } finally {
            older.stop().destroy()
        }
    }

    @Test
    fun previousInstanceCannotOverwriteMergedCloseWhenItsIoCompletesLast() {
        seed(folder.root, "saved")
        launch()
        host.openPage(WorkspaceTabs.GIT)
        val pending = save()
        worker.runAll()
        shadowOf(Looper.getMainLooper()).idle()
        // 真实 shutdown 继续排空队列，PausedExecutorService.shutdown 却会丢弃队列。
        // 先保留此队列，等新实例补写完才放行旧写入。
        val delayedWrites = writes
        val draining =
            object : ExecutorService by delayedWrites {
                override fun shutdown() = Unit
            }
        ReflectionHelpers.setField(host, "workspaceIo", draining)
        try {
            restart(pending) { host.closePage(checkNotNull(host.activePage())) }
            delayedWrites.runAll()
        } finally {
            delayedWrites.shutdown()
        }
        assertEquals(listOf("saved-home", "saved"), WorkspaceTabs.load(host.root).first.map { it.id })
    }

    @Test
    fun pendingCloseSurvivesAnotherProcessRestartBeforeDiskDelivery() {
        seed(folder.root, "saved")
        launch()
        host.openPage(WorkspaceTabs.GIT)
        val pending = save()
        deliver()
        restart(pending, deliverNow = false)
        host.closePage(checkNotNull(host.activePage()))
        // 在这次回填之前被系统回收；下一代只能看到关闭记录和最初的磁盘快照。
        restart(save())
        assertEquals(listOf("saved-home", "saved"), WorkspaceTabs.load(host.root).first.map { it.id })
    }

    @Test
    fun pendingLargeProcessSnapshotDoesNotReplaceOldTabsOrDuplicateTheNewEditor() {
        seed(folder.root, "saved")
        launch()
        val file = draft("pending.txt", 55_000)
        val pending = save()
        // 老实例也可能恰好在保存实例状态后收到读盘回调并补写合并结果。
        deliver()
        restart(pending)
        val (tabs, active) = WorkspaceTabs.load(host.root)
        assertEquals(listOf("saved-home", "saved"), tabs.take(2).map { it.id })
        assertEquals(3, tabs.size)
        assertEquals(tabs.last().id, active)
        assertEquals(file.absolutePath, host.activePage()?.subtitle())
        val draft = Bundle().also { (host.activePage() as EditorPage).saveEditorDraft(it) }
        assertEquals("改".repeat(55_000), draft.getString("text"))
    }
}
