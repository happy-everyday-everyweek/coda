package com.coda.mobileui.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class BotAttachmentCleanupUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun requiresConfirmationAndCancelDoesNothing() {
        var calls = 0
        compose.setContent { BotAttachmentCleanupButton { calls++ } }
        compose.onNodeWithText("清理附件").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(0, calls) }
        compose.onNodeWithText("清理附件").performClick()
        compose.onNodeWithText("立即清理").performClick()
        compose.runOnIdle { assertEquals(1, calls) }
    }
}
