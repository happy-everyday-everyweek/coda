package com.coda.mobileui.workspace

import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.MotionEvent
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextRange
import com.coda.mobileui.core.ArchiveKit
import com.coda.mobileui.ui.ComposeCodaSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowActivity
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h873dp-mdpi")
class WorkspaceEdgeTest {
    @get:Rule
    val folder = TemporaryFolder()

    // 直接控制 Compose 的帧时钟和倍率，不依赖 Robolectric 的 Settings 观察者或主线程帧调度。
    private val scale =
        object : MotionDurationScale {
            override var scaleFactor = 1f
        }

    @OptIn(ExperimentalTestApi::class)
    @get:Rule
    val compose = createEmptyComposeRule(effectContext = scale)

    private lateinit var controller: ActivityController<WorkspaceActivity>
    private val host get() = controller.get()
    private val exiting get() = ReflectionHelpers.getField<State<Boolean>>(host, "exiting\$delegate").value
    private val overview get() = ReflectionHelpers.getField<State<Boolean>>(host, "overviewVisible\$delegate").value
    private var time = 1_000L
    private var start = time

    @Implements(Activity::class)
    class FinishCounter : ShadowActivity() {
        var calls = 0

        @Implementation
        override fun finish() {
            calls++
            super.finish()
        }
    }

    @Before
    fun launch() {
        val intent = WorkspaceActivity.intent(RuntimeEnvironment.getApplication(), folder.root.absolutePath)
        controller = Robolectric.buildActivity(WorkspaceActivity::class.java, intent)
        val worker = PausedExecutorService()
        ReflectionHelpers.setField(host, "worker", worker)
        ReflectionHelpers.setField(host, "envState", 1)
        controller.create().start().resume()
        host.awaitWorkspaceStart()
        worker.runAll()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun destroy() {
        controller.pause().stop().destroy()
    }

    private fun touch(
        action: Int,
        x: Float,
        y: Float = 150f,
    ) {
        time += 16
        if (action == MotionEvent.ACTION_DOWN) start = time
        val event = MotionEvent.obtain(start, time, action, x, y, 0)
        try {
            host.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun secondPointer() {
        val fingers = Array(2) { MotionEvent.PointerProperties().apply { id = it } }
        val points =
            Array(2) {
                MotionEvent.PointerCoords().apply {
                    x = 100f + it
                    y = 150f
                }
            }
        for (action in listOf(MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP)) {
            time += 16
            val code = action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            val event = MotionEvent.obtain(start, time, code, 2, fingers, points, 0, 0, 1f, 1f, 0, 0, 0, 0)
            host.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    private fun swipe(beforeUp: () -> Unit = {}) {
        touch(MotionEvent.ACTION_DOWN, 1f)
        touch(MotionEvent.ACTION_MOVE, 110f)
        beforeUp()
        touch(MotionEvent.ACTION_UP, 130f)
    }

    @Test
    fun retractionReverseFlingVerticalCancelAndMultiplePointersNeverNavigate() {
        for ((x, y) in listOf(1f to 150f, 103f to 150f, 120f to 340f)) {
            touch(MotionEvent.ACTION_DOWN, 1f)
            touch(MotionEvent.ACTION_MOVE, 110f)
            touch(MotionEvent.ACTION_UP, x, y)
            assertFalse("release: $x,$y", exiting)
        }
        touch(MotionEvent.ACTION_DOWN, 1f)
        touch(MotionEvent.ACTION_MOVE, 110f)
        touch(MotionEvent.ACTION_CANCEL, 110f)
        assertFalse(exiting)
        swipe { secondPointer() }
        assertFalse(exiting)
        touch(MotionEvent.ACTION_DOWN, 1f)
        secondPointer()
        touch(MotionEvent.ACTION_MOVE, 110f)
        touch(MotionEvent.ACTION_UP, 130f)
        assertFalse(exiting)
        swipe()
        assertTrue(exiting)
    }

    @Test
    fun overlayAndPageOwnersVetoSwipesAndBackResolvesExactlyOneLayer() {
        val overviewPage = host.activePage()
        host.openPage(WorkspaceTabs.GIT)
        val git = host.activePage()
        val pages = ReflectionHelpers.getField<GitDetailPages>(git, "pages")
        pages.open("detail")
        ReflectionHelpers.callInstanceMethod<Unit>(host, "showOverview")
        swipe()
        assertTrue(overview)
        assertFalse(exiting)
        host.onBackPressedDispatcher.onBackPressed()
        assertFalse(overview)
        swipe()
        assertTrue(pages.isOpen)
        assertFalse(exiting)
        host.onBackPressedDispatcher.onBackPressed()
        assertFalse(pages.isOpen)
        ReflectionHelpers.getField<GitCanvasState>(git, "canvas").onTransform(50f, 60f, 0f, 0f, 2f)
        swipe()
        assertFalse(exiting)
        assertSame(git, host.activePage())
        host.onBackPressedDispatcher.onBackPressed()
        assertSame(overviewPage, host.activePage())
        host.openPage(WorkspaceTabs.TERMINAL)
        swipe()
        assertEquals(WorkspaceTabs.TERMINAL, host.activePage()?.kind)
        assertFalse(exiting)
        host.onBackPressedDispatcher.onBackPressed()
        assertSame(overviewPage, host.activePage())
        val sheet = ComposeCodaSheet(host).title("test")
        swipe { sheet.show() }
        swipe()
        assertTrue(sheet.isShowing)
        assertFalse(exiting)
        host.onBackPressedDispatcher.onBackPressed()
        assertFalse(sheet.isShowing)
        swipe() // the closing sheet is still attached
        assertFalse(exiting)
    }

    @Test
    fun edgeUsesHistoryBeforeExitAndCannotCrossAnActivePageChange() {
        host.openPage(WorkspaceTabs.FILES)
        val files = host.activePage()
        host.openPage(WorkspaceTabs.OVERVIEW)
        swipe()
        assertSame(files, host.activePage())
        assertFalse(exiting)
        host.openPage(WorkspaceTabs.OVERVIEW)
        swipe { host.openPage(WorkspaceTabs.GIT) }
        assertEquals(WorkspaceTabs.GIT, host.activePage()?.kind)
        assertFalse(exiting)
    }

    @Test
    fun archiveAndEditorSelectionKeepTheGesture() {
        host.openPage(WorkspaceTabs.FILES)
        val page = host.activePage() as FilesPage
        val pane = ReflectionHelpers.getField<State<Any>>(page, "leftTarget\$delegate").value
        val archive = folder.newFile("archive.zip")
        val source =
            FilesPage::class.java.declaredClasses
                .single { it.simpleName == "FileTarget" }
                .declaredConstructors
                .single()
                .apply { isAccessible = true }
                .newInstance(pane, archive)
        FilesPage::class.java.declaredMethods.single { it.name == "enterArchive" }.apply {
            isAccessible = true
            invoke(page, source, ArchiveKit.Kind.ZIP)
        }
        assertEquals(archive.absolutePath, page.subtitle())
        swipe()
        assertEquals(archive.absolutePath, page.subtitle())
        assertFalse(exiting)
        host.onBackPressedDispatcher.onBackPressed()
        assertEquals(folder.root.absolutePath, page.subtitle())
        assertSame(page, host.activePage())
        host.openReadOnlyEditor("a", "selected")
        val editor = host.activePage()
        val text = ReflectionHelpers.getField<State<TextFieldState>>(editor, "editorText\$delegate").value
        text.edit { selection = TextRange(1, 4) }
        swipe()
        assertEquals(TextRange(1, 4), text.selection)
        assertSame(editor, host.activePage())
        assertFalse(exiting)
    }

    @Test
    fun backgroundDirtyEditorRequiresConfirmationEvenForAnEdgeExit() {
        val file = folder.newFile("draft")
        host.openEditor(file.absolutePath, preview = false, prefetched = EditorContent("", Charsets.UTF_8, false, "v1"))
        (host.activePage() as EditorPage).restoreEditorDraft(Bundle().apply { putString("text", "unsaved") })
        host.openPage(WorkspaceTabs.OVERVIEW)
        ReflectionHelpers.getField<ArrayDeque<String>>(host, "history").clear()
        swipe()
        assertTrue(ComposeCodaSheet.hasAttachedOverlay(host))
        val count = (host.window.decorView as android.view.ViewGroup).childCount
        swipe()
        assertEquals(count, (host.window.decorView as android.view.ViewGroup).childCount)
        assertFalse(exiting)
        assertFalse(host.isFinishing)
    }

    // 返回由 Activity 直接写入快照。0× 入场结束后可能已经没有待绘制的帧，不能依赖
    // 全局写观察者恰好在下一帧前唤醒重组。先派发变更，再逐帧同步 Compose 与主 Looper。
    private fun advanceFrame() {
        val clock = compose.mainClock
        val before = clock.currentTime
        Snapshot.sendApplyNotifications()
        clock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(clock.currentTime - before))
    }

    private fun advanceAnimationBy(millis: Long) {
        val end = compose.mainClock.currentTime + millis
        while (compose.mainClock.currentTime < end) advanceFrame()
    }

    @Test
    @Config(shadows = [FinishCounter::class])
    fun doubleDurationScaleWaitsForExitCompletionEvenWhenEntranceWasInterrupted() {
        scale.scaleFactor = 2f
        compose.mainClock.autoAdvance = false
        controller.visible()
        advanceAnimationBy(120)
        swipe()
        assertTrue(exiting)
        host.onBackPressedDispatcher.onBackPressed()
        advanceAnimationBy(460)
        val counter = shadowOf(host) as FinishCounter
        assertEquals(0, counter.calls)
        advanceAnimationBy(128)
        assertEquals(1, counter.calls)
        advanceAnimationBy(600)
        assertEquals(1, counter.calls)
    }

    @Test
    @Config(shadows = [FinishCounter::class])
    fun zeroScaleBackFinishesOnTheNextFramesJustOnce() {
        scale.scaleFactor = 0f
        compose.mainClock.autoAdvance = false
        controller.visible()
        advanceAnimationBy(100)
        host.onBackPressedDispatcher.onBackPressed()
        swipe()
        assertTrue(exiting)
        val counter = shadowOf(host) as FinishCounter
        assertEquals(0, counter.calls)
        repeat(3) { advanceFrame() }
        assertEquals(1, counter.calls)
        advanceAnimationBy(600)
        assertEquals(1, counter.calls)
    }
}
