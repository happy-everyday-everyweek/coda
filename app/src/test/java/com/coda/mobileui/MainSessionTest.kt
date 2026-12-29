package com.coda.mobileui

import android.net.Uri
import android.os.Looper
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.coda.mobileui.core.CoreRuntime
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.workspace.WorkspaceActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter

/** 不启动内核。捕获真实 NDJSON 请求，按测试指定的次序将响应交回 CoreRuntime。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainSessionTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val singleton = ZController::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previous: Any? = null
    private lateinit var host: MainActivity
    private val wire = ByteArrayOutputStream()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        previous = singleton.get(null)
        singleton.set(null, null)
        host = Robolectric.buildActivity(MainActivity::class.java).get()
        host.restoreComposer(null)
        CoreRuntime::class.java.getDeclaredField("writer").apply {
            isAccessible = true
            set(host.zc.runtime, OutputStreamWriter(wire))
        }
        open("A", "yolo")
    }

    @After
    fun tearDown() {
        singleton.set(null, previous)
    }

    private fun calls(method: String): List<JSONObject> =
        wire.toString("UTF-8").lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }
            .filter { it.getString("method") == method }.toList()

    private fun reply(method: String, body: JSONObject, error: Boolean = false) {
        val response = JSONObject().put("id", calls(method).last().get("id")).put(if (error) "error" else "result", body)
        CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply {
            isAccessible = true
            invoke(host.zc.runtime, response)
        }
        main.idle()
    }

    private fun snapshot(id: String, mode: String = "plan"): JSONObject =
        JSONObject().put("snapshot", JSONObject().put("session", JSONObject().put("sessionId", id).put("mode", mode)))

    private fun open(id: String, mode: String = "plan") {
        val session = ZSessionInfo(id, id, "idle", mode, 0, "/workspace/$id", null)
        host.zc.sessions.add(session)
        host.openSession(session)
        reply("session/subscribe", snapshot(id, mode))
        assertEquals(id, host.zc.currentSessionId)
    }

    private fun recreate() {
        // 换一个 Activity 和 ViewModel，保留进程单例 A；强制经过 Parcel 而非复用原草稿引用。
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(host.ui.composerDraft.save())
            parcel.setDataPosition(0)
            host = Robolectric.buildActivity(MainActivity::class.java).get()
            host.restoreComposer(requireNotNull(parcel.readBundle()))
        } finally {
            parcel.recycle()
        }
    }

    private fun workspaceRoot(): String? {
        host.openWorkspace()
        return shadowOf(host).nextStartedActivity.getStringExtra(WorkspaceActivity.EXTRA_ROOT)
    }

    private fun addFile() {
        host.ui.composerDraft.attachments += ComposerDraft.Attachment("id", "/file", "file.txt", "text/plain", 12)
    }

    @Test
    fun failedModeSwitchDoesNotSendUnderYoloAndReleasesTheSameDraftForRetry() {
        host.onInputChange("private")
        addFile()
        host.sendMessage("Chat")
        assertEquals("plan", calls("session/setMode").single().getJSONObject("params").getString("mode"))
        reply("session/setMode", JSONObject().put("message", "denied"), error = true)
        assertEquals("yolo", host.zc.mode)
        assertTrue(calls("session/send").isEmpty())
        assertTrue(host.ui.snack!!.text.contains("denied"))
        assertEquals("private", host.ui.input)
        assertEquals("id", host.ui.composerDraft.attachments.single().id)
        host.sendMessage("Chat")
        assertEquals(2, calls("session/setMode").size)
        reply("session/setMode", snapshot("A"))
        val sent = calls("session/send").single().getJSONObject("params")
        assertEquals("private", sent.getString("content"))
        assertEquals("/file", sent.getJSONArray("attachments").getJSONObject(0).getString("localPath"))
    }

    @Test
    fun contradictoryModeAckAndFailedColdSessionRetryBothBlockSending() {
        host.onInputChange("keep")
        host.sendMessage("Chat")
        reply("session/setMode", snapshot("A", "yolo"))
        assertTrue(calls("session/send").isEmpty())
        host.sendMessage("Chat")
        reply("session/setMode", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", JSONObject())
        assertEquals(3, calls("session/setMode").size)
        reply("session/setMode", JSONObject().put("message", "denied"), error = true)
        assertTrue(calls("session/send").isEmpty())
        assertEquals("keep", host.ui.input)
        assertTrue(host.ui.snack!!.text.contains("denied"))
    }

    @Test
    fun switchingToBWhileASendsNeverResendsATextFromB() {
        host.onInputChange("only A")
        addFile()
        host.sendMessage("Chat")
        reply("session/setMode", snapshot("A"))
        assertEquals("A", calls("session/send").single().getJSONObject("params").getString("sessionId"))
        open("B")
        assertEquals("", host.ui.input)
        assertTrue(host.ui.composerDraft.attachments.isEmpty())
        host.sendMessage("Chat")
        assertEquals(1, calls("session/setMode").size)
        host.onInputChange("only B")
        reply("session/send", JSONObject())
        assertEquals("only B", host.ui.input)
        assertEquals(1, calls("session/send").size)
    }

    @Test
    fun retainedComposerKeepsEditsAndInFlightOwnershipInsteadOfReplayingABundle() {
        val draft = host.ui.composerDraft
        host.onInputChange("sent")
        val saved = draft.save()
        val turn = requireNotNull(draft.beginSend(draft.text, null))
        host.onInputChange("typed after save")
        host.restoreComposer(saved)
        assertSame(draft, host.ui.composerDraft)
        assertEquals("typed after save", host.ui.input)
        assertTrue(draft.owns(turn))
        assertNull(draft.beginSend(draft.text, null))
    }

    @Test
    fun anExistingDraftIsNotReboundToTheSingletonOnRecreation() {
        host.onInputChange("for A")
        addFile()
        val saved = host.ui.composerDraft.save()
        open("B")
        host = Robolectric.buildActivity(MainActivity::class.java).get()
        host.restoreComposer(saved)
        assertEquals("A", host.ui.composerDraft.sessionId)
        assertEquals("B", host.zc.currentSessionId)
        host.sendMessage("Chat")
        assertTrue(calls("session/setMode").isEmpty())
        assertTrue(calls("session/send").isEmpty())
        assertEquals("for A", host.ui.input)
        assertEquals("id", host.ui.composerDraft.attachments.single().id)
    }

    @Test
    fun recreatedNewChatUsesSelectedWorkspaceAndSendsOnlyAfterBOpens() {
        val dir = File(host.filesDir, "chosen").apply { mkdirs() }
        host.newChat()
        assertNull(workspaceRoot())
        host.selectWorkspace(dir.absolutePath)
        host.onInputChange("first B")
        addFile()
        recreate()
        assertEquals("A", host.zc.currentSessionId)
        assertEquals("A", host.ui.composerDraft.origin)
        assertTrue(host.ui.composerDraft.pendingNewSession)
        assertEquals(dir.absolutePath, workspaceRoot())
        val draft = host.ui.composerDraft
        val create = sendNewChat()
        assertEquals(dir.absolutePath, create.getJSONObject("workspace").getString("workspacePath"))
        assertEquals("plan", create.getString("mode"))
        assertSame(draft, host.ui.composerDraft)
        assertEquals(dir.absolutePath, workspaceRoot())
        val sent = calls("session/send").single().getJSONObject("params")
        assertEquals("B", sent.getString("sessionId"))
        assertEquals("first B", sent.getString("content"))
        assertEquals("/file", sent.getJSONArray("attachments").getJSONObject(0).getString("localPath"))
        assertTrue(calls("session/list").isEmpty())
    }

    @Test
    fun temporaryWorkspaceIsTheIntentRootBeforeAnySessionListRefresh() {
        host.newChat()
        host.onInputChange("temporary")
        val root = sendNewChat().getJSONObject("workspace").getString("workspacePath")
        assertTrue(File(root).isDirectory)
        assertEquals(root, workspaceRoot())
        assertTrue(calls("session/list").isEmpty())
    }

    private fun sendNewChat(): JSONObject {
        host.sendMessage("Chat")
        rule.waitUntil(5_000) {
            main.idle()
            calls("session/create").isNotEmpty()
        }
        assertTrue(calls("session/setMode").isEmpty())
        reply("session/create", snapshot("B"))
        assertTrue(calls("session/send").isEmpty())
        reply("session/subscribe", snapshot("B"))
        assertEquals("B", host.ui.composerDraft.sessionId)
        assertFalse(host.ui.composerDraft.pendingNewSession)
        return calls("session/create").single().getJSONObject("params")
    }

    @Test
    fun recreationWhilePickingRestoresOwnerAndPreviouslyImportedHandles() {
        host.newChat()
        host.selectWorkspace(host.filesDir.absolutePath)
        host.onInputChange("draft B")
        addFile()
        host.attachFiles()
        recreate()
        val draft = host.ui.composerDraft
        assertTrue(draft.awaitingPicker)
        assertEquals("draft B", host.ui.input)
        assertEquals(host.filesDir.absolutePath, draft.workspace)
        assertEquals("id", draft.attachments.single().id)
        val picked = File(host.filesDir, "picked.txt").apply { writeText("picked") }
        host.onDocumentsPicked(listOf(Uri.fromFile(picked)))
        assertFalse(draft.awaitingPicker)
        rule.waitUntil(5_000) {
            main.idle()
            draft.attachments.size == 2
        }
        assertEquals("picked", File(draft.attachments.last().path).readText())
        assertNull(draft.sessionId)
        assertEquals("A", host.zc.currentSessionId)
    }
}
