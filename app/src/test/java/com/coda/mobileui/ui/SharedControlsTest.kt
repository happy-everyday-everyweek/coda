package com.coda.mobileui.ui

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.coda.mobileui.PaletteState
import com.coda.mobileui.R
import com.coda.palette.PaletteStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class SharedControlsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun themeUsesSharedCardAndPanelCorners() {
        lateinit var shapes: Shapes
        compose.setContent { CodaTheme { shapes = MaterialTheme.shapes } }
        compose.runOnIdle {
            assertEquals(RoundedCornerShape(8.dp), shapes.small)
            assertEquals(RoundedCornerShape(16.dp), shapes.medium)
            assertEquals(RoundedCornerShape(20.dp), shapes.large)
            assertEquals(RoundedCornerShape(28.dp), shapes.extraLarge)
        }
    }

    @Test
    fun seededSurfaceExtremesBoundContainerTonesInBothModes() {
        try {
            for (dark in listOf(false, true)) {
                val config = Configuration(compose.activity.resources.configuration)
                val mode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                val context = compose.activity.createConfigurationContext(config)
                val key = PaletteState.Key(0xFF546DA7.toInt(), PaletteStyle.TONAL_SPOT, dark)
                val palette = PaletteState.compute(key)
                PaletteState.activate(key, palette)
                val scheme = codaColorScheme(context, dark)
                assertEquals(Color(palette.primary), scheme.primary)
                assertEquals(Color(palette.error), scheme.error)
                assertTrue(scheme.surfaceBright.luminance() >= scheme.surfaceContainerHighest.luminance())
                assertTrue(scheme.surfaceDim.luminance() <= scheme.surfaceContainerHighest.luminance())
            }
        } finally {
            PaletteState.resetForTest()
        }
    }

    @Test
    fun statusDescriptionsFollowTheCurrentStateIncludingRunningAndUnknown() {
        val state = mutableStateOf("pending")
        compose.setContent { CodaTheme { StatusMark(state.value, Modifier.testTag("status")) } }
        val mark = compose.onNodeWithTag("status")
        val labels =
            mapOf(
                "pending" to "待处理",
                "running" to "运行中",
                "failed" to "失败",
                "cancelled" to "已取消",
                "done" to "已完成",
                "unknown" to "待处理",
            )
        for ((status, text) in labels) {
            compose.runOnIdle { state.value = status }
            mark.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text))
        }
    }

    // 原源码守卫检查自绘滑杆的 moved/locked 标志。改用 M3 后，真实派发滚动并验证父容器收到它。
    @Test
    fun strengthSliderIgnoresScrollGesturesOnRelease() {
        val scroll = ScrollState(0)
        val changes = mutableListOf<Int>()
        compose.setContent {
            CodaTheme {
                Column(Modifier.height(240.dp).verticalScroll(scroll)) {
                    Spacer(Modifier.height(80.dp))
                    StrengthSlider(0, { changes += it })
                    Spacer(Modifier.height(500.dp))
                }
            }
        }
        compose.onNodeWithContentDescription("模型强度").performTouchInput { swipeUp() }
        compose.runOnIdle {
            assertTrue("应由父容器滚动", scroll.value > 0)
            assertTrue("滚动抬手不改档位：$changes", changes.isEmpty())
        }
    }

    @Test
    fun horizontalDragOnlyReportsEachCrossedLevelOnce() {
        val level = mutableIntStateOf(0)
        val changes = mutableListOf<Int>()
        compose.setContent {
            CodaTheme {
                StrengthSlider(level.intValue, { next ->
                    changes += next
                    level.intValue = next
                })
            }
        }
        val slider = compose.onNodeWithContentDescription("模型强度")
        // 从轨道内按下，避开 M3 为无障碍扩展的边缘；每档连续派发两次移动，再让宿主重组。
        slider.performTouchInput { down(Offset(width * 0.06f, centerY)) }
        for (fraction in listOf(0.25f, 0.5f, 0.75f, 0.96f)) {
            slider.performTouchInput {
                moveTo(Offset(width * (fraction - 0.01f), centerY))
                moveTo(Offset(width * fraction, centerY))
            }
            compose.mainClock.advanceTimeByFrame()
        }
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(1, 2, 3, 4), changes) }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun strengthSliderSharesFiveStepsAcrossKeyboardTouchAndAccessibilityAndHonorsDisabled() {
        val level = mutableIntStateOf(0)
        val enabled = mutableStateOf(true)
        val changes = mutableListOf<Int>()
        compose.setContent {
            CodaTheme {
                StrengthSlider(
                    level = level.intValue,
                    onLevelChanged = {
                        changes += it
                        level.intValue = it
                    },
                    enabled = enabled.value,
                )
            }
        }
        val slider = compose.onNodeWithContentDescription(compose.activity.getString(R.string.strength_label))
        slider.assertHeightIsAtLeast(48.dp)
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0f, 0f..4f, 3)))
        slider.performSemanticsAction(SemanticsActions.RequestFocus)
        slider.performKeyInput {
            keyDown(Key.DirectionRight)
            keyUp(Key.DirectionRight)
        }
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "中"))
        slider.performTouchInput { click(center) }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        slider.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Max"))
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        compose.runOnIdle { enabled.value = false }
        slider.assertIsNotEnabled()
        slider.performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(listOf(1, 2, 4), changes) }
    }
}
