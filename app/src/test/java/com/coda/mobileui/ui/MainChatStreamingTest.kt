package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.coda.mobileui.MainActivity
import com.coda.mobileui.R
import com.coda.mobileui.core.ZMessage
import com.coda.mobileui.core.ZPart
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MainChatStreamingTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun reasoningTimerAndTapSurviveSnapshotHandoffToRunningTool() {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val message = ZMessage("handoff", "assistant")
        val oldMessages = host.zc.messages
        val oldRunning = host.zc.running
        val running = host.zc.javaClass.getDeclaredField("running").apply { isAccessible = true }
        val start = System.currentTimeMillis() - 3500L
        val thinking = composeRule.activity.getString(R.string.reasoning_running)
        val done = composeRule.activity.getString(R.string.reasoning_done)
        val clock = composeRule.mainClock
        clock.autoAdvance = false
        try {
            running.setBoolean(host.zc, true)
            host.zc.messages = mutableListOf(message)
            host.reasoningStart[message.id] = start
            host.liveReasoning[message.id] = StringBuilder("live thought")
            composeRule.setContent { MainChatList(host, host.ui) }
            clock.advanceTimeBy(160)
            composeRule.onNodeWithText("正在生成…", substring = true).assertDoesNotExist()
            composeRule.onNodeWithText(thinking).assertHeightIsAtLeast(48.dp).performClick()
            clock.advanceTimeBy(240)
            composeRule.onNodeWithText("live thought").assertExists()
            assertNull(host.reasoningDone[message.id])

            // 快照追平同一条消息并开始工具：思考计时完成，底部指示器接棒。
            composeRule.runOnIdle {
                message.parts += ZPart.Reasoning("live thought")
                message.parts += ZPart.ToolPart("call", "Read", "running", "{}", null, null, null)
                host.ui.revision++
            }
            clock.advanceTimeBy(240)
            composeRule.onNodeWithText("正在生成…", substring = true).assertExists()
            composeRule.onNodeWithText(done).assertHeightIsAtLeast(48.dp).performClick()
            clock.advanceTimeBy(240)
            composeRule.onNodeWithText("live thought").assertDoesNotExist()
            val doneAt = host.reasoningDone.getValue(message.id)
            assertTrue(doneAt - start >= 3500L)
            composeRule.onNodeWithText(host.fmtDur(doneAt - start), useUnmergedTree = true).assertExists()

            composeRule.runOnIdle {
                running.setBoolean(host.zc, false)
                host.ui.revision++
            }
            clock.advanceTimeBy(240)
            composeRule.onNodeWithText("正在生成…", substring = true).assertDoesNotExist()
            assertEquals(doneAt, host.reasoningDone[message.id])
            composeRule.onNodeWithText(host.fmtDur(doneAt - start), useUnmergedTree = true).assertExists()
        } finally {
            host.zc.messages = oldMessages
            running.setBoolean(host.zc, oldRunning)
        }
    }

    @Test
    fun emptyMessageShowsLiveBodyAndSuccessiveReasoningDeltas() {
        // 只挂接 Activity 以提供 UI 状态和控制器，不执行 onCreate 启动内核。
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val message = ZMessage("streaming", "assistant")
        val oldMessages = host.zc.messages
        try {
            host.zc.messages = mutableListOf(message)
            host.ui.reasoningCollapsed[message.id] = false
            composeRule.setContent { MainChatList(host, host.ui) }
            composeRule.runOnIdle {
                host.liveText[message.id] = StringBuilder("first answer")
                host.ui.streamRevision++
            }
            composeRule.onNodeWithText("first answer").assertExists()
            composeRule.runOnIdle {
                host.liveReasoning[message.id] = StringBuilder("first thought")
                host.ui.revision++
            }
            composeRule.onNodeWithText("first thought").assertExists()
            // 同一 ZMessage 和同一 StringBuilder，只有流式版本号变化。
            composeRule.runOnIdle {
                host.liveReasoning.getValue(message.id).append(" and more")
                host.ui.streamRevision++
            }
            composeRule.onNodeWithText("first thought and more").assertExists()
        } finally {
            host.zc.messages = oldMessages
        }
    }
}

class AttachmentThumbnailTest {
    @Test
    fun nonImagesAndEmptyUrlsSkipAllThumbnailIo() =
        runBlocking {
            for ((image, url) in listOf(false to "zcode-artifact://text", false to "/local/text", true to "")) {
                val result =
                    loadAttachmentThumbnail(
                        isImage = image,
                        url = url,
                        readAttachment = { _, _ -> error("unexpected read") },
                        decodeFile = { error("unexpected file decode") },
                        decodeBytes = { error("unexpected artifact decode") },
                    )
                assertNull(result)
            }
        }

    @Test
    fun cancelledRowKeepsItsSlotUntilTheReadFinishes() =
        runBlocking {
            val pending = ArrayDeque<(Boolean, ByteArray?) -> Unit>()
            var decoded = 0
            val jobs =
                List(3) { index ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        loadAttachmentThumbnail(
                            isImage = true,
                            url = "zcode-artifact://$index",
                            readAttachment = { _, callback -> pending.addLast(callback) },
                            decodeFile = { error("unexpected file decode") },
                            decodeBytes = {
                                decoded++
                                null
                            },
                        )
                    }
                }
            try {
                assertEquals(2, pending.size)
                jobs.first().cancel()
                yield()
                assertEquals(2, pending.size)
                pending.removeFirst()(true, byteArrayOf(1))
                jobs.first().join()
                yield()
                assertEquals(0, decoded)
                assertEquals(2, pending.size)
                pending.removeFirst()(true, byteArrayOf(2))
                pending.removeFirst()(false, null)
                jobs.joinAll()
                assertEquals(1, decoded)
            } finally {
                jobs.forEach { it.cancel() }
                while (pending.isNotEmpty()) pending.removeFirst()(false, null)
            }
        }
}
