package com.coda.mobileui.workspace

import android.os.Looper
import com.coda.mobileui.core.Workspaces
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkspaceRestoreStateTest {
    @get:Rule
    val folder = TemporaryFolder()

    // 只挂接 Activity，不启动整个工作台的后台恢复，也不让占位页替我们初始化这些标签。
    private fun host(): WorkspaceActivity =
        Robolectric.buildActivity(WorkspaceActivity::class.java).get().also {
            ReflectionHelpers.setField(it, "root", folder.root)
        }

    @Test
    fun invalidSessionRootFinishesWithoutOpeningGlobalTabs() {
        for (path in listOf(folder.root.resolve("missing").absolutePath, folder.newFile().absolutePath, " ")) {
            val intent = WorkspaceActivity.intent(RuntimeEnvironment.getApplication(), path)
            val controller = Robolectric.buildActivity(WorkspaceActivity::class.java, intent).create()
            try {
                val host = controller.get()
                host.awaitWorkspaceStart()
                assertTrue(path, host.isFinishing)
                assertNull(host.activePage())
                assertEquals("工作区目录无效或无法访问，请重新选择", ShadowToast.getTextOfLatestToast())
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun noSessionRootLeavesTheGlobalWorkspaceAvailable() {
        val intent = WorkspaceActivity.intent(RuntimeEnvironment.getApplication(), null)
        assertFalse(intent.hasExtra(WorkspaceActivity.EXTRA_ROOT))
    }

    @Test
    fun copiedWorkspaceDoesNotReopenEditorsFromTheOriginalRoot() {
        val a = folder.newFolder("A")
        val b = folder.newFolder("B")
        val path = a.resolve("same.txt").apply { writeText("A") }.absolutePath
        b.resolve("same.txt").writeText("B")
        val tab = WorkspaceTab("editor", WorkspaceTabs.EDITOR, JSONObject().put("path", path))
        WorkspaceTabs.save(a, listOf(tab), tab.id)
        Workspaces.stateFile(a).copyTo(Workspaces.stateFile(b))
        assertEquals(tab.id, WorkspaceTabs.load(a).second)
        val (tabs, active) = WorkspaceTabs.load(b)
        assertTrue(tabs.isEmpty())
        assertNull(active)
    }

    @Test
    fun inactiveFileAndEditorTabsKeepTheirOriginalState() {
        val host = host()
        val dirs =
            JSONObject()
                .put("path", folder.newFolder("src").absolutePath)
                .put("rightPath", folder.newFolder("tests").absolutePath)
                .put("dualPane", false)
        val editor = JSONObject().put("path", "/workspace/src/Main.kt").put("markdown", true)
        // persist() 对同一对象跳过原地替换，之后再统一深拷贝给后台写盘。
        assertSame(dirs, FilesPage(host, dirs).saveState())
        assertSame(editor, EditorPage(host, editor).saveState())
    }

    @Test
    fun switchingAwayDuringReadPreservesPathUntilBindingThenAllowsDetach() {
        val host = host()
        val worker = ReflectionHelpers.getField<ExecutorService>(host, "worker")
        val file = folder.newFile("README.md").apply { writeText("hello") }
        val saved = JSONObject().put("path", file.absolutePath).put("markdown", true)
        val page = EditorPage(host, saved)
        try {
            page.onShown()
            page.onHidden()
            // 主线程还没有处理异步读取的回调。
            assertSame(saved, page.saveState())
        } finally {
            worker.shutdown()
        }
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        val bound = page.saveState()
        assertNotSame(saved, bound)
        assertEquals(file.absolutePath, bound.getString("path"))
        assertTrue(bound.getBoolean("markdown"))
        page.detachDeletedFile(file.absolutePath)
        val detached = page.saveState()
        assertTrue(detached.getBoolean("detached"))
        assertFalse(detached.has("path"))
    }
}
