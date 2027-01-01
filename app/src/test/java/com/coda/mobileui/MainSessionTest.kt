package com.coda.mobileui

import android.Manifest
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.coda.mobileui.core.AutomationScheduler
import com.coda.mobileui.core.BackupCategory
import com.coda.mobileui.core.BackupRollback
import com.coda.mobileui.core.BackupTransaction
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.CoreRuntime
import com.coda.mobileui.core.RpcFrame
import com.coda.mobileui.core.SessionCache
import com.coda.mobileui.core.TempWorkspace
import com.coda.mobileui.core.Workspaces
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZMessage
import com.coda.mobileui.core.ZPart
import com.coda.mobileui.core.ZSessionInfo
import com.coda.mobileui.ui.CodaTheme
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.MainAttachChips
import com.coda.mobileui.ui.MainChatList
import com.coda.mobileui.ui.MainPage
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
import java.util.concurrent.ExecutorService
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
    private val settings = SettingsStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val cachedRoot = Workspaces::class.java.getDeclaredField("cachedRoot").apply { isAccessible = true }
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
        // 模拟已授权的用户，避免 onCreate 的权限请求混入待断言的导航 Intent。
        shadowOf(host).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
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
        // Robolectric 会复用单例；慢盘替身和本用例选择的目录不能泄漏给下一个 Application。
        settings.set(null, null)
        cachedRoot.set(null, null)
        AutomationScheduler.stop()
        singleton.set(null, previous)
    }

    private fun calls(method: String): List<JSONObject> {
        // NDJSON 由这一代的串行写线程投递，先用队尾哨兵确认此前的帧均已 flush。
        val queue =
            CoreRuntime::class.java
                .getDeclaredField("writeQueue")
                .apply { isAccessible = true }
                .get(host.zc.runtime) as? ThreadPoolExecutor
        queue?.submit {}?.get(5, TimeUnit.SECONDS)
        return wire
            .toString("UTF-8")
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { JSONObject(it) }
            .filter { it.getString("method") == method }
            .toList()
    }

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
            .put("runtime", JSONObject().put("stateRevision", revision).put("deliveryKind", "desktop-continuous").put("eventSeq", 0))
            .put(
                "settings",
                JSONObject()
                    .put("mode", JSONObject().put("current", mode))
                    .put("permission", JSONObject().put("mode", mode)),
            )
            .put("messages", JSONArray())
    }

    private fun subscribe(id: String, mode: String = "build", root: String = "/workspace/$id") {
        reply("session/read", snapshot(id, mode, root = root))
    }

    private fun open(id: String, mode: String = "build") {
        val session = ZSessionInfo(id, id, "idle", mode, 0, "/workspace/$id", null)
        host.zc.sessions.add(session)
        host.openSession(session)
        subscribe(id, mode)
        assertEquals(id, host.zc.currentSessionId)
    }

    private fun leaseEvent(
        type: String,
        seq: Int,
        id: String = "A",
        delta: String = "x",
        kind: String = "text_delta",
        messageId: String? = "answer",
    ) {
        val payload = JSONObject().put("kind", kind).put("delta", delta).put("assistantMessageId", messageId)
        if (type == "turn.failed") payload.put("error", JSONObject().put("message", "failed-$id"))
        val params =
            JSONObject()
                .put("sessionId", id)
                .put("seq", seq)
                .put("type", type)
                .put("payload", payload)
        receive(JSONObject().put("method", "session/event").put("params", params))
    }

    private fun answer(text: String) =
        JSONObject()
            .put("info", JSONObject().put("id", "answer").put("role", "assistant"))
            .put("parts", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun history(
        seq: Int,
        text: String,
        status: String = "idle",
    ) = snapshot("A").apply {
        getJSONObject("session").put("status", status)
        getJSONObject("runtime").put("eventSeq", seq)
        getJSONArray("messages").put(answer(text))
    }

    private fun select(id: String) = host.openSession(ZSessionInfo(id, id, "idle", "build", 0, "/workspace/$id", null))

    private fun awaitText(text: String) {
        rule.waitUntil(5_000) {
            main.idle()
            host.zc.messages
                .singleOrNull()
                ?.text() == text
        }
    }

    private fun failedSwitch(
        terminal: String,
        timeout: Boolean,
    ) {
        leaseEvent("turn.started", 1)
        select("B")
        val b = calls("session/read").last().get("id")
        leaseEvent("model.streaming", 2)
        leaseEvent(terminal, 3)
        if (timeout) main.idleFor(Duration.ofSeconds(31)) else reply("session/read", JSONObject().put("message", "denied"), error = true)
        assertEquals("A", host.ui.composerDraft.sessionId)
        assertEquals("A", params("session/read").getString("sessionId"))
        assertFalse(params("session/read").has("messageLimit"))
        reply("session/read", history(3, "complete"))
        awaitText("complete")
        reply("session/read", snapshot("B"), id = b)
        leaseEvent("turn.started", 1)
        leaseEvent("model.streaming", 2)
        assertNull(host.liveText["answer"])
        assertFalse(host.zc.running)
        if (terminal == "turn.failed") {
            assertTrue(
                host.ui.snack!!
                    .text
                    .contains("failed-A"),
            )
        }
    }

    @Test
    fun leaseRejectedSwitchRecoversCompletedTurn() = failedSwitch("turn.completed", timeout = false)

    @Test
    fun leaseTimedOutSwitchRecoversTurnError() = failedSwitch("turn.failed", timeout = true)

    @Test
    fun leaseSwitchRollbackCanReadAnAlreadyReclaimedSession() {
        leaseEvent("turn.started", 40)
        select("B")
        leaseEvent("turn.completed", 41)
        reply("session/read", JSONObject().put("message", "denied"), error = true)
        assertFalse(host.zc.running)
        reply("session/read", JSONObject().put("message", "not active"), error = true)
        assertEquals("A", params("session/resume").getString("sessionId"))
        reply("session/resume", snapshot("A"))
        assertEquals("desktop-continuous", params("session/read").getString("deliveryKind"))
        reply("session/read", history(0, "resident reset"))
        awaitText("resident reset")
        assertFalse(host.zc.running)
        leaseEvent("turn.started", 1)
        assertTrue(host.zc.running)
    }

    @Test
    fun leaseLateSettingsAndStaleReadCannotRestoreOldRunning() {
        leaseEvent("turn.started", 1)
        host.zc.setModel("p", "m", "high")
        leaseEvent("turn.completed", 2)
        reply("session/setModel", history(1, "not final", "running"))
        assertFalse(host.zc.running)
        reply("session/read", history(1, "not final", "running"))
        assertEquals(3, calls("session/read").size)
        assertTrue(calls("session/messages").isEmpty())
        reply("session/read", history(2, "final"))
        awaitText("final")
        assertFalse(host.zc.running)
    }

    @Test
    fun leaseSupersededFailureAndRecoveryCannotReachC() {
        leaseEvent("turn.started", 1)
        select("B")
        leaseEvent("turn.failed", 2)
        reply("session/read", JSONObject().put("message", "denied"), error = true)
        val recovery = calls("session/read").last().get("id")
        select("B")
        val secondB = calls("session/read").last().get("id")
        open("C")
        leaseEvent("turn.started", 1, "C")
        reply("session/read", history(2, "not-C"), id = recovery)
        reply("session/read", JSONObject().put("message", "denied again"), error = true, id = secondB)
        assertEquals("C", host.ui.composerDraft.sessionId)
        assertEquals("C", host.zc.currentSessionId)
        assertTrue(host.zc.running)
        assertTrue(host.zc.messages.isEmpty())
        assertFalse(
            host.ui.snack
                ?.text
                .orEmpty()
                .contains("denied again"),
        )
    }

    private fun cacheA() {
        val row = ZMessage("answer", "assistant").apply { parts += ZPart.Text("offline") }
        SessionCache.saveSessions(host, host.zc.sessionSnapshot())
        SessionCache.saveMessages(host, "A", listOf(row))
        val io =
            SessionCache::class.java
                .getDeclaredField("io")
                .apply { isAccessible = true }
                .get(null) as ExecutorService
        io.submit {}.get(5, TimeUnit.SECONDS)
        assertTrue(SessionCache.hasMessages(host, "A"))
        host.newChat()
        recreate(cold = true)
        rule.waitUntil(5_000) {
            main.idle()
            host.zc.cacheOnly && host.zc.sessions.any { it.id == "A" }
        }
    }

    @Test
    fun leaseCachedSelectionPromotesOnceAcrossRotationAndRequiresLiveOwner() {
        cacheA()
        select("A")
        awaitText("offline")
        activity.recreate()
        host.onInputChange("send when live")
        refresh(snapshot("A"))
        refresh(snapshot("A"))
        assertTrue(host.zc.cacheOnly)
        host.sendMessage("Build")
        assertTrue(calls("session/setMode").isEmpty())
        assertEquals(1, calls("session/read").size)
        reply("session/read", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("A"))
        activity.recreate()
        refresh(snapshot("A"))
        assertEquals(2, calls("session/read").size)
        subscribe("A")
        assertFalse(host.zc.cacheOnly)
        host.sendMessage("Build")
        assertEquals("A", params("session/setMode").getString("sessionId"))
        host.zc.readAttachment("zcode-artifact://photo") { _, _ -> }
        assertEquals("A", params("v4/attachment/read").getString("sessionId"))
        leaseEvent("model.streaming", 1)
        assertEquals("x", host.liveText["answer"].toString())
    }

    @Test
    fun leaseFailedPromotionStaysReadOnlyUntilExplicitRetry() {
        cacheA()
        select("A")
        awaitText("offline")
        refresh(snapshot("A"))
        assertEquals(1, calls("session/read").size)
        reply("session/read", JSONObject().put("message", "denied"), error = true)
        refresh(snapshot("A"))
        assertTrue(host.zc.cacheOnly)
        assertEquals(
            "offline",
            host.zc.messages
                .single()
                .text(),
        )
        host.zc.send("forbidden")
        host.zc.setModel("p", "m", "high")
        assertTrue(calls("session/send").isEmpty())
        assertTrue(calls("session/setModel").isEmpty())
        select("A")
        assertEquals(2, calls("session/read").size)
        subscribe("A")
        assertFalse(host.zc.cacheOnly)
    }

    @Test
    fun leaseListBeforeDiskReadInvalidatesLateCacheAndSwitchWins() {
        cacheA()
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        SessionCache.readIo.execute { release.await(10, TimeUnit.SECONDS) }
        try {
            select("A")
            SessionCache.readIo.execute { drained.countDown() }
            refresh(snapshot("A"))
            val a = calls("session/read").single().get("id")
            assertTrue(host.zc.cacheOnly)
            open("B")
            reply("session/read", snapshot("A"), id = a)
        } finally {
            release.countDown()
        }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        main.idle()
        assertFalse(host.zc.cacheOnly)
        assertEquals("B", host.zc.currentSessionId)
        assertEquals("B", host.ui.composerDraft.sessionId)
        assertTrue(host.zc.messages.isEmpty())
    }

    @Test
    fun leaseRejectedBeforeDiskCompletesCanStillShowAndRetrySelectedCache() {
        cacheA()
        val release = CountDownLatch(1)
        SessionCache.readIo.execute { release.await(10, TimeUnit.SECONDS) }
        try {
            select("A")
            refresh(snapshot("A"))
            reply("session/read", JSONObject().put("message", "denied"), error = true)
        } finally {
            release.countDown()
        }
        awaitText("offline")
        assertTrue(host.zc.cacheOnly)
        assertFalse(host.zc.hasLiveOwner)
        select("A")
        subscribe("A")
        assertTrue(host.zc.hasLiveOwner)
        assertTrue(host.zc.messages.isEmpty())
    }

    @Test
    fun leaseBlankDraftCancelsCachedIntentBeforeOnlineList() {
        cacheA()
        select("A")
        awaitText("offline")
        host.newChat()
        refresh(snapshot("A"))
        assertTrue(calls("session/read").isEmpty())
        assertTrue(host.ui.composerDraft.pendingNewSession)
        assertFalse(host.zc.cacheOnly)
    }

    @Test
    fun leaseModelResultCannotPromoteCacheOrStartAnotherResume() {
        cacheA()
        select("A")
        awaitText("offline")
        refresh(snapshot("A"))
        val liveRead = calls("session/read").single().get("id")
        host.zc.refreshModelOptions()
        assertEquals(1, params("session/read").getInt("messageLimit"))
        reply("session/read", JSONObject().put("message", "not active"), error = true)
        assertTrue(calls("session/resume").isEmpty())
        assertTrue(host.zc.cacheOnly)
        reply("session/read", JSONObject().put("message", "not active"), error = true, id = liveRead)
        assertEquals(1, calls("session/resume").size)
        host.newChat()
        reply("session/resume", snapshot("A"))
        refresh(snapshot("A"))
        assertEquals(2, calls("session/read").size)
        assertTrue(host.ui.composerDraft.pendingNewSession)
        assertFalse(host.zc.cacheOnly)
    }

    @Test
    fun leaseColdModeNeedsDeliveryBeforeRetryAndSlowTurnCompletes() {
        host.onInputChange("hello")
        host.sendMessage("Build")
        reply("session/setMode", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("A"))
        assertEquals(1, calls("session/setMode").size)
        assertEquals("desktop-continuous", params("session/read").getString("deliveryKind"))
        subscribe("A")
        assertEquals(2, calls("session/setMode").size)
        reply("session/setMode", snapshot("A"))
        reply("session/send", JSONObject().put("accepted", true))
        main.idleFor(Duration.ofMillis(600))
        reply("session/messages", JSONObject().put("messages", JSONArray()))
        leaseEvent("turn.started", 1)
        leaseEvent("model.streaming", 2, delta = "slow")
        assertEquals("slow", host.liveText["answer"].toString())
        leaseEvent("turn.completed", 3)
        reply("session/read", history(3, "slow answer"))
        awaitText("slow answer")
        assertFalse(host.zc.running)
        assertTrue(calls("session/subscribe").isEmpty())
    }

    @Test
    fun leaseColdResendResetsResidentSequenceAndRejectsWrongDelivery() {
        leaseEvent("model.streaming", 40)
        host.zc.send("retry me")
        reply("session/send", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("A"))
        assertEquals(1, calls("session/send").size)
        assertEquals("desktop-continuous", params("session/read").getString("deliveryKind"))
        subscribe("A")
        assertEquals(2, calls("session/send").size)
        reply("session/send", JSONObject().put("accepted", true))
        main.idleFor(Duration.ofSeconds(1))
        leaseEvent("turn.started", 1)
        leaseEvent("model.streaming", 2, delta = "partial")
        assertEquals("partial", host.liveText["answer"].toString())
        leaseEvent("turn.failed", 3)
        assertFalse(host.zc.running)
        assertTrue(
            host.ui.snack!!
                .text
                .contains("failed-A"),
        )
        reply("session/read", history(3, "partial answer"))
        awaitText("partial answer")
        host.zc.send("not delivered")
        reply("session/send", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("A"))
        val wrong = snapshot("A").apply { getJSONObject("runtime").put("deliveryKind", "web-remote-replayable") }
        reply("session/read", wrong)
        assertEquals(3, calls("session/send").size)
    }

    @Test
    fun leaseColdModeSwitchWhileReadingCannotRetryOrInstallOwner() {
        host.onInputChange("only A")
        host.sendMessage("Build")
        reply("session/setMode", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("A"))
        val cold = calls("session/read").last().get("id")
        open("B")
        reply("session/read", snapshot("A"), id = cold)
        leaseEvent("model.streaming", 1)
        assertNull(host.liveText["answer"])
        assertEquals(1, calls("session/setMode").size)
        assertTrue(calls("session/send").isEmpty())
        assertEquals("B", host.zc.currentSessionId)
    }

    @Test
    fun leaseColdResendCannotCrossSwitchOrAcceptMissingDelivery() {
        host.zc.send("first")
        reply("session/send", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("A"))
        val cold = calls("session/read").last().get("id")
        open("B")
        reply("session/read", snapshot("A"), id = cold)
        assertEquals(1, calls("session/send").size)
        host.zc.send("second")
        reply("session/send", JSONObject().put("message", "not active"), error = true)
        reply("session/resume", snapshot("B"))
        reply("session/read", snapshot("B").apply { getJSONObject("runtime").remove("deliveryKind") })
        assertEquals(2, calls("session/send").size)
        assertFalse(host.zc.hasLiveOwner)
        assertEquals("B", host.zc.currentSessionId)
    }

    /** 只阻塞历史解析，NDJSON 读线程和主线程仍可继续处理同一 owner 的事件。 */
    private fun duringHistory(events: () -> Unit) {
        select("A")
        val parsing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val messages =
            object : JSONArray() {
                override fun optJSONObject(index: Int): JSONObject? {
                    parsing.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return super.optJSONObject(index)
                }
            }.put(answer("initial"))
        val frame =
            JSONObject()
                .put("id", calls("session/read").last().get("id"))
                .put("result", history(10, "initial", "running").put("messages", messages))
        try {
            CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply {
                isAccessible = true
                invoke(host.zc.runtime, frame)
            }
            main.idle()
            assertTrue(parsing.await(5, TimeUnit.SECONDS))
            events()
        } finally {
            release.countDown()
        }
    }

    private fun overflow(terminal: String) {
        val reads = calls("session/read").size
        duringHistory {
            repeat(128) { leaseEvent("model.streaming", it + 11) }
            leaseEvent(terminal, 139)
            leaseEvent("turn.started", 11)
        }
        rule.waitUntil(5_000) {
            main.idle()
            calls("session/read").size >= reads + 2 || calls("session/messages").isNotEmpty()
        }
        assertEquals(reads + 2, calls("session/read").size)
        assertFalse(params("session/read").has("messageLimit"))
        assertTrue(calls("session/messages").isEmpty())
        reply("session/read", history(139, "final"))
        awaitText("final")
        assertFalse(host.zc.running)
        assertNull(host.liveText["answer"])
        if (terminal == "turn.failed") {
            assertTrue(
                host.ui.snack!!
                    .text
                    .contains("failed-A"),
            )
        }
        leaseEvent("turn.started", 11)
        leaseEvent(terminal, 139)
        assertFalse(host.zc.running)
        assertEquals(reads + 2, calls("session/read").size)
    }

    @Test
    fun leaseOverflowReconcilesStatusNotJustMessages() = overflow("turn.completed")

    @Test
    fun leaseOverflowKeepsFailureAndIgnoresOldStarted() = overflow("turn.failed")

    @Test
    fun leaseOverflowStartedCannotOverrideNewerIdleSnapshot() {
        duringHistory {
            repeat(128) { leaseEvent("model.streaming", it + 11) }
            leaseEvent("turn.started", 139)
        }
        rule.waitUntil(5_000) {
            main.idle()
            calls("session/read").size == 3
        }
        reply("session/read", history(140, "terminal"))
        awaitText("terminal")
        leaseEvent("turn.started", 139)
        assertFalse(host.zc.running)
        assertNull(host.liveText["answer"])
    }

    @Test
    fun leaseTerminalBeforeSendAckIsNotReopenedOrBroadcastTwice() {
        var finished = 0
        host.zc.addListener(
            object : ZController.Listener {
                override fun onSessionTurnFinished(
                    sessionId: String,
                    status: String,
                ) {
                    finished++
                }
            },
        )
        host.zc.send("fast")
        leaseEvent("turn.started", 1)
        leaseEvent("turn.completed", 2)
        reply("session/send", JSONObject().put("accepted", true))
        leaseEvent("turn.completed", 2)
        assertFalse(host.zc.running)
        assertEquals(1, finished)
        assertEquals(2, calls("session/read").size)
    }

    @Test
    fun leaseHistoryReplaysOnlyFreshDeltasOnce() {
        val deltas = mutableListOf<String>()
        host.zc.addListener(
            object : ZController.Listener {
                override fun onDelta(
                    assistantMessageId: String,
                    text: String,
                ) {
                    deltas += text
                }
            },
        )
        duringHistory {
            leaseEvent("model.streaming", 10, delta = "old")
            leaseEvent("model.streaming", 11, delta = "new")
            leaseEvent("model.streaming", 11, delta = "new")
        }
        awaitText("initial")
        assertTrue(host.zc.running)
        assertEquals(listOf("new"), deltas)
        assertEquals("initialnew", host.liveText["answer"].toString())
        assertEquals(2, calls("session/read").size)
    }

    @Test
    fun streamRotationReattachesBothChannelsBeforeTheNextDelta() {
        leaseEvent("turn.started", 1)
        leaseEvent("model.streaming", 2, delta = "abc")
        leaseEvent("model.streaming", 3, delta = "思", kind = "reasoning_delta")
        val reads = calls("session/read").size
        activity.recreate()
        assertEquals(reads, calls("session/read").size)
        assertEquals("abc", host.liveText["answer"].toString())
        assertEquals("思", host.liveReasoning["answer"].toString())
        leaseEvent("model.streaming", 4, delta = "defg")
        leaseEvent("model.streaming", 5, delta = "考", kind = "reasoning_delta")
        assertEquals("abcdefg", host.liveText["answer"].toString())
        assertEquals("思考", host.liveReasoning["answer"].toString())
        assertTrue(host.ui.chatVisible)
        host.ui.reasoningCollapsed["answer"] = false
        // CornerDots 持续动画不能等自然 idle；按 Compose 的测试帧时钟推进。
        rule.mainClock.autoAdvance = false
        rule.setContent { CodaTheme { MainChatList(host, host.ui) } }
        rule.mainClock.advanceTimeBy(240)
        rule.onNodeWithText("abcdefg").assertExists()
        rule.onNodeWithText("思考").assertExists()
    }

    @Test
    fun streamReentryContinuesBothSnapshotChannelsAndSkipsCoveredEvents() {
        leaseEvent("model.streaming", 1, delta = "stale")
        open("B")
        leaseEvent("model.streaming", 1, "B", "foreign")
        select("A")
        // 开启投递早于 read 响应：前两笔已包含在快照；后一笔即使和前缀相同也必须保留。
        leaseEvent("model.streaming", 4, delta = "abc")
        leaseEvent("model.streaming", 5, delta = "思", kind = "reasoning_delta")
        leaseEvent("model.streaming", 6, delta = "abc")
        val root = history(5, "abc", "running")
        root
            .getJSONArray("messages")
            .getJSONObject(0)
            .getJSONArray("parts")
            .put(JSONObject().put("type", "reasoning").put("text", "思"))
        reply("session/read", root)
        awaitText("abc")
        leaseEvent("model.streaming", 6, delta = "abc")
        leaseEvent("model.streaming", 7, delta = "考", kind = "reasoning_delta")
        leaseEvent("model.streaming", 8, delta = "defg")
        assertEquals("abcabcdefg", host.liveText["answer"].toString())
        assertEquals("思考", host.liveReasoning["answer"].toString())
    }

    @Test
    fun streamTerminalSnapshotReplacesBothChannelsAndIsNotANewTurnPrefix() {
        leaseEvent("turn.started", 1)
        leaseEvent("model.streaming", 2, delta = "unfinished")
        leaseEvent("model.streaming", 3, delta = "thought", kind = "reasoning_delta")
        leaseEvent("turn.completed", 4)
        reply("session/read", history(4, "final"))
        awaitText("final")
        assertNull(host.liveText["answer"])
        assertNull(host.liveReasoning["answer"])
        leaseEvent("turn.started", 5)
        leaseEvent("model.streaming", 6, delta = "next")
        assertEquals("next", host.liveText["answer"].toString())
    }

    @Test
    fun streamUnsequencedTailIsNotAnExtraPrefixBeforeOrAfterDeltas() {
        leaseEvent("turn.started", 1)
        main.idleFor(Duration.ofMillis(400))
        reply("session/messages", JSONObject().put("messages", JSONArray().put(answer("abc"))))
        awaitText("abc")
        leaseEvent("model.streaming", 2, delta = "abc")
        leaseEvent("model.streaming", 3, delta = "de")
        leaseEvent("tool.updated", 4, kind = "result")
        main.idleFor(Duration.ofMillis(400))
        reply("session/messages", JSONObject().put("messages", JSONArray().put(answer("abcde"))))
        awaitText("abcde")
        activity.recreate()
        leaseEvent("model.streaming", 5, delta = "fg")
        assertEquals("abcdefg", host.liveText["answer"].toString())
    }

    @Test
    fun streamMalformedIdsReconcileOnceAndNeverPoisonValidDeltas() {
        val reads = calls("session/read").size
        repeat(20) { seq ->
            leaseEvent("model.streaming", seq + 1, messageId = if (seq % 2 == 0) null else "  ")
        }
        leaseEvent("model.streaming", 21, delta = "ok")
        leaseEvent("model.streaming", 22, delta = "thought", kind = "reasoning_delta")
        main.idleFor(Duration.ofSeconds(1))
        assertEquals("ok", host.liveText["answer"].toString())
        assertEquals("thought", host.liveReasoning["answer"].toString())
        assertEquals(listOf("answer"), host.zc.messages.map { it.id })
        assertEquals(reads, calls("session/read").size)
        assertEquals(1, calls("session/messages").size)
        reply("session/messages", JSONObject().put("messages", JSONArray()))
        leaseEvent("model.streaming", 23, messageId = "")
        leaseEvent("model.streaming", 24, delta = "!")
        main.idleFor(Duration.ofSeconds(1))
        assertEquals("ok!", host.liveText["answer"].toString())
        assertEquals(1, calls("session/messages").size)
    }

    @Test
    fun streamLongToolRefreshesAfterStartupAndCoalescesWhileInFlight() {
        leaseEvent("turn.started", 1)
        main.idleFor(Duration.ofMillis(400))
        reply("session/messages", JSONObject().put("messages", JSONArray()))
        leaseEvent("tool.updated", 2, kind = "scheduled")
        main.idleFor(Duration.ofMillis(399))
        assertEquals(1, calls("session/messages").size)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(2, calls("session/messages").size)
        repeat(10) { leaseEvent("tool.updated", it + 3, kind = "started") }
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(2, calls("session/messages").size)
        reply("session/messages", JSONObject().put("messages", JSONArray()))
        main.idleFor(Duration.ofMillis(400))
        assertEquals(3, calls("session/messages").size)
        val row = answer("thinking")
        row.getJSONArray("parts").put(
            JSONObject()
                .put("type", "tool")
                .put("tool", "Read")
                .put("callID", "long")
                .put("state", JSONObject().put("status", "running")),
        )
        reply("session/messages", JSONObject().put("messages", JSONArray().put(row)))
        awaitText("thinking")
        val parts =
            host.zc.messages
                .single()
                .parts
        val tool = parts.filterIsInstance<ZPart.ToolPart>().single()
        assertEquals("running", tool.status)
        assertTrue(host.zc.running)
    }

    @Test
    fun streamStopAckForACannotInvalidateOrStopRunningB() {
        leaseEvent("turn.started", 1)
        host.zc.stop()
        open("B")
        leaseEvent("turn.started", 1, "B")
        val revision = host.ui.revision
        reply("session/stop", JSONObject())
        assertTrue(host.zc.running)
        assertEquals("B", host.zc.currentSessionId)
        assertEquals(revision, host.ui.revision)
    }

    @Test
    fun alternateStopAckClearsTheSameTurnAndReturnsItsResult() {
        leaseEvent("turn.started", 1)
        var result: Pair<Boolean, String>? = null
        host.zc.stopSession("A") { ok, message -> result = ok to message }
        reply("session/stop", JSONObject())
        assertEquals(true to "ok", result)
        assertFalse(host.zc.running)
    }

    @Test
    fun alternateStopAckCannotStopTheNextTurnButStillReturnsItsResult() {
        leaseEvent("turn.started", 1)
        var result: Pair<Boolean, String>? = null
        host.zc.stopSession("A") { ok, message -> result = ok to message }
        leaseEvent("turn.completed", 2)
        leaseEvent("turn.started", 3)
        val revision = host.ui.revision
        reply("session/stop", JSONObject())
        assertEquals(true to "ok", result)
        assertTrue(host.zc.running)
        assertEquals(revision, host.ui.revision)
    }

    @Test
    fun alternateStopAckCannotStopReopenedSessionWithSameTurnVersion() {
        leaseEvent("turn.started", 1)
        val controller = host.zc
        var result: Pair<Boolean, String>? = null
        val bot = Thread { controller.stopSession("A") { ok, message -> result = ok to message } }
        bot.start()
        bot.join(5_000)
        assertFalse(bot.isAlive)
        main.idle()
        assertEquals("A", params("session/stop").getString("sessionId"))
        open("B")
        open("A")
        leaseEvent("turn.started", 1)
        val revision = host.ui.revision
        reply("session/stop", JSONObject())
        assertEquals(true to "ok", result)
        assertTrue(controller.running)
        assertEquals(revision, host.ui.revision)
    }

    @Test
    fun streamStopFailureAfterNextTurnDoesNotDispatchFallback() {
        leaseEvent("turn.started", 1)
        host.zc.stop()
        leaseEvent("turn.completed", 2)
        leaseEvent("turn.started", 3)
        reply("session/stop", JSONObject(), error = true)
        assertTrue(calls("v4/command").isEmpty())
        assertTrue(host.zc.running)
        host.zc.stop()
        reply("session/stop", JSONObject(), error = true)
        reply("v4/command", JSONObject())
        assertFalse(host.zc.running)
    }

    @Test
    fun streamStopFallbackAckCannotStopTheNextTurn() {
        leaseEvent("turn.started", 1)
        host.zc.stop()
        reply("session/stop", JSONObject(), error = true)
        leaseEvent("turn.completed", 2)
        leaseEvent("turn.started", 3)
        reply("v4/command", JSONObject())
        assertTrue(host.zc.running)
    }

    private fun publishSentRow() {
        val row = answer("hello").apply { getJSONObject("info").put("role", "user").put("id", "user") }
        reply("session/messages", JSONObject().put("messages", JSONArray().put(row)))
        awaitText("hello")
    }

    @Test
    fun streamForceScrollWaitsForAcceptedUserRowRatherThanOldLayout() {
        val initial = host.ui.scrollToBottom
        host.onInputChange("hello")
        host.sendMessage("Build")
        reply("session/setMode", snapshot("A", revision = 2))
        assertEquals(initial, host.ui.scrollToBottom)
        reply("session/send", JSONObject().put("accepted", true))
        assertEquals(initial, host.ui.scrollToBottom)
        main.idleFor(Duration.ofMillis(400))
        publishSentRow()
        assertEquals(initial + 1, host.ui.scrollToBottom)
        leaseEvent("model.streaming", 1)
        assertEquals(initial + 1, host.ui.scrollToBottom)
    }

    @Test
    fun streamForceScrollAlsoWaitsForAckWhenRowArrivesFirst() {
        val initial = host.ui.scrollToBottom
        host.onInputChange("hello")
        host.sendMessage("Build")
        reply("session/setMode", snapshot("A", revision = 2))
        leaseEvent("turn.started", 1)
        main.idleFor(Duration.ofMillis(400))
        publishSentRow()
        assertEquals(initial, host.ui.scrollToBottom)
        reply("session/send", JSONObject().put("accepted", true))
        assertEquals(initial + 1, host.ui.scrollToBottom)
    }

    @Test
    fun rotatingSessionsNeverPinsLegacyStreamsOrClosesSessions() {
        // session/subscribe 在内核永久设置 legacyStreamSubscribed，没有对应的 unsubscribe；
        // 客户端只能释放 UI owner，不能用 session/close 误杀活跃任务。
        repeat(20) { open("session-$it") }
        host.zc.openSession("late", null)
        val late = calls("session/read").last().get("id")
        open("new")
        reply("session/read", snapshot("late"), id = late)
        assertEquals("new", host.zc.currentSessionId)
        assertTrue(calls("session/subscribe").isEmpty())
        assertEquals("desktop-continuous", params("session/read").getString("deliveryKind"))
        val params = JSONObject().put("type", "model.streaming").put("sessionId", "late")
            .put("payload", JSONObject().put("kind", "text_delta").put("delta", "late").put("assistantMessageId", "same"))
        receive(JSONObject().put("method", "session/event").put("params", params))
        assertNull(host.liveText["same"])
        assertTrue(calls("session/close").isEmpty())
    }

    @Test
    fun textStreamDoesNotPollHistoryOrSubagents() {
        val agents = calls("session/subagents").size
        val messages = calls("session/messages").size
        val payload = JSONObject().put("kind", "text_delta").put("delta", "x").put("assistantMessageId", "answer")
        val params = JSONObject().put("type", "model.streaming").put("sessionId", "A").put("payload", payload)
        repeat(20) {
            receive(JSONObject().put("method", "session/event").put("params", params))
            main.idleFor(Duration.ofMillis(500))
        }
        assertEquals("x".repeat(20), host.liveText["answer"].toString())
        assertEquals("answer", host.zc.messages.last().id)
        assertEquals(messages, calls("session/messages").size)
        assertEquals(agents, calls("session/subagents").size)
    }

    @Test
    fun terminalEventReconcilesOnceAndToolRefreshIsBounded() {
        fun event(type: String) {
            val params = JSONObject().put("sessionId", "A").put("type", type)
                .put("payload", JSONObject().put("kind", "result"))
            receive(JSONObject().put("method", "session/event").put("params", params))
        }
        repeat(10) { event("tool.updated") }
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(1, calls("session/messages").size)
        assertTrue(params("session/messages").getInt("limit") in 1..64)
        val reads = calls("session/read").size
        event("turn.completed")
        assertEquals(reads + 1, calls("session/read").size)
        assertEquals(1, calls("session/messages").size)
    }

    @Test
    fun attachmentConsumersShareOneReadAndLateTimeoutDoesNotSettleRetry() {
        val ref = "zcode-artifact://a"
        val results = mutableListOf<Boolean>()
        val cancel = host.zc.readAttachment(ref) { _, _ -> error("cancelled waiter") }
        host.zc.readAttachment(ref) { ok, _ -> results += ok }
        cancel()
        val old = calls("v4/attachment/read").single().get("id")
        main.idleFor(Duration.ofSeconds(25))
        assertEquals(listOf(false), results)
        host.zc.readAttachment(ref) { ok, _ -> results += ok }
        reply("v4/attachment/read", JSONObject().put("dataBase64", "YQ=="), id = old)
        assertEquals(listOf(false), results)
        assertEquals(2, calls("v4/attachment/read").size)
        open("B")
        assertEquals(listOf(false, false), results)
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

    @Test
    fun workspaceRebindUpdatesDraftBeforeSlowOrFailedRefreshAndRejectsOldFrames() {
        host.zc.refreshSessions(null)
        val oldList = calls("session/list").last().get("id")
        host.zc.openSession("A", null)
        val oldRead = calls("session/read").last().get("id")
        var delivered: String? = null
        host.zc.rebindSessionWorkspace("A", "/workspace/Y") { ok, _ ->
            assertTrue(ok)
            delivered = host.ui.composerWorkspace
        }
        reply("session/rebindWorkspace", snapshot("A", root = "/workspace/Y"))
        assertEquals("/workspace/Y", delivered)
        assertEquals("/workspace/Y", workspaceRoot())
        reply("session/list", JSONObject().put("message", "timeout"), error = true)
        reply("session/read", snapshot("A"), id = oldRead)
        reply("session/list", JSONObject().put("sessions", JSONArray().put(snapshot("A").getJSONObject("session"))), id = oldList)
        val rebound = host.zc.sessions.first { it.id == "A" }
        assertEquals("/workspace/Y", rebound.workspacePath)
        recreate()
        assertEquals("/workspace/Y", workspaceRoot())
        refresh(snapshot("B"))
        recreate()
        assertEquals("/workspace/Y", workspaceRoot())
    }

    @Test
    fun workspaceRebindAfterSwitchDoesNotChangeTheOtherDraft() {
        host.zc.rebindSessionWorkspace("A", "/workspace/Y")
        open("B")
        reply("session/rebindWorkspace", snapshot("A", root = "/workspace/Y").put("closedActiveSession", true))
        assertEquals("B", host.zc.currentSessionId)
        assertEquals("/workspace/B", workspaceRoot())
        refresh(snapshot("A"), snapshot("B"))
        val rebound = host.zc.sessions.first { it.id == "A" }
        assertEquals("/workspace/Y", rebound.workspacePath)
        assertEquals("/workspace/B", host.ui.composerWorkspace)
    }

    @Test
    fun workspaceWaitsForRollbackAndNeverLaunchesWithTransientRoot() {
        activity.resume()
        host.newChat()
        val app = host.applicationContext
        // Robolectric 会复用进程内单例，回滚点和冷启动快照必须来自本用例的 Application。
        settings.set(null, null)
        val original = File(app.cacheDir, "A").apply { mkdirs() }
        val transient = File(app.cacheDir, "B").apply { mkdirs() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val rollback =
            java.util.concurrent.FutureTask {
                BackupTransaction.withActiveProcess {
                    Workspaces.select(app, original.absolutePath)
                    val prefs = app.getSharedPreferences("zcode_ui_settings", 0)
                    assertEquals(original.absolutePath, prefs.getString("workspace_root", null))
                    assertTrue(BackupRollback.create(app, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
                    Workspaces.select(app, transient.absolutePath)
                    assertEquals(transient.absolutePath, SettingsStore.get(app).workspaceRoot)
                    entered.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                    val recovered = BackupRollback.recoverPending(app)
                    assertEquals(original.absolutePath, prefs.getString("workspace_root", null))
                    assertEquals(original.absolutePath, SettingsStore.get(app).workspaceRoot)
                    recovered
                }
            }
        Thread(rollback).start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            host.openWorkspace()
            rule.waitUntil(5_000) {
                main.idle()
                BackupTransaction.gate.hasQueuedThreads() || shadowOf(host).peekNextStartedActivity() != null
            }
            assertNull(shadowOf(host).peekNextStartedActivity())
        } finally {
            release.countDown()
            assertTrue(rollback.get(15, TimeUnit.SECONDS))
        }
        assertEquals(original.absolutePath, awaitWorkspaceIntent().getStringExtra(WorkspaceActivity.EXTRA_ROOT))
        assertNull(shadowOf(host).nextStartedActivity)
    }

    private fun awaitWorkspaceIntent(): android.content.Intent {
        rule.waitUntil(5_000) {
            main.idle()
            shadowOf(host).peekNextStartedActivity() != null
        }
        return requireNotNull(shadowOf(host).nextStartedActivity)
    }

    private fun withMigrationLocked(checkOpen: () -> Unit) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow =
            object : File(host.cacheDir, "migration") {
                override fun isDirectory(): Boolean {
                    entered.countDown()
                    return release.await(10, TimeUnit.SECONDS)
                }

                override fun canWrite() = true
            }
        cachedRoot.set(Workspaces, slow)
        val migration = java.util.concurrent.FutureTask { Workspaces.root(host.applicationContext) }
        Thread(migration).start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            checkOpen()
            var frame = false
            Choreographer.getInstance().postFrameCallback { frame = true }
            main.idleFor(Duration.ofMillis(32))
            assertTrue(frame)
            assertFalse(migration.isDone)
        } finally {
            release.countDown()
            assertEquals(slow, migration.get(5, TimeUnit.SECONDS))
        }
    }

    private fun awaitRuns(
        path: String,
        previous: Int,
    ): JSONObject {
        rule.waitUntil(5_000) {
            main.idle()
            calls("workflows/runs").size > previous
        }
        val request = calls("workflows/runs").last()
        assertEquals(20, request.getJSONObject("params").getInt("limit"))
        val workspace = request.getJSONObject("params").getJSONObject("workspace")
        assertEquals(path, workspace.getString("workspacePath"))
        assertEquals(path, workspace.getString("workspaceKey"))
        return request
    }

    private fun runs(id: String) = JSONObject().put("runs", JSONArray().put(JSONObject().put("runId", id)))

    @Test
    fun workflowExplicitOpenAndHistoryKeepMainResponsiveDuringMigration() {
        withMigrationLocked {
            for (nonempty in listOf(false, true)) {
                val previous = calls("workflows/runs").size
                var opened = false
                host.zc.openSession("A") { opened = it }
                reply("session/read", if (nonempty) history(1, "loaded") else snapshot("A"))
                rule.waitUntil(5_000) {
                    main.idle()
                    opened
                }
                if (nonempty) awaitText("loaded")
                awaitRuns("/workspace/A", previous)
            }
        }
    }

    @Test
    fun workflowCreateKeepsOverrideWhenSnapshotsAndAnOlderListOmitTheNewWorkspace() {
        host.newChat()
        withMigrationLocked {
            val previous = calls("workflows/runs").size
            var opened = false
            val target = "/workspace/override"
            host.zc.refreshSessions(null)
            val oldList = calls("session/list").last().get("id")
            host.zc.newSession(workspaceOverride = target) { ok, _ -> opened = ok }
            val sparse = snapshot("created").apply { getJSONObject("session").remove("workspace") }
            reply("session/create", sparse)
            reply("session/list", JSONObject().put("sessions", JSONArray()), id = oldList)
            reply("session/read", sparse)
            assertTrue(opened)
            assertEquals(target, host.ui.composerWorkspace)
            awaitRuns(target, previous)
        }
    }

    @Test
    fun workflowAutoReopenRejectsLateRunsAcrossSwitchAndNewerRefresh() {
        val runtime = host.zc.runtime
        val process =
            object : Process() {
                override fun isAlive() = true

                override fun getOutputStream() = wire

                override fun getInputStream() = byteArrayOf().inputStream()

                override fun getErrorStream() = byteArrayOf().inputStream()

                override fun waitFor() = 0

                override fun exitValue() = 0

                override fun destroy() = Unit
            }
        CoreRuntime::class.java.getDeclaredField("process").apply {
            isAccessible = true
            set(runtime, process)
        }
        CoreRuntime::class.java.getDeclaredField("starting").apply {
            isAccessible = true
            setBoolean(runtime, false)
        }
        withMigrationLocked {
            val before = calls("workflows/runs").size
            checkNotNull(runtime.events).onExit(1)
            main.idleFor(Duration.ofMillis(1_200))
            assertEquals("A", params("session/read").getString("sessionId"))
            assertEquals("desktop-continuous", params("session/read").getString("deliveryKind"))
            subscribe("A")
            val a = awaitRuns("/workspace/A", before)
            val count = calls("workflows/runs").size
            open("B")
            val b = awaitRuns("/workspace/B", count)
            host.zc.refreshWorkflowRuns()
            val latest = awaitRuns("/workspace/B", count + 1)
            reply("workflows/runs", runs("new"), id = latest.get("id"))
            rule.waitUntil(5_000) {
                main.idle()
                host.zc.workflowRuns.isNotEmpty()
            }
            reply("workflows/runs", runs("older"), id = b.get("id"))
            reply("workflows/runs", runs("retired"), id = a.get("id"))
            assertEquals(listOf("new"), host.zc.workflowRuns.map { it.runId })
        }
    }

    @Test
    fun workflowDefaultRefreshIsCoalescedAndSelectionFencesLateResponse() {
        host.newChat()
        val count = calls("workflows/runs").size
        withMigrationLocked {
            repeat(32) { host.zc.refreshWorkflowRuns() }
            assertEquals(count, calls("workflows/runs").size)
        }
        val pending = awaitRuns(File(host.cacheDir, "migration").absolutePath, count)
        assertEquals(count + 1, calls("workflows/runs").size)
        val field = ZController::class.java.getDeclaredField("workflowRequest").apply { isAccessible = true }
        val oldRequest = field.get(host.zc) as kotlinx.coroutines.Job
        Workspaces.select(host, host.filesDir.absolutePath)
        reply("workflows/runs", runs("old"), id = pending.get("id"))
        rule.waitUntil(5_000) {
            main.idle()
            oldRequest.isCompleted
        }
        assertTrue(host.zc.workflowRuns.isEmpty())
        host.zc.refreshWorkflowRuns()
        val latest = awaitRuns(host.filesDir.absolutePath, count + 1)
        reply("workflows/runs", runs("default"), id = latest.get("id"))
        rule.waitUntil(5_000) {
            main.idle()
            val list = host.zc.workflowRuns
            list.singleOrNull()?.runId == "default"
        }
        open("B")
        assertTrue(host.zc.workflowRuns.isEmpty())
    }

    private fun withSlowWorkspace(whileChecking: () -> Unit) {
        activity.resume()
        host.newChat()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow =
            object : File(host.cacheDir, "slow") {
                override fun isDirectory(): Boolean {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return true
                }

                override fun canWrite() = true
            }
        cachedRoot.set(Workspaces, slow)
        val completed = CountDownLatch(1)
        try {
            host.openWorkspace()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            whileChecking()
            // 等待者全都挂上后才登记哨兵，放行并等主线程投递入队。
            val field = Workspaces::class.java.getDeclaredField("flight").apply { isAccessible = true }
            (field.get(Workspaces) as kotlinx.coroutines.Job).invokeOnCompletion { completed.countDown() }
        } finally {
            release.countDown()
        }
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        main.idle()
    }

    @Test
    fun slowWorkspaceLaunchIsConsumedOnceUntilReturn() {
        withSlowWorkspace { repeat(8) { host.openWorkspace() } }
        val root = awaitWorkspaceIntent().getStringExtra(WorkspaceActivity.EXTRA_ROOT)
        assertEquals(File(host.cacheDir, "slow").absolutePath, root)
        host.selectWorkspace(host.filesDir.absolutePath)
        host.openWorkspace()
        assertNull(shadowOf(host).nextStartedActivity)
        activity.pause().resume()
        host.openWorkspace()
        host.openWorkspace()
        assertEquals(host.filesDir.absolutePath, awaitWorkspaceIntent().getStringExtra(WorkspaceActivity.EXTRA_ROOT))
        assertNull(shadowOf(host).nextStartedActivity)
    }

    @Test
    fun pausedWorkspaceLaunchDoesNotReviveOnResume() {
        withSlowWorkspace { activity.pause().resume() }
        assertNull(shadowOf(host).nextStartedActivity)
    }

    @Test
    fun unfocusedWorkspaceLaunchDoesNotReviveOnFocus() {
        withSlowWorkspace {
            host.onWindowFocusChanged(false)
            host.onWindowFocusChanged(true)
        }
        assertNull(shadowOf(host).nextStartedActivity)
    }

    @Test
    fun changedDraftDropsPendingWorkspaceLaunch() {
        withSlowWorkspace { host.newChat() }
        assertNull(shadowOf(host).nextStartedActivity)
    }

    private fun workspaceRoot(): String? {
        if (host.lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED) activity.resume()
        host.openWorkspace()
        val root = awaitWorkspaceIntent().getStringExtra(WorkspaceActivity.EXTRA_ROOT)
        activity.pause().resume()
        return root
    }

    private fun addFile() {
        host.ui.composerDraft.attachments += ComposerDraft.Attachment("id", "/file", "file.txt", "text/plain", 12)
    }

    private fun touch(
        action: Int,
        x: Float,
        y: Float = 0.5f,
    ) {
        val decor = host.window.decorView
        val now = android.os.SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x * decor.width, y * decor.height, 0)
        try {
            host.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test
    fun hostOnlyTakesEdgeOnceAndNeverCommitsDrawerOnMoveOrCancel() {
        activity.resume().visible()
        val events = mutableListOf<Int>()
        val recorder =
            View(host).apply {
                setOnTouchListener { _, ev ->
                    events += ev.actionMasked
                    true
                }
            }
        val content = requireNotNull(host.findViewById<ViewGroup>(android.R.id.content))
        content.addView(recorder)
        recorder.layout(0, 0, content.width, content.height)
        rule.waitForIdle()
        touch(MotionEvent.ACTION_DOWN, .4f)
        touch(MotionEvent.ACTION_MOVE, .9f)
        touch(MotionEvent.ACTION_UP, .9f)
        assertFalse(host.ui.drawerOpen)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP), events)
        events.clear()

        touch(MotionEvent.ACTION_DOWN, .01f)
        touch(MotionEvent.ACTION_MOVE, .5f)
        touch(MotionEvent.ACTION_MOVE, .7f)
        assertFalse(host.ui.drawerOpen)
        assertTrue(host.ui.drawerPreviewPx > 0f)
        touch(MotionEvent.ACTION_CANCEL, .7f)
        assertFalse(host.ui.drawerOpen)
        assertEquals(0f, host.ui.drawerPreviewPx)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), events)
        events.clear()

        touch(MotionEvent.ACTION_DOWN, .01f)
        touch(MotionEvent.ACTION_MOVE, .5f)
        touch(MotionEvent.ACTION_UP, .7f)
        assertTrue(host.ui.drawerOpen)
        assertFalse(host.ui.fullDrawer)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL), events)
        touch(MotionEvent.ACTION_DOWN, .01f)
        touch(MotionEvent.ACTION_MOVE, .5f)
        assertFalse(host.ui.fullDrawer)
        touch(MotionEvent.ACTION_UP, .5f)
        assertTrue(host.ui.fullDrawer)
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .4f)
        assertTrue(host.ui.fullDrawer)
        touch(MotionEvent.ACTION_UP, .4f)
        assertFalse(host.ui.fullDrawer)
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .4f)
        assertTrue(host.ui.drawerOpen)
        touch(MotionEvent.ACTION_UP, .4f)
        assertFalse(host.ui.drawerOpen)
        assertNull(shadowOf(host).nextStartedActivity)
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .4f)
        assertTrue(host.ui.workspacePreview > 0f)
        touch(MotionEvent.ACTION_UP, .9f)
        assertEquals(0f, host.ui.workspacePreview)
        assertNull(shadowOf(host).nextStartedActivity)
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_UP, .4f)
        assertEquals(WorkspaceActivity::class.java.name, awaitWorkspaceIntent().component?.className)
    }

    @Test
    fun hostAbandonsVerticalChildAndLayerChangesAndClearsWorkspacePreview() {
        activity.resume().visible()
        rule.waitForIdle()
        touch(MotionEvent.ACTION_DOWN, .01f)
        touch(MotionEvent.ACTION_MOVE, .02f, .75f)
        touch(MotionEvent.ACTION_UP, .95f)
        assertFalse(host.ui.drawerOpen)
        touch(MotionEvent.ACTION_DOWN, .01f)
        host.ui.page = MainPage.SEARCH
        touch(MotionEvent.ACTION_UP, .95f)
        assertFalse(host.ui.drawerOpen)
        host.ui.page = MainPage.CHAT
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .55f)
        assertTrue(host.ui.workspacePreview > 0f)
        host.ui.modelPanelOpen = true
        touch(MotionEvent.ACTION_MOVE, .5f)
        assertEquals(0f, host.ui.workspacePreview)
        host.ui.modelPanelOpen = false
        touch(MotionEvent.ACTION_UP, .4f)
        assertNull(shadowOf(host).nextStartedActivity)

        // 左上角菜单触摸在边缘，但不能被宿主转成抽屉拖动。
        val menu = rule.onNodeWithContentDescription(host.getString(R.string.menu)).fetchSemanticsNode().boundsInWindow
        val y = menu.center.y / host.window.decorView.height
        touch(MotionEvent.ACTION_DOWN, .03f, y)
        touch(MotionEvent.ACTION_MOVE, .6f, y)
        touch(MotionEvent.ACTION_UP, .6f, y)
        assertFalse(host.ui.drawerOpen)
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .4f)
        assertTrue(host.ui.workspacePreview > 0f)
        ComposeCodaSheet(host).title("层切换").show()
        touch(MotionEvent.ACTION_UP, .4f)
        assertEquals(0f, host.ui.workspacePreview)
        assertNull(shadowOf(host).nextStartedActivity)
    }

    @Test
    fun swipeDuringSheetExitCannotEnterWorkspaceUntilAFreshDown() {
        activity.resume().visible()
        rule.waitForIdle()
        val sheet = ComposeCodaSheet(host).title("退出中")
        sheet.show()
        sheet.dismiss()
        assertFalse(sheet.isShowing)
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .4f)
        assertEquals(0f, host.ui.workspacePreview)
        waitForSheetExit()
        touch(MotionEvent.ACTION_UP, .4f)
        assertNull(shadowOf(host).nextStartedActivity)

        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .55f)
        assertTrue(host.ui.workspacePreview > 0f)
        touch(MotionEvent.ACTION_UP, .4f)
        assertEquals(0f, host.ui.workspacePreview)
        val intent = awaitWorkspaceIntent()
        assertEquals(WorkspaceActivity::class.java.name, intent.component?.className)
        assertEquals(.59f, intent.getFloatExtra(WorkspaceActivity.EXTRA_START_FRACTION, 0f), .001f)
        assertNull(shadowOf(host).nextStartedActivity)
    }

    @Test
    fun pointerAndImeChangesCannotRearmARevokedGesture() {
        activity.resume().visible()
        rule.waitForIdle()
        touch(MotionEvent.ACTION_DOWN, .99f)
        touch(MotionEvent.ACTION_MOVE, .4f)
        assertTrue(host.ui.workspacePreview > 0f)
        val now = android.os.SystemClock.uptimeMillis()
        val extra =
            MotionEvent.obtain(
                now,
                now,
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2,
                Array(2) { i -> MotionEvent.PointerProperties().apply { id = i } },
                Array(2) {
                    MotionEvent.PointerCoords().apply {
                        x = 60f
                        y = 100f
                    }
                },
                0,
                0,
                1f,
                1f,
                0,
                0,
                0,
                0,
            )
        try {
            host.dispatchTouchEvent(extra)
        } finally {
            extra.recycle()
        }
        assertEquals(0f, host.ui.workspacePreview)
        touch(MotionEvent.ACTION_UP, .4f)
        assertNull(shadowOf(host).nextStartedActivity)
        touch(MotionEvent.ACTION_DOWN, .01f)
        for (visible in listOf(true, false)) {
            val ime = WindowInsetsCompat.Type.ime()
            val insets =
                WindowInsetsCompat
                    .Builder()
                    .setInsets(ime, if (visible) Insets.of(0, 0, 0, 120) else Insets.NONE)
                    .setVisible(ime, visible)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(host.window.decorView, insets)
        }
        touch(MotionEvent.ACTION_UP, .7f)
        assertFalse(host.ui.drawerOpen)
    }

    @Test
    fun undoRejectsWorkspaceOrAttachmentChangesEvenWhenRemovedAndNeverTargetsAnotherSession() {
        host.onInputChange("A")
        host.newChat()
        val firstUndo = requireNotNull(host.ui.snack?.action)
        host.selectWorkspace(host.filesDir.absolutePath)
        host.selectWorkspace(null)
        firstUndo()
        assertEquals("", host.ui.input)
        host.onInputChange("B")
        host.newChat()
        val secondUndo = requireNotNull(host.ui.snack?.action)
        addFile()
        host.removeAttachment(
            host.ui.composerDraft.attachments
                .single(),
        )
        secondUndo()
        assertEquals("", host.ui.input)
        open("B")
        secondUndo()
        assertEquals("", host.ui.input)
    }

    @Test
    fun switchingDuringPickerDiscardsItsResultAndReleasesTheNextDraft() {
        host.attachFiles()
        host.newChat()
        assertFalse(host.ui.canAttachFiles)
        host.attachFiles()
        val picked = File(host.filesDir, "old.txt").apply { writeText("old") }
        host.onDocumentsPicked(listOf(Uri.fromFile(picked)))
        assertTrue(host.ui.canAttachFiles)
        val draft = host.ui.composerDraft
        assertTrue(draft.attachments.isEmpty())
        assertFalse(host.ui.sendEnabled)
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun importAndModeAckKeepTheButtonBusyAndLateSuccessPreservesRetypedText() {
        host.onInputChange("same")
        val draft = host.ui.composerDraft
        host.attachFiles()
        val picked = File(host.filesDir, "delayed.txt").apply { writeText("delayed") }
        host.onDocumentsPicked(listOf(Uri.fromFile(picked), Uri.fromFile(picked)))
        // 两个后台复制的 UI 完成回调尚未执行，不能漏掉附件发送正文。
        host.sendMessage("Chat")
        assertTrue(calls("session/setMode").isEmpty())
        rule.waitUntil(5_000) {
            main.idle()
            draft.attachments.size == 2
        }
        rule.setContent { CodaTheme { MainSendButton(host.ui, host::defaultSendModeIndex, host::sendMessage) } }
        host.sendMessage("Chat")
        rule.onNodeWithContentDescription("正在发送").assertIsNotEnabled()
        host.onInputChange("different")
        host.onInputChange("same")
        confirmChat()
        assertEquals(2, params("session/send").getJSONArray("attachments").length())
        rule.onNodeWithContentDescription("正在发送").assertIsNotEnabled()
        reply("session/send", JSONObject().put("accepted", true))
        assertEquals("same", draft.text)
        assertTrue(draft.attachments.isEmpty())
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
    @Config(qualifiers = "zh-rCN")
    fun failedOpenDuringSendGestureCannotStopTheRunningSession() {
        val started = JSONObject().put("sessionId", "A").put("type", "turn.started")
        receive(JSONObject().put("method", "session/event").put("params", started))
        host.openSession(ZSessionInfo("B", "B", "idle", "build", 0, "/workspace/B", null))
        host.onInputChange("only B")
        assertEquals("B", host.ui.composerDraft.sessionId)
        rule.setContent { CodaTheme { MainSendButton(host.ui, host::defaultSendModeIndex, host::sendMessage) } }
        val button = rule.onNodeWithContentDescription(rule.activity.getString(R.string.send))
        button.performTouchInput { down(center) }
        reply("session/read", JSONObject().put("message", "denied"), error = true)
        assertTrue(host.zc.running)
        assertEquals("A", host.ui.composerDraft.sessionId)
        assertEquals("", host.ui.input)
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertTrue(calls("session/stop").isEmpty())
        assertTrue(calls("session/send").isEmpty())

        // 新手势仍可正常停止 A。
        rule.onNodeWithContentDescription("停止生成").performTouchInput {
            down(center)
            up()
        }
        rule.waitForIdle()
        assertEquals("A", calls("session/stop").single().getJSONObject("params").getString("sessionId"))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun stopAndSendCannotMorphIntoEachOtherWhilePressed() {
        val started = JSONObject().put("sessionId", "A").put("type", "turn.started")
        receive(JSONObject().put("method", "session/event").put("params", started))
        rule.setContent { CodaTheme { MainSendButton(host.ui, host::defaultSendModeIndex, host::sendMessage) } }
        val stop = rule.onNodeWithContentDescription("停止生成")
        stop.performTouchInput { down(center) }
        host.onInputChange("do not send")
        rule.onRoot().performTouchInput { up() }
        rule.onNodeWithContentDescription(host.getString(R.string.send)).performTouchInput { down(center) }
        host.onInputChange("")
        rule.onRoot().performTouchInput { up() }
        assertTrue(calls("session/stop").isEmpty())
        assertTrue(calls("session/setMode").isEmpty())
        stop.performClick()
        assertEquals(1, calls("session/stop").size)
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
        assertEquals(2, calls("session/setMode").size)
        subscribe("A", "yolo")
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
    @Config(qualifiers = "zh-rCN")
    fun oversizedDraftNeedsConfirmationOnlyAfterProcessRestore() {
        host.onInputChange("see attached")
        val live = host.ui.composerDraft
        live.attachments += ComposerDraft.Attachment("big", "/safe", "长".repeat(64_000), "text/plain", 1)
        addFile()
        activity.recreate()
        assertSame(live, host.ui.composerDraft)
        assertEquals(2, live.attachments.size)
        assertTrue(host.ui.sendEnabled)

        recreate(cold = true)
        recreate(cold = true)
        refresh(snapshot("A"))
        subscribe("A")
        rule.setContent {
            CodaTheme {
                Column {
                    MainAttachChips(host, host.ui)
                    MainSendButton(host.ui, host::defaultSendModeIndex, host::sendMessage)
                }
            }
        }
        val warning = rule.onNodeWithText("2 个附件未恢复", substring = true)
        warning.assertIsDisplayed()
        rule.onNodeWithContentDescription(host.getString(R.string.send)).assertIsNotEnabled()
        host.sendMessage("Chat")
        rule.runOnIdle { addFile() }
        host.sendMessage("Chat")
        assertTrue(calls("session/setMode").isEmpty())
        assertTrue(calls("session/send").isEmpty())

        rule.onNodeWithText("确认继续").performClick()
        warning.assertDoesNotExist()
        assertTrue(calls("session/setMode").isEmpty())
        host.sendMessage("Chat")
        confirmChat()
        assertEquals("see attached", params("session/send").getString("content"))
        assertEquals("/file", params("session/send").getJSONArray("attachments").getJSONObject(0).getString("localPath"))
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
        assertTrue(calls("session/read").isEmpty())
        refresh(snapshot("A"))
        assertEquals("A", params("session/read").getString("sessionId"))
        activity.recreate()
        refresh(snapshot("A"))
        assertEquals(1, calls("session/read").size)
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
        rule.waitUntil(5_000) { rule.onAllNodesWithText(dir.name).fetchSemanticsNodes().isNotEmpty() }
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
        assertEquals(root, awaitWorkspaceIntent().getStringExtra(WorkspaceActivity.EXTRA_ROOT))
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
        rule.waitUntil(5_000) {
            main.idle()
            host.ui.composerWorkspace != null
        }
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
        val title = host.getString(R.string.workspace_browse_title)
        rule.waitUntil(5_000) { rule.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(title).assertIsDisplayed()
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
        assertEquals(Workspaces.root(host).absolutePath, workspaceRoot())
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
        assertEquals("B", params("session/read").getString("sessionId"))
        reply("session/read", JSONObject().put("code", -32004).put("message", "Session is not active: B"), error = true)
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
