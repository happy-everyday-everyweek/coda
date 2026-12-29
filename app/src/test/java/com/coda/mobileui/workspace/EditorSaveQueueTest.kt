package com.coda.mobileui.workspace

import com.coda.mobileui.workspace.EditorSavePolicy.WriteResult
import com.coda.mobileui.workspace.EditorSaveQueue.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EditorSaveQueueTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun visibleEditorRejectsSameTimeAndBackdatedExternalWritesEvenAfterConfirmation() {
        val file = temp.newFile().apply { writeText("base") }
        val loaded = EditorSavePolicy.version(file.readBytes())
        val mtime = file.lastModified()
        val local = "mine".toByteArray()
        // 始终在同一标签，无 onShown 或手动刷新。字节长度和修改时间也没变。
        file.writeText("edit")
        assertTrue(file.setLastModified(mtime))
        val first = EditorSavePolicy.writeChecked(file, local, loaded) as WriteResult.Conflict
        assertEquals("edit", file.readText())
        // 用户确认时，Agent 又写入了一版；第一次确认不能授权覆盖它。
        file.writeText("next")
        assertTrue(file.setLastModified(mtime - 5000L))
        val second = EditorSavePolicy.writeChecked(file, local, first.version) as WriteResult.Conflict
        assertEquals("next", file.readText())
        assertTrue(EditorSavePolicy.writeChecked(file, local, second.version) is WriteResult.Saved)
        assertEquals("mine", file.readText())
        assertEquals(1, temp.root.list()!!.size)
    }

    @Test
    fun changedAfterStagingStillConflictsBeforeRename() {
        val file = temp.newFile().apply { writeText("before") }
        val loaded = EditorSavePolicy.version(file.readBytes())
        val previous = EditorSavePolicy.modeOps
        try {
            EditorSavePolicy.modeOps =
                object : EditorSavePolicy.ModeOps by previous {
                    override fun apply(
                        path: String,
                        mode: Int,
                    ): Boolean {
                        file.writeText("agent")
                        return true
                    }
                }
            assertTrue(EditorSavePolicy.writeChecked(file, "mine".toByteArray(), loaded) is WriteResult.Conflict)
            assertEquals("agent", file.readText())
        } finally {
            EditorSavePolicy.modeOps = previous
        }
    }

    @Test
    fun saveAndCloseDoesNotCloseAnEditedRevision() {
        val started = mutableListOf<Request>()
        val queue = EditorSaveQueue(temp.newFile(), "base") { _, req -> started.add(req) }
        val close = mutableListOf<Boolean>()
        val first = Request(1, "a", byteArrayOf(97)) { close.add(it) }
        queue.enqueue(first)
        assertTrue(queue.busy)
        // 延迟完成期间用户又敲了一个字。
        queue.complete(started.single(), "written", currentRevision = 2)
        assertEquals(listOf(false), close)
        assertEquals("written", queue.version)
        assertFalse(queue.busy)
    }

    @Test
    fun doubleSaveStartsSecondWriteOnlyAfterFirstAndUsesPersistedBaseline() {
        val file = temp.newFile().apply { writeText("base") }
        val writes = ArrayDeque<() -> Unit>()
        val close = mutableListOf<Boolean>()
        val queue =
            EditorSaveQueue(file, EditorSavePolicy.version(file.readBytes())) { page, request ->
                val expected = page.version
                writes.addLast {
                    val result = EditorSavePolicy.writeChecked(file, request.bytes, expected) as WriteResult.Saved
                    page.complete(request, result.version, currentRevision = 2)
                }
            }
        queue.enqueue(Request(1, "first", "first".toByteArray()) { close.add(it) })
        queue.enqueue(Request(2, "last", "last".toByteArray()) { close.add(it) })
        // 手动交付 IO：若两笔同时进了线程池，取最后一笔就会先落盘新版。
        assertEquals(1, writes.size)
        writes.removeLast().invoke()
        assertEquals("first", file.readText())
        assertEquals(listOf(false), close)
        writes.removeLast().invoke()
        assertEquals("last", file.readText())
        assertEquals(listOf(false, true), close)
        assertFalse(queue.busy)
    }

    @Test
    fun lateCompletionCannotCloseOrOverwriteReopenedPage() {
        val file = temp.newFile().apply { writeText("base") }
        val loaded = EditorSavePolicy.version(file.readBytes())
        val old = EditorSaveQueue(file, loaded) { _, _ -> }
        val request = Request(1, "old", "old".toByteArray()) { error("stale close") }
        old.enqueue(request)
        old.close()
        val reopened = EditorSaveQueue(file, loaded) { _, _ -> }
        assertEquals(WriteResult.Failed, EditorSavePolicy.writeChecked(file, request.bytes, loaded) { !old.closed })
        old.complete(request, "old", currentRevision = 1)
        assertEquals(loaded, reopened.version)
        assertEquals("base", file.readText())
    }
}
