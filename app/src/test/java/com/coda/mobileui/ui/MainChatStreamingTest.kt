package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.coda.mobileui.ComposerDraft
import com.coda.mobileui.MainActivity
import com.coda.mobileui.R
import com.coda.mobileui.core.ZMessage
import com.coda.mobileui.core.ZPart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun longHistoryComposesOnlyVisibleRowsAndCanScrollToLastMessage() {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val old = host.zc.messages
        try {
            host.zc.messages = MutableList(500) { ZMessage("id-$it", "user").apply { parts += ZPart.Text("row-$it") } }
            composeRule.setContent { MainChatList(host, host.ui) }
            composeRule.onNodeWithText("row-499").assertDoesNotExist()
            composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(499)
            composeRule.onNodeWithText("row-499").assertExists()
            composeRule.onNodeWithText("row-0").assertDoesNotExist()
        } finally {
            host.zc.messages = old
        }
    }

    @Test
    fun streamingBodyGrowingByThreeLinesKeepsFollowingEvenWhenFooterLeavesViewport() =
        withRunningHistory { host, assistant ->
            val body = showTallAnswerAtBottom(host, assistant)
            // 两次约 66dp 的增量足以移走 36dp 的 footer；最后一批还会超过 200dp 阈值。
            for (lines in listOf(3, 3, 12)) {
                updateChat {
                    body.append("\nmore".repeat(lines))
                    host.ui.streamRevision++
                }
                composeRule.onNodeWithText("正在生成…", substring = true).assertIsDisplayed()
            }
        }

    @Test
    fun scrollingBackCancelsFollowUntilReturningTowardsTheOffscreenFooter() =
        withRunningHistory { host, assistant ->
            val body = showTallAnswerAtBottom(host, assistant)
            val footer = composeRule.onNodeWithText("正在生成…", substring = true)

            fun drag(distanceDp: Int) {
                composeRule.onNode(hasScrollToIndexAction()).performTouchInput {
                    down(center)
                    moveBy(Offset(0f, distanceDp.dp.toPx()))
                    moveBy(Offset.Zero, delayMillis = 250)
                    up()
                }
                composeRule.mainClock.advanceTimeBy(240)
            }

            drag(24)
            footer.assertIsDisplayed()
            updateChat {
                body.append("\none\ntwo\nthree")
                host.ui.streamRevision++
            }
            footer.assertIsNotDisplayed()

            // 用户向下滚回 200dp 内，生成行仍完全在视口外。
            drag(-30)
            footer.assertIsNotDisplayed()
            updateChat {
                body.append("\nfour\nfive\nsix")
                host.ui.streamRevision++
            }
            footer.assertIsDisplayed()
        }

    private fun updateChat(update: () -> Unit) {
        composeRule.runOnIdle {
            update()
            // 指示器离屏后不再有动画帧，手动时钟推进前先通知重组。
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(160)
    }

    private fun showTallAnswerAtBottom(
        host: MainActivity,
        assistant: ZMessage,
    ): StringBuilder {
        val body = StringBuilder("line\n".repeat(30) + "answer")
        host.liveText[assistant.id] = body
        composeRule.setContent { MainChatList(host, host.ui, Modifier.height(240.dp)) }
        composeRule.mainClock.advanceTimeBy(160)
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(host.zc.messages.size)
        composeRule.mainClock.advanceTimeBy(160)
        composeRule.onNodeWithText("正在生成…", substring = true).assertIsDisplayed()
        return body
    }

    @Test
    fun offscreenReasoningStopsWhenSnapshotCatchesUpBeforeReturningToRow() =
        withRunningHistory { host, assistant ->
            val start = System.currentTimeMillis() - 3500L
            host.reasoningStart[assistant.id] = start
            host.liveReasoning[assistant.id] = StringBuilder("live thought")
            composeRule.setContent { MainChatList(host, host.ui) }
            val clock = composeRule.mainClock
            clock.advanceTimeBy(160)
            val chat = composeRule.onNode(hasScrollToIndexAction())
            val thinking = composeRule.onNodeWithText(composeRule.activity.getString(R.string.reasoning_running))
            chat.performScrollToIndex(host.zc.messages.lastIndex)
            clock.advanceTimeBy(160)
            thinking.assertIsDisplayed()
            chat.performScrollToIndex(0)
            clock.advanceTimeBy(160)
            thinking.assertDoesNotExist()
            assertNull(host.reasoningDone[assistant.id])

            updateChat {
                val snapshot = ZMessage(assistant.id, "assistant").apply { parts += ZPart.Reasoning("live thought") }
                host.zc.messages =
                    host.zc.messages
                        .toMutableList()
                        .apply { this[lastIndex] = snapshot }
                host.ui.revision++
            }
            composeRule.onNodeWithText("row-0").assertIsDisplayed()
            composeRule.onNodeWithText("row-1").assertIsDisplayed()
            val doneAt = host.reasoningDone.getValue(assistant.id)
            clock.advanceTimeBy(3000)
            chat.performScrollToIndex(host.zc.messages.lastIndex)
            clock.advanceTimeBy(160)
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.reasoning_done)).assertIsDisplayed()
            composeRule.onNodeWithText(host.fmtDur(doneAt - start), useUnmergedTree = true).assertIsDisplayed()
            assertEquals(doneAt, host.reasoningDone[assistant.id])
        }

    private fun withRunningHistory(test: (MainActivity, ZMessage) -> Unit) {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val oldMessages = host.zc.messages
        val oldRunning = host.zc.running
        val running =
            host.zc.javaClass
                .getDeclaredField("running")
                .apply { isAccessible = true }
        composeRule.mainClock.autoAdvance = false
        try {
            running.setBoolean(host.zc, true)
            val assistant = ZMessage("tail", "assistant")
            // 相邻历史行刻意复用 id，覆盖同一快照内的 LazyColumn key 隔离。
            host.zc.messages =
                MutableList(60) { ZMessage("id-${it / 2}", "user").apply { parts += ZPart.Text("row-$it") } }.apply {
                    add(assistant)
                }
            test(host, assistant)
        } finally {
            host.zc.messages = oldMessages
            running.setBoolean(host.zc, oldRunning)
        }
    }

    @Test
    fun attachmentChipsFollowSubmittedBatchAndBothNewChatActions() {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val draft = host.ui.composerDraft
        val sent = ComposerDraft.Attachment("first", "/first", "first.txt", "text/plain", 10)
        val next = ComposerDraft.Attachment("next", "/next", "next.txt", "text/plain", 20)
        draft.attachments += sent
        composeRule.setContent { MainAttachChips(host, host.ui) }
        composeRule.onNodeWithText(sent.name).assertExists()

        composeRule.runOnIdle {
            val submission = requireNotNull(draft.beginSend("first", null))
            draft.attachments += next
            draft.finish(submission, true)
        }
        composeRule.onNodeWithText(sent.name).assertDoesNotExist()
        composeRule.onNodeWithText(next.name).assertExists()

        composeRule.runOnIdle { host.newChat() }
        composeRule.onNodeWithText(next.name).assertDoesNotExist()
        composeRule.runOnIdle {
            draft.attachments += next // 旧草稿的迟到回调不能让 chip 重新出现。
            host.ui.composerDraft.attachments += sent
        }
        composeRule.onNodeWithText(next.name).assertDoesNotExist()
        composeRule.onNodeWithText(sent.name).assertExists()
        composeRule.runOnIdle {
            host.ui.fullDrawer = true
            host.newChatFromFullDrawer()
        }
        composeRule.onNodeWithText(sent.name).assertDoesNotExist()
    }

    @Test
    fun reasoningTimerAndTapSurviveSnapshotHandoffToRunningTool() {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val message = ZMessage("handoff", "assistant")
        val oldMessages = host.zc.messages
        val oldRunning = host.zc.running
        val running =
            host.zc.javaClass
                .getDeclaredField("running")
                .apply { isAccessible = true }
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

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentThumbnailTest {
    @Test
    fun nonImagesAndEmptyUrlsSkipAllThumbnailIo() =
        runTest {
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

    private val reads = mutableMapOf<Int, (Boolean, ByteArray?) -> Unit>()
    private val decoded = mutableListOf<Int>()
    private val completed = mutableListOf<Int>()
    private val cancelled = mutableListOf<Int>()

    private suspend fun load(index: Int) {
        loadAttachmentThumbnail(
            isImage = true,
            url = "zcode-artifact://$index",
            readAttachment = { _, callback ->
                reads[index] = callback
                val cancel: () -> Unit = { cancelled += index }
                cancel
            },
            decodeFile = { error("unexpected file decode") },
            decodeBytes = {
                decoded += it.single().toInt()
                null
            },
        )
        completed += index
    }

    @Test
    fun cancellingRowsStopsReadsAndCancelledWaitersNeverRead() =
        runTest {
            val jobs = List(5) { index -> launch { load(index) } }
            runCurrent()
            assertEquals(listOf(0, 1), reads.keys.toList())
            jobs.take(3).forEach { it.cancel() }
            runCurrent()
            assertEquals(setOf(0, 1), cancelled.toSet())
            assertEquals(listOf(0, 1, 3, 4), reads.keys.toList())
            reads.getValue(0)(true, byteArrayOf(0))
            reads.getValue(1)(false, null)
            reads.getValue(3)(true, byteArrayOf(3))
            reads.getValue(3)(true, byteArrayOf(99))
            reads.getValue(4)(false, null)
            runCurrent()
            assertEquals(listOf(3), decoded)
            assertEquals(listOf(3, 4), completed)
        }

    @Test
    fun timeoutRecoversBothSlotsAndLateCallbacksCannotReleaseAgain() =
        runTest {
            val jobs = List(5) { index -> launch { load(index) } }
            runCurrent()
            advanceTimeBy(14_999)
            runCurrent()
            assertEquals(2, reads.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0, 1), completed)
            assertEquals(listOf(0, 1, 2, 3), reads.keys.toList())
            reads.getValue(0)(true, byteArrayOf(0))
            reads.getValue(1)(true, byteArrayOf(1))
            runCurrent()
            assertEquals(4, reads.size)
            reads.getValue(2)(true, byteArrayOf(2))
            runCurrent()
            assertEquals(5, reads.size)
            reads.getValue(3)(false, null)
            reads.getValue(4)(false, null)
            runCurrent()
            assertEquals(listOf(2), decoded)
            assertEquals(listOf(0, 1, 2, 3, 4), completed)
        }

    @Test
    fun alreadyCancelledRowDoesNotStartEvenWithAFreeSlot() =
        runTest {
            launch {
                cancel()
                load(0)
            }
            runCurrent()
            assertEquals(0, reads.size)
        }

    @Test
    fun synchronousFailureReturnsSlotAndLocalFilesUseOnlyFileDecoder() =
        runTest {
            val failure = IllegalStateException("read failed")
            val result =
                runCatching {
                    loadAttachmentThumbnail(
                        isImage = true,
                        url = "zcode-artifact://broken",
                        readAttachment = { _, _ -> throw failure },
                        decodeFile = { error("unexpected file decode") },
                        decodeBytes = { error("unexpected artifact decode") },
                    )
                }
            assertEquals(failure.message, result.exceptionOrNull()?.message)
            launch { load(0) }
            runCurrent()
            var decodedFile: String? = null
            loadAttachmentThumbnail(
                isImage = true,
                url = "/local/image",
                readAttachment = { _, _ -> error("unexpected read") },
                decodeFile = {
                    decodedFile = it
                    null
                },
                decodeBytes = { error("unexpected artifact decode") },
            )
            assertEquals("/local/image", decodedFile)
            assertEquals(0L, testScheduler.currentTime)
            reads.getValue(0)(false, null)
        }
}
