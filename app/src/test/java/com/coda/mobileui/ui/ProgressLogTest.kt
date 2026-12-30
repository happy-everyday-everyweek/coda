package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [ProgressLog] 的滚动约束回归（#1114）。
 *
 * 进度即使出现在 ComposeCodaSheet 的内容区（外层已是 verticalScroll），内层再套一层
 * 无界高度的 verticalScroll 会在测量阶段直接抛 IllegalStateException；因此只有高度
 * 有界时才启用内层滚动。两条路径都要能渲染出日志行。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class ProgressLogTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun onlyRunningLogsPublishOneIndeterminateIndicator() {
        val state = ProgressLogState().apply { append("处理中") }
        rule.setContent { CodaTheme { ProgressLog(state) } }
        val indicators =
            rule.onAllNodes(
                SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate),
            )
        indicators.assertCountEquals(1)
        rule.runOnIdle { state.finish() }
        indicators.assertCountEquals(0)
        rule.onNodeWithText("处理中").assertExists()
        rule.runOnIdle { state.reset() }
        indicators.assertCountEquals(1)
        rule.onNodeWithText("处理中").assertDoesNotExist()
    }

    @Test
    fun rendersInsideUnboundedOuterVerticalScroll() {
        val state = ProgressLogState()
        state.append("开始下载", emphasis = true)
        rule.setContent {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                ProgressLog(state, Modifier.fillMaxWidth())
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("开始下载").assertExists()
        state.append("下一步")
        rule.waitForIdle()
        rule.onNodeWithText("下一步").assertExists()
    }

    @Test
    fun boundedLogFollowsTheMeasuredBottomUntilTheReaderScrollsAway() {
        val state = ProgressLogState().apply { append("第一行") }
        rule.setContent { CodaTheme { ProgressLog(state, Modifier.size(width = 240.dp, height = 96.dp)) } }
        rule.runOnIdle { repeat(10) { state.append("步骤 $it") } }
        rule.onNodeWithText("步骤 9").assertIsDisplayed()
        rule.onNodeWithText("第一行").performScrollTo().assertIsDisplayed()
        rule.runOnIdle { state.append("最后一行") }
        rule.onNodeWithText("最后一行").assertIsNotDisplayed()
        rule.onNodeWithText("第一行").assertIsDisplayed()
    }

    @Test
    fun rendersWithBoundedHeight() {
        val state = ProgressLogState()
        state.append("日志一")
        rule.setContent {
            Box(
                Modifier.size(width = 240.dp, height = 80.dp),
            ) {
                ProgressLog(state, Modifier.fillMaxSize())
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("日志一").assertExists()
    }
}
