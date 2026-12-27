package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.coda.mobileui.MainActivity
import com.coda.mobileui.core.ZMessage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
