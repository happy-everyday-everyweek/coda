package com.coda.mobileui.ui

import android.view.animation.AnimationSet
import android.view.animation.AnimationUtils
import android.view.animation.Interpolator
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.coda.mobileui.Motion
import com.coda.mobileui.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.coda.mobileui.workspace.Motion as WorkspaceMotion

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CodaMotionTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    fun codaSetsStandardEvenWhenNestedInsideExpressive() {
        lateinit var specs: List<FiniteAnimationSpec<Float>>
        compose.setContent {
            MaterialTheme(
                motionScheme =
                    androidx.compose.material3.MotionScheme
                        .expressive(),
            ) {
                CodaTheme {
                    assertSame(
                        androidx.compose.material3.MotionScheme
                            .standard(),
                        MaterialTheme.motionScheme,
                    )
                    specs =
                        listOf(
                            CodaMotion.fastSpatialSpec(),
                            CodaMotion.defaultSpatialSpec(),
                            CodaMotion.slowSpatialSpec(),
                            CodaMotion.fastEffectsSpec(),
                            CodaMotion.defaultEffectsSpec(),
                            CodaMotion.slowEffectsSpec(),
                        )
                }
            }
        }
        compose.runOnIdle {
            // StandardMotionTokens：几何允许极小过冲，颜色/透明度必须临界阻尼。
            assertEquals(
                listOf(
                    spring<Float>(0.9f, 1400f),
                    spring<Float>(0.9f, 700f),
                    spring<Float>(0.9f, 300f),
                    spring<Float>(1f, 3800f),
                    spring<Float>(1f, 1600f),
                    spring<Float>(1f, 800f),
                ),
                specs,
            )
        }
    }

    @Test
    fun viewAndWorkspaceUseTheSameMaterialTimingAndCurves() {
        val res = compose.activity.resources
        assertEquals(listOf(100L, 150L, 250L, 350L), listOf(Motion.TAP, Motion.QUICK, Motion.STANDARD, Motion.EMPHASIZED))
        assertEquals(Motion.TAP, WorkspaceMotion.TAP_MS)
        assertEquals(Motion.QUICK, WorkspaceMotion.SETTLE_MS)
        assertEquals(Motion.STANDARD, WorkspaceMotion.PANEL_MS)
        assertEquals(Motion.EMPHASIZED, WorkspaceMotion.LARGE_MS)
        assertEquals(Motion.QUICK, res.getInteger(R.integer.motion_quick).toLong())
        assertEquals(Motion.STANDARD, res.getInteger(R.integer.motion_standard).toLong())
        assertEquals(Motion.EMPHASIZED, res.getInteger(R.integer.motion_emphasized).toLong())
        assertSame(Motion.M3_STANDARD, WorkspaceMotion.standard)
        assertSame(Motion.emphasizedDecelerate, WorkspaceMotion.settle)
        checkCurve(Motion.M3_STANDARD, CubicBezierEasing(0.2f, 0f, 0f, 1f))
        checkCurve(Motion.emphasizedDecelerate, CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f))
        checkCurve(Motion.standardDecelerate, CubicBezierEasing(0f, 0f, 0f, 1f))
        checkCurve(Motion.standardAccelerate, CubicBezierEasing(0.3f, 0f, 1f, 1f))
    }

    @Test
    fun forwardAndBackTransitionsUseDirectionalStandardCurves() {
        for (id in listOf(R.anim.settings_in, R.anim.settings_out, R.anim.settings_pop_in, R.anim.settings_pop_out)) {
            val enter = id == R.anim.settings_in || id == R.anim.settings_out
            val animation = AnimationUtils.loadAnimation(compose.activity, id) as AnimationSet
            animation.initialize(100, 100, 100, 100)
            animation.animations.forEach { child ->
                assertEquals(if (enter) Motion.STANDARD else Motion.EXIT, child.duration)
                val expected = if (enter) Motion.standardDecelerate else Motion.standardAccelerate
                assertEquals(expected.getInterpolation(0.5f), child.interpolator.getInterpolation(0.5f), 0.001f)
            }
        }
    }

    private fun checkCurve(
        actual: Interpolator,
        expected: CubicBezierEasing,
    ) {
        for (time in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            assertEquals(expected.transform(time), actual.getInterpolation(time), 0.005f)
        }
    }
}
