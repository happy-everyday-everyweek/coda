package com.coda.mobileui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.coda.mobileui.ui.CodaTheme
import com.coda.mobileui.ui.LatticeLoader
import com.coda.mobileui.ui.LatticeTiming
import com.coda.mobileui.ui.latticeCellAlpha
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/**
 * LatticeLoader 的「调用方说了算」守卫（#974 → #1136 Compose 迁移）。
 *
 * 背景：旧 `LatticeLoaderView` 曾在 `onVisibilityChanged` / `onWindowVisibilityChanged` 里用
 * `!animating` 做续播条件，于是生命周期会把调用方显式 `stop()` 的动画偷偷复活（#974）。
 * 迁移到 Compose 之后不再有 View 生命周期回调：是否播放完全由参数 [LatticeLoader] 的
 * `animating` 决定，`animating = false` 时必须停在静止帧、没有任何后台时钟在跑。
 *
 * 这里锁三件事：
 * 1. 源码形状：`rememberInfiniteTransition` 只在 `if (animating)` 分支里创建，
 *    `else` 分支把时间固定为 0（静止帧），并且文件里不再有生命周期续播的老逻辑；
 * 2. 静止帧的取值：时间 0 时每一格都是 idle（与 `animating = false` 的落点一致）；
 * 3. 真渲染：`animating = false` 隔一段时间再画位图逐像素相同（静止）。
 *    `animating = true` 的「确实在动」由上面第 1 条源码守卫（时钟只在 if 分支创建）
 *    与 CodaWidgetsTest 的相位/缓动纯逻辑用例覆盖，这里不再起无限动画（Robolectric 下
 *    残留的无限动画会让后续测试的 waitForIdle 永不返回）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class LatticeLoaderViewLifecycleGuardTest {
    // ------------------------------------------------------------ 源码级守卫

    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /** 去掉注释，避免文档性说明文字参与匹配。 */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            val escaped = inString && c == '\\'
            val quote = c == '"'
            val lineComment = !inString && c == '/' && next == '/'
            val blockComment = !inString && c == '/' && next == '*'
            when {
                escaped -> {
                    out.append(c)
                    if (i + 1 < text.length) out.append(text[i + 1])
                    i += 2
                    continue
                }

                quote -> {
                    inString = !inString
                    out.append(c)
                }

                lineComment -> {
                    while (i < text.length && text[i] != '\n') i++
                    continue
                }

                blockComment -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    continue
                }

                else -> {
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    /** 取 `fun LatticeLoader(` 的函数体（花括号配平）。 */
    private fun latticeLoaderBody(): String {
        val text = source("app/src/main/java/com/coda/mobileui/ui/CodaWidgets.kt")
        assertTrue("找不到 ui/CodaWidgets.kt（Compose 迁移后 LatticeLoader 应在这里）", text != null)
        val code = code(text!!)
        val start = code.indexOf("fun LatticeLoader(")
        assertTrue("CodaWidgets.kt 里找不到 fun LatticeLoader(", start >= 0)
        // 参数列表可能有默认值里的括号，从签名后的第一个 '{' 开始配平。
        val open = code.indexOf('{', start)
        assertTrue("LatticeLoader 没有函数体", open >= 0)
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return code.substring(start, i + 1)
                }
            }
        }
        error("LatticeLoader 函数体没有闭合")
    }

    @Test
    fun `animating 参数存在且默认播放`() {
        val body = latticeLoaderBody()
        val signature = body.substringBefore(')')
        assertTrue("LatticeLoader 必须有 animating 参数（调用方决定播不播）", signature.contains("animating: Boolean"))
        assertTrue("animating 默认 true（与旧 View 的自动播放一致）", signature.contains("animating: Boolean = true"))
        assertTrue("颜色参数应默认取 LocalContentColor", signature.contains("color: Color = LocalContentColor.current"))
    }

    @Test
    fun `无限动画只在 animating 为真时创建`() {
        val body = latticeLoaderBody()
        // 只允许出现一次 rememberInfiniteTransition，且在 if (animating) 分支里。
        val transitions = Regex("rememberInfiniteTransition\\(").findAll(body).count()
        assertEquals("#1136：LatticeLoader 只应有一个时钟（animating 分支内）", 1, transitions)
        val guard = body.indexOf("if (animating)")
        val transition = body.indexOf("rememberInfiniteTransition(")
        assertTrue("rememberInfiniteTransition 必须在 if (animating) 里创建", guard >= 0 && transition > guard)
        // else 分支必须把时间固定为 0（静止帧），而不是留一个后台时钟继续跑。
        assertTrue(
            "#974：animating = false 必须停在静止帧（timeMs = 0L）",
            Regex("""else\s*\{\s*timeMs\s*=\s*0L""").containsMatchIn(body),
        )
        // 任何动画相关状态都不应写在 if (animating) 之外：Canvas 只读 timeMs。
        val afterElse = body.substringAfter("else", "")
        assertFalse("Canvas 里不应再创建动画时钟", afterElse.substringBefore("Canvas").contains("rememberInfiniteTransition"))
    }

    @Test
    fun `不再有生命周期自动续播逻辑`() {
        val text = source("app/src/main/java/com/coda/mobileui/ui/CodaWidgets.kt") ?: error("CodaWidgets.kt 未找到")
        val code = code(text)
        // 旧 View 的续播条件是 #974 的根因；Compose 里没有生命周期回调，也不该把老逻辑搬过来。
        listOf(
            "onVisibilityChanged",
            "onWindowVisibilityChanged",
            "pausedByLifecycle",
            "isAttachedToWindow",
            "!animating",
        ).forEach { legacy ->
            assertFalse("#974：Compose 迁移后不应保留 View 生命周期的续播逻辑：$legacy", code.contains(legacy))
        }
        // 也不允许在 LatticeLoader 里用副作用偷偷重启动画（否则 animating = false 会被拉起）。
        assertFalse("不应在 LatticeLoader 里用 LaunchedEffect 自动重启动画", latticeLoaderBody().contains("LaunchedEffect"))
    }

    // ------------------------------------------------------------ 行为级守卫

    @Test
    fun `静止帧等于时间 0 的每一格`() {
        // animating = false 时 timeMs = 0；此刻每一格都应是 idle 档（静止），
        // 与旧 View「从未 start() 的视图保持静止」的修复后语义一致。
        for (unit in 0 until 9) {
            assertEquals(
                "#974：静止帧（t=0）第 $unit 格应为 idle",
                LatticeTiming.idle,
                latticeCellAlpha(0L, unit),
                0.001f,
            )
        }
        // 时钟跑起来后（同一格稍后时刻）不再等于静止帧——说明动画确实由 timeMs 驱动。
        assertTrue(
            "时钟推进后应有格子在变化",
            (0 until 9).any { latticeCellAlpha(300L, it) > LatticeTiming.idle + 0.01f },
        )
    }

    private fun renderBlock(
        block: @androidx.compose.runtime.Composable () -> Unit,
    ): Pair<ActivityController<ComponentActivity>, () -> Bitmap> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            CodaTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()) { block() }
                }
            }
        }
        // 不要用无界的 idle()：无限动画会让它永不返回（这里的静止态没动画，仍用有界推进）。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        val root = activity.window.decorView
        val w = 320
        val h = 320
        val draw = {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, w, h)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFFFFFFFF.toInt())
            root.draw(Canvas(bmp))
            bmp
        }
        return controller to draw
    }

    private fun pixels(bmp: Bitmap): IntArray {
        val out = IntArray(bmp.width * bmp.height)
        bmp.getPixels(out, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return out
    }

    @Test
    fun `animating 为 false 时位图随时间不变`() {
        val (controller, draw) = renderBlock { LatticeLoader(animating = false) }
        val first = pixels(draw())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        val second = pixels(draw())
        assertTrue("LatticeLoader 应真的画出了像素", first.any { it != 0xFFFFFFFF.toInt() && (it ushr 24) != 0 })
        assertTrue(
            "#974：animating = false 时不得有后台时钟在动（隔 300ms 两次绘制必须逐像素相同）",
            first.contentEquals(second),
        )
        controller.pause().stop().destroy()
    }
}
