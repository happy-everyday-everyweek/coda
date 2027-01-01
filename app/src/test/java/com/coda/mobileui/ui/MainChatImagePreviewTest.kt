package com.coda.mobileui.ui

import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Looper
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import com.coda.mobileui.MainActivity
import com.coda.mobileui.core.ImagePreviewKey
import com.coda.mobileui.core.ImageSource
import com.coda.mobileui.core.SessionSwitchGuard
import com.coda.mobileui.core.ZController
import com.coda.mobileui.core.ZMessage
import com.coda.mobileui.core.ZPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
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
internal abstract class ChatPreviewFixture {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    protected val host by lazy { Robolectric.buildActivity(MainActivity::class.java).get() }
    protected val ui get() = host.ui
    protected val controller get() = host.zc
    protected val selected =
        ZPart.FilePart(
            "photo.png",
            "image/png",
            "",
            33,
            4,
            5,
            false,
            imageSource = inline("QUJD"),
            sessionId = "A",
            messageId = "msg",
            partIndex = 7,
        )

    protected fun inline(payload: String): ImageSource.Inline {
        val prefix = "data:image/png;base64,"
        return ImageSource.Inline(prefix + payload, prefix.length)
    }

    protected fun field(name: String) = ZController::class.java.getDeclaredField(name).apply { isAccessible = true }

    protected fun bind(sid: String) {
        (field("switchGuard").get(controller) as SessionSwitchGuard).begin(sid)
        field("currentSessionId").set(controller, sid)
        field("cacheOnly").setBoolean(controller, true)
    }

    protected fun message(vararg files: ZPart.FilePart) = ZMessage(files.first().messageId, "user").apply { parts.addAll(files) }

    @Before
    fun setUp() {
        // 走真实 imagePreviewKey，建立只读租约但不启动内核或异步读盘。
        bind("A")
        controller.messages = mutableListOf(message(selected))
    }

    protected class Request(
        val file: ZPart.FilePart,
        val key: ImagePreviewKey,
        val targetPx: Int,
        val job: Job,
    ) {
        val reply = CompletableDeferred<Bitmap?>()
    }

    protected val requests = mutableListOf<Request>()

    protected suspend fun load(
        file: ZPart.FilePart,
        key: ImagePreviewKey,
        targetPx: Int,
    ): Bitmap? {
        assertSame(Looper.getMainLooper(), Looper.myLooper())
        assertEquals(controller.imagePreviewKey(file), key)
        val request = Request(file, key, targetPx, currentCoroutineContext().job)
        requests += request
        return request.reply.await()
    }

    protected fun update(block: () -> Unit) {
        rule.runOnIdle(block)
        rule.waitForIdle()
    }

    protected fun bitmap() = Bitmap.createBitmap(4, 5, Bitmap.Config.ARGB_8888)

    @Suppress("FunctionName")
    @Composable
    protected fun Preview() {
        ui.previewImage?.let { MainImagePreview(host, ui, it, ::load) }
    }

    protected fun showPreview() {
        host.openImagePreview(selected)
        rule.setContent { Preview() }
    }
}

internal class AttachmentThumbnailTest : ChatPreviewFixture() {
    @Test
    fun inlineThumbnailUsesControllerKeyAnd128PixelsThenOpensTheSameImage() {
        rule.setContent {
            MainAttachmentRow(host, selected, ui.revision, ::load)
            Preview()
        }
        val row = requests.single()
        assertSame(selected, row.file)
        assertEquals(128, row.targetPx)
        update { row.reply.complete(bitmap()) }
        rule.onNodeWithText(selected.filename).assertHasClickAction().performClick()
        rule.waitForIdle()
        assertEquals(2, requests.size)
        assertEquals(row.key, requests.last().key)
        assertSame(selected, ui.previewImage)
    }

    @Test
    fun missingKeyKeepsAPlaceholderAndDismissesAnInvalidPreviewWithoutLoading() {
        val invalid = selected.copy(imageSource = null)
        controller.messages = mutableListOf(message(invalid))
        host.openImagePreview(invalid)
        rule.setContent {
            MainAttachmentRow(host, invalid, ui.revision, ::load)
            Preview()
        }
        rule.onNodeWithText(invalid.filename).assertIsDisplayed().assertHasNoClickAction()
        rule.onNodeWithText("33 B · 4×5").assertIsDisplayed()
        assertNull(ui.previewImage)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun nonImageRetainsFilenameAndSizeWithoutPreviewEvenIfItHasASource() {
        val text = selected.copy(filename = "notes.txt", mime = "text/plain", url = "/tmp/notes.txt")
        rule.setContent { MainAttachmentRow(host, text, ui.revision, ::load) }
        rule.onNodeWithText(text.filename).assertIsDisplayed().assertHasNoClickAction()
        rule.onNodeWithText("33 B").assertIsDisplayed()
        assertTrue(requests.isEmpty())
    }

    @Test
    fun thumbnailRefreshOnlyRestartsForAChangedKeyAndInvalidationDisablesClick() {
        rule.setContent { MainAttachmentRow(host, selected, ui.revision, ::load) }
        val first = requests.single()
        update { ui.revision++ }
        assertEquals(1, requests.size)
        update {
            bind("A")
            ui.revision++
        }
        assertTrue(first.job.isCancelled)
        assertNotEquals(first.key, requests.last().key)
        update {
            bind("B")
            ui.revision++
        }
        assertEquals(2, requests.size)
        assertTrue(requests.last().job.isCancelled)
        rule.onNodeWithText(selected.filename).assertHasNoClickAction()
    }

    @Test
    fun loaderCancellationIsNotSwallowedOrReportedAsAnUnavailableImage() {
        rule.setContent { MainAttachmentRow(host, selected, ui.revision, ::load) }
        val request = requests.single()
        update { request.reply.completeExceptionally(CancellationException("lease expired")) }
        assertTrue(request.job.isCancelled)
        rule.onNodeWithText("图片不可用", substring = true).assertDoesNotExist()
    }

    @Test
    fun cancellingQueuedAndVisibleRowsReleasesControllerSlots() {
        val files = List(5) { selected.copy(partIndex = it) }
        controller.messages = mutableListOf(message(*files.toTypedArray()))
        var visible by mutableStateOf(files)
        val decoder = field("previewDecoder").get(controller) as Mutex
        val slots = field("previewSlots").get(controller) as Semaphore
        assertTrue(decoder.tryLock())
        try {
            rule.setContent {
                Column {
                    visible.forEach { file -> key(file.partIndex) { MainAttachmentRow(host, file, ui.revision) } }
                }
            }
            assertEquals(0, slots.availablePermits)
            update { visible = files.takeLast(2) }
            assertEquals(0, slots.availablePermits)
            update { visible = emptyList() }
            assertEquals(2, slots.availablePermits)
        } finally {
            decoder.unlock()
        }
    }
}

internal class MainChatImagePreviewTest : ChatPreviewFixture() {
    @Test
    fun unavailableResultIsNotLeftLoadingInEitherView() {
        host.openImagePreview(selected)
        rule.setContent {
            MainAttachmentRow(host, selected, ui.revision, ::load)
            Preview()
        }
        assertEquals(2, requests.size)
        update { requests.forEach { it.reply.complete(null) } }
        rule.onNodeWithText("33 B · 4×5 · 图片不可用").assertExists()
        rule.onNodeWithText("图片不可用，可能已过期或未妥善保存").assertIsDisplayed()
        rule.onNodeWithText("正在加载图片…").assertDoesNotExist()
    }

    @Suppress("DEPRECATION")
    private fun screen(
        width: Int,
        height: Int,
    ): Resources {
        val base = rule.activity.resources
        val metrics =
            DisplayMetrics().apply {
                setTo(base.displayMetrics)
                widthPixels = width
                heightPixels = height
            }
        // Robolectric 会用模拟设备尺寸重写传给 Resources 构造器的像素值。
        return object : Resources(base.assets, base.displayMetrics, base.configuration) {
            override fun getDisplayMetrics(): DisplayMetrics = metrics
        }
    }

    @Test
    fun resizingResetsFullscreenBitmapAndUsesLargerDisplayEdge() {
        var resources by mutableStateOf(screen(360, 640))
        host.openImagePreview(selected)
        rule.setContent { CompositionLocalProvider(LocalResources provides resources) { Preview() } }
        assertEquals(640, requests.single().targetPx)
        update { requests.single().reply.complete(bitmap()) }
        rule.onNodeWithContentDescription(selected.filename).assertIsDisplayed()
        update { resources = screen(920, 410) }
        assertEquals(listOf(640, 920), requests.map { it.targetPx })
        rule.onNodeWithContentDescription(selected.filename).assertDoesNotExist()
        rule.onNodeWithText("正在加载图片…").assertIsDisplayed()
        update { resources = screen(930, 410) }
        assertTrue(requests[1].job.isCancelled)
        assertEquals(930, requests.last().targetPx)
    }

    @Test
    fun refreshRebindsByMessageAndPartIndexAndClosesIfThePartDisappears() {
        showPreview()
        update { requests.single().reply.complete(null) }
        val replacement = selected.copy(imageSource = inline("REVG"))
        update {
            controller.messages =
                mutableListOf(
                    message(selected.copy(messageId = "other")),
                    message(selected.copy(partIndex = 0), replacement),
                )
            ui.revision++
        }
        assertEquals(2, requests.size)
        assertSame(replacement, requests.last().file)
        assertSame(replacement, ui.previewImage)
        assertNotEquals(requests.first().key, requests.last().key)
        rule.onNodeWithText("正在加载图片…").assertIsDisplayed()
        update {
            controller.messages = mutableListOf(message(selected.copy(partIndex = 0)))
            ui.revision++
        }
        assertNull(ui.previewImage)
        assertTrue(requests.last().job.isCancelled)
    }

    @Test
    fun duplicateMessageIdsPreferTheOpenedPartAndFailClosedIfRefreshIsAmbiguous() {
        val other = selected.copy(imageSource = inline("R0hJ"))
        controller.messages = mutableListOf(message(other), message(selected))
        showPreview()
        assertSame(selected, requests.single().file)
        update {
            controller.messages = mutableListOf(message(other), message(selected.copy(imageSource = inline("REVG"))))
            ui.revision++
        }
        assertNull(ui.previewImage)
        assertTrue(requests.single().job.isCancelled)
    }

    @Test
    fun switchingSessionClosesAndCancelsInsteadOfFollowingTheSameIds() {
        showPreview()
        update {
            bind("B")
            controller.messages = mutableListOf(message(selected.copy(sessionId = "B")))
            ui.revision++
        }
        assertNull(ui.previewImage)
        assertTrue(requests.single().job.isCancelled)
        rule.onNodeWithText("正在加载图片…").assertDoesNotExist()
    }

    @Test
    fun staleLeaseCannotPublishEvenBeforeRecompositionAndNewerLeaseCancelsPendingLoad() {
        showPreview()
        val first = requests.single()
        update {
            bind("A")
            first.reply.complete(bitmap())
        }
        rule.onNodeWithText("正在加载图片…").assertIsDisplayed()
        update { ui.revision++ }
        val pending = requests.last()
        assertNotEquals(first.key, pending.key)
        update { ui.revision++ }
        assertEquals(2, requests.size)
        update {
            bind("A")
            ui.revision++
        }
        assertTrue(pending.job.isCancelled)
        val newest = requests.last()
        assertNotEquals(pending.key, newest.key)
        update { newest.reply.complete(bitmap()) }
        update { pending.reply.complete(null) }
        rule.onNodeWithContentDescription(selected.filename).assertIsDisplayed()
    }

    @Test
    fun offscreenRowsAndDismissedDialogsCancelBothEffects() {
        host.openImagePreview(selected)
        rule.setContent {
            LazyColumn(Modifier.height(100.dp)) {
                item { MainAttachmentRow(host, selected, ui.revision, ::load) }
                items(50) { Text("row-$it") }
            }
            Preview()
        }
        assertEquals(2, requests.size)
        rule.onNodeWithText("正在加载图片…").performClick()
        rule.waitForIdle()
        assertTrue(requests.single { it.targetPx != 128 }.job.isCancelled)
        assertTrue(requests.single { it.targetPx == 128 }.job.isActive)
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(45)
        rule.waitForIdle()
        assertTrue(requests.all { it.job.isCancelled })
    }

    @Test
    fun realChatAndDialogUseControllerSlotsAndReleaseBothOnExit() {
        // 在控制器真正的解码锁处挂起，验证两个默认入口，不依赖 IO 的完成顺序。
        val decoder = field("previewDecoder").get(controller) as Mutex
        val slots = field("previewSlots").get(controller) as Semaphore
        var attached by mutableStateOf(true)
        assertTrue(decoder.tryLock())
        try {
            rule.setContent {
                if (attached) {
                    MainChatList(host, ui)
                    ui.previewImage?.let { MainImagePreview(host, ui, it) }
                }
            }
            assertEquals(1, slots.availablePermits)
            rule.onNodeWithText(selected.filename).performClick()
            rule.waitForIdle()
            assertEquals(0, slots.availablePermits)
            update { attached = false }
            assertEquals(2, slots.availablePermits)
        } finally {
            decoder.unlock()
        }
    }
}
