package com.coda.mobileui.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose 在无模拟器环境（Robolectric + NATIVE 图形）下能真实渲染成位图的最小冒烟。
 *
 * 这层能力是本轮 UI 迁移做「改前/改后」视觉证据的基础：若它不成立，Compose 页面
 * 无法在容器里出图，视觉验收就必须标注缺失。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class ComposeSmokeTest {
    @Test
    fun rendersComposeTextToBitmap() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            CodaTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Text(
                        "你好 Compose",
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.window.decorView
        val w = 1080
        val h = 800
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        shadowOf(Looper.getMainLooper()).idle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFFFFFFFF.toInt())
        root.draw(Canvas(bmp))
        var ink = 0
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (p in pixels) {
            if (p != 0xFFFFFFFF.toInt() && (p ushr 24) != 0) ink++
        }
        println("COMPOSE_SMOKE ink=$ink")
        assertTrue("Compose 内容没有画到任何像素", ink > 100)
        controller.pause().stop().destroy()
    }
}
