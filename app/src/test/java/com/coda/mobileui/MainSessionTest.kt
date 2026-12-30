package com.coda.mobileui

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.coda.mobileui.core.AutomationScheduler
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.CoreRuntime
import com.coda.mobileui.core.RpcFrame
import com.coda.mobileui.core.TempWorkspace
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.ui.CodaTheme
import com.coda.mobileui.ui.MainSendButton
import com.coda.mobileui.workspace.WorkspaceActivity
import org.json.JSONArray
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 不启动内核。捕获真实 NDJSON 请求，按测试指定的次序将响应交回 CoreRuntime。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainSessionTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val singleton = ZController::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private var previous: Any? = null
    private lateinit var activity: ActivityController<MainActivity>
    private val host get() = activity.get()
    private val wire = ByteArrayOutputStream()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before
    fun setUp() {
        previous = singleton.get(null)
        singleton.set(null, null)
        launch()
        open("A", "yolo")
    }

    private fun launch(saved: Bundle? = null) {
        activity = Robolectric.buildActivity(MainActivity::class.java)
        // 让 ensureStarted 等在启动中，不解包或起进程；其余 onCreate、监听和生命周期均走真实路径。
        CoreRuntime::class.java.getDeclaredField("starting").apply {
            isAccessible = true
            setBoolean(host.zc.runtime, true)
        }
        CoreRuntime::class.java.getDeclaredField("writer").apply {
            isAccessible = true
            set(host.zc.runtime, OutputStreamWriter(wire))
        }
        activity.create(saved).start()
        if (saved != null) activity.restoreInstanceState(saved)
    }

    @After
    fun tearDown() {
        activity.close()
        AutomationScheduler.stop()
        singleton.set(null, previous)
    }

    private fun calls(method: String): List<JSONObject> =
        wire.toString("UTF-8").lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }
            .filter { it.getString("method") == method }.toList()

    private fun params(method: String) = calls(method).last().getJSONObject("params")

    private fun reply(method: String, body: Any?, error: Boolean = false, id: Any = calls(method).last().get("id")) {
        receive(JSONObject().put("id", id).put(if (error) "error" else "result", body))
    }

    private fun receive(frame: JSONObject) {
        CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply {
            isAccessible = true
            invoke(host.zc.runtime, requireNotNull(RpcFrame.parse(frame.toString())))
        }
        main.idle()
    }

    // session-mapper.ts: create / setMode 返回快照本体；只有 subscribe 用 snapshot 包装。
    // v1 的 mode 是权限，不回显 planEnabled。省略和发送无关的模型、用量等字段。
    private fun snapshot(id: String, mode: String = "build", revision: Int = 1, root: String = "/workspace/$id"): JSONObject {
        val workspace = JSONObject().put("workspacePath", root).put("workspaceKey", root)
        return JSONObject()
            .put("protocol", JSONObject().put("name", "ZCode Protocol").put("version", 1))
            .put("session", JSONObject().put("sessionId", id).put("mode", mode).put("workspace", workspace).put("status", "idle"))
            .put("projection", JSONObject().put("sessionId", id).put("mode", mode))
            .put("runtime", JSONObject().put("stateRevision", revision))
            .put(
                "settings",
                JSONObject()
                    .put("mode", JSONObject().put("current", mode))
                    .put("permission", JSONObject().put("mode", mode)),
            )
            .put("messages", JSONArray())
    }

    private fun subscribe(id: String, mode: String = "build", root: String = "/workspace/$id") {
        val result = JSONObject().put("sessionId", id).put("eventSeq", 0).put("events", JSONArray())
        reply("session/subscribe", result.put("snapshot", snapshot(id, mode, root = root)))
    }

    private fun open(id: String, mode: String = "build") {
        val session = ZSessionInfo(id, id, "idle", mode, 0, "/workspace/$id", null)
        host.zc.sessions.add(session)
        host.openSession(session)
        subscribe(id, mode)
        assertEquals(id, host.zc.currentSessionId)
    }

    private fun refresh(vararg sessions: JSONObject) {
        host.zc.refreshSessions(null)
        assertFalse(params("session/list").has("workspace"))
        reply("session/list", JSONObject().put("sessions", JSONArray(sessions.map { it.getJSONObject("session") })))
    }

    private fun recreate(cold: Boolean = false) {
        val saved = Bundle()
        activity.saveInstanceState(saved)
        activity.close()
        if (cold) {
            singleton.set(null, null)
            wire.reset()
        }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved)
            parcel.setDataPosition(0)
            launch(requireNotNull(parcel.readBundle(javaClass.classLoader)))
        } finally {
            parcel.recycle()
        }
    }

    private fun confirmChat(id: String = "A", root: String = "/workspace/$id") {
        val build = params("session/setMode")
        assertEquals(id, build.getString("sessionId"))
        assertEquals("build", build.getString("mode"))
        reply("session/setMode", snapshot(id, revision = 2, root = root))
        assertTrue(calls("session/send").isEmpty())
        val plan = params("session/setMode")
        assertEquals(id, plan.getString("sessionId"))
        assertEquals("plan", plan.getString("mode"))
        assertEquals(2, plan.getInt("expectedRevision"))
        reply("session/setMode", snapshot(id, revision = 3, root = root))
        assertEquals("build", host.zc.mode)
        assertEquals(3, params("session/send").getInt("expectedRevision"))
    }

    private fun workspaceRoot(): String? {
        host.openWorkspace()
        return shadowOf(host).nextStartedActivity.getStringExtra(WorkspaceActivity.EXTRA_ROOT)
    }

    private fun addFile() {
        host.ui.composerDraft.attachments += ComposerDraft.Attachment("id", "/file", "file.txt", "text/plain", 12)
    }

    private fun selectModel(
        id: String,
        level: String,
    ) {
        host.zc.setModel("provider-$id", "model-$id", level)
        val request = params("session/setModel")
        assertEquals(id, request.getString("sessionId"))
        val result = snapshot(id)
        result.getJSONObject("settings").put("model", JSONObject().put("current", request.getJSONObject("model")))
        reply("session/setModel", result)
        assertEquals(Triple("provider-$id", "model-$id", level), host.zc.currentModel)
    }

    @Test
    fun backgroundSendLeavesModelSelectionToTargetEvenOnColdRetry() {
        open("B")
        selectModel("B", "low")
        open("A")
        selectModel("A", "high")

        host.zc.sendTo("B", "background")
        reply("session/send", JSONObject().put("message", "Session is not active: B"), error = true)
        assertEquals("B", params("session/resume").getString("sessionId"))
        reply("session/resume", snapshot("B"))
        reply("session/send", JSONObject().put("accepted", true))
        host.zc.sendTo("B", "next turn")

        val sends = calls("session/send").map { it.getJSONObject("params") }
        assertEquals(listOf("background", "background", "next turn"), sends.map { it.getString("content") })
        for (send in sends) {
            assertEquals("B", send.getString("sessionId"))
            assertFalse(send.has("modelSelection"))
        }
        assertEquals("A", host.zc.currentSessionId)
        assertEquals(Triple("provider-A", "model-A", "high"), host.zc.currentModel)
    }

    @Test
    fun foregroundSendKeepsExplicitSelectionAcrossColdRetryAndSessionSwitch() {
        selectModel("A", "high")
        host.zc.send("foreground")
        reply("session/send", JSONObject().put("message", "Session is not active: A"), error = true)
        open("B")
        selectModel("B", "low")
        reply("session/resume", snapshot("A"))

        val sends = calls("session/send")
        assertEquals(2, sends.size)
        for (call in sends) {
            val send = call.getJSONObject("params")
            assertEquals("A", send.getString("sessionId"))
            val model = send.getJSONObject("modelSelection")
            assertEquals("provider-A", model.getString("providerId"))
            assertEquals("model-A", model.getString("modelId"))
            assertEquals("high", model.getJSONObject("options").getString("reasoningLevel"))
        }
    }

    @Test
    fun failedOpenDuringSendGestureCannotStopTheRunningSession() {
        val started = JSONObject().put("sessionId", "A").put("type", "turn.started")
        receive(JSONObject().put("method", "session/event").put("params", started))
        host.openSession(ZSessionInfo("B", "B", "idle", "build", 0, "/workspace/B", null))
        host.onInputChange("only B")
        assertEquals("B", host.ui.composerDraft.sessionId)
        rule.setContent { CodaTheme { MainSendButton(host.ui, host::defaultSendModeIndex, host::sendMessage) } }
        val button = rule.onNodeWithContentDescription(rule.activity.getString(R.string.send))
        button.performTouchInput { down(center) }
        reply("session/subscribe", JSONObject().put("message", "denied"), error = true)
        assertTrue(host.zc.running)
        assertEquals("A", host.ui.composerDraft.sessionId)
        assertEquals("", host.ui.input)
        button.performTouchInput { up() }
        rule.waitForIdle()
        assertTrue(calls("session/stop").isEmpty())
        assertTrue(calls("session/send").isEmpty())

        // 新手势仍可正常停止 A。
        button.performTouchInput {
            down(center)
            up()
        }
        rule.waitForIdle()
        assertEquals("A", calls("session/stop").single().getJSONObject("params").getString("sessionId"))
    }

    @Test
    fun failedModeSwitchDoesNotSendUnderYoloAndReleasesTheSameDraftForRetry() {
        host.onInputChange("private")
        addFile()
        host.sendMessage("Chat")
        assertEquals("build", params("session/setMode").getString("mode"))
        reply("session/setMode", JSONObject().put("message", "denied"), error = true)
        assertEquals("yolo", host.zc.mode)
        assertTrue(calls("session/send").isEmpty())
        assertTrue(host.ui.snack!!.text.contains("denied"))
        assertEquals("private", host.ui.input)
        assertEquals("id", host.ui.composerDraft.attachments.single().id)
        host.sendMessage("Chat")
        assertEquals(2, calls("session/setMode").size)
        confirmChat()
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
        assertFalse(params("session/resume").has("workspace"))
        reply("session/resume", snapshot("A", "yolo"))
        assertEquals(3, calls("session/setMode").size)
        reply("session/setMode", JSONObject().put("message", "denied"), error = true)
        assertTrue(calls("session/send").isEmpty())
        assertEquals("keep", host.ui.input)
        assertTrue(host.ui.snack!!.text.contains("denied"))
    }

    @Test
    fun invalidModeFramesFailClosedAndReleaseDraftForRetry() {
        host.onInputChange("do not send")
        addFile()
        val draft = host.ui.composerDraft
        val invalid = listOf(
            false, true, JSONObject.NULL, null, JSONArray(), JSONObject(),
            JSONObject().put("snapshot", snapshot("A")),
            snapshot("B"), snapshot("A", "yolo"),
            snapshot("A").put("sessionId", "B"),
            snapshot("A").apply { getJSONObject("session").remove("sessionId") },
            snapshot("A").apply { getJSONObject("session").remove("mode") },
            snapshot("A").apply { getJSONObject("projection").put("sessionId", "B") },
            snapshot("A").apply { getJSONObject("settings").getJSONObject("permission").put("mode", "yolo") },
            snapshot("A").apply { getJSONObject("runtime").put("stateRevision", "1") },
        )
        invalid.forEachIndexed { index, result ->
            host.sendMessage("Build")
            assertEquals(index + 1, calls("session/setMode").size)
            reply("session/setMode", result)
            assertTrue("result: $result", calls("session/send").isEmpty())
            assertEquals("yolo", host.zc.mode)
            assertSame(draft, host.ui.composerDraft)
            assertEquals("do not send", host.ui.input)
            assertEquals("id", draft.attachments.single().id)
        }
        host.sendMessage("Build")
        reply("session/setMode", snapshot("A", revision = 2))
        assertEquals(1, calls("session/send").size)
    }

    @Test
    fun onlyAnExplicitYoloSelectionCanSendWithYoloPermission() {
        host.onInputChange("explicit")
        host.sendMessage("Yolo")
        assertEquals("build", params("session/setMode").getString("mode"))
        reply("session/setMode", snapshot("A", revision = 2))
        assertEquals("yolo", params("session/setMode").getString("mode"))
        assertTrue(calls("session/send").isEmpty())
        reply("session/setMode", snapshot("A", "yolo", revision = 3))
        assertEquals("yolo", host.zc.mode)
        assertEquals(3, params("session/send").getInt("expectedRevision"))
    }

    @Test
    fun planRequiresItsOwnFreshResponseAndNeverAcceptsYolo() {
        host.onInputChange("safe")
        for (invalid in listOf(false, snapshot("A", "yolo", 3), snapshot("B", revision = 3), snapshot("A", revision = 2))) {
            host.sendMessage("Chat")
            val firstId = calls("session/setMode").last().get("id")
            reply("session/setMode", snapshot("A", revision = 2))
            assertEquals("plan", params("session/setMode").getString("mode"))
            reply("session/setMode", snapshot("A", revision = 3), id = firstId)
            assertTrue(calls("session/send").isEmpty())
            reply("session/setMode", invalid)
            assertTrue(calls("session/send").isEmpty())
            assertEquals("safe", host.ui.input)
        }
        host.sendMessage("Chat")
        confirmChat()
        assertEquals(1, calls("session/send").size)
    }

    @Test
    fun modeNotificationCannotSubstituteForTheResponseOrSendAfterSwitching() {
        host.onInputChange("only A")
        host.sendMessage("Chat")
        val build = snapshot("A", revision = 2)
        val update = JSONObject()
            .put("type", "state.updated").put("scope", "session").put("reason", "mode_changed")
            .put("sessionId", "A").put("revision", 2).put("patch", build.getJSONObject("settings"))
            .put("workspace", build.getJSONObject("session").getJSONObject("workspace"))
        receive(JSONObject().put("method", "state.updated").put("params", update))
        assertEquals("build", host.zc.mode)
        assertEquals(1, calls("session/setMode").size)
        assertTrue(calls("session/send").isEmpty())
        reply("session/setMode", build)
        open("B")
        host.onInputChange("only B")
        reply("session/setMode", snapshot("A", revision = 3))
        assertEquals("only B", host.ui.input)
        assertEquals("B", host.zc.currentSessionId)
        assertTrue(calls("session/send").isEmpty())
    }

    @Test
    fun rotatingWithPlanInFlightRoutesFailureToNewActivityOnly() {
        host.onInputChange("keep me")
        addFile()
        val old = host
        val draft = old.ui.composerDraft
        host.sendMessage("Chat")
        reply("session/setMode", snapshot("A", revision = 2))
        activity.recreate()
        assertTrue(old.isDestroyed)
        assertSame(draft, host.ui.composerDraft)
        val oldSnack = old.ui.snack
        reply("session/setMode", JSONObject().put("message", "plan denied"), error = true)
        assertSame(oldSnack, old.ui.snack)
        assertTrue(host.ui.snack!!.text.contains("plan denied"))
        assertTrue(calls("session/send").isEmpty())
        assertEquals("keep me", host.ui.input)
        assertEquals("id", draft.attachments.single().id)
        host.sendMessage("Chat")
        confirmChat()
        assertEquals(1, calls("session/send").size)
    }

    @Test
    fun coldRestoreRotatedBeforeListArrivalSubscribesOnceAndSendsToSavedSession() {
        host.onInputChange("saved A")
        addFile()
        recreate(cold = true)
        val saved = host.ui.composerDraft
        assertNull(host.zc.currentSessionId)
        activity.recreate()
        assertSame(saved, host.ui.composerDraft)
        assertTrue(calls("session/subscribe").isEmpty())
        refresh(snapshot("A"))
        assertEquals("A", params("session/subscribe").getString("sessionId"))
        activity.recreate()
        refresh(snapshot("A"))
        assertEquals(1, calls("session/subscribe").size)
        subscribe("A")
        assertSame(saved, host.ui.composerDraft)
        host.sendMessage("Chat")
        confirmChat()
        assertEquals("A", params("session/send").getString("sessionId"))
        assertEquals("saved A", params("session/send").getString("content"))
        assertEquals("/file", params("session/send").getJSONArray("attachments").getJSONObject(0).getString("localPath"))
    }

    @Test
    fun switchingToBWhileASendsNeverResendsATextFromB() {
        host.onInputChange("only A")
        addFile()
        host.sendMessage("Chat")
        confirmChat()
        assertEquals("A", calls("session/send").single().getJSONObject("params").getString("sessionId"))
        open("B")
        assertEquals("", host.ui.input)
        assertTrue(host.ui.composerDraft.attachments.isEmpty())
        host.sendMessage("Chat")
        assertEquals(2, calls("session/setMode").size)
        host.onInputChange("only B")
        reply("session/send", JSONObject().put("accepted", true).put("sessionId", "A"))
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
        val saved = Bundle()
        activity.saveInstanceState(saved)
        open("B")
        activity.close()
        launch(saved)
        assertEquals("A", host.ui.composerDraft.sessionId)
        assertEquals("B", host.zc.currentSessionId)
        host.sendMessage("Chat")
        assertTrue(calls("session/setMode").isEmpty())
        assertTrue(calls("session/send").isEmpty())
        assertEquals("for A", host.ui.input)
        assertEquals("id", host.ui.composerDraft.attachments.single().id)
    }

    private fun showNewChat() {
        host.newChat()
        host.dismissSnack()
        activity.resume().visible()
        rule.waitForIdle()
    }

    private fun workspacePicker() = rule.onNodeWithContentDescription(host.getString(R.string.workspace_pick_title))

    private fun waitForSheetExit() {
        main.idleFor(Duration.ofMillis(Motion.STANDARD))
        rule.waitForIdle()
    }

    @Test
    fun newChatPicksRecentFromToolbarAndClearsToTemporaryBeforeFirstSend() {
        val dir = File(host.filesDir, "recent-project").apply { mkdirs() }
        host.zc.sessions.add(ZSessionInfo("other", "other", "idle", "build", 1, dir.absolutePath, null))
        showNewChat()
        rule.onNodeWithText(dir.name).assertDoesNotExist()
        rule.onNodeWithText(host.getString(R.string.workspace_create)).assertDoesNotExist()
        rule.onNodeWithText(host.getString(R.string.pick_other_directory)).assertDoesNotExist()
        rule.onNode(hasSetTextAction()).performTextInput("first message")
        workspacePicker().assertIsDisplayed().performClick()
        rule.onNodeWithText(host.getString(R.string.workspace_pick_title)).assertIsDisplayed()
        rule.onNodeWithText(host.getString(R.string.workspace_recent)).assertIsDisplayed()
        rule.onNodeWithText(dir.name).performClick()
        waitForSheetExit()
        assertEquals(dir.absolutePath, workspaceRoot())
        rule.onNodeWithText(dir.name).assertIsDisplayed()
        rule.onNodeWithContentDescription(host.getString(R.string.workspace_clear_named, dir.name)).performClick()
        rule.onNodeWithText(dir.name).assertDoesNotExist()
        assertNull(host.ui.composerWorkspace)
        assertEquals("first message", host.ui.input)
        assertTrue(host.ui.sendEnabled)
        val root = sendNewChat().getJSONObject("workspace").getString("workspacePath")
        assertEquals(TempWorkspace.tmpRoot(Workspaces.root(host)), File(root).parentFile)

        // 首条消息绑定后，同一位置恢复为工作台入口，不允许对已有会话清除选择。
        workspacePicker().assertDoesNotExist()
        rule.onNodeWithContentDescription(host.getString(R.string.workspace)).performClick()
        assertEquals(root, shadowOf(host).nextStartedActivity.getStringExtra(WorkspaceActivity.EXTRA_ROOT))
        host.selectWorkspace(null)
        assertEquals(root, host.ui.composerWorkspace)
    }

    @Test
    fun newChatCreatesWorkspaceInSheetAndKeepsTheMessage() {
        showNewChat()
        rule.onNode(hasSetTextAction()).performTextInput("draft")
        workspacePicker().performClick()
        rule.onNodeWithText(host.getString(R.string.workspace_create)).performClick()
        val field = rule.onNodeWithContentDescription(host.getString(R.string.workspace_name))
        field.assertIsFocused().performTextInput("..")
        rule.onNodeWithText(host.getString(R.string.workspace_create_action)).performClick()
        rule.onNodeWithText(host.getString(R.string.workspace_name_dot)).assertIsDisplayed()
        assertNull(host.ui.composerWorkspace)
        field.performTextReplacement("  new-project  ")
        field.performImeAction()
        waitForSheetExit()
        val created = File(Workspaces.root(host), "new-project")
        assertTrue(created.isDirectory)
        assertEquals(created.absolutePath, host.ui.composerWorkspace)
        rule.onNodeWithText(created.name).assertIsDisplayed()
        rule.onNode(hasSetTextAction()).assertIsFocused()
        assertEquals("draft", host.ui.input)
    }

    @Test
    fun newChatCanBrowseAndClearSelectionFromSamePicker() {
        showNewChat()
        val dir = File(Workspaces.root(host), "other-project").apply { mkdirs() }
        workspacePicker().performClick()
        rule.onNodeWithText(host.getString(R.string.pick_other_directory)).performClick()
        rule.onNodeWithText(host.getString(R.string.workspace_browse_title)).assertIsDisplayed()
        rule.waitUntil(5_000) { rule.onAllNodesWithText(dir.name).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(dir.name).performClick()
        rule.onNodeWithText("选择此目录").performClick()
        rule.waitUntil(5_000) {
            main.idle()
            host.ui.composerWorkspace == dir.absolutePath
        }
        waitForSheetExit()
        workspacePicker().performClick()
        rule.onNodeWithText(host.getString(R.string.workspace_current, dir.absolutePath)).assertIsDisplayed()
        rule.onNodeWithText(host.getString(R.string.workspace_clear)).performClick()
        waitForSheetExit()
        assertNull(host.ui.composerWorkspace)
        rule.onNodeWithText(dir.name).assertDoesNotExist()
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
        refresh(snapshot("A"))
        assertEquals(dir.absolutePath, workspaceRoot())
        activity.recreate()
        assertEquals(dir.absolutePath, workspaceRoot())
        open("C")
        assertEquals("/workspace/C", workspaceRoot())
    }

    @Test
    fun temporaryWorkspaceSurvivesMissingListEntryAndColdResume() {
        host.newChat()
        host.onInputChange("temporary")
        val root = sendNewChat().getJSONObject("workspace").getString("workspacePath")
        assertTrue(File(root).isDirectory)
        assertEquals(root, workspaceRoot())
        refresh()
        assertEquals(root, workspaceRoot())
        recreate(cold = true)
        assertEquals(root, workspaceRoot())
        refresh(snapshot("A"))
        assertEquals("B", params("session/subscribe").getString("sessionId"))
        reply("session/subscribe", JSONObject().put("code", -32004).put("message", "Session is not active: B"), error = true)
        assertFalse(params("session/resume").has("workspace"))
        assertEquals("B", params("session/resume").getString("sessionId"))
        reply("session/resume", snapshot("B", root = root))
        subscribe("B", root = root)
        assertEquals(root, workspaceRoot())
        assertEquals("B", host.zc.currentSessionId)
    }

    @Test
    fun rejectedWorkspacePreparationLeavesTheSameDraftRetryable() {
        host.newChat()
        host.onInputChange("retry")
        addFile()
        val draft = host.ui.composerDraft
        val release = CountDownLatch(1)
        val pool = Bg::class.java.getDeclaredField("pool").apply { isAccessible = true }.get(null) as ThreadPoolExecutor
        val ready = CountDownLatch(pool.maximumPoolSize)
        try {
            // 真实的有界队列拒绝，不关闭或替换进程共享的执行器。
            repeat(pool.maximumPoolSize) {
                assertTrue(Bg.tryRun {
                    ready.countDown()
                    release.await(10, TimeUnit.SECONDS)
                })
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            repeat(pool.queue.remainingCapacity()) { assertTrue(Bg.tryRun {}) }
            val rejectedBefore = Bg.overflowCount()
            host.sendMessage("Chat")
            assertTrue(Bg.overflowCount() > rejectedBefore)
            assertTrue(host.ui.snack!!.text.contains("队列繁忙"))
            assertTrue(calls("session/create").isEmpty())
            assertSame(draft, host.ui.composerDraft)
            assertEquals("retry", draft.text)
            assertEquals("id", draft.attachments.single().id)
        } finally {
            release.countDown()
        }
        rule.waitUntil(5_000) { pool.queue.isEmpty() }
        sendNewChat()
        assertEquals("retry", params("session/send").getString("content"))
    }

    private fun sendNewChat(): JSONObject {
        host.sendMessage("Chat")
        rule.waitUntil(5_000) {
            main.idle()
            calls("session/create").isNotEmpty()
        }
        assertTrue(calls("session/setMode").isEmpty())
        val root = params("session/create").getJSONObject("workspace").getString("workspacePath")
        reply("session/create", snapshot("B", root = root))
        assertTrue(calls("session/send").isEmpty())
        assertTrue(calls("session/setMode").isEmpty())
        subscribe("B", root = root)
        confirmChat("B", root)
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
