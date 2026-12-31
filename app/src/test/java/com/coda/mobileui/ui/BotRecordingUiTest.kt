package com.coda.mobileui.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.coda.mobileui.core.AsrTester
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN-w360dp-h720dp-440dpi")
class BotRecordingUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var state: BotPageState
    private var cancelled = 0
    private val jobs = mutableListOf<() -> Unit>()
    private val worker = ArrayDeque<Runnable>()

    @Before
    fun setUp() {
        state =
            BotPageState(
                host = compose.activity,
                openDocument = {},
                startRecording = {
                    BotPageState.Recording(
                        stop = { File.createTempFile("voice", ".wav", compose.activity.cacheDir) },
                        cancel = { cancelled++ },
                    )
                },
                submitAsr = jobs::add,
                transcribe = { AsrTester.Result.Ok("听写", "test", 1) },
                recordingExecutor = { worker.addLast(it) },
            )
        compose.setContent { BotComposer(state) }
    }

    @After
    fun close() {
        state.close()
        while (worker.isNotEmpty()) worker.removeFirst().run()
        jobs.forEach { it() }
    }

    private fun typeWhileRecording() {
        compose.onNodeWithContentDescription("语音输入").performClick()
        compose.onNodeWithText("正在启动录音…").assertIsDisplayed()
        compose.runOnIdle { worker.removeFirst().run() }
        compose.onNode(hasSetTextAction()).performTextInput("草稿")
        compose.onNodeWithText("正在录音").assertIsDisplayed()
        compose.onNodeWithText("取消录音").assertIsDisplayed()
        compose.onNodeWithText("停止并转写").assertIsDisplayed()
        compose.onNodeWithContentDescription("发送").assertDoesNotExist()
    }

    @Test
    fun typingDoesNotHideStopAndTranscriptionAppendsToDraft() {
        typeWhileRecording()
        compose.onNodeWithText("停止并转写").performClick()
        compose.onNodeWithText("正在停止录音…").assertIsDisplayed()
        compose.runOnIdle { worker.removeFirst().run() }
        compose.onNodeWithText("正在识别…").assertIsDisplayed()
        compose.runOnIdle { jobs.removeAt(0).invoke() }
        compose.onNodeWithContentDescription("发送").assertIsDisplayed()
        assertEquals("草稿 听写", state.input)
    }

    @Test
    fun cancelAfterTypingKeepsDraftAndNeverSubmits() {
        typeWhileRecording()
        compose.onNodeWithText("取消录音").performClick()
        compose.runOnIdle { worker.removeFirst().run() }
        compose.onNodeWithContentDescription("发送").assertIsDisplayed()
        assertEquals("草稿", state.input)
        assertEquals(1, cancelled)
        assertTrue(jobs.isEmpty())
    }
}
