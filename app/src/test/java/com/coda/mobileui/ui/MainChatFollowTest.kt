package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.coda.mobileui.core.StreamProjection
import com.coda.mobileui.core.ZMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MainChatFollowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val ui = MainUiState()
    private val list = LazyListState()
    private val owner = StreamProjection()
    private var enabled by mutableStateOf(true)
    private var attached by mutableStateOf(true)
    private var height by mutableStateOf(200.dp)
    private var staleKeys by mutableStateOf(false)
    private var current = true
    private var published by mutableStateOf(history())
    private var displayed by mutableStateOf(published)

    private fun history(
        sid: String = "A",
        stream: StreamProjection = owner,
        duplicate: Boolean = false,
        todos: Boolean = false,
        footer: Boolean = false,
    ): ChatListModel {
        val rows = MutableList(40) { ZMessage("id-$it", "user") }
        if (duplicate) rows[38] = ZMessage("id-39", "user")
        rows += ZMessage("tall", "assistant")
        return ChatListModel(sid, stream, chatRows(sid, rows), todos, footer)
    }

    // 发布与实际测量用两个独立时钟推进。保留真实 LazyColumn 的 key、contentType 和滚动行为。
    private fun show() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            if (!attached) return@setContent
            MainChatFollow(list, ui, ui.scrollToBottom, published, enabled, 0) { current }
            val model = displayed
            val wrongKeys = staleKeys
            LazyColumn(Modifier.height(height), state = list) {
                items(
                    model.rows,
                    key = { if (wrongKeys) "foreign:${it.key}" else it.key },
                    contentType = { model.contentType(it.message.role) },
                ) {
                    Spacer(Modifier.fillMaxWidth().height(if (it.message.id == "tall") 800.dp else 48.dp))
                }
                if (model.hasTodos) {
                    item(key = "todos", contentType = model.contentType("todos")) { Spacer(Modifier.height(96.dp)) }
                }
                if (model.hasFooter) {
                    item(key = "running-indicator", contentType = model.contentType("running")) { Spacer(Modifier.height(36.dp)) }
                }
            }
        }
        rule.mainClock.advanceTimeBy(96)
    }

    private fun update(change: () -> Unit) {
        rule.runOnIdle {
            change()
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeBy(96)
        rule.waitForIdle()
    }

    private fun request() {
        ui.scrollToBottom++
        ui.followRevision++
    }

    private fun assertBottom(key: String) {
        rule.runOnIdle {
            assertEquals(
                key,
                list.layoutInfo.visibleItemsInfo
                    .last()
                    .key,
            )
            assertFalse(list.canScrollForward)
        }
    }

    @Test
    fun emptyLayoutAndRevisionRestartsKeepRequestUntilFirstMeasuredTarget() {
        published = ChatListModel("A", owner, emptyList(), false, false)
        displayed = published
        show()
        update { request() }
        update {
            published = history(duplicate = true)
            ui.revision++
        }
        assertEquals("message:A:2:id-39", published.lastUserKey)
        update { ui.streamRevision++ }
        update { ui.revision++ }
        assertEquals(0, list.layoutInfo.totalItemsCount)
        // 末项在等待期间改变，不能沿用原先的消息下标。
        update { published = history(duplicate = true, todos = true, footer = true) }
        update { displayed = published }
        assertBottom("running-indicator")
    }

    @Test
    fun equalSizeAndIdenticalVisibleKeysDoNotProveNewTailWasMeasured() {
        show()
        update {
            published = history(duplicate = true)
            request()
        }
        update { ui.streamRevision++ }
        assertEquals(0, list.firstVisibleItemIndex)
        update { displayed = published }
        assertBottom("message:A:1:tall")
        // 已确认的请求不能在另一次重组时把用户拉回去。
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        update { ui.revision++ }
        assertEquals(0, list.firstVisibleItemIndex)
    }

    @Test
    fun wrongVisibleKeysAndCollapsedViewportAreNotScrollReceipts() {
        staleKeys = true
        show()
        update { request() }
        assertEquals(0, list.firstVisibleItemIndex)
        update {
            height = 0.dp
            staleKeys = false
        }
        assertEquals(0, list.firstVisibleItemIndex)
        update { height = 200.dp }
        assertBottom("message:A:1:tall")
    }

    @Test
    fun successfulScrollUsesActualLastItemIncludingTallMessagesTodosAndFooter() {
        show()
        for ((model, last) in listOf(
            history() to "message:A:1:tall",
            history(todos = true) to "todos",
            history(todos = true, footer = true) to "running-indicator",
        )) {
            rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            update {
                published = model
                displayed = model
                request()
            }
            assertBottom(last)
        }
    }

    @Test
    fun changingSessionOwnerOrDuplicateOrdinalCannotRetargetTheRequest() {
        show()
        for (replacement in listOf(history(sid = "B"), history(stream = StreamProjection()), history(duplicate = true))) {
            val original = history()
            update {
                published = original
                request()
            }
            update {
                published = replacement
                displayed = replacement
                ui.revision++
            }
            assertEquals(0, list.firstVisibleItemIndex)
            update {
                published = original
                displayed = original
            }
            assertEquals(0, list.firstVisibleItemIndex)
        }
    }

    @Test
    fun firstMountAcceptsAlreadyPublishedRequestButRemountCannotReplayItInAnotherSession() {
        request()
        show()
        assertBottom("message:A:1:tall")
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        update { attached = false }
        update {
            published = history(sid = "B", stream = StreamProjection())
            displayed = published
            attached = true
        }
        assertEquals(0, list.firstVisibleItemIndex)
    }

    @Test
    fun lostLeaseBeforeRecompositionOrDisablingFollowCancelsEvenAfterReentry() {
        show()
        update {
            published = history()
            request()
        }
        update {
            current = false
            displayed = published
        }
        update {
            current = true
            ui.revision++
        }
        assertEquals(0, list.firstVisibleItemIndex)
        update {
            published = history()
            request()
        }
        update { enabled = false }
        update {
            enabled = true
            displayed = published
        }
        assertEquals(0, list.firstVisibleItemIndex)
    }

    @Test
    fun draggingBackWhileLayoutIsStaleCancelsPendingRequest() {
        show()
        val chat = rule.onNode(hasScrollToIndexAction())
        chat.performScrollToIndex(20)
        update {
            published = history(duplicate = true)
            request()
        }
        chat.performTouchInput {
            down(center)
            moveBy(Offset(0f, 80.dp.toPx()))
            moveBy(Offset.Zero, delayMillis = 250)
            up()
        }
        update { ui.streamRevision++ }
        val stoppedAt = list.firstVisibleItemIndex
        assertTrue(stoppedAt in 1..19)
        update { displayed = published }
        assertEquals(stoppedAt, list.firstVisibleItemIndex)
    }

    @Test
    fun suspendedThenCancelledScrollIsNotAcknowledgedUntilRetryReturns() =
        runTest {
            val request = SentRowScroll(published, list)
            val started = CompletableDeferred<Unit>()
            val job =
                launch {
                    request.perform {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }
            started.await()
            assertTrue(request.pending)
            job.cancelAndJoin()
            assertTrue(request.pending)
            var calls = 0
            request.perform { calls++ }
            assertFalse(request.pending)
            request.perform { calls++ }
            assertEquals(1, calls)
        }
}
