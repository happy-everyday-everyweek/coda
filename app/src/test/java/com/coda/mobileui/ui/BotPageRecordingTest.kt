package com.coda.mobileui.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import com.coda.mobileui.core.AsrTester
import com.coda.mobileui.personal.CodaBotMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** 手动交付转写任务，不依赖麦克风、网络或真实线程池的饱和时机。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BotPageRecordingTest {
    private lateinit var state: BotPageState
    private val jobs = mutableListOf<() -> Unit>()
    private val files = mutableListOf<File>()
    private var submit: (() -> Unit) -> Boolean = jobs::add
    private var canRecord = true
    private var cancellations = 0
    private var result: AsrTester.Result = AsrTester.Result.Fail("识别失败")

    @Before
    fun setUp() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        state =
            BotPageState(
                host = host,
                openDocument = {},
                startRecording = {
                    if (!canRecord) {
                        null
                    } else {
                        val wav = File.createTempFile("bot-", ".wav", host.cacheDir)
                        files.add(wav)
                        BotPageState.Recording(
                            stop = { wav },
                            cancel = {
                                cancellations++
                                wav.delete()
                            },
                        )
                    }
                },
                submitAsr = { submit(it) },
                transcribe = { result },
                recordingExecutor = { it.run() },
            )
        state.input = "草稿"
    }

    @After
    fun tearDown() {
        state.close()
        files.forEach { it.delete() }
    }

    private fun recordAndStop() {
        state.startVoiceInput()
        assertTrue(state.recording)
        state.startVoiceInput()
        assertFalse(state.recording)
    }

    @Test
    fun defaultRecorderStartsStopsAndCancelsOnOneNonUiWorker() {
        val main = Thread.currentThread()
        val stopped = CountDownLatch(1)
        val startedAgain = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val threads = mutableListOf<Thread>()
        val voice =
            BotPageState(
                host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get(),
                openDocument = {},
                startRecording = {
                    threads += Thread.currentThread()
                    if (threads.size > 1) startedAgain.countDown()
                    BotPageState.Recording(
                        stop = {
                            threads += Thread.currentThread()
                            stopped.countDown()
                            null
                        },
                        cancel = {
                            threads += Thread.currentThread()
                            cancelled.countDown()
                        },
                    )
                },
            )
        try {
            voice.startVoiceInput()
            voice.startVoiceInput()
            assertTrue(stopped.await(5, TimeUnit.SECONDS))
            assertNotSame(main, threads.first())
            // 暂离时 stop 结果可能仍在路上，不得污染第二轮。
            voice.onHostPause()
            shadowOf(Looper.getMainLooper()).idle()
            voice.startVoiceInput()
            assertTrue(startedAgain.await(5, TimeUnit.SECONDS))
            voice.onHostPause()
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertEquals(4, threads.size)
            threads.forEach { assertSame(threads.first(), it) }
        } finally {
            voice.close()
        }
    }

    @Test
    fun leavingWhileStartOrStopIsInFlightReleasesEachAttemptAndNeverSubmits() {
        val worker = ArrayDeque<Runnable>()
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        var leaveOnStart = true
        lateinit var voice: BotPageState
        voice =
            BotPageState(
                host = host,
                openDocument = {},
                recordingExecutor = { worker.addLast(it) },
                startRecording = {
                    val wav = File.createTempFile("voice", ".wav", host.cacheDir)
                    files.add(wav)
                    if (leaveOnStart) voice.onHostPause()
                    BotPageState.Recording(
                        stop = {
                            voice.close()
                            wav
                        },
                        cancel = {
                            cancellations++
                            wav.delete()
                        },
                    )
                },
                submitAsr = jobs::add,
            )
        voice.startVoiceInput()
        worker.removeFirst().run()
        assertFalse(voice.recording)
        leaveOnStart = false
        voice.startVoiceInput()
        while (worker.isNotEmpty()) worker.removeFirst().run()
        assertTrue(voice.recording)
        assertEquals(1, cancellations)
        assertFalse(files.first().exists())
        assertTrue(files.last().exists())
        voice.startVoiceInput()
        while (worker.isNotEmpty()) worker.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        assertTrue(jobs.isEmpty())
        assertFalse(files.last().exists())
        assertNull(voice.recognizerRequest)
        assertEquals(1, cancellations)
    }

    @Test
    fun closeBeforeWorkerStartsNeverOpensMicOrRequestsSystemSpeech() {
        val worker = ArrayDeque<Runnable>()
        var starts = 0
        val voice =
            BotPageState(
                host = Robolectric.buildActivity(ComponentActivity::class.java).setup().get(),
                openDocument = {},
                recordingExecutor = { worker.addLast(it) },
                startRecording = {
                    starts++
                    null
                },
            )
        voice.startVoiceInput()
        voice.close()
        while (worker.isNotEmpty()) worker.removeFirst().run()
        assertEquals(0, starts)
        assertNull(voice.recognizerRequest)
    }

    @Test
    fun failureOfStoppedAWhileBIsRecordingDoesNotLaunchOrCancelB() {
        recordAndStop()
        state.startVoiceInput()
        val toasts = ShadowToast.shownToastCount()
        jobs.removeAt(0).invoke() // A 失败；真实系统识别器一旦打开，宿主会收到 ON_PAUSE。
        state.launchPendingRecognizer { state.onHostPause() }
        assertEquals(toasts, ShadowToast.shownToastCount())
        assertEquals(0, cancellations)
        assertTrue(state.recording)
        assertFalse(files.first().exists())
        assertTrue(files.last().exists())
        assertEquals("草稿", state.input)

        state.startVoiceInput() // B 仍然可以正常结束并转写。
        result = AsrTester.Result.Ok("B", "test", 1)
        jobs.single().invoke()
        assertEquals("草稿 B", state.input)
    }

    @Test
    fun rejectedSubmissionDeletesOnlyItsWavAndAllowsManualRetry() {
        val quote = CodaBotMessage(fromUser = false, text = "引用")
        state.quoteReply(quote)
        submit = { false }
        recordAndStop()
        assertFalse(files.single().exists())
        assertTrue(jobs.isEmpty())
        assertNull(state.recognizerRequest)
        assertEquals("草稿", state.input)
        assertEquals(quote, state.pendingReply)
        assertEquals("语音识别正忙，请稍后重新录音", ShadowToast.getTextOfLatestToast())

        submit = jobs::add
        recordAndStop()
        state.input = "编辑后的草稿"
        result = AsrTester.Result.Ok("  重试  ", "test", 1)
        jobs.single().invoke()
        assertEquals("编辑后的草稿 重试", state.input)
        assertEquals(quote, state.pendingReply)
        assertFalse(files.last().exists())
    }

    @Test
    fun rejectionAfterNewStartCannotCancelOrNotifyOverNewGeneration() {
        submit = {
            state.startVoiceInput()
            false
        }
        state.startVoiceInput()
        state.startVoiceInput()
        assertTrue(state.recording)
        assertFalse(files.first().exists())
        assertTrue(files.last().exists())
        assertEquals("正在录音，再点一下结束", ShadowToast.getTextOfLatestToast())
        assertEquals("草稿", state.input)
    }

    @Test
    fun lateSuccessCannotAppendAfterNewerSuccessOrPageClose() {
        recordAndStop()
        recordAndStop()
        result = AsrTester.Result.Ok("B", "test", 1)
        jobs.removeAt(1).invoke()
        result = AsrTester.Result.Ok("A", "test", 1)
        jobs.removeAt(0).invoke()
        assertEquals("草稿 B", state.input)

        recordAndStop()
        // 转写已完成、结果正在等主线程时关页：代际检查必须放在 UI 回调内。
        val job = jobs.removeAt(0)
        val task = FutureTask { job() }
        Thread(task).start()
        task.get(5, TimeUnit.SECONDS)
        state.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("草稿 B", state.input)
        assertTrue(files.none { it.exists() })
    }

    @Test
    fun newStartInvalidatesFallbackBetweenFailureAndComposeLaunch() {
        recordAndStop()
        jobs.removeAt(0).invoke()
        assertNotNull(state.recognizerRequest)
        state.startVoiceInput()
        state.launchPendingRecognizer { error("不应启动过期的系统识别器") }
        assertTrue(state.recording)
        state.onHostPause()
        assertFalse(state.recording)
        assertEquals(1, cancellations)
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        assertTrue(jobs.isEmpty())
    }

    @Test
    fun timeoutCanLaunchFallbackButItsLateResultCannotEditAnActiveRecording() {
        state.startVoiceInput()
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        assertFalse(state.recording)
        jobs.single().invoke()
        var launched = false
        state.launchPendingRecognizer { launched = true }
        assertTrue(launched)

        state.startVoiceInput()
        state.handleVoiceResult("过期")
        assertTrue(state.recording)
        assertEquals("草稿", state.input)
    }

    @Test
    fun lateSystemResultCannotBeRelabeledByAnotherFallbackAndCancelAllowsRetry() {
        canRecord = false
        var launches = 0
        state.startVoiceInput()
        state.launchPendingRecognizer { launches++ }
        state.startVoiceInput()
        state.launchPendingRecognizer { launches++ }
        assertEquals(1, launches)
        state.handleVoiceResult("过期")
        assertEquals("草稿", state.input)

        state.startVoiceInput()
        state.launchPendingRecognizer { launches++ }
        state.handleVoiceResult("")
        state.startVoiceInput()
        state.launchPendingRecognizer { launches++ }
        state.handleVoiceResult("有效")
        state.handleVoiceResult("重复")
        assertEquals(3, launches)
        assertEquals("草稿 有效", state.input)
    }
}
